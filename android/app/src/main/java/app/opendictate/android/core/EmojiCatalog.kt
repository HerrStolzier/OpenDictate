package app.opendictate.android.core

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.BreakIterator

/**
 * Loads OpenDictate's shared Unicode emoji table (`emoji.txt`, 8 categories 0..7),
 * maintains a bounded on-device recently-used list, provides German/English emoji search
 * and inline emoji-as-you-type / `:shortcode` matching, and computes grapheme lengths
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
     * Curated DACH (German + English) keyword -> emoji table powering both
     * emoji search in the panel and inline emoji suggestions (`feuer` / `:fire` -> `🔥`).
     */
    private val KEYWORD_TO_EMOJIS: Map<String, List<String>> = mapOf(
        // Emotions & faces
        "lachen" to listOf("😂", "🤣", "😀"),
        "lach" to listOf("😂", "😄"),
        "haha" to listOf("😂", "🤣"),
        "lol" to listOf("😂", "🤣"),
        "laugh" to listOf("😂", "😄"),
        "lächeln" to listOf("😊", "🙂", "😀"),
        "smile" to listOf("😊", "🙂"),
        "glücklich" to listOf("😊", "🥳", "😄"),
        "happy" to listOf("😊", "😄"),
        "freue" to listOf("😊", "🎉"),
        "liebe" to listOf("❤️", "😍", "🥰"),
        "love" to listOf("❤️", "😍", "🥰"),
        "herz" to listOf("❤️", "🧡", "💛", "💚", "💙"),
        "heart" to listOf("❤️", "💖"),
        "kuss" to listOf("😘", "💋"),
        "kiss" to listOf("😘", "💋"),
        "zwinker" to listOf("😉"),
        "wink" to listOf("😉"),
        "cool" to listOf("😎", "🤙"),
        "sonnenbrille" to listOf("😎"),
        "denken" to listOf("🤔"),
        "hmm" to listOf("🤔"),
        "think" to listOf("🤔"),
        "traurig" to listOf("😢", "😔", "😭"),
        "weinen" to listOf("😢", "😭"),
        "sad" to listOf("😢", "😔"),
        "wütend" to listOf("😠", "😡"),
        "sauer" to listOf("😠", "😤"),
        "angry" to listOf("😠", "😡"),
        "überrascht" to listOf("😮", "😲"),
        "wow" to listOf("😮", "🤩"),
        "müde" to listOf("😴", "🥱"),
        "schlafen" to listOf("😴", "🛏️"),
        "sleep" to listOf("😴"),
        "krank" to listOf("🤒", "🤧"),
        "party" to listOf("🥳", "🎉", "🎊"),
        "feiern" to listOf("🥳", "🎉", "🥂"),
        "geburtstag" to listOf("🎂", "🥳", "🎉", "🎁"),
        "birthday" to listOf("🎂", "🎉"),
        "augen" to listOf("👀", "🙄"),
        "eyes" to listOf("👀"),
        "peinlich" to listOf("😅", "😳"),
        "schwitz" to listOf("😅", "😓"),
        // Hands & gestures
        "danke" to listOf("🙏", "😊"),
        "thanks" to listOf("🙏", "👍"),
        "bitte" to listOf("🙏", "🥺"),
        "daumen" to listOf("👍", "👎"),
        "super" to listOf("👍", "🔥", "🎉"),
        "top" to listOf("👍", "🔝", "🔥"),
        "perfekt" to listOf("👌", "💯", "✅"),
        "ok" to listOf("👌", "👍", "✅"),
        "okay" to listOf("👌", "👍"),
        "klatschen" to listOf("👏"),
        "applaus" to listOf("👏"),
        "stark" to listOf("💪", "🔥"),
        "muskel" to listOf("💪"),
        "winken" to listOf("👋"),
        "hallo" to listOf("👋", "😊"),
        "hi" to listOf("👋"),
        "tschüss" to listOf("👋"),
        "ciao" to listOf("👋"),
        "peace" to listOf("✌️"),
        "protest" to listOf("✊"),
        // Fire, stars & reactions
        "feuer" to listOf("🔥"),
        "fire" to listOf("🔥"),
        "heiß" to listOf("🔥", "🥵"),
        "rakete" to listOf("🚀"),
        "rocket" to listOf("🚀"),
        "stern" to listOf("⭐️", "✨"),
        "star" to listOf("⭐️", "✨"),
        "funkeln" to listOf("✨"),
        "idee" to listOf("💡"),
        "idea" to listOf("💡"),
        "blitz" to listOf("⚡️"),
        "hundert" to listOf("💯"),
        "100" to listOf("💯"),
        "haken" to listOf("✅", "✔️"),
        "check" to listOf("✅"),
        "fertig" to listOf("✅", "🎉"),
        "done" to listOf("✅"),
        "falsch" to listOf("❌"),
        "nein" to listOf("❌", "👎"),
        "warnung" to listOf("⚠️"),
        "achtung" to listOf("⚠️", "❗️"),
        "frage" to listOf("❓", "🤔"),
        // Food & drink
        "kaffee" to listOf("☕️"),
        "coffee" to listOf("☕️"),
        "tee" to listOf("🍵", "☕️"),
        "bier" to listOf("🍺", "🍻"),
        "beer" to listOf("🍺", "🍻"),
        "prost" to listOf("🍻", "🥂"),
        "wein" to listOf("🍷", "🥂"),
        "sekt" to listOf("🥂", "🍾"),
        "pizza" to listOf("🍕"),
        "burger" to listOf("🍔"),
        "pommes" to listOf("🍟"),
        "brezel" to listOf("🥨"),
        "kuchen" to listOf("🍰", "🎂"),
        "apfel" to listOf("🍎", "🍏"),
        "essen" to listOf("🍽️", "🍕", "🍔"),
        "hunger" to listOf("😋", "🍕", "🍔"),
        "lecker" to listOf("😋", "🤤"),
        // Animals & weather
        "hund" to listOf("🐶", "🐕"),
        "dog" to listOf("🐶"),
        "katze" to listOf("🐱", "🐈"),
        "cat" to listOf("🐱"),
        "bär" to listOf("🐻"),
        "fuchs" to listOf("🦊"),
        "sonne" to listOf("☀️", "🌞"),
        "sun" to listOf("☀️"),
        "regen" to listOf("🌧️", "☔️"),
        "rain" to listOf("🌧️"),
        "schnee" to listOf("❄️", "⛄️"),
        "snow" to listOf("❄️"),
        "blume" to listOf("🌸", "🌻", "🌹"),
        "baum" to listOf("🌳", "🌲"),
        // Travel, work & objects
        "auto" to listOf("🚗"),
        "car" to listOf("🚗"),
        "zug" to listOf("🚆", "🚄"),
        "bahn" to listOf("🚆"),
        "flugzeug" to listOf("✈️"),
        "urlaub" to listOf("🏖️", "✈️", "🌴"),
        "fahrrad" to listOf("🚲"),
        "velo" to listOf("🚲"),
        "haus" to listOf("🏠"),
        "zuhause" to listOf("🏠", "🏡"),
        "berg" to listOf("🏔️", "⛰️"),
        "musik" to listOf("🎵", "🎶", "🎧"),
        "music" to listOf("🎵", "🎶"),
        "film" to listOf("🎬", "🍿"),
        "kino" to listOf("🎬", "🍿"),
        "fußball" to listOf("⚽️"),
        "sport" to listOf("🏃", "💪", "⚽️"),
        "handy" to listOf("📱"),
        "telefon" to listOf("📞", "📱"),
        "computer" to listOf("💻"),
        "laptop" to listOf("💻"),
        "arbeit" to listOf("💼", "💻"),
        "geld" to listOf("💶", "💰"),
        "euro" to listOf("💶"),
        "zeit" to listOf("⏰", "🕒"),
        "uhr" to listOf("🕒", "⏰"),
        "termin" to listOf("📅", "⏰"),
        "kalender" to listOf("📅"),
        "geschenk" to listOf("🎁"),
        "foto" to listOf("📷", "📸"),
        "mikro" to listOf("🎤"),
        "paket" to listOf("📦"),
        "schlüssel" to listOf("🔑"),
        // DACH flags
        "deutschland" to listOf("🇩🇪"),
        "germany" to listOf("🇩🇪"),
        "österreich" to listOf("🇦🇹"),
        "austria" to listOf("🇦🇹"),
        "schweiz" to listOf("🇨🇭"),
        "swiss" to listOf("🇨🇭"),
        "europa" to listOf("🇪🇺")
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

    /**
     * Suggests a single matching emoji for an inline word (`feuer` -> `🔥`) or shortcode (`:fire` -> `🔥`).
     */
    fun suggestForWord(word: String): String? {
        if (word.isEmpty()) return null
        val isShortcode = word.startsWith(":")
        val clean = (if (isShortcode) word.drop(1) else word).lowercase().trim()
        if (clean.length < 2) return null
        KEYWORD_TO_EMOJIS[clean]?.firstOrNull()?.let { return it }
        if (isShortcode && clean.length >= 2) {
            val prefixMatch = KEYWORD_TO_EMOJIS.entries.firstOrNull { it.key.startsWith(clean) }
            if (prefixMatch != null) return prefixMatch.value.firstOrNull()
        }
        return null
    }

    /**
     * Searches emojis by German/English keyword prefix or substring for the emoji search bar.
     */
    fun search(query: String, limit: Int = 24): List<String> {
        val clean = query.trim().removePrefix(":").lowercase()
        if (clean.isEmpty()) return emptyList()
        val exact = LinkedHashSet<String>(limit)
        KEYWORD_TO_EMOJIS[clean]?.let { exact.addAll(it) }
        for ((key, list) in KEYWORD_TO_EMOJIS) {
            if (key.startsWith(clean)) {
                exact.addAll(list)
                if (exact.size >= limit) return exact.take(limit)
            }
        }
        if (clean.length >= 3) {
            for ((key, list) in KEYWORD_TO_EMOJIS) {
                if (clean in key) {
                    exact.addAll(list)
                    if (exact.size >= limit) break
                }
            }
        }
        return exact.take(limit)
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
