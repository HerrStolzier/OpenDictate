package app.opendictate.android.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Local-only keyboard preferences shared between `MainActivity` and `OpenDictateImeService`.
 */
class KeyboardPreferences(context: Context) {

    enum class HeightPreset(val scale: Float, val labelDe: String) {
        COMPACT(0.88f, "Kompakt"),
        NORMAL(1.0f, "Normal"),
        TALL(1.12f, "Groß");

        companion object {
            fun fromName(name: String?): HeightPreset =
                entries.firstOrNull { it.name == name } ?: NORMAL
        }
    }

    enum class OneHandedMode(val labelDe: String) {
        OFF("Aus"),
        LEFT("Links"),
        RIGHT("Rechts");

        companion object {
            fun fromName(name: String?): OneHandedMode =
                entries.firstOrNull { it.name == name } ?: OFF
        }
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var showNumberRow: Boolean
        get() = prefs.getBoolean(KEY_NUMBER_ROW, false)
        set(value) = prefs.edit().putBoolean(KEY_NUMBER_ROW, value).apply()

    var heightPreset: HeightPreset
        get() = HeightPreset.fromName(prefs.getString(KEY_HEIGHT, null))
        set(value) = prefs.edit().putString(KEY_HEIGHT, value.name).apply()

    var oneHandedMode: OneHandedMode
        get() = OneHandedMode.fromName(prefs.getString(KEY_ONE_HANDED, null))
        set(value) = prefs.edit().putString(KEY_ONE_HANDED, value.name).apply()

    var doubleSpacePeriod: Boolean
        get() = prefs.getBoolean(KEY_DOUBLE_SPACE, true)
        set(value) = prefs.edit().putBoolean(KEY_DOUBLE_SPACE, value).apply()

    var swipeTypingEnabled: Boolean
        get() = prefs.getBoolean(KEY_SWIPE, true)
        set(value) = prefs.edit().putBoolean(KEY_SWIPE, value).apply()

    var adaptiveTouchEnabled: Boolean
        get() = prefs.getBoolean(KEY_ADAPTIVE_TOUCH, true)
        set(value) = prefs.edit().putBoolean(KEY_ADAPTIVE_TOUCH, value).apply()

    var clipboardStripEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_STRIP, true)
        set(value) = prefs.edit().putBoolean(KEY_CLIPBOARD_STRIP, value).apply()

    var spokenPunctuationEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPOKEN_PUNCT, true)
        set(value) = prefs.edit().putBoolean(KEY_SPOKEN_PUNCT, value).apply()

    var fillerCleanupEnabled: Boolean
        get() = prefs.getBoolean(KEY_FILLER_CLEANUP, true)
        set(value) = prefs.edit().putBoolean(KEY_FILLER_CLEANUP, value).apply()

    var hapticFeedbackEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTIC_FEEDBACK, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTIC_FEEDBACK, value).apply()

    val learnedVersion: Int
        get() = prefs.getInt(KEY_LEARNED_VERSION, 0)

    private fun bumpLearnedVersion(editor: SharedPreferences.Editor) {
        editor.putInt(KEY_LEARNED_VERSION, learnedVersion + 1)
    }

    fun loadPersonalWords(): MutableSet<String> =
        prefs.getStringSet(KEY_PERSONAL_WORDS, emptySet()).orEmpty().toMutableSet()

    fun savePersonalWords(words: Set<String>) {
        val ed = prefs.edit().putStringSet(KEY_PERSONAL_WORDS, words.take(MAX_SAVED_WORDS).toSet())
        bumpLearnedVersion(ed)
        ed.apply()
    }

    fun loadBlockedWords(): MutableSet<String> =
        prefs.getStringSet(KEY_BLOCKED_WORDS, emptySet()).orEmpty().toMutableSet()

    fun saveBlockedWords(words: Set<String>) {
        val ed = prefs.edit().putStringSet(KEY_BLOCKED_WORDS, words.take(MAX_SAVED_WORDS).toSet())
        bumpLearnedVersion(ed)
        ed.apply()
    }

    fun loadAdaptiveTouchData(): String? = prefs.getString(KEY_ADAPTIVE_DATA, null)

    fun saveAdaptiveTouchData(serialized: String) {
        val ed = prefs.edit().putString(KEY_ADAPTIVE_DATA, serialized)
        bumpLearnedVersion(ed)
        ed.apply()
    }

    fun resetAllLearned() {
        val ed = prefs.edit()
            .remove(KEY_PERSONAL_WORDS)
            .remove(KEY_BLOCKED_WORDS)
            .remove(KEY_ADAPTIVE_DATA)
        bumpLearnedVersion(ed)
        ed.apply()
    }

    companion object {
        private const val PREFS_NAME = "opendictate_keyboard_prefs"
        private const val MAX_SAVED_WORDS = 1_000
        private const val KEY_NUMBER_ROW = "show_number_row"
        private const val KEY_HEIGHT = "height_preset"
        private const val KEY_ONE_HANDED = "one_handed_mode"
        private const val KEY_DOUBLE_SPACE = "double_space_period"
        private const val KEY_SWIPE = "swipe_typing"
        private const val KEY_ADAPTIVE_TOUCH = "adaptive_touch"
        private const val KEY_CLIPBOARD_STRIP = "clipboard_strip"
        private const val KEY_SPOKEN_PUNCT = "spoken_punctuation"
        private const val KEY_FILLER_CLEANUP = "filler_cleanup"
        private const val KEY_HAPTIC_FEEDBACK = "haptic_feedback"
        private const val KEY_PERSONAL_WORDS = "personal_words"
        private const val KEY_BLOCKED_WORDS = "blocked_words"
        private const val KEY_ADAPTIVE_DATA = "adaptive_touch_data"
        private const val KEY_LEARNED_VERSION = "learned_version"
    }
}
