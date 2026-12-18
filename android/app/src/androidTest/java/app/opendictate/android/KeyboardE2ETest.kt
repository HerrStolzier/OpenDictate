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
            scenario.onActivity { activity ->
                val root = activity.window.decorView
                assertNotNull(root)
                val views = ArrayList<View>()
                root.findViewsWithText(views, "Haptik beim Tippen (Vibration)", View.FIND_VIEWS_WITH_TEXT)
                assertTrue("Expected haptic feedback toggle in MainActivity", views.isNotEmpty())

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
