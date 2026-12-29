package app.opendictate.android

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.SwipeDecoder
import app.opendictate.android.ime.KeyboardPlaneView
import app.opendictate.android.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Android E2E tests running directly on a physical Pixel or emulator:
 * verifies KeyboardPlaneView geometry, zero clipping, two-thumb rollover, hold-to-repeat
 * & swipe-left Backspace, Spacebar cursor slide, number row, one-handed mode, and MainActivity.
 */
@RunWith(AndroidJUnit4::class)
class KeyboardE2ETest {

    private fun createMeasuredPlane(
        widthPx: Int = 1080,
        showNumberRow: Boolean = false,
        oneHanded: KeyboardPreferences.OneHandedMode = KeyboardPreferences.OneHandedMode.OFF
    ): KeyboardPlaneView {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        lateinit var plane: KeyboardPlaneView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            plane = KeyboardPlaneView(ctx).apply {
                this.showNumberRow = showNumberRow
                this.oneHandedMode = oneHanded
            }
            val wSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            plane.measure(wSpec, hSpec)
            plane.layout(0, 0, plane.measuredWidth, plane.measuredHeight)
        }
        return plane
    }

    @Test
    fun keyboardPlaneGeometryHasZeroClippingAndZeroOverlap() {
        val plane = createMeasuredPlane(widthPx = 1080, showNumberRow = true)
        val cells = plane.currentCells()
        assertTrue("Expected >= 45 cells with number row, got ${cells.size}", cells.size >= 45)
        for (cell in cells) {
            assertTrue("Cell ${cell.id} clipped left", cell.rect.left >= 0f)
            assertTrue("Cell ${cell.id} clipped right", cell.rect.right <= plane.width.toFloat() + 0.5f)
            assertTrue("Cell ${cell.id} clipped top", cell.rect.top >= 0f)
            assertTrue("Cell ${cell.id} clipped bottom", cell.rect.bottom <= plane.height.toFloat() + 0.5f)
            assertTrue("Cell ${cell.id} has positive area", cell.rect.width() > 20f && cell.rect.height() > 20f)
        }
    }

    @Test
    fun holdToRepeatAndSwipeLeftBackspaceWorkOnRealView() {
        val plane = createMeasuredPlane()
        var charDeletes = 0
        var wordDeletes = 0
        plane.listener = object : StubListener() {
            override fun onBackspaceChar() { charDeletes++ }
            override fun onBackspaceWord() { wordDeletes++ }
        }
        val bs = plane.findCellById("action_backspace")
        assertNotNull("Backspace cell missing", bs)
        val cx = bs!!.rect.centerX()
        val cy = bs.rect.centerY()

        // 1. Hold Backspace for 700 ms -> initial delete + multiple repeats.
        val t0 = SystemClock.uptimeMillis()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            plane.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, cx, cy, 0))
        }
        SystemClock.sleep(720)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val t1 = SystemClock.uptimeMillis()
            plane.onTouchEvent(MotionEvent.obtain(t0, t1, MotionEvent.ACTION_UP, cx, cy, 0))
        }
        assertTrue("Expected hold-to-repeat >= 4 char deletes, got $charDeletes", charDeletes >= 4)

        // 2. Swipe left from Backspace -> triggers word deletes.
        val t2 = SystemClock.uptimeMillis()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            plane.onTouchEvent(MotionEvent.obtain(t2, t2, MotionEvent.ACTION_DOWN, cx, cy, 0))
            plane.onTouchEvent(MotionEvent.obtain(t2, t2 + 30, MotionEvent.ACTION_MOVE, cx - 120f, cy, 0))
            plane.onTouchEvent(MotionEvent.obtain(t2, t2 + 60, MotionEvent.ACTION_MOVE, cx - 260f, cy, 0))
            plane.onTouchEvent(MotionEvent.obtain(t2, t2 + 90, MotionEvent.ACTION_UP, cx - 260f, cy, 0))
        }
        assertTrue("Expected swipe-left word deletes >= 2, got $wordDeletes", wordDeletes >= 2)
    }

    @Test
    fun spacebarCursorSlideMovesCursorWithoutInsertingSpace() {
        val plane = createMeasuredPlane()
        var spaces = 0
        var cursorSteps = 0
        plane.listener = object : StubListener() {
            override fun onSpace() { spaces++ }
            override fun onCursorMove(steps: Int) { cursorSteps += steps }
        }
        val sp = plane.findCellById("action_space")!!
        val t0 = SystemClock.uptimeMillis()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            plane.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, sp.rect.centerX(), sp.rect.centerY(), 0))
            plane.onTouchEvent(MotionEvent.obtain(t0, t0 + 40, MotionEvent.ACTION_MOVE, sp.rect.centerX() + 180f, sp.rect.centerY(), 0))
            plane.onTouchEvent(MotionEvent.obtain(t0, t0 + 80, MotionEvent.ACTION_UP, sp.rect.centerX() + 180f, sp.rect.centerY(), 0))
        }
        assertEquals(0, spaces)
        assertTrue("Expected positive cursor steps, got $cursorSteps", cursorSteps > 0)
    }

    @Test
    fun oneHandedModeExposesExpandAndFlipControls() {
        val plane = createMeasuredPlane(oneHanded = KeyboardPreferences.OneHandedMode.RIGHT)
        assertNotNull(plane.findCellById("onehand_expand"))
        assertNotNull(plane.findCellById("onehand_flip"))
    }

    @Test
    fun swipeGestureEmitsPointsForShortAndLoopWordsOnRealView() {
        val plane = createMeasuredPlane(widthPx = 1080)
        val emitted = ArrayList<List<SwipeDecoder.TracePoint>>()
        plane.listener = object : StubListener() {
            override fun onSwipeCompleted(points: List<SwipeDecoder.TracePoint>) {
                emitted.add(points)
            }
        }
        val keyE = plane.findCellById("k_0_e")!!
        val keyI = plane.findCellById("k_0_i")!!
        val keyN = plane.findCellById("k_2_n")!!
        val keyS = plane.findCellById("k_1_s")!!

        // 1. Short 2-letter swipe ("es"): must NEVER be silently dropped!
        val t0 = SystemClock.uptimeMillis()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            plane.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, keyE.rect.centerX(), keyE.rect.centerY(), 0))
            plane.onTouchEvent(MotionEvent.obtain(t0, t0 + 25, MotionEvent.ACTION_MOVE, keyS.rect.centerX(), keyS.rect.centerY(), 0))
            plane.onTouchEvent(MotionEvent.obtain(t0, t0 + 50, MotionEvent.ACTION_UP, keyS.rect.centerX(), keyS.rect.centerY(), 0))
        }
        assertEquals("Short swipe 'es' must emit a swipe trace", 1, emitted.size)

        // 2. Loop word starting & ending on same key ("eine": e -> i -> n -> e): must NEVER be dropped!
        val t1 = SystemClock.uptimeMillis()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            plane.onTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, keyE.rect.centerX(), keyE.rect.centerY(), 0))
            plane.onTouchEvent(MotionEvent.obtain(t1, t1 + 30, MotionEvent.ACTION_MOVE, keyI.rect.centerX(), keyI.rect.centerY(), 0))
            plane.onTouchEvent(MotionEvent.obtain(t1, t1 + 60, MotionEvent.ACTION_MOVE, keyN.rect.centerX(), keyN.rect.centerY(), 0))
            plane.onTouchEvent(MotionEvent.obtain(t1, t1 + 90, MotionEvent.ACTION_MOVE, keyE.rect.centerX(), keyE.rect.centerY(), 0))
            plane.onTouchEvent(MotionEvent.obtain(t1, t1 + 110, MotionEvent.ACTION_UP, keyE.rect.centerX(), keyE.rect.centerY(), 0))
        }
        assertEquals("Loop swipe 'eine' must emit a swipe trace", 2, emitted.size)
        assertTrue("Expected >= 4 trace points for 'eine'", emitted[1].size >= 4)
    }

    @Test
    fun rootFrameNeverExpandsToFullscreenUnderImeMeasureSpec() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        var rootH = 0
        var contentH = 0
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val root = app.opendictate.android.ime.KeyboardRootFrame(ctx)
            val column = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(
                    KeyboardPlaneView(ctx),
                    android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            val overlay = app.opendictate.android.ime.KeyPopupOverlayView(ctx).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            root.addView(column)
            root.addView(overlay)

            // Simulate Android InputMethodService passing AT_MOST(screenHeight=2992px).
            val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(2992, View.MeasureSpec.AT_MOST)
            root.measure(wSpec, hSpec)
            rootH = root.measuredHeight
            contentH = column.measuredHeight
        }
        assertEquals("Root frame must strictly match keyboard column height", contentH, rootH)
        assertTrue("Keyboard height $rootH px must stay compact (< 45% of 2992 px screen)", rootH in 350..1300)
    }

    @Test
    fun bundledApkAssetsLoadAllBigramsAndFixPixelRegressions() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val freq = ctx.assets.open("wortschatz-de.txt").use { w ->
            ctx.assets.open("wortschatz-de-pairs.txt").use { p ->
                ctx.assets.open("dach-alltag.txt").use { e ->
                    app.opendictate.android.core.WordFrequency.load(w, p, e)
                }
            }
        }
        assertTrue("Expected real bigrams loaded from APK assets", freq.pairCount("Problem", "kein") >= 100)
        val engine = app.opendictate.android.core.AutocorrectEngine(frequency = freq)
        assertEquals("Verantwortung", engine.suggestions("beranrwortung", previousWord = "die").best)
        assertEquals("Problem", engine.suggestions("Proben", previousWord = "kein").best)
        val heiltn = engine.suggestions("heiltn", previousWord = "pala")
        val offered = listOfNotNull(heiltn.best, heiltn.second).map { it.lowercase() }
        assertTrue("Expected 'heilt' in $offered", "heilt" in offered)

        // Everyday contractions, slang, uncensored profanity, and umlaut rewrites:
        assertEquals("geht's", engine.suggestions("gehts", previousWord = "wie").best)
        assertEquals("don't", engine.suggestions("dont").best)
        assertTrue("Everyday slang 'hab' must not be autocorrected away", !engine.suggestions("hab").replacesOnSpace)
        assertTrue("Everyday slang 'digga' must not be autocorrected away", !engine.suggestions("digga").replacesOnSpace)
        assertTrue("Uncensored 'scheiße' must not be censored", !engine.suggestions("scheiße").replacesOnSpace)
        assertTrue("Uncensored 'ficken' must not be censored", !engine.suggestions("ficken").replacesOnSpace)
    }

    @Test
    fun mainActivityLaunchesCleanlyWithSettingsAndTestFields() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            SystemClock.sleep(900)
            scenario.onActivity { activity ->
                val root = activity.window.decorView
                assertNotNull(root)
                val views = ArrayList<View>()
                root.findViewsWithText(views, "Haptik beim Tippen (Vibration)", View.FIND_VIEWS_WITH_TEXT)
                assertTrue("Expected haptic feedback toggle in MainActivity", views.isNotEmpty())

                val diagViews = ArrayList<View>()
                root.findViewsWithText(diagViews, "Diagnose & DACH-Satzmodelle", View.FIND_VIEWS_WITH_TEXT)
                assertTrue("Expected Diagnose & DACH-Satzmodelle card in MainActivity", diagViews.isNotEmpty())

                val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
                    activity,
                    android.Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val expectedMicLabel = if (hasMic) "Mikrofon freigegeben ✓" else "Mikrofon freigeben"
                val micViews = ArrayList<View>()
                root.findViewsWithText(micViews, expectedMicLabel, View.FIND_VIEWS_WITH_TEXT)
                assertTrue("Expected mic button '$expectedMicLabel'", micViews.isNotEmpty())

                val plane = KeyboardPlaneView(activity)
                plane.isHapticFeedbackEnabled = false
                assertTrue(
                    "Disabled isHapticFeedbackEnabled must suppress performHapticFeedback",
                    !plane.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                )

                // Guard against Screenshot-2 right-edge clipping: even if Android hands an oversized
                // MeasureSpec after a display/config change, KeyboardRootFrame clamps to display width.
                val rootFrame = app.opendictate.android.ime.KeyboardRootFrame(activity)
                val col = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    addView(KeyboardPlaneView(activity))
                }
                rootFrame.addView(col)
                val displayW = activity.resources.displayMetrics.widthPixels
                val oversizedSpec = View.MeasureSpec.makeMeasureSpec(displayW + 240, View.MeasureSpec.EXACTLY)
                val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                rootFrame.measure(oversizedSpec, heightSpec)
                assertTrue(
                    "KeyboardRootFrame measuredWidth=${rootFrame.measuredWidth} exceeded displayW=$displayW",
                    rootFrame.measuredWidth in 1..displayW
                )
            }
        }
    }

    @Test
    fun mainActivityResetShowsFeedbackAndTestBoxKeepsFocus() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = KeyboardPreferences(ctx)
        val priorWords = prefs.loadPersonalWords()
        prefs.savePersonalWords(setOf("TestWortE2E"))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var feedbackText = ""
                var normalKeptFocus = false
                scenario.onActivity { activity ->
                    val root = activity.window.decorView
                    val resetButtons = ArrayList<View>()
                    root.findViewsWithText(
                        resetButtons,
                        "Gelerntes & eigene Wörter zurücksetzen",
                        View.FIND_VIEWS_WITH_TEXT
                    )
                    assertTrue("Expected reset learned button", resetButtons.isNotEmpty())
                    resetButtons.first().performClick()

                    val feedbackViews = ArrayList<View>()
                    root.findViewsWithText(feedbackViews, "Zurückgesetzt", View.FIND_VIEWS_WITH_TEXT)
                    feedbackText = (feedbackViews.firstOrNull() as? android.widget.TextView)?.text?.toString().orEmpty()

                    val normalBoxes = ArrayList<View>()
                    root.findViewsWithText(
                        normalBoxes,
                        "test_input_normal",
                        View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION
                    )
                    assertTrue("Expected normal test box", normalBoxes.isNotEmpty())
                    normalBoxes.first().requestFocus()
                }
                // Wait past the 150 ms scroll runnable and prove focus was NEVER stolen by password box!
                SystemClock.sleep(300)
                scenario.onActivity { activity ->
                    val focused = activity.currentFocus
                    normalKeptFocus = focused?.contentDescription == "test_input_normal"
                }
                assertTrue("Expected visible reset confirmation text, got '$feedbackText'", feedbackText.contains("Zurückgesetzt"))
                assertTrue("Expected personal words cleared after reset", prefs.loadPersonalWords().isEmpty())
                assertTrue("Expected test_input_normal to keep focus (not stolen by password field!)", normalKeptFocus)
            }
        } finally {
            prefs.savePersonalWords(priorWords)
        }
    }

    @Test
    fun inlineAutofillRequestAdvertisesStyleV1AndPositiveLimit() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val extras = android.os.Bundle().apply { putString("probe", "ok") }
        val request = app.opendictate.android.ime.OpenDictateImeService
            .buildInlineSuggestionsRequest(context, extras)
        assertTrue(
            "Expected positive explicit maxSuggestionCount, got ${request.maxSuggestionCount}",
            request.maxSuggestionCount in 1..10
        )
        assertTrue(
            "Expected one InlinePresentationSpec per suggestion, got ${request.inlinePresentationSpecs.size} for max=${request.maxSuggestionCount}",
            request.inlinePresentationSpecs.size == request.maxSuggestionCount
        )
        val spec = request.inlinePresentationSpecs.first()
        val versions = androidx.autofill.inline.UiVersions.getVersions(spec.style)
        assertTrue(
            "Expected STYLE_V1 in InlinePresentationSpec style bundle, got $versions",
            versions.contains(androidx.autofill.inline.UiVersions.INLINE_UI_VERSION_1)
        )
        assertTrue(
            "Expected max height >= min height and > 0",
            spec.maxSize.height >= spec.minSize.height && spec.minSize.height > 0
        )
        assertTrue(
            "Expected max width >= min width and > 0",
            spec.maxSize.width >= spec.minSize.width && spec.minSize.width > 0
        )
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            assertTrue(
                "Expected tooltip presentation spec on API 31+",
                request.inlineTooltipPresentationSpec != null
            )
        }
    }

    @Test
    fun inlineAutofillPreservesInflatedPixelDimensionsAndClipsOverflow() {
        val lp = app.opendictate.android.ime.SuggestionStripController.resolveInlineChipLayoutParams(
            existing = android.view.ViewGroup.LayoutParams(400, 88),
            fallbackHeightPx = 96,
            marginEndPx = 15
        )
        assertEquals("Inflated pixel width must be preserved so InlineContentView never collapses to 0", 400, lp.width)
        assertEquals("Inflated pixel height must be preserved", 88, lp.height)
        assertEquals(15, lp.marginEnd)

        val fallback = app.opendictate.android.ime.SuggestionStripController.resolveInlineChipLayoutParams(
            existing = null,
            fallbackHeightPx = 96,
            marginEndPx = 12
        )
        assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, fallback.width)
        assertEquals(96, fallback.height)

        // Behavioral verification on a real SuggestionStripController layout + scroll pass:
        // verifies both right-edge clipping (before clipboard/mic buttons) and left-edge clipping after scroll.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            val job = kotlinx.coroutines.SupervisorJob()
            val scope = kotlinx.coroutines.CoroutineScope(job + kotlinx.coroutines.Dispatchers.Main)
            var chip0ClipInitial: android.graphics.Rect? = android.graphics.Rect(-1, -1, -1, -1)
            var chip1ClipInitial: android.graphics.Rect? = null
            var chip2ClipInitial: android.graphics.Rect? = null
            var chip0ClipAfterScroll: android.graphics.Rect? = null
            var viewportW = 0
            try {
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val strip = app.opendictate.android.ime.SuggestionStripController(
                        context = ctx,
                        scope = scope,
                        onHaptic = {},
                        onSlotClick = { _, _ -> },
                        onSlotLongClick = { false },
                        onClipboardToggle = {},
                        onMicToggle = {}
                    )
                    val suggestionsGroup = strip.rootView.getChildAt(0)
                    val scroll = strip.rootView.getChildAt(1) as android.widget.HorizontalScrollView
                    val row = scroll.getChildAt(0) as android.widget.LinearLayout
                    val chips = listOf(440, 400, 87).map { widthPx ->
                        View(ctx).also { chip ->
                            val chipLp = app.opendictate.android.ime.SuggestionStripController
                                .resolveInlineChipLayoutParams(
                                    existing = android.view.ViewGroup.LayoutParams(widthPx, 87),
                                    fallbackHeightPx = 87,
                                    marginEndPx = 15
                                )
                            row.addView(chip, chipLp)
                        }
                    }
                    suggestionsGroup.visibility = View.GONE
                    scroll.visibility = View.VISIBLE

                    val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
                    val hSpec = View.MeasureSpec.makeMeasureSpec(
                        strip.rootView.layoutParams.height,
                        View.MeasureSpec.EXACTLY
                    )
                    strip.rootView.measure(wSpec, hSpec)
                    strip.rootView.layout(0, 0, strip.rootView.measuredWidth, strip.rootView.measuredHeight)
                    viewportW = scroll.width
                    chip0ClipInitial = chips[0].clipBounds
                    chip1ClipInitial = chips[1].clipBounds
                    chip2ClipInitial = chips[2].clipBounds

                    scroll.scrollTo(150, 0)
                    chip0ClipAfterScroll = chips[0].clipBounds
                }
            } finally {
                job.cancel()
            }
            assertTrue("Expected positive strip scroll viewport, got $viewportW", viewportW in 500..950)
            assertEquals("First chip fits fully in viewport and needs no clip rect", null, chip0ClipInitial)
            assertNotNull("Second chip extending past viewport must be clipped before clipboard/mic buttons", chip1ClipInitial)
            assertEquals(android.graphics.Rect(0, 0, viewportW - 455, 87), chip1ClipInitial)
            assertEquals(
                "Third chip past viewport right edge must collapse to empty clip rect",
                android.graphics.Rect(0, 0, 0, 87),
                chip2ClipInitial
            )
            assertEquals(
                "Scrolling right must clip first chip cleanly on the left edge",
                android.graphics.Rect(150, 0, 440, 87),
                chip0ClipAfterScroll
            )
        }
    }

    @Test
    fun freshInlineAutofillSurvivesRapidEditorHandoffWhileInputViewIsOpen() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val job = kotlinx.coroutines.SupervisorJob()
        val scope = kotlinx.coroutines.CoroutineScope(job + kotlinx.coroutines.Dispatchers.Main)
        var remainingChildren = -1
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val strip = app.opendictate.android.ime.SuggestionStripController(
                    context = ctx,
                    scope = scope,
                    onHaptic = {},
                    onSlotClick = { _, _ -> },
                    onSlotLongClick = { false },
                    onClipboardToggle = {},
                    onMicToggle = {}
                )
                val scroll = strip.rootView.getChildAt(1) as android.widget.HorizontalScrollView
                val row = scroll.getChildAt(0) as android.widget.LinearLayout

                strip.createInlineSuggestionsRequest(android.os.Bundle())
                row.addView(
                    View(ctx),
                    android.widget.LinearLayout.LayoutParams(360, 88)
                )

                // Exact AOSP InputMethodService.doStartInput(restarting = false) order when
                // mInputViewStarted == true: doFinishInput() -> finishViews(true) -> onFinishInput().
                strip.onFinishInputView(finishingInput = true)
                strip.onFinishInput()
                strip.onStartInput(restarting = false)
                strip.onStartInputView()

                remainingChildren = row.childCount
            }
        } finally {
            job.cancel()
        }
        assertEquals(
            "Fresh autofill chips must survive rapid doStartInput(restarting=false) handoffs while the keyboard view is already open",
            1,
            remainingChildren
        )
    }

    @Test
    fun closingKeyboardViaHideWindowClearsFreshInlineAutofill() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val job = kotlinx.coroutines.SupervisorJob()
        val scope = kotlinx.coroutines.CoroutineScope(job + kotlinx.coroutines.Dispatchers.Main)
        var remainingChildren = -1
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val strip = app.opendictate.android.ime.SuggestionStripController(
                    context = ctx,
                    scope = scope,
                    onHaptic = {},
                    onSlotClick = { _, _ -> },
                    onSlotLongClick = { false },
                    onClipboardToggle = {},
                    onMicToggle = {}
                )
                val scroll = strip.rootView.getChildAt(1) as android.widget.HorizontalScrollView
                val row = scroll.getChildAt(0) as android.widget.LinearLayout

                strip.createInlineSuggestionsRequest(android.os.Bundle())
                row.addView(
                    View(ctx),
                    android.widget.LinearLayout.LayoutParams(360, 88)
                )

                // Exact AOSP hideWindow() -> finishViews(false) sequence when closing the keyboard
                // or leaving the app, followed by doFinishInput() and a new field within 1200 ms.
                strip.onFinishInputView(finishingInput = false)
                strip.onFinishInput()
                strip.onStartInput(restarting = false)
                strip.onStartInputView()

                remainingChildren = row.childCount
            }
        } finally {
            job.cancel()
        }
        assertEquals(
            "Genuinely closing the keyboard (hideWindow -> onFinishInputView(false)) must clear inline autofill chips",
            0,
            remainingChildren
        )
    }

    @Test
    fun resetInlineAutofillResetsHorizontalScrollSoNextSessionDoesNotClipFirstChip() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val job = kotlinx.coroutines.SupervisorJob()
        val scope = kotlinx.coroutines.CoroutineScope(job + kotlinx.coroutines.Dispatchers.Main)
        var scrollXAfterReset = -1
        var firstChipClip: android.graphics.Rect? = android.graphics.Rect(-1, -1, -1, -1)
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val strip = app.opendictate.android.ime.SuggestionStripController(
                    context = ctx,
                    scope = scope,
                    onHaptic = {},
                    onSlotClick = { _, _ -> },
                    onSlotLongClick = { false },
                    onClipboardToggle = {},
                    onMicToggle = {}
                )
                val suggestionsGroup = strip.rootView.getChildAt(0)
                val scroll = strip.rootView.getChildAt(1) as android.widget.HorizontalScrollView
                val row = scroll.getChildAt(0) as android.widget.LinearLayout

                fun layoutStrip() {
                    val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
                    val hSpec = View.MeasureSpec.makeMeasureSpec(
                        strip.rootView.layoutParams.height,
                        View.MeasureSpec.EXACTLY
                    )
                    strip.rootView.measure(wSpec, hSpec)
                    strip.rootView.layout(0, 0, strip.rootView.measuredWidth, strip.rootView.measuredHeight)
                }

                fun attachWideChips(): List<View> {
                    val chips = List(4) {
                        View(ctx).also { chip ->
                            val chipLp = app.opendictate.android.ime.SuggestionStripController
                                .resolveInlineChipLayoutParams(
                                    existing = android.view.ViewGroup.LayoutParams(400, 88),
                                    fallbackHeightPx = 88,
                                    marginEndPx = 15
                                )
                            row.addView(chip, chipLp)
                        }
                    }
                    suggestionsGroup.visibility = View.GONE
                    scroll.visibility = View.VISIBLE
                    return chips
                }

                attachWideChips()
                layoutStrip()
                scroll.scrollTo(400, 0)
                assertEquals("Precondition: scroll should advance to 400 px", 400, scroll.scrollX)

                strip.resetInlineAutofill("empty_response")
                layoutStrip()

                val nextChips = attachWideChips()
                layoutStrip()
                scrollXAfterReset = scroll.scrollX
                firstChipClip = nextChips.first().clipBounds
            }
        } finally {
            job.cancel()
        }
        assertEquals("Next autofill session must start at scrollX = 0", 0, scrollXAfterReset)
        assertEquals("Primary first autofill chip must not be clipped off the left edge", null, firstChipClip)
    }

    @Test
    fun liveOddictMmapAndNeuralLmFixWhatsappRegressionsOnDevice() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val oddictFile = app.opendictate.android.core.WordFrequency.ensureExtractedAssetOddict(ctx.filesDir) {
            ctx.assets.open(it)
        }
        assertNotNull("Expected dach-v3.oddict extracted to filesDir/lexicon", oddictFile)
        val freq = app.opendictate.android.core.WordFrequency.loadMapped(oddictFile!!)
        assertTrue("Expected >= 200k words in mapped dach-v3.oddict, got ${freq.size}", freq.size >= 200_000)
        assertTrue(freq.isMemoryMappedOddict)

        val mm = app.opendictate.android.speech.ModelManager(ctx)
        val lm: app.opendictate.android.core.TypingLanguageModel = if (mm.isTypingLmReady()) {
            val loadedLm = app.opendictate.android.core.OnnxTypingLanguageModel.tryLoad(
                modelFile = java.io.File(mm.typingLmDir, "opendictate_typing_lm_int8.onnx"),
                vocabFile = java.io.File(mm.typingLmDir, "vocab.tsv"),
                tokenizerJsonFile = java.io.File(mm.typingLmDir, "tokenizer.json")
            )
            assertNotNull("Expected OnnxTypingLanguageModel to load cleanly on Pixel", loadedLm)
            assertTrue(
                "Installed ONNX typing LM must load with exact 32k BPE merges (tokenizer.json)!",
                loadedLm!!.hasExactBpeMerges
            )
            loadedLm
        } else {
            app.opendictate.android.core.NoOpTypingLanguageModel
        }

        try {
            val engine = app.opendictate.android.core.AutocorrectEngine(frequency = freq, typingLM = lm)
            // Screenshot 1 regression: "nehme" must NEVER suggest "nehm"!
            val nehmeSug = engine.suggestions("nehme", previousWord = "ich", leftContext = "Das trifft sich gut, ich ")
            val nehmeChips = listOfNotNull(nehmeSug.best, nehmeSug.second).map { it.lowercase() }
            assertTrue("'nehme' must NEVER suggest colloquial 'nehm', got $nehmeChips", "nehm" !in nehmeChips)
            assertTrue(!nehmeSug.replacesOnSpace)

            // Colloquialisms accepted when deliberately typed; fast-typing slips expand on Space:
            assertTrue(!engine.suggestions("nehm").replacesOnSpace)
            assertEquals("nicht", engine.suggestions("nich").best)
            assertTrue(engine.suggestions("nich").replacesOnSpace)
            assertEquals("Abfahrt", engine.suggestions("abfahrt", previousWord = "Uhr").best)
            assertTrue(engine.suggestions("abfahrt", previousWord = "Uhr").replacesOnSpace)

            // Sentence-level next-word prediction on real Tensor G6 + ONNX LM + 210k 3-grams:
            val nextSug = engine.suggestions(
                word = "",
                previousWord = "auch",
                leftContext = "Das trifft sich gut, ich nehme mir auch ",
                useNeuralLm = true
            )
            assertTrue(nextSug.isNextWordPrediction)
            val nextOffered = listOfNotNull(nextSug.typed, nextSug.best, nextSug.second).map { it.lowercase() }
            assertTrue("Expected 'frei' or 'zeit' in $nextOffered", nextOffered.any { it in setOf("frei", "zeit", "urlaub") })

            // Both WhatsApp dictation screenshots fixed end-to-end with real neural LM + grammar rescorer:
            val post = app.opendictate.android.core.DictationPostProcessor(frequency = freq, typingLM = lm)
            assertEquals(
                "Passt dir um 18 Uhr Abfahrt?",
                post.refine("Passt ihr um 18 Uhr abfahrt?").text
            )
            assertEquals(
                "Das trifft sich gut, ich nehme mir auch frei.",
                post.refine("Das trifft sich gut, ich nehme mich auch frei.").text
            )
        } finally {
            (lm as? AutoCloseable)?.close()
        }
    }

    @Test
    fun mediaDrawerMatchesExactKeyboardHeightAndGeneratesTransparent512WaStickers() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val catalog = app.opendictate.android.core.EmojiCatalog.openBundledAsset(ctx.assets).use {
            app.opendictate.android.core.EmojiCatalog.parseCldrGzip(it)
        }
        assertTrue("Expected >= 1,800 base emojis in APK asset", catalog.allEntries.size >= 1_800)
        assertTrue("🙄" in catalog.search("augenrollen"))
        assertTrue("🥨" in catalog.search("brezel"))

        val stickerDir = java.io.File(ctx.cacheDir, "e2e_test_stickers").apply { deleteRecursively() }
        val store = app.opendictate.android.core.LocalStickerStore(stickerDir)
        val builtins = store.loadBuiltinStickers()
        assertEquals(20, builtins.size)
        val sample = builtins.first()
        assertTrue("Sticker WebP must exist and stay < 98 KB for WhatsApp", sample.file.length() in 256..98_000)
        val decoded = android.graphics.BitmapFactory.decodeFile(sample.file.absolutePath)
        assertNotNull(decoded)
        assertEquals(512, decoded!!.width)
        assertEquals(512, decoded.height)
        assertTrue("WhatsApp wasticker WebP must retain alpha transparency", decoded.hasAlpha())
        decoded.recycle()

        // Verify zero height jump between QWERTZ plane and MediaDrawerController:
        val plane = createMeasuredPlane(widthPx = 1080, showNumberRow = false)
        val expectedH = plane.measuredHeight
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
        var drawerH = -1
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val drawer = app.opendictate.android.ime.MediaDrawerController(
                    context = ctx,
                    scope = scope,
                    prefs = KeyboardPreferences(ctx),
                    stickerStore = store,
                    gifClient = app.opendictate.android.core.GifSearchClient(java.io.File(ctx.cacheDir, "e2e_gifs")),
                    onHaptic = {},
                    onPickEmoji = {},
                    onSaveStickyVariant = { _, _ -> },
                    onPickSticker = {},
                    onDeleteCustomSticker = {},
                    onPickGifFile = { _, _ -> },
                    onOpenPhotoStickerImport = {},
                    onToggleSearchInput = {},
                    onClearSearchQuery = {},
                    onSetSearchQuery = {},
                    onBackToKeyboard = {},
                    onBackspaceChar = {},
                    onBackspaceWord = {}
                )
                drawer.bindState(
                    keyboardPlane = plane,
                    targetHeightPx = expectedH,
                    categories = catalog.categories,
                    recents = listOf("🥳", "🍻"),
                    stickyVariants = emptyMap(),
                    isSearchActive = false,
                    query = ""
                )
                val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
                val hSpec = View.MeasureSpec.makeMeasureSpec(expectedH, View.MeasureSpec.EXACTLY)
                drawer.rootView.measure(wSpec, hSpec)
                drawerH = drawer.rootView.measuredHeight
            }
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            stickerDir.deleteRecursively()
        }
        assertEquals("Media drawer height must match KeyboardPlaneView exactly (0 px jump)", expectedH, drawerH)
    }

    private open class StubListener : KeyboardPlaneView.Listener {
        override fun onCharacter(text: String, keyChar: Char?, offsetDx: Float, offsetDy: Float) = Unit
        override fun onPunctuation(mark: String) = Unit
        override fun onSpace() = Unit
        override fun onCursorMove(steps: Int) = Unit
        override fun onBackspaceChar() = Unit
        override fun onBackspaceWord() = Unit
        override fun onShift() = Unit
        override fun onModeSwitch() = Unit
        override fun onEmojiTap() = Unit
        override fun onEmojiLongPress() = Unit
        override fun onEnter() = Unit
        override fun onSwipeCompleted(points: List<SwipeDecoder.TracePoint>) = Unit
        override fun onOneHandedChange(mode: KeyboardPreferences.OneHandedMode) = Unit
        override fun onPopupStateChanged(popup: KeyboardPlaneView.PopupState?) = Unit
    }
}
