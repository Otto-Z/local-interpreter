package com.localinterpreter.tablet.live

import uniffi.local_interpreter_core.FfiCutReason
import uniffi.local_interpreter_core.FfiEngineConfig
import uniffi.local_interpreter_core.FfiFluidEvent
import uniffi.local_interpreter_core.FfiFluidOptions
import uniffi.local_interpreter_core.FfiFluidSummary
import uniffi.local_interpreter_core.FfiGenerateStats
import uniffi.local_interpreter_core.FfiTerm
import uniffi.local_interpreter_core.FluidListener
import uniffi.local_interpreter_core.FluidSessionHandle
import uniffi.local_interpreter_core.LocalEngine

/**
 * [RustFluidEngine] 的实现（见 [RustFluid]）。模型跨场次复用；同一时间只跑一场。
 */
class RustFluidImpl : RustFluidEngine {
    private var engine: LocalEngine? = null
    private var engineKey = ""

    @Synchronized
    override fun load(config: RustFluidConfig): String {
        engine?.let { e ->
            if (engineKey == config.key) return e.backendSummary()
            e.close()
            engine = null
        }
        val e = LocalEngine.load(
            FfiEngineConfig(
                libDir = config.libDir,
                streamingAsrDir = config.streamingAsrDir,
                streamingAsrThreads = config.streamingAsrThreads,
                vadModel = config.vadModel,
                pauseMs = config.pauseMs.coerceAtLeast(0).toUInt(),
                // 0 = 14 秒，和 App 的 VAD 上限一样；长句由会话自己在 5–8 秒切。
                maxSentenceSeconds = 0f,
                sensevoiceModel = config.senseVoiceModel,
                sensevoiceTokens = config.senseVoiceTokens,
                sensevoiceThreads = config.senseVoiceThreads,
                translatorModel = config.translatorModel,
                translatorThreads = config.translatorThreads,
                // 和 App 的内置翻译一样（一句原文 + 术语表，1536 够用）。
                translatorCtx = 1536u,
            )
        )
        engine = e
        engineKey = config.key
        return e.backendSummary()
    }

    @Synchronized
    override fun unload() {
        engine?.close()
        engine = null
        engineKey = ""
    }

    @Synchronized
    override fun start(options: RustFluidOptions, events: RustFluidEvents): RustFluidSession {
        val e = engine ?: error("Rust 核心的模型还没加载")
        val handle = e.startFluid(
            FfiFluidOptions(
                sourceLang = options.sourceLang,
                targetLang = options.targetLang,
                terms = options.terms.map { FfiTerm(source = it.first, target = it.second) },
                guess = options.guess,
                tune = options.tune,
                step = 3u,
                maxStep = 5u,
                pinTranslator = true,
                split = true,
                noiseFloor = options.noiseFloor,
            ),
            Listener(events),
        )
        return Session(handle)
    }

    /** 在 Rust 的线程里被调用：只转成 [RustFluidEvents] 的调用，那边负责马上交给自己的协程。 */
    private class Listener(private val events: RustFluidEvents) : FluidListener {
        override fun onEvent(event: FfiFluidEvent) {
            when (event) {
                is FfiFluidEvent.Source -> events.onSource(
                    event.sentence.toLong(), event.text, event.words.toInt(), event.lastWordSample.toLong(),
                )
                is FfiFluidEvent.Draft -> {
                    val d = event.draft
                    events.onDraft(
                        d.sentence.toLong(), d.seq.toLong(), d.text, d.stableChars.toInt(), d.lastWordSample.toLong(),
                        "词=${d.words} 等待=${d.waitMs.toLong()}ms 翻译=${d.translateMs.toLong()}ms " +
                            "锁定=${d.prefixChars}→${d.stableChars}字 首段=${d.firstInSentence} ${stats(d.stats)}",
                    )
                }
                is FfiFluidEvent.SentenceEnd -> events.onSentenceEnd(
                    event.sentence.toLong(), event.startSample.toLong(), event.endSample.toLong(),
                    when (event.reason) {
                        FfiCutReason.PAUSE -> "停顿"
                        FfiCutReason.LONG_SENTENCE -> "长句切分"
                        FfiCutReason.FORCED -> "强制切分"
                    },
                )
                is FfiFluidEvent.SourceDropped -> events.onSourceDropped(event.sentence.toLong())
                is FfiFluidEvent.FinalSource -> events.onFinalSource(event.sentence.toLong(), event.text)
                is FfiFluidEvent.Final -> {
                    val t = event.translation
                    events.onFinal(
                        t.sentence.toLong(), t.text, t.speechEndSample.toLong(),
                        "翻译=${t.translateMs.toLong()}ms 猜测=${t.guess.length}字 ${stats(t.stats)}",
                    )
                }
                is FfiFluidEvent.DraftDiscarded ->
                    events.onLog("增量译文作废（已切句） s=${event.sentence} #${event.seq}")
                is FfiFluidEvent.StepChanged ->
                    events.onLog(
                        "增量步长 ${event.from}→${event.to}词 均值=${event.averageMs}ms 频率上限=${event.capPercent}%",
                    )
                is FfiFluidEvent.Failed -> events.onLog("失败 s=${event.sentence} ${event.message}")
            }
        }
    }

    private class Session(private val handle: FluidSessionHandle) : RustFluidSession {
        override fun push(frames: FloatArray) {
            // 转回采集时的 16 位 PCM 字节再过桥：List<Float> 会把每个样本装箱。采集端是 s / 32768，这里正好还原。
            val bytes = ByteArray(frames.size * 2)
            for (i in frames.indices) {
                val v = Math.round(frames[i] * 32768f).coerceIn(-32768, 32767)
                bytes[2 * i] = v.toByte()
                bytes[2 * i + 1] = (v shr 8).toByte()
            }
            handle.pushPcm16(bytes)
        }

        override fun finish(): String {
            val s = handle.finish()
            handle.close()
            return summary(s)
        }
    }

    companion object {
        private fun stats(s: FfiGenerateStats): String =
            "预填=${s.promptTokens}(复用${s.reusedTokens})tok/${s.prefillMs.toLong()}ms " +
                "生成=${s.generatedTokens}tok/${s.decodeMs.toLong()}ms 首字=${s.firstPieceMs?.toLong() ?: -1}ms" +
                if (s.guessChecked > 0u) " 猜中=${s.guessKept}/${s.guessChecked}" else ""

        private fun summary(s: FfiFluidSummary): String =
            "句数=${s.sentences}（停顿${s.cutsPause} 长句${s.cutsLong} 强切${s.cutsForced}） 杂音丢弃=${s.sourcesDropped} " +
                "音频=${s.samples.toLong() / 16000}s 增量=${s.drafts} 作废=${s.draftsDiscarded} 被新版顶掉=${s.draftsSuperseded} " +
                "让路切句=${s.draftsHeld} 绑核=${s.translatorCpus.joinToString(",")}（最多${s.translatorThreads}个线程，" +
                "被系统改过${s.translatorMaskDrift}次） 最低频率上限=${s.cpuCapMin?.let { "${(it * 100).toInt()}%" } ?: "-"}"
    }
}
