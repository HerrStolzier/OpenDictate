package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * End-to-end verification suite for Stages 0-3 against the real 210k `ODDC` v1 memory-mapped
 * DACH lexicon (`dach-v3.oddict`) and `fixtures/dach/everyday_benchmark_v1.json`:
 * - Standard German never hijacked by slang (`nehme` never suggests `nehm`!)
 * - Slang, colloquialisms, AT/CH terms, and profanity accepted when typed (`nehm`, `hab`, `digga`, `scheiße`)
 * - Truncated typo shortcuts (`nich -> nicht`, `is -> ist`, `ma -> mal`) & contractions (`gehts -> geht's`)
 * - Strict German nouns including low-newspaper-count nouns (`abfahrt -> Abfahrt`, `feierabend -> Feierabend`)
 * - Conversational 3-gram/2-gram next-word predictions (`"Das trifft sich gut, ich nehme mir auch" -> "frei"`)
 * - Dictation grammar, case, assimilation, and noun post-processing (`"Passt ihr um 18 Uhr abfahrt?" -> "Passt dir um 18 Uhr Abfahrt?"`, `"ich nehme mich auch frei" -> "ich nehme mir auch frei"`)
 * - Bayesian AdaptiveTouchModel v2 (`±8%` shrinkage cap, clean-word gating, legacy v1 rejection)
 * - 4-gate post-dictation learning & undo pair-suppression (`LearnedCorrectionsStore`)
 */
class EverydayDachV3VerificationTest {

    companion object {
        private lateinit var oddictFreq: WordFrequency
        private lateinit var engine: AutocorrectEngine
        private lateinit var postProcessor: DictationPostProcessor

        @JvmStatic
        @BeforeClass
        fun buildAndLoadOddict() {
            val tsvGz = locateFile("ios/Keyboard/dach-lexicon-v3.tsv.gz")
            val script = locateFile("scripts/build_dach_lexicon_v3.py")
            val tmpOddict = File.createTempFile("dach-v3-test-", ".oddict").apply { deleteOnExit() }
            val proc = ProcessBuilder(
                "python3",
                script.absolutePath,
                "--tsv-gz",
                tsvGz.absolutePath,
                "--compile-oddict",
                tmpOddict.absolutePath
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals("Failed compiling dach-v3.oddict: $out", 0, proc.waitFor())

            oddictFreq = WordFrequency.loadMapped(tmpOddict)
            assertTrue("Expected >= 180k words in dach-v3.oddict, got ${oddictFreq.size}", oddictFreq.size >= 180_000)
            assertTrue(oddictFreq.isMemoryMappedOddict)
            engine = AutocorrectEngine(frequency = oddictFreq)
            postProcessor = DictationPostProcessor(frequency = oddictFreq)
        }

        private fun locateFile(relPath: String): File {
            val candidates = listOf(File(relPath), File("..", relPath), File("../..", relPath))
            return candidates.firstOrNull { it.isFile }
                ?: error("Could not locate $relPath from ${File(".").absolutePath}")
        }
    }

    @Test
    fun whatsappScreenshot1RegressionNehmeNeverSuggestsNehm() {
        val standardVerbs = listOf(
            "nehme" to "nehm",
            "mache" to "mach",
            "gehe" to "geh",
            "komme" to "komm",
            "habe" to "hab",
            "schreibe" to "schreib",
            "brauche" to "brauch",
            "glaube" to "glaub",
            "denke" to "denk",
            "lasse" to "lass",
            "bleibe" to "bleib",
            "fahre" to "fahr",
            "esse" to "ess",
            "lese" to "les",
            "gebe" to "geb"
        )
        for ((standard, slang) in standardVerbs) {
            val sug = engine.suggestions(standard, previousWord = "ich", leftContext = "Das trifft sich gut, ich ")
            assertFalse("Standard '$standard' must never auto-replace on Space!", sug.replacesOnSpace)
            assertNotEquals("Standard '$standard' must NEVER suggest slang '$slang' in slot 1!", slang, sug.best?.lowercase())
            assertNotEquals("Standard '$standard' must NEVER suggest slang '$slang' in slot 2!", slang, sug.second?.lowercase())
        }
    }

    @Test
    fun colloquialAcceptedWhenTypedWhileTruncatedTyposFixOnSpace() {
        // 1. Deliberately typed colloquial & slang words stay untouched:
        for (colloq in listOf("nehm", "hab", "mach", "geh", "komm", "nix", "ne", "nen", "nem", "digga", "oida", "leiwand", "scheiße", "ficken")) {
            assertTrue("Expected '$colloq' known", oddictFreq.isKnown(colloq))
            val sug = engine.suggestions(colloq, previousWord = "ich")
            assertFalse("Colloquial '$colloq' must not be forcibly replaced (got ${sug.best})", sug.replacesOnSpace)
        }

        // 2. Truncated typing slips ("nich", "is", "ma") fix cleanly on Space:
        val nich = engine.suggestions("nich", previousWord = "ich")
        assertEquals("nicht", nich.best)
        assertTrue(nich.replacesOnSpace)

        val isSug = engine.suggestions("is", previousWord = "das")
        assertEquals("ist", isSug.best)
        assertTrue(isSug.replacesOnSpace)

        val maSug = engine.suggestions("ma", previousWord = "warte")
        assertEquals("mal", maSug.best)
        assertTrue(maSug.replacesOnSpace)
    }

    @Test
    fun strictGermanNounsCapitalizeReliablyIncludingAbfahrtAndFeierabend() {
        for ((typed, expected) in listOf(
            "abfahrt" to "Abfahrt",
            "ankunft" to "Ankunft",
            "feierabend" to "Feierabend",
            "urlaub" to "Urlaub",
            "wochenende" to "Wochenende",
            "bahnhof" to "Bahnhof",
            "flughafen" to "Flughafen",
            "nachricht" to "Nachricht",
            "tastatur" to "Tastatur",
            "entscheidung" to "Entscheidung"
        )) {
            val sug = engine.suggestions(typed, previousWord = "Uhr")
            assertEquals("Expected '$expected' for '$typed'", expected, sug.best)
            assertTrue("Expected '$typed' to auto-capitalize on Space", sug.replacesOnSpace)
        }
    }

    @Test
    fun conversationalTrigramsAndBigramsPredictNaturalChatNextWords() {
        val cases = listOf(
            "Das trifft sich gut, ich nehme mir auch " to setOf("frei", "urlaub", "zeit"),
            "Passt " to setOf("dir", "das", "es", "euch", "mir", "gut"),
            "Ich nehme " to setOf("mir", "das", "es", "an"),
            "Vielen " to setOf("dank"),
            "Liebe " to setOf("grüße"),
            "Wie geht " to setOf("es", "dir")
        )
        for ((ctx, expectedAny) in cases) {
            val prev = AutocorrectEngine.previousWordBefore(ctx)
            val sug = engine.suggestions("", previousWord = prev, leftContext = ctx)
            assertTrue("Expected next-word prediction for '$ctx'", sug.isNextWordPrediction)
            val offered = listOfNotNull(sug.typed, sug.best, sug.second).map { it.lowercase() }
            assertTrue(
                "Expected one of $expectedAny after '$ctx', got $offered",
                offered.any { it in expectedAny }
            )
        }
    }

    @Test
    fun dictationPostProcessorFixesBothWhatsappScreenshotsAndGermanCaseConfusions() {
        val cases = listOf(
            "Passt ihr um 18 Uhr abfahrt?" to "Passt dir um 18 Uhr Abfahrt?",
            "Das trifft sich gut, ich nehme mich auch frei." to "Das trifft sich gut, ich nehme mir auch frei.",
            "Ich weiß das du heute noch frei hast." to "Ich weiß dass du heute noch frei hast.",
            "Seid gestern funktioniert die Tastatur viel besser." to "Seit gestern funktioniert die Tastatur viel besser.",
            "Ihr seid heute wirklich früh dran." to "Ihr seid heute wirklich früh dran.",
            "Wir fahren mit den Auto direkt zum Bahnhof." to "Wir fahren mit dem Auto direkt zum Bahnhof.",
            "Kannst du ihn bitte kurz Bescheid sagen?" to "Kannst du ihm bitte kurz Bescheid sagen?",
            "Treffen wir uns um 19 Uhr ankunft am Hauptbahnhof?" to "Treffen wir uns um 19 Uhr Ankunft am Hauptbahnhof?",
            "Ich gehe jetzt schnell was zum essen holen." to "Ich gehe jetzt schnell was zum Essen holen."
        )
        for ((spoken, expected) in cases) {
            val res = postProcessor.refine(spoken, allowLm = true)
            assertEquals("Failed on dictated '$spoken'", expected, res.text)
        }

        // Subordinate "ihr ... abfahrt" verb clause must NOT falsely capitalize "abfahrt":
        val subClause = "Ich wollte fragen, ob ihr um 18 Uhr abfahrt?"
        assertEquals(subClause, postProcessor.refine(subClause, allowLm = true).text)
    }

    @Test
    fun bayesianAdaptiveTouchModelPreventsRunawayKeyDriftAndRejectsLegacyV1() {
        val touch = AdaptiveTouchModel()
        // Legacy v1 string without #od_touch_v2 header is cleanly ignored on load:
        touch.load("n\t0.25249353\t0.007758\t112\ne\t0.107\t-0.27527\t145\n")
        assertEquals(0f to 0f, touch.biasFor('n'))
        assertEquals(0f to 0f, touch.biasFor('e'))

        // Sparse key ('ß' tapped 9 times extreme right +0.45): Bayesian prior N0=40 shrinks it safely <= 0.08!
        repeat(9) {
            touch.bufferTap('ß', 0.45f, 0.0f)
        }
        touch.commitCleanWord()
        val (bxSz, _) = touch.biasFor('ß')
        assertTrue("Expected Bayesian shrinkage <= 0.08, got $bxSz", abs(bxSz) <= 0.0801f)

        // Tainted/backspaced words NEVER update key biases:
        val touch2 = AdaptiveTouchModel()
        repeat(30) {
            touch2.bufferTap('n', 0.50f, 0.0f)
        }
        touch2.discardCurrentWord()
        assertEquals(0f to 0f, touch2.biasFor('n'))

        // Even 500 extreme taps never exceed MAX_SHIFT = 0.08f:
        repeat(500) {
            touch.record('n', 0.50f, -0.50f)
        }
        val (bxN, byN) = touch.biasFor('n')
        assertTrue(abs(bxN) <= AdaptiveTouchModel.MAX_SHIFT + 1e-4f)
        assertTrue(abs(byN) <= AdaptiveTouchModel.MAX_SHIFT + 1e-4f)
    }

    @Test
    fun fourGatePostDictationLearnerAndUndoPairSuppressionBlockFalsePositives() {
        val store = LearnedCorrectionsStore()
        val localEngine = AutocorrectEngine(frequency = oddictFreq, learnedCorrections = store)

        // 1. Undoing "nich" -> "nicht" suppresses that pair immediately without polluting ownWords on 1st strike:
        assertEquals("nicht", localEngine.suggestions("nich").best)
        assertTrue(localEngine.suggestions("nich").replacesOnSpace)
        val promoteFirst = store.recordAutocorrectUndo("nich", "nicht")
        assertFalse("1st undo should suppress pair without promoting to permanent ownWords", promoteFirst)
        assertFalse("Suppressed pair must no longer auto-replace on Space", localEngine.suggestions("nich").replacesOnSpace)
        val promoteSecond = store.recordAutocorrectUndo("nich", "nicht")
        assertTrue("2nd deliberate undo promotes word", promoteSecond)

        // 2. Post-dictation edit: stylistic rewrite ("heute" -> "morgen") is REJECTED by Gate 2 & Gate 3!
        store.recordFreshDictation("", "Wir treffen uns heute am Bahnhof")
        val falsePositive = store.evaluatePostDictationEdit("Wir treffen uns morgen am Bahnhof ")
        assertEquals("Stylistic edit 'heute' -> 'morgen' must be rejected!", null, falsePositive)

        // 3. Post-dictation edit: phonetic name/brand fix ("Sigi" -> "Siggi", "Open Dictate" -> "OpenDictate") PASSES!
        store.recordFreshDictation("", "Hallo Sigi wie geht es dir")
        val firstFix = store.evaluatePostDictationEdit("Hallo Siggi wie geht es dir ")
        assertNotNull(firstFix)
        assertEquals("Sigi", firstFix!!.spokenWrong)
        assertEquals("Siggi", firstFix.userRight)
        assertFalse("1st occurrence offers confirmation chip before auto-promoting", firstFix.autoPromoted)

        // Second consistent fix across dictations auto-promotes into learnedReplacements!
        store.recordFreshDictation("", "Danke Sigi bis morgen")
        val secondFix = store.evaluatePostDictationEdit("Danke Siggi bis morgen ")
        assertNotNull(secondFix)
        assertTrue(secondFix!!.autoPromoted)
        assertEquals("Siggi", store.learnedReplacementsSnapshot()["sigi"])

        // And DictationPostProcessor immediately applies the learned replacement on future dictations!
        val future = postProcessor.refine(
            "Schreib Sigi kurz Bescheid.",
            learnedReplacements = store.learnedReplacementsSnapshot()
        )
        assertEquals("Schreib Siggi kurz Bescheid.", future.text)
    }
}
