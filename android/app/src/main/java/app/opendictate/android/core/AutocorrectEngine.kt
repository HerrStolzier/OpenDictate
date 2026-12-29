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
 * German-first DACH QWERTZ autocorrection, completion, and sentence-level next-word engine:
 * - 210k+ chat-calibrated German full-form lexicon (`dach-v3.oddict` via zero-copy `mmap`)
 * - LatinIME-style role separation:
 *   - `STANDARD` German & Denglisch: full autocorrect & suggestion priority
 *   - `COLLOQUIAL_ACCEPT` (`nehm`, `hab`, slang, profanity): accepted when typed, NEVER hijacks
 *     standard German (`nehme` never suggests `nehm`!)
 *   - `TYPO_SHORTCUT` (`nich -> nicht`, `is -> ist`, `ma -> mal`, `gehts -> geht's`): clean
 *     Space expansion with 1-tap Backspace undo & pair-suppression (`LearnedCorrectionsStore`)
 * - Sentence-aware Next-Word Predictions fusing neural `OpenDictate-DE-38M` prefix predictions
 *   with conversational trigrams & balanced per-word bigrams
 * - Pre-cached neural prefix log-probs so even 120-WPM fast Space presses get sentence context
 *   in 0.001 ms without waiting for an async ONNX debounce!
 */
class AutocorrectEngine(
    private val frequency: WordFrequency = WordFrequency(),
    private val ownWords: MutableSet<String> = LinkedHashSet(),
    private val blockedWords: MutableSet<String> = LinkedHashSet(),
    var typingLM: TypingLanguageModel = NoOpTypingLanguageModel,
    var learnedCorrections: LearnedCorrectionsStore = LearnedCorrectionsStore()
) {
    fun rememberOwnWord(word: String) {
        val clean = word.trim()
        if (clean.length >= 2) {
            ownWords.add(clean)
            blockedWords.remove(clean.lowercase())
        }
    }

    fun replaceOwnAndBlocked(own: Set<String>, blocked: Set<String>) {
        ownWords.clear()
        ownWords.addAll(own)
        blockedWords.clear()
        blockedWords.addAll(blocked.map { it.lowercase() })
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
        learnedCorrections.clearAll()
    }

    fun suggestions(
        word: String,
        previousWord: String? = null,
        leftContext: String? = null,
        allowAutocorrect: Boolean = true,
        useNeuralLm: Boolean = true,
        allowAutoReplaceOnSpace: Boolean = allowAutocorrect
    ): Suggestions {
        // Shortcode emoji trigger (e.g. ":fire" -> "🔥").
        if (word.startsWith(":") && word.length >= 3) {
            val emoji = EmojiCatalog.suggestForWord(word)
            if (emoji != null) {
                return Suggestions(typed = word, best = emoji, replacesOnSpace = allowAutoReplaceOnSpace)
            }
            return Suggestions(typed = word)
        }

        // Empty current word right after Space -> sentence-level next-word predictions!
        if (word.isEmpty()) {
            if (!allowAutocorrect) return Suggestions.NONE
            val resolvedPrev = previousWord ?: previousWordBefore(leftContext)
            if (resolvedPrev.isNullOrBlank()) return Suggestions.NONE
            val next = predictSentenceNextWords(resolvedPrev, leftContext, useNeuralLm)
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

        val inlineEmoji = EmojiCatalog.suggestForWord(word)

        val ownMatch = ownWords.firstOrNull { it.equals(word, ignoreCase = true) }
        if (ownMatch != null) {
            if (!frequency.isKnown(word)) {
                val bestOwn = if (ownMatch != word) ownMatch else inlineEmoji
                val secondOwn = if (bestOwn != null && bestOwn != inlineEmoji) inlineEmoji else null
                return Suggestions(
                    typed = word,
                    best = bestOwn,
                    second = secondOwn,
                    replacesOnSpace = false,
                    candidatesForRetroactive = listOf(ownMatch)
                )
            }
            return suggestionsForKnownWord(
                word = word,
                previousWord = previousWord,
                leftContext = leftContext,
                inlineEmoji = inlineEmoji,
                allowAutoReplaceOnSpace = false
            )
        }

        // Direct typo-shortcut & apostrophe-contraction expansion
        // ("nich" -> "nicht", "is" -> "ist", "ma" -> "mal", "gehts" -> "geht's", "dont" -> "don't").
        val shortcut = frequency.shortcutTarget(word) ?: CONTRACTIONS[word.lowercase()]
        if (shortcut != null && !isBlocked(shortcut)) {
            val cased = matchingCase(shortcut, word)
            val suppressed = learnedCorrections.isPairSuppressed(word, cased)
            return Suggestions(
                typed = word,
                best = cased,
                second = inlineEmoji,
                replacesOnSpace = allowAutoReplaceOnSpace && !suppressed,
                candidatesForRetroactive = listOf(cased, word)
            )
        }

        val known = frequency.isKnown(word)
        if (known) {
            if (frequency.isRareNoiseToken(word)) {
                val noiseFix = rankCandidates(
                    word = word,
                    previousWord = previousWord,
                    leftContext = leftContext,
                    useNeuralLm = useNeuralLm,
                    inlineEmoji = inlineEmoji,
                    allowAutoReplaceOnSpace = allowAutoReplaceOnSpace,
                    requireStrongDominanceOver = frequency.count(word)
                )
                if (noiseFix.best != null) return noiseFix
            }
            return suggestionsForKnownWord(word, previousWord, leftContext, inlineEmoji, allowAutoReplaceOnSpace)
        }

        // Valid German masculine/neuter genitive singular "-s" on known capitalized nouns not already ending in sibilants
        // ("geeigneten Ausschnitts", "Herrn Groschs", "des Bahnhofs"; never "Kreiss"!) -> never mangle into plural "-e"!
        if (word.length >= 5 && (word.endsWith("s") || word.endsWith("S")) && !frequency.isEmpty) {
            val baseStem = word.dropLast(1)
            val lastStemChar = baseStem.last().lowercaseChar()
            if (lastStemChar !in "sßzx") {
                val baseNoun = frequency.capitalisedNoun(baseStem.lowercase())
                if (baseNoun != null && frequency.count(baseNoun) >= 40) {
                    val canonicalGenitive = baseNoun + "s"
                    val shouldCap = allowAutoReplaceOnSpace && word != canonicalGenitive &&
                        (previousWord == null || STRONG_ARTICLES.contains(previousWord.lowercase()) ||
                            DETERMINERS.contains(previousWord.lowercase()) || isLikelyAttributiveAdjective(previousWord.lowercase()))
                    return Suggestions(
                        typed = word,
                        best = if (word != canonicalGenitive) canonicalGenitive else inlineEmoji,
                        second = if (word != canonicalGenitive) inlineEmoji else null,
                        replacesOnSpace = shouldCap && !learnedCorrections.isPairSuppressed(word, canonicalGenitive),
                        candidatesForRetroactive = listOf(word, canonicalGenitive).distinct()
                    )
                }
            }
        }

        // Valid German place/noun demonym "-er" ("die Kühlungsborner", "den Rhöner Weideochsen", "Salzburger")
        // -> never mangle capitalized `<KnownNoun> + "er"` into an unrelated surname!
        if (word.length >= 6 && word.first().isUpperCase() && word.endsWith("er") && !frequency.isEmpty) {
            val placeStem = word.dropLast(2).lowercase()
            val placeNoun = frequency.capitalisedNoun(placeStem)
                ?: recognizeGermanCompound(word.dropLast(2))?.takeIf { it.first().isUpperCase() }
            if (placeNoun != null) {
                val canonicalDemonym = placeNoun + "er"
                return Suggestions(
                    typed = word,
                    best = if (word != canonicalDemonym) canonicalDemonym else inlineEmoji,
                    second = if (word != canonicalDemonym) inlineEmoji else null,
                    replacesOnSpace = false,
                    candidatesForRetroactive = listOf(word, canonicalDemonym).distinct()
                )
            }
        }

        // First check if the unknown word is an explicit umlaut/ß digraph rewrite ("ueberarbeiten" -> "überarbeiten",
        // "Kuechenbraende" -> "Küchenbrände") OR a tight 1-slip typo of a known dictionary word
        // ("Wochenendr" -> "Wochenende", "Nachrichr" -> "Nachricht") BEFORE compound splitting!
        val candidateRanking = rankCandidates(
            word = word,
            previousWord = previousWord,
            leftContext = leftContext,
            useNeuralLm = useNeuralLm,
            inlineEmoji = inlineEmoji,
            allowAutoReplaceOnSpace = allowAutoReplaceOnSpace
        )
        val alreadyValidCompound = word.length >= 9 && recognizeGermanCompound(word) != null
        if (!alreadyValidCompound && candidateRanking.replacesOnSpace && candidateRanking.best != null) {
            val bestLower = candidateRanking.best.lowercase()
            val isDigraphFix = germanDigraphRewrites(word.lowercase()).any { it == bestLower }
            val tightFixCost = costBounded(word.lowercase(), bestLower, 1.0)
            val isDoubleTapFix = tightFixCost <= 0.55 && bestLower.length == word.length - 1
            if (isDigraphFix || isDoubleTapFix || (tightFixCost <= 0.75 && frequency.count(candidateRanking.best) >= 120)) {
                return candidateRanking
            }
        }

        // Productive German compound recognition ("Parkplatzproblem", "Fahrradkeller", "Feierabendbier"):
        // requires verified >= 4-char stems so random typos never masquerade as compounds.
        val compound = recognizeGermanCompound(word)
        if (compound != null) {
            val best = if (compound != word && !isBlocked(compound)) compound else inlineEmoji
            val second = if (best != null && best != inlineEmoji) inlineEmoji else null
            val autoCap = allowAutoReplaceOnSpace && best != null && best != inlineEmoji &&
                (previousWord == null || STRONG_ARTICLES.contains(previousWord.lowercase()) ||
                    DETERMINERS.contains(previousWord.lowercase()) || compound.first().isUpperCase())
            return Suggestions(
                typed = word,
                best = best,
                second = second,
                replacesOnSpace = autoCap && !learnedCorrections.isPairSuppressed(word, best.orEmpty()),
                candidatesForRetroactive = listOf(word, compound).distinct()
            )
        }

        return candidateRanking
    }

    private fun predictSentenceNextWords(
        previousWord: String,
        leftContext: String?,
        useNeuralLm: Boolean
    ): List<String> {
        val rawTwoBack = twoWordsBefore(leftContext)
        val twoBack = rawTwoBack ?: if (isFirstWordOfClause(leftContext, previousWord)) BOS_TOKEN else null
        val threeBack = threeWordsBefore(leftContext)
        val ngramCandidates = frequency.nextWords(
            previousWord = previousWord,
            maxResults = 14,
            twoWordsBack = twoBack
        )

        // German Mittelfeld particle skipping & dative verb frames:
        // in "ich nehme mir ___" or "ich nehme mir [auch/heute/morgen/mal/kurz] ___",
        // blend verb-frame trigrams & idiomatic targets -> ("nehme", "mir") -> "frei", "Zeit", "Urlaub"!
        val isSkippedParticle = rawTwoBack != null && previousWord.lowercase() in SKIPPABLE_MITTELFELD_PARTICLES
        val idiomaticFrameSet = when {
            isSkippedParticle && threeBack != null -> idiomaticVerbDativeTargets(threeBack, rawTwoBack!!)
            rawTwoBack != null -> idiomaticVerbDativeTargets(rawTwoBack, previousWord)
            else -> emptyList()
        }
        val idiomaticLower = idiomaticFrameSet.mapTo(HashSet(8)) { it.lowercase() }

        val skipFrameCandidates = if (isSkippedParticle) {
            (idiomaticFrameSet + frequency.nextWords(
                previousWord = rawTwoBack!!,
                maxResults = 12,
                twoWordsBack = threeBack
            )).distinctBy { it.lowercase() }
        } else {
            idiomaticFrameSet
        }

        val neuralCandidates = if (useNeuralLm && typingLM.isReady && !leftContext.isNullOrBlank()) {
            typingLM.predictNextWords(leftContext, frequency, maxResults = 16)
        } else {
            emptyList()
        }

        if (neuralCandidates.isEmpty() && ngramCandidates.isEmpty() && skipFrameCandidates.isEmpty()) return emptyList()

        val neuralMap = HashMap<String, Double>(24)
        for ((w, lp) in neuralCandidates) {
            neuralMap[w.lowercase()] = lp
        }
        if (typingLM.isReady && !leftContext.isNullOrBlank()) {
            val missing = (ngramCandidates + skipFrameCandidates)
                .distinctBy { it.lowercase() }
                .filter { it.lowercase() !in neuralMap }
            if (missing.isNotEmpty()) {
                val cached = typingLM.scoreCandidatesCachedOnly(leftContext, missing)
                for (i in missing.indices) {
                    val lp = cached.getOrNull(i)
                    if (lp != null) neuralMap[missing[i].lowercase()] = lp
                }
            }
        }

        // Jointly score every candidate with BOTH full-sentence DE-38M neural LM + conversational 3-gram/2-gram!
        val allPool = LinkedHashMap<String, String>(24)
        for ((w, _) in neuralCandidates) allPool.putIfAbsent(w.lowercase(), w)
        for (w in ngramCandidates) allPool.putIfAbsent(w.lowercase(), w)
        for (w in skipFrameCandidates) allPool.putIfAbsent(w.lowercase(), w)

        val mergedScores = ArrayList<Pair<String, Double>>(allPool.size)
        for ((low, w) in allPool) {
            if (low == BOS_TOKEN || isBlocked(w) || w.equals(previousWord, ignoreCase = true)) continue
            val tri = if (twoBack != null) frequency.trigramCount(w, twoBack, previousWord) else 0
            val bi = frequency.pairCount(w, previousWord)
            var score = 1.85 * log10(1.0 + tri.toDouble()) + 0.55 * log10(1.0 + bi.toDouble())
            if (isSkippedParticle) {
                val frameTri = if (threeBack != null) frequency.trigramCount(w, threeBack, rawTwoBack!!) else 0
                val frameBi = frequency.pairCount(w, rawTwoBack!!)
                if (frameTri > 0 || frameBi > 0) {
                    score += 1.45 * log10(1.0 + frameTri.toDouble()) + 0.30 * log10(1.0 + frameBi.toDouble())
                }
            }
            if (low in idiomaticLower) {
                score += 4.6
            }
            val nlp = neuralMap[low]
            if (nlp != null) {
                score += (8.2 + nlp.coerceIn(-12.0, 0.0)).coerceAtLeast(0.0) * 1.25
            }
            mergedScores.add(w to score)
        }

        return mergedScores
            .sortedByDescending { it.second }
            .map { it.first }
            .take(3)
    }

    fun hasObviousTypoMatch(word: String): Boolean {
        if (word.length < 3 || frequency.isEmpty || frequency.isKnown(word)) return false
        val sug = suggestions(word, allowAutocorrect = true, useNeuralLm = false, allowAutoReplaceOnSpace = true)
        return sug.replacesOnSpace && sug.best != null && !sug.best.equals(word, ignoreCase = true)
    }

    private fun suggestionsForKnownWord(
        word: String,
        previousWord: String?,
        leftContext: String?,
        inlineEmoji: String?,
        allowAutoReplaceOnSpace: Boolean
    ): Suggestions {
        val retroPool = collectRetroPool(word)

        // 0. Prefer strongly dominant German umlaut/ß form over rare/ASCII spelling ("strasse" -> "Straße",
        //    "ueber" -> "über", "draussen" -> "draußen", "schliessen" -> "schließen", "grosse" -> "große").
        val typedCount = frequency.count(word)
        if (typedCount < 2_500 && !frequency.isColloquial(word)) {
            val digraphBest = findDominantDigraphForm(word, typedCount)
            if (digraphBest != null &&
                !digraphBest.equals(word, ignoreCase = false) &&
                !learnedCorrections.isPairSuppressed(word, digraphBest)
            ) {
                val nounFallback = frequency.capitalisedNoun(word)?.takeIf { !it.equals(digraphBest, ignoreCase = false) }
                val candFreq = frequency.count(digraphBest)
                val shouldAutoDigraph = allowAutoReplaceOnSpace &&
                    (typedCount < 150 || candFreq >= max(220, typedCount * 6))
                return Suggestions(
                    typed = word,
                    best = digraphBest,
                    second = inlineEmoji ?: nounFallback,
                    replacesOnSpace = shouldAutoDigraph,
                    candidatesForRetroactive = (listOf(word, digraphBest) + retroPool).distinct().take(6)
                )
            }
        }

        // 1. Capitalize German nouns ("abfahrt" -> "Abfahrt", "eine gute fahrt" -> "Fahrt", "gestern abend" -> "Abend").
        val noun = frequency.capitalisedNoun(word)
        if (noun != null && noun != word && !isBlocked(noun) && !learnedCorrections.isPairSuppressed(word, noun)) {
            val prevLower = previousWord?.lowercase()
            val twoBackLower = twoWordsBefore(leftContext)?.lowercase()
            val wordLower = word.lowercase()
            val afterSubjectOrWh = (prevLower in SUBJECT_PRONOUNS_BEFORE_VERB || prevLower in QUESTION_WORDS_BEFORE_VERB) &&
                wordLower in VERB_NOUN_HOMOGRAPHS
            val strictNoun = !afterSubjectOrWh && frequency.isStrictCapitalNoun(word)
            val afterStrongArticle = !afterSubjectOrWh && prevLower != null && STRONG_ARTICLES.contains(prevLower)
            val afterGeneralDeterminer = !afterSubjectOrWh && prevLower != null && DETERMINERS.contains(prevLower) &&
                (strictNoun || frequency.pairCount(noun, prevLower) >= 4 || frequency.count(noun) >= 120)
            val afterPrepositionNoun = !afterSubjectOrWh && prevLower != null && NOUN_PREPOSITIONS.contains(prevLower) &&
                (strictNoun || frequency.pairCount(noun, prevLower) >= 8 || (wordLower !in VERB_NOUN_HOMOGRAPHS && frequency.count(noun) >= 350))
            val afterDetOrPrepPlusAdj = !afterSubjectOrWh && prevLower != null && isLikelyAttributiveAdjective(prevLower) &&
                (
                    twoBackLower in STRONG_ARTICLES ||
                        twoBackLower in DETERMINERS ||
                        twoBackLower in NOUN_PREPOSITIONS ||
                        (twoBackLower != null && isLikelyAttributiveAdjective(twoBackLower))
                    )
            val afterTimeDaypart = prevLower in TIME_ADVERBS_BEFORE_DAYPART && wordLower in DAYPART_NOUNS
            val afterTimeUhr = prevLower == "uhr"
            val bigramBacked = !afterSubjectOrWh && prevLower != null && frequency.pairCount(noun, prevLower) >= BACKING_NOUN
            val shouldAutoCap = allowAutoReplaceOnSpace && (
                strictNoun || afterStrongArticle || afterGeneralDeterminer || afterPrepositionNoun ||
                    afterDetOrPrepPlusAdj || afterTimeDaypart || afterTimeUhr || bigramBacked
                )
            val completions = rankContextualCompletions(word, previousWord, leftContext, maxResults = 3)
                .filterNot { it.equals(noun, ignoreCase = true) }
            val second = inlineEmoji ?: completions.firstOrNull()
            return Suggestions(
                typed = word,
                best = noun,
                second = second,
                replacesOnSpace = shouldAutoCap,
                candidatesForRetroactive = (listOf(word, noun) + retroPool).distinct().take(6)
            )
        }

        // 2. Offer much likelier nearby alternatives for uncommon/context-mismatched valid words
        // (e.g. "kein Proben" -> "Problem", "recherchiere dienen" -> "deinen").
        // CRITICAL: Never suggest a COLLOQUIAL_ACCEPT word ("nehm") over a valid standard word ("nehme")!
        val contextualAlt = findStrongContextualAlternative(word, previousWord, leftContext)

        // 3. Offer context-ranked (unigram + bigram + trigram + cached neural LM + verb agreement) completions!
        val completions = rankContextualCompletions(word, previousWord, leftContext, maxResults = 4)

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
            } else if (word.length >= 4) {
                // Only replace the 2nd completion with an emoji once the user typed >= 4 letters ("Zug" keeps both completions!)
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
            if (isBlocked(rewritten) || frequency.isColloquial(rewritten)) continue
            val candFreq = frequency.count(rewritten)
            if (candFreq >= max(80, typedCount * 5) && candFreq > bestDigraphFreq) {
                bestDigraphFreq = candFreq
                bestDigraph = matchingCase(frequency.preferredCase(rewritten), word)
            } else if (candFreq == 0 && rewritten.length >= 9) {
                val compound = recognizeGermanCompound(matchingCase(rewritten, word))
                if (compound != null && bestDigraph == null) {
                    bestDigraph = compound
                }
            }
        }
        return bestDigraph
    }

    /**
     * Ranks prefix completions for [prefixWord] using full sentence context:
     * 1. Top-28 lexical completions from `WordFrequency`
     * 2. O(1) cached neural BPE prefix predictions from `OnnxTypingLanguageModel` (~0.015 ms, zero ONNX call!)
     * 3. User's own personal words starting with [prefixWord]
     * Scored jointly by log-unigram + bigram (`previousWord`) + trigram (`twoWordsBack, previousWord`)
     * + cached neural log-prob + German pronoun-verb conjugation agreement (`ich -> -e`, `du -> -st`, `wir -> -en`, `ihr -> -t`).
     */
    private fun rankContextualCompletions(
        prefixWord: String,
        previousWord: String?,
        leftContext: String?,
        maxResults: Int = 4
    ): List<String> {
        if (prefixWord.isEmpty() || maxResults <= 0) return emptyList()
        val lowerPref = prefixWord.lowercase()
        val atStart = isAtSentenceStart(leftContext)
        val effectivePrev = previousWord ?: if (atStart) BOS_TOKEN else null
        val twoBack = twoWordsBefore(leftContext)
            ?: if (previousWord != null && isFirstWordOfClause(leftContext, previousWord)) BOS_TOKEN else null
        val prevLower = previousWord?.lowercase()

        val rawPool = LinkedHashSet<String>(44)
        for (own in ownWords) {
            if (own.length > prefixWord.length && own.lowercase().startsWith(lowerPref) && !isBlocked(own)) {
                rawPool.add(own)
            }
        }
        val neuralHits = if (typingLM.isReady && !leftContext.isNullOrBlank()) {
            typingLM.predictPrefixWordsCached(leftContext, prefixWord, frequency, maxResults = 12)
        } else {
            emptyList()
        }
        val neuralMap = HashMap<String, Double>(neuralHits.size * 2)
        for ((nw, lp) in neuralHits) {
            if (!isBlocked(nw) && nw.length > prefixWord.length && !nw.equals(prefixWord, ignoreCase = true)) {
                rawPool.add(nw)
                neuralMap[nw.lowercase()] = lp
            }
        }
        if (!frequency.isEmpty) {
            for (c in frequency.completions(prefixWord, maxResults = 32)) {
                if (c != BOS_TOKEN && !c.equals(prefixWord, ignoreCase = true) && !isBlocked(c)) {
                    rawPool.add(c)
                }
            }
        }
        if (rawPool.isEmpty()) return emptyList()

        // Also query cached neural token score for lexical completions not already in top-12 neuralHits
        if (typingLM.isReady && !leftContext.isNullOrBlank()) {
            val missing = rawPool.filter { it.lowercase() !in neuralMap }
            if (missing.isNotEmpty()) {
                val cachedLps = typingLM.scoreCandidatesCachedOnly(leftContext, missing)
                for (i in missing.indices) {
                    val lp = cachedLps.getOrNull(i)
                    if (lp != null) neuralMap[missing[i].lowercase()] = lp
                }
            }
        }

        data class RankedComp(val cased: String, val score: Double)
        val ranked = ArrayList<RankedComp>(rawPool.size)
        val seenLower = HashSet<String>(rawPool.size * 2)

        for (raw in rawPool) {
            val isOwn = ownWords.any { it.equals(raw, ignoreCase = true) }
            val cased = if (isOwn) raw else matchingCase(raw, prefixWord)
            val low = cased.lowercase()
            if (low == BOS_TOKEN || !seenLower.add(low)) continue

            val freq = frequency.count(cased)
            var s = if (isOwn) 4.2 else log10(1.0 + freq.toDouble())

            if (effectivePrev != null && !frequency.isEmpty) {
                val bi = frequency.pairCount(cased, effectivePrev)
                if (bi > 0) s += 2.35 * log10(1.0 + bi.toDouble())
                if (twoBack != null) {
                    val tri = frequency.trigramCount(cased, twoBack, effectivePrev)
                    if (tri > 0) s += 3.10 * log10(1.0 + tri.toDouble())
                }
            }

            // Cached neural sentence-context boost (O(1), 0 ms wait!):
            val nlp = neuralMap[low]
            if (nlp != null) {
                s += (8.5 + nlp.coerceIn(-12.0, 0.0)).coerceAtLeast(0.0) * 0.78
            }

            // German morphological subject-verb & determiner-gender-case agreement boost:
            if (prevLower != null) {
                val isCapNoun = cased[0].isUpperCase() && !atStart
                when (prevLower) {
                    "ich" -> if (!isCapNoun && low.endsWith("e") && !low.endsWith("ie")) s += 1.20
                    "du" -> if (!isCapNoun && (low.endsWith("st") || low.endsWith("t"))) s += 1.30
                    "wir", "sie" -> if (!isCapNoun && low.endsWith("en")) s += 1.15
                    "ihr" -> if (!isCapNoun && low.endsWith("t") && !low.endsWith("st")) s += 1.00
                    "der", "einer", "meiner", "deiner", "seiner", "ihrer", "unserer", "zur" -> {
                        if (frequency.capitalisedNoun(low) != null) {
                            s += 1.20
                            // Feminine singular Dativ/Genitiv ("mit der Zugverbindung", "zur Verfügung")
                            if (FEMININE_SINGULAR_NOUN_SUFFIXES.any { low.endsWith(it) }) s += 0.90
                        }
                    }
                    in STRONG_ARTICLES, in DETERMINERS -> if (frequency.capitalisedNoun(low) != null) s += 1.20
                }
            }

            // Mild length penalty only for huge 12+ char extensions on tiny 1-2 char prefixes
            val extraLen = cased.length - prefixWord.length
            if (prefixWord.length <= 2 && extraLen > 8) {
                s -= (extraLen - 8) * 0.12
            }
            ranked.add(RankedComp(cased, s))
        }

        ranked.sortByDescending { it.score }
        return ranked.take(maxResults).map { it.cased }
    }

    private fun findStrongContextualAlternative(
        word: String,
        previousWord: String?,
        leftContext: String?
    ): String? {
        if (word.length < 3 || frequency.isEmpty) return null
        val typedIsColloq = frequency.isColloquial(word)
        // Never try to "upgrade" deliberately typed colloquial words into unrelated words.
        if (typedIsColloq) return null

        val typedCount = frequency.count(word)
        val typedPair = if (previousWord != null) frequency.pairCount(word, previousWord) else 0

        if (typedCount < 500) {
            findDominantDigraphForm(word, typedCount)?.let { return it }
        }

        val pool = LinkedHashSet<String>(48)
        pool.addAll(frequency.symSpellCandidates(word, maxResults = 24))
        if (pool.size < 16) {
            pool.addAll(frequency.nearby(word, maxResults = 16))
        }

        val wordLower = word.lowercase()
        var bestAlt: String? = null
        var bestGain = 0.0

        val cachedNeural = if (typingLM.isReady && !leftContext.isNullOrBlank()) {
            val allCheck = listOf(word) + pool.toList()
            val scores = typingLM.scoreCandidatesCachedOnly(leftContext, allCheck)
            allCheck.indices.associate { allCheck[it].lowercase() to scores.getOrNull(it) }
        } else {
            emptyMap()
        }
        val typedNeural = cachedNeural[wordLower]

        for (cand in pool) {
            if (cand.equals(word, ignoreCase = true) || isBlocked(cand)) continue
            // CRITICAL: Never push a colloquial/slang word ("nehm") over a valid standard word ("nehme")!
            if (frequency.isColloquial(cand)) continue
            if (learnedCorrections.isPairSuppressed(word, cand)) continue

            val d = costBounded(wordLower, cand.lowercase(), 1.5)
            if (d > 1.5) continue
            val candCount = frequency.count(cand)
            val candPair = if (previousWord != null) frequency.pairCount(cand, previousWord) else 0

            val strongByBigram = previousWord != null &&
                candPair >= 15 &&
                candPair >= max(1, typedPair) * 5 &&
                candCount >= max(1, typedCount)
            val strongByFrequency = d <= 1.0 &&
                typedCount < 600 &&
                candCount >= max(1, typedCount) * 20
            val candNeural = cachedNeural[cand.lowercase()]
            val strongByNeural = d <= 1.0 &&
                typedNeural != null &&
                candNeural != null &&
                (candNeural - typedNeural) >= 3.2

            if (strongByBigram || strongByFrequency || strongByNeural) {
                val neuralDelta = if (typedNeural != null && candNeural != null) (candNeural - typedNeural) * 0.4 else 0.0
                val gain = log10(1.0 + candPair.toDouble()) * 2.0 +
                    log10(1.0 + candCount.toDouble()) + neuralDelta - d * 2.5
                if (gain > bestGain) {
                    bestGain = gain
                    bestAlt = matchingCase(cand, word)
                }
            }
        }
        return bestAlt
    }

    private fun collectRetroPool(word: String): List<String> {
        if (word.length < 2 || word.length > 12) return listOf(word)
        val wordLower = word.lowercase()
        val pool = LinkedHashSet<String>(8)
        pool.add(word)
        for (cand in frequency.symSpellCandidates(wordLower, maxResults = 16)) {
            if (cand.equals(word, ignoreCase = true) || isBlocked(cand) || frequency.isColloquial(cand)) continue
            if (learnedCorrections.isPairSuppressed(word, cand)) continue
            if (costBounded(wordLower, cand.lowercase(), 1.0) <= 1.0 && frequency.count(cand) >= 50) {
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
        inlineEmoji: String?,
        allowAutoReplaceOnSpace: Boolean,
        requireStrongDominanceOver: Int? = null
    ): Suggestions {
        val farthest = if (word.length >= 8) {
            min(MAX_EDIT_COST, word.length * 0.26)
        } else {
            min(MAX_EDIT_COST, max(1.25, word.length * 0.24))
        }
        val lower = word.lowercase()
        val seen = HashSet<String>(96)
        val scored = ArrayList<ScoredCandidate>(48)
        val twoBack = twoWordsBefore(leftContext)

        fun consider(candidate: String, isOwn: Boolean, overrideCost: Double? = null) {
            if (candidate.equals(word, ignoreCase = true) || isBlocked(candidate)) return
            if (learnedCorrections.isPairSuppressed(word, candidate)) return
            val cased = matchingCase(candidate, word)
            val key = cased.lowercase()
            if (!seen.add(key)) return
            val d = overrideCost ?: costBounded(lower, key, farthest)
            if (d <= farthest) {
                val isColloq = !isOwn && frequency.isColloquial(cased)
                if (requireStrongDominanceOver != null) {
                    if (isColloq) return
                    val candFreq = frequency.count(cased)
                    val maxAllowedCost = if (key.length == lower.length + 1) 1.0 else 0.75
                    val minDomFreq = if (d <= 0.75) max(2_500, requireStrongDominanceOver * 15) else max(1_800, requireStrongDominanceOver * 25)
                    if (d > maxAllowedCost || candFreq < minDomFreq) return
                }
                val s = scoreCandidateFast(cased, d, isOwn, isColloq, previousWord, twoBack)
                scored.add(ScoredCandidate(cased, d, s, isCompletion = false))
            }
        }

        for (own in ownWords) {
            if (abs(own.length - word.length) <= 2) consider(own, isOwn = true)
        }

        if (word.length >= 2 && !frequency.isEmpty) {
            for (rewritten in germanDigraphRewrites(lower)) {
                if (frequency.isKnown(rewritten)) {
                    consider(frequency.preferredCase(rewritten), isOwn = false, overrideCost = 0.35)
                } else if (rewritten.endsWith("er") && rewritten.length >= 6) {
                    val basePlace = rewritten.dropLast(2)
                    val placeNoun = frequency.capitalisedNoun(basePlace)
                        ?: if (basePlace.length >= 9) recognizeGermanCompound(basePlace.replaceFirstChar { it.titlecase() }) else null
                    if (placeNoun != null) {
                        consider(matchingCase(placeNoun + "er", word), isOwn = false, overrideCost = 0.38)
                    } else if (rewritten.length >= 9) {
                        val compDigraph = recognizeGermanCompound(matchingCase(rewritten, word))
                        if (compDigraph != null) consider(compDigraph, isOwn = false, overrideCost = 0.40)
                    }
                } else if (rewritten.length >= 9) {
                    val compDigraph = recognizeGermanCompound(matchingCase(rewritten, word))
                    if (compDigraph != null) {
                        consider(compDigraph, isOwn = false, overrideCost = 0.40)
                    }
                }
            }

            for (cand in frequency.symSpellCandidates(lower, maxResults = 48)) {
                consider(cand, isOwn = false)
            }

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

            if (lower.length >= 3) {
                for (i in lower.indices) {
                    val deleted = lower.removeRange(i, i + 1)
                    if (frequency.isKnown(deleted)) {
                        consider(frequency.preferredCase(deleted), isOwn = false)
                    } else if (deleted.length >= 9 && i > 0 && lower[i] == lower[i - 1]) {
                        val compDel = recognizeGermanCompound(matchingCase(deleted, word))
                        if (compDel != null) consider(compDel, isOwn = false, overrideCost = 0.50)
                    }
                }
            }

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

            // Do not synthesize zero-frequency neighbor-substituted compounds (prevents "Hauptknackpunkt" -> "Hauptkjackpunkt");
            // 1-edit compound typos are handled safely by `repairSingleTypoCompound` with verified high-frequency stems.

            if (lower.length >= 3) {
                val sb = StringBuilder(lower.length + 1)
                val needsWideInserts = scored.none { it.cost <= 0.75 }
                for (i in lower.indices) {
                    sb.setLength(0)
                    sb.append(lower, 0, i + 1).append(lower[i]).append(lower, i + 1, lower.length)
                    val doubled = sb.toString()
                    if (frequency.isKnown(doubled)) {
                        consider(frequency.preferredCase(doubled), isOwn = false)
                    }
                    if (needsWideInserts) {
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
                }
                if (needsWideInserts) {
                    for (ins in COMMON_INSERT_CHARS) {
                        val trailing = lower + ins
                        if (frequency.isKnown(trailing)) {
                            consider(frequency.preferredCase(trailing), isOwn = false)
                        }
                    }
                }
            }
        }

        if (scored.none { it.cost <= 0.75 }) {
            for (cand in frequency.nearby(word, maxResults = 24)) {
                consider(cand, isOwn = false)
            }
        }

        val rankedCompletions = rankContextualCompletions(word, previousWord, leftContext, maxResults = 4)
        var topCompletion: String? = rankedCompletions.firstOrNull()
        for ((cIdx, cased) in rankedCompletions.withIndex()) {
            if (!seen.add(cased.lowercase())) continue
            val extraChars = cased.length - word.length
            val pseudoCost = 0.62 + cIdx * 0.14 + min(0.55, extraChars * 0.04)
            val s = scoreCandidateFast(
                cased,
                pseudoCost,
                isOwn = false,
                isColloquial = false,
                previousWord = previousWord,
                twoWordsBack = twoBack
            )
            scored.add(ScoredCandidate(cased, pseudoCost, s, isCompletion = true))
        }

        if (requireStrongDominanceOver == null) {
            val split = missedSpaceSplit(word, previousWord)
            if (split != null && seen.add(split.text.lowercase())) {
                val splitCost = if (word.first().isLowerCase() && word.length <= 10 && split.shortest >= 3) 0.5 else 1.15
                val s = scoreSplit(split.text, splitCost, previousWord)
                scored.add(ScoredCandidate(split.text, splitCost, s, isCompletion = false))
            }
            // 1-edit productive German compound repair ("Krankenkassnekarte" -> "Krankenkassenkarte",
            // "Ländersspiel" -> "Länderspiel", "Honorartätigeit" -> "Honorartätigkeit")!
            if (word.length >= 10 && scored.none { !it.isCompletion && it.cost <= 1.0 }) {
                val repairedCompound = repairSingleTypoCompound(word)
                if (repairedCompound != null && seen.add(repairedCompound.lowercase())) {
                    val d = costBounded(lower, repairedCompound.lowercase(), 1.5)
                    if (d <= 1.25) {
                        scored.add(ScoredCandidate(repairedCompound, d, d - 1.15, isCompletion = false))
                    }
                }
            }
        }

        if (scored.isEmpty()) {
            return Suggestions(
                typed = word,
                best = inlineEmoji,
                candidatesForRetroactive = listOf(word)
            )
        }
        scored.sortBy { it.score }

        // Stage 2: Neural sentence-context reranking!
        // - When `useNeuralLm == true`, runs full batched/prefix ONNX scoring.
        // - Even when `useNeuralLm == false` (synchronous fast `onSpace()`), consults the O(1)
        //   already-cached prefix log-probs (`scoreCandidatesCachedOnly`, 0.001 ms, zero wait!).
        if (typingLM.isReady && !leftContext.isNullOrBlank()) {
            val limit = min(LM_RERANK_TOP_K, scored.size)
            val topWords = List(limit) { scored[it].word }
            val scores = if (useNeuralLm) {
                typingLM.scoreCandidates(leftContext, topWords)
            } else {
                typingLM.scoreCandidatesCachedOnly(leftContext, topWords)
            }
            var applied = false
            for (i in 0 until limit) {
                val ll = scores.getOrNull(i)
                if (ll != null) {
                    val item = scored[i]
                    scored[i] = item.copy(score = item.score - 0.30 * ll.coerceIn(-12.0, 0.0))
                    applied = true
                }
            }
            if (applied) {
                scored.subList(0, limit).sortBy { it.score }
            }
        }

        val top = scored[0]
        var secondCandidate = scored.firstOrNull { !it.word.equals(top.word, ignoreCase = true) }
        // Measure confidence margin exclusively against competing non-completion typo fixes so a valid
        // completion ("kannst" for "kannn", "nichts" for "nict") NEVER blocks fixing the typo!
        val secondTypoCandidate = scored.firstOrNull { !it.isCompletion && !it.word.equals(top.word, ignoreCase = true) }

        if (topCompletion != null &&
            !top.isCompletion &&
            !top.word.equals(topCompletion, ignoreCase = true) &&
            (secondCandidate == null || (!secondCandidate.isCompletion && secondCandidate.cost >= 1.0))
        ) {
            secondCandidate = ScoredCandidate(topCompletion, 0.85, top.score + 0.5, isCompletion = true)
        }

        val scoreMargin = secondTypoCandidate?.let { it.score - top.score } ?: Double.POSITIVE_INFINITY
        val clearlyBest = scoreMargin >= 0.18
        val sameStemInflection = secondTypoCandidate != null &&
            top.word.length >= 4 &&
            secondTypoCandidate.word.length >= 4 &&
            top.word.take(4).equals(secondTypoCandidate.word.take(4), ignoreCase = true)

        val topFreq = frequency.count(top.word)
        val isOwnTarget = ownWords.any { it.equals(top.word, ignoreCase = true) }
        val isSplit = ' ' in top.word
        val isCompoundTarget = !isSplit && top.word.length >= 8 && recognizeGermanCompound(top.word) != null
        val isDigraphTop = !isSplit && germanDigraphRewrites(lower).any { it == top.word.lowercase() }
        val isDoubleTapDeletion = !isSplit && top.word.length == word.length - 1 && top.cost <= 0.55 && (topFreq >= 8 || isCompoundTarget)
        val isMissingOneChar = !isSplit && top.word.length == word.length + 1 && word.length >= 4 && top.cost <= 1.0
        val atSentenceStart = isAtSentenceStart(leftContext)

        // Never auto-split a capitalized German compound noun ("Wegmarke" != "Weg marke") on Space!
        val capitalSplitBlock = isSplit && word.first().isUpperCase()

        val prevIsStrongDet = previousWord?.lowercase()?.let {
            it in STRONG_ARTICLES || it in DETERMINERS || isLikelyAttributiveAdjective(it)
        } == true
        // Protect mid-sentence capitalized proper names/titles ("Big", "Abu", "Clerk", "Hatfield House")
        // against mangling while fixing genuine German noun typos ("einen Tisfh" -> "Tisch", "das Reetaurant" -> "Restaurant",
        // "für Feitag" -> "Freitag", "Voormacht" -> "Vormacht", "Buero" -> "Büro")!
        val properNameRisk = !atSentenceStart &&
            word.first().isUpperCase() &&
            !isOwnTarget &&
            !isSplit &&
            !isCompoundTarget &&
            !isDigraphTop &&
            !isDoubleTapDeletion &&
            !(
                (top.cost <= 0.75 && (topFreq >= 320 || (prevIsStrongDet && topFreq >= 110))) ||
                    (isMissingOneChar && (topFreq >= 420 || (prevIsStrongDet && topFreq >= 180)))
                )
        val rareTargetRisk = !isOwnTarget && !isSplit && !isCompoundTarget && !isDigraphTop && !isDoubleTapDeletion && top.cost > 0.75 && word.length <= 9 && topFreq < 25
        val inflectionMangleRisk = !isOwnTarget && !isSplit && !isDoubleTapDeletion && word.length >= 9 && isPureGermanInflectionSuffixChange(lower, top.word.lowercase())
        val compFreq = topCompletion?.let { frequency.count(it) } ?: 0
        val shortPrefixVsCompletionGuard = word.length in 1..3 &&
            compFreq >= 150 &&
            !top.isCompletion &&
            !isDigraphTop &&
            !(top.cost <= 0.55 && topFreq >= max(4_500, compFreq * 3))

        val confident = allowAutoReplaceOnSpace &&
            !top.isCompletion &&
            !capitalSplitBlock &&
            !properNameRisk &&
            !rareTargetRisk &&
            !inflectionMangleRisk &&
            !shortPrefixVsCompletionGuard &&
            !learnedCorrections.isPairSuppressed(word, top.word) &&
            when {
                isDoubleTapDeletion && scoreMargin >= 0.08 -> true
                isCompoundTarget && top.cost <= 1.0 -> true
                word.length == 2 -> top.cost <= 0.5 && topFreq >= 20_000 && scoreMargin >= 0.35
                top.cost <= 0.75 && word.length >= 3 && (topFreq >= 35 || isOwnTarget || isSplit) && scoreMargin >= 0.08 -> true
                isMissingOneChar && topFreq >= 80 && scoreMargin >= 0.12 -> true
                word.length >= 6 && top.cost <= 1.50 && scoreMargin >= 0.32 && (topFreq >= 160 || isCompoundTarget) -> true
                word.length >= 3 && top.cost <= 1.25 ->
                    clearlyBest || (sameStemInflection && top.cost <= 1.0 && scoreMargin >= 0.08)
                else -> false
            }

        // CRITICAL UX INVARIANT FOR PREFIX TYPING ("mor" -> ["mir", "morgen"], "Mor" -> ["Morgen"], "Hon" -> ["Honorartätigkeit"]):
        // 1. If `!confident` and contextual completions exist, lead with `comp1` & `comp2` instead of random short neighbors!
        // 2. If `confident == true` (a genuine high-frequency single-key slip like "mor" -> "mir"), STILL place `topCompletion`
        //    ("morgen") in `second` so both tap-completion and Space-slip-fix succeed simultaneously!
        if (!confident && topCompletion != null && word.length in 1..7) {
            val comp1 = topCompletion
            val comp2 = rankedCompletions.getOrNull(1)
            val altTypo = if (!top.isCompletion && !top.word.equals(comp1, ignoreCase = true)) top.word else secondTypoCandidate?.word
            val secondSlot = (if (word.length >= 4) inlineEmoji else null)
                ?: comp2
                ?: altTypo?.takeIf { !it.equals(comp1, ignoreCase = true) }
            val retroPool = buildList {
                add(word)
                add(comp1)
                for (c in scored.take(4)) add(c.word)
            }.distinct().take(6)
            return Suggestions(
                typed = word,
                best = comp1,
                second = secondSlot,
                replacesOnSpace = false,
                candidatesForRetroactive = retroPool
            )
        }

        val secondDisplay = (if (word.length >= 4) inlineEmoji else null)
            ?: topCompletion?.takeIf { !it.equals(top.word, ignoreCase = true) }
            ?: secondCandidate?.word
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
        isColloquial: Boolean,
        previousWord: String?,
        twoWordsBack: String?
    ): Double {
        if (isOwn || frequency.isEmpty) return editCost
        val count = frequency.count(candidate)
        // Slight penalty on colloquial-only targets so standard German wins ties while slang
        // typos ("scheise" -> "Scheiße", "digha" -> "digga") still resolve cleanly when close!
        val colloquialPenalty = if (isColloquial) 0.42 else 0.0
        var s = editCost + colloquialPenalty - 0.25 * log10(1.0 + count.toDouble()) + if (count == 0) 1.0 else 0.0
        if (previousWord != null) {
            val pair = frequency.pairCount(candidate, previousWord)
            if (pair > 0) s -= 0.28 * log10(1.0 + pair.toDouble())
            if (twoWordsBack != null) {
                val tri = frequency.trigramCount(candidate, twoWordsBack, previousWord)
                if (tri > 0) s -= 0.32 * log10(1.0 + tri.toDouble())
            }
        }
        return s
    }

    private fun scoreSplit(splitText: String, editCost: Double, previousWord: String? = null): Double {
        val parts = splitText.split(' ')
        if (parts.size != 2 || frequency.isEmpty) return editCost
        val c0 = frequency.count(parts[0])
        val c1 = frequency.count(parts[1])
        val rarer = min(c0, c1)
        val pair = frequency.pairCount(parts[1], parts[0])
        val prevPair = if (previousWord != null) frequency.pairCount(parts[0], previousWord) else 0
        var s = if (pair > 0) {
            editCost - 0.25 * log10(1.0 + rarer.toDouble()) - 0.25 * log10(1.0 + pair.toDouble())
        } else if (rarer >= 1_200) {
            editCost - 0.22 * log10(1.0 + rarer.toDouble())
        } else {
            editCost
        }
        if (prevPair > 0) {
            s -= 0.22 * log10(1.0 + prevPair.toDouble())
        }
        return s
    }

    private fun missedSpaceSplit(word: String, previousWord: String? = null): SplitCandidate? {
        if (word.length < 4 || '-' in word) return null
        val cuts = (2..(word.length - 2)).sortedBy { abs(2 * it - word.length) }
        var bestSplit: SplitCandidate? = null
        var bestScore = Double.MAX_VALUE
        for (cut in cuts) {
            val left = word.substring(0, cut)
            val right = word.substring(cut)
            val leftMin = if (left.length == 2) 5_000 else 250
            val rightMin = if (right.length == 2) 5_000 else 250
            if (!frequency.isColloquial(left) && !frequency.isColloquial(right) &&
                frequency.count(left) >= leftMin && frequency.count(right) >= rightMin
            ) {
                val candText = "$left $right"
                val sc = scoreSplit(candText, 0.5, previousWord)
                if (sc < bestScore) {
                    bestScore = sc
                    bestSplit = SplitCandidate(candText, min(left.length, right.length))
                }
            }
        }
        return bestSplit
    }

    /**
     * Checks whether [stem] is a verified >= 4-char German compound stem, including productive
     * German subtractive `-e` noun stems (*Tilgungs-e*, e.g. `Wochenende -> Wochenend-planung`,
     * `Sprache -> Sprach-modell`, `Miete -> Miet-vertrag`, `Grenze -> Grenz-übergang`).
     */
    private fun isValidLeftCompoundStem(stem: String): Boolean {
        if (stem.length == 3) return stem in CORE_3CHAR_COMPOUND_PREFIXES
        if (stem.length < 4) return false
        if (frequency.isCompoundStem(stem)) return true
        val withE = stem + "e"
        return frequency.isCompoundStem(withE) && frequency.capitalisedNoun(withE) != null
    }

    /**
     * Strict 2- or 3-stem German compound recognizer: requires >= 8 chars total, zero triple/illegal
     * doubled consonants, and verified content stems (`isCompoundStem` / *Tilgungs-e* / core 3-char noun prefix)
     * so valid compounds (`Wegmarke`, `Biotechindustrie`, `Mischwaldflächen`, `Biosphärenrind`) are recognized cleanly.
     */
    private fun recognizeGermanCompound(word: String, minRightStemFreq: Int = 0, depth: Int = 0): String? {
        if (word.length < 8 || frequency.isEmpty || !word.all { it.isLetter() }) return null
        val lower = word.lowercase()
        for (k in 0 until lower.length - 1) {
            if (k + 2 < lower.length && lower[k] == lower[k + 1] && lower[k] == lower[k + 2]) return null
            if (lower[k] == lower[k + 1] && lower[k] in "wkvjqyhßäöü") return null
        }
        val fugen = arrayOf("", "s", "n", "en", "es", "e", "er")
        val minLeft = if (word.length >= 8) 3 else 4
        for (splitAt in minLeft..lower.length - 4) {
            val left = lower.substring(0, splitAt)
            if (!isValidLeftCompoundStem(left)) continue
            for (f in fugen) {
                val rightStart = splitAt + f.length
                if (lower.length - rightStart < 4) continue
                val right = lower.substring(rightStart)
                val rightValid = (frequency.isCompoundStem(right) && (minRightStemFreq <= 0 || frequency.count(right) >= minRightStemFreq)) ||
                    (depth == 0 && right.length >= 8 && recognizeGermanCompound(right, minRightStemFreq, depth = 1) != null)
                if (!rightValid) continue
                val isNoun = frequency.capitalisedNoun(right) != null ||
                    word.first().isUpperCase() ||
                    (depth == 0 && right.length >= 8 && recognizeGermanCompound(right, minRightStemFreq, depth = 1)?.first()?.isUpperCase() == true)
                return if (isNoun) {
                    word.replaceFirstChar { it.titlecase() }
                } else {
                    word
                }
            }
        }
        // Recognize productive German feminine agent compounds ("Werbetexterin" = "Werbetexter" + "in",
        // "Projektleiterinnen" = "Projektleiter" + "innen") when the masculine base is a valid compound!
        if (depth == 0) {
            if (lower.endsWith("in") && word.length >= 10) {
                val mascBase = word.dropLast(2)
                if (frequency.capitalisedNoun(mascBase.lowercase()) != null || recognizeGermanCompound(mascBase, minRightStemFreq, depth = 1) != null) {
                    return word.replaceFirstChar { it.titlecase() }
                }
            } else if (lower.endsWith("innen") && word.length >= 13) {
                val mascBase = word.dropLast(5)
                if (frequency.capitalisedNoun(mascBase.lowercase()) != null || recognizeGermanCompound(mascBase, minRightStemFreq, depth = 1) != null) {
                    return word.replaceFirstChar { it.titlecase() }
                }
            }
        }
        return null
    }

    /**
     * Repairs a 1-edit slip inside a productive >= 10-char German compound word where one stem is exact
     * and the other stem has an adjacent-key slip, transposition, doubled tap, or missing interior letter
     * ("Krankenkassnekarte" -> "Krankenkassenkarte", "Ländersspiel" -> "Länderspiel",
     * "Honorartätigeit" -> "Honorartätigkeit") without ever deleting valid bridge consonants.
     */
    private fun repairSingleTypoCompound(word: String): String? {
        if (word.length < 10 || frequency.isEmpty || !word.all { it.isLetter() }) return null
        if (recognizeGermanCompound(word) != null) return null
        val lower = word.lowercase()
        val fugen = arrayOf("", "s", "n", "en")

        fun fixOneStem(stem: String, isLeft: Boolean): String? {
            if (stem.length < 4) return null
            var bestStem: String? = null
            var bestScore = Double.MAX_VALUE
            for (cand in frequency.symSpellCandidates(stem, maxResults = 16)) {
                val cl = cand.lowercase()
                val validStem = if (isLeft) isValidLeftCompoundStem(cl) else frequency.isCompoundStem(cl)
                if (cl.length < 4 || !validStem || frequency.count(cl) < 120) continue
                // Never delete a non-duplicate character (e.g. 'd' in "Wochenend-planung"); only allow
                // neighbor sub / transposition / double-tap removal (d <= 0.75) or missing letter (cl.len == stem.len + 1).
                val d = costBounded(stem, cl, 1.0)
                val isSafeEdit = d <= 0.75 || (d <= 1.0 && cl.length == stem.length + 1 && stem.length >= 5)
                if (isSafeEdit) {
                    val s = d - 0.20 * log10(1.0 + frequency.count(cl).toDouble())
                    if (s < bestScore) {
                        bestScore = s
                        bestStem = cl
                    }
                }
            }
            return bestStem
        }

        for (splitAt in 4..lower.length - 4) {
            val left = lower.substring(0, splitAt)
            val leftExact = isValidLeftCompoundStem(left)
            for (f in fugen) {
                val rightStart = splitAt + f.length
                if (lower.length - rightStart < 4) continue
                val right = lower.substring(rightStart)
                val rightExact = frequency.isCompoundStem(right)
                if (leftExact && !rightExact) {
                    val fixedRight = fixOneStem(right, isLeft = false) ?: continue
                    val joined = left + f + fixedRight
                    val isNoun = frequency.capitalisedNoun(fixedRight) != null || word[0].isUpperCase()
                    return if (isNoun) joined.replaceFirstChar { it.titlecase() } else joined
                } else if (!leftExact && rightExact) {
                    val fixedLeft = fixOneStem(left, isLeft = true) ?: continue
                    val joined = fixedLeft + f + right
                    val isNoun = frequency.capitalisedNoun(right) != null || word[0].isUpperCase()
                    return if (isNoun) joined.replaceFirstChar { it.titlecase() } else joined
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
        const val BACKING_NOUN = 90
        const val LM_RERANK_TOP_K = 5
        const val MAX_EDIT_COST = 2.25

        private val COMMON_INSERT_CHARS = charArrayOf('e', 'n', 'r', 's', 't', 'c', 'h', 'l', 'i')

        internal val CONTRACTIONS: Map<String, String> = WordFrequency.BUILTIN_SHORTCUTS

        val STRONG_ARTICLES = setOf(
            "ein", "eine", "einen", "einem", "einer", "eines",
            "ne", "nen", "nem", "ner",
            "kein", "keine", "keinen", "keinem", "keiner",
            "im", "am", "zum", "zur", "vom", "beim", "ins", "ans",
            "jede", "jeden", "jedem", "jeder"
        )

        val DETERMINERS = setOf(
            "der", "die", "das", "den", "dem", "des",
            "mein", "meine", "meinen", "meinem", "meiner", "meines",
            "dein", "deine", "deinen", "deinem", "deiner", "deines",
            "sein", "seine", "seinen", "seinem", "seiner", "seines",
            "ihr", "ihre", "ihren", "ihrem", "ihrer",
            "unser", "unsere", "unseren", "unserem", "unserer",
            "euer", "eure", "euren", "eurem", "eurer",
            "dieser", "diese", "dieses", "diesen", "diesem",
            "alle", "viele", "mehrere", "solche", "welche",
            "nächste", "nächsten", "nächstes", "letzte", "letzten", "schönen", "schönes"
        )

        val ARTICLES: Set<String> = STRONG_ARTICLES

        private val ROWS = listOf(
            "qwertzuiopü",
            "asdfghjklöä",
            "yxcvbnmß"
        )
        private val ROW_START = doubleArrayOf(0.0, 0.0, 1.5)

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
            val skipShortVowelSz = MODERN_SHORT_VOWEL_SS_SUFFIXES.any { lower.endsWith(it) } || lower.startsWith("miss")
            val pairs = arrayOf("ae" to "ä", "oe" to "ö", "ue" to "ü", "ss" to "ß")
            for ((src, dst) in pairs) {
                if (src == "ss" && skipShortVowelSz) continue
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
                if (!skipShortVowelSz) {
                    val withSz = combined.replace("ss", "ß")
                    if (withSz != combined && withSz !in out) out.add(withSz)
                }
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

        private const val BOS_TOKEN = "^bos"

        private val SKIPPABLE_MITTELFELD_PARTICLES = setOf(
            "auch", "noch", "jetzt", "heute", "morgen", "mal", "kurz", "schon", "einfach", "gerne", "bitte", "gleich"
        )

        private val DATIVE_FRAME_PRONOUNS = setOf("mir", "dir", "sich", "uns", "euch", "ihnen", "ihm", "ihr")
        private val NEHMEN_FORMS = setOf("nehme", "nimmst", "nimmt", "nehmen", "nehmt", "nahm", "genommen")
        private val MACHEN_FORMS = setOf("mache", "machst", "macht", "machen")
        private val GEBEN_FORMS = setOf("gebe", "gibst", "gibt", "geben", "gebt", "gab")
        private val SAGEN_FORMS = setOf("sage", "sagst", "sagt", "sagen")

        private fun idiomaticVerbDativeTargets(verb: String, pronoun: String): List<String> {
            if (pronoun.lowercase() !in DATIVE_FRAME_PRONOUNS) return emptyList()
            return when (verb.lowercase()) {
                in NEHMEN_FORMS -> listOf("frei", "Zeit", "Urlaub")
                in MACHEN_FORMS -> listOf("Sorgen", "Gedanken")
                in GEBEN_FORMS -> listOf("Bescheid", "Recht")
                in SAGEN_FORMS -> listOf("Bescheid")
                else -> emptyList()
            }
        }

        private val SUBJECT_PRONOUNS_BEFORE_VERB = setOf("ich", "du", "er", "sie", "es", "wir", "ihr", "man")
        private val QUESTION_WORDS_BEFORE_VERB = setOf("wie", "was", "wann", "warum", "wieso", "weshalb", "wo", "wohin", "woher")

        private val VERB_NOUN_HOMOGRAPHS = setOf(
            "fahrt", "essen", "leben", "laufen", "spielen", "arbeiten", "schlafen", "trinken",
            "lesen", "schreiben", "fahren", "gehen", "kommen", "nehmen", "geben", "sehen",
            "berichte", "liebe", "wünsche", "grüße", "fragen", "antworten", "folgen", "sorgen",
            "kosten", "stellen", "regeln", "formen", "runden", "teile", "ruf", "rufe"
        )

        private val TIME_ADVERBS_BEFORE_DAYPART = setOf(
            "heute", "gestern", "vorgestern", "morgen", "übermorgen",
            "montag", "dienstag", "mittwoch", "donnerstag", "freitag", "samstag", "sonntag"
        )
        private val DAYPART_NOUNS = setOf("morgen", "vormittag", "mittag", "nachmittag", "abend", "nacht", "früh")

        private val FEMININE_SINGULAR_NOUN_SUFFIXES = arrayOf(
            "ung", "heit", "keit", "schaft", "tion", "tät", "fahrt", "kunft", "karte", "verbindung", "marke", "jagd"
        )

        private val LATINATE_PARTICIPLE_SUFFIXES = arrayOf(
            "iert", "ierte", "ierten", "iertes", "ierter"
        )

        private val CORE_3CHAR_COMPOUND_PREFIXES = setOf(
            "weg", "zug", "bus", "uhr", "tag", "bau", "rad", "see", "hof", "tee", "bad", "gas", "not", "ort", "ton", "tor", "amt", "bio", "eis", "neu", "alt", "roh", "vor", "aus", "ein", "mit", "auf", "bei"
        )

        private val GERMAN_INFLECTION_ENDINGS = setOf("", "e", "en", "er", "em", "es", "s", "n", "r", "m", "t", "te", "ten", "st")

        private val MODERN_SHORT_VOWEL_SS_SUFFIXES = arrayOf(
            "fluss", "schluss", "prozess", "kongress", "express", "stress", "business", "fitness",
            "kompromiss", "schloss", "geschoss", "genuss", "kuss", "nuss", "pass", "fass", "hass",
            "nass", "blass", "krass", "lass", "muss", "dass", "riss", "biss", "gewiss"
        )

        private val NOUN_PREPOSITIONS = setOf(
            "für", "mit", "ohne", "gegen", "durch", "über", "unter", "hinter", "neben",
            "zwischen", "während", "trotz", "wegen", "seit", "nach", "vor", "bei", "aus", "von"
        )

        private fun isLikelyAttributiveAdjective(lowerWord: String): Boolean {
            if (lowerWord.length < 4 || lowerWord in SUBJECT_PRONOUNS_BEFORE_VERB || lowerWord in NOUN_PREPOSITIONS) {
                return false
            }
            return lowerWord.endsWith("e") ||
                lowerWord.endsWith("en") ||
                lowerWord.endsWith("er") ||
                lowerWord.endsWith("em") ||
                lowerWord.endsWith("es")
        }

        private fun isPureGermanInflectionSuffixChange(typedLower: String, candLower: String): Boolean {
            var common = 0
            val minLen = min(typedLower.length, candLower.length)
            while (common < minLen && typedLower[common] == candLower[common]) common++
            if (common < minLen - 1 || common < 7) return false
            // A fat-finger doubled trailing character ("Flughafenn", "Kontinentt", "enttäuschtt", "mitbringeen")
            // is a double-tap typo, NEVER a German grammatical inflection!
            if (typedLower.length > candLower.length && common > 0 && typedLower[common] == typedLower[common - 1]) {
                return false
            }
            val remA = typedLower.substring(common)
            val remB = candLower.substring(common)
            return remA in GERMAN_INFLECTION_ENDINGS && remB in GERMAN_INFLECTION_ENDINGS
        }

        private fun isFirstWordOfClause(leftContext: String?, previousWord: String): Boolean {
            if (leftContext.isNullOrBlank()) return false
            val beforePrev = leftContext.trimEnd().removeSuffix(previousWord).trimEnd()
            return beforePrev.isEmpty() || beforePrev.last() in ".!?\n"
        }

        private fun isAtSentenceStart(leftContext: String?): Boolean {
            if (leftContext.isNullOrBlank()) return true
            val trimmed = leftContext.trimEnd()
            if (trimmed.isEmpty()) return true
            return trimmed.last() in ".!?\n"
        }

        /** Extracts word `t-2` inside the same clause (stops across `.` `!` `?` `\n`). */
        fun twoWordsBefore(text: String?): String? {
            if (text.isNullOrEmpty()) return null
            val current = currentWordBefore(text)
            var end1 = text.length - current.length
            while (end1 > 0 && text[end1 - 1] == ' ') end1--
            var start1 = end1
            while (start1 > 0 && isWordBoundaryChar(text[start1 - 1])) start1--
            if (start1 >= end1) return null
            var end2 = start1
            while (end2 > 0 && (text[end2 - 1] == ' ' || text[end2 - 1] == ',')) end2--
            if (end2 <= 0 || text[end2 - 1] in ".!?\n") return null
            var start2 = end2
            while (start2 > 0 && isWordBoundaryChar(text[start2 - 1])) start2--
            return if (start2 < end2) text.substring(start2, end2) else null
        }

        /** Extracts word `t-3` inside the same clause (stops across `.` `!` `?` `\n`). */
        fun threeWordsBefore(text: String?): String? {
            if (text.isNullOrEmpty()) return null
            val current = currentWordBefore(text)
            var pos = text.length - current.length
            repeat(2) {
                while (pos > 0 && (text[pos - 1] == ' ' || text[pos - 1] == ',')) pos--
                if (pos <= 0 || text[pos - 1] in ".!?\n") return null
                val end = pos
                while (pos > 0 && isWordBoundaryChar(text[pos - 1])) pos--
                if (pos >= end) return null
            }
            while (pos > 0 && (text[pos - 1] == ' ' || text[pos - 1] == ',')) pos--
            if (pos <= 0 || text[pos - 1] in ".!?\n") return null
            val end3 = pos
            while (pos > 0 && isWordBoundaryChar(text[pos - 1])) pos--
            return if (pos < end3) text.substring(pos, end3) else null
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

        fun cost(typed: String, candidate: String): Double =
            costBounded(typed.lowercase(), candidate.lowercase(), Double.POSITIVE_INFINITY)

        internal fun costBounded(a: String, b: String, maxCost: Double): Double {
            val m = a.length
            val n = b.length
            if (m == 0 || n == 0) return max(m, n).toDouble()
            if (a == b) return 0.0
            if (abs(m - n) * 0.5 > maxCost) return maxCost + 1.0

            var prev2 = DoubleArray(n + 1)
            var prev1 = DoubleArray(n + 1)
            for (j in 1..n) {
                val insCost = if (j > 1 && b[j - 1] == b[j - 2]) 0.5 else 1.0
                prev1[j] = prev1[j - 1] + insCost
            }
            var curr = DoubleArray(n + 1)

            for (i in 1..m) {
                val ai = a[i - 1]
                val delCost = if (i > 1 && ai == a[i - 2]) 0.5 else 1.0
                curr[0] = prev1[0] + delCost
                var rowMin = curr[0]
                val ia = ai.code
                for (j in 1..n) {
                    val bj = b[j - 1]
                    val ib = bj.code
                    val insCost = if (j > 1 && bj == b[j - 2]) 0.5 else 1.0
                    val subCost = if (ia < 256 && ib < 256) SUB_COST_TABLE[(ia shl 8) or ib] else substitutionCost(ai, bj)
                    val sub = prev1[j - 1] + subCost
                    var best = min(min(prev1[j] + delCost, curr[j - 1] + insCost), sub)
                    if (i > 1 && j > 1 && ai == b[j - 2] && a[i - 2] == bj) {
                        best = min(best, prev2[j - 2] + 0.75)
                    }
                    curr[j] = best
                    if (best < rowMin) rowMin = best
                }
                if (rowMin > maxCost) return maxCost + 1.0
                val tmp = prev2
                prev2 = prev1
                prev1 = curr
                curr = tmp
            }
            return prev1[n]
        }
    }
}
