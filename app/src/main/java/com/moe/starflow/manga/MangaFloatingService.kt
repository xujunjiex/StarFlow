package com.moe.starflow.manga
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*
import com.moe.starflow.manga.state.*
import com.moe.starflow.manga.render.*
import com.moe.starflow.manga.merge.*

import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.types.*
import com.moe.starflow.manga.config.*
import com.moe.starflow.manga.pipeline.BatchOutcome
import com.moe.starflow.manga.pipeline.BatchPipelineConfig
import com.moe.starflow.manga.pipeline.BatchPipelineHost
import com.moe.starflow.manga.pipeline.IncrementalBatchPipeline
import com.moe.starflow.manga.debug.MangaFloatingDebugController
import com.moe.starflow.manga.debug.BubbleBoundaryDebugOverlay
import com.moe.starflow.manga.debug.MangaPageDebugRunner
import com.moe.starflow.manga.render.erase.BubbleBoundaryAnalyzer
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.widget.Toast
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.MangaFontSize
import com.moe.starflow.utils.MangaFontSizeDialog
import com.moe.starflow.utils.OcrEngineManager
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.view.WindowManager
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.moe.starflow.MainActivity
import com.moe.starflow.R
import com.moe.starflow.me.apiconfig.BuiltinProviders
import com.moe.starflow.me.apiconfig.ConfigurationStorage
import com.moe.starflow.me.apiconfig.OpenAIProviderConfig
import com.moe.starflow.translate.screenshot.AccessibilityEventHandler
import com.moe.starflow.translate.screenshot.AccessibilityServiceManager
import com.moe.starflow.translate.widget.BallStateManager
import com.moe.starflow.translate.widget.CropView
import com.moe.starflow.translate.widget.Dialogs
import com.moe.starflow.translate.screenshot.MediaProjectionProvider
import com.moe.starflow.translate.screenshot.ScreenshotData
import com.moe.starflow.translate.screenshot.ScreenshotManager
import com.moe.starflow.translate.screenshot.MediaProjectionIntentHolder
import com.moe.starflow.translate.screenshot.ScreenshotProvider
import com.moe.starflow.translate.screenshot.ScreenshotProviderFactory
import com.moe.starflow.translate.screenshot.ScreenshotTarget
import com.moe.starflow.translate.screenshot.ScreenCapturePermissionActivity
import com.moe.starflow.translate.FloatingLanguageCatalog
import com.moe.starflow.translate.ImageTranslationLog
import com.moe.starflow.translate.LanguagePairChangeGate
import com.moe.starflow.translate.cc.CcPack
import com.moe.starflow.translate.cc.ChineseConversionTranslation
import com.moe.starflow.translate.cc.ScriptVariant
import com.moe.starflow.translate.ImageTranslatorFactory
import com.moe.starflow.translate.ImageTextBlock
import com.moe.starflow.translate.TranslationPicAPI
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.isLocalHeavyEngine
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.ContextBudget
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.FloatingBallStyle
import com.moe.starflow.utils.FloatingBallTouchHelper
import com.moe.starflow.utils.FloatingWindowOps
import com.moe.starflow.utils.KeystoreManager
import com.moe.starflow.utils.TextSimilarity
import com.moe.starflow.utils.TranslationExecutionMode
import com.moe.starflow.utils.TranslationBusyRegistry
import com.moe.starflow.utils.ThemeManager
import com.moe.starflow.translate.TranslationStatusOverlay
import com.moe.starflow.utils.UiUtils
import com.moe.starflow.utils.UtilTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.resume
import translationapi.bingtranslation.BingTranslation
import translationapi.niutrans.NiuTranslation
import translationapi.doubaotranslation.DoubaoTranslation
import translationapi.volctranslation.VolcTranslation
import translationapi.azuretranslation.AzureTranslation
import translationapi.deepltranslation.DeepLTranslation
import translationapi.baidutranslation.BaiduTranslationText
import translationapi.tencentcloud.TencentTranslationText
import translationapi.nllbtranslation.NLLBTranslation
import translationapi.TranslatorFactory
import com.moe.starflow.data.CacheEntry
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.data.TranslationCacheUtils
import com.moe.starflow.utils.PerceptualHash
import org.json.JSONArray
import org.json.JSONObject
import java.util.LinkedList
import kotlin.math.abs
import kotlin.math.roundToInt

class MangaFloatingService : LifecycleService(),
    MangaOverlayWindowController.Host,
    MangaCapturePipeline.Host {

    /** 与 Activity 对称：Service 不走 attachBaseContext 的本地化，这里补上，悬浮菜单随应用语言。 */
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.moe.starflow.utils.LanguageManager.applyLanguage(newBase))
    }

    companion object {
        private const val TAG = "MangaFloatingService"
        private const val CAPTURE_TIMEOUT_MS = 2500L
        /** 图片直传日志的 `ctx=` 字段（悬浮窗整屏截图；不写页号，因为没有"页"的概念）。 */
        private const val IMAGE_CTX = "manga-overlay"
        /** 自动翻译下连续多少次 OCR 空才提示（节流） */
        private const val AUTO_EMPTY_NOTICE_AT = 3
        /** 自动翻译下连续多少次 OCR 空就关闭自动翻译（避免一直空转） */
        private const val AUTO_EMPTY_ABORT_COUNT = 20
        private const val NOTIFICATION_CHANNEL_ID = "manga_floating_service"
        private const val NOTIFICATION_ID = 7

        // 前台服务通知 ID（MediaProjection 模式需要）
        private const val FOREGROUND_NOTIFICATION_ID = 34766
        private const val SCREEN_CAPTURE_CHANNEL_ID = "screen_capture"

        private const val LANGUAGE_CHANGE_COALESCE_MS = 50L
        fun start(context: Context) {
            androidx.core.content.ContextCompat.startForegroundService(
                context, Intent(context, MangaFloatingService::class.java)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MangaFloatingService::class.java))
        }
    }

    // 手势动作配置
    private var singleClickAction = Constants.BallAction.TRANSLATE
    private var doubleClickAction = Constants.BallAction.AUTO_TRANSLATE
    private var longPressAction = Constants.BallAction.MENU

    private lateinit var windowManager: WindowManager
    private lateinit var floatingBallView: View
    /** 在屏的悬浮菜单：AlertDialog 的 window 背景/主题上下文都是建时定死的，主题切换要重建它。 */
    private var menuDialog: android.app.AlertDialog? = null
    private var languageMenuController: FloatingLanguageMenuController? = null
    /** 只合并「提示 / 翻译器重建」；状态失效必须每次回调无条件执行。 */
    private val languageChangeGate = LanguagePairChangeGate(LANGUAGE_CHANGE_COALESCE_MS)
    /** 悬浮球视图是否已添加到窗口（主题重建的守卫，lateinit 用 `?.` 不防未初始化）。 */
    private var ballViewAdded = false

    private var floatingBallParams: WindowManager.LayoutParams? = null

    /** service-scoped 结果覆盖层与复制模式委托；窗口/位图/切换渲染都归它，onDestroy 调 release()。 */
    private var overlayController: MangaOverlayWindowController? = null

    /** 悬浮球触控助手（服务创建并持有；onDestroy 清理 Handler 回调）。 */
    private var floatingBallTouchHelper: FloatingBallTouchHelper? = null

    private var isProcessing = false
    private val translationGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var translationCancelled = false  // 用户强制停止翻译：不保存结果；跨线程读（TranslateUtils 取消轮询）需 volatile
    /** 本次翻译是否已有部分气泡渲染上屏（分批渲染首批 / 本地模型流式出字）：决定单击悬浮球是直接终止还是弹确认 */
    private var partialRenderShown = false
    private var isMenuShowing = false

    // 翻译状态提示条
    private lateinit var statusOverlay: TranslationStatusOverlay

    // SharedPreferences listener（防止被 GC 回收）
    private var prefChangeListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    /** 四套引擎的调试开关键；悬浮窗自动翻译遇到任一开启都必须先让用户关调试。 */
    private val debugViewKeys = DetEngine.values().map { MangaPageDebugRunner.key(it) }.toSet()

    // 悬浮球图标变更广播接收器（防止被 GC 回收，跨 onCreate/onDestroy 复用同一实例）
    private var iconChangeReceiver: android.content.BroadcastReceiver? = null

    // 悬浮球状态机
    private var ballStateManager: BallStateManager? = null

    // Long press detection
    private val handler = Handler(Looper.getMainLooper())

    // AI 上下文（批次间增量渲染用；见 TranslateUtils.translateBubbles 的 forceContext）
    //
    // ⚠️ 这里**没有**上下文开关/预算字段：漫画的正常翻译刻意不使用上下文（`forceContext=false`），
    //    只有增量渲染的两批之间才用一次、用完回滚（`IncrementalBatchPipeline` 按 size 回滚）。
    //    预算是每次现读的（`ContextBudget.budgetOf`，在 `TranslateUtils` 里），因此设置项改动
    //    **不需要**在下面的 watchedKeys 里登记 —— 登记只会白白触发一次 config 重载与语言提示。
    //    原先那两个 `contextEnabled`/`contextMaxCount` 字段是死的（只赋值、从不读），已删。
    private val contextHistory = LinkedList<Pair<String, String>>()  // (原文, 译文) 对

    // Auto-translate — 基于图像哈希 + 区域级缓存的智能自动翻译
    // 状态机（autoTranslateEngine.isAutoTranslating/autoTranslateEngine.detectState/hash 等）移入 MangaAutoTranslateEngine
    private var wasAutoTranslatingBeforeCrop = false  // 框选前的自动翻译状态
    private var pendingAutoStart = false   // 等待权限授权后自动启动
    private var lastAutoFrameSeq: Long = -1L  // 自动检测上次读取的 VirtualDisplay 帧号
    private var accessibilityBackoffMs: Long = 0L  // 无障碍截图限流退避延迟
    private var ballHiddenForCleanCapture = false  // 无障碍干净重截期间是否隐藏了悬浮球
    private lateinit var autoTranslateEngine: MangaAutoTranslateEngine
    private lateinit var engineManager: MangaEngineManager
    // 区域级翻译缓存（TranslatedRegion/translatedRegions 移入 RegionCacheManager）
    private val regionCache = RegionCacheManager()

    // Crop selection
    private lateinit var cropView: CropView
    private var cropViewParams: WindowManager.LayoutParams? = null
    private var cropRect: RectF? = null
    private var isCropActive = false
    /**
     * `cropRect` 是在哪套几何下选出来的 —— **记的是那次截图帧的实测尺寸**（而非 `getScreenSize()`）。
     * 后者依赖 `CropView.onSizeChanged` 上报，框选确认后 CropView 已移除、该值不再更新，
     * 「几何变化」在框选界面关着时检测不到。帧尺寸每次截图都新鲜，且与框选窗口同几何。
     */
    private var cropRectFrameSize: android.util.Size? = null
    private var cropDisplayGeometry: DisplayGeometry? = null
    private var selectionDisplayGeometry: DisplayGeometry? = null
    private var displayMonitor: DisplayGeometryMonitor? = null
    private var activeCaptureRequest = -1L
    private var processingMapping: ScreenshotMapping? = null
    private var processingFrameActive = false
    private var isFullyInitialized = false
    private var captureTimeoutRunnable: Runnable? = null
    private var activeCaptureJob: kotlinx.coroutines.Job? = null
    private var ballHiddenForManualCapture = false

    private lateinit var prefs: CustomPreference
    private lateinit var config: MangaModeConfig

    // ── 引擎组合：单一数据源，所有标签/切换/初始化共用 ──
    private data class ComboDef(
        val key: String,
        val detEngine: DetEngine,
        val ocrEngine: OcrEngine,
        val labelRes: Int,
        val needsDownloadCheck: Boolean = false
    )

    /** 切换顺序：mlkit → ppocr → ppocrv6 → manga → mlkit */
    private val engineCombos = listOf(
        ComboDef("mlkit", DetEngine.MLKIT, OcrEngine.MLKit, R.string.manga_model_mlkit),
        ComboDef("ppocr", DetEngine.PP_OCR_V5, OcrEngine.PPOcrV5, R.string.manga_model_ppocr, needsDownloadCheck = true),
        ComboDef("ppocrv6", DetEngine.PP_OCR_V6, OcrEngine.PPOcrV6, R.string.manga_model_ppocrv6),
        ComboDef("manga", DetEngine.RT_DETR_V2, OcrEngine.MangaOcr, R.string.manga_model_manga_ocr, needsDownloadCheck = true),
    )

    /** 当前 config 匹配的组合（兜底 mlkit） */
    private fun currentCombo(): ComboDef = engineCombos.firstOrNull {
        it.detEngine == config.detEngine && it.ocrEngine == config.ocrEngine
    } ?: engineCombos[0]

    /** combo key → 显示标签；图片模式显示图片接口名，不再展示 OCR 组合。 */
    private fun comboLabel(combo: ComboDef): String =
        if (TranslationExecutionMode.isImage(this)) {
            getString(R.string.engine_status_image, ImageTranslatorFactory.label(this, prefs))
        } else {
            getString(combo.labelRes)
        }

    /** 检查需下载的组合是否可用 */
    private fun isComboAvailable(combo: ComboDef): Boolean = when {
        !combo.needsDownloadCheck -> true
        combo.key == "ppocr" -> PPOcrModelFiles.isV5DetDownloaded(this) && PPOcrModelFiles.isV5RecZhDownloaded(this)
        else -> RTDetrModelFiles.isModelAvailable(this) && MangaOcrModelFiles.isModelDownloaded(this)
    }

    /** 应用组合：更新 config + 持久化 + 初始化引擎 */
    private fun applyCombo(combo: ComboDef) {
        config = config.copy(detEngine = combo.detEngine, ocrEngine = combo.ocrEngine)
        val group = OcrEngineGroup.entries.firstOrNull {
            it.mangaDet == combo.detEngine && it.mangaOcr == combo.ocrEngine
        } ?: OcrEngineGroup.MLKIT
        OcrEngineManager.setOcrEngineGroup(prefs.getSharedPreferences(), group)
        showToast(getString(combo.labelRes), true)
        when (combo.key) {
            "ppocr" -> lifecycleScope.launch { engineManager.initPPOcrV5("检测器+识别器") }
            "ppocrv6" -> lifecycleScope.launch { engineManager.initPPOcrV6("检测器+识别器") }
            "manga" -> lifecycleScope.launch { engineManager.initRTDetrV2(); engineManager.ensureMangaOcrInitialized() }
            else -> {} // MLKit 无需初始化
        }
    }
    private var translatorText: TranslationTextAPI? = null
    private var translatorPic: TranslationPicAPI? = null
    private var imageBusyToken: TranslationBusyRegistry.Token? = null

    // 图片模式：接口只返回文本时的结果窗口由 overlayController 持有

    // 截图提供者
    private var screenshotProvider: ScreenshotProvider? = null

    // 缓存管理
    private lateinit var cacheManager: TranslationCacheManager
    private var forceRefresh = false
    /** service-scoped 截图翻译编排管线；缓存/落库上下文与增量批次都归它。 */
    private var capturePipeline: MangaCapturePipeline? = null

    // 复制模式、原文/译文切换与结果覆盖层由 overlayController 统一持有

    // 无障碍重截图：干净截图到达后拦截处理
    private var pendingCleanScreenshot = false
    private var pendingDetectionPHash = 0L
    private var pendingDetectionExtHashes: LongArray? = null

    // 当前翻译的原始全屏截图（未裁剪），用于缓存 originalBitmap
    // 注意：MediaProjectionProvider 和 AccessibilityProvider 的 data.fullBitmap 均为全屏截图，
    // 不会被裁剪。如果以后有截图提供者在 emit 前裁剪 fullBitmap，此处需同步更新。
    private var pendingFullBitmap: Bitmap? = null

    /** service-scoped 调试委托：调试窗口、边界 session 与滑块提示条都归它。 */
    private var debugController: MangaFloatingDebugController? = null

    // ---------- Lifecycle ----------

    override fun onCreate() {
        super.onCreate()
        com.moe.starflow.model.ModelLifecycleManager.registerHost("manga_floating")
        prefs = CustomPreference.getInstance(this)

        // 注册悬浮球图标变更广播（Personalization 设置页改图标时实时刷新）
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
                val key = intent?.getStringExtra("extra_icon_key") ?: return
                if (key == "Icon_Comic") {
                    // 重读状态机的 Idle 图标路径
                    ballStateManager?.setState(BallStateManager.State.Idle)
                }
            }
        }
        iconChangeReceiver = receiver
        androidx.localbroadcastmanager.content.LocalBroadcastManager.getInstance(this)
            .registerReceiver(receiver, android.content.IntentFilter("action_floating_ball_icon_changed"))

        statusOverlay = TranslationStatusOverlay.getInstance(this)
        cacheManager = TranslationCacheManager(this)
        // 读取手势动作配置
        singleClickAction = Constants.BallAction.fromValue(prefs.getString("Ball_Gesture_Single_Click", "0").toIntOrNull() ?: 0)
        doubleClickAction = Constants.BallAction.fromValue(prefs.getString("Ball_Gesture_Double_Click", "2").toIntOrNull() ?: 2)
        longPressAction = Constants.BallAction.fromValue(prefs.getString("Ball_Gesture_Long_Press", "1").toIntOrNull() ?: 1)
        config = loadConfig()
        // 自动翻译状态机（副作用经回调注入服务）
        autoTranslateEngine = MangaAutoTranslateEngine(
            context = this,
            isResultOrMenuShowing = { isAnyResultShowing() || isMenuShowing },
            isProcessing = { isProcessing },
            onShowProgress = { showProgressOverlay(it) },
            onDismissProgress = { dismissProgressOverlay() },
            onTriggerTranslation = { triggerAutoDetectCapture() },
            onClearRegionCache = { regionCache.clear() },
            onShowToast = { showToast(it) },
            getIdleIntervalMs = { MangaAutoTranslateEngine.DETECT_INTERVAL_MS },
            getMotionIntervalMs = {
                if (screenshotProvider is MediaProjectionProvider) {
                    MangaAutoTranslateEngine.MOTION_INTERVAL_MEDIA_PROJECTION_MS
                } else {
                    MangaAutoTranslateEngine.MOTION_INTERVAL_ACCESSIBILITY_MS
                }
            }
        )
        // OCR 引擎初始化/释放管理器（引擎为静态单例，UI 副作用经回调）
        engineManager = MangaEngineManager(
            context = this,
            scope = lifecycleScope,
            onShowToast = { showToast(it) },
            loadConfig = { loadConfig() },
            onMangaOcrError = { msg ->
                statusOverlay.showError(msg)
                ballStateManager?.setState(BallStateManager.State.Error)
            },
            onMangaOcrDownloadRequired = { msg ->
                statusOverlay.showImmediate(msg)
                ballStateManager?.setState(BallStateManager.State.Idle)
            }
        )
        checkLanguageHints()
        initTranslator()

        // 新会话开始：清掉共享引擎（LlamaCppSharedHolder 是进程级实例）里可能残留的上下文
        clearContext()

        // 监听源语言、引擎、结果样式变化，实时检查语言/模型提示并刷新 config
        val watchedKeys = setOf(
            "Ocr_Engine_Group",
            "Source_Language",
            "Target_Language",
            "Manga_Det_Model",
            "Manga_Rec_Model",
            com.moe.starflow.manga.config.MangaModeConfig.KEY_KEEP_TEXT_FREE,
            "Manga_Text_Color",
            "Manga_BG_Color",
            "Manga_Text_Direction",
            // RT-DETR + manga-ocr 的渲染方向（在【识别自由文字】正下方）：改完立刻重读 config
            com.moe.starflow.manga.config.RtTextDirection.KEY,
            TranslationCacheManager.KEY_MANGA_HORIZONTAL_ALIGN,
            TranslationCacheManager.KEY_MANGA_TRACKING,
            TranslationCacheManager.KEY_MANGA_LEADING,
            MangaOverlayBgStyle.KEY_CORNER_DP,
            MangaOverlayBgStyle.KEY_FEATHER_DP,
            // 字号：设置页 / 阅读器面板改完要立刻重读 config，否则悬浮窗还用旧字号渲染
            com.moe.starflow.utils.MangaFontSize.KEY_SIZE,
            com.moe.starflow.utils.MangaFontSize.KEY_AUTO,
            com.moe.starflow.utils.MangaFontSize.KEY_SCALE
        )
        prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when {
                key == BubbleBoundaryDebugOverlay.KEY_ENABLED || key in debugViewKeys -> {
                    debugController?.dismissAll()
                    // 自动翻译在调试模式下只会反复弹调试视图；开调试即停自动并提示，不能让它静默空转
                    if (autoTranslateEngine.isAutoTranslating && isEngineDebugMode()) {
                        stopAutoTranslate()
                        showToast(getString(R.string.manga_debug_requires_off), true)
                    }
                }
                // 翻译模型 / 聚合 AI 厂商 / 自定义 API / GGUF 模型 / 简繁策略任一变更：统一重建 translator
                translationapi.TranslatorFactory.isTextTranslatorPrefKey(key) -> {
                    if (!TranslationExecutionMode.isImage(this)) initTranslator()
                }
                // 执行模式/图片接口切换：图片接口与文本接口不是同一套实例，必须重建
                key == TranslationExecutionMode.KEY ||
                    key == "Pic_API" || key == "Custom_Pic_API" -> rebuildTranslatorForMode()
                // 主题切换：Service 不随 AppCompat 重建，在屏的悬浮球/弹窗要手动重建才跟上
                key == ThemeManager.KEY -> rebuildThemedWindows()
                // 悬浮球大小 / 透明度：设置页拖完立刻应用到在屏的球
                key in FloatingBallStyle.KEYS -> applyBallStyle()
                key == "Source_Language" || key == "Target_Language" -> handleLanguagePairChanged()
                key in watchedKeys -> {
                    debugController?.dismissBoundaryDebug()
                    config = loadConfig()
                    checkLanguageHints()
                    if (autoTranslateEngine.isAutoTranslating && isEngineDebugMode()) {
                        stopAutoTranslate()
                        showToast(getString(R.string.manga_debug_requires_off), true)
                    }
                }
            }
        }
        prefs.getSharedPreferences().registerOnSharedPreferenceChangeListener(prefChangeListener)
        rebuildThemedWindows()

        // 互斥：停止普通翻译服务
        try {
            stopService(Intent(this, com.moe.starflow.translate.FloatingBallService::class.java))
        } catch (e: Exception) {
            LogCollector.w(TAG, "Could not stop FloatingBallService", e)
        }

        createNotificationChannel()
        // 先初始化截图提供者：前台服务类型要按它选，权限检查也在 UI 初始化之前。
        initScreenshotProvider()

        // Android 10+ 前台服务必须带类型，且 getMediaProjection() 要求 mediaProjection
        // 类型先就位 —— 录屏模式直接上报它。无障碍模式没有投影，Android 10–13 用无类型的
        // 2 参重载即可；只有 API 34+（强制要求类型）才退回 specialUse 占位。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when {
                screenshotProvider is MediaProjectionProvider -> startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )

                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )

                else -> startForeground(NOTIFICATION_ID, buildNotification())
            }
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }

        if (screenshotProvider is MediaProjectionProvider) {
            if (!(screenshotProvider as MediaProjectionProvider).ensureInitialized()) {
                LogCollector.d(TAG, "MediaProjection needs permission, deferring UI init")
                ScreenCapturePermissionActivity.start(this, "manga")
                // 不创建 UI，等授权后再初始化
                return
            }
        }

        // 权限就绪，正常初始化 UI
        completeFullInit()

        LogCollector.d(TAG, "MangaFloatingService created")
    }

    private fun completeFullInit() {
        if (isFullyInitialized) return
        isFullyInitialized = true
        initializeViews()
        com.moe.starflow.translate.StarFlowTileService.requestRefresh(this)
        displayMonitor = DisplayGeometryMonitor(this) { invalidateDisplayGeometry() }
        setupScreenshotCollector()

        // 图片模式不加载任何本地 OCR/检测模型
        if (!TranslationExecutionMode.isImage(this)) {
            initOcrEnginesForTextMode()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 清除后台时停止服务
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra("PERMISSION_RESULT", false) == true) {
            LogCollector.d(TAG, "Permission granted, initializing Shooter")
            updateForegroundTypeForMediaProjection()
            val initialized = (screenshotProvider as? MediaProjectionProvider)?.ensureInitialized() ?: false
            LogCollector.d(TAG, "Shooter init result: $initialized")
            if (initialized) {
                completeFullInit()
                com.moe.starflow.translate.StarFlowTileService.requestRefresh(this)
            }
            if (pendingAutoStart && initialized) {
                pendingAutoStart = false
                LogCollector.d(TAG, "Starting pending auto-translate")
                startAutoTranslate()
            } else if (autoTranslateEngine.isAutoTranslating && initialized) {
                LogCollector.d(TAG, "Resuming auto-translate")
                autoTranslateEngine.scheduleNextDetection(0L)
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        try {
            languageMenuController?.dismissSubDialog()
            languageMenuController = null
            clearCaptureTimeout()
            debugController?.release()
            displayMonitor?.close()
            displayMonitor = null
            super.onDestroy()
            // 服务停止 = 一次翻译会话结束 → 清空上下文（用户口径：「关闭截屏翻译进程等待」）。
            // 关键是**引擎侧**那份：LlamaCpp 是进程级共享实例，服务重建后还是同一个对象，
            // 不清就会把上一个会话的历史接着当上下文用。本字段随 Service 实例一起销毁，清它只是顺带。
            clearContext()
            // 注销悬浮球图标变更广播
            iconChangeReceiver?.let {
                androidx.localbroadcastmanager.content.LocalBroadcastManager.getInstance(this).unregisterReceiver(it)
            }
            iconChangeReceiver = null
            // 释放截图提供者
            screenshotProvider?.release()
            stopForegroundForScreenshot()
            // 注销 SharedPreferences listener
            prefChangeListener?.let {
                prefs.getSharedPreferences().unregisterOnSharedPreferenceChangeListener(it)
            }
            prefChangeListener = null
            // 先取消协程，防止 View 清理后又由协程回调添加新 View
            lifecycleScope.cancel()
            // 结果覆盖层/复制按钮/切换渲染与源图统一由控制器释放
            overlayController?.release()
            removeAllViews()
            statusOverlay.release()
            ballStateManager?.release()
            ballStateManager = null
            imageBusyToken?.release()
            imageBusyToken = null
            translatorText?.release()
            translatorPic?.release()
            autoTranslateEngine.clearScheduled()
            (screenshotProvider as? MediaProjectionProvider)?.setOnFrameAvailableListener(null)
            ScreenshotManager.setEventTriggerActive(false)
            regionCache.clear()

            // 发送广播通知 UI 更新按钮状态
            val stopIntent = Intent(com.moe.starflow.translate.BroadcastAction.ACTION_MANGA_SERVICE_STOPPED)
            androidx.localbroadcastmanager.content.LocalBroadcastManager.getInstance(this).sendBroadcast(stopIntent)
            LogCollector.d(TAG, "MangaFloatingService destroyed")
        } finally {
            com.moe.starflow.translate.StarFlowTileService.requestRefresh(this)
            // 交由进程级 ModelLifecycleManager 在后台经非阻塞锁统一回收空闲视觉/OCR/擦除模型，
            // 避免在主线程阻塞或误杀同时仍在阅读器中运行的后台章节任务。
            com.moe.starflow.model.ModelLifecycleManager.unregisterHost("manga_floating")
        }
    }

    // ---------- Initialization ----------

    /**
     * 清空 AI 上下文（内存历史 + 引擎里已推入的那份）。
     * 时机：**新会话开始**（`onCreate`）与**服务停止**（`onDestroy`）——
     * 与 `FloatingBallService.clearContext` 同一口径，理由见那边的注释。
     */
    private fun clearContext() {
        if (contextHistory.isNotEmpty()) {
            LogCollector.d(TAG, "清空 AI 上下文（${contextHistory.size} 轮）")
            contextHistory.clear()
        }
        ContextBudget.clear(translatorText)
    }

    // 初始化截图提供者（实例归本服务，onDestroy 释放）
    private fun initScreenshotProvider() {
        screenshotProvider = ScreenshotProviderFactory.create(
            this, prefs.getSharedPreferences(), ScreenshotTarget.MANGA
        )
        LogCollector.d(TAG, "Screenshot provider initialized: ${screenshotProvider?.javaClass?.simpleName}")
    }

    private fun reloadConfig() {
        config = loadConfig()
        translatorText?.release()
        initTranslator()
    }

    private fun initTranslator() {
        val imageMode = TranslationExecutionMode.isImage(this)
        LogCollector.d(
            TAG,
            "initTranslator: imageMode=$imageMode, Text_API=${prefs.getInt("Text_API", Constants.TextApi.BING.id)}, " +
                "Pic_API=${prefs.getInt("Pic_API", Constants.PicApi.BAIDU.id)}",
        )
        translatorText?.release()
        translatorText = null
        translatorPic?.release()
        translatorPic = null
        regionCache.clear()
        try {
            if (imageMode) {
                translatorPic = ImageTranslatorFactory.create(this, prefs)
                if (translatorPic == null) {
                    LogCollector.e(TAG, "initTranslator: 图片接口创建失败")
                    showToast(getString(R.string.image_translate_api_not_configured), true)
                } else {
                    showToast(
                        getString(R.string.image_translate_api_configured, ImageTranslatorFactory.label(this, prefs)),
                    )
                }
            } else {
                translatorText = TranslatorFactory.create(this, prefs, TranslatorFactory.Mode.MANGA)
                if (translatorText == null) {
                    LogCollector.e(TAG, "initTranslator: 引擎创建失败")
                    showToast(getString(R.string.toast_engine_init_failed))
                } else {
                    val apiName = translatorText!!.effectiveEngineName
                    showToast(getString(R.string.toast_engine_init_ok, apiName))
                }
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "initTranslator: Exception", e)
            showToast(getString(R.string.toast_init_error_format, e.message ?: ""))
        }

        LogCollector.d(
            TAG,
            "initTranslator: result text=${translatorText?.effectiveEngineName}, pic=${translatorPic?.javaClass?.simpleName}",
        )
    }


    /**
     * 执行模式 / 图片接口变化：停自动翻译、释放旧翻译器、按新模式重建；
     * 切回文本模式时补初始化本地 OCR/检测引擎。图片模式不初始化 OCR。
     */
    private fun rebuildTranslatorForMode() {
        try {
            if (autoTranslateEngine.isAutoTranslating) stopAutoTranslate()
            initTranslator()
            LogCollector.d(
                TAG,
                "翻译器已重建 image=${TranslationExecutionMode.isImage(this)} " +
                    "provider=${ImageTranslatorFactory.providerId(prefs)}",
            )
            if (!TranslationExecutionMode.isImage(this)) {
                config = loadConfig()
                initOcrEnginesForTextMode()
                checkLanguageHints()
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "执行模式切换后重建翻译器失败", e)
        }
    }

    /**
     * 缓存/历史里的「翻译器」名。
     *
     * 图片直传要显示图片接口名（`图片翻译：百度翻译`）：这条路径没有 `translatorText`，
     * det/ocr 组合也根本没参与，走 [TranslateUtils.buildTranslatorDisplayName] 会落成
     * 「Unknown · PP-OCRv6+PP-OCRv6」这种误导性名字。
     */
    private fun translatorDisplayName(): String =
        if (TranslationExecutionMode.isImage(this)) {
            getString(R.string.engine_status_image, ImageTranslatorFactory.label(this, prefs))
        } else {
            TranslateUtils.buildTranslatorDisplayName(
                translatorText, config.detEngine, config.ocrEngine, prefs.getSharedPreferences()
            )
        }

    /** 文本模式按当前配置初始化本地 OCR/检测引擎；图片模式调用方不要调。 */
    private fun initOcrEnginesForTextMode() {
        when (config.ocrEngine) {
            OcrEngine.MLKit -> {}  // MLKit 无需初始化
            OcrEngine.MangaOcr -> lifecycleScope.launch { engineManager.ensureMangaOcrInitialized() }
            OcrEngine.PPOcrV5 -> lifecycleScope.launch { engineManager.initPPOcrV5("识别器") }
            OcrEngine.PPOcrV6 -> lifecycleScope.launch { engineManager.initPPOcrV6("识别器") }
        }
        when (config.detEngine) {
            DetEngine.MLKIT -> {}
            DetEngine.RT_DETR_V2 -> lifecycleScope.launch { engineManager.initRTDetrV2() }
            DetEngine.PP_OCR_V5 -> lifecycleScope.launch { engineManager.initPPOcrV5("检测器") }
            DetEngine.PP_OCR_V6 -> lifecycleScope.launch { engineManager.initPPOcrV6("检测器") }
        }
    }

    private fun loadConfig(): MangaModeConfig {
        val spacing = MangaTextSpacing.read(prefs.getSharedPreferences())
        // det/ocr 统一从 Ocr_Engine_Group 读（旧 Manga_Det_Model/Manga_Rec_Model 仅作为一次迁移输入，见 OcrEngineManager）
        val group = OcrEngineManager.getOcrEngineGroup(prefs.getSharedPreferences())
        val detEngine = group.mangaDet
        // RT-DETR-V2 检测器已输出气泡/区域级结果，不需要 BubbleDetector 再次聚类
        val autoDetectBubble = if (detEngine == DetEngine.RT_DETR_V2) {
            false
        } else {
            prefs.getBoolean("Manga_Auto_Detect_Bubble", true)
        }
        return MangaModeConfig(
            enabled = true,
            textDirection = VerticalFlow.fromPref(prefs.getString("Manga_Text_Direction", "0")).toTextDirection(),
            smartBackground = prefs.getBoolean("Manga_Smart_Background", true),
            autoDetectBubble = autoDetectBubble,
            fontSize = prefs.getFloat("Manga_Font_Size", 16f),
            autoFontSize = prefs.getBoolean("Manga_Auto_Font_Size", true),
            fontScale = MangaFontSize.scaleFromPrefs(prefs.getSharedPreferences()),
            sourceLang = prefs.getString("Source_Language", "ja"),
            targetLang = prefs.getString("Target_Language", "zh"),
            textColor = prefs.getInt("Manga_Text_Color", android.graphics.Color.BLACK),
            bgColor = prefs.getInt("Manga_BG_Color", android.graphics.Color.argb(240, 255, 255, 255)),
            ocrEngine = group.mangaOcr,
            detEngine = detEngine,
            keepTextFree = prefs.getBoolean(
                com.moe.starflow.manga.config.MangaModeConfig.KEY_KEEP_TEXT_FREE, true
            ),
            horizontalAlign = when (prefs.getString(TranslationCacheManager.KEY_MANGA_HORIZONTAL_ALIGN, "1")) {
                "0" -> TextAlign.LEFT
                "2" -> TextAlign.RIGHT
                else -> TextAlign.CENTER
            },
            trackingRatio = spacing.trackingRatio,
            leadingRatio = spacing.leadingRatio,
            // RT-DETR-V2 + manga-ocr 的渲染方向（两态，默认竖排右→左）：该路径不做横竖判断
            rtTextDirection = RtTextDirection.load(prefs.getSharedPreferences())
        )
    }

    @SuppressLint("InflateParams")
    private fun initializeViews() {
        windowManager = com.moe.starflow.translate.screenshot.OverlayWindow.context(this)
            .getSystemService(WINDOW_SERVICE) as WindowManager
        // 结果覆盖层/复制模式委托：窗口与位图归它，服务只保留显式回调
        overlayController = MangaOverlayWindowController(this)
        // 截图翻译编排：缓存/落库上下文与增量批次归它
        capturePipeline = MangaCapturePipeline(this)
        debugController = MangaFloatingDebugController(
            context = this,
            windowManager = windowManager,
            scope = lifecycleScope,
            prefs = prefs,
            config = { config },
            cropRect = { cropRect?.let { RectF(it) } },
            screenSize = { getScreenSize() },
            dpToPx = ::dpToPx,
            translationGeneration = { translationGeneration.get() },
            translationCancelled = { translationCancelled },
            onDismissResultOverlay = { dismissResultOverlay() },
            onBringFloatingBallToFront = { bringFloatingBallToFront() },
        )

        // Create floating ball using original layout (65dp icon)
        floatingBallView = LayoutInflater.from(this).inflate(R.layout.floatball_layout, null)
        // UI 同步字体（开关开启时）：Service 无 Factory2，树遍历应用
        com.moe.starflow.utils.FontSync.applyToTree(floatingBallView!!)

        floatingBallParams = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            format = PixelFormat.RGBA_8888
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.START or Gravity.TOP
            x = 80
            y = 300
        }

        windowManager.addView(floatingBallView, floatingBallParams)
        ballViewAdded = true

        ballStateManager = BallStateManager(this, floatingBallView, BallStateManager.Mode.Comic)
        ballStateManager?.setState(BallStateManager.State.Idle)

        // 加载自定义悬浮球图标
        // 一次性迁移：旧 Custom_Floating_Pic 首次遇到时复制到 Icon_Comic
        if (!prefs.contains("Icon_Comic")) {
            val legacy = prefs.getString("Custom_Floating_Pic", "")
            if (legacy.isNotEmpty()) prefs.setString("Icon_Comic", legacy)
        }

        val iconName = prefs.getString("Icon_Comic", "comic-1.准备识别-打开漫画页面.png")
        val iconView = floatingBallView.findViewById<ImageView>(R.id.floating_ball_icon)
        if (iconName.isEmpty()) {
            iconView.setImageResource(R.mipmap.icon_comic_default)
        } else {
            val iconFile = java.io.File(getExternalFilesDir(null), "icon/$iconName")
            try {
                if (iconFile.exists()) {
                    val bitmap = android.graphics.BitmapFactory.decodeFile(iconFile.absolutePath)
                    iconView.setImageBitmap(bitmap)
                } else {
                    iconView.setImageResource(R.mipmap.icon_comic_default)
                }
            } catch (e: Exception) {
                LogCollector.w(TAG, "Failed to load custom icon", e)
                iconView.setImageResource(R.mipmap.icon_comic_default)
            }
        }

        // 悬浮球配色跟着应用主题（Service 自己不随 AppCompat 重建）
        rebuildThemedWindows()

        // 悬浮球大小 / 透明度（个性化设置；游戏与漫画共用同一份，改完由 prefChangeListener 实时应用）
        // 走 applyBallStyle() 而不是裸 apply：它同时按新尺寸把窗口夹回屏内（球变大只向右下长）
        applyBallStyle()

        setupTouchListener()

        // Progress overlay (initially not added)
        // Crop view (initially not added)
        cropView = CropView(this)
        // ⚠️ MATCH_PARENT，与游戏模式口径一致（原先这里用 getScreenSize() 的像素值，
        // 而该方法在横屏下会被冻结成竖屏 → 窗口与真实显示不一致）。此值虽会被
        // startCropSelection() 覆盖，但留着错误的初值是误导 —— 任何"只 addView 一次"的路径都会中招。
        cropViewParams = com.moe.starflow.translate.screenshot.OverlayWindow.fullDisplayParams().apply {
            format = PixelFormat.TRANSLUCENT
        }
    }

    /**
     * 获取屏幕真实物理像素尺寸（横屏/竖屏都正确，包含系统栏区域）
     * resources.displayMetrics 在 Service 上下文中可能返回竖屏尺寸
     */
    @Suppress("DEPRECATION")
    private fun getScreenSize(): android.util.Size {
        val p = com.moe.starflow.utils.DisplaySize.size(this)
        return android.util.Size(p.x, p.y)
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    // ---------- Touch handling ----------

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

    // ---------- Long press menu ----------

    private fun showMenu() {
        val cropLabel = if (cropRect != null) {
            getString(R.string.manga_mode_crop)
        } else {
            getString(R.string.manga_mode_fullscreen)
        }

        isMenuShowing = true

        // 普通模式：固定搭配，3 个合法组合循环（高级模式菜单已删除）
        showMenuSimple(cropLabel)
    }

    /**
     * 普通模式菜单：从 engineCombos 读取当前标签
     */
    private fun showMenuSimple(cropLabel: String) {
        val modelLabel = comboLabel(currentCombo())

        // ⚠️ 必须用 ThemeManager.dialogContext：Service 自己拿的是系统默认浅色主题，
        // 标题/正文恒为深色字，压在 dialog_background 翻出来的深色背景上会看不清
        val dlgCtx = ThemeManager.dialogContext(this)
        val showModeSwitch = prefs.getBoolean(
            com.moe.starflow.translate.FloatingBallMode.PREF_MODE_SWITCH_ENABLED,
            false,
        )
        val result = Dialogs.mangaMenuDialogSimple(
            dlgCtx, autoTranslateEngine.isAutoTranslating, cropLabel, modelLabel, showModeSwitch
        )
        val dialog = result.dialog
        val listView = result.listView
        val dlgBg = result.backgroundRes

        languageMenuController?.dismissSubDialog()
        languageMenuController = FloatingLanguageMenuController(
            service = this,
            mode = FloatingLanguageCatalog.FloatingMode.MANGA,
            rootView = result.rootView,
            prefs = prefs,
            isAutoTranslating = { autoTranslateEngine.isAutoTranslating },
            onToast = { showToast(it, true) },
            onLanguageChanged = { handleLanguagePairChanged() },
        )

        listView.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, which, _ ->
            when (result.actions.getOrNull(which)) {
                null -> Unit
                MangaMenuAction.CROP_POSITION -> {
                    // 切换全屏/框选
                    if (cropRect != null) {
                        cropRect = null
                        showToast(getString(R.string.manga_mode_fullscreen), true)
                        val adapter = listView.adapter as com.moe.starflow.translate.widget.MenuDialogAdapter
                        adapter.updateLabel(
                            result.actions.indexOf(MangaMenuAction.CROP_POSITION),
                            "${getString(R.string.manga_crop_toggle)}：${getString(R.string.manga_mode_fullscreen)}",
                        )
                    } else {
                        dialog.dismiss()
                        handler.postDelayed({ startCropSelection() }, 200)
                    }
                }
                MangaMenuAction.FONT_SIZE -> {
                    if (autoTranslateEngine.isAutoTranslating) {
                        showToast(getString(R.string.auto_translate_disabled_hint), true)
                    } else {
                        showFontSizeDialog()
                    }
                }
                MangaMenuAction.MODEL -> {
                    if (autoTranslateEngine.isAutoTranslating) {
                        showToast(getString(R.string.auto_translate_disabled_hint), true)
                    } else {
                        // 切换模型（固定搭配）
                        toggleModelSimple(dialog, listView, result.actions)
                    }
                }
                MangaMenuAction.AUTO_TRANSLATE -> {
                    toggleAutoTranslate()
                    // 自动翻译中语言条置灰；切换后立即刷新，避免菜单仍显示旧的可点击状态。
                    languageMenuController?.refresh()
                    val adapter = listView.adapter as com.moe.starflow.translate.widget.MenuDialogAdapter
                    val autoIdx = result.actions.indexOf(MangaMenuAction.AUTO_TRANSLATE)
                    if (autoTranslateEngine.isAutoTranslating) {
                        adapter.updateLabel(autoIdx, getString(R.string.manga_menu_stop_auto))
                        adapter.updateIcon(autoIdx, R.drawable.stop_auto)
                    } else {
                        adapter.updateLabel(autoIdx, getString(R.string.manga_menu_auto_translate))
                        adapter.updateIcon(autoIdx, R.drawable.start_auto)
                    }
                }
                MangaMenuAction.SWITCH_GAME -> {
                    if (autoTranslateEngine.isAutoTranslating) {
                        showToast(getString(R.string.floating_menu_cannot_switch_auto), true)
                    } else {
                        dialog.dismiss()
                        com.moe.starflow.translate.QuickTileLaunchActivity.launch(
                            this@MangaFloatingService,
                            com.moe.starflow.translate.FloatingBallMode.GAME,
                        )
                    }
                }
                MangaMenuAction.CLOSE_BALL -> {
                    dialog.dismiss()
                    stopSelf()
                }
                MangaMenuAction.BACK_MAIN -> {
                    dialog.dismiss()
                    backToMainActivity()
                }
            }
        }

        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(dlgBg)
        val menuScreenSize = getScreenSize()
        FloatingWindowOps.applyMenuWindowSize(dialog, resources, menuScreenSize.width, menuScreenSize.height)
        menuDialog = dialog
        dialog.setOnDismissListener {
            isMenuShowing = false
            menuDialog = null
            languageMenuController?.dismissSubDialog()
            languageMenuController = null
        }
    }

    /** 重建菜单时复用同一套标题文案（与长按入口一致）。 */
    private fun currentCropLabelForMenu(): String = if (cropRect != null) {
        getString(R.string.manga_mode_crop)
    } else {
        getString(R.string.manga_mode_fullscreen)
    }

    /**
     * 应用主题切换后重建在屏窗口。
     *
     * 悬浮窗是长命 Service，`AppCompatDelegate` 重建 Activity 时不会重建它，Service 自己的
     * Resources 又恒定跟随系统 → 不主动重建的话：开着的菜单要等用户关掉重开才变色，悬浮球
     * 一直停在旧配色。悬浮球用与主题同源的底色盘托住（自定义图标是用户 PNG，不能变色）。
     */
    private fun rebuildThemedWindows() {
        // lateinit 字段在服务刚起、球还没加进窗口时不可读（`?.` 不防未初始化），先挡住
        if (!ballViewAdded) return

        floatingBallView.setBackground(ThemeManager.ballPlateDrawable(this))
        // 在屏的菜单：AlertDialog 的 window 背景与主题上下文都是建时定死的，只能重建
        val menu = menuDialog
        if (menu != null && menu.isShowing) {
            isMenuShowing = false
            languageMenuController?.dismissSubDialog()
            languageMenuController = null
            menu.setOnDismissListener(null)   // 别让 dismiss 把重建出来的菜单标记抹掉
            menu.dismiss()
            showMenuSimple(currentCropLabelForMenu())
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

    private fun backToMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(intent)
    }

    // ---------- Fullscreen translate ----------

    private fun clearCrop() {
        cropRect = null
        showToast(getString(R.string.manga_mode_fullscreen))
    }

    // ---------- Menu actions ----------

    /**
     * 源/目标语言变化后的统一失效路径。
     *
     * ⚠️ 状态失效（config、区域缓存、命中记录、调试边界、自动翻页、语言条）**每次回调都立即执行**；
     * 只有提示与翻译器重建按「语向对」合并。`APIConfig` / 语言菜单会先写 Source 再写 Target，
     * 第二次回调虽然距第一次不足 50ms，但语向对已经变了，必须用最新语向执行。
     */
    private fun handleLanguagePairChanged() {
        // 1) 状态失效：无条件执行，绝不能被去重跳过。
        config = loadConfig()
        regionCache.clear()
        capturePipeline?.resetCacheTracking()
        debugController?.dismissBoundaryDebug()
        if (autoTranslateEngine.isAutoTranslating) {
            // 外部入口改语言后，当前页必须按新语向重翻；状态机回 IDLE 并立即重新检测。
            autoTranslateEngine.lastTranslatedHash = 0L
            autoTranslateEngine.lastTranslatedTime = 0L
            lastAutoFrameSeq = -1L
            autoTranslateEngine.resetToIdle()
        }
        languageMenuController?.refresh()

        // 2) 提示/翻译器重建按语向对合并；语向对变了就一定会用最新 (src, tgt) 执行。
        val pair = config.sourceLang to config.targetLang
        if (!languageChangeGate.shouldHandle(pair, android.os.SystemClock.elapsedRealtime())) return
        if (!TranslationExecutionMode.isImage(this) && shouldRebuildTranslatorForLanguagePair()) {
            initTranslator()
        }
        checkLanguageHints()
    }

    /**
     * 语言变更后是否需要重建文本翻译器：
     * - 当前没有翻译器；
     * - 新语向命中简繁替换表，而手里还是可能预建了 NLLB/LlamaCpp 委托的
     *   [ChineseConversionTranslation] —— 交给 `TranslatorFactory` 重建以统一释放驻留的本地大模型。
     */
    private fun shouldRebuildTranslatorForLanguagePair(): Boolean {
        if (translatorText == null) return true
        if (translatorText !is ChineseConversionTranslation) return false
        return ScriptVariant.directionOf(config.sourceLang, config.targetLang) != null &&
            CcPack.enabled(prefs.getSharedPreferences()) &&
            CcPack.isAvailable(this)
    }

    /**
     * 语言/模型可用性提示（系统 Toast）
     * 触发点：onCreate、toggleModelSimple、SharedPreferences listener
     *
     * 场景：
     * 1. 漫画翻译运行中 + 非日文 → 提示
     * 2. 韩文 + PP引擎 + KO未下载 → 提示下载
     * 3. 俄文 + 非PP引擎 → 提示切换到PP
     * 4. 俄文 + PP引擎 + RU未下载 → 提示下载
     */
    private fun checkLanguageHints() {
        if (TranslationExecutionMode.isImage(this)) {
            val src = prefs.getString("Source_Language", "ja")
            val supported = ImageTranslatorFactory.supportedSourceLangs(this)
            if (supported.isNotEmpty() && src !in supported) {
                showSystemToast(getString(R.string.image_language_unsupported, src))
            }
            return
        }
        val isPPv5 = config.ocrEngine == OcrEngine.PPOcrV5 || config.detEngine == DetEngine.PP_OCR_V5
        val isMangaOcr = config.ocrEngine == OcrEngine.MangaOcr
        val src = config.sourceLang

        // 俄文：仅 PP-OCRv5 支持（v6 / ML Kit / manga-ocr 均不支持西里尔文）
        if (src == "ru" && !isPPv5) {
            showSystemToast(getString(R.string.ru_need_ppocrv5_engine))
            return
        }
        // PP-OCRv5：检查 KO/RU 等需要下载独立模型的语言
        if (isPPv5) {
            val (_, hint) = PPOcrV5Engine.resolveRecLang(this, src)
            if (hint != null) {
                showSystemToast(hint)
                return
            }
        }
        // PP-OCRv6：多语言模型内置，无需额外下载检查

        // manga-ocr 模型 + 非日文 → 提示
        if (isMangaOcr && src != "ja") {
            showSystemToast(getString(R.string.manga_ocr_non_ja_hint))
        }
    }

    private fun showSystemToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /**
     * 切换模型组合（循环遍历 engineCombos，跳过不可用的）
     */
    private fun toggleModelSimple(
        @Suppress("UNUSED_PARAMETER") dialog: AlertDialog,
        listView: android.widget.ListView,
        actions: List<MangaMenuAction>,
    ) {
        if (TranslationExecutionMode.isImage(this)) {
            showToast(getString(R.string.image_mode_ocr_engine_disabled), true)
            return
        }
        val cur = currentCombo()
        val curIdx = engineCombos.indexOf(cur).coerceAtLeast(0)

        // 找下一个可用组合（向前循环，最多绕过一圈）
        var nextIdx = curIdx
        var next: ComboDef
        do {
            nextIdx = (nextIdx + 1) % engineCombos.size
            next = engineCombos[nextIdx]
        } while (!isComboAvailable(next) && nextIdx != curIdx)

        // 释放所有旧引擎
        engineManager.releaseMangaOcr()
        engineManager.releasePPOcrV5()
        engineManager.releasePPOcrV6()
        engineManager.releaseRTDetrV2()

        applyCombo(next)

        // 更新菜单标签
        val adapter = listView.adapter as com.moe.starflow.translate.widget.MenuDialogAdapter
        adapter.updateLabel(
            actions.indexOf(MangaMenuAction.MODEL),
            "${getString(R.string.manga_model_toggle)}：${comboLabel(next)}",
        )
    }

    /**
     * 「字体大小」菜单弹窗。
     *
     * 读写一律走 [MangaFontSize]（个性化设置页 / 阅读器翻译面板也用它）——
     * 三个入口共用同一对 prefs，任何一处改完另两处立刻一致。
     */
    private fun showFontSizeDialog() {
        // 三处共用的弹窗实现（设置页 / 悬浮窗 / 阅读器面板）；悬浮窗是 overlay 窗口，需设类型。
        // ⚠️ 深浅来源因入口而异：**设置页与悬浮窗走全局主题**（[ThemeManager.isNight]），
        // **阅读器面板走它自己的内置主题**（darkPanel，随阅读背景）—— 不要混用。
        val dark = ThemeManager.isNight(this)
        val dialog = MangaFontSizeDialog.create(ThemeManager.dialogContext(this), dark = dark) {
            // 弹窗里改完要立刻反映到下一次渲染：config 是启动时读一次的快照
            config = config.copy(
                fontSize = MangaFontSize.size(this),
                autoFontSize = MangaFontSize.isAuto(this),
                fontScale = MangaFontSize.scale(this)
            )
        }
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
    }

    // ---------- Auto-translate — 智能状态机 ----------

    private fun toggleAutoTranslate() {
        if (autoTranslateEngine.isAutoTranslating) {
            stopAutoTranslate()
        } else {
            startAutoTranslate()
        }
    }

    private fun isEngineDebugMode(): Boolean =
        !TranslationExecutionMode.isImage(this) &&
            prefs.getBoolean(MangaPageDebugRunner.key(config.detEngine), false)

    private fun startAutoTranslate() {
        if (isEngineDebugMode()) {
            showToast(getString(R.string.manga_debug_requires_off), true)
            return
        }
        if (TranslationExecutionMode.isOcrOnly(this)) {
            showToast(getString(R.string.execution_ocr_only_auto_disabled), true)
            return
        }
        if (TranslationExecutionMode.isImage(this) && translatorPic == null) {
            showToast(getString(R.string.image_translate_api_not_configured), true)
            return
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
            ScreenCapturePermissionActivity.start(this, "manga")
            return
        }
        pendingAutoStart = false
        capturePipeline?.resetEmptyCount()
        lastAutoFrameSeq = -1L
        accessibilityBackoffMs = 0L
        if (isMediaProjection) {
            (screenshotProvider as MediaProjectionProvider).setOnFrameAvailableListener {
                autoTranslateEngine.onFrameActivity()
            }
            ScreenshotManager.setEventTriggerActive(false)
        } else {
            ScreenshotManager.setEventTriggerActive(true)
        }
        // 状态初始化/首检调度/region 缓存清空/toast 由状态机处理
        autoTranslateEngine.start()
    }

    private fun stopAutoTranslate() {
        capturePipeline?.resetEmptyCount()
        lastAutoFrameSeq = -1L
        accessibilityBackoffMs = 0L
        (screenshotProvider as? MediaProjectionProvider)?.setOnFrameAvailableListener(null)
        ScreenshotManager.setEventTriggerActive(false)
        autoTranslateEngine.stop()
        // 自动翻译中强制关闭：若有翻译在途，同样丢弃部分结果不保存
        if (isProcessing) {
            cancelInFlightTranslation(showMessage = false)
        }
    }


    // ---------- Crop selection ----------

    private fun startCropSelection() {
        if (isCropActive) {
            showToast(getString(R.string.manga_crop_active), true)
            return
        }
        selectionDisplayGeometry = com.moe.starflow.utils.DisplaySize.geometry(this)

        // 暂停自动翻译
        if (autoTranslateEngine.isAutoTranslating) {
            wasAutoTranslatingBeforeCrop = true
            stopAutoTranslate()
            LogCollector.d(TAG, "框选模式：暂停自动翻译")
        }

        val screenSize = getScreenSize()
        // ⚠️ 原先判据是 `resources.configuration.orientation == 1` —— 该值在该机横屏下**恒为 1**
        // （进程 configuration 被冻结在初始方向），于是条件退化成 `cropRect != null`，
        // 横屏照样复用竖屏的旧框。改为几何比对：几何不同就不套旧框、重新居中。
        if (cropRect != null && !cropGeometryChanged()) {
            cropView.setRect(cropRect!!)
        } else {
            // 等布局完成后用 view 自身尺寸计算居中框选区域
            cropView.setRectCentered(0.8f, 0.6f)
        }

        cropView.onConfirmCrop = { confirmCrop() }
        // 每次显示时重置 overlay 几何。
        // ⚠️ MATCH_PARENT 而不是像素值：Service 的 Display 取值会被冻结在进程初始化方向，
        // 照它定尺寸会让框选窗口与真实显示不一致 —— CropView 用自己的 width/height 算居中框，
        // 横屏下就叠出竖屏形状的框。MATCH_PARENT 由 WMS 按**当前**显示几何解析。
        cropViewParams?.apply {
            com.moe.starflow.translate.screenshot.OverlayWindow.applyFullDisplayCutout(this)
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            x = 0
            y = 0
        }
        FloatingWindowOps.removeViewSafely(windowManager, cropView)
        windowManager.addView(cropView, cropViewParams)
        LogCollector.d(
            TAG,
            "setCropView: cropRect=${cropRect?.toString() ?: "null"} " +
                "cfgOrientation=${resources.configuration.orientation} " +
                "getScreenSize=${screenSize.width}x${screenSize.height} " +
                "可靠=${com.moe.starflow.utils.DisplaySize.isReliable}"
        )
        isCropActive = true

        bringFloatingBallToFront()
    }

    /**
     * 屏幕几何是否与「框选时」不同 —— 比的是**截图帧的实测尺寸**。
     *
     * ⚠️ 判据**不能用** `resources.configuration.orientation` —— 该值在 Service 进程里可能被
     * 冻结在初始化方向（横屏实测恒为 1），拿它比会恒为「未变化」。
     * ⚠️ 也不能用 `getScreenSize()`：它依赖 `CropView.onSizeChanged` 上报，框选确认后
     * CropView 已移除 → 该值冻结在框选那一刻，比对恒为「未变化」（与旧判据同样的失效模式）。
     */
    private fun cropGeometryChanged(): Boolean {
        cropDisplayGeometry?.let { return it != com.moe.starflow.utils.DisplaySize.geometry(this) }
        val saved = cropRectFrameSize ?: return false
        // ⚠️ 基准与比较**必须同源**：都是 `getScreenSize()`。
        // 曾用「框选时记 cropView 尺寸、之后比截图帧尺寸」——那两个不是同一个量
        // （窗口避开手势条时 1080x2400，而 DisplaySize 会与 Display 读数取大补回屏幕），
        // 于是**每次框选都被判「几何变化」**（实测稳态复现，不是偶发）。
        val now = getScreenSize()
        return now.width != saved.width || now.height != saved.height
    }

    /**
     * 屏幕变化 → 旧框选坐标失效。
     *
     * 与游戏模式口径一致：**清空框选回退全屏**（而不是弹框选界面）—— 因为
     * [triggerTranslation] 是自动翻译循环每帧都会过的路径，在那儿弹界面会让自动翻译彻底停摆。
     * 用户想重新框选再点一次即可。**横→竖、竖→横两个方向都会走到这里。**
     *
     * 幂等：没有框选时什么也不做。`onConfigurationChanged`（显示变化的直接证据）与
     * 截图帧尺寸比对共用本入口。
     */
    private fun clearCropForScreenChange(): Boolean {
        // ⚠️ 框选界面**开着**时转屏：必须退出框选并重置。
        // 否则界面还开着、用户点确认 → confirmCrop() 拿**旧几何**的 mRect 存为新框 →
        // 之后按旧坐标裁，位置必错。此处直接撤掉界面、恢复悬浮球。
        if (isCropActive) {
            LogCollector.d(TAG, "框选界面开着时屏幕变化 → 退出框选并重置")
            try {
                FloatingWindowOps.removeViewSafely(windowManager, cropView)
            } catch (e: Exception) {
                LogCollector.e(TAG, "移除框选界面失败", e)
            }
            isCropActive = false
            bringFloatingBallToFront()
        }
        val hadCrop = cropRect != null
        if (hadCrop) {
            LogCollector.d(TAG, "屏幕变化：清除旧框选，回退全屏翻译")
            cropRect = null
            cropRectFrameSize = null
        }
        // ⚠️ 无论有没有框选，屏幕方向变化都要**停止自动翻译** ——
        // 自动翻译是围绕框选区域做定时的像素/OCR 循环，几何一变它的坐标系就不可信了。
        val wasAuto = autoTranslateEngine.isAutoTranslating
        if (wasAuto) stopAutoTranslate()
        if (!hadCrop && !wasAuto) return false
        statusOverlay.showSticky(
            getString(
                if (wasAuto) R.string.manga_crop_cleared_orientation_auto
                else R.string.manga_crop_cleared_orientation
            ))
        // 返回「框是否被清掉」：调用方据此决定是否作废本帧
        return hadCrop
    }

    /**
     * 截图帧几何与「框选时」不一致 → 清框选回退全屏。
     *
     * @return true 表示已判定失效并处理
     */
    private fun ensureCropStillValid(): Boolean {
        if (cropRect == null || !cropGeometryChanged()) return false
        return clearCropForScreenChange()
    }

    /**
     * ⚠️ 漫画此前**完全没有**这个回调 —— 而它是「显示变了」的**直接证据**。
     * 这里直接清框，不经过几何查询：几何查询（`getScreenSize` → `CropView.onSizeChanged`
     * 上报）在框选确认、CropView 已移除之后是**冻结**的，问它必然答「没变」。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        displayMonitor?.check()
        // ⚠️ 上报当前朝向：转屏后这是进程里**唯一新鲜**的方向信号。
        // 不报的话 DisplaySize 会拿「框选窗已移除→窗口读数陈旧」+「Display 冻结」两个
        // 都指向旧方向的来源去建帧 → 设备已横屏而帧仍是竖屏 → OCR 跑在转了 90° 的图上。
        val nowLandscape =
            newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        // ⚠️ **先读旧朝向，再上报新朝向**。反过来的话下面那个比较会拿刚写进去的值跟自己比，
        // 条件恒为假 → `clearCropForScreenChange()` 一次都不执行 → 整个「回退全屏 + 提示」
        // 链路被静默关掉（实测踩过：两模式的回退与提示完全失效）。
        val knownBefore = com.moe.starflow.utils.DisplaySize.currentOrientation()
        com.moe.starflow.utils.DisplaySize.reportOrientation(nowLandscape)
        // ⚠️ 只在本回调**朝向真的翻转**时清框。`onConfigurationChanged` 对**任何**配置变更
        // 都会触发（改字号 / 语言 / 密度 / uiMode…），那些不涉及坐标，无条件清框会把用户
        // 刚框好、正在自动翻译的会话平白毁掉。
        //
        // 比较基准是「上报**之前**的已知朝向」（= 我们正在用的几何）：
        // `knownBefore == null` 说明还没有任何几何信息，此时**照清不误** ——
        // 宁可多清一次（用户重框一次），也不要漏掉转屏导致按旧坐标出结果。
        if (knownBefore == null || knownBefore != nowLandscape) clearCropForScreenChange()
    }

    private fun confirmCrop() {
        val physical = com.moe.starflow.utils.DisplaySize.geometry(this)
        val origin = IntArray(2)
        cropView.getLocationOnScreen(origin)
        if (physical != selectionDisplayGeometry || origin[0] != 0 || origin[1] != 0 ||
            cropView.width != physical.width || cropView.height != physical.height) {
            LogCollector.w(
                TAG,
                "confirmCrop rejected: selection=$selectionDisplayGeometry physical=$physical " +
                    "cropView=${cropView.width}x${cropView.height}@(${origin[0]},${origin[1]})"
            )
            invalidateDisplayGeometry()
            return
        }
        cropRect = RectF(cropView.mRect)
        cropDisplayGeometry = physical
        // ⚠️ 记的必须是 `getScreenSize()`（= DisplaySize.size()），**不能**用 cropView 尺寸 ——
        // 二者不是同一个量（窗口避开手势条 1080x2400，DisplaySize 补回屏幕 1080x2400+），
        // 拿窗口值当基准会让之后每次比对都不等 → 每次框选都被判「几何变化」。见 cropGeometryChanged。
        cropRectFrameSize = getScreenSize()
        isCropActive = false

        try {
            FloatingWindowOps.removeViewSafely(windowManager, cropView)
        } catch (e: Exception) {
            LogCollector.e(TAG, "Error removing crop view", e)
        }

        bringFloatingBallToFront()

        // 日志写清「什么朝向、框多大、屏幕多大」—— 排查横竖屏问题全看这一行
        val r = cropRect!!
        LogCollector.d(
            TAG,
            "翻译区域已设置: ${com.moe.starflow.utils.DisplaySize.describeCurrent(this)} " +
                "框=[${r.left.toInt()},${r.top.toInt()}][${r.right.toInt()},${r.bottom.toInt()}] " +
                "框尺寸=${com.moe.starflow.utils.DisplaySize.describe(r.width().toInt(), r.height().toInt())} " +
                "框选窗=${cropView.width}x${cropView.height}"
        )
        showToast(getString(R.string.manga_crop_confirm), true)

        // 恢复自动翻译
        if (wasAutoTranslatingBeforeCrop) {
            wasAutoTranslatingBeforeCrop = false
            startAutoTranslate()
            LogCollector.d(TAG, "框选完成：恢复自动翻译")
        }
    }

    // ---------- Click handler ----------

    private fun executeAction(action: Constants.BallAction) {
        when (action) {
            Constants.BallAction.TRANSLATE -> doTranslate()
            Constants.BallAction.MENU -> showMenu()
            Constants.BallAction.AUTO_TRANSLATE -> toggleAutoTranslate()
            Constants.BallAction.CLOSE_FLOATING -> stop(this)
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
        // 自动翻译中点击 → 手动翻译，暂停自动检测
        if (autoTranslateEngine.isAutoTranslating) {
            autoTranslateEngine.isManualTranslating = true
        }
        triggerTranslation()
    }

    private fun triggerTranslation() {
        LogCollector.d(TAG, "========== triggerTranslation START ==========")
        if (isProcessing) {
            LogCollector.d(TAG, "triggerTranslation: already processing, skipping")
            if (autoTranslateEngine.isAutoTranslating) {
                // 自动翻译中：只提示（取消翻译请双击悬浮球关闭自动翻译）
                showToast(getString(R.string.is_translating_auto), true)
            } else if (partialRenderShown) {
                // 手动翻译中且已有部分结果上屏（分批渲染首批 / 本地流式出字）→ 确认后停止，避免误丢已出结果
                showStopTranslationDialog()
            } else {
                // 手动翻译中且尚无任何结果上屏 → 直接终止 + 提示，不弹确认
                stopTranslationNow()
            }
            return
        }
        if (isCropActive) {
            LogCollector.d(TAG, "triggerTranslation: crop is active, skipping")
            return
        }
        // 屏幕几何变化 → 清框选回退全屏 + 停自动翻译（与游戏模式口径一致）。
        // 放在这里是因为 triggerTranslation 是自动翻译循环每帧都会过的路径，覆盖最全。
        if (ensureCropStillValid()) return

        // 只在 AccessibilityService 模式下检查无障碍服务
        val isMediaProjection = screenshotProvider is MediaProjectionProvider
        if (!isMediaProjection) {
            val service = AccessibilityServiceManager.getService()
            LogCollector.d(TAG, "triggerTranslation: accessibilityService=$service")
            if (service == null) {
                showToast(getString(R.string.accessibility_recycle), true)
                return
            }
        } else {
            LogCollector.d(TAG, "triggerTranslation: MediaProjection mode, skipping accessibility check")
        }

        // 只重新加载视觉配置（文字方向、字体等），不重新初始化翻译API
        config = loadConfig()

        isProcessing = true
        translationCancelled = false  // 每次翻译开始重置取消标志
        partialRenderShown = false    // 每次翻译开始重置部分结果标志

        // 先关闭所有overlay再截图，避免截到进度条/翻译结果
        val hadOverlay = isAnyResultShowing() || statusOverlay.currentScreenBounds() != null
        dismissResultOverlay()
        dismissProgressOverlay()

        // 仅当确实关闭了可见浮层时等待一个 VSYNC 周期让画面刷新干净，否则立即截图
        val requestGeneration = translationGeneration.get()
        lifecycleScope.launch {
            if (hadOverlay) {
                kotlinx.coroutines.delay(50)
                if (translationCancelled || requestGeneration != translationGeneration.get()) {
                    if (requestGeneration == translationGeneration.get()) isProcessing = false
                    return@launch
                }
            }
            LogCollector.d(TAG, "triggerTranslation: translatorText=${translatorText?.effectiveEngineName}")
            LogCollector.d(TAG, "triggerTranslation: cropRect=$cropRect")
            if (cropRect != null) {
                LogCollector.d(TAG, "triggerTranslation: taking cropped screenshot")
            } else {
                LogCollector.d(TAG, "triggerTranslation: taking full screenshot")
            }
            val screenshotStarted = takeScreenshotWithProvider(cropRect, cropView.absolutePointOffset)
            if (!screenshotStarted) {
                LogCollector.w(TAG, "Screenshot not started (permission needed?), resetting isProcessing")
                isProcessing = false
            }
            LogCollector.d(TAG, "========== triggerTranslation END ==========")
        }
    }

    /**
     * 自动翻译专用检测取帧路径：
     * - 不关闭 MOTION 阶段的进度条、不重读配置、不无条件 delay(150ms)；
     * - 录屏模式使用 `captureLatestFrame`（0ms 等待），`frameSeq` 未变时直接零拷贝跳过或推进稳定计数。
     */
    private fun triggerAutoDetectCapture() {
        if (!autoTranslateEngine.isAutoTranslating || isProcessing || isCropActive) return
        if (isAnyResultShowing() || isMenuShowing) return
        if (ensureCropStillValid()) return

        val provider = screenshotProvider ?: return
        if (provider !is MediaProjectionProvider) {
            if (AccessibilityServiceManager.getService() == null) {
                showToast(getString(R.string.accessibility_recycle), true)
                stopAutoTranslate()
                return
            }
            isProcessing = true
            translationCancelled = false
            partialRenderShown = false
            val screenshotStarted = takeScreenshotWithProvider(cropRect, cropView.absolutePointOffset)
            if (!screenshotStarted) {
                isProcessing = false
            }
            return
        }

        if (!provider.ensureInitialized()) {
            LogCollector.w(TAG, "triggerAutoDetectCapture: MediaProjection not ready, stopping auto-translate")
            showToast(getString(R.string.toast_capture_disconnected), true)
            stopAutoTranslate()
            return
        }

        isProcessing = true
        translationCancelled = false
        partialRenderShown = false
        val requestedCrop = cropRect?.let { RectF(it) }
        val requestedOffset = Point(cropView.absolutePointOffset)
        val requestedDisplay = com.moe.starflow.utils.DisplaySize.geometry(this)
        val requestId = ScreenshotManager.newRequestId().also { activeCaptureRequest = it }
        scheduleCaptureTimeout(requestId)
        val knownSeq = if (autoTranslateEngine.canSkipUnchangedFrame()) lastAutoFrameSeq else -1L

        activeCaptureJob = lifecycleScope.launch {
            try {
                val poll = kotlinx.coroutines.withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
                    provider.captureLatestFrame(knownFrameSeq = knownSeq)
                } ?: Shooter.FramePollResult.Unavailable
                when (poll) {
                    is Shooter.FramePollResult.Unchanged -> {
                        if (requestId != activeCaptureRequest) return@launch
                        clearCaptureTimeout()
                        if (!autoTranslateEngine.isAutoTranslating) {
                            isProcessing = false
                            return@launch
                        }
                        if (checkAutoTranslateTimeout()) {
                            isProcessing = false
                            return@launch
                        }
                        isProcessing = false
                        autoTranslateEngine.onUnchangedFrameSkipped()
                    }
                    is Shooter.FramePollResult.Frame -> {
                        if (requestId != activeCaptureRequest) {
                            poll.screen.bitmap.recycle()
                            return@launch
                        }
                        clearCaptureTimeout()
                        lastAutoFrameSeq = poll.frameSeq
                        val emitted = ScreenshotManager.emitScreenshot(
                            if (poll.screen.display == requestedDisplay) {
                                ScreenshotManager.createData(poll.screen, requestedCrop, requestedOffset, requestId)
                            } else {
                                ScreenshotData(poll.screen.bitmap, null, requestId = requestId)
                            }
                        )
                        if (!emitted) {
                            isProcessing = false
                            if (autoTranslateEngine.isAutoTranslating) {
                                autoTranslateEngine.scheduleNextDetection(MangaAutoTranslateEngine.MOTION_INTERVAL_MEDIA_PROJECTION_MS)
                            }
                        }
                    }
                    Shooter.FramePollResult.Unavailable -> {
                        if (requestId != activeCaptureRequest) return@launch
                        clearCaptureTimeout()
                        isProcessing = false
                        if (!provider.ensureInitialized()) {
                            showToast(getString(R.string.toast_capture_disconnected), true)
                            stopAutoTranslate()
                        } else if (autoTranslateEngine.isAutoTranslating) {
                            autoTranslateEngine.scheduleNextDetection(MangaAutoTranslateEngine.DETECT_INTERVAL_MS)
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (requestId != activeCaptureRequest) return@launch
                clearCaptureTimeout()
                LogCollector.e(TAG, "Auto-detect capture exception", e)
                isProcessing = false
                if (autoTranslateEngine.isAutoTranslating) {
                    autoTranslateEngine.scheduleNextDetection(MangaAutoTranslateEngine.DETECT_INTERVAL_MS)
                }
            }
        }
    }

    /** 40s 超时省电检测：同一页面超过 40s 未变化自动停止并弹窗提示。返回 true 表示已超时停止。 */
    private fun checkAutoTranslateTimeout(): Boolean {
        if (autoTranslateEngine.lastTranslatedTime > 0 &&
            System.currentTimeMillis() - autoTranslateEngine.lastTranslatedTime > 40_000
        ) {
            LogCollector.d(TAG, "Auto-translate: 40s 超时，页面未变化，停止自动翻译")
            stopAutoTranslate()
            val timeoutCtx = ThemeManager.dialogContext(this@MangaFloatingService)
            AlertDialog.Builder(timeoutCtx)
                .setTitle(timeoutCtx.getString(R.string.dlg_manga_auto_timeout_title))
                .setMessage(timeoutCtx.getString(R.string.dlg_manga_auto_timeout_msg))
                .setCancelable(false)
                .setPositiveButton(timeoutCtx.getString(R.string.confirm_ok), null)
                .create()
                .apply {
                    window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                    show()
                    window?.setBackgroundDrawableResource(
                        ThemeManager.dialogBackgroundRes(this@MangaFloatingService)
                    )
                }
            return true
        }
        return false
    }

    /**
     * 判断悬浮球或状态提示条是否遮挡当前待翻译区域：
     * - 全屏模式（cropRect == null）保守视为必然重叠，仍隐藏重截干净图；
     * - 框选模式下精算物理矩形交集，无重叠时可直接复用检测帧，省掉一次重截与等待。
     */
    private fun doesOverlayOverlapCapture(mapping: ScreenshotMapping?): Boolean {
        if (cropRect == null || mapping == null) return true
        val targetRect = mapping.rect()
        if (::floatingBallView.isInitialized &&
            isViewAdded(floatingBallView) &&
            floatingBallView.visibility == View.VISIBLE &&
            floatingBallView.width > 0 &&
            floatingBallView.height > 0
        ) {
            val ballOrigin = IntArray(2)
            floatingBallView.getLocationOnScreen(ballOrigin)
            val ballRect = Rect(
                ballOrigin[0],
                ballOrigin[1],
                ballOrigin[0] + floatingBallView.width,
                ballOrigin[1] + floatingBallView.height
            )
            if (Rect.intersects(ballRect, targetRect)) return true
        }
        val statusRect = statusOverlay.currentScreenBounds()
        if (statusRect != null && Rect.intersects(statusRect, targetRect)) return true
        return false
    }

    // 使用 ScreenshotProvider 截图
    // @return true 截图已启动，false 截图未启动（需要权限等）
    private fun takeScreenshotWithProvider(cropRect: RectF?, offset: Point): Boolean {
        val provider = screenshotProvider ?: return false
        val requestedCrop = cropRect?.let { RectF(it) }
        val requestedOffset = Point(offset)
        val requestedDisplay = com.moe.starflow.utils.DisplaySize.geometry(this)
        val requestId = ScreenshotManager.newRequestId().also { activeCaptureRequest = it }
        scheduleCaptureTimeout(requestId)
        LogCollector.d(TAG, "takeScreenshotWithProvider: provider=${provider.javaClass.simpleName}, cropRect=$cropRect")

        var ballWasShowing = false

        if (provider is MediaProjectionProvider) {
            // MediaProjection 模式：需要已初始化（权限在服务启动时请求）
            if (!provider.ensureInitialized()) {
                clearCaptureTimeout()
                LogCollector.w(TAG, "MediaProjection not initialized, permission not granted yet")
                showToast(getString(R.string.toast_screen_capture_permission), true)
                return false
            }
            // 手动模式：截图前隐藏悬浮球，避免遮挡页面内容影响 pHash
            // 自动模式：不隐藏（由 collector 中 STABLE 后的重截图逻辑获取干净截图）
            if (!autoTranslateEngine.isAutoTranslating) {
                ballWasShowing = ::floatingBallView.isInitialized &&
                    isViewAdded(floatingBallView) &&
                    floatingBallView.visibility == View.VISIBLE
            }
            // 异步截图：先获取全屏，再由服务层裁剪（保留全屏 bitmap 供缓存使用）
            activeCaptureJob = lifecycleScope.launch {
                if (!autoTranslateEngine.isAutoTranslating && ballWasShowing) {
                    ballHiddenForManualCapture = true
                    floatingBallView.visibility = View.GONE
                    LogCollector.d(TAG, "takeScreenshotWithProvider: 手动模式隐藏悬浮球")
                    // 等至少一个 VSYNC 周期，确保 VD 产出无球的新帧
                    delay(50)
                }
                LogCollector.d(TAG, "Taking MediaProjection screenshot")
                try {
                    val frame = provider.captureFrame()
                    if (requestId != activeCaptureRequest) {
                        frame?.bitmap?.recycle()
                        return@launch
                    }
                    clearCaptureTimeout()
                    if (frame != null) {
                        val emitted = ScreenshotManager.emitScreenshot(if (frame.display == requestedDisplay) {
                            ScreenshotManager.createData(frame, requestedCrop, requestedOffset, requestId)
                        } else ScreenshotData(frame.bitmap, null, requestId = requestId))
                        if (!emitted && !processingFrameActive) {
                            isProcessing = false
                        }
                    } else {
                        LogCollector.w(TAG, "Screenshot returned null")
                        isProcessing = false
                        if (autoTranslateEngine.isAutoTranslating) {
                            stopAutoTranslate()
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (requestId != activeCaptureRequest) return@launch
                    clearCaptureTimeout()
                    LogCollector.e(TAG, "Screenshot exception", e)
                    isProcessing = false
                    if (autoTranslateEngine.isAutoTranslating) {
                        stopAutoTranslate()
                    }
                } finally {
                    if (ballWasShowing) {
                        ballHiddenForManualCapture = false
                        if (::floatingBallView.isInitialized && isViewAdded(floatingBallView)) {
                            floatingBallView.visibility = View.VISIBLE
                        }
                        LogCollector.d(TAG, "takeScreenshotWithProvider: 恢复悬浮球")
                    }
                }
            }
            return true
        } else {
            // AccessibilityService 模式：手动模式截图前隐藏悬浮球
            // 自动模式：不隐藏（由 collector 中 STABLE 后的重截图逻辑获取干净截图）
            if (!autoTranslateEngine.isAutoTranslating) {
                ballWasShowing = ::floatingBallView.isInitialized &&
                    isViewAdded(floatingBallView) &&
                    floatingBallView.visibility == View.VISIBLE
                if (ballWasShowing) {
                    floatingBallView.visibility = View.GONE
                }
            }
            lifecycleScope.launch {
                if (ballWasShowing) delay(50)
                LogCollector.d(TAG, "Taking AccessibilityService screenshot")
                try {
                    if (requestId != activeCaptureRequest) return@launch
                    if (translationCancelled || requestedDisplay != com.moe.starflow.utils.DisplaySize.geometry(this@MangaFloatingService)) {
                        invalidateDisplayGeometry()
                        return@launch
                    }
                    provider.takeScreenshot(requestedCrop, requestedOffset, requestId)
                } finally {
                    if (ballWasShowing) {
                        floatingBallView.visibility = View.VISIBLE
                    }
                }
            }
            return true
        }
    }

    // 启动前台服务（MediaProjection 模式需要）
    private fun startForegroundForScreenshot() =
        ScreenshotForegroundNotification.start(this, SCREEN_CAPTURE_CHANNEL_ID, FOREGROUND_NOTIFICATION_ID)

    // 停止前台服务
    private fun stopForegroundForScreenshot() = ScreenshotForegroundNotification.stop(this)

    /**
     * 更新前台服务类型为 MEDIA_PROJECTION
     * 服务在 onCreate 中以默认类型启动，使用 MediaProjection 前需要更新类型
     */
    private fun updateForegroundTypeForMediaProjection() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val notification = buildNotification()
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            LogCollector.d(TAG, "Updated foreground service type to MEDIA_PROJECTION")
        }
    }

    // ---------- Screenshot collection ----------

    private fun setupScreenshotCollector() {
        LogCollector.d(TAG, "setupScreenshotCollector: starting collector coroutine")
        ScreenshotManager.setEventMode(AccessibilityEventHandler.Mode.MANGA)
        lifecycleScope.launch {
            LogCollector.d(TAG, "Screenshot collector: coroutine started, waiting for screenshots...")
            ScreenshotManager.screenshotFlow.collect { data ->
                if (!data.belongsToRequest(activeCaptureRequest)) {
                    data.recycle()
                    return@collect
                }
                clearCaptureTimeout()
                accessibilityBackoffMs = 0L
                if (!data.isCurrent(com.moe.starflow.utils.DisplaySize.geometry(this@MangaFloatingService))) {
                    data.recycle()
                    invalidateDisplayGeometry()
                    isProcessing = false
                    return@collect
                }
                processingMapping = data.mapping
                // ocrBitmap: 用于 OCR 和翻译流程的 bitmap（裁剪后或全屏）
                val ocrBitmap = data.croppedBitmap ?: data.fullBitmap
                LogCollector.d(
                    TAG,
                    "Screenshot collector: RECEIVED! " +
                        "帧=${com.moe.starflow.utils.DisplaySize.describe(data.fullBitmap.width, data.fullBitmap.height)} " +
                        "裁剪后=${com.moe.starflow.utils.DisplaySize.describe(ocrBitmap.width, ocrBitmap.height)} " +
                        "当前屏幕=${com.moe.starflow.utils.DisplaySize.describeCurrent(this@MangaFloatingService)} " +
                        "框选=${cropRect?.let { "[${it.left.toInt()},${it.top.toInt()}][${it.right.toInt()},${it.bottom.toInt()}]" } ?: "无(全屏)"}"
                )

                // ⚠️ 判定要在拿到**新鲜帧**时做：帧尺寸与框选窗口同几何，是唯一不受
                // 「CropView 已移除 → 几何查询冻结」影响的变化证据（见 ensureCropStillValid）。
                if (cropRect != null && cropGeometryChanged()) {
                    // ⚠️ 本帧是**用旧框裁出来的**（截图请求发出时框还没失效），继续翻会按旧坐标出结果
                    LogCollector.d(TAG, "Screenshot collector: 截图帧几何变化，清框选并作废本帧")
                    clearCropForScreenChange()
                    data.recycle()
                    isProcessing = false
                    return@collect
                }

                try {
                    // 无障碍重截图拦截：干净截图到达后立即恢复悬浮球并用保存的检测 hash 处理
                    if (pendingCleanScreenshot) {
                        pendingCleanScreenshot = false
                        restoreBallAfterCleanCapture()
                        val detectionPHash = pendingDetectionPHash
                        pendingDetectionPHash = 0L
                        pendingDetectionExtHashes = null
                        pendingFullBitmap = data.fullBitmap
                        val cleanExtHashes = withContext(Dispatchers.Default) {
                            PerceptualHash.computeExtended(data.fullBitmap, centerCrop = true)
                        }
                        showProgressOverlay(getString(R.string.manga_translating))
                        processMangaScreenshot(ocrBitmap, detectionPHash, cleanExtHashes)
                        return@collect
                    }

                    // 自动翻译模式：pHash 门控（手动翻译时跳过）
                    if (autoTranslateEngine.isAutoTranslating && !autoTranslateEngine.isManualTranslating) {
                        // 40s 超时省电检测：同一页面超过 40s 未变化，自动停止翻译
                        if (checkAutoTranslateTimeout()) {
                            ocrBitmap.recycle()
                            pendingFullBitmap?.recycle()
                            pendingFullBitmap = null
                            if (data.croppedBitmap != null) data.fullBitmap.recycle()
                            isProcessing = false
                            return@collect
                        }
                        // 在后台线程用全屏截图计算 64-bit pHash；256-bit 扩展哈希延迟到确认翻译后再算
                        val pHash = withContext(Dispatchers.Default) {
                            PerceptualHash.compute(data.fullBitmap, centerCrop = true)
                        }
                        // 保存全屏 bitmap 引用用于缓存（不要在翻译前释放）
                        pendingFullBitmap = data.fullBitmap
                        val shouldTranslate = autoTranslateEngine.processAutoDetectPHash(pHash)
                        if (!shouldTranslate) {
                            ocrBitmap.recycle()
                            pendingFullBitmap = null
                            if (data.croppedBitmap != null) data.fullBitmap.recycle()
                            isProcessing = false
                            // 不关闭进度条，保持"自动检测中"显示
                            return@collect
                        }
                        // pHash 通过门控 → 若框选区域未被悬浮球/状态条遮挡，直接复用当前帧，免重截
                        if (!doesOverlayOverlapCapture(data.mapping)) {
                            LogCollector.d(TAG, "Auto STABLE: 框选区域无遮挡，直接复用当前帧跳过重截")
                            val extHashes = withContext(Dispatchers.Default) {
                                PerceptualHash.computeExtended(data.fullBitmap, centerCrop = true)
                            }
                            showProgressOverlay(getString(R.string.manga_translating))
                            processMangaScreenshot(ocrBitmap, pHash, extHashes)
                        } else if (screenshotProvider is MediaProjectionProvider) {
                            val mpProvider = screenshotProvider as MediaProjectionProvider
                            val offset = cropView.absolutePointOffset

                            dismissProgressOverlay()
                            val ballWasShowing = ::floatingBallView.isInitialized &&
                                isViewAdded(floatingBallView) &&
                                floatingBallView.visibility == View.VISIBLE
                            if (ballWasShowing) {
                                floatingBallView.visibility = View.GONE
                                LogCollector.d(TAG, "Auto STABLE: 隐藏悬浮球准备重截干净图")
                            }

                            // 必须用 try/finally 保证悬浮球一定恢复；先等 ~1.5 个 VSYNC 让 View.GONE 提交给 WMS，
                            // 再等待新帧到达，避免在状态条刚消失、悬浮球尚未提交的半成品帧处提前唤醒
                            val cleanRequest = data.requestId
                            val cleanFrame = try {
                                if (ballWasShowing) delay(24)
                                mpProvider.captureFreshFrame(timeoutMs = 120L, requireNewFrame = true, allowFallback = false)
                            } finally {
                                if (ballWasShowing) floatingBallView.visibility = View.VISIBLE
                            }
                            val cleanFull = cleanFrame?.bitmap
                            if (cleanRequest != activeCaptureRequest || translationCancelled) {
                                cleanFull?.recycle()
                                data.recycle()
                                if (activeCaptureRequest == -1L || cleanRequest == activeCaptureRequest) {
                                    isProcessing = false
                                }
                                return@collect
                            }

                            if (cleanFull != null) {
                                lastAutoFrameSeq = mpProvider.frameSeq
                                showProgressOverlay(getString(R.string.manga_translating))
                                ocrBitmap.recycle()
                                if (data.croppedBitmap != null) data.fullBitmap.recycle()
                                val cleanData = ScreenshotManager.createData(cleanFrame, cropRect?.let { RectF(it) }, Point(offset))
                                if (!cleanData.isCurrent(com.moe.starflow.utils.DisplaySize.geometry(this@MangaFloatingService))) {
                                    cleanData.recycle()
                                    invalidateDisplayGeometry()
                                    isProcessing = false
                                    return@collect
                                }
                                processingMapping = cleanData.mapping
                                pendingFullBitmap = cleanFull
                                val cleanOcr = cleanData.croppedBitmap ?: cleanFull
                                val cleanExtHashes = withContext(Dispatchers.Default) {
                                    PerceptualHash.computeExtended(cleanFull, centerCrop = true)
                                }
                                processMangaScreenshot(cleanOcr, pHash, cleanExtHashes)
                            } else {
                                LogCollector.w(TAG, "Auto STABLE: 干净截图返回 null，降级到检测截图")
                                val extHashes = withContext(Dispatchers.Default) {
                                    PerceptualHash.computeExtended(data.fullBitmap, centerCrop = true)
                                }
                                showProgressOverlay(getString(R.string.manga_translating))
                                processMangaScreenshot(ocrBitmap, pHash, extHashes)
                            }
                        } else {
                            // 无障碍异步重截：仅补齐距上次成功截图不足 350ms 的剩余冷却时间
                            val cleanRequest = ScreenshotManager.newRequestId().also { activeCaptureRequest = it }
                            val sinceLastShot = android.os.SystemClock.elapsedRealtime() - ScreenShotAccessibilityService.lastSuccessElapsedMs
                            val remainCooldown = (350L - sinceLastShot).coerceAtLeast(0L)
                            lifecycleScope.launch cleanScreenshot@ {
                                if (remainCooldown > 0L) delay(remainCooldown)
                                if (cleanRequest != activeCaptureRequest || translationCancelled) {
                                    if (activeCaptureRequest == -1L || cleanRequest == activeCaptureRequest) {
                                        isProcessing = false
                                    }
                                    return@cleanScreenshot
                                }
                                dismissProgressOverlay()  // 关掉 MOTION 阶段的"检测中..."，避免被截入
                                val ballWasShowing = ::floatingBallView.isInitialized &&
                                    isViewAdded(floatingBallView) &&
                                    floatingBallView.visibility == View.VISIBLE
                                if (ballWasShowing) {
                                    floatingBallView.visibility = View.GONE
                                    ballHiddenForCleanCapture = true
                                    LogCollector.d(TAG, "Auto STABLE: 无障碍隐藏悬浮球准备重截")
                                }
                                delay(50)
                                if (cleanRequest != activeCaptureRequest || translationCancelled) {
                                    restoreBallAfterCleanCapture()
                                    if (activeCaptureRequest == -1L || cleanRequest == activeCaptureRequest) {
                                        isProcessing = false
                                    }
                                    return@cleanScreenshot
                                }
                                pendingDetectionPHash = pHash
                                pendingDetectionExtHashes = null
                                pendingCleanScreenshot = true
                                scheduleCaptureTimeout(cleanRequest)
                                screenshotProvider!!.takeScreenshot(cropRect?.let { RectF(it) }, Point(cropView.absolutePointOffset), cleanRequest)
                                // 异步截图返回（collector/failure）时会立刻恢复悬浮球；此处加 250ms 兜底防永久隐藏
                                delay(250)
                                restoreBallAfterCleanCapture()
                            }
                            // 回收当前带球截图，等干净截图到达
                            ocrBitmap.recycle()
                            pendingFullBitmap?.recycle()
                            pendingFullBitmap = null
                            if (data.croppedBitmap != null) data.fullBitmap.recycle()
                        }
                    } else {
                        // 手动模式：在后台线程计算缓存 pHash 与 256-bit 扩展哈希
                        val (cachePHash, extHashes) = withContext(Dispatchers.Default) {
                            PerceptualHash.compute(data.fullBitmap, centerCrop = true) to
                                PerceptualHash.computeExtended(data.fullBitmap, centerCrop = true)
                        }
                        // 保存全屏 bitmap 引用用于缓存（不要在翻译前释放）
                        pendingFullBitmap = data.fullBitmap
                        showProgressOverlay(getString(R.string.detecting))
                        try {
                            processMangaScreenshot(ocrBitmap, cachePHash, extHashes)
                        } finally {
                            autoTranslateEngine.isManualTranslating = false  // 无论成功失败，恢复自动检测
                        }
                    }
                    LogCollector.d(TAG, "Screenshot collector: processMangaScreenshot completed normally")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw e
                    isProcessing = false
                    dismissProgressOverlay()
                    LogCollector.d(TAG, "Screenshot OCR cancelled")
                } catch (e: TranslationCancelledException) {
                    // 用户主动停止翻译：用专用异常可靠识别（不依赖 translationCancelled，
                    // 避免被下一次翻译抢先重置导致竞态误报「翻译失败」）
                    isProcessing = false
                    dismissProgressOverlay()
                    LogCollector.d(TAG, "Screenshot collector: 翻译已被用户停止")
                } catch (e: java.io.FileNotFoundException) {
                    LogCollector.e(TAG, "Screenshot collector: 模型文件缺失", e)
                    isProcessing = false
                    dismissProgressOverlay()
                    statusOverlay.showError(getString(R.string.error_rec_model_missing, e.message ?: ""))
                    ballStateManager?.setState(BallStateManager.State.Error)
                    if (autoTranslateEngine.isAutoTranslating) {
                        stopAutoTranslate()
                    }
                } catch (e: OcrMemoryException) {
                    isProcessing = false
                    dismissProgressOverlay()
                    LogCollector.e(TAG, e.diagnostic, e)
                    if (autoTranslateEngine.isAutoTranslating) stopAutoTranslate()
                    statusOverlay.showError(getString(R.string.error_ocr_memory))
                    ballStateManager?.setState(BallStateManager.State.Error)
                } catch (e: OutOfMemoryError) {
                    // Some image/RT-DETR allocations happen before the engine-specific OCR guard.
                    // Keep a Java heap allocation failure inside this translation task so the service
                    // can release its screenshot in processMangaScreenshot's finally block.
                    isProcessing = false
                    dismissProgressOverlay()
                    LogCollector.e(TAG, "Screenshot collector: image/OCR memory allocation failed", e)
                    if (autoTranslateEngine.isAutoTranslating) stopAutoTranslate()
                    statusOverlay.showError(getString(R.string.error_ocr_memory))
                    ballStateManager?.setState(BallStateManager.State.Error)
                } catch (e: Exception) {
                    isProcessing = false
                    // 先 dismiss 进度条，再显示错误（错误会保持显示直到用户点击复制）
                    dismissProgressOverlay()
                    if (translationCancelled) {
                        // 用户主动停止翻译：不按失败处理（已由 stopTranslationNow 显示"已停止翻译"）
                        LogCollector.d(TAG, "Screenshot collector: 翻译已被用户停止（${e.message}）")
                    } else {
                        LogCollector.e(TAG, "Screenshot collector: CAUGHT EXCEPTION", e)
                        statusOverlay.showError(getString(R.string.error_translate_failed, e.message ?: getString(R.string.error_unknown)))
                        ballStateManager?.setState(BallStateManager.State.Error)
                        if (autoTranslateEngine.isAutoTranslating) {
                            stopAutoTranslate()
                        }
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            LogCollector.e(TAG, "Screenshot collector: collect() returned unexpectedly", null)
        }

        // 无障碍事件辅助：滚动/内容变化时立即唤醒 IDLE 检测（事件经 EventHandler 去抖后到达）
        lifecycleScope.launch {
            ScreenshotManager.eventTriggerFlow.collect { eventType ->
                if (autoTranslateEngine.isAutoTranslating && autoTranslateEngine.detectState == DetectState.IDLE && !isProcessing) {
                    LogCollector.d(TAG, "事件触发 [$eventType]: 立即检测")
                    autoTranslateEngine.onFrameActivity()
                }
            }
        }

        // 无障碍截图失败/限流恢复：重置 isProcessing 并按退避间隔重试，避免自动翻译永久卡死
        lifecycleScope.launch {
            ScreenshotManager.failuresFor(ScreenshotTarget.MANGA).collect { failure ->
                if (failure.requestId != activeCaptureRequest) return@collect
                clearCaptureTimeout()
                pendingCleanScreenshot = false
                pendingDetectionPHash = 0L
                pendingDetectionExtHashes = null
                restoreBallAfterCleanCapture()
                isProcessing = false
                if (autoTranslateEngine.isAutoTranslating) {
                    if (autoTranslateEngine.detectState == DetectState.STABLE) {
                        autoTranslateEngine.detectState = DetectState.IDLE
                    }
                    accessibilityBackoffMs = when {
                        accessibilityBackoffMs < 500L -> 500L
                        accessibilityBackoffMs < 800L -> 800L
                        else -> 1200L
                    }
                    LogCollector.w(TAG, "无障碍截图失败(code=${failure.errorCode})，退避 ${accessibilityBackoffMs}ms 后重试")
                    autoTranslateEngine.scheduleNextDetection(accessibilityBackoffMs)
                }
            }
        }
    }

    private fun restoreBallAfterCleanCapture() {
        if (!ballHiddenForCleanCapture) return
        ballHiddenForCleanCapture = false
        if (::floatingBallView.isInitialized && isViewAdded(floatingBallView)) {
            floatingBallView.visibility = View.VISIBLE
            LogCollector.d(TAG, "Auto STABLE: 无障碍恢复悬浮球")
        }
    }

    // ---------- Manga translation pipeline ----------

    /** 截图翻译编排入口：帧代次守卫与处理窗口状态留在服务，编排归 [MangaCapturePipeline]。 */
    private suspend fun processMangaScreenshot(
        bitmap: Bitmap,
        precomputedPHash: Long? = null,
        precomputedExtHashes: LongArray? = null,
    ) {
        val pipeline = capturePipeline ?: run {
            bitmap.recycle()
            return
        }
        debugController?.dismissForNewFrame()
        val generation = translationGeneration.get()
        processingFrameActive = true
        try {
            pipeline.process(bitmap, precomputedPHash, precomputedExtHashes, generation)
        } finally {
            processingFrameActive = false
        }
    }


    // ---------- Result overlay 委托 ----------

    /**
     * 结果浮层/复制模式已迁到 [MangaOverlayWindowController]（窗口、位图与切换渲染归它）。
     * 保留本方法作为服务入口与既有反射测试的稳定调用点；控制器未初始化时仍先撤调试边界。
     */
    private fun dismissResultOverlay(invalidatePendingRenders: Boolean = true) {
        val overlay = overlayController
        if (overlay != null) {
            overlay.dismissResultOverlay(invalidatePendingRenders)
            return
        }
        debugController?.dismissBoundaryDebug()
        debugController?.dismissPanel()
    }

    private fun dismissCacheOverlay() {
        overlayController?.dismissCacheOverlay()
    }

    private fun isAnyResultShowing(): Boolean = overlayController?.isAnyShowing == true

    private fun showProgressOverlay(text: String = getString(R.string.manga_translating)) {
        LogCollector.d(TAG, "showProgressOverlay called: $text")
        statusOverlay.showImmediate(text, autoDismiss = false)
    }

    /**
     * 翻译进行中点击 overlay 时弹窗：询问是否停止。停止 → 终止翻译且不保存结果。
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
        dialog.window?.setBackgroundDrawableResource(ThemeManager.dialogBackgroundRes(dlgCtx))
    }

    private fun stopTranslationNow() = cancelInFlightTranslation()

    /**
     * 取消在途翻译并丢弃部分结果（不保存到数据库）。
     * showMessage=false 用于强制关闭自动翻译时（由「自动翻译已停止」提示代替）。
     */
    private fun cancelInFlightTranslation(showMessage: Boolean = true) {
        clearCaptureTimeout()
        activeCaptureJob?.cancel()
        activeCaptureJob = null
        debugController?.dismissBoundaryDebug()
        activeCaptureRequest = -1L
        pendingCleanScreenshot = false
        pendingDetectionPHash = 0L
        pendingDetectionExtHashes = null
        restoreBallAfterManualCapture()
        restoreBallAfterCleanCapture()
        translationCancelled = true
        translationGeneration.incrementAndGet()
        partialRenderShown = false  // 已停止：再点悬浮球不再弹确认，直接幂等终止
        // TranslationAwaiter and OcrExecution observe this request's stop flag.
        translatorPic?.cancelTranslation()
        imageBusyToken?.release()
        imageBusyToken = null
        if (!processingFrameActive) isProcessing = false
        dismissProgressOverlay()
        dismissResultOverlay()
        ballStateManager?.setState(BallStateManager.State.Idle)
        if (showMessage) statusOverlay.showImmediate(getString(R.string.translation_stopped), autoDismiss = true)
    }

    private fun restoreBallAfterManualCapture() {
        if (!ballHiddenForManualCapture) return
        ballHiddenForManualCapture = false
        if (::floatingBallView.isInitialized && isViewAdded(floatingBallView)) {
            floatingBallView.visibility = View.VISIBLE
            LogCollector.d(TAG, "恢复手动录屏隐藏的悬浮球")
        }
    }

    private fun scheduleCaptureTimeout(requestId: Long) {
        clearCaptureTimeout()
        val runnable = Runnable {
            captureTimeoutRunnable = null
            if (activeCaptureRequest != requestId || processingFrameActive) return@Runnable
            LogCollector.w(TAG, "Screenshot capture timed out (requestId=$requestId), resetting isProcessing")
            activeCaptureJob?.cancel()
            activeCaptureJob = null
            activeCaptureRequest = -1L
            pendingCleanScreenshot = false
            restoreBallAfterManualCapture()
            restoreBallAfterCleanCapture()
            isProcessing = false
            if (autoTranslateEngine.isAutoTranslating) {
                autoTranslateEngine.scheduleNextDetection(MangaAutoTranslateEngine.DETECT_INTERVAL_MS)
            }
        }
        captureTimeoutRunnable = runnable
        handler.postDelayed(runnable, CAPTURE_TIMEOUT_MS)
    }

    private fun clearCaptureTimeout() {
        captureTimeoutRunnable?.let { handler.removeCallbacks(it) }
        captureTimeoutRunnable = null
    }

    /** 旧几何只允许结束，不能在新屏幕上继续回填或沿用旧框选。 */
    private fun invalidateDisplayGeometry() {
        debugController?.dismissBoundaryDebug()
        LogCollector.w(TAG, "显示几何变化或坐标校验失败，丢弃旧帧结果")
        val notify = isProcessing || isAnyResultShowing() || isCropActive
        val hadCropOrAuto = cropRect != null || autoTranslateEngine.isAutoTranslating
        if (isProcessing) cancelInFlightTranslation(showMessage = false) else dismissResultOverlay()
        processingMapping = null
        if (!processingFrameActive) isProcessing = false
        cropDisplayGeometry = null
        clearCropForScreenChange()
        menuDialog?.dismiss()
        applyBallStyle()
        if (notify && !hadCropOrAuto) statusOverlay.showSticky(getString(R.string.screenshot_geometry_changed))
    }

    private fun dismissProgressOverlay() {
        statusOverlay.dismiss()
    }

    // ---------- Helpers ----------

    private fun isViewAdded(view: View): Boolean = FloatingWindowOps.isViewAdded(windowManager, view)

    /** 视图是否已登记在 WindowManager 中（含 addView 后、首帧 attach 前的窗口期）。 */
    private fun isViewInWindow(view: View): Boolean = FloatingWindowOps.isViewInWindow(windowManager, view)

    /** 将悬浮球重新添加到窗口栈顶，确保不被其他 overlay 遮挡 */
    private fun bringFloatingBallToFront() =
        FloatingWindowOps.bringToFront(windowManager, floatingBallView, floatingBallParams)

    private fun removeAllViews() {
        try {
            if (::floatingBallView.isInitialized) {
                FloatingWindowOps.removeViewSafely(windowManager, floatingBallView)
            }
        } catch (e: Exception) { LogCollector.e(TAG, "Error removing floating ball", e) }
        ballViewAdded = false
        // 结果覆盖层/缓存回显/复制按钮/切换渲染统一由控制器释放
        overlayController?.release()
        debugController?.dismissPanel()
        dismissResultOverlay()
        dismissProgressOverlay()
        dismissToastOverlay()
        floatingBallTouchHelper?.cancelPending()
        floatingBallTouchHelper = null
        autoTranslateEngine.clearScheduled()
        // Remove crop view if active
        if (::cropView.isInitialized && (isCropActive || isViewInWindow(cropView))) {
            FloatingWindowOps.removeViewSafely(windowManager, cropView)
            isCropActive = false
        }
    }

    /**
     * 显示提示消息
     * @param message 消息内容
     * @param immediate true=覆盖显示（状态进度、模型切换），false=队列显示（初始化、启停提示）
     */
    private fun showToast(message: String, immediate: Boolean = false) {
        if (immediate) {
            statusOverlay.showImmediate(message)
        } else {
            statusOverlay.show(message)
        }
    }

    private fun dismissToastOverlay() {
        statusOverlay.dismiss()
    }

    // ---------- MangaCapturePipeline.Host ----------
    // 编排管线只借既有能力；缓存语向、缓存命中记录、空页计数与渲染任务都由它自己持有。

    override val pipelineContext: Context get() = this
    override val pipelineScope: kotlinx.coroutines.CoroutineScope get() = lifecycleScope
    override val pipelinePrefs: CustomPreference get() = prefs

    override fun pipelineConfig(): MangaModeConfig = config
    override fun overlay(): MangaOverlayWindowController? = overlayController
    override fun debug(): MangaFloatingDebugController? = debugController
    override fun engines(): MangaEngineManager = engineManager
    override fun textTranslator(): TranslationTextAPI? = translatorText
    override fun pictureTranslator(): TranslationPicAPI? = translatorPic
    override fun cache(): TranslationCacheManager = cacheManager
    override fun status(): TranslationStatusOverlay = statusOverlay
    override fun regions(): RegionCacheManager = regionCache
    override fun autoEngine(): MangaAutoTranslateEngine = autoTranslateEngine
    override fun translatorName(): String = translatorDisplayName()
    override fun engineDebugMode(): Boolean = isEngineDebugMode()
    override fun stopAutoTranslation() = stopAutoTranslate()
    override fun contextHistory(): LinkedList<Pair<String, String>> = contextHistory
    override fun setBallState(state: BallStateManager.State) {
        ballStateManager?.setState(state)
    }

    override fun toast(text: String, long: Boolean) = showToast(text, long)
    override fun progress(text: String) = showProgressOverlay(text)
    override fun stopProgress() = dismissProgressOverlay()
    override fun pipelineGeneration(): Long = translationGeneration.get()

    override fun acquireImageBusy(token: TranslationBusyRegistry.Token) {
        imageBusyToken = token
    }

    override fun releaseImageBusy(token: TranslationBusyRegistry.Token) {
        if (imageBusyToken === token) imageBusyToken = null
    }

    override var pipelineMapping: ScreenshotMapping?
        get() = processingMapping
        set(value) {
            processingMapping = value
        }
    override var pipelineFullBitmap: Bitmap?
        get() = pendingFullBitmap
        set(value) {
            pendingFullBitmap = value
        }
    override var pipelineProcessing: Boolean
        get() = isProcessing
        set(value) {
            isProcessing = value
        }
    override var pipelineCancelled: Boolean
        get() = translationCancelled
        set(value) {
            translationCancelled = value
        }
    override var pipelineForceRefresh: Boolean
        get() = forceRefresh
        set(value) {
            forceRefresh = value
        }
    override var pipelinePartialShown: Boolean
        get() = partialRenderShown
        set(value) {
            partialRenderShown = value
        }

    // ---------- MangaOverlayWindowController.Host ----------
    // 只暴露窗口环境与显式动作；覆盖层状态/位图归控制器，服务不重复持有。

    override val overlayContext: Context get() = com.moe.starflow.translate.screenshot.OverlayWindow.context(this)
    override val overlayWindowManager: WindowManager get() = windowManager
    override val overlayScope: kotlinx.coroutines.CoroutineScope get() = lifecycleScope
    override val overlayPrefs: CustomPreference get() = prefs

    override fun overlayConfig(): MangaModeConfig = config
    override fun overlayMapping(): ScreenshotMapping? = processingMapping
    override fun isTranslationRunning(): Boolean = isProcessing
    override fun isTranslationCancelled(): Boolean = translationCancelled
    override fun isAutoTranslateActive(): Boolean = autoTranslateEngine.isAutoTranslating
    override fun dp(value: Int): Int = dpToPx(value)
    override fun screenSize(): android.util.Size = getScreenSize()
    override fun hasCropSelection(): Boolean = cropRect != null
    override fun bringBallToFront() = bringFloatingBallToFront()
    override fun onDisplayGeometryInvalid() = invalidateDisplayGeometry()

    override fun dismissDebugBoundary() {
        debugController?.dismissBoundaryDebug()
    }

    override fun dismissDebugPanel() {
        debugController?.dismissPanel()
    }

    override fun onStopTranslationDialog() = showStopTranslationDialog()

    override fun retranslateCurrentPage() {
        regionCache.clear()
        triggerTranslation()
    }

    override fun requestForceRefresh() {
        overlayController?.dismissCacheOverlay()
        forceRefresh = true
        autoTranslateEngine.lastTranslatedHash = 0L
        autoTranslateEngine.lastTranslatedTime = 0L
        regionCache.clear()
        triggerTranslation()
    }

    override fun dismissProgress() = dismissProgressOverlay()
    override fun showImmediateStatus(text: String) = statusOverlay.showImmediate(text)

    override fun onResultClosed() {
        lastAutoFrameSeq = -1L
        autoTranslateEngine.resetToIdle()
    }

    override fun onCacheOverlayClosed() {
        lastAutoFrameSeq = -1L
        regionCache.clear()
        autoTranslateEngine.resetToIdle()
    }

    // ---------- Notification ----------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Manga Floating Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Manga translation floating window"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Manga Translation")
            .setContentText("Floating ball active - tap to translate manga")
            .setSmallIcon(R.drawable.floating_ball_icon)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    /** 按当前 det 引擎对整图执行一次 OCR（非调试路径的辅助入口）。 */
    private suspend fun runOcrOnBitmap(bitmap: android.graphics.Bitmap): List<TextBlockInfo> {
        return withContext(Dispatchers.IO) {
            when (config.detEngine) {
                DetEngine.MLKIT -> {
                    OCRBridge.recognizeWithLocation(config.sourceLang, bitmap)
                }
                DetEngine.RT_DETR_V2 -> {
                    DetectionBridge.detectWithRTDetrV2(bitmap, config.sourceLang, this@MangaFloatingService, config.keepTextFree, config.rtTextDirection)
                }
                DetEngine.PP_OCR_V6 -> {
                    DetectionBridge.detectWithPPOcrV6(bitmap, config.sourceLang, this@MangaFloatingService)
                }
                DetEngine.PP_OCR_V5 -> {
                    DetectionBridge.detectWithPPOcrV5(bitmap, config.sourceLang, this@MangaFloatingService)
                }
            }
        }
    }
}
