package app.opendictate.android.speech

import app.opendictate.android.core.EditorBridge
import app.opendictate.android.core.TextEditorSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class TinyAsrAndLivePreviewTest {

    private class FakeComposingEditorBridge(initialText: String = "") : EditorBridge {
        private val committedBefore = StringBuilder(initialText)
        var composing: String = ""
            private set
        var deleteCalls: Int = 0
            private set

        val visibleText: String get() = committedBefore.toString() + composing
        val cursorOffset: Int get() = visibleText.length

        override fun beginBatchEdit() {}
        override fun endBatchEdit() {}

        override fun setComposingText(text: CharSequence, newCursorPosition: Int) {
            composing = text.toString()
        }

        override fun finishComposingText() {
            if (composing.isNotEmpty()) {
                committedBefore.append(composing)
                composing = ""
            }
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int) {
            // Android InputConnection contract: commitText replaces any active composing span.
            composing = ""
            committedBefore.append(text)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) {
            deleteCalls++
            val cut = beforeLength.coerceIn(0, committedBefore.length)
            if (cut > 0) {
                committedBefore.delete(committedBefore.length - cut, committedBefore.length)
            }
        }

        override fun getTextBeforeCursor(n: Int): String = visibleText.takeLast(n)
        override fun getTextAfterCursor(n: Int): String = ""
        override fun sendKeyDownUp(keyCode: Int) {}
        override fun performEditorAction(actionCode: Int) {}
    }

    @Test
    fun parsePackedUpdateExtractsCommittedPartialAndPreview() {
        val packed = "Guten Tag,\u001Fwie geht es...\u001FGuten Tag, wie geht es..."
        val parsed = TinyAsrNativeEngine.parsePackedUpdate(packed)
        assertEquals("Guten Tag,", parsed.committed)
        assertEquals("wie geht es...", parsed.partial)
        assertEquals("Guten Tag, wie geht es...", parsed.preview)
    }

    @Test
    fun buildContextStringCombinesPersonalWordsAndLearnedTargets() {
        val ctx = TinyAsrNativeEngine.buildContextString(
            personalWords = linkedSetOf("OpenDictate", "Zürich", "A"),
            learnedReplacements = linkedMapOf("open diktat" to "OpenDictate", "sigi" to "Siggi")
        )
        assertEquals("OpenDictate, Zürich, Siggi", ctx)
    }

    @Test
    fun resolveTinyAsrFilesAcceptsCompressedAndPlainBundles() {
        val dir = Files.createTempDirectory("tinyasr-bundle-test").toFile()
        try {
            File(dir, "opendictate-dach-v1-qat.tzf.gz").writeBytes(byteArrayOf(1, 2, 3))
            File(dir, "silero_vad.onnx").writeBytes(byteArrayOf(4, 5, 6))
            val resolved = ModelManager.resolveTinyAsrFiles(dir)
            assertNotNull(resolved)
            assertEquals("opendictate-dach-v1-qat.tzf.gz", resolved!!.first.name)
            assertEquals("silero_vad.onnx", resolved.second.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveDictationPreviewUpdatesComposingAndAtomicallyCommitsFinalRefinedText() {
        val bridge = FakeComposingEditorBridge("Hallo! ")
        val editor = TextEditorSession()
        editor.startField(
            bridge = bridge,
            useComposingRegion = true,
            restarting = false,
            initialSelStart = bridge.cursorOffset,
            initialSelEnd = bridge.cursorOffset
        )

        editor.updateDictationPreview(bridge, "Ich bin")
        assertTrue(editor.hasDictationPreview)
        assertEquals("Hallo! Ich bin", bridge.visibleText)
        assertEquals("Hallo! ", editor.textBeforeDictationPreview())
        // Host editor sends selection update after setComposingText -> must NOT spuriously reset composing!
        assertFalse(editor.onEditorSelectionUpdate(bridge, bridge.cursorOffset, bridge.cursorOffset))
        assertTrue(editor.hasDictationPreview)

        editor.updateDictationPreview(bridge, "Ich bin gleich beim Hauptbahnhof")
        assertEquals("Hallo! Ich bin gleich beim Hauptbahnhof", bridge.visibleText)
        assertFalse(editor.onEditorSelectionUpdate(bridge, bridge.cursorOffset, bridge.cursorOffset))

        // Final Parakeet/TinyASR refined commit replaces the entire live preview atomically (0 delete calls!).
        val prefixBefore = editor.textBeforeDictationPreview()
        assertEquals("Hallo! ", prefixBefore)
        editor.commitRawText(bridge, "Ich bin gleich am Hauptbahnhof. ")
        assertFalse(editor.hasDictationPreview)
        assertEquals("", bridge.composing)
        assertEquals("Hallo! Ich bin gleich am Hauptbahnhof. ", bridge.visibleText)
        assertEquals("Hallo! Ich bin gleich am Hauptbahnhof. ", editor.textBeforeCursor)
        assertEquals(0, bridge.deleteCalls)
    }

    @Test
    fun clearDictationPreviewRemovesTemporaryPreviewOnShortOrCancelledRecording() {
        val bridge = FakeComposingEditorBridge("Notiz: ")
        val editor = TextEditorSession()
        editor.startField(bridge, true, false, bridge.cursorOffset, bridge.cursorOffset)

        editor.updateDictationPreview(bridge, "ähm...")
        assertEquals("Notiz: ähm...", bridge.visibleText)

        editor.clearDictationPreview(bridge)
        assertFalse(editor.hasDictationPreview)
        assertEquals("Notiz: ", bridge.visibleText)
        assertEquals("Notiz: ", editor.textBeforeCursor)
    }

    @Test
    fun nativeJniRuntimeLoadsAndRunsEndToEndWhenHostLibraryIsBuilt() {
        if (!TinyAsrNativeEngine.isNativeRuntimeAvailable()) {
            return
        }
        assertEquals(10, TinyAsrNativeEngine.nativeRuntimeVersion())

        // If local Phase 0/1 TinyASR model files exist on this developer machine, verify real JNI inference too!
        val localBenchDir = File("/Users/basti/opendictate-models/tinyasr-dach-phase0-bench")
        val smokeTzf = File(localBenchDir, "smoke_dach.tzf.gz")
        val stockTzf = File(localBenchDir, "models/fr-de.tzf.gz")
        val vadGz = File(localBenchDir, "models/silero_vad.onnx.gz")
        val chosenTzf = when {
            smokeTzf.isFile -> smokeTzf
            stockTzf.isFile -> stockTzf
            else -> null
        }
        if (chosenTzf != null && vadGz.isFile) {
            val dir = Files.createTempDirectory("tinyasr-jni-e2e").toFile()
            try {
                chosenTzf.copyTo(File(dir, "opendictate-dach-v1.tzf.gz"), overwrite = true)
                vadGz.copyTo(File(dir, "silero_vad.onnx.gz"), overwrite = true)

                TinyAsrNativeEngine.load(dir, threads = 2).use { engine ->
                    assertTrue("Expected 'de' in ${engine.supportedLanguages}", engine.supportsLanguage("de-AT"))

                    // Feed 0.5 s of silence through both batch and live streaming JNI paths
                    val silence = FloatArray(8_000)
                    val batchOut = engine.transcribePcm16k(
                        pcm16k = silence,
                        language = "de",
                        personalWords = setOf("OpenDictate", "Grüezi")
                    )
                    assertEquals("", batchOut)

                    engine.startLiveSession(
                        language = "de",
                        personalWords = setOf("OpenDictate")
                    ).use { session ->
                        val pcm16 = ByteArray(3_200)
                        ByteBuffer.wrap(pcm16).order(ByteOrder.LITTLE_ENDIAN)
                        val upd = session.pushPcm16Le(pcm16, pcm16.size)
                        assertEquals("", upd.preview)
                        assertEquals("", session.finish())
                    }
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }
}
