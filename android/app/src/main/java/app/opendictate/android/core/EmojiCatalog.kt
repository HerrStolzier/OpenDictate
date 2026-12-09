package app.opendictate.android.core

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.BreakIterator

/**
 * Loads OpenDictate's shared Unicode emoji table (`emoji.txt`, 8 categories 0..7),
 * maintains a bounded on-device recently-used list, and computes grapheme lengths
 * so Backspace deletes multi-codepoint emoji sequences in one tap.
 */
object EmojiCatalog {
    const val CATEGORY_COUNT = 8
    const val RECENTS_LIMIT = 30

    /** Tab icons matching iOS EmojiPanel: Recents first, then the 8 Unicode groups. */
    val TAB_ICONS: List<String> = listOf("🕘", "😀", "🐻", "🍔", "⚽️", "🚗", "💡", "❤️", "🏳️")

    val TAB_LABELS_DE: List<String> = listOf(
        "Zuletzt verwendet",
        "Smileys & Personen",
        "Tiere & Natur",
        "Essen & Trinken",
        "Aktivität",
        "Reisen & Orte",
        "Objekte",
        "Symbole",
        "Flaggen"
    )

    /** Fallback emojis if the bundled emoji.txt asset is unavailable in a test build. */
    val FALLBACK_CATEGORIES: List<List<String>> = listOf(
        listOf("😀", "😂", "😊", "😍", "🤔", "😉", "😎", "🥳", "😢", "🙏", "👍", "👏", "🔥", "🎉", "✨", "💪"),
        listOf("🐶", "🐱", "🐻", "🦊", "🌿", "🌸", "☀️", "🌧️"),
        listOf("☕️", "🍺", "🍕", "🍔", "🥐", "🍎", "🍰", "🥨"),
        listOf("⚽️", "🏃", "🚴", "🎮", "🎵", "🎬", "🏆", "🎯"),
        listOf("🚗", "🚆", "✈️", "🚲", "🏠", "🏔️", "🌍", "📍"),
        listOf("💡", "📱", "💻", "⌨️", "🎤", "📷", "🔑", "📦"),
        listOf("❤️", "✅", "❌", "⭐️", "❗️", "❓", "➡️", "🔄"),
        listOf("🇩🇪", "🇦🇹", "🇨🇭", "🇪🇺", "🏳️")
    )

    /**
     * Parse tab-separated `<category_index>\t<emoji>` lines (ignoring `#` comments).
     * An optional [canRender] predicate filters out glyphs unsupported by the device font.
     */
    fun parse(input: InputStream, canRender: (String) -> Boolean = { true }): List<List<String>> {
        val groups = List(CATEGORY_COUNT) { mutableListOf<String>() }
        BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { reader ->
            reader.forEachLine { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab == line.lastIndex) return@forEachLine
                val index = line.substring(0, tab).toIntOrNull() ?: return@forEachLine
                if (index !in 0 until CATEGORY_COUNT) return@forEachLine
                val emoji = line.substring(tab + 1).trim()
                if (emoji.isNotEmpty() && canRender(emoji)) {
                    groups[index].add(emoji)
                }
            }
        }
        return if (groups.all { it.isEmpty() }) FALLBACK_CATEGORIES else groups
    }

    /** Record [emoji] at the front of the recents list, deduplicated and bounded to [limit]. */
    fun recordRecent(current: List<String>, emoji: String, limit: Int = RECENTS_LIMIT): List<String> {
        val trimmed = emoji.trim()
        if (trimmed.isEmpty() || limit <= 0) return current.take(limit.coerceAtLeast(0))
        val out = ArrayList<String>(limit)
        out.add(trimmed)
        for (item in current) {
            if (item != trimmed && out.size < limit) {
                out.add(item)
            }
        }
        return out
    }

    fun serializeRecents(recents: List<String>): String =
        recents.take(RECENTS_LIMIT).joinToString("\n")

    fun deserializeRecents(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(RECENTS_LIMIT)
            .toList()
    }

    /**
     * UTF-16 code-unit length of the last visible character/emoji cluster in [textBeforeCursor].
     * Ensures Backspace deletes surrogate pairs (`😀`), flags (`🇩🇪`), and ZWJ sequences (`👨‍👩‍👧‍👦`)
     * cleanly in a single tap instead of leaving broken half-surrogates.
     */
    fun lastGraphemeLength(textBeforeCursor: String): Int {
        if (textBeforeCursor.isEmpty()) return 1
        val it = BreakIterator.getCharacterInstance()
        it.setText(textBeforeCursor)
        val end = it.last()
        val start = it.previous()
        if (start == BreakIterator.DONE || end <= start) return 1
        return end - start
    }
}
