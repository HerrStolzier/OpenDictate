package app.opendictate.android.core

import android.text.InputType

/**
 * Pure policy deciding whether the keyboard should open or stay on the numbers/symbols (`123`) plane.
 *
 * Covers two real-world flows:
 * 1. Explicit numeric/phone/date fields (`TYPE_CLASS_NUMBER`, `TYPE_CLASS_PHONE`,
 *    `TYPE_CLASS_DATETIME`) open directly on the `123` plane.
 * 2. Multi-box 2FA / authentication code prompts (for example Apple's 6-box verification dialog)
 *    that use separate 1-character `TYPE_CLASS_TEXT` fields and advance focus after every digit:
 *    if the user was already on the `123` plane and typed a digit within [STICKY_DIGIT_WINDOW_MS]
 *    inside the same app/browser, keep the `123` plane active instead of snapping back to letters.
 */
object KeyboardModePolicy {

    const val STICKY_DIGIT_WINDOW_MS: Long = 4_000L

    fun isNumericInputType(inputType: Int): Boolean {
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        return inputClass == InputType.TYPE_CLASS_NUMBER ||
            inputClass == InputType.TYPE_CLASS_PHONE ||
            inputClass == InputType.TYPE_CLASS_DATETIME
    }

    fun shouldUseSymbolsMode(
        inputType: Int,
        wasSymbolsMode: Boolean,
        samePackage: Boolean,
        elapsedSinceLastDigitMs: Long
    ): Boolean {
        if (isNumericInputType(inputType)) return true
        if (wasSymbolsMode && samePackage && elapsedSinceLastDigitMs in 0L..STICKY_DIGIT_WINDOW_MS) {
            return true
        }
        return false
    }
}
