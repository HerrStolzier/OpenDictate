package app.opendictate.android.core

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.abs

/**
 * Compact German word and bigram frequency store backed by OpenDictate's
 * Wortschatz Leipzig word lists (`wortschatz-de.txt` and `wortschatz-de-pairs.txt`).
 *
 * All candidate buckets are sorted by descending frequency at load time so
 * neighbor-key lookups, prefix completions, next-word predictions, and swipe
 * decoding run in sub-millisecond time without starving neighbor initials.
 */
class WordFrequency(
    private val counts: Map<String, Int> = emptyMap(),
    private val lowerCounts: Map<String, Int> = emptyMap(),
    private val preferredForm: Map<String, String> = emptyMap(),
    private val capitalOnly: Map<String, String> = emptyMap(),
    private val pairs: Map<String, Map<String, Int>> = emptyMap(),
    private val topNextWords: Map<String, List<String>> = emptyMap(),
    private val byInitialAndLen: Map<Pair<Char, Int>, List<String>> = emptyMap(),
    private val byPrefix: Map<String, List<String>> = emptyMap(),
    private val byFirstAndLast: Map<Pair<Char, Char>, List<String>> = emptyMap()
) {
    val isEmpty: Boolean get() = counts.isEmpty()

    private fun normalizeKey(word: String): String =
        if ('\u2019' in word) word.replace('\u2019', '\'') else word

    fun count(word: String): Int {
        val norm = normalizeKey(word)
        return counts[norm] ?: lowerCounts[norm.lowercase()] ?: 0
    }

    fun exactCount(word: String): Int = counts[normalizeKey(word)] ?: 0

    fun isKnown(word: String): Boolean {
        val norm = normalizeKey(word)
        return counts.containsKey(norm) || lowerCounts.containsKey(norm.lowercase())
    }

    fun pairCount(candidate: String, after: String): Int =
        pairs[normalizeKey(after).lowercase()]?.get(normalizeKey(candidate).lowercase()) ?: 0

    /** Preferred display capitalization (e.g. "verantwortung" -> "Verantwortung"). */
    fun preferredCase(word: String): String = preferredForm[normalizeKey(word).lowercase()] ?: word

    /**
     * Returns the capitalized noun form if the frequency table knows the word
     * predominantly capitalized (e.g. "stunde" -> "Stunde").
     */
    fun capitalisedNoun(word: String): String? {
        if (word.isEmpty() || word.first().isUpperCase()) return null
        return capitalOnly[normalizeKey(word).lowercase()]
    }

    /**
     * Top next-word predictions after `previousWord`, ordered by bigram frequency.
     */
    fun nextWords(previousWord: String, maxResults: Int = 3): List<String> {
        if (previousWord.isBlank() || topNextWords.isEmpty()) return emptyList()
        val list = topNextWords[normalizeKey(previousWord).lowercase()] ?: return emptyList()
        return list.take(maxResults)
    }

    /**
     * Fast frequency-sorted prefix completions (e.g. "Verant" -> ["Verantwortung", ...]).
     * Always returns words strictly longer than `prefix`.
     */
    fun completions(prefix: String, maxResults: Int = 3): List<String> {
        if (prefix.length < 2 || byPrefix.isEmpty()) return emptyList()
        val lowered = normalizeKey(prefix).lowercase()
        val keyLen = minOf(PREFIX_INDEX_MAX_LEN, lowered.length)
        val bucket = byPrefix[lowered.substring(0, keyLen)] ?: return emptyList()
        val out = ArrayList<String>(maxResults)
        for (word in bucket) {
            if (word.length > prefix.length && word.lowercase().startsWith(lowered)) {
                out.add(word)
                if (out.size >= maxResults) break
            }
        }
        return out
    }

    /**
     * Fast frequency-sorted candidate lookup for words near `word` (within +/-1 char length,
     * or +/-2 for longer words >= 6 chars, sharing first/second folded base letter or adjacent QWERTZ key).
     *
     * Each `(initial, length)` bucket gets its own per-bucket quota so high-density initials
     * (like `'b'`) can never starve neighbor initials (like `'v'` for `beranrwortung -> Verantwortung`).
     */
    fun nearby(word: String, maxResults: Int = 48): List<String> {
        if (word.isEmpty() || byInitialAndLen.isEmpty()) return emptyList()
        val lowered = normalizeKey(word).lowercase()
        val first = lowered.first()
        val firstBase = AutocorrectEngine.base(first)
        val initials = buildList {
            add(firstBase)
            for (n in AutocorrectEngine.neighbours(first)) {
                val b = AutocorrectEngine.base(n)
                if (b !in this) add(b)
            }
            if (lowered.length >= 2) {
                val b2 = AutocorrectEngine.base(lowered[1])
                if (b2 !in this) add(b2)
            }
        }

        val perBucketSameInitial = maxOf(64, maxResults)
        val perBucketNeighbor = maxOf(22, maxResults / 2)
        val out = LinkedHashSet<String>(maxResults * 5)
        val deltas = if (word.length >= 6) intArrayOf(0, -1, 1, -2, 2) else intArrayOf(0, -1, 1)

        for (lenDelta in deltas) {
            val targetLen = word.length + lenDelta
            if (targetLen < 2) continue
            val isFarDelta = abs(lenDelta) == 2
            for (ch in initials) {
                if (isFarDelta && ch != firstBase) continue
                val bucket = byInitialAndLen[ch to targetLen] ?: continue
                val quota = when {
                    isFarDelta -> 24
                    ch == firstBase -> perBucketSameInitial
                    else -> perBucketNeighbor
                }
                var taken = 0
                for (w in bucket) {
                    out.add(w)
                    taken++
                    if (taken >= quota) break
                }
            }
        }
        return out.toList()
    }

    /**
     * Fast candidate pool for swipe/glide typing keyed by start/end base letters (plus QWERTZ neighbors).
     */
    fun swipeCandidates(
        startKeys: List<Char>,
        endKeys: List<Char>,
        minLen: Int,
        maxLen: Int,
        maxResults: Int = 180
    ): List<String> {
        if (byFirstAndLast.isEmpty() || startKeys.isEmpty() || endKeys.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>(maxResults)
        val primaryStart = AutocorrectEngine.base(startKeys[0])
        val primaryEnd = AutocorrectEngine.base(endKeys[0])
        for (s in startKeys) {
            val sb = AutocorrectEngine.base(s)
            for (e in endKeys) {
                val eb = AutocorrectEngine.base(e)
                val bucket = byFirstAndLast[sb to eb] ?: continue
                val quota = if (sb == primaryStart && eb == primaryEnd) 96 else 24
                var taken = 0
                for (w in bucket) {
                    if (w.length in minLen..maxLen) {
                        out.add(w)
                        taken++
                        if (taken >= quota || out.size >= maxResults * 2) break
                    }
                }
            }
        }
        return out.toList()
    }

    companion object {
        private const val PREFIX_INDEX_MAX_LEN = 3
        private const val PREFIX_BUCKET_CAP = 64

        fun load(
            wordsStream: InputStream,
            pairsStream: InputStream? = null,
            extraWordsStream: InputStream? = null
        ): WordFrequency {
            val counts = HashMap<String, Int>(65_536)
            val lowerCounts = HashMap<String, Int>(65_536)
            val preferredForm = HashMap<String, String>(65_536)
            val upperForms = HashMap<String, Pair<String, Int>>(32_768)
            val lowerForms = HashMap<String, Int>(32_768)
            val bucketsRaw = HashMap<Pair<Char, Int>, MutableList<String>>(2_048)
            val firstLastRaw = HashMap<Pair<Char, Char>, MutableList<String>>(1_024)
            val seenLower = HashSet<String>(65_536)

            fun ingestStream(stream: InputStream) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { rawLine ->
                        if (rawLine.isEmpty() || rawLine.startsWith("#")) return@forEachLine
                        val tab = rawLine.indexOf('\t')
                        if (tab <= 0) return@forEachLine
                        val word = rawLine.substring(0, tab).replace('\u2019', '\'')
                        val freq = rawLine.substring(tab + 1).trim().toIntOrNull() ?: return@forEachLine
                        if (word.isEmpty() || freq <= 0) return@forEachLine
                        val mergedExact = maxOf(counts[word] ?: 0, freq)
                        counts[word] = mergedExact
                        val lower = word.lowercase()
                        val prevBest = lowerCounts[lower] ?: 0
                        if (mergedExact >= prevBest) {
                            lowerCounts[lower] = mergedExact
                            preferredForm[lower] = word
                        }
                        if (word.first().isUpperCase()) {
                            val existing = upperForms[lower]
                            if (existing == null || mergedExact > existing.second) {
                                upperForms[lower] = word to mergedExact
                            }
                        } else {
                            lowerForms[lower] = maxOf(lowerForms[lower] ?: 0, mergedExact)
                        }
                        if (seenLower.add(lower)) {
                            val firstBase = AutocorrectEngine.base(lower.first())
                            bucketsRaw.getOrPut(firstBase to word.length) { ArrayList() }.add(lower)
                            if (lower.length >= 2) {
                                val lastBase = AutocorrectEngine.base(lower.last())
                                firstLastRaw.getOrPut(firstBase to lastBase) { ArrayList() }.add(lower)
                            }
                        }
                    }
                }
            }

            ingestStream(wordsStream)
            extraWordsStream?.let { ingestStream(it) }

            val capitalOnly = HashMap<String, String>()
            for ((lower, pair) in upperForms) {
                val lowerFreq = lowerForms[lower] ?: 0
                if (lowerFreq == 0 || pair.second >= lowerFreq * 8) {
                    capitalOnly[lower] = pair.first
                }
            }

            // Sort all length buckets by descending frequency and store the preferred display casing.
            val byInitialAndLen = HashMap<Pair<Char, Int>, List<String>>(bucketsRaw.size)
            for ((key, lowers) in bucketsRaw) {
                lowers.sortByDescending { lowerCounts[it] ?: 0 }
                byInitialAndLen[key] = lowers.map { preferredForm[it] ?: it }
            }

            val byFirstAndLast = HashMap<Pair<Char, Char>, List<String>>(firstLastRaw.size)
            for ((key, lowers) in firstLastRaw) {
                lowers.sortByDescending { lowerCounts[it] ?: 0 }
                byFirstAndLast[key] = lowers.map { preferredForm[it] ?: it }
            }

            // Build compact frequency-sorted prefix index (lengths 2..3) for instant completions.
            val allSortedLowers = lowerCounts.entries
                .sortedByDescending { it.value }
                .map { it.key }
            val byPrefixMutable = HashMap<String, MutableList<String>>(16_384)
            for (lower in allSortedLowers) {
                if (lower.length < 3) continue
                val display = preferredForm[lower] ?: lower
                val maxPrefix = minOf(PREFIX_INDEX_MAX_LEN, lower.length - 1)
                for (len in 2..maxPrefix) {
                    val prefix = lower.substring(0, len)
                    val list = byPrefixMutable.getOrPut(prefix) { ArrayList(16) }
                    if (list.size < PREFIX_BUCKET_CAP) {
                        list.add(display)
                    }
                }
            }

            val pairs = HashMap<String, HashMap<String, Int>>(16_384)
            if (pairsStream != null) {
                BufferedReader(InputStreamReader(pairsStream, Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { line ->
                        val tab = line.indexOf('\t')
                        if (tab <= 0) return@forEachLine
                        val secondTab = line.indexOf('\t', tab + 1)
                        val prev: String
                        val next: String
                        val freq: Int
                        if (secondTab > tab) {
                            // 3-column fixture format: prev\tnext\tfreq
                            prev = line.substring(0, tab).lowercase()
                            next = line.substring(tab + 1, secondTab).lowercase()
                            freq = line.substring(secondTab + 1).toIntOrNull() ?: return@forEachLine
                        } else {
                            // Standard Wortschatz format: "prev next\tfreq"
                            val space = line.indexOf(' ')
                            if (space <= 0 || space >= tab - 1) return@forEachLine
                            prev = line.substring(0, space).lowercase()
                            next = line.substring(space + 1, tab).lowercase()
                            freq = line.substring(tab + 1).toIntOrNull() ?: return@forEachLine
                        }
                        if (prev.isEmpty() || next.isEmpty() || freq <= 0) return@forEachLine
                        val inner = pairs.getOrPut(prev) { HashMap() }
                        inner[next] = (inner[next] ?: 0) + freq
                    }
                }
            }

            val topNextWords = HashMap<String, List<String>>(pairs.size)
            for ((prev, nextMap) in pairs) {
                val sorted = nextMap.entries
                    .sortedByDescending { it.value }
                    .take(5)
                    .map { preferredForm[it.key] ?: it.key }
                if (sorted.isNotEmpty()) {
                    topNextWords[prev] = sorted
                }
            }

            return WordFrequency(
                counts = counts,
                lowerCounts = lowerCounts,
                preferredForm = preferredForm,
                capitalOnly = capitalOnly,
                pairs = pairs,
                topNextWords = topNextWords,
                byInitialAndLen = byInitialAndLen,
                byPrefix = byPrefixMutable,
                byFirstAndLast = byFirstAndLast
            )
        }
    }
}
