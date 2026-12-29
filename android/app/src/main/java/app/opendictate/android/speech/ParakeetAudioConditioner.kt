package app.opendictate.android.speech

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Studio-grade offline audio conditioning for NVIDIA Parakeet TDT 0.6B v3 on Android,
 * bringing 1:1 signal-processing parity with OpenDictate Linux (`linux/src/local_engine.rs`
 * and `linux/src/record.rs`):
 *
 * 1. **48 kHz -> 16 kHz Blackman-Windowed Sinc Anti-Aliasing Filter** ([StreamingDecimator48To16k],
 *    [resampleTo16k]): preserves crisp 4–7.2 kHz German sibilants & consonant endings
 *    (`s/ß/sch/ch/t/d/n/m`) while preventing Android/Pixel's muffled 16 kHz HAL resampler quirk.
 * 2. **Adaptive 20th-Percentile Noise-Floor Outer Silence Trimming** ([trimOuterSilence]):
 *    crops dead air before/after speaking down to 250 ms padding so `nemo128.onnx`'s
 *    `per_feature` mean/variance normalizer is never skewed by pre/post tap silence.
 * 3. **DC-Offset Removal + Adaptive `-20 dBFS` Speech Gain + `tanh` Soft-Knee Limiter**
 *    ([preparePcmForParakeet]): lifts quiet chest-distance phone speech cleanly into Parakeet's
 *    training distribution without amplifying constant room hum above `-38 dBFS` or clipping peaks.
 * 4. **25s Full-Sentence Single-Pass / 22s Adaptive-Floor Valley Chunker** ([splitPcmOnPauses]):
 *    keeps normal sentences & paragraphs intact in one bidirectional FastConformer pass.
 */
object ParakeetAudioConditioner {

    const val TARGET_SAMPLE_RATE = 16_000
    const val NATIVE_CAPTURE_RATE = 48_000

    const val MAX_SINGLE_PASS_SAMPLES = TARGET_SAMPLE_RATE * 25 // 25.0 s single-pass Conformer window
    private const val PAUSE_WINDOW_SAMPLES = TARGET_SAMPLE_RATE / 20 // 50 ms (800 samples)
    private const val BASE_PAUSE_THRESHOLD_DB = -45.0f
    private const val ADAPTIVE_FLOOR_MIN_DB = -58.0f
    private const val ADAPTIVE_MIN_DYNAMIC_RANGE_DB = 10.0f
    private const val ADAPTIVE_FLOOR_HEADROOM_DB = 8.0f

    private const val TRIM_PADDING_SAMPLES = TARGET_SAMPLE_RATE / 4 // 250 ms (4,000 samples)
    private const val MIN_TRIM_SAVING_SAMPLES = TARGET_SAMPLE_RATE * 35 / 100 // 350 ms

    private const val MIN_CHUNK_SAMPLES = TARGET_SAMPLE_RATE * 8 // 8.0 s minimum before pause split
    private const val PAUSE_SILENCE_SAMPLES = TARGET_SAMPLE_RATE * 90 / 100 // 0.90 s pause
    private const val MAX_CHUNK_SAMPLES = TARGET_SAMPLE_RATE * 22 // 22.0 s max chunk
    private const val VALLEY_SEARCH_SAMPLES = TARGET_SAMPLE_RATE * 3 // 3.0 s valley scan
    private const val HARD_CUT_OVERLAP_SAMPLES = TARGET_SAMPLE_RATE / 4 // 250 ms overlap
    private const val TAIL_PADDING_SAMPLES = TARGET_SAMPLE_RATE * 30 / 100 // 300 ms tail pad
    private const val MIN_FINAL_CHUNK_SAMPLES = TARGET_SAMPLE_RATE * 15 / 100 // 150 ms

    private const val GAIN_TRIGGER_RMS_DB = -24.0f
    private const val GAIN_TARGET_RMS_DB = -20.0f
    private const val GAIN_MAX_FLOOR_AFTER_DB = -38.0f
    private const val GAIN_MAX_FACTOR = 16.0f // +24 dB cap

    /**
     * Precomputed 53-tap Blackman-windowed sinc FIR kernel for exact 3:1 decimation
     * (`48,000 Hz -> 16,000 Hz`, cutoff `0.90 / 3.0` = `7,200 Hz` = 90% of target Nyquist).
     */
    private val DECIMATE_3X_TAPS: FloatArray = buildBlackmanSincKernel(ratio = 3.0, halfLobes = 8.0)

    private fun buildBlackmanSincKernel(ratio: Double, halfLobes: Double): FloatArray {
        val cutoff = 0.90 / ratio
        val halfWidth = ceil(halfLobes / cutoff).toInt() // 27 -> 55 taps total
        val taps = FloatArray(2 * halfWidth + 1)
        var sum = 0.0
        for (k in -halfWidth..halfWidth) {
            val d = k.toDouble()
            val u = d / halfWidth.toDouble()
            val w = if (abs(u) >= 1.0) {
                0.0
            } else {
                val win = 0.42 + 0.50 * cos(PI * u) + 0.08 * cos(2.0 * PI * u)
                val x = PI * cutoff * d
                val sinc = if (abs(x) < 1e-12) 1.0 else sin(x) / x
                win * sinc
            }
            taps[k + halfWidth] = w.toFloat()
            sum += w
        }
        if (sum > 1e-12) {
            for (i in taps.indices) {
                taps[i] = (taps[i] / sum).toFloat()
            }
        }
        return taps
    }

    /**
     * Zero-seam streaming 3:1 (`48 kHz -> 16 kHz`) Blackman-sinc decimator for real-time
     * `AudioRecord` PCM16 chunks. Preserves FIR delay-line history and decimation phase across calls.
     */
    class StreamingDecimator48To16k {
        private val taps = DECIMATE_3X_TAPS
        private val tapLen = taps.size
        private val history = FloatArray(tapLen - 1)
        private var phase = 0 // 0, 1, or 2 steps until next 3:1 output sample

        fun processPcm16LeToPcm16Le(inBytes: ByteArray, byteLen: Int): ByteArray {
            val nIn = (byteLen.coerceIn(0, inBytes.size)) / 2
            if (nIn == 0) return ByteArray(0)

            val work = FloatArray(history.size + nIn)
            System.arraycopy(history, 0, work, 0, history.size)
            for (i in 0 until nIn) {
                val lo = inBytes[i * 2].toInt() and 0xFF
                val hi = inBytes[i * 2 + 1].toInt() shl 8
                work[history.size + i] = ((hi or lo).toShort()).toFloat() / 32768.0f
            }

            val maxOut = (nIn - phase + 2).coerceAtLeast(0) / 3
            val outBytes = ByteArray(maxOut * 2)
            var outIdx = 0
            var idx = phase
            while (idx < nIn) {
                // Convolve taps[0..tapLen-1] ending at work[history.size + idx]
                var acc = 0.0f
                val base = idx
                for (t in 0 until tapLen) {
                    acc += work[base + t] * taps[t]
                }
                val pcm16 = (acc * 32767.0f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                outBytes[outIdx++] = (pcm16 and 0xFF).toByte()
                outBytes[outIdx++] = ((pcm16 ushr 8) and 0xFF).toByte()
                idx += 3
            }
            phase = idx - nIn

            // Save last `tapLen - 1` samples into history for the next chunk
            System.arraycopy(work, nIn, history, 0, history.size)
            return if (outIdx == outBytes.size) outBytes else outBytes.copyOf(outIdx)
        }
    }

    /**
     * Arbitrary-rate high-precision Blackman-windowed sinc resampler to `16 kHz` mono
     * (1:1 port of Linux `local_engine.rs::resample_to_16k`).
     */
    fun resampleTo16k(mono: FloatArray, srcRate: Int): FloatArray {
        if (mono.isEmpty() || srcRate <= 0) return FloatArray(0)
        if (srcRate == TARGET_SAMPLE_RATE) return mono

        val ratio = srcRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val outLen = max(1, (mono.size.toDouble() / ratio).roundToInt())
        val out = FloatArray(outLen)

        if (ratio > 1.0) {
            val halfLobes = 8.0
            val cutoff = 0.90 / ratio
            val halfWidthF = ceil(halfLobes / cutoff)
            val halfWidth = halfWidthF.toInt()
            val lastIdx = mono.size - 1

            for (i in 0 until outLen) {
                val center = (i.toDouble() + 0.5) * ratio - 0.5
                val lo = max(0, floor(center).toInt() - halfWidth)
                val hi = min(lastIdx, ceil(center).toInt() + halfWidth)
                var acc = 0.0
                var wSum = 0.0
                for (k in lo..hi) {
                    val d = k.toDouble() - center
                    val u = d / halfWidthF
                    if (abs(u) >= 1.0) continue
                    val win = 0.42 + 0.50 * cos(PI * u) + 0.08 * cos(2.0 * PI * u)
                    val x = PI * cutoff * d
                    val sinc = if (abs(x) < 1e-12) 1.0 else sin(x) / x
                    val w = win * sinc
                    acc += mono[k].toDouble() * w
                    wSum += w
                }
                out[i] = if (wSum > 1e-12) {
                    (acc / wSum).toFloat()
                } else {
                    mono[center.roundToInt().coerceIn(0, lastIdx)]
                }
            }
        } else {
            val lastIdx = mono.size - 1
            for (i in 0 until outLen) {
                val pos = i.toDouble() * ratio
                val idx = floor(pos).toInt()
                val frac = (pos - idx.toDouble()).toFloat()
                val a = mono[min(idx, lastIdx)]
                val b = mono[min(idx + 1, lastIdx)]
                out[i] = a + (b - a) * frac
            }
        }
        return out
    }

    /**
     * Decodes a standard RIFF/WAVE byte array (16/24/32-bit PCM or 32-bit IEEE float,
     * mono or multi-channel, any sample rate) into `16 kHz` mono float32 in `[-1.0, 1.0]`.
     */
    fun decodeWavBytesTo16kMono(raw: ByteArray): FloatArray {
        if (raw.size <= 44) return FloatArray(0)
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        if (raw[0] != 'R'.code.toByte() || raw[1] != 'I'.code.toByte() ||
            raw[2] != 'F'.code.toByte() || raw[3] != 'F'.code.toByte()
        ) {
            return FloatArray(0)
        }

        var audioFormat = 1
        var channels = 1
        var sampleRate = TARGET_SAMPLE_RATE
        var bitsPerSample = 16
        var dataOffset = -1
        var dataBytes = 0

        var pos = 12
        while (pos + 8 <= raw.size) {
            val c0 = raw[pos].toInt().toChar()
            val c1 = raw[pos + 1].toInt().toChar()
            val c2 = raw[pos + 2].toInt().toChar()
            val c3 = raw[pos + 3].toInt().toChar()
            val chunkId = "$c0$c1$c2$c3"
            val chunkSize = bb.getInt(pos + 4).coerceAtLeast(0)
            val bodyStart = pos + 8
            if (chunkId == "fmt " && bodyStart + 16 <= raw.size) {
                audioFormat = bb.getShort(bodyStart).toInt() and 0xFFFF
                channels = (bb.getShort(bodyStart + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                sampleRate = bb.getInt(bodyStart + 4).coerceAtLeast(1)
                bitsPerSample = (bb.getShort(bodyStart + 14).toInt() and 0xFFFF).coerceAtLeast(8)
            } else if (chunkId == "data") {
                dataOffset = bodyStart
                dataBytes = min(chunkSize, raw.size - bodyStart)
                break
            }
            pos = bodyStart + chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0) {
            dataOffset = 44
            dataBytes = raw.size - 44
        }
        if (dataBytes <= 0) return FloatArray(0)

        val bytesPerSample = (bitsPerSample / 8).coerceAtLeast(1)
        val frameBytes = bytesPerSample * channels
        val frames = dataBytes / frameBytes
        if (frames <= 0) return FloatArray(0)

        val mono = FloatArray(frames)
        val invCh = 1.0f / channels.toFloat()

        for (f in 0 until frames) {
            var sum = 0.0f
            val fBase = dataOffset + f * frameBytes
            for (ch in 0 until channels) {
                val sOff = fBase + ch * bytesPerSample
                val v = when {
                    audioFormat == 3 && bitsPerSample == 32 -> bb.getFloat(sOff)
                    audioFormat == 1 && bitsPerSample == 16 -> bb.getShort(sOff).toFloat() / 32768.0f
                    audioFormat == 1 && bitsPerSample == 24 -> {
                        val b0 = raw[sOff].toInt() and 0xFF
                        val b1 = raw[sOff + 1].toInt() and 0xFF
                        val b2 = raw[sOff + 2].toInt() // sign-extended!
                        val s24 = (b2 shl 16) or (b1 shl 8) or b0
                        s24.toFloat() / 8_388_608.0f
                    }
                    audioFormat == 1 && bitsPerSample == 32 -> bb.getInt(sOff).toFloat() / 2_147_483_648.0f
                    else -> 0.0f
                }
                sum += v
            }
            mono[f] = (sum * invCh).coerceIn(-1.0f, 1.0f)
        }

        return if (sampleRate == TARGET_SAMPLE_RATE) mono else resampleTo16k(mono, sampleRate)
    }

    internal fun windowDb(samples: FloatArray, start: Int, endExclusive: Int): Float {
        val len = endExclusive - start
        if (len <= 0) return -160.0f
        var sumSq = 0.0
        for (i in start until endExclusive) {
            val s = samples[i].toDouble()
            sumSq += s * s
        }
        val rms = sqrt(sumSq / len.toDouble()).toFloat()
        return 20.0f * log10(max(rms, 1e-7f))
    }

    internal fun softLimit(x: Float): Float {
        val knee = 0.85f
        val headroom = 0.14f
        val a = abs(x)
        if (a <= knee) return x
        val sign = if (x >= 0f) 1f else -1f
        return sign * (knee + headroom * tanh((a - knee) / headroom))
    }

    /**
     * Crops dead air before the first syllable and after the final syllable down to `250 ms`
     * using an adaptive 20th-percentile noise floor (matching Linux `record.rs`), preventing
     * untrimmed tap silence from distorting NeMo's `per_feature` mel-spectrogram normalization.
     */
    fun trimOuterSilence(pcm16k: FloatArray): FloatArray {
        if (pcm16k.size < PAUSE_WINDOW_SAMPLES * 4) return pcm16k
        val nWin = (pcm16k.size + PAUSE_WINDOW_SAMPLES - 1) / PAUSE_WINDOW_SAMPLES
        val winStarts = IntArray(nWin)
        val winEnds = IntArray(nWin)
        val winDbs = FloatArray(nWin)
        var pos = 0
        for (w in 0 until nWin) {
            val next = min(pos + PAUSE_WINDOW_SAMPLES, pcm16k.size)
            winStarts[w] = pos
            winEnds[w] = next
            winDbs[w] = windowDb(pcm16k, pos, next)
            pos = next
        }

        val sorted = winDbs.copyOf().apply { sort() }
        val peakDb = sorted.last()
        val floorDb = sorted[sorted.size / 5] // 20th percentile
        val thresholdDb = if (peakDb >= ADAPTIVE_FLOOR_MIN_DB && (peakDb - floorDb) >= ADAPTIVE_MIN_DYNAMIC_RANGE_DB) {
            min(BASE_PAUSE_THRESHOLD_DB, max(ADAPTIVE_FLOOR_MIN_DB, floorDb + ADAPTIVE_FLOOR_HEADROOM_DB))
        } else {
            BASE_PAUSE_THRESHOLD_DB
        }

        var firstSpeech = -1
        var lastSpeech = -1
        for (w in 0 until nWin) {
            if (winDbs[w] >= thresholdDb) {
                if (firstSpeech < 0) firstSpeech = winStarts[w]
                lastSpeech = winEnds[w]
            }
        }
        if (firstSpeech < 0 || lastSpeech <= firstSpeech) return pcm16k

        val trimStart = max(0, firstSpeech - TRIM_PADDING_SAMPLES)
        val trimEnd = min(pcm16k.size, lastSpeech + TRIM_PADDING_SAMPLES)
        val saved = pcm16k.size - (trimEnd - trimStart)
        if (saved < MIN_TRIM_SAVING_SAMPLES || trimEnd - trimStart < PAUSE_WINDOW_SAMPLES * 3) {
            return pcm16k
        }
        return pcm16k.copyOfRange(trimStart, trimEnd)
    }

    /**
     * Removes DC offset, optionally trims outer dead air, and gently lifts quiet speech
     * toward Parakeet's `-20 dBFS` nominal RMS level without amplifying constant background
     * hum above `-38 dBFS` or clipping peaks (1:1 port of Linux `prepare_pcm_for_parakeet`).
     */
    fun preparePcmForParakeet(pcm16k: FloatArray, trimSilence: Boolean = true): FloatArray {
        if (pcm16k.isEmpty()) return FloatArray(0)

        var sum = 0.0
        for (s in pcm16k) sum += s.toDouble()
        val mean = (sum / pcm16k.size.toDouble()).toFloat()
        val dcRemoved = FloatArray(pcm16k.size) { i -> pcm16k[i] - mean }

        val working = if (trimSilence) trimOuterSilence(dcRemoved) else dcRemoved
        if (working.isEmpty()) return working

        val nWin = (working.size + PAUSE_WINDOW_SAMPLES - 1) / PAUSE_WINDOW_SAMPLES
        val dbs = FloatArray(nWin)
        var pos = 0
        for (w in 0 until nWin) {
            val next = min(pos + PAUSE_WINDOW_SAMPLES, working.size)
            dbs[w] = windowDb(working, pos, next)
            pos = next
        }
        dbs.sort()
        val floorDb = dbs[dbs.size / 20] // 5th percentile room noise floor
        val speechDb = dbs[((dbs.size - 1) * 95) / 100] // 95th percentile active speech RMS

        if (speechDb >= ADAPTIVE_FLOOR_MIN_DB &&
            speechDb < GAIN_TRIGGER_RMS_DB &&
            (speechDb - floorDb) >= ADAPTIVE_MIN_DYNAMIC_RANGE_DB
        ) {
            val desiredDb = GAIN_TARGET_RMS_DB - speechDb
            val maxFloorBoostDb = max(0.0f, GAIN_MAX_FLOOR_AFTER_DB - floorDb)
            val gainDb = min(desiredDb, maxFloorBoostDb)
            if (gainDb > 0.5f) {
                val gain = min(GAIN_MAX_FACTOR, 10.0f.pow(gainDb / 20.0f))
                for (i in working.indices) {
                    working[i] = softLimit(working[i] * gain)
                }
            }
        }
        return working
    }

    private fun effectivePauseThresholdDb(peakDb: Float, floorDb: Float): Float {
        return if (peakDb >= ADAPTIVE_FLOOR_MIN_DB && (peakDb - floorDb) >= ADAPTIVE_MIN_DYNAMIC_RANGE_DB) {
            val adaptive = max(ADAPTIVE_FLOOR_MIN_DB, max(peakDb - 12.0f, floorDb + ADAPTIVE_FLOOR_HEADROOM_DB))
            min(BASE_PAUSE_THRESHOLD_DB, adaptive)
        } else {
            BASE_PAUSE_THRESHOLD_DB
        }
    }

    /**
     * Keeps any `<= 25 s` utterance as a single unbroken Conformer pass; splits `> 25 s`
     * recordings on `>= 0.90 s` natural speech pauses after `>= 8.0 s` speech (capped at `22 s`
     * in the quietest `50 ms` valley of the last `3 s` with `250 ms` overlap).
     */
    fun splitPcmOnPauses(pcm16k: FloatArray): List<FloatArray> {
        if (pcm16k.isEmpty()) return emptyList()
        if (pcm16k.size <= MAX_SINGLE_PASS_SAMPLES) return listOf(pcm16k)

        val nWin = (pcm16k.size + PAUSE_WINDOW_SAMPLES - 1) / PAUSE_WINDOW_SAMPLES
        val winStarts = IntArray(nWin)
        val winEnds = IntArray(nWin)
        val winDbs = FloatArray(nWin)
        var pos = 0
        for (w in 0 until nWin) {
            val next = min(pos + PAUSE_WINDOW_SAMPLES, pcm16k.size)
            winStarts[w] = pos
            winEnds[w] = next
            winDbs[w] = windowDb(pcm16k, pos, next)
            pos = next
        }

        val sorted = winDbs.copyOf().apply { sort() }
        val peakDb = sorted.last()
        val floorDb = sorted[sorted.size / 20]
        val thresholdDb = effectivePauseThresholdDb(peakDb, floorDb)

        val spans = ArrayList<IntRange>(4)
        var chunkStart = 0
        var chunkHasSpeech = false
        var silenceSinceSpeech = 0
        var lastSpeech = 0
        var i = 0

        while (i < nWin) {
            val wStart = winStarts[i]
            val wEnd = winEnds[i]
            val db = winDbs[i]
            val len = wEnd - wStart

            if (db >= thresholdDb) {
                if (!chunkHasSpeech) {
                    val leadIn = min(TAIL_PADDING_SAMPLES, (wStart - chunkStart).coerceAtLeast(0))
                    chunkStart = wStart - leadIn
                    chunkHasSpeech = true
                }
                silenceSinceSpeech = 0
                lastSpeech = wEnd
            } else if (chunkHasSpeech) {
                silenceSinceSpeech += len
            } else if (wEnd > TAIL_PADDING_SAMPLES) {
                chunkStart = max(chunkStart, wEnd - TAIL_PADDING_SAMPLES)
            }

            if (chunkHasSpeech) {
                val spanLen = wEnd - chunkStart
                if (spanLen >= MIN_CHUNK_SAMPLES && silenceSinceSpeech >= PAUSE_SILENCE_SAMPLES) {
                    val cut = min(wEnd, lastSpeech + TAIL_PADDING_SAMPLES)
                    if (cut > chunkStart) {
                        spans.add(chunkStart until cut)
                    }
                    chunkStart = cut
                    chunkHasSpeech = false
                    silenceSinceSpeech = 0
                } else if (spanLen >= MAX_CHUNK_SAMPLES) {
                    val minCutSample = chunkStart + MIN_CHUNK_SAMPLES
                    val searchStartSample = max(minCutSample, wEnd - VALLEY_SEARCH_SAMPLES)
                    val searchLo = min(i, searchStartSample / PAUSE_WINDOW_SAMPLES)
                    var bestIdx = i
                    var bestDb = winDbs[i]
                    for (cand in (i - 1) downTo searchLo) {
                        if (winDbs[cand] < bestDb - 0.5f) {
                            bestDb = winDbs[cand]
                            bestIdx = cand
                        }
                    }
                    val cut = winEnds[bestIdx]
                    spans.add(chunkStart until cut)
                    if (cut >= pcm16k.size) {
                        chunkHasSpeech = false
                        break
                    }
                    val nextStart = max(chunkStart + PAUSE_WINDOW_SAMPLES, cut - HARD_CUT_OVERLAP_SAMPLES)
                    chunkStart = nextStart
                    chunkHasSpeech = false
                    silenceSinceSpeech = 0
                    lastSpeech = nextStart
                    i = nextStart / PAUSE_WINDOW_SAMPLES
                    continue
                }
            }
            i++
        }

        if (chunkHasSpeech) {
            val end = min(pcm16k.size, lastSpeech + TAIL_PADDING_SAMPLES)
            val len = end - chunkStart
            if (len >= MIN_FINAL_CHUNK_SAMPLES || spans.isEmpty()) {
                spans.add(chunkStart until end)
            }
        }

        if (spans.isEmpty()) return listOf(pcm16k)
        return spans.map { r -> pcm16k.copyOfRange(r.first, r.last + 1) }
    }
}
