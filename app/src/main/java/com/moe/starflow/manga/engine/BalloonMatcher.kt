package com.moe.starflow.manga.engine

import android.graphics.Rect

/**
 * 文字框 ↔ 气泡框（RT-DETR class 0）配对。
 *
 * 检测器会同时给出「气泡外框」和「气泡内文字框」，但两者是独立列表、没有 id。
 * 这里用几何包含关系配对：文字框至少 [MIN_CONTAINMENT] 落在气泡框内，取面积最小的候选
 * （嵌套或重复检测时，最小的那个最贴近真实气泡）。
 *
 * 只做配对，不修改任何框；配不上返回 `null`，由调用方回退，不猜。
 */
internal object BalloonMatcher {

    /** 文字框落在气泡框内的最小占比。低于它视为"不相干"，宁可配不上。 */
    private const val MIN_CONTAINMENT = 0.9f

    /** 返回包住 [text] 的最小气泡框；没有满足条件的返回 null。 */
    fun match(text: Rect, balloons: List<Rect>): Rect? =
        balloons.filter { containment(it, text) >= MIN_CONTAINMENT }
            .minByOrNull { it.width().toLong() * it.height() }

    /** [inner] 有多少比例被 [outer] 覆盖（按 inner 面积算）。 */
    fun containment(outer: Rect, inner: Rect): Float {
        val left = maxOf(outer.left, inner.left)
        val top = maxOf(outer.top, inner.top)
        val right = minOf(outer.right, inner.right)
        val bottom = minOf(outer.bottom, inner.bottom)
        val interArea = maxOf(0, right - left).toLong() * maxOf(0, bottom - top).toLong()
        val innerArea = (inner.right - inner.left).toLong() * (inner.bottom - inner.top).toLong()
        return if (innerArea > 0) interArea.toFloat() / innerArea else 0f
    }
}
