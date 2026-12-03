package com.localinterpreter.tablet.util

import java.io.File

/**
 * big.LITTLE 拓扑探测：这台设备有几个性能核（大核/超大核）。
 *
 * 只用于给「自动选线程」挑候选值和写进诊断日志，不直接改任何默认值——
 * 不同芯片上最快的线程数差别很大，最终以设备上的实测为准。
 */
object CpuTopology {
    data class Info(
        val cores: Int,
        /** 读不到拓扑（部分定制系统屏蔽了 sysfs）时为 null。 */
        val performanceCores: Int?,
        val detail: String,
    )

    val info: Info by lazy { runCatching { detect() }.getOrElse { fallback() } }

    private fun fallback() = Info(Runtime.getRuntime().availableProcessors().coerceAtLeast(1), null, "unknown")

    private fun readLong(path: String): Long? =
        runCatching { File(path).readText().trim().toLong() }.getOrNull()?.takeIf { it > 0 }

    private fun detect(): Info {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val base = "/sys/devices/system/cpu"
        // cpu_capacity 是内核给出的相对算力（最强核 = 1024），比主频更能区分大小核。
        val capacity = (0 until cores).map { readLong("$base/cpu$it/cpu_capacity") }
        if (capacity.all { it != null }) {
            val values = capacity.filterNotNull()
            val max = values.maxOrNull() ?: return fallback()
            return Info(cores, values.count { it >= max * 0.6 }, "capacity=${values.joinToString(",")}")
        }
        // 老内核没有 cpu_capacity：退回最高主频，阈值取高一些（小核主频常常并不低）。
        val freq = (0 until cores).map { readLong("$base/cpu$it/cpufreq/cpuinfo_max_freq") }
        if (freq.all { it != null }) {
            val values = freq.filterNotNull()
            val max = values.maxOrNull() ?: return fallback()
            return Info(cores, values.count { it >= max * 0.8 }, "maxfreq=${values.joinToString(",") { (it / 1000).toString() }}")
        }
        return Info(cores, null, "unknown")
    }

    /** 自动选线程时要实测的线程数：常用档位 + 性能核数 + 当前值，去重后从小到大。 */
    fun threadCandidates(current: Int): List<Int> {
        val i = info
        val upper = minOf(8, i.cores)
        return listOfNotNull(2, 4, 6, i.performanceCores, current, i.cores - 1)
            .filter { it in 2..upper }
            .distinct()
            .sorted()
    }
}
