package app.opendictate.android.ime

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import app.opendictate.android.core.DictationPostProcessor
import app.opendictate.android.core.GermanNumberNormalizer
import app.opendictate.android.core.KeyboardHealthMonitor
import app.opendictate.android.core.KeyboardPreferences
import app.opendictate.android.core.LearnedCorrectionsStore
import app.opendictate.android.core.RecoveryStore
import app.opendictate.android.core.SpokenTextFormatter
import app.opendictate.android.core.StreamingChunkPlanner
import app.opendictate.android.speech.AudioRecorder
import app.opendictate.android.speech.LiveChunkSession
import app.opendictate.android.speech.ModelManager
import app.opendictate.android.speech.ParakeetOnnxEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Self-contained local Parakeet dictation controller for `OpenDictateImeService`.
 *
 * Stage 0-3 upgrades:
 * - Automatic 3-minute idle unload + Android `onTrimMemory` eviction so Parakeet (~900 MB)
 *   never sits permanently in RAM / zram swap during normal typing (drops idle IME RAM from
 *   1.53 GB down to ~110 MB!).
 * - Confidence-Pruned TDT `Beam = 4` + personal vocabulary shallow fusion + N-best grammar
 *   rescoring via `DictationPostProcessor`.
 * - Records privacy-safe latency & beam metrics into `KeyboardHealthMonitor` and primes the
 *   4-gate post-dictation edit learner (`LearnedCorrectionsStore`).
 */
class DictationController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: KeyboardPreferences,
    private val modelManager: ModelManager,
    private val recoveryStore: RecoveryStore,
    private val healthMonitor: KeyboardHealthMonitor,
    private val learnedCorrections: LearnedCorrectionsStore,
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
    private var idleUnloadJob: Job? = null
    private var busy = false

    val isSpeechEngineLoadedInRam: Boolean get() = parakeet != null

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
            healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.NOT_INSTALLED)
            onTransientStatus("Sprachmodell fehlt – öffne Einrichtung …")
            onOpenSetupApp()
            return
        }

        idleUnloadJob?.cancel()
        val personalSnapshot = prefs.loadPersonalWords()
        try {
            liveChunkSession?.close()
            // Keep <= 22 s normal dictations in ONE unbroken full-sentence Conformer pass (like Linux),
            // only streaming background chunks on very long (> 12 s + 0.95 s pause / > 22 s) recordings,
            // with a -49 dBFS VAD sensitivity so quiet chest-distance Pixel speech is never dropped!
            val fullSentencePlanner = StreamingChunkPlanner(
                minSpeechBeforeSplitSamples = 16_000 * 12,
                silenceSplitSamples = 15_200, // 0.95 s genuine sentence pause
                maxChunkSamples = 16_000 * 22, // 22.0 s window matching Linux
                silenceRmsThreshold = 0.0035f
            )
            val session = LiveChunkSession(
                transcribeChunkDetailed = { pcm ->
                    getOrLoadParakeet().transcribeChunkPcm16kDetailed(pcm, personalSnapshot)
                },
                planner = fullSentencePlanner,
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

    /** Evicts Parakeet ONNX sessions when Android signals memory pressure or keyboard hides after idle. */
    fun onTrimMemory(level: Int) {
        if (busy || recorder.isRecording) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            unloadParakeetToSaveRam()
        }
    }

    fun unloadParakeetToSaveRam() {
        idleUnloadJob?.cancel()
        if (busy || recorder.isRecording) return
        var closed = false
        synchronized(parakeetLock) {
            if (parakeet != null) {
                parakeet?.close()
                parakeet = null
                closed = true
            }
        }
        if (closed && modelManager.isSpeechModelReady()) {
            healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.READY_IDLE_UNLOADED)
        }
    }

    fun close() {
        idleUnloadJob?.cancel()
        liveChunkSession?.close()
        liveChunkSession = null
        synchronized(parakeetLock) {
            parakeet?.close()
            parakeet = null
        }
    }

    private fun scheduleIdleUnload() {
        idleUnloadJob?.cancel()
        idleUnloadJob = scope.launch(Dispatchers.IO) {
            delay(IDLE_UNLOAD_DELAY_MS)
            unloadParakeetToSaveRam()
        }
    }

    private fun getOrLoadParakeet(): ParakeetOnnxEngine {
        parakeet?.let { return it }
        synchronized(parakeetLock) {
            parakeet?.let { return it }
            return ParakeetOnnxEngine.load(modelManager.speechDir).also {
                parakeet = it
                healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.READY_WARM)
            }
        }
    }

    private fun stopAndTranscribe() {
        if (busy) return
        busy = true
        idleUnloadJob?.cancel()
        onMicBusy()
        onStatus("Schreibe lokal …")

        val activeLiveSession = liveChunkSession
        liveChunkSession = null
        val tempWav = File(context.cacheDir, "dictation_${System.currentTimeMillis()}.wav")
        val applySpokenPunct = prefs.spokenPunctuationEnabled
        val applyFillerCleanup = prefs.fillerCleanupEnabled
        val allowLm = allowPostProcessLm()
        val personalWordsSnapshot = prefs.loadPersonalWords()
        val learnedReplacementsSnapshot = learnedCorrections.learnedReplacementsSnapshot()
        val startMs = System.currentTimeMillis()

        scope.launch(Dispatchers.IO) {
            var keepForRecovery = false
            try {
                val samples = recorder.stopToWav(tempWav)
                if (samples < 4_000) {
                    activeLiveSession?.close()
                    keepForRecovery = samples > 0
                    withContext(Dispatchers.Main) { onTransientStatus("Aufnahme zu kurz.") }
                } else {
                    val liveResult = activeLiveSession?.finishDetailed()
                    val rawPrimary: String
                    val formattedBeamAlts: List<String>
                    val beamBranches: Int

                    if (liveResult != null) {
                        rawPrimary = GermanNumberNormalizer.normalize(liveResult.text.trim())
                        formattedBeamAlts = liveResult.alternatives.map { alt ->
                            SpokenTextFormatter.format(
                                raw = GermanNumberNormalizer.normalize(alt.trim()),
                                spokenPunctuation = applySpokenPunct,
                                removeFillers = applyFillerCleanup
                            )
                        }
                        beamBranches = liveResult.beamBranches
                    } else {
                        val detailed = getOrLoadParakeet().transcribeWavDetailed(
                            wavFile = tempWav,
                            personalWords = personalWordsSnapshot
                        )
                        rawPrimary = detailed.text
                        formattedBeamAlts = detailed.alternatives.drop(1).map { alt ->
                            SpokenTextFormatter.format(
                                raw = alt.text,
                                spokenPunctuation = applySpokenPunct,
                                removeFillers = applyFillerCleanup
                            )
                        }
                        beamBranches = detailed.beamBranches
                    }

                    val formatted = SpokenTextFormatter.format(
                        raw = rawPrimary,
                        spokenPunctuation = applySpokenPunct,
                        removeFillers = applyFillerCleanup
                    )
                    val refined = getPostProcessor().refine(
                        text = formatted,
                        personalWords = personalWordsSnapshot,
                        allowLm = allowLm,
                        beamAlternatives = formattedBeamAlts,
                        learnedReplacements = learnedReplacementsSnapshot
                    ).text

                    val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    healthMonitor.recordDictationCompleted(elapsedMs, beamBranches)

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
                healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.LOAD_FAILED)
                keepForRecovery = tempWav.isFile && tempWav.length() > 44
                withContext(Dispatchers.Main) { onTransientStatus("Erkennung fehlgeschlagen – Aufnahme gesichert.") }
            } finally {
                if (keepForRecovery && tempWav.isFile) {
                    val saved = runCatching { recoveryStore.saveCopy(tempWav) }.isSuccess
                    if (saved) tempWav.delete()
                } else {
                    tempWav.delete()
                }
                scheduleIdleUnload()
                withContext(Dispatchers.Main) {
                    busy = false
                    onMicIdle()
                    onFinished()
                }
            }
        }
    }

    companion object {
        const val IDLE_UNLOAD_DELAY_MS = 180_000L // 3 minutes idle -> free ~900 MB RAM
    }
}
