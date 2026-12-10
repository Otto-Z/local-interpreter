//! Speech side of the Rust core: SenseVoice recognition, streaming (zipformer transducer)
//! recognition, Silero voice activity detection and CAM++ speaker embeddings, all through the
//! sherpa-onnx C API.
//!
//! The library is opened at runtime (`dlopen`) instead of being linked, so:
//! * the same Rust code uses the `libsherpa-onnx-c-api.so` that the Android app already ships
//!   (`android/vendor/sherpa`, v2.0.1) and, later, the macOS build's dylib;
//! * the workspace builds and tests on machines without sherpa-onnx; tests that need it look for
//!   `SHERPA_ONNX_LIB` and skip otherwise.
//!
//! The bindings in [`sys`] are generated from the v2.0.1 header by `scripts/gen_sherpa_bindings.sh`;
//! the libraries must come from the same release because the config structs are passed by layout,
//! so [`Sherpa::load`] refuses any other version.

use std::ffi::{CStr, CString, OsString};
use std::path::{Path, PathBuf};
use std::sync::Arc;

mod sense_voice;
mod speaker;
mod streaming;
mod vad;
mod wav;

#[allow(
    non_upper_case_globals,
    non_camel_case_types,
    non_snake_case,
    dead_code,
    clippy::all
)]
pub mod sys;

pub use sense_voice::{AsrResult, SenseVoice, SenseVoiceConfig};
pub use speaker::{cosine_similarity, SpeakerEmbedder, SpeakerEmbedderConfig};
pub use streaming::{AsrStream, StreamingAsr, StreamingAsrConfig, StreamingResult};
pub use vad::{SpeechSegment, Vad, VadConfig};
pub use wav::read_wav;

/// sherpa-onnx release the bindings were generated from.
pub const SHERPA_ONNX_VERSION: &str = "2.0.1";

/// Sample rate every model here expects.
pub const SAMPLE_RATE: i32 = 16_000;

#[derive(Debug, thiserror::Error)]
pub enum AsrError {
    #[error("could not load sherpa-onnx from {path}: {source}")]
    Load {
        path: String,
        #[source]
        source: libloading::Error,
    },
    #[error(
        "{path} is sherpa-onnx {found}, but the bindings are for {}; use the matching release",
        SHERPA_ONNX_VERSION
    )]
    VersionMismatch { path: String, found: String },
    #[error("model file not found: {0}")]
    ModelNotFound(PathBuf),
    #[error("sherpa-onnx rejected the {0} configuration (see its log output for the reason)")]
    CreateFailed(&'static str),
    #[error("path or string contains a NUL byte: {0}")]
    InvalidString(String),
    #[error("audio is too long for one call ({0} samples)")]
    TooLong(usize),
}

pub type Result<T> = std::result::Result<T, AsrError>;

#[cfg(target_os = "macos")]
const LIB_NAME: &str = "libsherpa-onnx-c-api.dylib";
#[cfg(target_os = "macos")]
const ORT_NAME: &str = "libonnxruntime.dylib";
#[cfg(target_os = "windows")]
const LIB_NAME: &str = "sherpa-onnx-c-api.dll";
#[cfg(target_os = "windows")]
const ORT_NAME: &str = "onnxruntime.dll";
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
const LIB_NAME: &str = "libsherpa-onnx-c-api.so";
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
const ORT_NAME: &str = "libonnxruntime.so";

/// The loaded sherpa-onnx library. Share it with `Arc`; every engine keeps it alive.
pub struct Sherpa {
    api: sys::SherpaOnnxApi,
    // Loaded first so the C API's DT_NEEDED on onnxruntime resolves from the same folder even when
    // that folder is not on the loader's search path. Dropped after `api`.
    _onnxruntime: Option<libloading::Library>,
    source: String,
}

impl std::fmt::Debug for Sherpa {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Sherpa")
            .field("source", &self.source)
            .finish()
    }
}

impl Sherpa {
    /// Opens sherpa-onnx.
    ///
    /// `location` may be the library file, the folder that holds it (with `libonnxruntime`), or
    /// `None` to let the system loader find it by name (the Android app's native library folder,
    /// `LD_LIBRARY_PATH`, an app bundle's Frameworks folder...).
    pub fn load(location: Option<&Path>) -> Result<Arc<Self>> {
        let (lib_path, ort_path): (OsString, Option<PathBuf>) = match location {
            Some(p) if p.is_dir() => (p.join(LIB_NAME).into_os_string(), Some(p.join(ORT_NAME))),
            Some(p) => (
                p.as_os_str().to_owned(),
                p.parent().map(|d| d.join(ORT_NAME)),
            ),
            None => (OsString::from(LIB_NAME), None),
        };
        let source = lib_path.to_string_lossy().into_owned();

        let onnxruntime = match ort_path.filter(|p| p.is_file()) {
            // SAFETY: loading onnxruntime only runs its initialisers.
            Some(p) => {
                Some(
                    unsafe { libloading::Library::new(&p) }.map_err(|e| AsrError::Load {
                        path: p.display().to_string(),
                        source: e,
                    })?,
                )
            }
            None => None,
        };
        // SAFETY: the bindings were generated from this library's header; `from_library` checks
        // that every symbol we use is present.
        let api = unsafe { sys::SherpaOnnxApi::new(&lib_path) }.map_err(|e| AsrError::Load {
            path: source.clone(),
            source: e,
        })?;
        let sherpa = Sherpa {
            api,
            _onnxruntime: onnxruntime,
            source,
        };
        // The config structs are passed by layout and sherpa-onnx adds fields between releases, so a
        // different release could misread them. Refuse it instead of risking memory corruption.
        let version = sherpa.version();
        if version != SHERPA_ONNX_VERSION {
            return Err(AsrError::VersionMismatch {
                path: sherpa.source.clone(),
                found: version,
            });
        }
        tracing::info!(
            "sherpa-onnx {version} ({}) loaded from {}",
            sherpa.git_sha1(),
            sherpa.source
        );
        Ok(Arc::new(sherpa))
    }

    /// Like [`Sherpa::load`] with the `SHERPA_ONNX_LIB` environment variable (file or folder), if set.
    pub fn load_from_env() -> Result<Arc<Self>> {
        let loc = std::env::var_os("SHERPA_ONNX_LIB").map(PathBuf::from);
        Self::load(loc.as_deref())
    }

    pub fn version(&self) -> String {
        // SAFETY: returns a pointer to a static string.
        unsafe { owned_str(self.api.SherpaOnnxGetVersionStr()) }
    }

    pub fn git_sha1(&self) -> String {
        // SAFETY: as above.
        unsafe { owned_str(self.api.SherpaOnnxGetGitSha1()) }
    }

    pub fn git_date(&self) -> String {
        // SAFETY: as above.
        unsafe { owned_str(self.api.SherpaOnnxGetGitDate()) }
    }

    pub(crate) fn api(&self) -> &sys::SherpaOnnxApi {
        &self.api
    }
}

/// Copies a C string owned by sherpa-onnx into Rust (null becomes empty).
///
/// # Safety
/// `p` must be null or point to a NUL-terminated string that stays valid during the call.
pub(crate) unsafe fn owned_str(p: *const std::os::raw::c_char) -> String {
    if p.is_null() {
        String::new()
    } else {
        CStr::from_ptr(p).to_string_lossy().into_owned()
    }
}

pub(crate) fn cstring(s: &str) -> Result<CString> {
    CString::new(s).map_err(|_| AsrError::InvalidString(s.to_string()))
}

pub(crate) fn model_path(p: &Path) -> Result<CString> {
    if !p.is_file() {
        return Err(AsrError::ModelNotFound(p.to_path_buf()));
    }
    cstring(&p.to_string_lossy())
}

pub(crate) fn sample_count(samples: &[f32]) -> Result<i32> {
    i32::try_from(samples.len()).map_err(|_| AsrError::TooLong(samples.len()))
}
