package app.opendictate.android.core

import app.opendictate.android.ime.RichContentCommitter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

/**
 * JVM verification tests for the 21,800-keyword German/DACH CLDR Emoji catalog, skin-tone
 * variant sticky persistence, WhatsApp `image/webp.wasticker` MIME negotiation, local sticker
 * catalog/GIF import, and zero-IP-leak GIF proxy client checks.
 */
class MediaAndStickerVerificationTest {

    private fun locateRepoFile(relPath: String): File {
        val candidates = listOf(File(relPath), File("..", relPath), File("../..", relPath))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relPath from ${File(".").absolutePath}")
    }

    @Test
    fun cldrGermanEmojiCatalogFindsEverydayDachTermsAndGroupsSkinTonesCleanly() {
        val gzFile = locateRepoFile("ios/Keyboard/emoji-cldr-de.tsv.gz")
        val catalog = gzFile.inputStream().use { EmojiCatalog.parseCldrGzip(it) }

        assertTrue("Expected >= 1,800 clean base emojis, got ${catalog.allEntries.size}", catalog.allEntries.size >= 1_800)
        assertEquals(EmojiCatalog.CATEGORY_COUNT, catalog.categories.size)

        // Skin-tone variants must NOT pollute the base grid, yet must be grouped on long-press!
        val flatGrid = catalog.categories.flatten()
        assertFalse("Base grid must not repeat skin-tone variants", "👍🏽" in flatGrid)
        val thumbsVariants = catalog.variantsFor("👍")
        assertEquals("Expected all 5 Fitzpatrick skin tones for 👍, got $thumbsVariants", 5, thumbsVariants.size)
        assertTrue("👍🏽" in thumbsVariants)
        assertEquals("👍", catalog.baseFor("👍🏽"))

        // Previously missing everyday German & DACH search queries now hit immediately!
        val queries = mapOf(
            "augenrollen" to "🙄",
            "schulterzucken" to "🤷",
            "daumen drücken" to "🤞",
            "umarmung" to "🤗",
            "kotzen" to "🤮",
            "totenkopf" to "💀",
            "einhorn" to "🦄",
            "regenbogen" to "🌈",
            "brezel" to "🥨",
            "prost" to "🍻",
            "bussi" to "😘",
            "feierabend" to "🍻",
            "velo" to "🚲"
        )
        for ((q, expected) in queries) {
            val hits = catalog.search(q, limit = 12)
            assertTrue("Expected '$expected' when searching '$q', got $hits", expected in hits)
        }

        // Sticky skin-tone serialization round-trip:
        val sticky = mapOf("👍" to "👍🏽", "👋" to "👋🏼")
        val restored = EmojiCatalog.deserializePreferredVariants(EmojiCatalog.serializePreferredVariants(sticky))
        assertEquals(sticky, restored)
    }

    @Test
    fun richContentCommitterNegotiatesWhatsappWaStickerAndStandardMimesCorrectly() {
        // 1. WhatsApp explicitly advertising `image/webp.wasticker` -> MUST pick `image/webp.wasticker`!
        assertEquals(
            RichContentCommitter.MIME_WASTICKER,
            RichContentCommitter.negotiateMimeType(
                advertisedMimeTypes = arrayOf("image/gif", "image/webp", "image/webp.wasticker"),
                packageName = "com.whatsapp",
                rawMimeType = "image/webp",
                isSticker512Webp = true
            )
        )

        // 2. WhatsApp Business advertising `image/*` -> upgrades 512x512 WebP sticker to `image/webp.wasticker`!
        assertEquals(
            RichContentCommitter.MIME_WASTICKER,
            RichContentCommitter.negotiateMimeType(
                advertisedMimeTypes = arrayOf("image/*"),
                packageName = "com.whatsapp.w4b",
                rawMimeType = "image/webp",
                isSticker512Webp = true
            )
        )

        // 3. Signal / Telegram advertising standard `image/webp` and `image/gif` -> uses `image/webp` / `image/gif`!
        assertEquals(
            RichContentCommitter.MIME_WEBP,
            RichContentCommitter.negotiateMimeType(
                advertisedMimeTypes = arrayOf("image/png", "image/webp", "image/gif"),
                packageName = "org.thoughtcrime.securesms",
                rawMimeType = "image/webp",
                isSticker512Webp = true
            )
        )
        assertEquals(
            RichContentCommitter.MIME_GIF,
            RichContentCommitter.negotiateMimeType(
                advertisedMimeTypes = arrayOf("image/gif", "image/png"),
                packageName = "org.telegram.messenger",
                rawMimeType = "image/gif",
                isSticker512Webp = false
            )
        )

        // 4. Plain-text editor advertising empty array -> returns null (triggers clipboard/emoji fallback).
        assertNull(
            RichContentCommitter.negotiateMimeType(
                advertisedMimeTypes = emptyArray(),
                packageName = "com.example.notes",
                rawMimeType = "image/webp",
                isSticker512Webp = true
            )
        )
    }

    @Test
    fun gifSearchClientBlocksThirdPartyMediaUrlsAndImportsBoundedGifStickers() {
        val tmp = Files.createTempDirectory("od-gif-test").toFile()
        try {
            val client = GifSearchClient(cacheDir = File(tmp, "gifs"), baseUrl = "https://gifs.opendictate.app")

            // Direct third-party CDN URLs inside JSON MUST be rejected so user IPs can never leak!
            assertTrue(client.isSameOriginAsProxy("https://gifs.opendictate.app/v1/media?u=abc"))
            assertFalse(client.isSameOriginAsProxy("https://static.klipy.com/raw.gif"))
            assertFalse(client.isSameOriginAsProxy("https://media.tenor.com/raw.gif"))
            assertNull(client.downloadMediaToCache("https://static.klipy.com/raw.gif", "leak_attempt"))

            val json = """
                {
                  "attribution": "Powered by KLIPY (0-Log Privacy Proxy)",
                  "items": [
                    {
                      "id": "safe1",
                      "title": "Feierabend Prost",
                      "preview_url": "https://gifs.opendictate.app/v1/media?u=1",
                      "gif_url": "https://gifs.opendictate.app/v1/media?u=2",
                      "width": 240,
                      "height": 180
                    },
                    {
                      "id": "unsafe_direct_cdn",
                      "title": "Tracker",
                      "preview_url": "https://media.giphy.com/direct.gif",
                      "gif_url": "https://media.giphy.com/direct.gif",
                      "width": 240,
                      "height": 180
                    }
                  ]
                }
            """.trimIndent()
            val parsed = client.parseSearchJson(json)
            assertTrue(parsed is GifSearchClient.SearchResponse.Success)
            val items = (parsed as GifSearchClient.SearchResponse.Success).items
            assertEquals("Only same-origin proxied GIFs may pass!", 1, items.size)
            assertEquals("safe1", items[0].id)

            // LocalStickerStore preserves animated GIF bytes (< 490 KB) and supports deletion:
            val store = LocalStickerStore(File(tmp, "stickers"))
            val minimalGif = byteArrayOf(
                'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
                '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte(),
                1, 0, 1, 0, 0, 0, 0, 0x3B
            )
            val imported = store.importCustomSticker(ByteArrayInputStream(minimalGif), "image/gif")
            assertNotNull(imported)
            assertEquals("image/gif", imported!!.mimeType)
            assertEquals(1, store.listCustomStickers().size)
            assertTrue(store.deleteCustomSticker(imported.id))
            assertEquals(0, store.listCustomStickers().size)
        } finally {
            tmp.deleteRecursively()
        }
    }
}
