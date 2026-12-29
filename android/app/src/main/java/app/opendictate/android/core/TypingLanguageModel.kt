package app.opendictate.android.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.LongBuffer
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Pluggable sentence-context language model for forward re-ranking, sentence-aware
 * next-word prediction, cached zero-wait Space scoring, and retroactive `t-1` repair.
 */
interface TypingLanguageModel {
    val isReady: Boolean
    val hasExactBpeMerges: Boolean get() = false

    fun scoreClause(text: String): Double?

    /**
     * Scores multiple candidate words sharing the same [prefix] and optional [suffix].
     * Implementations backed by dynamic-batch ONNX run all candidates in one batched pass.
     */
    fun scoreCandidates(prefix: String, candidates: List<String>, suffix: String = ""): List<Double?> =
        candidates.map { cand -> scoreClause("$prefix$cand$suffix") }

    /**
     * Zero-wait O(1) lookup against already-cached next-token log-probabilities for [prefix].
     * Never runs ONNX inference, making it safe to call synchronously inside `onSpace()`!
     */
    fun scoreCandidatesCachedOnly(prefix: String, candidates: List<String>): List<Double?> =
        List(candidates.size) { null }

    /**
     * Predicts high-probability next German words from the full preceding sentence [prefix]
     * in a single forward pass (simultaneously warming the prefix cache for the upcoming word!).
     */
    fun predictNextWords(
        prefix: String,
        frequency: WordFrequency,
        maxResults: Int = 4
    ): List<Pair<String, Double>> = emptyList()

    /**
     * Zero-wait O(1) prefix completion lookup against the already-cached neural next-token
     * distribution for [prefix]. Returns matching BPE words starting with [wordPrefix]
     * in ~0.015 ms without running ONNX inference!
     */
    fun predictPrefixWordsCached(
        prefix: String,
        wordPrefix: String,
        frequency: WordFrequency,
        maxResults: Int = 8
    ): List<Pair<String, Double>> = emptyList()
}

object NoOpTypingLanguageModel : TypingLanguageModel {
    override val isReady: Boolean = false
    override fun scoreClause(text: String): Double? = null
}

/**
 * Offline GPT-2 / HuggingFace ByteLevel BPE tokenizer matching `training/dach-typing-lm/prepare_data.py`.
 */
class ByteLevelBpeTokenizer internal constructor(
    private val vocab: Map<String, Long>,
    private val mergeRanks: Map<Pair<String, String>, Int>
) {
    private val maxTokenChars: Int = vocab.keys.maxOfOrNull { it.length }?.coerceAtLeast(1) ?: 1
    private val chunkCache = ConcurrentHashMap<String, LongArray>()
    private val idToDecodedWord: Array<String?>
    private val tokenIdsByFirstChar: Map<Char, IntArray>

    val vocabSize: Int get() = vocab.size
    val hasMerges: Boolean get() = mergeRanks.isNotEmpty()
    val padId: Long get() = vocab["<|pad|>"] ?: 1L

    init {
        val maxId = (vocab.values.maxOrNull()?.toInt() ?: 0).coerceIn(0, 131_072)
        val table = arrayOfNulls<String>(maxId + 1)
        val byFirst = HashMap<Char, MutableList<Int>>(64)
        for ((tok, idLong) in vocab) {
            val id = idLong.toInt()
            if (id in table.indices && tok.length >= 2 && !tok.startsWith("<|")) {
                val decoded = fromByteLevelUnicode(tok)
                // Leading-space BPE word tokens ("Ġfrei" -> " frei") represent clean next-word starts.
                if (decoded.startsWith(" ")) {
                    val clean = decoded.substring(1)
                    if (clean.length >= 2 && clean.all { it.isLetter() || it == '\'' }) {
                        table[id] = clean
                        val c0 = clean[0].lowercaseChar()
                        byFirst.getOrPut(c0) { ArrayList(64) }.add(id)
                    }
                }
            }
        }
        idToDecodedWord = table
        tokenIdsByFirstChar = byFirst.mapValues { it.value.toIntArray() }
    }

    /** Returns all leading-space BPE token IDs whose decoded word starts with [lowerFirstChar]. */
    fun leadingSpaceTokenIdsStartingWith(lowerFirstChar: Char): IntArray =
        tokenIdsByFirstChar[lowerFirstChar] ?: IntArray(0)

    /** Returns the clean standalone word if token [id] is a space-prefixed word token (`Ġ...`), else null. */
    fun decodedLeadingSpaceWord(id: Int): String? =
        if (id in idToDecodedWord.indices) idToDecodedWord[id] else null

    /** Encodes `" $word"` and returns its single token ID when the whole word is 1 BPE token, else -1. */
    fun singleLeadingSpaceTokenId(word: String): Int {
        if (word.isEmpty() || vocab.isEmpty()) return -1
        val byteEncoded = toByteLevelUnicode(" $word")
        return vocab[byteEncoded]?.toInt() ?: -1
    }

    /** Encodes `" $word"` into its exact sequence of BPE token IDs. */
    fun encodeWordAfterSpace(word: String): LongArray {
        if (word.isEmpty() || vocab.isEmpty()) return LongArray(0)
        val chunk = " $word"
        chunkCache[chunk]?.let { return it }
        val encoded = encodeChunk(chunk)
        if (chunkCache.size < MAX_CACHE_ENTRIES) {
            chunkCache[chunk] = encoded
        }
        return encoded
    }

    fun encode(text: String, maxTokens: Int = Int.MAX_VALUE): List<Long> {
        if (text.isEmpty() || vocab.isEmpty()) return emptyList()
        val out = ArrayList<Long>(32)
        for (match in PRE_TOKENIZE_RE.findAll(text)) {
            val chunk = match.value
            val cached = chunkCache[chunk]
            val ids = if (cached != null) {
                cached
            } else {
                val encoded = encodeChunk(chunk)
                if (chunkCache.size < MAX_CACHE_ENTRIES) {
                    chunkCache[chunk] = encoded
                }
                encoded
            }
            for (id in ids) {
                out.add(id)
            }
        }
        return if (out.size > maxTokens) out.subList(out.size - maxTokens, out.size) else out
    }

    private fun encodeChunk(chunk: String): LongArray {
        val byteEncoded = toByteLevelUnicode(chunk)
        if (byteEncoded.isEmpty()) return LongArray(0)

        vocab[byteEncoded]?.let { return longArrayOf(it) }

        val pieces = if (mergeRanks.isNotEmpty()) {
            applyBpeMerges(byteEncoded)
        } else {
            greedyLongestPrefix(byteEncoded)
        }

        val ids = ArrayList<Long>(pieces.size)
        for (piece in pieces) {
            val id = vocab[piece]
            if (id != null) {
                ids.add(id)
            } else {
                for (ch in piece) {
                    vocab[ch.toString()]?.let { ids.add(it) }
                }
            }
        }
        return LongArray(ids.size) { ids[it] }
    }

    private fun applyBpeMerges(token: String): List<String> {
        var symbols = ArrayList<String>(token.length)
        for (ch in token) symbols.add(ch.toString())
        if (symbols.size <= 1) return symbols

        while (symbols.size > 1) {
            var bestRank = Int.MAX_VALUE
            var bestA = ""
            var bestB = ""
            for (i in 0 until symbols.size - 1) {
                val rank = mergeRanks[symbols[i] to symbols[i + 1]]
                if (rank != null && rank < bestRank) {
                    bestRank = rank
                    bestA = symbols[i]
                    bestB = symbols[i + 1]
                }
            }
            if (bestRank == Int.MAX_VALUE) break

            val merged = bestA + bestB
            val next = ArrayList<String>(symbols.size)
            var i = 0
            while (i < symbols.size) {
                if (i < symbols.size - 1 && symbols[i] == bestA && symbols[i + 1] == bestB) {
                    next.add(merged)
                    i += 2
                } else {
                    next.add(symbols[i])
                    i += 1
                }
            }
            symbols = next
        }
        return symbols
    }

    private fun greedyLongestPrefix(byteEncoded: String): List<String> {
        val pieces = ArrayList<String>(4)
        var pos = 0
        val n = byteEncoded.length
        while (pos < n) {
            var end = min(n, pos + maxTokenChars)
            var matched: String? = null
            while (end > pos) {
                val sub = byteEncoded.substring(pos, end)
                if (vocab.containsKey(sub)) {
                    matched = sub
                    break
                }
                end--
            }
            if (matched != null) {
                pieces.add(matched)
                pos = end
            } else {
                pieces.add(byteEncoded.substring(pos, pos + 1))
                pos++
            }
        }
        return pieces
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 2048

        private val PRE_TOKENIZE_RE = Regex(
            "(?:'s|'t|'re|'ve|'m|'ll|'d)| ?\\p{L}+| ?\\p{N}+| ?[^\\s\\p{L}\\p{N}]+|\\s+(?!\\S)|\\s+"
        )

        internal val BYTE_TO_CHAR: CharArray = buildByteToCharTable()
        private val CHAR_TO_BYTE: Map<Char, Byte> = buildMap {
            for (b in 0..255) put(BYTE_TO_CHAR[b], b.toByte())
        }

        private fun buildByteToCharTable(): CharArray {
            val direct = BooleanArray(256)
            for (b in 33..126) direct[b] = true
            for (b in 161..172) direct[b] = true
            for (b in 174..255) direct[b] = true
            val table = CharArray(256)
            var extra = 256
            for (b in 0..255) {
                table[b] = if (direct[b]) b.toChar() else (extra++).toChar()
            }
            return table
        }

        internal fun toByteLevelUnicode(text: String): String {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                sb.append(BYTE_TO_CHAR[b.toInt() and 0xFF])
            }
            return sb.toString()
        }

        internal fun fromByteLevelUnicode(encoded: String): String {
            val out = ByteArray(encoded.length)
            var len = 0
            for (ch in encoded) {
                val b = CHAR_TO_BYTE[ch] ?: continue
                out[len++] = b
            }
            return String(out, 0, len, Charsets.UTF_8)
        }

        fun fromVocabTsv(vocabFile: File): ByteLevelBpeTokenizer? {
            if (!vocabFile.isFile) return null
            val vocab = HashMap<String, Long>(32768)
            vocabFile.forEachLine(Charsets.UTF_8) { line ->
                val tab = line.indexOf('\t')
                if (tab > 0) {
                    val tok = line.substring(0, tab)
                    val id = line.substring(tab + 1).toLongOrNull()
                    if (id != null) vocab[tok] = id
                }
            }
            return if (vocab.isEmpty()) null else ByteLevelBpeTokenizer(vocab, emptyMap())
        }

        fun fromTokenizerJson(jsonText: String): ByteLevelBpeTokenizer? {
            return runCatching {
                val parser = MinimalJsonScanner(jsonText)
                val (vocab, merges) = parser.parseModelVocabAndMerges()
                if (vocab.isEmpty()) return null
                ByteLevelBpeTokenizer(vocab, merges)
            }.getOrNull()
        }

        fun fromTokenizerJsonFile(jsonFile: File): ByteLevelBpeTokenizer? {
            if (!jsonFile.isFile) return null
            return runCatching { fromTokenizerJson(jsonFile.readText(Charsets.UTF_8)) }.getOrNull()
        }
    }
}

private class MinimalJsonScanner(private val src: String) {
    private var pos = 0
    private val len = src.length

    fun parseModelVocabAndMerges(): Pair<Map<String, Long>, Map<Pair<String, String>, Int>> {
        skipWs()
        expect('{')
        while (pos < len) {
            skipWs()
            if (peek() == '}') {
                pos++
                break
            }
            val key = readString()
            skipWs()
            expect(':')
            skipWs()
            if (key == "model") {
                return parseModelObject()
            } else {
                skipValue()
            }
            skipWs()
            if (peek() == ',') pos++
        }
        return emptyMap<String, Long>() to emptyMap()
    }

    private fun parseModelObject(): Pair<Map<String, Long>, Map<Pair<String, String>, Int>> {
        val vocab = HashMap<String, Long>(32768)
        val merges = HashMap<Pair<String, String>, Int>(32768)
        expect('{')
        while (pos < len) {
            skipWs()
            if (peek() == '}') {
                pos++
                break
            }
            val key = readString()
            skipWs()
            expect(':')
            skipWs()
            when (key) {
                "vocab" -> parseVocabObject(vocab)
                "merges" -> parseMergesArray(merges)
                else -> skipValue()
            }
            skipWs()
            if (peek() == ',') pos++
        }
        return vocab to merges
    }

    private fun parseVocabObject(out: MutableMap<String, Long>) {
        expect('{')
        while (pos < len) {
            skipWs()
            if (peek() == '}') {
                pos++
                break
            }
            val token = readString()
            skipWs()
            expect(':')
            skipWs()
            val id = readLong()
            out[token] = id
            skipWs()
            if (peek() == ',') pos++
        }
    }

    private fun parseMergesArray(out: MutableMap<Pair<String, String>, Int>) {
        expect('[')
        var rank = 0
        while (pos < len) {
            skipWs()
            val c = peek()
            if (c == ']') {
                pos++
                break
            }
            if (c == '"') {
                val entry = readString()
                val split = entry.indexOf(' ')
                if (split > 0 && split < entry.length - 1) {
                    out[entry.substring(0, split) to entry.substring(split + 1)] = rank++
                }
            } else if (c == '[') {
                pos++
                skipWs()
                val a = readString()
                skipWs()
                expect(',')
                skipWs()
                val b = readString()
                skipWs()
                expect(']')
                out[a to b] = rank++
            } else {
                skipValue()
            }
            skipWs()
            if (peek() == ',') pos++
        }
    }

    private fun readString(): String {
        expect('"')
        val sb = StringBuilder()
        while (pos < len) {
            val c = src[pos++]
            if (c == '"') return sb.toString()
            if (c == '\\') {
                if (pos >= len) break
                when (val esc = src[pos++]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (pos + 4 <= len) {
                            val code = src.substring(pos, pos + 4).toInt(16)
                            sb.append(code.toChar())
                            pos += 4
                        }
                    }
                    else -> sb.append(esc)
                }
            } else {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun readLong(): Long {
        val start = pos
        if (pos < len && src[pos] == '-') pos++
        while (pos < len && src[pos] in '0'..'9') pos++
        return src.substring(start, pos).toLong()
    }

    private fun skipValue() {
        skipWs()
        if (pos >= len) return
        when (src[pos]) {
            '"' -> readString()
            '{' -> {
                pos++
                var depth = 1
                while (pos < len && depth > 0) {
                    when (src[pos]) {
                        '"' -> readString()
                        '{' -> { depth++; pos++ }
                        '}' -> { depth--; pos++ }
                        else -> pos++
                    }
                }
            }
            '[' -> {
                pos++
                var depth = 1
                while (pos < len && depth > 0) {
                    when (src[pos]) {
                        '"' -> readString()
                        '[' -> { depth++; pos++ }
                        ']' -> { depth--; pos++ }
                        else -> pos++
                    }
                }
            }
            else -> {
                while (pos < len && src[pos] !in charArrayOf(',', '}', ']', ' ', '\n', '\r', '\t')) {
                    pos++
                }
            }
        }
    }

    private fun skipWs() {
        while (pos < len && src[pos] <= ' ') pos++
    }

    private fun peek(): Char = if (pos < len) src[pos] else '\u0000'

    private fun expect(ch: Char) {
        if (pos >= len || src[pos] != ch) {
            throw IllegalArgumentException("Expected '$ch' at $pos")
        }
        pos++
    }
}

/**
 * Loads our exported `opendictate_typing_lm_int8.onnx` together with `tokenizer.json` (required
 * for exact BPE merges; `vocab.tsv` fallback is flagged via [hasExactBpeMerges] = false).
 *
 * Includes an 8-entry LRU prefix log-prob cache: right after Space is pressed, one forward pass
 * predicts full-sentence next words AND caches all 32,768 next-token log-probs so subsequent
 * fast Space autocorrections read neural context in O(1) (~0.001 ms, zero extra ONNX call!).
 */
class OnnxTypingLanguageModel private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    val tokenizer: ByteLevelBpeTokenizer,
    private val maxSeqLen: Int,
    private val supportsDynamicBatch: Boolean
) : TypingLanguageModel, AutoCloseable {

    override val isReady: Boolean = true
    override val hasExactBpeMerges: Boolean get() = tokenizer.hasMerges
    private val padId: Long = tokenizer.padId
    private val singleBuffer = LongArray(maxSeqLen)

    private val prefixLogProbCache: MutableMap<String, FloatArray> = Collections.synchronizedMap(
        object : LinkedHashMap<String, FloatArray>(12, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean =
                size > MAX_PREFIX_CACHE
        }
    )

    private fun normalizePrefixKey(prefix: String): String =
        prefix.trimEnd(' ').takeLast(140)

    override fun scoreCandidatesCachedOnly(prefix: String, candidates: List<String>): List<Double?> {
        if (candidates.isEmpty() || prefix.isBlank()) return List(candidates.size) { null }
        val key = normalizePrefixKey(prefix)
        if (key.isEmpty()) return List(candidates.size) { null }
        val logProbs = prefixLogProbCache[key] ?: return List(candidates.size) { null }

        return candidates.map { cand ->
            val pieces = tokenizer.encodeWordAfterSpace(cand)
            val firstId = pieces.firstOrNull()?.toInt() ?: -1
            if (firstId in logProbs.indices) {
                // Multi-token BPE words only observe P(piece_0 | prefix) in the 1-step cache;
                // subtract expected continuation entropy per extra sub-token so a common BPE prefix
                // ("Ġver", "Ġge", "Ġbe") never falsely inflates a long multi-token word over a 1-token word!
                val continuationPenalty = if (pieces.size > 1) (pieces.size - 1) * 2.35 else 0.0
                logProbs[firstId].toDouble() - continuationPenalty
            } else {
                null
            }
        }
    }

    override fun predictNextWords(
        prefix: String,
        frequency: WordFrequency,
        maxResults: Int
    ): List<Pair<String, Double>> {
        val key = normalizePrefixKey(prefix)
        if (key.isEmpty() || maxResults <= 0) return emptyList()

        val logProbs = prefixLogProbCache[key] ?: computeAndCacheNextLogProbs(key) ?: return emptyList()

        // Find top-48 highest-probability tokens in O(V) without sorting all 32,768 floats.
        val topK = 48
        val topIds = IntArray(topK) { -1 }
        val topVals = FloatArray(topK) { Float.NEGATIVE_INFINITY }

        for (id in logProbs.indices) {
            val lp = logProbs[id]
            if (lp <= topVals[topK - 1]) continue
            if (tokenizer.decodedLeadingSpaceWord(id) == null) continue
            var pos = topK - 1
            topIds[pos] = id
            topVals[pos] = lp
            while (pos > 0 && topVals[pos] > topVals[pos - 1]) {
                val tv = topVals[pos - 1]; topVals[pos - 1] = topVals[pos]; topVals[pos] = tv
                val ti = topIds[pos - 1]; topIds[pos - 1] = topIds[pos]; topIds[pos] = ti
                pos--
            }
        }

        val out = ArrayList<Pair<String, Double>>(maxResults)
        val seenLower = HashSet<String>(maxResults * 2)
        for (i in 0 until topK) {
            val id = topIds[i]
            if (id < 0) break
            val rawWord = tokenizer.decodedLeadingSpaceWord(id) ?: continue
            if (!frequency.isEmpty) {
                if (!frequency.isKnown(rawWord) ||
                    frequency.isColloquial(rawWord) ||
                    frequency.isRareNoiseToken(rawWord)
                ) {
                    continue
                }
            }
            val canonical = if (!frequency.isEmpty) frequency.preferredCase(rawWord) else rawWord
            if (seenLower.add(canonical.lowercase())) {
                out.add(canonical to topVals[i].toDouble())
                if (out.size >= maxResults) break
            }
        }
        return out
    }

    override fun predictPrefixWordsCached(
        prefix: String,
        wordPrefix: String,
        frequency: WordFrequency,
        maxResults: Int
    ): List<Pair<String, Double>> {
        if (wordPrefix.isEmpty() || prefix.isBlank() || maxResults <= 0) return emptyList()
        val key = normalizePrefixKey(prefix)
        if (key.isEmpty()) return emptyList()
        val logProbs = prefixLogProbCache[key] ?: return emptyList()

        val lowerPref = wordPrefix.lowercase()
        val bucket = tokenizer.leadingSpaceTokenIdsStartingWith(lowerPref[0])
        if (bucket.isEmpty()) return emptyList()

        val topK = (maxResults * 3).coerceAtMost(24)
        val topIds = IntArray(topK) { -1 }
        val topVals = FloatArray(topK) { Float.NEGATIVE_INFINITY }

        for (id in bucket) {
            if (id !in logProbs.indices) continue
            val lp = logProbs[id]
            if (lp <= topVals[topK - 1]) continue
            val decoded = tokenizer.decodedLeadingSpaceWord(id) ?: continue
            if (decoded.length <= lowerPref.length || !decoded.lowercase().startsWith(lowerPref)) continue
            var pos = topK - 1
            topIds[pos] = id
            topVals[pos] = lp
            while (pos > 0 && topVals[pos] > topVals[pos - 1]) {
                val tv = topVals[pos - 1]; topVals[pos - 1] = topVals[pos]; topVals[pos] = tv
                val ti = topIds[pos - 1]; topIds[pos - 1] = topIds[pos]; topIds[pos] = ti
                pos--
            }
        }

        val out = ArrayList<Pair<String, Double>>(maxResults)
        val seenLower = HashSet<String>(maxResults * 2)
        for (i in 0 until topK) {
            val id = topIds[i]
            if (id < 0) break
            val rawWord = tokenizer.decodedLeadingSpaceWord(id) ?: continue
            if (!frequency.isEmpty) {
                if (!frequency.isKnown(rawWord) ||
                    frequency.isColloquial(rawWord) ||
                    frequency.isRareNoiseToken(rawWord)
                ) {
                    continue
                }
            }
            val canonical = if (!frequency.isEmpty) frequency.preferredCase(rawWord) else rawWord
            if (seenLower.add(canonical.lowercase())) {
                out.add(canonical to topVals[i].toDouble())
                if (out.size >= maxResults) break
            }
        }
        return out
    }

    @Synchronized
    private fun computeAndCacheNextLogProbs(trimmedPrefix: String): FloatArray? {
        prefixLogProbCache[trimmedPrefix]?.let { return it }
        val tokens = tokenizer.encode(trimmedPrefix, maxSeqLen)
        if (tokens.isEmpty()) return null
        val lastPos = (tokens.size - 1).coerceIn(0, maxSeqLen - 1)
        for (i in 0 until maxSeqLen) {
            singleBuffer[i] = if (i < tokens.size) tokens[i] else padId
        }
        val shape = longArrayOf(1L, maxSeqLen.toLong())
        val logProbs = runCatching {
            OnnxTensor.createTensor(env, LongBuffer.wrap(singleBuffer), shape).use { inputTensor ->
                session.run(mapOf(inputName to inputTensor)).use { result ->
                    val outTensor = result[0] as? OnnxTensor ?: return@use null
                    val outShape = outTensor.info.shape
                    if (outShape.size != 3) return@use null
                    val vocabSize = outShape[2].toInt()
                    val fb = outTensor.floatBuffer
                    val rowOffset = lastPos * vocabSize
                    var maxVal = Float.NEGATIVE_INFINITY
                    for (j in 0 until vocabSize) {
                        val v = fb.get(rowOffset + j)
                        if (v > maxVal) maxVal = v
                    }
                    var sumExp = 0.0
                    for (j in 0 until vocabSize) {
                        sumExp += exp((fb.get(rowOffset + j) - maxVal).toDouble())
                    }
                    val logZ = ln(sumExp).toFloat()
                    FloatArray(vocabSize) { j -> (fb.get(rowOffset + j) - maxVal) - logZ }
                }
            }
        }.getOrNull() ?: return null

        prefixLogProbCache[trimmedPrefix] = logProbs
        return logProbs
    }

    @Synchronized
    override fun scoreClause(text: String): Double? {
        val tokens = tokenizer.encode(text, maxSeqLen)
        if (tokens.size < 2) return null
        return runSingle(tokens, startPos = 0)
    }

    @Synchronized
    override fun scoreCandidates(prefix: String, candidates: List<String>, suffix: String): List<Double?> {
        if (candidates.isEmpty()) return emptyList()

        // Fast path: when suffix is empty and all candidates are single BPE tokens,
        // 1 forward pass on `prefix` scores ALL candidates simultaneously AND populates the cache!
        if (suffix.isEmpty() && prefix.isNotBlank()) {
            val key = normalizePrefixKey(prefix)
            if (key.isNotEmpty()) {
                val pieceLists = candidates.map { tokenizer.encodeWordAfterSpace(it) }
                if (pieceLists.all { it.size == 1 }) {
                    val logProbs = prefixLogProbCache[key] ?: computeAndCacheNextLogProbs(key)
                    if (logProbs != null) {
                        return pieceLists.map { pieces ->
                            val id = pieces[0].toInt()
                            if (id in logProbs.indices) logProbs[id].toDouble() else null
                        }
                    }
                }
            }
        }

        val prefixLen = tokenizer.encode(prefix, maxSeqLen).size
        val encoded = ArrayList<List<Long>>(candidates.size)
        val startPositions = IntArray(candidates.size)
        val validIndices = ArrayList<Int>(candidates.size)
        val results = MutableList<Double?>(candidates.size) { null }

        for ((idx, cand) in candidates.withIndex()) {
            val tokens = tokenizer.encode("$prefix$cand$suffix", maxSeqLen)
            if (tokens.size >= 2) {
                encoded.add(tokens)
                val candStart = if (prefixLen in 1 until tokens.size) {
                    max(0, prefixLen - 1)
                } else {
                    0
                }
                startPositions[validIndices.size] = candStart
                validIndices.add(idx)
            }
        }
        if (encoded.isEmpty()) return results

        val scored = if (supportsDynamicBatch && encoded.size > 1) {
            runBatch(encoded, startPositions)
        } else {
            encoded.indices.map { i ->
                runSingle(encoded[i], startPositions[i])
            }
        }
        for (i in validIndices.indices) {
            results[validIndices[i]] = scored.getOrNull(i)
        }
        return results
    }

    private fun runSingle(tokens: List<Long>, startPos: Int): Double? {
        for (i in 0 until maxSeqLen) {
            singleBuffer[i] = if (i < tokens.size) tokens[i] else padId
        }
        val shape = longArrayOf(1L, maxSeqLen.toLong())
        return runCatching {
            OnnxTensor.createTensor(env, LongBuffer.wrap(singleBuffer), shape).use { inputTensor ->
                session.run(mapOf(inputName to inputTensor)).use { result ->
                    val outTensor = result[0] as? OnnxTensor ?: return@use null
                    val outShape = outTensor.info.shape
                    if (outShape.size != 3) return@use null
                    val seqDim = outShape[1].toInt()
                    val vocabSize = outShape[2].toInt()
                    scoreRowLogProbs(outTensor.floatBuffer, 0, seqDim, vocabSize, tokens, startPos)
                }
            }
        }.getOrNull()
    }

    private fun runBatch(batchTokens: List<List<Long>>, startPositions: IntArray): List<Double?> {
        val batchSize = batchTokens.size
        if (batchSize == 1) {
            return listOf(runSingle(batchTokens[0], startPositions[0]))
        }
        val flat = LongArray(batchSize * maxSeqLen) { padId }
        for (b in 0 until batchSize) {
            val toks = batchTokens[b]
            val base = b * maxSeqLen
            for (i in toks.indices) {
                flat[base + i] = toks[i]
            }
        }
        val shape = longArrayOf(batchSize.toLong(), maxSeqLen.toLong())
        return runCatching {
            OnnxTensor.createTensor(env, LongBuffer.wrap(flat), shape).use { inputTensor ->
                session.run(mapOf(inputName to inputTensor)).use { result ->
                    val outTensor = result[0] as? OnnxTensor ?: return@use List(batchSize) { null }
                    val outShape = outTensor.info.shape
                    if (outShape.size != 3 || outShape[0].toInt() != batchSize) {
                        return@use List(batchSize) { null }
                    }
                    val seqDim = outShape[1].toInt()
                    val vocabSize = outShape[2].toInt()
                    val buf = outTensor.floatBuffer
                    List(batchSize) { b ->
                        scoreRowLogProbs(buf, b, seqDim, vocabSize, batchTokens[b], startPositions[b])
                    }
                }
            }
        }.getOrElse { List(batchSize) { null } }
    }

    private fun scoreRowLogProbs(
        buf: java.nio.FloatBuffer,
        batchIdx: Int,
        seqDim: Int,
        vocabSize: Int,
        tokens: List<Long>,
        startPos: Int
    ): Double? {
        val batchBase = batchIdx * seqDim * vocabSize
        val endPos = min(tokens.size - 1, seqDim)
        var total = 0.0
        for (pos in startPos until endPos) {
            val target = tokens[pos + 1].toInt()
            if (target < 0 || target >= vocabSize) return null
            val rowOffset = batchBase + pos * vocabSize
            var maxVal = Float.NEGATIVE_INFINITY
            for (j in 0 until vocabSize) {
                val v = buf.get(rowOffset + j)
                if (v > maxVal) maxVal = v
            }
            var sumExp = 0.0
            for (j in 0 until vocabSize) {
                sumExp += exp((buf.get(rowOffset + j) - maxVal).toDouble())
            }
            total += (buf.get(rowOffset + target) - maxVal).toDouble() - ln(sumExp)
        }
        return total
    }

    @Synchronized
    override fun close() {
        prefixLogProbCache.clear()
        runCatching { session.close() }
    }

    companion object {
        private const val MAX_PREFIX_CACHE = 8

        fun tryLoad(
            modelFile: File,
            vocabFile: File,
            tokenizerJsonFile: File? = File(vocabFile.parentFile, "tokenizer.json"),
            maxSeqLen: Int = 32
        ): OnnxTypingLanguageModel? {
            if (!modelFile.isFile) return null
            val tokenizer = tokenizerJsonFile?.let { ByteLevelBpeTokenizer.fromTokenizerJsonFile(it) }
                ?: ByteLevelBpeTokenizer.fromVocabTsv(vocabFile)
                ?: return null
            return runCatching {
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val session = env.createSession(modelFile.absolutePath, opts)
                val inputName = session.inputNames.firstOrNull() ?: "input_ids"
                val inputShape = (session.inputInfo[inputName]?.info as? TensorInfo)?.shape
                val supportsDynamicBatch = inputShape != null && inputShape.size == 2 && inputShape[0] < 0L
                val resolvedSeqLen = if (inputShape != null && inputShape.size == 2 && inputShape[1] > 0L) {
                    inputShape[1].toInt()
                } else {
                    maxSeqLen
                }
                OnnxTypingLanguageModel(
                    env = env,
                    session = session,
                    inputName = inputName,
                    tokenizer = tokenizer,
                    maxSeqLen = resolvedSeqLen,
                    supportsDynamicBatch = supportsDynamicBatch
                )
            }.getOrNull()
        }
    }
}
