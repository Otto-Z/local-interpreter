package com.localinterpreter.tablet.live

/**
 * 流体模式整条流程（流式识别、切句、句末识别、增量翻译、整句重译）交给 Rust 核心（core-ffi 的 LocalEngine）。
 *
 * 实现 [RustFluidImpl] 调用 UniFFI 生成的 `uniffi.local_interpreter_core`（JNA）。liblocal_interpreter_core.so 和
 * 绑定在构建时由 scripts/build_android_core.sh 编出来（Gradle 任务 buildRustCore），每个包都带。
 * LiveController 只通过这几个接口用它，事件的处理（界面、写库、日志）在 LiveController 里。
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
    /** 释放已加载的模型（关掉流体模式时；不在同传时才调用）。下次 [load] 重新加载。 */
    fun unload()
}

object RustFluid {
    /**
     * null = Rust 核心用不了（类或 JNA 缺失）。原生库在第一次 [RustFluidEngine.load] 时才加载，那里的失败由调用方处理。
     */
    val engine: RustFluidEngine? by lazy {
        try {
            RustFluidImpl()
        } catch (t: Throwable) {
            null
        }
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
