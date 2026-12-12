package app.opendictate.android.speech

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Manages SHA-256-verified on-device models inside app-private storage (`filesDir/models/`).
 * Downloads happen ONLY from MainActivity on explicit user action; the IME never opens
 * network connections.
 */
class ModelManager(private val context: Context) {

    data class RemoteFile(val name: String, val url: String, val bytes: Long, val sha256: String)

    val speechDir: File get() = File(context.filesDir, "models/parakeet-tdt-0.6b-v3-int8")
    val typingLmDir: File get() = File(context.filesDir, "models/dach-typing-lm-v1")

    fun isSpeechModelReady(): Boolean = File(speechDir, COMPLETE_MARKER).isFile

    fun isTypingLmReady(): Boolean =
        File(typingLmDir, "opendictate_typing_lm_int8.onnx").isFile &&
            (File(typingLmDir, "tokenizer.json").isFile || File(typingLmDir, "vocab.tsv").isFile)

    fun deleteSpeechModel() {
        speechDir.deleteRecursively()
    }

    fun deleteTypingLm() {
        typingLmDir.deleteRecursively()
    }

    fun loadSpeechManifest(): List<RemoteFile> {
        val raw = context.assets.open("local-models-manifest.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)
        val speech = root.getJSONObject("speech")
        val baseUrl = speech.getString("base_url").trimEnd('/')
        val filesObj = speech.getJSONObject("files")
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
    ) = withContext(Dispatchers.IO) {
        val files = loadSpeechManifest()
        val totalBytes = files.sumOf { it.bytes }
        var finishedPrior = 0L

        speechDir.mkdirs()
        File(speechDir, COMPLETE_MARKER).delete()

        for (item in files) {
            val dest = File(speechDir, item.name)
            if (dest.isFile && dest.length() == item.bytes && sha256(dest) == item.sha256) {
                finishedPrior += item.bytes
                onProgress(item.name, finishedPrior, totalBytes)
                continue
            }
            val tmp = File(speechDir, ".${item.name}.part")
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
        File(speechDir, COMPLETE_MARKER).writeText("ok\n", Charsets.UTF_8)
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
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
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
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val COMPLETE_MARKER = ".complete"
    }
}
