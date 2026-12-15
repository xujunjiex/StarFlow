package com.moe.starflow.novel.reader

import com.moe.starflow.data.NovelChapterStat
import com.moe.starflow.data.NovelFailureRow
import com.moe.starflow.novel.translate.NovelTranslateMode
import com.moe.starflow.novel.translate.NovelWaitingBatch
import com.moe.starflow.translate.batch.ChapterJob

/**
 * 宿主 → 面板的唯一构造出口（纯函数）。
 *
 * 参数全部显式传入，由 `NovelReaderActivity` 从宿主字段与 prefs 取值；
 * 新增宿主字段时把参数加到 [build] 并在 `NovelPanelHostState` 中落地，
 * 编译期就会强迫两边对齐，避免面板漏渲染某一项。
 */
object NovelPanelHostStateFactory {

    fun build(
        chapterIndex: Int,
        chapterStats: Map<Int, NovelChapterStat>,
        chapterTotals: Map<Int, Int>,
        chapterChars: Map<Int, Int>,
        chapterFailures: Map<Int, List<NovelFailureRow>>,
        translateMode: NovelTranslateMode,
        readerMode: Int,
        animation: Int,
        background: Int,
        statusColors: NovelStatusColors,
        customBackground: Int,
        customText: Int,
        fontName: String,
        autoTurn: Boolean,
        intervalSec: Int,
        debounceMs: Int,
        aheadBatches: Int,
        batchSize: Int,
        rotateLabel: String,
        keepParagraphsWhole: Boolean,
        isDarkPanel: Boolean,
        chapterJobs: Map<Int, ChapterJob>,
        waitingBatches: Map<Int, List<NovelWaitingBatch>>,
        activeBatches: Map<Int, List<NovelWaitingBatch>>,
        concurrency: Int,
        batchWarnIndex: Int,
        translateImages: Boolean,
    ): NovelPanelHostState = NovelPanelHostState(
        chapterIndex = chapterIndex,
        chapterStats = chapterStats,
        chapterTotals = chapterTotals.toMap(),
        chapterChars = chapterChars.toMap(),
        chapterFailures = chapterFailures,
        translateMode = translateMode,
        readerMode = readerMode,
        animation = animation,
        background = background,
        statusColors = statusColors,
        customBackground = customBackground,
        customText = customText,
        fontName = fontName,
        autoTurn = autoTurn,
        intervalSec = intervalSec,
        debounceMs = debounceMs,
        aheadBatches = aheadBatches,
        batchSize = batchSize,
        rotateLabel = rotateLabel,
        keepParagraphsWhole = keepParagraphsWhole,
        isDarkPanel = isDarkPanel,
        chapterJobs = chapterJobs,
        waitingBatches = waitingBatches,
        activeBatches = activeBatches,
        concurrency = concurrency,
        batchWarnIndex = batchWarnIndex,
        translateImages = translateImages,
    )
}
