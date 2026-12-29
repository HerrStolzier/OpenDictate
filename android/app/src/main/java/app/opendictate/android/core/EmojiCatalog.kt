package app.opendictate.android.core

import android.content.res.AssetManager
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.BreakIterator
import java.util.zip.GZIPInputStream

/**
 * Loads OpenDictate's shared Unicode CLDR German/DACH + English emoji & skin-tone catalog
 * (`emoji-cldr-de.tsv.gz`, 1,923 base emojis, 332 skin-tone groups, 21,831 localized keywords),
 * with full backward compatibility for plain `emoji.txt`.
 *
 * All search, skin-tone variant lookup, and recents stay 100% on-device with zero network access.
 */
object EmojiCatalog {
    const val CATEGORY_COUNT = 8
    const val RECENTS_LIMIT = 36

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

    data class EmojiEntry(
        val category: Int,
        val base: String,
        val ttsDe: String,
        val keywords: List<String>,
        val skinToneVariants: List<String>
    )

    class LoadedCatalog(
        val categories: List<List<String>>,
        val entriesByBase: Map<String, EmojiEntry>,
        val allEntries: List<EmojiEntry>
    ) {
        private val tokenIndex: Map<String, List<EmojiEntry>>

        init {
            val idx = HashMap<String, MutableList<EmojiEntry>>(4096)
            for (entry in allEntries) {
                for (kw in entry.keywords) {
                    idx.getOrPut(kw) { ArrayList(4) }.add(entry)
                    if (' ' in kw) {
                        for (word in kw.split(' ')) {
                            if (word.length >= 2) {
                                val bucket = idx.getOrPut(word) { ArrayList(4) }
                                if (entry !in bucket) bucket.add(entry)
                            }
                        }
                    }
                }
            }
            tokenIndex = idx
        }

        fun variantsFor(emojiOrVariant: String): List<String> {
            val direct = entriesByBase[emojiOrVariant] ?: entriesByBase[stripVs16(emojiOrVariant)]
            if (direct != null) return direct.skinToneVariants
            val stripped = stripVs16(stripSkinTones(emojiOrVariant))
            return entriesByBase[stripped]?.skinToneVariants.orEmpty()
        }

        fun baseFor(emojiOrVariant: String): String {
            val direct = entriesByBase[emojiOrVariant] ?: entriesByBase[stripVs16(emojiOrVariant)]
            if (direct != null) return direct.base
            val stripped = stripVs16(stripSkinTones(emojiOrVariant))
            return entriesByBase[stripped]?.base ?: emojiOrVariant
        }

        fun labelFor(emoji: String): String =
            entriesByBase[emoji]?.ttsDe ?: entriesByBase[stripVs16(emoji)]?.ttsDe ?: emoji

        fun search(query: String, limit: Int = 48): List<String> {
            val clean = query.trim().removePrefix(":").lowercase()
            if (clean.isEmpty() || limit <= 0) return emptyList()
            val results = LinkedHashSet<String>(limit)

            // 0. Priority curated DACH keyword hits first ("feuer" -> "🔥", "danke" -> "🙏").
            KEYWORD_TO_EMOJIS[clean]?.forEach { e ->
                if (results.size < limit) results.add(e)
            }

            // 1. Exact keyword & exact word-token matches in CLDR German/DACH/English index.
            tokenIndex[clean]?.forEach { entry ->
                if (results.size < limit) results.add(entry.base)
            }
            if (results.size >= limit) return results.toList()

            // 2. Multi-word query ("daumen drücken", "keine ahnung") or prefix matches ("kaf" -> "kaffee").
            val queryParts = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (queryParts.size >= 2) {
                for (entry in allEntries) {
                    val matchesAll = queryParts.all { part ->
                        entry.keywords.any { kw -> kw.contains(part) }
                    }
                    if (matchesAll) {
                        results.add(entry.base)
                        if (results.size >= limit) return results.toList()
                    }
                }
            }

            for ((kw, list) in KEYWORD_TO_EMOJIS) {
                if (kw.startsWith(clean)) {
                    for (e in list) {
                        results.add(e)
                        if (results.size >= limit) return results.toList()
                    }
                }
            }

            for (entry in allEntries) {
                if (entry.keywords.any { kw -> kw.startsWith(clean) || kw.split(' ').any { w -> w.startsWith(clean) } }) {
                    results.add(entry.base)
                    if (results.size >= limit) return results.toList()
                }
            }

            // 3. Substring matches for queries >= 3 chars ("schnitz" -> "schnitzel", "augenroll" -> "augenrollen").
            if (clean.length >= 3) {
                for (entry in allEntries) {
                    if (entry.keywords.any { clean in it }) {
                        results.add(entry.base)
                        if (results.size >= limit) break
                    }
                }
            }
            return results.toList()
        }
    }

    @Volatile
    private var activeCatalog: LoadedCatalog? = null

    fun installActiveCatalog(catalog: LoadedCatalog) {
        activeCatalog = catalog
    }

    fun currentCatalog(): LoadedCatalog? = activeCatalog

    /** Fallback emojis if the bundled assets are unavailable in an isolated unit test. */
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
     * Curated DACH (German + English) high-confidence keyword -> emoji table powering
     * inline emoji suggestions while typing (`feuer` / `:fire` -> `🔥`) and top search hits.
     */
    private val KEYWORD_TO_EMOJIS: Map<String, List<String>> = mapOf(
        "lachen" to listOf("😂", "🤣", "😀"),
        "lach" to listOf("😂", "😄"),
        "haha" to listOf("😂", "🤣"),
        "lol" to listOf("😂", "🤣"),
        "rofl" to listOf("🤣", "😂"),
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
        "bussi" to listOf("😘", "🥰"),
        "kiss" to listOf("😘", "💋"),
        "umarmung" to listOf("🤗"),
        "zwinker" to listOf("😉"),
        "wink" to listOf("😉"),
        "cool" to listOf("😎", "🤙"),
        "sonnenbrille" to listOf("😎"),
        "denken" to listOf("🤔"),
        "hmm" to listOf("🤔"),
        "think" to listOf("🤔"),
        "augenrollen" to listOf("🙄"),
        "schulterzucken" to listOf("🤷"),
        "egal" to listOf("🤷"),
        "facepalm" to listOf("🤦"),
        "kotzen" to listOf("🤮", "🤢"),
        "totenkopf" to listOf("💀", "☠️"),
        "skull" to listOf("💀"),
        "traurig" to listOf("😢", "😔", "😭"),
        "weinen" to listOf("😢", "😭"),
        "sad" to listOf("😢", "😔"),
        "wütend" to listOf("😠", "😡"),
        "sauer" to listOf("😠", "😤"),
        "angry" to listOf("😠", "😡"),
        "überrascht" to listOf("😮", "😲"),
        "wow" to listOf("😮", "🤩", "🤯"),
        "müde" to listOf("😴", "🥱"),
        "schlafen" to listOf("😴", "🛏️"),
        "sleep" to listOf("😴"),
        "krank" to listOf("🤒", "🤧"),
        "party" to listOf("🥳", "🎉", "🎊"),
        "feiern" to listOf("🥳", "🎉", "🥂"),
        "feierabend" to listOf("🍻", "🥳", "🛋️"),
        "geburtstag" to listOf("🎂", "🥳", "🎉", "🎁"),
        "birthday" to listOf("🎂", "🎉"),
        "augen" to listOf("👀", "🙄"),
        "eyes" to listOf("👀"),
        "peinlich" to listOf("😅", "😳", "🤦"),
        "schwitz" to listOf("😅", "😓"),
        "danke" to listOf("🙏", "😊"),
        "thanks" to listOf("🙏", "👍"),
        "bitte" to listOf("🙏", "🥺"),
        "daumen" to listOf("👍", "🤞", "👎"),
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
        "kaffee" to listOf("☕️"),
        "coffee" to listOf("☕️"),
        "tee" to listOf("🍵", "☕️"),
        "bier" to listOf("🍺", "🍻"),
        "beer" to listOf("🍺", "🍻"),
        "prost" to listOf("🍻", "🥂", "🍺"),
        "wein" to listOf("🍷", "🥂"),
        "sekt" to listOf("🥂", "🍾"),
        "pizza" to listOf("🍕"),
        "burger" to listOf("🍔"),
        "pommes" to listOf("🍟"),
        "brezel" to listOf("🥨"),
        "schnitzel" to listOf("🍖", "🍽️"),
        "kuchen" to listOf("🍰", "🎂"),
        "apfel" to listOf("🍎", "🍏"),
        "essen" to listOf("🍽️", "🍕", "🍔"),
        "hunger" to listOf("😋", "🍕", "🍔"),
        "lecker" to listOf("😋", "🤤"),
        "hund" to listOf("🐶", "🐕"),
        "dog" to listOf("🐶"),
        "katze" to listOf("🐱", "🐈"),
        "cat" to listOf("🐱"),
        "einhorn" to listOf("🦄"),
        "bär" to listOf("🐻"),
        "fuchs" to listOf("🦊"),
        "sonne" to listOf("☀️", "🌞"),
        "sun" to listOf("☀️"),
        "regen" to listOf("🌧️", "☔️"),
        "regenbogen" to listOf("🌈"),
        "rain" to listOf("🌧️"),
        "schnee" to listOf("❄️", "⛄️"),
        "snow" to listOf("❄️"),
        "blume" to listOf("🌸", "🌻", "🌹"),
        "baum" to listOf("🌳", "🌲"),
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
        "deutschland" to listOf("🇩🇪"),
        "germany" to listOf("🇩🇪"),
        "österreich" to listOf("🇦🇹"),
        "austria" to listOf("🇦🇹"),
        "schweiz" to listOf("🇨🇭"),
        "swiss" to listOf("🇨🇭"),
        "europa" to listOf("🇪🇺")
    )

    /**
     * Opens the bundled CLDR catalog from Android [AssetManager], handling Android aapt's
     * automatic `.gz` extension stripping (`emoji-cldr-de.tsv` vs `emoji-cldr-de.tsv.gz`).
     */
    fun openBundledAsset(assets: AssetManager): InputStream =
        runCatching { assets.open("emoji-cldr-de.tsv.gz") }
            .getOrElse { assets.open("emoji-cldr-de.tsv") }

    /**
     * Parse gzipped (or aapt-decompressed plain UTF-8) CLDR catalog `emoji-cldr-de.tsv(.gz)`
     * (`cat\tbase\tttsDe\tkw1|kw2\tvar1,var2`) into a rich [LoadedCatalog] and install it
     * as the active search/variant index.
     */
    fun parseCldrGzip(gzipInput: InputStream, canRender: (String) -> Boolean = { true }): LoadedCatalog {
        val groups = List(CATEGORY_COUNT) { mutableListOf<String>() }
        val byBase = LinkedHashMap<String, EmojiEntry>(2048)
        val all = ArrayList<EmojiEntry>(2048)

        val buffered = BufferedInputStream(gzipInput)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        val decodedStream: InputStream = if (b0 == 0x1F && b1 == 0x8B) {
            GZIPInputStream(buffered)
        } else {
            buffered
        }

        BufferedReader(InputStreamReader(decodedStream, StandardCharsets.UTF_8)).use { reader ->
            reader.forEachLine { raw ->
                if (raw.isEmpty() || raw.startsWith("#")) return@forEachLine
                val parts = raw.split('\t')
                if (parts.size < 4) return@forEachLine
                val cat = parts[0].toIntOrNull() ?: return@forEachLine
                if (cat !in 0 until CATEGORY_COUNT) return@forEachLine
                val base = parts[1].trim()
                if (base.isEmpty() || !canRender(base)) return@forEachLine
                val tts = parts[2].trim().ifEmpty { base }
                val kws = parts[3].split('|').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                val variants = if (parts.size >= 5 && parts[4].isNotBlank()) {
                    parts[4].split(',').map { it.trim() }.filter { it.isNotEmpty() && canRender(it) }
                } else {
                    emptyList()
                }
                val entry = EmojiEntry(cat, base, tts, kws, variants)
                groups[cat].add(base)
                byBase[base] = entry
                byBase[stripVs16(base)] = entry
                all.add(entry)
            }
        }
        val finalGroups = if (groups.all { it.isEmpty() }) FALLBACK_CATEGORIES else groups
        val catalog = LoadedCatalog(finalGroups, byBase, all)
        activeCatalog = catalog
        return catalog
    }

    /**
     * Parse legacy tab-separated `<category_index>\t<emoji>` lines (`emoji.txt`).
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
            return activeCatalog?.search(clean, limit = 1)?.firstOrNull()
        }
        return null
    }

    /**
     * Searches emojis across all 21,831 CLDR German/DACH/English keywords (falling back to curated table).
     */
    fun search(query: String, limit: Int = 36): List<String> {
        val loaded = activeCatalog
        if (loaded != null) {
            return loaded.search(query, limit = limit)
        }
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

    fun variantsFor(emoji: String): List<String> =
        activeCatalog?.variantsFor(emoji).orEmpty()

    fun baseFor(emoji: String): String =
        activeCatalog?.baseFor(emoji) ?: stripSkinTones(emoji)

    fun labelFor(emoji: String): String =
        activeCatalog?.labelFor(emoji) ?: emoji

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

    fun serializePreferredVariants(preferred: Map<String, String>): String =
        preferred.entries.joinToString("\n") { "${it.key}\t${it.value}" }

    fun deserializePreferredVariants(raw: String?): MutableMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (raw.isNullOrBlank()) return out
        for (line in raw.lineSequence()) {
            val tab = line.indexOf('\t')
            if (tab > 0 && tab < line.lastIndex) {
                val base = line.substring(0, tab).trim()
                val chosen = line.substring(tab + 1).trim()
                if (base.isNotEmpty() && chosen.isNotEmpty()) {
                    out[base] = chosen
                }
            }
        }
        return out
    }

    /**
     * UTF-16 code-unit length of the last visible character/emoji cluster in [textBeforeCursor].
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

    private fun stripVs16(s: String): String = s.replace("\uFE0F", "")

    private fun stripSkinTones(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = Character.codePointAt(s, i)
            val count = Character.charCount(cp)
            if (cp !in 0x1F3FB..0x1F3FF) {
                sb.appendCodePoint(cp)
            }
            i += count
        }
        return sb.toString()
    }
}
