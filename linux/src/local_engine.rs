//! On-device speech recognition (NVIDIA Parakeet TDT 0.6B v3 INT8) and offline
//! translation (Mozilla Firefox Translations / Bergamot INT8) via ONNX Runtime.

use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::io::Cursor;
use std::path::{Path, PathBuf};

use hound::{SampleFormat, WavReader};

use crate::ort_ffi::{
    optimal_infer_threads, ExecutionProviderPreference, InputData, Runtime, Session,
};
use crate::{model_store, policy, settings, spoken_numbers, tr};

const TARGET_SAMPLE_RATE: u32 = 16_000;
const MAX_TOKENS_PER_FRAME: usize = 10;
const MAX_TRANSLATION_STEPS: usize = 256;
const MAX_SINGLE_PASS_SAMPLES: usize = (TARGET_SAMPLE_RATE as usize) * 25;
const PAUSE_WINDOW_SAMPLES: usize = (TARGET_SAMPLE_RATE as usize) / 20; // 50 ms
const BASE_PAUSE_THRESHOLD_DB: f32 = -45.0;
const ADAPTIVE_FLOOR_MIN_DB: f32 = -58.0;
const ADAPTIVE_MIN_DYNAMIC_RANGE_DB: f32 = 10.0;
const ADAPTIVE_FLOOR_HEADROOM_DB: f32 = 8.0;
const MIN_CHUNK_SAMPLES: usize = (TARGET_SAMPLE_RATE as usize) * 8; // keeps normal sentences intact
const PAUSE_SILENCE_SAMPLES: usize = (TARGET_SAMPLE_RATE as usize) * 90 / 100; // 0.90 s
const MAX_CHUNK_SAMPLES: usize = (TARGET_SAMPLE_RATE as usize) * 22; // 22.0 s
const VALLEY_SEARCH_SAMPLES: usize = (TARGET_SAMPLE_RATE as usize) * 3; // 3.0 s quietest-valley search
const HARD_CUT_OVERLAP_SAMPLES: usize = (TARGET_SAMPLE_RATE as usize) * 25 / 100; // 0.25 s
const TAIL_PADDING_SAMPLES: usize = (TARGET_SAMPLE_RATE as usize) * 30 / 100; // 0.30 s
const MIN_FINAL_CHUNK_SAMPLES: usize = (TARGET_SAMPLE_RATE as usize) * 15 / 100; // 0.15 s
const GAIN_TRIGGER_RMS_DB: f32 = -24.0;
const GAIN_TARGET_RMS_DB: f32 = -20.0;
const GAIN_MAX_FLOOR_AFTER_DB: f32 = -38.0;
const GAIN_MAX_FACTOR: f32 = 16.0; // +24 dB cap

/// Decodes a WAV buffer (any channel count, 16/24/32-bit PCM or 32-bit float,
/// any sample rate) into 16 kHz mono float32 samples in `[-1.0, 1.0]`.
pub fn decode_wav_to_16k_mono(wav_bytes: &[u8]) -> Result<Vec<f32>, String> {
    let mut reader = WavReader::new(Cursor::new(wav_bytes)).map_err(|_| {
        tr!(
            "Aufnahme konnte nicht gelesen werden.",
            "Recording could not be read."
        )
    })?;
    let spec = reader.spec();
    if spec.channels == 0 || spec.sample_rate == 0 {
        return Err(tr!("Ungültiges Audioformat.", "Invalid audio format."));
    }
    let channels = usize::from(spec.channels);
    let raw_samples: Vec<f32> = match (spec.sample_format, spec.bits_per_sample) {
        (SampleFormat::Int, 16) => reader
            .samples::<i16>()
            .map(|s| s.map(|v| f32::from(v) / 32768.0))
            .collect::<Result<Vec<_>, _>>(),
        (SampleFormat::Int, bits) if bits > 0 && bits <= 32 => {
            let scale = (1i64 << (bits - 1)) as f32;
            reader
                .samples::<i32>()
                .map(|s| s.map(|v| (v as f32) / scale))
                .collect::<Result<Vec<_>, _>>()
        }
        (SampleFormat::Float, 32) => reader.samples::<f32>().collect::<Result<Vec<_>, _>>(),
        _ => {
            return Err(tr!(
                "Aufnahmeformat wird nicht unterstützt.",
                "Recording format is not supported."
            ))
        }
    }
    .map_err(|_| {
        tr!(
            "Audiodaten sind unvollständig.",
            "Audio samples are incomplete."
        )
    })?;

    let frames = raw_samples.len() / channels;
    if frames == 0 {
        return Err(tr!("Aufnahme ist leer.", "Recording is empty."));
    }
    let mono: Vec<f32> = if channels == 1 {
        raw_samples
    } else {
        let inv = 1.0 / (channels as f32);
        (0..frames)
            .map(|i| {
                let slice = &raw_samples[i * channels..(i + 1) * channels];
                slice.iter().sum::<f32>() * inv
            })
            .collect()
    };

    if spec.sample_rate == TARGET_SAMPLE_RATE {
        return Ok(mono);
    }
    Ok(resample_to_16k(&mono, spec.sample_rate))
}

pub(crate) fn resample_to_16k(mono: &[f32], src_rate: u32) -> Vec<f32> {
    if mono.is_empty() {
        return Vec::new();
    }
    if src_rate == TARGET_SAMPLE_RATE {
        return mono.to_vec();
    }
    let ratio = f64::from(src_rate) / f64::from(TARGET_SAMPLE_RATE);
    let out_len = ((mono.len() as f64) / ratio).round().max(1.0) as usize;
    let mut out = Vec::with_capacity(out_len);

    // Downsampling (e.g. 48 kHz / 44.1 kHz -> 16 kHz) uses a Blackman-windowed
    // sinc low-pass filter (cutoff at 90% of target Nyquist) so high-frequency
    // energy above 8 kHz cannot alias back onto German sibilants (s/ß/sch/ch).
    if ratio > 1.0 {
        const HALF_LOBES: f64 = 8.0;
        let cutoff = 0.90 / ratio;
        let half_width_f = (HALF_LOBES / cutoff).ceil();
        let half_width = half_width_f as isize;
        let last_idx = (mono.len() - 1) as isize;

        for i in 0..out_len {
            let center = (i as f64 + 0.5) * ratio - 0.5;
            let lo = (center.floor() as isize - half_width).max(0) as usize;
            let hi = (center.ceil() as isize + half_width).min(last_idx) as usize;
            let mut acc = 0.0f64;
            let mut w_sum = 0.0f64;
            for (k, &sample) in mono.iter().enumerate().take(hi + 1).skip(lo) {
                let d = k as f64 - center;
                let u = d / half_width_f;
                if u.abs() >= 1.0 {
                    continue;
                }
                let win = 0.42
                    + 0.50 * (std::f64::consts::PI * u).cos()
                    + 0.08 * (2.0 * std::f64::consts::PI * u).cos();
                let x = std::f64::consts::PI * cutoff * d;
                let sinc = if x.abs() < 1e-12 { 1.0 } else { x.sin() / x };
                let w = win * sinc;
                acc += f64::from(sample) * w;
                w_sum += w;
            }
            if w_sum > 1e-12 {
                out.push((acc / w_sum) as f32);
            } else {
                let idx = (center.round().clamp(0.0, last_idx as f64)) as usize;
                out.push(mono[idx]);
            }
        }
    } else {
        for i in 0..out_len {
            let pos = (i as f64) * ratio;
            let idx = pos.floor() as usize;
            let frac = (pos - (idx as f64)) as f32;
            let a = mono[idx.min(mono.len() - 1)];
            let b = mono[(idx + 1).min(mono.len() - 1)];
            out.push(a + (b - a) * frac);
        }
    }
    out
}

pub struct ParakeetEngine {
    preprocessor: Session,
    encoder: Session,
    decoder_joint: Session,
    vocab: Vec<String>,
    blank_idx: i32,
    state1_shape: [i64; 3],
    state2_shape: [i64; 3],
}

impl ParakeetEngine {
    pub fn load(rt: &Runtime, speech_dir: &Path) -> Result<Self, String> {
        let encoder_threads = optimal_infer_threads();
        let preprocessor = rt.load_session_with_ep(
            &speech_dir.join("nemo128.onnx"),
            2,
            ExecutionProviderPreference::Cpu,
        )?;
        let encoder = rt.load_session_with_ep(
            &speech_dir.join("encoder-model.int8.onnx"),
            encoder_threads,
            ExecutionProviderPreference::from_env(),
        )?;
        let decoder_joint = rt.load_session_with_ep(
            &speech_dir.join("decoder_joint-model.int8.onnx"),
            2,
            ExecutionProviderPreference::Cpu,
        )?;

        let vocab_text = fs::read_to_string(speech_dir.join("vocab.txt")).map_err(|_| {
            tr!(
                "Vokabulardatei des Sprachmodells fehlt.",
                "Speech model vocabulary file is missing."
            )
        })?;
        let mut entries: Vec<(usize, String)> = Vec::new();
        let mut blank_idx = None;
        for line in vocab_text.lines() {
            if line.is_empty() {
                continue;
            }
            let Some((tok, id_str)) = line.rsplit_once(' ') else {
                continue;
            };
            let id: usize = id_str.parse().map_err(|_| {
                tr!(
                    "Vokabulardatei des Sprachmodells ist beschädigt.",
                    "Speech model vocabulary file is corrupted."
                )
            })?;
            if tok == "<blk>" {
                blank_idx = Some(id as i32);
            }
            entries.push((id, tok.replace('\u{2581}', " ")));
        }
        let max_id = entries.iter().map(|(id, _)| *id).max().unwrap_or(0);
        let mut vocab = vec![String::new(); max_id + 1];
        for (id, piece) in entries {
            vocab[id] = piece;
        }
        let blank_idx = blank_idx.ok_or_else(|| {
            tr!(
                "Blank-Token im Sprachmodell nicht gefunden.",
                "Blank token missing in speech model."
            )
        })?;

        let s1 = decoder_joint
            .input_shape("input_states_1")
            .ok_or_else(|| "Parakeet: missing input_states_1".to_string())?;
        let s2 = decoder_joint
            .input_shape("input_states_2")
            .ok_or_else(|| "Parakeet: missing input_states_2".to_string())?;
        if s1.len() != 3 || s2.len() != 3 {
            return Err("Parakeet: unexpected decoder state rank".to_string());
        }
        let state1_shape = [s1[0].max(1), 1, s1[2].max(1)];
        let state2_shape = [s2[0].max(1), 1, s2[2].max(1)];

        Ok(Self {
            preprocessor,
            encoder,
            decoder_joint,
            vocab,
            blank_idx,
            state1_shape,
            state2_shape,
        })
    }

    pub fn transcribe_pcm16k(&mut self, pcm: &[f32]) -> Result<String, String> {
        let prepared = prepare_pcm_for_parakeet(pcm);
        if prepared.is_empty() {
            return Ok(String::new());
        }
        if prepared.len() <= MAX_SINGLE_PASS_SAMPLES {
            return self.transcribe_pcm16k_single(&prepared);
        }
        let spans = split_pcm_on_pauses(&prepared);
        if spans.is_empty() {
            return Ok(String::new());
        }
        if spans.len() == 1 {
            let (start, end) = spans[0];
            return self.transcribe_pcm16k_single(&prepared[start..end]);
        }
        let mut parts = Vec::with_capacity(spans.len());
        for (start, end) in spans {
            let part = self.transcribe_pcm16k_single(&prepared[start..end])?;
            if !part.is_empty() {
                parts.push(part);
            }
        }
        Ok(join_chunk_transcripts(&parts))
    }

    fn transcribe_pcm16k_single(&mut self, pcm: &[f32]) -> Result<String, String> {
        let wave_shape = [1i64, pcm.len() as i64];
        let len_shape = [1i64];
        let wave_len = [pcm.len() as i64];

        let pre_out = self.preprocessor.run(
            &[
                ("waveforms", &wave_shape, InputData::F32(pcm)),
                ("waveforms_lens", &len_shape, InputData::I64(&wave_len)),
            ],
            Some(&["features", "features_lens"]),
        )?;
        let (feat_shape, feat_data) = pre_out[0].as_f32()?;
        let feat_lens = pre_out[1].as_i64()?;
        if feat_shape.len() != 3 || feat_lens.is_empty() {
            return Err("Parakeet: invalid preprocessor output".to_string());
        }
        let feat_shape_i64 = [
            feat_shape[0] as i64,
            feat_shape[1] as i64,
            feat_shape[2] as i64,
        ];

        let enc_out = self.encoder.run(
            &[
                ("audio_signal", &feat_shape_i64, InputData::F32(feat_data)),
                ("length", &len_shape, InputData::I64(&feat_lens[..1])),
            ],
            Some(&["outputs", "encoded_lengths"]),
        )?;
        let (enc_shape, enc_data) = enc_out[0].as_f32()?;
        let enc_lens = enc_out[1].as_i64()?;
        if enc_shape.len() != 3 || enc_lens.is_empty() {
            return Err("Parakeet: invalid encoder output".to_string());
        }
        // `outputs` has shape `[1, D, T_enc]`; extract frame `t` of size `D`.
        let dim = enc_shape[1];
        let total_frames = enc_shape[2];
        let valid_frames = (enc_lens[0].max(0) as usize).min(total_frames);

        let s1_elems = (self.state1_shape[0] * self.state1_shape[2]) as usize;
        let s2_elems = (self.state2_shape[0] * self.state2_shape[2]) as usize;
        let mut state1 = vec![0.0f32; s1_elems];
        let mut state2 = vec![0.0f32; s2_elems];
        let mut frame_buf = vec![0.0f32; dim];

        let vocab_size = self.vocab.len();
        let mut tokens: Vec<usize> = Vec::new();
        let mut t = 0usize;
        let mut emitted = 0usize;
        let enc_frame_shape = [1i64, dim as i64, 1i64];
        let target_shape = [1i64, 1i64];
        let target_len = [1i32];

        while t < valid_frames {
            for (d, slot) in frame_buf.iter_mut().enumerate() {
                *slot = enc_data[d * total_frames + t];
            }
            let prev_tok = tokens.last().map(|&id| id as i32).unwrap_or(self.blank_idx);
            let target_val = [prev_tok];

            let dec_out = self.decoder_joint.run(
                &[
                    (
                        "encoder_outputs",
                        &enc_frame_shape,
                        InputData::F32(&frame_buf),
                    ),
                    ("targets", &target_shape, InputData::I32(&target_val)),
                    ("target_length", &len_shape, InputData::I32(&target_len)),
                    (
                        "input_states_1",
                        &self.state1_shape,
                        InputData::F32(&state1),
                    ),
                    (
                        "input_states_2",
                        &self.state2_shape,
                        InputData::F32(&state2),
                    ),
                ],
                Some(&["outputs", "output_states_1", "output_states_2"]),
            )?;
            let (_, vec) = dec_out[0].as_f32()?;
            if vec.len() <= vocab_size {
                return Err("Parakeet: invalid TDT joint output size".to_string());
            }
            let tok = argmax(&vec[..vocab_size]);
            let step = argmax(&vec[vocab_size..]);

            if (tok as i32) != self.blank_idx {
                let (_, new_s1) = dec_out[1].as_f32()?;
                let (_, new_s2) = dec_out[2].as_f32()?;
                state1.copy_from_slice(new_s1);
                state2.copy_from_slice(new_s2);
                tokens.push(tok);
                emitted += 1;
            }

            if step > 0 {
                t += step;
                emitted = 0;
            } else if (tok as i32) == self.blank_idx || emitted >= MAX_TOKENS_PER_FRAME {
                t += 1;
                emitted = 0;
            }
        }

        let mut text = String::new();
        for id in tokens {
            if let Some(piece) = self.vocab.get(id) {
                text.push_str(piece);
            }
        }
        Ok(text.trim_start_matches(' ').to_string())
    }
}

fn window_db(samples: &[f32]) -> f32 {
    if samples.is_empty() {
        return -160.0;
    }
    let sum_sq: f32 = samples.iter().map(|s| s * s).sum();
    let rms = (sum_sq / (samples.len() as f32)).sqrt();
    20.0 * rms.max(1e-7).log10()
}

fn soft_limit(x: f32) -> f32 {
    const KNEE: f32 = 0.85;
    const HEADROOM: f32 = 0.14;
    let abs = x.abs();
    if abs <= KNEE {
        x
    } else {
        x.signum() * (KNEE + HEADROOM * ((abs - KNEE) / HEADROOM).tanh())
    }
}

/// Removes DC offset and gently lifts quiet speech toward Parakeet's nominal
/// level without amplifying constant background hum or clipping transient clicks.
pub(crate) fn prepare_pcm_for_parakeet(pcm: &[f32]) -> Vec<f32> {
    if pcm.is_empty() {
        return Vec::new();
    }
    let mean = (pcm.iter().map(|&s| f64::from(s)).sum::<f64>() / (pcm.len() as f64)) as f32;
    let mut cleaned: Vec<f32> = pcm.iter().map(|&s| s - mean).collect();

    let mut window_dbs: Vec<f32> = cleaned
        .chunks(PAUSE_WINDOW_SAMPLES)
        .map(window_db)
        .collect();
    if window_dbs.is_empty() {
        return cleaned;
    }
    window_dbs.sort_by(|a, b| a.total_cmp(b));
    let floor_db = window_dbs[window_dbs.len() / 20];
    let speech_idx = ((window_dbs.len() - 1) * 95) / 100;
    let speech_db = window_dbs[speech_idx];

    if (ADAPTIVE_FLOOR_MIN_DB..GAIN_TRIGGER_RMS_DB).contains(&speech_db)
        && (speech_db - floor_db) >= ADAPTIVE_MIN_DYNAMIC_RANGE_DB
    {
        let desired_db = GAIN_TARGET_RMS_DB - speech_db;
        let max_floor_db = (GAIN_MAX_FLOOR_AFTER_DB - floor_db).max(0.0);
        let gain_db = desired_db.min(max_floor_db);
        if gain_db > 0.5 {
            let gain = 10.0_f32.powf(gain_db / 20.0).min(GAIN_MAX_FACTOR);
            for sample in &mut cleaned {
                *sample = soft_limit(*sample * gain);
            }
        }
    }
    cleaned
}

fn effective_pause_threshold_db(peak_db: f32, floor_db: f32) -> f32 {
    if peak_db >= ADAPTIVE_FLOOR_MIN_DB && (peak_db - floor_db) >= ADAPTIVE_MIN_DYNAMIC_RANGE_DB {
        let adaptive = (peak_db - 12.0)
            .max(floor_db + ADAPTIVE_FLOOR_HEADROOM_DB)
            .max(ADAPTIVE_FLOOR_MIN_DB);
        BASE_PAUSE_THRESHOLD_DB.min(adaptive)
    } else {
        BASE_PAUSE_THRESHOLD_DB
    }
}

/// Splits long (>25 s) 16 kHz mono audio on natural speech pauses (capped at 22 s)
/// using an adaptive floor threshold, quietest-valley fallback cuts with overlap,
/// and trailing-word preservation so Conformer attention stays fast and accurate.
pub(crate) fn split_pcm_on_pauses(pcm: &[f32]) -> Vec<(usize, usize)> {
    if pcm.is_empty() {
        return Vec::new();
    }
    let mut windows = Vec::with_capacity(pcm.len().div_ceil(PAUSE_WINDOW_SAMPLES));
    let mut pos = 0usize;
    while pos < pcm.len() {
        let next = (pos + PAUSE_WINDOW_SAMPLES).min(pcm.len());
        windows.push((pos, next, window_db(&pcm[pos..next])));
        pos = next;
    }
    let mut sorted_dbs: Vec<f32> = windows.iter().map(|&(_, _, db)| db).collect();
    sorted_dbs.sort_by(|a, b| a.total_cmp(b));
    let peak_db = sorted_dbs.last().copied().unwrap_or(-160.0);
    let floor_db = sorted_dbs[sorted_dbs.len() / 20];
    let threshold_db = effective_pause_threshold_db(peak_db, floor_db);

    let mut spans = Vec::new();
    let mut chunk_start = 0usize;
    let mut chunk_has_speech = false;
    let mut silence_since_speech = 0usize;
    let mut last_speech = 0usize;
    let mut i = 0usize;

    while i < windows.len() {
        let (win_start, win_end, db) = windows[i];
        let len = win_end - win_start;

        if db >= threshold_db {
            if !chunk_has_speech {
                let lead_in = (win_start.saturating_sub(chunk_start)).min(TAIL_PADDING_SAMPLES);
                chunk_start = win_start - lead_in;
                chunk_has_speech = true;
            }
            silence_since_speech = 0;
            last_speech = win_end;
        } else if chunk_has_speech {
            silence_since_speech += len;
        } else if win_end > TAIL_PADDING_SAMPLES {
            chunk_start = chunk_start.max(win_end - TAIL_PADDING_SAMPLES);
        }

        if chunk_has_speech {
            let span_len = win_end - chunk_start;
            if span_len >= MIN_CHUNK_SAMPLES && silence_since_speech >= PAUSE_SILENCE_SAMPLES {
                let cut = win_end.min(last_speech + TAIL_PADDING_SAMPLES);
                if cut > chunk_start {
                    spans.push((chunk_start, cut));
                }
                chunk_start = cut;
                chunk_has_speech = false;
                silence_since_speech = 0;
            } else if span_len >= MAX_CHUNK_SAMPLES {
                let min_cut_sample = chunk_start + MIN_CHUNK_SAMPLES;
                let search_start_sample = win_end
                    .saturating_sub(VALLEY_SEARCH_SAMPLES)
                    .max(min_cut_sample);
                let search_lo = (search_start_sample / PAUSE_WINDOW_SAMPLES).min(i);
                let mut best_idx = i;
                let mut best_db = windows[i].2;
                for cand in (search_lo..i).rev() {
                    if windows[cand].2 < best_db - 0.5 {
                        best_db = windows[cand].2;
                        best_idx = cand;
                    }
                }
                let cut = windows[best_idx].1;
                spans.push((chunk_start, cut));
                if cut >= pcm.len() {
                    chunk_has_speech = false;
                    break;
                }
                let next_start = cut
                    .saturating_sub(HARD_CUT_OVERLAP_SAMPLES)
                    .max(chunk_start + PAUSE_WINDOW_SAMPLES);
                chunk_start = next_start;
                chunk_has_speech = false;
                silence_since_speech = 0;
                last_speech = next_start;
                i = next_start / PAUSE_WINDOW_SAMPLES;
                continue;
            }
        }

        i += 1;
    }

    if chunk_has_speech {
        let end = pcm.len().min(last_speech + TAIL_PADDING_SAMPLES);
        let len = end.saturating_sub(chunk_start);
        if len >= MIN_FINAL_CHUNK_SAMPLES || spans.is_empty() {
            spans.push((chunk_start, end));
        }
    }

    if spans.is_empty() && peak_db >= ADAPTIVE_FLOOR_MIN_DB {
        let mut start = 0usize;
        while start < pcm.len() {
            let end = (start + MAX_CHUNK_SAMPLES).min(pcm.len());
            spans.push((start, end));
            if end == pcm.len() {
                break;
            }
            start = end.saturating_sub(HARD_CUT_OVERLAP_SAMPLES);
        }
    }

    spans
}

fn normalized_boundary_word(word: &str) -> String {
    word.trim_matches(|c: char| !c.is_alphanumeric())
        .to_lowercase()
}

pub(crate) fn join_chunk_transcripts(chunks: &[String]) -> String {
    let mut combined: Vec<String> = Vec::new();
    let mut ended_with_terminal = false;

    for raw in chunks {
        let clean = policy::sanitize_transcript(raw);
        let words: Vec<&str> = clean.split_whitespace().collect();
        if words.is_empty() {
            continue;
        }
        let mut drop_prefix = 0usize;
        if !combined.is_empty() && !ended_with_terminal {
            let max_overlap = 2.min(combined.len()).min(words.len());
            for overlap in (1..=max_overlap).rev() {
                let tail_matches = (0..overlap).all(|i| {
                    let a = normalized_boundary_word(&combined[combined.len() - overlap + i]);
                    let b = normalized_boundary_word(words[i]);
                    !a.is_empty() && a == b
                });
                if tail_matches {
                    drop_prefix = overlap;
                    break;
                }
            }
        }
        for w in &words[drop_prefix..] {
            combined.push((*w).to_string());
        }
        ended_with_terminal = combined
            .last()
            .and_then(|w| w.chars().last())
            .is_some_and(|c| matches!(c, '.' | '!' | '?' | ':' | ';'));
    }

    policy::sanitize_transcript(&combined.join(" "))
}

fn argmax(slice: &[f32]) -> usize {
    let mut best_idx = 0usize;
    let mut best_val = f32::NEG_INFINITY;
    for (idx, &val) in slice.iter().enumerate() {
        if val > best_val {
            best_val = val;
            best_idx = idx;
        }
    }
    best_idx
}

/// Pure-Rust SentencePiece Unigram tokenizer reading `source.tsv`, `vocab.json`
/// and `target_vocab.json` from Mozilla Firefox Translations exports.
pub struct SpUnigram {
    vocab: HashMap<String, i64>,
    id_to_piece: HashMap<i64, String>,
    scores: HashMap<String, f64>,
    max_piece_chars: usize,
    pub eos_id: i64,
    pub unk_id: i64,
    pub pad_id: i64,
}

impl SpUnigram {
    pub fn load(pair_dir: &Path) -> Result<Self, String> {
        let vocab_raw = fs::read(pair_dir.join("vocab.json")).map_err(|_| {
            tr!(
                "Übersetzungsvokabular fehlt.",
                "Translation vocabulary is missing."
            )
        })?;
        let vocab: HashMap<String, i64> = serde_json::from_slice(&vocab_raw).map_err(|_| {
            tr!(
                "Übersetzungsvokabular ist beschädigt.",
                "Translation vocabulary is corrupted."
            )
        })?;
        let target_raw = fs::read(pair_dir.join("target_vocab.json")).map_err(|_| {
            tr!(
                "Zielvokabular fehlt.",
                "Target translation vocabulary is missing."
            )
        })?;
        let target_map: HashMap<String, i64> =
            serde_json::from_slice(&target_raw).map_err(|_| {
                tr!(
                    "Zielvokabular ist beschädigt.",
                    "Target translation vocabulary is corrupted."
                )
            })?;
        let pad_id = *target_map.get("<pad>").ok_or_else(|| {
            tr!(
                "Pad-Token im Übersetzungspaket fehlt.",
                "Pad token missing in translation package."
            )
        })?;
        let eos_id = *vocab.get("</s>").unwrap_or(&0);
        let unk_id = *vocab.get("<unk>").unwrap_or(&1);
        let id_to_piece: HashMap<i64, String> =
            target_map.into_iter().map(|(k, v)| (v, k)).collect();

        let tsv = fs::read_to_string(pair_dir.join("source.tsv")).map_err(|_| {
            tr!(
                "Token-Tabelle des Übersetzungspakets fehlt.",
                "Token table of translation package is missing."
            )
        })?;
        let mut scores = HashMap::new();
        let mut max_piece_chars = 1usize;
        for line in tsv.lines() {
            let Some((piece, score_str)) = line.split_once('\t') else {
                continue;
            };
            let score_field = score_str.split('\t').next().unwrap_or(score_str);
            if let Ok(score) = score_field.parse::<f64>() {
                let char_len = piece.chars().count();
                if char_len > max_piece_chars {
                    max_piece_chars = char_len;
                }
                scores.insert(piece.to_string(), score);
            }
        }

        Ok(Self {
            vocab,
            id_to_piece,
            scores,
            max_piece_chars,
            eos_id,
            unk_id,
            pad_id,
        })
    }

    pub fn encode(&self, text: &str) -> Vec<i64> {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return vec![self.eos_id];
        }
        let normalized = format!("\u{2581}{}", trimmed.replace(' ', "\u{2581}"));
        let mut byte_offsets: Vec<usize> = normalized.char_indices().map(|(i, _)| i).collect();
        byte_offsets.push(normalized.len());
        let n = byte_offsets.len() - 1;

        let mut best_score = vec![-1e18_f64; n + 1];
        let mut best_prev = vec![0usize; n + 1];
        let mut reachable = vec![false; n + 1];
        best_score[0] = 0.0;
        reachable[0] = true;

        for i in 0..n {
            if !reachable[i] {
                continue;
            }
            let limit = n.min(i + self.max_piece_chars);
            let mut matched_single = false;
            for j in (i + 1)..=limit {
                let sub = &normalized[byte_offsets[i]..byte_offsets[j]];
                if let Some(&sc) = self.scores.get(sub) {
                    if self.vocab.contains_key(sub) {
                        if j == i + 1 {
                            matched_single = true;
                        }
                        let cand = best_score[i] + sc;
                        if !reachable[j] || cand > best_score[j] {
                            best_score[j] = cand;
                            best_prev[j] = i;
                            reachable[j] = true;
                        }
                    }
                }
            }
            if !matched_single {
                let cand = best_score[i] - 100.0;
                if !reachable[i + 1] || cand > best_score[i + 1] {
                    best_score[i + 1] = cand;
                    best_prev[i + 1] = i;
                    reachable[i + 1] = true;
                }
            }
        }

        let mut pieces = Vec::new();
        let mut cur = n;
        while cur > 0 {
            let prev = best_prev[cur];
            pieces.push(&normalized[byte_offsets[prev]..byte_offsets[cur]]);
            cur = prev;
        }
        pieces.reverse();
        let mut ids: Vec<i64> = pieces
            .into_iter()
            .map(|p| *self.vocab.get(p).unwrap_or(&self.unk_id))
            .collect();
        ids.push(self.eos_id);
        ids
    }

    pub fn decode(&self, ids: &[i64]) -> String {
        let mut out = String::new();
        for &id in ids {
            if id == self.eos_id || id == self.pad_id {
                break;
            }
            if let Some(piece) = self.id_to_piece.get(&id) {
                if matches!(piece.as_str(), "<s>" | "</s>" | "<pad>" | "<unk>") {
                    continue;
                }
                out.push_str(piece);
            }
        }
        out.replace('\u{2581}', " ").trim().to_string()
    }
}

pub struct BergamotPair {
    encoder: Session,
    decoder: Session,
    tokenizer: SpUnigram,
    depth: usize,
    dim: usize,
    has_use_cache: bool,
    past_names: Vec<String>,
    pos_name: String,
}

impl BergamotPair {
    pub fn load(rt: &Runtime, pair_dir: &Path) -> Result<Self, String> {
        let encoder = rt.load_session_with_ep(
            &pair_dir.join("encoder_model.int8.onnx"),
            2,
            ExecutionProviderPreference::Cpu,
        )?;
        let decoder = rt.load_session_with_ep(
            &pair_dir.join("decoder_model_merged.int8.onnx"),
            2,
            ExecutionProviderPreference::Cpu,
        )?;
        let tokenizer = SpUnigram::load(pair_dir)?;

        let past_count = decoder
            .input_names()
            .filter(|n| n.starts_with("past_key_values."))
            .count();
        if past_count < 2 {
            return Err("Bergamot: invalid decoder cache inputs".to_string());
        }
        let depth = past_count - 1;
        let first_shape = decoder
            .input_shape("past_key_values.0.decoder.key")
            .ok_or_else(|| "Bergamot: missing past_key_values.0.decoder.key".to_string())?;
        let dim = (*first_shape.get(3).unwrap_or(&384)).max(1) as usize;
        let has_use_cache = decoder.input_names().any(|n| n == "use_cache_branch");
        let past_names: Vec<String> = (0..depth)
            .map(|l| format!("past_key_values.{l}.decoder.key"))
            .collect();
        let pos_name = format!("past_key_values.{depth}.decoder.key");

        Ok(Self {
            encoder,
            decoder,
            tokenizer,
            depth,
            dim,
            has_use_cache,
            past_names,
            pos_name,
        })
    }

    pub fn translate_text(&mut self, text: &str) -> Result<String, String> {
        let mut lines_out = Vec::new();
        for line in text.split('\n') {
            let trimmed = line.trim();
            if trimmed.is_empty() {
                lines_out.push(String::new());
                continue;
            }
            let chunks = split_long_line(trimmed, 240);
            let mut translated_chunks = Vec::with_capacity(chunks.len());
            for chunk in chunks {
                translated_chunks.push(self.translate_segment(&chunk)?);
            }
            lines_out.push(translated_chunks.join(" "));
        }
        Ok(lines_out.join("\n"))
    }

    fn translate_segment(&mut self, segment: &str) -> Result<String, String> {
        let ids = self.tokenizer.encode(segment);
        let seq_len = ids.len() as i64;
        let in_shape = [1i64, seq_len];
        let mask = vec![1i64; ids.len()];

        let enc_out = self.encoder.run(
            &[
                ("input_ids", &in_shape, InputData::I64(&ids)),
                ("attention_mask", &in_shape, InputData::I64(&mask)),
            ],
            Some(&["last_hidden_state"]),
        )?;
        let (hid_shape, hid_data) = enc_out[0].as_f32()?;
        if hid_shape.len() != 3 {
            return Err("Bergamot: invalid encoder hidden state".to_string());
        }
        let hid_shape_i64 = [
            hid_shape[0] as i64,
            hid_shape[1] as i64,
            hid_shape[2] as i64,
        ];

        let mut past_cells: Vec<(Vec<i64>, Vec<f32>)> = (0..self.depth)
            .map(|_| (vec![1, 1, 0, self.dim as i64], Vec::new()))
            .collect();
        let mut pos_state: (Vec<i64>, Vec<f32>) = (vec![1, 1, 0, 1], Vec::new());

        let mut cur_token = self.tokenizer.pad_id;
        let mut out_ids = Vec::new();
        let tok_shape = [1i64, 1i64];
        let cache_flag = [true];
        let cache_shape = [1i64];

        for _ in 0..MAX_TRANSLATION_STEPS {
            let tok_arr = [cur_token];
            let mut feeds: Vec<(&str, &[i64], InputData<'_>)> = Vec::with_capacity(self.depth + 5);
            feeds.push(("input_ids", &tok_shape, InputData::I64(&tok_arr)));
            feeds.push(("encoder_attention_mask", &in_shape, InputData::I64(&mask)));
            feeds.push((
                "encoder_hidden_states",
                &hid_shape_i64,
                InputData::F32(hid_data),
            ));
            if self.has_use_cache {
                feeds.push((
                    "use_cache_branch",
                    &cache_shape,
                    InputData::Bool(&cache_flag),
                ));
            }
            for (name, cell) in self.past_names.iter().zip(&past_cells) {
                feeds.push((name, &cell.0, InputData::F32(&cell.1)));
            }
            feeds.push((&self.pos_name, &pos_state.0, InputData::F32(&pos_state.1)));

            let step_out = self.decoder.run(&feeds, None)?;
            if step_out.len() < 1 + self.depth + 1 {
                return Err("Bergamot: incomplete decoder step outputs".to_string());
            }
            let (_, logits) = step_out[0].as_f32()?;
            let next_id = argmax(logits) as i64;
            if next_id == self.tokenizer.eos_id {
                break;
            }
            out_ids.push(next_id);
            cur_token = next_id;

            for l in 0..self.depth {
                let (s, d) = step_out[1 + l].as_f32()?;
                past_cells[l] = (s.iter().map(|&v| v as i64).collect(), d.to_vec());
            }
            let (ps, pd) = step_out[1 + self.depth].as_f32()?;
            pos_state = (ps.iter().map(|&v| v as i64).collect(), pd.to_vec());
        }

        Ok(self.tokenizer.decode(&out_ids))
    }
}

fn split_long_line(line: &str, max_chars: usize) -> Vec<String> {
    if line.chars().count() <= max_chars {
        return vec![line.to_string()];
    }
    let mut parts = Vec::new();
    let mut current = String::new();
    for word in line.split_whitespace() {
        if !current.is_empty() && current.chars().count() + 1 + word.chars().count() > max_chars {
            parts.push(std::mem::take(&mut current));
        }
        if !current.is_empty() {
            current.push(' ');
        }
        current.push_str(word);
        if current.chars().count() >= 80
            && (word.ends_with('.') || word.ends_with('?') || word.ends_with('!'))
        {
            parts.push(std::mem::take(&mut current));
        }
    }
    if !current.is_empty() {
        parts.push(current);
    }
    parts
}

/// Detects the source language among Parakeet's supported OpenDictate languages
/// when `language` is `auto` (`None`). Defaults to `"de"` on ties.
pub fn guess_source_language(text: &str) -> &'static str {
    if text.chars().any(|c| matches!(c, '\u{0400}'..='\u{04FF}')) {
        return "uk";
    }
    let words: Vec<String> = text
        .split(|c: char| !c.is_alphabetic())
        .filter(|w| !w.is_empty())
        .map(|w| w.to_lowercase())
        .collect();
    let candidates: &[(&str, &[&str])] = &[
        (
            "de",
            &[
                "der", "die", "das", "und", "ich", "nicht", "ist", "wir", "für", "mit", "auf",
                "den", "ein", "eine", "sie", "du", "mir", "bitte", "heute", "noch",
            ],
        ),
        (
            "en",
            &[
                "the", "and", "you", "for", "with", "that", "this", "have", "are", "not", "from",
                "please", "can", "your", "will", "about",
            ],
        ),
        (
            "fr",
            &[
                "le", "la", "les", "des", "est", "pour", "dans", "que", "pas", "une", "avec",
                "nous", "vous", "sur", "plus",
            ],
        ),
        (
            "es",
            &[
                "el", "la", "los", "las", "que", "para", "con", "una", "por", "como", "pero",
                "más", "está", "hola",
            ],
        ),
        (
            "it",
            &[
                "il", "lo", "gli", "che", "per", "con", "una", "non", "sono", "della", "questo",
                "oggi",
            ],
        ),
        (
            "pt",
            &[
                "os", "as", "que", "para", "com", "uma", "não", "por", "mais", "está", "você",
            ],
        ),
        (
            "nl",
            &[
                "het", "een", "van", "dat", "niet", "voor", "met", "zijn", "naar", "maar", "ook",
            ],
        ),
        (
            "pl",
            &[
                "nie", "się", "jest", "jak", "czy", "dla", "tego", "tak", "tylko", "jeszcze",
            ],
        ),
    ];
    let mut best_lang = "de";
    let mut best_hits = 0usize;
    for &(lang, stop) in candidates {
        let hits = words.iter().filter(|w| stop.contains(&w.as_str())).count();
        if hits > best_hits {
            best_hits = hits;
            best_lang = lang;
        }
    }
    best_lang
}

/// Holds loaded ONNX Runtime, Parakeet speech model, compact TinyASR engine,
/// and cached translation pairs inside the warm background worker (or in-process fallback).
pub struct LocalModelHost {
    models_root: PathBuf,
    runtime: Option<Runtime>,
    speech: Option<ParakeetEngine>,
    tinyasr: Option<crate::tinyasr_engine::TinyAsrEngine>,
    pairs: BTreeMap<String, BergamotPair>,
}

pub(crate) fn prefers_tinyasr(settings: &settings::Settings) -> bool {
    settings.prefers_tinyasr()
        || matches!(
            settings.model.as_str(),
            "tinyasr" | "tinyasr-dach-v2" | "tinyasr-dach-v1" | "local-fast"
        )
}

pub(crate) fn should_use_tinyasr(
    models_root: &Path,
    has_loaded_runtime: bool,
    settings: &settings::Settings,
) -> bool {
    let parakeet_ready = model_store::is_speech_installed(models_root)
        && (has_loaded_runtime || model_store::resolve_runtime_lib(models_root).is_some());
    let tinyasr_ready = model_store::is_tinyasr_installed(models_root);
    tinyasr_ready && (prefers_tinyasr(settings) || !parakeet_ready)
}

impl LocalModelHost {
    pub fn new(models_root: PathBuf) -> Self {
        Self {
            models_root,
            runtime: None,
            speech: None,
            tinyasr: None,
            pairs: BTreeMap::new(),
        }
    }

    #[cfg(test)]
    pub fn with_runtime(models_root: PathBuf, runtime: Runtime) -> Self {
        Self {
            models_root,
            runtime: Some(runtime),
            speech: None,
            tinyasr: None,
            pairs: BTreeMap::new(),
        }
    }

    fn ensure_runtime(&mut self) -> Result<Runtime, String> {
        if let Some(rt) = &self.runtime {
            return Ok(rt.clone());
        }
        let lib_path = model_store::resolve_runtime_lib(&self.models_root).ok_or_else(|| {
            tr!(
                "ONNX Runtime fehlt. Lade das Sprachmodell mit `opendictate model download speech` oder installiere `onnxruntime-cpu`.",
                "ONNX Runtime is missing. Download the speech model with `opendictate model download speech` or install `onnxruntime-cpu`."
            )
        })?;
        let rt = Runtime::open(&lib_path)?;
        self.runtime = Some(rt.clone());
        Ok(rt)
    }

    pub fn warm(
        &mut self,
        spoken_lang: Option<&str>,
        target_lang: Option<&str>,
        prefer_tinyasr: bool,
    ) -> Result<(), String> {
        let parakeet_ready = model_store::is_speech_installed(&self.models_root)
            && (self.runtime.is_some()
                || model_store::resolve_runtime_lib(&self.models_root).is_some());
        if prefer_tinyasr && model_store::is_tinyasr_installed(&self.models_root) {
            let _ = self.ensure_tinyasr()?;
        } else if parakeet_ready {
            let _ = self.ensure_speech()?;
        } else if model_store::is_tinyasr_installed(&self.models_root) {
            let _ = self.ensure_tinyasr()?;
        }
        if let Some(target) = target_lang {
            let src = spoken_lang.unwrap_or("de");
            if let Ok(needed) = model_store::plan_translation_pairs(src, target) {
                if needed
                    .iter()
                    .all(|p| model_store::is_pair_installed(&self.models_root, p))
                {
                    for pair in needed {
                        let _ = self.ensure_pair(&pair)?;
                    }
                }
            }
        }
        Ok(())
    }

    fn ensure_speech(&mut self) -> Result<&mut ParakeetEngine, String> {
        if !model_store::is_speech_installed(&self.models_root) {
            let sz = model_store::format_mib(model_store::speech_total_bytes());
            return Err(tr!(
                "Lokales Sprachmodell fehlt ({sz}). Lade es einmalig mit: `opendictate model download speech`.",
                "Local speech model is missing ({sz}). Download it once with: `opendictate model download speech`."
            ));
        }
        if self.speech.is_none() {
            let rt = self.ensure_runtime()?;
            let engine = ParakeetEngine::load(&rt, &model_store::speech_dir(&self.models_root))?;
            self.speech = Some(engine);
        }
        Ok(self.speech.as_mut().expect("speech loaded"))
    }

    pub fn ensure_tinyasr_engine(
        &mut self,
    ) -> Result<&mut crate::tinyasr_engine::TinyAsrEngine, String> {
        self.ensure_tinyasr()
    }

    fn ensure_tinyasr(&mut self) -> Result<&mut crate::tinyasr_engine::TinyAsrEngine, String> {
        if self.tinyasr.is_none() {
            let engine = crate::tinyasr_engine::TinyAsrEngine::load(&model_store::tinyasr_dir(
                &self.models_root,
            ))?;
            self.tinyasr = Some(engine);
        }
        Ok(self.tinyasr.as_mut().expect("tinyasr loaded"))
    }

    fn ensure_pair(&mut self, pair: &str) -> Result<&mut BergamotPair, String> {
        if !model_store::is_pair_installed(&self.models_root, pair) {
            let sz = model_store::pair_total_bytes(pair)
                .map(model_store::format_mib)
                .unwrap_or_else(|| "~55 MB".to_string());
            return Err(tr!(
                "Übersetzungspaket `{pair}` fehlt ({sz}). Lade es einmalig mit: `opendictate model download {pair}`.",
                "Translation package `{pair}` is missing ({sz}). Download it once with: `opendictate model download {pair}`."
            ));
        }
        if !self.pairs.contains_key(pair) {
            let rt = self.ensure_runtime()?;
            // Keep at most 4 pairs resident in RAM at once.
            if self.pairs.len() >= 4 {
                if let Some(first_key) = self.pairs.keys().next().cloned() {
                    self.pairs.remove(&first_key);
                }
            }
            let loaded = BergamotPair::load(&rt, &model_store::pair_dir(&self.models_root, pair))?;
            self.pairs.insert(pair.to_string(), loaded);
        }
        Ok(self.pairs.get_mut(pair).expect("pair loaded"))
    }

    pub fn postprocess_transcript(
        raw: &str,
        spoken_language: Option<&str>,
        vocabulary: &[String],
    ) -> String {
        let mut cleaned = policy::sanitize_transcript(raw);
        if spoken_language.is_none_or(|l| model_store::primary_lang(l) == "de") {
            cleaned = spoken_numbers::written(&cleaned);
        }
        cleaned = spoken_numbers::apply_vocabulary(&cleaned, vocabulary);
        policy::sanitize_transcript(&cleaned)
    }

    pub fn transcribe_wav(
        &mut self,
        wav_bytes: &[u8],
        settings: &settings::Settings,
    ) -> Result<String, String> {
        let use_tinyasr = should_use_tinyasr(&self.models_root, self.runtime.is_some(), settings);

        let raw = if use_tinyasr {
            let pcm = decode_wav_to_16k_mono(wav_bytes)?;
            let engine = self.ensure_tinyasr()?;
            engine.transcribe_pcm16k(&pcm, settings.language.as_deref(), &settings.vocabulary)?
        } else {
            if let Some(lang) = settings.language.as_deref() {
                if !model_store::speech_supports_language(lang) {
                    return Err(tr!(
                        "Das lokale Sprachmodell (Parakeet v3) unterstützt die Ausgangssprache `{lang}` nicht (25 europäische Sprachen werden unterstützt).",
                        "The local speech model (Parakeet v3) does not support source language `{lang}` (25 European languages are supported)."
                    ));
                }
            }
            let pcm = decode_wav_to_16k_mono(wav_bytes)?;
            self.ensure_speech()?.transcribe_pcm16k(&pcm)?
        };
        Ok(Self::postprocess_transcript(
            &raw,
            settings.language.as_deref(),
            &settings.vocabulary,
        ))
    }

    pub fn translate(
        &mut self,
        text: &str,
        spoken_language: Option<&str>,
        target_language: &str,
    ) -> Result<String, String> {
        let src = match spoken_language {
            Some(lang) => model_store::primary_lang(lang),
            None => guess_source_language(text).to_string(),
        };
        let pairs = model_store::plan_translation_pairs(&src, target_language)?;
        if pairs.is_empty() {
            return Ok(text.to_string());
        }
        let missing: Vec<&String> = pairs
            .iter()
            .filter(|p| !model_store::is_pair_installed(&self.models_root, p))
            .collect();
        if !missing.is_empty() {
            let names: Vec<&str> = missing.iter().map(|s| s.as_str()).collect();
            let total_bytes: u64 = missing
                .iter()
                .filter_map(|p| model_store::pair_total_bytes(p))
                .sum();
            let cmd_args = names.join(" ");
            return Err(tr!(
                "Übersetzungspaket fehlt: {} ({}). Lade es einmalig mit: `opendictate model download {cmd_args}`.",
                "Translation package missing: {} ({}). Download it once with: `opendictate model download {cmd_args}`.",
                names.join(", "),
                model_store::format_mib(total_bytes)
            ));
        }

        let mut current = text.to_string();
        for pair in pairs {
            current = self.ensure_pair(&pair)?.translate_text(&current)?;
        }
        Ok(policy::sanitize_transcript(&current))
    }
}

/// Checks ahead of recording or processing whether all required local models
/// for `settings` are already installed on disk. Never downloads anything.
#[cfg(test)]
pub fn preflight_check(models_root: &Path, settings: &settings::Settings) -> Result<(), String> {
    let parakeet_ready = model_store::resolve_runtime_lib(models_root).is_some()
        && model_store::is_speech_installed(models_root);
    let tinyasr_ready = model_store::is_tinyasr_installed(models_root);
    if !parakeet_ready && !tinyasr_ready {
        let sz = model_store::format_mib(model_store::speech_total_bytes());
        return Err(tr!(
            "Lokales Sprachmodell fehlt ({sz}). Lade es einmalig mit: `opendictate model download speech`.",
            "Local speech model is missing ({sz}). Download it once with: `opendictate model download speech`."
        ));
    }
    if let Some(lang) = settings.language.as_deref() {
        if !model_store::speech_supports_language(lang) {
            return Err(tr!(
                "Das lokale Sprachmodell unterstützt die Ausgangssprache `{lang}` nicht.",
                "The local speech model does not support source language `{lang}`."
            ));
        }
    }
    if let Some(target) = settings.target_language.as_deref() {
        if let Some(src) = settings.language.as_deref() {
            let pairs = model_store::plan_translation_pairs(src, target)?;
            let missing: Vec<String> = pairs
                .into_iter()
                .filter(|p| !model_store::is_pair_installed(models_root, p))
                .collect();
            if !missing.is_empty() {
                let total_bytes: u64 = missing
                    .iter()
                    .filter_map(|p| model_store::pair_total_bytes(p))
                    .sum();
                let args = missing.join(" ");
                return Err(tr!(
                    "Übersetzungspaket fehlt: {} ({}). Lade es einmalig mit: `opendictate model download {args}`.",
                    "Translation package missing: {} ({}). Download it once with: `opendictate model download {args}`.",
                    missing.join(", "),
                    model_store::format_mib(total_bytes)
                ));
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use hound::{WavSpec, WavWriter};

    #[test]
    fn stereo_48khz_wav_decodes_and_resamples_to_16khz_mono() {
        let mut buf = Cursor::new(Vec::new());
        let spec = WavSpec {
            channels: 2,
            sample_rate: 48_000,
            bits_per_sample: 16,
            sample_format: SampleFormat::Int,
        };
        {
            let mut writer = WavWriter::new(&mut buf, spec).unwrap();
            for _ in 0..48_000 {
                writer.write_sample(16_384i16).unwrap();
                writer.write_sample(16_384i16).unwrap();
            }
            writer.finalize().unwrap();
        }
        let mono = decode_wav_to_16k_mono(buf.get_ref()).unwrap();
        assert_eq!(mono.len(), 16_000);
        assert!((mono[8_000] - 0.5).abs() < 0.01);
    }

    #[test]
    fn language_guesser_distinguishes_german_english_french_and_ukrainian() {
        assert_eq!(
            guess_source_language("Wir treffen uns heute mit dem Kunden für das Projekt."),
            "de"
        );
        assert_eq!(
            guess_source_language("Can you please review the pull request for this feature?"),
            "en"
        );
        assert_eq!(
            guess_source_language("Nous avons une réunion dans le bureau avec vous."),
            "fr"
        );
        assert_eq!(guess_source_language("Привіт, як справи сьогодні?"), "uk");
    }

    #[test]
    fn missing_local_models_fail_cleanly_without_network_and_name_download_command() {
        let dir = crate::test_support::unique_temp_dir("missing-models");
        let mut host = LocalModelHost::new(dir.clone());
        let settings = settings::Settings {
            language: Some("de".to_string()),
            target_language: Some("fr".to_string()),
            ..settings::Settings::default()
        };

        let err = preflight_check(&dir, &settings).unwrap_err();
        assert!(err.contains("opendictate model download speech"), "{err}");

        let tr_err = host.translate("Hallo Welt", Some("de"), "fr").unwrap_err();
        assert!(
            tr_err.contains("de-en") && tr_err.contains("en-fr"),
            "{tr_err}"
        );
        let _ = fs::remove_dir_all(&dir);
    }

    fn sine_wave(sample_rate: u32, freq_hz: f32, amplitude: f32, samples: usize) -> Vec<f32> {
        let step = 2.0 * std::f32::consts::PI * freq_hz / (sample_rate as f32);
        (0..samples)
            .map(|i| amplitude * (step * (i as f32)).sin())
            .collect()
    }

    #[test]
    fn sinc_downsampler_rejects_above_nyquist_alias_and_preserves_speech_band() {
        // 48 kHz -> 16 kHz (target Nyquist = 8 kHz):
        // 1 kHz voice-band tone should pass with minimal loss;
        // 12 kHz tone above Nyquist must be attenuated by >45 dB so it cannot
        // alias onto 4 kHz German sibilants.
        let sr_in = 48_000u32;
        let len_in = sr_in as usize; // 1.0 s
        let voice = sine_wave(sr_in, 1_000.0, 0.5, len_in);
        let alias = sine_wave(sr_in, 12_000.0, 0.5, len_in);

        let voice_16k = resample_to_16k(&voice, sr_in);
        let alias_16k = resample_to_16k(&alias, sr_in);
        assert_eq!(voice_16k.len(), 16_000);
        assert_eq!(alias_16k.len(), 16_000);

        // Trim 100 ms edge transients when measuring steady-state RMS.
        let voice_db = window_db(&voice_16k[1_600..14_400]);
        let expected_voice_db = 20.0 * (0.5f32 / 2.0f32.sqrt()).log10();
        assert!(
            (voice_db - expected_voice_db).abs() < 0.5,
            "voice_db={voice_db:.2} expected={expected_voice_db:.2}"
        );

        let alias_db = window_db(&alias_16k[1_600..14_400]);
        assert!(
            expected_voice_db - alias_db > 45.0,
            "expected >45 dB stopband rejection, got {:.1} dB (alias_db={alias_db:.1})",
            expected_voice_db - alias_db
        );
    }

    #[test]
    fn prepare_pcm_removes_dc_and_lifts_quiet_speech_without_boosting_hum_or_loud_audio() {
        let sr = TARGET_SAMPLE_RATE as usize;

        // 1) Quiet speech (-39 dB RMS) over silence + DC offset + one loud keystroke spike.
        let mut quiet = Vec::with_capacity(sr * 3);
        quiet.extend(vec![0.15f32; sr / 2]); // 0.5 s silence with +0.15 DC offset
        quiet.extend(
            sine_wave(TARGET_SAMPLE_RATE, 350.0, 0.015, sr * 2)
                .into_iter()
                .map(|s| s + 0.15),
        );
        quiet.extend(vec![0.15f32; sr / 2]);
        quiet[sr / 4] = 0.95; // single transient keystroke click

        let prepared = prepare_pcm_for_parakeet(&quiet);
        let mean: f32 = prepared.iter().sum::<f32>() / (prepared.len() as f32);
        assert!(mean.abs() < 0.002, "DC not removed: mean={mean}");
        let speech_db_before = window_db(&sine_wave(TARGET_SAMPLE_RATE, 350.0, 0.015, sr));
        let speech_db_after = window_db(&prepared[sr..(sr * 2)]);
        assert!(
            speech_db_after > speech_db_before + 15.0 && speech_db_after >= -23.0,
            "quiet speech was not lifted: before={speech_db_before:.1} after={speech_db_after:.1}"
        );
        let max_abs = prepared.iter().fold(0.0f32, |m, s| m.max(s.abs()));
        assert!(max_abs < 1.0, "soft limiter clipped: max_abs={max_abs}");

        // 2) Constant -50 dB room hum without dynamic range must NOT be boosted.
        let hum = sine_wave(TARGET_SAMPLE_RATE, 120.0, 0.0045, sr * 3);
        let hum_before = window_db(&hum);
        let hum_after = window_db(&prepare_pcm_for_parakeet(&hum));
        assert!(
            (hum_after - hum_before).abs() < 0.5,
            "constant hum should stay unboosted: before={hum_before:.1} after={hum_after:.1}"
        );

        // 3) Already healthy -15 dB speech must stay at unity gain.
        let mut normal = Vec::with_capacity(sr * 3);
        normal.extend(vec![0.0f32; sr / 2]);
        normal.extend(sine_wave(TARGET_SAMPLE_RATE, 440.0, 0.25, sr * 2));
        normal.extend(vec![0.0f32; sr / 2]);
        let normal_before = window_db(&normal[sr..(sr * 2)]);
        let normal_after = window_db(&prepare_pcm_for_parakeet(&normal)[sr..(sr * 2)]);
        assert!(
            (normal_after - normal_before).abs() < 0.5,
            "healthy speech should stay at unity gain: before={normal_before:.1} after={normal_after:.1}"
        );
    }

    #[test]
    fn pause_chunker_adapts_to_quiet_speech_uses_valleys_and_joins_cleanly() {
        let sr = TARGET_SAMPLE_RATE as usize;

        // 1) Natural 1.0 s pauses split cleanly; brief 0.6 s pause inside a sentence stays intact.
        let mut pcm = Vec::new();
        pcm.extend(vec![0.0f32; sr / 2]);
        pcm.extend(sine_wave(TARGET_SAMPLE_RATE, 300.0, 0.25, sr * 5));
        pcm.extend(vec![0.0f32; sr * 6 / 10]); // 0.6 s pause (< 0.9 s) must NOT split
        pcm.extend(sine_wave(TARGET_SAMPLE_RATE, 300.0, 0.25, sr * 5));
        pcm.extend(vec![0.0f32; sr]); // 1.0 s pause (>= 0.9 s) splits here
        pcm.extend(sine_wave(TARGET_SAMPLE_RATE, 300.0, 0.25, sr * 10));
        pcm.extend(vec![0.0f32; sr]); // 1.0 s pause splits here
        pcm.extend(sine_wave(TARGET_SAMPLE_RATE, 300.0, 0.25, sr / 4)); // short 0.25 s trailing word

        let spans = split_pcm_on_pauses(&pcm);
        assert_eq!(spans.len(), 3, "spans={spans:?}");
        for (start, end) in &spans {
            assert!(end > start);
            assert!(end - start <= MAX_CHUNK_SAMPLES);
        }
        // Trailing 0.25 s word must be preserved in the third span.
        assert!(spans[2].1 >= pcm.len() - sr / 10, "trailing word dropped");

        // 2) Quiet -50 dB speech over -80 dB floor must NOT be silently dropped.
        let mut quiet_long = Vec::new();
        quiet_long.extend(sine_wave(TARGET_SAMPLE_RATE, 200.0, 0.0001, sr / 2));
        quiet_long.extend(sine_wave(TARGET_SAMPLE_RATE, 350.0, 0.0045, sr * 14));
        quiet_long.extend(sine_wave(TARGET_SAMPLE_RATE, 200.0, 0.0001, sr));
        quiet_long.extend(sine_wave(TARGET_SAMPLE_RATE, 350.0, 0.0045, sr * 13));
        let quiet_spans = split_pcm_on_pauses(&quiet_long);
        assert_eq!(quiet_spans.len(), 2, "quiet speech spans={quiet_spans:?}");

        // 3) Nonstop 32 s speech with a 150 ms dip at 20.0 s cuts at the quiet valley + overlaps.
        let mut with_valley = sine_wave(TARGET_SAMPLE_RATE, 300.0, 0.25, sr * 32);
        let valley_start = sr * 20;
        let valley_end = valley_start + sr * 15 / 100;
        for sample in &mut with_valley[valley_start..valley_end] {
            *sample = 0.0;
        }
        let valley_spans = split_pcm_on_pauses(&with_valley);
        assert_eq!(valley_spans.len(), 2, "valley_spans={valley_spans:?}");
        assert!(
            valley_spans[0].1 >= valley_start && valley_spans[0].1 <= valley_end,
            "expected cut inside 20.0..20.15 s valley, got {}",
            valley_spans[0].1 as f32 / sr as f32
        );
        assert_eq!(
            valley_spans[0].1 - valley_spans[1].0,
            HARD_CUT_OVERLAP_SAMPLES
        );

        // 4) Flat nonstop 32 s speech cuts at MAX_CHUNK_SAMPLES (22 s) with overlap into 2 chunks.
        let nonstop = sine_wave(TARGET_SAMPLE_RATE, 300.0, 0.2, sr * 32);
        let hard = split_pcm_on_pauses(&nonstop);
        assert_eq!(hard.len(), 2, "hard={hard:?}");
        assert_eq!(hard[0].1 - hard[0].0, MAX_CHUNK_SAMPLES);
        assert_eq!(hard[0].1 - hard[1].0, HARD_CUT_OVERLAP_SAMPLES);

        // 5) Chunk transcript joining deduplicates boundary repeat only without terminal punctuation.
        assert_eq!(
            join_chunk_transcripts(&[
                "Wir fahren heute Nachmittag".to_string(),
                "heute Nachmittag nach Zürich.".to_string(),
                "Zürich ist schön.".to_string(),
            ]),
            "Wir fahren heute Nachmittag nach Zürich. Zürich ist schön."
        );
    }

    #[test]
    fn real_onnx_parakeet_and_firefox_dach_corpus_when_models_provided() {
        let (Ok(ort_lib), Ok(models_dir)) = (
            std::env::var("OPENDICTATE_TEST_ORT_LIB"),
            std::env::var("OPENDICTATE_TEST_MODELS_DIR"),
        ) else {
            return;
        };
        let models_root = PathBuf::from(&models_dir);
        let rt = Runtime::open(Path::new(&ort_lib)).unwrap();
        let mut host = LocalModelHost::with_runtime(models_root.clone(), rt);

        if let Ok(wav_path) = std::env::var("OPENDICTATE_TEST_DE_WAV") {
            let wav = fs::read(wav_path).unwrap();
            let s = settings::Settings {
                language: Some("de".to_string()),
                ..settings::Settings::default()
            };
            let text = host.transcribe_wav(&wav, &s).unwrap();
            assert_eq!(text, "Alles hat ein Ende, nur die Wurst hat zwei.");
        }

        let corpus: serde_json::Value =
            serde_json::from_str(include_str!("../../fixtures/dach/corpus.json")).unwrap();
        let has_en_it = model_store::is_pair_installed(&models_root, "en-it");
        let has_en_de = model_store::is_pair_installed(&models_root, "en-de");
        for item in corpus.as_array().unwrap() {
            let src_lang = item["source_language"].as_str().unwrap();
            let text = item["text"].as_str().unwrap();
            if src_lang == "de" {
                let expected_en = item["firefox_onnx_int8"]["en"].as_str().unwrap();
                let actual_en = host.translate(text, Some("de"), "en").unwrap();
                assert_eq!(actual_en, expected_en, "mismatch on {}", item["id"]);

                let expected_fr = item["firefox_onnx_int8"]["fr_pivot"].as_str().unwrap();
                let actual_fr = host.translate(text, Some("de"), "fr").unwrap();
                assert_eq!(actual_fr, expected_fr, "pivot mismatch on {}", item["id"]);

                if has_en_it {
                    let expected_it = item["firefox_onnx_int8"]["it_pivot"].as_str().unwrap();
                    let actual_it = host.translate(text, Some("de"), "it").unwrap();
                    assert_eq!(
                        actual_it, expected_it,
                        "it pivot mismatch on {}",
                        item["id"]
                    );
                }
            } else if src_lang == "en" && has_en_de {
                let expected_de = item["firefox_onnx_int8"]["de"].as_str().unwrap();
                let actual_de = host.translate(text, Some("en"), "de").unwrap();
                assert_eq!(actual_de, expected_de, "en->de mismatch on {}", item["id"]);
            }
        }
    }
}
