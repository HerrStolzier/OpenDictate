package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class StreamingChunkPlannerTest {

    private fun tone(seconds: Double, amplitude: Float = 0.25f, sampleRate: Int = 16_000): FloatArray {
        val n = (seconds * sampleRate).toInt()
        return FloatArray(n) { i ->
            (amplitude * sin(2.0 * PI * 300.0 * i / sampleRate)).toFloat()
        }
    }

    private fun silence(seconds: Double, sampleRate: Int = 16_000): FloatArray =
        FloatArray((seconds * sampleRate).toInt())

    private fun toPcm16Le(samples: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            val clamped = (s * 32767.0f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            bb.putShort(clamped.toShort())
        }
        return bb.array()
    }

    @Test
    fun splitsAtNaturalPauseAfterEightSecondsOfSpeech() {
        val planner = StreamingChunkPlanner()
        val emitted = ArrayList<FloatArray>()

        // 8.5 s speech followed by 0.95 s sentence pause -> must emit 1 chunk.
        emitted.addAll(planner.appendSamples(tone(8.5)))
        assertEquals(0, emitted.size)
        emitted.addAll(planner.appendSamples(silence(0.95)))
        assertEquals(1, emitted.size)
        assertTrue("chunk should be >= 8.5s", emitted[0].size >= 136_000)
        assertTrue("chunk should stay <= 14.5s", emitted[0].size <= StreamingChunkPlanner.DEFAULT_MAX_CHUNK_SAMPLES)

        // Second sentence (2.0 s) flushed on stop.
        emitted.addAll(planner.appendSamples(tone(2.0)))
        assertEquals(1, emitted.size)
        val tail = planner.flush()
        assertNotNull(tail)
        assertTrue("tail should hold the 2.0 s second sentence", tail!!.size >= 32_000)
    }

    @Test
    fun doesNotSplitMidSentenceOnThinkingOrBreathPauses() {
        val planner = StreamingChunkPlanner()
        // 4.0 s speech + 0.65 s thinking pause (like "Wie würdest du ... die Werte einschätzen")
        // must NOT split mid-sentence into separate Parakeet calls.
        assertTrue(planner.appendSamples(tone(4.0)).isEmpty())
        assertTrue(planner.appendSamples(silence(0.65)).isEmpty())
        // Another 4.5 s speech + brief 0.55 s pause -> silence still < 0.90 s.
        assertTrue(planner.appendSamples(tone(4.5)).isEmpty())
        assertTrue(planner.appendSamples(silence(0.55)).isEmpty())
        // Flush emits the whole sentence in one piece.
        val tail = planner.flush()
        assertNotNull(tail)
        assertTrue(tail!!.size > 136_000)
    }

    @Test
    fun dropsPureLeadingSilenceWithoutEmittingEmptyChunks() {
        val planner = StreamingChunkPlanner()
        // 20 seconds of pure room silence must emit zero chunks and stay bounded.
        repeat(20) {
            assertTrue(planner.appendSamples(silence(1.0)).isEmpty())
        }
        assertTrue(
            "buffer should stay bounded to pre-roll during pure silence",
            planner.bufferedSampleCount <= 16_000
        )
        assertNull(planner.flush())
    }

    @Test
    fun enforcesHardCapAndCutsAtQuietestValleyInLastWindow() {
        val planner = StreamingChunkPlanner()
        val emitted = ArrayList<FloatArray>()

        // 13.6 s loud speech + 0.1 s quieter dip (still above silence threshold) + 1.5 s loud speech = 15.2 s total.
        emitted.addAll(planner.appendSamples(tone(13.6, amplitude = 0.35f)))
        emitted.addAll(planner.appendSamples(tone(0.1, amplitude = 0.03f)))
        emitted.addAll(planner.appendSamples(tone(1.5, amplitude = 0.35f)))

        assertEquals(1, emitted.size)
        val chunkLen = emitted[0].size
        assertTrue("hard-cap chunk must not exceed 14.5 s", chunkLen <= StreamingChunkPlanner.DEFAULT_MAX_CHUNK_SAMPLES)
        // Valley sits around 13.65 s (~218,400 samples).
        assertTrue("expected cut near the 13.65 s quiet valley, got ${chunkLen / 16_000.0}s", chunkLen in 214_000..222_000)
        assertTrue("remaining audio must stay bounded", planner.bufferedSampleCount < StreamingChunkPlanner.DEFAULT_MAX_CHUNK_SAMPLES)
    }

    @Test
    fun pcm16LeStreamingHandlesOddByteBoundaries() {
        val planner = StreamingChunkPlanner()
        val rawBytes = toPcm16Le(tone(8.6) + silence(1.0))
        val emitted = ArrayList<FloatArray>()

        // Feed in awkward odd-sized 999-byte pieces to exercise the 1-byte carry path.
        var offset = 0
        while (offset < rawBytes.size) {
            val len = minOf(999, rawBytes.size - offset)
            val slice = rawBytes.copyOfRange(offset, offset + len)
            emitted.addAll(planner.appendPcm16Le(slice, slice.size))
            offset += len
        }
        assertEquals(1, emitted.size)
        assertTrue(emitted[0].size >= 136_000)
    }

    @Test
    fun offlineSplitIntoChunksKeepsShortClipsWholeAndSplitsLongClips() {
        val shortClip = tone(8.0)
        val shortChunks = StreamingChunkPlanner.splitIntoChunks(shortClip)
        assertEquals(1, shortChunks.size)
        assertEquals(shortClip.size, shortChunks[0].size)

        // 32 s clip: 10s speech + 1.0s pause + 10s speech + 1.0s pause + 10s speech.
        val longClip = tone(10.0) + silence(1.0) + tone(10.0) + silence(1.0) + tone(10.0)
        val longChunks = StreamingChunkPlanner.splitIntoChunks(longClip)
        assertEquals(3, longChunks.size)
        for (chunk in longChunks) {
            assertTrue("every chunk must stay <= 14.5 s", chunk.size <= StreamingChunkPlanner.DEFAULT_MAX_CHUNK_SAMPLES)
        }
    }

    @Test
    fun joinChunksPreservesWordingFaithfully() {
        assertEquals(
            "Hallo Welt, wie geht's dir heute? Mir geht's super.",
            StreamingChunkPlanner.joinChunks(
                listOf("  Hallo Welt, ", "", "   wie geht's dir heute?  ", "Mir   geht's super.")
            )
        )
        assertEquals("", StreamingChunkPlanner.joinChunks(listOf("", "   ")))
    }
}
