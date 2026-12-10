//! One loaded model + context, with prompt-prefix KV reuse and streaming generation.

use std::ffi::{c_char, c_void, CString};
use std::path::PathBuf;
use std::ptr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use llama_sys as sys;

use crate::template::{self, JinjaTemplate, Message, PromptFormat};
use crate::{
    cstr_or_empty, foreground_busy, path_to_cstring, ForegroundScope, LlamaError, Result, REGISTRY,
};

/// Background prompts are fed in small chunks so the foreground gate can engage within about a
/// second even while a long (multi-thousand token) assistant prompt is being prefilled.
const BACKGROUND_PREFILL_CHUNK: i32 = 32;

#[derive(Debug, Clone)]
pub struct ModelConfig {
    pub path: PathBuf,
    /// Context length in tokens (prompt + output). Minimum 512.
    pub n_ctx: u32,
    /// Threads for token generation (memory-bound). The tablet run measured 4 as fastest on a
    /// Snapdragon 8 Gen 2; 6 made decoding collapse.
    pub threads: i32,
    /// Threads for prompt prefill (compute-bound). `0` = same as `threads`.
    pub batch_threads: i32,
    /// Logical batch for prefill. `0` = `min(n_ctx, 512)`.
    pub n_batch: u32,
    /// Layers to offload to a GPU backend, if one is registered. `0` = CPU only.
    pub gpu_layers: i32,
}

impl ModelConfig {
    pub fn new(path: impl Into<PathBuf>) -> Self {
        Self {
            path: path.into(),
            n_ctx: 2048,
            threads: 4,
            batch_threads: 0,
            n_batch: 0,
            gpu_layers: 0,
        }
    }
}

#[derive(Debug, Clone)]
pub struct ModelInfo {
    pub path: PathBuf,
    pub description: String,
    pub size_bytes: u64,
    pub n_params: u64,
    pub n_ctx: u32,
    pub n_batch: u32,
    pub threads: i32,
    pub batch_threads: i32,
    /// Layers actually placed on a GPU (0 also after a silent GPU -> CPU fallback).
    pub gpu_layers: i32,
    /// The GGUF's Jinja chat template, if it has one.
    pub chat_template: Option<String>,
    /// Which formatter will be used for chat prompts.
    pub prompt_format: PromptFormat,
}

/// A chat turn: optional system message plus one user message.
#[derive(Debug, Clone, Copy)]
pub struct ChatPrompt<'a> {
    pub system: Option<&'a str>,
    pub user: &'a str,
}

impl<'a> ChatPrompt<'a> {
    pub fn user(user: &'a str) -> Self {
        Self { system: None, user }
    }

    pub fn with_system(system: &'a str, user: &'a str) -> Self {
        Self {
            system: (!system.is_empty()).then_some(system),
            user,
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct GenerateParams {
    pub max_tokens: u32,
    /// `<= 0.05` = greedy (with top-k 16 and a 1.05 repetition penalty over the last 32 tokens).
    pub temperature: f32,
}

impl Default for GenerateParams {
    fn default() -> Self {
        Self {
            max_tokens: 256,
            temperature: 0.0,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct GenerateStats {
    pub prompt_tokens: usize,
    /// Prompt tokens served from the KV cache of the previous call.
    pub reused_tokens: usize,
    pub generated_tokens: usize,
    /// Time spent evaluating the (non-reused) prompt.
    pub prefill: Duration,
    /// Time from the end of prefill to the last token.
    pub decode: Duration,
    /// Time from the call to the first emitted piece (includes waiting for the model lock).
    pub first_piece: Option<Duration>,
    pub total: Duration,
    /// Time spent paused behind foreground work (background generations only).
    pub yielded: Duration,
}

impl GenerateStats {
    pub fn prefill_tokens_per_sec(&self) -> f64 {
        let n = self.prompt_tokens.saturating_sub(self.reused_tokens) as f64;
        let s = self.prefill.as_secs_f64();
        if s > 0.0 {
            n / s
        } else {
            0.0
        }
    }

    pub fn decode_tokens_per_sec(&self) -> f64 {
        let s = self.decode.as_secs_f64();
        if s > 0.0 {
            self.generated_tokens as f64 / s
        } else {
            0.0
        }
    }
}

#[derive(Debug, Clone)]
pub struct Generation {
    pub text: String,
    pub stats: GenerateStats,
    /// True when [`LlamaModel::cancel`] stopped the call; `text` holds what was produced so far.
    pub cancelled: bool,
}

/// A loaded GGUF model with its own context and KV cache. `Send + Sync`; calls are serialised.
pub struct LlamaModel {
    // Dropped before `cancel`, which the context's abort callback points at.
    inner: Mutex<Inner>,
    cancel: Box<AtomicBool>,
    background: AtomicBool,
    info: ModelInfo,
}

struct Inner {
    model: *mut sys::llama_model,
    ctx: *mut sys::llama_context,
    vocab: *const sys::llama_vocab,
    jinja: Option<JinjaTemplate>,
    builtin_template: Option<CString>,
    bos_text: String,
    prompt_batch: sys::llama_batch,
    single_batch: sys::llama_batch,
    cached: Vec<sys::llama_token>,
    n_ctx: i32,
    n_batch: i32,
}

// The raw pointers are owned by `Inner` and only used while holding the model's mutex.
unsafe impl Send for Inner {}

impl Drop for Inner {
    fn drop(&mut self) {
        unsafe {
            sys::llama_batch_free(self.prompt_batch);
            sys::llama_batch_free(self.single_batch);
            if !self.ctx.is_null() {
                sys::llama_free(self.ctx);
            }
            if !self.model.is_null() {
                sys::llama_model_free(self.model);
            }
        }
    }
}

unsafe extern "C" fn abort_callback(data: *mut c_void) -> bool {
    if data.is_null() {
        return false;
    }
    unsafe { &*(data as *const AtomicBool) }.load(Ordering::Relaxed)
}

struct Sampler(*mut sys::llama_sampler);

impl Drop for Sampler {
    fn drop(&mut self) {
        unsafe { sys::llama_sampler_free(self.0) }
    }
}

impl LlamaModel {
    /// Loads a GGUF model. Call [`crate::init_backend`] first.
    pub fn load(config: &ModelConfig) -> Result<Self> {
        crate::init_backend(None);
        if !config.path.is_file() {
            return Err(LlamaError::ModelNotFound(config.path.display().to_string()));
        }
        let path_c = path_to_cstring(&config.path)
            .ok_or_else(|| LlamaError::LoadFailed("path contains a NUL byte".into()))?;

        let n_ctx = config.n_ctx.max(512);
        let n_batch = if config.n_batch == 0 {
            n_ctx.min(512)
        } else {
            config.n_batch.min(n_ctx)
        };
        let threads = if config.threads > 0 {
            config.threads
        } else {
            4
        };
        let batch_threads = if config.batch_threads > 0 {
            config.batch_threads
        } else {
            threads
        };
        let cancel = Box::new(AtomicBool::new(false));
        let cancel_ptr = &*cancel as *const AtomicBool as *mut c_void;

        let _registry = REGISTRY.lock().unwrap_or_else(|e| e.into_inner());
        // Only models that ask for the GPU may touch it. An explicit (possibly empty) device list
        // also keeps CPU-only models from initialising a registered GPU backend at all.
        let gpu_devices = if config.gpu_layers > 0 {
            gpu_devices_locked()
        } else {
            Vec::new()
        };
        let requested_gpu_layers = if gpu_devices.is_empty() {
            0
        } else {
            config.gpu_layers
        };

        let try_init =
            |gpu_layers: i32| -> Option<(*mut sys::llama_model, *mut sys::llama_context)> {
                let mut devices: Vec<sys::ggml_backend_dev_t> = if gpu_layers > 0 {
                    gpu_devices.clone()
                } else {
                    Vec::new()
                };
                devices.push(ptr::null_mut());
                unsafe {
                    let mut mparams = sys::llama_model_default_params();
                    mparams.devices = devices.as_mut_ptr();
                    mparams.n_gpu_layers = gpu_layers;
                    mparams.use_extra_bufts = true;
                    let model = sys::llama_model_load_from_file(path_c.as_ptr(), mparams);
                    if model.is_null() {
                        return None;
                    }
                    let mut cparams = sys::llama_context_default_params();
                    cparams.n_ctx = n_ctx;
                    cparams.n_batch = n_batch;
                    cparams.n_ubatch = n_batch;
                    cparams.n_threads = threads;
                    cparams.n_threads_batch = batch_threads;
                    cparams.flash_attn_type = sys::llama_flash_attn_type_LLAMA_FLASH_ATTN_TYPE_AUTO;
                    cparams.offload_kqv = gpu_layers > 0;
                    cparams.op_offload = gpu_layers > 0;
                    cparams.no_perf = true;
                    cparams.abort_callback = Some(abort_callback);
                    cparams.abort_callback_data = cancel_ptr;
                    let ctx = sys::llama_init_from_model(model, cparams);
                    if ctx.is_null() {
                        sys::llama_model_free(model);
                        return None;
                    }
                    Some((model, ctx))
                }
            };

        let mut gpu_layers = requested_gpu_layers;
        let (model, ctx) = match try_init(gpu_layers) {
            Some(pair) => pair,
            None if gpu_layers > 0 => {
                tracing::warn!(target: "llama", "GPU initialisation failed, falling back to CPU");
                gpu_layers = 0;
                try_init(0)
                    .ok_or_else(|| LlamaError::LoadFailed(config.path.display().to_string()))?
            }
            None => return Err(LlamaError::LoadFailed(config.path.display().to_string())),
        };
        drop(_registry);

        let (prompt_batch, single_batch) = unsafe {
            (
                sys::llama_batch_init(n_batch as i32, 0, 1),
                sys::llama_batch_init(1, 0, 1),
            )
        };
        let vocab = unsafe { sys::llama_model_get_vocab(model) };
        let bos_text = token_text(vocab, unsafe { sys::llama_vocab_bos(vocab) });
        let eos_text = token_text(vocab, unsafe { sys::llama_vocab_eos(vocab) });
        let chat_template = unsafe {
            let p = sys::llama_model_chat_template(model, ptr::null());
            (!p.is_null()).then(|| cstr_or_empty(p))
        };
        let jinja = chat_template.as_deref().and_then(|src| match JinjaTemplate::new(src, &bos_text, &eos_text) {
            Ok(t) => Some(t),
            Err(e) => {
                tracing::warn!(target: "llama", "chat template not renderable ({e}); using llama.cpp's built-in formatter");
                None
            }
        });
        let builtin_template = chat_template.as_deref().and_then(|s| CString::new(s).ok());

        let inner = Inner {
            model,
            ctx,
            vocab,
            jinja,
            builtin_template,
            bos_text,
            prompt_batch,
            single_batch,
            cached: Vec::new(),
            n_ctx: n_ctx as i32,
            n_batch: n_batch as i32,
        };
        let prompt_format = inner
            .format(&[Message {
                role: "user",
                content: "ping",
            }])
            .1;
        let description = unsafe {
            let mut buf = vec![0u8; 256];
            let n = sys::llama_model_desc(model, buf.as_mut_ptr() as *mut c_char, buf.len());
            buf.truncate(n.max(0) as usize);
            String::from_utf8_lossy(&buf).into_owned()
        };
        let info = ModelInfo {
            path: config.path.clone(),
            description,
            size_bytes: unsafe { sys::llama_model_size(model) },
            n_params: unsafe { sys::llama_model_n_params(model) },
            n_ctx,
            n_batch,
            threads,
            batch_threads,
            gpu_layers,
            chat_template,
            prompt_format,
        };
        tracing::info!(
            target: "llama",
            "model ready: {} ({}), ctx={} batch={} threads={}/{} gpu_layers={} format={:?}",
            info.path.display(), info.description, n_ctx, n_batch, threads, batch_threads, gpu_layers, prompt_format
        );
        Ok(Self {
            inner: Mutex::new(inner),
            cancel,
            background: AtomicBool::new(false),
            info,
        })
    }

    pub fn info(&self) -> &ModelInfo {
        &self.info
    }

    /// Stops the running (or the next waiting-for-the-lock) generation as soon as possible.
    pub fn cancel(&self) {
        self.cancel.store(true, Ordering::Relaxed);
    }

    /// Marks generations on this model as background work that yields to foreground work.
    /// Clearing it while a background generation runs promotes that run (no priority inversion
    /// when the user starts waiting for it).
    pub fn set_background(&self, background: bool) {
        self.background.store(background, Ordering::Relaxed);
    }

    /// Drops the cached prompt prefix.
    pub fn clear_cache(&self) {
        let mut inner = self.lock();
        inner.clear_memory();
    }

    /// The exact text fed to the tokenizer for `prompt`, and how it was formatted.
    pub fn format_prompt(&self, prompt: &ChatPrompt<'_>) -> (String, PromptFormat) {
        self.lock().format(&messages(prompt))
    }

    /// Number of tokens `prompt` occupies after formatting.
    pub fn count_prompt_tokens(&self, prompt: &ChatPrompt<'_>) -> Result<usize> {
        let inner = self.lock();
        let (text, format) = inner.format(&messages(prompt));
        Ok(inner.tokenize(&text, format)?.len())
    }

    /// Runs one chat completion. `on_piece` receives UTF-8 complete text pieces as they are
    /// generated. Long prompts are trimmed from the start of the user message (oldest context).
    pub fn generate(
        &self,
        prompt: &ChatPrompt<'_>,
        params: &GenerateParams,
        on_piece: &mut dyn FnMut(&str),
    ) -> Result<Generation> {
        let started = Instant::now();
        let mut inner = self.lock();
        self.cancel.store(false, Ordering::Relaxed);
        let background_at_start = self.background.load(Ordering::Relaxed);
        // Counted for the whole call so background generations stay paused from prefill to the last token.
        let _foreground = ForegroundScope::enter(!background_at_start);
        let mut stats = GenerateStats::default();

        let max_tokens = params.max_tokens.max(1) as i32;
        let mut max_prompt = inner.n_ctx - (max_tokens + 16);
        if max_prompt < 128 {
            max_prompt = inner.n_ctx / 2;
        }

        let mut user = prompt.user.to_owned();
        if user.trim().is_empty() {
            return Err(LlamaError::EmptyPrompt);
        }
        let mut tokens = inner.tokenize_chat(prompt.system, &user)?;
        let mut guard = 0;
        while tokens.len() as i32 > max_prompt && user.len() > 64 && guard < 16 {
            let over = tokens.len() - max_prompt as usize;
            // Estimate bytes per token from this prompt (CJK text is ~3 bytes per character).
            let bytes_per_token = (user.len() as f64 / tokens.len() as f64).max(1.0);
            let mut cut =
                ((over as f64 * bytes_per_token * 1.15) as usize + 32).min(user.len() - 64);
            while !user.is_char_boundary(cut) {
                cut += 1;
            }
            tracing::warn!(target: "llama", "prompt too long ({} tokens), dropping {cut} leading bytes of user text", tokens.len());
            user.drain(..cut);
            tokens = inner.tokenize_chat(prompt.system, &user)?;
            guard += 1;
        }
        if tokens.is_empty() {
            return Err(LlamaError::EmptyPrompt);
        }
        if tokens.len() as i32 > max_prompt {
            return Err(LlamaError::PromptTooLong {
                tokens: tokens.len(),
                limit: max_prompt as usize,
            });
        }
        stats.prompt_tokens = tokens.len();

        // Reuse the KV cache for the matching prefix (template header, glossary, instruction),
        // leaving at least one token to evaluate so fresh logits exist.
        let max_reuse = tokens.len().saturating_sub(1);
        let limit = inner.cached.len().min(max_reuse);
        let mut common = inner.cached[..limit]
            .iter()
            .zip(&tokens)
            .take_while(|(a, b)| a == b)
            .count();
        unsafe {
            let mem = sys::llama_get_memory(inner.ctx);
            if common > 0 {
                if !sys::llama_memory_seq_rm(mem, 0, common as i32, -1) {
                    sys::llama_memory_clear(mem, false);
                    inner.cached.clear();
                    common = 0;
                }
            } else {
                sys::llama_memory_clear(mem, false);
                inner.cached.clear();
            }
        }
        stats.reused_tokens = common;

        // ---- prefill
        let prefill_started = Instant::now();
        let mut yielded = Duration::ZERO;
        let mut cancelled = false;
        let mut decode_rc = 0;
        let mut off = common;
        while off < tokens.len() {
            if !self.yield_to_foreground(&mut yielded) {
                cancelled = true;
                break;
            }
            let chunk = if self.background.load(Ordering::Relaxed) {
                inner.n_batch.min(BACKGROUND_PREFILL_CHUNK)
            } else {
                inner.n_batch
            } as usize;
            let n = chunk.min(tokens.len() - off);
            let last = tokens.len() - 1;
            unsafe {
                fill_batch(&mut inner.prompt_batch, &tokens[off..off + n], off, |idx| {
                    idx == last
                });
                decode_rc = sys::llama_decode(inner.ctx, inner.prompt_batch);
            }
            if decode_rc != 0 {
                cancelled = self.cancel.load(Ordering::Relaxed);
                break;
            }
            off += n;
        }
        stats.prefill = prefill_started.elapsed().saturating_sub(yielded);
        if cancelled || decode_rc != 0 {
            inner.truncate_cache_to(common);
            stats.yielded = yielded;
            stats.total = started.elapsed();
            if cancelled {
                return Ok(Generation {
                    text: String::new(),
                    stats,
                    cancelled: true,
                });
            }
            return Err(LlamaError::Decode(decode_rc));
        }
        inner.cached = tokens;

        // ---- decode
        let sampler = unsafe { build_sampler(inner.vocab, params.temperature) };
        let decode_started = Instant::now();
        let yielded_before_decode = yielded;
        let mut text = String::new();
        let mut pending: Vec<u8> = Vec::with_capacity(32);
        let mut n_past = inner.cached.len() as i32;
        let mut emit = |piece: String, stats: &mut GenerateStats, text: &mut String| {
            if piece.is_empty() {
                return;
            }
            if stats.first_piece.is_none() {
                stats.first_piece = Some(started.elapsed());
            }
            text.push_str(&piece);
            on_piece(&piece);
        };
        let mut piece_buf = vec![0u8; 256];
        while (stats.generated_tokens as i32) < max_tokens {
            if self.cancel.load(Ordering::Relaxed) {
                cancelled = true;
                break;
            }
            if n_past >= inner.n_ctx - 1 {
                break;
            }
            let id = unsafe { sys::llama_sampler_sample(sampler.0, inner.ctx, -1) };
            unsafe { sys::llama_sampler_accept(sampler.0, id) };
            if unsafe { sys::llama_vocab_is_eog(inner.vocab, id) } {
                break;
            }
            let bytes = unsafe { token_piece(inner.vocab, id, &mut piece_buf) };
            pending.extend_from_slice(bytes);
            let ready = drain_utf8(&mut pending);
            emit(ready, &mut stats, &mut text);

            if !self.yield_to_foreground(&mut yielded) {
                cancelled = true;
                break;
            }
            let rc = unsafe {
                fill_batch(&mut inner.single_batch, &[id], n_past as usize, |_| true);
                sys::llama_decode(inner.ctx, inner.single_batch)
            };
            if rc != 0 {
                cancelled = self.cancel.load(Ordering::Relaxed);
                // Keep the intact prompt so the next call still hits the cache.
                let keep = inner.cached.len();
                inner.truncate_cache_to(keep);
                if !cancelled {
                    // A real failure: don't hand back a truncated translation as if it were complete.
                    tracing::error!(target: "llama", "token decode failed: {rc}");
                    return Err(LlamaError::Decode(rc));
                }
                break;
            }
            n_past += 1;
            stats.generated_tokens += 1;
        }
        if !pending.is_empty() {
            let rest = String::from_utf8_lossy(&pending).into_owned();
            pending.clear();
            emit(rest, &mut stats, &mut text);
        }
        stats.decode = decode_started
            .elapsed()
            .saturating_sub(yielded - yielded_before_decode);
        stats.yielded = yielded;
        stats.total = started.elapsed();
        Ok(Generation {
            text,
            stats,
            cancelled,
        })
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Inner> {
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Waits while this is a background generation and foreground work is running.
    /// `background` is re-read every step, so clearing it promotes a paused run at once.
    /// Returns false if cancelled.
    fn yield_to_foreground(&self, yielded: &mut Duration) -> bool {
        let mut waited_since: Option<Instant> = None;
        while self.background.load(Ordering::Relaxed) && foreground_busy() {
            if self.cancel.load(Ordering::Relaxed) {
                break;
            }
            waited_since.get_or_insert_with(Instant::now);
            std::thread::sleep(Duration::from_millis(15));
        }
        if let Some(t) = waited_since {
            *yielded += t.elapsed();
        }
        !self.cancel.load(Ordering::Relaxed)
    }
}

impl Inner {
    fn format(&self, msgs: &[Message<'_>]) -> (String, PromptFormat) {
        if let Some(t) = &self.jinja {
            match t.render(msgs) {
                Ok(s) => return (s, PromptFormat::Jinja),
                Err(e) => tracing::warn!(target: "llama", "chat template render failed: {e}"),
            }
        }
        if let Some(tmpl) = &self.builtin_template {
            if let Some(s) = apply_builtin_template(tmpl, msgs) {
                return (s, PromptFormat::Builtin);
            }
        }
        (template::chatml(msgs), PromptFormat::ChatMl)
    }

    fn tokenize_chat(&self, system: Option<&str>, user: &str) -> Result<Vec<sys::llama_token>> {
        let prompt = ChatPrompt { system, user };
        let (text, format) = self.format(&messages(&prompt));
        self.tokenize(&text, format)
    }

    fn tokenize(&self, text: &str, format: PromptFormat) -> Result<Vec<sys::llama_token>> {
        // A Jinja template places BOS itself (as with HF `apply_chat_template`); the fallbacks
        // rely on the vocabulary's add-BOS setting, like llama.cpp's own CLI.
        let starts_with_bos = !self.bos_text.is_empty() && text.starts_with(&self.bos_text);
        let add_special = format != PromptFormat::Jinja && !starts_with_bos;
        let len = i32::try_from(text.len()).map_err(|_| LlamaError::Tokenize)?;
        let mut tokens: Vec<sys::llama_token> = vec![0; text.len() + 8];
        let mut n = unsafe {
            sys::llama_tokenize(
                self.vocab,
                text.as_ptr() as *const c_char,
                len,
                tokens.as_mut_ptr(),
                tokens.len() as i32,
                add_special,
                true,
            )
        };
        if n < 0 {
            tokens.resize((-n) as usize, 0);
            n = unsafe {
                sys::llama_tokenize(
                    self.vocab,
                    text.as_ptr() as *const c_char,
                    len,
                    tokens.as_mut_ptr(),
                    tokens.len() as i32,
                    add_special,
                    true,
                )
            };
        }
        if n < 0 {
            return Err(LlamaError::Tokenize);
        }
        tokens.truncate(n as usize);
        Ok(tokens)
    }

    fn clear_memory(&mut self) {
        unsafe { sys::llama_memory_clear(sys::llama_get_memory(self.ctx), false) };
        self.cached.clear();
    }

    /// Keeps the first `keep` cached tokens (dropping everything after), or clears on failure.
    fn truncate_cache_to(&mut self, keep: usize) {
        let ok = keep > 0
            && unsafe {
                sys::llama_memory_seq_rm(sys::llama_get_memory(self.ctx), 0, keep as i32, -1)
            };
        if ok {
            self.cached.truncate(keep);
        } else {
            self.clear_memory();
        }
    }
}

fn messages<'a>(prompt: &ChatPrompt<'a>) -> Vec<Message<'a>> {
    let mut v = Vec::with_capacity(2);
    if let Some(s) = prompt.system.filter(|s| !s.is_empty()) {
        v.push(Message {
            role: "system",
            content: s,
        });
    }
    v.push(Message {
        role: "user",
        content: prompt.user,
    });
    v
}

fn apply_builtin_template(tmpl: &CString, msgs: &[Message<'_>]) -> Option<String> {
    let owned: Vec<(CString, CString)> = msgs
        .iter()
        .map(|m| Some((CString::new(m.role).ok()?, CString::new(m.content).ok()?)))
        .collect::<Option<_>>()?;
    let chat: Vec<sys::llama_chat_message> = owned
        .iter()
        .map(|(r, c)| sys::llama_chat_message {
            role: r.as_ptr(),
            content: c.as_ptr(),
        })
        .collect();
    let total: usize = msgs.iter().map(|m| m.content.len() + m.role.len()).sum();
    let mut buf = vec![0u8; total * 2 + 256];
    for _ in 0..2 {
        let n = unsafe {
            sys::llama_chat_apply_template(
                tmpl.as_ptr(),
                chat.as_ptr(),
                chat.len(),
                true,
                buf.as_mut_ptr() as *mut c_char,
                buf.len() as i32,
            )
        };
        if n < 0 {
            return None;
        }
        if n as usize <= buf.len() {
            buf.truncate(n as usize);
            return String::from_utf8(buf).ok();
        }
        buf.resize(n as usize, 0);
    }
    None
}

fn token_text(vocab: *const sys::llama_vocab, token: sys::llama_token) -> String {
    if token < 0 {
        return String::new();
    }
    cstr_or_empty(unsafe { sys::llama_vocab_get_text(vocab, token) })
}

/// Returns the bytes of `token` (special tokens render empty, as in the JNI build).
unsafe fn token_piece(
    vocab: *const sys::llama_vocab,
    token: sys::llama_token,
    buf: &mut Vec<u8>,
) -> &[u8] {
    let mut n = unsafe {
        sys::llama_token_to_piece(
            vocab,
            token,
            buf.as_mut_ptr() as *mut c_char,
            buf.len() as i32,
            0,
            false,
        )
    };
    if n < 0 {
        buf.resize((-n) as usize + 1, 0);
        n = unsafe {
            sys::llama_token_to_piece(
                vocab,
                token,
                buf.as_mut_ptr() as *mut c_char,
                buf.len() as i32,
                0,
                false,
            )
        };
    }
    &buf[..n.max(0) as usize]
}

unsafe fn fill_batch(
    batch: &mut sys::llama_batch,
    tokens: &[sys::llama_token],
    first_pos: usize,
    wants_logits: impl Fn(usize) -> bool,
) {
    for (j, &tok) in tokens.iter().enumerate() {
        let pos = first_pos + j;
        unsafe {
            *batch.token.add(j) = tok;
            *batch.pos.add(j) = pos as sys::llama_pos;
            *batch.n_seq_id.add(j) = 1;
            *(*batch.seq_id.add(j)) = 0;
            *batch.logits.add(j) = wants_logits(pos) as i8;
        }
    }
    batch.n_tokens = tokens.len() as i32;
}

unsafe fn build_sampler(vocab: *const sys::llama_vocab, temperature: f32) -> Sampler {
    unsafe {
        let chain = sys::llama_sampler_chain_init(sys::llama_sampler_chain_default_params());
        let n_vocab = sys::llama_vocab_n_tokens(vocab);
        if temperature <= 0.05 {
            // top-k first so the penalty only looks at 16 candidates instead of the full vocabulary.
            sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_top_k(16));
            sys::llama_sampler_chain_add(
                chain,
                sys::llama_sampler_init_penalties(n_vocab, 32, 1.05, 0.0, 0.0),
            );
            sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_greedy());
        } else {
            sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_top_k(24));
            sys::llama_sampler_chain_add(
                chain,
                sys::llama_sampler_init_penalties(n_vocab, 64, 1.05, 0.0, 0.0),
            );
            sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_top_p(0.9, 1));
            sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_temp(temperature));
            sys::llama_sampler_chain_add(
                chain,
                sys::llama_sampler_init_dist(sys::LLAMA_DEFAULT_SEED),
            );
        }
        Sampler(chain)
    }
}

/// Takes the longest valid UTF-8 prefix out of `pending`. An incomplete sequence at the very end
/// is held back for the next token; invalid bytes become U+FFFD instead of stalling the stream.
pub(crate) fn drain_utf8(pending: &mut Vec<u8>) -> String {
    let mut out = String::new();
    loop {
        match std::str::from_utf8(pending) {
            Ok(s) => {
                out.push_str(s);
                pending.clear();
                return out;
            }
            Err(e) => {
                let valid = e.valid_up_to();
                out.push_str(unsafe { std::str::from_utf8_unchecked(&pending[..valid]) });
                match e.error_len() {
                    None => {
                        pending.drain(..valid);
                        return out;
                    }
                    Some(bad) => {
                        out.push('\u{FFFD}');
                        pending.drain(..valid + bad);
                    }
                }
            }
        }
    }
}

fn gpu_devices_locked() -> Vec<sys::ggml_backend_dev_t> {
    let mut out = Vec::new();
    unsafe {
        for i in 0..sys::ggml_backend_dev_count() {
            let dev = sys::ggml_backend_dev_get(i);
            let t = sys::ggml_backend_dev_type(dev);
            if t == sys::ggml_backend_dev_type_GGML_BACKEND_DEVICE_TYPE_GPU
                || t == sys::ggml_backend_dev_type_GGML_BACKEND_DEVICE_TYPE_IGPU
            {
                out.push(dev);
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::drain_utf8;

    #[test]
    fn utf8_holds_back_incomplete_tail() {
        let s = "你好".as_bytes();
        let mut p = s[..4].to_vec(); // "你" + first byte of "好"
        assert_eq!(drain_utf8(&mut p), "你");
        assert_eq!(p, &s[3..4]);
        p.extend_from_slice(&s[4..]);
        assert_eq!(drain_utf8(&mut p), "好");
        assert!(p.is_empty());
    }

    #[test]
    fn utf8_replaces_invalid_bytes() {
        let mut p = vec![b'a', 0xFF, b'b'];
        assert_eq!(drain_utf8(&mut p), "a\u{FFFD}b");
        assert!(p.is_empty());
    }
}
