package app.opendictate.android.core

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.abs

/**
 * Compact German word and bigram frequency store backed by OpenDictate's
 * Wortschatz Leipzig word lists (`wortschatz-de.txt` and `wortschatz-de-pairs.txt`).
 */
class WordFrequency(
    private val counts: Map<String, Int> = emptyMap(),
    private val lowerCounts: Map<String, Int> = emptyMap(),
    private val capitalOnly: Map<String, String> = emptyMap(),
    private val pairs: Map<String, Map<String, Int>> = emptyMap(),
    private val byInitialAndLen: Map<Pair<Char, Int>, List<String>> = emptyMap()
) {
    val isEmpty: Boolean get() = counts.isEmpty()

    fun count(word: String): Int = counts[word] ?: lowerCounts[word.lowercase()] ?: 0

    fun exactCount(word: String): Int = counts[word] ?: 0

    fun isKnown(word: String): Boolean =
        counts.containsKey(word) || lowerCounts.containsKey(word.lowercase())

    fun pairCount(candidate: String, after: String): Int =
        pairs[after.lowercase()]?.get(candidate.lowercase()) ?: 0

    /**
     * Returns the capitalized noun form if the frequency table knows the word
     * predominantly capitalized (e.g. "stunde" -> "Stunde").
     */
    fun capitalisedNoun(word: String): String? {
        if (word.isEmpty() || word.first().isUpperCase()) return null
        return capitalOnly[word.lowercase()]
    }

    /**
     * Fast prefix/length bucket lookup for words near `word` (within +/-1 char length,
     * sharing first or second folded base letter or adjacent QWERTZ key).
     */
    fun nearby(word: String, maxResults: Int = 48): List<String> {
        if (word.isEmpty() || byInitialAndLen.isEmpty()) return emptyList()
        val lowered = word.lowercase()
        val first = lowered.first()
        val initials = buildSet {
            add(AutocorrectEngine.base(first))
            for (n in AutocorrectEngine.neighbours(first)) add(AutocorrectEngine.base(n))
            if (lowered.length >= 2) add(AutocorrectEngine.base(lowered[1]))
        }
        val out = LinkedHashSet<String>()
        for (lenDelta in listOf(0, -1, 1)) {
            val targetLen = word.length + lenDelta
            if (targetLen < 2) continue
            for (ch in initials) {
                val bucket = byInitialAndLen[ch to targetLen] ?: continue
                for (w in bucket) {
                    if (abs(w.length - word.length) <= 1) {
                        out.add(w)
                        if (out.size >= maxResults * 4) break
                    }
                }
            }
        }
        return out.toList()
    }

    companion object {
        fun load(wordsStream: InputStream, pairsStream: InputStream? = null): WordFrequency {
            val counts = HashMap<String, Int>(65_536)
            val lowerCounts = HashMap<String, Int>(65_536)
            val upperForms = HashMap<String, Pair<String, Int>>(32_768)
            val lowerForms = HashMap<String, Int>(32_768)
            val buckets = HashMap<Pair<Char, Int>, MutableList<String>>(2_048)

            BufferedReader(InputStreamReader(wordsStream, Charsets.UTF_8)).use { reader ->
                reader.forEachLine { line ->
                    val tab = line.indexOf('\t')
                    if (tab <= 0) return@forEachLine
                    val word = line.substring(0, tab)
                    val freq = line.substring(tab + 1).toIntOrNull() ?: return@forEachLine
                    if (word.isEmpty() || freq <= 0) return@forEachLine
                    counts[word] = freq
                    val lower = word.lowercase()
                    lowerCounts[lower] = maxOf(lowerCounts[lower] ?: 0, freq)
                    if (word.first().isUpperCase()) {
                        val existing = upperForms[lower]
                        if (existing == null || freq > existing.second) {
                            upperForms[lower] = word to freq
                        }
                    } else {
                        lowerForms[lower] = maxOf(lowerForms[lower] ?: 0, freq)
                    }
                    val key = AutocorrectEngine.base(lower.first()) to word.length
                    buckets.getOrPut(key) { ArrayList() }.add(word)
                }
            }

            val capitalOnly = HashMap<String, String>()
            for ((lower, pair) in upperForms) {
                val lowerFreq = lowerForms[lower] ?: 0
                if (lowerFreq == 0 || pair.second >= lowerFreq * 8) {
                    capitalOnly[lower] = pair.first
                }
            }

            val pairs = HashMap<String, HashMap<String, Int>>(16_384)
            if (pairsStream != null) {
                BufferedReader(InputStreamReader(pairsStream, Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { line ->
                        val parts = line.split('\t')
                        if (parts.size < 3) return@forEachLine
                        val prev = parts[0].lowercase()
                        val next = parts[1].lowercase()
                        val freq = parts[2].toIntOrNull() ?: return@forEachLine
                        if (prev.isEmpty() || next.isEmpty() || freq <= 0) return@forEachLine
                        val inner = pairs.getOrPut(prev) { HashMap() }
                        inner[next] = maxOf(inner[next] ?: 0, freq)
                    }
                }
            }

            return WordFrequency(
                counts = counts,
                lowerCounts = lowerCounts,
                capitalOnly = capitalOnly,
                pairs = pairs,
                byInitialAndLen = buckets
            )
        }
    }
}
