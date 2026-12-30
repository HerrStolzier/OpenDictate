package app.opendictate.android.ime

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import app.opendictate.android.R
import app.opendictate.android.core.EmojiCatalog
import app.opendictate.android.core.LocalClipboardStore

/**
 * Modular builder for secondary IME panels (Emoji picker with German/English search
 * and local RAM-only Clipboard drawer), keeping `OpenDictateImeService` lean and readable.
 */
object KeyboardPanels {
    private const val EMOJI_COLUMNS = 8

    fun buildEmojiDrawer(
        context: Context,
        keyboardPlane: KeyboardPlaneView,
        emojiCategories: List<List<String>>,
        emojiRecents: List<String>,
        selectedTab: Int,
        searchActive: Boolean,
        searchQuery: String,
        enterLabel: String,
        onHaptic: (View) -> Unit,
        onToggleSearch: () -> Unit,
        onClearSearch: () -> Unit,
        onPickEmoji: (String) -> Unit,
        onSelectTab: (Int) -> Unit,
        onBackToKeyboard: () -> Unit,
        onSpace: () -> Unit,
        onBackspace: () -> Unit,
        onEnter: () -> Unit
    ): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 6), dp(context, 4), dp(context, 6), dp(context, 2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 36)
            )
        }
        val searchDisplay = TextView(context).apply {
            text = when {
                searchQuery.isNotEmpty() -> "🔍 $searchQuery"
                searchActive -> "🔍 Tippe Stichwort (z. B. feuer, danke, kaffee) …"
                else -> "🔍 Emoji suchen (z. B. feuer, herz, kaffee)"
            }
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (searchQuery.isNotEmpty()) R.color.od_ink else R.color.od_ink_muted
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 10), 0, dp(context, 10), 0)
            background = pillDrawable(ContextCompat.getColor(context, R.color.od_surface), dp(context, 8).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener { onToggleSearch() }
        }
        searchRow.addView(searchDisplay)

        if (searchQuery.isNotEmpty()) {
            searchRow.addView(
                TextView(context).apply {
                    text = "✕"
                    setTextColor(ContextCompat.getColor(context, R.color.od_ink))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(context, 34), LinearLayout.LayoutParams.MATCH_PARENT)
                    setOnClickListener { onClearSearch() }
                }
            )
        }
        container.addView(searchRow)

        val emojis = when {
            searchQuery.isNotEmpty() -> EmojiCatalog.search(searchQuery, limit = 32)
            selectedTab == 0 -> emojiRecents
            else -> emojiCategories.getOrElse(selectedTab - 1) { emptyList() }
        }

        // Inline search mode: compact emoji strip + full QWERTZ keyboard directly underneath.
        if (searchActive) {
            val resultStrip = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 42))
            }
            val resultRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 6), 0, dp(context, 6), 0)
            }
            val list = if (emojis.isEmpty()) listOf("😀", "😂", "❤️", "👍", "🔥", "🙏", "🎉", "☕️") else emojis
            for (emoji in list) {
                resultRow.addView(
                    TextView(context).apply {
                        text = emoji
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                        gravity = Gravity.CENTER
                        layoutParams = LinearLayout.LayoutParams(dp(context, 44), dp(context, 40))
                        setOnClickListener {
                            onHaptic(it)
                            onPickEmoji(emoji)
                        }
                    }
                )
            }
            resultStrip.addView(resultRow)
            container.addView(resultStrip)
            (keyboardPlane.parent as? ViewGroup)?.removeView(keyboardPlane)
            container.addView(keyboardPlane)
            return container
        }

        val gridContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        if (emojis.isEmpty()) {
            gridContent.addView(
                TextView(context).apply {
                    text = "Noch keine Emojis verwendet — wähle unten eine Kategorie."
                    setTextColor(ContextCompat.getColor(context, R.color.od_ink_muted))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.CENTER
                    setPadding(dp(context, 12), dp(context, 36), dp(context, 12), dp(context, 12))
                }
            )
        } else {
            for (chunk in emojis.chunked(EMOJI_COLUMNS)) {
                val rowLayout = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 40))
                }
                for (emoji in chunk) {
                    rowLayout.addView(
                        TextView(context).apply {
                            text = emoji
                            contentDescription = emoji
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
                            gravity = Gravity.CENTER
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                            setOnClickListener {
                                onHaptic(it)
                                onPickEmoji(emoji)
                            }
                        }
                    )
                }
                repeat(EMOJI_COLUMNS - chunk.size) {
                    rowLayout.addView(
                        View(context).apply {
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                        }
                    )
                }
                gridContent.addView(rowLayout)
            }
        }

        val scroller = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 120))
            addView(gridContent)
        }
        container.addView(scroller)

        val tabBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 32))
        }
        val activeBg = ContextCompat.getColor(context, R.color.od_signal)
        EmojiCatalog.TAB_ICONS.forEachIndexed { idx, icon ->
            tabBar.addView(
                TextView(context).apply {
                    text = icon
                    contentDescription = EmojiCatalog.TAB_LABELS_DE[idx]
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    gravity = Gravity.CENTER
                    background = if (idx == selectedTab) pillDrawable(activeBg, dp(context, 6).toFloat()) else null
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    setOnClickListener {
                        if (selectedTab != idx) onSelectTab(idx)
                    }
                }
            )
        }
        container.addView(tabBar)

        val bottom = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 50))
        }
        bottom.addView(drawerActionKey(context, "ABC", false, 1.5f, onHaptic, onBackToKeyboard))
        bottom.addView(drawerActionKey(context, "Leerzeichen", false, 4.2f, onHaptic, onSpace))
        bottom.addView(drawerActionKey(context, "⌫", false, 1.5f, onHaptic, onBackspace))
        bottom.addView(drawerActionKey(context, enterLabel, true, 1.6f, onHaptic, onEnter))
        container.addView(bottom)
        return container
    }

    fun buildClipboardDrawer(
        context: Context,
        items: List<LocalClipboardStore.ClipEntry>,
        onHaptic: (View) -> Unit,
        onClearAll: () -> Unit,
        onPaste: (String) -> Unit,
        onBackToKeyboard: () -> Unit
    ): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 8), dp(context, 4), dp(context, 8), dp(context, 4))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 34))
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
                    setPadding(dp(context, 12), dp(context, 42), dp(context, 12), dp(context, 42))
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
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 148))
            addView(listLayout)
        }
        container.addView(scroller)

        val bottom = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 4), 0, dp(context, 4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 48))
        }
        bottom.addView(drawerActionKey(context, "Zurück zu ABC", true, 1f, onHaptic, onBackToKeyboard))
        container.addView(bottom)
        return container
    }

    private fun drawerActionKey(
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
            background = ripplePillDrawable(context, bg, dp(context, 6).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(context, 2), 0, dp(context, 2), 0)
            }
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) onHaptic(v)
                false
            }
            setOnClickListener { onClick() }
        }
    }

    private fun ripplePillDrawable(context: Context, color: Int, radius: Float): android.graphics.drawable.Drawable =
        android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(ContextCompat.getColor(context, R.color.od_edge)),
            pillDrawable(color, radius),
            null
        )

    private fun pillDrawable(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()
}
