package app.opendictate.android.core

import android.text.InputType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardModePolicyTest {

    @Test
    fun numericPhoneAndDatetimeFieldsAlwaysOpenSymbolsMode() {
        assertTrue(KeyboardModePolicy.isNumericInputType(InputType.TYPE_CLASS_NUMBER))
        assertTrue(
            KeyboardModePolicy.isNumericInputType(
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            )
        )
        assertTrue(KeyboardModePolicy.isNumericInputType(InputType.TYPE_CLASS_PHONE))
        assertTrue(KeyboardModePolicy.isNumericInputType(InputType.TYPE_CLASS_DATETIME))
        assertFalse(KeyboardModePolicy.isNumericInputType(InputType.TYPE_CLASS_TEXT))

        assertTrue(
            KeyboardModePolicy.shouldUseSymbolsMode(
                inputType = InputType.TYPE_CLASS_NUMBER,
                wasSymbolsMode = false,
                samePackage = false,
                elapsedSinceLastDigitMs = Long.MAX_VALUE
            )
        )
    }

    @Test
    fun multiBoxApple2faStaysOnDigitsAfterTypingDigitInSameApp() {
        // Apple's 6-box 2FA form often uses TYPE_CLASS_TEXT boxes and moves focus after every digit.
        assertTrue(
            KeyboardModePolicy.shouldUseSymbolsMode(
                inputType = InputType.TYPE_CLASS_TEXT,
                wasSymbolsMode = true,
                samePackage = true,
                elapsedSinceLastDigitMs = 120L
            )
        )
        assertTrue(
            KeyboardModePolicy.shouldUseSymbolsMode(
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                wasSymbolsMode = true,
                samePackage = true,
                elapsedSinceLastDigitMs = KeyboardModePolicy.STICKY_DIGIT_WINDOW_MS
            )
        )
    }

    @Test
    fun normalTextFieldsResetToLettersWhenNotInActive2faSequence() {
        // Different app/package -> reset to letters.
        assertFalse(
            KeyboardModePolicy.shouldUseSymbolsMode(
                inputType = InputType.TYPE_CLASS_TEXT,
                wasSymbolsMode = true,
                samePackage = false,
                elapsedSinceLastDigitMs = 150L
            )
        )
        // Expired sticky window -> reset to letters.
        assertFalse(
            KeyboardModePolicy.shouldUseSymbolsMode(
                inputType = InputType.TYPE_CLASS_TEXT,
                wasSymbolsMode = true,
                samePackage = true,
                elapsedSinceLastDigitMs = KeyboardModePolicy.STICKY_DIGIT_WINDOW_MS + 1L
            )
        )
        // User was on letters -> stay on letters.
        assertFalse(
            KeyboardModePolicy.shouldUseSymbolsMode(
                inputType = InputType.TYPE_CLASS_TEXT,
                wasSymbolsMode = false,
                samePackage = true,
                elapsedSinceLastDigitMs = 100L
            )
        )
    }
}
