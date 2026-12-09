package com.localinterpreter.tablet.llm

import android.content.pm.ApplicationInfo
import com.localinterpreter.tablet.App
import com.localinterpreter.tablet.util.AppLog
import com.localinterpreter.tablet.util.CpuTopology
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.localinterpreter.tablet.asr.AsrEngine
import com.localinterpreter.tablet.ui.readWav
import java.util.concurrent.atomic.AtomicLong
import java.io.File

/**
 * 开发者测速（只在可调试的安装包里可用）：在应用自己的进程里按真实翻译流程跑一组配置，
 * 用来在真机上比较模型、线程数、绑核和 CPU/GPU。adb 启动的命令行程序会被部分厂商系统限制在
 * 少数几个核上，测不出应用在前台时的真实速度，所以测速必须在应用进程内进行。
 *
 * 用法：
 *   adb shell am start -n com.localinterpreter.tablet/.MainActivity \
 *     --es li_bench "q2:4,q2:5:pin,q4:4:gpu" --ei li_bench_rounds 2
 * 每项配置为「模型(q2|q4):线程数[:gpu][:pin][:bN][:short|:noctx]」；pin = 推理线程只用性能核，
 * bN = prefill 用 N 个线程，short/noctx/off/offbg = 提示词形式（见下），
 * asr = 测速同时在后台循环跑语音识别（模拟上课时识别和翻译抢 CPU）。
 * 结果写进诊断日志（标签 Bench）和 files/bench.txt。
 */
object DevBench {
    /** 英文课堂口语，长度分布接近真实课堂字幕（平均约 70 个字符，偶有长句）。 */
    private val SENTENCES = listOf(
        "Okay, so let's get started with today's topic.",
        "Last week we talked about how supply and demand determine the equilibrium price in a competitive market.",
        "Today I want to look at what happens when the government steps in and sets a price ceiling.",
        "A price ceiling is a legal maximum on the price that sellers can charge.",
        "Can anyone give me an example?",
        "Right, rent control in big cities is the classic example, and it has been studied a lot.",
        "When the ceiling is below the equilibrium price, the quantity demanded exceeds the quantity supplied, so we get a shortage.",
        "That shortage has to be rationed somehow, through waiting lists, through discrimination, or through black markets.",
        "Now, the important thing for the exam is that you can draw this diagram and identify the deadweight loss.",
        "The deadweight loss is this triangle here, between the supply curve and the demand curve.",
        "It represents transactions that would have benefited both buyers and sellers but no longer happen.",
        "Let's take a five minute break and then we will work through the problem set together.",
    )

    private const val SHORT_CONTEXT_RULE =
        "\n输入如果带「前文：」，那只是上一句原文，仅用于理解语境，不要翻译它；只翻译「原文：」后面的内容。"

    @Volatile private var job: Job? = null

    private data class Row(val label: String, val totalMs: Long, val firstMs: Long, val pps: Double, val tps: Double, val outChars: Int)

    fun maybeStart(app: App, spec: String?, rounds: Int, onDone: () -> Unit = {}) {
        if (spec.isNullOrBlank()) return onDone()
        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return onDone()
        if (job?.isActive == true) {
            AppLog.d("Bench", "已有测速在进行，忽略：$spec")
            return
        }
        job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                run(app, spec, rounds.coerceIn(1, 5))
            } catch (t: Throwable) {
                AppLog.e("Bench", "测速失败", t)
            } finally {
                onDone()
            }
        }
    }

    /**
     * 用 App 外部文件目录里的 16k 单声道 WAV 当麦克风，按真实时间跑一场同传（设置照用当前的），
     * 放完再等 10 秒收尾后自动结束；这场不调助教，结束后课次自动删除。用法：
     *   adb push sim.wav /sdcard/Android/data/com.localinterpreter.tablet/files/sim.wav
     *   adb shell am start -n com.localinterpreter.tablet/.MainActivity --es li_sim sim.wav
     * 结果看诊断日志里的 分句/预览识别/最终识别/原文上屏/译文首字 行。
     */
    fun startSimulatedLive(app: App, context: android.content.Context, name: String, onDone: () -> Unit) {
        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return onDone()
        val file = File(app.getExternalFilesDir(null), name)
        if (!file.isFile) {
            AppLog.e("Bench", "模拟麦克风：找不到 $file")
            return onDone()
        }
        if (app.live.state.value.running || app.live.state.value.starting) {
            AppLog.e("Bench", "模拟麦克风：正在同传，跳过")
            return onDone()
        }
        if (job?.isActive == true) {
            AppLog.d("Bench", "已有测速在进行，忽略模拟麦克风")
            return
        }
        val durationMs = runCatching {
            com.localinterpreter.tablet.audio.SimulatedMicCapture.readPcm16Mono16k(file).size / 16L
        }.getOrElse {
            AppLog.e("Bench", "模拟麦克风：读不了 $file", it)
            return onDone()
        }
        AppLog.d("Bench", "模拟麦克风开始 file=$name 时长=${durationMs}ms")
        app.live.start(context, com.localinterpreter.tablet.live.LiveSource.MIC, null, simulatedMic = file)
        job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                delay(durationMs + 10_000)
                app.live.stop()
                var waited = 0
                while ((app.live.state.value.running || app.live.state.value.stopping) && waited < 600) {
                    delay(100)
                    waited++
                }
                AppLog.d("Bench", "模拟麦克风结束")
            } finally {
                onDone()
            }
        }
    }

    private suspend fun run(app: App, spec: String, rounds: Int) {
        if (app.live.state.value.running) {
            AppLog.d("Bench", "正在同传，跳过测速")
            return
        }
        app.llm.unloadAll()
        val topo = CpuTopology.info
        val perfMask = CpuTopology.performanceMask()
        AppLog.d("Bench", "开始 spec=$spec rounds=$rounds cpu=${topo.detail} perfMask=0x${perfMask.toString(16)}")
        val rows = mutableListOf<Row>()
        for (raw in spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val parts = raw.split(':')
            val variant = parts[0]
            val threads = parts.getOrNull(1)?.toIntOrNull() ?: 4
            val gpu = "gpu" in parts
            val mask = if ("pin" in parts) perfMask else 0L
            val batchThreads = parts.firstOrNull { it.startsWith("b") && it.drop(1).toIntOrNull() != null }
                ?.drop(1)?.toInt() ?: 0
            val file = app.models.translatorModel(variant)
            if (!file.isFile) {
                AppLog.e("Bench", "$raw：模型文件不存在 $file")
                continue
            }
            val llm = LocalLlm(file, 1536, threads, "Bench[$raw]", useGpu = gpu, cpuMask = mask, threadsBatch = batchThreads)
            var asrLoad: AsrLoad? = null
            try {
                if (!llm.ensureLoaded()) {
                    AppLog.e("Bench", "$raw：加载失败")
                    continue
                }
                if (gpu && !llm.onGpu) {
                    AppLog.e("Bench", "$raw：GPU 不可用，跳过")
                    continue
                }
                // 提示词形式：long = 现在的 System Prompt +「前文参考…请只翻译这一句」；short = 说明移进
                // System Prompt、user 只留「前文：/原文：」；noctx = 现在的 System Prompt、不带前文；
                // off = 模型卡里的官方模板（无 System Prompt）；offbg = 官方「背景信息」模板带上一句。
                val promptMode = listOf("short", "noctx", "offbg", "off").firstOrNull { it in parts } ?: "long"
                val target = Langs.name("zh")
                val system = when (promptMode) {
                    "short" -> Prompts.translate("zh") + SHORT_CONTEXT_RULE
                    "off", "offbg" -> ""
                    else -> Prompts.translate("zh")
                }
                fun userPrompt(text: String, prev: String): String = when {
                    promptMode == "off" || (promptMode == "offbg" && prev.isBlank()) ->
                        "将以下文本翻译为$target，注意只需要输出翻译后的结果，不要额外解释：\n\n$text"
                    promptMode == "offbg" ->
                        "【背景信息】\n$prev\n\n请结合背景信息将以下文本翻译为$target。\n\n【待翻译文本】\n$text"
                    prev.isBlank() || promptMode == "noctx" -> text
                    promptMode == "short" -> "前文：$prev\n原文：$text"
                    else -> "前文参考（仅用于理解代词与语境，不要重复翻译）：\n$prev\n\n请只翻译这一句：\n$text"
                }
                // 预热：让固定前缀进入 KV 缓存，GPU 顺便编译/加载 kernel。
                llm.generate(system, userPrompt("Hello.", ""), 8, 0f)
                if ("asr" in parts) asrLoad = startAsrLoad(app).also { it.ready.await() }
                val total = mutableListOf<Long>()
                val first = mutableListOf<Long>()
                var newTok = 0L
                var prefillUs = 0L
                var genTok = 0L
                var decodeUs = 0L
                var outChars = 0
                repeat(rounds) { round ->
                    var prev = ""
                    for ((i, text) in SENTENCES.withIndex()) {
                        val user = userPrompt(text, prev)
                        val maxTokens = (text.length * 3 + 48).coerceIn(64, 280)
                        val t0 = System.nanoTime()
                        val out = Think.strip(llm.generate(system, user, maxTokens, 0f))
                        val ms = (System.nanoTime() - t0) / 1_000_000
                        val st = llm.lastStats ?: continue
                        total += ms
                        first += st[5] / 1000
                        newTok += st[0] - st[1]
                        prefillUs += st[2]
                        genTok += st[3]
                        decodeUs += st[4]
                        outChars += out.length
                        if (round == 0) AppLog.d("Bench", "$raw #$i ${ms}ms 「$out」")
                        prev = text
                    }
                }
                val row = Row(
                    raw,
                    total.average().toLong(),
                    first.average().toLong(),
                    if (prefillUs > 0) newTok * 1e6 / prefillUs else 0.0,
                    if (decodeUs > 0) genTok * 1e6 / decodeUs else 0.0,
                    outChars / total.size.coerceAtLeast(1),
                )
                rows += row
                asrLoad?.let {
                    it.job.cancelAndJoin()
                    val n = it.runs.get().coerceAtLeast(1)
                    AppLog.d("Bench", "$raw 同时识别 ${it.runs.get()} 次，平均每次 ${it.totalMs.get() / n}ms")
                }
                AppLog.d("Bench", "结果 ${fmt(row)} device=${if (llm.onGpu) "GPU" else "CPU"}")
            } finally {
                asrLoad?.job?.cancel()
                llm.close()
            }
        }
        val summary = buildString {
            appendLine("spec=$spec rounds=$rounds sentences=${SENTENCES.size} cpu=${topo.detail}")
            rows.forEach { appendLine(fmt(it)) }
        }
        runCatching { File(app.filesDir, "bench.txt").appendText(summary + "\n") }
        AppLog.d("Bench", "完成\n$summary")
    }

    private class AsrLoad(
        val job: Job,
        val ready: CompletableDeferred<Unit>,
        val runs: AtomicLong,
        val totalMs: AtomicLong,
    )

    /**
     * 后台循环识别内置测试音频的前 6 秒（相当于上课时的预览识别 + 最终识别），每次之间停 400ms，
     * 用来测「识别和翻译同时跑」时的翻译速度。
     */
    private fun startAsrLoad(app: App): AsrLoad {
        val ready = CompletableDeferred<Unit>()
        val runs = AtomicLong()
        val totalMs = AtomicLong()
        val job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val engine = AsrEngine()
            try {
                val all = readWav(app, "test_zh.wav")
                val window = if (all.size > 16000 * 6) all.copyOf(16000 * 6) else all
                engine.ensureLoaded("auto")
                ready.complete(Unit)
                while (isActive) {
                    val t0 = System.nanoTime()
                    engine.transcribe(window, "auto")
                    runs.incrementAndGet()
                    totalMs.addAndGet((System.nanoTime() - t0) / 1_000_000)
                    delay(400)
                }
            } finally {
                ready.complete(Unit)
                engine.release()
            }
        }
        return AsrLoad(job, ready, runs, totalMs)
    }

    private fun fmt(r: Row): String = String.format(
        java.util.Locale.US,
        "%-14s 整句 %5dms  首字 %5dms  prefill %6.1f tok/s  decode %5.1f tok/s  译文 %d 字",
        r.label, r.totalMs, r.firstMs, r.pps, r.tps, r.outChars,
    )
}
