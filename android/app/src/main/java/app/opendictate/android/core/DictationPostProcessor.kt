package app.opendictate.android.core

import kotlin.math.abs
import kotlin.math.min

/**
 * Offline Phase-4 dictation post-processor pairing Parakeet output with `OpenDictate-DE-38M`
 * and the user's local personal vocabulary.
 *
 * Faithful transcription invariant ("treue Abschrift"):
 * - Never paraphrases, summarizes, inserts, or deletes sentences/clauses.
 * - Preserves all punctuation and whitespace.
 * - Only modifies tokens via:
 *   1. User's explicit local personal vocabulary (exact case restoration, 2-word join like
 *      "Open Dictate" -> "OpenDictate", or close phonetic spelling match for non-common words).
 *   2. Whitelisted same-sounding German homophones (`das/dass`, `seid/seit`, `wieder/wider`, ...)
 *      ONLY when the neural LM prefers the alternative by at least [minLmGainNats].
 */
class DictationPostProcessor(
    private val frequency: WordFrequency = WordFrequency(),
    private val typingLM: TypingLanguageModel = NoOpTypingLanguageModel,
    private val minLmGainNats: Double = DEFAULT_MIN_LM_GAIN_NATS
) {

    data class HomophoneAlt(val word: String, val forceCapitalize: Boolean = false)

    data class RefineResult(
        val text: String,
        val replacements: Int,
        val homophoneFixes: Int,
        val vocabularyFixes: Int
    )

    fun refine(
        text: String,
        personalWords: Set<String> = emptySet(),
        allowLm: Boolean = true
    ): RefineResult {
        if (text.isBlank()) return RefineResult(text, 0, 0, 0)

        val segments = tokenizePreservingLayout(text).toMutableList()
        var vocabFixes = 0
        var homophoneFixes = 0

        // Pass 1: Personal vocabulary (2-word joins, exact case normalization, close phonetic match).
        if (personalWords.isNotEmpty()) {
            vocabFixes = applyPersonalVocabulary(segments, personalWords)
        }

        // Pass 2: Same-sounding German homophones verified by OpenDictate-DE-38M.
        if (allowLm && typingLM.isReady) {
            homophoneFixes = applyHomophoneCheck(segments)
        }

        val rebuilt = buildString(text.length + 8) {
            for (seg in segments) append(seg.text)
        }
        return RefineResult(
            text = rebuilt,
            replacements = vocabFixes + homophoneFixes,
            homophoneFixes = homophoneFixes,
            vocabularyFixes = vocabFixes
        )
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

        // 1a. Collapse 2-word split brand/compound names (e.g. "Open Dictate" -> "OpenDictate", "Pull Request" -> "Pull-Request").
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

        // 1b. Single-word exact case match or close phonetic/edit match for rare/OOV dictated words.
        for (i in segments.indices) {
            val seg = segments[i]
            if (!seg.isWord) continue
            val word = seg.text
            val lower = word.lowercase()

            // Exact case-insensitive match (e.g. "opendictate" -> "OpenDictate", "github" -> "GitHub").
            val exact = exactByLower[lower]
            if (exact != null) {
                val styled = applyLeadingCaseIfSentenceStart(exact, segments, i)
                if (styled != word) {
                    seg.text = styled
                    fixes++
                }
                continue
            }

            // Close phonetic/spelling match ONLY for words >= 5 chars that are NOT common standard German words.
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

    private fun applyHomophoneCheck(segments: MutableList<Segment>): Int {
        var fixes = 0
        var checked = 0

        for (i in segments.indices) {
            if (checked >= MAX_HOMOPHONES_PER_DICTATION) break
            val seg = segments[i]
            if (!seg.isWord) continue

            val original = seg.text
            val lower = original.lowercase()
            val alts = HOMOPHONE_MAP[lower] ?: continue
            checked++

            val prefix = buildContextWindow(segments, i, before = true)
            val suffix = buildContextWindow(segments, i, before = false)
            if (prefix.isBlank() && suffix.isBlank()) continue

            val sentenceStart = isSentenceStart(segments, i)
            val candidates = ArrayList<String>(1 + alts.size)
            candidates.add(original)
            for (alt in alts) {
                candidates.add(formatHomophoneCase(alt, original, sentenceStart))
            }

            val scores = typingLM.scoreCandidates(prefix, candidates, suffix)
            val origScore = scores.firstOrNull() ?: continue

            var bestIdx = -1
            var bestGain = minLmGainNats
            for (cIdx in 1 until candidates.size) {
                val altScore = scores.getOrNull(cIdx) ?: continue
                val gain = altScore - origScore
                if (gain >= bestGain) {
                    bestGain = gain
                    bestIdx = cIdx
                }
            }

            if (bestIdx > 0) {
                val chosen = candidates[bestIdx]
                if (chosen != original) {
                    seg.text = chosen
                    fixes++
                }
            }
        }
        return fixes
    }

    private fun buildContextWindow(segments: List<Segment>, index: Int, before: Boolean): String {
        val sb = StringBuilder()
        var wordCount = 0
        if (before) {
            val collected = ArrayList<String>(CONTEXT_WORDS_EACH_SIDE * 2)
            var j = index - 1
            while (j >= 0 && wordCount < CONTEXT_WORDS_EACH_SIDE) {
                val s = segments[j]
                collected.add(s.text)
                if (s.isWord) {
                    wordCount++
                } else if (s.text.any { it == '.' || it == '!' || it == '?' || it == '\n' }) {
                    break
                }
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
        // Preserve deliberate mixed/brand casing like "iPhone", "OpenDictate", "macOS".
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
            sentenceStart || (original.isNotEmpty() && original[0].isUpperCase() && !alt.word[0].isUpperCase() && sentenceStart) ->
                alt.word.replaceFirstChar { it.titlecase() }
            else -> alt.word
        }
    }

    private fun isCommonGermanWord(word: String): Boolean {
        if (frequency.isEmpty) return false
        return frequency.count(word) >= COMMON_WORD_MIN_FREQ
    }

    companion object {
        const val DEFAULT_MIN_LM_GAIN_NATS = 2.0
        private const val MAX_HOMOPHONES_PER_DICTATION = 6
        private const val CONTEXT_WORDS_EACH_SIDE = 6
        private const val COMMON_WORD_MIN_FREQ = 500

        /**
         * Whitelisted same-sounding German homophone pairs where Parakeet can pick the wrong spelling
         * without sentence-level context. Every swap preserves spoken acoustics identically.
         */
        internal val HOMOPHONE_MAP: Map<String, List<HomophoneAlt>> = mapOf(
            "das" to listOf(HomophoneAlt("dass")),
            "dass" to listOf(HomophoneAlt("das")),
            "seid" to listOf(HomophoneAlt("seit")),
            "seit" to listOf(HomophoneAlt("seid")),
            "wieder" to listOf(HomophoneAlt("wider")),
            "wider" to listOf(HomophoneAlt("wieder")),
            "isst" to listOf(HomophoneAlt("ist")),
            "ist" to listOf(HomophoneAlt("isst")),
            "viel" to listOf(HomophoneAlt("fiel")),
            "fiel" to listOf(HomophoneAlt("viel")),
            "wahr" to listOf(HomophoneAlt("war")),
            "war" to listOf(HomophoneAlt("wahr")),
            "den" to listOf(HomophoneAlt("denn")),
            "denn" to listOf(HomophoneAlt("den")),
            "wen" to listOf(HomophoneAlt("wenn")),
            "wenn" to listOf(HomophoneAlt("wen")),
            "im" to listOf(HomophoneAlt("ihm")),
            "ihm" to listOf(HomophoneAlt("im")),
            "in" to listOf(HomophoneAlt("ihn")),
            "ihn" to listOf(HomophoneAlt("in")),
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

        private fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'

        private fun normalizeCompact(text: String): String =
            text.lowercase().filter { it.isLetterOrDigit() }

        /**
         * Simple German phonetic folding for proper-noun / domain-term matching:
         * folds c/k/ck, ph/f/v, dt/t, ie/i, ae/ä, oe/ö, ue/ü, ss/ß and collapses double letters.
         */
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
