package com.moe.starflow.manga.engine

import android.graphics.Bitmap
import com.moe.starflow.manga.config.PPOcrDefault
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 超长条漫纵向切片规划器（纯像素、无模型依赖，PP-OCRv6 / PP-OCRv5 DET 共用，后续 BubblePop 也可直接复用）。
 *
 * 策略：
 * 1. 仅当纵向长宽比 `>= 2.2` 且按 `limitSideLen` / `limitType` 整页缩放后有效宽度 `< min(width * 0.75, 512)` 时触发；
 *    普通单页漫画与常规截屏直接返回单块整页切片，零像素扫描开销。
 * 2. 流式 64 行分块扫描，按分通道极差（借鉴 webtoon-tailor 并扩展到任意纯色）识别连续空白带：
 *    - 优先在纯色空白带中点零重叠切分（天然避开气泡与文字）；
 *    - 搜索带内无纯色空白带时，选行梯度能量最低处并加对称重叠安全带兜底；
 *    - 整块均为严格纯色空白的切片标记 `isSolidBlank = true`，允许调用方跳过 DET。
 */
internal object LongStripSlicer {

    private const val MIN_ASPECT_RATIO = 2.2f
    private const val MIN_EFFECTIVE_WIDTH = 512f
    private const val MAX_KEEP_WIDTH_RATIO = 0.75f

    private const val TARGET_ASPECT = 1.6f
    private const val MIN_TARGET_HEIGHT = 960
    private const val MAX_TARGET_HEIGHT = 1600

    private const val ROW_CHUNK = 64
    private const val UNIFORM_TOL = 16
    private const val SOLID_SKIP_TOL = 12
    private const val MIN_BLANK_RUN = 12

    private const val OVERLAP_WIDTH_FRACTION = 0.22f
    private const val MIN_OVERLAP_HALF = 140
    private const val MAX_OVERLAP_HALF = 260
    private const val GRAD_SMOOTH_HALF = 4

    data class StripSlice(
        val top: Int,
        val bottom: Int,
        val hasOverlapTop: Boolean,
        val hasOverlapBottom: Boolean,
        val isSolidBlank: Boolean,
    ) {
        val height: Int get() = bottom - top
    }

    private data class BlankRun(val start: Int, val end: Int) {
        val length: Int get() = end - start
    }

    private class RowScanResult(
        val rowUniform: BooleanArray,
        val rowStrictSolid: BooleanArray,
        val rowRepColor: IntArray,
        val rowGrad: FloatArray,
    )

    /**
     * 判断给定尺寸的图片在当前 DET `limitSideLen` / `limitType` 下是否因条漫过长导致横向分辨率严重压损。
     */
    fun shouldSlice(
        width: Int,
        height: Int,
        limitSideLen: Int,
        limitType: String = "max",
    ): Boolean {
        if (width <= 0 || height <= 0 || limitSideLen <= 0) return false
        if (height <= limitSideLen) return false
        if (height.toFloat() / width.toFloat() < MIN_ASPECT_RATIO) return false
        val projectedWidth = if (limitType == "min") {
            val resW: Float
            val resH: Float
            if (width < limitSideLen) {
                val ratio = limitSideLen.toFloat() / width.toFloat()
                resW = limitSideLen.toFloat()
                resH = height.toFloat() * ratio
            } else {
                val ratio = limitSideLen.toFloat() / height.toFloat()
                resW = width.toFloat() * ratio
                resH = limitSideLen.toFloat()
            }
            val maxSide = max(resW, resH)
            val cap = PPOcrDefault.LIMIT_SIDE_MAX.toFloat()
            if (maxSide > cap) resW * (cap / maxSide) else resW
        } else {
            width.toFloat() * limitSideLen / height.toFloat()
        }
        return projectedWidth < min(width.toFloat() * MAX_KEEP_WIDTH_RATIO, MIN_EFFECTIVE_WIDTH)
    }

    /**
     * 为长条图生成有序切片计划。常规单页或单块上限内直接返回 `[0, height)` 且不做像素扫描。
     */
    fun plan(
        bitmap: Bitmap,
        limitSideLen: Int,
        limitType: String = "max",
        checkCancel: () -> Unit = {}
    ): List<StripSlice> {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return emptyList()
        if (!shouldSlice(w, h, limitSideLen, limitType)) {
            return listOf(
                StripSlice(
                    top = 0,
                    bottom = h,
                    hasOverlapTop = false,
                    hasOverlapBottom = false,
                    isSolidBlank = false,
                )
            )
        }

        val aspectTarget = (w * TARGET_ASPECT).roundToInt().coerceIn(MIN_TARGET_HEIGHT, MAX_TARGET_HEIGHT)
        val limitCap = (limitSideLen * 1.5f).roundToInt().coerceAtLeast(MIN_TARGET_HEIGHT)
        val targetH = min(aspectTarget, limitCap)
        val maxSingleH = (targetH * 1.35f).roundToInt()
        if (h <= maxSingleH) {
            return listOf(
                StripSlice(
                    top = 0,
                    bottom = h,
                    hasOverlapTop = false,
                    hasOverlapBottom = false,
                    isSolidBlank = false,
                )
            )
        }

        val scan = scanRows(bitmap, checkCancel)
        val blankRuns = findBlankRuns(scan)

        val minSliceH = (targetH * 0.60f).roundToInt()
        val searchRadius = (targetH * 0.30f).roundToInt()
        val minTailH = (targetH * 0.35f).roundToInt()
        val overlapHalf = (w * OVERLAP_WIDTH_FRACTION).roundToInt().coerceIn(MIN_OVERLAP_HALF, MAX_OVERLAP_HALF)

        val slices = ArrayList<StripSlice>()
        var curTop = 0
        var curHasOverlapTop = false

        while (h - curTop > maxSingleH) {
            checkCancel()
            val idealY = curTop + targetH
            val searchLo = (curTop + minSliceH).coerceAtMost(h - 1)
            val searchHi = min(h - minTailH, idealY + searchRadius)
            if (searchHi <= searchLo) break

            val blankCut = pickBestBlankCut(blankRuns, searchLo, searchHi, idealY)
            if (blankCut != null) {
                slices.add(
                    StripSlice(
                        top = curTop,
                        bottom = blankCut,
                        hasOverlapTop = curHasOverlapTop,
                        hasOverlapBottom = false,
                        isSolidBlank = isSliceStrictSolid(scan, curTop, blankCut),
                    )
                )
                curTop = blankCut
                curHasOverlapTop = false
            } else {
                val gradLo = max(searchLo, idealY - searchRadius / 2)
                val gradHi = min(searchHi, idealY + searchRadius / 2)
                val cutY = pickLowestGradientRow(scan.rowGrad, gradLo, gradHi)
                val sliceBottom = min(h, cutY + overlapHalf)
                if (sliceBottom >= h) break
                val nextTop = max(curTop + minSliceH / 2, cutY - overlapHalf)
                if (nextTop <= curTop || nextTop >= h) break
                slices.add(
                    StripSlice(
                        top = curTop,
                        bottom = sliceBottom,
                        hasOverlapTop = curHasOverlapTop,
                        hasOverlapBottom = true,
                        isSolidBlank = isSliceStrictSolid(scan, curTop, sliceBottom),
                    )
                )
                curTop = nextTop
                curHasOverlapTop = true
            }
        }

        if (curTop < h) {
            slices.add(
                StripSlice(
                    top = curTop,
                    bottom = h,
                    hasOverlapTop = curHasOverlapTop,
                    hasOverlapBottom = false,
                    isSolidBlank = isSliceStrictSolid(scan, curTop, h),
                )
            )
        }
        return slices
    }

    private fun scanRows(bitmap: Bitmap, checkCancel: () -> Unit): RowScanResult {
        val w = bitmap.width
        val h = bitmap.height
        val rowUniform = BooleanArray(h)
        val rowStrictSolid = BooleanArray(h)
        val rowRepColor = IntArray(h)
        val rowGrad = FloatArray(h)
        val chunkBuf = IntArray(w * min(ROW_CHUNK, h))
        val gradStep = max(1, w / 180)

        var y0 = 0
        while (y0 < h) {
            checkCancel()
            val chunkH = min(ROW_CHUNK, h - y0)
            bitmap.getPixels(chunkBuf, 0, w, 0, y0, w, chunkH)
            for (r in 0 until chunkH) {
                val y = y0 + r
                val rowOff = r * w
                val first = chunkBuf[rowOff]
                var minR = (first ushr 16) and 0xFF
                var maxR = minR
                var minG = (first ushr 8) and 0xFF
                var maxG = minG
                var minB = first and 0xFF
                var maxB = minB
                var uniform = true

                for (x in 1 until w) {
                    val c = chunkBuf[rowOff + x]
                    val cr = (c ushr 16) and 0xFF
                    val cg = (c ushr 8) and 0xFF
                    val cb = c and 0xFF
                    if (cr < minR) minR = cr else if (cr > maxR) maxR = cr
                    if (cg < minG) minG = cg else if (cg > maxG) maxG = cg
                    if (cb < minB) minB = cb else if (cb > maxB) maxB = cb
                    if (maxR - minR > UNIFORM_TOL || maxG - minG > UNIFORM_TOL || maxB - minB > UNIFORM_TOL) {
                        uniform = false
                        break
                    }
                }

                if (uniform) {
                    rowUniform[y] = true
                    rowStrictSolid[y] = (maxR - minR <= SOLID_SKIP_TOL &&
                        maxG - minG <= SOLID_SKIP_TOL &&
                        maxB - minB <= SOLID_SKIP_TOL)
                    val repR = (minR + maxR) ushr 1
                    val repG = (minG + maxG) ushr 1
                    val repB = (minB + maxB) ushr 1
                    rowRepColor[y] = (repR shl 16) or (repG shl 8) or repB
                    rowGrad[y] = 0f
                } else {
                    var gradSum = 0L
                    var samples = 0
                    var prev = chunkBuf[rowOff]
                    var pr = (prev ushr 16) and 0xFF
                    var pg = (prev ushr 8) and 0xFF
                    var pb = prev and 0xFF
                    var x = gradStep
                    while (x < w) {
                        val c = chunkBuf[rowOff + x]
                        val cr = (c ushr 16) and 0xFF
                        val cg = (c ushr 8) and 0xFF
                        val cb = c and 0xFF
                        gradSum += max(abs(cr - pr), max(abs(cg - pg), abs(cb - pb)))
                        pr = cr; pg = cg; pb = cb
                        samples++
                        x += gradStep
                    }
                    rowGrad[y] = if (samples > 0) gradSum.toFloat() / samples else 0f
                }
            }
            y0 += chunkH
        }
        return RowScanResult(rowUniform, rowStrictSolid, rowRepColor, rowGrad)
    }

    private fun findBlankRuns(scan: RowScanResult): List<BlankRun> {
        val h = scan.rowUniform.size
        val runs = ArrayList<BlankRun>()
        var y = 0
        while (y < h) {
            if (!scan.rowUniform[y]) {
                y++
                continue
            }
            val start = y
            val anchorColor = scan.rowRepColor[y]
            y++
            while (y < h && scan.rowUniform[y] && maxChannelDiff(scan.rowRepColor[y], anchorColor) <= UNIFORM_TOL) {
                y++
            }
            if (y - start >= MIN_BLANK_RUN) {
                runs.add(BlankRun(start, y))
            }
        }
        return runs
    }

    /**
     * 在 `[searchLo, searchHi]` 内寻找最佳纯色空白带切点：
     * - 巨型空白带直接取最接近 `idealY` 且两侧各有 `>= MIN_BLANK_RUN / 2` 空白余量的位置；
     * - 普通空白带取中点，综合“靠近理想高度”与“空白带宽度”评分。
     */
    private fun pickBestBlankCut(
        blankRuns: List<BlankRun>,
        searchLo: Int,
        searchHi: Int,
        idealY: Int,
    ): Int? {
        val halfMargin = MIN_BLANK_RUN / 2
        var bestCut: Int? = null
        var bestScore = Float.POSITIVE_INFINITY
        for (run in blankRuns) {
            if (run.end <= searchLo) continue
            if (run.start >= searchHi) break
            val safeLo = max(searchLo, run.start + halfMargin)
            val safeHi = min(searchHi, run.end - halfMargin)
            if (safeLo > safeHi) continue
            val mid = (run.start + run.end) / 2
            val candidate = when {
                idealY in safeLo..safeHi -> idealY
                mid in safeLo..safeHi -> mid
                else -> idealY.coerceIn(safeLo, safeHi)
            }
            val widthBonus = min(run.length, 120) * 2f
            val score = abs(candidate - idealY).toFloat() - widthBonus
            if (score < bestScore) {
                bestScore = score
                bestCut = candidate
            }
        }
        return bestCut
    }

    private fun pickLowestGradientRow(rowGrad: FloatArray, lo: Int, hi: Int): Int {
        if (hi <= lo) return lo
        val h = rowGrad.size
        var bestY = (lo + hi) / 2
        var bestEnergy = Float.POSITIVE_INFINITY
        for (y in lo..hi) {
            val winLo = max(0, y - GRAD_SMOOTH_HALF)
            val winHi = min(h - 1, y + GRAD_SMOOTH_HALF)
            var sum = 0f
            for (k in winLo..winHi) sum += rowGrad[k]
            val avg = sum / (winHi - winLo + 1)
            if (avg < bestEnergy) {
                bestEnergy = avg
                bestY = y
            }
        }
        return bestY
    }

    private fun isSliceStrictSolid(scan: RowScanResult, top: Int, bottom: Int): Boolean {
        if (bottom <= top) return true
        val anchor = scan.rowRepColor[top]
        for (y in top until bottom) {
            if (!scan.rowStrictSolid[y]) return false
            if (maxChannelDiff(scan.rowRepColor[y], anchor) > SOLID_SKIP_TOL) return false
        }
        return true
    }

    private fun maxChannelDiff(a: Int, b: Int): Int {
        val dr = abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF))
        val dg = abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF))
        val db = abs((a and 0xFF) - (b and 0xFF))
        return max(dr, max(dg, db))
    }
}
