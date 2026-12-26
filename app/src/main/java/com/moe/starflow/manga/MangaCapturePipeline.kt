package com.moe.starflow.manga

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import com.moe.starflow.R
import com.moe.starflow.data.CacheEntry
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.data.TranslationCacheUtils
import com.moe.starflow.manga.config.*
import com.moe.starflow.manga.debug.BubbleBoundaryDebugOverlay
import com.moe.starflow.manga.debug.MangaFloatingDebugController
import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.merge.*
import com.moe.starflow.manga.pipeline.BatchOutcome
import com.moe.starflow.manga.pipeline.BatchPipelineConfig
import com.moe.starflow.manga.pipeline.BatchPipelineHost
import com.moe.starflow.manga.pipeline.IncrementalBatchPipeline
import com.moe.starflow.manga.render.OverlayRenderer
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.manga.state.*
import com.moe.starflow.manga.types.*
import com.moe.starflow.telemetry.PipelineTraceKeys
import com.moe.starflow.telemetry.PipelineTraceRecorder
import com.moe.starflow.telemetry.PipelineTraceStore
import com.moe.starflow.telemetry.TraceGroupMeta
import com.moe.starflow.telemetry.TraceLane
import com.moe.starflow.telemetry.TraceRunKind
import com.moe.starflow.telemetry.TraceSpanKind
import com.moe.starflow.telemetry.TraceStatus
import com.moe.starflow.translate.ImageTextBlock
import com.moe.starflow.translate.ImageTranslationLog
import com.moe.starflow.translate.ImageTranslatorFactory
import com.moe.starflow.translate.TranslationPicAPI
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.isLocalHeavyEngine
import com.moe.starflow.translate.screenshot.ScreenshotMapping
import com.moe.starflow.translate.widget.BallStateManager
import com.moe.starflow.translate.TranslationStatusOverlay
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.PerceptualHash
import com.moe.starflow.utils.TraceLogContext
import com.moe.starflow.utils.TranslationBusyRegistry
import com.moe.starflow.utils.TranslationExecutionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.LinkedList
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * 用请求级冻结快照构造分批管线配置：语向与引擎只认 [requestConfig]，
 * 不读服务实时 config，避免在途请求中途切语言后两批使用不同语向。
 *
 * 包内可见，供请求冻结回归单测直接验证。
 */
internal fun batchPipelineConfigForRequest(
    requestConfig: MangaModeConfig,
    prefs: CustomPreference,
    incrementalEnabled: Boolean,
    isAutoTranslating: Boolean,
    skipTextCache: Boolean,
    pageRequestMode: MangaPageRequestMode,
    splitTwoContextEnabled: Boolean,
): BatchPipelineConfig = BatchPipelineConfig(
    detEngine = requestConfig.detEngine,
    ocrEngine = requestConfig.ocrEngine,
    sourceLang = requestConfig.sourceLang,
    targetLang = requestConfig.targetLang,
    textDirection = requestConfig.textDirection,
    keepTextFree = requestConfig.keepTextFree,
    prefs = prefs,
    incrementalEnabled = incrementalEnabled,
    isAutoTranslating = isAutoTranslating,
    rtTextDirection = requestConfig.rtTextDirection,
    pageRequestMode = pageRequestMode,
    splitTwoContextEnabled = splitTwoContextEnabled,
    skipTextCache = skipTextCache,
)

/**
 * service-scoped 截图翻译编排管线。
 *
 * 所有权：`MangaFloatingService` 创建并持有；本类只借用宿主显式回调读写 config / 覆盖层 /
 * 调试窗口 / 状态浮层 / 屏幕几何，不复制服务字段。位图所有权仍按请求：本类在 `finally`
 * 回收截图与全屏副本；派生结果位图交给 [MangaOverlayWindowController] 后才算交付。
 */
class MangaCapturePipeline(
    private val host: Host,
) {

    /** 宿主提供的既有能力与状态；所有可变项都指向服务上的唯一字段。 */
    interface Host {
        val pipelineContext: Context
        val pipelineScope: CoroutineScope
        val pipelinePrefs: CustomPreference
        fun pipelineConfig(): MangaModeConfig
        fun overlay(): MangaOverlayWindowController?
        fun debug(): MangaFloatingDebugController?
        fun engines(): MangaEngineManager
        fun textTranslator(): TranslationTextAPI?
        fun pictureTranslator(): TranslationPicAPI?
        fun cache(): TranslationCacheManager
        fun status(): TranslationStatusOverlay
        fun regions(): RegionCacheManager
        fun autoEngine(): MangaAutoTranslateEngine
        fun translatorName(): String
        fun engineDebugMode(): Boolean
        fun stopAutoTranslation()
        fun contextHistory(): LinkedList<Pair<String, String>>
        fun setBallState(state: BallStateManager.State)
        fun toast(text: String, long: Boolean = false)
        fun progress(text: String)
        fun stopProgress()
        fun pipelineGeneration(): Long
        fun acquireImageBusy(token: TranslationBusyRegistry.Token)
        fun releaseImageBusy(token: TranslationBusyRegistry.Token)

        var pipelineMapping: ScreenshotMapping?
        var pipelineFullBitmap: Bitmap?
        var pipelineProcessing: Boolean
        var pipelineCancelled: Boolean
        var pipelineForceRefresh: Boolean
        var pipelinePartialShown: Boolean
    }

    private companion object {
        const val TAG = "MangaCapturePipeline"
        /** 图片直传日志的 `ctx=` 字段（悬浮窗整屏截图；不写页号，因为没有"页"的概念）。 */
        const val IMAGE_CTX = "manga-overlay"
        /** 自动翻译下连续多少次 OCR 空才提示（节流） */
        const val AUTO_EMPTY_NOTICE_AT = 3
        /** 自动翻译下连续多少次 OCR 空就关闭自动翻译（避免一直空转） */
        const val AUTO_EMPTY_ABORT_COUNT = 20
    }

    private val context: Context get() = host.pipelineContext
    private val lifecycleScope: CoroutineScope get() = host.pipelineScope
    private val prefs: CustomPreference get() = host.pipelinePrefs
    private val config: MangaModeConfig get() = host.pipelineConfig()
    private val cacheManager: TranslationCacheManager get() = host.cache()
    private val statusOverlay: TranslationStatusOverlay get() = host.status()
    private val autoTranslateEngine: MangaAutoTranslateEngine get() = host.autoEngine()
    private val engineManager: MangaEngineManager get() = host.engines()
    private val translatorText: TranslationTextAPI? get() = host.textTranslator()
    private val translatorPic: TranslationPicAPI? get() = host.pictureTranslator()
    private val debugController: MangaFloatingDebugController? get() = host.debug()
    private val regionCache: RegionCacheManager get() = host.regions()

    private var processingMapping: ScreenshotMapping?
        get() = host.pipelineMapping
        set(value) { host.pipelineMapping = value }
    private var pendingFullBitmap: Bitmap?
        get() = host.pipelineFullBitmap
        set(value) { host.pipelineFullBitmap = value }
    private var isProcessing: Boolean
        get() = host.pipelineProcessing
        set(value) { host.pipelineProcessing = value }
    private var translationCancelled: Boolean
        get() = host.pipelineCancelled
        set(value) { host.pipelineCancelled = value }
    private var forceRefresh: Boolean
        get() = host.pipelineForceRefresh
        set(value) { host.pipelineForceRefresh = value }
    private var partialRenderShown: Boolean
        get() = host.pipelinePartialShown
        set(value) { host.pipelinePartialShown = value }

    // 本次截图请求的缓存/落库上下文（只归本类，服务不镜像）
    @Volatile private var requestSourceLang: String = "ja"
    @Volatile private var requestTargetLang: String = "zh"
    private var currentPHash = 0L
    private var currentExtHashes: LongArray? = null
    private var isForceRefreshActive = false
    private var lastCachedHistoryId = 0L
    private var lastCachedPHash = 0L
    private val sessionId = UUID.randomUUID().toString()
    private var consecutiveEmptyCount = 0

    /**
     * 「未检测到文字」等待发提示（string res）。
     *
     * ⚠️ 不能在判定当场发：`processMangaScreenshot` 的 `finally` 会清屏，当场发的提示会被几毫秒后的
     * 清屏吃掉。统一记在这里、由 finally 在清屏**之后**发；分批管线与普通 OCR 空两条路径共用。
     */
    private var pendingEmptyNoticeRes: Int? = null
    private var pendingPartialFailureNotice: String? = null
    private val streamingRenderJobs =
        java.util.Collections.synchronizedList(mutableListOf<kotlinx.coroutines.Job>())

    /** 语向切换后作废旧页的缓存命中记录。 */
    fun resetCacheTracking() {
        lastCachedPHash = 0L
        lastCachedHistoryId = 0L
    }

    /** 开始/停止自动翻译时重置「连续空页」计数。 */
    fun resetEmptyCount() {
        consecutiveEmptyCount = 0
    }

    // ---------- Manga translation pipeline ----------

    // ========== 翻译流水线 ==========

    /**
     * 图片模式单次截图翻译（不碰本地 OCR）。
     *
     * 有文字块坐标 → 复用 [renderAndShowMergedOverlay] 画回原图并保存缓存；
     * 只有文本（腾讯无坐标 / 自定义接口）→ 文本结果窗口。
     */
    private suspend fun processMangaImageScreenshot(
        bitmap: Bitmap,
        requestConfig: MangaModeConfig,
    ) {
        // 图片路径沿用本请求已冻结的语向，不再重读实时 config。
        val api = translatorPic
        if (api == null) {
            ImageTranslationLog.configMissing(
                ImageTranslatorFactory.providerId(prefs), IMAGE_CTX,
                missing = "factory returned null（见 ImageTranslatorFactory 的同段日志）",
            )
            statusOverlay.showError(context.getString(R.string.image_translate_api_not_configured))
            host.setBallState(BallStateManager.State.Error)
            return
        }
        val busyToken = TranslationBusyRegistry.begin()
        host.acquireImageBusy(busyToken)
        try {
            processMangaImageScreenshotWithApi(bitmap, api, requestConfig)
        } finally {
            busyToken.release()
            host.releaseImageBusy(busyToken)
        }
    }

    private suspend fun processMangaImageScreenshotWithApi(
        bitmap: Bitmap,
        api: TranslationPicAPI,
        requestConfig: MangaModeConfig,
    ) {
        host.progress(context.getString(R.string.image_translating))
        host.setBallState(BallStateManager.State.Processing)
        val result = try {
            suspendCancellableCoroutine<TranslationResult> { cont ->
                api.getTranslation(bitmap, requestConfig.sourceLang, requestConfig.targetLang, IMAGE_CTX) { outcome ->
                    if (cont.isActive) cont.resume(outcome)
                }
                cont.invokeOnCancellation { api.cancelTranslation() }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LogCollector.e(TAG, "图片翻译调用失败", e)
            TranslationResult.Error(e)
        }

        if (translationCancelled) return

        when (result) {
            is TranslationResult.Success -> {
                val text = result.translatedText
                if (text.isBlank()) {
                    statusOverlay.showError(context.getString(R.string.image_translate_empty))
                    host.setBallState(BallStateManager.State.Error)
                    return
                }
                val blocks = result.image?.blocks.orEmpty()
                if (blocks.isNotEmpty()) {
                    val bubbles = blocks.map { block -> block.toTranslatedBubble() }
                    renderAndShowMergedOverlay(
                        original = bitmap,
                        newBubbles = bubbles,
                        saveCache = true,
                        showCopyButton = false,
                        requestConfig = requestConfig,
                    )
                } else {
                    withContext(Dispatchers.Main) {
                        host.overlay()?.showTextResult(text)
                    }
                    LogCollector.d(TAG, "图片翻译仅返回文本，已使用文本结果窗口")
                }
                if (translationCancelled) return
                statusOverlay.showImmediate(context.getString(R.string.image_translate_done))
                host.setBallState(BallStateManager.State.Completed)
                autoTranslateEngine.lastTranslatedHash = currentPHash
                autoTranslateEngine.lastTranslatedTime = System.currentTimeMillis()
                if (autoTranslateEngine.isAutoTranslating) {
                    autoTranslateEngine.scheduleNextDetection(MangaAutoTranslateEngine.DETECT_INTERVAL_MS)
                }
            }
            is TranslationResult.Error -> {
                // 失败详情已由 ImageTranslate 的 ✗ 行落盘（ctx=manga-overlay），这里不再重复一条
                statusOverlay.showError(
                    context.getString(
                        R.string.translation_failed,
                        result.error.message ?: context.getString(R.string.unknown_error),
                    )
                )
                host.setBallState(BallStateManager.State.Error)
                if (autoTranslateEngine.isAutoTranslating) host.stopAutoTranslation()
            }
        }
    }

    private fun ImageTextBlock.toTranslatedBubble(): TranslatedBubble = TranslatedBubble(
        rect = Rect(left, top, right, bottom),
        originalText = sourceText,
        translatedText = translatedText,
        backgroundColor = Color.TRANSPARENT,
        fontSize = fontSize,
        direction = if (vertical) TextDirection.VERTICAL_RL else TextDirection.HORIZONTAL,
    )

    /**
     * 保存翻译缓存（不渲染 overlay）。
     * 用于分批渲染场景：用户关闭 overlay 后仍保存完整缓存。
     */
    private suspend fun saveCacheEntry(
        allBubbles: List<TranslatedBubble>,
        sourceLang: String,
        targetLang: String,
        eraseSnapshot: com.moe.starflow.manga.render.erase.PersistedEraseSnapshot? = null,
    ) {
        try {
            val translatorName = host.translatorName()
            val ocrTexts = allBubbles.mapIndexed { i, b -> "[${i + 1}] ${b.originalText}" }.joinToString("\n")
            val transTexts = allBubbles.mapIndexed { i, b -> "[${i + 1}] ${b.translatedText}" }.joinToString("\n")
            LogCollector.d(TAG, "saveCacheEntry: ${allBubbles.size} 个气泡")
            // 使用实际裁剪坐标（如果有 cropRect）或全屏尺寸
            val mapping = processingMapping ?: return
            val entry = CacheEntry(
                type = TranslationCacheManager.MODE_MANGA,
                sourceText = ocrTexts.ifEmpty { null },
                translatedText = transTexts?.ifEmpty { null },
                resultBitmap = null,
                sourceLang = sourceLang,
                targetLang = targetLang,
                translatorName = translatorName,
                pHash = (currentExtHashes?.getOrElse(0) { currentPHash }) ?: currentPHash,
                pHash2 = currentExtHashes?.getOrElse(1) { 0L } ?: 0L,
                pHash3 = currentExtHashes?.getOrElse(2) { 0L } ?: 0L,
                pHash4 = currentExtHashes?.getOrElse(3) { 0L } ?: 0L,
                sessionId = sessionId,
                lastSessionId = sessionId,
                cropLeft = mapping.left,
                cropTop = mapping.top,
                cropRight = mapping.right,
                cropBottom = mapping.bottom,
                bubbleRects = if (allBubbles.isNotEmpty()) {
                    TranslationCacheUtils.serializeBubbleRects(allBubbles)
                } else null
            )
            val savedHistoryId = if (isForceRefreshActive) {
                // 只删除同页面的缓存（pHash 匹配），避免误删其他页面
                val historyIdToDelete = if (currentPHash == lastCachedPHash) lastCachedHistoryId else 0L
                cacheManager.refreshCache(historyIdToDelete, entry, originalBitmap = pendingFullBitmap).also {
                    lastCachedHistoryId = 0
                    lastCachedPHash = 0
                    isForceRefreshActive = false
                }
            } else {
                cacheManager.saveToCache(entry, originalBitmap = pendingFullBitmap)
            }
            if (savedHistoryId > 0L) {
                lastSavedTraceHistoryId = savedHistoryId
            }
            if (savedHistoryId > 0L && eraseSnapshot != null) {
                cacheManager.saveEraseSnapshot(savedHistoryId, eraseSnapshot)
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "saveCacheEntry 失败", e)
        }
    }

    @Volatile
    private var lastSavedTraceHistoryId: Long = 0L

    private sealed interface IncrementalFlowOutcome {
        data class Handled(val hasPartialFailure: Boolean = false) : IncrementalFlowOutcome
        data object NotApplicable : IncrementalFlowOutcome
        data class ReuseDetected(val bubbles: List<CroppedBubble>) : IncrementalFlowOutcome
    }

    /**
     * 云端翻译等待期内异步预跑擦除规划（仅非本地重计算引擎启用），
     * 把 300–600ms 的 BubblePop + 掩膜/填色藏进网络 RTT。
     */
    private fun launchFloatingPreEraseAsync(
        bitmap: Bitmap,
        ocrBubbles: List<BubbleRegion>,
        traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ): kotlinx.coroutines.Deferred<com.moe.starflow.manga.render.erase.PrecomputedErasePlan?>? {
        if (translatorText?.isLocalHeavyEngine() == true) return null
        val sp = prefs.getSharedPreferences()
        val eraseMode = com.moe.starflow.manga.render.erase.EraserFactory.effectiveModeFromPrefs(sp)
        if (eraseMode == com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF) return null
        if (bitmap.isRecycled || ocrBubbles.isEmpty() || ocrBubbles.none { it.originalGeometry != null }) return null
        val bubbleModel = com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(sp)
        return lifecycleScope.async(Dispatchers.Default) {
            val ctx = kotlinx.coroutines.currentCoroutineContext()
            val span = traceRecorder?.beginSpan(
                com.moe.starflow.telemetry.TraceLane.ERASE,
                com.moe.starflow.telemetry.TraceSpanKind.ERASE,
                "截屏等网预擦除",
                lockState = "藏进云端 RTT",
                fn = "EraseSnapshotPlanner.precomputeFromOcr()",
            )
            try {
                runCatching {
                    com.moe.starflow.manga.render.erase.EraseSnapshotPlanner.precomputeFromOcr(
                        context = context,
                        sourceBitmap = bitmap,
                        ocrBubbles = ocrBubbles,
                        eraseMode = eraseMode,
                        bubbleModel = bubbleModel,
                        pageKey = "floating-pre:${bitmap.width}x${bitmap.height}:${bitmap.generationId}",
                        check = {
                            ctx.ensureActive()
                            if (translationCancelled) throw CancellationException("Translation cancelled")
                        },
                    )
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    LogCollector.w(TAG, "截屏异步预擦除失败: ${err.javaClass.simpleName}")
                }.getOrNull()
            } finally {
                span?.end()
            }
        }
    }

    /**
     * 分批渲染流程：检测+裁剪 → 分两批/逐气泡 OCR+翻译+渲染。
     * 编排逻辑在 [IncrementalBatchPipeline]（与阅读器共用），此处只做接线与收尾。
     */
    private suspend fun incrementalTranslateFlow(
        bitmap: Bitmap,
        requestConfig: MangaModeConfig,
        onAllOcrFinished: () -> Unit = {},
        onPreEraseJob: (kotlinx.coroutines.Deferred<com.moe.starflow.manga.render.erase.PrecomputedErasePlan?>) -> Unit = {},
        traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ): IncrementalFlowOutcome {
        val localPreErase = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Deferred<com.moe.starflow.manga.render.erase.PrecomputedErasePlan?>?>(null)
        val preEraseStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        val pipeline = batchPipeline(
            bitmap = bitmap,
            requestConfig = requestConfig,
            onAllOcrFinished = onAllOcrFinished,
            onAllOcrBubblesReady = { ocrBubbles ->
                if (!translationCancelled && preEraseStarted.compareAndSet(false, true)) {
                    launchFloatingPreEraseAsync(bitmap, ocrBubbles, traceRecorder)?.let { job ->
                        localPreErase.set(job)
                        onPreEraseJob(job)
                    }
                }
            },
            traceRecorder = traceRecorder,
        )
        return when (val outcome = pipeline.run(bitmap)) {
            is BatchOutcome.NotApplicable -> IncrementalFlowOutcome.NotApplicable

            // 复用已完成的 RT-DETR 检测与裁剪结果交给普通路径直接识别，避免小页（≤3 气泡）重复整页检测
            is BatchOutcome.DetectedNotBatched -> IncrementalFlowOutcome.ReuseDetected(outcome.bubbles)

            // 未检测到文字/气泡：已弹过提示。跳过原流程，但【绝不调 finalizeIncremental】——
            // 旧实现在这两个出口是直接 return true。finalizeIncremental 即使收到空列表也会执行
            // `lastTranslatedHash = currentPHash`，会让自动翻译状态机把空页误判为"已翻译"而永久跳过。
            is BatchOutcome.HandledEmpty -> {
                // 管线已在各出口 toToast 过「未检测到文字」，但那一条同样会被
                // processMangaScreenshot 的 finally 清屏吃掉 —— 这里重新登记，由 finally 补发
                pendingEmptyNoticeRes = R.string.no_text_found
                IncrementalFlowOutcome.Handled(hasPartialFailure = false)
            }

            is BatchOutcome.Handled -> {
                // 收尾必须留在 try 内：旧实现里 finalizeIncremental 位于三条路线各自的 try 中，
                // 抛异常 → 被 catch 吞掉 → return false → 回退走普通流程。此处复刻该语义。
                try {
                    val precomputed = localPreErase.get()?.await()
                    finalizeIncremental(bitmap, outcome.translated, requestConfig, pipeline.partialFailureStats, precomputed)
                    IncrementalFlowOutcome.Handled(hasPartialFailure = pipeline.partialFailureStats.failedCount > 0)
                } catch (e: TranslationCancelledException) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogCollector.e(TAG, "incrementalTranslateFlow: 分批收尾失败，不重复 OCR", e)
                    throw e
                }
            }
        }
    }

    /** 构造分批管线（宿主钩子接回本 Service 的悬浮球 / 状态条 / 结果浮层 / 缓存）。 */
    private fun batchPipeline(
        bitmap: Bitmap,
        requestConfig: MangaModeConfig,
        onAllOcrFinished: () -> Unit = {},
        onAllOcrBubblesReady: (List<BubbleRegion>) -> Unit = {},
        traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ): IncrementalBatchPipeline =
        IncrementalBatchPipeline(
            PipelineBatchHost(bitmap, requestConfig, onAllOcrFinished, onAllOcrBubblesReady, traceRecorder),
            lifecycleScope,
            currentBatchConfig(requestConfig),
        )

    /** 本次翻译的不变入参：语向与引擎全部取自请求快照。 */
    private fun currentBatchConfig(requestConfig: MangaModeConfig): BatchPipelineConfig {
        val pageRequestMode = MangaRequestPolicy.pageRequestMode(prefs)
        return batchPipelineConfigForRequest(
            requestConfig = requestConfig,
            prefs = prefs,
            incrementalEnabled = !TranslationExecutionMode.isOcrOnly(context) &&
                (pageRequestMode == MangaPageRequestMode.SPLIT_TWO || pageRequestMode == MangaPageRequestMode.PER_BUBBLE),
            isAutoTranslating = autoTranslateEngine.isAutoTranslating,
            skipTextCache = isForceRefreshActive || forceRefresh,
            pageRequestMode = pageRequestMode,
            splitTwoContextEnabled = prefs.getBoolean("game_context_enabled", false),
        )
    }

    /**
     * 分批管线的宿主钩子实现：把管线的"喊话"接回 Service 的既有行为。
     * 每个实现与搬家前的内联代码一一对应，不改变任何可观测行为。
     */
    private inner class PipelineBatchHost(
        private val currentBitmap: Bitmap,
        private val requestConfig: MangaModeConfig,
        private val onAllOcrFinishedCb: () -> Unit = {},
        private val onAllOcrBubblesReadyCb: (List<BubbleRegion>) -> Unit = {},
        override val traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ) : BatchPipelineHost {

        override val context: Context get() = host.pipelineContext

        override val translator get() = translatorText

        override fun onAllOcrFinished() = onAllOcrFinishedCb()

        override fun onAllOcrBubblesReady(bubbles: List<BubbleRegion>) = onAllOcrBubblesReadyCb(bubbles)

        override suspend fun ensureEnginesReady(det: DetEngine, ocr: OcrEngine) {
            when (det) {
                DetEngine.RT_DETR_V2 -> {
                    engineManager.initRTDetrV2IfNeeded()
                    engineManager.ensureMangaOcrInitialized()
                }
                DetEngine.PP_OCR_V5 -> engineManager.initPPOcrV5IfNeeded()
                DetEngine.PP_OCR_V6 -> engineManager.initPPOcrV6IfNeeded()
                DetEngine.MLKIT -> {}
            }
        }

        override fun onProgress(textRes: Int) = host.progress(context.getString(textRes))

        override fun onParallelProgress(ocrText: String?, translateText: String?) {
            statusOverlay.showParallelProgress(ocrText, translateText)
        }

        override fun onToast(text: String, long: Boolean) = host.toast(text, long)

        override fun onError(text: String) {
            statusOverlay.showError(text)
        }

        override fun onBallState(state: BallStateManager.State) {
            host.setBallState(state)
        }

        override fun onPartialRender(bubbles: List<TranslatedBubble>) {
            launchPartialRender { renderStreamingOverlay(currentBitmap, bubbles) }
        }

        override suspend fun onBatchResult(bubbles: List<TranslatedBubble>) {
            renderAndShowMergedOverlay(
                currentBitmap,
                bubbles,
                saveCache = false,
                showCopyButton = false,
                requestConfig = requestConfig,
            )
        }

        override fun isCancelled() = translationCancelled

        override fun contextHistory() = host.contextHistory()

        override fun textCache() = regionCache
    }

    /**
     */
    private suspend fun finalizeIncremental(
        bitmap: Bitmap,
        allTranslated: List<TranslatedBubble>,
        requestConfig: MangaModeConfig,
        partialFailures: IncrementalBatchPipeline.PartialFailureStats = IncrementalBatchPipeline.PartialFailureStats(),
        precomputedErase: com.moe.starflow.manga.render.erase.PrecomputedErasePlan? = null,
    ) {
        if (translationCancelled) {
            LogCollector.d(TAG, "finalizeIncremental: 翻译已取消，跳过保存")
            return
        }
        if (allTranslated.isNotEmpty()) {
            val snapshot = renderAndShowMergedOverlay(
                bitmap,
                allTranslated,
                saveCache = false,
                precomputedErase = precomputedErase,
                requestConfig = requestConfig,
            )
            LogCollector.d(TAG, "finalizeIncremental: 最终渲染完成，共 ${allTranslated.size} 个气泡")
            // Translating 状态已在分批翻译入口处设置（第一批翻译开始时），
            // 此处不再重复设置，避免图标在翻译完成后才短暂闪过。
            // 统一保存完整缓存
            if (translationCancelled) return
            LogCollector.d(TAG, "finalizeIncremental: 保存完整缓存，共 ${allTranslated.size} 个气泡")
            saveCacheEntry(
                allTranslated,
                sourceLang = requestConfig.sourceLang,
                targetLang = requestConfig.targetLang,
                eraseSnapshot = snapshot,
            )
            host.setBallState(BallStateManager.State.Completed)
        }
        if (partialFailures.failedCount > 0) {
            pendingPartialFailureNotice = TranslateUtils.formatPartialFailureNotice(
                context, partialFailures.failedCount, partialFailures.sampleError
            )
        } else {
            statusOverlay.showImmediate(context.getString(R.string.translating_done))
        }
        host.setBallState(BallStateManager.State.Completed)
        autoTranslateEngine.lastTranslatedHash = currentPHash
        autoTranslateEngine.lastTranslatedTime = System.currentTimeMillis()
        if (autoTranslateEngine.isAutoTranslating) autoTranslateEngine.scheduleNextDetection(MangaAutoTranslateEngine.DETECT_INTERVAL_MS)
    }

    private suspend fun processMangaScreenshotCancellable(bitmap: Bitmap, precomputedPHash: Long?, precomputedExtHashes: LongArray?) {
        // 起翻快照：后续缓存命中/落库都沿用这次请求的语向，避免在途切语言错标。
        requestSourceLang = config.sourceLang
        requestTargetLang = config.targetLang
        val pageModeName = when {
            TranslationExecutionMode.isImage(context) -> "IMAGE"
            TranslationExecutionMode.isOcrOnly(context) -> "OCR_ONLY"
            else -> MangaRequestPolicy.pageRequestMode(prefs).name
        }
        val trace = com.moe.starflow.telemetry.PipelineTraceRecorder(
            module = com.moe.starflow.telemetry.PipelineModule.MANGA_FLOATING,
            mode = pageModeName,
            title = "漫画截屏 · $pageModeName",
            engineSummary = listOfNotNull(
                config.ocrEngine.name,
                translatorText?.effectiveEngineName,
            ).joinToString(" · "),
            meta = com.moe.starflow.telemetry.TraceGroupMeta(
                sessionId = sessionId,
                runKind = com.moe.starflow.telemetry.TraceRunKind.SCREENSHOT,
            ),
        )
        withContext(com.moe.starflow.utils.TraceLogContext(trace.logScope(com.moe.starflow.utils.LogDomain.SCREENSHOT, "OCR"))) {
            processMangaScreenshotBody(bitmap, precomputedPHash, precomputedExtHashes, trace)
        }
    }

    private suspend fun processMangaScreenshotBody(
        bitmap: Bitmap,
        precomputedPHash: Long?,
        precomputedExtHashes: LongArray?,
        trace: com.moe.starflow.telemetry.PipelineTraceRecorder,
    ) {
        // 请求级不可变快照：本请求的全部 OCR/翻译/落库都只认这份语向与引擎。
        // 在途改 Source_Language/Target_Language 只能影响下一次截图请求。
        val reqConfig = config.copy(
            sourceLang = requestSourceLang,
            targetLang = requestTargetLang,
        )
        TranslationBusyRegistry.enter()
        lastSavedTraceHistoryId = 0L
        var activePreEraseJob: kotlinx.coroutines.Deferred<com.moe.starflow.manga.render.erase.PrecomputedErasePlan?>? = null
        var traceStatus: String? = null
        val hashSpan = trace.beginSpan(
            com.moe.starflow.telemetry.TraceLane.SCHEDULE,
            com.moe.starflow.telemetry.TraceSpanKind.POLL,
            "pHash 判重 & 查缓存",
            fn = "PerceptualHash.computeExtended()",
        )
        try {
            LogCollector.d(TAG, "processMangaScreenshot: START")
            // 整个翻译流程开始（OCR 阶段），立刻标 Processing。
            // 单页路径会一路保持 Processing 直到 Step 3 调翻译；分批路径同理保持到 finalizeIncremental。
            host.setBallState(BallStateManager.State.Processing)

            // 清理过期的区域缓存
            if (autoTranslateEngine.isAutoTranslating) {
                val beforeSize = regionCache.size()
                regionCache.evictExpiredRegions()
                if (beforeSize != regionCache.size()) {
                    LogCollector.d(TAG, "evictExpiredRegions: ${beforeSize} → ${regionCache.size()} (removed ${beforeSize - regionCache.size()})")
                }
            }
            LogCollector.d(TAG, "processMangaScreenshot: cacheSize at start=${regionCache.size()}")

            // 使用全屏截图计算的稳定 pHash（不受框选偏移影响）
            // collector 已传入全屏 pHash，fallback 到 bitmap 计算（理论上不会走到）
            currentPHash = precomputedPHash ?: PerceptualHash.compute(bitmap, centerCrop = true)
            // 256-bit 扩展哈希（用于缓存精确匹配和存储）
            currentExtHashes = precomputedExtHashes
                ?: PerceptualHash.computeExtended(pendingFullBitmap ?: bitmap, centerCrop = true)

            // 纯色/均匀页面精确检测：dHash 全零说明中心区域无任何纹理结构（纯白/纯黑/纯色）
            // 全零 dHash 会假命中低纹理缓存页面（curBits=0/256 匹配 entryBits=7/256, sim=0.973）
            // 检测到无内容 → 跳过缓存+OCR+翻译，回到 IDLE
            if (currentExtHashes != null && currentExtHashes!!.all { it == 0L }) {
                LogCollector.d(TAG, "processMangaScreenshot: 画面无内容（dHash全零），跳过翻译")
                statusOverlay.showImmediate(context.getString(R.string.no_text_detected))
                host.setBallState(BallStateManager.State.Completed)
                host.toast(context.getString(R.string.toast_no_text_detected), false)
                autoTranslateEngine.lastTranslatedHash = currentPHash
                autoTranslateEngine.lastTranslatedTime = System.currentTimeMillis()
                if (autoTranslateEngine.isAutoTranslating) {
                    autoTranslateEngine.scheduleNextDetection(MangaAutoTranslateEngine.DETECT_INTERVAL_MS)
                }
                return
            }

            // 图片翻译：不进入本地检测/OCR；有坐标画回原图，无坐标显示文本结果。
            if (TranslationExecutionMode.isImage(context)) {
                processMangaImageScreenshot(bitmap, reqConfig)
                return
            }

            // 调试模式：最高优先级，跳过缓存直接检测
            val isDebugMode = host.engineDebugMode()

            if (isDebugMode) {
                val debug = debugController ?: return
                LogCollector.d(TAG, "processMangaScreenshot: Debug mode enabled, skip cache")
                when (reqConfig.detEngine) {
                    DetEngine.RT_DETR_V2 -> {
                        LogCollector.d(TAG, "RT-DETR-V2 Debug Mode: 开始检测")
                        engineManager.initRTDetrV2IfNeeded()
                        val debugResult = withContext(Dispatchers.IO) {
                            DetectionBridge.detectWithRTDetrV2Debug(bitmap, reqConfig.keepTextFree)
                        }
                        LogCollector.d(TAG, "RT-DETR-V2 Debug Mode: total=${debugResult.allBubbles.size}, text_bubble=${debugResult.textBubbles.size}, text_free=${debugResult.textFree.size}, bubble=${debugResult.emptyBubbles.size}")
                        debug.showRTDetrV2DebugView(bitmap, debugResult)
                    }
                    DetEngine.MLKIT -> {
                        LogCollector.d(TAG, "ML Kit Debug Mode: 开始识别")
                        val mlKitResult = withContext(Dispatchers.IO) {
                            debug.detectWithMLKitDebug(bitmap, reqConfig.sourceLang)
                        }
                        LogCollector.d(TAG, "ML Kit Debug Mode: blocks=${mlKitResult.textBlocks.size}, totalLines=${mlKitResult.totalLines}, totalElements=${mlKitResult.totalElements}")
                        debug.showMLKitDebugView(bitmap, mlKitResult)
                    }
                    DetEngine.PP_OCR_V6 -> {
                        val sizeFilter = PpRegionSizeFilter.read(prefs.getSharedPreferences())
                        val bubbleDebug = prefs.getBoolean(BubbleBoundaryDebugOverlay.KEY_ENABLED, false)
                        engineManager.initPPOcrV6IfNeeded()
                        if (bubbleDebug) {
                            LogCollector.d(TAG, "PP-OCRv6 Debug Mode: 气泡边界调试跳过 REC，仅运行 DET")
                            val debugDet = withContext(Dispatchers.IO) {
                                PPOcrV6Engine.runDetForDebug(context, bitmap, mangaSizeFilter = sizeFilter)
                            }
                            val ocrResult = BubbleBoundaryDebugOverlay.detOnlyOcrResult(
                                width = bitmap.width,
                                height = bitmap.height,
                                keptBoxes = debugDet.keptBoxes,
                                rosterBoxes = debugDet.sourceMembers
                            )
                            val mergedRegions = withContext(Dispatchers.Default) {
                                try {
                                    TextRegionMerger.enableDebugLogging(true)
                                    PPOcrPostProcessing.runTextLineMerge(
                                        context, ocrResult, bitmap.width, bitmap.height,
                                        isV6 = true, textDirection = reqConfig.textDirection, source = bitmap
                                    )
                                } finally {
                                    TextRegionMerger.enableDebugLogging(false)
                                }
                            }
                            debug.showBubbleBoundaryDebug(bitmap, mergedRegions, DetEngine.PP_OCR_V6, ocrResult.originalGeometries.firstNotNullOfOrNull { it?.source })
                        } else {
                            LogCollector.d(TAG, "PP-OCRv6 Debug Mode: 开始检测+识别")
                            lateinit var debugDet: PPOcrDebugDetResult
                            val ocrResult = withContext(Dispatchers.IO) {
                                PPOcrV6Engine.runOCR(context, bitmap, useDet = true,
                                    mangaSizeFilter = sizeFilter, onDetection = { debugDet = it })
                            }
                            val recDisc = ocrResult.recDebug
                            val scoreDisc = recDisc?.discardedReasons?.count { it == "score" } ?: 0
                            val contentDisc = recDisc?.discardedReasons?.count { it != "score" } ?: 0
                            LogCollector.d(TAG, "PP-OCRv6 Debug: det=${ocrResult.boxes.size}, rec=${ocrResult.texts.size}, det丢弃=${debugDet.discardedBoxes.size}, 识别丢弃=$scoreDisc, 内容丢弃=$contentDisc")
                            val allMerged = withContext(Dispatchers.Default) {
                                try {
                                    TextRegionMerger.enableDebugLogging(true)  // 合并判定详细日志（debug 模式）
                                    PPOcrPostProcessing.runTextLineMerge(context, ocrResult, bitmap.width, bitmap.height, isV6 = true, textDirection = reqConfig.textDirection, source = bitmap)
                                } finally {
                                    TextRegionMerger.enableDebugLogging(false)
                                }
                            }
                            val (mergedRegions, contentDiscarded) = PPOcrPostProcessing.filterMergedRegions(allMerged)
                            LogCollector.d(TAG, "PP-OCRv6 Debug: merged=${allMerged.size}, 内容丢弃=${contentDiscarded.size}, 输出=${mergedRegions.size}")
                            debug.showPPOcrV6DebugView(bitmap, ocrResult, mergedRegions, debugDet)
                        }
                    }
                    DetEngine.PP_OCR_V5 -> {
                        val sizeFilter = PpRegionSizeFilter.read(prefs.getSharedPreferences())
                        val bubbleDebug = prefs.getBoolean(BubbleBoundaryDebugOverlay.KEY_ENABLED, false)
                        engineManager.initPPOcrV5IfNeeded()
                        if (bubbleDebug) {
                            LogCollector.d(TAG, "PP-OCRv5 Debug Mode: 气泡边界调试跳过 REC，仅运行 DET")
                            val debugDet = withContext(Dispatchers.IO) {
                                PPOcrV5Engine.runDetForDebug(context, bitmap, mangaSizeFilter = sizeFilter)
                            }
                            val ocrResult = BubbleBoundaryDebugOverlay.detOnlyOcrResult(
                                width = bitmap.width,
                                height = bitmap.height,
                                keptBoxes = debugDet.keptBoxes,
                                rosterBoxes = debugDet.sourceMembers
                            )
                            val mergedRegions = withContext(Dispatchers.Default) {
                                try {
                                    TextRegionMerger.enableDebugLogging(true)
                                    PPOcrPostProcessing.runTextLineMerge(
                                        context, ocrResult, bitmap.width, bitmap.height,
                                        textDirection = reqConfig.textDirection, source = bitmap
                                    )
                                } finally {
                                    TextRegionMerger.enableDebugLogging(false)
                                }
                            }
                            debug.showBubbleBoundaryDebug(bitmap, mergedRegions, DetEngine.PP_OCR_V5, ocrResult.originalGeometries.firstNotNullOfOrNull { it?.source })
                        } else {
                            LogCollector.d(TAG, "PP-OCRv5 Debug Mode: 开始检测+识别")
                            val (recLang, hint) = PPOcrV5Engine.resolveRecLang(context, reqConfig.sourceLang)
                            if (hint != null) {
                                host.toast(hint, true)
                            }
                            // 非默认模型时提示
                            if (recLang != null && recLang != PPOcrV5Engine.RecLang.ZH && recLang != PPOcrV5Engine.RecLang.JA) {
                                host.toast(context.getString(R.string.toast_using_dedicated_model, recLang.code), false)
                            }
                            if (recLang != null) {
                                lateinit var debugDet: PPOcrDebugDetResult
                                val ocrResult = withContext(Dispatchers.IO) {
                                    PPOcrV5Engine.runOCR(context, bitmap, recLang, useDet = true,
                                        mangaSizeFilter = sizeFilter, onDetection = { debugDet = it })
                                }
                                val recDisc = ocrResult.recDebug
                                val scoreDisc = recDisc?.discardedReasons?.count { it == "score" } ?: 0
                                val contentDisc = recDisc?.discardedReasons?.count { it != "score" } ?: 0
                                LogCollector.d(TAG, "PP-OCRv5 Debug Mode: det=${ocrResult.boxes.size}, rec=${ocrResult.texts.size}, det丢弃=${debugDet.discardedBoxes.size}, 识别丢弃=$scoreDisc, 内容丢弃=$contentDisc")
                                // 原始识别详情
                                for (i in ocrResult.texts.indices) {
                                    val text = ocrResult.texts[i]
                                    val score = ocrResult.scores.getOrElse(i) { 0f }
                                    val box = ocrResult.boxes.getOrNull(i)
                                    if (box != null && box.size >= 8) {
                                        val topDx = box[2] - box[0]
                                        val topDy = box[3] - box[1]
                                        val leftDx = box[6] - box[0]
                                        val leftDy = box[7] - box[1]
                                        val topLen = kotlin.math.sqrt((topDx * topDx + topDy * topDy).toDouble()).toFloat()
                                        val leftLen = kotlin.math.sqrt((leftDx * leftDx + leftDy * leftDy).toDouble()).toFloat()
                                        var angle = kotlin.math.atan2(topDy, topDx) * 180f / Math.PI.toFloat()
                                        if (abs(angle) <= 3f) angle = 0f
                                        val isVertical = leftLen > topLen * 1.5f
                                        val fontSize = if (isVertical) topLen else leftLen
                                        val dirLabel = if (isVertical) "V" else "H"
                                        val angleStr = if (abs(angle) > 0.5f) "∠${String.format("%.1f°", angle)}" else "∠0°"
                                        val quadStr = "TL(${box[0].toInt()},${box[1].toInt()}) TR(${box[2].toInt()},${box[3].toInt()}) BR(${box[4].toInt()},${box[5].toInt()}) BL(${box[6].toInt()},${box[7].toInt()})"
                                        LogCollector.d(TAG, "PP-OCRv5 RAW[$i]: ${String.format("%.2f", score)} $dirLabel fs=${String.format("%.0f", fontSize)} $angleStr $quadStr \"$text\"")
                                    }
                                }
                                // 被丢弃选区详情
                                for (i in debugDet.discardedBoxes.indices) {
                                    val box = debugDet.discardedBoxes[i]
                                    val score = debugDet.discardedScores.getOrElse(i) { 0f }
                                    val reason = debugDet.discardedReasons.getOrElse(i) { "" }
                                    LogCollector.d(TAG, "PP-OCRv5 DISCARDED[$i]: ${String.format("%.2f", score)} [${box[0].toInt()},${box[1].toInt()}→${box[4].toInt()},${box[5].toInt()}] $reason")
                                }
                                // 识别/内容丢弃详情
                                if (recDisc != null) {
                                    for (i in recDisc.discardedBoxes.indices) {
                                        val box = recDisc.discardedBoxes[i]
                                        val score = recDisc.discardedScores.getOrElse(i) { 0f }
                                        val text = recDisc.discardedTexts.getOrElse(i) { "" }
                                        val reason = recDisc.discardedReasons.getOrElse(i) { "score" }
                                        val boxStr = "[${box[0].toInt()},${box[1].toInt()}→${box[4].toInt()},${box[5].toInt()}]"
                                        if (reason == "score") {
                                            LogCollector.d(TAG, "PP-OCRv5 REC_DISCARD[$i]: ${String.format("%.2f", score)}<thresh $boxStr \"${text.take(20)}\"")
                                        } else {
                                            LogCollector.d(TAG, "PP-OCRv5 CONTENT_DISCARD[$i]: $reason $boxStr \"${text.take(20)}\"")
                                        }
                                    }
                                }
                                // 运行 TextLineMerger 合并（debug 模式开详细判定日志）
                                val allMerged = withContext(Dispatchers.Default) {
                                    try {
                                        TextRegionMerger.enableDebugLogging(true)
                                        PPOcrPostProcessing.runTextLineMerge(context, ocrResult, bitmap.width, bitmap.height, textDirection = reqConfig.textDirection, source = bitmap)
                                    } finally {
                                        TextRegionMerger.enableDebugLogging(false)
                                    }
                                }
                                // 合并后内容过滤
                                val (mergedRegions, contentDiscarded) = PPOcrPostProcessing.filterMergedRegions(allMerged)
                                LogCollector.d(TAG, "PP-OCRv5 Debug Mode: merged=${allMerged.size}, 内容丢弃=${contentDiscarded.size}, 输出=${mergedRegions.size}")
                                // 合并区域详情
                                for ((idx, region) in mergedRegions.withIndex()) {
                                    val dirLabel = if (region.direction == TextDirection.VERTICAL_RL || region.direction == TextDirection.VERTICAL_LR) "竖排" else "横排"
                                    val r = region.rect
                                    val merged = region.texts.joinToString("｜")
                                    val angleStr = if (abs(region.angle) > 0.5f) " ∠${String.format("%.1f°", region.angle)}" else ""
                                    LogCollector.d(TAG, "PP-OCRv5 MERGED[$idx]: $dirLabel ×${region.texts.size}$angleStr fs=${String.format("%.0f", region.fontSize)} [${r.left},${r.top},${r.right},${r.bottom}] \"$merged\"")
                                }
                                // 内容丢弃详情
                                for ((region, reason) in contentDiscarded) {
                                    val text = region.texts.joinToString("")
                                    val r = region.rect
                                    LogCollector.d(TAG, "PP-OCRv5 CONTENT_DISCARD: $reason [${r.left},${r.top},${r.right},${r.bottom}] \"${text.take(20)}\"")
                                }
                                debug.showPPOcrV5DebugView(bitmap, ocrResult, mergedRegions, debugDet)
                            } else {
                                LogCollector.w(TAG, "PP-OCRv5 Debug Mode: 不支持的语言 ${reqConfig.sourceLang}")
                                host.toast(context.getString(R.string.toast_lang_unsupported_v5, reqConfig.sourceLang), true)
                            }
                        }
                    }
                }
                return
            }

            // 全局缓存检查（使用 256-bit 扩展哈希）
            isForceRefreshActive = forceRefresh
            if (!isForceRefreshActive) {
                val extHashesForCache = currentExtHashes
                    ?: PerceptualHash.computeExtended(pendingFullBitmap ?: bitmap, centerCrop = true)
                val map = processingMapping ?: return
                val isFullFrame = map.left == 0 && map.top == 0 && map.width == map.display.width && map.height == map.display.height
                val (curLeft, curTop) = if (isFullFrame) Pair(-1, -1) else Pair(map.left, map.top)
                val cached = cacheManager.findCacheExt(
                    extHashesForCache,
                    TranslationCacheManager.MODE_MANGA,
                    bitmap.width, bitmap.height,
                    curLeft, curTop,
                    sessionId,
                    sourceLang = reqConfig.sourceLang,
                    targetLang = reqConfig.targetLang,
                )
                val sameSource = cached?.resultBitmap?.let { cachedOriginal ->
                    withContext(Dispatchers.Default) {
                        val cachedCrop = cached.pageCache?.let { Rect(it.cropLeft, it.cropTop, it.cropRight, it.cropBottom) }
                        ScreenshotMapping.canReuseCoordinates(pendingFullBitmap ?: bitmap, cachedOriginal, cachedCrop, map.rect())
                    }
                } == true
                if (cached != null && cached.resultBitmap != null && sameSource) {
                    LogCollector.d(TAG, "processMangaScreenshot: 缓存命中, historyId=${cached.historyId}")
                    lastCachedHistoryId = cached.historyId
                    lastSavedTraceHistoryId = cached.historyId
                    trace.recordSpan(
                        com.moe.starflow.telemetry.TraceLane.CACHE,
                        com.moe.starflow.telemetry.TraceSpanKind.CACHE,
                        "pHash 缓存命中",
                        startMs = trace.elapsedNowMs(),
                        endMs = trace.elapsedNowMs(),
                        fn = "cacheManager.findMangaCache()",
                    )
                    lastCachedPHash = currentPHash
                    // 解析缓存的原文/译文列表供复制模式使用
                    val (originals, translations) = TranslationCacheUtils.readBubbleTexts(
                        cached.originalText, cached.translatedText, cached.bubbleRects)
                    // 从缓存数据重建 TranslatedBubble 列表（供原文模式 overlay 渲染）
                    val cachedBubbles = TranslationCacheUtils.rebuildBubblesFromCache(
                        originals, translations, cached.bubbleRects, config.fontSize, config.bgColor)
                    // 通过共享层渲染裁剪区域的译文 overlay（替代加载预渲染 JPEG）
                    // 仅新数据（有 bubbleRects）走实时渲染；旧数据回退到 imagePath
                    val rendered = if (cached.historyEntity != null && cached.pageCache != null
                        && !cached.bubbleRects.isNullOrBlank()) {
                        cacheManager.renderOverlay(
                            history = cached.historyEntity,
                            pageCache = cached.pageCache,
                            mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                            forFullImage = false,
                            // ⚠️ 必须用 getOverlayConfig：这里曾手写位置参数只传 5 个字段，
                            // 于是「译文替换表 / 重叠合并 / 对齐 / 字距行距 / 缓存标记」全部落默认值 ——
                            // 表现为同一页**缓存命中时看不到用户规则**，与刚翻完时不一致。
                            config = cacheManager.getOverlayConfig(prefs.getSharedPreferences())
                        )
                    } else null
                    val cachedSnapshot = cacheManager.loadEraseSnapshot(cached.historyId)
                    statusOverlay.showImmediate(context.getString(R.string.cache_hit))
                    host.setBallState(BallStateManager.State.Completed)
                    autoTranslateEngine.lastTranslatedHash = currentPHash
                    autoTranslateEngine.lastTranslatedTime = System.currentTimeMillis()
                    withContext(Dispatchers.Main) {
                        var renderedOwned = false
                        var cachedOwned = false
                        try {
                            if (translationCancelled) return@withContext
                            val overlay = host.overlay() ?: return@withContext
                            overlay.recordCachedFrame(
                                bubbles = cachedBubbles,
                                eraseSnapshot = cachedSnapshot,
                                source = bitmap,
                                bubbleRects = cached.bubbleRects,
                                originals = originals,
                                translations = translations,
                            )
                            // 若实时渲染成功，释放 buildCacheResult 加载的原图（不再需要）
                            if (rendered != null) {
                                cachedOwned = true
                                cached.resultBitmap.recycle()
                                renderedOwned = true
                                overlay.showResultOverlay(rendered, fromCache = true)
                            } else {
                                cachedOwned = true
                                overlay.showResultOverlay(cached.resultBitmap, fromCache = true)
                            }
                        } finally {
                            if (!renderedOwned) rendered?.takeUnless { it.isRecycled }?.recycle()
                            if (!cachedOwned) cached.resultBitmap.takeUnless { it.isRecycled }?.recycle()
                        }
                    }
                    trace.markTtfp()
                    traceStatus = com.moe.starflow.telemetry.TraceStatus.CACHE_HIT
                    return
                }
                // 坐标复用校验未通过时，降级到第二层（重新检测/OCR + 复用文本译文缓存）。
                if (cached != null) {
                    LogCollector.d(
                        TAG,
                        "processMangaScreenshot: pHash 命中 historyId=${cached.historyId} 但坐标复用校验未通过(hasBitmap=${cached.resultBitmap != null}, sameSource=$sameSource)，转入 OCR+文本缓存",
                    )
                }
                cached?.resultBitmap?.takeUnless { it.isRecycled }?.recycle()
            } else {
                LogCollector.d(TAG, "processMangaScreenshot: 强制刷新，跳过缓存")
                forceRefresh = false
            }

            // OcrLock: 保护 ONNX 模型的多线程访问（PP-OCRv5/manga-ocr 等单例引擎）
            hashSpan.end()
            val ocrToken = com.moe.starflow.manga.OcrLock.acquire(kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job], "manga screenshot OCR")
            if (ocrToken == 0L) {
                autoTranslateEngine.scheduleNextDetection(MangaAutoTranslateEngine.DETECT_INTERVAL_MS)
                isProcessing = false
                return
            }
            val ocrHeartbeat = com.moe.starflow.manga.OcrLock.startHeartbeat(ocrToken)
            val ocrLockHeld = java.util.concurrent.atomic.AtomicBoolean(true)
            val lockSpan = trace.beginSpan(
                com.moe.starflow.telemetry.TraceLane.LOCK,
                com.moe.starflow.telemetry.TraceSpanKind.LOCK,
                "OcrLock 截屏识别",
                lockState = "纯 OCR 持锁",
                fn = "OcrLock.acquire() -> releaseOcrLockOnce()",
            )
            fun releaseOcrLockOnce() {
                if (ocrLockHeld.compareAndSet(true, false)) {
                    ocrHeartbeat.cancel()
                    com.moe.starflow.manga.OcrLock.release(ocrToken)
                    lockSpan.end()
                }
            }
            var ocrTextBlocks: List<TextBlockInfo>
            var preDetectedRtBubbles: List<CroppedBubble>? = null
            try {
                // 分批渲染：在检测之前尝试分批流程；末批 OCR 结束立即回调提前释放 OcrLock 并异步预擦除。
                host.setBallState(BallStateManager.State.Processing)
                if (!TranslationExecutionMode.isOcrOnly(context)) {
                    when (val flowOutcome = incrementalTranslateFlow(
                        bitmap = bitmap,
                        requestConfig = reqConfig,
                        onAllOcrFinished = ::releaseOcrLockOnce,
                        onPreEraseJob = { job -> activePreEraseJob = job },
                        traceRecorder = trace,
                    )) {
                        is IncrementalFlowOutcome.Handled -> {
                            traceStatus = if (flowOutcome.hasPartialFailure) {
                                com.moe.starflow.telemetry.TraceStatus.PARTIAL
                            } else {
                                com.moe.starflow.telemetry.TraceStatus.SUCCESS
                            }
                            LogCollector.d(TAG, "processMangaScreenshot: 分批渲染完成，跳过原有流程")
                            return
                        }
                        is IncrementalFlowOutcome.ReuseDetected -> {
                            preDetectedRtBubbles = flowOutcome.bubbles
                            LogCollector.d(TAG, "processMangaScreenshot: 复用分批检测的 ${flowOutcome.bubbles.size} 个气泡，跳过重复 RT-DETR 检测")
                        }
                        IncrementalFlowOutcome.NotApplicable -> Unit
                    }
                }
                LogCollector.d(TAG, "processMangaScreenshot: 分批渲染未触发，走原有流程")
                // 确保选中的模型已初始化
                when (reqConfig.detEngine) {
                    DetEngine.MLKIT -> {}
                    DetEngine.RT_DETR_V2 -> engineManager.initRTDetrV2IfNeeded()
                    DetEngine.PP_OCR_V5 -> engineManager.initPPOcrV5IfNeeded()
                    DetEngine.PP_OCR_V6 -> engineManager.initPPOcrV6IfNeeded()
                }
                when (reqConfig.ocrEngine) {
                    OcrEngine.MLKit -> {}
                    OcrEngine.MangaOcr -> engineManager.ensureMangaOcrInitialized()
                    OcrEngine.PPOcrV5 -> engineManager.initPPOcrV5IfNeeded()
                    OcrEngine.PPOcrV6 -> engineManager.initPPOcrV6IfNeeded()
                }

                // Step 1: 文字检测 + 识别
                host.progress(context.getString(R.string.text_recognizing))
                val (ppRecLang, ppHint) = if (reqConfig.ocrEngine == OcrEngine.PPOcrV5 || reqConfig.detEngine == DetEngine.PP_OCR_V5) {
                    PPOcrV5Engine.resolveRecLang(context, reqConfig.sourceLang)
                } else {
                    // 非 PP-OCRv5 引擎：没有「专用 rec 模型」，不计算也不提示。
                    // ⚠️ 之前用 Pair(getRecLang(sourceLang), null) 导致 ML Kit/V6 也在源语言为 en/ko/ru 时
                    // 误弹出「使用专用识别模型: rec_en」（该提示仅 PP-OCRv5 特有）。
                    Pair(null, null)
                }
                if (ppHint != null) {
                    host.toast(ppHint, true)
                }
                // 非默认模型时提示
                if (ppRecLang != null && ppRecLang != PPOcrV5Engine.RecLang.ZH && ppRecLang != PPOcrV5Engine.RecLang.JA) {
                    host.toast(context.getString(R.string.toast_using_dedicated_model, ppRecLang.code), false)
                }
                LogCollector.d(TAG, "Step 1 配置: detEngine=${reqConfig.detEngine}, ocrEngine=${reqConfig.ocrEngine}, sourceLang=${reqConfig.sourceLang}" +
                    if (reqConfig.ocrEngine == OcrEngine.PPOcrV5 || reqConfig.detEngine == DetEngine.PP_OCR_V5) ", PP-recModel=${ppRecLang?.code ?: "不支持"}" else "")
                val ocrSpan = trace.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.OCR,
                    com.moe.starflow.telemetry.TraceSpanKind.OCR,
                    if (preDetectedRtBubbles != null) "复用 RT 裁剪 REC" else "整屏 OCR (${reqConfig.detEngine.name})",
                    lockState = "OcrLock",
                    fn = if (preDetectedRtBubbles != null) "DetectionBridge.recognizeCroppedBubbles()" else "DetectionBridge.detectWith*()",
                )
                ocrTextBlocks = try {
                    withContext(Dispatchers.IO) {
                        val reused = preDetectedRtBubbles
                        if (reused != null) {
                            preDetectedRtBubbles = null
                            try {
                                DetectionBridge.recognizeCroppedBubbles(reused, reqConfig.sourceLang, reqConfig.rtTextDirection)
                            } catch (e: Throwable) {
                                reused.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
                                throw e
                            }
                        } else when (reqConfig.detEngine) {
                            DetEngine.MLKIT -> {
                                LogCollector.d(TAG, "使用 ML Kit(检测+识别), lang=${reqConfig.sourceLang}")
                                OCRBridge.recognizeWithLocation(reqConfig.sourceLang, bitmap)
                            }
                            DetEngine.RT_DETR_V2 -> {
                                LogCollector.d(TAG, "使用 RT-DETR-V2(检测) + MangaOcr(识别), lang=${reqConfig.sourceLang}, rtDirection=${reqConfig.rtTextDirection}")
                                DetectionBridge.detectWithRTDetrV2(bitmap, reqConfig.sourceLang, context, reqConfig.keepTextFree, reqConfig.rtTextDirection)
                            }
                            DetEngine.PP_OCR_V5 -> {
                                LogCollector.d(TAG, "使用 PP-OCRv5(独立det+cls+rec), lang=${reqConfig.sourceLang}, rec=${ppRecLang?.code}")
                                DetectionBridge.detectWithPPOcrV5(bitmap, reqConfig.sourceLang, context)
                            }
                            DetEngine.PP_OCR_V6 -> {
                                LogCollector.d(TAG, "使用 PP-OCRv6(独立det+cls+rec), lang=${reqConfig.sourceLang}")
                                DetectionBridge.detectWithPPOcrV6(bitmap, reqConfig.sourceLang, context)
                            }
                        }
                    }
                } finally {
                    ocrSpan.end()
                }
                LogCollector.d(TAG, "processMangaScreenshot: Step 1 - OCR done, found ${ocrTextBlocks.size} text blocks")
            } finally {
                preDetectedRtBubbles?.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
                preDetectedRtBubbles = null
                releaseOcrLockOnce()
            }

            // No text handling — outside OcrLock (early return if empty)
            if (ocrTextBlocks.isEmpty()) {
                LogCollector.d(TAG, "processMangaScreenshot: No text found, returning early")
                // ⚠️ 只**记录**待提示，不在这里发 —— finally 会调 host.stopProgress() →
                // statusOverlay.dismiss() **清空全部 chip**，在这里发会被几毫秒后的清屏吃掉，
                // 用户只能看到「检测中」然后什么都没了（本项目的已知坑）。见 finally。
                if (autoTranslateEngine.isAutoTranslating) {
                    consecutiveEmptyCount++
                    when {
                        // 连续过多次空 → 判定无有效内容/受保护区域，关掉自动翻译（否则一直空转）
                        consecutiveEmptyCount >= AUTO_EMPTY_ABORT_COUNT -> {
                            LogCollector.d(TAG, "processMangaScreenshot: 连续 $consecutiveEmptyCount 次空，关闭自动翻译")
                            consecutiveEmptyCount = 0
                            autoTranslateEngine.stop()
                            pendingEmptyNoticeRes = R.string.auto_translate_stop_no_text
                        }
                        consecutiveEmptyCount >= AUTO_EMPTY_NOTICE_AT -> {
                            LogCollector.d(TAG, "processMangaScreenshot: $consecutiveEmptyCount consecutive empty OCR — possible protected area")
                            pendingEmptyNoticeRes = R.string.no_text_found_protected
                        }
                    }
                } else {
                    // 手动翻译：每次都要有反馈（用户主动触发，哪怕是空也必须有回音）
                    pendingEmptyNoticeRes = R.string.no_text_found
                }
                return
            }
            // 有文字时重置连续空计数
            consecutiveEmptyCount = 0

            // Step 2: 气泡合并（自动/手动共用）
            // RT-DETR-V2 检测器直接输出气泡级结果，跳过后合并
            // PP-OCRv5 已在 detectWithPPOcrV5 内部用 TextLineMerger 合并，跳过后合并
            // MLKit 需要 BubbleDetector 把行级结果合并成气泡
            val needsPostMerge = reqConfig.detEngine == DetEngine.MLKIT
            val allBubbles = if (needsPostMerge) {
                LogCollector.d(TAG, "processMangaScreenshot: Step 2 - BubbleDetector 后合并")
                BubbleDetector.detectBubbles(ocrTextBlocks, reqConfig)
            } else {
                LogCollector.d(TAG, "processMangaScreenshot: Step 2 - 已前合并，跳过后合并")
                ocrTextBlocks.forEach { block ->
                    if (kotlin.math.abs(block.angle) > 0.5f) {
                        LogCollector.d(TAG, "BubbleRegion: angle=${block.angle}, cx=${block.centerX}, cy=${block.centerY}, text='${block.text.take(15)}'")
                    }
                }
                DetectionBridge.ocrToBubbleRegions(
                    ocrTextBlocks,
                    reqConfig.renderTextDirection
                )
            }
            LogCollector.d(TAG, "processMangaScreenshot: Step 2 - Detected ${allBubbles.size} bubbles")

            if (TranslationExecutionMode.isOcrOnly(context)) {
                // 仅 OCR：把原文作为 overlay 的显示文本，但保存记录时译文列保持为空。
                val ocrBubbles = allBubbles.map { b ->
                    val original = b.texts.map { TranslateUtils.cleanOcrText(it) }
                        .filter { it.isNotBlank() }.joinToString("")
                    TranslatedBubble(
                        rect = b.rect,
                        originalText = original,
                        translatedText = original,
                        backgroundColor = android.graphics.Color.TRANSPARENT,
                        fontSize = b.fontSize,
                        direction = b.direction,
                        angle = b.angle,
                        centerX = b.centerX,
                        centerY = b.centerY,
                        balloonRect = b.balloonRect,
                        originalGeometry = b.originalGeometry,
                    )
                }
                renderAndShowMergedOverlay(bitmap, ocrBubbles, allowErase = false, requestConfig = reqConfig)
                statusOverlay.showImmediate(context.getString(R.string.execution_ocr_only_done))
                host.setBallState(BallStateManager.State.Completed)
                autoTranslateEngine.lastTranslatedHash = currentPHash
                autoTranslateEngine.lastTranslatedTime = System.currentTimeMillis()
                trace.markTtfp()
                traceStatus = com.moe.starflow.telemetry.TraceStatus.OCR_ONLY
                return
            }

            // Step 3: 翻译（走文本缓存匹配，自动/手动均适用）
            LogCollector.d(TAG, "processMangaScreenshot: Step 3 - Translate ${allBubbles.size} bubbles")
            // BUGFIX (2026-07-06): 调翻译函数之前立刻切 Translating 图标（之前遗漏，自动模式从 Idle 直接到翻译完成）。
            host.setBallState(BallStateManager.State.Translating)
            // 流式局部结果仅在「分批渲染」开关开启时上屏。
            // 该开关同时管辖两种增量显示：PP 系列/RT+manga 的分两批、Hy-MT2 的逐句流式。
            // 关闭时 Hy-MT2 不再逐句冒出，而是一次性返回全部译文（与分批关闭时的行为一致）。
            val pageRequestMode = MangaRequestPolicy.pageRequestMode(prefs)
            val streamingOn = pageRequestMode == MangaPageRequestMode.PER_BUBBLE ||
                pageRequestMode == MangaPageRequestMode.SPLIT_TWO ||
                (pageRequestMode == MangaPageRequestMode.WHOLE_PAGE && MangaRequestPolicy.isStreamOutputEnabled(prefs.getSharedPreferences())) ||
                translatorText?.prefersSingleBatchStreaming == true
            val fallbackPipeline = batchPipeline(bitmap, reqConfig, traceRecorder = trace)
            // 云端等网期间同步预跑擦除规划（本地重计算引擎自动跳过，避免抢占解码 CPU）
            activePreEraseJob = launchFloatingPreEraseAsync(bitmap, allBubbles, trace)
            val newTranslatedBubbles = fallbackPipeline.translateWithCache(allBubbles) { partialBubbles ->
                if (streamingOn && partialBubbles.isNotEmpty()) {
                    trace.markTtfp()
                    launchPartialRender {
                        renderAndShowMergedOverlay(
                            bitmap,
                            partialBubbles,
                            saveCache = false,
                            showCopyButton = false,
                            requestConfig = reqConfig,
                        )
                    }
                }
            }
            LogCollector.d(TAG, "processMangaScreenshot: Step 3 - done, got ${newTranslatedBubbles.size} results")

            // Step 4: 合并已缓存翻译 + 新翻译，渲染 overlay（复用等网期预计算擦除结果）
            LogCollector.d(TAG, "processMangaScreenshot: Step 4 - Rendering merged overlay")
            val precomputedErase = activePreEraseJob?.await()
            val renderSpan = trace.beginSpan(
                com.moe.starflow.telemetry.TraceLane.RENDER,
                com.moe.starflow.telemetry.TraceSpanKind.RENDER,
                "悬浮层渲染 + History 落库",
                fn = "renderAndShowMergedOverlay()",
            )
            try {
                renderAndShowMergedOverlay(
                    bitmap,
                    newTranslatedBubbles,
                    precomputedErase = precomputedErase,
                    requestConfig = reqConfig,
                )
            } finally {
                renderSpan.end()
            }
            trace.markTtfp()
            traceStatus = if (fallbackPipeline.partialFailureStats.failedCount > 0) {
                com.moe.starflow.telemetry.TraceStatus.PARTIAL
            } else {
                com.moe.starflow.telemetry.TraceStatus.SUCCESS
            }
            LogCollector.d(TAG, "processMangaScreenshot: Step 4 - DONE")
            val partialFailures = fallbackPipeline.partialFailureStats
            if (partialFailures.failedCount > 0) {
                trace.recordError(
                    lane = com.moe.starflow.telemetry.TraceLane.API,
                    label = "部分气泡失败 (${partialFailures.failedCount}泡)",
                    note = partialFailures.sampleError.orEmpty(),
                    fn = "fallbackPipeline.translateWithCache()",
                    stage = "API",
                )
                pendingPartialFailureNotice = TranslateUtils.formatPartialFailureNotice(
                    context, partialFailures.failedCount, partialFailures.sampleError
                )
            } else {
                statusOverlay.showImmediate(context.getString(R.string.translating_done))
            }
            host.setBallState(BallStateManager.State.Completed)

            // 更新区域缓存和 pHash
            autoTranslateEngine.lastTranslatedHash = currentPHash
            autoTranslateEngine.lastTranslatedTime = System.currentTimeMillis()
            if (autoTranslateEngine.isAutoTranslating) {
                // 翻译完成后用短间隔快速重新检测，响应翻页
                autoTranslateEngine.scheduleNextDetection(MangaAutoTranslateEngine.DETECT_INTERVAL_MS)
            }

        } catch (e: kotlinx.coroutines.CancellationException) {
            traceStatus = com.moe.starflow.telemetry.TraceStatus.CANCELLED
            throw e
        } catch (e: Exception) {
            traceStatus = com.moe.starflow.telemetry.TraceStatus.FAILED
            trace.recordError(
                lane = com.moe.starflow.telemetry.TraceLane.API,
                label = "截屏翻译异常",
                note = e.message ?: e.javaClass.simpleName,
                fn = "processMangaScreenshotCancellable()",
                stage = "API",
            )
            throw e
        } finally {
            hashSpan.end()
            // 先等所有流式渲染与异步预擦除协程退出再生成快照落库，既避免读取已 recycle 的截图 bitmap，也不丢在途 ERASE span
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Default) {
                runCatching { activePreEraseJob?.cancelAndJoin() }
                synchronized(streamingRenderJobs) { streamingRenderJobs.toList() }.forEach { runCatching { it.join() } }
            }
            streamingRenderJobs.clear()
            val finalTraceStatus = when {
                translationCancelled -> com.moe.starflow.telemetry.TraceStatus.CANCELLED
                else -> traceStatus
            }
            if (finalTraceStatus != null) {
                val savedId = lastSavedTraceHistoryId
                com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                    context,
                    trace.buildSnapshot(finalTraceStatus),
                    if (savedId > 0L) listOf(com.moe.starflow.telemetry.PipelineTraceKeys.history(savedId)) else emptyList(),
                )
            }
            bitmap.recycle()
            // 如果有独立的全屏 bitmap（不同于 OCR bitmap），一并释放
            if (pendingFullBitmap != null && pendingFullBitmap !== bitmap) {
                pendingFullBitmap!!.recycle()
            }
            pendingFullBitmap = null
            TranslationBusyRegistry.exit()
            // 自动翻译模式：确保 autoTranslateEngine.lastTranslatedHash 被更新，避免异常后状态机卡住
            if (autoTranslateEngine.isAutoTranslating && currentPHash != 0L) {
                autoTranslateEngine.lastTranslatedHash = currentPHash
                autoTranslateEngine.lastTranslatedTime = System.currentTimeMillis()
            }
            LogCollector.d(TAG, "processMangaScreenshot: FINALLY - dismissing progress, isProcessing=false")
            isProcessing = false
            host.stopProgress()
            // ⚠️ 必须在清屏**之后**：dismiss() 清空全部非 sticky chip，先发会被吃掉
            pendingEmptyNoticeRes?.let { statusOverlay.show(context.getString(it)) }
            pendingEmptyNoticeRes = null
            pendingPartialFailureNotice?.let { statusOverlay.showError(it, autoDismissMs = 5000L) }
            pendingPartialFailureNotice = null
        }
    }



    /**
     * 淘汰过旧的缓存区域。
     */

    /**
     * 合并已缓存翻译 + 新翻译，渲染并显示 overlay。
     * 跳开与新翻译重叠的缓存区域，避免重复覆盖。
     */
    /**
     * 流式渲染：渲染「当前已完成的」气泡并更新 overlay。
     * 窗口已在 → showResultOverlay 原地换图（不闪烁）；窗口未在 → 首次显示。
     */
    private suspend fun renderStreamingOverlay(original: Bitmap, newBubbles: List<TranslatedBubble>) {
        if (newBubbles.isEmpty() || translationCancelled) return
        val overlay = host.overlay() ?: return
        val renderEpoch = overlay.nextRenderEpoch()
        val resultBitmap = withContext(Dispatchers.Default) {
            if (translationCancelled || !overlay.isRenderEpochCurrent(renderEpoch)) return@withContext null
            OverlayRenderer.renderOverlay(
                original = original,
                regions = newBubbles,
                fontSize = config.fontSize,
                autoFit = config.autoFontSize,
                fontScale = config.fontScale,
                textColor = config.textColor,
                bgColor = config.bgColor,
                verticalDirection = config.renderTextDirection,   // RT-DETR 用 RT 渲染方向；PP 用竖排方向
                fontTypeface = OverlayRenderer.loadResultTypeface(context, prefs),
                showCacheMarker = prefs.getBoolean(com.moe.starflow.data.TranslationCacheManager.KEY_CACHE_MARKER, false),
                align = config.horizontalAlign,
                trackingRatio = config.trackingRatio,
                leadingRatio = config.leadingRatio,
                // 渲染阶段统一独立绘制 + OBB 防重叠求解
                mergeOverlap = false,
                allowOverlapDisplace = prefs.getBoolean(com.moe.starflow.data.TranslationCacheManager.KEY_OVERLAP_DISPLACE, false),
                bgCornerDp = MangaOverlayBgStyle.read(prefs.getSharedPreferences()).cornerDp.toFloat(),
                bgFeatherDp = MangaOverlayBgStyle.read(prefs.getSharedPreferences()).featherDp.toFloat(),
                // 译文替换表：渲染时套用（现读 → 下次渲染/截屏即生效，与上面几个渲染项同口径）
                replacementRules = TranslationTextRules.load(prefs.getSharedPreferences()),
                density = context.resources.displayMetrics.density,
                // 流式中间态不触发擦除/模型推理
                eraser = null
            )
        } ?: return
        withContext(Dispatchers.Main) {
            if (translationCancelled || !overlay.isRenderEpochCurrent(renderEpoch)) {
                resultBitmap.recycle()
                return@withContext
            }
            partialRenderShown = true
            overlay.showResultOverlay(resultBitmap, showCopyButton = false)
        }
    }

    /** 流式局部渲染：跟踪 Job，processMangaScreenshot 收尾 join，避免读取已 recycle 的截图 bitmap */
    private fun launchPartialRender(block: suspend () -> Unit) {
        val job = lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogCollector.e(TAG, "流式局部渲染失败", e)
            }
        }
        streamingRenderJobs.add(job)
        job.invokeOnCompletion { streamingRenderJobs.remove(job) }
    }

    private suspend fun renderAndShowMergedOverlay(
        original: Bitmap,
        newBubbles: List<TranslatedBubble>,
        saveCache: Boolean = true,
        isRetranslate: Boolean = false,
        historyIdToDelete: Long = 0,
        originalBitmap: Bitmap? = null,
        cropLeft: Int = 0,
        cropTop: Int = 0,
        cropRight: Int = 0,
        cropBottom: Int = 0,
        showCopyButton: Boolean = true, // 分批中间结果不显示复制按钮
        allowErase: Boolean = true,     // 仅 OCR 模式严禁触发擦除与 BubblePop
        precomputedErase: com.moe.starflow.manga.render.erase.PrecomputedErasePlan? = null,
        requestConfig: MangaModeConfig,
    ): com.moe.starflow.manga.render.erase.PersistedEraseSnapshot? {
        if (translationCancelled) {
            LogCollector.d(TAG, "renderAndShowMergedOverlay: 翻译已取消，跳过渲染")
            return null
        }
        if (newBubbles.isEmpty()) {
            LogCollector.d(TAG, "renderAndShowMergedOverlay: no content to render")
            return null
        }

        // 更新进度
        if (autoTranslateEngine.isAutoTranslating) {
            host.progress(context.getString(R.string.manga_translating))
        }

        val overlay = host.overlay() ?: return null
        val renderEpoch = overlay.nextRenderEpoch()
        // 终稿（showCopyButton=true）正常计算并持久化擦除快照；
        // 半成品预览（showCopyButton=false）与阅读器统一口径：仅在 BubblePop 掩膜已命中缓存时做零推理内存预览，避免双 ONNX 抢核。
        val renderRequest=kotlinx.coroutines.currentCoroutineContext()
        var computedSnapshot: com.moe.starflow.manga.render.erase.PersistedEraseSnapshot? = null
        val resultBitmap = withContext(Dispatchers.Default) {
            val check = { renderRequest.ensureActive(); if (translationCancelled) throw CancellationException("Translation cancelled") }
            val sp = prefs.getSharedPreferences()
            if (allowErase) {
                val lockedEraseMode = com.moe.starflow.manga.render.erase.EraserFactory.effectiveModeFromPrefs(sp)
                val lockedBubbleModel = com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(sp)
                val shouldComputeErase = if (showCopyButton) {
                    lockedEraseMode != com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF
                } else {
                    lockedEraseMode != com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF &&
                        lockedBubbleModel &&
                        newBubbles.any { it.originalGeometry != null } &&
                        com.moe.starflow.manga.engine.BubblePopMaskDetector.hasCachedMask(context, original)
                }
                if (shouldComputeErase) {
                    val payloadTag = if (showCopyButton) "floating" else "floating-partial"
                    val pixelTag = "${original.width}x${original.height}:${original.generationId}"
                    val boundPrecomputed = if (showCopyButton && precomputedErase != null &&
                        precomputedErase.requestedEraseMode == lockedEraseMode &&
                        precomputedErase.bubbleModel == lockedBubbleModel &&
                        precomputedErase.sourceWidth == original.width &&
                        precomputedErase.sourceHeight == original.height
                    ) {
                        com.moe.starflow.manga.render.erase.EraseSnapshotPlanner.bindFinalBubbles(
                            precomputed = precomputedErase,
                            regions = newBubbles,
                            payloadHash = payloadTag,
                            pixelHash = pixelTag,
                        )
                    } else null
                    computedSnapshot = boundPrecomputed ?: com.moe.starflow.manga.render.erase.EraseSnapshotPlanner.compute(
                        context = context,
                        sourceBitmap = original,
                        regions = newBubbles,
                        eraseMode = lockedEraseMode,
                        bubbleModel = lockedBubbleModel,
                        payloadHash = payloadTag,
                        pixelHash = pixelTag,
                        pageKey = "floating:$pixelTag",
                        showToastOnFailure = showCopyButton,
                        check = check
                    )
                }
            }
            val precomputedPlan = computedSnapshot?.toErasePagePlan()
            val eraser = if (precomputedPlan != null && computedSnapshot != null) {
                com.moe.starflow.manga.render.erase.EraserFactory.fromMode(computedSnapshot!!.eraseMode)
            } else null
            OverlayRenderer.renderOverlay(
                original = original,
                regions = newBubbles,
                fontSize = config.fontSize,
                autoFit = config.autoFontSize,
                fontScale = config.fontScale,
                textColor = config.textColor,
                bgColor = config.bgColor,
                verticalDirection = config.renderTextDirection,   // RT-DETR 用 RT 渲染方向；PP 用竖排方向
                fontTypeface = OverlayRenderer.loadResultTypeface(context, prefs),
                showCacheMarker = prefs.getBoolean(com.moe.starflow.data.TranslationCacheManager.KEY_CACHE_MARKER, false),
                align = config.horizontalAlign,
                trackingRatio = config.trackingRatio,
                leadingRatio = config.leadingRatio,
                // 渲染阶段统一独立绘制 + OBB 防重叠求解
                mergeOverlap = false,
                allowOverlapDisplace = prefs.getBoolean(com.moe.starflow.data.TranslationCacheManager.KEY_OVERLAP_DISPLACE, false),
                bgCornerDp = MangaOverlayBgStyle.read(sp).cornerDp.toFloat(),
                bgFeatherDp = MangaOverlayBgStyle.read(sp).featherDp.toFloat(),
                // 译文替换表：渲染时套用（现读）
                replacementRules = TranslationTextRules.load(sp),
                density = context.resources.displayMetrics.density,
                eraser = eraser,
                eraseContext = if (allowErase && precomputedPlan != null) {
                    com.moe.starflow.manga.render.erase.EraseRenderContext(
                        original,
                        check = check,
                        precomputedPlan = precomputedPlan
                    )
                } else null
            )
        }

        // 显示
        val displayed = withContext(Dispatchers.Main) {
            if (translationCancelled || (!showCopyButton && !overlay.isRenderEpochCurrent(renderEpoch))) {
                resultBitmap.recycle()
                return@withContext false
            }
            // 有任何气泡渲染上屏（首批/流式）即标记部分结果已显示 → 之后再单击悬浮球/浮层走确认弹窗
            partialRenderShown = true
            if (!overlay.showResultOverlay(resultBitmap, showCopyButton = showCopyButton)) return@withContext false
            // 必须在 showResultOverlay 之后登记，因为 dismissResultOverlay 会清空当前结果
            overlay.recordShownFrame(
                bubbles = newBubbles,
                eraseSnapshot = computedSnapshot,
                source = original,
                // 半成品预览不覆盖已定稿的擦除快照（与搬家前的 if (showCopyButton) 一致）
                replaceEraseSnapshot = showCopyButton,
            )
            true
        }

        if (translationCancelled || !displayed) return computedSnapshot
        // 保存到缓存和历史（分批翻译时由 finalizeIncremental 统一保存，避免保存中间结果）
        if (saveCache && !translationCancelled) {
            try {
                val translatorName = host.translatorName()
                val ocrTexts = newBubbles.mapIndexed { i, b -> "[${i + 1}] ${b.originalText}" }.joinToString("\n")
                val ocrOnly = TranslationExecutionMode.isOcrOnly(context)
                val transTexts = if (ocrOnly) null else newBubbles.mapIndexed { i, b -> "[${i + 1}] ${b.translatedText}" }.joinToString("\n")
                LogCollector.d(TAG, "保存缓存: ${newBubbles.size} 个气泡")
                // 使用实际裁剪坐标（如果有 cropRect 或重翻）或全屏尺寸
                val saveOrigBmp = if (isRetranslate) originalBitmap else pendingFullBitmap
                val entryCropLeft: Int
                val entryCropTop: Int
                val entryCropRight: Int
                val entryCropBottom: Int
                if (isRetranslate) {
                    entryCropLeft = cropLeft
                    entryCropTop = cropTop
                    entryCropRight = cropRight
                    entryCropBottom = cropBottom
                } else {
                    val mapping = processingMapping ?: return computedSnapshot
                    entryCropLeft = mapping.left
                    entryCropTop = mapping.top
                    entryCropRight = mapping.right
                    entryCropBottom = mapping.bottom
                }
                val entry = CacheEntry(
                    type = TranslationCacheManager.MODE_MANGA,
                    sourceText = ocrTexts.ifEmpty { null },
                    translatedText = transTexts?.ifEmpty { null },
                    resultBitmap = resultBitmap.copy(resultBitmap.config ?: Bitmap.Config.ARGB_8888, false),
                    sourceLang = requestConfig.sourceLang,
                    targetLang = requestConfig.targetLang,
                    translatorName = translatorName,
                    pHash = (currentExtHashes?.getOrElse(0) { currentPHash }) ?: currentPHash,
                    pHash2 = currentExtHashes?.getOrElse(1) { 0L } ?: 0L,
                    pHash3 = currentExtHashes?.getOrElse(2) { 0L } ?: 0L,
                    pHash4 = currentExtHashes?.getOrElse(3) { 0L } ?: 0L,
                    sessionId = sessionId,
                    lastSessionId = sessionId,
                    isRetranslated = isRetranslate,
                    cropLeft = entryCropLeft,
                    cropTop = entryCropTop,
                    cropRight = entryCropRight,
                    cropBottom = entryCropBottom,
                    bubbleRects = if (newBubbles.isNotEmpty()) {
                        TranslationCacheUtils.serializeBubbleRects(newBubbles, includeTranslations = !ocrOnly)
                    } else null,
                    processingState = if (TranslationExecutionMode.isOcrOnly(context))
                        com.moe.starflow.data.HistoryEntity.PROCESS_OCR
                    else com.moe.starflow.data.HistoryEntity.PROCESS_TRANSLATED
                )
                val savedHistoryId = if (isRetranslate && historyIdToDelete > 0) {
                    cacheManager.refreshCache(historyIdToDelete, entry, originalBitmap = saveOrigBmp).also {
                        LogCollector.d(TAG, "重翻：替换旧缓存, historyId=$historyIdToDelete -> $it")
                    }
                } else if (isForceRefreshActive) {
                    val refreshId = if (currentPHash == lastCachedPHash) lastCachedHistoryId else 0L
                    cacheManager.refreshCache(refreshId, entry, originalBitmap = saveOrigBmp).also {
                        LogCollector.d(TAG, "强制刷新：替换旧缓存和历史, historyId=$refreshId -> $it")
                        lastCachedHistoryId = 0
                        lastCachedPHash = 0
                        isForceRefreshActive = false
                    }
                } else {
                    cacheManager.saveToCache(entry, originalBitmap = saveOrigBmp)
                }
                val snapToSave = computedSnapshot
                if (savedHistoryId > 0L) {
                    lastSavedTraceHistoryId = savedHistoryId
                }
                if (savedHistoryId > 0L && snapToSave != null) {
                    cacheManager.saveEraseSnapshot(savedHistoryId, snapToSave)
                }
            } catch (e: Exception) {
                LogCollector.e(TAG, "保存缓存失败", e)
            }
        }
        return computedSnapshot
    }
    /** 服务侧入口：OcrExecution 代次守卫包住整次编排；取消/新请求时原生侧也能收到停止信号。 */
    suspend fun process(
        bitmap: Bitmap,
        precomputedPHash: Long?,
        precomputedExtHashes: LongArray?,
        generation: Long,
    ) {
        withContext(OcrExecution.context { host.pipelineCancelled || generation != host.pipelineGeneration() }) {
            processMangaScreenshotCancellable(bitmap, precomputedPHash, precomputedExtHashes)
        }
    }
}