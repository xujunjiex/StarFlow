package com.moe.starflow.manga.render.erase

import kotlin.math.max
import kotlin.math.min

/**
 * 笔画掩膜：从「底色 + 文字」的像素里分出文字，供精细档逐像素替换。
 *
 * 与全局 Otsu 的区别：先做形态学背景估计（闭运算去暗字、开运算去亮字），再比局部背景。
 * 全局阈值在渐变/彩底上会把"暗的一半底色"整片判成字 —— 那正是竞品 `MaskGenerator`
 * 遇到低对比要回退整块矩形的原因；这里用局部判据把渐变场景救回来。
 *
 * 返回 `mask == null` 时 [reason] 说明失败原因，调用方据此**保持原渲染**，不擅自换档。
 */
internal object GlyphMasker {

    class Result(val mask: ByteArray?, val reason: String)

    /** 与局部背景的亮度差阈值：低于它视为噪声/纹理，不判为笔画。 */
    private const val LOCAL_DELTA = 24f

    /** 字底亮度极差下限：低于它判"分不开"（与竞品 `OtsuMask.isLowContrast` 同为 32）。 */
    private const val MIN_CONTRAST = 32f

    /** 相邻像素亮度差超过它算"边缘"。 */
    private const val EDGE_STEP = 40f

    /** 边缘像素占比上限：超过说明背景本身太花，判失败。 */
    private const val MAX_EDGE_RATIO = 0.08f

    private const val MIN_GLYPH_RATIO = 0.005f
    private const val MAX_GLYPH_RATIO = 0.6f

    /**
     * @param inside 可选的形状掩膜（1=气泡内）；非空时只在其中判字
     */
    fun detect(pixels: IntArray, w: Int, h: Int, inside: ByteArray?): Result {
        val n = w * h
        if (pixels.size < n) return Result(null, "bad-size")

        val lum = FloatArray(n) { luminance(pixels[it]).toFloat() }
        var minL = 255f
        var maxL = 0f
        var analyzed = 0
        for (i in 0 until n) {
            if (inside != null && inside[i].toInt() == 0) continue
            analyzed++
            if (lum[i] < minL) minL = lum[i]
            if (lum[i] > maxL) maxL = lum[i]
        }
        if (analyzed < 16) return Result(null, "too-few-pixels")
        if (maxL - minL < MIN_CONTRAST) return Result(null, "low-contrast(${maxL - minL})")

        // 高纹理背景（网点、花纹、照片）里"局部突变"到处都是，扩散会把画面糊成一片；
        // 这种场景判失败，保持原渲染，而不是硬擦一半。
        var edgePixels = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                // 用通道最大差而不是亮度差：蓝/红这类"亮度接近但颜色对立"的花纹也要算作边缘
                if (x < w - 1 && channelDiff(pixels[i], pixels[i + 1]) > EDGE_STEP) edgePixels++
                if (y < h - 1 && channelDiff(pixels[i], pixels[i + w]) > EDGE_STEP) edgePixels++
            }
        }
        if (edgePixels.toFloat() / n > MAX_EDGE_RATIO) {
            return Result(null, "busy-background(${edgePixels.toFloat() / n})")
        }

        val radius = max(4, min(w, h) / 10)
        // 暗字用局部最大值当背景、亮字用局部最小值；再套一层反向滤波会把笔画又填回去
        val bgDark = maxFilter(lum, w, h, radius)
        val bgLight = minFilter(lum, w, h, radius)

        var darkCount = 0
        var lightCount = 0
        for (i in 0 until n) {
            if (inside != null && inside[i].toInt() == 0) continue
            if (lum[i] < bgDark[i] - LOCAL_DELTA) darkCount++
            else if (lum[i] > bgLight[i] + LOCAL_DELTA) lightCount++
        }
        if (darkCount + lightCount < 16) return Result(null, "no-glyph(d=$darkCount,l=$lightCount)")

        // 少数派一侧视为笔画（文字通常占比小）；两侧接近说明不是"字压底"
        val glyphIsDark = darkCount <= lightCount
        val side = if (glyphIsDark) darkCount else lightCount
        val ratio = side.toFloat() / analyzed
        if (ratio < MIN_GLYPH_RATIO) return Result(null, "ratio-low($ratio)")
        if (ratio > MAX_GLYPH_RATIO) return Result(null, "ratio-high($ratio)")

        val glyph = ByteArray(n)
        for (i in 0 until n) {
            if (inside != null && inside[i].toInt() == 0) continue
            val isGlyph = if (glyphIsDark) {
                lum[i] < bgDark[i] - LOCAL_DELTA
            } else {
                lum[i] > bgLight[i] + LOCAL_DELTA
            }
            if (isGlyph) glyph[i] = 1
        }
        dilate(glyph, w, h, 2)
        // 粗笔画只有"边缘一圈"能被局部反差检出，内部是一个封闭洞；
        // 把不与容器边界连通的非笔画区域并入掩膜，粗字才能整块擦掉。
        fillEnclosed(glyph, w, h)
        return Result(glyph, "ok(ratio=$ratio,dark=$darkCount,light=$lightCount)")
    }

    /** 两色的通道最大差（0..255）。 */
    private fun channelDiff(a: Int, b: Int): Int {
        val dr = kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
        val dg = kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
        val db = kotlin.math.abs((a and 0xFF) - (b and 0xFF))
        return maxOf(dr, dg, db)
    }

    private fun luminance(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (77 * r + 150 * g + 29 * b) shr 8
    }

    /** 把不与边界连通的非笔画区域并入掩膜（填洞）。 */
    private fun fillEnclosed(mask: ByteArray, w: Int, h: Int) {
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
            val i = stack[--top]
            val x = i % w
            val y = i / w
            if (x > 0) push(x - 1, y)
            if (x < w - 1) push(x + 1, y)
            if (y > 0) push(x, y - 1)
            if (y < h - 1) push(x, y + 1)
        }
        for (i in mask.indices) {
            if (mask[i].toInt() == 0 && outside[i].toInt() == 0) mask[i] = 1
        }
    }

    /** 3×3 膨胀 [times] 次：盖住笔画抗锯齿边缘。 */
    private fun dilate(mask: ByteArray, w: Int, h: Int, times: Int) {
        repeat(times) {
            val src = mask.copyOf()
            for (y in 1 until h - 1) {
                for (x in 1 until w - 1) {
                    val i = y * w + x
                    if (src[i].toInt() != 0) continue
                    if (src[i - 1].toInt() != 0 || src[i + 1].toInt() != 0 ||
                        src[i - w].toInt() != 0 || src[i + w].toInt() != 0
                    ) {
                        mask[i] = 1
                    }
                }
            }
        }
    }

    /** 可分离最大值滤波（背景估计用），半径 [radius]。 */
    private fun maxFilter(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = src[row + x]
                for (k in max(0, x - radius)..min(w - 1, x + radius)) if (src[row + k] > m) m = src[row + k]
                tmp[row + x] = m
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) {
                var m = tmp[y * w + x]
                for (k in max(0, y - radius)..min(h - 1, y + radius)) if (tmp[k * w + x] > m) m = tmp[k * w + x]
                out[y * w + x] = m
            }
        }
        return out
    }

    /** 可分离最小值滤波，半径 [radius]。 */
    private fun minFilter(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = src[row + x]
                for (k in max(0, x - radius)..min(w - 1, x + radius)) if (src[row + k] < m) m = src[row + k]
                tmp[row + x] = m
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) {
                var m = tmp[y * w + x]
                for (k in max(0, y - radius)..min(h - 1, y + radius)) if (tmp[k * w + x] < m) m = tmp[k * w + x]
                out[y * w + x] = m
            }
        }
        return out
    }
}
