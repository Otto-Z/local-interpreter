//! Runs the wrappers against the real sherpa-onnx library and models.
//!
//! * `SHERPA_ONNX_LIB`: the sherpa-onnx v2.0.1 shared library (file or folder). Without it every
//!   test here is skipped.
//! * VAD and speaker tests use the models bundled with the Android app (`android/app/src/main/assets`).
//! * `SENSEVOICE_DIR`: folder with SenseVoice `model.int8.onnx` + `tokens.txt` (the official
//!   `sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17` release). Recognition tests skip without it.
//! * `STREAMING_ASR_DIR`: a streaming zipformer transducer release, e.g. the official
//!   `sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05`.

use std::path::{Path, PathBuf};
use std::sync::Arc;

use core_asr::{
    cosine_similarity, read_wav, SenseVoice, SenseVoiceConfig, Sherpa, SpeakerEmbedder,
    SpeakerEmbedderConfig, StreamingAsr, StreamingAsrConfig, Vad, VadConfig,
};

fn assets() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../android/app/src/main/assets")
}

fn sherpa() -> Option<Arc<Sherpa>> {
    std::env::var_os("SHERPA_ONNX_LIB")?;
    Some(Sherpa::load_from_env().expect("SHERPA_ONNX_LIB is set but sherpa-onnx failed to load"))
}

fn sense_voice_dir() -> Option<PathBuf> {
    std::env::var_os("SENSEVOICE_DIR").map(PathBuf::from)
}

fn test_audio() -> Vec<f32> {
    let (samples, rate) = read_wav(&assets().join("test_zh.wav")).unwrap();
    assert_eq!(rate, 16000);
    samples
}

#[test]
fn library_version_matches_bindings() {
    let Some(s) = sherpa() else {
        return eprintln!("SHERPA_ONNX_LIB not set; skipped");
    };
    assert_eq!(s.version(), core_asr::SHERPA_ONNX_VERSION);
    assert!(!s.git_sha1().is_empty());
}

#[test]
fn vad_cuts_the_test_recording_into_utterances() {
    let Some(s) = sherpa() else {
        return eprintln!("SHERPA_ONNX_LIB not set; skipped");
    };
    let audio = test_audio();
    let mut vad = Vad::new(s, &VadConfig::new(assets().join("silero_vad.onnx"), 400)).unwrap();

    // Feed it the way the microphone does: 512-sample windows.
    let mut segments = Vec::new();
    let mut saw_speech = false;
    for chunk in audio.chunks(vad.window_size()) {
        vad.accept(chunk);
        saw_speech |= vad.is_speech();
        while let Some(seg) = vad.pop() {
            segments.push(seg);
        }
    }
    vad.flush();
    while let Some(seg) = vad.pop() {
        segments.push(seg);
    }
    assert!(saw_speech);
    assert!(!segments.is_empty(), "no utterances found");
    let speech: f64 = segments.iter().map(|s| s.duration_seconds()).sum();
    eprintln!(
        "{} utterances, {speech:.1}s of speech in {:.1}s: {:?}",
        segments.len(),
        audio.len() as f64 / 16000.0,
        segments
            .iter()
            .map(|s| (s.start_seconds(), s.duration_seconds()))
            .collect::<Vec<_>>()
    );
    assert!(speech > 3.0 && speech <= audio.len() as f64 / 16000.0 + 0.5);
    for w in segments.windows(2) {
        assert!(w[0].start < w[1].start, "segments out of order");
    }

    // A one-second pause splits the speech, and positions count from the first sample fed.
    vad.reset();
    let mut paused = audio[..16000 * 5].to_vec();
    paused.extend(std::iter::repeat_n(0.0, 16000));
    paused.extend_from_slice(&audio[16000 * 5..16000 * 10]);
    vad.accept(&paused);
    vad.flush();
    let mut parts = Vec::new();
    while let Some(seg) = vad.pop() {
        parts.push(seg);
    }
    eprintln!(
        "with a pause: {:?}",
        parts
            .iter()
            .map(|s| (s.start_seconds(), s.duration_seconds()))
            .collect::<Vec<_>>()
    );
    assert!(parts.len() >= 2, "a 1 s pause should end the utterance");
    assert!(
        parts.iter().any(|s| s.start_seconds() >= 5.5),
        "second utterance should start after the pause"
    );

    // Same result however the caller chunks the audio (sherpa-onnx itself loses utterances when
    // handed a long chunk in one call).
    for chunk in [1600, 16000, paused.len()] {
        vad.reset();
        for c in paused.chunks(chunk) {
            vad.accept(c);
        }
        vad.flush();
        let mut again = Vec::new();
        while let Some(seg) = vad.pop() {
            again.push(seg);
        }
        assert_eq!(again, parts, "chunk size {chunk} changed the segmentation");
    }

    // Silence alone gives nothing.
    vad.reset();
    vad.accept(&vec![0.0; 16000 * 3]);
    vad.flush();
    assert!(vad.pop().is_none());
}

#[test]
fn speaker_embeddings_are_stable() {
    let Some(s) = sherpa() else {
        return eprintln!("SHERPA_ONNX_LIB not set; skipped");
    };
    let audio = test_audio();
    let emb = SpeakerEmbedder::new(
        s,
        &SpeakerEmbedderConfig::new(assets().join("speaker_campplus.onnx")),
    )
    .unwrap();
    assert_eq!(emb.dim(), 192);
    let a = emb
        .embed(&audio[..audio.len() / 2])
        .unwrap()
        .expect("embedding");
    let a2 = emb
        .embed(&audio[..audio.len() / 2])
        .unwrap()
        .expect("embedding");
    let b = emb
        .embed(&audio[audio.len() / 2..])
        .unwrap()
        .expect("embedding");
    assert_eq!(a.len(), 192);
    assert!(cosine_similarity(&a, &a2) > 0.999);
    let same_speaker = cosine_similarity(&a, &b);
    eprintln!("same recording, two halves: cosine {same_speaker:.3}");
    assert!(same_speaker > 0.4);
    assert!(emb.embed(&[]).unwrap().is_none());
}

#[test]
fn sense_voice_recognises_the_test_recording() {
    let Some(s) = sherpa() else {
        return eprintln!("SHERPA_ONNX_LIB not set; skipped");
    };
    let Some(dir) = sense_voice_dir() else {
        return eprintln!("SENSEVOICE_DIR not set; skipped");
    };
    let asr = SenseVoice::new(
        s,
        SenseVoiceConfig::new(dir.join("model.int8.onnx"), dir.join("tokens.txt")),
    )
    .unwrap();

    let audio = test_audio();
    let r = asr.transcribe(&audio).unwrap();
    eprintln!(
        "{} ms, lang={} event={} emotion={}: {}",
        r.elapsed.as_millis(),
        r.lang,
        r.event,
        r.emotion,
        r.text
    );
    assert_eq!(r.lang, "zh");
    assert!(!r.text.contains("<|"));
    let han = r
        .text
        .chars()
        .filter(|c| ('\u{4e00}'..='\u{9fff}').contains(c))
        .count();
    assert!(han >= 20, "expected Chinese text, got {:?}", r.text);
    assert!(
        r.text.contains(['，', '。', '？', '！']),
        "ITN should add punctuation: {:?}",
        r.text
    );

    // English sample from the model release, if present.
    if let Ok((en, 16000)) = read_wav(&dir.join("test_wavs/en.wav")) {
        let r = asr.transcribe(&en).unwrap();
        eprintln!("en: {}", r.text);
        assert_eq!(r.lang, "en");
        assert!(r.text.chars().filter(|c| c.is_ascii_alphabetic()).count() > 20);
    }

    // Shared across threads like the pipeline will do.
    let asr = Arc::new(asr);
    let handles: Vec<_> = (0..2)
        .map(|_| {
            let asr = asr.clone();
            let audio = audio[..16000 * 4].to_vec();
            std::thread::spawn(move || asr.transcribe(&audio).unwrap().text)
        })
        .collect();
    let texts: Vec<String> = handles.into_iter().map(|h| h.join().unwrap()).collect();
    assert_eq!(texts[0], texts[1]);
    assert_eq!(asr.transcribe(&[]).unwrap().text, "");
}

#[test]
fn missing_models_are_reported() {
    let Some(s) = sherpa() else {
        return eprintln!("SHERPA_ONNX_LIB not set; skipped");
    };
    let err = Vad::new(s, &VadConfig::new("/nonexistent/silero_vad.onnx", 400))
        .err()
        .unwrap();
    assert!(matches!(err, core_asr::AsrError::ModelNotFound(_)));
}

#[test]
fn streaming_asr_shows_text_while_audio_arrives() {
    let Some(s) = sherpa() else {
        return eprintln!("SHERPA_ONNX_LIB not set; skipped");
    };
    let Some(dir) = std::env::var_os("STREAMING_ASR_DIR").map(PathBuf::from) else {
        return eprintln!("STREAMING_ASR_DIR not set; skipped");
    };
    let cfg = StreamingAsrConfig::from_dir(&dir).unwrap();
    assert!(cfg.encoder.to_string_lossy().contains("encoder"));
    let asr = StreamingAsr::new(s, cfg).unwrap();

    // Feed the microphone way (32 ms blocks) and watch the text grow before the audio ends.
    let audio = test_audio();
    let mut stream = asr.stream().unwrap();
    let mut first_text_at: Option<usize> = None;
    let mut updates = 0;
    let mut last = String::new();
    for (i, block) in audio.chunks(512).enumerate() {
        stream.accept(block).unwrap();
        stream.decode();
        let r = stream.result();
        if r.text != last {
            updates += 1;
            first_text_at.get_or_insert(i * 512);
            assert_eq!(r.tokens.len(), r.timestamps.len());
            last = r.text;
        }
    }
    stream.finish();
    stream.decode();
    let full = stream.result();
    eprintln!(
        "streaming: {} updates, first text after {:.2}s of {:.2}s audio: {}",
        updates,
        first_text_at.unwrap_or(0) as f32 / 16000.0,
        audio.len() as f32 / 16000.0,
        full.text
    );
    assert!(updates >= 5, "text should grow in steps, got {updates}");
    assert!(first_text_at.unwrap() < audio.len() / 2);
    let han = full
        .text
        .chars()
        .filter(|c| ('\u{4e00}'..='\u{9fff}').contains(c))
        .count();
    assert!(han >= 20, "expected Chinese text, got {:?}", full.text);
    let ts = &full.timestamps;
    assert!(ts.windows(2).all(|w| w[0] <= w[1]), "timestamps go forward");
    assert!(full.last_token_at().unwrap() <= audio.len() as f32 / 16000.0 + 0.5);
    assert_eq!(stream.samples_fed(), audio.len() as u64);

    // Reset starts over; a second stream of the same model is independent.
    stream.reset();
    assert_eq!(stream.samples_fed(), 0);
    stream.decode();
    assert!(stream.result().text.is_empty());
    let mut other = asr.stream().unwrap();
    other.accept(&audio[..16000 * 3]).unwrap();
    other.decode();
    assert!(!other.result().text.is_empty());

    // English sample from the release, if present.
    if let Ok((en, 16000)) = read_wav(&dir.join("test_wavs/1.wav")) {
        let mut st = asr.stream().unwrap();
        for block in en.chunks(512) {
            st.accept(block).unwrap();
            st.decode();
        }
        st.finish();
        st.decode();
        eprintln!("release sample 1.wav: {}", st.result().text);
    }
}
