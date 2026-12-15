package com.moe.starflow.novel.reader

import com.moe.starflow.data.NovelChapterStat
import com.moe.starflow.data.NovelFailureRow
import com.moe.starflow.novel.translate.NovelBatchWarning
import com.moe.starflow.novel.translate.NovelTranslateMode
import com.moe.starflow.novel.translate.NovelWaitingBatch
import com.moe.starflow.translate.batch.ChapterJob
import com.moe.starflow.translate.batch.ChapterJobState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `NovelPanelHostStateFactory.build` 是宿主 → 面板的唯一构造出口（纯函数）。
 *
 * 这里逐字段验证透传：漏传/串位会退回「某一项永远停在打开那一刻」的旧问题，
 * 且该类纯 JVM 可测，不需要 Robolectric 或源码文本守卫。
 */
class NovelPanelHostStateFactoryTest {

    @Test
    fun `build 完整透传全部宿主字段`() {
        val stats = mapOf(3 to NovelChapterStat(3, total = 11, success = 7))
        val totals = mapOf(4 to 21)
        val chars = mapOf(5 to 1234)
        val failures = mapOf(
            6 to listOf(NovelFailureRow(6, 2, "HTTP 429", "原文", "engine")),
        )
        val statusColors = NovelStatusColors(
            colors = listOf(0x11, 0x22, 0x33, 0x44),
            borders = listOf(0x55, 0x66, 0x77, 0x88),
            selectionFill = 0x99,
        )
        val job = ChapterJob(
            chapterIndex = 7,
            total = 12,
            done = 5,
            ok = 4,
            state = ChapterJobState.RUNNING,
            label = "第七章",
        )
        val waiting = mapOf(
            8 to listOf(NovelWaitingBatch(8, ordinal = 2, paraIndexes = listOf(3, 4))),
        )
        val active = mapOf(
            9 to listOf(
                NovelWaitingBatch(9, ordinal = 0, paraIndexes = listOf(1), isImageUnit = true),
            ),
        )

        val out = NovelPanelHostStateFactory.build(
            chapterIndex = 3,
            chapterStats = stats,
            chapterTotals = totals,
            chapterChars = chars,
            chapterFailures = failures,
            translateMode = NovelTranslateMode.AHEAD,
            readerMode = NovelPanelStyle.READER_SCROLL,
            animation = NovelPanelStyle.ANIM_SIMULATION,
            background = 4,
            statusColors = statusColors,
            customBackground = 0xFF102030.toInt(),
            customText = 0xFFE0E0E0.toInt(),
            fontName = "ReaderSerif.ttf",
            autoTurn = true,
            intervalSec = 9,
            debounceMs = 1300,
            aheadBatches = 8,
            batchSize = 6,
            rotateLabel = "横屏",
            keepParagraphsWhole = true,
            isDarkPanel = true,
            chapterJobs = mapOf(7 to job),
            waitingBatches = waiting,
            activeBatches = active,
            concurrency = 7,
            batchWarnIndex = 2,
            translateImages = true,
        )

        assertEquals(3, out.chapterIndex)
        assertEquals(stats, out.chapterStats)
        assertEquals(totals, out.chapterTotals)
        assertEquals(chars, out.chapterChars)
        assertEquals(failures, out.chapterFailures)
        assertEquals(NovelTranslateMode.AHEAD, out.translateMode)
        assertEquals(NovelPanelStyle.READER_SCROLL, out.readerMode)
        assertEquals(NovelPanelStyle.ANIM_SIMULATION, out.animation)
        assertEquals(4, out.background)
        assertEquals(statusColors, out.statusColors)
        assertEquals(0xFF102030.toInt(), out.customBackground)
        assertEquals(0xFFE0E0E0.toInt(), out.customText)
        assertEquals("ReaderSerif.ttf", out.fontName)
        assertTrue(out.autoTurn)
        assertEquals(9, out.intervalSec)
        assertEquals(1300, out.debounceMs)
        assertEquals(8, out.aheadBatches)
        assertEquals(6, out.batchSize)
        assertEquals("横屏", out.rotateLabel)
        assertTrue(out.keepParagraphsWhole)
        assertTrue(out.isDarkPanel)
        assertEquals(mapOf(7 to job), out.chapterJobs)
        assertEquals(waiting, out.waitingBatches)
        assertEquals(active, out.activeBatches)
        assertEquals(7, out.concurrency)
        assertEquals(2, out.batchWarnIndex)
        assertTrue(out.translateImages)
    }

    @Test
    fun `build 对可变集合做快照`() {
        val totals = mutableMapOf(0 to 40)
        val chars = mutableMapOf(0 to 100)
        val state = NovelPanelHostStateFactory.build(
            chapterIndex = 0,
            chapterStats = emptyMap(),
            chapterTotals = totals,
            chapterChars = chars,
            chapterFailures = emptyMap(),
            translateMode = NovelTranslateMode.MANUAL,
            readerMode = NovelPanelStyle.READER_PAGED,
            animation = NovelPanelStyle.ANIM_SLIDE,
            background = 0,
            statusColors = NovelStatusColors(),
            customBackground = NovelAppearance.DEFAULT_BACKGROUND,
            customText = NovelAppearance.DEFAULT_TEXT,
            fontName = "",
            autoTurn = false,
            intervalSec = 5,
            debounceMs = NovelPanelStyle.DEBOUNCE_DEFAULT,
            aheadBatches = 5,
            batchSize = NovelPanelStyle.BATCH_DEFAULT,
            rotateLabel = "",
            keepParagraphsWhole = false,
            isDarkPanel = false,
            chapterJobs = emptyMap(),
            waitingBatches = emptyMap(),
            activeBatches = emptyMap(),
            concurrency = 5,
            batchWarnIndex = NovelBatchWarning.defaultIndex,
            translateImages = false,
        )
        totals[0] = 99
        chars[0] = 999
        assertEquals(40, state.chapterTotals[0])
        assertEquals(100, state.chapterChars[0])
    }
}
