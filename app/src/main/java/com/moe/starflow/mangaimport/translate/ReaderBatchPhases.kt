package com.moe.starflow.mangaimport.translate

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.R
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.data.ImportedPageTranslationDao
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.manga.OcrLock
import com.moe.starflow.manga.TranslateUtils
import com.moe.starflow.manga.TranslationCancelledException
import com.moe.starflow.manga.TranslationCircuitBreaker
import com.moe.starflow.manga.config.MangaModeConfig
import com.moe.starflow.manga.config.MangaRequestPolicy
import com.moe.starflow.manga.config.RtTextDirection
import com.moe.starflow.manga.engine.DetectionBridge
import com.moe.starflow.manga.render.erase.EraseSnapshotPlanner
import com.moe.starflow.manga.render.erase.EraserFactory
import com.moe.starflow.manga.render.erase.PersistedEraseSnapshot
import com.moe.starflow.manga.render.erase.PrecomputedErasePlan
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.OcrEngine
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.mangaimport.data.ImportedManga
import com.moe.starflow.sr.SrSettings
import com.moe.starflow.telemetry.PipelineModule
import com.moe.starflow.telemetry.PipelineTraceKeys
import com.moe.starflow.telemetry.PipelineTraceRecorder
import com.moe.starflow.telemetry.PipelineTraceStore
import com.moe.starflow.telemetry.TraceGroupMeta
import com.moe.starflow.telemetry.TraceLane
import com.moe.starflow.telemetry.TraceRunKind
import com.moe.starflow.telemetry.TraceSpan
import com.moe.starflow.telemetry.TraceSpanKind
import com.moe.starflow.telemetry.TraceStatus
import com.moe.starflow.translate.ImageTextBlock
import com.moe.starflow.translate.ImageTranslationLog
import com.moe.starflow.translate.ImageTranslationPayload
import com.moe.starflow.translate.ImageTranslatorFactory
import com.moe.starflow.translate.TranslationPicAPI
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationStatusOverlay
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.isLocalHeavyEngine
import com.moe.starflow.utils.AppNotice
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.TraceLogContext
import com.moe.starflow.utils.TranslationBusyRegistry
import com.moe.starflow.utils.withTraceStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import translationapi.TranslatorFactory
import java.util.LinkedList
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume

private const val TAG = "ReaderTranslate"
private const val OCR_LOCK_WAIT_TIMEOUT_MS = 60_000L
private const val OCR_LOCK_POLL_MS = 50L

/**
 * 渲染载荷的不可变内容身份。值语义与控制器内部 `RenderPayload` 完全一致；
 * 这里单独声明是因为控制器持有类为 private，不能跨文件暴露。
 */
internal data class BatchRenderPayload(
    val source: String?,
    val translation: String?,
    val regions: String?,
)

/** 单页重试的一次性策略；消费后由宿主移除，重试结束时不得残留。 */
internal data class PageRetryPolicy(
    val forceReOcr: Boolean = false,
    val onlyFailedBubbles: Boolean = true,
)

/**
 * OCR 阶段的产物：页图 + 气泡（含识别文本）；若来自 STATE_PARTIAL 增量补翻则携带已保留的成功槽位。
 *
 * 作为同包 `internal class` 暴露，供 `ChapterJobRunner<PreparedPage>` 与控制器后续接线使用。
 */
internal class PreparedPage(
    val bitmap: Bitmap,
    val bubbles: List<BubbleRegion>,
    val det: DetEngine,
    val ocr: OcrEngine,
    val srcLang: String,
    val tgtLang: String,
    /** 图片模式产物；非空时 [bubbles] 必为空，普通 OCR 管线不会创建它。 */
    val image: ImageTranslationPayload? = null,
    val eraseEpoch: Long? = null,
    val ocrStartElapsedMs: Long = 0L,
    val ocrEndElapsedMs: Long = 0L,
    /** STATE_PARTIAL 仅补翻失败气泡时，保留原有已成功气泡及其在整页阅读顺序中的槽位。 */
    val preservedSlots: Map<Int, TranslatedBubble> = emptyMap(),
    val retrySlotIndices: List<Int> = emptyList(),
    val totalOriginalSlots: Int = 0,
) {
    val hasPreservedSucceeded: Boolean get() = preservedSlots.isNotEmpty()

    /**
     * 将本次重试结果（含成功与仍失败的气泡）按原始阅读顺序回填到整页气泡列表中。
     * 若本次并非部分补翻，直接原样返回 [attemptAll]。
     */
    fun mergeWithPreserved(attemptAll: List<TranslatedBubble>): List<TranslatedBubble> {
        if (preservedSlots.isEmpty() || totalOriginalSlots <= 0) return attemptAll
        val ordered = arrayOfNulls<TranslatedBubble>(totalOriginalSlots)
        for ((slotIdx, tb) in preservedSlots) {
            if (slotIdx in ordered.indices) ordered[slotIdx] = tb
        }
        val matched = BooleanArray(retrySlotIndices.size)
        for (tb in attemptAll) {
            var targetK = -1
            for (k in retrySlotIndices.indices) {
                if (!matched[k] && k < bubbles.size && bubbles[k].rect == tb.rect) {
                    targetK = k
                    break
                }
            }
            if (targetK < 0) {
                targetK = matched.indexOfFirst { !it }
            }
            if (targetK >= 0) {
                matched[targetK] = true
                val origSlot = retrySlotIndices[targetK]
                if (origSlot in ordered.indices) ordered[origSlot] = tb
            }
        }
        for (k in retrySlotIndices.indices) {
            if (!matched[k] && k < bubbles.size) {
                val b = bubbles[k]
                val origSlot = retrySlotIndices[k]
                if (origSlot in ordered.indices) {
                    ordered[origSlot] = TranslatedBubble(
                        rect = b.rect,
                        originalText = b.texts.map { TranslateUtils.cleanOcrText(it) }
                            .filter { it.isNotBlank() }.joinToString(""),
                        translatedText = "",
                        backgroundColor = Color.TRANSPARENT,
                        fontSize = b.fontSize,
                        direction = b.direction,
                        angle = b.angle,
                        centerX = b.centerX,
                        centerY = b.centerY,
                        originalGeometry = b.originalGeometry,
                        balloonRect = b.balloonRect,
                        failed = true,
                    )
                }
            }
        }
        return ordered.filterNotNull()
    }
}

/**
 * 阅读器两阶段翻译的 OCR/翻译阶段（从 `ReaderTranslationController` 迁出）。
 *
 * 本类只持有 [context] 与 [scope]，其余记录、缓存、擦除会话、UI 回调、超分组件全部经
 * [Host] 借用；位图所有权仍按原约定：
 * - OCR 阶段解码的 [PreparedPage.bitmap] 由 `translatePhase` 的 finally 回收；
 * - 预擦除与自动超分在读同一张图时必须先 `join` 再回收；
 * - 本类不关闭数据源、不清空缓存、不取消章节任务。
 *
 * 硬约束与原实现一致：`OcrLock` 全程心跳且实际退出前不释放；OCR 完成后翻译/API 失败
 * 采用 `preserveGeometry = true`；本地重计算引擎先超分后翻译且串行，云端引擎预擦除与
 * 请求重叠；`allowAutoSr` 只允许增量路径传 true，整章默认 false。
 */
internal class ReaderBatchPhases(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: Host,
) {

    /**
     * 控制器状态/回调桥。所有成员都只是转发，避免本组件反向依赖 Activity、
     * `ReaderPageSource` 或控制器的私有缓存 key。
     */
    interface Host {
        val manga: ImportedManga
        val mangaKey: String
        val dao: ImportedPageTranslationDao
        val rows: MutableStateFlow<Map<Int, ImportedPageTranslation>>
        val cacheManager: TranslationCacheManager
        val eraseSession: ReaderEraseSession
        val superResolution: ReaderSuperResolution
        val appPrefs: SharedPreferences
        val customPrefs: CustomPreference
        val foregroundOcrPages: MutableSet<Int>
        val textCache: ReaderTextCacheSupport
        val lastDet: DetEngine
        val lastOcr: OcrEngine
        val uiAttached: Boolean

        fun currentPage(): Int
        fun isWebtoonActive(): Boolean
        fun isPageVisibleOnScreen(page: Int): Boolean
        fun isOcrOnlyMode(): Boolean
        fun isImageMode(): Boolean
        fun imageTranslator(): TranslationPicAPI?
        fun sourcePageAvailable(page: Int): Boolean
        fun loadFull(page: Int): Bitmap?
        fun loadError(page: Int): String?
        fun chapterIndexForPage(page: Int): Int
        fun displayPageNumber(page: Int): Int
        fun contextHistoryForChapter(chapterIndex: Int): LinkedList<Pair<String, String>>
        fun traceMetaFor(pages: Collection<Int>, runKind: String): TraceGroupMeta

        /** 取出并移除该页的一次性重试策略（消费语义，调用后不得残留）。 */
        fun takePageRetryPolicy(page: Int): PageRetryPolicy
        fun stateOf(page: Int): Int

        /** 行写入后统一把版本号 +1（等价 `version.value += 1`）。 */
        fun bumpVersion()
        fun notifySlowApiIfNeeded(label: String, msg: String)
        fun onImageText(page: Int, text: String)
        fun onVisual()
        fun onPageVisual(page: Int)

        /** 只删除该页当前底图签名下的 PARTIAL 渲染 key。 */
        fun evictPartialRender(page: Int)

        /** 清 Webtoon 单槽半成品；仅当槽内页号匹配时移除。 */
        fun clearWebtoonPartial(page: Int)

        /** 该页当前行推导出的渲染内容身份；无行时为 null。 */
        fun payloadOf(page: Int): BatchRenderPayload?

        /** 按现有行字段保留载荷写状态；等价原 `upsertState`。 */
        suspend fun upsertState(page: Int, state: Int)

        /** 失败落库；`preserveGeometry = true` 时保留擦除几何与快照（OCR 已完成后的 API/翻译失败）。 */
        suspend fun fail(page: Int, code: String, message: String, preserveGeometry: Boolean = false)
        suspend fun preservePartialOnRetryFailure(page: Int, prep: PreparedPage, code: String, errMsg: String)
        fun restoredStateOnCancel(page: Int): Int

        /**
         * 渲染并写入分页译图缓存。`precomputedPayload == null` 表示由宿主按现有行推导载荷；
         * 非空时必须使用给定内容身份，避免重翻在途时命中旧载荷。
         */
        suspend fun renderPage(
            page: Int,
            bubbles: List<TranslatedBubble>,
            mode: TranslationCacheManager.OverlayMode,
            original: Bitmap,
            cfg: TranslationCacheManager.OverlayConfig,
            det: DetEngine,
            precomputedSnapshot: PersistedEraseSnapshot? = null,
            precomputedBubbleRects: String? = null,
            precomputedPayload: BatchRenderPayload? = null,
        )

        /**
         * 渲染并写入 Webtoon 译图缓存。[payload] 必须是本页刚落库/即将落库的内容身份；
         * 仅 OCR 上屏沿用 [payloadOf] 的当前值。
         */
        suspend fun renderWebtoon(
            page: Int,
            bubbles: List<TranslatedBubble>,
            mode: TranslationCacheManager.OverlayMode,
            fullSource: Bitmap?,
            cfg: TranslationCacheManager.OverlayConfig,
            det: DetEngine,
            payload: BatchRenderPayload?,
            precomputedSnapshot: PersistedEraseSnapshot? = null,
            precomputedBubbleRects: String? = null,
        )
    }

    /**
     * OCR 阶段的**入口**：只负责登记「OCR 有需求」这个窗口，真正的活在 [ocrPhaseLocked]。
     *
     * `OcrLock.beginOcrDemand()` / `endOcrDemand()` 必须成对，而 [ocrPhaseLocked] 里有十几处
     * `return`；包一层 `try/finally` 构造性保证配对。窗口只包 OCR 阶段，不包整章任务。
     */
    suspend fun ocrPhase(page: Int, trackForegroundPage: Boolean = false): PreparedPage? {
        val retryPolicy = host.takePageRetryPolicy(page)
        if (!host.sourcePageAvailable(page)) return null
        // 图片模式：整条本地 OCR/检测链路都不进入，直接走云端图片接口。
        if (host.isImageMode()) return imagePhase(page)
        // 翻译模式下已有 OCR / 部分译文载荷时，按本次重试策略直接复用（除非用户明确要求重新 OCR）。
        if (!host.isOcrOnlyMode()) {
            cachedPreparedPage(page, retryPolicy)?.let { return it }
        }
        val eraseEpoch = host.eraseSession.begin(page)
        val prep = run {
            OcrLock.beginOcrDemand()
            try {
                ocrPhaseLocked(page, trackForegroundPage, eraseEpoch)
            } finally {
                OcrLock.endOcrDemand()
            }
        } ?: return null
        // OCR 识别与 OcrLock 已全部释放：在锁外落盘 .bin 与写库，避免像素 SHA-256 与磁盘 IO 阻塞超分/下一识别
        try {
            withContext(NonCancellable) {
                saveOcrRecord(page, prep.bubbles, prep.srcLang, prep.tgtLang, prep.bitmap, eraseEpoch)
            }
        } catch (e: Exception) {
            LogCollector.w(TAG, "OCR 落库失败（保留内存产物继续翻译）page=$page: ${e.message}")
        }
        return prep
    }

    /** 从已保存的 OCR / 部分译文载荷恢复准备页，翻译时不再重新 OCR。 */
    suspend fun cachedPreparedPage(
        page: Int,
        policy: PageRetryPolicy = PageRetryPolicy(),
    ): PreparedPage? {
        if (policy.forceReOcr) return null
        if (!host.sourcePageAvailable(page)) return null
        val row = host.rows.value[page] ?: return null
        if (row.state != ImportedPageTranslation.STATE_OCR &&
            row.state != ImportedPageTranslation.STATE_FAILED &&
            row.state != ImportedPageTranslation.STATE_PARTIAL
        ) return null
        val allDecoded = PageTranslationCodec.fromOcrRow(
            row, host.appPrefs.getFloat("Manga_Font_Size", 16f), Color.TRANSPARENT
        ) ?: return null
        if (allDecoded.isEmpty()) return null
        val bitmap = host.loadFull(page) ?: return null
        val restoreContext = currentCoroutineContext()
        val attached = host.eraseSession.restore(page, row.bubbleRects, allDecoded, bitmap) {
            restoreContext.ensureActive()
        }
        fun toRegion(tb: TranslatedBubble) = BubbleRegion(
            rect = tb.rect,
            texts = listOf(tb.originalText),
            fontSize = tb.fontSize,
            direction = tb.direction,
            angle = tb.angle,
            centerX = tb.centerX,
            centerY = tb.centerY,
            balloonRect = tb.balloonRect,
            originalGeometry = tb.originalGeometry,
        )
        val srcLang = row.sourceLang ?: host.customPrefs.getString("Source_Language", "ja")
        val tgtLang = row.targetLang ?: host.customPrefs.getString("Target_Language", "zh")
        if (row.state == ImportedPageTranslation.STATE_PARTIAL && policy.onlyFailedBubbles) {
            val preservedSlots = LinkedHashMap<Int, TranslatedBubble>()
            val retryIndices = ArrayList<Int>()
            val retryRegions = ArrayList<BubbleRegion>()
            attached.forEachIndexed { idx, tb ->
                if (!tb.failed && tb.translatedText.isNotBlank()) {
                    preservedSlots[idx] = tb
                } else {
                    retryIndices += idx
                    retryRegions += toRegion(tb)
                }
            }
            if (retryRegions.isNotEmpty() && preservedSlots.isNotEmpty()) {
                return PreparedPage(
                    bitmap = bitmap,
                    bubbles = retryRegions,
                    det = host.lastDet,
                    ocr = host.lastOcr,
                    srcLang = srcLang,
                    tgtLang = tgtLang,
                    eraseEpoch = host.eraseSession.token(page),
                    preservedSlots = preservedSlots,
                    retrySlotIndices = retryIndices,
                    totalOriginalSlots = attached.size,
                )
            }
        }
        val allRegions = attached.map(::toRegion)
        return PreparedPage(
            bitmap = bitmap,
            bubbles = allRegions,
            det = host.lastDet,
            ocr = host.lastOcr,
            srcLang = srcLang,
            tgtLang = tgtLang,
            eraseEpoch = host.eraseSession.token(page),
        )
    }

    /** 把 OCR 气泡先保存成「原文态」记录；翻译完成后再原地替换为 SUCCESS。 */
    private suspend fun saveOcrRecord(
        page: Int,
        bubbles: List<BubbleRegion>,
        sourceLang: String,
        targetLang: String,
        source: Bitmap,
        eraseEpoch: Long,
    ) {
        val originals = bubbles.map { bubble ->
            TranslatedBubble(
                rect = bubble.rect,
                originalText = bubble.texts.map { TranslateUtils.cleanOcrText(it) }
                    .filter { it.isNotBlank() }.joinToString(""),
                translatedText = "",
                backgroundColor = Color.TRANSPARENT,
                fontSize = bubble.fontSize,
                direction = bubble.direction,
                angle = bubble.angle,
                centerX = bubble.centerX,
                centerY = bubble.centerY,
                balloonRect = bubble.balloonRect,
                originalGeometry = bubble.originalGeometry,
            )
        }
        val sourceText = PageTranslationCodec.sourceText(originals)
        val bubbleRects = PageTranslationCodec.bubbleRects(originals)
        host.eraseSession.commit(page, bubbleRects, originals, source, eraseEpoch)
        val old = host.rows.value[page]
        val row = ImportedPageTranslation(
            mangaId = host.manga.id,
            pageIndex = page,
            state = ImportedPageTranslation.STATE_OCR,
            sourceText = sourceText,
            translatedText = null,
            bubbleRects = bubbleRects,
            failCode = null,
            failMessage = null,
            updatedAtMs = System.currentTimeMillis(),
            mangaKey = host.mangaKey,
            translatorName = old?.translatorName,
            sourceLang = sourceLang,
            targetLang = targetLang,
        )
        host.rows.update { it + (page to row) }
        host.dao.upsert(row)
        host.bumpVersion()
    }

    internal suspend fun showOcrOnlyPageSafely(page: Int, prep: PreparedPage): Boolean {
        return try {
            showOcrOnlyPage(page, prep)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogCollector.e(TAG, "OCR 结果上屏失败 page=$page", e)
            withContext(NonCancellable) {
                runCatching {
                    host.fail(page, "OCR_DISPLAY_FAILED", e.message ?: context.getString(R.string.reader_translate_failed))
                }
            }
            false
        }
    }

    private suspend fun showOcrOnlyPage(page: Int, prep: PreparedPage): Boolean {
        if (prep.bubbles.isEmpty()) {
            if (!prep.bitmap.isRecycled) prep.bitmap.recycle()
            return false
        }
        val originals = prep.bubbles.map { bubble ->
            TranslatedBubble(
                rect = bubble.rect,
                originalText = bubble.texts.map { TranslateUtils.cleanOcrText(it) }
                    .filter { it.isNotBlank() }.joinToString(""),
                translatedText = "",
                backgroundColor = Color.TRANSPARENT,
                fontSize = bubble.fontSize,
                direction = bubble.direction,
                angle = bubble.angle,
                centerX = bubble.centerX,
                centerY = bubble.centerY,
                balloonRect = bubble.balloonRect,
                originalGeometry = bubble.originalGeometry,
            )
        }
        try {
            if (host.isWebtoonActive()) {
                val cfg = host.cacheManager.getOverlayConfig(host.appPrefs)
                host.renderWebtoon(
                    page = page,
                    bubbles = originals,
                    mode = TranslationCacheManager.OverlayMode.ORIGINAL,
                    fullSource = prep.bitmap,
                    cfg = cfg,
                    det = prep.det,
                    payload = host.payloadOf(page),
                )
                withContext(Dispatchers.Main) { host.onPageVisual(page) }
            } else if (page == host.currentPage()) {
                val cfg = host.cacheManager.getOverlayConfig(host.appPrefs)
                host.renderPage(
                    page, originals, TranslationCacheManager.OverlayMode.ORIGINAL, prep.bitmap, cfg, prep.det,
                )
                withContext(Dispatchers.Main) { host.onVisual() }
            }
        } finally {
            if (!prep.bitmap.isRecycled) prep.bitmap.recycle()
        }
        return true
    }

    /**
     * 等 OCR 引擎锁（带超时）。拿到 true；超时 false。
     *
     * ⚠️ 超时**必须**由调用方如实记账（记失败 + 日志）：静默跳过会让"进度在涨但什么都没翻"
     * 且完全没有线索（见 [ocrPhaseLocked] 的注释）。
     */
    private suspend fun acquireOcrLockWithWait(page: Int): Long {
        OcrLock.acquire(currentCoroutineContext()[Job], "reader OCR page=$page").let { if (it != 0L) return it }
        var waited = 0L
        while (waited < OCR_LOCK_WAIT_TIMEOUT_MS) {
            delay(OCR_LOCK_POLL_MS)
            waited += OCR_LOCK_POLL_MS
            OcrLock.acquire(currentCoroutineContext()[Job], "reader OCR page=$page").let { if (it != 0L) return it }
            if (waited % 5_000L < OCR_LOCK_POLL_MS) {
                LogCollector.d(TAG, "OCR 阶段：等待引擎锁 ${waited}ms（page=$page，持有 ${OcrLock.heldMs()}ms）")
            }
        }
        return 0L
    }

    /**
     * 图片模式准备阶段：加载页图 → 云端图片接口。不获取 `OcrLock`，也不初始化本地 OCR。
     * 失败/取消时自行回收位图；成功时位图交给 [translatePhase] 的 finally 回收。
     *
     * ⚠️ **同一宿主的图片请求必须保持串行**：取消用的是 `api.cancelTranslation()`（接口没有
     * 单个请求句柄）= **取消该实例上全部在飞请求**。现在手动/自动/增量/章节四条路径都在
     * “准备”阶段发出请求且是串行的，所以取消只会命中自己那一条；如果以后把图片请求改成
     * 并发 N（像文本翻译那样），必须先让每个请求持有自己的接口实例，否则取消一页会把别人的
     * 在飞请求一起掐掉 —— 而被掐的那条**不会回调**，等待方会永久挂起。
     */
    internal suspend fun imagePhase(page: Int): PreparedPage? {
        val bitmap = host.loadFull(page)
        if (bitmap == null) {
            val msg = host.loadError(page) ?: context.getString(R.string.reader_translate_load_failed)
            withContext(NonCancellable) { runCatching { host.fail(page, "PROCESS_EXCEPTION", msg) } }
            return null
        }
        val api = host.imageTranslator()
        if (api == null) {
            bitmap.recycle()
            ImageTranslationLog.configMissing(
                ImageTranslatorFactory.providerId(host.customPrefs),
                "reader page=$page",
                missing = "factory returned null（见 ImageTranslatorFactory 的同段日志）",
            )
            val msg = context.getString(R.string.image_translate_api_not_configured)
            withContext(NonCancellable) { runCatching { host.fail(page, "IMAGE_API_NOT_CONFIGURED", msg) } }
            return null
        }

        val srcLang = host.customPrefs.getString("Source_Language", "ja")
        val tgtLang = host.customPrefs.getString("Target_Language", "zh")
        TranslationBusyRegistry.enter()
        try {
            val result = suspendCancellableCoroutine<TranslationResult> { cont ->
                api.getTranslation(bitmap, srcLang, tgtLang, "reader page=$page") { outcome ->
                    if (cont.isActive) cont.resume(outcome)
                }
                cont.invokeOnCancellation { api.cancelTranslation() }
            }
            when (result) {
                is TranslationResult.Success -> {
                    val payload = result.image
                        ?: ImageTranslationPayload(blocks = emptyList(), text = result.translatedText)
                    val text = payload.text.ifBlank {
                        payload.blocks.joinToString("\n") { it.translatedText }
                    }
                    if (text.isBlank() && payload.blocks.isEmpty()) {
                        bitmap.recycle()
                        val msg = context.getString(R.string.image_translate_empty)
                        withContext(NonCancellable) { runCatching { host.fail(page, "IMAGE_EMPTY", msg) } }
                        return null
                    }
                    return PreparedPage(
                        bitmap = bitmap,
                        bubbles = emptyList(),
                        det = host.lastDet,
                        ocr = host.lastOcr,
                        srcLang = srcLang,
                        tgtLang = tgtLang,
                        image = if (payload.text.isBlank()) payload.copy(text = text) else payload,
                    )
                }
                is TranslationResult.Error -> {
                    bitmap.recycle()
                    // 失败详情已由 ImageTranslate 的 ✗ 行落盘（ctx 带页号）；这里只负责把行标失败
                    val msg = result.error.message ?: context.getString(R.string.image_translate_empty)
                    withContext(NonCancellable) {
                        runCatching { host.fail(page, "IMAGE_TRANSLATE_FAILED", msg) }
                    }
                    return null
                }
            }
        } catch (e: CancellationException) {
            if (!bitmap.isRecycled) bitmap.recycle()
            throw e
        } catch (e: Exception) {
            if (!bitmap.isRecycled) bitmap.recycle()
            LogCollector.e(TAG, "图片翻译异常 page=$page", e)
            withContext(NonCancellable) {
                runCatching {
                    host.fail(page, "PROCESS_EXCEPTION", e.message ?: context.getString(R.string.image_translate_empty))
                }
            }
            return null
        } finally {
            TranslationBusyRegistry.exit()
        }
    }

    private suspend fun ocrPhaseLocked(page: Int, trackForegroundPage: Boolean, eraseEpoch: Long): PreparedPage? {
        // 先在锁外从磁盘/压缩包解码全尺寸原图，避免磁盘 IO 白占全局 OcrLock 阻塞其他任务或自动超分。
        val bitmap = host.loadFull(page)
        if (bitmap == null) {
            val msg = host.loadError(page) ?: context.getString(R.string.reader_translate_load_failed)
            withContext(NonCancellable) { runCatching { host.fail(page, "PROCESS_EXCEPTION", msg) } }
            return null
        }
        // ⚠️ **等锁必须有超时，且超时要如实记账**（2026-09-28 用户报的"进度在涨、什么都没翻、
        // 正在翻译的卡片直接消失"就是这个静默 return null 造成的）：
        // 以前 `while (isRunning) delay()` 之后 `tryAcquire()` 一旦被别人抢先就**静默返回 null** ——
        // 这一页于是既不翻、也不记失败、连日志都没有，而流水线照样把它算作"已结算"（done+1）
        // → 面板上那一行消失、进度在涨、取消后"什么都没留下"。
        val ocrToken = try {
            acquireOcrLockWithWait(page)
        } catch (e: CancellationException) {
            if (!bitmap.isRecycled) bitmap.recycle()
            throw e
        }
        if (ocrToken == 0L) {
            if (!bitmap.isRecycled) bitmap.recycle()
            val msg = context.getString(R.string.reader_translate_ocr_busy)
            LogCollector.w(TAG, "OCR 阶段：等待引擎锁超时 page=$page（别的翻译一直占着）→ 本页记为失败")
            withContext(NonCancellable) { runCatching { host.fail(page, "PROCESS_EXCEPTION", msg) } }
            return null
        }
        // 识别调用可能超过 OcrLock 的 30s 自愈窗口；必须在整个锁区间持续心跳，
        // 否则下一页等待时会误判当前 PP-OCR 单例已失主并并发进入同一会话。
        val heartbeatJob = OcrLock.startHeartbeat(ocrToken)
        try {
            if (trackForegroundPage) {
                host.foregroundOcrPages += page
                withContext(NonCancellable + Dispatchers.Main) { host.onVisual() }
            }
            val (det, ocr) = try {
                // startHeartbeat 覆盖模型加载和后续 native OCR，避免长页识别触发 30s 锁自愈。
                TranslationEngineInit.ensureReady(context)
            } catch (e: CancellationException) {
                if (!bitmap.isRecycled) bitmap.recycle()
                throw e
            } catch (e: Exception) {
                if (!bitmap.isRecycled) bitmap.recycle()
                LogCollector.e(TAG, "engine init failed page=$page", e)
                val msg = context.getString(R.string.reader_translate_model_missing, e.message.orEmpty())
                withContext(NonCancellable) { runCatching { host.upsertState(page, ImportedPageTranslation.STATE_IDLE) } }
                // 失败原因落库，面板行里能看到
                withContext(NonCancellable) { runCatching { host.fail(page, "OCR_MODEL_MISSING", msg) } }
                return null
            }
            val srcLang = host.customPrefs.getString("Source_Language", "ja")
            val tgtLang = host.customPrefs.getString("Target_Language", "zh")
            val overlayConfig = host.cacheManager.getOverlayConfig(host.appPrefs)
            val rtDirection = RtTextDirection.load(host.appPrefs)
            return try {
                val ocrStartElapsed = android.os.SystemClock.elapsedRealtime()
                val blocks = DetectionBridge.runOCR(
                    bitmap, srcLang, det.value, ocr.value, context,
                    host.appPrefs.getBoolean(MangaModeConfig.KEY_KEEP_TEXT_FREE, true),
                    rtDirection,
                )
                val bubbles = DetectionBridge.ocrToBubbleRegions(
                    blocks, RtTextDirection.resolve(det, rtDirection, overlayConfig.textDirection)
                )
                val ocrEndElapsed = android.os.SystemClock.elapsedRealtime()
                val hasRecognizedText = bubbles.any { bubble ->
                    bubble.texts.any { TranslateUtils.cleanOcrText(it).isNotBlank() }
                }
                if (!hasRecognizedText) {
                    withContext(NonCancellable) {
                        host.fail(page, "OCR_EMPTY", context.getString(R.string.reader_translate_ocr_empty))
                    }
                    if (!bitmap.isRecycled) bitmap.recycle()
                    null
                } else {
                    PreparedPage(
                        bitmap, bubbles, det, ocr, srcLang, tgtLang,
                        eraseEpoch = eraseEpoch,
                        ocrStartElapsedMs = ocrStartElapsed,
                        ocrEndElapsedMs = ocrEndElapsed,
                    )
                }
            } catch (e: CancellationException) {
                // ⚠️ **取消不是失败**：掐流水线/退出时，正在 OCR 的这一页会被取消 ——
                // 若照 `catch (Exception)` 处理就会把它标成「失败」（面板上冒出一堆用户没见过的失败页，
                // 还得手动清）。取消就原样抛出：页留在原状态，任务按"未完成"结算。
                if (!bitmap.isRecycled) bitmap.recycle()
                throw e
            } catch (e: Exception) {
                if (!bitmap.isRecycled) bitmap.recycle()
                LogCollector.e(TAG, "OCR 阶段失败 page=$page", e)
                withContext(NonCancellable) {
                    runCatching { host.fail(page, "PROCESS_EXCEPTION", e.message ?: "OCR failed") }
                }
                null
            }
        } finally {
            if (trackForegroundPage) {
                host.foregroundOcrPages -= page
                withContext(NonCancellable + Dispatchers.Main) { host.onVisual() }
            }
            heartbeatJob.cancel()
            OcrLock.release(ocrToken)
        }
    }

    /**
     * 图片模式落库/上屏：有 blocks 就复用 OCR 那套气泡渲染与序列化；
     * 没有 blocks 就存“成功但无坐标”的行，当前页用文本弹窗展示。
     */
    private suspend fun applyImageTranslation(page: Int, prep: PreparedPage): Boolean {
        currentCoroutineContext().ensureActive()
        val payload = prep.image ?: return false
        val bubbles = payload.blocks.mapNotNull { it.toTranslatedBubble() }
        val sourceText: String?
        val translatedText: String
        val bubbleRects: String?
        if (bubbles.isNotEmpty()) {
            sourceText = PageTranslationCodec.sourceText(bubbles)
            translatedText = PageTranslationCodec.translatedText(bubbles)
            bubbleRects = PageTranslationCodec.bubbleRects(bubbles)
            if (!host.isWebtoonActive() && page == host.currentPage()) {
                val overlayConfig = host.cacheManager.getOverlayConfig(host.appPrefs)
                host.renderPage(
                    page,
                    bubbles,
                    TranslationCacheManager.OverlayMode.TRANSLATED,
                    prep.bitmap,
                    overlayConfig,
                    prep.det,
                )
            }
        } else {
            val plain = payload.text.ifBlank {
                payload.blocks.joinToString("\n") { it.translatedText }
            }
            if (plain.isBlank()) {
                host.fail(page, "IMAGE_EMPTY", context.getString(R.string.image_translate_empty))
                return false
            }
            sourceText = null
            translatedText = plain
            bubbleRects = null
            if (host.isPageVisibleOnScreen(page)) {
                withContext(Dispatchers.Main) { host.onImageText(page, plain) }
            }
        }
        currentCoroutineContext().ensureActive()

        val row = ImportedPageTranslation(
            mangaId = host.manga.id,
            pageIndex = page,
            state = ImportedPageTranslation.STATE_SUCCESS,
            sourceText = sourceText,
            translatedText = translatedText,
            bubbleRects = bubbleRects,
            failCode = null,
            failMessage = null,
            updatedAtMs = System.currentTimeMillis(),
            mangaKey = host.mangaKey,
            translatorName = ImageTranslatorFactory.label(context, host.customPrefs),
            sourceLang = prep.srcLang,
            targetLang = prep.tgtLang,
            ocrModel = "image",
        )
        host.rows.update { it + (page to row) }
        host.dao.upsert(row)
        host.bumpVersion()
        if (bubbles.isNotEmpty() && host.isWebtoonActive()) {
            val overlayConfig = host.cacheManager.getOverlayConfig(host.appPrefs)
            host.renderWebtoon(
                page = page,
                bubbles = bubbles,
                mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                fullSource = prep.bitmap,
                cfg = overlayConfig,
                det = prep.det,
                payload = BatchRenderPayload(row.sourceText, row.translatedText, row.bubbleRects),
            )
        }
        withContext(Dispatchers.Main) { host.onPageVisual(page) }
        // 只额外记「无坐标」这一跳：有坐标的成功由 ImageTranslate 的 ✓ 行覆盖，别每页刷三行
        if (bubbles.isEmpty()) {
            LogCollector.d(TAG, "图片翻译落库 page=$page textOnly=true chars=${translatedText.length}")
        }
        return true
    }

    private fun ImageTextBlock.toTranslatedBubble(): TranslatedBubble? {
        if (right <= left || bottom <= top) return null
        val translated = translatedText.ifBlank { sourceText }
        if (translated.isBlank()) return null
        return TranslatedBubble(
            rect = Rect(left, top, right, bottom),
            originalText = sourceText,
            translatedText = translated,
            backgroundColor = Color.TRANSPARENT,
            fontSize = fontSize.coerceAtLeast(1f),
            direction = if (vertical) TextDirection.VERTICAL_RL else TextDirection.HORIZONTAL,
        )
    }

    /**
     * 增量与整章批量共用的单页/多页合并翻译入口：
     * - 仅增量与整章路径走 [TranslateUtils.translateMultiPageBatch]，自带降级拆批 + 连续失败熔断 + 日志与状态栏提示；
     * - 单页或图片/仅OCR任务自动落回 [translatePhase]。
     */
    suspend fun translatePagesBatch(
        items: List<Pair<Int, PreparedPage>>,
        label: String,
        allowAutoSr: Boolean,
        externalTrace: PipelineTraceRecorder? = null,
    ): Map<Int, Boolean> {
        if (items.isEmpty()) return emptyMap()
        if (items.size == 1 || host.isOcrOnlyMode() || items.any { it.second.image != null }) {
            val res = LinkedHashMap<Int, Boolean>(items.size)
            for ((page, prep) in items) {
                res[page] = translatePhase(page, prep, label = label, allowAutoSr = allowAutoSr, externalTrace = externalTrace)
            }
            return res
        }

        val results = LinkedHashMap<Int, Boolean>(items.size)
        val srJobs = LinkedHashMap<Int, Job>()
        val preErasePlans = LinkedHashMap<Int, CompletableDeferred<PrecomputedErasePlan?>>()
        var batchPreEraseJob: Job? = null
        var translator: TranslationTextAPI? = null
        val startedAt = System.currentTimeMillis()
        val pagesLabel = items.joinToString(",") { "P${host.displayPageNumber(it.first)}" }
        val earliestOcrStart = items.map { it.second.ocrStartElapsedMs }.filter { it > 0L }.minOrNull()
        val ownsTrace = externalTrace == null
        val batchTrace = externalTrace ?: PipelineTraceRecorder(
            module = PipelineModule.MANGA_READER,
            mode = "${label}_BATCH_${items.size}",
            title = "$pagesLabel · $label ${items.size} 页合批",
            initialStartElapsedMs = earliestOcrStart,
            meta = host.traceMetaFor(
                items.map { it.first },
                if (label == "增量") TraceRunKind.AHEAD_WINDOW
                else TraceRunKind.CHAPTER_SEGMENT,
            ),
        )
        val savedTraceRef = AtomicReference<Deferred<Long>?>(null)
        for ((pIdx, prep) in items) {
            val pLabel = "P${host.displayPageNumber(pIdx)}"
            if (prep.ocrStartElapsedMs > 0L && prep.ocrEndElapsedMs >= prep.ocrStartElapsedMs) {
                batchTrace.recordElapsedSpan(
                    TraceLane.LOCK,
                    TraceSpanKind.LOCK,
                    "OcrLock $pLabel",
                    prep.ocrStartElapsedMs,
                    prep.ocrEndElapsedMs,
                    fn = "ocrPhaseLocked()",
                    pageLabel = pLabel,
                    stage = "OCR",
                )
                batchTrace.recordElapsedSpan(
                    TraceLane.OCR,
                    TraceSpanKind.OCR,
                    "$pLabel OCR (${prep.bubbles.size}泡)",
                    prep.ocrStartElapsedMs,
                    prep.ocrEndElapsedMs,
                    fn = "DetectionBridge.runOCR()",
                    pageLabel = pLabel,
                    stage = "OCR",
                )
            }
        }
        LogCollector.d(
            TAG,
            "$label 多页合批 [$pagesLabel] 开始：共 ${items.size} 页，总气泡=${items.sumOf { it.second.bubbles.size }}"
        )

        var batchCancelled = false
        try {
            val validItems = mutableListOf<Pair<Int, PreparedPage>>()
            for ((page, prep) in items) {
                if (!host.sourcePageAvailable(page)) {
                    results[page] = false
                    continue
                }
                if (prep.bubbles.isEmpty()) {
                    host.fail(page, "OCR_EMPTY", context.getString(R.string.reader_translate_ocr_empty))
                    results[page] = false
                    continue
                }
                host.upsertState(page, ImportedPageTranslation.STATE_TRANSLATING)
                host.evictPartialRender(page)
                host.clearWebtoonPartial(page)
                validItems += page to prep
            }
            if (validItems.isEmpty()) return results

            translator = TranslatorFactory.create(context, host.customPrefs, TranslatorFactory.Mode.MANGA)
            val activeTranslator = translator
            if (activeTranslator == null) {
                val msg = context.getString(R.string.reader_translate_api_not_configured)
                validItems.forEach { (page, prep) ->
                    if (prep.hasPreservedSucceeded) {
                        host.preservePartialOnRetryFailure(page, prep, "TRANSLATION_API_NOT_CONFIGURED", msg)
                    } else {
                        host.fail(page, "TRANSLATION_API_NOT_CONFIGURED", msg, preserveGeometry = true)
                    }
                    results[page] = false
                }
                return results
            }

            // 按页先查文本缓存（精确/模糊，按语向与引擎/配置作用域隔离），未命中的气泡才打包进多页 AI 请求；保留原阅读顺序
            val partitionsByPage = LinkedHashMap<Int, ReaderTextCacheSupport.TextCachePartition>(validItems.size)
            val scopeKeysByPage = HashMap<Int, String>(validItems.size)
            val apiInputs = mutableListOf<TranslateUtils.PageBubbleInput>()
            for ((page, prep) in validItems) {
                val scopeKey = host.textCache.textCacheScopeKey(prep.srcLang, prep.tgtLang, activeTranslator)
                scopeKeysByPage[page] = scopeKey
                val partition = host.textCache.partitionWithTextCache(prep.bubbles, scopeKey)
                partitionsByPage[page] = partition
                if (partition.needApiBubbles.isNotEmpty()) {
                    apiInputs += TranslateUtils.PageBubbleInput(
                        pageIndex = page,
                        bubbles = partition.needApiBubbles,
                        displayPageNumber = host.displayPageNumber(page),
                    )
                }
            }

            val lockedEraseMode = EraserFactory.effectiveModeFromPrefs(host.appPrefs)
            val lockedBubbleModel = EraserFactory.isBubbleMaskModelEnabled(host.appPrefs)
            val isLocalHeavy = activeTranslator.isLocalHeavyEngine()
            batchTrace.engineSummary = listOf(
                validItems.first().second.ocr.name,
                activeTranslator.effectiveEngineName,
                if (lockedEraseMode != EraserFactory.MODE_OFF) "擦除" else "",
                if (allowAutoSr) "SR" else "",
            ).filter { it.isNotBlank() }.joinToString(" · ")
            fun attachBatchSrTrace(pageIdx: Int): (Long, Long) -> Unit = { srS, srE ->
                val span = TraceSpan(
                    lane = TraceLane.SR,
                    kind = TraceSpanKind.SR,
                    label = "P${host.displayPageNumber(pageIdx)} 自动超分",
                    startMs = (srS - batchTrace.startElapsedMs).coerceAtLeast(0L),
                    endMs = (srE - batchTrace.startElapsedMs).coerceAtLeast((srS - batchTrace.startElapsedMs).coerceAtLeast(0L)),
                    fn = "startAutoSrAfterJob()",
                )
                val saved = savedTraceRef.get()
                if (saved != null) {
                    PipelineTraceStore.appendLateSpanAsync(context, saved, span)
                } else {
                    batchTrace.recordElapsedSpan(span.lane, span.kind, span.label, srS, srE, fn = span.fn)
                }
            }
            if (isLocalHeavy) {
                // 本地重计算引擎：先跑完自动超分再跑本地翻译，且不与翻译并发预擦除
                if (allowAutoSr) {
                    for ((page, prep) in validItems) {
                        startAutoSrAfterJob(page, prep.bitmap, null, attachBatchSrTrace(page))?.let { srJobs[page] = it }
                    }
                    srJobs.values.forEach { it.join() }
                }
            } else {
                // 云端引擎：在多页大包 API 等待期内顺序预跑各页擦除规划，全部预擦除结束后再起自动超分（保译文 0ms 上屏、CPU 零争抢）
                val needPreErase = lockedEraseMode != EraserFactory.MODE_OFF &&
                    apiInputs.isNotEmpty()
                if (needPreErase) {
                    for ((page, _) in validItems) {
                        preErasePlans[page] = CompletableDeferred()
                    }
                    val preTraceCtx = currentCoroutineContext()[TraceLogContext] ?: EmptyCoroutineContext
                    batchPreEraseJob = scope.launch(Dispatchers.Default + preTraceCtx) {
                        val ctx = currentCoroutineContext()
                        try {
                            for ((page, prep) in validItems) {
                                if (!isActive) break
                                val preSpan = batchTrace.beginSpan(
                                    TraceLane.ERASE,
                                    TraceSpanKind.ERASE,
                                    "P${host.displayPageNumber(page)} 批内预擦除",
                                    lockState = "藏进大包 RTT",
                                    fn = "precomputeFromOcr()",
                                )
                                val plan = try {
                                    if (!prep.hasPreservedSucceeded && prep.eraseEpoch != null && !prep.bitmap.isRecycled) {
                                        runCatching {
                                            EraseSnapshotPlanner.precomputeFromOcr(
                                                context = context,
                                                sourceBitmap = prep.bitmap,
                                                ocrBubbles = prep.bubbles,
                                                eraseMode = lockedEraseMode,
                                                bubbleModel = lockedBubbleModel,
                                                pageKey = "reader-pre:${host.mangaKey}:page=$page",
                                                check = { ctx.ensureActive() },
                                            )
                                        }.onFailure { err ->
                                            if (err is CancellationException) throw err
                                            LogCollector.w(TAG, "多页异步预擦除失败 page=$page: ${err.javaClass.simpleName}")
                                        }.getOrNull()
                                    } else null
                                } finally {
                                    preSpan.end()
                                }
                                preErasePlans[page]?.complete(plan)
                            }
                        } finally {
                            preErasePlans.values.forEach { if (!it.isCompleted) it.complete(null) }
                        }
                    }
                    if (allowAutoSr) {
                        val preJob = batchPreEraseJob
                        for ((page, prep) in validItems) {
                            startAutoSrAfterJob(page, prep.bitmap, preJob, attachBatchSrTrace(page))?.let { srJobs[page] = it }
                        }
                    }
                } else if (allowAutoSr) {
                    for ((page, prep) in validItems) {
                        startAutoSrAfterJob(page, prep.bitmap, null, attachBatchSrTrace(page))?.let { srJobs[page] = it }
                    }
                }
            }

            val firstPrep = validItems.first().second
            val contextEnabled = host.appPrefs.getBoolean("game_context_enabled", false)
            val batchCoroutineContext = currentCoroutineContext()
            val outcomesByPage = if (apiInputs.isNotEmpty()) {
                // 按章节隔离上下文与多页请求：不同章节绝不共用同一个上下文历史，增量跨章边界也自然拆开
                val groupedByChapter = apiInputs.groupBy { host.chapterIndexForPage(it.pageIndex) }
                val merged = LinkedHashMap<Int, TranslateUtils.PageBatchOutcome>(apiInputs.size)
                for ((chIdx, chInputs) in groupedByChapter) {
                    val chHistory = host.contextHistoryForChapter(chIdx)
                    val apiSpan = batchTrace.beginSpan(
                        TraceLane.API,
                        TraceSpanKind.API,
                        "${chInputs.size} 页合批 API",
                        lockState = if (contextEnabled) "按章上下文" else "无上下文",
                        fn = "TranslateUtils.translateMultiPageBatch()",
                    )
                    batchTrace.incrementApiCalls(1)
                    val batchOutcomes = try {
                        withTraceStage("API") {
                            TranslateUtils.translateMultiPageBatch(
                                translator = activeTranslator,
                                pages = chInputs,
                                sourceLang = firstPrep.srcLang,
                                targetLang = firstPrep.tgtLang,
                                prefs = host.customPrefs,
                                contextHistory = chHistory,
                                forceContext = contextEnabled,
                                isCancelled = { !batchCoroutineContext.isActive },
                                circuitBreaker = TranslationCircuitBreaker(),
                                fallbackMode = MangaRequestPolicy.effectiveBatchFallbackMode(host.appPrefs, activeTranslator),
                                onDegradeNotice = { notice ->
                                    LogCollector.w(TAG, "$label 降级提示：$notice")
                                    if (host.uiAttached) AppNotice.show(context, notice, AppNotice.Style.BRIEF_ERROR)
                                },
                                onPhase = { msg ->
                                    host.notifySlowApiIfNeeded(label, msg)
                                },
                                onTraceEvent = { ev ->
                                    when (ev) {
                                        is TranslateUtils.BatchTraceEvent.MultiPageError -> {
                                            batchTrace.recordElapsedSpan(
                                                lane = TraceLane.API,
                                                kind = TraceSpanKind.ERROR,
                                                label = "合批失败 ${ev.kind.name}",
                                                startElapsed = ev.startElapsedMs,
                                                endElapsed = ev.endElapsedMs,
                                                fn = "translateMultiPageBatch()",
                                                note = "${ev.pagesLabel}: ${ev.message}",
                                                stage = "API",
                                            )
                                        }
                                        is TranslateUtils.BatchTraceEvent.DegradeToSinglePage -> {
                                            batchTrace.recordFallback(
                                                lane = TraceLane.API,
                                                label = if (ev.parallel) "拆单页重试(2并发)" else "拆单页重试(串行)",
                                                note = "${ev.pagesLabel}: ${ev.reason}",
                                                fn = "translateMultiPageBatch()",
                                                stage = "FALLBACK",
                                            )
                                        }
                                        is TranslateUtils.BatchTraceEvent.SinglePageAttempt -> {
                                            if (ev.isFallback || !ev.ok) {
                                                batchTrace.incrementApiCalls(1)
                                                val pLbl = "P${ev.displayPage}"
                                                batchTrace.recordElapsedSpan(
                                                    lane = TraceLane.API,
                                                    kind = if (ev.ok) TraceSpanKind.FALLBACK else TraceSpanKind.ERROR,
                                                    label = if (ev.ok) "降级单页 $pLbl ✓" else "单页 $pLbl 失败",
                                                    startElapsed = ev.startElapsedMs,
                                                    endElapsed = ev.endElapsedMs,
                                                    fn = "translateBubblesBatch($pLbl)",
                                                    note = ev.message,
                                                    pageLabel = pLbl,
                                                    stage = if (ev.ok) "FALLBACK" else "API",
                                                )
                                            }
                                        }
                                        is TranslateUtils.BatchTraceEvent.PerBubbleFallback -> {
                                            batchTrace.incrementApiCalls(ev.bubbleCount)
                                            val pLbl = "P${ev.displayPage}"
                                            val okCnt = (ev.bubbleCount - ev.failedCount).coerceAtLeast(0)
                                            batchTrace.recordElapsedSpan(
                                                lane = TraceLane.API,
                                                kind = if (ev.failedCount == 0) TraceSpanKind.FALLBACK else TraceSpanKind.ERROR,
                                                label = "$pLbl 逐气泡 $okCnt/${ev.bubbleCount}",
                                                startElapsed = ev.startElapsedMs,
                                                endElapsed = ev.endElapsedMs,
                                                fn = "translateBubblesSequential($pLbl)",
                                                note = if (ev.failedCount > 0) "失败 ${ev.failedCount} 泡: ${ev.sampleError}" else "逐气泡全部恢复",
                                                pageLabel = pLbl,
                                                stage = "FALLBACK",
                                            )
                                        }
                                        is TranslateUtils.BatchTraceEvent.CircuitBreakerTripped -> {
                                            batchTrace.markBreaker(
                                                reason = ev.reason,
                                                atMs = (ev.atElapsedMs - batchTrace.startElapsedMs).coerceAtLeast(0L),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    } finally {
                        apiSpan.end()
                    }
                    batchTrace.markTtfp()
                    batchOutcomes.forEach { merged[it.pageIndex] = it }
                }
                merged
            } else {
                emptyMap()
            }

            val overlayConfig = host.cacheManager.getOverlayConfig(host.appPrefs)
            val partialPages = HashSet<Int>()

            for ((page, prep) in validItems) {
                currentCoroutineContext().ensureActive()
                val outcome = outcomesByPage[page]
                val partition = partitionsByPage[page]
                val apiFailedWithError = outcome?.error != null
                val apiErrorMsg = outcome?.error?.message ?: context.getString(R.string.reader_translate_empty)
                if (apiFailedWithError && partition?.cachedSlots.isNullOrEmpty()) {
                    if (prep.hasPreservedSucceeded) {
                        host.preservePartialOnRetryFailure(page, prep, "PROCESS_EXCEPTION", apiErrorMsg)
                        partialPages += page
                    } else {
                        host.fail(page, "PROCESS_EXCEPTION", apiErrorMsg, preserveGeometry = true)
                    }
                    results[page] = false
                    continue
                }
                val fresh = if (apiFailedWithError) emptyList() else outcome?.translated.orEmpty()
                host.textCache.recordFreshTextCache(
                    fresh,
                    scopeKeysByPage[page]
                        ?: host.textCache.textCacheScopeKey(prep.srcLang, prep.tgtLang, activeTranslator),
                )
                val freshFailed = if (apiFailedWithError) {
                    regionsToFailedBubbles(partition?.needApiBubbles.orEmpty())
                } else {
                    outcome?.partialFailure?.failedBubbles.orEmpty()
                }
                val attemptMerged = partition?.mergeInReadingOrder(fresh + freshFailed) ?: (fresh + freshFailed)
                val allBubbles = prep.mergeWithPreserved(attemptMerged)
                val okBubbles = allBubbles.filter { !it.failed && it.translatedText.isNotBlank() }
                val failedBubbles = allBubbles.filter { it.failed || it.translatedText.isBlank() }
                if (okBubbles.isEmpty()) {
                    val errMsg = context.getString(R.string.reader_translate_empty)
                    host.fail(page, "TRANSLATE_EMPTY", errMsg, preserveGeometry = true)
                    results[page] = false
                    continue
                }
                val sampleErr = if (apiFailedWithError) apiErrorMsg else outcome?.partialFailure?.sampleError
                val isPartial = apiFailedWithError || failedBubbles.isNotEmpty() || (outcome?.partialFailure?.failedCount ?: 0) > 0
                outcome?.partialFailure?.let { pf ->
                    val notice = TranslateUtils.formatPartialFailureNotice(context, pf.failedCount, pf.sampleError)
                    LogCollector.w(TAG, "$label P${host.displayPageNumber(page)} (idx=$page) $notice")
                    if (host.uiAttached) {
                        AppNotice.show(context, "P${host.displayPageNumber(page)} $notice", AppNotice.Style.BRIEF_ERROR)
                    }
                }
                val sourceText = PageTranslationCodec.sourceText(allBubbles)
                val translatedText = PageTranslationCodec.translatedText(allBubbles)
                val bubbleRects = PageTranslationCodec.bubbleRects(allBubbles)
                val precomputedPlan = if (prep.hasPreservedSucceeded) null else preErasePlans[page]?.await()
                val committedSnapshot = prep.eraseEpoch?.let { epoch ->
                    host.eraseSession.commitTranslation(
                        context = context,
                        page = page,
                        payload = bubbleRects,
                        bubbles = allBubbles,
                        source = prep.bitmap,
                        eraseMode = lockedEraseMode,
                        bubbleModel = lockedBubbleModel,
                        epoch = epoch,
                        precomputed = precomputedPlan,
                        check = currentCoroutineContext().let { ctx -> { ctx.ensureActive() } },
                    )
                }
                val renderPayload = BatchRenderPayload(sourceText, translatedText, bubbleRects)
                if (host.uiAttached && !host.isWebtoonActive() && page == host.currentPage()) {
                    host.renderPage(
                        page, allBubbles, TranslationCacheManager.OverlayMode.TRANSLATED,
                        prep.bitmap, overlayConfig, prep.det,
                        precomputedSnapshot = committedSnapshot,
                        precomputedBubbleRects = bubbleRects,
                        precomputedPayload = renderPayload,
                    )
                }
                host.evictPartialRender(page)
                val row = ImportedPageTranslation(
                    mangaId = host.manga.id,
                    pageIndex = page,
                    state = if (isPartial) ImportedPageTranslation.STATE_PARTIAL else ImportedPageTranslation.STATE_SUCCESS,
                    sourceText = sourceText,
                    translatedText = translatedText,
                    bubbleRects = bubbleRects,
                    failCode = if (isPartial) "PARTIAL_FAILURE" else null,
                    failMessage = if (isPartial) {
                        buildPartialFailMessage(okBubbles.size, allBubbles.size, sampleErr)
                    } else null,
                    updatedAtMs = System.currentTimeMillis(),
                    mangaKey = host.mangaKey,
                    translatorName = TranslateUtils.buildTranslatorDisplayName(activeTranslator, prep.det, prep.ocr, host.appPrefs),
                    sourceLang = prep.srcLang,
                    targetLang = prep.tgtLang,
                    ocrModel = prep.ocr.name,
                )
                host.rows.update { it + (page to row) }
                host.dao.upsert(row)
                host.bumpVersion()
                if (host.isWebtoonActive()) {
                    host.renderWebtoon(
                        page = page,
                        bubbles = allBubbles,
                        mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                        fullSource = prep.bitmap,
                        cfg = overlayConfig,
                        det = prep.det,
                        payload = renderPayload,
                        precomputedSnapshot = committedSnapshot,
                        precomputedBubbleRects = bubbleRects,
                    )
                }
                host.onPageVisual(page)
                if (isPartial) partialPages += page
                results[page] = !isPartial
                // 本页已落库且不再需要源图：若预擦除与超分均已结束则立刻回收，否则待该页任务结束即回收，降低 K=3..5 峰值内存
                val srJobForPage = srJobs[page]
                val preDone = batchPreEraseJob?.isCompleted != false
                if (preDone && (srJobForPage == null || srJobForPage.isCompleted)) {
                    synchronized(prep) { if (!prep.bitmap.isRecycled) prep.bitmap.recycle() }
                } else if (preDone && srJobForPage != null) {
                    srJobForPage.invokeOnCompletion {
                        synchronized(prep) { if (!prep.bitmap.isRecycled) prep.bitmap.recycle() }
                    }
                }
            }
            return results
        } catch (e: TranslationCancelledException) {
            batchCancelled = true
            LogCollector.w(TAG, "$label 多页合批 [$pagesLabel] 被取消 → 未落库页恢复原状态")
            withContext(NonCancellable) {
                items.forEach { (page, _) ->
                    if (results[page] == null) runCatching { host.upsertState(page, host.restoredStateOnCancel(page)) }
                }
            }
            return results
        } catch (e: CancellationException) {
            batchCancelled = true
            LogCollector.d(TAG, "$label 多页合批 [$pagesLabel] 协程被取消 → 未落库页恢复原状态")
            withContext(NonCancellable) {
                items.forEach { (page, _) ->
                    if (results[page] == null) runCatching { host.upsertState(page, host.restoredStateOnCancel(page)) }
                }
            }
            throw e
        } catch (e: Exception) {
            LogCollector.e(TAG, "$label 多页合批 [$pagesLabel] 异常", e)
            val msg = e.message ?: "Unknown error"
            items.forEach { (page, prep) ->
                if (results[page] == null) {
                    if (prep.hasPreservedSucceeded) {
                        host.preservePartialOnRetryFailure(page, prep, "PROCESS_EXCEPTION", msg)
                    } else {
                        host.fail(page, "PROCESS_EXCEPTION", msg, preserveGeometry = true)
                    }
                    results[page] = false
                }
            }
            return results
        } finally {
            runCatching { translator?.release() }
            if (!currentCoroutineContext().isActive) srJobs.values.forEach { it.cancel() }
            withContext(NonCancellable) {
                runCatching { batchPreEraseJob?.cancelAndJoin() }
                srJobs.values.forEach { runCatching { it.join() } }
            }
            items.forEach { (_, prep) -> synchronized(prep) { if (!prep.bitmap.isRecycled) prep.bitmap.recycle() } }
            val okCount = results.values.count { it }
            val anyPartial = items.any { (p, _) -> host.stateOf(p) == ImportedPageTranslation.STATE_PARTIAL }
            if (ownsTrace) {
                val probeSnap = batchTrace.buildSnapshot(TraceStatus.SUCCESS)
                val batchStatus = when {
                    batchCancelled -> TraceStatus.CANCELLED
                    probeSnap.breakerMs >= 0L -> TraceStatus.CIRCUIT_BROKEN
                    okCount == items.size -> TraceStatus.SUCCESS
                    okCount > 0 || anyPartial -> TraceStatus.PARTIAL
                    else -> TraceStatus.FAILED
                }
                val keys = buildList {
                    val chSet = items.map { host.chapterIndexForPage(it.first) }.distinct()
                    for (ch in chSet) add(PipelineTraceKeys.mangaChapter(host.mangaKey, ch))
                    for ((p, _) in items) add(PipelineTraceKeys.mangaPage(host.mangaKey, p))
                }
                val saved = PipelineTraceStore.saveAsync(
                    context,
                    batchTrace.buildSnapshot(batchStatus),
                    keys,
                )
                savedTraceRef.set(saved)
            }
            LogCollector.d(
                TAG,
                "$label 多页合批 [$pagesLabel] 结束：成功 $okCount/${items.size}，耗时 ${System.currentTimeMillis() - startedAt}ms"
            )
        }
    }

    private fun buildPartialFailMessage(okCount: Int, totalCount: Int, sampleError: String?): String {
        val failCount = (totalCount - okCount).coerceAtLeast(1)
        val reason = sampleError?.trim()?.takeIf { it.isNotEmpty() }?.take(140)
        return if (reason != null) {
            context.getString(R.string.reader_partial_fail_msg_with_reason, okCount, totalCount, failCount, reason)
        } else {
            context.getString(R.string.reader_partial_fail_msg, okCount, totalCount, failCount)
        }
    }

    private fun regionsToFailedBubbles(regions: List<BubbleRegion>): List<TranslatedBubble> =
        regions.mapNotNull { b ->
            val clean = b.texts.map { TranslateUtils.cleanOcrText(it) }
                .filter { it.isNotBlank() }.joinToString("")
            if (clean.isBlank()) return@mapNotNull null
            TranslatedBubble(
                rect = b.rect,
                originalText = clean,
                translatedText = "",
                backgroundColor = Color.TRANSPARENT,
                fontSize = b.fontSize,
                direction = b.direction,
                angle = b.angle,
                centerX = b.centerX,
                centerY = b.centerY,
                originalGeometry = b.originalGeometry,
                balloonRect = b.balloonRect,
                failed = true,
            )
        }

    /**
     * 翻译阶段：文本缓存 → 调翻译 API（**并发，不持 OcrLock**）→（当前页才）渲染 → 写库。
     *
     * ⚠️ **本阶段绝不受手动/队列的 `cancelFlag` 影响**：章节任务由 `ChapterJobRunner`
     * 用协程取消来停，抢用同一个标志会让**整章翻译直接报废**。
     *
     * @return true = 这一页真的翻出来了（用于任务面板上的成功计数）
     */
    suspend fun translatePhase(
        page: Int,
        prep: PreparedPage,
        /** 日志前缀（"章节" / "增量"）——两条路径共用这一段，日志要能分清是谁在翻。 */
        label: String = "章节",
        /**
         * 「翻译时自动超分」是否适用于这一条路径。
         *
         * ⚠️ **只有增量传 true**：翻译本章是纯翻译批量，要超分就再开一轮「超分本章」。
         * 以前这里无条件走 `maybeStartAutoSr`，开关开着时翻译本章会顺带把整章也超了。
         */
        allowAutoSr: Boolean = false,
        externalTrace: PipelineTraceRecorder? = null,
        skipTextCache: Boolean = false,
    ): Boolean {
        if (!host.sourcePageAvailable(page)) {
            if (!prep.bitmap.isRecycled) prep.bitmap.recycle()
            return false
        }
        // ⚠️ 声明在 try 之外：`finally` 里要 `join()` 它再回收 prep.bitmap（并行超分时那张图还在用）。
        var srJob: Job? = null
        var preEraseJob: Deferred<PrecomputedErasePlan?>? = null
        var translator: TranslationTextAPI? = null
        val startedAt = System.currentTimeMillis()
        val ownsTrace = externalTrace == null
        val pageTrace = externalTrace ?: PipelineTraceRecorder(
            module = PipelineModule.MANGA_READER,
            mode = if (prep.image != null) "IMAGE" else if (host.isOcrOnlyMode()) "OCR_ONLY" else label,
            title = "P${host.displayPageNumber(page)} · $label",
            engineSummary = "${prep.ocr.name}",
            initialStartElapsedMs = prep.ocrStartElapsedMs.takeIf { it > 0L },
            meta = host.traceMetaFor(
                listOf(page),
                if (label == "增量") TraceRunKind.AHEAD_WINDOW
                else TraceRunKind.CHAPTER_SEGMENT,
            ),
        )
        val savedTraceRef = AtomicReference<Deferred<Long>?>(null)
        val pLabel = "P${host.displayPageNumber(page)}"
        if (prep.ocrStartElapsedMs > 0L && prep.ocrEndElapsedMs >= prep.ocrStartElapsedMs) {
            pageTrace.recordElapsedSpan(
                TraceLane.LOCK,
                TraceSpanKind.LOCK,
                "OcrLock $pLabel",
                prep.ocrStartElapsedMs,
                prep.ocrEndElapsedMs,
                fn = "ocrPhaseLocked()",
                pageLabel = pLabel,
                stage = "OCR",
            )
            pageTrace.recordElapsedSpan(
                TraceLane.OCR,
                TraceSpanKind.OCR,
                "$pLabel OCR (${prep.bubbles.size}泡)",
                prep.ocrStartElapsedMs,
                prep.ocrEndElapsedMs,
                fn = "DetectionBridge.runOCR()",
                pageLabel = pLabel,
                stage = "OCR",
            )
        }
        fun onSrDone(srS: Long, srE: Long) {
            val span = TraceSpan(
                lane = TraceLane.SR,
                kind = TraceSpanKind.SR,
                label = "P${host.displayPageNumber(page)} 自动超分",
                startMs = (srS - pageTrace.startElapsedMs).coerceAtLeast(0L),
                endMs = (srE - pageTrace.startElapsedMs).coerceAtLeast((srS - pageTrace.startElapsedMs).coerceAtLeast(0L)),
                fn = "startAutoSrAfterJob()",
            )
            val saved = savedTraceRef.get()
            if (saved != null) PipelineTraceStore.appendLateSpanAsync(context, saved, span)
            else pageTrace.recordElapsedSpan(span.lane, span.kind, span.label, srS, srE, fn = span.fn)
        }
        var traceStatus = TraceStatus.FAILED
        // ⚠️ **进入/离开翻译阶段各留一条日志**：这段以前只有"成功"才打日志，
        // 于是"进没进来、是不是卡住了"完全看不出来。
        LogCollector.d(
            TAG,
            "$label 翻译 page=$page 开始：气泡=${prep.bubbles.size}，引擎=${prep.det}/${prep.ocr}，" +
                "${prep.srcLang}->${prep.tgtLang}"
        )
        var result = "未完成"
        try {
            if (prep.image != null) {
                val ok = applyImageTranslation(page, prep)
                result = if (ok) "图片翻译" else "失败(图片)"
                return ok
            }
            if (host.isOcrOnlyMode()) {
                if (allowAutoSr) srJob = maybeStartAutoSr(page, prep)
                val shown = showOcrOnlyPageSafely(page, prep)
                result = if (shown) "OCR" else "失败(OCR 空)"
                return shown
            }
            if (prep.bubbles.isEmpty()) {
                if (allowAutoSr) srJob = maybeStartAutoSr(page, prep)
                val msg = context.getString(R.string.reader_translate_ocr_empty)
                host.fail(page, "OCR_EMPTY", msg)
                result = "失败(OCR 空)"
                return false
            }
            host.upsertState(page, ImportedPageTranslation.STATE_TRANSLATING)
            host.evictPartialRender(page)

            translator = TranslatorFactory.create(context, host.customPrefs, TranslatorFactory.Mode.MANGA)
            val activeTranslator = translator
            if (activeTranslator == null) {
                if (allowAutoSr) srJob = maybeStartAutoSr(page, prep)
                val msg = context.getString(R.string.reader_translate_api_not_configured)
                if (prep.hasPreservedSucceeded) {
                    host.preservePartialOnRetryFailure(page, prep, "TRANSLATION_API_NOT_CONFIGURED", msg)
                    traceStatus = TraceStatus.PARTIAL
                } else {
                    host.fail(page, "TRANSLATION_API_NOT_CONFIGURED", msg, preserveGeometry = true)
                }
                result = "失败(翻译引擎未配置)"
                return false
            }
            val overlayConfig = host.cacheManager.getOverlayConfig(host.appPrefs)
            val lockedEraseMode = EraserFactory.effectiveModeFromPrefs(host.appPrefs)
            val lockedBubbleModel = EraserFactory.isBubbleMaskModelEnabled(host.appPrefs)
            val contextEnabled = host.appPrefs.getBoolean("game_context_enabled", false)
            // 单页增量/整章也走 translateMultiPageBatch 的单页降级通道（遇 400 审核拦截自动拆逐气泡 + 状态栏提示），
            // 与多页合批共享同一套容错与熔断口径，同时保持文本缓存命中与原始阅读顺序。
            val scopeKey = host.textCache.textCacheScopeKey(prep.srcLang, prep.tgtLang, activeTranslator)
            val partition = host.textCache.partitionWithTextCache(prep.bubbles, scopeKey, skipCache = skipTextCache)
            // ── 擦除与超分协调（OCR 已完成）──
            // • 本地重计算引擎（LlamaCpp/NLLB）：与超分串行（先 join 超分），且不并发预擦除；
            // • 网络 API：等网窗口内先异步预跑擦除规划（~0.3s），结束后再自动启动超分（保译文 0ms 上屏、CPU 零争抢）。
            if (activeTranslator.isLocalHeavyEngine()) {
                if (allowAutoSr) {
                    srJob = startAutoSrAfterJob(page, prep.bitmap, null, ::onSrDone)
                    srJob?.join()
                }
            } else {
                if (!prep.hasPreservedSucceeded && prep.eraseEpoch != null && partition.needApiBubbles.isNotEmpty()) {
                    preEraseJob = launchPreEraseAsync(page, prep.bitmap, prep.bubbles, lockedEraseMode, lockedBubbleModel, pageTrace)
                }
                if (allowAutoSr) {
                    srJob = startAutoSrAfterJob(page, prep.bitmap, preEraseJob, ::onSrDone)
                }
            }
            pageTrace.engineSummary = listOf(
                prep.ocr.name,
                activeTranslator.effectiveEngineName,
                if (lockedEraseMode != EraserFactory.MODE_OFF) "擦除" else "",
                if (allowAutoSr) "SR" else "",
            ).filter { it.isNotBlank() }.joinToString(" · ")
            val singleCoroutineContext = currentCoroutineContext()
            val pageOutcome = if (partition.needApiBubbles.isNotEmpty()) {
                val apiSpan = pageTrace.beginSpan(
                    TraceLane.API,
                    TraceSpanKind.API,
                    "P${host.displayPageNumber(page)} 翻译 API (${partition.needApiBubbles.size}泡)",
                    lockState = if (contextEnabled) "按章上下文" else "无上下文",
                    fn = "TranslateUtils.translateMultiPageBatch()",
                    pageLabel = "P${host.displayPageNumber(page)}",
                    stage = "API",
                )
                pageTrace.incrementApiCalls(1)
                var outcomeErr: String? = null
                try {
                    val out = withTraceStage("API") {
                        TranslateUtils.translateMultiPageBatch(
                            translator = activeTranslator,
                            pages = listOf(
                                TranslateUtils.PageBubbleInput(
                                    pageIndex = page,
                                    bubbles = partition.needApiBubbles,
                                    displayPageNumber = host.displayPageNumber(page),
                                )
                            ),
                            sourceLang = prep.srcLang,
                            targetLang = prep.tgtLang,
                            prefs = host.customPrefs,
                            contextHistory = host.contextHistoryForChapter(host.chapterIndexForPage(page)),
                            forceContext = contextEnabled,
                            isCancelled = { !singleCoroutineContext.isActive },
                            circuitBreaker = TranslationCircuitBreaker(),
                            fallbackMode = MangaRequestPolicy.effectiveBatchFallbackMode(host.appPrefs, activeTranslator),
                            onDegradeNotice = { notice ->
                                LogCollector.w(TAG, "$label 降级提示：$notice")
                                if (host.uiAttached) AppNotice.show(context, notice, AppNotice.Style.BRIEF_ERROR)
                            },
                            onPhase = { msg ->
                                if (label == "重译") {
                                    if (host.uiAttached) {
                                        TranslationStatusOverlay.getInstance(context)
                                            .showImmediate(
                                                context.getString(R.string.reader_translate_status_page, msg, host.displayPageNumber(page)),
                                                autoDismiss = false,
                                            )
                                    }
                                } else {
                                    host.notifySlowApiIfNeeded(label, "P${host.displayPageNumber(page)} · $msg")
                                }
                            },
                            onTraceEvent = { ev ->
                                when (ev) {
                                    is TranslateUtils.BatchTraceEvent.CircuitBreakerTripped -> pageTrace.markBreaker(
                                        reason = ev.reason,
                                        atMs = (ev.atElapsedMs - pageTrace.startElapsedMs).coerceAtLeast(0L),
                                    )
                                    is TranslateUtils.BatchTraceEvent.PerBubbleFallback -> {
                                        pageTrace.incrementApiCalls(ev.bubbleCount)
                                        val okCnt = (ev.bubbleCount - ev.failedCount).coerceAtLeast(0)
                                        pageTrace.recordElapsedSpan(
                                            lane = TraceLane.API,
                                            kind = if (ev.failedCount == 0) TraceSpanKind.FALLBACK else TraceSpanKind.ERROR,
                                            label = "P${host.displayPageNumber(page)} 逐气泡 $okCnt/${ev.bubbleCount}",
                                            startElapsed = ev.startElapsedMs,
                                            endElapsed = ev.endElapsedMs,
                                            fn = "translateBubblesSequential()",
                                            note = if (ev.failedCount > 0) "失败 ${ev.failedCount} 泡: ${ev.sampleError}" else "逐气泡全部恢复",
                                            pageLabel = "P${host.displayPageNumber(page)}",
                                            stage = "FALLBACK",
                                        )
                                    }
                                    is TranslateUtils.BatchTraceEvent.MultiPageError -> pageTrace.recordElapsedSpan(
                                        lane = TraceLane.API,
                                        kind = TraceSpanKind.ERROR,
                                        label = "P${host.displayPageNumber(page)} API 失败 ${ev.kind.name}",
                                        startElapsed = ev.startElapsedMs,
                                        endElapsed = ev.endElapsedMs,
                                        fn = "translateMultiPageBatch()",
                                        note = "${ev.pagesLabel}: ${ev.message}",
                                        pageLabel = "P${host.displayPageNumber(page)}",
                                        stage = "API",
                                    )
                                    is TranslateUtils.BatchTraceEvent.SinglePageAttempt -> if (ev.isFallback || !ev.ok) {
                                        pageTrace.incrementApiCalls(1)
                                        pageTrace.recordElapsedSpan(
                                            lane = TraceLane.API,
                                            kind = if (ev.ok) TraceSpanKind.FALLBACK else TraceSpanKind.ERROR,
                                            label = if (ev.ok) "降级单页 P${ev.displayPage} ✓" else "单页 P${ev.displayPage} 失败",
                                            startElapsed = ev.startElapsedMs,
                                            endElapsed = ev.endElapsedMs,
                                            fn = "translateBubblesBatch()",
                                            note = ev.message,
                                            pageLabel = "P${ev.displayPage}",
                                            stage = if (ev.ok) "FALLBACK" else "API",
                                        )
                                    }
                                    is TranslateUtils.BatchTraceEvent.DegradeToSinglePage -> pageTrace.recordFallback(
                                        lane = TraceLane.API,
                                        label = "拆单页重试",
                                        note = "${ev.pagesLabel}: ${ev.reason}",
                                        fn = "translateMultiPageBatch()",
                                        pageLabel = "P${host.displayPageNumber(page)}",
                                        stage = "FALLBACK",
                                    )
                                }
                            },
                        ).firstOrNull()
                    }
                    val outError = out?.error
                    if (outError != null) outcomeErr = outError.message ?: outError.javaClass.simpleName
                    out
                } finally {
                    if (outcomeErr != null) {
                        apiSpan.end(
                            extraNote = outcomeErr,
                            overrideLabel = "P${host.displayPageNumber(page)} API 失败",
                            overrideKind = TraceSpanKind.ERROR,
                        )
                    } else {
                        apiSpan.end()
                    }
                }
            } else null
            val apiFailedWithError = pageOutcome?.error != null
            val apiErrorMsg = pageOutcome?.error?.message ?: context.getString(R.string.reader_translate_empty)
            if (apiFailedWithError && partition.cachedSlots.isEmpty()) {
                if (prep.hasPreservedSucceeded) {
                    host.preservePartialOnRetryFailure(page, prep, "PROCESS_EXCEPTION", apiErrorMsg)
                    traceStatus = TraceStatus.PARTIAL
                } else {
                    host.fail(page, "PROCESS_EXCEPTION", apiErrorMsg, preserveGeometry = true)
                }
                result = "失败($apiErrorMsg)"
                return false
            }
            val freshTranslated = if (apiFailedWithError) emptyList() else pageOutcome?.translated.orEmpty()
            host.textCache.recordFreshTextCache(freshTranslated, scopeKey)
            val freshFailed = if (apiFailedWithError) {
                regionsToFailedBubbles(partition.needApiBubbles)
            } else {
                pageOutcome?.partialFailure?.failedBubbles.orEmpty()
            }
            val attemptMerged = partition.mergeInReadingOrder(freshTranslated + freshFailed)
            val allBubbles = prep.mergeWithPreserved(attemptMerged)
            val okBubbles = allBubbles.filter { !it.failed && it.translatedText.isNotBlank() }
            val failedBubbles = allBubbles.filter { it.failed || it.translatedText.isBlank() }
            if (okBubbles.isEmpty()) {
                val errMsg = context.getString(R.string.reader_translate_empty)
                host.fail(page, "TRANSLATE_EMPTY", errMsg, preserveGeometry = true)
                result = "失败(译文空)"
                return false
            }
            val sampleErr = if (apiFailedWithError) apiErrorMsg else pageOutcome?.partialFailure?.sampleError
            val isPartial = apiFailedWithError || failedBubbles.isNotEmpty() || (pageOutcome?.partialFailure?.failedCount ?: 0) > 0
            pageOutcome?.partialFailure?.let { pf ->
                val notice = TranslateUtils.formatPartialFailureNotice(context, pf.failedCount, pf.sampleError)
                LogCollector.w(TAG, "$label P${host.displayPageNumber(page)} (idx=$page) $notice")
                if (host.uiAttached) {
                    AppNotice.show(context, "P${host.displayPageNumber(page)} $notice", AppNotice.Style.BRIEF_ERROR)
                }
            }
            currentCoroutineContext().ensureActive()
            val sourceText = PageTranslationCodec.sourceText(allBubbles)
            val translatedText = PageTranslationCodec.translatedText(allBubbles)
            val bubbleRects = PageTranslationCodec.bubbleRects(allBubbles)
            val precomputedPlan = if (prep.hasPreservedSucceeded) null else preEraseJob?.await()
            val committedSnapshot = prep.eraseEpoch?.let { epoch ->
                host.eraseSession.commitTranslation(
                    context = context,
                    page = page,
                    payload = bubbleRects,
                    bubbles = allBubbles,
                    source = prep.bitmap,
                    eraseMode = lockedEraseMode,
                    bubbleModel = lockedBubbleModel,
                    epoch = epoch,
                    precomputed = precomputedPlan,
                    check = currentCoroutineContext().let { ctx -> { ctx.ensureActive() } }
                )
            }
            val renderPayload = BatchRenderPayload(sourceText, translatedText, bubbleRects)
            // 只有"用户正在看的那一页"才渲染上屏（后台页只写库）；Webtoon 走下方 webtoonLru 渲染
            if (host.uiAttached && !host.isWebtoonActive() && page == host.currentPage()) {
                host.renderPage(
                    page, allBubbles, TranslationCacheManager.OverlayMode.TRANSLATED,
                    prep.bitmap, overlayConfig, prep.det,
                    precomputedSnapshot = committedSnapshot,
                    precomputedBubbleRects = bubbleRects,
                    precomputedPayload = renderPayload,
                )
            }
            host.evictPartialRender(page)
            val row = ImportedPageTranslation(
                mangaId = host.manga.id, pageIndex = page,
                state = if (isPartial) ImportedPageTranslation.STATE_PARTIAL else ImportedPageTranslation.STATE_SUCCESS,
                sourceText = sourceText,
                translatedText = translatedText,
                bubbleRects = bubbleRects,
                failCode = if (isPartial) "PARTIAL_FAILURE" else null,
                failMessage = if (isPartial) {
                    buildPartialFailMessage(okBubbles.size, allBubbles.size, sampleErr)
                } else null,
                updatedAtMs = System.currentTimeMillis(),
                mangaKey = host.mangaKey,
                translatorName = TranslateUtils.buildTranslatorDisplayName(activeTranslator, prep.det, prep.ocr, host.appPrefs),
                sourceLang = prep.srcLang,
                targetLang = prep.tgtLang,
                ocrModel = prep.ocr.name,
            )
            host.rows.update { it + (page to row) }
            host.dao.upsert(row)
            host.bumpVersion()
            if (host.isWebtoonActive()) {
                host.renderWebtoon(
                    page = page,
                    bubbles = allBubbles,
                    mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                    fullSource = prep.bitmap,
                    cfg = overlayConfig,
                    det = prep.det,
                    payload = renderPayload,
                    precomputedSnapshot = committedSnapshot,
                    precomputedBubbleRects = bubbleRects,
                )
            }
            host.onPageVisual(page)
            pageTrace.markTtfp()
            traceStatus = if (isPartial) TraceStatus.PARTIAL else TraceStatus.SUCCESS
            LogCollector.d(TAG, "批量翻译完成 page=$page ok=${okBubbles.size}/${allBubbles.size} partial=$isPartial")
            result = if (isPartial) "部分完成(${okBubbles.size}/${allBubbles.size})" else "成功(译文 ${okBubbles.size} 条)"
            return !isPartial
        } catch (e: TranslationCancelledException) {
            traceStatus = TraceStatus.CANCELLED
            // ⚠️ 这个分支以前**完全静默**（只有它会让整章翻译悄无声息地作废：进度在涨、
            // 没有译文、没有成功卡片、日志空白）。现在必须留下痕迹。
            LogCollector.w(TAG, "$label 翻译 page=$page 被判为「已取消」→ 恢复原状态")
            withContext(NonCancellable) { runCatching { host.upsertState(page, host.restoredStateOnCancel(page)) } }
            result = "取消"
            return false
        } catch (e: CancellationException) {
            traceStatus = TraceStatus.CANCELLED
            // 任务被整体取消：按原有载荷恢复状态（在 NonCancellable 里写库，否则写不进去）
            LogCollector.d(TAG, "$label 翻译 page=$page 协程被取消（强制退出，不入库）")
            withContext(NonCancellable) { runCatching { host.upsertState(page, host.restoredStateOnCancel(page)) } }
            result = "任务取消"
            throw e
        } catch (e: Exception) {
            traceStatus = if (prep.hasPreservedSucceeded) TraceStatus.PARTIAL else TraceStatus.FAILED
            pageTrace.recordError(
                lane = TraceLane.API,
                label = "P${host.displayPageNumber(page)} 翻译失败",
                note = e.message ?: e.javaClass.simpleName,
                fn = "translatePhase()",
                pageLabel = "P${host.displayPageNumber(page)}",
                stage = "API",
            )
            LogCollector.e(TAG, "批量翻译失败 page=$page", e)
            val errMsg = e.message ?: "Unknown error"
            if (prep.hasPreservedSucceeded) {
                host.preservePartialOnRetryFailure(page, prep, "PROCESS_EXCEPTION", errMsg)
            } else {
                host.fail(page, "PROCESS_EXCEPTION", errMsg, preserveGeometry = true)
            }
            result = "异常($errMsg)"
            return false
        } finally {
            runCatching { translator?.release() }
            if (result == "图片翻译") traceStatus = TraceStatus.SUCCESS
            else if (result == "OCR") traceStatus = TraceStatus.OCR_ONLY
            // ⚠️ 先等预擦除退出再生成 trace 快照与回收 bitmap，避免漏掉在途 ERASE span 或 native use-after-recycle。
            if (!currentCoroutineContext().isActive) srJob?.cancel()
            withContext(NonCancellable) {
                runCatching { preEraseJob?.cancelAndJoin() }
            }
            if (ownsTrace) {
                savedTraceRef.set(
                    PipelineTraceStore.saveAsync(
                        context,
                        pageTrace.buildSnapshot(traceStatus),
                        listOf(
                            PipelineTraceKeys.mangaChapter(host.mangaKey, host.chapterIndexForPage(page)),
                            PipelineTraceKeys.mangaPage(host.mangaKey, page),
                        ),
                    )
                )
            }
            withContext(NonCancellable) {
                runCatching { srJob?.join() }
            }
            if (!prep.bitmap.isRecycled) prep.bitmap.recycle()
            LogCollector.d(
                TAG,
                "$label 翻译 page=$page 结束：$result，耗时 ${System.currentTimeMillis() - startedAt}ms"
            )
        }
    }

    /**
     * 「翻译时自动超分」的启动点 —— **在这里是因为 OCR 已经完成了**。
     *
     * - 不与 OCR 同时启动：`translatePhase` 收到 `prep` 就说明 OCR 已经结束
     * - 可与网络 API 请求并行：返回的 Job 不 join，让它在后台与请求重叠
     * - 本地引擎必须串行：由调用方 `join`（见 [isLocalHeavyEngine]）
     * - 输入永远是 `prep.bitmap` 原图，绝不能传渲染后的译图
     */
    private fun maybeStartAutoSr(page: Int, prep: PreparedPage): Job? =
        host.superResolution.maybeStartAutoSr(page, prep.bitmap)

    /**
     * 云端 API 飞行期间异步预跑擦除规划（仅非本地重计算引擎启用），
     * 把 300–600ms 的 BubblePop + 掩膜/填色藏进网络等待期。
     */
    internal fun launchPreEraseAsync(
        page: Int,
        bitmap: Bitmap,
        ocrBubbles: List<BubbleRegion>,
        eraseMode: Int,
        bubbleModel: Boolean,
        traceRecorder: PipelineTraceRecorder? = null,
    ): Deferred<PrecomputedErasePlan?>? {
        if (eraseMode == EraserFactory.MODE_OFF) return null
        if (bitmap.isRecycled || ocrBubbles.isEmpty() || ocrBubbles.none { it.originalGeometry != null }) return null
        val traceCtx = traceRecorder?.let {
            TraceLogContext(it.logScope(com.moe.starflow.utils.LogDomain.MANGA, "ERASE"))
        } ?: EmptyCoroutineContext
        return scope.async(Dispatchers.Default + traceCtx) {
            val ctx = currentCoroutineContext()
            val span = traceRecorder?.beginSpan(
                TraceLane.ERASE,
                TraceSpanKind.ERASE,
                "P${host.displayPageNumber(page)} 等网异步预擦除",
                lockState = "藏进云端 RTT",
                fn = "EraseSnapshotPlanner.precomputeFromOcr()",
            )
            try {
                runCatching {
                    EraseSnapshotPlanner.precomputeFromOcr(
                        context = context,
                        sourceBitmap = bitmap,
                        ocrBubbles = ocrBubbles,
                        eraseMode = eraseMode,
                        bubbleModel = bubbleModel,
                        pageKey = "reader-pre:${host.mangaKey}:page=$page",
                        check = { ctx.ensureActive() },
                    )
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    LogCollector.w(TAG, "异步预计算擦除失败 page=$page: ${err.javaClass.simpleName}")
                }.getOrNull()
            } finally {
                span?.end()
            }
        }
    }

    /**
     * 等前置擦除预计算（~0.2–0.4s）完成后再启动自动超分（复用已解码的 [bitmap]，免二次磁盘解码），
     * 取消时联动取消内层超分并等待退出后再返回，保障调用方回收 [bitmap] 的内存安全。
     */
    internal fun startAutoSrAfterJob(
        page: Int,
        bitmap: Bitmap,
        prerequisite: Job?,
        onSrDone: ((startElapsed: Long, endElapsed: Long) -> Unit)? = null,
    ): Job? {
        if (prerequisite == null) {
            val srStart = android.os.SystemClock.elapsedRealtime()
            val inner = host.superResolution.maybeStartAutoSr(page, bitmap) ?: return null
            if (onSrDone != null) {
                inner.invokeOnCompletion { err ->
                    if (err == null) onSrDone(srStart, android.os.SystemClock.elapsedRealtime())
                }
            }
            return inner
        }
        if (!host.uiAttached ||
            !SrSettings.isAutoEnabledForReader(host.appPrefs) ||
            !SrSettings.isEnabledForReader(host.appPrefs) ||
            bitmap.isRecycled
        ) return null
        return scope.launch(Dispatchers.IO) {
            runCatching { prerequisite.join() }
            if (!isActive || prerequisite.isCancelled || bitmap.isRecycled) return@launch
            val srStart = android.os.SystemClock.elapsedRealtime()
            val inner = host.superResolution.maybeStartAutoSr(page, bitmap) ?: return@launch
            try {
                inner.join()
                onSrDone?.invoke(srStart, android.os.SystemClock.elapsedRealtime())
            } catch (e: CancellationException) {
                inner.cancel()
                withContext(NonCancellable) { runCatching { inner.join() } }
                throw e
            }
        }
    }
}
