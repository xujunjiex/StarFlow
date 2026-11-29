package com.moe.starflow.mangaimport.reader

import com.moe.starflow.mangaimport.reader.WebtoonViewportPolicy.VisibleItemSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebtoonViewportPolicyTest {

    @Test
    fun resolveViewport_picksCenterPageInsteadOfTopSliver() {
        val spans = listOf(
            VisibleItemSpan(page = 4, top = -1180, bottom = 20),
            VisibleItemSpan(page = 5, top = 20, bottom = 1400),
        )
        val snapshot = WebtoonViewportPolicy.resolveViewport(
            items = spans,
            viewportHeight = 1200,
            pageCount = 10,
            fallbackPage = 4,
        )
        assertEquals(5, snapshot.focusPage)
        assertEquals(listOf(4, 5), snapshot.visiblePages)
    }

    @Test
    fun resolveViewport_keepsPinnedShortPageWhileVisibleAfterGoToPage() {
        val spans = listOf(
            VisibleItemSpan(page = 2, top = 0, bottom = 360),
            VisibleItemSpan(page = 3, top = 360, bottom = 920),
            VisibleItemSpan(page = 4, top = 920, bottom = 1400),
        )
        val pinned = WebtoonViewportPolicy.resolveViewport(
            items = spans,
            viewportHeight = 1200,
            pageCount = 10,
            fallbackPage = 2,
            pinnedPage = 2,
        )
        assertEquals(2, pinned.focusPage)
        assertEquals(listOf(2, 3, 4), pinned.visiblePages)

        val unpinned = WebtoonViewportPolicy.resolveViewport(
            items = spans,
            viewportHeight = 1200,
            pageCount = 10,
            fallbackPage = 2,
            pinnedPage = -1,
        )
        assertEquals(3, unpinned.focusPage)
    }

    @Test
    fun resolveViewport_fallsBackToMaxOverlapWhenCenterLineIsBlank() {
        val spans = listOf(
            VisibleItemSpan(page = 0, top = 0, bottom = 180),
            VisibleItemSpan(page = 1, top = 180, bottom = 460),
        )
        val snapshot = WebtoonViewportPolicy.resolveViewport(
            items = spans,
            viewportHeight = 1200,
            pageCount = 2,
            fallbackPage = 0,
        )
        assertEquals(1, snapshot.focusPage)
        assertEquals(listOf(0, 1), snapshot.visiblePages)
    }

    @Test
    fun planAutoTarget_webtoonPrioritizesFocusThenRemainingVisiblePages() {
        val translated = mutableSetOf<Int>()
        val first = WebtoonViewportPolicy.planAutoTarget(
            focusPage = 5,
            visiblePages = listOf(4, 5, 6),
            pageCount = 10,
            isWebtoon = true,
            isTranslatable = { it !in translated },
        )
        assertEquals(5, first)

        translated += 5
        val second = WebtoonViewportPolicy.planAutoTarget(
            focusPage = 5,
            visiblePages = listOf(4, 5, 6),
            pageCount = 10,
            isWebtoon = true,
            isTranslatable = { it !in translated },
        )
        assertEquals(4, second)

        translated += 4
        val third = WebtoonViewportPolicy.planAutoTarget(
            focusPage = 5,
            visiblePages = listOf(4, 5, 6),
            pageCount = 10,
            isWebtoon = true,
            isTranslatable = { it !in translated },
        )
        assertEquals(6, third)

        translated += 6
        assertNull(
            WebtoonViewportPolicy.planAutoTarget(
                focusPage = 5,
                visiblePages = listOf(4, 5, 6),
                pageCount = 10,
                isWebtoon = true,
                isTranslatable = { it !in translated },
            )
        )
    }

    @Test
    fun planAheadTargets_webtoonIncludesUpperVisiblePageAndAheadWindowWithoutDuplicates() {
        val targets = WebtoonViewportPolicy.planAheadTargets(
            focusPage = 4,
            visiblePages = listOf(3, 4, 5),
            aheadPages = 4,
            pageCount = 10,
            isWebtoon = true,
            isTranslatable = { it != 5 },
        )
        assertEquals(listOf(4, 3, 6, 7), targets)

        val pagedTargets = WebtoonViewportPolicy.planAheadTargets(
            focusPage = 4,
            visiblePages = listOf(3, 4, 5),
            aheadPages = 4,
            pageCount = 10,
            isWebtoon = false,
            isTranslatable = { it != 5 },
        )
        assertEquals(listOf(4, 6, 7), pagedTargets)
    }

    @Test
    fun tapScrollDeltaPx_scrolls80PercentOfViewportHeightAndHandlesBounds() {
        assertEquals(800, WebtoonViewportPolicy.tapScrollDeltaPx(viewportHeight = 1000, forward = true))
        assertEquals(-800, WebtoonViewportPolicy.tapScrollDeltaPx(viewportHeight = 1000, forward = false))
        assertEquals(960, WebtoonViewportPolicy.tapScrollDeltaPx(viewportHeight = 1200, forward = true))
        assertEquals(-960, WebtoonViewportPolicy.tapScrollDeltaPx(viewportHeight = 1200, forward = false))
        assertEquals(1, WebtoonViewportPolicy.tapScrollDeltaPx(viewportHeight = 1, forward = true))
        assertEquals(-1, WebtoonViewportPolicy.tapScrollDeltaPx(viewportHeight = 1, forward = false))
        assertEquals(0, WebtoonViewportPolicy.tapScrollDeltaPx(viewportHeight = 0, forward = true))
        assertEquals(0, WebtoonViewportPolicy.tapScrollDeltaPx(viewportHeight = -100, forward = false))
    }
}
