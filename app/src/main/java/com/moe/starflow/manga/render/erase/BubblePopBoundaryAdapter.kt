package com.moe.starflow.manga.render.erase

import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 将 BubblePop 整页/裁剪掩膜转换为 [BoundaryPage]，供 [ErasePagePlanner.planFromBoundary] 直接消费。
 *
 * - 每个 group 使用 [BoundaryGeometry.pageRois] 规划 ROI；
 * - 从 [BubbleMaskPage] 裁剪 ROI 作为 `interior`；
 * - `interior` 的 1px 内边缘作为 `protection`（`boundary`）；
 * - 对 group 成员四边形采样计算 `textCoverage`：
 *   - `textCoverage >= 0.80f` → `MEDIUM`/`HIGH` + `ACCEPTED`
 *   - `0 < interiorArea` 且 `textCoverage < 0.80f` → `LOW` + `INSUFFICIENT_TEXT_COVERAGE`
 *   - 空掩膜（`interiorArea == 0`）→ `LOW` + `NO_BACKGROUND`
 */
internal object BubblePopBoundaryAdapter {

    const val MIN_TEXT_COVERAGE = 0.80f
    const val HIGH_TEXT_COVERAGE = 0.95f

    fun build(
        width: Int,
        height: Int,
        regions: List<TranslatedBubble>,
        maskPage: BubbleMaskPage,
        check: () -> Unit = {}
    ): BoundaryPage {
        val start = System.nanoTime()
        val groups = regions.mapIndexedNotNull { index, region ->
            boundaryGroup(index, region.originalGeometry)
        }
        val rois = BoundaryGeometry.pageRois(groups, width, height, check)
        var used = 0L
        var peak = 0
        var exhausted = false

        val results = groups.mapIndexed { idx, group ->
            check()
            val blockStart = System.nanoTime()
            val roi = rois[idx]
            val budgetReason = when {
                exhausted -> BoundaryReason.PAGE_BUDGET_EXCEEDED
                roi == null -> BoundaryReason.INVALID_GEOMETRY
                roi.longArea > BoundaryPolicy.MAX_ROI_PIXELS -> BoundaryReason.ROI_TOO_LARGE
                used + roi.longArea > BoundaryPolicy.MAX_PAGE_PIXELS -> {
                    exhausted = true
                    BoundaryReason.PAGE_BUDGET_EXCEEDED
                }
                else -> null
            }
            val result = if (budgetReason != null) {
                BoundaryResult(group, roi, BoundaryConfidence.LOW, budgetReason)
            } else {
                roi!!
                used += roi.longArea
                peak = max(peak, roi.area)
                adaptGroup(group, roi, maskPage, check)
            }
            check()
            result.copy(elapsedNanos = System.nanoTime() - blockStart)
        }
        return BoundaryPage(results, used, peak, System.nanoTime() - start)
    }

    private fun boundaryGroup(index: Int, geometry: OriginalTextGeometry?): BoundaryGroup? {
        if (geometry == null || !geometry.isReliable || geometry.members.isEmpty()) return null
        return BoundaryGroup(
            id = index,
            members = geometry.members.map { BoundaryQuad(it.points.toFloatArray()) },
            fontSize = geometry.members.minOf { it.fontSize },
            direction = geometry.members.first().direction.name,
            memberIndices = geometry.memberIds
        )
    }

    private fun adaptGroup(
        group: BoundaryGroup,
        roi: BoundaryRoi,
        maskPage: BubbleMaskPage,
        check: () -> Unit
    ): BoundaryResult {
        val w = roi.width
        val h = roi.height
        val area = roi.area
        val interior = ByteArray(area)
        var interiorArea = 0
        var left = w
        var right = 0
        var top = h
        var bottom = 0

        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val pageY = roi.top + y
            if (pageY !in 0 until maskPage.height) continue
            val srcRow = pageY * maskPage.width
            val dstRow = y * w
            for (x in 0 until w) {
                val pageX = roi.left + x
                if (pageX !in 0 until maskPage.width) continue
                if (maskPage.mask[srcRow + pageX].toInt() != 0) {
                    interior[dstRow + x] = 1
                    interiorArea++
                    left = min(left, x)
                    right = max(right, x + 1)
                    top = min(top, y)
                    bottom = max(bottom, y + 1)
                }
            }
        }

        if (interiorArea == 0) {
            return BoundaryResult(
                group = group,
                roi = roi,
                confidence = BoundaryConfidence.LOW,
                reason = BoundaryReason.NO_BACKGROUND
            )
        }

        val protection = ByteArray(area)
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val row = y * w
            for (x in 0 until w) {
                val i = row + x
                if (interior[i].toInt() == 0) continue
                val isEdge = x == 0 || x == w - 1 || y == 0 || y == h - 1 ||
                    interior[i - 1].toInt() == 0 ||
                    interior[i + 1].toInt() == 0 ||
                    interior[i - w].toInt() == 0 ||
                    interior[i + w].toInt() == 0
                if (isEdge) {
                    protection[i] = 1
                }
            }
        }

        val textMask = ByteArray(area)
        for (quad in group.members) {
            rasterQuad(quad, roi, check) { idx ->
                textMask[idx] = 1
            }
        }

        var textTotal = 0
        var textCovered = 0
        for (i in 0 until area) {
            if (i % 4096 == 0) check()
            if (textMask[i].toInt() != 0) {
                textTotal++
                if (interior[i].toInt() != 0) {
                    textCovered++
                }
            }
        }

        val textCoverage = if (textTotal > 0) textCovered.toFloat() / textTotal else 0f
        val sourceBounds = if (left < right && top < bottom) {
            BoundaryRoi(roi.left + left, roi.top + top, roi.left + right, roi.top + bottom)
        } else null
        val metrics = BoundaryMetrics(
            interiorArea = interiorArea,
            textCoverage = textCoverage,
            sourceBounds = sourceBounds
        )

        if (textCoverage < MIN_TEXT_COVERAGE) {
            return BoundaryResult(
                group = group,
                roi = roi,
                confidence = BoundaryConfidence.LOW,
                reason = BoundaryReason.INSUFFICIENT_TEXT_COVERAGE,
                metrics = metrics
            )
        }

        val confidence = if (textCoverage >= HIGH_TEXT_COVERAGE) {
            BoundaryConfidence.HIGH
        } else {
            BoundaryConfidence.MEDIUM
        }
        return BoundaryResult(
            group = group,
            roi = roi,
            confidence = confidence,
            reason = BoundaryReason.ACCEPTED,
            interior = interior,
            boundary = protection,
            metrics = metrics,
            candidates = emptyList(),
            enclosedText = null
        )
    }

    private fun rasterQuad(
        quad: BoundaryQuad,
        roi: BoundaryRoi,
        check: () -> Unit,
        put: (Int) -> Unit
    ) {
        val p = quad.points
        if (p.size != 8 || p.any { !it.isFinite() }) return
        val l = (floor(minOf(p[0], p[2], p[4], p[6])).toInt() - roi.left).coerceIn(0, roi.width)
        val r = (ceil(maxOf(p[0], p[2], p[4], p[6])).toInt() - roi.left).coerceIn(0, roi.width)
        val t = (floor(minOf(p[1], p[3], p[5], p[7])).toInt() - roi.top).coerceIn(0, roi.height)
        val b = (ceil(maxOf(p[1], p[3], p[5], p[7])).toInt() - roi.top).coerceIn(0, roi.height)
        for (y in t until b) {
            check()
            for (x in l until r) {
                if (BoundaryGeometry.contains(quad, roi.left + x + 0.5f, roi.top + y + 0.5f)) {
                    put(y * roi.width + x)
                }
            }
        }
    }
}
