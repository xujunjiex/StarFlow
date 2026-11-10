package com.moe.starflow.manga.render.erase

import android.graphics.Bitmap

/**
 * 精细档：只替换笔画像素，颜色取**最近的周围底色**（多源 BFS，不是整块平涂）。
 *
 * 与快速档的区别只在填充粒度：快速整块一个色，精细让渐变、网点与淡彩留下来。
 *
 * 为什么用最近色填充而不是"非字像素做模糊"：笔画粗时（常见 20px+ 的标题字），
 * 模糊窗口里全是字，权重为 0 就填不进去；从已知底色做多源 BFS 则一次覆盖整块笔画，
 * 再做笔画内平滑，渐变气泡也不会被拉平。
 *
 * 字底分不开（极差 <32）、笔画占比异常由 [GlyphMasker] 判失败，这里直接返回 `false` ——
 * 调用方保持原渲染，**不会偷偷降级成快速档**。
 */
class OtsuMaskEraser : BubbleEraser {

    /** 最近一次结果摘要（诊断/测试用；生产路径不读）。 */
    internal var lastReason: String = ""
        private set

    override fun erase(
        target: Bitmap,
        request: EraseRequest,
        scale: Float,
        spaceW: Int,
        spaceH: Int
    ): Boolean {
        // 合并块 = 多个气泡框的并集，缝隙里夹着画面；逐像素擦会把缝隙也算成背景。
        // 按既定行为矩阵：精细档对合并块不擦，保持原渲染。
        if (request.merged) return false
        if (target.isRecycled) return false

        val container = EraseGeometry.containerOf(request, spaceW, spaceH) ?: return false
        val region = EraseGeometry.toPixelRegion(container, scale, target.width, target.height) ?: return false
        val w = region.width
        val h = region.height
        if (w.toLong() * h > EraseGeometry.MAX_ERASE_PIXELS) return false
        val n = w * h
        val pixels = IntArray(n)
        target.getPixels(pixels, 0, w, region.left, region.top, w, h)

        val glyphResult = GlyphMasker.detect(pixels, w, h, null)
        val glyph = glyphResult.mask ?: run { lastReason = "glyph:" + glyphResult.reason; return false }

        // 已知底色：非笔画（有形状时还要求形状内）；从这些像素向内扩散
        val known = ByteArray(n)
        for (i in 0 until n) {
            if (glyph[i].toInt() == 0) known[i] = 1
        }
        val filled = fillFromBackground(pixels, known, glyph, w, h)

        // 笔画掩膜羽化 → 逐像素 alpha（笔画边缘不至于出现硬边）
        val alpha = FloatArray(n) { if (glyph[it].toInt() != 0) 1f else 0f }
        blur(alpha, w, h, 1)

        var changed = 0
        for (i in 0 until n) {
            if (known[i].toInt() != 0) continue
            val a = alpha[i]
            if (a <= 0.02f) continue
            val fill = filled[i]
            val p = pixels[i]
            val r = blend(((p shr 16) and 0xFF).toFloat(), ((fill shr 16) and 0xFF).toFloat(), a)
            val g = blend(((p shr 8) and 0xFF).toFloat(), ((fill shr 8) and 0xFF).toFloat(), a)
            val b = blend((p and 0xFF).toFloat(), (fill and 0xFF).toFloat(), a)
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            changed++
        }
        val glyphCount = glyph.count { it.toInt() != 0 }
        if (changed == 0) { lastReason = "changed0"; return false }
        lastReason = "ok(changed=$changed,glyph=$glyphCount)"
        target.setPixels(pixels, 0, w, region.left, region.top, w, h)
        return true
    }

    private fun blend(original: Float, background: Float, alpha: Float): Int =
        (original + (background - original) * alpha).toInt().coerceIn(0, 255)

    /**
     * 从已知底色向笔画内部填充。
     *
     * 组合「多源 BFS（取最近已知像素的颜色）」+「笔画内 3x3 平滑」：
     * - BFS 是 O(n)，**任意粗细**的笔画都能一次填满；此前按圈扩散、64 轮封顶，
     *   超粗笔画（>128px）中心会填不到、留下原色；
     * - 平滑只改笔画像素，把左右两侧的低频差异抹平，避免中间出现一条硬缝。
     */
    private fun fillFromBackground(
        color: IntArray,
        known: ByteArray,
        glyph: ByteArray,
        w: Int,
        h: Int
    ): IntArray {
        val n = color.size
        val out = color.copyOf()
        val filled = known.copyOf()
        val queue = IntArray(n)
        var head = 0
        var tail = 0

        fun spread(j: Int, c: Int) {
            if (filled[j].toInt() != 0) return
            if (glyph[j].toInt() == 0) return
            out[j] = c
            filled[j] = 1
            queue[tail++] = j
        }

        for (i in 0 until n) if (known[i].toInt() != 0) queue[tail++] = i
        while (head < tail) {
            val i = queue[head++]
            val c = out[i]
            val x = i % w
            val y = i / w
            if (x > 0) spread(i - 1, c)
            if (x < w - 1) spread(i + 1, c)
            if (y > 0) spread(i - w, c)
            if (y < h - 1) spread(i + w, c)
        }

        repeat(2) {
            val src = out.copyOf()
            for (y in 1 until h - 1) {
                for (x in 1 until w - 1) {
                    val i = y * w + x
                    if (glyph[i].toInt() == 0) continue
                    var r = 0
                    var g = 0
                    var b = 0
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            val p = src[i + dy * w + dx]
                            r += (p shr 16) and 0xFF
                            g += (p shr 8) and 0xFF
                            b += p and 0xFF
                        }
                    }
                    out[i] = (0xFF shl 24) or ((r / 9) shl 16) or ((g / 9) shl 8) or (b / 9)
                }
            }
        }
        return out
    }

    /** 可分离盒式模糊（两次，近似高斯），就地修改。 */
    private fun blur(data: FloatArray, w: Int, h: Int, radius: Int) {
        if (radius <= 0) return
        val tmp = FloatArray(data.size)
        repeat(2) {
            for (y in 0 until h) {
                val row = y * w
                var acc = 0f
                for (x in -radius..radius) acc += data[row + x.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    tmp[row + x] = acc / (radius * 2 + 1)
                    val out = data[row + (x - radius).coerceIn(0, w - 1)]
                    val inn = data[row + (x + radius + 1).coerceIn(0, w - 1)]
                    acc += inn - out
                }
            }
            for (x in 0 until w) {
                var acc = 0f
                for (y in -radius..radius) acc += tmp[y.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    data[y * w + x] = acc / (radius * 2 + 1)
                    val out = tmp[(y - radius).coerceIn(0, h - 1) * w + x]
                    val inn = tmp[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                    acc += inn - out
                }
            }
        }
    }
}
