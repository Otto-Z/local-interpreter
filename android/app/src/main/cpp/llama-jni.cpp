// llama.cpp bridge for the Android tablet build.
// Each Context owns one model + KV cache so translation and assistant models
// can be loaded independently.

#include <android/log.h>
#include <jni.h>
#include <sched.h>
#include <stdlib.h>
#include <sys/resource.h>
#include <unistd.h>
#if defined(_OPENMP)
#include <omp.h>
#endif

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "chat.h"
#include "common.h"
#include "llama.h"

#define LOG_TAG "LlamaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

struct LlamaContext {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    common_chat_templates_ptr templates;
    bool has_template = false;
    std::mutex mutex;
    std::atomic<bool> cancel{false};
    // Set per call: true for auto background work (class summaries, auto Q&A, corrections)
    // that must never compete with live translation for the CPU.
    std::atomic<bool> background{false};
    int32_t n_ctx = 2048;
    int32_t n_batch = 512;
    llama_batch prompt_batch{};
    llama_batch single_batch{};
    bool batches_ready = false;
    std::vector<llama_token> cached_tokens;
    // Layers actually placed on a GPU (0 = CPU only, also after a silent GPU -> CPU fallback).
    int32_t gpu_layers = 0;
    // Timing of the last generate() call, read by the app for diagnostics and the speed test:
    // prompt tokens, of which reused from the KV prefix cache, prefill time, generated tokens,
    // decode time, time from the call to the first emitted token (all times in microseconds),
    // guessed tokens checked by speculative decoding, of which accepted.
    int64_t last_stats[8] = {0, 0, 0, 0, 0, 0, 0, 0};
    // Optional placement of the compute threads: CPU affinity mask (0 = let the scheduler decide)
    // and nice value (0 = unchanged). Applied at the start of every generate() because each calling
    // thread gets its own OpenMP worker team.
    uint64_t cpu_mask = 0;
    int32_t thread_nice = 0;
    int32_t n_threads = 4;
    int32_t n_threads_batch = 4;
};

// The backend registry is a plain vector inside ggml: loading the OpenCL module while another
// thread enumerates devices (a concurrent model load) would be a data race. Everything that reads
// or changes the registry, including model/context creation, holds this lock.
static std::mutex g_registry_mutex;

// ---------------------------------------------------------------------------------------------
// Foreground-priority gate.
//
// A tablet has 4-6 fast cores. When the assistant model (up to 4B) generates a summary or an
// auto-answer at the same time as the translator, both run at well under half speed and the
// subtitle visibly stalls. Background generations therefore pause between decode steps for as
// long as foreground work is in flight, and resume by themselves afterwards (no work is lost).
//
// Foreground = any non-background generation (live/draft translation, user-initiated questions)
// plus an explicit, self-expiring hold the app sets while a final ASR pass is pending.
// ---------------------------------------------------------------------------------------------
static std::atomic<int> g_foreground_generating{0};
static std::atomic<int64_t> g_foreground_hold_until_ms{0};

static int64_t steady_now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

static bool foreground_busy() {
    return g_foreground_generating.load(std::memory_order_relaxed) > 0 ||
           steady_now_ms() < g_foreground_hold_until_ms.load(std::memory_order_relaxed);
}

struct ForegroundScope {
    const bool active;
    explicit ForegroundScope(bool a) : active(a) {
        if (active) g_foreground_generating.fetch_add(1, std::memory_order_relaxed);
    }
    ~ForegroundScope() {
        if (active) g_foreground_generating.fetch_sub(1, std::memory_order_relaxed);
    }
    ForegroundScope(const ForegroundScope &) = delete;
    ForegroundScope &operator=(const ForegroundScope &) = delete;
};

// Background prompts are fed in small chunks so the gate can engage within about a second
// even while a long (multi-thousand token) assistant prompt is being prefilled.
static const int32_t BACKGROUND_PREFILL_CHUNK = 32;
// Speculative decoding with a text guess: how many guessed tokens to check in one pass. Starts at
// SPEC_START, doubles while every guess is right (up to SPEC_MAX), halves after a miss (down to
// SPEC_MIN). SPEC_REALIGN = how far ahead in the guess to look when the model leaves out a word.
static const int32_t SPEC_START = 6;
static const int32_t SPEC_MIN = 2;
static const int32_t SPEC_MAX = 32;
static const size_t SPEC_REALIGN = 4;

static bool llama_abort_cb(void *data) {
    auto *h = static_cast<LlamaContext *>(data);
    return h && h->cancel.load(std::memory_order_relaxed);
}

// Returns how many leading bytes of `s` can be emitted immediately.
// Only an incomplete multi-byte UTF-8 sequence at the very end of `s` is held back;
// invalid bytes are allowed through so utf8_to_utf16 turns them into U+FFFD instead of
// stalling all subsequent streaming tokens forever.
static size_t utf8_flushable_len(const std::string &s) {
    size_t i = 0;
    const size_t len = s.size();
    while (i < len) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        size_t need = 0;
        if (c < 0x80) {
            i += 1;
            continue;
        } else if ((c & 0xE0) == 0xC0) {
            need = 2;
        } else if ((c & 0xF0) == 0xE0) {
            need = 3;
        } else if ((c & 0xF8) == 0xF0) {
            need = 4;
        } else {
            // Invalid lead byte: advance past it so it is replaced rather than stalling the stream.
            i += 1;
            continue;
        }
        if (i + need > len) {
            // Check whether existing trailing bytes are valid continuation bytes; if so, wait for more.
            bool partial_ok = true;
            for (size_t k = i + 1; k < len; ++k) {
                if ((static_cast<unsigned char>(s[k]) & 0xC0) != 0x80) {
                    partial_ok = false;
                    break;
                }
            }
            if (partial_ok) {
                return i;
            }
            // Broken sequence even before end: let it flush as U+FFFD.
            i += 1;
            continue;
        }
        bool valid = true;
        for (size_t k = 1; k < need; ++k) {
            if ((static_cast<unsigned char>(s[i + k]) & 0xC0) != 0x80) {
                valid = false;
                break;
            }
        }
        i += valid ? need : 1;
    }
    return len;
}

static std::u16string utf8_to_utf16(const std::string &s) {
    std::u16string out;
    out.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        uint32_t cp = 0;
        unsigned char c = s[i];
        if (c < 0x80) {
            cp = c;
            i += 1;
        } else if ((c >> 5) == 0x6 && i + 1 < s.size()) {
            cp = ((c & 0x1F) << 6) | (s[i + 1] & 0x3F);
            i += 2;
        } else if ((c >> 4) == 0xE && i + 2 < s.size()) {
            cp = ((c & 0x0F) << 12) | ((s[i + 1] & 0x3F) << 6) | (s[i + 2] & 0x3F);
            i += 3;
        } else if ((c >> 3) == 0x1E && i + 3 < s.size()) {
            cp = ((c & 0x07) << 18) | ((s[i + 1] & 0x3F) << 12) |
                 ((s[i + 2] & 0x3F) << 6) | (s[i + 3] & 0x3F);
            i += 4;
        } else {
            // Invalid byte: replace and advance.
            cp = 0xFFFD;
            i += 1;
        }
        if (cp <= 0xFFFF) {
            out.push_back((char16_t) cp);
        } else {
            cp -= 0x10000;
            out.push_back((char16_t) (0xD800 + (cp >> 10)));
            out.push_back((char16_t) (0xDC00 + (cp & 0x3FF)));
        }
    }
    return out;
}

static jstring to_jstring(JNIEnv *env, const std::string &s) {
    std::u16string u = utf8_to_utf16(s);
    return env->NewString(reinterpret_cast<const jchar *>(u.data()), (jsize) u.size());
}

static std::string jstring_to_string(JNIEnv *env, jstring js) {
    if (!js) return {};
    const jchar *chars = env->GetStringChars(js, nullptr);
    jsize len = env->GetStringLength(js);
    std::u16string u(reinterpret_cast<const char16_t *>(chars), (size_t) len);
    env->ReleaseStringChars(js, chars);
    std::string out;
    out.reserve(u.size());
    for (size_t i = 0; i < u.size(); ++i) {
        uint32_t cp = u[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < u.size()) {
            uint32_t lo = u[i + 1];
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                i++;
            }
        }
        if (cp < 0x80) {
            out.push_back((char) cp);
        } else if (cp < 0x800) {
            out.push_back((char) (0xC0 | (cp >> 6)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back((char) (0xE0 | (cp >> 12)));
            out.push_back((char) (0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        } else {
            out.push_back((char) (0xF0 | (cp >> 18)));
            out.push_back((char) (0x80 | ((cp >> 12) & 0x3F)));
            out.push_back((char) (0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        }
    }
    return out;
}

static void android_log_callback(ggml_log_level level, const char *text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR) LOGE("%s", text);
    else if (level == GGML_LOG_LEVEL_WARN) LOGW("%s", text);
}

extern "C" JNIEXPORT void JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_init(JNIEnv *env, jclass, jstring libDir) {
    llama_log_set(android_log_callback, nullptr);
    // Debug builds with the Rust core share this process and libllama.so: when the core has loaded
    // the backends already, loading them again would register every device twice.
    if (libDir && ggml_backend_dev_count() > 0) {
        LOGI("backends already loaded in this process (%zu device(s))", ggml_backend_dev_count());
    } else if (libDir) {
        const char *path = env->GetStringUTFChars(libDir, nullptr);
        LOGI("loading backends from %s", path);
        ggml_backend_load_all_from_path(path);
        env->ReleaseStringUTFChars(libDir, path);
    }
    llama_backend_init();
    size_t dev_count = ggml_backend_dev_count();
    LOGI("llama backend initialized: %zu device(s)", dev_count);
    for (size_t i = 0; i < dev_count; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        LOGI("  backend[%zu]: %s (%s)", i, ggml_backend_dev_name(dev), ggml_backend_dev_description(dev));
    }
}

// Caller must hold g_registry_mutex.
static std::vector<ggml_backend_dev_t> gpu_devices_locked() {
    std::vector<ggml_backend_dev_t> out;
    const size_t dev_count = ggml_backend_dev_count();
    for (size_t i = 0; i < dev_count; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        enum ggml_backend_dev_type t = ggml_backend_dev_type(dev);
        if (t == GGML_BACKEND_DEVICE_TYPE_GPU || t == GGML_BACKEND_DEVICE_TYPE_IGPU) {
            out.push_back(dev);
        }
    }
    return out;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_nativeHasGpuBackend(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    return gpu_devices_locked().empty() ? JNI_FALSE : JNI_TRUE;
}

// Loads the opt-in OpenCL (Adreno) backend module once per process and returns the description of
// the first usable GPU, or "" when the module is missing, the vendor driver cannot be loaded, or the
// GPU is not supported (ggml drops non-Adreno / pre-OpenCL-2.0 devices during the probe).
extern "C" JNIEXPORT jstring JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_nativeLoadOpenCl(JNIEnv *env, jclass, jstring libDir,
                                                                  jstring cacheDir) {
    std::lock_guard<std::mutex> lock(g_registry_mutex);
#ifdef LOCAL_OPENCL_MODULE
    static bool attempted = false;
    if (!attempted) {
        attempted = true;
        // Compiling the ~250 OpenCL kernels takes a while on first use; without a writable cache
        // directory (Android has no TMPDIR) ggml would recompile them on every model load.
        const std::string cache = jstring_to_string(env, cacheDir);
        if (!cache.empty()) setenv("GGML_OPENCL_KERNEL_CACHE_DIR", cache.c_str(), 1);
        const std::string path = jstring_to_string(env, libDir) + "/" + LOCAL_OPENCL_MODULE;
        LOGI("loading OpenCL backend %s", path.c_str());
        ggml_backend_reg_t reg = ggml_backend_load(path.c_str());
        if (reg) {
            LOGI("OpenCL backend loaded: %zu usable device(s)", ggml_backend_reg_dev_count(reg));
        } else {
            LOGW("OpenCL backend unavailable (vendor libOpenCL.so missing or not accessible)");
        }
    }
    for (ggml_backend_dev_t dev : gpu_devices_locked()) {
        ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(dev);
        const char *reg_name = reg ? ggml_backend_reg_name(reg) : nullptr;
        if (reg_name && std::strcmp(reg_name, "OpenCL") == 0) {
            const char *desc = ggml_backend_dev_description(dev);
            return to_jstring(env, desc && desc[0] ? desc : ggml_backend_dev_name(dev));
        }
    }
#else
    (void) libDir;
    (void) cacheDir;
#endif
    return to_jstring(env, "");
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_nativeBackendSummary(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    const size_t dev_count = ggml_backend_dev_count();
    std::string out;
    for (size_t i = 0; i < dev_count; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        const char *name = ggml_backend_dev_name(dev);
        const char *desc = ggml_backend_dev_description(dev);
        if (!out.empty()) out += " + ";
        if (name && name[0]) out += name;
        if (desc && desc[0] && (!name || std::strcmp(name, desc) != 0)) {
            out += " (";
            out += desc;
            out += ")";
        }
    }
    if (out.empty()) out = "CPU";
    return to_jstring(env, out);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_create(JNIEnv *env, jclass, jstring modelPath,
                                                        jint nCtx, jint nThreads, jint nThreadsBatch,
                                                        jint nGpuLayers) {
    const char *path = env->GetStringUTFChars(modelPath, nullptr);
    const std::string path_str(path ? path : "");
    env->ReleaseStringUTFChars(modelPath, path);

    std::lock_guard<std::mutex> registry_lock(g_registry_mutex);
    // Only models that asked for the GPU may touch it. An explicit (possibly empty) device list also
    // keeps CPU-only models from initialising a registered GPU backend at all, which for OpenCL
    // would compile every kernel and reserve its scratch buffers for nothing.
    const std::vector<ggml_backend_dev_t> gpu_devs =
        nGpuLayers > 0 ? gpu_devices_locked() : std::vector<ggml_backend_dev_t>{};
    const int32_t requested_gpu_layers = gpu_devs.empty() ? 0 : nGpuLayers;

    auto *h = new LlamaContext();
    h->n_ctx = nCtx < 512 ? 512 : nCtx;
    h->n_batch = h->n_ctx < 512 ? h->n_ctx : 512;

    const int32_t threads = nThreads > 0 ? nThreads : 4;
    const int32_t online = std::max(1, (int32_t) sysconf(_SC_NPROCESSORS_ONLN));
    // Prefill is compute-bound while token decode is memory-bandwidth-bound; when user allows >=4 threads,
    // use up to (online - 1, capped at 6) for faster prompt prefill without hurting UI responsiveness.
    const int32_t batch_threads = nThreadsBatch > 0 ? nThreadsBatch
        : threads >= 4 ? std::min(6, std::max(threads, online - 1))
        : threads;

    auto try_init = [&](int32_t gpu_layers) -> bool {
        std::vector<ggml_backend_dev_t> devices;
        if (gpu_layers > 0) devices = gpu_devs;
        devices.push_back(nullptr);

        llama_model_params mparams = llama_model_default_params();
        mparams.devices = devices.data();
        mparams.n_gpu_layers = gpu_layers;
        mparams.use_extra_bufts = true;

        LOGI("loading model %s (gpu_layers=%d)", path_str.c_str(), gpu_layers);
        llama_model *model = llama_model_load_from_file(path_str.c_str(), mparams);
        if (!model) {
            LOGE("failed to load model (gpu_layers=%d)", gpu_layers);
            return false;
        }

        llama_context_params cparams = llama_context_default_params();
        cparams.n_ctx = h->n_ctx;
        cparams.n_batch = h->n_batch;
        cparams.n_ubatch = h->n_batch;
        cparams.n_threads = threads;
        cparams.n_threads_batch = batch_threads;
        cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        cparams.offload_kqv = gpu_layers > 0;
        cparams.op_offload = gpu_layers > 0;
        cparams.no_perf = true;
        cparams.abort_callback = llama_abort_cb;
        cparams.abort_callback_data = h;
        llama_context *ctx = llama_init_from_model(model, cparams);
        if (!ctx) {
            LOGE("failed to create context (gpu_layers=%d)", gpu_layers);
            llama_model_free(model);
            return false;
        }
        h->model = model;
        h->ctx = ctx;
        return true;
    };

    int32_t active_gpu_layers = requested_gpu_layers;
    if (!try_init(requested_gpu_layers)) {
        if (requested_gpu_layers > 0) {
            LOGW("GPU initialization failed, seamlessly falling back to CPU backend");
            active_gpu_layers = 0;
            if (!try_init(0)) {
                delete h;
                return 0;
            }
        } else {
            delete h;
            return 0;
        }
    }

    h->gpu_layers = active_gpu_layers;
    h->n_threads = threads;
    h->n_threads_batch = batch_threads;
    h->prompt_batch = llama_batch_init(h->n_batch, 0, 1);
    h->single_batch = llama_batch_init(1, 0, 1);
    h->batches_ready = true;

    try {
        h->templates = common_chat_templates_init(h->model, "");
        h->has_template = h->templates != nullptr;
    } catch (...) {
        h->has_template = false;
    }
    LOGI("model ready, ctx=%d threads=%d batch_threads=%d gpu_layers=%d",
         h->n_ctx, threads, batch_threads, active_gpu_layers);
    return reinterpret_cast<jlong>(h);
}

// Pins the calling thread and its OpenMP compute team to h->cpu_mask and/or sets their nice value.
// Returns true if the calling thread's own placement was changed (the caller restores it afterwards,
// since JNI calls arrive on shared Kotlin IO threads).
static bool apply_thread_policy(LlamaContext *h, cpu_set_t *saved_mask, int *saved_nice) {
    if (h->cpu_mask == 0 && h->thread_nice == 0) return false;
    CPU_ZERO(saved_mask);
    sched_getaffinity(0, sizeof(cpu_set_t), saved_mask);
    *saved_nice = getpriority(PRIO_PROCESS, 0);
    cpu_set_t want;
    CPU_ZERO(&want);
    for (int i = 0; i < 64 && i < CPU_SETSIZE; ++i) {
        if (h->cpu_mask & (1ULL << i)) CPU_SET(i, &want);
    }
    const uint64_t mask = h->cpu_mask;
    const int32_t nice_value = h->thread_nice;
    auto apply = [&]() {
        if (mask != 0) sched_setaffinity(0, sizeof(cpu_set_t), &want);
        if (nice_value != 0) setpriority(PRIO_PROCESS, 0, nice_value);
    };
#if defined(_OPENMP)
    const int team = std::max(h->n_threads, h->n_threads_batch);
#pragma omp parallel num_threads(team)
    { apply(); }
#endif
    apply();
    return true;
}

static void restore_thread_policy(const cpu_set_t *saved_mask, int saved_nice) {
    sched_setaffinity(0, sizeof(cpu_set_t), saved_mask);
    setpriority(PRIO_PROCESS, 0, saved_nice);
}

static std::string format_prompt(LlamaContext *h, const std::string &system,
                                 const std::string &user) {
    if (h->has_template) {
        try {
            common_chat_templates_inputs inputs;
            inputs.use_jinja = true;
            inputs.add_generation_prompt = true;
            inputs.enable_thinking = false;
            if (!system.empty()) {
                common_chat_msg m;
                m.role = "system";
                m.content = system;
                inputs.messages.push_back(m);
            }
            common_chat_msg um;
            um.role = "user";
            um.content = user;
            inputs.messages.push_back(um);
            auto params = common_chat_templates_apply(h->templates.get(), inputs);
            return params.prompt.str();
        } catch (const std::exception &e) {
            LOGW("chat template failed: %s", e.what());
        } catch (...) {
            LOGW("chat template failed");
        }
    }
    std::string out;
    if (!system.empty()) out += "<|im_start|>system\n" + system + "<|im_end|>\n";
    out += "<|im_start|>user\n" + user + "<|im_end|>\n<|im_start|>assistant\n";
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_generate(
        JNIEnv *env, jclass, jlong handle, jstring jsystem, jstring juser,
        jint maxTokens, jfloat temperature, jobject callback, jstring jassistantPrefix, jstring jdraft) {
    auto *h = reinterpret_cast<LlamaContext *>(handle);
    if (!h) return env->NewStringUTF("");
    std::lock_guard<std::mutex> lock(h->mutex);
    h->cancel.store(false, std::memory_order_relaxed);
    const bool background = h->background.load(std::memory_order_relaxed);
    // Counted for the whole call, so background generations stay paused from prefill to last token.
    ForegroundScope foreground(!background);
    // Returns false if the generation was cancelled while waiting for foreground work to finish.
    // `h->background` is re-read on every step: the app clears it when a user-initiated request
    // starts waiting for this model, so a paused background job finishes at full speed instead of
    // keeping the user waiting behind it (no priority inversion).
    auto yield_to_foreground = [&]() -> bool {
        while (h->background.load(std::memory_order_relaxed) && foreground_busy()) {
            if (h->cancel.load(std::memory_order_relaxed)) return false;
            std::this_thread::sleep_for(std::chrono::milliseconds(15));
        }
        return !h->cancel.load(std::memory_order_relaxed);
    };

    const int64_t call_start_us = ggml_time_us();
    std::fill(std::begin(h->last_stats), std::end(h->last_stats), 0);
    std::string system = jstring_to_string(env, jsystem);
    std::string user = jstring_to_string(env, juser);
    // Forced start of the reply (incremental translation: the already-stable part of the
    // translation). It goes after the generation prompt, so the KV cache reuses template + source
    // and only the new tail is decoded. The returned text does not include it.
    const std::string assistant_prefix = jassistantPrefix ? jstring_to_string(env, jassistantPrefix) : std::string();
    if (user.empty()) {
        return env->NewStringUTF("");
    }
    std::string full;
    full.reserve((size_t) std::max(64, maxTokens) * 3);

    const llama_vocab *vocab = llama_model_get_vocab(h->model);
    int32_t reserve = maxTokens + 16;
    int32_t max_prompt = h->n_ctx - reserve;
    if (max_prompt < 128) max_prompt = h->n_ctx / 2;

    auto tokenize_prompt = [&](const std::string &u) {
        std::string p = format_prompt(h, system, u) + assistant_prefix;
        return common_tokenize(h->ctx, p, false, true);
    };

    std::vector<llama_token> tokens = tokenize_prompt(user);
    int guard = 0;
    while ((int32_t) tokens.size() > max_prompt && user.size() > 64 && guard < 8) {
        size_t over = (size_t) ((int32_t) tokens.size() - max_prompt);
        size_t cut = over * 2 + 32;
        if (cut > user.size() - 64) cut = user.size() - 64;
        // Never cut in the middle of a UTF-8 sequence: advance to the next lead byte.
        while (cut < user.size() && (((unsigned char) user[cut]) & 0xC0) == 0x80) cut++;
        LOGW("prompt too long (%zu tokens), dropping %zu user chars", tokens.size(), cut);
        user.erase(0, cut);
        tokens = tokenize_prompt(user);
        guard++;
    }
    if (tokens.empty()) {
        return env->NewStringUTF("");
    }
    if ((int32_t) tokens.size() > max_prompt) {
        LOGE("prompt still too long after trimming: %zu > %d", tokens.size(), max_prompt);
        return env->NewStringUTF("");
    }

    cpu_set_t saved_mask;
    int saved_nice = 0;
    const bool policy_applied = apply_thread_policy(h, &saved_mask, &saved_nice);
    struct PolicyRestore {
        bool active;
        const cpu_set_t *mask;
        int nice;
        ~PolicyRestore() { if (active) restore_thread_policy(mask, nice); }
    } policy_restore{policy_applied, &saved_mask, saved_nice};

    llama_memory_t mem = llama_get_memory(h->ctx);
    // Reuse KV cache for matching prompt prefix (e.g. identical system prompt + glossary
    // across consecutive translations), leaving at least 1 token to decode for fresh logits.
    size_t common_prefix = 0;
    const size_t max_reuse = tokens.size() > 1 ? tokens.size() - 1 : 0;
    const size_t limit = std::min(h->cached_tokens.size(), max_reuse);
    while (common_prefix < limit && h->cached_tokens[common_prefix] == tokens[common_prefix]) {
        common_prefix++;
    }
    if (common_prefix > 0) {
        if (!llama_memory_seq_rm(mem, 0, (llama_pos) common_prefix, -1)) {
            llama_memory_clear(mem, false);
            h->cached_tokens.clear();
            common_prefix = 0;
        }
    } else {
        llama_memory_clear(mem, false);
        h->cached_tokens.clear();
    }

    const int32_t n_batch = background ? std::min(h->n_batch, BACKGROUND_PREFILL_CHUNK) : h->n_batch;
    llama_batch &batch = h->prompt_batch;
    h->last_stats[0] = (int64_t) tokens.size();
    h->last_stats[1] = (int64_t) common_prefix;
    const int64_t prefill_start_us = ggml_time_us();
    int32_t rc = 0;
    bool cancelled = false;
    for (int32_t off = (int32_t) common_prefix; off < (int32_t) tokens.size(); off += n_batch) {
        if (!yield_to_foreground() || h->cancel.load(std::memory_order_relaxed)) {
            cancelled = true;
            break;
        }
        int32_t n = std::min(n_batch, (int32_t) tokens.size() - off);
        for (int32_t j = 0; j < n; ++j) {
            int32_t idx = off + j;
            batch.token[j] = tokens[idx];
            batch.pos[j] = idx;
            batch.n_seq_id[j] = 1;
            batch.seq_id[j][0] = 0;
            batch.logits[j] = (idx == (int32_t) tokens.size() - 1);
        }
        batch.n_tokens = n;
        rc = llama_decode(h->ctx, batch);
        if (rc != 0) {
            if (h->cancel.load(std::memory_order_relaxed)) cancelled = true;
            break;
        }
    }
    if (cancelled || rc != 0) {
        if (rc != 0 && !cancelled) LOGE("prompt decode failed: %d", rc);
        // Only preserve cached_tokens up to common_prefix that was already intact before prefill.
        if (common_prefix > 0 && llama_memory_seq_rm(mem, 0, (llama_pos) common_prefix, -1)) {
            h->cached_tokens.resize(common_prefix);
        } else {
            h->cached_tokens.clear();
            llama_memory_clear(mem, false);
        }
        return env->NewStringUTF("");
    }
    h->cached_tokens = tokens;
    h->last_stats[2] = ggml_time_us() - prefill_start_us;
    const int64_t decode_start_us = ggml_time_us();

    const llama_token eos_token = llama_vocab_eos(vocab);
    const llama_token eot_token = llama_vocab_eot(vocab);

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (temperature <= 0.05f) {
        // 先用 top_k(16) 将候选从 ~15 万词表裁至 16，再做重复惩罚与贪心采样，
        // 避免 llama_sampler_penalties 对全词表逐 token 做哈希表查找。
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(16));
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(
                llama_vocab_n_tokens(vocab), 32, 1.05f, 0.0f, 0.0f));
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        // 先用 top_k(24) 裁掉绝大部分候选，使后续 penalties 与 top_p 只处理 24 个候选。
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(24));
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(
                llama_vocab_n_tokens(vocab), 64, 1.05f, 0.0f, 0.0f));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    llama_pos n_past = (llama_pos) tokens.size();

    jclass cbClass = nullptr;
    jmethodID cbMethod = nullptr;
    if (callback) {
        cbClass = env->GetObjectClass(callback);
        cbMethod = env->GetMethodID(cbClass, "onToken", "(Ljava/lang/String;)V");
    }

    // Speculative decoding with a text guess, e.g. the previous translation of the same sentence
    // (the incremental draft, or the preview translation). The guessed tokens are checked in one
    // batch; the ones the model agrees with are kept, so the output is the same as plain greedy
    // decoding, only the agreeing stretch costs one batched pass instead of one pass per token.
    // Only with greedy decoding: with sampling the result would depend on the guess.
    std::vector<llama_token> draft;
    if (jdraft && temperature <= 0.05f) {
        const std::string d = jstring_to_string(env, jdraft);
        if (!d.empty()) draft = common_tokenize(h->ctx, d, false, false);
    }

    std::string pending;
    pending.reserve(32);
    int32_t generated = 0;
    llama_batch &single = h->single_batch;

    auto is_eog = [&](llama_token id) {
        return id == eos_token || id == eot_token || llama_vocab_is_eog(vocab, id);
    };
    // Same calls as before speculative decoding existed (sample, which accepts, then accept again),
    // so the repetition penalty sees exactly the same history either way.
    auto sample_at = [&](int32_t idx) {
        llama_token id = llama_sampler_sample(smpl, h->ctx, idx);
        llama_sampler_accept(smpl, id);
        return id;
    };
    auto emit = [&](llama_token id) {
        char stackbuf[256];
        std::vector<char> dyn;
        const char *src = stackbuf;
        int32_t n = llama_token_to_piece(vocab, id, stackbuf, sizeof(stackbuf), 0, false);
        if (n < 0) {
            dyn.resize((size_t) (-n) + 1);
            n = llama_token_to_piece(vocab, id, dyn.data(), (int32_t) dyn.size(), 0, false);
            src = dyn.data();
        }
        if (n <= 0) return;
        pending.append(src, (size_t) n);
        const size_t flush_len = utf8_flushable_len(pending);
        if (flush_len > 0 && h->last_stats[5] == 0) h->last_stats[5] = ggml_time_us() - call_start_us;
        if (flush_len == 0) return;
        std::string piece = pending.substr(0, flush_len);
        pending.erase(0, flush_len);
        full += piece;
        if (callback && cbMethod) {
            jstring js = to_jstring(env, piece);
            env->CallVoidMethod(callback, cbMethod, js);
            env->DeleteLocalRef(js);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                callback = nullptr;
            }
        }
    };
    // After a failed decode keep the intact prompt so the next translation still hits the KV cache.
    auto drop_generated_kv = [&]() {
        if (h->cached_tokens.empty() ||
            !llama_memory_seq_rm(mem, 0, (llama_pos) h->cached_tokens.size(), -1)) {
            h->cached_tokens.clear();
            llama_memory_clear(mem, false);
        }
    };

    size_t dj = 0;              // next guessed token to compare with
    int32_t spec_len = SPEC_START;
    int64_t spec_checked = 0;
    int64_t spec_accepted = 0;
    llama_token id = 0;
    bool have_id = false;       // id was already sampled (from a checked batch)
    while (generated < maxTokens) {
        if (h->cancel.load(std::memory_order_relaxed)) break;
        if (n_past >= h->n_ctx - 1) break;

        if (!have_id) id = sample_at(-1);
        have_id = false;
        if (is_eog(id)) break;
        emit(id);
        generated++;

        // Keep the guess lined up with the output. If the model left out a guessed word, skip ahead to
        // where it continues; if it added a word, keep the position and try again on the next token.
        bool aligned = false;
        if (dj < draft.size()) {
            if (draft[dj] == id) {
                dj++;
                aligned = true;
            } else {
                for (size_t k = dj + 1; k < draft.size() && k <= dj + SPEC_REALIGN; ++k) {
                    if (draft[k] == id) {
                        dj = k + 1;
                        aligned = true;
                        break;
                    }
                }
            }
        }
        if (generated >= maxTokens) break;
        if (!yield_to_foreground()) break;

        int32_t m = 0;
        if (aligned && dj < draft.size()) {
            m = std::min<int32_t>(spec_len, (int32_t) (draft.size() - dj));
            m = std::min<int32_t>(m, maxTokens - generated);
            m = std::min<int32_t>(m, h->n_ctx - 2 - n_past);
            m = std::min<int32_t>(m, h->n_batch - 1);
            if (m < 0) m = 0;
        }
        if (m == 0) {
            single.token[0] = id;
            single.pos[0] = n_past;
            single.n_seq_id[0] = 1;
            single.seq_id[0][0] = 0;
            single.logits[0] = true;
            single.n_tokens = 1;
            rc = llama_decode(h->ctx, single);
            if (rc != 0) {
                if (!h->cancel.load(std::memory_order_relaxed)) LOGE("token decode failed: %d", rc);
                drop_generated_kv();
                break;
            }
            n_past++;
            continue;
        }

        // Check id + m guessed tokens in one pass; logits for every position.
        batch.token[0] = id;
        batch.pos[0] = n_past;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = true;
        for (int32_t k = 0; k < m; ++k) {
            batch.token[k + 1] = draft[dj + k];
            batch.pos[k + 1] = n_past + 1 + k;
            batch.n_seq_id[k + 1] = 1;
            batch.seq_id[k + 1][0] = 0;
            batch.logits[k + 1] = true;
        }
        batch.n_tokens = m + 1;
        rc = llama_decode(h->ctx, batch);
        if (rc != 0) {
            if (!h->cancel.load(std::memory_order_relaxed)) LOGE("draft decode failed: %d", rc);
            drop_generated_kv();
            break;
        }
        n_past++;  // id is in the KV cache now
        spec_checked += m;
        int32_t k = 0;
        bool stop = false;
        for (; k < m; ++k) {
            const llama_token t = sample_at(k);
            if (!is_eog(t) && t == draft[dj]) {
                emit(t);
                generated++;
                dj++;
                n_past++;
                spec_accepted++;
                if (generated >= maxTokens || h->cancel.load(std::memory_order_relaxed)) {
                    stop = true;
                    break;
                }
                continue;
            }
            // The model disagrees from here: the KV entries after the last kept token are guesses.
            llama_memory_seq_rm(mem, 0, n_past, -1);
            id = t;
            have_id = true;
            break;
        }
        if (stop) break;
        if (k == m) {
            // Every guess was right: the logits after the last one give the next token for free.
            id = sample_at(m);
            have_id = true;
            spec_len = std::min(spec_len * 2, SPEC_MAX);
        } else {
            spec_len = std::max(SPEC_MIN, spec_len / 2);
        }
    }

    if (!pending.empty()) {
        full += pending;
        if (callback && cbMethod) {
            jstring js = to_jstring(env, pending);
            env->CallVoidMethod(callback, cbMethod, js);
            env->DeleteLocalRef(js);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }

    h->last_stats[3] = generated;
    h->last_stats[4] = ggml_time_us() - decode_start_us;
    h->last_stats[6] = spec_checked;
    h->last_stats[7] = spec_accepted;
    llama_sampler_free(smpl);
    if (cbClass) env->DeleteLocalRef(cbClass);
    return to_jstring(env, full);
}

extern "C" JNIEXPORT void JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_nativeSetThreadPolicy(JNIEnv *, jclass, jlong handle,
                                                                      jlong cpuMask, jint niceValue) {
    auto *h = reinterpret_cast<LlamaContext *>(handle);
    if (!h) return;
    std::lock_guard<std::mutex> lock(h->mutex);
    h->cpu_mask = (uint64_t) cpuMask;
    h->thread_nice = niceValue;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_nativeLastStats(JNIEnv *env, jclass, jlong handle) {
    auto *h = reinterpret_cast<LlamaContext *>(handle);
    jlongArray out = env->NewLongArray(8);
    if (h && out) {
        std::lock_guard<std::mutex> lock(h->mutex);
        env->SetLongArrayRegion(out, 0, 8, reinterpret_cast<const jlong *>(h->last_stats));
    }
    return out;
}

// Marks generations on this context as background (true) or foreground (false). Set before each
// generate(); clearing it while a background generate() is running promotes that run.
extern "C" JNIEXPORT void JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_setBackground(JNIEnv *, jclass, jlong handle,
                                                               jboolean background) {
    auto *h = reinterpret_cast<LlamaContext *>(handle);
    if (h) h->background.store(background == JNI_TRUE, std::memory_order_relaxed);
}

// Pauses background generations for `holdMs` from now (0 releases the hold immediately).
// The hold expires by itself, so a missed release can never stall the assistant for good.
extern "C" JNIEXPORT void JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_nativeHoldForeground(JNIEnv *, jclass, jlong holdMs) {
    g_foreground_hold_until_ms.store(holdMs > 0 ? steady_now_ms() + (int64_t) holdMs : 0,
                                     std::memory_order_relaxed);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_nativeGpuLayers(JNIEnv *, jclass, jlong handle) {
    auto *h = reinterpret_cast<LlamaContext *>(handle);
    return h ? h->gpu_layers : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_cancel(JNIEnv *, jclass, jlong handle) {
    auto *h = reinterpret_cast<LlamaContext *>(handle);
    if (h) h->cancel.store(true, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_localinterpreter_tablet_llm_LlamaNative_destroy(JNIEnv *, jclass, jlong handle) {
    auto *h = reinterpret_cast<LlamaContext *>(handle);
    if (!h) return;
    h->cancel.store(true, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(h->mutex);
        h->cached_tokens.clear();
        h->templates.reset();
        if (h->batches_ready) {
            llama_batch_free(h->prompt_batch);
            llama_batch_free(h->single_batch);
            h->batches_ready = false;
        }
        if (h->ctx) llama_free(h->ctx);
        if (h->model) llama_model_free(h->model);
        h->ctx = nullptr;
        h->model = nullptr;
    }
    delete h;
}
