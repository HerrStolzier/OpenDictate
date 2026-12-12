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

/**
 * 16 kHz mono 16-bit PCM microphone recorder writing standard WAV files.
 * Enforces a bounded max duration (90 s) matching OpenDictate desktop/iOS.
 */
class AudioRecorder {
    private val recording = AtomicBoolean(false)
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
        error = null
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            recording.set(false)
            throw IOException("Mikrofon konnte nicht gestartet werden.")
        }

        val out = ByteArrayOutputStream(SAMPLE_RATE * 2 * 10)
        pcmOut = out
        val maxBytes = SAMPLE_RATE * 2 * MAX_SECONDS

        worker = Thread({
            val buf = ByteArray(minBuf)
            try {
                record.startRecording()
                while (recording.get() && out.size() < maxBytes) {
                    val read = record.read(buf, 0, buf.size)
                    if (read > 0) {
                        out.write(buf, 0, read)
                        if (onPcmChunk != null) {
                            runCatching { onPcmChunk.invoke(buf, read) }
                        }
                    } else if (read < 0) {
                        break
                    }
                }
                if (out.size() >= maxBytes && recording.compareAndSet(true, false)) {
                    onAutoStop?.invoke()
                }
            } catch (exc: Throwable) {
                error = exc
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }, "opendictate-audio").apply { start() }
    }

    /** Stops recording and writes captured PCM into `targetWav`. Returns sample count. */
    fun stopToWav(targetWav: File): Int {
        recording.set(false)
        worker?.join(3_000)
        worker = null
        error?.let { throw IOException("Aufnahme fehlgeschlagen", it) }
        val pcmBytes = pcmOut?.toByteArray() ?: ByteArray(0)
        pcmOut = null
        writeWav(targetWav, pcmBytes)
        return pcmBytes.size / 2
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_SECONDS = 90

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

        fun readWavAsFloatPcm16k(file: File): FloatArray {
            val raw = file.readBytes()
            if (raw.size <= 44) return FloatArray(0)
            val samples = (raw.size - 44) / 2
            val out = FloatArray(samples)
            val bb = ByteBuffer.wrap(raw, 44, samples * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until samples) {
                out[i] = bb.short.toFloat() / 32768.0f
            }
            return out
        }
    }
}
