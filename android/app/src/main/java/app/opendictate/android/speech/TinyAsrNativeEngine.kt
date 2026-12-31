package app.opendictate.android.speech

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/**
 * Raw JNI binding to `third_party/tinyasr-jni` (`libopendictate_tinyasr_jni.{so,dylib,dll}`).
 *
 * Automatically resolves `System.loadLibrary("opendictate_tinyasr_jni")` on Android devices
 * and falls back to `.build/tinyasr-native/host/` during desktop JVM unit tests.
 */
internal object TinyAsrNativeBridge {
    private val loadAttempted = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var loaded = false

    fun isAvailable(): Boolean {
        if (loaded) return true
        if (!loadAttempted.compareAndSet(false, true)) return loaded
        loaded = tryLoad()
        return loaded
    }

    private fun tryLoad(): Boolean {
        runCatching {
            System.loadLibrary("opendictate_tinyasr_jni")
            return true
        }
        val explicit = System.getProperty("opendictate.tinyasr.lib")
        if (!explicit.isNullOrBlank()) {
            val f = File(explicit)
            if (f.isFile && runCatching { System.load(f.absolutePath) }.isSuccess) {
                return true
            }
        }
        val candidates = listOf(
            "../.build/tinyasr-native/host/libopendictate_tinyasr_jni.dylib",
            ".build/tinyasr-native/host/libopendictate_tinyasr_jni.dylib",
            "../../.build/tinyasr-native/host/libopendictate_tinyasr_jni.dylib",
            "../.build/tinyasr-native/host/libopendictate_tinyasr_jni.so",
            ".build/tinyasr-native/host/libopendictate_tinyasr_jni.so",
            "../.build/tinyasr-native/host/opendictate_tinyasr_jni.dll",
            ".build/tinyasr-native/host/opendictate_tinyasr_jni.dll"
        )
        val userDir = System.getProperty("user.dir").orEmpty()
        for (rel in candidates) {
            val f = File(userDir, rel).canonicalFile
            if (f.isFile && runCatching { System.load(f.absolutePath) }.isSuccess) {
                return true
            }
        }
        return false
    }

    @JvmStatic external fun nativeVersion(): Int
    @JvmStatic external fun nativeGetLastError(): String
    @JvmStatic external fun nativeLoadModels(
        asrBytes: ByteArray,
        vadBytes: ByteArray,
        paraBytes: ByteArray?,
        threads: Int
    ): Long
    @JvmStatic external fun nativeFreeModels(handle: Long)
    @JvmStatic external fun nativeGetLanguages(handle: Long): String
    @JvmStatic external fun nativeTranscribePcm16k(
        handle: Long,
        lang: String,
        pcm: FloatArray,
        contextTitle: String,
        beam: Int
    ): String?
    @JvmStatic external fun nativeSessionNew(
        modelsHandle: Long,
        lang: String,
        contextTitle: String,
        beam: Int
    ): Long
    @JvmStatic external fun nativeSessionPush(
        sessionHandle: Long,
        pcm: FloatArray,
        length: Int
    ): String
    @JvmStatic external fun nativeSessionFinish(sessionHandle: Long): String
    @JvmStatic external fun nativeSessionFree(sessionHandle: Long)
}

/**
 * Compact (~36 MB INT4 `.tzf.gz`, ~76 MB RAM, < 100 ms load) Apache-2.0 Zapformer/Zipformer
 * speech recognition engine for Android.
 *
 * Powers two dictation capabilities:
 * 1. Real-time streaming live preview (`LiveSession`) while the user is speaking.
 * 2. Instant 36-MB standalone offline dictation (`Beam = 4` + personal vocabulary biasing)
 *    when the 670-MB Parakeet Pro pack is not installed.
 */
class TinyAsrNativeEngine private constructor(
    private var modelsHandle: Long,
    val supportedLanguages: List<String>
) : AutoCloseable {

    data class LivePreview(
        val committed: String,
        val partial: String,
        val preview: String
    )

    private val lock = Any()

    fun supportsLanguage(code: String): Boolean = matchLanguage(code) != null

    fun matchLanguage(code: String): String? {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return null
        supportedLanguages.firstOrNull { it.equals(trimmed, ignoreCase = true) }?.let { return it }
        val primary = trimmed.substringBefore('-').substringBefore('_').lowercase()
        return supportedLanguages.firstOrNull {
            it.substringBefore('-').substringBefore('_').lowercase() == primary
        }
    }

    fun transcribeWav(
        wavFile: File,
        language: String = "de",
        personalWords: Set<String> = emptySet(),
        learnedReplacements: Map<String, String> = emptyMap(),
        beam: Int = DEFAULT_BEAM
    ): String {
        val pcm16k = AudioRecorder.readWavAsFloatPcm16k(wavFile)
        return transcribePcm16k(
            pcm16k = pcm16k,
            language = language,
            personalWords = personalWords,
            learnedReplacements = learnedReplacements,
            beam = beam
        )
    }

    fun transcribePcm16k(
        pcm16k: FloatArray,
        language: String = "de",
        personalWords: Set<String> = emptySet(),
        learnedReplacements: Map<String, String> = emptyMap(),
        beam: Int = DEFAULT_BEAM
    ): String {
        if (pcm16k.isEmpty()) return ""
        val lang = resolveLanguageOrDefault(language)
        val contextStr = buildContextString(personalWords, learnedReplacements)
        synchronized(lock) {
            check(modelsHandle != 0L) { "TinyAsrNativeEngine is already closed." }
            val result = TinyAsrNativeBridge.nativeTranscribePcm16k(
                modelsHandle,
                lang,
                pcm16k,
                contextStr,
                beam
            )
            if (result == null) {
                throw IOException("TinyASR transcription failed: ${TinyAsrNativeBridge.nativeGetLastError()}")
            }
            return result.trim()
        }
    }

    fun startLiveSession(
        language: String = "de",
        personalWords: Set<String> = emptySet(),
        learnedReplacements: Map<String, String> = emptyMap(),
        beam: Int = DEFAULT_BEAM
    ): LiveSession {
        val lang = resolveLanguageOrDefault(language)
        val contextStr = buildContextString(personalWords, learnedReplacements)
        synchronized(lock) {
            check(modelsHandle != 0L) { "TinyAsrNativeEngine is already closed." }
            val sh = TinyAsrNativeBridge.nativeSessionNew(modelsHandle, lang, contextStr, beam)
            if (sh == 0L) {
                throw IOException("TinyASR live session failed: ${TinyAsrNativeBridge.nativeGetLastError()}")
            }
            return LiveSession(sh)
        }
    }

    private fun resolveLanguageOrDefault(requested: String): String =
        matchLanguage(requested)
            ?: matchLanguage("de")
            ?: supportedLanguages.firstOrNull()
            ?: "de"

    override fun close() {
        synchronized(lock) {
            val h = modelsHandle
            modelsHandle = 0L
            if (h != 0L) {
                TinyAsrNativeBridge.nativeFreeModels(h)
            }
        }
    }

    class LiveSession internal constructor(
        private var sessionHandle: Long
    ) : AutoCloseable {
        private val sessionLock = Any()

        fun pushPcm16Le(pcmBytes: ByteArray, byteLength: Int = pcmBytes.size): LivePreview {
            val validBytes = (byteLength.coerceIn(0, pcmBytes.size)) and 0x7FFFFFFE
            if (validBytes <= 0) return LivePreview("", "", "")
            val samples = validBytes / 2
            val floats = FloatArray(samples)
            val bb = ByteBuffer.wrap(pcmBytes, 0, validBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until samples) {
                floats[i] = bb.short.toFloat() / 32768.0f
            }
            return pushFloatPcm16k(floats, samples)
        }

        fun pushFloatPcm16k(pcm16k: FloatArray, length: Int = pcm16k.size): LivePreview {
            val n = length.coerceIn(0, pcm16k.size)
            if (n <= 0) return LivePreview("", "", "")
            synchronized(sessionLock) {
                if (sessionHandle == 0L) return LivePreview("", "", "")
                val packed = TinyAsrNativeBridge.nativeSessionPush(sessionHandle, pcm16k, n)
                return parsePackedUpdate(packed)
            }
        }

        fun finish(): String {
            synchronized(sessionLock) {
                if (sessionHandle == 0L) return ""
                return TinyAsrNativeBridge.nativeSessionFinish(sessionHandle).trim()
            }
        }

        override fun close() {
            synchronized(sessionLock) {
                val h = sessionHandle
                sessionHandle = 0L
                if (h != 0L) {
                    TinyAsrNativeBridge.nativeSessionFree(h)
                }
            }
        }
    }

    companion object {
        const val DEFAULT_BEAM = 4
        private const val UNIT_SEP = '\u001F'
        private const val MAX_DECOMPRESSED_MODEL_BYTES = 128 * 1024 * 1024

        fun isNativeRuntimeAvailable(): Boolean = TinyAsrNativeBridge.isAvailable()

        fun nativeRuntimeVersion(): Int =
            if (TinyAsrNativeBridge.isAvailable()) TinyAsrNativeBridge.nativeVersion() else 0

        fun load(tinyAsrDir: File, threads: Int = 0): TinyAsrNativeEngine {
            if (!TinyAsrNativeBridge.isAvailable()) {
                throw IOException("TinyASR native library (libopendictate_tinyasr_jni) is unavailable.")
            }
            val files = ModelManager.resolveTinyAsrFiles(tinyAsrDir)
                ?: throw IOException("TinyASR model files missing in ${tinyAsrDir.absolutePath}")
            val asrBytes = readPlainOrGzip(files.first, MAX_DECOMPRESSED_MODEL_BYTES)
            val vadBytes = readPlainOrGzip(files.second, 16 * 1024 * 1024)
            val paraBytes = files.third?.let { readPlainOrGzip(it, 16 * 1024 * 1024) }

            val handle = TinyAsrNativeBridge.nativeLoadModels(asrBytes, vadBytes, paraBytes, threads)
            if (handle == 0L) {
                throw IOException("TinyASR load failed: ${TinyAsrNativeBridge.nativeGetLastError()}")
            }
            val langs = TinyAsrNativeBridge.nativeGetLanguages(handle)
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            return TinyAsrNativeEngine(handle, langs)
        }

        fun buildContextString(
            personalWords: Set<String>,
            learnedReplacements: Map<String, String> = emptyMap(),
            maxTerms: Int = 160
        ): String {
            if (personalWords.isEmpty() && learnedReplacements.isEmpty()) return ""
            val terms = LinkedHashSet<String>()
            for (w in personalWords) {
                val clean = w.trim()
                if (clean.length >= 2) terms.add(clean)
            }
            for ((_, target) in learnedReplacements) {
                val clean = target.trim()
                if (clean.length >= 2) terms.add(clean)
            }
            return terms.take(maxTerms).joinToString(", ")
        }

        fun parsePackedUpdate(packed: String): LivePreview {
            val firstSep = packed.indexOf(UNIT_SEP)
            if (firstSep < 0) {
                val trimmed = packed.trim()
                return LivePreview(committed = trimmed, partial = "", preview = trimmed)
            }
            val secondSep = packed.indexOf(UNIT_SEP, firstSep + 1)
            val committed = packed.substring(0, firstSep).trim()
            if (secondSep < 0) {
                val partial = packed.substring(firstSep + 1).trim()
                val preview = listOf(committed, partial).filter { it.isNotEmpty() }.joinToString(" ")
                return LivePreview(committed, partial, preview)
            }
            val partial = packed.substring(firstSep + 1, secondSep).trim()
            val preview = packed.substring(secondSep + 1).trim()
            return LivePreview(committed, partial, preview)
        }

        internal fun readPlainOrGzip(file: File, maxBytes: Int): ByteArray {
            val raw = file.readBytes()
            if (raw.size >= 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()) {
                GZIPInputStream(ByteArrayInputStream(raw)).use { gz ->
                    val out = ByteArrayOutputStream((raw.size * 5) / 4)
                    val buf = ByteArray(65_536)
                    var total = 0
                    while (true) {
                        val n = gz.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            throw IOException("TinyASR model exceeds size limit ($maxBytes bytes): ${file.name}")
                        }
                        out.write(buf, 0, n)
                    }
                    return out.toByteArray()
                }
            }
            if (raw.size > maxBytes) {
                throw IOException("TinyASR model exceeds size limit ($maxBytes bytes): ${file.name}")
            }
            return raw
        }
    }
}
