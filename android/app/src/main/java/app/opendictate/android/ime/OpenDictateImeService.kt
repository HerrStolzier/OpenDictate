package app.opendictate.android.ime

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.opendictate.android.R
import app.opendictate.android.core.AdaptiveTouchModel
import app.opendictate.android.core.AutocorrectEngine
import app.opendictate.android.core.DictationPostProcessor
import app.opendictate.android.core.EmojiCatalog
import app.opendictate.android.core.GermanNumberNormalizer
import app.opendictate.android.core.KeyboardModePolicy
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.LocalClipboardStore
import app.opendictate.android.core.LocalTextBuffer
import app.opendictate.android.core.NoOpTypingLanguageModel
import app.opendictate.android.core.OnnxTypingLanguageModel
import app.opendictate.android.core.RecoveryStore
import app.opendictate.android.core.RetroactiveRepair
import app.opendictate.android.core.SpokenTextFormatter
import app.opendictate.android.core.Suggestions
import app.opendictate.android.core.SwipeDecoder
import app.opendictate.android.core.TokenPolicy
import app.opendictate.android.core.WordFrequency
import app.opendictate.android.speech.AudioRecorder
import app.opendictate.android.speech.LiveChunkSession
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
import kotlin.math.max

/**
 * OpenDictate Android Input Method:
 * - Hardware-accelerated single-Canvas QWERTZ plane (`KeyboardPlaneView`) with < 16 ms touch latency
 * - Zero-IPC local text buffer (`LocalTextBuffer`) + 100% background suggestion ranking
 * - Hold-to-repeat + swipe-left word Backspace, Spacebar cursor slide, two-thumb rollover,
 *   double-space period, long-press digits/accents/punctuation, Swipe typing, adaptive touch,
 *   optional number row, one-handed mode, dynamic Enter label
 * - Inline Android Autofill (API 30+), RAM-only local clipboard history, Emoji panel with search
 * - Local Parakeet-DACH dictation with spoken punctuation & filler cleanup + bounded recovery
 * - Zero network requests, zero learning in password/OTP/no-suggestion fields.
 */
class OpenDictateImeService : InputMethodService(), KeyboardPlaneView.Listener {

    private enum class ShiftState { OFF, ONCE, CAPS }
    private enum class PanelMode { KEYBOARD, EMOJI, CLIPBOARD }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: KeyboardPreferences
    private lateinit var modelManager: ModelManager
    private lateinit var recoveryStore: RecoveryStore
    private val recorder = AudioRecorder()
    private val localBuffer = LocalTextBuffer()
    private val clipboardStore = LocalClipboardStore()
    private val adaptiveTouch = AdaptiveTouchModel()

    private var wordFrequency = WordFrequency()
    private var autocorrect = AutocorrectEngine()
    private var retroactive = RetroactiveRepair()
    private var dictationPostProcessor = DictationPostProcessor()
    private var swipeDecoder = SwipeDecoder()
    private val parakeetLock = Any()
    @Volatile
    private var parakeet: ParakeetOnnxEngine? = null
    private var liveChunkSession: LiveChunkSession? = null
    private var typingLm: OnnxTypingLanguageModel? = null
    private var dictatingBusy = false

    private var suggestionJob: Job? = null
    private var retroJob: Job? = null
    private var statusClearJob: Job? = null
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

    private var allowAutocorrectForField = true
    private var currentSuggestions = Suggestions.NONE
    private var lastAppliedBottomInsetPx = 0
    private var inlineAutofillActive = false
    private var inlineAutofillGeneration = 0
    private var lastInlineRequestAtMs = 0L
    private var lastInlineResponseAtMs = 0L
    private var pendingInlineResponse: InlineSuggestionsResponse? = null
    private var activeRevertOriginal: String? = null

    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var stripContainer: LinearLayout
    private lateinit var suggestionsGroup: LinearLayout
    private lateinit var inlineAutofillScroll: HorizontalScrollView
    private lateinit var inlineAutofillRow: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var slotTyped: TextView
    private lateinit var slotBest: TextView
    private lateinit var slotSecond: TextView
    private lateinit var clipButton: TextView
    private lateinit var micButton: TextView
    private lateinit var bodySlot: FrameLayout
    private lateinit var keyboardPlane: KeyboardPlaneView
    private lateinit var bottomInsetSpacer: View
    private lateinit var popupOverlay: KeyPopupOverlayView

    private var clipboardManager: ClipboardManager? = null
    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        captureClipboardItem()
    }

    override fun onCreate() {
        super.onCreate()
        prefs = KeyboardPreferences(applicationContext)
        modelManager = ModelManager(applicationContext)
        recoveryStore = RecoveryStore(File(filesDir, "recovery"))
        adaptiveTouch.load(prefs.loadAdaptiveTouchData())
        emojiRecents = EmojiCatalog.deserializeRecents(
            getSharedPreferences(EMOJI_PREFS, MODE_PRIVATE).getString(KEY_EMOJI_RECENTS, null)
        )

        clipboardManager = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
        runCatching { clipboardManager?.addPrimaryClipChangedListener(clipboardListener) }

        val savedOwn = prefs.loadPersonalWords()
        val savedBlocked = prefs.loadBlockedWords()
        autocorrect = AutocorrectEngine(
            frequency = wordFrequency,
            ownWords = savedOwn,
            blockedWords = savedBlocked
        )

        // Load German 50k word + bigram list + DACH everyday/slang/contractions lexicon, emojis, and ONNX LM off UI thread.
        scope.launch(Dispatchers.IO) {
            val freq = runCatching {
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
                wordFrequency = freq
                typingLm = loadedLm
                val lm = loadedLm ?: NoOpTypingLanguageModel
                autocorrect = AutocorrectEngine(
                    frequency = freq,
                    ownWords = prefs.loadPersonalWords(),
                    blockedWords = prefs.loadBlockedWords(),
                    typingLM = lm
                )
                retroactive = RetroactiveRepair(frequency = freq, typingLM = lm)
                dictationPostProcessor = DictationPostProcessor(frequency = freq, typingLM = lm)
                swipeDecoder = SwipeDecoder(freq)
                emojiCategories = loadedEmojis
                if (::rootFrame.isInitialized) {
                    if (panelMode == PanelMode.EMOJI) {
                        renderPanelMode()
                    }
                    scheduleSuggestions()
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipboardListener) }
        if (adaptiveSaveCounter > 0) {
            prefs.saveAdaptiveTouchData(adaptiveTouch.serialize())
        }
        liveChunkSession?.close()
        liveChunkSession = null
        scope.cancel()
        synchronized(parakeetLock) {
            parakeet?.close()
            parakeet = null
        }
        typingLm?.close()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        val bg = ContextCompat.getColor(this, R.color.od_surface_sunken)
        val ink = ContextCompat.getColor(this, R.color.od_ink)
        val muted = ContextCompat.getColor(this, R.color.od_ink_muted)
        val signal = ContextCompat.getColor(this, R.color.od_signal)
        val onSignal = ContextCompat.getColor(this, R.color.od_on_signal)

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

        // Top fixed-height strip (48 dp) — matches Gboard/Autofill 2-line chips without relayout of keys.
        stripContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }

        suggestionsGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        slotTyped = stripChip(
            color = muted,
            bold = false,
            onClick = { onSuggestionSlotClicked(0) },
            onLongClick = { onSuggestionSlotLongClicked(0) }
        )
        slotBest = stripChip(
            color = ink,
            bold = true,
            onClick = { onSuggestionSlotClicked(1) },
            onLongClick = { onSuggestionSlotLongClicked(1) }
        )
        slotSecond = stripChip(
            color = muted,
            bold = false,
            onClick = { onSuggestionSlotClicked(2) },
            onLongClick = { onSuggestionSlotLongClicked(2) }
        )
        suggestionsGroup.addView(slotTyped)
        suggestionsGroup.addView(slotBest)
        suggestionsGroup.addView(slotSecond)

        // Android 11+ Inline Autofill strip (passwords / SMS OTPs), shown automatically when provided.
        inlineAutofillRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        inlineAutofillScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            addView(inlineAutofillRow)
        }

        statusView = TextView(this).apply {
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        clipButton = TextView(this).apply {
            text = "📋"
            contentDescription = "Lokale Zwischenablage"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            background = pillDrawable(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_line), dp(8).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(32)).apply { marginStart = dp(4) }
            setOnClickListener {
                triggerHaptic(it)
                panelMode = if (panelMode == PanelMode.CLIPBOARD) PanelMode.KEYBOARD else PanelMode.CLIPBOARD
                renderPanelMode()
            }
        }

        micButton = TextView(this).apply {
            text = "Mikro"
            contentDescription = "Lokal diktieren"
            setTextColor(onSignal)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = pillDrawable(signal, dp(10).toFloat())
            setPadding(dp(11), dp(4), dp(11), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply { marginStart = dp(5) }
            setOnClickListener {
                triggerHaptic(it)
                toggleDictation()
            }
        }

        stripContainer.addView(suggestionsGroup)
        stripContainer.addView(inlineAutofillScroll)
        stripContainer.addView(statusView)
        stripContainer.addView(clipButton)
        stripContainer.addView(micButton)
        mainColumn.addView(stripContainer)

        // Main body slot: holds KeyboardPlaneView (default) or Emoji/Clipboard drawer.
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

        // Dedicated bottom spacer guarantees the bottom row can NEVER clip behind Android 15-17 nav bars.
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pendingInlineResponse?.let { pending ->
                pendingInlineResponse = null
                renderInlineAutofillResponse(pending)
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
        // Android 12-17 often calls onCreateInlineSuggestionsRequest + onInlineSuggestionsResponse
        // immediately before or concurrently with onStartInput(restarting=false). Never wipe a
        // pending or freshly received response here; only clear stale chips from an earlier field.
        val now = System.currentTimeMillis()
        val hasFreshAutofillActivity =
            (now - lastInlineRequestAtMs) <= 1_200L || (now - lastInlineResponseAtMs) <= 1_200L
        if (!restarting && inlineAutofillActive && !hasFreshAutofillActivity && pendingInlineResponse == null) {
            resetInlineAutofill("start_input_stale")
        }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        pendingInlineResponse = null
        resetInlineAutofill("finish_input")
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        allowAutocorrectForField = isAutocorrectAllowed(info)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pendingInlineResponse?.let { pending ->
                pendingInlineResponse = null
                renderInlineAutofillResponse(pending)
            }
        }
        if (!inlineAutofillActive && statusView.visibility != View.VISIBLE) {
            inlineAutofillScroll.visibility = View.GONE
            suggestionsGroup.visibility = View.VISIBLE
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
        keyboardPlane.enterLabel = resolveEnterLabel(info)
        renderPanelMode()

        // Single IPC sync per editor start — typing thereafter runs purely against LocalTextBuffer.
        if (!restarting) {
            localBuffer.clearRecentAutoCorrections()
        }
        syncBufferFromEditor()
        localBuffer.resetSelection(info?.initialSelStart ?: -1, info?.initialSelEnd ?: -1)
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
        // Resync shadow buffer whenever the cursor moved externally (even 1 char back into an
        // autocorrected word), while ignoring our own batched/delayed IME edits so immediate undo survives.
        if (localBuffer.onEditorSelectionUpdate(newSelStart, newSelEnd)) {
            syncBufferFromEditor()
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
        if (::keyboardPlane.isInitialized) {
            keyboardPlane.cancelAllGestures()
        }
        if (adaptiveSaveCounter > 0) {
            prefs.saveAdaptiveTouchData(adaptiveTouch.serialize())
            adaptiveSaveCounter = 0
        }
    }

    // MARK: Android 11+ Inline Autofill (Password managers & SMS OTP codes)

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest {
        lastInlineRequestAtMs = System.currentTimeMillis()
        val request = buildInlineSuggestionsRequest(this, uiExtras)
        val spec = request.inlinePresentationSpecs.firstOrNull()
        Log.i(
            AUTOFILL_LOG_TAG,
            "request specs=${request.inlinePresentationSpecs.size} max=${request.maxSuggestionCount} " +
                "min=${spec?.minSize?.width}x${spec?.minSize?.height} " +
                "maxSize=${spec?.maxSize?.width}x${spec?.maxSize?.height}"
        )
        return request
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        lastInlineResponseAtMs = System.currentTimeMillis()
        val suggestions = response.inlineSuggestions
        val pinnedCount = suggestions.count { it.info.isPinned }
        Log.i(
            AUTOFILL_LOG_TAG,
            "response count=${suggestions.size} pinned=$pinnedCount rootReady=${::rootFrame.isInitialized}"
        )
        if (!::rootFrame.isInitialized) {
            pendingInlineResponse = response
            return suggestions.isNotEmpty()
        }
        return renderInlineAutofillResponse(response)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun renderInlineAutofillResponse(response: InlineSuggestionsResponse): Boolean {
        val gen = ++inlineAutofillGeneration
        val suggestions = response.inlineSuggestions
        if (suggestions.isEmpty()) {
            resetInlineAutofill("empty_response")
            return false
        }
        inlineAutofillRow.removeAllViews()
        // Keep pinned password-manager action icons alongside credential/OTP chips.
        val pinned = suggestions.filter { it.info.isPinned }
        val regular = suggestions.filterNot { it.info.isPinned }
        val ordered = (regular.take(5) + pinned.take(2)).take(6)

        val inflateSize = Size(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        ordered.forEachIndexed { idx, suggestion ->
            try {
                suggestion.inflate(this, inflateSize, mainExecutor) { view ->
                    val stale = gen != inlineAutofillGeneration
                    Log.i(
                        AUTOFILL_LOG_TAG,
                        "inflate idx=$idx viewNull=${view == null} stale=$stale"
                    )
                    if (view == null || stale) return@inflate
                    view.setZOrderedOnTop(true)
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        marginEnd = dp(6)
                    }
                    inlineAutofillRow.addView(view, lp)
                    inlineAutofillActive = true
                    suggestionsGroup.visibility = View.GONE
                    statusView.visibility = View.GONE
                    inlineAutofillScroll.visibility = View.VISIBLE
                    inlineAutofillRow.requestLayout()
                    inlineAutofillScroll.requestLayout()
                    stripContainer.requestLayout()
                }
            } catch (error: Throwable) {
                Log.w(AUTOFILL_LOG_TAG, "inflate failed idx=$idx error=${error.javaClass.simpleName}")
            }
        }
        return true
    }

    private fun resetInlineAutofill(reason: String = "reset") {
        if (inlineAutofillActive || (::inlineAutofillRow.isInitialized && inlineAutofillRow.childCount > 0)) {
            Log.i(AUTOFILL_LOG_TAG, "resetInlineAutofill reason=$reason")
        }
        inlineAutofillGeneration++
        inlineAutofillActive = false
        if (::inlineAutofillRow.isInitialized) {
            inlineAutofillRow.removeAllViews()
        }
        if (::inlineAutofillScroll.isInitialized) {
            inlineAutofillScroll.visibility = View.GONE
        }
        if (::statusView.isInitialized && ::suggestionsGroup.isInitialized && statusView.visibility != View.VISIBLE) {
            suggestionsGroup.visibility = View.VISIBLE
        }
    }

    // MARK: Edge-to-Edge Safe Insets (Android 15-17 anti-clipping)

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
        val safeBottom = if (reportedBottom > 0) {
            reportedBottom + dp(6)
        } else {
            fallbackBottomInsetPx()
        }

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
        // Reserve a clean safe margin even when Android 15-17 transiently reports bottom=0 on IME attach.
        return sysNav.coerceIn(dp(18), dp(48))
    }

    // MARK: KeyboardPlaneView.Listener (Zero-IPC fast path)

    override fun onCharacter(text: String, keyChar: Char?, offsetDx: Float, offsetDy: Float) {
        if (emojiSearchActive) {
            emojiSearchQuery += text.lowercase()
            renderPanelMode()
            return
        }
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        retroactive.clearUndo()
        clearInlineAutofill()

        ic.commitText(text, 1)
        localBuffer.append(text)
        localBuffer.noteImeSelectionDelta(text.length)
        if (text.length == 1 && text[0].isDigit()) {
            lastDigitTypedMs = System.currentTimeMillis()
        }

        if (allowAutocorrectForField && prefs.adaptiveTouchEnabled && keyChar != null) {
            adaptiveTouch.record(keyChar, offsetDx, offsetDy)
            adaptiveSaveCounter++
            if (adaptiveSaveCounter >= 25) {
                prefs.saveAdaptiveTouchData(adaptiveTouch.serialize())
                adaptiveSaveCounter = 0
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
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        retroactive.clearUndo()
        clearInlineAutofill()

        if (localBuffer.shouldAttachPunctuation(mark)) {
            replaceInEditor(ic, deleteBefore = 1, deleteAfter = 0, replacement = "$mark ")
            localBuffer.replaceTrailing(1, "$mark ")
        } else {
            ic.commitText(mark, 1)
            localBuffer.append(mark)
            localBuffer.noteImeSelectionDelta(mark.length)
        }
        if (mark.length == 1 && mark[0].isDigit()) {
            lastDigitTypedMs = System.currentTimeMillis()
        }

        if (mark in setOf(".", "!", "?")) {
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
        val ic = currentInputConnection ?: return
        suggestionJob?.cancel()
        retroJob?.cancel()
        clearInlineAutofill()

        // Double-space -> ". " (Gboard / Apple iOS / Hex standard).
        if (localBuffer.checkDoubleSpacePeriod(System.currentTimeMillis(), prefs.doubleSpacePeriod)) {
            replaceInEditor(ic, deleteBefore = 1, deleteAfter = 0, replacement = ". ")
            localBuffer.replaceTrailing(1, ". ")
            retroactive.clear()
            updateAutoShiftFromBuffer()
            scheduleSuggestions()
            return
        }

        val before = localBuffer.text
        val word = AutocorrectEngine.currentWordBefore(before)
        val isMidWord = localBuffer.afterWordFragment.isNotEmpty()
        val wasSuppressed = localBuffer.isAutoCorrectSuppressed(word)
        var committedWord = word
        val retroCandidates = currentSuggestions.candidatesForRetroactive

        if (allowAutocorrectForField &&
            !isMidWord &&
            !wasSuppressed &&
            !currentSuggestions.isNextWordPrediction &&
            word.isNotEmpty() &&
            currentSuggestions.replacesOnSpace
        ) {
            val replacement = currentSuggestions.best
            if (replacement != null && replacement != word) {
                replaceInEditor(ic, deleteBefore = word.length, deleteAfter = 0, replacement = "$replacement ")
                localBuffer.replaceTrailing(word.length, "$replacement ")
                localBuffer.recordAutoCorrection(word, replacement)
                committedWord = replacement
            } else {
                ic.commitText(" ", 1)
                localBuffer.append(" ")
                localBuffer.noteImeSelectionDelta(1)
            }
        } else {
            ic.commitText(" ", 1)
            localBuffer.append(" ")
            localBuffer.noteImeSelectionDelta(1)
            localBuffer.clearSuppressedAutoCorrect()
            // If user undid an autocorrection and explicitly committed the original word with Space,
            // remember it now so autocorrect never fights them on that word again.
            if (wasSuppressed && allowAutocorrectForField && word.length in 2..24) {
                autocorrect.rememberOwnWord(word)
                prefs.savePersonalWords(autocorrect.ownWordsSnapshot())
            } else if (allowAutocorrectForField &&
                !isMidWord &&
                word.length in 2..24 &&
                word.all { it.isLetter() || it == '\'' || it == '\u2019' || it == '-' } &&
                !wordFrequency.isKnown(word) &&
                !autocorrect.isBlocked(word) &&
                !TokenPolicy.shouldSkipAutocorrect(word)
            ) {
                // Privacy-safe 2-use local learning: if the user types an unknown slang/name twice
                // in non-password fields without accepting a replacement, learn it locally.
                val key = word.lowercase()
                val seenCount = (sessionUnseenWordCounts[key] ?: 0) + 1
                if (seenCount >= 2) {
                    sessionUnseenWordCounts.remove(key)
                    autocorrect.rememberOwnWord(word)
                    prefs.savePersonalWords(autocorrect.ownWordsSnapshot())
                } else if (sessionUnseenWordCounts.size < 256) {
                    sessionUnseenWordCounts[key] = seenCount
                }
            }
        }

        // Background retroactive t-1 repair (never blocks UI thread!).
        if (allowAutocorrectForField && !isMidWord && committedWord.isNotEmpty()) {
            val afterCommitSnapshot = localBuffer.text
            val prefixBefore = before.dropLast(word.length)
            retroJob = scope.launch(Dispatchers.Default) {
                val repair = retroactive.evaluate(afterCommitSnapshot, committedWord, trailingSeparator = " ")
                if (repair != null) {
                    withContext(Dispatchers.Main) {
                        val liveIc = currentInputConnection ?: return@withContext
                        if (localBuffer.text.endsWith(repair.undo.restoreText)) {
                            replaceInEditor(liveIc, deleteBefore = repair.deleteChars, deleteAfter = 0, replacement = repair.replacement)
                            localBuffer.replaceTrailing(repair.deleteChars, repair.replacement)
                            localBuffer.recordRecentReplacement(repair.undo.wrongWord, repair.undo.fixedWord)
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
        val ic = currentInputConnection ?: return
        val keyCode = if (steps > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        repeat(abs(steps)) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
        // Resync both sides of cursor and immediately surface suggestions / ↩ undo chip for the target word.
        syncBufferFromEditor(ic)
        localBuffer.resetSelection(-1, -1)
        retroactive.clear()
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    override fun onBackspaceChar() {
        if (emojiSearchActive) {
            if (emojiSearchQuery.isNotEmpty()) {
                emojiSearchQuery = emojiSearchQuery.dropLast(1)
                renderPanelMode()
            } else {
                emojiSearchActive = false
                renderPanelMode()
            }
            return
        }
        val ic = currentInputConnection ?: return
        retroJob?.cancel()

        // 0. If user selected a text range, delete the selection cleanly via KEYCODE_DEL.
        if (localBuffer.hasSelectionRange) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
            syncBufferFromEditor(ic)
            localBuffer.resetSelection(-1, -1)
            retroactive.clear()
            updateAutoShiftFromBuffer()
            scheduleSuggestions()
            return
        }

        // 1. Undo an immediate Space-triggered autocorrection in one tap (without polluting personal words
        //    unless the user confirms it with Space; Space won't immediately re-mangle it).
        val forwardUndo = localBuffer.consumeAutoCorrectionUndo()
        if (forwardUndo != null) {
            val delLen = forwardUndo.replacementWithSpace.length
            replaceInEditor(ic, deleteBefore = delLen, deleteAfter = 0, replacement = forwardUndo.original)
            localBuffer.replaceTrailing(delLen, forwardUndo.original)
            localBuffer.suppressAutoCorrectFor(forwardUndo.original)
            updateAutoShiftFromBuffer()
            scheduleSuggestions()
            return
        }

        // 2. Undo a retroactive t-1 repair in one tap.
        val retroUndo = retroactive.consumeUndoIfApplicable(localBuffer.text)
        if (retroUndo != null) {
            replaceInEditor(ic, deleteBefore = retroUndo.deleteCountOnUndo, deleteAfter = 0, replacement = retroUndo.restoreText)
            localBuffer.replaceTrailing(retroUndo.deleteCountOnUndo, retroUndo.restoreText)
            scheduleSuggestions()
            return
        }

        // 3. Grapheme-safe single delete (handles multi-codepoint emojis cleanly).
        if (localBuffer.text.isEmpty()) {
            // Buffer empty (e.g. text existed before initial window): sync once or send DEL.
            val before = ic.getTextBeforeCursor(32, 0)?.toString().orEmpty()
            if (before.isEmpty()) {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                return
            }
            val after = ic.getTextAfterCursor(32, 0)?.toString()
            localBuffer.syncFromEditor(before, after)
        }
        val deleteCount = EmojiCatalog.lastGraphemeLength(localBuffer.text)
        ic.deleteSurroundingText(deleteCount, 0)
        localBuffer.deleteLast(deleteCount)
        localBuffer.noteImeSelectionDelta(-deleteCount)
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    override fun onBackspaceWord() {
        if (emojiSearchActive) {
            emojiSearchQuery = ""
            renderPanelMode()
            return
        }
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        localBuffer.clearAutoCorrectionUndo()
        retroactive.clear()

        if (localBuffer.hasSelectionRange) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
            syncBufferFromEditor(ic)
            localBuffer.resetSelection(-1, -1)
            updateAutoShiftFromBuffer()
            scheduleSuggestions()
            return
        }

        if (localBuffer.text.isEmpty()) {
            val before = ic.getTextBeforeCursor(80, 0)?.toString().orEmpty()
            val after = ic.getTextAfterCursor(32, 0)?.toString()
            localBuffer.syncFromEditor(before, after)
        }
        val count = localBuffer.charsToDeletePreviousWord()
        if (count > 0) {
            ic.deleteSurroundingText(count, 0)
            localBuffer.deleteLast(count)
            localBuffer.noteImeSelectionDelta(-count)
            updateAutoShiftFromBuffer()
            scheduleSuggestions()
        }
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
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        retroactive.clear()
        val action = currentInputEditorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val multiLine = (currentInputEditorInfo?.inputType?.and(InputType.TYPE_TEXT_FLAG_MULTI_LINE) ?: 0) != 0
        if (!multiLine && action in ACTION_ENTER_CODES) {
            ic.performEditorAction(action)
            localBuffer.clear()
        } else {
            ic.commitText("\n", 1)
            localBuffer.append("\n")
            localBuffer.noteImeSelectionDelta(1)
        }
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    override fun onSwipeCompleted(points: List<SwipeDecoder.TracePoint>) {
        if (!allowAutocorrectForField || !prefs.swipeTypingEnabled) return
        val ic = currentInputConnection ?: return
        val before = localBuffer.text
        val prevWord = AutocorrectEngine.previousWordBefore(before)
            ?: AutocorrectEngine.currentWordBefore(before).takeIf { it.isNotEmpty() }

        scope.launch(Dispatchers.Default) {
            val decoded = swipeDecoder.decode(points, previousWord = prevWord, maxResults = 3)
            val top = decoded.firstOrNull() ?: return@launch
            withContext(Dispatchers.Main) {
                val liveIc = currentInputConnection ?: return@withContext
                val cased = if (shiftState != ShiftState.OFF && top.first().isLowerCase()) {
                    top.first().uppercaseChar() + top.substring(1)
                } else {
                    top
                }
                val needsLeadingSpace = localBuffer.text.isNotEmpty() &&
                    !localBuffer.text.endsWith(" ") &&
                    !localBuffer.text.endsWith("\n") &&
                    !localBuffer.text.endsWith("(") &&
                    !localBuffer.text.endsWith("\"")
                val insertion = if (needsLeadingSpace) " $cased" else cased
                liveIc.commitText(insertion, 1)
                localBuffer.append(insertion)
                localBuffer.noteImeSelectionDelta(insertion.length)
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
                renderSuggestionChips(currentSuggestions)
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

    // MARK: Suggestions (100% off UI main thread)

    private fun scheduleSuggestions() {
        if (!::slotBest.isInitialized) return
        suggestionJob?.cancel()
        val before = localBuffer.text
        val beforeWord = AutocorrectEngine.currentWordBefore(before)
        val afterWord = localBuffer.afterWordFragment
        val word = beforeWord + afterWord
        val prev = AutocorrectEngine.previousWordBefore(before)
        val leftContext = before.dropLast(beforeWord.length)
        val allow = allowAutocorrectForField
        val revertOrig = if (word.isNotEmpty()) localBuffer.originalForReplacement(word) else null

        // If user just copied text and isn't typing a word, surface a 1-tap paste chip cleanly.
        val recentClip = if (prefs.clipboardStripEnabled && word.isEmpty()) clipboardStore.justCopied() else null

        suggestionJob = scope.launch(Dispatchers.Default) {
            val fast = autocorrect.suggestions(
                word = word,
                previousWord = prev,
                leftContext = leftContext,
                allowAutocorrect = allow,
                useNeuralLm = false
            )
            withContext(Dispatchers.Main) {
                if (!::slotBest.isInitialized || localBuffer.text != before || localBuffer.afterWordFragment != afterWord) {
                    return@withContext
                }
                currentSuggestions = fast
                activeRevertOriginal = revertOrig
                renderSuggestionChips(fast, recentClip, revertOrig)
            }

            // Debounced top-5 neural LM refinement on background worker once typing pauses briefly.
            if (allow && !fast.isNextWordPrediction && typingLm?.isReady == true &&
                word.length >= 2 && leftContext.isNotBlank() && fast.best != null
            ) {
                delay(LM_DEBOUNCE_MS)
                val refined = autocorrect.suggestions(
                    word = word,
                    previousWord = prev,
                    leftContext = leftContext,
                    allowAutocorrect = true,
                    useNeuralLm = true
                )
                withContext(Dispatchers.Main) {
                    if (::slotBest.isInitialized && localBuffer.fullWordAtCursor() == word) {
                        currentSuggestions = refined
                        activeRevertOriginal = revertOrig
                        renderSuggestionChips(refined, recentClip = null, revertOriginal = revertOrig)
                    }
                }
            }
        }
    }

    private fun renderSuggestionChips(
        suggestions: Suggestions,
        recentClip: LocalClipboardStore.ClipEntry? = null,
        revertOriginal: String? = null
    ) {
        if (!::slotBest.isInitialized) return
        if (recentClip != null && suggestions.typed.isEmpty()) {
            val preview = recentClip.text.replace('\n', ' ').take(24)
            slotTyped.text = ""
            slotBest.text = "📋 $preview"
            slotBest.tag = recentClip.text
            slotSecond.text = ""
            return
        }
        slotBest.tag = null
        if (suggestions.isNextWordPrediction) {
            slotTyped.text = suggestions.typed
            slotBest.text = suggestions.best.orEmpty()
            slotSecond.text = suggestions.second.orEmpty()
        } else {
            slotTyped.text = when {
                !revertOriginal.isNullOrEmpty() -> "↩ $revertOriginal"
                suggestions.typed.isNotEmpty() -> "„${suggestions.typed}“"
                else -> ""
            }
            slotBest.text = suggestions.best.orEmpty()
            slotSecond.text = suggestions.second.orEmpty()
        }
    }

    private fun onSuggestionSlotClicked(slotIndex: Int) {
        // Check 1-tap recent clipboard chip first.
        if (slotIndex == 1 && slotBest.tag is String) {
            val clipText = slotBest.tag as String
            pasteText(clipText)
            slotBest.tag = null
            return
        }
        // Check 1-tap revert chip when returning to a previously autocorrected word.
        if (slotIndex == 0 && !currentSuggestions.isNextWordPrediction && !activeRevertOriginal.isNullOrEmpty()) {
            val original = activeRevertOriginal!!
            val replaced = localBuffer.fullWordAtCursor()
            localBuffer.consumeRecentAutoCorrection(replaced)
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
        val target = when (slotIndex) {
            0 -> currentSuggestions.typed
            1 -> currentSuggestions.best
            else -> currentSuggestions.second
        }?.takeIf { it.length >= 2 } ?: return false
        if (slotBest.tag is String) return false

        autocorrect.blockWord(target)
        prefs.saveBlockedWords(autocorrect.blockedWordsSnapshot())
        triggerHaptic(rootFrame, HapticFeedbackConstants.LONG_PRESS)
        showTransientStatus("„$target“ wird nicht mehr vorgeschlagen.")
        scheduleSuggestions()
        return true
    }

    private fun applySuggestion(chosen: String, rememberOwn: Boolean = false, isNextWord: Boolean = false) {
        val ic = currentInputConnection ?: return
        retroJob?.cancel()
        clearInlineAutofill()

        if (isNextWord) {
            ic.commitText("$chosen ", 1)
            localBuffer.append("$chosen ")
            localBuffer.noteImeSelectionDelta(chosen.length + 1)
            localBuffer.markSpaceInsertedBySuggestion()
        } else {
            val beforeWord = AutocorrectEngine.currentWordBefore(localBuffer.text)
            val afterWord = localBuffer.afterWordFragment
            if (beforeWord.isEmpty() && afterWord.isEmpty()) return
            if (rememberOwn) {
                autocorrect.rememberOwnWord(chosen)
                prefs.savePersonalWords(autocorrect.ownWordsSnapshot())
            }
            val addSpace = localBuffer.shouldAppendSpaceAfterWordReplace()
            val insertText = if (addSpace) "$chosen " else chosen
            replaceInEditor(ic, deleteBefore = beforeWord.length, deleteAfter = afterWord.length, replacement = insertText)
            localBuffer.replaceTrailing(beforeWord.length, insertText)
            localBuffer.clearAfterWord()
            if (addSpace) {
                localBuffer.markSpaceInsertedBySuggestion()
            }
        }
        activeRevertOriginal = null
        retroactive.clear()
        updateAutoShiftFromBuffer()
        scheduleSuggestions()
    }

    // MARK: Panels (Keyboard / Emoji with search / Local Clipboard Drawer)

    private fun renderPanelMode() {
        bodySlot.removeAllViews()
        when (panelMode) {
            PanelMode.KEYBOARD -> {
                bodySlot.addView(keyboardPlane)
            }
            PanelMode.EMOJI -> {
                bodySlot.addView(buildEmojiDrawer())
            }
            PanelMode.CLIPBOARD -> {
                bodySlot.addView(buildClipboardDrawer())
            }
        }
    }

    private fun buildEmojiDrawer(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Top search bar inside emoji drawer (German & English keywords).
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(36)
            )
        }
        val searchDisplay = TextView(this).apply {
            text = when {
                emojiSearchQuery.isNotEmpty() -> "🔍 $emojiSearchQuery"
                emojiSearchActive -> "🔍 Tippe Stichwort (z. B. feuer, danke, kaffee) …"
                else -> "🔍 Emoji suchen (z. B. feuer, herz, kaffee)"
            }
            setTextColor(
                ContextCompat.getColor(
                    this@OpenDictateImeService,
                    if (emojiSearchQuery.isNotEmpty()) R.color.od_ink else R.color.od_ink_muted
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            background = pillDrawable(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_surface), dp(8).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                emojiSearchActive = !emojiSearchActive
                if (!emojiSearchActive) emojiSearchQuery = ""
                renderPanelMode()
            }
        }
        searchRow.addView(searchDisplay)

        // Quick German search filter chips when search is toggled open.
        if (emojiSearchQuery.isNotEmpty()) {
            searchRow.addView(
                TextView(this).apply {
                    text = "✕"
                    setTextColor(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_ink))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(34), LinearLayout.LayoutParams.MATCH_PARENT)
                    setOnClickListener {
                        emojiSearchQuery = ""
                        renderPanelMode()
                    }
                }
            )
        }
        container.addView(searchRow)

        val emojis = when {
            emojiSearchQuery.isNotEmpty() -> EmojiCatalog.search(emojiSearchQuery, limit = 32)
            selectedEmojiTab == 0 -> emojiRecents
            else -> emojiCategories.getOrElse(selectedEmojiTab - 1) { emptyList() }
        }

        // If searching via keyboard, show compact matching emoji strip + QWERTZ keyboard right underneath!
        if (emojiSearchActive) {
            val resultStrip = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42))
            }
            val resultRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), 0, dp(6), 0)
            }
            val list = if (emojis.isEmpty()) listOf("😀", "😂", "❤️", "👍", "🔥", "🙏", "🎉", "☕️") else emojis
            for (emoji in list) {
                resultRow.addView(
                    TextView(this).apply {
                        text = emoji
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                        gravity = Gravity.CENTER
                        layoutParams = LinearLayout.LayoutParams(dp(44), dp(40))
                        setOnClickListener {
                            triggerHaptic(it)
                            commitEmoji(emoji)
                        }
                    }
                )
            }
            resultStrip.addView(resultRow)
            container.addView(resultStrip)
            container.addView(keyboardPlane)
            return container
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
                    setPadding(dp(12), dp(36), dp(12), dp(12))
                }
            )
        } else {
            val cols = EMOJI_COLUMNS
            for (chunk in emojis.chunked(cols)) {
                val rowLayout = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40))
                }
                for (emoji in chunk) {
                    rowLayout.addView(
                        TextView(this).apply {
                            text = emoji
                            contentDescription = emoji
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
                            gravity = Gravity.CENTER
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                            setOnClickListener {
                                triggerHaptic(it)
                                commitEmoji(emoji)
                            }
                        }
                    )
                }
                repeat(cols - chunk.size) {
                    rowLayout.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    })
                }
                gridContent.addView(rowLayout)
            }
        }

        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(120))
            addView(gridContent)
        }
        container.addView(scroller)

        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(32))
        }
        val activeBg = ContextCompat.getColor(this, R.color.od_signal)
        EmojiCatalog.TAB_ICONS.forEachIndexed { idx, icon ->
            val isActive = idx == selectedEmojiTab
            tabBar.addView(
                TextView(this).apply {
                    text = icon
                    contentDescription = EmojiCatalog.TAB_LABELS_DE[idx]
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    gravity = Gravity.CENTER
                    background = if (isActive) pillDrawable(activeBg, dp(6).toFloat()) else null
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    setOnClickListener {
                        if (selectedEmojiTab != idx) {
                            selectedEmojiTab = idx
                            renderPanelMode()
                        }
                    }
                }
            )
        }
        container.addView(tabBar)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50))
        }
        bottom.addView(drawerActionKey("ABC", false, 1.5f) {
            panelMode = PanelMode.KEYBOARD
            renderPanelMode()
        })
        bottom.addView(drawerActionKey("Leerzeichen", false, 4.2f) { onSpace() })
        bottom.addView(drawerActionKey("⌫", false, 1.5f) { onBackspaceChar() })
        bottom.addView(drawerActionKey(keyboardPlane.enterLabel, true, 1.6f) { onEnter() })
        container.addView(bottom)
        return container
    }

    private fun buildClipboardDrawer(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(34))
        }
        header.addView(
            TextView(this).apply {
                text = "Lokale Zwischenablage (löscht nach 60 Min.)"
                setTextColor(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_ink_muted))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        header.addView(
            TextView(this).apply {
                text = "Leeren"
                setTextColor(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_signal))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    clipboardStore.clear()
                    renderPanelMode()
                }
            }
        )
        container.addView(header)

        val items = clipboardStore.listValid()
        val listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (items.isEmpty()) {
            listLayout.addView(
                TextView(this).apply {
                    text = "Noch nichts kopiert. Kopierte Texte erscheinen hier rein lokal."
                    setTextColor(ContextCompat.getColor(this@OpenDictateImeService, R.color.od_ink_muted))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(42), dp(12), dp(42))
                }
            )
        } else {
            val surface = ContextCompat.getColor(this, R.color.od_surface)
            val ink = ContextCompat.getColor(this, R.color.od_ink)
            for (entry in items) {
                listLayout.addView(
                    TextView(this).apply {
                        text = entry.text.replace('\n', ' ').take(120)
                        setTextColor(ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        maxLines = 2
                        background = pillDrawable(surface, dp(8).toFloat())
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                        setOnClickListener {
                            triggerHaptic(it)
                            pasteText(entry.text)
                            panelMode = PanelMode.KEYBOARD
                            renderPanelMode()
                        }
                    }
                )
            }
        }
        val scroller = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(148))
            addView(listLayout)
        }
        container.addView(scroller)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        }
        bottom.addView(drawerActionKey("Zurück zu ABC", true, 1f) {
            panelMode = PanelMode.KEYBOARD
            renderPanelMode()
        })
        container.addView(bottom)
        return container
    }

    private fun commitEmoji(emoji: String) {
        val ic = currentInputConnection ?: return
        retroactive.clearUndo()
        ic.commitText(emoji, 1)
        localBuffer.append(emoji)
        localBuffer.noteImeSelectionDelta(emoji.length)
        emojiRecents = EmojiCatalog.recordRecent(emojiRecents, emoji)
        getSharedPreferences(EMOJI_PREFS, MODE_PRIVATE)
            .edit()
            .putString(KEY_EMOJI_RECENTS, EmojiCatalog.serializeRecents(emojiRecents))
            .apply()
    }

    private fun pasteText(text: String) {
        val ic = currentInputConnection ?: return
        retroactive.clear()
        ic.commitText(text, 1)
        localBuffer.append(text)
        localBuffer.noteImeSelectionDelta(text.length)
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

    // MARK: Local Parakeet Dictation

    private fun getOrLoadParakeet(): ParakeetOnnxEngine {
        parakeet?.let { return it }
        synchronized(parakeetLock) {
            parakeet?.let { return it }
            return ParakeetOnnxEngine.load(modelManager.speechDir).also { parakeet = it }
        }
    }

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
            liveChunkSession?.close()
            val session = LiveChunkSession(
                transcribeChunk = { pcm -> getOrLoadParakeet().transcribeChunkPcm16k(pcm) },
                onChunkCompleted = { count ->
                    scope.launch(Dispatchers.Main) {
                        if (recorder.isRecording && !dictatingBusy) {
                            val label = if (count == 1) "1 Abschnitt bereit" else "$count Abschnitte bereit"
                            showStatus("Ich höre zu … ($label)")
                        }
                    }
                }
            )
            liveChunkSession = session
            // Pre-warm Parakeet in the background so the first pause chunk runs without cold-start delay.
            if (parakeet == null) {
                scope.launch(Dispatchers.IO) { runCatching { getOrLoadParakeet() } }
            }
            recorder.start(
                onAutoStop = { scope.launch { stopAndTranscribe() } },
                onPcmChunk = { bytes, len -> session.appendPcm16Le(bytes, len) }
            )
            micButton.text = "Stopp"
            micButton.setTextColor(Color.WHITE)
            micButton.background = pillDrawable(ContextCompat.getColor(this, R.color.od_rec), dp(10).toFloat())
            showStatus("Ich höre zu … tippe Stopp zum Einfügen")
        } catch (_: Exception) {
            liveChunkSession?.close()
            liveChunkSession = null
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

        val activeLiveSession = liveChunkSession
        liveChunkSession = null
        val tempWav = File(cacheDir, "dictation_${System.currentTimeMillis()}.wav")
        val applySpokenPunct = prefs.spokenPunctuationEnabled
        val applyFillerCleanup = prefs.fillerCleanupEnabled
        val allowPostProcessLm = allowAutocorrectForField
        val personalWordsSnapshot = prefs.loadPersonalWords()
        scope.launch(Dispatchers.IO) {
            var keepForRecovery = false
            try {
                // Always write the complete original WAV first so 5-recording / 24h recovery is preserved.
                val samples = recorder.stopToWav(tempWav)
                if (samples < 4_000) {
                    activeLiveSession?.close()
                    keepForRecovery = samples > 0
                    withContext(Dispatchers.Main) { showTransientStatus("Aufnahme zu kurz.") }
                } else {
                    val liveJoined = activeLiveSession?.finish()
                    val rawTranscript = if (liveJoined != null) {
                        GermanNumberNormalizer.normalize(liveJoined.trim())
                    } else {
                        getOrLoadParakeet().transcribeWav(tempWav)
                    }
                    val formatted = SpokenTextFormatter.format(
                        raw = rawTranscript,
                        spokenPunctuation = applySpokenPunct,
                        removeFillers = applyFillerCleanup
                    )
                    val refined = dictationPostProcessor.refine(
                        text = formatted,
                        personalWords = personalWordsSnapshot,
                        allowLm = allowPostProcessLm
                    ).text
                    if (refined.isBlank()) {
                        keepForRecovery = true
                        withContext(Dispatchers.Main) { showTransientStatus("Kein Text erkannt – Aufnahme gesichert.") }
                    } else {
                        val delivered = withContext(Dispatchers.Main) {
                            val ic = currentInputConnection
                            if (ic != null) {
                                ic.commitText("$refined ", 1)
                                localBuffer.append("$refined ")
                                localBuffer.noteImeSelectionDelta(refined.length + 1)
                                true
                            } else {
                                false
                            }
                        }
                        if (!delivered) {
                            keepForRecovery = true
                            withContext(Dispatchers.Main) { showTransientStatus("Kein Textfeld aktiv – Aufnahme gesichert.") }
                        } else {
                            withContext(Dispatchers.Main) { clearStatus() }
                        }
                    }
                }
            } catch (_: Exception) {
                activeLiveSession?.close()
                keepForRecovery = tempWav.isFile && tempWav.length() > 44
                withContext(Dispatchers.Main) { showTransientStatus("Erkennung fehlgeschlagen – Aufnahme gesichert.") }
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
                    updateAutoShiftFromBuffer()
                    scheduleSuggestions()
                }
            }
        }
    }

    // MARK: Helpers

    private fun replaceInEditor(
        ic: InputConnection,
        deleteBefore: Int,
        deleteAfter: Int,
        replacement: String
    ) {
        ic.beginBatchEdit()
        try {
            if (deleteBefore > 0 || deleteAfter > 0) {
                ic.deleteSurroundingText(deleteBefore, deleteAfter)
            }
            if (replacement.isNotEmpty()) {
                ic.commitText(replacement, 1)
            }
        } finally {
            ic.endBatchEdit()
        }
        localBuffer.noteImeReplace(deleteBefore, replacement.length)
    }

    private fun syncBufferFromEditor(ic: InputConnection? = currentInputConnection) {
        val before = ic?.getTextBeforeCursor(LocalTextBuffer.MAX_LEN, 0)?.toString()
        val after = ic?.getTextAfterCursor(32, 0)?.toString()
        localBuffer.syncFromEditor(before, after)
    }

    private fun applyPreferencesToPlane() {
        if (!::keyboardPlane.isInitialized) return
        keyboardPlane.showNumberRow = prefs.showNumberRow
        keyboardPlane.heightScale = prefs.heightPreset.scale
        keyboardPlane.oneHandedMode = prefs.oneHandedMode
        keyboardPlane.swipeTypingEnabled = prefs.swipeTypingEnabled
        keyboardPlane.isHapticFeedbackEnabled = prefs.hapticFeedbackEnabled
        if (::clipButton.isInitialized) {
            clipButton.visibility = if (prefs.clipboardStripEnabled) View.VISIBLE else View.GONE
        }
    }

    private fun updateAutoShiftFromBuffer() {
        if (shiftState == ShiftState.CAPS) return
        shiftState = if (localBuffer.shouldAutoCapitalize()) ShiftState.ONCE else ShiftState.OFF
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

    private fun resolveEnterLabel(info: EditorInfo?): String {
        if (info == null) return "↵"
        val multiLine = (info.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        if (multiLine) return "↵"
        return when (info.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEND -> "Senden"
            EditorInfo.IME_ACTION_SEARCH -> "Suchen"
            EditorInfo.IME_ACTION_GO -> "Los"
            EditorInfo.IME_ACTION_NEXT -> "Weiter"
            EditorInfo.IME_ACTION_DONE -> "Fertig"
            else -> "↵"
        }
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

    private fun clearInlineAutofill() {
        // In password/email/username fields (where autocorrect is disabled), let Android's
        // Autofill framework update or clear password-manager chips itself while the user filters.
        if (!inlineAutofillActive || !allowAutocorrectForField) return
        resetInlineAutofill("user_typed")
    }

    private fun openSetupApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun showStatus(msg: String) {
        if (!::statusView.isInitialized) return
        statusClearJob?.cancel()
        suggestionsGroup.visibility = View.GONE
        inlineAutofillScroll.visibility = View.GONE
        statusView.text = msg
        statusView.visibility = View.VISIBLE
    }

    private fun showTransientStatus(msg: String) {
        showStatus(msg)
        statusClearJob = scope.launch {
            delay(2_400L)
            clearStatus()
        }
    }

    private fun clearStatus() {
        if (!::statusView.isInitialized) return
        statusClearJob?.cancel()
        statusView.visibility = View.GONE
        if (inlineAutofillActive) {
            inlineAutofillScroll.visibility = View.VISIBLE
        } else {
            suggestionsGroup.visibility = View.VISIBLE
        }
    }

    private fun stripChip(
        color: Int,
        bold: Boolean,
        onClick: () -> Unit,
        onLongClick: () -> Boolean
    ): TextView = TextView(this).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        setOnClickListener {
            triggerHaptic(it)
            onClick()
        }
        setOnLongClickListener { onLongClick() }
    }

    private fun drawerActionKey(label: String, signalStyle: Boolean, weight: Float, onClick: () -> Unit): TextView {
        val bg = ContextCompat.getColor(this, if (signalStyle) R.color.od_signal else R.color.od_line)
        val fg = ContextCompat.getColor(this, if (signalStyle) R.color.od_on_signal else R.color.od_ink)
        return TextView(this).apply {
            text = label
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = pillDrawable(bg, dp(6).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    triggerHaptic(v)
                }
                false
            }
            setOnClickListener { onClick() }
        }
    }

    private fun triggerHaptic(view: View, feedbackConstant: Int = HapticFeedbackConstants.KEYBOARD_TAP) {
        if (::prefs.isInitialized && prefs.hapticFeedbackEnabled) {
            view.performHapticFeedback(feedbackConstant)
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
        internal const val AUTOFILL_LOG_TAG = "OpenDictateAutofill"
        private const val EMOJI_PREFS = "opendictate_emoji"
        private const val KEY_EMOJI_RECENTS = "recents"
        private const val EMOJI_COLUMNS = 8
        private const val LM_DEBOUNCE_MS = 90L
        private const val MAX_INLINE_SUGGESTIONS = 6

        private val ACTION_ENTER_CODES = setOf(
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_DONE,
            EditorInfo.IME_ACTION_NEXT
        )

        @SuppressLint("RestrictedApi")
        @RequiresApi(Build.VERSION_CODES.R)
        internal fun buildInlineSuggestionsRequest(
            context: Context,
            uiExtras: Bundle
        ): InlineSuggestionsRequest {
            val dm = context.resources.displayMetrics
            fun dpPx(v: Int): Int =
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), dm).toInt()

            val inkColor = ContextCompat.getColor(context, R.color.od_ink)
            val mutedColor = ContextCompat.getColor(context, R.color.od_ink_muted)
            val chipBgIcon = Icon.createWithResource(context, R.drawable.autofill_chip_bg)

            val style = InlineSuggestionUi.newStyleBuilder()
                .setSingleIconChipStyle(
                    ViewStyle.Builder()
                        .setBackground(chipBgIcon)
                        .setPadding(dpPx(8), 0, dpPx(8), 0)
                        .build()
                )
                .setSingleIconChipIconStyle(
                    ImageViewStyle.Builder()
                        .setLayoutMargin(0, 0, 0, 0)
                        .build()
                )
                .setChipStyle(
                    ViewStyle.Builder()
                        .setBackground(chipBgIcon)
                        .setPadding(dpPx(10), 0, dpPx(10), 0)
                        .build()
                )
                .setStartIconStyle(
                    ImageViewStyle.Builder()
                        .setLayoutMargin(0, 0, dpPx(6), 0)
                        .build()
                )
                .setTitleStyle(
                    TextViewStyle.Builder()
                        .setTextColor(inkColor)
                        .setTextSize(13f)
                        .build()
                )
                .setSubtitleStyle(
                    TextViewStyle.Builder()
                        .setTextColor(mutedColor)
                        .setTextSize(11f)
                        .build()
                )
                .setEndIconStyle(
                    ImageViewStyle.Builder()
                        .setLayoutMargin(dpPx(6), 0, 0, 0)
                        .build()
                )
                .build()

            val stylesBundle = UiVersions.newStylesBuilder()
                .addStyle(style)
                .build()

            val minSize = Size(dpPx(40), dpPx(32))
            val maxSize = Size(dpPx(320), dpPx(44))
            val spec = InlinePresentationSpec.Builder(minSize, maxSize)
                .setStyle(stylesBundle)
                .build()

            val builder = InlineSuggestionsRequest.Builder(listOf(spec))
                .setMaxSuggestionCount(MAX_INLINE_SUGGESTIONS)
                .setSupportedLocales(context.resources.configuration.locales)
                .setExtras(uiExtras)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val tooltipSpec = InlinePresentationSpec.Builder(
                    Size(dpPx(40), dpPx(32)),
                    Size(dpPx(320), dpPx(120))
                )
                    .setStyle(stylesBundle)
                    .build()
                builder.setInlineTooltipPresentationSpec(tooltipSpec)
            }
            return builder.build()
        }
    }
}
