package com.moe.starflow.mangaimport.reader

import kotlin.math.roundToInt

/**
 * 连续滚动（Webtoon）视口焦点页、可见页与翻译队列目标规划的纯逻辑。
 *
 * 与 RecyclerView 解耦，便于单测直接覆盖短页同屏、边缘露头、显式跳页锚定等边界。
 */
internal object WebtoonViewportPolicy {

    /** 连续滚动点击上下半屏的滚动步长比例（保留 20% 屏幕重叠，避免长页跳漏或截断气泡）。 */
    const val TAP_SCROLL_VIEWPORT_RATIO = 0.80f

    /** 计算连续滚动点击翻屏时的纵向平滑滚动像素位移（向下为正，向上为负）。 */
    fun tapScrollDeltaPx(viewportHeight: Int, forward: Boolean): Int {
        if (viewportHeight <= 0) return 0
        val step = (viewportHeight * TAP_SCROLL_VIEWPORT_RATIO).roundToInt().coerceAtLeast(1)
        return if (forward) step else -step
    }

    data class VisibleItemSpan(
        val page: Int,
        val top: Int,
        val bottom: Int,
    )

    data class ViewportSnapshot(
        val focusPage: Int,
        val visiblePages: List<Int>,
    )

    /**
     * 按当前已布局子项计算焦点页与可见页列表：
     * - 可见页：与视口 `[0, viewportHeight]` 交集 > 0 的有效页，按页号升序去重。
     * - 焦点页：若 [pinnedPage] 在可见页内则维持它（防止 `goToPage` 落到短页后布局回调把焦点拽到下一页）；
     *   否则优先取覆盖视口中心线 `viewportHeight / 2` 的页（多页相接取可见高度更大者），
     *   未命中中心线时取可见高度最大的页；无可见子项时回退到 [fallbackPage]。
     */
    fun resolveViewport(
        items: List<VisibleItemSpan>,
        viewportHeight: Int,
        pageCount: Int,
        fallbackPage: Int,
        pinnedPage: Int = -1,
    ): ViewportSnapshot {
        if (pageCount <= 0) return ViewportSnapshot(0, emptyList())
        val clampedFallback = fallbackPage.coerceIn(0, pageCount - 1)
        if (viewportHeight <= 0 || items.isEmpty()) {
            return ViewportSnapshot(clampedFallback, emptyList())
        }

        val overlapByPage = LinkedHashMap<Int, Pair<VisibleItemSpan, Int>>()
        for (item in items) {
            if (item.page !in 0 until pageCount) continue
            if (item.bottom <= item.top) continue
            val overlap = (minOf(item.bottom, viewportHeight) - maxOf(item.top, 0)).coerceAtLeast(0)
            if (overlap <= 0) continue
            val prev = overlapByPage[item.page]
            if (prev == null || overlap > prev.second) {
                overlapByPage[item.page] = item to overlap
            }
        }
        if (overlapByPage.isEmpty()) {
            return ViewportSnapshot(clampedFallback, emptyList())
        }

        val visiblePages = overlapByPage.keys.sorted()
        if (pinnedPage in overlapByPage) {
            return ViewportSnapshot(pinnedPage, visiblePages)
        }

        val centerY = viewportHeight / 2
        val centerHit = overlapByPage.values
            .filter { (span, _) -> span.top <= centerY && span.bottom > centerY }
            .maxWithOrNull(compareBy<Pair<VisibleItemSpan, Int>> { it.second }.thenByDescending { it.first.page })
            ?.first?.page
        if (centerHit != null) {
            return ViewportSnapshot(centerHit, visiblePages)
        }

        val maxOverlapPage = overlapByPage.values
            .maxWithOrNull(compareBy<Pair<VisibleItemSpan, Int>> { it.second }.thenByDescending { it.first.page })
            ?.first?.page
            ?: clampedFallback
        return ViewportSnapshot(maxOverlapPage, visiblePages)
    }

    /**
     * 自动模式（`MODE_AUTO`）下一待翻页：
     * - 分页模式：仅检查焦点页。
     * - Webtoon 模式：优先焦点页，其次同屏其余可见页（升序），确保当前屏幕所有可见页都得到翻译。
     */
    fun planAutoTarget(
        focusPage: Int,
        visiblePages: List<Int>,
        pageCount: Int,
        isWebtoon: Boolean,
        isTranslatable: (Int) -> Boolean,
    ): Int? {
        if (pageCount <= 0) return null
        val cur = focusPage.coerceIn(0, pageCount - 1)
        if (!isWebtoon) return cur.takeIf(isTranslatable)
        val candidates = LinkedHashSet<Int>()
        candidates.add(cur)
        for (p in visiblePages) {
            if (p in 0 until pageCount) candidates.add(p)
        }
        return candidates.firstOrNull(isTranslatable)
    }

    /**
     * 增量模式（`MODE_AHEAD`）本轮窗口目标列表：
     * - 分页模式：`[cur, cur + aheadPages)` 中可翻页。
     * - Webtoon 模式：优先焦点页与同屏可见页，再接 `[cur, cur + aheadPages)` 去重，避免多短页同屏时漏翻屏幕上方可见页。
     */
    fun planAheadTargets(
        focusPage: Int,
        visiblePages: List<Int>,
        aheadPages: Int,
        pageCount: Int,
        isWebtoon: Boolean,
        isTranslatable: (Int) -> Boolean,
    ): List<Int> {
        if (pageCount <= 0) return emptyList()
        val cur = focusPage.coerceIn(0, pageCount - 1)
        val end = (cur + aheadPages.coerceAtLeast(1)).coerceAtMost(pageCount)
        if (!isWebtoon) return (cur until end).filter(isTranslatable)
        val candidates = LinkedHashSet<Int>()
        candidates.add(cur)
        for (p in visiblePages) {
            if (p in 0 until pageCount) candidates.add(p)
        }
        for (p in cur until end) {
            candidates.add(p)
        }
        return candidates.filter(isTranslatable)
    }
}
