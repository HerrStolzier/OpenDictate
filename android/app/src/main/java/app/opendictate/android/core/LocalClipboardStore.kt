package app.opendictate.android.core

/**
 * 100% local, RAM-only, bounded clipboard history for the OpenDictate keyboard.
 *
 * Keeps at most [MAX_ITEMS] recent plain-text clips for at most [TTL_MS] (60 minutes),
 * skips sensitive/password clips, and never writes clipboard history to disk or logs.
 */
class LocalClipboardStore(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    data class ClipEntry(
        val text: String,
        val copiedAtMs: Long
    )

    private val entries = ArrayDeque<ClipEntry>(MAX_ITEMS)

    fun record(text: String?, isSensitive: Boolean = false) {
        if (isSensitive || text.isNullOrBlank()) return
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_CLIP_CHARS) return
        val now = clockMs()
        pruneExpired(now)
        entries.removeAll { it.text == trimmed }
        entries.addFirst(ClipEntry(trimmed, now))
        while (entries.size > MAX_ITEMS) {
            entries.removeLast()
        }
    }

    /** Returns the most recent clip if copied within [RECENT_CHIP_WINDOW_MS] (60 s) for 1-tap strip paste. */
    fun justCopied(): ClipEntry? {
        val now = clockMs()
        pruneExpired(now)
        val first = entries.firstOrNull() ?: return null
        return if (now - first.copiedAtMs <= RECENT_CHIP_WINDOW_MS) first else null
    }

    fun listValid(): List<ClipEntry> {
        pruneExpired(clockMs())
        return entries.toList()
    }

    fun remove(text: String) {
        entries.removeAll { it.text == text }
    }

    fun clear() {
        entries.clear()
    }

    private fun pruneExpired(now: Long) {
        while (entries.isNotEmpty() && (now - entries.last().copiedAtMs) > TTL_MS) {
            entries.removeLast()
        }
    }

    companion object {
        const val MAX_ITEMS = 15
        const val MAX_CLIP_CHARS = 2_000
        const val TTL_MS = 60L * 60L * 1000L // 60 minutes
        const val RECENT_CHIP_WINDOW_MS = 60L * 1000L // 60 seconds
    }
}
