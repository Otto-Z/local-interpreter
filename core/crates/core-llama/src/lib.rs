//! In-process llama.cpp engine shared by every platform.
//!
//! This is the Rust replacement for `android/app/src/main/cpp/llama-jni.cpp` and keeps its
//! behaviour: one model + KV cache per [`LlamaModel`], reuse of the cached prompt prefix across
//! calls, greedy sampling with a light repetition penalty for translation, streaming UTF-8 safe
//! pieces, cancellation from any thread, and a process-wide foreground gate that pauses
//! background generations (assistant summaries) while live translation runs.

mod engine;
pub mod prompts;
mod template;

use std::ffi::{c_char, c_void, CStr, CString};
use std::path::Path;
use std::sync::atomic::{AtomicI32, AtomicI64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::Instant;

pub use engine::{
    ChatPrompt, GenerateOptions, GenerateParams, GenerateStats, Generation, LlamaModel,
    ModelConfig, ModelInfo, DEFAULT_MAX_DRAFT,
};
pub use template::PromptFormat;

use llama_sys as sys;

#[derive(Debug, thiserror::Error)]
pub enum LlamaError {
    #[error("model file not found: {0}")]
    ModelNotFound(String),
    #[error("failed to load model: {0}")]
    LoadFailed(String),
    #[error("failed to create llama context")]
    ContextFailed,
    #[error("prompt too long: {tokens} tokens, limit {limit}")]
    PromptTooLong { tokens: usize, limit: usize },
    #[error("empty prompt")]
    EmptyPrompt,
    #[error("tokenization failed")]
    Tokenize,
    #[error("llama_decode failed with code {0}")]
    Decode(i32),
}

pub type Result<T> = std::result::Result<T, LlamaError>;

/// ggml's backend registry is a plain vector: loading modules while another thread enumerates
/// devices (a concurrent model load) would race. Everything touching it holds this lock.
pub(crate) static REGISTRY: Mutex<()> = Mutex::new(());
static BACKEND: OnceLock<()> = OnceLock::new();

/// Initialises llama.cpp once per process.
///
/// `lib_dir` is where the dynamically loaded ggml backends live (on Android: the app's
/// `nativeLibraryDir`, so the fastest CPU variant — i8mm / dotprod / sve — is chosen for the
/// device). With `None`, the default search path (next to the executable) is used; static
/// desktop builds have their CPU backend compiled in either way.
///
/// Inside the Android app the core shares the process, and the same `libllama.so`, with the
/// app's own JNI layer. When that layer has registered the backends already, they are used as
/// they are: loading the modules again would list every device twice. The app's log callback
/// stays in place too.
pub fn init_backend(lib_dir: Option<&Path>) {
    BACKEND.get_or_init(|| {
        let _guard = REGISTRY.lock().unwrap_or_else(|e| e.into_inner());
        // Android builds load every backend as a module, so devices that are present before this
        // call were loaded by someone else in the process.
        let shared = cfg!(target_os = "android") && unsafe { sys::ggml_backend_dev_count() } > 0;
        unsafe {
            if !shared {
                sys::llama_log_set(Some(log_callback), std::ptr::null_mut());
                match lib_dir.and_then(path_to_cstring) {
                    Some(dir) => sys::ggml_backend_load_all_from_path(dir.as_ptr()),
                    None => sys::ggml_backend_load_all(),
                }
            }
            sys::llama_backend_init();
        }
        tracing::info!(
            target: "llama",
            "backend ready{}: {}",
            if shared { " (already loaded in this process)" } else { "" },
            backend_summary_locked()
        );
    });
}

/// Human-readable list of the registered compute devices, e.g. `CPU (ARMv8 i8mm)`.
pub fn backend_summary() -> String {
    let _guard = REGISTRY.lock().unwrap_or_else(|e| e.into_inner());
    backend_summary_locked()
}

fn backend_summary_locked() -> String {
    let mut parts = Vec::new();
    unsafe {
        for i in 0..sys::ggml_backend_dev_count() {
            let dev = sys::ggml_backend_dev_get(i);
            let name = cstr_or_empty(sys::ggml_backend_dev_name(dev));
            let desc = cstr_or_empty(sys::ggml_backend_dev_description(dev));
            if desc.is_empty() || desc == name {
                parts.push(name);
            } else {
                parts.push(format!("{name} ({desc})"));
            }
        }
    }
    if parts.is_empty() {
        "none".into()
    } else {
        parts.join(" + ")
    }
}

/// llama.cpp's compile/runtime feature line (shows e.g. `NEON = 1 | DOTPROD = 1 | MATMUL_INT8 = 1`).
pub fn system_info() -> String {
    unsafe { cstr_or_empty(sys::llama_print_system_info()) }
}

// ------------------------------------------------------------------------------------------
// Foreground gate
//
// A tablet has a handful of fast cores. When the assistant model generates a summary while the
// translator runs, both slow to well under half speed and subtitles stall. Background generations
// therefore pause between decode steps for as long as foreground work is in flight and resume by
// themselves afterwards (no work is lost). Foreground = any generation not marked background,
// plus an explicit, self-expiring hold the pipeline sets while a final ASR pass is pending.
// ------------------------------------------------------------------------------------------

static FOREGROUND_GENERATING: AtomicI32 = AtomicI32::new(0);
static FOREGROUND_HOLD_UNTIL_MS: AtomicI64 = AtomicI64::new(0);

fn monotonic_ms() -> i64 {
    static START: OnceLock<Instant> = OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_millis() as i64
}

/// Pauses background generations for `hold_ms` from now; `0` releases the hold immediately.
/// The hold expires by itself, so a missed release can never stall the assistant for good.
pub fn hold_foreground(hold_ms: u64) {
    let until = if hold_ms == 0 {
        0
    } else {
        monotonic_ms() + hold_ms as i64
    };
    FOREGROUND_HOLD_UNTIL_MS.store(until, Ordering::Relaxed);
}

pub(crate) fn foreground_busy() -> bool {
    FOREGROUND_GENERATING.load(Ordering::Relaxed) > 0
        || monotonic_ms() < FOREGROUND_HOLD_UNTIL_MS.load(Ordering::Relaxed)
}

pub(crate) struct ForegroundScope(bool);

impl ForegroundScope {
    pub fn enter(active: bool) -> Self {
        if active {
            FOREGROUND_GENERATING.fetch_add(1, Ordering::Relaxed);
        }
        Self(active)
    }
}

impl Drop for ForegroundScope {
    fn drop(&mut self) {
        if self.0 {
            FOREGROUND_GENERATING.fetch_sub(1, Ordering::Relaxed);
        }
    }
}

// ------------------------------------------------------------------------------------------

unsafe extern "C" fn log_callback(level: sys::ggml_log_level, text: *const c_char, _: *mut c_void) {
    if text.is_null() {
        return;
    }
    let msg = unsafe { CStr::from_ptr(text) }.to_string_lossy();
    let msg = msg.trim_end();
    if msg.is_empty() {
        return;
    }
    match level {
        sys::ggml_log_level_GGML_LOG_LEVEL_ERROR => tracing::error!(target: "llama", "{msg}"),
        sys::ggml_log_level_GGML_LOG_LEVEL_WARN => tracing::warn!(target: "llama", "{msg}"),
        _ => tracing::trace!(target: "llama", "{msg}"),
    }
}

pub(crate) fn cstr_or_empty(p: *const c_char) -> String {
    if p.is_null() {
        String::new()
    } else {
        unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
    }
}

pub(crate) fn path_to_cstring(path: &Path) -> Option<CString> {
    #[cfg(unix)]
    {
        use std::os::unix::ffi::OsStrExt;
        CString::new(path.as_os_str().as_bytes()).ok()
    }
    #[cfg(not(unix))]
    {
        CString::new(path.to_string_lossy().as_bytes()).ok()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn foreground_hold_expires_and_releases() {
        hold_foreground(60_000);
        assert!(foreground_busy());
        hold_foreground(0);
        assert!(!foreground_busy());
        {
            let _scope = ForegroundScope::enter(true);
            assert!(foreground_busy());
        }
        assert!(!foreground_busy());
        let _inactive = ForegroundScope::enter(false);
        assert!(!foreground_busy());
    }
}
