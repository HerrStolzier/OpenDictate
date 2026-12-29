package app.opendictate.android.speech

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 16 kHz mono 16-bit PCM microphone recorder writing standard WAV files.
 *
 * Includes a 220 ms stop tail-drain (`STOP_TAIL_DRAIN_NS`) so tapping "Stopp" right as the
 * speaker finishes the last syllable (e.g. "... ich nehme mir auch frei") drains the audio
 * already in Android's AudioRecord/HAL pipeline instead of chopping off the final word.
 * Enforces a bounded max duration (90 s) matching OpenDictate desktop/iOS.
 */
class AudioRecorder(
    private val stopTailDrainMs: Long = DEFAULT_STOP_TAIL_DRAIN_MS
) {
    private val recording = AtomicBoolean(false)
    private val drainDeadlineNs = AtomicLong(0L)
    private var worker: Thread? = null
    private var pcmOut: ByteArrayOutputStream? = null
    private var error: Throwable? = null

    val isRecording: Boolean get() = recording.get()

    @SuppressLint("MissingPermission")
    fun start(
        onAutoStop: (() -> Unit)? = null,
        onPcmChunk: ((ByteArray, Int) -> Unit)? = null
    ) {
        if (!recording.compareAndSet(false, true)) return
        drainDeadlineNs.set(0L)
        error = null

        // Open native 48 kHz first on Pixel / modern Android HALs so we bypass Android's muffled
        // internal 48->16 kHz VOICE_RECOGNITION resampler and filter down to 16 kHz ourselves via
        // our 55-tap Blackman-sinc anti-aliasing filter (preserving 4-7.2 kHz German sibilants!).
        var captureRate = ParakeetAudioConditioner.NATIVE_CAPTURE_RATE
        var minBuf = AudioRecord.getMinBufferSize(
            captureRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        var record: AudioRecord? = if (minBuf > 0) {
            runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    captureRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf.coerceAtLeast(12_288) * 2
                )
            }.getOrNull()
        } else {
            null
        }
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            captureRate = SAMPLE_RATE
            minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }
        val activeRecord = record
        if (activeRecord.state != AudioRecord.STATE_INITIALIZED) {
            activeRecord.release()
            recording.set(false)
            throw IOException("Mikrofon konnte nicht gestartet werden.")
        }

        val out = ByteArrayOutputStream(SAMPLE_RATE * 2 * 10)
        pcmOut = out
        val maxBytes16k = SAMPLE_RATE * 2 * MAX_SECONDS
        // Read in ~40 ms chunks (3840 bytes @ 48 kHz or 1280 bytes @ 16 kHz, always even byte count).
        val targetReadBytes = if (captureRate == ParakeetAudioConditioner.NATIVE_CAPTURE_RATE) 3840 else 1280
        val readChunkBytes = (targetReadBytes.coerceAtMost(minBuf.coerceAtLeast(targetReadBytes))) and 0x7FFFFFFE
        val decimator = if (captureRate == ParakeetAudioConditioner.NATIVE_CAPTURE_RATE) {
            ParakeetAudioConditioner.StreamingDecimator48To16k()
        } else {
            null
        }

        worker = Thread({
            val buf = ByteArray(readChunkBytes)
            try {
                activeRecord.startRecording()
                while (out.size() < maxBytes16k) {
                    val active = recording.get()
                    if (!active) {
                        val deadline = drainDeadlineNs.get()
                        if (deadline <= 0L || System.nanoTime() >= deadline) {
                            break
                        }
                    }
                    val read = activeRecord.read(buf, 0, buf.size)
                    if (read > 0) {
                        if (decimator != null) {
                            val pcm16k = decimator.processPcm16LeToPcm16Le(buf, read)
                            if (pcm16k.isNotEmpty()) {
                                out.write(pcm16k, 0, pcm16k.size)
                                if (onPcmChunk != null) {
                                    runCatching { onPcmChunk.invoke(pcm16k, pcm16k.size) }
                                }
                            }
                        } else {
                            out.write(buf, 0, read)
                            if (onPcmChunk != null) {
                                runCatching { onPcmChunk.invoke(buf, read) }
                            }
                        }
                    } else if (read < 0) {
                        break
                    }
                }
                if (out.size() >= maxBytes16k && recording.compareAndSet(true, false)) {
                    onAutoStop?.invoke()
                }
            } catch (exc: Throwable) {
                error = exc
            } finally {
                runCatching { activeRecord.stop() }
                runCatching { activeRecord.release() }
            }
        }, "opendictate-audio").apply { start() }
    }

    /**
     * Signals stop after draining the remaining [stopTailDrainMs] of in-flight audio,
     * then writes captured PCM into [targetWav]. Returns sample count.
     */
    fun stopToWav(targetWav: File): Int {
        if (recording.compareAndSet(true, false) && stopTailDrainMs > 0L) {
            drainDeadlineNs.set(System.nanoTime() + stopTailDrainMs * 1_000_000L)
        }
        worker?.join(3_000)
        worker = null
        drainDeadlineNs.set(0L)
        error?.let { throw IOException("Aufnahme fehlgeschlagen", it) }
        val pcmBytes = pcmOut?.toByteArray() ?: ByteArray(0)
        pcmOut = null
        writeWav(targetWav, pcmBytes)
        return pcmBytes.size / 2
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_SECONDS = 90
        const val DEFAULT_STOP_TAIL_DRAIN_MS = 220L

        fun writeWav(file: File, pcm16Le: ByteArray) {
            file.parentFile?.mkdirs()
            val dataLen = pcm16Le.size
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + dataLen)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM chunk size
                putShort(1) // PCM format
                putShort(1) // mono
                putInt(SAMPLE_RATE)
                putInt(SAMPLE_RATE * 2) // byte rate
                putShort(2) // block align
                putShort(16) // bits per sample
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataLen)
            }.array()
            file.outputStream().use { out ->
                out.write(header)
                out.write(pcm16Le)
            }
        }

        fun readWavAsFloatPcm16k(file: File): FloatArray =
            ParakeetAudioConditioner.decodeWavBytesTo16kMono(file.readBytes())
    }
}
