package app.opendictate.android.core

import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Strictly opt-in GIF client talking ONLY to OpenDictate's zero-log privacy proxy
 * (`https://gifs.opendictate.app`) — NEVER directly to Giphy, Tenor, or Klipy CDNs.
 *
 * Also manages a bounded local LRU disk cache (`<= 24 MB`) so downloaded GIFs can be
 * committed via `FileProvider` + `InputConnectionCompat.commitContent` without re-fetching.
 */
class GifSearchClient(
    private val cacheDir: File,
    private val baseUrl: String = DEFAULT_PROXY_BASE_URL
) {

    data class GifResult(
        val id: String,
        val title: String,
        val previewUrl: String,
        val gifUrl: String,
        val width: Int,
        val height: Int
    )

    sealed class SearchResponse {
        data class Success(val items: List<GifResult>, val attribution: String) : SearchResponse()
        data object ProxyNotConfiguredYet : SearchResponse()
        data class NetworkError(val messageDe: String) : SearchResponse()
    }

    init {
        cacheDir.mkdirs()
    }

    fun fetchTrending(limit: Int = 18): SearchResponse {
        val cleanBase = baseUrl.trimEnd('/')
        return executeJsonQuery("$cleanBase/v1/trending?limit=$limit&locale=de_DE")
    }

    fun search(query: String, limit: Int = 18): SearchResponse {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return fetchTrending(limit)
        val encoded = URLEncoder.encode(trimmed.take(64), "UTF-8")
        val cleanBase = baseUrl.trimEnd('/')
        return executeJsonQuery("$cleanBase/v1/search?q=$encoded&limit=$limit&locale=de_DE")
    }

    /**
     * Downloads (or returns cached) `.gif` bytes strictly from the `gifs.opendictate.app` proxy host.
     * Refuses any URL outside the configured proxy origin so client IPs can never leak!
     */
    fun downloadMediaToCache(mediaUrl: String, cacheKey: String): File? {
        if (!isSameOriginAsProxy(mediaUrl)) return null
        val safeName = cacheKey.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(48)
        val target = File(cacheDir, "$safeName.gif")
        if (target.isFile && target.length() > 64L) {
            target.setLastModified(System.currentTimeMillis())
            return target
        }

        val conn = (URL(mediaUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "image/gif,image/webp,image/*")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val tmp = File(cacheDir, ".$safeName.gif.tmp")
            var total = 0L
            val buf = ByteArray(16_384)
            conn.getInputStream().use { input ->
                FileOutputStream(tmp).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_SINGLE_GIF_BYTES) {
                            tmp.delete()
                            return null
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
            if (total < 64L) {
                tmp.delete()
                return null
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            pruneCacheIfNeeded()
            target
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    internal fun isSameOriginAsProxy(candidateUrl: String): Boolean {
        return runCatching {
            val p = URL(baseUrl)
            val c = URL(candidateUrl)
            c.protocol.equals(p.protocol, ignoreCase = true) &&
                c.host.equals(p.host, ignoreCase = true) &&
                c.port == p.port
        }.getOrDefault(false)
    }

    private fun executeJsonQuery(endpoint: String): SearchResponse {
        val conn = runCatching {
            (URL(endpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 10_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
            }
        }.getOrNull() ?: return SearchResponse.NetworkError("GIF-Proxy aktuell nicht erreichbar.")

        return try {
            val code = conn.responseCode
            if (code == 503) {
                return SearchResponse.ProxyNotConfiguredYet
            }
            if (code !in 200..299) {
                return SearchResponse.NetworkError("GIF-Proxy meldet Status $code.")
            }
            val body = conn.getInputStream().bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseSearchJson(body)
        } catch (_: Exception) {
            SearchResponse.ProxyNotConfiguredYet
        } finally {
            conn.disconnect()
        }
    }

    internal fun parseSearchJson(jsonText: String): SearchResponse {
        return runCatching {
            val trimmed = jsonText.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
                return SearchResponse.NetworkError("Ungültige Antwort vom GIF-Proxy.")
            }
            val attribution = extractJsonString(trimmed, "attribution") ?: "Powered by KLIPY"
            val itemsIdx = trimmed.indexOf("\"items\"")
            val out = ArrayList<GifResult>(18)
            if (itemsIdx >= 0) {
                val arrStart = trimmed.indexOf('[', itemsIdx)
                val arrEnd = findMatchingBracket(trimmed, arrStart, '[', ']')
                if (arrStart >= 0 && arrEnd > arrStart) {
                    var cursor = arrStart + 1
                    while (cursor < arrEnd) {
                        val objStart = trimmed.indexOf('{', cursor)
                        if (objStart < 0 || objStart >= arrEnd) break
                        val objEnd = findMatchingBracket(trimmed, objStart, '{', '}')
                        if (objEnd < 0 || objEnd > arrEnd) break
                        val slice = trimmed.substring(objStart, objEnd + 1)
                        val id = extractJsonString(slice, "id").orEmpty()
                        val preview = extractJsonString(slice, "preview_url").orEmpty()
                        val full = extractJsonString(slice, "gif_url").orEmpty()
                        if (id.isNotEmpty() && isSameOriginAsProxy(preview) && isSameOriginAsProxy(full)) {
                            out.add(
                                GifResult(
                                    id = id,
                                    title = extractJsonString(slice, "title") ?: "GIF",
                                    previewUrl = preview,
                                    gifUrl = full,
                                    width = (extractJsonInt(slice, "width") ?: 240).coerceAtLeast(60),
                                    height = (extractJsonInt(slice, "height") ?: 180).coerceAtLeast(60)
                                )
                            )
                        }
                        cursor = objEnd + 1
                    }
                }
            }
            SearchResponse.Success(out, attribution)
        }.getOrElse {
            SearchResponse.NetworkError("Ungültige Antwort vom GIF-Proxy.")
        }
    }

    private fun findMatchingBracket(s: String, openIdx: Int, openCh: Char, closeCh: Char): Int {
        if (openIdx < 0 || openIdx >= s.length || s[openIdx] != openCh) return -1
        var depth = 0
        var inStr = false
        var esc = false
        for (i in openIdx until s.length) {
            val ch = s[i]
            if (inStr) {
                if (esc) {
                    esc = false
                } else if (ch == '\\') {
                    esc = true
                } else if (ch == '"') {
                    inStr = false
                }
            } else {
                when (ch) {
                    '"' -> inStr = true
                    openCh -> depth++
                    closeCh -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
        }
        return -1
    }

    private fun extractJsonString(objSlice: String, key: String): String? {
        val needle = "\"$key\""
        val kIdx = objSlice.indexOf(needle)
        if (kIdx < 0) return null
        val colon = objSlice.indexOf(':', kIdx + needle.length)
        if (colon < 0) return null
        var i = colon + 1
        while (i < objSlice.length && objSlice[i].isWhitespace()) i++
        if (i >= objSlice.length || objSlice[i] != '"') return null
        i++
        val sb = StringBuilder()
        var esc = false
        while (i < objSlice.length) {
            val ch = objSlice[i++]
            if (esc) {
                when (ch) {
                    '"', '\\', '/' -> sb.append(ch)
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    'r' -> sb.append('\r')
                    'u' -> if (i + 4 <= objSlice.length) {
                        objSlice.substring(i, i + 4).toIntOrNull(16)?.let { sb.append(it.toChar()) }
                        i += 4
                    }
                    else -> sb.append(ch)
                }
                esc = false
            } else if (ch == '\\') {
                esc = true
            } else if (ch == '"') {
                return sb.toString()
            } else {
                sb.append(ch)
            }
        }
        return null
    }

    private fun extractJsonInt(objSlice: String, key: String): Int? {
        val needle = "\"$key\""
        val kIdx = objSlice.indexOf(needle)
        if (kIdx < 0) return null
        val colon = objSlice.indexOf(':', kIdx + needle.length)
        if (colon < 0) return null
        var i = colon + 1
        while (i < objSlice.length && objSlice[i].isWhitespace()) i++
        val start = i
        while (i < objSlice.length && (objSlice[i].isDigit() || objSlice[i] == '-')) i++
        return if (i > start) objSlice.substring(start, i).toIntOrNull() else null
    }

    private fun pruneCacheIfNeeded() {
        val files = cacheDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }.orEmpty()
        var accBytes = 0L
        for (f in files) {
            accBytes += f.length()
            if (accBytes > MAX_CACHE_BYTES) {
                f.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_PROXY_BASE_URL = "https://gifs.opendictate.app"
        private const val MAX_SINGLE_GIF_BYTES = 8L * 1024L * 1024L
        private const val MAX_CACHE_BYTES = 24L * 1024L * 1024L
    }
}
