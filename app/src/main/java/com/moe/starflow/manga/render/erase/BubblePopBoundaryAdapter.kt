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

    const val MIN_TEXT_COVERAGE = 0.58f
    const val MIN_EDGE_CLIPPED_TEXT_COVERAGE = 0.50f
    const val MIN_SINGLE_TEXT_COVERAGE = 0.55f
    const val MIN_MEMBER_TEXT_COVERAGE = 0.40f
    const val MIN_EDGE_MEMBER_TEXT_COVERAGE = 0.20f
    const val HIGH_TEXT_COVERAGE = 0.85f
    private const val SOFT_MIN_TEXT_COVERAGE = 0.70f
    private const val SOFT_MIN_MEMBER_COVERAGE = 0.45f
    private const val SOFT_MIN_EDGE_MEMBER_COVERAGE = 0.35f
    private const val SOFT_MAX_TEXT_AREA_RATIO = 12L
    private const val SOFT_MAX_PAGE_AREA_RATIO = 0.15
    private const val SOFT_MAX_FREE_BORDER_RATIO = 0.35f
    private const val MIN_BUBBLEPOP_PAGE_PIXELS = 18_000_000L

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
        val rois = planCompactRois(groups, width, height, maskPage, check)
        val maxPagePixels = max(MIN_BUBBLEPOP_PAGE_PIXELS, width.toLong() * height.toLong() * 4L)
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
                used + roi.longArea > maxPagePixels -> {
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
        val sortedFs = geometry.members.map { it.fontSize }.sorted()
        val robustFs = sortedFs[sortedFs.size / 2]
        return BoundaryGroup(
            id = index,
            members = geometry.members.map { BoundaryQuad(it.points.toFloatArray()) },
            fontSize = robustFs,
            direction = geometry.members.first().direction.name,
            memberIndices = geometry.memberIds
        )
    }

    private class ComponentIndex(
        val labels: IntArray,
        val gw: Int,
        val gh: Int,
        val step: Int,
        val minX: IntArray,
        val minY: IntArray,
        val maxX: IntArray,
        val maxY: IntArray,
        val gridArea: IntArray
    )

    private fun buildComponentIndex(maskPage: BubbleMaskPage, check: () -> Unit): ComponentIndex? {
        val w = maskPage.width
        val h = maskPage.height
        if (w <= 0 || h <= 0) return null
        val areaStep = kotlin.math.ceil(kotlin.math.sqrt(w.toDouble() * h.toDouble() / 262_144.0)).toInt()
        val maxCellStep = kotlin.math.ceil(kotlin.math.sqrt(w.toDouble() * h.toDouble() / 1_000_000.0)).toInt()
        val step = max(maxCellStep, min(areaStep, max(1, min(w, h) / 256))).coerceAtLeast(1)
        val gw = (w + step - 1) / step
        val gh = (h + step - 1) / step
        val count = gw * gh
        val labels = IntArray(count)
        val queue = IntArray(count)
        val mask = maskPage.mask
        val half = step / 2
        var nextLabel = 0
        val minXs = ArrayList<Int>().apply { add(0) }
        val minYs = ArrayList<Int>().apply { add(0) }
        val maxXs = ArrayList<Int>().apply { add(0) }
        val maxYs = ArrayList<Int>().apply { add(0) }
        val areas = ArrayList<Int>().apply { add(0) }

        for (gy in 0 until gh) {
            if (gy % 32 == 0) check()
            val sy = min(h - 1, gy * step + half)
            val sRow = sy * w
            val gRow = gy * gw
            for (gx in 0 until gw) {
                val gIdx = gRow + gx
                if (labels[gIdx] != 0) continue
                val sx = min(w - 1, gx * step + half)
                if (mask[sRow + sx].toInt() == 0) continue
                nextLabel++
                var head = 0
                var tail = 0
                labels[gIdx] = nextLabel
                queue[tail++] = gIdx
                var cMinX = gx
                var cMaxX = gx
                var cMinY = gy
                var cMaxY = gy
                while (head < tail) {
                    if (head % 4096 == 0) check()
                    val cur = queue[head++]
                    val cx = cur % gw
                    val cy = cur / gw
                    if (cx < cMinX) cMinX = cx
                    if (cx > cMaxX) cMaxX = cx
                    if (cy < cMinY) cMinY = cy
                    if (cy > cMaxY) cMaxY = cy
                    fun visit(nx: Int, ny: Int) {
                        val nIdx = ny * gw + nx
                        if (labels[nIdx] != 0) return
                        val px = min(w - 1, nx * step + half)
                        val py = min(h - 1, ny * step + half)
                        if (mask[py * w + px].toInt() != 0) {
                            labels[nIdx] = nextLabel
                            queue[tail++] = nIdx
                        }
                    }
                    if (cx > 0) visit(cx - 1, cy)
                    if (cx + 1 < gw) visit(cx + 1, cy)
                    if (cy > 0) visit(cx, cy - 1)
                    if (cy + 1 < gh) visit(cx, cy + 1)
                }
                minXs.add(cMinX * step)
                minYs.add(cMinY * step)
                maxXs.add(min(w, (cMaxX + 1) * step))
                maxYs.add(min(h, (cMaxY + 1) * step))
                areas.add(tail)
            }
        }
        if (nextLabel == 0) return null
        return ComponentIndex(
            labels = labels,
            gw = gw,
            gh = gh,
            step = step,
            minX = minXs.toIntArray(),
            minY = minYs.toIntArray(),
            maxX = maxXs.toIntArray(),
            maxY = maxYs.toIntArray(),
            gridArea = areas.toIntArray()
        )
    }

    /**
     * BubblePop 紧致 ROI 规划：基于模型已产出的连通气泡外接框收缩窗口，
     * 避免沿用纯算法 8× 字号巨型搜索窗撞穿整页像素预算，同时上界仍不超过 8× 字号窗口以兼容既有边界裁剪契约。
     */
    private fun planCompactRois(
        groups: List<BoundaryGroup>,
        width: Int,
        height: Int,
        maskPage: BubbleMaskPage,
        check: () -> Unit
    ): List<BoundaryRoi?> {
        if (groups.isEmpty()) return emptyList()
        val compIndex = buildComponentIndex(maskPage, check)
        val sampleWeights = floatArrayOf(0.25f, 0.5f, 0.75f)
        return groups.map { group ->
            check()
            if (width <= 0 || height <= 0 || group.members.isEmpty() ||
                !group.fontSize.isFinite() || group.fontSize <= 0f
            ) {
                return@map null
            }
            var l = width.toFloat()
            var t = height.toFloat()
            var r = 0f
            var b = 0f
            for (member in group.members) {
                val p = member.points
                if (p.size != 8 || p.any { !it.isFinite() }) return@map null
                var area = 0.0
                for (i in 0..3) {
                    val j = (i + 1) % 4
                    val x = p[2 * i]
                    val y = p[2 * i + 1]
                    if (x < 0 || y < 0 || x > width || y > height) return@map null
                    area += x.toDouble() * p[2 * j + 1] - p[2 * j].toDouble() * y
                    l = min(l, x)
                    t = min(t, y)
                    r = max(r, x)
                    b = max(b, y)
                }
                if (kotlin.math.abs(area) < 2 * BoundaryPolicy.MIN_QUAD_AREA) return@map null
            }
            val maxPad = max(
                BoundaryPolicy.MIN_ROI_PADDING.toDouble(),
                ceil(group.fontSize.toDouble() * BoundaryPolicy.ROI_FONT_PADDING)
            ).coerceAtMost(max(width, height).toDouble()).toInt()
            val capLeft = floor(l.toDouble() - maxPad).coerceIn(0.0, width.toDouble()).toInt()
            val capTop = floor(t.toDouble() - maxPad).coerceIn(0.0, height.toDouble()).toInt()
            val capRight = ceil(r.toDouble() + maxPad).coerceIn(0.0, width.toDouble()).toInt()
            val capBottom = ceil(b.toDouble() + maxPad).coerceIn(0.0, height.toDouble()).toInt()

            val closeR = (group.fontSize * 0.75f).roundToInt().coerceIn(8, 28)
            val margin = max(20, closeR + 12)
            var roiL = floor(l.toDouble()).toInt()
            var roiT = floor(t.toDouble()).toInt()
            var roiR = ceil(r.toDouble()).toInt()
            var roiB = ceil(b.toDouble()).toInt()
            var touchedAny = false
            if (compIndex != null) {
                for (member in group.members) {
                    val p = member.points
                    for (v in sampleWeights) {
                        for (u in sampleWeights) {
                            val px = ((1f - u) * (1f - v) * p[0] + u * (1f - v) * p[2] +
                                u * v * p[4] + (1f - u) * v * p[6]).toInt().coerceIn(0, maskPage.width - 1)
                            val py = ((1f - u) * (1f - v) * p[1] + u * (1f - v) * p[3] +
                                u * v * p[5] + (1f - u) * v * p[7]).toInt().coerceIn(0, maskPage.height - 1)
                            val lbl = compIndex.labels[(py / compIndex.step).coerceIn(0, compIndex.gh - 1) * compIndex.gw +
                                (px / compIndex.step).coerceIn(0, compIndex.gw - 1)]
                            if (lbl > 0) {
                                touchedAny = true
                                roiL = min(roiL, compIndex.minX[lbl] - compIndex.step)
                                roiT = min(roiT, compIndex.minY[lbl] - compIndex.step)
                                roiR = max(roiR, compIndex.maxX[lbl] + compIndex.step)
                                roiB = max(roiB, compIndex.maxY[lbl] + compIndex.step)
                            }
                        }
                    }
                }
            }
            val effectivePad = if (touchedAny) margin else max(24, (group.fontSize * 2.5f).roundToInt())
            var planned = BoundaryRoi(
                left = (roiL - effectivePad).coerceIn(capLeft, width),
                top = (roiT - effectivePad).coerceIn(capTop, height),
                right = (roiR + effectivePad).coerceIn(0, capRight),
                bottom = (roiB + effectivePad).coerceIn(0, capBottom)
            )
            if (planned.longArea > BoundaryPolicy.MAX_ROI_PIXELS) {
                fun window(pad: Int) = BoundaryRoi(
                    floor(l.toDouble() - pad).coerceIn(0.0, width.toDouble()).toInt(),
                    floor(t.toDouble() - pad).coerceIn(0.0, height.toDouble()).toInt(),
                    ceil(r.toDouble() + pad).coerceIn(0.0, width.toDouble()).toInt(),
                    ceil(b.toDouble() + pad).coerceIn(0.0, height.toDouble()).toInt()
                )
                var low = BoundaryPolicy.MIN_ROI_PADDING
                var high = max(low, maxPad)
                while (low < high) {
                    val mid = low + (high.toLong() - low + 1).div(2).toInt()
                    if (window(mid).longArea <= BoundaryPolicy.MAX_ROI_PIXELS) low = mid else high = mid - 1
                }
                planned = window(low)
            }
            planned.takeIf { it.width >= BoundaryPolicy.MIN_ROI_SIDE && it.height >= BoundaryPolicy.MIN_ROI_SIDE }
        }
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
        val coreTextMask = ByteArray(area)
        val coreQuads = group.members.map { insetQuad(it) }
        for (i in group.members.indices) {
            rasterQuad(group.members[i], roi, check) { idx ->
                textMask[idx] = 1
            }
            var coreCount = 0
            rasterQuad(coreQuads[i], roi, check) { idx ->
                coreTextMask[idx] = 1
                coreCount++
            }
            if (coreCount == 0) {
                rasterQuad(group.members[i], roi, check) { idx ->
                    coreTextMask[idx] = 1
                }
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

        val mainResult = if (rawArea == 0) {
            BoundaryResult(
                group = group,
                roi = roi,
                confidence = BoundaryConfidence.LOW,
                reason = BoundaryReason.NO_BACKGROUND
            )
        } else {
            evaluateRawMask(
                group = group,
                roi = roi,
                maskPage = maskPage,
                rawMask = rawMask,
                extSourceMask = maskPage.mask,
                textMask = textMask,
                coreTextMask = coreTextMask,
                coreQuads = coreQuads,
                softRecall = false,
                check = check
            )
        }

        if (mainResult.reason == BoundaryReason.ACCEPTED || maskPage.probability == null) {
            return mainResult
        }

        return trySoftRecall(
            group = group,
            roi = roi,
            maskPage = maskPage,
            textMask = textMask,
            coreTextMask = coreTextMask,
            coreQuads = coreQuads,
            check = check
        ) ?: mainResult
    }

    private fun trySoftRecall(
        group: BoundaryGroup,
        roi: BoundaryRoi,
        maskPage: BubbleMaskPage,
        textMask: ByteArray,
        coreTextMask: ByteArray,
        coreQuads: List<BoundaryQuad>,
        check: () -> Unit
    ): BoundaryResult? {
        val prob = maskPage.probability ?: return null
        val boundary = maskPage.boundary
        val w = roi.width
        val h = roi.height
        val area = roi.area
        val softThreshold = BubbleMaskPage.softRecallThreshold(maskPage.maskThreshold)
        val softByte = (softThreshold * 255f).roundToInt().coerceIn(1, 255)
        val highByte = (maskPage.maskThreshold * 255f).roundToInt().coerceIn(softByte, 255)

        val softRaw = ByteArray(area)
        var softRawArea = 0
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val pageY = roi.top + y
            if (pageY !in 0 until maskPage.height) continue
            val srcRow = pageY * maskPage.width
            val dstRow = y * w
            for (x in 0 until w) {
                val pageX = roi.left + x
                if (pageX !in 0 until maskPage.width) continue
                val srcIdx = srcRow + pageX
                val p = prob[srcIdx].toInt() and 0xFF
                val onBoundary = boundary != null && boundary[srcIdx].toInt() != 0
                if (p >= softByte && (!onBoundary || p >= highByte)) {
                    softRaw[dstRow + x] = 1
                    softRawArea++
                }
            }
        }
        if (softRawArea == 0) return null

        val candidate = evaluateRawMask(
            group = group,
            roi = roi,
            maskPage = maskPage,
            rawMask = softRaw,
            extSourceMask = null,
            textMask = textMask,
            coreTextMask = coreTextMask,
            coreQuads = coreQuads,
            softRecall = true,
            check = check
        )
        return candidate.takeIf { it.reason == BoundaryReason.ACCEPTED }
    }

    private fun evaluateRawMask(
        group: BoundaryGroup,
        roi: BoundaryRoi,
        maskPage: BubbleMaskPage,
        rawMask: ByteArray,
        extSourceMask: ByteArray?,
        textMask: ByteArray,
        coreTextMask: ByteArray,
        coreQuads: List<BoundaryQuad>,
        softRecall: Boolean,
        check: () -> Unit
    ): BoundaryResult {
        val w = roi.width
        val h = roi.height
        val area = roi.area

        // 只保留在 ROI 内与本组文字形成连通的气泡掩膜，避免邻近气泡（如黄底旁白旁的白泡）混入背景采样。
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

        val seedMask = if (softRecall) coreTextMask else textMask
        for (i in 0 until area) {
            if (i % 4096 == 0) check()
            if (seedMask[i].toInt() != 0 && rawMask[i].toInt() != 0 && interior[i].toInt() == 0) {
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

        if (interiorArea == 0) {
            return BoundaryResult(
                group = group,
                roi = roi,
                confidence = BoundaryConfidence.LOW,
                reason = BoundaryReason.INSUFFICIENT_TEXT_COVERAGE,
                metrics = BoundaryMetrics(softRecalled = softRecall)
            )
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
        if (extSourceMask != null) {
            fun pushExtRing(nx: Int, ny: Int) {
                if (nx !in 0 until extW || ny !in 0 until extH) return
                if (nx in closeR until (closeR + w) && ny in closeR until (closeR + h)) return
                val idx = ny * extW + nx
                if (extMask[idx].toInt() != 0) return
                val pageX = extL + nx
                val pageY = extT + ny
                if (pageX !in 0 until maskPage.width || pageY !in 0 until maskPage.height) return
                if (extSourceMask[pageY * maskPage.width + pageX].toInt() != 0) {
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

        // 弱信号召回额外防泄漏护栏：不得膨胀成背景大海，也不得大量接触非整页边缘的 ROI 自由边界
        if (softRecall) {
            var tMinX = w
            var tMaxX = 0
            var tMinY = h
            var tMaxY = 0
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    if (textMask[row + x].toInt() != 0) {
                        tMinX = min(tMinX, x); tMaxX = max(tMaxX, x + 1)
                        tMinY = min(tMinY, y); tMaxY = max(tMaxY, y + 1)
                    }
                }
            }
            val textBoxArea = max(1L, (tMaxX - tMinX).toLong() * (tMaxY - tMinY).toLong())
            val pageArea = max(1L, maskPage.width.toLong() * maskPage.height.toLong())
            val tooLarge = interiorArea.toLong() > textBoxArea * SOFT_MAX_TEXT_AREA_RATIO ||
                interiorArea.toDouble() > pageArea * SOFT_MAX_PAGE_AREA_RATIO
            if (tooLarge || leaksFreeRoiBorder(interior, roi, maskPage.width, maskPage.height)) {
                return BoundaryResult(
                    group = group,
                    roi = roi,
                    confidence = BoundaryConfidence.LOW,
                    reason = BoundaryReason.INSUFFICIENT_TEXT_COVERAGE,
                    metrics = BoundaryMetrics(interiorArea = interiorArea, softRecalled = true)
                )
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
            // 图片边界处是被画幅裁切的气泡开口，不是气泡黑框线，不应生成假保护墙阻拦贴边文字擦除
            if (pageX !in 0 until maskPage.width || pageY !in 0 until maskPage.height) {
                return false
            }
            return extSourceMask?.let { it[pageY * maskPage.width + pageX].toInt() == 0 } ?: true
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
            if (coreTextMask[i].toInt() != 0) {
                textTotal++
                if (interior[i].toInt() != 0) {
                    textCovered++
                }
            }
        }

        val textCoverage = if (textTotal > 0) textCovered.toFloat() / textTotal else 0f
        var minMemberCoverage = if (textTotal > 0) 1f else 0f
        var maxMemberCoverage = 0f
        var belowNormalCount = 0
        val normalMemberFloor = if (softRecall) SOFT_MIN_MEMBER_COVERAGE else MIN_MEMBER_TEXT_COVERAGE
        val edgeMemberFloor = if (softRecall) SOFT_MIN_EDGE_MEMBER_COVERAGE else MIN_EDGE_MEMBER_TEXT_COVERAGE
        for (idx in group.members.indices) {
            var memberTotal = 0
            var memberCovered = 0
            rasterQuad(coreQuads[idx], roi, check) { pIdx ->
                memberTotal++
                if (interior[pIdx].toInt() != 0) {
                    memberCovered++
                }
            }
            if (memberTotal == 0) {
                rasterQuad(group.members[idx], roi, check) { pIdx ->
                    memberTotal++
                    if (interior[pIdx].toInt() != 0) {
                        memberCovered++
                    }
                }
            }
            if (memberTotal > 0) {
                val cov = memberCovered.toFloat() / memberTotal
                minMemberCoverage = min(minMemberCoverage, cov)
                maxMemberCoverage = max(maxMemberCoverage, cov)
                if (cov < normalMemberFloor) belowNormalCount++
            }
        }
        val sourceBounds = if (left < right && top < bottom) {
            BoundaryRoi(roi.left + left, roi.top + top, roi.left + right, roi.top + bottom)
        } else null
        val metrics = BoundaryMetrics(
            interiorArea = interiorArea,
            textCoverage = textCoverage,
            sourceBounds = sourceBounds,
            minMemberCoverage = minMemberCoverage,
            softRecalled = softRecall
        )

        val edgeTol = max(12f, group.fontSize * 0.6f)
        val touchesPageEdge = group.members.any { m ->
            val p = m.points
            var touches = false
            for (i in 0..3) {
                val mx = p[2 * i]
                val my = p[2 * i + 1]
                if (mx <= edgeTol || mx >= maskPage.width - edgeTol ||
                    my <= edgeTol || my >= maskPage.height - edgeTol
                ) {
                    touches = true
                    break
                }
            }
            touches
        }
        val minWholeCoverage = when {
            softRecall -> SOFT_MIN_TEXT_COVERAGE
            !softRecall && (touchesPageEdge || (group.members.size >= 2 && maxMemberCoverage >= 0.78f)) ->
                MIN_EDGE_CLIPPED_TEXT_COVERAGE
            group.members.size <= 1 -> MIN_SINGLE_TEXT_COVERAGE
            else -> MIN_TEXT_COVERAGE
        }
        val memberGateOk = if (group.members.size <= 1) {
            true
        } else {
            val highWholeSingleEdgeOk = !softRecall &&
                group.members.size >= 4 &&
                textCoverage >= HIGH_TEXT_COVERAGE &&
                belowNormalCount == 1 &&
                minMemberCoverage >= 0.10f
            val pageEdgeSingleLineOk = !softRecall &&
                touchesPageEdge &&
                textCoverage >= MIN_EDGE_CLIPPED_TEXT_COVERAGE &&
                belowNormalCount <= 1 &&
                minMemberCoverage >= 0.12f
            (minMemberCoverage >= edgeMemberFloor && belowNormalCount <= 1) ||
                highWholeSingleEdgeOk ||
                pageEdgeSingleLineOk
        }
        if (textCoverage < minWholeCoverage || !memberGateOk) {
            return BoundaryResult(
                group = group,
                roi = roi,
                confidence = BoundaryConfidence.LOW,
                reason = BoundaryReason.INSUFFICIENT_TEXT_COVERAGE,
                metrics = metrics
            )
        }

        val confidence = if (!softRecall && textCoverage >= HIGH_TEXT_COVERAGE) {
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

    private fun leaksFreeRoiBorder(interior: ByteArray, roi: BoundaryRoi, pageW: Int, pageH: Int): Boolean {
        val w = roi.width
        val h = roi.height
        if (w <= 0 || h <= 0) return true
        if (roi.top > 0) {
            var hit = 0
            for (x in 0 until w) if (interior[x].toInt() != 0) hit++
            if (hit.toFloat() / w > SOFT_MAX_FREE_BORDER_RATIO) return true
        }
        if (roi.bottom < pageH) {
            var hit = 0
            val row = (h - 1) * w
            for (x in 0 until w) if (interior[row + x].toInt() != 0) hit++
            if (hit.toFloat() / w > SOFT_MAX_FREE_BORDER_RATIO) return true
        }
        if (roi.left > 0) {
            var hit = 0
            for (y in 0 until h) if (interior[y * w].toInt() != 0) hit++
            if (hit.toFloat() / h > SOFT_MAX_FREE_BORDER_RATIO) return true
        }
        if (roi.right < pageW) {
            var hit = 0
            for (y in 0 until h) if (interior[y * w + w - 1].toInt() != 0) hit++
            if (hit.toFloat() / h > SOFT_MAX_FREE_BORDER_RATIO) return true
        }
        return false
    }

    /** 沿短边内缩 12.5% 取核心字芯区，消除 DBNet unclip 1.6× 留白伸出气泡弧边带来的虚低覆盖率。 */
    private fun insetQuad(quad: BoundaryQuad): BoundaryQuad {
        val p = quad.points
        if (p.size != 8 || p.any { !it.isFinite() }) return quad
        val cx = (p[0] + p[2] + p[4] + p[6]) * 0.25f
        val cy = (p[1] + p[3] + p[5] + p[7]) * 0.25f
        val edge01 = kotlin.math.hypot((p[2] - p[0]).toDouble(), (p[3] - p[1]).toDouble()).toFloat()
        val edge12 = kotlin.math.hypot((p[4] - p[2]).toDouble(), (p[5] - p[3]).toDouble()).toFloat()
        val shortSide = min(edge01, edge12)
        if (shortSide < 8f) return quad
        val shrink = (shortSide * BoundaryPolicy.OCR_PADDING_SIDE_FACTOR).coerceAtMost(4f)
        val scale = ((shortSide - 2f * shrink) / shortSide).coerceIn(0.65f, 0.95f)
        val out = FloatArray(8)
        for (i in 0..3) {
            out[2 * i] = cx + (p[2 * i] - cx) * scale
            out[2 * i + 1] = cy + (p[2 * i + 1] - cy) * scale
        }
        return BoundaryQuad(out)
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
