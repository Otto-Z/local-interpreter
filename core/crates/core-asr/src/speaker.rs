//! CAM++ speaker embeddings (who is talking), as the app's `SpeakerEngine` uses them.

use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use crate::{cstring, model_path, sample_count, sys, AsrError, Result, Sherpa, SAMPLE_RATE};

#[derive(Debug, Clone)]
pub struct SpeakerEmbedderConfig {
    /// `speaker_campplus.onnx`
    pub model: PathBuf,
    /// The app keeps this at 1 so it never competes with recognition and translation.
    pub threads: i32,
}

impl SpeakerEmbedderConfig {
    pub fn new(model: impl Into<PathBuf>) -> Self {
        Self {
            model: model.into(),
            threads: 1,
        }
    }
}

pub struct SpeakerEmbedder {
    sherpa: Arc<Sherpa>,
    ptr: *const sys::SherpaOnnxSpeakerEmbeddingExtractor,
    dim: usize,
    lock: Mutex<()>,
}

// SAFETY: the extractor is only used under `lock`.
unsafe impl Send for SpeakerEmbedder {}
unsafe impl Sync for SpeakerEmbedder {}

impl SpeakerEmbedder {
    pub fn new(sherpa: Arc<Sherpa>, config: &SpeakerEmbedderConfig) -> Result<Self> {
        let model = model_path(&config.model)?;
        let provider = cstring("cpu")?;
        // SAFETY: zeroed is "defaults"; strings outlive the create call, which copies them.
        let mut c: sys::SherpaOnnxSpeakerEmbeddingExtractorConfig = unsafe { std::mem::zeroed() };
        c.model = model.as_ptr();
        c.num_threads = config.threads.max(1);
        c.provider = provider.as_ptr();
        // SAFETY: valid config for the duration of the call.
        let ptr = unsafe { sherpa.api().SherpaOnnxCreateSpeakerEmbeddingExtractor(&c) };
        if ptr.is_null() {
            return Err(AsrError::CreateFailed("speaker embedding extractor"));
        }
        // SAFETY: live extractor.
        let dim =
            unsafe { sherpa.api().SherpaOnnxSpeakerEmbeddingExtractorDim(ptr) }.max(0) as usize;
        Ok(Self {
            sherpa,
            ptr,
            dim,
            lock: Mutex::new(()),
        })
    }

    /// Length of every embedding (192 for CAM++).
    pub fn dim(&self) -> usize {
        self.dim
    }

    /// Embedding of one utterance (16 kHz mono), or `None` if it is too short to judge.
    pub fn embed(&self, samples: &[f32]) -> Result<Option<Vec<f32>>> {
        if samples.is_empty() {
            return Ok(None);
        }
        let n = sample_count(samples)?;
        let api = self.sherpa.api();
        let _guard = self.lock.lock().unwrap_or_else(|e| e.into_inner());
        // SAFETY: live extractor; the stream and embedding are destroyed before return.
        unsafe {
            let stream = api.SherpaOnnxSpeakerEmbeddingExtractorCreateStream(self.ptr);
            if stream.is_null() {
                return Err(AsrError::CreateFailed("speaker embedding stream"));
            }
            api.SherpaOnnxOnlineStreamAcceptWaveform(stream, SAMPLE_RATE, samples.as_ptr(), n);
            api.SherpaOnnxOnlineStreamInputFinished(stream);
            let mut out = None;
            if api.SherpaOnnxSpeakerEmbeddingExtractorIsReady(self.ptr, stream) != 0 {
                let v = api.SherpaOnnxSpeakerEmbeddingExtractorComputeEmbedding(self.ptr, stream);
                if !v.is_null() {
                    out = Some(std::slice::from_raw_parts(v, self.dim).to_vec());
                    api.SherpaOnnxSpeakerEmbeddingExtractorDestroyEmbedding(v);
                }
            }
            api.SherpaOnnxDestroyOnlineStream(stream);
            Ok(out)
        }
    }
}

impl Drop for SpeakerEmbedder {
    fn drop(&mut self) {
        // SAFETY: created by SherpaOnnxCreateSpeakerEmbeddingExtractor and not used after this.
        unsafe {
            self.sherpa
                .api()
                .SherpaOnnxDestroySpeakerEmbeddingExtractor(self.ptr)
        }
    }
}

/// Cosine similarity of two embeddings (1 = same direction). 0 when either is empty or zero.
pub fn cosine_similarity(a: &[f32], b: &[f32]) -> f32 {
    if a.len() != b.len() || a.is_empty() {
        return 0.0;
    }
    let (mut dot, mut na, mut nb) = (0.0f64, 0.0f64, 0.0f64);
    for (&x, &y) in a.iter().zip(b) {
        dot += x as f64 * y as f64;
        na += x as f64 * x as f64;
        nb += y as f64 * y as f64;
    }
    if na == 0.0 || nb == 0.0 {
        0.0
    } else {
        (dot / (na.sqrt() * nb.sqrt())) as f32
    }
}

#[cfg(test)]
mod tests {
    use super::cosine_similarity;

    #[test]
    fn cosine() {
        assert!((cosine_similarity(&[1.0, 0.0], &[2.0, 0.0]) - 1.0).abs() < 1e-6);
        assert!(cosine_similarity(&[1.0, 0.0], &[0.0, 1.0]).abs() < 1e-6);
        assert_eq!(cosine_similarity(&[], &[]), 0.0);
        assert_eq!(cosine_similarity(&[0.0], &[1.0]), 0.0);
        assert_eq!(cosine_similarity(&[1.0], &[1.0, 2.0]), 0.0);
    }
}
