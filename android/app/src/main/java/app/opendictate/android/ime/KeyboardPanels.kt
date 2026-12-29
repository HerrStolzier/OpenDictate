package app.opendictate.android.ime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import app.opendictate.android.R
import app.opendictate.android.core.LocalClipboardStore

/**
 * Secondary local RAM-only Clipboard drawer matched to the exact height of [KeyboardPlaneView]
 * so toggling panels never shifts the chat viewport.
 */
object KeyboardPanels {

    fun buildClipboardDrawer(
        context: Context,
        targetHeightPx: Int,
        items: List<LocalClipboardStore.ClipEntry>,
        onHaptic: (View) -> Unit,
        onClearAll: () -> Unit,
        onPaste: (String) -> Unit,
        onBackToKeyboard: () -> Unit
    ): View {
        val resolvedH = targetHeightPx.coerceAtLeast(dp(context, 210))
        val headerH = dp(context, 34)
        val bottomH = dp(context, 46)
        val listH = (resolvedH - headerH - bottomH - dp(context, 8)).coerceAtLeast(dp(context, 110))

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 8), dp(context, 4), dp(context, 8), dp(context, 4))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                resolvedH
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, headerH)
        }
        header.addView(
            TextView(context).apply {
                text = "Lokale Zwischenablage (löscht nach 60 Min.)"
                setTextColor(ContextCompat.getColor(context, R.color.od_ink_muted))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        header.addView(
            TextView(context).apply {
                text = "Leeren"
                isEnabled = items.isNotEmpty()
                alpha = if (items.isNotEmpty()) 1.0f else 0.4f
                setTextColor(ContextCompat.getColor(context, R.color.od_signal))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(context, 8), dp(context, 4), dp(context, 8), dp(context, 4))
                setOnClickListener {
                    if (items.isNotEmpty()) {
                        onHaptic(it)
                        onClearAll()
                    }
                }
            }
        )
        container.addView(header)

        val listLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (items.isEmpty()) {
            listLayout.addView(
                TextView(context).apply {
                    text = "Noch nichts kopiert. Kopierte Texte erscheinen hier rein lokal."
                    setTextColor(ContextCompat.getColor(context, R.color.od_ink_muted))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.CENTER
                    setPadding(dp(context, 12), dp(context, 36), dp(context, 12), dp(context, 36))
                }
            )
        } else {
            val surface = ContextCompat.getColor(context, R.color.od_surface)
            val ink = ContextCompat.getColor(context, R.color.od_ink)
            for (entry in items) {
                listLayout.addView(
                    TextView(context).apply {
                        text = entry.text.replace('\n', ' ').take(120)
                        setTextColor(ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        maxLines = 2
                        background = ripplePillDrawable(context, surface, dp(context, 8).toFloat())
                        setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(context, 6) }
                        setOnClickListener {
                            onHaptic(it)
                            onPaste(entry.text)
                        }
                    }
                )
            }
        }

        val scroller = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, listH)
            addView(listLayout)
        }
        container.addView(scroller)

        val bottom = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 4), 0, 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, bottomH)
        }
        bottom.addView(drawerActionKey(context, "Zurück zu ABC", true, 1f, onHaptic, onBackToKeyboard))
        container.addView(bottom)
        return container
    }

    internal fun drawerActionKey(
        context: Context,
        label: String,
        signalStyle: Boolean,
        weight: Float,
        onHaptic: (View) -> Unit,
        onClick: () -> Unit
    ): TextView {
        val bg = ContextCompat.getColor(context, if (signalStyle) R.color.od_signal else R.color.od_line)
        val fg = ContextCompat.getColor(context, if (signalStyle) R.color.od_on_signal else R.color.od_ink)
        return TextView(context).apply {
            text = label
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = ripplePillDrawable(context, bg, dp(context, 8).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                marginStart = dp(context, 3)
                marginEnd = dp(context, 3)
            }
            setOnClickListener {
                onHaptic(it)
                onClick()
            }
        }
    }

    internal fun pillDrawable(color: Int, radiusPx: Float, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(color)
            if (strokeColor != null) {
                setStroke(2, strokeColor)
            }
        }

    internal fun ripplePillDrawable(context: Context, color: Int, radiusPx: Float): RippleDrawable {
        val content = pillDrawable(color, radiusPx)
        val mask = pillDrawable(0xFFFFFFFF.toInt(), radiusPx)
        val rippleColor = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.od_ink_muted))
        return RippleDrawable(rippleColor, content, mask)
    }

    internal fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()
}
