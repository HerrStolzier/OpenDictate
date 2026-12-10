package app.opendictate.android.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.LongBuffer
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/**
 * Pluggable sentence-context language model for forward re-ranking and
 * retroactive `t-1` repair. Returns null when unavailable so the keyboard
 * falls back cleanly to Wortschatz bigrams with zero lag.
 */
interface TypingLanguageModel {
    val isReady: Boolean
    fun scoreClause(text: String): Double?
}

object NoOpTypingLanguageModel : TypingLanguageModel {
    override val isReady: Boolean = false
    override fun scoreClause(text: String): Double? = null
}

/**
 * Loads our exported `opendictate_typing_lm_int8.onnx` (trained on the 4x DGX Spark ring)
 * together with a simple word/subword ID map once installed in app-private storage.
 * Never makes network requests and never runs on password/OTP/card fields.
 */
class OnnxTypingLanguageModel private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val tokenToId: Map<String, Long>,
    private val maxSeqLen: Int,
    private val padId: Long
) : TypingLanguageModel, AutoCloseable {

    override val isReady: Boolean = true

    @Synchronized
    override fun scoreClause(text: String): Double? {
        val tokens = encodeSimple(text)
        if (tokens.size < 2) return null
        val padded = LongArray(maxSeqLen) { idx -> if (idx < tokens.size) tokens[idx] else padId }
        val shape = longArrayOf(1L, maxSeqLen.toLong())
        return runCatching {
            OnnxTensor.createTensor(env, LongBuffer.wrap(padded), shape).use { inputTensor ->
                session.run(mapOf(inputName to inputTensor)).use { result ->
                    val outTensor = result[0] as? OnnxTensor ?: return@use null
                    val outShape = outTensor.info.shape
                    if (outShape.size != 3) return@use null
                    val vocabSize = outShape[2].toInt()
                    val buf = outTensor.floatBuffer
                    // Only compute softmax over the last 2 predicted token positions (the candidate
                    // word + immediate transition) instead of the entire unchanged prefix: 8-15x faster.
                    val startPos = max(0, tokens.size - 3)
                    var total = 0.0
                    for (pos in startPos until tokens.size - 1) {
                        val target = tokens[pos + 1].toInt()
                        if (target < 0 || target >= vocabSize) return@use null
                        val rowOffset = pos * vocabSize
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
                    total
                }
            }
        }.getOrNull()
    }

    private fun encodeSimple(text: String): List<Long> {
        val ids = ArrayList<Long>()
        val parts = text.trim().split(WHITESPACE_RE)
        val tail = if (parts.size > maxSeqLen) parts.subList(parts.size - maxSeqLen, parts.size) else parts
        for ((idx, part) in tail.withIndex()) {
            val withSpace = if (idx == 0) part else "\u0120$part"
            val id = tokenToId[withSpace] ?: tokenToId[part] ?: tokenToId[part.lowercase()] ?: continue
            ids.add(id)
            if (ids.size >= maxSeqLen) break
        }
        return ids
    }

    @Synchronized
    override fun close() {
        runCatching { session.close() }
    }

    companion object {
        private val WHITESPACE_RE = Regex("\\s+")

        fun tryLoad(modelFile: File, vocabFile: File, maxSeqLen: Int = 32): OnnxTypingLanguageModel? {
            if (!modelFile.isFile || !vocabFile.isFile) return null
            return runCatching {
                val vocab = HashMap<String, Long>()
                vocabFile.forEachLine(Charsets.UTF_8) { line ->
                    val tab = line.indexOf('\t')
                    if (tab > 0) {
                        val tok = line.substring(0, tab)
                        val id = line.substring(tab + 1).toLongOrNull()
                        if (id != null) vocab[tok] = id
                    }
                }
                if (vocab.isEmpty()) return null
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                }
                val session = env.createSession(modelFile.absolutePath, opts)
                val inputName = session.inputNames.firstOrNull() ?: "input_ids"
                val padId = vocab["<|pad|>"] ?: 1L
                OnnxTypingLanguageModel(env, session, inputName, vocab, maxSeqLen, padId)
            }.getOrNull()
        }
    }
}
