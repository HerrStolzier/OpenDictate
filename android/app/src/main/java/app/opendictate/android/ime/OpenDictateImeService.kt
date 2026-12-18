package app.opendictate.android.ime

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Paint
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.opendictate.android.R
import app.opendictate.android.core.AdaptiveTouchModel
import app.opendictate.android.core.AndroidEditorBridge
import app.opendictate.android.core.AutocorrectEngine
import app.opendictate.android.core.DictationPostProcessor
import app.opendictate.android.core.EditorBridge
import app.opendictate.android.core.EmojiCatalog
import app.opendictate.android.core.InputFieldPolicy
import app.opendictate.android.core.KeyboardModePolicy
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.LocalClipboardStore
import app.opendictate.android.core.NoOpTypingLanguageModel
import app.opendictate.android.core.OnnxTypingLanguageModel
import app.opendictate.android.core.RecoveryStore
import app.opendictate.android.core.RetroactiveRepair
import app.opendictate.android.core.Suggestions
import app.opendictate.android.core.SwipeDecoder
import app.opendictate.android.core.TextEditorSession
import app.opendictate.android.core.TokenPolicy
import app.opendictate.android.core.TypingLanguageModel
import app.opendictate.android.core.WordFrequency
import app.opendictate.android.speech.ModelManager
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
import kotlin.math.max

/**
 * OpenDictate Android Input Method — lean lifecycle coordinator wiring modular subsystems:
 * - [KeyboardPlaneView]: hardware-accelerated single-Canvas QWERTZ/Symbols plane with swipe & rollover
 * - [TextEditorSession]: Android composing-region (`setComposingText` + atomic `commitText`) & undo stack
 * - [InputFieldPolicy]: crisp separation of sensitive, numeric, address, suggestion, swipe & auto-replace modes
 * - [SuggestionStripController]: deterministic top strip (Status > Inline Autofill > Suggestion chips)
 * - [WordFrequency] + [AutocorrectEngine] + [SwipeDecoder] + [RetroactiveRepair]: offline DACH engines
 * - [KeyboardPanels]: Emoji picker/search & RAM-only local clipboard drawer
 * - [DictationController]: 100% local Parakeet ONNX dictation with bounded recovery (max 5 / 24h)
 */
class OpenDictateImeService : InputMethodService(), KeyboardPlaneView.Listener {

    private enum class ShiftState { OFF, ONCE, CAPS }
    private enum class PanelMode { KEYBOARD, EMOJI, CLIPBOARD }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: KeyboardPreferences
    private lateinit var modelManager: ModelManager
    private lateinit var recoveryStore: RecoveryStore
    private lateinit var dictation: DictationController

    private val editor = TextEditorSession()
    private val clipboardStore = LocalClipboardStore()
    private val adaptiveTouch = AdaptiveTouchModel()

    private var wordFrequency = WordFrequency()
    private var dictionaryReady = false
    private var typingLm: OnnxTypingLanguageModel? = null
    private var autocorrect = AutocorrectEngine()
    private var retroactive = RetroactiveRepair()
    private var dictationPostProcessor = DictationPostProcessor()
    private var swipeDecoder = SwipeDecoder()

    private var fieldPolicy = InputFieldPolicy.fromEditorInfo(null)
    private var currentSuggestions = Suggestions.NONE
    private var activeRevertOriginal: String? = null
    private var suggestionJob: Job? = null
    private var retroJob: Job? = null

    private var syncedLearnedVersion = -1
    private var adaptiveSaveCounter = 0
    private val sessionUnseenWordCounts = HashMap<String, Int>(64)

    private var shiftState = ShiftState.ONCE
    private var lastShiftTapMs = 0L
    private var lastDigitTypedMs = 0L
    private var lastInputPackageName: String? = null
    private var panelMode = PanelMode.KEYBOARD
    private var emojiCategories: List<List<String>> = EmojiCatalog.FALLBACK_CATEGORIES
    private var emojiRecents: List<String> = emptyList()
    private var selectedEmojiTab = 1
    private var emojiSearchQuery = ""
    private var emojiSearchActive = false
    private var lastAppliedBottomInsetPx = 0

    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var strip: SuggestionStripController
    private lateinit var bodySlot: FrameLayout
    private lateinit var keyboardPlane: KeyboardPlaneView
    private lateinit var bottomInsetSpacer: View
    private lateinit var popupOverlay: KeyPopupOverlayView
    // Stores an API 30+ InlineSuggestionsResponse that arrives before onCreateInputView() initializes strip.
    private var pendingEarlyInlineResponse: Any? = null
    private var pendingEarlyInlineResponseAtMs: Long = 0L

    private var clipboardManager: ClipboardManager? = null
    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        captureClipboardItem()
    }

    override fun onCreate() {
        super.onCreate()
        prefs = KeyboardPreferences(applicationContext)
        modelManager = ModelManager(applicationContext)
        recoveryStore = RecoveryStore(File(filesDir, "recovery"))
        syncLearnedPreferencesFromStore(force = true)

        emojiRecents = EmojiCatalog.deserializeRecents(
            getSharedPreferences(EMOJI_PREFS, MODE_PRIVATE).getString(KEY_EMOJI_RECENTS, null)
        )
        clipboardManager = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
        runCatching { clipboardManager?.addPrimaryClipChangedListener(clipboardListener) }

        dictation = DictationController(
            context = this,
            scope = scope,
            prefs = prefs,
            modelManager = modelManager,
            recoveryStore = recoveryStore,
            getPostProcessor = { dictationPostProcessor },
            allowPostProcessLm = { fieldPolicy.allowLearning },
            onStatus = { if (::strip.isInitialized) strip.showStatus(it) },
            onTransientStatus = { if (::strip.isInitialized) strip.showTransientStatus(it) },
            onClearStatus = { if (::strip.isInitialized) strip.clearStatus() },
            onMicIdle = { if (::strip.isInitialized) strip.setMicStateIdle() },
            onMicRecording = { if (::strip.isInitialized) strip.setMicStateRecording() },
            onMicBusy = { if (::strip.isInitialized) strip.setMicStateBusy() },
            onOpenSetupApp = { openSetupApp() },
            onDeliverText = { text ->
                val bridge = activeBridge() ?: return@DictationController false
                editor.commitRawText(bridge, "$text ")
                true
            },
            onFinished = {
                updateAutoShiftFromBuffer()
                scheduleSuggestions()
            }
        )

        // Load dictionary, emojis, and optional ONNX LM in 3 independent background tasks so
        // emoji glyph checks or ONNX startup NEVER delay autocorrect, suggestions, or swipe!
        loadDictionaryAsync()
        loadEmojisAsync()
        loadTypingLmAsync()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipboardListener) }
        flushAdaptiveTouchIfDirty()
        dictation.close()
        scope.cancel()
        typingLm?.close()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        val bg = ContextCompat.getColor(this, R.color.od_surface_sunken)

        rootFrame = KeyboardRootFrame(this).apply {
            setBackgroundColor(bg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        styleNavigationBar(bg)

        strip = SuggestionStripController(
            context = this,
            scope = scope,
            onHaptic = { triggerHaptic(it) },
            onSlotClick = { idx, clipText -> onSuggestionSlotClicked(idx, clipText) },
            onSlotLongClick = { idx -> onSuggestionSlotLongClicked(idx) },
            onClipboardToggle = {
                panelMode = if (panelMode == PanelMode.CLIPBOARD) PanelMode.KEYBOARD else PanelMode.CLIPBOARD
                renderPanelMode()
            },
            onMicToggle = { dictation.toggle() }
        )
        mainColumn.addView(strip.rootView)

        bodySlot = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        keyboardPlane = KeyboardPlaneView(this).apply {
            listener = this@OpenDictateImeService
            adaptiveTouch = this@OpenDictateImeService.adaptiveTouch
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        applyPreferencesToPlane()
        bodySlot.addView(keyboardPlane)
        mainColumn.addView(bodySlot)

        bottomInsetSpacer = View(this).apply {
            setBackgroundColor(bg)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                fallbackBottomInsetPx()
            )
        }
        mainColumn.addView(bottomInsetSpacer)

        popupOverlay = KeyPopupOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        rootFrame.addView(mainColumn)
        rootFrame.addView(popupOverlay)

        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            applySafeInsets(insets)
            insets
        }
        rootFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            popupOverlay.planeTopOffsetY = bodySlot.top.toFloat()
        }
        ViewCompat.requestApplyInsets(rootFrame)
        strip.onStartInputView()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val early = pendingEarlyInlineResponse as? InlineSuggestionsResponse
            pendingEarlyInlineResponse = null
            pendingEarlyInlineResponseAtMs = 0L
            if (early != null) {
                strip.handleInlineSuggestionsResponse(early, viewReady = true)
            }
        }
        return rootFrame
    }

    override fun onWindowShown() {
        super.onWindowShown()
        if (::rootFrame.isInitialized) {
            applySafeInsets(ViewCompat.getRootWindowInsets(rootFrame))
            ViewCompat.requestApplyInsets(rootFrame)
        }
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        fieldPolicy = InputFieldPolicy.fromEditorInfo(attribute)
        if (::strip.isInitialized) {
            strip.onStartInput(restarting)
        }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        val now = System.currentTimeMillis()
        if (now - pendingEarlyInlineResponseAtMs > SuggestionStripController.FRESH_AUTOFILL_WINDOW_MS) {
            pendingEarlyInlineResponse = null
            pendingEarlyInlineResponseAtMs = 0L
        }
        editor.finishComposing(activeBridge())
        if (::strip.isInitialized) {
            strip.onFinishInput()
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        fieldPolicy = InputFieldPolicy.fromEditorInfo(info)
        syncLearnedPreferencesFromStore(force = false)
        if (::strip.isInitialized) {
            strip.onStartInputView()
        }

        if (panelMode != PanelMode.KEYBOARD) {
            panelMode = PanelMode.KEYBOARD
            emojiSearchActive = false
            emojiSearchQuery = ""
        }
        applyPreferencesToPlane()

        val samePackage = info?.packageName != null && info.packageName == lastInputPackageName
        val elapsedSinceDigit = if (lastDigitTypedMs > 0L) {
            System.currentTimeMillis() - lastDigitTypedMs
        } else {
            Long.MAX_VALUE
        }
        keyboardPlane.isSymbolsMode = KeyboardModePolicy.shouldUseSymbolsMode(
            inputType = info?.inputType ?: 0,
            wasSymbolsMode = keyboardPlane.isSymbolsMode,
            samePackage = samePackage,
            elapsedSinceLastDigitMs = elapsedSinceDigit
        )
        lastInputPackageName = info?.packageName
        keyboardPlane.enterLabel = fieldPolicy.enterLabel
        renderPanelMode()

        editor.startField(
            bridge = activeBridge(),
            useComposingRegion = fieldPolicy.useComposingRegion,
            restarting = restarting,
            initialSelStart = info?.initialSelStart ?: -1,
            initialSelEnd = info?.initialSelEnd ?: -1
        )
        retroactive.clear()
        updateAutoShiftFromBuffer()
        scheduleSuggestions()

        if (::rootFrame.isInitialized) {
            applySafeInsets(ViewCompat.getRootWindowInsets(rootFrame))
            ViewCompat.requestApplyInsets(rootFrame)
            rootFrame.requestLayout()
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (editor.onEditorSelectionUpdate(activeBridge(), newSelStart, newSelEnd)) {
            retroactive.clear()
            updateAutoShiftFromBuffer()
            scheduleSuggestions()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::keyboardPlane.isInitialized) {
            keyboardPlane.refreshLayoutAfterConfigChange()
        }
        if (::rootFrame.isInitialized) {
            applySafeInsets(ViewCompat.getRootWindowInsets(rootFrame))
            ViewCompat.requestApplyInsets(rootFrame)
            rootFrame.requestLayout()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        if (!finishingInput) {
            pendingEarlyInlineResponse = null
            pendingEarlyInlineResponseAtMs = 0L
        }
        editor.finishComposing(activeBridge())
        if (::keyboardPlane.isInitialized) {
            keyboardPlane.cancelAllGestures()
        }
        if (::strip.isInitialized) {
            strip.onFinishInputView(finishingInput)
        }
        flushAdaptiveTouchIfDirty()
    }

    // MARK: Android 11+ Inline Autofill

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest {
        return if (::strip.isInitialized) {
            strip.createInlineSuggestionsRequest(uiExtras)
        } else {
            buildInlineSuggestionsRequest(this, uiExtras)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        if (!::strip.isInitialized) {
            if (response.inlineSuggestions.isEmpty()) {
                pendingEarlyInlineResponse = null
                pendingEarlyInlineResponseAtMs = 0L
            } else {
                pendingEarlyInlineResponse = response
                pendingEarlyInlineResponseAtMs = System.currentTimeMillis()
            }
            android.util.Log.i(
                SuggestionStripController.AUTOFILL_LOG_TAG,
                "early response buffered count=${response.inlineSuggestions.size}"
            )
            return true
        }
        return strip.handleInlineSuggestionsResponse(response, viewReady = ::rootFrame.isInitialized)
    }

    // MARK: KeyboardPlaneView.Listener

    override fun onCharacter(text: String, keyChar: Char?, offsetDx: Float, offsetDy: Float) {
        if (emojiSearchActive) {
            emojiSearchQuery += text.lowercase()
            renderPanelMode()
            return
        }
        val bridge = activeBridge() ?: return
        retroJob?.cancel()
        retroactive.clearUndo()
        dismissAutofillForTyping()

        editor.typeCharacter(bridge, text)
        if (text.length == 1 && text[0].isDigit()) {
            lastDigitTypedMs = System.currentTimeMillis()
        }

        if (fieldPolicy.allowLearning && prefs.adaptiveTouchEnabled && keyChar != null) {
            adaptiveTouch.record(keyChar, offsetDx, offsetDy)
            adaptiveSaveCounter++
            if (adaptiveSaveCounter >= 25) {
                flushAdaptiveTouchIfDirty()
            }
        }

        if (shiftState == ShiftState.ONCE) {
            shiftState = ShiftState.OFF
            syncShiftVisual()
        }
        scheduleSuggestions()
    }

    override fun onPunctuation(mark: String) {
        if (emojiSearchActive) {
            emojiSearchQuery += mark
            renderPanelMode()
            return
        }
        val bridge = activeBridge() ?: return
        retroJob?.cancel()
        retroactive.clearUndo()
        dismissAutofillForTyping()

        editor.typePunctuation(bridge, mark)
        if (mark.length == 1 && mark[0].isDigit()) {
            lastDigitTypedMs = System.currentTimeMillis()
        }
        if (mark in SENTENCE_END_MARKS) {
            updateAutoShiftFromBuffer()
        }
        scheduleSuggestions()
    }

    override fun onSpace() {
        if (emojiSearchActive) {
            emojiSearchQuery += " "
            renderPanelMode()
            return
        }
        val bridge = activeBridge() ?: return
        suggestionJob?.cancel()
        retroJob?.cancel()
        dismissAutofillForTyping()

        if (editor.tryDoubleSpacePeriod(bridge, System.currentTimeMillis(), prefs.doubleSpacePeriod)) {
            retroactive.clear()
            updateAutoShiftFromBuffer()
            scheduleSuggestions()
            return
        }

        val before = editor.textBeforeCursor
        val word = editor.currentWordBeforeCursor()
        val prev = editor.previousWordBeforeCursor()
        val leftContext = before.dropLast(word.length)
        val isMidWord = editor.isMidWord
        val wasSuppressed = editor.isAutoCorrectSuppressed(word)

        // CRITICAL: Never trust stale/cancelled async suggestions on fast Space!
        // Compute synchronously (< 1 ms) whenever the cached suggestion does not match `word`.
        val freshSuggestions = if (!isMidWord && word.isNotEmpty() && fieldPolicy.allowSuggestions) {
            if (!currentSuggestions.isNextWordPrediction && currentSuggestions.typed == word) {
                currentSuggestions
            } else {
                autocorrect.suggestions(
                    word = word,
                    previousWord = prev,
                    leftContext = leftContext,
                    allowAutocorrect = true,
                    useNeuralLm = false,
                    allowAutoReplaceOnSpace = fieldPolicy.allowAutoReplaceOnSpace
                )
            }
        } else {
            currentSuggestions
        }

        val replacement = if (fieldPolicy.allowAutoReplaceOnSpace &&
            !isMidWord &&
            !wasSuppressed &&
            !freshSuggestions.isNextWordPrediction &&
            word.isNotEmpty() &&
            freshSuggestions.replacesOnSpace
        ) {
            freshSuggestions.best
        } else {
            null
        }

        val committedWord = editor.commitSpace(bridge, word, replacement)
        val didReplace = replacement != null && replacement != word

        if (!didReplace && fieldPolicy.allowLearning && !isMidWord && word.isNotEmpty()) {
            maybeLearnDeliberateWord(word, wasSuppressed)
        }

        // Background retroactive t-1 repair (never blocks UI thread!).
        if (fieldPolicy.allowAutoReplaceOnSpace && !isMidWord && committedWord.isNotEmpty()) {
            val afterCommitSnapshot = editor.textBeforeCursor
            val prefixBefore = before.dropLast(word.length)
            val retroCandidates = freshSuggestions.candidatesForRetroactive
            retroJob = scope.launch(Dispatchers.Default) {
                val repair = retroactive.evaluate(afterCommitSnapshot, committedWord, trailingSeparator = " ")
                if (repair != null) {
                    withContext(Dispatchers.Main) {
                        val liveBridge = activeBridge() ?: return@withContext
                        editor.applyRetroactiveRepair(liveBridge, repair)
                    }
                } else {
                    retroactive.recordCommittedWord(prefixBefore, committedWord, retroCandidates)
                }
            }
        } else {
            retroactive.clear()
        }

        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    override fun onCursorMove(steps: Int) {
        val bridge = activeBridge() ?: return
        editor.moveCursor(bridge, steps)
        retroactive.clear()
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    override fun onBackspaceChar() {
        if (emojiSearchActive) {
            if (emojiSearchQuery.isNotEmpty()) {
                emojiSearchQuery = emojiSearchQuery.dropLast(1)
            } else {
                emojiSearchActive = false
            }
            renderPanelMode()
            return
        }
        val bridge = activeBridge() ?: return
        retroJob?.cancel()
        if (editor.backspaceChar(bridge, retroactive)) {
            updateAutoShiftFromBuffer()
            scheduleSuggestions()
        }
    }

    override fun onBackspaceWord() {
        if (emojiSearchActive) {
            emojiSearchQuery = ""
            renderPanelMode()
            return
        }
        val bridge = activeBridge() ?: return
        retroJob?.cancel()
        retroactive.clear()
        editor.backspaceWord(bridge)
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    override fun onShift() {
        if (keyboardPlane.isSymbolsMode) {
            keyboardPlane.isSymbolsMode = false
            syncShiftVisual()
            return
        }
        val now = System.currentTimeMillis()
        shiftState = when (shiftState) {
            ShiftState.OFF -> ShiftState.ONCE
            ShiftState.ONCE -> if (now - lastShiftTapMs < 350L) ShiftState.CAPS else ShiftState.OFF
            ShiftState.CAPS -> ShiftState.OFF
        }
        lastShiftTapMs = now
        syncShiftVisual()
    }

    override fun onModeSwitch() {
        keyboardPlane.isSymbolsMode = !keyboardPlane.isSymbolsMode
        syncShiftVisual()
    }

    override fun onEmojiTap() {
        selectedEmojiTab = if (emojiRecents.isNotEmpty()) 0 else 1
        emojiSearchActive = false
        emojiSearchQuery = ""
        panelMode = PanelMode.EMOJI
        renderPanelMode()
    }

    override fun onEmojiLongPress() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showInputMethodPicker()
    }

    override fun onEnter() {
        if (emojiSearchActive) {
            emojiSearchActive = false
            renderPanelMode()
            return
        }
        val bridge = activeBridge() ?: return
        retroJob?.cancel()
        retroactive.clear()
        editor.commitEnter(bridge, fieldPolicy.enterActionCode)
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    override fun onSwipeCompleted(points: List<SwipeDecoder.TracePoint>) {
        if (!fieldPolicy.allowSwipeTyping || !prefs.swipeTypingEnabled) return
        if (activeBridge() == null) return
        dismissAutofillForTyping()

        val before = editor.textBeforeCursor
        val prevWord = editor.previousWordBeforeCursor()
            ?: editor.currentWordBeforeCursor().takeIf { it.isNotEmpty() }
        val ownSnapshot = autocorrect.ownWordsSnapshot()
        val blockedSnapshot = autocorrect.blockedWordsSnapshot()
        val lm: TypingLanguageModel = typingLm ?: NoOpTypingLanguageModel

        scope.launch(Dispatchers.Default) {
            val decoded = swipeDecoder.decode(
                points = points,
                previousWord = prevWord,
                maxResults = 3,
                ownWords = ownSnapshot,
                blockedWords = blockedSnapshot,
                leftContext = before,
                typingLM = lm
            )
            val top = decoded.firstOrNull() ?: return@launch
            withContext(Dispatchers.Main) {
                val liveBridge = activeBridge() ?: return@withContext
                val cased = if (shiftState != ShiftState.OFF && top.first().isLowerCase()) {
                    top.first().uppercaseChar() + top.substring(1)
                } else {
                    top
                }
                editor.commitSwipeWord(liveBridge, cased)
                if (shiftState == ShiftState.ONCE) {
                    shiftState = ShiftState.OFF
                    syncShiftVisual()
                }
                currentSuggestions = Suggestions(
                    typed = cased,
                    best = decoded.getOrNull(1),
                    second = decoded.getOrNull(2),
                    replacesOnSpace = false
                )
                activeRevertOriginal = null
                if (::strip.isInitialized) {
                    strip.renderSuggestions(currentSuggestions)
                }
            }
        }
    }

    override fun onOneHandedChange(mode: KeyboardPreferences.OneHandedMode) {
        prefs.oneHandedMode = mode
        keyboardPlane.oneHandedMode = mode
    }

    override fun onPopupStateChanged(popup: KeyboardPlaneView.PopupState?) {
        if (::popupOverlay.isInitialized) {
            popupOverlay.planeTopOffsetY = bodySlot.top.toFloat()
            popupOverlay.popupState = popup
        }
    }

    // MARK: Suggestions

    private fun scheduleSuggestions() {
        if (!::strip.isInitialized) return
        suggestionJob?.cancel()
        val before = editor.textBeforeCursor
        val beforeWord = editor.currentWordBeforeCursor()
        val afterWord = editor.afterWordFragment
        val word = beforeWord + afterWord
        val prev = editor.previousWordBeforeCursor()
        val leftContext = before.dropLast(beforeWord.length)
        val allowSuggestions = fieldPolicy.allowSuggestions
        val allowAutoReplace = fieldPolicy.allowAutoReplaceOnSpace
        val revertOrig = if (word.isNotEmpty()) editor.originalForReplacement(word) else null
        val recentClip = if (prefs.clipboardStripEnabled && word.isEmpty() && !fieldPolicy.isSensitive) {
            clipboardStore.justCopied()
        } else {
            null
        }

        suggestionJob = scope.launch(Dispatchers.Default) {
            val fast = autocorrect.suggestions(
                word = word,
                previousWord = prev,
                leftContext = leftContext,
                allowAutocorrect = allowSuggestions,
                useNeuralLm = false,
                allowAutoReplaceOnSpace = allowAutoReplace
            )
            withContext(Dispatchers.Main) {
                if (!::strip.isInitialized ||
                    editor.textBeforeCursor != before ||
                    editor.afterWordFragment != afterWord
                ) {
                    return@withContext
                }
                currentSuggestions = fast
                activeRevertOriginal = revertOrig
                strip.renderSuggestions(fast, recentClip, revertOrig)
            }

            if (allowSuggestions && !fast.isNextWordPrediction && typingLm?.isReady == true &&
                word.length >= 2 && leftContext.isNotBlank() && fast.best != null
            ) {
                delay(LM_DEBOUNCE_MS)
                val refined = autocorrect.suggestions(
                    word = word,
                    previousWord = prev,
                    leftContext = leftContext,
                    allowAutocorrect = true,
                    useNeuralLm = true,
                    allowAutoReplaceOnSpace = allowAutoReplace
                )
                withContext(Dispatchers.Main) {
                    if (::strip.isInitialized && editor.fullWordAtCursor() == word) {
                        currentSuggestions = refined
                        activeRevertOriginal = revertOrig
                        strip.renderSuggestions(refined, recentClip = null, revertOriginal = revertOrig)
                    }
                }
            }
        }
    }

    private fun onSuggestionSlotClicked(slotIndex: Int, clipPasteText: String?) {
        if (slotIndex == 1 && clipPasteText != null) {
            pasteText(clipPasteText)
            return
        }
        if (slotIndex == 0 && !currentSuggestions.isNextWordPrediction && !activeRevertOriginal.isNullOrEmpty()) {
            val original = activeRevertOriginal!!
            val replaced = editor.fullWordAtCursor()
            editor.consumeRecentAutoCorrection(replaced)
            activeRevertOriginal = null
            applySuggestion(chosen = original, rememberOwn = true, isNextWord = false)
            return
        }
        val chosen = when (slotIndex) {
            0 -> currentSuggestions.typed
            1 -> currentSuggestions.best
            else -> currentSuggestions.second
        }?.takeIf { it.isNotEmpty() } ?: return

        applySuggestion(
            chosen = chosen,
            rememberOwn = (slotIndex == 0 && !currentSuggestions.isNextWordPrediction),
            isNextWord = currentSuggestions.isNextWordPrediction
        )
    }

    private fun onSuggestionSlotLongClicked(slotIndex: Int): Boolean {
        if (slotIndex == 0 && !currentSuggestions.isNextWordPrediction) return false
        if (::strip.isInitialized && strip.hasClipboardChipActive()) return false
        val target = when (slotIndex) {
            0 -> currentSuggestions.typed
            1 -> currentSuggestions.best
            else -> currentSuggestions.second
        }?.takeIf { it.length >= 2 } ?: return false

        autocorrect.blockWord(target)
        prefs.saveBlockedWords(autocorrect.blockedWordsSnapshot())
        syncedLearnedVersion = prefs.learnedVersion
        triggerHaptic(rootFrame, HapticFeedbackConstants.LONG_PRESS)
        strip.showTransientStatus("„$target“ wird nicht mehr vorgeschlagen.")
        scheduleSuggestions()
        return true
    }

    private fun applySuggestion(chosen: String, rememberOwn: Boolean = false, isNextWord: Boolean = false) {
        val bridge = activeBridge() ?: return
        retroJob?.cancel()
        dismissAutofillForTyping()
        if (rememberOwn && fieldPolicy.allowLearning) {
            autocorrect.rememberOwnWord(chosen)
            prefs.savePersonalWords(autocorrect.ownWordsSnapshot())
            syncedLearnedVersion = prefs.learnedVersion
        }
        editor.applySuggestion(bridge, chosen, isNextWord)
        activeRevertOriginal = null
        retroactive.clear()
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    // MARK: Panels & Clipboard

    private fun renderPanelMode() {
        bodySlot.removeAllViews()
        when (panelMode) {
            PanelMode.KEYBOARD -> {
                (keyboardPlane.parent as? ViewGroup)?.removeView(keyboardPlane)
                bodySlot.addView(keyboardPlane)
            }
            PanelMode.EMOJI -> {
                bodySlot.addView(
                    KeyboardPanels.buildEmojiDrawer(
                        context = this,
                        keyboardPlane = keyboardPlane,
                        emojiCategories = emojiCategories,
                        emojiRecents = emojiRecents,
                        selectedTab = selectedEmojiTab,
                        searchActive = emojiSearchActive,
                        searchQuery = emojiSearchQuery,
                        enterLabel = keyboardPlane.enterLabel,
                        onHaptic = { triggerHaptic(it) },
                        onToggleSearch = {
                            emojiSearchActive = !emojiSearchActive
                            if (!emojiSearchActive) emojiSearchQuery = ""
                            renderPanelMode()
                        },
                        onClearSearch = {
                            emojiSearchQuery = ""
                            renderPanelMode()
                        },
                        onPickEmoji = { commitEmoji(it) },
                        onSelectTab = { tab ->
                            selectedEmojiTab = tab
                            renderPanelMode()
                        },
                        onBackToKeyboard = {
                            panelMode = PanelMode.KEYBOARD
                            renderPanelMode()
                        },
                        onSpace = { onSpace() },
                        onBackspace = { onBackspaceChar() },
                        onEnter = { onEnter() }
                    )
                )
            }
            PanelMode.CLIPBOARD -> {
                bodySlot.addView(
                    KeyboardPanels.buildClipboardDrawer(
                        context = this,
                        items = clipboardStore.listValid(),
                        onHaptic = { triggerHaptic(it) },
                        onClearAll = {
                            clipboardStore.clear()
                            renderPanelMode()
                        },
                        onPaste = { text ->
                            pasteText(text)
                            panelMode = PanelMode.KEYBOARD
                            renderPanelMode()
                        },
                        onBackToKeyboard = {
                            panelMode = PanelMode.KEYBOARD
                            renderPanelMode()
                        }
                    )
                )
            }
        }
    }

    private fun commitEmoji(emoji: String) {
        val bridge = activeBridge() ?: return
        retroactive.clearUndo()
        editor.commitRawText(bridge, emoji)
        emojiRecents = EmojiCatalog.recordRecent(emojiRecents, emoji)
        getSharedPreferences(EMOJI_PREFS, MODE_PRIVATE)
            .edit()
            .putString(KEY_EMOJI_RECENTS, EmojiCatalog.serializeRecents(emojiRecents))
            .apply()
    }

    private fun pasteText(text: String) {
        val bridge = activeBridge() ?: return
        retroactive.clear()
        editor.commitRawText(bridge, text)
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    private fun captureClipboardItem() {
        if (!prefs.clipboardStripEnabled) return
        val cm = clipboardManager ?: return
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return
        if (clip.itemCount <= 0) return
        val isSensitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
        } else {
            false
        }
        val text = clip.getItemAt(0)?.coerceToText(this)?.toString()
        clipboardStore.record(text, isSensitive = isSensitive)
        if (::bodySlot.isInitialized) {
            if (panelMode == PanelMode.CLIPBOARD) {
                renderPanelMode()
            } else {
                scheduleSuggestions()
            }
        }
    }

    // MARK: Decoupled Async Initialization

    private fun loadDictionaryAsync() {
        scope.launch(Dispatchers.IO) {
            val loaded = try {
                assets.open("wortschatz-de.txt").use { w ->
                    assets.open("wortschatz-de-pairs.txt").use { p ->
                        val extra = runCatching { assets.open("dach-alltag.txt") }.getOrNull()
                        if (extra != null) {
                            extra.use { e -> WordFrequency.load(w, p, e) }
                        } else {
                            WordFrequency.load(w, p)
                        }
                    }
                }
            } catch (error: Throwable) {
                Log.e(LOG_TAG, "Failed to load German dictionary assets: ${error.javaClass.simpleName}")
                WordFrequency()
            }

            withContext(Dispatchers.Main) {
                wordFrequency = loaded
                dictionaryReady = !loaded.isEmpty
                val lm: TypingLanguageModel = typingLm ?: NoOpTypingLanguageModel
                autocorrect = AutocorrectEngine(
                    frequency = loaded,
                    ownWords = prefs.loadPersonalWords(),
                    blockedWords = prefs.loadBlockedWords(),
                    typingLM = lm
                )
                syncedLearnedVersion = prefs.learnedVersion
                retroactive = RetroactiveRepair(frequency = loaded, typingLM = lm)
                dictationPostProcessor = DictationPostProcessor(frequency = loaded, typingLM = lm)
                swipeDecoder = SwipeDecoder(loaded)
                if (::rootFrame.isInitialized) {
                    scheduleSuggestions()
                }
            }
        }
    }

    private fun loadEmojisAsync() {
        scope.launch(Dispatchers.IO) {
            val loaded = runCatching {
                val glyphPaint = Paint().apply { textSize = 32f }
                assets.open("emoji.txt").use { stream ->
                    EmojiCatalog.parse(stream) { glyphPaint.hasGlyph(it) }
                }
            }.getOrDefault(EmojiCatalog.FALLBACK_CATEGORIES)

            withContext(Dispatchers.Main) {
                emojiCategories = loaded
                if (::rootFrame.isInitialized && panelMode == PanelMode.EMOJI) {
                    renderPanelMode()
                }
            }
        }
    }

    private fun loadTypingLmAsync() {
        scope.launch(Dispatchers.IO) {
            val loaded = OnnxTypingLanguageModel.tryLoad(
                File(modelManager.typingLmDir, "opendictate_typing_lm_int8.onnx"),
                File(modelManager.typingLmDir, "vocab.tsv")
            ) ?: return@launch

            withContext(Dispatchers.Main) {
                typingLm = loaded
                autocorrect.typingLM = loaded
                retroactive.typingLM = loaded
                dictationPostProcessor = DictationPostProcessor(frequency = wordFrequency, typingLM = loaded)
            }
        }
    }

    // MARK: Learning, Insets & Helpers

    private fun maybeLearnDeliberateWord(word: String, wasSuppressedAfterUndo: Boolean) {
        if (wasSuppressedAfterUndo && word.length in 2..24) {
            autocorrect.rememberOwnWord(word)
            prefs.savePersonalWords(autocorrect.ownWordsSnapshot())
            syncedLearnedVersion = prefs.learnedVersion
            return
        }
        // Never learn before the dictionary is loaded, and never memorize obvious 1-edit typos!
        if (!dictionaryReady) return
        if (word.length !in 3..24) return
        if (!word.all { it.isLetter() || it == '\'' || it == '\u2019' || it == '-' }) return
        if (wordFrequency.isKnown(word) || autocorrect.isBlocked(word) || TokenPolicy.shouldSkipAutocorrect(word)) return
        if (autocorrect.hasObviousTypoMatch(word)) return

        val key = word.lowercase()
        val seenCount = (sessionUnseenWordCounts[key] ?: 0) + 1
        if (seenCount >= DELIBERATE_LEARN_THRESHOLD) {
            sessionUnseenWordCounts.remove(key)
            autocorrect.rememberOwnWord(word)
            prefs.savePersonalWords(autocorrect.ownWordsSnapshot())
            syncedLearnedVersion = prefs.learnedVersion
        } else if (sessionUnseenWordCounts.size < 256) {
            sessionUnseenWordCounts[key] = seenCount
        }
    }

    private fun syncLearnedPreferencesFromStore(force: Boolean) {
        val currentVersion = prefs.learnedVersion
        if (!force && currentVersion == syncedLearnedVersion) return
        syncedLearnedVersion = currentVersion
        adaptiveTouch.load(prefs.loadAdaptiveTouchData())
        autocorrect.replaceOwnAndBlocked(
            own = prefs.loadPersonalWords(),
            blocked = prefs.loadBlockedWords()
        )
    }

    private fun flushAdaptiveTouchIfDirty() {
        if (adaptiveSaveCounter > 0) {
            prefs.saveAdaptiveTouchData(adaptiveTouch.serialize())
            syncedLearnedVersion = prefs.learnedVersion
            adaptiveSaveCounter = 0
        }
    }

    private fun dismissAutofillForTyping() {
        if (::strip.isInitialized) {
            strip.onUserTypedInField(keepAutofillWhileFiltering = fieldPolicy.isSensitive || fieldPolicy.isTechnicalAddress)
        }
    }

    private fun activeBridge(): EditorBridge? =
        currentInputConnection?.let { AndroidEditorBridge(it) }

    private fun applyPreferencesToPlane() {
        if (!::keyboardPlane.isInitialized) return
        keyboardPlane.showNumberRow = prefs.showNumberRow
        keyboardPlane.heightScale = prefs.heightPreset.scale
        keyboardPlane.oneHandedMode = prefs.oneHandedMode
        keyboardPlane.swipeTypingEnabled = prefs.swipeTypingEnabled
        keyboardPlane.isHapticFeedbackEnabled = prefs.hapticFeedbackEnabled
        if (::strip.isInitialized) {
            strip.setClipboardButtonVisible(prefs.clipboardStripEnabled)
        }
    }

    private fun updateAutoShiftFromBuffer() {
        if (shiftState == ShiftState.CAPS) return
        shiftState = if (fieldPolicy.autoCapitalizeSentences && editor.shouldAutoCapitalize()) {
            ShiftState.ONCE
        } else {
            ShiftState.OFF
        }
        syncShiftVisual()
    }

    private fun syncShiftVisual() {
        if (!::keyboardPlane.isInitialized) return
        keyboardPlane.shiftVisual = when (shiftState) {
            ShiftState.OFF -> KeyboardPlaneView.ShiftVisual.OFF
            ShiftState.ONCE -> KeyboardPlaneView.ShiftVisual.ONCE
            ShiftState.CAPS -> KeyboardPlaneView.ShiftVisual.CAPS
        }
    }

    private fun styleNavigationBar(bgColor: Int) {
        window?.window?.let { win ->
            @Suppress("DEPRECATION")
            win.navigationBarColor = bgColor
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                win.isNavigationBarContrastEnforced = false
            }
            val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            WindowInsetsControllerCompat(win, win.decorView).isAppearanceLightNavigationBars = !isNight
        }
    }

    private fun applySafeInsets(insets: WindowInsetsCompat?) {
        if (!::bottomInsetSpacer.isInitialized) return
        val visibleBars = insets?.getInsets(
            WindowInsetsCompat.Type.navigationBars() or
                WindowInsetsCompat.Type.mandatorySystemGestures() or
                WindowInsetsCompat.Type.displayCutout()
        )
        val stableBars = insets?.getInsetsIgnoringVisibility(
            WindowInsetsCompat.Type.navigationBars()
        )
        val leftInset = visibleBars?.left ?: 0
        val rightInset = visibleBars?.right ?: 0
        val reportedBottom = max(visibleBars?.bottom ?: 0, stableBars?.bottom ?: 0)
        val safeBottom = if (reportedBottom > 0) reportedBottom + dp(6) else fallbackBottomInsetPx()

        mainColumn.setPadding(leftInset, 0, rightInset, 0)
        if (safeBottom != lastAppliedBottomInsetPx) {
            lastAppliedBottomInsetPx = safeBottom
            bottomInsetSpacer.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                safeBottom
            )
            bottomInsetSpacer.requestLayout()
        }
    }

    private fun fallbackBottomInsetPx(): Int {
        val resId = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        val sysNav = if (resId > 0) resources.getDimensionPixelSize(resId) else dp(24)
        return sysNav.coerceIn(dp(18), dp(48))
    }

    private fun openSetupApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun triggerHaptic(view: View, feedbackConstant: Int = HapticFeedbackConstants.KEYBOARD_TAP) {
        if (::prefs.isInitialized && prefs.hapticFeedbackEnabled) {
            view.performHapticFeedback(feedbackConstant)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        internal const val LOG_TAG = "OpenDictateIME"
        internal const val AUTOFILL_LOG_TAG = SuggestionStripController.AUTOFILL_LOG_TAG
        private const val EMOJI_PREFS = "opendictate_emoji"
        private const val KEY_EMOJI_RECENTS = "recents"
        private const val LM_DEBOUNCE_MS = 90L
        private const val DELIBERATE_LEARN_THRESHOLD = 3
        private val SENTENCE_END_MARKS = setOf(".", "!", "?")

        @RequiresApi(Build.VERSION_CODES.R)
        internal fun buildInlineSuggestionsRequest(
            context: Context,
            uiExtras: Bundle
        ): InlineSuggestionsRequest =
            SuggestionStripController.buildInlineSuggestionsRequest(context, uiExtras)
    }
}
