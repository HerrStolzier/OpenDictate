package app.opendictate.android

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.opendictate.android.core.AutocorrectEngine
import app.opendictate.android.core.DictationPostProcessor
import app.opendictate.android.core.NoOpBidirectionalSentenceScorer
import app.opendictate.android.core.NoOpTypingLanguageModel
import app.opendictate.android.core.OnnxBiDeSentenceScorer
import app.opendictate.android.core.OnnxTypingLanguageModel
import app.opendictate.android.core.SpokenTextFormatter
import app.opendictate.android.core.WordFrequency
import app.opendictate.android.speech.AudioRecorder
import app.opendictate.android.speech.ModelManager
import app.opendictate.android.speech.ParakeetAudioConditioner
import app.opendictate.android.speech.ParakeetOnnxEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * End-to-End On-Pixel Dictation Benchmark verifying:
 * 1. `OpenDictate-Parakeet-DACH-v2.1-clean` (ONNX INT8) + Frame-Synchronous TDT Beam=4
 * 2. `ParakeetAudioConditioner` (48 -> 16 kHz Blackman-sinc decimation, adaptive outer silence
 *    trimming, DC-offset removal, -20 dBFS adaptive gain + soft-knee limiter, 25s single-pass window)
 * 3. `DictationPostProcessor` + `OpenDictate-BiDE-48M` (`P-ELECTRA`) + `OpenDictate-DE-38M` + 210k `dach-v3.oddict`
 *
 * Evaluates real spoken German & room-mic WAV clips in BOTH clean studio conditions AND simulated
 * quiet Pixel chest-distance (`48 kHz`, `-35 dBFS` attenuated, `+0.04` DC offset, `1.5 s` pre/post silence).
 */
@RunWith(AndroidJUnit4::class)
class PixelDictationE2ETest {

    @Test
    fun benchmarkRealGermanAndQuiet48kPixelDictationOnDevice() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        val benchDir = File(args.getString("bench_dir", "/data/local/tmp/od_dictation_bench"))
        val manifestFile = File(benchDir, "manifest.jsonl")
        val reportName = args.getString("report_name", "pixel_dictation_e2e_report.json")
        assertTrue("Missing dictation benchmark manifest at ${manifestFile.absolutePath}", manifestFile.isFile)

        val oddictFile = WordFrequency.ensureExtractedAssetOddict(ctx.filesDir) { ctx.assets.open(it) }
        val freq = oddictFile?.let { WordFrequency.loadMapped(it) } ?: WordFrequency()

        val mm = ModelManager(ctx)
        assertTrue("Speech model not ready in ${mm.speechDir}", mm.isSpeechModelReady())
        val lm = if (mm.isTypingLmReady()) {
            OnnxTypingLanguageModel.tryLoad(
                modelFile = File(mm.typingLmDir, ModelManager.TYPING_LM_ONNX),
                vocabFile = File(mm.typingLmDir, ModelManager.VOCAB_TSV),
                tokenizerJsonFile = File(mm.typingLmDir, ModelManager.TOKENIZER_JSON)
            ) ?: NoOpTypingLanguageModel
        } else {
            NoOpTypingLanguageModel
        }
        val bide = if (mm.isBiDeRescorerReady()) {
            OnnxBiDeSentenceScorer.tryLoad(
                File(mm.bideRescorerDir, ModelManager.BIDE_RESCORER_ONNX),
                File(mm.bideRescorerDir, ModelManager.TOKENIZER_JSON)
            ) ?: NoOpBidirectionalSentenceScorer
        } else {
            NoOpBidirectionalSentenceScorer
        }

        val postProcessor = DictationPostProcessor(
            frequency = freq,
            typingLM = lm,
            biDeScorer = bide
        )
        val parakeet = ParakeetOnnxEngine.load(mm.speechDir)

        var totalRefWordsClean = 0
        var totalErrWordsClean = 0
        var deAlltagRefWordsClean = 0
        var deAlltagErrWordsClean = 0
        var raumRefWordsClean = 0
        var raumErrWordsClean = 0

        var quietTortureRefWords = 0
        var quietTortureErrWords = 0

        var unkLeaks = 0
        var totalAudioSec = 0.0
        var totalInferSec = 0.0
        val clipReports = JSONArray()

        try {
            val rows = manifestFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.map { JSONObject(it) }
            for ((idx, row) in rows.withIndex()) {
                val id = row.getString("id")
                val tag = row.optString("tag", "general")
                val refText = row.getString("text")
                val durationSec = row.optDouble("duration", 0.0)
                val wavName = File(row.getString("audio_filepath")).name
                val wavFile = File(File(benchDir, "wavs"), wavName)
                if (!wavFile.isFile) continue

                val t0 = SystemClock.elapsedRealtime()
                val detailed = parakeet.transcribeWavDetailed(wavFile)
                val formatted = SpokenTextFormatter.format(
                    raw = detailed.text,
                    spokenPunctuation = true,
                    removeFillers = true
                )
                val alts = detailed.alternatives.drop(1).map {
                    SpokenTextFormatter.format(it.text, spokenPunctuation = true, removeFillers = true)
                }
                val isGermanClip = tag != "englisch_gegenprobe"
                val finalHyp = if (isGermanClip) {
                    postProcessor.refine(
                        text = formatted,
                        allowLm = true,
                        beamAlternatives = alts
                    ).text
                } else {
                    formatted
                }
                val elapsedSec = (SystemClock.elapsedRealtime() - t0) / 1000.0
                totalAudioSec += durationSec
                totalInferSec += elapsedSec

                if ("\u2047" in finalHyp || "<unk>" in finalHyp) unkLeaks++

                val (errs, refLen) = wordErrorsNormalized(refText, finalHyp)
                totalRefWordsClean += refLen
                totalErrWordsClean += errs
                if (tag == "hochdeutsch_alltag") {
                    deAlltagRefWordsClean += refLen
                    deAlltagErrWordsClean += errs
                } else if (tag == "raum_mikrofon") {
                    raumRefWordsClean += refLen
                    raumErrWordsClean += errs
                }

                // For Hochdeutsch & Raum-Mikrofon clips, ALSO run the 48 kHz + quiet (-21 dB attenuated)
                // + DC-offset (+0.04) + 1.5s pre/post silence Pixel mic torture test!
                var quietHyp = ""
                var quietWer = -1.0
                if (tag == "hochdeutsch_alltag" || tag == "raum_mikrofon") {
                    val clean16k = AudioRecorder.readWavAsFloatPcm16k(wavFile)
                    val tortured16kFrom48k = simulateQuiet48kPixelCaptureAndDecimate(clean16k)
                    val qDet = parakeet.transcribePcm16kDetailed(tortured16kFrom48k)
                    val qFmt = SpokenTextFormatter.format(qDet.text, spokenPunctuation = true, removeFillers = true)
                    val qAlts = qDet.alternatives.drop(1).map {
                        SpokenTextFormatter.format(it.text, spokenPunctuation = true, removeFillers = true)
                    }
                    quietHyp = postProcessor.refine(qFmt, allowLm = true, beamAlternatives = qAlts).text
                    val (qErr, qRef) = wordErrorsNormalized(refText, quietHyp)
                    quietTortureRefWords += qRef
                    quietTortureErrWords += qErr
                    quietWer = if (qRef > 0) qErr.toDouble() / qRef.toDouble() else 0.0
                }

                clipReports.put(
                    JSONObject()
                        .put("id", id)
                        .put("tag", tag)
                        .put("ref", refText)
                        .put("hyp_clean", finalHyp)
                        .put("wer_clean", if (refLen > 0) errs.toDouble() / refLen else 0.0)
                        .put("hyp_quiet48k", quietHyp)
                        .put("wer_quiet48k", quietWer)
                        .put("beam_branches", detailed.beamBranches)
                        .put("infer_ms", (elapsedSec * 1000.0).roundToInt())
                )
            }
        } finally {
            parakeet.close()
            (lm as? AutoCloseable)?.close()
            (bide as? AutoCloseable)?.close()
        }

        val allWer = if (totalRefWordsClean > 0) 100.0 * totalErrWordsClean / totalRefWordsClean else 0.0
        val hdWer = if (deAlltagRefWordsClean > 0) 100.0 * deAlltagErrWordsClean / deAlltagRefWordsClean else 0.0
        val raumWer = if (raumRefWordsClean > 0) 100.0 * raumErrWordsClean / raumRefWordsClean else 0.0
        val quietWerPct = if (quietTortureRefWords > 0) 100.0 * quietTortureErrWords / quietTortureRefWords else 0.0
        val rtfx = if (totalInferSec > 0.0) totalAudioSec / totalInferSec else 0.0
        val pssMb = Debug.getPss() / 1024

        val summary = JSONObject()
            .put("encoder_bytes", File(mm.speechDir, "encoder-model.int8.onnx").length())
            .put("bide_48m_ready", bide.isReady)
            .put("de_38m_ready", lm.isReady)
            .put("all_30_norm_wer_pct", allWer)
            .put("hochdeutsch_alltag_wer_pct", hdWer)
            .put("raum_mikrofon_wer_pct", raumWer)
            .put("quiet_48k_silence_padded_wer_pct", quietWerPct)
            .put("unk_leaks", unkLeaks)
            .put("rtfx_on_pixel", rtfx)
            .put("pss_mb", pssMb)
            .put("clips", clipReports)

        File(ctx.cacheDir, reportName).writeText(summary.toString(2), Charsets.UTF_8)
        inst.sendStatus(
            0,
            Bundle().apply {
                putString(
                    "dictation_e2e_headline",
                    "HD_WER=${"%.2f%%".format(hdWer)} RAUM_WER=${"%.2f%%".format(raumWer)} " +
                        "QUIET48K_WER=${"%.2f%%".format(quietWerPct)} ALL30_WER=${"%.2f%%".format(allWer)} " +
                        "UNK=$unkLeaks RTFx=${"%.1f".format(rtfx)}x PSS=${pssMb}MB"
                )
            }
        )
        assertTrue("Expected 0 <unk> leaks, got $unkLeaks", unkLeaks == 0)
        assertTrue("Expected Hochdeutsch WER < 6.0%, got ${"%.2f%%".format(hdWer)}", hdWer < 6.0)
    }

    /**
     * Simulates holding the Pixel 40 cm away (-21 dB quieter, +0.04 DC offset, 1.5 s pre/post room
     * silence at -64 dBFS, captured natively at 48 kHz) and streaming through `StreamingDecimator48To16k`!
     */
    private fun simulateQuiet48kPixelCaptureAndDecimate(clean16k: FloatArray): FloatArray {
        // Upsample 16k -> 48k via linear interpolation, attenuate by 0.09x (-21 dB), add 1.5 s pre/post hum + DC offset
        val pre48 = 48_000 * 3 / 2 // 1.5 s
        val post48 = 48_000 * 3 / 2 // 1.5 s
        val speech48 = clean16k.size * 3
        val total48 = pre48 + speech48 + post48
        val pcm48Bytes = ByteBuffer.allocate(total48 * 2).order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until total48) {
            val hum = 0.0005f * sin(2.0 * PI * 100.0 * i / 48_000.0).toFloat()
            val speech = if (i in pre48 until (pre48 + speech48)) {
                val pos16 = (i - pre48) / 3.0f
                val idx = pos16.toInt().coerceIn(0, clean16k.lastIndex)
                val next = min(clean16k.lastIndex, idx + 1)
                val frac = pos16 - idx
                (clean16k[idx] + (clean16k[next] - clean16k[idx]) * frac) * 0.09f
            } else {
                0.0f
            }
            val sample = (speech + hum + 0.04f).coerceIn(-1.0f, 1.0f)
            val s16 = (sample * 32767f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            pcm48Bytes.putShort(s16)
        }

        val raw48 = pcm48Bytes.array()
        val decimator = ParakeetAudioConditioner.StreamingDecimator48To16k()
        val out16Bytes = decimator.processPcm16LeToPcm16Le(raw48, raw48.size)
        val n16 = out16Bytes.size / 2
        val bb = ByteBuffer.wrap(out16Bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(n16) { bb.short.toFloat() / 32768f }
    }

    private fun normalizeForWer(text: String): List<String> {
        val lower = text.lowercase()
            .replace("ß", "ss")
            .replace(Regex("[^a-z0-9äöü\\s]"), " ")
        return lower.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    }

    private fun wordErrorsNormalized(ref: String, hyp: String): Pair<Int, Int> {
        val r = normalizeForWer(ref)
        val h = normalizeForWer(hyp)
        if (r.isEmpty()) return h.size to 0
        val dp = IntArray(h.size + 1) { it }
        for (i in 1..r.size) {
            var prevDiag = dp[0]
            dp[0] = i
            for (j in 1..h.size) {
                val temp = dp[j]
                val cost = if (r[i - 1] == h[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prevDiag + cost)
                prevDiag = temp
            }
        }
        return dp[h.size] to r.size
    }
}
