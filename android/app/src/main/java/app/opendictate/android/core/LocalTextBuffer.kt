package app.opendictate.android.core

import kotlin.math.min

/**
 * Local in-memory shadow of the last ~240 characters before the cursor, plus the trailing
 * word fragment right after the cursor when editing mid-word.
 *
 * Eliminates synchronous `InputConnection.getTextBeforeCursor()` Binder IPC calls
 * on every single keystroke (the #1 cause of WhatsApp typing lag), while resyncing
 * cleanly whenever the host editor starts or moves the cursor externally (even by 1 char).
 * Also tracks:
 * - single-tap Backspace undo of the most recent forward autocorrection,
 * - a bounded in-memory history of the last 8 autocorrections in the current field so
 *   navigating back to an earlier word immediately offers a 1-tap `↩ <original>` restore chip,
 * - one-shot suppression so pressing Space right after undoing never re-mangles the word,
 * - double-space-to-period state.
 */
class LocalTextBuffer {

    data class PendingUndo(
        val original: String,
        val replacementWithSpace: String
    )

    private val sb = StringBuilder(MAX_LEN)
    private var afterWord: String = ""
    private var nextCharAfterWord: Char? = null

    private var lastAutoCorrection: PendingUndo? = null
    private val recentAutoCorrections = LinkedHashMap<String, String>(MAX_RECENT_CORRECTIONS + 2)
    private var suppressedAutoCorrectLower: String? = null

    private var lastSpaceMs: Long = 0L
    private var lastSpaceWasAutoPeriodCandidate: Boolean = false
    private var lastSpaceInsertedBySuggestion: Boolean = false

    // Selection-tracking queue distinguishing our own (possibly batched/delayed) IME edits
    // from genuine user cursor taps/drags (even a 1-character tap back into the previous word).
    private var lastSelectionEnd: Int = -1
    private var hasActiveSelectionRange: Boolean = false
    private val expectedSelectionEnds = ArrayDeque<Int>(MAX_EXPECTED_SELECTIONS)

    val text: String get() = sb.toString()

    /** Word characters immediately after the cursor when editing inside an existing word. */
    val afterWordFragment: String get() = afterWord

    /** First character immediately after [afterWordFragment], if known. */
    val charAfterWord: Char? get() = nextCharAfterWord

    /** True when the host editor currently has a non-empty text selection range. */
    val hasSelectionRange: Boolean get() = hasActiveSelectionRange

    fun syncFromEditor(beforeCursor: String?, afterCursor: String? = null) {
        sb.setLength(0)
        if (!beforeCursor.isNullOrEmpty()) {
            val start = maxOf(0, beforeCursor.length - MAX_LEN)
            sb.append(beforeCursor, start, beforeCursor.length)
        }
        updateAfterCursor(afterCursor)
        lastAutoCorrection = null
        suppressedAutoCorrectLower = null
        lastSpaceWasAutoPeriodCandidate = false
        lastSpaceInsertedBySuggestion = false
    }

    fun clear() {
        sb.setLength(0)
        afterWord = ""
        nextCharAfterWord = null
        lastAutoCorrection = null
        suppressedAutoCorrectLower = null
        lastSpaceWasAutoPeriodCandidate = false
        lastSpaceInsertedBySuggestion = false
    }

    fun clearRecentAutoCorrections() {
        recentAutoCorrections.clear()
        suppressedAutoCorrectLower = null
    }

    fun clearAfterWord() {
        afterWord = ""
    }

    /** Full word spanning both sides of the cursor (`beforeWord + afterWordFragment`). */
    fun fullWordAtCursor(): String =
        AutocorrectEngine.currentWordBefore(text) + afterWord

    /**
     * Whether replacing the current word via a suggestion chip should append a trailing space.
     * Avoids inserting duplicate spaces when editing an earlier word that already has a space
     * or punctuation mark right after it.
     */
    fun shouldAppendSpaceAfterWordReplace(): Boolean {
        val next = nextCharAfterWord ?: return true
        return next !in " \n\t.,!?:;)]}\""
    }

    fun append(str: String) {
        if (str.isEmpty()) return
        sb.append(str)
        trimToMax()
        if (str != " ") {
            lastAutoCorrection = null
            lastSpaceWasAutoPeriodCandidate = false
            lastSpaceInsertedBySuggestion = false
            val cur = fullWordAtCursor().lowercase()
            if (suppressedAutoCorrectLower != null && cur != suppressedAutoCorrectLower) {
                suppressedAutoCorrectLower = null
            }
        }
    }

    fun deleteLast(count: Int) {
        if (count <= 0 || sb.isEmpty()) return
        val actual = min(count, sb.length)
        sb.setLength(sb.length - actual)
        lastSpaceWasAutoPeriodCandidate = false
        lastSpaceInsertedBySuggestion = false
        val cur = fullWordAtCursor().lowercase()
        if (suppressedAutoCorrectLower != null && cur != suppressedAutoCorrectLower) {
            suppressedAutoCorrectLower = null
        }
    }

    fun replaceTrailing(deleteCount: Int, replacement: String) {
        deleteLast(deleteCount)
        append(replacement)
    }

    /** Records an automatic Space-triggered word correction so Backspace or returning to it can revert it. */
    fun recordAutoCorrection(originalWord: String, replacementWord: String) {
        lastAutoCorrection = PendingUndo(
            original = originalWord,
            replacementWithSpace = "$replacementWord "
        )
        recordRecentReplacement(originalWord, replacementWord)
    }

    /** Records a replacement (forward or retroactive) in the per-field bounded undo history. */
    fun recordRecentReplacement(originalWord: String, replacementWord: String) {
        val key = replacementWord.trim().lowercase()
        val orig = originalWord.trim()
        if (key.isEmpty() || orig.isEmpty() || key == orig.lowercase()) return
        recentAutoCorrections.remove(key)
        recentAutoCorrections[key] = orig
        while (recentAutoCorrections.size > MAX_RECENT_CORRECTIONS) {
            val oldest = recentAutoCorrections.keys.firstOrNull() ?: break
            recentAutoCorrections.remove(oldest)
        }
    }

    /** Returns the originally typed word if [word] was recently auto-replaced in this field. */
    fun originalForReplacement(word: String): String? {
        if (word.isEmpty()) return null
        val orig = recentAutoCorrections[word.lowercase()] ?: return null
        return if (orig == word) null else orig
    }

    /** Removes a restored replacement from the recent-correction history. */
    fun consumeRecentAutoCorrection(replacementWord: String) {
        recentAutoCorrections.remove(replacementWord.lowercase())
    }

    /** Peeks the pending immediate autocorrection undo if the buffer still ends with it. */
    fun peekAutoCorrectionUndo(): PendingUndo? {
        val pending = lastAutoCorrection ?: return null
        return if (sb.endsWith(pending.replacementWithSpace)) pending else null
    }

    /** Returns and clears the pending immediate autocorrection undo if the buffer still ends with it. */
    fun consumeAutoCorrectionUndo(): PendingUndo? {
        val pending = lastAutoCorrection ?: return null
        lastAutoCorrection = null
        return if (sb.endsWith(pending.replacementWithSpace)) pending else null
    }

    fun clearAutoCorrectionUndo() {
        lastAutoCorrection = null
    }

    /** Prevents the next Space press from immediately re-autocorrecting an undone word. */
    fun suppressAutoCorrectFor(word: String) {
        suppressedAutoCorrectLower = word.lowercase().takeIf { it.isNotEmpty() }
    }

    fun isAutoCorrectSuppressed(word: String): Boolean =
        suppressedAutoCorrectLower != null && word.lowercase() == suppressedAutoCorrectLower

    fun clearSuppressedAutoCorrect() {
        suppressedAutoCorrectLower = null
    }

    fun markSpaceInsertedBySuggestion() {
        lastSpaceInsertedBySuggestion = true
    }

    // MARK: Selection tracking

    fun resetSelection(selStart: Int, selEnd: Int) {
        expectedSelectionEnds.clear()
        lastSelectionEnd = selEnd
        hasActiveSelectionRange = (selStart >= 0 && selEnd >= 0 && selStart != selEnd)
    }

    /** Notes a single-step commit or delete initiated by our IME so its callback won't trigger a resync. */
    fun noteImeSelectionDelta(delta: Int) {
        hasActiveSelectionRange = false
        if (lastSelectionEnd < 0) return
        lastSelectionEnd = maxOf(0, lastSelectionEnd + delta)
        pushExpectedSelection(lastSelectionEnd)
    }

    /**
     * Notes a two-step IME replacement (`deleteSurroundingText` + `commitText`).
     * Records both the intermediate offset (in case a host editor ignores `beginBatchEdit`)
     * and the final offset so immediate Backspace undo is never wiped by our own edit.
     */
    fun noteImeReplace(deleteBefore: Int, insertLen: Int) {
        hasActiveSelectionRange = false
        if (lastSelectionEnd < 0) return
        val afterDelete = maxOf(0, lastSelectionEnd - deleteBefore)
        if (deleteBefore > 0 && insertLen > 0) {
            pushExpectedSelection(afterDelete)
        }
        val finalEnd = afterDelete + insertLen
        lastSelectionEnd = finalEnd
        pushExpectedSelection(finalEnd)
    }

    /**
     * Evaluates an `onUpdateSelection` callback from the host editor.
     * Returns `true` when the cursor moved externally (e.g. user tapped anywhere in the text,
     * even 1 character back, or selected a range) and the buffer must resync from the editor.
     */
    fun onEditorSelectionUpdate(newSelStart: Int, newSelEnd: Int): Boolean {
        val isRange = newSelStart >= 0 && newSelEnd >= 0 && newSelStart != newSelEnd
        hasActiveSelectionRange = isRange
        if (isRange) {
            expectedSelectionEnds.clear()
            lastSelectionEnd = newSelEnd
            return true
        }
        if (lastSelectionEnd < 0) {
            lastSelectionEnd = newSelEnd
            return false
        }
        val matchIdx = expectedSelectionEnds.indexOfFirst { it == newSelEnd }
        if (matchIdx >= 0) {
            repeat(matchIdx + 1) { expectedSelectionEnds.removeFirst() }
            return false
        }
        if (newSelEnd == lastSelectionEnd) {
            return false
        }
        expectedSelectionEnds.clear()
        lastSelectionEnd = newSelEnd
        return true
    }

    private fun pushExpectedSelection(pos: Int) {
        while (expectedSelectionEnds.size >= MAX_EXPECTED_SELECTIONS) {
            expectedSelectionEnds.removeFirst()
        }
        expectedSelectionEnds.addLast(pos)
    }

    private fun updateAfterCursor(afterCursor: String?) {
        if (afterCursor.isNullOrEmpty()) {
            afterWord = ""
            nextCharAfterWord = null
            return
        }
        var end = 0
        while (end < afterCursor.length && isWordChar(afterCursor[end])) {
            end++
        }
        afterWord = afterCursor.substring(0, end)
        nextCharAfterWord = if (end < afterCursor.length) afterCursor[end] else null
    }

    /**
     * When punctuation (`.` `,` `!` `?` `:` `;`) is typed immediately after a suggestion tap
     * that appended a trailing space, returns true so the IME can attach the mark cleanly (`Haus. `).
     */
    fun shouldAttachPunctuation(mark: String): Boolean {
        if (!lastSpaceInsertedBySuggestion) return false
        return mark.length == 1 && mark[0] in ".,!?:;" && sb.endsWith(" ")
    }

    /**
     * Evaluates whether a Space tap at [nowMs] qualifies as double-space-to-period (`. `).
     */
    fun checkDoubleSpacePeriod(nowMs: Long, enabled: Boolean): Boolean {
        if (!enabled) {
            lastSpaceMs = nowMs
            lastSpaceWasAutoPeriodCandidate = false
            return false
        }
        val canConvert = lastSpaceWasAutoPeriodCandidate &&
            (nowMs - lastSpaceMs) in 1L..DOUBLE_SPACE_WINDOW_MS &&
            sb.length >= 2 &&
            sb[sb.length - 1] == ' ' &&
            (sb[sb.length - 2].isLetterOrDigit() || sb[sb.length - 2] == ')' || sb[sb.length - 2] == '"')
        if (canConvert) {
            lastSpaceWasAutoPeriodCandidate = false
            lastSpaceMs = 0L
            return true
        }
        val endsWithWordChar = sb.isNotEmpty() &&
            (sb[sb.length - 1].isLetterOrDigit() || sb[sb.length - 1] == ')' || sb[sb.length - 1] == '"')
        lastSpaceWasAutoPeriodCandidate = endsWithWordChar
        lastSpaceMs = nowMs
        return false
    }

    /**
     * Number of UTF-16 code units to delete to remove the previous word (plus trailing spaces)
     * for swipe-delete and accelerated hold-to-delete on Backspace.
     */
    fun charsToDeletePreviousWord(): Int {
        if (sb.isEmpty()) return 0
        var i = sb.length
        // Skip trailing whitespace first.
        while (i > 0 && sb[i - 1] == ' ') i--
        if (i == 0) return sb.length
        if (sb[i - 1] == '\n') return sb.length - (i - 1)
        // If trailing char is punctuation or emoji, delete one cluster plus trailing spaces.
        if (!isWordChar(sb[i - 1]) && !sb[i - 1].isDigit()) {
            val grapheme = EmojiCatalog.lastGraphemeLength(sb.substring(0, i))
            return sb.length - maxOf(0, i - grapheme)
        }
        while (i > 0 && (isWordChar(sb[i - 1]) || sb[i - 1].isDigit())) i--
        return sb.length - i
    }

    fun shouldAutoCapitalize(): Boolean {
        if (sb.isEmpty()) return true
        val t = sb.toString()
        return t.endsWith("\n") ||
            t.endsWith(". ") ||
            t.endsWith("! ") ||
            t.endsWith("? ")
    }

    private fun trimToMax() {
        if (sb.length > MAX_LEN) {
            sb.delete(0, sb.length - MAX_LEN)
        }
    }

    companion object {
        const val MAX_LEN = 240
        const val DOUBLE_SPACE_WINDOW_MS = 450L
        const val MAX_RECENT_CORRECTIONS = 8
        private const val MAX_EXPECTED_SELECTIONS = 16

        private fun isWordChar(ch: Char): Boolean =
            ch.isLetter() || ch == '-' || ch == '\'' || ch == '\u2019'
    }
}
