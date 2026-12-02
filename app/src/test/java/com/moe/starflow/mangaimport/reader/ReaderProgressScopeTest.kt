package com.moe.starflow.mangaimport.reader

import com.moe.starflow.mangaimport.data.MangaChapter
import com.moe.starflow.mangaimport.data.chapterPageNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 底部进度条的坐标域（用户口径 2026-10：多章节漫画的进度条要按**当前章节**移动跳转，
 * 而不是整本）。
 *
 * 这条映射错了只表现为「拖到一半跳到别的章 / 绿条落在别的页上」，没有测试只能靠肉眼发现；
 * 所以坐标换算（页号 ↔ 章内页号、整本页集合 → 章内页集合、章表过期时回退整本）在这里守。
 */
@RunWith(RobolectricTestRunner::class)
class ReaderProgressScopeTest {

    /** 整本 100 页，第 2 章 = 全书 40..69 页（30 页）。 */
    private val ch2 = MangaChapter(number = 2, title = "ch2", startPage = 40, pageCount = 30)

    @Test
    fun multiChapterScopeUsesCurrentChapter() {
        val scope = ReaderProgressScope.of(ch2, currentPage = 45, totalPages = 100)
        assertEquals(40, scope.startPage)
        assertEquals(30, scope.pageCount)
        // 进度条页号 = 章内第几页；拖到章内第 5 页 = 全书第 45 页
        assertEquals(5, scope.localPage(45))
        assertEquals(45, scope.globalPage(5))
    }

    @Test
    fun marksAreScopedToTheCurrentChapter() {
        val scope = ReaderProgressScope.of(ch2, currentPage = 45, totalPages = 100)
        // 全书 {0, 41, 42, 70} → 只有 41/42 在本章，落到章内 1/2；0 与 70 属于别的章，必须丢掉
        assertEquals(setOf(1, 2), scope.localPages(setOf(0, 41, 42, 70)))
        assertEquals(emptySet<Int>(), scope.localPages(emptySet()))
    }

    @Test
    fun singleChapterBookIsTheWholeBook() {
        val only = MangaChapter(number = 1, title = "", startPage = 0, pageCount = 100)
        val scope = ReaderProgressScope.of(only, currentPage = 99, totalPages = 100)
        assertEquals(0, scope.startPage)
        assertEquals(100, scope.pageCount)
        assertEquals(99, scope.localPage(99))
        assertEquals(99, scope.globalPage(99))
    }

    @Test
    fun missingOrStaleChapterFallsBackToWholeBook() {
        // 没有章表（旧书）
        val noChapters = ReaderProgressScope.of(null, currentPage = 12, totalPages = 50)
        assertEquals(0, noChapters.startPage)
        assertEquals(50, noChapters.pageCount)
        assertEquals(12, noChapters.localPage(12))
        // 章表与当前页对不上（外部改动了来源）→ 宁可整本，也不能把拇指指到别的章上
        val stale = ReaderProgressScope.of(ch2, currentPage = 3, totalPages = 100)
        assertEquals(0, stale.startPage)
        assertEquals(100, stale.pageCount)
        assertEquals(3, stale.localPage(3))
    }

    @Test
    fun seekRoundTripsWithinTheChapter() {
        val scope = ReaderProgressScope.of(ch2, currentPage = 40, totalPages = 100)
        // 拖到进度条最右 = 本章最后一页（69），不会滑进下一章
        assertEquals(69, scope.globalPage(scope.pageCount - 1))
        assertEquals(scope.pageCount - 1, scope.localPage(69))
    }

    @Test
    fun previewRangeCoversOnlyTheCurrentChapter() {
        // 长按预览网格与拖拽寻页同源：只列本章 40..69，不是整本 0..99
        val scope = ReaderProgressScope.of(ch2, currentPage = 45, totalPages = 100)
        assertEquals(40..69, scope.pageRange(100))
    }

    @Test
    fun previewRangeFallsBackToTheWholeBookWithUnknownChapter() {
        assertEquals(0..49, ReaderProgressScope.of(null, currentPage = 12, totalPages = 50).pageRange(50))
        assertEquals(0..99, ReaderProgressScope.of(ch2, currentPage = 3, totalPages = 100).pageRange(100))
    }

    @Test
    fun previewRangeIsClampedToTheAvailablePages() {
        // 章表比数据源长（旧书 / 外部改动）时不能去读不存在的页：越界格缩略图恒空
        assertEquals(40..99, ReaderProgressScope(40, 100).pageRange(100))
        assertEquals(0..9, ReaderProgressScope(0, 30).pageRange(10))
        assertTrue(ReaderProgressScope(0, 10).pageRange(0).isEmpty())
    }

    @Test
    fun chapterPageNumberUsesCurrentChapterAndFallsBackWhenUnmapped() {
        val chapters = listOf(
            MangaChapter(number = 1, title = "ch1", startPage = 0, pageCount = 40),
            ch2,
            MangaChapter(number = 3, title = "ch3", startPage = 70, pageCount = 30),
        )
        // 第 1 章：全书 0 -> 第 1 页，39 -> 第 40 页
        assertEquals(1, chapterPageNumber(chapters, 0))
        assertEquals(40, chapterPageNumber(chapters, 39))
        // 第 2 章（startPage=40）：全书 40 -> 本章第 1 页（而非第 41 页），45 -> 本章第 6 页
        assertEquals(1, chapterPageNumber(chapters, 40))
        assertEquals(6, chapterPageNumber(chapters, 45))
        assertEquals(30, chapterPageNumber(chapters, 69))
        // 第 3 章（startPage=70）：全书 70 -> 本章第 1 页
        assertEquals(1, chapterPageNumber(chapters, 70))
        // 无章表或页号越界时回退全书 1-based 页码
        assertEquals(13, chapterPageNumber(emptyList(), 12))
        assertEquals(101, chapterPageNumber(chapters, 100))
    }
}
