package app.opendictate.android.ime

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.opendictate.android.R
import app.opendictate.android.core.AutocorrectEngine
import app.opendictate.android.core.EmojiCatalog
import app.opendictate.android.core.NoOpTypingLanguageModel
import app.opendictate.android.core.OnnxTypingLanguageModel
import app.opendictate.android.core.RecoveryStore
import app.opendictate.android.core.RetroactiveRepair
import app.opendictate.android.core.Suggestions
import app.opendictate.android.core.WordFrequency
import app.opendictate.android.speech.AudioRecorder
import app.opendictate.android.speech.ModelManager
import app.opendictate.android.speech.ParakeetOnnxEngine
import app.opendictate.android.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * OpenDictate Android Input Method (QWERTZ + Emojis + local Parakeet dictation + DACH autocorrect).
 * Never performs network access and never reads password, OTP, or no-suggestion fields.
 */
class OpenDictateImeService : InputMethodService() {

    private enum class ShiftState { OFF, ONCE, CAPS }
    private enum class KeyboardMode { LETTERS, SYMBOLS, EMOJI }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var modelManager: ModelManager
    private lateinit var recoveryStore: RecoveryStore
    private val recorder = AudioRecorder()

    private var autocorrect = AutocorrectEngine()
    private var retroactive = RetroactiveRepair()
    private var parakeet: ParakeetOnnxEngine? = null
    private var typingLm: OnnxTypingLanguageModel? = null
    private var dictatingBusy = false
    private var suggestionJob: Job? = null
    private var retroJob: Job? = null

    private var shiftState = ShiftState.ONCE
    private var lastShiftTapMs = 0L
    private var keyboardMode = KeyboardMode.LETTERS
    private var emojiCategories: List<List<String>> = EmojiCatalog.FALLBACK_CATEGORIES
    private var emojiRecents: List<String> = emptyList()
    private var selectedEmojiTab = 1
    private var allowAutocorrectForField = true
    private var currentSuggestions = Suggestions.NONE

    private val letterKeyViews = ArrayList<Pair<String, TextView>>(32)
    private var shiftKeyView: TextView? = null

    private lateinit var rootLayout: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var slotTyped: TextView
    private lateinit var slotBest: TextView
    private lateinit var slotSecond: TextView
    private lateinit var micButton: TextView
    private lateinit var keysContainer: LinearLayout

    override fun onCreate() {
        super.onCreate()
        modelManager = ModelManager(applicationContext)
        recoveryStore = RecoveryStore(File(filesDir, "recovery"))
        emojiRecents = EmojiCatalog.deserializeRecents(
            getSharedPreferences(EMOJI_PREFS, MODE_PRIVATE).getString(KEY_EMOJI_RECENTS, null)
        )

        // Load German 50k word + bigram list and Unicode emoji catalog off the main thread.
        scope.launch(Dispatchers.IO) {
            val freq = runCatching {
                assets.open("wortschatz-de.txt").use { w ->
                    assets.open("wortschatz-de-pairs.txt").use { p ->
                        WordFrequency.load(w, p)
                    }
                }
            }.getOrDefault(WordFrequency())

            val loadedEmojis = runCatching {
                val glyphPaint = Paint().apply { textSize = 32f }
                assets.open("emoji.txt").use { stream ->
                    EmojiCatalog.parse(stream) { glyphPaint.hasGlyph(it) }
                }
            }.getOrDefault(EmojiCatalog.FALLBACK_CATEGORIES)

            val loadedLm = OnnxTypingLanguageModel.tryLoad(
                File(modelManager.typingLmDir, "opendictate_typing_lm_int8.onnx"),
                File(modelManager.typingLmDir, "vocab.tsv")
            )
            withContext(Dispatchers.Main) {
                typingLm = loadedLm
                val lm = loadedLm ?: NoOpTypingLanguageModel
                autocorrect = AutocorrectEngine(frequency = freq, typingLM = lm)
                retroactive = RetroactiveRepair(frequency = freq, typingLM = lm)
                emojiCategories = loadedEmojis
                if (::keysContainer.isInitialized && keyboardMode == KeyboardMode.EMOJI) {
                    rebuildKeys()
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        parakeet?.close()
        typingLm?.close()
    }

    override fun onCreateInputView(): View {
        val bg = ContextCompat.getColor(this, R.color.od_surface_sunken)
        val surface = ContextCompat.getColor(this, R.color.od_surface)
        val ink = ContextCompat.getColor(this, R.color.od_ink)
        val muted = ContextCompat.getColor(this, R.color.od_ink_muted)
        val signal = ContextCompat.getColor(this, R.color.od_signal)
        val onSignal = ContextCompat.getColor(this, R.color.od_on_signal)

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        window?.window?.let { win ->
            @Suppress("DEPRECATION")
            win.navigationBarColor = bg
            val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            WindowInsetsControllerCompat(win, win.decorView).isAppearanceLightNavigationBars = !isNight
        }
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                dp(4) + bars.left,
                dp(4),
                dp(4) + bars.right,
                dp(12) + bars.bottom
            )
            insets
        }

        // Top suggestion & dictation strip.
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(44)
            )
        }

        slotTyped = stripChip(muted) { applySuggestion(currentSuggestions.typed, rememberOwn = true) }
        slotBest = stripChip(ink, bold = true) { currentSuggestions.best?.let { applySuggestion(it) } }
        slotSecond = stripChip(muted) { currentSuggestions.second?.let { applySuggestion(it) } }

        statusView = TextView(this).apply {
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 3f)
        }

        micButton = TextView(this).apply {
            text = "Mikro"
            setTextColor(onSignal)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = pillDrawable(signal, dp(10).toFloat())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34)
            ).apply { marginStart = dp(6) }
            setOnClickListener { toggleDictation() }
        }

        strip.addView(slotTyped)
        strip.addView(slotBest)
        strip.addView(slotSecond)
        strip.addView(statusView)
        strip.addView(micButton)
        rootLayout.addView(strip)

        keysContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        rootLayout.addView(keysContainer)
        rebuildKeys()
        ViewCompat.requestApplyInsets(rootLayout)
        return rootLayout
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        allowAutocorrectForField = isAutocorrectAllowed(info)
        if (keyboardMode == KeyboardMode.EMOJI) {
            keyboardMode = KeyboardMode.LETTERS
        }
        retroactive.clear()
        updateAutoShift()
        refreshSuggestions()
        rebuildKeys()
    }

    private fun isAutocorrectAllowed(info: EditorInfo?): Boolean {
        if (info == null) return true
        val inputType = info.inputType
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val flags = inputType and InputType.TYPE_MASK_FLAGS
        if (cls != InputType.TYPE_CLASS_TEXT) return false
        if ((flags and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0) return false
        return when (variation) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> false
            else -> true
        }
    }

    private fun rebuildKeys() {
        keysContainer.removeAllViews()
        letterKeyViews.clear()
        shiftKeyView = null
        if (keyboardMode == KeyboardMode.EMOJI) {
            buildEmojiPanel()
            return
        }

        val isSymbols = keyboardMode == KeyboardMode.SYMBOLS
        val rows = if (isSymbols) SYMBOL_ROWS else QWERTZ_ROWS
        for ((rowIdx, row) in rows.withIndex()) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(48)
                ).apply { topMargin = dp(4) }
            }
            if (rowIdx == 2) {
                val shiftView = actionKey(
                    label = if (isSymbols) "ABC" else when (shiftState) {
                        ShiftState.OFF -> "⇧"
                        ShiftState.ONCE -> "⇧"
                        ShiftState.CAPS -> "⇪"
                    },
                    active = !isSymbols && shiftState != ShiftState.OFF,
                    weight = 1.4f
                ) { onShiftPressed() }
                if (!isSymbols) shiftKeyView = shiftView
                rowLayout.addView(shiftView)
            }
            for (ch in row) {
                val label = if (!isSymbols && shiftState != ShiftState.OFF && ch != "ß") ch.uppercase() else ch
                lateinit var keyView: TextView
                keyView = letterKey(label) { commitCharacter(keyView.text.toString()) }
                if (!isSymbols) letterKeyViews.add(ch to keyView)
                rowLayout.addView(keyView)
            }
            if (rowIdx == 2) {
                rowLayout.addView(actionKey(label = "⌫", active = false, weight = 1.4f) { onBackspace() })
            }
            keysContainer.addView(rowLayout)
        }

        // Bottom row: 123, Emoji (long-press switches keyboard), ".", Space (cursor drag), ",", Enter.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(4) }
        }
        bottom.addView(actionKey(if (isSymbols) "ABC" else "123", false, 1.3f) {
            keyboardMode = if (isSymbols) KeyboardMode.LETTERS else KeyboardMode.SYMBOLS
            rebuildKeys()
        })
        bottom.addView(
            actionKey("😊", false, 1.0f) {
                selectedEmojiTab = if (emojiRecents.isNotEmpty()) 0 else 1
                keyboardMode = KeyboardMode.EMOJI
                rebuildKeys()
            }.apply {
                contentDescription = "Emojis (gedrückt halten für Tastaturwechsel)"
                setOnLongClickListener {
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showInputMethodPicker()
                    true
                }
            }
        )
        bottom.addView(letterKey(".", 0.9f) { commitPunctuation(".") })
        bottom.addView(spaceKey(4.4f))
        bottom.addView(letterKey(",", 0.9f) { commitPunctuation(",") })
        bottom.addView(actionKey("↵", active = true, weight = 1.5f) { onEnterPressed() })
        keysContainer.addView(bottom)
    }

    private fun updateLetterKeyCase() {
        if (keyboardMode != KeyboardMode.LETTERS || letterKeyViews.isEmpty()) return
        val upper = shiftState != ShiftState.OFF
        for ((baseChar, tv) in letterKeyViews) {
            val wanted = if (upper && baseChar != "ß") baseChar.uppercase() else baseChar
            if (tv.text.toString() != wanted) {
                tv.text = wanted
            }
        }
        shiftKeyView?.let { sv ->
            sv.text = if (shiftState == ShiftState.CAPS) "⇪" else "⇧"
            val active = shiftState != ShiftState.OFF
            sv.setTextColor(ContextCompat.getColor(this, if (active) R.color.od_on_signal else R.color.od_ink))
            sv.background = pillDrawable(
                ContextCompat.getColor(this, if (active) R.color.od_signal else R.color.od_line),
                dp(6).toFloat()
            )
        }
    }

    private fun buildEmojiPanel() {
        val emojis = if (selectedEmojiTab == 0) {
            emojiRecents
        } else {
            emojiCategories.getOrElse(selectedEmojiTab - 1) { emptyList() }
        }

        val gridContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        if (emojis.isEmpty()) {
            gridContent.addView(
                TextView(this).apply {
                    text = "Noch keine Emojis verwendet — wähle unten eine Kategorie."
                    setTextColor(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_ink_muted))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(40), dp(12), dp(12))
                }
            )
        } else {
            val cols = EMOJI_COLUMNS
            for (chunk in emojis.chunked(cols)) {
                val rowLayout = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(42)
                    )
                }
                for (emoji in chunk) {
                    rowLayout.addView(
                        TextView(this).apply {
                            text = emoji
                            contentDescription = emoji
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                            gravity = Gravity.CENTER
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                            attachTapHaptic(this)
                            setOnClickListener { commitEmoji(emoji) }
                        }
                    )
                }
                // Fill partial last row so cells stay aligned on the left.
                repeat(cols - chunk.size) {
                    rowLayout.addView(
                        View(this).apply {
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                        }
                    )
                }
                gridContent.addView(rowLayout)
            }
        }

        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(122)
            ).apply { topMargin = dp(4) }
            addView(gridContent)
        }
        keysContainer.addView(scroller)

        // Category selector bar matching iOS EmojiPanel: Recents + 8 Unicode categories.
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(34)
            ).apply { topMargin = dp(2) }
        }
        val activeBg = ContextCompat.getColor(this, R.color.od_signal)
        EmojiCatalog.TAB_ICONS.forEachIndexed { idx, icon ->
            val isActive = idx == selectedEmojiTab
            tabBar.addView(
                TextView(this).apply {
                    text = icon
                    contentDescription = EmojiCatalog.TAB_LABELS_DE[idx]
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    gravity = Gravity.CENTER
                    background = if (isActive) pillDrawable(activeBg, dp(6).toFloat()) else null
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        setMargins(dp(1), 0, dp(1), 0)
                    }
                    setOnClickListener {
                        if (selectedEmojiTab != idx) {
                            selectedEmojiTab = idx
                            rebuildKeys()
                        }
                    }
                }
            )
        }
        keysContainer.addView(tabBar)

        // Bottom row in Emoji mode: ABC, Space, Backspace (grapheme-safe), Enter.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(4) }
        }
        bottom.addView(actionKey("ABC", false, 1.4f) {
            keyboardMode = KeyboardMode.LETTERS
            rebuildKeys()
        })
        bottom.addView(spaceKey(4.8f))
        bottom.addView(actionKey("⌫", false, 1.5f) { onBackspace() })
        bottom.addView(actionKey("↵", active = true, weight = 1.5f) { onEnterPressed() })
        keysContainer.addView(bottom)
    }

    private fun commitEmoji(emoji: String) {
        val ic = currentInputConnection ?: return
        retroactive.clearUndo()
        ic.commitText(emoji, 1)
        emojiRecents = EmojiCatalog.recordRecent(emojiRecents, emoji)
        getSharedPreferences(EMOJI_PREFS, MODE_PRIVATE)
            .edit()
            .putString(KEY_EMOJI_RECENTS, EmojiCatalog.serializeRecents(emojiRecents))
            .apply()
        refreshSuggestions()
    }

    private fun onShiftPressed() {
        if (keyboardMode == KeyboardMode.SYMBOLS) {
            keyboardMode = KeyboardMode.LETTERS
            rebuildKeys()
            return
        }
        val now = System.currentTimeMillis()
        shiftState = when (shiftState) {
            ShiftState.OFF -> ShiftState.ONCE
            ShiftState.ONCE -> if (now - lastShiftTapMs < 350L) ShiftState.CAPS else ShiftState.OFF
            ShiftState.CAPS -> ShiftState.OFF
        }
        lastShiftTapMs = now
        updateLetterKeyCase()
    }

    private fun commitCharacter(ch: String) {
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        retroactive.clearUndo()
        ic.commitText(ch, 1)
        if (shiftState == ShiftState.ONCE) {
            shiftState = ShiftState.OFF
            updateLetterKeyCase()
        }
        refreshSuggestions()
    }

    private fun commitSpace() {
        val ic = currentInputConnection ?: return
        suggestionJob?.cancel()
        retroJob?.cancel()
        val before = ic.getTextBeforeCursor(160, 0)?.toString().orEmpty()
        val word = AutocorrectEngine.currentWordBefore(before)

        var committedWord = word
        val retroCandidates = currentSuggestions.candidatesForRetroactive

        if (allowAutocorrectForField && word.isNotEmpty() && currentSuggestions.replacesOnSpace) {
            val replacement = currentSuggestions.best
            if (replacement != null && replacement != word) {
                ic.deleteSurroundingText(word.length, 0)
                ic.commitText("$replacement ", 1)
                committedWord = replacement
            } else {
                ic.commitText(" ", 1)
            }
        } else {
            ic.commitText(" ", 1)
        }

        // Run retroactive t-1 repair off the UI main thread so Space never lags.
        if (allowAutocorrectForField && committedWord.isNotEmpty()) {
            val afterCommit = ic.getTextBeforeCursor(180, 0)?.toString().orEmpty()
            val prefixBefore = before.dropLast(word.length)
            retroJob = scope.launch(Dispatchers.Default) {
                val repair = retroactive.evaluate(afterCommit, committedWord, trailingSeparator = " ")
                if (repair != null) {
                    withContext(Dispatchers.Main) {
                        val liveIc = currentInputConnection ?: return@withContext
                        val liveBefore = liveIc.getTextBeforeCursor(180, 0)?.toString().orEmpty()
                        if (liveBefore.endsWith(repair.undo.restoreText)) {
                            liveIc.deleteSurroundingText(repair.deleteChars, 0)
                            liveIc.commitText(repair.replacement, 1)
                        }
                    }
                } else {
                    retroactive.recordCommittedWord(prefixBefore, committedWord, retroCandidates)
                }
            }
        } else {
            retroactive.clear()
        }

        updateAutoShift()
        updateLetterKeyCase()
        refreshSuggestions()
    }

    private fun commitPunctuation(mark: String) {
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        retroactive.clearUndo()
        ic.commitText(mark, 1)
        if (mark == ".") {
            updateAutoShift()
            updateLetterKeyCase()
        }
        refreshSuggestions()
    }

    private fun onBackspace() {
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        val before = ic.getTextBeforeCursor(180, 0)?.toString().orEmpty()
        val undo = retroactive.consumeUndoIfApplicable(before)
        if (undo != null) {
            ic.deleteSurroundingText(undo.deleteCountOnUndo, 0)
            ic.commitText(undo.restoreText, 1)
            refreshSuggestions()
            return
        }
        val deleteCount = EmojiCatalog.lastGraphemeLength(before)
        ic.deleteSurroundingText(deleteCount, 0)
        updateAutoShift()
        updateLetterKeyCase()
        refreshSuggestions()
    }

    private fun onEnterPressed() {
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        retroactive.clear()
        val action = currentInputEditorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val multiLine = (currentInputEditorInfo?.inputType?.and(InputType.TYPE_TEXT_FLAG_MULTI_LINE) ?: 0) != 0
        if (!multiLine && action in listOf(
                EditorInfo.IME_ACTION_SEND,
                EditorInfo.IME_ACTION_SEARCH,
                EditorInfo.IME_ACTION_GO,
                EditorInfo.IME_ACTION_DONE,
                EditorInfo.IME_ACTION_NEXT
            )
        ) {
            ic.performEditorAction(action)
        } else {
            ic.commitText("\n", 1)
        }
        updateAutoShift()
        updateLetterKeyCase()
        refreshSuggestions()
    }

    private fun applySuggestion(chosen: String, rememberOwn: Boolean = false) {
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        val before = ic.getTextBeforeCursor(160, 0)?.toString().orEmpty()
        val word = AutocorrectEngine.currentWordBefore(before)
        if (word.isEmpty()) return
        if (rememberOwn) autocorrect.rememberOwnWord(chosen)
        ic.deleteSurroundingText(word.length, 0)
        ic.commitText("$chosen ", 1)
        retroactive.clear()
        updateAutoShift()
        updateLetterKeyCase()
        refreshSuggestions()
    }

    private fun refreshSuggestions() {
        suggestionJob?.cancel()
        val before = currentInputConnection?.getTextBeforeCursor(160, 0)?.toString().orEmpty()
        val word = AutocorrectEngine.currentWordBefore(before)
        val prev = AutocorrectEngine.previousWordBefore(before)
        val leftContext = before.dropLast(word.length)

        // Instant (< 1 ms) Wortschatz + QWERTZ ranking on the UI thread — never blocks touch/haptics.
        currentSuggestions = autocorrect.suggestions(
            word = word,
            previousWord = prev,
            leftContext = leftContext,
            allowAutocorrect = allowAutocorrectForField,
            useNeuralLm = false
        )
        renderSuggestionChips(currentSuggestions)

        // Debounced top-3 neural LM refinement on a background worker once typing pauses briefly.
        if (allowAutocorrectForField && typingLm?.isReady == true &&
            word.length >= 2 && leftContext.isNotBlank() && currentSuggestions.best != null
        ) {
            suggestionJob = scope.launch(Dispatchers.Default) {
                delay(LM_DEBOUNCE_MS)
                val refined = autocorrect.suggestions(
                    word = word,
                    previousWord = prev,
                    leftContext = leftContext,
                    allowAutocorrect = true,
                    useNeuralLm = true
                )
                withContext(Dispatchers.Main) {
                    val liveBefore = currentInputConnection?.getTextBeforeCursor(160, 0)?.toString().orEmpty()
                    if (AutocorrectEngine.currentWordBefore(liveBefore) == word) {
                        currentSuggestions = refined
                        renderSuggestionChips(refined)
                    }
                }
            }
        }
    }

    private fun renderSuggestionChips(suggestions: Suggestions) {
        slotTyped.text = if (suggestions.typed.isNotEmpty()) "„${suggestions.typed}“" else ""
        slotBest.text = suggestions.best.orEmpty()
        slotSecond.text = suggestions.second.orEmpty()
    }

    private fun updateAutoShift() {
        if (shiftState == ShiftState.CAPS) return
        val before = currentInputConnection?.getTextBeforeCursor(4, 0)?.toString().orEmpty()
        val atStart = before.isEmpty() || before.endsWith("\n") ||
            before.endsWith(". ") || before.endsWith("! ") || before.endsWith("? ")
        shiftState = if (atStart) ShiftState.ONCE else ShiftState.OFF
    }

    // MARK: Local Parakeet Dictation

    private fun toggleDictation() {
        if (dictatingBusy) return
        if (recorder.isRecording) {
            stopAndTranscribe()
            return
        }
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            showStatus("Mikrofon-Recht fehlt – öffne Einrichtung …")
            openSetupApp()
            return
        }
        if (!modelManager.isSpeechModelReady()) {
            showStatus("Sprachmodell fehlt – öffne Einrichtung …")
            openSetupApp()
            return
        }
        try {
            recorder.start(onAutoStop = { scope.launch { stopAndTranscribe() } })
            micButton.text = "Stopp"
            micButton.setTextColor(Color.WHITE)
            micButton.background = pillDrawable(ContextCompat.getColor(this, R.color.od_rec), dp(10).toFloat())
            showStatus("Ich höre zu … tippe Stopp zum Einfügen")
        } catch (_: Exception) {
            showStatus("Mikrofon konnte nicht gestartet werden.")
        }
    }

    private fun stopAndTranscribe() {
        if (dictatingBusy) return
        dictatingBusy = true
        micButton.text = "…"
        micButton.setTextColor(ContextCompat.getColor(this, R.color.od_ink))
        micButton.background = pillDrawable(ContextCompat.getColor(this, R.color.od_line), dp(10).toFloat())
        showStatus("Schreibe lokal …")

        val tempWav = File(cacheDir, "dictation_${System.currentTimeMillis()}.wav")
        scope.launch(Dispatchers.IO) {
            var keepForRecovery = false
            try {
                val samples = recorder.stopToWav(tempWav)
                if (samples < 4_000) {
                    keepForRecovery = samples > 0
                    withContext(Dispatchers.Main) { showStatus("Aufnahme zu kurz.") }
                } else {
                    val engine = parakeet ?: ParakeetOnnxEngine.load(modelManager.speechDir).also { parakeet = it }
                    val transcript = engine.transcribeWav(tempWav)
                    if (transcript.isBlank()) {
                        keepForRecovery = true
                        withContext(Dispatchers.Main) { showStatus("Kein Text erkannt – Aufnahme gesichert.") }
                    } else {
                        val delivered = withContext(Dispatchers.Main) {
                            val ic = currentInputConnection
                            if (ic != null) {
                                ic.commitText("$transcript ", 1)
                                true
                            } else {
                                false
                            }
                        }
                        if (!delivered) {
                            keepForRecovery = true
                            withContext(Dispatchers.Main) { showStatus("Kein Textfeld aktiv – Aufnahme gesichert.") }
                        } else {
                            withContext(Dispatchers.Main) { clearStatus() }
                        }
                    }
                }
            } catch (_: Exception) {
                keepForRecovery = tempWav.isFile && tempWav.length() > 44
                withContext(Dispatchers.Main) { showStatus("Erkennung fehlgeschlagen – Aufnahme gesichert.") }
            } finally {
                if (keepForRecovery && tempWav.isFile) {
                    val saved = runCatching { recoveryStore.saveCopy(tempWav) }.isSuccess
                    if (saved) tempWav.delete()
                } else {
                    tempWav.delete()
                }
                withContext(Dispatchers.Main) {
                    dictatingBusy = false
                    micButton.text = "Mikro"
                    micButton.setTextColor(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_on_signal))
                    micButton.background = pillDrawable(
                        ContextCompat.getColor(this@OpenDictateImeService, R.color.od_signal),
                        dp(10).toFloat()
                    )
                    refreshSuggestions()
                }
            }
        }
    }

    private fun openSetupApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun showStatus(msg: String) {
        slotTyped.visibility = View.GONE
        slotBest.visibility = View.GONE
        slotSecond.visibility = View.GONE
        statusView.text = msg
        statusView.visibility = View.VISIBLE
    }

    private fun clearStatus() {
        statusView.visibility = View.GONE
        slotTyped.visibility = View.VISIBLE
        slotBest.visibility = View.VISIBLE
        slotSecond.visibility = View.VISIBLE
    }

    // MARK: View helpers

    private fun stripChip(color: Int, bold: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener { onClick() }
        }

    private fun letterKey(label: String, weight: Float = 1f, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_ink))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            background = pillDrawable(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_surface), dp(6).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            attachTapHaptic(this)
            setOnClickListener { onClick() }
        }

    private fun actionKey(label: String, active: Boolean, weight: Float, onClick: () -> Unit): TextView {
        val bgColor = ContextCompat.getColor(this, if (active) R.color.od_signal else R.color.od_line)
        val fgColor = ContextCompat.getColor(this, if (active) R.color.od_on_signal else R.color.od_ink)
        return TextView(this).apply {
            text = label
            setTextColor(fgColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = pillDrawable(bgColor, dp(6).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            attachTapHaptic(this)
            setOnClickListener { onClick() }
        }
    }

    private fun attachTapHaptic(view: View) {
        view.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
            false
        }
    }

    private fun spaceKey(weight: Float): TextView {
        var downX = 0f
        var dragged = false
        val stepPx = dp(16).toFloat()
        return TextView(this).apply {
            text = "Deutsch · OpenDictate"
            setTextColor(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_ink_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            background = pillDrawable(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_surface), dp(6).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        downX = event.x
                        dragged = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.x - downX
                        if (abs(dx) >= stepPx) {
                            dragged = true
                            val ic = currentInputConnection
                            if (ic != null) {
                                val steps = (dx / stepPx).toInt()
                                val keyCode = if (steps > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                                repeat(abs(steps)) {
                                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                                }
                            }
                            downX = event.x
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragged) commitSpace()
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun pillDrawable(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val EMOJI_PREFS = "opendictate_emoji"
        private const val KEY_EMOJI_RECENTS = "recents"
        private const val EMOJI_COLUMNS = 8
        private const val LM_DEBOUNCE_MS = 90L

        private val QWERTZ_ROWS = listOf(
            listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p", "ü"),
            listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "ö", "ä"),
            listOf("y", "x", "c", "v", "b", "n", "m", "ß")
        )
        private val SYMBOL_ROWS = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            listOf("-", "/", ":", ";", "(", ")", "€", "&", "@", "\""),
            listOf("?", "!", "'", "+", "=", "_", "#", "%")
        )
    }
}
