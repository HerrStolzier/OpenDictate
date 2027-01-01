//! Compact zero-dependency INT4 Zapformer/Zipformer speech engine (`tinyasr`).
//!
//! Supports both full-context recording transcription (`Beam = 4`) and real-time
//! streaming live previews (`TinyAsrLiveSession`) with personal vocabulary
//! contextual biasing, without requiring ONNX Runtime.

use std::fs::File;
use std::io::Read;
use std::path::Path;

use flate2::read::GzDecoder;

use crate::{model_store, spoken_numbers, tr};

const GZIP_MAGIC: [u8; 2] = [0x1f, 0x8b];
const MAX_MODEL_DECOMPRESSED_BYTES: usize = 128 * 1024 * 1024;
const SILENCE_FRAME_SAMPLES: usize = 800; // 50 ms at 16 kHz
const ACTIVE_FRAME_THRESHOLD_RMS: f32 = 0.003; // ~ -50.5 dBFS
const QUIET_TRIGGER_DBFS: f32 = -26.0;
const QUIET_TARGET_DBFS: f32 = -20.0;
const MAX_GENTLE_GAIN: f32 = 8.0; // +18 dB cap

/// Incremental live transcript snapshot emitted during streaming dictation.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct LiveTranscriptUpdate {
    /// Finalized sentence segments committed so far.
    pub committed: String,
    /// Active open + streaming tail words for the in-progress utterance.
    pub partial: String,
    /// Combined user-visible live preview (`committed` + `partial`).
    pub preview: String,
}

/// Loaded compact `tinyasr` recognizer (`~36 MB` `.tzf[.gz]` + `silero_vad.onnx[.gz]`)
/// plus optional paragraph (`tinypar`) and spoken language ID (`tinylid`) sidecars.
pub struct TinyAsrEngine {
    models: tinyasr::Models,
    lid: Option<tinyasr::lid::Model>,
    supported_langs: Vec<String>,
}

impl TinyAsrEngine {
    /// Loads `TinyAsrEngine` from `tinyasr_dir` (accepting plain or `.gz` model files).
    pub fn load(tinyasr_dir: &Path) -> Result<Self, String> {
        let (asr_path, vad_path) = model_store::resolve_tinyasr_files_in_dir(tinyasr_dir)
            .ok_or_else(|| {
                tr!(
                    "Kompaktes Sprachmodell (TinyASR) fehlt in {}.",
                    "Compact speech model (TinyASR) is missing in {}.",
                    tinyasr_dir.display()
                )
            })?;

        let asr_bytes = read_plain_or_gzip(&asr_path, MAX_MODEL_DECOMPRESSED_BYTES)?;
        let vad_bytes = read_plain_or_gzip(&vad_path, 16 * 1024 * 1024)?;

        let mut models = tinyasr::Models::load(tinyasr::Files {
            asr: &asr_bytes,
            vad: &vad_bytes,
        })
        .map_err(|reason| {
            tr!(
                "TinyASR-Modell konnte nicht geladen werden ({reason}).",
                "TinyASR model could not be loaded ({reason})."
            )
        })?;

        let threads = optimal_tinyasr_threads();
        models.set_threads(threads);

        if let Some(para_path) =
            find_first_existing(tinyasr_dir, &["tinypar.tpar.gz", "tinypar.tpar"])
        {
            if let Ok(para_bytes) = read_plain_or_gzip(&para_path, 16 * 1024 * 1024) {
                let _ = models.set_para(Some(&para_bytes));
            }
        }

        let lid = find_first_existing(tinyasr_dir, &["tinylid.bin.gz", "tinylid.bin"]).and_then(
            |lid_path| {
                let lid_bytes = read_plain_or_gzip(&lid_path, 16 * 1024 * 1024).ok()?;
                let mut lid_model = tinyasr::lid::Model::from_bytes(&lid_bytes).ok()?;
                lid_model.set_vad(&vad_bytes).ok()?;
                Some(lid_model)
            },
        );

        let supported_langs: Vec<String> =
            models.langs().into_iter().map(|s| s.to_string()).collect();
        if supported_langs.is_empty() {
            return Err(tr!(
                "TinyASR-Modell enthält keine Sprachcodes.",
                "TinyASR model declares no language codes."
            ));
        }

        Ok(Self {
            models,
            lid,
            supported_langs,
        })
    }

    #[cfg(test)]
    /// Returns the languages supported by this `.tzf` pack (for example `["de", "en"]`).
    pub fn supported_languages(&self) -> &[String] {
        &self.supported_langs
    }

    #[cfg(test)]
    /// Checks whether `code` (such as `"de"`, `"de-CH"`, `"en-US"`) is supported.
    pub fn supports_language(&self, code: &str) -> bool {
        self.match_language(code).is_some()
    }

    fn match_language(&self, code: &str) -> Option<&str> {
        let trimmed = code.trim();
        if trimmed.is_empty() {
            return None;
        }
        if let Some(exact) = self
            .supported_langs
            .iter()
            .find(|c| c.eq_ignore_ascii_case(trimmed))
        {
            return Some(exact.as_str());
        }
        let primary = model_store::primary_lang(trimmed);
        self.supported_langs
            .iter()
            .find(|c| model_store::primary_lang(c) == primary)
            .map(String::as_str)
    }

    fn resolve_language_for_audio(
        &self,
        requested: Option<&str>,
        pcm: &[f32],
    ) -> Result<String, String> {
        if let Some(req) = requested {
            return self
                .match_language(req)
                .map(str::to_string)
                .ok_or_else(|| {
                    tr!(
                        "Das kompakte Sprachmodell unterstützt die Sprache `{req}` nicht (verfügbar: {}).",
                        "The compact speech model does not support language `{req}` (available: {}).",
                        self.supported_langs.join(", ")
                    )
                });
        }
        if self.supported_langs.len() > 1 {
            if let Some(lid) = &self.lid {
                let refs: Vec<&str> = self.supported_langs.iter().map(String::as_str).collect();
                if let Some((detected, _prob)) = lid.detect(pcm, &refs) {
                    if let Some(matched) = self.match_language(&detected) {
                        return Ok(matched.to_string());
                    }
                }
            }
        }
        if let Some(de) = self.match_language("de") {
            return Ok(de.to_string());
        }
        Ok(self.supported_langs[0].clone())
    }

    /// Runs full-context `Beam = 4` offline transcription over 16 kHz mono PCM.
    pub fn transcribe_pcm16k(
        &self,
        pcm: &[f32],
        spoken_language: Option<&str>,
        vocabulary: &[String],
    ) -> Result<String, String> {
        let prepared = prepare_pcm_for_tinyasr(pcm);
        if prepared.is_empty() {
            return Ok(String::new());
        }
        let lang = self.resolve_language_for_audio(spoken_language, &prepared)?;
        let mut tr = tinyasr::Transcription::new(&self.models, &lang, tinyasr::DEFAULT_BEAM)?;

        let vocab_terms = spoken_numbers::prompt_terms(vocabulary);
        if !vocab_terms.is_empty() {
            let ctx = vocab_terms.join(", ");
            tr.set_context(&[(&ctx, 2.0)], tinyasr::DEFAULT_CONTEXT_SCORE);
        }

        let mut words = Vec::new();
        // Feed in 2-second chunks so the bounded sliding window stays tiny in RAM.
        for chunk in prepared.chunks(32_000) {
            tr.push(chunk);
            for piece in tr.by_ref() {
                words.extend(piece);
            }
        }
        tr.finish();
        for piece in tr {
            words.extend(piece);
        }
        Ok(format_words(&words))
    }

    /// Starts a live streaming session emitting incremental `partial` and `commit` previews.
    pub fn start_live_session(
        &self,
        spoken_language: Option<&str>,
        vocabulary: &[String],
    ) -> Result<TinyAsrLiveSession<'_>, String> {
        let lang = match spoken_language {
            Some(code) => self
                .match_language(code)
                .map(str::to_string)
                .ok_or_else(|| {
                    tr!(
                        "Das kompakte Sprachmodell unterstützt die Sprache `{code}` nicht.",
                        "The compact speech model does not support language `{code}`."
                    )
                })?,
            None => self
                .match_language("de")
                .unwrap_or(&self.supported_langs[0])
                .to_string(),
        };
        let mut session = tinyasr::Session::new(&self.models, &lang, Default::default())?;
        let vocab_terms = spoken_numbers::prompt_terms(vocabulary);
        if !vocab_terms.is_empty() {
            let ctx = vocab_terms.join(", ");
            session.set_context(&[(&ctx, 2.0)], tinyasr::DEFAULT_CONTEXT_SCORE);
        }
        Ok(TinyAsrLiveSession {
            session,
            committed_words: Vec::new(),
            partial_words: Vec::new(),
            dc_ema: 0.0,
            dc_initialized: false,
        })
    }
}

/// Stateful streaming dictation session around `tinyasr::Session`.
pub struct TinyAsrLiveSession<'a> {
    session: tinyasr::Session<'a>,
    committed_words: Vec<tinyasr::Word>,
    partial_words: Vec<tinyasr::Word>,
    dc_ema: f32,
    dc_initialized: bool,
}

impl TinyAsrLiveSession<'_> {
    /// Pushes a 16 kHz mono float32 microphone chunk and returns the latest live preview.
    pub fn push_pcm16k(&mut self, pcm: &[f32]) -> LiveTranscriptUpdate {
        if pcm.is_empty() {
            return self.snapshot();
        }
        let mut clean = Vec::with_capacity(pcm.len());
        for &raw in pcm {
            let s = if raw.is_finite() { raw } else { 0.0 };
            if !self.dc_initialized {
                self.dc_ema = s;
                self.dc_initialized = true;
            } else {
                self.dc_ema += 0.001 * (s - self.dc_ema);
            }
            clean.push((s - self.dc_ema).clamp(-1.0, 1.0));
        }
        let events = self.session.push(&clean);
        self.apply_events(events);
        self.snapshot()
    }

    /// Flushes remaining buffered speech and returns the final transcript.
    pub fn finish(&mut self) -> String {
        let events = self.session.finish();
        self.apply_events(events);
        self.partial_words.clear();
        format_words(&self.committed_words)
    }

    fn apply_events(&mut self, events: Vec<tinyasr::Event>) {
        for ev in events {
            match ev {
                tinyasr::Event::Commit(words) => {
                    self.committed_words.extend(words);
                    self.partial_words.clear();
                }
                tinyasr::Event::Replace(words) => {
                    self.committed_words = words;
                    self.partial_words.clear();
                }
                tinyasr::Event::Partial { mut open, tail } => {
                    open.extend(tail);
                    self.partial_words = open;
                }
                tinyasr::Event::Eou { .. } => {}
            }
        }
    }

    fn snapshot(&self) -> LiveTranscriptUpdate {
        let committed = format_words(&self.committed_words);
        let partial = format_words(&self.partial_words);
        let mut combined =
            Vec::with_capacity(self.committed_words.len() + self.partial_words.len());
        combined.extend(self.committed_words.iter().cloned());
        combined.extend(self.partial_words.iter().cloned());
        let preview = format_words(&combined);
        LiveTranscriptUpdate {
            committed,
            partial,
            preview,
        }
    }
}

/// Formats `tinyasr::Word` tokens respecting `join` (no leading space) and line breaks.
pub fn format_words(words: &[tinyasr::Word]) -> String {
    let mut out = String::new();
    for w in words {
        if w.text.is_empty() {
            continue;
        }
        if !out.is_empty() && !w.join && !out.ends_with('\n') && !w.text.starts_with('\n') {
            out.push(' ');
        }
        out.push_str(&w.text);
    }
    out.trim().to_string()
}

/// Removes DC bias and gently lifts very quiet microphones (`< -26 dBFS`) without
/// trimming outer silence (TinyASR's built-in Silero VAD owns speech boundaries).
pub fn prepare_pcm_for_tinyasr(pcm: &[f32]) -> Vec<f32> {
    if pcm.is_empty() {
        return Vec::new();
    }
    let mut sum = 0.0f64;
    let mut count = 0usize;
    for &s in pcm {
        if s.is_finite() {
            sum += f64::from(s);
            count += 1;
        }
    }
    if count == 0 {
        return Vec::new();
    }
    let mean = (sum / (count as f64)) as f32;
    let mut out: Vec<f32> = pcm
        .iter()
        .map(|&s| if s.is_finite() { s - mean } else { 0.0 })
        .collect();

    // Measure active speech RMS across 50 ms frames above noise floor.
    let mut active_energy = 0.0f64;
    let mut active_samples = 0usize;
    let mut peak = 0.0f32;
    for frame in out.chunks(SILENCE_FRAME_SAMPLES) {
        let e: f64 = frame.iter().map(|&x| f64::from(x) * f64::from(x)).sum();
        let rms = ((e / (frame.len() as f64)).sqrt()) as f32;
        if rms >= ACTIVE_FRAME_THRESHOLD_RMS {
            active_energy += e;
            active_samples += frame.len();
        }
        for &x in frame {
            let a = x.abs();
            if a > peak {
                peak = a;
            }
        }
    }
    if active_samples == 0 || peak <= 1e-6 {
        return out;
    }
    let speech_rms = ((active_energy / (active_samples as f64)).sqrt()) as f32;
    let speech_dbfs = 20.0 * speech_rms.max(1e-6).log10();
    if speech_dbfs < QUIET_TRIGGER_DBFS {
        let desired_db = (QUIET_TARGET_DBFS - speech_dbfs).min(18.0);
        let desired_gain = 10.0f32.powf(desired_db / 20.0).min(MAX_GENTLE_GAIN);
        let headroom_gain = (0.98 / peak).max(1.0);
        let gain = desired_gain.min(headroom_gain);
        if gain > 1.05 {
            for s in &mut out {
                *s = (*s * gain).clamp(-0.98, 0.98);
            }
        }
    }
    out
}

fn optimal_tinyasr_threads() -> usize {
    std::thread::available_parallelism()
        .map(|n| n.get().clamp(1, 4))
        .unwrap_or(2)
}

fn find_first_existing(dir: &Path, candidates: &[&str]) -> Option<std::path::PathBuf> {
    for name in candidates {
        let p = dir.join(name);
        if std::fs::symlink_metadata(&p)
            .is_ok_and(|m| m.file_type().is_file() && !m.file_type().is_symlink() && m.len() > 0)
        {
            return Some(p);
        }
    }
    None
}

fn read_plain_or_gzip(path: &Path, max_bytes: usize) -> Result<Vec<u8>, String> {
    let meta = std::fs::symlink_metadata(path).map_err(|_| {
        tr!(
            "Modelldatei konnte nicht geöffnet werden: {}",
            "Model file could not be opened: {}",
            path.display()
        )
    })?;
    if !meta.file_type().is_file() || meta.file_type().is_symlink() {
        return Err(tr!(
            "Modelldatei ist keine reguläre Datei: {}",
            "Model file is not a regular file: {}",
            path.display()
        ));
    }
    let mut f = File::open(path).map_err(|_| {
        tr!(
            "Modelldatei konnte nicht gelesen werden: {}",
            "Model file could not be read: {}",
            path.display()
        )
    })?;
    let mut raw = Vec::new();
    f.read_to_end(&mut raw).map_err(|_| {
        tr!(
            "Modelldatei ist unvollständig: {}",
            "Model file is incomplete: {}",
            path.display()
        )
    })?;
    if raw.len() >= 2 && raw[..2] == GZIP_MAGIC {
        let mut decoder = GzDecoder::new(&raw[..]);
        let mut out = Vec::new();
        let limit = (max_bytes as u64) + 1;
        decoder
            .by_ref()
            .take(limit)
            .read_to_end(&mut out)
            .map_err(|_| {
                tr!(
                    "Komprimierte Modelldatei ist beschädigt: {}",
                    "Compressed model file is corrupted: {}",
                    path.display()
                )
            })?;
        if out.len() > max_bytes {
            return Err(tr!(
                "Modelldatei überschreitet das Größenlimit.",
                "Model file exceeds the size limit."
            ));
        }
        Ok(out)
    } else {
        if raw.len() > max_bytes {
            return Err(tr!(
                "Modelldatei überschreitet das Größenlimit.",
                "Model file exceeds the size limit."
            ));
        }
        Ok(raw)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn format_words_respects_join_and_newlines() {
        let words = vec![
            tinyasr::Word {
                text: "Hallo,".to_string(),
                start: 0.0,
                end: 0.4,
                join: false,
            },
            tinyasr::Word {
                text: "wie".to_string(),
                start: 0.5,
                end: 0.7,
                join: false,
            },
            tinyasr::Word {
                text: "\n\n".to_string(),
                start: 0.7,
                end: 0.7,
                join: true,
            },
            tinyasr::Word {
                text: "geht's".to_string(),
                start: 0.8,
                end: 1.1,
                join: false,
            },
            tinyasr::Word {
                text: "?".to_string(),
                start: 1.1,
                end: 1.1,
                join: true,
            },
        ];
        assert_eq!(format_words(&words), "Hallo, wie\n\ngeht's?");
    }

    #[test]
    fn prepare_pcm_removes_dc_offset_and_boosts_quiet_speech_without_trimming_length() {
        // 0.5 s silence (+0.04 DC) + 1.0 s quiet 200 Hz speech (+0.04 DC, amp 0.015 ~ -39.5 dBFS) + 0.5 s silence
        let mut raw = vec![0.04f32; 8_000];
        for i in 0..16_000 {
            let phase = 2.0 * std::f32::consts::PI * 200.0 * (i as f32) / 16_000.0;
            raw.push(0.04 + 0.015 * phase.sin());
        }
        raw.extend(vec![0.04f32; 8_000]);

        let prepared = prepare_pcm_for_tinyasr(&raw);
        // Must preserve exact sample length so Silero VAD sees natural outer silence!
        assert_eq!(prepared.len(), raw.len());
        let mean: f32 = prepared.iter().sum::<f32>() / (prepared.len() as f32);
        assert!(mean.abs() < 1e-4, "DC offset not removed: {mean}");

        let speech_peak = prepared[8_000..24_000]
            .iter()
            .fold(0.0f32, |acc, &x| acc.max(x.abs()));
        assert!(
            speech_peak > 0.06 && speech_peak <= 0.98,
            "Expected gentle boost on quiet speech, got peak={speech_peak}"
        );
    }

    #[test]
    fn loads_real_tinyasr_v2_and_streams_when_directory_provided() {
        let Ok(dir) = std::env::var("OPENDICTATE_TEST_TINYASR_DIR") else {
            return;
        };
        let path = Path::new(&dir);
        if model_store::resolve_tinyasr_files_in_dir(path).is_none() {
            return;
        }
        let engine = TinyAsrEngine::load(path).unwrap();
        assert!(!engine.supported_languages().is_empty());
        assert!(engine.supports_language("de-CH"));
        let silence = vec![0.0f32; 8_000];
        let mut live = engine
            .start_live_session(Some("de"), &["OpenDictate".to_string()])
            .unwrap();
        let upd = live.push_pcm16k(&silence);
        assert!(upd.preview.is_empty());
        assert!(live.finish().is_empty());
    }
}
