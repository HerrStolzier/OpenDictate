package app.opendictate.android.speech

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import app.opendictate.android.core.GermanNumberNormalizer
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer

/**
 * Local ONNX Runtime Parakeet TDT 0.6B v3 INT8 speech recognizer.
 * Tensor names and greedy TDT duration loop mirror OpenDictate's verified
 * Linux implementation (`linux/src/local_engine.rs`).
 */
class ParakeetOnnxEngine private constructor(
    private val env: OrtEnvironment,
    private val preprocessor: OrtSession,
    private val encoder: OrtSession,
    private val decoderJoint: OrtSession,
    private val vocab: Array<String>,
    private val blankIdx: Int,
    private val state1Shape: LongArray,
    private val state2Shape: LongArray
) : AutoCloseable {

    fun transcribeWav(wavFile: File): String {
        val pcm = AudioRecorder.readWavAsFloatPcm16k(wavFile)
        if (pcm.size < MIN_SAMPLES) {
            throw IOException("Aufnahme war zu kurz.")
        }
        val rawText = transcribePcm16k(pcm)
        return GermanNumberNormalizer.normalize(rawText.trim())
    }

    fun transcribePcm16k(pcm: FloatArray): String {
        val waveShape = longArrayOf(1L, pcm.size.toLong())
        val lenShape = longArrayOf(1L)
        val waveLen = longArrayOf(pcm.size.toLong())

        val (featData, featShape, featLen) = OnnxTensor.createTensor(env, FloatBuffer.wrap(pcm), waveShape).use { wTensor ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(waveLen), lenShape).use { lTensor ->
                preprocessor.run(
                    mapOf("waveforms" to wTensor, "waveforms_lens" to lTensor),
                    setOf("features", "features_lens")
                ).use { preOut ->
                    val fTensor = preOut[0] as OnnxTensor
                    val lOut = (preOut[1].value as LongArray)[0]
                    val fShape = fTensor.info.shape
                    val fb = fTensor.floatBuffer
                    val arr = FloatArray(fb.remaining())
                    fb.get(arr)
                    Triple(arr, fShape, lOut)
                }
            }
        }

        val (encData, encDim, totalFrames, validFrames) =
            OnnxTensor.createTensor(env, FloatBuffer.wrap(featData), featShape).use { fTensor ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(featLen)), lenShape).use { lTensor ->
                    encoder.run(
                        mapOf("audio_signal" to fTensor, "length" to lTensor),
                        setOf("outputs", "encoded_lengths")
                    ).use { encOut ->
                        val eTensor = encOut[0] as OnnxTensor
                        val eShape = eTensor.info.shape
                        val eLens = (encOut[1].value as LongArray)[0]
                        val fb = eTensor.floatBuffer
                        val arr = FloatArray(fb.remaining())
                        fb.get(arr)
                        val dim = eShape[1].toInt()
                        val frames = eShape[2].toInt()
                        val valid = eLens.coerceAtLeast(0L).toInt().coerceAtMost(frames)
                        Quad(arr, dim, frames, valid)
                    }
                }
            }

        val s1Elems = (state1Shape[0] * state1Shape[2]).toInt()
        val s2Elems = (state2Shape[0] * state2Shape[2]).toInt()
        var state1 = FloatArray(s1Elems)
        var state2 = FloatArray(s2Elems)
        val frameBuf = FloatArray(encDim)
        val encFrameShape = longArrayOf(1L, encDim.toLong(), 1L)
        val targetShape = longArrayOf(1L, 1L)
        val targetLen = intArrayOf(1)

        val vocabSize = vocab.size
        val tokens = ArrayList<Int>()
        var t = 0
        var emitted = 0

        while (t < validFrames) {
            for (d in 0 until encDim) {
                frameBuf[d] = encData[d * totalFrames + t]
            }
            val prevTok = if (tokens.isEmpty()) blankIdx else tokens.last()

            OnnxTensor.createTensor(env, FloatBuffer.wrap(frameBuf), encFrameShape).use { eFrame ->
                OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(prevTok)), targetShape).use { tTensor ->
                    OnnxTensor.createTensor(env, IntBuffer.wrap(targetLen), lenShape).use { tlTensor ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(state1), state1Shape).use { s1Tensor ->
                            OnnxTensor.createTensor(env, FloatBuffer.wrap(state2), state2Shape).use { s2Tensor ->
                                decoderJoint.run(
                                    mapOf(
                                        "encoder_outputs" to eFrame,
                                        "targets" to tTensor,
                                        "target_length" to tlTensor,
                                        "input_states_1" to s1Tensor,
                                        "input_states_2" to s2Tensor
                                    ),
                                    setOf("outputs", "output_states_1", "output_states_2")
                                ).use { decOut ->
                                    val outFb = (decOut[0] as OnnxTensor).floatBuffer
                                    val vec = FloatArray(outFb.remaining())
                                    outFb.get(vec)
                                    if (vec.size <= vocabSize) {
                                        throw IOException("Parakeet: ungültige TDT-Ausgabe")
                                    }
                                    val tok = argmax(vec, 0, vocabSize)
                                    val step = argmax(vec, vocabSize, vec.size) - vocabSize

                                    if (tok != blankIdx) {
                                        val ns1 = (decOut[1] as OnnxTensor).floatBuffer
                                        val ns2 = (decOut[2] as OnnxTensor).floatBuffer
                                        val next1 = FloatArray(ns1.remaining())
                                        val next2 = FloatArray(ns2.remaining())
                                        ns1.get(next1)
                                        ns2.get(next2)
                                        state1 = next1
                                        state2 = next2
                                        tokens.add(tok)
                                        emitted += 1
                                    }

                                    if (step > 0) {
                                        t += step
                                        emitted = 0
                                    } else if (tok == blankIdx || emitted >= MAX_TOKENS_PER_FRAME) {
                                        t += 1
                                        emitted = 0
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val sb = StringBuilder()
        for (id in tokens) {
            if (id in vocab.indices) sb.append(vocab[id])
        }
        return sb.toString().trimStart(' ')
    }

    override fun close() {
        runCatching { preprocessor.close() }
        runCatching { encoder.close() }
        runCatching { decoderJoint.close() }
    }

    private data class Quad(val data: FloatArray, val dim: Int, val totalFrames: Int, val validFrames: Int)

    companion object {
        private const val MIN_SAMPLES = 4_000 // 0.25s at 16 kHz
        private const val MAX_TOKENS_PER_FRAME = 10

        private fun argmax(values: FloatArray, start: Int, endExclusive: Int): Int {
            var bestIdx = start
            var bestVal = Float.NEGATIVE_INFINITY
            for (i in start until endExclusive) {
                if (values[i] > bestVal) {
                    bestVal = values[i]
                    bestIdx = i
                }
            }
            return bestIdx
        }

        fun load(speechDir: File): ParakeetOnnxEngine {
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
            }
            val pre = env.createSession(File(speechDir, "nemo128.onnx").absolutePath, opts)
            val enc = env.createSession(File(speechDir, "encoder-model.int8.onnx").absolutePath, opts)
            val dec = env.createSession(File(speechDir, "decoder_joint-model.int8.onnx").absolutePath, opts)

            val vocabFile = File(speechDir, "vocab.txt")
            val entries = ArrayList<Pair<Int, String>>()
            var blankIdx: Int? = null
            vocabFile.forEachLine(Charsets.UTF_8) { line ->
                if (line.isEmpty()) return@forEachLine
                val idx = line.lastIndexOf(' ')
                if (idx <= 0) return@forEachLine
                val piece = line.substring(0, idx)
                val id = line.substring(idx + 1).toIntOrNull() ?: return@forEachLine
                if (piece == "<blk>") blankIdx = id
                entries.add(id to piece.replace('\u2581', ' '))
            }
            val maxId = entries.maxOfOrNull { it.first } ?: 0
            val vocab = Array(maxId + 1) { "" }
            for ((id, piece) in entries) vocab[id] = piece
            val resolvedBlank = blankIdx ?: throw IOException("Blank-Token fehlt im Sprachmodell.")

            val s1Info = (dec.inputInfo["input_states_1"]?.info as? TensorInfo)
                ?: throw IOException("Parakeet: input_states_1 fehlt")
            val s2Info = (dec.inputInfo["input_states_2"]?.info as? TensorInfo)
                ?: throw IOException("Parakeet: input_states_2 fehlt")

            val s1Shape = longArrayOf(s1Info.shape[0].coerceAtLeast(1L), 1L, s1Info.shape[2].coerceAtLeast(1L))
            val s2Shape = longArrayOf(s2Info.shape[0].coerceAtLeast(1L), 1L, s2Info.shape[2].coerceAtLeast(1L))

            return ParakeetOnnxEngine(env, pre, enc, dec, vocab, resolvedBlank, s1Shape, s2Shape)
        }
    }
}
