//! End-to-end checks against a tiny random-weight model.
//!
//! Generate it with `python3 tools/make_tiny_gguf.py /tmp/tiny-qwen2.gguf` and run
//! `LI_TINY_GGUF=/tmp/tiny-qwen2.gguf cargo test -p core-llama`. Without the variable these tests
//! only print a notice, so a plain `cargo test --workspace` needs no model.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Mutex, MutexGuard, OnceLock};

use core_llama::{
    ChatPrompt, GenerateOptions, GenerateParams, LlamaModel, ModelConfig, PromptFormat,
};

/// Tests that generate share one KV cache, and some assert on its reuse: run them one at a time.
fn serial() -> MutexGuard<'static, ()> {
    static LOCK: Mutex<()> = Mutex::new(());
    LOCK.lock().unwrap_or_else(|e| e.into_inner())
}

fn model() -> Option<&'static LlamaModel> {
    static MODEL: OnceLock<Option<LlamaModel>> = OnceLock::new();
    MODEL
        .get_or_init(|| {
            let path = std::env::var("LI_TINY_GGUF").ok()?;
            core_llama::init_backend(None);
            let mut cfg = ModelConfig::new(path);
            cfg.n_ctx = 2048;
            cfg.threads = 2;
            Some(LlamaModel::load(&cfg).expect("load tiny model"))
        })
        .as_ref()
}

macro_rules! need_model {
    () => {
        match model() {
            Some(m) => m,
            None => {
                eprintln!("LI_TINY_GGUF not set; skipping");
                return;
            }
        }
    };
}

// The model is shared, and generations on it are serialised; run the stateful checks in one test.
#[test]
fn generation_cache_cancel_and_background() {
    let m = need_model!();
    let _serial = serial();
    let info = m.info();
    assert_eq!(
        info.prompt_format,
        PromptFormat::Jinja,
        "GGUF template should render with minijinja"
    );
    assert!(info
        .chat_template
        .as_deref()
        .unwrap_or("")
        .contains("im_start"));

    // Streaming pieces add up to the returned text, and the token budget is respected.
    let params = GenerateParams {
        max_tokens: 12,
        temperature: 0.0,
    };
    let mut streamed = String::new();
    let first = m
        .generate(
            &ChatPrompt::user("将以下文本翻译为英语：\n\n今天天气真好。"),
            &params,
            &mut |p| streamed.push_str(p),
        )
        .unwrap();
    assert!(!first.cancelled);
    assert_eq!(streamed, first.text);
    assert!(first.stats.generated_tokens <= 12);
    assert!(first.stats.prompt_tokens > 10);

    // Greedy decoding is deterministic, and the identical prompt hits the KV cache.
    let second = m
        .generate(
            &ChatPrompt::user("将以下文本翻译为英语：\n\n今天天气真好。"),
            &params,
            &mut |_| {},
        )
        .unwrap();
    assert_eq!(second.text, first.text);
    assert_eq!(second.stats.reused_tokens, second.stats.prompt_tokens - 1);

    // A different sentence after the same instruction reuses the shared prefix only.
    let third = m
        .generate(
            &ChatPrompt::user("将以下文本翻译为英语：\n\n明天会下雨吗？"),
            &params,
            &mut |_| {},
        )
        .unwrap();
    assert!(
        third.stats.reused_tokens > 5,
        "shared template/instruction prefix should be reused"
    );
    assert!(third.stats.reused_tokens < third.stats.prompt_tokens - 1);

    // Cancel from inside the stream callback (as another thread would): stops promptly.
    let pieces = AtomicUsize::new(0);
    let long = GenerateParams {
        max_tokens: 400,
        temperature: 0.0,
    };
    let cancelled = m
        .generate(
            &ChatPrompt::user("写一篇长文章。"),
            &long,
            &mut |_| {
                if pieces.fetch_add(1, Ordering::Relaxed) == 2 {
                    m.cancel();
                }
            },
        )
        .unwrap();
    assert!(cancelled.cancelled);
    assert!(cancelled.stats.generated_tokens < 10);

    // After a cancel the model still works and starts from a clean flag.
    let after = m
        .generate(&ChatPrompt::user("你好"), &params, &mut |_| {})
        .unwrap();
    assert!(!after.cancelled);

    // Background work waits while foreground work is in flight (here: an explicit hold).
    m.set_background(true);
    core_llama::hold_foreground(300);
    let bg = m
        .generate(&ChatPrompt::user("总结一下"), &params, &mut |_| {})
        .unwrap();
    m.set_background(false);
    assert!(
        bg.stats.yielded.as_millis() >= 200,
        "yielded {:?}",
        bg.stats.yielded
    );

    // Over-long prompts are trimmed from the front of the user text instead of failing.
    let huge = "很长的课堂记录。".repeat(2000);
    let trimmed = m
        .generate(
            &ChatPrompt::with_system("你是助教", &huge),
            &params,
            &mut |_| {},
        )
        .unwrap();
    assert!(trimmed.stats.prompt_tokens < 2048);

    // Token counting matches what generate() evaluates.
    let p = ChatPrompt::user("Hello world");
    let counted = m.count_prompt_tokens(&p).unwrap();
    let ran = m.generate(&p, &params, &mut |_| {}).unwrap();
    assert_eq!(counted, ran.stats.prompt_tokens);
}

#[test]
fn system_message_goes_through_the_template() {
    let m = need_model!();
    let (text, format) = m.format_prompt(&ChatPrompt::with_system("SYS", "USER"));
    assert_eq!(format, PromptFormat::Jinja);
    assert!(
        text.starts_with("<|im_start|>system\nSYS<|im_end|>"),
        "{text}"
    );
    assert!(text.ends_with("<|im_start|>assistant\n"), "{text}");
}

#[test]
fn guessed_tokens_never_change_greedy_output() {
    let m = need_model!();
    let _serial = serial();
    let params = GenerateParams {
        max_tokens: 40,
        temperature: 0.0,
    };
    let prompt = ChatPrompt::user("将以下文本翻译为英语：\n\n需求曲线向右移动时，价格会上升。");
    let plain = m.generate(&prompt, &params, &mut |_| {}).unwrap();
    assert!(plain.stats.generated_tokens > 10, "{:?}", plain.stats);
    assert_eq!(plain.stats.draft_checked, 0);
    assert_eq!(
        plain.stats.decode_steps + 1,
        plain.stats.generated_tokens.max(1)
    );

    let run_tokens = |draft_tokens: &[i32], max_draft: usize| {
        let mut streamed = String::new();
        let g = m
            .generate_with(
                &prompt,
                &params,
                &GenerateOptions {
                    draft_tokens,
                    max_draft,
                    ..Default::default()
                },
                &mut |p| streamed.push_str(p),
            )
            .unwrap();
        assert_eq!(streamed, g.text);
        assert_eq!(g.tokens.len(), g.stats.generated_tokens);
        g
    };
    let run = |draft: &str, max_draft: usize| {
        let mut streamed = String::new();
        let g = m
            .generate_with(
                &prompt,
                &params,
                &GenerateOptions {
                    draft,
                    max_draft,
                    ..Default::default()
                },
                &mut |p| streamed.push_str(p),
            )
            .unwrap();
        assert_eq!(streamed, g.text);
        g
    };

    // The exact output as the guess: same tokens, most of them taken from the guess, in far
    // fewer decode calls.
    let exact = run_tokens(&plain.tokens, 0);
    assert_eq!(exact.tokens, plain.tokens);
    assert_eq!(exact.text, plain.text);
    assert!(
        exact.stats.draft_accepted * 2 >= plain.stats.generated_tokens,
        "{:?}",
        exact.stats
    );
    assert!(
        exact.stats.decode_steps * 3 < plain.stats.decode_steps,
        "{:?}",
        exact.stats
    );
    assert_eq!(run_tokens(&plain.tokens, 1).tokens, plain.tokens);

    // A guess that is right only in places (a token dropped, one inserted, a wrong tail).
    let n = plain.tokens.len();
    let mut patched = plain.tokens.clone();
    patched.remove(n / 3);
    patched.insert(n / 2, 12345);
    patched.truncate(n - 4);
    patched.extend([1, 2, 3, 4, 5, 6]);
    let p = run_tokens(&patched, 4);
    assert_eq!(p.tokens, plain.tokens);
    assert!(p.stats.draft_accepted > 0);
    assert!(p.stats.draft_accepted < p.stats.draft_checked);

    // Text guesses (re-tokenised) and unrelated guesses: same output either way.
    assert_eq!(run(&plain.text, 0).text, plain.text);
    assert_eq!(
        run("完全不相关的猜测内容 something else entirely", 0).text,
        plain.text
    );

    // Guesses are ignored when sampling.
    let sampled = m
        .generate_with(
            &prompt,
            &GenerateParams {
                max_tokens: 8,
                temperature: 0.8,
            },
            &GenerateOptions {
                draft: &plain.text,
                ..Default::default()
            },
            &mut |_| {},
        )
        .unwrap();
    assert_eq!(sampled.stats.draft_checked, 0);
}

#[test]
fn assistant_prefix_is_prompt_not_output() {
    let m = need_model!();
    let _serial = serial();
    let params = GenerateParams {
        max_tokens: 12,
        temperature: 0.0,
    };
    let prompt = ChatPrompt::user("将以下文本翻译为英语：\n\nThe price ceiling is binding.");
    let bare = m.generate(&prompt, &params, &mut |_| {}).unwrap();
    let prefixed = m
        .generate_with(
            &prompt,
            &params,
            &GenerateOptions {
                assistant_prefix: "价格上限",
                ..Default::default()
            },
            &mut |_| {},
        )
        .unwrap();
    assert!(prefixed.stats.prefix_tokens > 0);
    assert_eq!(
        prefixed.stats.prompt_tokens,
        bare.stats.prompt_tokens + prefixed.stats.prefix_tokens
    );
    assert!(!prefixed.text.starts_with("价格上限"));

    // Extending the prefix reuses everything up to the old prefix from the KV cache.
    let longer = m
        .generate_with(
            &prompt,
            &params,
            &GenerateOptions {
                assistant_prefix: "价格上限是有约束力的",
                ..Default::default()
            },
            &mut |_| {},
        )
        .unwrap();
    assert!(
        longer.stats.reused_tokens + 1 >= prefixed.stats.prompt_tokens,
        "{:?} vs {:?}",
        longer.stats,
        prefixed.stats
    );
}
