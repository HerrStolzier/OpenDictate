package app.opendictate.android.core

import kotlin.math.log10

/**
 * Hex-1.0.6-style retroactive `t-1` word repair:
 * - Caches up to 6 candidates when word `t-1` commits on Space.
 * - Evaluates whether word `t` (plus optional neural LM / bigram context) strongly
 *   favors a nearby alternative for `t-1` (e.g. "I came form the" -> "I came from the"
 *   or "ich kam vom der" -> "ich kam von der").
 * - Enforces strict pre-flight host-text equality before modifying the field.
 * - Supports 1-tap Backspace undo and session suppression so rejected fixes never repeat.
 */
class RetroactiveRepair(
    private val frequency: WordFrequency = WordFrequency(),
    var typingLM: TypingLanguageModel = NoOpTypingLanguageModel,
    private val lmMarginNats: Double = 3.0,
    private val bigramRatioThreshold: Double = 12.0
) {
    data class Snapshot(
        val prefixBeforeWord: String,
        val committedWord: String,
        val candidates: List<String>,
        val timestampMs: Long
    )

    data class RepairAction(
        val deleteChars: Int,
        val replacement: String,
        val undo: UndoUnit
    )

    data class UndoUnit(
        val wrongWord: String,
        val fixedWord: String,
        val nextWord: String,
        val expectedTextAfterRepair: String,
        val restoreText: String,
        val deleteCountOnUndo: Int
    )

    private var lastSnapshot: Snapshot? = null
    private var liveUndo: UndoUnit? = null
    private val suppressed = LinkedHashSet<Pair<String, String>>()

    @Synchronized
    fun clear() {
        lastSnapshot = null
        liveUndo = null
    }

    @Synchronized
    fun recordCommittedWord(
        prefixBeforeWord: String,
        committedWord: String,
        candidates: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        liveUndo = null
        if (committedWord.length < 2 || TokenPolicy.shouldSkipAutocorrect(committedWord)) {
            lastSnapshot = null
            return
        }
        val pool = candidates.filter { it != committedWord && it.isNotBlank() }.distinct().take(6)
        lastSnapshot = if (pool.isEmpty()) {
            null
        } else {
            Snapshot(prefixBeforeWord, committedWord, pool, nowMs)
        }
    }

    /**
     * Evaluates whether committing `nextWord` (followed by `trailingSeparator`, typically `" "`)
     * justifies retroactively replacing `t-1`. `currentTextBeforeCursor` must end with
     * `snapshot.committedWord + " " + nextWord + trailingSeparator`.
     */
    @Synchronized
    fun evaluate(
        currentTextBeforeCursor: String,
        nextWord: String,
        trailingSeparator: String = " ",
        nowMs: Long = System.currentTimeMillis()
    ): RepairAction? {
        val snap = lastSnapshot ?: return null
        lastSnapshot = null
        if (nowMs - snap.timestampMs > MAX_AGE_MS) return null
        if (nextWord.isBlank() || TokenPolicy.shouldSkipAutocorrect(nextWord)) return null

        val expectedTail = "${snap.committedWord} $nextWord$trailingSeparator"
        if (!currentTextBeforeCursor.endsWith(expectedTail)) return null

        val prefix = currentTextBeforeCursor.dropLast(expectedTail.length)
        val prevOfPrev = AutocorrectEngine.currentWordBefore(prefix.trimEnd())

        val eligible = snap.candidates.filter { cand ->
            !suppressed.contains(snap.committedWord.lowercase() to cand.lowercase()) &&
                AutocorrectEngine.cost(snap.committedWord, cand) <= 1.0
        }
        if (eligible.isEmpty()) return null

        // Score the original word + top-K candidates together in one batched LM call.
        val lmReady = typingLM.isReady
        val lmLimit = minOf(eligible.size, MAX_LM_CANDIDATES)
        val lmScores = if (lmReady) {
            val batchWords = ArrayList<String>(1 + lmLimit)
            batchWords.add(snap.committedWord)
            for (i in 0 until lmLimit) batchWords.add(eligible[i])
            typingLM.scoreCandidates(prefix, batchWords, suffix = " $nextWord")
        } else {
            emptyList()
        }
        val wrongLmScore = lmScores.firstOrNull()

        var bestCandidate: String? = null
        var bestGain = 0.0

        for ((idx, cand) in eligible.withIndex()) {
            val candLmScore = if (idx < lmLimit) lmScores.getOrNull(idx + 1) else null
            val gain = scoreGain(prefix, prevOfPrev, snap.committedWord, cand, nextWord, wrongLmScore, candLmScore)
            if (gain > bestGain) {
                bestGain = gain
                bestCandidate = cand
            }
        }

        val chosen = bestCandidate ?: return null
        val replacement = "$chosen $nextWord$trailingSeparator"
        val undo = UndoUnit(
            wrongWord = snap.committedWord,
            fixedWord = chosen,
            nextWord = nextWord,
            expectedTextAfterRepair = prefix + replacement,
            restoreText = expectedTail,
            deleteCountOnUndo = replacement.length
        )
        liveUndo = undo
        return RepairAction(
            deleteChars = expectedTail.length,
            replacement = replacement,
            undo = undo
        )
    }

    private fun scoreGain(
        prefix: String,
        prevOfPrev: String,
        wrong: String,
        candidate: String,
        nextWord: String,
        wrongLmScore: Double?,
        candLmScore: Double?
    ): Double {
        if (wrongLmScore != null && candLmScore != null) {
            val delta = candLmScore - wrongLmScore
            return if (delta >= lmMarginNats) delta else 0.0
        }
        if (frequency.isEmpty) return 0.0
        val wrongForward = frequency.pairCount(nextWord, wrong)
        val candForward = frequency.pairCount(nextWord, candidate)
        if (candForward < MIN_FORWARD_BIGRAM) return 0.0

        val wrongBack = if (prevOfPrev.isNotEmpty()) frequency.pairCount(wrong, prevOfPrev) else 0
        val candBack = if (prevOfPrev.isNotEmpty()) frequency.pairCount(candidate, prevOfPrev) else 0

        val forwardRatio = (candForward + 1.0) / (wrongForward + 1.0)
        val backRatio = if (prevOfPrev.isNotEmpty() && (candBack > 0 || wrongBack > 0)) {
            (candBack + 1.0) / (wrongBack + 1.0)
        } else {
            1.0
        }
        if (forwardRatio >= bigramRatioThreshold && backRatio >= 0.8) {
            return log10(forwardRatio) + log10(backRatio.coerceAtLeast(1.0))
        }
        return 0.0
    }

    /**
     * Called on immediate Backspace after a retroactive repair.
     * Restores the original text and suppresses this pair for the rest of the session.
     */
    @Synchronized
    fun consumeUndoIfApplicable(currentTextBeforeCursor: String): UndoUnit? {
        val undo = liveUndo ?: return null
        liveUndo = null
        if (!currentTextBeforeCursor.endsWith(undo.expectedTextAfterRepair.takeLast(undo.deleteCountOnUndo))) {
            return null
        }
        if (suppressed.size >= MAX_SUPPRESSED) {
            suppressed.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
        }
        suppressed.add(undo.wrongWord.lowercase() to undo.fixedWord.lowercase())
        return undo
    }

    @Synchronized
    fun clearUndo() {
        liveUndo = null
    }

    companion object {
        private const val MAX_AGE_MS = 5_000L
        private const val MAX_SUPPRESSED = 16
        private const val MIN_FORWARD_BIGRAM = 200
        const val MAX_LM_CANDIDATES = 3
    }
}
