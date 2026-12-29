package com.localinterpreter.tablet.live

import android.content.Context
import android.media.projection.MediaProjection
import android.os.SystemClock
import com.localinterpreter.tablet.App
import com.localinterpreter.tablet.asr.AsrEngine
import com.localinterpreter.tablet.asr.SpeakerEngine
import com.localinterpreter.tablet.asr.VadChunk
import com.localinterpreter.tablet.asr.VadSegmenter
import com.localinterpreter.tablet.assistant.CourseAssistant
import com.localinterpreter.tablet.util.AppLog
import com.localinterpreter.tablet.audio.AudioCapture
import com.localinterpreter.tablet.audio.FileAudioCapture
import com.localinterpreter.tablet.audio.MicCapture
import com.localinterpreter.tablet.audio.SystemAudioCapture
import com.localinterpreter.tablet.audio.WavUtil
import com.localinterpreter.tablet.data.Database
import com.localinterpreter.tablet.data.SettingsData
import com.localinterpreter.tablet.llm.LlamaNative
import com.localinterpreter.tablet.llm.Prompts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

enum class LiveSource(val label: String, val id: String) {
    MIC("麦克风", "mic"),
    SYSTEM("系统音频", "system"),
    FILE("音频文件", "file"),
}

data class LiveSegment(
    val id: Long,
    val t0: Double,
    val t1: Double,
    val srcLang: String,
    val src: String,
    val tgt: String,
    val speaker: String? = null,
    val speakerColor: String? = null,
    val lowConfidence: Boolean = false,
    val audioPath: String? = null,
    val corrected: Boolean = false,
    val speakerId: Long? = null,
    val draftTgt: Boolean = false,
    val bookmarked: Boolean = false,
)

data class LiveQuestion(
    val id: Long,
    val dbId: Long? = null,
    val question: String,
    val questionTgt: String,
    val answer: String,
    val answerAlt: String = "",
    val source: String = "",
    val pending: Boolean = true,
)

data class LiveState(
    val running: Boolean = false,
    val starting: Boolean = false,
    val stopping: Boolean = false,
    val paused: Boolean = false,
    val sessionId: Long? = null,
    val courseId: Long? = null,
    val source: LiveSource = LiveSource.MIC,
    val segments: List<LiveSegment> = emptyList(),
    val partialSrc: String = "",
    val partialTgt: String = "",
    val partialDraft: Boolean = false,
    /** 流体模式：[partialTgt] 开头这么多字已经锁定不会再变，后面的尾巴可能还会改（界面显示成浅色）。 */
    val partialStable: Int = 0,
    /** 本场开着流体模式。 */
    val fluid: Boolean = false,
    val summary: String = "",
    val questions: List<LiveQuestion> = emptyList(),
    val status: String = "",
    val error: String? = null,
    val startedAt: Long = 0L,
    val lastLatencyMs: Long = 0L,
    val lastAsrMs: Long = 0L,
    val audioLevel: Float = 0f,
    val speaking: Boolean = false,
    val assistantBusy: Boolean = false,
    val pendingQueue: Int = 0,
)

class LiveController(private val app: App) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(LiveState())
    val state: StateFlow<LiveState> = _state.asStateFlow()
    val asrStatus: StateFlow<String> get() = asr.status

    private data class NoiseProfile(
        val vadThreshold: Float,
        val vadMinSpeech: Float,
        val speechFloor: Float,
        val speechMult: Float,
        val segFloor: Float,
        val segMult: Float,
        val partialFloor: Float,
        val partialMult: Float,
        val hallucinationEnergy: Float,
    )

    private fun noiseProfile(): NoiseProfile = when (app.settings.value.noiseSuppression) {
        SettingsData.NOISE_SENSITIVE -> NoiseProfile(
            vadThreshold = 0.36f, vadMinSpeech = 0.22f,
            speechFloor = 0.0026f, speechMult = 1.6f,
            segFloor = 0.0024f, segMult = 1.4f,
            partialFloor = 0.0028f, partialMult = 1.6f,
            hallucinationEnergy = 0.010f,
        )
        SettingsData.NOISE_STRICT -> NoiseProfile(
            vadThreshold = 0.56f, vadMinSpeech = 0.34f,
            speechFloor = 0.0075f, speechMult = 2.6f,
            segFloor = 0.0068f, segMult = 2.2f,
            partialFloor = 0.0080f, partialMult = 2.5f,
            hallucinationEnergy = 0.022f,
        )
        else -> NoiseProfile(
            vadThreshold = 0.45f, vadMinSpeech = 0.28f,
            speechFloor = 0.0042f, speechMult = 2.0f,
            segFloor = 0.0038f, segMult = 1.6f,
            partialFloor = 0.0045f, partialMult = 1.9f,
            hallucinationEnergy = 0.015f,
        )
    }

    @Volatile private var foregroundGateBroken = false

    /**
     * 有句子在等最终识别/本地翻译时，让后台助教生成（课堂要点、自动问答、校对）原地暂停，把 CPU 留给字幕。
     * 翻译生成本身在 native 层自动占位；这里补上「识别中」和「排队中」两段。10 秒自动过期，不会卡死助教。
     * API 翻译不占本机 CPU，所以只在最终识别期间让路。
     */
    private fun holdAssistantForSubtitles() {
        if (foregroundGateBroken) return
        val cpuBusy = finalPending.get() > 0 ||
            (translateQueue.pending() > 0 && app.settings.value.llmMode == SettingsData.MODE_BUILTIN)
        try {
            LlamaNative.holdForeground(if (cpuBusy) 10_000L else 0L)
        } catch (t: Throwable) {
            // llama-jni 在这台设备上加载失败（只用 API 时不影响上课），之后不再尝试。
            foregroundGateBroken = true
            AppLog.e("Live", "前台优先闸门不可用：${t.javaClass.simpleName}")
        }
    }

    /** 实时音源的采集回调：记账后非阻塞送进处理队列；队列满（处理跟不上）时丢帧并计数，日志里能看到。 */
    private fun offerFrames(channel: Channel<FloatArray>, frames: FloatArray) {
        lastAudioAt = SystemClock.elapsedRealtime()
        capturedSamples.addAndGet(frames.size.toLong())
        if (channel.trySend(frames).isFailure) {
            notFedSamples.addAndGet(frames.size.toLong())
            droppedSamples.addAndGet(frames.size.toLong())
            droppedFrames.incrementAndGet()
        }
    }

    private fun refreshPendingQueue() {
        val total = (finalPending.get() + translateQueue.pending()).coerceAtLeast(0)
        holdAssistantForSubtitles()
        if (_state.value.pendingQueue != total) {
            _state.update { if (it.pendingQueue == total) it else it.copy(pendingQueue = total) }
        }
    }

    private val asr = AsrEngine()
    private val speakerEngine = SpeakerEngine()
    @Volatile private var vad: VadSegmenter? = null
    @Volatile private var capture: AudioCapture? = null
    @Volatile private var routeMonitor: com.localinterpreter.tablet.audio.AudioRouteMonitor? = null
    @Volatile private var sessionJob: Job? = null
    @Volatile private var startJob: Job? = null
    @Volatile private var audioChannel: Channel<FloatArray>? = null

    private val finalChannel = Channel<PendingFinal>(Channel.UNLIMITED)
    /** 实时翻译排队：正在翻 1 句 + 最多等 1 句，多出来的合并或留到空闲时补译（见 TranslateQueue）。 */
    private val translateQueue = TranslateQueue<TranslateJob>(
        textOf = { it.text },
        merge = { older, newer -> mergeTranslateJobs(older, newer) },
    )
    /** 有新翻译任务时叫醒翻译协程。 */
    private val translateSignal = Channel<Unit>(Channel.CONFLATED)
    private val questionChannel = Channel<QuestionJob>(Channel.UNLIMITED)
    private val diarizeChannel = Channel<DiarizeJob>(Channel.UNLIMITED)
    private val draftChannel = Channel<DraftJob>(Channel.CONFLATED)
    private var workersStarted = false
    private val finalPending = AtomicInteger(0)
    /** 本场翻译队列计数：跳过（留到补译）的句数、合并次数、补译完成句数、补译被实时句打断次数。 */
    private val translateSkipped = AtomicInteger(0)
    private val translateMerged = AtomicInteger(0)
    private val backfillDone = AtomicInteger(0)
    private val backfillInterrupted = AtomicInteger(0)
    /** 翻译落后时暂停实时预览和草稿（把 CPU 留给翻译），队列清空后恢复。 */
    @Volatile private var previewPausedForLag = false
    private var lagPausedAt = 0L
    private val lagLock = Any()
    /** 最近一次 VAD 判定有人说话的时刻（elapsedRealtime）：补译要等安静下来再做。 */
    @Volatile private var lastVoiceAt = 0L
    /** 设备温控快照（会话开始时取一次，之后每 10 秒状态行刷新），见 DeviceThermal。 */
    @Volatile private var thermalText = ""
    private val nextTempId = java.util.concurrent.atomic.AtomicLong(-1L)
    private val analysisMutex = Mutex()
    private val speakerMutex = Mutex()
    /** 串行化「开始 / 恢复」的状态占位，避免恢复课次和用户点开始时互相覆盖。 */
    private val sessionStartLock = Any()

    @Volatile private var segmentIndex = 0
    @Volatile private var draftGeneration = 0
    private val backgroundTasks = AtomicInteger(0)
    /** 只有草稿在翻译时才为 true：正式译文到达时只该取消草稿，不能打断校正和答案翻译。 */
    private val draftInFlight = AtomicInteger(0)
    @Volatile private var translationEpoch = 0
    @Volatile private var finalTranslating = false
    @Volatile private var stopping = false
    @Volatile private var startToken = 0
    @Volatile private var partialInFlight = false
    @Volatile private var bufferEpoch = 0
    @Volatile private var draftSuppressed = false
    @Volatile private var lastAudioAt = 0L
    /** 测速开关：只在「设置 → 诊断」打开或启动参数带 lat=1 时打印 Lat 行，平时不增加开销。 */
    @Volatile private var latProbe = false
    @Volatile private var emptyFinals = 0
    @Volatile private var silenceWarned = false
    @Volatile private var lastPartialAt = 0L
    @Volatile private var lastDraftAt = 0L
    @Volatile private var lastSummaryAt = 0L
    @Volatile private var summaryIndex = 0
    @Volatile private var lastPartialText = ""
    /** 本场采集回调送来的 16k 样本数；没送进 VAD 的（队列满丢掉的 + 暂停期间的）；其中丢掉的帧数和样本数。用来算积压和丢帧。 */
    private val capturedSamples = java.util.concurrent.atomic.AtomicLong(0)
    private val notFedSamples = java.util.concurrent.atomic.AtomicLong(0)
    private val droppedSamples = java.util.concurrent.atomic.AtomicLong(0)
    private val droppedFrames = java.util.concurrent.atomic.AtomicLong(0)
    /** 已送进 VAD 的样本数（含没凑满一个窗口的部分），由音频线程更新。 */
    @Volatile private var fedSamples = 0L
    /** 正在跑的自动校对数，最终识别日志里用来看谁在抢 CPU。 */
    private val correctInFlight = AtomicInteger(0)
    @Volatile private var correctSkipLogged = false
    /** 上一条上屏的原文：下一段带了上文音频时，用它把重复识别出来的词去掉。只在识别协程里读写。 */
    private var lastFinalSrc = ""
    /** 调试用的模拟麦克风场次：不调助教（课堂要点/自动问答/课后总结），结束后删掉这个课次。 */
    @Volatile private var simulatedSession = false
    private val debugBuild: Boolean by lazy {
        app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    }
    /**
     * 流体模式开关（x-asr 流式原文 + Hy-MT2 增量译文，句末仍用 SenseVoice + 整句重译替换）。
     * 调试包默认开，正式包默认关；都记住上次的选择（存在 debug 偏好里，名字是原型时留下的）。下一场同传开始时读取，
     * 还要流式识别模型和内置翻译模型都在才真的开（见 [fluidUsable]）。
     */
    val fluidMode = MutableStateFlow(false)
    private val debugPrefs by lazy { app.getSharedPreferences("debug", android.content.Context.MODE_PRIVATE) }
    /** 只在调试包里可调：流式识别（x-asr）用几个线程，默认 [FLUID_ASR_THREADS]。不保存；换了之后下一场同传开始时重新加载模型。 */
    val fluidAsrThreads = MutableStateFlow(FLUID_ASR_THREADS)
    /**
     * 只在调试包里可调（正式包用默认值）：流体模式第二版的改进（快切句时不发新的增量翻译、翻译变慢时放慢步长）。
     * 关掉就是第一版的行为，用来对比；默认开。「带前文」另有开关 [fluidContext]。
     */
    val fluidTune = MutableStateFlow(true)
    /**
     * 只在调试包里可调（正式包用默认值）：强切/长句切分后的下一段带上一段半句原文当背景信息。实测（2026-12-10）弊大于利，默认关：
     * 背景让整句重译用不上模型缓存（预填多 0.6 秒），草稿和整句译文差得更多，1.8B 模型还会把背景也翻出来。
     */
    val fluidContext = MutableStateFlow(false)
    /**
     * 只在调试包里可调（正式包用默认值）：流体模式整条流程走 Rust 核心（见 [RustFluid]）。默认开、记住上次的选择；关掉就是 App 自己的 Kotlin
     * 流程，用来对比（--ez li_fluid_rust false 或设置页开关）。下一场同传生效；打开时就在后台加载 Rust 那边的模型。
     * 2026-12-10 平板实测两边速度一样（sim_norm.wav 48 句，说出→译文中位 1012 对 1029ms）。
     */
    val fluidRust = MutableStateFlow(true)
    private val rustLoadLock = Any()
    /** Rust 核心的模型加载过（关开关时才需要释放；没加载过就不碰 Rust 核心）。只在 [rustLoadLock] 里读写。 */
    private var rustLoaded = false
    /** 本场流体模式的流式识别；null = 没开。 */
    @Volatile private var fluid: FluidSession? = null
    /** 流式识别模型：打开开关时就在后台加载（约 4 秒），跨场次复用；关掉开关且不在同传时释放。 */
    private var fluidRecognizer: com.k2fsa.sherpa.onnx.OnlineRecognizer? = null
    private var fluidRecognizerThreads = 0
    private val fluidModelLock = Any()

    /**
     * 这场能不能开流体模式：开关开着、流式识别模型在（App 里下载的，或调试时 adb push 的）、
     * 用的是内置翻译、识别和翻译模型都下载好了（Rust 核心和 App 自己的流程都要直接加载它们）。
     */
    private fun fluidUsable(): Boolean {
        if (!fluidMode.value) return false
        val s = app.settings.value
        if (s.llmMode != SettingsData.MODE_BUILTIN) return false
        val variant = app.llm.debugVariant ?: s.modelVariant
        return app.models.streamingAsrReady() && app.models.asrReady() && app.models.translatorReady(variant)
    }

    /** 删除流式识别模型前调用：不在同传时释放 App 这边加载的那份（Rust 核心那份下一场换配置时自己重载）。 */
    fun releaseFluidModel() {
        synchronized(fluidModelLock) {
            if (fluid == null) {
                fluidRecognizer?.release()
                fluidRecognizer = null
            }
        }
    }

    private fun fluidModel(): com.k2fsa.sherpa.onnx.OnlineRecognizer? = synchronized(fluidModelLock) {
        val threads = fluidAsrThreads.value
        // 线程数换了就重新加载（只在开场时调用，这时没有流式识别在用旧模型）。
        if (fluidRecognizer != null && fluidRecognizerThreads != threads && fluid == null) {
            fluidRecognizer?.release()
            fluidRecognizer = null
        }
        fluidRecognizer ?: FluidAsr.loadRecognizer(app.models.streamingAsrDir(), threads)
            .also {
                fluidRecognizer = it
                fluidRecognizerThreads = threads
            }
    }

    init {
        fluidMode.value = debugPrefs.getBoolean(PREF_FLUID, debugBuild)
        if (debugBuild) {
            fluidRust.value = debugPrefs.getBoolean(PREF_FLUID_RUST, true)
            scope.launch(Dispatchers.IO) {
                fluidRust.collect { on ->
                    debugPrefs.edit().putBoolean(PREF_FLUID_RUST, on).apply()
                    if (on && fluidUsable()) rustEngine()
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            fluidMode.collect { on ->
                debugPrefs.edit().putBoolean(PREF_FLUID, on).apply()
                // 打开时（含 App 启动时本来就开着）在后台先把模型加载好，开场不用等；模型不全就什么都不做。
                // 走 Rust 核心时 App 自己的流式识别模型用不上，开场时也会被释放，这里就不预加载了。
                if (on && !fluidUsable()) {
                    AppLog.d("Fluid", "流体模式开着，但流式识别/识别/内置翻译模型不全或用的是 API 翻译，先不加载")
                } else if (on && fluidRust.value && RustFluid.engine != null) {
                    rustEngine()
                } else if (on) {
                    fluidModel()
                } else {
                    releaseFluidModel()
                    releaseRustEngine()
                }
            }
        }
    }

    /** 一场同传里流体模式的状态。[latest]/[signal] 跨线程，其余只在流式识别线程里读写。 */
    private inner class FluidSession(val sessionId: Long, val tune: Boolean, val useContext: Boolean) {
        lateinit var asr: FluidAsr
        /** 强切/长句切分后的下一段要带的上一段原文（先用流式原文，最终识别出来后换成 SenseVoice 的结果）。 */
        @Volatile var context: FluidContext? = null
        /** 马上要切句（停顿正在形成、快到 8 秒强切）：先不发新的增量翻译。null = 不会马上切。 */
        @Volatile var cutSoon: String? = null
        val pacer = FluidPacer(base = FLUID_STEP_WORDS)
        /** 现在每多出几个词交一次增量翻译。 */
        fun step(): Int = if (tune) pacer.step else FLUID_STEP_WORDS
        val signal = Channel<Unit>(Channel.CONFLATED)
        @Volatile var latest: FluidJob? = null
        var loop: kotlinx.coroutines.Job? = null
        var shownEpoch = -1
        var triggeredWords = 0
        var loggedWords = 0
        var seq = 0
        /** 最近一次切句的位置（绝对样本号）：切点只往后挪。 */
        var rebasedAt = 0L
    }
    private data class FluidContext(val epoch: Int, val provisionalId: Long?, val text: String)
    private class FluidJob(
        val epoch: Int,
        val seq: Int,
        val text: String,
        val words: Int,
        /** 这段原文里最后一个词在音频里的位置（绝对样本号），用来算「说出→译文上屏」。 */
        val lastWordAt: Long,
        val createdAt: Long,
    )
    /** 预览识别的成功/跳过次数（每 10 秒状态行打印后清零）和各原因上次计数/写日志的时刻。 */
    private val previewStats = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val previewSkipLoggedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var lastPreviewCostMs = 0L
    private val askedQuestions = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val speakers = java.util.concurrent.CopyOnWriteArrayList<LiveSpeaker>()
    @Volatile private var glossaryText = ""
    @Volatile private var courseId: Long? = null
    @Volatile private var sourceLangPref = "auto"
    @Volatile private var targetLangPref = "auto"

    private data class LiveSpeaker(val id: Long, val label: String, val color: String, val embedding: FloatArray)
    private data class DiarizeJob(val sessionId: Long, val segmentId: Long, val samples: FloatArray)
    private data class PendingFinal(
        val sessionId: Long,
        val samples: FloatArray,
        val t0: Double,
        val t1: Double,
        val endedAtMs: Long,
        val fallbackText: String,
        val sourceLang: String,
        val targetLang: String,
        val glossary: String,
        val courseId: Long?,
        val provisionalId: Long? = null,
        /** 测速用：分句结束时的挂钟毫秒；0 表示不测。 */
        val vadEndWallMs: Long = 0L,
        /** 为什么在这里切句：停顿 / 长句切分 / 强制切分 / 各类兜底。 */
        val reason: String = "停顿",
        /** 估算的这段话最后一个样本被采集到的时刻（elapsedRealtime），用来算「说完→原文/译文上屏」。 */
        val audioEndAt: Long = 0L,
        /**
         * [samples] 开头有多少样本是上一段（长句切分切下的那段）的结尾，只给识别当上下文用；
         * 识别结果里属于这部分的词会和上一句的结尾对齐后去掉。
         */
        val contextSamples: Int = 0,
    )
    private data class TranslateJob(
        val sessionId: Long,
        val segmentId: Long,
        val text: String,
        val srcLang: String,
        val finalizedAt: Long,
        val targetLang: String,
        val glossary: String,
        val courseId: Long?,
        /** 入队时的翻译配置；排队期间用户切换内置/API 不应影响已经排队的句子。 */
        val settings: SettingsData,
        val vadEndWallMs: Long = 0L,
        val asrDoneWallMs: Long = 0L,
        /** 同 [PendingFinal.audioEndAt]。 */
        val audioEndAt: Long = 0L,
        /** 合并翻译时排在前面的句子：译文写在本句 [segmentId] 下，它们显示「与下句合并翻译」。 */
        val mergedIds: List<Long> = emptyList(),
    )
    private data class QuestionJob(
        val localId: Long,
        val sessionId: Long,
        val segmentId: Long?,
        val question: String,
        val questionTgt: String,
        val manual: Boolean,
        val courseId: Long?,
    )
    private data class DraftJob(val text: String, val srcLang: String, val generation: Int)

    fun start(
        context: Context,
        source: LiveSource,
        courseId: Long?,
        projection: MediaProjection? = null,
        fileUri: android.net.Uri? = null,
        /** 仅调试包：用这个 WAV 代替麦克风（见 DevBench.startSimulatedLive）。本场不调助教，结束后删掉课次。 */
        simulatedMic: File? = null,
    ) {
        synchronized(sessionStartLock) {
            if (_state.value.running || _state.value.starting) return
            _state.value = LiveState(starting = true, source = source, courseId = courseId)
        }
        if (!app.models.asrReady()) {
            _state.value = LiveState(
                starting = false,
                source = source,
                error = "识别模型未下载。请到「设置 → 模型管理」下载 SenseVoice。",
            )
            return
        }
        startWorkers()
        val settings = app.settings.value
        simulatedSession = simulatedMic != null
        latProbe = settings.latencyProbe
        this.courseId = courseId
        sourceLangPref = settings.sourceLang
        targetLangPref = settings.targetLang
        glossaryText = ""
        AppLog.d(
            "Live",
            "开始同传 source=$source course=${courseId ?: "-"} src=${settings.sourceLang} tgt=${settings.targetLang} " +
                "mode=${settings.llmMode}/${settings.modelVariant}${app.llm.debugVariant?.let { "→调试临时用$it" } ?: ""} asrThreads=${settings.asrThreads} llmThreads=${settings.llmThreads} " +
                "pause=${settings.pauseMs} noise=${settings.noiseSuppression} ctx=${settings.translationContext} " +
                "draft=${settings.draftTranslate} diar=${settings.diarization} " +
                "correct=${settings.autoCorrect} assistant=${settings.assistantEnabled}/${settings.analysisMode} " +
                "autoQ=${settings.autoQuestion} autoTerms=${settings.autoTerms} keepAudio=${settings.keepAudio} " +
                "gpu=${settings.useGpu} calibratedFloor=${"%.4f".format(settings.calibratedNoiseFloor)} " +
                "latProbe=${settings.latencyProbe} " +
                "sense=${app.models.senseVoiceModel().length() / 1_048_576}MB " +
                DeviceThermal.snapshot(app).also { thermalText = it },
        )
        // 上一场没补完的译文留给课后「补译」（数据库里译文是空的，恢复/打开课次时能补）。
        val oldBackfill = translateQueue.removeBackfill { true }
        if (oldBackfill.isNotEmpty()) {
            AppLog.d("Live", "上一场还有${oldBackfill.size}句没补译，留给课后「补译」")
        }
        translateSkipped.set(0)
        translateMerged.set(0)
        backfillDone.set(0)
        backfillInterrupted.set(0)
        lastVoiceAt = 0L
        maybeResumePreview(force = true)
        speakers.clear()
        segmentIndex = 0
        lastPartialAt = 0
        lastDraftAt = 0
        lastSummaryAt = 0
        summaryIndex = 0
        lastPartialText = ""
        askedQuestions.clear()
        draftGeneration++
        translationEpoch++
        partialInFlight = false
        bufferEpoch = 0
        draftSuppressed = false
        emptyFinals = 0
        silenceWarned = false
        capturedSamples.set(0)
        notFedSamples.set(0)
        droppedSamples.set(0)
        droppedFrames.set(0)
        fedSamples = 0L
        correctSkipLogged = false
        lastFinalSrc = ""
        previewStats.clear()
        previewSkipLoggedAt.clear()
        lastPreviewCostMs = 0L
        lastAudioAt = SystemClock.elapsedRealtime()
        // 新会话开始：中止上一场可能还在跑的翻译/助教生成，避免占用模型锁和 CPU。
        app.llm.cancelTranslation()
        app.llm.cancelAssistant()

        val token = ++startToken
        startJob = scope.launch {
            var sessionId: Long? = null
            var localSegmenter: VadSegmenter? = null
            var localChannel: Channel<FloatArray>? = null
            var localCap: AudioCapture? = null
            try {
                val (sessionCourse, loadedGlossary) = withContext(Dispatchers.IO) {
                    val validCourse = courseId?.takeIf {
                        runCatching { app.db.getCourse(it) != null }.getOrDefault(false)
                    }
                    val gloss = if (validCourse != null) {
                        runCatching { app.db.glossaryPrompt(validCourse) }.getOrDefault("")
                    } else ""
                    validCourse to gloss
                }
                this@LiveController.courseId = sessionCourse
                glossaryText = loadedGlossary
                val ok = asr.ensureLoaded(sourceLangPref)
                if (!ok) {
                    _state.update { it.copy(starting = false, error = asr.status.value) }
                    return@launch
                }
                sessionId = withContext(Dispatchers.IO) {
                    app.db.createSession(sessionCourse, source.id, sourceLangPref, targetLangPref)
                }
                val np = noiseProfile()
                val segmenter = if (source == LiveSource.MIC) {
                    VadSegmenter(settings.pauseMs, threshold = np.vadThreshold, minSpeech = np.vadMinSpeech)
                } else {
                    VadSegmenter(settings.pauseMs, threshold = 0.38f, minSpeech = 0.24f)
                }
                localSegmenter = segmenter
                vad = segmenter
                val channel = Channel<FloatArray>(
                    if (source == LiveSource.FILE) 256 else Channel.BUFFERED
                )
                localChannel = channel
                audioChannel = channel
                val cap = when (source) {
                    LiveSource.MIC -> if (simulatedMic != null) {
                        com.localinterpreter.tablet.audio.SimulatedMicCapture(
                            simulatedMic,
                            { frames -> offerFrames(channel, frames) },
                            { message -> AppLog.e("Bench", message) },
                        )
                    } else MicCapture(
                        context,
                        { frames -> offerFrames(channel, frames) },
                        { message ->
                            scope.launch {
                                if (token != startToken) return@launch
                                _state.update { it.copy(error = message) }
                                if (_state.value.running) stop()
                            }
                        },
                    )
                    LiveSource.SYSTEM -> {
                        val p = projection ?: throw RuntimeException("没有屏幕录制授权")
                        SystemAudioCapture(
                            context, p,
                            { frames -> offerFrames(channel, frames) },
                            {
                                scope.launch {
                                    if (token != startToken) return@launch
                                    if (_state.value.running) {
                                        _state.update { it.copy(error = "系统音频已停止（录屏授权被结束），本次记录已保存") }
                                        stop()
                                    }
                                }
                            },
                            { message ->
                                scope.launch {
                                    if (token != startToken) return@launch
                                    _state.update { it.copy(error = message) }
                                    if (_state.value.running) stop()
                                }
                            },
                        )
                    }
                    LiveSource.FILE -> {
                        val u = fileUri ?: throw RuntimeException("没有选择音频文件")
                        FileAudioCapture(
                            context, u,
                            { frames ->
                                lastAudioAt = SystemClock.elapsedRealtime()
                                // 全速喂入时用待识别队列做反压，避免长音频把内存堆满。
                                var guard = 0
                                while (_state.value.running && !_state.value.stopping &&
                                    finalPending.get() > 6 && guard < 600
                                ) {
                                    try {
                                        Thread.sleep(50)
                                    } catch (_: InterruptedException) {
                                        break
                                    }
                                    guard++
                                }
                                var sent = channel.trySend(frames)
                                // 真正的阻塞反压：文件线程宁可等 VAD 消费，也绝不丢音频帧。
                                while (sent.isFailure && !sent.isClosed &&
                                    _state.value.running && !_state.value.stopping
                                ) {
                                    try {
                                        Thread.sleep(10)
                                    } catch (_: InterruptedException) {
                                        break
                                    }
                                    sent = channel.trySend(frames)
                                }
                            },
                            {
                                scope.launch {
                                    _state.update {
                                        if (it.sessionId == sessionId && !it.stopping)
                                            it.copy(status = "转写完成，正在生成译文…") else it
                                    }
                                    // 文件读完不代表处理完：等识别和翻译队列排空再结束课次。
                                    val deadline = SystemClock.elapsedRealtime() + 30L * 60_000
                                    while (token == startToken && _state.value.running &&
                                        !_state.value.stopping &&
                                        (finalPending.get() > 0 || translateQueue.pending() > 0) &&
                                        SystemClock.elapsedRealtime() < deadline
                                    ) {
                                        delay(200)
                                    }
                                    if (token == startToken && _state.value.running) stop()
                                }
                            },
                            { message ->
                                scope.launch {
                                    if (token != startToken) return@launch
                                    _state.update { it.copy(error = message) }
                                    if (_state.value.running) stop()
                                }
                            },
                        )
                    }
                }
                localCap = cap
                capture = cap
                cap.start()
                if (source == LiveSource.MIC && simulatedMic == null) {
                    // 蓝牙/有线麦克风切换后，AudioRecord 不会自动跟着换设备：重建采集，避免静音继续录。
                    routeMonitor?.stop()
                    routeMonitor = com.localinterpreter.tablet.audio.AudioRouteMonitor(context) { reason ->
                        scope.launch { restartMicCapture(reason) }
                    }.also { it.start() }
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (stopping || token != startToken) throw kotlinx.coroutines.CancellationException("start cancelled")
                _state.value = LiveState(
                    running = true,
                    starting = false,
                    sessionId = sessionId,
                    courseId = sessionCourse,
                    source = source,
                    startedAt = System.currentTimeMillis(),
                    status = when (source) {
                        LiveSource.MIC -> "正在听麦克风"
                        LiveSource.SYSTEM -> "正在听系统声音"
                        LiveSource.FILE -> "正在全速转写音频文件"
                    },
                )
                // 启动过程中用户点了「结束」：把刚发布的状态收回，交给 catch 做资源/课次清理。
                if (stopping || token != startToken) {
                    _state.update {
                        if (it.sessionId == sessionId) it.copy(running = false, starting = false, status = "已结束") else it
                    }
                    throw kotlinx.coroutines.CancellationException("start cancelled")
                }
                if (rustFluidPlanned(source)) {
                    // 这场流体模式走 Rust 核心，翻译模型由 Rust 自己加载。App 这份不预热、已加载的卸掉，
                    // 免得两份 Hy-MT2 同时占内存（2026-12-10 实测总 PSS 4.5GB）；之后的普通同传用到时会重新加载。
                    app.llm.unloadTranslator()
                } else {
                    app.llm.warmUpTranslator()
                }
                sessionJob = scope.launch {
                    try {
                        processAudio(
                            sessionId, segmenter, channel,
                            sourceLangPref, targetLangPref, glossaryText, sessionCourse,
                            wallClockSource = source != LiveSource.FILE,
                            fileMode = source == LiveSource.FILE,
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        AppLog.e("Live", "音频处理线程异常", t)
                        _state.update {
                            if (it.sessionId == sessionId) {
                                it.copy(error = "音频处理异常：${t.message?.take(100) ?: "未知错误"}")
                            } else it
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                AppLog.d("Live", "启动已取消")
                runCatching { routeMonitor?.stop() }
                routeMonitor = null
                runCatching { localCap?.stop() }
                if (capture === localCap) capture = null
                if (audioChannel === localChannel) {
                    runCatching { localChannel?.close() }
                    audioChannel = null
                }
                if (vad === localSegmenter) {
                    runCatching { localSegmenter?.release() }
                    vad = null
                }
                if (sessionId != null) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        app.repo.deleteSession(sessionId, force = true)
                    }
                }
                if (token == startToken) {
                    _state.update { if (it.starting) it.copy(starting = false, status = "已结束") else it }
                }
            } catch (e: Throwable) {
                AppLog.e("Live", "启动失败", e)
                runCatching { localCap?.stop() }
                if (capture === localCap) capture = null
                if (audioChannel === localChannel) {
                    runCatching { localChannel?.close() }
                    audioChannel = null
                }
                if (vad === localSegmenter) {
                    runCatching { localSegmenter?.release() }
                    vad = null
                }
                if (sessionId != null) {
                    withContext(Dispatchers.IO) { app.repo.deleteSession(sessionId, force = true) }
                }
                if (token == startToken) {
                    _state.update { it.copy(starting = false, error = e.message ?: "启动失败") }
                }
            }
        }
    }

    private class FloatBuf(capacity: Int) {
        var data = FloatArray(capacity)
        var size = 0
        var maxSize = capacity

        fun append(src: FloatArray, len: Int) {
            if (size + len > data.size) {
                var cap = data.size
                while (cap < size + len) cap *= 2
                data = data.copyOf(cap)
            }
            System.arraycopy(src, 0, data, size, len)
            size += len
            if (size > maxSize) {
                val drop = size - maxSize
                System.arraycopy(data, drop, data, 0, size - drop)
                size -= drop
            }
        }

        /** 无人说话时仅保留极短的前导滚动缓冲，防止环境杂音长期累积被误送去识别。 */
        fun trimToTail(keep: Int) {
            if (size > keep) {
                val drop = size - keep
                System.arraycopy(data, drop, data, 0, keep)
                size = keep
            }
        }

        fun toFloatArray(): FloatArray = data.copyOf(size)
        fun clear() { size = 0 }
        fun subListFrom(from: Int): FloatArray = data.copyOfRange(from, size)
    }

    /** 固定容量的音频环形缓冲，按绝对样本号（从本场第一个送进 VAD 的样本算起）取片段。 */
    private class AudioRing(private val capacity: Int) {
        private val data = FloatArray(capacity)
        var total = 0L
            private set

        fun append(src: FloatArray, len: Int) {
            var copied = 0
            while (copied < len) {
                val pos = ((total + copied) % capacity).toInt()
                val n = minOf(len - copied, capacity - pos)
                System.arraycopy(src, copied, data, pos, n)
                copied += n
            }
            total += len
        }

        /** 取 [from, to) 这段样本；超出缓冲（太早或还没到）的部分自动截掉。 */
        fun copy(from: Long, to: Long): FloatArray {
            val start = maxOf(from, total - capacity, 0L)
            val end = minOf(to, total)
            if (end <= start) return FloatArray(0)
            val n = (end - start).toInt()
            val out = FloatArray(n)
            val pos = (start % capacity).toInt()
            val first = minOf(n, capacity - pos)
            System.arraycopy(data, pos, out, 0, first)
            if (first < n) System.arraycopy(data, 0, out, first, n - first)
            return out
        }
    }

    private suspend fun processAudio(
        sessionId: Long,
        segmenter: VadSegmenter,
        channel: Channel<FloatArray>,
        sessionSourceLang: String,
        sessionTargetLang: String,
        sessionGlossary: String,
        sessionCourse: Long?,
        wallClockSource: Boolean,
        fileMode: Boolean,
    ) {
        val window = segmenter.windowSize
        val chunk = FloatArray(window)
        var filled = 0
        var windowCount = 0L
        val current = FloatBuf(16000 * 14)
        val preRollSamples = 16000 / 2 // 0.5 秒前导缓冲，保证开口首字不丢失
        // 和送进 VAD 完全相同的最近 20 秒音频，按绝对样本号（= 已送进 VAD 的样本数）取片段。
        // 长句切分、预览和兜底提交都从这里取音频，和 sherpa VAD 吐出的段是同一套坐标，便于去重。
        val ring = AudioRing(16000 * 20)
        // 每个 VAD 窗口（512 样本 = 32ms）的电平，按绝对窗口号循环存放，长句切分时用来找停顿。
        val levels = FloatArray(LEVEL_HISTORY)
        // 已经送去最终识别的音频末尾（绝对样本号）。sherpa 之后吐出的段只取这之后的部分，避免同一段话识别两遍。
        var committedUpTo = 0L
        // 本句起点（绝对样本号）：VAD 从「没人说话」变成「在说话」时取当前位置往前 0.5 秒（sherpa 判定说话
        // 要先听到 minSpeech≈0.3 秒人声，段起点也比判定时刻早约 0.4 秒）；-1 = 当前不在说话。
        var uttStart = -1L
        var wasSpeech = false
        var wasPaused = false
        var lastSafetyAt = 0L
        var pausedAtWall = 0L
        var pausedTotalMs = 0L
        var quietWindows = 0L
        var droppedLogged = 0L
        // 自适应底噪基线（EMA）：若用户做过 2 秒环境测噪校准，直接以实测值作为初始基线，第 0 秒即精准抑噪。
        val calibrated = app.settings.value.calibratedNoiseFloor
        var noiseFloor = if (!fileMode && calibrated in 0.0005f..0.03f) calibrated else 0.002f
        var speechWindowsInBuf = 0
        var nonSpeechRun = 0
        var lastPartialFed = 0L
        // 跨 drainSegments 保留 <0.4s 的短片段，等待下一句合并；静音超过 2s 或暂停/结束时自动刷出。
        var carry: FloatArray? = null
        var carryStart = 0L
        var carrySinceMs = 0L
        // 上一次长句切分的切点：紧接着它的下一段送识别时，前面带上 0.6 秒上文，切口处的词才认得出来。
        var splitCutAt = -1L
        bufferEpoch++
        // 流体模式。流式识别和增量翻译都挂在这场上，场次结束时在 finally 里释放。
        // 默认整条走 Rust 核心（调试包可用 --ez li_fluid_rust false 关）；包里没带 Rust 核心或加载失败就退回 App 自己那套。
        val fluidOn = !fileMode && fluidUsable()
        val rustLive = if (fluidOn && fluidRust.value) {
            startRustFluid(sessionId, calibrated.takeIf { it in 0.0005f..0.03f }) { pausedTotalMs / 1000.0 }
        } else null
        val fluidSession = if (rustLive == null && fluidOn) startFluid(sessionId) else null

        fun fed(): Long = windowCount * window

        fun timeOffset(): Double = if (wallClockSource) pausedTotalMs / 1000.0 else 0.0

        /** 采集到了、还没送进 VAD 的音频（毫秒）。文件转写是全速喂入，没有积压的概念。 */
        fun backlogMs(): Long = if (fileMode) 0L
        else (capturedSamples.get() - notFedSamples.get() - fedSamples).coerceAtLeast(0L) / 16

        /** 从 [endSample] 那个样本被采集到现在，又进来了多少样本（含积压）：用来算「说完→切句」。 */
        fun samplesSince(endSample: Long): Long {
            val newest = if (fileMode) fedSamples else capturedSamples.get() - notFedSamples.get()
            return (newest - endSample).coerceAtLeast(0L)
        }

        fun levelAt(windowIndex: Long): Float =
            if (windowIndex < 0) 0f else levels[(windowIndex % LEVEL_HISTORY).toInt()]

        /**
         * 流体模式：是不是马上要切句了（切了以后正在算的增量翻译要作废）？返回原因，不会马上切返回 null。
         * - 本句长度加上一次增量翻译的时间会过 8 秒强切线；
         * - 电平已经连续低了几个窗口：VAD 400ms 停顿切句、长句切分 128~192ms 停顿切都快到了
         *   （VAD 的「在说话」要等停顿够长、这句切出来才变 false，不能拿它判断）。
         * 「安静」的算法和长句切分一样：低于最近 2 秒说话音量中位数的 35%，或接近底噪。
         */
        fun fluidCutSoon(fs: FluidSession): String? {
            if (uttStart < 0) return null
            val pieceStart = max(uttStart, committedUpTo)
            val len = fed() - pieceStart
            if (len + fs.pacer.expectedMs * 16 >= SPLIT_HARD_SAMPLES) return "快到强切"
            val last = windowCount - 1
            val firstWindow = pieceStart / window + 1
            if (last - firstWindow < 15) return null
            val recent = (max(last - 62, firstWindow)..last).map { levelAt(it) }.sorted()
            val quiet = max(recent[recent.size / 2] * 0.35f, noiseFloor * 1.3f)
            var run = 0
            while (run < 20 && last - run >= firstWindow && levelAt(last - run) < quiet) run++
            val need = when {
                len >= SPLIT_RELAX_SAMPLES -> PAUSE_RELAXED_WINDOWS - 1
                len >= SPLIT_SOFT_SAMPLES -> PAUSE_MIN_WINDOWS - 2
                else -> FLUID_HOLD_QUIET_WINDOWS
            }
            return if (run >= max(2, need)) "停顿" else null
        }

        fun clearCurrent() {
            current.clear()
            speechWindowsInBuf = 0
            nonSpeechRun = 0
            lastPartialFed = 0L
            bufferEpoch++
        }

        /** 切句后 current 只留切点之后的音频（说话还在继续），预览从新的一句重新开始。 */
        fun rebaseCurrent(keepSamples: Int) {
            current.trimToTail(keepSamples.coerceAtLeast(0))
            speechWindowsInBuf = 0
            nonSpeechRun = 0
            lastPartialFed = 0L
            bufferEpoch++
        }

        /**
         * 把一段音频送去最终识别。有预览文字时先把预览提升成正式字幕行，最终识别完成后再原地替换，
         * 这样慢设备上不必等最终识别才看到文字。[reason] 写进日志：停顿 / 长句切分 / 强制切分 / 各类兜底。
         */
        fun enqueueFinal(startSample: Long, samples: FloatArray, fallback: String, reason: String, extra: String = ""): Boolean {
            val t0 = startSample / 16000.0 + timeOffset()
            val t1 = t0 + samples.size / 16000.0
            val endSample = startSample + samples.size
            // 紧跟在长句切分后面的一段：切口两边的词各只剩半截上下文（实测 both sides 被认成 both. / S better），
            // 前面接上上一段最后 0.6 秒一起识别，识别完再把重复的词对齐去掉。
            var context = FloatArray(0)
            if (splitCutAt > 0L && startSample == splitCutAt && samples.isNotEmpty()) {
                context = ring.copy(splitCutAt - SPLIT_CONTEXT_SAMPLES, splitCutAt)
            }
            splitCutAt = -1L
            val provisionalId = if (fallback.isNotBlank()) {
                val pid = nextTempId.decrementAndGet()
                _state.update { st ->
                    if (st.sessionId != sessionId) st
                    else {
                        val samePartial = st.partialSrc == fallback
                        // 把已经算好的草稿译文一起带进正式行，先给用户一个译稿，最终译文到达后替换。
                        val draftTgt = if (samePartial) st.partialTgt else ""
                        st.copy(
                            segments = st.segments + LiveSegment(
                                id = pid, t0 = t0, t1 = t1, srcLang = "", src = fallback,
                                tgt = draftTgt, draftTgt = draftTgt.isNotBlank(),
                            ),
                            partialSrc = if (samePartial) "" else st.partialSrc,
                            partialTgt = if (samePartial) "" else st.partialTgt,
                            partialDraft = if (samePartial) false else st.partialDraft,
                            partialStable = if (samePartial) 0 else st.partialStable,
                        )
                    }
                }
                pid
            } else null
            // 流体模式：切走的这段之后重新开始流式识别，屏幕上的流式原文只剩还没切走的话。放在上面把流式
            // 原文/译文挪进临时行之后，免得流式线程先把它们清掉。
            if (fluidSession != null && endSample > fluidSession.rebasedAt) {
                fluidSession.rebasedAt = endSample
                val epoch = fluidSession.asr.rebase(endSample, ring.copy(endSample, fed()))
                // 话还没说完就切（长句切分/强制切分）：下一段从半句开始，增量翻译带上这一段原文当背景。
                val split = reason == "长句切分" || reason == "强制切分"
                fluidSession.context = if (fluidSession.useContext && split && fallback.isNotBlank()) {
                    FluidContext(epoch, provisionalId, fluidContextText(fallback))
                } else null
            }
            finalPending.incrementAndGet()
            refreshPendingQueue()
            AppLog.d(
                "Live",
                "分句[$reason] start=${"%.2f".format(t0)}s len=${"%.2f".format(samples.size / 16000.0)}s " +
                    "说完→切句=${samplesSince(endSample) / 16}ms 积压=${backlogMs()}ms fallback=${fallback.length}字" +
                    (if (context.isNotEmpty()) " 前接上文=${context.size / 16}ms" else "") + extra,
            )
            return try {
                finalChannel.trySend(
                    PendingFinal(
                        sessionId, if (context.isEmpty()) samples else context + samples, t0, t1, SystemClock.elapsedRealtime(),
                        fallback, sourceLangPref, targetLangPref, glossaryText, sessionCourse,
                        provisionalId,
                        if (latProbe) System.currentTimeMillis() else 0L,
                        reason = reason,
                        audioEndAt = SystemClock.elapsedRealtime() - samplesSince(endSample) / 16,
                        contextSamples = context.size,
                    )
                ).getOrThrow()
                true
            } catch (t: Throwable) {
                finalPending.decrementAndGet()
                refreshPendingQueue()
                if (provisionalId != null) {
                    _state.update { st ->
                        st.copy(segments = st.segments.filterNot { it.id == provisionalId })
                    }
                }
                AppLog.e("Live", "分句入队失败 reason=$reason", t)
                false
            }
        }

        fun drainSegments(flushCarry: Boolean = false): Int {
            val batch = mutableListOf<VadChunk>()
            val trimmedMs = mutableMapOf<VadChunk, Long>()
            val np = noiseProfile()
            val minSegRms = if (fileMode) 0.0012f else max(np.segFloor, noiseFloor * np.segMult)
            while (true) {
                var seg = segmenter.nextSegment() ?: break
                val segEnd = seg.startSamples + seg.samples.size
                // 长句切分已经把这段（或它的前半段）送去识别了：整段都送过就丢掉，只送过一部分就只留后面没送的。
                if (segEnd <= committedUpTo) {
                    AppLog.d(
                        "Live",
                        "VAD 段已在长句切分里识别过，跳过 start=${"%.2f".format(seg.startSamples / 16000.0)}s " +
                            "len=${"%.2f".format(seg.samples.size / 16000.0)}s",
                    )
                    continue
                }
                var cutAway = 0L
                if (seg.startSamples < committedUpTo) {
                    val skip = (committedUpTo - seg.startSamples).toInt()
                    cutAway = skip / 16L
                    seg = VadChunk(committedUpTo, seg.samples.copyOfRange(skip, seg.samples.size))
                }
                committedUpTo = max(committedUpTo, segEnd)
                // 实时模式下二次声学校验：过滤 VAD 误切出的微弱底噪/敲击/气息声。
                if (!fileMode) {
                    val segRms = rms(seg.samples)
                    val segPeak = peak(seg.samples)
                    if (segRms < minSegRms && segPeak < 0.02f) {
                        continue
                    }
                }
                val merged = if (carry != null) {
                    // 把 <0.4s 的碎片并到下一句，避免一次完整模型调用只换两三个字。
                    val audio = FloatArray(carry!!.size + seg.samples.size)
                    carry!!.copyInto(audio)
                    seg.samples.copyInto(audio, carry!!.size)
                    VadChunk(carryStart, audio)
                } else seg
                if (merged.samples.size < MIN_SEGMENT_SAMPLES && !flushCarry) {
                    carry = merged.samples
                    carryStart = merged.startSamples
                    carrySinceMs = SystemClock.elapsedRealtime()
                    continue
                }
                batch += merged
                if (cutAway > 0) trimmedMs[merged] = cutAway
                carry = null
                carrySinceMs = 0L
            }
            val nowMs = SystemClock.elapsedRealtime()
            val carryExpired = carry != null && carrySinceMs > 0L && (nowMs - carrySinceMs >= 2000L)
            if (carry != null && (flushCarry || carryExpired)) {
                // 尾巴上/停顿 2 秒后的碎片：够长（>=0.28s）且能量达标才单独识别，太短多为杂音直接丢弃。
                val c = carry!!
                val carryOk = c.size >= MIN_CARRY_FLUSH_SAMPLES &&
                    (fileMode || rms(c) >= minSegRms || peak(c) >= 0.025f)
                if (carryOk) {
                    batch += VadChunk(carryStart, c)
                }
                carry = null
                carrySinceMs = 0L
            }
            if (batch.isEmpty()) return 0
            // 预览文本只对应最近几秒；一次 flush 出多句时归给最后一句，避免塞进第一句。
            val preview = lastPartialText
            lastPartialText = ""
            batch.forEachIndexed { index, seg ->
                val fallback = if (index == batch.lastIndex) preview else ""
                val cut = trimmedMs[seg]
                enqueueFinal(
                    seg.startSamples, seg.samples, fallback, "停顿",
                    if (cut != null) " 前面${cut}ms已在长句切分里识别" else "",
                )
            }
            return batch.size
        }

        /**
         * 连续说话（或一直有背景声）时 sherpa VAD 等不到 400ms 静音就不切句，maxSpeech 对没有停顿的语音也不强切，
         * 2026-12-09 平板实测出过 28 秒一段，要等整段说完才出原文。这里自己加上限：
         * - 本句超过 5 秒后，遇到 ≥192ms 的停顿就切；超过 6.5 秒后 ≥128ms 的停顿也切；
         * - 超过 8 秒还没有停顿，就在最近 1 秒里最长（一样长取更安静）的安静段切，所以说完→切句不超过约 1 秒。
         * 切点不放在安静段正中，而是放在段里 3 个窗口平均电平最低处：安静段常常连着下一个词开头的
         * 清擦音（s/f/sh 的电平很低），切在正中会把 both sides 切成 both si|des。
         * 词中间的塞音闭塞（t/k/d，或 exam 里的 k-s）有 50–150ms，所以刚过 5 秒时要求更长的停顿。
         */
        fun maybeSplitLong(isSpeechNow: Boolean): Boolean {
            if (fileMode || !isSpeechNow || uttStart < 0) return false
            val now = fed()
            val pieceStart = max(uttStart, committedUpTo)
            val len = now - pieceStart
            if (len < SPLIT_SOFT_SAMPLES) return false
            val last = windowCount - 1
            val firstWindow = pieceStart / window + 1
            // 最近 2 秒（不早于本句起点）的电平中位数，代表这个人正常说话的音量。
            val recent = (max(last - 62, firstWindow)..last).map { levelAt(it) }.sorted()
            val median = recent[recent.size / 2]
            // 「安静」= 低于正常说话音量的 35%，或接近底噪（有背景音乐时停顿也只能降到底噪附近）。
            val quiet = max(median * 0.35f, noiseFloor * 1.3f)

            /** [from, to] 里 3 个窗口平均电平最低的那个窗口的正中，作为切点（样本序号）。 */
            fun quietestCut(from: Long, to: Long): Long {
                var best = to
                var bestAvg = Float.MAX_VALUE
                for (w in from..to) {
                    val next = if (w + 1 <= last) levelAt(w + 1) else levelAt(w)
                    val avg = (levelAt(w - 1) + levelAt(w) + next) / 3f
                    if (avg < bestAvg) {
                        bestAvg = avg
                        best = w
                    }
                }
                return best * window + window / 2
            }

            var run = 0
            while (run < 40 && last - run >= firstWindow && levelAt(last - run) < quiet) run++
            val needRun = if (len >= SPLIT_RELAX_SAMPLES) PAUSE_RELAXED_WINDOWS else PAUSE_MIN_WINDOWS
            var cut = -1L
            var reason = ""
            var pauseMs = 0L
            if (run >= needRun) {
                cut = quietestCut(last - run + 1, last)
                pauseMs = run * window / 16L
                reason = "长句切分"
            } else if (len >= SPLIT_HARD_SAMPLES) {
                // 最近 1 秒里（前一段至少留 1 秒）找最长的连续安静段，一样长取平均更安静的。
                val from = max(last - HARD_SEARCH_WINDOWS + 1, firstWindow + 31)
                var bestStart = -1L
                var bestRun = 0
                var bestMean = Float.MAX_VALUE
                var curStart = -1L
                var cur = 0
                var curSum = 0f
                for (w in from..last) {
                    val l = levelAt(w)
                    if (l < quiet) {
                        if (cur == 0) {
                            curStart = w
                            curSum = 0f
                        }
                        cur++
                        curSum += l
                        val mean = curSum / cur
                        if (cur > bestRun || (cur == bestRun && mean < bestMean)) {
                            bestRun = cur
                            bestStart = curStart
                            bestMean = mean
                        }
                    } else {
                        cur = 0
                    }
                }
                cut = if (bestRun >= 2) {
                    pauseMs = bestRun * window / 16L
                    quietestCut(bestStart, bestStart + bestRun - 1)
                } else {
                    // 一个像样的安静段都没有：切在最近 1 秒里最安静的 3 个窗口处。
                    quietestCut(from + 1, last - 1)
                }
                reason = "强制切分"
            }
            // 切出来的前一段至少 1 秒，避免切出只剩半个词的碎片。
            if (cut < pieceStart + 16000) return false
            var piece = ring.copy(pieceStart, cut)
            var startSample = pieceStart
            carry?.let { c ->
                // 有等着并句的短碎片（<0.4 秒）就接在前面一起识别。
                piece = c + piece
                startSample = carryStart
                carry = null
                carrySinceMs = 0L
            }
            val preview = lastPartialText
            lastPartialText = ""
            committedUpTo = cut
            enqueueFinal(
                startSample, piece, preview, reason,
                " 本句已说=${len / 16}ms 停顿=${pauseMs}ms 安静线=${"%.4f".format(quiet)} " +
                    "说话中位=${"%.4f".format(median)} 底噪=${"%.4f".format(noiseFloor)}",
            )
            splitCutAt = cut
            rebaseCurrent((now - cut).toInt())
            draftGeneration++
            return true
        }

        /**
         * VAD 在嘈杂/远场音频上可能一直不触发分句，导致文字只停留在预览行里被下一段顶掉。
         * 这里把当前缓冲强制送入最终识别，但严格校验缓冲内确实存在足够人声活动，
         * 彻底杜绝无人说话时底噪每 6 秒触发一次兜底识别与幻觉字幕。
         */
        fun commitCurrent(reason: String): Boolean {
            if (!fileMode && speechWindowsInBuf < MIN_SPEECH_WINDOWS) return false
            val preview = lastPartialText
            val end = fed()
            // 只取还没送去识别的部分（长句切分/上一段已经送过的不再重复）。
            val start = maxOf(committedUpTo, end - current.size, end - 16000L * 14)
            val samples = ring.copy(start, end)
            if (samples.size < 8000) return false
            val energy = rms(samples)
            val np = noiseProfile()
            // 能走到这里说明缓冲里 VAD 已经数到足够的人声窗口，只用绝对门槛，不再乘底噪倍数：
            // 背景声大时「底噪×倍数」会高过真实人声，兜底永远提交不了（2026-12-09 平板日志）。
            val minCommitEnergy = if (fileMode) 0.0015f else np.partialFloor
            if (energy < minCommitEnergy) {
                notePreviewSkip(
                    "兜底能量不足", log = true,
                    detail = "$reason energy=${"%.4f".format(energy)} 门槛=${"%.4f".format(minCommitEnergy)} 底噪=${"%.4f".format(noiseFloor)}",
                )
                return false
            }
            // 噪声环境下识别会反复产生同一句幻觉，和最近字幕相同就丢弃，避免刷屏。
            val key = preview.filter { it.isLetterOrDigit() }
            if (key.length >= 2 &&
                _state.value.segments.takeLast(3).any { seg ->
                    seg.src.filter { it.isLetterOrDigit() } == key
                }
            ) {
                if (current.size >= 16000 * 12) {
                    clearCurrent()
                    lastPartialText = ""
                }
                return false
            }
            lastPartialText = ""
            val ok = enqueueFinal(
                start, samples, preview, reason,
                " energy=${"%.4f".format(energy)} floor=${"%.4f".format(noiseFloor)} speechWin=$speechWindowsInBuf",
            )
            if (!ok) return false
            committedUpTo = max(committedUpTo, end)
            clearCurrent()
            draftGeneration++
            return true
        }

        try {
            for (frames in channel) {
                if (_state.value.sessionId != sessionId) continue
                // 音频重新进来后，自动清掉之前的「没有收到音频数据」告警条。
                if (_state.value.error?.startsWith("没有收到音频数据") == true) {
                    _state.update {
                        if (it.sessionId == sessionId && it.error?.startsWith("没有收到音频数据") == true) {
                            it.copy(error = null)
                        } else it
                    }
                }
                if (_state.value.paused) {
                    if (!wasPaused) {
                        wasPaused = true
                        rustLive?.pause()
                        // 不要在会话中途 flush VAD：部分 sherpa 版本 flush 后不再分句。
                        val emitted = drainSegments(flushCarry = true)
                        if (emitted == 0) commitCurrent("暂停兜底")
                        clearCurrent()
                        uttStart = -1L
                        wasSpeech = false
                        pausedAtWall = SystemClock.elapsedRealtime()
                        _state.update { it.copy(speaking = false) }
                    }
                    // 暂停期间采集的音频不送 VAD，也不算积压。
                    notFedSamples.addAndGet(frames.size.toLong())
                    continue
                }
                if (wasPaused && pausedAtWall > 0) {
                    // 麦克风/系统音频暂停期间采集仍在继续，把暂停墙钟时间补进时间轴。
                    pausedTotalMs += SystemClock.elapsedRealtime() - pausedAtWall
                    pausedAtWall = 0
                }
                wasPaused = false
                if (rustLive != null) {
                    // 整条流程在 Rust 里：这里只把音频交过去，App 自己的 VAD、预览、识别和翻译都不跑。
                    rustLive.push(frames)
                    fedSamples += frames.size
                    continue
                }
                var offset = 0
                while (offset < frames.size) {
                    val n = minOf(window - filled, frames.size - offset)
                    System.arraycopy(frames, offset, chunk, filled, n)
                    filled += n
                    offset += n
                    if (filled == window) {
                        segmenter.accept(chunk.copyOf())
                        ring.append(chunk, window)
                        filled = 0
                        windowCount++
                        fedSamples = windowCount * window
                        fluidSession?.asr?.accept(chunk.copyOf(), fed())
                        val level = rms(chunk)
                        levels[((windowCount - 1) % LEVEL_HISTORY).toInt()] = level
                        val isSpeechNow = segmenter.isSpeech()
                        if (isSpeechNow) lastVoiceAt = SystemClock.elapsedRealtime()
                        if (isSpeechNow && !wasSpeech) {
                            uttStart = max(fed() - preRollSamples, committedUpTo)
                        } else if (!isSpeechNow) {
                            uttStart = -1L
                        }
                        wasSpeech = isSpeechNow

                        // 动态估计环境底噪基线：只在非说话帧更新，快速适应安静、慢速跟踪稳态风扇/空调底噪。
                        if (!fileMode && !isSpeechNow && level > 0.0002f) {
                            noiseFloor = when {
                                level < noiseFloor -> noiseFloor * 0.88f + level * 0.12f
                                level < noiseFloor * 3.0f -> noiseFloor * 0.97f + level * 0.03f
                                else -> noiseFloor
                            }.coerceIn(0.0012f, 0.03f)
                        }
                        val np = noiseProfile()
                        // 数人声窗口用「底噪×倍数」，但最多要求高出底噪 1.5 倍：有背景声时底噪估到 0.01 以上，
                        // 强力抗噪的 2.6 倍会高过正常说话音量，人声窗口一直数不够，预览和兜底都不触发。
                        val speechEnergyGate = if (fileMode) 0.0012f
                        else max(np.speechFloor, minOf(noiseFloor * np.speechMult, noiseFloor * SPEECH_GATE_MAX_SNR))

                        if (isSpeechNow) {
                            nonSpeechRun = 0
                        } else {
                            nonSpeechRun++
                        }

                        if (fileMode) {
                            current.append(chunk, window)
                            if (isSpeechNow) speechWindowsInBuf++
                        } else if (isSpeechNow) {
                            current.append(chunk, window)
                            if (level >= speechEnergyGate) speechWindowsInBuf++
                        } else if (speechWindowsInBuf > 0) {
                            // 刚说完话处于停顿等待 VAD 切句阶段：继续保留尾音直到切句或超时。
                            current.append(chunk, window)
                            // 连续静音超过 ~2.1 秒仍未切出正式句且未形成有效预览，说明只是短暂杂音（如咳嗽/敲桌），直接回退到静音前导状态。
                            if (nonSpeechRun >= 65 && (speechWindowsInBuf < MIN_SPEECH_WINDOWS || lastPartialText.isBlank())) {
                                clearCurrent()
                                lastPartialText = ""
                                // 流体模式：杂音丢掉了，流式识别也从这里重新开始，不然它认出的杂音字还会再冒出来。
                                if (fluidSession != null && fed() > fluidSession.rebasedAt) {
                                    fluidSession.rebasedAt = fed()
                                    fluidSession.asr.rebase(fed(), FloatArray(0))
                                }
                                _state.update {
                                    if (it.sessionId == sessionId && it.partialSrc.isNotBlank()) {
                                        it.copy(partialSrc = "", partialTgt = "", partialDraft = false, partialStable = 0)
                                    } else it
                                }
                            }
                        } else {
                            // 无人说话：只保留 0.5 秒滚动前导缓冲，不积累长段环境杂音。
                            current.append(chunk, window)
                            current.trimToTail(preRollSamples)
                            // 流体模式：长时间没人说话时把流式识别清空重来，流别无限变长。
                            if (fluidSession != null && lastPartialText.isBlank() && fed() - fluidSession.rebasedAt > 16000L * 30) {
                                fluidSession.rebasedAt = fed()
                                fluidSession.asr.rebase(fed(), FloatArray(0))
                            }
                        }

                        if (fluidSession != null && fluidSession.tune) fluidSession.cutSoon = fluidCutSoon(fluidSession)
                        val emitted = drainSegments()
                        if (emitted > 0) {
                            clearCurrent()
                            draftGeneration++
                        } else if (maybeSplitLong(isSpeechNow)) {
                            // 已在长句切分里送去识别并重置了预览。
                        } else if (speechWindowsInBuf >= MIN_SPEECH_WINDOWS &&
                            lastPartialText.isNotBlank() &&
                            SystemClock.elapsedRealtime() - lastSafetyAt > 2000 &&
                            (current.size >= 16000 * 10 ||
                                (!isSpeechNow && (current.size >= 16000 * 6 || nonSpeechRun >= 75)))
                        ) {
                            lastSafetyAt = SystemClock.elapsedRealtime()
                            // 同样不要中途 flush，直接排空已产生的分句或兜底提交。
                            val flushed = drainSegments(flushCarry = true)
                            if (flushed > 0) {
                                clearCurrent()
                                draftGeneration++
                            } else {
                                commitCurrent(
                                    if (isSpeechNow) "强制兜底" else "识别兜底"
                                )
                            }
                        }

                        if (level > 0.001f) {
                            quietWindows = 0
                            if (silenceWarned) {
                                silenceWarned = false
                                _state.update {
                                    if (it.sessionId == sessionId && it.error?.contains("输入电平≈0") == true) {
                                        it.copy(error = null)
                                    } else it
                                }
                            }
                        } else if (level < 0.0005f) {
                            quietWindows++
                        }
                        if (!fileMode && quietWindows >= 160 && !silenceWarned) {
                            silenceWarned = true
                            val st = _state.value
                            val sourceName = if (st.source == LiveSource.SYSTEM) "系统音频" else "麦克风"
                            _state.update {
                                if (it.sessionId == sessionId && it.error == null) {
                                    it.copy(
                                        error = "$sourceName 没有收到声音（输入电平≈0）：请检查系统麦克风/音量开关、其它应用是否占用，或改用音频文件"
                                    )
                                } else it
                            }
                        }
                        if (windowCount % 8 == 0L) {
                            val activeSpeaking = isSpeechNow && (fileMode || level >= speechEnergyGate * 0.7f || speechWindowsInBuf >= 3)
                            _state.update { st ->
                                if (st.sessionId == sessionId) {
                                    st.copy(audioLevel = level, speaking = activeSpeaking)
                                } else st
                            }
                        }
                        if (windowCount % 320 == 0L) {
                            // 每 ~10 秒一行状态：电平、门槛、这 10 秒里预览成功/跳过的次数、当前这句已经说了多久、积压。
                            val utt = if (uttStart >= 0) (fed() - max(uttStart, committedUpTo)) / 16 else 0L
                            val idleGate = max(np.partialFloor, noiseFloor * np.partialMult)
                            val stats = previewStats.entries.sortedBy { it.key }
                                .joinToString(" ") { "${it.key}=${it.value}" }.ifEmpty { "无" }
                            previewStats.clear()
                            AppLog.d(
                                "Live",
                                "音频电平 rms=${"%.4f".format(level)} floor=${"%.4f".format(noiseFloor)} speech=$isSpeechNow " +
                                    "语音门槛=${"%.4f".format(speechEnergyGate)} 预览门槛=${"%.4f".format(np.partialFloor)}" +
                                    "(没人说话时${"%.4f".format(idleGate)}) 人声窗口=$speechWindowsInBuf 本句=${utt}ms " +
                                    "预览[$stats] 积压=${backlogMs()}ms windows=$windowCount " +
                                    "翻译[${translateStatusText()}] $thermalText",
                            )
                            scope.launch(Dispatchers.IO) {
                                thermalText = DeviceThermal.snapshot(app) + " " + DeviceThermal.threadText(LlamaNative.activeTid)
                            }
                            val dropped = droppedFrames.get()
                            if (dropped > droppedLogged) {
                                AppLog.d(
                                    "Live",
                                    "采集丢帧 新增${dropped - droppedLogged}帧 累计${droppedSamples.get() / 16}ms（处理跟不上，音频队列满）",
                                )
                                droppedLogged = dropped
                            }
                        }
                        // 文件转写全速喂入，实时预览会严重滞后且抢 CPU，直接专注最终识别。
                        if (!fileMode && isSpeechNow) {
                            if (speechWindowsInBuf < MIN_PARTIAL_SPEECH_WINDOWS) {
                                notePreviewSkip("人声窗口不足")
                            } else if (fed() - lastPartialFed >= 7200) {
                                val from = max(if (uttStart >= 0) uttStart else fed() - current.size, committedUpTo)
                                val end = fed()
                                if (maybePartial({ maxSamples -> ring.copy(max(from, end - maxSamples), end) }, (end - from).toInt(), noiseFloor)) {
                                    lastPartialFed = end
                                }
                            }
                        }
                    }
                }
                fedSamples = windowCount * window + filled
            }
            runCatching { segmenter.flush() }
            val emitted = drainSegments(flushCarry = true)
            if (emitted == 0) commitCurrent("结束兜底")
        } finally {
            rustLive?.let { rl -> withContext(NonCancellable) { rl.finish() } }
            runCatching { segmenter.release() }
            fluidSession?.let { fs ->
                fs.loop?.cancel()
                fs.signal.close()
                runCatching { fs.asr.release() }
                if (fluid === fs) fluid = null
            }
        }
    }

    private fun rms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s
        return Math.sqrt(sum / samples.size).toFloat()
    }

    private fun peak(samples: FloatArray): Float {
        var m = 0f
        for (s in samples) {
            val a = if (s < 0f) -s else s
            if (a > m) m = a
        }
        return m
    }

    /**
     * 记一次预览没跑的原因（每个原因每 0.5 秒最多计一次，状态行里按次数打印）；[log] 的原因 3 秒内最多写一行日志，
     * 以前这些情况都静默返回，日志里只看到预览突然停了。
     */
    private fun notePreviewSkip(reason: String, log: Boolean = false, detail: String = "") {
        val now = SystemClock.elapsedRealtime()
        val countKey = "#$reason"
        val lastCount = previewSkipLoggedAt[countKey] ?: 0L
        if (now - lastCount >= 500L) {
            previewSkipLoggedAt[countKey] = now
            previewStats.merge(reason, 1) { a, b -> a + b }
        }
        if (log) {
            val lastLog = previewSkipLoggedAt[reason] ?: 0L
            if (now - lastLog >= 3000L) {
                previewSkipLoggedAt[reason] = now
                AppLog.d("Live", "预览跳过 原因=$reason $detail".trimEnd())
            }
        }
    }

    /**
     * 本句（从句首到现在，最多 8 秒）跑一次预览识别，屏幕上整句逐步变长；慢设备只取最近 3 秒。
     * [samplesFor] 按最大样本数取音频，[utteranceSamples] 是本句到现在的长度。
     */
    private fun maybePartial(samplesFor: (Int) -> FloatArray, utteranceSamples: Int, noiseFloor: Float): Boolean {
        // 流体模式下边听边出的原文由流式识别给，不再跑 SenseVoice 整句预览。
        if (fluid != null) return false
        val settings = app.settings.value
        val now = SystemClock.elapsedRealtime()
        if (utteranceSamples < 16000 * 0.65) return false
        val slowAsr = _state.value.lastAsrMs > 1200
        // 整句预览随句子变长会变慢：上一次预览花得多就把间隔拉开，别让预览占满 CPU。
        val interval = max(if (slowAsr) 1600L else 850L, lastPreviewCostMs * 5 / 2)
        if (now - lastPartialAt < interval) return false
        if (finalPending.get() > 0) {
            notePreviewSkip("最终识别排队", log = true, detail = "pending=${finalPending.get()}")
            return false
        }
        if (previewPausedForLag) {
            notePreviewSkip("翻译落后")
            return false
        }
        if (slowAsr && (translateQueue.pending() > 0 || backgroundTasks.get() > 0)) {
            notePreviewSkip("慢设备让路", log = true, detail = "lastAsr=${_state.value.lastAsrMs}ms")
            return false
        }
        if (partialInFlight) {
            notePreviewSkip("上一次预览还在跑")
            return false
        }
        val sid = _state.value.sessionId ?: return false
        if (!_state.value.running || _state.value.paused) return false
        val maxSamples = if (slowAsr) 16000 * 3 else PREVIEW_MAX_SAMPLES
        val samples = samplesFor(maxSamples)
        val energy = rms(samples)
        val np = noiseProfile()
        // VAD 正判定在说话时只用绝对门槛，不再乘底噪倍数：有背景声时底噪×2.5 会高过真实人声，
        // 预览会整句整句地停掉（2026-12-09 平板日志：底噪 0.0126、人声 0.02，16:45:21 后再没有预览）。
        val minEnergy = np.partialFloor
        if (energy < minEnergy) {
            notePreviewSkip(
                "能量", log = true,
                detail = "energy=${"%.4f".format(energy)} 门槛=${"%.4f".format(minEnergy)} 底噪=${"%.4f".format(noiseFloor)}",
            )
            return false
        }
        lastPartialAt = now
        val epoch = bufferEpoch
        partialInFlight = true
        scope.launch(Dispatchers.IO) {
            try {
                val partialStart = SystemClock.elapsedRealtime()
                val res = asr.transcribeDetailed(samples, sourceLangPref, isPartial = true)
                val cost = SystemClock.elapsedRealtime() - partialStart
                lastPreviewCostMs = cost
                val text = res.text
                if (text.isBlank()) {
                    previewStats.merge("空结果", 1) { a, b -> a + b }
                    return@launch
                }
                if (isHallucination(text, energy, samples.size / 16000.0, res.event, fileMode = false)) {
                    previewStats.merge("幻觉", 1) { a, b -> a + b }
                    AppLog.d("Live", "忽略预览杂音幻觉 text=${text.take(20)} event=${res.event} rms=${"%.4f".format(energy)}")
                    return@launch
                }
                if (_state.value.sessionId != sid) return@launch
                if (!_state.value.running || _state.value.paused) return@launch
                // 缓冲已经换句/换会话时，这个结果属于上一段，不能写回预览或 fallback。
                if (epoch != bufferEpoch) {
                    previewStats.merge("已换句", 1) { a, b -> a + b }
                    return@launch
                }
                if (text == lastPartialText) return@launch
                lastPartialText = text
                previewStats.merge("成功", 1) { a, b -> a + b }
                val lang = res.lang
                AppLog.d(
                    "Live",
                    "预览识别 ${cost}ms len=${"%.1f".format(samples.size / 16000.0)}s text=${text.length}字 " +
                        "lang=${lang.ifBlank { sourceLangPref }}",
                )
                draftGeneration++
                val draftGen = draftGeneration
                _state.update {
                    if (it.running && !it.paused && it.sessionId == sid) {
                        it.copy(partialSrc = text, partialTgt = "", partialDraft = false)
                    } else it
                }
                val hasEnoughForDraft = text.count { it in '一'..'鿿' } >= 4 || text.length >= 10
                if (settings.draftTranslate && settings.llmMode != SettingsData.MODE_API &&
                    !draftSuppressed && hasEnoughForDraft &&
                    SystemClock.elapsedRealtime() - lastDraftAt > DRAFT_INTERVAL_MS
                ) {
                    lastDraftAt = SystemClock.elapsedRealtime()
                    val draftLang = lang.ifBlank {
                        if (sourceLangPref != "auto") sourceLangPref else guessLanguage(text)
                    }
                    draftChannel.trySend(DraftJob(text, draftLang, draftGen))
                }
            } catch (_: Throwable) {
            } finally {
                if (_state.value.sessionId == sid) partialInFlight = false
            }
        }
        return true
    }

    /** 设置里的语言变化时立即生效：不必结束后重开一场。 */
    private var settingsWatcherStarted = false
    private fun watchSettings() {
        if (settingsWatcherStarted) return
        settingsWatcherStarted = true
        scope.launch {
            app.settings.state.collect { st ->
                if (!_state.value.running) return@collect
                if (st.sourceLang != sourceLangPref) {
                    sourceLangPref = st.sourceLang
                    AppLog.d("Live", "识别语言已在会话中切换为 ${st.sourceLang}")
                }
                if (st.targetLang != targetLangPref) {
                    targetLangPref = st.targetLang
                    AppLog.d("Live", "翻译目标已切换为 ${st.targetLang}")
                }
            }
        }
    }

    private fun startWorkers() {
        if (workersStarted) return
        workersStarted = true
        watchSettings()

        scope.launch {
            for (job in finalChannel) {
                try {
                    handleFinal(job)
                } catch (t: Throwable) {
                    AppLog.e("Live", "最终识别任务异常", t)
                } finally {
                    finalPending.decrementAndGet()
                    refreshPendingQueue()
                }
            }
        }

        scope.launch {
            while (true) {
                val entry = translateQueue.next(quietForMs())
                if (entry == null) {
                    // 没活干：等新任务；有待补译的句子时每 0.5 秒看一次是不是安静下来了。
                    withTimeoutOrNull(if (translateQueue.backfillCount() > 0) 500L else 10_000L) {
                        translateSignal.receive()
                    }
                    continue
                }
                try {
                    handleTranslation(entry)
                } catch (t: Throwable) {
                    AppLog.e("Live", "翻译任务异常", t)
                } finally {
                    if (translateQueue.finish(entry)) {
                        backfillInterrupted.incrementAndGet()
                        AppLog.d(
                            "Live",
                            "补译让路 seg=${entry.job.segmentId} 放回队首 下次要安静${translateQueue.backfillIdleMs()}ms " +
                                "待补译=${translateQueue.backfillCount()}",
                        )
                    }
                    refreshPendingQueue()
                    maybeResumePreview()
                    updateBackfillStatus()
                }
            }
        }

        scope.launch {
            for (job in draftChannel) {
                try {
                    handleDraft(job)
                } catch (_: Throwable) {
                }
            }
        }

        // 声纹识别走低优先级串行队列，在实时识别/翻译忙碌时短暂让路，避免抢占 CPU 大核。
        scope.launch(Dispatchers.IO) {
            for (job in diarizeChannel) {
                try {
                    var waited = 0
                    while ((finalPending.get() > 0 || translateQueue.pending() > 0) &&
                        _state.value.sessionId == job.sessionId && waited < 10
                    ) {
                        delay(150)
                        waited++
                    }
                    if (_state.value.sessionId == job.sessionId) {
                        diarize(job.sessionId, job.segmentId, job.samples)
                    }
                } catch (_: Throwable) {
                }
            }
        }

        scope.launch {
            for (job in questionChannel) {
                try {
                    handleQuestion(job)
                } catch (e: Throwable) {
                    updateQuestion(job.localId) {
                        it.copy(pending = false, answer = "回答失败：${e.message?.take(80) ?: ""}")
                    }
                    _state.update { it.copy(assistantBusy = false) }
                }
            }
        }

        scope.launch {
            while (true) {
                delay(2_000)
                val st = _state.value
                if (st.running && !st.stopping && st.source != LiveSource.FILE && lastAudioAt > 0 &&
                    SystemClock.elapsedRealtime() - lastAudioAt > 5_000 && st.error == null
                ) {
                    _state.update {
                        if (it.running && it.error == null) {
                            it.copy(error = "没有收到音频数据：请检查录音权限，或确认音源正在播放")
                        } else it
                    }
                }
            }
        }

        scope.launch {
            while (true) {
                delay(12_000)
                if (!_state.value.running || _state.value.paused) continue
                try {
                    maybeSummarize()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private suspend fun handleFinal(job: PendingFinal) {
        val settings = app.settings.value
        if (_state.value.sessionId != job.sessionId) {
            AppLog.d("Live", "丢弃过期字幕 session=${job.sessionId} 当前=${_state.value.sessionId}")
            return
        }
        val fileMode = _state.value.source == LiveSource.FILE
        // 本段自己的音频（去掉只给识别当上下文的上一段结尾）：能量、时长、保存录音、说话人识别都只看这部分。
        val ownSamples = if (job.contextSamples > 0) {
            job.samples.copyOfRange(job.contextSamples.coerceAtMost(job.samples.size), job.samples.size)
        } else job.samples
        val segEnergy = rms(ownSamples)
        val segDurSec = ownSamples.size / 16000.0
        val asrStarted = SystemClock.elapsedRealtime()
        // 开始识别时谁还在占 CPU：识别慢的时候一眼看出是翻译、草稿、预览还是校对在抢。
        val busyAtStart = buildList {
            if (finalTranslating) add("翻译")
            if (draftInFlight.get() > 0) add("草稿")
            if (partialInFlight) add("预览")
            if (correctInFlight.get() > 0) add("校对")
        }.joinToString(",").ifEmpty { "无" }
        var finalText = ""
        var lang = ""
        var event = ""
        var asrFailed = false
        var asrWaitMs = 0L
        var asrDecodeMs = 0L
        try {
            if (job.samples.isNotEmpty()) {
                val res = asr.transcribeDetailed(job.samples, job.sourceLang, isPartial = false)
                finalText = res.text
                lang = res.lang
                event = res.event
                asrWaitMs = res.waitMs
                asrDecodeMs = res.decodeMs
            }
        } catch (t: Throwable) {
            asrFailed = true
            AppLog.e("Live", "最终识别异常 len=${job.samples.size} samples", t)
        }
        val asrMs = SystemClock.elapsedRealtime() - asrStarted
        var overlapOnly = false
        if (job.contextSamples > 0 && finalText.isNotBlank()) {
            val (kept, removed) = TextOverlap.strip(lastFinalSrc, finalText)
            if (removed > 0) {
                AppLog.d(
                    "Live",
                    "去掉上文重叠 ${removed}词（前接上文=${job.contextSamples / 16}ms）" +
                        if (debugBuild) " 整段=$finalText 保留=$kept" else "",
                )
            }
            overlapOnly = kept.isBlank()
            finalText = kept
        }
        val asrDoneWallMs = if (job.vadEndWallMs > 0L) System.currentTimeMillis() else 0L
        if (asrMs > 1800 && !draftSuppressed) {
            draftSuppressed = true
            AppLog.d("Live", "识别较慢（${asrMs}ms），本场暂停边说边译草稿，把 CPU 留给识别")
        }
        _state.update {
            if (it.sessionId == job.sessionId) it.copy(lastAsrMs = asrMs) else it
        }
        // 识别结果若被判定为环境杂音/非语音事件/低能量幻觉，直接丢弃，不要回退到同样可能失真的预览文本。
        val filteredNoise = !asrFailed && finalText.isNotBlank() &&
            isHallucination(finalText, segEnergy, segDurSec, event, fileMode = fileMode)
        if (filteredNoise) {
            lastFinalSrc = ""
            AppLog.d(
                "Live",
                "过滤杂音幻觉 text=${finalText.take(24)} event=$event rms=${"%.4f".format(segEnergy)} dur=${"%.2f".format(segDurSec)}s",
            )
            _state.update { st ->
                val cleaned = if (job.provisionalId != null) {
                    st.segments.filterNot { it.id == job.provisionalId }
                } else st.segments
                val clearPartial = st.partialSrc == job.fallbackText
                st.copy(
                    segments = cleaned,
                    partialSrc = if (clearPartial) "" else st.partialSrc,
                    partialTgt = if (clearPartial) "" else st.partialTgt,
                    partialDraft = if (clearPartial) false else st.partialDraft,
                )
            }
            return
        }
        // 仅当 ASR 抛异常或样本为空时才使用 fallbackText；若 SenseVoice 正常把静音解为空，不再用预览幻觉顶替。
        val usedFallback = finalText.isBlank() && (asrFailed || job.samples.isEmpty()) && job.fallbackText.isNotBlank()
        val text = if (usedFallback) job.fallbackText else finalText
        if (lang.isBlank()) {
            lang = if (job.sourceLang != "auto") job.sourceLang else guessLanguage(text)
        }
        AppLog.d(
            "Live",
            "最终识别 ${asrMs}ms [${job.reason}] 排队=${asrStarted - job.endedAtMs}ms 等锁=${asrWaitMs}ms 解码=${asrDecodeMs}ms " +
                "len=${"%.2f".format(segDurSec)}s rms=${"%.4f".format(segEnergy)} event=$event " +
                "text=${text.length}字 fallback=$usedFallback 同时在跑=$busyAtStart asrStatus=${asr.status.value}"
        )
        if (text.isBlank()) {
            // 仅在音频有明显人声能量（>=0.015）却连续解出空文本时告警，避免安静杂音误报故障。
            lastFinalSrc = ""
            if ((segEnergy >= 0.015f || asrFailed) && !overlapOnly) emptyFinals++
            _state.update { st ->
                val cleaned = if (job.provisionalId != null) {
                    st.segments.filterNot { it.id == job.provisionalId }
                } else st.segments
                val clearPartial = st.partialSrc == job.fallbackText
                st.copy(
                    segments = cleaned,
                    partialSrc = if (clearPartial) "" else st.partialSrc,
                    partialTgt = if (clearPartial) "" else st.partialTgt,
                    partialDraft = if (clearPartial) false else st.partialDraft,
                    error = if (emptyFinals >= 3 && st.error == null) {
                        "连续多句没有识别到文字：请检查音源音量、识别模型或识别线程设置"
                    } else st.error,
                )
            }
            return
        }
        emptyFinals = 0
        lastFinalSrc = text
        val low = looksLowConfidence(text) || usedFallback
        var saved = true
        val id = try {
            withContext(Dispatchers.IO) {
                app.db.addSegment(
                    job.sessionId, job.t0, job.t1,
                    lang,
                    text, null, low,
                )
            }
        } catch (t: Throwable) {
            saved = false
            AppLog.e("Live", "写入字幕失败（可能存储空间不足）", t)
            _state.update {
                it.copy(error = "字幕保存失败：可能存储空间不足。本句仍会显示，请清理空间后重试。")
            }
            nextTempId.decrementAndGet()
        }
        val seg = LiveSegment(
            id = id, t0 = job.t0, t1 = job.t1, srcLang = lang, src = text, tgt = "",
            lowConfidence = low, audioPath = null,
        )
        AppLog.d("Live", if (saved) "字幕入库 id=$id t0=${"%.2f".format(job.t0)}" else "字幕仅显示未入库 id=$id")
        // 流体模式：下一段的背景信息换成这一段的最终原文（比切句那一刻的流式原文准，也不含切点之后的词）。
        fluid?.let { fs ->
            val c = fs.context
            if (c != null && c.provisionalId != null && c.provisionalId == job.provisionalId && text.isNotBlank()) {
                fs.context = c.copy(text = fluidContextText(text))
            }
        }
        _state.update {
            if (it.sessionId != job.sessionId) it
            else {
                val clearPartial = it.partialSrc == job.fallbackText || it.partialSrc.isBlank()
                val provisionalIndex = job.provisionalId?.let { pid ->
                    it.segments.indexOfLast { s -> s.id == pid }
                } ?: -1
                val segments = if (provisionalIndex >= 0) {
                    val existing = it.segments[provisionalIndex]
                    // 保留临时行里已有的草稿译文（斜体过渡），避免先退回「译文中…」闪烁再出现最终译文。
                    val merged = if (existing.draftTgt && existing.tgt.isNotBlank()) {
                        seg.copy(tgt = existing.tgt, draftTgt = true)
                    } else seg
                    it.segments.toMutableList().also { list -> list[provisionalIndex] = merged }
                } else {
                    it.segments + seg
                }
                it.copy(
                    segments = segments,
                    partialSrc = if (clearPartial) "" else it.partialSrc,
                    partialTgt = if (clearPartial) "" else it.partialTgt,
                    partialDraft = if (clearPartial) false else it.partialDraft,
                )
            }
        }
        if (debugBuild) {
            // 只有可调试安装包才把识别原文写进日志（核对切句有没有丢字/重复）；正式包不记录课堂内容。
            AppLog.d("Live", "调试原文 seg=$id [${job.reason}] $text")
        }
        if (job.audioEndAt > 0L) {
            val now = SystemClock.elapsedRealtime()
            AppLog.d(
                "Live",
                "原文上屏 seg=$id [${job.reason}] 说完→上屏=${now - job.audioEndAt}ms " +
                    "(说完→切句=${job.endedAtMs - job.audioEndAt}ms 等识别=${asrStarted - job.endedAtMs}ms 识别=${asrMs}ms)",
            )
        }
        // 先取消正在进行的草稿并立即下发正式翻译，把 WAV 落盘和声纹识别移出关键路径，最小化首字延迟。
        draftGeneration++
        translationEpoch++
        if (draftInFlight.get() > 0 && !finalTranslating) app.llm.cancelTranslation()
        enqueueTranslation(
            TranslateJob(
                job.sessionId, id, text, lang, job.endedAtMs,
                job.targetLang, glossaryText.ifBlank { job.glossary }, job.courseId, settings,
                job.vadEndWallMs, asrDoneWallMs,
                audioEndAt = job.audioEndAt,
            ),
            live = !fileMode,
        )
        if (settings.keepAudio && job.samples.isNotEmpty() && saved && id > 0) {
            val idx = segmentIndex++
            scope.launch(Dispatchers.IO) {
                val f: File = app.repo.audioFile(job.sessionId, idx)
                if (runCatching { WavUtil.write(f, ownSamples) }.isSuccess) {
                    val path = f.absolutePath
                    runCatching { app.db.updateSegmentAudioPath(id, path) }
                    updateSegment(id) { it.copy(audioPath = path) }
                }
            }
        }
        if (settings.diarization && job.samples.isNotEmpty()) {
            diarizeChannel.trySend(DiarizeJob(job.sessionId, id, ownSamples))
        }
    }

    private suspend fun handleTranslation(entry: TranslateQueue.Entry<TranslateJob>) {
        val job = entry.job
        val backfill = entry.kind == TranslateQueue.Kind.BACKFILL
        val liveKind = entry.kind == TranslateQueue.Kind.LIVE
        val settings = app.settings.value
        // 新会话已经开始或正在启动时，旧会话积压的翻译任务直接跳过，别让新字幕排队。
        val curState = _state.value
        if ((curState.running || curState.starting) && curState.sessionId != job.sessionId) return
        // 日志标记：补译 / 合并（seg=前面几句+本句）。
        val tag = when {
            backfill -> " [补译]"
            job.mergedIds.isNotEmpty() -> " [合并 ${(job.mergedIds + job.segmentId).joinToString("+")}]"
            else -> ""
        }
        if (backfill) {
            // 补译前先停掉草稿：草稿和补译抢同一个翻译模型。
            draftGeneration++
            if (draftInFlight.get() > 0) app.llm.cancelTranslation()
        }
        AppLog.d(
            "Live",
            "翻译开始$tag segment=${job.segmentId} text=${job.text.length}字 src=${job.srcLang} " +
                "target=${job.targetLang} glossary=${job.glossary.length}字" +
                if (backfill) " 待补译=${translateQueue.backfillCount()}" else "",
        )
        val sb = StringBuilder()
        var firstAt = 0L
        var lastUiPushAt = 0L
        // 流体模式：记下这一行原来的草稿译文（增量翻译的结果），整句译文出来后和它对照，统计「怪草稿」。
        // 这一行已有的草稿译文（流体模式的增量译文，或普通模式的预览译文）：整句重译时当投机解码的猜测。
        val rowDraft = if (!backfill && job.mergedIds.isEmpty()) {
            _state.value.segments.firstOrNull { it.id == job.segmentId }?.takeIf { it.draftTgt }?.tgt
                ?.takeIf { it.isNotBlank() && it != TGT_MERGED && it != TGT_BACKFILL }
        } else null
        val fluidDraft = if (fluid != null) rowDraft else null
        finalTranslating = true
        val translationStartedAt = SystemClock.elapsedRealtime()
        val queuedMs = translationStartedAt - job.finalizedAt
        if (queuedMs > 3000 && !backfill && _state.value.source != LiveSource.FILE) {
            AppLog.d("Live", "翻译排队$tag ${queuedMs}ms segment=${job.segmentId} pending=${translateQueue.pending()}")
        }
        try {
            // 模式/API 地址按入队时快照，避免排队期间切换内置/API 把旧句子发错地方；
            // 本地模型版本和线程跟随当前设置，避免旧任务把刚加载的新模型又换回去。
            val cfg = if (job.settings.llmMode == SettingsData.MODE_API) job.settings
            else job.settings.copy(modelVariant = settings.modelVariant, llmThreads = settings.llmThreads)
            // 只有 API 翻译按设置带上前 N 句原文；内置 Hy-MT2 用官方模板只翻当前句
            // （带前文会把上一句再翻一遍，也更慢，2026-12-09 平板实测）。
            val ctxCount = if (cfg.llmMode == SettingsData.MODE_API) settings.translationContext.coerceIn(0, 3) else 0
            val prevContext = if (ctxCount > 0 && _state.value.sessionId == job.sessionId) {
                val segs = _state.value.segments
                val idx = segs.indexOfLast { it.id == job.segmentId }
                val prior = if (idx > 0) segs.subList((idx - ctxCount).coerceAtLeast(0), idx) else emptyList()
                prior.map { it.src.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            } else ""
            // 按源句长度动态设定 token 上限：短句不给冗余预算，长句充足，同时防止异常复读拖死队列。
            val dynamicMaxTokens = (job.text.length * 3 + 48).coerceIn(64, 280)
            val result = app.llm.translate(
                text = job.text,
                srcLang = job.srcLang,
                target = job.targetLang,
                glossary = job.glossary,
                maxTokens = dynamicMaxTokens,
                // 本地模型使用 0.0f 贪心解码（跳过全词表 top_p 排序与采样，速度最快且译文稳定）。
                temperature = if (cfg.llmMode == SettingsData.MODE_API) 0.1f else 0.0f,
                config = cfg,
                context = prevContext,
                draft = rowDraft,
            ) { piece ->
                val now = SystemClock.elapsedRealtime()
                val isFirst = sb.isEmpty() && firstAt == 0L
                if (isFirst) {
                    firstAt = now
                    if (job.audioEndAt > 0L) {
                        AppLog.d(
                            "Live",
                            "译文首字$tag seg=${job.segmentId} 说完→首字=${now - job.audioEndAt}ms " +
                                "翻译排队=${translationStartedAt - job.finalizedAt}ms 翻译首字=${now - translationStartedAt}ms",
                        )
                        if (liveKind && now - job.audioEndAt > LAG_FIRST_TOKEN_MS) {
                            pausePreviewForLag("说完→译文首字=${now - job.audioEndAt}ms")
                        }
                    }
                    if (job.vadEndWallMs > 0L) {
                        val wall = System.currentTimeMillis()
                        AppLog.d(
                            "Lat",
                            "segId=${job.segmentId} vadEnd=${job.vadEndWallMs} asrDone=${job.asrDoneWallMs} " +
                                "firstToken=$wall finalDone=0",
                        )
                    }
                }
                sb.append(piece)
                // 首字 0ms 立即上屏；后续流式每 45ms 合并刷新一次，减少 Compose 重组开销与 CPU 争抢。
                // 补译可能被实时句打断，翻完才一次写上去。
                if (!backfill && (isFirst || now - lastUiPushAt >= 45L)) {
                    lastUiPushAt = now
                    updateSegment(job.segmentId) { it.copy(tgt = sb.toString(), draftTgt = false) }
                }
            }
            val finalText = result.ifBlank { sb.toString() }.trim()
            if (!translateQueue.tryCommit(entry)) {
                AppLog.d("Live", "补译被打断 seg=${job.segmentId} 用时=${SystemClock.elapsedRealtime() - translationStartedAt}ms，结果丢掉")
                return
            }
            if (sessionReplaced(job.sessionId)) {
                AppLog.d("Live", "新会话已开始，丢掉上一场的译文 seg=${job.segmentId}")
                return
            }
            if (job.audioEndAt > 0L || backfill) {
                val now = SystemClock.elapsedRealtime()
                AppLog.d(
                    "Live",
                    "译文完成$tag seg=${job.segmentId} 说完→完成=${if (job.audioEndAt > 0L) now - job.audioEndAt else -1}ms " +
                        "翻译用时=${now - translationStartedAt}ms 原文${job.text.length}字 译文${finalText.length}字 " +
                        "猜测=${rowDraft?.length ?: 0}字",
                )
            }
            if (fluidDraft != null) {
                AppLog.d("Fluid", "草稿对照 seg=${job.segmentId} 草稿=${fluidDraft.replace('\n', ' ')} ‖ 终稿=${finalText.replace('\n', ' ')}")
            }
            if (job.vadEndWallMs > 0L) {
                AppLog.d(
                    "Lat",
                    "segId=${job.segmentId} vadEnd=${job.vadEndWallMs} asrDone=${job.asrDoneWallMs} " +
                        "firstToken=0 finalDone=${System.currentTimeMillis()}",
                )
            }
            if (finalText.isNotBlank()) {
                updateSegment(job.segmentId) { it.copy(tgt = finalText, draftTgt = false) }
                runCatching {
                    withContext(Dispatchers.IO) { app.db.updateSegmentTranslation(job.segmentId, finalText) }
                }.onFailure { AppLog.e("Live", "保存译文失败", it) }
                // 合并翻译时前面几句的译文在本句里：库里也写上提示，课后「补译」不会把它们再单独翻一遍。
                job.mergedIds.forEach { sid ->
                    updateSegment(sid) { it.copy(tgt = TGT_MERGED, draftTgt = false) }
                    runCatching {
                        withContext(Dispatchers.IO) { app.db.updateSegmentTranslation(sid, TGT_MERGED) }
                    }.onFailure { AppLog.e("Live", "保存合并提示失败", it) }
                }
                if (backfill) {
                    backfillDone.incrementAndGet()
                    AppLog.d("Live", "补译完成 seg=${job.segmentId} 还剩=${translateQueue.backfillCount() - 1}")
                }
                if (firstAt > 0 && liveKind && _state.value.sessionId == job.sessionId) {
                    // 文件是全速转写，排队时间不代表翻译速度；实时模式才显示从说完到首字的端到端延迟。
                    val latencyFrom = if (_state.value.source == LiveSource.FILE) translationStartedAt else job.finalizedAt
                    _state.update { it.copy(lastLatencyMs = firstAt - latencyFrom) }
                }
                // 补译的是早先的句子，自动提问已经过时，不再触发。
                if (!backfill && settings.autoQuestion && settings.assistantEnabled &&
                    _state.value.sessionId == job.sessionId
                ) {
                    maybeEnqueueQuestion(job.segmentId, job.text, finalText, job.courseId)
                }
                if (settings.autoCorrect && settings.llmMode != SettingsData.MODE_API &&
                    _state.value.sessionId == job.sessionId
                ) {
                    scope.launch { maybeCorrect(job.segmentId, job.text) }
                }
            }
        } catch (e: Throwable) {
            if (!translateQueue.tryCommit(entry)) {
                AppLog.d("Live", "补译被打断 seg=${job.segmentId}（${e.javaClass.simpleName}）")
                return
            }
            AppLog.e("Live", "翻译失败$tag segment=${job.segmentId} text=${job.text.take(40)}", e)
            (job.mergedIds + job.segmentId).forEach { sid ->
                updateSegment(sid) {
                    it.copy(
                        tgt = if (it.tgt.isBlank() || it.tgt == "译文中…" || it.draftTgt)
                            "（翻译失败：${e.message?.take(80) ?: "未知错误"}）"
                        else it.tgt,
                        draftTgt = false,
                    )
                }
            }
            if (!backfill && settings.autoQuestion && settings.assistantEnabled &&
                _state.value.sessionId == job.sessionId
            ) {
                maybeEnqueueQuestion(job.segmentId, job.text, "", job.courseId)
            }
        } finally {
            finalTranslating = false
        }
    }

    /** 这句所属的会话已经被新开的一场取代（新会话在启动或在跑）。 */
    private fun sessionReplaced(sessionId: Long): Boolean {
        val st = _state.value
        return (st.running || st.starting) && st.sessionId != sessionId
    }

    /**
     * 正式翻译入队。实时音源走「正在翻 1 句 + 最多等 1 句」：等着的那句和新句合起来短就合并翻译，
     * 否则等着的那句改成待补译（原文照常显示和入库，译文先空着，空闲时补上）。文件转写按顺序全翻。
     */
    private fun enqueueTranslation(job: TranslateJob, live: Boolean) {
        if (!live) {
            translateQueue.offerManual(job)
        } else {
            when (val offer = translateQueue.offerLive(job)) {
                is TranslateQueue.Offer.Queued -> Unit
                is TranslateQueue.Offer.Merged -> {
                    translateMerged.incrementAndGet()
                    val older = offer.older
                    val ids = older.mergedIds + older.segmentId
                    AppLog.d(
                        "Live",
                        "翻译合并 seg=${(ids + job.segmentId).joinToString("+")} 合计${offer.words}词（等着的句子和新句一起翻）",
                    )
                    ids.forEach { sid -> updateSegment(sid) { it.copy(tgt = TGT_MERGED, draftTgt = true) } }
                }
                is TranslateQueue.Offer.Skipped -> {
                    val skipped = offer.skipped
                    val ids = skipped.mergedIds + skipped.segmentId
                    translateSkipped.addAndGet(ids.size)
                    AppLog.d(
                        "Live",
                        "翻译跳过 seg=${ids.joinToString("+")} 原因=后面又说完一句（两句合计${offer.combinedWords}词，太长不合并） " +
                            "待补译=${translateQueue.backfillCount()}",
                    )
                    updateSegment(skipped.segmentId) { it.copy(tgt = TGT_BACKFILL, draftTgt = true) }
                }
            }
            val running = translateQueue.inFlightKind()
            if (running != null && running != TranslateQueue.Kind.BACKFILL && translateQueue.hasWaiting()) {
                pausePreviewForLag("有句子在等翻译")
            }
            if (translateQueue.cancelBackfillForLive { app.llm.cancelTranslation() }) {
                AppLog.d("Live", "实时句到了，取消正在跑的补译 待补译=${translateQueue.backfillCount()}")
            }
        }
        refreshPendingQueue()
        translateSignal.trySend(Unit)
    }

    /** 等着的句子并进新句：原文按顺序接起来，译文写在新句下；排队时间从等得最久的那句算。 */
    private fun mergeTranslateJobs(older: TranslateJob, newer: TranslateJob): TranslateJob {
        val a = older.text.trimEnd()
        val b = newer.text.trimStart()
        val cjk = { c: Char -> c.code in 0x3040..0x30FF || c.code in 0x3400..0x9FFF || c.code in 0xAC00..0xD7AF }
        val sep = if (a.isEmpty() || b.isEmpty() || cjk(a.last()) || cjk(b.first())) "" else " "
        return newer.copy(
            text = a + sep + b,
            finalizedAt = older.finalizedAt,
            mergedIds = older.mergedIds + older.segmentId + newer.mergedIds,
        )
    }

    /** 补译用：多久没人说话了。会话没在跑（已结束/暂停）时视为一直安静；还有句子在等识别时不算安静。 */
    private fun quietForMs(): Long {
        val st = _state.value
        if (!st.running || st.paused) return Long.MAX_VALUE
        if (finalPending.get() > 0) return 0L
        return SystemClock.elapsedRealtime() - lastVoiceAt
    }

    /** 翻译落后（有句子在等，或上一句说完→译文首字太久）：暂停实时预览识别和草稿翻译，把 CPU 留给翻译。 */
    private fun pausePreviewForLag(reason: String) {
        synchronized(lagLock) {
            if (previewPausedForLag || !_state.value.running) return
            previewPausedForLag = true
            lagPausedAt = SystemClock.elapsedRealtime()
        }
        draftGeneration++
        if (draftInFlight.get() > 0 && !finalTranslating) app.llm.cancelTranslation()
        AppLog.d("Live", "翻译落后，暂停预览和草稿 原因=$reason")
    }

    /** 实时翻译队列清空（补译不算）后恢复预览和草稿；[force] 用于会话开始/结束时复位。 */
    private fun maybeResumePreview(force: Boolean = false) {
        val pausedMs: Long
        synchronized(lagLock) {
            if (!previewPausedForLag) return
            if (!force && translateQueue.liveBusy()) return
            previewPausedForLag = false
            pausedMs = SystemClock.elapsedRealtime() - lagPausedAt
        }
        AppLog.d("Live", "翻译跟上了，恢复预览和草稿 暂停了${pausedMs}ms")
    }

    /** 会话结束后在后台继续补译时更新界面状态；全部补完（含手动「补译」）时显示「补译完成」。 */
    private fun updateBackfillStatus() {
        val st = _state.value
        if (st.running || st.starting || !st.status.startsWith("正在补译")) return
        val left = translateQueue.pending() + translateQueue.backfillCount()
        if (left > 0) {
            val text = "正在补译 $left 句…"
            if (st.status != text) _state.update { if (!it.running && it.status.startsWith("正在补译")) it.copy(status = text) else it }
            return
        }
        _state.update { if (!it.running && !it.starting && it.status.startsWith("正在补译")) it.copy(status = "补译完成") else it }
        AppLog.d("Live", "补译全部完成 session=${st.sessionId} 本场已补译=${backfillDone.get()}")
    }

    /** 10 秒状态行里的翻译队列情况。 */
    private fun translateStatusText(): String {
        val kind = when (translateQueue.inFlightKind()) {
            TranslateQueue.Kind.LIVE -> "实时"
            TranslateQueue.Kind.MANUAL -> "手动"
            TranslateQueue.Kind.BACKFILL -> "补译"
            null -> "无"
        }
        return "在翻=$kind 等待=${if (translateQueue.hasWaiting()) 1 else 0} 待补译=${translateQueue.backfillCount()} " +
            "跳过=${translateSkipped.get()} 合并=${translateMerged.get()} 已补译=${backfillDone.get()} " +
            "补译让路=${backfillInterrupted.get()} 预览暂停=${if (previewPausedForLag) "是" else "否"}"
    }

    private suspend fun handleDraft(job: DraftJob) {
        if (job.generation != draftGeneration || draftSuppressed) return
        // 翻译落后、或者翻译模型正在补译时不出草稿。
        if (previewPausedForLag || translateQueue.inFlightKind() != null) return
        // API 模式下草稿会和正式翻译抢同一个接口，容易触发网关空响应/限流，直接跳过。
        if (app.settings.value.llmMode == SettingsData.MODE_API) return
        if (translateQueue.pending() > 0 || finalPending.get() > 0) return
        val sb = StringBuilder()
        var lastUiPushAt = 0L
        backgroundTasks.incrementAndGet()
        draftInFlight.incrementAndGet()
        try {
            app.llm.translate(
                text = job.text,
                srcLang = job.srcLang,
                target = targetLangPref,
                glossary = glossaryText,
                // 草稿只求「先看到大意」：贪心 + 小 token 预算，避免抢走最终翻译的算力。
                maxTokens = DRAFT_MAX_TOKENS,
                temperature = 0.0f,
                allowEmpty = true,
                // 同一句上一版预览译文当投机解码的猜测（预览原文是越说越长的同一句）。
                draft = _state.value.let { st -> st.partialTgt.takeIf { st.partialDraft && it.isNotBlank() } },
            ) { piece ->
                if (job.generation != draftGeneration || job.text != lastPartialText ||
                    translateQueue.pending() > 0 || finalPending.get() > 0
                ) {
                    if (!finalTranslating) app.llm.cancelTranslation()
                    return@translate
                }
                sb.append(piece)
                val now = SystemClock.elapsedRealtime()
                if (lastUiPushAt == 0L || now - lastUiPushAt >= 50L || sb.length >= DRAFT_MAX_CHARS) {
                    lastUiPushAt = now
                    val preview = sb.toString()
                    _state.update {
                        if (it.running && !it.paused) it.copy(partialTgt = preview, partialDraft = true) else it
                    }
                }
                // 草稿够长立刻中止原生推理，不再在后台继续生成消耗 CPU 与占锁。
                if (sb.length >= DRAFT_MAX_CHARS && !finalTranslating) {
                    app.llm.cancelTranslation()
                }
            }
        } catch (_: Throwable) {
        } finally {
            draftInFlight.decrementAndGet()
            backgroundTasks.decrementAndGet()
        }
    }

    private suspend fun maybeCorrect(segmentId: Long, text: String) {
        if (app.settings.value.llmMode == SettingsData.MODE_API) return
        // 同音字校对只对中文有意义；英文等交给翻译模型「校对」只会被翻成中文再被丢掉，白占 CPU。
        if (text.count { it in '\u4E00'..'\u9FFF' } < 2) return
        // 只用本地助教模型校对：以前助教没加载时会借用翻译模型，一次十几秒，期间字幕翻译全得排队
        // （2026-12-09 平板日志：一次校对占了翻译模型 19 秒，下一句翻译排队 6 秒）。
        if (!app.llm.localCorrectorReady()) {
            if (!correctSkipLogged) {
                correctSkipLogged = true
                AppLog.d("Live", "自动校对已开，但本地助教模型没加载，本场跳过校对（不再借用翻译模型）")
            }
            return
        }
        val initial = _state.value
        if (!initial.running || initial.paused) return
        if (translateQueue.pending() > 0 || finalPending.get() > 0) return
        delay(1500)
        val st = _state.value
        if (!st.running || st.paused) return
        if (translateQueue.pending() > 0 || finalPending.get() > 0) return
        val context = st.segments.takeLast(3).joinToString(" / ") { it.src }
        val epoch = translationEpoch
        backgroundTasks.incrementAndGet()
        if (epoch != translationEpoch || translateQueue.pending() > 0 || finalPending.get() > 0) {
            backgroundTasks.decrementAndGet()
            return
        }
        val correctStarted = SystemClock.elapsedRealtime()
        correctInFlight.incrementAndGet()
        val fixed = try {
            app.llm.correct(text, context)
        } finally {
            correctInFlight.decrementAndGet()
            backgroundTasks.decrementAndGet()
        }
        AppLog.d(
            "Live",
            "校对 seg=$segmentId ${SystemClock.elapsedRealtime() - correctStarted}ms 原文${text.length}字 结果=" +
                when (fixed) {
                    null -> "跳过或失败"
                    text -> "无改动"
                    else -> "已改"
                },
        )
        if (fixed == null) return
        if (epoch != translationEpoch) return
        if (fixed == text) return
        val seg = _state.value.segments.firstOrNull { it.id == segmentId } ?: return
        if (seg.src != text) return
        updateSegment(segmentId) { it.copy(src = fixed, corrected = true) }
        runCatching {
            withContext(Dispatchers.IO) { app.db.updateSegmentSource(segmentId, fixed) }
        }.onFailure { AppLog.e("Live", "保存校正文本失败", it) }
    }

    private suspend fun diarize(sessionId: Long, segmentId: Long, samples: FloatArray) {
        if (_state.value.sessionId != sessionId) return
        val emb = speakerEngine.embed(samples) ?: return
        if (_state.value.sessionId != sessionId) return
        speakerMutex.withLock {
            if (_state.value.sessionId != sessionId) return
            var best: LiveSpeaker? = null
            var bestScore = 0.0
            for (s in speakers) {
                val score = Database.cosine(s.embedding, emb)
                if (score > bestScore) {
                    bestScore = score
                    best = s
                }
            }
            val chosen: LiveSpeaker = when {
                best != null && bestScore >= 0.62 -> best!!
                // 短于 0.8 秒的碎片声纹不稳定：优先归到最接近的已有说话人，避免误拆出很多假说话人。
                samples.size < 12800 && best != null -> best!!
                speakers.size >= 6 -> best ?: return
                else -> {
                    val idx = speakers.size
                    val label = "说话人 ${idx + 1}"
                    val color = speakerColors[idx % speakerColors.size]
                    val id = runCatching {
                        withContext(Dispatchers.IO) { app.db.addSpeaker(sessionId, label, color, emb) }
                    }.getOrDefault(-(idx + 1L))
                    // 查库期间可能已经结束并开始了新会话，旧说话人不能追加进新列表。
                    if (_state.value.sessionId != sessionId) return
                    LiveSpeaker(id, label, color, emb).also { speakers += it }
                }
            }
            if (_state.value.sessionId != sessionId) return
            runCatching {
                withContext(Dispatchers.IO) { app.db.setSegmentSpeaker(segmentId, chosen.id) }
            }.onFailure { AppLog.e("Live", "保存说话人失败", it) }
            updateSegment(segmentId) {
                it.copy(speaker = chosen.label, speakerColor = chosen.color, speakerId = chosen.id)
            }
        }
    }

    private fun maybeEnqueueQuestion(
        segmentId: Long,
        src: String,
        tgt: String,
        sessionCourse: Long? = courseId,
    ) {
        if (simulatedSession) return
        val text = tgt.ifBlank { src }.trim()
        if (text.length < 3 || text.length > 90) return
        if (!looksLikeQuestion(src) && !looksLikeQuestion(tgt)) return
        val key = text.replace(Regex("[\\s，。？！,.?!]"), "")
        val now = System.currentTimeMillis()
        val last = askedQuestions[key]
        if (last != null && now - last < 120_000) return
        askedQuestions[key] = now
        enqueueQuestion(segmentId, src, tgt, false, sessionCourse)
    }

    private fun enqueueQuestion(
        segmentId: Long?,
        src: String,
        tgt: String,
        manual: Boolean,
        sessionCourse: Long? = courseId,
    ) {
        val st = _state.value
        val sessionId = st.sessionId ?: return
        if (!st.running && !manual) return
        val localId = nextTempId.decrementAndGet()
        _state.update {
            it.copy(
                questions = listOf(
                    LiveQuestion(localId, null, src, tgt, if (manual) "" else "思考中…", pending = true)
                ) + it.questions
            )
        }
        questionChannel.trySend(
            QuestionJob(localId, sessionId, segmentId, src, tgt, manual, sessionCourse)
        )
    }

    fun ask(text: String) {
        val q = text.trim()
        if (q.isBlank()) return
        enqueueQuestion(null, q, "", true, courseId)
    }

    private suspend fun handleQuestion(job: QuestionJob) {
        if (_state.value.sessionId != job.sessionId) return
        try {
            analysisMutex.withLock {
            if (_state.value.sessionId != job.sessionId) return
            val settings = app.settings.value
            if (!settings.assistantEnabled && !job.manual) {
                // 不能直接返回：卡片会一直转圈。明确告诉用户助教已关闭。
                updateQuestion(job.localId) {
                    it.copy(pending = false, answer = "助教已关闭，可在设置里重新开启。")
                }
                return
            }
            val history = _state.value.segments.takeLast(20)
                .joinToString("\n") { "- ${it.src} / ${it.tgt}" }
            val cid = job.courseId
            var courseCtx = ""
            var materialText = ""
            if (cid != null) {
                val chunks = withContext(Dispatchers.IO) { app.db.topMaterialChunks(cid, job.question, 4) }
                courseCtx = withContext(Dispatchers.IO) { app.db.courseContext(cid) }.trim()
                if (chunks.isNotEmpty()) {
                    materialText = chunks.joinToString("\n") {
                        "[${it.materialName} 第${it.page}页] ${it.text}"
                    }.trim()
                }
            }
            // 三段独立限额：课堂记录保留末尾（最新）2200 字，课件片段独立预留 1600 字，
            // 课程背景 1000 字，避免长课程背景或旧字幕把刚检索到的课件片段裁掉。
            val historyCap = 2200
            val materialCap = 1600
            val ctxCap = 1000
            val trimmed = buildString {
                val h = history.ifBlank { "（暂无）" }
                appendLine("课堂记录：\n${if (h.length > historyCap) h.takeLast(historyCap) else h}")
                if (materialText.isNotBlank()) {
                    appendLine("\n课件片段：\n${if (materialText.length > materialCap) materialText.take(materialCap) else materialText}")
                }
                if (courseCtx.isNotBlank()) {
                    appendLine("\n课程背景：\n${if (courseCtx.length > ctxCap) courseCtx.take(ctxCap) else courseCtx}")
                }
            }
            val prompt = "$trimmed\n\n问题：${job.question}"
            _state.update { it.copy(assistantBusy = true) }
            val sb = StringBuilder()
            val text = try {
                app.llm.analyze(
                    Prompts.QA_SYSTEM, prompt, maxTokens = 420, temperature = 0.3f,
                    // 自动捕获的提问在后台回答，不抢字幕的算力；用户手动提问照常全速。
                    background = !job.manual,
                ) { piece ->
                    sb.append(piece)
                    updateQuestion(job.localId) { it.copy(answer = sb.toString()) }
                }
            } catch (e: Throwable) {
                updateQuestion(job.localId) { it.copy(pending = false, answer = "回答失败：${e.message?.take(80) ?: ""}") }
                _state.update { it.copy(assistantBusy = false) }
                return
            }
            if (text == null) {
                updateQuestion(job.localId) {
                    it.copy(pending = false, answer = "助教模型未就绪。请到设置下载助教模型，或改用 API。")
                }
                _state.update { it.copy(assistantBusy = false) }
                return
            }
            if (text.isBlank()) {
                updateQuestion(job.localId) {
                    it.copy(pending = false, answer = "模型这次没有给出答案。请再试一次，或在设置里换用更大的助教模型 / API。")
                }
                _state.update { it.copy(assistantBusy = false) }
                return
            }
            var source = "综合"
            var answer = text.trim()
            val lines = answer.split("\n")
            val first = lines.firstOrNull()?.trim() ?: ""
            if (first.length <= 24 && listOf("来源", "课堂", "模型", "综合", "记录", "课件").any { it in first }) {
                source = when {
                    "课堂" in first || "记录" in first -> "课堂内容"
                    "课件" in first -> "课件"
                    "模型" in first -> "模型知识"
                    else -> "综合"
                }
                answer = lines.drop(1).joinToString("\n").trim()
            }
            // 小模型有时会把提示词里的课堂记录和问题复述一遍，只保留「答案」之后的内容。
            val answerMarkers = listOf("答案：", "答案:", "Answer:", "Answer：")
            val marker = answerMarkers
                .mapNotNull { m -> answer.lastIndexOf(m).takeIf { it > 0 }?.let { it to m } }
                .maxByOrNull { it.first }
            if (marker != null) {
                val before = answer.substring(0, marker.first)
                if (before.contains("问题") || before.contains("Question", ignoreCase = true)) {
                    answer = answer.substring(marker.first + marker.second.length).trim()
                }
            }
            // 小模型偶尔只回一个来源标签或极短碎片，此时重试一次，要求直接作答。
            val trivial = answer.length < 4 || answer in setOf("课堂内容", "课件", "综合", "模型知识", "Class content")
            if (trivial) {
                val retry = runCatching {
                    app.llm.analyze(
                        "你是课堂助教。只根据给定内容回答，用中文给出 2–4 句直接答案，不要复述记录，不要输出来源标签。",
                        prompt, 320, 0.2f,
                        background = !job.manual,
                    )
                }.getOrNull()
                if (!retry.isNullOrBlank()) answer = retry.trim()
            }
            // 没有课件时模型偶尔会凭空加一行页码引用，去掉。
            if (job.courseId == null) {
                answer = answer.replaceFirst(Regex("^\\s*(第\\s*\\d+\\s*页|Page\\s*\\d+)\\s*\\n+"), "").trim()
            }
            if (answer.isBlank()) answer = text.trim()
            AppLog.d("Assistant", "回答 ${answer.length}字：${answer.take(120).replace("\n", " / ")}")
            val id = runCatching {
                withContext(Dispatchers.IO) {
                    app.db.addQuestion(job.sessionId, job.segmentId, job.question, job.questionTgt, answer, "", source)
                }
            }.onFailure { AppLog.e("Live", "保存问答失败", it) }.getOrNull()
            updateQuestion(job.localId) { it.copy(dbId = id, answer = answer, source = source, pending = false) }
            _state.update { it.copy(assistantBusy = false) }
            scope.launch { translateAnswer(job.sessionId, id, job.localId, answer) }
            }
        } finally {
            // 数据库/取消等异常也要清掉忙碌指示，否则助教侧栏会一直转圈。
            if (_state.value.sessionId == job.sessionId) {
                _state.update { it.copy(assistantBusy = false) }
            }
        }
    }

    private suspend fun translateAnswer(sessionId: Long, dbId: Long?, localId: Long, answer: String) {
        if (_state.value.sessionId != sessionId) return
        val cjk = answer.count { it in '一'..'鿿' }
        if (cjk < answer.length * 0.2) return
        val altTarget = com.localinterpreter.tablet.llm.Langs.resolveTarget("zh", targetLangPref)
        if (altTarget == "zh") return
        if (translateQueue.pending() > 0 || finalPending.get() > 0) return
        delay(1200)
        if (translateQueue.pending() > 0 || finalPending.get() > 0) return
        val epoch = translationEpoch
        try {
            backgroundTasks.incrementAndGet()
            if (epoch != translationEpoch || translateQueue.pending() > 0 || finalPending.get() > 0) {
                backgroundTasks.decrementAndGet()
                return
            }
            val alt = try {
                app.llm.translate(answer, "zh", altTarget, maxTokens = 400, temperature = 0.2f).trim()
            } finally {
                backgroundTasks.decrementAndGet()
            }
            if (epoch != translationEpoch) return
            if (_state.value.sessionId != sessionId) return
            if (alt.isNotBlank()) {
                updateQuestion(localId) { it.copy(answerAlt = alt) }
                if (dbId != null && dbId > 0) {
                    runCatching {
                        withContext(Dispatchers.IO) { app.db.updateQuestionAlt(dbId, alt) }
                    }.onFailure { AppLog.e("Live", "保存英文答案失败", it) }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private suspend fun maybeSummarize() {
        val settings = app.settings.value
        if (!settings.assistantEnabled || simulatedSession) return
        if (_state.value.assistantBusy) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSummaryAt < 60_000) return
        val sessionAtStart = _state.value.sessionId ?: return
        val segmentsAtStart = _state.value.segments
        if (segmentsAtStart.size < 3) return
        if (segmentsAtStart.size - summaryIndex < 3) return
        if (_state.value.speaking || translateQueue.pending() > 0 || finalPending.get() > 0) return
        analysisMutex.withLock {
            if (!_state.value.running || _state.value.sessionId != sessionAtStart) return
            val segments = _state.value.segments
            val start = summaryIndex.coerceAtMost(max(0, segments.size - 8))
            val recent = segments.drop(start)
            if (recent.size < 3) return
            val lines = recent.joinToString("\n") { "- 原文：${it.src}\n  译文：${it.tgt}" }
            val previous = _state.value.summary
            val prompt = if (previous.isBlank()) "课堂字幕（按时间顺序）：\n$lines"
            else "上一版要点：\n$previous\n\n最近的字幕：\n$lines"
            _state.update { it.copy(assistantBusy = true) }
            val sb = StringBuilder()
            try {
                val text = app.llm.analyze(
                    Prompts.SUMMARY_SYSTEM, prompt, maxTokens = 300, temperature = 0.3f, background = true,
                ) { piece ->
                    sb.append(piece)
                    if (_state.value.sessionId == sessionAtStart) {
                        _state.update { it.copy(summary = sb.toString()) }
                    }
                }
                if (!text.isNullOrBlank()) {
                    if (_state.value.sessionId != sessionAtStart) return
                    _state.update { it.copy(summary = text.trim()) }
                    summaryIndex = segments.size
                    lastSummaryAt = now
                    runCatching {
                        withContext(Dispatchers.IO) { app.db.addSummary(sessionAtStart, text.trim()) }
                    }.onFailure { AppLog.e("Live", "保存要点失败", it) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.e("Live", "生成要点失败", t)
                if (_state.value.sessionId == sessionAtStart) {
                    lastSummaryAt = now
                }
            } finally {
                if (_state.value.sessionId == sessionAtStart) {
                    _state.update { it.copy(assistantBusy = false) }
                }
            }
        }
    }

    fun recap(minutes: Int = 5) {
        scope.launch {
            val st = _state.value
            val sessionAtStart = st.sessionId ?: return@launch
            if (st.assistantBusy || st.segments.isEmpty()) return@launch
            val cutoff = st.segments.lastOrNull()?.t1?.minus(minutes * 60.0)
            val items = st.segments.filter { cutoff == null || it.t1 >= cutoff }.takeLast(12)
                .ifEmpty { st.segments.takeLast(10) }
            if (items.isEmpty()) return@launch
            analysisMutex.withLock {
                if (_state.value.sessionId != sessionAtStart) return@launch
                _state.update { it.copy(assistantBusy = true) }
                val body = items.joinToString("\n") { "- ${it.src} / ${it.tgt}" }
                val sb = StringBuilder()
                try {
                    val result = app.llm.analyze(Prompts.RECAP_SYSTEM, "课堂内容：\n$body", 340, 0.3f) { piece ->
                        sb.append(piece)
                        if (_state.value.sessionId == sessionAtStart) {
                            _state.update { it.copy(summary = sb.toString()) }
                        }
                    }
                    val finalText = (result ?: sb.toString()).trim()
                    if (finalText.isNotBlank() && _state.value.sessionId == sessionAtStart) {
                        _state.update { it.copy(summary = finalText) }
                        runCatching {
                            withContext(Dispatchers.IO) { app.db.addSummary(sessionAtStart, finalText) }
                        }
                    } else if (result == null && _state.value.sessionId == sessionAtStart && _state.value.summary.isBlank()) {
                        _state.update { it.copy(summary = "助教模型未就绪，请到设置下载助教模型或配置 API。") }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    AppLog.e("Live", "最近总结失败", t)
                    if (_state.value.sessionId == sessionAtStart && _state.value.summary.isBlank()) {
                        _state.update { it.copy(summary = "总结失败：${t.message?.take(60) ?: "未知错误"}") }
                    }
                } finally {
                    if (_state.value.sessionId == sessionAtStart) {
                        _state.update { it.copy(assistantBusy = false) }
                    }
                }
            }
        }
    }

    /**
     * 麦克风路由变化（插拔耳机、蓝牙切换、AUDIO_BECOMING_NOISY）后重建采集对象。
     * 方法本身串行执行，短时间内多次事件只重建一次。
     */
    @Volatile private var routeRestarting = false
    private suspend fun restartMicCapture(reason: String) {
        if (routeRestarting) return
        val st = _state.value
        val old = capture
        if (!st.running || st.stopping || st.paused || st.source != LiveSource.MIC || old == null) return
        routeRestarting = true
        try {
            val ctx = app.applicationContext
            val channel = audioChannel ?: return
            AppLog.d("Live", "麦克风路由变化（$reason），重建采集")
            runCatching { old.stop() }
            if (!_state.value.running || _state.value.stopping || audioChannel !== channel) return
            val fresh = com.localinterpreter.tablet.audio.MicCapture(
                ctx,
                { frames -> offerFrames(channel, frames) },
                { message ->
                    scope.launch {
                        if (_state.value.running) {
                            _state.update { it.copy(error = message) }
                        }
                    }
                },
            )
            fresh.start()
            // 防止重建期间 stop() 已结束会话，避免泄漏一个正在后台录音的 AudioRecord。
            if (!_state.value.running || _state.value.stopping || audioChannel !== channel) {
                runCatching { fresh.stop() }
                return
            }
            capture = fresh
            AppLog.d("Live", "麦克风采集已重建")
        } catch (t: Throwable) {
            AppLog.e("Live", "重建麦克风失败", t)
            _state.update { it.copy(error = "麦克风切换后无法继续录音：${t.message?.take(80) ?: ""}") }
        } finally {
            routeRestarting = false
        }
    }

    fun pause() {
        val st = _state.value
        if (!st.running || st.paused) return
        _state.update { it.copy(paused = true, status = "已暂停", speaking = false) }
        (capture as? FileAudioCapture)?.setPaused(true)
        draftGeneration++
        translationEpoch++
        if (draftInFlight.get() > 0 && !finalTranslating) app.llm.cancelTranslation()
    }

    fun resume() {
        val st = _state.value
        if (!st.running || !st.paused) return
        _state.update { it.copy(paused = false, status = "继续中") }
        (capture as? FileAudioCapture)?.setPaused(false)
    }

    fun stop() {
        val st = _state.value
        if (!st.running && !st.starting) return
        if (stopping) return
        stopping = true
        if (st.starting && st.sessionId == null) {
            startToken++
            startJob?.cancel()
            startJob = null
            runCatching { routeMonitor?.stop() }
            routeMonitor = null
            runCatching { capture?.stop() }
            capture = null
            partialInFlight = false
            _state.update {
                it.copy(
                    starting = false, running = false, stopping = false,
                    status = "已结束", audioLevel = 0f, speaking = false,
                )
            }
            stopping = false
            return
        }
        val stopJob = scope.launch {
          try {
            _state.update { it.copy(stopping = true, status = "正在收尾…") }
            app.llm.cancelAssistant()
            runCatching { routeMonitor?.stop() }
            routeMonitor = null
            runCatching { capture?.stop() }
            capture = null
            audioChannel?.close()
            audioChannel = null
            // 正常情况下 stop() 会关闭音频通道让 processAudio 退出；极端情况下卡在原生 VAD/解码里，
            // 不能无限等，否则界面会永远停在「正在收尾…」。
            val joined = withTimeoutOrNull(15_000) { sessionJob?.join(); true } ?: false
            if (!joined) AppLog.e("Live", "等待音频处理线程超时，继续收尾")
            sessionJob = null
            vad = null
            val deadline = SystemClock.elapsedRealtime() + 25_000
            while ((finalPending.get() > 0 || translateQueue.pending() > 0) && SystemClock.elapsedRealtime() < deadline) {
                delay(120)
            }
            val sid = _state.value.sessionId
            AppLog.d(
                "Live",
                "结束会话 id=$sid segments=${_state.value.segments.size} pendingFinal=${finalPending.get()} " +
                    "pendingTranslate=${translateQueue.pending()} 跳过=${translateSkipped.get()} 合并=${translateMerged.get()} " +
                    "已补译=${backfillDone.get()} 补译让路=${backfillInterrupted.get()} 待补译=${translateQueue.backfillCount()} " +
                    thermalText,
            )
            if (sid != null) {
                val segments = _state.value.segments
                val first = segments.firstOrNull { it.id > 0 }
                val busy = finalPending.get() > 0 || translateQueue.pending() > 0
                if (first == null) {
                    if (busy) {
                        // 还有识别/翻译在途，保留课次，避免后续字幕写进已删除的会话。
                        runCatching {
                            withContext(Dispatchers.IO) { app.db.endSession(sid, "", _state.value.summary, "finished") }
                        }.onFailure { AppLog.e("Live", "结束空课次写入失败", it) }
                    } else {
                        runCatching {
                            withContext(Dispatchers.IO) { app.repo.deleteSession(sid, force = true) }
                        }.onFailure { AppLog.e("Live", "清理空课次失败", it) }
                    }
                } else {
                    val title = if (first.tgt.isNotBlank() && !first.tgt.startsWith("（")) first.tgt.take(40) else first.src.take(40)
                    runCatching {
                        withContext(Dispatchers.IO) {
                            app.db.endSession(sid, title, _state.value.summary, "finished")
                        }
                    }.onFailure { AppLog.e("Live", "结束会话写入失败", it) }
                }
            }
            draftGeneration++
            translationEpoch++
            partialInFlight = false
            if (backgroundTasks.get() > 0 && !finalTranslating) app.llm.cancelTranslation()
            val finishedSid = sid
            maybeResumePreview(force = true)
            // 没补完的句子在后台接着补（翻译协程见会话已结束就不再等安静），界面显示进度。
            val leftToFill = translateQueue.backfillCount()
            if (leftToFill > 0) AppLog.d("Live", "会话结束，后台继续补译 $leftToFill 句")
            _state.update {
                it.copy(
                    running = false, starting = false, stopping = false, paused = false,
                    status = if (leftToFill > 0) "正在补译 $leftToFill 句…" else "已结束",
                    speaking = false, audioLevel = 0f,
                    partialSrc = "", partialTgt = "", partialDraft = false,
                )
            }
            translateSignal.trySend(Unit)
            stopping = false
            if (finishedSid != null) {
                scope.launch { postProcess(finishedSid) }
            }
          } catch (t: Throwable) {
            AppLog.e("Live", "结束会话异常", t)
            _state.update {
                it.copy(
                    running = false, starting = false, stopping = false, paused = false,
                    status = "已结束（收尾异常）", speaking = false, audioLevel = 0f,
                    partialSrc = "", partialTgt = "", partialDraft = false,
                    error = "结束会话时出错：${t.message?.take(80) ?: "未知错误"}",
                )
            }
          }
        }
        stopJob.invokeOnCompletion {
            stopping = false
            _state.update { if (it.stopping) it.copy(stopping = false) else it }
        }
    }

    private suspend fun postProcess(sessionId: Long) {
        if (simulatedSession) {
            // 先等后台补译做完（最多 10 分钟），日志里能看到补译是否全部完成。
            val fillDeadline = SystemClock.elapsedRealtime() + 600_000
            while (translateQueue.backfillCount() > 0 && !_state.value.running && !_state.value.starting &&
                SystemClock.elapsedRealtime() < fillDeadline
            ) {
                delay(500)
            }
            AppLog.d("Bench", "模拟场次补译 剩余=${translateQueue.backfillCount()} 已补译=${backfillDone.get()}")
            // 调试用的模拟场次：不做课后总结，直接删掉这个课次和它的录音，不留在课程记录里。
            runCatching { withContext(Dispatchers.IO) { app.repo.deleteSession(sessionId, force = true) } }
                .onSuccess { AppLog.d("Bench", "模拟场次已删除 id=$sessionId") }
                .onFailure { AppLog.e("Bench", "删除模拟场次失败 id=$sessionId", it) }
            return
        }
        try {
            if (_state.value.running || _state.value.starting) return
            val settings = app.settings.value
            val apiReady = settings.analysisMode == SettingsData.MODE_API &&
                (settings.analysisBaseUrl.ifBlank { settings.apiBaseUrl }).isNotBlank() &&
                (settings.analysisModel.ifBlank { settings.apiModel }).isNotBlank()
            val assistantReady = app.models.assistantReady(settings.assistantVariant) || apiReady
            if (!assistantReady) return
            val assistant = CourseAssistant(app)
            val sessionCourseId = withContext(Dispatchers.IO) { app.db.getSession(sessionId)?.courseId }
            val count = withContext(Dispatchers.IO) { app.db.listSegments(sessionId).size }
            if (count >= 3 && !_state.value.running && !_state.value.starting) {
                val summary = assistant.summarizeSession(sessionId)
                if (summary.isNotBlank()) {
                    withContext(Dispatchers.IO) { app.db.updateSessionSummary(sessionId, summary) }
                    _state.update { if (it.sessionId == sessionId) it.copy(summary = summary) else it }
                }
                if (!_state.value.running && !_state.value.starting) {
                    val title = assistant.titleFor(sessionId)
                    if (title.isNotBlank()) withContext(Dispatchers.IO) { app.db.updateSessionTitleIfNotUser(sessionId, title) }
                }
            }
            val cid = sessionCourseId
            if (cid != null && settings.autoTerms && !_state.value.running && !_state.value.starting) {
                val pairs = assistant.extractTerms(sessionId)
                if (pairs.isNotEmpty()) {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val existing = app.db.listGlossary(cid).map { it.term }.toSet()
                            pairs.filter { it.first !in existing }.take(8).forEach {
                                app.db.addGlossary(cid, it.first, it.second)
                            }
                        }
                    }.onFailure { AppLog.e("Live", "保存自动术语失败", it) }
                }
            }
            if (settings.cloudAutoSync && settings.cloudSyncUrl.isNotBlank()) {
                app.cloudSync.syncNow()
            }
        } catch (_: Throwable) {
        }
    }

    fun restoreInterrupted(sessionId: Long) {
        if (_state.value.running || _state.value.starting || _state.value.sessionId != null) return
        startWorkers()
        try {
            val session = app.db.getSession(sessionId) ?: return
            if (System.currentTimeMillis() - session.startedAt > 24L * 3600 * 1000) return
            val segs = app.db.listSegments(sessionId)
            if (segs.isEmpty()) return
            val speakers = app.db.listSpeakers(sessionId).associateBy { it.id }
            val bookmarkedIds = app.db.listBookmarks(sessionId).map { it.segmentId }.toSet()
            val questions = app.db.listQuestions(sessionId).map { q ->
                LiveQuestion(
                    id = q.id,
                    dbId = q.id,
                    question = q.question,
                    questionTgt = q.questionTgt,
                    answer = q.answer,
                    answerAlt = q.answerAlt,
                    source = q.source,
                    pending = false,
                )
            }
            val summary = app.db.latestSummary(sessionId)?.content ?: session.summary
            this.courseId = session.courseId
            this.sourceLangPref = session.sourceLang
            this.targetLangPref = session.targetLang
            this.glossaryText = if (session.courseId != null) app.db.glossaryPrompt(session.courseId) else ""
            this.speakers.clear()
            val embeddings = app.db.speakerEmbeddings(sessionId).toMap()
            this.speakers.addAll(
                app.db.listSpeakers(sessionId).mapNotNull { sp ->
                    val emb = embeddings[sp.id]
                    if (emb != null) LiveSpeaker(sp.id, sp.label, sp.color, emb) else null
                }
            )
            val restoredSource = LiveSource.entries.firstOrNull { it.id == session.audioSource } ?: LiveSource.MIC
            val restored = LiveState(
                running = false,
                starting = false,
                paused = false,
                sessionId = sessionId,
                courseId = session.courseId,
                source = restoredSource,
                startedAt = session.startedAt,
                segments = segs.map { g ->
                    val sp = g.speakerId?.let { speakers[it] }
                    LiveSegment(
                        id = g.id,
                        t0 = g.t0,
                        t1 = g.t1,
                        srcLang = g.srcLang,
                        src = g.srcText,
                        tgt = if (g.tgtText.isBlank()) "（未翻译，点「补译」）" else g.tgtText,
                        speaker = sp?.label,
                        speakerColor = sp?.color,
                        lowConfidence = g.lowConfidence,
                        audioPath = g.audioPath,
                        speakerId = g.speakerId,
                        bookmarked = g.id in bookmarkedIds,
                    )
                },
                summary = summary,
                questions = questions,
                status = "上次会话未正常结束，记录已恢复",
            )
            synchronized(sessionStartLock) {
                if (_state.value.running || _state.value.starting || _state.value.sessionId != null) return
                _state.value = restored
            }
            AppLog.d("Live", "恢复未结束会话 id=$sessionId segments=${segs.size}")
        } catch (t: Throwable) {
            AppLog.e("Live", "恢复会话失败 id=$sessionId", t)
        }
    }

    fun retranslateMissing() {
        val st = _state.value
        if (st.running || st.starting || translateQueue.pending() > 0) return
        val sid = st.sessionId ?: return
        val missing = st.segments.filter {
            it.id > 0 && (it.tgt.isBlank() || it.tgt.startsWith("（翻译失败") || it.tgt.startsWith("（未翻译") ||
                it.tgt == TGT_BACKFILL)
        }
        if (missing.isEmpty()) return
        // 还在后台补译队列里的同一句交给这次手动补译，别翻两遍。
        val missingIds = missing.map { it.id }.toSet()
        translateQueue.removeBackfill { it.sessionId == sid && it.segmentId in missingIds }
        val config = app.settings.value
        val target = config.targetLang.ifBlank { targetLangPref }
        missing.forEach { seg ->
            updateSegment(seg.id) { it.copy(tgt = "译文中…", draftTgt = false) }
            translateQueue.offerManual(
                TranslateJob(
                    sid, seg.id, seg.src, seg.srcLang.ifBlank { guessLanguage(seg.src) },
                    SystemClock.elapsedRealtime(), target, glossaryText, courseId, config,
                )
            )
        }
        translateSignal.trySend(Unit)
        refreshPendingQueue()
        draftGeneration++
        translationEpoch++
        _state.update { it.copy(status = "正在补译 ${missing.size} 句…") }
    }

    fun clear() {
        synchronized(sessionStartLock) {
            if (_state.value.running || _state.value.starting || _state.value.stopping) return
            _state.value = LiveState()
        }
        lastPartialText = ""
        lastPartialAt = 0
        lastDraftAt = 0
    }

    fun dismissError() {
        _state.update { if (it.error == null) it else it.copy(error = null) }
    }

    /** 模型自检会另开一个 SenseVoice 实例；先释放主流程缓存的识别器，避免同时占用两份内存。 */
    fun releaseAsrCache() {
        if (_state.value.running || _state.value.starting) return
        asr.release()
    }

    /**
     * 系统内存紧张时调用：先丢掉非必要的声纹模型；如果正在录音且内存极低，
     * 再把助教模型卸载（下次提问会重新加载）。界面会说明降级了什么。
     */
    fun onMemoryPressure(level: Int) {
        val running = _state.value.running
        // level 20（TRIM_MEMORY_UI_HIDDEN）只是界面转到后台（锁屏、切应用），不是内存紧张：
        // 以前 20 ≥ 15 被当成「内存极低」，一切到后台就把声纹和助教模型卸掉了（2026-12-09 日志 20:48:03）。
        // 真正的内存紧张：前台 RUNNING_LOW(10)/RUNNING_CRITICAL(15)；后台缓存 BACKGROUND(40) 及以上。
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            AppLog.d("Memory", "界面转到后台（level=$level），不释放模型")
            return
        }
        val background = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        val releaseSpeaker = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        // 正在同传时后台级别只有 COMPLETE(80) 才卸助教；没在同传时后台级别直接卸掉，下次用到再加载。
        val releaseAssistant = if (background) {
            !running || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        } else {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        }
        if (releaseSpeaker) {
            runCatching { speakerEngine.release() }
            AppLog.d("Memory", "内存紧张（level=$level），已释放声纹模型")
        }
        if (releaseAssistant) {
            app.llm.unloadAssistant()
            AppLog.d("Memory", "内存极低（level=$level），已释放助教模型")
            if (running) {
                _state.update {
                    it.copy(error = "设备内存不足：已释放助教模型，问答可能变慢；建议改用轻量模型或结束其它应用")
                }
            }
        }
    }

    /** 前台服务/权限等启动失败时，把错误显示到主界面。 */
    fun reportError(message: String) {
        _state.update {
            it.copy(starting = false, running = false, stopping = false, status = "已结束", error = message)
        }
    }

    fun bookmark(): Boolean {
        val st = _state.value
        val sid = st.sessionId ?: return false
        val seg = st.segments.lastOrNull { it.id > 0 } ?: return false
        if (!seg.bookmarked) {
            _state.update { cur ->
                cur.copy(segments = cur.segments.map {
                    if (it.id == seg.id) it.copy(bookmarked = true) else it
                })
            }
            scope.launch(Dispatchers.IO) {
                runCatching { app.db.addBookmark(sid, seg.id) }
                    .onFailure { AppLog.e("Live", "保存标记失败", it) }
            }
        }
        return true
    }

    /** 切换单句的书签状态；返回切换后的状态（true=已标记，false=已取消），找不到句子返回 null。 */
    fun toggleBookmarkSegment(segmentId: Long): Boolean? {
        val st = _state.value
        val sid = st.sessionId ?: return null
        val seg = st.segments.firstOrNull { it.id == segmentId && it.id > 0 } ?: return null
        val next = !seg.bookmarked
        _state.update { cur ->
            cur.copy(segments = cur.segments.map {
                if (it.id == seg.id) it.copy(bookmarked = next) else it
            })
        }
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (next) app.db.addBookmark(sid, seg.id) else app.db.removeBookmark(sid, seg.id)
            }.onFailure { AppLog.e("Live", "更新标记失败", it) }
        }
        return next
    }

    fun updateAssistantEnabled(enabled: Boolean) {
        app.settings.update { it.copy(assistantEnabled = enabled) }
    }

    fun renameSpeaker(speakerId: Long, label: String) {
        val clean = label.trim()
        if (clean.isBlank()) return
        scope.launch(Dispatchers.IO) {
            runCatching { app.db.renameSpeaker(speakerId, clean) }
                .onFailure { AppLog.e("Live", "重命名说话人失败", it) }
            val old = speakers.firstOrNull { it.id == speakerId }?.label
            speakers.indexOfFirst { it.id == speakerId }.takeIf { it >= 0 }?.let { idx ->
                speakers[idx] = speakers[idx].copy(label = clean)
            }
            _state.update { st ->
                st.copy(segments = st.segments.map {
                    if (it.speakerId == speakerId || (old != null && it.speaker == old)) {
                        it.copy(speaker = clean)
                    } else it
                })
            }
        }
    }

    /** 课中/课后单句快速重译（可带入最新术语表与目标语言）。 */
    fun retranslateSegment(segmentId: Long): Boolean {
        val st = _state.value
        val sid = st.sessionId ?: return false
        val seg = st.segments.lastOrNull { it.id == segmentId } ?: return false
        if (seg.src.isBlank() || seg.id <= 0) return false
        val config = app.settings.value
        val target = config.targetLang.ifBlank { targetLangPref }
        updateSegment(seg.id) { it.copy(tgt = "译文中…", draftTgt = false) }
        translateQueue.offerManual(
            TranslateJob(
                sid, seg.id, seg.src, seg.srcLang.ifBlank { guessLanguage(seg.src) },
                SystemClock.elapsedRealtime(), target, glossaryText, courseId, config,
            )
        )
        translateSignal.trySend(Unit)
        refreshPendingQueue()
        draftGeneration++
        translationEpoch++
        return true
    }

    /** 修正单句识别原文并立即保存、触发重新翻译。 */
    fun editAndRetranslateSegment(segmentId: Long, newSource: String): Boolean {
        val clean = newSource.trim()
        if (clean.isBlank()) return false
        val st = _state.value
        val sid = st.sessionId ?: return false
        val seg = st.segments.lastOrNull { it.id == segmentId } ?: return false
        if (seg.id <= 0) return false
        val lang = seg.srcLang.ifBlank { guessLanguage(clean) }
        updateSegment(seg.id) { it.copy(src = clean, tgt = "译文中…", corrected = true, draftTgt = false) }
        scope.launch(Dispatchers.IO) {
            runCatching { app.db.updateSegmentSource(seg.id, clean) }
                .onFailure { AppLog.e("Live", "保存修改原文失败", it) }
        }
        val config = app.settings.value
        val target = config.targetLang.ifBlank { targetLangPref }
        translateQueue.offerManual(
            TranslateJob(
                sid, seg.id, clean, lang, SystemClock.elapsedRealtime(),
                target, glossaryText, courseId, config,
            )
        )
        translateSignal.trySend(Unit)
        refreshPendingQueue()
        draftGeneration++
        translationEpoch++
        return true
    }

    /** 同传进行中向当前绑定课程快速添加术语，立即刷新内存术语表，下一句翻译立刻生效。 */
    fun addLiveGlossaryTerm(term: String, translation: String, onDone: (Boolean) -> Unit = {}) {
        val cid = courseId ?: _state.value.courseId
        val cleanTerm = term.trim()
        val cleanTrans = translation.trim()
        if (cid == null || cleanTerm.isBlank() || cleanTrans.isBlank()) {
            onDone(false)
            return
        }
        scope.launch(Dispatchers.IO) {
            val ok = runCatching {
                app.db.addGlossary(cid, cleanTerm, cleanTrans)
                glossaryText = app.db.glossaryPrompt(cid)
            }.onFailure { AppLog.e("Live", "实时添加术语失败", it) }.isSuccess
            withContext(Dispatchers.Main) { onDone(ok) }
        }
    }

    private fun updateSegment(id: Long, block: (LiveSegment) -> LiveSegment) {
        _state.update { st ->
            val idx = st.segments.indexOfLast { it.id == id }
            if (idx < 0) return@update st
            val updated = block(st.segments[idx])
            if (updated == st.segments[idx]) return@update st
            val copy = st.segments.toMutableList()
            copy[idx] = updated
            st.copy(segments = copy)
        }
    }

    private fun updateQuestion(localId: Long, block: (LiveQuestion) -> LiveQuestion) {
        _state.update { st ->
            val idx = st.questions.indexOfFirst { it.id == localId }
            if (idx < 0) return@update st
            val copy = st.questions.toMutableList()
            copy[idx] = block(copy[idx])
            st.copy(questions = copy)
        }
    }

    private fun guessLanguage(text: String): String =
        com.localinterpreter.tablet.llm.Langs.guessLanguage(text)

    // ───────────────────────── 流体模式走 Rust 核心 ─────────────────────────

    /** 日志里带的一小段原文/译文：只有可调试安装包才写字，正式包只记字数（不记录课堂内容）。 */
    private fun peek(text: String): String = if (debugBuild) text else "(${text.length}字)"

    /** 加载（或沿用）Rust 核心的模型。null = 包里没带 Rust 核心或加载失败（原因写进日志）。 */
    private fun rustEngine(): RustFluidEngine? = synchronized(rustLoadLock) {
        val engine = RustFluid.engine ?: run {
            AppLog.e("RustFluid", "Rust 核心不可用（liblocal_interpreter_core.so 或 JNA 没打进包里）")
            return null
        }
        val s = app.settings.value
        val variant = app.llm.debugVariant ?: s.modelVariant
        val config = RustFluidConfig(
            libDir = app.applicationInfo.nativeLibraryDir,
            streamingAsrDir = app.models.streamingAsrDir().absolutePath,
            streamingAsrThreads = fluidAsrThreads.value,
            vadModel = app.models.sileroVad.absolutePath,
            pauseMs = s.pauseMs,
            senseVoiceModel = app.models.senseVoiceModel().absolutePath,
            senseVoiceTokens = app.models.senseVoiceTokens().absolutePath,
            senseVoiceThreads = s.asrThreads,
            translatorModel = app.models.translatorModel(variant).absolutePath,
            translatorThreads = s.llmThreads,
        )
        val started = SystemClock.elapsedRealtime()
        try {
            val backend = engine.load(config)
            rustLoaded = true
            AppLog.d(
                "RustFluid",
                "Rust 核心模型就绪 用时=${SystemClock.elapsedRealtime() - started}ms 翻译模型=$variant " +
                    "翻译线程=${s.llmThreads} 识别线程=${s.asrThreads} 流式识别线程=${fluidAsrThreads.value} 计算设备=$backend",
            )
            engine
        } catch (t: Throwable) {
            AppLog.e("RustFluid", "Rust 核心加载失败", t)
            null
        }
    }

    /** 关掉流体模式时释放 Rust 核心加载的模型（光翻译模型就约 1.1GB）；同传进行中就先留着，下次关的时候再放。 */
    private fun releaseRustEngine() {
        synchronized(rustLoadLock) {
            val st = _state.value
            if (!rustLoaded || st.running || st.starting || st.stopping) return
            RustFluid.engine?.unload()
            rustLoaded = false
            AppLog.d("RustFluid", "流体模式关了，释放 Rust 核心的模型")
        }
    }

    /** 这一场会不会走 Rust 核心（流体模式能开、Rust 开关开着、包里带了 Rust 核心、不是文件转写）。 */
    private fun rustFluidPlanned(source: LiveSource): Boolean =
        source != LiveSource.FILE && fluidUsable() && fluidRust.value && RustFluid.engine != null

    /** 开一场走 Rust 核心的流体模式。null = 用不了（界面上提示），本场退回 App 自己的流体模式。 */
    private fun startRustFluid(sessionId: Long, noiseFloor: Float?, timeOffset: () -> Double): RustLive? {
        val engine = rustEngine() ?: run {
            _state.update {
                if (it.sessionId == sessionId) it.copy(error = "流体模式（Rust）：Rust 核心不可用或模型加载失败，本场按 App 自己的流程") else it
            }
            return null
        }
        // App 自己的流式识别模型这场用不上，先释放（约 170MB）；退回 Kotlin 流程或下次关掉开关时会重新加载。
        synchronized(fluidModelLock) {
            if (fluid == null) {
                fluidRecognizer?.release()
                fluidRecognizer = null
            }
        }
        val rl = RustLive(sessionId, timeOffset)
        try {
            rl.session = engine.start(
                RustFluidOptions(
                    sourceLang = sourceLangPref.takeIf { it != "auto" },
                    targetLang = targetLangPref.takeIf { it != "auto" },
                    terms = RustFluid.parseGlossary(glossaryText),
                    noiseFloor = noiseFloor,
                    tune = fluidTune.value,
                    guess = app.llm.speculative,
                ),
                rl,
            )
        } catch (t: Throwable) {
            AppLog.e("RustFluid", "Rust 流体会话启动失败", t)
            rl.cancel()
            return null
        }
        _state.update { if (it.sessionId == sessionId) it.copy(fluid = true) else it }
        AppLog.d(
            "RustFluid",
            "流体模式走 Rust 核心 session=$sessionId 第二版改进=${fluidTune.value} 投机解码=${app.llm.speculative} " +
                "术语=${RustFluid.parseGlossary(glossaryText).size}条 底噪=${noiseFloor ?: "未校准"}",
        )
        return rl
    }

    /**
     * 一场走 Rust 核心的流体模式。Rust 的线程把事件交进 [events]，一个协程按顺序处理（更新界面、写库），
     * 所以每句「临时行 → 入库 → 整句译文」不会乱序。日志的写法和 App 自己的流体模式一样，方便对比：
     * 「说出→原文/译文上屏」「说完→上屏/完成」都按采集到的最新样本算（含没处理的积压）。
     */
    private inner class RustLive(val sessionId: Long, private val timeOffset: () -> Double) : RustFluidEvents {
        lateinit var session: RustFluidSession
        private val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)
        private val consumer = scope.launch(Dispatchers.Default) {
            for (e in events) {
                try {
                    e()
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    AppLog.e("RustFluid", "处理事件失败", t)
                }
            }
        }
        /** 推进 Rust 的样本里不是采集来的那部分（暂停时补的静音）。 */
        private val injected = java.util.concurrent.atomic.AtomicLong(0)
        /** 音频协程里用：上次更新电平的时刻。 */
        private var levelAt = 0L

        // 以下只在 consumer 协程里读写。
        /** 屏幕上流式原文属于第几句。 */
        private var shown = -1L
        /** 已经切走（或当杂音丢掉）的最后一句。 */
        private var endedUpTo = -1L
        private var loggedWords = 0
        /** 句号 → 字幕行 id（临时行是负数，入库后换成库里的 id）。 */
        private val rows = HashMap<Long, Long>()
        private val spans = HashMap<Long, Pair<Double, Double>>()
        private val ends = HashMap<Long, Long>()
        private val done = HashSet<Long>()

        /** 采集到的最新样本，换成 Rust 的样本坐标（Rust 从第一个推进去的样本数起）。 */
        private fun nowAt(): Long = capturedSamples.get() - notFedSamples.get() + injected.get()
        private fun since(sample: Long): Long = (nowAt() - sample).coerceAtLeast(0L) / 16

        fun push(frames: FloatArray) {
            session.push(frames)
            val now = SystemClock.elapsedRealtime()
            if (now - levelAt >= 250L) {
                levelAt = now
                val level = rms(frames)
                _state.update {
                    if (it.sessionId == sessionId) it.copy(audioLevel = level, speaking = it.partialSrc.isNotEmpty()) else it
                }
            }
        }

        /** 暂停：补 1 秒静音，让 Rust 那边把说到一半的这句切出来。 */
        fun pause() {
            injected.addAndGet(16_000)
            session.push(FloatArray(16_000))
        }

        /** 输入结束：等 Rust 翻完最后一句、事件都处理完。 */
        suspend fun finish() {
            val line = withContext(Dispatchers.IO) {
                runCatching { session.finish() }.getOrElse { "收尾失败：${it.message}" }
            }
            events.close()
            consumer.join()
            val open = rows.count { (s, id) -> id < 0 || s !in done }
            AppLog.d("RustFluid", "结束 $line 没等到句末结果的句子=$open")
        }

        fun cancel() {
            events.close()
            consumer.cancel()
        }

        override fun onSource(sentence: Long, text: String, words: Int, lastWordSample: Long) {
            events.trySend { source(sentence, text, words, lastWordSample) }
        }

        override fun onDraft(sentence: Long, seq: Long, text: String, stableChars: Int, lastWordSample: Long, detail: String) {
            events.trySend { draft(sentence, seq, text, stableChars, lastWordSample, detail) }
        }

        override fun onSentenceEnd(sentence: Long, startSample: Long, endSample: Long, reason: String) {
            events.trySend { sentenceEnd(sentence, startSample, endSample, reason) }
        }

        override fun onSourceDropped(sentence: Long) {
            events.trySend {
                endedUpTo = max(endedUpTo, sentence)
                if (shown == sentence) clearPartial()
                AppLog.d("RustFluid", "流式原文是杂音，丢掉 s=$sentence")
            }
        }

        override fun onFinalSource(sentence: Long, text: String) {
            events.trySend { finalSource(sentence, text) }
        }

        override fun onFinal(sentence: Long, text: String, speechEndSample: Long, detail: String) {
            events.trySend { finalTranslation(sentence, text, speechEndSample, detail) }
        }

        override fun onLog(line: String) {
            events.trySend { AppLog.d("RustFluid", line) }
        }

        private fun clearPartial() {
            _state.update {
                if (it.sessionId == sessionId) it.copy(partialSrc = "", partialTgt = "", partialDraft = false, partialStable = 0) else it
            }
        }

        private fun source(s: Long, text: String, words: Int, lastWord: Long) {
            if (s <= endedUpTo) return
            val st = _state.value
            if (st.sessionId != sessionId || !st.running || st.paused) return
            val fresh = s != shown
            if (fresh) {
                shown = s
                loggedWords = 0
            }
            _state.update {
                if (it.sessionId != sessionId) it
                else if (fresh || text.isEmpty()) it.copy(partialSrc = text, partialTgt = "", partialDraft = false, partialStable = 0)
                else it.copy(partialSrc = text)
            }
            if (words > loggedWords) {
                loggedWords = words
                AppLog.d("RustFluid", "流式原文 s=$s 词=$words 说出→原文上屏=${since(lastWord)}ms 尾=${peek(text.takeLast(16))}")
            }
        }

        private fun draft(s: Long, seq: Long, text: String, stable: Int, lastWord: Long, detail: String) {
            val shownMs = since(lastWord)
            if (s > endedUpTo && s == shown) {
                _state.update {
                    if (it.sessionId != sessionId || !it.running) it
                    else it.copy(partialTgt = text, partialStable = stable.coerceIn(0, text.length), partialDraft = true)
                }
            } else if (s <= endedUpTo && s !in done) {
                // 切句之后才到的这句增量译文：放进它的临时行，整句译文到了就不再动。
                rows[s]?.let { id -> updateSegment(id) { if (it.draftTgt || it.tgt.isBlank()) it.copy(tgt = text, draftTgt = true) else it } }
            }
            AppLog.d("RustFluid", "增量译文 s=$s #$seq 说出→译文上屏=${shownMs}ms $detail 译=${peek(text.takeLast(20))}")
        }

        private fun sentenceEnd(s: Long, start: Long, end: Long, reason: String) {
            endedUpTo = max(endedUpTo, s)
            val offset = timeOffset()
            val t0 = start / 16000.0 + offset
            val t1 = end / 16000.0 + offset
            spans[s] = t0 to t1
            ends[s] = end
            val st = _state.value
            val src = if (shown == s) st.partialSrc else ""
            val tgt = if (shown == s) st.partialTgt else ""
            if (src.isNotBlank()) {
                val pid = nextTempId.decrementAndGet()
                rows[s] = pid
                _state.update {
                    if (it.sessionId != sessionId) it
                    else it.copy(
                        segments = it.segments + LiveSegment(
                            id = pid, t0 = t0, t1 = t1, srcLang = "", src = src, tgt = tgt, draftTgt = tgt.isNotBlank(),
                        ),
                        partialSrc = "", partialTgt = "", partialDraft = false, partialStable = 0,
                    )
                }
            } else if (shown == s) {
                clearPartial()
            }
            AppLog.d(
                "RustFluid",
                "分句[$reason] s=$s start=${"%.2f".format(t0)}s len=${"%.2f".format((end - start) / 16000.0)}s " +
                    "说完→切句=${since(end)}ms 流式原文=${src.length}字",
            )
        }

        private suspend fun finalSource(s: Long, text: String) {
            val pid = rows[s]
            val (t0, t1) = spans[s] ?: (0.0 to 0.0)
            val clean = text.trim()
            if (clean.isEmpty()) {
                if (pid != null) _state.update { st -> st.copy(segments = st.segments.filterNot { it.id == pid }) }
                rows.remove(s)
                return
            }
            val lang = if (sourceLangPref != "auto") sourceLangPref else guessLanguage(clean)
            val id = try {
                withContext(Dispatchers.IO) { app.db.addSegment(sessionId, t0, t1, lang, clean, null, false) }
            } catch (t: Throwable) {
                AppLog.e("RustFluid", "写入字幕失败（可能存储空间不足）", t)
                nextTempId.decrementAndGet()
            }
            rows[s] = id
            _state.update { st ->
                if (st.sessionId != sessionId) return@update st
                val idx = if (pid != null) st.segments.indexOfLast { it.id == pid } else -1
                val draftTgt = if (idx >= 0) st.segments[idx].tgt else ""
                val seg = LiveSegment(
                    id = id, t0 = t0, t1 = t1, srcLang = lang, src = clean, tgt = draftTgt, draftTgt = draftTgt.isNotBlank(),
                )
                if (idx >= 0) st.copy(segments = st.segments.toMutableList().also { it[idx] = seg })
                else st.copy(segments = st.segments + seg)
            }
            AppLog.d("RustFluid", "原文上屏 seg=$id s=$s 说完→上屏=${ends[s]?.let { since(it) } ?: -1}ms")
            if (debugBuild) AppLog.d("RustFluid", "调试原文 seg=$id $clean")
        }

        private suspend fun finalTranslation(s: Long, text: String, speechEnd: Long, detail: String) {
            done += s
            val clean = text.trim()
            val id = rows[s]
            val tookMs = since(speechEnd)
            if (id != null && clean.isNotEmpty()) {
                updateSegment(id) { it.copy(tgt = clean, draftTgt = false) }
                if (id > 0) {
                    runCatching { withContext(Dispatchers.IO) { app.db.updateSegmentTranslation(id, clean) } }
                        .onFailure { AppLog.e("RustFluid", "写入译文失败 seg=$id", it) }
                }
                _state.update { if (it.sessionId == sessionId) it.copy(lastLatencyMs = tookMs) else it }
            }
            AppLog.d("RustFluid", "译文完成 seg=${id ?: "-"} s=$s 说完→完成=${tookMs}ms $detail 译=${peek(clean.take(30))}")
        }
    }

    // ───────────────────────── 流体模式（App 自己的 Kotlin 流程，Rust 核心用不了时的退路） ─────────────────────────

    /** 加载流式识别模型、起增量翻译协程。模型不在就记一行日志、本场照常走原来的流程。 */
    private fun startFluid(sessionId: Long): FluidSession? {
        val fs = FluidSession(sessionId, fluidTune.value, fluidContext.value)
        val model = fluidModel() ?: run {
            _state.update { if (it.sessionId == sessionId) it.copy(error = "流体模式：流式识别模型加载失败，本场按原流程") else it }
            return null
        }
        val asr = FluidAsr(model) { p -> onFluidPartial(fs, p) }
        fs.asr = asr
        fs.loop = scope.launch(Dispatchers.Default) { fluidTranslateLoop(fs) }
        fluid = fs
        _state.update { if (it.sessionId == sessionId) it.copy(fluid = true) else it }
        AppLog.d(
            "Fluid",
            "流体模式开启 session=$sessionId 每${FLUID_STEP_WORDS}词增量翻译 第二版改进=${fs.tune} 带前文=${fs.useContext} " +
                "识别线程=$fluidRecognizerThreads",
        )
        return fs
    }

    /** 流式识别线程里调用：更新屏幕上的流式原文，每多出约 3 个词交一次增量翻译（只留最新一个，不排队）。 */
    private fun onFluidPartial(fs: FluidSession, p: FluidAsr.Partial) {
        if (p.epoch != fs.asr.currentEpoch()) return
        val st = _state.value
        if (st.sessionId != fs.sessionId || !st.running || st.paused) return
        val newEpoch = p.epoch != fs.shownEpoch
        if (newEpoch) {
            fs.shownEpoch = p.epoch
            fs.triggeredWords = 0
            fs.loggedWords = 0
        }
        lastPartialText = p.text
        _state.update {
            if (it.sessionId != fs.sessionId) it
            else if (newEpoch || p.text.isEmpty()) {
                it.copy(partialSrc = p.text, partialTgt = "", partialDraft = false, partialStable = 0)
            } else it.copy(partialSrc = p.text)
        }
        if (p.text.isEmpty()) return
        val nowAt = capturedSamples.get() - notFedSamples.get()
        if (p.words > fs.loggedWords) {
            fs.loggedWords = p.words
            AppLog.d(
                "Fluid",
                "流式原文 e=${p.epoch} 词=${p.words} 说出→原文上屏=${(nowAt - p.lastWordAt) / 16}ms " +
                    "音频尾→上屏=${(nowAt - p.audioEnd) / 16}ms 解码=${p.decodeMs}ms 尾=${peek(p.text.takeLast(16))}",
            )
        }
        val clauseEnd = p.text.last() in "，。！？,.!?；;"
        if (p.words >= FLUID_MIN_WORDS &&
            (p.words >= fs.triggeredWords + fs.step() || (clauseEnd && p.words > fs.triggeredWords))
        ) {
            fs.triggeredWords = p.words
            fs.latest = FluidJob(p.epoch, ++fs.seq, p.text, p.words, p.lastWordAt, SystemClock.elapsedRealtime())
            fs.signal.trySend(Unit)
        }
    }

    /**
     * 增量翻译：只翻最新一版原文（中间版本直接跳过），把上两次译文一致的开头当作译文开头喂给模型，只算后面的尾巴。
     * 句末的整句重译走原来的正式翻译队列，它优先：最终识别或正式翻译在跑/在排队时这里先等。
     */
    private suspend fun fluidTranslateLoop(fs: FluidSession) {
        val prefix = StablePrefix()
        var prefixEpoch = -1
        var doneSeq = 0
        var capCheckedAt = 0L
        var epochBackground: String? = null
        // 这一段上一次的完整增量译文：下一次去掉锁定的开头，剩下的当投机解码的猜测。
        var lastDisplay: String? = null
        val finalBusy = { finalPending.get() > 0 || translateQueue.inFlightKind() != null || translateQueue.pending() > 0 }
        for (signal in fs.signal) {
            while (finalBusy()) delay(25)
            // 第二版：马上要切句时先不发（发了多半在切句时作废），等停顿过去（接着说）或者切完再看。
            val holdReason = if (fs.tune) fs.cutSoon else null
            if (holdReason != null) {
                val heldEpoch = fs.asr.currentEpoch()
                val heldAt = SystemClock.elapsedRealtime()
                while (fs.cutSoon != null && fs.asr.currentEpoch() == heldEpoch &&
                    SystemClock.elapsedRealtime() - heldAt < FLUID_MAX_HOLD_MS
                ) {
                    delay(20)
                }
                val heldMs = SystemClock.elapsedRealtime() - heldAt
                if (fs.asr.currentEpoch() != heldEpoch) {
                    AppLog.d("Fluid", "增量翻译让路切句 原因=$holdReason 等了${heldMs}ms，这一次不用算了")
                    continue
                }
                AppLog.d("Fluid", "增量翻译等切句 原因=$holdReason 等了${heldMs}ms 没切，接着翻")
                while (finalBusy()) delay(25)
            }
            if (fs.tune && SystemClock.elapsedRealtime() - capCheckedAt >= 2_000L) {
                capCheckedAt = SystemClock.elapsedRealtime()
                DeviceThermal.cpuCapRatio()?.let { fs.pacer.onCap(it) }
            }
            val job = fs.latest ?: continue
            if (job.seq == doneSeq) continue
            if (job.epoch != fs.asr.currentEpoch()) continue
            val st0 = _state.value
            if (st0.sessionId != fs.sessionId || !st0.running) continue
            if (app.settings.value.llmMode == SettingsData.MODE_API) continue
            val firstInEpoch = job.epoch != prefixEpoch
            if (firstInEpoch) {
                prefix.reset()
                prefixEpoch = job.epoch
                lastDisplay = null
                // 背景信息在这一段第一次增量翻译时定下来，后面不再换：换了提示词开头就变了，模型缓存用不上，
                // 这台平板上预填只有约 30 字/秒，整段重新预填要多等一秒多。
                epochBackground = if (fs.useContext) fs.context?.takeIf { it.epoch == job.epoch }?.text else null
            }
            val skipped = if (doneSeq > 0 && !firstInEpoch) job.seq - doneSeq - 1 else 0
            doneSeq = job.seq
            val stable = prefix.stable
            val background = epochBackground
            val guess = lastDisplay?.takeIf { it.length > stable.length && it.startsWith(stable) }
                ?.substring(stable.length)
                // fluidJoin 在拉丁字母之间补的空格不是模型输出的。
                ?.let { if (stable.isNotEmpty() && it.startsWith(" ")) it.drop(1) else it }
            val lang = if (sourceLangPref != "auto") sourceLangPref else guessLanguage(job.text)
            val started = SystemClock.elapsedRealtime()
            var firstAt = 0L
            var lastPush = 0L
            val sb = StringBuilder()
            val stale = { job.epoch != fs.asr.currentEpoch() }
            draftInFlight.incrementAndGet()
            val tail = try {
                app.llm.translate(
                    text = job.text,
                    srcLang = lang,
                    target = targetLangPref,
                    glossary = glossaryText,
                    maxTokens = FLUID_MAX_TOKENS,
                    temperature = 0.0f,
                    allowEmpty = true,
                    assistantPrefix = stable,
                    background = background,
                    draft = guess,
                ) { piece ->
                    if (stale()) {
                        if (!finalTranslating) app.llm.cancelTranslation()
                        return@translate
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (firstAt == 0L) firstAt = now
                    sb.append(piece)
                    if (now - lastPush >= 50L) {
                        lastPush = now
                        val shown = fluidJoin(stable, sb.toString())
                        _state.update {
                            if (it.sessionId == fs.sessionId && it.running && !stale()) {
                                it.copy(partialTgt = shown, partialStable = stable.length, partialDraft = true)
                            } else it
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.e("Fluid", "增量翻译失败", t)
                ""
            } finally {
                draftInFlight.decrementAndGet()
            }
            if (stale()) {
                AppLog.d("Fluid", "增量译文作废（已切句） e=${job.epoch} 用时=${SystemClock.elapsedRealtime() - started}ms")
                continue
            }
            if (tail.isBlank() && stable.isEmpty()) continue
            val display = fluidJoin(stable, tail.trim())
            lastDisplay = display
            val newStable = prefix.update(display)
            _state.update {
                if (it.sessionId == fs.sessionId && it.running && !stale()) {
                    it.copy(partialTgt = display, partialStable = newStable.length, partialDraft = true)
                } else it
            }
            val done = SystemClock.elapsedRealtime()
            val nowAt = capturedSamples.get() - notFedSamples.get()
            AppLog.d(
                "Fluid",
                "增量译文 e=${job.epoch} #${job.seq} 词=${job.words} 跳过=$skipped 说出→译文上屏=${(nowAt - job.lastWordAt) / 16}ms " +
                    "等待=${started - job.createdAt}ms 翻译=${done - started}ms 首字=${if (firstAt > 0) firstAt - started else -1}ms " +
                    "锁定=${stable.length}→${newStable.length}字 尾=${display.length - stable.length}字 " +
                    "步长=${fs.step()} 背景=${background?.length ?: 0}字 猜测=${guess?.length ?: 0}字 译=${peek(display.takeLast(20))}",
            )
            // 每段第一次增量翻译要从头预填（模型缓存里是上一句的整句重译），比后面几次慢得多，不算进均值。
            if (fs.tune && !firstInEpoch) fs.pacer.onTranslate(done - started, done)?.let { AppLog.d("Fluid", "增量步长 $it") }
        }
    }

    private fun fluidContextText(src: String): String = FluidContextText.of(src)

    /** 锁定的开头 + 新算出来的尾巴；两边都是拉丁字母/数字时中间补一个空格（锁定部分末尾的空格被去掉了）。 */
    private fun fluidJoin(stable: String, tail: String): String {
        if (stable.isEmpty() || tail.isEmpty()) return stable + tail
        val a = stable.last()
        val b = tail.first()
        val latin = { c: Char -> c.code < 0x2E80 && c.isLetterOrDigit() }
        return if (latin(a) && latin(b)) "$stable $tail" else stable + tail
    }

    /**
     * 过滤 SenseVoice 在无人说话或轻微环境杂音（空调、翻页、敲击、远场底噪）下产生的乱码与固定幻觉。
     * 结合 SenseVoice 事件标签、音频能量、时长及重复/单字特征综合判定，尽量做到“杂音不乱出字，正常说话不漏字”。
     */
    private fun isHallucination(
        text: String,
        energy: Float,
        durationSec: Double,
        event: String,
        fileMode: Boolean,
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        val stripped = trimmed.filter { it.isLetterOrDigit() }
        // 纯标点、空白或音乐符号（如 "。"、"..."、"♪"）直接丢弃。
        if (stripped.isEmpty()) return true

        val halluEnergy = noiseProfile().hallucinationEnergy

        // SenseVoice 显式标记为非语音事件（BGM/掌声/笑声/咳嗽/喷嚏/噪声等）时，短片段直接视为杂音。
        val isNonSpeechEvent = event.isNotBlank() &&
            !event.equals("Speech", ignoreCase = true) &&
            !event.equals("Event_UNK", ignoreCase = true)
        if (isNonSpeechEvent) {
            if (stripped.length <= 4) return true
            if (energy < halluEnergy && stripped.length <= 8) return true
        }

        // 连续单字符重复幻觉（如 "啊啊啊啊啊"、"嗯嗯嗯嗯嗯"、"eeeee"）。
        if (stripped.length >= 4) {
            var maxRun = 1
            var run = 1
            for (i in 1 until stripped.length) {
                if (stripped[i].lowercaseChar() == stripped[i - 1].lowercaseChar() && !stripped[i].isDigit()) {
                    run++
                    if (run > maxRun) maxRun = run
                } else {
                    run = 1
                }
            }
            if (maxRun >= 5 && maxRun >= stripped.length * 0.6) return true
        }

        // 连续重复同一个短词（如 "the the the the" / "la la la la"）。
        val words = trimmed.lowercase().split(Regex("[\\s,，.。!！?？]+")).filter { it.isNotEmpty() }
        if (words.size >= 4 && words.distinct().size == 1 && words[0].length <= 4) {
            return true
        }

        // 文件转写通常是清晰录制的音频，仅拦截上述明显纯符号/非语音/死循环幻觉，避免误伤。
        if (fileMode) return false

        // 单个英文字母（如 "a" / "t" / "o"）在实时同传里几乎必然是杂音误识。
        if (stripped.length == 1 && (stripped[0] in 'a'..'z' || stripped[0] in 'A'..'Z')) {
            return true
        }

        // 单个汉字/假名/韩文在偏低能量或极短片段下多为杂音幻觉；大声清晰说出仍放行。
        if (stripped.length == 1 && (energy < halluEnergy * 0.95f || durationSec < 0.65)) {
            return true
        }

        // SenseVoice 在轻微底噪下高频吐出的固定语气词/单字幻觉：仅当能量偏低、过短或非 Speech 事件时丢弃。
        val normalized = stripped.lowercase()
        if (normalized in NOISE_HALLUCINATIONS &&
            (energy < halluEnergy || durationSec < 0.8 || isNonSpeechEvent)
        ) {
            return true
        }

        return false
    }

    private fun looksLowConfidence(text: String): Boolean {
        if (text.length < 2) return true
        var run = 1
        for (i in 1 until text.length) {
            if (text[i] == text[i - 1]) {
                run++
                if (run >= 5) return true
            } else run = 1
        }
        if (text.length < 6 && !text.any { it in "，。！？,.?!" }) return true
        return false
    }

    private fun looksLikeQuestion(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.contains("？") || t.contains("?")) return true
        val marks = listOf("吗", "呢", "为什么", "为何", "如何", "是否", "谁", "哪里", "哪种", "多少", "几个", "几种", "能不能", "可不可以", "有没有", "是不是")
        if (marks.any { t.contains(it) }) return true
        return EN_QUESTION_REGEX.containsMatchIn(t.lowercase())
    }

    companion object {
        private val EN_QUESTION_REGEX = Regex(
            "^\\s*(so |and |but )?(what|why|how|when|where|who|which|can|could|should|do|does|did|is|are|will|would)\\b"
        )
        private val speakerColors = listOf("#4fd1a5", "#7aa2ff", "#f0b45c", "#e07ad1", "#8bd46a", "#f07070")
        /** 小于 0.4 秒（16k 采样）的 VAD 片段先攒着，与下一句合并后再识别。 */
        private const val MIN_SEGMENT_SAMPLES = 6400
        /** 尾巴/超时刷出碎片的最短时长（0.28 秒），短于此多为瞬时杂音。 */
        private const val MIN_CARRY_FLUSH_SAMPLES = 4480
        /** 缓冲内至少包含 14 帧（约 0.45 秒）真实人声窗口，才允许兜底提交。 */
        private const val MIN_SPEECH_WINDOWS = 14
        /** 预览识别至少需要 12 帧（约 0.38 秒）真实人声窗口，避免轻微杂音触发预览幻觉。 */
        private const val MIN_PARTIAL_SPEECH_WINDOWS = 12
        private const val DRAFT_INTERVAL_MS = 1200L
        /** 电平历史保存的窗口数（512 样本一个窗口，640 个约 20 秒）。 */
        private const val LEVEL_HISTORY = 640
        /** 本句超过 5 秒后遇到停顿就切句；超过 8 秒在最近 1 秒最长的安静处强制切。 */
        private const val SPLIT_SOFT_SAMPLES = 16000L * 5
        private const val SPLIT_HARD_SAMPLES = 16000L * 8
        /** 本句刚过 5 秒时，至少连续这么多个安静窗口（6 × 32ms = 192ms）才算停顿。 */
        private const val PAUSE_MIN_WINDOWS = 6
        /** 本句超过这个长度后，128ms 的停顿也切。 */
        private const val SPLIT_RELAX_SAMPLES = 16000L * 13 / 2
        private const val PAUSE_RELAXED_WINDOWS = 4
        /** 强制切分只在最近这么多个窗口（约 1 秒）里找切点，说完→切句不超过约 1 秒。 */
        private const val HARD_SEARCH_WINDOWS = 32L
        /** 长句切分后，下一段前面带上上一段结尾这么长的音频（0.6 秒）一起识别。 */
        private const val SPLIT_CONTEXT_SAMPLES = 16000L * 6 / 10
        /** 预览最多识别本句最近 8 秒。 */
        private const val PREVIEW_MAX_SAMPLES = 16000 * 8
        /** 数人声窗口时最多要求电平高出底噪这么多倍（背景声大时不至于把正常说话挡在门外）。 */
        private const val SPEECH_GATE_MAX_SNR = 1.5f
        private const val DRAFT_MAX_TOKENS = 32
        /** 流体模式：每多出这么多个词（中文约 2 字一词）交一次增量翻译；至少这么多词才开始翻。 */
        private const val FLUID_STEP_WORDS = 3
        private const val FLUID_MIN_WORDS = 2
        /** 增量翻译只算尾巴，给够一整句的余量即可。 */
        private const val FLUID_MAX_TOKENS = 96
        private const val FLUID_ASR_THREADS = 1
        private const val PREF_FLUID = "fluid"
        private const val PREF_FLUID_RUST = "fluid_rust"
        /** 句子不到 5 秒时，电平连续低这么多个窗口（160ms）就算停顿正在形成，先不发新的增量翻译。 */
        private const val FLUID_HOLD_QUIET_WINDOWS = 5
        /** 等切句最多等这么久，没切就照常翻。 */
        private const val FLUID_MAX_HOLD_MS = 1_500L
        /** 实时句「说完→译文首字」超过这么久就算翻译落后，暂停预览和草稿。 */
        private const val LAG_FIRST_TOKEN_MS = 3_000L
        /** 跳过的句子在补上之前显示的轻提示；合并翻译时前面几句的提示（译文在下一句）。 */
        const val TGT_BACKFILL = "（待补译）"
        const val TGT_MERGED = "（与下句合并翻译）"
        private const val DRAFT_MAX_CHARS = 72
        private val NOISE_HALLUCINATIONS = setOf(
            "嗯", "啊", "哦", "呃", "诶", "哎", "呀", "吧", "呢", "嘛", "哈", "呵", "哼",
            "唔", "噢", "喂", "的", "了", "一", "是", "不", "好", "对", "是的", "嗯嗯", "啊啊",
            "uh", "um", "ah", "oh", "eh", "hm", "hmm", "mm", "mmm", "mhm",
            "yeah", "yea", "yep", "yes", "no", "the", "it", "is", "you", "so", "and", "or",
            "but", "hey", "hi", "ok", "okay", "thankyou", "thanks",
            "あ", "え", "お", "ん", "う", "はい", "ええ", "あの",
            "어", "아", "음", "응", "네", "예",
        )
    }
}
