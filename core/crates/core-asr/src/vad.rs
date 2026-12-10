//! Silero voice activity detector: cuts the microphone stream into utterances.

use std::path::PathBuf;
use std::sync::Arc;

use crate::{cstring, model_path, sys, AsrError, Result, Sherpa, SAMPLE_RATE};

#[derive(Debug, Clone)]
pub struct VadConfig {
    /// `silero_vad.onnx`
    pub model: PathBuf,
    /// Speech probability threshold.
    pub threshold: f32,
    /// Silence (seconds) that ends an utterance.
    pub min_silence: f32,
    /// Shortest utterance (seconds) that is kept.
    pub min_speech: f32,
    /// Longest utterance (seconds) before it is cut.
    pub max_speech: f32,
    pub window_size: i32,
    pub threads: i32,
    /// How much audio (seconds) the detector buffers.
    pub buffer_seconds: f32,
}

impl VadConfig {
    /// The app's microphone settings (`VadSegmenter` in Asr.kt), with its clamping.
    pub fn new(model: impl Into<PathBuf>, pause_ms: u32) -> Self {
        Self {
            model: model.into(),
            threshold: 0.45,
            min_silence: (pause_ms as f32 / 1000.0).clamp(0.2, 1.2),
            min_speech: 0.28,
            max_speech: 14.0,
            window_size: 512,
            threads: 1,
            buffer_seconds: 60.0,
        }
    }
}

/// One detected utterance.
#[derive(Debug, Clone, PartialEq)]
pub struct SpeechSegment {
    /// Position of the first sample, counted from the first sample the detector was given.
    pub start: i64,
    pub samples: Vec<f32>,
}

impl SpeechSegment {
    pub fn start_seconds(&self) -> f64 {
        self.start as f64 / SAMPLE_RATE as f64
    }

    pub fn duration_seconds(&self) -> f64 {
        self.samples.len() as f64 / SAMPLE_RATE as f64
    }
}

pub struct Vad {
    sherpa: Arc<Sherpa>,
    ptr: *const sys::SherpaOnnxVoiceActivityDetector,
    window_size: usize,
    // Audio not yet passed on: the detector gets exactly one window per call (see `accept`).
    pending: Vec<f32>,
}

// SAFETY: a detector is used through `&mut self` (or `&self` for read-only queries) from one
// thread at a time; sherpa-onnx does not tie it to the creating thread.
unsafe impl Send for Vad {}

impl Vad {
    pub fn new(sherpa: Arc<Sherpa>, config: &VadConfig) -> Result<Self> {
        let model = model_path(&config.model)?;
        let provider = cstring("cpu")?;
        // SAFETY: all-zero means "defaults / unused" (the TEN-VAD part stays empty, so Silero is used).
        let mut c: sys::SherpaOnnxVadModelConfig = unsafe { std::mem::zeroed() };
        c.silero_vad.model = model.as_ptr();
        c.silero_vad.threshold = config.threshold.clamp(0.05, 0.95);
        c.silero_vad.min_silence_duration = config.min_silence.max(0.05);
        c.silero_vad.min_speech_duration = config.min_speech.max(0.05);
        c.silero_vad.window_size = config.window_size;
        c.silero_vad.max_speech_duration = config.max_speech.max(1.0);
        c.sample_rate = SAMPLE_RATE;
        c.num_threads = config.threads.max(1);
        c.provider = provider.as_ptr();
        // SAFETY: `c` and its strings are alive for the call, which copies them.
        let ptr = unsafe {
            sherpa
                .api()
                .SherpaOnnxCreateVoiceActivityDetector(&c, config.buffer_seconds.max(10.0))
        };
        if ptr.is_null() {
            return Err(AsrError::CreateFailed("Silero VAD"));
        }
        let window_size = config.window_size.max(1) as usize;
        Ok(Self {
            sherpa,
            ptr,
            window_size,
            pending: Vec::with_capacity(window_size * 2),
        })
    }

    /// Samples per detector window. Feeding whole windows gives the lowest latency.
    pub fn window_size(&self) -> usize {
        self.window_size
    }

    /// Feeds 16 kHz mono samples of any length.
    ///
    /// They are passed to sherpa-onnx one window at a time. Handing it a long chunk in one call
    /// loses utterances (tested with v2.0.1: 11 s in one call gave one 0.35 s segment instead of
    /// two 5 s ones), so results here do not depend on how the caller chunks the audio.
    pub fn accept(&mut self, samples: &[f32]) {
        self.pending.extend_from_slice(samples);
        let full = self.pending.len() / self.window_size * self.window_size;
        for window in self.pending[..full].chunks_exact(self.window_size) {
            self.feed(window);
        }
        self.pending.drain(..full);
    }

    fn feed(&self, window: &[f32]) {
        // SAFETY: live detector; the samples are copied during the call. `window` is at most one
        // window long, so the length fits in i32.
        unsafe {
            self.sherpa
                .api()
                .SherpaOnnxVoiceActivityDetectorAcceptWaveform(
                    self.ptr,
                    window.as_ptr(),
                    window.len() as i32,
                )
        };
    }

    /// Whether the last window was speech (drives the "listening" indicator and partial results).
    pub fn is_speech(&self) -> bool {
        // SAFETY: live detector.
        unsafe {
            self.sherpa
                .api()
                .SherpaOnnxVoiceActivityDetectorDetected(self.ptr)
                != 0
        }
    }

    /// Takes the oldest finished utterance, if any.
    pub fn pop(&mut self) -> Option<SpeechSegment> {
        let api = self.sherpa.api();
        // SAFETY: live detector; the segment is copied and destroyed before it is popped.
        unsafe {
            if api.SherpaOnnxVoiceActivityDetectorEmpty(self.ptr) != 0 {
                return None;
            }
            let seg = api.SherpaOnnxVoiceActivityDetectorFront(self.ptr);
            if seg.is_null() {
                return None;
            }
            let s = &*seg;
            let samples = if s.samples.is_null() || s.n <= 0 {
                Vec::new()
            } else {
                std::slice::from_raw_parts(s.samples, s.n as usize).to_vec()
            };
            let out = SpeechSegment {
                start: s.start,
                samples,
            };
            api.SherpaOnnxDestroySpeechSegment(seg);
            api.SherpaOnnxVoiceActivityDetectorPop(self.ptr);
            Some(out)
        }
    }

    /// Ends the current utterance (e.g. when the user stops recording) so [`Vad::pop`] returns it.
    pub fn flush(&mut self) {
        if !self.pending.is_empty() {
            let rest = std::mem::take(&mut self.pending);
            self.feed(&rest);
        }
        // SAFETY: live detector.
        unsafe {
            self.sherpa
                .api()
                .SherpaOnnxVoiceActivityDetectorFlush(self.ptr)
        }
    }

    /// Resets the detector so it can process a new stream (call between recordings).
    pub fn reset(&mut self) {
        self.pending.clear();
        // SAFETY: live detector.
        unsafe {
            self.sherpa
                .api()
                .SherpaOnnxVoiceActivityDetectorReset(self.ptr)
        }
    }

    /// Drops finished utterances that were not popped.
    pub fn clear(&mut self) {
        // SAFETY: live detector.
        unsafe {
            self.sherpa
                .api()
                .SherpaOnnxVoiceActivityDetectorClear(self.ptr)
        }
    }
}

impl Drop for Vad {
    fn drop(&mut self) {
        // SAFETY: created by SherpaOnnxCreateVoiceActivityDetector and not used after this.
        unsafe {
            self.sherpa
                .api()
                .SherpaOnnxDestroyVoiceActivityDetector(self.ptr)
        }
    }
}
