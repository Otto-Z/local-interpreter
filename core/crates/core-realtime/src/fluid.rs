//! Fluid interpretation session: text and translation keep up with the speaker instead of
//! waiting for the end of each sentence.
//!
//! Three threads, fed by [`FluidSession::push`]:
//!
//! * **audio**: every 32 ms window goes to the streaming recognizer (partial source text), the
//!   Silero VAD (cuts at pauses) and the [`Splitter`] (the app's cuts of long sentences: short
//!   pauses after 5 s, forced at 8 s). Every few new words ([`FluidTrigger`], step from
//!   [`FluidPacer`]) the latest partial becomes the one pending incremental translation; a newer
//!   partial replaces it.
//! * **final recognition**: each finished sentence is recognised again on its own (SenseVoice when
//!   given, as the app does, otherwise the streaming model on the whole sentence). A piece that
//!   starts at a split gets the 0.6 s before the cut as context, and the words it repeats from the
//!   previous sentence are removed ([`strip_overlap`]).
//! * **translation**: sentence-end retranslations first, then the pending incremental one, held
//!   back while a cut is imminent (it would be thrown away). An incremental translation forces the
//!   stable start of the earlier ones ([`StablePrefix`]) as the reply prefix; with
//!   [`FluidOptions::guess`] it also offers the previous tail as a guess (speculative decoding,
//!   greedy, so the text never changes; off by default because verifying guesses was slower than
//!   decoding on the throttled tablet). Before every generation the translation thread and its
//!   llama.cpp compute threads are pinned to the performance cores again (MIUI resets masks).
//!
//! The session reports what to show through [`FluidSink`] events. Positions are in samples of the
//! 16 kHz input, counted from the first pushed sample, so the caller can measure latency against
//! its own clock (`li-bench fluid` does; the app knows when it pushed each chunk).

use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{self, TryRecvError};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use core_asr::{AsrStream, SenseVoice, Sherpa, StreamingAsr, Vad, VadConfig};
use core_live::{
    fluid_join, strip_overlap, words, FluidPacer, FluidTrigger, PacerChange, StablePrefix,
};
use core_llama::prompts::{hy_mt2_translation, terms_in, Term};
use core_llama::{ChatPrompt, GenerateOptions, GenerateParams, GenerateStats, LlamaModel};

use crate::cpu::{cpu_cap_ratio, performance_cpus, pin_current_thread, pin_threads_named};
use crate::splitter::{Split, SplitReason, Splitter, WINDOW};

/// Input sample rate (mono).
pub const SAMPLE_RATE: u32 = 16_000;
/// Token budget of one incremental translation (LiveController `FLUID_MAX_TOKENS`).
pub const FLUID_MAX_TOKENS: u32 = 96;
/// Name of the translation thread; llama.cpp's compute threads inherit it.
pub const TRANSLATE_THREAD: &str = "fluid-translate";

const W: usize = WINDOW as usize;
const RATE: u64 = SAMPLE_RATE as u64;
/// Input kept for splits, restarts and context (the app's `AudioRing`).
const RING_SAMPLES: usize = 20 * RATE as usize;
/// Context before a split given to the next piece's final recognition.
const SPLIT_CONTEXT: u64 = RATE * 6 / 10;
/// Pieces shorter than this (0.4 s) wait to be joined to the next one.
const MIN_SEGMENT: usize = 6_400;
/// A waiting fragment is recognised on its own after 2 s if it is at least this long (0.28 s).
const MIN_CARRY_FLUSH: usize = 4_480;
const CARRY_WAIT: u64 = 2 * RATE;
/// Pieces this quiet (RMS, also against the noise floor × 1.6) with no peak above 0.02 are
/// breaths or knocks (the app's "standard" noise profile).
const SEGMENT_FLOOR: f32 = 0.0038;
const SEGMENT_FLOOR_MULT: f32 = 1.6;
/// Non-speech windows (2.1 s) after which leftover streaming text is noise and is dropped.
const NOISE_RESET_WINDOWS: u32 = 65;
/// The streaming recognizer starts over after this much silence (keeps the stream short).
const IDLE_RESTART: u64 = 30 * RATE;
/// Longest an incremental translation waits for an imminent cut.
const MAX_HOLD: Duration = Duration::from_millis(1_500);

/// The loaded models a session runs on. Cheap to clone; several sessions may share them one after
/// another (one translation runs at a time per model).
#[derive(Clone)]
pub struct FluidEngines {
    pub sherpa: Arc<Sherpa>,
    pub streaming: Arc<StreamingAsr>,
    /// Sentence cutting; each session makes its own detector from this.
    pub vad: VadConfig,
    /// Recognises each finished sentence again; `None` reuses the streaming model.
    pub final_asr: Option<Arc<SenseVoice>>,
    pub translator: Arc<LlamaModel>,
}

#[derive(Debug, Clone)]
pub struct FluidOptions {
    /// Language codes; `None` guesses per sentence (Chinese if at least half the characters are
    /// CJK) and translates Chinese to English and everything else to Chinese.
    pub source_lang: Option<String>,
    pub target_lang: Option<String>,
    /// The course glossary. Each prompt gets the pairs that occur in its text (either side, at
    /// most [`core_llama::prompts::MAX_TERMS`]), as the app does.
    pub terms: Vec<Term>,
    /// Offer earlier translations as guesses (speculative decoding). Off by default: on the
    /// tablet only 23–49% of the guessed tokens were kept and checking them cost more than it
    /// saved, in the app and here.
    pub guess: bool,
    /// Let [`FluidPacer`] widen the word step while translations are slow, and hold incremental
    /// translations while a cut is imminent.
    pub tune: bool,
    /// Cut long sentences like the app ([`Splitter`]); otherwise only the VAD cuts.
    pub split: bool,
    /// Measured room noise level (RMS) to start the noise floor from.
    pub noise_floor: Option<f32>,
    /// New words between incremental translations, and the most the pacer may widen it to.
    pub step: u32,
    pub max_step: u32,
    /// Shortest time between two pacer changes.
    pub tune_gap_ms: i64,
    /// Pin the translation thread (and the llama.cpp threads it starts) to the performance cores.
    pub pin_translator: bool,
    /// Keep the streaming decode time of every chunk in the summary (benchmarks).
    pub keep_decode_times: bool,
}

impl Default for FluidOptions {
    fn default() -> Self {
        Self {
            source_lang: None,
            target_lang: None,
            terms: Vec::new(),
            guess: false,
            tune: true,
            split: true,
            noise_floor: None,
            step: 3,
            max_step: 5,
            tune_gap_ms: 6_000,
            pin_translator: true,
            keep_decode_times: false,
        }
    }
}

/// An incremental translation of the sentence still being spoken.
#[derive(Debug, Clone)]
pub struct Draft {
    pub sentence: u64,
    /// Increases with every incremental request of the session.
    pub seq: u64,
    /// Source words the translation covers.
    pub words: usize,
    pub text: String,
    /// Leading characters of `text` that later drafts keep (show them solid, the rest light).
    pub stable_chars: usize,
    /// Characters that were forced as the reply prefix.
    pub prefix_chars: usize,
    pub first_in_sentence: bool,
    /// Where the newest translated word ended in the input.
    pub last_word_sample: u64,
    /// Time from the request to the start of its translation, and the translation itself.
    pub wait: Duration,
    pub translate: Duration,
    pub first_piece: Option<Duration>,
    pub stats: GenerateStats,
}

/// The sentence-end retranslation that replaces a sentence's drafts.
#[derive(Debug, Clone)]
pub struct FinalTranslation {
    pub sentence: u64,
    pub source: String,
    pub text: String,
    /// The draft offered as the guess ("" when none).
    pub guess: String,
    pub speech_end_sample: u64,
    pub translate: Duration,
    pub stats: GenerateStats,
}

#[derive(Debug, Clone)]
pub enum FluidEvent {
    /// The streaming text of the current sentence changed. `grew` is true when it gained words.
    Source {
        sentence: u64,
        text: String,
        words: usize,
        grew: bool,
        last_word_sample: u64,
    },
    Draft(Draft),
    /// A sentence was cut; the next `Source` belongs to `sentence + 1`.
    SentenceEnd {
        sentence: u64,
        start_sample: u64,
        end_sample: u64,
        reason: CutReason,
    },
    /// The streaming text of `sentence` turned out to be noise (no sentence was cut from it):
    /// clear it. The next `Source` belongs to `sentence + 1`; no final comes for this one.
    SourceDropped {
        sentence: u64,
    },
    /// Final recognition of a finished sentence (replaces its streaming text).
    FinalSource {
        sentence: u64,
        text: String,
    },
    Final(FinalTranslation),
    /// An incremental translation was dropped half-way because its sentence ended.
    DraftDiscarded {
        sentence: u64,
        seq: u64,
    },
    StepChanged(PacerChange),
    Failed {
        sentence: u64,
        message: String,
    },
}

/// Why a sentence ended.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CutReason {
    /// The VAD heard a pause (400 ms by default), or the input ended.
    Pause,
    /// A shorter pause in a sentence longer than 5 s.
    LongSentence,
    /// 8 s without a pause.
    Forced,
}

/// Receives the session's events, on the session's threads: return quickly.
pub trait FluidSink: Send + Sync {
    fn on_event(&self, event: FluidEvent);
}

impl<F: Fn(FluidEvent) + Send + Sync> FluidSink for F {
    fn on_event(&self, event: FluidEvent) {
        self(event)
    }
}

#[derive(Debug, Clone, Default)]
pub struct FluidSummary {
    /// Sentences cut (all reasons).
    pub sentences: u64,
    /// Of those, cut by the VAD, at a short pause of a long sentence, and forced at 8 s.
    pub cuts_pause: u64,
    pub cuts_long: u64,
    pub cuts_forced: u64,
    /// Streaming texts dropped as noise ([`FluidEvent::SourceDropped`]).
    pub sources_dropped: u64,
    /// Samples processed.
    pub samples: u64,
    pub drafts: usize,
    /// Incremental translations cancelled at a sentence cut.
    pub drafts_discarded: usize,
    /// Incremental requests replaced by a newer one before they started.
    pub drafts_superseded: usize,
    /// Incremental requests held back because a cut was imminent.
    pub drafts_held: usize,
    /// Streaming decode time per processed chunk ([`FluidOptions::keep_decode_times`]).
    pub decode_times: Vec<Duration>,
    /// Cores the translation thread was pinned to (empty: not pinned).
    pub translator_cpus: Vec<usize>,
    /// Most threads pinned at once (the translation thread and llama.cpp's compute threads).
    pub translator_threads: usize,
    /// Times a pinned thread was found allowed on other cores before a generation (MIUI).
    pub translator_mask_drift: usize,
    /// Lowest CPU frequency cap seen, as a fraction of the maximum ([`cpu_cap_ratio`]).
    pub cpu_cap_min: Option<f32>,
}

struct IncJob {
    sentence: u64,
    seq: u64,
    text: String,
    words: usize,
    last_word_sample: u64,
    queued: Instant,
}

struct FinalJob {
    sentence: u64,
    text: String,
    speech_end: u64,
}

#[derive(Default)]
struct Queue {
    latest: Option<IncJob>,
    finals: VecDeque<FinalJob>,
    /// Final recognition has seen the last sentence (the audio thread has exited).
    asr_done: bool,
}

struct Pipe {
    queue: Mutex<Queue>,
    wake: Condvar,
    /// The sentence being spoken.
    sentence: AtomicU64,
    step: AtomicUsize,
    /// Finished sentences whose retranslation hasn't run yet; incremental work waits for them.
    finals_pending: AtomicUsize,
    /// A cut is imminent (set by the audio thread every window when tuning).
    cut_soon: AtomicBool,
    /// Expected time of an incremental translation (from the pacer), for `cut_soon`.
    expected_ms: AtomicU64,
    stop: AtomicBool,
    drafts: AtomicUsize,
    discarded: AtomicUsize,
    superseded: AtomicUsize,
    held: AtomicUsize,
}

impl Pipe {
    fn notify(&self) {
        self.wake.notify_all();
    }
}

#[derive(Default)]
struct AudioReport {
    sentences: u64,
    samples: u64,
    decode_times: Vec<Duration>,
    cuts: [u64; 3],
    dropped: u64,
}

#[derive(Default)]
struct TranslateReport {
    cpus: Vec<usize>,
    threads: usize,
    drift: usize,
    cap_min: Option<f32>,
}

/// A running fluid session. Dropping it stops it like [`stop`](Self::stop).
pub struct FluidSession {
    audio_tx: Option<mpsc::Sender<Vec<f32>>>,
    pipe: Arc<Pipe>,
    translator: Arc<LlamaModel>,
    audio: Option<JoinHandle<AudioReport>>,
    final_asr: Option<JoinHandle<()>>,
    translate: Option<JoinHandle<TranslateReport>>,
}

impl FluidSession {
    pub fn start(
        engines: &FluidEngines,
        options: FluidOptions,
        sink: Arc<dyn FluidSink>,
    ) -> core_asr::Result<Self> {
        let vad = Vad::new(engines.sherpa.clone(), &engines.vad)?;
        let stream = engines.streaming.stream()?;
        let step = options.step.max(1);
        let pipe = Arc::new(Pipe {
            queue: Mutex::new(Queue::default()),
            wake: Condvar::new(),
            sentence: AtomicU64::new(0),
            step: AtomicUsize::new(step as usize),
            finals_pending: AtomicUsize::new(0),
            cut_soon: AtomicBool::new(false),
            expected_ms: AtomicU64::new(900),
            stop: AtomicBool::new(false),
            drafts: AtomicUsize::new(0),
            discarded: AtomicUsize::new(0),
            superseded: AtomicUsize::new(0),
            held: AtomicUsize::new(0),
        });
        let options = Arc::new(options);
        let (audio_tx, audio_rx) = mpsc::channel::<Vec<f32>>();
        let (seg_tx, seg_rx) = mpsc::channel::<Segment>();

        let final_asr = {
            let pipe = pipe.clone();
            let sink = sink.clone();
            let streaming = engines.streaming.clone();
            let sense = engines.final_asr.clone();
            std::thread::Builder::new()
                .name("fluid-final-asr".into())
                .spawn(move || final_asr_loop(seg_rx, &pipe, &*sink, &streaming, sense.as_deref()))
                .expect("spawn fluid-final-asr")
        };
        let translate = {
            let pipe = pipe.clone();
            let sink = sink.clone();
            let model = engines.translator.clone();
            let options = options.clone();
            std::thread::Builder::new()
                .name(TRANSLATE_THREAD.into())
                .spawn(move || translate_loop(&pipe, &*sink, &model, &options))
                .expect("spawn fluid-translate")
        };
        let audio = {
            let pipe = pipe.clone();
            let state = AudioLoop {
                rx: audio_rx,
                seg_tx,
                streaming: engines.streaming.clone(),
                vad,
                stream,
                keep_decode_times: options.keep_decode_times,
                split: options.split,
                tune: options.tune,
                splitter: Splitter::new(options.noise_floor),
                ring: Ring::new(RING_SAMPLES),
                pending: Vec::with_capacity(W * 4),
                stream_start: 0,
                sentence: 0,
                carry: None,
                split_cut_at: None,
                non_speech: 0,
                last_text: String::new(),
                last_words: 0,
                report: AudioReport::default(),
            };
            std::thread::Builder::new()
                .name("fluid-audio".into())
                .spawn(move || state.run(&pipe, &*sink))
                .expect("spawn fluid-audio")
        };
        Ok(Self {
            audio_tx: Some(audio_tx),
            pipe,
            translator: engines.translator.clone(),
            audio: Some(audio),
            final_asr: Some(final_asr),
            translate: Some(translate),
        })
    }

    /// Queues 16 kHz mono audio. Never blocks; if the session falls behind, it processes the
    /// backlog in one go at its next step.
    pub fn push(&self, samples: &[f32]) {
        self.push_owned(samples.to_vec());
    }

    pub fn push_owned(&self, samples: Vec<f32>) {
        if samples.is_empty() {
            return;
        }
        if let Some(tx) = &self.audio_tx {
            let _ = tx.send(samples);
        }
    }

    /// Ends the input: the last sentence is cut, recognised and translated before this returns.
    pub fn finish(mut self) -> FluidSummary {
        self.shutdown(false)
    }

    /// Stops now: audio not processed yet and pending translations are dropped, a running
    /// translation is cancelled.
    pub fn stop(mut self) -> FluidSummary {
        self.shutdown(true)
    }

    fn shutdown(&mut self, stop: bool) -> FluidSummary {
        if stop {
            self.pipe.stop.store(true, Ordering::SeqCst);
            self.translator.cancel();
            self.pipe.notify();
        }
        self.audio_tx = None;
        let report = self
            .audio
            .take()
            .and_then(|h| h.join().ok())
            .unwrap_or_default();
        if let Some(h) = self.final_asr.take() {
            let _ = h.join();
        }
        let tr = self
            .translate
            .take()
            .and_then(|h| h.join().ok())
            .unwrap_or_default();
        FluidSummary {
            sentences: report.sentences,
            cuts_pause: report.cuts[0],
            cuts_long: report.cuts[1],
            cuts_forced: report.cuts[2],
            sources_dropped: report.dropped,
            samples: report.samples,
            drafts: self.pipe.drafts.load(Ordering::SeqCst),
            drafts_discarded: self.pipe.discarded.load(Ordering::SeqCst),
            drafts_superseded: self.pipe.superseded.load(Ordering::SeqCst),
            drafts_held: self.pipe.held.load(Ordering::SeqCst),
            decode_times: report.decode_times,
            translator_cpus: tr.cpus,
            translator_threads: tr.threads,
            translator_mask_drift: tr.drift,
            cpu_cap_min: tr.cap_min,
        }
    }
}

impl Drop for FluidSession {
    fn drop(&mut self) {
        if self.audio.is_some() || self.final_asr.is_some() || self.translate.is_some() {
            self.shutdown(true);
        }
    }
}

/// A finished sentence on its way to final recognition.
struct Segment {
    sentence: u64,
    end: u64,
    /// Audio of the sentence, after `context` samples heard before it (for words at a split).
    samples: Vec<f32>,
    context: usize,
}

/// The last seconds of input, addressed by absolute sample position.
struct Ring {
    buf: VecDeque<f32>,
    start: u64,
    cap: usize,
}

impl Ring {
    fn new(cap: usize) -> Self {
        Self {
            buf: VecDeque::with_capacity(cap),
            start: 0,
            cap,
        }
    }

    fn push(&mut self, samples: &[f32]) {
        self.buf.extend(samples.iter().copied());
        let excess = self.buf.len().saturating_sub(self.cap);
        if excess > 0 {
            self.buf.drain(..excess);
            self.start += excess as u64;
        }
    }

    fn end(&self) -> u64 {
        self.start + self.buf.len() as u64
    }

    fn copy(&self, from: u64, to: u64) -> Vec<f32> {
        let from = from.clamp(self.start, self.end());
        let to = to.clamp(from, self.end());
        self.buf
            .range((from - self.start) as usize..(to - self.start) as usize)
            .copied()
            .collect()
    }
}

/// A fragment shorter than [`MIN_SEGMENT`] waiting to be joined to the next piece.
struct Carry {
    start: u64,
    samples: Vec<f32>,
    /// Input position when it was set aside.
    since: u64,
}

fn rms(x: &[f32]) -> f32 {
    if x.is_empty() {
        return 0.0;
    }
    (x.iter().map(|v| v * v).sum::<f32>() / x.len() as f32).sqrt()
}

fn peak(x: &[f32]) -> f32 {
    x.iter().fold(0.0, |m, v| m.max(v.abs()))
}

/// The streaming recognizer could not be restarted; the session can't go on.
struct Broken;

struct AudioLoop {
    rx: mpsc::Receiver<Vec<f32>>,
    seg_tx: mpsc::Sender<Segment>,
    streaming: Arc<StreamingAsr>,
    vad: Vad,
    stream: AsrStream,
    keep_decode_times: bool,
    split: bool,
    tune: bool,
    splitter: Splitter,
    ring: Ring,
    /// Input not yet a whole window.
    pending: Vec<f32>,
    /// Where the current streaming text starts.
    stream_start: u64,
    sentence: u64,
    carry: Option<Carry>,
    /// The last split: the piece starting there gets context from before it.
    split_cut_at: Option<u64>,
    non_speech: u32,
    last_text: String,
    last_words: usize,
    report: AudioReport,
}

impl AudioLoop {
    fn run(mut self, pipe: &Pipe, sink: &dyn FluidSink) -> AudioReport {
        let mut seq: u64 = 0;
        let mut trigger = FluidTrigger::new();
        let mut closed = false;
        loop {
            let mut chunk = match self.rx.recv() {
                Ok(c) => c,
                Err(_) => {
                    closed = true;
                    Vec::new()
                }
            };
            while !closed {
                match self.rx.try_recv() {
                    Ok(more) => chunk.extend_from_slice(&more),
                    Err(TryRecvError::Empty) => break,
                    Err(TryRecvError::Disconnected) => closed = true,
                }
            }
            if pipe.stop.load(Ordering::SeqCst) {
                break;
            }
            self.pending.extend_from_slice(&chunk);
            let full = self.pending.len() / W * W;
            if full > 0 {
                let windows: Vec<f32> = self.pending.drain(..full).collect();
                for w in windows.as_chunks::<W>().0 {
                    if self.window(w, pipe, sink).is_err() {
                        return self.finish_report();
                    }
                }
            }
            if closed && !self.pending.is_empty() {
                let rest = std::mem::take(&mut self.pending);
                self.vad.accept(&rest);
                self.accept_stream(&rest, sink);
                self.ring.push(&rest);
            }
            let took = self.stream.decode();
            if self.keep_decode_times {
                self.report.decode_times.push(took);
            }
            let r = self.stream.result();
            if r.text != self.last_text {
                self.last_text.clone_from(&r.text);
                let n = words(&r.text);
                let last_word_sample = self.stream_start
                    + (r.last_token_at().unwrap_or(0.0) as f64 * SAMPLE_RATE as f64) as u64;
                let grew = n > self.last_words;
                self.last_words = n;
                sink.on_event(FluidEvent::Source {
                    sentence: self.sentence,
                    text: r.text.clone(),
                    words: n,
                    grew,
                    last_word_sample,
                });
                let step = pipe.step.load(Ordering::SeqCst);
                if let Some(w) = trigger.on_partial(self.sentence, &r.text, step) {
                    seq += 1;
                    let mut q = pipe.queue.lock().unwrap();
                    if q.latest.is_some() {
                        pipe.superseded.fetch_add(1, Ordering::SeqCst);
                    }
                    q.latest = Some(IncJob {
                        sentence: self.sentence,
                        seq,
                        text: r.text,
                        words: w,
                        last_word_sample,
                        queued: Instant::now(),
                    });
                    pipe.notify();
                }
            }
            if closed {
                // The last sentence ends with the input.
                self.vad.flush();
                pipe.cut_soon.store(false, Ordering::SeqCst);
                let _ = self.drain_vad(true, pipe, sink);
                break;
            }
        }
        self.finish_report()
    }

    fn finish_report(mut self) -> AudioReport {
        self.report.sentences = self.report.cuts.iter().sum();
        self.report.samples = self.ring.end();
        self.report
    }

    fn accept_stream(&mut self, samples: &[f32], sink: &dyn FluidSink) {
        if let Err(e) = self.stream.accept(samples) {
            sink.on_event(FluidEvent::Failed {
                sentence: self.sentence,
                message: e.to_string(),
            });
        }
    }

    /// One 32 ms window: recognizers, levels, and every kind of cut.
    fn window(&mut self, w: &[f32; W], pipe: &Pipe, sink: &dyn FluidSink) -> Result<(), Broken> {
        self.vad.accept(w);
        self.accept_stream(w, sink);
        self.ring.push(w);
        let speech = self.vad.is_speech();
        self.splitter.on_window(rms(w), speech);
        self.non_speech = if speech { 0 } else { self.non_speech + 1 };
        if self.tune {
            let expected = pipe.expected_ms.load(Ordering::Relaxed);
            let soon = self.splitter.cut_soon(expected, self.split).is_some();
            pipe.cut_soon.store(soon, Ordering::SeqCst);
        }
        let cut = self.drain_vad(false, pipe, sink)?;
        if cut == 0 && self.split {
            if let Some(s) = self.splitter.split(speech) {
                self.cut_split(s, pipe, sink)?;
            }
        }
        // Streaming text left 2 s after the last speech came from audio no sentence was cut from
        // (too short or too quiet): noise. A long silence just restarts the stream.
        let fed = self.ring.end();
        if self.non_speech >= NOISE_RESET_WINDOWS
            && self.carry.is_none()
            && (!self.last_text.is_empty() || fed - self.stream_start > IDLE_RESTART)
        {
            let noise = !self.last_text.is_empty();
            self.restart_stream(fed, sink)?;
            if noise {
                sink.on_event(FluidEvent::SourceDropped {
                    sentence: self.sentence,
                });
                self.report.dropped += 1;
                self.next_sentence(pipe);
            }
        }
        Ok(())
    }

    /// Takes the VAD's finished utterances (the app's `drainSegments`): skips what a split
    /// already sent, drops breaths and knocks, joins fragments under 0.4 s to the next piece.
    /// Returns how many sentences were cut.
    fn drain_vad(
        &mut self,
        flush: bool,
        pipe: &Pipe,
        sink: &dyn FluidSink,
    ) -> Result<usize, Broken> {
        let min_rms = SEGMENT_FLOOR.max(self.splitter.noise_floor() * SEGMENT_FLOOR_MULT);
        let fed = self.ring.end();
        let mut batch: Vec<(u64, Vec<f32>)> = Vec::new();
        while let Some(seg) = self.vad.pop() {
            let mut start = seg.start.max(0) as u64;
            let mut samples = seg.samples;
            let end = start + samples.len() as u64;
            let committed = self.splitter.committed();
            if end <= committed {
                continue;
            }
            if start < committed {
                samples.drain(..(committed - start) as usize);
                start = committed;
            }
            self.splitter.commit(end);
            if rms(&samples) < min_rms && peak(&samples) < 0.02 {
                continue;
            }
            let (start, samples) = match self.carry.take() {
                Some(c) => {
                    let mut joined = c.samples;
                    joined.extend_from_slice(&samples);
                    (c.start, joined)
                }
                None => (start, samples),
            };
            if samples.len() < MIN_SEGMENT && !flush {
                self.carry = Some(Carry {
                    start,
                    samples,
                    since: fed,
                });
                continue;
            }
            batch.push((start, samples));
        }
        if self
            .carry
            .as_ref()
            .is_some_and(|c| flush || fed.saturating_sub(c.since) >= CARRY_WAIT)
        {
            let c = self.carry.take().unwrap();
            if c.samples.len() >= MIN_CARRY_FLUSH
                && (rms(&c.samples) >= min_rms || peak(&c.samples) >= 0.025)
            {
                batch.push((c.start, c.samples));
            }
        }
        let n = batch.len();
        for (start, samples) in batch {
            self.cut(start, samples, CutReason::Pause, pipe, sink)?;
        }
        Ok(n)
    }

    /// Sends `start..cut` of the sentence still being spoken (`maybeSplitLong`).
    fn cut_split(&mut self, s: Split, pipe: &Pipe, sink: &dyn FluidSink) -> Result<(), Broken> {
        let mut piece = self.ring.copy(s.start, s.cut);
        let mut start = s.start;
        if let Some(c) = self.carry.take() {
            let mut joined = c.samples;
            joined.extend_from_slice(&piece);
            piece = joined;
            start = c.start;
        }
        self.splitter.commit(s.cut);
        let reason = match s.reason {
            SplitReason::Pause => CutReason::LongSentence,
            SplitReason::Forced => CutReason::Forced,
        };
        self.cut(start, piece, reason, pipe, sink)?;
        self.split_cut_at = Some(s.cut);
        Ok(())
    }

    /// Ends a sentence: final recognition and retranslation, and the streaming text restarts at
    /// its end with what was heard since.
    fn cut(
        &mut self,
        start: u64,
        samples: Vec<f32>,
        reason: CutReason,
        pipe: &Pipe,
        sink: &dyn FluidSink,
    ) -> Result<(), Broken> {
        let end = start + samples.len() as u64;
        let context = if self.split_cut_at == Some(start) && !samples.is_empty() {
            self.ring.copy(start.saturating_sub(SPLIT_CONTEXT), start)
        } else {
            Vec::new()
        };
        self.split_cut_at = None;
        self.report.cuts[reason as usize] += 1;
        pipe.finals_pending.fetch_add(1, Ordering::SeqCst);
        sink.on_event(FluidEvent::SentenceEnd {
            sentence: self.sentence,
            start_sample: start,
            end_sample: end,
            reason,
        });
        let context_len = context.len();
        let audio = if context_len > 0 {
            let mut a = context;
            a.extend_from_slice(&samples);
            a
        } else {
            samples
        };
        let _ = self.seg_tx.send(Segment {
            sentence: self.sentence,
            end,
            samples: audio,
            context: context_len,
        });
        self.next_sentence(pipe);
        if end > self.stream_start {
            self.restart_stream(end, sink)?;
        }
        Ok(())
    }

    fn next_sentence(&mut self, pipe: &Pipe) {
        self.sentence += 1;
        pipe.sentence.store(self.sentence, Ordering::SeqCst);
        pipe.notify();
    }

    fn restart_stream(&mut self, at: u64, sink: &dyn FluidSink) -> Result<(), Broken> {
        match self.streaming.stream() {
            Ok(s) => self.stream = s,
            Err(e) => {
                sink.on_event(FluidEvent::Failed {
                    sentence: self.sentence,
                    message: e.to_string(),
                });
                return Err(Broken);
            }
        }
        self.stream_start = at.clamp(self.ring.start, self.ring.end());
        let heard = self.ring.copy(self.stream_start, self.ring.end());
        if !heard.is_empty() {
            self.accept_stream(&heard, sink);
        }
        self.last_text.clear();
        self.last_words = 0;
        Ok(())
    }
}

fn final_asr_loop(
    rx: mpsc::Receiver<Segment>,
    pipe: &Pipe,
    sink: &dyn FluidSink,
    streaming: &Arc<StreamingAsr>,
    sense: Option<&SenseVoice>,
) {
    // Final text of the previous sentence, to remove what a split piece repeats from it.
    let mut previous = String::new();
    for seg in rx {
        let text = if pipe.stop.load(Ordering::SeqCst) {
            String::new()
        } else {
            let r = match sense {
                Some(sv) => sv.transcribe(&seg.samples).map(|r| r.text),
                None => streaming.stream().and_then(|mut s| {
                    s.accept(&seg.samples)?;
                    s.finish();
                    s.decode();
                    Ok(s.result().text)
                }),
            };
            match r {
                Ok(t) => t,
                Err(e) => {
                    sink.on_event(FluidEvent::Failed {
                        sentence: seg.sentence,
                        message: e.to_string(),
                    });
                    String::new()
                }
            }
        };
        let mut text = text.trim().to_owned();
        if seg.context > 0 && !text.is_empty() {
            text = strip_overlap(&previous, &text).0;
        }
        if !text.is_empty() {
            previous.clone_from(&text);
            sink.on_event(FluidEvent::FinalSource {
                sentence: seg.sentence,
                text: text.clone(),
            });
        }
        let mut q = pipe.queue.lock().unwrap();
        if text.is_empty() {
            pipe.finals_pending.fetch_sub(1, Ordering::SeqCst);
        } else {
            q.finals.push_back(FinalJob {
                sentence: seg.sentence,
                text,
                speech_end: seg.end,
            });
        }
        pipe.notify();
    }
    pipe.queue.lock().unwrap().asr_done = true;
    pipe.notify();
}

/// Guesses Chinese when the text has at least as many CJK ideographs as Latin words (an English
/// term inside a Chinese sentence doesn't flip it).
pub fn guess_lang(text: &str) -> &'static str {
    let cjk = text
        .chars()
        .filter(|c| ('\u{4e00}'..='\u{9fff}').contains(c))
        .count();
    let latin_words = text
        .split(|c: char| !c.is_ascii_alphanumeric())
        .filter(|w| w.chars().any(|c| c.is_ascii_alphabetic()))
        .count();
    if cjk > 0 && cjk >= latin_words {
        "zh"
    } else {
        "en"
    }
}

fn langs(options: &FluidOptions, text: &str) -> (String, String) {
    let src = options
        .source_lang
        .clone()
        .unwrap_or_else(|| guess_lang(text).to_owned());
    let tgt = options.target_lang.clone().unwrap_or_else(|| {
        if src == "zh" {
            "en".into()
        } else {
            "zh".into()
        }
    });
    (src, tgt)
}

enum Work {
    Final(FinalJob),
    Inc(IncJob),
}

/// Next job: retranslations first; incremental work waits while one is pending, and (when
/// `hold`) for up to [`MAX_HOLD`] while a cut is imminent: started now, it would be thrown away
/// at the cut (`held` keeps when the current wait began).
fn next_work(pipe: &Pipe, hold: bool, held: &mut Option<Instant>) -> Option<Work> {
    let mut q = pipe.queue.lock().unwrap();
    loop {
        if pipe.stop.load(Ordering::SeqCst) {
            return None;
        }
        if let Some(f) = q.finals.pop_front() {
            return Some(Work::Final(f));
        }
        let mut waiting = false;
        if pipe.finals_pending.load(Ordering::SeqCst) == 0 && q.latest.is_some() {
            if hold
                && pipe.cut_soon.load(Ordering::SeqCst)
                && held.is_none_or(|t| t.elapsed() < MAX_HOLD)
            {
                if held.is_none() {
                    *held = Some(Instant::now());
                    pipe.held.fetch_add(1, Ordering::SeqCst);
                }
                waiting = true;
            } else {
                *held = None;
                return q.latest.take().map(Work::Inc);
            }
        }
        if q.asr_done && q.finals.is_empty() {
            return None;
        }
        // The audio thread doesn't signal when `cut_soon` clears: look again soon while holding.
        let wait = if waiting { 20 } else { 50 };
        q = pipe
            .wake
            .wait_timeout(q, Duration::from_millis(wait))
            .unwrap()
            .0;
    }
}

fn translate_loop(
    pipe: &Pipe,
    sink: &dyn FluidSink,
    model: &LlamaModel,
    options: &FluidOptions,
) -> TranslateReport {
    let mut report = TranslateReport::default();
    let mut cpus = if options.pin_translator {
        performance_cpus()
    } else {
        Vec::new()
    };
    if !pin_current_thread(&cpus) {
        cpus.clear();
    }
    report.cpus.clone_from(&cpus);
    let mut held: Option<Instant> = None;
    let mut cap_checked: Option<Instant> = None;
    let started = Instant::now();
    let mut prefix = StablePrefix::new();
    let mut prefix_sentence = u64::MAX;
    let mut prev_tail = String::new();
    let mut last_display: HashMap<u64, String> = HashMap::new();
    let mut pacer = FluidPacer::new(options.step.max(1), options.max_step, options.tune_gap_ms);
    while let Some(work) = next_work(pipe, options.tune, &mut held) {
        // MIUI rewrites affinity masks under load: pin this thread and llama.cpp's compute
        // threads (which carry its name) again before every generation.
        if !cpus.is_empty() {
            let r = pin_threads_named(TRANSLATE_THREAD, &cpus);
            report.threads = report.threads.max(r.threads);
            report.drift += r.drifted;
        }
        if cap_checked.is_none_or(|t| t.elapsed() >= Duration::from_secs(2)) {
            cap_checked = Some(Instant::now());
            if let Some(r) = cpu_cap_ratio() {
                pacer.on_cap(r);
                report.cap_min = Some(report.cap_min.map_or(r, |m: f32| m.min(r)));
            }
        }
        match work {
            Work::Final(f) => {
                let (src, tgt) = langs(options, &f.text);
                let user =
                    hy_mt2_translation(&f.text, &src, &tgt, &terms_in(&f.text, &options.terms));
                let guess = last_display.remove(&f.sentence).unwrap_or_default();
                let t0 = Instant::now();
                let g = model.generate_with(
                    &ChatPrompt::user(&user),
                    &GenerateParams {
                        max_tokens: (f.text.chars().count() as u32 * 3 + 48).clamp(64, 280),
                        temperature: 0.0,
                    },
                    &GenerateOptions {
                        draft: if options.guess { &guess } else { "" },
                        ..Default::default()
                    },
                    &mut |_| {
                        if pipe.stop.load(Ordering::Relaxed) {
                            model.cancel();
                        }
                    },
                );
                pipe.finals_pending.fetch_sub(1, Ordering::SeqCst);
                last_display.retain(|&s, _| s > f.sentence);
                match g {
                    Ok(g) if !g.cancelled => sink.on_event(FluidEvent::Final(FinalTranslation {
                        sentence: f.sentence,
                        source: f.text,
                        text: g.text.trim().to_owned(),
                        guess: if options.guess { guess } else { String::new() },
                        speech_end_sample: f.speech_end,
                        translate: t0.elapsed(),
                        stats: g.stats,
                    })),
                    Ok(_) => {}
                    Err(e) => sink.on_event(FluidEvent::Failed {
                        sentence: f.sentence,
                        message: e.to_string(),
                    }),
                }
            }
            Work::Inc(job) => {
                if job.sentence != pipe.sentence.load(Ordering::SeqCst) {
                    pipe.superseded.fetch_add(1, Ordering::SeqCst);
                    continue;
                }
                let first_in_sentence = job.sentence != prefix_sentence;
                if first_in_sentence {
                    prefix.reset();
                    prefix_sentence = job.sentence;
                    prev_tail.clear();
                }
                let stable = prefix.stable().to_owned();
                let (src, tgt) = langs(options, &job.text);
                let user =
                    hy_mt2_translation(&job.text, &src, &tgt, &terms_in(&job.text, &options.terms));
                let wait = job.queued.elapsed();
                let t0 = Instant::now();
                let mut first: Option<Duration> = None;
                let g = model.generate_with(
                    &ChatPrompt::user(&user),
                    &GenerateParams {
                        max_tokens: FLUID_MAX_TOKENS,
                        temperature: 0.0,
                    },
                    &GenerateOptions {
                        assistant_prefix: &stable,
                        draft: if options.guess { &prev_tail } else { "" },
                        ..Default::default()
                    },
                    &mut |_| {
                        first.get_or_insert(t0.elapsed());
                        if pipe.sentence.load(Ordering::Relaxed) != job.sentence
                            || pipe.stop.load(Ordering::Relaxed)
                        {
                            model.cancel();
                        }
                    },
                );
                let took = t0.elapsed();
                let g = match g {
                    Ok(g) => g,
                    Err(e) => {
                        sink.on_event(FluidEvent::Failed {
                            sentence: job.sentence,
                            message: e.to_string(),
                        });
                        continue;
                    }
                };
                if g.cancelled || pipe.sentence.load(Ordering::SeqCst) != job.sentence {
                    pipe.discarded.fetch_add(1, Ordering::SeqCst);
                    sink.on_event(FluidEvent::DraftDiscarded {
                        sentence: job.sentence,
                        seq: job.seq,
                    });
                    continue;
                }
                let tail = g.text.trim();
                if tail.is_empty() && stable.is_empty() {
                    continue;
                }
                let display = fluid_join(&stable, tail);
                let new_stable = prefix.update(&display).to_owned();
                prev_tail = display
                    .strip_prefix(new_stable.as_str())
                    .unwrap_or("")
                    .to_owned();
                last_display.insert(job.sentence, display.clone());
                // The first request of a sentence has no reusable prefix; it would skew the pacer.
                if options.tune && !first_in_sentence {
                    if let Some(c) = pacer.on_translate(
                        took.as_millis() as u64,
                        started.elapsed().as_millis() as i64,
                    ) {
                        sink.on_event(FluidEvent::StepChanged(c));
                    }
                    pipe.step.store(pacer.step() as usize, Ordering::SeqCst);
                    pipe.expected_ms
                        .store(pacer.expected_ms(), Ordering::Relaxed);
                }
                pipe.drafts.fetch_add(1, Ordering::SeqCst);
                sink.on_event(FluidEvent::Draft(Draft {
                    sentence: job.sentence,
                    seq: job.seq,
                    words: job.words,
                    stable_chars: new_stable.chars().count(),
                    prefix_chars: stable.chars().count(),
                    text: display,
                    first_in_sentence,
                    last_word_sample: job.last_word_sample,
                    wait,
                    translate: took,
                    first_piece: first,
                    stats: g.stats,
                }));
            }
        }
    }
    report
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn language_guess_follows_the_majority_script() {
        assert_eq!(guess_lang("今天我们讲矩阵"), "zh");
        assert_eq!(guess_lang("Today we talk about matrices."), "en");
        assert_eq!(guess_lang("我们用 Python 写"), "zh");
        assert_eq!(guess_lang("We call it 矩阵"), "en");
        assert_eq!(guess_lang("3.14"), "en");
        assert_eq!(guess_lang(""), "en");
    }

    #[test]
    fn languages_default_to_the_other_side() {
        let o = FluidOptions::default();
        assert_eq!(langs(&o, "你好"), ("zh".into(), "en".into()));
        assert_eq!(langs(&o, "hello"), ("en".into(), "zh".into()));
        let fixed = FluidOptions {
            source_lang: Some("en".into()),
            target_lang: Some("ja".into()),
            ..Default::default()
        };
        assert_eq!(langs(&fixed, "你好"), ("en".into(), "ja".into()));
    }
}
