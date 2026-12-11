//! Runs a whole fluid session on real recognition models and the tiny random-weight translator.
//!
//! Needs `SHERPA_ONNX_LIB` (sherpa-onnx v2.0.1), `STREAMING_ASR_DIR` (x-asr streaming zipformer)
//! and `LI_TINY_GGUF` (`tools/make_tiny_gguf.py`); skipped otherwise. The tiny model only ever
//! writes "\n", so these tests check the plumbing (order, sentence ids, shutdown), not the text.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use core_asr::{read_wav, Sherpa, StreamingAsr, StreamingAsrConfig, VadConfig};
use core_llama::{LlamaModel, ModelConfig};
use core_realtime::{FluidEngines, FluidEvent, FluidOptions, FluidSession};

fn assets() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../android/app/src/main/assets")
}

fn serial() -> std::sync::MutexGuard<'static, ()> {
    static LOCK: Mutex<()> = Mutex::new(());
    LOCK.lock().unwrap_or_else(|e| e.into_inner())
}

fn engines() -> Option<FluidEngines> {
    std::env::var_os("SHERPA_ONNX_LIB")?;
    let asr_dir = PathBuf::from(std::env::var_os("STREAMING_ASR_DIR")?);
    let gguf = PathBuf::from(std::env::var_os("LI_TINY_GGUF")?);
    let sherpa = Sherpa::load_from_env().expect("sherpa-onnx");
    let streaming = StreamingAsr::new(
        sherpa.clone(),
        StreamingAsrConfig::from_dir(&asr_dir).unwrap(),
    )
    .unwrap();
    // The app's VAD limit; the session's splitter cuts long sentences at 5–8 s.
    let vad = VadConfig::new(assets().join("silero_vad.onnx"), 400);
    let mut mc = ModelConfig::new(&gguf);
    mc.n_ctx = 1024;
    mc.threads = 2;
    let translator = Arc::new(LlamaModel::load(&mc).unwrap());
    Some(FluidEngines {
        sherpa,
        streaming,
        vad,
        final_asr: None,
        translator,
    })
}

fn audio() -> Vec<f32> {
    let (samples, rate) = read_wav(&assets().join("test_zh.wav")).unwrap();
    assert_eq!(rate, 16000);
    samples
}

fn collect() -> (
    Arc<Mutex<Vec<FluidEvent>>>,
    Arc<dyn core_realtime::FluidSink>,
) {
    let events = Arc::new(Mutex::new(Vec::new()));
    let sink = {
        let events = events.clone();
        Arc::new(move |e: FluidEvent| events.lock().unwrap().push(e))
    };
    (events, sink)
}

#[test]
fn every_cut_sentence_is_recognised_and_retranslated_in_order() {
    let _g = serial();
    let Some(engines) = engines() else {
        eprintln!("skipped: needs SHERPA_ONNX_LIB, STREAMING_ASR_DIR and LI_TINY_GGUF");
        return;
    };
    let pcm = audio();
    let (events, sink) = collect();
    let session = FluidSession::start(
        &engines,
        FluidOptions {
            keep_decode_times: true,
            // Off by default; keep the speculative path covered here.
            guess: true,
            ..Default::default()
        },
        sink,
    )
    .unwrap();
    // Uneven chunk sizes, as a microphone delivers them.
    let mut rest = &pcm[..];
    for size in [320usize, 1600, 512, 4000].iter().cycle() {
        if rest.is_empty() {
            break;
        }
        let n = (*size).min(rest.len());
        session.push(&rest[..n]);
        rest = &rest[n..];
    }
    let summary = session.finish();
    let events = events.lock().unwrap();

    assert_eq!(summary.samples, pcm.len() as u64);
    assert!(summary.sentences >= 1, "the test recording has speech");
    assert!(!summary.decode_times.is_empty());

    assert_eq!(
        summary.cuts_pause + summary.cuts_long + summary.cuts_forced,
        summary.sentences
    );
    let mut ends: Vec<u64> = Vec::new();
    let mut finals = Vec::new();
    let mut final_sources = Vec::new();
    let mut source_sentence = 0u64;
    let mut last_end = 0u64;
    let mut saw_source = false;
    for e in events.iter() {
        match e {
            FluidEvent::Source {
                sentence,
                text,
                last_word_sample,
                ..
            } => {
                assert!(
                    *sentence >= source_sentence,
                    "streaming text never goes back to an older sentence"
                );
                source_sentence = *sentence;
                assert!(*last_word_sample <= summary.samples);
                saw_source |= !text.is_empty();
            }
            FluidEvent::SentenceEnd {
                sentence,
                start_sample,
                end_sample,
                reason,
            } => {
                assert!(
                    ends.last().is_none_or(|&l| l < *sentence),
                    "sentences are numbered in cut order"
                );
                assert!(start_sample < end_sample && *end_sample <= summary.samples);
                assert!(
                    ends.is_empty() || *start_sample >= last_end,
                    "no audio is sent twice"
                );
                last_end = *end_sample;
                // A split piece is at most ~9 s (8 s plus the last second searched for a pause).
                if *reason != core_realtime::CutReason::Pause {
                    assert!(end_sample - start_sample <= 16_000 * 9 + 512, "{reason:?}");
                }
                ends.push(*sentence);
            }
            FluidEvent::SourceDropped { sentence } => {
                assert!(!ends.contains(sentence), "a cut sentence is never dropped");
            }
            FluidEvent::FinalSource { sentence, text } => {
                assert!(
                    ends.contains(sentence),
                    "final text only for a cut sentence"
                );
                assert!(!text.is_empty());
                final_sources.push(*sentence);
            }
            FluidEvent::Final(f) => {
                assert!(
                    final_sources.contains(&f.sentence),
                    "retranslation after final recognition"
                );
                assert!(
                    finals.last().is_none_or(|&l| l < f.sentence),
                    "retranslations in order"
                );
                finals.push(f.sentence);
            }
            FluidEvent::Failed { message, .. } => panic!("failed: {message}"),
            _ => {}
        }
    }
    assert!(saw_source, "streaming text appeared while audio arrived");
    assert_eq!(ends.len() as u64, summary.sentences);
    assert_eq!(
        finals, final_sources,
        "every recognised sentence was retranslated"
    );
    assert!(!finals.is_empty());
}

#[test]
fn stop_returns_promptly_and_drops_the_backlog() {
    let _g = serial();
    let Some(engines) = engines() else {
        eprintln!("skipped: needs SHERPA_ONNX_LIB, STREAMING_ASR_DIR and LI_TINY_GGUF");
        return;
    };
    let pcm = audio();
    let (events, sink) = collect();
    let session = FluidSession::start(&engines, FluidOptions::default(), sink).unwrap();
    for c in pcm.chunks(16000) {
        session.push(c);
    }
    let t = Instant::now();
    let summary = session.stop();
    assert!(t.elapsed() < Duration::from_secs(10));
    assert!(summary.samples <= pcm.len() as u64);
    let n = events.lock().unwrap().len();
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!(
        events.lock().unwrap().len(),
        n,
        "no events after stop returned"
    );

    // The engines are reusable after a stopped session.
    let (events, sink) = collect();
    let again = FluidSession::start(&engines, FluidOptions::default(), sink).unwrap();
    again.push(&pcm[..pcm.len().min(48000)]);
    drop(again);
    let _ = events;
}
