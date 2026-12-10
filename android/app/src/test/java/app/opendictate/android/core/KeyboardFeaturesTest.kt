package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Unit coverage for Paket 1, 2, and 3 keyboard subsystems:
 * LocalTextBuffer, SwipeDecoder, AdaptiveTouchModel, LocalClipboardStore,
 * SpokenTextFormatter, EmojiCatalog search/shortcodes, and blocklist/personal dict.
 */
class KeyboardFeaturesTest {

    @Test
    fun localTextBufferTracksTypingUndoDoubleSpaceAndWordDelete() {
        val buf = LocalTextBuffer()
        buf.syncFromEditor("Hallo ")
        buf.append("Welt")
        assertEquals("Hallo Welt", buf.text)

        // Double-space -> period within 450 ms window.
        assertFalse(buf.checkDoubleSpacePeriod(1_000L, enabled = true))
        buf.append(" ")
        assertTrue(buf.checkDoubleSpacePeriod(1_250L, enabled = true))
        buf.replaceTrailing(1, ". ")
        assertEquals("Hallo Welt. ", buf.text)
        assertTrue(buf.shouldAutoCapitalize())

        // Word-delete boundary removes "Welt. " -> first punctuation cluster, then word.
        buf.syncFromEditor("Das ist ein Test ")
        val del1 = buf.charsToDeletePreviousWord()
        buf.deleteLast(del1)
        assertEquals("Das ist ein ", buf.text)
        val del2 = buf.charsToDeletePreviousWord()
        buf.deleteLast(del2)
        assertEquals("Das ist ", buf.text)

        // 1-tap autocorrect undo restores original word.
        buf.syncFromEditor("Ich ")
        buf.append("habe ")
        buf.recordAutoCorrection("ahbe", "habe")
        val undo = buf.consumeAutoCorrectionUndo()
        assertEquals("ahbe", undo?.original)
        assertEquals("habe ", undo?.replacementWithSpace)
        assertNull(buf.consumeAutoCorrectionUndo())
    }

    @Test
    fun localTextBufferAttachesPunctuationAfterSuggestionSpace() {
        val buf = LocalTextBuffer()
        buf.append("Haus ")
        buf.markSpaceInsertedBySuggestion()
        assertTrue(buf.shouldAttachPunctuation("."))
        assertTrue(buf.shouldAttachPunctuation(","))
        assertFalse(buf.shouldAttachPunctuation("a"))
    }

    @Test
    fun swipeDecoderRecognizesGermanWordsOnQwertzGrid() {
        val wordsFile = listOf(
            File("../../ios/Keyboard/wortschatz-de.txt"),
            File("../ios/Keyboard/wortschatz-de.txt"),
            File("ios/Keyboard/wortschatz-de.txt")
        ).first { it.isFile }
        val freq = wordsFile.inputStream().use { WordFrequency.load(it) }
        val decoder = SwipeDecoder(freq)

        fun traceWord(word: String): List<SwipeDecoder.TracePoint> {
            val pts = mutableListOf<SwipeDecoder.TracePoint>()
            val coords = word.mapNotNull { ch ->
                AutocorrectEngine.keyPosition(ch)?.let { SwipeDecoder.TracePoint(it.first, it.second) }
            }
            for (i in 0 until coords.lastIndex) {
                val a = coords[i]
                val b = coords[i + 1]
                for (step in 0..4) {
                    val t = step / 4.0
                    pts.add(SwipeDecoder.TracePoint(a.col + (b.col - a.col) * t, a.row + (b.row - a.row) * t))
                }
            }
            return pts
        }

        for (target in listOf("hallo", "heute", "morgen", "danke", "problem")) {
            val decoded = decoder.decode(traceWord(target), maxResults = 3).map { it.lowercase() }
            assertTrue("SwipeDecoder missed '$target', got $decoded", target in decoded)
        }
    }

    @Test
    fun adaptiveTouchModelLearnsBoundedOffsetsAndResetsCleanly() {
        val model = AdaptiveTouchModel()
        // Fewer than MIN_SAMPLES -> zero bias.
        repeat(3) { model.record('a', 0.2f, -0.1f) }
        assertEquals(0f to 0f, model.biasFor('a'))

        // Enough samples -> bias moves smoothly toward thumb landing and stays clamped.
        repeat(10) { model.record('a', 0.25f, -0.15f) }
        val (dx, dy) = model.biasFor('a')
        assertTrue("Expected positive dx, got $dx", dx > 0.1f && dx <= AdaptiveTouchModel.MAX_SHIFT)
        assertTrue("Expected negative dy, got $dy", dy < -0.05f && dy >= -AdaptiveTouchModel.MAX_SHIFT)

        // Round-trip serialization.
        val serialized = model.serialize()
        val restored = AdaptiveTouchModel()
        restored.load(serialized)
        assertEquals(dx, restored.biasFor('a').first, 0.001f)
        assertEquals(dy, restored.biasFor('a').second, 0.001f)

        restored.clear()
        assertEquals(0f to 0f, restored.biasFor('a'))
    }

    @Test
    fun localClipboardStoreRespectsCapExpiryAndSensitiveFlag() {
        var now = 1_000_000L
        val store = LocalClipboardStore(clockMs = { now })

        store.record("geheimes-passwort", isSensitive = true)
        assertTrue(store.listValid().isEmpty())

        store.record("Erster Clip")
        assertEquals("Erster Clip", store.justCopied()?.text)

        // After 61 seconds, justCopied chip disappears, but history keeps it up to 60 min.
        now += 61_000L
        assertNull(store.justCopied())
        assertEquals(1, store.listValid().size)

        // Exceed MAX_ITEMS cap.
        for (i in 1..20) {
            now += 1_000L
            store.record("Clip $i")
        }
        assertEquals(LocalClipboardStore.MAX_ITEMS, store.listValid().size)
        assertEquals("Clip 20", store.listValid().first().text)

        // After > 60 min, all clips expire automatically.
        now += LocalClipboardStore.TTL_MS + 5_000L
        assertTrue(store.listValid().isEmpty())
    }

    @Test
    fun spokenTextFormatterHandlesPunctuationFillersAndNumbers() {
        val formatted = SpokenTextFormatter.format(
            "ähm hallo welt komma wie geht es dir fragezeichen neue zeile wir treffen uns um zwanzig uhr punkt"
        )
        assertEquals("hallo welt, wie geht es dir?\nWir treffen uns um 20 uhr.", formatted)

        val rawKept = SpokenTextFormatter.format(
            "ähm punkt",
            spokenPunctuation = false,
            removeFillers = false
        )
        assertEquals("ähm punkt", rawKept)
    }

    @Test
    fun emojiCatalogSupportsSearchInlineSuggestionsAndShortcodes() {
        assertEquals("🔥", EmojiCatalog.suggestForWord("feuer"))
        assertEquals("🔥", EmojiCatalog.suggestForWord(":fire"))
        assertEquals("🙏", EmojiCatalog.suggestForWord("danke"))
        assertTrue("❤️" in EmojiCatalog.search("herz"))
        assertTrue("☕️" in EmojiCatalog.search("kaf"))

        val engine = AutocorrectEngine()
        val shortcode = engine.suggestions(":fire")
        assertEquals("🔥", shortcode.best)
        assertTrue(shortcode.replacesOnSpace)
    }

    @Test
    fun autocorrectBlocklistSuppressesUnwantedSuggestions() {
        val words = "Verantwortung\t5000\nBrandstiftung\t4000\n".byteInputStream()
        val freq = WordFrequency.load(words)
        val engine = AutocorrectEngine(frequency = freq)
        engine.blockWord("Brandstiftung")
        assertTrue(engine.isBlocked("brandstiftung"))
        val res = engine.suggestions("Brandstiftun")
        assertNull(res.best)
    }
}
