//! Minimal dynamic FFI binding to the stable ONNX Runtime C API (`OrtGetApiBase`,
//! API version 17, supported by ONNX Runtime 1.17 through 1.32+).
//!
//! Loading at runtime avoids build-time network downloads and C++ compilation
//! during `cargo build --frozen`, keeps binaries reproducible, and accepts
//! either a system-installed `libonnxruntime.so` (such as Arch's
//! `onnxruntime-cpu`) or the SHA-256-verified copy downloaded on demand.

use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};
use std::ptr;
use std::sync::Arc;

const ORT_API_VERSION: u32 = 17;

const ONNX_TENSOR_FLOAT: i32 = 1;
const ONNX_TENSOR_INT32: i32 = 6;
const ONNX_TENSOR_INT64: i32 = 7;
const ONNX_TENSOR_BOOL: i32 = 9;

const ORT_ARENA_ALLOCATOR: i32 = 1;
const ORT_MEM_TYPE_DEFAULT: i32 = 0;
const ORT_LOGGING_LEVEL_ERROR: i32 = 3;
const ORT_ENABLE_ALL: i32 = 99;

#[repr(C)]
pub struct OrtEnv {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtStatus {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtMemoryInfo {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtSession {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtValue {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtRunOptions {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtTypeInfo {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtTensorTypeAndShapeInfo {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtSessionOptions {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtCustomOpDomain {
    _private: [u8; 0],
}
#[repr(C)]
pub struct OrtAllocator {
    _private: [u8; 0],
}

type OrtStatusPtr = *mut OrtStatus;

#[repr(C)]
struct OrtApiBase {
    get_api: unsafe extern "system" fn(version: u32) -> *const OrtApi,
    get_version_string: unsafe extern "system" fn() -> *const c_char,
}

/// First 104 entries (`[0..=103]`) of `struct OrtApi` from `onnxruntime_c_api.h`
/// (frozen ABI order since ONNX Runtime 1.0). Unused slots are typed as raw
/// function pointers of identical pointer size so every used slot sits at its
/// exact C vtable offset.
#[repr(C)]
struct OrtApi {
    create_status: *const c_void,  // 0
    get_error_code: *const c_void, // 1
    get_error_message: unsafe extern "system" fn(*const OrtStatus) -> *const c_char, // 2
    create_env: unsafe extern "system" fn(i32, *const c_char, *mut *mut OrtEnv) -> OrtStatusPtr, // 3
    create_env_with_custom_logger: *const c_void, // 4
    enable_telemetry_events: *const c_void,       // 5
    disable_telemetry_events: unsafe extern "system" fn(*const OrtEnv) -> OrtStatusPtr, // 6
    create_session: unsafe extern "system" fn(
        *const OrtEnv,
        *const c_char,
        *const OrtSessionOptions,
        *mut *mut OrtSession,
    ) -> OrtStatusPtr, // 7
    create_session_from_array: *const c_void,     // 8
    run: unsafe extern "system" fn(
        *mut OrtSession,
        *const OrtRunOptions,
        *const *const c_char,
        *const *const OrtValue,
        usize,
        *const *const c_char,
        usize,
        *mut *mut OrtValue,
    ) -> OrtStatusPtr, // 9
    create_session_options: unsafe extern "system" fn(*mut *mut OrtSessionOptions) -> OrtStatusPtr, // 10
    set_optimized_model_file_path: *const c_void, // 11
    clone_session_options: *const c_void,         // 12
    set_session_execution_mode: *const c_void,    // 13
    enable_profiling: *const c_void,              // 14
    disable_profiling: *const c_void,             // 15
    enable_mem_pattern: unsafe extern "system" fn(*mut OrtSessionOptions) -> OrtStatusPtr, // 16
    disable_mem_pattern: *const c_void,           // 17
    enable_cpu_mem_arena: unsafe extern "system" fn(*mut OrtSessionOptions) -> OrtStatusPtr, // 18
    disable_cpu_mem_arena: *const c_void,         // 19
    set_session_log_id: *const c_void,            // 20
    set_session_log_verbosity_level: *const c_void, // 21
    set_session_log_severity_level: *const c_void, // 22
    set_session_graph_optimization_level:
        unsafe extern "system" fn(*mut OrtSessionOptions, i32) -> OrtStatusPtr, // 23
    set_intra_op_num_threads:
        unsafe extern "system" fn(*mut OrtSessionOptions, c_int) -> OrtStatusPtr, // 24
    set_inter_op_num_threads:
        unsafe extern "system" fn(*mut OrtSessionOptions, c_int) -> OrtStatusPtr, // 25
    create_custom_op_domain: *const c_void,       // 26
    custom_op_domain_add: *const c_void,          // 27
    add_custom_op_domain: *const c_void,          // 28
    register_custom_ops_library: *const c_void,   // 29
    session_get_input_count:
        unsafe extern "system" fn(*const OrtSession, *mut usize) -> OrtStatusPtr, // 30
    session_get_output_count:
        unsafe extern "system" fn(*const OrtSession, *mut usize) -> OrtStatusPtr, // 31
    session_get_overridable_initializer_count: *const c_void, // 32
    session_get_input_type_info:
        unsafe extern "system" fn(*const OrtSession, usize, *mut *mut OrtTypeInfo) -> OrtStatusPtr, // 33
    session_get_output_type_info: *const c_void, // 34
    session_get_overridable_initializer_type_info: *const c_void, // 35
    session_get_input_name: unsafe extern "system" fn(
        *const OrtSession,
        usize,
        *mut OrtAllocator,
        *mut *mut c_char,
    ) -> OrtStatusPtr, // 36
    session_get_output_name: unsafe extern "system" fn(
        *const OrtSession,
        usize,
        *mut OrtAllocator,
        *mut *mut c_char,
    ) -> OrtStatusPtr, // 37
    session_get_overridable_initializer_name: *const c_void, // 38
    create_run_options: *const c_void,           // 39
    run_options_set_run_log_verbosity_level: *const c_void, // 40
    run_options_set_run_log_severity_level: *const c_void, // 41
    run_options_set_run_tag: *const c_void,      // 42
    run_options_get_run_log_verbosity_level: *const c_void, // 43
    run_options_get_run_log_severity_level: *const c_void, // 44
    run_options_get_run_tag: *const c_void,      // 45
    run_options_set_terminate: *const c_void,    // 46
    run_options_unset_terminate: *const c_void,  // 47
    create_tensor_as_ort_value: *const c_void,   // 48
    create_tensor_with_data_as_ort_value: unsafe extern "system" fn(
        *const OrtMemoryInfo,
        *mut c_void,
        usize,
        *const i64,
        usize,
        i32,
        *mut *mut OrtValue,
    ) -> OrtStatusPtr, // 49
    is_tensor: *const c_void,                    // 50
    get_tensor_mutable_data:
        unsafe extern "system" fn(*mut OrtValue, *mut *mut c_void) -> OrtStatusPtr, // 51
    fill_string_tensor: *const c_void,           // 52
    get_string_tensor_data_length: *const c_void, // 53
    get_string_tensor_content: *const c_void,    // 54
    cast_type_info_to_tensor_info: unsafe extern "system" fn(
        *const OrtTypeInfo,
        *mut *const OrtTensorTypeAndShapeInfo,
    ) -> OrtStatusPtr, // 55
    get_onnx_type_from_type_info: *const c_void, // 56
    create_tensor_type_and_shape_info: *const c_void, // 57
    set_tensor_element_type: *const c_void,      // 58
    set_dimensions: *const c_void,               // 59
    get_tensor_element_type:
        unsafe extern "system" fn(*const OrtTensorTypeAndShapeInfo, *mut i32) -> OrtStatusPtr, // 60
    get_dimensions_count:
        unsafe extern "system" fn(*const OrtTensorTypeAndShapeInfo, *mut usize) -> OrtStatusPtr, // 61
    get_dimensions: unsafe extern "system" fn(
        *const OrtTensorTypeAndShapeInfo,
        *mut i64,
        usize,
    ) -> OrtStatusPtr, // 62
    get_symbolic_dimensions: *const c_void, // 63
    get_tensor_shape_element_count:
        unsafe extern "system" fn(*const OrtTensorTypeAndShapeInfo, *mut usize) -> OrtStatusPtr, // 64
    get_tensor_type_and_shape: unsafe extern "system" fn(
        *const OrtValue,
        *mut *mut OrtTensorTypeAndShapeInfo,
    ) -> OrtStatusPtr, // 65
    get_type_info: *const c_void,      // 66
    get_value_type: *const c_void,     // 67
    create_memory_info: *const c_void, // 68
    create_cpu_memory_info:
        unsafe extern "system" fn(i32, i32, *mut *mut OrtMemoryInfo) -> OrtStatusPtr, // 69
    compare_memory_info: *const c_void, // 70
    memory_info_get_name: *const c_void, // 71
    memory_info_get_id: *const c_void, // 72
    memory_info_get_mem_type: *const c_void, // 73
    memory_info_get_type: *const c_void, // 74
    allocator_alloc: *const c_void,    // 75
    allocator_free: unsafe extern "system" fn(*mut OrtAllocator, *mut c_void) -> OrtStatusPtr, // 76
    allocator_get_info: *const c_void, // 77
    get_allocator_with_default_options:
        unsafe extern "system" fn(*mut *mut OrtAllocator) -> OrtStatusPtr, // 78
    add_free_dimension_override: *const c_void, // 79
    get_value: *const c_void,          // 80
    get_value_count: *const c_void,    // 81
    create_value: *const c_void,       // 82
    create_opaque_value: *const c_void, // 83
    get_opaque_value: *const c_void,   // 84
    kernel_info_get_attribute_float: *const c_void, // 85
    kernel_info_get_attribute_int64: *const c_void, // 86
    kernel_info_get_attribute_string: *const c_void, // 87
    kernel_context_get_input_count: *const c_void, // 88
    kernel_context_get_output_count: *const c_void, // 89
    kernel_context_get_input: *const c_void, // 90
    kernel_context_get_output: *const c_void, // 91
    release_env: unsafe extern "system" fn(*mut OrtEnv), // 92
    release_status: unsafe extern "system" fn(*mut OrtStatus), // 93
    release_memory_info: unsafe extern "system" fn(*mut OrtMemoryInfo), // 94
    release_session: unsafe extern "system" fn(*mut OrtSession), // 95
    release_value: unsafe extern "system" fn(*mut OrtValue), // 96
    release_run_options: unsafe extern "system" fn(*mut OrtRunOptions), // 97
    release_type_info: unsafe extern "system" fn(*mut OrtTypeInfo), // 98
    release_tensor_type_and_shape_info: unsafe extern "system" fn(*mut OrtTensorTypeAndShapeInfo), // 99
    release_session_options: unsafe extern "system" fn(*mut OrtSessionOptions), // 100
    release_custom_op_domain: unsafe extern "system" fn(*mut OrtCustomOpDomain), // 101
}

/// System paths probed for an already-installed `libonnxruntime.so`.
pub const SYSTEM_ORT_PATHS: &[&str] = &[
    "/usr/lib/libonnxruntime.so",
    "/usr/lib/libonnxruntime.so.1",
    "/usr/lib/x86_64-linux-gnu/libonnxruntime.so",
    "/usr/lib/x86_64-linux-gnu/libonnxruntime.so.1",
    "/usr/lib/aarch64-linux-gnu/libonnxruntime.so",
    "/usr/lib/aarch64-linux-gnu/libonnxruntime.so.1",
    "/usr/local/lib/libonnxruntime.so",
    "/usr/local/lib/libonnxruntime.so.1",
];

/// Requested ONNX Runtime execution provider policy (`OPENDICTATE_ORT_EP`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExecutionProviderPreference {
    Auto,
    Cpu,
    Cuda,
    Rocm,
    MiGraphX,
    OpenVino,
    CoreMl,
}

impl ExecutionProviderPreference {
    pub fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "cpu" => Self::Cpu,
            "cuda" => Self::Cuda,
            "rocm" => Self::Rocm,
            "migraphx" => Self::MiGraphX,
            "openvino" => Self::OpenVino,
            "coreml" => Self::CoreMl,
            _ => Self::Auto,
        }
    }

    pub fn from_env() -> Self {
        std::env::var("OPENDICTATE_ORT_EP")
            .map(|v| Self::parse(&v))
            .unwrap_or(Self::Auto)
    }
}

/// Execution provider actually attached to an ONNX Runtime session.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ActiveProvider {
    Cpu,
    Cuda,
    Rocm,
    MiGraphX,
    OpenVino,
    CoreMl,
}

impl ActiveProvider {
    #[allow(dead_code)]
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Cpu => "cpu",
            Self::Cuda => "cuda",
            Self::Rocm => "rocm",
            Self::MiGraphX => "migraphx",
            Self::OpenVino => "openvino",
            Self::CoreMl => "coreml",
        }
    }
}

/// Computes intra-op inference thread count for heavy encoder workloads.
///
/// Honors `OPENDICTATE_ORT_THREADS` (clamped to `1..=16`); otherwise picks half
/// of available logical cores clamped to `2..=8` so INT8 matrix multiplies avoid
/// hyperthreading contention.
pub fn optimal_infer_threads() -> usize {
    if let Ok(raw) = std::env::var("OPENDICTATE_ORT_THREADS") {
        if let Ok(parsed) = raw.trim().parse::<usize>() {
            return clamp_infer_threads(parsed);
        }
    }
    let logical = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(4);
    default_infer_threads_for_logical_cores(logical)
}

pub fn clamp_infer_threads(threads: usize) -> usize {
    threads.clamp(1, 16)
}

pub fn default_infer_threads_for_logical_cores(logical: usize) -> usize {
    (logical / 2).clamp(2, 8)
}

pub fn find_system_ort() -> Option<PathBuf> {
    SYSTEM_ORT_PATHS
        .iter()
        .map(PathBuf::from)
        .find(|p| p.is_file())
}

struct Inner {
    _handle: *mut c_void,
    api: *const OrtApi,
    env: *mut OrtEnv,
    mem_info: *mut OrtMemoryInfo,
}

// SAFETY: `OrtEnv`, `OrtMemoryInfo` and `OrtApi` are documented thread-safe
// singletons in ONNX Runtime, and `_handle` is never closed while `Inner` lives.
unsafe impl Send for Inner {}
unsafe impl Sync for Inner {}

impl Drop for Inner {
    fn drop(&mut self) {
        // SAFETY: pointers were created by `self.api` and live until `Inner` drops;
        // we intentionally keep `_handle` loaded (`dlclose` on C++ runtimes with
        // thread-local destructors can race at process exit).
        unsafe {
            ((*self.api).release_memory_info)(self.mem_info);
            ((*self.api).release_env)(self.env);
        }
    }
}

#[derive(Clone)]
pub struct Runtime {
    inner: Arc<Inner>,
}

impl Runtime {
    pub fn open(library_path: &Path) -> Result<Self, String> {
        let c_path = CString::new(library_path.as_os_str().as_bytes())
            .map_err(|_| crate::tr!("Ungültiger Laufzeitpfad.", "Invalid runtime path."))?;
        // SAFETY: `c_path` is a valid NUL-terminated path; `RTLD_NOW | RTLD_LOCAL`
        // resolves all symbols immediately without polluting global symbols.
        let handle = unsafe { libc::dlopen(c_path.as_ptr(), libc::RTLD_NOW | libc::RTLD_LOCAL) };
        if handle.is_null() {
            return Err(crate::tr!(
                "ONNX Runtime konnte nicht geladen werden ({}).",
                "ONNX Runtime could not be loaded ({}).",
                library_path.display()
            ));
        }
        let sym_name = c"OrtGetApiBase";
        // SAFETY: `handle` is non-null from `dlopen` above and `sym_name` is a C literal.
        let sym = unsafe { libc::dlsym(handle, sym_name.as_ptr()) };
        if sym.is_null() {
            return Err(crate::tr!(
                "Ungültige ONNX-Runtime-Bibliothek.",
                "Invalid ONNX Runtime library."
            ));
        }
        // SAFETY: `OrtGetApiBase` has signature `extern "system" fn() -> *const OrtApiBase`.
        let get_base: unsafe extern "system" fn() -> *const OrtApiBase =
            unsafe { std::mem::transmute(sym) };
        let base = unsafe { get_base() };
        if base.is_null() {
            return Err(crate::tr!(
                "ONNX Runtime meldete keine API-Basis.",
                "ONNX Runtime returned no API base."
            ));
        }
        // SAFETY: `base` is non-null and static for the lifetime of the shared library.
        let api = unsafe { ((*base).get_api)(ORT_API_VERSION) };
        if api.is_null() {
            return Err(crate::tr!(
                "Installierte ONNX Runtime ist zu alt (mindestens 1.17 nötig).",
                "Installed ONNX Runtime is too old (at least 1.17 required)."
            ));
        }

        let log_id = c"opendictate";
        let mut env = ptr::null_mut();
        // SAFETY: `api` is valid; `env` receives the new environment on null status.
        check_status(api, unsafe {
            ((*api).create_env)(ORT_LOGGING_LEVEL_ERROR, log_id.as_ptr(), &mut env)
        })?;
        // Best-effort: explicitly disable telemetry events.
        let telem_status = unsafe { ((*api).disable_telemetry_events)(env) };
        if !telem_status.is_null() {
            unsafe { ((*api).release_status)(telem_status) };
        }

        let mut mem_info = ptr::null_mut();
        // SAFETY: `mem_info` receives CPU allocator metadata on null status.
        if let Err(err) = check_status(api, unsafe {
            ((*api).create_cpu_memory_info)(
                ORT_ARENA_ALLOCATOR,
                ORT_MEM_TYPE_DEFAULT,
                &mut mem_info,
            )
        }) {
            unsafe { ((*api).release_env)(env) };
            return Err(err);
        }

        Ok(Self {
            inner: Arc::new(Inner {
                _handle: handle,
                api,
                env,
                mem_info,
            }),
        })
    }

    #[allow(dead_code)]
    pub fn load_session(&self, model_path: &Path, threads: usize) -> Result<Session, String> {
        self.load_session_with_ep(model_path, threads, ExecutionProviderPreference::from_env())
    }

    pub fn load_session_with_ep(
        &self,
        model_path: &Path,
        threads: usize,
        preference: ExecutionProviderPreference,
    ) -> Result<Session, String> {
        let api = self.inner.api;
        let c_path = CString::new(model_path.as_os_str().as_bytes())
            .map_err(|_| crate::tr!("Ungültiger Modellpfad.", "Invalid model path."))?;

        let candidates = candidate_providers(preference);
        let mut session = ptr::null_mut();
        let mut active_provider = ActiveProvider::Cpu;
        let mut last_err: Option<String> = None;

        for candidate in candidates {
            let mut opts = ptr::null_mut();
            // SAFETY: `opts` receives session options on null status.
            check_status(api, unsafe { ((*api).create_session_options)(&mut opts) })?;
            let setup_res = configure_base_session_options(api, opts, threads);
            if let Err(err) = setup_res {
                unsafe { ((*api).release_session_options)(opts) };
                return Err(err);
            }
            if candidate != ActiveProvider::Cpu
                && !try_append_execution_provider(self.inner._handle, api, opts, candidate)
            {
                unsafe { ((*api).release_session_options)(opts) };
                continue;
            }
            let mut created = ptr::null_mut();
            // SAFETY: `env`, `c_path` and `opts` are valid; `opts` can be released after `create_session`.
            let status = unsafe {
                ((*api).create_session)(self.inner.env, c_path.as_ptr(), opts, &mut created)
            };
            unsafe { ((*api).release_session_options)(opts) };
            match check_status(api, status) {
                Ok(()) => {
                    session = created;
                    active_provider = candidate;
                    break;
                }
                Err(err) => {
                    last_err = Some(err);
                    // Fall through to the next candidate (ending with CPU).
                }
            }
        }
        if session.is_null() {
            return Err(last_err.unwrap_or_else(|| {
                "ONNX Runtime: could not create inference session".to_string()
            }));
        }

        let mut allocator = ptr::null_mut();
        if let Err(err) = check_status(api, unsafe {
            ((*api).get_allocator_with_default_options)(&mut allocator)
        }) {
            unsafe { ((*api).release_session)(session) };
            return Err(err);
        }

        let result = (|| {
            let mut in_count = 0usize;
            check_status(api, unsafe {
                ((*api).session_get_input_count)(session, &mut in_count)
            })?;
            let mut inputs = Vec::with_capacity(in_count);
            for idx in 0..in_count {
                let name = session_io_name(api, session, allocator, idx, true)?;
                let shape = session_input_shape(api, session, idx)?;
                inputs.push((name, shape));
            }
            let mut out_count = 0usize;
            check_status(api, unsafe {
                ((*api).session_get_output_count)(session, &mut out_count)
            })?;
            let mut outputs = Vec::with_capacity(out_count);
            for idx in 0..out_count {
                outputs.push(session_io_name(api, session, allocator, idx, false)?);
            }
            Ok((inputs, outputs))
        })();

        match result {
            Ok((inputs, outputs)) => Ok(Session {
                rt: self.clone(),
                ptr: session,
                inputs,
                outputs,
                provider: active_provider,
            }),
            Err(err) => {
                unsafe { ((*api).release_session)(session) };
                Err(err)
            }
        }
    }
}

fn configure_base_session_options(
    api: *const OrtApi,
    opts: *mut OrtSessionOptions,
    threads: usize,
) -> Result<(), String> {
    check_status(api, unsafe {
        ((*api).set_session_graph_optimization_level)(opts, ORT_ENABLE_ALL)
    })?;
    // Best-effort memory arena & pattern planning cut per-call allocations.
    let mem_pat = unsafe { ((*api).enable_mem_pattern)(opts) };
    if !mem_pat.is_null() {
        unsafe { ((*api).release_status)(mem_pat) };
    }
    let arena = unsafe { ((*api).enable_cpu_mem_arena)(opts) };
    if !arena.is_null() {
        unsafe { ((*api).release_status)(arena) };
    }
    check_status(api, unsafe {
        ((*api).set_intra_op_num_threads)(opts, clamp_infer_threads(threads) as c_int)
    })?;
    check_status(api, unsafe { ((*api).set_inter_op_num_threads)(opts, 1) })
}

fn candidate_providers(preference: ExecutionProviderPreference) -> Vec<ActiveProvider> {
    match preference {
        ExecutionProviderPreference::Cpu => vec![ActiveProvider::Cpu],
        ExecutionProviderPreference::Cuda => vec![ActiveProvider::Cuda, ActiveProvider::Cpu],
        ExecutionProviderPreference::Rocm => vec![ActiveProvider::Rocm, ActiveProvider::Cpu],
        ExecutionProviderPreference::MiGraphX => {
            vec![ActiveProvider::MiGraphX, ActiveProvider::Cpu]
        }
        ExecutionProviderPreference::OpenVino => {
            vec![ActiveProvider::OpenVino, ActiveProvider::Cpu]
        }
        ExecutionProviderPreference::CoreMl => vec![ActiveProvider::CoreMl, ActiveProvider::Cpu],
        ExecutionProviderPreference::Auto => {
            if cfg!(target_os = "macos") {
                vec![ActiveProvider::CoreMl, ActiveProvider::Cpu]
            } else {
                vec![
                    ActiveProvider::Cuda,
                    ActiveProvider::Rocm,
                    ActiveProvider::MiGraphX,
                    ActiveProvider::OpenVino,
                    ActiveProvider::Cpu,
                ]
            }
        }
    }
}

/// Probes optional hardware Execution Provider symbols in the loaded
/// `libonnxruntime` shared library via `dlsym`. Returns `false` cleanly on
/// CPU-only builds or when the accelerator cannot initialize.
fn try_append_execution_provider(
    handle: *mut c_void,
    api: *const OrtApi,
    opts: *mut OrtSessionOptions,
    provider: ActiveProvider,
) -> bool {
    let status = match provider {
        ActiveProvider::Cpu => return true,
        ActiveProvider::Cuda => {
            let sym = unsafe {
                libc::dlsym(
                    handle,
                    c"OrtSessionOptionsAppendExecutionProvider_CUDA".as_ptr(),
                )
            };
            if sym.is_null() {
                return false;
            }
            // SAFETY: stable C export `OrtStatus* (*)(OrtSessionOptions*, int device_id)`.
            let append: unsafe extern "C" fn(*mut OrtSessionOptions, c_int) -> OrtStatusPtr =
                unsafe { std::mem::transmute(sym) };
            unsafe { append(opts, 0) }
        }
        ActiveProvider::Rocm => {
            let sym = unsafe {
                libc::dlsym(
                    handle,
                    c"OrtSessionOptionsAppendExecutionProvider_ROCM".as_ptr(),
                )
            };
            if sym.is_null() {
                return false;
            }
            let append: unsafe extern "C" fn(*mut OrtSessionOptions, c_int) -> OrtStatusPtr =
                unsafe { std::mem::transmute(sym) };
            unsafe { append(opts, 0) }
        }
        ActiveProvider::MiGraphX => {
            let sym = unsafe {
                libc::dlsym(
                    handle,
                    c"OrtSessionOptionsAppendExecutionProvider_MIGraphX".as_ptr(),
                )
            };
            if sym.is_null() {
                return false;
            }
            let append: unsafe extern "C" fn(*mut OrtSessionOptions, c_int) -> OrtStatusPtr =
                unsafe { std::mem::transmute(sym) };
            unsafe { append(opts, 0) }
        }
        ActiveProvider::OpenVino => {
            let sym = unsafe {
                libc::dlsym(
                    handle,
                    c"OrtSessionOptionsAppendExecutionProvider_OpenVINO".as_ptr(),
                )
            };
            if sym.is_null() {
                return false;
            }
            // SAFETY: `OrtStatus* (*)(OrtSessionOptions*, const char* device_type)`.
            let append: unsafe extern "C" fn(
                *mut OrtSessionOptions,
                *const c_char,
            ) -> OrtStatusPtr = unsafe { std::mem::transmute(sym) };
            unsafe { append(opts, c"".as_ptr()) }
        }
        ActiveProvider::CoreMl => {
            let sym = unsafe {
                libc::dlsym(
                    handle,
                    c"OrtSessionOptionsAppendExecutionProvider_CoreML".as_ptr(),
                )
            };
            if sym.is_null() {
                return false;
            }
            // SAFETY: `OrtStatus* (*)(OrtSessionOptions*, uint32_t coreml_flags)`.
            let append: unsafe extern "C" fn(*mut OrtSessionOptions, u32) -> OrtStatusPtr =
                unsafe { std::mem::transmute(sym) };
            unsafe { append(opts, 0) }
        }
    };
    if status.is_null() {
        return true;
    }
    unsafe { ((*api).release_status)(status) };
    false
}

fn check_status(api: *const OrtApi, status: OrtStatusPtr) -> Result<(), String> {
    if status.is_null() {
        return Ok(());
    }
    // SAFETY: `status` is non-null from an ORT C API call; `get_error_message`
    // returns a valid C string owned by `status` until `release_status`.
    let message = unsafe {
        let raw = ((*api).get_error_message)(status);
        let text = if raw.is_null() {
            "unknown ORT error".to_string()
        } else {
            CStr::from_ptr(raw).to_string_lossy().into_owned()
        };
        ((*api).release_status)(status);
        text
    };
    Err(format!("ONNX Runtime: {message}"))
}

fn session_io_name(
    api: *const OrtApi,
    session: *const OrtSession,
    allocator: *mut OrtAllocator,
    index: usize,
    is_input: bool,
) -> Result<CString, String> {
    let mut name_ptr: *mut c_char = ptr::null_mut();
    // SAFETY: `session` and `allocator` are valid; `name_ptr` is freed via `allocator_free`.
    let status = unsafe {
        if is_input {
            ((*api).session_get_input_name)(session, index, allocator, &mut name_ptr)
        } else {
            ((*api).session_get_output_name)(session, index, allocator, &mut name_ptr)
        }
    };
    check_status(api, status)?;
    // SAFETY: `name_ptr` is a valid NUL-terminated string allocated by `allocator`.
    let owned = unsafe { CStr::from_ptr(name_ptr).to_owned() };
    let free_status = unsafe { ((*api).allocator_free)(allocator, name_ptr.cast()) };
    let _ = check_status(api, free_status);
    Ok(owned)
}

fn session_input_shape(
    api: *const OrtApi,
    session: *const OrtSession,
    index: usize,
) -> Result<Vec<i64>, String> {
    let mut type_info = ptr::null_mut();
    // SAFETY: `session` is valid; `type_info` is released before returning.
    check_status(api, unsafe {
        ((*api).session_get_input_type_info)(session, index, &mut type_info)
    })?;
    let res = (|| {
        let mut tensor_info = ptr::null();
        check_status(api, unsafe {
            ((*api).cast_type_info_to_tensor_info)(type_info, &mut tensor_info)
        })?;
        if tensor_info.is_null() {
            return Ok(Vec::new());
        }
        let mut dim_count = 0usize;
        check_status(api, unsafe {
            ((*api).get_dimensions_count)(tensor_info, &mut dim_count)
        })?;
        let mut dims = vec![0i64; dim_count];
        if dim_count > 0 {
            check_status(api, unsafe {
                ((*api).get_dimensions)(tensor_info, dims.as_mut_ptr(), dim_count)
            })?;
        }
        Ok(dims)
    })();
    unsafe { ((*api).release_type_info)(type_info) };
    res
}

pub struct Session {
    rt: Runtime,
    ptr: *mut OrtSession,
    inputs: Vec<(CString, Vec<i64>)>,
    outputs: Vec<CString>,
    #[allow(dead_code)]
    provider: ActiveProvider,
}

// SAFETY: `OrtSession::Run` is thread-safe for concurrent/sequential calls; we
// also guard warm models behind our single-threaded worker loop.
unsafe impl Send for Session {}

impl Drop for Session {
    fn drop(&mut self) {
        // SAFETY: `self.ptr` was created by `self.rt.inner.api` and is owned solely by `Session`.
        unsafe { ((*self.rt.inner.api).release_session)(self.ptr) };
    }
}

pub enum InputData<'a> {
    F32(&'a [f32]),
    I64(&'a [i64]),
    I32(&'a [i32]),
    Bool(&'a [bool]),
}

pub enum OutputTensor {
    F32 { shape: Vec<usize>, data: Vec<f32> },
    I64 { data: Vec<i64> },
}

impl OutputTensor {
    pub fn as_f32(&self) -> Result<(&[usize], &[f32]), String> {
        match self {
            Self::F32 { shape, data } => Ok((shape, data)),
            _ => Err("ONNX Runtime: unexpected non-float output tensor".to_string()),
        }
    }

    pub fn as_i64(&self) -> Result<&[i64], String> {
        match self {
            Self::I64 { data } => Ok(data),
            _ => Err("ONNX Runtime: unexpected non-int64 output tensor".to_string()),
        }
    }
}

struct OrtValueGuard {
    api: *const OrtApi,
    ptr: *mut OrtValue,
}

impl Drop for OrtValueGuard {
    fn drop(&mut self) {
        if !self.ptr.is_null() {
            // SAFETY: `self.ptr` is an owned `OrtValue` created by `self.api`.
            unsafe { ((*self.api).release_value)(self.ptr) };
        }
    }
}

impl Session {
    #[allow(dead_code)]
    pub fn provider(&self) -> ActiveProvider {
        self.provider
    }

    pub fn input_names(&self) -> impl Iterator<Item = &str> {
        self.inputs.iter().filter_map(|(n, _)| n.to_str().ok())
    }

    pub fn input_shape(&self, name: &str) -> Option<&[i64]> {
        self.inputs
            .iter()
            .find(|(n, _)| n.to_str() == Ok(name))
            .map(|(_, s)| s.as_slice())
    }

    pub fn run(
        &mut self,
        inputs: &[(&str, &[i64], InputData<'_>)],
        output_names: Option<&[&str]>,
    ) -> Result<Vec<OutputTensor>, String> {
        const MAX_SESSION_OUTPUTS: usize = 32;
        let api = self.rt.inner.api;
        // Zero-sized tensors (such as `1x1x0x384` initial SSRU cache) need a
        // valid non-null aligned pointer even when `byte_len == 0`; declared
        // before `in_guards` so it strictly outlives every `OrtValueGuard`.
        let mut dummy_scalar = 0u64;
        let mut c_in_names = Vec::with_capacity(inputs.len());
        let mut in_guards = Vec::with_capacity(inputs.len());

        for (name, shape, data) in inputs {
            let c_name = self
                .inputs
                .iter()
                .find(|(n, _)| n.to_str() == Ok(*name))
                .map(|(n, _)| n.as_ptr())
                .ok_or_else(|| format!("ONNX Runtime: unknown input {name}"))?;
            c_in_names.push(c_name);

            let expected_elems: usize = shape
                .iter()
                .map(|&d| usize::try_from(d).unwrap_or(0))
                .product();
            let (elem_type, raw_ptr, byte_len, actual_elems) = match data {
                InputData::F32(s) => (
                    ONNX_TENSOR_FLOAT,
                    if s.is_empty() {
                        (&mut dummy_scalar as *mut u64).cast::<c_void>()
                    } else {
                        s.as_ptr() as *mut c_void
                    },
                    std::mem::size_of_val(*s),
                    s.len(),
                ),
                InputData::I64(s) => (
                    ONNX_TENSOR_INT64,
                    if s.is_empty() {
                        (&mut dummy_scalar as *mut u64).cast::<c_void>()
                    } else {
                        s.as_ptr() as *mut c_void
                    },
                    std::mem::size_of_val(*s),
                    s.len(),
                ),
                InputData::I32(s) => (
                    ONNX_TENSOR_INT32,
                    if s.is_empty() {
                        (&mut dummy_scalar as *mut u64).cast::<c_void>()
                    } else {
                        s.as_ptr() as *mut c_void
                    },
                    std::mem::size_of_val(*s),
                    s.len(),
                ),
                InputData::Bool(s) => (
                    ONNX_TENSOR_BOOL,
                    if s.is_empty() {
                        (&mut dummy_scalar as *mut u64).cast::<c_void>()
                    } else {
                        s.as_ptr() as *mut c_void
                    },
                    std::mem::size_of_val(*s),
                    s.len(),
                ),
            };
            if expected_elems != actual_elems {
                return Err(format!(
                    "ONNX Runtime: input {name} shape expects {expected_elems} elements, got {actual_elems}"
                ));
            }
            let mut val = ptr::null_mut();
            // SAFETY: `inputs` borrows and `dummy_scalar` outlive `in_guards` and `Run` below.
            check_status(api, unsafe {
                ((*api).create_tensor_with_data_as_ort_value)(
                    self.rt.inner.mem_info,
                    raw_ptr,
                    byte_len,
                    shape.as_ptr(),
                    shape.len(),
                    elem_type,
                    &mut val,
                )
            })?;
            in_guards.push(OrtValueGuard { api, ptr: val });
        }

        let in_ptrs: Vec<*const OrtValue> = in_guards.iter().map(|g| g.ptr.cast_const()).collect();
        let c_out_names: Vec<*const c_char> = match output_names {
            Some(names) => {
                let mut selected = Vec::with_capacity(names.len());
                for name in names {
                    let ptr = self
                        .outputs
                        .iter()
                        .find(|n| n.to_str() == Ok(*name))
                        .map(|n| n.as_ptr())
                        .ok_or_else(|| format!("ONNX Runtime: unknown output {name}"))?;
                    selected.push(ptr);
                }
                selected
            }
            None => self.outputs.iter().map(|n| n.as_ptr()).collect(),
        };

        let out_count = c_out_names.len();
        if in_ptrs.is_empty() || out_count == 0 || out_count > MAX_SESSION_OUTPUTS {
            return Err("ONNX Runtime: invalid session input/output count".to_string());
        }

        let mut out_ptrs = [ptr::null_mut::<OrtValue>(); MAX_SESSION_OUTPUTS];
        // SAFETY: non-empty input/output slices match their counts and stay alive across `run`.
        let status = unsafe {
            ((*api).run)(
                self.ptr,
                ptr::null(),
                c_in_names.as_ptr(),
                in_ptrs.as_ptr(),
                in_ptrs.len(),
                c_out_names.as_ptr(),
                out_count,
                out_ptrs.as_mut_ptr(),
            )
        };
        let mut out_guards = Vec::with_capacity(out_count);
        for &ptr in &out_ptrs[..out_count] {
            out_guards.push(OrtValueGuard { api, ptr });
        }
        check_status(api, status)?;

        let mut results = Vec::with_capacity(out_guards.len());
        for guard in &out_guards {
            if guard.ptr.is_null() {
                return Err("ONNX Runtime: null output tensor".to_string());
            }
            results.push(extract_output(api, guard.ptr)?);
        }
        Ok(results)
    }
}

fn extract_output(api: *const OrtApi, value: *mut OrtValue) -> Result<OutputTensor, String> {
    let mut info = ptr::null_mut();
    // SAFETY: `value` is a valid output tensor from `Run`; `info` is released before returning.
    check_status(api, unsafe {
        ((*api).get_tensor_type_and_shape)(value, &mut info)
    })?;
    let res = (|| {
        let mut elem_type = 0i32;
        check_status(api, unsafe {
            ((*api).get_tensor_element_type)(info, &mut elem_type)
        })?;
        let mut dim_count = 0usize;
        check_status(api, unsafe {
            ((*api).get_dimensions_count)(info, &mut dim_count)
        })?;
        let mut raw_dims = vec![0i64; dim_count];
        if dim_count > 0 {
            check_status(api, unsafe {
                ((*api).get_dimensions)(info, raw_dims.as_mut_ptr(), dim_count)
            })?;
        }
        let shape: Vec<usize> = raw_dims
            .iter()
            .map(|&d| usize::try_from(d).unwrap_or(0))
            .collect();
        let mut count = 0usize;
        check_status(api, unsafe {
            ((*api).get_tensor_shape_element_count)(info, &mut count)
        })?;
        let mut data_ptr = ptr::null_mut();
        check_status(api, unsafe {
            ((*api).get_tensor_mutable_data)(value, &mut data_ptr)
        })?;

        match elem_type {
            ONNX_TENSOR_FLOAT => {
                // SAFETY: `data_ptr` holds `count` `f32` values when `count > 0`.
                let slice = if count == 0 {
                    &[]
                } else {
                    unsafe { std::slice::from_raw_parts(data_ptr.cast::<f32>(), count) }
                };
                Ok(OutputTensor::F32 {
                    shape,
                    data: slice.to_vec(),
                })
            }
            ONNX_TENSOR_INT64 => {
                // SAFETY: `data_ptr` holds `count` `i64` values when `count > 0`.
                let slice = if count == 0 {
                    &[]
                } else {
                    unsafe { std::slice::from_raw_parts(data_ptr.cast::<i64>(), count) }
                };
                Ok(OutputTensor::I64 {
                    data: slice.to_vec(),
                })
            }
            other => Err(format!(
                "ONNX Runtime: unsupported output element type {other}"
            )),
        }
    })();
    unsafe { ((*api).release_tensor_type_and_shape_info)(info) };
    res
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn execution_provider_preference_parses_known_values_and_defaults_to_auto() {
        assert_eq!(
            ExecutionProviderPreference::parse("cpu"),
            ExecutionProviderPreference::Cpu
        );
        assert_eq!(
            ExecutionProviderPreference::parse("CUDA"),
            ExecutionProviderPreference::Cuda
        );
        assert_eq!(
            ExecutionProviderPreference::parse(" rocm "),
            ExecutionProviderPreference::Rocm
        );
        assert_eq!(
            ExecutionProviderPreference::parse("migraphx"),
            ExecutionProviderPreference::MiGraphX
        );
        assert_eq!(
            ExecutionProviderPreference::parse("openvino"),
            ExecutionProviderPreference::OpenVino
        );
        assert_eq!(
            ExecutionProviderPreference::parse("coreml"),
            ExecutionProviderPreference::CoreMl
        );
        assert_eq!(
            ExecutionProviderPreference::parse("auto"),
            ExecutionProviderPreference::Auto
        );
        assert_eq!(
            ExecutionProviderPreference::parse("unknown"),
            ExecutionProviderPreference::Auto
        );
    }

    #[test]
    fn candidate_providers_always_end_with_cpu_fallback() {
        for pref in [
            ExecutionProviderPreference::Auto,
            ExecutionProviderPreference::Cpu,
            ExecutionProviderPreference::Cuda,
            ExecutionProviderPreference::Rocm,
            ExecutionProviderPreference::MiGraphX,
            ExecutionProviderPreference::OpenVino,
            ExecutionProviderPreference::CoreMl,
        ] {
            let list = candidate_providers(pref);
            assert_eq!(list.last().copied(), Some(ActiveProvider::Cpu));
        }
    }

    #[test]
    fn infer_thread_heuristics_stay_within_safe_bounds() {
        assert_eq!(default_infer_threads_for_logical_cores(1), 2);
        assert_eq!(default_infer_threads_for_logical_cores(4), 2);
        assert_eq!(default_infer_threads_for_logical_cores(8), 4);
        assert_eq!(default_infer_threads_for_logical_cores(16), 8);
        assert_eq!(default_infer_threads_for_logical_cores(64), 8);
        assert_eq!(clamp_infer_threads(0), 1);
        assert_eq!(clamp_infer_threads(32), 16);
    }
}
