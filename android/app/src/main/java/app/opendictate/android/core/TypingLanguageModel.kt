package app.opendictate.android.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Pluggable sentence-context language model for forward re-ranking and
 * retroactive `t-1` repair. Returns null when unavailable so the keyboard
 * falls back cleanly to Wortschatz bigrams with zero lag.
 */
interface TypingLanguageModel {
    val isReady: Boolean
    fun scoreClause(text: String): Double?

    /**
     * Scores multiple candidate words sharing the same [prefix] and optional [suffix].
     * Implementations backed by dynamic-batch ONNX run all candidates in one batched pass.
     */
    fun scoreCandidates(prefix: String, candidates: List<String>, suffix: String = ""): List<Double?> =
        candidates.map { cand -> scoreClause("$prefix$cand$suffix") }
}

object NoOpTypingLanguageModel : TypingLanguageModel {
    override val isReady: Boolean = false
    override fun scoreClause(text: String): Double? = null
}

/**
 * Offline GPT-2 / HuggingFace ByteLevel BPE tokenizer matching `training/dach-typing-lm/prepare_data.py`.
 *
 * - When `tokenizer.json` is available, applies exact ranked BPE merges (`model.vocab` + `model.merges`).
 * - When only `vocab.tsv` is available on device, applies the exact same ByteLevel UTF-8 encoding
 *   followed by greedy longest-prefix subword matching so German compounds (`Krankenkasse`,
 *   `Einkaufsliste`, `Pull-Request`) and umlauts (`ä`, `ö`, `ü`, `ß`) are never dropped.
 */
class ByteLevelBpeTokenizer internal constructor(
    private val vocab: Map<String, Long>,
    private val mergeRanks: Map<Pair<String, String>, Int>
) {
    private val maxTokenChars: Int = vocab.keys.maxOfOrNull { it.length }?.coerceAtLeast(1) ?: 1
    private val chunkCache = ConcurrentHashMap<String, LongArray>()

    val vocabSize: Int get() = vocab.size
    val hasMerges: Boolean get() = mergeRanks.isNotEmpty()
    val padId: Long get() = vocab["<|pad|>"] ?: 1L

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

        // Fast path: whole chunk is already a single vocabulary token (very common for frequent words).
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
                // Guarantee every UTF-8 byte falls back to single-byte alphabet tokens if present.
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
                // Unknown single byte symbol — advance by one character so we never loop.
                pieces.add(byteEncoded.substring(pos, pos + 1))
                pos++
            }
        }
        return pieces
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 2048

        // GPT-2 / HuggingFace ByteLevel pre-tokenization pattern (Unicode letters & numbers + punctuation + spaces).
        private val PRE_TOKENIZE_RE = Regex(
            "(?:'s|'t|'re|'ve|'m|'ll|'d)| ?\\p{L}+| ?\\p{N}+| ?[^\\s\\p{L}\\p{N}]+|\\s+(?!\\S)|\\s+"
        )

        // Exact GPT-2 byte (0..255) -> printable Unicode character table (space 0x20 -> 'Ġ' \u0120).
        internal val BYTE_TO_CHAR: CharArray = buildByteToCharTable()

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

/**
 * Lightweight, dependency-free scanner that extracts `model.vocab` and `model.merges`
 * from HuggingFace `tokenizer.json` without relying on Android's stubbed `org.json` in JVM tests.
 * Supports both legacy `"a b"` merge strings and `tokenizers >= 0.20` `["a", "b"]` merge pairs.
 */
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
 * Loads our exported `opendictate_typing_lm_int8.onnx` (trained on the 4x DGX Spark ring)
 * together with `tokenizer.json` (preferred) or `vocab.tsv` once installed in app-private storage.
 * Never makes network requests and never runs on password/OTP/card fields.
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
    private val padId: Long = tokenizer.padId
    private val singleBuffer = LongArray(maxSeqLen)

    @Synchronized
    override fun scoreClause(text: String): Double? {
        val tokens = tokenizer.encode(text, maxSeqLen)
        if (tokens.size < 2) return null
        val startPos = max(0, tokens.size - 4)
        return runBatch(listOf(tokens), intArrayOf(startPos)).firstOrNull()
    }

    @Synchronized
    override fun scoreCandidates(prefix: String, candidates: List<String>, suffix: String): List<Double?> {
        if (candidates.isEmpty()) return emptyList()
        val prefixLen = tokenizer.encode(prefix, maxSeqLen).size
        val encoded = ArrayList<List<Long>>(candidates.size)
        val startPositions = IntArray(candidates.size)
        val validIndices = ArrayList<Int>(candidates.size)
        val results = MutableList<Double?>(candidates.size) { null }

        for ((idx, cand) in candidates.withIndex()) {
            val tokens = tokenizer.encode("$prefix$cand$suffix", maxSeqLen)
            if (tokens.size >= 2) {
                encoded.add(tokens)
                // Score every subword token of the candidate (+ optional suffix), never the unchanged prefix.
                val candStart = if (prefixLen in 1 until tokens.size) {
                    max(0, prefixLen - 1)
                } else {
                    max(0, tokens.size - 4)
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
        runCatching { session.close() }
    }

    companion object {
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
