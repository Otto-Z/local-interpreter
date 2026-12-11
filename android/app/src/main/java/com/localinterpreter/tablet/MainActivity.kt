package com.localinterpreter.tablet

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localinterpreter.tablet.audio.LiveService
import com.localinterpreter.tablet.ui.AppTheme
import com.localinterpreter.tablet.ui.MainScreen

class MainActivity : ComponentActivity() {
    private enum class PendingAction { MIC, SYSTEM }
    private var pendingCourseId: Long? = null
    private var pendingAction = PendingAction.MIC
    private val openLiveSignal = mutableIntStateOf(0)

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            if (pendingAction == PendingAction.SYSTEM) {
                launchProjection(pendingCourseId)
            } else {
                startMicService(pendingCourseId)
            }
        } else {
            Toast.makeText(this, "需要录音权限才能采集麦克风或系统音频", Toast.LENGTH_LONG).show()
        }
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "通知权限未开启：后台同传时通知栏不会显示暂停/结束按钮，请回到应用内操作",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private val fileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            startLive { LiveService.startFile(this, pendingCourseId, uri) }
        }
    }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startLive { LiveService.startSystem(this, pendingCourseId, result.resultCode, result.data!!) }
        } else {
            Toast.makeText(this, "已取消屏幕录制授权", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            savedInstanceState == null
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (savedInstanceState == null) maybeStartDevBench(intent)
        val openUri = if (savedInstanceState == null && intent?.action == Intent.ACTION_VIEW) intent?.data else null
        val openCourse = intent?.getLongExtra("course_id", -1L)?.takeIf { it > 0 }
        setContent {
            val app = application as App
            val settings by app.settings.state.collectAsStateWithLifecycle()
            val live by app.live.state.collectAsStateWithLifecycle()
            androidx.compose.runtime.LaunchedEffect(live.running) {
                if (live.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            AppTheme(settings.theme) {
                MainScreen(
                    activity = this,
                    liveSignal = openLiveSignal.intValue,
                    onStartMic = { courseId -> requestMic(courseId) },
                    onStartSystem = { courseId -> requestProjection(courseId) },
                    onStartFile = { courseId ->
                        pendingCourseId = courseId
                        try {
                            fileLauncher.launch(arrayOf("audio/*"))
                        } catch (t: Throwable) {
                            Toast.makeText(this, "没有可用的文件选择器", Toast.LENGTH_LONG).show()
                        }
                    },
                )
            }
        }
        if (openUri != null) {
            openLiveSignal.intValue++
            val st = (application as App).live.state.value
            if (st.running || st.starting) {
                Toast.makeText(this, "请先结束当前同传，再打开新的音频文件", Toast.LENGTH_LONG).show()
            } else {
                window.decorView.post { startLive { LiveService.startFile(this, openCourse, openUri) } }
            }
            // 消费掉 VIEW intent，避免 Activity 重建时重复打开同一个文件。
            setIntent(Intent(this, MainActivity::class.java))
        }
    }

    /** 仅可调试安装包：adb 传入 li_bench 参数时在应用进程内跑翻译测速（见 DevBench）。 */
    private fun maybeStartDevBench(intent: Intent?) {
        // 仅可调试安装包：--ez li_fluid true/false 打开/关闭流体模式原型（下一场同传生效；调试包默认开，选择会被记住）。
        if (intent?.hasExtra("li_fluid") == true &&
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) {
            val on = intent.getBooleanExtra("li_fluid", false)
            (application as App).live.fluidDebug.value = on
            com.localinterpreter.tablet.util.AppLog.d("Fluid", "调试开关 流体模式=$on")
        }
        // 仅可调试安装包：--ez li_fluid_tune false 关掉第二版改进，回到第一版行为做对比（默认开）。
        if (intent?.hasExtra("li_fluid_tune") == true &&
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) {
            val on = intent.getBooleanExtra("li_fluid_tune", true)
            (application as App).live.fluidTune.value = on
            com.localinterpreter.tablet.util.AppLog.d("Fluid", "调试开关 第二版改进=$on")
        }
        // 仅可调试安装包：--ez li_fluid_ctx true 打开「强切后带上一段原文」（默认关，见 LiveController.fluidContext）。
        if (intent?.hasExtra("li_fluid_ctx") == true &&
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) {
            val on = intent.getBooleanExtra("li_fluid_ctx", false)
            (application as App).live.fluidContext.value = on
            com.localinterpreter.tablet.util.AppLog.d("Fluid", "调试开关 带前文=$on")
        }
        // 仅可调试安装包：--es li_llm_variant q4/q2/off 临时换内置翻译模型（不写进设置，App 重启就恢复）。
        if (intent?.hasExtra("li_llm_variant") == true &&
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) {
            val v = intent.getStringExtra("li_llm_variant")?.takeIf { it == "q4" || it == "q2" }
            (application as App).llm.debugVariant = v
            com.localinterpreter.tablet.util.AppLog.d("LLM", "调试开关 临时翻译模型=${v ?: "按设置"}")
            // 马上换上并预热，免得第一句真实字幕等模型加载。
            (application as App).llm.warmUpTranslator()
        }
        // 仅可调试安装包：--ez li_spec true 打开投机解码做对比（默认关，不保存；见 LlmService.speculative）。
        if (intent?.hasExtra("li_spec") == true &&
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) {
            val on = intent.getBooleanExtra("li_spec", false)
            (application as App).llm.speculative = on
            com.localinterpreter.tablet.util.AppLog.d("LLM", "调试开关 投机解码=$on")
        }
        // 仅可调试安装包：--ei li_fluid_asr_threads 2 流式识别线程数（默认 1，不保存，下一场同传生效）。
        if (intent?.hasExtra("li_fluid_asr_threads") == true &&
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) {
            val n = intent.getIntExtra("li_fluid_asr_threads", 1).coerceIn(1, 4)
            (application as App).live.fluidAsrThreads.value = n
            com.localinterpreter.tablet.util.AppLog.d("Fluid", "调试开关 流式识别线程=$n")
        }
        // 仅可调试安装包：--ez li_fluid_rust false 流体模式改回 App 自己的 Kotlin 流程（默认走 Rust 核心；记住选择，下一场同传生效）。
        if (intent?.hasExtra("li_fluid_rust") == true &&
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) {
            val on = intent.getBooleanExtra("li_fluid_rust", true)
            (application as App).live.fluidRust.value = on
            com.localinterpreter.tablet.util.AppLog.d(
                "Fluid",
                "调试开关 流体模式走 Rust 核心=$on" +
                    if (com.localinterpreter.tablet.live.RustFluid.engine == null) "（Rust 核心不可用）" else "",
            )
        }
        intent?.getStringExtra("li_sim")?.let { name ->
            // 仅可调试安装包：用 WAV 模拟麦克风跑一场同传（见 DevBench.startSimulatedLive）。
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            com.localinterpreter.tablet.llm.DevBench.startSimulatedLive(application as App, this, name) {
                runOnUiThread {
                    if (!(application as App).live.state.value.running) {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
            return
        }
        val spec = intent?.getStringExtra("li_bench") ?: return
        // 测速期间保持亮屏：一旦锁屏，系统会冻结后台进程，测速就停在半路。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        com.localinterpreter.tablet.llm.DevBench.maybeStart(
            application as App, spec, intent.getIntExtra("li_bench_rounds", 1),
        ) {
            runOnUiThread {
                if (!(application as App).live.state.value.running) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        maybeStartDevBench(intent)
        if (intent.action == Intent.ACTION_VIEW && intent.data != null) {
            openLiveSignal.intValue++
            val st = (application as App).live.state.value
            if (st.running || st.starting) {
                Toast.makeText(this, "请先结束当前同传，再打开新的音频文件", Toast.LENGTH_LONG).show()
            } else {
                startLive {
                    LiveService.startFile(
                        this,
                        intent.getLongExtra("course_id", -1L).takeIf { it > 0 },
                        intent.data!!,
                    )
                }
            }
            setIntent(Intent(this, MainActivity::class.java))
        } else {
            setIntent(intent)
        }
    }

    private fun requestMic(courseId: Long?) {
        pendingCourseId = courseId
        pendingAction = PendingAction.MIC
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startMicService(courseId)
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startMicService(courseId: Long?) {
        startLive { LiveService.startMic(this, courseId) }
    }

    /** 前台服务被系统拒绝时给出提示，而不是让 Activity 直接崩掉。 */
    private fun startLive(action: () -> Unit) {
        try {
            action()
        } catch (t: Throwable) {
            val msg = "无法启动同传：${t.message?.take(80) ?: "系统限制了后台录音"}"
            (application as App).live.reportError(msg)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun requestProjection(courseId: Long?) {
        pendingCourseId = courseId
        pendingAction = PendingAction.SYSTEM
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchProjection(courseId)
        }
    }

    private fun launchProjection(courseId: Long?) {
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
                ?: throw RuntimeException("设备不支持系统音频录制")
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (t: Throwable) {
            val msg = "无法拉起录屏授权：${t.message?.take(80) ?: "系统不支持"}"
            (application as App).live.reportError(msg)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }
}

