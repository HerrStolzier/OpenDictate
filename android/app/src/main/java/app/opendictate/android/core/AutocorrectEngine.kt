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
    val isNextWordPrediction: Boolean = false,
    val candidatesForRetroactive: List<String> = emptyList()
) {
    companion object {
        val NONE = Suggestions("")
    }
}

/**
 * German-first QWERTZ autocorrection, completion, and next-word engine combining:
 * - Structural token guards (`TokenPolicy`)
 * - Spatial QWERTZ neighbor-key + umlaut edit distance with strict max-cost cutoff
 * - Wortschatz Leipzig 50k unigrams + 100k bigrams + fast prefix completions
 * - Rare-word contextual alternatives (e.g. `kein Proben` -> `Problem`)
 * - Inline emoji & `:shortcode` suggestions (`feuer` / `:fire` -> `🔥`)
 * - Personal dictionary + "never suggest" blocklist
 * - Optional sentence-context `TypingLanguageModel` (OpenDictate-DE-38M ONNX)
 */
class AutocorrectEngine(
    private val frequency: WordFrequency = WordFrequency(),
    private val ownWords: MutableSet<String> = LinkedHashSet(),
    private val blockedWords: MutableSet<String> = LinkedHashSet(),
    var typingLM: TypingLanguageModel = NoOpTypingLanguageModel
) {
    fun rememberOwnWord(word: String) {
        val clean = word.trim()
        if (clean.length >= 2) {
            ownWords.add(clean)
            blockedWords.remove(clean.lowercase())
        }
    }

    fun blockWord(word: String) {
        val clean = word.trim().lowercase()
        if (clean.length >= 2) {
            blockedWords.add(clean)
            ownWords.removeAll { it.equals(clean, ignoreCase = true) }
        }
    }

    fun isBlocked(word: String): Boolean = blockedWords.contains(word.lowercase())

    fun ownWordsSnapshot(): Set<String> = ownWords.toSet()

    fun blockedWordsSnapshot(): Set<String> = blockedWords.toSet()

    fun clearLearned() {
        ownWords.clear()
        blockedWords.clear()
    }

    fun suggestions(
        word: String,
        previousWord: String? = null,
        leftContext: String? = null,
        allowAutocorrect: Boolean = true,
        useNeuralLm: Boolean = true
    ): Suggestions {
        // Shortcode emoji trigger (e.g. ":fire" -> "🔥").
        if (word.startsWith(":") && word.length >= 3) {
            val emoji = EmojiCatalog.suggestForWord(word)
            if (emoji != null) {
                return Suggestions(typed = word, best = emoji, replacesOnSpace = true)
            }
            return Suggestions(typed = word)
        }

        // Empty current word right after Space -> offer next-word predictions from Wortschatz bigrams.
        if (word.isEmpty()) {
            if (!allowAutocorrect || previousWord.isNullOrBlank()) return Suggestions.NONE
            val next = frequency.nextWords(previousWord, maxResults = 3)
                .filterNot { isBlocked(it) }
            if (next.isEmpty()) return Suggestions.NONE
            return Suggestions(
                typed = next[0],
                best = next.getOrNull(1),
                second = next.getOrNull(2),
                replacesOnSpace = false,
                isNextWordPrediction = true
            )
        }

        if (word.none { it.isLetter() }) return Suggestions.NONE
        if (!allowAutocorrect || TokenPolicy.shouldSkipAutocorrect(word)) {
            return Suggestions(typed = word)
        }
        val ownMatch = ownWords.firstOrNull { it.equals(word, ignoreCase = true) }
        if (ownMatch != null) {
            return Suggestions(typed = word, candidatesForRetroactive = listOf(ownMatch))
        }

        val inlineEmoji = EmojiCatalog.suggestForWord(word)
        val known = frequency.isKnown(word)
        if (known) {
            return suggestionsForKnownWord(word, previousWord, inlineEmoji)
        }

        return rankCandidates(word, previousWord, leftContext, useNeuralLm, inlineEmoji)
    }

    private fun suggestionsForKnownWord(
        word: String,
        previousWord: String?,
        inlineEmoji: String?
    ): Suggestions {
        val retroPool = collectRetroPool(word)

        // 1. Capitalize German nouns after articles or strong bigram backing ("eine stunde" -> "Stunde").
        val noun = frequency.capitalisedNoun(word)
        if (noun != null && noun != word && !isBlocked(noun)) {
            val afterArticle = previousWord != null && (
                ARTICLES.contains(previousWord.lowercase()) ||
                    frequency.pairCount(noun, previousWord) >= BACKING_NOUN
                )
            val completions = frequency.completions(word, maxResults = 2)
                .filterNot { it.equals(noun, ignoreCase = true) || isBlocked(it) }
            val second = inlineEmoji ?: completions.firstOrNull()?.let { matchingCase(it, word) }
            return Suggestions(
                typed = word,
                best = noun,
                second = second,
                replacesOnSpace = afterArticle,
                candidatesForRetroactive = (listOf(word, noun) + retroPool).distinct().take(6)
            )
        }

        // 2. Offer much likelier nearby alternatives for uncommon/context-mismatched valid words
        // (e.g. "kein Proben" -> "Problem", never auto-replacing unless unambiguous, shown as 1-tap chip).
        val contextualAlt = findStrongContextualAlternative(word, previousWord)

        // 3. Offer high-frequency prefix completions while typing (e.g. "Verant" -> "Verantwortung").
        val completions = if (word.length >= 3) {
            frequency.completions(word, maxResults = 3)
                .filterNot { it.equals(word, ignoreCase = true) || isBlocked(it) }
                .map { matchingCase(it, word) }
        } else {
            emptyList()
        }

        val chips = LinkedHashSet<String>(3)
        if (contextualAlt != null) chips.add(contextualAlt)
        for (c in completions) {
            if (chips.size < 2) chips.add(c)
        }
        if (inlineEmoji != null) {
            if (chips.size < 2) {
                chips.add(inlineEmoji)
            } else {
                // Keep top word suggestion in slotBest and place the emoji in slotSecond.
                val first = chips.first()
                chips.clear()
                chips.add(first)
                chips.add(inlineEmoji)
            }
        }
        val list = chips.toList()
        return Suggestions(
            typed = word,
            best = list.getOrNull(0),
            second = list.getOrNull(1),
            replacesOnSpace = false,
            candidatesForRetroactive = retroPool
        )
    }

    /**
     * Checks whether a known word has a strictly more probable nearby alternative
     * given the previous word or massive unigram dominance (e.g. "kein Proben" -> "Problem").
     */
    private fun findStrongContextualAlternative(word: String, previousWord: String?): String? {
        if (word.length < 3 || frequency.isEmpty) return null
        val typedCount = frequency.count(word)
        val typedPair = if (previousWord != null) frequency.pairCount(word, previousWord) else 0
        var bestAlt: String? = null
        var bestGain = 0.0

        for (cand in frequency.nearby(word, maxResults = 40)) {
            if (cand.equals(word, ignoreCase = true) || isBlocked(cand)) continue
            val d = cost(word, cand)
            if (d > 1.5) continue
            val candCount = frequency.count(cand)
            val candPair = if (previousWord != null) frequency.pairCount(cand, previousWord) else 0

            val strongByBigram = previousWord != null &&
                candPair >= 15 &&
                candPair >= max(1, typedPair) * 5 &&
                candCount >= max(1, typedCount)
            val strongByFrequency = d <= 1.0 &&
                typedCount < 1500 &&
                candCount >= max(1, typedCount) * 15

            if (strongByBigram || strongByFrequency) {
                val gain = log10(1.0 + candPair.toDouble()) * 2.0 +
                    log10(1.0 + candCount.toDouble()) - d * 2.5
                if (gain > bestGain) {
                    bestGain = gain
                    bestAlt = matchingCase(cand, word)
                }
            }
        }
        return bestAlt
    }

    private fun collectRetroPool(word: String): List<String> {
        if (word.length < 2 || word.length > 10) return listOf(word)
        val pool = LinkedHashSet<String>()
        pool.add(word)
        for (cand in frequency.nearby(word, maxResults = 24)) {
            if (cand.equals(word, ignoreCase = true) || isBlocked(cand)) continue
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
        useNeuralLm: Boolean,
        inlineEmoji: String?
    ): Suggestions {
        // Strict ceiling prevents absurd long-word jumps (e.g. "beranrwortung" -> "Brandstiftung").
        val farthest = min(MAX_EDIT_COST, max(1.25, word.length * 0.22))
        val seen = HashSet<String>(96)
        val scored = ArrayList<ScoredCandidate>(64)

        fun consider(candidate: String, isOwn: Boolean) {
            if (candidate.equals(word, ignoreCase = true) || isBlocked(candidate)) return
            val cased = matchingCase(candidate, word)
            val key = cased.lowercase()
            if (!seen.add(key)) return
            val d = cost(word, cased)
            if (d <= farthest) {
                val s = scoreCandidateFast(cased, d, isOwn, previousWord)
                scored.add(ScoredCandidate(cased, d, s, isCompletion = false))
            }
        }

        for (own in ownWords) {
            if (abs(own.length - word.length) <= 1) consider(own, isOwn = true)
        }

        // O(L) direct single-deletion & adjacent-transposition checks catch even low-frequency valid words
        // immediately (e.g. "heiltn" -> "heilt", "nciht" -> "nicht") without waiting on bucket quotas.
        if (word.length >= 3 && !frequency.isEmpty) {
            val lower = word.lowercase()
            for (i in lower.indices) {
                val deleted = lower.removeRange(i, i + 1)
                if (frequency.isKnown(deleted)) {
                    consider(frequency.preferredCase(deleted), isOwn = false)
                }
            }
            val chars = lower.toCharArray()
            for (i in 0 until chars.lastIndex) {
                if (chars[i] == chars[i + 1]) continue
                val tmp = chars[i]
                chars[i] = chars[i + 1]
                chars[i + 1] = tmp
                val transposed = String(chars)
                if (frequency.isKnown(transposed)) {
                    consider(frequency.preferredCase(transposed), isOwn = false)
                }
                chars[i + 1] = chars[i]
                chars[i] = tmp
            }
        }

        for (cand in frequency.nearby(word, maxResults = 36)) {
            consider(cand, isOwn = false)
        }

        // Prefix completions for partial words being typed (e.g. "Verant" -> "Verantwortung").
        if (word.length >= 3) {
            for (comp in frequency.completions(word, maxResults = 3)) {
                if (isBlocked(comp)) continue
                val cased = matchingCase(comp, word)
                if (!seen.add(cased.lowercase())) continue
                val extraChars = cased.length - word.length
                val pseudoCost = 0.85 + min(0.75, extraChars * 0.08)
                val s = scoreCandidateFast(cased, pseudoCost, isOwn = false, previousWord = previousWord)
                scored.add(ScoredCandidate(cased, pseudoCost, s, isCompletion = true))
            }
        }

        val split = missedSpaceSplit(word)
        if (split != null && seen.add(split.text.lowercase())) {
            val splitCost = if (word.first().isLowerCase() && word.length <= 9 && split.shortest >= 3) 0.5 else 1.25
            val s = scoreSplit(split.text, splitCost)
            scored.add(ScoredCandidate(split.text, splitCost, s, isCompletion = false))
        }

        if (scored.isEmpty()) {
            return Suggestions(
                typed = word,
                best = inlineEmoji,
                candidatesForRetroactive = listOf(word)
            )
        }
        scored.sortBy { it.score }

        // Stage 2 (bounded): re-rank the top LM_RERANK_TOP_K candidates in one batched LM call.
        if (useNeuralLm && typingLM.isReady && !leftContext.isNullOrBlank()) {
            val limit = min(LM_RERANK_TOP_K, scored.size)
            val topWords = List(limit) { scored[it].word }
            val scores = typingLM.scoreCandidates(leftContext, topWords)
            for (i in 0 until limit) {
                val ll = scores.getOrNull(i)
                if (ll != null) {
                    val item = scored[i]
                    scored[i] = item.copy(score = item.score - 0.15 * ll.coerceIn(-12.0, 0.0))
                }
            }
            scored.subList(0, limit).sortBy { it.score }
        }

        val top = scored[0]
        val secondCandidate = scored.firstOrNull { !it.word.equals(top.word, ignoreCase = true) }
        val clearlyBest = secondCandidate == null || (secondCandidate.score - top.score >= 0.25)
        // Never auto-replace on Space with a prefix completion or a distant guess.
        val confident = !top.isCompletion &&
            word.length >= 3 &&
            top.cost <= 1.25 &&
            (clearlyBest || top.cost <= 0.5)

        val secondDisplay = inlineEmoji ?: secondCandidate?.word
        val retroPool = buildList {
            add(top.word)
            add(word)
            for (c in scored.drop(1).take(4)) add(c.word)
        }.distinct().take(6)

        return Suggestions(
            typed = word,
            best = top.word,
            second = secondDisplay,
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
            if (pair > 0) s -= 0.28 * log10(1.0 + pair.toDouble())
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

    private data class ScoredCandidate(
        val word: String,
        val cost: Double,
        val score: Double,
        val isCompletion: Boolean
    )

    private data class SplitCandidate(val text: String, val shortest: Int)

    companion object {
        const val BACKING_NOUN = 100
        const val LM_RERANK_TOP_K = 3
        const val MAX_EDIT_COST = 2.25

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

        // Precomputed O(1) QWERTZ tables for zero-allocation sub-millisecond edit distance.
        private val KEY_POS_MAP: Map<Char, Pair<Double, Double>> = buildMap {
            for ((r, row) in ROWS.withIndex()) {
                for ((idx, ch) in row.withIndex()) {
                    put(ch, (idx + ROW_START[r]) to r.toDouble())
                }
            }
        }
        private val NEIGHBOUR_MAP: Map<Char, List<Char>> = buildMap {
            for ((ch, pos1) in KEY_POS_MAP) {
                val list = KEY_POS_MAP.entries
                    .filter { (other, pos2) ->
                        other != ch && abs(pos1.second - pos2.second) <= 1.0 && abs(pos1.first - pos2.first) <= 1.05
                    }
                    .map { it.key }
                put(ch, list)
            }
        }
        private val SUB_COST_TABLE: DoubleArray = DoubleArray(256 * 256) { idx ->
            val a = (idx ushr 8).toChar()
            val b = (idx and 0xFF).toChar()
            when {
                a == b -> 0.0
                base(a) == base(b) -> 0.25
                NEIGHBOUR_MAP[a]?.contains(b) == true -> 0.5
                else -> 1.0
            }
        }

        fun currentWordBefore(text: String?): String {
            if (text.isNullOrEmpty()) return ""
            var i = text.length
            while (i > 0 && (text[i - 1].isLetter() || text[i - 1] == '-' || text[i - 1] == ':')) {
                val ch = text[i - 1]
                i--
                if (ch == ':') break
            }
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
            return when {
                typed.length >= 2 && typed.all { !it.isLetter() || it.isUpperCase() } -> candidate.uppercase()
                typed.first().isUpperCase() && candidate.first().isLowerCase() ->
                    candidate.first().uppercaseChar() + candidate.substring(1)
                else -> candidate
            }
        }

        fun base(c: Char): Char = when (c.lowercaseChar()) {
            'ä' -> 'a'
            'ö' -> 'o'
            'ü' -> 'u'
            'ß' -> 's'
            else -> c.lowercaseChar()
        }

        internal fun keyPosition(c: Char): Pair<Double, Double>? = KEY_POS_MAP[c.lowercaseChar()]

        fun areNeighbours(a: Char, b: Char): Boolean =
            NEIGHBOUR_MAP[a.lowercaseChar()]?.contains(b.lowercaseChar()) == true

        fun neighbours(c: Char): List<Char> = NEIGHBOUR_MAP[c.lowercaseChar()].orEmpty()

        fun substitutionCost(a: Char, b: Char): Double {
            val la = a.lowercaseChar()
            val lb = b.lowercaseChar()
            val ia = la.code
            val ib = lb.code
            if (ia < 256 && ib < 256) {
                return SUB_COST_TABLE[(ia shl 8) or ib]
            }
            return when {
                la == lb -> 0.0
                base(la) == base(lb) -> 0.25
                areNeighbours(la, lb) -> 0.5
                else -> 1.0
            }
        }

        /**
         * Low-allocation Damerau-Levenshtein distance with half-cost QWERTZ neighbor slips
         * and umlaut folding (uses O(1) lookup table and 3 flat rolling rows).
         */
        fun cost(typed: String, candidate: String): Double {
            val a = typed.lowercase()
            val b = candidate.lowercase()
            val m = a.length
            val n = b.length
            if (m == 0 || n == 0) return max(m, n).toDouble()
            if (a == b) return 0.0

            var prev2 = DoubleArray(n + 1)
            var prev1 = DoubleArray(n + 1) { it.toDouble() }
            var curr = DoubleArray(n + 1)

            for (i in 1..m) {
                curr[0] = i.toDouble()
                val ai = a[i - 1]
                val ia = ai.code
                for (j in 1..n) {
                    val bj = b[j - 1]
                    val ib = bj.code
                    val subCost = if (ia < 256 && ib < 256) SUB_COST_TABLE[(ia shl 8) or ib] else substitutionCost(ai, bj)
                    val sub = prev1[j - 1] + subCost
                    var best = min(min(prev1[j] + 1.0, curr[j - 1] + 1.0), sub)
                    if (i > 1 && j > 1 && ai == b[j - 2] && a[i - 2] == bj) {
                        best = min(best, prev2[j - 2] + 0.75)
                    }
                    curr[j] = best
                }
                val tmp = prev2
                prev2 = prev1
                prev1 = curr
                curr = tmp
            }
            return prev1[n]
        }
    }
}
