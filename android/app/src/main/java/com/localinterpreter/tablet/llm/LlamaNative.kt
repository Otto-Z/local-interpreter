package com.localinterpreter.tablet.llm

import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Thin JNI bridge to llama.cpp. Each instance owns one model + KV cache.
 * Calls are serialized inside the native layer; [cancel] is safe from another thread
 * and [close] waits for any in-flight native call to exit before freeing the handle.
 */
class LlamaNative private constructor(@Volatile private var handle: Long) {

    @Volatile private var closed = false
    private val rwLock = ReentrantReadWriteLock()

    /** 实际放到 GPU 上的层数；0 = 纯 CPU（包括 GPU 初始化失败后自动回退的情况）。 */
    val gpuLayers: Int = nativeGpuLayers(handle)

    fun interface TokenCallback {
        fun onToken(token: String)
    }

    fun generate(
        system: String,
        user: String,
        maxTokens: Int,
        temperature: Float,
        assistantPrefix: String? = null,
        /** 投机解码的猜测（例如同一句上一版译文）；只在贪心解码时用，结果与不给猜测一样。 */
        draft: String? = null,
        callback: TokenCallback?,
    ): String = rwLock.read {
        val h = handle
        if (closed || h == 0L) return ""
        // 记下正在生成的线程，状态日志用它查翻译实际跑在哪个核上。
        val tid = android.os.Process.myTid()
        activeTid = tid
        try {
            return generate(h, system, user, maxTokens, temperature, callback, assistantPrefix, draft)
        } finally {
            if (activeTid == tid) activeTid = 0
        }
    }

    /**
     * true = 接下来的生成是自动触发的后台任务（课堂要点、自动问答、校对）：只要实时翻译或最终识别
     * 在跑，它就在两步解码之间原地暂停，把 CPU 让给字幕，之后自动继续。
     * 生成过程中改回 false 会让正在暂停的后台任务立刻全速跑完（有用户请求在等这个模型时使用）。
     */
    fun setBackground(background: Boolean) {
        // tryLock：模型正在关闭（写锁已被持有）时直接跳过，绝不阻塞调用方（可能是主线程）。
        val lock = rwLock.readLock()
        if (!lock.tryLock()) return
        try {
            val h = handle
            if (!closed && h != 0L) setBackground(h, background)
        } finally {
            lock.unlock()
        }
    }

    /**
     * 上一次 [generate] 的耗时统计：[0] prompt token 数、[1] 其中命中 KV 前缀缓存的数量、[2] prefill 微秒、
     * [3] 生成 token 数、[4] 解码微秒、[5] 从调用到吐出第一个字的微秒、[6] 投机解码核对的猜测 token 数、
     * [7] 其中猜中的数量。句柄已关闭时返回 null。
     */
    fun lastStats(): LongArray? = rwLock.read {
        val h = handle
        if (closed || h == 0L) null else runCatching { nativeLastStats(h) }.getOrNull()
    }

    /** 把推理线程固定到 [cpuMask] 指定的核上（0 = 交给系统调度），并可调整 nice 值（0 = 不变）。 */
    fun setThreadPolicy(cpuMask: Long, nice: Int) {
        rwLock.read {
            val h = handle
            if (!closed && h != 0L) nativeSetThreadPolicy(h, cpuMask, nice)
        }
    }

    fun cancel() {
        rwLock.read {
            val h = handle
            if (h != 0L) cancel(h)
        }
    }

    fun close() {
        closed = true
        // 先发取消信号唤醒阻塞中的 generate，再获取写锁等待所有在途 JNI 调用退出后销毁句柄。
        cancel()
        rwLock.write {
            val h = handle
            handle = 0L
            if (h != 0L) destroy(h)
        }
    }

    companion object {
        init {
            System.loadLibrary("llama-jni")
        }

        @Volatile
        private var backendReady = false

        @Synchronized
        fun ensureBackend(nativeLibDir: String) {
            if (backendReady) return
            init(nativeLibDir)
            backendReady = true
        }

        /** 安装包里带的实验性 OpenCL（Adreno）GPU 模块；要和 CMakeLists.txt 里的 LOCAL_OPENCL_MODULE_NAME 一致。 */
        private const val OPENCL_MODULE = "libli-gpu-opencl.so"

        /** null = 本进程还没尝试加载 OpenCL；"" = 试过但没有可用 GPU。 */
        @Volatile
        private var openClGpu: String? = null

        /** 这个安装包是否编进了 OpenCL GPU 模块（只看文件，不碰 GPU 驱动）。 */
        fun hasOpenClModule(nativeLibDir: String): Boolean = File(nativeLibDir, OPENCL_MODULE).isFile

        /**
         * 按需加载 OpenCL GPU 后端（每个进程只试一次），返回 GPU 名称；没有可用 GPU 时返回空串。
         * 会探测厂商 GPU 驱动，调用前应先用 [GpuGuard] 打上崩溃保护标记。
         */
        @Synchronized
        fun enableOpenCl(nativeLibDir: String, kernelCacheDir: String): String {
            openClGpu?.let { return it }
            ensureBackend(nativeLibDir)
            val name = if (hasOpenClModule(nativeLibDir)) {
                runCatching { nativeLoadOpenCl(nativeLibDir, kernelCacheDir) }.getOrDefault("")
            } else {
                ""
            }
            openClGpu = name
            return name
        }

        /** 本进程已加载的 OpenCL GPU 名称；还没加载过时返回 null。 */
        fun openClGpuName(): String? = openClGpu

        fun hasGpuBackend(nativeLibDir: String): Boolean {
            return runCatching {
                ensureBackend(nativeLibDir)
                nativeHasGpuBackend()
            }.getOrDefault(false)
        }

        fun backendSummary(nativeLibDir: String): String {
            return runCatching {
                ensureBackend(nativeLibDir)
                nativeBackendSummary()
            }.getOrDefault("CPU")
        }

        /** 正在调用 [generate] 的线程 id（0 = 没有在生成）。只用于日志。 */
        @Volatile
        var activeTid: Int = 0
            private set

        /**
         * 最终识别排队/进行期间调用：让后台生成暂停 [holdMs] 毫秒（0 = 立即解除）。
         * 到期自动失效，所以即使漏掉一次解除，助教也不会被永久卡住。
         */
        fun holdForeground(holdMs: Long) {
            runCatching { nativeHoldForeground(holdMs) }
        }

        /** [threadsBatch] = prefill（读入提示词）用的线程数；0 = 按 [threads] 自动决定。 */
        fun load(modelPath: String, contextSize: Int, threads: Int, gpuLayers: Int = 0, threadsBatch: Int = 0): LlamaNative? {
            val h = create(modelPath, contextSize, threads, threadsBatch, gpuLayers)
            return if (h == 0L) null else LlamaNative(h)
        }

        @JvmStatic
        private external fun init(nativeLibDir: String)

        @JvmStatic
        private external fun nativeHasGpuBackend(): Boolean

        @JvmStatic
        private external fun nativeBackendSummary(): String

        @JvmStatic
        private external fun nativeLoadOpenCl(nativeLibDir: String, kernelCacheDir: String): String

        @JvmStatic
        private external fun nativeGpuLayers(handle: Long): Int

        @JvmStatic
        private external fun create(modelPath: String, nCtx: Int, nThreads: Int, nThreadsBatch: Int, nGpuLayers: Int): Long

        @JvmStatic
        private external fun generate(
            handle: Long,
            system: String,
            user: String,
            maxTokens: Int,
            temperature: Float,
            callback: TokenCallback?,
            assistantPrefix: String?,
            draft: String?,
        ): String

        @JvmStatic
        private external fun setBackground(handle: Long, background: Boolean)

        @JvmStatic
        private external fun nativeLastStats(handle: Long): LongArray?

        @JvmStatic
        private external fun nativeSetThreadPolicy(handle: Long, cpuMask: Long, nice: Int)

        @JvmStatic
        private external fun nativeHoldForeground(holdMs: Long)

        @JvmStatic
        private external fun cancel(handle: Long)

        @JvmStatic
        private external fun destroy(handle: Long)
    }
}
