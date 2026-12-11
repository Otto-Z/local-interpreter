package com.localinterpreter.tablet.live

import kotlin.math.min

/**
 * 实时翻译的排队策略（纯 Kotlin，不碰 Android；单元测试见 TranslateQueueTest）。
 *
 * 平板一热，一句翻译要 6–9 秒，讲课的人每 4–5 秒就说完一句。以前句子无限排队，
 * 字幕越拖越晚（2026-12-09 测试：落后 115 秒，结束时还有 19 句没翻）。现在：
 * - 实时句最多「正在翻 1 句 + 等着 1 句」。又来一句时，等着的那句和新句合起来很短（≤[mergeMaxWords] 个词）
 *   就合并成一次翻译；否则等着的那句改成「待补译」，只留最新的一句。
 * - 待补译的句子在翻译空闲、而且没人说话超过 [idleBaseMs] 时按时间顺序补译；补译途中又来了实时句，
 *   补译让路（调用方取消它，放回队首），之后需要的空闲时间翻倍，最多 [idleMaxMs]，补完一句恢复。
 * - 用户手动重译（课后「补译」、单句重译、改原文后重译）按顺序排队，不跳过。
 *
 * 所有方法都加锁，可以在识别协程和翻译协程里同时调用。
 */
internal class TranslateQueue<T : Any>(
    private val textOf: (T) -> String,
    /** 合并两句：older 在前，newer 在后。 */
    private val merge: (older: T, newer: T) -> T,
    private val mergeMaxWords: Int = MERGE_MAX_WORDS,
    private val idleBaseMs: Long = BACKFILL_IDLE_MS,
    private val idleMaxMs: Long = BACKFILL_IDLE_MAX_MS,
) {
    enum class Kind { LIVE, MANUAL, BACKFILL }

    class Entry<T : Any> internal constructor(val job: T, val kind: Kind)

    sealed class Offer<out T> {
        /** 进了等待位（翻译空着时马上开始翻）。 */
        object Queued : Offer<Nothing>()

        /** 和等着的那句合并成 [merged]；[words] 是合并后的词数。 */
        data class Merged<T>(val older: T, val merged: T, val words: Int) : Offer<T>()

        /** 等着的 [skipped] 改成待补译，新句进等待位；[combinedWords] 是两句合起来的词数（超过上限才跳过）。 */
        data class Skipped<T>(val skipped: T, val combinedWords: Int) : Offer<T>()
    }

    private var waiting: T? = null
    private val manual = ArrayDeque<T>()
    private val backfill = ArrayDeque<T>()
    private var inFlight: Entry<T>? = null
    private var cancelRequested = false
    private var committed = false
    private var idleMs = idleBaseMs

    @Synchronized
    fun offerLive(job: T): Offer<T> {
        val old = waiting
        if (old == null) {
            waiting = job
            return Offer.Queued
        }
        val total = words(textOf(old)) + words(textOf(job))
        return if (total <= mergeMaxWords) {
            val merged = merge(old, job)
            waiting = merged
            Offer.Merged(old, merged, total)
        } else {
            backfill.addLast(old)
            waiting = job
            Offer.Skipped(old, total)
        }
    }

    @Synchronized
    fun offerManual(job: T) {
        manual.addLast(job)
    }

    /**
     * 翻译协程取下一条：等着的实时句 > 手动重译 > 补译（[quietMs] 是已经多久没人说话、也没有新句子，
     * 会话结束后传 [Long.MAX_VALUE]）。没有可做的返回 null。
     */
    @Synchronized
    fun next(quietMs: Long): Entry<T>? {
        val live = waiting
        val entry = when {
            live != null -> {
                waiting = null
                Entry(live, Kind.LIVE)
            }
            manual.isNotEmpty() -> Entry(manual.removeFirst(), Kind.MANUAL)
            backfill.isNotEmpty() && quietMs >= idleMs -> Entry(backfill.removeFirst(), Kind.BACKFILL)
            else -> null
        }
        if (entry != null) {
            inFlight = entry
            cancelRequested = false
            committed = false
        }
        return entry
    }

    /**
     * 正在翻的是补译、又有实时句在等：在锁里调用 [cancel] 取消它（每条补译只取消一次，结果已经提交的不取消），
     * 返回是否取消了。在锁里调用保证取消不会落到下一条实时句上。
     */
    @Synchronized
    fun cancelBackfillForLive(cancel: () -> Unit): Boolean {
        val cur = inFlight ?: return false
        if (cur.kind != Kind.BACKFILL || waiting == null || cancelRequested || committed) return false
        cancelRequested = true
        cancel()
        return true
    }

    /**
     * 翻译结束、准备写结果前调用：false 表示这条补译已被取消，结果要丢掉（[finish] 会把它放回补译队首）。
     * 返回 true 之后这一条不会再被取消。
     */
    @Synchronized
    fun tryCommit(entry: Entry<T>): Boolean {
        if (inFlight !== entry) return true
        if (cancelRequested) return false
        committed = true
        return true
    }

    /** 一条做完（成功、失败或被取消）。返回 true 表示它是被取消的补译，已经放回补译队首。 */
    @Synchronized
    fun finish(entry: Entry<T>): Boolean {
        val wasCancelled = inFlight === entry && cancelRequested && !committed
        if (inFlight === entry) {
            inFlight = null
            cancelRequested = false
            committed = false
        }
        if (entry.kind != Kind.BACKFILL) return false
        if (wasCancelled) {
            backfill.addFirst(entry.job)
            idleMs = min(idleMs * 2, idleMaxMs)
            return true
        }
        idleMs = idleBaseMs
        return false
    }

    /** 实时/手动翻译的件数（在翻 + 等着），不含补译。 */
    @Synchronized
    fun pending(): Int =
        (if (waiting != null) 1 else 0) + manual.size + (if (inFlight?.kind?.let { it != Kind.BACKFILL } == true) 1 else 0)

    /** 还没补完的句子数（含正在补译的那条）。 */
    @Synchronized
    fun backfillCount(): Int = backfill.size + (if (inFlight?.kind == Kind.BACKFILL) 1 else 0)

    /** 有实时/手动翻译在翻或在等（补译不算）。 */
    @Synchronized
    fun liveBusy(): Boolean = waiting != null || manual.isNotEmpty() || (inFlight?.kind?.let { it != Kind.BACKFILL } == true)

    @Synchronized
    fun hasWaiting(): Boolean = waiting != null

    @Synchronized
    fun inFlightKind(): Kind? = inFlight?.kind

    /** 补译现在需要的空闲时间（被实时句打断后会变长）。 */
    @Synchronized
    fun backfillIdleMs(): Long = idleMs

    /** 把还没开始的补译里符合 [predicate] 的拿掉（新会话开始时清掉上一场的），返回拿掉的。 */
    @Synchronized
    fun removeBackfill(predicate: (T) -> Boolean): List<T> {
        val removed = backfill.filter(predicate)
        if (removed.isNotEmpty()) backfill.removeAll { predicate(it) }
        return removed
    }

    companion object {
        const val MERGE_MAX_WORDS = 40
        const val BACKFILL_IDLE_MS = 2_000L
        const val BACKFILL_IDLE_MAX_MS = 8_000L

        /** 词数：拉丁字母/数字连在一起算 1 个词；中日韩文字 2 个字算 1 个词。 */
        fun words(text: String): Int {
            var latin = 0
            var cjk = 0
            var inWord = false
            for (c in text) {
                val code = c.code
                val isCjk = code in 0x3040..0x30FF || code in 0x3400..0x9FFF ||
                    code in 0xAC00..0xD7AF || code in 0xF900..0xFAFF
                when {
                    isCjk -> {
                        cjk++
                        inWord = false
                    }
                    c.isLetterOrDigit() || c == '\'' -> {
                        if (!inWord) latin++
                        inWord = true
                    }
                    else -> inWord = false
                }
            }
            return latin + (cjk + 1) / 2
        }
    }
}
