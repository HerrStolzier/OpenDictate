package app.opendictate.android.core

import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure, memory-bounded streaming VAD chunk planner for 16 kHz mono PCM audio.
 *
 * Mirrors OpenDictate's Apple (`StreamingChunkPlanner.swift`) and Linux (`local_engine.rs`)
 * Phase-5 pause chunker:
 * - Splits on natural speech pauses (>= 0.55 s quiet after >= 3.0 s of buffered speech)
 *   so background Parakeet chunks stay inside the fast <= 15 s Conformer sweet spot.
 * - Enforces a hard 14.5 s cap by cutting at the quietest 20 ms valley in the last 1.5 s
 *   so continuous speech is never chopped arbitrarily mid-syllable and buffer memory stays
 *   bounded around ~1 MB.
 * - Drops pure leading/trailing silence without wasting inference calls.
 * - Joins chunk transcripts faithfully without rewriting or paraphrasing sentences.
 */
class StreamingChunkPlanner(
    val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    val minSpeechBeforeSplitSamples: Int = DEFAULT_MIN_SPEECH_BEFORE_SPLIT_SAMPLES,
    val silenceSplitSamples: Int = DEFAULT_SILENCE_SPLIT_SAMPLES,
    val maxChunkSamples: Int = DEFAULT_MAX_CHUNK_SAMPLES,
    val minTailSamples: Int = DEFAULT_MIN_TAIL_SAMPLES,
    val silenceRmsThreshold: Float = DEFAULT_SILENCE_RMS_THRESHOLD
) {
    private val frameSamples: Int = (sampleRate / 50).coerceAtLeast(1) // 20 ms frames (320 @ 16 kHz)
    private val preSpeechCapSamples: Int = (sampleRate / 2).coerceAtLeast(frameSamples) // 0.5 s pre-roll
    private val hardSplitSearchSamples: Int = (sampleRate * 3 / 2).coerceAtLeast(frameSamples) // 1.5 s valley scan

    // Bounded primitive buffer (~1 MB at 16 kHz / 14.5 s max).
    private var buffer = FloatArray(maxChunkSamples + sampleRate)
    private var buffered = 0

    // Incremental 20 ms RMS frame accumulator so silence detection is independent of caller read sizes.
    private var frameSumSq = 0.0
    private var frameCount = 0

    private var hasSpeech = false
    private var trailingSilenceSamples = 0

    // Carry byte for PCM16 LE streaming in case a caller passes an odd byte count.
    private var hasCarryByte = false
    private var carryByte: Byte = 0

    /** Current number of buffered samples waiting for a split or flush. */
    val bufferedSampleCount: Int get() = buffered

    /** Appends raw 16-bit little-endian mono PCM bytes and returns 0..N ready chunks. */
    fun appendPcm16Le(bytes: ByteArray, length: Int = bytes.size): List<FloatArray> {
        val safeLen = length.coerceIn(0, bytes.size)
        if (safeLen == 0) return emptyList()

        val totalBytes = safeLen + if (hasCarryByte) 1 else 0
        val sampleCount = totalBytes / 2
        if (sampleCount == 0) {
            carryByte = bytes[0]
            hasCarryByte = true
            return emptyList()
        }

        val samples = FloatArray(sampleCount)
        var inIdx = 0
        var outIdx = 0
        if (hasCarryByte) {
            val lo = carryByte.toInt() and 0xFF
            val hi = bytes[0].toInt() shl 8
            samples[outIdx++] = ((hi or lo).toShort()).toFloat() / 32768.0f
            inIdx = 1
            hasCarryByte = false
        }
        while (inIdx + 1 < safeLen) {
            val lo = bytes[inIdx].toInt() and 0xFF
            val hi = bytes[inIdx + 1].toInt() shl 8
            samples[outIdx++] = ((hi or lo).toShort()).toFloat() / 32768.0f
            inIdx += 2
        }
        if (inIdx < safeLen) {
            carryByte = bytes[inIdx]
            hasCarryByte = true
        }
        return appendSamples(samples)
    }

    /** Appends normalized float PCM samples in [-1, 1] and returns 0..N ready chunks. */
    fun appendSamples(samples: FloatArray, offset: Int = 0, length: Int = samples.size - offset): List<FloatArray> {
        val safeOffset = offset.coerceIn(0, samples.size)
        val safeLen = length.coerceIn(0, samples.size - safeOffset)
        if (safeLen == 0) return emptyList()

        val emitted = ArrayList<FloatArray>(2)
        var pos = safeOffset
        val end = safeOffset + safeLen

        while (pos < end) {
            // Process in frame-aligned steps so RMS VAD triggers accurately even on large input arrays.
            val needForFrame = frameSamples - frameCount
            val spaceBeforeCap = (maxChunkSamples - buffered).coerceAtLeast(1)
            val step = min(end - pos, min(needForFrame, spaceBeforeCap))

            ensureCapacity(buffered + step)
            System.arraycopy(samples, pos, buffer, buffered, step)
            for (i in pos until pos + step) {
                val v = samples[i].toDouble()
                frameSumSq += v * v
            }
            buffered += step
            frameCount += step
            pos += step

            if (frameCount >= frameSamples) {
                val rms = sqrt(frameSumSq / frameCount).toFloat()
                frameSumSq = 0.0
                frameCount = 0

                if (rms >= silenceRmsThreshold) {
                    hasSpeech = true
                    trailingSilenceSamples = 0
                } else if (hasSpeech) {
                    trailingSilenceSamples += frameSamples
                } else if (buffered > preSpeechCapSamples) {
                    // Keep only a short pre-roll before the user starts speaking.
                    trimFrontTo(preSpeechCapSamples)
                }

                // 1. Natural pause split after sufficient speech.
                if (hasSpeech &&
                    buffered >= minSpeechBeforeSplitSamples &&
                    trailingSilenceSamples >= silenceSplitSamples
                ) {
                    val keepLeadIn = (silenceSplitSamples / 2).coerceAtMost(buffered / 2)
                    val cutPoint = (buffered - keepLeadIn).coerceAtLeast(minTailSamples)
                    emitted.add(emitPrefix(cutPoint))
                    recomputeRemainderState()
                    continue
                }
            }

            // 2. Hard max-duration cap (14.5 s) keeps every chunk inside Parakeet's fast window.
            if (buffered >= maxChunkSamples) {
                if (!hasSpeech) {
                    trimFrontTo(preSpeechCapSamples)
                } else {
                    val cutPoint = findQuietestValleyCut(buffered)
                    emitted.add(emitPrefix(cutPoint))
                    recomputeRemainderState()
                }
            }
        }
        return emitted
    }

    /**
     * Flushes the final trailing audio when recording stops.
     * Returns `null` if no speech was buffered or the tail is shorter than [minTailSamples].
     */
    fun flush(): FloatArray? {
        if (!hasSpeech || buffered < minTailSamples) {
            reset()
            return null
        }
        val tail = buffer.copyOf(buffered)
        reset()
        return tail
    }

    /** Clears all buffered audio and VAD state. */
    fun reset() {
        buffered = 0
        frameSumSq = 0.0
        frameCount = 0
        hasSpeech = false
        trailingSilenceSamples = 0
        hasCarryByte = false
        carryByte = 0
    }

    private fun ensureCapacity(required: Int) {
        if (required <= buffer.size) return
        buffer = buffer.copyOf(maxOf(required, buffer.size + sampleRate))
    }

    private fun trimFrontTo(keepSamples: Int) {
        if (buffered <= keepSamples) return
        val drop = buffered - keepSamples
        System.arraycopy(buffer, drop, buffer, 0, keepSamples)
        buffered = keepSamples
    }

    private fun emitPrefix(cutPoint: Int): FloatArray {
        val safeCut = cutPoint.coerceIn(1, buffered)
        val chunk = buffer.copyOf(safeCut)
        val remaining = buffered - safeCut
        if (remaining > 0) {
            System.arraycopy(buffer, safeCut, buffer, 0, remaining)
        }
        buffered = remaining
        return chunk
    }

    private fun findQuietestValleyCut(total: Int): Int {
        val searchStart = (total - hardSplitSearchSamples).coerceAtLeast(minTailSamples)
        if (searchStart + frameSamples >= total) return total

        var bestCut = total
        var lowestRms = Float.POSITIVE_INFINITY
        var idx = searchStart
        while (idx + frameSamples <= total) {
            var sumSq = 0.0
            for (i in idx until idx + frameSamples) {
                val v = buffer[i].toDouble()
                sumSq += v * v
            }
            val rms = sqrt(sumSq / frameSamples).toFloat()
            if (rms < lowestRms) {
                lowestRms = rms
                bestCut = idx + frameSamples / 2
            }
            idx += frameSamples
        }
        return bestCut.coerceIn(minTailSamples, total)
    }

    private fun recomputeRemainderState() {
        frameSumSq = 0.0
        frameCount = 0
        hasSpeech = false
        trailingSilenceSamples = 0

        var idx = 0
        while (idx + frameSamples <= buffered) {
            var sumSq = 0.0
            for (i in idx until idx + frameSamples) {
                val v = buffer[i].toDouble()
                sumSq += v * v
            }
            val rms = sqrt(sumSq / frameSamples).toFloat()
            if (rms >= silenceRmsThreshold) {
                hasSpeech = true
                trailingSilenceSamples = 0
            } else if (hasSpeech) {
                trailingSilenceSamples += frameSamples
            }
            idx += frameSamples
        }
        for (i in idx until buffered) {
            val v = buffer[i].toDouble()
            frameSumSq += v * v
            frameCount++
        }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val DEFAULT_MIN_SPEECH_BEFORE_SPLIT_SAMPLES = 128_000 // 8.0 s — keeps normal sentences in one pass
        const val DEFAULT_SILENCE_SPLIT_SAMPLES = 14_400 // 0.90 s — avoids splitting on brief thinking/breath pauses
        const val DEFAULT_MAX_CHUNK_SAMPLES = 232_000 // 14.5 s
        const val DEFAULT_MIN_TAIL_SAMPLES = 4_000 // 0.25 s
        const val DEFAULT_SILENCE_RMS_THRESHOLD = 0.012f
        const val MAX_SINGLE_PASS_SAMPLES = 240_000 // 15.0 s

        /**
         * Splits a complete offline recording (> 15 s) along natural pauses into <= 14.5 s chunks.
         * Keeps shorter clips as a single chunk for zero overhead.
         */
        fun splitIntoChunks(
            pcm: FloatArray,
            sampleRate: Int = DEFAULT_SAMPLE_RATE,
            silenceRmsThreshold: Float = DEFAULT_SILENCE_RMS_THRESHOLD
        ): List<FloatArray> {
            if (pcm.size < DEFAULT_MIN_TAIL_SAMPLES) return emptyList()
            if (pcm.size <= MAX_SINGLE_PASS_SAMPLES) return listOf(pcm)

            val planner = StreamingChunkPlanner(
                sampleRate = sampleRate,
                silenceRmsThreshold = silenceRmsThreshold
            )
            val chunks = ArrayList<FloatArray>()
            val sliceSize = (sampleRate / 5).coerceAtLeast(320) // 200 ms slices
            var offset = 0
            while (offset < pcm.size) {
                val len = min(sliceSize, pcm.size - offset)
                chunks.addAll(planner.appendSamples(pcm, offset, len))
                offset += len
            }
            planner.flush()?.let { chunks.add(it) }
            if (chunks.isEmpty()) return listOf(pcm)
            return chunks
        }

        /**
         * Faithfully joins chunk transcripts with a single space and collapsed redundant spaces,
         * preserving original wording and punctuation without paraphrasing.
         */
        fun joinChunks(parts: List<String>): String {
            val sb = StringBuilder()
            for (raw in parts) {
                val cleaned = raw.trim()
                if (cleaned.isEmpty()) continue
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(cleaned)
            }
            return MULTI_SPACE_REGEX.replace(sb.toString(), " ").trim()
        }

        private val MULTI_SPACE_REGEX = Regex("\\s+")
    }
}
