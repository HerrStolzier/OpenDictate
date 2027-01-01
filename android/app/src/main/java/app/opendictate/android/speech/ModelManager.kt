package app.opendictate.android.speech

import android.content.Context
import app.opendictate.android.core.KeyboardHealthMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Manages SHA-256-verified on-device models inside app-private storage (`filesDir/models/`),
 * plus automatic orphan cleanup so leftover `.bak-*` folders or interrupted `.part` downloads
 * never waste hundreds of megabytes on user devices.
 *
 * Downloads happen ONLY from MainActivity on explicit user action; the IME never opens
 * network connections.
 */
class ModelManager(private val context: Context) {

    data class RemoteFile(val name: String, val url: String, val bytes: Long, val sha256: String)

    val modelsRootDir: File get() = File(context.filesDir, "models")
    val speechDir: File get() = File(modelsRootDir, SPEECH_DIR_NAME)
    val tinyAsrDir: File get() = File(modelsRootDir, TINYASR_DIR_NAME)
    val typingLmDir: File get() = File(modelsRootDir, TYPING_LM_DIR_NAME)
    val bideRescorerDir: File get() = File(modelsRootDir, BIDE_RESCORER_DIR_NAME)

    fun isSpeechModelReady(): Boolean =
        File(speechDir, COMPLETE_MARKER).isFile &&
            REQUIRED_SPEECH_FILES.all { File(speechDir, it).isFile }

    fun isTinyAsrFilesPresent(): Boolean = resolveTinyAsrFiles(tinyAsrDir) != null

    fun isTinyAsrReady(): Boolean =
        isTinyAsrFilesPresent() && TinyAsrNativeEngine.isNativeRuntimeAvailable()

    fun isAnySpeechModelReady(): Boolean = isSpeechModelReady() || isTinyAsrReady()

    fun isTypingLmReady(): Boolean =
        File(typingLmDir, TYPING_LM_ONNX).isFile &&
            (File(typingLmDir, TOKENIZER_JSON).isFile || File(typingLmDir, VOCAB_TSV).isFile)

    fun hasExactTypingLmTokenizer(): Boolean =
        File(typingLmDir, TYPING_LM_ONNX).isFile && File(typingLmDir, TOKENIZER_JSON).isFile

    fun isBiDeRescorerReady(): Boolean =
        File(bideRescorerDir, BIDE_RESCORER_ONNX).isFile && File(bideRescorerDir, TOKENIZER_JSON).isFile

    fun inspectTypingLmHealth(): KeyboardHealthMonitor.TypingLmState {
        val onnx = File(typingLmDir, TYPING_LM_ONNX)
        if (!onnx.isFile) return KeyboardHealthMonitor.TypingLmState.NOT_INSTALLED
        if (File(typingLmDir, TOKENIZER_JSON).isFile) {
            return KeyboardHealthMonitor.TypingLmState.READY_EXACT_BPE
        }
        if (File(typingLmDir, VOCAB_TSV).isFile) {
            return KeyboardHealthMonitor.TypingLmState.DEGRADED_MISSING_MERGES
        }
        return KeyboardHealthMonitor.TypingLmState.LOAD_FAILED
    }

    fun deleteSpeechModel() {
        speechDir.deleteRecursively()
    }

    fun deleteTypingLm() {
        typingLmDir.deleteRecursively()
    }

    /**
     * Automatically deletes dead backup folders (e.g. `*.bak-*`), unknown legacy model directories,
     * and stale `.part` temp files older than 1 hour. Returns total bytes reclaimed.
     */
    fun cleanupOrphans(nowMs: Long = System.currentTimeMillis()): Long {
        val root = modelsRootDir
        if (!root.isDirectory) return 0L
        val allowedDirs = setOf(
            SPEECH_DIR_NAME,
            TINYASR_DIR_NAME,
            TYPING_LM_DIR_NAME,
            BIDE_RESCORER_DIR_NAME
        )
        var freedBytes = 0L

        for (child in root.listFiles().orEmpty()) {
            if (child.name !in allowedDirs) {
                val bytes = directoryBytes(child)
                if (child.deleteRecursively()) {
                    freedBytes += bytes
                }
                continue
            }
            for (inner in child.listFiles().orEmpty()) {
                val isStalePart = inner.isFile &&
                    inner.name.startsWith(".") &&
                    inner.name.endsWith(".part") &&
                    (nowMs - inner.lastModified() > STALE_PART_MAX_AGE_MS)
                if (isStalePart) {
                    val len = inner.length()
                    if (inner.delete()) {
                        freedBytes += len
                    }
                }
            }
        }
        return freedBytes
    }

    fun loadSpeechManifest(): List<RemoteFile> = loadManifestSection("speech")

    fun loadTypingLmManifest(): List<RemoteFile> =
        runCatching { loadManifestSection("typing_lm") }.getOrDefault(emptyList())

    private fun loadManifestSection(sectionKey: String): List<RemoteFile> {
        val raw = context.assets.open("local-models-manifest.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)
        if (!root.has(sectionKey)) return emptyList()
        val section = root.getJSONObject(sectionKey)
        val baseUrl = section.optString("base_url", "").trimEnd('/')
        if (baseUrl.isEmpty() || !section.has("files")) return emptyList()
        val filesObj = section.getJSONObject("files")
        val out = ArrayList<RemoteFile>()
        for (name in filesObj.keys()) {
            val meta = filesObj.getJSONObject(name)
            out.add(
                RemoteFile(
                    name = name,
                    url = "$baseUrl/$name",
                    bytes = meta.getLong("bytes"),
                    sha256 = meta.getString("sha256").lowercase()
                )
            )
        }
        return out.sortedBy { it.bytes }
    }

    suspend fun downloadSpeechModel(
        onProgress: (fileName: String, doneBytes: Long, totalBytes: Long) -> Unit
    ) = downloadBundle(loadSpeechManifest(), speechDir, writeMarker = true, onProgress = onProgress)

    suspend fun downloadTypingLm(
        onProgress: (fileName: String, doneBytes: Long, totalBytes: Long) -> Unit
    ) {
        val files = loadTypingLmManifest()
        if (files.isEmpty()) {
            throw IOException("Satzmodell-Download ist im Manifest noch nicht hinterlegt.")
        }
        downloadBundle(files, typingLmDir, writeMarker = true, onProgress = onProgress)
    }

    private suspend fun downloadBundle(
        files: List<RemoteFile>,
        targetDir: File,
        writeMarker: Boolean,
        onProgress: (fileName: String, doneBytes: Long, totalBytes: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val totalBytes = files.sumOf { it.bytes }
        var finishedPrior = 0L

        targetDir.mkdirs()
        if (writeMarker) {
            File(targetDir, COMPLETE_MARKER).delete()
        }

        for (item in files) {
            val dest = File(targetDir, item.name)
            if (dest.isFile && dest.length() == item.bytes && sha256(dest) == item.sha256) {
                finishedPrior += item.bytes
                onProgress(item.name, finishedPrior, totalBytes)
                continue
            }
            val tmp = File(targetDir, ".${item.name}.part")
            tmp.delete()
            try {
                downloadAndVerify(item, tmp) { cur ->
                    onProgress(item.name, finishedPrior + cur, totalBytes)
                }
                if (!tmp.renameTo(dest)) {
                    throw IOException("Datei konnte nicht gespeichert werden: ${item.name}")
                }
                finishedPrior += item.bytes
            } catch (exc: Exception) {
                tmp.delete()
                throw exc
            }
        }
        if (writeMarker) {
            File(targetDir, COMPLETE_MARKER).writeText("ok\n", Charsets.UTF_8)
        }
    }

    private fun downloadAndVerify(item: RemoteFile, tmp: File, onBytes: (Long) -> Unit) {
        val conn = (URL(item.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("Download fehlgeschlagen (HTTP $code) für ${item.name}")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            val buf = ByteArray(65_536)
            conn.getInputStream().use { input ->
                java.io.FileOutputStream(tmp).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        written += n
                        onBytes(written)
                    }
                }
            }
            if (written != item.bytes) {
                throw IOException("Größe weicht ab bei ${item.name} ($written != ${item.bytes})")
            }
            val gotHash = digest.digest().joinToString("") { "%02x".format(it) }
            if (gotHash != item.sha256) {
                throw IOException("SHA-256 stimmt nicht bei ${item.name}")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65_536)
        java.io.FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val SPEECH_DIR_NAME = "parakeet-tdt-0.6b-v3-int8"
        const val TINYASR_DIR_NAME = "tinyasr-dach-v1"
        const val TYPING_LM_DIR_NAME = "dach-typing-lm-v1"
        const val BIDE_RESCORER_DIR_NAME = "dach-bide-rescorer-v1"
        const val TYPING_LM_ONNX = "opendictate_typing_lm_int8.onnx"
        const val BIDE_RESCORER_ONNX = "opendictate_bide_48m_int8.onnx"
        const val TOKENIZER_JSON = "tokenizer.json"
        const val VOCAB_TSV = "vocab.tsv"
        private const val COMPLETE_MARKER = ".complete"
        private const val STALE_PART_MAX_AGE_MS = 3_600_000L

        private val TINYASR_MODEL_CANDIDATES = listOf(
            "opendictate-tinyasr-dach-v2.tzf.gz",
            "opendictate-tinyasr-dach-v2-schweiz.tzf.gz",
            "opendictate-tinyasr-dach-en-v2.tzf.gz",
            "opendictate-dach-v2.tzf.gz",
            "opendictate-tinyasr-dach-v2.tzf",
            "opendictate-dach-v1-qat.tzf.gz",
            "opendictate-dach-v1.tzf.gz",
            "opendictate-dach-v1-qat.tzf",
            "opendictate-dach-v1.tzf",
            "model.tzf.gz",
            "model.tzf"
        )
        private val TINYASR_VAD_CANDIDATES = listOf(
            "silero_vad.onnx.gz",
            "silero_vad.onnx"
        )
        private val TINYASR_PARA_CANDIDATES = listOf(
            "tinypar.tpar.gz",
            "tinypar.tpar"
        )

        fun resolveTinyAsrFiles(dir: File): Triple<File, File, File?>? {
            if (!dir.isDirectory) return null
            val asr = TINYASR_MODEL_CANDIDATES
                .map { File(dir, it) }
                .firstOrNull { it.isFile && it.length() > 0L } ?: return null
            val vad = TINYASR_VAD_CANDIDATES
                .map { File(dir, it) }
                .firstOrNull { it.isFile && it.length() > 0L } ?: return null
            val para = TINYASR_PARA_CANDIDATES
                .map { File(dir, it) }
                .firstOrNull { it.isFile && it.length() > 0L }
            return Triple(asr, vad, para)
        }

        private val REQUIRED_SPEECH_FILES = listOf(
            "nemo128.onnx",
            "encoder-model.int8.onnx",
            "decoder_joint-model.int8.onnx",
            "vocab.txt"
        )

        private fun directoryBytes(target: File): Long {
            if (target.isFile) return target.length()
            if (!target.isDirectory) return 0L
            var sum = 0L
            for (child in target.listFiles().orEmpty()) {
                sum += directoryBytes(child)
            }
            return sum
        }
    }
}
