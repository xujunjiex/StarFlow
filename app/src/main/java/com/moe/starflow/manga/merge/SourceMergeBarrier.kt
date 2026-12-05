package com.moe.starflow.manga.merge

import android.graphics.Bitmap
import android.graphics.Rect
import com.moe.starflow.manga.engine.OcrExecution
import com.moe.starflow.manga.types.TextRegion
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 源图走廊分析器：
 * - 反向硬否决 [allows]：拦截黑框线跨越以及紧缝/微重叠处的异色背景突变（如黄底旁白框紧贴白底气泡）；
 * - 正向辅助 [hasCleanUniformCorridor]：无 BubblePop 模式（不擦除/纯算法）下，确认两框之间为同色纯底且无墙线阻隔。
 */
internal class SourceMergeBarrier(private val source: Bitmap, private val regions: List<TextRegion>) {
    private val allowCache = HashMap<Long, Boolean>()
    private val corridorCache = HashMap<Long, Boolean>()
    private val textBounds = regions.map { it.quad.aabb }

    fun allows(a: Int, b: Int): Boolean {
        val key = (min(a, b).toLong() shl 32) or max(a, b).toLong()
        return allowCache.getOrPut(key) { !separated(regions[a].quad.aabb, regions[b].quad.aabb) }
    }

    /**
     * 无 BubblePop 辅助时的源图视觉佐证：两框无黑线/底色突变隔断，且交界走廊与两侧底色均匀一致。
     */
    fun hasCleanUniformCorridor(a: Int, b: Int): Boolean {
        if (!allows(a, b)) return false
        val key = (min(a, b).toLong() shl 32) or max(a, b).toLong()
        return corridorCache.getOrPut(key) { cleanCorridor(regions[a].quad.aabb, regions[b].quad.aabb) }
    }

    private fun readPatch(left: Int, top: Int, right: Int, bottom: Int): PixelPatch? {
        val l = left.coerceIn(0, source.width)
        val t = top.coerceIn(0, source.height)
        val r = right.coerceIn(l, source.width)
        val b = bottom.coerceIn(t, source.height)
        val w = r - l
        val h = b - t
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, l, t, w, h)
        return PixelPatch(l, t, w, h, pixels)
    }

    private class PixelPatch(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val pixels: IntArray
    ) {
        fun get(x: Int, y: Int): Int? {
            val lx = x - left
            val ly = y - top
            if (lx !in 0 until width || ly !in 0 until height) return null
            return pixels[ly * width + lx]
        }
    }

    private fun separated(a: Rect, b: Rect): Boolean {
        val overlapX = min(a.right, b.right) - max(a.left, b.left)
        val overlapY = min(a.bottom, b.bottom) - max(a.top, b.top)
        // 紧缝或轻度/中度 unclip 重叠：overlap > 0 表示重叠像素，overlap < 0 表示间隙像素。
        // 放宽重叠上限至 45%（同时要求中心有明确偏移，排除同框重合），避免 DBNet unclip 1.6×
        // 膨大超 25% 时直接跳过黄底旁白框紧贴白底气泡或黑边框分隔检测。
        val maxTightOverlapX = (min(a.width(), b.width()) * TIGHT_OVERLAP_MAX_RATIO).toInt().coerceAtLeast(2)
        val maxTightOverlapY = (min(a.height(), b.height()) * TIGHT_OVERLAP_MAX_RATIO).toInt().coerceAtLeast(2)
        val tightH = overlapY > 0 && overlapX in -2..maxTightOverlapX &&
            abs(a.centerX() - b.centerX()) >= min(a.width(), b.width()) / 2
        val tightV = overlapX > 0 && overlapY in -2..maxTightOverlapY &&
            abs(a.centerY() - b.centerY()) >= min(a.height(), b.height()) / 2
        if (tightH || tightV) {
            val isH = if (tightH && tightV) {
                overlapY.toFloat() / max(1, min(a.height(), b.height())) >=
                    overlapX.toFloat() / max(1, min(a.width(), b.width()))
            } else tightH
            if (tightSeamSeparated(a, b, isH)) return true
        }

        // Probe only the corridor outside both original text boxes. OCR ink and padding
        // cannot be used to invent a contour. A crossing on >=3/5 probes is a hard veto.
        val horizontal = overlapY > 0 && (a.right < b.left || b.right < a.left)
        val vertical = overlapX > 0 && (a.bottom < b.top || b.bottom < a.top)
        if (!horizontal && !vertical) {
            if (overlapX < 0 && overlapY < 0) return diagonalSeparator(a, b)
            return false
        }
        val start = if (horizontal) min(a.right, b.right) else min(a.bottom, b.bottom)
        val end = if (horizontal) max(a.left, b.left) else max(a.top, b.top)
        val low = if (horizontal) max(a.top, b.top) else max(a.left, b.left)
        val high = if (horizontal) min(a.bottom, b.bottom) else min(a.right, b.right)
        if (end - start < 2) return false

        val firstBox = if (horizontal) { if (a.right <= b.left) a else b } else { if (a.bottom <= b.top) a else b }
        val secondBox = if (firstBox === a) b else a
        val edgePad = 8
        val patch = if (horizontal) {
            readPatch(start - edgePad, low, end + edgePad, high)
        } else {
            readPatch(low, start - edgePad, high, end + edgePad)
        } ?: return false
        val occluders = textBounds.filter {
            it !== a && it !== b &&
                it.right > (if (horizontal) start else low) &&
                it.left < (if (horizontal) end else high) &&
                it.bottom > (if (horizontal) low else start) &&
                it.top < (if (horizontal) high else end)
        }

        var crossings = 0
        var colorJumps = 0
        for (probe in 1..5) {
            OcrExecution.checkCancellation()
            val fixed = low + (high - low) * probe / 6
            val values = IntArray(end - start)
            var count = 0
            var occluded = false
            for (p in start until end) {
                val x = if (horizontal) p else fixed
                val y = if (horizontal) fixed else p
                if (x !in 0 until source.width || y !in 0 until source.height) return true
                // A third text member in this corridor makes a probe inconclusive.
                if (occluders.any { it.contains(x, y) }) { occluded = true; break }
                val c = patch.get(x, y) ?: return true
                values[count++] = luma(c)
            }
            if (occluded || count < 2) continue
            if (crossing(values, count)) crossings++
            val bgA = sampleEdgeBackground(patch, firstBox, horizontal, isEndSide = true, fixed = fixed)
            val bgB = sampleEdgeBackground(patch, secondBox, horizontal, isEndSide = false, fixed = fixed)
            if (bgA != null && bgB != null && maxChannelDiff(bgA, bgB) >= COLOR_JUMP_THRESHOLD) {
                colorJumps++
            }
        }
        return crossings >= 3 || colorJumps >= 3
    }

    /**
     * 紧缝/微重叠（间隙 < 2px 或 unclip 重叠）分隔检测：
     * 1) 在两框交界两侧各自内侧采样高亮背景色，捕获异色框粘连（如黄底旁白框 + 白底气泡）；
     * 2) 扫描交界带内是否存在贯穿共享宽度/高度 ≥ 85% 的连续暗色边框线（普通文字行有字间距白缝不会触发）。
     */
    private fun tightSeamSeparated(a: Rect, b: Rect, horizontal: Boolean): Boolean {
        val low = if (horizontal) max(a.top, b.top) else max(a.left, b.left)
        val high = if (horizontal) min(a.bottom, b.bottom) else min(a.right, b.right)
        if (high - low < 4) return false
        val first = if (horizontal) { if (a.centerX() <= b.centerX()) a else b } else { if (a.centerY() <= b.centerY()) a else b }
        val second = if (first === a) b else a
        val edgePad = 10
        val firstAnchor = if (horizontal) min(first.right, second.left) else min(first.bottom, second.top)
        val secondAnchor = if (horizontal) max(first.right, second.left) else max(first.bottom, second.top)
        val patch = if (horizontal) {
            readPatch(firstAnchor - edgePad, low, secondAnchor + edgePad, high)
        } else {
            readPatch(low, firstAnchor - edgePad, high, secondAnchor + edgePad)
        } ?: return false
        var colorJumps = 0
        var maxBgLuma = 0
        var bgSamples = 0
        for (probe in 1..5) {
            OcrExecution.checkCancellation()
            val fixed = low + (high - low) * probe / 6
            val bg1 = sampleEdgeBackground(patch, first, horizontal, isEndSide = true, fixed = fixed, anchorEdge = firstAnchor)
            val bg2 = sampleEdgeBackground(patch, second, horizontal, isEndSide = false, fixed = fixed, anchorEdge = secondAnchor)
            if (bg1 != null) {
                maxBgLuma = max(maxBgLuma, luma(bg1))
                bgSamples++
            }
            if (bg2 != null) {
                maxBgLuma = max(maxBgLuma, luma(bg2))
                bgSamples++
            }
            if (bg1 != null && bg2 != null && maxChannelDiff(bg1, bg2) >= COLOR_JUMP_THRESHOLD) {
                colorJumps++
            }
        }
        if (colorJumps >= 3) return true

        // 连续贯穿边框线检测：要求共享跨度至少大于 24px 且 ≥ 1.4× 较窄框的跨轴字高，
        // 避免单字汉字（如「一」）或短横线误判；普通多字行必有字间距白缝，无法满足 ≥ 85% 连续暗像素覆盖。
        val minCross = if (horizontal) min(first.width(), second.width()) else min(first.height(), second.height())
        val inset = if (high - low >= 16) 2 else 0
        val spanLow = low + inset
        val spanHigh = high - inset
        val spanLen = spanHigh - spanLow
        if (bgSamples > 0 && maxBgLuma >= 120 && spanLen >= max(24, (minCross * 1.4f).toInt())) {
            val darkThresh = min(BORDER_DARK_LUMA_MAX, maxBgLuma - BORDER_LUMA_DROP)
            val scanStart = (firstAnchor - 2).coerceAtLeast(if (horizontal) first.left + 1 else first.top + 1)
            val scanEnd = (secondAnchor + 2).coerceAtMost(if (horizontal) second.right - 2 else second.bottom - 2)
            if (hasContinuousBorderLine(patch, horizontal, scanStart, scanEnd, spanLow, spanHigh, darkThresh)) {
                return true
            }
        }
        return false
    }

    /**
     * 在交界扫描带 `scanStart..scanEnd` 中查找沿共享跨度 `spanLow until spanHigh` 连续贯穿的暗色边框线。
     * 允许 ±1px 垂直/水平抖动以兼容轻度扫描倾斜与抗锯齿。
     */
    private fun hasContinuousBorderLine(
        patch: PixelPatch,
        horizontal: Boolean,
        scanStart: Int,
        scanEnd: Int,
        spanLow: Int,
        spanHigh: Int,
        darkThresh: Int,
    ): Boolean {
        val spanLen = spanHigh - spanLow
        if (spanLen <= 0 || scanEnd < scanStart) return false
        val requiredDark = (spanLen * BORDER_LINE_COVERAGE_MIN).toInt()
        for (p in scanStart..scanEnd) {
            OcrExecution.checkCancellation()
            var darkCount = 0
            for (s in spanLow until spanHigh) {
                var isDark = false
                for (dp in -1..1) {
                    val pp = p + dp
                    val px = if (horizontal) patch.get(pp, s) else patch.get(s, pp)
                    if (px != null && luma(px) <= darkThresh) {
                        isDark = true
                        break
                    }
                }
                if (isDark) darkCount++
            }
            if (darkCount >= requiredDark) return true
        }
        return false
    }

    /**
     * 采样框靠交界一侧的内沿背景代表色（取局部最亮像素以避开深色文字笔画）。
     * [anchorEdge] 用于重叠场景下将采样锚定在非重叠区域边界，避免落入邻框内部。
     */
    private fun sampleEdgeBackground(
        patch: PixelPatch,
        box: Rect,
        horizontal: Boolean,
        isEndSide: Boolean,
        fixed: Int,
        anchorEdge: Int? = null,
    ): Int? {
        val boxMin = if (horizontal) box.left else box.top
        val boxMax = if (horizontal) box.right else box.bottom
        val edge = anchorEdge ?: if (isEndSide) boxMax else boxMin
        val avail = if (isEndSide) (edge - boxMin) else (boxMax - edge)
        if (avail <= 0) return null
        val depth = min(8, min(avail, max(3, (boxMax - boxMin) / 3)))
        var bestColor = 0
        var bestLuma = -1
        var count = 0
        for (d in 1..depth) {
            val p = if (isEndSide) edge - d else edge + d
            val x = if (horizontal) p else fixed
            val y = if (horizontal) fixed else p
            val c = patch.get(x, y) ?: continue
            val l = luma(c)
            if (l > bestLuma) {
                bestLuma = l
                bestColor = c
            }
            count++
        }
        return if (count > 0) bestColor else null
    }

    private fun cleanCorridor(a: Rect, b: Rect): Boolean {
        val overlapX = min(a.right, b.right) - max(a.left, b.left)
        val overlapY = min(a.bottom, b.bottom) - max(a.top, b.top)
        val horizontal = overlapY > 0 && overlapX <= 2
        val vertical = overlapX > 0 && overlapY <= 2
        if (!horizontal && !vertical) return false
        val isH = if (horizontal && vertical) overlapY >= overlapX else horizontal
        val low = if (isH) max(a.top, b.top) else max(a.left, b.left)
        val high = if (isH) min(a.bottom, b.bottom) else min(a.right, b.right)
        if (high - low < 4) return false
        val first = if (isH) { if (a.centerX() <= b.centerX()) a else b } else { if (a.centerY() <= b.centerY()) a else b }
        val second = if (first === a) b else a
        val start = if (isH) min(a.right, b.right) else min(a.bottom, b.bottom)
        val end = if (isH) max(a.left, b.left) else max(a.top, b.top)
        val edgePad = 8
        val patch = if (isH) {
            readPatch(min(start, first.right) - edgePad, low, max(end, second.left) + edgePad, high)
        } else {
            readPatch(low, min(start, first.bottom) - edgePad, high, max(end, second.top) + edgePad)
        } ?: return false
        var cleanProbes = 0
        var refBg: Int? = null
        for (probe in 1..5) {
            OcrExecution.checkCancellation()
            val fixed = low + (high - low) * probe / 6
            val bg1 = sampleEdgeBackground(patch, first, isH, isEndSide = true, fixed = fixed) ?: continue
            val bg2 = sampleEdgeBackground(patch, second, isH, isEndSide = false, fixed = fixed) ?: continue
            if (maxChannelDiff(bg1, bg2) > CLEAN_CORRIDOR_COLOR_DIFF) continue
            val localRef = refBg ?: bg1.also { refBg = it }
            if (maxChannelDiff(bg1, localRef) > CLEAN_CORRIDOR_COLOR_DIFF) continue
            var ok = true
            if (end - start >= 1) {
                for (p in start until end) {
                    val x = if (isH) p else fixed
                    val y = if (isH) fixed else p
                    val px = patch.get(x, y)
                    if (px == null || maxChannelDiff(px, bg1) >= CLEAN_CORRIDOR_EDGE_TOL) {
                        ok = false
                        break
                    }
                }
            }
            if (ok) cleanProbes++
        }
        return cleanProbes >= 3
    }

    private fun diagonalSeparator(a: Rect, b: Rect): Boolean {
        val ax = if (a.right < b.left) a.right.toFloat() else a.left.toFloat()
        val bx = if (a.right < b.left) b.left.toFloat() else b.right.toFloat()
        val ay = if (a.bottom < b.top) a.bottom.toFloat() else a.top.toFloat()
        val by = if (a.bottom < b.top) b.top.toFloat() else b.bottom.toFloat()
        val dx = bx - ax; val dy = by - ay; val length = kotlin.math.hypot(dx, dy)
        if (length < 1f) return false
        val span = min(abs(dx), abs(dy)) * .4f
        val steps = kotlin.math.ceil(length * 2).toInt().coerceIn(2, MAX_DIAGONAL_STEPS)
        val pad = kotlin.math.ceil(span).toInt() + 2
        val patchL = min(ax, bx).toInt() - pad
        val patchT = min(ay, by).toInt() - pad
        val patchR = max(ax, bx).toInt() + pad + 1
        val patchB = max(ay, by).toInt() + pad + 1
        val patch = readPatch(patchL, patchT, patchR, patchB) ?: return true
        val occluders = textBounds.filter {
            it !== a && it !== b && it.right > patchL && it.left < patchR && it.bottom > patchT && it.top < patchB
        }
        var crossings = 0
        val values = IntArray(steps + 1)
        for (probe in -2..2) {
            val offset = span * probe / 2f
            var count = 0
            var occluded = false
            for (step in 0..steps) {
                val x = kotlin.math.floor(ax + dx * step / steps - dy / length * offset).toInt()
                val y = kotlin.math.floor(ay + dy * step / steps + dx / length * offset).toInt()
                if (x !in 0 until source.width || y !in 0 until source.height) return true
                if (a.contains(x, y) || b.contains(x, y)) continue
                if (occluders.any { it.contains(x, y) }) { occluded = true; break }
                val px = patch.get(x, y) ?: return true
                values[count++] = luma(px)
            }
            if (!occluded && count >= 2 && crossing(values, count)) crossings++
        }
        return crossings >= 3
    }

    private fun crossing(values: IntArray, count: Int): Boolean {
        val sorted = values.copyOf(count)
        sorted.sort()
        val background = sorted[count / 2]
        for (i in 0 until count) {
            if (abs(values[i] - background) >= 48 &&
                ((i > 0 && abs(values[i] - values[i - 1]) >= 32) ||
                    (i + 1 < count && abs(values[i] - values[i + 1]) >= 32))
            ) {
                return true
            }
        }
        return false
    }

    private fun luma(c: Int): Int =
        (((c ushr 16) and 255) * 77 + ((c ushr 8) and 255) * 150 + (c and 255) * 29) shr 8

    private fun maxChannelDiff(a: Int, b: Int): Int = maxOf(
        abs(((a ushr 16) and 255) - ((b ushr 16) and 255)),
        abs(((a ushr 8) and 255) - ((b ushr 8) and 255)),
        abs((a and 255) - (b and 255))
    )

    companion object {
        private const val COLOR_JUMP_THRESHOLD = 42
        private const val CLEAN_CORRIDOR_COLOR_DIFF = 22
        private const val CLEAN_CORRIDOR_EDGE_TOL = 40
        private const val MAX_DIAGONAL_STEPS = 256
        private const val TIGHT_OVERLAP_MAX_RATIO = 0.45f
        private const val BORDER_LUMA_DROP = 50
        private const val BORDER_DARK_LUMA_MAX = 155
        private const val BORDER_LINE_COVERAGE_MIN = 0.85f
    }
}
