package app.opendictate.android.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Local-only keyboard preferences shared between `MainActivity` and `OpenDictateImeService`.
 *
 * Includes versioned state hygiene (`SCHEMA_VERSION = 2`) so stale pre-v2 runaway adaptive
 * touch offsets and accidentally memorized typos/dictionary words in `personal_words` are
 * automatically scrubbed once on upgrade while preserving genuine capitalized proper names.
 */
class KeyboardPreferences(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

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

    var learnFromCorrectionsEnabled: Boolean
        get() = prefs.getBoolean(KEY_LEARN_CORRECTIONS, true)
        set(value) = prefs.edit().putBoolean(KEY_LEARN_CORRECTIONS, value).apply()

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

    /** Strictly opt-in (default OFF): routes GIF search through OpenDictate's 0-log proxy (`gifs.opendictate.app`). */
    var onlineGifSearchEnabled: Boolean
        get() = prefs.getBoolean(KEY_ONLINE_GIF_SEARCH, false)
        set(value) = prefs.edit().putBoolean(KEY_ONLINE_GIF_SEARCH, value).apply()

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

    fun loadSuppressedPairs(): String? = prefs.getString(KEY_SUPPRESSED_PAIRS, null)

    fun saveSuppressedPairs(serialized: String) {
        val ed = prefs.edit().putString(KEY_SUPPRESSED_PAIRS, serialized)
        bumpLearnedVersion(ed)
        ed.apply()
    }

    fun loadDictationReplacements(): String? = prefs.getString(KEY_DICTATION_REPLACEMENTS, null)

    fun saveDictationReplacements(serialized: String) {
        val ed = prefs.edit().putString(KEY_DICTATION_REPLACEMENTS, serialized)
        bumpLearnedVersion(ed)
        ed.apply()
    }

    /**
     * Runs once after dictionary load to migrate pre-v2 persisted state cleanly:
     * - Clears legacy v1 unregularized adaptive touch drift (`#od_touch_v2` header check).
     * - Scrubs standard dictionary words and lowercase typo artifacts from `personal_words`
     *   while keeping genuine capitalized/mixed-case custom names (e.g. `Siggi`, `OpenDictate`).
     * Returns the number of polluted personal-word entries scrubbed.
     */
    fun migrateAndScrubPersonalWordsIfNeeded(
        frequency: WordFrequency,
        autocorrect: AutocorrectEngine
    ): Int {
        val savedSchema = prefs.getInt(KEY_STATE_SCHEMA_VERSION, 1)
        if (savedSchema >= CURRENT_STATE_SCHEMA_VERSION) return 0
        if (frequency.isEmpty) return 0

        val ed = prefs.edit()
        val rawTouch = prefs.getString(KEY_ADAPTIVE_DATA, null)
        if (!rawTouch.isNullOrBlank() && !rawTouch.trimStart().startsWith("#od_touch_v2")) {
            ed.remove(KEY_ADAPTIVE_DATA)
        }

        val currentOwn = loadPersonalWords()
        val cleanedOwn = LinkedHashSet<String>()
        var scrubbed = 0
        for (raw in currentOwn) {
            val w = raw.trim()
            if (w.length < 2) {
                scrubbed++
                continue
            }
            val isMixedOrCapitalBrand = w.first().isUpperCase() || w.drop(1).any { it.isUpperCase() }
            val isKnownStandard = frequency.isKnown(w)
            val isLowerTypo = !isMixedOrCapitalBrand && !isKnownStandard &&
                (w.length <= 4 || autocorrect.hasObviousTypoMatch(w))
            if (isKnownStandard || isLowerTypo) {
                scrubbed++
            } else {
                cleanedOwn.add(w)
            }
        }
        if (scrubbed > 0) {
            ed.putStringSet(KEY_PERSONAL_WORDS, cleanedOwn)
        }
        ed.putInt(KEY_STATE_SCHEMA_VERSION, CURRENT_STATE_SCHEMA_VERSION)
        bumpLearnedVersion(ed)
        ed.apply()
        return scrubbed
    }

    fun resetAllLearned() {
        val ed = prefs.edit()
            .remove(KEY_PERSONAL_WORDS)
            .remove(KEY_BLOCKED_WORDS)
            .remove(KEY_ADAPTIVE_DATA)
            .remove(KEY_SUPPRESSED_PAIRS)
            .remove(KEY_DICTATION_REPLACEMENTS)
        bumpLearnedVersion(ed)
        ed.apply()
    }

    companion object {
        const val PREFS_NAME = "opendictate_keyboard_prefs"
        const val CURRENT_STATE_SCHEMA_VERSION = 2
        private const val MAX_SAVED_WORDS = 1_000
        private const val KEY_STATE_SCHEMA_VERSION = "state_schema_version"
        private const val KEY_NUMBER_ROW = "show_number_row"
        private const val KEY_HEIGHT = "height_preset"
        private const val KEY_ONE_HANDED = "one_handed_mode"
        private const val KEY_DOUBLE_SPACE = "double_space_period"
        private const val KEY_SWIPE = "swipe_typing"
        private const val KEY_ADAPTIVE_TOUCH = "adaptive_touch"
        private const val KEY_LEARN_CORRECTIONS = "learn_from_corrections"
        private const val KEY_CLIPBOARD_STRIP = "clipboard_strip"
        private const val KEY_SPOKEN_PUNCT = "spoken_punctuation"
        private const val KEY_FILLER_CLEANUP = "filler_cleanup"
        private const val KEY_HAPTIC_FEEDBACK = "haptic_feedback"
        private const val KEY_ONLINE_GIF_SEARCH = "online_gif_search"
        private const val KEY_PERSONAL_WORDS = "personal_words"
        private const val KEY_BLOCKED_WORDS = "blocked_words"
        private const val KEY_ADAPTIVE_DATA = "adaptive_touch_data"
        private const val KEY_SUPPRESSED_PAIRS = "suppressed_pairs"
        private const val KEY_DICTATION_REPLACEMENTS = "dictation_replacements"
        private const val KEY_LEARNED_VERSION = "learned_version"
    }
}
