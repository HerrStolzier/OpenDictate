package app.opendictate.android.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.exp

/**
 * Optional single-pass bidirectional P-ELECTRA sentence plausibility scorer (`OpenDictate-BiDE-48M`).
 *
 * Evaluates an entire batch of candidate sentences from left AND right simultaneously in ONE
 * ONNX call (~6-10 ms), outputting the sum of token non-error log-probabilities $\sum_t \log \sigma(z_t)$.
 */
interface BidirectionalSentenceScorer {
    val isReady: Boolean
    fun scoreSentences(sentences: List<String>): List<Double?>
}

object NoOpBidirectionalSentenceScorer : BidirectionalSentenceScorer {
    override val isReady: Boolean = false
    override fun scoreSentences(sentences: List<String>): List<Double?> = List(sentences.size) { null }
}

class OnnxBiDeSentenceScorer private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val maskName: String?,
    private val tokenizer: ByteLevelBpeTokenizer,
    private val maxSeqLen: Int,
    private val supportsDynamicBatch: Boolean
) : BidirectionalSentenceScorer, AutoCloseable {

    override val isReady: Boolean = true
    private val padId: Long = tokenizer.padId

    @Synchronized
    override fun scoreSentences(sentences: List<String>): List<Double?> {
        if (sentences.isEmpty()) return emptyList()
        val encoded = sentences.map { tokenizer.encode(it, maxSeqLen) }
        if (supportsDynamicBatch && sentences.size > 1) {
            return runBatch(encoded)
        }
        return encoded.map { runBatch(listOf(it)).firstOrNull() }
    }

    private fun runBatch(batchTokens: List<List<Long>>): List<Double?> {
        val bSize = batchTokens.size
        val flatIds = LongArray(bSize * maxSeqLen) { padId }
        val flatMask = LongArray(bSize * maxSeqLen) { 0L }
        for (b in 0 until bSize) {
            val toks = batchTokens[b]
            val base = b * maxSeqLen
            for (i in toks.indices) {
                flatIds[base + i] = toks[i]
                flatMask[base + i] = 1L
            }
        }
        val shape = longArrayOf(bSize.toLong(), maxSeqLen.toLong())
        return runCatching {
            OnnxTensor.createTensor(env, LongBuffer.wrap(flatIds), shape).use { idTensor ->
                val maskTensor = if (maskName != null) {
                    OnnxTensor.createTensor(env, LongBuffer.wrap(flatMask), shape)
                } else {
                    null
                }
                try {
                    val inputs = if (maskName != null && maskTensor != null) {
                        mapOf(inputName to idTensor, maskName to maskTensor)
                    } else {
                        mapOf(inputName to idTensor)
                    }
                    session.run(inputs).use { out ->
                        val tOut = out[0] as? OnnxTensor ?: return@use List(bSize) { null }
                        val fb = tOut.floatBuffer
                        val outShape = tOut.info.shape
                        val seqDim = if (outShape.size >= 2) outShape[1].toInt() else maxSeqLen
                        List(bSize) { b ->
                            val len = min(batchTokens[b].size, seqDim)
                            if (len == 0) return@List null
                            var totalLogOk = 0.0
                            val rowBase = b * seqDim
                            for (pos in 0 until len) {
                                // z > 0 => authentic token; log(sigmoid(z)) = -ln(1 + exp(-z))
                                val z = fb.get(rowBase + pos).toDouble()
                                val logSig = if (z >= 0.0) -ln(1.0 + exp(-z)) else z - ln(1.0 + exp(z))
                                totalLogOk += logSig
                            }
                            totalLogOk
                        }
                    }
                } finally {
                    maskTensor?.close()
                }
            }
        }.getOrElse { List(bSize) { null } }
    }

    @Synchronized
    override fun close() {
        runCatching { session.close() }
    }

    companion object {
        fun tryLoad(
            modelFile: File,
            tokenizerJsonFile: File,
            maxSeqLen: Int = 48
        ): OnnxBiDeSentenceScorer? {
            if (!modelFile.isFile || !tokenizerJsonFile.isFile) return null
            val tokenizer = ByteLevelBpeTokenizer.fromTokenizerJsonFile(tokenizerJsonFile) ?: return null
            return runCatching {
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setCPUArenaAllocator(false)
                }
                val session = env.createSession(modelFile.absolutePath, opts)
                val names = session.inputNames.toList()
                val inputName = names.firstOrNull { "input" in it } ?: names.firstOrNull() ?: "input_ids"
                val maskName = names.firstOrNull { "mask" in it }
                val shape = (session.inputInfo[inputName]?.info as? TensorInfo)?.shape
                val dynBatch = shape != null && shape.size == 2 && shape[0] < 0L
                val seqLen = if (shape != null && shape.size == 2 && shape[1] > 0L) shape[1].toInt() else maxSeqLen
                OnnxBiDeSentenceScorer(env, session, inputName, maskName, tokenizer, seqLen, dynBatch)
            }.getOrNull()
        }
    }
}

/**
 * Offline Stage-3 German dictation post-processor combining:
 * 1. User's learned dictation replacements (`learnedReplacements`) & personal vocabulary (`personalWords`)
 * 2. German orthographic capitalization rules (unambiguous strict nouns like `18 Uhr abfahrt?` ->
 *    `18 Uhr Abfahrt?` and nominalizations after `zum`/`beim`/`vom` like `zum essen holen` -> `zum Essen holen`)
 * 3. Multi-hypothesis N-best rescoring across Parakeet's Confidence-Pruned `Beam = 4` paths
 * 4. Expanded German acoustic & morphosyntactic confusion rescoring (`dir/ihr`, `mir/mich`,
 *    `den/dem/denn`, `ihn/ihm/im/in`, `das/dass`, `seid/seit`, ...) evaluated over the FULL clause
 *    using `BidirectionalSentenceScorer` (`P-ELECTRA`), `TypingLanguageModel` (`DE-38M`), and
 *    `WordFrequency` conversational 3-gram/2-gram + grammatical valence priors!
 *
 * Faithful transcription invariant ("treue Abschrift"):
 * - Never paraphrases, summarizes, inserts, or deletes sentences/clauses.
 * - Every candidate change is strictly bounded to acoustically identical/near-identical German
 *   confusions, capitalization, or the user's own explicit vocabulary.
 */
class DictationPostProcessor(
    private val frequency: WordFrequency = WordFrequency(),
    private val typingLM: TypingLanguageModel = NoOpTypingLanguageModel,
    private val biDeScorer: BidirectionalSentenceScorer = NoOpBidirectionalSentenceScorer,
    private val minLmGainNats: Double = DEFAULT_MIN_LM_GAIN_NATS
) {

    data class HomophoneAlt(val word: String, val forceCapitalize: Boolean = false, val minGainOverride: Double? = null)

    data class RefineResult(
        val text: String,
        val replacements: Int,
        val homophoneFixes: Int,
        val vocabularyFixes: Int,
        val capitalizationFixes: Int = 0
    )

    fun refine(
        text: String,
        personalWords: Set<String> = emptySet(),
        allowLm: Boolean = true,
        beamAlternatives: List<String> = emptyList(),
        learnedReplacements: Map<String, String> = emptyMap()
    ): RefineResult {
        if (text.isBlank()) return RefineResult(text, 0, 0, 0)

        // Step 0: Pick the strongest acoustic+linguistic starting hypothesis from Parakeet's N-best beam!
        val baseText = if (allowLm && beamAlternatives.size > 1) {
            selectBestBeamHypothesis(text, beamAlternatives, personalWords)
        } else {
            text
        }
        var beamSwapped = if (baseText != text) 1 else 0

        val segments = tokenizePreservingLayout(baseText).toMutableList()
        var vocabFixes = 0
        var capFixes = 0
        var homophoneFixes = 0

        // Pass 1a: Explicit learned dictation replacements ("Sigi" -> "Siggi").
        if (learnedReplacements.isNotEmpty()) {
            vocabFixes += applyLearnedReplacements(segments, learnedReplacements)
        }

        // Pass 1b: Personal vocabulary (2-word joins, exact case normalization, close phonetic match).
        if (personalWords.isNotEmpty()) {
            vocabFixes += applyPersonalVocabulary(segments, personalWords)
        }

        // Pass 2: Deterministic German noun & nominalization capitalization BEFORE grammar check
        // so downstream sentence scoring sees "18 Uhr Abfahrt?" instead of cascading verb noise!
        capFixes += applyGermanNounAndNominalizationCaps(segments, personalWords)

        // Pass 3: German acoustic-grammar & homophone confusion rescoring (`dir/ihr`, `mir/mich`,
        // `den/dem`, `ihn/ihm`, `das/dass`, `seid/seit`, ...).
        if (allowLm) {
            homophoneFixes += applyGrammarAndHomophoneCheck(segments, personalWords)
        }

        val rebuilt = buildString(baseText.length + 8) {
            for (seg in segments) append(seg.text)
        }
        val total = beamSwapped + vocabFixes + capFixes + homophoneFixes
        return RefineResult(
            text = rebuilt,
            replacements = total,
            homophoneFixes = homophoneFixes + beamSwapped,
            vocabularyFixes = vocabFixes,
            capitalizationFixes = capFixes
        )
    }

    private fun selectBestBeamHypothesis(
        primary: String,
        alternatives: List<String>,
        personalWords: Set<String>
    ): String {
        val candidates = (listOf(primary) + alternatives)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(5)
        if (candidates.size <= 1) return primary

        // Only allow beam swaps that preserve approximate word count (faithful transcription guard).
        val baseWords = countWords(primary)
        val safeCandidates = candidates.filter { abs(countWords(it) - baseWords) <= 1 }
        if (safeCandidates.size <= 1) return primary

        val biScores = if (biDeScorer.isReady) biDeScorer.scoreSentences(safeCandidates) else emptyList()
        val hasNeuralScorer = biDeScorer.isReady || typingLM.isReady
        var bestText = primary
        var bestScore = Double.NEGATIVE_INFINITY

        for ((idx, cand) in safeCandidates.withIndex()) {
            // Slight acoustic rank prior (0.0 for rank 0, -0.45 per beam rank step).
            var total = -idx * 0.45
            val bi = biScores.getOrNull(idx)
            if (bi != null) {
                total += bi * 1.35
            } else if (typingLM.isReady) {
                typingLM.scoreClause(cand)?.let { total += it * 0.55 }
            }
            total += scoreGermanGrammarAndLexiconPrior(cand, personalWords, hasNeuralScorer)
            if (total > bestScore) {
                bestScore = total
                bestText = cand
            }
        }
        return bestText
    }

    private data class Segment(var text: String, val isWord: Boolean)

    private fun tokenizePreservingLayout(text: String): List<Segment> {
        val out = ArrayList<Segment>(32)
        var i = 0
        val n = text.length
        while (i < n) {
            val start = i
            if (isWordChar(text[i])) {
                i++
                while (i < n && (isWordChar(text[i]) || (text[i] == '-' && i + 1 < n && isWordChar(text[i + 1])))) {
                    i++
                }
                out.add(Segment(text.substring(start, i), isWord = true))
            } else {
                i++
                while (i < n && !isWordChar(text[i])) {
                    i++
                }
                out.add(Segment(text.substring(start, i), isWord = false))
            }
        }
        return out
    }

    private fun applyLearnedReplacements(
        segments: MutableList<Segment>,
        learned: Map<String, String>
    ): Int {
        var fixes = 0
        var idx = 0
        while (idx < segments.size) {
            val a = segments[idx]
            if (!a.isWord) {
                idx++
                continue
            }
            if (idx + 2 < segments.size && !segments[idx + 1].isWord && segments[idx + 1].text == " " && segments[idx + 2].isWord) {
                val twoKey = "${a.text} ${segments[idx + 2].text}".lowercase()
                val twoTarget = learned[twoKey]
                if (twoTarget != null) {
                    a.text = applyLeadingCaseIfSentenceStart(twoTarget, segments, idx)
                    segments.removeAt(idx + 2)
                    segments.removeAt(idx + 1)
                    fixes++
                    idx++
                    continue
                }
            }
            val oneTarget = learned[a.text.lowercase()]
            if (oneTarget != null && oneTarget != a.text) {
                a.text = applyLeadingCaseIfSentenceStart(oneTarget, segments, idx)
                fixes++
            }
            idx++
        }
        return fixes
    }

    private fun applyPersonalVocabulary(segments: MutableList<Segment>, personalWords: Set<String>): Int {
        val cleanVocab = personalWords.map { it.trim() }.filter { it.length >= 2 }
        if (cleanVocab.isEmpty()) return 0

        val exactByLower = HashMap<String, String>(cleanVocab.size * 2)
        val compactByKey = HashMap<String, String>(cleanVocab.size * 2)
        val phoneticTargets = ArrayList<Pair<String, String>>(cleanVocab.size)

        for (entry in cleanVocab) {
            exactByLower[entry.lowercase()] = entry
            val compact = normalizeCompact(entry)
            if (compact.length >= 4) {
                compactByKey[compact] = entry
            }
            if (entry.length >= 5) {
                phoneticTargets.add(entry to germanPhoneticKey(entry))
            }
        }

        var fixes = 0
        var idx = 0
        while (idx + 2 < segments.size) {
            val a = segments[idx]
            val sep = segments[idx + 1]
            val b = segments[idx + 2]
            if (a.isWord && !sep.isWord && sep.text == " " && b.isWord) {
                val joinedCompact = normalizeCompact(a.text + b.text)
                val target = compactByKey[joinedCompact]
                if (target != null && !target.equals("${a.text} ${b.text}", ignoreCase = false)) {
                    a.text = applyLeadingCaseIfSentenceStart(target, segments, idx)
                    segments.removeAt(idx + 2)
                    segments.removeAt(idx + 1)
                    fixes++
                    idx++
                    continue
                }
            }
            idx++
        }

        for (i in segments.indices) {
            val seg = segments[i]
            if (!seg.isWord) continue
            val word = seg.text
            val lower = word.lowercase()

            val exact = exactByLower[lower]
            if (exact != null) {
                val styled = applyLeadingCaseIfSentenceStart(exact, segments, i)
                if (styled != word) {
                    seg.text = styled
                    fixes++
                }
                continue
            }

            if (word.length < 5 || isCommonGermanWord(word)) continue

            val wordPhonetic = germanPhoneticKey(word)
            var bestMatch: String? = null
            var bestScore = Int.MAX_VALUE
            for ((entry, entryPhonetic) in phoneticTargets) {
                if (abs(entry.length - word.length) > 2) continue
                if (entry.first().lowercaseChar() != word.first().lowercaseChar()) continue
                val dist = levenshtein(lower, entry.lowercase())
                val phoneticDist = levenshtein(wordPhonetic, entryPhonetic)
                val phoneticExact = phoneticDist == 0 && dist <= 2
                val phoneticClose = entry.length >= 7 && phoneticDist <= 1 && dist <= 2
                val nearEdit = dist == 1 && entry.length >= 6
                if (phoneticExact || phoneticClose || nearEdit) {
                    val score = phoneticDist * 2 + dist
                    if (score < bestScore) {
                        bestScore = score
                        bestMatch = entry
                    }
                }
            }
            if (bestMatch != null) {
                val styled = applyLeadingCaseIfSentenceStart(bestMatch, segments, i)
                if (styled != word) {
                    seg.text = styled
                    fixes++
                }
            }
        }

        return fixes
    }

    /**
     * Fixes German noun capitalization mistakes common in ASR:
     * 1. Unambiguous German nouns written lowercase mid-sentence (e.g. `"18 Uhr abfahrt?"` ->
     *    `"18 Uhr Abfahrt?"`, `"19 Uhr ankunft"` -> `"19 Uhr Ankunft"`, `"schönen feierabend"` -> `"Feierabend"`),
     *    UNLESS inside a subordinate `"ihr ... abfahrt"` verb clause!
     * 2. German nominalized infinitives after `zum` / `beim` / `vom` (`"was zum essen holen"` -> `"was zum Essen holen"`).
     */
    private fun applyGermanNounAndNominalizationCaps(
        segments: MutableList<Segment>,
        personalWords: Set<String>
    ): Int {
        val personalLowers = personalWords.mapTo(HashSet()) { it.lowercase() }
        val wordIndices = segments.indices.filter { segments[it].isWord }
        if (wordIndices.isEmpty()) return 0
        var fixes = 0

        for ((pos, segIdx) in wordIndices.withIndex()) {
            val word = segments[segIdx].text
            if (word.isEmpty() || !word[0].isLowerCase()) continue
            val lower = word.lowercase()
            if (lower in personalLowers) continue

            val prevWord = if (pos > 0) segments[wordIndices[pos - 1]].text.lowercase() else null

            // 1. Nominalized verb after "zum" / "beim" / "vom" ("zum essen" -> "zum Essen").
            if (prevWord in NOMINALIZING_PREPOSITIONS && lower in NOMINALIZED_INFINITIVES) {
                segments[segIdx].text = word.replaceFirstChar { it.titlecase() }
                fixes++
                continue
            }

            // 2. Unambiguous strict German noun (either from 210k lexicon or core strict-noun list).
            val canonicalNoun = when {
                !frequency.isEmpty && frequency.isStrictCapitalNoun(word) -> frequency.capitalisedNoun(word)
                lower in BUILTIN_STRICT_NOUNS -> word.replaceFirstChar { it.titlecase() }
                prevWord == "uhr" && !frequency.isEmpty && frequency.capitalisedNoun(word) != null ->
                    frequency.capitalisedNoun(word)
                else -> null
            }
            if (canonicalNoun != null && canonicalNoun != word) {
                // Guard the rare subordinate-clause verb collision ("..., dass ihr um 18 Uhr abfahrt").
                val isSubordinateIhrVerb = lower in SUBORDINATE_IHR_VERB_COLLISIONS &&
                    hasSubordinateConjunctionWithIhrBefore(wordIndices, pos, segments)
                if (!isSubordinateIhrVerb) {
                    segments[segIdx].text = canonicalNoun
                    fixes++
                }
            }
        }
        return fixes
    }

    private fun hasSubordinateConjunctionWithIhrBefore(
        wordIndices: List<Int>,
        targetPos: Int,
        segments: List<Segment>
    ): Boolean {
        val windowStart = (targetPos - 8).coerceAtLeast(0)
        var sawSubordinator = false
        var sawIhr = false
        for (p in windowStart until targetPos) {
            val segIdx = wordIndices[p]
            if (p > windowStart) {
                val fromIdx = (wordIndices[p - 1] + 1).coerceAtMost(segIdx)
                val sep = segments.subList(fromIdx, segIdx).joinToString("") { it.text }
                if (sep.any { it in ".!?\n" }) {
                    sawSubordinator = false
                    sawIhr = false
                }
            }
            val w = segments[segIdx].text.lowercase()
            if (w in SUBORDINATING_CONJUNCTIONS) sawSubordinator = true
            if (sawSubordinator && w == "ihr") sawIhr = true
        }
        return sawSubordinator && sawIhr
    }

    private fun applyGrammarAndHomophoneCheck(
        segments: MutableList<Segment>,
        personalWords: Set<String>
    ): Int {
        val personalLowers = personalWords.mapTo(HashSet()) { it.lowercase() }
        var fixes = 0
        var checked = 0

        for (i in segments.indices) {
            if (checked >= MAX_CONFUSIONS_PER_DICTATION) break
            val seg = segments[i]
            if (!seg.isWord) continue

            val original = seg.text
            val lower = original.lowercase()
            if (lower in personalLowers) continue
            if (original.length >= 2 && original.all { !it.isLetter() || it.isUpperCase() }) continue

            val alts = CONFUSION_MAP[lower] ?: continue
            checked++

            val prefix = buildClauseWindow(segments, i, before = true)
            val suffix = buildClauseWindow(segments, i, before = false)
            if (prefix.isBlank() && suffix.isBlank()) continue

            val sentenceStart = isSentenceStart(segments, i)
            val candWords = ArrayList<String>(1 + alts.size)
            val minGains = ArrayList<Double>(1 + alts.size)
            candWords.add(original)
            minGains.add(0.0)
            for (alt in alts) {
                val formatted = formatHomophoneCase(alt, original, sentenceStart)
                if (formatted != original && formatted !in candWords) {
                    candWords.add(formatted)
                    minGains.add(alt.minGainOverride ?: minLmGainNats)
                }
            }
            if (candWords.size <= 1) continue

            val fullSentences = candWords.map { "$prefix$it$suffix" }

            // 1. Bidirectional P-ELECTRA single-pass score (when installed).
            val biScores = if (biDeScorer.isReady) biDeScorer.scoreSentences(fullSentences) else emptyList()

            // 2. Neural causal LM score (`OpenDictate-DE-38M` over full prefix + candidate + suffix!).
            val lmScores = if (typingLM.isReady) {
                typingLM.scoreCandidates(prefix, candWords, suffix)
            } else {
                emptyList()
            }

            // 3. Morphosyntactic & 3-gram/2-gram German grammar score (works ALWAYS, even without ONNX LM!).
            val hasNeuralScorer = biScores.isNotEmpty() || lmScores.any { it != null }
            val grammarScores = fullSentences.map { scoreGermanGrammarAndLexiconPrior(it, personalWords, hasNeuralScorer) }

            val origTotal = combineScores(biScores.getOrNull(0), lmScores.getOrNull(0), grammarScores[0])
            var bestIdx = -1
            var bestMargin = 0.0

            for (cIdx in 1 until candWords.size) {
                val candTotal = combineScores(biScores.getOrNull(cIdx), lmScores.getOrNull(cIdx), grammarScores[cIdx])
                val gain = candTotal - origTotal
                val required = minGains[cIdx]
                if (gain >= required && (gain - required) >= bestMargin) {
                    bestMargin = gain - required
                    bestIdx = cIdx
                }
            }

            if (bestIdx > 0) {
                seg.text = candWords[bestIdx]
                fixes++
            }
        }
        return fixes
    }

    private fun combineScores(biScore: Double?, lmScore: Double?, grammarPrior: Double): Double {
        var total = grammarPrior
        if (biScore != null) {
            total += biScore * 1.40
        }
        if (lmScore != null) {
            total += lmScore * (if (biScore != null) 0.45 else 1.0)
        }
        return total
    }

    /**
     * Evaluates deterministic German morphosyntactic valence, case agreement, subordinator grammar,
     * and conversational 3-gram/2-gram evidence across a clause so blatant ASR case/homophone
     * mistakes (`"Passt ihr um 18 Uhr Abfahrt?"`, `"ich nehme mich auch frei"`, `"mit den Auto"`,
     * `"kannst du ihn Bescheid sagen"`, `"ich weiß das du..."`, `"seid gestern"`) are caught reliably!
     */
    internal fun scoreGermanGrammarAndLexiconPrior(
        clause: String,
        personalWords: Set<String> = emptySet(),
        hasNeuralScorer: Boolean = false
    ): Double {
        val rawTokens = WORD_WITH_PUNCT_RE.findAll(clause).map { it.value }.toList()
        if (rawTokens.isEmpty()) return 0.0
        val words = ArrayList<String>(rawTokens.size)
        val afterCommaAt = BooleanArray(rawTokens.size + 1)
        var wIdx = 0
        for (tok in rawTokens) {
            if (tok == "," || tok == ";") {
                afterCommaAt[wIdx] = true
            } else if (tok.first().isLetterOrDigit()) {
                words.add(tok)
                wIdx++
            }
        }
        if (words.isEmpty()) return 0.0
        val lowers = words.map { it.lowercase() }
        var score = 0.0

        // 1. Lexicon bigram & trigram fluency bonus (when dictionary is loaded).
        if (!frequency.isEmpty) {
            for (i in 0 until lowers.lastIndex) {
                val bi = frequency.pairCount(lowers[i + 1], lowers[i])
                if (bi > 0) score += 0.32 * log10(1.0 + bi.toDouble())
                if (i > 0) {
                    val tri = frequency.trigramCount(lowers[i + 1], lowers[i - 1], lowers[i])
                    if (tri > 0) score += 0.48 * log10(1.0 + tri.toDouble())
                }
            }
        }

        // 2. German dative verb + 2nd-person direct question/chat valence ("Passt dir ...?" vs "Passt ihr ...?").
        for (i in 0 until lowers.lastIndex) {
            val v = lowers[i]
            val next = lowers[i + 1]
            if (v in DATIVE_IMPERSONAL_VERBS) {
                // "Passt ihr <Noun>" where "ihr" is possessive ("Passt ihr Kleid?") has a noun IMMEDIATELY at i+2;
                // when followed by preposition/time/adverb ("Passt dir um 18 Uhr...", "Passt dir das?"), "dir" strongly dominates!
                val afterNext = lowers.getOrNull(i + 2)
                val followedByPrepOrPronoun = afterNext == null || afterNext in PREPOSITIONS_AND_PARTICLES
                if (next == "dir" && followedByPrepOrPronoun) score += 2.8
                if (next == "ihr" && followedByPrepOrPronoun) score -= 0.9
            }

            // 3. Reflexive dative idioms: "nehme mir ... frei / Zeit / Urlaub / vor" vs wrong "nehme mich ... frei"!
            if (v in NEHMEN_FIRST_PERSON && (next == "mir" || next == "mich")) {
                val tailWindow = lowers.subList(i + 2, min(lowers.size, i + 7))
                val hasDativeObject = tailWindow.any { it in NEHMEN_DATIVE_COMPLEMENTS }
                if (hasDativeObject) {
                    if (next == "mir") score += 3.4 else score -= 2.2
                }
            }

            // 4. Dative-only prepositions ("mit", "nach", "von", "zu", "aus", "bei", "seit") + singular neuter/masc noun:
            //    "mit den Auto / Bahnhof / Zug / Bus / Fahrrad" (WRONG) -> "mit dem Auto / Bahnhof / Zug" (RIGHT)!
            if (v in STRICT_DATIVE_PREPOSITIONS && i + 2 < lowers.size) {
                val det = lowers[i + 1]
                val nounWord = words[i + 2]
                val nounLow = lowers[i + 2]
                if ((det == "dem" || det == "den") && nounWord[0].isUpperCase() && nounLow in SINGULAR_MASC_NEUT_DATIVE_NOUNS) {
                    if (det == "dem") score += 3.1 else score -= 2.0
                }
            }

            // 5. Dative recipient verbs ("Bescheid sagen / geben", "helfen", "danken", "antworten", "schreiben", "schicken"):
            //    "kannst du ihn Bescheid sagen" (WRONG) -> "kannst du ihm Bescheid sagen" (RIGHT)!
            if (next == "ihm" || next == "ihn") {
                val tailWindow = lowers.subList(i + 2, min(lowers.size, i + 7))
                val headWindow = lowers.subList(0, i + 1)
                val isDativeVerbClause = tailWindow.any { it in DATIVE_RECIPIENT_MARKERS } ||
                    headWindow.any { it in DATIVE_RECIPIENT_VERBS }
                if (isDativeVerbClause) {
                    if (next == "ihm") score += 3.0 else score -= 1.8
                }
            }

            // 6. Temporal preposition "seit" vs 2nd-person plural verb "seid" &
            // 7. Subordinating conjunction "dass" vs article/pronoun "das":
            //    When a neural LM is active, let its log-likelihood + minLmGainNats govern standard
            //    homophones so weak LM preferences are never overridden; when running offline without
            //    a neural LM, apply deterministic German grammar constraints directly!
            if (!hasNeuralScorer) {
                if ((v == "seit" || v == "seid") && next in TEMPORAL_MARKERS_AFTER_SEIT) {
                    if (v == "seit") score += 3.6 else score -= 2.5
                }
                if (v == "ihr" && (next == "seid" || next == "seit")) {
                    if (next == "seid") score += 3.6 else score -= 2.5
                }
                if (v in DASS_TRIGGER_VERBS && (next == "dass" || next == "das")) {
                    val after = lowers.getOrNull(i + 2)
                    if (after in SUBJECT_PRONOUNS_AFTER_DASS) {
                        if (next == "dass") score += 3.4 else score -= 2.0
                    }
                }
                if (afterCommaAt[i] && (v == "dass" || v == "das") && next in SUBJECT_PRONOUNS_AFTER_DASS) {
                    val afterPronoun = words.getOrNull(i + 2)
                    val isPossessiveIhrBeforeNoun = next == "ihr" && afterPronoun != null && afterPronoun[0].isUpperCase()
                    if (!isPossessiveIhrBeforeNoun) {
                        if (v == "dass") score += 3.2 else score -= 1.8
                    }
                }
            }
        }

        // Personal vocabulary bonus.
        for (pw in personalWords) {
            if (words.any { it == pw }) score += 1.5
        }
        return score
    }

    private fun buildClauseWindow(segments: List<Segment>, index: Int, before: Boolean): String {
        val sb = StringBuilder()
        var wordCount = 0
        if (before) {
            val collected = ArrayList<String>(CONTEXT_WORDS_EACH_SIDE * 2)
            var j = index - 1
            while (j >= 0 && wordCount < CONTEXT_WORDS_EACH_SIDE) {
                val s = segments[j]
                if (!s.isWord && s.text.any { it == '.' || it == '!' || it == '?' || it == '\n' }) {
                    break
                }
                collected.add(s.text)
                if (s.isWord) wordCount++
                j--
            }
            for (k in collected.indices.reversed()) sb.append(collected[k])
        } else {
            var j = index + 1
            while (j < segments.size && wordCount < CONTEXT_WORDS_EACH_SIDE) {
                val s = segments[j]
                sb.append(s.text)
                if (s.isWord) {
                    wordCount++
                } else if (s.text.any { it == '.' || it == '!' || it == '?' || it == '\n' }) {
                    break
                }
                j++
            }
        }
        return sb.toString()
    }

    private fun isSentenceStart(segments: List<Segment>, index: Int): Boolean {
        for (j in index - 1 downTo 0) {
            val t = segments[j].text.trim()
            if (t.isEmpty()) continue
            val last = t.last()
            return last == '.' || last == '!' || last == '?' || last == '\n'
        }
        return true
    }

    private fun applyLeadingCaseIfSentenceStart(entry: String, segments: List<Segment>, index: Int): String {
        if (entry.isEmpty()) return entry
        if (entry.drop(1).any { it.isUpperCase() }) return entry
        return if (isSentenceStart(segments, index) && entry[0].isLowerCase()) {
            entry.replaceFirstChar { it.titlecase() }
        } else {
            entry
        }
    }

    private fun formatHomophoneCase(alt: HomophoneAlt, original: String, sentenceStart: Boolean): String {
        return when {
            alt.forceCapitalize -> alt.word
            sentenceStart -> alt.word.replaceFirstChar { it.titlecase() }
            else -> alt.word
        }
    }

    private fun isCommonGermanWord(word: String): Boolean {
        if (frequency.isEmpty) return false
        return frequency.count(word) >= COMMON_WORD_MIN_FREQ
    }

    companion object {
        const val DEFAULT_MIN_LM_GAIN_NATS = 2.0
        private const val MAX_CONFUSIONS_PER_DICTATION = 14
        private const val CONTEXT_WORDS_EACH_SIDE = 10
        private const val COMMON_WORD_MIN_FREQ = 500
        private val WORD_WITH_PUNCT_RE = Regex("[A-Za-zÄÖÜäöüß0-9'-]+|[,.!?;:]")

        private val NOMINALIZING_PREPOSITIONS = setOf("zum", "beim", "vom")
        private val NOMINALIZED_INFINITIVES = setOf(
            "essen", "trinken", "schlafen", "arbeiten", "schreiben", "lesen", "lernen",
            "spielen", "kochen", "einkaufen", "mitnehmen", "abholen", "trainieren",
            "schwimmen", "laufen", "fahren", "feiern", "telefonieren", "diktieren", "tippen"
        )

        private val BUILTIN_STRICT_NOUNS = setOf(
            "abfahrt", "ankunft", "feierabend", "urlaub", "wochenende", "bahnhof",
            "hauptbahnhof", "flughafen", "geburtstag", "frühstück", "termin", "nachricht",
            "tastatur", "rechnung", "vertrag", "problem", "entscheidung", "verantwortung",
            "entschuldigung", "besprechung", "wohnung", "adresse", "uhrzeit"
        )

        private val SUBORDINATE_IHR_VERB_COLLISIONS = setOf("abfahrt")
        private val SUBORDINATING_CONJUNCTIONS = setOf(
            "dass", "wenn", "weil", "ob", "wann", "wo", "sobald", "bevor", "nachdem", "falls", "damit"
        )

        private val DATIVE_IMPERSONAL_VERBS = setOf(
            "passt", "gefällt", "hilft", "reicht", "gehört", "schmeckt", "fehlt", "tut", "geht", "steht"
        )
        private val PREPOSITIONS_AND_PARTICLES = setOf(
            "um", "am", "im", "in", "auf", "für", "mit", "bei", "ab", "bis", "heute", "morgen",
            "nächste", "nächsten", "nächstes", "das", "es", "gut", "auch", "noch", "schon", "so"
        )

        private val NEHMEN_FIRST_PERSON = setOf("nehme", "nehm", "nahm")
        private val NEHMEN_DATIVE_COMPLEMENTS = setOf(
            "frei", "urlaub", "zeit", "vor", "herzen", "übel", "mit"
        )

        private val STRICT_DATIVE_PREPOSITIONS = setOf("mit", "nach", "von", "zu", "aus", "bei", "seit")
        private val SINGULAR_MASC_NEUT_DATIVE_NOUNS = setOf(
            "auto", "zug", "bus", "fahrrad", "rad", "flugzeug", "taxi", "wagen", "handy",
            "telefon", "laptop", "rechner", "essen", "frühstück", "büro", "haus", "bahnhof",
            "flughafen", "arzt", "chef", "kunden", "freund", "bruder", "vater", "team", "treffen"
        )

        private val DATIVE_RECIPIENT_MARKERS = setOf(
            "bescheid", "recht", "dank", "danke", "zeit", "geld", "nachricht", "link", "antwort"
        )
        private val DATIVE_RECIPIENT_VERBS = setOf(
            "sage", "sagen", "sag", "gebe", "geben", "gib", "helfe", "helfen", "hilf",
            "antworte", "antworten", "schreibe", "schreiben", "schicke", "schicken", "danke", "danken"
        )

        private val TEMPORAL_MARKERS_AFTER_SEIT = setOf(
            "gestern", "heute", "morgen", "montag", "dienstag", "mittwoch", "donnerstag",
            "freitag", "samstag", "sonntag", "wochen", "monaten", "jahren", "stunden",
            "minuten", "tagen", "wann", "einem", "einer", "zwei", "drei", "vier", "fünf",
            "dem", "kurzem", "langem", "längerem", "früh"
        )

        private val DASS_TRIGGER_VERBS = setOf(
            "weiß", "weiss", "glaube", "glaub", "denke", "denk", "hoffe", "finde", "find",
            "sage", "sagte", "meine", "sehe", "merke", "stimmt", "schön", "gut", "wichtig", "klar"
        )
        private val SUBJECT_PRONOUNS_AFTER_DASS = setOf(
            "ich", "du", "er", "sie", "es", "wir", "ihr", "man", "jemand", "niemand"
        )

        /**
         * German acoustic & morphosyntactic confusion pairs where Parakeet frequently picks the
         * wrong homophone or assimilated case form (`Pass[t d]ir` -> `Passt ihr`, `mir` <-> `mich`,
         * `den` <-> `dem`, `ihn` <-> `ihm`).
         */
        internal val CONFUSION_MAP: Map<String, List<HomophoneAlt>> = mapOf(
            "das" to listOf(HomophoneAlt("dass")),
            "dass" to listOf(HomophoneAlt("das")),
            "seid" to listOf(HomophoneAlt("seit")),
            "seit" to listOf(HomophoneAlt("seid")),
            "ihr" to listOf(HomophoneAlt("dir", minGainOverride = 2.4)),
            "dir" to listOf(HomophoneAlt("ihr", minGainOverride = 2.8)),
            "mich" to listOf(HomophoneAlt("mir", minGainOverride = 2.4)),
            "mir" to listOf(HomophoneAlt("mich", minGainOverride = 2.6)),
            "den" to listOf(HomophoneAlt("dem", minGainOverride = 2.3), HomophoneAlt("denn", minGainOverride = 2.3)),
            "dem" to listOf(HomophoneAlt("den", minGainOverride = 2.5)),
            "denn" to listOf(HomophoneAlt("den", minGainOverride = 2.3)),
            "ihn" to listOf(HomophoneAlt("ihm", minGainOverride = 2.3), HomophoneAlt("in", minGainOverride = 2.4)),
            "ihm" to listOf(HomophoneAlt("ihn", minGainOverride = 2.5), HomophoneAlt("im", minGainOverride = 2.4)),
            "im" to listOf(HomophoneAlt("ihm", minGainOverride = 2.4)),
            "in" to listOf(HomophoneAlt("ihn", minGainOverride = 2.4)),
            "wen" to listOf(HomophoneAlt("wenn")),
            "wenn" to listOf(HomophoneAlt("wen")),
            "wieder" to listOf(HomophoneAlt("wider")),
            "wider" to listOf(HomophoneAlt("wieder")),
            "isst" to listOf(HomophoneAlt("ist")),
            "ist" to listOf(HomophoneAlt("isst")),
            "viel" to listOf(HomophoneAlt("fiel")),
            "fiel" to listOf(HomophoneAlt("viel")),
            "wahr" to listOf(HomophoneAlt("war")),
            "war" to listOf(HomophoneAlt("wahr")),
            "man" to listOf(HomophoneAlt("Mann", forceCapitalize = true)),
            "mann" to listOf(HomophoneAlt("man")),
            "tot" to listOf(HomophoneAlt("Tod", forceCapitalize = true)),
            "tod" to listOf(HomophoneAlt("tot")),
            "mehr" to listOf(HomophoneAlt("Meer", forceCapitalize = true)),
            "meer" to listOf(HomophoneAlt("mehr")),
            "mal" to listOf(HomophoneAlt("Mahl", forceCapitalize = true)),
            "mahl" to listOf(HomophoneAlt("mal")),
            "saite" to listOf(HomophoneAlt("Seite", forceCapitalize = true)),
            "seite" to listOf(HomophoneAlt("Saite", forceCapitalize = true)),
            "lid" to listOf(HomophoneAlt("Lied", forceCapitalize = true)),
            "lied" to listOf(HomophoneAlt("Lid", forceCapitalize = true)),
            "rad" to listOf(HomophoneAlt("Rat", forceCapitalize = true)),
            "rat" to listOf(HomophoneAlt("Rad", forceCapitalize = true)),
            "leere" to listOf(HomophoneAlt("Lehre", forceCapitalize = true)),
            "lehre" to listOf(HomophoneAlt("Leere", forceCapitalize = true)),
            "mine" to listOf(HomophoneAlt("Miene", forceCapitalize = true)),
            "miene" to listOf(HomophoneAlt("Mine", forceCapitalize = true)),
            "waise" to listOf(HomophoneAlt("Weise", forceCapitalize = true)),
            "weise" to listOf(HomophoneAlt("Waise", forceCapitalize = true))
        )

        // Backwards-compatible alias for unit tests referencing HOMOPHONE_MAP.
        internal val HOMOPHONE_MAP: Map<String, List<HomophoneAlt>> get() = CONFUSION_MAP

        private fun countWords(text: String): Int =
            text.split(Regex("\\s+")).count { it.any { ch -> ch.isLetterOrDigit() } }

        private fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'

        private fun normalizeCompact(text: String): String =
            text.lowercase().filter { it.isLetterOrDigit() }

        internal fun germanPhoneticKey(word: String): String {
            var s = word.lowercase()
                .replace("sch", "S")
                .replace("ph", "f")
                .replace("ck", "k")
                .replace("tz", "z")
                .replace("dt", "t")
                .replace("ie", "i")
                .replace("ei", "ai")
                .replace("äu", "eu")
                .replace("ä", "e")
                .replace("ö", "o")
                .replace("ü", "u")
                .replace("ß", "s")
                .replace("v", "f")
                .replace("c", "k")
                .replace("y", "i")
                .replace("-", "")
            val sb = StringBuilder(s.length)
            var prev = '\u0000'
            for (ch in s) {
                if (ch != prev) {
                    sb.append(ch)
                    prev = ch
                }
            }
            return sb.toString()
        }

        private fun levenshtein(a: String, b: String): Int {
            val m = a.length
            val n = b.length
            if (m == 0) return n
            if (n == 0) return m
            var prev = IntArray(n + 1) { it }
            var curr = IntArray(n + 1)
            for (i in 1..m) {
                curr[0] = i
                val ca = a[i - 1]
                for (j in 1..n) {
                    val cost = if (ca == b[j - 1]) 0 else 1
                    curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[n]
        }
    }
}
