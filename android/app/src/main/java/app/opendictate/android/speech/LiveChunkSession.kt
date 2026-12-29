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
    private val transcribeChunk: (FloatArray) -> String = { "" },
    private val planner: StreamingChunkPlanner = StreamingChunkPlanner(),
    private val onChunkCompleted: ((completedCount: Int) -> Unit)? = null,
    private val transcribeChunkDetailed: ((FloatArray) -> ParakeetOnnxEngine.DetailedTranscription)? = null
) : AutoCloseable {

    private fun invokeChunkTranscriber(pcm: FloatArray): ParakeetOnnxEngine.DetailedTranscription {
        val detailedFn = transcribeChunkDetailed
        if (detailedFn != null) return detailedFn(pcm)
        val t = transcribeChunk(pcm).trim()
        return ParakeetOnnxEngine.DetailedTranscription(
            text = t,
            alternatives = if (t.isEmpty()) emptyList() else listOf(ParakeetOnnxEngine.ScoredHypothesis(t, 0.0)),
            beamBranches = 0
        )
    }

    data class LiveSessionResult(
        val text: String,
        val alternatives: List<String>,
        val beamBranches: Int
    )

    private val plannerLock = Any()
    private val futuresLock = Any()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "opendictate-live-chunk").apply { isDaemon = true }
    }

    private val chunkFutures = ArrayList<Future<ParakeetOnnxEngine.DetailedTranscription>>()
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
     * Flushes any trailing speech, awaits all queued chunks, and returns the joined transcript
     * together with combined N-best beam alternatives so `BiDE-48M` rescoring ALWAYS stays active!
     *
     * Returns `null` if:
     * - No live chunk ran while recording (`<= 22 s` dictation: full WAV path runs in one unbroken pass), OR
     * - Any chunk failed or the session was cancelled (caller falls back to full WAV cleanly).
     */
    fun finishDetailed(): LiveSessionResult? {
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
            val results = ArrayList<ParakeetOnnxEngine.DetailedTranscription>(futuresSnapshot.size)
            for (future in futuresSnapshot) {
                if (failed.get()) return null
                val res = future.get()
                if (res.text.isNotBlank()) results.add(res)
            }
            if (failed.get()) return null
            if (results.isEmpty()) return LiveSessionResult("", emptyList(), 0)

            val primaryParts = results.map { it.text }
            val primaryJoined = StreamingChunkPlanner.joinChunks(primaryParts)
            val alts = ArrayList<String>(4)
            for (cIdx in results.indices) {
                val cAlts = results[cIdx].alternatives
                for (aIdx in 1 until minOf(3, cAlts.size)) {
                    val swapped = primaryParts.toMutableList()
                    swapped[cIdx] = cAlts[aIdx].text
                    val cand = StreamingChunkPlanner.joinChunks(swapped)
                    if (cand.isNotBlank() && cand != primaryJoined && cand !in alts) {
                        alts.add(cand)
                        if (alts.size >= 4) break
                    }
                }
                if (alts.size >= 4) break
            }
            val totalBranches = results.sumOf { it.beamBranches }
            return LiveSessionResult(primaryJoined, alts, totalBranches)
        } catch (_: Exception) {
            failed.set(true)
            return null
        } finally {
            executor.shutdownNow()
        }
    }

    fun finish(): String? = finishDetailed()?.text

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
                if (failed.get()) return@Callable ParakeetOnnxEngine.DetailedTranscription("", emptyList(), 0)
                try {
                    val res = invokeChunkTranscriber(chunk)
                    val done = completedChunks.incrementAndGet()
                    runCatching { onChunkCompleted?.invoke(done) }
                    res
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
