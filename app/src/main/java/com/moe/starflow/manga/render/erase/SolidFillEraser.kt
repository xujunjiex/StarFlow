package com.moe.starflow.manga.render.erase

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 一次擦除请求。所有坐标都在**坐标空间**（气泡坐标所在空间），
 * 由 [BubbleEraser] 自己乘缩放，避免调用方在两层坐标间换算。
 */
data class EraseRequest(
    /** 文字框（排版用），没有气泡框时用它外扩出容器。 */
    val rect: Rect,
    /** 气泡外框（可为空）：有就用它当容器，并优先按椭圆回退。 */
    val balloonRects: List<Rect>,
    /** 合并块：多个气泡合成的一整块，快速档按并集整块填。 */
    val merged: Boolean,
    val angle: Float,
    val centerX: Float,
    val centerY: Float
)

/**
 * 原文擦除器。
 *
 * 约定：**只改底图，不改任何排版坐标**；返回 `true` 表示「这块已经擦干净」，
 * 调用方据此跳过"重铺原图 + 半透明白块"，直接写译文。
 * 返回 `false` 时调用方必须保持原有渲染路径 —— 擦除器不替上层做降级决定。
 */
interface BubbleEraser {
    fun erase(target: Bitmap, request: EraseRequest, scale: Float, spaceW: Int, spaceH: Int): Boolean
}

/**
 * 快速档：推断气泡形状，在形状内填一个采样色。
 *
 * 为什么不是"整个矩形刷白"：椭圆气泡的外接矩形四角是画外画面，整块刷会涂到气泡外。
 * 形状推断失败时退到内缩圆角矩形（仍不越出容器）。
 *
 * 倾斜气泡暂不处理（直接返回 false，保持原渲染）——旋转下的填充留到后续步骤。
 */
class SolidFillEraser : BubbleEraser {

    override fun erase(
        target: Bitmap,
        request: EraseRequest,
        scale: Float,
        spaceW: Int,
        spaceH: Int
    ): Boolean {
        if (abs(request.angle) > 0.5f) return false
        if (target.isRecycled) return false

        val container = containerOf(request, spaceW, spaceH) ?: return false
        val left = (container.left * scale).toInt().coerceIn(0, target.width - 1)
        val top = (container.top * scale).toInt().coerceIn(0, target.height - 1)
        val right = (container.right * scale).toInt().coerceIn(left + 1, target.width)
        val bottom = (container.bottom * scale).toInt().coerceIn(top + 1, target.height)
        val w = right - left
        val h = bottom - top
        if (w < 4 || h < 4) return false

        val pixels = IntArray(w * h)
        target.getPixels(pixels, 0, w, left, top, w, h)

        // 合并块：成员气泡并集整块填（与今天的整块白一致），不做形状推断 ——
        // 并集里天然夹着气泡之间的画面，按形状抠反而会漏。
        if (request.merged) {
            val color = backgroundOf(pixels)
            java.util.Arrays.fill(pixels, color)
            target.setPixels(pixels, 0, w, left, top, w, h)
            return true
        }

        val mask = BubbleShapeDetector.detect(
            pixels, w, h,
            preferEllipse = request.balloonRects.isNotEmpty()
        )
        if (mask.areaRatio() < 0.02f) return false

        // 没有气泡框、底色又不是近白 → 多半是压在画面上的旁白/音效。
        // 快速档不擦（整块填会糊掉画面），交给精细档或保持原样。
        if (request.balloonRects.isEmpty() && !isNearWhite(pixels, mask)) return false

        val color = backgroundOf(pixels, mask)
        var changed = 0
        for (i in pixels.indices) {
            if (mask.pixels[i].toInt() != 0) {
                pixels[i] = color
                changed++
            }
        }
        if (changed == 0) return false
        target.setPixels(pixels, 0, w, left, top, w, h)
        return true
    }

    /**
     * 底色估计：取**更亮的一半**像素的平均色。
     *
     * 不能用整体中位数：文字通常是黑色（亮度最低），黑白灰三分时中位数会落到灰上，
     * 填出来是脏灰色。气泡底色一般比字亮，取上半天平均值才稳定。
     */
    private fun backgroundOf(pixels: IntArray, mask: BubbleMask? = null): Int {
        val step = max(1, pixels.size / 4096)
        val lums = ArrayList<Int>(1024)
        val cols = ArrayList<Int>(1024)
        var i = 0
        while (i < pixels.size) {
            if (mask == null || mask.pixels[i].toInt() != 0) {
                val p = pixels[i]
                lums.add((77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8)
                cols.add(p)
            }
            i += step
        }
        if (cols.isEmpty()) return 0xFFFFFFFF.toInt()
        val order = lums.indices.sortedBy { lums[it] }
        val brighter = order.subList(order.size / 2, order.size)
        var r = 0L
        var g = 0L
        var b = 0L
        for (idx in brighter) {
            val p = cols[idx]
            r += (p shr 16) and 0xFF
            g += (p shr 8) and 0xFF
            b += p and 0xFF
        }
        val n = brighter.size
        return (0xFF shl 24) or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
    }

    /** 容器：优先气泡框并集；没有就文字框按短边 8% 外扩（至少 8px），并夹在坐标空间内。 */
    private fun containerOf(request: EraseRequest, spaceW: Int, spaceH: Int): Rect? {
        val source = if (request.balloonRects.isNotEmpty()) {
            Rect(
                request.balloonRects.minOf { it.left },
                request.balloonRects.minOf { it.top },
                request.balloonRects.maxOf { it.right },
                request.balloonRects.maxOf { it.bottom }
            )
        } else {
            val pad = max(8, (min(request.rect.width(), request.rect.height()) * 0.08f).toInt())
            Rect(
                request.rect.left - pad,
                request.rect.top - pad,
                request.rect.right + pad,
                request.rect.bottom + pad
            )
        }
        val l = source.left.coerceIn(0, max(0, spaceW - 1))
        val t = source.top.coerceIn(0, max(0, spaceH - 1))
        val r = source.right.coerceIn(l + 1, spaceW)
        val b = source.bottom.coerceIn(t + 1, spaceH)
        return if (r - l < 4 || b - t < 4) null else Rect(l, t, r, b)
    }

    /** 掩膜内近白像素占比 ≥60% 才算"白气泡"（阈值与竞品 SolidFillErasure 的同名常量一致）。 */
    private fun isNearWhite(pixels: IntArray, mask: BubbleMask): Boolean {
        var total = 0
        var white = 0
        for (i in pixels.indices) {
            if (mask.pixels[i].toInt() == 0) continue
            total++
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (r >= 215 && g >= 215 && b >= 215) white++
        }
        return total > 0 && white.toFloat() / total >= 0.6f
    }

}
