package app.opendictate.android.speech

import app.opendictate.android.core.StreamingChunkPlanner
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates background live chunk transcription while the user is still dictating.
 *
 * Design guarantees:
 * - Strictly serialized execution (single dedicated worker thread) so ONNX Parakeet sessions
 *   never run concurrently.
 * - Never blocks the audio capture thread: [appendPcm16Le] only copies into the bounded
 *   [StreamingChunkPlanner] buffer and submits ready chunks asynchronously.
 * - Safe automatic fallback: if 0 chunks were submitted before [finish] (short dictation) OR
 *   if any chunk fails, [finish] returns `null` so the caller transparently falls back to
 *   full-file WAV transcription with unchanged 5-recording / 24h recovery guarantees.
 * - Never logs audio or transcript text.
 */
class LiveChunkSession(
    private val transcribeChunk: (FloatArray) -> String,
    private val planner: StreamingChunkPlanner = StreamingChunkPlanner(),
    private val onChunkCompleted: ((completedCount: Int) -> Unit)? = null
) : AutoCloseable {

    private val plannerLock = Any()
    private val futuresLock = Any()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "opendictate-live-chunk").apply { isDaemon = true }
    }

    private val chunkFutures = ArrayList<Future<String>>()
    private val failed = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val completedChunks = AtomicInteger(0)

    /** Number of chunks already submitted to the background worker. */
    val submittedChunkCount: Int
        get() = synchronized(futuresLock) { chunkFutures.size }

    /** Feeds newly recorded 16 kHz PCM16 LE bytes into the planner without blocking. */
    fun appendPcm16Le(bytes: ByteArray, length: Int = bytes.size) {
        if (closed.get() || failed.get()) return
        val readyChunks = synchronized(plannerLock) {
            if (closed.get() || failed.get()) emptyList() else planner.appendPcm16Le(bytes, length)
        }
        for (chunk in readyChunks) {
            submitChunk(chunk)
        }
    }

    /**
     * Flushes any trailing speech, awaits all queued chunks, and returns the joined raw transcript.
     *
     * Returns `null` if:
     * - No live chunk ran while recording (short dictation: full WAV path is equally fast and
     *   keeps full context in one pass), OR
     * - Any chunk failed or the session was cancelled (caller falls back to full WAV cleanly).
     */
    fun finish(): String? {
        if (!closed.compareAndSet(false, true)) return null
        try {
            val alreadyQueued = synchronized(futuresLock) { chunkFutures.size }
            if (alreadyQueued == 0 || failed.get()) {
                synchronized(plannerLock) { planner.reset() }
                return null
            }

            val tail = synchronized(plannerLock) { planner.flush() }
            if (tail != null) {
                submitChunkInternal(tail)
            }

            val futuresSnapshot = synchronized(futuresLock) { chunkFutures.toList() }
            val parts = ArrayList<String>(futuresSnapshot.size)
            for (future in futuresSnapshot) {
                if (failed.get()) return null
                parts.add(future.get())
            }
            if (failed.get()) return null
            return StreamingChunkPlanner.joinChunks(parts)
        } catch (_: Exception) {
            failed.set(true)
            return null
        } finally {
            executor.shutdownNow()
        }
    }

    /** Aborts the session immediately (e.g. IME destroyed mid-dictation). */
    override fun close() {
        closed.set(true)
        failed.set(true)
        synchronized(plannerLock) { planner.reset() }
        executor.shutdownNow()
    }

    private fun submitChunk(chunk: FloatArray) {
        if (closed.get() || failed.get()) return
        submitChunkInternal(chunk)
    }

    private fun submitChunkInternal(chunk: FloatArray) {
        if (failed.get()) return
        val future = executor.submit(
            Callable {
                if (failed.get()) return@Callable ""
                try {
                    val text = transcribeChunk(chunk).trim()
                    val done = completedChunks.incrementAndGet()
                    runCatching { onChunkCompleted?.invoke(done) }
                    text
                } catch (exc: Throwable) {
                    failed.set(true)
                    throw exc as? Exception ?: RuntimeException(exc)
                }
            }
        )
        synchronized(futuresLock) {
            chunkFutures.add(future)
        }
    }
}
