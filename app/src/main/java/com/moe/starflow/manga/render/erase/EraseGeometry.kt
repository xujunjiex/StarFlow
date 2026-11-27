package com.moe.starflow.manga.render.erase

import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min

/** 输出位图上的整数区域（已按缩放换算并夹到位图内）。 */
internal data class PixelRegion(val left: Int, val top: Int, val width: Int, val height: Int)

/**
 * 擦除器共用的几何换算：坐标空间 → 输出像素。
 *
 * 两个档位（纯色/掩膜）必须用同一套容器与夹取规则，否则同一气泡在两档下会擦出不同范围。
 */
internal object EraseGeometry {

    /**
     * 单次擦除分析的像素上限。
     *
     * 擦除器要为容器开 IntArray/ByteArray；2x 渲染时一个 500x500 气泡就是 100 万像素，
     * 几个气泡同时处理会明显吃内存。超过上限就不擦（保持原渲染），行为可预期。
     */
    const val MAX_ERASE_PIXELS = 600_000

    /** 容器：优先气泡框并集；没有就文字框按短边 8% 外扩（至少 8px），并夹在坐标空间内。 */
    fun containerOf(request: EraseRequest, spaceW: Int, spaceH: Int): Rect? {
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

    /** 坐标空间矩形 × 缩放 → 位图整数区域；越界夹取，退化返回 null。 */
    fun toPixelRegion(container: Rect, scale: Float, targetW: Int, targetH: Int): PixelRegion? {
        val left = (container.left * scale).toInt().coerceIn(0, targetW - 1)
        val top = (container.top * scale).toInt().coerceIn(0, targetH - 1)
        val right = (container.right * scale).toInt().coerceIn(left + 1, targetW)
        val bottom = (container.bottom * scale).toInt().coerceIn(top + 1, targetH)
        val w = right - left
        val h = bottom - top
        return if (w < 4 || h < 4) null else PixelRegion(left, top, w, h)
    }
}
