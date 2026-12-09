package com.moe.starflow
import com.moe.starflow.translate.widget.*

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import com.moe.starflow.download.ModelDownloadRepository
import com.moe.starflow.model.ModelLifecycleManager
import com.moe.starflow.model.ModelSlotRegistry
import com.moe.starflow.translate.batch.TranslationJobRegistry
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import translationapi.llamacpp.LlamaCppNative

class StarFlowApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        // 日志文件落盘（native 崩溃后日志仍保留）——必须最先初始化
        LogCollector.init(this)
        // 设备信息只记一行：HarmonyOS / EMUI 的兼容问题必须靠 SDK + 厂商 + 型号定位，
        // 缺了这行，用户报「点了没反应」时无法判断底层到底是 API 29 还是 31。
        LogCollector.i(
            "Device",
            "SDK=${Build.VERSION.SDK_INT} release=${Build.VERSION.RELEASE} " +
                "manufacturer=${Build.MANUFACTURER} model=${Build.MODEL}",
        )
        com.moe.starflow.manga.TranslateUtils.init(this)

        // 超分/增强的运行期上下文（阅读器「先超分再翻译」用）。
        // 只持有 applicationContext；放在这里是为了不必给 ReaderPageSource 的两个构造点
        // （阅读器 Activity 与翻译控制器）加 Context 参数。

        // 全局主题（跟随系统/浅色/暗色）：必须在任何 Activity 创建前应用
        ThemeManager.apply(applicationContext)

        // 全局语言：就地改应用基资源 locale（悬浮球/漫画服务等 Service、阅读器/图库等非 BaseActivity
        // 都读应用上下文资源，必须进程级应用，否则它们一直显示系统默认语言中文）
        com.moe.starflow.utils.LanguageManager.applyLanguage(applicationContext)

        // 翻译进度通知通道（必须在 applyLanguage **之后**建，通道名才会用上用户选的语言）。
        // ⚠️ 两条通知路径（整章任务的 TranslationJobService / 阅读器队列的 ReaderTranslationNotify）
        // 都会各自 `ensure`，但**都在"真的开始翻译"之后**才跑 —— 落到 MIUI 的通知设置里就是
        // "应用从没建过这条通道"，用户想提前检查/放开通知也没地方点。启动时先建一次，
        // 幂等、无副作用（只在 O+ 生效）。
        runCatching { com.moe.starflow.translate.batch.TranslationNotifyChannel.ensure(this) }

        // Java 层未捕获异常 → 把堆栈写入 starflow.log（进程死亡前落盘），便于排查闪退。
        // 不打断系统默认处理：先写日志，再交给原 default handler（结束进程 + 系统崩溃报告）。
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                LogCollector.e("UncaughtException", "线程 ${thread.name} 未捕获异常", throwable)
                LogCollector.flush(500L)
            } catch (_: Throwable) {
            }
            prevHandler?.uncaughtException(thread, throwable)
        }

        // 尽早安装 native 崩溃处理器 + 打开统一日志文件：不等本地模型初始化，
        // 覆盖 PP-OCR/ONNX/RT-DETR/sentencepiece/llama.cpp 等所有 native 库的崩溃（8 Elite 场景关键）
        installNativeCrashHandler()

        // LlamaCpp 模型清单/路径尽早就位：TranslatorFactory 是同步调用，需要立刻能读到激活模型
        com.moe.starflow.llamacpp.LlamaCppModelStore.init(this)

        // 进程级本地模型生命周期与统一回收：追踪前后台切换、悬浮球宿主、后台整章任务与内存压力
        ModelSlotRegistry.registerAll()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {
                ModelLifecycleManager.onActivityStarted()
            }
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {
                ModelLifecycleManager.onActivityStopped()
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        GlobalScope.launch(Dispatchers.Default) {
            TranslationJobRegistry.hasActiveJobs.collect { active ->
                ModelLifecycleManager.onBackgroundJobsChanged(active)
            }
        }

        // 记录上次进程退出原因（Android 11+）：崩溃/ANR/被杀/内存不足一律写入日志
        logPreviousExitReasons()

        // Initialize model download repository
        val repo = ModelDownloadRepository.getInstance(this)
        GlobalScope.launch(Dispatchers.IO) {
            try {
                repo.loadModelList()
                repo.initialize()
            } catch (e: Exception) {
                LogCollector.e("StarFlowApp", "Failed to init model download repo", e)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ModelLifecycleManager.onTrimMemory(level)
    }

    /**
     * 安装 native 崩溃处理器（幂等）。调用 LlamaCppNative.nativeSetLogFile 打开统一日志文件 +
     * 安装 SIGSEGV/SIGABRT 等信号处理器。单测 JVM 无 libllamacpp.so → UnsatisfiedLinkError，忽略。
     */
    private fun installNativeCrashHandler() {
        try {
            LogCollector.logFilePath?.let { LlamaCppNative.nativeSetLogFile(it) }
        } catch (_: Throwable) {
        }
    }

    /**
     * 记录上次进程退出原因（Android 11+，ActivityManager.getHistoricalProcessExitReasons）。
     * 崩溃/ANR/被信号杀死/内存不足/冻结 等异常退出写 E 级（红色醒目）；正常退出（主动退出/用户
     * 停止）写 I 级。启动时查询——当前进程尚未退出，返回的是"上一次进程为何退出"。
     */
    private fun logPreviousExitReasons() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val reasons = am.getHistoricalProcessExitReasons(packageName, 0, 5)
            for (r in reasons) {
                if (r.pid == android.os.Process.myPid()) continue  // 理论上不会出现当前进程，防御
                val (label, isError) = exitReasonLabel(r)
                val detail = "退出时间=${r.timestamp} pid=${r.pid} 描述=${r.description ?: ""} 状态=${r.status}"
                if (isError) {
                    LogCollector.e("ExitReason", "上次进程退出(${label}): $detail")
                } else {
                    LogCollector.i("ExitReason", "上次进程退出(${label}): $detail")
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 退出原因 → (标签, 是否异常退出)。异常退出写 E 级，正常退出写 I 级。
     * ⚠️ 只引用 API 30 就存在的常量；FREEZER/PERMISSION_CHANGE/INITIALIZATION_FAILURE 等
     * 高版本常量直接引用会在低版本设备 NoSuchFieldError，统一走 else（未知，仍记 E 级）。
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun exitReasonLabel(r: ApplicationExitInfo): Pair<String, Boolean> = when (r.reason) {
        ApplicationExitInfo.REASON_CRASH -> "崩溃 CRASH" to true
        ApplicationExitInfo.REASON_ANR -> "无响应 ANR" to true
        ApplicationExitInfo.REASON_SIGNALED -> "被信号杀死 SIGNALED" to true
        ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足被杀 LOW_MEMORY" to true
        ApplicationExitInfo.REASON_EXIT_SELF -> "主动退出 EXIT_SELF" to false
        ApplicationExitInfo.REASON_USER_REQUESTED -> "用户或系统清理 USER_REQUESTED" to false
        else -> "其他(${r.reason})" to true
    }
}
