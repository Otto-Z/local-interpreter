//! Streaming recognizer (zipformer transducer, e.g. x-asr zh-en 480 ms / 160 ms): text appears
//! while the speaker is still talking. The Android fluid mode's `FluidAsr.kt` uses it the same way:
//! the VAD still cuts sentences and SenseVoice still produces the final text; this only shows the
//! words of the sentence in progress, so endpointing is off.

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use crate::{
    cstring, model_path, owned_str, sample_count, sys, AsrError, Result, Sherpa, SAMPLE_RATE,
};

/// Silence fed after the last sample so the final word is decoded (0.66 s).
const TAIL_PADDING: usize = 10_560;

#[derive(Debug, Clone)]
pub struct StreamingAsrConfig {
    pub encoder: PathBuf,
    pub decoder: PathBuf,
    pub joiner: PathBuf,
    pub tokens: PathBuf,
    /// The tablet measured one thread as enough for the 480 ms model (about a third of a core).
    pub threads: i32,
    pub provider: String,
    pub debug: bool,
}

impl StreamingAsrConfig {
    /// Finds the model files in a release folder. Accepts the sherpa-onnx release names
    /// (`encoder.int8.onnx`, `decoder.onnx`, `joiner.int8.onnx`) and upstream names such as
    /// `encoder-160ms.onnx`; int8 files are preferred when both exist.
    pub fn from_dir(dir: &Path) -> Result<Self> {
        let pick = |part: &str| -> Result<PathBuf> {
            let mut found: Vec<PathBuf> = std::fs::read_dir(dir)
                .map_err(|_| AsrError::ModelNotFound(dir.to_path_buf()))?
                .filter_map(|e| e.ok().map(|e| e.path()))
                .filter(|p| {
                    let name = p.file_name().and_then(|n| n.to_str()).unwrap_or("");
                    name.starts_with(part) && name.ends_with(".onnx")
                })
                .collect();
            // int8 first, then the shortest (plainest) name, so the choice is stable.
            found.sort_by_key(|p| {
                let name = p
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("")
                    .to_owned();
                (!name.contains("int8"), name.len(), name)
            });
            found
                .into_iter()
                .next()
                .ok_or_else(|| AsrError::ModelNotFound(dir.join(format!("{part}*.onnx"))))
        };
        let tokens = dir.join("tokens.txt");
        if !tokens.is_file() {
            return Err(AsrError::ModelNotFound(tokens));
        }
        Ok(Self {
            encoder: pick("encoder")?,
            decoder: pick("decoder")?,
            joiner: pick("joiner")?,
            tokens,
            threads: 1,
            provider: "cpu".into(),
            debug: false,
        })
    }
}

/// A loaded streaming model. Create one [`AsrStream`] per stretch of audio (the fluid pipeline
/// starts a new stream after every sentence cut).
pub struct StreamingAsr {
    sherpa: Arc<Sherpa>,
    ptr: *const sys::SherpaOnnxOnlineRecognizer,
    config: StreamingAsrConfig,
}

// SAFETY: the recognizer holds read-only model state; per-utterance state lives in the streams,
// and sherpa-onnx decodes different streams of one recognizer from different threads in its servers.
unsafe impl Send for StreamingAsr {}
unsafe impl Sync for StreamingAsr {}

impl StreamingAsr {
    pub fn new(sherpa: Arc<Sherpa>, config: StreamingAsrConfig) -> Result<Arc<Self>> {
        let encoder = model_path(&config.encoder)?;
        let decoder = model_path(&config.decoder)?;
        let joiner = model_path(&config.joiner)?;
        let tokens = model_path(&config.tokens)?;
        let provider = cstring(&config.provider)?;
        let decoding = cstring("greedy_search")?;
        let empty = cstring("")?;

        // SAFETY: all-zero means "defaults" in the C API (null strings, zero numbers); the strings
        // set below outlive the create call, which copies them.
        let mut c: sys::SherpaOnnxOnlineRecognizerConfig = unsafe { std::mem::zeroed() };
        c.feat_config.sample_rate = SAMPLE_RATE;
        c.feat_config.feature_dim = 80;
        c.model_config.transducer.encoder = encoder.as_ptr();
        c.model_config.transducer.decoder = decoder.as_ptr();
        c.model_config.transducer.joiner = joiner.as_ptr();
        c.model_config.tokens = tokens.as_ptr();
        c.model_config.num_threads = config.threads.max(1);
        c.model_config.provider = provider.as_ptr();
        c.model_config.debug = config.debug as i32;
        c.model_config.model_type = empty.as_ptr();
        c.model_config.modeling_unit = empty.as_ptr();
        c.model_config.bpe_vocab = empty.as_ptr();
        c.decoding_method = decoding.as_ptr();
        c.max_active_paths = 4;
        // Sentences are cut by the VAD; the streaming model never ends an utterance by itself.
        c.enable_endpoint = 0;

        let started = Instant::now();
        // SAFETY: `c` is fully initialised and its strings are alive for this call.
        let ptr = unsafe { sherpa.api().SherpaOnnxCreateOnlineRecognizer(&c) };
        if ptr.is_null() {
            return Err(AsrError::CreateFailed("streaming recognizer"));
        }
        tracing::info!(
            "streaming ASR loaded in {} ms ({}, threads={})",
            started.elapsed().as_millis(),
            config.encoder.display(),
            config.threads
        );
        Ok(Arc::new(Self {
            sherpa,
            ptr,
            config,
        }))
    }

    pub fn config(&self) -> &StreamingAsrConfig {
        &self.config
    }

    pub fn stream(self: &Arc<Self>) -> Result<AsrStream> {
        // SAFETY: `ptr` is a live recognizer.
        let s = unsafe { self.sherpa.api().SherpaOnnxCreateOnlineStream(self.ptr) };
        if s.is_null() {
            return Err(AsrError::CreateFailed("streaming recognizer stream"));
        }
        Ok(AsrStream {
            asr: Arc::clone(self),
            ptr: s,
            fed: 0,
        })
    }
}

impl Drop for StreamingAsr {
    fn drop(&mut self) {
        // SAFETY: created by SherpaOnnxCreateOnlineRecognizer; every stream holds an Arc to us,
        // so none is alive any more.
        unsafe {
            self.sherpa
                .api()
                .SherpaOnnxDestroyOnlineRecognizer(self.ptr)
        }
    }
}

/// The text so far of one stream.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct StreamingResult {
    /// Recognised text with the model's own punctuation and casing.
    pub text: String,
    /// The model's tokens (BPE pieces / CJK characters) with their start times in seconds since
    /// the start of the stream; empty if the model gives none.
    pub tokens: Vec<String>,
    pub timestamps: Vec<f32>,
}

impl StreamingResult {
    /// Start time of the last token, in seconds from the start of the stream.
    pub fn last_token_at(&self) -> Option<f32> {
        self.timestamps.last().copied()
    }
}

/// Decoding state for one stretch of audio.
pub struct AsrStream {
    asr: Arc<StreamingAsr>,
    ptr: *const sys::SherpaOnnxOnlineStream,
    fed: u64,
}

// SAFETY: a stream is used by one thread at a time (`&mut self`), and sherpa-onnx does not tie it
// to the thread that created it.
unsafe impl Send for AsrStream {}

impl AsrStream {
    /// Appends 16 kHz mono samples in [-1, 1].
    pub fn accept(&mut self, samples: &[f32]) -> Result<()> {
        if samples.is_empty() {
            return Ok(());
        }
        let n = sample_count(samples)?;
        // SAFETY: live stream; the call copies the samples.
        unsafe {
            self.asr.sherpa.api().SherpaOnnxOnlineStreamAcceptWaveform(
                self.ptr,
                SAMPLE_RATE,
                samples.as_ptr(),
                n,
            )
        };
        self.fed += samples.len() as u64;
        Ok(())
    }

    /// Samples accepted since the stream was created or last reset.
    pub fn samples_fed(&self) -> u64 {
        self.fed
    }

    /// Runs the model over every complete chunk received so far; returns the time it took.
    /// Audio shorter than one chunk (plus the model's look-ahead) waits for more.
    pub fn decode(&mut self) -> Duration {
        let api = self.asr.sherpa.api();
        let started = Instant::now();
        // SAFETY: live recognizer and stream.
        unsafe {
            while api.SherpaOnnxIsOnlineStreamReady(self.asr.ptr, self.ptr) != 0 {
                api.SherpaOnnxDecodeOnlineStream(self.asr.ptr, self.ptr);
            }
        }
        started.elapsed()
    }

    /// Marks the end of the audio so the last partial chunk is decoded too (call
    /// [`decode`](Self::decode) afterwards). Adds 0.66 s of silence first, as sherpa-onnx's
    /// examples do: without it the model's look-ahead never sees the last word and drops it.
    /// The padding is not counted in [`samples_fed`](Self::samples_fed).
    pub fn finish(&mut self) {
        let tail = [0f32; TAIL_PADDING];
        // SAFETY: live stream; the call copies the samples.
        unsafe {
            let api = self.asr.sherpa.api();
            api.SherpaOnnxOnlineStreamAcceptWaveform(
                self.ptr,
                SAMPLE_RATE,
                tail.as_ptr(),
                TAIL_PADDING as i32,
            );
            api.SherpaOnnxOnlineStreamInputFinished(self.ptr)
        }
    }

    pub fn result(&self) -> StreamingResult {
        let api = self.asr.sherpa.api();
        // SAFETY: live recognizer and stream; the result is copied and destroyed before return,
        // and `count` bounds both arrays.
        unsafe {
            let r = api.SherpaOnnxGetOnlineStreamResult(self.asr.ptr, self.ptr);
            if r.is_null() {
                return StreamingResult::default();
            }
            let res = &*r;
            let count = res.count.max(0) as usize;
            let mut out = StreamingResult {
                text: owned_str(res.text).trim().to_string(),
                ..Default::default()
            };
            if !res.tokens_arr.is_null() {
                out.tokens = (0..count)
                    .map(|i| owned_str(*res.tokens_arr.add(i)))
                    .collect();
            }
            if !res.timestamps.is_null() {
                out.timestamps = std::slice::from_raw_parts(res.timestamps, count).to_vec();
            }
            api.SherpaOnnxDestroyOnlineRecognizerResult(r);
            out
        }
    }

    /// Clears the decoded text and audio (the model state starts over).
    pub fn reset(&mut self) {
        // SAFETY: live recognizer and stream.
        unsafe {
            self.asr
                .sherpa
                .api()
                .SherpaOnnxOnlineStreamReset(self.asr.ptr, self.ptr)
        };
        self.fed = 0;
    }
}

impl Drop for AsrStream {
    fn drop(&mut self) {
        // SAFETY: created by SherpaOnnxCreateOnlineStream and not used after this.
        unsafe {
            self.asr
                .sherpa
                .api()
                .SherpaOnnxDestroyOnlineStream(self.ptr)
        }
    }
}
