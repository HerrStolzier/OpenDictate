package app.opendictate.android.ime

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import androidx.core.content.ContextCompat
import app.opendictate.android.R
import app.opendictate.android.core.LocalClipboardStore
import app.opendictate.android.core.Suggestions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Owns the top 48 dp keyboard strip:
 * - 3 suggestion chips (left = typed / `↩` undo / next-word 1, center = best / clipboard paste, right = second)
 * - Android 11+ STYLE_V1 Inline Autofill strip (password managers & SMS OTP)
 * - Dictation / transient status banner
 * - Clipboard drawer toggle (`📋`) and local Parakeet dictation trigger (`Mikro` / `Stopp`)
 *
 * Uses a single deterministic visibility state machine so Inline Autofill can NEVER
 * permanently hide the suggestion bar or hijack it mid-word via a late async `inflate` callback.
 */
class SuggestionStripController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onHaptic: (View) -> Unit,
    private val onSlotClick: (slotIndex: Int, clipPasteText: String?) -> Unit,
    private val onSlotLongClick: (slotIndex: Int) -> Boolean,
    private val onClipboardToggle: () -> Unit,
    private val onMicToggle: () -> Unit
) {
    val rootView: LinearLayout

    private val suggestionsGroup: LinearLayout
    private val slotTyped: TextView
    private val slotBest: TextView
    private val slotSecond: TextView
    private val inlineAutofillScroll: HorizontalScrollView
    private val inlineAutofillRow: LinearLayout
    private val statusView: TextView
    private val clipButton: TextView
    private val micButton: TextView

    private var statusActive = false
    private var statusClearJob: Job? = null
    private var inlineAutofillActive = false
    private var inlineAutofillGeneration = 0
    private var autofillDismissedByTyping = false
    private var lastInlineRequestAtMs = 0L
    private var lastInlineResponseAtMs = 0L
    private var pendingInlineResponse: InlineSuggestionsResponse? = null

    init {
        val ink = ContextCompat.getColor(context, R.color.od_ink)
        val muted = ContextCompat.getColor(context, R.color.od_ink_muted)
        val signal = ContextCompat.getColor(context, R.color.od_signal)
        val onSignal = ContextCompat.getColor(context, R.color.od_on_signal)

        rootView = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }

        suggestionsGroup = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        slotTyped = createChip(color = muted, bold = false, slotIndex = 0)
        slotBest = createChip(color = ink, bold = true, slotIndex = 1)
        slotSecond = createChip(color = muted, bold = false, slotIndex = 2)
        suggestionsGroup.addView(slotTyped)
        suggestionsGroup.addView(slotBest)
        suggestionsGroup.addView(slotSecond)

        inlineAutofillRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateInlineAutofillClipBounds()
            }
        }
        inlineAutofillScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            addView(inlineAutofillRow)
            setOnScrollChangeListener { _, _, _, _, _ ->
                updateInlineAutofillClipBounds()
            }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateInlineAutofillClipBounds()
            }
        }

        statusView = TextView(context).apply {
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        clipButton = TextView(context).apply {
            text = "📋"
            contentDescription = "Lokale Zwischenablage"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            background = ripplePillDrawable(ContextCompat.getColor(context, R.color.od_line), dp(8).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(32)).apply { marginStart = dp(4) }
            setOnClickListener {
                onHaptic(it)
                onClipboardToggle()
            }
        }

        micButton = TextView(context).apply {
            text = "Mikro"
            contentDescription = "Lokal diktieren"
            setTextColor(onSignal)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = ripplePillDrawable(signal, dp(10).toFloat())
            setPadding(dp(11), dp(4), dp(11), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply { marginStart = dp(5) }
            setOnClickListener {
                onHaptic(it)
                onMicToggle()
            }
        }

        rootView.addView(suggestionsGroup)
        rootView.addView(inlineAutofillScroll)
        rootView.addView(statusView)
        rootView.addView(clipButton)
        rootView.addView(micButton)
        syncVisibility()
    }

    fun setClipboardButtonVisible(visible: Boolean) {
        clipButton.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun setMicStateIdle() {
        micButton.text = "Mikro"
        micButton.setTextColor(ContextCompat.getColor(context, R.color.od_on_signal))
        micButton.background = ripplePillDrawable(ContextCompat.getColor(context, R.color.od_signal), dp(10).toFloat())
    }

    fun setMicStateRecording() {
        micButton.text = "Stopp"
        micButton.setTextColor(Color.WHITE)
        micButton.background = ripplePillDrawable(ContextCompat.getColor(context, R.color.od_rec), dp(10).toFloat())
    }

    fun setMicStateBusy() {
        micButton.text = "…"
        micButton.setTextColor(ContextCompat.getColor(context, R.color.od_ink))
        micButton.background = ripplePillDrawable(ContextCompat.getColor(context, R.color.od_line), dp(10).toFloat())
    }

    fun hasClipboardChipActive(): Boolean = slotBest.tag is String

    fun renderSuggestions(
        suggestions: Suggestions,
        recentClip: LocalClipboardStore.ClipEntry? = null,
        revertOriginal: String? = null
    ) {
        val ink = ContextCompat.getColor(context, R.color.od_ink)
        val signal = ContextCompat.getColor(context, R.color.od_signal)
        val surface = ContextCompat.getColor(context, R.color.od_surface)

        if (recentClip != null && suggestions.typed.isEmpty()) {
            val preview = recentClip.text.replace('\n', ' ').take(24)
            slotTyped.text = ""
            slotBest.text = "📋 $preview"
            slotBest.tag = recentClip.text
            slotBest.setTextColor(ink)
            slotBest.background = ripplePillDrawable(surface, dp(8).toFloat())
            slotSecond.text = ""
            syncVisibility()
            return
        }
        slotBest.tag = null
        if (suggestions.isNextWordPrediction) {
            slotTyped.text = suggestions.typed
            slotBest.text = suggestions.best.orEmpty()
            slotBest.setTextColor(ink)
            slotBest.background = rippleChipBackground()
            slotSecond.text = suggestions.second.orEmpty()
        } else {
            slotTyped.text = when {
                !revertOriginal.isNullOrEmpty() -> "↩ $revertOriginal"
                suggestions.typed.isNotEmpty() -> if (suggestions.replacesOnSpace) "„${suggestions.typed}“" else suggestions.typed
                else -> ""
            }
            slotBest.text = suggestions.best.orEmpty()
            if (suggestions.replacesOnSpace && !suggestions.best.isNullOrEmpty()) {
                slotBest.setTextColor(signal)
                slotBest.background = ripplePillDrawable(surface, dp(8).toFloat())
            } else {
                slotBest.setTextColor(ink)
                slotBest.background = rippleChipBackground()
            }
            slotSecond.text = suggestions.second.orEmpty()
        }
        syncVisibility()
    }

    fun showStatus(msg: String) {
        statusClearJob?.cancel()
        statusActive = true
        statusView.text = msg
        syncVisibility()
    }

    fun showTransientStatus(msg: String, durationMs: Long = 2_400L) {
        showStatus(msg)
        statusClearJob = scope.launch {
            delay(durationMs)
            clearStatus()
        }
    }

    fun clearStatus() {
        statusClearJob?.cancel()
        statusActive = false
        syncVisibility()
    }

    // MARK: Inline Autofill lifecycle

    private fun hasFreshInlineAutofillActivity(nowMs: Long = System.currentTimeMillis()): Boolean =
        (nowMs - lastInlineRequestAtMs) <= FRESH_AUTOFILL_WINDOW_MS ||
            (nowMs - lastInlineResponseAtMs) <= FRESH_AUTOFILL_WINDOW_MS

    fun onStartInput(restarting: Boolean) {
        if (!restarting) {
            autofillDismissedByTyping = false
            if (inlineAutofillActive && !hasFreshInlineAutofillActivity() && pendingInlineResponse == null) {
                resetInlineAutofill("start_input_stale")
            }
        }
    }

    fun onStartInputView() {
        autofillDismissedByTyping = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pendingInlineResponse?.let { pending ->
                pendingInlineResponse = null
                renderInlineAutofillResponse(pending)
            }
        }
        syncVisibility()
    }

    fun onFinishInput() {
        autofillDismissedByTyping = false
        // InputMethodService.doStartInput(restarting=false) runs doFinishInput() ->
        // finishViews(true) -> onFinishInput() immediately before onStartInput() during
        // WebView/GeckoView editor handoffs. Keep fresh in-flight responses alive; Android
        // sends an explicit empty response whenever the autofill session ends or switches fields.
        if (!hasFreshInlineAutofillActivity()) {
            pendingInlineResponse = null
            resetInlineAutofill("finish_input")
        }
    }

    fun onFinishInputView(finishingInput: Boolean) {
        autofillDismissedByTyping = false
        // In AOSP InputMethodService, finishingInput == false comes from hideWindow() (keyboard
        // genuinely hidden/closed) and must always clear stale chips, whereas finishingInput == true
        // comes from doFinishInput() right before onFinishInput() and respects fresh handoff activity.
        if (!finishingInput || !hasFreshInlineAutofillActivity()) {
            pendingInlineResponse = null
            resetInlineAutofill(if (finishingInput) "finish_input_view" else "hide_input_view")
        }
    }

    /**
     * Dismisses Inline Autofill once the user starts typing in a regular text field.
     * In sensitive/password/email fields, leaves password-manager filtering intact.
     */
    fun onUserTypedInField(keepAutofillWhileFiltering: Boolean) {
        if (keepAutofillWhileFiltering) return
        autofillDismissedByTyping = true
        if (inlineAutofillActive) {
            resetInlineAutofill("user_typed")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun createInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest {
        lastInlineRequestAtMs = System.currentTimeMillis()
        val request = buildInlineSuggestionsRequest(context, uiExtras)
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
    fun handleInlineSuggestionsResponse(response: InlineSuggestionsResponse, viewReady: Boolean): Boolean {
        lastInlineResponseAtMs = System.currentTimeMillis()
        val suggestions = response.inlineSuggestions
        Log.i(
            AUTOFILL_LOG_TAG,
            "response count=${suggestions.size} pinned=${suggestions.count { it.info.isPinned }} viewReady=$viewReady"
        )
        if (!viewReady) {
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
            return true
        }
        inlineAutofillRow.removeAllViews()
        inlineAutofillScroll.scrollTo(0, 0)
        val pinned = suggestions.filter { it.info.isPinned }
        val regular = suggestions.filterNot { it.info.isPinned }
        val ordered = (regular.take(5) + pinned.take(2)).take(6)

        val attached = BooleanArray(ordered.size)
        val inflateSize = Size(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        ordered.forEachIndexed { idx, suggestion ->
            try {
                suggestion.inflate(context, inflateSize, context.mainExecutor) { view ->
                    val stale = gen != inlineAutofillGeneration || autofillDismissedByTyping
                    if (view == null || stale) {
                        Log.i(
                            AUTOFILL_LOG_TAG,
                            "inflate skipped idx=$idx viewNull=${view == null} stale=$stale"
                        )
                        return@inflate
                    }
                    view.setZOrderedOnTop(true)
                    // InlineSuggestion.inflate() assigns exact pixel LayoutParams from the remote
                    // SurfacePackage. InlineContentView does not override onMeasure(), so replacing
                    // them with WRAP_CONTENT collapses width to 0 inside HorizontalScrollView and
                    // prevents its internal SurfaceView from ever creating a surface!
                    val lp = resolveInlineChipLayoutParams(
                        existing = view.layoutParams,
                        fallbackHeightPx = dp(36),
                        marginEndPx = dp(6)
                    )
                    val insertAt = (0 until idx).count { attached[it] }
                    attached[idx] = true
                    inlineAutofillRow.addView(view, insertAt, lp)
                    inlineAutofillActive = true
                    syncVisibility()
                    inlineAutofillRow.requestLayout()
                    inlineAutofillScroll.requestLayout()
                    rootView.requestLayout()
                    inlineAutofillRow.invalidate()
                    inlineAutofillScroll.post { updateInlineAutofillClipBounds() }
                    Log.i(
                        AUTOFILL_LOG_TAG,
                        "inflate attached idx=$idx size=${lp.width}x${lp.height} children=${inlineAutofillRow.childCount}"
                    )
                }
            } catch (error: Throwable) {
                Log.w(AUTOFILL_LOG_TAG, "inflate failed idx=$idx error=${error.javaClass.simpleName}")
            }
        }
        return true
    }

    /**
     * Clips Z-ordered InlineContentView surfaces to the visible HorizontalScrollView viewport so
     * horizontally scrolling autofill chips never draw over the clipboard or microphone buttons.
     */
    private fun updateInlineAutofillClipBounds() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val viewportW = inlineAutofillScroll.width
        val viewportH = inlineAutofillScroll.height
        if (viewportW <= 0 || viewportH <= 0) return
        val scrollX = inlineAutofillScroll.scrollX
        for (i in 0 until inlineAutofillRow.childCount) {
            val child = inlineAutofillRow.getChildAt(i)
            val rect = computeInlineClipRect(
                childLeft = child.left,
                childWidth = child.width,
                childHeight = child.height,
                scrollX = scrollX,
                viewportWidth = viewportW
            )
            if (child.clipBounds != rect) {
                child.clipBounds = rect
            }
        }
    }

    fun resetInlineAutofill(reason: String = "reset") {
        if (inlineAutofillActive || inlineAutofillRow.childCount > 0) {
            Log.i(AUTOFILL_LOG_TAG, "resetInlineAutofill reason=$reason")
        }
        inlineAutofillGeneration++
        inlineAutofillActive = false
        inlineAutofillRow.removeAllViews()
        inlineAutofillScroll.scrollTo(0, 0)
        syncVisibility()
    }

    /** Single source of truth for strip visibility: Status > Active Autofill > Suggestions. */
    private fun syncVisibility() {
        val showStatus = statusActive
        val showAutofill = !showStatus && inlineAutofillActive && inlineAutofillRow.childCount > 0
        val showSuggestions = !showStatus && !showAutofill

        statusView.visibility = if (showStatus) View.VISIBLE else View.GONE
        inlineAutofillScroll.visibility = if (showAutofill) View.VISIBLE else View.GONE
        suggestionsGroup.visibility = if (showSuggestions) View.VISIBLE else View.GONE
    }

    private fun createChip(color: Int, bold: Boolean, slotIndex: Int): TextView = TextView(context).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(4), 0, dp(4), 0)
        background = rippleChipBackground()
        layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
            marginStart = dp(2)
            marginEnd = dp(2)
        }
        setOnClickListener {
            onHaptic(it)
            val clipText = if (slotIndex == 1) tag as? String else null
            if (clipText != null) tag = null
            onSlotClick(slotIndex, clipText)
        }
        setOnLongClickListener { onSlotLongClick(slotIndex) }
    }

    private fun rippleChipBackground(): Drawable {
        val rippleColor = ContextCompat.getColor(context, R.color.od_line)
        val mask = pillDrawable(Color.WHITE, dp(8).toFloat())
        return RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask)
    }

    private fun ripplePillDrawable(color: Int, radius: Float): Drawable {
        val rippleColor = ContextCompat.getColor(context, R.color.od_edge)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), pillDrawable(color, radius), null)
    }

    private fun pillDrawable(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    internal fun visibleChipsForTest(): List<String> =
        listOf(slotTyped, slotBest, slotSecond)
            .filter { it.visibility == View.VISIBLE && it.text.isNotBlank() }
            .map { it.text.toString() }

    internal fun tapSlotForTest(slotIndex: Int) {
        val target = when (slotIndex) {
            0 -> slotTyped
            1 -> slotBest
            2 -> slotSecond
            else -> return
        }
        if (target.visibility == View.VISIBLE && target.isEnabled) {
            target.performClick()
        }
    }

    companion object {
        internal const val AUTOFILL_LOG_TAG = "OpenDictateAutofill"
        private const val MAX_INLINE_SUGGESTIONS = 6
        internal const val FRESH_AUTOFILL_WINDOW_MS = 1_200L

        internal fun resolveInlineChipLayoutParams(
            existing: ViewGroup.LayoutParams?,
            fallbackHeightPx: Int,
            marginEndPx: Int
        ): LinearLayout.LayoutParams {
            val width = existing?.width?.takeIf { it > 0 } ?: ViewGroup.LayoutParams.WRAP_CONTENT
            val height = existing?.height?.takeIf { it > 0 } ?: fallbackHeightPx
            return LinearLayout.LayoutParams(width, height).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginEnd = marginEndPx
            }
        }

        internal fun computeInlineClipRect(
            childLeft: Int,
            childWidth: Int,
            childHeight: Int,
            scrollX: Int,
            viewportWidth: Int
        ): Rect? {
            if (childWidth <= 0 || childHeight <= 0 || viewportWidth <= 0) return null
            val clipLeft = (scrollX - childLeft).coerceIn(0, childWidth)
            val clipRight = (scrollX + viewportWidth - childLeft).coerceIn(clipLeft, childWidth)
            return if (clipLeft == 0 && clipRight == childWidth) {
                null
            } else {
                Rect(clipLeft, 0, clipRight, childHeight)
            }
        }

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

            val minSize = Size(dpPx(36), dpPx(36))
            val maxWidth = minOf(dpPx(260), maxOf(dpPx(180), dm.widthPixels - dpPx(112)))
            val maxSize = Size(maxWidth, dpPx(44))
            val spec = InlinePresentationSpec.Builder(minSize, maxSize)
                .setStyle(stylesBundle)
                .build()

            val builder = InlineSuggestionsRequest.Builder(List(MAX_INLINE_SUGGESTIONS) { spec })
                .setMaxSuggestionCount(MAX_INLINE_SUGGESTIONS)
                .setSupportedLocales(context.resources.configuration.locales)
                .setExtras(uiExtras)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val tooltipSpec = InlinePresentationSpec.Builder(
                    Size(dpPx(36), dpPx(36)),
                    Size(maxOf(maxWidth, dpPx(280)), dpPx(120))
                )
                    .setStyle(stylesBundle)
                    .build()
                builder.setInlineTooltipPresentationSpec(tooltipSpec)
            }
            return builder.build()
        }
    }
}
