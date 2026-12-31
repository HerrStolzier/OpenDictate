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
import app.opendictate.android.core.BidirectionalSentenceScorer
import app.opendictate.android.core.DictationPostProcessor
import app.opendictate.android.core.EditorBridge
import app.opendictate.android.core.EmojiCatalog
import app.opendictate.android.core.GifSearchClient
import app.opendictate.android.core.InputFieldPolicy
import app.opendictate.android.core.KeyboardHealthMonitor
import app.opendictate.android.core.KeyboardModePolicy
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.LearnedCorrectionsStore
import app.opendictate.android.core.LocalClipboardStore
import app.opendictate.android.core.LocalStickerStore
import app.opendictate.android.core.NoOpBidirectionalSentenceScorer
import app.opendictate.android.core.NoOpTypingLanguageModel
import app.opendictate.android.core.OnnxBiDeSentenceScorer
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
 * OpenDictate Android Input Method — Stage 0-3 architecture wiring:
 * - Zero-copy `mmap` 210k DACH everyday lexicon (`dach-v3.oddict`)
 * - Bayesian Shrinkage-Regularized `AdaptiveTouchModel` (`±8%` max shift, clean-word gated)
 * - `LearnedCorrectionsStore` (pair-suppression on Undo + 4-gate post-dictation learning)
 * - `KeyboardHealthMonitor` (zero-text/zero-audio diagnostics, model-parity & RAM/latency telemetry)
 * - Automatic orphan cleanup, schema v2 personal-word scrubbing, and 3-minute idle Parakeet RAM unload
 */
class OpenDictateImeService : InputMethodService(), KeyboardPlaneView.Listener {

    private enum class ShiftState { OFF, ONCE, CAPS }
    private enum class PanelMode { KEYBOARD, EMOJI, CLIPBOARD }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: KeyboardPreferences
    private lateinit var modelManager: ModelManager
    private lateinit var recoveryStore: RecoveryStore
    private lateinit var healthMonitor: KeyboardHealthMonitor
    private lateinit var dictation: DictationController
    private lateinit var stickerStore: LocalStickerStore
    private lateinit var gifClient: GifSearchClient

    private val editor = TextEditorSession()
    private val clipboardStore = LocalClipboardStore()
    private val adaptiveTouch = AdaptiveTouchModel()
    private val learnedCorrections = LearnedCorrectionsStore()

    private var wordFrequency = WordFrequency()
    private var dictionaryReady = false
    private var typingLm: OnnxTypingLanguageModel? = null
    private var bideScorer: OnnxBiDeSentenceScorer? = null
    private var autocorrect = AutocorrectEngine(learnedCorrections = learnedCorrections)
    private var retroactive = RetroactiveRepair()
    private var dictationPostProcessor = DictationPostProcessor()
    private var swipeDecoder = SwipeDecoder()

    private var fieldPolicy = InputFieldPolicy.fromEditorInfo(null)
    private var currentSuggestions = Suggestions.NONE
    private var activeRevertOriginal: String? = null
    private var pendingDictationConfirm: LearnedCorrectionsStore.PostDictationCandidate? = null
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
    private var emojiStickyVariants: MutableMap<String, String> = LinkedHashMap()
    private var requestedMediaTab: MediaDrawerController.MediaTab? = null
    private var emojiSearchQuery = ""
    private var emojiSearchActive = false
    private var lastAppliedBottomInsetPx = 0

    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var strip: SuggestionStripController
    private lateinit var bodySlot: FrameLayout
    private lateinit var keyboardPlane: KeyboardPlaneView
    private lateinit var mediaDrawer: MediaDrawerController
    private lateinit var bottomInsetSpacer: View
    private lateinit var popupOverlay: KeyPopupOverlayView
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
        healthMonitor = KeyboardHealthMonitor(applicationContext)
        stickerStore = LocalStickerStore(File(filesDir, "stickers"))
        gifClient = GifSearchClient(File(cacheDir, "rich_media/gifs"))
        syncLearnedPreferencesFromStore(force = true)

        healthMonitor.recordSpeechState(
            if (modelManager.isSpeechModelReady()) {
                KeyboardHealthMonitor.SpeechState.READY_IDLE_UNLOADED
            } else {
                KeyboardHealthMonitor.SpeechState.NOT_INSTALLED
            }
        )

        val emojiPrefs = getSharedPreferences(EMOJI_PREFS, MODE_PRIVATE)
        emojiRecents = EmojiCatalog.deserializeRecents(emojiPrefs.getString(KEY_EMOJI_RECENTS, null))
        emojiStickyVariants = EmojiCatalog.deserializePreferredVariants(emojiPrefs.getString(KEY_EMOJI_VARIANTS, null))
        clipboardManager = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
        runCatching { clipboardManager?.addPrimaryClipChangedListener(clipboardListener) }

        dictation = DictationController(
            context = this,
            scope = scope,
            prefs = prefs,
            modelManager = modelManager,
            recoveryStore = recoveryStore,
            healthMonitor = healthMonitor,
            learnedCorrections = learnedCorrections,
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
                val prefixBefore = editor.textBeforeDictationPreview()
                editor.commitRawText(bridge, "$text ")
                if (fieldPolicy.allowLearning && prefs.learnFromCorrectionsEnabled) {
                    learnedCorrections.recordFreshDictation(prefixBefore, text)
                }
                true
            },
            onFinished = {
                updateAutoShiftFromBuffer()
                scheduleSuggestions()
            },
            onLivePreview = { preview ->
                activeBridge()?.let { bridge ->
                    editor.updateDictationPreview(bridge, preview)
                }
            },
            onCancelLivePreview = {
                activeBridge()?.let { bridge ->
                    editor.clearDictationPreview(bridge)
                }
            }
        )

        runStorageHygieneAsync()
        loadDictionaryAsync()
        loadEmojisAsync()
        loadTypingLmAsync()
        activeInstanceForTest = this
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::dictation.isInitialized) {
            dictation.onTrimMemory(level)
        }
    }

    override fun onDestroy() {
        if (activeInstanceForTest === this) {
            activeInstanceForTest = null
        }
        super.onDestroy()
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipboardListener) }
        flushAdaptiveTouchIfDirty()
        dictation.close()
        scope.cancel()
        typingLm?.close()
        bideScorer?.close()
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
        mediaDrawer = MediaDrawerController(
            context = this,
            scope = scope,
            prefs = prefs,
            stickerStore = stickerStore,
            gifClient = gifClient,
            onHaptic = { triggerHaptic(it) },
            onPickEmoji = { commitEmoji(it) },
            onSaveStickyVariant = { base, chosen -> saveStickyEmojiVariant(base, chosen) },
            onPickSticker = { commitSticker(it) },
            onDeleteCustomSticker = { item ->
                if (stickerStore.deleteCustomSticker(item.id)) {
                    strip.showTransientStatus("Eigener Sticker gelöscht.")
                }
            },
            onPickGifFile = { file, title -> commitGifFile(file, title) },
            onOpenPhotoStickerImport = { openPhotoStickerImporter() },
            onToggleSearchInput = { active ->
                emojiSearchActive = active
                if (!active) emojiSearchQuery = ""
                renderPanelMode()
            },
            onClearSearchQuery = {
                emojiSearchQuery = ""
                renderPanelMode()
            },
            onSetSearchQuery = { q ->
                emojiSearchQuery = q
                emojiSearchActive = false
                renderPanelMode()
            },
            onBackToKeyboard = {
                emojiSearchActive = false
                emojiSearchQuery = ""
                panelMode = PanelMode.KEYBOARD
                renderPanelMode()
            },
            onBackspaceChar = { onBackspaceChar() },
            onBackspaceWord = { onBackspaceWord() }
        )
        bodySlot.addView(keyboardPlane)
        mainColumn.addView(bodySlot)

        val initialBottomInset = if (lastAppliedBottomInsetPx > 0) {
            lastAppliedBottomInsetPx
        } else {
            fallbackBottomInsetPx()
        }
        bottomInsetSpacer = View(this).apply {
            setBackgroundColor(bg)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                initialBottomInset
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
        if (!restarting) {
            learnedCorrections.clearSessionWindow()
            pendingDictationConfirm = null
            adaptiveTouch.resetWordBoundary()
        }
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
        learnedCorrections.clearSessionWindow()
        pendingDictationConfirm = null
        adaptiveTouch.resetWordBoundary()
        editor.finishComposing(activeBridge())
        if (::strip.isInitialized) {
            strip.onFinishInput()
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        fieldPolicy = InputFieldPolicy.fromEditorInfo(info)
        syncLearnedPreferencesFromStore(force = false)
        // Reload Typing LM dynamically if user just added/updated `tokenizer.json` or model files!
        if (typingLm == null && modelManager.isTypingLmReady() ||
            (typingLm?.hasExactBpeMerges == false && modelManager.hasExactTypingLmTokenizer())
        ) {
            loadTypingLmAsync()
        }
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
            adaptiveTouch.resetWordBoundary()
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
            Log.i(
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
        pendingDictationConfirm = null
        dismissAutofillForTyping()

        editor.typeCharacter(bridge, text)
        if (text.length == 1 && text[0].isDigit()) {
            lastDigitTypedMs = System.currentTimeMillis()
        }

        // Buffer tap offsets per word; only commit when a clean, un-backspaced word completes!
        if (fieldPolicy.allowLearning && prefs.adaptiveTouchEnabled && keyChar != null) {
            adaptiveTouch.bufferTap(keyChar, offsetDx, offsetDy)
        }

        if (shiftState == ShiftState.ONCE) {
            shiftState = ShiftState.OFF
            lastShiftTapMs = 0L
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
        adaptiveTouch.resetWordBoundary()
        dismissAutofillForTyping()

        editor.typePunctuation(bridge, mark)
        if (mark.length == 1 && mark[0].isDigit()) {
            lastDigitTypedMs = System.currentTimeMillis()
        }
        checkPostDictationUserEdit()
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
        pendingDictationConfirm = null
        dismissAutofillForTyping()

        if (editor.tryDoubleSpacePeriod(bridge, System.currentTimeMillis(), prefs.doubleSpacePeriod)) {
            retroactive.clear()
            adaptiveTouch.resetWordBoundary()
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

        val t0Ns = System.nanoTime()
        val freshSuggestions = if (!isMidWord && word.isNotEmpty() && fieldPolicy.allowSuggestions) {
            if (!currentSuggestions.isNextWordPrediction && currentSuggestions.typed == word) {
                currentSuggestions
            } else {
                autocorrect.suggestions(
                    word = word,
                    previousWord = prev,
                    leftContext = leftContext,
                    allowAutocorrect = true,
                    useNeuralLm = false, // Still reads O(1) pre-cached prefix log-probs in 0.001 ms!
                    allowAutoReplaceOnSpace = fieldPolicy.allowAutoReplaceOnSpace
                )
            }
        } else {
            currentSuggestions
        }
        val lookupMicros = ((System.nanoTime() - t0Ns) / 1_000L).toInt()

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

        if (didReplace) {
            adaptiveTouch.discardCurrentWord()
            healthMonitor.recordAutocorrectApplied()
        } else {
            if (fieldPolicy.allowLearning && prefs.adaptiveTouchEnabled && word.length >= 2 && wordFrequency.isKnown(word)) {
                if (adaptiveTouch.commitCleanWord()) {
                    adaptiveSaveCounter++
                    if (adaptiveSaveCounter >= 20) {
                        flushAdaptiveTouchIfDirty()
                    }
                }
            } else {
                adaptiveTouch.resetWordBoundary()
            }
            if (fieldPolicy.allowLearning && !isMidWord && word.isNotEmpty()) {
                maybeLearnDeliberateWord(word, wasSuppressed)
            }
        }
        healthMonitor.recordTimingSample(
            lookupMicros = lookupMicros,
            maxTouchBias = adaptiveTouch.maxBiasMagnitude()
        )

        checkPostDictationUserEdit()

        // Background retroactive t-1 repair.
        if (fieldPolicy.allowAutoReplaceOnSpace && !isMidWord && committedWord.isNotEmpty()) {
            val afterCommitSnapshot = editor.textBeforeCursor
            val prefixBefore = before.dropLast(word.length)
            val retroCandidates = freshSuggestions.candidatesForRetroactive
            retroJob = scope.launch(Dispatchers.Default) {
                val repair = retroactive.evaluate(afterCommitSnapshot, committedWord, trailingSeparator = " ")
                if (repair != null) {
                    withContext(Dispatchers.Main) {
                        val liveBridge = activeBridge() ?: return@withContext
                        if (editor.applyRetroactiveRepair(liveBridge, repair)) {
                            healthMonitor.recordRetroRepairApplied()
                        }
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
        adaptiveTouch.resetWordBoundary()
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
        adaptiveTouch.discardCurrentWord()

        val pendingForwardUndo = editor.peekPendingAutoCorrectionUndo()
        val hadRetroUndo = pendingForwardUndo == null
        val beforeText = editor.textBeforeCursor

        if (editor.backspaceChar(bridge, retroactive)) {
            if (pendingForwardUndo != null && editor.textBeforeCursor.endsWith(pendingForwardUndo.original)) {
                healthMonitor.recordAutocorrectUndone()
                if (fieldPolicy.allowLearning && prefs.learnFromCorrectionsEnabled) {
                    val unwanted = pendingForwardUndo.replacementWithSpace.trim()
                    val shouldPromote = learnedCorrections.recordAutocorrectUndo(pendingForwardUndo.original, unwanted)
                    prefs.saveSuppressedPairs(learnedCorrections.serializeSuppressedPairs())
                    if (shouldPromote) {
                        autocorrect.rememberOwnWord(pendingForwardUndo.original)
                        prefs.savePersonalWords(autocorrect.ownWordsSnapshot())
                    }
                    syncedLearnedVersion = prefs.learnedVersion
                }
            } else if (hadRetroUndo && beforeText.length - editor.textBeforeCursor.length != 1) {
                healthMonitor.recordRetroRepairUndone()
            }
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
        adaptiveTouch.discardCurrentWord()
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
            ShiftState.OFF -> {
                lastShiftTapMs = now
                ShiftState.ONCE
            }
            ShiftState.ONCE -> {
                val lockCaps = lastShiftTapMs > 0L && (now - lastShiftTapMs < 350L)
                lastShiftTapMs = 0L
                if (lockCaps) ShiftState.CAPS else ShiftState.OFF
            }
            ShiftState.CAPS -> {
                lastShiftTapMs = 0L
                ShiftState.OFF
            }
        }
        syncShiftVisual()
    }

    override fun onModeSwitch() {
        keyboardPlane.isSymbolsMode = !keyboardPlane.isSymbolsMode
        syncShiftVisual()
    }

    override fun onEmojiTap() {
        requestedMediaTab = MediaDrawerController.MediaTab.EMOJI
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
        adaptiveTouch.resetWordBoundary()
        checkPostDictationUserEdit()
        editor.commitEnter(bridge, fieldPolicy.enterActionCode)
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    override fun onSwipeCompleted(points: List<SwipeDecoder.TracePoint>) {
        if (!fieldPolicy.allowSwipeTyping || !prefs.swipeTypingEnabled) return
        if (activeBridge() == null) return
        dismissAutofillForTyping()
        adaptiveTouch.resetWordBoundary()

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

    // MARK: Suggestions & Post-Dictation Learning

    private fun checkPostDictationUserEdit() {
        if (!fieldPolicy.allowLearning || !prefs.learnFromCorrectionsEnabled) return
        val cand = learnedCorrections.evaluatePostDictationEdit(editor.textBeforeCursor) ?: return
        if (cand.autoPromoted) {
            persistConfirmedDictationFix(cand.spokenWrong, cand.userRight)
        } else {
            pendingDictationConfirm = cand
        }
    }

    private fun persistConfirmedDictationFix(spokenWrong: String, userRight: String) {
        learnedCorrections.confirmDictationReplacement(spokenWrong, userRight)
        prefs.saveDictationReplacements(learnedCorrections.serializeDictationReplacements())
        if (!wordFrequency.isKnown(userRight)) {
            autocorrect.rememberOwnWord(userRight)
            prefs.savePersonalWords(autocorrect.ownWordsSnapshot())
        }
        syncedLearnedVersion = prefs.learnedVersion
        healthMonitor.recordPostDictationFixLearned()
        pendingDictationConfirm = null
        if (::strip.isInitialized) {
            strip.showTransientStatus("Diktat-Schreibweise gemerkt: „$userRight“ ✓")
        }
    }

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
        val confirmCand = if (word.isEmpty()) pendingDictationConfirm else null
        val recentClip = if (prefs.clipboardStripEnabled && word.isEmpty() && confirmCand == null && !fieldPolicy.isSensitive) {
            clipboardStore.justCopied()
        } else {
            null
        }

        suggestionJob = scope.launch(Dispatchers.Default) {
            // Fast 1st pass (< 1 ms; uses 3-grams/2-grams + O(1) cached neural prefix log-probs).
            val fast = autocorrect.suggestions(
                word = word,
                previousWord = prev,
                leftContext = leftContext,
                allowAutocorrect = allowSuggestions,
                useNeuralLm = false,
                allowAutoReplaceOnSpace = allowAutoReplace
            )
            val fastDisplay = if (confirmCand != null) {
                fast.copy(second = "✓ Merken: ${confirmCand.userRight}")
            } else {
                fast
            }
            withContext(Dispatchers.Main) {
                if (!::strip.isInitialized ||
                    editor.textBeforeCursor != before ||
                    editor.afterWordFragment != afterWord
                ) {
                    return@withContext
                }
                currentSuggestions = fastDisplay
                activeRevertOriginal = revertOrig
                strip.renderSuggestions(fastDisplay, recentClip, revertOrig)
            }

            // Stage-2 neural pass:
            // - Right after Space (`word.isEmpty()`): runs IMMEDIATELY (zero delay!) to surface
            //   full-sentence next-word predictions AND pre-warm the prefix log-prob cache!
            // - Mid-word (`word.length >= 2`): debounces briefly so continuous typing never stalls.
            if (allowSuggestions && typingLm?.isReady == true && leftContext.isNotBlank()) {
                if (word.isNotEmpty()) {
                    if (word.length < 2 || fast.best == null) return@launch
                    delay(LM_DEBOUNCE_MS)
                }
                val lmStartMs = System.currentTimeMillis()
                val refined = autocorrect.suggestions(
                    word = word,
                    previousWord = prev,
                    leftContext = leftContext,
                    allowAutocorrect = true,
                    useNeuralLm = true,
                    allowAutoReplaceOnSpace = allowAutoReplace
                )
                val lmElapsed = (System.currentTimeMillis() - lmStartMs).toInt()
                healthMonitor.recordTimingSample(lmMillis = lmElapsed)
                val refinedDisplay = if (confirmCand != null && word.isEmpty()) {
                    refined.copy(second = "✓ Merken: ${confirmCand.userRight}")
                } else {
                    refined
                }
                withContext(Dispatchers.Main) {
                    if (::strip.isInitialized &&
                        editor.textBeforeCursor == before &&
                        editor.afterWordFragment == afterWord
                    ) {
                        currentSuggestions = refinedDisplay
                        activeRevertOriginal = revertOrig
                        strip.renderSuggestions(refinedDisplay, recentClip = recentClip, revertOriginal = revertOrig)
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
        val confirmCand = pendingDictationConfirm
        if (slotIndex == 2 && confirmCand != null && currentSuggestions.second?.startsWith("✓ Merken:") == true) {
            persistConfirmedDictationFix(confirmCand.spokenWrong, confirmCand.userRight)
            scheduleSuggestions()
            return
        }
        if (slotIndex == 0 && !currentSuggestions.isNextWordPrediction && !activeRevertOriginal.isNullOrEmpty()) {
            val original = activeRevertOriginal!!
            val replaced = editor.fullWordAtCursor()
            editor.consumeRecentAutoCorrection(replaced)
            activeRevertOriginal = null
            healthMonitor.recordAutocorrectUndone()
            if (fieldPolicy.allowLearning && prefs.learnFromCorrectionsEnabled) {
                val promote = learnedCorrections.recordAutocorrectUndo(original, replaced)
                prefs.saveSuppressedPairs(learnedCorrections.serializeSuppressedPairs())
                syncedLearnedVersion = prefs.learnedVersion
                applySuggestion(chosen = original, rememberOwn = promote, isNextWord = false)
            } else {
                applySuggestion(chosen = original, rememberOwn = false, isNextWord = false)
            }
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
        }?.takeIf { it.length >= 2 && !it.startsWith("✓ Merken:") } ?: return false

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
        adaptiveTouch.resetWordBoundary()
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
        val targetHeight = if (::keyboardPlane.isInitialized) keyboardPlane.desiredHeightPx() else dp(248)
        when (panelMode) {
            PanelMode.KEYBOARD -> {
                if (::mediaDrawer.isInitialized) mediaDrawer.stopHoldTimers()
                bodySlot.removeAllViews()
                (keyboardPlane.parent as? ViewGroup)?.removeView(keyboardPlane)
                bodySlot.addView(keyboardPlane)
            }
            PanelMode.EMOJI -> {
                if (mediaDrawer.rootView.parent !== bodySlot) {
                    bodySlot.removeAllViews()
                    (mediaDrawer.rootView.parent as? ViewGroup)?.removeView(mediaDrawer.rootView)
                    bodySlot.addView(mediaDrawer.rootView)
                }
                val tabReq = requestedMediaTab
                requestedMediaTab = null
                mediaDrawer.bindState(
                    keyboardPlane = keyboardPlane,
                    targetHeightPx = targetHeight,
                    categories = emojiCategories,
                    recents = emojiRecents,
                    stickyVariants = emojiStickyVariants,
                    isSearchActive = emojiSearchActive,
                    query = emojiSearchQuery,
                    requestedTab = tabReq
                )
            }
            PanelMode.CLIPBOARD -> {
                if (::mediaDrawer.isInitialized) mediaDrawer.stopHoldTimers()
                bodySlot.removeAllViews()
                bodySlot.addView(
                    KeyboardPanels.buildClipboardDrawer(
                        context = this,
                        targetHeightPx = targetHeight,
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

    private fun saveStickyEmojiVariant(base: String, chosen: String) {
        emojiStickyVariants[base] = chosen
        getSharedPreferences(EMOJI_PREFS, MODE_PRIVATE)
            .edit()
            .putString(KEY_EMOJI_VARIANTS, EmojiCatalog.serializePreferredVariants(emojiStickyVariants))
            .apply()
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

    private fun commitSticker(item: LocalStickerStore.StickerItem) {
        val outcome = RichContentCommitter.commitMediaFile(
            context = this,
            inputConnection = currentInputConnection,
            editorInfo = currentInputEditorInfo,
            mediaFile = item.file,
            rawMimeType = item.mimeType,
            descriptionLabel = item.titleDe,
            isSticker512Webp = item.mimeType == RichContentCommitter.MIME_WEBP,
            fallbackEmoji = item.previewEmoji
        )
        when (outcome) {
            RichContentCommitter.DeliveryOutcome.COMMITTED_DIRECT -> Unit
            RichContentCommitter.DeliveryOutcome.COPIED_TO_CLIPBOARD ->
                strip.showTransientStatus("Sticker kopiert — im Textfeld „Einfügen“ tippen.")
            RichContentCommitter.DeliveryOutcome.INSERTED_FALLBACK_EMOJI ->
                strip.showTransientStatus("Textfeld erlaubt keine Bilder — als Emoji eingefügt.")
            RichContentCommitter.DeliveryOutcome.FAILED ->
                strip.showTransientStatus("Sticker konnte hier nicht eingefügt werden.")
        }
    }

    private fun commitGifFile(file: File, title: String) {
        val outcome = RichContentCommitter.commitMediaFile(
            context = this,
            inputConnection = currentInputConnection,
            editorInfo = currentInputEditorInfo,
            mediaFile = file,
            rawMimeType = RichContentCommitter.MIME_GIF,
            descriptionLabel = title,
            isSticker512Webp = false
        )
        when (outcome) {
            RichContentCommitter.DeliveryOutcome.COMMITTED_DIRECT -> Unit
            RichContentCommitter.DeliveryOutcome.COPIED_TO_CLIPBOARD ->
                strip.showTransientStatus("GIF kopiert — im Textfeld „Einfügen“ tippen.")
            else ->
                strip.showTransientStatus("Dieses Feld akzeptiert keine GIFs.")
        }
    }

    private fun openPhotoStickerImporter() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EXTRA_PICK_STICKER_IMAGE, true)
        }
        startActivity(intent)
    }

    private fun pasteText(text: String) {
        val bridge = activeBridge() ?: return
        retroactive.clear()
        adaptiveTouch.resetWordBoundary()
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
        val firstItem = clip.getItemAt(0)
        val clipUri = firstItem?.uri
        val hasImageMime = clip.description?.let { desc ->
            (0 until desc.mimeTypeCount).any { desc.getMimeType(it).startsWith("image/") }
        } == true
        if (!isSensitive && clipUri != null && hasImageMime && clipUri.authority != "${packageName}.richcontent") {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val mime = contentResolver.getType(clipUri)
                    contentResolver.openInputStream(clipUri)?.use { input ->
                        stickerStore.importCustomSticker(input, mime)
                    }
                }
            }
        }

        val text = firstItem?.coerceToText(this)?.toString()
        clipboardStore.record(text, isSensitive = isSensitive)
        if (::bodySlot.isInitialized) {
            if (panelMode == PanelMode.CLIPBOARD) {
                renderPanelMode()
            } else {
                scheduleSuggestions()
            }
        }
    }

    // MARK: Decoupled Async Initialization & Hygiene

    private fun runStorageHygieneAsync() {
        scope.launch(Dispatchers.IO) {
            val freed = runCatching { modelManager.cleanupOrphans() }.getOrDefault(0L)
            if (freed > 0L) {
                healthMonitor.recordOrphanBytesCleaned(freed)
            }
        }
    }

    private fun loadDictionaryAsync() {
        scope.launch(Dispatchers.IO) {
            var lexState = KeyboardHealthMonitor.LexiconState.LOAD_FAILED
            val loaded = try {
                val mappedFile = ensureExtractedOddictFile()
                if (mappedFile != null) {
                    lexState = KeyboardHealthMonitor.LexiconState.ODDICT_V3_MMAP
                    WordFrequency.loadMapped(mappedFile)
                } else {
                    lexState = KeyboardHealthMonitor.LexiconState.TEXT_FALLBACK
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
                }
            } catch (error: Throwable) {
                Log.e(LOG_TAG, "Failed to load German dictionary assets: ${error.javaClass.simpleName}")
                lexState = KeyboardHealthMonitor.LexiconState.LOAD_FAILED
                WordFrequency()
            }

            withContext(Dispatchers.Main) {
                wordFrequency = loaded
                dictionaryReady = !loaded.isEmpty
                healthMonitor.recordLexiconLoaded(lexState, loaded.size)

                val lm: TypingLanguageModel = typingLm ?: NoOpTypingLanguageModel
                val bi: BidirectionalSentenceScorer = bideScorer ?: NoOpBidirectionalSentenceScorer
                val tempEngine = AutocorrectEngine(
                    frequency = loaded,
                    ownWords = prefs.loadPersonalWords(),
                    blockedWords = prefs.loadBlockedWords(),
                    typingLM = lm,
                    learnedCorrections = learnedCorrections
                )
                // Run one-time Schema v2 migration (resets old v1 key drift & scrubs polluted personal_words).
                val scrubbed = prefs.migrateAndScrubPersonalWordsIfNeeded(loaded, tempEngine)
                if (scrubbed > 0) {
                    syncLearnedPreferencesFromStore(force = true)
                    tempEngine.replaceOwnAndBlocked(prefs.loadPersonalWords(), prefs.loadBlockedWords())
                }
                autocorrect = tempEngine
                syncedLearnedVersion = prefs.learnedVersion
                retroactive = RetroactiveRepair(frequency = loaded, typingLM = lm)
                dictationPostProcessor = DictationPostProcessor(
                    frequency = loaded,
                    typingLM = lm,
                    biDeScorer = bi
                )
                swipeDecoder = SwipeDecoder(loaded)
                if (::rootFrame.isInitialized) {
                    scheduleSuggestions()
                }
            }
        }
    }

    /**
     * Copies `dach-v3.oddict` from APK assets into `filesDir/lexicon/` once per build change
     * so `FileChannel.map(READ_ONLY)` maps straight from the filesystem page cache with 0 heap copy.
     */
    private fun ensureExtractedOddictFile(): File? =
        WordFrequency.ensureExtractedAssetOddict(filesDir) { name -> assets.open(name) }

    private fun loadEmojisAsync() {
        scope.launch(Dispatchers.IO) {
            val loaded = runCatching {
                val glyphPaint = Paint().apply { textSize = 32f }
                runCatching {
                    EmojiCatalog.openBundledAsset(assets).use { stream ->
                        EmojiCatalog.parseCldrGzip(stream) { glyphPaint.hasGlyph(it) }.categories
                    }
                }.getOrElse {
                    assets.open("emoji.txt").use { stream ->
                        EmojiCatalog.parse(stream) { glyphPaint.hasGlyph(it) }
                    }
                }
            }.getOrDefault(EmojiCatalog.FALLBACK_CATEGORIES)

            // Pre-materialize the 20 expressive 512x512 DACH WebP stickers off the UI thread!
            runCatching { stickerStore.loadBuiltinStickers() }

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
            val onnxFile = File(modelManager.typingLmDir, ModelManager.TYPING_LM_ONNX)
            val vocabFile = File(modelManager.typingLmDir, ModelManager.VOCAB_TSV)
            val tokJsonFile = File(modelManager.typingLmDir, ModelManager.TOKENIZER_JSON)

            val loadedLm = if (onnxFile.isFile) {
                OnnxTypingLanguageModel.tryLoad(onnxFile, vocabFile, tokJsonFile)
            } else {
                null
            }
            val lmHealth = when {
                !onnxFile.isFile -> KeyboardHealthMonitor.TypingLmState.NOT_INSTALLED
                loadedLm == null -> KeyboardHealthMonitor.TypingLmState.LOAD_FAILED
                loadedLm.hasExactBpeMerges -> KeyboardHealthMonitor.TypingLmState.READY_EXACT_BPE
                else -> KeyboardHealthMonitor.TypingLmState.DEGRADED_MISSING_MERGES
            }

            val bideFile = File(modelManager.bideRescorerDir, ModelManager.BIDE_RESCORER_ONNX)
            val bideTok = File(modelManager.bideRescorerDir, ModelManager.TOKENIZER_JSON)
                .takeIf { it.isFile } ?: tokJsonFile
            val loadedBiDe = if (bideFile.isFile && bideTok.isFile) {
                OnnxBiDeSentenceScorer.tryLoad(bideFile, bideTok)
            } else {
                null
            }

            withContext(Dispatchers.Main) {
                healthMonitor.recordTypingLmState(lmHealth)
                healthMonitor.bideRescorerActive = loadedBiDe != null
                if (loadedLm != null) {
                    typingLm?.close()
                    typingLm = loadedLm
                    autocorrect.typingLM = loadedLm
                    retroactive.typingLM = loadedLm
                }
                if (loadedBiDe != null) {
                    bideScorer?.close()
                    bideScorer = loadedBiDe
                }
                dictationPostProcessor = DictationPostProcessor(
                    frequency = wordFrequency,
                    typingLM = typingLm ?: NoOpTypingLanguageModel,
                    biDeScorer = bideScorer ?: NoOpBidirectionalSentenceScorer
                )
            }
        }
    }

    // MARK: Learning, Insets & Helpers

    private fun maybeLearnDeliberateWord(word: String, wasSuppressedAfterUndo: Boolean) {
        if (!prefs.learnFromCorrectionsEnabled) return
        if (wasSuppressedAfterUndo) return // Handled by 2-strike pair-suppression in LearnedCorrectionsStore!
        if (!dictionaryReady) return
        if (word.length !in 4..24) return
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
        learnedCorrections.loadSuppressedPairs(prefs.loadSuppressedPairs())
        learnedCorrections.loadDictationReplacements(prefs.loadDictationReplacements())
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
        val safeBottom = when {
            reportedBottom > 0 -> reportedBottom + dp(6)
            lastAppliedBottomInsetPx > 0 -> lastAppliedBottomInsetPx
            else -> fallbackBottomInsetPx()
        }

        mainColumn.setPadding(leftInset, 0, rightInset, 0)
        val currentSpacerHeight = bottomInsetSpacer.layoutParams?.height ?: -1
        if (safeBottom != lastAppliedBottomInsetPx || currentSpacerHeight != safeBottom) {
            lastAppliedBottomInsetPx = safeBottom
            bottomInsetSpacer.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                safeBottom
            )
            bottomInsetSpacer.requestLayout()
        }
    }

    private fun fallbackBottomInsetPx(): Int {
        val frameId = resources.getIdentifier("navigation_bar_frame_height", "dimen", "android")
        val barId = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        val sysNav = when {
            frameId > 0 -> resources.getDimensionPixelSize(frameId)
            barId > 0 -> resources.getDimensionPixelSize(barId)
            else -> dp(48)
        }
        return sysNav.coerceIn(dp(24), dp(64))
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

    internal fun planeForTest(): KeyboardPlaneView? =
        if (::keyboardPlane.isInitialized) keyboardPlane else null

    internal fun visibleStripChipsForTest(): List<String> =
        if (::strip.isInitialized) strip.visibleChipsForTest() else emptyList()

    internal fun tapStripSlotForTest(slotIndex: Int) {
        if (::strip.isInitialized) strip.tapSlotForTest(slotIndex)
    }

    internal fun isDictionaryAndLmLoadedForTest(): Boolean =
        !wordFrequency.isEmpty && (typingLm?.isReady == true || !modelManager.isTypingLmReady())

    companion object {
        @Volatile
        internal var activeInstanceForTest: OpenDictateImeService? = null
        internal const val LOG_TAG = "OpenDictateIME"
        internal const val AUTOFILL_LOG_TAG = SuggestionStripController.AUTOFILL_LOG_TAG
        const val EXTRA_PICK_STICKER_IMAGE = "pick_sticker_image"
        private const val EMOJI_PREFS = "opendictate_emoji"
        private const val KEY_EMOJI_RECENTS = "recents"
        private const val KEY_EMOJI_VARIANTS = "sticky_variants"
        private const val LM_DEBOUNCE_MS = 75L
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
