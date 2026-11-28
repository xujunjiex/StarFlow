package com.moe.starflow.manga.render.erase

import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 将 BubblePop 整页/裁剪掩膜转换为 [BoundaryPage]，供 [ErasePagePlanner.planFromBoundary] 直接消费。
 *
 * - 每个 group 使用 [BoundaryGeometry.pageRois] 规划 ROI；
 * - 从 [BubbleMaskPage] 裁剪 ROI 并提取与文字连通的 `interior`，经形态学闭运算与内部填洞修复文字处的凹陷缺口；
 * - `interior` 边缘及附近模型边界信号作为 `protection`（`boundary`）；
 * - 对 group 成员四边形采样计算 `textCoverage` 与单行最低覆盖率 `minMemberCoverage`：
 *   - `textCoverage >= 0.60f` 且每个非空成员 `>= 0.40f` → `MEDIUM`/`HIGH` + `ACCEPTED`
 *   - `0 < interiorArea` 但覆盖率不足（跨边/泡外文本）→ `LOW` + `INSUFFICIENT_TEXT_COVERAGE`
 *   - 空掩膜（`interiorArea == 0`）→ `LOW` + `NO_BACKGROUND`
 */
internal object BubblePopBoundaryAdapter {

    const val MIN_TEXT_COVERAGE = 0.60f
    const val MIN_MEMBER_TEXT_COVERAGE = 0.40f
    const val HIGH_TEXT_COVERAGE = 0.85f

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
        val textMask = ByteArray(area)
        for (quad in group.members) {
            rasterQuad(quad, roi, check) { idx ->
                textMask[idx] = 1
            }
        }

        val rawMask = ByteArray(area)
        var rawArea = 0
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
                    rawMask[dstRow + x] = 1
                    rawArea++
                }
            }
        }

        if (rawArea == 0) {
            return BoundaryResult(
                group = group,
                roi = roi,
                confidence = BoundaryConfidence.LOW,
                reason = BoundaryReason.NO_BACKGROUND
            )
        }

        // 只保留在 ROI 内与本组文字四边形成连通的气泡掩膜，避免邻近气泡（如黄底旁白旁的白泡）混入背景采样。
        val interior = ByteArray(area)
        val queue = IntArray(area)
        var head = 0
        var tail = 0
        var interiorArea = 0
        var left = w
        var right = 0
        var top = h
        var bottom = 0

        fun push(idx: Int) {
            if (rawMask[idx].toInt() != 0 && interior[idx].toInt() == 0) {
                interior[idx] = 1
                queue[tail++] = idx
                interiorArea++
                val x = idx % w
                val y = idx / w
                left = min(left, x)
                right = max(right, x + 1)
                top = min(top, y)
                bottom = max(bottom, y + 1)
            }
        }

        for (i in 0 until area) {
            if (i % 4096 == 0) check()
            if (textMask[i].toInt() != 0 && rawMask[i].toInt() != 0 && interior[i].toInt() == 0) {
                push(i)
            }
        }
        while (head < tail) {
            if (head % 4096 == 0) check()
            val i = queue[head++]
            val x = i % w
            val y = i / w
            if (x > 0) push(i - 1)
            if (x + 1 < w) push(i + 1)
            if (y > 0) push(i - w)
            if (y + 1 < h) push(i + w)
        }

        // 形态学闭运算：在向外扩展 closeR 的真实掩膜缓冲区内运行，避免 ROI 切边触发整边假前景（"方形小角"）；
        // 并且只把文字邻域内填平的凹陷并回 interior，不改写远离文字的气泡外轮廓。
        val closeR = (group.fontSize * 0.75f).roundToInt().coerceIn(8, 28)
        val extL = roi.left - closeR
        val extT = roi.top - closeR
        val extW = w + 2 * closeR
        val extH = h + 2 * closeR
        val extMask = ByteArray(extW * extH)
        val extQueue = IntArray(extW * extH)
        var extHead = 0
        var extTail = 0
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val srcRow = y * w
            val dstRow = (y + closeR) * extW + closeR
            for (x in 0 until w) {
                if (interior[srcRow + x].toInt() != 0) {
                    extMask[dstRow + x] = 1
                }
            }
        }
        fun pushExtRing(nx: Int, ny: Int) {
            if (nx !in 0 until extW || ny !in 0 until extH) return
            if (nx in closeR until (closeR + w) && ny in closeR until (closeR + h)) return
            val idx = ny * extW + nx
            if (extMask[idx].toInt() != 0) return
            val pageX = extL + nx
            val pageY = extT + ny
            if (pageX !in 0 until maskPage.width || pageY !in 0 until maskPage.height) return
            if (maskPage.mask[pageY * maskPage.width + pageX].toInt() != 0) {
                extMask[idx] = 1
                extQueue[extTail++] = idx
            }
        }
        for (y in 0 until h) {
            if (interior[y * w].toInt() != 0) pushExtRing(closeR - 1, y + closeR)
            if (interior[y * w + w - 1].toInt() != 0) pushExtRing(closeR + w, y + closeR)
        }
        for (x in 0 until w) {
            if (interior[x].toInt() != 0) pushExtRing(x + closeR, closeR - 1)
            if (interior[(h - 1) * w + x].toInt() != 0) pushExtRing(x + closeR, closeR + h)
        }
        while (extHead < extTail) {
            if (extHead % 4096 == 0) check()
            val idx = extQueue[extHead++]
            val ex = idx % extW
            val ey = idx / extW
            pushExtRing(ex - 1, ey)
            pushExtRing(ex + 1, ey)
            pushExtRing(ex, ey - 1)
            pushExtRing(ex, ey + 1)
        }
        // 若气泡真正贴到整张图片的边缘，只把落在图外的缓冲区像素按最近图内坐标外延（绝不整边置 1）
        for (ey in 0 until extH) {
            if (ey % 64 == 0) check()
            val pageY = extT + ey
            val clampedEy = pageY.coerceIn(0, maskPage.height - 1) - extT
            val rowOff = ey * extW
            val clampedRowOff = clampedEy * extW
            for (ex in 0 until extW) {
                val pageX = extL + ex
                if (pageX in 0 until maskPage.width && pageY in 0 until maskPage.height) continue
                val clampedEx = pageX.coerceIn(0, maskPage.width - 1) - extL
                if (clampedEx in 0 until extW && clampedEy in 0 until extH) {
                    extMask[rowOff + ex] = extMask[clampedRowOff + clampedEx]
                }
            }
        }
        val closedExt = erodeBox(
            dilateBox(extMask, extW, extH, closeR, check),
            extW, extH, closeR,
            check = check
        )
        val textNear = dilateBox(textMask, w, h, closeR, check)
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val dstRow = y * w
            val extRow = (y + closeR) * extW + closeR
            for (x in 0 until w) {
                val i = dstRow + x
                if (textNear[i].toInt() != 0 && closedExt[extRow + x].toInt() != 0 && interior[i].toInt() == 0) {
                    interior[i] = 1
                    interiorArea++
                    left = min(left, x)
                    right = max(right, x + 1)
                    top = min(top, y)
                    bottom = max(bottom, y + 1)
                }
            }
        }

        // 填实气泡内部因粗黑字或闭运算收口造成的封闭空洞：从 ROI 四周边界向外洪泛，未到达且 interior == 0 的区域并入 interior
        val outside = ByteArray(area)
        var outHead = 0
        var outTail = 0
        fun pushOutside(idx: Int) {
            if (interior[idx].toInt() == 0 && outside[idx].toInt() == 0) {
                outside[idx] = 1
                queue[outTail++] = idx
            }
        }
        for (x in 0 until w) {
            pushOutside(x)
            pushOutside((h - 1) * w + x)
        }
        for (y in 0 until h) {
            pushOutside(y * w)
            pushOutside(y * w + w - 1)
        }
        while (outHead < outTail) {
            if (outHead % 4096 == 0) check()
            val i = queue[outHead++]
            val x = i % w
            val y = i / w
            if (x > 0) pushOutside(i - 1)
            if (x + 1 < w) pushOutside(i + 1)
            if (y > 0) pushOutside(i - w)
            if (y + 1 < h) pushOutside(i + w)
        }
        for (i in 0 until area) {
            if (i % 4096 == 0) check()
            if (interior[i].toInt() == 0 && outside[i].toInt() == 0) {
                interior[i] = 1
                interiorArea++
                val x = i % w
                val y = i / w
                left = min(left, x)
                right = max(right, x + 1)
                top = min(top, y)
                bottom = max(bottom, y + 1)
            }
        }

        val rawBoundary = maskPage.boundary?.let { boundaryMask ->
            ByteArray(area).also { dst ->
                for (y in 0 until h) {
                    if (y % 64 == 0) check()
                    val pageY = roi.top + y
                    if (pageY !in 0 until maskPage.height) continue
                    val srcRow = pageY * maskPage.width
                    val dstRow = y * w
                    for (x in 0 until w) {
                        val pageX = roi.left + x
                        if (pageX !in 0 until maskPage.width) continue
                        if (boundaryMask[srcRow + pageX].toInt() != 0) {
                            dst[dstRow + x] = 1
                        }
                    }
                }
            }
        }

        fun isRealOutside(x: Int, y: Int): Boolean {
            if (x in 0 until w && y in 0 until h) {
                return interior[y * w + x].toInt() == 0
            }
            val pageX = roi.left + x
            val pageY = roi.top + y
            if (pageX !in 0 until maskPage.width || pageY !in 0 until maskPage.height) {
                return true
            }
            return maskPage.mask[pageY * maskPage.width + pageX].toInt() == 0
        }

        val protection = ByteArray(area)
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val row = y * w
            for (x in 0 until w) {
                val i = row + x
                if (interior[i].toInt() == 0) continue
                val isEdge = isRealOutside(x - 1, y) ||
                    isRealOutside(x + 1, y) ||
                    isRealOutside(x, y - 1) ||
                    isRealOutside(x, y + 1)
                val nearEdgeWithModelBoundary = if (rawBoundary != null && rawBoundary[i].toInt() != 0 && !isEdge) {
                    var near = false
                    for (yy in (y - 2)..(y + 2)) {
                        for (xx in (x - 2)..(x + 2)) {
                            if (isRealOutside(xx, yy)) {
                                near = true
                                break
                            }
                        }
                        if (near) break
                    }
                    near
                } else false
                if (isEdge || nearEdgeWithModelBoundary) {
                    protection[i] = 1
                }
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
        var minMemberCoverage = if (textTotal > 0) 1f else 0f
        for (quad in group.members) {
            var memberTotal = 0
            var memberCovered = 0
            rasterQuad(quad, roi, check) { idx ->
                memberTotal++
                if (interior[idx].toInt() != 0) {
                    memberCovered++
                }
            }
            if (memberTotal > 0) {
                minMemberCoverage = min(minMemberCoverage, memberCovered.toFloat() / memberTotal)
            }
        }
        val sourceBounds = if (left < right && top < bottom) {
            BoundaryRoi(roi.left + left, roi.top + top, roi.left + right, roi.top + bottom)
        } else null
        val metrics = BoundaryMetrics(
            interiorArea = interiorArea,
            textCoverage = textCoverage,
            sourceBounds = sourceBounds
        )

        if (textCoverage < MIN_TEXT_COVERAGE || minMemberCoverage < MIN_MEMBER_TEXT_COVERAGE) {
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

    private fun dilateBox(mask: ByteArray, w: Int, h: Int, radius: Int, check: () -> Unit): ByteArray {
        if (w <= 0 || h <= 0 || radius <= 0) return mask.copyOf()
        val tmp = ByteArray(mask.size)
        val out = ByteArray(mask.size)
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val row = y * w
            var count = 0
            val initEnd = min(w - 1, radius)
            for (x in 0..initEnd) if (mask[row + x].toInt() != 0) count++
            for (x in 0 until w) {
                if (count > 0) tmp[row + x] = 1
                val removeIdx = x - radius
                if (removeIdx >= 0 && mask[row + removeIdx].toInt() != 0) count--
                val addIdx = x + radius + 1
                if (addIdx < w && mask[row + addIdx].toInt() != 0) count++
            }
        }
        for (x in 0 until w) {
            if (x % 64 == 0) check()
            var count = 0
            val initEnd = min(h - 1, radius)
            for (y in 0..initEnd) if (tmp[y * w + x].toInt() != 0) count++
            for (y in 0 until h) {
                if (count > 0) out[y * w + x] = 1
                val removeY = y - radius
                if (removeY >= 0 && tmp[removeY * w + x].toInt() != 0) count--
                val addY = y + radius + 1
                if (addY < h && tmp[addY * w + x].toInt() != 0) count++
            }
        }
        return out
    }

    private fun erodeBox(
        mask: ByteArray,
        w: Int,
        h: Int,
        radius: Int,
        check: () -> Unit
    ): ByteArray {
        if (w <= 0 || h <= 0 || radius <= 0) return mask.copyOf()
        val tmp = ByteArray(mask.size)
        val out = ByteArray(mask.size)
        val win = 2 * radius + 1
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val row = y * w
            var count = 0
            for (x in 0..radius) {
                if (x < w && mask[row + x].toInt() != 0) count++
            }
            for (x in 0 until w) {
                if (count == win) tmp[row + x] = 1
                val removeX = x - radius
                if (removeX in 0 until w && mask[row + removeX].toInt() != 0) count--
                val addX = x + radius + 1
                if (addX in 0 until w && mask[row + addX].toInt() != 0) count++
            }
        }
        for (x in 0 until w) {
            if (x % 64 == 0) check()
            var count = 0
            for (y in 0..radius) {
                if (y < h && tmp[y * w + x].toInt() != 0) count++
            }
            for (y in 0 until h) {
                if (count == win) out[y * w + x] = 1
                val removeY = y - radius
                if (removeY in 0 until h && tmp[removeY * w + x].toInt() != 0) count--
                val addY = y + radius + 1
                if (addY in 0 until h && tmp[addY * w + x].toInt() != 0) count++
            }
        }
        return out
    }
}
