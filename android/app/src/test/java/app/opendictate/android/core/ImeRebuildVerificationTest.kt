package app.opendictate.android.core

import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * Comprehensive regression & architecture verification suite for the rebuilt Android IME:
 * - InputFieldPolicy across WhatsApp, Chrome Search, WebView TYPE_NULL, Password, Email, Numeric
 * - Zero-starvation prefix completions across 1..6 character German stems
 * - SymSpell edit-2 autocorrect, newspaper noise filtering, strict German noun auto-cap, safe learning
 * - Stateful TextEditorSession composing-region (setComposingText + atomic commitText) & undo stack
 * - Realistic noisy human SwipeDecoder benchmark (>= 85% Top-1, >= 94% Top-3, < 5 ms avg) + loop/short/personal words
 */
class ImeRebuildVerificationTest {

    companion object {
        private lateinit var freq: WordFrequency
        private lateinit var engine: AutocorrectEngine
        private lateinit var swipe: SwipeDecoder

        @BeforeClass
        @JvmStatic
        fun loadDictionaries() {
            val words = locateFile("ios/Keyboard/wortschatz-de.txt")
            val pairs = locateFile("ios/Keyboard/wortschatz-de-pairs.txt")
            val alltag = locateFile("ios/Keyboard/dach-alltag.txt")
            val t0 = System.nanoTime()
            words.inputStream().use { w ->
                pairs.inputStream().use { p ->
                    alltag.inputStream().use { e ->
                        freq = WordFrequency.load(w, p, e)
                    }
                }
            }
            val loadMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("Dictionary cold load took ${loadMs}ms (> 4000ms budget)", loadMs < 4_000.0)
            engine = AutocorrectEngine(frequency = freq)
            swipe = SwipeDecoder(frequency = freq)
        }

        private fun locateFile(relPath: String): File {
            val candidates = listOf(File(relPath), File("..", relPath), File("../..", relPath))
            return candidates.firstOrNull { it.isFile }
                ?: error("Could not locate $relPath from ${File(".").absolutePath}")
        }
    }

    /** Stateful in-memory Android InputConnection simulator verifying exact composing-region semantics. */
    private class FakeEditorBridge(initialText: String = "", cursorPos: Int = initialText.length) : EditorBridge {
        private val sb = StringBuilder(initialText)
        var cursor: Int = cursorPos.coerceIn(0, initialText.length)
        var composingStart: Int = -1
        var composingEnd: Int = -1
        var deleteCalls: Int = 0
        var setComposingCalls: Int = 0
        var commitCalls: Int = 0

        val text: String get() = sb.toString()

        override fun beginBatchEdit() = Unit
        override fun endBatchEdit() = Unit

        override fun setComposingText(text: CharSequence, newCursorPosition: Int) {
            setComposingCalls++
            if (composingStart >= 0 && composingEnd >= composingStart && composingEnd <= sb.length) {
                sb.replace(composingStart, composingEnd, text.toString())
                composingEnd = composingStart + text.length
                cursor = composingEnd
            } else {
                composingStart = cursor
                sb.insert(cursor, text)
                composingEnd = composingStart + text.length
                cursor = composingEnd
            }
        }

        override fun finishComposingText() {
            composingStart = -1
            composingEnd = -1
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int) {
            commitCalls++
            if (composingStart >= 0 && composingEnd >= composingStart && composingEnd <= sb.length) {
                sb.replace(composingStart, composingEnd, text.toString())
                cursor = composingStart + text.length
                composingStart = -1
                composingEnd = -1
            } else {
                sb.insert(cursor, text)
                cursor += text.length
            }
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) {
            deleteCalls++
            val start = (cursor - beforeLength).coerceAtLeast(0)
            val end = (cursor + afterLength).coerceAtMost(sb.length)
            sb.delete(start, end)
            cursor = start
            composingStart = -1
            composingEnd = -1
        }

        override fun getTextBeforeCursor(n: Int): String {
            val start = (cursor - n).coerceAtLeast(0)
            return sb.substring(start, cursor)
        }

        override fun getTextAfterCursor(n: Int): String {
            val end = (cursor + n).coerceAtMost(sb.length)
            return sb.substring(cursor, end)
        }

        override fun sendKeyDownUp(keyCode: Int) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> cursor = (cursor - 1).coerceAtLeast(0)
                KeyEvent.KEYCODE_DPAD_RIGHT -> cursor = (cursor + 1).coerceAtMost(sb.length)
                KeyEvent.KEYCODE_DEL -> if (cursor > 0) {
                    sb.deleteCharAt(cursor - 1)
                    cursor--
                }
            }
        }

        override fun performEditorAction(actionCode: Int) = Unit
    }

    @Test
    fun inputFieldPolicyPreservesSwipeAndSuggestionsInRealWorldAppsWhileProtectingPasswords() {
        // 1. Standard chat / notes field (WhatsApp, Signal, MainActivity): everything active.
        val chat = InputFieldPolicy.fromRaw(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            EditorInfo.IME_ACTION_SEND
        )
        assertFalse(chat.isSensitive)
        assertTrue(chat.allowSuggestions)
        assertTrue(chat.allowAutoReplaceOnSpace)
        assertTrue(chat.allowSwipeTyping)
        assertTrue(chat.allowLearning)
        assertTrue(chat.useComposingRegion)
        assertEquals("↵", chat.enterLabel)

        // 2. Chrome search / web form with TYPE_TEXT_FLAG_NO_SUGGESTIONS: swipe + chips STILL WORK!
        val chromeSearch = InputFieldPolicy.fromRaw(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            EditorInfo.IME_ACTION_SEARCH
        )
        assertFalse(chromeSearch.isSensitive)
        assertTrue("Swipe must NOT die in NO_SUGGESTIONS search/web fields", chromeSearch.allowSwipeTyping)
        assertTrue("Suggestion chips must stay available in NO_SUGGESTIONS fields", chromeSearch.allowSuggestions)
        assertFalse("Forced Space auto-replace respects NO_SUGGESTIONS flag", chromeSearch.allowAutoReplaceOnSpace)
        assertEquals("Suchen", chromeSearch.enterLabel)

        // 3. WebView / Compose / hybrid TYPE_NULL field: suggestions, autocorrect & swipe all work!
        val webNull = InputFieldPolicy.fromRaw(InputType.TYPE_NULL)
        assertTrue(webNull.allowSuggestions)
        assertTrue(webNull.allowSwipeTyping)
        assertTrue(webNull.allowAutoReplaceOnSpace)
        assertFalse("TYPE_NULL avoids composing span edge cases", webNull.useComposingRegion)

        // 4. Password fields: strictly zero suggestions, autocorrect, swipe, learning, composing!
        for (pwType in listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        )) {
            val pw = InputFieldPolicy.fromRaw(pwType)
            assertTrue(pw.isSensitive)
            assertFalse(pw.allowSuggestions)
            assertFalse(pw.allowAutoReplaceOnSpace)
            assertFalse(pw.allowSwipeTyping)
            assertFalse(pw.allowLearning)
            assertFalse(pw.useComposingRegion)
        }

        // 5. Email & URI fields: never mangle addresses.
        val email = InputFieldPolicy.fromRaw(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        assertTrue(email.isTechnicalAddress)
        assertFalse(email.allowAutoReplaceOnSpace)
        assertFalse(email.allowSwipeTyping)
    }

    @Test
    fun prefixCompletionsNeverStarveAcrossOneToSixCharacterGermanStems() {
        // Previously empty: 1-2 char prefixes & 4-5 char stems under busy 3-char buckets!
        val prefixes = listOf(
            "h", "i", "s", "v",
            "ha", "ge", "wi", "sc", "ve", "mo",
            "verl", "versp", "schr", "schl", "gespr", "wochen", "nachri", "telef", "Verant"
        )
        for (p in prefixes) {
            val res = engine.suggestions(p)
            val offered = listOfNotNull(res.best, res.second)
            assertTrue("Expected non-empty suggestions for prefix '$p', got $offered", offered.isNotEmpty())
        }

        // Specific previously-starved stems now return exact high-frequency German completions:
        val verlComps = freq.completions("verl", maxResults = 3).map { it.lowercase() }
        assertTrue("Expected 'verlassen' or 'verloren' in $verlComps", "verlassen" in verlComps || "verloren" in verlComps)
        val verspComps = freq.completions("versp", maxResults = 3).map { it.lowercase() }
        assertTrue("Expected 'versprechen' or 'verspricht' in $verspComps", verspComps.any { it.startsWith("verspr") })
    }

    @Test
    fun symSpellNoiseFilteringStrictNounCapAndSafeLearningWorkCleanly() {
        // 1. Multi-edit & SymSpell typos auto-replace confidently on Space:
        for ((typed, expected) in listOf(
            "nciht" to "nicht",
            "vileicht" to "vielleicht",
            "schreibne" to "schreiben",
            "schriebne" to "schrieben",
            "beranrwortung" to "Verantwortung",
            "entschuldigug" to "Entschuldigung",
            "wahrschinlich" to "wahrscheinlich",
            "wochenedne" to "Wochenende"
        )) {
            val sug = engine.suggestions(typed)
            assertEquals("Expected '$expected' for '$typed'", expected, sug.best)
            assertTrue("Expected replacesOnSpace for '$typed' -> '${sug.best}'", sug.replacesOnSpace)
        }

        // 2. Rare 2-3 char newspaper fragments no longer shield ultra-common German words:
        val isr = engine.suggestions("isr", previousWord = "das")
        assertEquals("ist", isr.best)
        assertTrue("Rare fragment 'isr' should autocorrect to 'ist'", isr.replacesOnSpace)

        // 3. Strict pure German nouns auto-capitalize on Space even without a preceding article:
        for ((typed, expected) in listOf(
            "haus" to "Haus",
            "auto" to "Auto",
            "kaffee" to "Kaffee",
            "problem" to "Problem",
            "wochenende" to "Wochenende",
            "termin" to "Termin"
        )) {
            val sug = engine.suggestions(typed)
            assertEquals("Expected noun '$expected' for '$typed'", expected, sug.best)
            assertTrue("Expected strict noun '$typed' to auto-capitalize", sug.replacesOnSpace)
        }

        // 4. Ambiguous words that can be lowercase adverbs/verbs/adjectives do NOT force-cap alone:
        for (word in listOf("morgen", "essen", "leben", "gut")) {
            val sug = engine.suggestions(word)
            assertFalse("Ambiguous word '$word' must not force-capitalize without article", sug.replacesOnSpace)
        }

        // 5. Safe learning guard rejects obvious typos while allowing genuine custom words:
        assertTrue(engine.hasObviousTypoMatch("nciht"))
        assertTrue(engine.hasObviousTypoMatch("vileicht"))
        assertFalse(engine.hasObviousTypoMatch("OpenDictate"))
        assertFalse(engine.hasObviousTypoMatch("Stolzier"))

        // 6. A standard word previously saved in ownWords still offers completions (never dead strip!):
        val ownEngine = AutocorrectEngine(frequency = freq, ownWords = mutableSetOf("habe", "OpenDictate"))
        val habeSug = ownEngine.suggestions("habe")
        assertFalse(habeSug.replacesOnSpace)
        assertNotNull("Standard word in ownWords should still surface completions", habeSug.best)
        val customSug = ownEngine.suggestions("OpenDictate")
        assertEquals(null, customSug.best)
        assertFalse(customSug.replacesOnSpace)
    }

    @Test
    fun textEditorSessionUsesAtomicComposingAndFullUndoStack() {
        val bridge = FakeEditorBridge()
        val session = TextEditorSession()
        val retro = RetroactiveRepair(frequency = freq)
        session.startField(bridge, useComposingRegion = true, restarting = false, initialSelStart = 0, initialSelEnd = 0)

        // Type "nciht" -> uses setComposingText continuously.
        for (ch in "nciht") {
            session.typeCharacter(bridge, ch.toString())
        }
        assertEquals("nciht", bridge.text)
        assertEquals("nciht", session.currentComposingWord)
        assertEquals(5, bridge.setComposingCalls)

        // Press Space with autocorrect "nicht" -> SINGLE atomic commitText replacing composing span, ZERO deleteSurroundingText!
        val sug = engine.suggestions(session.currentWordBeforeCursor())
        assertTrue(sug.replacesOnSpace)
        assertEquals("nicht", sug.best)
        session.commitSpace(bridge, "nciht", sug.best)
        assertEquals("nicht ", bridge.text)
        assertEquals("", session.currentComposingWord)
        assertEquals("Atomic composing replace must not need deleteSurroundingText", 0, bridge.deleteCalls)

        // 1-tap Backspace undoes autocorrection cleanly and suppresses re-autocorrect on next Space!
        assertTrue(session.backspaceChar(bridge, retro))
        assertEquals("nciht", bridge.text)
        assertTrue(session.isAutoCorrectSuppressed("nciht"))
        session.commitSpace(bridge, "nciht", null)
        assertEquals("nciht ", bridge.text)

        // Swipe typing commits word with smart spacing & 1-tap Backspace deletes entire swiped word!
        session.commitSwipeWord(bridge, "hallo")
        assertEquals("nciht hallo", bridge.text)
        session.commitSwipeWord(bridge, "Welt")
        assertEquals("nciht hallo Welt", bridge.text)
        assertTrue(session.backspaceChar(bridge, retro))
        assertEquals("nciht hallo", bridge.text)

        // Suggestion tap + punctuation auto-attach ("hallo" -> "Hallo. ").
        session.applySuggestion(bridge, "Hallo", isNextWord = false)
        assertEquals("nciht Hallo ", bridge.text)
        session.typePunctuation(bridge, ".")
        assertEquals("nciht Hallo. ", bridge.text)
    }

    @Test
    fun swipeDecoderHitsHighAccuracyOnRealisticNoisyHumanTracesShortAndLoopWords() {
        val rng = Random(42)

        fun simulateHumanSwipe(word: String, jitter: Double = 0.28, endpointDrift: Double = 0.32): List<SwipeDecoder.TracePoint> {
            val dedup = ArrayList<SwipeDecoder.TracePoint>()
            for (ch in word.lowercase()) {
                val pos = AutocorrectEngine.keyPosition(ch) ?: continue
                val pt = SwipeDecoder.TracePoint(pos.first, pos.second)
                if (dedup.isEmpty() || dedup.last() != pt) dedup.add(pt)
            }
            if (dedup.size < 2) return emptyList()

            fun nextGauss(): Double {
                val u1 = rng.nextDouble().coerceAtLeast(1e-9)
                val u2 = rng.nextDouble()
                return kotlin.math.sqrt(-2.0 * kotlin.math.ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2)
            }

            val noisy = dedup.mapIndexed { idx, p ->
                val s = if (idx == 0 || idx == dedup.lastIndex) endpointDrift else jitter
                SwipeDecoder.TracePoint(p.col + nextGauss() * s, p.row + nextGauss() * s * 0.7)
            }
            val pts = ArrayList<SwipeDecoder.TracePoint>()
            for (i in 0 until noisy.lastIndex) {
                val a = noisy[i]
                val b = noisy[i + 1]
                for (k in 0 until 5) {
                    val t = k / 5.0
                    pts.add(SwipeDecoder.TracePoint(a.col + (b.col - a.col) * t, a.row + (b.row - a.row) * t))
                }
            }
            pts.add(noisy.last())
            val smoothed = ArrayList<SwipeDecoder.TracePoint>(pts.size)
            smoothed.add(pts.first())
            for (i in 1 until pts.lastIndex) {
                smoothed.add(
                    SwipeDecoder.TracePoint(
                        (pts[i - 1].col + pts[i].col + pts[i + 1].col) / 3.0,
                        (pts[i - 1].row + pts[i].row + pts[i + 1].row) / 3.0
                    )
                )
            }
            smoothed.add(pts.last())
            return smoothed
        }

        // 1. Short 2-letter, loop (same start/end key!), slang, and personal words all decode cleanly:
        for (special in listOf("es", "er", "in", "zu", "ja", "da", "du", "eine", "ende", "test", "text", "digga", "geil", "krass")) {
            val cleanTrace = simulateHumanSwipe(special, jitter = 0.10, endpointDrift = 0.12)
            val out = swipe.decode(cleanTrace, maxResults = 3).map { it.lowercase() }
            assertTrue("SwipeDecoder missed '$special', got $out", special in out)
        }
        val personalTrace = simulateHumanSwipe("opendictate", jitter = 0.12, endpointDrift = 0.15)
        val personalOut = swipe.decode(personalTrace, maxResults = 3, ownWords = setOf("OpenDictate"))
        assertTrue("Expected personal word 'OpenDictate' in $personalOut", "OpenDictate" in personalOut)

        // 2. 60 everyday German words x 5 noisy curved thumb trials = 300 realistic swipes + latency guard:
        val benchmarkWords = listOf(
            "hallo", "heute", "morgen", "danke", "bitte", "nicht", "aber", "auch", "noch",
            "schon", "immer", "wieder", "machen", "gehen", "kommen", "haben", "können",
            "müssen", "wollen", "sollen", "sagen", "fragen", "schreiben", "arbeiten",
            "vielleicht", "eigentlich", "natürlich", "wirklich", "zusammen", "wichtig",
            "einfach", "schnell", "besser", "super", "krass", "geil", "problem", "termin",
            "wasser", "kaffee", "wochenende", "nachricht", "ich", "und", "der", "die", "das",
            "ist", "was", "wie", "mit", "ein", "wir", "dir", "mir", "gut", "mal", "nur", "jetzt", "eine"
        )
        // Warm up JIT.
        repeat(10) { swipe.decode(simulateHumanSwipe("hallo"), maxResults = 3) }

        var top1 = 0
        var top3 = 0
        val total = benchmarkWords.size * 5
        val startNs = System.nanoTime()
        for (word in benchmarkWords) {
            repeat(5) {
                val decoded = swipe.decode(simulateHumanSwipe(word), maxResults = 3).map { it.lowercase() }
                if (decoded.firstOrNull() == word) top1++
                if (word in decoded) top3++
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val avgMs = elapsedMs / total
        val top1Pct = top1 * 100.0 / total
        val top3Pct = top3 * 100.0 / total

        assertTrue(
            "Swipe Top-1 ${"%.1f".format(top1Pct)}% ($top1/$total) below 85% bar!",
            top1Pct >= 85.0
        )
        assertTrue(
            "Swipe Top-3 ${"%.1f".format(top3Pct)}% ($top3/$total) below 94% bar!",
            top3Pct >= 94.0
        )
        assertTrue(
            "Average swipe decode latency ${"%.2f".format(avgMs)} ms exceeded 5.0 ms budget!",
            avgMs < 5.0
        )
    }
}
