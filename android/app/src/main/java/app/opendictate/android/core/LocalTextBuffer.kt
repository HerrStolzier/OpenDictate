package app.opendictate.android.core

import kotlin.math.min

/**
 * Local in-memory shadow of the last ~240 characters before the cursor.
 *
 * Eliminates synchronous `InputConnection.getTextBeforeCursor()` Binder IPC calls
 * on every single keystroke (the #1 cause of WhatsApp typing lag), while resyncing
 * cleanly whenever the host editor starts or jumps the cursor externally.
 * Also tracks single-tap undo of the most recent forward autocorrection and
 * double-space-to-period state.
 */
class LocalTextBuffer {

    data class PendingUndo(
        val original: String,
        val replacementWithSpace: String
    )

    private val sb = StringBuilder(MAX_LEN)
    private var lastAutoCorrection: PendingUndo? = null
    private var lastSpaceMs: Long = 0L
    private var lastSpaceWasAutoPeriodCandidate: Boolean = false
    private var lastSpaceInsertedBySuggestion: Boolean = false

    val text: String get() = sb.toString()

    fun syncFromEditor(beforeCursor: String?) {
        sb.setLength(0)
        if (!beforeCursor.isNullOrEmpty()) {
            val start = maxOf(0, beforeCursor.length - MAX_LEN)
            sb.append(beforeCursor, start, beforeCursor.length)
        }
        lastAutoCorrection = null
        lastSpaceWasAutoPeriodCandidate = false
        lastSpaceInsertedBySuggestion = false
    }

    fun clear() {
        sb.setLength(0)
        lastAutoCorrection = null
        lastSpaceWasAutoPeriodCandidate = false
        lastSpaceInsertedBySuggestion = false
    }

    fun append(str: String) {
        if (str.isEmpty()) return
        sb.append(str)
        trimToMax()
        if (str != " ") {
            lastAutoCorrection = null
            lastSpaceWasAutoPeriodCandidate = false
            lastSpaceInsertedBySuggestion = false
        }
    }

    fun deleteLast(count: Int) {
        if (count <= 0 || sb.isEmpty()) return
        val actual = min(count, sb.length)
        sb.setLength(sb.length - actual)
        lastSpaceWasAutoPeriodCandidate = false
        lastSpaceInsertedBySuggestion = false
    }

    fun replaceTrailing(deleteCount: Int, replacement: String) {
        deleteLast(deleteCount)
        append(replacement)
    }

    /** Records an automatic Space-triggered word correction so an immediate Backspace reverts it. */
    fun recordAutoCorrection(originalWord: String, replacementWord: String) {
        lastAutoCorrection = PendingUndo(
            original = originalWord,
            replacementWithSpace = "$replacementWord "
        )
    }

    /** Returns and clears the pending autocorrection undo if the buffer still ends with it. */
    fun consumeAutoCorrectionUndo(): PendingUndo? {
        val pending = lastAutoCorrection ?: return null
        lastAutoCorrection = null
        return if (sb.endsWith(pending.replacementWithSpace)) pending else null
    }

    fun clearAutoCorrectionUndo() {
        lastAutoCorrection = null
    }

    fun markSpaceInsertedBySuggestion() {
        lastSpaceInsertedBySuggestion = true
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
        if (!sb[i - 1].isLetterOrDigit() && sb[i - 1] != '-' && sb[i - 1] != '\'' && sb[i - 1] != '\u2019') {
            val grapheme = EmojiCatalog.lastGraphemeLength(sb.substring(0, i))
            return sb.length - maxOf(0, i - grapheme)
        }
        while (i > 0 && (sb[i - 1].isLetterOrDigit() || sb[i - 1] == '-' || sb[i - 1] == '\'' || sb[i - 1] == '\u2019')) i--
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
    }
}
