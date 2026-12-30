package app.opendictate.android.ime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import app.opendictate.android.core.DictationPostProcessor
import app.opendictate.android.core.GermanNumberNormalizer
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.RecoveryStore
import app.opendictate.android.core.SpokenTextFormatter
import app.opendictate.android.speech.AudioRecorder
import app.opendictate.android.speech.LiveChunkSession
import app.opendictate.android.speech.ModelManager
import app.opendictate.android.speech.ParakeetOnnxEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Self-contained local Parakeet dictation controller for `OpenDictateImeService`.
 * Keeps microphone capture, live pause-chunking, formatting, post-processing, and
 * bounded audio recovery (max 5 / 24h) cleanly separated from typing logic.
 */
class DictationController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: KeyboardPreferences,
    private val modelManager: ModelManager,
    private val recoveryStore: RecoveryStore,
    private val getPostProcessor: () -> DictationPostProcessor,
    private val allowPostProcessLm: () -> Boolean,
    private val onStatus: (String) -> Unit,
    private val onTransientStatus: (String) -> Unit,
    private val onClearStatus: () -> Unit,
    private val onMicIdle: () -> Unit,
    private val onMicRecording: () -> Unit,
    private val onMicBusy: () -> Unit,
    private val onOpenSetupApp: () -> Unit,
    private val onDeliverText: (String) -> Boolean,
    private val onFinished: () -> Unit
) {
    private val recorder = AudioRecorder()
    private val parakeetLock = Any()

    @Volatile
    private var parakeet: ParakeetOnnxEngine? = null
    private var liveChunkSession: LiveChunkSession? = null
    private var busy = false

    fun toggle() {
        if (busy) return
        if (recorder.isRecording) {
            stopAndTranscribe()
            return
        }
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            onTransientStatus("Mikrofon-Recht fehlt – öffne Einrichtung …")
            onOpenSetupApp()
            return
        }
        if (!modelManager.isSpeechModelReady()) {
            onTransientStatus("Sprachmodell fehlt – öffne Einrichtung …")
            onOpenSetupApp()
            return
        }

        try {
            liveChunkSession?.close()
            val session = LiveChunkSession(
                transcribeChunk = { pcm -> getOrLoadParakeet().transcribeChunkPcm16k(pcm) },
                onChunkCompleted = { count ->
                    scope.launch(Dispatchers.Main) {
                        if (recorder.isRecording && !busy) {
                            val label = if (count == 1) "1 Abschnitt bereit" else "$count Abschnitte bereit"
                            onStatus("Ich höre zu … ($label)")
                        }
                    }
                }
            )
            liveChunkSession = session
            if (parakeet == null) {
                scope.launch(Dispatchers.IO) { runCatching { getOrLoadParakeet() } }
            }
            recorder.start(
                onAutoStop = { scope.launch(Dispatchers.Main) { stopAndTranscribe() } },
                onPcmChunk = { bytes, len -> session.appendPcm16Le(bytes, len) }
            )
            onMicRecording()
            onStatus("Ich höre zu … tippe Stopp zum Einfügen")
        } catch (_: Exception) {
            liveChunkSession?.close()
            liveChunkSession = null
            onTransientStatus("Mikrofon konnte nicht gestartet werden.")
        }
    }

    fun close() {
        liveChunkSession?.close()
        liveChunkSession = null
        synchronized(parakeetLock) {
            parakeet?.close()
            parakeet = null
        }
    }

    private fun getOrLoadParakeet(): ParakeetOnnxEngine {
        parakeet?.let { return it }
        synchronized(parakeetLock) {
            parakeet?.let { return it }
            return ParakeetOnnxEngine.load(modelManager.speechDir).also { parakeet = it }
        }
    }

    private fun stopAndTranscribe() {
        if (busy) return
        busy = true
        onMicBusy()
        onStatus("Schreibe lokal …")

        val activeLiveSession = liveChunkSession
        liveChunkSession = null
        val tempWav = File(context.cacheDir, "dictation_${System.currentTimeMillis()}.wav")
        val applySpokenPunct = prefs.spokenPunctuationEnabled
        val applyFillerCleanup = prefs.fillerCleanupEnabled
        val allowLm = allowPostProcessLm()
        val personalWordsSnapshot = prefs.loadPersonalWords()

        scope.launch(Dispatchers.IO) {
            var keepForRecovery = false
            try {
                // Always write the complete original WAV first so 5-recording / 24h recovery holds.
                val samples = recorder.stopToWav(tempWav)
                if (samples < 4_000) {
                    activeLiveSession?.close()
                    keepForRecovery = samples > 0
                    withContext(Dispatchers.Main) { onTransientStatus("Aufnahme zu kurz.") }
                } else {
                    val liveJoined = activeLiveSession?.finish()
                    val rawTranscript = if (liveJoined != null) {
                        GermanNumberNormalizer.normalize(liveJoined.trim())
                    } else {
                        getOrLoadParakeet().transcribeWav(tempWav)
                    }
                    val formatted = SpokenTextFormatter.format(
                        raw = rawTranscript,
                        spokenPunctuation = applySpokenPunct,
                        removeFillers = applyFillerCleanup
                    )
                    val refined = getPostProcessor().refine(
                        text = formatted,
                        personalWords = personalWordsSnapshot,
                        allowLm = allowLm
                    ).text
                    if (refined.isBlank()) {
                        keepForRecovery = true
                        withContext(Dispatchers.Main) { onTransientStatus("Kein Text erkannt – Aufnahme gesichert.") }
                    } else {
                        val delivered = withContext(Dispatchers.Main) { onDeliverText(refined) }
                        if (!delivered) {
                            keepForRecovery = true
                            withContext(Dispatchers.Main) { onTransientStatus("Kein Textfeld aktiv – Aufnahme gesichert.") }
                        } else {
                            withContext(Dispatchers.Main) { onClearStatus() }
                        }
                    }
                }
            } catch (_: Exception) {
                activeLiveSession?.close()
                keepForRecovery = tempWav.isFile && tempWav.length() > 44
                withContext(Dispatchers.Main) { onTransientStatus("Erkennung fehlgeschlagen – Aufnahme gesichert.") }
            } finally {
                if (keepForRecovery && tempWav.isFile) {
                    val saved = runCatching { recoveryStore.saveCopy(tempWav) }.isSuccess
                    if (saved) tempWav.delete()
                } else {
                    tempWav.delete()
                }
                withContext(Dispatchers.Main) {
                    busy = false
                    onMicIdle()
                    onFinished()
                }
            }
        }
    }
}
