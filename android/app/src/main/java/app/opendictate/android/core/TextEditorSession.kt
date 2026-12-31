package app.opendictate.android.core

import android.view.KeyEvent
import android.view.inputmethod.InputConnection

/**
 * Minimal abstraction over Android's `InputConnection` so the entire composing-region,
 * autocorrect, swipe-commit, and undo state machine can be unit-tested cleanly on the JVM.
 */
interface EditorBridge {
    fun beginBatchEdit()
    fun endBatchEdit()
    fun setComposingText(text: CharSequence, newCursorPosition: Int)
    fun finishComposingText()
    fun commitText(text: CharSequence, newCursorPosition: Int)
    fun deleteSurroundingText(beforeLength: Int, afterLength: Int)
    fun getTextBeforeCursor(n: Int): String?
    fun getTextAfterCursor(n: Int): String?
    fun sendKeyDownUp(keyCode: Int)
    fun performEditorAction(actionCode: Int)
}

class AndroidEditorBridge(private val ic: InputConnection) : EditorBridge {
    override fun beginBatchEdit() { ic.beginBatchEdit() }
    override fun endBatchEdit() { ic.endBatchEdit() }
    override fun setComposingText(text: CharSequence, newCursorPosition: Int) {
        ic.setComposingText(text, newCursorPosition)
    }
    override fun finishComposingText() { ic.finishComposingText() }
    override fun commitText(text: CharSequence, newCursorPosition: Int) {
        ic.commitText(text, newCursorPosition)
    }
    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) {
        ic.deleteSurroundingText(beforeLength, afterLength)
    }
    override fun getTextBeforeCursor(n: Int): String? = ic.getTextBeforeCursor(n, 0)?.toString()
    override fun getTextAfterCursor(n: Int): String? = ic.getTextAfterCursor(n, 0)?.toString()
    override fun sendKeyDownUp(keyCode: Int) {
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }
    override fun performEditorAction(actionCode: Int) { ic.performEditorAction(actionCode) }
}

/**
 * Pure, battle-tested Android IME editing session combining:
 * - Native Android Composing Region (`setComposingText` + atomic `commitText` replacement)
 *   for active words in standard text editors — eliminates fragile `deleteSurroundingText`
 *   count mismatches in WhatsApp, Chrome, Compose, and WebViews.
 * - Zero-IPC local text shadow (`LocalTextBuffer`) for sub-millisecond word/context reads.
 * - Single-tap Backspace undo for forward autocorrections, swiped words, and retroactive
 *   `t-1` repairs, plus `↩ <original>` restore when navigating back to an earlier word.
 */
class TextEditorSession(
    val buffer: LocalTextBuffer = LocalTextBuffer()
) {
    private var useComposing: Boolean = true
    private var composingWord: String = ""
    private var dictationPreview: String = ""
    private var lastSwipedInsertion: String? = null

    val textBeforeCursor: String get() = buffer.text
    val afterWordFragment: String get() = buffer.afterWordFragment
    val currentComposingWord: String get() = composingWord
    val hasDictationPreview: Boolean get() = dictationPreview.isNotEmpty()
    val isMidWord: Boolean get() = buffer.afterWordFragment.isNotEmpty()

    /** Returns the committed editor prefix immediately preceding any active live dictation preview. */
    fun textBeforeDictationPreview(): String =
        if (dictationPreview.isNotEmpty() && buffer.text.endsWith(dictationPreview)) {
            buffer.text.dropLast(dictationPreview.length)
        } else {
            buffer.text
        }

    fun currentWordBeforeCursor(): String = AutocorrectEngine.currentWordBefore(buffer.text)
    fun fullWordAtCursor(): String = buffer.fullWordAtCursor()
    fun previousWordBeforeCursor(): String? = AutocorrectEngine.previousWordBefore(buffer.text)
    fun shouldAutoCapitalize(): Boolean = buffer.shouldAutoCapitalize()
    fun originalForReplacement(word: String): String? = buffer.originalForReplacement(word)
    fun peekPendingAutoCorrectionUndo(): LocalTextBuffer.PendingUndo? = buffer.peekAutoCorrectionUndo()
    fun consumeRecentAutoCorrection(word: String) = buffer.consumeRecentAutoCorrection(word)
    fun isAutoCorrectSuppressed(word: String): Boolean = buffer.isAutoCorrectSuppressed(word)

    fun startField(
        bridge: EditorBridge?,
        useComposingRegion: Boolean,
        restarting: Boolean,
        initialSelStart: Int,
        initialSelEnd: Int
    ) {
        useComposing = useComposingRegion
        composingWord = ""
        dictationPreview = ""
        lastSwipedInsertion = null
        if (!restarting) {
            buffer.clearRecentAutoCorrections()
        }
        syncFromEditor(bridge)
        buffer.resetSelection(initialSelStart, initialSelEnd)
    }

    fun syncFromEditor(bridge: EditorBridge?) {
        composingWord = ""
        dictationPreview = ""
        lastSwipedInsertion = null
        val before = bridge?.getTextBeforeCursor(LocalTextBuffer.MAX_LEN)
        val after = bridge?.getTextAfterCursor(32)
        buffer.syncFromEditor(before, after)
    }

    /**
     * Handles `onUpdateSelection` from the host editor.
     * Returns `true` if the cursor moved externally (user tapped/dragged cursor) and the buffer resynced.
     */
    fun onEditorSelectionUpdate(bridge: EditorBridge?, newSelStart: Int, newSelEnd: Int): Boolean {
        if (!buffer.onEditorSelectionUpdate(newSelStart, newSelEnd)) {
            return false
        }
        if (composingWord.isNotEmpty() || dictationPreview.isNotEmpty()) {
            bridge?.finishComposingText()
            composingWord = ""
            dictationPreview = ""
        }
        syncFromEditor(bridge)
        return true
    }

    fun finishComposing(bridge: EditorBridge?) {
        if (composingWord.isNotEmpty() || dictationPreview.isNotEmpty()) {
            bridge?.finishComposingText()
            composingWord = ""
            dictationPreview = ""
        }
    }

    /**
     * Updates the underlined live-streaming dictation preview in place using Android's
     * native composing span (`setComposingText`), avoiding any `deleteSurroundingText` flicker.
     */
    fun updateDictationPreview(bridge: EditorBridge, preview: String) {
        if (!useComposing || buffer.hasSelectionRange) return
        val normalized = preview.trim()
        if (normalized.isEmpty()) {
            clearDictationPreview(bridge)
            return
        }
        if (dictationPreview.isEmpty() && composingWord.isNotEmpty()) {
            finishComposing(bridge)
        }
        if (normalized == dictationPreview) return
        val prevLen = dictationPreview.length
        dictationPreview = normalized
        lastSwipedInsertion = null
        bridge.setComposingText(normalized, 1)
        if (prevLen > 0) {
            buffer.replaceTrailing(prevLen, normalized)
        } else {
            buffer.append(normalized)
        }
        buffer.noteImeReplace(prevLen, normalized.length)
    }

    /** Removes any uncommitted live dictation preview when recording is cancelled or too short. */
    fun clearDictationPreview(bridge: EditorBridge) {
        val prevLen = dictationPreview.length
        if (prevLen == 0) return
        dictationPreview = ""
        bridge.commitText("", 1)
        buffer.deleteLast(prevLen)
        buffer.noteImeReplace(prevLen, 0)
    }

    fun typeCharacter(bridge: EditorBridge, text: String) {
        lastSwipedInsertion = null
        val canComposeChar = useComposing &&
            !buffer.hasSelectionRange &&
            buffer.afterWordFragment.isEmpty() &&
            text.length == 1 &&
            isComposingWordChar(text[0])

        if (canComposeChar) {
            // If cursor is right at the end of an existing committed word without composing,
            // only start a fresh composing span at word start (or append directly if resuming).
            val trailingWord = currentWordBeforeCursor()
            if (composingWord.isEmpty() && trailingWord.isNotEmpty()) {
                // Keep direct commit when appending onto an already-committed word (e.g. after cursor tap).
                bridge.commitText(text, 1)
                buffer.append(text)
                buffer.noteImeSelectionDelta(text.length)
                return
            }
            composingWord += text
            bridge.setComposingText(composingWord, 1)
            buffer.append(text)
            buffer.noteImeSelectionDelta(text.length)
        } else {
            finishComposing(bridge)
            bridge.commitText(text, 1)
            buffer.append(text)
            buffer.noteImeSelectionDelta(text.length)
        }
    }

    fun typePunctuation(bridge: EditorBridge, mark: String) {
        lastSwipedInsertion = null
        finishComposing(bridge)
        if (buffer.shouldAttachPunctuation(mark)) {
            replaceInEditor(bridge, deleteBefore = 1, deleteAfter = 0, replacement = "$mark ")
            buffer.replaceTrailing(1, "$mark ")
        } else {
            bridge.commitText(mark, 1)
            buffer.append(mark)
            buffer.noteImeSelectionDelta(mark.length)
        }
    }

    fun tryDoubleSpacePeriod(bridge: EditorBridge, nowMs: Long, enabled: Boolean): Boolean {
        if (!buffer.checkDoubleSpacePeriod(nowMs, enabled)) return false
        lastSwipedInsertion = null
        finishComposing(bridge)
        replaceInEditor(bridge, deleteBefore = 1, deleteAfter = 0, replacement = ". ")
        buffer.replaceTrailing(1, ". ")
        return true
    }

    /**
     * Commits a Space press, optionally replacing [typedWord] with [replacement].
     * When [composingWord] matches [typedWord], uses a SINGLE atomic `commitText` replacing
     * the composing span without any `deleteSurroundingText` call.
     */
    fun commitSpace(bridge: EditorBridge, typedWord: String, replacement: String?): String {
        lastSwipedInsertion = null
        val shouldReplace = replacement != null && replacement != typedWord && typedWord.isNotEmpty()
        if (shouldReplace) {
            val target = replacement!!
            if (composingWord == typedWord && composingWord.isNotEmpty()) {
                bridge.commitText("$target ", 1)
                composingWord = ""
                buffer.noteImeReplace(typedWord.length, target.length + 1)
            } else {
                finishComposing(bridge)
                replaceInEditor(bridge, deleteBefore = typedWord.length, deleteAfter = 0, replacement = "$target ")
            }
            buffer.replaceTrailing(typedWord.length, "$target ")
            buffer.recordAutoCorrection(typedWord, target)
            return target
        }

        if (composingWord.isNotEmpty()) {
            val committed = composingWord
            bridge.commitText("$committed ", 1)
            composingWord = ""
            buffer.noteImeSelectionDelta(1)
        } else {
            bridge.commitText(" ", 1)
            buffer.noteImeSelectionDelta(1)
        }
        buffer.append(" ")
        buffer.clearSuppressedAutoCorrect()
        return typedWord
    }

    /**
     * Commits a swipe-decoded word with smart leading space (if needed) and tracks it so
     * pressing Backspace immediately deletes the entire swiped word in 1 tap.
     */
    fun commitSwipeWord(bridge: EditorBridge, word: String) {
        finishComposing(bridge)
        val before = buffer.text
        val needsLeadingSpace = before.isNotEmpty() &&
            !before.endsWith(" ") &&
            !before.endsWith("\n") &&
            !before.endsWith("(") &&
            !before.endsWith("[") &&
            !before.endsWith("\"") &&
            !before.endsWith("'")
        val insertion = if (needsLeadingSpace) " $word" else word
        bridge.commitText(insertion, 1)
        buffer.append(insertion)
        buffer.noteImeSelectionDelta(insertion.length)
        lastSwipedInsertion = insertion
    }

    fun applySuggestion(bridge: EditorBridge, chosen: String, isNextWord: Boolean) {
        lastSwipedInsertion = null
        if (isNextWord) {
            finishComposing(bridge)
            bridge.commitText("$chosen ", 1)
            buffer.append("$chosen ")
            buffer.noteImeSelectionDelta(chosen.length + 1)
            buffer.markSpaceInsertedBySuggestion()
            return
        }

        val beforeWord = currentWordBeforeCursor()
        val afterWord = buffer.afterWordFragment
        if (beforeWord.isEmpty() && afterWord.isEmpty()) return

        val addSpace = buffer.shouldAppendSpaceAfterWordReplace()
        val insertText = if (addSpace) "$chosen " else chosen

        if (composingWord == beforeWord && composingWord.isNotEmpty() && afterWord.isEmpty()) {
            bridge.commitText(insertText, 1)
            composingWord = ""
            buffer.noteImeReplace(beforeWord.length, insertText.length)
        } else {
            finishComposing(bridge)
            replaceInEditor(bridge, deleteBefore = beforeWord.length, deleteAfter = afterWord.length, replacement = insertText)
        }
        buffer.replaceTrailing(beforeWord.length, insertText)
        buffer.clearAfterWord()
        if (addSpace) {
            buffer.markSpaceInsertedBySuggestion()
        }
    }

    fun applyRetroactiveRepair(bridge: EditorBridge, repair: RetroactiveRepair.RepairAction): Boolean {
        if (composingWord.isNotEmpty()) return false
        if (!buffer.text.endsWith(repair.undo.restoreText)) return false
        lastSwipedInsertion = null
        replaceInEditor(bridge, deleteBefore = repair.deleteChars, deleteAfter = 0, replacement = repair.replacement)
        buffer.replaceTrailing(repair.deleteChars, repair.replacement)
        buffer.recordRecentReplacement(repair.undo.wrongWord, repair.undo.fixedWord)
        return true
    }

    fun backspaceChar(bridge: EditorBridge, retroactive: RetroactiveRepair): Boolean {
        // 0. Active text selection range -> standard KEYCODE_DEL.
        if (buffer.hasSelectionRange) {
            finishComposing(bridge)
            lastSwipedInsertion = null
            bridge.sendKeyDownUp(KeyEvent.KEYCODE_DEL)
            syncFromEditor(bridge)
            buffer.resetSelection(-1, -1)
            retroactive.clear()
            return true
        }

        // 1. 1-tap Backspace undo of immediate Space-triggered autocorrection.
        val forwardUndo = buffer.consumeAutoCorrectionUndo()
        if (forwardUndo != null) {
            finishComposing(bridge)
            lastSwipedInsertion = null
            val delLen = forwardUndo.replacementWithSpace.length
            replaceInEditor(bridge, deleteBefore = delLen, deleteAfter = 0, replacement = forwardUndo.original)
            buffer.replaceTrailing(delLen, forwardUndo.original)
            buffer.suppressAutoCorrectFor(forwardUndo.original)
            return true
        }

        // 2. 1-tap Backspace deletes an immediately preceding swiped word cleanly (Gboard/SwiftKey UX).
        val swipeUndo = lastSwipedInsertion
        if (swipeUndo != null) {
            lastSwipedInsertion = null
            if (buffer.text.endsWith(swipeUndo)) {
                finishComposing(bridge)
                bridge.deleteSurroundingText(swipeUndo.length, 0)
                buffer.deleteLast(swipeUndo.length)
                buffer.noteImeSelectionDelta(-swipeUndo.length)
                return true
            }
        }

        // 3. 1-tap Backspace undo of retroactive t-1 repair.
        val retroUndo = retroactive.consumeUndoIfApplicable(buffer.text)
        if (retroUndo != null) {
            finishComposing(bridge)
            replaceInEditor(bridge, deleteBefore = retroUndo.deleteCountOnUndo, deleteAfter = 0, replacement = retroUndo.restoreText)
            buffer.replaceTrailing(retroUndo.deleteCountOnUndo, retroUndo.restoreText)
            return true
        }

        // 4. Delete inside active composing span via setComposingText (zero deleteSurroundingText IPC).
        if (composingWord.isNotEmpty()) {
            val graphemeLen = EmojiCatalog.lastGraphemeLength(composingWord)
            val newLen = (composingWord.length - graphemeLen).coerceAtLeast(0)
            composingWord = composingWord.substring(0, newLen)
            if (composingWord.isEmpty()) {
                bridge.commitText("", 1)
            } else {
                bridge.setComposingText(composingWord, 1)
            }
            buffer.deleteLast(graphemeLen)
            buffer.noteImeSelectionDelta(-graphemeLen)
            return true
        }

        // 5. Grapheme-safe single delete on committed text.
        if (buffer.text.isEmpty()) {
            val before = bridge.getTextBeforeCursor(32).orEmpty()
            if (before.isEmpty()) {
                bridge.sendKeyDownUp(KeyEvent.KEYCODE_DEL)
                return false
            }
            val after = bridge.getTextAfterCursor(32)
            buffer.syncFromEditor(before, after)
        }
        val deleteCount = EmojiCatalog.lastGraphemeLength(buffer.text)
        bridge.deleteSurroundingText(deleteCount, 0)
        buffer.deleteLast(deleteCount)
        buffer.noteImeSelectionDelta(-deleteCount)
        return true
    }

    fun backspaceWord(bridge: EditorBridge) {
        finishComposing(bridge)
        lastSwipedInsertion = null
        buffer.clearAutoCorrectionUndo()
        if (buffer.hasSelectionRange) {
            bridge.sendKeyDownUp(KeyEvent.KEYCODE_DEL)
            syncFromEditor(bridge)
            buffer.resetSelection(-1, -1)
            return
        }
        if (buffer.text.isEmpty()) {
            val before = bridge.getTextBeforeCursor(80).orEmpty()
            val after = bridge.getTextAfterCursor(32)
            buffer.syncFromEditor(before, after)
        }
        val count = buffer.charsToDeletePreviousWord()
        if (count > 0) {
            bridge.deleteSurroundingText(count, 0)
            buffer.deleteLast(count)
            buffer.noteImeSelectionDelta(-count)
        }
    }

    fun moveCursor(bridge: EditorBridge, steps: Int) {
        if (steps == 0) return
        finishComposing(bridge)
        lastSwipedInsertion = null
        val keyCode = if (steps > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        repeat(kotlin.math.abs(steps)) {
            bridge.sendKeyDownUp(keyCode)
        }
        syncFromEditor(bridge)
        buffer.resetSelection(-1, -1)
    }

    fun commitEnter(bridge: EditorBridge, actionCode: Int?) {
        finishComposing(bridge)
        lastSwipedInsertion = null
        if (actionCode != null) {
            bridge.performEditorAction(actionCode)
            buffer.clear()
        } else {
            bridge.commitText("\n", 1)
            buffer.append("\n")
            buffer.noteImeSelectionDelta(1)
        }
    }

    fun commitRawText(bridge: EditorBridge, text: String) {
        if (text.isEmpty()) return
        if (dictationPreview.isNotEmpty()) {
            val prevLen = dictationPreview.length
            dictationPreview = ""
            lastSwipedInsertion = null
            // Single atomic commitText replaces the active composing preview cleanly.
            bridge.commitText(text, 1)
            buffer.replaceTrailing(prevLen, text)
            buffer.noteImeReplace(prevLen, text.length)
            return
        }
        finishComposing(bridge)
        lastSwipedInsertion = null
        bridge.commitText(text, 1)
        buffer.append(text)
        buffer.noteImeSelectionDelta(text.length)
    }

    private fun replaceInEditor(
        bridge: EditorBridge,
        deleteBefore: Int,
        deleteAfter: Int,
        replacement: String
    ) {
        bridge.beginBatchEdit()
        try {
            if (deleteBefore > 0 || deleteAfter > 0) {
                bridge.deleteSurroundingText(deleteBefore, deleteAfter)
            }
            if (replacement.isNotEmpty()) {
                bridge.commitText(replacement, 1)
            }
        } finally {
            bridge.endBatchEdit()
        }
        buffer.noteImeReplace(deleteBefore, replacement.length)
    }

    companion object {
        private fun isComposingWordChar(ch: Char): Boolean =
            ch.isLetter() || ch == '\'' || ch == '\u2019' || ch == '-'
    }
}
