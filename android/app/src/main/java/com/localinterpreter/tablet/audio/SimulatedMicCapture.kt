package com.localinterpreter.tablet.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * 仅调试包使用（见 DevBench.startSimulatedLive）：把一个 16k 单声道 16 位 WAV 按真实时间节奏、
 * 按麦克风一样大小的块（约 43ms）喂给同传流程，当作麦克风输入。用来在真机上复现
 * 「连续说话 + 背景声」时的分句、预览和延迟，而不用对着平板放声音。
 * 文件放完后继续送极轻的底噪，直到 [stop]，这样最后一句也能正常停顿切句。
 */
class SimulatedMicCapture(
    private val file: File,
    private val onFrames: (FloatArray) -> Unit,
    private val onError: (String) -> Unit,
) : AudioCapture {
    override val label: String = "模拟麦克风（${file.name}）"
    @Volatile private var running = false
    private var worker: Thread? = null

    override fun start() {
        val samples = readPcm16Mono16k(file)
        running = true
        worker = thread(name = "sim-mic", isDaemon = true) {
            val frame = 683 // 48k 下 2048 个样本重采样到 16k，和 MicCapture 的块大小一致
            val started = System.nanoTime()
            var pos = 0L
            val noise = java.util.Random(7)
            try {
                while (running) {
                    val out = FloatArray(frame)
                    for (i in 0 until frame) {
                        val idx = pos + i
                        out[i] = if (idx < samples.size) samples[idx.toInt()]
                        else (noise.nextGaussian() * 0.001).toFloat()
                    }
                    pos += frame
                    val dueNs = started + pos * 1_000_000_000L / 16000
                    val waitMs = (dueNs - System.nanoTime()) / 1_000_000
                    if (waitMs > 0) Thread.sleep(waitMs)
                    if (!running) break
                    onFrames(out)
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                if (running) onError("模拟麦克风出错：${t.message}")
            }
        }
    }

    override fun stop() {
        running = false
        worker?.interrupt()
        worker = null
    }

    companion object {
        /** 读 16k 单声道 16 位 PCM WAV（只认这种格式，测试文件自己生成）。 */
        fun readPcm16Mono16k(file: File): FloatArray {
            val bytes = file.readBytes()
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(bytes.size > 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "不是 WAV 文件" }
            var p = 12
            var rate = 0
            var channels = 0
            var bits = 0
            while (p + 8 <= bytes.size) {
                val id = String(bytes, p, 4)
                val size = buf.getInt(p + 4)
                if (id == "fmt ") {
                    channels = buf.getShort(p + 10).toInt()
                    rate = buf.getInt(p + 12)
                    bits = buf.getShort(p + 22).toInt()
                } else if (id == "data") {
                    require(rate == 16000 && channels == 1 && bits == 16) {
                        "需要 16k 单声道 16 位 WAV，实际 rate=$rate channels=$channels bits=$bits"
                    }
                    val n = minOf(size, bytes.size - p - 8) / 2
                    return FloatArray(n) { buf.getShort(p + 8 + it * 2) / 32768f }
                }
                p += 8 + size + (size and 1)
            }
            throw IllegalArgumentException("WAV 里没有 data 块")
        }
    }
}
