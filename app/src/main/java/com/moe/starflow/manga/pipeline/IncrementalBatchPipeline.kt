package com.moe.starflow.manga.pipeline

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import com.moe.starflow.R
import com.moe.starflow.manga.TranslateUtils
import com.moe.starflow.manga.TranslationCancelledException
import com.moe.starflow.manga.config.MangaPageRequestMode
import com.moe.starflow.manga.engine.OcrMemoryException
import com.moe.starflow.manga.engine.PPOcrV5Engine
import com.moe.starflow.manga.engine.PPOcrV6Engine
import com.moe.starflow.manga.merge.MangaSpatialGrouping
import com.moe.starflow.manga.merge.PPOcrPostProcessing
import com.moe.starflow.manga.merge.TextRegionMerger
import com.moe.starflow.manga.merge.toTextRegion
import com.moe.starflow.manga.render.erase.BubbleMaskPage
import com.moe.starflow.manga.state.RegionCacheManager
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.CroppedTextLine
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.OcrEngine
import com.moe.starflow.manga.types.TextBlockInfo
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.originalGeometryFrom
import com.moe.starflow.manga.types.OcrSourceGeometry
import com.moe.starflow.manga.types.TextRegionGroup
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.translate.isLocalHeavyEngine
import com.moe.starflow.translate.widget.BallStateManager
import com.moe.starflow.utils.LogCollector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 分批翻译管线（从 `MangaFloatingService` 抽出，行为保持不变）。
 *
 * 同一份代码供两处使用：
 * - **截屏翻译**：宿主是 `MangaFloatingService`（有悬浮球 / 结果浮层 / 缓存表）
 * - **阅读器**（Spec 2）：宿主是 `ReaderTranslationController`（写页记录 / 渲染到页）
 *
 * 分工：
 * - 本管线负责**编排**：该不该分批、怎么切两批、两批 OCR 怎么并行、批次间上下文怎么回滚
 * - 宿主负责**副作用**：进度提示、错误上报、结果上屏、缓存
 * - `finalizeIncremental` 等收尾逻辑**不在这里** —— 它属于宿主
 */
class IncrementalBatchPipeline(
    private val host: BatchPipelineHost,
    /** 原 `lifecycleScope`。 */
    private val scope: CoroutineScope,
    /** 本次任务的不变入参。 */
    private val config: BatchPipelineConfig,
    private val ops: BatchOcrOps = RealBatchOcrOps,
) {

    companion object {
        private const val TAG = "IncrementalBatch"

        /** 触发「一页分两次」的气泡/文字行数量阈值（>3 即 4 个及以上拆两批，让首批 OCR 更早发网）。 */
        internal const val INCREMENTAL_THRESHOLD = 3

        /** 首批切分比例（1/3）：让前半批更快识别完成并发出首包，后 2/3 OCR 与首包网络请求并行。 */
        private const val FIRST_BATCH_FRACTION = 1
        private const val FIRST_BATCH_DIVISOR = 3
    }

    // ========== 总闸 ==========

    /**
     * 尝试走分批/流式 OCR↔API 管线：
     * - [MangaPageRequestMode.SPLIT_TWO]：两批交错（关闭上下文时两批 API 直接并发飞行）；
     * - [MangaPageRequestMode.PER_BUBBLE]：边 OCR 边并发发请求（RT+MangaOcr 逐气泡流式解码 / PP-OCR 逐气泡组识别）。
     *
     * 返回 [BatchOutcome.NotApplicable] 时调用方应回退到普通单批流程
     * （PP 已检测的页面直接完成或抛出错误，绝不回退重复 DET）。
     */
    suspend fun run(bitmap: Bitmap): BatchOutcome = withContext(com.moe.starflow.manga.engine.OcrExecution.context { host.isCancelled() }) {
        runCancellable(bitmap)
    }

    private suspend fun runCancellable(bitmap: Bitmap): BatchOutcome {
        // 本地流式引擎（Hy-MT2 / LlamaCpp）：走能力属性判定（防包装器遮蔽），不拆两批而走单批流式
        if (host.translator?.prefersSingleBatchStreaming == true) {
            LogCollector.d(TAG, "run: 本地流式引擎禁用分批渲染，走普通一次翻译+流式")
            return BatchOutcome.NotApplicable
        }
        val mode = config.pageRequestMode
        if (!config.incrementalEnabled || mode == MangaPageRequestMode.WHOLE_PAGE) {
            return BatchOutcome.NotApplicable
        }

        val isRTDetrMangaOcr = config.detEngine == DetEngine.RT_DETR_V2 && config.ocrEngine == OcrEngine.MangaOcr
        val isPPOcrV5Standalone = config.detEngine == DetEngine.PP_OCR_V5 && config.ocrEngine == OcrEngine.PPOcrV5
        val isPPOcrV6Standalone = config.detEngine == DetEngine.PP_OCR_V6 && config.ocrEngine == OcrEngine.PPOcrV6
        if (!isRTDetrMangaOcr && !isPPOcrV5Standalone && !isPPOcrV6Standalone) return BatchOutcome.NotApplicable

        return if (mode == MangaPageRequestMode.PER_BUBBLE) {
            when {
                isRTDetrMangaOcr -> rtDetrMangaOcrStreaming(bitmap)
                isPPOcrV6Standalone -> ppOcrV6Streaming(bitmap)
                else -> ppOcrV5Streaming(bitmap)
            }
        } else {
            when {
                isRTDetrMangaOcr -> rtDetrMangaOcr(bitmap)
                isPPOcrV6Standalone -> ppOcrV6(bitmap)
                else -> ppOcrV5(bitmap)
            }
        }
    }

    // ========== 两批编排骨架 ==========

    /**
     * 两批并行 OCR + 翻译 + 合并 + 上下文回滚 公共骨架（原 `translateFirstThenSecondBatch`）。
     * 调用方负责：第一批 OCR（[firstBubbleRegions]）、第二批 OCR 异步任务（[secondOcrJob]）的启动与取消。
     */
    /**
     * 文本级缓存的命中统计。
     *
     * [candidates] 刻意大于「气泡数」：只含符号/空白的气泡不走翻译，但它们也是"这次没调 API"
     * 的一条 —— 不计入的话「3/12」的分母会比用户数出来的气泡少，看起来像漏报。
     */
    class TextCacheStats {
        var candidates: Int = 0
            internal set
        var hits: Int = 0
            internal set
    }

    /** 单次管线运行中被接口拦截或报错跳过的气泡统计（按次实例持有，不跨页串号，同时保存失败气泡几何与原文）。 */
    class PartialFailureStats {
        @Volatile
        var failedCount: Int = 0
            internal set
        @Volatile
        var sampleError: String? = null
            internal set

        private val failedBubbles = ArrayList<TranslatedBubble>()

        @Synchronized
        fun record(info: TranslateUtils.PartialFailureInfo) {
            if (info.failedCount <= 0) return
            failedCount += info.failedCount
            if (sampleError.isNullOrBlank() && !info.sampleError.isNullOrBlank()) {
                sampleError = info.sampleError
            }
            if (info.failedBubbles.isNotEmpty()) {
                failedBubbles.addAll(info.failedBubbles)
            }
        }

        @Synchronized
        fun failedBubblesSnapshot(): List<TranslatedBubble> = failedBubbles.toList()
    }

    private fun regionsToFailedBubbles(regions: List<BubbleRegion>): List<TranslatedBubble> =
        regions.mapNotNull { bubble ->
            val orig = bubble.texts.map { TranslateUtils.cleanOcrText(it) }
                .filter { it.isNotBlank() }
                .joinToString("")
            if (orig.isBlank()) null
            else TranslatedBubble(
                rect = bubble.rect,
                originalText = orig,
                translatedText = "",
                backgroundColor = android.graphics.Color.TRANSPARENT,
                fontSize = bubble.fontSize,
                direction = bubble.direction,
                angle = bubble.angle,
                centerX = bubble.centerX,
                centerY = bubble.centerY,
                originalGeometry = bubble.originalGeometry,
                balloonRect = bubble.balloonRect,
                failed = true,
            )
        }

    /** 将含失败占位的完整有序气泡列表封装为 [BatchOutcome.Handled]（对外 `translated` 仍仅含成功泡以兼容旧调用方）。 */
    private fun handledOutcome(orderedAll: List<TranslatedBubble>): BatchOutcome.Handled =
        BatchOutcome.Handled(
            translated = orderedAll.filter { !it.failed },
            orderedAll = orderedAll,
        )

    /** 分批翻译结果：按原始阅读顺序排列的完整气泡（含 `failed = true` 占位）+ 「有没有识别出任何文字块」。 */
    private data class BatchTranslationResult(
        val bubbles: List<TranslatedBubble>,
        val recognizedAny: Boolean,
    )

    /**
     * 双行并行进度跟踪器：
     * - 检测完成后即可知道本页气泡总数 [total]；
     * - OCR 进行中在第 1 行实时展示「正在识别 x/n 气泡」，识别完后收起第 1 行；
     * - 翻译请求一发出即在第 2 行同时展示「正在翻译 x/n 气泡」，两行并行递增。
     */
    private inner class ParallelProgressTracker(private val total: Int) {
        private val lock = Any()
        private var ocrCurrent = 0
        private var ocrDone = false
        private var translateSent = 0

        private fun emitLocked() {
            if (total <= 0 || host.isCancelled()) return
            val ocrLine = if (!ocrDone && ocrCurrent > 0) {
                host.context.getString(R.string.progress_recognizing_bubbles, ocrCurrent.coerceAtMost(total), total)
            } else null
            val transLine = if (translateSent > 0) {
                host.context.getString(R.string.progress_translating_bubbles, translateSent.coerceAtMost(total), total)
            } else null
            if (ocrLine != null || transLine != null) {
                host.onParallelProgress(ocrLine, transLine)
            }
        }

        fun onOcrProgress(current: Int) = synchronized(lock) {
            ocrCurrent = maxOf(ocrCurrent, current.coerceIn(1, total))
            emitLocked()
        }

        fun onOcrFinished() = synchronized(lock) {
            ocrDone = true
            emitLocked()
        }

        fun onTranslateDispatched(delta: Int = 1) = synchronized(lock) {
            if (delta <= 0) return@synchronized
            translateSent = (translateSent + delta).coerceAtMost(total)
            emitLocked()
        }
    }

    /**
     * `SPLIT_TWO`（一页分两次）批次双行进度器：
     * - 第 1 批 OCR：仅第 1 行「识别中（第 1/2 批）」；
     * - 第 1 批翻译 + 第 2 批 OCR 并行：第 1 行「识别中（第 2/2 批）」+ 第 2 行「翻译中（第 1/2 批）」；
     * - 第 2 批 OCR 结束即刻收起第 1 行，保留「翻译中（第 1/2 批）」→ 进入第 2 批翻译时切为「翻译中（第 2/2 批）」。
     */
    private inner class SplitTwoBatchProgress {
        private val lock = Any()
        private var ocrBatch: Int = 0
        private var ocrDone: Boolean = false
        private var translateBatch: Int = 0

        private fun emitLocked() {
            if (host.isCancelled()) return
            val ocrLine = if (!ocrDone && ocrBatch > 0) {
                host.context.getString(R.string.progress_split_recognizing_batch, ocrBatch)
            } else null
            val transLine = if (translateBatch > 0) {
                host.context.getString(R.string.progress_split_translating_batch, translateBatch)
            } else null
            if (ocrLine != null || transLine != null) {
                host.onParallelProgress(ocrLine, transLine)
            }
        }

        fun onOcrBatch(batch: Int) = synchronized(lock) {
            ocrBatch = batch
            emitLocked()
        }

        fun onOcrDone() = synchronized(lock) {
            if (!ocrDone) {
                ocrDone = true
                emitLocked()
            }
        }

        fun onTranslateBatch(batch: Int) = synchronized(lock) {
            translateBatch = batch
            emitLocked()
        }
    }

    private suspend fun translateFirstThenSecondBatch(
        firstBubbleRegions: List<BubbleRegion>,
        secondOcrJob: Deferred<List<TextBlockInfo>>,
        batchProgress: SplitTwoBatchProgress? = null,
    ): BatchTranslationResult = coroutineScope {
        // 跟随全局 AI 上下文开关（本地重计算引擎强制串行避免 CPU 争抢）：
        // - 开启上下文：第 1 批译完注入页内上下文后再发第 2 批（保同页上下半页称呼/术语一致）；
        // - 关闭上下文：第 2 批 OCR 一结束立刻与第 1 批 API 并发飞行，缩短整页总耗时。
        val usePageContext = config.splitTwoContextEnabled || host.translator?.isLocalHeavyEngine() == true
        val secondRegionsJob = async(Dispatchers.Default) {
            val secondTextBlocks = secondOcrJob.await()
            val secondBubbleRegions = if (secondTextBlocks.isEmpty()) {
                emptyList()
            } else {
                MangaSpatialGrouping.textBlocksToBubbleRegions(
                    secondTextBlocks, config.renderTextDirection
                )
            }
            batchProgress?.onOcrDone()
            if (!host.isCancelled()) {
                host.onAllOcrFinished()
                host.onAllOcrBubblesReady(firstBubbleRegions + secondBubbleRegions)
            }
            secondTextBlocks to secondBubbleRegions
        }

        val translatingMarked = AtomicBoolean(false)
        /** 隔离批次中间渲染异常，防止 UI 渲染故障被外层 API catch 误判为翻译失败而丢弃已译结果。 */
        suspend fun emitBatchResultSafely(bubbles: List<TranslatedBubble>) {
            try {
                host.onBatchResult(bubbles)
            } catch (e: TranslationCancelledException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LogCollector.e(TAG, "批次中间渲染失败（保留已译结果）", e)
            }
        }
        suspend fun markTranslating() {
            if (translatingMarked.compareAndSet(false, true)) {
                withContext(Dispatchers.Main) {
                    if (batchProgress == null) {
                        host.onProgress(R.string.translating_do_not_tap)
                    }
                    host.onBallState(BallStateManager.State.Translating)
                }
            }
        }

        if (usePageContext) {
            // 串行共享页内上下文（使用页内独立历史，不污染跨页/跨章历史）
            val pageContext = java.util.LinkedList<Pair<String, String>>()
            var firstErr: Exception? = null
            val firstTranslated = if (firstBubbleRegions.isEmpty()) {
                emptyList()
            } else {
                markTranslating()
                batchProgress?.onTranslateBatch(1)
                try {
                    val result = translateWithCache(
                        firstBubbleRegions,
                        forceContext = true,
                        requestModeOverride = MangaPageRequestMode.WHOLE_PAGE,
                        suppressProgress = batchProgress != null,
                        contextHistoryOverride = pageContext,
                    ) { partialBubbles ->
                        if (partialBubbles.isNotEmpty()) {
                            host.onPartialRender(partialBubbles)
                        }
                    }
                    val liveOk = result.filter { !it.failed }
                    if (liveOk.isNotEmpty()) {
                        emitBatchResultSafely(liveOk)
                    }
                    result
                } catch (e: TranslationCancelledException) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: OcrMemoryException) {
                    throw e
                } catch (e: Exception) {
                    firstErr = e
                    val failed = if (e is TranslateUtils.PartialTranslationException && e.failedBubbles.isNotEmpty()) {
                        e.failedBubbles
                    } else {
                        regionsToFailedBubbles(firstBubbleRegions)
                    }
                    partialFailureStats.record(TranslateUtils.PartialFailureInfo(failed.size, e.message ?: e.javaClass.simpleName, failed))
                    failed
                }
            }

            // ⚠️ 第二批**必须**等出来并翻译：第一批识别为空或失败时不得提前丢掉半页
            val (secondTextBlocks, secondBubbleRegions) = secondRegionsJob.await()
            batchProgress?.onOcrDone()
            LogCollector.d(TAG, "第二批 OCR ${secondTextBlocks.size} 个文字块（注入同页第 1 批上下文后发网）")
            var secondErr: Exception? = null
            val firstLiveOk = firstTranslated.filter { !it.failed }
            val secondTranslated = if (secondBubbleRegions.isEmpty()) {
                emptyList()
            } else {
                markTranslating()
                batchProgress?.onTranslateBatch(2)
                try {
                    translateWithCache(
                        secondBubbleRegions,
                        forceContext = true,
                        requestModeOverride = MangaPageRequestMode.WHOLE_PAGE,
                        suppressProgress = batchProgress != null,
                        contextHistoryOverride = pageContext,
                    ) { partialBubbles ->
                        if (partialBubbles.isNotEmpty()) {
                            host.onPartialRender(firstLiveOk + partialBubbles.filter { !it.failed })
                        }
                    }
                } catch (e: TranslationCancelledException) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: OcrMemoryException) {
                    throw e
                } catch (e: Exception) {
                    secondErr = e
                    val failed = if (e is TranslateUtils.PartialTranslationException && e.failedBubbles.isNotEmpty()) {
                        e.failedBubbles
                    } else {
                        regionsToFailedBubbles(secondBubbleRegions)
                    }
                    partialFailureStats.record(TranslateUtils.PartialFailureInfo(failed.size, e.message ?: e.javaClass.simpleName, failed))
                    failed
                }
            }

            val merged = firstTranslated + secondTranslated
            val recognizedAny = firstBubbleRegions.isNotEmpty() || secondTextBlocks.isNotEmpty()
            if (merged.none { !it.failed } && recognizedAny && (firstErr != null || secondErr != null)) {
                val err = firstErr ?: secondErr!!
                throw TranslateUtils.PartialTranslationException(
                    succeededBubbles = emptyList(),
                    failedBubbles = merged.filter { it.failed }.ifEmpty { partialFailureStats.failedBubblesSnapshot() },
                    sampleError = err.message ?: err.javaClass.simpleName,
                    cause = err,
                )
            }
            BatchTranslationResult(bubbles = merged, recognizedAny = recognizedAny)
        } else {
            // 关闭上下文：第 1 批 API 与第 2 批 OCR/API 真正并发飞行，先返回的批次先行上屏，最终严格按阅读顺序合并；
            // 任一批次中途失败时保留另一批次及 SSE 已抢救的气泡与全页 OCR，绝不整页丢弃。
            val emitLock = Any()
            var firstPartial: List<TranslatedBubble> = emptyList()
            var secondPartial: List<TranslatedBubble> = emptyList()
            var firstFinal: List<TranslatedBubble>? = null
            var secondFinal: List<TranslatedBubble>? = null

            fun emitMergedPartial() {
                val merged = synchronized(emitLock) {
                    (firstFinal ?: firstPartial) + (secondFinal ?: secondPartial)
                }
                if (merged.isNotEmpty() && !host.isCancelled()) {
                    host.onPartialRender(merged)
                }
            }

            val firstErrRef = java.util.concurrent.atomic.AtomicReference<Exception?>(null)
            val firstApiJob = async(Dispatchers.IO) {
                if (firstBubbleRegions.isEmpty()) return@async emptyList()
                markTranslating()
                batchProgress?.onTranslateBatch(1)
                try {
                    val result = translateWithCache(
                        firstBubbleRegions,
                        forceContext = false,
                        requestModeOverride = MangaPageRequestMode.WHOLE_PAGE,
                        suppressProgress = batchProgress != null,
                    ) { partialBubbles ->
                        val ok = partialBubbles.filter { !it.failed }
                        if (ok.isNotEmpty()) {
                            synchronized(emitLock) { firstPartial = ok }
                            emitMergedPartial()
                        }
                    }
                    val liveOk = result.filter { !it.failed }
                    val batchSnapshot = synchronized(emitLock) {
                        firstFinal = liveOk
                        liveOk + (secondFinal ?: secondPartial)
                    }
                    if (batchSnapshot.isNotEmpty() && !host.isCancelled()) {
                        emitBatchResultSafely(batchSnapshot)
                    }
                    result
                } catch (e: TranslationCancelledException) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: OcrMemoryException) {
                    throw e
                } catch (e: Exception) {
                    firstErrRef.set(e)
                    val failed = if (e is TranslateUtils.PartialTranslationException && e.failedBubbles.isNotEmpty()) {
                        e.failedBubbles
                    } else {
                        regionsToFailedBubbles(firstBubbleRegions)
                    }
                    partialFailureStats.record(TranslateUtils.PartialFailureInfo(failed.size, e.message ?: e.javaClass.simpleName, failed))
                    synchronized(emitLock) { firstFinal = emptyList() }
                    failed
                }
            }

            val (secondTextBlocks, secondBubbleRegions) = secondRegionsJob.await()
            batchProgress?.onOcrDone()
            LogCollector.d(TAG, "第二批 OCR ${secondTextBlocks.size} 个文字块（关闭上下文，与第 1 批并发发网）")
            var secondErr: Exception? = null
            val secondTranslated = if (secondBubbleRegions.isEmpty()) {
                emptyList()
            } else {
                markTranslating()
                batchProgress?.onTranslateBatch(2)
                try {
                    val result = translateWithCache(
                        secondBubbleRegions,
                        forceContext = false,
                        requestModeOverride = MangaPageRequestMode.WHOLE_PAGE,
                        suppressProgress = batchProgress != null,
                    ) { partialBubbles ->
                        val ok = partialBubbles.filter { !it.failed }
                        if (ok.isNotEmpty()) {
                            synchronized(emitLock) { secondPartial = ok }
                            emitMergedPartial()
                        }
                    }
                    val liveOk = result.filter { !it.failed }
                    val firstStillPending: Boolean
                    val batchSnapshot = synchronized(emitLock) {
                        secondFinal = liveOk
                        firstStillPending = firstFinal == null
                        (firstFinal ?: firstPartial) + liveOk
                    }
                    if (firstStillPending && batchSnapshot.isNotEmpty() && !host.isCancelled()) {
                        emitBatchResultSafely(batchSnapshot)
                    }
                    result
                } catch (e: TranslationCancelledException) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: OcrMemoryException) {
                    throw e
                } catch (e: Exception) {
                    secondErr = e
                    val failed = if (e is TranslateUtils.PartialTranslationException && e.failedBubbles.isNotEmpty()) {
                        e.failedBubbles
                    } else {
                        regionsToFailedBubbles(secondBubbleRegions)
                    }
                    partialFailureStats.record(TranslateUtils.PartialFailureInfo(failed.size, e.message ?: e.javaClass.simpleName, failed))
                    synchronized(emitLock) { secondFinal = emptyList() }
                    failed
                }
            }

            val firstTranslated = firstApiJob.await()
            val merged = firstTranslated + secondTranslated
            val recognizedAny = firstBubbleRegions.isNotEmpty() || secondTextBlocks.isNotEmpty()
            val firstErr = firstErrRef.get()
            if (merged.none { !it.failed } && recognizedAny && (firstErr != null || secondErr != null)) {
                val err = firstErr ?: secondErr!!
                throw TranslateUtils.PartialTranslationException(
                    succeededBubbles = emptyList(),
                    failedBubbles = merged.filter { it.failed }.ifEmpty { partialFailureStats.failedBubblesSnapshot() },
                    sampleError = err.message ?: err.javaClass.simpleName,
                    cause = err,
                )
            }
            BatchTranslationResult(bubbles = merged, recognizedAny = recognizedAny)
        }
    }

    /**
     * `PER_BUBBLE` 真流水线调度器：OCR 每吐出 1 个气泡（或 1 个气泡组）就立刻异步发出单气泡请求，
     * 不阻塞后续 OCR 识别；任一气泡返回即按阅读顺序增量上屏，单个气泡被审核拦截不拖垮整页。
     */
    private inner class PerBubbleStreamingDispatcher(
        private val tracker: ParallelProgressTracker? = null,
    ) {
        private val nextSlot = AtomicInteger(0)
        private val recognizedCount = AtomicInteger(0)
        private val markedTranslating = AtomicBoolean(false)
        private val cacheLock = Any()
        private val emitLock = Any()
        private val completed = LinkedHashMap<Int, TranslatedBubble>()
        private var lastEmitNs = 0L
        private var emittedCount = 0
        private val jobs = java.util.Collections.synchronizedList(mutableListOf<Deferred<Unit>>())
        private val errors = java.util.Collections.synchronizedList(mutableListOf<String>())

        private suspend fun ensureTranslatingMarked() {
            if (markedTranslating.compareAndSet(false, true)) {
                withContext(Dispatchers.Main) {
                    if (tracker == null) {
                        host.onProgress(R.string.translating_do_not_tap)
                    }
                    host.onBallState(BallStateManager.State.Translating)
                }
            }
        }

        private fun recordAndEmit(slotId: Int, bubble: TranslatedBubble, forceEmit: Boolean = false) {
            synchronized(emitLock) {
                completed[slotId] = bubble
                val ready = completed.entries.sortedBy { it.key }.map { it.value }.filter { !it.failed }
                val now = System.nanoTime()
                val isFirst = emittedCount == 0
                if (ready.isNotEmpty() && (isFirst || forceEmit || (ready.size > emittedCount && now - lastEmitNs >= 100_000_000L))) {
                    emittedCount = ready.size
                    lastEmitNs = now
                    if (!host.isCancelled()) {
                        host.onPartialRender(ready)
                    }
                }
            }
        }

        suspend fun submit(
            dispatchScope: CoroutineScope,
            regions: List<BubbleRegion>,
            orderBase: Int? = null,
        ) {
            if (regions.isEmpty()) return
            if (host.isCancelled()) throw TranslationCancelledException()
            val cache = host.textCache()
            val scopeKey = currentCacheScopeKey()
            var localIdx = 0
            for (bubble in regions) {
                val combinedText = bubble.texts.map { TranslateUtils.cleanOcrText(it) }
                    .filter { it.isNotBlank() }.joinToString("")
                if (combinedText.isBlank()) continue
                val slotId = if (orderBase != null) {
                    orderBase + (localIdx++)
                } else {
                    nextSlot.getAndIncrement()
                }
                recognizedCount.incrementAndGet()

                val cachedHit: TranslatedBubble? = synchronized(cacheLock) {
                    cacheStats.candidates++
                    if (config.skipTextCache) {
                        null
                    } else {
                        val exact = cache.findExact(combinedText, combinedText.hashCode(), scopeKey)
                        if (exact != null) {
                            cacheStats.hits++
                            cache.remove(exact)
                            cache.add(exact.copy(translatedAt = System.currentTimeMillis()))
                            bubble.toTranslated(exact.translation, isInMemoryCache = true)
                        } else {
                            val fuzzy = cache.findFuzzyMatch(combinedText, scopeKey)
                            if (fuzzy != null) {
                                cacheStats.hits++
                                cache.remove(fuzzy)
                                cache.add(fuzzy.copy(translatedAt = System.currentTimeMillis()))
                                bubble.toTranslated(fuzzy.translation, fromCache = true)
                            } else null
                        }
                    }
                }

                if (cachedHit != null) {
                    tracker?.onTranslateDispatched(1)
                    recordAndEmit(slotId, cachedHit)
                    continue
                }

                ensureTranslatingMarked()
                tracker?.onTranslateDispatched(1)
                val traceCtx = host.traceRecorder?.let {
                    com.moe.starflow.utils.TraceLogContext(it.logScope(stage = "API"))
                } ?: kotlin.coroutines.EmptyCoroutineContext
                val job = dispatchScope.async(Dispatchers.IO + traceCtx) {
                    if (host.isCancelled()) throw TranslationCancelledException()
                    val apiSpan = host.traceRecorder?.beginSpan(
                        com.moe.starflow.telemetry.TraceLane.API,
                        com.moe.starflow.telemetry.TraceSpanKind.API,
                        "逐气泡 API #${slotId + 1}",
                        fn = "PerBubbleStreamingDispatcher.submit()",
                        stage = "API",
                    )
                    host.traceRecorder?.incrementApiCalls(1)
                    var failMsg: String? = null
                    try {
                        val res = translateBubbles(
                            bubbles = listOf(bubble),
                            forceContext = false,
                            requestModeOverride = MangaPageRequestMode.PER_BUBBLE,
                            suppressProgress = tracker != null,
                        )
                        val item = res.firstOrNull()
                        if (item != null) {
                            if (!item.failed && item.translatedText.isNotBlank()) {
                                host.traceRecorder?.markTtfp()
                                synchronized(cacheLock) {
                                    cache.add(
                                        RegionCacheManager.TranslatedRegion(
                                            ocrText = item.originalText,
                                            ocrTextHash = item.originalText.hashCode(),
                                            translation = item.translatedText,
                                            scopeKey = scopeKey,
                                        )
                                    )
                                }
                            }
                            recordAndEmit(slotId, item)
                        }
                    } catch (e: TranslationCancelledException) {
                        throw e
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val msg = e.message ?: e.javaClass.simpleName
                        failMsg = msg
                        LogCollector.w(TAG, "perBubbleStreaming: 槽位#$slotId 翻译失败，已保留原坐标：$msg")
                        errors += msg
                        val failedItem = bubble.toTranslated("").copy(failed = true)
                        synchronized(emitLock) { completed[slotId] = failedItem }
                        partialFailureStats.record(TranslateUtils.PartialFailureInfo(1, msg, listOf(failedItem)))
                    } finally {
                        if (failMsg != null) {
                            apiSpan?.end(
                                extraNote = failMsg,
                                overrideLabel = "逐气泡 API #${slotId + 1} 失败",
                                overrideKind = com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                            )
                        } else {
                            apiSpan?.end()
                        }
                    }
                }
                jobs += job
            }
        }

        suspend fun awaitAllAndCollect(): BatchTranslationResult {
            jobs.toList().awaitAll()
            val ordered = synchronized(emitLock) {
                completed.entries.sortedBy { it.key }.map { it.value }
            }
            if (ordered.none { !it.failed } && errors.isNotEmpty()) {
                val msg = "All bubbles failed to translate: ${errors.distinct().joinToString("; ")}"
                throw TranslateUtils.PartialTranslationException(
                    succeededBubbles = emptyList(),
                    failedBubbles = ordered.filter { it.failed }.ifEmpty { partialFailureStats.failedBubblesSnapshot() },
                    sampleError = msg,
                )
            }
            return BatchTranslationResult(
                bubbles = ordered,
                recognizedAny = recognizedCount.get() > 0,
            )
        }
    }

    /**
     * 取消并行 OCR 并**等它真正退出**后才返回。
     *
     * ⚠️ 不能只 `cancel()` 就去回收裁剪图：`cancel()` 只是置协程取消标志，而引擎的
     * `recognizeBatchWithCls` 是**同步 native 调用**（`synchronized` 块里），不会在调用中途
     * 响应取消 —— worker 可能仍在读那些像素缓冲，此时 `recycle()` 就是 use-after-recycle，
     * 表现为 native 崩溃/garbage（不是 Java 层能捕获的 IllegalStateException）。
     * 必须 join 等它退出后才安全回收。
     *
     * 用 [NonCancellable]：调用方自己可能正处于取消状态，否则 `cancelAndJoin` 会立刻抛出。
     */
    private suspend fun cancelAndJoinQuietly(job: Deferred<*>?) {
        if (job == null) return
        withContext(NonCancellable) {
            runCatching { job.cancelAndJoin() }
        }
    }

    // ========== 路线③ RT-DETR-V2 + MangaOcr ==========

    /** 检测气泡 → 分批 MangaOcr encoder+decoder → 翻译+渲染。 */
    private suspend fun rtDetrMangaOcr(bitmap: Bitmap): BatchOutcome {
        host.ensureEnginesReady(config.detEngine, config.ocrEngine)

        LogCollector.d(TAG, "rtDetrMangaOcr: 开始检测+裁剪, keepTextFree=${config.keepTextFree}, rtDirection=${config.rtTextDirection}")
        val detSpan = host.traceRecorder?.beginSpan(
            com.moe.starflow.telemetry.TraceLane.OCR,
            com.moe.starflow.telemetry.TraceSpanKind.OCR,
            "RT-DETR 检测",
            lockState = "OcrLock",
            fn = "detectBubblesRTDetr()",
        )
        val croppedBubbles = try {
            ops.detectBubblesRTDetr(bitmap, config.keepTextFree)
        } finally {
            detSpan?.end()
        }
        if (croppedBubbles.isEmpty()) {
            LogCollector.d(TAG, "rtDetrMangaOcr: 未检测到气泡")
            if (!config.isAutoTranslating) {
                withContext(Dispatchers.Main) { host.onToast(host.context.getString(R.string.no_text_found), true) }
            }
            // 旧实现此处直接 return true（不调 finalizeIncremental）—— 见 BatchOutcome.HandledEmpty
            return BatchOutcome.HandledEmpty
        }

        if (croppedBubbles.size <= INCREMENTAL_THRESHOLD) {
            LogCollector.d(TAG, "rtDetrMangaOcr: ${croppedBubbles.size} <= $INCREMENTAL_THRESHOLD，不触发")
            // ⚠️ 不回收裁剪图：交给调用方复用（少跑一次整页 RT 检测）。见 BatchOutcome.DetectedNotBatched
            return BatchOutcome.DetectedNotBatched(croppedBubbles)
        }

        val sorted = MangaSpatialGrouping.sortByMangaReadingOrder(croppedBubbles)
        val groups = MangaSpatialGrouping.groupByProximity(sorted, { it.rect }, "RT-DETR")
        val (firstBatch, secondBatch) = MangaSpatialGrouping.splitAtGroupBoundaries(
            groups, FIRST_BATCH_FRACTION, FIRST_BATCH_DIVISOR
        )
        if (secondBatch.isEmpty()) {
            LogCollector.d(TAG, "rtDetrMangaOcr: 仅 1 个空间分组，交回单批识别复用检测结果")
            return BatchOutcome.DetectedNotBatched(croppedBubbles)
        }
        LogCollector.d(TAG, "rtDetrMangaOcr: 第一批 ${firstBatch.size}，第二批 ${secondBatch.size}")

        var ocrJob: Deferred<List<TextBlockInfo>>? = null
        val batchProgress = SplitTwoBatchProgress()
        try {
            batchProgress.onOcrBatch(1)
            val rec1Span = host.traceRecorder?.beginSpan(
                com.moe.starflow.telemetry.TraceLane.OCR,
                com.moe.starflow.telemetry.TraceSpanKind.OCR,
                "第 1 批 REC (${firstBatch.size}泡)",
                lockState = "OcrLock",
                fn = "recognizeCroppedBubbles(1/2)",
            )
            val firstTextBlocks = try {
                ops.recognizeCroppedBubbles(firstBatch, config.sourceLang, config.rtTextDirection)
            } finally {
                rec1Span?.end()
            }
            LogCollector.d(TAG, "rtDetrMangaOcr: 第一批 OCR ${firstTextBlocks.size} 个文字块")

            val firstBubbleRegions = if (firstTextBlocks.isEmpty()) {
                emptyList()
            } else {
                MangaSpatialGrouping.textBlocksToBubbleRegions(firstTextBlocks, config.renderTextDirection)
            }
            batchProgress.onOcrBatch(2)
            val traceCtx = currentCoroutineContext()[com.moe.starflow.utils.TraceLogContext] ?: kotlin.coroutines.EmptyCoroutineContext
            val ocr = scope.async(Dispatchers.IO + com.moe.starflow.manga.engine.OcrExecution.context() + traceCtx) {
                val rec2Span = host.traceRecorder?.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.OCR,
                    com.moe.starflow.telemetry.TraceSpanKind.OCR,
                    "第 2 批 REC (${secondBatch.size}泡)",
                    lockState = "OcrLock",
                    fn = "recognizeCroppedBubbles(2/2)",
                )
                try {
                    ops.recognizeCroppedBubbles(secondBatch, config.sourceLang, config.rtTextDirection)
                } finally {
                    rec2Span?.end()
                }
            }
            ocrJob = ocr
            val batch = translateFirstThenSecondBatch(firstBubbleRegions, ocr, batchProgress)

            // 两批都没识别出文字 → 与「未检测到文字」同义：走 HandledEmpty（不盖 lastTranslatedHash）。
            // 只翻不出东西（识别到了但翻译没产出）仍按 Handled 收尾，避免失败页被无脑重试
            if (batch.bubbles.isEmpty() && !batch.recognizedAny) {
                LogCollector.d(TAG, "rtDetrMangaOcr: 两批均无文字块")
                if (!config.isAutoTranslating) {
                    withContext(Dispatchers.Main) {
                        host.onToast(host.context.getString(R.string.no_text_found), true)
                    }
                }
                return BatchOutcome.HandledEmpty
            }
            return handledOutcome(batch.bubbles)
        } catch (e: TranslationCancelledException) {
            // 用户停止翻译：重抛让 collector 识别为取消，绝不回退重新 OCR
            cancelAndJoinQuietly(ocrJob)
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程被取消（退出阅读器 / 关服务 / 双击暂停）：CancellationException 也是 Exception，
            // 落到下面那个 catch 就会被记成「批次失败」并回退重跑 OCR（本文件的单批识别
            // ocrBatch* 第 366/408 行就是这么处理的，这里必须一致）——重抛才是取消的语义
            cancelAndJoinQuietly(ocrJob)
            // 取消同样要回收第二批裁剪图：它不属于任何缓存，不回收就等 GC，下一批还要再分配一批
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: OcrMemoryException) {
            cancelAndJoinQuietly(ocrJob)
            firstBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: TranslateUtils.PartialTranslationException) {
            cancelAndJoinQuietly(ocrJob)
            firstBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: Exception) {
            if (e is java.io.IOException && !LogCollector.isVerboseDebugEnabled()) {
                LogCollector.w(TAG, "rtDetrMangaOcr: 失败: ${e.message ?: e.javaClass.simpleName}")
            } else {
                LogCollector.e(TAG, "rtDetrMangaOcr: 失败", e)
            }
            cancelAndJoinQuietly(ocrJob)
            // 保底回收识别异常时尚未由 recognizeCroppedBubbles finally 回收的裁剪图。
            firstBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            return BatchOutcome.NotApplicable
        }
    }

    // ========== 路线① PP-OCRv5 独立 ==========

    /** det 检测全部文字行 → 逐行裁剪 → 分批 OCR + TextLineMerger 合并 → 翻译+渲染。 */
    private suspend fun ppOcrV5(bitmap: Bitmap): BatchOutcome {
        host.ensureEnginesReady(config.detEngine, config.ocrEngine)

        val (ppRecLang, hint) = ops.resolveRecLangV5(host.context, config.sourceLang)
        if (hint != null) withContext(Dispatchers.Main) { host.onToast(hint, true) }
        // 非默认模型时提示
        if (ppRecLang != null && ppRecLang != PPOcrV5Engine.RecLang.ZH && ppRecLang != PPOcrV5Engine.RecLang.JA) {
            withContext(Dispatchers.Main) {
                host.onToast(host.context.getString(R.string.toast_using_dedicated_model, ppRecLang.code), false)
            }
        }
        if (ppRecLang == null) return BatchOutcome.NotApplicable

        LogCollector.d(TAG, "ppOcrV5: 开始检测")
        val detSpan = host.traceRecorder?.beginSpan(
            com.moe.starflow.telemetry.TraceLane.OCR,
            com.moe.starflow.telemetry.TraceSpanKind.OCR,
            "PP-OCRv5 DET",
            lockState = "OcrLock",
            fn = "detectLinesV5()",
        )
        val textLines = try {
            ops.detectLinesV5(host.context, bitmap, config.textDirection)
        } finally {
            detSpan?.end()
        }
        if (textLines.isEmpty()) {
            LogCollector.d(TAG, "ppOcrV5: 未检测到文字")
            if (!config.isAutoTranslating) {
                withContext(Dispatchers.Main) { host.onToast(host.context.getString(R.string.no_text_found), true) }
            }
            // 旧实现此处直接 return true（不调 finalizeIncremental）—— 见 BatchOutcome.HandledEmpty
            return BatchOutcome.HandledEmpty
        }

        if (textLines.size <= INCREMENTAL_THRESHOLD) {
            LogCollector.d(TAG, "ppOcrV5: ${textLines.size} 行复用本次 DET，单批识别")
            val singleRecSpan = host.traceRecorder?.beginSpan(
                com.moe.starflow.telemetry.TraceLane.OCR,
                com.moe.starflow.telemetry.TraceSpanKind.OCR,
                "PP-OCRv5 单批 REC (${textLines.size}行)",
                lockState = "OcrLock",
                fn = "recognizePpBatchV5()",
            )
            val blocks = try {
                recognizePpBatchV5(textLines, ppRecLang, bitmap)
            } finally {
                singleRecSpan?.end()
            }
            return translateDetectedPp(blocks)
        }

        val (bubbleMask, firstBatch, secondBatch) = try {
            val bpEnabled = com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(host.context)
            )
            val bpSpan = if (bpEnabled) {
                host.traceRecorder?.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.ERASE,
                    com.moe.starflow.telemetry.TraceSpanKind.ERASE,
                    "BubblePop 气泡掩膜",
                    lockState = "OcrLock · 合并辅助",
                    fn = "resolveBubbleMaskForMerge()",
                )
            } else null
            val mask = try {
                PPOcrPostProcessing.resolveBubbleMaskForMerge(host.context, bitmap)
            } finally {
                bpSpan?.end()
            }
            val groups = MangaSpatialGrouping.groupByProximity(textLines, { it.rect }, "PP-OCRv5", mask)
            val (first, second) = MangaSpatialGrouping.splitAtGroupBoundaries(groups, FIRST_BATCH_FRACTION, FIRST_BATCH_DIVISOR)
            Triple(mask, first, second)
        } catch (t: Throwable) {
            textLines.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw t
        }
        if (secondBatch.isEmpty()) {
            LogCollector.d(TAG, "ppOcrV5: 仅 1 个气泡分组，单批识别")
            val singleRecSpan = host.traceRecorder?.beginSpan(
                com.moe.starflow.telemetry.TraceLane.OCR,
                com.moe.starflow.telemetry.TraceSpanKind.OCR,
                "PP-OCRv5 单组 REC (${firstBatch.size}行)",
                lockState = "OcrLock",
                fn = "recognizePpBatchV5()",
            )
            val blocks = try {
                recognizePpBatchV5(firstBatch, ppRecLang, bitmap, bubbleMask, bubbleMaskResolved = true)
            } finally {
                singleRecSpan?.end()
            }
            return translateDetectedPp(blocks)
        }
        LogCollector.d(TAG, "ppOcrV5: 第一批 ${firstBatch.size} 行，第二批 ${secondBatch.size} 行")

        var ocrJob: Deferred<List<TextBlockInfo>>? = null
        val batchProgress = SplitTwoBatchProgress()
        try {
            batchProgress.onOcrBatch(1)
            val rec1Span = host.traceRecorder?.beginSpan(
                com.moe.starflow.telemetry.TraceLane.OCR,
                com.moe.starflow.telemetry.TraceSpanKind.OCR,
                "第 1 批 REC (${firstBatch.size}行)",
                lockState = "OcrLock",
                fn = "recognizePpBatchV5(1/2)",
            )
            val firstTextBlocks = try {
                recognizePpBatchV5(firstBatch, ppRecLang, bitmap, bubbleMask, bubbleMaskResolved = true)
            } finally {
                rec1Span?.end()
            }
            LogCollector.d(TAG, "ppOcrV5: 第一批 OCR ${firstTextBlocks.size} 个文字块")

            val firstBubbleRegions = if (firstTextBlocks.isEmpty()) {
                emptyList()
            } else {
                MangaSpatialGrouping.textBlocksToBubbleRegions(firstTextBlocks, config.textDirection)
            }
            batchProgress.onOcrBatch(2)
            val traceCtx = currentCoroutineContext()[com.moe.starflow.utils.TraceLogContext] ?: kotlin.coroutines.EmptyCoroutineContext
            val ocr = scope.async(Dispatchers.IO + com.moe.starflow.manga.engine.OcrExecution.context() + traceCtx) {
                val rec2Span = host.traceRecorder?.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.OCR,
                    com.moe.starflow.telemetry.TraceSpanKind.OCR,
                    "第 2 批 REC (${secondBatch.size}行)",
                    lockState = "OcrLock",
                    fn = "recognizePpBatchV5(2/2)",
                )
                try {
                    recognizePpBatchV5(secondBatch, ppRecLang, bitmap, bubbleMask, bubbleMaskResolved = true)
                } finally {
                    rec2Span?.end()
                }
            }
            ocrJob = ocr
            val batch = translateFirstThenSecondBatch(firstBubbleRegions, ocr, batchProgress)

            if (batch.bubbles.isEmpty() && !batch.recognizedAny) {
                LogCollector.d(TAG, "ppOcrV5: 两批均无文字块")
                if (!config.isAutoTranslating) {
                    withContext(Dispatchers.Main) {
                        host.onToast(host.context.getString(R.string.no_text_found), true)
                    }
                }
                return BatchOutcome.HandledEmpty
            }
            return handledOutcome(batch.bubbles)
        } catch (e: TranslationCancelledException) {
            // 用户停止翻译：重抛让 collector 识别为取消，绝不回退重新 OCR
            cancelAndJoinQuietly(ocrJob)
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程被取消（退出阅读器 / 关服务 / 双击暂停）：CancellationException 也是 Exception，
            // 落到下面那个 catch 就会被记成「批次失败」并回退重跑 OCR（本文件的单批识别
            // ocrBatch* 第 366/408 行就是这么处理的，这里必须一致）——重抛才是取消的语义
            cancelAndJoinQuietly(ocrJob)
            // 取消同样要回收第二批裁剪图：它不属于任何缓存，不回收就等 GC，下一批还要再分配一批
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: OcrMemoryException) {
            cancelAndJoinQuietly(ocrJob)
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: Exception) {
            if (e is java.io.IOException && !LogCollector.isVerboseDebugEnabled()) {
                LogCollector.w(TAG, "ppOcrV5: 失败: ${e.message ?: e.javaClass.simpleName}")
            } else {
                LogCollector.e(TAG, "ppOcrV5: 失败", e)
            }
            // 必须先 join 等第二批 OCR 真正退出，再回收它的裁剪图（见 cancelAndJoinQuietly）
            cancelAndJoinQuietly(ocrJob)
            // 回收未处理的裁剪图片（firstBatch 已在 recognizePpBatchV5 内部回收，跳过）
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        }
    }

    // ========== 路线② PP-OCRv6 独立 ==========

    private suspend fun ppOcrV6(bitmap: Bitmap): BatchOutcome {
        host.ensureEnginesReady(config.detEngine, config.ocrEngine)

        LogCollector.d(TAG, "ppOcrV6: 开始检测")
        val detSpan = host.traceRecorder?.beginSpan(
            com.moe.starflow.telemetry.TraceLane.OCR,
            com.moe.starflow.telemetry.TraceSpanKind.OCR,
            "PP-OCRv6 DET",
            lockState = "OcrLock",
            fn = "detectLinesV6()",
        )
        val textLines = try {
            ops.detectLinesV6(host.context, bitmap, config.textDirection)
        } finally {
            detSpan?.end()
        }
        if (textLines.isEmpty()) {
            LogCollector.d(TAG, "ppOcrV6: 未检测到文字")
            if (!config.isAutoTranslating) {
                withContext(Dispatchers.Main) { host.onToast(host.context.getString(R.string.no_text_found), true) }
            }
            // 旧实现此处直接 return true（不调 finalizeIncremental）—— 见 BatchOutcome.HandledEmpty
            return BatchOutcome.HandledEmpty
        }

        if (textLines.size <= INCREMENTAL_THRESHOLD) {
            LogCollector.d(TAG, "ppOcrV6: ${textLines.size} 行复用本次 DET，单批识别")
            val singleRecSpan = host.traceRecorder?.beginSpan(
                com.moe.starflow.telemetry.TraceLane.OCR,
                com.moe.starflow.telemetry.TraceSpanKind.OCR,
                "PP-OCRv6 单批 REC (${textLines.size}行)",
                lockState = "OcrLock",
                fn = "recognizePpBatchV6()",
            )
            val blocks = try {
                recognizePpBatchV6(textLines, bitmap)
            } finally {
                singleRecSpan?.end()
            }
            return translateDetectedPp(blocks)
        }

        val (bubbleMask, firstBatch, secondBatch) = try {
            val bpEnabled = com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(host.context)
            )
            val bpSpan = if (bpEnabled) {
                host.traceRecorder?.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.ERASE,
                    com.moe.starflow.telemetry.TraceSpanKind.ERASE,
                    "BubblePop 气泡掩膜",
                    lockState = "OcrLock · 合并辅助",
                    fn = "resolveBubbleMaskForMerge()",
                )
            } else null
            val mask = try {
                PPOcrPostProcessing.resolveBubbleMaskForMerge(host.context, bitmap)
            } finally {
                bpSpan?.end()
            }
            val groups = MangaSpatialGrouping.groupByProximity(textLines, { it.rect }, "PP-OCRv6", mask)
            val (first, second) = MangaSpatialGrouping.splitAtGroupBoundaries(groups, FIRST_BATCH_FRACTION, FIRST_BATCH_DIVISOR)
            Triple(mask, first, second)
        } catch (t: Throwable) {
            textLines.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw t
        }
        if (secondBatch.isEmpty()) {
            LogCollector.d(TAG, "ppOcrV6: 仅 1 个气泡分组，单批识别")
            val singleRecSpan = host.traceRecorder?.beginSpan(
                com.moe.starflow.telemetry.TraceLane.OCR,
                com.moe.starflow.telemetry.TraceSpanKind.OCR,
                "PP-OCRv6 单组 REC (${firstBatch.size}行)",
                lockState = "OcrLock",
                fn = "recognizePpBatchV6()",
            )
            val blocks = try {
                recognizePpBatchV6(firstBatch, bitmap, bubbleMask, bubbleMaskResolved = true)
            } finally {
                singleRecSpan?.end()
            }
            return translateDetectedPp(blocks)
        }
        LogCollector.d(TAG, "ppOcrV6: 第一批 ${firstBatch.size} 行，第二批 ${secondBatch.size} 行")

        var ocrJob: Deferred<List<TextBlockInfo>>? = null
        val batchProgress = SplitTwoBatchProgress()
        try {
            batchProgress.onOcrBatch(1)
            val rec1Span = host.traceRecorder?.beginSpan(
                com.moe.starflow.telemetry.TraceLane.OCR,
                com.moe.starflow.telemetry.TraceSpanKind.OCR,
                "第 1 批 REC (${firstBatch.size}行)",
                lockState = "OcrLock",
                fn = "recognizePpBatchV6(1/2)",
            )
            val firstTextBlocks = try {
                recognizePpBatchV6(firstBatch, bitmap, bubbleMask, bubbleMaskResolved = true)
            } finally {
                rec1Span?.end()
            }
            LogCollector.d(TAG, "ppOcrV6: 第一批 OCR ${firstTextBlocks.size} 个文字块")

            val firstBubbleRegions = if (firstTextBlocks.isEmpty()) {
                emptyList()
            } else {
                MangaSpatialGrouping.textBlocksToBubbleRegions(firstTextBlocks, config.textDirection)
            }
            batchProgress.onOcrBatch(2)
            val traceCtx = currentCoroutineContext()[com.moe.starflow.utils.TraceLogContext] ?: kotlin.coroutines.EmptyCoroutineContext
            val ocr = scope.async(Dispatchers.IO + com.moe.starflow.manga.engine.OcrExecution.context() + traceCtx) {
                val rec2Span = host.traceRecorder?.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.OCR,
                    com.moe.starflow.telemetry.TraceSpanKind.OCR,
                    "第 2 批 REC (${secondBatch.size}行)",
                    lockState = "OcrLock",
                    fn = "recognizePpBatchV6(2/2)",
                )
                try {
                    recognizePpBatchV6(secondBatch, bitmap, bubbleMask, bubbleMaskResolved = true)
                } finally {
                    rec2Span?.end()
                }
            }
            ocrJob = ocr
            val batch = translateFirstThenSecondBatch(firstBubbleRegions, ocr, batchProgress)

            if (batch.bubbles.isEmpty() && !batch.recognizedAny) {
                LogCollector.d(TAG, "ppOcrV6: 两批均无文字块")
                if (!config.isAutoTranslating) {
                    withContext(Dispatchers.Main) {
                        host.onToast(host.context.getString(R.string.no_text_found), true)
                    }
                }
                return BatchOutcome.HandledEmpty
            }
            return handledOutcome(batch.bubbles)
        } catch (e: TranslationCancelledException) {
            cancelAndJoinQuietly(ocrJob)
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程被取消（退出阅读器 / 关服务 / 双击暂停）：CancellationException 也是 Exception，
            // 落到下面那个 catch 就会被记成「批次失败」并回退重跑 OCR（本文件的单批识别
            // ocrBatch* 第 366/408 行就是这么处理的，这里必须一致）——重抛才是取消的语义
            cancelAndJoinQuietly(ocrJob)
            // 取消同样要回收第二批裁剪图：它不属于任何缓存，不回收就等 GC，下一批还要再分配一批
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: OcrMemoryException) {
            cancelAndJoinQuietly(ocrJob)
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: Exception) {
            if (e is java.io.IOException && !LogCollector.isVerboseDebugEnabled()) {
                LogCollector.w(TAG, "ppOcrV6: 失败: ${e.message ?: e.javaClass.simpleName}")
            } else {
                LogCollector.e(TAG, "ppOcrV6: 失败", e)
            }
            // 必须先 join 等第二批 OCR 真正退出，再回收它的裁剪图（见 cancelAndJoinQuietly）
            cancelAndJoinQuietly(ocrJob)
            secondBatch.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        }
    }

    // ========== 逐气泡真流水线（PER_BUBBLE：边 OCR 边并发发请求）==========

    /** RT-DETR + MangaOcr：Encoder 一次推理 → Decoder 每解完 1 个气泡立即并发发翻译请求。 */
    private suspend fun rtDetrMangaOcrStreaming(bitmap: Bitmap): BatchOutcome {
        host.ensureEnginesReady(config.detEngine, config.ocrEngine)
        LogCollector.d(TAG, "rtDetrMangaOcrStreaming: 开始检测+裁剪, keepTextFree=${config.keepTextFree}")
        val detSpan = host.traceRecorder?.beginSpan(
            com.moe.starflow.telemetry.TraceLane.OCR,
            com.moe.starflow.telemetry.TraceSpanKind.OCR,
            "RT-DETR 检测",
            lockState = "OcrLock",
            fn = "detectBubblesRTDetr()",
        )
        val croppedBubbles = try {
            ops.detectBubblesRTDetr(bitmap, config.keepTextFree)
        } finally {
            detSpan?.end()
        }
        if (croppedBubbles.isEmpty()) {
            if (!config.isAutoTranslating) {
                withContext(Dispatchers.Main) { host.onToast(host.context.getString(R.string.no_text_found), true) }
            }
            return BatchOutcome.HandledEmpty
        }

        val sorted = MangaSpatialGrouping.sortByMangaReadingOrder(croppedBubbles)
        val tracker = ParallelProgressTracker(sorted.size)
        val dispatcher = PerBubbleStreamingDispatcher(tracker)
        val decodedCount = AtomicInteger(0)
        val allRegionsByIndex = java.util.concurrent.ConcurrentHashMap<Int, List<BubbleRegion>>()
        try {
            tracker.onOcrProgress(1)
            val batch = coroutineScope {
                val recSpan = host.traceRecorder?.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.OCR,
                    com.moe.starflow.telemetry.TraceSpanKind.OCR,
                    "流式 REC (${sorted.size}泡)",
                    lockState = "OcrLock",
                    fn = "recognizeCroppedBubblesStreaming()",
                )
                try {
                    ops.recognizeCroppedBubblesStreaming(sorted, config.sourceLang, config.rtTextDirection) { index, block ->
                        val done = decodedCount.incrementAndGet()
                        if (done < sorted.size) tracker.onOcrProgress(done + 1)
                        val regions = MangaSpatialGrouping.textBlocksToBubbleRegions(listOf(block), config.renderTextDirection)
                        allRegionsByIndex[index] = regions
                        dispatcher.submit(this, regions, orderBase = index * 1024)
                    }
                } finally {
                    recSpan?.end()
                }
                tracker.onOcrFinished()
                host.onAllOcrFinished()
                val orderedRegions = allRegionsByIndex.entries.sortedBy { it.key }.flatMap { it.value }
                if (orderedRegions.isNotEmpty() && !host.isCancelled()) {
                    host.onAllOcrBubblesReady(orderedRegions)
                }
                dispatcher.awaitAllAndCollect()
            }
            if (batch.bubbles.isEmpty() && !batch.recognizedAny) {
                if (!config.isAutoTranslating) {
                    withContext(Dispatchers.Main) { host.onToast(host.context.getString(R.string.no_text_found), true) }
                }
                return BatchOutcome.HandledEmpty
            }
            return handledOutcome(batch.bubbles)
        } catch (e: TranslationCancelledException) {
            sorted.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            sorted.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: OcrMemoryException) {
            sorted.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        } catch (e: Exception) {
            sorted.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw e
        }
    }

    /** PP-OCRv5：DET + 空间气泡分组 → 逐气泡组 Rec+合并，每识别完 1 组立刻并发发请求。 */
    private suspend fun ppOcrV5Streaming(bitmap: Bitmap): BatchOutcome {
        host.ensureEnginesReady(config.detEngine, config.ocrEngine)
        val (ppRecLang, hint) = ops.resolveRecLangV5(host.context, config.sourceLang)
        if (hint != null) withContext(Dispatchers.Main) { host.onToast(hint, true) }
        if (ppRecLang != null && ppRecLang != PPOcrV5Engine.RecLang.ZH && ppRecLang != PPOcrV5Engine.RecLang.JA) {
            withContext(Dispatchers.Main) {
                host.onToast(host.context.getString(R.string.toast_using_dedicated_model, ppRecLang.code), false)
            }
        }
        if (ppRecLang == null) return BatchOutcome.NotApplicable

        val detSpan = host.traceRecorder?.beginSpan(
            com.moe.starflow.telemetry.TraceLane.OCR,
            com.moe.starflow.telemetry.TraceSpanKind.OCR,
            "PP-OCRv5 DET",
            lockState = "OcrLock",
            fn = "detectLinesV5()",
        )
        val textLines = try {
            ops.detectLinesV5(host.context, bitmap, config.textDirection)
        } finally {
            detSpan?.end()
        }
        if (textLines.isEmpty()) {
            if (!config.isAutoTranslating) {
                withContext(Dispatchers.Main) { host.onToast(host.context.getString(R.string.no_text_found), true) }
            }
            return BatchOutcome.HandledEmpty
        }

        val (bubbleMask, groups) = try {
            val bpEnabled = com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(host.context)
            )
            val bpSpan = if (bpEnabled) {
                host.traceRecorder?.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.ERASE,
                    com.moe.starflow.telemetry.TraceSpanKind.ERASE,
                    "BubblePop 气泡掩膜",
                    lockState = "OcrLock · 合并辅助",
                    fn = "resolveBubbleMaskForMerge()",
                )
            } else null
            val mask = try {
                PPOcrPostProcessing.resolveBubbleMaskForMerge(host.context, bitmap)
            } finally {
                bpSpan?.end()
            }
            mask to MangaSpatialGrouping.groupByProximity(textLines, { it.rect }, "PP-OCRv5", mask)
        } catch (t: Throwable) {
            textLines.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw t
        }
        LogCollector.d(TAG, "ppOcrV5Streaming: ${textLines.size} 行分为 ${groups.size} 个气泡组，开始边识边翻")
        return runPpGroupsStreaming(groups) { group ->
            recognizePpBatchV5(group, ppRecLang, bitmap, bubbleMask, bubbleMaskResolved = true)
        }
    }

    /** PP-OCRv6：DET + 空间气泡分组 → 逐气泡组 Rec+合并，每识别完 1 组立刻并发发请求。 */
    private suspend fun ppOcrV6Streaming(bitmap: Bitmap): BatchOutcome {
        host.ensureEnginesReady(config.detEngine, config.ocrEngine)
        val detSpan = host.traceRecorder?.beginSpan(
            com.moe.starflow.telemetry.TraceLane.OCR,
            com.moe.starflow.telemetry.TraceSpanKind.OCR,
            "PP-OCRv6 DET",
            lockState = "OcrLock",
            fn = "detectLinesV6()",
        )
        val textLines = try {
            ops.detectLinesV6(host.context, bitmap, config.textDirection)
        } finally {
            detSpan?.end()
        }
        if (textLines.isEmpty()) {
            if (!config.isAutoTranslating) {
                withContext(Dispatchers.Main) { host.onToast(host.context.getString(R.string.no_text_found), true) }
            }
            return BatchOutcome.HandledEmpty
        }

        val (bubbleMask, groups) = try {
            val bpEnabled = com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(host.context)
            )
            val bpSpan = if (bpEnabled) {
                host.traceRecorder?.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.ERASE,
                    com.moe.starflow.telemetry.TraceSpanKind.ERASE,
                    "BubblePop 气泡掩膜",
                    lockState = "OcrLock · 合并辅助",
                    fn = "resolveBubbleMaskForMerge()",
                )
            } else null
            val mask = try {
                PPOcrPostProcessing.resolveBubbleMaskForMerge(host.context, bitmap)
            } finally {
                bpSpan?.end()
            }
            mask to MangaSpatialGrouping.groupByProximity(textLines, { it.rect }, "PP-OCRv6", mask)
        } catch (t: Throwable) {
            textLines.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            throw t
        }
        LogCollector.d(TAG, "ppOcrV6Streaming: ${textLines.size} 行分为 ${groups.size} 个气泡组，开始边识边翻")
        return runPpGroupsStreaming(groups) { group ->
            recognizePpBatchV6(group, bitmap, bubbleMask, bubbleMaskResolved = true)
        }
    }

    private suspend fun runPpGroupsStreaming(
        groups: List<List<CroppedTextLine>>,
        recognizeGroup: suspend (List<CroppedTextLine>) -> List<TextBlockInfo>,
    ): BatchOutcome {
        val tracker = ParallelProgressTracker(groups.size)
        val dispatcher = PerBubbleStreamingDispatcher(tracker)
        val allRegions = mutableListOf<BubbleRegion>()
        var nextGroupIdx = 0
        try {
            val batch = coroutineScope {
                for (group in groups) {
                    if (host.isCancelled()) throw TranslationCancelledException()
                    nextGroupIdx++
                    tracker.onOcrProgress(nextGroupIdx)
                    val recSpan = host.traceRecorder?.beginSpan(
                        com.moe.starflow.telemetry.TraceLane.OCR,
                        com.moe.starflow.telemetry.TraceSpanKind.OCR,
                        "组 $nextGroupIdx/${groups.size} REC (${group.size}行)",
                        lockState = "OcrLock",
                        fn = "recognizePpBatch(streaming)",
                    )
                    val blocks = try {
                        recognizeGroup(group)
                    } finally {
                        recSpan?.end()
                    }
                    if (blocks.isNotEmpty()) {
                        val regions = MangaSpatialGrouping.textBlocksToBubbleRegions(blocks, config.textDirection)
                        allRegions += regions
                        dispatcher.submit(this, regions)
                    }
                }
                tracker.onOcrFinished()
                host.onAllOcrFinished()
                if (allRegions.isNotEmpty() && !host.isCancelled()) {
                    host.onAllOcrBubblesReady(allRegions.toList())
                }
                dispatcher.awaitAllAndCollect()
            }
            if (batch.bubbles.isEmpty() && !batch.recognizedAny) {
                if (!config.isAutoTranslating) {
                    withContext(Dispatchers.Main) { host.onToast(host.context.getString(R.string.no_text_found), true) }
                }
                return BatchOutcome.HandledEmpty
            }
            return handledOutcome(batch.bubbles)
        } finally {
            // 取消或中途异常时（含当前正在识别的组内异常），确保所有未回收裁剪图全部释放
            for (group in groups) {
                group.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
            }
        }
    }

    /** DET has already run. Complete small pages without asking the host for ordinary OCR. */
    private suspend fun translateDetectedPp(blocks: List<TextBlockInfo>): BatchOutcome {
        host.onAllOcrFinished()
        if (blocks.isEmpty()) {
            if (!config.isAutoTranslating) withContext(Dispatchers.Main) {
                host.onToast(host.context.getString(R.string.no_text_found), true)
            }
            return BatchOutcome.HandledEmpty
        }
        val regions = MangaSpatialGrouping.textBlocksToBubbleRegions(blocks, config.textDirection)
        if (regions.isNotEmpty() && !host.isCancelled()) {
            host.onAllOcrBubblesReady(regions)
        }
        withContext(Dispatchers.Main) {
            host.onProgress(R.string.translating_do_not_tap)
            host.onBallState(BallStateManager.State.Translating)
        }
        return handledOutcome(translateWithCache(regions))
    }

    // ========== 单批识别（PP-OCRv5 / v6）==========

    /** 识别单批：OCR → TextRegionMerger 合并 → TextBlockInfo（原 `incrementalPPOcrV5.recognizeBatch`）。 */
    private suspend fun recognizePpBatchV5(
        batch: List<CroppedTextLine>,
        lang: PPOcrV5Engine.RecLang,
        source: Bitmap,
        precomputedBubbleMask: BubbleMaskPage? = null,
        bubbleMaskResolved: Boolean = false,
    ): List<TextBlockInfo> {
        val crops = batch.map { it.croppedBitmap }
        val rects = batch.map { it.rect }
        val angles = batch.map { it.angle }
        val centers = batch.map { PointF(it.centerX, it.centerY) }
        val recResults = try {
            withContext(Dispatchers.IO + com.moe.starflow.manga.engine.OcrExecution.context()) {
                ops.recognizeV5(host.context, crops, lang)
            }
        } catch (e: java.io.FileNotFoundException) {
            host.onError(host.context.getString(R.string.error_rec_model_load_failed, e.message))
            host.onBallState(BallStateManager.State.Error)
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程取消（用户停止翻译 / 新任务取代第二批 OCR）：不是模型错误，直接重抛不显示错误
            throw e
        } catch (e: OcrMemoryException) {
            host.onError(host.context.getString(R.string.error_ocr_memory))
            host.onBallState(BallStateManager.State.Error)
            throw e
        } catch (e: Exception) {
            host.onError(host.context.getString(R.string.error_rec_model_exception, e.message))
            host.onBallState(BallStateManager.State.Error)
            throw e
        } finally {
            crops.forEach { if (!it.isRecycled) it.recycle() }
        }
        // TextRegionMerger 识别后合并
        val mergedInput = PPOcrV5Engine.recResultsToTextLines(recResults, rects, angles, centers, batch.map { it.originalGeometry })
        val allMerged = withContext(Dispatchers.Default) {
            TextRegionMerger.refreshParams(host.context)
            val bubbleMask = if (bubbleMaskResolved) {
                precomputedBubbleMask
            } else {
                PPOcrPostProcessing.resolveBubbleMaskForMerge(host.context, source)
            }
            TextRegionMerger.merge(
                mergedInput.map { it.toTextRegion() },
                verticalDirection = config.textDirection,
                source = source,
                bubbleMask = bubbleMask
            )
        }
        // 合并后内容过滤
        val (mergedRegions, contentDiscarded) = PPOcrPostProcessing.filterMergedRegions(allMerged)
        LogCollector.d(
            TAG,
            "recognizePpBatchV5: ${mergedInput.size} 行 → ${allMerged.size} 合并 → 内容丢弃${contentDiscarded.size} → ${mergedRegions.size} 输出"
        )
        return mergedRegions.map { it.toTextBlockInfo(batch.firstOrNull()?.originalGeometry?.source) }.filter { it.text.isNotBlank() }
    }

    /** 识别单批：OCR → TextRegionMerger 合并 → TextBlockInfo（原 `incrementalPPOcrV6.recognizeBatch`）。 */
    private suspend fun recognizePpBatchV6(
        batch: List<CroppedTextLine>,
        source: Bitmap,
        precomputedBubbleMask: BubbleMaskPage? = null,
        bubbleMaskResolved: Boolean = false,
    ): List<TextBlockInfo> {
        val crops = batch.map { it.croppedBitmap }
        val rects = batch.map { it.rect }
        val angles = batch.map { it.angle }
        val centers = batch.map { PointF(it.centerX, it.centerY) }
        val recResults = try {
            withContext(Dispatchers.IO + com.moe.starflow.manga.engine.OcrExecution.context()) {
                ops.recognizeV6(host.context, crops)
            }
        } catch (e: java.io.FileNotFoundException) {
            host.onError(host.context.getString(R.string.error_rec_model_load_failed, e.message))
            host.onBallState(BallStateManager.State.Error)
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OcrMemoryException) {
            host.onError(host.context.getString(R.string.error_ocr_memory))
            host.onBallState(BallStateManager.State.Error)
            throw e
        } catch (e: Exception) {
            host.onError(host.context.getString(R.string.error_rec_model_exception, e.message))
            host.onBallState(BallStateManager.State.Error)
            throw e
        } finally {
            crops.forEach { if (!it.isRecycled) it.recycle() }
        }
        val mergedInput = PPOcrV6Engine.recResultsToTextLines(recResults, rects, angles, centers, batch.map { it.originalGeometry })
        val allMerged = withContext(Dispatchers.Default) {
            TextRegionMerger.refreshParams(host.context)
            val bubbleMask = if (bubbleMaskResolved) {
                precomputedBubbleMask
            } else {
                PPOcrPostProcessing.resolveBubbleMaskForMerge(host.context, source)
            }
            TextRegionMerger.merge(
                mergedInput.map { it.toTextRegion() },
                verticalDirection = config.textDirection,
                source = source,
                bubbleMask = bubbleMask
            )
        }
        val (mergedRegions, contentDiscarded) = PPOcrPostProcessing.filterMergedRegions(allMerged)
        LogCollector.d(
            TAG,
            "recognizePpBatchV6: ${mergedInput.size} 行 → ${allMerged.size} 合并 → 内容丢弃${contentDiscarded.size} → ${mergedRegions.size} 输出"
        )
        return mergedRegions.map { it.toTextBlockInfo(batch.firstOrNull()?.originalGeometry?.source) }.filter { it.text.isNotBlank() }
    }

    /** 保护并发批次对 host.textCache() 与 cacheStats 的共享读写。 */
    private val pipelineCacheLock = Any()

    /** 本次 [run] 的文本缓存累计统计（两条路线各自持有实例，由面板相加）。 */
    val cacheStats = TextCacheStats()

    /** 本次 [run] 的部分气泡失败统计（例如接口内容审核拦截、单条超时/限流）。 */
    val partialFailureStats = PartialFailureStats()

    // ========== 批次内翻译（含文本级缓存）==========

    private fun currentCacheScopeKey(): String = RegionCacheManager.scopeKeyFor(
        sourceLang = config.sourceLang,
        targetLang = config.targetLang,
        engineKey = host.translator?.effectiveEngineName.orEmpty(),
        configFingerprint = runCatching {
            translationapi.TranslatorFactory.textConfigFingerprint(host.context, config.prefs)
        }.getOrDefault(""),
    )

    /**
     * 翻译一批气泡（原 `incrementalTranslateBubbles`）：先查文本级缓存（精确 + 模糊），
     * 未命中的才走翻译 API，并按原始阅读顺序回填缓存与 API 译文。
     *
     * **public**：截屏翻译的普通路径（Hy-MT2 流式）也要调它。
     */
    suspend fun translateWithCache(
        bubbles: List<BubbleRegion>,
        forceContext: Boolean = false,
        requestModeOverride: com.moe.starflow.manga.config.MangaPageRequestMode? = null,
        suppressProgress: Boolean = false,
        contextHistoryOverride: java.util.LinkedList<Pair<String, String>>? = null,
        onPartialBubbles: (List<TranslatedBubble>) -> Unit = {},
    ): List<TranslatedBubble> {
        if (bubbles.isEmpty()) return emptyList()
        // 用户已停止翻译：OCR 等耗时段结束后立即终止，避免继续走翻译/渲染残留进度条
        if (host.isCancelled()) throw TranslationCancelledException()

        // 缓存统计按「单次调用」累计：一条路线里两批各调一次，面板侧再相加
        var candidates = 0
        var cacheHits = 0
        val cache = host.textCache()
        val scopeKey = currentCacheScopeKey()
        LogCollector.d(
            TAG,
            "translateWithCache: ${bubbles.size} bubbles, forceContext=$forceContext, skipTextCache=${config.skipTextCache}, cacheSize=${synchronized(pipelineCacheLock) { cache.size() }}"
        )

        // 文本级缓存：先精确匹配（快速路径），再模糊匹配（编辑距离），按原始槽位记录以保持阅读顺序
        val cachedBySlot = LinkedHashMap<Int, TranslatedBubble>()
        val needApiSlots = ArrayList<Int>()
        val needTranslation = mutableListOf<BubbleRegion>()

        synchronized(pipelineCacheLock) {
            for (bubble in bubbles) {
                val combinedText = bubble.texts.map { TranslateUtils.cleanOcrText(it) }
                    .filter { it.isNotBlank() }.joinToString("")
                if (combinedText.isBlank()) continue
                val slot = candidates++   // 有文字可判定的气泡，无论后面走缓存还是 API

                if (config.skipTextCache) {
                    needApiSlots += slot
                    needTranslation.add(bubble)
                    continue
                }

                // 精确匹配（按语向 + 引擎/配置作用域隔离）
                val exactMatch = cache.findExact(combinedText, combinedText.hashCode(), scopeKey)
                if (exactMatch != null) {
                    cacheHits++
                    cachedBySlot[slot] = bubble.toTranslated(exactMatch.translation, isInMemoryCache = true)
                    cache.remove(exactMatch)
                    cache.add(exactMatch.copy(translatedAt = System.currentTimeMillis()))
                    LogCollector.d(
                        TAG,
                        "Text cache hit (exact): '${combinedText.take(20)}' → '${exactMatch.translation.take(20)}'"
                    )
                } else {
                    // 模糊匹配：编辑距离自适应阈值（同作用域内匹配）
                    val fuzzyMatch = cache.findFuzzyMatch(combinedText, scopeKey)
                    if (fuzzyMatch != null) {
                        cacheHits++
                        cachedBySlot[slot] = bubble.toTranslated(fuzzyMatch.translation, fromCache = true)
                        cache.remove(fuzzyMatch)
                        cache.add(fuzzyMatch.copy(translatedAt = System.currentTimeMillis()))
                        LogCollector.d(
                            TAG,
                            "Text cache hit (fuzzy): '${combinedText.take(20)}' ~ '${fuzzyMatch.ocrText.take(20)}' → '${fuzzyMatch.translation.take(20)}'"
                        )
                    } else {
                        needApiSlots += slot
                        needTranslation.add(bubble)
                    }
                }
            }
        }

        fun mergeInReadingOrder(fresh: List<TranslatedBubble>): List<TranslatedBubble> {
            val ordered = arrayOfNulls<TranslatedBubble>(candidates)
            for ((idx, tb) in cachedBySlot) ordered[idx] = tb
            val matched = BooleanArray(needApiSlots.size)
            for (tb in fresh) {
                var targetK = -1
                // 优先按 originalGeometry 引用精确匹配，避免同页同尺寸矩形/乱序拼接错位
                if (tb.originalGeometry != null) {
                    for (k in needApiSlots.indices) {
                        if (!matched[k] && needTranslation[k].originalGeometry === tb.originalGeometry) {
                            targetK = k
                            break
                        }
                    }
                }
                if (targetK < 0) {
                    for (k in needApiSlots.indices) {
                        if (!matched[k] && needTranslation[k].rect == tb.rect) {
                            targetK = k
                            break
                        }
                    }
                }
                if (targetK < 0) targetK = matched.indexOfFirst { !it }
                if (targetK >= 0) {
                    matched[targetK] = true
                    ordered[needApiSlots[targetK]] = tb
                }
            }
            return ordered.filterNotNull()
        }

        if (needTranslation.isEmpty()) {
            synchronized(pipelineCacheLock) {
                cacheStats.candidates += candidates
                cacheStats.hits += cacheHits
            }
            val allCached = mergeInReadingOrder(emptyList())
            host.traceRecorder?.let { rec ->
                val now = rec.elapsedNowMs()
                rec.recordSpan(
                    com.moe.starflow.telemetry.TraceLane.CACHE,
                    com.moe.starflow.telemetry.TraceSpanKind.CACHE,
                    "文本缓存全命中 (${allCached.size}泡)",
                    startMs = now,
                    endMs = now,
                    fn = "translateWithCache()",
                )
                rec.markTtfp(now)
            }
            LogCollector.d(
                TAG,
                "translateWithCache: ${bubbles.size} 个气泡 -> $candidates 个有文字，全部命中文本缓存（0 次 API）；" +
                    "命中 ${allCached.size}/${candidates}（精确+模糊）"
            )
            return allCached
        }

        LogCollector.d(
            TAG,
            "translateWithCache: ${bubbles.size} 个气泡 -> $candidates 个有文字，缓存命中 $cacheHits，" +
                "需调 API ${needTranslation.size}"
        )
        // 用户已停止翻译：不重新显示「正在翻译」进度（避免取消后进度条残留/跳动）
        if (host.isCancelled()) throw TranslationCancelledException()
        if (!suppressProgress) {
            host.onProgress(R.string.manga_translating)
        }

        val apiSpan = host.traceRecorder?.beginSpan(
            com.moe.starflow.telemetry.TraceLane.API,
            com.moe.starflow.telemetry.TraceSpanKind.API,
            "翻译 API (${needTranslation.size}泡${if (cacheHits > 0) "·缓存$cacheHits" else ""})",
            lockState = if (forceContext) "带上下文" else "无上下文",
            fn = "translateWithCache()",
            stage = "API",
        )
        host.traceRecorder?.incrementApiCalls(1)
        // 用 translateBubbles 走和手动翻译完全相同的路径，流式增量也按原阅读顺序合并缓存命中项
        var apiError: Throwable? = null
        var partialSalvage: TranslateUtils.PartialTranslationException? = null
        val callFailedBubbles = java.util.Collections.synchronizedList(mutableListOf<TranslatedBubble>())
        val results = try {
            com.moe.starflow.utils.withTraceStage("API") {
                translateBubbles(
                    needTranslation,
                    forceContext,
                    requestModeOverride,
                    contextHistoryOverride,
                    onPartialBubbles = { partial ->
                        if (partial.isNotEmpty()) {
                            host.traceRecorder?.markTtfp()
                            onPartialBubbles(mergeInReadingOrder(partial))
                        }
                    },
                    suppressProgress = suppressProgress,
                    onCallPartialFailure = { info -> callFailedBubbles.addAll(info.failedBubbles) },
                )
            }
        } catch (e: TranslateUtils.PartialTranslationException) {
            apiError = e
            partialSalvage = e
            if (e.succeededBubbles.isEmpty() && cachedBySlot.isEmpty()) {
                // 仅在真正吞掉异常返回抢救/缓存结果时记账，避免重抛给外层 translateFirstThenSecondBatch 后重复记账 2 次
                throw e
            }
            partialFailureStats.record(TranslateUtils.PartialFailureInfo(e.failedBubbles.size, e.sampleError, e.failedBubbles))
            e.succeededBubbles + e.failedBubbles
        } catch (e: TranslationCancelledException) {
            apiError = e
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            apiError = e
            throw e
        } catch (e: Exception) {
            apiError = e
            val failed = regionsToFailedBubbles(needTranslation)
            val errMsg = e.message ?: e.javaClass.simpleName
            if (cachedBySlot.isNotEmpty()) {
                partialFailureStats.record(TranslateUtils.PartialFailureInfo(failed.size, errMsg, failed))
                failed
            } else {
                throw TranslateUtils.PartialTranslationException(
                    succeededBubbles = emptyList(),
                    failedBubbles = failed,
                    sampleError = errMsg,
                    cause = e,
                )
            }
        } finally {
            val err = apiError
            val salvage = partialSalvage
            if (salvage != null) {
                apiSpan?.end(
                    extraNote = "已抢救 ${salvage.succeededBubbles.size} 泡，失败 ${salvage.failedBubbles.size} 泡：${salvage.sampleError}",
                    overrideLabel = "API 部分失败 (${salvage.failedBubbles.size}/${needTranslation.size}泡)",
                    overrideKind = com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                )
            } else if (err != null && err !is kotlinx.coroutines.CancellationException && err !is TranslationCancelledException) {
                apiSpan?.end(
                    extraNote = err.message ?: err.javaClass.simpleName,
                    overrideLabel = "API 失败 (${needTranslation.size}泡)",
                    overrideKind = com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                )
            } else if (callFailedBubbles.isNotEmpty()) {
                apiSpan?.end(
                    extraNote = "部分气泡失败 (${callFailedBubbles.size}/${needTranslation.size}泡)",
                    overrideLabel = "API 部分失败 (${callFailedBubbles.size}/${needTranslation.size}泡)",
                    overrideKind = com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                )
            } else {
                apiSpan?.end()
            }
        }
        val combinedResults = if (callFailedBubbles.isNotEmpty()) results + callFailedBubbles else results
        if (combinedResults.any { !it.failed }) {
            host.traceRecorder?.markTtfp()
        }

        // 缓存翻译结果（仅缓存成功气泡）
        synchronized(pipelineCacheLock) {
            for (result in combinedResults) {
                if (result.failed) continue
                // ⚠️ 空译文**绝不入缓存**：解析错位/模型漏给产生的 "" 一旦写进缓存，同一阅读会话里
                // 相同（精确）或相似（模糊）的文本会直接命中、连 API 都不调 —— 表现为「换 API 也没用、
                // 同一句反复漏翻」。2026-09-25 日志实证：'NO, NO, NO,THAT'S NO' → '' 被缓存后一直复用。
                if (result.translatedText.isBlank()) {
                    LogCollector.w(TAG, "跳过缓存空译文: '${result.originalText.take(20)}'")
                    continue
                }
                val textHash = result.originalText.hashCode()
                cache.add(
                    RegionCacheManager.TranslatedRegion(
                        ocrText = result.originalText,
                        ocrTextHash = textHash,
                        translation = result.translatedText,
                        scopeKey = scopeKey,
                    )
                )
                LogCollector.v(
                    TAG,
                    "Cached bubble: '${result.originalText.take(20)}' → '${result.translatedText.take(20)}'"
                )
            }
            cacheStats.candidates += candidates
            cacheStats.hits += cacheHits
        }
        return mergeInReadingOrder(combinedResults)
    }

    /** 调底层翻译（原 `MangaFloatingService.translateBubbles` 包装）。 */
    private suspend fun translateBubbles(
        bubbles: List<BubbleRegion>,
        forceContext: Boolean = false,
        requestModeOverride: com.moe.starflow.manga.config.MangaPageRequestMode? = null,
        contextHistoryOverride: java.util.LinkedList<Pair<String, String>>? = null,
        onPartialBubbles: (List<TranslatedBubble>) -> Unit = {},
        suppressProgress: Boolean = false,
        onCallPartialFailure: (TranslateUtils.PartialFailureInfo) -> Unit = {},
    ): List<TranslatedBubble> {
        val translator = host.translator ?: throw RuntimeException("Translation API not initialized")
        val phaseCb: (String) -> Unit = if (suppressProgress) {
            {}
        } else {
            { phase ->
                when (phase) {
                    "prefill" -> host.onProgress(R.string.manga_reading)
                    "generate" -> host.onProgress(R.string.manga_translating)
                }
            }
        }
        return TranslateUtils.translateBubbles(
            translator, bubbles, config.sourceLang, config.targetLang, config.prefs,
            contextHistoryOverride ?: host.contextHistory(), forceContext,
            onPhase = phaseCb,
            onPartialBubbles = onPartialBubbles,
            isCancelled = { host.isCancelled() },  // 用户停止翻译 → waitForResult 立即解除等待，不再卡 35s
            onPartialFailure = {
                partialFailureStats.record(it)
                onCallPartialFailure(it)
            },
            requestMode = requestModeOverride ?: config.pageRequestMode,
        )
    }

    /** 把 OCR 文本映射成渲染用气泡（原 `incrementalTranslateBubbles` 内的 TranslatedBubble 构造）。 */
    private fun BubbleRegion.toTranslated(
        translated: String,
        isInMemoryCache: Boolean = false,
        fromCache: Boolean = false,
    ): TranslatedBubble = TranslatedBubble(
        rect = rect,
        originalText = texts.map { TranslateUtils.cleanOcrText(it) }.filter { it.isNotBlank() }.joinToString(""),
        translatedText = translated,
        backgroundColor = Color.TRANSPARENT,
        fontSize = fontSize,
        direction = direction,
        angle = angle,
        centerX = centerX,
        centerY = centerY,
        fromCache = fromCache,
        isInMemoryCache = isInMemoryCache,
        balloonRect = balloonRect,
        originalGeometry = originalGeometry,
    )

    /** TextRegionGroup → TextBlockInfo（原两条 PP 路线 `recognizeBatch` 末尾的映射，逐字保留）。 */
    private fun TextRegionGroup.toTextBlockInfo(source: OcrSourceGeometry?): TextBlockInfo = TextBlockInfo(
        text = texts.joinToString("\n"),
        boundingBox = rect,
        cornerPoints = null,
        isVertical = direction == TextDirection.VERTICAL_RL || direction == TextDirection.VERTICAL_LR,
        angle = angle,
        centerX = center.x,
        centerY = center.y,
        fontSize = fontSize,
        originalGeometry = source?.let { originalGeometryFrom(it) }
    )
}
