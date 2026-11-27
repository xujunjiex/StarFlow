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
 * 精细档（掩膜）擦除的行为测试。
 *
 * 锁三条：
 * 1. 只替换笔画像素，非笔画像素（包括渐变两侧）不被抹平；
 * 2. 字底分不开（极差 <32）时返回 false，且位图一个像素都不改；
 * 3. 没有气泡框、文字压在画面上时仍然只擦字（这正是精细档相对快速档的价值）。
 */
@RunWith(RobolectricTestRunner::class)
class OtsuMaskEraserTest {

    private val gray = Color.rgb(170, 170, 170)
    private val white = Color.WHITE
    private val black = Color.BLACK

    private fun bitmap(w: Int, h: Int, draw: (IntArray) -> Unit): Bitmap {
        val px = IntArray(w * h) { gray }
        draw(px)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            it.setPixels(px, 0, w, 0, 0, w, h)
        }
    }

    private fun IntArray.fill(w: Int, l: Int, t: Int, r: Int, b: Int, color: Int) {
        for (y in t until b) for (x in l until r) this[y * w + x] = color
    }

    @Test
    fun whiteBubbleBlackText_removesGlyphs() {
        val w = 200
        val h = 160
        val bmp = bitmap(w, h) { px ->
            px.fill(w, 20, 20, 180, 140, white)
            px.fill(w, 50, 70, 150, 90, black)
        }

        val e = OtsuMaskEraser()
        val ok = e.erase(
            bmp,
            EraseRequest(Rect(20, 20, 180, 140), listOf(Rect(20, 20, 180, 140)), false, 0f, -1f, -1f),
            1f, w, h
        )

        assertTrue("ok=$ok ${e.lastReason}", ok)
        assertTrue("p80=${Color.red(bmp.getPixel(100, 80))} ${e.lastReason}", Color.red(bmp.getPixel(100, 80)) > 200)
        // 非笔画区域仍是白
        assertTrue("p30=${Color.red(bmp.getPixel(100, 30))}", Color.red(bmp.getPixel(100, 30)) > 200)
    }

    @Test
    fun gradientBubble_keepsGradientInsteadOfFlatFill() {
        val w = 220
        val h = 140
        val bmp = bitmap(w, h) { px ->
            for (y in 10 until 130) {
                for (x in 10 until 210) {
                    val v = 100 + (x - 10) * 150 / 200 // 左暗右亮的底色渐变
                    px[y * w + x] = Color.rgb(v, v, v)
                }
            }
            px.fill(w, 30, 60, 190, 82, black)
        }

        val e = OtsuMaskEraser()
        val ok = e.erase(
            bmp,
            EraseRequest(Rect(10, 10, 210, 130), listOf(Rect(10, 10, 210, 130)), false, 0f, -1f, -1f),
            1f, w, h
        )

        assertTrue("ok=$ok ${e.lastReason}", ok)
        val left = Color.red(bmp.getPixel(50, 70))
        val right = Color.red(bmp.getPixel(170, 70))
        // 字被擦掉（原黑位置变亮）
        assertTrue("左侧笔画未擦: $left ${e.lastReason}", left > 100)
        assertTrue("右侧笔画未擦: $right", right > 100)
        // 渐变仍在：右侧明显亮于左侧（若整块平涂，两端会相同）
        assertTrue("渐变被抹平: left=$left right=$right", right - left > 40)
    }

    @Test
    fun lowContrast_returnsFalse_andLeavesBitmapUntouched() {
        val w = 160
        val h = 120
        val bmp = bitmap(w, h) { px ->
            px.fill(w, 10, 10, 150, 110, Color.rgb(250, 250, 250))
            px.fill(w, 40, 50, 120, 70, Color.rgb(240, 240, 240))
        }
        val before = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }

        val e = OtsuMaskEraser()
        val ok = e.erase(
            bmp,
            EraseRequest(Rect(10, 10, 150, 110), listOf(Rect(10, 10, 150, 110)), false, 0f, -1f, -1f),
            1f, w, h
        )

        assertFalse(ok)
        val after = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        assertTrue(before.contentEquals(after))
    }

    @Test
    fun busyArtwork_isRejected_andBitmapUntouched() {
        val w = 240
        val h = 120
        val bmp = bitmap(w, h) { px ->
            for (y in 0 until h) {
                for (x in 0 until w) {
                    px[y * w + x] = if ((x / 12 + y / 12) % 2 == 0) {
                        Color.rgb(40, 120, 200)
                    } else {
                        Color.rgb(220, 90, 60)
                    }
                }
            }
            px.fill(w, 40, 50, 200, 70, black)
        }
        val before = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }

        val e = OtsuMaskEraser()
        val ok = e.erase(
            bmp,
            EraseRequest(Rect(40, 50, 200, 70), emptyList(), false, 0f, -1f, -1f),
            1f, w, h
        )

        // 背景本身是花纹/网点时判失败：宁可不动，也不把画面糊成一片
        assertFalse("ok=$ok ${e.lastReason}", ok)
        val after = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        assertTrue(before.contentEquals(after))
    }

    @Test
    fun thickStroke_isFullyFilled() {
        val w = 300
        val h = 220
        val bmp = bitmap(w, h) { px ->
            px.fill(w, 0, 0, w, h, white)
            px.fill(w, 70, 70, 230, 150, black)
        }

        val e = OtsuMaskEraser()
        val ok = e.erase(
            bmp,
            EraseRequest(Rect(0, 0, w, h), listOf(Rect(0, 0, w, h)), false, 0f, -1f, -1f),
            1f, w, h
        )

        assertTrue("ok=$ok ${e.lastReason}", ok)
        // 80px 粗的笔画中心也必须补满（旧实现按圈扩散会留黑）
        assertTrue("p=${Color.red(bmp.getPixel(150, 110))}", Color.red(bmp.getPixel(150, 110)) > 200)
    }

    @Test
    fun rotatedBubble_isStillErased() {
        val w = 200
        val h = 160
        val bmp = bitmap(w, h) { px ->
            px.fill(w, 0, 0, w, h, white)
            for (y in 20 until 140) {
                for (x in 20 until 180) {
                    if (kotlin.math.abs(x - y) <= 6) px[y * w + x] = black
                }
            }
        }

        val e = OtsuMaskEraser()
        val ok = e.erase(
            bmp,
            EraseRequest(Rect(0, 0, w, h), listOf(Rect(0, 0, w, h)), false, 45f, 100f, 80f),
            1f, w, h
        )

        assertTrue("ok=$ok ${e.lastReason}", ok)
        assertTrue(Color.red(bmp.getPixel(100, 100)) > 200)
    }
}
