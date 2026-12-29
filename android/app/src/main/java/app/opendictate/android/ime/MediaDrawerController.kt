package app.opendictate.android.ime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.opendictate.android.R
import app.opendictate.android.core.EmojiCatalog
import app.opendictate.android.core.GifSearchClient
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.LocalStickerStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Full-height, zero-jump Media Drawer (`[ 😀 Emoji | ✨ Sticker | GIF ]`) for OpenDictate Android:
 *
 * - **Exact Height Parity:** Matches `KeyboardPlaneView.desiredHeightPx()` when browsing so
 *   switching between QWERTZ and Emoji/Sticker/GIF never shifts the host chat window!
 * - **Virtualized `RecyclerView` Grid:** Continuous smooth scrolling across all 1,923 emojis
 *   with section headers, instant bottom-tab sync, long-press skin-tone `PopupWindow` with
 *   sticky variant memory, and 21,831-keyword German/DACH/English search.
 * - **100% Local Stickers (`wasticker`-ready):** Custom Photo/GIF stickers (`+ Foto` launcher),
 *   on-device 2-Emoji Mixer, and 20 expressive 512×512 transparent DACH reaction stickers.
 * - **Privacy-First Opt-in GIF Tab:** Zero network calls unless explicitly enabled; routes both
 *   search and image thumbnails exclusively through `gifs.opendictate.app` (zero IP leak).
 * - **Hold-to-Repeat `⌫` Backspace:** True press-and-hold deletion right inside the media bar.
 */
class MediaDrawerController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: KeyboardPreferences,
    private val stickerStore: LocalStickerStore,
    private val gifClient: GifSearchClient,
    private val onHaptic: (View) -> Unit,
    private val onPickEmoji: (String) -> Unit,
    private val onSaveStickyVariant: (base: String, chosen: String) -> Unit,
    private val onPickSticker: (LocalStickerStore.StickerItem) -> Unit,
    private val onDeleteCustomSticker: (LocalStickerStore.StickerItem) -> Unit,
    private val onPickGifFile: (File, title: String) -> Unit,
    private val onOpenPhotoStickerImport: () -> Unit,
    private val onToggleSearchInput: (Boolean) -> Unit,
    private val onClearSearchQuery: () -> Unit,
    private val onSetSearchQuery: (String) -> Unit,
    private val onBackToKeyboard: () -> Unit,
    private val onBackspaceChar: () -> Unit,
    private val onBackspaceWord: () -> Unit
) {

    enum class MediaTab { EMOJI, STICKER, GIF }

    private sealed class GridRow {
        data class Header(val titleDe: String, val sectionIndex: Int, val actionLabel: String? = null, val onAction: (() -> Unit)? = null) : GridRow()
        data class EmojiCell(val base: String, val display: String, val hasVariants: Boolean, val sectionIndex: Int) : GridRow()
        data class StickerCell(val item: LocalStickerStore.StickerItem) : GridRow()
        data class GifCell(val gif: GifSearchClient.GifResult) : GridRow()
        data class InfoBanner(val titleDe: String, val bodyDe: String, val buttonLabelDe: String?, val onButton: (() -> Unit)?) : GridRow()
    }

    var activeTab: MediaTab = MediaTab.EMOJI
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val bitmapCache = object : LruCache<String, Bitmap>(16 * 1024) { // 16 MB in KB
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private var emojiCategories: List<List<String>> = EmojiCatalog.FALLBACK_CATEGORIES
    private var emojiRecents: List<String> = emptyList()
    private var preferredVariants: Map<String, String> = emptyMap()
    private var searchActive: Boolean = false
    private var searchQuery: String = ""
    private var activeEmojiSection: Int = 1

    private var gifJob: Job? = null
    private var gifLoading: Boolean = false
    private var gifResponse: GifSearchClient.SearchResponse? = null
    private var lastGifQueryFetched: String? = null

    private var skinToneOverlay: FrameLayout? = null

    // Backspace hold-to-repeat inside Media Drawer!
    private var bsHolding = false
    private var bsRepeatCount = 0
    private val bsRepeatRunnable = object : Runnable {
        override fun run() {
            if (!bsHolding) return
            bsRepeatCount++
            if (bsRepeatCount > 12) {
                onBackspaceWord()
                handler.postDelayed(this, 95L)
            } else {
                onBackspaceChar()
                handler.postDelayed(this, 55L)
            }
        }
    }

    private val rows = ArrayList<GridRow>(2048)
    private val sectionHeaderPositions = IntArray(9) { -1 }

    // Persistent Views (built once per IME view lifecycle — zero view-tree churn on tab switch!).
    val rootView: FrameLayout = FrameLayout(context).apply {
        contentDescription = "media_drawer_root"
    }
    private val contentColumn: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
    }

    private val tabEmojiBtn: TextView
    private val tabStickerBtn: TextView
    private val tabGifBtn: TextView
    private val searchPill: TextView
    private val clearSearchBtn: TextView
    private val recyclerView: RecyclerView
    private val gridLayoutManager: GridLayoutManager
    private val adapter = MediaGridAdapter()
    private val inlineSearchStrip: HorizontalScrollView
    private val inlineSearchRow: LinearLayout
    private val keyboardHostSlot: FrameLayout
    private val bottomBar: LinearLayout
    private val categoryBarContainer: FrameLayout
    private val emojiCategoryBar: LinearLayout
    private val quickMoodBar: HorizontalScrollView
    private val emojiTabViews = ArrayList<TextView>(9)

    init {
        // 1. Top Header (`38dp`): `[ 😀 | ✨ Sticker | GIF ]` + `🔍 Suchen …`
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(3), dp(6), dp(3))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(38))
        }

        tabEmojiBtn = buildModeTab("😀", "Emoji-Tab") { switchTab(MediaTab.EMOJI) }
        tabStickerBtn = buildModeTab("✨ Sticker", "Sticker-Tab") { switchTab(MediaTab.STICKER) }
        tabGifBtn = buildModeTab("GIF", "GIF-Tab") { switchTab(MediaTab.GIF) }

        header.addView(tabEmojiBtn)
        header.addView(tabStickerBtn)
        header.addView(tabGifBtn)

        searchPill = TextView(context).apply {
            contentDescription = "media_search_pill"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isSingleLine = true
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(4)
            }
            setOnClickListener {
                onHaptic(it)
                onToggleSearchInput(!searchActive)
            }
        }
        header.addView(searchPill)

        clearSearchBtn = TextView(context).apply {
            text = "✕"
            contentDescription = "Suche löschen"
            setTextColor(ContextCompat.getColor(context, R.color.od_ink))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(30), LinearLayout.LayoutParams.MATCH_PARENT)
            setOnClickListener {
                onHaptic(it)
                onClearSearchQuery()
            }
        }
        header.addView(clearSearchBtn)
        rootView.addView(contentColumn)
        contentColumn.addView(header)

        // 2. Virtualized Grid RecyclerView (8 spans; Emoji=1, Sticker=2 -> 4 cols, GIF=4 -> 2 cols, Header/Banner=8!).
        gridLayoutManager = GridLayoutManager(context, SPAN_COUNT).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return when (rows.getOrNull(position)) {
                        is GridRow.Header, is GridRow.InfoBanner -> SPAN_COUNT
                        is GridRow.EmojiCell -> 1
                        is GridRow.StickerCell -> 2
                        is GridRow.GifCell -> 4
                        null -> SPAN_COUNT
                    }
                }
            }
        }

        recyclerView = RecyclerView(context).apply {
            contentDescription = "media_recycler_grid"
            layoutManager = gridLayoutManager
            adapter = this@MediaDrawerController.adapter
            itemAnimator = null
            isVerticalScrollBarEnabled = true
            clipToPadding = false
            setPadding(dp(4), dp(2), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (activeTab == MediaTab.EMOJI && searchQuery.isEmpty() && dy != 0) {
                        val firstPos = gridLayoutManager.findFirstVisibleItemPosition()
                        val sec = when (val item = rows.getOrNull(firstPos)) {
                            is GridRow.Header -> item.sectionIndex
                            is GridRow.EmojiCell -> item.sectionIndex
                            else -> -1
                        }
                        if (sec in 0..8 && sec != activeEmojiSection) {
                            activeEmojiSection = sec
                            refreshEmojiCategoryHighlight()
                        }
                    }
                }
            })
        }
        contentColumn.addView(recyclerView)

        // 3. Compact 2-row inline search result strip + host slot for QWERTZ keyboard during live search typing.
        inlineSearchStrip = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(68))
        }
        inlineSearchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        inlineSearchStrip.addView(inlineSearchRow)
        contentColumn.addView(inlineSearchStrip)

        keyboardHostSlot = FrameLayout(context).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        contentColumn.addView(keyboardHostSlot)

        // 4. Unified Bottom Bar (`40dp`): `[ ABC ]  [ 9 Category Icons OR Quick German Mood Chips ]  [ ⌫ Hold-Repeat ]`
        bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(3))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40))
        }

        val abcBtn = TextView(context).apply {
            text = "ABC"
            contentDescription = "Zurück zur Buchstaben-Tastatur"
            setTextColor(ContextCompat.getColor(context, R.color.od_ink))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = KeyboardPanels.ripplePillDrawable(
                context,
                ContextCompat.getColor(context, R.color.od_line),
                dp(8).toFloat()
            )
            layoutParams = LinearLayout.LayoutParams(dp(52), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                dismissSkinTonePopup()
                onHaptic(it)
                onBackToKeyboard()
            }
        }
        bottomBar.addView(abcBtn)

        categoryBarContainer = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        emojiCategoryBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        EmojiCatalog.TAB_ICONS.forEachIndexed { idx, icon ->
            val tv = TextView(context).apply {
                text = icon
                contentDescription = EmojiCatalog.TAB_LABELS_DE[idx]
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener {
                    onHaptic(it)
                    jumpToEmojiCategory(idx)
                }
            }
            emojiTabViews.add(tv)
            emojiCategoryBar.addView(tv)
        }
        categoryBarContainer.addView(emojiCategoryBar)

        quickMoodBar = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val moodRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for ((label, q) in QUICK_MOOD_CHIPS) {
            moodRow.addView(
                TextView(context).apply {
                    text = label
                    setTextColor(ContextCompat.getColor(context, R.color.od_ink))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    gravity = Gravity.CENTER
                    setPadding(dp(9), dp(4), dp(9), dp(4))
                    background = KeyboardPanels.ripplePillDrawable(
                        context,
                        ContextCompat.getColor(context, R.color.od_surface),
                        dp(12).toFloat()
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(5) }
                    setOnClickListener {
                        onHaptic(it)
                        onSetSearchQuery(q)
                    }
                }
            )
        }
        quickMoodBar.addView(moodRow)
        categoryBarContainer.addView(quickMoodBar)
        bottomBar.addView(categoryBarContainer)

        @SuppressLint("ClickableViewAccessibility")
        val bsBtn = TextView(context).apply {
            text = "⌫"
            contentDescription = "Löschen (gedrückt halten für schnelles Löschen)"
            setTextColor(ContextCompat.getColor(context, R.color.od_ink))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = KeyboardPanels.ripplePillDrawable(
                context,
                ContextCompat.getColor(context, R.color.od_line),
                dp(8).toFloat()
            )
            layoutParams = LinearLayout.LayoutParams(dp(52), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                marginStart = dp(4)
            }
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        onHaptic(v)
                        onBackspaceChar()
                        bsHolding = true
                        bsRepeatCount = 0
                        handler.removeCallbacks(bsRepeatRunnable)
                        handler.postDelayed(bsRepeatRunnable, 360L)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        bsHolding = false
                        handler.removeCallbacks(bsRepeatRunnable)
                        true
                    }
                    else -> true
                }
            }
        }
        bottomBar.addView(bsBtn)
        contentColumn.addView(bottomBar)
    }

    fun bindState(
        keyboardPlane: KeyboardPlaneView,
        targetHeightPx: Int,
        categories: List<List<String>>,
        recents: List<String>,
        stickyVariants: Map<String, String>,
        isSearchActive: Boolean,
        query: String,
        requestedTab: MediaTab? = null
    ) {
        dismissSkinTonePopup()
        if (requestedTab != null && requestedTab != activeTab) {
            activeTab = requestedTab
            lastGifQueryFetched = null
        }
        emojiCategories = categories
        emojiRecents = recents
        preferredVariants = stickyVariants
        searchActive = isSearchActive
        searchQuery = query

        if (activeEmojiSection == 0 && recents.isEmpty()) {
            activeEmojiSection = 1
        }

        // Exact height lock when browsing (0 px height jump vs QWERTZ!); expands cleanly when inline QWERTZ search is open.
        if (searchActive) {
            rootView.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            recyclerView.visibility = View.GONE
            bottomBar.visibility = View.GONE
            inlineSearchStrip.visibility = View.VISIBLE
            keyboardHostSlot.visibility = View.VISIBLE
            if (keyboardPlane.parent !== keyboardHostSlot) {
                (keyboardPlane.parent as? ViewGroup)?.removeView(keyboardPlane)
                keyboardHostSlot.addView(keyboardPlane)
            }
        } else {
            if (keyboardPlane.parent === keyboardHostSlot) {
                keyboardHostSlot.removeView(keyboardPlane)
            }
            keyboardHostSlot.visibility = View.GONE
            inlineSearchStrip.visibility = View.GONE
            recyclerView.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            val lockedHeight = targetHeightPx.coerceAtLeast(dp(216))
            rootView.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                lockedHeight
            )
        }

        updateHeaderVisuals()
        emojiCategoryBar.visibility = if (activeTab == MediaTab.EMOJI) View.VISIBLE else View.GONE
        quickMoodBar.visibility = if (activeTab != MediaTab.EMOJI) View.VISIBLE else View.GONE
        refreshEmojiCategoryHighlight()

        if (activeTab == MediaTab.GIF && prefs.onlineGifSearchEnabled) {
            ensureGifQueryLoaded(query)
        }

        rebuildRows()
        if (searchActive) {
            populateInlineSearchStrip()
        }
    }

    fun stopHoldTimers() {
        bsHolding = false
        handler.removeCallbacks(bsRepeatRunnable)
        dismissSkinTonePopup()
    }

    private fun switchTab(tab: MediaTab) {
        if (activeTab == tab) return
        dismissSkinTonePopup()
        activeTab = tab
        updateHeaderVisuals()
        emojiCategoryBar.visibility = if (activeTab == MediaTab.EMOJI) View.VISIBLE else View.GONE
        quickMoodBar.visibility = if (activeTab != MediaTab.EMOJI) View.VISIBLE else View.GONE
        if (activeTab == MediaTab.GIF && prefs.onlineGifSearchEnabled) {
            lastGifQueryFetched = null
            ensureGifQueryLoaded(searchQuery)
        }
        rebuildRows()
        recyclerView.scrollToPosition(0)
        if (searchActive) {
            populateInlineSearchStrip()
        }
    }

    private fun buildModeTab(label: String, desc: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            contentDescription = desc
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(9), 0, dp(9), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            ).apply { marginEnd = dp(4) }
            setOnClickListener {
                onHaptic(it)
                onClick()
            }
        }
    }

    private fun updateHeaderVisuals() {
        val signalBg = ContextCompat.getColor(context, R.color.od_signal)
        val signalFg = ContextCompat.getColor(context, R.color.od_on_signal)
        val idleBg = ContextCompat.getColor(context, R.color.od_surface)
        val idleFg = ContextCompat.getColor(context, R.color.od_ink)

        fun styleTab(tv: TextView, selected: Boolean) {
            tv.setTextColor(if (selected) signalFg else idleFg)
            tv.background = KeyboardPanels.pillDrawable(if (selected) signalBg else idleBg, dp(8).toFloat())
        }
        styleTab(tabEmojiBtn, activeTab == MediaTab.EMOJI)
        styleTab(tabStickerBtn, activeTab == MediaTab.STICKER)
        styleTab(tabGifBtn, activeTab == MediaTab.GIF)

        val placeholder = when (activeTab) {
            MediaTab.EMOJI -> "🔍 Emoji suchen (z. B. augenrollen, prost)"
            MediaTab.STICKER -> "🔍 Sticker suchen (z. B. feierabend, kaffee)"
            MediaTab.GIF -> "🔍 GIF suchen …"
        }
        searchPill.text = when {
            searchQuery.isNotEmpty() -> "🔍 $searchQuery"
            searchActive -> "🔍 Stichwort tippen …"
            else -> placeholder
        }
        searchPill.setTextColor(
            ContextCompat.getColor(
                context,
                if (searchQuery.isNotEmpty() || searchActive) R.color.od_ink else R.color.od_ink_muted
            )
        )
        val border = if (searchActive) signalBg else null
        searchPill.background = KeyboardPanels.pillDrawable(idleBg, dp(8).toFloat(), strokeColor = border)
        clearSearchBtn.visibility = if (searchQuery.isNotEmpty() || searchActive) View.VISIBLE else View.GONE
    }

    private fun refreshEmojiCategoryHighlight() {
        val activeBg = ContextCompat.getColor(context, R.color.od_signal)
        emojiTabViews.forEachIndexed { idx, tv ->
            tv.background = if (idx == activeEmojiSection && searchQuery.isEmpty()) {
                KeyboardPanels.pillDrawable(activeBg, dp(6).toFloat())
            } else {
                null
            }
            tv.alpha = if (idx == 0 && emojiRecents.isEmpty()) 0.38f else 1.0f
        }
    }

    private fun jumpToEmojiCategory(sectionIdx: Int) {
        if (searchQuery.isNotEmpty()) {
            onClearSearchQuery()
        }
        val targetPos = sectionHeaderPositions.getOrElse(sectionIdx) { -1 }
        if (targetPos >= 0) {
            activeEmojiSection = sectionIdx
            refreshEmojiCategoryHighlight()
            gridLayoutManager.scrollToPositionWithOffset(targetPos, 0)
        }
    }

    private fun rebuildRows() {
        rows.clear()
        sectionHeaderPositions.fill(-1)

        when (activeTab) {
            MediaTab.EMOJI -> buildEmojiRows()
            MediaTab.STICKER -> buildStickerRows()
            MediaTab.GIF -> buildGifRows()
        }
        adapter.notifyDataSetChanged()
    }

    private fun buildEmojiRows() {
        val q = searchQuery.trim()
        if (q.isNotEmpty()) {
            val hits = EmojiCatalog.search(q, limit = 64)
            rows.add(GridRow.Header("Suchtreffer für „$q“ (${hits.size})", sectionIndex = -1))
            for (base in hits) {
                val variants = EmojiCatalog.variantsFor(base)
                val display = preferredVariants[base] ?: base
                rows.add(GridRow.EmojiCell(base, display, variants.isNotEmpty(), sectionIndex = -1))
            }
            if (hits.isEmpty()) {
                rows.add(
                    GridRow.InfoBanner(
                        titleDe = "Kein Emoji gefunden",
                        bodyDe = "Probiere ein anderes deutsches oder englisches Stichwort.",
                        buttonLabelDe = "Suche zurücksetzen",
                        onButton = { onClearSearchQuery() }
                    )
                )
            }
            return
        }

        // Continuous scroll through Recents (if non-empty) + all 8 Unicode categories!
        if (emojiRecents.isNotEmpty()) {
            sectionHeaderPositions[0] = rows.size
            rows.add(GridRow.Header(EmojiCatalog.TAB_LABELS_DE[0], sectionIndex = 0))
            for (recent in emojiRecents.take(16)) {
                val base = EmojiCatalog.baseFor(recent)
                val variants = EmojiCatalog.variantsFor(base)
                rows.add(GridRow.EmojiCell(base, recent, variants.isNotEmpty(), sectionIndex = 0))
            }
        }

        for (catIdx in 0 until EmojiCatalog.CATEGORY_COUNT) {
            val list = emojiCategories.getOrElse(catIdx) { emptyList() }
            if (list.isEmpty()) continue
            val secIdx = catIdx + 1
            sectionHeaderPositions[secIdx] = rows.size
            rows.add(GridRow.Header(EmojiCatalog.TAB_LABELS_DE[secIdx], sectionIndex = secIdx))
            for (base in list) {
                val variants = EmojiCatalog.variantsFor(base)
                val display = preferredVariants[base] ?: base
                rows.add(GridRow.EmojiCell(base, display, variants.isNotEmpty(), sectionIndex = secIdx))
            }
        }
    }

    private fun buildStickerRows() {
        val q = searchQuery.trim()
        if (q.isNotEmpty()) {
            val hits = stickerStore.searchStickers(q, emojiRecents)
            rows.add(
                GridRow.Header(
                    titleDe = "Sticker für „$q“ (${hits.size})",
                    sectionIndex = -1,
                    actionLabel = "+ Eigenes Foto",
                    onAction = onOpenPhotoStickerImport
                )
            )
            for (s in hits) rows.add(GridRow.StickerCell(s))
            if (hits.isEmpty()) {
                rows.add(
                    GridRow.InfoBanner(
                        titleDe = "Kein passender lokaler Sticker",
                        bodyDe = "Du kannst jedes eigene Foto oder Meme ohne Speicher-Freigabe als WhatsApp-Sticker importieren.",
                        buttonLabelDe = "+ Eigenen Foto-Sticker wählen",
                        onButton = onOpenPhotoStickerImport
                    )
                )
            }
            return
        }

        val custom = stickerStore.listCustomStickers()
        rows.add(
            GridRow.Header(
                titleDe = if (custom.isEmpty()) "Eigene Foto- & Meme-Sticker (100 % lokal)" else "Eigene Sticker (${custom.size} · halten zum Löschen)",
                sectionIndex = -1,
                actionLabel = "+ Foto wählen",
                onAction = onOpenPhotoStickerImport
            )
        )
        for (c in custom) rows.add(GridRow.StickerCell(c))

        val mixes = stickerStore.buildRecentMixStickers(emojiRecents, maxMixes = 4)
        if (mixes.isNotEmpty()) {
            rows.add(GridRow.Header("Emoji-Mixer (aus deinen letzten Emojis)", sectionIndex = -1))
            for (m in mixes) rows.add(GridRow.StickerCell(m))
        }

        val builtins = stickerStore.loadBuiltinStickers()
        rows.add(GridRow.Header("DACH-Reaktionen (echte WhatsApp-Sticker)", sectionIndex = -1))
        for (b in builtins) rows.add(GridRow.StickerCell(b))
    }

    private fun buildGifRows() {
        val localGifs = stickerStore.listCustomStickers().filter { it.mimeType == "image/gif" }
        if (localGifs.isNotEmpty()) {
            rows.add(
                GridRow.Header(
                    titleDe = "Deine gespeicherten GIFs (offline)",
                    sectionIndex = -1,
                    actionLabel = "+ GIF wählen",
                    onAction = onOpenPhotoStickerImport
                )
            )
            for (g in localGifs) rows.add(GridRow.StickerCell(g))
        }

        if (!prefs.onlineGifSearchEnabled) {
            rows.add(
                GridRow.InfoBanner(
                    titleDe = "Online-GIF-Suche ist standardmäßig aus",
                    bodyDe = "OpenDictate schickt ohne dein Ja kein einziges Byte ins Netz. Wenn du die GIF-Suche einschaltest, laufen Suche und Vorschaubilder ausschließlich über unseren eigenen 0-Log-Proxy (gifs.opendictate.app) — deine IP-Adresse geht nie an fremde GIF-Server.",
                    buttonLabelDe = "0-Log-GIF-Suche einschalten",
                    onButton = {
                        prefs.onlineGifSearchEnabled = true
                        lastGifQueryFetched = null
                        ensureGifQueryLoaded(searchQuery)
                        rebuildRows()
                    }
                )
            )
            return
        }

        rows.add(
            GridRow.Header(
                titleDe = if (searchQuery.isBlank()) "Beliebte GIFs (0-Log-Proxy)" else "GIFs für „$searchQuery“",
                sectionIndex = -1,
                actionLabel = "Online: An (ausschalten)",
                onAction = {
                    prefs.onlineGifSearchEnabled = false
                    gifJob?.cancel()
                    gifResponse = null
                    rebuildRows()
                }
            )
        )

        if (gifLoading) {
            rows.add(
                GridRow.InfoBanner(
                    titleDe = "Lade GIFs über 0-Log-Proxy …",
                    bodyDe = "Verbindung zu gifs.opendictate.app (ohne IP-Weitergabe).",
                    buttonLabelDe = null,
                    onButton = null
                )
            )
            return
        }

        when (val resp = gifResponse) {
            is GifSearchClient.SearchResponse.Success -> {
                if (resp.items.isEmpty()) {
                    rows.add(
                        GridRow.InfoBanner(
                            titleDe = "Keine GIFs für „$searchQuery“ gefunden",
                            bodyDe = resp.attribution,
                            buttonLabelDe = "Suche leeren",
                            onButton = onClearSearchQuery
                        )
                    )
                } else {
                    for (item in resp.items) rows.add(GridRow.GifCell(item))
                }
            }
            is GifSearchClient.SearchResponse.ProxyNotConfiguredYet -> {
                rows.add(
                    GridRow.InfoBanner(
                        titleDe = "0-Log-GIF-Proxy bereit zum Freischalten",
                        bodyDe = "gifs.opendictate.app wartet noch auf das Hinterlegen des KLIPY-Schlüssels. Eigene GIFs (+ Foto/GIF importieren) und alle DACH-Sticker funktionieren sofort 100 % offline.",
                        buttonLabelDe = "+ Eigenes GIF aus Galerie laden",
                        onButton = onOpenPhotoStickerImport
                    )
                )
            }
            is GifSearchClient.SearchResponse.NetworkError -> {
                rows.add(
                    GridRow.InfoBanner(
                        titleDe = "Keine Verbindung zum GIF-Proxy",
                        bodyDe = resp.messageDe,
                        buttonLabelDe = "Nochmal versuchen",
                        onButton = {
                            lastGifQueryFetched = null
                            ensureGifQueryLoaded(searchQuery)
                        }
                    )
                )
            }
            null -> Unit
        }
    }

    private fun ensureGifQueryLoaded(query: String) {
        val norm = query.trim().lowercase()
        if (norm == lastGifQueryFetched && (gifLoading || gifResponse is GifSearchClient.SearchResponse.Success)) {
            return
        }
        lastGifQueryFetched = norm
        gifJob?.cancel()
        gifLoading = true
        gifJob = scope.launch(Dispatchers.IO) {
            val res = if (norm.isEmpty()) gifClient.fetchTrending() else gifClient.search(norm)
            withContext(Dispatchers.Main) {
                gifLoading = false
                gifResponse = res
                if (activeTab == MediaTab.GIF) {
                    rebuildRows()
                    if (searchActive) populateInlineSearchStrip()
                }
            }
        }
    }

    private fun populateInlineSearchStrip() {
        inlineSearchRow.removeAllViews()
        when (activeTab) {
            MediaTab.EMOJI -> {
                val list = if (searchQuery.isNotBlank()) {
                    EmojiCatalog.search(searchQuery, limit = 24)
                } else {
                    emojiRecents.ifEmpty { listOf("😀", "😂", "❤️", "👍", "🔥", "🙏", "🎉", "☕️", "🍻", "🙄", "🤷", "🥳") }
                }
                for (base in list) {
                    val display = preferredVariants[base] ?: base
                    inlineSearchRow.addView(
                        TextView(context).apply {
                            text = display
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
                            gravity = Gravity.CENTER
                            layoutParams = LinearLayout.LayoutParams(dp(46), dp(58))
                            setOnClickListener {
                                onHaptic(it)
                                onPickEmoji(display)
                            }
                        }
                    )
                }
            }
            MediaTab.STICKER, MediaTab.GIF -> {
                val stickers = stickerStore.searchStickers(searchQuery, emojiRecents).take(12)
                for (s in stickers) {
                    val card = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        contentDescription = s.titleDe
                        setPadding(dp(4), dp(4), dp(4), dp(4))
                        background = KeyboardPanels.ripplePillDrawable(
                            context,
                            ContextCompat.getColor(context, R.color.od_surface),
                            dp(10).toFloat()
                        )
                        layoutParams = LinearLayout.LayoutParams(dp(60), dp(60)).apply { marginEnd = dp(6) }
                        setOnClickListener {
                            onHaptic(it)
                            onPickSticker(s)
                        }
                    }
                    loadThumbnailAsync(s.file, card)
                    inlineSearchRow.addView(card)
                }
            }
        }
    }

    private fun showSkinTonePopup(anchor: View, baseEmoji: String, variants: List<String>) {
        dismissSkinTonePopup()
        val choices = listOf(baseEmoji) + variants
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = KeyboardPanels.pillDrawable(
                ContextCompat.getColor(context, R.color.od_surface),
                dp(12).toFloat(),
                strokeColor = ContextCompat.getColor(context, R.color.od_signal)
            )
            elevation = dp(8).toFloat()
        }
        val currentPref = preferredVariants[baseEmoji] ?: baseEmoji
        for (choice in choices) {
            row.addView(
                TextView(context).apply {
                    text = choice
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                    gravity = Gravity.CENTER
                    background = if (choice == currentPref) {
                        KeyboardPanels.pillDrawable(ContextCompat.getColor(context, R.color.od_line), dp(8).toFloat())
                    } else {
                        null
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
                    setOnClickListener {
                        onHaptic(it)
                        onSaveStickyVariant(baseEmoji, choice)
                        preferredVariants = preferredVariants + (baseEmoji to choice)
                        onPickEmoji(choice)
                        dismissSkinTonePopup()
                        rebuildRows()
                    }
                }
            )
        }

        row.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )

        // Use an in-window FrameLayout overlay inside rootView rather than a focusable PopupWindow:
        // a focusable PopupWindow inside an InputMethodService steals window focus from the host EditText,
        // causing InputMethodManager to restart the IME session!
        val overlay = FrameLayout(context).apply {
            contentDescription = "skin_tone_overlay"
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { dismissSkinTonePopup() }
        }
        val rootLoc = IntArray(2)
        val anchorLoc = IntArray(2)
        rootView.getLocationInWindow(rootLoc)
        anchor.getLocationInWindow(anchorLoc)
        val relCenterX = (anchorLoc[0] - rootLoc[0]) + (anchor.width / 2)
        val relTopY = (anchorLoc[1] - rootLoc[1])
        val pillW = row.measuredWidth
        val pillH = row.measuredHeight
        val maxX = (rootView.width - pillW - dp(6)).coerceAtLeast(dp(6))
        val clampedX = (relCenterX - pillW / 2).coerceIn(dp(6), maxX)
        val aboveY = relTopY - pillH - dp(4)
        val clampedY = if (aboveY >= dp(4)) aboveY else (relTopY + anchor.height + dp(4)).coerceAtMost(
            (rootView.height - pillH - dp(4)).coerceAtLeast(dp(4))
        )
        overlay.addView(
            row,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = clampedX
                topMargin = clampedY
            }
        )
        rootView.addView(overlay)
        skinToneOverlay = overlay
    }

    private fun dismissSkinTonePopup() {
        skinToneOverlay?.let { rootView.removeView(it) }
        skinToneOverlay = null
    }

    private fun loadThumbnailAsync(file: File, target: ImageView) {
        val cacheKey = "${file.absolutePath}:${file.lastModified()}"
        target.tag = cacheKey
        val cached = bitmapCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            target.setImageBitmap(cached)
            return
        }
        target.setImageDrawable(null)
        scope.launch(Dispatchers.IO) {
            val bmp = runCatching {
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            }.getOrNull()
            if (bmp != null) {
                bitmapCache.put(cacheKey, bmp)
                withContext(Dispatchers.Main) {
                    if (target.tag == cacheKey) {
                        target.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private fun loadProxiedGifPreviewAsync(gif: GifSearchClient.GifResult, target: ImageView) {
        val cacheKey = "gif_prev_${gif.id}"
        target.tag = cacheKey
        val cached = bitmapCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            target.setImageBitmap(cached)
            return
        }
        target.setImageDrawable(null)
        scope.launch(Dispatchers.IO) {
            val localFile = gifClient.downloadMediaToCache(gif.previewUrl, "prev_${gif.id}")
            val bmp = localFile?.let { f ->
                runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
            }
            if (bmp != null) {
                bitmapCache.put(cacheKey, bmp)
                withContext(Dispatchers.Main) {
                    if (target.tag == cacheKey) {
                        target.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private inner class MediaGridAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is GridRow.Header -> TYPE_HEADER
            is GridRow.EmojiCell -> TYPE_EMOJI
            is GridRow.StickerCell -> TYPE_STICKER
            is GridRow.GifCell -> TYPE_GIF
            is GridRow.InfoBanner -> TYPE_BANNER
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                TYPE_HEADER -> {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(6), dp(4), dp(6), dp(2))
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(26)
                        )
                    }
                    val title = TextView(context).apply {
                        setTextColor(ContextCompat.getColor(context, R.color.od_ink_muted))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val action = TextView(context).apply {
                        setTextColor(ContextCompat.getColor(context, R.color.od_signal))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                    }
                    row.addView(title)
                    row.addView(action)
                    HeaderVH(row, title, action)
                }
                TYPE_EMOJI -> {
                    val tv = TextView(context).apply {
                        gravity = Gravity.CENTER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                        background = KeyboardPanels.ripplePillDrawable(
                            context,
                            0x00000000,
                            dp(8).toFloat()
                        )
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(41)
                        )
                    }
                    EmojiVH(tv)
                }
                TYPE_STICKER -> {
                    val frame = FrameLayout(context).apply {
                        background = KeyboardPanels.ripplePillDrawable(
                            context,
                            ContextCompat.getColor(context, R.color.od_surface),
                            dp(10).toFloat()
                        )
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(78)
                        ).apply {
                            setMargins(dp(3), dp(3), dp(3), dp(3))
                        }
                    }
                    val img = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setPadding(dp(4), dp(4), dp(4), dp(4))
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    frame.addView(img)
                    StickerVH(frame, img)
                }
                TYPE_GIF -> {
                    val frame = FrameLayout(context).apply {
                        background = KeyboardPanels.ripplePillDrawable(
                            context,
                            ContextCompat.getColor(context, R.color.od_surface),
                            dp(10).toFloat()
                        )
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(88)
                        ).apply {
                            setMargins(dp(3), dp(3), dp(3), dp(3))
                        }
                    }
                    val img = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    val label = TextView(context).apply {
                        setTextColor(0xFFFFFFFF.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                        maxLines = 1
                        setBackgroundColor(0x88000000.toInt())
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.BOTTOM
                        )
                    }
                    frame.addView(img)
                    frame.addView(label)
                    GifVH(frame, img, label)
                }
                else -> {
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = KeyboardPanels.pillDrawable(
                            ContextCompat.getColor(context, R.color.od_surface),
                            dp(10).toFloat(),
                            strokeColor = ContextCompat.getColor(context, R.color.od_edge)
                        )
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(dp(4), dp(6), dp(4), dp(6)) }
                    }
                    val title = TextView(context).apply {
                        setTextColor(ContextCompat.getColor(context, R.color.od_ink))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = Typeface.DEFAULT_BOLD
                    }
                    val body = TextView(context).apply {
                        setTextColor(ContextCompat.getColor(context, R.color.od_ink_muted))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(0, dp(4), 0, dp(8))
                    }
                    val btn = TextView(context).apply {
                        setTextColor(ContextCompat.getColor(context, R.color.od_on_signal))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        background = KeyboardPanels.ripplePillDrawable(
                            context,
                            ContextCompat.getColor(context, R.color.od_signal),
                            dp(8).toFloat()
                        )
                    }
                    card.addView(title)
                    card.addView(body)
                    card.addView(btn)
                    BannerVH(card, title, body, btn)
                }
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = rows[position]) {
                is GridRow.Header -> {
                    val vh = holder as HeaderVH
                    vh.title.text = item.titleDe
                    if (item.actionLabel != null && item.onAction != null) {
                        vh.action.visibility = View.VISIBLE
                        vh.action.text = item.actionLabel
                        vh.action.setOnClickListener {
                            onHaptic(it)
                            item.onAction.invoke()
                        }
                    } else {
                        vh.action.visibility = View.GONE
                        vh.action.setOnClickListener(null)
                    }
                }
                is GridRow.EmojiCell -> {
                    val vh = holder as EmojiVH
                    vh.tv.text = item.display
                    vh.tv.contentDescription = EmojiCatalog.labelFor(item.base)
                    vh.tv.setOnClickListener {
                        onHaptic(it)
                        onPickEmoji(item.display)
                    }
                    if (item.hasVariants) {
                        vh.tv.setOnLongClickListener { view ->
                            onHaptic(view)
                            val vars = EmojiCatalog.variantsFor(item.base)
                            if (vars.isNotEmpty()) {
                                showSkinTonePopup(view, item.base, vars)
                                true
                            } else {
                                false
                            }
                        }
                    } else {
                        vh.tv.setOnLongClickListener(null)
                    }
                }
                is GridRow.StickerCell -> {
                    val vh = holder as StickerVH
                    vh.frame.contentDescription = item.item.titleDe
                    loadThumbnailAsync(item.item.file, vh.img)
                    vh.frame.setOnClickListener {
                        onHaptic(it)
                        onPickSticker(item.item)
                    }
                    if (item.item.isCustom) {
                        vh.frame.setOnLongClickListener {
                            onHaptic(it)
                            onDeleteCustomSticker(item.item)
                            rebuildRows()
                            true
                        }
                    } else {
                        vh.frame.setOnLongClickListener(null)
                    }
                }
                is GridRow.GifCell -> {
                    val vh = holder as GifVH
                    vh.label.text = item.gif.title
                    loadProxiedGifPreviewAsync(item.gif, vh.img)
                    vh.frame.setOnClickListener {
                        onHaptic(it)
                        scope.launch(Dispatchers.IO) {
                            val fullFile = gifClient.downloadMediaToCache(item.gif.gifUrl, "full_${item.gif.id}")
                            if (fullFile != null) {
                                withContext(Dispatchers.Main) {
                                    onPickGifFile(fullFile, item.gif.title)
                                }
                            }
                        }
                    }
                }
                is GridRow.InfoBanner -> {
                    val vh = holder as BannerVH
                    vh.title.text = item.titleDe
                    vh.body.text = item.bodyDe
                    if (item.buttonLabelDe != null && item.onButton != null) {
                        vh.btn.visibility = View.VISIBLE
                        vh.btn.text = item.buttonLabelDe
                        vh.btn.setOnClickListener {
                            onHaptic(it)
                            item.onButton.invoke()
                        }
                    } else {
                        vh.btn.visibility = View.GONE
                    }
                }
            }
        }
    }

    private class HeaderVH(root: View, val title: TextView, val action: TextView) : RecyclerView.ViewHolder(root)
    private class EmojiVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
    private class StickerVH(val frame: FrameLayout, val img: ImageView) : RecyclerView.ViewHolder(frame)
    private class GifVH(val frame: FrameLayout, val img: ImageView, val label: TextView) : RecyclerView.ViewHolder(frame)
    private class BannerVH(root: View, val title: TextView, val body: TextView, val btn: TextView) : RecyclerView.ViewHolder(root)

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    companion object {
        private const val SPAN_COUNT = 8
        private const val TYPE_HEADER = 0
        private const val TYPE_EMOJI = 1
        private const val TYPE_STICKER = 2
        private const val TYPE_GIF = 3
        private const val TYPE_BANNER = 4

        private val QUICK_MOOD_CHIPS = listOf(
            "Alle" to "",
            "🍻 Feierabend" to "feierabend",
            "☕️ Kaffee" to "kaffee",
            "🙏 Danke" to "danke",
            "👍 Passt" to "passt",
            "😂 Lachen" to "lachen",
            "❤️ Liebe" to "liebe",
            "🥳 Party" to "party"
        )
    }
}
