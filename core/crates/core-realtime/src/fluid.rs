//! Fluid interpretation session: text and translation keep up with the speaker instead of
//! waiting for the end of each sentence.
//!
//! Three threads, fed by [`FluidSession::push`]:
//!
//! * **audio**: every chunk goes to the streaming recognizer (partial source text) and the Silero
//!   VAD (sentence cuts). Every few new words ([`FluidTrigger`], step from [`FluidPacer`]) the
//!   latest partial becomes the one pending incremental translation; a newer partial replaces it.
//! * **final recognition**: each finished sentence is recognised again on its own (SenseVoice when
//!   given, as the app does, otherwise the streaming model on the whole sentence).
//! * **translation**: sentence-end retranslations first, then the pending incremental one. An
//!   incremental translation forces the stable start of the earlier ones ([`StablePrefix`]) as the
//!   reply prefix and offers the previous tail as a guess (speculative decoding); a retranslation
//!   offers the last incremental translation as its guess. Greedy decoding, so a guess only ever
//!   saves time, never changes the text.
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
use core_live::{fluid_join, words, FluidPacer, FluidTrigger, PacerChange, StablePrefix};
use core_llama::prompts::{hy_mt2_translation, Term};
use core_llama::{ChatPrompt, GenerateOptions, GenerateParams, GenerateStats, LlamaModel};

use crate::cpu::{performance_cpus, pin_current_thread};

/// Input sample rate (mono).
pub const SAMPLE_RATE: u32 = 16_000;
/// Token budget of one incremental translation (LiveController `FLUID_MAX_TOKENS`).
pub const FLUID_MAX_TOKENS: u32 = 96;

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
    /// Glossary hints added to every prompt.
    pub terms: Vec<Term>,
    /// Offer earlier translations as guesses (speculative decoding).
    pub guess: bool,
    /// Let [`FluidPacer`] widen the word step while translations are slow.
    pub tune: bool,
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
            guess: true,
            tune: true,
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
    /// The VAD ended a sentence; the next `Source` belongs to `sentence + 1`.
    SentenceEnd {
        sentence: u64,
        start_sample: u64,
        end_sample: u64,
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
    /// Sentences the VAD cut.
    pub sentences: u64,
    /// Samples processed.
    pub samples: u64,
    pub drafts: usize,
    /// Incremental translations cancelled at a sentence cut.
    pub drafts_discarded: usize,
    /// Incremental requests replaced by a newer one before they started.
    pub drafts_superseded: usize,
    /// Streaming decode time per processed chunk ([`FluidOptions::keep_decode_times`]).
    pub decode_times: Vec<Duration>,
    /// Cores the translation thread was pinned to (empty: not pinned).
    pub translator_cpus: Vec<usize>,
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
    stop: AtomicBool,
    drafts: AtomicUsize,
    discarded: AtomicUsize,
    superseded: AtomicUsize,
}

impl Pipe {
    fn notify(&self) {
        self.wake.notify_all();
    }
}

struct AudioReport {
    sentences: u64,
    samples: u64,
    decode_times: Vec<Duration>,
}

/// A running fluid session. Dropping it stops it like [`stop`](Self::stop).
pub struct FluidSession {
    audio_tx: Option<mpsc::Sender<Vec<f32>>>,
    pipe: Arc<Pipe>,
    translator: Arc<LlamaModel>,
    audio: Option<JoinHandle<AudioReport>>,
    final_asr: Option<JoinHandle<()>>,
    translate: Option<JoinHandle<Vec<usize>>>,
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
            stop: AtomicBool::new(false),
            drafts: AtomicUsize::new(0),
            discarded: AtomicUsize::new(0),
            superseded: AtomicUsize::new(0),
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
                .name("fluid-translate".into())
                .spawn(move || translate_loop(&pipe, &*sink, &model, &options))
                .expect("spawn fluid-translate")
        };
        let audio = {
            let pipe = pipe.clone();
            // Audio since the last cut is kept to restart the streaming text there; a cut never
            // reaches further back than the longest sentence the VAD allows.
            let keep = ((engines.vad.max_speech.max(1.0) + 2.0) * SAMPLE_RATE as f32) as usize;
            let state = AudioLoop {
                rx: audio_rx,
                seg_tx,
                streaming: engines.streaming.clone(),
                vad,
                stream,
                keep,
                keep_decode_times: options.keep_decode_times,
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
        let report = self.audio.take().and_then(|h| h.join().ok());
        if let Some(h) = self.final_asr.take() {
            let _ = h.join();
        }
        let translator_cpus = self
            .translate
            .take()
            .and_then(|h| h.join().ok())
            .unwrap_or_default();
        let report = report.unwrap_or(AudioReport {
            sentences: 0,
            samples: 0,
            decode_times: Vec::new(),
        });
        FluidSummary {
            sentences: report.sentences,
            samples: report.samples,
            drafts: self.pipe.drafts.load(Ordering::SeqCst),
            drafts_discarded: self.pipe.discarded.load(Ordering::SeqCst),
            drafts_superseded: self.pipe.superseded.load(Ordering::SeqCst),
            decode_times: report.decode_times,
            translator_cpus,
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
    samples: Vec<f32>,
}

struct AudioLoop {
    rx: mpsc::Receiver<Vec<f32>>,
    seg_tx: mpsc::Sender<Segment>,
    streaming: Arc<StreamingAsr>,
    vad: Vad,
    stream: AsrStream,
    keep: usize,
    keep_decode_times: bool,
}

impl AudioLoop {
    fn run(mut self, pipe: &Pipe, sink: &dyn FluidSink) -> AudioReport {
        // Audio from `buf_start` on; the streaming text restarts from it at every cut.
        let mut buf: Vec<f32> = Vec::new();
        let mut buf_start: u64 = 0;
        let mut stream_start: u64 = 0;
        let mut fed: u64 = 0;
        let mut sentence: u64 = 0;
        let mut seq: u64 = 0;
        let mut last_text = String::new();
        let mut last_words = 0usize;
        let mut trigger = FluidTrigger::new();
        let mut decode_times = Vec::new();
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
            if !chunk.is_empty() {
                self.vad.accept(&chunk);
                if let Err(e) = self.stream.accept(&chunk) {
                    sink.on_event(FluidEvent::Failed {
                        sentence,
                        message: e.to_string(),
                    });
                }
                buf.extend_from_slice(&chunk);
                fed += chunk.len() as u64;
            }
            if closed {
                self.vad.flush();
                self.stream.finish();
            }
            let took = self.stream.decode();
            if self.keep_decode_times {
                decode_times.push(took);
            }
            let r = self.stream.result();
            if r.text != last_text {
                last_text.clone_from(&r.text);
                let n = words(&r.text);
                let last_word_sample = stream_start
                    + (r.last_token_at().unwrap_or(0.0) as f64 * SAMPLE_RATE as f64) as u64;
                let grew = n > last_words;
                last_words = n;
                sink.on_event(FluidEvent::Source {
                    sentence,
                    text: r.text.clone(),
                    words: n,
                    grew,
                    last_word_sample,
                });
                let step = pipe.step.load(Ordering::SeqCst);
                if let Some(w) = trigger.on_partial(sentence, &r.text, step) {
                    seq += 1;
                    let mut q = pipe.queue.lock().unwrap();
                    if q.latest.is_some() {
                        pipe.superseded.fetch_add(1, Ordering::SeqCst);
                    }
                    q.latest = Some(IncJob {
                        sentence,
                        seq,
                        text: r.text,
                        words: w,
                        last_word_sample,
                        queued: Instant::now(),
                    });
                    pipe.notify();
                }
            }
            // A cut sends the sentence to final recognition and retranslation; the streaming text
            // restarts at the cut with the audio heard since then.
            while let Some(seg) = self.vad.pop() {
                let start = seg.start.max(0) as u64;
                let end = start + seg.samples.len() as u64;
                pipe.finals_pending.fetch_add(1, Ordering::SeqCst);
                sink.on_event(FluidEvent::SentenceEnd {
                    sentence,
                    start_sample: start,
                    end_sample: end,
                });
                let _ = self.seg_tx.send(Segment {
                    sentence,
                    end,
                    samples: seg.samples,
                });
                sentence += 1;
                pipe.sentence.store(sentence, Ordering::SeqCst);
                pipe.notify();
                match self.streaming.stream() {
                    Ok(s) => self.stream = s,
                    Err(e) => {
                        sink.on_event(FluidEvent::Failed {
                            sentence,
                            message: e.to_string(),
                        });
                        return AudioReport {
                            sentences: sentence,
                            samples: fed,
                            decode_times,
                        };
                    }
                }
                stream_start = end.min(fed).max(buf_start);
                let from = (stream_start - buf_start) as usize;
                buf.drain(..from);
                buf_start = stream_start;
                if !buf.is_empty() {
                    let _ = self.stream.accept(&buf);
                }
                if closed {
                    self.stream.finish();
                }
                last_text.clear();
                last_words = 0;
            }
            if closed {
                break;
            }
            let excess = buf.len().saturating_sub(self.keep);
            if excess > 0 {
                buf.drain(..excess);
                buf_start += excess as u64;
            }
        }
        AudioReport {
            sentences: sentence,
            samples: fed,
            decode_times,
        }
    }
}

fn final_asr_loop(
    rx: mpsc::Receiver<Segment>,
    pipe: &Pipe,
    sink: &dyn FluidSink,
    streaming: &Arc<StreamingAsr>,
    sense: Option<&SenseVoice>,
) {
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
        let text = text.trim().to_owned();
        if !text.is_empty() {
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

fn next_work(pipe: &Pipe) -> Option<Work> {
    let mut q = pipe.queue.lock().unwrap();
    loop {
        if pipe.stop.load(Ordering::SeqCst) {
            return None;
        }
        if let Some(f) = q.finals.pop_front() {
            return Some(Work::Final(f));
        }
        // Incremental work waits while a sentence-end retranslation is pending.
        if pipe.finals_pending.load(Ordering::SeqCst) == 0 {
            if let Some(j) = q.latest.take() {
                return Some(Work::Inc(j));
            }
        }
        if q.asr_done && q.finals.is_empty() {
            return None;
        }
        q = pipe
            .wake
            .wait_timeout(q, Duration::from_millis(50))
            .unwrap()
            .0;
    }
}

/// Returns the cores the thread was pinned to.
fn translate_loop(
    pipe: &Pipe,
    sink: &dyn FluidSink,
    model: &LlamaModel,
    options: &FluidOptions,
) -> Vec<usize> {
    let mut cpus = if options.pin_translator {
        performance_cpus()
    } else {
        Vec::new()
    };
    if !pin_current_thread(&cpus) {
        cpus.clear();
    }
    let started = Instant::now();
    let mut prefix = StablePrefix::new();
    let mut prefix_sentence = u64::MAX;
    let mut prev_tail = String::new();
    let mut last_display: HashMap<u64, String> = HashMap::new();
    let mut pacer = FluidPacer::new(options.step.max(1), options.max_step, options.tune_gap_ms);
    while let Some(work) = next_work(pipe) {
        match work {
            Work::Final(f) => {
                let (src, tgt) = langs(options, &f.text);
                let user = hy_mt2_translation(&f.text, &src, &tgt, &options.terms);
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
                let user = hy_mt2_translation(&job.text, &src, &tgt, &options.terms);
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
    cpus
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
