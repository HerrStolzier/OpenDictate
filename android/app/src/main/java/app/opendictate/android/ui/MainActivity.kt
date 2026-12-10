package app.opendictate.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.opendictate.android.R
import app.opendictate.android.core.RecoveryStore
import app.opendictate.android.speech.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Companion setup & status screen for OpenDictate Android (100% local, zero API keys).
 * Guides through microphone permission, IME activation, SHA-256-verified Parakeet model
 * download, and shows bounded recovery recordings (max 5 / 24h).
 */
class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var modelManager: ModelManager
    private lateinit var recoveryStore: RecoveryStore

    private lateinit var micStatus: TextView
    private lateinit var imeStatus: TextView
    private lateinit var speechModelStatus: TextView
    private lateinit var typingLmStatus: TextView
    private lateinit var recoveryStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var downloadBtn: Button
    private lateinit var deleteModelBtn: Button

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshState() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        container.addView(card("1. Mikrofon erlauben", micStatus, listOf(
            primaryButton("Mikrofon freigeben") {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        )))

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
        }
        container.addView(card("3. Lokales Sprachmodell (Parakeet)", speechModelStatus, listOf(progressBar, downloadBtn, deleteModelBtn)))

        // Card 4: Optional DACH Typing LM
        typingLmStatus = statusLabel()
        container.addView(card("DACH-Tippmodell (Satzkontext)", typingLmStatus, emptyList()))

        // Card 5: Bounded Audio Recovery (max 5 / 24h)
        recoveryStatus = statusLabel()
        container.addView(card("Gesicherte Aufnahmen (max. 5 / 24 Std.)", recoveryStatus, listOf(
            secondaryButton("Gesicherte Aufnahmen löschen") {
                recoveryStore.deleteAll()
                refreshState()
            }
        )))

        // Card 6: Direct test input box
        val testBox = EditText(this).apply {
            hint = "Hier tippen oder per Mikro-Taste testen …"
            setTextColor(ink)
            setHintTextColor(muted)
            minLines = 3
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardDrawable(ContextCompat.getColor(this@MainActivity, R.color.od_surface_sunken))
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    scroll.postDelayed({ scroll.fullScroll(ScrollView.FOCUS_DOWN) }, 150L)
                }
            }
        }
        container.addView(card("Direkt ausprobieren", testBox, emptyList()))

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

        val imm = getSystemService(InputMethodManager::class.java)
        val imeEnabled = imm?.enabledInputMethodList?.any { it.packageName == packageName } == true
        imeStatus.text = if (imeEnabled) {
            "Aktiviert. Wähle OpenDictate als aktive Tastatur."
        } else {
            "Noch nicht eingeschaltet: In den Tastatur-Einstellungen aktivieren."
        }

        val speechReady = modelManager.isSpeechModelReady()
        speechModelStatus.text = if (speechReady) {
            "Installiert (SHA-256 geprüft, offline bereit)."
        } else {
            "Noch nicht geladen. Einmalig per WLAN laden (~670 MB, CC BY 4.0)."
        }
        updateSpeechModelButtons(ready = speechReady, downloading = false)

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
                downloadBtn.background = cardDrawable(ContextCompat.getColor(this, R.color.od_signal))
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

    private fun card(title: String, body: android.view.View, actions: List<android.view.View>): LinearLayout {
        val surface = ContextCompat.getColor(this, R.color.od_surface)
        val ink = ContextCompat.getColor(this, R.color.od_ink)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(surface)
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
        background = cardDrawable(ContextCompat.getColor(this@MainActivity, R.color.od_signal))
        setOnClickListener { onClick() }
    }

    private fun secondaryButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.od_ink))
        background = cardDrawable(ContextCompat.getColor(this@MainActivity, R.color.od_line))
        setOnClickListener { onClick() }
    }

    private fun cardDrawable(color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
