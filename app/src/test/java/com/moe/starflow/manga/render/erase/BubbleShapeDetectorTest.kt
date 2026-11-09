package com.moe.starflow.manga.render.erase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 形状推断的行为测试（纯 JVM）。
 *
 * 这里刻意不复现"整页漫画"，只构造能区分对错的几何：
 * - 椭圆气泡：外接矩形四角必须是背景（证明不会涂到画外）；
 * - 矩形气泡：内部必须连通（证明闭运算/填洞生效）；
 * - 浅色气泡：主色不能采成容器背景（曾经按四边采样，椭圆场景会把掩膜整个反掉）。
 */
class BubbleShapeDetectorTest {

    private val gray = argb(170, 170, 170)
    private val white = argb(255, 255, 255)
    private val black = argb(10, 10, 10)
    private val blue = argb(200, 220, 250)
    private val darkBlue = argb(25, 35, 70)
    private val warmGray = argb(210, 200, 190)

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun newCanvas(w: Int, h: Int, bg: Int) = IntArray(w * h) { bg }

    private fun IntArray.fillEllipse(w: Int, h: Int, color: Int) {
        val cx = (w - 1) / 2.0
        val cy = (h - 1) / 2.0
        val rx = w / 2.0 - 1
        val ry = h / 2.0 - 1
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dx = (x - cx) / rx
                val dy = (y - cy) / ry
                if (dx * dx + dy * dy <= 1.0) this[y * w + x] = color
            }
        }
    }

    private fun IntArray.fillRect(w: Int, l: Int, t: Int, r: Int, b: Int, color: Int) {
        for (y in t until b) {
            for (x in l until r) {
                this[y * w + x] = color
            }
        }
    }

    @Test
    fun whiteEllipseOnGray_contour_keepsCornersOutside_andFillsTextHoles() {
        val w = 240
        val h = 160
        val px = newCanvas(w, h, gray)
        px.fillEllipse(w, h, white)
        // 三行"文字"：笔画间的洞必须被填上，否则填充会留下黑色残影
        px.fillRect(w, 75, 62, 165, 74, black)
        px.fillRect(w, 75, 88, 165, 100, black)
        px.fillRect(w, 75, 114, 165, 126, black)

        val mask = BubbleShapeDetector.detect(px, w, h, preferEllipse = false)

        assertEquals(BubbleShapeKind.CONTOUR, mask.kind)
        assertEquals(w, mask.width)
        assertEquals(h, mask.height)
        assertFalse(mask.contains(0, 0))
        assertFalse(mask.contains(w - 1, 0))
        assertFalse(mask.contains(0, h - 1))
        assertFalse(mask.contains(w - 1, h - 1))
        assertTrue(mask.contains(w / 2, h / 2))
        // 笔画中心：洞被填 → 属于气泡内部
        assertTrue(mask.contains(120, 68))
        val ratio = mask.areaRatio()
        // 内切椭圆占外接矩形的 π/4 ≈ 0.785；四角不在掩膜内已单独断言
        assertTrue("椭圆面积占比异常: $ratio", ratio in 0.65f..0.80f)
    }

    @Test
    fun whiteBubbleWithThinFrame_contour_coversMostOfContainer() {
        val w = 200
        val h = 200
        val px = newCanvas(w, h, argb(100, 100, 100))
        px.fillRect(w, 12, 12, w - 12, h - 12, white)

        val mask = BubbleShapeDetector.detect(px, w, h, preferEllipse = true)

        assertEquals(BubbleShapeKind.CONTOUR, mask.kind)
        assertFalse(mask.contains(2, 2))
        assertTrue(mask.contains(w / 2, h / 2))
        assertTrue("面积占比异常: ${mask.areaRatio()}", mask.areaRatio() in 0.70f..0.85f)
    }

    @Test
    fun lightBlueBubble_contour_usesBubbleColorNotBackground() {
        val w = 240
        val h = 160
        val px = newCanvas(w, h, warmGray)
        px.fillEllipse(w, h, blue)
        px.fillRect(w, 80, 70, 160, 84, darkBlue)

        val mask = BubbleShapeDetector.detect(px, w, h, preferEllipse = false)

        assertEquals(BubbleShapeKind.CONTOUR, mask.kind)
        assertFalse(mask.contains(0, 0))
        assertTrue(mask.contains(120, 60))
        assertTrue(mask.contains(120, 77))
    }

    @Test
    fun uniformImage_isDegenerate_fallsBackToEllipseOrRect() {
        val w = 200
        val h = 160
        val px = newCanvas(w, h, white)

        val ellipse = BubbleShapeDetector.detect(px, w, h, preferEllipse = true)
        assertEquals(BubbleShapeKind.ELLIPSE, ellipse.kind)
        assertFalse(ellipse.contains(0, 0))
        assertTrue(ellipse.areaRatio() in 0.6f..0.85f)

        val rect = BubbleShapeDetector.detect(px, w, h, preferEllipse = false)
        assertEquals(BubbleShapeKind.RECT, rect.kind)
        assertFalse(rect.contains(0, 0))
        assertTrue(rect.areaRatio() in 0.6f..0.95f)
    }

    @Test
    fun oversizedInput_isDownsampled_butMaskSizeMatchesInput() {
        val w = 1000
        val h = 800
        val px = newCanvas(w, h, argb(100, 100, 100))
        px.fillRect(w, 20, 20, w - 20, h - 20, white)

        val mask = BubbleShapeDetector.detect(px, w, h, preferEllipse = false)

        assertEquals(w, mask.width)
        assertEquals(h, mask.height)
        assertTrue(mask.contains(w / 2, h / 2))
        assertFalse(mask.contains(2, 2))
        assertTrue("面积占比异常: ${mask.areaRatio()}", mask.areaRatio() in 0.85f..0.98f)
    }

    @Test
    fun lowContrastText_isWithinTolerance_andStillYieldsMask() {
        val w = 200
        val h = 160
        val px = newCanvas(w, h, argb(250, 250, 250))
        px.fillRect(w, 40, 60, 160, 76, argb(238, 238, 238))

        val mask = BubbleShapeDetector.detect(px, w, h, preferEllipse = false)

        // 低对比在这里不是失败条件：形状推断只关心"气泡在哪"，
        // 字底分不开由精细擦除器单独判定（见 OtsuMaskEraser）。
        assertTrue(mask.width > 0)
        assertFalse(mask.areaRatio() == 0f)
    }
}

