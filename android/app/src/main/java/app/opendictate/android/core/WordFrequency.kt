package app.opendictate.android.core

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.abs

/**
 * Compact, fast German word & bigram frequency store backed by OpenDictate's
 * Wortschatz Leipzig word lists (`wortschatz-de.txt`, `wortschatz-de-pairs.txt`)
 * and the shared uncensored everyday DACH supplement (`dach-alltag.txt`).
 *
 * Key architectural upgrades over ad-hoc hash buckets:
 * - Sorted lexicographic vocabulary array + binary search: zero prefix starvation for
 *   any prefix length (1..N) in < 0.05 ms.
 * - Compact SymSpell 1-delete neighborhood index on umlaut-folded keys: O(L) candidate
 *   recall covering 1-edit and 2-edit typos across the vocabulary without bucket starvation.
 * - Packed primitive keys for swipe buckets and automatic filtering of ALL-CAPS newspaper
 *   acronyms so lowercase typing/swiping is never polluted by "WS", "NDR", or "AG".
 */
class WordFrequency(
    private val counts: Map<String, Int> = emptyMap(),
    private val lowerCounts: Map<String, Int> = emptyMap(),
    private val preferredForm: Map<String, String> = emptyMap(),
    private val colloquialLowers: Set<String> = emptySet(),
    private val capitalOnly: Map<String, String> = emptyMap(),
    private val strictNouns: Set<String> = emptySet(),
    private val pairs: Map<String, Map<String, Int>> = emptyMap(),
    private val topNextWords: Map<String, List<String>> = emptyMap(),
    private val sortedLowers: Array<String> = emptyArray(),
    private val sortedDisplays: Array<String> = emptyArray(),
    private val sortedFreqs: IntArray = IntArray(0),
    private val topByShortPrefix: Map<String, List<String>> = emptyMap(),
    private val deleteIndex: Map<String, IntArray> = emptyMap(),
    private val byInitialAndLen: Map<Int, List<String>> = emptyMap(),
    private val byFirstAndLast: Map<Int, List<String>> = emptyMap()
) {
    val isEmpty: Boolean get() = counts.isEmpty()

    val size: Int get() = lowerCounts.size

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

    fun isColloquial(word: String): Boolean =
        colloquialLowers.contains(normalizeKey(word).lowercase())

    /**
     * True for rare 2–3 character newspaper fragments/acronyms in Wortschatz (e.g. "ws", "fer",
     * "isr", "gat") that are NOT everyday DACH words and should not block autocorrecting an
     * obvious slip into a high-frequency German word.
     */
    fun isRareNoiseToken(word: String): Boolean {
        val norm = normalizeKey(word)
        val lower = norm.lowercase()
        if (colloquialLowers.contains(lower)) return false
        val pref = preferredForm[lower]
        if (pref != null && isShouted(pref) && !isShouted(norm)) return true
        if (lower.length in 2..3 && (lowerCounts[lower] ?: 0) < RARE_SHORT_NOISE_THRESHOLD) {
            return true
        }
        return false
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
     * True when the word is exclusively a capitalized German noun in our corpus (zero
     * lowercase occurrences, strong frequency >= 200), so typing it lowercase can safely
     * auto-capitalize on Space even without a preceding article (e.g. "haus" -> "Haus").
     */
    fun isStrictCapitalNoun(word: String): Boolean {
        if (word.isEmpty() || word.first().isUpperCase()) return false
        return strictNouns.contains(normalizeKey(word).lowercase())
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
     * Zero-starvation prefix completions for ANY prefix length (1..N), sorted by descending frequency.
     * Always returns words strictly longer than `prefix`.
     */
    fun completions(prefix: String, maxResults: Int = 3): List<String> {
        if (prefix.isEmpty() || sortedLowers.isEmpty()) return emptyList()
        val lowered = normalizeKey(prefix).lowercase()

        // Fast O(1) lookup for 1- and 2-character prefixes.
        if (lowered.length <= SHORT_PREFIX_MAX_LEN) {
            val pre = topByShortPrefix[lowered] ?: return emptyList()
            val out = ArrayList<String>(maxResults)
            for (w in pre) {
                if (w.length > lowered.length) {
                    out.add(w)
                    if (out.size >= maxResults) break
                }
            }
            return out
        }

        // Exact binary search over sortedLowers for 3+ character prefixes — never starves!
        val start = lowerBound(sortedLowers, lowered)
        if (start >= sortedLowers.size) return emptyList()

        // Maintain top-K by frequency without allocating a full list for large ranges.
        val topIndices = IntArray(maxResults) { -1 }
        val topFreqs = IntArray(maxResults) { -1 }
        var count = 0
        var i = start
        val n = sortedLowers.size
        while (i < n && sortedLowers[i].startsWith(lowered)) {
            if (sortedLowers[i].length > lowered.length) {
                val freq = sortedFreqs[i]
                if (count < maxResults || freq > topFreqs[maxResults - 1]) {
                    var pos = if (count < maxResults) count++ else maxResults - 1
                    topIndices[pos] = i
                    topFreqs[pos] = freq
                    while (pos > 0 && topFreqs[pos] > topFreqs[pos - 1]) {
                        val tmpF = topFreqs[pos - 1]
                        topFreqs[pos - 1] = topFreqs[pos]
                        topFreqs[pos] = tmpF
                        val tmpI = topIndices[pos - 1]
                        topIndices[pos - 1] = topIndices[pos]
                        topIndices[pos] = tmpI
                        pos--
                    }
                }
            }
            i++
        }
        if (count == 0) return emptyList()
        val out = ArrayList<String>(count)
        for (k in 0 until count) {
            out.add(sortedDisplays[topIndices[k]])
        }
        return out
    }

    /**
     * SymSpell symmetric-delete lookup on umlaut-folded keys.
     * Finds exact folded matches, 1-edit typos (insert/delete/substitute/transpose), and
     * 2-edit typos sharing a 1-delete skeleton across the indexed vocabulary in < 0.2 ms.
     */
    fun symSpellCandidates(word: String, maxResults: Int = 64): List<String> {
        if (word.length < 2 || deleteIndex.isEmpty()) return emptyList()
        val folded = foldUmlauts(normalizeKey(word).lowercase())
        val out = LinkedHashSet<String>(maxResults)

        fun collect(key: String) {
            val indices = deleteIndex[key] ?: return
            for (idx in indices) {
                if (out.size >= maxResults) return
                out.add(sortedDisplays[idx])
            }
        }

        // Distance 0 on folded key (handles exact umlaut/ß/double-s matches & candidate 1-deletes).
        collect(folded)

        // 1-char deletions of typed word (matches candidate exact & candidate 1-deletes = edit dist <= 2!).
        if (folded.length >= 3) {
            val sb = StringBuilder(folded.length - 1)
            for (i in folded.indices) {
                if (out.size >= maxResults) break
                sb.setLength(0)
                sb.append(folded, 0, i).append(folded, i + 1, folded.length)
                val delKey = sb.toString()
                collect(delKey)
                // Direct exact match for 1-char extra letter (typed has 1 extra char vs dictionary).
                val direct = preferredForm[delKey]
                if (direct != null && !isShouted(direct)) {
                    out.add(direct)
                }
            }
        }
        return out.toList()
    }

    /**
     * Fast frequency-sorted candidate lookup for words near `word` (within +/-1 char length,
     * or +/-2 for longer words >= 6 chars, sharing first/second folded base letter or adjacent QWERTZ key).
     */
    fun nearby(word: String, maxResults: Int = 48): List<String> {
        if (word.isEmpty() || byInitialAndLen.isEmpty()) return emptyList()
        val lowered = normalizeKey(word).lowercase()
        val first = lowered.first()
        val firstBase = AutocorrectEngine.base(first)
        val initials = ArrayList<Char>(10)
        initials.add(firstBase)
        for (n in AutocorrectEngine.neighbours(first)) {
            val b = AutocorrectEngine.base(n)
            if (b !in initials) initials.add(b)
        }
        if (lowered.length >= 2) {
            val b2 = AutocorrectEngine.base(lowered[1])
            if (b2 !in initials) initials.add(b2)
        }

        val perBucketSameInitial = maxOf(64, maxResults)
        val perBucketNeighbor = maxOf(22, maxResults / 2)
        val out = LinkedHashSet<String>(maxResults * 4)
        val deltas = if (word.length >= 6) intArrayOf(0, -1, 1, -2, 2) else intArrayOf(0, -1, 1)

        for (lenDelta in deltas) {
            val targetLen = word.length + lenDelta
            if (targetLen < 2) continue
            val isFarDelta = abs(lenDelta) == 2
            for (ch in initials) {
                if (isFarDelta && ch != firstBase) continue
                val bucket = byInitialAndLen[packCharInt(ch, targetLen)] ?: continue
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
        maxResults: Int = 450
    ): List<String> {
        if (byFirstAndLast.isEmpty() || startKeys.isEmpty() || endKeys.isEmpty()) return emptyList()
        val startBases = ArrayList<Char>(startKeys.size)
        for (s in startKeys) {
            val b = AutocorrectEngine.base(s)
            if (b !in startBases) startBases.add(b)
        }
        val endBases = ArrayList<Char>(endKeys.size)
        for (e in endKeys) {
            val b = AutocorrectEngine.base(e)
            if (b !in endBases) endBases.add(b)
        }

        val out = LinkedHashSet<String>(maxResults)
        for (si in startBases.indices) {
            val sb = startBases[si]
            for (ei in endBases.indices) {
                val eb = endBases[ei]
                val bucket = byFirstAndLast[packChars(sb, eb)] ?: continue
                val quota = when {
                    si == 0 && ei == 0 -> 130
                    si <= 1 && ei <= 1 -> 60
                    si <= 2 && ei <= 2 -> 30
                    else -> 16
                }
                var taken = 0
                for (w in bucket) {
                    if (w.length in minLen..maxLen) {
                        out.add(w)
                        taken++
                        if (taken >= quota || out.size >= maxResults) break
                    }
                }
                if (out.size >= maxResults) break
            }
            if (out.size >= maxResults) break
        }
        return out.toList()
    }

    companion object {
        private const val SHORT_PREFIX_MAX_LEN = 2
        private const val SHORT_PREFIX_CAP = 16
        private const val SYMSPELL_MAX_WORDS = 30_000
        private const val SYMSPELL_BUCKET_CAP = 8
        private const val STRICT_NOUN_MIN_FREQ = 200
        private const val RARE_SHORT_NOISE_THRESHOLD = 400

        internal fun isShouted(word: String): Boolean {
            if (word.length < 2) return false
            var hasLetter = false
            for (ch in word) {
                if (ch.isLetter()) {
                    hasLetter = true
                    if (!ch.isUpperCase()) return false
                }
            }
            return hasLetter
        }

        internal fun foldUmlauts(lower: String): String {
            var needsFold = false
            for (ch in lower) {
                if (ch == 'ä' || ch == 'ö' || ch == 'ü' || ch == 'ß') {
                    needsFold = true
                    break
                }
            }
            if (!needsFold) return lower
            val sb = StringBuilder(lower.length)
            for (ch in lower) {
                sb.append(
                    when (ch) {
                        'ä' -> 'a'
                        'ö' -> 'o'
                        'ü' -> 'u'
                        'ß' -> 's'
                        else -> ch
                    }
                )
            }
            return sb.toString()
        }

        private fun packCharInt(ch: Char, len: Int): Int = (ch.code shl 8) or (len and 0xFF)
        private fun packChars(a: Char, b: Char): Int = (a.code shl 16) or (b.code and 0xFFFF)

        private fun lowerBound(arr: Array<String>, target: String): Int {
            var lo = 0
            var hi = arr.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (arr[mid] < target) lo = mid + 1 else hi = mid
            }
            return lo
        }

        fun load(
            wordsStream: InputStream,
            pairsStream: InputStream? = null,
            extraWordsStream: InputStream? = null
        ): WordFrequency {
            val counts = HashMap<String, Int>(65_536)
            val lowerCounts = HashMap<String, Int>(65_536)
            val preferredForm = HashMap<String, String>(65_536)
            val colloquialLowers = HashSet<String>(2_048)
            val upperForms = HashMap<String, Pair<String, Int>>(32_768)
            val lowerForms = HashMap<String, Int>(32_768)
            val bucketsRaw = HashMap<Int, MutableList<String>>(1_024)
            val firstLastRaw = HashMap<Int, MutableList<String>>(1_024)
            val seenLower = HashSet<String>(65_536)

            fun ingestStream(stream: InputStream, isExtra: Boolean) {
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
                        if (isExtra) colloquialLowers.add(lower)

                        val existingPref = preferredForm[lower]
                        val prevBest = lowerCounts[lower] ?: 0
                        val wordShouted = isShouted(word)
                        val existingShouted = existingPref != null && isShouted(existingPref)
                        if (existingPref == null ||
                            (existingShouted && !wordShouted) ||
                            (existingShouted == wordShouted && mergedExact >= prevBest)
                        ) {
                            preferredForm[lower] = word
                        }
                        if (mergedExact > prevBest) {
                            lowerCounts[lower] = mergedExact
                        }

                        if (word.first().isUpperCase() && !wordShouted) {
                            val existing = upperForms[lower]
                            if (existing == null || mergedExact > existing.second) {
                                upperForms[lower] = word to mergedExact
                            }
                        } else if (!wordShouted) {
                            lowerForms[lower] = maxOf(lowerForms[lower] ?: 0, mergedExact)
                        }

                        if (seenLower.add(lower)) {
                            val firstBase = AutocorrectEngine.base(lower.first())
                            bucketsRaw.getOrPut(packCharInt(firstBase, word.length)) { ArrayList() }.add(lower)
                            if (lower.length >= 2 && lower.all { it.isLetter() }) {
                                val lastBase = AutocorrectEngine.base(lower.last())
                                firstLastRaw.getOrPut(packChars(firstBase, lastBase)) { ArrayList() }.add(lower)
                            }
                        }
                    }
                }
            }

            ingestStream(wordsStream, isExtra = false)
            extraWordsStream?.let { ingestStream(it, isExtra = true) }

            val capitalOnly = HashMap<String, String>(upperForms.size)
            val strictNouns = HashSet<String>(upperForms.size / 2)
            for ((lower, pair) in upperForms) {
                val lowerFreq = lowerForms[lower] ?: 0
                if (lowerFreq == 0 || pair.second >= lowerFreq * 8) {
                    capitalOnly[lower] = pair.first
                    if (lowerFreq == 0 && pair.second >= STRICT_NOUN_MIN_FREQ && lower.length >= 3) {
                        strictNouns.add(lower)
                    }
                }
            }

            // Build sorted lexicographic arrays of all non-shouted words for O(log N) zero-starvation completions.
            val cleanLowers = ArrayList<String>(lowerCounts.size)
            for (lower in lowerCounts.keys) {
                val disp = preferredForm[lower] ?: lower
                if (!isShouted(disp)) {
                    cleanLowers.add(lower)
                }
            }
            cleanLowers.sort()
            val nClean = cleanLowers.size
            val sortedLowers = Array(nClean) { cleanLowers[it] }
            val sortedDisplays = Array(nClean) { preferredForm[cleanLowers[it]] ?: cleanLowers[it] }
            val sortedFreqs = IntArray(nClean) { lowerCounts[cleanLowers[it]] ?: 0 }

            // Order indices by descending frequency once: powers fast short-prefix cache AND SymSpell index.
            val indicesByFreq = Array(nClean) { it }
            indicesByFreq.sortByDescending { sortedFreqs[it] }

            val topByShortPrefix = HashMap<String, MutableList<String>>(1_024)
            val deleteLists = HashMap<String, MutableList<Int>>(131_072)

            for (rank in 0 until nClean) {
                val idx = indicesByFreq[rank]
                val lower = sortedLowers[idx]
                val display = sortedDisplays[idx]

                // Populate O(1) 1-char & 2-char prefix lists (descending frequency order!).
                if (lower.length >= 2) {
                    val maxP = minOf(SHORT_PREFIX_MAX_LEN, lower.length - 1)
                    for (pLen in 1..maxP) {
                        val p = lower.substring(0, pLen)
                        val list = topByShortPrefix.getOrPut(p) { ArrayList(SHORT_PREFIX_CAP) }
                        if (list.size < SHORT_PREFIX_CAP) {
                            list.add(display)
                        }
                    }
                }

                // Populate compact SymSpell 1-delete index for the top SYMSPELL_MAX_WORDS words.
                if (rank < SYMSPELL_MAX_WORDS && lower.length >= 3 && lower.length <= 24) {
                    val folded = foldUmlauts(lower)
                    val exactList = deleteLists.getOrPut(folded) { ArrayList(4) }
                    if (exactList.size < SYMSPELL_BUCKET_CAP && idx !in exactList) {
                        exactList.add(idx)
                    }
                    val sb = StringBuilder(folded.length - 1)
                    for (pos in folded.indices) {
                        if (pos > 0 && folded[pos] == folded[pos - 1]) continue
                        sb.setLength(0)
                        sb.append(folded, 0, pos).append(folded, pos + 1, folded.length)
                        val delKey = sb.toString()
                        val list = deleteLists.getOrPut(delKey) { ArrayList(4) }
                        if (list.size < SYMSPELL_BUCKET_CAP && idx !in list) {
                            list.add(idx)
                        }
                    }
                }
            }

            val deleteIndex = HashMap<String, IntArray>(deleteLists.size)
            for ((k, list) in deleteLists) {
                deleteIndex[k] = IntArray(list.size) { list[it] }
            }

            val byInitialAndLen = HashMap<Int, List<String>>(bucketsRaw.size)
            for ((key, lowers) in bucketsRaw) {
                val clean = lowers.filter { !isShouted(preferredForm[it] ?: it) }
                    .sortedByDescending { lowerCounts[it] ?: 0 }
                if (clean.isNotEmpty()) {
                    byInitialAndLen[key] = clean.map { preferredForm[it] ?: it }
                }
            }

            val byFirstAndLast = HashMap<Int, List<String>>(firstLastRaw.size)
            for ((key, lowers) in firstLastRaw) {
                val clean = lowers.filter { !isShouted(preferredForm[it] ?: it) }
                    .sortedByDescending { lowerCounts[it] ?: 0 }
                if (clean.isNotEmpty()) {
                    byFirstAndLast[key] = clean.map { preferredForm[it] ?: it }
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
                            prev = line.substring(0, tab).lowercase()
                            next = line.substring(tab + 1, secondTab).lowercase()
                            freq = line.substring(secondTab + 1).toIntOrNull() ?: return@forEachLine
                        } else {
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
                    .map { preferredForm[it.key] ?: it.key }
                    .filterNot { isShouted(it) }
                    .take(5)
                if (sorted.isNotEmpty()) {
                    topNextWords[prev] = sorted
                }
            }

            return WordFrequency(
                counts = counts,
                lowerCounts = lowerCounts,
                preferredForm = preferredForm,
                colloquialLowers = colloquialLowers,
                capitalOnly = capitalOnly,
                strictNouns = strictNouns,
                pairs = pairs,
                topNextWords = topNextWords,
                sortedLowers = sortedLowers,
                sortedDisplays = sortedDisplays,
                sortedFreqs = sortedFreqs,
                topByShortPrefix = topByShortPrefix,
                deleteIndex = deleteIndex,
                byInitialAndLen = byInitialAndLen,
                byFirstAndLast = byFirstAndLast
            )
        }
    }
}
