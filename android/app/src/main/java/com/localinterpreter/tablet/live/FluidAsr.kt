package com.localinterpreter.tablet.live

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.localinterpreter.tablet.util.AppLog
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * 流体模式（仅调试包原型）的流式识别：x-asr 480ms 中英双语流式模型，边听边出原文。
 *
 * 音频按绝对样本号（和送进 VAD 的样本同一套坐标）送进来；VAD 那边每切走一句，调用 [rebase]：
 * 流重置，从切点开始把切点之后已经听到的音频重新喂一遍，这样流式原文永远只显示「还没切走的那部分话」。
 * 所有识别在自己的线程里做，回调 [onPartial] 也在这个线程里。
 *
 * 模型文件放在 App 外部私有目录 files/fluid/xasr/（adb push 即可，不进 git、不进安装包）。
 */
internal class FluidAsr(
    /** 模型由调用方持有（加载要好几秒，跨场次复用），这里只建/释放流。 */
    private val recognizer: OnlineRecognizer,
    private val onPartial: (Partial) -> Unit,
) {
    /**
     * 一次流式结果。[words] 是词（中文按字）的列表，[lastWordAt] 是最后一个词在音频里的位置（绝对样本号，
     * 按模型自己给的时间戳估算），[audioEnd] 是到目前为止喂进去的音频末尾；[epoch] 用来丢掉切句前的旧结果。
     */
    data class Partial(
        val text: String,
        val words: Int,
        val lastWordAt: Long,
        val audioEnd: Long,
        val epoch: Int,
        val decodeMs: Long,
    )

    private sealed class Msg {
        class Audio(val samples: FloatArray, val end: Long) : Msg()
        class Rebase(val from: Long, val samples: FloatArray, val epoch: Int) : Msg()
        object Stop : Msg()
    }

    private val queue = LinkedBlockingQueue<Msg>()
    private val epoch = AtomicInteger(0)
    private var stream: OnlineStream = recognizer.createStream()
    private var streamStart = 0L
    private var fedEnd = 0L
    private var lastText = ""
    private val thread = Thread({ loop() }, "fluid-asr").apply {
        isDaemon = true
        start()
    }

    /** 当前句的编号：VAD 每切走一句加 1。比它旧的结果和翻译都要丢掉。 */
    fun currentEpoch(): Int = epoch.get()

    fun accept(samples: FloatArray, end: Long) {
        queue.offer(Msg.Audio(samples, end))
    }

    /** VAD 切走了 [from] 之前的话：从 [from] 起重新识别，[samples] 是从 [from] 到现在已经听到的音频。 */
    fun rebase(from: Long, samples: FloatArray): Int {
        val e = epoch.incrementAndGet()
        queue.offer(Msg.Rebase(from, samples, e))
        return e
    }

    fun release() {
        queue.offer(Msg.Stop)
    }

    private fun loop() {
        var curEpoch = 0
        try {
            while (true) {
                var msg = queue.take()
                var dirty = false
                // 切句后的第一次结果（哪怕是空的）一定要发出去，让界面清掉上一句的流式原文。
                var force = false
                // 一次把排着的音频都喂进去再解码，免得每 32ms 解一次。
                while (true) {
                    when (msg) {
                        is Msg.Stop -> return
                        is Msg.Rebase -> {
                            stream.release()
                            stream = recognizer.createStream()
                            streamStart = msg.from
                            curEpoch = msg.epoch
                            lastText = ""
                            if (msg.samples.isNotEmpty()) stream.acceptWaveform(msg.samples, SAMPLE_RATE)
                            fedEnd = msg.from + msg.samples.size
                            dirty = true
                            force = true
                        }
                        is Msg.Audio -> {
                            // rebase 已经把切点之后的音频补喂过了，重复的部分跳过。
                            val start = msg.end - msg.samples.size
                            if (msg.end > fedEnd) {
                                val skip = (fedEnd - start).coerceIn(0L, msg.samples.size.toLong()).toInt()
                                val part = if (skip == 0) msg.samples else msg.samples.copyOfRange(skip, msg.samples.size)
                                stream.acceptWaveform(part, SAMPLE_RATE)
                                fedEnd = msg.end
                                dirty = true
                            }
                        }
                    }
                    msg = queue.poll() ?: break
                }
                if (!dirty) continue
                val t0 = System.nanoTime()
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                val decodeMs = (System.nanoTime() - t0) / 1_000_000
                val r = recognizer.getResult(stream)
                val text = r.text.trim()
                if (text == lastText && !force) continue
                lastText = text
                val lastTs = r.timestamps.lastOrNull() ?: 0f
                onPartial(
                    Partial(
                        text = text,
                        words = TranslateQueue.words(text),
                        lastWordAt = streamStart + (lastTs * SAMPLE_RATE).toLong(),
                        audioEnd = fedEnd,
                        epoch = curEpoch,
                        decodeMs = decodeMs,
                    ),
                )
            }
        } catch (t: Throwable) {
            AppLog.e("Fluid", "流式识别线程异常", t)
        } finally {
            runCatching { stream.release() }
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16000

        /** 模型目录：外部私有目录下的 fluid/xasr。 */
        fun modelDir(filesDir: File?): File = File(filesDir, "fluid/xasr")

        /** 加载流式识别模型（第一次约 4 秒）；文件不全或加载失败返回 null。 */
        fun loadRecognizer(dir: File, threads: Int): OnlineRecognizer? {
            val enc = File(dir, "encoder.int8.onnx")
            val dec = File(dir, "decoder.onnx")
            val join = File(dir, "joiner.int8.onnx")
            val tokens = File(dir, "tokens.txt")
            val missing = listOf(enc, dec, join, tokens).filterNot { it.isFile }
            if (missing.isNotEmpty()) {
                AppLog.e("Fluid", "流式识别模型缺文件：${missing.joinToString { it.name }}（放到 $dir）")
                return null
            }
            return runCatching {
                val t0 = System.currentTimeMillis()
                val config = OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = enc.absolutePath,
                            decoder = dec.absolutePath,
                            joiner = join.absolutePath,
                        ),
                        tokens = tokens.absolutePath,
                        numThreads = threads,
                        provider = "cpu",
                    ),
                    endpointConfig = EndpointConfig(),
                    // 切句交给 VAD（再用 SenseVoice 出最终原文）；流式这边不自己断句。
                    enableEndpoint = false,
                    decodingMethod = "greedy_search",
                )
                val rec = OnlineRecognizer(null, config)
                AppLog.d("Fluid", "流式识别模型加载 ${System.currentTimeMillis() - t0}ms threads=$threads dir=$dir")
                rec
            }.onFailure { AppLog.e("Fluid", "流式识别模型加载失败", it) }.getOrNull()
        }
    }
}

/**
 * 增量翻译的「稳定前缀」（local agreement）：前后两次译文一致的开头才锁定，锁定后不再改，
 * 下一次翻译把它当作译文开头喂给模型，只算后面。省略号之后的不锁（模型对半句话常用「……」占位），
 * 句末标点也不锁（原文还在往下说）。纯 Kotlin，单元测试见 FluidStableTest。
 */
internal class StablePrefix {
    var stable: String = ""
        private set
    private var previous: String? = null

    /** 新的一次完整译文（= 稳定前缀 + 这次算出来的尾巴）。返回更新后的稳定前缀。 */
    fun update(display: String): String {
        val prev = previous
        previous = display
        if (prev == null) return stable
        var agreed = commonPrefix(prev, display)
        // 拉丁文字别锁半个词（see / sell 的公共开头 se）：退回到这个词前面。
        if (agreed.isNotEmpty() && isLatin(agreed.last()) && (isLatin(prev.getOrNull(agreed.length) ?: ' ') || isLatin(display.getOrNull(agreed.length) ?: ' '))) {
            agreed = agreed.dropLastWhile { isLatin(it) }
        }
        val dots = agreed.indexOfFirst { it == '…' || it == '⋯' }
        if (dots >= 0) agreed = agreed.substring(0, dots)
        agreed = agreed.trimEnd { it in SENTENCE_END || it.isWhitespace() }
        if (agreed.length > stable.length && agreed.startsWith(stable)) stable = agreed
        return stable
    }

    fun reset() {
        stable = ""
        previous = null
    }

    companion object {
        private const val SENTENCE_END = "。！？.!?；;"

        private fun isLatin(c: Char): Boolean = c.code < 0x2E80 && (c.isLetterOrDigit() || c == '\'')

        fun commonPrefix(a: String, b: String): String {
            val n = minOf(a.length, b.length)
            var i = 0
            while (i < n && a[i] == b[i]) i++
            // 别把一个代理对拆成两半。
            if (i > 0 && i < a.length && Character.isHighSurrogate(a[i - 1])) i--
            return a.substring(0, i)
        }
    }
}
