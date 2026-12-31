package app.opendictate.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import app.opendictate.android.R
import app.opendictate.android.core.AutocorrectEngine
import app.opendictate.android.core.KeyboardHealthMonitor
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.LearnedCorrectionsStore
import app.opendictate.android.core.LocalStickerStore
import app.opendictate.android.core.RecoveryStore
import app.opendictate.android.core.WordFrequency
import app.opendictate.android.ime.OpenDictateImeService
import app.opendictate.android.ime.RichContentCommitter
import app.opendictate.android.speech.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Companion setup, keyboard settings, diagnostics, and live test screen for OpenDictate Android
 * (100% local, zero API keys, zero cloud sync).
 */
class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: KeyboardPreferences
    private lateinit var modelManager: ModelManager
    private lateinit var recoveryStore: RecoveryStore
    private lateinit var healthMonitor: KeyboardHealthMonitor
    private lateinit var stickerStore: LocalStickerStore

    private lateinit var micStatus: TextView
    private lateinit var micBtn: Button
    private lateinit var imeStatus: TextView
    private lateinit var speechModelStatus: TextView
    private lateinit var typingLmStatus: TextView
    private lateinit var healthStatus: TextView
    private lateinit var stickerStatus: TextView
    private lateinit var deleteCustomStickersBtn: Button
    private lateinit var onlineGifToggle: CheckBox
    private lateinit var recoveryStatus: TextView
    private lateinit var recoveryDeleteBtn: Button
    private lateinit var learnedStatus: TextView
    private lateinit var learnedFeedback: TextView
    private lateinit var resetLearnedBtn: Button
    private lateinit var heightBtn: Button
    private lateinit var oneHandBtn: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var downloadBtn: Button
    private lateinit var deleteModelBtn: Button
    private var resetLabelJob: Job? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshState() }

    private val pickStickerMediaLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            importUserStickerUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = KeyboardPreferences(applicationContext)
        modelManager = ModelManager(applicationContext)
        recoveryStore = RecoveryStore(File(filesDir, "recovery"))
        healthMonitor = KeyboardHealthMonitor(applicationContext)
        stickerStore = LocalStickerStore(File(filesDir, "stickers"))

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        val bg = ContextCompat.getColor(this, R.color.od_bg)
        val ink = ContextCompat.getColor(this, R.color.od_ink)
        val muted = ContextCompat.getColor(this, R.color.od_ink_muted)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
            clipToPadding = true
            isFillViewport = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        container.addView(TextView(this).apply {
            text = "OpenDictate"
            setTextColor(ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
        })
        container.addView(TextView(this).apply {
            text = "100 % lokal auf deinem Android-Gerät – ohne Konto, ohne API-Schlüssel."
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(4), 0, dp(18))
        })

        // Card 1: Microphone
        micStatus = statusLabel()
        micBtn = primaryButton("Mikrofon freigeben") {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        container.addView(card("1. Mikrofon erlauben", micStatus, listOf(micBtn)))

        // Card 2: Enable & select keyboard
        imeStatus = statusLabel()
        container.addView(card("2. Tastatur einschalten", imeStatus, listOf(
            primaryButton("Tastatur-Einstellungen öffnen") {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            },
            secondaryButton("OpenDictate als Tastatur wählen") {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            }
        )))

        // Card 3: Local Speech Model (Parakeet ONNX INT8)
        speechModelStatus = statusLabel()
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        downloadBtn = primaryButton("Parakeet laden (~670 MB)") { startSpeechDownload() }
        deleteModelBtn = secondaryButton("Sprachmodell löschen") {
            modelManager.deleteSpeechModel()
            refreshState()
            speechModelStatus.text = "Sprachmodell gelöscht. Du kannst es jederzeit erneut laden."
            showToast("Sprachmodell gelöscht.")
        }
        container.addView(card("3. Lokales Sprachmodell (Parakeet)", speechModelStatus, listOf(progressBar, downloadBtn, deleteModelBtn)))

        // Card 4: Keyboard Ergonomics & Comfort Settings
        val settingsGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        settingsGroup.addView(settingToggle("Haptik beim Tippen (Vibration)", prefs.hapticFeedbackEnabled) {
            prefs.hapticFeedbackEnabled = it
        })
        settingsGroup.addView(settingToggle("Eigene Zahlenreihe oben", prefs.showNumberRow) {
            prefs.showNumberRow = it
        })
        settingsGroup.addView(settingToggle("Doppel-Leertaste fügt Punkt (. ) ein", prefs.doubleSpacePeriod) {
            prefs.doubleSpacePeriod = it
        })
        settingsGroup.addView(settingToggle("Wisch-Tippen (über Tasten gleiten)", prefs.swipeTypingEnabled) {
            prefs.swipeTypingEnabled = it
        })
        settingsGroup.addView(settingToggle("Adaptives Tippen lernen (Gummiband-Schutz ±8 %)", prefs.adaptiveTouchEnabled) {
            prefs.adaptiveTouchEnabled = it
        })
        settingsGroup.addView(settingToggle("Aus deinen Korrekturen lernen (nur lokal)", prefs.learnFromCorrectionsEnabled) {
            prefs.learnFromCorrectionsEnabled = it
        })
        settingsGroup.addView(settingToggle("Lokale Zwischenablage-Leiste (60 Min.)", prefs.clipboardStripEnabled) {
            prefs.clipboardStripEnabled = it
        })
        settingsGroup.addView(settingToggle("Gesprochene Satzzeichen („Komma“, „Punkt“)", prefs.spokenPunctuationEnabled) {
            prefs.spokenPunctuationEnabled = it
        })
        settingsGroup.addView(settingToggle("Füllwörter beim Diktieren entfernen („ähm“)", prefs.fillerCleanupEnabled) {
            prefs.fillerCleanupEnabled = it
        })
        onlineGifToggle = settingToggle("Online-GIF-Suche (0-Log-Proxy gifs.opendictate.app)", prefs.onlineGifSearchEnabled) {
            prefs.onlineGifSearchEnabled = it
        }
        settingsGroup.addView(onlineGifToggle)

        heightBtn = secondaryButton("") {
            val presets = KeyboardPreferences.HeightPreset.entries
            val next = presets[(presets.indexOf(prefs.heightPreset) + 1) % presets.size]
            prefs.heightPreset = next
            refreshState()
        }
        oneHandBtn = secondaryButton("") {
            val modes = KeyboardPreferences.OneHandedMode.entries
            val next = modes[(modes.indexOf(prefs.oneHandedMode) + 1) % modes.size]
            prefs.oneHandedMode = next
            refreshState()
        }
        learnedStatus = statusLabel().apply { setPadding(0, dp(6), 0, 0) }
        learnedFeedback = TextView(this).apply {
            contentDescription = "learned_feedback"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.od_signal))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }
        val customWordRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val customWordInput = EditText(this).apply {
            contentDescription = "personal_word_input"
            hint = "Eigenes Wort eintragen …"
            isSingleLine = true
            setTextColor(ink)
            setHintTextColor(muted)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = cardDrawable(
                ContextCompat.getColor(this@MainActivity, R.color.od_surface_sunken),
                strokeColor = ContextCompat.getColor(this@MainActivity, R.color.od_edge)
            )
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val addWordBtn = secondaryButton("Merken") {
            val raw = customWordInput.text?.toString()?.trim().orEmpty()
            if (raw.length < 2) {
                showLearnedFeedback("Bitte mindestens 2 Zeichen eingeben.", isWarning = true)
            } else {
                val words = prefs.loadPersonalWords()
                val added = words.add(raw)
                prefs.savePersonalWords(words)
                customWordInput.setText("")
                refreshState()
                val msg = if (added) {
                    "„$raw“ gemerkt — ab sofort in der Tastatur aktiv."
                } else {
                    "„$raw“ ist bereits gemerkt."
                }
                showLearnedFeedback(msg)
                showToast(msg)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        customWordRow.addView(customWordInput)
        customWordRow.addView(addWordBtn)

        resetLearnedBtn = secondaryButton(RESET_LEARNED_LABEL) {
            val ownCount = prefs.loadPersonalWords().size
            val blockedCount = prefs.loadBlockedWords().size
            val hadAdaptive = !prefs.loadAdaptiveTouchData().isNullOrBlank()
            val hadPairs = !prefs.loadSuppressedPairs().isNullOrBlank() ||
                !prefs.loadDictationReplacements().isNullOrBlank()
            prefs.resetAllLearned()
            refreshState()

            val summary = if (ownCount == 0 && blockedCount == 0 && !hadAdaptive && !hadPairs) {
                "Bereits sauber — es waren keine gelernten Daten gespeichert."
            } else {
                val parts = buildList {
                    if (ownCount > 0) add("$ownCount eigene Wörter")
                    if (blockedCount > 0) add("$blockedCount ausgeblendete Wörter")
                    if (hadPairs) add("Korrektur-Regeln")
                    if (hadAdaptive) add("Tipp-Anpassung")
                }
                "Zurückgesetzt ✓ (${parts.joinToString(", ")} gelöscht)."
            }
            showLearnedFeedback(summary)
            showToast(summary)
            resetLabelJob?.cancel()
            resetLearnedBtn.text = "Zurückgesetzt ✓"
            resetLabelJob = scope.launch {
                delay(2_200L)
                resetLearnedBtn.text = RESET_LEARNED_LABEL
            }
        }
        container.addView(
            card(
                "Tastatur-Einstellungen",
                settingsGroup,
                listOf(heightBtn, oneHandBtn, learnedStatus, customWordRow, resetLearnedBtn, learnedFeedback)
            )
        )

        // Card 5: DACH Typing & Grammar Models + Zero-Text Health Diagnostics
        typingLmStatus = statusLabel()
        healthStatus = statusLabel().apply {
            contentDescription = "health_diagnostics_status"
            setPadding(0, dp(6), 0, 0)
        }
        val diagGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(typingLmStatus)
            addView(healthStatus)
        }
        val cleanupBtn = secondaryButton("Speicher & Altlasten jetzt prüfen") {
            scope.launch(Dispatchers.IO) {
                val freed = modelManager.cleanupOrphans()
                if (freed > 0L) {
                    healthMonitor.recordOrphanBytesCleaned(freed)
                }
                withContext(Dispatchers.Main) {
                    refreshState()
                    val msg = if (freed >= 1024 * 1024) {
                        "${freed / (1024 * 1024)} MB Altlasten entfernt ✓"
                    } else {
                        "Geprüft ✓ — keine Altlasten im Modellspeicher."
                    }
                    showToast(msg)
                }
            }
        }
        container.addView(card("Diagnose & DACH-Satzmodelle (0 Klartext)", diagGroup, listOf(cleanupBtn)))

        // Card 5b: Local Stickers (wasticker 512x512) & Opt-in 0-Log GIFs
        stickerStatus = statusLabel()
        val addStickerBtn = secondaryButton("+ Eigenes Foto oder GIF als Sticker importieren") {
            pickStickerMediaLauncher.launch("image/*")
        }
        deleteCustomStickersBtn = secondaryButton("Eigene Sticker löschen") {
            val removed = stickerStore.deleteAllCustomStickers()
            refreshState()
            val msg = if (removed > 0) "$removed eigene Sticker gelöscht." else "Keine eigenen Sticker gespeichert."
            showToast(msg)
        }
        container.addView(
            card(
                "Emoji, WhatsApp-Sticker & GIFs",
                stickerStatus,
                listOf(addStickerBtn, deleteCustomStickersBtn)
            )
        )

        // Card 6: Bounded Audio Recovery (max 5 / 24h)
        recoveryStatus = statusLabel()
        recoveryDeleteBtn = secondaryButton("Gesicherte Aufnahmen löschen") {
            val count = recoveryStore.listValid().size
            recoveryStore.deleteAll()
            refreshState()
            val msg = if (count > 0) "$count gesicherte Aufnahme(n) gelöscht." else "Keine gesicherten Aufnahmen vorhanden."
            showToast(msg)
        }
        container.addView(card("Gesicherte Aufnahmen (max. 5 / 24 Std.)", recoveryStatus, listOf(recoveryDeleteBtn)))

        // Card 7: Direct test input boxes (normal with RichContent Sticker/GIF receiver + password)
        val testGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val receivedMediaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            background = cardDrawable(
                ContextCompat.getColor(this@MainActivity, R.color.od_surface_sunken),
                strokeColor = ContextCompat.getColor(this@MainActivity, R.color.od_signal)
            )
        }
        val receivedMediaImg = ImageView(this).apply {
            contentDescription = "received_rich_media_preview"
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(10) }
        }
        val receivedMediaLabel = TextView(this).apply {
            setTextColor(ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        receivedMediaRow.addView(receivedMediaImg)
        receivedMediaRow.addView(receivedMediaLabel)

        val testBox = object : androidx.appcompat.widget.AppCompatEditText(this) {
            override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
                val ic = super.onCreateInputConnection(outAttrs) ?: return null
                EditorInfoCompat.setContentMimeTypes(
                    outAttrs,
                    arrayOf(
                        RichContentCommitter.MIME_WASTICKER,
                        RichContentCommitter.MIME_WEBP,
                        RichContentCommitter.MIME_GIF,
                        RichContentCommitter.MIME_PNG
                    )
                )
                return InputConnectionCompat.createWrapper(ic, outAttrs) { inputContentInfo, flags, _ ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1 &&
                        (flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0
                    ) {
                        runCatching { inputContentInfo.requestPermission() }
                    }
                    val mime = inputContentInfo.description.getMimeType(0)
                    val bmp = runCatching {
                        contentResolver.openInputStream(inputContentInfo.contentUri)?.use {
                            BitmapFactory.decodeStream(it)
                        }
                    }.getOrNull()
                    if (bmp != null) {
                        receivedMediaImg.setImageBitmap(bmp)
                        receivedMediaLabel.text = "Sticker/GIF empfangen ✓ ($mime · ${bmp.width}×${bmp.height} px)"
                        receivedMediaRow.visibility = View.VISIBLE
                    }
                    true
                }
            }
        }.apply {
            contentDescription = "test_input_normal"
            hint = "Hier tippen, wischen, diktieren oder Sticker testen …"
            setTextColor(ink)
            setHintTextColor(muted)
            minLines = 3
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardDrawable(
                ContextCompat.getColor(this@MainActivity, R.color.od_surface_sunken),
                strokeColor = ContextCompat.getColor(this@MainActivity, R.color.od_edge)
            )
            setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    scroll.postDelayed({
                        if (v.hasFocus()) {
                            scroll.smoothScrollTo(0, container.bottom)
                        }
                    }, 150L)
                }
            }
        }
        val passwordBox = EditText(this).apply {
            contentDescription = "test_input_password"
            hint = "Passwort-Testfeld (Lernen aus)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            setTextColor(ink)
            setHintTextColor(muted)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardDrawable(
                ContextCompat.getColor(this@MainActivity, R.color.od_surface_sunken),
                strokeColor = ContextCompat.getColor(this@MainActivity, R.color.od_edge)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        testGroup.addView(testBox)
        testGroup.addView(receivedMediaRow)
        testGroup.addView(passwordBox)
        container.addView(card("Direkt ausprobieren", testGroup, emptyList()))

        scroll.addView(container)
        setContentView(scroll)
        ViewCompat.requestApplyInsets(scroll)
        handleIncomingStickerIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingStickerIntent(intent)
    }

    private fun handleIncomingStickerIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(OpenDictateImeService.EXTRA_PICK_STICKER_IMAGE, false) == true) {
            intent.removeExtra(OpenDictateImeService.EXTRA_PICK_STICKER_IMAGE)
            pickStickerMediaLauncher.launch("image/*")
        }
    }

    private fun importUserStickerUri(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            val mime = contentResolver.getType(uri)
            val imported = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    stickerStore.importCustomSticker(input, mime)
                }
            }.getOrNull()
            withContext(Dispatchers.Main) {
                refreshState()
                if (imported != null) {
                    showToast("Sticker gespeichert ✓ — sofort im ✨ Sticker-Tab der Tastatur bereit.")
                } else {
                    showToast("Bild konnte nicht als Sticker gelesen werden.")
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        scope.launch(Dispatchers.IO) {
            val freed = modelManager.cleanupOrphans()
            if (freed > 0L) {
                healthMonitor.recordOrphanBytesCleaned(freed)
            }
            val oddictFile = WordFrequency.ensureExtractedAssetOddict(filesDir) { name -> assets.open(name) }
            if (oddictFile != null) {
                runCatching {
                    val mapped = WordFrequency.loadMapped(oddictFile)
                    healthMonitor.recordLexiconLoaded(KeyboardHealthMonitor.LexiconState.ODDICT_V3_MMAP, mapped.size)
                    val tmpEngine = AutocorrectEngine(frequency = mapped, ownWords = prefs.loadPersonalWords())
                    prefs.migrateAndScrubPersonalWordsIfNeeded(mapped, tmpEngine)
                }
            }
            healthMonitor.recordTypingLmState(modelManager.inspectTypingLmHealth())
            if (modelManager.isSpeechModelReady() && healthMonitor.speechState == KeyboardHealthMonitor.SpeechState.NOT_INSTALLED) {
                healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.READY_IDLE_UNLOADED)
            }
            withContext(Dispatchers.Main) {
                refreshState()
            }
        }
        refreshState()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun refreshState() {
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        micStatus.text = if (hasMic) "Bereit: Mikrofon erlaubt." else "Noch offen: Bitte Mikrofon erlauben."
        updateMicButton(granted = hasMic)

        val imm = getSystemService(InputMethodManager::class.java)
        val imeEnabled = imm?.enabledInputMethodList?.any { it.packageName == packageName } == true
        val defaultIme = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull().orEmpty()
        val imeSelected = defaultIme.startsWith("$packageName/")
        imeStatus.text = when {
            imeEnabled && imeSelected -> "Aktiv und als Standard-Tastatur gewählt ✓"
            imeEnabled -> "Eingeschaltet — jetzt noch als aktive Tastatur wählen."
            else -> "Noch nicht eingeschaltet: In den Tastatur-Einstellungen aktivieren."
        }

        val speechReady = modelManager.isSpeechModelReady()
        val tinyAsrReady = modelManager.isTinyAsrReady()
        speechModelStatus.text = when {
            speechReady && tinyAsrReady ->
                "Parakeet Pro + TinyASR Live-Vorschau aktiv (SHA-256 geprüft, Beam=4 & RAM-Schonmodus)."
            speechReady ->
                "Installiert (SHA-256 geprüft, Confidence-Pruned Beam=4 & RAM-Schonmodus aktiv)."
            tinyAsrReady ->
                "TinyASR DACH aktiv (~36 MB Sofort-Engine + Live-Vorschau). Optional: Parakeet Pro (~670 MB) für höchste Genauigkeit."
            else ->
                "Noch nicht geladen. Einmalig per WLAN laden (~670 MB, CC BY 4.0)."
        }
        updateSpeechModelButtons(ready = speechReady, downloading = false)

        heightBtn.text = "Tastaturhöhe: ${prefs.heightPreset.labelDe} (tippen zum Wechseln)"
        oneHandBtn.text = "Einhand-Modus: ${prefs.oneHandedMode.labelDe} (tippen zum Wechseln)"
        val ownWords = prefs.loadPersonalWords().sorted()
        val blockedCount = prefs.loadBlockedWords().size
        val learnedStore = LearnedCorrectionsStore().apply {
            loadSuppressedPairs(prefs.loadSuppressedPairs())
            loadDictationReplacements(prefs.loadDictationReplacements())
        }
        val hasAdaptive = prefs.loadAdaptiveTouchData()?.trimStart()?.startsWith("#od_touch_v2") == true
        val preview = if (ownWords.isNotEmpty()) {
            val head = ownWords.take(4).joinToString(", ")
            val suffix = if (ownWords.size > 4) ", …" else ""
            " ($head$suffix)"
        } else {
            ""
        }
        learnedStatus.text =
            "Eigene Wörter: ${ownWords.size}$preview · Ausgeblendet: $blockedCount · " +
                "Paar-Regeln: ${learnedStore.suppressedPairCount + learnedStore.learnedReplacementCount} · " +
                "Tipp-Anpassung: ${if (hasAdaptive) "aktiv (±8 %)" else "neutral"} (100 % lokal)"

        val lmDiskState = modelManager.inspectTypingLmHealth()
        val bideReady = modelManager.isBiDeRescorerReady()
        healthMonitor.bideRescorerActive = bideReady
        val bideBadge = if (bideReady) " + BiDE-48M (P-ELECTRA)" else ""
        typingLmStatus.text = when (lmDiskState) {
            KeyboardHealthMonitor.TypingLmState.READY_EXACT_BPE ->
                "OpenDictate-DE-38M v2$bideBadge (ONNX int8 + exakter 32k-BPE-Tokenizer) aktiv ✓"
            KeyboardHealthMonitor.TypingLmState.DEGRADED_MISSING_MERGES ->
                "⚠️ Satzmodell gefunden, aber tokenizer.json fehlt (bitte mitliefern für exakte Wortstücke!)."
            KeyboardHealthMonitor.TypingLmState.NOT_INSTALLED ->
                "210k-Alltags-Lexikon + Trigramme aktiv (optionales Satzmodell nicht installiert)."
            KeyboardHealthMonitor.TypingLmState.LOAD_FAILED ->
                "⚠️ Satzmodell-Dateien unvollständig."
        }
        val colorRes = if (lmDiskState.healthy) R.color.od_ink_muted else R.color.od_rec
        typingLmStatus.setTextColor(ContextCompat.getColor(this, colorRes))

        healthStatus.text = healthMonitor.formatSummaryDe()

        if (::onlineGifToggle.isInitialized && onlineGifToggle.isChecked != prefs.onlineGifSearchEnabled) {
            onlineGifToggle.isChecked = prefs.onlineGifSearchEnabled
        }
        val customStickers = stickerStore.listCustomStickers()
        stickerStatus.text =
            "1.923 Emojis (21.800+ deutsche/DACH-Suchwörter & Hauttöne) · " +
                "20 DACH-Sticker + Emoji-Mixer · Eigene Sticker: ${customStickers.size} · " +
                "GIF-Proxy: ${if (prefs.onlineGifSearchEnabled) "An (0-Log)" else "Aus (100 % offline)"}"
        deleteCustomStickersBtn.isEnabled = customStickers.isNotEmpty()
        deleteCustomStickersBtn.alpha = if (customStickers.isNotEmpty()) 1.0f else 0.45f

        val saved = recoveryStore.listValid()
        recoveryStatus.text = if (saved.isEmpty()) {
            "Keine fehlgeschlagenen Aufnahmen gespeichert."
        } else {
            "${saved.size} Aufnahme(n) gesichert (werden nach 24 Std. automatisch gelöscht)."
        }
        recoveryDeleteBtn.isEnabled = saved.isNotEmpty()
        recoveryDeleteBtn.alpha = if (saved.isNotEmpty()) 1.0f else 0.45f
    }

    private fun showLearnedFeedback(message: String, isWarning: Boolean = false) {
        val colorRes = if (isWarning) R.color.od_rec else R.color.od_signal
        learnedFeedback.setTextColor(ContextCompat.getColor(this, colorRes))
        learnedFeedback.text = message
        learnedFeedback.visibility = View.VISIBLE
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun updateMicButton(granted: Boolean) {
        if (granted) {
            micBtn.text = "Mikrofon freigegeben ✓"
            micBtn.isEnabled = false
            micBtn.setTextColor(ContextCompat.getColor(this, R.color.od_ink_muted))
            micBtn.background = cardDrawable(ContextCompat.getColor(this, R.color.od_surface_sunken))
            micBtn.alpha = 0.85f
        } else {
            micBtn.text = "Mikrofon freigeben"
            micBtn.isEnabled = true
            micBtn.setTextColor(ContextCompat.getColor(this, R.color.od_on_signal))
            micBtn.background = rippleButtonDrawable(ContextCompat.getColor(this, R.color.od_signal))
            micBtn.alpha = 1.0f
        }
    }

    private fun updateSpeechModelButtons(ready: Boolean, downloading: Boolean) {
        when {
            downloading -> {
                downloadBtn.text = "Lade Modell …"
                downloadBtn.isEnabled = false
                downloadBtn.setTextColor(ContextCompat.getColor(this, R.color.od_ink_muted))
                downloadBtn.background = cardDrawable(ContextCompat.getColor(this, R.color.od_surface_sunken))
                downloadBtn.alpha = 0.85f
            }
            ready -> {
                downloadBtn.text = "Modell geladen ✓"
                downloadBtn.isEnabled = false
                downloadBtn.setTextColor(ContextCompat.getColor(this, R.color.od_ink_muted))
                downloadBtn.background = cardDrawable(ContextCompat.getColor(this, R.color.od_surface_sunken))
                downloadBtn.alpha = 0.85f
            }
            else -> {
                downloadBtn.text = "Parakeet laden (~670 MB)"
                downloadBtn.isEnabled = true
                downloadBtn.setTextColor(ContextCompat.getColor(this, R.color.od_on_signal))
                downloadBtn.background = rippleButtonDrawable(ContextCompat.getColor(this, R.color.od_signal))
                downloadBtn.alpha = 1.0f
            }
        }
        deleteModelBtn.isEnabled = ready && !downloading
        deleteModelBtn.alpha = if (deleteModelBtn.isEnabled) 1.0f else 0.45f
    }

    private fun startSpeechDownload() {
        updateSpeechModelButtons(ready = false, downloading = true)
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        speechModelStatus.text = "Lade Parakeet (SHA-256 geprüft) …"

        scope.launch {
            try {
                modelManager.downloadSpeechModel { name, done, total ->
                    val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
                    val mbDone = done / (1024 * 1024)
                    val mbTotal = total / (1024 * 1024)
                    scope.launch(Dispatchers.Main) {
                        progressBar.progress = pct
                        speechModelStatus.text = "Lade $name ($mbDone / $mbTotal MB) …"
                    }
                }
                withContext(Dispatchers.Main) {
                    progressBar.visibility = View.GONE
                    refreshState()
                    showToast("Sprachmodell bereit ✓")
                }
            } catch (exc: Exception) {
                withContext(Dispatchers.Main) {
                    progressBar.visibility = View.GONE
                    updateSpeechModelButtons(ready = modelManager.isSpeechModelReady(), downloading = false)
                    speechModelStatus.text = "Download abgebrochen: ${exc.message ?: "Unbekannter Fehler"}"
                }
            }
        }
    }

    private fun settingToggle(label: String, initial: Boolean, onChanged: (Boolean) -> Unit): CheckBox =
        CheckBox(this).apply {
            text = label
            isChecked = initial
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.od_ink))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
            setOnCheckedChangeListener { view, isChecked ->
                if (prefs.hapticFeedbackEnabled) {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                onChanged(isChecked)
            }
        }

    private fun card(title: String, body: View, actions: List<View>): LinearLayout {
        val surface = ContextCompat.getColor(this, R.color.od_surface)
        val ink = ContextCompat.getColor(this, R.color.od_ink)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(surface, strokeColor = ContextCompat.getColor(this@MainActivity, R.color.od_line))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }

            addView(TextView(this@MainActivity).apply {
                text = title
                setTextColor(ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, 0, dp(6))
            })
            addView(body)
            for (action in actions) {
                action.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
                addView(action)
            }
        }
    }

    private fun statusLabel(): TextView = TextView(this).apply {
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.od_ink_muted))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
    }

    private fun primaryButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.od_on_signal))
        background = rippleButtonDrawable(ContextCompat.getColor(this@MainActivity, R.color.od_signal))
        setOnClickListener {
            if (prefs.hapticFeedbackEnabled) {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
            onClick()
        }
    }

    private fun secondaryButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.od_ink))
        background = rippleButtonDrawable(
            fillColor = ContextCompat.getColor(this@MainActivity, R.color.od_line),
            strokeColor = ContextCompat.getColor(this@MainActivity, R.color.od_edge)
        )
        setOnClickListener {
            if (prefs.hapticFeedbackEnabled) {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
            onClick()
        }
    }

    private fun rippleButtonDrawable(fillColor: Int, strokeColor: Int? = null): Drawable {
        val rippleColor = ContextCompat.getColor(this, R.color.od_edge)
        return RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            cardDrawable(fillColor, strokeColor),
            null
        )
    }

    private fun cardDrawable(color: Int, strokeColor: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
        if (strokeColor != null) {
            setStroke(dp(1), strokeColor)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val RESET_LEARNED_LABEL = "Gelerntes & eigene Wörter zurücksetzen"
    }
}
