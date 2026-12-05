package com.moe.starflow.manga.render

import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 旋转矩形（OBB）与 2D SAT 防重叠排版求解器。
 *
 * 所有权与生命周期：无状态纯算法对象，不持有任何 Bitmap/Canvas/Context 或跨帧缓存；
 * 所有中间几何结构仅存活于单次 [solve] 调用内。
 */
internal object OverlayAntiOverlapSolver {

    /** 原始框轻度叠角判定阈值（交集面积占较小框面积比例）。低于此值做受限微推，达到此值视为深度重叠/交叉。 */
    internal const val LIGHT_OVERLAP_RATIO_MAX = 0.35f

    /** Stage 1 窄框可微推分离上限：交集占比在此以内且穿透深度不超 Stage 1 微推预算时也允许轻推分离。 */
    private const val MODERATE_OVERLAP_RATIO_MAX = 0.65f

    /** Stage 1b（仅 allowDisplace=true）区分“真·同心十字交叉”与“偏心深重叠”的交集比例门槛。 */
    private const val DEEP_CROSS_RATIO_MIN = 0.75f

    /** Stage 1 轻度叠角最大单泡位移比例（×自身短边）。 */
    private const val STAGE1_MAX_PUSH_SHORT_RATIO = 0.25f

    /** Stage 1 轻度叠角最大单泡位移字号倍数（×基准字号）。 */
    private const val STAGE1_MAX_PUSH_FONT_MULT = 1.2f

    /** Stage 3 允许挪位模式下的最大位移比例（×气泡自身尺寸）。 */
    internal const val STAGE3_MAX_SHIFT_RATIO = 0.80f

    /** Stage 0 角部嵌套裁剪：小框面积占大框面积上限（仅针对大框包小框的 L 形/角部嵌套场景）。 */
    private const val NESTED_AREA_RATIO_MAX = 0.45f

    /** Stage 0 角部嵌套裁剪：小框落入大框内部面积占比下限。 */
    private const val NESTED_CONTAINMENT_MIN = 0.60f

    /** Stage 0 角部嵌套裁剪：裁剪后大框保留面积占比下限，避免被切得过窄无法排字。 */
    private const val NESTED_REMAINING_AREA_MIN = 0.40f

    private const val GROWTH_ROUNDS = 10
    private const val DISPLACE_ROUNDS = 2
    private const val STAGE1_ITERS = 4
    private const val STAGE1B_ITERS = 6
    private const val TIGHTEN_ITERS = 6
    private const val EPS = 1e-4f
    private const val FONT_EPS = 0.15f

    /**
     * 世界空间中的有向包围盒（OBB）。
     *
     * 局部轴 `u = (cosA, sinA)` 沿局部 +X，`v = (-sinA, cosA)` 沿局部 +Y（Android Canvas 顺时针旋转约定）。
     * 当 `angleDeg == 0f` 时完全退化为轴对齐矩形。
     */
    data class OrientedBox(
        val cx: Float,
        val cy: Float,
        val halfW: Float,
        val halfH: Float,
        val angleDeg: Float = 0f,
    ) {
        val width: Float get() = halfW * 2f
        val height: Float get() = halfH * 2f
        val area: Float get() = width * height
        val isRotated: Boolean get() = abs(angleDeg) > 0.5f

        val cosA: Float
        val sinA: Float

        init {
            if (abs(angleDeg) > 0.5f) {
                val rad = angleDeg.toDouble() * PI / 180.0
                cosA = cos(rad).toFloat()
                sinA = sin(rad).toFloat()
            } else {
                cosA = 1f
                sinA = 0f
            }
        }

        /** 按顺时针（屏幕坐标系下为正面积）返回 4 个世界空间顶点 `[x0,y0, x1,y1, x2,y2, x3,y3]`。 */
        fun corners(): FloatArray {
            val ux = halfW * cosA
            val uy = halfW * sinA
            val vx = -halfH * sinA
            val vy = halfH * cosA
            return floatArrayOf(
                cx - ux - vx, cy - uy - vy, // top-left
                cx + ux - vx, cy + uy - vy, // top-right
                cx + ux + vx, cy + uy + vy, // bottom-right
                cx - ux + vx, cy - uy + vy, // bottom-left
            )
        }

        fun aabb(): RectF {
            if (!isRotated) {
                return RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            }
            val ex = abs(halfW * cosA) + abs(halfH * sinA)
            val ey = abs(halfW * sinA) + abs(halfH * cosA)
            return RectF(cx - ex, cy - ey, cx + ex, cy + ey)
        }

        /** 供 `canvas.rotate(angleDeg, cx, cy)` 坐标系直接落笔的局部矩形。 */
        fun toLocalDrawRect(): Rect {
            val l = (cx - halfW).roundToInt()
            val t = (cy - halfH).roundToInt()
            val r = max(l + 1, (cx + halfW).roundToInt())
            val b = max(t + 1, (cy + halfH).roundToInt())
            return Rect(l, t, r, b)
        }

        /** 构造世界空间旋转多边形路径（用于 `canvas.clipOutPath`）。 */
        fun toPath(inflatePx: Float = 0f): Path {
            val box = if (inflatePx > 0f) {
                OrientedBox(cx, cy, halfW + inflatePx, halfH + inflatePx, angleDeg)
            } else this
            val c = box.corners()
            return Path().apply {
                moveTo(c[0], c[1])
                lineTo(c[2], c[3])
                lineTo(c[4], c[5])
                lineTo(c[6], c[7])
                close()
            }
        }

        /**
         * 仅沿自身某一条局部边外扩 [delta]（其余 3 条世界边不动）：
         * `0=左(-u)`, `1=右(+u)`, `2=上(-v)`, `3=下(+v)`。
         */
        fun expandEdge(edge: Int, delta: Float): OrientedBox {
            if (delta <= 0f) return this
            val s = delta * 0.5f
            return when (edge) {
                0 -> OrientedBox(cx - s * cosA, cy - s * sinA, halfW + s, halfH, angleDeg)
                1 -> OrientedBox(cx + s * cosA, cy + s * sinA, halfW + s, halfH, angleDeg)
                2 -> OrientedBox(cx + s * sinA, cy - s * cosA, halfW, halfH + s, angleDeg)
                3 -> OrientedBox(cx - s * sinA, cy + s * cosA, halfW, halfH + s, angleDeg)
                else -> this
            }
        }

        fun edgeNormalX(edge: Int): Float = when (edge) {
            0 -> -cosA
            1 -> cosA
            2 -> sinA
            3 -> -sinA
            else -> 0f
        }

        fun edgeNormalY(edge: Int): Float = when (edge) {
            0 -> -sinA
            1 -> sinA
            2 -> -cosA
            3 -> cosA
            else -> 0f
        }

        fun translated(dx: Float, dy: Float): OrientedBox =
            OrientedBox(cx + dx, cy + dy, halfW, halfH, angleDeg)

        companion object {
            /**
             * 由渲染层的局部 [rect] + 旋转角度/枢轴构造精确的世界空间 OBB。
             * 即使 `(pivotX, pivotY)` 与 `rect.center` 存在像素舍入差，也按真实 Canvas 旋转变换得到世界中心。
             */
            fun fromRect(
                rect: Rect,
                angleDeg: Float = 0f,
                pivotX: Float = -1f,
                pivotY: Float = -1f,
            ): OrientedBox {
                val w = rect.width().toFloat().coerceAtLeast(1f)
                val h = rect.height().toFloat().coerceAtLeast(1f)
                val rx = rect.exactCenterX()
                val ry = rect.exactCenterY()
                if (abs(angleDeg) <= 0.5f) {
                    return OrientedBox(rx, ry, w * 0.5f, h * 0.5f, 0f)
                }
                val px = if (pivotX.isFinite() && pivotX >= 0f) pivotX else rx
                val py = if (pivotY.isFinite() && pivotY >= 0f) pivotY else ry
                val rad = angleDeg.toDouble() * PI / 180.0
                val c = cos(rad).toFloat()
                val s = sin(rad).toFloat()
                val dx = rx - px
                val dy = ry - py
                val worldCx = px + dx * c - dy * s
                val worldCy = py + dx * s + dy * c
                return OrientedBox(worldCx, worldCy, w * 0.5f, h * 0.5f, angleDeg)
            }
        }
    }

    /** SAT 碰撞结果：`(axisX, axisY)` 为单位法向量（由 B 指向 A），`depth` 为沿该轴的最小穿透量。 */
    data class SatOverlap(
        val axisX: Float,
        val axisY: Float,
        val depth: Float,
    )

    data class SolveInput(
        val baseBox: OrientedBox,
        val baseFontSize: Float,
        val targetFontSize: Float,
        /** 是否需要外扩（例如放大倍率、长译 1.10×、超出原框的固定大字号）。 */
        val needExpand: Boolean,
        val maxExpandRatio: Float = 1.85f,
        val maxPadPx: Float = 24f,
        /** 是否允许被 Stage 1 弹开及 Stage 2/3 外扩/挪位（原文模式或固定锚点可设为 false）。 */
        val movable: Boolean = true,
        /** 给定候选 OBB，返回该区域内可完整容纳译文的最大字号（由调用方绑定 LayoutEngine）。 */
        val fitFont: (OrientedBox) -> Float,
    )

    data class SolveOutput(
        val box: OrientedBox,
        val effectiveFontSize: Float,
        /** 相对初始 [SolveInput.baseBox] 是否发生了扩框或位移。 */
        val expandedOrMoved: Boolean,
        /** 最终仍与另一气泡残余交叉时，面积较小（上层）气泡需补紧凑对比底托。 */
        val needsContrastBackplate: Boolean,
    )

    /**
     * 2D SAT 分离轴检测：若 [a] 与 [b] 间距小于 [pad]，返回最小分离向量 [SatOverlap]；否则返回 null。
     */
    fun satOverlap(a: OrientedBox, b: OrientedBox, pad: Float = 0f): SatOverlap? {
        if (!a.isRotated && !b.isRotated) {
            val ox = (a.halfW + b.halfW + pad) - abs(a.cx - b.cx)
            if (ox <= EPS) return null
            val oy = (a.halfH + b.halfH + pad) - abs(a.cy - b.cy)
            if (oy <= EPS) return null
            return if (ox <= oy) {
                SatOverlap(if (a.cx >= b.cx) 1f else -1f, 0f, ox)
            } else {
                SatOverlap(0f, if (a.cy >= b.cy) 1f else -1f, oy)
            }
        }
        // 快速 AABB 粗筛
        val aEx = abs(a.halfW * a.cosA) + abs(a.halfH * a.sinA)
        val aEy = abs(a.halfW * a.sinA) + abs(a.halfH * a.cosA)
        val bEx = abs(b.halfW * b.cosA) + abs(b.halfH * b.sinA)
        val bEy = abs(b.halfW * b.sinA) + abs(b.halfH * b.cosA)
        if (abs(a.cx - b.cx) >= aEx + bEx + pad - EPS) return null
        if (abs(a.cy - b.cy) >= aEy + bEy + pad - EPS) return null

        val dx = a.cx - b.cx
        val dy = a.cy - b.cy
        var minDepth = Float.POSITIVE_INFINITY
        var bestNx = 1f
        var bestNy = 0f

        fun testAxis(nx: Float, ny: Float): Boolean {
            val projA = a.halfW * abs(nx * a.cosA + ny * a.sinA) +
                a.halfH * abs(-nx * a.sinA + ny * a.cosA)
            val projB = b.halfW * abs(nx * b.cosA + ny * b.sinA) +
                b.halfH * abs(-nx * b.sinA + ny * b.cosA)
            val dist = dx * nx + dy * ny
            val overlap = projA + projB + pad - abs(dist)
            if (overlap <= EPS) return false
            if (overlap < minDepth) {
                minDepth = overlap
                if (dist >= 0f) {
                    bestNx = nx
                    bestNy = ny
                } else {
                    bestNx = -nx
                    bestNy = -ny
                }
            }
            return true
        }

        if (!testAxis(a.cosA, a.sinA)) return null
        if (!testAxis(-a.sinA, a.cosA)) return null
        if (!testAxis(b.cosA, b.sinA)) return null
        if (!testAxis(-b.sinA, b.cosA)) return null
        return SatOverlap(bestNx, bestNy, minDepth)
    }

    /**
     * 精确计算两个 OBB 的交集面积占较小框面积的比例（Sutherland-Hodgman 凸多边形裁剪）。
     */
    fun overlapRatio(a: OrientedBox, b: OrientedBox): Float {
        if (satOverlap(a, b, 0f) == null) return 0f
        val minArea = min(a.area, b.area)
        if (minArea <= EPS) return 0f
        if (!a.isRotated && !b.isRotated) {
            val iw = min(a.cx + a.halfW, b.cx + b.halfW) - max(a.cx - a.halfW, b.cx - b.halfW)
            val ih = min(a.cy + a.halfH, b.cy + b.halfH) - max(a.cy - a.halfH, b.cy - b.halfH)
            if (iw <= 0f || ih <= 0f) return 0f
            return ((iw * ih) / minArea).coerceIn(0f, 1f)
        }
        val ca = a.corners()
        val cb = b.corners()
        var poly = ArrayList<Float>(16).apply {
            for (k in 0 until 8) add(ca[k])
        }
        val next = ArrayList<Float>(16)
        // 用 b 的 4 条顺时针有向边裁剪 poly（屏幕 y 向下时，右侧/内部满足 cross >= 0）
        for (edge in 0 until 4) {
            if (poly.size < 6) return 0f
            val x1 = cb[edge * 2]
            val y1 = cb[edge * 2 + 1]
            val x2 = cb[((edge + 1) % 4) * 2]
            val y2 = cb[((edge + 1) % 4) * 2 + 1]
            val ex = x2 - x1
            val ey = y2 - y1
            next.clear()
            val count = poly.size / 2
            var sx = poly[(count - 1) * 2]
            var sy = poly[(count - 1) * 2 + 1]
            var sIn = ex * (sy - y1) - ey * (sx - x1) >= -EPS
            for (k in 0 until count) {
                val px = poly[k * 2]
                val py = poly[k * 2 + 1]
                val pIn = ex * (py - y1) - ey * (px - x1) >= -EPS
                if (pIn != sIn) {
                    val ds = ex * (sy - y1) - ey * (sx - x1)
                    val dp = ex * (py - y1) - ey * (px - x1)
                    val denom = ds - dp
                    val t = if (abs(denom) > 1e-6f) (ds / denom).coerceIn(0f, 1f) else 0.5f
                    next.add(sx + (px - sx) * t)
                    next.add(sy + (py - sy) * t)
                }
                if (pIn) {
                    next.add(px)
                    next.add(py)
                }
                sx = px
                sy = py
                sIn = pIn
            }
            val tmp = poly
            poly = ArrayList(next)
            tmp.clear()
        }
        val n = poly.size / 2
        if (n < 3) return 0f
        var sum = 0.0
        for (k in 0 until n) {
            val j = (k + 1) % n
            sum += poly[k * 2].toDouble() * poly[j * 2 + 1].toDouble() -
                poly[j * 2].toDouble() * poly[k * 2 + 1].toDouble()
        }
        val interArea = abs(sum).toFloat() * 0.5f
        return (interArea / minArea).coerceIn(0f, 1f)
    }

    /** 计算 4 个世界顶点超出画布 `[0, pageW] × [0, pageH]` 的最大越界量（0 表示完全在画布内）。 */
    internal fun pageOverflow(box: OrientedBox, pageW: Float, pageH: Float): Float {
        val c = box.corners()
        var over = 0f
        for (k in 0 until 4) {
            val x = c[k * 2]
            val y = c[k * 2 + 1]
            if (x < 0f) over = max(over, -x)
            if (x > pageW) over = max(over, x - pageW)
            if (y < 0f) over = max(over, -y)
            if (y > pageH) over = max(over, y - pageH)
        }
        return over
    }

    private fun fitsPageBoundary(
        candidate: OrientedBox,
        reference: OrientedBox,
        pageW: Float,
        pageH: Float,
    ): Boolean {
        val candOver = pageOverflow(candidate, pageW, pageH)
        if (candOver <= EPS) return true
        val refOver = pageOverflow(reference, pageW, pageH)
        return candOver <= refOver + EPS
    }

    /**
     * 四阶段 OBB 防重叠求解主入口。
     */
    fun solve(
        inputs: List<SolveInput>,
        unownedObstacles: List<OrientedBox>,
        pageW: Int,
        pageH: Int,
        gapPx: Float,
        allowDisplace: Boolean,
    ): List<SolveOutput> {
        val n = inputs.size
        if (n == 0) return emptyList()
        val pw = pageW.toFloat().coerceAtLeast(1f)
        val ph = pageH.toFloat().coerceAtLeast(1f)
        val gap = gapPx.coerceAtLeast(1f)

        val cur = Array(n) { inputs[it].baseBox }
        val baseFonts = FloatArray(n) { inputs[it].baseFontSize.coerceAtLeast(1f) }
        val targets = FloatArray(n) { inputs[it].targetFontSize.coerceAtLeast(1f) }

        // -------------------- Stage 0: 角部嵌套大框裁剪（如 L 形气泡或旋转大框包住角落小框） --------------------
        // 仅当小框 ≥60% 落在大框内且面积 < 大框 45% 时触发；在大框自身局部坐标系下切出避开小框的最大子矩形
        // （直立与旋转框统一支持），严格保持在原大框范围内（不越界、不影响并排普通气泡与居中十字交叉）。
        val trimmed = BooleanArray(n)
        val trimGap = min(gap, 4f)
        repeat(2) {
            var trimmedAny = false
            val order = (0 until n).sortedByDescending { cur[it].area }
            for (big in order) {
                if (!inputs[big].movable) continue
                val bigBox = cur[big]
                val bigArea = bigBox.area
                if (bigArea <= EPS) continue
                var bestSmall = -1
                var bestOverlap = 0f
                for (small in 0 until n) {
                    if (small == big) continue
                    val smallArea = cur[small].area
                    if (smallArea <= EPS || smallArea >= bigArea * NESTED_AREA_RATIO_MAX) continue
                    val ratio = overlapRatio(bigBox, cur[small])
                    if (ratio >= NESTED_CONTAINMENT_MIN && ratio > bestOverlap) {
                        bestOverlap = ratio
                        bestSmall = small
                    }
                }
                if (bestSmall < 0) continue
                // 将小框 4 顶点投影到大框局部坐标 (u, v)（直立时退化为平移后的轴对齐矩形）
                val sc = cur[bestSmall].corners()
                val c = bigBox.cosA
                val s = bigBox.sinA
                var sMinU = Float.POSITIVE_INFINITY
                var sMaxU = Float.NEGATIVE_INFINITY
                var sMinV = Float.POSITIVE_INFINITY
                var sMaxV = Float.NEGATIVE_INFINITY
                for (k in 0 until 4) {
                    val dx = sc[k * 2] - bigBox.cx
                    val dy = sc[k * 2 + 1] - bigBox.cy
                    val u = dx * c + dy * s
                    val v = -dx * s + dy * c
                    if (u < sMinU) sMinU = u
                    if (u > sMaxU) sMaxU = u
                    if (v < sMinV) sMinV = v
                    if (v > sMaxV) sMaxV = v
                }
                val bL = -bigBox.halfW
                val bR = bigBox.halfW
                val bT = -bigBox.halfH
                val bB = bigBox.halfH
                val minDim = max(16f, baseFonts[big] * 1.1f)
                val candidates = arrayOf(
                    RectF(bL, max(bT, sMaxV + trimGap), bR, bB),   // 下方剩余区 (+v)
                    RectF(bL, bT, bR, min(bB, sMinV - trimGap)),   // 上方剩余区 (-v)
                    RectF(max(bL, sMaxU + trimGap), bT, bR, bB),   // 右侧剩余区 (+u)
                    RectF(bL, bT, min(bR, sMinU - trimGap), bB),   // 左侧剩余区 (-u)
                )
                var bestCand: OrientedBox? = null
                var bestArea = 0f
                for (r in candidates) {
                    val w = r.width()
                    val h = r.height()
                    if (w < minDim || h < minDim) continue
                    val area = w * h
                    if (area < bigArea * NESTED_REMAINING_AREA_MIN) continue
                    if (area > bestArea) {
                        bestArea = area
                        val midU = (r.left + r.right) * 0.5f
                        val midV = (r.top + r.bottom) * 0.5f
                        bestCand = OrientedBox(
                            cx = bigBox.cx + midU * c - midV * s,
                            cy = bigBox.cy + midU * s + midV * c,
                            halfW = w * 0.5f,
                            halfH = h * 0.5f,
                            angleDeg = bigBox.angleDeg,
                        )
                    }
                }
                if (bestCand != null) {
                    cur[big] = bestCand
                    trimmed[big] = true
                    trimmedAny = true
                }
            }
            if (!trimmedAny) return@repeat
        }

        // -------------------- Stage 1: 轻度叠角分级弹开 --------------------
        val stage1ShiftX = FloatArray(n)
        val stage1ShiftY = FloatArray(n)
        val stage1Moved = BooleanArray(n)
        val stage1MaxPush = FloatArray(n) { i ->
            val b = inputs[i].baseBox
            min(min(b.width, b.height) * STAGE1_MAX_PUSH_SHORT_RATIO, max(12f, baseFonts[i] * STAGE1_MAX_PUSH_FONT_MULT))
        }
        val lightPairs = mutableSetOf<Long>()
        val residualPairs = mutableSetOf<Long>()
        fun pairKey(i: Int, j: Int): Long {
            val lo = min(i, j).toLong()
            val hi = max(i, j).toLong()
            return (lo shl 32) or (hi and 0xffffffffL)
        }

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val r = overlapRatio(cur[i], cur[j])
                if (r > EPS) {
                    val canMoveAny = inputs[i].movable || inputs[j].movable
                    val sep = if (canMoveAny && r >= LIGHT_OVERLAP_RATIO_MAX && r < MODERATE_OVERLAP_RATIO_MAX) {
                        satOverlap(cur[i], cur[j], min(gap, 2f))
                    } else null
                    val maxPushSum = (if (inputs[i].movable) stage1MaxPush[i] else 0f) +
                        (if (inputs[j].movable) stage1MaxPush[j] else 0f)
                    if (canMoveAny && (r < LIGHT_OVERLAP_RATIO_MAX || (sep != null && sep.depth <= maxPushSum))) {
                        lightPairs += pairKey(i, j)
                    } else {
                        residualPairs += pairKey(i, j)
                    }
                }
            }
        }

        fun createsWorseThirdOverlap(idx: Int, cand: OrientedBox, partner: Int): Boolean {
            if (!fitsPageBoundary(cand, cur[idx], pw, ph)) return true
            for (obs in unownedObstacles) {
                if (satOverlap(cand, obs, 0f) != null && satOverlap(cur[idx], obs, 0f) == null) return true
            }
            for (k in 0 until n) {
                if (k == idx || k == partner) continue
                val before = overlapRatio(cur[idx], cur[k])
                val after = overlapRatio(cand, cur[k])
                if (after > before + 0.02f) return true
            }
            return false
        }

        if (lightPairs.isNotEmpty()) {
            repeat(STAGE1_ITERS) {
                var movedAny = false
                for (key in lightPairs) {
                    val i = (key ushr 32).toInt()
                    val j = (key and 0xffffffffL).toInt()
                    val sep = satOverlap(cur[i], cur[j], min(gap, 2f)) ?: continue
                    val canI = inputs[i].movable
                    val canJ = inputs[j].movable
                    if (!canI && !canJ) continue
                    val wI = if (canI && canJ) 0.5f else if (canI) 1f else 0f
                    val wJ = if (canI && canJ) 0.5f else if (canJ) 1f else 0f

                    fun clampedPush(idx: Int, rawDx: Float, rawDy: Float): Pair<Float, Float> {
                        if (rawDx == 0f && rawDy == 0f) return 0f to 0f
                        val candSx = stage1ShiftX[idx] + rawDx
                        val candSy = stage1ShiftY[idx] + rawDy
                        val mag = hypot(candSx.toDouble(), candSy.toDouble()).toFloat()
                        val lim = stage1MaxPush[idx]
                        val finalSx = if (mag > lim && mag > EPS) candSx * (lim / mag) else candSx
                        val finalSy = if (mag > lim && mag > EPS) candSy * (lim / mag) else candSy
                        return (finalSx - stage1ShiftX[idx]) to (finalSy - stage1ShiftY[idx])
                    }

                    val (dxI, dyI) = clampedPush(i, sep.axisX * sep.depth * wI, sep.axisY * sep.depth * wI)
                    val (dxJ, dyJ) = clampedPush(j, -sep.axisX * sep.depth * wJ, -sep.axisY * sep.depth * wJ)
                    val candI = cur[i].translated(dxI, dyI)
                    val candJ = cur[j].translated(dxJ, dyJ)

                    val okI = (dxI != 0f || dyI != 0f) && !createsWorseThirdOverlap(i, candI, j)
                    val okJ = (dxJ != 0f || dyJ != 0f) && !createsWorseThirdOverlap(j, candJ, i)
                    if (okI) {
                        cur[i] = candI
                        stage1ShiftX[i] += dxI
                        stage1ShiftY[i] += dyI
                        stage1Moved[i] = true
                        movedAny = true
                    }
                    if (okJ) {
                        cur[j] = candJ
                        stage1ShiftX[j] += dxJ
                        stage1ShiftY[j] += dyJ
                        stage1Moved[j] = true
                        movedAny = true
                    }
                }
                if (!movedAny) return@repeat
            }
            // Stage 1 后若仍相交，升级为残余交叉对
            for (key in lightPairs) {
                val i = (key ushr 32).toInt()
                val j = (key and 0xffffffffL).toInt()
                if (satOverlap(cur[i], cur[j], 0f) != null) {
                    residualPairs += key
                }
            }
        }

        // -------------------- Stage 1b: 允许挪位模式下分离非同心深度重叠对 --------------------
        // 仅当用户显式开启 allowDisplace 时执行：对偏心侧重叠/非同心嵌套对沿最小穿透轴做受限微移（<= 0.8× 自身尺寸），
        // 真·同心十字交叉（交集 ≥ 75% 且中心紧贴）保持原地不动、交给上层对比底托兜底。
        if (allowDisplace && residualPairs.isNotEmpty()) {
            fun withinDisplaceLimit(idx: Int, cand: OrientedBox): Boolean {
                val base = inputs[idx].baseBox
                val dx = cand.cx - base.cx
                val dy = cand.cy - base.cy
                val maxRadial = max(base.width, base.height) * STAGE3_MAX_SHIFT_RATIO
                if (hypot(dx.toDouble(), dy.toDouble()).toFloat() > maxRadial + EPS) return false
                val localDx = abs(dx * base.cosA + dy * base.sinA)
                val localDy = abs(-dx * base.sinA + dy * base.cosA)
                return localDx <= base.width * STAGE3_MAX_SHIFT_RATIO + EPS &&
                    localDy <= base.height * STAGE3_MAX_SHIFT_RATIO + EPS
            }

            val deepCandidates = residualPairs.filter { key ->
                val i = (key ushr 32).toInt()
                val j = (key and 0xffffffffL).toInt()
                if (!inputs[i].movable && !inputs[j].movable) return@filter false
                val r = overlapRatio(cur[i], cur[j])
                val centerDist = hypot((cur[i].cx - cur[j].cx).toDouble(), (cur[i].cy - cur[j].cy).toDouble()).toFloat()
                val minHalf = min(min(cur[i].halfW, cur[i].halfH), min(cur[j].halfW, cur[j].halfH))
                !(r >= DEEP_CROSS_RATIO_MIN && centerDist < minHalf * 0.75f)
            }
            if (deepCandidates.isNotEmpty()) {
                repeat(STAGE1B_ITERS) {
                    var movedAny = false
                    for (key in deepCandidates) {
                        val i = (key ushr 32).toInt()
                        val j = (key and 0xffffffffL).toInt()
                        val sep = satOverlap(cur[i], cur[j], min(gap, 2f)) ?: continue
                        val canI = inputs[i].movable
                        val canJ = inputs[j].movable
                        if (!canI && !canJ) continue
                        val areaI = cur[i].area
                        val areaJ = cur[j].area
                        val (wI, wJ) = when {
                            !canI -> 0f to 1f
                            !canJ -> 1f to 0f
                            areaI < areaJ * 0.7f -> 0.75f to 0.25f
                            areaJ < areaI * 0.7f -> 0.25f to 0.75f
                            else -> 0.5f to 0.5f
                        }
                        val dxI = sep.axisX * sep.depth * wI
                        val dyI = sep.axisY * sep.depth * wI
                        val dxJ = -sep.axisX * sep.depth * wJ
                        val dyJ = -sep.axisY * sep.depth * wJ
                        val candI = cur[i].translated(dxI, dyI)
                        val candJ = cur[j].translated(dxJ, dyJ)
                        val okI = (dxI != 0f || dyI != 0f) && withinDisplaceLimit(i, candI) && !createsWorseThirdOverlap(i, candI, j)
                        val okJ = (dxJ != 0f || dyJ != 0f) && withinDisplaceLimit(j, candJ) && !createsWorseThirdOverlap(j, candJ, i)
                        if (okI) {
                            cur[i] = candI
                            stage1Moved[i] = true
                            movedAny = true
                        }
                        if (okJ) {
                            cur[j] = candJ
                            stage1Moved[j] = true
                            movedAny = true
                        }
                    }
                    if (!movedAny) return@repeat
                }
                val resolvedKeys = residualPairs.filter { key ->
                    val i = (key ushr 32).toInt()
                    val j = (key and 0xffffffffL).toInt()
                    satOverlap(cur[i], cur[j], 0f) == null
                }
                residualPairs.removeAll(resolvedKeys.toSet())
            }
        }

        // 记录 Stage 1 后的基准锚点（作为 Stage 2 尺寸预算与 Stage 3 位移上限的基准）
        val anchorBoxes = Array(n) { cur[it] }
        val residualOf = Array(n) { HashSet<Int>() }
        for (key in residualPairs) {
            val i = (key ushr 32).toInt()
            val j = (key and 0xffffffffL).toInt()
            residualOf[i].add(j)
            residualOf[j].add(i)
        }
        // 也检查初始就与 unownedObstacles 相交的情况，记入忽略初始重叠集合（但仍锁朝向边）
        val residualUnownedOf = Array(n) { HashSet<Int>() }
        for (i in 0 until n) {
            for (u in unownedObstacles.indices) {
                if (satOverlap(cur[i], unownedObstacles[u], 0f) != null) {
                    residualUnownedOf[i].add(u)
                }
            }
        }

        val maxW = FloatArray(n) { i ->
            val b = anchorBoxes[i]
            max(b.width * inputs[i].maxExpandRatio, b.width + inputs[i].maxPadPx).coerceAtMost(pw)
        }
        val maxH = FloatArray(n) { i ->
            val b = anchorBoxes[i]
            max(b.height * inputs[i].maxExpandRatio, b.height + inputs[i].maxPadPx).coerceAtMost(ph)
        }

        // 检查 candidate 相对其他所有气泡与未译障碍是否合法
        fun isCandidateClear(idx: Int, cand: OrientedBox, ref: OrientedBox): Boolean {
            if (!fitsPageBoundary(cand, ref, pw, ph)) return false
            for (u in unownedObstacles.indices) {
                val obs = unownedObstacles[u]
                if (u in residualUnownedOf[idx]) {
                    if (overlapRatio(cand, obs) > overlapRatio(ref, obs) + 0.005f) return false
                } else {
                    if (satOverlap(cand, obs, gap) != null) return false
                }
            }
            for (j in 0 until n) {
                if (j == idx) continue
                if (j in residualOf[idx]) {
                    if (overlapRatio(cand, cur[j]) > overlapRatio(ref, cur[j]) + 0.005f) return false
                } else {
                    if (satOverlap(cand, cur[j], gap) != null) return false
                }
            }
            return true
        }

        // -------------------- Stage 2: 四边独立同步渐进生长 --------------------
        val edgeLocked = Array(n) { BooleanArray(4) }
        // 对残余交叉对，只锁死朝向对方中心的那 1–2 条边，彻底根除“初始相交就跳过障碍”的链式失控
        fun lockFacingEdges(idx: Int, box: OrientedBox, other: OrientedBox) {
            val vx = other.cx - box.cx
            val vy = other.cy - box.cy
            val len = hypot(vx.toDouble(), vy.toDouble()).toFloat()
            if (len <= EPS) {
                edgeLocked[idx].fill(true)
                return
            }
            val ux = vx / len
            val uy = vy / len
            for (e in 0 until 4) {
                val dot = box.edgeNormalX(e) * ux + box.edgeNormalY(e) * uy
                if (dot > 0.25f) edgeLocked[idx][e] = true
            }
        }
        for (i in 0 until n) {
            for (j in residualOf[i]) lockFacingEdges(i, cur[i], cur[j])
            for (u in residualUnownedOf[i]) lockFacingEdges(i, cur[i], unownedObstacles[u])
        }

        val currentFit = FloatArray(n) { i ->
            if (trimmed[i] || (inputs[i].needExpand && inputs[i].movable && stage1Moved[i])) {
                inputs[i].fitFont(cur[i])
            } else {
                baseFonts[i]
            }
        }
        val active = BooleanArray(n) { i ->
            inputs[i].needExpand && inputs[i].movable && currentFit[i] < targets[i] - FONT_EPS
        }

        fun tightenBox(idx: Int, prev: OrientedBox, reached: OrientedBox): Pair<OrientedBox, Float> {
            val target = targets[idx]
            var lo = 0f
            var hi = 1f
            var bestBox = reached
            var bestFit = inputs[idx].fitFont(reached)
            repeat(TIGHTEN_ITERS) {
                val mid = (lo + hi) * 0.5f
                val cand = OrientedBox(
                    cx = prev.cx + (reached.cx - prev.cx) * mid,
                    cy = prev.cy + (reached.cy - prev.cy) * mid,
                    halfW = prev.halfW + (reached.halfW - prev.halfW) * mid,
                    halfH = prev.halfH + (reached.halfH - prev.halfH) * mid,
                    angleDeg = prev.angleDeg,
                )
                if (isCandidateClear(idx, cand, prev)) {
                    val f = inputs[idx].fitFont(cand)
                    if (f >= target - FONT_EPS) {
                        bestBox = cand
                        bestFit = f
                        hi = mid
                    } else {
                        lo = mid
                    }
                } else {
                    lo = mid
                }
            }
            return bestBox to bestFit
        }

        fun tryExpandEdge(idx: Int, edge: Int, step: Float): Boolean {
            if (step <= 0.25f || edgeLocked[idx][edge]) return false
            val full = cur[idx].expandEdge(edge, step)
            if (isCandidateClear(idx, full, cur[idx])) {
                cur[idx] = full
                return true
            }
            // 撞墙时尝试一次半步贴合至安全间距，锁死该边并如实回报已发生生长（避免 currentFit 过期与漏掉 tightenBox）
            val half = cur[idx].expandEdge(edge, step * 0.5f)
            edgeLocked[idx][edge] = true
            if (step * 0.5f > 0.25f && isCandidateClear(idx, half, cur[idx])) {
                cur[idx] = half
                return true
            }
            return false
        }

        val budgetW = FloatArray(n) { i -> (maxW[i] - anchorBoxes[i].width).coerceAtLeast(0f) }
        val budgetH = FloatArray(n) { i -> (maxH[i] - anchorBoxes[i].height).coerceAtLeast(0f) }

        for (round in 0 until GROWTH_ROUNDS) {
            var anyActive = false
            val order = if (round % 2 == 0) (0 until n) else (n - 1 downTo 0)
            for (i in order) {
                if (!active[i]) continue
                if (edgeLocked[i].all { it }) {
                    active[i] = false
                    continue
                }
                val prevBox = cur[i]
                var grew = false

                val remW = (maxW[i] - cur[i].width).coerceAtLeast(0f)
                val openHCount = (if (!edgeLocked[i][0]) 1 else 0) + (if (!edgeLocked[i][1]) 1 else 0)
                if (openHCount > 0 && remW > 0.25f) {
                    val stepW = min(remW / openHCount, (budgetW[i] / GROWTH_ROUNDS) / openHCount)
                        .coerceAtLeast(min(remW / openHCount, 1f))
                    if (tryExpandEdge(i, 0, stepW)) grew = true
                    if (tryExpandEdge(i, 1, stepW)) grew = true
                } else {
                    edgeLocked[i][0] = true
                    edgeLocked[i][1] = true
                }

                val remH = (maxH[i] - cur[i].height).coerceAtLeast(0f)
                val openVCount = (if (!edgeLocked[i][2]) 1 else 0) + (if (!edgeLocked[i][3]) 1 else 0)
                if (openVCount > 0 && remH > 0.25f) {
                    val stepH = min(remH / openVCount, (budgetH[i] / GROWTH_ROUNDS) / openVCount)
                        .coerceAtLeast(min(remH / openVCount, 1f))
                    if (tryExpandEdge(i, 2, stepH)) grew = true
                    if (tryExpandEdge(i, 3, stepH)) grew = true
                } else {
                    edgeLocked[i][2] = true
                    edgeLocked[i][3] = true
                }

                if (!grew) {
                    active[i] = false
                    continue
                }
                val newFit = inputs[i].fitFont(cur[i])
                if (newFit >= targets[i] - FONT_EPS) {
                    val (tightBox, tightFit) = tightenBox(i, prevBox, cur[i])
                    cur[i] = tightBox
                    currentFit[i] = tightFit
                    active[i] = false
                } else {
                    currentFit[i] = newFit
                    anyActive = true
                }
            }
            if (!anyActive) break
        }

        // -------------------- Stage 3: 允许挪位保字号（仅 allowDisplace == true） --------------------
        if (allowDisplace) {
            val diag = 0.70710677f
            val localDirs = arrayOf(
                -1f to 0f, 1f to 0f, 0f to -1f, 0f to 1f,
                -diag to -diag, diag to -diag, -diag to diag, diag to diag,
            )
            for (i in 0 until n) {
                if (!inputs[i].needExpand || !inputs[i].movable) continue
                if (residualOf[i].isNotEmpty() || residualUnownedOf[i].isNotEmpty()) continue
                if (currentFit[i] >= targets[i] - 0.25f) continue

                val anchor = anchorBoxes[i]
                val maxShiftX = anchor.width * STAGE3_MAX_SHIFT_RATIO
                val maxShiftY = anchor.height * STAGE3_MAX_SHIFT_RATIO
                val maxShiftRadial = max(anchor.width, anchor.height) * STAGE3_MAX_SHIFT_RATIO
                if (maxShiftRadial <= 1f) continue

                fun withinShiftLimit(cand: OrientedBox): Boolean {
                    val dx = cand.cx - anchor.cx
                    val dy = cand.cy - anchor.cy
                    if (hypot(dx.toDouble(), dy.toDouble()).toFloat() > maxShiftRadial + EPS) return false
                    // 换算到局部坐标检查单轴位移不超过 0.8× 对应边
                    val localDx = abs(dx * anchor.cosA + dy * anchor.sinA)
                    val localDy = abs(-dx * anchor.sinA + dy * anchor.cosA)
                    return localDx <= maxShiftX + EPS && localDy <= maxShiftY + EPS
                }

                fun shiftDistSq(cand: OrientedBox): Float {
                    val dx = cand.cx - anchor.cx
                    val dy = cand.cy - anchor.cy
                    return dx * dx + dy * dy
                }

                for (dispRound in 0 until DISPLACE_ROUNDS) {
                    if (currentFit[i] >= targets[i] - FONT_EPS) break
                    // 按“背离已锁边”的优先级排序探测方向
                    var prefLx = 0f
                    var prefLy = 0f
                    if (edgeLocked[i][0]) prefLx += 1f
                    if (edgeLocked[i][1]) prefLx -= 1f
                    if (edgeLocked[i][2]) prefLy += 1f
                    if (edgeLocked[i][3]) prefLy -= 1f
                    val rankedDirs = localDirs.sortedByDescending { (lx, ly) -> lx * prefLx + ly * prefLy }

                    val savedBox = cur[i]
                    val savedFit = currentFit[i]
                    val savedLocks = edgeLocked[i].copyOf()
                    var bestBox = savedBox
                    var bestFit = savedFit
                    var bestShiftDistSq = shiftDistSq(savedBox)
                    var bestLocks = savedLocks

                    // 首轮同时探测从紧凑基准框 [anchor] 与当前框 [savedBox] 出发的平移；次轮不再重复以不变的 anchor 重搜。
                    val startCandidates = if (dispRound == 0 && savedBox != anchor) listOf(anchor, savedBox) else listOf(savedBox)
                    // 从小到大步长探测：避免越过前方窄障碍「瞬移」，且优先保留位移更小的达标解。
                    val stepFractions = floatArrayOf(0.25f, 0.50f, 0.75f, 0.95f)

                    fun tryExpandStage3PairOrSingle(edgeA: Int, edgeB: Int, step: Float): Boolean {
                        if (step <= 0.25f) return false
                        val openA = !edgeLocked[i][edgeA]
                        val openB = !edgeLocked[i][edgeB]
                        if (openA && openB) {
                            val both = cur[i].expandEdge(edgeA, step).expandEdge(edgeB, step)
                            if (withinShiftLimit(both) && isCandidateClear(i, both, cur[i])) {
                                cur[i] = both
                                return true
                            }
                        }
                        var any = false
                        for (edge in intArrayOf(edgeA, edgeB)) {
                            if (edgeLocked[i][edge]) continue
                            val full = cur[i].expandEdge(edge, step)
                            if (withinShiftLimit(full) && isCandidateClear(i, full, cur[i])) {
                                cur[i] = full
                                any = true
                            } else {
                                val half = cur[i].expandEdge(edge, step * 0.5f)
                                if (step * 0.5f > 0.25f && withinShiftLimit(half) && isCandidateClear(i, half, cur[i])) {
                                    cur[i] = half
                                    any = true
                                }
                                edgeLocked[i][edge] = true
                            }
                        }
                        return any
                    }

                    for (startBase in startCandidates) {
                        for ((lx, ly) in rankedDirs) {
                            // 按当前局部方向精确计算合法最大步长（确保长宽比 > 2.86 的细长气泡沿短边方向也能正常挪位）
                            var dirMaxStep = maxShiftRadial
                            if (abs(lx) > EPS) dirMaxStep = min(dirMaxStep, maxShiftX / abs(lx))
                            if (abs(ly) > EPS) dirMaxStep = min(dirMaxStep, maxShiftY / abs(ly))
                            if (dirMaxStep <= 1f) continue

                            val wx = lx * anchor.cosA - ly * anchor.sinA
                            val wy = lx * anchor.sinA + ly * anchor.cosA

                            for (frac in stepFractions) {
                                val step = dirMaxStep * frac
                                if (step <= 1f) continue
                                val cand = startBase.translated(wx * step, wy * step)
                                // 近步撞墙或越界时立即终止该方向后续大步探测，杜绝跨越窄障碍「越墙瞬移」
                                if (!withinShiftLimit(cand) || !isCandidateClear(i, cand, startBase)) break

                                cur[i] = cand
                                edgeLocked[i].fill(false)

                                // 平移获得空隙后，执行局部四边生长；仅在宽/高突破当前最优或生长结束时度量字号以控 CPU 开销
                                var probePrev = cand
                                var probeFit = if (cand.width > bestBox.width || cand.height > bestBox.height) {
                                    inputs[i].fitFont(cand)
                                } else {
                                    -1f
                                }
                                for (sub in 0 until 8) {
                                    if (probeFit >= targets[i] - FONT_EPS) break
                                    if (edgeLocked[i].all { it }) break
                                    probePrev = cur[i]
                                    var subGrew = false
                                    val remW = (maxW[i] - cur[i].width).coerceAtLeast(0f)
                                    val remH = (maxH[i] - cur[i].height).coerceAtLeast(0f)
                                    val openH = (if (!edgeLocked[i][0]) 1 else 0) + (if (!edgeLocked[i][1]) 1 else 0)
                                    val openV = (if (!edgeLocked[i][2]) 1 else 0) + (if (!edgeLocked[i][3]) 1 else 0)
                                    if (openH > 0 && remW > 0.25f) {
                                        val sw = min(remW / openH, (budgetW[i] / 6f) / openH).coerceAtLeast(min(remW / openH, 1f))
                                        if (tryExpandStage3PairOrSingle(0, 1, sw)) subGrew = true
                                    } else {
                                        edgeLocked[i][0] = true
                                        edgeLocked[i][1] = true
                                    }
                                    if (openV > 0 && remH > 0.25f) {
                                        val sh = min(remH / openV, (budgetH[i] / 6f) / openV).coerceAtLeast(min(remH / openV, 1f))
                                        if (tryExpandStage3PairOrSingle(2, 3, sh)) subGrew = true
                                    } else {
                                        edgeLocked[i][2] = true
                                        edgeLocked[i][3] = true
                                    }
                                    if (!subGrew) break
                                    if (cur[i].width > bestBox.width + 0.5f || cur[i].height > bestBox.height + 0.5f || sub == 7) {
                                        probeFit = inputs[i].fitFont(cur[i])
                                    }
                                }
                                if (probeFit < 0f && (cur[i].width > bestBox.width + 0.5f || cur[i].height > bestBox.height + 0.5f)) {
                                    probeFit = inputs[i].fitFont(cur[i])
                                }
                                if (probeFit >= targets[i] - FONT_EPS) {
                                    val (tightBox, tightFit) = tightenBox(i, probePrev, cur[i])
                                    if (withinShiftLimit(tightBox)) {
                                        cur[i] = tightBox
                                        probeFit = tightFit
                                    }
                                }
                                val candDistSq = shiftDistSq(cur[i])
                                val reachedTarget = probeFit >= targets[i] - FONT_EPS
                                val bestReached = bestFit >= targets[i] - FONT_EPS
                                val isBetter = when {
                                    reachedTarget && bestReached -> candDistSq < bestShiftDistSq - 1f
                                    probeFit > bestFit + 0.1f -> true
                                    else -> false
                                }
                                if (isBetter) {
                                    bestBox = cur[i]
                                    bestFit = probeFit
                                    bestShiftDistSq = candDistSq
                                    bestLocks = edgeLocked[i].copyOf()
                                }
                                cur[i] = savedBox
                                System.arraycopy(savedLocks, 0, edgeLocked[i], 0, 4)
                                // 本方向近步已达标时不再继续试更远步长
                                if (reachedTarget) break
                            }
                        }
                    }

                    if (bestBox != savedBox && (bestFit > savedFit + 0.1f ||
                            (bestFit >= targets[i] - FONT_EPS && bestShiftDistSq < shiftDistSq(savedBox) - 1f))
                    ) {
                        cur[i] = bestBox
                        currentFit[i] = bestFit
                        System.arraycopy(bestLocks, 0, edgeLocked[i], 0, 4)
                    } else {
                        break
                    }
                }
            }
        }

        // -------------------- Stage 4: 字号封顶 & 残余交叉上层底托标记 --------------------
        // 调用方按输入索引顺序绘制（下标大者后画在上层），故对残余交叉对 (i, j) (i < j) 固定为后画的 j 补紧凑底托。
        val needsBackplate = BooleanArray(n)
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (satOverlap(cur[i], cur[j], 0f) != null) {
                    needsBackplate[j] = true
                }
            }
        }

        return List(n) { i ->
            val inp = inputs[i]
            val finalBox = cur[i]
            // 仅 Stage 0 向内裁剪（仍完整位于原框内）不视为越界外扩，避免给已擦除原气泡额外叠柔边底托
            val refBox = if (trimmed[i]) anchorBoxes[i] else inp.baseBox
            val movedOrExpanded =
                abs(finalBox.cx - refBox.cx) > 0.5f ||
                    abs(finalBox.cy - refBox.cy) > 0.5f ||
                    abs(finalBox.halfW - refBox.halfW) > 0.5f ||
                    abs(finalBox.halfH - refBox.halfH) > 0.5f
            val effectiveSize = if ((inp.needExpand || trimmed[i]) && inp.movable) {
                val ceiling = currentFit[i].coerceAtLeast(1f)
                // 严格不超过目标字号，且不超过当前无碰撞框的实际容纳上限（不溢出、不截断、不过大）
                min(inp.targetFontSize, ceiling).coerceAtLeast(1f)
            } else {
                inp.targetFontSize.coerceAtLeast(1f)
            }
            SolveOutput(
                box = finalBox,
                effectiveFontSize = effectiveSize,
                expandedOrMoved = movedOrExpanded,
                needsContrastBackplate = needsBackplate[i],
            )
        }
    }
}
