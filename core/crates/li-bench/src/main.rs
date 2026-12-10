//! li-bench: translation speed test for the Rust llama engine.
//!
//! Runs a fixed set of classroom sentences through a GGUF translation model and reports, per
//! sentence, how long reading the prompt (prefill) and writing the output (decode) took. It can
//! sweep thread counts and compare the official Hy-MT2 prompt with the app's legacy prompt
//! (custom system prompt + "前文参考" context), which is what the 2026-12-09 tablet run compared.
//!
//! On the tablet (see README in this crate's directory for the adb steps):
//!
//! ```text
//! LD_LIBRARY_PATH=/data/local/tmp/li ./li-bench --lib-dir /data/local/tmp/li \
//!     --model /data/local/tmp/li/Hy-MT2-1.8B-Q4_K_M.gguf --threads 3,4,5 --prompt both
//! ```

use std::path::PathBuf;
use std::time::Instant;

mod asr;
mod fluid;

use core_llama::prompts::hy_mt2_translation;
use core_llama::{ChatPrompt, GenerateParams, Generation, LlamaModel, ModelConfig};
use serde_json::json;

const ZH: &[&str] = &[
    "今天我们继续讲上一节课留下的那个问题。",
    "这个公式看起来复杂，其实只是把三个条件合在一起。",
    "大家注意，考试不会考推导过程，但是结论一定要记住。",
    "如果样本量不够大，中心极限定理就不一定适用。",
    "接下来我用一个具体的例子来说明为什么梯度下降会收敛。",
    "有没有同学知道这里为什么要先做归一化？",
    "好，我们休息五分钟。",
    "第二种方法的计算量更小，但是对初始值比较敏感，所以在实际工程中通常会先用第一种方法粗略估计，再用第二种方法精细调整。",
];

const EN: &[&str] = &[
    "Let's pick up where we left off last week.",
    "The key idea here is that the error term is independent of the input.",
    "Can anyone tell me why we need a validation set?",
    "This will be on the midterm, so make sure you understand it.",
    "In practice, nobody computes the inverse of this matrix directly.",
    "Okay, let's take a five-minute break.",
    "If the learning rate is too large, the loss will oscillate and may never converge, which is exactly what you saw in homework three.",
    "Please read chapter four before Thursday.",
];

const LEGACY_SYSTEM: &str = "你是专业同声传译。把输入翻译成{target}。只输出自然译文，不要解释、不要复述原文、不要输出思考过程；人名、数字、专有名词要准确，识别错字按上下文理解。";

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum PromptStyle {
    Official,
    Legacy,
}

struct Args {
    model: PathBuf,
    lib_dir: Option<PathBuf>,
    threads: Vec<i32>,
    batch_threads: Vec<i32>,
    n_ctx: u32,
    gpu_layers: i32,
    styles: Vec<PromptStyle>,
    langs: Vec<(&'static str, &'static str)>,
    runs: usize,
    file: Option<PathBuf>,
    json: Option<PathBuf>,
    show_template: bool,
    quiet: bool,
}

fn usage() -> ! {
    eprintln!(
        "usage: li-bench --model FILE.gguf [options]\n\
         \x20      li-bench asr --sensevoice DIR [options]   (speech recognition; see `li-bench asr --help`)\n\
         \x20      li-bench fluid --model FILE.gguf --xasr DIR [options]   (live fluid pipeline; see `li-bench fluid --help`)\n\
         \n\
         --lib-dir DIR          directory with the ggml backend .so files (Android)\n\
         --threads 3,4,5        decode thread counts to test (default 4)\n\
         --batch-threads N,...  prefill thread counts (default: same as --threads)\n\
         --ctx N                context size (default 1536, as in the app)\n\
         --gpu-layers N         offload layers to a GPU backend if present (default 0)\n\
         --prompt official|legacy|both   prompt style (default official)\n\
         --dir zh-en|en-zh|both          translation direction (default both)\n\
         --file FILE            one sentence per line instead of the built-in set\n\
         --runs N               repeat the sentence set N times (default 1)\n\
         --json FILE            write every measurement as JSON\n\
         --show-template        print the model's chat template and a formatted prompt\n\
         --quiet                only print summaries"
    );
    std::process::exit(2)
}

fn parse_list(s: &str) -> Vec<i32> {
    s.split(',').filter_map(|p| p.trim().parse().ok()).collect()
}

fn parse_args() -> Args {
    let mut a = Args {
        model: PathBuf::new(),
        lib_dir: None,
        threads: vec![4],
        batch_threads: Vec::new(),
        n_ctx: 1536,
        gpu_layers: 0,
        styles: vec![PromptStyle::Official],
        langs: vec![("zh", "en"), ("en", "zh")],
        runs: 1,
        file: None,
        json: None,
        show_template: false,
        quiet: false,
    };
    let mut it = std::env::args().skip(1);
    while let Some(arg) = it.next() {
        let mut val = || it.next().unwrap_or_else(|| usage());
        match arg.as_str() {
            "--model" | "-m" => a.model = PathBuf::from(val()),
            "--lib-dir" => a.lib_dir = Some(PathBuf::from(val())),
            "--threads" | "-t" => a.threads = parse_list(&val()),
            "--batch-threads" => a.batch_threads = parse_list(&val()),
            "--ctx" => a.n_ctx = val().parse().unwrap_or_else(|_| usage()),
            "--gpu-layers" => a.gpu_layers = val().parse().unwrap_or_else(|_| usage()),
            "--prompt" => {
                a.styles = match val().as_str() {
                    "official" => vec![PromptStyle::Official],
                    "legacy" => vec![PromptStyle::Legacy],
                    "both" => vec![PromptStyle::Official, PromptStyle::Legacy],
                    _ => usage(),
                }
            }
            "--dir" => {
                a.langs = match val().as_str() {
                    "zh-en" => vec![("zh", "en")],
                    "en-zh" => vec![("en", "zh")],
                    "both" => vec![("zh", "en"), ("en", "zh")],
                    _ => usage(),
                }
            }
            "--file" => a.file = Some(PathBuf::from(val())),
            "--runs" => a.runs = val().parse().unwrap_or_else(|_| usage()),
            "--json" => a.json = Some(PathBuf::from(val())),
            "--show-template" => a.show_template = true,
            "--quiet" | "-q" => a.quiet = true,
            "--help" | "-h" => usage(),
            _ => {
                eprintln!("unknown argument: {arg}");
                usage()
            }
        }
    }
    if a.model.as_os_str().is_empty() || a.threads.is_empty() || a.runs == 0 {
        usage();
    }
    a
}

fn legacy_target_name(code: &str) -> &'static str {
    if code.starts_with("zh") {
        "简体中文"
    } else {
        "English"
    }
}

/// The prompt the Android app used before the switch to the official template.
fn legacy_prompt(text: &str, previous: Option<&str>, target: &str) -> (String, String) {
    let system = LEGACY_SYSTEM.replace("{target}", legacy_target_name(target));
    let user = match previous {
        Some(prev) if !prev.is_empty() => {
            let chars: Vec<char> = prev.chars().collect();
            let ctx: String = chars[chars.len().saturating_sub(260)..].iter().collect();
            format!("前文参考（仅用于理解代词与语境，不要重复翻译）：\n{ctx}\n\n请只翻译这一句：\n{text}")
        }
        _ => text.to_owned(),
    };
    (system, user)
}

/// Same budget rule as LiveController: short sentences get no slack, runaway repeats are capped.
fn max_tokens_for(text: &str) -> u32 {
    (text.chars().count() as u32 * 3 + 48).clamp(64, 280)
}

fn sentences_for(args: &Args, src: &str) -> Vec<String> {
    if let Some(file) = &args.file {
        let body = std::fs::read_to_string(file).unwrap_or_else(|e| {
            eprintln!("cannot read {}: {e}", file.display());
            std::process::exit(1)
        });
        return body
            .lines()
            .map(str::trim)
            .filter(|l| !l.is_empty())
            .map(String::from)
            .collect();
    }
    let set = if src == "zh" { ZH } else { EN };
    set.iter().map(|s| s.to_string()).collect()
}

fn run_one(
    model: &LlamaModel,
    style: PromptStyle,
    text: &str,
    prev: Option<&str>,
    src: &str,
    tgt: &str,
) -> Generation {
    let params = GenerateParams {
        max_tokens: max_tokens_for(text),
        temperature: 0.0,
    };
    let out = match style {
        PromptStyle::Official => {
            let user = hy_mt2_translation(text, src, tgt, &[]);
            model.generate(&ChatPrompt::user(&user), &params, &mut |_| {})
        }
        PromptStyle::Legacy => {
            let (system, user) = legacy_prompt(text, prev, tgt);
            model.generate(
                &ChatPrompt::with_system(&system, &user),
                &params,
                &mut |_| {},
            )
        }
    };
    out.unwrap_or_else(|e| {
        eprintln!("generation failed: {e}");
        std::process::exit(1)
    })
}

fn mean(xs: &[f64]) -> f64 {
    if xs.is_empty() {
        0.0
    } else {
        xs.iter().sum::<f64>() / xs.len() as f64
    }
}

fn percentile(xs: &[f64], p: f64) -> f64 {
    if xs.is_empty() {
        return 0.0;
    }
    let mut v = xs.to_vec();
    v.sort_by(|a, b| a.total_cmp(b));
    let idx = ((v.len() as f64 - 1.0) * p).round() as usize;
    v[idx.min(v.len() - 1)]
}

fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(std::env::var("RUST_LOG").unwrap_or_else(|_| "warn".into()))
        .with_writer(std::io::stderr)
        .init();
    if std::env::args().nth(1).as_deref() == Some("asr") {
        asr::run(std::env::args().skip(2));
        return;
    }
    if std::env::args().nth(1).as_deref() == Some("fluid") {
        fluid::run(std::env::args().skip(2));
        return;
    }
    let args = parse_args();

    core_llama::init_backend(args.lib_dir.as_deref());
    println!("backend: {}", core_llama::backend_summary());
    println!("system:  {}", core_llama::system_info().trim());

    let batch_list = if args.batch_threads.is_empty() {
        vec![0]
    } else {
        args.batch_threads.clone()
    };
    let mut records = Vec::new();
    let mut summaries = Vec::new();

    for &threads in &args.threads {
        for &batch_threads in &batch_list {
            let mut cfg = ModelConfig::new(&args.model);
            cfg.n_ctx = args.n_ctx;
            cfg.threads = threads;
            cfg.batch_threads = batch_threads;
            cfg.gpu_layers = args.gpu_layers;
            let load_started = Instant::now();
            let model = LlamaModel::load(&cfg).unwrap_or_else(|e| {
                eprintln!("{e}");
                std::process::exit(1)
            });
            let info = model.info().clone();
            println!(
                "\n== {} | {} | {:.0} MB | threads {} / prefill {} | gpu layers {} | loaded in {:.1}s | prompt format {:?}",
                info.path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default(),
                info.description,
                info.size_bytes as f64 / 1_048_576.0,
                info.threads,
                info.batch_threads,
                info.gpu_layers,
                load_started.elapsed().as_secs_f64(),
                info.prompt_format,
            );
            if args.show_template {
                println!(
                    "--- chat template ---\n{}\n---------------------",
                    info.chat_template.as_deref().unwrap_or("(none)")
                );
                let user = hy_mt2_translation("今天天气真好。", "zh", "en", &[]);
                let p = ChatPrompt::user(&user);
                let (text, _) = model.format_prompt(&p);
                let n = model.count_prompt_tokens(&p).unwrap_or(0);
                println!("--- formatted prompt ({n} tokens) ---\n{text}\n---------------------");
            }

            for &style in &args.styles {
                for &(src, tgt) in &args.langs {
                    let sentences = sentences_for(&args, src);
                    // Warm-up (not counted): pages the weights in and fills the template prefix cache.
                    let _ = run_one(&model, style, &sentences[0], None, src, tgt);
                    let mut totals = Vec::new();
                    let mut firsts = Vec::new();
                    let mut prefills = Vec::new();
                    let mut prefill_tps = Vec::new();
                    let mut decode_tps = Vec::new();
                    for run in 0..args.runs {
                        let mut prev: Option<&str> = None;
                        for s in &sentences {
                            let g = run_one(&model, style, s, prev, src, tgt);
                            let st = &g.stats;
                            // First visible text: what the user waits for before subtitles start moving.
                            let first_ms = st.first_piece.map(|d| d.as_secs_f64() * 1000.0);
                            totals.push(st.total.as_secs_f64() * 1000.0);
                            if let Some(ms) = first_ms {
                                firsts.push(ms);
                            }
                            prefills.push(st.prefill.as_secs_f64() * 1000.0);
                            prefill_tps.push(st.prefill_tokens_per_sec());
                            decode_tps.push(st.decode_tokens_per_sec());
                            if !args.quiet {
                                println!(
                                    "[{style:?} {src}->{tgt} run {}] total {:>5.0} ms | first text {:>5.0} ms | prefill {:>5.0} ms ({} new + {} cached tok, {:.0} tok/s) | decode {} tok {:.1} tok/s | {}",
                                    run + 1,
                                    st.total.as_secs_f64() * 1000.0,
                                    first_ms.unwrap_or(f64::NAN),
                                    st.prefill.as_secs_f64() * 1000.0,
                                    st.prompt_tokens - st.reused_tokens,
                                    st.reused_tokens,
                                    st.prefill_tokens_per_sec(),
                                    st.generated_tokens,
                                    st.decode_tokens_per_sec(),
                                    g.text.replace('\n', " / "),
                                );
                            }
                            records.push(json!({
                                "threads": info.threads,
                                "batch_threads": info.batch_threads,
                                "gpu_layers": info.gpu_layers,
                                "style": format!("{style:?}"),
                                "src": src,
                                "tgt": tgt,
                                "run": run + 1,
                                "source": s,
                                "output": g.text,
                                "prompt_tokens": st.prompt_tokens,
                                "reused_tokens": st.reused_tokens,
                                "generated_tokens": st.generated_tokens,
                                "prefill_ms": st.prefill.as_secs_f64() * 1000.0,
                                "decode_ms": st.decode.as_secs_f64() * 1000.0,
                                "total_ms": st.total.as_secs_f64() * 1000.0,
                                "first_piece_ms": first_ms,
                            }));
                            prev = Some(s);
                        }
                    }
                    let line = format!(
                        "threads {}/{} {style:?} {src}->{tgt}: mean {:.0} ms, p90 {:.0} ms per sentence | first text mean {:.0} ms | prefill mean {:.0} ms ({:.0} tok/s) | decode {:.1} tok/s",
                        info.threads,
                        info.batch_threads,
                        mean(&totals),
                        percentile(&totals, 0.9),
                        mean(&firsts),
                        mean(&prefills),
                        mean(&prefill_tps),
                        mean(&decode_tps),
                    );
                    println!("SUMMARY {line}");
                    summaries.push(line);
                }
            }
        }
    }

    println!("\n=== summary ===");
    for s in &summaries {
        println!("{s}");
    }
    if let Some(path) = &args.json {
        let doc = json!({
            "model": args.model.display().to_string(),
            "backend": core_llama::backend_summary(),
            "system_info": core_llama::system_info(),
            "results": records,
        });
        std::fs::write(path, serde_json::to_string_pretty(&doc).unwrap()).unwrap_or_else(|e| {
            eprintln!("cannot write {}: {e}", path.display());
        });
        println!("wrote {}", path.display());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_prompt_matches_the_app() {
        let (system, user) = legacy_prompt("第二句。", Some("第一句。"), "en");
        assert!(system.contains("把输入翻译成English。"));
        assert_eq!(user, "前文参考（仅用于理解代词与语境，不要重复翻译）：\n第一句。\n\n请只翻译这一句：\n第二句。");
        assert_eq!(legacy_prompt("x", None, "zh").1, "x");
    }

    #[test]
    fn token_budget_matches_live_controller() {
        assert_eq!(max_tokens_for("好"), 64);
        assert_eq!(max_tokens_for(&"字".repeat(20)), 108);
        assert_eq!(max_tokens_for(&"字".repeat(200)), 280);
    }
}
