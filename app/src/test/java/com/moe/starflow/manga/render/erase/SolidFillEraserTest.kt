package com.moe.starflow.manga.render.erase

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 快速档（纯色）擦除的行为测试。
 *
 * 最重要的一条：**椭圆四角不能被涂** —— 四角在气泡外，属于画面。
 * 其次是"宁可不动，也不要糊画面"：没有气泡框且底色不是近白时返回 false。
 */
@RunWith(RobolectricTestRunner::class)
class SolidFillEraserTest {

    private val gray = Color.rgb(170, 170, 170)
    private val white = Color.WHITE
    private val black = Color.BLACK

    private fun bitmap(w: Int, h: Int, bg: Int, draw: (IntArray) -> Unit): Bitmap {
        val px = IntArray(w * h) { bg }
        draw(px)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            it.setPixels(px, 0, w, 0, 0, w, h)
        }
    }

    private fun IntArray.ellipse(w: Int, h: Int, l: Int, t: Int, r: Int, b: Int, color: Int) {
        val cx = (l + r) / 2.0
        val cy = (t + b) / 2.0
        val rx = (r - l) / 2.0
        val ry = (b - t) / 2.0
        for (y in t until b) {
            for (x in l until r) {
                val dx = (x - cx) / rx
                val dy = (y - cy) / ry
                if (dx * dx + dy * dy <= 1.0) this[y * w + x] = color
            }
        }
    }

    private fun IntArray.fill(w: Int, l: Int, t: Int, r: Int, b: Int, color: Int) {
        for (y in t until b) for (x in l until r) this[y * w + x] = color
    }

    @Test
    fun whiteEllipseWithText_isErased_butCornersOutsideBubbleStay() {
        val w = 200
        val h = 150
        val bmp = bitmap(w, h, gray) { px ->
            px.ellipse(w, h, 10, 10, 190, 140, white)
            px.fill(w, 60, 50, 140, 62, black)
            px.fill(w, 60, 70, 140, 82, black)
        }
        val before = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }

        val ok = SolidFillEraser().erase(
            bmp,
            EraseRequest(Rect(10, 10, 190, 140), listOf(Rect(10, 10, 190, 140)), false, 0f, -1f, -1f),
            1f, w, h
        )

        assertTrue(ok)
        // 四角在容器内、但在椭圆外 → 必须还是灰底
        assertColor(gray, bmp.getPixel(12, 12))
        assertColor(gray, bmp.getPixel(188, 12))
        // 笔画位置被底色覆盖
        assertTrue(Color.red(bmp.getPixel(100, 55)) > 200)
        // 气泡内部仍是白
        assertTrue("ok=$ok px=${Integer.toHexString(bmp.getPixel(100, 90))}", Color.red(bmp.getPixel(100, 90)) > 200)
        // 容器外的像素一个不动
        assertColor(before[0], bmp.getPixel(0, 0))
    }

    @Test
    fun artworkWithoutBalloon_isNotErased() {
        val w = 200
        val h = 150
        val bmp = bitmap(w, h, Color.rgb(40, 90, 160)) { px ->
            // 花纹底 + 文字，模拟压在画面上的旁白
            for (y in 0 until h) for (x in 0 until w) {
                if ((x / 10 + y / 10) % 2 == 0) px[y * w + x] = Color.rgb(200, 60, 40)
            }
            px.fill(w, 20, 40, 180, 90, black)
        }
        val before = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }

        val ok = SolidFillEraser().erase(
            bmp,
            EraseRequest(Rect(20, 40, 180, 90), emptyList(), false, 0f, -1f, -1f),
            1f, w, h
        )

        assertFalse(ok)
        val after = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        assertTrue(before.contentEquals(after))
    }

    @Test
    fun rotatedBubble_isStillErased() {
        val w = 200
        val h = 160
        val bmp = bitmap(w, h, gray) { px ->
            px.ellipse(w, h, 10, 10, 190, 150, white)
            // 45° 斜置的一条"原文"：两端都留在气泡内，否则笔画会连到画外、被当成背景
            for (y in 40 until 135) {
                for (x in 45 until 145) {
                    if (kotlin.math.abs((x - 55) - (y - 45)) <= 6) px[y * w + x] = black
                }
            }
        }

        val ok = SolidFillEraser().erase(
            bmp,
            EraseRequest(Rect(10, 10, 190, 150), listOf(Rect(10, 10, 190, 150)), false, 45f, 100f, 80f),
            1f, w, h
        )

        assertTrue(ok)
        // 斜线位置被底色覆盖，气泡外四角仍是灰底
        assertTrue("ok=$ok px=${Integer.toHexString(bmp.getPixel(100, 90))}", Color.red(bmp.getPixel(100, 90)) > 200)
        assertColor(gray, bmp.getPixel(14, 14))
    }

    @Test
    fun oversizedContainer_isRejected() {
        val w = 800
        val h = 800
        val bmp = bitmap(w, h, white) { }
        val before = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }

        // 800x800 = 64 万像素 > 60 万上限：不擦，保持原渲染
        val ok = SolidFillEraser().erase(
            bmp,
            EraseRequest(Rect(0, 0, w, h), listOf(Rect(0, 0, w, h)), false, 0f, -1f, -1f),
            1f, w, h
        )

        assertFalse(ok)
        val after = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        assertTrue(before.contentEquals(after))
    }

    @Test
    fun mergedBlock_fillsMemberUnion() {
        val w = 200
        val h = 80
        val bmp = bitmap(w, h, gray) { px ->
            px.ellipse(w, h, 10, 10, 90, 70, white)
            px.ellipse(w, h, 110, 10, 190, 70, white)
            px.fill(w, 20, 30, 80, 50, black)
            px.fill(w, 120, 30, 180, 50, black)
        }

        val ok = SolidFillEraser().erase(
            bmp,
            EraseRequest(
                Rect(10, 10, 190, 70),
                listOf(Rect(10, 10, 90, 70), Rect(110, 10, 190, 70)),
                merged = true, angle = 0f, centerX = -1f, centerY = -1f
            ),
            1f, w, h
        )

        assertTrue(ok)
        // 并集整块填：两气泡之间的缝隙也被填上（与今天的整块白一致）
        assertTrue(Color.red(bmp.getPixel(100, 40)) > 200)
        assertTrue(Color.red(bmp.getPixel(50, 40)) > 200)
    }

    @Test
    fun scaledRequest_mapsCoordinateSpaceToOutputPixels() {
        val w = 400
        val h = 300
        val bmp = bitmap(w, h, gray) { px -> px.ellipse(w, h, 200, 100, 400, 300, white) }

        val ok = SolidFillEraser().erase(
            bmp,
            EraseRequest(Rect(100, 50, 200, 150), emptyList(), false, 0f, -1f, -1f),
            scale = 2f, spaceW = 200, spaceH = 150
        )

        assertTrue(ok)
        assertTrue(Color.red(bmp.getPixel(300, 200)) > 200)
        assertColor(gray, bmp.getPixel(5, 5))
    }

    private fun assertColor(expected: Int, actual: Int) {
        val d = maxOf(
            kotlin.math.abs(Color.red(expected) - Color.red(actual)),
            kotlin.math.abs(Color.green(expected) - Color.green(actual)),
            kotlin.math.abs(Color.blue(expected) - Color.blue(actual))
        )
        assertTrue("颜色偏差过大: expected=$expected actual=$actual", d <= 2)
    }
}
