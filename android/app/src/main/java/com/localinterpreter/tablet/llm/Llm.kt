package com.localinterpreter.tablet.llm

import com.localinterpreter.tablet.App
import com.localinterpreter.tablet.data.SettingsData
import com.localinterpreter.tablet.util.AppLog
import com.localinterpreter.tablet.util.CpuTopology
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.math.max
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object Langs {
    val targets = listOf(
        "auto" to "自动",
        "zh" to "简体中文",
        "en" to "English",
        "ja" to "日本語",
        "ko" to "한국어",
        "fr" to "Français",
        "de" to "Deutsch",
        "es" to "Español",
        "ru" to "Русский",
        "it" to "Italiano",
        "pt" to "Português",
        "ar" to "العربية",
        "th" to "ไทย",
        "vi" to "Tiếng Việt",
    )
    val sources = listOf(
        "auto" to "自动",
        "zh" to "中文",
        "en" to "English",
        "ja" to "日本語",
        "ko" to "한국어",
        "yue" to "粤语",
    )

    fun name(code: String): String = when {
        code.startsWith("zh") -> "简体中文"
        code.startsWith("yue") -> "粤语（繁体中文）"
        code == "en" -> "English"
        code == "ja" -> "日本語"
        code == "ko" -> "한국어"
        code == "fr" -> "Français"
        code == "de" -> "Deutsch"
        code == "es" -> "Español"
        code == "ru" -> "Русский"
        code == "it" -> "Italiano"
        code == "pt" -> "Português"
        code == "ar" -> "العربية"
        code == "th" -> "ไทย"
        code == "vi" -> "Tiếng Việt"
        else -> code
    }

    fun displayName(code: String): String = when (code) {
        "auto" -> "自动"
        else -> name(code)
    }

    fun guessLanguage(text: String): String {
        val kana = text.count { it in '\u3040'..'\u30FF' }
        val hangul = text.count { it in '\uAC00'..'\uD7A3' }
        val cjk = text.count { it in '\u4E00'..'\u9FFF' }
        val latin = text.count { it in 'a'..'z' || it in 'A'..'Z' }
        return when {
            kana >= 2 -> "ja"
            hangul >= 2 -> "ko"
            cjk > 0 && cjk * 4 >= latin -> "zh"
            latin > 0 -> "en"
            else -> ""
        }
    }

    fun resolveTarget(detected: String, target: String): String {
        if (target != "auto") return target
        return if (detected.startsWith("zh") || detected.startsWith("yue")) "en" else "zh"
    }

    fun tagLabel(lang: String): String = when {
        lang.startsWith("zh") -> "中"
        lang.startsWith("yue") -> "粤"
        lang == "en" -> "EN"
        lang == "ja" -> "日"
        lang == "ko" -> "韩"
        else -> lang.uppercase().take(2)
    }
}

object Prompts {
    const val TRANSLATE = """你是专业同声传译。把输入翻译成{target}。只输出自然译文，不要解释、不要复述原文、不要输出思考过程；人名、数字、专有名词要准确，识别错字按上下文理解。"""

    const val CORRECT = """你是语音识别结果的后处理编辑。请根据上下文修正识别文本中的同音字、错别字、漏字、标点和专有名词错误。

规则：
1. 只修正明显错误，不改变原意，不扩写、不缩写、不解释。
2. 人名、产品名、术语参考上下文保持一致。
3. 如果原文没有明显错误，原样返回。
4. 只输出修正后的文本，不要加引号或任何说明。"""

    const val SUMMARY_SYSTEM = "你是课堂助教。请用中文输出 3–5 条课堂要点，每行以「- 」开头；最后一行以「主题：」开头概括当前话题。只输出这些内容，不要解释。"

    const val RECAP_SYSTEM = "你是课堂助教。用更容易理解的中文总结最近几分钟的课堂内容。输出 3–5 条要点，每行以「- 」开头；如果出现关键概念，用一句大白话解释。不要提「字幕」「记录」这些词。"

    const val QA_SYSTEM = "你是课堂助教。根据课堂记录和课件片段回答学生的问题。优先使用课堂记录；课堂记录没有提到时查课件片段，并标注「第几页」；两者都没有时再用常识回答。不要复述课堂记录或问题。第一行只写来源（课堂内容/课件/模型知识/综合），换行后直接给出 3–5 句简洁中文答案。"

    const val COURSE_QA_SYSTEM = "你是课程助教。根据这门课的资料、往次课次摘要和术语表回答问题。先给出结论，再说明依据；引用资料时标注页码。只用中文回答，不知道就直说。"

    const val OUTLINE_SYSTEM = "你是课程助教。根据课程资料生成课前预习提纲：4–6 条本节要点，以及 3 个听课问题。用中文，条理清晰。"

    const val GLOSSARY_SYSTEM = "你是课程助教。从给定资料和课堂记录中提取 8–15 个专业术语。每行一个，格式为「术语 => 译名或一句话说明」。只输出这些行。"

    const val QUIZ_SYSTEM = "你是课程助教。根据课堂记录出一份课后复习题：5 道题，先题干后参考答案（答案另起一行，以「答：」开头）。用中文。"

    const val TERMS_SYSTEM = "你是课程助教。找出这段课堂内容里值得记入术语表的新术语，最多 5 个。每行格式为「术语 => 译名或说明」。没有就输出空。"

    fun translate(target: String): String = TRANSLATE.replace("{target}", Langs.name(target))
}

/**
 * 内置 Hy-MT2 翻译模型的官方提示词模板（https://github.com/Tencent-Hunyuan/Hy-MT2 README「Prompt Templates」）：
 * 没有 System Prompt，只有一条 user 消息，也不带上一句。2026-12-09 小米平板实测：自定义 System Prompt +
 * 「前文参考」会让模型把上一句再翻一遍或输出乱码，官方模板译文全对且 prefill 更短。
 *
 * 与 Rust 核心 core/crates/core-llama/src/prompts.rs 的 hy_mt2_translation 逐字一致，改动时两边一起改。
 */
object HyMt2Prompt {
    /** (代码, 中文名, 英文名)，按 Hy-MT2 README 的语言表。 */
    private val LANGUAGES = listOf(
        Triple("zh", "中文", "Chinese"),
        Triple("en", "英语", "English"),
        Triple("fr", "法语", "French"),
        Triple("pt", "葡萄牙语", "Portuguese"),
        Triple("es", "西班牙语", "Spanish"),
        Triple("ja", "日语", "Japanese"),
        Triple("tr", "土耳其语", "Turkish"),
        Triple("ru", "俄语", "Russian"),
        Triple("ar", "阿拉伯语", "Arabic"),
        Triple("ko", "韩语", "Korean"),
        Triple("th", "泰语", "Thai"),
        Triple("it", "意大利语", "Italian"),
        Triple("de", "德语", "German"),
        Triple("vi", "越南语", "Vietnamese"),
        Triple("ms", "马来语", "Malay"),
        Triple("id", "印尼语", "Indonesian"),
        Triple("tl", "菲律宾语", "Filipino"),
        Triple("hi", "印地语", "Hindi"),
        Triple("zh-hant", "繁体中文", "Traditional Chinese"),
        Triple("pl", "波兰语", "Polish"),
        Triple("cs", "捷克语", "Czech"),
        Triple("nl", "荷兰语", "Dutch"),
        Triple("km", "高棉语", "Khmer"),
        Triple("my", "缅甸语", "Burmese"),
        Triple("fa", "波斯语", "Persian"),
        Triple("gu", "古吉拉特语", "Gujarati"),
        Triple("ur", "乌尔都语", "Urdu"),
        Triple("te", "泰卢固语", "Telugu"),
        Triple("mr", "马拉地语", "Marathi"),
        Triple("he", "希伯来语", "Hebrew"),
        Triple("bn", "孟加拉语", "Bengali"),
        Triple("ta", "泰米尔语", "Tamil"),
        Triple("uk", "乌克兰语", "Ukrainian"),
        Triple("bo", "藏语", "Tibetan"),
        Triple("kk", "哈萨克语", "Kazakh"),
        Triple("mn", "蒙古语", "Mongolian"),
        Triple("ug", "维吾尔语", "Uyghur"),
        Triple("yue", "粤语", "Cantonese"),
    )

    /** 一句话里最多带几条术语：只放这句里真的出现的词，提示词短、前缀缓存也不受影响。 */
    private const val MAX_TERMS = 8

    private fun normalize(code: String): String {
        val c = code.trim().lowercase(java.util.Locale.ROOT).replace('_', '-')
        return when (c) {
            "zh-cn", "zh-hans", "zh-sg", "cmn" -> "zh"
            "zh-tw", "zh-hk", "zh-mo" -> "zh-hant"
            "fil" -> "tl"
            "iw" -> "he"
            "in" -> "id"
            else -> c
        }
    }

    private fun lookup(code: String): Triple<String, String, String>? {
        val c = normalize(code)
        // "en-us" -> "en"，"pt-br" -> "pt"
        return LANGUAGES.firstOrNull { it.first == c }
            ?: c.substringBefore('-').let { base -> LANGUAGES.firstOrNull { it.first == base } }
    }

    /** 中文模板里的语言名，例如 en -> 英语。 */
    fun languageZh(code: String): String = lookup(code)?.second ?: "英语"

    /** 英文模板里的语言名，例如 zh -> Chinese。 */
    fun languageEn(code: String): String = lookup(code)?.third ?: "English"

    private fun isChinese(code: String): Boolean = normalize(code) in setOf("zh", "zh-hant", "yue")

    /**
     * 生成送给 Hy-MT2 的那条 user 消息（聊天模板由原生层套上）。原文或目标语有一方是中文（含繁体、粤语）
     * 用中文模板，其余语言对用英文模板；有术语时用官方「术语干预」写法，空白或重复的术语跳过。
     */
    fun translation(
        sourceText: String,
        srcLang: String,
        targetLang: String,
        terms: List<Pair<String, String>> = emptyList(),
    ): String {
        val chinese = isChinese(srcLang) || isChinese(targetLang)
        val seen = HashSet<String>()
        val usable = terms
            .filter { it.first.trim().isNotEmpty() && it.second.trim().isNotEmpty() }
            .filter { seen.add(it.first.trim()) }
        val out = StringBuilder()
        if (chinese) {
            if (usable.isNotEmpty()) {
                out.append("参考下面的翻译：\n")
                for ((source, target) in usable) {
                    out.append(source.trim()).append(" 翻译成 ").append(target.trim()).append('\n')
                }
            }
            out.append("将以下文本翻译为").append(languageZh(targetLang))
                .append("，注意只需要输出翻译后的结果，不要额外解释：\n\n")
        } else if (usable.isNotEmpty()) {
            out.append("Reference the following translations:\n")
            for ((source, target) in usable) {
                out.append(source.trim()).append(" translates to ").append(target.trim()).append('\n')
            }
            out.append('\n')
            out.append("Translate the following text into ").append(languageEn(targetLang))
                .append(". Note that you must ONLY output the translated result without any additional explanation:\n\n")
        } else {
            out.append("Translate the following text into ").append(languageEn(targetLang))
                .append(". Note that you should only output the translated result without any additional explanation:\n\n")
        }
        out.append(sourceText.trim())
        return out.toString()
    }

    /**
     * 带背景信息的翻译（README「结构化数据 2」写法）：流体模式里长句被强切后，下一段从半句开始，
     * 把上一段原文当背景信息给模型，只翻【待翻译文本】。有术语时术语放在最前面，写法同 [translation]。
     */
    fun translationWithBackground(
        sourceText: String,
        srcLang: String,
        targetLang: String,
        background: String,
        terms: List<Pair<String, String>> = emptyList(),
    ): String {
        val chinese = isChinese(srcLang) || isChinese(targetLang)
        val seen = HashSet<String>()
        val usable = terms
            .filter { it.first.trim().isNotEmpty() && it.second.trim().isNotEmpty() }
            .filter { seen.add(it.first.trim()) }
        val out = StringBuilder()
        if (chinese) {
            if (usable.isNotEmpty()) {
                out.append("参考下面的翻译：\n")
                for ((source, target) in usable) {
                    out.append(source.trim()).append(" 翻译成 ").append(target.trim()).append('\n')
                }
                out.append('\n')
            }
            out.append("【背景信息】\n").append(background.trim()).append("\n\n")
            out.append("请结合背景信息将以下文本翻译为").append(languageZh(targetLang)).append("。\n\n")
            out.append("【待翻译文本】\n")
        } else {
            if (usable.isNotEmpty()) {
                out.append("Reference the following translations:\n")
                for ((source, target) in usable) {
                    out.append(source.trim()).append(" translates to ").append(target.trim()).append('\n')
                }
                out.append('\n')
            }
            out.append("[Background Information]\n").append(background.trim()).append("\n\n")
            out.append("Please translate the following text into ").append(languageEn(targetLang))
                .append(", taking the provided background information into consideration.\n\n")
            out.append("[Source Text]\n")
        }
        out.append(sourceText.trim())
        return out.toString()
    }

    /**
     * 从课程术语表（[com.localinterpreter.tablet.data.Database.glossaryPrompt] 的「术语→译名；术语→译名」）
     * 里挑出这句原文里出现的条目。术语表是按课程语言写的，反方向翻译时（原文里出现的是译名）把这一对倒过来。
     */
    fun termsFor(text: String, glossary: String): List<Pair<String, String>> {
        if (glossary.isBlank() || text.isBlank()) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (entry in glossary.split('；', '\n')) {
            val sep = when {
                entry.contains('→') -> "→"
                entry.contains("=>") -> "=>"
                else -> continue
            }
            val term = entry.substringBefore(sep).trim()
            val translation = entry.substringAfter(sep).trim()
            if (term.isEmpty() || translation.isEmpty()) continue
            when {
                term.length >= 2 && text.contains(term, ignoreCase = true) -> out += term to translation
                translation.length >= 2 && text.contains(translation, ignoreCase = true) -> out += translation to term
            }
            if (out.size >= MAX_TERMS) break
        }
        return out
    }
}


/** 去掉思考模型输出的 <think>…</think> 片段；流式时也不能把思考过程打到字幕上。 */
object Think {
    private val block = Regex("<think[^>]*>.*?(?:</think[^>]*>|<｜end▁of▁thinking｜>|$)", RegexOption.DOT_MATCHES_ALL)
    private val orphanEnd = Regex("^.*?(?:</think[^>]*>|<｜end▁of▁thinking｜>)", RegexOption.DOT_MATCHES_ALL)
    private val tag = Regex("</?think[^>]*>|<｜end▁of▁thinking｜>")

    fun strip(text: String): String {
        var s = block.replace(text, "")
        // 部分服务端模板已把 <think> 拼进 prompt，模型只吐出「思考内容</think>正文」；
        // 去掉孤立结束标签及之前残留的思考段落，只保留最终正文。
        if (s.contains("</think") || s.contains("<｜end▁of▁thinking｜>")) {
            s = orphanEnd.replaceFirst(s, "")
        }
        return tag.replace(s, "").trim()
    }
}

class ThinkStreamFilter {
    private val buffer = StringBuilder()
    private var inThink = false

    private companion object {
        val endMarkers = listOf("</think", "<｜end▁of▁thinking｜>")

        /** 缓冲区末尾与某个结束标记前缀相同的最长长度；用于拼回被拆包的标记。 */
        fun longestMarkerPrefix(text: CharSequence, markers: List<String>): Int {
            val max = markers.maxOf { it.length }.coerceAtMost(text.length)
            for (len in max downTo 1) {
                val tail = text.subSequence(text.length - len, text.length).toString()
                if (markers.any { it.startsWith(tail) }) return len
            }
            return 0
        }
    }

    fun feed(chunk: String): String {
        buffer.append(chunk)
        val out = StringBuilder()
        while (buffer.isNotEmpty()) {
            if (inThink) {
                val end1 = buffer.indexOf("</think")
                val end2 = buffer.indexOf("<｜end▁of▁thinking｜>")
                val end = when {
                    end1 >= 0 && end2 >= 0 -> minOf(end1, end2)
                    end1 >= 0 -> end1
                    end2 >= 0 -> end2
                    else -> -1
                }
                if (end < 0) {
                    // 结束标记可能被拆成两段到达（"</" + "think>"）。只保留可能构成标记前缀的尾巴，
                    // 其余直接丢弃；否则一旦误清空，后面的正文会全部被吞掉。
                    val keep = longestMarkerPrefix(buffer, endMarkers)
                    if (keep > 0) buffer.delete(0, buffer.length - keep) else buffer.clear()
                    break
                }
                val close = buffer.indexOf(">", end)
                if (close < 0) {
                    buffer.delete(0, end)
                    break
                }
                buffer.delete(0, close + 1)
                inThink = false
            } else {
                val start = buffer.indexOf("<think")
                if (start >= 0) {
                    out.append(buffer.substring(0, start))
                    val close = buffer.indexOf(">", start)
                    if (close < 0) {
                        buffer.delete(0, start)
                        break
                    }
                    buffer.delete(0, close + 1)
                    inThink = true
                } else {
                    val lt = buffer.lastIndexOf('<')
                    if (lt >= 0 && buffer.length - lt <= 12 && "<think".startsWith(buffer.substring(lt))) {
                        out.append(buffer.substring(0, lt))
                        buffer.delete(0, lt)
                        break
                    }
                    out.append(buffer)
                    buffer.clear()
                }
            }
        }
        return out.toString()
    }

    /** 流结束：把缓冲区里残留的正文吐出来（可能是被拆包的普通文本，而不是思考内容）。 */
    fun finish(): String {
        val rest = buffer.toString()
        buffer.clear()
        return if (inThink) "" else rest
    }
}

/**
 * 在 IO 线程执行阻塞的 JNI/HTTP 调用，并在协程取消时**立刻**触发 [onCancel]，
 * 不必等到阻塞调用返回才感知取消（避免提示词 prefill 或网络建连阶段卡死）。
 */
private suspend fun <T> runCancellableBlocking(onCancel: () -> Unit, block: () -> T): T =
    kotlinx.coroutines.coroutineScope {
        val finished = AtomicBoolean(false)
        val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) runCatching { onCancel() }
            }
        }
        try {
            withContext(Dispatchers.IO) { block() }
        } finally {
            finished.set(true)
            watcher.cancel()
        }
    }

/** 把 [LlamaNative.lastStats] 格式化成一行诊断日志。 */
fun formatStats(st: LongArray): String {
    val newTokens = st[0] - st[1]
    val prefillMs = st[2] / 1000
    val decodeMs = st[4] / 1000
    val pps = if (st[2] > 0) newTokens * 1_000_000.0 / st[2] else 0.0
    val tps = if (st[4] > 0) st[3] * 1_000_000.0 / st[4] else 0.0
    val spec = if (st.size >= 8 && st[6] > 0) " 猜测核对=${st[6]} 猜中=${st[7]}" else ""
    return "prompt=${st[0]}(缓存${st[1]}) prefill=${prefillMs}ms(%.0f tok/s) gen=${st[3]} decode=${decodeMs}ms(%.1f tok/s) 首字=${st[5] / 1000}ms$spec"
        .let { String.format(java.util.Locale.US, it, pps, tps) }
}

private data class ThreadBench(val threads: Int, val firstMs: Long, val totalMs: Long)

private data class SpeedSample(val firstMs: Long, val totalMs: Long)

/** 测速固定用这两句，CPU/GPU、不同线程数之间的结果才可比。 */
private val BENCH_SAMPLES = listOf(
    "今天下午三点我们在大会议室开项目评审会，请把上周的原型带过来。",
    "这门课的期末成绩由平时作业、课堂展示和闭卷考试三部分组成，分别占百分之三十、二十和五十。",
)

class LocalLlm(
    private val path: File,
    private val contextSize: Int,
    val threads: Int,
    val label: String,
    val useGpu: Boolean = false,
    /** 推理线程允许使用的核（位掩码，0 = 交给系统调度）。 */
    val cpuMask: Long = 0L,
    /** prefill 线程数，0 = 由原生层按 [threads] 决定。 */
    val threadsBatch: Int = 0,
) {
    private val mutex = Mutex()
    private val lifecycleLock = Any()
    private val nativeLock = Any()
    private val priorityLock = Any()
    // 正在等这个模型的用户主动请求数（受 priorityLock 保护）。
    private var foregroundWaiters = 0
    @Volatile private var native: LlamaNative? = null
    @Volatile private var closed = false
    @Volatile var loaded = false
        private set
    /** 加载后是否真的跑在 GPU 上（请求了 GPU 但驱动不可用时会自动回退 CPU，这里就是 false）。 */
    @Volatile var onGpu = false
        private set
    // 第一次 GPU 生成顺利结束前一直挂着崩溃保护标记（见 GpuGuard）。
    @Volatile private var gpuVerified = false
    /** 上一次生成的耗时统计，格式见 [LlamaNative.lastStats]。 */
    @Volatile var lastStats: LongArray? = null
        private set

    suspend fun ensureLoaded(): Boolean = mutex.withLock {
        if (closed) return false
        if (loaded && native != null) return true
        if (!path.exists() || path.length() == 0L) {
            AppLog.e("LLM", "$label 模型文件不存在: $path")
            return false
        }
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            val needBytes = (path.length() * 0.6).toLong().coerceIn(400L * 1024 * 1024, 1_800_000_000L)
            val availBytes = AppLog.availableBytes()
            val libDir = App.instance.applicationInfo.nativeLibraryDir
            val gpuLayers = if (useGpu) gpuLayersFor(libDir) else 0
            AppLog.d(
                "LLM",
                "$label 开始加载 ${path.name} size=${path.length() / 1_048_576}MB ctx=$contextSize threads=$threads " +
                    "gpuLayers=$gpuLayers need≈${needBytes / 1_048_576}MB ${AppLog.memory()}"
            )
            if (availBytes < needBytes) {
                AppLog.e(
                    "LLM",
                    "$label 内存不足：可用 ${availBytes / 1_048_576}MB，建议 ${needBytes / 1_048_576}MB；跳过加载"
                )
                if (gpuLayers > 0) GpuGuard.disarm(App.instance)
                return@withContext false
            }
            try {
                LlamaNative.ensureBackend(libDir)
                if (gpuLayers > 0) GpuGuard.arm(App.instance, "把翻译模型放进 GPU")
                val n = LlamaNative.load(path.absolutePath, contextSize, threads, gpuLayers, threadsBatch)
                if (cpuMask != 0L) {
                    n?.setThreadPolicy(cpuMask, 0)
                    AppLog.d("LLM", "$label 计算线程绑核 mask=0x${cpuMask.toString(16)}")
                }
                onGpu = (n?.gpuLayers ?: 0) > 0
                if (onGpu) {
                    // 编译和显存都过了，最后一道坎是第一次在 GPU 上真正跑 kernel。
                    GpuGuard.arm(App.instance, "第一次在 GPU 上翻译")
                } else if (gpuLayers > 0) {
                    GpuGuard.disarm(App.instance)
                    AppLog.e("LLM", "$label GPU 初始化失败，已自动回退 CPU")
                }
                val accepted = synchronized(lifecycleLock) {
                    if (closed) {
                        false
                    } else {
                        native = n
                        loaded = n != null
                        true
                    }
                }
                if (!accepted) {
                    n?.close()
                    loaded = false
                    releaseGpuGuard()
                    return@withContext false
                }
                AppLog.d(
                    "LLM",
                    "$label 加载${if (loaded) "成功" else "失败"} ${System.currentTimeMillis() - started}ms " +
                        "device=${if (onGpu) "GPU(${n?.gpuLayers}层)" else "CPU"} ${AppLog.memory()}"
                )
                loaded
            } catch (t: Throwable) {
                loaded = false
                onGpu = false
                if (gpuLayers > 0) GpuGuard.disarm(App.instance)
                AppLog.e("LLM", "$label 加载异常 ${System.currentTimeMillis() - started}ms", t)
                false
            }
        }
    }

    /**
     * 只有用户打开了 GPU 翻译才会走到这里：按需加载 OpenCL 模块并探测驱动（带崩溃保护），
     * 有可用 GPU 时返回要放上去的层数，否则 0（继续用 CPU）。
     */
    private fun gpuLayersFor(libDir: String): Int {
        val ctx = App.instance
        if (LlamaNative.hasOpenClModule(libDir)) {
            if (LlamaNative.openClGpuName() == null) GpuGuard.arm(ctx, "加载 GPU 驱动")
            val cacheDir = File(ctx.noBackupFilesDir, "opencl-kernels").apply { mkdirs() }.absolutePath
            val gpu = LlamaNative.enableOpenCl(libDir, cacheDir)
            GpuGuard.disarm(ctx)
            AppLog.d("LLM", "$label OpenCL GPU：${gpu.ifBlank { "不可用（驱动缺失或 GPU 不受支持）" }}")
            if (gpu.isNotBlank()) return 99
        }
        // 自行用 -PenableVulkan=true 编译的版本走 Vulkan。
        return if (LlamaNative.hasGpuBackend(libDir)) 99 else 0
    }

    suspend fun generate(
        system: String,
        user: String,
        maxTokens: Int,
        temperature: Float,
        assistantPrefix: String? = null,
        onToken: ((String) -> Unit)? = null,
        background: Boolean = false,
        /** 投机解码的猜测，见 [LlamaNative.generate]。 */
        draft: String? = null,
    ): String {
        if (!ensureLoaded()) {
            throw IllegalStateException("$label 模型加载失败（文件损坏或内存不足）")
        }
        return mutex.withLock {
            val n = native ?: throw IllegalStateException("$label 模型未加载")
            val job = kotlin.coroutines.coroutineContext[Job]
            runCancellableBlocking(onCancel = { n.cancel() }) {
                // close() 会等待这个锁，避免 native 句柄在生成过程中被释放（use-after-free）。
                synchronized(nativeLock) {
                    if (closed) throw IllegalStateException("$label 已卸载")
                    // 与 withForegroundPriority 互斥：已有用户请求在等这个模型时，本次不再让路。
                    synchronized(priorityLock) { n.setBackground(background && foregroundWaiters == 0) }
                    try {
                        n.generate(system, user, maxTokens, temperature, assistantPrefix, draft) { piece ->
                            if (job?.isCancelled == true) n.cancel()
                            onToken?.invoke(piece)
                        }.also {
                            val st = n.lastStats()
                            lastStats = st
                            if (st != null && st[0] > 0) AppLog.d("LLM", "$label 推理 ${formatStats(st)}")
                        }
                    } finally {
                        // 能走到这里说明进程没被 GPU 驱动带崩：撤掉崩溃保护标记。
                        releaseGpuGuard()
                    }
                }
            }
        }
    }

    /**
     * 用户主动发起的请求在排队等这个模型时用它包住「等锁 + 生成」：
     * 正在让路暂停的后台生成会立刻改为全速跑完，避免用户的提问被自动要点一直挡在后面。
     */
    suspend fun <T> withForegroundPriority(block: suspend () -> T): T {
        synchronized(priorityLock) {
            foregroundWaiters++
            runCatching { native?.setBackground(false) }
        }
        try {
            return block()
        } finally {
            synchronized(priorityLock) { foregroundWaiters-- }
        }
    }

    fun cancel() {
        synchronized(lifecycleLock) { native?.cancel() }
    }

    fun close() {
        val n = synchronized(lifecycleLock) {
            closed = true
            val current = native
            native = null
            loaded = false
            current
        }
        if (n != null) {
            // 先让正在生成的调用尽快返回，再等它退出 native 临界区后释放句柄。
            runCatching { n.cancel() }
            synchronized(nativeLock) { runCatching { n.close() } }
        }
        releaseGpuGuard()
    }

    /** 还没在 GPU 上生成过就被卸载（例如刚打开开关又关掉）：进程活着，撤掉标记，免得下次启动误判为崩溃。 */
    private fun releaseGpuGuard() {
        if (onGpu && !gpuVerified) {
            gpuVerified = true
            runCatching { GpuGuard.disarm(App.instance) }
        }
    }
}

class ApiLlm(
    private val baseUrl: String,
    private val model: String,
    private val apiKey: String,
) {
    private val active = AtomicReference<Call?>(null)

    fun cancel() {
        active.get()?.cancel()
    }

    suspend fun generate(
        system: String,
        user: String,
        maxTokens: Int,
        temperature: Float,
        onToken: ((String) -> Unit)? = null,
        stream: Boolean = true,
    ): String = try {
        generateOnce(system, user, maxTokens, temperature, onToken, stream, forceDisableThinking = false)
    } catch (e: ApiTruncatedException) {
        // 会思考的模型（例如 deepseek-v4.1-flash）可能把很小的 max_tokens 全用在思考上，一个正文字都不剩
        // （2026-12-09 日志：max_tokens=40 时 reasoning_tokens=40，连续三次空回复）。
        // 调大额度、并尽量关掉思考，再试一次。
        if (maxTokens >= 512) throw e
        val bigger = max(maxTokens * 8, 512)
        AppLog.d("LLM-API", "输出额度被思考用完（max_tokens=$maxTokens），改用 $bigger 并尝试关闭思考后重试")
        generateOnce(system, user, bigger, temperature, onToken, stream, forceDisableThinking = true)
    }

    private suspend fun generateOnce(
        system: String,
        user: String,
        maxTokens: Int,
        temperature: Float,
        onToken: ((String) -> Unit)?,
        stream: Boolean,
        forceDisableThinking: Boolean,
    ): String {
        val base = normalizeBase(baseUrl)
        if (base.isBlank()) throw RuntimeException("接口地址为空")
        val messages = JSONArray()
        if (system.isNotBlank()) messages.put(JSONObject().put("role", "system").put("content", system))
        messages.put(JSONObject().put("role", "user").put("content", user))
        val thinkingModel = listOf("qwen3", "qwen-3", "thinking", "reasoner", "reasoning")
            .any { model.contains(it, ignoreCase = true) }
        fun requestBody(disableThinking: Boolean): String {
            val body = JSONObject()
                .put("model", model.ifBlank { "default" })
                .put("messages", messages)
                .put("stream", stream)
                .put("temperature", temperature)
                .put("max_tokens", maxTokens)
            if (disableThinking) {
                body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            }
            return body.toString()
        }

        val urls = chatUrls(base)
        var lastError: Throwable? = null
        for (url in urls) {
            var nextUrl = false
            val variants = if (thinkingModel || forceDisableThinking) listOf(true, false) else listOf(false)
            for (disableThinking in variants) {
                val request = Request.Builder()
                    .url(url)
                    .header(
                        "Accept",
                        if (stream) "text/event-stream, application/json" else "application/json",
                    )
                    .post(requestBody(disableThinking).toRequestBody("application/json".toMediaType()))
                    .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
                    .build()
                val call = (if (stream) sharedStreamClient else sharedBlockingClient).newCall(request)
                AppLog.d(
                    "LLM-API",
                    "POST url=$url model=${model.ifBlank { "default" }} stream=$stream " +
                        "thinkingModel=$thinkingModel disableThinking=$disableThinking text=${user.length}字 " +
                        "maxTokens=$maxTokens",
                )
                active.set(call)
                val job = kotlin.coroutines.coroutineContext[Job]
                try {
                    val started = System.currentTimeMillis()
                    val text = runCancellableBlocking(onCancel = { call.cancel() }) {
                        call.execute().use { resp ->
                            if (!resp.isSuccessful) {
                                val bodyText = runCatching { resp.body?.string() }.getOrNull()?.take(300).orEmpty()
                                throw ApiHttpException(resp.code, "HTTP ${resp.code} $bodyText")
                            }
                            AppLog.d(
                                "LLM-API",
                                "响应 HTTP ${resp.code} type=${resp.header("Content-Type") ?: "-"} " +
                                    "wait=${System.currentTimeMillis() - started}ms",
                            )
                            readResponse(resp, onToken) { job?.isCancelled == true }
                        }
                    }
                    AppLog.d(
                        "LLM-API",
                        "完成 ${System.currentTimeMillis() - started}ms out=${text.length}字 stream=$stream url=$url",
                    )
                    return text
                } catch (e: ApiHttpException) {
                    lastError = e
                    AppLog.e("LLM-API", "请求失败 url=$url disableThinking=$disableThinking ${e.message?.take(200)}")
                    // 服务端不接受 chat_template_kwargs（常见 400 或 FastAPI 422）时，去掉该参数重试一次。
                    if ((e.code == 400 || e.code == 422) && disableThinking) continue
                    if (e.code == 404 && url != urls.last()) {
                        nextUrl = true
                        break
                    }
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    lastError = e
                    // 只有「地址根本连不上」才换下一个候选 URL。空响应/超时换 URL 只会白白多等一轮。
                    if (url != urls.last() &&
                        (e is java.net.ConnectException || e is java.net.UnknownHostException)
                    ) {
                        nextUrl = true
                        break
                    }
                    throw e
                } finally {
                    active.compareAndSet(call, null)
                }
            }
            if (nextUrl) continue
        }
        throw lastError ?: RuntimeException("接口请求失败")
    }

    private class ApiHttpException(val code: Int, message: String) : RuntimeException(message)

    /** 没有正文、输出被 max_tokens 截断（通常是额度全被思考用掉）：调大额度重试一次往往就好。 */
    private class ApiTruncatedException(message: String) : RuntimeException(message)

    /** 非流式响应里 finish_reason=length，或 usage 显示输出的 token 全是思考 token。 */
    private fun truncatedByLength(whole: String): Boolean = runCatching {
        val obj = JSONObject(whole.trim())
        val finish = obj.optJSONArray("choices")?.optJSONObject(0)?.optString("finish_reason").orEmpty()
        val usage = obj.optJSONObject("usage")
        val completion = usage?.optInt("completion_tokens", -1) ?: -1
        val reasoning = usage?.optJSONObject("completion_tokens_details")?.optInt("reasoning_tokens", -1) ?: -1
        finish == "length" || (completion > 0 && reasoning >= completion)
    }.getOrDefault(false)

    private fun chatUrls(base: String): List<String> {
        if (base.endsWith("/chat/completions")) return listOf(base)
        val urls = mutableListOf("$base/chat/completions")
        if (!base.endsWith("/v1")) urls.add("$base/v1/chat/completions")
        return urls
    }

    private fun readResponse(
        resp: okhttp3.Response,
        onToken: ((String) -> Unit)?,
        isCancelled: () -> Boolean = { false },
    ): String {
        val contentType = resp.header("Content-Type") ?: ""
        val source = resp.body?.source() ?: throw RuntimeException("接口返回了空响应")
        val sb = StringBuilder()
        val raw = StringBuilder()
        var sawReasoning = false
        var serverError: String? = null
        var finishReason = ""
        if (!contentType.contains("event-stream", ignoreCase = true)) {
            val whole = source.readString(Charsets.UTF_8)
            raw.append(whole.take(4096))
            val text = parseCompletion(whole)
                .ifBlank { parseSseText(whole) }
                .ifBlank { parseJsonLines(whole) }
            if (text.isBlank()) {
                val reasoning = whole.contains("reasoning_content")
                val err = runCatching {
                    val obj = JSONObject(whole.trim())
                    obj.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: obj.optString("message").takeIf {
                            it.isNotBlank() && obj.optJSONArray("choices") == null
                        }
                }.getOrNull()
                AppLog.e("LLM-API", "接口返回空内容：${whole.take(500)}")
                if (err.isNullOrBlank() && truncatedByLength(whole)) {
                    throw ApiTruncatedException(
                        "接口输出为空且被长度上限截断（finish_reason=length 或额度全用在思考上），响应开头：${whole.take(160)}"
                    )
                }
                throw RuntimeException(
                    when {
                        !err.isNullOrBlank() -> "接口返回错误：${err.take(200)}"
                        reasoning -> "接口只返回了思考内容（reasoning_content），没有最终译文。请在服务端关闭 thinking，或改用普通对话模型。"
                        else -> "接口返回为空（HTTP ${resp.code}，Content-Type: $contentType）。响应开头：${whole.take(160)}"
                    }
                )
            }
            onToken?.invoke(text)
            return text
        }
        while (!source.exhausted()) {
            if (isCancelled()) throw CancellationException("cancelled")
            val line = source.readUtf8Line() ?: break
            if (raw.length < 4096) raw.append(line).append('\n')
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") break
            try {
                val obj = JSONObject(data)
                obj.optJSONObject("error")?.optString("message")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { serverError = it.take(200) }
                val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: continue
                choice.optString("finish_reason").takeIf { it.isNotBlank() }?.let { finishReason = it }
                val delta = choice.optJSONObject("delta")
                val message = choice.optJSONObject("message")
                if (contentOf(delta, "reasoning_content").isNotEmpty() ||
                    contentOf(message, "reasoning_content").isNotEmpty()
                ) {
                    sawReasoning = true
                }
                val piece = contentOf(delta, "content")
                    .ifEmpty { contentOf(message, "content") }
                    .ifEmpty { contentOf(choice, "text") }
                if (piece.isNotEmpty()) {
                    sb.append(piece)
                    onToken?.invoke(piece)
                }
            } catch (_: Exception) {
            }
        }
        if (sb.isEmpty()) {
            val fallback = parseCompletion(raw.toString()).ifBlank { parseSseText(raw.toString()) }
            if (fallback.isNotBlank()) {
                onToken?.invoke(fallback)
                return fallback
            }
            AppLog.e("LLM-API", "接口流式返回空内容：${raw.take(500)}")
            if (serverError == null && finishReason == "length") {
                throw ApiTruncatedException(
                    "接口输出为空且被长度上限截断（finish_reason=length），可能 max_tokens 不足或模型把额度用在思考上。"
                )
            }
            val message = when {
                serverError != null -> "接口返回错误：$serverError"
                finishReason == "content_filter" -> "接口内容被安全策略过滤（content_filter）"
                sawReasoning || raw.contains("reasoning_content") ->
                    "接口只返回了思考内容（reasoning_content），没有最终译文。请在服务端关闭 thinking，或改用普通对话模型。"
                finishReason == "length" ->
                    "接口输出为空且被长度上限截断（finish_reason=length），可能 max_tokens 不足或模型把额度用在思考上。"
                else -> "接口没有返回任何内容（SSE）。请确认模型名正确、服务端支持 /chat/completions 且未拒绝 stream。"
            }
            throw RuntimeException(message)
        }
        return sb.toString()
    }

    companion object {
        // 某些网关的 SSE 永远是空的；记住 10 分钟，后续请求直接走非流式，省掉每句一次空等待。
        private val blockingPreferred = java.util.concurrent.ConcurrentHashMap<String, Long>()

        private fun apiKey(base: String, model: String): String =
            normalizeBase(base).lowercase() + "|" + model.lowercase()

        fun preferBlocking(base: String, model: String): Boolean {
            val at = blockingPreferred[apiKey(base, model)] ?: return false
            if (System.currentTimeMillis() - at > 10 * 60_000L) {
                blockingPreferred.remove(apiKey(base, model))
                return false
            }
            return true
        }

        fun markStreamBroken(base: String, model: String) {
            blockingPreferred[apiKey(base, model)] = System.currentTimeMillis()
        }

        // 所有 API 调用共用一个连接池，避免每句字幕都重新 TLS 握手并堆积空闲 socket。
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                .build()
        }
        // 流式请求若长时间收不到任何字节，尽快失败并切换到非流式请求，而不是一直等到 180 秒。
        private val sharedStreamClient: OkHttpClient by lazy {
            sharedClient.newBuilder().readTimeout(20, TimeUnit.SECONDS).build()
        }
        private val sharedBlockingClient: OkHttpClient by lazy {
            sharedClient.newBuilder().readTimeout(90, TimeUnit.SECONDS).build()
        }
        private val sharedProbeClient: OkHttpClient by lazy {
            sharedClient.newBuilder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
        }

        fun normalizeBase(url: String): String {
            var base = url.trim().trimEnd('/')
            if (base.isBlank()) return ""
            if (!base.startsWith("http://") && !base.startsWith("https://")) {
                // 只对回环/局域网地址用明文 http；公网地址默认 https，避免 API Key 明文上网。
                val authority = base.substringBefore('/')
                val host = if (authority.startsWith("[")) {
                    // IPv6 字面量：[::1]:8000 -> [::1]
                    authority.substringBefore(']').lowercase() + "]"
                } else {
                    authority.substringBefore(':').lowercase()
                }
                val local = host == "localhost" || host == "127.0.0.1" || host == "0.0.0.0" ||
                    host == "[::1]" || host.endsWith(".local") ||
                    host.startsWith("10.") || host.startsWith("192.168.") ||
                    Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.").containsMatchIn(host)
                base = (if (local) "http://" else "https://") + base
            }
            return base
        }

        /** org.json 的 optString 会把 JSON null 变成字符串 "null"，这里统一判空；兼容数组式 content。 */
        private fun contentOf(obj: JSONObject?, key: String): String {
            if (obj == null || !obj.has(key) || obj.isNull(key)) return ""
            return when (val value = obj.opt(key)) {
                is String -> value
                is JSONArray -> buildString {
                    for (i in 0 until value.length()) {
                        when (val part = value.opt(i)) {
                            null, JSONObject.NULL -> Unit
                            is JSONObject -> append(
                                contentOf(part, "text").ifEmpty { contentOf(part, "content") }
                            )
                            is String -> append(part)
                            else -> append(part.toString())
                        }
                    }
                }
                null, JSONObject.NULL -> ""
                else -> value.toString()
            }
        }

        private fun parseJsonLines(text: String): String {
            val sb = StringBuilder()
            text.lineSequence().forEach { line ->
                val t = line.trim()
                if (!t.startsWith("{")) return@forEach
                runCatching {
                    val obj = JSONObject(t)
                    val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: return@runCatching
                    sb.append(
                        contentOf(choice.optJSONObject("delta"), "content")
                            .ifEmpty { contentOf(choice.optJSONObject("message"), "content") }
                            .ifEmpty { contentOf(choice, "text") }
                    )
                }
            }
            return sb.toString()
        }

        private fun parseCompletion(text: String): String {
            return try {
                val obj = JSONObject(text.trim())
                val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: return ""
                contentOf(choice.optJSONObject("message"), "content")
                    .takeIf { it.isNotBlank() }
                    ?: contentOf(choice, "text")
            } catch (_: Exception) {
                ""
            }
        }

        /** 从一段完整的 SSE 文本里拼出内容；兼容 delta 与 message 两种字段。 */
        private fun parseSseText(text: String): String {
            val sb = StringBuilder()
            text.lineSequence().forEach { line ->
                val t = line.trim()
                if (!t.startsWith("data:")) return@forEach
                val data = t.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") return@forEach
                runCatching {
                    val obj = JSONObject(data)
                    val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: return@runCatching
                    val piece = contentOf(choice.optJSONObject("delta"), "content")
                        .ifEmpty { contentOf(choice.optJSONObject("message"), "content") }
                        .ifEmpty { contentOf(choice, "text") }
                    sb.append(piece)
                }
            }
            return sb.toString().ifBlank { parseCompletion(text) }
        }

        fun listModels(baseUrl: String, apiKey: String): List<String> {
            var base = normalizeBase(baseUrl)
            if (base.isBlank()) return emptyList()
            if (base.endsWith("/chat/completions")) base = base.removeSuffix("/chat/completions")
            val urls = mutableListOf("$base/models")
            if (!base.endsWith("/v1")) urls.add("$base/v1/models")
            for (url in urls) {
                val req = Request.Builder().url(url)
                    .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
                    .build()
                val result = sharedProbeClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val text = resp.body?.string() ?: return@use null
                    runCatching {
                        JSONObject(text).optJSONArray("data")?.let { arr ->
                            (0 until arr.length()).mapNotNull {
                                arr.optJSONObject(it)?.optString("id")?.takeIf { id -> id.isNotBlank() }
                            }
                        }
                    }.getOrNull()
                }
                if (result != null) return result
            }
            return emptyList()
        }
    }
}

class LlmService(private val app: App) {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val translatorLock = Mutex()
    private val assistantLock = Mutex()
    @Volatile private var warmUpJob: Job? = null
    @Volatile private var translator: LocalLlm? = null
    @Volatile private var translatorPath: String = ""
    /**
     * 仅调试包（adb --es li_llm_variant q4/q2/off）：临时换内置翻译模型做对比，不写进设置，App 重启就没了。
     * null = 按设置里的 modelVariant。
     */
    @Volatile var debugVariant: String? = null
    /**
     * 内置翻译用上一版译文当猜测做投机解码（贪心解码，结果和不用时一样）。默认关：
     * 2026-12-10 平板流体模式实测（sim_norm.wav，开讲半分钟就降频），猜中只有 36–49%，
     * 降频后一次核对几个猜测比逐个解码贵，Q4 句末整句重翻反而慢 0.25–0.35 秒、三元持平或略慢。
     * 仅调试包可以用 adb --ez li_spec true 打开做对比，不保存。
     */
    @Volatile var speculative: Boolean = false
    @Volatile private var translatorThreads: Int = 0
    @Volatile private var translatorUseGpu: Boolean = false
    @Volatile private var assistant: LocalLlm? = null
    @Volatile private var assistantPath: String = ""
    @Volatile private var assistantThreads: Int = 0

    private val apiTranslatorCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<ApiLlm>()
    private val apiAssistantCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<ApiLlm>()

    private val _translatorStatus = MutableStateFlow("未加载")
    val translatorStatus: StateFlow<String> = _translatorStatus.asStateFlow()
    private val _assistantStatus = MutableStateFlow("未加载")
    val assistantStatus: StateFlow<String> = _assistantStatus.asStateFlow()

    fun hasGpuBackend(): Boolean = LlamaNative.hasGpuBackend(app.applicationInfo.nativeLibraryDir)

    fun backendSummary(): String = LlamaNative.backendSummary(app.applicationInfo.nativeLibraryDir)

    /**
     * 能否提供「GPU 加速翻译」开关：安装包编进了 OpenCL（Adreno）模块，或是自编译的 Vulkan 版本。
     * 只检查文件，不会去碰 GPU 驱动；真正能不能用要等打开开关加载时才知道。
     */
    fun gpuSupported(): Boolean =
        LlamaNative.hasOpenClModule(app.applicationInfo.nativeLibraryDir) || hasGpuBackend()

    /**
     * 翻译模型是否适合放到 GPU。1.25bit 三元模型（STQ1_0）是腾讯的专用格式，OpenCL 后端没有对应 kernel，
     * 放上去只会让权重在 CPU 和 GPU 之间来回搬，反而更慢，所以只对 Q4_K_M 生效。
     */
    fun gpuEligible(s: SettingsData = app.settings.value): Boolean = s.modelVariant == "q4"

    /** 当前翻译模型实际跑在哪里，例如「GPU（QUALCOMM Adreno(TM) 740）」；模型还没加载时返回空串。 */
    fun translatorDeviceLabel(): String {
        val t = translator ?: return ""
        if (!t.loaded) return ""
        if (!t.onGpu) return "CPU"
        val name = LlamaNative.openClGpuName().orEmpty()
        return if (name.isBlank()) "GPU" else "GPU（$name）"
    }

    /** 只换翻译模型（例如切换 GPU 开关），助教模型保持不动。 */
    fun reloadTranslator(warmUp: Boolean) {
        unloadTranslator()
        if (warmUp) warmUpTranslator()
    }

    private fun localTranslator(s: SettingsData = app.settings.value): LocalLlm? {
        val variant = debugVariant ?: s.modelVariant
        val file = app.models.translatorModel(variant)
        val kind = app.models.kindFor(variant)
        val problem = app.models.fileProblem(kind)
        if (problem != null) {
            _translatorStatus.value = "翻译模型异常：$problem"
            AppLog.e("LLM", "翻译模型不可用：$problem path=$file")
            return null
        }
        val path = file.absolutePath
        // 只有翻译模型上 GPU：识别（sherpa-onnx）和助教都留在 CPU，三者互不抢同一块硬件。
        val gpu = s.useGpu && variant == "q4"
        if (translator?.loaded == true && translatorPath == path &&
            translatorThreads == s.llmThreads && translatorUseGpu == gpu
        ) return translator
        return synchronized(this) {
            if (translatorPath != path || translator == null ||
                translatorThreads != s.llmThreads || translatorUseGpu != gpu
            ) {
                val old = translator
                // 翻译只处理「一句原文 + 可选术语表」，1536 已经宽裕；再大只会让 KV 分配/拷贝变慢。
                // prefill 也用同样的线程数：骁龙 8 Gen 2 实测 4/4 最快，原生层默认的 prefill 6 线程反而慢。
                // 计算线程每次推理都绑到性能核：MIUI 负载上来后会把 App 的线程池线程挤到 2~3 个大核上
                // （4,7 或 4-5,7），4 个计算线程抢 2~3 个核时互相空等，解码从 18~24 掉到 6~11 字/秒。
                translator = LocalLlm(
                    file, 1536, s.llmThreads, "Hy-MT2", gpu, threadsBatch = s.llmThreads,
                    cpuMask = if (gpu) 0L else com.localinterpreter.tablet.util.CpuTopology.performanceMask(),
                )
                translatorPath = path
                translatorThreads = s.llmThreads
                translatorUseGpu = gpu
                old?.let { closeInBackground(it) }
            }
            translator
        }
    }

    private fun closeInBackground(llm: LocalLlm) {
        Thread({ runCatching { llm.close() } }, "llm-unload").apply { isDaemon = true }.start()
    }

    private suspend fun apiAnalyzeWithRetry(
        base: String,
        model: String,
        key: String,
        system: String,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        onToken: ((String) -> Unit)?,
    ): String? {
        var last: Throwable? = null
        val collected = StringBuilder()
        val sink: ((String) -> Unit) = { piece ->
            if (piece.isNotEmpty()) {
                collected.append(piece)
                onToken?.invoke(piece)
            }
        }
        for (attempt in 1..3) {
            val useStream = attempt == 1 && !ApiLlm.preferBlocking(base, model)
            val api = ApiLlm(base, model, key)
            apiAssistantCalls.add(api)
            try {
                return api.generate(system, prompt, maxTokens, temperature, sink, stream = useStream)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                last = e
                if (collected.isNotEmpty()) return collected.toString()
                val msg = e.message.orEmpty()
                val transient = e is java.net.SocketTimeoutException ||
                    e is java.net.UnknownHostException ||
                    e is java.net.ConnectException ||
                    msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true) ||
                    msg.contains("Unable to resolve host", ignoreCase = true) ||
                    msg.contains("Failed to connect", ignoreCase = true)
                if (useStream && (msg.contains("没有返回任何内容") || msg.contains("返回为空") || transient)) {
                    // 首 token 超过 20 秒是长 prompt 的常态：记住这条链路，下一次直接走非流式（90 秒）。
                    ApiLlm.markStreamBroken(base, model)
                }
                val retryable = msg.contains("没有返回任何内容") || msg.contains("返回为空") ||
                    msg.contains("接口返回错误") || msg.contains("HTTP 429") || msg.contains("HTTP 5") ||
                    msg.contains("截断") || transient
                if (!retryable || attempt == 3) throw e
                AppLog.d("LLM", "API 助教失败，重试 $attempt/3 stream=$useStream：${msg.take(120)}")
                kotlinx.coroutines.delay(300L * attempt)
            } finally {
                apiAssistantCalls.remove(api)
            }
        }
        throw last ?: RuntimeException("助教 API 失败")
    }

    /** 兼容网关偶发返回空 SSE：自动重试，避免十次只有一次成功。 */
    private suspend fun apiTranslateWithRetry(
        s: SettingsData,
        system: String,
        text: String,
        maxTokens: Int,
        temperature: Float,
        onToken: ((String) -> Unit)?,
    ): String {
        var last: Throwable? = null
        val collected = StringBuilder()
        val sink: ((String) -> Unit) = { piece ->
            if (piece.isNotEmpty()) {
                collected.append(piece)
                onToken?.invoke(piece)
            }
        }
        for (attempt in 1..3) {
            // 第一次用流式；网关 SSE 偶发返回空时，后续改用非流式整包返回。
            val useStream = attempt == 1 && !ApiLlm.preferBlocking(s.apiBaseUrl, s.apiModel)
            val api = ApiLlm(s.apiBaseUrl, s.apiModel, s.apiKey)
            apiTranslatorCalls.add(api)
            try {
                return api.generate(system, text, maxTokens, temperature, sink, stream = useStream)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                last = e
                if (collected.isNotEmpty()) {
                    AppLog.d("LLM", "API 翻译中断，保留已收到的 ${collected.length} 字：${e.message?.take(80)}")
                    return collected.toString()
                }
                val msg = e.message.orEmpty()
                val transient = e is java.net.SocketTimeoutException ||
                    e is java.net.UnknownHostException ||
                    e is java.net.ConnectException ||
                    msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true) ||
                    msg.contains("Unable to resolve host", ignoreCase = true) ||
                    msg.contains("Failed to connect", ignoreCase = true)
                if (useStream && (msg.contains("没有返回任何内容") || msg.contains("返回为空") || transient)) {
                    ApiLlm.markStreamBroken(s.apiBaseUrl, s.apiModel)
                    AppLog.d("LLM", "网关卡流/超时，之后 10 分钟优先使用非流式请求")
                }
                val retryable = msg.contains("没有返回任何内容") || msg.contains("返回为空") ||
                    msg.contains("接口返回错误") || msg.contains("HTTP 429") || msg.contains("HTTP 5") ||
                    msg.contains("截断") || transient
                if (!retryable || attempt == 3) throw e
                _translatorStatus.value = if (useStream) "接口无响应，改用非流式重试 $attempt/3" else "接口重试 $attempt/3"
                AppLog.d("LLM", "API 翻译失败，重试 $attempt/3 stream=$useStream：${msg.take(120)}")
                kotlinx.coroutines.delay(300L * attempt)
            } finally {
                apiTranslatorCalls.remove(api)
            }
        }
        throw last ?: RuntimeException("API 翻译失败")
    }

    private fun localAssistant(): LocalLlm? {
        val s = app.settings.value
        val kind = app.models.assistantKind(s.assistantVariant)
        val file = app.models.assistantModel(s.assistantVariant)
        val problem = app.models.fileProblem(kind)
        if (problem != null) {
            _assistantStatus.value = "助教模型异常：$problem"
            AppLog.e("LLM", "助教模型不可用：$problem path=$file")
            return null
        }
        val label = if (s.assistantVariant == "1.5b") "Qwen2.5-1.5B" else "Qwen3-4B"
        val path = file.absolutePath
        if (assistant?.loaded == true && assistantPath == path &&
            assistantThreads == s.llmThreads
        ) return assistant
        return synchronized(this) {
            if (assistantPath != path || assistant == null ||
                assistantThreads != s.llmThreads
            ) {
                val old = assistant
                // 助教固定用 CPU：GPU 只留给实时翻译，避免两个模型抢显存和 GPU 时间片拖慢字幕。
                assistant = LocalLlm(file, 6144, s.llmThreads, label, useGpu = false)
                assistantPath = path
                assistantThreads = s.llmThreads
                old?.let { closeInBackground(it) }
            }
            assistant
        }
    }

    /**
     * 设置里的线程数变了以后调用：先同步摘除旧的本地模型句柄（后台安全释放），
     * 可选立即按新线程数预热翻译模型，彻底避免卸载线程与预热协程竞态把新模型卸掉。
     */
    fun reloadLocalModelsForThreadChange(warmUp: Boolean = false) {
        warmUpJob?.cancel()
        warmUpJob = null
        unloadTranslator()
        unloadAssistant()
        AppLog.d("LLM", "线程数已变更，已卸载本地模型，下次使用按新线程数加载")
        if (warmUp) warmUpTranslator()
    }

    /**
     * 在这台设备上逐个线程数实测「首字 / 整句」耗时，并采用最快的一档。
     *
     * big.LITTLE 芯片上线程数并非越多越快（小核会拖后腿，也更容易过热降频），而不同芯片的最优值
     * 差别很大，所以用实测代替猜测。只应在未上课时调用，全程约半分钟到一分钟。
     * 中途失败或被取消时恢复原来的线程数。
     */
    suspend fun autoTuneThreads(onProgress: (String) -> Unit): String {
        val s0 = app.settings.value
        if (s0.llmMode != SettingsData.MODE_BUILTIN) return "当前使用 API 翻译，本地线程数不影响翻译速度。"
        val original = s0.llmThreads
        val topo = CpuTopology.info
        val candidates = CpuTopology.threadCandidates(original)
        if (candidates.size < 2) return "这台设备的 CPU 核心数太少，没有可比较的线程档位。"
        val rows = mutableListOf<ThreadBench>()
        var chosen = original
        try {
            for ((index, n) in candidates.withIndex()) {
                onProgress("正在测试 $n 线程（${index + 1}/${candidates.size}），请稍候…")
                app.settings.update { it.copy(llmThreads = n) }
                reloadLocalModelsForThreadChange(warmUp = false)
                val speed = measureTranslation()
                val row = ThreadBench(n, speed.firstMs, speed.totalMs)
                rows += row
                AppLog.d("LLM", "线程测速 threads=$n 首字=${row.firstMs}ms 整句=${row.totalMs}ms")
            }
            val fastest = rows.minOf { it.totalMs }
            // 差距在 3% 以内时取线程更少的一档：一样快，但更省电、更不容易过热降频。
            chosen = rows.first { it.totalMs <= fastest * 1.03 }.threads
        } finally {
            app.settings.update { it.copy(llmThreads = chosen) }
            reloadLocalModelsForThreadChange(warmUp = true)
        }
        val summary = buildString {
            append("CPU 共 ${topo.cores} 核")
            topo.performanceCores?.let { append("，其中性能核 $it 个") }
            appendLine()
            rows.forEach { r ->
                append("${r.threads} 线程：首字 ${r.firstMs}ms · 整句 ${r.totalMs}ms")
                if (r.threads == chosen) append("  ← 已采用")
                appendLine()
            }
            append(
                if (chosen != original) "线程数已从 $original 调整为 $chosen。"
                else "当前的 $original 线程已经是最快的一档。"
            )
        }
        AppLog.d("LLM", "线程自动调优完成 cpu=${topo.detail} ${summary.replace('\n', ' ')}")
        return summary
    }

    /**
     * 用两句固定例句测当前翻译模型的平均「首字 / 整句」耗时。
     * 先完整加载模型（GPU 首次要编译程序，可能超过翻译看门狗的 60 秒），再跑一句极短的让
     * System Prompt 进入前缀缓存，贴近上课时的真实状态。
     */
    private suspend fun measureTranslation(): SpeedSample {
        localTranslator()?.ensureLoaded()
        translate("你好", "zh", "en", maxTokens = 8, temperature = 0.0f, allowEmpty = true)
        var firstSum = 0L
        var totalSum = 0L
        for (text in BENCH_SAMPLES) {
            val start = android.os.SystemClock.elapsedRealtime()
            val firstAt = java.util.concurrent.atomic.AtomicLong(0L)
            translate(text, "zh", "en", maxTokens = 96, temperature = 0.0f) {
                firstAt.compareAndSet(0L, android.os.SystemClock.elapsedRealtime())
            }
            val end = android.os.SystemClock.elapsedRealtime()
            firstSum += (firstAt.get().takeIf { it > 0L } ?: end) - start
            totalSum += end - start
        }
        return SpeedSample(firstSum / BENCH_SAMPLES.size, totalSum / BENCH_SAMPLES.size)
    }

    /**
     * 同一台设备上分别用 CPU 和 GPU 跑同样的例句，并采用更快的一档。
     *
     * GPU 只有在整句不比 CPU 慢 5% 以上时才采用：速度相当时放到 GPU 更划算，因为大核可以全部留给语音识别。
     * 中途失败或被取消时恢复原来的设置。GPU 首次加载要编译 OpenCL 程序，可能需要一两分钟，之后有缓存。
     */
    suspend fun compareCpuGpu(onProgress: (String) -> Unit): String {
        val s0 = app.settings.value
        if (s0.llmMode != SettingsData.MODE_BUILTIN) return "当前使用 API 翻译，GPU 开关不影响翻译速度。"
        if (!gpuEligible(s0)) return "1.25bit 三元模型的格式 GPU 还不支持，请先在上面切换到 Q4_K_M 模型再对比。"
        if (!gpuSupported()) return "这个安装包没有 GPU 模块，无法对比。"
        val original = s0.useGpu
        var chosen = original
        var cpu: SpeedSample? = null
        var gpu: SpeedSample? = null
        var gpuDevice = ""
        try {
            onProgress("正在测 CPU（1/2），请稍候…")
            app.settings.update { it.copy(useGpu = false) }
            reloadTranslator(warmUp = false)
            cpu = measureTranslation()
            AppLog.d("LLM", "CPU/GPU 对比 CPU 首字=${cpu.firstMs}ms 整句=${cpu.totalMs}ms")

            onProgress("正在测 GPU（2/2）。第一次要编译 GPU 程序，可能需要一两分钟，请不要离开本页…")
            app.settings.update { it.copy(useGpu = true) }
            reloadTranslator(warmUp = false)
            val llm = localTranslator() ?: throw IllegalStateException(_translatorStatus.value)
            if (!llm.ensureLoaded()) throw IllegalStateException("翻译模型加载失败")
            if (llm.onGpu) {
                gpuDevice = translatorDeviceLabel()
                gpu = measureTranslation()
                AppLog.d("LLM", "CPU/GPU 对比 $gpuDevice 首字=${gpu.firstMs}ms 整句=${gpu.totalMs}ms")
            }
            chosen = gpu != null && gpu.totalMs <= cpu.totalMs * 1.05
        } finally {
            app.settings.update { it.copy(useGpu = chosen) }
            reloadTranslator(warmUp = true)
        }
        val c = cpu ?: return "对比未完成。"
        val g = gpu
        return buildString {
            append("CPU：首字 ${c.firstMs}ms · 整句 ${c.totalMs}ms")
            if (!chosen) append("  ← 已采用")
            appendLine()
            if (g != null) {
                append("$gpuDevice：首字 ${g.firstMs}ms · 整句 ${g.totalMs}ms")
                if (chosen) append("  ← 已采用")
                appendLine()
                append(
                    if (chosen) "已打开 GPU 加速翻译，语音识别和助教继续用 CPU。"
                    else "这台设备上 GPU 没有更快，已保持 CPU 翻译。"
                )
            } else {
                append("GPU：没有检测到可用的 GPU，或 GPU 初始化失败，已保持 CPU 翻译。可以在「存储与诊断」导出日志发给开发者。")
            }
        }.also { AppLog.d("LLM", "CPU/GPU 对比完成 ${it.replace('\n', ' ')}") }
    }

    fun warmUpTranslator() {
        val s = app.settings.value
        if (s.llmMode != SettingsData.MODE_BUILTIN) return
        val llm = localTranslator(s) ?: return
        warmUpJob?.cancel()
        _translatorStatus.value = "加载中…"
        warmUpJob = serviceScope.launch {
            if (!llm.ensureLoaded()) {
                if (translator === llm) _translatorStatus.value = "内置模型加载失败"
                return@launch
            }
            // 只加载权重还不够：第一句的开销大头是 KV 缓冲分配和固定提示词前缀的 prefill。
            // 按当前语言对跑一次极短贪心生成，让第一句真实字幕直接命中 KV Prefix Cache。
            // 术语只在句子里出现时才进提示词，预热不需要术语表。
            val started = System.currentTimeMillis()
            val warmTarget = when {
                s.targetLang != "auto" -> s.targetLang
                s.sourceLang.startsWith("zh") || s.sourceLang.startsWith("yue") -> "en"
                else -> "zh"
            }
            val warmSource = when {
                s.sourceLang != "auto" -> s.sourceLang
                warmTarget.startsWith("zh") -> "en"
                else -> "zh"
            }
            val warmUser = HyMt2Prompt.translation(if (warmTarget == "en") "你好" else "Hello", warmSource, warmTarget)
            runCatching {
                llm.generate("", warmUser, 4, 0.0f)
            }.onFailure {
                if (it !is CancellationException) AppLog.e("LLM", "预热生成失败（不影响使用）", it)
            }
            if (translator === llm && llm.loaded) {
                _translatorStatus.value = "内置模型就绪"
                AppLog.d("LLM", "翻译模型预热完成 ${System.currentTimeMillis() - started}ms target=$warmTarget")
            }
        }
    }

    suspend fun translate(
        text: String,
        srcLang: String,
        target: String,
        glossary: String = "",
        maxTokens: Int = 260,
        temperature: Float = 0.0f,
        allowEmpty: Boolean = false,
        config: SettingsData? = null,
        context: String = "",
        /** 只用于内置模型：强制译文以它开头（流体模式的增量翻译），返回值不含它。 */
        assistantPrefix: String? = null,
        /** 只用于内置模型：背景信息（流体模式里上一段原文），用 Hy-MT2 的「背景信息」写法。 */
        background: String? = null,
        /**
         * 只用于内置模型：这句话上一版的译文（不含 [assistantPrefix]），当投机解码的猜测。
         * 贪心解码下结果和不给一样，猜中的部分一次核对完，省掉逐字解码的时间。
         */
        draft: String? = null,
        onToken: ((String) -> Unit)? = null,
    ): String {
        if (text.isBlank()) return ""
        val s = config ?: app.settings.value
        val tgt = Langs.resolveTarget(srcLang, target)
        AppLog.d(
            "LLM",
            "翻译请求 mode=${s.llmMode} " +
                "model=${if (s.llmMode == SettingsData.MODE_API) s.apiModel else "Hy-MT2/${debugVariant ?: s.modelVariant}"} " +
                "base=${if (s.llmMode == SettingsData.MODE_API) s.apiBaseUrl else "local"} " +
                "src=$srcLang target=$tgt text=${text.length}字 ctx=${context.length}字 glossary=${glossary.length}字",
        )
        val system: String
        val userPrompt: String
        if (s.llmMode == SettingsData.MODE_API) {
            var apiSystem = Prompts.translate(tgt)
            if (glossary.isNotBlank()) {
                val capped = if (glossary.length > 480) glossary.take(480) else glossary
                apiSystem += "\n\n术语表（保持译名一致）：$capped"
            }
            system = apiSystem
            // 前文只给 API 模型（设置里的「翻译上下文参考」）；放在 user 消息里，System Prompt + 术语表的前缀不变。
            userPrompt = if (context.isNotBlank()) {
                val cappedCtx = if (context.length > 260) context.takeLast(260) else context
                "前文参考（仅用于理解代词与语境，不要重复翻译）：\n$cappedCtx\n\n请只翻译这一句：\n$text"
            } else {
                text
            }
        } else {
            // 内置 Hy-MT2：官方模板、无 System Prompt、不带前文；术语只放这句里出现的。
            // 固定的「将以下文本翻译为…：\n\n」前缀每句都一样，始终命中 KV 前缀缓存。
            system = ""
            val src = srcLang.takeIf { it.isNotBlank() && it != "auto" } ?: Langs.guessLanguage(text)
            val terms = HyMt2Prompt.termsFor(text, glossary)
            userPrompt = if (background.isNullOrBlank()) {
                HyMt2Prompt.translation(text, src, tgt, terms)
            } else {
                HyMt2Prompt.translationWithBackground(text, src, tgt, background, terms)
            }
        }
        val filter = ThinkStreamFilter()
        val stream: ((String) -> Unit)? = if (onToken == null) null else { piece ->
            val clean = filter.feed(piece)
            if (clean.isNotEmpty()) onToken(clean)
        }
        val started = System.currentTimeMillis()
        val timedOut = AtomicBoolean(false)
        val activeLocal = AtomicReference<LocalLlm?>(null)
        val raw = try {
            kotlinx.coroutines.coroutineScope {
                // withTimeout 无法打断阻塞的 JNI/OkHttp 调用；用看门狗直接取消当前生成。
                val watchdog = launch {
                    // API 模式包含「流式失败 -> 非流式重试」的时间，比本地模型多留一点余量。
                    kotlinx.coroutines.delay(if (s.llmMode == SettingsData.MODE_API) 100_000 else 60_000)
                    timedOut.set(true)
                    AppLog.e("LLM", "翻译超时，正在中断 text=${text.take(40)}")
                    if (s.llmMode == SettingsData.MODE_API) {
                        apiTranslatorCalls.forEach { runCatching { it.cancel() } }
                    } else {
                        (activeLocal.get() ?: translator)?.cancel()
                    }
                }
                try {
                    if (s.llmMode == SettingsData.MODE_API) {
                        _translatorStatus.value = "API · ${s.apiModel.ifBlank { "未填模型" }}"
                        if (s.apiBaseUrl.isBlank() || s.apiModel.isBlank()) {
                            _translatorStatus.value = "API 未配置"
                            throw RuntimeException("请先在设置里填写接口地址和模型")
                        }
                        apiTranslateWithRetry(s, system, userPrompt, maxTokens, temperature, stream).also {
                            _translatorStatus.value = "API · ${s.apiModel.ifBlank { "未填模型" }}"
                        }
                    } else {
                        val llm = localTranslator(s)
                        if (llm == null) {
                            throw RuntimeException(_translatorStatus.value)
                        }
                        activeLocal.set(llm)
                        translatorLock.withLock {
                            _translatorStatus.value = if (llm.loaded) "内置模型就绪" else "加载中…"
                            val out = llm.generate(
                                system, userPrompt, maxTokens, temperature,
                                assistantPrefix = assistantPrefix?.takeIf { it.isNotEmpty() },
                                onToken = stream,
                                draft = draft?.takeIf { speculative && it.isNotBlank() },
                            )
                            if (llm.loaded) _translatorStatus.value = "内置模型就绪"
                            out
                        }
                    }
                } finally {
                    watchdog.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (timedOut.get()) {
                _translatorStatus.value = "翻译超时"
                AppLog.e("LLM", "翻译超时 after ${System.currentTimeMillis() - started}ms text=${text.take(40)}")
                if (allowEmpty) return ""
                throw RuntimeException("翻译超时，请检查设备内存或改用 1.25bit 三元量化模型/API")
            }
            if (allowEmpty && e is java.io.IOException &&
                (e.message?.contains("Canceled", ignoreCase = true) == true ||
                    e is java.io.InterruptedIOException)
            ) {
                AppLog.d("LLM", "草稿翻译已取消 ${System.currentTimeMillis() - started}ms")
                return ""
            }
            _translatorStatus.value = "翻译失败：${e.message?.take(40) ?: "未知错误"}"
            AppLog.e("LLM", "翻译失败 ${System.currentTimeMillis() - started}ms mode=${s.llmMode} text=${text.take(40)}", e)
            throw e
        }
        val tail = filter.finish()
        if (tail.isNotEmpty()) onToken?.invoke(tail)
        if (timedOut.get()) {
            val partial = Think.strip(raw)
            _translatorStatus.value = "翻译超时"
            AppLog.e("LLM", "翻译超时 after ${System.currentTimeMillis() - started}ms，已返回 ${partial.length}字")
            if (partial.isNotBlank()) return partial
            if (allowEmpty) return ""
            throw RuntimeException("翻译超时，请检查设备内存或改用 1.25bit 三元量化模型/API")
        }
        val clean = Think.strip(raw)
        if (clean.isBlank()) {
            if (allowEmpty) {
                AppLog.d("LLM", "草稿翻译为空（通常是被下一句取消） ${System.currentTimeMillis() - started}ms")
                return ""
            }
            val emptyMessage = if (s.llmMode == SettingsData.MODE_API) {
                "接口没有返回译文（请检查模型名、接口地址或服务端 thinking 设置）"
            } else {
                "翻译模型没有输出（可能内存不足）"
            }
            _translatorStatus.value = emptyMessage
            AppLog.e("LLM", "翻译输出为空 ${System.currentTimeMillis() - started}ms mode=${s.llmMode} text=${text.take(40)} ${AppLog.memory()}")
            throw RuntimeException(emptyMessage)
        }
        AppLog.d("LLM", "翻译完成 ${System.currentTimeMillis() - started}ms src=${text.length}字 dst=${clean.length}字")
        return clean
    }

    /**
     * [background] = true：自动触发的后台分析（课堂要点、自动问答）。本地模型会给实时翻译让路，
     * 所以可能被暂停较久，超时也相应放宽；用户主动发起的提问/回顾保持 false，不受影响。
     */
    suspend fun analyze(
        system: String,
        prompt: String,
        maxTokens: Int = 360,
        temperature: Float = 0.3f,
        background: Boolean = false,
        onToken: ((String) -> Unit)? = null,
    ): String? {
        val s = app.settings.value
        val filter = ThinkStreamFilter()
        val stream: ((String) -> Unit)? = if (onToken == null) null else { piece ->
            val clean = filter.feed(piece)
            if (clean.isNotEmpty()) onToken(clean)
        }
        val started = System.currentTimeMillis()
        // 平板 CPU 生成 400 字左右可能超过两分钟，本地模型给足时间；API 仍按网络超时处理。
        val timeoutMs = when {
            s.analysisMode == SettingsData.MODE_API -> 120_000L
            // 后台任务会在字幕翻译期间暂停，暂停时间不应算作「生成太慢」。
            background -> 600_000L
            else -> 240_000L
        }
        val timedOut = AtomicBoolean(false)
        val activeLocal = AtomicReference<LocalLlm?>(null)
        val raw = try {
            kotlinx.coroutines.coroutineScope {
                val watchdog = launch {
                    kotlinx.coroutines.delay(timeoutMs)
                    timedOut.set(true)
                    AppLog.e("LLM", "助教生成超过 ${timeoutMs / 1000}s，正在中断")
                    if (s.analysisMode == SettingsData.MODE_API) {
                        apiAssistantCalls.forEach { runCatching { it.cancel() } }
                    } else {
                        (activeLocal.get() ?: assistant)?.cancel()
                    }
                }
                try {
                    if (s.analysisMode == SettingsData.MODE_API) {
                        val base = s.analysisBaseUrl.ifBlank { s.apiBaseUrl }
                        val model = s.analysisModel.ifBlank { s.apiModel }
                        val key = s.analysisKey.ifBlank { s.apiKey }
                        if (base.isBlank() || model.isBlank()) {
                            _assistantStatus.value = "助教 API 未配置"
                            null
                        } else {
                            val text = apiAnalyzeWithRetry(base, model, key, system, prompt, maxTokens, temperature, stream)
                            if (!text.isNullOrBlank()) _assistantStatus.value = "API · $model"
                            text
                        }
                    } else {
                        val llm = localAssistant() ?: throw RuntimeException(_assistantStatus.value)
                        activeLocal.set(llm)
                        val run: suspend () -> String = {
                            assistantLock.withLock {
                                if (!llm.ensureLoaded()) {
                                    throw RuntimeException("助教模型加载失败（文件损坏或内存不足）")
                                }
                                _assistantStatus.value = "${llm.label} 就绪"
                                llm.generate(system, prompt, maxTokens, temperature, onToken = stream, background = background)
                            }
                        }
                        // 用户主动发起的请求：让排在前面、正在让路的后台生成全速跑完，别挡着用户。
                        if (background) run() else llm.withForegroundPriority(run)
                    }
                } finally {
                    watchdog.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (timedOut.get()) {
                _assistantStatus.value = "助教生成超时"
                AppLog.e("LLM", "助教生成超时 ${System.currentTimeMillis() - started}ms")
                throw RuntimeException("助教生成超时，请检查设备内存或改用 API")
            }
            _assistantStatus.value = "助教失败：${e.message?.take(40) ?: "未知错误"}"
            AppLog.e("LLM", "助教生成失败 ${System.currentTimeMillis() - started}ms", e)
            throw e
        }
        val tail = filter.finish()
        if (tail.isNotEmpty()) onToken?.invoke(tail)
        if (timedOut.get()) {
            val partial = raw?.let { Think.strip(it) }.orEmpty()
            _assistantStatus.value = "助教生成超时"
            AppLog.e("LLM", "助教生成超时 ${System.currentTimeMillis() - started}ms，已生成 ${partial.length}字")
            if (partial.isNotBlank()) return partial
            throw RuntimeException("助教生成超时，请检查设备内存或改用 API")
        }
        AppLog.d("LLM", "助教生成完成 ${System.currentTimeMillis() - started}ms out=${raw?.length ?: 0}字")
        return raw?.let { Think.strip(it) }
    }

    /** 本地助教模型已经加载：只有这时才做内置模式的同音字校对（不再借用翻译模型）。 */
    fun localCorrectorReady(): Boolean = assistant?.loaded == true

    suspend fun correct(text: String, context: String): String? {
        if (text.isBlank()) return null
        // 校对提示词是中文同音字/错别字修正，原文几乎没有汉字时没有可改的。
        if (text.count { it in '一'..'鿿' } < 2) return null
        val s = app.settings.value
        val user = "上下文：${context.ifBlank { "（无）" }}\n\n识别文本：$text"
        val raw = try {
            if (s.llmMode == SettingsData.MODE_API) {
                if (s.apiBaseUrl.isBlank() || s.apiModel.isBlank()) return null
                val api = ApiLlm(s.apiBaseUrl, s.apiModel, s.apiKey)
                apiTranslatorCalls.add(api)
                try {
                    withTimeout(30_000) { api.generate(Prompts.CORRECT, user, 200, 0.1f) }
                } finally {
                    apiTranslatorCalls.remove(api)
                }
            } else {
                // 若助教指令模型已加载，优先由助教执行同音字校正，避免破坏翻译模型的 KV Prefix Cache。
                val loadedAssistant = assistant?.takeIf { it.loaded }
                if (loadedAssistant != null) {
                    assistantLock.withLock {
                        // 校对是纯后台任务：给字幕让路；若因此超时，本句校对直接跳过。
                        withTimeout(30_000) {
                            loadedAssistant.generate(Prompts.CORRECT, user, 200, 0.1f, background = true)
                        }
                    }
                } else {
                    // 助教模型没加载就不校对：翻译模型（Hy-MT2）不是校对模型，借用它会占住翻译锁十几秒，
                    // 字幕翻译全得排队，还会把翻译的 KV 前缀缓存冲掉。
                    return null
                }
            }
        } catch (_: Throwable) {
            return null
        }
        val fixed = Think.strip(raw).trim('"', '“', '”', '「', '」', '\n', ' ')
        if (fixed.isBlank() || fixed == text) return text
        val cjk = fixed.count { it in '一'..'鿿' }
        val textCjk = text.count { it in '一'..'鿿' }
        if (textCjk >= 2) {
            if (fixed.length != text.length) return null
            if (cjk < textCjk * 0.7) return null
            var diff = 0
            for (i in text.indices) if (text[i] != fixed[i]) diff++
            if (diff > max(2, text.length / 4)) return null
        } else {
            if (fixed.length > text.length * 2 || fixed.length < text.length / 2) return null
        }
        return fixed
    }

    @Synchronized
    fun unloadTranslator() {
        warmUpJob?.cancel()
        warmUpJob = null
        val old = translator
        translator = null
        translatorPath = ""
        translatorThreads = 0
        translatorUseGpu = false
        _translatorStatus.value = "未加载"
        old?.let { closeInBackground(it) }
    }

    @Synchronized
    fun unloadAssistant() {
        val old = assistant
        assistant = null
        assistantPath = ""
        assistantThreads = 0
        _assistantStatus.value = "未加载"
        old?.let { closeInBackground(it) }
    }

    fun cancelTranslation() {
        translator?.cancel()
        apiTranslatorCalls.forEach { runCatching { it.cancel() } }
    }

    fun cancelAssistant() {
        assistant?.cancel()
        apiAssistantCalls.forEach { runCatching { it.cancel() } }
    }

    @Synchronized
    fun unloadAll() {
        warmUpJob?.cancel()
        warmUpJob = null
        val t = translator
        val a = assistant
        translator = null
        assistant = null
        translatorPath = ""
        assistantPath = ""
        translatorThreads = 0
        assistantThreads = 0
        translatorUseGpu = false
        _translatorStatus.value = "未加载"
        _assistantStatus.value = "未加载"
        t?.let { closeInBackground(it) }
        a?.let { closeInBackground(it) }
    }
}
