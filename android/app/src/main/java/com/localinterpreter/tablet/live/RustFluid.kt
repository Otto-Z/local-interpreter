package com.localinterpreter.tablet.live

/**
 * 仅调试包：把流体模式整条流程（流式识别、切句、句末识别、增量翻译、整句重译）交给 Rust 核心
 * （core-ffi 的 LocalEngine），用来和 App 自己的 Kotlin 流程在平板上同条件对比。
 *
 * 实现 [RustFluidImpl] 调用 UniFFI 生成的 `uniffi.local_interpreter_core`，只在用 `-PrustCore=<目录>` 编的调试包里才有
 * （目录是 scripts/build_li_bench_android.sh 的输出，里面有 liblocal_interpreter_core.so 和 kotlin/ 绑定）。
 * 这里只定接口、用反射找实现，所以不带 Rust 核心的包照样能编、能跑。
 */
interface RustFluidEvents {
    /** 这句到现在的流式原文。 */
    fun onSource(sentence: Long, text: String, words: Int, lastWordSample: Long)
    /** 增量译文：开头 [stableChars] 个字以后不会再变。 */
    fun onDraft(sentence: Long, seq: Long, text: String, stableChars: Int, lastWordSample: Long, detail: String)
    /** [reason]：停顿 / 长句切分 / 强制切分（和 App 日志里的叫法一样）。 */
    fun onSentenceEnd(sentence: Long, startSample: Long, endSample: Long, reason: String)
    /** 这句的流式原文是杂音：清掉，不会有句末识别。 */
    fun onSourceDropped(sentence: Long)
    /** 句末识别（SenseVoice）的原文，替换流式原文。 */
    fun onFinalSource(sentence: Long, text: String)
    /** 句末整句重译，替换增量译文。 */
    fun onFinal(sentence: Long, text: String, speechEndSample: Long, detail: String)
    fun onLog(line: String)
}

interface RustFluidSession {
    /** 16 kHz 单声道样本（-1..1），马上返回。 */
    fun push(frames: FloatArray)
    /** 输入结束，等最后一句识别、翻译完（阻塞，可能要几秒），返回一行统计。 */
    fun finish(): String
}

class RustFluidConfig(
    val libDir: String,
    val streamingAsrDir: String,
    val streamingAsrThreads: Int,
    val vadModel: String,
    val pauseMs: Int,
    val senseVoiceModel: String?,
    val senseVoiceTokens: String?,
    val senseVoiceThreads: Int,
    val translatorModel: String,
    val translatorThreads: Int,
) {
    /** 这几项一样就沿用已经加载的模型。 */
    val key: String
        get() = listOf(
            libDir, streamingAsrDir, streamingAsrThreads, vadModel, pauseMs,
            senseVoiceModel, senseVoiceTokens, senseVoiceThreads, translatorModel, translatorThreads,
        ).joinToString("|")
}

class RustFluidOptions(
    /** null = 每句自己判断（中英互译）。 */
    val sourceLang: String?,
    val targetLang: String?,
    /** 课程术语表（术语 to 译名）；Rust 每次只挑这句里出现的条目。 */
    val terms: List<Pair<String, String>>,
    /** 2 秒测噪校准的底噪（RMS），没校准过就是 null。 */
    val noiseFloor: Float?,
    /** 第二版改进：翻译变慢时放大步长、快切句时先不发增量翻译。 */
    val tune: Boolean,
    /** 投机解码（默认关，平板上更慢）。 */
    val guess: Boolean,
)

interface RustFluidEngine {
    /** 加载模型（几秒，别在主线程调）；配置没变就沿用。返回 llama.cpp 用的计算设备。 */
    fun load(config: RustFluidConfig): String
    fun start(options: RustFluidOptions, events: RustFluidEvents): RustFluidSession
}

object RustFluid {
    /** null = 这个包没带 Rust 核心（编的时候没给 -PrustCore）。 */
    val engine: RustFluidEngine? by lazy {
        runCatching {
            Class.forName("com.localinterpreter.tablet.live.RustFluidImpl")
                .getDeclaredConstructor().newInstance() as RustFluidEngine
        }.getOrNull()
    }

    /** 课程术语表文本（「术语→译名；术语→译名」，也认 =>）拆成条目。 */
    fun parseGlossary(glossary: String): List<Pair<String, String>> {
        if (glossary.isBlank()) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (entry in glossary.split('；', '\n')) {
            val sep = when {
                entry.contains('→') -> "→"
                entry.contains("=>") -> "=>"
                else -> continue
            }
            val term = entry.substringBefore(sep).trim()
            val translation = entry.substringAfter(sep).trim()
            if (term.isNotEmpty() && translation.isNotEmpty()) out += term to translation
        }
        return out
    }
}
