package app.opendictate.android.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import app.opendictate.android.R
import app.opendictate.android.core.AdaptiveTouchModel
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.SwipeDecoder
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Hardware-accelerated single-Canvas QWERTZ / Symbols keyboard plane.
 *
 * Replaces 36+ nested Android View buttons with direct Canvas rendering and custom
 * multi-touch handling for sub-16ms zero-lag typing, two-thumb rollover, touch-gap
 * snapping, adaptive thumb offsets, hold-to-repeat + swipe-left Backspace, Spacebar
 * cursor slide, long-press digit/accent/punctuation popups, Swipe/Glide typing,
 * dynamic Enter labels, optional number row, and one-handed mode.
 */
class KeyboardPlaneView(context: Context) : View(context) {

    enum class ShiftVisual { OFF, ONCE, CAPS }

    enum class KeyKind {
        LETTER,
        NUMBER,
        PUNCTUATION,
        SHIFT,
        BACKSPACE,
        MODE_SWITCH,
        EMOJI,
        SPACE,
        ENTER,
        ONE_HAND_EXPAND,
        ONE_HAND_FLIP
    }

    data class KeyCell(
        val id: String,
        val kind: KeyKind,
        val baseLabel: String,
        val hintLabel: String? = null,
        val alternates: List<String> = emptyList(),
        val rect: RectF = RectF(),
        val gridRow: Int = -1,
        val gridCol: Double = -1.0
    )

    data class PopupState(
        val anchorX: Float,
        val anchorTopY: Float,
        val keyWidth: Float,
        val items: List<String>,
        val selectedIndex: Int,
        val isPreviewOnly: Boolean
    )

    interface Listener {
        fun onCharacter(text: String, keyChar: Char?, offsetDx: Float, offsetDy: Float)
        fun onPunctuation(mark: String)
        fun onSpace()
        fun onCursorMove(steps: Int)
        fun onBackspaceChar()
        fun onBackspaceWord()
        fun onShift()
        fun onModeSwitch()
        fun onEmojiTap()
        fun onEmojiLongPress()
        fun onEnter()
        fun onSwipeCompleted(points: List<SwipeDecoder.TracePoint>)
        fun onOneHandedChange(mode: KeyboardPreferences.OneHandedMode)
        fun onPopupStateChanged(popup: PopupState?)
    }

    var listener: Listener? = null
    var adaptiveTouch: AdaptiveTouchModel? = null
    var swipeTypingEnabled: Boolean = true

    var isSymbolsMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                cancelAllGestures()
                rebuildCells()
                requestLayout()
                invalidate()
            }
        }

    var shiftVisual: ShiftVisual = ShiftVisual.ONCE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var showNumberRow: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                cancelAllGestures()
                rebuildCells()
                requestLayout()
                invalidate()
            }
        }

    var heightScale: Float = 1.0f
        set(value) {
            if (field != value) {
                field = value
                rebuildCells()
                requestLayout()
                invalidate()
            }
        }

    var oneHandedMode: KeyboardPreferences.OneHandedMode = KeyboardPreferences.OneHandedMode.OFF
        set(value) {
            if (field != value) {
                field = value
                cancelAllGestures()
                rebuildCells()
                invalidate()
            }
        }

    var enterLabel: String = "↵"
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var spaceLabel: String = "Deutsch · OpenDictate"
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val handler = Handler(Looper.getMainLooper())
    private val cells = ArrayList<KeyCell>(52)
    private val pressedKeyIds = HashSet<String>(4)

    // Active pointer tracking for two-thumb rollover.
    private class ActiveTouch(
        val pointerId: Int,
        var cell: KeyCell,
        var downX: Float,
        var downY: Float,
        var lastX: Float,
        var lastY: Float,
        var movedCursor: Boolean = false,
        var swipeDeleteActive: Boolean = false,
        var longPressTriggered: Boolean = false,
        var popupItems: List<String> = emptyList(),
        var popupSelectedIndex: Int = 0,
        var isSwiping: Boolean = false,
        val swipePoints: MutableList<SwipeDecoder.TracePoint> = ArrayList(32),
        val swipeScreenPoints: MutableList<Pair<Float, Float>> = ArrayList(32),
        var swipePathLengthPx: Float = 0f,
        var committedEarly: Boolean = false
    )

    private val activeTouches = LinkedHashMap<Int, ActiveTouch>(4)
    private var activeSwipePointerId = MotionEvent.INVALID_POINTER_ID

    // Backspace hold-to-repeat state.
    private var backspaceHolding = false
    private var backspaceRepeatCount = 0
    private var backspacePointerId = MotionEvent.INVALID_POINTER_ID

    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            if (!backspaceHolding) return
            backspaceRepeatCount++
            if (backspaceRepeatCount > ACCEL_TO_WORD_AFTER) {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                listener?.onBackspaceWord()
                handler.postDelayed(this, BACKSPACE_WORD_INTERVAL_MS)
            } else {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                listener?.onBackspaceChar()
                handler.postDelayed(this, BACKSPACE_CHAR_INTERVAL_MS)
            }
        }
    }

    // Long-press popup timer for letters, punctuation, and emoji switch.
    private var pendingLongPressRunnable: Runnable? = null

    // Colors & Paints (pre-allocated — zero allocations in onDraw!).
    private val colorKey = ContextCompat.getColor(context, R.color.od_surface)
    private val colorKeyPressed = ContextCompat.getColor(context, R.color.od_line)
    private val colorAction = ContextCompat.getColor(context, R.color.od_line)
    private val colorSignal = ContextCompat.getColor(context, R.color.od_signal)
    private val colorInk = ContextCompat.getColor(context, R.color.od_ink)
    private val colorMuted = ContextCompat.getColor(context, R.color.od_ink_muted)
    private val colorOnSignal = ContextCompat.getColor(context, R.color.od_on_signal)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
    }
    private val boldTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        color = colorMuted
        textSize = sp(9.5f)
    }
    private val swipeTrailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorSignal
        alpha = 180
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(5f)
    }
    private val swipePath = Path()

    private val keyCornerRadius = dp(6f)
    private val rowGapPx = dp(5f)
    private val keyGapPx = dp(3.5f)
    private val sidePaddingPx = dp(3f)
    private val cursorStepPx = dp(14f)
    private val swipeDeleteStepPx = dp(28f)
    private val swipeStartThresholdPx = dp(18f)
    private val swipeSampleStepPx = dp(4f)

    // Exposed for instrumented E2E verification.
    fun currentCells(): List<KeyCell> = cells.toList()

    fun findCellById(id: String): KeyCell? = cells.firstOrNull { it.id == id }

    fun cancelAllGestures() {
        stopBackspaceRepeat()
        cancelPendingLongPress()
        activeSwipePointerId = MotionEvent.INVALID_POINTER_ID
        activeTouches.clear()
        pressedKeyIds.clear()
        listener?.onPopupStateChanged(null)
        invalidate()
    }

    fun refreshLayoutAfterConfigChange() {
        cancelAllGestures()
        rebuildCells()
        requestLayout()
        invalidate()
    }

    private fun baseRowHeightPx(): Float = dp(47f) * heightScale

    private fun numberRowHeightPx(): Float = dp(36f) * heightScale

    internal fun desiredHeightPx(): Int {
        val mainRows = 4
        val mainH = mainRows * baseRowHeightPx() + (mainRows - 1) * rowGapPx
        val numH = if (!isSymbolsMode && showNumberRow) numberRowHeightPx() + rowGapPx else 0f
        return (mainH + numH + dp(8f)).toInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = desiredHeightPx()
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildCells()
    }

    private fun rebuildCells() {
        cells.clear()
        val totalW = width.toFloat()
        if (totalW <= 0f) return

        val railWidth = if (oneHandedMode == KeyboardPreferences.OneHandedMode.OFF) 0f else totalW * 0.16f
        val leftX = when (oneHandedMode) {
            KeyboardPreferences.OneHandedMode.RIGHT -> railWidth + sidePaddingPx
            else -> sidePaddingPx
        }
        val usableW = totalW - railWidth - sidePaddingPx * 2f
        var y = dp(4f)

        // One-handed side rail controls (expand + flip left/right).
        if (oneHandedMode != KeyboardPreferences.OneHandedMode.OFF) {
            val railLeft = if (oneHandedMode == KeyboardPreferences.OneHandedMode.RIGHT) dp(4f) else totalW - railWidth + dp(4f)
            val railRight = if (oneHandedMode == KeyboardPreferences.OneHandedMode.RIGHT) railWidth - dp(4f) else totalW - dp(4f)
            val totalH = desiredHeightPx().toFloat()
            val btnH = dp(44f)
            val midY = totalH * 0.42f
            cells.add(
                KeyCell(
                    id = "onehand_expand",
                    kind = KeyKind.ONE_HAND_EXPAND,
                    baseLabel = "⤢",
                    rect = RectF(railLeft, midY - btnH - dp(6f), railRight, midY - dp(6f))
                )
            )
            cells.add(
                KeyCell(
                    id = "onehand_flip",
                    kind = KeyKind.ONE_HAND_FLIP,
                    baseLabel = if (oneHandedMode == KeyboardPreferences.OneHandedMode.RIGHT) "←" else "→",
                    rect = RectF(railLeft, midY + dp(6f), railRight, midY + btnH + dp(6f))
                )
            )
        }

        // Optional dedicated number row above QWERTZ.
        if (!isSymbolsMode && showNumberRow) {
            val numH = numberRowHeightPx()
            val digits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
            val cellW = (usableW - keyGapPx * (digits.size - 1)) / digits.size
            digits.forEachIndexed { idx, d ->
                val x = leftX + idx * (cellW + keyGapPx)
                cells.add(
                    KeyCell(
                        id = "num_$d",
                        kind = KeyKind.NUMBER,
                        baseLabel = d,
                        rect = RectF(x, y, x + cellW, y + numH)
                    )
                )
            }
            y += numH + rowGapPx
        }

        val rowH = baseRowHeightPx()
        val rows = if (isSymbolsMode) SYMBOL_ROWS else QWERTZ_ROWS

        // Rows 0, 1, 2
        rows.forEachIndexed { rowIdx, keys ->
            if (rowIdx < 2) {
                val cellW = (usableW - keyGapPx * (keys.size - 1)) / keys.size
                keys.forEachIndexed { colIdx, ch ->
                    val x = leftX + colIdx * (cellW + keyGapPx)
                    val hint = if (!isSymbolsMode && !showNumberRow && rowIdx == 0 && colIdx < 10) {
                        ((colIdx + 1) % 10).toString()
                    } else {
                        null
                    }
                    val alts = if (!isSymbolsMode) buildAlternates(ch, hint) else emptyList()
                    cells.add(
                        KeyCell(
                            id = "k_${rowIdx}_$ch",
                            kind = when {
                                !isSymbolsMode -> KeyKind.LETTER
                                ch.length == 1 && ch[0].isDigit() -> KeyKind.NUMBER
                                else -> KeyKind.PUNCTUATION
                            },
                            baseLabel = ch,
                            hintLabel = hint,
                            alternates = alts,
                            rect = RectF(x, y, x + cellW, y + rowH),
                            gridRow = if (isSymbolsMode) -1 else rowIdx,
                            gridCol = if (isSymbolsMode) -1.0 else colIdx.toDouble()
                        )
                    )
                }
            } else {
                // Row 2: Shift + letters + Backspace.
                val shiftWeight = 1.45f
                val backWeight = 1.45f
                val totalWeight = shiftWeight + keys.size.toFloat() + backWeight
                val totalGaps = keyGapPx * (keys.size + 1)
                val unitW = (usableW - totalGaps) / totalWeight
                var x = leftX

                val shiftW = unitW * shiftWeight
                cells.add(
                    KeyCell(
                        id = "action_shift",
                        kind = KeyKind.SHIFT,
                        baseLabel = if (isSymbolsMode) "ABC" else "⇧",
                        rect = RectF(x, y, x + shiftW, y + rowH)
                    )
                )
                x += shiftW + keyGapPx

                keys.forEachIndexed { colIdx, ch ->
                    val alts = if (!isSymbolsMode) buildAlternates(ch, null) else emptyList()
                    cells.add(
                        KeyCell(
                            id = "k_2_$ch",
                            kind = if (isSymbolsMode) KeyKind.PUNCTUATION else KeyKind.LETTER,
                            baseLabel = ch,
                            alternates = alts,
                            rect = RectF(x, y, x + unitW, y + rowH),
                            gridRow = if (isSymbolsMode) -1 else 2,
                            gridCol = if (isSymbolsMode) -1.0 else colIdx + 1.5
                        )
                    )
                    x += unitW + keyGapPx
                }

                val backW = unitW * backWeight
                cells.add(
                    KeyCell(
                        id = "action_backspace",
                        kind = KeyKind.BACKSPACE,
                        baseLabel = "⌫",
                        rect = RectF(x, y, x + backW, y + rowH)
                    )
                )
            }
            y += rowH + rowGapPx
        }

        // Row 3 (bottom row): 123/ABC, Emoji, ".", Space, ",", Enter.
        val bottomSpecs = listOf(
            Triple("action_mode", KeyKind.MODE_SWITCH, 1.35f),
            Triple("action_emoji", KeyKind.EMOJI, 1.0f),
            Triple("punct_dot", KeyKind.PUNCTUATION, 0.9f),
            Triple("action_space", KeyKind.SPACE, 4.25f),
            Triple("punct_comma", KeyKind.PUNCTUATION, 0.9f),
            Triple("action_enter", KeyKind.ENTER, 1.6f)
        )
        val totalBottomWeight = bottomSpecs.sumOf { it.third.toDouble() }.toFloat()
        val unitBottomW = (usableW - keyGapPx * (bottomSpecs.size - 1)) / totalBottomWeight
        var bx = leftX
        for ((id, kind, weight) in bottomSpecs) {
            val w = unitBottomW * weight
            val label = when (kind) {
                KeyKind.MODE_SWITCH -> if (isSymbolsMode) "ABC" else "123"
                KeyKind.EMOJI -> "😊"
                KeyKind.SPACE -> spaceLabel
                KeyKind.ENTER -> enterLabel
                KeyKind.PUNCTUATION -> if (id == "punct_dot") "." else ","
                else -> ""
            }
            val alts = when (id) {
                "punct_dot" -> listOf("?", "!", ",", ":", ";", "-", "(", ")", "\"")
                "punct_comma" -> listOf(";", ":", "–", "/", "@")
                else -> emptyList()
            }
            val hint = if (id == "punct_dot") "?" else null
            cells.add(
                KeyCell(
                    id = id,
                    kind = kind,
                    baseLabel = label,
                    hintLabel = hint,
                    alternates = alts,
                    rect = RectF(bx, y, bx + w, y + rowH)
                )
            )
            bx += w + keyGapPx
        }
    }

    private fun buildAlternates(ch: String, hintDigit: String?): List<String> {
        val out = ArrayList<String>(6)
        if (hintDigit != null) out.add(hintDigit)
        ACCENTS[ch]?.let { out.addAll(it) }
        return out
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (cell in cells) {
            val pressed = pressedKeyIds.contains(cell.id)
            val isAction = cell.kind in ACTION_KINDS
            val isSignal = (cell.kind == KeyKind.ENTER) ||
                (cell.kind == KeyKind.SHIFT && !isSymbolsMode && shiftVisual != ShiftVisual.OFF)

            bgPaint.color = when {
                isSignal -> colorSignal
                pressed -> colorKeyPressed
                isAction -> colorAction
                else -> colorKey
            }
            canvas.drawRoundRect(cell.rect, keyCornerRadius, keyCornerRadius, bgPaint)

            val displayText = displayLabelFor(cell)
            val paint = if (isAction || isSignal) boldTextPaint else textPaint
            paint.color = when {
                isSignal -> colorOnSignal
                cell.kind == KeyKind.SPACE -> colorMuted
                else -> colorInk
            }
            paint.textSize = when (cell.kind) {
                KeyKind.SPACE -> sp(12f)
                KeyKind.ENTER -> if (displayText.length > 2) sp(13f) else sp(17f)
                KeyKind.NUMBER -> sp(15.5f)
                KeyKind.MODE_SWITCH, KeyKind.ONE_HAND_EXPAND, KeyKind.ONE_HAND_FLIP -> sp(14f)
                KeyKind.SHIFT, KeyKind.BACKSPACE -> sp(17f)
                KeyKind.EMOJI -> sp(17.5f)
                else -> sp(19f)
            }

            val cx = cell.rect.centerX()
            val cy = cell.rect.centerY() - (paint.descent() + paint.ascent()) * 0.5f
            canvas.drawText(displayText, cx, cy, paint)

            // Subtle top-right hint digit / punctuation mark on primary keys.
            if (cell.hintLabel != null && !pressed) {
                canvas.drawText(
                    cell.hintLabel,
                    cell.rect.right - dp(4f),
                    cell.rect.top + dp(11.5f),
                    hintPaint
                )
            }
        }

        // Draw active swipe/glide typing trail when gliding across letters.
        val swipingTouch = activeTouches.values.firstOrNull { it.isSwiping && it.swipeScreenPoints.size >= 2 }
        if (swipingTouch != null) {
            swipePath.reset()
            val pts = swipingTouch.swipeScreenPoints
            swipePath.moveTo(pts[0].first, pts[0].second)
            for (i in 1 until pts.size) {
                swipePath.lineTo(pts[i].first, pts[i].second)
            }
            canvas.drawPath(swipePath, swipeTrailPaint)
        }
    }

    private fun displayLabelFor(cell: KeyCell): String = when (cell.kind) {
        KeyKind.LETTER -> {
            if (shiftVisual != ShiftVisual.OFF && cell.baseLabel != "ß") {
                cell.baseLabel.uppercase()
            } else {
                cell.baseLabel
            }
        }
        KeyKind.SHIFT -> if (isSymbolsMode) "ABC" else if (shiftVisual == ShiftVisual.CAPS) "⇪" else "⇧"
        KeyKind.ENTER -> enterLabel
        KeyKind.SPACE -> spaceLabel
        else -> cell.baseLabel
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val actionIndex = event.actionIndex
        val pointerId = event.getPointerId(actionIndex)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(actionIndex)
                val y = event.getY(actionIndex)
                handlePointerDown(pointerId, x, y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val pid = event.getPointerId(i)
                    handlePointerMove(pid, event.getX(i), event.getY(i))
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                handlePointerUp(pointerId, event.getX(actionIndex), event.getY(actionIndex))
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelAllGestures()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handlePointerDown(pointerId: Int, x: Float, y: Float) {
        val cell = findNearestCell(x, y) ?: return

        // Two-thumb rollover: if another finger is still holding a letter/number key (not swiping
        // or in a long-press popup), commit that earlier key immediately so fast typing never lags or swaps!
        for (existing in activeTouches.values) {
            if (!existing.committedEarly &&
                !existing.isSwiping &&
                !existing.longPressTriggered &&
                existing.cell.kind in ROLLOVER_KINDS
            ) {
                commitCellTap(existing.cell, existing.downX, existing.downY)
                existing.committedEarly = true
                pressedKeyIds.remove(existing.cell.id)
            }
        }

        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        cancelPendingLongPress()

        val touch = ActiveTouch(
            pointerId = pointerId,
            cell = cell,
            downX = x,
            downY = y,
            lastX = x,
            lastY = y
        )
        activeTouches[pointerId] = touch
        pressedKeyIds.add(cell.id)

        when (cell.kind) {
            KeyKind.BACKSPACE -> {
                // Immediate delete on down + start hold-to-repeat timer.
                listener?.onBackspaceChar()
                startBackspaceRepeat(pointerId)
            }
            KeyKind.LETTER -> {
                if (!isSymbolsMode && swipeTypingEnabled) {
                    toGridPoint(x, y)?.let { touch.swipePoints.add(it) }
                    touch.swipeScreenPoints.add(x to y)
                }
                showPreviewPopup(cell)
                if (cell.alternates.isNotEmpty()) {
                    scheduleLongPress(pointerId, cell)
                }
            }
            KeyKind.NUMBER, KeyKind.PUNCTUATION -> {
                showPreviewPopup(cell)
                if (cell.alternates.isNotEmpty()) {
                    scheduleLongPress(pointerId, cell)
                }
            }
            KeyKind.EMOJI -> {
                scheduleEmojiLongPress(pointerId)
            }
            else -> Unit
        }
        invalidate()
    }

    private fun handlePointerMove(pointerId: Int, x: Float, y: Float) {
        val touch = activeTouches[pointerId] ?: return
        if (touch.committedEarly) return

        // 1. Long-press popup active -> slide horizontally to pick alternate.
        if (touch.longPressTriggered && touch.popupItems.isNotEmpty()) {
            val cellWidth = dp(36f)
            val totalPopupW = cellWidth * touch.popupItems.size
            val leftEdge = (touch.cell.rect.centerX() - totalPopupW * 0.5f)
                .coerceIn(dp(6f), (width - totalPopupW - dp(6f)).coerceAtLeast(dp(6f)))
            val idx = ((x - leftEdge) / cellWidth).toInt().coerceIn(0, touch.popupItems.lastIndex)
            if (idx != touch.popupSelectedIndex) {
                touch.popupSelectedIndex = idx
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                emitPopup(touch)
            }
            return
        }

        // 2. Backspace swipe-left to delete whole words.
        if (touch.cell.kind == KeyKind.BACKSPACE) {
            val totalDx = x - touch.downX
            if (!touch.swipeDeleteActive && totalDx <= -swipeDeleteStepPx * 0.7f) {
                touch.swipeDeleteActive = true
                stopBackspaceRepeat()
                touch.lastX = x
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                listener?.onBackspaceWord()
                return
            }
            if (touch.swipeDeleteActive) {
                val dx = touch.lastX - x
                if (dx >= swipeDeleteStepPx) {
                    val words = (dx / swipeDeleteStepPx).toInt()
                    repeat(words) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        listener?.onBackspaceWord()
                    }
                    touch.lastX = x
                }
            }
            return
        }

        // 3. Spacebar cursor slide.
        if (touch.cell.kind == KeyKind.SPACE) {
            val dx = x - touch.lastX
            if (abs(dx) >= cursorStepPx) {
                val steps = (dx / cursorStepPx).toInt()
                if (steps != 0) {
                    touch.movedCursor = true
                    listener?.onCursorMove(steps)
                    touch.lastX += steps * cursorStepPx
                }
            }
            return
        }

        // 4. Swipe / Glide typing across letter keys.
        // Record trace points continuously from ACTION_DOWN so the start curve is never lost,
        // and keep tracking the active swipe pointer even if another finger brushes the screen.
        if (!isSymbolsMode && swipeTypingEnabled && touch.cell.kind == KeyKind.LETTER) {
            val canStartSwipe = activeSwipePointerId == MotionEvent.INVALID_POINTER_ID && activeTouches.size == 1
            val distFromDown = hypot((x - touch.downX).toDouble(), (y - touch.downY).toDouble())
            val stepFromLast = hypot((x - touch.lastX).toDouble(), (y - touch.lastY).toDouble())

            if (stepFromLast >= swipeSampleStepPx) {
                toGridPoint(x, y)?.let { touch.swipePoints.add(it) }
                touch.swipeScreenPoints.add(x to y)
                touch.swipePathLengthPx += stepFromLast.toFloat()
                touch.lastX = x
                touch.lastY = y
            }

            if (!touch.isSwiping && canStartSwipe && distFromDown >= swipeStartThresholdPx) {
                val overCell = findNearestCell(x, y)
                val crossedKey = overCell != null && overCell.kind == KeyKind.LETTER && overCell.id != touch.cell.id
                if (crossedKey || distFromDown >= swipeStartThresholdPx * 1.5) {
                    touch.isSwiping = true
                    activeSwipePointerId = pointerId
                    cancelPendingLongPress()
                    listener?.onPopupStateChanged(null)
                    invalidate()
                }
            } else if (touch.isSwiping && pointerId == activeSwipePointerId) {
                invalidate()
                return
            }
        }

        // If finger drifted slightly off key without swiping, cancel pending long-press.
        val drift = hypot((x - touch.downX).toDouble(), (y - touch.downY).toDouble())
        if (drift > dp(16f)) {
            cancelPendingLongPress()
        }
    }

    private fun handlePointerUp(pointerId: Int, x: Float, y: Float) {
        val touch = activeTouches.remove(pointerId) ?: return
        pressedKeyIds.remove(touch.cell.id)
        cancelPendingLongPress()

        if (pointerId == backspacePointerId) {
            stopBackspaceRepeat()
        }
        if (pointerId == activeSwipePointerId) {
            activeSwipePointerId = MotionEvent.INVALID_POINTER_ID
        }

        if (activeTouches.isEmpty()) {
            listener?.onPopupStateChanged(null)
        }

        if (touch.committedEarly) {
            invalidate()
            return
        }

        // Long-press popup pick.
        if (touch.longPressTriggered) {
            if (touch.popupItems.isNotEmpty()) {
                val chosen = touch.popupItems[touch.popupSelectedIndex.coerceIn(0, touch.popupItems.lastIndex)]
                val mapped = if (touch.cell.kind == KeyKind.LETTER &&
                    shiftVisual != ShiftVisual.OFF &&
                    chosen.length == 1 &&
                    chosen[0].isLetter() &&
                    chosen != "ß"
                ) {
                    chosen.uppercase()
                } else {
                    chosen
                }
                if (touch.cell.kind == KeyKind.PUNCTUATION) {
                    listener?.onPunctuation(mapped)
                } else {
                    listener?.onCharacter(mapped, null, 0f, 0f)
                }
            }
            invalidate()
            return
        }

        // Swipe typing completion: use accumulated path length (supports same-start/end words like
        // "eine", "ende", "test", "text"), never silently dropping valid short swipes!
        if (touch.isSwiping) {
            val finalStep = hypot((x - touch.lastX).toDouble(), (y - touch.lastY).toDouble()).toFloat()
            touch.swipePathLengthPx += finalStep
            toGridPoint(x, y)?.let { endPt ->
                if (touch.swipePoints.isEmpty() || touch.swipePoints.last() != endPt) {
                    touch.swipePoints.add(endPt)
                }
            }
            if (touch.swipePoints.size >= 2 && touch.swipePathLengthPx >= swipeStartThresholdPx) {
                listener?.onSwipeCompleted(touch.swipePoints.toList())
                invalidate()
                return
            }
        }

        // Backspace already deleted on down / repeat / swipe.
        if (touch.cell.kind == KeyKind.BACKSPACE) {
            invalidate()
            return
        }

        // Spacebar tap vs cursor slide.
        if (touch.cell.kind == KeyKind.SPACE) {
            if (!touch.movedCursor) {
                listener?.onSpace()
            }
            invalidate()
            return
        }

        commitCellTap(touch.cell, touch.downX, touch.downY)
        invalidate()
    }

    private fun commitCellTap(cell: KeyCell, tapX: Float, tapY: Float) {
        when (cell.kind) {
            KeyKind.LETTER -> {
                val ch = displayLabelFor(cell)
                val dx = if (cell.rect.width() > 0f) (tapX - cell.rect.centerX()) / cell.rect.width() else 0f
                val dy = if (cell.rect.height() > 0f) (tapY - cell.rect.centerY()) / cell.rect.height() else 0f
                listener?.onCharacter(ch, cell.baseLabel.firstOrNull(), dx, dy)
            }
            KeyKind.NUMBER -> listener?.onCharacter(cell.baseLabel, null, 0f, 0f)
            KeyKind.PUNCTUATION -> listener?.onPunctuation(cell.baseLabel)
            KeyKind.SHIFT -> listener?.onShift()
            KeyKind.MODE_SWITCH -> listener?.onModeSwitch()
            KeyKind.EMOJI -> listener?.onEmojiTap()
            KeyKind.ENTER -> listener?.onEnter()
            KeyKind.ONE_HAND_EXPAND -> listener?.onOneHandedChange(KeyboardPreferences.OneHandedMode.OFF)
            KeyKind.ONE_HAND_FLIP -> {
                val next = if (oneHandedMode == KeyboardPreferences.OneHandedMode.RIGHT) {
                    KeyboardPreferences.OneHandedMode.LEFT
                } else {
                    KeyboardPreferences.OneHandedMode.RIGHT
                }
                listener?.onOneHandedChange(next)
            }
            else -> Unit
        }
    }

    /**
     * Finds the key hit by `(x, y)` with touch-gap snapping and optional learned adaptive
     * thumb-offset adjustments for letter keys.
     */
    fun findNearestCell(x: Float, y: Float): KeyCell? {
        if (cells.isEmpty()) return null
        // Check action/rail/non-letter exact hits first so Space/Enter/Backspace never accidentally snap to letters.
        for (cell in cells) {
            if (cell.kind != KeyKind.LETTER && cell.rect.contains(x, y)) {
                return cell
            }
        }

        val adaptive = adaptiveTouch
        var bestCell: KeyCell? = null
        var bestDist = Float.MAX_VALUE
        for (cell in cells) {
            val bias = if (adaptive != null && cell.kind == KeyKind.LETTER && cell.baseLabel.length == 1) {
                adaptive.biasFor(cell.baseLabel[0])
            } else {
                0f to 0f
            }
            val adjCx = cell.rect.centerX() + bias.first * cell.rect.width()
            val adjCy = cell.rect.centerY() + bias.second * cell.rect.height()
            val clampedX = x.coerceIn(cell.rect.left, cell.rect.right)
            val clampedY = y.coerceIn(cell.rect.top, cell.rect.bottom)
            val edgeDist = hypot((x - clampedX).toDouble(), (y - clampedY).toDouble()).toFloat()
            val centerDist = hypot((x - adjCx).toDouble(), (y - adjCy).toDouble()).toFloat()
            // Strongly prefer containment / minimal gap distance, with subtle adaptive center bias.
            val score = edgeDist * 4.0f + centerDist * 0.35f
            if (score < bestDist) {
                bestDist = score
                bestCell = cell
            }
        }
        return bestCell
    }

    private fun toGridPoint(x: Float, y: Float): SwipeDecoder.TracePoint? {
        val row0First = cells.firstOrNull { it.gridRow == 0 } ?: return null
        val row0Last = cells.lastOrNull { it.gridRow == 0 } ?: return null
        val rowStep = (baseRowHeightPx() + rowGapPx).coerceAtLeast(1f)
        val rawRow = ((y - row0First.rect.centerY()) / rowStep).toDouble().coerceIn(-0.4, 2.4)

        // Use Row 2's actual letter span when the finger is on Row 2 so y..ß align exactly to 1.5..8.5.
        val rawCol = if (rawRow >= 1.5) {
            val row2First = cells.firstOrNull { it.gridRow == 2 }
            val row2Last = cells.lastOrNull { it.gridRow == 2 }
            if (row2First != null && row2Last != null) {
                val span2 = (row2Last.rect.centerX() - row2First.rect.centerX()).coerceAtLeast(1f)
                1.5 + ((x - row2First.rect.centerX()) / span2) * 7.0
            } else {
                val span0 = (row0Last.rect.centerX() - row0First.rect.centerX()).coerceAtLeast(1f)
                ((x - row0First.rect.centerX()) / span0) * 10.0
            }
        } else {
            val span0 = (row0Last.rect.centerX() - row0First.rect.centerX()).coerceAtLeast(1f)
            ((x - row0First.rect.centerX()) / span0) * 10.0
        }
        return SwipeDecoder.TracePoint(rawCol.coerceIn(-0.5, 10.5), rawRow)
    }

    private fun showPreviewPopup(cell: KeyCell) {
        val label = displayLabelFor(cell)
        listener?.onPopupStateChanged(
            PopupState(
                anchorX = cell.rect.centerX(),
                anchorTopY = cell.rect.top,
                keyWidth = cell.rect.width(),
                items = listOf(label),
                selectedIndex = 0,
                isPreviewOnly = true
            )
        )
    }

    private fun emitPopup(touch: ActiveTouch) {
        listener?.onPopupStateChanged(
            PopupState(
                anchorX = touch.cell.rect.centerX(),
                anchorTopY = touch.cell.rect.top,
                keyWidth = touch.cell.rect.width(),
                items = touch.popupItems,
                selectedIndex = touch.popupSelectedIndex,
                isPreviewOnly = false
            )
        )
    }

    private fun scheduleLongPress(pointerId: Int, cell: KeyCell) {
        val runnable = Runnable {
            val touch = activeTouches[pointerId] ?: return@Runnable
            if (touch.isSwiping || touch.committedEarly) return@Runnable
            touch.longPressTriggered = true
            touch.popupItems = cell.alternates
            touch.popupSelectedIndex = 0
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            emitPopup(touch)
        }
        pendingLongPressRunnable = runnable
        handler.postDelayed(runnable, LONG_PRESS_MS)
    }

    private fun scheduleEmojiLongPress(pointerId: Int) {
        val runnable = Runnable {
            val touch = activeTouches[pointerId] ?: return@Runnable
            touch.longPressTriggered = true
            touch.popupItems = emptyList()
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            listener?.onEmojiLongPress()
        }
        pendingLongPressRunnable = runnable
        handler.postDelayed(runnable, LONG_PRESS_MS)
    }

    private fun cancelPendingLongPress() {
        pendingLongPressRunnable?.let { handler.removeCallbacks(it) }
        pendingLongPressRunnable = null
    }

    private fun startBackspaceRepeat(pointerId: Int) {
        stopBackspaceRepeat()
        backspaceHolding = true
        backspaceRepeatCount = 0
        backspacePointerId = pointerId
        handler.postDelayed(backspaceRepeatRunnable, BACKSPACE_INITIAL_DELAY_MS)
    }

    private fun stopBackspaceRepeat() {
        backspaceHolding = false
        backspacePointerId = MotionEvent.INVALID_POINTER_ID
        handler.removeCallbacks(backspaceRepeatRunnable)
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    companion object {
        private const val LONG_PRESS_MS = 360L
        private const val BACKSPACE_INITIAL_DELAY_MS = 360L
        private const val BACKSPACE_CHAR_INTERVAL_MS = 65L
        private const val BACKSPACE_WORD_INTERVAL_MS = 130L
        private const val ACCEL_TO_WORD_AFTER = 10

        private val ACTION_KINDS = setOf(
            KeyKind.SHIFT,
            KeyKind.BACKSPACE,
            KeyKind.MODE_SWITCH,
            KeyKind.EMOJI,
            KeyKind.ENTER,
            KeyKind.ONE_HAND_EXPAND,
            KeyKind.ONE_HAND_FLIP
        )

        private val ROLLOVER_KINDS = setOf(
            KeyKind.LETTER,
            KeyKind.NUMBER
        )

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

        private val ACCENTS: Map<String, List<String>> = mapOf(
            "a" to listOf("ä", "á", "à", "â", "ã"),
            "e" to listOf("é", "è", "ê", "ë", "€"),
            "i" to listOf("í", "ì", "î", "ï"),
            "o" to listOf("ö", "ó", "ò", "ô", "õ"),
            "u" to listOf("ü", "ú", "ù", "û"),
            "s" to listOf("ß", "š", "$"),
            "c" to listOf("ç", "č", "ć"),
            "n" to listOf("ñ", "ń"),
            "z" to listOf("ž", "ź"),
            "y" to listOf("ý", "ÿ")
        )
    }
}

/**
 * Lightweight transparent overlay drawn directly on top of the keyboard FrameLayout so
 * key preview bubbles and long-press alternate strips float seamlessly above the top row
 * without any WindowManager / PopupWindow latency.
 */
class KeyPopupOverlayView(context: Context) : View(context) {

    var planeTopOffsetY: Float = 0f

    var popupState: KeyboardPlaneView.PopupState? = null
        set(value) {
            field = value
            invalidate()
        }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.od_surface)
        setShadowLayer(dp(4f), 0f, dp(2f), 0x55000000)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.od_line)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.od_signal)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        textSize = sp(22f)
    }
    private val inkColor = ContextCompat.getColor(context, R.color.od_ink)
    private val onSignalColor = ContextCompat.getColor(context, R.color.od_on_signal)
    private val boxRect = RectF()
    private val cellRect = RectF()

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        val state = popupState ?: return
        if (state.items.isEmpty()) return

        val itemW = if (state.isPreviewOnly) {
            (state.keyWidth * 1.32f).coerceAtLeast(dp(42f))
        } else {
            dp(38f)
        }
        val boxH = if (state.isPreviewOnly) dp(50f) else dp(44f)
        val boxW = itemW * state.items.size + dp(8f)
        val left = (state.anchorX - boxW * 0.5f)
            .coerceIn(dp(4f), (width - boxW - dp(4f)).coerceAtLeast(dp(4f)))
        val bottom = (planeTopOffsetY + state.anchorTopY - dp(6f)).coerceAtLeast(boxH + dp(2f))
        val top = bottom - boxH

        boxRect.set(left, top, left + boxW, bottom)
        val radius = dp(10f)
        canvas.drawRoundRect(boxRect, radius, radius, bgPaint)
        canvas.drawRoundRect(boxRect, radius, radius, borderPaint)

        textPaint.textSize = if (state.isPreviewOnly) sp(24f) else sp(19f)
        state.items.forEachIndexed { idx, item ->
            val cxLeft = left + dp(4f) + idx * itemW
            cellRect.set(cxLeft, top + dp(4f), cxLeft + itemW, bottom - dp(4f))
            val isSelected = !state.isPreviewOnly && idx == state.selectedIndex
            if (isSelected) {
                canvas.drawRoundRect(cellRect, dp(7f), dp(7f), selectedPaint)
            }
            textPaint.color = if (isSelected) onSignalColor else inkColor
            val cy = cellRect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(item, cellRect.centerX(), cy, textPaint)
        }
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
}

/**
 * Root container for the IME input view that strictly derives its measured height from
 * its first child (the keyboard column) and sizes the floating popup overlay to match it.
 * Prevents `FrameLayout` from expanding `MATCH_PARENT` overlay children to full screen height
 * inside Android's `InputMethodService` window.
 */
class KeyboardRootFrame(context: Context) : android.widget.FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (childCount == 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val content = getChildAt(0)
        val specW = MeasureSpec.getSize(widthMeasureSpec)
        val maxDisplayW = visibleDisplayWidthPx()
        val targetW = when {
            specW <= 0 -> maxDisplayW
            maxDisplayW > 0 -> min(specW, maxDisplayW)
            else -> specW
        }
        val wSpec = MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY)
        val hSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        content.measure(wSpec, hSpec)
        val contentW = content.measuredWidth
        val contentH = content.measuredHeight

        val exactW = MeasureSpec.makeMeasureSpec(contentW, MeasureSpec.EXACTLY)
        val exactH = MeasureSpec.makeMeasureSpec(contentH, MeasureSpec.EXACTLY)
        for (i in 1 until childCount) {
            getChildAt(i).measure(exactW, exactH)
        }
        setMeasuredDimension(contentW, contentH)
    }

    private fun visibleDisplayWidthPx(): Int {
        val metricsW = resources.displayMetrics.widthPixels
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = context.getSystemService(WindowManager::class.java)
            val boundsW = runCatching { wm?.currentWindowMetrics?.bounds?.width() ?: 0 }.getOrDefault(0)
            if (boundsW > 0 && metricsW > 0) return min(boundsW, metricsW)
            if (boundsW > 0) return boundsW
        }
        return metricsW
    }
}
