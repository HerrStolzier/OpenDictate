package app.opendictate.android.core

import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs

/**
 * High-coverage, zero-copy-capable German word, bigram, and conversational trigram store.
 *
 * Supports two backends behind one unified API:
 * 1. **Production `ODDC` v1 memory-mapped binary (`dach-v3.oddict`)**: 200k+ chat-calibrated
 *    German full-form words, per-word balanced bigrams, conversational trigrams, and LatinIME-style
 *    word role flags (`STANDARD`, `COLLOQUIAL_ACCEPT`, `TYPO_SHORTCUT`, `STRICT_NOUN`,
 *    `COMPOUND_STEM`, `RARE_NOISE`) mapped directly via `mmap` (< 4 MB heap, ~30 ms cold index).
 * 2. **Stream loader (`load(wordsStream, pairsStream, extraWordsStream)`)**: Kept 100% compatible
 *    for JVM unit tests and fallback text assets, enforcing the exact same role flags & shortcuts.
 */
class WordFrequency private constructor(
    private val store: BackingStore
) {
    constructor() : this(EmptyBackingStore)

    val isEmpty: Boolean get() = store.wordCount == 0
    val size: Int get() = store.wordCount
    val isMemoryMappedOddict: Boolean get() = store is OddictBackingStore

    private fun normalizeKey(word: String): String =
        if ('\u2019' in word) word.replace('\u2019', '\'') else word

    fun count(word: String): Int {
        if (word.isEmpty() || isEmpty) return 0
        val norm = normalizeKey(word)
        val id = store.findId(norm.lowercase())
        return if (id >= 0) store.freqAt(id) else 0
    }

    fun isKnown(word: String): Boolean {
        if (word.isEmpty() || isEmpty) return false
        val id = store.findId(normalizeKey(word).lowercase())
        if (id < 0) return false
        // Typo shortcuts ("nich", "is", "ma", "gehts") are NOT valid standalone spellings:
        // they must expand on Space rather than pretending to be correctly spelled words!
        return (store.flagsAt(id) and FLAG_TYPO_SHORTCUT) == 0
    }

    /**
     * Returns the canonical shortcut target (e.g. `"nich" -> "nicht"`, `"is" -> "ist"`,
     * `"ma" -> "mal"`, `"gehts" -> "geht's"`) when [word] is flagged as `TYPO_SHORTCUT`.
     */
    fun shortcutTarget(word: String): String? {
        if (word.isEmpty() || isEmpty) return null
        val lower = normalizeKey(word).lowercase()
        val id = store.findId(lower)
        if (id >= 0 && (store.flagsAt(id) and FLAG_TYPO_SHORTCUT) != 0) {
            val targetId = store.shortcutTargetId(id)
            if (targetId >= 0) return store.displayAt(targetId)
        }
        return BUILTIN_SHORTCUTS[lower]
    }

    /**
     * True for uncensored colloquial, clipped apocope (`nehm`, `hab`, `mach`), regional slang,
     * and profanity terms that are accepted verbatim when typed by the user, but must NEVER
     * hijack or outrank a valid standard German word (`nehme` never suggests `nehm`).
     */
    fun isColloquial(word: String): Boolean {
        if (word.isEmpty() || isEmpty) return false
        val id = store.findId(normalizeKey(word).lowercase())
        return id >= 0 && (store.flagsAt(id) and FLAG_COLLOQUIAL_ACCEPT) != 0
    }

    fun isRareNoiseToken(word: String): Boolean {
        if (word.isEmpty() || isEmpty) return false
        val norm = normalizeKey(word)
        val lower = norm.lowercase()
        val id = store.findId(lower)
        if (id < 0) return false
        val fl = store.flagsAt(id)
        if ((fl and FLAG_COLLOQUIAL_ACCEPT) != 0) return false
        if ((fl and FLAG_RARE_NOISE) != 0) return true
        val disp = store.displayAt(id)
        if (isShouted(disp) && !isShouted(norm)) return true
        return false
    }

    /** True when [word] is a verified >= 4-char content stem safe for compound splitting. */
    fun isCompoundStem(word: String): Boolean {
        if (word.length < 4 || isEmpty) return false
        val id = store.findId(normalizeKey(word).lowercase())
        return id >= 0 && (store.flagsAt(id) and FLAG_COMPOUND_STEM) != 0
    }

    fun pairCount(candidate: String, after: String): Int {
        if (isEmpty || candidate.isEmpty() || after.isEmpty()) return 0
        val afterId = store.findId(normalizeKey(after).lowercase())
        if (afterId < 0) return 0
        val candId = store.findId(normalizeKey(candidate).lowercase())
        if (candId < 0) return 0
        return store.bigramCount(afterId, candId)
    }

    fun trigramCount(candidate: String, twoWordsBack: String, previousWord: String): Int {
        if (isEmpty || candidate.isEmpty() || twoWordsBack.isEmpty() || previousWord.isEmpty()) return 0
        val id1 = store.findId(normalizeKey(twoWordsBack).lowercase())
        if (id1 < 0) return 0
        val id2 = store.findId(normalizeKey(previousWord).lowercase())
        if (id2 < 0) return 0
        val id3 = store.findId(normalizeKey(candidate).lowercase())
        if (id3 < 0) return 0
        return store.trigramCount(id1, id2, id3)
    }

    fun preferredCase(word: String): String {
        if (word.isEmpty() || isEmpty) return word
        val id = store.findId(normalizeKey(word).lowercase())
        return if (id >= 0) store.displayAt(id) else word
    }

    fun capitalisedNoun(word: String): String? {
        if (word.isEmpty() || word.first().isUpperCase() || isEmpty) return null
        val id = store.findId(normalizeKey(word).lowercase())
        if (id < 0) return null
        return if ((store.flagsAt(id) and FLAG_CAPITAL_NOUN) != 0) store.displayAt(id) else null
    }

    fun isStrictCapitalNoun(word: String): Boolean {
        if (word.isEmpty() || word.first().isUpperCase() || isEmpty) return false
        val id = store.findId(normalizeKey(word).lowercase())
        return id >= 0 && (store.flagsAt(id) and FLAG_STRICT_NOUN) != 0
    }

    /**
     * Conversational next-word predictions combining 3-gram context `(twoWordsBack, previousWord)`
     * with balanced per-word bigrams `previousWord -> next`. Never suggests typo shortcuts or slang noise.
     */
    fun nextWords(
        previousWord: String,
        maxResults: Int = 3,
        twoWordsBack: String? = null
    ): List<String> {
        if (previousWord.isBlank() || isEmpty || maxResults <= 0) return emptyList()
        val prev1Id = store.findId(normalizeKey(previousWord).lowercase())
        if (prev1Id < 0) return emptyList()

        val out = LinkedHashSet<String>(maxResults * 2)
        if (!twoWordsBack.isNullOrBlank()) {
            val prev2Id = store.findId(normalizeKey(twoWordsBack).lowercase())
            if (prev2Id >= 0) {
                for (tid in store.topTrigramTargets(prev2Id, prev1Id, maxResults)) {
                    val fl = store.flagsAt(tid)
                    if ((fl and BAD_SUGGESTION_FLAGS) == 0) {
                        val disp = store.displayAt(tid)
                        if (!isShouted(disp)) out.add(disp)
                        if (out.size >= maxResults) return out.toList()
                    }
                }
            }
        }
        for (bid in store.topBigramTargets(prev1Id, maxResults * 2)) {
            val fl = store.flagsAt(bid)
            if ((fl and BAD_SUGGESTION_FLAGS) == 0) {
                val disp = store.displayAt(bid)
                if (!isShouted(disp)) out.add(disp)
                if (out.size >= maxResults) break
            }
        }
        return out.toList()
    }

    /**
     * Zero-starvation prefix completions for ANY prefix length (1..N), sorted by descending frequency.
     * Excludes typo shortcuts, rare noise, and colloquial-accept-only slang when standard words exist.
     */
    fun completions(prefix: String, maxResults: Int = 3): List<String> {
        if (prefix.isEmpty() || isEmpty || maxResults <= 0) return emptyList()
        val lowered = normalizeKey(prefix).lowercase()
        return store.completions(lowered, maxResults)
    }

    fun symSpellCandidates(word: String, maxResults: Int = 64): List<String> {
        if (word.length < 2 || isEmpty) return emptyList()
        val folded = foldUmlauts(normalizeKey(word).lowercase())
        return store.symSpellCandidates(folded, maxResults)
    }

    fun nearby(word: String, maxResults: Int = 48): List<String> {
        if (word.isEmpty() || isEmpty) return emptyList()
        return store.nearby(normalizeKey(word), maxResults)
    }

    fun swipeCandidates(
        startKeys: List<Char>,
        endKeys: List<Char>,
        minLen: Int,
        maxLen: Int,
        maxResults: Int = 450
    ): List<String> {
        if (isEmpty || startKeys.isEmpty() || endKeys.isEmpty()) return emptyList()
        return store.swipeCandidates(startKeys, endKeys, minLen, maxLen, maxResults)
    }

    // MARK: Backing store abstraction

    private interface BackingStore {
        val wordCount: Int
        fun findId(lower: String): Int
        fun lowerAt(id: Int): String
        fun displayAt(id: Int): String
        fun freqAt(id: Int): Int
        fun flagsAt(id: Int): Int
        fun shortcutTargetId(id: Int): Int
        fun bigramCount(srcId: Int, dstId: Int): Int
        fun topBigramTargets(srcId: Int, limit: Int): IntArray
        fun trigramCount(id1: Int, id2: Int, id3: Int): Int
        fun topTrigramTargets(id1: Int, id2: Int, limit: Int): IntArray
        fun completions(lowerPrefix: String, maxResults: Int): List<String>
        fun symSpellCandidates(foldedLower: String, maxResults: Int): List<String>
        fun nearby(normWord: String, maxResults: Int): List<String>
        fun swipeCandidates(startKeys: List<Char>, endKeys: List<Char>, minLen: Int, maxLen: Int, maxResults: Int): List<String>
    }

    private object EmptyBackingStore : BackingStore {
        override val wordCount: Int = 0
        override fun findId(lower: String): Int = -1
        override fun lowerAt(id: Int): String = ""
        override fun displayAt(id: Int): String = ""
        override fun freqAt(id: Int): Int = 0
        override fun flagsAt(id: Int): Int = 0
        override fun shortcutTargetId(id: Int): Int = -1
        override fun bigramCount(srcId: Int, dstId: Int): Int = 0
        override fun topBigramTargets(srcId: Int, limit: Int): IntArray = IntArray(0)
        override fun trigramCount(id1: Int, id2: Int, id3: Int): Int = 0
        override fun topTrigramTargets(id1: Int, id2: Int, limit: Int): IntArray = IntArray(0)
        override fun completions(lowerPrefix: String, maxResults: Int): List<String> = emptyList()
        override fun symSpellCandidates(foldedLower: String, maxResults: Int): List<String> = emptyList()
        override fun nearby(normWord: String, maxResults: Int): List<String> = emptyList()
        override fun swipeCandidates(startKeys: List<Char>, endKeys: List<Char>, minLen: Int, maxLen: Int, maxResults: Int): List<String> = emptyList()
    }

    /**
     * Compact primitive candidate indices built over any [BaseIndexedStore] using ONLY `IntArray`
     * word IDs (zero JVM String duplication!).
     */
    private abstract class BaseIndexedStore : BackingStore {
        protected var topByShortPrefix: Map<String, IntArray> = emptyMap()
        protected var deleteIndex: Map<Int, IntArray> = emptyMap()
        protected var byInitialAndLen: Map<Int, IntArray> = emptyMap()
        protected var byFirstLastAndLen: Map<Int, IntArray> = emptyMap()

        protected fun buildCompactPrimitiveIndices() {
            val n = wordCount
            if (n == 0) return

            // Sort word IDs by descending frequency once using primitive Long packing ((freq << 32) | id).
            val packed = LongArray(n) { id ->
                val f = freqAt(id).toLong().coerceAtLeast(0L)
                (f shl 32) or (id.toLong() and 0xFFFFFFFFL)
            }
            packed.sort()

            val shortMap = HashMap<String, IntList>(1_024)
            val delMap = HashMap<Int, IntList>(98_304)
            val initLenMap = HashMap<Int, IntList>(1_024)
            val firstLastLenMap = HashMap<Int, IntList>(8_192)

            var symSpellIndexed = 0
            for (k in n - 1 downTo 0) {
                val id = (packed[k] and 0xFFFFFFFFL).toInt()
                val fl = flagsAt(id)
                if ((fl and FLAG_TYPO_SHORTCUT) != 0) continue
                val disp = displayAt(id)
                if (isShouted(disp)) continue
                val low = lowerAt(id)
                if (low.isEmpty() || low[0] == '^') continue

                val isColloquialOnly = (fl and FLAG_COLLOQUIAL_ACCEPT) != 0
                val isNoise = (fl and FLAG_RARE_NOISE) != 0

                // 1. Short 1-2 char prefix completions (standard words only!).
                if (!isColloquialOnly && !isNoise && low.length >= 2) {
                    val maxP = minOf(SHORT_PREFIX_MAX_LEN, low.length - 1)
                    for (pLen in 1..maxP) {
                        val p = low.substring(0, pLen)
                        val list = shortMap.getOrPut(p) { IntList(SHORT_PREFIX_CAP) }
                        if (list.size < SHORT_PREFIX_CAP) list.add(id)
                    }
                }

                // 2. Initial+length & length-banded swipe first+last+len buckets (prevents ge-...-t / -ung starvation!).
                val firstBase = AutocorrectEngine.base(low[0])
                val ilList = initLenMap.getOrPut(packCharInt(firstBase, low.length)) { IntList(32) }
                if (ilList.size < 96 && !isNoise) {
                    ilList.add(id)
                }
                if (!isColloquialOnly && !isNoise && low.length in 2..22 && low.all { it.isLetter() }) {
                    val lastBase = AutocorrectEngine.base(low[low.length - 1])
                    val fllKey = packCharsAndLen(firstBase, lastBase, low.length)
                    val flList = firstLastLenMap.getOrPut(fllKey) { IntList(16) }
                    if (flList.size < 56) {
                        flList.add(id)
                    }
                }

                // 3. Compact Int-hashed SymSpell 1-delete index for top 52,000 non-noise words.
                if (!isNoise && symSpellIndexed < SYMSPELL_MAX_WORDS && low.length in 3..24) {
                    symSpellIndexed++
                    val folded = foldUmlauts(low)
                    val exactHash = fnv1aHash(folded)
                    val exactList = delMap.getOrPut(exactHash) { IntList(4) }
                    if (exactList.size < SYMSPELL_BUCKET_CAP && !exactList.contains(id)) {
                        exactList.add(id)
                    }
                    for (pos in folded.indices) {
                        if (pos > 0 && folded[pos] == folded[pos - 1]) continue
                        val delHash = fnv1aHashSkipping(folded, pos)
                        val list = delMap.getOrPut(delHash) { IntList(4) }
                        if (list.size < SYMSPELL_BUCKET_CAP && !list.contains(id)) {
                            list.add(id)
                        }
                    }
                }
            }

            topByShortPrefix = shortMap.mapValues { it.value.toArray() }
            deleteIndex = delMap.mapValues { it.value.toArray() }
            byInitialAndLen = initLenMap.mapValues { it.value.toArray() }
            byFirstLastAndLen = firstLastLenMap.mapValues { it.value.toArray() }
        }

        override fun completions(lowerPrefix: String, maxResults: Int): List<String> {
            if (lowerPrefix.length <= SHORT_PREFIX_MAX_LEN) {
                val ids = topByShortPrefix[lowerPrefix] ?: return emptyList()
                val out = ArrayList<String>(maxResults)
                for (id in ids) {
                    val d = displayAt(id)
                    if (d.length > lowerPrefix.length) {
                        out.add(d)
                        if (out.size >= maxResults) break
                    }
                }
                return out
            }

            val start = lowerBoundPrefix(lowerPrefix)
            if (start >= wordCount) return emptyList()

            val topIds = IntArray(maxResults) { -1 }
            val topFreqs = IntArray(maxResults) { -1 }
            var count = 0
            var i = start
            val n = wordCount
            while (i < n) {
                val low = lowerAt(i)
                if (!low.startsWith(lowerPrefix)) break
                val fl = flagsAt(i)
                if (low.length > lowerPrefix.length && (fl and BAD_SUGGESTION_FLAGS) == 0) {
                    val disp = displayAt(i)
                    if (!isShouted(disp)) {
                        val freq = freqAt(i)
                        if (count < maxResults || freq > topFreqs[maxResults - 1]) {
                            var pos = if (count < maxResults) count++ else maxResults - 1
                            topIds[pos] = i
                            topFreqs[pos] = freq
                            while (pos > 0 && topFreqs[pos] > topFreqs[pos - 1]) {
                                val tf = topFreqs[pos - 1]; topFreqs[pos - 1] = topFreqs[pos]; topFreqs[pos] = tf
                                val ti = topIds[pos - 1]; topIds[pos - 1] = topIds[pos]; topIds[pos] = ti
                                pos--
                            }
                        }
                    }
                }
                i++
            }
            if (count == 0) return emptyList()
            return List(count) { displayAt(topIds[it]) }
        }

        protected abstract fun lowerBoundPrefix(lowerPrefix: String): Int

        override fun symSpellCandidates(foldedLower: String, maxResults: Int): List<String> {
            if (deleteIndex.isEmpty()) return emptyList()
            val out = LinkedHashSet<String>(maxResults)

            fun collectHash(h: Int) {
                val ids = deleteIndex[h] ?: return
                for (id in ids) {
                    if (out.size >= maxResults) return
                    out.add(displayAt(id))
                }
            }

            collectHash(fnv1aHash(foldedLower))
            if (foldedLower.length >= 3) {
                val sb = StringBuilder(foldedLower.length - 1)
                for (i in foldedLower.indices) {
                    if (out.size >= maxResults) break
                    collectHash(fnv1aHashSkipping(foldedLower, i))
                    sb.setLength(0)
                    sb.append(foldedLower, 0, i).append(foldedLower, i + 1, foldedLower.length)
                    val directId = findId(sb.toString())
                    if (directId >= 0 && (flagsAt(directId) and (FLAG_TYPO_SHORTCUT or FLAG_RARE_NOISE)) == 0) {
                        val disp = displayAt(directId)
                        if (!isShouted(disp)) out.add(disp)
                    }
                }
            }
            return out.toList()
        }

        override fun nearby(normWord: String, maxResults: Int): List<String> {
            if (byInitialAndLen.isEmpty()) return emptyList()
            val lowered = normWord.lowercase()
            val first = lowered[0]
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
            val out = LinkedHashSet<String>(maxResults * 3)
            val deltas = if (normWord.length >= 6) intArrayOf(0, -1, 1, -2, 2) else intArrayOf(0, -1, 1)

            for (lenDelta in deltas) {
                val targetLen = normWord.length + lenDelta
                if (targetLen < 2) continue
                val isFarDelta = abs(lenDelta) == 2
                for (ch in initials) {
                    if (isFarDelta && ch != firstBase) continue
                    val ids = byInitialAndLen[packCharInt(ch, targetLen)] ?: continue
                    val quota = when {
                        isFarDelta -> 24
                        ch == firstBase -> perBucketSameInitial
                        else -> perBucketNeighbor
                    }
                    var taken = 0
                    for (id in ids) {
                        out.add(displayAt(id))
                        taken++
                        if (taken >= quota) break
                    }
                }
            }
            return out.toList()
        }

        override fun swipeCandidates(
            startKeys: List<Char>,
            endKeys: List<Char>,
            minLen: Int,
            maxLen: Int,
            maxResults: Int
        ): List<String> {
            if (byFirstLastAndLen.isEmpty()) return emptyList()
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

            val clampedMin = minLen.coerceIn(2, 22)
            val clampedMax = maxLen.coerceIn(clampedMin, 22)
            val out = LinkedHashSet<String>(maxResults)
            for (si in startBases.indices) {
                val sb = startBases[si]
                for (ei in endBases.indices) {
                    val eb = endBases[ei]
                    val perLenQuota = when {
                        si == 0 && ei == 0 -> 36
                        si <= 1 && ei <= 1 -> 14
                        si <= 2 && ei <= 2 -> 6
                        else -> 3
                    }
                    val pairBudget = when {
                        si == 0 && ei == 0 -> 220
                        si <= 1 && ei <= 1 -> 80
                        si <= 2 && ei <= 2 -> 32
                        else -> 14
                    }
                    var pairTaken = 0
                    for (len in clampedMin..clampedMax) {
                        val ids = byFirstLastAndLen[packCharsAndLen(sb, eb, len)] ?: continue
                        var lenTaken = 0
                        for (id in ids) {
                            out.add(displayAt(id))
                            lenTaken++
                            pairTaken++
                            if (lenTaken >= perLenQuota || pairTaken >= pairBudget || out.size >= maxResults) break
                        }
                        if (pairTaken >= pairBudget || out.size >= maxResults) break
                    }
                    if (out.size >= maxResults) break
                }
                if (out.size >= maxResults) break
            }
            return out.toList()
        }
    }

    /**
     * Zero-copy `ODDC` v1 memory-mapped binary store (`dach-v3.oddict`).
     */
    private class OddictBackingStore(rawBuf: ByteBuffer) : BaseIndexedStore() {
        private val buf: ByteBuffer = rawBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        override val wordCount: Int
        private val bigramEdgeCount: Int
        private val trigramCtxCount: Int
        private val trigramEdgeCount: Int
        private val shortcutCount: Int
        private val offLowerOffsets: Int
        private val offLowerBlob: Int
        private val offDisplayOffsets: Int
        private val offDisplayBlob: Int
        private val offFreqs: Int
        private val offFlags: Int
        private val offBiRows: Int
        private val offBiTargets: Int
        private val offBiFreqs: Int
        private val offTriKeys: Int
        private val offTriRows: Int
        private val offTriTargets: Int
        private val offTriFreqs: Int
        private val offShortcuts: Int

        init {
            require(buf.capacity() >= 64) { "ODDC buffer too small" }
            val m0 = buf.get(0).toInt().toChar()
            val m1 = buf.get(1).toInt().toChar()
            val m2 = buf.get(2).toInt().toChar()
            val m3 = buf.get(3).toInt().toChar()
            require("$m0$m1$m2$m3" == "ODDC") { "Invalid ODDC magic" }
            val ver = buf.getInt(4)
            require(ver == 1) { "Unsupported ODDC version $ver" }

            wordCount = buf.getInt(8)
            bigramEdgeCount = buf.getInt(12)
            trigramCtxCount = buf.getInt(16)
            trigramEdgeCount = buf.getInt(20)
            shortcutCount = buf.getInt(24)
            offLowerOffsets = buf.getInt(28)
            offLowerBlob = buf.getInt(32)
            offDisplayOffsets = buf.getInt(36)
            offDisplayBlob = buf.getInt(40)
            offFreqs = buf.getInt(44)
            offFlags = buf.getInt(48)
            offBiRows = buf.getInt(52)
            offBiTargets = buf.getInt(56)
            offBiFreqs = offBiTargets + bigramEdgeCount * 4
            val offAux = buf.getInt(60)
            offTriKeys = offAux
            offTriRows = offTriKeys + trigramCtxCount * 8
            offTriTargets = offTriRows + (trigramCtxCount + 1) * 4
            offTriFreqs = offTriTargets + trigramEdgeCount * 4
            offShortcuts = offTriFreqs + trigramEdgeCount * 4

            buildCompactPrimitiveIndices()
        }

        private fun compareLowerBytes(id: Int, targetUtf8: ByteArray): Int {
            val start = buf.getInt(offLowerOffsets + id * 4)
            val end = buf.getInt(offLowerOffsets + (id + 1) * 4)
            val lenA = end - start
            val lenB = targetUtf8.size
            val minL = minOf(lenA, lenB)
            for (i in 0 until minL) {
                val ba = buf.get(offLowerBlob + start + i).toInt() and 0xFF
                val bb = targetUtf8[i].toInt() and 0xFF
                if (ba != bb) return ba - bb
            }
            return lenA - lenB
        }

        override fun findId(lower: String): Int {
            if (lower.isEmpty() || wordCount == 0) return -1
            val target = lower.toByteArray(Charsets.UTF_8)
            var lo = 0
            var hi = wordCount - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = compareLowerBytes(mid, target)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }

        override fun lowerBoundPrefix(lowerPrefix: String): Int {
            val target = lowerPrefix.toByteArray(Charsets.UTF_8)
            var lo = 0
            var hi = wordCount
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (compareLowerBytes(mid, target) < 0) lo = mid + 1 else hi = mid
            }
            return lo
        }

        override fun lowerAt(id: Int): String {
            val start = buf.getInt(offLowerOffsets + id * 4)
            val end = buf.getInt(offLowerOffsets + (id + 1) * 4)
            val bytes = ByteArray(end - start)
            for (i in bytes.indices) bytes[i] = buf.get(offLowerBlob + start + i)
            return String(bytes, Charsets.UTF_8)
        }

        override fun displayAt(id: Int): String {
            val start = buf.getInt(offDisplayOffsets + id * 4)
            val end = buf.getInt(offDisplayOffsets + (id + 1) * 4)
            if (end <= start) return lowerAt(id)
            val bytes = ByteArray(end - start)
            for (i in bytes.indices) bytes[i] = buf.get(offDisplayBlob + start + i)
            return String(bytes, Charsets.UTF_8)
        }

        override fun freqAt(id: Int): Int = buf.getInt(offFreqs + id * 4)

        override fun flagsAt(id: Int): Int = buf.get(offFlags + id).toInt() and 0xFF

        override fun shortcutTargetId(id: Int): Int {
            var lo = 0
            var hi = shortcutCount - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val src = buf.getInt(offShortcuts + mid * 8)
                when {
                    src < id -> lo = mid + 1
                    src > id -> hi = mid - 1
                    else -> return buf.getInt(offShortcuts + mid * 8 + 4)
                }
            }
            return -1
        }

        override fun bigramCount(srcId: Int, dstId: Int): Int {
            val start = buf.getInt(offBiRows + srcId * 4)
            val end = buf.getInt(offBiRows + (srcId + 1) * 4)
            for (e in start until end) {
                if (buf.getInt(offBiTargets + e * 4) == dstId) {
                    return buf.getInt(offBiFreqs + e * 4)
                }
            }
            return 0
        }

        override fun topBigramTargets(srcId: Int, limit: Int): IntArray {
            val start = buf.getInt(offBiRows + srcId * 4)
            val end = buf.getInt(offBiRows + (srcId + 1) * 4)
            val n = minOf(limit, (end - start).coerceAtLeast(0))
            return IntArray(n) { buf.getInt(offBiTargets + (start + it) * 4) }
        }

        private fun findTrigramRow(id1: Int, id2: Int): Int {
            if (trigramCtxCount == 0) return -1
            val key = (id1.toLong() shl 32) or (id2.toLong() and 0xFFFFFFFFL)
            var lo = 0
            var hi = trigramCtxCount - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val k = buf.getLong(offTriKeys + mid * 8)
                // Unsigned 64-bit comparison matching Python's sorted uint64 keys.
                val cmp = java.lang.Long.compareUnsigned(k, key)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }

        override fun trigramCount(id1: Int, id2: Int, id3: Int): Int {
            val row = findTrigramRow(id1, id2)
            if (row < 0) return 0
            val start = buf.getInt(offTriRows + row * 4)
            val end = buf.getInt(offTriRows + (row + 1) * 4)
            for (e in start until end) {
                if (buf.getInt(offTriTargets + e * 4) == id3) {
                    return buf.getInt(offTriFreqs + e * 4)
                }
            }
            return 0
        }

        override fun topTrigramTargets(id1: Int, id2: Int, limit: Int): IntArray {
            val row = findTrigramRow(id1, id2)
            if (row < 0) return IntArray(0)
            val start = buf.getInt(offTriRows + row * 4)
            val end = buf.getInt(offTriRows + (row + 1) * 4)
            val n = minOf(limit, (end - start).coerceAtLeast(0))
            return IntArray(n) { buf.getInt(offTriTargets + (start + it) * 4) }
        }
    }

    /**
     * In-memory stream-loaded backing store (used by JVM unit tests & text fallback),
     * enforcing the exact same role flags, shortcuts, and strict-noun suffixes as `ODDC` v1.
     */
    private class HeapBackingStore(
        private val sortedLowers: Array<String>,
        private val sortedDisplays: Array<String>,
        private val sortedFreqs: IntArray,
        private val sortedFlags: ByteArray,
        private val shortcutsById: Map<Int, Int>,
        private val bigramsById: Array<IntArray>,
        private val bigramFreqsById: Array<IntArray>
    ) : BaseIndexedStore() {
        override val wordCount: Int get() = sortedLowers.size

        init {
            buildCompactPrimitiveIndices()
        }

        override fun findId(lower: String): Int {
            var lo = 0
            var hi = sortedLowers.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = sortedLowers[mid].compareTo(lower)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }

        override fun lowerBoundPrefix(lowerPrefix: String): Int {
            var lo = 0
            var hi = sortedLowers.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (sortedLowers[mid] < lowerPrefix) lo = mid + 1 else hi = mid
            }
            return lo
        }

        override fun lowerAt(id: Int): String = sortedLowers[id]
        override fun displayAt(id: Int): String = sortedDisplays[id]
        override fun freqAt(id: Int): Int = sortedFreqs[id]
        override fun flagsAt(id: Int): Int = sortedFlags[id].toInt() and 0xFF
        override fun shortcutTargetId(id: Int): Int = shortcutsById[id] ?: -1

        override fun bigramCount(srcId: Int, dstId: Int): Int {
            val targets = bigramsById[srcId]
            val freqs = bigramFreqsById[srcId]
            for (i in targets.indices) {
                if (targets[i] == dstId) return freqs[i]
            }
            return 0
        }

        override fun topBigramTargets(srcId: Int, limit: Int): IntArray {
            val targets = bigramsById[srcId]
            return if (targets.size <= limit) targets else targets.copyOf(limit)
        }

        override fun trigramCount(id1: Int, id2: Int, id3: Int): Int = 0
        override fun topTrigramTargets(id1: Int, id2: Int, limit: Int): IntArray = IntArray(0)
    }

    private class IntList(initialCapacity: Int = 8) {
        private var data = IntArray(initialCapacity)
        var size: Int = 0
            private set

        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = v
        }

        fun contains(v: Int): Boolean {
            for (i in 0 until size) if (data[i] == v) return true
            return false
        }

        fun toArray(): IntArray = if (size == data.size) data else data.copyOf(size)
    }

    companion object {
        const val FLAG_COLLOQUIAL_ACCEPT = 0x01
        const val FLAG_TYPO_SHORTCUT = 0x02
        const val FLAG_CAPITAL_NOUN = 0x04
        const val FLAG_STRICT_NOUN = 0x08
        const val FLAG_COMPOUND_STEM = 0x10
        const val FLAG_RARE_NOISE = 0x20

        private const val BAD_SUGGESTION_FLAGS =
            FLAG_COLLOQUIAL_ACCEPT or FLAG_TYPO_SHORTCUT or FLAG_RARE_NOISE

        private const val SHORT_PREFIX_MAX_LEN = 2
        private const val SHORT_PREFIX_CAP = 48
        private const val SYMSPELL_MAX_WORDS = 52_000
        private const val SYMSPELL_BUCKET_CAP = 12
        private const val RARE_SHORT_NOISE_THRESHOLD = 400

        private val STRICT_NOUN_SUFFIXES = arrayOf(
            "ung", "ungen", "heit", "heiten", "keit", "keiten", "schaft", "schaften",
            "tion", "tionen", "tät", "täten",
            "fahrt", "kunft", "abend", "urlaub", "termin", "termine", "nachricht", "nachrichten",
            "tastatur", "wochenende", "bahnhof", "flughafen", "geburtstag", "frühstück"
        )

        private val CLIPPED_APOCOPE_COLLOQUIALS = setOf(
            "nehm", "hab", "mach", "geh", "komm", "glaub", "denk", "brauch", "schreib",
            "schlaf", "fahr", "bleib", "geb", "ess", "les", "hol", "frag", "find", "sag",
            "kuck", "kucken", "hätt", "würd", "wär",
            "ne", "nen", "nem", "ner", "nix", "vllt", "bissl", "wat", "dat", "ick", "jut", "net", "ned"
        )

        private val STANDARD_EVERYDAY_ALLOWLIST = setOf(
            "okay", "ok", "hallo", "hi", "hey", "moin", "servus", "grüezi", "tschüss", "ciao",
            "danke", "bitte", "gerne", "super", "klasse", "prima", "toll", "perfekt", "genau",
            "halt", "eben", "echt", "whatsapp", "iphone", "android", "online", "offline",
            "update", "meeting", "feedback", "support", "app", "wlan"
        )

        internal val BUILTIN_SHORTCUTS: Map<String, String> = mapOf(
            "nich" to "nicht",
            "is" to "ist",
            "ma" to "mal",
            "gehts" to "geht's",
            "gibts" to "gibt's",
            "habs" to "hab's",
            "machs" to "mach's",
            "kanns" to "kann's",
            "wirds" to "wird's",
            "wars" to "war's",
            "wärs" to "wär's",
            "wies" to "wie's",
            "wasn" to "was'n",
            "fürn" to "für'n",
            "fürs" to "für's",
            "aufm" to "auf'm",
            "aufs" to "auf's",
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

        private fun fnv1aHash(s: String): Int {
            var h = -0x7ee3623b
            for (i in s.indices) {
                h = h xor s[i].code
                h *= 0x01000193
            }
            return h
        }

        private fun fnv1aHashSkipping(s: String, skipIdx: Int): Int {
            var h = -0x7ee3623b
            for (i in s.indices) {
                if (i == skipIdx) continue
                h = h xor s[i].code
                h *= 0x01000193
            }
            return h
        }

        private fun packCharInt(ch: Char, len: Int): Int = (ch.code shl 8) or (len and 0xFF)
        private fun packCharsAndLen(a: Char, b: Char, len: Int): Int =
            ((a.code and 0x3FF) shl 16) or ((b.code and 0x3FF) shl 6) or (len and 0x3F)

        /**
         * Copies `dach-v3.oddict` from APK assets into `filesDir/lexicon/` once per exact asset CRC32
         * so `FileChannel.map(READ_ONLY)` maps straight from the filesystem page cache with 0 heap copy
         * and zero risk of stale cached dictionaries across updates.
         */
        fun ensureExtractedAssetOddict(filesDir: File, openAsset: (String) -> InputStream): File? {
            return runCatching {
                val lexDir = File(filesDir, "lexicon").apply { mkdirs() }
                val dest = File(lexDir, "dach-v3.oddict")
                val meta = File(lexDir, "dach-v3.oddict.crc32")
                val crc = java.util.zip.CRC32()
                var totalBytes = 0L
                openAsset("dach-v3.oddict").use { input ->
                    val buf = ByteArray(65_536)
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        crc.update(buf, 0, r)
                        totalBytes += r
                    }
                }
                if (totalBytes <= 64L) return@runCatching null
                val expectedStamp = "$totalBytes:${crc.value}"
                if (dest.isFile && dest.length() == totalBytes && meta.isFile &&
                    runCatching { meta.readText(Charsets.UTF_8).trim() }.getOrNull() == expectedStamp
                ) {
                    return@runCatching dest
                }
                val tmp = File(lexDir, ".dach-v3.oddict.tmp")
                openAsset("dach-v3.oddict").use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output, bufferSize = 65_536) }
                }
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                meta.writeText(expectedStamp, Charsets.UTF_8)
                dest
            }.getOrNull()
        }

        /**
         * Memory-maps a compiled `ODDC` v1 binary lexicon (`dach-v3.oddict`) directly from disk.
         */
        fun loadMapped(oddictFile: File): WordFrequency {
            RandomAccessFile(oddictFile, "r").use { raf ->
                val mapped = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0L, raf.length())
                return WordFrequency(OddictBackingStore(mapped))
            }
        }

        /** Wraps an already loaded/mapped `ODDC` v1 [ByteBuffer]. */
        fun loadOddictBuffer(buffer: ByteBuffer): WordFrequency =
            WordFrequency(OddictBackingStore(buffer))

        /**
         * Stream-based loader (100% compatible with existing JVM unit tests and fallback text assets).
         */
        fun load(
            wordsStream: InputStream,
            pairsStream: InputStream? = null,
            extraWordsStream: InputStream? = null
        ): WordFrequency {
            val lowerCounts = HashMap<String, Int>(65_536)
            val bestFormCount = HashMap<String, Int>(65_536)
            val preferredForm = HashMap<String, String>(65_536)
            val standardLowers = HashSet<String>(65_536)
            val extraLowers = HashSet<String>(2_048)
            val upperForms = HashMap<String, Pair<String, Int>>(32_768)
            val lowerForms = HashMap<String, Int>(32_768)

            fun ingestStream(stream: InputStream, isExtra: Boolean) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.forEachLine { rawLine ->
                        if (rawLine.isEmpty() || rawLine.startsWith("#")) return@forEachLine
                        val tab = rawLine.indexOf('\t')
                        if (tab <= 0) return@forEachLine
                        val word = rawLine.substring(0, tab).replace('\u2019', '\'')
                        val rawFreq = rawLine.substring(tab + 1).trim().toIntOrNull() ?: return@forEachLine
                        if (word.isEmpty() || rawFreq <= 0) return@forEachLine

                        val lower = word.lowercase()
                        if (!isExtra) {
                            standardLowers.add(lower)
                        } else {
                            extraLowers.add(lower)
                        }

                        // Scale synthetic `dach-alltag.txt` counts uniformly so relative rank is preserved
                        // ("Kacke" > "fake", "geil" > "gell") while clipped apocopes stay strictly bounded.
                        val freq = when {
                            lower in CLIPPED_APOCOPE_COLLOQUIALS -> (rawFreq / 12).coerceIn(400, 1_800)
                            isExtra -> (rawFreq / 4).coerceIn(800, 18_000)
                            else -> rawFreq
                        }

                        val existingPref = preferredForm[lower]
                        val prevBestForm = bestFormCount[lower] ?: 0
                        val wordShouted = isShouted(word)
                        val existingShouted = existingPref != null && isShouted(existingPref)
                        if (existingPref == null ||
                            (existingShouted && !wordShouted) ||
                            (existingShouted == wordShouted && freq > prevBestForm)
                        ) {
                            preferredForm[lower] = word
                            bestFormCount[lower] = freq
                        }
                        val prevTotal = lowerCounts[lower] ?: 0
                        lowerCounts[lower] = if (lower in CLIPPED_APOCOPE_COLLOQUIALS) {
                            maxOf(prevTotal, freq)
                        } else {
                            (prevTotal.toLong() + freq.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        }

                        if (word.first().isUpperCase() && !wordShouted) {
                            val existing = upperForms[lower]
                            if (existing == null || freq > existing.second) {
                                upperForms[lower] = word to freq
                            }
                        } else if (!wordShouted) {
                            lowerForms[lower] = maxOf(lowerForms[lower] ?: 0, freq)
                        }
                    }
                }
            }

            ingestStream(wordsStream, isExtra = false)
            extraWordsStream?.let { ingestStream(it, isExtra = true) }

            for ((src, dst) in BUILTIN_SHORTCUTS) {
                val dstLow = dst.lowercase()
                if (dstLow !in lowerCounts) {
                    lowerCounts[dstLow] = 3_500
                    preferredForm[dstLow] = dst
                }
                if (src !in lowerCounts) {
                    lowerCounts[src] = 50
                    preferredForm[src] = src
                }
            }

            val sortedLowers = lowerCounts.keys.sorted().toTypedArray()
            val n = sortedLowers.size
            val wordToId = HashMap<String, Int>(n * 2)
            for (i in 0 until n) wordToId[sortedLowers[i]] = i

            val sortedDisplays = Array(n) { i -> preferredForm[sortedLowers[i]] ?: sortedLowers[i] }
            val sortedFreqs = IntArray(n) { i -> lowerCounts[sortedLowers[i]] ?: 0 }
            val sortedFlags = ByteArray(n)
            val shortcutsById = HashMap<Int, Int>(BUILTIN_SHORTCUTS.size * 2)

            for (i in 0 until n) {
                val low = sortedLowers[i]
                val disp = sortedDisplays[i]
                val freq = sortedFreqs[i]
                var fl = 0

                val scTarget = BUILTIN_SHORTCUTS[low]
                val isColloq = scTarget == null && low in CLIPPED_APOCOPE_COLLOQUIALS
                if (scTarget != null) {
                    fl = fl or FLAG_TYPO_SHORTCUT
                    wordToId[scTarget.lowercase()]?.let { shortcutsById[i] = it }
                } else if (isColloq) {
                    fl = fl or FLAG_COLLOQUIAL_ACCEPT
                }

                val up = upperForms[low]
                val lowFreq = lowerForms[low] ?: 0
                if (up != null && (lowFreq == 0 || up.second >= lowFreq * 6)) {
                    fl = fl or FLAG_CAPITAL_NOUN
                    sortedDisplays[i] = up.first
                    val hasStrictSuffix = low.length >= 5 && STRICT_NOUN_SUFFIXES.any { low.endsWith(it) }
                    if (!isColloq && low.length >= 3 && ((lowFreq == 0 && up.second >= 45) || hasStrictSuffix)) {
                        fl = fl or FLAG_STRICT_NOUN
                    }
                }

                if (low.length >= 4 && freq >= 90 && (fl and (FLAG_COLLOQUIAL_ACCEPT or FLAG_TYPO_SHORTCUT)) == 0 &&
                    '\'' !in low && '-' !in low
                ) {
                    fl = fl or FLAG_COMPOUND_STEM
                }
                if (low.length in 2..3 && freq < RARE_SHORT_NOISE_THRESHOLD &&
                    (fl and (FLAG_COLLOQUIAL_ACCEPT or FLAG_TYPO_SHORTCUT)) == 0 &&
                    !isShouted(disp)
                ) {
                    fl = fl or FLAG_RARE_NOISE
                } else if (isShouted(disp)) {
                    fl = fl or FLAG_RARE_NOISE
                }
                sortedFlags[i] = fl.toByte()
            }

            val rawPairs = Array(n) { ArrayList<Pair<Int, Int>>() }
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
                            prev = line.substring(0, tab).replace('\u2019', '\'').lowercase()
                            next = line.substring(tab + 1, secondTab).replace('\u2019', '\'').lowercase()
                            freq = line.substring(secondTab + 1).toIntOrNull() ?: return@forEachLine
                        } else {
                            val space = line.indexOf(' ')
                            if (space <= 0 || space >= tab - 1) return@forEachLine
                            prev = line.substring(0, space).replace('\u2019', '\'').lowercase()
                            next = line.substring(space + 1, tab).replace('\u2019', '\'').lowercase()
                            freq = line.substring(tab + 1).toIntOrNull() ?: return@forEachLine
                        }
                        val aid = wordToId[prev] ?: return@forEachLine
                        val bid = wordToId[next] ?: return@forEachLine
                        if (freq > 0) rawPairs[aid].add(bid to freq)
                    }
                }
            }
            val bigramsById = Array(n) { IntArray(0) }
            val bigramFreqsById = Array(n) { IntArray(0) }
            for (i in 0 until n) {
                val list = rawPairs[i]
                if (list.isNotEmpty()) {
                    val merged = HashMap<Int, Int>(list.size)
                    for ((b, f) in list) merged[b] = (merged[b] ?: 0) + f
                    val sorted = merged.entries.sortedByDescending { it.value }
                    bigramsById[i] = IntArray(sorted.size) { sorted[it].key }
                    bigramFreqsById[i] = IntArray(sorted.size) { sorted[it].value }
                }
            }

            return WordFrequency(
                HeapBackingStore(
                    sortedLowers = sortedLowers,
                    sortedDisplays = sortedDisplays,
                    sortedFreqs = sortedFreqs,
                    sortedFlags = sortedFlags,
                    shortcutsById = shortcutsById,
                    bigramsById = bigramsById,
                    bigramFreqsById = bigramFreqsById
                )
            )
        }
    }
}
