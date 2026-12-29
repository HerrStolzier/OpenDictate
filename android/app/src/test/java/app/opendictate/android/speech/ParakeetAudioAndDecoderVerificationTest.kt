package app.opendictate.android.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class ParakeetAudioAndDecoderVerificationTest {

    private fun sineWave(freqHz: Double, seconds: Double, amplitude: Float, sampleRate: Int): FloatArray {
        val n = (seconds * sampleRate).toInt()
        return FloatArray(n) { i ->
            (amplitude * sin(2.0 * PI * freqHz * i.toDouble() / sampleRate.toDouble())).toFloat()
        }
    }

    private fun rmsDb(samples: FloatArray): Float {
        if (samples.isEmpty()) return -160f
        var sumSq = 0.0
        for (s in samples) sumSq += s.toDouble() * s.toDouble()
        val rms = sqrt(sumSq / samples.size.toDouble()).toFloat()
        return 20f * log10(maxOf(rms, 1e-7f))
    }

    private fun toPcm16Le(samples: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            val v = (s * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            bb.putShort(v.toShort())
        }
        return bb.array()
    }

    private fun fromPcm16Le(bytes: ByteArray): FloatArray {
        val n = bytes.size / 2
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(n) { bb.short.toFloat() / 32768f }
    }

    @Test
    fun streaming48To16kBlackmanSincPreservesGermanSibilantsAndRejectsAliasing() {
        // 1. 5,800 Hz German sibilant band ('s'/'ß'/'sch'/'t') at 48 kHz must pass cleanly (< 1.5 dB loss)!
        val sibilant48k = toPcm16Le(sineWave(5_800.0, seconds = 0.6, amplitude = 0.40f, sampleRate = 48_000))
        val dec1 = ParakeetAudioConditioner.StreamingDecimator48To16k()
        val outSibilant = ArrayList<Byte>()
        // Feed in odd 1,110-byte chunks to stress stateful FIR overlap + phase continuity
        var pos = 0
        while (pos < sibilant48k.size) {
            val step = minOf(1_110, sibilant48k.size - pos)
            val chunk = dec1.processPcm16LeToPcm16Le(sibilant48k.copyOfRange(pos, pos + step), step)
            for (b in chunk) outSibilant.add(b)
            pos += step
        }
        val sibFloats = fromPcm16Le(outSibilant.toByteArray())
        assertEquals(9_600, sibFloats.size)
        // Measure steady-state middle segment (excluding 27-sample FIR startup transient)
        val midSib = sibFloats.copyOfRange(200, sibFloats.size - 200)
        val inDb = 20f * log10(0.40f / sqrt(2.0f))
        val outSibDb = rmsDb(midSib)
        assertTrue("Expected 5.8 kHz sibilant passband within 1.2 dB of $inDb, got $outSibDb", abs(inDb - outSibDb) < 1.2f)

        // 2. 13,500 Hz out-of-band energy (> 8 kHz Nyquist) must be attenuated by >= 40 dB (zero aliasing)!
        val alias48k = toPcm16Le(sineWave(13_500.0, seconds = 0.5, amplitude = 0.40f, sampleRate = 48_000))
        val dec2 = ParakeetAudioConditioner.StreamingDecimator48To16k()
        val aliasFloats = fromPcm16Le(dec2.processPcm16LeToPcm16Le(alias48k, alias48k.size))
        val midAlias = aliasFloats.copyOfRange(200, aliasFloats.size - 200)
        val outAliasDb = rmsDb(midAlias)
        assertTrue("Expected >= 40 dB anti-alias rejection at 13.5 kHz, got ${inDb - outAliasDb} dB", (inDb - outAliasDb) >= 40f)
    }

    @Test
    fun preparePcmTrimsOuterSilenceRemovesDcAndLiftsQuietPixelSpeechToMinus20dbfs() {
        // Simulate quiet Pixel chest-distance speech (-36 dBFS, amp ~0.022) with +0.06 DC offset
        // sandwiched between 1.8 s of pre-speech silence and 1.5 s of post-speech tap silence (-66 dBFS floor).
        val sr = 16_000
        val preSilence = sineWave(120.0, seconds = 1.8, amplitude = 0.0007f, sampleRate = sr)
        val quietSpeech = sineWave(240.0, seconds = 2.4, amplitude = 0.022f, sampleRate = sr)
        val postSilence = sineWave(120.0, seconds = 1.5, amplitude = 0.0007f, sampleRate = sr)
        val raw = FloatArray(preSilence.size + quietSpeech.size + postSilence.size)
        var cursor = 0
        for (arr in arrayOf(preSilence, quietSpeech, postSilence)) {
            for (v in arr) raw[cursor++] = v + 0.06f // inject +0.06 DC offset
        }

        val conditioned = ParakeetAudioConditioner.preparePcmForParakeet(raw, trimSilence = true)

        // 1. Outer silence (3.3 s total) must be trimmed down to ~2.4 s + 2 * 0.25 s = ~2.9 s (saving > 2.5 s)!
        val condSec = conditioned.size.toDouble() / sr.toDouble()
        assertTrue("Expected trimmed duration in 2.6..3.2 s, got ${"%.2f".format(condSec)} s", condSec in 2.6..3.2)

        // 2. DC offset must be removed (~0.0 mean) and peaks soft-limited <= 1.0f.
        val mean = conditioned.average()
        assertTrue("Expected near-zero DC mean, got $mean", abs(mean) < 0.01)
        assertTrue("Expected no hard clipping > 1.0", conditioned.all { abs(it) <= 1.0f })

        // 3. Active speech middle must be lifted from ~-36 dBFS up into [-23.5 .. -19.0] dBFS!
        val midStart = (conditioned.size * 0.25).toInt()
        val midEnd = (conditioned.size * 0.75).toInt()
        val activeDb = rmsDb(conditioned.copyOfRange(midStart, midEnd))
        assertTrue("Expected lifted speech RMS near -20 dBFS, got $activeDb dBFS", activeDb in -23.5f..-18.5f)
    }

    @Test
    fun splitPcmOnPausesKeeps22SecondDictationWholeAndPreservesLiveSessionAlternatives() {
        // 22-second sentence with a 0.7 s thinking pause in the middle -> MUST stay 1 single unbroken pass!
        val partA = sineWave(260.0, seconds = 10.5, amplitude = 0.20f, sampleRate = 16_000)
        val breath = FloatArray((0.7 * 16_000).toInt())
        val partB = sineWave(260.0, seconds = 10.5, amplitude = 0.20f, sampleRate = 16_000)
        val full22s = partA + breath + partB
        val singleChunks = ParakeetAudioConditioner.splitPcmOnPauses(full22s)
        assertEquals("22s dictation must run in ONE unbroken Conformer pass", 1, singleChunks.size)

        // Verify LiveChunkSession preserves N-best beam alternatives across multi-chunk (> 22s) live sessions!
        var chunkIdx = 0
        val session = LiveChunkSession(
            transcribeChunkDetailed = {
                chunkIdx++
                if (chunkIdx == 1) {
                    ParakeetOnnxEngine.DetailedTranscription(
                        text = "Passt ihr um 18 Uhr Abfahrt?",
                        alternatives = listOf(
                            ParakeetOnnxEngine.ScoredHypothesis("Passt ihr um 18 Uhr Abfahrt?", -1.2),
                            ParakeetOnnxEngine.ScoredHypothesis("Passt dir um 18 Uhr Abfahrt?", -1.3)
                        ),
                        beamBranches = 4
                    )
                } else {
                    ParakeetOnnxEngine.DetailedTranscription(
                        text = "Ich nehme mich auch frei.",
                        alternatives = listOf(
                            ParakeetOnnxEngine.ScoredHypothesis("Ich nehme mich auch frei.", -1.1),
                            ParakeetOnnxEngine.ScoredHypothesis("Ich nehme mir auch frei.", -1.2)
                        ),
                        beamBranches = 3
                    )
                }
            }
        )
        session.appendPcm16Le(toPcm16Le(sineWave(250.0, 9.0, 0.25f, 16_000) + FloatArray(16_000)))
        session.appendPcm16Le(toPcm16Le(sineWave(250.0, 3.0, 0.25f, 16_000)))
        val res = session.finishDetailed()
        assertNotNull(res)
        assertEquals(7, res!!.beamBranches)
        assertTrue("Expected N-best alternatives preserved for BiDE-48M, got ${res.alternatives}", res.alternatives.size >= 2)
        assertTrue(res.alternatives.any { "Passt dir" in it })
        assertTrue(res.alternatives.any { "nehme mir" in it })
    }
}
