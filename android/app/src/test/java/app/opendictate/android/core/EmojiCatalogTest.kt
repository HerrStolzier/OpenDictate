package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets

class EmojiCatalogTest {

    @Test
    fun parsesSharedUnicodeEmojiFileIntoEightNonEmptyCategories() {
        val sharedFile = listOf(
            File("../../ios/Keyboard/emoji.txt"),
            File("build/generated/opendictateAssets/emoji.txt")
        ).firstOrNull { it.isFile }
        assertTrue("expected shared emoji.txt to exist", sharedFile != null)
        val categories = sharedFile!!.inputStream().use { EmojiCatalog.parse(it) }
        assertEquals(EmojiCatalog.CATEGORY_COUNT, categories.size)
        for ((idx, group) in categories.withIndex()) {
            assertTrue("category $idx should not be empty", group.isNotEmpty())
        }
        assertTrue(categories[0].contains("😀"))
        assertTrue(categories[7].contains("🇩🇪"))
        assertTrue(categories[7].contains("🇦🇹"))
        assertTrue(categories[7].contains("🇨🇭"))
    }

    @Test
    fun parseSkipsCommentsMalformedLinesAndUnsupportedGlyphs() {
        val sample = """
            # comment line
            0	😀
            0	🫠
            99	👻
            bad_line_without_tab
            7	🇩🇪
        """.trimIndent()
        val categories = EmojiCatalog.parse(
            ByteArrayInputStream(sample.toByteArray(StandardCharsets.UTF_8)),
            canRender = { it != "🫠" }
        )
        assertEquals(listOf("😀"), categories[0])
        assertEquals(listOf("🇩🇪"), categories[7])
    }

    @Test
    fun recordRecentDeduplicatesMovesToFrontAndCapsLimit() {
        var recents = emptyList<String>()
        recents = EmojiCatalog.recordRecent(recents, "😀", limit = 3)
        recents = EmojiCatalog.recordRecent(recents, "🔥", limit = 3)
        recents = EmojiCatalog.recordRecent(recents, "👍", limit = 3)
        recents = EmojiCatalog.recordRecent(recents, "😀", limit = 3)
        assertEquals(listOf("😀", "👍", "🔥"), recents)

        recents = EmojiCatalog.recordRecent(recents, "🎉", limit = 3)
        assertEquals(listOf("🎉", "😀", "👍"), recents)

        val roundTrip = EmojiCatalog.deserializeRecents(EmojiCatalog.serializeRecents(recents))
        assertEquals(recents, roundTrip)
    }

    @Test
    fun lastGraphemeLengthHandlesAsciiUmlautsEmojisFlagsAndZwjSequences() {
        assertEquals(1, EmojiCatalog.lastGraphemeLength("Hallo"))
        assertEquals(1, EmojiCatalog.lastGraphemeLength("Straße"))
        assertEquals(2, EmojiCatalog.lastGraphemeLength("Hallo 😀"))
        assertEquals(4, EmojiCatalog.lastGraphemeLength("DACH 🇩🇪"))
        assertEquals(4, EmojiCatalog.lastGraphemeLength("Bern 🇨🇭"))
        assertEquals("👨‍👩‍👧‍👦".length, EmojiCatalog.lastGraphemeLength("Familie 👨‍👩‍👧‍👦"))
        assertEquals("😶‍🌫️".length, EmojiCatalog.lastGraphemeLength("Nebel 😶‍🌫️"))
        assertEquals(1, EmojiCatalog.lastGraphemeLength(""))
    }
}
