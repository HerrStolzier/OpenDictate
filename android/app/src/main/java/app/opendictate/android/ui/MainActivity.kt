package app.opendictate.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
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
import app.opendictate.android.R
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.RecoveryStore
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
 * Companion setup, keyboard settings, and live test screen for OpenDictate Android
 * (100% local, zero API keys, zero cloud sync).
 */
class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: KeyboardPreferences
    private lateinit var modelManager: ModelManager
    private lateinit var recoveryStore: RecoveryStore

    private lateinit var micStatus: TextView
    private lateinit var micBtn: Button
    private lateinit var imeStatus: TextView
    private lateinit var speechModelStatus: TextView
    private lateinit var typingLmStatus: TextView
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = KeyboardPreferences(applicationContext)
        modelManager = ModelManager(applicationContext)
        recoveryStore = RecoveryStore(File(filesDir, "recovery"))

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
            visibility = ProgressBar.GONE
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
        settingsGroup.addView(settingToggle("Adaptives Tippen lernen (nur lokal)", prefs.adaptiveTouchEnabled) {
            prefs.adaptiveTouchEnabled = it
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
            hint = "Eigenes Wort (z. B. OpenDictate)"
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
            prefs.resetAllLearned()
            refreshState()

            val summary = if (ownCount == 0 && blockedCount == 0 && !hadAdaptive) {
                "Bereits sauber — es waren keine gelernten Daten gespeichert."
            } else {
                val parts = buildList {
                    if (ownCount > 0) add("$ownCount eigene Wörter")
                    if (blockedCount > 0) add("$blockedCount ausgeblendete Wörter")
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

        // Card 5: Optional DACH Typing LM
        typingLmStatus = statusLabel()
        container.addView(card("DACH-Tippmodell (Satzkontext)", typingLmStatus, emptyList()))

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

        // Card 7: Direct test input boxes (normal + password for E2E privacy verification)
        val testGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val testBox = EditText(this).apply {
            contentDescription = "test_input_normal"
            hint = "Hier tippen, wischen oder per Mikro-Taste testen …"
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
                        // Never use ScrollView.fullScroll(FOCUS_DOWN): Android steals focus to
                        // test_input_password below! smoothScrollTo keeps focus on test_input_normal.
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
        testGroup.addView(passwordBox)
        container.addView(card("Direkt ausprobieren", testGroup, emptyList()))

        scroll.addView(container)
        setContentView(scroll)
        ViewCompat.requestApplyInsets(scroll)
    }

    override fun onResume() {
        super.onResume()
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
        speechModelStatus.text = if (speechReady) {
            "Installiert (SHA-256 geprüft, offline bereit)."
        } else {
            "Noch nicht geladen. Einmalig per WLAN laden (~670 MB, CC BY 4.0)."
        }
        updateSpeechModelButtons(ready = speechReady, downloading = false)

        heightBtn.text = "Tastaturhöhe: ${prefs.heightPreset.labelDe} (tippen zum Wechseln)"
        oneHandBtn.text = "Einhand-Modus: ${prefs.oneHandedMode.labelDe} (tippen zum Wechseln)"
        val ownWords = prefs.loadPersonalWords().sorted()
        val blockedCount = prefs.loadBlockedWords().size
        val hasAdaptive = !prefs.loadAdaptiveTouchData().isNullOrBlank()
        val preview = if (ownWords.isNotEmpty()) {
            val head = ownWords.take(4).joinToString(", ")
            val suffix = if (ownWords.size > 4) ", …" else ""
            " ($head$suffix)"
        } else {
            ""
        }
        learnedStatus.text =
            "Eigene Wörter: ${ownWords.size}$preview · Ausgeblendet: $blockedCount · " +
                "Tipp-Anpassung: ${if (hasAdaptive) "aktiv" else "leer"} (100 % lokal)"

        typingLmStatus.text = if (modelManager.isTypingLmReady()) {
            "OpenDictate-DE-38M (ONNX int8) aktiv."
        } else {
            "Standard aktiv: Wortschatz-50k + Schutzregeln + Rückwärts-Korrektur. " +
                "Lege später opendictate_typing_lm_int8.onnx + vocab.tsv in ${modelManager.typingLmDir.name} ab."
        }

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
        progressBar.visibility = ProgressBar.VISIBLE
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
                    progressBar.visibility = ProgressBar.GONE
                    refreshState()
                    showToast("Sprachmodell bereit ✓")
                }
            } catch (exc: Exception) {
                withContext(Dispatchers.Main) {
                    progressBar.visibility = ProgressBar.GONE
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
