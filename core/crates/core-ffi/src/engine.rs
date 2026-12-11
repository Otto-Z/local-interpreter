//! On-device engines for the apps (feature `local-engine`): llama.cpp translation and sherpa-onnx
//! recognition run in-process, and the fluid session (`core-realtime`) is driven with two calls:
//! push microphone audio, receive events. This is the "commands + event stream" surface of the
//! Rust core that the Android app moves onto in step 3 of the rewrite.
//!
//! Kotlin usage:
//!
//! ```kotlin
//! val engine = LocalEngine.load(FfiEngineConfig(libDir = applicationInfo.nativeLibraryDir, ...))
//! val session = engine.startFluid(FfiFluidOptions(...), object : FluidListener {
//!     override fun onEvent(event: FfiFluidEvent) { /* post to the UI */ }
//! })
//! // AudioRecord loop: session.pushAudio(floatArrayChunk.toList())
//! session.finish()
//! ```

use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use core_asr::{SenseVoice, SenseVoiceConfig, Sherpa, StreamingAsr, StreamingAsrConfig, VadConfig};
use core_llama::prompts::{hy_mt2_translation, Term};
use core_llama::{
    ChatPrompt, GenerateOptions, GenerateParams, GenerateStats, LlamaModel, ModelConfig,
};
use core_realtime::{
    CutReason, Draft, FinalTranslation, FluidEngines, FluidEvent, FluidOptions, FluidSession,
    FluidSink, FluidSummary,
};

use crate::CoreError;

fn engine_err(e: impl std::fmt::Display) -> CoreError {
    CoreError::Inference { msg: e.to_string() }
}

fn ms(d: Duration) -> f64 {
    d.as_secs_f64() * 1000.0
}

/// Where the models are. Paths are files or folders on the device.
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiEngineConfig {
    /// Folder with `libsherpa-onnx-c-api.so` and the ggml CPU backends (Android: the app's
    /// `nativeLibraryDir`). `None` uses the default library search path.
    pub lib_dir: Option<String>,
    /// Streaming zipformer folder (x-asr 480 ms or 160 ms release).
    pub streaming_asr_dir: String,
    pub streaming_asr_threads: i32,
    /// `silero_vad.onnx`
    pub vad_model: String,
    /// Pause that ends a sentence, and the VAD's own limit (0: 14 s, as the app). Long sentences
    /// are cut earlier by the session ([`FfiFluidOptions::split`]).
    pub pause_ms: u32,
    pub max_sentence_seconds: f32,
    /// SenseVoice `model.int8.onnx` + `tokens.txt` for the final text of each sentence; `None`
    /// re-decodes the sentence with the streaming model.
    pub sensevoice_model: Option<String>,
    pub sensevoice_tokens: Option<String>,
    pub sensevoice_threads: i32,
    /// Translation model (GGUF).
    pub translator_model: String,
    pub translator_threads: i32,
    pub translator_ctx: u32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiTerm {
    pub source: String,
    pub target: String,
}

/// Token counts and times of one translation.
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiGenerateStats {
    pub prompt_tokens: u32,
    pub reused_tokens: u32,
    pub prefix_tokens: u32,
    pub generated_tokens: u32,
    pub decode_steps: u32,
    /// Guessed tokens the model checked, and how many it kept.
    pub guess_checked: u32,
    pub guess_kept: u32,
    pub prefill_ms: f64,
    pub decode_ms: f64,
    pub first_piece_ms: Option<f64>,
    pub total_ms: f64,
}

impl From<&GenerateStats> for FfiGenerateStats {
    fn from(s: &GenerateStats) -> Self {
        Self {
            prompt_tokens: s.prompt_tokens as u32,
            reused_tokens: s.reused_tokens as u32,
            prefix_tokens: s.prefix_tokens as u32,
            generated_tokens: s.generated_tokens as u32,
            decode_steps: s.decode_steps as u32,
            guess_checked: s.draft_checked as u32,
            guess_kept: s.draft_accepted as u32,
            prefill_ms: ms(s.prefill),
            decode_ms: ms(s.decode),
            first_piece_ms: s.first_piece.map(ms),
            total_ms: ms(s.total),
        }
    }
}

/// One translation with the Hy-MT2 prompt.
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiTranslateRequest {
    pub text: String,
    pub source_lang: String,
    pub target_lang: String,
    pub terms: Vec<FfiTerm>,
    /// Forced as the start of the answer (the stable part of earlier drafts).
    pub prefix: String,
    /// Checked against the model (speculative decoding); never changes the result.
    pub guess: String,
    /// `0` picks a budget from the text length.
    pub max_tokens: u32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiTranslation {
    pub text: String,
    pub cancelled: bool,
    pub stats: FfiGenerateStats,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiFluidOptions {
    /// `None` guesses per sentence and translates Chinese <-> English.
    pub source_lang: Option<String>,
    pub target_lang: Option<String>,
    /// The course glossary; each prompt gets the pairs that occur in its text (at most 8).
    pub terms: Vec<FfiTerm>,
    /// Offer earlier translations as guesses (speculative decoding; never changes the text).
    /// Leave off: it was slower on the tablet, in the app and in the core.
    pub guess: bool,
    /// Widen the word step while translations are slow, and hold incremental translations while
    /// a cut is imminent.
    pub tune: bool,
    pub step: u32,
    pub max_step: u32,
    /// Pin translation to the performance cores before every generation (MIUI resets masks).
    pub pin_translator: bool,
    /// Cut long sentences like the app (short pauses after 5 s, forced at 8 s).
    pub split: bool,
    /// Measured room noise level (RMS) from the app's calibration, if any.
    pub noise_floor: Option<f32>,
}

impl From<FfiFluidOptions> for FluidOptions {
    fn from(o: FfiFluidOptions) -> Self {
        Self {
            source_lang: o.source_lang,
            target_lang: o.target_lang,
            terms: terms(o.terms),
            guess: o.guess,
            tune: o.tune,
            step: o.step,
            max_step: o.max_step,
            pin_translator: o.pin_translator,
            split: o.split,
            noise_floor: o.noise_floor,
            ..Default::default()
        }
    }
}

fn terms(t: Vec<FfiTerm>) -> Vec<Term> {
    t.into_iter()
        .map(|t| Term {
            source: t.source,
            target: t.target,
        })
        .collect()
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiDraft {
    pub sentence: u64,
    pub seq: u64,
    pub words: u32,
    pub text: String,
    /// Leading characters of `text` that later drafts keep: show them solid, the rest light.
    pub stable_chars: u32,
    pub prefix_chars: u32,
    pub first_in_sentence: bool,
    pub last_word_sample: u64,
    pub wait_ms: f64,
    pub translate_ms: f64,
    pub stats: FfiGenerateStats,
}

impl From<Draft> for FfiDraft {
    fn from(d: Draft) -> Self {
        Self {
            sentence: d.sentence,
            seq: d.seq,
            words: d.words as u32,
            stable_chars: d.stable_chars as u32,
            prefix_chars: d.prefix_chars as u32,
            first_in_sentence: d.first_in_sentence,
            last_word_sample: d.last_word_sample,
            wait_ms: ms(d.wait),
            translate_ms: ms(d.translate),
            stats: (&d.stats).into(),
            text: d.text,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiFinalTranslation {
    pub sentence: u64,
    pub source: String,
    pub text: String,
    pub guess: String,
    pub speech_end_sample: u64,
    pub translate_ms: f64,
    pub stats: FfiGenerateStats,
}

impl From<FinalTranslation> for FfiFinalTranslation {
    fn from(f: FinalTranslation) -> Self {
        Self {
            sentence: f.sentence,
            speech_end_sample: f.speech_end_sample,
            translate_ms: ms(f.translate),
            stats: (&f.stats).into(),
            source: f.source,
            text: f.text,
            guess: f.guess,
        }
    }
}

/// Why a sentence ended.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiCutReason {
    /// The VAD heard a pause, or the input ended.
    Pause,
    /// A shorter pause in a sentence longer than 5 s.
    LongSentence,
    /// 8 s without a pause.
    Forced,
}

impl From<CutReason> for FfiCutReason {
    fn from(r: CutReason) -> Self {
        match r {
            CutReason::Pause => Self::Pause,
            CutReason::LongSentence => Self::LongSentence,
            CutReason::Forced => Self::Forced,
        }
    }
}

/// What the fluid session asks the UI to show. Sample positions count 16 kHz samples from the
/// first pushed one.
#[derive(Debug, Clone, uniffi::Enum)]
pub enum FfiFluidEvent {
    /// Streaming text of the sentence being spoken.
    Source {
        sentence: u64,
        text: String,
        words: u32,
        grew: bool,
        last_word_sample: u64,
    },
    /// Incremental translation of the sentence being spoken.
    Draft {
        draft: FfiDraft,
    },
    SentenceEnd {
        sentence: u64,
        start_sample: u64,
        end_sample: u64,
        reason: FfiCutReason,
    },
    /// The streaming text of `sentence` was noise: clear it. No final follows; the next source
    /// belongs to `sentence + 1`.
    SourceDropped {
        sentence: u64,
    },
    /// Final recognition of a finished sentence (replaces its streaming text).
    FinalSource {
        sentence: u64,
        text: String,
    },
    /// Sentence-end retranslation (replaces the drafts).
    Final {
        translation: FfiFinalTranslation,
    },
    DraftDiscarded {
        sentence: u64,
        seq: u64,
    },
    StepChanged {
        from: u32,
        to: u32,
        average_ms: u64,
        cap_percent: u32,
    },
    Failed {
        sentence: u64,
        message: String,
    },
}

impl From<FluidEvent> for FfiFluidEvent {
    fn from(e: FluidEvent) -> Self {
        match e {
            FluidEvent::Source {
                sentence,
                text,
                words,
                grew,
                last_word_sample,
            } => Self::Source {
                sentence,
                text,
                words: words as u32,
                grew,
                last_word_sample,
            },
            FluidEvent::Draft(d) => Self::Draft { draft: d.into() },
            FluidEvent::SentenceEnd {
                sentence,
                start_sample,
                end_sample,
                reason,
            } => Self::SentenceEnd {
                sentence,
                start_sample,
                end_sample,
                reason: reason.into(),
            },
            FluidEvent::SourceDropped { sentence } => Self::SourceDropped { sentence },
            FluidEvent::FinalSource { sentence, text } => Self::FinalSource { sentence, text },
            FluidEvent::Final(f) => Self::Final {
                translation: f.into(),
            },
            FluidEvent::DraftDiscarded { sentence, seq } => Self::DraftDiscarded { sentence, seq },
            FluidEvent::StepChanged(c) => Self::StepChanged {
                from: c.from,
                to: c.to,
                average_ms: c.average_ms,
                cap_percent: c.cap_percent,
            },
            FluidEvent::Failed { sentence, message } => Self::Failed { sentence, message },
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiFluidSummary {
    pub sentences: u64,
    /// Sentences cut by the VAD, at a short pause of a long sentence, and forced at 8 s.
    pub cuts_pause: u64,
    pub cuts_long: u64,
    pub cuts_forced: u64,
    pub sources_dropped: u64,
    pub samples: u64,
    pub drafts: u32,
    pub drafts_discarded: u32,
    pub drafts_superseded: u32,
    /// Incremental requests held back because a cut was imminent.
    pub drafts_held: u32,
    /// Cores translation was pinned to (empty: not pinned).
    pub translator_cpus: Vec<u32>,
    /// Most threads pinned at once, and how often their masks had been changed by the system.
    pub translator_threads: u32,
    pub translator_mask_drift: u32,
    /// Lowest CPU frequency cap seen (fraction of the maximum).
    pub cpu_cap_min: Option<f32>,
}

impl From<FluidSummary> for FfiFluidSummary {
    fn from(s: FluidSummary) -> Self {
        Self {
            sentences: s.sentences,
            cuts_pause: s.cuts_pause,
            cuts_long: s.cuts_long,
            cuts_forced: s.cuts_forced,
            sources_dropped: s.sources_dropped,
            samples: s.samples,
            drafts: s.drafts as u32,
            drafts_discarded: s.drafts_discarded as u32,
            drafts_superseded: s.drafts_superseded as u32,
            drafts_held: s.drafts_held as u32,
            translator_cpus: s.translator_cpus.iter().map(|&c| c as u32).collect(),
            translator_threads: s.translator_threads as u32,
            translator_mask_drift: s.translator_mask_drift as u32,
            cpu_cap_min: s.cpu_cap_min,
        }
    }
}

/// Receives fluid events on the session's threads; hand them to the UI thread and return.
#[uniffi::export(callback_interface)]
pub trait FluidListener: Send + Sync {
    fn on_event(&self, event: FfiFluidEvent);
}

struct ListenerSink(Box<dyn FluidListener>);

impl FluidSink for ListenerSink {
    fn on_event(&self, event: FluidEvent) {
        self.0.on_event(event.into());
    }
}

/// The loaded on-device models.
#[derive(uniffi::Object)]
pub struct LocalEngine {
    engines: FluidEngines,
}

#[uniffi::export]
impl LocalEngine {
    /// Loads every model (takes seconds; call it off the UI thread).
    #[uniffi::constructor]
    pub fn load(config: FfiEngineConfig) -> Result<Arc<Self>, CoreError> {
        let lib_dir = config.lib_dir.as_ref().map(PathBuf::from);
        let sherpa = Sherpa::load(lib_dir.as_deref()).map_err(engine_err)?;
        let mut sc =
            StreamingAsrConfig::from_dir(PathBuf::from(&config.streaming_asr_dir).as_path())
                .map_err(engine_err)?;
        sc.threads = config.streaming_asr_threads.max(1);
        let streaming = StreamingAsr::new(sherpa.clone(), sc).map_err(engine_err)?;
        let final_asr = match (&config.sensevoice_model, &config.sensevoice_tokens) {
            (Some(m), Some(t)) => {
                let mut c = SenseVoiceConfig::new(m, t);
                c.threads = config.sensevoice_threads.max(1);
                Some(Arc::new(
                    SenseVoice::new(sherpa.clone(), c).map_err(engine_err)?,
                ))
            }
            _ => None,
        };
        let mut vad = VadConfig::new(&config.vad_model, config.pause_ms);
        if config.max_sentence_seconds > 0.0 {
            vad.max_speech = config.max_sentence_seconds;
        }
        core_llama::init_backend(lib_dir.as_deref());
        let mut mc = ModelConfig::new(&config.translator_model);
        if config.translator_ctx > 0 {
            mc.n_ctx = config.translator_ctx;
        }
        if config.translator_threads > 0 {
            mc.threads = config.translator_threads;
        }
        let translator = Arc::new(LlamaModel::load(&mc).map_err(engine_err)?);
        Ok(Arc::new(Self {
            engines: FluidEngines {
                sherpa,
                streaming,
                vad,
                final_asr,
                translator,
            },
        }))
    }

    /// Compute devices llama.cpp picked, e.g. `CPU (ARMv8 i8mm)`.
    pub fn backend_summary(&self) -> String {
        core_llama::backend_summary()
    }

    /// Runs one translation (blocking; one at a time per model).
    pub fn translate(&self, request: FfiTranslateRequest) -> Result<FfiTranslation, CoreError> {
        let r = request;
        let user = hy_mt2_translation(&r.text, &r.source_lang, &r.target_lang, &terms(r.terms));
        let max_tokens = if r.max_tokens == 0 {
            (r.text.chars().count() as u32 * 3 + 48).clamp(64, 280)
        } else {
            r.max_tokens
        };
        let g = self
            .engines
            .translator
            .generate_with(
                &ChatPrompt::user(&user),
                &GenerateParams {
                    max_tokens,
                    temperature: 0.0,
                },
                &GenerateOptions {
                    assistant_prefix: &r.prefix,
                    draft: &r.guess,
                    ..Default::default()
                },
                &mut |_| {},
            )
            .map_err(engine_err)?;
        Ok(FfiTranslation {
            text: g.text,
            cancelled: g.cancelled,
            stats: (&g.stats).into(),
        })
    }

    /// Stops the running translation.
    pub fn cancel_translation(&self) {
        self.engines.translator.cancel();
    }

    /// Starts a fluid session; feed it with [`FluidSessionHandle::push_audio`].
    pub fn start_fluid(
        &self,
        options: FfiFluidOptions,
        listener: Box<dyn FluidListener>,
    ) -> Result<Arc<FluidSessionHandle>, CoreError> {
        let session = FluidSession::start(
            &self.engines,
            options.into(),
            Arc::new(ListenerSink(listener)),
        )
        .map_err(engine_err)?;
        Ok(Arc::new(FluidSessionHandle {
            inner: Mutex::new(Some(session)),
        }))
    }
}

#[derive(uniffi::Object)]
pub struct FluidSessionHandle {
    inner: Mutex<Option<FluidSession>>,
}

#[uniffi::export]
impl FluidSessionHandle {
    /// 16 kHz mono samples in [-1, 1]. Returns at once; ignored after finish/stop.
    pub fn push_audio(&self, pcm_16k: Vec<f32>) {
        if let Some(s) = self.inner.lock().unwrap().as_ref() {
            s.push_owned(pcm_16k);
        }
    }

    /// The same as 16-bit little-endian PCM bytes, as `AudioRecord` delivers them (a Kotlin
    /// `ByteArray` crosses the bridge without boxing every sample).
    pub fn push_pcm16(&self, pcm16le: Vec<u8>) {
        let (pairs, _) = pcm16le.as_chunks::<2>();
        let samples = pairs
            .iter()
            .map(|b| i16::from_le_bytes(*b) as f32 / 32768.0)
            .collect();
        self.push_audio(samples);
    }

    /// Ends the input and waits until the last sentence is translated.
    pub fn finish(&self) -> FfiFluidSummary {
        let session = self.inner.lock().unwrap().take();
        session.map(|s| s.finish().into()).unwrap_or_else(empty)
    }

    /// Stops now, dropping pending work.
    pub fn stop(&self) -> FfiFluidSummary {
        let session = self.inner.lock().unwrap().take();
        session.map(|s| s.stop().into()).unwrap_or_else(empty)
    }
}

fn empty() -> FfiFluidSummary {
    FluidSummary::default().into()
}
