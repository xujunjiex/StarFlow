package com.moe.starflow.manga.render.erase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 笔画掩膜判定的行为测试（纯 JVM）。
 *
 * 这里不测 Bitmap，只测"哪些像素算字"：失败时 [GlyphMasker.Result.reason] 会带出原因，
 * 便于区分"分不开"和"判错极性"。
 */
class GlyphMaskerTest {

    @Test fun slidingExtremaMatchClippedWindowsIncludingSinglePixelAxes() {
        val random=java.util.Random(41)
        for (w in listOf(1,2,9,20)) for (h in listOf(1,3,15)) for (radius in listOf(0,1,4,30)) {
            val input=FloatArray(w*h) { random.nextInt(256).toFloat() }
            for (maximum in listOf(false,true)) {
                val expected=FloatArray(input.size) { i ->
                    val x=i%w; val y=i/w
                    var value=if(maximum) Float.NEGATIVE_INFINITY else Float.POSITIVE_INFINITY
                    for(yy in maxOf(0,y-radius)..minOf(h-1,y+radius)) for(xx in maxOf(0,x-radius)..minOf(w-1,x+radius)) {
                        value=if(maximum) maxOf(value,input[yy*w+xx]) else minOf(value,input[yy*w+xx])
                    }
                    value
                }
                org.junit.Assert.assertArrayEquals(expected,GlyphMasker.extrema(input,w,h,radius,maximum),0f)
            }
        }
    }

    // 纯 JVM 测试里 android.graphics.Color 是桩（返回 0），必须自己拼 ARGB
    private fun argb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private val gray = argb(170, 170, 170)
    private val white = argb(255, 255, 255)
    private val black = argb(0, 0, 0)

    private fun canvas(w: Int, h: Int, bg: Int) = IntArray(w * h) { bg }

    private fun IntArray.fill(w: Int, l: Int, t: Int, r: Int, b: Int, color: Int) {
        for (y in t until b) for (x in l until r) this[y * w + x] = color
    }

    @Test
    fun whiteBubbleBlackBar_isDetectedAsGlyph() {
        val w = 200
        val h = 160
        val px = canvas(w, h, white)
        px.fill(w, 50, 70, 150, 90, black)

        val r = GlyphMasker.detect(px, w, h, null)

        assertNotNull("reason=${r.reason}", r.mask)
        assertEquals(1, r.mask!![80 * w + 100].toInt())
        assertEquals(0, r.mask!![30 * w + 100].toInt())
    }

    @Test
    fun gradientBubble_onlyBarIsGlyph() {
        val w = 220
        val h = 140
        // 整幅渐变：避免气泡外的灰底被局部最大值当成"更亮的背景"
        val px = canvas(w, h, gray)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val v = 100 + x * 150 / w
                px[y * w + x] = argb(v, v, v)
            }
        }
        px.fill(w, 30, 60, 190, 82, black)

        val r = GlyphMasker.detect(px, w, h, null)

        assertNotNull("reason=${r.reason}", r.mask)
        assertEquals("左侧暗底被误判成字", 0, r.mask!![30 * w + 20].toInt())
        assertEquals(1, r.mask!![70 * w + 100].toInt())
        assertEquals(0, r.mask!![100 * w + 205].toInt())
    }

    @Test
    fun lowContrast_returnsLowContrastReason() {
        val w = 160
        val h = 120
        val px = canvas(w, h, argb(250, 250, 250))
        px.fill(w, 40, 50, 120, 70, argb(240, 240, 240))

        val r = GlyphMasker.detect(px, w, h, null)

        assertNull(r.mask)
        assertTrue("reason=${r.reason}", r.reason.startsWith("low-contrast"))
    }

    @Test
    fun busyArtwork_isRejectedAsBusyBackground() {
        val w = 240
        val h = 120
        val px = canvas(w, h, gray)
        for (y in 0 until h) {
            for (x in 0 until w) {
                px[y * w + x] = if ((x / 12 + y / 12) % 2 == 0) {
                    argb(40, 120, 200)
                } else {
                    argb(220, 90, 60)
                }
            }
        }
        px.fill(w, 40, 50, 200, 70, black)

        val r = GlyphMasker.detect(px, w, h, null)

        assertNull(r.mask)
        assertTrue("reason=${r.reason}", r.reason.startsWith("busy-background"))
    }

    @Test
    fun denseText_isStillDetected_notMistakenForBusyBackground() {
        val w = 220
        val h = 220
        val px = canvas(w, h, white)
        // 8 行文字：边缘像素约 8%，如果阈值按 8% 卡会误杀真实漫画页
        for (line in 0 until 8) {
            px.fill(w, 30, 20 + line * 22, 190, 32 + line * 22, black)
        }

        val r = GlyphMasker.detect(px, w, h, null)

        assertNotNull("reason=${r.reason}", r.mask)
        assertEquals(1, r.mask!![26 * w + 100].toInt())
    }}
