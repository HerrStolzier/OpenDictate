package app.opendictate.android.core

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.roundToInt

/**
 * Strictly privacy-safe health, model-parity, and quality telemetry store.
 *
 * Behavioral invariant (`AGENTS.md` / `PRIVACY.md`):
 * - NEVER stores, logs, or exports words, typed characters, transcripts, or audio.
 * - Tracks only enum component states, short SHA-256 prefixes, memory/latency numbers,
 *   and aggregate integer quality counters (e.g. autocorrect undo rate).
 * - Surfaces degraded configurations (such as missing BPE merge rules) visibly instead
 *   of failing silently.
 */
class KeyboardHealthMonitor(
    private val prefs: SharedPreferences? = null
) {
    enum class LexiconState(val labelDe: String, val healthy: Boolean) {
        ODDICT_V3_MMAP("Alltags-Lexikon v3 (mmap aktiv)", true),
        TEXT_FALLBACK("Basis-Wortliste (Text-Fallback)", true),
        NOT_LOADED("Wird geladen …", false),
        LOAD_FAILED("Fehler beim Laden des Wörterbuchs", false)
    }

    enum class TypingLmState(val labelDe: String, val healthy: Boolean) {
        READY_EXACT_BPE("Aktiv (exakter 32k-BPE-Tokenizer ✓)", true),
        DEGRADED_MISSING_MERGES("Warnung: tokenizer.json fehlt (Not-Zerlegung!)", false),
        NOT_INSTALLED("Nicht installiert (Wörterbuch-Modus)", true),
        LOAD_FAILED("Fehler beim Laden des Satzmodells", false)
    }

    enum class SpeechState(val labelDe: String, val healthy: Boolean) {
        READY_WARM("Parakeet bereit (warm im Speicher)", true),
        READY_IDLE_UNLOADED("Parakeet bereit (RAM geschont, lädt bei Tipp)", true),
        TINYASR_READY("TinyASR DACH bereit (36 MB · Sofort & Live-Vorschau)", true),
        HYBRID_READY("Parakeet Pro + TinyASR Live-Vorschau bereit", true),
        NOT_INSTALLED("Noch nicht geladen", false),
        LOAD_FAILED("Fehler beim Laden des Sprachmodells", false)
    }

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    @Volatile var lexiconState: LexiconState = LexiconState.NOT_LOADED
    @Volatile var lexiconWordCount: Int = 0
    @Volatile var typingLmState: TypingLmState = TypingLmState.NOT_INSTALLED
    @Volatile var speechState: SpeechState = SpeechState.NOT_INSTALLED
    @Volatile var bideRescorerActive: Boolean = false

    private var memAutocorrectApplied: Int = prefs?.getInt(KEY_AC_APPLIED, 0) ?: 0
    private var memAutocorrectUndone: Int = prefs?.getInt(KEY_AC_UNDONE, 0) ?: 0
    private var memRetroApplied: Int = prefs?.getInt(KEY_RETRO_APPLIED, 0) ?: 0
    private var memRetroUndone: Int = prefs?.getInt(KEY_RETRO_UNDONE, 0) ?: 0
    private var memDictationsCompleted: Int = prefs?.getInt(KEY_DICTATIONS, 0) ?: 0
    private var memDictationBeamBranches: Int = prefs?.getInt(KEY_BEAM_BRANCHES, 0) ?: 0
    private var memPostDictationFixes: Int = prefs?.getInt(KEY_POST_DICT_FIXES, 0) ?: 0
    private var memOrphanBytesCleaned: Long = prefs?.getLong(KEY_ORPHAN_BYTES, 0L) ?: 0L
    private var memLastLookupMicros: Int = prefs?.getInt(KEY_LAST_LOOKUP_US, 0) ?: 0
    private var memLastLmMillis: Int = prefs?.getInt(KEY_LAST_LM_MS, 0) ?: 0
    private var memLastDictationMillis: Int = prefs?.getInt(KEY_LAST_DICT_MS, 0) ?: 0
    private var memMaxTouchBiasPermille: Int = prefs?.getInt(KEY_MAX_BIAS_PM, 0) ?: 0

    val autocorrectApplied: Int get() = memAutocorrectApplied
    val autocorrectUndone: Int get() = memAutocorrectUndone
    val retroApplied: Int get() = memRetroApplied
    val dictationsCompleted: Int get() = memDictationsCompleted
    val postDictationFixes: Int get() = memPostDictationFixes
    val orphanBytesCleaned: Long get() = memOrphanBytesCleaned
    val lastLookupMicros: Int get() = memLastLookupMicros
    val lastLmMillis: Int get() = memLastLmMillis
    val maxTouchBiasPermille: Int get() = memMaxTouchBiasPermille

    /** Percentage of automatic Space replacements that the user immediately undid via Backspace/`↩`. */
    val autocorrectUndoRatePercent: Int
        get() = if (memAutocorrectApplied <= 0) {
            0
        } else {
            ((memAutocorrectUndone * 100.0) / memAutocorrectApplied).roundToInt().coerceIn(0, 100)
        }

    @Synchronized
    fun recordLexiconLoaded(state: LexiconState, wordCount: Int) {
        lexiconState = state
        lexiconWordCount = wordCount
        prefs?.edit()
            ?.putString(KEY_LEXICON_STATE, state.name)
            ?.putInt(KEY_LEXICON_WORDS, wordCount)
            ?.apply()
    }

    @Synchronized
    fun recordTypingLmState(state: TypingLmState) {
        typingLmState = state
        prefs?.edit()?.putString(KEY_LM_STATE, state.name)?.apply()
    }

    @Synchronized
    fun recordSpeechState(state: SpeechState) {
        speechState = state
        prefs?.edit()?.putString(KEY_SPEECH_STATE, state.name)?.apply()
    }

    @Synchronized
    fun recordAutocorrectApplied() {
        memAutocorrectApplied++
        prefs?.edit()?.putInt(KEY_AC_APPLIED, memAutocorrectApplied)?.apply()
    }

    @Synchronized
    fun recordAutocorrectUndone() {
        memAutocorrectUndone++
        prefs?.edit()?.putInt(KEY_AC_UNDONE, memAutocorrectUndone)?.apply()
    }

    @Synchronized
    fun recordRetroRepairApplied() {
        memRetroApplied++
        prefs?.edit()?.putInt(KEY_RETRO_APPLIED, memRetroApplied)?.apply()
    }

    @Synchronized
    fun recordRetroRepairUndone() {
        memRetroUndone++
        prefs?.edit()?.putInt(KEY_RETRO_UNDONE, memRetroUndone)?.apply()
    }

    @Synchronized
    fun recordDictationCompleted(elapsedMs: Long, beamBranches: Int) {
        memDictationsCompleted++
        memDictationBeamBranches += beamBranches.coerceAtLeast(0)
        memLastDictationMillis = elapsedMs.coerceIn(0L, 600_000L).toInt()
        prefs?.edit()
            ?.putInt(KEY_DICTATIONS, memDictationsCompleted)
            ?.putInt(KEY_BEAM_BRANCHES, memDictationBeamBranches)
            ?.putInt(KEY_LAST_DICT_MS, memLastDictationMillis)
            ?.apply()
    }

    @Synchronized
    fun recordPostDictationFixLearned() {
        memPostDictationFixes++
        prefs?.edit()?.putInt(KEY_POST_DICT_FIXES, memPostDictationFixes)?.apply()
    }

    @Synchronized
    fun recordOrphanBytesCleaned(bytes: Long) {
        if (bytes <= 0L) return
        memOrphanBytesCleaned += bytes
        prefs?.edit()?.putLong(KEY_ORPHAN_BYTES, memOrphanBytesCleaned)?.apply()
    }

    @Synchronized
    fun recordTimingSample(lookupMicros: Int? = null, lmMillis: Int? = null, maxTouchBias: Float? = null) {
        var dirty = false
        val ed = prefs?.edit()
        if (lookupMicros != null && lookupMicros >= 0) {
            memLastLookupMicros = lookupMicros
            ed?.putInt(KEY_LAST_LOOKUP_US, lookupMicros)
            dirty = true
        }
        if (lmMillis != null && lmMillis >= 0) {
            memLastLmMillis = lmMillis
            ed?.putInt(KEY_LAST_LM_MS, lmMillis)
            dirty = true
        }
        if (maxTouchBias != null && maxTouchBias >= 0f) {
            val pm = (maxTouchBias * 1000f).roundToInt().coerceIn(0, 1000)
            memMaxTouchBiasPermille = pm
            ed?.putInt(KEY_MAX_BIAS_PM, pm)
            dirty = true
        }
        if (dirty) ed?.apply()
    }

    @Synchronized
    fun refreshFromSharedPreferences() {
        val p = prefs ?: return
        p.getString(KEY_LEXICON_STATE, null)?.let { name ->
            LexiconState.entries.firstOrNull { it.name == name }?.let { lexiconState = it }
        }
        lexiconWordCount = p.getInt(KEY_LEXICON_WORDS, lexiconWordCount)
        p.getString(KEY_LM_STATE, null)?.let { name ->
            TypingLmState.entries.firstOrNull { it.name == name }?.let { typingLmState = it }
        }
        p.getString(KEY_SPEECH_STATE, null)?.let { name ->
            SpeechState.entries.firstOrNull { it.name == name }?.let { speechState = it }
        }
        memAutocorrectApplied = p.getInt(KEY_AC_APPLIED, 0)
        memAutocorrectUndone = p.getInt(KEY_AC_UNDONE, 0)
        memRetroApplied = p.getInt(KEY_RETRO_APPLIED, 0)
        memRetroUndone = p.getInt(KEY_RETRO_UNDONE, 0)
        memDictationsCompleted = p.getInt(KEY_DICTATIONS, 0)
        memDictationBeamBranches = p.getInt(KEY_BEAM_BRANCHES, 0)
        memPostDictationFixes = p.getInt(KEY_POST_DICT_FIXES, 0)
        memOrphanBytesCleaned = p.getLong(KEY_ORPHAN_BYTES, 0L)
        memLastLookupMicros = p.getInt(KEY_LAST_LOOKUP_US, 0)
        memLastLmMillis = p.getInt(KEY_LAST_LM_MS, 0)
        memLastDictationMillis = p.getInt(KEY_LAST_DICT_MS, 0)
        memMaxTouchBiasPermille = p.getInt(KEY_MAX_BIAS_PM, 0)
    }

    @Synchronized
    fun resetCounters() {
        memAutocorrectApplied = 0
        memAutocorrectUndone = 0
        memRetroApplied = 0
        memRetroUndone = 0
        memDictationsCompleted = 0
        memDictationBeamBranches = 0
        memPostDictationFixes = 0
        memOrphanBytesCleaned = 0L
        memLastLookupMicros = 0
        memLastLmMillis = 0
        memLastDictationMillis = 0
        memMaxTouchBiasPermille = 0
        prefs?.edit()?.clear()?.apply()
    }

    /** Everyday-German status summary shown on the Diagnostics card in `MainActivity`. */
    fun formatSummaryDe(): String {
        refreshFromSharedPreferences()
        val lexLine = if (lexiconWordCount > 0) {
            "Wörterbuch: ${lexiconState.labelDe} (${lexiconWordCount / 1000}k Wörter)"
        } else {
            "Wörterbuch: ${lexiconState.labelDe}"
        }
        val lmLine = "Satzmodell: ${typingLmState.labelDe}" +
            if (bideRescorerActive) " + P-ELECTRA aktiv ✓" else ""
        val speechLine = "Diktat-Engine: ${speechState.labelDe}"
        val qualityLine = "Korrekturen: $memAutocorrectApplied (Rückgängig-Quote: $autocorrectUndoRatePercent %) · " +
            "Diktate: $memDictationsCompleted · Gelernte Diktat-Fixes: $memPostDictationFixes"
        val driftPct = "%.1f".format(memMaxTouchBiasPermille / 10.0)
        val perfLine = buildString {
            append("Tasten-Drift max.: $driftPct % (Limit 8,0 %)")
            if (memLastLookupMicros > 0) {
                append(" · Suche: ${"%.2f".format(memLastLookupMicros / 1000.0)} ms")
            }
            if (memLastLmMillis > 0) {
                append(" · Satzmodell: $memLastLmMillis ms")
            }
            if (memOrphanBytesCleaned >= 1024 * 1024) {
                append(" · Aufgeräumt: ${memOrphanBytesCleaned / (1024 * 1024)} MB")
            }
        }
        return listOf(lexLine, lmLine, speechLine, qualityLine, perfLine).joinToString("\n")
    }

    companion object {
        const val PREFS_NAME = "opendictate_health_metrics"
        private const val KEY_LEXICON_STATE = "lexicon_state"
        private const val KEY_LEXICON_WORDS = "lexicon_words"
        private const val KEY_LM_STATE = "lm_state"
        private const val KEY_SPEECH_STATE = "speech_state"
        private const val KEY_AC_APPLIED = "ac_applied"
        private const val KEY_AC_UNDONE = "ac_undone"
        private const val KEY_RETRO_APPLIED = "retro_applied"
        private const val KEY_RETRO_UNDONE = "retro_undone"
        private const val KEY_DICTATIONS = "dictations_completed"
        private const val KEY_BEAM_BRANCHES = "beam_branches"
        private const val KEY_POST_DICT_FIXES = "post_dict_fixes"
        private const val KEY_ORPHAN_BYTES = "orphan_bytes_cleaned"
        private const val KEY_LAST_LOOKUP_US = "last_lookup_us"
        private const val KEY_LAST_LM_MS = "last_lm_ms"
        private const val KEY_LAST_DICT_MS = "last_dict_ms"
        private const val KEY_MAX_BIAS_PM = "max_bias_permille"
    }
}
