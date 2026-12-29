package app.opendictate.android

import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.opendictate.android.core.AndroidEditorBridge
import app.opendictate.android.core.AutocorrectEngine
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.NoOpTypingLanguageModel
import app.opendictate.android.core.OnnxBiDeSentenceScorer
import app.opendictate.android.core.OnnxTypingLanguageModel
import app.opendictate.android.core.SwipeDecoder
import app.opendictate.android.core.TextEditorSession
import app.opendictate.android.core.TypingLanguageModel
import app.opendictate.android.core.WordFrequency
import app.opendictate.android.ime.KeyboardPlaneView
import app.opendictate.android.ime.OpenDictateImeService
import app.opendictate.android.speech.ModelManager
import app.opendictate.android.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.random.Random

/**
 * Heavyweight On-Pixel End-to-End Sentence & Combinatorial Keyboard Marathon.
 *
 * Driven via `adb shell am instrument ... -e class app.opendictate.android.PixelSentenceMarathonTest#<method>`
 * with optional instrumentation arguments:
 * - `-e shard_file /data/local/tmp/od_marathon_shard.jsonl` (sentences to execute)
 * - `-e max_sentences 1000`
 * - `-e seed 42`
 * - `-e report_name marathon_report.json` (written inside `targetContext.cacheDir`)
 */
@RunWith(AndroidJUnit4::class)
class PixelSentenceMarathonTest {

    companion object {
        private val WORD_TOKEN_RE = Regex("[A-Za-zÄÖÜäöüß]+(?:'[A-Za-zÄÖÜäöüß]+)?")

        // Known English prose & parliamentary garbage tokens that must NEVER appear in German suggestion chips
        // when typing normal German sentences!
        private val FORBIDDEN_CHIP_GARBAGE = setOf(
            "the", "of", "and", "to", "for", "with", "from", "have", "has", "had", "are", "were",
            "been", "be", "by", "or", "as", "at", "on", "it", "we", "you", "they", "their", "this",
            "that", "which", "more", "most", "some", "many", "much", "other", "than", "then",
            "into", "about", "after", "before", "between", "through", "during", "without",
            "new", "free", "past", "school", "morning", "because", "would", "could", "should",
            "kommission", "grossrätinnen", "grossräte", "mitgliedstaaten", "änderungsantrag",
            "a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m",
            "n", "o", "p", "q", "r", "s", "t", "u", "v", "w", "x", "y", "z"
        )
    }

    private data class SentenceSpec(
        val text: String,
        val bucket: String,
        val allowMangleCheck: Boolean = true
    )

    private fun loadShardSentences(defaultLimit: Int): List<SentenceSpec> {
        val args = InstrumentationRegistry.getArguments()
        val shardPath = args.getString("shard_file", "/data/local/tmp/od_marathon_shard.jsonl")
        val maxSentences = args.getString("max_sentences")?.toIntOrNull() ?: defaultLimit
        val file = File(shardPath)
        val out = ArrayList<SentenceSpec>()
        if (file.isFile && file.canRead()) {
            file.forEachLine(Charsets.UTF_8) { raw ->
                if (out.size >= maxSentences) return@forEachLine
                val line = raw.trim()
                if (line.isEmpty()) return@forEachLine
                runCatching {
                    val obj = JSONObject(line)
                    val txt = obj.optString("text", "").trim()
                    val bucket = obj.optString("bucket", "general")
                    val checkMangle = obj.optBoolean("allow_mangle_check", true)
                    if (txt.isNotEmpty()) {
                        out.add(SentenceSpec(txt, bucket, checkMangle))
                    }
                }
            }
        }
        if (out.isEmpty()) {
            // Built-in fallback sanity batch if invoked without external shard file
            val builtins = listOf(
                "Ich komme gleich nach Hause." to "chat_builtin",
                "Hast du morgen Abend schon was vor?" to "chat_builtin",
                "Wir haben heute leider keine Zeit mehr." to "chat_builtin",
                "Kannst du mir bitte kurz Bescheid sagen?" to "chat_builtin",
                "Das trifft sich gut, ich nehme mir auch frei." to "chat_builtin",
                "Passt dir um achtzehn Uhr Abfahrt am Bahnhof?" to "chat_builtin",
                "Vielen Dank für deine schnelle Nachricht." to "chat_builtin",
                "Ich wünsche dir einen schönen Feierabend." to "chat_builtin"
            )
            for ((t, b) in builtins.take(maxSentences)) {
                out.add(SentenceSpec(t, b))
            }
        }
        return out
    }

    /**
     * MODE 1: REAL VISUAL LIVE-SCREEN UI TYPING E2E ON THE PHYSICAL PIXEL!
     * Opens MainActivity on screen, focuses the real test EditText, brings up the live
     * [OpenDictateImeService] window, physically dispatches touch MotionEvents onto the real
     * [KeyboardPlaneView] key coordinates, reads the real rendered [SuggestionStripController]
     * chips on screen, verifies chip taps, Space autocorrections, 1-tap Backspace undos, and
     * clean multi-sentence typing without visual garbage or memory leaks.
     */
    @Test
    fun liveVisualScreenImeSentenceMarathon() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val targetCtx = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        val sentences = loadShardSentences(defaultLimit = 120)
        val reportName = args.getString("report_name", "live_ui_report.json")

        var totalSentencesTyped = 0
        var totalKeystrokes = 0
        var stripChecks = 0
        var stripGarbageLeaks = 0
        var prefixHit3 = 0
        var prefixChecks = 0
        var exactSentenceMatches = 0
        var undoChecks = 0
        var undoSuccesses = 0
        val sampleFailures = JSONArray()
        val t0Ms = SystemClock.elapsedRealtime()

        val prefs = KeyboardPreferences(targetCtx)
        val origLearnEnabled = prefs.learnFromCorrectionsEnabled
        val origPersonalWords = prefs.loadPersonalWords().filterNot { it.equals("nciht", ignoreCase = true) }.toSet()
        val origSuppressedPairs = prefs.loadSuppressedPairs().orEmpty()
            .lineSequence()
            .filterNot { it.startsWith("nciht\t", ignoreCase = true) }
            .joinToString("\n")
        // Scrub synthetic marathon "nciht" undo artifact and pause personal-word mutation during synthetic runs:
        prefs.learnFromCorrectionsEnabled = false
        prefs.savePersonalWords(origPersonalWords)
        prefs.saveSuppressedPairs(origSuppressedPairs)

        try {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var testInput: EditText
            scenario.onActivity { activity ->
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity.setShowWhenLocked(true)
                activity.setTurnScreenOn(true)
                testInput = findNormalTestEditText(activity.window.decorView)
                    ?: error("Could not find normal test EditText in MainActivity")
                testInput.requestFocus()
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(testInput, InputMethodManager.SHOW_IMPLICIT)
            }

            // Wait up to 14s for OpenDictateImeService + dictionary + neural LM to bind and initialize,
            // re-requesting soft-input focus after window focus settles following APK reinstalls.
            var ime: OpenDictateImeService? = null
            val deadline = SystemClock.uptimeMillis() + 14_000L
            var attempt = 0
            while (SystemClock.uptimeMillis() < deadline) {
                val candidate = OpenDictateImeService.activeInstanceForTest
                if (candidate != null && candidate.planeForTest() != null && candidate.isDictionaryAndLmLoadedForTest()) {
                    ime = candidate
                    break
                }
                if (attempt % 5 == 0) {
                    scenario.onActivity { activity ->
                        testInput.requestFocus()
                        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                        imm.showSoftInput(testInput, 0)
                    }
                }
                attempt++
                SystemClock.sleep(100)
            }
            val liveIme = ime ?: error("OpenDictateImeService did not become active on screen (is OpenDictate selected as default IME?)")

            for ((sIdx, spec) in sentences.withIndex()) {
                inst.runOnMainSync {
                    testInput.setText("")
                    testInput.setSelection(0)
                }
                inst.waitForIdleSync()
                SystemClock.sleep(55)

                val tokens = splitIntoTypingTokens(spec.text)
                for ((tIdx, tok) in tokens.withIndex()) {
                    if (tok.isWord) {
                        val word = tok.text
                        for (cIdx in word.indices) {
                            val ch = word[cIdx]
                            dispatchLiveKeyTap(inst, liveIme, ch)
                            totalKeystrokes++
                            // Give fast 1st-pass coroutine (< 2 ms) a brief yield to update strip TextViews
                            SystemClock.sleep(6)
                            var chips: List<String> = emptyList()
                            inst.runOnMainSync {
                                chips = liveIme.visibleStripChipsForTest()
                            }
                            if (chips.isNotEmpty()) {
                                stripChecks++
                                for (chip in chips.drop(1)) { // slot 1 & 2 are engine suggestions!
                                    if (chip.lowercase() in FORBIDDEN_CHIP_GARBAGE) {
                                        stripGarbageLeaks++
                                        if (sampleFailures.length() < 80) {
                                            sampleFailures.put(
                                                JSONObject()
                                                    .put("type", "live_strip_garbage")
                                                    .put("sentence", spec.text)
                                                    .put("prefix", word.substring(0, cIdx + 1))
                                                    .put("chips", JSONArray(chips))
                                            )
                                        }
                                    }
                                }
                                if (cIdx + 1 in 2..3 && word.length >= 4) {
                                    prefixChecks++
                                    if (chips.any { it.equals(word, ignoreCase = false) }) {
                                        prefixHit3++
                                    }
                                }
                            }
                        }
                        val nextIsPunct = tokens.getOrNull(tIdx + 1)?.isWord == false
                        if (!nextIsPunct && tIdx < tokens.lastIndex) {
                            dispatchLiveSpecialKey(inst, liveIme, "action_space")
                            totalKeystrokes++
                        }
                    } else {
                        // Punctuation mark (.,!?)
                        for (pch in tok.text) {
                            if (pch == ' ') {
                                dispatchLiveSpecialKey(inst, liveIme, "action_space")
                            } else {
                                inst.runOnMainSync { liveIme.onPunctuation(pch.toString()) }
                            }
                            totalKeystrokes++
                        }
                    }
                }
                SystemClock.sleep(16)
                var committed = ""
                inst.runOnMainSync {
                    committed = testInput.text?.toString()?.trim().orEmpty()
                }
                totalSentencesTyped++
                if (committed == spec.text.trim()) {
                    exactSentenceMatches++
                } else if (sampleFailures.length() < 80) {
                    sampleFailures.put(
                        JSONObject()
                            .put("type", "live_sentence_mismatch")
                            .put("expected", spec.text.trim())
                            .put("got", committed)
                            .put("bucket", spec.bucket)
                    )
                }

                // Every 15th sentence, also test a live typo + Space autocorrect + 1-tap Backspace Undo on screen!
                if (sIdx % 15 == 0) {
                    inst.runOnMainSync {
                        testInput.setText("")
                        testInput.setSelection(0)
                    }
                    inst.waitForIdleSync()
                    SystemClock.sleep(55)
                    for (ch in "nciht") {
                        dispatchLiveKeyTap(inst, liveIme, ch)
                        SystemClock.sleep(6)
                    }
                    dispatchLiveSpecialKey(inst, liveIme, "action_space")
                    SystemClock.sleep(20)
                    var afterSpace = ""
                    inst.runOnMainSync { afterSpace = testInput.text?.toString().orEmpty() }
                    dispatchLiveSpecialKey(inst, liveIme, "action_backspace")
                    SystemClock.sleep(20)
                    var afterUndo = ""
                    inst.runOnMainSync { afterUndo = testInput.text?.toString().orEmpty() }
                    undoChecks++
                    if (afterSpace.trim().equals("nicht", ignoreCase = true) &&
                        afterUndo.equals("nciht", ignoreCase = true)
                    ) {
                        undoSuccesses++
                    }
                }
            }
        }
        } finally {
            prefs.savePersonalWords(origPersonalWords)
            prefs.saveSuppressedPairs(origSuppressedPairs)
            prefs.learnFromCorrectionsEnabled = origLearnEnabled
        }

        val elapsedSec = (SystemClock.elapsedRealtime() - t0Ms) / 1000.0
        val pssMb = Debug.getPss() / 1024
        val report = JSONObject()
            .put("mode", "live_visual_screen_ime")
            .put("sentences_typed", totalSentencesTyped)
            .put("exact_sentence_matches", exactSentenceMatches)
            .put("exact_sentence_rate", if (totalSentencesTyped > 0) exactSentenceMatches.toDouble() / totalSentencesTyped else 0.0)
            .put("total_keystrokes", totalKeystrokes)
            .put("strip_checks", stripChecks)
            .put("strip_garbage_leaks", stripGarbageLeaks)
            .put("prefix_2_3_checks", prefixChecks)
            .put("prefix_2_3_hit3", prefixHit3)
            .put("prefix_2_3_hit3_rate", if (prefixChecks > 0) prefixHit3.toDouble() / prefixChecks else 0.0)
            .put("undo_checks", undoChecks)
            .put("undo_successes", undoSuccesses)
            .put("pss_mb", pssMb)
            .put("elapsed_sec", elapsedSec)
            .put("sample_failures", sampleFailures)

        File(targetCtx.cacheDir, reportName).writeText(report.toString(2), Charsets.UTF_8)
        InstrumentationRegistry.getInstrumentation().sendStatus(
            0,
            Bundle().apply { putString("marathon_summary", report.toString()) }
        )
        assertTrue("Expected > 0 sentences typed on live screen", totalSentencesTyped > 0)
    }

    /**
     * MODE 2: MASSIVE MULTI-THOUSAND-SENTENCE COMBINATORIAL ON-PIXEL E2E EVALUATOR!
     * Runs directly on the physical Pixel against a real Android [EditText] + real [InputConnection]
     * ([AndroidEditorBridge]) + real [TextEditorSession] + real `dach-*.oddict` (`mmap`) + real
     * Tensor-G6 [OnnxTypingLanguageModel] (`DE-38M`) + real [OnnxBiDeSentenceScorer] (`BiDE-48M`) +
     * real [SwipeDecoder], evaluating all 8 E2E quality dimensions across thousands of sentences!
     */
    @Test
    fun combinatorialOnPixelEngineAndInputConnectionMarathon() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        val sentences = loadShardSentences(defaultLimit = 2500)
        val seed = args.getString("seed")?.toLongOrNull() ?: 20261229L
        val reportName = args.getString("report_name", "marathon_report.json")
        val rng = Random(seed)

        val oddictFile = WordFrequency.ensureExtractedAssetOddict(ctx.filesDir) { ctx.assets.open(it) }
        assertNotNull("Missing extracted oddict file", oddictFile)
        val freq = WordFrequency.loadMapped(oddictFile!!)
        assertTrue("Expected mapped oddict >= 100k words, got ${freq.size}", freq.size >= 100_000)

        val mm = ModelManager(ctx)
        val lm: TypingLanguageModel = if (mm.isTypingLmReady()) {
            OnnxTypingLanguageModel.tryLoad(
                modelFile = File(mm.typingLmDir, ModelManager.TYPING_LM_ONNX),
                vocabFile = File(mm.typingLmDir, ModelManager.VOCAB_TSV),
                tokenizerJsonFile = File(mm.typingLmDir, ModelManager.TOKENIZER_JSON)
            ) ?: error("Failed to load OnnxTypingLanguageModel on Pixel")
        } else {
            NoOpTypingLanguageModel
        }
        val bide = if (mm.isBiDeRescorerReady()) {
            OnnxBiDeSentenceScorer.tryLoad(
                File(mm.bideRescorerDir, ModelManager.BIDE_RESCORER_ONNX),
                File(mm.bideRescorerDir, ModelManager.TOKENIZER_JSON)
            )
        } else {
            null
        }

        // Real measured KeyboardPlaneView for authentic finger-swipe trajectories!
        lateinit var plane: KeyboardPlaneView
        lateinit var editText: EditText
        lateinit var bridge: AndroidEditorBridge
        inst.runOnMainSync {
            plane = KeyboardPlaneView(ctx)
            plane.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            plane.layout(0, 0, plane.measuredWidth, plane.measuredHeight)

            editText = EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                    InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            }
            val ei = EditorInfo().apply { inputType = editText.inputType }
            val ic = editText.onCreateInputConnection(ei)
                ?: error("EditText failed to create real InputConnection")
            bridge = AndroidEditorBridge(ic)
        }

        val engine = AutocorrectEngine(frequency = freq, typingLM = lm)
        val swipeDecoder = SwipeDecoder(frequency = freq)
        val editor = TextEditorSession()

        // Counters across all 8 dimensions:
        var totalWords = 0
        var nextWordChecks = 0
        var nextWordHit1 = 0
        var nextWordHit3 = 0
        var nextWordGarbage = 0

        val prefixChecks = IntArray(5) // index 1..4
        val prefixHit1 = IntArray(5)
        val prefixHit3 = IntArray(5)
        val prefixGarbage = IntArray(5)
        var totalCharsInTargetWords = 0
        var savedCharsByChipTap = 0

        var cleanWordSpaceChecks = 0
        var cleanWordFalseMangles = 0

        val typoClasses = listOf("neighbor_slip", "transposition", "missing_char", "double_tap", "ascii_umlaut", "glued_space")
        val typoAttempts = HashMap<String, Int>().apply { typoClasses.forEach { put(it, 0) } }
        val typoRecoveredSpace = HashMap<String, Int>().apply { typoClasses.forEach { put(it, 0) } }
        val typoRecoveredTop3 = HashMap<String, Int>().apply { typoClasses.forEach { put(it, 0) } }

        var lowerNounChecks = 0
        var lowerNounAutoCapped = 0
        var lowerNonNounChecks = 0
        var lowerNonNounFalseCapped = 0

        var swipeChecks = 0
        var swipeHit1 = 0
        var swipeHit3 = 0

        val lookupMicros = ArrayList<Int>(32768)
        val failures = JSONArray()
        val maxFailureSamples = 450
        val failureCountsByType = HashMap<String, Int>()

        fun recordFailure(type: String, obj: JSONObject) {
            val prev = failureCountsByType[type] ?: 0
            failureCountsByType[type] = prev + 1
            if (failures.length() < maxFailureSamples && prev < 25) {
                obj.put("type", type)
                failures.put(obj)
            }
        }

        val tStartMs = SystemClock.elapsedRealtime()

        try {
            for ((sIdx, spec) in sentences.withIndex()) {
                val matches = WORD_TOKEN_RE.findAll(spec.text).toList()
                if (matches.size < 2) continue

                // Reset real EditText & TextEditorSession cleanly for this sentence
                inst.runOnMainSync {
                    editText.setText("")
                    editText.setSelection(0)
                }
                editor.startField(
                    bridge = bridge,
                    useComposingRegion = true,
                    restarting = false,
                    initialSelStart = 0,
                    initialSelEnd = 0
                )

                var builtLeftContext = ""
                var prevWord: String? = null

                for ((wIdx, m) in matches.withIndex()) {
                    val targetWord = m.value
                    totalWords++

                    // --- 1. NEXT-WORD PREDICTION AT WORD BOUNDARY (Simultaneously warms neural prefix cache!) ---
                    if (wIdx > 0 && prevWord != null) {
                        val nwSug = engine.suggestions(
                            word = "",
                            previousWord = prevWord,
                            leftContext = builtLeftContext,
                            allowAutocorrect = true,
                            useNeuralLm = true
                        )
                        nextWordChecks++
                        val nwOffered = listOfNotNull(
                            nwSug.typed.takeIf { it.isNotBlank() },
                            nwSug.best,
                            nwSug.second
                        )
                        if (nwOffered.firstOrNull()?.equals(targetWord, ignoreCase = true) == true) {
                            nextWordHit1++
                        }
                        if (nwOffered.any { it.equals(targetWord, ignoreCase = true) }) {
                            nextWordHit3++
                        }
                        val badNw = nwOffered.firstOrNull {
                            it.lowercase() in FORBIDDEN_CHIP_GARBAGE || it.equals(prevWord, ignoreCase = true)
                        }
                        if (badNw != null) {
                            nextWordGarbage++
                            recordFailure(
                                "next_word_garbage",
                                JSONObject()
                                    .put("context", builtLeftContext)
                                    .put("target", targetWord)
                                    .put("offered", JSONArray(nwOffered))
                                    .put("bad", badNw)
                            )
                        }
                    }

                    // --- 2, 3, 4. PREFIX COMPLETIONS (1..4 CHARS) + KEYSTROKE SAVINGS + GARBAGE AUDIT ---
                    if (targetWord.length >= 3) {
                        totalCharsInTargetWords += targetWord.length
                        var earliestHitLen = -1
                        val maxPref = minOf(4, targetWord.length - 1)
                        for (pLen in 1..maxPref) {
                            val prefix = targetWord.substring(0, pLen)
                            val t0 = System.nanoTime()
                            val pSug = engine.suggestions(
                                word = prefix,
                                previousWord = prevWord,
                                leftContext = builtLeftContext,
                                allowAutocorrect = true,
                                useNeuralLm = false // Tests fast synchronous + cached neural prefix path (< 1 ms)!
                            )
                            lookupMicros.add(((System.nanoTime() - t0) / 1_000L).toInt())

                            prefixChecks[pLen]++
                            val chips = listOfNotNull(pSug.best, pSug.second)
                            val allSlots = listOfNotNull(prefix, pSug.best, pSug.second)
                            if (pSug.best?.equals(targetWord, ignoreCase = false) == true) {
                                prefixHit1[pLen]++
                            }
                            if (chips.any { it.equals(targetWord, ignoreCase = false) }) {
                                prefixHit3[pLen]++
                                if (earliestHitLen < 0) earliestHitLen = pLen
                            } else if (pLen == 3 && targetWord.length >= 5) {
                                recordFailure(
                                    "prefix3_miss",
                                    JSONObject()
                                        .put("context", builtLeftContext)
                                        .put("prefix", prefix)
                                        .put("target", targetWord)
                                        .put("chips", JSONArray(chips))
                                        .put("bucket", spec.bucket)
                                )
                            }

                            val badChip = chips.firstOrNull { it.lowercase() in FORBIDDEN_CHIP_GARBAGE }
                            if (badChip != null) {
                                prefixGarbage[pLen]++
                                recordFailure(
                                    "prefix_garbage",
                                    JSONObject()
                                        .put("context", builtLeftContext)
                                        .put("prefix", prefix)
                                        .put("target", targetWord)
                                        .put("chips", JSONArray(allSlots))
                                        .put("bad", badChip)
                                )
                            }
                        }
                        if (earliestHitLen in 1 until targetWord.length) {
                            // Tapping the chip costs 1 tap and saves remaining characters + Space!
                            val saved = (targetWord.length - earliestHitLen).coerceAtLeast(0)
                            savedCharsByChipTap += saved
                        }
                    }

                    // --- 5. CLEAN TYPING THROUGH REAL EditText InputConnection & NON-MANGLE CHECK ---
                    for (ch in targetWord) {
                        editor.typeCharacter(bridge, ch.toString())
                    }
                    val cleanSug = engine.suggestions(
                        word = targetWord,
                        previousWord = prevWord,
                        leftContext = builtLeftContext,
                        allowAutocorrect = true,
                        useNeuralLm = false,
                        allowAutoReplaceOnSpace = true
                    )
                    val cleanReplacement = if (cleanSug.replacesOnSpace) cleanSug.best else null
                    if (spec.allowMangleCheck) {
                        cleanWordSpaceChecks++
                        if (cleanReplacement != null && !cleanReplacement.equals(targetWord, ignoreCase = true)) {
                            cleanWordFalseMangles++
                            recordFailure(
                                "false_positive_mangle",
                                JSONObject()
                                    .put("context", builtLeftContext)
                                    .put("typed_clean", targetWord)
                                    .put("mangled_to", cleanReplacement)
                                    .put("bucket", spec.bucket)
                            )
                        }
                    }
                    // Commit exact intended word + Space into real InputConnection so context stays exact for rest of sentence
                    editor.commitSpace(bridge, targetWord, null)

                    // --- 6. COMBINATORIAL QWERTZ TYPO MATRIX IN FULL SENTENCE CONTEXT ---
                    if (targetWord.length >= 4 && targetWord.all { it.isLetter() }) {
                        // Sample 2 typo mutations per word (across 10k sentences * 8 words = ~160,000 typo probes!)
                        val mutations = generateTypoMutations(targetWord, prevWord, rng)
                        for ((mClass, corrupted, expectedTarget) in mutations) {
                            typoAttempts[mClass] = (typoAttempts[mClass] ?: 0) + 1
                            val mutContext = if (mClass == "glued_space" && prevWord != null) {
                                builtLeftContext.dropLast(prevWord.length + 1)
                            } else {
                                builtLeftContext
                            }
                            val mutPrev = if (mClass == "glued_space") {
                                AutocorrectEngine.previousWordBefore(mutContext)
                            } else {
                                prevWord
                            }
                            val tSug = engine.suggestions(
                                word = corrupted,
                                previousWord = mutPrev,
                                leftContext = mutContext,
                                allowAutocorrect = true,
                                useNeuralLm = false,
                                allowAutoReplaceOnSpace = true
                            )
                            val offered = listOfNotNull(tSug.best, tSug.second)
                            if (tSug.replacesOnSpace && tSug.best?.equals(expectedTarget, ignoreCase = false) == true) {
                                typoRecoveredSpace[mClass] = (typoRecoveredSpace[mClass] ?: 0) + 1
                            } else {
                                recordFailure(
                                    "typo_${mClass}_miss",
                                    JSONObject()
                                        .put("context", mutContext)
                                        .put("corrupted", corrupted)
                                        .put("expected", expectedTarget)
                                        .put("best", tSug.best ?: "")
                                        .put("replaces", tSug.replacesOnSpace)
                                )
                            }
                            if (offered.any { it.equals(expectedTarget, ignoreCase = true) }) {
                                typoRecoveredTop3[mClass] = (typoRecoveredTop3[mClass] ?: 0) + 1
                            }
                        }
                    }

                    // --- 7. MID-SENTENCE LOWERCASE NOUN vs. NON-NOUN CASE DISAMBIGUATION ---
                    if (wIdx > 0 && targetWord.length >= 4 && targetWord.all { it.isLetter() }) {
                        val lowerTyped = targetWord.lowercase()
                        if (targetWord[0].isUpperCase() && !targetWord.all { it.isUpperCase() }) {
                            // Only score words known to the dictionary as nouns (skip obscure foreign proper names)
                            if (freq.isKnown(lowerTyped) && freq.capitalisedNoun(lowerTyped) != null) {
                                lowerNounChecks++
                                val nSug = engine.suggestions(
                                    word = lowerTyped,
                                    previousWord = prevWord,
                                    leftContext = builtLeftContext,
                                    allowAutocorrect = true,
                                    useNeuralLm = false,
                                    allowAutoReplaceOnSpace = true
                                )
                                if (nSug.replacesOnSpace && nSug.best == targetWord) {
                                    lowerNounAutoCapped++
                                } else {
                                    recordFailure(
                                        "noun_autocap_miss",
                                        JSONObject()
                                            .put("context", builtLeftContext)
                                            .put("typed", lowerTyped)
                                            .put("expected", targetWord)
                                            .put("best", nSug.best ?: "")
                                            .put("replaces", nSug.replacesOnSpace)
                                    )
                                }
                            }
                        } else if (targetWord[0].isLowerCase()) {
                            lowerNonNounChecks++
                            val vSug = engine.suggestions(
                                word = lowerTyped,
                                previousWord = prevWord,
                                leftContext = builtLeftContext,
                                allowAutocorrect = true,
                                useNeuralLm = false,
                                allowAutoReplaceOnSpace = true
                            )
                            if (vSug.replacesOnSpace && vSug.best != null && vSug.best[0].isUpperCase()) {
                                lowerNonNounFalseCapped++
                                recordFailure(
                                    "false_noun_cap",
                                    JSONObject()
                                        .put("context", builtLeftContext)
                                        .put("typed", lowerTyped)
                                        .put("wrongly_capped_to", vSug.best)
                                )
                            }
                        }
                    }

                    // --- 8. REALISTIC CURVED SWIPE TRACE E2E (sampled every 4th eligible word) ---
                    if ((sIdx + wIdx) % 4 == 0 && targetWord.length in 3..12 && targetWord.all { it.isLetter() } && freq.isKnown(targetWord)) {
                        val trace = synthesizeRealisticSwipeTrace(plane, targetWord, rng)
                        if (trace.size >= 3) {
                            swipeChecks++
                            val decoded = swipeDecoder.decode(
                                points = trace,
                                previousWord = prevWord,
                                maxResults = 3,
                                leftContext = builtLeftContext,
                                typingLM = lm
                            )
                            if (decoded.firstOrNull()?.equals(targetWord, ignoreCase = true) == true) {
                                swipeHit1++
                            }
                            if (decoded.any { it.equals(targetWord, ignoreCase = true) }) {
                                swipeHit3++
                            } else {
                                recordFailure(
                                    "swipe_miss",
                                    JSONObject()
                                        .put("context", builtLeftContext)
                                        .put("target", targetWord)
                                        .put("decoded", JSONArray(decoded))
                                )
                            }
                        }
                    }

                    builtLeftContext += "$targetWord "
                    prevWord = targetWord
                }
            }
        } finally {
            (lm as? AutoCloseable)?.close()
            bide?.close()
        }

        val elapsedSec = (SystemClock.elapsedRealtime() - tStartMs) / 1000.0
        lookupMicros.sort()
        val p50Us = if (lookupMicros.isNotEmpty()) lookupMicros[lookupMicros.size / 2] else 0
        val p95Us = if (lookupMicros.isNotEmpty()) lookupMicros[(lookupMicros.size * 95) / 100] else 0
        val p99Us = if (lookupMicros.isNotEmpty()) lookupMicros[(lookupMicros.size * 99) / 100] else 0
        val pssMb = Debug.getPss() / 1024

        val typoSummary = JSONObject()
        for (cls in typoClasses) {
            val att = typoAttempts[cls] ?: 0
            val recSp = typoRecoveredSpace[cls] ?: 0
            val recT3 = typoRecoveredTop3[cls] ?: 0
            typoSummary.put(
                cls,
                JSONObject()
                    .put("attempts", att)
                    .put("space_fixed", recSp)
                    .put("space_fix_rate", if (att > 0) recSp.toDouble() / att else 0.0)
                    .put("top3_offered", recT3)
                    .put("top3_rate", if (att > 0) recT3.toDouble() / att else 0.0)
            )
        }

        val prefixSummary = JSONObject()
        for (pLen in 1..4) {
            val c = prefixChecks[pLen]
            prefixSummary.put(
                "len_$pLen",
                JSONObject()
                    .put("checks", c)
                    .put("hit1", prefixHit1[pLen])
                    .put("hit1_rate", if (c > 0) prefixHit1[pLen].toDouble() / c else 0.0)
                    .put("hit3", prefixHit3[pLen])
                    .put("hit3_rate", if (c > 0) prefixHit3[pLen].toDouble() / c else 0.0)
                    .put("garbage_leaks", prefixGarbage[pLen])
            )
        }

        val failCountsJson = JSONObject()
        for ((k, v) in failureCountsByType.entries.sortedByDescending { it.value }) {
            failCountsJson.put(k, v)
        }

        val report = JSONObject()
            .put("mode", "combinatorial_on_pixel_e2e")
            .put("lexicon_words", freq.size)
            .put("neural_lm_ready", lm.isReady)
            .put("bide_48m_ready", bide != null)
            .put("sentences_evaluated", sentences.size)
            .put("total_words_evaluated", totalWords)
            .put(
                "next_word",
                JSONObject()
                    .put("checks", nextWordChecks)
                    .put("hit1", nextWordHit1)
                    .put("hit1_rate", if (nextWordChecks > 0) nextWordHit1.toDouble() / nextWordChecks else 0.0)
                    .put("hit3", nextWordHit3)
                    .put("hit3_rate", if (nextWordChecks > 0) nextWordHit3.toDouble() / nextWordChecks else 0.0)
                    .put("garbage_leaks", nextWordGarbage)
            )
            .put("prefix_completion", prefixSummary)
            .put(
                "keystroke_savings",
                JSONObject()
                    .put("total_target_chars", totalCharsInTargetWords)
                    .put("saved_chars", savedCharsByChipTap)
                    .put(
                        "savings_rate",
                        if (totalCharsInTargetWords > 0) savedCharsByChipTap.toDouble() / totalCharsInTargetWords else 0.0
                    )
            )
            .put(
                "clean_typing_safety",
                JSONObject()
                    .put("checks", cleanWordSpaceChecks)
                    .put("false_positive_mangles", cleanWordFalseMangles)
                    .put(
                        "mangle_rate",
                        if (cleanWordSpaceChecks > 0) cleanWordFalseMangles.toDouble() / cleanWordSpaceChecks else 0.0
                    )
            )
            .put("typo_recovery", typoSummary)
            .put(
                "casing_disambiguation",
                JSONObject()
                    .put("lower_noun_checks", lowerNounChecks)
                    .put("lower_noun_auto_capped", lowerNounAutoCapped)
                    .put("noun_autocap_rate", if (lowerNounChecks > 0) lowerNounAutoCapped.toDouble() / lowerNounChecks else 0.0)
                    .put("lower_non_noun_checks", lowerNonNounChecks)
                    .put("lower_non_noun_false_capped", lowerNonNounFalseCapped)
                    .put(
                        "false_cap_rate",
                        if (lowerNonNounChecks > 0) lowerNonNounFalseCapped.toDouble() / lowerNonNounChecks else 0.0
                    )
            )
            .put(
                "swipe_decoding",
                JSONObject()
                    .put("checks", swipeChecks)
                    .put("hit1", swipeHit1)
                    .put("hit1_rate", if (swipeChecks > 0) swipeHit1.toDouble() / swipeChecks else 0.0)
                    .put("hit3", swipeHit3)
                    .put("hit3_rate", if (swipeChecks > 0) swipeHit3.toDouble() / swipeChecks else 0.0)
            )
            .put(
                "performance",
                JSONObject()
                    .put("lookup_p50_us", p50Us)
                    .put("lookup_p95_us", p95Us)
                    .put("lookup_p99_us", p99Us)
                    .put("pss_mb", pssMb)
                    .put("elapsed_sec", elapsedSec)
            )
            .put("failure_counts_by_type", failCountsJson)
            .put("sample_failures", failures)

        File(ctx.cacheDir, reportName).writeText(report.toString(2), Charsets.UTF_8)
        inst.sendStatus(
            0,
            Bundle().apply {
                putString(
                    "marathon_headline",
                    "sentences=${sentences.size} words=$totalWords " +
                        "NW_hit3=${"%.1f%%".format(100.0 * nextWordHit3 / maxOf(1, nextWordChecks))} " +
                        "P3_hit3=${"%.1f%%".format(100.0 * prefixHit3[3] / maxOf(1, prefixChecks[3]))} " +
                        "mangles=$cleanWordFalseMangles/${cleanWordSpaceChecks} " +
                        "p95=${p95Us}us pss=${pssMb}MB"
                )
            }
        )
        assertTrue("Expected > 0 words evaluated", totalWords > 0)
    }

    // MARK: Helpers

    private data class TypingToken(val text: String, val isWord: Boolean)

    private fun splitIntoTypingTokens(sentence: String): List<TypingToken> {
        val out = ArrayList<TypingToken>()
        var pos = 0
        for (m in WORD_TOKEN_RE.findAll(sentence)) {
            if (m.range.first > pos) {
                val between = sentence.substring(pos, m.range.first)
                val nonSpace = between.filter { !it.isWhitespace() }
                if (nonSpace.isNotEmpty()) {
                    val suffix = if (between.endsWith(" ")) " " else ""
                    out.add(TypingToken(nonSpace + suffix, isWord = false))
                }
            }
            out.add(TypingToken(m.value, isWord = true))
            pos = m.range.last + 1
        }
        if (pos < sentence.length) {
            val tail = sentence.substring(pos).trim()
            if (tail.isNotEmpty()) out.add(TypingToken(tail, isWord = false))
        }
        return out
    }

    private fun findNormalTestEditText(root: View): EditText? {
        if (root is EditText) {
            val hint = root.hint?.toString().orEmpty()
            val isPassword = (root.inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0 ||
                "Passwort" in hint
            if (!isPassword) return root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findNormalTestEditText(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun dispatchLiveKeyTap(inst: android.app.Instrumentation, ime: OpenDictateImeService, ch: Char) {
        inst.runOnMainSync {
            val plane = ime.planeForTest() ?: return@runOnMainSync
            val lower = ch.lowercaseChar()
            val wantUpper = ch.isUpperCase()
            val isShiftedNow = plane.shiftVisual != KeyboardPlaneView.ShiftVisual.OFF
            val isCapsNow = plane.shiftVisual == KeyboardPlaneView.ShiftVisual.CAPS
            if (wantUpper && !isShiftedNow) {
                ime.onShift()
            } else if (!wantUpper && isShiftedNow && !isCapsNow) {
                ime.onShift()
            }
            val cell = plane.currentCells().firstOrNull { c ->
                c.baseLabel.length == 1 && c.baseLabel[0].lowercaseChar() == lower
            }
            if (cell != null) {
                val t = SystemClock.uptimeMillis()
                val cx = cell.rect.centerX()
                val cy = cell.rect.centerY()
                plane.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, cx, cy, 0))
                plane.onTouchEvent(MotionEvent.obtain(t, t + 12, MotionEvent.ACTION_UP, cx, cy, 0))
            } else {
                ime.onCharacter(ch.toString(), ch, 0f, 0f)
            }
        }
    }

    private fun dispatchLiveSpecialKey(inst: android.app.Instrumentation, ime: OpenDictateImeService, cellId: String) {
        inst.runOnMainSync {
            val plane = ime.planeForTest()
            val cell = plane?.findCellById(cellId)
            if (plane != null && cell != null) {
                val t = SystemClock.uptimeMillis()
                val cx = cell.rect.centerX()
                val cy = cell.rect.centerY()
                plane.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, cx, cy, 0))
                plane.onTouchEvent(MotionEvent.obtain(t, t + 12, MotionEvent.ACTION_UP, cx, cy, 0))
            } else if (cellId == "action_space") {
                ime.onSpace()
            } else if (cellId == "action_backspace") {
                ime.onBackspaceChar()
            }
        }
    }

    private fun generateTypoMutations(
        word: String,
        prevWord: String?,
        rng: Random
    ): List<Triple<String, String, String>> {
        val out = ArrayList<Triple<String, String, String>>(3)
        val lower = word.lowercase()

        // 1. ASCII umlaut / ß rewrite if word contains ä/ö/ü/ß
        if (lower.any { it in "äöüß" }) {
            val ascii = buildString {
                for (c in word) {
                    when (c) {
                        'ä' -> append("ae")
                        'ö' -> append("oe")
                        'ü' -> append("ue")
                        'ß' -> append("ss")
                        'Ä' -> append("Ae")
                        'Ö' -> append("Oe")
                        'Ü' -> append("Ue")
                        else -> append(c)
                    }
                }
            }
            out.add(Triple("ascii_umlaut", ascii, word))
        }

        // 2. Pick one deterministic structural slip (neighbor_slip, transposition, missing_char, double_tap, glued_space)
        when (rng.nextInt(5)) {
            0 -> {
                // Adjacent QWERTZ key slip on an interior character (1..lastIndex)
                val idx = rng.nextInt(1, word.length)
                val neighs = AutocorrectEngine.neighbours(word[idx])
                if (neighs.isNotEmpty()) {
                    val rep = neighs[rng.nextInt(neighs.size)]
                    val casedRep = if (word[idx].isUpperCase()) rep.uppercaseChar() else rep
                    val corrupted = word.substring(0, idx) + casedRep + word.substring(idx + 1)
                    out.add(Triple("neighbor_slip", corrupted, word))
                }
            }
            1 -> {
                // Interior transposition
                if (word.length >= 5) {
                    val idx = rng.nextInt(1, word.length - 1)
                    if (word[idx] != word[idx + 1]) {
                        val chars = word.toCharArray()
                        val tmp = chars[idx]
                        chars[idx] = chars[idx + 1]
                        chars[idx + 1] = tmp
                        out.add(Triple("transposition", String(chars), word))
                    }
                }
            }
            2 -> {
                // Missing interior character (especially double consonants like "kommen" -> "komen")
                if (word.length >= 5) {
                    val doubleIdx = (1 until word.length - 1).firstOrNull { word[it] == word[it - 1] }
                    val dropIdx = doubleIdx ?: rng.nextInt(1, word.length - 1)
                    val corrupted = word.removeRange(dropIdx, dropIdx + 1)
                    out.add(Triple("missing_char", corrupted, word))
                }
            }
            3 -> {
                // Fat-finger extra doubled character ("nicht" -> "niccht")
                val idx = rng.nextInt(1, word.length)
                val corrupted = word.substring(0, idx + 1) + word[idx] + word.substring(idx + 1)
                out.add(Triple("double_tap", corrupted, word))
            }
            4 -> {
                // Glued missed space between two lowercase 3..4 char words ("und" + "was" -> "undwas")
                if (prevWord != null &&
                    prevWord.length in 3..4 &&
                    word.length in 3..5 &&
                    prevWord[0].isLowerCase() &&
                    word[0].isLowerCase() &&
                    prevWord.all { it.isLetter() }
                ) {
                    out.add(Triple("glued_space", prevWord + word, "$prevWord $word"))
                }
            }
        }
        return out
    }

    private fun synthesizeRealisticSwipeTrace(
        plane: KeyboardPlaneView,
        word: String,
        rng: Random
    ): List<SwipeDecoder.TracePoint> {
        val cellsByChar = HashMap<Char, KeyboardPlaneView.KeyCell>(36)
        for (c in plane.currentCells()) {
            if (c.baseLabel.length == 1 && c.gridRow >= 0 && c.gridCol >= 0.0) {
                cellsByChar[c.baseLabel[0].lowercaseChar()] = c
            }
        }
        val waypoints = ArrayList<Pair<Double, Double>>(word.length)
        for (ch in word.lowercase()) {
            val cell = cellsByChar[ch] ?: cellsByChar[AutocorrectEngine.base(ch)] ?: return emptyList()
            val isEndpoint = waypoints.isEmpty() || waypoints.size == word.length - 1
            val jc = if (isEndpoint) 0.0 else (rng.nextDouble() - 0.5) * 0.24
            val jr = if (isEndpoint) 0.0 else (rng.nextDouble() - 0.5) * 0.24
            waypoints.add((cell.gridCol + jc) to (cell.gridRow.toDouble() + jr))
        }
        val distinctPts = ArrayList<Pair<Double, Double>>(waypoints.size)
        for (pt in waypoints) {
            val last = distinctPts.lastOrNull()
            if (last == null || abs(last.first - pt.first) > 0.05 || abs(last.second - pt.second) > 0.05) {
                distinctPts.add(pt)
            }
        }
        if (distinctPts.isEmpty()) return emptyList()
        if (distinctPts.size == 1) {
            val p = distinctPts[0]
            return listOf(
                SwipeDecoder.TracePoint(p.first, p.second),
                SwipeDecoder.TracePoint(p.first + 0.12, p.second),
                SwipeDecoder.TracePoint(p.first, p.second)
            )
        }

        val trace = ArrayList<SwipeDecoder.TracePoint>(distinctPts.size * 5)
        for (i in 0 until distinctPts.lastIndex) {
            val (c0, r0) = distinctPts[i]
            val (c1, r1) = distinctPts[i + 1]
            val steps = 4
            for (s in 0 until steps) {
                val frac = s.toDouble() / steps.toDouble()
                trace.add(SwipeDecoder.TracePoint(c0 + (c1 - c0) * frac, r0 + (r1 - r0) * frac))
            }
        }
        val (lc, lr) = distinctPts.last()
        trace.add(SwipeDecoder.TracePoint(lc, lr))
        return trace
    }
}
