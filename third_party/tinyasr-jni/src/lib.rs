//! Zero-dependency JNI + C-ABI bridge for `tinyasr` (`Apache-2.0`).
//!
//! Exports both:
//! 1. All `tinyasr_*` and `tinylid_*` C-ABI symbols (from `tinyasr::ffi`) so macOS,
//!    Linux, and Windows can load this shared library dynamically via `dlopen` / `LoadLibrary`.
//! 2. `Java_app_opendictate_android_speech_TinyAsrNativeBridge_*` JNI entry points for
//!    Android (`arm64-v8a` / `x86_64`) and desktop JVM unit tests.

use std::cell::RefCell;
use std::ffi::{c_char, c_void};

pub use tinyasr::ffi::*;

// Minimal JNI C-ABI definitions (frozen since JDK 1.1; verified via clang _Static_assert).
type JInt = i32;
type JSize = i32;
type JLong = i64;
type JBoolean = u8;
type JClass = *mut c_void;
type JObject = *mut c_void;
type JString = JObject;
type JArray = JObject;
type JByteArray = JArray;
type JFloatArray = JArray;

type JNIEnv = *const *const *const c_void;

const SLOT_NEW_STRING_UTF: usize = 167;
const SLOT_GET_STRING_UTF_CHARS: usize = 169;
const SLOT_RELEASE_STRING_UTF_CHARS: usize = 170;
const SLOT_GET_ARRAY_LENGTH: usize = 171;
const SLOT_GET_BYTE_ARRAY_REGION: usize = 200;
const SLOT_GET_FLOAT_ARRAY_REGION: usize = 205;

type FnNewStringUTF = unsafe extern "system" fn(JNIEnv, *const c_char) -> JString;
type FnGetStringUTFChars =
    unsafe extern "system" fn(JNIEnv, JString, *mut JBoolean) -> *const c_char;
type FnReleaseStringUTFChars = unsafe extern "system" fn(JNIEnv, JString, *const c_char);
type FnGetArrayLength = unsafe extern "system" fn(JNIEnv, JArray) -> JSize;
type FnGetByteArrayRegion =
    unsafe extern "system" fn(JNIEnv, JByteArray, JSize, JSize, *mut i8);
type FnGetFloatArrayRegion =
    unsafe extern "system" fn(JNIEnv, JFloatArray, JSize, JSize, *mut f32);

thread_local! {
    static LAST_ERROR: RefCell<String> = const { RefCell::new(String::new()) };
}

fn set_last_error(msg: impl Into<String>) {
    LAST_ERROR.with(|slot| {
        *slot.borrow_mut() = msg.into();
    });
}

fn clear_last_error() {
    set_last_error(String::new());
}

unsafe fn jni_slot<F: Copy>(env: JNIEnv, slot: usize) -> F {
    let table = unsafe { *env };
    let fn_ptr = unsafe { *table.add(slot) };
    unsafe { std::mem::transmute_copy(&fn_ptr) }
}

unsafe fn jni_read_bytes(env: JNIEnv, arr: JByteArray) -> Option<Vec<u8>> {
    if arr.is_null() {
        return None;
    }
    let get_len: FnGetArrayLength = unsafe { jni_slot(env, SLOT_GET_ARRAY_LENGTH) };
    let len = unsafe { get_len(env, arr) };
    if len <= 0 {
        return Some(Vec::new());
    }
    let n = len as usize;
    let mut out = vec![0u8; n];
    let get_region: FnGetByteArrayRegion = unsafe { jni_slot(env, SLOT_GET_BYTE_ARRAY_REGION) };
    unsafe { get_region(env, arr, 0, len, out.as_mut_ptr() as *mut i8) };
    Some(out)
}

unsafe fn jni_read_floats(env: JNIEnv, arr: JFloatArray, max_len: Option<usize>) -> Vec<f32> {
    if arr.is_null() {
        return Vec::new();
    }
    let get_len: FnGetArrayLength = unsafe { jni_slot(env, SLOT_GET_ARRAY_LENGTH) };
    let total = unsafe { get_len(env, arr) };
    if total <= 0 {
        return Vec::new();
    }
    let count = max_len.unwrap_or(total as usize).min(total as usize);
    if count == 0 {
        return Vec::new();
    }
    let mut out = vec![0.0f32; count];
    let get_region: FnGetFloatArrayRegion = unsafe { jni_slot(env, SLOT_GET_FLOAT_ARRAY_REGION) };
    unsafe { get_region(env, arr, 0, count as JSize, out.as_mut_ptr()) };
    out
}

unsafe fn jni_read_string(env: JNIEnv, jstr: JString) -> String {
    if jstr.is_null() {
        return String::new();
    }
    let get_chars: FnGetStringUTFChars = unsafe { jni_slot(env, SLOT_GET_STRING_UTF_CHARS) };
    let rel_chars: FnReleaseStringUTFChars =
        unsafe { jni_slot(env, SLOT_RELEASE_STRING_UTF_CHARS) };
    let ptr = unsafe { get_chars(env, jstr, std::ptr::null_mut()) };
    if ptr.is_null() {
        return String::new();
    }
    let s = unsafe { std::ffi::CStr::from_ptr(ptr) }
        .to_string_lossy()
        .into_owned();
    unsafe { rel_chars(env, jstr, ptr) };
    s
}

/// Encodes any Rust `&str` as NUL-terminated JNI Modified UTF-8 (`NewStringUTF`-safe
/// even for interior NULs or supplementary Astral plane codepoints).
fn to_modified_utf8_cstr(input: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(input.len() + 1);
    for ch in input.chars() {
        let code = ch as u32;
        if code == 0 {
            out.extend_from_slice(&[0xC0, 0x80]);
        } else if code <= 0x7F {
            out.push(code as u8);
        } else if code <= 0x7FF {
            out.push((0xC0 | (code >> 6)) as u8);
            out.push((0x80 | (code & 0x3F)) as u8);
        } else if code <= 0xFFFF {
            out.push((0xE0 | (code >> 12)) as u8);
            out.push((0x80 | ((code >> 6) & 0x3F)) as u8);
            out.push((0x80 | (code & 0x3F)) as u8);
        } else {
            // Supplementary plane -> CESU-8 UTF-16 surrogate pair
            let u = code - 0x1_0000;
            let hi = 0xD800 + (u >> 10);
            let lo = 0xDC00 + (u & 0x3FF);
            for s in [hi, lo] {
                out.push((0xE0 | (s >> 12)) as u8);
                out.push((0x80 | ((s >> 6) & 0x3F)) as u8);
                out.push((0x80 | (s & 0x3F)) as u8);
            }
        }
    }
    out.push(0);
    out
}

unsafe fn jni_new_string(env: JNIEnv, text: &str) -> JString {
    let new_str: FnNewStringUTF = unsafe { jni_slot(env, SLOT_NEW_STRING_UTF) };
    let buf = to_modified_utf8_cstr(text);
    unsafe { new_str(env, buf.as_ptr() as *const c_char) }
}

struct NativeModelsHandle {
    models: tinyasr::Models,
    langs: Vec<String>,
}

struct NativeSessionHandle {
    // Safety: `session` borrows `models` inside `models_ptr`, which the Kotlin owner keeps alive
    // until all sessions created from it are closed.
    session: tinyasr::Session<'static>,
    committed: Vec<tinyasr::Word>,
    partial: Vec<tinyasr::Word>,
    dc_ema: f32,
    dc_init: bool,
    gain_ema: f32,
}

fn format_words(words: &[tinyasr::Word]) -> String {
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

fn condition_batch_pcm(pcm: &[f32]) -> Vec<f32> {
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

    let mut active_energy = 0.0f64;
    let mut active_samples = 0usize;
    let mut peak = 0.0f32;
    for frame in out.chunks(800) {
        let e: f64 = frame.iter().map(|&x| f64::from(x) * f64::from(x)).sum();
        let rms = ((e / (frame.len() as f64)).sqrt()) as f32;
        if rms >= 0.003 {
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
    if active_samples > 0 && peak > 1e-6 {
        let speech_rms = ((active_energy / (active_samples as f64)).sqrt()) as f32;
        let dbfs = 20.0 * speech_rms.max(1e-6).log10();
        if dbfs < -26.0 {
            let desired_db = (-20.0 - dbfs).min(18.0);
            let gain = 10.0f32.powf(desired_db / 20.0).min(8.0).min((0.98 / peak).max(1.0));
            if gain > 1.05 {
                for s in &mut out {
                    *s = (*s * gain).clamp(-0.98, 0.98);
                }
            }
        }
    }
    out
}

fn detect_optimal_threads() -> usize {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        // Count big/prime cores (>= 85% of max cpu_capacity) on heterogeneous mobile SoCs.
        let mut caps = Vec::new();
        let mut max_cap = 0u32;
        for cpu in 0..32 {
            let path = format!("/sys/devices/system/cpu/cpu{cpu}/cpu_capacity");
            let Ok(txt) = std::fs::read_to_string(path) else {
                break;
            };
            let cap = txt.trim().parse::<u32>().unwrap_or(0);
            if cap > max_cap {
                max_cap = cap;
            }
            caps.push(cap);
        }
        if max_cap > 0 {
            let big = caps.iter().filter(|&&c| c * 100 >= max_cap * 85).count();
            if big > 0 {
                return big.clamp(1, 4);
            }
        }
    }
    std::thread::available_parallelism()
        .map(|n| n.get().clamp(1, 4))
        .unwrap_or(2)
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeVersion(
    _env: JNIEnv,
    _cls: JClass,
) -> JInt {
    tinyasr::version() as JInt
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeGetLastError(
    env: JNIEnv,
    _cls: JClass,
) -> JString {
    let msg = LAST_ERROR.with(|slot| slot.borrow().clone());
    unsafe { jni_new_string(env, &msg) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeLoadModels(
    env: JNIEnv,
    _cls: JClass,
    asr_bytes: JByteArray,
    vad_bytes: JByteArray,
    para_bytes: JByteArray,
    threads: JInt,
) -> JLong {
    clear_last_error();
    let Some(asr) = (unsafe { jni_read_bytes(env, asr_bytes) }) else {
        set_last_error("ASR model byte array is null");
        return 0;
    };
    let Some(vad) = (unsafe { jni_read_bytes(env, vad_bytes) }) else {
        set_last_error("Silero VAD byte array is null");
        return 0;
    };
    let mut models = match tinyasr::Models::load(tinyasr::Files {
        asr: &asr,
        vad: &vad,
    }) {
        Ok(m) => m,
        Err(reason) => {
            set_last_error(reason);
            return 0;
        }
    };
    if let Some(para) = unsafe { jni_read_bytes(env, para_bytes) } {
        if !para.is_empty() {
            if let Err(reason) = models.set_para(Some(&para)) {
                set_last_error(reason);
                return 0;
            }
        }
    }
    let n_threads = if threads > 0 {
        (threads as usize).clamp(1, 8)
    } else {
        detect_optimal_threads()
    };
    models.set_threads(n_threads);
    let langs: Vec<String> = models.langs().into_iter().map(str::to_string).collect();
    let handle = Box::new(NativeModelsHandle { models, langs });
    Box::into_raw(handle) as JLong
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeFreeModels(
    _env: JNIEnv,
    _cls: JClass,
    handle: JLong,
) {
    if handle != 0 {
        let _ = unsafe { Box::from_raw(handle as *mut NativeModelsHandle) };
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeGetLanguages(
    env: JNIEnv,
    _cls: JClass,
    handle: JLong,
) -> JString {
    if handle == 0 {
        return unsafe { jni_new_string(env, "") };
    }
    let h = unsafe { &*(handle as *const NativeModelsHandle) };
    let joined = h.langs.join(",");
    unsafe { jni_new_string(env, &joined) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeTranscribePcm16k(
    env: JNIEnv,
    _cls: JClass,
    handle: JLong,
    lang_jstr: JString,
    pcm_arr: JFloatArray,
    context_jstr: JString,
    beam: JInt,
) -> JString {
    clear_last_error();
    if handle == 0 {
        set_last_error("Models handle is null");
        return std::ptr::null_mut();
    }
    let h = unsafe { &*(handle as *const NativeModelsHandle) };
    let lang = unsafe { jni_read_string(env, lang_jstr) };
    let context = unsafe { jni_read_string(env, context_jstr) };
    let raw_pcm = unsafe { jni_read_floats(env, pcm_arr, None) };
    let prepared = condition_batch_pcm(&raw_pcm);
    if prepared.is_empty() {
        return unsafe { jni_new_string(env, "") };
    }
    let beam_width = if beam > 0 {
        beam as usize
    } else {
        tinyasr::DEFAULT_BEAM
    };
    let mut tr = match tinyasr::Transcription::new(&h.models, &lang, beam_width) {
        Ok(t) => t,
        Err(reason) => {
            set_last_error(reason);
            return std::ptr::null_mut();
        }
    };
    if !context.trim().is_empty() {
        tr.set_context(&[(&context, 2.0)], tinyasr::DEFAULT_CONTEXT_SCORE);
    }
    let mut words = Vec::new();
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
    let text = format_words(&words);
    unsafe { jni_new_string(env, &text) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeSessionNew(
    env: JNIEnv,
    _cls: JClass,
    models_handle: JLong,
    lang_jstr: JString,
    context_jstr: JString,
    beam: JInt,
) -> JLong {
    clear_last_error();
    if models_handle == 0 {
        set_last_error("Models handle is null");
        return 0;
    }
    let h = unsafe { &*(models_handle as *const NativeModelsHandle) };
    let lang = unsafe { jni_read_string(env, lang_jstr) };
    let context = unsafe { jni_read_string(env, context_jstr) };
    let mut opts = tinyasr::Options::default();
    if beam > 0 {
        opts.beam = beam as usize;
    }
    let models_static: &'static tinyasr::Models = unsafe { std::mem::transmute(&h.models) };
    let mut session = match tinyasr::Session::new(models_static, &lang, opts) {
        Ok(s) => s,
        Err(reason) => {
            set_last_error(reason);
            return 0;
        }
    };
    if !context.trim().is_empty() {
        session.set_context(&[(&context, 2.0)], tinyasr::DEFAULT_CONTEXT_SCORE);
    }
    let sh = Box::new(NativeSessionHandle {
        session,
        committed: Vec::new(),
        partial: Vec::new(),
        dc_ema: 0.0,
        dc_init: false,
        gain_ema: 1.0,
    });
    Box::into_raw(sh) as JLong
}

fn apply_session_events(sh: &mut NativeSessionHandle, events: Vec<tinyasr::Event>) {
    for ev in events {
        match ev {
            tinyasr::Event::Commit(words) => {
                sh.committed.extend(words);
                sh.partial.clear();
            }
            tinyasr::Event::Replace(words) => {
                sh.committed = words;
                sh.partial.clear();
            }
            tinyasr::Event::Partial { mut open, tail } => {
                open.extend(tail);
                sh.partial = open;
            }
            tinyasr::Event::Eou { .. } => {}
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeSessionPush(
    env: JNIEnv,
    _cls: JClass,
    session_handle: JLong,
    pcm_arr: JFloatArray,
    length: JInt,
) -> JString {
    if session_handle == 0 || length <= 0 {
        return unsafe { jni_new_string(env, "\u{001F}\u{001F}") };
    }
    let sh = unsafe { &mut *(session_handle as *mut NativeSessionHandle) };
    let raw = unsafe { jni_read_floats(env, pcm_arr, Some(length as usize)) };
    let mut clean = Vec::with_capacity(raw.len());
    let mut energy = 0.0f64;
    let mut peak = 0.0f32;
    for s in raw {
        let x = if s.is_finite() { s } else { 0.0 };
        if !sh.dc_init {
            sh.dc_ema = x;
            sh.dc_init = true;
        } else {
            sh.dc_ema += 0.001 * (x - sh.dc_ema);
        }
        let d = (x - sh.dc_ema).clamp(-1.0, 1.0);
        energy += f64::from(d) * f64::from(d);
        let a = d.abs();
        if a > peak {
            peak = a;
        }
        clean.push(d);
    }
    if !clean.is_empty() {
        let rms = ((energy / (clean.len() as f64)).sqrt()) as f32;
        if rms >= 0.0022 && rms < 0.05 && peak > 1e-5 {
            let target_gain = (0.10 / rms).clamp(1.0, 6.5);
            // Fast attack for quiet speech onset, gentle release
            let alpha = if target_gain > sh.gain_ema { 0.35 } else { 0.10 };
            sh.gain_ema += alpha * (target_gain - sh.gain_ema);
        } else if rms >= 0.05 {
            sh.gain_ema += 0.25 * (1.0 - sh.gain_ema);
        }
        let g = sh.gain_ema.min(if peak > 1e-5 { (0.96 / peak).max(1.0) } else { 1.0 });
        if g > 1.05 {
            for sample in &mut clean {
                *sample = (*sample * g).clamp(-0.98, 0.98);
            }
        }
    }
    let events = sh.session.push(&clean);
    apply_session_events(sh, events);

    let committed = format_words(&sh.committed);
    let partial = format_words(&sh.partial);
    let mut combined = Vec::with_capacity(sh.committed.len() + sh.partial.len());
    combined.extend(sh.committed.iter().cloned());
    combined.extend(sh.partial.iter().cloned());
    let preview = format_words(&combined);
    let packed = format!("{committed}\u{001F}{partial}\u{001F}{preview}");
    unsafe { jni_new_string(env, &packed) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeSessionFinish(
    env: JNIEnv,
    _cls: JClass,
    session_handle: JLong,
) -> JString {
    if session_handle == 0 {
        return unsafe { jni_new_string(env, "") };
    }
    let sh = unsafe { &mut *(session_handle as *mut NativeSessionHandle) };
    let events = sh.session.finish();
    apply_session_events(sh, events);
    sh.partial.clear();
    let final_text = format_words(&sh.committed);
    unsafe { jni_new_string(env, &final_text) }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_opendictate_android_speech_TinyAsrNativeBridge_nativeSessionFree(
    _env: JNIEnv,
    _cls: JClass,
    session_handle: JLong,
) {
    if session_handle != 0 {
        let _ = unsafe { Box::from_raw(session_handle as *mut NativeSessionHandle) };
    }
}
