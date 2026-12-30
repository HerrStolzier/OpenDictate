package app.opendictate.android.core

import android.text.InputType
import android.view.inputmethod.EditorInfo

/**
 * Pure, testable policy translating Android's `EditorInfo` into explicit IME capabilities.
 *
 * Replaces the fragile single-boolean `allowAutocorrectForField` check that previously
 * killed swipe typing and word suggestions in Chrome, search bars, WebViews, Compose fields,
 * and chat apps that set `TYPE_TEXT_FLAG_NO_SUGGESTIONS` or `TYPE_NULL`.
 */
data class InputFieldPolicy(
    val isSensitive: Boolean,
    val isNumeric: Boolean,
    val isTechnicalAddress: Boolean,
    val allowSuggestions: Boolean,
    val allowAutoReplaceOnSpace: Boolean,
    val allowSwipeTyping: Boolean,
    val allowLearning: Boolean,
    val useComposingRegion: Boolean,
    val autoCapitalizeSentences: Boolean,
    val enterLabel: String,
    val enterActionCode: Int?
) {
    companion object {
        private val ACTION_ENTER_CODES = setOf(
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_DONE,
            EditorInfo.IME_ACTION_NEXT
        )

        fun fromEditorInfo(info: EditorInfo?): InputFieldPolicy {
            if (info == null) {
                return InputFieldPolicy(
                    isSensitive = false,
                    isNumeric = false,
                    isTechnicalAddress = false,
                    allowSuggestions = true,
                    allowAutoReplaceOnSpace = true,
                    allowSwipeTyping = true,
                    allowLearning = true,
                    useComposingRegion = true,
                    autoCapitalizeSentences = true,
                    enterLabel = "↵",
                    enterActionCode = null
                )
            }
            return fromRaw(
                inputType = info.inputType,
                imeOptions = info.imeOptions
            )
        }

        fun fromRaw(inputType: Int, imeOptions: Int = 0): InputFieldPolicy {
            val cls = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            val flags = inputType and InputType.TYPE_MASK_FLAGS

            val isNumeric = KeyboardModePolicy.isNumericInputType(inputType)

            val isTextPassword = cls == InputType.TYPE_CLASS_TEXT && (
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                )
            val isNumberPassword = cls == InputType.TYPE_CLASS_NUMBER &&
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            val isSensitive = isTextPassword || isNumberPassword

            val isTechnicalAddress = cls == InputType.TYPE_CLASS_TEXT && (
                variation == InputType.TYPE_TEXT_VARIATION_URI ||
                    variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
                )

            val isTypeNull = inputType == InputType.TYPE_NULL
            val hasNoSuggestionsFlag = cls == InputType.TYPE_CLASS_TEXT &&
                ((flags and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0 ||
                    variation == InputType.TYPE_TEXT_VARIATION_FILTER)

            val allowSuggestions = !isSensitive && !isNumeric && !isTechnicalAddress
            val allowSwipeTyping = !isSensitive && !isNumeric && !isTechnicalAddress
            val allowAutoReplaceOnSpace = allowSuggestions && !hasNoSuggestionsFlag
            val allowLearning = allowSuggestions
            // Standard TYPE_CLASS_TEXT editors support InputConnection.setComposingText cleanly;
            // TYPE_NULL (some custom WebViews/terminals) works most reliably via direct commitText.
            val useComposingRegion = cls == InputType.TYPE_CLASS_TEXT && !isSensitive && !isTechnicalAddress

            val multiLine = (flags and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
            val rawAction = imeOptions and EditorInfo.IME_MASK_ACTION
            val noEnterAction = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
            val enterActionCode = if (!multiLine && !noEnterAction && rawAction in ACTION_ENTER_CODES) {
                rawAction
            } else {
                null
            }
            val enterLabel = when (enterActionCode) {
                EditorInfo.IME_ACTION_SEND -> "Senden"
                EditorInfo.IME_ACTION_SEARCH -> "Suchen"
                EditorInfo.IME_ACTION_GO -> "Los"
                EditorInfo.IME_ACTION_NEXT -> "Weiter"
                EditorInfo.IME_ACTION_DONE -> "Fertig"
                else -> "↵"
            }

            val autoCapSentences = !isSensitive && !isNumeric && !isTechnicalAddress &&
                (isTypeNull || (flags and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) == 0)

            return InputFieldPolicy(
                isSensitive = isSensitive,
                isNumeric = isNumeric,
                isTechnicalAddress = isTechnicalAddress,
                allowSuggestions = allowSuggestions,
                allowAutoReplaceOnSpace = allowAutoReplaceOnSpace,
                allowSwipeTyping = allowSwipeTyping,
                allowLearning = allowLearning,
                useComposingRegion = useComposingRegion,
                autoCapitalizeSentences = autoCapSentences,
                enterLabel = enterLabel,
                enterActionCode = enterActionCode
            )
        }
    }
}
