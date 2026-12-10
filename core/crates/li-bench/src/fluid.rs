//! `li-bench fluid`: replays a recording through the Rust fluid pipeline in real time and
//! measures what the listener would see.
//!
//! * Audio is fed in 32 ms blocks at the recording's pace (or `--speed` times faster) into the
//!   streaming recognizer (partial source text) and the Silero VAD (sentence cuts).
//! * Every few new words (core-live `FluidTrigger` + `FluidPacer`) the latest partial is
//!   translated incrementally: the stable start of the previous translations (`StablePrefix`) is
//!   forced as the reply prefix, and the previous tail is offered as a guess (speculative decoding).
//! * At every VAD cut the finished sentence is recognised again on its own (SenseVoice with
//!   `--sensevoice`, as the app does, otherwise the streaming model) and translated in full,
//!   with the last incremental translation as the guess. That is the "replacement" the app shows.
//!
//! Times are reported in wall-clock milliseconds, measured from when a word was spoken (its token
//! timestamp) or a sentence ended (VAD cut point) to when the text would be on screen.

use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use core_asr::{
    read_wav, SenseVoice, SenseVoiceConfig, Sherpa, StreamingAsr, StreamingAsrConfig, Vad,
    VadConfig,
};
use core_live::{fluid_join, words, FluidPacer, FluidTrigger, StablePrefix};
use core_llama::prompts::hy_mt2_translation;
use core_llama::{ChatPrompt, GenerateOptions, GenerateParams, LlamaModel, ModelConfig};
use serde_json::json;

const BLOCK: usize = 512;
const RATE: f64 = 16_000.0;
/// Token budget of one incremental translation (LiveController FLUID_MAX_TOKENS).
const FLUID_MAX_TOKENS: u32 = 96;

struct FluidArgs {
    model: PathBuf,
    xasr: PathBuf,
    sensevoice: Option<PathBuf>,
    wav: Option<PathBuf>,
    vad: Option<PathBuf>,
    lib_dir: Option<PathBuf>,
    threads: i32,
    asr_threads: i32,
    speed: f64,
    src: Option<String>,
    tgt: Option<String>,
    draft: bool,
    tune: bool,
    step: u32,
    pause_ms: u32,
    max_sentence: f32,
    json: Option<PathBuf>,
    verbose: bool,
}

fn usage() -> ! {
    eprintln!(
        "usage: li-bench fluid --model FILE.gguf --xasr DIR [options]\n\
         \n\
         --xasr DIR             streaming model folder (x-asr 480ms / 160ms release)\n\
         --sensevoice DIR       final text per sentence from SenseVoice, as in the app\n\
         \x20                      (default: the streaming model re-decodes the sentence)\n\
         --wav FILE             16 kHz mono recording (default: test_zh.wav next to li-bench)\n\
         --vad FILE             silero_vad.onnx (default: next to li-bench)\n\
         --lib-dir DIR          folder with libllama/ggml and sherpa-onnx libraries\n\
         --threads N            translation threads (default 4)\n\
         --asr-threads N        streaming recognizer threads (default 1)\n\
         --speed X              feed audio X times faster than real time (default 1)\n\
         --src LANG --tgt LANG  languages (default: guessed from the text; zh<->en)\n\
         --no-draft             no speculative decoding (for A/B runs)\n\
         --no-tune              fixed step, no pacing by translation time\n\
         --step N               words per incremental translation (default 3)\n\
         --pause-ms N           VAD pause that ends a sentence (default 400)\n\
         --max-sentence S       VAD hard cut in seconds (default 8, like the app)\n\
         --json FILE            write every event and the summary as JSON\n\
         --verbose              print every update"
    );
    std::process::exit(2)
}

fn parse(mut it: impl Iterator<Item = String>) -> FluidArgs {
    let mut a = FluidArgs {
        model: PathBuf::new(),
        xasr: PathBuf::new(),
        sensevoice: None,
        wav: None,
        vad: None,
        lib_dir: None,
        threads: 4,
        asr_threads: 1,
        speed: 1.0,
        src: None,
        tgt: None,
        draft: true,
        tune: true,
        step: 3,
        pause_ms: 400,
        max_sentence: 8.0,
        json: None,
        verbose: false,
    };
    fn val(it: &mut dyn Iterator<Item = String>, name: &str) -> String {
        it.next().unwrap_or_else(|| {
            eprintln!("{name} needs a value");
            usage()
        })
    }
    while let Some(arg) = it.next() {
        match arg.as_str() {
            "--model" => a.model = val(&mut it, &arg).into(),
            "--xasr" => a.xasr = val(&mut it, &arg).into(),
            "--sensevoice" => a.sensevoice = Some(val(&mut it, &arg).into()),
            "--wav" => a.wav = Some(val(&mut it, &arg).into()),
            "--vad" => a.vad = Some(val(&mut it, &arg).into()),
            "--lib-dir" => a.lib_dir = Some(val(&mut it, &arg).into()),
            "--threads" => a.threads = val(&mut it, &arg).parse().unwrap_or_else(|_| usage()),
            "--asr-threads" => {
                a.asr_threads = val(&mut it, &arg).parse().unwrap_or_else(|_| usage())
            }
            "--speed" => a.speed = val(&mut it, &arg).parse().unwrap_or_else(|_| usage()),
            "--src" => a.src = Some(val(&mut it, &arg)),
            "--tgt" => a.tgt = Some(val(&mut it, &arg)),
            "--no-draft" => a.draft = false,
            "--no-tune" => a.tune = false,
            "--step" => a.step = val(&mut it, &arg).parse().unwrap_or_else(|_| usage()),
            "--pause-ms" => a.pause_ms = val(&mut it, &arg).parse().unwrap_or_else(|_| usage()),
            "--max-sentence" => {
                a.max_sentence = val(&mut it, &arg).parse().unwrap_or_else(|_| usage())
            }
            "--json" => a.json = Some(val(&mut it, &arg).into()),
            "--verbose" | "-v" => a.verbose = true,
            "--help" | "-h" => usage(),
            other => {
                eprintln!("unknown option {other}");
                usage()
            }
        }
    }
    if a.model.as_os_str().is_empty() || a.xasr.as_os_str().is_empty() || a.speed <= 0.0 {
        usage();
    }
    a
}

fn fail(msg: impl std::fmt::Display) -> ! {
    eprintln!("{msg}");
    std::process::exit(1)
}

fn beside_exe(name: &str) -> PathBuf {
    std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|d| d.join(name)))
        .unwrap_or_else(|| PathBuf::from(name))
}

/// Mostly CJK → Chinese, otherwise English.
fn guess_lang(text: &str) -> &'static str {
    let cjk = text
        .chars()
        .filter(|c| ('\u{4e00}'..='\u{9fff}').contains(c))
        .count();
    if cjk * 2 >= text.chars().filter(|c| !c.is_whitespace()).count().max(1) {
        "zh"
    } else {
        "en"
    }
}

/// Audio clock shared by the threads: where the "microphone" is now, in samples.
#[derive(Clone)]
struct Clock {
    start: Instant,
    speed: f64,
}

impl Clock {
    fn pos(&self) -> u64 {
        (self.start.elapsed().as_secs_f64() * RATE * self.speed) as u64
    }

    /// Wall-clock milliseconds since audio position `sample` was spoken.
    fn ms_since(&self, sample: u64) -> f64 {
        self.pos().saturating_sub(sample) as f64 / RATE * 1000.0 / self.speed
    }

    fn wait_until(&self, sample: u64) {
        let due = Duration::from_secs_f64(sample as f64 / RATE / self.speed);
        if let Some(left) = due.checked_sub(self.start.elapsed()) {
            std::thread::sleep(left);
        }
    }
}

struct IncJob {
    epoch: u64,
    seq: u64,
    text: String,
    words: usize,
    last_word_at: u64,
    queued: Instant,
}

struct FinalJob {
    epoch: u64,
    text: String,
    speech_end: u64,
}

#[derive(Default)]
struct Shared {
    latest: Option<IncJob>,
    finals: VecDeque<FinalJob>,
    audio_done: bool,
    asr_done: bool,
}

struct Pipe {
    shared: Mutex<Shared>,
    wake: Condvar,
    epoch: AtomicU64,
    step: AtomicUsize,
    finals_pending: AtomicUsize,
}

#[derive(Default)]
struct Stats {
    src_ms: Vec<f64>,
    tgt_ms: Vec<f64>,
    inc_ms: Vec<f64>,
    inc_first_ms: Vec<f64>,
    final_ms: Vec<f64>,
    final_gen_ms: Vec<f64>,
    final_tokens: usize,
    final_steps: usize,
    final_checked: usize,
    final_accepted: usize,
    inc_tokens: usize,
    inc_steps: usize,
    inc_checked: usize,
    inc_accepted: usize,
    wasted: usize,
    superseded: usize,
    step_changes: Vec<String>,
    events: Vec<serde_json::Value>,
}

fn pct(xs: &[f64], p: f64) -> f64 {
    if xs.is_empty() {
        return f64::NAN;
    }
    let mut v = xs.to_vec();
    v.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let idx = ((v.len() - 1) as f64 * p).round() as usize;
    v[idx]
}

fn trio(xs: &[f64]) -> String {
    format!(
        "{:>6.0} {:>6.0} {:>6.0}  (n={})",
        pct(xs, 0.5),
        pct(xs, 0.9),
        pct(xs, 1.0),
        xs.len()
    )
}

pub fn run(args: impl Iterator<Item = String>) {
    let a = parse(args);
    let lib_dir = a.lib_dir.clone().or_else(|| {
        let d = beside_exe("");
        d.join("libsherpa-onnx-c-api.so").is_file().then_some(d)
    });

    // ---- models
    let sherpa = Sherpa::load(lib_dir.as_deref()).unwrap_or_else(|e| fail(e));
    let mut xcfg = StreamingAsrConfig::from_dir(&a.xasr).unwrap_or_else(|e| fail(e));
    xcfg.threads = a.asr_threads;
    let asr = StreamingAsr::new(sherpa.clone(), xcfg).unwrap_or_else(|e| fail(e));
    let sense = a.sensevoice.as_ref().map(|d| {
        let mut c = SenseVoiceConfig::new(d.join("model.int8.onnx"), d.join("tokens.txt"));
        c.threads = 2;
        Arc::new(SenseVoice::new(sherpa.clone(), c).unwrap_or_else(|e| fail(e)))
    });
    let mut vcfg = VadConfig::new(
        a.vad
            .clone()
            .unwrap_or_else(|| beside_exe("silero_vad.onnx")),
        a.pause_ms,
    );
    vcfg.max_speech = a.max_sentence;
    let mut vad = Vad::new(sherpa.clone(), &vcfg).unwrap_or_else(|e| fail(e));

    core_llama::init_backend(lib_dir.as_deref());
    let mut mcfg = ModelConfig::new(&a.model);
    mcfg.n_ctx = 1536;
    mcfg.threads = a.threads;
    let model = Arc::new(LlamaModel::load(&mcfg).unwrap_or_else(|e| fail(e)));

    let wav = a.wav.clone().unwrap_or_else(|| beside_exe("test_zh.wav"));
    let (audio, rate) =
        read_wav(&wav).unwrap_or_else(|e| fail(format!("cannot read {}: {e}", wav.display())));
    if rate != 16000 {
        fail(format!("{} is {rate} Hz; need 16 kHz mono", wav.display()));
    }
    println!(
        "fluid: {} ({:.1}s) at {}x, model {}, {} threads, asr {} thread(s), draft={} tune={} step={}",
        wav.display(),
        audio.len() as f64 / RATE,
        a.speed,
        a.model.display(),
        a.threads,
        a.asr_threads,
        a.draft,
        a.tune,
        a.step
    );

    // Warm both models so the first sentence doesn't pay for loading pages.
    {
        let mut s = asr.stream().unwrap();
        s.accept(&audio[..audio.len().min(16000)]).unwrap();
        s.decode();
        let user = hy_mt2_translation("Hello.", "en", "zh", &[]);
        let _ = model.generate(
            &ChatPrompt::user(&user),
            &GenerateParams {
                max_tokens: 4,
                temperature: 0.0,
            },
            &mut |_| {},
        );
    }

    let pipe = Arc::new(Pipe {
        shared: Mutex::new(Shared::default()),
        wake: Condvar::new(),
        epoch: AtomicU64::new(0),
        step: AtomicUsize::new(a.step as usize),
        finals_pending: AtomicUsize::new(0),
    });
    let stats = Arc::new(Mutex::new(Stats::default()));
    let clock = Clock {
        start: Instant::now(),
        speed: a.speed,
    };
    let verbose = a.verbose;
    let src_fixed = a.src.clone();
    let tgt_fixed = a.tgt.clone();
    let langs = move |text: &str| -> (String, String) {
        let src = src_fixed
            .clone()
            .unwrap_or_else(|| guess_lang(text).to_string());
        let tgt = tgt_fixed.clone().unwrap_or_else(|| {
            if src == "zh" {
                "en".into()
            } else {
                "zh".into()
            }
        });
        (src, tgt)
    };

    // ---- final recognition thread (SenseVoice, or the streaming model on the whole sentence)
    let (seg_tx, seg_rx) = mpsc::channel::<(u64, u64, Vec<f32>)>();
    let final_asr = {
        let pipe = pipe.clone();
        let asr = asr.clone();
        std::thread::spawn(move || {
            for (epoch, end, samples) in seg_rx {
                let text = match &sense {
                    Some(sv) => sv.transcribe(&samples).map(|r| r.text).unwrap_or_default(),
                    None => {
                        let mut s = asr.stream().unwrap();
                        s.accept(&samples).unwrap();
                        s.finish();
                        s.decode();
                        s.result().text
                    }
                };
                let mut sh = pipe.shared.lock().unwrap();
                if text.trim().is_empty() {
                    pipe.finals_pending.fetch_sub(1, Ordering::SeqCst);
                } else {
                    sh.finals.push_back(FinalJob {
                        epoch,
                        text,
                        speech_end: end,
                    });
                }
                pipe.wake.notify_all();
            }
            pipe.shared.lock().unwrap().asr_done = true;
            pipe.wake.notify_all();
        })
    };

    // ---- translation thread
    let translator = {
        let pipe = pipe.clone();
        let stats = stats.clone();
        let model = model.clone();
        let clock = clock.clone();
        let draft_on = a.draft;
        let tune = a.tune;
        let langs = langs.clone();
        std::thread::spawn(move || {
            let mut prefix = StablePrefix::new();
            let mut prefix_epoch = u64::MAX;
            let mut prev_tail = String::new();
            let mut last_display: HashMap<u64, String> = HashMap::new();
            let mut pacer = FluidPacer::new(a.step, 5, 6_000);
            let mut done_seq = 0u64;
            loop {
                enum Work {
                    Final(FinalJob),
                    Inc(IncJob),
                }
                let work = {
                    let mut sh = pipe.shared.lock().unwrap();
                    loop {
                        if let Some(f) = sh.finals.pop_front() {
                            break Some(Work::Final(f));
                        }
                        // Incremental work waits while a sentence-end retranslation is pending.
                        if pipe.finals_pending.load(Ordering::SeqCst) == 0 {
                            if let Some(j) = sh.latest.take() {
                                if j.seq != done_seq {
                                    break Some(Work::Inc(j));
                                }
                            }
                        }
                        if sh.audio_done && sh.asr_done && sh.finals.is_empty() {
                            break None;
                        }
                        sh = pipe
                            .wake
                            .wait_timeout(sh, Duration::from_millis(50))
                            .unwrap()
                            .0;
                    }
                };
                let Some(work) = work else { break };
                match work {
                    Work::Final(f) => {
                        let (src, tgt) = langs(&f.text);
                        let user = hy_mt2_translation(&f.text, &src, &tgt, &[]);
                        let guess = if draft_on {
                            last_display.remove(&f.epoch).unwrap_or_default()
                        } else {
                            String::new()
                        };
                        let started = Instant::now();
                        let g = model.generate_with(
                            &ChatPrompt::user(&user),
                            &GenerateParams {
                                max_tokens: (f.text.chars().count() as u32 * 3 + 48).clamp(64, 280),
                                temperature: 0.0,
                            },
                            &GenerateOptions {
                                draft: &guess,
                                ..Default::default()
                            },
                            &mut |_| {},
                        );
                        pipe.finals_pending.fetch_sub(1, Ordering::SeqCst);
                        let Ok(g) = g else { continue };
                        let done_ms = clock.ms_since(f.speech_end);
                        let gen_ms = started.elapsed().as_secs_f64() * 1000.0;
                        let mut st = stats.lock().unwrap();
                        st.final_ms.push(done_ms);
                        st.final_gen_ms.push(gen_ms);
                        st.final_tokens += g.stats.generated_tokens;
                        st.final_steps += g.stats.decode_steps;
                        st.final_checked += g.stats.draft_checked;
                        st.final_accepted += g.stats.draft_accepted;
                        if verbose {
                            println!(
                                "[final e{}] {:.0}ms after speech end (translate {:.0}ms, {} tok in {} steps, guess {}/{}) {} => {}",
                                f.epoch, done_ms, gen_ms, g.stats.generated_tokens, g.stats.decode_steps,
                                g.stats.draft_accepted, g.stats.draft_checked, f.text, g.text.trim()
                            );
                        }
                        st.events.push(json!({
                            "type": "final", "epoch": f.epoch, "after_speech_end_ms": done_ms,
                            "translate_ms": gen_ms, "tokens": g.stats.generated_tokens,
                            "decode_steps": g.stats.decode_steps, "guess_checked": g.stats.draft_checked,
                            "guess_accepted": g.stats.draft_accepted, "draft": guess,
                            "src": f.text, "tgt": g.text.trim(),
                        }));
                    }
                    Work::Inc(job) => {
                        if job.epoch != pipe.epoch.load(Ordering::SeqCst) {
                            stats.lock().unwrap().superseded += 1;
                            continue;
                        }
                        let first_in_epoch = job.epoch != prefix_epoch;
                        if first_in_epoch {
                            prefix.reset();
                            prefix_epoch = job.epoch;
                            prev_tail.clear();
                        }
                        let skipped = job.seq.saturating_sub(done_seq + 1);
                        done_seq = job.seq;
                        let stable = prefix.stable().to_owned();
                        let (src, tgt) = langs(&job.text);
                        let user = hy_mt2_translation(&job.text, &src, &tgt, &[]);
                        let waited = job.queued.elapsed().as_secs_f64() * 1000.0;
                        let started = Instant::now();
                        let mut first: Option<f64> = None;
                        let g = model.generate_with(
                            &ChatPrompt::user(&user),
                            &GenerateParams {
                                max_tokens: FLUID_MAX_TOKENS,
                                temperature: 0.0,
                            },
                            &GenerateOptions {
                                assistant_prefix: &stable,
                                draft: if draft_on { &prev_tail } else { "" },
                                ..Default::default()
                            },
                            &mut |_| {
                                first.get_or_insert(started.elapsed().as_secs_f64() * 1000.0);
                                if pipe.epoch.load(Ordering::SeqCst) != job.epoch {
                                    model.cancel();
                                }
                            },
                        );
                        let ms = started.elapsed().as_secs_f64() * 1000.0;
                        let Ok(g) = g else { continue };
                        if g.cancelled || pipe.epoch.load(Ordering::SeqCst) != job.epoch {
                            stats.lock().unwrap().wasted += 1;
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
                        last_display.insert(job.epoch, display.clone());
                        let shown_ms = clock.ms_since(job.last_word_at);
                        let change = if tune && !first_in_epoch {
                            pacer.on_translate(ms as u64, clock.start.elapsed().as_millis() as i64)
                        } else {
                            None
                        };
                        if tune {
                            pipe.step.store(pacer.step() as usize, Ordering::SeqCst);
                        }
                        let mut st = stats.lock().unwrap();
                        st.tgt_ms.push(shown_ms);
                        st.superseded += skipped as usize;
                        if !first_in_epoch {
                            st.inc_ms.push(ms);
                            if let Some(f) = first {
                                st.inc_first_ms.push(f);
                            }
                        }
                        st.inc_tokens += g.stats.generated_tokens;
                        st.inc_steps += g.stats.decode_steps;
                        st.inc_checked += g.stats.draft_checked;
                        st.inc_accepted += g.stats.draft_accepted;
                        if let Some(c) = change {
                            st.step_changes.push(c.to_string());
                        }
                        if verbose {
                            println!(
                                "[inc e{} #{}] words={} shown {:.0}ms after the last word (wait {:.0}ms, translate {:.0}ms, lock {}→{} chars, guess {}/{}) {}",
                                job.epoch, job.seq, job.words, shown_ms, waited, ms,
                                stable.chars().count(), new_stable.chars().count(),
                                g.stats.draft_accepted, g.stats.draft_checked, display
                            );
                        }
                        st.events.push(json!({
                            "type": "incremental", "epoch": job.epoch, "seq": job.seq, "words": job.words,
                            "shown_after_word_ms": shown_ms, "wait_ms": waited, "translate_ms": ms,
                            "first_piece_ms": first, "prefix_chars": stable.chars().count(),
                            "guess_checked": g.stats.draft_checked, "guess_accepted": g.stats.draft_accepted,
                            "first_in_sentence": first_in_epoch, "display": display,
                        }));
                    }
                }
            }
        })
    };

    // ---- audio thread (this one): microphone pacing, VAD, streaming recognition
    let mut stream = asr.stream().unwrap_or_else(|e| fail(e));
    let mut stream_start: u64 = 0;
    let mut fed: u64 = 0;
    let mut epoch: u64 = 0;
    let mut seq: u64 = 0;
    let mut last_text = String::new();
    let mut last_words = 0usize;
    let mut trigger = FluidTrigger::new();
    let mut asr_ms = Vec::new();
    let mut segments = 0usize;
    let mut vad_done = false;
    let mut blocks = audio.chunks(BLOCK);
    loop {
        let block = blocks.next();
        match block {
            Some(b) => {
                clock.wait_until(fed + b.len() as u64);
                vad.accept(b);
                stream.accept(b).unwrap();
                fed += b.len() as u64;
            }
            None if !vad_done => {
                vad.flush();
                stream.finish();
                vad_done = true;
            }
            None => {}
        }
        let dec = stream.decode();
        asr_ms.push(dec.as_secs_f64() * 1000.0);
        let r = stream.result();
        if r.text != last_text {
            last_text = r.text.clone();
            let n = words(&r.text);
            let last_word_at =
                stream_start + (r.last_token_at().unwrap_or(0.0) as f64 * RATE) as u64;
            if n > last_words {
                let ms = clock.ms_since(last_word_at);
                let mut st = stats.lock().unwrap();
                st.src_ms.push(ms);
                if verbose {
                    println!("[src e{epoch}] {ms:.0}ms after the last word: {}", r.text);
                }
            }
            last_words = n;
            let step = pipe.step.load(Ordering::SeqCst);
            if let Some(w) = trigger.on_partial(epoch, &r.text, step) {
                seq += 1;
                let mut sh = pipe.shared.lock().unwrap();
                if sh.latest.is_some() {
                    stats.lock().unwrap().superseded += 1;
                }
                sh.latest = Some(IncJob {
                    epoch,
                    seq,
                    text: r.text.clone(),
                    words: w,
                    last_word_at,
                    queued: Instant::now(),
                });
                pipe.wake.notify_all();
            }
        }
        // Sentence cuts: the finished sentence goes to final recognition + full translation; the
        // streaming text restarts at the cut with the audio heard since then.
        while let Some(seg) = vad.pop() {
            segments += 1;
            let end = seg.start.max(0) as u64 + seg.samples.len() as u64;
            pipe.finals_pending.fetch_add(1, Ordering::SeqCst);
            seg_tx.send((epoch, end, seg.samples)).unwrap();
            epoch += 1;
            pipe.epoch.store(epoch, Ordering::SeqCst);
            stream = asr.stream().unwrap();
            stream_start = end.min(fed);
            stream
                .accept(&audio[stream_start as usize..fed as usize])
                .unwrap();
            if vad_done {
                stream.finish();
            }
            last_text.clear();
            last_words = 0;
        }
        if block.is_none() && vad_done {
            break;
        }
    }
    drop(seg_tx);
    pipe.shared.lock().unwrap().audio_done = true;
    pipe.wake.notify_all();
    final_asr.join().unwrap();
    translator.join().unwrap();

    // ---- report
    let st = stats.lock().unwrap();
    let ratio = |a: usize, b: usize| {
        if b == 0 {
            0.0
        } else {
            a as f64 / b as f64 * 100.0
        }
    };
    println!();
    println!("sentences (VAD cuts): {segments}");
    println!("                                      median    p90    max   (ms)");
    println!("word spoken  -> source on screen    {}", trio(&st.src_ms));
    println!("words spoken -> translation updated {}", trio(&st.tgt_ms));
    println!("speech end   -> full retranslation  {}", trio(&st.final_ms));
    println!("incremental translation time        {}", trio(&st.inc_ms));
    println!(
        "incremental first piece             {}",
        trio(&st.inc_first_ms)
    );
    println!(
        "full retranslation time             {}",
        trio(&st.final_gen_ms)
    );
    println!("streaming decode per block          {}", trio(&asr_ms));
    println!(
        "retranslations: {} tokens in {} decode steps; guessed {} / kept {} ({:.0}%)",
        st.final_tokens,
        st.final_steps,
        st.final_checked,
        st.final_accepted,
        ratio(st.final_accepted, st.final_checked)
    );
    println!(
        "incremental:    {} tokens in {} decode steps; guessed {} / kept {} ({:.0}%)",
        st.inc_tokens,
        st.inc_steps,
        st.inc_checked,
        st.inc_accepted,
        ratio(st.inc_accepted, st.inc_checked)
    );
    println!(
        "incremental translations discarded at a cut: {}, superseded before start: {}",
        st.wasted, st.superseded
    );
    for c in &st.step_changes {
        println!("step change: {c}");
    }

    if let Some(path) = &a.json {
        let summary = json!({
            "wav": wav.display().to_string(), "speed": a.speed, "model": a.model.display().to_string(),
            "threads": a.threads, "asr_threads": a.asr_threads, "draft": a.draft, "tune": a.tune,
            "sentences": segments,
            "src_ms": {"median": pct(&st.src_ms, 0.5), "p90": pct(&st.src_ms, 0.9), "max": pct(&st.src_ms, 1.0)},
            "tgt_ms": {"median": pct(&st.tgt_ms, 0.5), "p90": pct(&st.tgt_ms, 0.9), "max": pct(&st.tgt_ms, 1.0)},
            "final_ms": {"median": pct(&st.final_ms, 0.5), "p90": pct(&st.final_ms, 0.9), "max": pct(&st.final_ms, 1.0)},
            "final_translate_ms": {"median": pct(&st.final_gen_ms, 0.5), "max": pct(&st.final_gen_ms, 1.0)},
            "inc_translate_ms": {"median": pct(&st.inc_ms, 0.5), "max": pct(&st.inc_ms, 1.0)},
            "final_guess": {"checked": st.final_checked, "kept": st.final_accepted, "tokens": st.final_tokens, "steps": st.final_steps},
            "inc_guess": {"checked": st.inc_checked, "kept": st.inc_accepted, "tokens": st.inc_tokens, "steps": st.inc_steps},
            "wasted": st.wasted, "superseded": st.superseded, "step_changes": st.step_changes,
            "events": st.events,
        });
        std::fs::write(path, serde_json::to_string_pretty(&summary).unwrap())
            .unwrap_or_else(|e| fail(format!("cannot write {}: {e}", path.display())));
        println!("wrote {}", path.display());
    }
}
