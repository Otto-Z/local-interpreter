//! SenseVoice offline recognizer (one call per VAD segment), as the Android app's `AsrEngine` uses it.

use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::{
    cstring, model_path, owned_str, sample_count, sys, AsrError, Result, Sherpa, SAMPLE_RATE,
};

#[derive(Debug, Clone)]
pub struct SenseVoiceConfig {
    /// `model.int8.onnx`
    pub model: PathBuf,
    /// `tokens.txt`
    pub tokens: PathBuf,
    /// `auto`, `zh`, `en`, `ja`, `ko` or `yue`.
    pub language: String,
    /// Inverse text normalisation: punctuation and digits in the output.
    pub use_itn: bool,
    pub threads: i32,
    pub provider: String,
    pub debug: bool,
}

impl SenseVoiceConfig {
    /// The app's defaults: auto language, punctuation on, CPU, 4 threads (what the app picks on an
    /// 8-core tablet: half the cores, clamped to 2..6).
    pub fn new(model: impl Into<PathBuf>, tokens: impl Into<PathBuf>) -> Self {
        Self {
            model: model.into(),
            tokens: tokens.into(),
            language: "auto".into(),
            use_itn: true,
            threads: 4,
            provider: "cpu".into(),
            debug: false,
        }
    }
}

/// One recognition result. Tags such as `<|zh|>` are stripped from every field.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct AsrResult {
    pub text: String,
    /// Detected language code (`zh`, `en`...), empty if the model gave none.
    pub lang: String,
    pub emotion: String,
    /// Audio event, e.g. `Speech`, `BGM`, `Laughter`.
    pub event: String,
    pub elapsed: Duration,
}

pub struct SenseVoice {
    sherpa: Arc<Sherpa>,
    ptr: *const sys::SherpaOnnxOfflineRecognizer,
    // sherpa-onnx's offline recognizer is not documented as thread-safe; the app serialises it too.
    lock: Mutex<()>,
    config: SenseVoiceConfig,
}

// SAFETY: the recognizer is only used under `lock`, and sherpa-onnx does not tie it to a thread.
unsafe impl Send for SenseVoice {}
unsafe impl Sync for SenseVoice {}

impl SenseVoice {
    pub fn new(sherpa: Arc<Sherpa>, config: SenseVoiceConfig) -> Result<Self> {
        let model = model_path(&config.model)?;
        let tokens = model_path(&config.tokens)?;
        let language = cstring(&config.language)?;
        let provider = cstring(&config.provider)?;
        let decoding = cstring("greedy_search")?;
        let model_type = cstring("")?;

        // SAFETY: an all-zero config is what the C API documents as "use defaults": null strings
        // and zero numbers. The strings set below outlive the create call, which copies them.
        let mut c: sys::SherpaOnnxOfflineRecognizerConfig = unsafe { std::mem::zeroed() };
        c.feat_config.sample_rate = SAMPLE_RATE;
        c.feat_config.feature_dim = 80;
        c.model_config.sense_voice.model = model.as_ptr();
        c.model_config.sense_voice.language = language.as_ptr();
        c.model_config.sense_voice.use_itn = config.use_itn as i32;
        c.model_config.tokens = tokens.as_ptr();
        c.model_config.num_threads = config.threads.max(1);
        c.model_config.debug = config.debug as i32;
        c.model_config.provider = provider.as_ptr();
        c.model_config.model_type = model_type.as_ptr();
        c.decoding_method = decoding.as_ptr();
        c.max_active_paths = 4;

        let started = Instant::now();
        // SAFETY: `c` is a fully initialised config whose strings are alive for this call.
        let ptr = unsafe { sherpa.api().SherpaOnnxCreateOfflineRecognizer(&c) };
        if ptr.is_null() {
            return Err(AsrError::CreateFailed("SenseVoice recognizer"));
        }
        tracing::info!(
            "SenseVoice loaded in {} ms (lang={}, threads={})",
            started.elapsed().as_millis(),
            config.language,
            config.threads
        );
        Ok(Self {
            sherpa,
            ptr,
            lock: Mutex::new(()),
            config,
        })
    }

    pub fn config(&self) -> &SenseVoiceConfig {
        &self.config
    }

    /// Recognises one utterance of 16 kHz mono samples in [-1, 1].
    pub fn transcribe(&self, samples: &[f32]) -> Result<AsrResult> {
        self.transcribe_at(samples, SAMPLE_RATE)
    }

    /// Recognises one utterance at any sample rate (sherpa-onnx resamples internally).
    pub fn transcribe_at(&self, samples: &[f32], sample_rate: i32) -> Result<AsrResult> {
        if samples.is_empty() {
            return Ok(AsrResult::default());
        }
        let n = sample_count(samples)?;
        let api = self.sherpa.api();
        let _guard = self.lock.lock().unwrap_or_else(|e| e.into_inner());
        let started = Instant::now();
        // SAFETY: `ptr` is a live recognizer; the stream and result are destroyed before return;
        // `samples` outlives the accept call, which copies them.
        unsafe {
            let stream = api.SherpaOnnxCreateOfflineStream(self.ptr);
            if stream.is_null() {
                return Err(AsrError::CreateFailed("SenseVoice stream"));
            }
            api.SherpaOnnxAcceptWaveformOffline(stream, sample_rate, samples.as_ptr(), n);
            api.SherpaOnnxDecodeOfflineStream(self.ptr, stream);
            let r = api.SherpaOnnxGetOfflineStreamResult(stream);
            let mut out = AsrResult::default();
            if !r.is_null() {
                let res = &*r;
                out.text = strip_tags(&owned_str(res.text)).trim().to_string();
                out.lang = strip_tags_inner(&owned_str(res.lang));
                out.emotion = strip_tags_inner(&owned_str(res.emotion));
                out.event = strip_tags_inner(&owned_str(res.event));
                api.SherpaOnnxDestroyOfflineRecognizerResult(r);
            }
            api.SherpaOnnxDestroyOfflineStream(stream);
            out.elapsed = started.elapsed();
            Ok(out)
        }
    }
}

impl Drop for SenseVoice {
    fn drop(&mut self) {
        // SAFETY: created by SherpaOnnxCreateOfflineRecognizer and not used after this.
        unsafe {
            self.sherpa
                .api()
                .SherpaOnnxDestroyOfflineRecognizer(self.ptr)
        }
    }
}

/// Removes `<|...|>` tags (language, emotion, event markers) from recognised text.
pub(crate) fn strip_tags(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(start) = rest.find("<|") {
        let after = &rest[start + 2..];
        match after.find("|>") {
            // Only treat it as a tag if it has no nested markers, as the app's regex does.
            Some(end) if !after[..end].contains(['<', '>', '|']) => {
                out.push_str(&rest[..start]);
                rest = &after[end + 2..];
            }
            _ => {
                out.push_str(&rest[..start + 2]);
                rest = after;
            }
        }
    }
    out.push_str(rest);
    out
}

/// `<|zh|>` → `zh`.
fn strip_tags_inner(raw: &str) -> String {
    raw.trim_matches(|c: char| c == '<' || c == '|' || c == '>' || c.is_whitespace())
        .to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strips_sensevoice_tags() {
        assert_eq!(
            strip_tags("<|zh|><|NEUTRAL|><|Speech|><|withitn|>你好。"),
            "你好。"
        );
        assert_eq!(strip_tags("a <|en|>b"), "a b");
        assert_eq!(strip_tags("x < y and <|bad"), "x < y and <|bad");
        assert_eq!(strip_tags("keep <|a<b|> this"), "keep <|a<b|> this");
        assert_eq!(strip_tags_inner("<|zh|>"), "zh");
        assert_eq!(strip_tags_inner(""), "");
    }
}
