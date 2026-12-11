//! `li-bench fluid`: replays a recording through the Rust fluid session
//! (`core_realtime::FluidSession`, the same code the apps run) in real time and measures what the
//! listener would see.
//!
//! * Audio is pushed in 32 ms blocks at the recording's pace (or `--speed` times faster), like a
//!   microphone. The session runs streaming recognition (partial source text), the Silero VAD and
//!   the app's long-sentence splitter (sentence cuts), incremental translation every few new words
//!   (stable prefix forced; with `--draft` the previous tail is offered as a guess) and, at every
//!   cut, final recognition (SenseVoice with `--sensevoice`, as the app does, otherwise the
//!   streaming model) plus a full retranslation that replaces the drafts.
//!
//! Times are reported in wall-clock milliseconds, measured from when a word was spoken (its token
//! timestamp) or a sentence ended (VAD cut point) to when the text would be on screen.

use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use core_asr::{
    read_wav, SenseVoice, SenseVoiceConfig, Sherpa, StreamingAsr, StreamingAsrConfig, VadConfig,
};
use core_llama::prompts::hy_mt2_translation;
use core_llama::{ChatPrompt, GenerateParams, LlamaModel, ModelConfig};
use core_realtime::{FluidEngines, FluidEvent, FluidOptions, FluidSession, FluidSink};
use serde_json::json;

const BLOCK: usize = 512;
const RATE: f64 = 16_000.0;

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
    split: bool,
    pin: bool,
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
         --draft                offer earlier translations as guesses (speculative\n\
         \x20                      decoding; off by default, it was slower on the tablet)\n\
         --no-tune              fixed step, no pacing, no holding before cuts\n\
         --no-split             only the VAD cuts (no 5 s / 8 s long-sentence cuts)\n\
         --no-pin               don't pin translation to the performance cores\n\
         --step N               words per incremental translation (default 3)\n\
         --pause-ms N           VAD pause that ends a sentence (default 400)\n\
         --max-sentence S       the VAD's own limit in seconds (default 14, like the app)\n\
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
        draft: false,
        tune: true,
        split: true,
        pin: true,
        step: 3,
        pause_ms: 400,
        max_sentence: 14.0,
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
            "--draft" => a.draft = true,
            "--no-draft" => a.draft = false,
            "--no-tune" => a.tune = false,
            "--no-split" => a.split = false,
            "--no-pin" => a.pin = false,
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

/// Audio clock: where the "microphone" is now, in samples.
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

fn ms(d: Duration) -> f64 {
    d.as_secs_f64() * 1000.0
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
    step_changes: Vec<String>,
    failures: usize,
    events: Vec<serde_json::Value>,
}

/// Turns session events into latencies against the audio clock, as they happen.
struct BenchSink {
    clock: Clock,
    verbose: bool,
    stats: Mutex<Stats>,
}

impl FluidSink for BenchSink {
    fn on_event(&self, event: FluidEvent) {
        let mut st = self.stats.lock().unwrap();
        match event {
            FluidEvent::Source {
                sentence,
                text,
                grew,
                last_word_sample,
                ..
            } => {
                if grew {
                    let ms = self.clock.ms_since(last_word_sample);
                    st.src_ms.push(ms);
                    if self.verbose {
                        println!("[src e{sentence}] {ms:.0}ms after the last word: {text}");
                    }
                }
            }
            FluidEvent::Draft(d) => {
                let shown_ms = self.clock.ms_since(d.last_word_sample);
                let took = ms(d.translate);
                st.tgt_ms.push(shown_ms);
                if !d.first_in_sentence {
                    st.inc_ms.push(took);
                    if let Some(f) = d.first_piece {
                        st.inc_first_ms.push(ms(f));
                    }
                }
                st.inc_tokens += d.stats.generated_tokens;
                st.inc_steps += d.stats.decode_steps;
                st.inc_checked += d.stats.draft_checked;
                st.inc_accepted += d.stats.draft_accepted;
                if self.verbose {
                    println!(
                        "[inc e{} #{}] words={} shown {:.0}ms after the last word (wait {:.0}ms, translate {:.0}ms, lock {}→{} chars, guess {}/{}) {}",
                        d.sentence, d.seq, d.words, shown_ms, ms(d.wait), took, d.prefix_chars,
                        d.stable_chars, d.stats.draft_accepted, d.stats.draft_checked, d.text
                    );
                }
                st.events.push(json!({
                    "type": "incremental", "epoch": d.sentence, "seq": d.seq, "words": d.words,
                    "shown_after_word_ms": shown_ms, "wait_ms": ms(d.wait), "translate_ms": took,
                    "first_piece_ms": d.first_piece.map(ms), "prefix_chars": d.prefix_chars,
                    "stable_chars": d.stable_chars,
                    "guess_checked": d.stats.draft_checked, "guess_accepted": d.stats.draft_accepted,
                    "first_in_sentence": d.first_in_sentence, "display": d.text,
                }));
            }
            FluidEvent::Final(f) => {
                let done_ms = self.clock.ms_since(f.speech_end_sample);
                let gen_ms = ms(f.translate);
                st.final_ms.push(done_ms);
                st.final_gen_ms.push(gen_ms);
                st.final_tokens += f.stats.generated_tokens;
                st.final_steps += f.stats.decode_steps;
                st.final_checked += f.stats.draft_checked;
                st.final_accepted += f.stats.draft_accepted;
                if self.verbose {
                    println!(
                        "[final e{}] {:.0}ms after speech end (translate {:.0}ms, {} tok in {} steps, guess {}/{}) {} => {}",
                        f.sentence, done_ms, gen_ms, f.stats.generated_tokens, f.stats.decode_steps,
                        f.stats.draft_accepted, f.stats.draft_checked, f.source, f.text
                    );
                }
                st.events.push(json!({
                    "type": "final", "epoch": f.sentence, "after_speech_end_ms": done_ms,
                    "translate_ms": gen_ms, "tokens": f.stats.generated_tokens,
                    "decode_steps": f.stats.decode_steps, "guess_checked": f.stats.draft_checked,
                    "guess_accepted": f.stats.draft_accepted, "draft": f.guess,
                    "src": f.source, "tgt": f.text,
                }));
            }
            FluidEvent::StepChanged(c) => st.step_changes.push(c.to_string()),
            FluidEvent::Failed { sentence, message } => {
                st.failures += 1;
                eprintln!("[error e{sentence}] {message}");
            }
            FluidEvent::SentenceEnd {
                sentence,
                start_sample,
                end_sample,
                reason,
            } => {
                let len_ms = (end_sample - start_sample) as f64 / RATE * 1000.0;
                if self.verbose {
                    println!("[cut e{sentence}] {reason:?} after {len_ms:.0}ms of speech");
                }
                st.events.push(json!({
                    "type": "cut", "epoch": sentence, "reason": format!("{reason:?}"),
                    "start_ms": start_sample as f64 / RATE * 1000.0, "len_ms": len_ms,
                    "cut_after_end_ms": self.clock.ms_since(end_sample),
                }));
            }
            FluidEvent::SourceDropped { sentence } => {
                if self.verbose {
                    println!("[noise e{sentence}] streaming text dropped");
                }
                st.events
                    .push(json!({"type": "dropped", "epoch": sentence}));
            }
            FluidEvent::FinalSource { .. } | FluidEvent::DraftDiscarded { .. } => {}
        }
    }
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
        "fluid: {} ({:.1}s) at {}x, model {}, {} threads, asr {} thread(s), draft={} tune={} split={} step={}",
        wav.display(),
        audio.len() as f64 / RATE,
        a.speed,
        a.model.display(),
        a.threads,
        a.asr_threads,
        a.draft,
        a.tune,
        a.split,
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

    let engines = FluidEngines {
        sherpa,
        streaming: asr,
        vad: vcfg,
        final_asr: sense,
        translator: model,
    };
    let options = FluidOptions {
        source_lang: a.src.clone(),
        target_lang: a.tgt.clone(),
        guess: a.draft,
        tune: a.tune,
        split: a.split,
        step: a.step,
        pin_translator: a.pin,
        keep_decode_times: true,
        ..Default::default()
    };
    let clock = Clock {
        start: Instant::now(),
        speed: a.speed,
    };
    let sink = Arc::new(BenchSink {
        clock: clock.clone(),
        verbose: a.verbose,
        stats: Mutex::new(Stats::default()),
    });
    let session = FluidSession::start(&engines, options, sink.clone()).unwrap_or_else(|e| fail(e));

    // ---- the "microphone"
    let mut fed = 0u64;
    for block in audio.chunks(BLOCK) {
        clock.wait_until(fed + block.len() as u64);
        session.push(block);
        fed += block.len() as u64;
    }
    let summary = session.finish();

    // ---- report
    let st = sink.stats.lock().unwrap();
    let asr_ms: Vec<f64> = summary.decode_times.iter().map(|d| ms(*d)).collect();
    let ratio = |a: usize, b: usize| {
        if b == 0 {
            0.0
        } else {
            a as f64 / b as f64 * 100.0
        }
    };
    println!();
    println!(
        "sentences: {} (VAD pause {}, long-sentence pause {}, forced at 8 s {}); noise texts dropped: {}",
        summary.sentences,
        summary.cuts_pause,
        summary.cuts_long,
        summary.cuts_forced,
        summary.sources_dropped
    );
    if summary.translator_cpus.is_empty() {
        println!("translation threads: not pinned");
    } else {
        println!(
            "translation threads: {} pinned to cpu {:?} before every generation; masks found changed {} times",
            summary.translator_threads, summary.translator_cpus, summary.translator_mask_drift
        );
    }
    match summary.cpu_cap_min {
        Some(c) => println!("lowest CPU frequency cap: {:.0}%", c * 100.0),
        None => println!("CPU frequency cap: unreadable"),
    }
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
    println!("streaming decode per chunk          {}", trio(&asr_ms));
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
        "incremental translations discarded at a cut: {}, superseded before start: {}, held for a cut: {}",
        summary.drafts_discarded, summary.drafts_superseded, summary.drafts_held
    );
    for c in &st.step_changes {
        println!("step change: {c}");
    }
    if st.failures > 0 {
        println!("errors: {}", st.failures);
    }

    if let Some(path) = &a.json {
        let out = json!({
            "wav": wav.display().to_string(), "speed": a.speed, "model": a.model.display().to_string(),
            "threads": a.threads, "asr_threads": a.asr_threads, "draft": a.draft, "tune": a.tune,
            "split": a.split,
            "translator_cpus": summary.translator_cpus,
            "translator_threads": summary.translator_threads,
            "translator_mask_drift": summary.translator_mask_drift,
            "cpu_cap_min": summary.cpu_cap_min,
            "sentences": summary.sentences,
            "cuts": {"pause": summary.cuts_pause, "long_sentence": summary.cuts_long, "forced": summary.cuts_forced},
            "sources_dropped": summary.sources_dropped,
            "src_ms": {"median": pct(&st.src_ms, 0.5), "p90": pct(&st.src_ms, 0.9), "max": pct(&st.src_ms, 1.0)},
            "tgt_ms": {"median": pct(&st.tgt_ms, 0.5), "p90": pct(&st.tgt_ms, 0.9), "max": pct(&st.tgt_ms, 1.0)},
            "final_ms": {"median": pct(&st.final_ms, 0.5), "p90": pct(&st.final_ms, 0.9), "max": pct(&st.final_ms, 1.0)},
            "final_translate_ms": {"median": pct(&st.final_gen_ms, 0.5), "max": pct(&st.final_gen_ms, 1.0)},
            "inc_translate_ms": {"median": pct(&st.inc_ms, 0.5), "max": pct(&st.inc_ms, 1.0)},
            "asr_decode_ms": {"median": pct(&asr_ms, 0.5), "p90": pct(&asr_ms, 0.9), "max": pct(&asr_ms, 1.0)},
            "final_guess": {"checked": st.final_checked, "kept": st.final_accepted, "tokens": st.final_tokens, "steps": st.final_steps},
            "inc_guess": {"checked": st.inc_checked, "kept": st.inc_accepted, "tokens": st.inc_tokens, "steps": st.inc_steps},
            "wasted": summary.drafts_discarded, "superseded": summary.drafts_superseded,
            "held": summary.drafts_held,
            "step_changes": st.step_changes, "errors": st.failures,
            "events": st.events,
        });
        std::fs::write(path, serde_json::to_string_pretty(&out).unwrap())
            .unwrap_or_else(|e| fail(format!("cannot write {}: {e}", path.display())));
        println!("wrote {}", path.display());
    }
}
