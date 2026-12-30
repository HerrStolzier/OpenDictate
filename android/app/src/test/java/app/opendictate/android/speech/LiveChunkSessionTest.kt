package app.opendictate.android.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

class LiveChunkSessionTest {

    private fun pcm16Tone(seconds: Double, amplitude: Float = 0.25f, sampleRate: Int = 16_000): ByteArray {
        val n = (seconds * sampleRate).toInt()
        val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            val sample = (amplitude * sin(2.0 * PI * 300.0 * i / sampleRate) * 32767.0).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            bb.putShort(sample.toShort())
        }
        return bb.array()
    }

    private fun pcm16Silence(seconds: Double, sampleRate: Int = 16_000): ByteArray =
        ByteArray((seconds * sampleRate).toInt() * 2)

    @Test
    fun shortDictationWithoutLiveChunksReturnsNullForFullWavPath() {
        val calls = AtomicInteger(0)
        val session = LiveChunkSession(
            transcribeChunk = {
                calls.incrementAndGet()
                "sollte nicht laufen"
            }
        )
        session.appendPcm16Le(pcm16Tone(2.0))
        assertEquals(0, session.submittedChunkCount)
        assertNull(session.finish())
        assertEquals(0, calls.get())
    }

    @Test
    fun multiChunkDictationRunsSequentiallyInBackgroundAndJoinsFaithfully() {
        val active = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val chunkIdx = AtomicInteger(0)
        val completedCounts = CopyOnWriteArrayList<Int>()
        val responses = listOf("Erster Satz.", "Zweiter Satz.", "Letztes Stück.")

        val session = LiveChunkSession(
            transcribeChunk = {
                val now = active.incrementAndGet()
                maxConcurrent.updateAndGet { prev -> maxOf(prev, now) }
                Thread.sleep(15)
                val out = responses[chunkIdx.getAndIncrement()]
                active.decrementAndGet()
                out
            },
            onChunkCompleted = { count -> completedCounts.add(count) }
        )

        // Chunk 1: 8.5 s speech + 0.95 s sentence pause
        session.appendPcm16Le(pcm16Tone(8.5))
        session.appendPcm16Le(pcm16Silence(0.95))
        // Chunk 2: 8.5 s speech + 0.95 s sentence pause
        session.appendPcm16Le(pcm16Tone(8.5))
        session.appendPcm16Le(pcm16Silence(0.95))
        assertEquals(2, session.submittedChunkCount)

        // Tail: 1.5 s speech flushed on finish()
        session.appendPcm16Le(pcm16Tone(1.5))

        val joined = session.finish()
        assertEquals("Erster Satz. Zweiter Satz. Letztes Stück.", joined)
        assertEquals("ONNX inference must stay strictly serialized", 1, maxConcurrent.get())
        assertEquals(listOf(1, 2, 3), completedCounts.toList())
    }

    @Test
    fun trailingSilenceAfterLiveChunkDoesNotTriggerExtraInference() {
        val calls = AtomicInteger(0)
        val session = LiveChunkSession(
            transcribeChunk = {
                calls.incrementAndGet()
                "Alles klar."
            }
        )
        session.appendPcm16Le(pcm16Tone(8.5))
        session.appendPcm16Le(pcm16Silence(1.0))
        assertEquals(1, session.submittedChunkCount)

        // Pure trailing silence before user taps Stopp -> no tail chunk needed.
        session.appendPcm16Le(pcm16Silence(0.5))
        assertEquals("Alles klar.", session.finish())
        assertEquals(1, calls.get())
    }

    @Test
    fun chunkFailureFallsBackSafelyToFullWav() {
        val session = LiveChunkSession(
            transcribeChunk = {
                throw IllegalStateException("Simulierter ONNX-Fehler")
            }
        )
        session.appendPcm16Le(pcm16Tone(8.6))
        session.appendPcm16Le(pcm16Silence(1.0))
        assertTrue(session.submittedChunkCount >= 1)
        assertNull("Chunk error must trigger full-WAV fallback", session.finish())
    }
}
