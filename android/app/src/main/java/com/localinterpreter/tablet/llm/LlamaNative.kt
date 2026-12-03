package com.localinterpreter.tablet.llm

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

    fun interface TokenCallback {
        fun onToken(token: String)
    }

    fun generate(
        system: String,
        user: String,
        maxTokens: Int,
        temperature: Float,
        callback: TokenCallback?,
    ): String = rwLock.read {
        val h = handle
        if (closed || h == 0L) return ""
        return generate(h, system, user, maxTokens, temperature, callback)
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

        /**
         * 最终识别排队/进行期间调用：让后台生成暂停 [holdMs] 毫秒（0 = 立即解除）。
         * 到期自动失效，所以即使漏掉一次解除，助教也不会被永久卡住。
         */
        fun holdForeground(holdMs: Long) {
            runCatching { nativeHoldForeground(holdMs) }
        }

        fun load(modelPath: String, contextSize: Int, threads: Int, gpuLayers: Int = 0): LlamaNative? {
            val h = create(modelPath, contextSize, threads, gpuLayers)
            return if (h == 0L) null else LlamaNative(h)
        }

        @JvmStatic
        private external fun init(nativeLibDir: String)

        @JvmStatic
        private external fun nativeHasGpuBackend(): Boolean

        @JvmStatic
        private external fun nativeBackendSummary(): String

        @JvmStatic
        private external fun create(modelPath: String, nCtx: Int, nThreads: Int, nGpuLayers: Int): Long

        @JvmStatic
        private external fun generate(
            handle: Long,
            system: String,
            user: String,
            maxTokens: Int,
            temperature: Float,
            callback: TokenCallback?,
        ): String

        @JvmStatic
        private external fun setBackground(handle: Long, background: Boolean)

        @JvmStatic
        private external fun nativeHoldForeground(holdMs: Long)

        @JvmStatic
        private external fun cancel(handle: Long)

        @JvmStatic
        private external fun destroy(handle: Long)
    }
}
