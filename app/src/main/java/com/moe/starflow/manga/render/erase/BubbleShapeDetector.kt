package com.moe.starflow.manga.render.erase

/**
 * 气泡形状推断：从「容器矩形内的像素」估出气泡实际占据的区域。
 *
 * 为什么需要它：检测器只给文字框（`BubbleRegion.rect` 是文字包围盒），而气泡本身
 * 可能是椭圆/圆角矩形。若直接按矩形填充，椭圆四角会涂到气泡外的画面上。
 *
 * 输入输出都是**纯数据**（ARGB 数组 + 宽高），不碰 `Bitmap`，因此可以在纯 JVM 测试里覆盖。
 * 掩膜 `1` 表示属于气泡内部，`0` 表示外部；调用方负责按自己的坐标空间裁剪。
 *
 * 判定顺序：主色连通域（CONTOUR）→ 面积比不合理则回退内切椭圆（ELLIPSE）或内缩圆角矩形（RECT）。
 * 回退不是"猜得更好"，而是"至少不涂到容器外"，且形状可控。
 */
internal enum class BubbleShapeKind {
    /** 主色连通域，贴合真实气泡轮廓。 */
    CONTOUR,

    /** 连通域失败时的内切椭圆（适合圆形/椭圆对话框）。 */
    ELLIPSE,

    /** 连通域失败、且容器不像气泡时的内缩圆角矩形。 */
    RECT
}

/** 与输入像素同尺寸的掩膜；`1` = 气泡内部。 */
internal class BubbleMask(
    val kind: BubbleShapeKind,
    val width: Int,
    val height: Int,
    val pixels: ByteArray
) {
    fun contains(x: Int, y: Int): Boolean =
        x in 0 until width && y in 0 until height && pixels[y * width + x].toInt() != 0

    val area: Int
        get() {
            var n = 0
            for (p in pixels) if (p.toInt() != 0) n++
            return n
        }

    fun areaRatio(): Float = if (width <= 0 || height <= 0) 0f else area.toFloat() / (width * height)
}

internal object BubbleShapeDetector {

    /**
     * 面积上限：超过就降采样再算。容器最多是"一页里的一个气泡"，
     * 正常远小于这个值；设上限是为了防止异常框（整页）拖慢渲染。
     */
    const val MAX_PIXELS = 400_000

    /** 连通域面积占比的合理区间；超出说明主色铺满或几乎没铺到，判为推断失败。 */
    private const val MIN_AREA_RATIO = 0.02f
    private const val MAX_AREA_RATIO = 0.98f

    /** 回退矩形/椭圆的内缩比例，避免贴到气泡边框上。 */
    private const val FALLBACK_INSET_RATIO = 0.06f

    /**
     * @param pixels 容器矩形内的 ARGB 像素，行优先
     * @param preferEllipse 容器来自检测器的气泡框时为 true；纯文字框时为 false
     */
    fun detect(
        pixels: IntArray,
        width: Int,
        height: Int,
        preferEllipse: Boolean
    ): BubbleMask {
        require(width > 0 && height > 0) { "尺寸必须为正" }
        require(pixels.size >= width * height) { "像素数组小于宽×高" }

        val step = stepFor(width, height)
        val sw = (width + step - 1) / step
        val sh = (height + step - 1) / step
        val small = if (step == 1) pixels else downsample(pixels, width, height, sw, sh, step)

        val mask = detectAt(small, sw, sh, preferEllipse)?.let { upscale(it, sw, sh, width, height, step) }
            ?: fallbackMask(width, height, preferEllipse)

        // 统一内缩 1px：形状边缘常有抗锯齿/描边像素，留着会擦到边框。
        return erode(mask, 1)
    }

    // ---------------- 主流程 ----------------

    private fun detectAt(pixels: IntArray, w: Int, h: Int, preferEllipse: Boolean): BubbleMask? {
        val (main, tolerance) = mainColorAndTolerance(pixels, w, h)
        val seed = findSeed(pixels, w, h, main, tolerance) ?: return null

        // 1) 主色连通域
        val raw = ByteArray(w * h)
        floodFill(pixels, w, h, seed, main, tolerance, raw)

        // 2) 填洞：从四周灌背景，灌不到的凹陷属于气泡内部（文字笔画形成的洞）
        fillHoles(raw, w, h)

        // 3) 去掉零星噪点（只保留最大连通分量）
        val largest = keepLargestComponent(raw, w, h) ?: return null

        val candidate = BubbleMask(BubbleShapeKind.CONTOUR, w, h, largest)
        val ratio = candidate.areaRatio()
        if (ratio < MIN_AREA_RATIO) return null
        if (ratio > MAX_AREA_RATIO) {
            // 整个容器同色 = 容器本身就是气泡（没有"画外"要保护）。
            // 此时回退椭圆会漏掉矩形气泡的四角，直接整块。
            return BubbleMask(BubbleShapeKind.RECT, w, h, ByteArray(w * h) { 1 })
        }
        return candidate
    }

    private fun stepFor(width: Int, height: Int): Int {
        val area = width.toLong() * height.toLong()
        if (area <= MAX_PIXELS) return 1
        var step = 1
        while ((width.toLong() + step - 1) / step * ((height.toLong() + step - 1) / step) > MAX_PIXELS) step++
        return step
    }

    private fun downsample(
        pixels: IntArray,
        width: Int,
        height: Int,
        sw: Int,
        sh: Int,
        step: Int
    ): IntArray {
        val out = IntArray(sw * sh)
        for (y in 0 until sh) {
            val sy = minOf(height - 1, y * step)
            for (x in 0 until sw) {
                val sx = minOf(width - 1, x * step)
                out[y * sw + x] = pixels[sy * width + sx]
            }
        }
        return out
    }

    private fun upscale(
        small: BubbleMask,
        sw: Int,
        sh: Int,
        width: Int,
        height: Int,
        step: Int
    ): BubbleMask {
        if (step == 1 && sw == width && sh == height) return small
        val out = ByteArray(width * height)
        for (y in 0 until height) {
            val sy = minOf(sh - 1, y / step)
            val row = sy * sw
            val dst = y * width
            for (x in 0 until width) {
                out[dst + x] = small.pixels[row + minOf(sw - 1, x / step)]
            }
        }
        return BubbleMask(small.kind, width, height, out)
    }

    // ---------------- 主色与容差 ----------------

    /**
     * 主色取**中心 40% 区域**的中位数，不能取四边带：
     * 椭圆气泡的外接矩形四角是画外背景，按边采样会把"背景色"当成气泡色，掩膜整个反掉。
     * 中心区以气泡内部为主，文字占比通常 <50%，中位数仍然落在底色上。
     *
     * 容差取样本到主色距离的中位数 ×3 并夹在 [16,72]，浅色彩页也能自适应。
     */
    private fun mainColorAndTolerance(pixels: IntArray, w: Int, h: Int): Pair<Int, Int> {
        val bw = maxOf(4, w * 2 / 5)
        val bh = maxOf(4, h * 2 / 5)
        val x0 = (w - bw) / 2
        val y0 = (h - bh) / 2
        val stepX = maxOf(1, bw / 24)
        val stepY = maxOf(1, bh / 24)
        val samples = ArrayList<Int>(700)
        var y = y0
        while (y < y0 + bh) {
            var x = x0
            while (x < x0 + bw) {
                samples.add(pixels[y * w + x])
                x += stepX
            }
            y += stepY
        }
        if (samples.isEmpty()) samples.add(pixels[0])

        val r = median(samples.map { (it shr 16) and 0xFF })
        val g = median(samples.map { (it shr 8) and 0xFF })
        val b = median(samples.map { it and 0xFF })
        val main = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

        val distances = samples.map { chebyshev(it, main) }.sorted()
        val mad = distances[distances.size / 2]
        val tolerance = (mad * 3 + 12).coerceIn(16, 72)
        return main to tolerance
    }

    private fun median(values: List<Int>): Int {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun chebyshev(color: Int, other: Int): Int {
        val dr = kotlin.math.abs(((color shr 16) and 0xFF) - ((other shr 16) and 0xFF))
        val dg = kotlin.math.abs(((color shr 8) and 0xFF) - ((other shr 8) and 0xFF))
        val db = kotlin.math.abs((color and 0xFF) - (other and 0xFF))
        return maxOf(dr, dg, db)
    }

    /** 从中心向外找第一个接近主色的像素，避免中心恰好压在黑字上。 */
    private fun findSeed(pixels: IntArray, w: Int, h: Int, main: Int, tolerance: Int): Int? {
        val cx = w / 2
        val cy = h / 2
        val maxR = maxOf(cx, cy)
        for (r in 0..maxR) {
            for (dy in -r..r) {
                for (dx in -r..r) {
                    if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != r) continue
                    val x = cx + dx
                    val y = cy + dy
                    if (x !in 0 until w || y !in 0 until h) continue
                    val p = pixels[y * w + x]
                    if (chebyshev(p, main) <= tolerance) return y * w + x
                }
            }
        }
        return null
    }

    // ---------------- 形态学 ----------------

    private fun floodFill(
        pixels: IntArray,
        w: Int,
        h: Int,
        seed: Int,
        main: Int,
        tolerance: Int,
        out: ByteArray
    ) {
        val stack = IntArray(w * h)
        var top = 0

        // 局部函数必须在调用前声明（Kotlin 不做前向引用）
        fun visit(n: Int) {
            if (out[n].toInt() != 0) return
            if (chebyshev(pixels[n], main) > tolerance) return
            out[n] = 1
            stack[top++] = n
        }

        stack[top++] = seed
        out[seed] = 1
        while (top > 0) {
            val idx = stack[--top]
            val x = idx % w
            val y = idx / w
            if (x > 0) visit(idx - 1)
            if (x < w - 1) visit(idx + 1)
            if (y > 0) visit(idx - w)
            if (y < h - 1) visit(idx + w)
        }
    }

    /** 从图像四边灌入"外部"，灌不到的洞就是气泡内部。 */
    private fun fillHoles(mask: ByteArray, w: Int, h: Int) {
        val outside = ByteArray(w * h)
        val stack = IntArray(w * h)
        var top = 0
        fun push(x: Int, y: Int) {
            val i = y * w + x
            if (outside[i].toInt() != 0 || mask[i].toInt() != 0) return
            outside[i] = 1
            stack[top++] = i
        }
        for (x in 0 until w) {
            push(x, 0)
            push(x, h - 1)
        }
        for (y in 0 until h) {
            push(0, y)
            push(w - 1, y)
        }
        while (top > 0) {
            val idx = stack[--top]
            val x = idx % w
            val y = idx / w
            if (x > 0) push(x - 1, y)
            if (x < w - 1) push(x + 1, y)
            if (y > 0) push(x, y - 1)
            if (y < h - 1) push(x, y + 1)
        }
        for (i in mask.indices) {
            if (mask[i].toInt() == 0 && outside[i].toInt() == 0) mask[i] = 1
        }
    }

    private fun keepLargestComponent(mask: ByteArray, w: Int, h: Int): ByteArray? {
        val labels = IntArray(w * h) { -1 }
        val stack = IntArray(w * h)
        var bestLabel = -1
        var bestSize = 0
        var label = 0
        for (start in mask.indices) {
            if (mask[start].toInt() == 0 || labels[start] >= 0) continue
            var size = 0
            var top = 0

            // 局部函数必须在调用前声明（Kotlin 不做前向引用）
            fun visit(n: Int) {
                if (mask[n].toInt() == 0 || labels[n] >= 0) return
                labels[n] = label
                stack[top++] = n
            }

            stack[top++] = start
            labels[start] = label
            while (top > 0) {
                val idx = stack[--top]
                size++
                val x = idx % w
                val y = idx / w
                if (x > 0) visit(idx - 1)
                if (x < w - 1) visit(idx + 1)
                if (y > 0) visit(idx - w)
                if (y < h - 1) visit(idx + w)
            }
            if (size > bestSize) {
                bestSize = size
                bestLabel = label
            }
            label++
        }
        if (bestLabel < 0) return null
        val out = ByteArray(w * h)
        for (i in mask.indices) if (labels[i] == bestLabel) out[i] = 1
        return out
    }

    private fun erode(mask: BubbleMask, times: Int): BubbleMask {
        if (times <= 0) return mask
        val w = mask.width
        val h = mask.height
        var src = mask.pixels
        repeat(times) {
            val dst = ByteArray(src.size)
            for (y in 1 until h - 1) {
                for (x in 1 until w - 1) {
                    val i = y * w + x
                    if (src[i].toInt() == 0) continue
                    if (src[i - 1].toInt() != 0 && src[i + 1].toInt() != 0 &&
                        src[i - w].toInt() != 0 && src[i + w].toInt() != 0
                    ) {
                        dst[i] = 1
                    }
                }
            }
            src = dst
        }
        return BubbleMask(mask.kind, w, h, src)
    }

    // ---------------- 回退形状 ----------------

    private fun fallbackMask(w: Int, h: Int, preferEllipse: Boolean): BubbleMask {
        val kind = if (preferEllipse) BubbleShapeKind.ELLIPSE else BubbleShapeKind.RECT
        val out = ByteArray(w * h)
        if (kind == BubbleShapeKind.ELLIPSE) {
            val cx = (w - 1) / 2.0
            val cy = (h - 1) / 2.0
            val rx = maxOf(1.0, w / 2.0 - 1.0)
            val ry = maxOf(1.0, h / 2.0 - 1.0)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val dx = (x - cx) / rx
                    val dy = (y - cy) / ry
                    if (dx * dx + dy * dy <= 1.0) out[y * w + x] = 1
                }
            }
        } else {
            val inset = maxOf(1, (minOf(w, h) * FALLBACK_INSET_RATIO).toInt())
            val radius = maxOf(1f, minOf(w, h) * FALLBACK_INSET_RATIO)
            val l = inset.toFloat()
            val t = inset.toFloat()
            val r = (w - 1 - inset).toFloat()
            val b = (h - 1 - inset).toFloat()
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val fx = x.toFloat()
                    val fy = y.toFloat()
                    if (fx < l || fx > r || fy < t || fy > b) continue
                    // 四角裁圆
                    val cxc = if (fx < l + radius) l + radius else if (fx > r - radius) r - radius else fx
                    val cyc = if (fy < t + radius) t + radius else if (fy > b - radius) b - radius else fy
                    val dx = fx - cxc
                    val dy = fy - cyc
                    if (dx * dx + dy * dy <= radius * radius) out[y * w + x] = 1
                }
            }
        }
        return BubbleMask(kind, w, h, out)
    }
}
