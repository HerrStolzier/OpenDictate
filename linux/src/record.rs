use std::path::{Path, PathBuf};
use std::sync::mpsc::SyncSender;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use hound::{SampleFormat, WavSpec, WavWriter};

pub const MAX_RECORDING: Duration = Duration::from_secs(90);
/// How long the worker may take to open the microphone before it gives up;
/// `toggle` waits a little longer than this.
pub const START_TIMEOUT: Duration = Duration::from_secs(5);
pub const MINIMUM_RECORDING: Duration = Duration::from_secs(1);
/// Minimum speech duration after padding (`2 * SILENCE_PADDING = 500 ms`):
/// rejects a lone 50 ms click (`550 ms < 600 ms`) while allowing short real
/// utterances and quiet Linux/PipeWire microphones.
pub const MINIMUM_SPEECH_UPLOAD: Duration = Duration::from_millis(600);
pub const SILENCE_THRESHOLD_DB: f64 = -45.0;
const ADAPTIVE_FLOOR_MIN_DB: f64 = -58.0;
const ADAPTIVE_MIN_DYNAMIC_RANGE_DB: f64 = 10.0;
const ADAPTIVE_FLOOR_HEADROOM_DB: f64 = 8.0;
pub const SILENCE_PADDING: Duration = Duration::from_millis(250);
const MINIMUM_TRIM_SAVING: Duration = Duration::from_millis(350);
const LIVE_TAP_CHUNK_SAMPLES: usize = 3_200; // ~200 ms at 16 kHz, ~67 ms at 48 kHz

struct Capture {
    writer: Option<WavWriter<std::io::BufWriter<std::fs::File>>>,
    frames: u64,
    channels: u16,
    error: Option<String>,
    tap: Option<SyncSender<Vec<f32>>>,
    tap_buf: Vec<f32>,
}

pub struct Recording {
    pub path: PathBuf,
    pub duration: Duration,
}

/// Why a recording could not be ended normally, and whether its file was
/// completed with the audio captured so far.
#[derive(Debug)]
pub struct StopError {
    pub message: String,
    pub complete: bool,
}

pub struct RecordingHandle {
    stream: cpal::Stream,
    capture: Arc<Mutex<Capture>>,
    path: PathBuf,
    sample_rate: u32,
    channels: u16,
    sample_format: &'static str,
}

impl RecordingHandle {
    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    pub fn channels(&self) -> u16 {
        self.channels
    }

    pub fn sample_format_name(&self) -> &'static str {
        self.sample_format
    }
}

#[derive(Debug)]
pub struct PreparedAudio {
    path: PathBuf,
    temporary: bool,
    summary: AudioSummary,
}

impl PreparedAudio {
    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn summary(&self) -> AudioSummary {
        self.summary
    }
}

impl Drop for PreparedAudio {
    fn drop(&mut self) {
        if self.temporary {
            let _ = std::fs::remove_file(&self.path);
        }
    }
}

/// Non-sensitive numeric summary of a recording's energy levels for ops logs.
#[derive(Debug, Clone, Copy)]
pub struct AudioSummary {
    pub duration_ms: u128,
    pub speech_ms: u128,
    pub peak_db: f64,
    pub floor_db: f64,
    pub threshold_db: f64,
}

/// What a stopped recording yields for the provider.
#[derive(Debug)]
pub enum Upload {
    Ready(PreparedAudio),
    /// Too short or without speech: nothing is sent, and the recording is
    /// kept with a mark that plain `retry` passes over. Holds the message
    /// for the user and non-sensitive audio level metrics for diagnostics.
    Skipped {
        message: String,
        summary: AudioSummary,
    },
}

fn effective_speech_threshold_db(peak_db: f64, floor_db: f64) -> f64 {
    if peak_db >= ADAPTIVE_FLOOR_MIN_DB && (peak_db - floor_db) >= ADAPTIVE_MIN_DYNAMIC_RANGE_DB {
        SILENCE_THRESHOLD_DB.min((floor_db + ADAPTIVE_FLOOR_HEADROOM_DB).max(ADAPTIVE_FLOOR_MIN_DB))
    } else {
        SILENCE_THRESHOLD_DB
    }
}

pub fn prepare_for_upload(path: &Path) -> Result<Upload, String> {
    let mut reader = hound::WavReader::open(path).map_err(|_| {
        crate::tr!(
            "Aufnahme konnte nicht analysiert werden.",
            "Recording could not be analysed."
        )
    })?;
    let spec = reader.spec();
    if spec.sample_format != SampleFormat::Int || spec.bits_per_sample != 16 || spec.channels == 0 {
        return Err(crate::tr!(
            "Aufnahmeformat wird nicht unterstützt.",
            "Recording format is not supported."
        ));
    }
    let samples = reader
        .samples::<i16>()
        .collect::<Result<Vec<_>, _>>()
        .map_err(|_| {
            crate::tr!(
                "Aufnahme konnte nicht analysiert werden.",
                "Recording could not be analysed."
            )
        })?;
    let channels = usize::from(spec.channels);
    let total_frames = samples.len() / channels;
    let duration = Duration::from_secs_f64(total_frames as f64 / f64::from(spec.sample_rate));
    if duration < MINIMUM_RECORDING {
        return Ok(Upload::Skipped {
            message: crate::tr!(
                "Zu kurz (unter 1 Sekunde) – nichts gesendet.",
                "Too short (under 1 second) – nothing sent."
            ),
            summary: AudioSummary {
                duration_ms: duration.as_millis(),
                speech_ms: 0,
                peak_db: -140.0,
                floor_db: -140.0,
                threshold_db: SILENCE_THRESHOLD_DB,
            },
        });
    }
    let window_frames = ((f64::from(spec.sample_rate) * 0.05).round() as usize).max(1);
    let mut windows = Vec::with_capacity(total_frames.div_ceil(window_frames));
    for start in (0..total_frames).step_by(window_frames) {
        let end = (start + window_frames).min(total_frames);
        let mut sum_squares = 0.0f64;
        let mut count = 0usize;
        for sample in &samples[start * channels..end * channels] {
            let normalized = f64::from(*sample) / 32768.0;
            sum_squares += normalized * normalized;
            count += 1;
        }
        let rms = if count == 0 {
            0.0
        } else {
            (sum_squares / count as f64).sqrt()
        };
        let db = 20.0 * rms.max(0.000_000_1).log10();
        windows.push((start, end, db));
    }
    let mut sorted_dbs: Vec<f64> = windows.iter().map(|(_, _, db)| *db).collect();
    sorted_dbs.sort_by(|a, b| a.total_cmp(b));
    let peak_db = sorted_dbs.last().copied().unwrap_or(-140.0);
    let floor_db = if sorted_dbs.is_empty() {
        -140.0
    } else {
        sorted_dbs[sorted_dbs.len() / 5]
    };
    let threshold_db = effective_speech_threshold_db(peak_db, floor_db);
    let mut first_speech = None;
    let mut last_speech = None;
    for &(start, end, db) in &windows {
        if db >= threshold_db {
            first_speech.get_or_insert(start);
            last_speech = Some(end);
        }
    }
    let Some((first_speech, last_speech)) = first_speech.zip(last_speech) else {
        return Ok(Upload::Skipped {
            message: crate::tr!(
                "Keine Sprache gehört – nichts gesendet.",
                "No speech heard – nothing sent."
            ),
            summary: AudioSummary {
                duration_ms: duration.as_millis(),
                speech_ms: 0,
                peak_db,
                floor_db,
                threshold_db,
            },
        });
    };
    let padding_frames = (SILENCE_PADDING.as_secs_f64() * f64::from(spec.sample_rate)) as usize;
    let start_frame = first_speech.saturating_sub(padding_frames);
    let end_frame = (last_speech + padding_frames).min(total_frames);
    let upload_frames = end_frame.saturating_sub(start_frame);
    let upload_duration =
        Duration::from_secs_f64(upload_frames as f64 / f64::from(spec.sample_rate));
    let summary = AudioSummary {
        duration_ms: duration.as_millis(),
        speech_ms: upload_duration.as_millis(),
        peak_db,
        floor_db,
        threshold_db,
    };
    if upload_duration < MINIMUM_SPEECH_UPLOAD {
        return Ok(Upload::Skipped {
            message: crate::tr!(
                "Zu wenig Sprache – nichts gesendet.",
                "Too little speech – nothing sent."
            ),
            summary,
        });
    }
    let saving = duration.saturating_sub(upload_duration);
    if saving < MINIMUM_TRIM_SAVING {
        return Ok(Upload::Ready(PreparedAudio {
            path: path.to_path_buf(),
            temporary: false,
            summary,
        }));
    }
    let output = path.with_extension("upload.wav");
    let write_result = (|| {
        let mut writer = WavWriter::create(&output, spec).map_err(|_| {
            crate::tr!(
                "Vorbereitete Aufnahme konnte nicht gespeichert werden.",
                "Prepared recording could not be saved."
            )
        })?;
        for sample in &samples[start_frame * channels..end_frame * channels] {
            writer.write_sample(*sample).map_err(|_| {
                crate::tr!(
                    "Vorbereitete Aufnahme konnte nicht gespeichert werden.",
                    "Prepared recording could not be saved."
                )
            })?;
        }
        writer.finalize().map_err(|_| {
            crate::tr!(
                "Vorbereitete Aufnahme konnte nicht gespeichert werden.",
                "Prepared recording could not be saved."
            )
        })
    })();
    if let Err(error) = write_result {
        let _ = std::fs::remove_file(&output);
        return Err(error);
    }
    Ok(Upload::Ready(PreparedAudio {
        path: output,
        temporary: true,
        summary,
    }))
}

fn sample_format_label(format: cpal::SampleFormat) -> &'static str {
    match format {
        cpal::SampleFormat::F32 => "f32",
        cpal::SampleFormat::I16 => "i16",
        cpal::SampleFormat::U16 => "u16",
        cpal::SampleFormat::F64 => "f64",
        cpal::SampleFormat::I32 => "i32",
        cpal::SampleFormat::U32 => "u32",
        cpal::SampleFormat::I24 => "i24",
        cpal::SampleFormat::U24 => "u24",
        _ => "other",
    }
}

pub fn start_with_tap(
    path: &Path,
    tap: Option<SyncSender<Vec<f32>>>,
) -> Result<RecordingHandle, String> {
    let host = cpal::default_host();
    let device = host
        .default_input_device()
        .ok_or_else(|| crate::tr!("Kein Mikrofon gefunden.", "No microphone found."))?;
    let config = device
        .default_input_config()
        .map_err(|_| crate::tr!("Mikrofon nicht verfügbar.", "Microphone unavailable."))?;
    let sample_rate = config.sample_rate();
    let channels = config.channels();
    let sample_format = sample_format_label(config.sample_format());
    let spec = WavSpec {
        channels: 1,
        sample_rate,
        bits_per_sample: 16,
        sample_format: SampleFormat::Int,
    };
    let writer = WavWriter::create(path, spec).map_err(|_| io_error())?;
    let tap_buf = if tap.is_some() {
        Vec::with_capacity(LIVE_TAP_CHUNK_SAMPLES)
    } else {
        Vec::new()
    };
    let capture = Arc::new(Mutex::new(Capture {
        writer: Some(writer),
        frames: 0,
        channels,
        error: None,
        tap,
        tap_buf,
    }));
    let stream = match open_stream(&device, config, &capture) {
        Ok(stream) => stream,
        Err(error) => {
            discard_if_silent(&capture, path);
            return Err(error);
        }
    };
    Ok(RecordingHandle {
        stream,
        capture,
        path: path.to_path_buf(),
        sample_rate,
        channels,
        sample_format,
    })
}

/// Opens and starts the input stream that feeds `capture`.
fn open_stream(
    device: &cpal::Device,
    config: cpal::SupportedStreamConfig,
    capture: &Arc<Mutex<Capture>>,
) -> Result<cpal::Stream, String> {
    let stream_config = config.config();
    // cpal 0.18 ranks F64 and 24/32-bit integers above I16 when choosing the
    // default config, so devices without F32 that used to record as I16 now
    // offer one of those; they are converted to the same 16-bit mono WAV.
    let stream = match config.sample_format() {
        cpal::SampleFormat::F32 => build(device, stream_config, capture, write_f32),
        cpal::SampleFormat::I16 => build(device, stream_config, capture, write_i16),
        cpal::SampleFormat::U16 => build(device, stream_config, capture, write_u16),
        cpal::SampleFormat::F64 => build(device, stream_config, capture, write_converted::<f64>),
        cpal::SampleFormat::I32 => build(device, stream_config, capture, write_converted::<i32>),
        cpal::SampleFormat::U32 => build(device, stream_config, capture, write_converted::<u32>),
        cpal::SampleFormat::I24 => {
            build(device, stream_config, capture, write_converted::<cpal::I24>)
        }
        cpal::SampleFormat::U24 => {
            build(device, stream_config, capture, write_converted::<cpal::U24>)
        }
        _ => {
            return Err(crate::tr!(
                "Mikrofon-Sampleformat wird nicht unterstützt.",
                "Microphone sample format is not supported."
            ))
        }
    }
    .map_err(|error| start_failed("build", &error))?;
    stream
        .play()
        .map_err(|error| start_failed("play", &error))?;
    Ok(stream)
}

fn build<T: cpal::SizedSample + 'static>(
    device: &cpal::Device,
    config: cpal::StreamConfig,
    capture: &Arc<Mutex<Capture>>,
    write: fn(&Arc<Mutex<Capture>>, &[T]),
) -> Result<cpal::Stream, cpal::Error> {
    let stream_capture = Arc::clone(capture);
    let err_capture = Arc::clone(capture);
    device.build_input_stream(
        config,
        move |data: &[T], _| write(&stream_capture, data),
        move |error| set_error(&err_capture, error),
        None,
    )
}

/// Notes the audio backend's reason in the worker log (its stderr), which
/// never holds audio or text, and returns the user-facing message.
fn start_failed(step: &str, error: &dyn std::fmt::Display) -> String {
    eprintln!("recording-start-failed step={step} error={error}");
    crate::tr!(
        "Aufnahme konnte nicht starten. Ist ein Mikrofon angeschlossen und als Eingang gewählt?",
        "Recording could not start. Is a microphone connected and selected as input?"
    )
}

/// A recording that failed to start holds no audio, only the WAV header;
/// it is removed so it does not linger in pending. Captured audio is kept.
fn discard_if_silent(capture: &Arc<Mutex<Capture>>, path: &Path) {
    let Ok(mut guard) = capture.lock() else {
        return;
    };
    if guard.frames == 0 && guard.error.is_none() {
        drop(guard.writer.take());
        let _ = std::fs::remove_file(path);
    }
}

impl RecordingHandle {
    /// Stops a recording that is not used. Without audio it is removed and
    /// this returns `None`. Otherwise, and after any capture error, it stays
    /// and this returns whether the file was completed so it can be secured
    /// for retry.
    pub fn abort(self) -> Option<bool> {
        drop(self.stream);
        let Ok(mut capture) = self.capture.lock() else {
            return Some(false);
        };
        capture.tap = None;
        capture.tap_buf.clear();
        let writer = capture.writer.take();
        if capture.frames == 0 {
            drop(writer);
            // After an error the count can miss samples already in the file,
            // so it stays in pending, but is not offered for retry.
            if capture.error.is_some() {
                return Some(false);
            }
            let _ = std::fs::remove_file(&self.path);
            return None;
        }
        Some(writer.is_some_and(|writer| writer.finalize().is_ok()))
    }

    /// Ends the recording for processing. After a capture error (such as a
    /// microphone that was unplugged) the audio up to that point is completed
    /// when possible, so the caller can secure it for `retry`.
    pub fn stop(self) -> Result<Recording, StopError> {
        drop(self.stream);
        let frames = finish(&self.capture)?;
        let duration = if self.sample_rate == 0 {
            Duration::ZERO
        } else {
            Duration::from_secs_f64(frames as f64 / f64::from(self.sample_rate))
        };
        Ok(Recording {
            path: self.path,
            duration,
        })
    }
}

/// Completes the file of a stopped capture and returns its frame count.
fn finish(capture: &Mutex<Capture>) -> Result<u64, StopError> {
    let mut capture = capture.lock().map_err(|_| StopError {
        message: crate::tr!(
            "Aufnahme konnte nicht beendet werden.",
            "Recording could not be stopped."
        ),
        complete: false,
    })?;
    if let Some(tx) = capture.tap.take() {
        if !capture.tap_buf.is_empty() {
            let tail = std::mem::take(&mut capture.tap_buf);
            let _ = tx.try_send(tail);
        }
    } else {
        capture.tap_buf.clear();
    }
    let frames = capture.frames;
    let writer = capture.writer.take();
    if let Some(message) = capture.error.take() {
        // Without counted audio the file may still miss samples, so it is not
        // completed and stays where it is, as in `abort`.
        let complete = frames > 0 && writer.is_some_and(|writer| writer.finalize().is_ok());
        return Err(StopError { message, complete });
    }
    if !writer.is_some_and(|writer| writer.finalize().is_ok()) {
        return Err(StopError {
            message: crate::tr!(
                "Aufnahme konnte nicht gespeichert werden.",
                "Recording could not be saved."
            ),
            complete: false,
        });
    }
    Ok(frames)
}

fn write_f32(capture: &Arc<Mutex<Capture>>, data: &[f32]) {
    write_samples(capture, data.iter().copied(), clamp_i16);
}

fn write_i16(capture: &Arc<Mutex<Capture>>, data: &[i16]) {
    write_samples(capture, data.iter().copied(), |sample| sample);
}

fn write_u16(capture: &Arc<Mutex<Capture>>, data: &[u16]) {
    write_samples(capture, data.iter().copied(), |sample| {
        (i32::from(sample) - 32768) as i16
    });
}

fn write_converted<T: Copy>(capture: &Arc<Mutex<Capture>>, data: &[T])
where
    i16: cpal::FromSample<T>,
{
    write_samples(
        capture,
        data.iter().copied(),
        cpal::FromSample::from_sample_,
    );
}

fn write_samples<T, F>(
    capture: &Arc<Mutex<Capture>>,
    samples: impl IntoIterator<Item = T>,
    convert: F,
) where
    F: Fn(T) -> i16,
{
    let Ok(mut guard) = capture.lock() else {
        return;
    };
    let Capture {
        writer,
        frames,
        channels,
        error,
        tap,
        tap_buf,
    } = &mut *guard;
    let channels = (*channels).max(1) as usize;
    let Some(writer) = writer.as_mut() else {
        return;
    };
    let mut tap_sink = tap.as_ref().map(|tx| (tx, tap_buf));
    match write_downmixed(writer, channels, samples, convert, &mut tap_sink) {
        Ok(written) => *frames += written,
        Err(err) => *error = Some(err),
    }
}

fn push_tap_sample(tap_sink: &mut Option<(&SyncSender<Vec<f32>>, &mut Vec<f32>)>, mono: i16) {
    let Some((tx, buf)) = tap_sink.as_mut() else {
        return;
    };
    buf.push(f32::from(mono) / 32768.0);
    if buf.len() >= LIVE_TAP_CHUNK_SAMPLES {
        let chunk = std::mem::replace(*buf, Vec::with_capacity(LIVE_TAP_CHUNK_SAMPLES));
        let _ = tx.try_send(chunk);
    }
}

fn write_downmixed<T, F>(
    writer: &mut WavWriter<std::io::BufWriter<std::fs::File>>,
    channels: usize,
    samples: impl IntoIterator<Item = T>,
    convert: F,
    tap_sink: &mut Option<(&SyncSender<Vec<f32>>, &mut Vec<f32>)>,
) -> Result<u64, String>
where
    F: Fn(T) -> i16,
{
    let mut frames = 0u64;
    if channels <= 1 {
        for sample in samples {
            let mono = convert(sample);
            writer.write_sample(mono).map_err(|_| write_error())?;
            push_tap_sample(tap_sink, mono);
            frames += 1;
        }
        return Ok(frames);
    }
    let mut acc = 0i32;
    let mut index = 0usize;
    for sample in samples {
        acc += i32::from(convert(sample));
        index += 1;
        if index == channels {
            let mono = (acc / channels as i32) as i16;
            writer.write_sample(mono).map_err(|_| write_error())?;
            push_tap_sample(tap_sink, mono);
            acc = 0;
            index = 0;
            frames += 1;
        }
    }
    Ok(frames)
}

fn clamp_i16(sample: f32) -> i16 {
    let scaled = (sample * f32::from(i16::MAX)).round();
    scaled.clamp(f32::from(i16::MIN), f32::from(i16::MAX)) as i16
}

fn set_error(capture: &Arc<Mutex<Capture>>, error: cpal::Error) {
    // cpal 0.18 reports ALSA overruns and then recovers from them itself, so
    // they no longer end the recording (0.15 stopped capturing on most of
    // them). Up to about one period of audio can be missing at that point. A
    // failed recovery is reported as a separate error.
    if error.kind() == cpal::ErrorKind::Xrun {
        return;
    }
    if let Ok(mut guard) = capture.lock() {
        guard.error = Some(crate::tr!(
            "Aufnahme unterbrochen.",
            "Recording interrupted."
        ));
        let _ = error;
    }
}

fn io_error() -> String {
    crate::tr!(
        "Aufnahme konnte nicht gespeichert werden.",
        "Recording could not be saved."
    )
}

fn write_error() -> String {
    crate::tr!(
        "Aufnahme konnte nicht gespeichert werden.",
        "Recording could not be saved."
    )
}

#[cfg(test)]
pub fn write_silence_fixture(path: &Path, sample_rate: u32, frames: u32) -> std::io::Result<()> {
    let spec = WavSpec {
        channels: 1,
        sample_rate,
        bits_per_sample: 16,
        sample_format: SampleFormat::Int,
    };
    let map = |error: hound::Error| std::io::Error::other(error);
    let mut writer = WavWriter::create(path, spec).map_err(map)?;
    for _ in 0..frames {
        writer.write_sample(0i16).map_err(map)?;
    }
    writer.finalize().map_err(map)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_unrecovered_stream_errors_interrupt_the_recording() {
        let capture = Arc::new(Mutex::new(Capture {
            writer: None,
            frames: 0,
            channels: 1,
            error: None,
            tap: None,
            tap_buf: Vec::new(),
        }));
        set_error(&capture, cpal::ErrorKind::Xrun.into());
        assert!(capture.lock().unwrap().error.is_none());
        set_error(&capture, cpal::ErrorKind::DeviceNotAvailable.into());
        assert!(capture.lock().unwrap().error.is_some());
    }

    #[test]
    fn a_failed_start_removes_only_an_empty_file() {
        let spec = WavSpec {
            channels: 1,
            sample_rate: 16_000,
            bits_per_sample: 16,
            sample_format: SampleFormat::Int,
        };
        for (frames, kept) in [(0, false), (1, true)] {
            let path = temp_wav(&format!("failed-start-{frames}"));
            let mut writer = WavWriter::create(&path, spec).unwrap();
            for _ in 0..frames {
                writer.write_sample(0i16).unwrap();
            }
            let capture = Arc::new(Mutex::new(Capture {
                writer: Some(writer),
                frames,
                channels: 1,
                error: None,
                tap: None,
                tap_buf: Vec::new(),
            }));
            discard_if_silent(&capture, &path);
            assert_eq!(path.exists(), kept);
            drop(capture);
            crate::test_support::remove_temp_file(&path);
        }
    }

    #[test]
    fn silence_fixture_is_a_valid_wav() {
        let path = temp_wav("silence");
        write_silence_fixture(&path, 16_000, 160).unwrap();
        let reader = hound::WavReader::open(&path).unwrap();
        assert_eq!(reader.spec().channels, 1);
        assert_eq!(reader.spec().sample_rate, 16_000);
        assert_eq!(reader.duration(), 160);
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn short_and_silent_recordings_are_not_uploadable() {
        let short = temp_wav("short");
        write_silence_fixture(&short, 16_000, 8_000).unwrap();
        assert!(skipped(&short).contains("Zu kurz"));
        let silent = temp_wav("silent");
        write_silence_fixture(&silent, 16_000, 32_000).unwrap();
        assert!(skipped(&silent).contains("Keine Sprache"));
        crate::test_support::remove_temp_file(&short);
        crate::test_support::remove_temp_file(&silent);
    }

    #[test]
    fn speech_is_padded_and_trimmed_when_saving_is_material() {
        let path = temp_wav("speech");
        let spec = WavSpec {
            channels: 1,
            sample_rate: 16_000,
            bits_per_sample: 16,
            sample_format: SampleFormat::Int,
        };
        let mut writer = WavWriter::create(&path, spec).unwrap();
        for frame in 0..48_000 {
            let sample = if (16_000..32_000).contains(&frame) {
                8_000i16
            } else {
                0i16
            };
            writer.write_sample(sample).unwrap();
        }
        writer.finalize().unwrap();
        let Upload::Ready(prepared) = prepare_for_upload(&path).unwrap() else {
            panic!("speech was skipped");
        };
        assert_ne!(prepared.path(), path);
        let summary = prepared.summary();
        assert_eq!(summary.duration_ms, 3_000);
        assert_eq!(summary.speech_ms, 1_500);
        assert!(summary.peak_db > -20.0 && summary.floor_db < -60.0);
        let reader = hound::WavReader::open(prepared.path()).unwrap();
        assert_eq!(reader.duration(), 24_000);
        drop(prepared);
        assert!(!path.with_extension("upload.wav").exists());
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn quiet_speech_above_noise_floor_is_not_skipped() {
        let path = temp_wav("quiet-speech");
        let spec = WavSpec {
            channels: 1,
            sample_rate: 16_000,
            bits_per_sample: 16,
            sample_format: SampleFormat::Int,
        };
        let mut writer = WavWriter::create(&path, spec).unwrap();
        // 3 seconds total: quiet -51 dB RMS speech (~92 amplitude) from 0.5s to 2.5s over -80 dB floor.
        for frame in 0..48_000 {
            let sample = if (8_000..40_000).contains(&frame) {
                if frame % 2 == 0 {
                    95i16
                } else {
                    -95i16
                }
            } else {
                3i16
            };
            writer.write_sample(sample).unwrap();
        }
        writer.finalize().unwrap();
        let Upload::Ready(prepared) = prepare_for_upload(&path).unwrap() else {
            panic!("quiet speech above noise floor should not be skipped");
        };
        let reader = hound::WavReader::open(prepared.path()).unwrap();
        assert!(reader.duration() >= 32_000);
        drop(prepared);
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn constant_low_room_noise_without_speech_is_still_skipped() {
        let path = temp_wav("constant-hum");
        let spec = WavSpec {
            channels: 1,
            sample_rate: 16_000,
            bits_per_sample: 16,
            sample_format: SampleFormat::Int,
        };
        let mut writer = WavWriter::create(&path, spec).unwrap();
        // Constant ~-50 dB hum everywhere (no speech dynamic range).
        for frame in 0..32_000 {
            let sample = if frame % 2 == 0 { 100i16 } else { -100i16 };
            writer.write_sample(sample).unwrap();
        }
        writer.finalize().unwrap();
        assert!(skipped(&path).contains("Keine Sprache"));
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn single_short_click_in_long_silence_is_still_skipped() {
        let path = temp_wav("single-click");
        let spec = WavSpec {
            channels: 1,
            sample_rate: 16_000,
            bits_per_sample: 16,
            sample_format: SampleFormat::Int,
        };
        let mut writer = WavWriter::create(&path, spec).unwrap();
        // 3 seconds silence with one 50ms click -> 50ms + 500ms padding = 550ms < 600ms.
        for frame in 0..48_000 {
            let sample = if (24_000..24_800).contains(&frame) {
                6_000i16
            } else {
                0i16
            };
            writer.write_sample(sample).unwrap();
        }
        writer.finalize().unwrap();
        assert!(skipped(&path).contains("Zu wenig Sprache"));
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn short_clear_word_in_normal_recording_is_accepted() {
        let path = temp_wav("short-word");
        let spec = WavSpec {
            channels: 1,
            sample_rate: 16_000,
            bits_per_sample: 16,
            sample_format: SampleFormat::Int,
        };
        let mut writer = WavWriter::create(&path, spec).unwrap();
        // 1.5s total with 300ms spoken word -> 300ms + 500ms padding = 800ms >= 600ms.
        for frame in 0..24_000 {
            let sample = if (9_600..14_400).contains(&frame) {
                5_000i16
            } else {
                0i16
            };
            writer.write_sample(sample).unwrap();
        }
        writer.finalize().unwrap();
        assert!(matches!(
            prepare_for_upload(&path).unwrap(),
            Upload::Ready(_)
        ));
        crate::test_support::remove_temp_file(&path);
    }

    fn skipped(path: &Path) -> String {
        match prepare_for_upload(path).unwrap() {
            Upload::Skipped { message, .. } => message,
            Upload::Ready(_) => panic!("recording was not skipped"),
        }
    }

    fn capture_into(path: &Path, channels: u16) -> Arc<Mutex<Capture>> {
        let spec = WavSpec {
            channels: 1,
            sample_rate: 16_000,
            bits_per_sample: 16,
            sample_format: SampleFormat::Int,
        };
        Arc::new(Mutex::new(Capture {
            writer: Some(WavWriter::create(path, spec).unwrap()),
            frames: 0,
            channels,
            error: None,
            tap: None,
            tap_buf: Vec::new(),
        }))
    }

    #[test]
    fn live_tap_receives_downmixed_mono_samples_and_flushes_tail_on_finish() {
        let path = temp_wav("live-tap");
        let spec = WavSpec {
            channels: 1,
            sample_rate: 16_000,
            bits_per_sample: 16,
            sample_format: SampleFormat::Int,
        };
        let (tx, rx) = std::sync::mpsc::sync_channel::<Vec<f32>>(8);
        let capture = Arc::new(Mutex::new(Capture {
            writer: Some(WavWriter::create(&path, spec).unwrap()),
            frames: 0,
            channels: 2,
            error: None,
            tap: Some(tx),
            tap_buf: Vec::with_capacity(LIVE_TAP_CHUNK_SAMPLES),
        }));
        write_i16(&capture, &[16_384, 16_384, -16_384, -16_384]);
        finish(&capture).unwrap();
        let chunks: Vec<Vec<f32>> = rx.into_iter().collect();
        assert_eq!(chunks.len(), 1);
        assert_eq!(chunks[0].len(), 2);
        assert!((chunks[0][0] - 0.5).abs() < 0.001);
        assert!((chunks[0][1] + 0.5).abs() < 0.001);
        crate::test_support::remove_temp_file(&path);
    }

    fn written(capture: &Arc<Mutex<Capture>>, path: &Path) -> Vec<i16> {
        finish(capture).unwrap();
        hound::WavReader::open(path)
            .unwrap()
            .samples::<i16>()
            .collect::<Result<_, _>>()
            .unwrap()
    }

    /// A WAV path inside a fresh directory of its own.
    fn temp_wav(name: &str) -> PathBuf {
        crate::test_support::unique_temp_dir(name).join(format!("{name}.wav"))
    }

    #[test]
    fn stereo_is_averaged_to_mono_and_a_partial_frame_is_dropped() {
        let path = temp_wav("downmix");
        let capture = capture_into(&path, 2);
        write_i16(&capture, &[100, 300, -200, -400, i16::MAX, i16::MAX, 7]);
        assert_eq!(capture.lock().unwrap().frames, 3);
        assert_eq!(written(&capture, &path), [200, -300, i16::MAX]);
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn float_samples_are_scaled_and_clipped() {
        let path = temp_wav("float");
        let capture = capture_into(&path, 1);
        write_f32(&capture, &[0.0, 0.5, 1.0, -1.0, 2.0, -2.0]);
        assert_eq!(
            written(&capture, &path),
            [0, 16_384, i16::MAX, -i16::MAX, i16::MAX, i16::MIN]
        );
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn unsigned_samples_are_centred_on_zero() {
        let path = temp_wav("unsigned");
        let capture = capture_into(&path, 1);
        write_u16(&capture, &[0, 32_768, u16::MAX]);
        assert_eq!(written(&capture, &path), [i16::MIN, 0, i16::MAX]);
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn wider_formats_keep_silence_and_full_scale() {
        let path = temp_wav("converted");
        let capture = capture_into(&path, 1);
        write_converted(&capture, &[0i32, i32::MAX, i32::MIN]);
        write_converted(&capture, &[0.0f64, 1.0, -1.0]);
        write_converted(&capture, &[u32::MAX / 2 + 1, u32::MAX, 0]);
        let samples = written(&capture, &path);
        for chunk in samples.chunks(3) {
            assert_eq!(chunk[0], 0);
            assert!(chunk[1] >= i16::MAX - 1, "{chunk:?}");
            assert!(chunk[2] <= i16::MIN + 1, "{chunk:?}");
        }
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn an_interrupted_recording_keeps_the_audio_captured_so_far() {
        let path = temp_wav("interrupted");
        let capture = capture_into(&path, 1);
        write_i16(&capture, &[1, 2, 3]);
        set_error(&capture, cpal::ErrorKind::DeviceNotAvailable.into());
        let error = finish(&capture).unwrap_err();
        assert!(error.complete);
        assert!(error.message.contains("unterbrochen"));
        let reader = hound::WavReader::open(&path).unwrap();
        assert_eq!(reader.duration(), 3);
        crate::test_support::remove_temp_file(&path);
    }

    #[test]
    fn an_interrupted_recording_without_counted_audio_is_not_complete() {
        let path = temp_wav("interrupted-empty");
        let capture = capture_into(&path, 1);
        set_error(&capture, cpal::ErrorKind::DeviceNotAvailable.into());
        assert!(!finish(&capture).unwrap_err().complete);
        crate::test_support::remove_temp_file(&path);
    }
}
