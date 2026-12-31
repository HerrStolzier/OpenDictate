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
import app.opendictate.android.speech.TinyAsrNativeEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Self-contained local dictation controller for `OpenDictateImeService`.
 *
 * Combines two 100% local speech engines:
 * - **TinyASR DACH (`~36 MB`, Apache-2.0):** Streams real-time live words (`onLivePreview`)
 *   into the active input field while speaking, biases personal vocabulary (`Eigene Wörter`),
 *   and serves as a fast standalone `Beam = 4` offline recognizer when Parakeet is not installed.
 * - **Parakeet-DACH-v2.1 (`~670 MB`) + `BiDE-48M`:** When installed, refines the final transcript
 *   on Stop (`Beam = 4` + N-best bidirectional rescoring) and atomically replaces the live preview,
 *   with automatic 3-minute idle unload + `onTrimMemory` eviction.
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
    private val onFinished: () -> Unit,
    private val onLivePreview: (String) -> Unit = {},
    private val onCancelLivePreview: () -> Unit = {}
) {
    private val recorder = AudioRecorder()
    private val parakeetLock = Any()
    private val tinyAsrLock = Any()

    @Volatile
    private var parakeet: ParakeetOnnxEngine? = null

    @Volatile
    private var tinyAsr: TinyAsrNativeEngine? = null

    private var liveChunkSession: LiveChunkSession? = null
    private var tinyLiveSession: TinyAsrNativeEngine.LiveSession? = null
    private var tinyStreamExecutor: ExecutorService? = null
    private var idleUnloadJob: Job? = null
    private var busy = false

    val isSpeechEngineLoadedInRam: Boolean get() = parakeet != null || tinyAsr != null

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
        val hasParakeet = modelManager.isSpeechModelReady()
        val hasTinyAsr = modelManager.isTinyAsrReady()
        if (!hasParakeet && !hasTinyAsr) {
            healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.NOT_INSTALLED)
            onTransientStatus("Sprachmodell fehlt – öffne Einrichtung …")
            onOpenSetupApp()
            return
        }

        idleUnloadJob?.cancel()
        val personalSnapshot = prefs.loadPersonalWords()
        val learnedSnapshot = learnedCorrections.learnedReplacementsSnapshot()
        try {
            closeStreamingSessions()

            val parakeetSession = if (hasParakeet) {
                // Keep <= 22 s normal dictations in ONE unbroken full-sentence Conformer pass (like Linux).
                val fullSentencePlanner = StreamingChunkPlanner(
                    minSpeechBeforeSplitSamples = 16_000 * 12,
                    silenceSplitSamples = 15_200, // 0.95 s genuine sentence pause
                    maxChunkSamples = 16_000 * 22, // 22.0 s window matching Linux
                    silenceRmsThreshold = 0.0035f
                )
                LiveChunkSession(
                    transcribeChunkDetailed = { pcm ->
                        getOrLoadParakeet().transcribeChunkPcm16kDetailed(pcm, personalSnapshot)
                    },
                    planner = fullSentencePlanner,
                    onChunkCompleted = { count ->
                        scope.launch(Dispatchers.Main) {
                            if (recorder.isRecording && !busy && !hasTinyAsr) {
                                val label = if (count == 1) "1 Abschnitt bereit" else "$count Abschnitte bereit"
                                onStatus("Ich höre zu … ($label)")
                            }
                        }
                    }
                ).also { liveChunkSession = it }
            } else {
                null
            }

            val streamExec = if (hasTinyAsr) {
                Executors.newSingleThreadExecutor { r ->
                    Thread(r, "opendictate-tinyasr-live").apply { isDaemon = true }
                }.also { exec ->
                    tinyStreamExecutor = exec
                    exec.execute {
                        runCatching {
                            val engine = getOrLoadTinyAsr()
                            tinyLiveSession = engine.startLiveSession(
                                language = "de",
                                personalWords = personalSnapshot,
                                learnedReplacements = learnedSnapshot
                            )
                        }
                    }
                }
            } else {
                null
            }

            if (hasParakeet && parakeet == null) {
                scope.launch(Dispatchers.IO) { runCatching { getOrLoadParakeet() } }
            }

            val lastPreviewUiMs = java.util.concurrent.atomic.AtomicLong(0L)
            recorder.start(
                onAutoStop = { scope.launch(Dispatchers.Main) { stopAndTranscribe() } },
                onPcmChunk = { bytes, len ->
                    parakeetSession?.appendPcm16Le(bytes, len)
                    if (streamExec != null && len > 0) {
                        val copy = bytes.copyOf(len)
                        runCatching {
                            streamExec.execute {
                                val session = tinyLiveSession ?: return@execute
                                val update = runCatching { session.pushPcm16Le(copy, copy.size) }.getOrNull()
                                    ?: return@execute
                                val previewText = update.preview
                                if (previewText.isNotEmpty()) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastPreviewUiMs.get() >= LIVE_PREVIEW_MIN_INTERVAL_MS) {
                                        lastPreviewUiMs.set(now)
                                        scope.launch(Dispatchers.Main) {
                                            if (recorder.isRecording && !busy) {
                                                onLivePreview(previewText)
                                                val tail = if (previewText.length > 42) {
                                                    "… " + previewText.takeLast(40).trimStart()
                                                } else {
                                                    previewText
                                                }
                                                onStatus("🔴 $tail")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            )
            onMicRecording()
            onStatus(
                if (hasTinyAsr) "Ich höre zu … Live-Vorschau aktiv"
                else "Ich höre zu … tippe Stopp zum Einfügen"
            )
        } catch (_: Exception) {
            closeStreamingSessions()
            onCancelLivePreview()
            onTransientStatus("Mikrofon konnte nicht gestartet werden.")
        }
    }

    /** Evicts speech models when Android signals memory pressure or keyboard hides after idle. */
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
        var closedAny = false
        synchronized(parakeetLock) {
            if (parakeet != null) {
                parakeet?.close()
                parakeet = null
                closedAny = true
            }
        }
        synchronized(tinyAsrLock) {
            if (tinyAsr != null) {
                tinyAsr?.close()
                tinyAsr = null
                closedAny = true
            }
        }
        if (closedAny) {
            recordIdleSpeechState()
        }
    }

    fun close() {
        idleUnloadJob?.cancel()
        closeStreamingSessions()
        synchronized(parakeetLock) {
            parakeet?.close()
            parakeet = null
        }
        synchronized(tinyAsrLock) {
            tinyAsr?.close()
            tinyAsr = null
        }
    }

    private fun closeStreamingSessions() {
        liveChunkSession?.close()
        liveChunkSession = null
        val exec = tinyStreamExecutor
        tinyStreamExecutor = null
        if (exec != null) {
            exec.shutdown()
            runCatching { exec.awaitTermination(800, TimeUnit.MILLISECONDS) }
        }
        tinyLiveSession?.close()
        tinyLiveSession = null
    }

    private fun recordIdleSpeechState() {
        val hasParakeet = modelManager.isSpeechModelReady()
        val hasTiny = modelManager.isTinyAsrReady()
        when {
            hasParakeet && hasTiny ->
                healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.HYBRID_READY)
            hasParakeet ->
                healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.READY_IDLE_UNLOADED)
            hasTiny ->
                healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.TINYASR_READY)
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
                val state = if (modelManager.isTinyAsrReady()) {
                    KeyboardHealthMonitor.SpeechState.HYBRID_READY
                } else {
                    KeyboardHealthMonitor.SpeechState.READY_WARM
                }
                healthMonitor.recordSpeechState(state)
            }
        }
    }

    private fun getOrLoadTinyAsr(): TinyAsrNativeEngine {
        tinyAsr?.let { return it }
        synchronized(tinyAsrLock) {
            tinyAsr?.let { return it }
            return TinyAsrNativeEngine.load(modelManager.tinyAsrDir).also {
                tinyAsr = it
                val state = if (modelManager.isSpeechModelReady()) {
                    KeyboardHealthMonitor.SpeechState.HYBRID_READY
                } else {
                    KeyboardHealthMonitor.SpeechState.TINYASR_READY
                }
                healthMonitor.recordSpeechState(state)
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
        val activeTinyExec = tinyStreamExecutor
        tinyStreamExecutor = null
        val hasParakeet = modelManager.isSpeechModelReady()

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
                if (activeTinyExec != null) {
                    activeTinyExec.shutdown()
                    runCatching { activeTinyExec.awaitTermination(1_500, TimeUnit.MILLISECONDS) }
                }
                val activeTinySession = tinyLiveSession
                tinyLiveSession = null

                if (samples < 4_000) {
                    activeLiveSession?.close()
                    activeTinySession?.close()
                    keepForRecovery = samples > 0
                    withContext(Dispatchers.Main) {
                        onCancelLivePreview()
                        onTransientStatus("Aufnahme zu kurz.")
                    }
                } else {
                    val rawPrimary: String
                    val formattedBeamAlts: List<String>
                    val beamBranches: Int

                    if (hasParakeet) {
                        activeTinySession?.close()
                        val liveResult = activeLiveSession?.finishDetailed()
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
                    } else {
                        activeLiveSession?.close()
                        // Standalone 36-MB TinyASR mode: run full-context Beam=4 over the complete WAV
                        // (falling back to the streaming session flush if WAV re-decode fails).
                        val streamedFallback = runCatching { activeTinySession?.finish().orEmpty() }.getOrDefault("")
                        activeTinySession?.close()
                        val fullPass = runCatching {
                            getOrLoadTinyAsr().transcribeWav(
                                wavFile = tempWav,
                                language = "de",
                                personalWords = personalWordsSnapshot,
                                learnedReplacements = learnedReplacementsSnapshot,
                                beam = TinyAsrNativeEngine.DEFAULT_BEAM
                            )
                        }.getOrDefault("")
                        val chosen = fullPass.ifBlank { streamedFallback }
                        rawPrimary = GermanNumberNormalizer.normalize(chosen.trim())
                        formattedBeamAlts = if (streamedFallback.isNotBlank() && streamedFallback != chosen) {
                            listOf(
                                SpokenTextFormatter.format(
                                    raw = GermanNumberNormalizer.normalize(streamedFallback.trim()),
                                    spokenPunctuation = applySpokenPunct,
                                    removeFillers = applyFillerCleanup
                                )
                            )
                        } else {
                            emptyList()
                        }
                        beamBranches = TinyAsrNativeEngine.DEFAULT_BEAM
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
                        withContext(Dispatchers.Main) {
                            onCancelLivePreview()
                            onTransientStatus("Kein Text erkannt – Aufnahme gesichert.")
                        }
                    } else {
                        val delivered = withContext(Dispatchers.Main) { onDeliverText(refined) }
                        if (!delivered) {
                            keepForRecovery = true
                            withContext(Dispatchers.Main) {
                                onCancelLivePreview()
                                onTransientStatus("Kein Textfeld aktiv – Aufnahme gesichert.")
                            }
                        } else {
                            withContext(Dispatchers.Main) { onClearStatus() }
                        }
                    }
                }
            } catch (_: Exception) {
                activeLiveSession?.close()
                tinyLiveSession?.close()
                tinyLiveSession = null
                healthMonitor.recordSpeechState(KeyboardHealthMonitor.SpeechState.LOAD_FAILED)
                keepForRecovery = tempWav.isFile && tempWav.length() > 44
                withContext(Dispatchers.Main) {
                    onCancelLivePreview()
                    onTransientStatus("Erkennung fehlgeschlagen – Aufnahme gesichert.")
                }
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
        const val IDLE_UNLOAD_DELAY_MS = 180_000L // 3 minutes idle -> free speech RAM
        private const val LIVE_PREVIEW_MIN_INTERVAL_MS = 85L
    }
}
