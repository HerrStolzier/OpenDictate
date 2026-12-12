package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TypingLanguageModelTest {

    @Test
    fun byteLevelUnicodeMatchesHuggingFaceGpt2MappingForGermanUmlautsAndSpace() {
        // Space (0x20) -> 'Ġ' (U+0120)
        assertEquals("\u0120Haus", ByteLevelBpeTokenizer.toByteLevelUnicode(" Haus"))
        // 'ä' UTF-8 is [0xC3, 0xA4] -> 'Ã' (195) + '¤' (164)
        assertEquals("Ã¤", ByteLevelBpeTokenizer.toByteLevelUnicode("ä"))
        // 'ß' UTF-8 is [0xC3, 0x9F] -> 'Ã' (195) + U+0140? Wait: 0x9F=159 is mapped above 256.
        val sz = ByteLevelBpeTokenizer.toByteLevelUnicode("ß")
        assertEquals(2, sz.length)
        assertEquals('Ã', sz[0])
    }

    @Test
    fun tokenizerJsonAppliesRankedBpeMergesForGermanCompoundsAndDenglisch() {
        val json = """
            {
              "version": "1.0",
              "model": {
                "type": "BPE",
                "vocab": {
                  "<|pad|>": 1,
                  "K": 10, "r": 11, "a": 12, "n": 13, "k": 14, "e": 15, "s": 16,
                  "\u0120": 17, "-": 18, "P": 19, "u": 20, "l": 21, "R": 22, "q": 23, "t": 24,
                  "Kr": 30, "an": 31, "ke": 32, "Kran": 33, "ken": 34, "Kranken": 35,
                  "ka": 36, "ss": 37, "se": 38, "kas": 39, "kasse": 40,
                  "\u0120Kranken": 41,
                  "\u0120Pull": 42,
                  "Request": 43,
                  "Ich": 44,
                  "\u0120zur": 45
                },
                "merges": [
                  "K r",
                  "a n",
                  "Kr an",
                  "k e",
                  "ke n",
                  "Kran ken",
                  "\u0120 Kranken",
                  "k a",
                  "s s",
                  "s e",
                  "ka ss",
                  "kass e",
                  ["k", "asse"]
                ]
              }
            }
        """.trimIndent()

        // Include intermediate "kass" and "asse" via a clean pair-array tokenizer test as well:
        val jsonClean = """
            {
              "version": "1.0",
              "model": {
                "type": "BPE",
                "vocab": {
                  "<|pad|>": 1,
                  "K": 10, "r": 11, "a": 12, "n": 13, "k": 14, "e": 15, "s": 16,
                  "\u0120": 17, "-": 18,
                  "Kr": 30, "an": 31, "Kran": 33, "ke": 32, "ken": 34, "Kranken": 35,
                  "\u0120Kranken": 41,
                  "ka": 36, "kas": 37, "kass": 38, "kasse": 40,
                  "\u0120Pull": 42,
                  "Request": 43,
                  "Ich": 44,
                  "\u0120zur": 45
                },
                "merges": [
                  "K r",
                  "a n",
                  ["Kr", "an"],
                  ["k", "e"],
                  ["ke", "n"],
                  ["Kran", "ken"],
                  ["\u0120", "Kranken"],
                  ["k", "a"],
                  ["ka", "s"],
                  ["kas", "s"],
                  ["kass", "e"]
                ]
              }
            }
        """.trimIndent()

        val tok = ByteLevelBpeTokenizer.fromTokenizerJson(jsonClean)
        assertNotNull(tok)
        tok!!
        assertTrue(tok.hasMerges)
        assertEquals(1L, tok.padId)

        // Compound German word "Krankenkasse" MUST split into [ĠKranken (41), kasse (40)] — never dropped!
        val ids = tok.encode("Ich zur Krankenkasse")
        assertEquals(listOf(44L, 45L, 41L, 40L), ids)

        // Hyphenated Denglisch "Pull-Request" splits cleanly on '-' punctuation!
        val denglisch = tok.encode("Ich Pull-Request")
        assertEquals(listOf(44L, 42L, 18L, 43L), denglisch)

        // Sanity: malformed merge entry in first json does not crash parser.
        assertNotNull(ByteLevelBpeTokenizer.fromTokenizerJson(json))
    }

    @Test
    fun vocabTsvFallbackSplitsCompoundWordsWithoutSkipping() {
        val tmp = File.createTempFile("vocab", ".tsv")
        try {
            tmp.writeText(
                listOf(
                    "<|pad|>\t1",
                    "Meine\t10",
                    "\u0120Einkaufs\t20",
                    "liste\t21",
                    "\u0120Kranken\t30",
                    "kasse\t31",
                    "\u0120ist\t40"
                ).joinToString("\n"),
                Charsets.UTF_8
            )
            val tok = ByteLevelBpeTokenizer.fromVocabTsv(tmp)
            assertNotNull(tok)
            tok!!
            assertFalse(tok.hasMerges)

            // Previously encodeSimple() skipped "Einkaufsliste" completely! Now it yields [10, 20, 21, 40].
            assertEquals(listOf(10L, 20L, 21L, 40L), tok.encode("Meine Einkaufsliste ist"))
            assertEquals(listOf(10L, 30L, 31L), tok.encode("Meine Krankenkasse"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun autocorrectAndRetroactiveUseSingleBatchedScoreCandidatesCall() {
        val freq = WordFrequency.load(
            wordsStream = "Haus\t50000\nHaut\t12000\ndas\t50000\ndass\t48000\nich\t80000\nhoffe\t20000\nkommst\t15000\n".byteInputStream(),
            pairsStream = "ich hoffe\t500\n".byteInputStream()
        )
        var batchCalls = 0
        var lastBatchSize = 0
        val batchLm = object : TypingLanguageModel {
            override val isReady: Boolean = true
            override fun scoreClause(text: String): Double? =
                error("Expected batched scoreCandidates instead of sequential scoreClause for $text")

            override fun scoreCandidates(prefix: String, candidates: List<String>, suffix: String): List<Double?> {
                batchCalls++
                lastBatchSize = candidates.size
                return candidates.map { cand ->
                    val clause = "$prefix$cand$suffix".lowercase()
                    when {
                        clause.contains("trockene haut") -> -0.8
                        clause.contains("trockene haus") -> -10.5
                        clause.contains("hoffe dass") -> -1.0
                        clause.contains("hoffe das") -> -7.5
                        else -> -5.0
                    }
                }
            }
        }

        // 1. Autocorrect Stage 2 must issue ONE batched call for all top candidates and pick Haut over higher-freq Haus.
        val ac = AutocorrectEngine(frequency = freq, typingLM = batchLm)
        val sug = ac.suggestions(
            word = "Haud",
            previousWord = "trockene",
            leftContext = "Ich habe trockene ",
            useNeuralLm = true
        )
        assertEquals(1, batchCalls)
        assertTrue(lastBatchSize >= 2)
        assertEquals("Haut", sug.best)

        // 2. Retroactive repair must ALSO issue ONE batched call (original + candidates together).
        batchCalls = 0
        val retro = RetroactiveRepair(frequency = freq, typingLM = batchLm, lmMarginNats = 2.0)
        retro.recordCommittedWord(
            prefixBeforeWord = "Ich hoffe ",
            committedWord = "das",
            candidates = listOf("dass"),
            nowMs = 1_000L
        )
        val action = retro.evaluate(
            currentTextBeforeCursor = "Ich hoffe das kommst ",
            nextWord = "kommst",
            trailingSeparator = " ",
            nowMs = 1_500L
        )
        assertEquals(1, batchCalls)
        assertEquals(2, lastBatchSize)
        assertNotNull(action)
        assertEquals("dass kommst ", action!!.replacement)
    }
}
