package app.opendictate.android.core

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

data class Suggestions(
    val typed: String,
    val best: String? = null,
    val second: String? = null,
    val replacesOnSpace: Boolean = false,
    val candidatesForRetroactive: List<String> = emptyList()
) {
    companion object {
        val NONE = Suggestions("")
    }
}

/**
 * German-first QWERTZ autocorrection engine combining:
 * - Hex 1.0.6 structural token guards (`TokenPolicy`)
 * - Spatial QWERTZ neighbor-key + umlaut edit distance
 * - Wortschatz Leipzig 50k unigrams + 100k bigrams
 * - Optional sentence-context `TypingLanguageModel` (our DACH ONNX LM once installed)
 */
class AutocorrectEngine(
    private val frequency: WordFrequency = WordFrequency(),
    private val ownWords: MutableSet<String> = LinkedHashSet(),
    var typingLM: TypingLanguageModel = NoOpTypingLanguageModel
) {
    fun rememberOwnWord(word: String) {
        val clean = word.trim()
        if (clean.length >= 2) ownWords.add(clean)
    }

    fun suggestions(
        word: String,
        previousWord: String? = null,
        leftContext: String? = null,
        allowAutocorrect: Boolean = true,
        useNeuralLm: Boolean = true
    ): Suggestions {
        if (word.isEmpty() || word.none { it.isLetter() }) return Suggestions.NONE
        if (!allowAutocorrect || TokenPolicy.shouldSkipAutocorrect(word)) {
            return Suggestions(typed = word)
        }
        val ownMatch = ownWords.firstOrNull { it.equals(word, ignoreCase = true) }
        if (ownMatch != null) {
            return Suggestions(typed = word, candidatesForRetroactive = listOf(ownMatch))
        }

        val known = frequency.isKnown(word)
        if (known) {
            // Capitalize German nouns after articles or strong bigram backing ("eine stunde" -> "Stunde").
            val noun = frequency.capitalisedNoun(word)
            if (noun != null && noun != word) {
                val afterArticle = previousWord != null && (
                    ARTICLES.contains(previousWord.lowercase()) ||
                        frequency.pairCount(noun, previousWord) >= BACKING_NOUN
                    )
                return Suggestions(
                    typed = word,
                    best = noun,
                    replacesOnSpace = afterArticle,
                    candidatesForRetroactive = listOf(word, noun)
                )
            }
            // Keep nearby valid words for retroactive t-1 repair (e.g. "im" vs "um", "das" vs "dass").
            val retroPool = collectRetroPool(word)
            return Suggestions(typed = word, candidatesForRetroactive = retroPool)
        }

        return rankCandidates(word, previousWord, leftContext, useNeuralLm)
    }

    private fun collectRetroPool(word: String): List<String> {
        if (word.length < 2 || word.length > 8) return listOf(word)
        val pool = LinkedHashSet<String>()
        pool.add(word)
        for (cand in frequency.nearby(word, maxResults = 24)) {
            if (cand.equals(word, ignoreCase = true)) continue
            if (cost(word, cand) <= 1.0 && frequency.count(cand) >= 50) {
                pool.add(matchingCase(cand, word))
                if (pool.size >= 6) break
            }
        }
        return pool.toList()
    }

    private fun rankCandidates(
        word: String,
        previousWord: String?,
        leftContext: String?,
        useNeuralLm: Boolean
    ): Suggestions {
        val farthest = max(1.5, word.length / 3.0)
        val raw = LinkedHashSet<String>()

        for (own in ownWords) {
            if (abs(own.length - word.length) <= 1 && cost(word, own) <= 1.0) {
                raw.add(own)
            }
        }
        for (cand in frequency.nearby(word)) {
            val cased = matchingCase(cand, word)
            if (cased != word && cost(word, cased) <= farthest) {
                raw.add(cased)
            }
        }

        // Stage 1 (< 1 ms): fast edit distance + Wortschatz unigram/bigram ranking.
        val scored = ArrayList<ScoredCandidate>(raw.size + 1)
        for (cand in raw) {
            val d = cost(word, cand)
            val isOwn = ownWords.any { it.equals(cand, ignoreCase = true) }
            val s = scoreCandidateFast(cand, d, isOwn, previousWord)
            scored.add(ScoredCandidate(cand, d, s))
        }

        val split = missedSpaceSplit(word)
        if (split != null && scored.none { it.word.equals(split.text, ignoreCase = true) }) {
            val splitCost = if (word.first().isLowerCase() && word.length <= 9 && split.shortest >= 3) 0.5 else 1.25
            val s = scoreSplit(split.text, splitCost)
            scored.add(ScoredCandidate(split.text, splitCost, s))
        }

        if (scored.isEmpty()) return Suggestions(typed = word, candidatesForRetroactive = listOf(word))
        scored.sortBy { it.score }

        // Stage 2 (bounded): only re-rank the top LM_RERANK_TOP_K candidates with the neural LM.
        if (useNeuralLm && typingLM.isReady && !leftContext.isNullOrBlank()) {
            val limit = min(LM_RERANK_TOP_K, scored.size)
            for (i in 0 until limit) {
                val item = scored[i]
                val ll = typingLM.scoreClause("$leftContext${item.word}")
                if (ll != null) {
                    scored[i] = item.copy(score = item.score - 0.15 * ll.coerceIn(-12.0, 0.0))
                }
            }
            scored.subList(0, limit).sortBy { it.score }
        }

        val top = scored[0]
        val second = scored.getOrNull(1)
        val clearlyBest = second == null || (second.score - top.score >= 0.25)
        val confident = word.length >= 3 && top.cost <= 1.0 && (clearlyBest || top.cost <= 0.5)
        val retroPool = buildList {
            add(top.word)
            add(word)
            for (c in scored.drop(1).take(4)) add(c.word)
        }.distinct().take(6)

        return Suggestions(
            typed = word,
            best = top.word,
            second = second?.word,
            replacesOnSpace = confident,
            candidatesForRetroactive = retroPool
        )
    }

    private fun scoreCandidateFast(
        candidate: String,
        editCost: Double,
        isOwn: Boolean,
        previousWord: String?
    ): Double {
        if (isOwn || frequency.isEmpty) return editCost
        val count = frequency.count(candidate)
        var s = editCost - 0.25 * log10(1.0 + count.toDouble()) + if (count == 0) 1.0 else 0.0
        if (previousWord != null) {
            val pair = frequency.pairCount(candidate, previousWord)
            if (pair > 0) s -= 0.25 * log10(1.0 + pair.toDouble())
        }
        return s
    }

    private fun scoreSplit(splitText: String, editCost: Double): Double {
        val parts = splitText.split(' ')
        if (parts.size != 2 || frequency.isEmpty) return editCost
        val pair = frequency.pairCount(parts[1], parts[0])
        if (pair <= 0) return editCost
        val rarer = min(frequency.count(parts[0]), frequency.count(parts[1]))
        return editCost - 0.25 * log10(1.0 + rarer.toDouble()) - 0.25 * log10(1.0 + pair.toDouble())
    }

    private fun missedSpaceSplit(word: String): SplitCandidate? {
        if (word.length < 4 || '-' in word) return null
        val cuts = (2..(word.length - 2)).sortedBy { abs(2 * it - word.length) }
        for (cut in cuts) {
            val left = word.substring(0, cut)
            val right = word.substring(cut)
            if (frequency.isKnown(left) && frequency.isKnown(right)) {
                return SplitCandidate("$left $right", min(left.length, right.length))
            }
        }
        return null
    }

    private data class ScoredCandidate(val word: String, val cost: Double, val score: Double)
    private data class SplitCandidate(val text: String, val shortest: Int)

    companion object {
        const val BACKING_NOUN = 100
        const val LM_RERANK_TOP_K = 3

        val ARTICLES = setOf(
            "ein", "eine", "einen", "einem", "einer", "eines",
            "ne", "nen", "nem", "ner",
            "kein", "keine", "keinen", "keinem", "keiner",
            "im", "am", "zum", "zur", "vom", "beim", "ins", "ans",
            "jede", "jeden", "jedem", "jeder"
        )

        private val ROWS = listOf(
            "qwertzuiopü",
            "asdfghjklöä",
            "yxcvbnmß"
        )
        private val ROW_START = doubleArrayOf(0.0, 0.0, 1.5)

        fun currentWordBefore(text: String?): String {
            if (text.isNullOrEmpty()) return ""
            var i = text.length
            while (i > 0 && (text[i - 1].isLetter() || text[i - 1] == '-')) i--
            return text.substring(i)
        }

        fun previousWordBefore(text: String?): String? {
            if (text.isNullOrEmpty()) return null
            val current = currentWordBefore(text)
            var end = text.length - current.length
            if (end <= 0 || text[end - 1] != ' ') return null
            while (end > 0 && text[end - 1] == ' ') end--
            var start = end
            while (start > 0 && (text[start - 1].isLetter() || text[start - 1] == '-')) start--
            return if (start < end) text.substring(start, end) else null
        }

        fun matchingCase(candidate: String, typed: String): String {
            if (typed.isEmpty() || candidate.isEmpty()) return candidate
            return if (typed.first().isUpperCase() && candidate.first().isLowerCase()) {
                candidate.first().uppercaseChar() + candidate.substring(1)
            } else {
                candidate
            }
        }

        fun base(c: Char): Char = when (c.lowercaseChar()) {
            'ä' -> 'a'
            'ö' -> 'o'
            'ü' -> 'u'
            'ß' -> 's'
            else -> c.lowercaseChar()
        }

        private fun position(c: Char): Pair<Int, Int>? {
            val lc = c.lowercaseChar()
            for ((r, row) in ROWS.withIndex()) {
                val idx = row.indexOf(lc)
                if (idx >= 0) return r to idx
            }
            return null
        }

        fun areNeighbours(a: Char, b: Char): Boolean {
            val (r1, c1) = position(a) ?: return false
            val (r2, c2) = position(b) ?: return false
            val col1 = c1 + ROW_START[r1]
            val col2 = c2 + ROW_START[r2]
            return abs(r1 - r2) <= 1 && abs(col1 - col2) <= 1.0
        }

        fun neighbours(c: Char): List<Char> {
            val lc = c.lowercaseChar()
            return ROWS.flatMap { it.toList() }.filter { it != lc && areNeighbours(lc, it) }
        }

        fun substitutionCost(a: Char, b: Char): Double = when {
            a == b -> 0.0
            base(a) == base(b) -> 0.25
            areNeighbours(a, b) -> 0.5
            else -> 1.0
        }

        /** Damerau-Levenshtein distance with half-cost QWERTZ neighbor slips & umlaut folding. */
        fun cost(typed: String, candidate: String): Double {
            val a = typed.lowercase()
            val b = candidate.lowercase()
            if (a.isEmpty() || b.isEmpty()) return max(a.length, b.length).toDouble()
            val dp = Array(a.length + 1) { DoubleArray(b.length + 1) }
            for (i in 0..a.length) dp[i][0] = i.toDouble()
            for (j in 0..b.length) dp[0][j] = j.toDouble()
            for (i in 1..a.length) {
                for (j in 1..b.length) {
                    val sub = dp[i - 1][j - 1] + substitutionCost(a[i - 1], b[j - 1])
                    var best = min(min(dp[i - 1][j] + 1.0, dp[i][j - 1] + 1.0), sub)
                    if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                        best = min(best, dp[i - 2][j - 2] + 0.75)
                    }
                    dp[i][j] = best
                }
            }
            return dp[a.length][b.length]
        }
    }
}
