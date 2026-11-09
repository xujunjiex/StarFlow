package com.moe.starflow.manga.render.erase

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.min

/**
 * 精细档：只替换笔画像素，颜色由**周围底色向内扩散**得到（不是整块平涂）。
 *
 * 与快速档的区别只在填充粒度：快速整块一个色，精细让渐变、网点与淡彩留下来。
 *
 * 为什么用扩散而不是"非字像素做模糊"：笔画粗时（常见 20px+ 的标题字），
 * 模糊窗口里全是字，权重为 0 就填不进去；扩散从笔画边缘一圈圈向内推进，粗字也能补满，
 * 且填出来的是两侧底色的自然过渡（渐变气泡不会被拉平）。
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
        if (abs(request.angle) > 0.5f) return false
        // 合并块 = 多个气泡框的并集，缝隙里夹着画面；逐像素擦会把缝隙也算成背景。
        // 按既定行为矩阵：精细档对合并块不擦，保持原渲染。
        if (request.merged) return false
        if (target.isRecycled) return false

        val container = EraseGeometry.containerOf(request, spaceW, spaceH) ?: return false
        val region = EraseGeometry.toPixelRegion(container, scale, target.width, target.height) ?: return false
        val w = region.width
        val h = region.height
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
        val filled = diffuseFill(pixels, known, w, h)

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
     * 从已知底色向未知区域逐圈扩散（4 邻域平均）。
     *
     * 最大迭代 = 短边（最多 64），保证最粗的笔画也能补满。
     */
    private fun diffuseFill(color: IntArray, known: ByteArray, w: Int, h: Int): IntArray {
        val n = color.size
        var cur = color.copyOf()
        var curKnown = known.copyOf()
        var buf = IntArray(n)
        var bufKnown = ByteArray(n)
        val maxIter = min(w, h).coerceAtMost(64)
        repeat(maxIter) {
            var changed = 0
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = y * w + x
                    if (curKnown[i].toInt() != 0) {
                        buf[i] = cur[i]
                        bufKnown[i] = 1
                        continue
                    }
                    var r = 0
                    var g = 0
                    var b = 0
                    var c = 0
                    if (x > 0 && curKnown[i - 1].toInt() != 0) {
                        val p = cur[i - 1]; r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; c++
                    }
                    if (x < w - 1 && curKnown[i + 1].toInt() != 0) {
                        val p = cur[i + 1]; r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; c++
                    }
                    if (y > 0 && curKnown[i - w].toInt() != 0) {
                        val p = cur[i - w]; r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; c++
                    }
                    if (y < h - 1 && curKnown[i + w].toInt() != 0) {
                        val p = cur[i + w]; r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; c++
                    }
                    if (c > 0) {
                        buf[i] = (0xFF shl 24) or ((r / c) shl 16) or ((g / c) shl 8) or (b / c)
                        bufKnown[i] = 1
                        changed++
                    } else {
                        buf[i] = cur[i]
                        bufKnown[i] = 0
                    }
                }
            }
            // 交换缓冲而不是每轮 copyOf：否则每个气泡每轮都新分配两块数组（几十轮 = 数 MB 垃圾）
            val tmpColor = cur
            cur = buf
            buf = tmpColor
            val tmpKnown = curKnown
            curKnown = bufKnown
            bufKnown = tmpKnown
            if (changed == 0) return cur
        }
        return cur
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

