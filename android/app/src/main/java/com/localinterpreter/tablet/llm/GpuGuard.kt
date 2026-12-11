package com.localinterpreter.tablet.llm

import android.content.Context

/**
 * GPU 翻译的崩溃保护。
 *
 * OpenCL 驱动出错时 llama.cpp 会直接 abort，整个进程被杀，Kotlin 层抓不到任何异常。
 * 所以在每个有风险的 GPU 步骤（探测驱动、把模型放进显存、第一次在 GPU 上生成）之前先把标记
 * 同步写进磁盘，步骤走完再清掉。下次启动时标记还在，就说明上次很可能死在 GPU 上：
 * 自动关掉 GPU 翻译并留一条提示，避免每次打开应用都闪退。
 */
object GpuGuard {
    private const val PREFS = "gpu_guard"
    private const val KEY_STAGE = "stage"
    private const val KEY_NOTICE = "notice"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 进入有风险的 GPU 步骤前调用；用 commit 同步落盘，保证崩溃前已经写进去。 */
    fun arm(ctx: Context, stage: String) {
        prefs(ctx).edit().putString(KEY_STAGE, stage).commit()
    }

    /** GPU 步骤顺利走完（或已经确定不用 GPU）时调用。 */
    fun disarm(ctx: Context) {
        val p = prefs(ctx)
        if (p.contains(KEY_STAGE)) p.edit().remove(KEY_STAGE).commit()
    }

    /**
     * 应用启动时调用一次：上次的 GPU 步骤没走完就返回当时的阶段，并记下给用户看的提示。
     * 返回 null 表示一切正常。
     */
    fun consumeCrash(ctx: Context): String? {
        val p = prefs(ctx)
        val stage = p.getString(KEY_STAGE, null) ?: return null
        p.edit()
            .remove(KEY_STAGE)
            .putString(KEY_NOTICE, "上次在「$stage」时应用意外退出，可能是 GPU 驱动不兼容，已自动切回 CPU 翻译。")
            .commit()
        return stage
    }

    /** 需要展示给用户的提示；没有时返回空串。 */
    fun notice(ctx: Context): String = prefs(ctx).getString(KEY_NOTICE, null).orEmpty()

    fun clearNotice(ctx: Context) {
        val p = prefs(ctx)
        if (p.contains(KEY_NOTICE)) p.edit().remove(KEY_NOTICE).apply()
    }
}
