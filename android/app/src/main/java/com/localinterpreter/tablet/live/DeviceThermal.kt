package com.localinterpreter.tablet.live

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File

/**
 * 日志用的设备快照：系统降频档位、温控余量、电池温度、是否在充电、省电模式、App 是否在前台、
 * CPU 各簇当前频率和上限、哪些线程在占 CPU（跑在哪个核上）。
 * 2026-12-09：平板发热后翻译慢到凉机的 1/4，而系统温控状态仍是 0——小米温控直接压低了 CPU 频率上限
 * （大核 2.8→1.65GHz、超大核 3.2→1.6GHz），所以频率上限是关键。读不到的项写 n/a。
 */
internal object DeviceThermal {
    private val statusNames = arrayOf("无", "轻微", "中等", "严重", "危急", "紧急", "关机")

    fun snapshot(context: Context): String {
        val pm = context.getSystemService(PowerManager::class.java)
        val status = runCatching { pm?.currentThermalStatus ?: -1 }.getOrDefault(-1)
        // 余量：1.0 = 到达严重降频；同一进程每秒最多查一次，否则返回 NaN。
        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { pm?.getThermalHeadroom(10) ?: Float.NaN }.getOrDefault(Float.NaN)
        } else Float.NaN
        val battery = runCatching {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(null, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(null, filter)
            }
        }.getOrNull()
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = runCatching {
            context.getSystemService(BatteryManager::class.java)?.isCharging ?: false
        }.getOrDefault(false)
        val statusName = statusNames.getOrNull(status) ?: "未知"
        val headroomText = if (headroom.isNaN()) "-" else "%.2f".format(headroom)
        val tempText = if (temp == null) "-" else "%.1f°C".format(temp / 10f)
        val chargeText = when {
            charging -> "是"
            plugged != 0 -> "插电未充"
            else -> "否"
        }
        val powerSave = runCatching { if (pm?.isPowerSaveMode == true) "是" else "否" }.getOrDefault("n/a")
        return "温控=$statusName($status) 温控余量=$headroomText 电池=$tempText 充电=$chargeText 省电=$powerSave " +
            "进程=${importanceText()} ${cpuFreqText()}"
    }

    /** App 进程的重要性：前台 / 前台服务 / 可见 / 缓存……（系统按这个决定给不给大核和调度加成）。 */
    private fun importanceText(): String = runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        val name = when (info.importance) {
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "前台"
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "前台服务"
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "可见"
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "可感知"
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "后台服务"
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "缓存"
            else -> "其它"
        }
        "$name(${info.importance})"
    }.getOrDefault("n/a")

    /** CPU 各簇「当前频率/频率上限(硬件最高)」，单位 GHz，例如 3-6=1.40/1.65(2.80)。 */
    fun cpuFreqText(): String {
        val policies = runCatching {
            File("/sys/devices/system/cpu/cpufreq").listFiles { f -> f.name.startsWith("policy") }
                ?.sortedBy { it.name.removePrefix("policy").toIntOrNull() ?: 0 }
        }.getOrNull()
        if (policies.isNullOrEmpty()) return "频率=n/a"
        return policies.joinToString(" ", prefix = "频率[", postfix = "]") { p ->
            val cpus = readSys(p, "related_cpus")?.split(" ")?.filter { it.isNotBlank() }
            val name = when {
                cpus.isNullOrEmpty() -> p.name
                cpus.size == 1 -> cpus[0]
                else -> "${cpus.first()}-${cpus.last()}"
            }
            "$name=${ghz(readSys(p, "scaling_cur_freq"))}/${ghz(readSys(p, "scaling_max_freq"))}" +
                "(${ghz(readSys(p, "cpuinfo_max_freq"))})"
        }
    }

    /**
     * 各 CPU 簇「当前频率上限 / 出厂最高频率」里最小的那个（读不到的簇跳过）；全都读不到返回 null。
     * 小米温控降频时这个值从约 0.9~1 掉到 0.5~0.6，而系统温控状态一直是 0。
     */
    fun cpuCapRatio(): Float? = runCatching {
        File("/sys/devices/system/cpu/cpufreq").listFiles { f -> f.name.startsWith("policy") }
            ?.mapNotNull { p ->
                val cap = readSys(p, "scaling_max_freq")?.toLongOrNull() ?: return@mapNotNull null
                val top = readSys(p, "cpuinfo_max_freq")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                cap.toFloat() / top
            }
            ?.minOrNull()
    }.getOrNull()

    private fun readSys(dir: File, name: String): String? =
        runCatching { File(dir, name).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun ghz(khz: String?): String = khz?.toLongOrNull()?.let { "%.2f".format(it / 1_000_000.0) } ?: "n/a"

    private val lastCpuTicks = HashMap<Int, Long>()
    private var lastSampleAt = 0L

    /**
     * 抽样本进程线程：正在调用翻译生成的线程（[translateTid]）在哪个核上，以及上次抽样以来最忙的几个线程
     * （名字/线程号@核=占一个核的百分比）。读 /proc/self/task/<tid>/stat：第 39 列是最后运行的核，14+15 列是 CPU 时间。
     */
    @Synchronized
    fun threadText(translateTid: Int): String = runCatching {
        val now = android.os.SystemClock.elapsedRealtime()
        val elapsedTicks = if (lastSampleAt > 0) (now - lastSampleAt) / 10.0 else 0.0 // 每秒 100 个时钟滴答
        data class T(val tid: Int, val name: String, val cpu: Int, val ticks: Long)
        val threads = File("/proc/self/task").listFiles().orEmpty().mapNotNull { dir ->
            val tid = dir.name.toIntOrNull() ?: return@mapNotNull null
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return@mapNotNull null
            val l = stat.indexOf('(')
            val r = stat.lastIndexOf(')')
            if (l < 0 || r < l) return@mapNotNull null
            val f = stat.substring(r + 2).split(' ')
            // f[0] 是第 3 列（状态），第 n 列 = f[n - 3]
            val ticks = (f.getOrNull(11)?.toLongOrNull() ?: 0L) + (f.getOrNull(12)?.toLongOrNull() ?: 0L)
            T(tid, stat.substring(l + 1, r), f.getOrNull(36)?.toIntOrNull() ?: -1, ticks)
        }
        val busy = if (elapsedTicks > 0) {
            threads.map { it to (it.ticks - (lastCpuTicks[it.tid] ?: it.ticks)) }
                .filter { it.second > 0 }
                .sortedByDescending { it.second }
                .take(6)
                .joinToString(",") { (t, d) -> "${t.name.take(12)}/${t.tid}@${t.cpu}=${(d * 100 / elapsedTicks).toInt()}%" }
        } else ""
        lastCpuTicks.clear()
        threads.forEach { lastCpuTicks[it.tid] = it.ticks }
        lastSampleAt = now
        val tr = if (translateTid > 0) threads.firstOrNull { it.tid == translateTid }?.let { "$translateTid@${it.cpu}" } ?: "n/a" else "无"
        "翻译线程=$tr 忙线程[${busy.ifEmpty { "-" }}]"
    }.getOrDefault("翻译线程=n/a 忙线程=n/a")
}
