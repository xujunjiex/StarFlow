/*
 * Copyright (C) 2024 murangogo
 *
 * This library is free software; you can redistribute it and/or modify it under
 * the terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation; either version 3 of the License, or (at your option)
 * any later version.
 *
 * This library is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License along
 * with this library; if not, write to the Free Software Foundation, Inc.,
 * 59 Temple Place, Suite 330, Boston, MA 02111-1307 USA
 */

package com.moe.starflow.translate
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Point
import android.widget.Toast
import java.util.LinkedList
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import com.moe.starflow.data.CacheEntry
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.OcrEngineManager
import com.moe.starflow.utils.TextSimilarity
import com.moe.starflow.utils.TranslationExecutionMode
import com.moe.starflow.utils.TranslationBusyRegistry
import com.moe.starflow.utils.LocalTranslationCoordinator
import com.moe.starflow.utils.ThemeManager
import android.view.*
import android.widget.AdapterView
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.moe.starflow.MainActivity
import com.moe.starflow.R
import com.moe.starflow.me.apiconfig.BuiltinProviders
import com.moe.starflow.me.apiconfig.ConfigurationStorage
import com.moe.starflow.manga.engine.OCRTextRecognizer
import com.moe.starflow.manga.OcrLock
import com.moe.starflow.manga.engine.PPOcrModelFiles
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.engine.PPOcrV5Engine
import com.moe.starflow.manga.engine.OcrMemoryException
import com.moe.starflow.manga.engine.PPOcrV6Engine
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.ContextBudget
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.FloatingBallStyle
import com.moe.starflow.utils.FloatingBallTouchHelper
import com.moe.starflow.utils.FloatingWindowOps
import com.moe.starflow.utils.KeystoreManager
import com.moe.starflow.translate.TranslationStatusOverlay
import com.moe.starflow.translate.cc.CcPack
import com.moe.starflow.translate.cc.ChineseConversionTranslation
import com.moe.starflow.translate.cc.ScriptVariant
import com.moe.starflow.utils.UiUtils
import com.moe.starflow.utils.UtilTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import translationapi.azuretranslation.AzureTranslation
import translationapi.baidutranslation.BaiduTranslationImage
import translationapi.baidutranslation.BaiduTranslationText
import translationapi.bingtranslation.BingTranslation
import translationapi.customtranslation.CustomTranslationImage
import translationapi.doubaotranslation.DoubaoTranslation
import translationapi.customtranslation.CustomTranslationText
import translationapi.deepltranslation.DeepLTranslation
import translationapi.niutrans.NiuTranslation
import translationapi.nllbtranslation.NLLBTranslation
import translationapi.tencentcloud.TencentTranslationImage
import translationapi.tencentcloud.TencentTranslationText
import translationapi.TranslatorFactory
import translationapi.volctranslation.VolcTranslation
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

// 发送服务停止广播
object BroadcastAction {
    const val ACTION_FLOATING_BALL_SERVICE_STOPPED = "action_floating_ball_service_stopped"
    const val ACTION_MANGA_SERVICE_STOPPED = "action_manga_floating_service_stopped"
}

// 悬浮球配置
data class FloatingBallConfig(
    val floatingBallInitialX: Int = 80,
    val floatingBallInitialY: Int = 200
)

data class CropViewConfig(
    val cropViewInitialX: Int = 50,
    val cropViewInitialY: Int = 50
)

// 状态
sealed class BallStatus {
    object Normal : BallStatus()
    object Crop : BallStatus()
}

class FloatingBallService : LifecycleService() {

    /** 与 Activity 对称：Service 不走 attachBaseContext 的本地化，这里补上，悬浮菜单随应用语言。 */
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.moe.starflow.utils.LanguageManager.applyLanguage(newBase))
    }
    private lateinit var windowManager: WindowManager
    private lateinit var floatingBallView: View
    private lateinit var translationResultView: TranslationResultView
    /** 在屏的悬浮菜单：AlertDialog 的 window 背景/主题上下文都是建时定死的，主题切换要重建它。 */
    private var menuDialog: android.app.AlertDialog? = null
    private var languageMenuController: FloatingLanguageMenuController? = null
    /** 只合并「提示 / 翻译器重建」；状态失效必须每次回调无条件执行。 */
    private val languageChangeGate = LanguagePairChangeGate(LANGUAGE_CHANGE_COALESCE_MS)
    /** 悬浮球视图是否已添加到窗口（主题重建的守卫，lateinit 用 `?.` 不防未初始化）。 */
    private var ballViewAdded = false
    private lateinit var cropView: CropView

    private var floatingBallParams: WindowManager.LayoutParams? = null
    private var resultViewParams: WindowManager.LayoutParams? = null
    private var cropViewParams: WindowManager.LayoutParams? = null

    private lateinit var prefs: CustomPreference

    // 是否正在翻译，默认false
    private val isTranslating = AtomicBoolean(false)
    private val screenshotBusyHeld = AtomicBoolean(false)
    private val localTranslationLease = java.util.concurrent.atomic.AtomicReference<LocalTranslationCoordinator.Lease?>()
    private val translationGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var textRequest: TranslationRequestSlot? = null

    private fun enterScreenshotBusy() {
        if (screenshotBusyHeld.compareAndSet(false, true)) TranslationBusyRegistry.enter()
    }

    private fun exitScreenshotBusy() {
        if (screenshotBusyHeld.compareAndSet(true, false)) TranslationBusyRegistry.exit()
    }

    private fun releaseLocalTranslationLock() {
        localTranslationLease.getAndSet(null)?.close()
    }

    /** 用户主动停止翻译：忽略本次结果回调、不保存 */
    @Volatile private var translationCancelled = false
    /** 本次翻译是否已有部分结果上屏（本地模型流式出字）：决定单击悬浮球是直接终止还是弹确认 */
    @Volatile private var partialResultShown = false

    // 配置
    private var floatingBallConfig = FloatingBallConfig()
    private var cropViewConfig = CropViewConfig()

    // 手势动作配置
    private var singleClickAction = Constants.BallAction.TRANSLATE
    private var doubleClickAction = Constants.BallAction.AUTO_TRANSLATE
    private var longPressAction = Constants.BallAction.MENU

    // 悬浮球触控助手（服务创建并持有；onDestroy 清理 Handler 回调）
    private var floatingBallTouchHelper: FloatingBallTouchHelper? = null

    // 翻译结果视图状态
    private var isResultViewShowing = false

    /** 自动翻译下「OCR 连续为空」的计数：用于节流提示与自动关闭（见 Decision.Empty 分支） */
    private var autoEmptyStreak = 0

    // 悬浮球状态机
    private var ballStateManager: BallStateManager? = null

    // 当前悬浮球状态
    private var currentBallStatus: BallStatus = BallStatus.Normal

    // 保存裁剪框状态
    private var mRectF: RectF? = null
    /**
     * `mRectF` 是在哪套**显示几何**下选出来的。
     *
     * ⚠️ 必须与 `ensureCropStillValid` 的比较来源**同源**（都用 `getScreenSize()`）。
     * 曾记 `cropView.width/height`（窗口尺寸）而与 `getScreenSize()`（补回屏幕后的尺寸）比较 ——
     * 两者不是同一个量（窗口避开手势条 1080x2356 vs 屏幕 1080x2400），
     * 于是**每次框选都被判「几何变化」**（实测稳态复现，不是偶发）。
     */
    private var mRectFrameSize: android.util.Size? = null
    private var cropDisplayGeometry: DisplayGeometry? = null
    private var displayMonitor: DisplayGeometryMonitor? = null
    private var activeCaptureRequest = -1L


    // 初始化的翻译对象
    private var translatorText: TranslationTextAPI? = null
    private var translatorPic: TranslationPicAPI? = null
    private var imageBusyToken: TranslationBusyRegistry.Token? = null

    // AI 上下文（仅游戏模式：OpenAI 兼容 API + 本地 LlamaCpp，见 ContextBudget）
    private val contextHistory = LinkedList<Pair<String, String>>()
    private var contextEnabled = false
    /**
     * 内存里历史的 token 上限（设置项 `ctx_token_budget`）。
     * ⚠️ 本地 LlamaCpp 的实际预算由**模型自己的 ctx** 决定（[ContextBudget.localHistoryBudget]），
     * 这个值只管住内存不无界增长 —— 见 [ContextBudget] 顶部注释。
     */
    private var contextTokenBudget = ContextBudget.DEFAULT_TOKEN_BUDGET

    // 翻译会话 ID（每次服务启动生成新的）
    private val sessionId = java.util.UUID.randomUUID().toString()

    // 当前游戏翻译周期的耗时追踪记录器
    private val activeGameTraceRef = java.util.concurrent.atomic.AtomicReference<com.moe.starflow.telemetry.PipelineTraceRecorder?>(null)
    private val activeGameApiSpanRef = java.util.concurrent.atomic.AtomicReference<com.moe.starflow.telemetry.PipelineTraceRecorder.SpanHandle?>(null)

    private fun finalizeActiveGameTrace(
        status: String,
        errorNote: String? = null,
        errorLane: String = com.moe.starflow.telemetry.TraceLane.API,
        errorLabel: String = "游戏翻译异常",
        historyId: Long = 0L,
    ) {
        activeGameApiSpanRef.getAndSet(null)?.end()
        val trace = activeGameTraceRef.getAndSet(null) ?: return
        if (!errorNote.isNullOrBlank()) {
            trace.recordError(
                lane = errorLane,
                label = errorLabel,
                note = errorNote,
                fn = "FloatingBallService",
                stage = if (errorLane == com.moe.starflow.telemetry.TraceLane.OCR) "OCR" else "API",
            )
        }
        com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
            this,
            trace.buildSnapshot(status),
            if (historyId > 0L) listOf(com.moe.starflow.telemetry.PipelineTraceKeys.history(historyId)) else emptyList(),
        )
    }

    // 自动翻译相关属性
    @Volatile private var isAutoTranslating = false
    private var pendingAutoStart = false   // 等待权限授权后自动启动
    private var isFullyInitialized = false  // 悬浮球和收集器是否已初始化
    @Volatile private var isMenuShowing = false
    private var wasAutoTranslatingBeforeCrop = false  // 框选前的自动翻译状态
    private val autoTranslateHandler = Handler(Looper.getMainLooper())
    private val isAwaitingScreenshot = AtomicBoolean(false)
    private var lastAutoFrameSeq: Long = -1L
    @Volatile private var idleSinceElapsedMs: Long = 0L
    @Volatile private var lastFrameWakeElapsedMs: Long = 0L
    private var accessibilityBackoffMs: Long = 0L


    // 截图提供者
    private var screenshotProvider: ScreenshotProvider? = null

    companion object {
        /** 自动翻译下连续多少次 OCR 空才提示一次（节流，避免每轮都弹） */
        private const val AUTO_EMPTY_NOTICE_AT = 3
        /** 自动翻译下连续多少次 OCR 空就关闭自动翻译（判定为无内容/受保护区域，避免空转） */
        private const val AUTO_EMPTY_ABORT_COUNT = 20
        /** 录屏模式活跃检测间隔（画面变化/稳定确认/刚完成翻译期） */
        private const val MP_ACTIVE_INTERVAL_MS = 150L
        /** 录屏模式连续静止多久后降频省电 */
        private const val MP_IDLE_BACKOFF_AFTER_MS = 3000L
        /** 录屏模式静止省电兜底间隔（新帧到达会即时唤醒） */
        private const val MP_IDLE_INTERVAL_MS = 500L
        /** 无障碍模式基础检测间隔（避开 Android 11+ ~333ms 系统截图限流） */
        private const val A11Y_BASE_INTERVAL_MS = 400L
        /** 单次截图请求等待返回超时（仅重置截图等待态，不干扰正在运行的 OCR/翻译） */
        private const val CAPTURE_TIMEOUT_MS = 2500L
        /** 录屏新帧唤醒节流间隔 */
        private const val FRAME_WAKE_THROTTLE_MS = 100L
        private const val LANGUAGE_CHANGE_COALESCE_MS = 50L
        private const val FOREGROUND_NOTIFICATION_ID = 34765
        private const val NOTIFICATION_CHANNEL_ID = "screen_capture"

        internal sealed interface AutoOcrAction {
            data class ShowOcrOnly(val ocrText: String) : AutoOcrAction
            data class ShowLruCache(val ocrText: String, val translatedText: String) : AutoOcrAction
            data class ShowDbCache(val ocrText: String, val translatedText: String) : AutoOcrAction
            data class RunTranslate(val ocrText: String) : AutoOcrAction
            data object Ignore : AutoOcrAction
        }

        internal suspend fun resolveAutoOcrAction(
            decision: AutoTranslateEngine.Decision,
            isOcrOnly: Boolean,
            lookupDbCache: suspend (String) -> String?,
        ): AutoOcrAction = when (decision) {
            is AutoTranslateEngine.Decision.CacheHit ->
                if (isOcrOnly) AutoOcrAction.ShowOcrOnly(decision.ocrText)
                else AutoOcrAction.ShowLruCache(decision.ocrText, decision.cachedText)
            is AutoTranslateEngine.Decision.Translate ->
                if (isOcrOnly) AutoOcrAction.ShowOcrOnly(decision.ocrText)
                else {
                    val dbTranslated = lookupDbCache(decision.ocrText)
                    if (dbTranslated != null) AutoOcrAction.ShowDbCache(decision.ocrText, dbTranslated)
                    else AutoOcrAction.RunTranslate(decision.ocrText)
                }
            else -> AutoOcrAction.Ignore
        }
    }

    // 初始化截图提供者（实例归本服务，onDestroy 释放）
    private fun initScreenshotProvider() {
        screenshotProvider = ScreenshotProviderFactory.create(
            this, prefs.getSharedPreferences(), ScreenshotTarget.GAME
        )
        LogCollector.d(TAG, "Screenshot provider initialized: ${screenshotProvider?.javaClass?.simpleName}")
    }

    // 启动前台服务（MediaProjection 模式需要）
    private fun startForegroundForScreenshot() =
        ScreenshotForegroundNotification.start(this, NOTIFICATION_CHANNEL_ID, FOREGROUND_NOTIFICATION_ID)

    // 停止前台服务
    private fun stopForegroundForScreenshot() = ScreenshotForegroundNotification.stop(this)

    // 使用 ScreenshotProvider 截图
    // @return true 截图已启动，false 截图未启动（需要权限等）
    private fun takeScreenshotWithProvider(cropRect: RectF?, offset: Point): Boolean {
        val provider = screenshotProvider ?: return false
        val requestedCrop = cropRect?.let { RectF(it) }
        val requestedOffset = Point(offset)
        val requestedDisplay = com.moe.starflow.utils.DisplaySize.geometry(this)
        val requestId = ScreenshotManager.newRequestId().also { activeCaptureRequest = it }
        LogCollector.d(TAG, "takeScreenshotWithProvider: provider=${provider.javaClass.simpleName}, cropRect=$cropRect")

        if (provider is MediaProjectionProvider) {
            // MediaProjection 模式：需要已初始化（权限在服务启动时请求）
            if (!provider.ensureInitialized()) {
                LogCollector.w(TAG, "MediaProjection not initialized, permission not granted yet")
                showToast(getString(R.string.toast_screen_capture_permission), true)
                return false
            }
            lifecycleScope.launch {
                LogCollector.d(TAG, "Taking MediaProjection screenshot (game mode)")
                // ⚠️ provider 传 null（只要全屏图），裁剪在本服务做 —— 与漫画模式同一语义。
                // 此前传 cropRect 让 provider 裁、再以 ScreenshotData(已裁剪图, null) 发出，
                // 于是 **fullBitmap 名不副实**：下游拿它当全屏原图（几何判据、缓存）全都错。
                // 实测后果：几何判据拿裁剪后的 856x260 与框选时的 1220x2712 比对 → 误判为
                // 「屏幕变了」→ **清掉用户刚框好的区域**（一旋转就中招）。
                val frame = provider.captureFrame()
                if (requestId != activeCaptureRequest) {
                    frame?.bitmap?.recycle()
                    return@launch
                }
                if (frame != null) {
                    ScreenshotManager.emitScreenshot(if (frame.display == requestedDisplay) {
                        ScreenshotManager.createData(frame, requestedCrop, requestedOffset, requestId)
                    } else ScreenshotData(frame.bitmap, null, requestId = requestId), ScreenshotTarget.GAME)
                } else if (!provider.ensureInitialized()) {
                    // Shooter 已断开（系统回收录屏），停止自动翻译并提示重新授权
                    LogCollector.w(TAG, "Shooter not ready, stopping auto-translate")
                    withContext(Dispatchers.Main) {
                        showToast(getString(R.string.toast_capture_disconnected), true)
                        stopAutoTranslate()
                    }
                    isTranslating.set(false)
                } else {
                    // 普通截图失败
                    LogCollector.w(TAG, "Screenshot returned null, retrying")
                    isAwaitingScreenshot.set(false)
                    isTranslating.set(false)
                    if (isAutoTranslating) {
                        autoTranslateHandler.removeCallbacksAndMessages(null)
                        scheduleNextDetection(getAdaptiveDetectIntervalMs())
                    } else {
                        showToast(getString(R.string.toast_capture_failed), true)
                    }
                }
            }
            return true
        } else {
            // AccessibilityService 模式：直接调用（结果通过 ScreenshotManager.screenshotFlow 返回）
            LogCollector.d(TAG, "Taking AccessibilityService screenshot")
            lifecycleScope.launch {
                if (requestId != activeCaptureRequest) return@launch
                provider.takeScreenshot(requestedCrop, requestedOffset, requestId)
            }
            return true
        }
    }

    /**
     * 自适应检测间隔：
     * - 录屏模式：活跃/变化期 150ms，连续静止 3s 后降频 500ms 省电（新帧到达即时唤醒）；
     * - 无障碍模式：基础 400ms，触发系统限流时自动退避，成功后恢复。
     */
    private fun getAdaptiveDetectIntervalMs(): Long {
        if (screenshotProvider is MediaProjectionProvider) {
            val engine = autoTranslateEngine
            if (engine != null && engine.isIdleState() && idleSinceElapsedMs > 0L) {
                val idleFor = android.os.SystemClock.elapsedRealtime() - idleSinceElapsedMs
                if (idleFor >= MP_IDLE_BACKOFF_AFTER_MS) {
                    return MP_IDLE_INTERVAL_MS
                }
            }
            return MP_ACTIVE_INTERVAL_MS
        }
        return if (accessibilityBackoffMs > 0L) accessibilityBackoffMs else A11Y_BASE_INTERVAL_MS
    }

    /**
     * 获取屏幕真实物理像素尺寸（横屏/竖屏都正确，包含系统栏区域）
     * currentWindowMetrics.bounds 返回的是窗口内容区域（减去系统栏），不是真实屏幕尺寸
     */
    @Suppress("DEPRECATION")
    private fun getScreenSize(): android.util.Size {
        val p = com.moe.starflow.utils.DisplaySize.size(this)
        return android.util.Size(p.x, p.y)
    }

    /**
     * 屏幕旋转时：旧框选坐标（属于旋转前的坐标系）几何上已失效，
     * 强制置空 mRectF 要求重新框选；若正在自动翻译则停止，避免用错误坐标继续翻译。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        displayMonitor?.check()
        // ⚠️ 上报当前朝向：转屏后这是进程里**唯一新鲜**的方向信号。
        // 不报的话，DisplaySize 会拿「框选窗已移除→窗口读数陈旧」+「Display 冻结」两个
        // 都指向旧方向的来源去建帧 → 设备已横屏而帧仍是竖屏 → OCR 跑在转了 90° 的图上
        // → 识别 0 结果（实测 00:06:47 shot OK: 1220x2712，而当时设备是横屏）。
        val nowLandscape =
            newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        // ⚠️ **先读旧朝向，再上报新朝向**。反过来的话下面那个比较会拿刚写进去的值跟自己比，
        // 条件恒为假 → `clearCropForScreenChange()` 一次都不执行 → 整个「回退全屏 + 提示」
        // 链路被静默关掉（实测踩过：两模式的回退与提示完全失效）。
        val knownBefore = com.moe.starflow.utils.DisplaySize.currentOrientation()
        com.moe.starflow.utils.DisplaySize.reportOrientation(nowLandscape)
        // ⚠️ 这里**直接**清框，不经过任何几何查询：本回调被触发本身就是「显示变了」的确证，
        // 而几何查询（getScreenSize → CropView.onSizeChanged 上报）在框选确认、CropView
        // 已移除之后是**冻结**的，问它必然答「没变」。用过期的判据去决定要不要失效，
        // 正是此前反复出错的模式（见 ensureCropStillValid 的注释）。
        // 横→竖、竖→横两个方向都会走到这里。
        // ⚠️ 只在本回调**朝向真的翻转**时清框。`onConfigurationChanged` 对**任何**配置变更
        // 都会触发（改字号 / 语言 / 密度 / uiMode…），那些不涉及坐标，无条件清框会把用户
        // 刚框好、正在自动翻译的会话平白毁掉。
        //
        // 比较基准是「上报**之前**的已知朝向」（= 我们正在用的几何）：
        // `knownBefore == null` 说明还没有任何几何信息，此时**照清不误** ——
        // 宁可多清一次（用户重框一次），也不要漏掉转屏导致按旧坐标出结果。
        if (knownBefore == null || knownBefore != nowLandscape) clearCropForScreenChange()
    }

    // 缓存管理
    private lateinit var cacheManager: TranslationCacheManager
    // 手动模式第一层（同画面像素快检）缓存
    private val manualFrameCache = GameManualFrameCache()

    // 自动翻译引擎
    @Volatile private var autoTranslateEngine: AutoTranslateEngine? = null

    // OCR 引擎（手动翻译时使用）
    private lateinit var ocrEngine: GameOcrEngine

    // 游戏翻译调试浮窗
    private var gameDebugOverlay: GameDebugOverlay? = null
    private var translateStartTime = 0L

    // 翻译状态提示条
    private lateinit var statusOverlay: TranslationStatusOverlay

    // 重新翻译用：记录最近一次翻译的原文
    private var lastTranslatedSource: String? = null

    // 上屏用：**本条结果**对应的原文（图片翻译没有原文文本 → null）。
    // ⚠️ 不能拿 lastTranslatedSource 顶替：它属于「重新翻译」的语义，图片翻译不更新它，
    // 用它拼「同时显示原文」会把上一次文本翻译的原文贴到这次图片译文上。
    private var lastRenderedSource: String? = null

    // 用户自定义文本处理脚本（翻译前 / 翻译后），默认关闭；onCreate 读一次，prefs 变化时更新。
    // 一次翻译用同一份快照：在途翻译不因中途改设置而前后半段用不同脚本。
    // 脚本在 Dispatchers.Default 上执行（见 preprocessSource / postprocessTranslation），
    // 因此这三个字段要能被后台线程安全读到。
    @Volatile private var textTransformEnabled = TextTransformScripts.DEFAULT_ENABLED
    @Volatile private var textTransformPreScript = TextTransformScripts.IDENTITY_SCRIPT
    @Volatile private var textTransformPostScript = TextTransformScripts.IDENTITY_SCRIPT

    // 最近成功译文（本次服务会话内有效，只在主线程读写）。
    // 决定结果浮窗显示 1 条（默认，与旧版一致）还是最近 N 条；失败/流式/仅 OCR 不入队。
    private val recentResults = GameRecentResultQueue()

    // 「多条显示」开关（GameRecentResults.KEY_ENABLED）：onCreate 读一次，prefs 变化时更新。
    private var recentResultsEnabled = GameRecentResults.DEFAULT_ENABLED

    // SharedPreferences listener（防止被 GC 回收）
    private var prefChangeListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    // 悬浮球图标变更广播接收器（防止被 GC 回收，跨 onCreate/onDestroy 复用同一实例）
    private var iconChangeReceiver: android.content.BroadcastReceiver? = null

    // 引擎值常量
    private val ENGINE_MLKIT = 0
    private val ENGINE_V5 = 1
    private val ENGINE_V6 = 3

    // 游戏/视频只循环通用 OCR 引擎；RT-MANGA 组在这些模式下映射为 ML Kit。
    private val engineCycle = intArrayOf(ENGINE_V5, ENGINE_V6, ENGINE_MLKIT)

    /** 引擎值 → 显示名称（单一声源）；ctx 决定本地化（Service 传 dialogContext） */
    private fun engineLabel(value: Int, ctx: android.content.Context = this): String = when (value) {
        ENGINE_V5 -> ctx.getString(R.string.game_ocr_engine_ppocr)
        ENGINE_V6 -> ctx.getString(R.string.game_ocr_engine_ppocrv6)
        else -> ctx.getString(R.string.game_ocr_engine_mlkit)
    }

    private fun isGameDebugEnabled(): Boolean =
        prefs.getBoolean("Game_Translate_Debug_View", false)

    /** 当前游戏/视频 OCR 引擎值（RT-MANGA 组在此映射为 ML Kit）。 */
    private fun currentGameOcrEngineValue(): Int =
        OcrEngineManager.getGameVideoOcrEngineGroup(prefs.getSharedPreferences()).gameEngine

    private fun getOcrEngineName(): String =
        if (TranslationExecutionMode.isImage(this)) {
            getString(R.string.engine_status_image, ImageTranslatorFactory.label(this, prefs))
        } else {
            engineLabel(currentGameOcrEngineValue())
        }

    /** 图片模式不创建本地 OCR；从图片模式切回文本模式时按需创建。 */
    private fun ensureOcrEngine() {
        if (!::ocrEngine.isInitialized) {
            ocrEngine = GameOcrEngine(this) { msg -> showToast(msg, true) }
        }
    }

    /**
     * 游戏模式竖排读取方向（`Game_Text_Direction`）。
     *
     * 每次识别**现读**（非缓存字段），设置改动即时生效。
     * 仅 PP-OCRv5/v6 会用它排序；ML Kit 使用自身阅读序。
     */
    private fun readVerticalDirection(): TextDirection {
        val dir = com.moe.starflow.manga.types.VerticalFlow
            .fromPref(prefs.getString("Game_Text_Direction", "0"))
            .toTextDirection()
        // 排「识别方向 / 横竖屏」类问题的观测点：方向设置本身、以及本次是否开了调试开关。
        // enableDebugLogging 打开后 PPOcrDetGeometry 会逐框打印判定依据（见其注释）。
        if (isGameDebugEnabled()) {
            LogCollector.d(
                TAG,
                "readVerticalDirection: Game_Text_Direction=" +
                    "${prefs.getString("Game_Text_Direction", "0")} → $dir, " +
                    "det逐框诊断=${com.moe.starflow.manga.engine.PPOcrDetGeometry.enableDebugLogging}"
            )
        }
        return dir
    }

    private fun showDebugOverlay() {
        if (!isGameDebugEnabled()) return
        if (gameDebugOverlay == null) {
            gameDebugOverlay = GameDebugOverlay(this)
        }
        gameDebugOverlay?.show()
    }

    private fun hideDebugOverlay() {
        gameDebugOverlay?.hide()
    }

    private fun updateDebugStatus(
        status: String,
        similarity: Float = -1f,
        cacheSource: String = "",
        elapsedMs: Long = -1L,
        diffRatio: Float = -1f
    ) {
        if (!isGameDebugEnabled()) return
        gameDebugOverlay?.update(
            status = status,
            ocrEngine = getOcrEngineName(),
            similarity = similarity,
            cacheSource = cacheSource,
            elapsedMs = elapsedMs,
            diffRatio = diffRatio
        )
    }

    override fun onCreate() {
        super.onCreate()
        LogCollector.d(TAG, "FloatingBallService onCreate")
        // 互斥：停止漫画翻译服务
        try {
            stopService(Intent(this, com.moe.starflow.manga.MangaFloatingService::class.java))
        } catch (e: Exception) {
            LogCollector.w(TAG, "Could not stop MangaFloatingService", e)
        }
        com.moe.starflow.model.ModelLifecycleManager.registerHost("floating_ball")
        prefs = CustomPreference.getInstance(this)

        // 注册悬浮球图标变更广播（Personalization 设置页改图标时实时刷新）
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
                val key = intent?.getStringExtra("extra_icon_key") ?: return
                if (key == "Icon_Game") {
                    // 重读状态机的 Idle 图标路径
                    ballStateManager?.setState(BallStateManager.State.Idle)
                }
            }
        }
        iconChangeReceiver = receiver
        androidx.localbroadcastmanager.content.LocalBroadcastManager.getInstance(this)
            .registerReceiver(receiver, android.content.IntentFilter("action_floating_ball_icon_changed"))
        statusOverlay = TranslationStatusOverlay.getInstance(this)
        // 读取手势动作配置
        singleClickAction = Constants.BallAction.fromValue(prefs.getString("Ball_Gesture_Single_Click", "0").toIntOrNull() ?: 0)
        doubleClickAction = Constants.BallAction.fromValue(prefs.getString("Ball_Gesture_Double_Click", "2").toIntOrNull() ?: 2)
        longPressAction = Constants.BallAction.fromValue(prefs.getString("Ball_Gesture_Long_Press", "1").toIntOrNull() ?: 1)
        // 读取 AI 上下文设置（预算档位 = token，不是轮数）
        contextEnabled = prefs.getBoolean("game_context_enabled", false)
        contextTokenBudget = ContextBudget.budgetOf(prefs)
        // 结果浮窗显示设置：多条显示开关 + 条数
        recentResultsEnabled = GameRecentResults.isEnabled(prefs)
        recentResults.setLimit(GameRecentResults.countOf(prefs))
        // 文本处理脚本（翻译前 / 翻译后）
        applyTextTransformPrefs()

        // 先初始化截图提供者，再检查权限（权限检查在悬浮球创建之前）
        initScreenshotProvider()

        if (screenshotProvider is MediaProjectionProvider) {
            startForegroundForScreenshot()
            if (!(screenshotProvider as MediaProjectionProvider).ensureInitialized()) {
                // 未授权：弹授权对话框，延迟初始化（不创建悬浮球）
                LogCollector.d(TAG, "MediaProjection needs permission, deferring init")
                ScreenCapturePermissionActivity.start(this, "game")
                // 服务继续运行但不显示悬浮球，等授权后再初始化
                return
            }
        }

        // 权限就绪，正常初始化
        fullInit()

        // 监听源语言、引擎、AI 上下文变化，实时检查语言/模型提示并刷新上下文设置
        val watchedKeys = setOf(
            "Source_Language",
            "Target_Language",
            "Game_OCR_Engine",
            OcrEngineManager.PREF_KEY,
            "game_context_enabled",
            // 竖排读取方向：每次识别时现读（见 readVerticalDirection），此处置入只为
            // 「设置页改动后立刻重建 translator / 刷新提示」，不影响取值的实时性
            "Game_Text_Direction"
        )
        val styleKeys = setOf(
            "Custom_Result_Font_Size",
            "Custom_Result_Font_Color",
            "Custom_Result_Background_Color",
            "Custom_Result_Font",
            "text_shadow_enabled"
        )
        prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when {
                key == "game_context_enabled" -> contextEnabled = prefs.getBoolean("game_context_enabled", false)
                // 上下文长度（token 预算）改动 → 现读，下一次翻译即按新预算裁剪
                key == ContextBudget.KEY_TOKEN_BUDGET -> contextTokenBudget = ContextBudget.budgetOf(prefs)
                // 结果浮窗显示设置：改完立刻按新设置重画（多条 ↔ 单条、条数增减）
                key == GameRecentResults.KEY_ENABLED -> {
                    recentResultsEnabled = GameRecentResults.isEnabled(prefs)
                    rerenderResults()
                }
                key == GameRecentResults.KEY_COUNT -> {
                    recentResults.setLimit(GameRecentResults.countOf(prefs))
                    rerenderResults()
                }
                // 游戏分屏翻译：不在游戏画面显示结果浮窗
                // → 立刻收起 / 恢复，不打断在途翻译（框选、截图、OCR、入库都不依赖这个窗口）
                key == GameRecentResults.KEY_HIDE -> applyResultOverlayVisibility()
                // 翻译模型 / 聚合 AI 厂商 / 自定义 API / GGUF 模型 / 简繁策略任一变更：先释放旧实例再重建
                translationapi.TranslatorFactory.isTextTranslatorPrefKey(key) -> {
                    autoTranslateEngine?.onApiConfigChanged()
                    manualFrameCache.clear()
                    lastAutoFrameSeq = -1L
                    if (!TranslationExecutionMode.isImage(this)) {
                        translatorText?.release()
                        translatorText = TranslatorFactory.create(this, prefs, TranslatorFactory.Mode.GAME)
                        if (translatorText == null) LogCollector.e(TAG, "翻译引擎重建失败")
                    }
                    if (isAutoTranslating) scheduleNextDetection(0L)
                }
                // 执行模式/图片接口切换：图片接口与文本接口不是同一套实例，必须重建
                key == TranslationExecutionMode.KEY ||
                    key == "Pic_API" || key == "Custom_Pic_API" -> rebuildTranslatorForMode()
                key == "Source_Language" || key == "Target_Language" -> handleLanguagePairChanged()
                key in watchedKeys -> {
                    if (key == "Game_OCR_Engine" || key == OcrEngineManager.PREF_KEY || key == "Game_Text_Direction") {
                        autoTranslateEngine?.onOcrEngineChanged()
                        manualFrameCache.clear()
                        lastAutoFrameSeq = -1L
                        if (isAutoTranslating) scheduleNextDetection(0L)
                    }
                    checkLanguageHints()
                }
                // 悬浮球大小 / 透明度：设置页拖完立刻应用到在屏的球
                key in FloatingBallStyle.KEYS -> applyBallStyle()
                // 主题切换：Service 不随 AppCompat 重建，在屏的悬浮球/弹窗要手动重建才跟上
                key == ThemeManager.KEY -> rebuildThemedWindows()
                // 文本处理脚本：改完下一次翻译即生效（在途翻译保持开始时的脚本）
                key == TextTransformScripts.KEY_ENABLED ||
                    key == TextTransformScripts.KEY_PRE ||
                    key == TextTransformScripts.KEY_POST -> applyTextTransformPrefs()
                key in styleKeys -> {
                    // 设置页改了字号/字体/颜色 → 立即应用到翻译结果 view
                    translationResultView.applyStyle()
                }
            }
        }
        prefs.getSharedPreferences().registerOnSharedPreferenceChangeListener(prefChangeListener)
        checkLanguageHints()

        LogCollector.d(TAG, "FloatingBallService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra("PERMISSION_RESULT", false) == true) {
            LogCollector.d(TAG, "Permission granted, initializing Shooter")
            val initialized = (screenshotProvider as? MediaProjectionProvider)?.ensureInitialized() ?: false
            LogCollector.d(TAG, "Shooter init result: $initialized")
            if (initialized) {
                // 如果悬浮球还没创建（onCreate 被跳过了），现在初始化
                if (!isFullyInitialized) fullInit()
                if (pendingAutoStart) {
                    pendingAutoStart = false
                    LogCollector.d(TAG, "Starting pending auto-translate")
                    startAutoTranslate()
                } else if (isAutoTranslating) {
                    LogCollector.d(TAG, "Resuming auto-translate")
                    scheduleNextDetection(0L)
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun fullInit() {
        if (isFullyInitialized) return
        isFullyInitialized = true
        initialize()
        displayMonitor = DisplayGeometryMonitor(this) {
            if (isTranslating.get()) cancelInFlightTranslation(showMessage = false)
            clearCropForScreenChange()
            applyBallStyle()
        }
        setupScreenshotCollector()
        StarFlowTileService.requestRefresh(this)
        LogCollector.d(TAG, "Full initialization complete")
    }

    @SuppressLint("InflateParams")
    private fun initialize() {
        // 初始化缓存管理器
        cacheManager = TranslationCacheManager(this)
        LogCollector.d(TAG, "缓存管理器初始化完成")

        // 初始化翻译API
        LogCollector.d(TAG, "开始初始化翻译 API, Text_API=${prefs.getInt("Text_API", Constants.TextApi.BING.id)}, imageMode=${TranslationExecutionMode.isImage(this)}")
        try {
            if (TranslationExecutionMode.isImage(this)) {
                translatorPic = ImageTranslatorFactory.create(this, prefs)
                if (translatorPic == null) {
                    LogCollector.e(TAG, "图片翻译 API 初始化失败")
                    showToast(getString(R.string.image_translate_api_not_configured), true)
                }
            } else {
                translatorText = TranslatorFactory.create(this, prefs, TranslatorFactory.Mode.GAME)
                if (translatorText == null) {
                    LogCollector.e(TAG, "翻译 API 初始化失败")
                    showToast(getString(R.string.toast_engine_init_failed))
                }
                ensureOcrEngine()
            }
        } catch (e: Exception){
            LogCollector.e(TAG, "翻译 API 初始化失败", e)
            showToast(getString(R.string.toast_init_error_format, e.message ?: ""))
        }

        // 显示翻译 API 初始化成功的消息
        if (translatorText != null || translatorPic != null) {
            val apiName = if (translatorText != null) {
                translatorText!!.effectiveEngineName
            } else {
                translatorPic!!::class.simpleName ?: "Pic API"
            }
            LogCollector.d(TAG, "翻译 API 初始化成功: $apiName")
            showToast(getString(R.string.toast_engine_init_ok, apiName))
        }

        // 新会话开始：翻译器刚创建（或拿到共享的 LlamaCpp 实例）→ 清掉可能残留的上下文
        clearContext()

        // 初始化 OCR 引擎（图片模式完全不使用本地 OCR）
        if (!TranslationExecutionMode.isImage(this)) {
            ensureOcrEngine()
            LogCollector.d(TAG, "OCR 引擎初始化: ${getOcrEngineName()}")
        }
        // 游戏调试开关同时打开 det 后处理的逐框诊断（默认关闭、零开销）
        com.moe.starflow.manga.engine.PPOcrDetGeometry.enableDebugLogging = isGameDebugEnabled()

        windowManager = com.moe.starflow.translate.screenshot.OverlayWindow.context(this)
            .getSystemService(WINDOW_SERVICE) as WindowManager

        // 创建悬浮窗参数
        floatingBallParams = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            format = PixelFormat.RGBA_8888
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.START or Gravity.TOP
            x = floatingBallConfig.floatingBallInitialX
            y = floatingBallConfig.floatingBallInitialY
        }

        // 设置裁剪框视图参数（必须用屏幕真实尺寸，MATCH_PARENT 会被系统栏截断）
        val cropScreenSize = getScreenSize()
        cropViewParams = com.moe.starflow.translate.screenshot.OverlayWindow.fullDisplayParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            // ⚠️ 用 MATCH_PARENT 而不是像素值钉死：Service 的 Display 取值会被冻结在
            // 进程初始化方向，照它定尺寸会让框选窗口与真实显示不一致 —— CropView 用
            // 自己的 width/height 算居中框，于是横屏下叠出竖屏形状的框（用户实测报障）。
            // MATCH_PARENT 由 WMS 按**当前**显示几何解析。
            //
            // ⚠️ 必须 ALWAYS：默认挖孔模式下窗口会**避开刘海**（横屏实测：display 2712x1220，
            // 窗口只有 2574x1220、原点 (138,0)），于是「窗口坐标」与「显示坐标」相差 138px ——
            // 而结果浮层的 x/y 是按显示原点解释的，crop.left 却是窗口局部坐标，
            // 翻译结果因此整体偏移（竖屏刘海在顶部、窗口铺满，所以只有横屏暴露）。
            // 让窗口覆盖整个 display，两套坐标即重合，无需任何补偿。
            com.moe.starflow.translate.screenshot.OverlayWindow.applyFullDisplayCutout(this)
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            gravity = Gravity.START or Gravity.TOP
            x = 0
            y = 0
        }

        // 创建悬浮球视图
        floatingBallView = LayoutInflater.from(this).inflate(R.layout.floatball_layout, null)
        // UI 同步字体（开关开启时）：Service 无 Factory2，树遍历应用
        com.moe.starflow.utils.FontSync.applyToTree(floatingBallView!!)
        applyBallIcon()

        // 创建翻译结果视图
        resultViewParams = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.CENTER
            x = 0
            y = 0
        }
        translationResultView = TranslationResultView(this, windowManager, resultViewParams!!)
        translationResultView.onClose = {
            // 翻译中且已有部分结果上屏 → 确认弹窗（避免误丢已出结果）；否则直接关闭
            if (isTranslating.get() && partialResultShown) {
                showStopTranslationDialog()
            } else {
                removeResultView()
            }
        }
        translationResultView.onRetranslate = { retranslateCurrentText() }
        translationResultView.applyStyle()  // 读取 text_shadow_enabled 覆盖 init 块中的硬编码 setShadowLayer

        // 创建裁剪框视图
        cropView = CropView(this)

        // 设置悬浮球图标
        // 一次性迁移：旧 Custom_Floating_Pic 首次遇到时复制到 Icon_Game
        if (!prefs.contains("Icon_Game")) {
            val legacy = prefs.getString("Custom_Floating_Pic", "")
            if (legacy.isNotEmpty()) prefs.setString("Icon_Game", legacy)
        }

        applyBallIcon()
        // 悬浮球大小 / 透明度（个性化设置；改完由 prefChangeListener 实时应用）
        val ballPrefs = prefs.getSharedPreferences()
        FloatingBallStyle.apply(floatingBallView, ballPrefs)
        // 球变大只向右下长 → 上次停在贴边位置的球会有一部分在屏外：加进窗口前按新尺寸夹一次
        // （此处尚未 addView，直接改参数即可，不需要 updateViewLayout）
        val ballScreen = getScreenSize()
        FloatingBallStyle.clampIntoDisplay(
            floatingBallParams, FloatingBallStyle.sizePx(this, ballPrefs),
            ballScreen.width, ballScreen.height
        )

        // 添加到窗口
        windowManager.addView(floatingBallView, floatingBallParams)
        ballViewAdded = true
        ballStateManager = BallStateManager(this, floatingBallView, BallStateManager.Mode.Game)
        ballStateManager?.setState(BallStateManager.State.Idle)

        // 游戏翻译调试浮窗
        if (isGameDebugEnabled()) {
            showDebugOverlay()
        }

        // 设置点击接收器
        setupTouchListener()

        // 悬浮球/结果框/翻译浮层的配色跟着应用主题（Service 自己不随 AppCompat 重建）
        rebuildThemedWindows()
    }

    /** 按 Icon_Game 加载悬浮球图标（自定义图标缺失时回退默认图）。建球与重建共用。 */
    private fun applyBallIcon() {
        val iconView = floatingBallView.findViewById<ImageView>(R.id.floating_ball_icon) ?: return
        val iconName = prefs.getString("Icon_Game", "game-1.进入游戏-启动游戏界面.png")
        if (iconName.isEmpty()) {
            iconView.setImageResource(R.mipmap.icon_game_default)
            return
        }
        try {
            val iconFile = File(getExternalFilesDir(null), "icon/$iconName")
            if (iconFile.exists()) {
                val bitmap = BitmapFactory.decodeFile(iconFile.absolutePath)
                if (bitmap != null) iconView.setImageBitmap(bitmap)
                else iconView.setImageResource(R.mipmap.icon_game_default)
            } else {
                iconView.setImageResource(R.mipmap.icon_game_default)
            }
        } catch (e: Exception) {
            iconView.setImageResource(R.mipmap.icon_game_default)
        }
    }

    /** 把「悬浮球大小 / 透明度」设置应用到在屏的球（球还没加进窗口时跳过）。 */
    private fun applyBallStyle() {
        if (!ballViewAdded) return
        val screen = getScreenSize()
        FloatingWindowOps.applyBallStyle(
            this, prefs.getSharedPreferences(), floatingBallView,
            floatingBallParams, screen.width, screen.height, windowManager
        )
    }

    /**
     * 应用主题切换后重建在屏窗口。
     *
     * 悬浮窗是长命 Service，`AppCompatDelegate` 重建 Activity 时不会重建它，Service 自己的
     * Resources 又恒定跟随系统 → 不主动重建的话：开着的弹窗要等用户关掉重开才变色，悬浮球
     * 和结果框则一直停在旧配色。这里把三处都按当前主题重做（配色都在代码里，无状态可保留）。
     */
    private fun rebuildThemedWindows() {
        // lateinit 字段在服务刚起、球还没加进窗口时不可读（`?.` 不防未初始化），先挡住
        if (!ballViewAdded) return

        // 1) 悬浮球图标：自定义图标是用户自己的 PNG/webp，不能变色 → 用与主题同源的底色盘托住它
        floatingBallView.setBackground(ThemeManager.ballPlateDrawable(this))

        // 2) 翻译结果框：背景/文字色由 CustomPreference + 语义色在构造时定死，重建才生效
        translationResultView.applyStyle()

        // 3) 在屏的悬浮菜单：AlertDialog 的 window 背景也是建时一次性设的，只能重建
        val menu = menuDialog
        if (menu != null && menu.isShowing) {
            isMenuShowing = false
            languageMenuController?.dismissSubDialog()
            languageMenuController = null
            menu.setOnDismissListener(null)   // 别让 dismiss 把重建出来的菜单标记抹掉
            menu.dismiss()
            showLongPressMenu()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchListener() {
        val params = floatingBallParams ?: return
        floatingBallTouchHelper = FloatingBallTouchHelper(
            ballView = floatingBallView,
            params = params,
            windowManager = windowManager,
            screenSize = { getScreenSize() },
            ballSizePx = { FloatingBallStyle.sizePx(this, prefs.getSharedPreferences()) },
            ballAlpha = { FloatingBallStyle.alpha(prefs.getSharedPreferences()) },
            onSingleTap = { executeAction(singleClickAction) },
            onDoubleTap = { executeAction(doubleClickAction) },
            onLongPress = { executeAction(longPressAction) },
            config = FloatingBallTouchHelper.Config(
                longPressDelayMs = prefs.getLong("Custom_Long_Press_Delay", 300L)
            ),
        ).also { it.attach() }
    }

    private fun showLongPressMenu() {
        val ocrLabel = getOcrEngineLabel()
        // ⚠️ 必须传 ThemeManager.dialogContext：Service 自己拿的是系统默认浅色主题，
        // 标题/正文恒为深色字，压在随主题翻深的背景上会看不清
        val dlgCtx = ThemeManager.dialogContext(this)
        val showModeSwitch = prefs.getBoolean(FloatingBallMode.PREF_MODE_SWITCH_ENABLED, false)
        val result = Dialogs.menuDialog(dlgCtx, isAutoTranslating, ocrLabel, showModeSwitch)
        val dialog = result.dialog
        val listView = result.listView
        val dlgBg = result.backgroundRes

        languageMenuController?.dismissSubDialog()
        languageMenuController = FloatingLanguageMenuController(
            service = this,
            mode = FloatingLanguageCatalog.FloatingMode.GAME,
            rootView = result.rootView,
            prefs = prefs,
            isAutoTranslating = { isAutoTranslating },
            onToast = { showToast(it, true) },
            onLanguageChanged = { handleLanguagePairChanged() },
        )

        listView.onItemClickListener = object : AdapterView.OnItemClickListener {
            override fun onItemClick(p0: AdapterView<*>?, p1: View?, p2: Int, p3: Long) {
                when (result.actions.getOrNull(p2) ?: return) {
                    GameMenuAction.CROP_POSITION -> {
                        when (currentBallStatus) {
                            is BallStatus.Crop -> showToast(getString(R.string.repeat_crop), true)
                            is BallStatus.Normal -> setCropView()
                        }
                        dialog.dismiss()
                    }
                    GameMenuAction.FONT_SIZE -> {
                        if (isAutoTranslating) {
                            showToast(getString(R.string.auto_translate_disabled_hint), true)
                        } else {
                            showFontSizeDialog()
                            dialog.dismiss()
                        }
                    }
                    GameMenuAction.OCR_ENGINE -> {
                        if (isAutoTranslating) {
                            showToast(getString(R.string.auto_translate_disabled_hint), true)
                        } else {
                            // 循环切换，不关闭菜单
                            val ocrIdx = result.actions.indexOf(GameMenuAction.OCR_ENGINE)
                            cycleOcrEngine()
                            val adapter = listView.adapter as MenuDialogAdapter
                            adapter.updateLabel(
                                ocrIdx,
                                dlgCtx.getString(R.string.game_ocr_engine_label) + "\n" + getOcrEngineLabel(dlgCtx),
                            )
                        }
                    }
                    GameMenuAction.HISTORY -> {
                        showTranslationHistoryDialog()
                        dialog.dismiss()
                    }
                    GameMenuAction.AUTO_TRANSLATE -> {
                        toggleAutoTranslate()
                        dialog.dismiss()
                    }
                    GameMenuAction.SWITCH_MANGA -> {
                        if (isAutoTranslating) {
                            showToast(getString(R.string.floating_menu_cannot_switch_auto), true)
                        } else {
                            QuickTileLaunchActivity.launch(this@FloatingBallService, FloatingBallMode.MANGA)
                            dialog.dismiss()
                        }
                    }
                    GameMenuAction.CLOSE_BALL -> {
                        if (isAutoTranslating) {
                            showToast(getString(R.string.game_cannot_close_ball), true)
                        } else {
                            stopServiceAndRemoveViews()
                            dialog.dismiss()
                        }
                    }
                    GameMenuAction.BACK_MAIN -> {
                        backToMainActivity()
                        dialog.dismiss()
                    }
                }
            }
        }
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(dlgBg)
        val menuScreenSize = getScreenSize()
        FloatingWindowOps.applyMenuWindowSize(dialog, resources, menuScreenSize.width, menuScreenSize.height)
        menuDialog = dialog
        isMenuShowing = true
        dialog.setOnDismissListener {
            isMenuShowing = false
            menuDialog = null
            languageMenuController?.dismissSubDialog()
            languageMenuController = null
        }
    }

    private fun getOcrEngineLabel(): String = getOcrEngineLabel(this)

    /** 引擎标签的本地化跟随**弹窗上下文**：Service 自己的 Resources 不随 App_Language 变。 */
    private fun getOcrEngineLabel(ctx: android.content.Context): String {
        if (TranslationExecutionMode.isImage(ctx)) {
            return ctx.getString(
                R.string.engine_status_image,
                ImageTranslatorFactory.label(ctx, prefs),
            )
        }
        val engineVal = currentGameOcrEngineValue()
        val label = engineLabel(engineVal, ctx)
        LogCollector.d(TAG, "getOcrEngineLabel: raw=$engineVal → label=$label")
        return label
    }

    /** 循环切换 OCR 引擎：v5 → v6 → ML Kit → v5 */
    private fun cycleOcrEngine() {
        if (TranslationExecutionMode.isImage(this)) {
            showToast(getString(R.string.image_mode_ocr_engine_disabled), true)
            return
        }
        val current = currentGameOcrEngineValue()
        val currentIdx = engineCycle.indexOf(current).coerceAtLeast(0)

        // 循环查找下一个可用引擎（跳过未下载的）
        var nextIdx = currentIdx
        var next: Int
        do {
            nextIdx = (nextIdx + 1) % engineCycle.size
            next = engineCycle[nextIdx]
        } while (!isEngineAvailable(next) && nextIdx != currentIdx)

        if (!isEngineAvailable(next)) {
            showToast(getString(R.string.toast_no_ocr_engine), true)
            return
        }

        prefs.setIntSync("Game_OCR_Engine", next)   // 兼容保留（不再作为事实来源）
        val group = OcrEngineManager.groupForGameVideoEngine(next)
        OcrEngineManager.setOcrEngineGroup(prefs.getSharedPreferences(), group)
        val label = engineLabel(next)
        val fromLabel = engineLabel(current)

        LogCollector.d(TAG, "OCR 引擎切换: $fromLabel($current) → $label($next)")
        showToast(getString(R.string.game_ocr_engine_label) + "\n" + label, true)

        autoTranslateEngine?.onOcrEngineChanged()
        manualFrameCache.clear()
        lastAutoFrameSeq = -1L
        releaseEngine(current)
        initEngineAsync(next)
    }

    private fun isEngineAvailable(engine: Int): Boolean = when (engine) {
        ENGINE_V5 -> PPOcrModelFiles.isV5DetDownloaded(this) && PPOcrModelFiles.isV5RecZhDownloaded(this)
        ENGINE_V6 -> true  // small 内置，始终可用
        ENGINE_MLKIT -> true
        else -> false
    }

    private fun releaseEngine(engine: Int) {
        val released = OcrLock.tryRunExclusive {
            when (engine) {
                ENGINE_V5 -> {
                    if (PPOcrV5Engine.isInitialized) {
                        LogCollector.d(TAG, "释放 PP-OCRv5")
                        PPOcrV5Engine.release()
                    }
                }
                ENGINE_V6 -> {
                    if (PPOcrV6Engine.isInitialized) {
                        LogCollector.d(TAG, "释放 PP-OCRv6")
                        PPOcrV6Engine.release()
                    }
                }
            }
        }
        if (!released) {
            LogCollector.w(TAG, "跳过释放 OCR 引擎：OCR/超分仍在使用共享引擎")
        }
    }

    private fun initEngineAsync(engine: Int) {
        lifecycleScope.launch {
            try {
                when (engine) {
                    ENGINE_V5 -> {
                        showToast(getString(R.string.toast_ppocrv5_init), true)
                        withContext(Dispatchers.IO) {
                            PPOcrV5Engine.initialize(this@FloatingBallService)
                        }
                        showToast(getString(R.string.toast_ppocrv5_ready), true)
                    }
                    ENGINE_V6 -> {
                        showToast(getString(R.string.toast_ppocrv6_init), true)
                        withContext(Dispatchers.IO) {
                            PPOcrV6Engine.initialize(this@FloatingBallService)
                        }
                        showToast(getString(R.string.toast_ppocrv6_ready), true)
                    }
                    else -> { /* MLKit 无需初始化 */ }
                }
            } catch (e: Exception) {
                LogCollector.e(TAG, "引擎初始化失败: engine", e)
                showToast(getString(R.string.toast_engine_init_failed_format, e.message ?: ""), true)
            }
        }
    }
    /**
     * 源/目标语言变化后的统一失效路径。
     *
     * ⚠️ 状态失效（自动翻译 LRU、最近结果、旧结果浮窗、语言条）**每次回调都立即执行**；
     * 只有提示与翻译器重建按「语向对」合并。`APIConfig` / 语言菜单会先写 Source 再写 Target，
     * 第二次回调虽然距第一次不足 50ms，但语向对已经变了，必须用最新语向执行。
     */
    private fun handleLanguagePairChanged() {
        // 1) 状态失效：无条件执行，绝不能被去重跳过。
        // 自动翻译 LRU 只按原文做键，不区分语向；切语言必须整体清掉并重置像素基线。
        autoTranslateEngine?.onLanguageChanged()
        manualFrameCache.clear()
        lastAutoFrameSeq = -1L
        idleSinceElapsedMs = 0L
        recentResults.clear()
        lastTranslatedSource = null
        // 旧语言译文不能留在屏幕上（否则「重新翻译」会报无可翻译内容）。
        if (::translationResultView.isInitialized) removeResultView()
        languageMenuController?.refresh()
        if (isAutoTranslating) scheduleNextDetection(0L)

        // 2) 提示/翻译器重建按语向对合并；语向对变了就一定会用最新 (src, tgt) 执行。
        val pair = prefs.getString("Source_Language", "ja") to
            prefs.getString("Target_Language", "zh")
        if (!languageChangeGate.shouldHandle(pair, android.os.SystemClock.elapsedRealtime())) return
        if (!TranslationExecutionMode.isImage(this) && shouldRebuildTranslatorForLanguagePair()) {
            translatorText?.release()
            translatorText = TranslatorFactory.create(this, prefs, TranslatorFactory.Mode.GAME)
            if (translatorText == null) LogCollector.e(TAG, "语言切换后翻译引擎重建失败")
        }
        checkLanguageHints()
    }

    /**
     * 语言变更后是否需要重建文本翻译器：
     * - 当前没有翻译器；
     * - 新语向命中简繁替换表，而手里还是可能预建了 NLLB/LlamaCpp 委托的
     *   [ChineseConversionTranslation] —— 重建时由 `TranslatorFactory` 统一释放驻留的本地大模型。
     */
    private fun shouldRebuildTranslatorForLanguagePair(): Boolean {
        if (translatorText == null) return true
        if (translatorText !is ChineseConversionTranslation) return false
        return ScriptVariant.directionOf(
            prefs.getString("Source_Language", "ja"),
            prefs.getString("Target_Language", "zh"),
        ) != null &&
            CcPack.enabled(prefs.getSharedPreferences()) &&
            CcPack.isAvailable(this)
    }

    /**
     * 语言/模型可用性提示（系统 Toast）
     * 场景：
     * 1. manga-ocr 模型 + 非日文 → 提示
     * 2. 韩文 + PP引擎 + KO未下载 → 提示下载
     * 3. 俄文 + 非PP引擎 → 提示切换到PP
     * 4. 俄文 + PP引擎 + RU未下载 → 提示下载
     */
    private fun checkLanguageHints() {
        if (TranslationExecutionMode.isImage(this)) {
            val src = prefs.getString("Source_Language", "ja")
            val supported = ImageTranslatorFactory.supportedSourceLangs(this)
            if (supported.isNotEmpty() && src !in supported) {
                Toast.makeText(
                    this,
                    getString(R.string.image_language_unsupported, src),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            return
        }
        val currentOcr = currentGameOcrEngineValue()
        val isPPv5 = currentOcr == 1   // PP-OCRv5
        val isMangaOcr = currentOcr == 2  // manga-ocr
        val src = prefs.getString("Source_Language", "ja")

        // 俄文：仅 PP-OCRv5 支持（v6 / ML Kit 不支持西里尔文）
        if (src == "ru" && !isPPv5) {
            Toast.makeText(this, getString(R.string.ru_need_ppocrv5_engine), Toast.LENGTH_SHORT).show()
            return
        }
        // PP-OCRv5：检查 KO/RU 等需要下载独立模型的语言
        if (isPPv5) {
            val (_, hint) = PPOcrV5Engine.resolveRecLang(this, src)
            if (hint != null) {
                Toast.makeText(this, hint, Toast.LENGTH_SHORT).show()
                return
            }
        }
        // PP-OCRv6：多语言模型内置，无需额外下载检查

        // manga-ocr 模型 + 非日文 → 提示
        if (isMangaOcr && src != "ja") {
            Toast.makeText(this, getString(R.string.manga_ocr_non_ja_hint), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showTranslationHistoryDialog() {
        // Service 自己拿的是系统默认浅色主题且不随 App_Language 变，弹窗一律用 dialogContext
        val dlgCtx = ThemeManager.dialogContext(this)
        lifecycleScope.launch {
            try {
                val historyList = cacheManager.getHistory(
                    type = TranslationCacheManager.MODE_GAME,
                    limit = 20
                )
                if (historyList.isEmpty()) {
                    showToast(getString(R.string.toast_no_history), true)
                    return@launch
                }
                val dateFormat = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                val items = historyList.map { entry ->
                    Dialogs.HistoryItem(
                        time = dateFormat.format(java.util.Date(entry.updatedAt)),
                        source = entry.sourceText?.take(50) ?: "",
                        translated = entry.translatedText?.take(50) ?: ""
                    )
                }
                withContext(Dispatchers.Main) {
                    var histDialog: android.app.AlertDialog? = null
                    histDialog = Dialogs.historyDialog(dlgCtx, items,
                        onItemClick = { position ->
                            // 点击：复制译文，菜单保持打开（遮挡由列表限高解决）
                            val selected = historyList[position]
                            selected.translatedText?.let { text ->
                                (getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager)
                                    ?.setPrimaryClip(ClipData.newPlainText("translation", text))
                                UiUtils.showToast(this@FloatingBallService, getString(R.string.toast_copied_translation), isShort = true)
                            }
                        },
                        onItemLongClick = { position ->
                            // 长按：关闭菜单 + 重新翻译（提示"重新翻译中"，结果显示在悬浮窗不被遮挡；
                            // 数据库同源记录由 refreshGameCache 替换，不新增重复条目）
                            histDialog?.dismiss()
                            statusOverlay.showImmediate(getString(R.string.retranslating), autoDismiss = false)
                            val selected = historyList[position]
                            if (!selected.sourceText.isNullOrEmpty()) {
                                // translateByText 是 suspend（脚本要在后台线程跑），回调不是
                                lifecycleScope.launch { translateByText(selected.sourceText) }
                            }
                        }
                    )
                    histDialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                    histDialog.show()
                    histDialog.window?.setBackgroundDrawableResource(ThemeManager.dialogBackgroundRes(this@FloatingBallService))
                    // 限制菜单尺寸（最大 80% 屏宽 × 60% 屏高）：历史多时 ListView 滚动而非占满整页，
                    // 底部系统 Toast / 悬浮窗下层内容可见
                    val screenSize = getScreenSize()
                    histDialog.window?.setLayout(
                        (screenSize.width * 0.8).toInt(),
                        (screenSize.height * 0.6).toInt()
                    )
                }
            } catch (e: Exception) {
                LogCollector.e("FloatingBallService", "显示翻译历史失败", e)
                showToast(getString(R.string.toast_show_history_failed), true)
            }
        }
    }

    // 5.1.0新增：切换自动翻译状态
    private fun toggleAutoTranslate() {
        if (isAutoTranslating) {
            stopAutoTranslate()
//            isAutoTranslating = false
        } else {
            startAutoTranslate()
//            isAutoTranslating = true
        }
    }

    // 5.1.0新增：启动自动翻译
    private fun startAutoTranslate() {
        if (TranslationExecutionMode.isOcrOnly(this)) {
            showToast(getString(R.string.execution_ocr_only_auto_disabled), true)
            return
        }
        if (TranslationExecutionMode.isImage(this) && translatorPic == null) {
            showToast(getString(R.string.image_translate_api_not_configured), true)
            return
        }
        // ⚠️ 框选守卫必须排在最前：自动翻译是围绕框选区域的定时像素/OCR 循环，
        // 没有框选它无从工作。此前权限检查排在前面，未授权时会先弹授权并置
        // `pendingAutoStart`，**授权回来的那条路会绕过本守卫** —— 没框选也能开起来。
        when (currentBallStatus) {
            is BallStatus.Crop -> {
                showToast(getString(R.string.crop_first), true)
                return
            }
            is BallStatus.Normal -> {
                if (mRectF == null) {
                    showToast(getString(R.string.crop_first), true)
                    return
                }
            }
        }

        // 只在 AccessibilityService 模式下检查无障碍服务
        val isMediaProjection = screenshotProvider is MediaProjectionProvider
        if (!isMediaProjection && AccessibilityServiceManager.getService() == null) {
            showToast(getString(R.string.accessibility_recycle), true)
            return
        }

        // MediaProjection 模式：检查权限，未授权则请求并等待回调
        if (isMediaProjection && !(screenshotProvider as MediaProjectionProvider).ensureInitialized()) {
            LogCollector.d(TAG, "startAutoTranslate: MediaProjection not ready, requesting permission")
            pendingAutoStart = true
            ScreenCapturePermissionActivity.start(this, "game")
            return
        }
        pendingAutoStart = false

        // 此处尚无截图帧：做一次「上次已知几何」的廉价判定（真正的判定在 collector 拿到帧后做）
        if (ensureCropStillValid()) return
        if (isTranslating.get()) {
            showToast(getString(R.string.is_translating), true)
        }

        // 确保翻译结果视图已添加
        if (!isResultViewShowing) {
            showResultView()
        }

        // 初始化并启动自动翻译引擎
        autoTranslateEngine = AutoTranslateEngine(
            context = this,
            cacheManager = cacheManager,
            scope = lifecycleScope,
            getSourceLanguage = { prefs.getString("Source_Language", "ja") },
            getTargetLanguage = { prefs.getString("Target_Language", "zh") },
            getVerticalDirection = { readVerticalDirection() },
            onMessage = { msg -> showToast(msg, true) }
        )
        autoTranslateEngine?.start()

        showDebugOverlay()
        updateDebugStatus("【空闲】自动翻译已启动")

        lastAutoFrameSeq = -1L
        idleSinceElapsedMs = 0L
        accessibilityBackoffMs = 0L
        isAwaitingScreenshot.set(false)
        if (isMediaProjection) {
            (screenshotProvider as MediaProjectionProvider).setOnFrameAvailableListener {
                onMediaProjectionFrameAvailable()
            }
        }

        isAutoTranslating = true
        scheduleNextDetection(0L)
        showToast(getString(R.string.auto_translate_start))
    }

    private fun onMediaProjectionFrameAvailable() {
        if (!isAutoTranslating || isMenuShowing) return
        if (isTranslating.get() || isAwaitingScreenshot.get()) return
        val engine = autoTranslateEngine ?: return
        if (!engine.isIdleState()) return
        val now = android.os.SystemClock.elapsedRealtime()
        // 仅在已进入 500ms 省电降频期后才由新帧提前唤醒；60fps 动态背景维持 150ms 正常节拍，不被压成忙轮询
        val idleStart = idleSinceElapsedMs
        if (idleStart <= 0L || now - idleStart < MP_IDLE_BACKOFF_AFTER_MS) return
        if (now - lastFrameWakeElapsedMs < FRAME_WAKE_THROTTLE_MS) return
        lastFrameWakeElapsedMs = now
        autoTranslateHandler.post {
            val currentEngine = autoTranslateEngine
            if (isAutoTranslating && !isMenuShowing && !isTranslating.get() &&
                !isAwaitingScreenshot.get() && currentEngine != null && currentEngine.isIdleState()
            ) {
                idleSinceElapsedMs = 0L
                scheduleNextDetection(0L)
            }
        }
    }

    private fun stopAutoTranslate() {
        isAutoTranslating = false
        isAwaitingScreenshot.set(false)
        lastAutoFrameSeq = -1L
        idleSinceElapsedMs = 0L
        accessibilityBackoffMs = 0L
        (screenshotProvider as? MediaProjectionProvider)?.setOnFrameAvailableListener(null)
        autoTranslateEngine?.stop()
        autoTranslateEngine = null
        autoTranslateHandler.removeCallbacksAndMessages(null)
        hideDebugOverlay()
        // 自动翻译中强制关闭：若有翻译在途，同样丢弃部分结果不保存
        if (isTranslating.get()) {
            cancelInFlightTranslation(showMessage = false)
        }
        showToast(getString(R.string.auto_translate_stop))
    }

    private fun scheduleNextDetection(delayMs: Long) {
        autoTranslateHandler.removeCallbacksAndMessages(null)
        autoTranslateHandler.postDelayed({ runAutoDetect() }, delayMs)
    }

    private fun runAutoDetect() {
        if (!isAutoTranslating) return
        if (isMenuShowing) {
            scheduleNextDetection(1000L)
            return
        }
        if (isTranslating.get() || isAwaitingScreenshot.get()) {
            // 翻译或截图仍在进行中，稍后再检
            scheduleNextDetection(getAdaptiveDetectIntervalMs())
            return
        }

        val provider = screenshotProvider
        val crop = mRectF
        if (provider is MediaProjectionProvider && crop != null) {
            runMediaProjectionAutoDetect(provider, RectF(crop), Point(cropView.absolutePointOffset))
            return
        }

        // 无障碍或兜底路径：仅对「截图未返回」设置超时，不干扰已进入 OCR/翻译的 isTranslating
        isAwaitingScreenshot.set(true)
        val timeoutGuard = Runnable {
            if (isAutoTranslating && isAwaitingScreenshot.compareAndSet(true, false)) {
                LogCollector.w(TAG, "截图等待超时(${CAPTURE_TIMEOUT_MS}ms)，重置截图状态并重试")
                scheduleNextDetection(getAdaptiveDetectIntervalMs())
            }
        }
        autoTranslateHandler.postDelayed(timeoutGuard, CAPTURE_TIMEOUT_MS)
        val screenshotStarted = takeScreenshotWithProvider(mRectF, cropView.absolutePointOffset)
        if (!screenshotStarted) {
            LogCollector.w(TAG, "Screenshot not started in runAutoDetect, resetting state")
            isAwaitingScreenshot.set(false)
            autoTranslateHandler.removeCallbacksAndMessages(null)
            if (isAutoTranslating) {
                scheduleNextDetection(getAdaptiveDetectIntervalMs())
            }
        }
    }

    /**
     * 录屏自动检测快路径：
     * - 0ms 取最新缓存帧，直接从 Image 局部拷贝裁剪区（免 13MB 整屏分配）；
     * - frameSeq 未变化且无需进 OCR 时零拷贝推进状态机。
     */
    private fun runMediaProjectionAutoDetect(
        provider: MediaProjectionProvider,
        requestedCrop: RectF,
        requestedOffset: Point
    ) {
        if (!provider.ensureInitialized()) {
            LogCollector.w(TAG, "MediaProjection not initialized in auto-detect, stopping auto-translate")
            showToast(getString(R.string.toast_capture_disconnected), true)
            stopAutoTranslate()
            return
        }
        val engine = autoTranslateEngine ?: return
        val requestedDisplay = com.moe.starflow.utils.DisplaySize.geometry(this)
        val requestId = ScreenshotManager.newRequestId().also { activeCaptureRequest = it }
        val knownSeq = if (!engine.needsFrameForNextUnchangedStep() && !engine.isManualForceTranslate) {
            lastAutoFrameSeq
        } else {
            -1L
        }

        isAwaitingScreenshot.set(true)
        lifecycleScope.launch {
            var releasedInPath = false
            try {
                val poll = kotlinx.coroutines.withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
                    provider.captureLatestCropped(requestedCrop, requestedOffset, knownFrameSeq = knownSeq)
                }
                if (requestId != activeCaptureRequest) {
                    if (poll is Shooter.CroppedPollResult.Cropped) poll.bitmap.recycle()
                    return@launch
                }
                isAwaitingScreenshot.set(false)
                releasedInPath = true
                when (poll) {
                    is Shooter.CroppedPollResult.Unchanged -> {
                        if (!isAutoTranslating) return@launch
                        when (val decision = engine.checkUnchangedFrame()) {
                            is AutoTranslateEngine.Decision.Idle -> {
                                if (idleSinceElapsedMs == 0L) {
                                    idleSinceElapsedMs = android.os.SystemClock.elapsedRealtime()
                                }
                                scheduleNextDetection(getAdaptiveDetectIntervalMs())
                            }
                            is AutoTranslateEngine.Decision.PixelStabilizing -> {
                                idleSinceElapsedMs = 0L
                                if (decision.stableCount < 2) {
                                    updateDebugStatus("【像素稳定】${decision.stableCount}/2", diffRatio = 0f)
                                    scheduleNextDetection(getAdaptiveDetectIntervalMs())
                                } else {
                                    // 保险兜底：需要位图触发 OCR 时立刻拉真实帧
                                    lastAutoFrameSeq = -1L
                                    scheduleNextDetection(0L)
                                }
                            }
                            else -> scheduleNextDetection(getAdaptiveDetectIntervalMs())
                        }
                    }
                    is Shooter.CroppedPollResult.Cropped -> {
                        val currentDisplay = com.moe.starflow.utils.DisplaySize.geometry(this@FloatingBallService)
                        if (poll.mapping.display != currentDisplay || poll.mapping.display != requestedDisplay || ensureCropStillValid()) {
                            poll.bitmap.recycle()
                            if (poll.mapping.display != currentDisplay) {
                                if (isTranslating.get()) cancelInFlightTranslation(showMessage = false)
                                clearCropForScreenChange()
                            }
                            isTranslating.set(false)
                            if (isAutoTranslating) {
                                scheduleNextDetection(getAdaptiveDetectIntervalMs())
                            }
                            return@launch
                        }
                        lastAutoFrameSeq = poll.frameSeq
                        handleCapturedBitmap(poll.bitmap)
                    }
                    Shooter.CroppedPollResult.Unavailable, null -> {
                        if (poll == null) {
                            LogCollector.w(TAG, "Auto-detect cropped capture timed out (${CAPTURE_TIMEOUT_MS}ms)")
                        }
                        if (!provider.ensureInitialized()) {
                            showToast(getString(R.string.toast_capture_disconnected), true)
                            stopAutoTranslate()
                        } else if (isAutoTranslating) {
                            scheduleNextDetection(getAdaptiveDetectIntervalMs())
                        }
                    }
                }
            } catch (e: Exception) {
                if (requestId != activeCaptureRequest) return@launch
                LogCollector.e(TAG, "Auto-detect cropped capture failed", e)
                if (isAutoTranslating) {
                    scheduleNextDetection(getAdaptiveDetectIntervalMs())
                }
            } finally {
                if (!releasedInPath && requestId == activeCaptureRequest) {
                    isAwaitingScreenshot.set(false)
                }
            }
        }
    }

    private fun setCropView(){
        // 暂停自动翻译
        if (isAutoTranslating) {
            wasAutoTranslatingBeforeCrop = true
            stopAutoTranslate()
            LogCollector.d(TAG, "框选模式：暂停自动翻译")
        }

        val screenSize = getScreenSize()
        // ⚠️ 与漫画同一套判据：**有框 且 几何没变** 才套用旧框。
        // 只判 `mRectF != null` 是弱的 —— 它依赖「几何变了上游一定已清空 mRectF」这个前提；
        // 若上游没走到（服务重启后 mRectF 是内存值、此时几何已变），就会把旧框套到新几何上。
        if (mRectF != null && !cropGeometryChanged()) {
            cropView.setRect(mRectF!!)
        } else {
            // 等布局完成后用 view 自身尺寸计算居中框选区域
            cropView.setRectCentered(0.9f, 0.35f)
        }

        cropView.onConfirmCrop = { confirmCrop() }
        // 每次显示时重置 overlay 几何（MATCH_PARENT + ALWAYS：覆盖整个 display，见 init 处说明）
        cropViewParams?.apply {
            com.moe.starflow.translate.screenshot.OverlayWindow.applyFullDisplayCutout(this)
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            x = 0
            y = 0
        }
        if (isViewInWindow(cropView)) {
            try { windowManager.removeView(cropView) } catch (_: IllegalArgumentException) {}
        }
        windowManager.addView(cropView, cropViewParams)
        LogCollector.d(
            TAG,
            "setCropView: mRectF=${mRectF?.toString() ?: "null"} " +
                "getScreenSize=${screenSize.width}x${screenSize.height} " +
                "可靠=${com.moe.starflow.utils.DisplaySize.isReliable}"
        )


        // 保持悬浮球在最上层
        bringFloatingBallToFront()
        // 重新挂载后，强制刷一次状态显示
        ballStateManager?.setState(BallStateManager.State.Idle)
        currentBallStatus = BallStatus.Crop
    }

    private fun confirmCrop() {
        val physical = com.moe.starflow.utils.DisplaySize.geometry(this)
        val origin = IntArray(2)
        cropView.getLocationOnScreen(origin)
        if (origin[0] != 0 || origin[1] != 0 || cropView.width != physical.width || cropView.height != physical.height) {
            clearCropForScreenChange()
            statusOverlay.showSticky(getString(R.string.screenshot_geometry_changed))
            return
        }
        mRectF = RectF(cropView.mRect)
        autoTranslateEngine?.onCropRegionChanged()
        manualFrameCache.clear()
        lastAutoFrameSeq = -1L
        idleSinceElapsedMs = 0L
        cropDisplayGeometry = com.moe.starflow.utils.DisplaySize.geometry(this)
        // ⚠️ 记的必须是 `getScreenSize()`（= DisplaySize.size()），**不能**用 cropView 尺寸。
        // 二者不是同一个量：窗口会被系统缩小以避开手势条（1220x2660），而 DisplaySize 会与
        // Display 读数取大补回屏幕（1220x2712）→ 拿窗口值当基准，之后每次比对都不等 →
        // **每次框选都被判「几何变化」而清掉**（实测稳态复现，不是偶发）。
        // 基准与比较必须同源，见 ensureCropStillValid。
        mRectFrameSize = getScreenSize()
        // ⚠️ 复位「曾被屏幕变化清除」标志：用户已经重新框选，此后未框选的提示
        // 不该再归因于屏幕变化。不复位的话一次转屏之后**永远**显示
        // 「屏幕方向已变化…请重新框选」（实测误导用户）。
        cropClearedByScreenChange = false
        try {
            windowManager.removeView(cropView)
        } catch (e: Exception) {
            LogCollector.e(TAG, "Error removing crop view", e)
        }
        // 日志写清「什么朝向、框多大、屏幕多大」—— 排查横竖屏问题全看这一行
        val r = mRectF
        if (r != null) {
            LogCollector.d(
                TAG,
                "翻译区域已设置: ${com.moe.starflow.utils.DisplaySize.describeCurrent(this)} " +
                    "框=[${r.left.toInt()},${r.top.toInt()}][${r.right.toInt()},${r.bottom.toInt()}] " +
                    "框尺寸=${com.moe.starflow.utils.DisplaySize.describe(r.width().toInt(), r.height().toInt())} " +
                    "框选窗=${cropView.width}x${cropView.height}"
            )
        }
        showToast(getString(R.string.game_crop_done), true)
        currentBallStatus = BallStatus.Normal

        // 恢复自动翻译
        if (wasAutoTranslatingBeforeCrop) {
            wasAutoTranslatingBeforeCrop = false
            startAutoTranslate()
            LogCollector.d(TAG, "框选完成：恢复自动翻译")
        }
    }

    /**
     * 屏幕变化 → 旧框选坐标失效：清掉框选、停自动翻译、提示重新框选。
     *
     * 幂等：没有框选时什么也不做。`onConfigurationChanged`（显示变化的直接证据）与
     * [ensureCropStillValid]（截图帧尺寸比对，覆盖非配置变更的尺寸变化）共用本入口。
     */
    private fun clearCropForScreenChange(): Boolean {
        // ⚠️ 框选界面**开着**时转屏：必须退出框选并重置。
        // 否则界面还开着、用户点确认 → confirmCrop() 拿**旧几何**的 mRect 存为新框 →
        // 之后按旧坐标裁，位置必错。此处直接撤掉界面、恢复悬浮球。
        if (currentBallStatus is BallStatus.Crop) {
            LogCollector.d(TAG, "框选界面开着时屏幕变化 → 退出框选并重置")
            try {
                FloatingWindowOps.removeViewSafely(windowManager, cropView)
            } catch (e: Exception) {
                LogCollector.e(TAG, "移除框选界面失败", e)
            }
            currentBallStatus = BallStatus.Normal
            if (::floatingBallView.isInitialized && !isViewAdded(floatingBallView)) {
                try { windowManager.addView(floatingBallView, floatingBallParams) } catch (_: Exception) {}
            }
            ballStateManager?.setState(BallStateManager.State.Idle)
        }
        val hadCrop = mRectF != null
        if (hadCrop) {
            LogCollector.d(TAG, "屏幕变化：清除旧框选，要求重新框选")
            mRectF = null
            mRectFrameSize = null
            cropClearedByScreenChange = true
        }
        autoTranslateEngine?.onCropRegionChanged()
        manualFrameCache.clear()
        // ⚠️ 无论有没有框选，屏幕方向变化都要**停止自动翻译** ——
        // 自动翻译是围绕框选区域做定时的像素/OCR 循环，几何一变它的坐标系就不可信了。
        val wasAuto = isAutoTranslating
        if (wasAuto) stopAutoTranslate()
        if (!hadCrop && !wasAuto) return false
        statusOverlay.showSticky(
            getString(
                if (wasAuto) R.string.game_crop_cleared_orientation_auto
                else R.string.game_crop_cleared_orientation
            ))
        // ⚠️ 返回「框是否被清掉」而非「是否做了任何事」：调用方（collector）据此决定
        // 是否作废本帧。只停了自动翻译时，本帧仍是有效的全屏图，不该丢。
        return hadCrop
    }

    /**
     * 框选已被屏幕变化清除，用户此刻再点翻译 → 明确告知「请重新框选」。
     *
     * 这条路径此前落到通用的 `crop_first`（「请先框选翻译区域」），用户刚框过、
     * 却被清除，只看到一句像是自己没框的提示 —— 归因完全错。
     */
    private var cropClearedByScreenChange = false

    /**
     * 当前显示几何与「框选时」不一致 → 旧框选坐标已失效：清掉框选、停自动翻译、要求重新框选。
     *
     * ⚠️ 基准与比较**必须同源**：都用 `getScreenSize()`（= `DisplaySize.size()`）。
     * 曾用「框选时记 cropView 尺寸、之后比截图帧尺寸」——那两个是不同的量
     * （窗口避开手势条时 1220x2660，而 DisplaySize 会补回屏幕 1220x2712），
     * 于是**每次框选都被判「几何变化」**（实测稳态复现）。
     *
     * @return true 表示已判定失效并处理（调用方应中止当前动作）
     */
    private fun ensureCropStillValid(): Boolean {
        if (mRectF != null && cropDisplayGeometry != null && cropDisplayGeometry != com.moe.starflow.utils.DisplaySize.geometry(this)) {
            return clearCropForScreenChange()
        }
        if (mRectF == null || !cropGeometryChanged()) return false
        return clearCropForScreenChange()
    }

    /**
     * 当前显示几何是否与「框选时」不同 —— 与漫画模式**同名同义**，便于两处对照。
     * 基准与比较都用 `getScreenSize()`（同源），见 [mRectFrameSize] 的说明。
     */
    private fun cropGeometryChanged(): Boolean {
        val saved = mRectFrameSize ?: return false
        val now = getScreenSize()
        if (now.width == saved.width && now.height == saved.height) return false
        LogCollector.d(
            TAG,
            "显示几何变化（框选时 ${saved.width}x${saved.height} → 现在 ${now.width}x${now.height}）"
        )
        return true
    }

    private fun showResultView() {
        // 游戏分屏翻译：结果只在主窗口历史里看 → 连窗口都不加。
        // 框选（CropView）、截图、OCR、翻译、历史入库都不依赖这个窗口，照常工作；
        // 收口在这一句，四个调用点（doTranslate / 自动翻译 / 缓存命中 / showGameResult）自动跟随。
        if (isResultOverlayHidden()) {
            removeResultView()
            return
        }
        if (!isViewInWindow(translationResultView)) {
            windowManager.addView(translationResultView, resultViewParams)
            // 保持悬浮球在最上层
            bringFloatingBallToFront()
        }
        isResultViewShowing = true
    }

    private fun removeResultView() {
        if (isViewInWindow(translationResultView)) {
            windowManager.removeView(translationResultView)
        }
        isResultViewShowing = false
    }

    private fun bringFloatingBallToFront() {
        if (::floatingBallView.isInitialized) {
            FloatingWindowOps.bringToFront(windowManager, floatingBallView, floatingBallParams)
        }
    }

    /**
     * 「不在游戏画面显示结果浮窗」（游戏分屏翻译）开关。
     *
     * 每次现读 prefs（方式 1），改完下一次上屏即生效 —— 和 `Status_Position` 一样不需要缓存字段，
     * 也就没有「改了设置忘了加 watcher」这类坑。
     */
    private fun isResultOverlayHidden(): Boolean = GameRecentResults.isHidden(prefs)

    /**
     * 开关切换时立刻收起 / 恢复浮窗。
     *
     * 恢复时只在**本次会话已经有译文**时才弹出来 —— 没有可显示的结果就不凭空弹一个空框。
     * ⚠️ 恢复时取 `renderResults()` 的默认参数，不带 ⚡（那只是「本次上屏来自内存缓存」的临时标志）。
     */
    private fun applyResultOverlayVisibility() {
        // 悬浮球还没建好（权限未授权时 fullInit 会延后）→ 没有窗口可收
        if (!::translationResultView.isInitialized) return
        if (isResultOverlayHidden()) {
            removeResultView()
        } else if (!recentResults.isEmpty()) {
            renderResults()
            showResultView()
        }
    }

    /**
     * 成功译文入队并按当前设置重画浮窗 —— **结果上屏的唯一入口**。
     *
     * 只给**翻译成功的路径**调用（新译文 / 内存 LRU 命中 / 数据库缓存命中 / 图片翻译）：
     * 失败、流式中间态、仅 OCR 的原文都不是「翻译完成」，不进最近列表，仍各自直接 `setText`。
     *
     * @param source 本条结果的原文；图片翻译没有原文文本，传 null
     * @param fromMemoryCache 内存 LRU 命中（浮窗加 ⚡ 前缀）；数据库命中仍按旧行为不加
     * @param cacheHit 是否来自缓存（决定右下角「重新翻译」按钮的显隐，语义与旧版一致）
     */
    private fun showGameResult(
        source: String?,
        translated: String?,
        fromMemoryCache: Boolean = false,
        cacheHit: Boolean = false
    ) {
        if (translated.isNullOrBlank()) return
        if (!source.isNullOrBlank()) lastTranslatedSource = source
        lastRenderedSource = source?.takeIf { it.isNotBlank() }
        recentResults.add(translated)
        renderResults(newestFromMemoryCache = fromMemoryCache)
        if (cacheHit) translationResultView.showCacheIndicator() else translationResultView.hideCacheIndicator()
        showResultView()
    }

    /** 设置变化后按新设置重画（没有历史结果时不动浮窗）。 */
    private fun rerenderResults() {
        if (recentResults.isEmpty() || !::translationResultView.isInitialized) return
        renderResults()
    }

    /**
     * 把最近译文渲染进结果浮窗。
     *
     * - 多条显示：只画译文，按完成时间从旧到新，相邻两条之间插 [GameRecentResults.SEPARATOR]。
     *   不插原文/元数据 —— 条数一多再塞原文浮窗会过高。
     * - 单条显示（默认）：与旧版完全一致，走 [composeResultText]（受「同时显示原文」设置影响）。
     *   ⚠️ 原文取 [lastRenderedSource]（**本条结果**的来源），不是 [lastTranslatedSource]。
     * - ⚡ 只标一次：单条标在整段开头，多条标在**最新那一条**上（它是「本次上屏来自内存缓存」
     *   的临时标志，不属于历史条目）。
     */
    private fun renderResults(newestFromMemoryCache: Boolean = false) {
        val entries = recentResults.snapshot()
        if (entries.isEmpty()) return

        // 多条显示：条目之间由 TranslationResultView 画满宽分隔线（颜色跟随字体），这里只交条目
        if (recentResultsEnabled && entries.size > 1) {
            translationResultView.setEntries(entries, newestFromMemoryCache)
            return
        }

        // 单条显示（默认）：与旧版一致，走 composeResultText（受「同时显示原文」设置影响）
        val newest = entries.last()
        val composed = composeResultText(lastRenderedSource, newest) ?: newest
        translationResultView.setText(composed, fromCache = newestFromMemoryCache)
    }

    /**
     * 翻译进行中且已有部分结果上屏时，单击悬浮球/关闭结果浮层 → 弹确认。
     * 停止 → 终止翻译且不保存结果；继续 → 保持现状。
     */
    private fun showStopTranslationDialog() {
        // ⚠️ 必须用 ThemeManager.dialogContext：Service 自己拿的是系统默认浅色主题，
        // 标题/正文恒为深色字，压在 dialog_background 翻出来的深色背景上会看不清
        val dlgCtx = ThemeManager.dialogContext(this)
        val dialog = android.app.AlertDialog.Builder(dlgCtx)
            .setTitle(dlgCtx.getString(R.string.dlg_translation_unfinished_title))
            .setMessage(dlgCtx.getString(R.string.dlg_translation_unfinished_msg))
            .setPositiveButton(dlgCtx.getString(R.string.stop)) { _, _ -> stopTranslationNow() }
            .setNegativeButton(dlgCtx.getString(R.string.continue_action), null)
            .create()
        // ⚠️ Service 无 Activity token：必须先把对话框窗口类型设为 OVERLAY，否则 show() 抛 BadTokenException
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(ThemeManager.dialogBackgroundRes(this))
    }

    /** 直接终止当前翻译：取消在途 API 调用、清状态、提示「已停止翻译」，不弹确认 */
    private fun stopTranslationNow() = cancelInFlightTranslation()

    /**
     * 取消在途翻译并丢弃部分结果（不保存到数据库）。
     * showMessage=false 用于强制关闭自动翻译时（由「自动翻译已停止」提示代替）。
     */
    private fun cancelInFlightTranslation(showMessage: Boolean = true) {
        activeCaptureRequest = -1L
        translationCancelled = true
        partialResultShown = false  // 已停止：再点悬浮球不再弹确认，直接幂等终止
        translationGeneration.incrementAndGet()
        finalizeActiveGameTrace(com.moe.starflow.telemetry.TraceStatus.CANCELLED)
        textRequest?.cancel()
        textRequest = null
        translatorPic?.cancelTranslation()
        imageBusyToken?.release()
        imageBusyToken = null
        releaseLocalTranslationLock()
        isTranslating.set(false)
        exitScreenshotBusy()
        ballStateManager?.setState(BallStateManager.State.Idle)
        if (showMessage) statusOverlay.showImmediate(getString(R.string.translation_stopped), autoDismiss = true)
    }

    private fun executeAction(action: Constants.BallAction) {
        when (action) {
            Constants.BallAction.TRANSLATE -> doTranslate()
            Constants.BallAction.MENU -> showLongPressMenu()
            Constants.BallAction.AUTO_TRANSLATE -> toggleAutoTranslate()
            Constants.BallAction.CLOSE_FLOATING -> stopServiceAndRemoveViews()
        }
    }

    private fun doTranslate() {
        // 点击脉冲动画
        floatingBallView.animate()
            .scaleX(0.85f).scaleY(0.85f)
            .setDuration(80)
            .withEndAction {
                floatingBallView.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(80)
                    .start()
            }
            .start()

        when (currentBallStatus){
            is BallStatus.Normal -> {
                // 只在 AccessibilityService 模式下检查无障碍服务
                val isMediaProjection = screenshotProvider is MediaProjectionProvider
                if (!isMediaProjection && AccessibilityServiceManager.getService() == null) {
                    showToast(getString(R.string.accessibility_recycle), true)
                    return
                }

                // 未框选时弹出提示
                if (mRectF == null) {
                    // 若刚被屏幕变化清掉，说清原因（否则用户会以为自己没框过）
                    if (cropClearedByScreenChange) {
                        showToast(getString(R.string.game_crop_cleared_orientation), true)
                    } else {
                        showToast(getString(R.string.game_please_crop_first), true)
                    }
                    return
                }

                if (ensureCropStillValid()) return

                if (isTranslating.get()) {
                    if (isAutoTranslating) {
                        // 自动翻译中：只提示（取消翻译请双击悬浮球关闭自动翻译）
                        showToast(getString(R.string.is_translating_auto), true)
                    } else if (partialResultShown) {
                        // 手动翻译中且已有部分结果上屏（本地模型流式出字）→ 确认后停止，避免误丢已出结果
                        showStopTranslationDialog()
                    } else {
                        // 手动翻译中且尚无任何结果上屏 → 直接终止 + 提示，不弹确认
                        stopTranslationNow()
                    }
                    return
                }

                // 确保翻译结果视图已添加
                if (!isResultViewShowing) {
                    showResultView()
                }

                // 手动翻译：如果自动翻译中，取消排队的自动检测并强制翻译当前页面
                autoTranslateHandler.removeCallbacksAndMessages(null)
                if (isAutoTranslating) {
                    autoTranslateEngine?.isManualForceTranslate = true
                    lastAutoFrameSeq = -1L
                }
                if (isGameDebugEnabled() && !isAutoTranslating) {
                    showDebugOverlay()
                    updateDebugStatus("【检测中】手动翻译")
                }
                isAwaitingScreenshot.set(true)
                val screenshotStarted = takeScreenshotWithProvider(mRectF, cropView.absolutePointOffset)
                if (!screenshotStarted) {
                    LogCollector.w(TAG, "Screenshot not started in manual translate, resetting state")
                    isAwaitingScreenshot.set(false)
                    autoTranslateEngine?.isManualForceTranslate = false
                    isTranslating.set(false)
                    if (isAutoTranslating) {
                        scheduleNextDetection(getAdaptiveDetectIntervalMs())
                    }
                }
            }
            is BallStatus.Crop -> {
                // 框选确认通过 CropView 的确认按钮完成，此处忽略
            }
        }
    }

    private fun setupScreenshotCollector() {
        // 截图处理
        lifecycleScope.launch {
            ScreenshotManager.screenshotsFor(ScreenshotTarget.GAME).collect { data ->
                if (!data.belongsToRequest(activeCaptureRequest)) {
                    data.recycle()
                    return@collect
                }
                isAwaitingScreenshot.set(false)
                accessibilityBackoffMs = 0L
                autoTranslateHandler.removeCallbacksAndMessages(null)
                if (!data.isCurrent(com.moe.starflow.utils.DisplaySize.geometry(this@FloatingBallService))) {
                    data.recycle()
                    if (isTranslating.get()) cancelInFlightTranslation(showMessage = false)
                    clearCropForScreenChange()
                    isTranslating.set(false)
                    return@collect
                }
                // 几何判定与框选时同源（都用 getScreenSize），见 ensureCropStillValid
                if (ensureCropStillValid()) {
                    // ⚠️ 本帧是**用旧框裁出来的**（截图请求发出的那一刻框还没失效），
                    // 拿它继续翻译等于按旧坐标出结果。作废本帧，等用户重新框选后再翻。
                    LogCollector.d(TAG, "Screenshot collector: 几何变化已清框选，作废本帧")
                    isTranslating.set(false)
                    data.recycle()
                    return@collect
                }
                val bitmap = data.croppedBitmap ?: data.fullBitmap
                if (data.croppedBitmap != null) data.fullBitmap.recycle()
                handleCapturedBitmap(bitmap)
            }
        }

        // 无障碍截图失败/限流恢复：重置截图等待态并按退避间隔重试，避免自动翻译永久卡死
        lifecycleScope.launch {
            ScreenshotManager.failuresFor(ScreenshotTarget.GAME).collect { failure ->
                if (failure.requestId != activeCaptureRequest) return@collect
                isAwaitingScreenshot.set(false)
                autoTranslateHandler.removeCallbacksAndMessages(null)
                if (isAutoTranslating) {
                    accessibilityBackoffMs = when {
                        accessibilityBackoffMs < 500L -> 500L
                        accessibilityBackoffMs < 800L -> 800L
                        else -> 1200L
                    }
                    LogCollector.w(TAG, "无障碍截图失败(code=${failure.errorCode})，退避 ${accessibilityBackoffMs}ms 后重试")
                    scheduleNextDetection(accessibilityBackoffMs)
                } else {
                    isTranslating.set(false)
                }
            }
        }
    }

    private suspend fun handleCapturedBitmap(bitmap: Bitmap) {
        try {
            enterScreenshotBusy()
            isTranslating.set(true)
            translationCancelled = false  // 每次新截图翻译重置取消标志
            partialResultShown = false    // 每次新截图翻译重置部分结果标志
            processScreenshot(bitmap)
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw e
            isTranslating.set(false)
            LogCollector.d(TAG, "Screenshot OCR cancelled")
        } catch (e: OcrMemoryException) {
            isTranslating.set(false)
            LogCollector.e(TAG, e.diagnostic, e)
            if (isAutoTranslating) stopAutoTranslate()
            statusOverlay.showError(getString(R.string.error_ocr_memory))
            ballStateManager?.setState(BallStateManager.State.Error)
        } catch (e: Exception) {
            isTranslating.set(false)
            updateDebugStatus("【错误】截图处理失败: ${e.message?.take(30)}")
            statusOverlay.showError(getString(R.string.ocr_failed, e.toString()))
            ballStateManager?.setState(BallStateManager.State.Error)
        } finally {
            if (!isTranslating.get()) {
                releaseLocalTranslationLock()
                exitScreenshotBusy()
                if (isAutoTranslating) {
                    scheduleNextDetection(getAdaptiveDetectIntervalMs())
                }
            }
        }
    }

    private fun showFontSizeDialog(){
        val dialog = Dialogs.fontSizeDialog(ThemeManager.dialogContext(this), translationResultView.getTextView(), null)
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(ThemeManager.dialogBackgroundRes(this))
    }

    /**
     * 根据"显示原文"设置 + 给定 (原文, 译文)，返回最终要显示到 resultView 的文本。
     * 用于统一处理缓存路径（之前每处都漏读 Custom_Show_Source_Mode）。
     */
    private fun composeResultText(source: String?, translated: String?): String? {
        if (translated.isNullOrBlank()) return null
        val showSourceMode = if (isGameDebugEnabled()) 1 else prefs.getInt("Custom_Show_Source_Mode", 0)
        val src = source?.takeIf { it.isNotBlank() }
        return when (showSourceMode) {
            0 -> translated
            1 -> if (src != null) "$src\n\n$translated" else translated
            else -> if (src != null) "$translated\n\n$src" else translated
        }
    }

    private fun backToMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        startActivity(intent)
    }

    private suspend fun processScreenshot(bitmap: Bitmap) {
        val generation = translationGeneration.get()
        withContext(com.moe.starflow.manga.engine.OcrExecution.context { translationCancelled || generation != translationGeneration.get() }) {
            processScreenshotCancellable(bitmap)
        }
    }

    private suspend fun processScreenshotCancellable(bitmap: Bitmap) {
        try {
            if (!TranslationExecutionMode.isImage(this)) {
                val engine = autoTranslateEngine
                if (engine != null && isAutoTranslating) {
                    // 第一步：后台线程执行降采样 + 早退像素快检，不阻塞主线程
                    translateStartTime = System.currentTimeMillis()
                    val pixelDecision = withContext(Dispatchers.Default) { engine.checkPixel(bitmap) }
                    when (pixelDecision) {
                        is AutoTranslateEngine.Decision.Idle -> {
                            // 已翻译，像素不变，跳过 OCR
                            if (idleSinceElapsedMs == 0L) {
                                idleSinceElapsedMs = android.os.SystemClock.elapsedRealtime()
                            }
                            isTranslating.set(false)
                        }
                        is AutoTranslateEngine.Decision.Empty -> {
                            idleSinceElapsedMs = 0L
                            // 跑了 OCR 但没识别到内容。自动翻译是每 DETECT_INTERVAL_MS 一轮的
                            // 轮询，同一张空页面会持续命中 —— 每轮都弹会刷屏，故节流提示；
                            // 连续 AUTO_EMPTY_ABORT_COUNT 次则判定为「无有效内容/受保护区域」，
                            // 关掉自动翻译（否则会一直空转）。
                            autoEmptyStreak++
                            updateDebugStatus("【无内容】连续 $autoEmptyStreak 次")
                            isTranslating.set(false)
                            if (autoEmptyStreak == AUTO_EMPTY_NOTICE_AT) {
                                withContext(Dispatchers.Main) {
                                    showToast(getString(R.string.no_text_found), false)
                                }
                            } else if (autoEmptyStreak >= AUTO_EMPTY_ABORT_COUNT) {
                                autoEmptyStreak = 0
                                withContext(Dispatchers.Main) {
                                    stopAutoTranslate()
                                    showToast(getString(R.string.auto_translate_stop_no_text), true)
                                }
                            }
                        }
                        is AutoTranslateEngine.Decision.PixelChanging -> {
                            idleSinceElapsedMs = 0L
                            updateDebugStatus("【像素变化】", diffRatio = pixelDecision.diffRatio)
                            isTranslating.set(false)
                        }
                        is AutoTranslateEngine.Decision.PixelStabilizing -> {
                            idleSinceElapsedMs = 0L
                            if (pixelDecision.stableCount >= 2) {
                                // 达到稳定阈值，触发 OCR
                                val ocrStartElapsed = android.os.SystemClock.elapsedRealtime()
                                val changeStart = engine.cycleChangeStartElapsedMs.takeIf { it in 1L..ocrStartElapsed } ?: ocrStartElapsed
                                val trace = com.moe.starflow.telemetry.PipelineTraceRecorder(
                                    module = com.moe.starflow.telemetry.PipelineModule.GAME_FLOATING,
                                    mode = if (TranslationExecutionMode.isOcrOnly(this)) "AUTO_OCR_ONLY" else "AUTO_TRANSLATE",
                                    title = if (TranslationExecutionMode.isOcrOnly(this)) "游戏自动 · 仅 OCR" else "游戏自动翻译",
                                    engineSummary = translatorText?.effectiveEngineName ?: "OCR",
                                    initialStartElapsedMs = changeStart,
                                    meta = com.moe.starflow.telemetry.TraceGroupMeta(
                                        sessionId = sessionId,
                                        runKind = com.moe.starflow.telemetry.TraceRunKind.GAME,
                                    ),
                                )
                                activeGameTraceRef.getAndSet(trace)?.let { stale ->
                                    com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                                        this,
                                        stale.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.CANCELLED),
                                    )
                                }
                                if (ocrStartElapsed > changeStart) {
                                    trace.recordElapsedSpan(
                                        com.moe.starflow.telemetry.TraceLane.SCHEDULE,
                                        com.moe.starflow.telemetry.TraceSpanKind.POLL,
                                        "像素变化 → 2 帧稳定",
                                        changeStart,
                                        ocrStartElapsed,
                                        fn = "AutoTranslateEngine.checkPixel()",
                                    )
                                }
                                updateDebugStatus("【触发OCR】", diffRatio = pixelDecision.diffRatio)
                                statusOverlay.showImmediate(getString(R.string.text_recognizing))
                                ballStateManager?.setState(BallStateManager.State.Processing)
                                val ocrSpan = trace.beginSpan(
                                    com.moe.starflow.telemetry.TraceLane.OCR,
                                    com.moe.starflow.telemetry.TraceSpanKind.OCR,
                                    "GameOcrEngine 识别",
                                    lockState = "OcrLock",
                                    fn = "AutoTranslateEngine.ocrAndTranslate()",
                                )
                                val ocrDecision = withContext(
                                    com.moe.starflow.utils.TraceLogContext(trace.logScope(com.moe.starflow.utils.LogDomain.GAME, "OCR"))
                                ) {
                                    try {
                                        engine.ocrAndTranslate(bitmap)
                                    } finally {
                                        ocrSpan.end()
                                    }
                                }
                                val autoSourceLang = prefs.getString("Source_Language", "ja")
                                val autoTargetLang = prefs.getString("Target_Language", "zh")
                                var matchedDbHistoryId = 0L
                                when (
                                    val action = resolveAutoOcrAction(
                                        decision = ocrDecision,
                                        isOcrOnly = TranslationExecutionMode.isOcrOnly(this),
                                        lookupDbCache = { ocrText ->
                                            val dbSpan = trace.beginSpan(
                                                com.moe.starflow.telemetry.TraceLane.CACHE,
                                                com.moe.starflow.telemetry.TraceSpanKind.CACHE,
                                                "Room findGameCache",
                                                fn = "cacheManager.findGameCache()",
                                            )
                                            try {
                                                val found = cacheManager.findGameCache(
                                                    ocrText,
                                                    autoSourceLang,
                                                    autoTargetLang
                                                )
                                                if (found != null) matchedDbHistoryId = found.historyId
                                                found?.translatedText
                                            } finally {
                                                dbSpan.end()
                                            }
                                        },
                                    )
                                ) {
                                    is AutoOcrAction.ShowOcrOnly -> {
                                        autoEmptyStreak = 0
                                        val elapsed = System.currentTimeMillis() - translateStartTime
                                        // 仅 OCR 模式：直接展示识别原文，绝不回放历史译文或调用翻译 API
                                        updateDebugStatus("【仅OCR】", elapsedMs = elapsed, diffRatio = pixelDecision.diffRatio)
                                        statusOverlay.showImmediate(getString(R.string.execution_ocr_only_done))
                                        ballStateManager?.setState(BallStateManager.State.Completed)
                                        translationResultView.setText(action.ocrText)
                                        lastTranslatedSource = action.ocrText
                                        trace.markTtfp()
                                        activeGameTraceRef.compareAndSet(trace, null)
                                        saveOcrToCache(action.ocrText, trace)
                                        engine.markIdle()
                                        ballStateManager?.setState(BallStateManager.State.Idle)
                                        isTranslating.set(false)
                                    }
                                    is AutoOcrAction.ShowLruCache -> {
                                        autoEmptyStreak = 0
                                        val elapsed = System.currentTimeMillis() - translateStartTime
                                        updateDebugStatus("【LRU缓存命中】", elapsedMs = elapsed, diffRatio = pixelDecision.diffRatio)
                                        statusOverlay.showImmediate(getString(R.string.cache_hit))
                                        ballStateManager?.setState(BallStateManager.State.Completed)
                                        // 内存 LRU 命中：浮窗带 ⚡（与旧版一致）
                                        showGameResult(
                                            source = action.ocrText,
                                            translated = action.translatedText,
                                            fromMemoryCache = true,
                                            cacheHit = true
                                        )
                                        val now = trace.elapsedNowMs()
                                        trace.recordSpan(
                                            com.moe.starflow.telemetry.TraceLane.CACHE,
                                            com.moe.starflow.telemetry.TraceSpanKind.CACHE,
                                            "内存 LRU 命中 ⚡",
                                            now, now,
                                            fn = "AutoTranslateEngine.translationCache",
                                        )
                                        trace.markTtfp(now)
                                        trace.mode = "AUTO_LRU_CACHE"
                                        activeGameTraceRef.compareAndSet(trace, null)
                                        com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                                            this,
                                            trace.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.CACHE_HIT),
                                        )
                                        engine.markIdle()
                                        ballStateManager?.setState(BallStateManager.State.Idle)
                                        updateDebugStatus("【IDLE】等待像素变化")
                                        isTranslating.set(false)
                                    }
                                    is AutoOcrAction.ShowDbCache -> {
                                        autoEmptyStreak = 0
                                        val elapsed = System.currentTimeMillis() - translateStartTime
                                        updateDebugStatus("【缓存】database", elapsedMs = elapsed, diffRatio = pixelDecision.diffRatio)
                                        statusOverlay.showImmediate(getString(R.string.cache_hit))
                                        ballStateManager?.setState(BallStateManager.State.Completed)
                                        // 数据库命中：按旧行为不加 ⚡
                                        showGameResult(
                                            source = action.ocrText,
                                            translated = action.translatedText,
                                            cacheHit = true
                                        )
                                        trace.markTtfp()
                                        trace.mode = "AUTO_DB_CACHE"
                                        activeGameTraceRef.compareAndSet(trace, null)
                                        com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                                            this,
                                            trace.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.CACHE_HIT),
                                            if (matchedDbHistoryId > 0L) listOf(com.moe.starflow.telemetry.PipelineTraceKeys.history(matchedDbHistoryId)) else emptyList(),
                                        )
                                        autoTranslateEngine?.onTranslationSuccess(action.ocrText, action.translatedText)
                                        autoTranslateEngine?.markIdle()
                                        ballStateManager?.setState(BallStateManager.State.Idle)
                                        isTranslating.set(false)
                                    }
                                    is AutoOcrAction.RunTranslate -> {
                                        autoEmptyStreak = 0
                                        updateDebugStatus("【翻译中】", diffRatio = pixelDecision.diffRatio)
                                        statusOverlay.showImmediate(getString(R.string.text_translate_translating))
                                        ballStateManager?.setState(BallStateManager.State.Translating)
                                        translateByText(action.ocrText, autoSourceLang, autoTargetLang)
                                    }
                                    AutoOcrAction.Ignore -> {
                                        activeGameTraceRef.compareAndSet(trace, null)
                                        isTranslating.set(false)
                                    }
                                }
                            } else {
                                updateDebugStatus("【像素稳定】${pixelDecision.stableCount}/2", diffRatio = pixelDecision.diffRatio)
                                isTranslating.set(false)
                            }
                        }
                        else -> {
                            isTranslating.set(false)
                        }
                    }
                } else {
                    // 手动翻译模式：两层缓存（Layer 1 同画面像素快检免 OCR → Layer 2 OCR + 内存 LRU / Room DB → Layer 3 API）
                    translateStartTime = System.currentTimeMillis()
                    val ocrOnly = TranslationExecutionMode.isOcrOnly(this)
                    val reqSourceLang = prefs.getString("Source_Language", "ja")
                    val reqTargetLang = prefs.getString("Target_Language", "zh")
                    val reqOcrEngine = currentGameOcrEngineValue()
                    val reqCropRect = mRectF?.let { RectF(it) }
                    val diffThreshold = prefs.getInt("Game_Pixel_Similar_Threshold", 1) / 100f
                    val sampledFrame = if (!ocrOnly) {
                        withContext(Dispatchers.Default) {
                            com.moe.starflow.utils.PixelCompare.sampleBitmapPixels(bitmap)
                        }
                    } else null

                    // Layer 1：同画面像素快检命中 → 跳过 OCR 与翻译 API
                    val frameHit = sampledFrame?.let { sampled ->
                        withContext(Dispatchers.Default) {
                            manualFrameCache.match(
                                sampled = sampled,
                                cropRect = reqCropRect,
                                sourceLang = reqSourceLang,
                                targetLang = reqTargetLang,
                                ocrEngine = reqOcrEngine,
                                diffThreshold = diffThreshold,
                            )
                        }
                    }
                    if (frameHit != null) {
                        val elapsed = System.currentTimeMillis() - translateStartTime
                        updateDebugStatus("【画面缓存命中】", elapsedMs = elapsed)
                        statusOverlay.showImmediate(getString(R.string.cache_hit))
                        ballStateManager?.setState(BallStateManager.State.Completed)
                        showGameResult(
                            source = frameHit.sourceText,
                            translated = frameHit.translatedText,
                            fromMemoryCache = true,
                            cacheHit = true,
                        )
                        isTranslating.set(false)
                        return
                    }

                    statusOverlay.showImmediate(getString(R.string.detecting))
                    ballStateManager?.setState(BallStateManager.State.Processing)
                    updateDebugStatus("【检测中】手动翻译")
                    val dir = readVerticalDirection()
                    if (isGameDebugEnabled()) {
                        LogCollector.d(
                            TAG,
                            "识别输入: 位图=${com.moe.starflow.utils.DisplaySize.describe(bitmap.width, bitmap.height)}, " +
                                "dir=$dir, 框选=[${mRectF?.let { "${it.left.toInt()},${it.top.toInt()},${it.right.toInt()},${it.bottom.toInt()}" } ?: "无"}], " +
                                "屏幕=${com.moe.starflow.utils.DisplaySize.describeCurrent(this)}"
                        )
                    }
                    val txt = ocrEngine.recognize(bitmap, dir)
                    if (isGameDebugEnabled()) {
                        LogCollector.d(
                            TAG,
                            "识别输出: ${txt.length} 字, 文本='${txt.replace("\n", "⏎").take(120)}'"
                        )
                    }
                    if (txt.isBlank()) {
                        updateDebugStatus("【跳过】OCR 结果为空")
                        statusOverlay.showImmediate(getString(R.string.toast_no_text_detected))
                        ballStateManager?.setState(BallStateManager.State.Completed)
                        isTranslating.set(false)
                        return
                    }
                    // 检查内存 LRU 与数据库缓存（使用 normalize 后的文本，不区分大小写）
                    val normalizedTxt = TextSimilarity.normalize(txt)
                    if (ocrOnly) {
                        statusOverlay.showImmediate(getString(R.string.execution_ocr_only_done))
                        ballStateManager?.setState(BallStateManager.State.Completed)
                        translationResultView.setText(normalizedTxt)
                        lastTranslatedSource = normalizedTxt
                        saveOcrToCache(normalizedTxt)
                        isTranslating.set(false)
                        return
                    }
                    // Layer 2a：内存 LRU 缓存
                    val lruCached = autoTranslateEngine?.getCachedTranslation(normalizedTxt)
                    if (lruCached != null) {
                        val elapsed = System.currentTimeMillis() - translateStartTime
                        updateDebugStatus("【LRU缓存命中】", elapsedMs = elapsed)
                        statusOverlay.showImmediate(getString(R.string.cache_hit))
                        ballStateManager?.setState(BallStateManager.State.Completed)
                        sampledFrame?.let {
                            manualFrameCache.record(
                                it, reqCropRect, reqSourceLang, reqTargetLang, reqOcrEngine, normalizedTxt, lruCached
                            )
                        }
                        showGameResult(
                            source = normalizedTxt,
                            translated = lruCached,
                            fromMemoryCache = true,
                            cacheHit = true,
                        )
                        isTranslating.set(false)
                        return
                    }
                    // Layer 2b：Room 数据库缓存
                    val dbCache = cacheManager.findGameCache(
                        normalizedTxt,
                        reqSourceLang,
                        reqTargetLang,
                    )
                    if (dbCache?.translatedText != null) {
                        val elapsed = System.currentTimeMillis() - translateStartTime
                        updateDebugStatus("【缓存】database", elapsedMs = elapsed)
                        statusOverlay.showImmediate(getString(R.string.cache_hit))
                        ballStateManager?.setState(BallStateManager.State.Completed)
                        autoTranslateEngine?.onTranslationSuccess(normalizedTxt, dbCache.translatedText)
                        sampledFrame?.let {
                            manualFrameCache.record(
                                it, reqCropRect, reqSourceLang, reqTargetLang, reqOcrEngine,
                                normalizedTxt, dbCache.translatedText,
                            )
                        }
                        // 数据库命中：按旧行为不加 ⚡
                        showGameResult(
                            source = normalizedTxt,
                            translated = dbCache.translatedText,
                            cacheHit = true
                        )
                        isTranslating.set(false)
                    } else {
                        updateDebugStatus("【翻译中】手动")
                        statusOverlay.showImmediate(getString(R.string.text_translate_translating))
                        ballStateManager?.setState(BallStateManager.State.Translating)
                        translateByText(
                            str = normalizedTxt,
                            sourceLangOverride = reqSourceLang,
                            targetLangOverride = reqTargetLang,
                            onTranslated = { finalText ->
                                sampledFrame?.let {
                                    manualFrameCache.record(
                                        it, reqCropRect, reqSourceLang, reqTargetLang, reqOcrEngine,
                                        normalizedTxt, finalText,
                                    )
                                }
                            },
                        )
                    }
                }
            } else {
                processImageScreenshot(bitmap)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            finalizeActiveGameTrace(com.moe.starflow.telemetry.TraceStatus.CANCELLED)
            throw e
        } catch (e: OcrMemoryException) {
            finalizeActiveGameTrace(
                status = com.moe.starflow.telemetry.TraceStatus.FAILED,
                errorNote = e.message ?: "OcrMemoryException",
                errorLane = com.moe.starflow.telemetry.TraceLane.OCR,
                errorLabel = "游戏 OCR 内存不足",
            )
            // The screenshot collector stops automatic capture and shows the memory-specific error.
            throw e
        } catch (e: Exception) {
            finalizeActiveGameTrace(
                status = com.moe.starflow.telemetry.TraceStatus.FAILED,
                errorNote = e.message ?: e.javaClass.simpleName,
                errorLane = com.moe.starflow.telemetry.TraceLane.OCR,
                errorLabel = "游戏识别/翻译异常",
            )
            isTranslating.set(false)
            updateDebugStatus("【错误】${e.message?.take(30) ?: "未知"}")
            e.printStackTrace()
            statusOverlay.showError(
                getString(R.string.translation_failed, e.message ?: getString(R.string.unknown_error))
            )
            ballStateManager?.setState(BallStateManager.State.Error)
        } finally {
            bitmap.recycle()
            if (!isTranslating.get()) {
                releaseLocalTranslationLock()
                exitScreenshotBusy()
            }
        }
    }



    /**
     * 执行模式 / 图片接口变化：停止在途与自动翻译，释放旧翻译器，按新模式重建。
     * 图片模式不初始化本地 OCR；切回文本模式时按需创建。
     */
    private fun rebuildTranslatorForMode() {
        try {
            if (isTranslating.get()) cancelInFlightTranslation(showMessage = false)
            if (isAutoTranslating) stopAutoTranslate()
            autoTranslateEngine?.onApiConfigChanged()
            manualFrameCache.clear()
            translatorText?.release()
            translatorText = null
            translatorPic?.release()
            translatorPic = null
            if (TranslationExecutionMode.isImage(this)) {
                translatorPic = ImageTranslatorFactory.create(this, prefs)
                if (translatorPic == null) {
                    showToast(getString(R.string.image_translate_api_not_configured), true)
                } else {
                    showToast(
                        getString(R.string.image_translate_api_configured, ImageTranslatorFactory.label(this, prefs)),
                        true,
                    )
                }
            } else {
                translatorText = TranslatorFactory.create(this, prefs, TranslatorFactory.Mode.GAME)
                ensureOcrEngine()
                if (translatorText == null) {
                    LogCollector.e(TAG, "翻译引擎重建失败")
                }
            }
            clearContext()
        } catch (e: Exception) {
            LogCollector.e(TAG, "执行模式切换后重建翻译器失败", e)
        }
    }

    /**
     * 清空 AI 上下文（内存历史 + 引擎里已推入的那份）。
     *
     * 时机（用户口径：「上下文重置一般发生在退出阅读器，关闭截屏翻译进程等待」）：
     * - **新会话开始**（`initialize()` 里翻译器刚建好）
     * - **服务停止**（`onDestroy`，= 「关闭截屏翻译进程」）
     *
     * 为什么不在**退出漫画阅读器**时清：阅读器（`mangaimport/`）退出后仍可能有后台批量翻译
     * 在跑（章节队列），此刻清历史会把在途批次正在用的上下文抽走，导致同一次翻译任务前后
     * 半页「上下文有无不一致」。阅读器自己的历史是 `ReaderTranslationController` 的实例字段、
     * 随 Activity 结束自然消失，不依赖 Service 侧清理（该文件不在本次改动范围内）。
     */
    private fun clearContext() {
        if (contextHistory.isNotEmpty()) {
            LogCollector.d(TAG, "清空 AI 上下文（${contextHistory.size} 轮）")
            contextHistory.clear()
        }
        // ⚠️ 引擎侧也必须清：LlamaCppTranslation 是进程级共享实例（LlamaCppSharedHolder），
        //    服务重建后拿到的是同一个对象，不清就会把上次会话的历史接着当上下文用
        ContextBudget.clear(translatorText)
    }

    /** 读一次文本处理脚本设置（onCreate 与 prefs 变化时调用；主线程写，脚本线程读）。 */
    private fun applyTextTransformPrefs() {
        textTransformEnabled = TextTransformScripts.isEnabled(prefs)
        textTransformPreScript = TextTransformScripts.preScript(prefs)
        textTransformPostScript = TextTransformScripts.postScript(prefs)
        autoTranslateEngine?.onApiConfigChanged()
        manualFrameCache.clear()
    }

    /**
     * 翻译前处理：OCR 原文 → 送进翻译引擎的文本。总开关关闭时原样返回。
     *
     * ⚠️ 只改「喂给引擎的字符串」。缓存查找、历史 `sourceText`、LRU、AI 上下文仍用**原始**原文，
     * 否则处理后的文本与库里存的原文对不上 → 同一个画面每轮都判「未命中」而反复重翻。
     * ⚠️ 必须在 `Dispatchers.Default` 上调用：脚本解析 + 执行可能几百毫秒，而本服务的截图
     * collector 与点击回调都跑在主线程（没有「翻译线程」）。
     */
    private fun preprocessSource(source: String): String {
        if (!textTransformEnabled) return source
        val processed = TextTransformer.apply(textTransformPreScript, source)
        if (processed.isBlank()) {
            // 脚本把文本处理空了（例如「删掉所有空白」碰上纯空白页）：没有可翻的内容，
            // 退回原文，别把空串喂给引擎
            LogCollector.w(TAG, "翻译前处理结果为空，改用原文")
            return source
        }
        return processed
    }

    /**
     * 翻译后处理：引擎返回的译文 → 最终译文（上屏 / 历史 / LRU / 上下文都用它）。
     * 总开关关闭或在流式中间态时不处理（见 translateByText 的 onPartial）。
     * ⚠️ 同样要在 `Dispatchers.Default` 上调用（成功回调跑在 Main）。
     */
    private fun postprocessTranslation(translated: String): String {
        if (!textTransformEnabled) return translated
        val processed = TextTransformer.apply(textTransformPostScript, translated)
        if (processed.isBlank() && translated.isNotBlank()) {
            // 后处理把整段译文处理空了：宁可显示未处理的译文，也别让用户看到空白/空历史
            LogCollector.w(TAG, "翻译后处理结果为空，改用引擎译文")
            return translated
        }
        return processed
    }

    /**
     * 图片模式截图入口：不跑本地 OCR，只做像素稳定门控后把图片交给图片接口。
     *
     * 自动翻译仍复用 [AutoTranslateEngine.checkPixel]（纯像素比较，不触发 OCR），
     * 避免每 300ms 把同一画面反复上传烧额度。
     */
    private suspend fun processImageScreenshot(bitmap: Bitmap) {
        if (translatorPic == null) {
            statusOverlay.showError(getString(R.string.image_translate_api_not_configured))
            ballStateManager?.setState(BallStateManager.State.Error)
            isTranslating.set(false)
            return
        }

        val engine = autoTranslateEngine
        if (engine != null && isAutoTranslating) {
            val decision = withContext(Dispatchers.Default) { engine.checkPixel(bitmap) }
            when (decision) {
                is AutoTranslateEngine.Decision.Idle -> {
                    if (idleSinceElapsedMs == 0L) {
                        idleSinceElapsedMs = android.os.SystemClock.elapsedRealtime()
                    }
                    updateDebugStatus("【IDLE】图片内容未变化，跳过上传")
                    isTranslating.set(false)
                }
                is AutoTranslateEngine.Decision.Empty -> {
                    idleSinceElapsedMs = 0L
                    // 图片模式不做 OCR，正常不会走到这里；保留兜底避免状态卡死。
                    updateDebugStatus("【无内容】图片翻译")
                    isTranslating.set(false)
                }
                is AutoTranslateEngine.Decision.PixelChanging -> {
                    idleSinceElapsedMs = 0L
                    updateDebugStatus("【像素变化】", diffRatio = decision.diffRatio)
                    isTranslating.set(false)
                }
                is AutoTranslateEngine.Decision.PixelStabilizing -> {
                    idleSinceElapsedMs = 0L
                    if (decision.stableCount < 2) {
                        updateDebugStatus("【像素稳定】${decision.stableCount}/2", diffRatio = decision.diffRatio)
                        isTranslating.set(false)
                    } else {
                        engine.isManualForceTranslate = false
                        updateDebugStatus("【上传图片】", diffRatio = decision.diffRatio)
                        statusOverlay.showImmediate(getString(R.string.image_translating))
                        ballStateManager?.setState(BallStateManager.State.Translating)
                        translateByPic(copyForImageTranslation(bitmap))
                    }
                }
                else -> {
                    // checkPixel 不会返回缓存/文本决策；保留兜底避免状态卡死。
                    isTranslating.set(false)
                }
            }
        } else {
            updateDebugStatus("【图片翻译中】")
            statusOverlay.showImmediate(getString(R.string.image_translating))
            ballStateManager?.setState(BallStateManager.State.Translating)
            translateByPic(copyForImageTranslation(bitmap))
        }
    }

    /** 截图位图会在 processScreenshot 的 finally 里回收，异步接口必须拿独立副本。 */
    private fun copyForImageTranslation(bitmap: Bitmap): Bitmap? {
        return try {
            bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false)
        } catch (e: OutOfMemoryError) {
            LogCollector.e(TAG, "图片翻译复制位图失败", e)
            null
        } catch (e: Exception) {
            LogCollector.e(TAG, "图片翻译复制位图失败", e)
            null
        }
    }

    // 文本翻译
    private suspend fun translateByText(
        str: String,
        sourceLangOverride: String? = null,
        targetLangOverride: String? = null,
        onTranslated: ((String) -> Unit)? = null,
    ) {
        val localTranslation = translatorText?.isLocalHeavyEngine() == true
        val lease = if (localTranslation) LocalTranslationCoordinator.tryAcquire() else null
        if (localTranslation && lease == null) {
            finalizeActiveGameTrace(com.moe.starflow.telemetry.TraceStatus.CANCELLED)
            isTranslating.set(false)
            showToast(getString(R.string.reader_translate_waiting_other), true)
            return
        }
        if (lease != null) localTranslationLease.set(lease)
        val generation = translationGeneration.incrementAndGet()
        val request = TranslationRequestSlot()
        textRequest = request
        val sourceLang = sourceLangOverride ?: prefs.getString("Source_Language", "ja")
        val targetLang = targetLangOverride ?: prefs.getString("Target_Language", "zh")
        // 用户自定义「翻译前处理」：只改**送进引擎的文本**，缓存/历史/上下文仍用原始 OCR 原文作键，
        // 否则同一个画面每次都会因为处理后的文本对不上而反复重翻。
        // ⚠️ 脚本必须离开主线程：本方法由主线程的截图 collector / 点击回调进来。
        val engineInput = withContext(Dispatchers.Default) { preprocessSource(str) }
        LogCollector.d(TAG, "开始文本翻译: ${engineInput.take(50)}..., $sourceLang → $targetLang")

        // 更新 AI 上下文（唯一入口）：网络 API 按设置的 token 预算裁剪，
        // 本地 LlamaCpp 忽略该设置、按模型自己的 ctx 裁剪（见 ContextBudget / ContextAwareTranslation）
        try {
        ContextBudget.applyTo(
            translatorText,
            contextHistory.toList(),
            contextEnabled,
            prefs
        )

        val engine = checkNotNull(translatorText)
            val trace = activeGameTraceRef.get() ?: com.moe.starflow.telemetry.PipelineTraceRecorder(
                module = com.moe.starflow.telemetry.PipelineModule.GAME_FLOATING,
                mode = "MANUAL_TRANSLATE",
                title = "游戏手动翻译",
                engineSummary = engine.effectiveEngineName,
                meta = com.moe.starflow.telemetry.TraceGroupMeta(
                    sessionId = sessionId,
                    runKind = com.moe.starflow.telemetry.TraceRunKind.GAME,
                ),
            ).also { activeGameTraceRef.set(it) }
            trace.engineSummary = engine.effectiveEngineName
            val apiSpan = trace.beginSpan(
                com.moe.starflow.telemetry.TraceLane.API,
                com.moe.starflow.telemetry.TraceSpanKind.API,
                "游戏翻译 API (${engine.effectiveEngineName})",
                fn = "translateByText()",
            )
            activeGameApiSpanRef.getAndSet(apiSpan)?.end()
            trace.incrementApiCalls(1)
            val logScope = trace.logScope(com.moe.starflow.utils.LogDomain.GAME, "API")
            request.attach(com.moe.starflow.utils.TraceLogContext.withBlockingScope(logScope) {
                engine.startTranslation(
                engineInput, sourceLang, targetLang,
            onPhase = { phase ->
                // 阶段提示：读取原文中 → 生成译文中
                lifecycleScope.launch(Dispatchers.Main) {
                    if (generation != translationGeneration.get() || translationCancelled) return@launch
                    when (phase) {
                        "prefill" -> statusOverlay.showImmediate(getString(R.string.manga_reading), autoDismiss = false)
                        "generate" -> statusOverlay.showImmediate(getString(R.string.text_translate_translating), autoDismiss = false)
                    }
                }
            },
            onPartial = { partial ->
                if (partial.isNotBlank()) trace.markTtfp()
                // 流式显示：Hy-MT2 等本地引擎边生成边更新悬浮窗，不等翻译完成
                lifecycleScope.launch(Dispatchers.Main) {
                    if (generation != translationGeneration.get() || translationCancelled) return@launch
                    if (partial.isNotBlank()) partialResultShown = true  // 已有部分结果上屏 → 再单击走确认弹窗
                    if (!isResultViewShowing) showResultView()
                    translationResultView.setText(partial)
                }
            },
            callback = { result ->
            apiSpan.end()
            activeGameApiSpanRef.compareAndSet(apiSpan, null)
            request.finish()
            lease?.close()
            if (lease != null) localTranslationLease.compareAndSet(lease, null)
            lifecycleScope.launch(Dispatchers.Main + com.moe.starflow.utils.TraceLogContext(logScope)) {
                if (generation != translationGeneration.get()) return@launch
                when (result) {
                    is TranslationResult.Success -> {
                        if (translationCancelled) {
                            if (activeGameTraceRef.compareAndSet(trace, null)) {
                                com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                                    this@FloatingBallService,
                                    trace.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.CANCELLED),
                                )
                            }
                            // 用户已停止翻译：忽略本次结果（stopTranslationNow 已提示）
                            LogCollector.d(TAG, "translateByText: 用户已停止，忽略成功结果")
                            return@launch
                        }
                        val elapsed = System.currentTimeMillis() - translateStartTime
                        LogCollector.d(TAG, "文本翻译成功: ${result.translatedText.take(50)}..., 耗时: ${elapsed}ms")
                        updateDebugStatus("【完成】", elapsedMs = elapsed)

                        // 用户自定义「翻译后处理」：引擎返回值 → 最终译文（上屏 / 入库 / 上下文都用它）。
                        // ⚠️ 脚本在后台线程跑：这段在 Main 上，不能就地执行（见 TextTransformer 注释）。
                        val finalText = withContext(Dispatchers.Default) {
                            postprocessTranslation(result.translatedText)
                        }

                        // 上屏（单条 = 按「同时显示原文」组合原文/译文；多条 = 最近 N 条译文）。
                        showGameResult(source = str, translated = finalText)
                        trace.markTtfp()

                        // 更新缓存并进入 IDLE
                        autoTranslateEngine?.onTranslationSuccess(str, finalText)
                        onTranslated?.invoke(finalText)
                        autoTranslateEngine?.markIdle()
                        ballStateManager?.setState(BallStateManager.State.Idle)
                        statusOverlay.showImmediate(getString(R.string.translating_done))
                        ballStateManager?.setState(BallStateManager.State.Completed)
                        updateDebugStatus("【IDLE】等待像素变化")

                        // 保存到历史并绑定甘特图轨迹
                        activeGameTraceRef.compareAndSet(trace, null)
                        saveTranslationToCache(
                            sourceText = str,
                            translatedText = finalText,
                            translatorName = translatorText?.effectiveEngineName ?: "Unknown",
                            // 起翻时快照，避免在途切语言把历史/缓存标成新语向。
                            sourceLang = sourceLang,
                            targetLang = targetLang,
                            traceRecorder = trace,
                        )

                        // 更新 AI 上下文：支持上下文的引擎（OpenAI 兼容 / 本地 LlamaCpp）都累积
                        if (contextEnabled && translatorText is ContextAwareTranslation) {
                            contextHistory.addLast(Pair(str, finalText))
                            // 按 token 预算裁剪（唯一实现），旧的「按轮数 removeFirst」已删
                            val kept = ContextBudget.trimInPlace(contextHistory, contextTokenBudget)
                            LogCollector.d(TAG, "上下文已更新: $kept 轮（预算 $contextTokenBudget tok）")
                        }
                    }
                    is TranslationResult.Error -> {
                        val st = if (translationCancelled) com.moe.starflow.telemetry.TraceStatus.CANCELLED
                        else com.moe.starflow.telemetry.TraceStatus.FAILED
                        if (!translationCancelled) {
                            trace.recordError(
                                lane = com.moe.starflow.telemetry.TraceLane.API,
                                label = "游戏翻译失败",
                                note = result.error.message ?: result.error.javaClass.simpleName,
                                fn = "translateByText()",
                                stage = "API",
                            )
                        }
                        if (activeGameTraceRef.compareAndSet(trace, null)) {
                            com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                                this@FloatingBallService,
                                trace.buildSnapshot(st),
                            )
                        }
                        if (translationCancelled) {
                            // 用户已停止翻译：不按失败处理
                            LogCollector.d(TAG, "translateByText: 用户已停止，忽略错误")
                            return@launch
                        }
                        LogCollector.e(TAG, "文本翻译失败", result.error)
                        updateDebugStatus("【错误】翻译失败")
                        statusOverlay.showError(
                                getString(
                                    R.string.translation_failed,
                                    result.error.message ?: getString(R.string.unknown_error)
                                )
                            )
                        ballStateManager?.setState(BallStateManager.State.Error)
                        translationResultView.setText(getString(R.string.translation_failed, result.error.message))
                        // 报错时停止自动翻译，让用户可以复制错误信息
                        if (isAutoTranslating) {
                            stopAutoTranslate()
                        }
                    }
                }
                isTranslating.set(false)
                exitScreenshotBusy()
                // 翻译完成后立即检查翻译期间是否已切到下一句台词（未变时录屏零拷贝跳过）
                if (isAutoTranslating) {
                    idleSinceElapsedMs = 0L
                    scheduleNextDetection(0L)
                }
            }
            }
            )
            })
        } catch (e: Throwable) {
            finalizeActiveGameTrace(
                status = if (e is kotlinx.coroutines.CancellationException) com.moe.starflow.telemetry.TraceStatus.CANCELLED
                else com.moe.starflow.telemetry.TraceStatus.FAILED,
                errorNote = if (e is kotlinx.coroutines.CancellationException) null else (e.message ?: e.javaClass.simpleName),
            )
            request.cancel()
            lease?.close()
            if (lease != null) localTranslationLease.compareAndSet(lease, null)
            isTranslating.set(false)
            throw e
        }
    }

    private fun translateByPic(bitmap: Bitmap?) {
        if (bitmap == null) {
            statusOverlay.showError(getString(R.string.image_translate_empty))
            ballStateManager?.setState(BallStateManager.State.Error)
            isTranslating.set(false)
            exitScreenshotBusy()
            return
        }
        val api = translatorPic
        if (api == null) {
            bitmap.recycle()
            ImageTranslationLog.configMissing(
                ImageTranslatorFactory.providerId(prefs), "game",
                missing = "factory returned null（见 ImageTranslatorFactory 的同段日志）",
            )
            statusOverlay.showError(getString(R.string.image_translate_api_not_configured))
            ballStateManager?.setState(BallStateManager.State.Error)
            isTranslating.set(false)
            exitScreenshotBusy()
            return
        }

        val generation = translationGeneration.incrementAndGet()
        val sourceLang = prefs.getString("Source_Language", "ja")
        val targetLang = prefs.getString("Target_Language", "zh")
        val busyToken = TranslationBusyRegistry.begin()
        imageBusyToken = busyToken
        api.getTranslation(bitmap, sourceLang, targetLang, "game") { result ->
            // 接口实现不回收调用方位图；上传副本由这里负责。
            if (!bitmap.isRecycled) bitmap.recycle()
            busyToken.release()
            if (imageBusyToken === busyToken) imageBusyToken = null
            lifecycleScope.launch(Dispatchers.Main) {
                if (generation != translationGeneration.get()) return@launch
                when (result) {
                    is TranslationResult.Success -> {
                        if (translationCancelled) {
                            LogCollector.d(TAG, "translateByPic: 用户已停止，忽略成功结果")
                        } else if (result.translatedText.isBlank()) {
                            LogCollector.e(TAG, "图片翻译返回空译文")
                            updateDebugStatus("【错误】图片翻译返回空译文")
                            statusOverlay.showError(getString(R.string.image_translate_empty))
                            ballStateManager?.setState(BallStateManager.State.Error)
                        } else {
                            val elapsed = System.currentTimeMillis() - translateStartTime
                            LogCollector.d(TAG, "图片翻译成功: ${result.translatedText.take(50)}..., 耗时: ${elapsed}ms")
                            updateDebugStatus("【完成】图片翻译", elapsedMs = elapsed)
                            statusOverlay.showImmediate(getString(R.string.image_translate_done))
                            ballStateManager?.setState(BallStateManager.State.Completed)
                            // 图片翻译没有原文文本：source 传 null —— 既不会覆盖「重新翻译」用的
                            // lastTranslatedSource，也不会在开启「同时显示原文」时把上一次文本翻译的原文串进来
                            showGameResult(source = null, translated = result.translatedText)
                            autoTranslateEngine?.markIdle()
                        }
                    }
                    is TranslationResult.Error -> {
                        if (translationCancelled) {
                            LogCollector.d(TAG, "translateByPic: 用户已停止，忽略错误")
                        } else {
                            // 失败详情已由 ImageTranslate 的 ✗ 行落盘（ctx=game），这里只更新界面
                            updateDebugStatus("【错误】图片翻译失败")
                            statusOverlay.showError(
                                getString(
                                    R.string.translation_failed,
                                    result.error.message ?: getString(R.string.unknown_error)
                                )
                            )
                            ballStateManager?.setState(BallStateManager.State.Error)
                            translationResultView.setText(getString(R.string.translation_failed, result.error.message))
                            // 报错时停止自动翻译，避免每 300ms 重复上传/报错
                            if (isAutoTranslating) {
                                stopAutoTranslate()
                            }
                        }
                    }
                }
                isTranslating.set(false)
                exitScreenshotBusy()
                if (isAutoTranslating) {
                    idleSinceElapsedMs = 0L
                    scheduleNextDetection(0L)
                }
            }
        }
    }

    private fun saveOcrToCache(
        sourceText: String,
        traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ) {
        lifecycleScope.launch {
            try {
                val sourceLang = prefs.getString("Source_Language", "ja")
                val targetLang = prefs.getString("Target_Language", "zh")
                val entry = CacheEntry(
                    type = TranslationCacheManager.MODE_GAME,
                    sourceText = sourceText,
                    translatedText = null,
                    resultBitmap = null,
                    sourceLang = sourceLang,
                    targetLang = targetLang,
                    translatorName = "OCR",
                    pHash = 0L,
                    sessionId = sessionId,
                    lastSessionId = sessionId,
                    processingState = com.moe.starflow.data.HistoryEntity.PROCESS_OCR,
                )
                var historyId = 0L
                try {
                    historyId = cacheManager.refreshGameCache(sourceText, sourceLang, targetLang, entry)
                } finally {
                    if (traceRecorder != null) {
                        com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                            this@FloatingBallService,
                            traceRecorder.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.OCR_ONLY),
                            if (historyId > 0L) listOf(com.moe.starflow.telemetry.PipelineTraceKeys.history(historyId)) else emptyList(),
                        )
                    }
                }
            } catch (e: Exception) {
                LogCollector.e("FloatingBallService", "保存 OCR 历史失败", e)
            }
        }
    }

    private fun saveTranslationToCache(
        sourceText: String,
        translatedText: String,
        translatorName: String,
        sourceLang: String,
        targetLang: String,
        traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ) {
        lifecycleScope.launch {
            try {
                val entry = CacheEntry(
                    type = TranslationCacheManager.MODE_GAME,
                    sourceText = sourceText,
                    translatedText = translatedText,
                    resultBitmap = null,
                    sourceLang = sourceLang,
                    targetLang = targetLang,
                    translatorName = translatorName,
                    pHash = 0L,
                    sessionId = sessionId,
                    lastSessionId = sessionId,
                    processingState = com.moe.starflow.data.HistoryEntity.PROCESS_TRANSLATED,
                )
                var historyId = 0L
                try {
                    // 先删除旧的同源记录，再保存新结果
                    historyId = cacheManager.refreshGameCache(sourceText, entry.sourceLang, entry.targetLang, entry)
                } finally {
                    if (traceRecorder != null) {
                        com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                            this@FloatingBallService,
                            traceRecorder.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.SUCCESS),
                            if (historyId > 0L) listOf(com.moe.starflow.telemetry.PipelineTraceKeys.history(historyId)) else emptyList(),
                        )
                    }
                }
            } catch (e: Exception) {
                LogCollector.e("FloatingBallService", "保存缓存失败", e)
            }
        }
    }

    /**
     * 重新翻译当前文本（从缓存标识旁的重新翻译按钮触发）
     */
    private fun retranslateCurrentText() {
        val sourceText = lastTranslatedSource
        if (sourceText.isNullOrBlank()) {
            showToast(getString(R.string.toast_no_translatable_content), true)
            return
        }
        if (isTranslating.get()) {
            showToast(getString(R.string.is_translating), true)
            return
        }
        isTranslating.set(true)
        manualFrameCache.clear()
        translationCancelled = false  // 重新翻译：重置取消标志
        partialResultShown = false    // 重新翻译：重置部分结果标志
        translateStartTime = System.currentTimeMillis()
        LogCollector.d(TAG, "重新翻译: ${sourceText.take(50)}...")
        statusOverlay.show(getString(R.string.retranslating))
        ballStateManager?.setState(BallStateManager.State.Translating)
        // translateByText 是 suspend（脚本要在后台线程跑）
        lifecycleScope.launch { translateByText(sourceText) }
    }

    /**
     * 显示提示消息
     * @param message 消息内容
     * @param immediate true=覆盖显示（状态进度、模型切换），false=队列显示（初始化、启停提示）
     */
    fun showToast(message: String, immediate: Boolean = false) {
        if (immediate) {
            statusOverlay.showImmediate(message)
        } else {
            statusOverlay.show(message)
        }
    }

    fun isViewAdded(v: View): Boolean = FloatingWindowOps.isViewAdded(windowManager, v)

    /** 视图是否已登记在 WindowManager 中（含 addView 后、首帧 attach 前的窗口期）。 */
    private fun isViewInWindow(v: View): Boolean = FloatingWindowOps.isViewInWindow(windowManager, v)

    private fun stopServiceAndRemoveViews() {
        cancelInFlightTranslation(showMessage = false)
        try {
            // 停止自动翻译引擎
            autoTranslateEngine?.stop()
            autoTranslateEngine = null

            // 停止自动翻译
            if (isAutoTranslating) {
                stopAutoTranslate()
            }

            // 移除所有窗口
            if (::floatingBallView.isInitialized) {
                FloatingWindowOps.removeViewSafely(windowManager, floatingBallView)
            }
            ballViewAdded = false
            if (::translationResultView.isInitialized) {
                FloatingWindowOps.removeViewSafely(windowManager, translationResultView)
            }
            if (::cropView.isInitialized) {
                FloatingWindowOps.removeViewSafely(windowManager, cropView)
            }

            // 清理资源
            hideDebugOverlay()
            OCRTextRecognizer.cleanup()
            imageBusyToken?.release()
            imageBusyToken = null
            translatorText?.release()
            translatorPic?.release()
            floatingBallTouchHelper?.cancelPending()
            lifecycleScope.cancel()

            // 发送服务停止的广播
            LocalBroadcastManager.getInstance(this).sendBroadcast(
                Intent(BroadcastAction.ACTION_FLOATING_BALL_SERVICE_STOPPED)
            )

            // 停止服务
            stopSelf()
        } catch (e: Exception) {
            showToast(getString(R.string.toast_stop_service_failed, e.message ?: ""))
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 清除后台时停止服务
        stopServiceAndRemoveViews()
    }

    override fun onDestroy() {
        try {
            languageMenuController?.dismissSubDialog()
            languageMenuController = null
            displayMonitor?.close()
            displayMonitor = null
            cancelInFlightTranslation(showMessage = false)
            LogCollector.d(TAG, "FloatingBallService onDestroy")
            super.onDestroy()
            // 服务停止 = 一次翻译会话结束 → 清空上下文（用户口径：「关闭截屏翻译进程」时重置）
            clearContext()
            // 最近译文只活在本次服务会话里，随服务结束清空（下次启动重新累积）
            recentResults.clear()
            // 注销悬浮球图标变更广播
            iconChangeReceiver?.let {
                androidx.localbroadcastmanager.content.LocalBroadcastManager.getInstance(this).unregisterReceiver(it)
            }
            iconChangeReceiver = null
            // 释放截图提供者
            (screenshotProvider as? MediaProjectionProvider)?.setOnFrameAvailableListener(null)
            screenshotProvider?.release()
            stopForegroundForScreenshot()
            // 注销 SharedPreferences listener
            prefChangeListener?.let {
                prefs.getSharedPreferences().unregisterOnSharedPreferenceChangeListener(it)
            }
            prefChangeListener = null

            // 停止自动翻译引擎
            autoTranslateEngine?.stop()
            autoTranslateEngine = null

            // 停止自动翻译
            if (isAutoTranslating) {
                stopAutoTranslate()
            }

            // 隐藏调试浮窗
            hideDebugOverlay()
            gameDebugOverlay = null

            // 释放状态提示条
            statusOverlay.release()

            // 释放悬浮球状态机
            ballStateManager?.release()
            ballStateManager = null

            // 清理 handler
            autoTranslateHandler.removeCallbacksAndMessages(null)

            // 移除所有窗口
            if (::floatingBallView.isInitialized) {
                FloatingWindowOps.removeViewSafely(windowManager, floatingBallView)
            }
            ballViewAdded = false
            if (::translationResultView.isInitialized) {
                FloatingWindowOps.removeViewSafely(windowManager, translationResultView)
            }
            if (::cropView.isInitialized) {
                FloatingWindowOps.removeViewSafely(windowManager, cropView)
            }

            // 清理资源
            OCRTextRecognizer.cleanup()
            translatorText?.release()
            translatorPic?.release()
            floatingBallTouchHelper?.cancelPending()
            floatingBallTouchHelper = null
            lifecycleScope.cancel()
            LogCollector.d(TAG, "FloatingBallService destroyed")
        } finally {
            StarFlowTileService.requestRefresh(this)
            com.moe.starflow.model.ModelLifecycleManager.unregisterHost("floating_ball")
        }
    }
}
