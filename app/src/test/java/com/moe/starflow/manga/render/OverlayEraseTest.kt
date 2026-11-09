package com.moe.starflow.manga.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.manga.render.erase.SolidFillEraser
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.TranslatedBubble
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 渲染层擦除接线测试。
 *
 * 锁两条：
 * 1. 不传擦除器（默认）→ 仍然是"半透明白块盖住"的旧行为；
 * 2. 传快速档擦除器 → 椭圆气泡四角保持原画（不铺白块、不涂气泡外），
 *    而气泡内的原文字被擦掉。
 *
 * ⚠️ Robolectric 的 Canvas 画不出字形，也不兑现 `canvas.scale`，所以：
 * 只断言**底色/白块**的像素，固定 `renderScale = 1`，不测文字。
 */
@RunWith(RobolectricTestRunner::class)
class OverlayEraseTest {

    private val gray = Color.rgb(170, 170, 170)
    private val white = Color.WHITE
    private val black = Color.BLACK

    private fun page(w: Int, h: Int): Bitmap {
        val px = IntArray(w * h) { gray }
        val cx = w / 2.0
        val cy = h / 2.0
        val rx = w / 2.0 - 10
        val ry = h / 2.0 - 10
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dx = (x - cx) / rx
                val dy = (y - cy) / ry
                if (dx * dx + dy * dy <= 1.0) px[y * w + x] = white
            }
        }
        // 一条"原文字"横杠
        for (y in h / 2 - 8 until h / 2 + 8) {
            for (x in 60 until w - 60) px[y * w + x] = black
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            it.setPixels(px, 0, w, 0, 0, w, h)
        }
    }

    private fun bubble(): TranslatedBubble = TranslatedBubble(
        rect = Rect(10, 10, 190, 150),
        originalText = "原文",
        translatedText = "T",
        backgroundColor = Color.TRANSPARENT,
        fontSize = 16f,
        direction = TextDirection.HORIZONTAL,
        balloonRect = Rect(10, 10, 190, 150)
    )

    @Test
    fun withoutEraser_keepsTranslucentBlock() {
        val out = OverlayRenderer.renderOverlay(
            original = page(200, 160),
            regions = listOf(bubble()),
            renderScale = 1f
        )
        // 矩形内、椭圆外的位置被半透明白块覆盖 → 不再等于原灰底
        val corner = out.getPixel(12, 12)
        assertTrue("框内角应被白块覆盖，实际=${Integer.toHexString(corner)}", Color.red(corner) > 180)
    }

    @Test
    fun solidEraser_removesTextInsideBubble_butKeepsCorners() {
        val out = OverlayRenderer.renderOverlay(
            original = page(200, 160),
            regions = listOf(bubble()),
            renderScale = 1f,
            eraser = SolidFillEraser()
        )
        // 矩形内、椭圆外：形状掩膜不含这里 → 保持原灰底（不铺块、不涂色）
        assertEquals(170, Color.red(out.getPixel(12, 12)))
        assertEquals(170, Color.red(out.getPixel(187, 147)))
        // 气泡内原文字横杠位置：被底色覆盖（不再是黑色）
        assertTrue("原文字未擦除", Color.red(out.getPixel(100, 80)) > 200)
    }
}

