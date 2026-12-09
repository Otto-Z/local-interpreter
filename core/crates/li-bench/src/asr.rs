//! `li-bench asr`: speech recognition speed test for the Rust sherpa-onnx wrapper (`core-asr`).
//!
//! Cuts a recording into utterances with Silero VAD (as the live pipeline does), recognises each
//! one with SenseVoice, and reports per utterance how long recognition took and the real-time
//! factor (processing time / audio length; below 1 is faster than real time).

use std::path::PathBuf;
use std::time::Instant;

use core_asr::{read_wav, SenseVoice, SenseVoiceConfig, Sherpa, Vad, VadConfig};
use serde_json::json;

struct AsrArgs {
    sense_voice: PathBuf,
    lib_dir: Option<PathBuf>,
    wav: Option<PathBuf>,
    vad: Option<PathBuf>,
    threads: Vec<i32>,
    language: String,
    pause_ms: u32,
    runs: usize,
    json: Option<PathBuf>,
}

fn usage() -> ! {
    eprintln!(
        "usage: li-bench asr --sensevoice DIR [options]\n\
         \n\
         --sensevoice DIR       folder with SenseVoice model.int8.onnx and tokens.txt\n\
         --lib-dir DIR          folder with libsherpa-onnx-c-api and libonnxruntime\n\
         \x20                      (default: the folder li-bench is in, then the system search path)\n\
         --wav FILE             16 kHz recording to recognise (default: test_zh.wav next to li-bench)\n\
         --vad FILE             silero_vad.onnx (default: next to li-bench)\n\
         --threads 2,3,4        recognition thread counts to test (default 4, the app's default)\n\
         --lang auto|zh|en|ja|ko|yue   recognition language (default auto)\n\
         --pause-ms N           silence that ends an utterance (default 400, as in the app)\n\
         --runs N               repeat the recording N times (default 1)\n\
         --json FILE            write every measurement as JSON"
    );
    std::process::exit(2)
}

fn parse(mut it: impl Iterator<Item = String>) -> AsrArgs {
    let mut a = AsrArgs {
        sense_voice: PathBuf::new(),
        lib_dir: None,
        wav: None,
        vad: None,
        threads: vec![4],
        language: "auto".into(),
        pause_ms: 400,
        runs: 1,
        json: None,
    };
    while let Some(arg) = it.next() {
        let mut val = || it.next().unwrap_or_else(|| usage());
        match arg.as_str() {
            "--sensevoice" => a.sense_voice = PathBuf::from(val()),
            "--lib-dir" => a.lib_dir = Some(PathBuf::from(val())),
            "--wav" => a.wav = Some(PathBuf::from(val())),
            "--vad" => a.vad = Some(PathBuf::from(val())),
            "--threads" | "-t" => a.threads = crate::parse_list(&val()),
            "--lang" => a.language = val(),
            "--pause-ms" => a.pause_ms = val().parse().unwrap_or_else(|_| usage()),
            "--runs" => a.runs = val().parse().unwrap_or_else(|_| usage()),
            "--json" => a.json = Some(PathBuf::from(val())),
            "--help" | "-h" => usage(),
            _ => {
                eprintln!("unknown argument: {arg}");
                usage()
            }
        }
    }
    if a.sense_voice.as_os_str().is_empty() || a.threads.is_empty() || a.runs == 0 {
        usage();
    }
    a
}

fn exe_dir() -> Option<PathBuf> {
    std::env::current_exe().ok()?.parent().map(PathBuf::from)
}

fn beside_exe(name: &str) -> PathBuf {
    exe_dir()
        .map(|d| d.join(name))
        .unwrap_or_else(|| PathBuf::from(name))
}

fn fail(msg: impl std::fmt::Display) -> ! {
    eprintln!("{msg}");
    std::process::exit(1)
}

pub fn run(args: impl Iterator<Item = String>) {
    let a = parse(args);
    let lib_dir = a.lib_dir.clone().or_else(|| {
        exe_dir().filter(|d| {
            d.join("libsherpa-onnx-c-api.so").is_file()
                || d.join("libsherpa-onnx-c-api.dylib").is_file()
        })
    });
    let sherpa = Sherpa::load(lib_dir.as_deref()).unwrap_or_else(|e| fail(e));
    println!(
        "sherpa-onnx {} ({}, {})",
        sherpa.version(),
        sherpa.git_sha1(),
        sherpa.git_date()
    );

    let wav = a.wav.clone().unwrap_or_else(|| beside_exe("test_zh.wav"));
    let (audio, rate) =
        read_wav(&wav).unwrap_or_else(|e| fail(format!("cannot read {}: {e}", wav.display())));
    if rate != 16000 {
        fail(format!(
            "{} is {rate} Hz; the VAD needs 16 kHz",
            wav.display()
        ));
    }
    let audio_secs = audio.len() as f64 / 16000.0;

    // Cut once; every thread count recognises the same utterances.
    let vad_model = a
        .vad
        .clone()
        .unwrap_or_else(|| beside_exe("silero_vad.onnx"));
    let started = Instant::now();
    let mut vad = Vad::new(sherpa.clone(), &VadConfig::new(&vad_model, a.pause_ms))
        .unwrap_or_else(|e| fail(e));
    let mut segments = Vec::new();
    for chunk in audio.chunks(vad.window_size()) {
        vad.accept(chunk);
        while let Some(s) = vad.pop() {
            segments.push(s);
        }
    }
    vad.flush();
    while let Some(s) = vad.pop() {
        segments.push(s);
    }
    let vad_ms = started.elapsed().as_secs_f64() * 1000.0;
    println!(
        "VAD: {} utterances from {audio_secs:.1} s of audio in {vad_ms:.0} ms ({:.3}x real time)",
        segments.len(),
        vad_ms / 1000.0 / audio_secs
    );
    if segments.is_empty() {
        fail("no speech found");
    }

    let mut records = Vec::new();
    for &threads in &a.threads {
        let mut cfg = SenseVoiceConfig::new(
            a.sense_voice.join("model.int8.onnx"),
            a.sense_voice.join("tokens.txt"),
        );
        cfg.threads = threads;
        cfg.language = a.language.clone();
        let load = Instant::now();
        let asr = SenseVoice::new(sherpa.clone(), cfg).unwrap_or_else(|e| fail(e));
        let load_ms = load.elapsed().as_secs_f64() * 1000.0;
        // Warm-up (first call allocates).
        let _ = asr.transcribe(&segments[0].samples);

        let mut total_ms = 0.0;
        let mut total_audio = 0.0;
        let mut worst_rtf: f64 = 0.0;
        for run in 0..a.runs {
            for (i, seg) in segments.iter().enumerate() {
                let r = asr.transcribe(&seg.samples).unwrap_or_else(|e| fail(e));
                let ms = r.elapsed.as_secs_f64() * 1000.0;
                let secs = seg.duration_seconds();
                let rtf = ms / 1000.0 / secs;
                total_ms += ms;
                total_audio += secs;
                worst_rtf = worst_rtf.max(rtf);
                if run == 0 {
                    println!(
                        "  t={threads} #{i:<2} {:>6.2}s audio  {ms:>6.0} ms  rtf {rtf:.3}  [{}] {}",
                        secs, r.lang, r.text
                    );
                }
                records.push(json!({
                    "threads": threads, "run": run, "segment": i,
                    "start_s": seg.start_seconds(), "audio_s": secs, "ms": ms, "rtf": rtf,
                    "lang": r.lang, "event": r.event, "text": r.text,
                }));
            }
        }
        println!(
            "SUMMARY asr threads {threads}: load {load_ms:.0} ms | {:.0} ms per utterance | rtf mean {:.3}, worst {worst_rtf:.3}",
            total_ms / (segments.len() * a.runs) as f64,
            total_ms / 1000.0 / total_audio
        );
    }

    if let Some(path) = &a.json {
        let doc = json!({
            "kind": "asr",
            "sherpa_onnx": sherpa.version(),
            "wav": wav.display().to_string(),
            "audio_s": audio_secs,
            "vad_ms": vad_ms,
            "results": records,
        });
        std::fs::write(path, serde_json::to_string_pretty(&doc).unwrap())
            .unwrap_or_else(|e| fail(format!("cannot write {}: {e}", path.display())));
        println!("wrote {}", path.display());
    }
}
