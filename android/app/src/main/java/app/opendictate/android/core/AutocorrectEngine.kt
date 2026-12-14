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

        // Direct apostrophe-contraction expansion (e.g. "gehts" -> "geht's", "dont" -> "don't").
        val contraction = CONTRACTIONS[word.lowercase()]
        if (contraction != null && !isBlocked(contraction)) {
            val cased = matchingCase(contraction, word)
            return Suggestions(
                typed = word,
                best = cased,
                second = inlineEmoji,
                replacesOnSpace = true,
                candidatesForRetroactive = listOf(cased, word)
            )
        }

        val known = frequency.isKnown(word)
        if (known) {
            return suggestionsForKnownWord(word, previousWord, inlineEmoji)
        }

        // Productive German compound recognition (e.g. "Parkplatzproblem", "Fahrradkeller"):
        // never mangle valid compounds absent from the 50k list into unrelated words.
        val compound = recognizeGermanCompound(word)
        if (compound != null) {
            val best = if (compound != word && !isBlocked(compound)) compound else inlineEmoji
            val second = if (best != null && best != inlineEmoji) inlineEmoji else null
            val autoCap = best != null && best != inlineEmoji &&
                previousWord != null && ARTICLES.contains(previousWord.lowercase())
            return Suggestions(
                typed = word,
                best = best,
                second = second,
                replacesOnSpace = autoCap,
                candidatesForRetroactive = listOf(word, compound).distinct()
            )
        }

        return rankCandidates(word, previousWord, leftContext, useNeuralLm, inlineEmoji)
    }

    private fun suggestionsForKnownWord(
        word: String,
        previousWord: String?,
        inlineEmoji: String?
    ): Suggestions {
        val retroPool = collectRetroPool(word)

        // 0. Prefer strongly dominant German umlaut/ß form over rare ASCII artifact
        // (e.g. "strasse" -> "Straße" instead of rare "Strasse", "fuer" -> "für").
        val typedCount = frequency.count(word)
        if (typedCount < 500) {
            val digraphBest = findDominantDigraphForm(word, typedCount)
            if (digraphBest != null && !digraphBest.equals(word, ignoreCase = false)) {
                val nounFallback = frequency.capitalisedNoun(word)?.takeIf { !it.equals(digraphBest, ignoreCase = false) }
                return Suggestions(
                    typed = word,
                    best = digraphBest,
                    second = inlineEmoji ?: nounFallback,
                    replacesOnSpace = typedCount < 80,
                    candidatesForRetroactive = (listOf(word, digraphBest) + retroPool).distinct().take(6)
                )
            }
        }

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
        if (word.length >= 2 &&
            word.first().isUpperCase() &&
            !word.all { !it.isLetter() || it.isUpperCase() } &&
            !frequency.isEmpty
        ) {
            val lower = word.lowercase()
            if (frequency.capitalisedNoun(lower) == null &&
                frequency.count(lower) >= 500 &&
                !isBlocked(lower)
            ) {
                chips.add(lower)
            }
        }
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

    private fun findDominantDigraphForm(word: String, typedCount: Int): String? {
        var bestDigraph: String? = null
        var bestDigraphFreq = 0
        for (rewritten in germanDigraphRewrites(word.lowercase())) {
            if (isBlocked(rewritten)) continue
            val candFreq = frequency.count(rewritten)
            if (candFreq >= max(500, typedCount * 10) && candFreq > bestDigraphFreq) {
                bestDigraphFreq = candFreq
                bestDigraph = matchingCase(frequency.preferredCase(rewritten), word)
            }
        }
        return bestDigraph
    }

    /**
     * Checks whether a known word has a strictly more probable nearby alternative
     * given the previous word or massive unigram dominance (e.g. "kein Proben" -> "Problem").
     */
    private fun findStrongContextualAlternative(word: String, previousWord: String?): String? {
        if (word.length < 3 || frequency.isEmpty) return null
        val typedCount = frequency.count(word)
        val typedPair = if (previousWord != null) frequency.pairCount(word, previousWord) else 0

        if (typedCount < 500) {
            findDominantDigraphForm(word, typedCount)?.let { return it }
        }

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
        // Strict ceiling prevents absurd long-word jumps (e.g. "beranrwortung" -> "Brandstiftung")
        // and keeps <=7-char words tight (e.g. "heiltn" -> "heilt"), while allowing 2 dropped
        // letters on 8+ char words (e.g. "vileicht" -> "vielleicht").
        val farthest = if (word.length >= 8) {
            min(MAX_EDIT_COST, word.length * 0.26)
        } else {
            min(MAX_EDIT_COST, max(1.25, word.length * 0.22))
        }
        val seen = HashSet<String>(96)
        val scored = ArrayList<ScoredCandidate>(64)

        fun consider(candidate: String, isOwn: Boolean, overrideCost: Double? = null) {
            if (candidate.equals(word, ignoreCase = true) || isBlocked(candidate)) return
            val cased = matchingCase(candidate, word)
            val key = cased.lowercase()
            if (!seen.add(key)) return
            val d = overrideCost ?: cost(word, cased)
            if (d <= farthest) {
                val s = scoreCandidateFast(cased, d, isOwn, previousWord)
                scored.add(ScoredCandidate(cased, d, s, isCompletion = false))
            }
        }

        for (own in ownWords) {
            if (abs(own.length - word.length) <= 2) consider(own, isOwn = true)
        }

        // O(L) direct dictionary probes guarantee 100% recall for any single-key QWERTZ slip,
        // umlaut/digraph rewrite (ae/oe/ue/ss -> ä/ö/ü/ß), missing double letter, deletion, or
        // transposition across ALL 50,000+ words — never starved by frequency bucket quotas!
        if (word.length >= 2 && !frequency.isEmpty) {
            val lower = word.lowercase()

            // 1. Direct German digraph rewrites (fuer -> für, ueber -> über, strasse -> Straße).
            for (rewritten in germanDigraphRewrites(lower)) {
                if (frequency.isKnown(rewritten)) {
                    consider(frequency.preferredCase(rewritten), isOwn = false, overrideCost = 0.35)
                }
            }

            // 2. Direct single-char QWERTZ neighbor & umlaut substitutions (spazueren -> spazieren, geol -> geil).
            val subChars = lower.toCharArray()
            for (i in subChars.indices) {
                val orig = subChars[i]
                val alts = DIRECT_SUB_MAP[orig] ?: continue
                for (alt in alts) {
                    subChars[i] = alt
                    val probe = String(subChars)
                    if (frequency.isKnown(probe)) {
                        consider(frequency.preferredCase(probe), isOwn = false)
                    }
                }
                subChars[i] = orig
            }

            // 3. Direct single-char deletions (heiltn -> heilt, kommmt -> kommt).
            if (lower.length >= 3) {
                for (i in lower.indices) {
                    val deleted = lower.removeRange(i, i + 1)
                    if (frequency.isKnown(deleted)) {
                        consider(frequency.preferredCase(deleted), isOwn = false)
                    }
                }
            }

            // 4. Direct adjacent transpositions (nciht -> nicht, rcihtig -> richtig).
            val transChars = lower.toCharArray()
            for (i in 0 until transChars.lastIndex) {
                if (transChars[i] == transChars[i + 1]) continue
                val tmp = transChars[i]
                transChars[i] = transChars[i + 1]
                transChars[i + 1] = tmp
                val transposed = String(transChars)
                if (frequency.isKnown(transposed)) {
                    consider(frequency.preferredCase(transposed), isOwn = false)
                }
                transChars[i + 1] = transChars[i]
                transChars[i] = tmp
            }

            // 5. Direct missing doubled-letter & common German letter insertions (vileicht -> vielleicht, komen -> kommen, kake -> Kacke).
            if (lower.length >= 3) {
                val sb = StringBuilder(lower.length + 1)
                for (i in lower.indices) {
                    // Doubling character at position i (e.g. "komen" -> "kommen", "kan" -> "kann").
                    sb.setLength(0)
                    sb.append(lower, 0, i + 1).append(lower[i]).append(lower, i + 1, lower.length)
                    val doubled = sb.toString()
                    if (frequency.isKnown(doubled)) {
                        consider(frequency.preferredCase(doubled), isOwn = false)
                    }
                    // Missing high-frequency silent/dropped letters (e, n, r, s, t, c, h, l, i).
                    for (ins in COMMON_INSERT_CHARS) {
                        if (ins == lower[i]) continue
                        sb.setLength(0)
                        sb.append(lower, 0, i).append(ins).append(lower, i, lower.length)
                        val inserted = sb.toString()
                        if (frequency.isKnown(inserted)) {
                            consider(frequency.preferredCase(inserted), isOwn = false)
                        }
                    }
                }
                // Also try trailing common letter (e.g. "ich" / "vielleic" / "scho" -> "schon").
                for (ins in COMMON_INSERT_CHARS) {
                    val trailing = lower + ins
                    if (frequency.isKnown(trailing)) {
                        consider(frequency.preferredCase(trailing), isOwn = false)
                    }
                }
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
                    scored[i] = item.copy(score = item.score - 0.30 * ll.coerceIn(-12.0, 0.0))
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
            val leftMin = if (left.length == 2) 5_000 else 200
            val rightMin = if (right.length == 2) 5_000 else 200
            if (frequency.count(left) >= leftMin && frequency.count(right) >= rightMin) {
                return SplitCandidate("$left $right", min(left.length, right.length))
            }
        }
        return null
    }

    /**
     * Recognizes productive German compound words (e.g. `Parkplatzproblem`, `Fahrradkeller`,
     * `Krankenkassenkarte`) by splitting into two known German words with optional Fugenlaut
     * (`s`, `es`, `n`, `en`, `e`). Returns properly capitalized compound if valid, null otherwise.
     */
    private fun recognizeGermanCompound(word: String): String? {
        if (word.length < 8 || frequency.isEmpty || !word.all { it.isLetter() }) return null
        val lower = word.lowercase()
        val fugen = arrayOf("", "s", "n", "en", "es", "e")
        for (splitAt in 3..lower.length - 3) {
            val left = lower.substring(0, splitAt)
            if (frequency.count(left) < 25) continue
            for (f in fugen) {
                val rightStart = splitAt + f.length
                if (lower.length - rightStart < 3) continue
                val right = lower.substring(rightStart)
                if (frequency.count(right) < 25) continue
                val isNoun = frequency.capitalisedNoun(right) != null || word.first().isUpperCase()
                return if (isNoun) {
                    word.replaceFirstChar { it.titlecase() }
                } else {
                    word
                }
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
        const val LM_RERANK_TOP_K = 5
        const val MAX_EDIT_COST = 2.25

        private val COMMON_INSERT_CHARS = charArrayOf('e', 'n', 'r', 's', 't', 'c', 'h', 'l', 'i')

        /**
         * High-frequency German & English apostrophe contractions auto-expanded when typed without `'`.
         * Never overrides common valid German words (e.g. `im`, `ins`, `ans`, `ums`, `aufs`, `fürs`, `zum`).
         */
        internal val CONTRACTIONS: Map<String, String> = mapOf(
            "gehts" to "geht's",
            "gibts" to "gibt's",
            "habs" to "hab's",
            "machs" to "mach's",
            "kanns" to "kann's",
            "wirds" to "wird's",
            "wars" to "war's",
            "wies" to "wie's",
            "wasn" to "was'n",
            "fürn" to "für'n",
            "aufm" to "auf'm",
            "mitm" to "mit'm",
            "ausm" to "aus'm",
            "vorm" to "vor'm",
            "nachm" to "nach'm",
            "siehts" to "sieht's",
            "läufts" to "läuft's",
            "stimmts" to "stimmt's",
            "klappts" to "klappt's",
            "reichts" to "reicht's",
            "passts" to "passt's",
            "lohnts" to "lohnt's",
            "hats" to "hat's",
            "tuts" to "tut's",
            "bleibts" to "bleibt's",
            "kommts" to "kommt's",
            "ichs" to "ich's",
            "mirs" to "mir's",
            "dirs" to "dir's",
            "ihms" to "ihm's",
            "sone" to "so'ne",
            "sonem" to "so'nem",
            "sonen" to "so'nen",
            "soner" to "so'ner",
            "halts" to "halt's",
            "dont" to "don't",
            "cant" to "can't",
            "wont" to "won't",
            "didnt" to "didn't",
            "doesnt" to "doesn't",
            "isnt" to "isn't",
            "arent" to "aren't",
            "wasnt" to "wasn't",
            "werent" to "weren't",
            "havent" to "haven't",
            "hasnt" to "hasn't",
            "hadnt" to "hadn't",
            "wouldnt" to "wouldn't",
            "couldnt" to "couldn't",
            "shouldnt" to "shouldn't",
            "thats" to "that's",
            "whats" to "what's",
            "whos" to "who's",
            "theres" to "there's",
            "heres" to "here's",
            "youre" to "you're",
            "theyre" to "they're",
            "youve" to "you've",
            "weve" to "we've",
            "theyve" to "they've",
            "youll" to "you'll",
            "youd" to "you'd",
            "yall" to "y'all"
        )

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
        private val DIRECT_SUB_MAP: Map<Char, CharArray> = buildMap {
            val umlautPeers = mapOf(
                'a' to listOf('ä'), 'ä' to listOf('a'),
                'o' to listOf('ö'), 'ö' to listOf('o'),
                'u' to listOf('ü'), 'ü' to listOf('u'),
                's' to listOf('ß'), 'ß' to listOf('s')
            )
            for (ch in KEY_POS_MAP.keys) {
                val merged = LinkedHashSet<Char>()
                umlautPeers[ch]?.let { merged.addAll(it) }
                NEIGHBOUR_MAP[ch]?.let { merged.addAll(it) }
                put(ch, merged.toCharArray())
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

        internal fun germanDigraphRewrites(lower: String): List<String> {
            val out = ArrayList<String>(4)
            val pairs = arrayOf("ae" to "ä", "oe" to "ö", "ue" to "ü", "ss" to "ß")
            for ((src, dst) in pairs) {
                var idx = lower.indexOf(src)
                while (idx >= 0) {
                    out.add(lower.substring(0, idx) + dst + lower.substring(idx + 2))
                    idx = lower.indexOf(src, idx + 1)
                }
            }
            if (out.size >= 2) {
                var combined = lower
                for ((src, dst) in pairs) {
                    if (src != "ss") combined = combined.replace(src, dst)
                }
                if (combined != lower && combined !in out) out.add(combined)
                val withSz = combined.replace("ss", "ß")
                if (withSz != combined && withSz !in out) out.add(withSz)
            }
            return out
        }

        private fun isWordBoundaryChar(ch: Char): Boolean =
            ch.isLetter() || ch == '-' || ch == '\'' || ch == '\u2019'

        fun currentWordBefore(text: String?): String {
            if (text.isNullOrEmpty()) return ""
            var i = text.length
            while (i > 0 && (isWordBoundaryChar(text[i - 1]) || text[i - 1] == ':')) {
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
            while (start > 0 && isWordBoundaryChar(text[start - 1])) start--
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
