package com.moe.starflow.manga.render.erase

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class BubbleBoundaryAnalyzerTest {
    @Test fun uniformWhiteBlackAndColorKeepBorderAndCoverThickText() {
        for ((bg, ink) in listOf(-1 to -16777216, -16777216 to -1, 0xffbeddf2.toInt() to -16777216)) {
            val f = BoundaryFixture(background = bg, ink = ink)
            f.bubble()
            f.box(91, 75, 101, 114, ink)
            f.box(115, 78, 128, 110, ink)
            val original = f.pixels.copyOf()
            val result = f.analyze().results.single()
            assertNotEquals(result.reason.toString(), BoundaryConfidence.LOW, result.confidence)
            val inside = result.interior!!
            fun at(x: Int, y: Int) = inside[(y - result.roi!!.top) * result.roi!!.width + x - result.roi!!.left].toInt()
            assertEquals(1, at(96, 95))
            assertEquals(0, at(35, 95))
            assertEquals(1, result.boundary!![(95 - result.roi!!.top) * result.roi!!.width + 35 - result.roi!!.left].toInt())
            assertArrayEquals(original, f.pixels)
            val expectedArea = (185 - 35 - 4) * (165 - 25 - 4)
            assertTrue(result.metrics.interiorArea.toDouble() / expectedArea >= .90)
            assertNotNull(result.boundary)
        }
    }
    @Test fun openBorderAndUniformPageAreRejected() {
        val f = BoundaryFixture(); f.pixels.fill(-1); f.bubble(); f.box(30, 78, 42, 110, -1)
        assertEquals(BoundaryConfidence.LOW, f.analyze().results.single().confidence)
        f.pixels.fill(-1)
        assertEquals(BoundaryReason.LEAKED_TO_ROI, f.analyze().results.single().reason)
        assertNull(f.analyze().results.single().interior)
    }
    @Test fun adjacentBubblesDoNotMergeAndCrossBubbleGroupIsRejected() {
        val f = BoundaryFixture(300, 190)
        f.bubble(15, 25, 140, 165); f.bubble(155, 25, 280, 165)
        val a = f.quad(55f, 65f, 100f, 120f); val b = f.quad(195f, 65f, 240f, 120f)
        assertNotEquals(BoundaryConfidence.LOW, f.analyze(f.group(members = listOf(a))).results.single().confidence)
        assertEquals(BoundaryConfidence.LOW, f.analyze(f.group(members = listOf(a, b))).results.single().confidence)
    }
    @Test fun gradientAndTextureHaveNoUsableMasks() {
        for (texture in listOf(false, true)) {
            val f = BoundaryFixture(); f.bubble()
            for (y in 28 until 162) for (x in 38 until 182) {
                val v = if (texture) { if ((x / 3 + y / 3) % 2 == 0) 255 else 100 } else 110 + (x - 38) * 140 / 144
                f.pixels[y * f.w + x] = (0xff000000.toInt() or (v shl 16) or (v shl 8) or v)
            }
            val r = f.analyze().results.single()
            assertEquals(r.reason.toString(), BoundaryConfidence.LOW, r.confidence)
            assertNull(r.interior); assertNull(r.boundary)
        }
    }
    @Test fun concaveClosedShapeAndOnePixelBorderAreSupported() {
        val f = BoundaryFixture(); f.bubble(border = 1)
        // Closed concavity outside the OCR support; no invented ellipse fallback.
        f.box(35, 25, 65, 50, f.ink); f.box(35, 25, 64, 49, 0xff888888.toInt())
        val r = f.analyze().results.single()
        assertNotEquals(r.reason.toString(), BoundaryConfidence.LOW, r.confidence)
    }
    @Test(expected = CancellationException::class) fun cancellationInterruptsPixelWork() {
        val f = BoundaryFixture(); f.bubble()
        var checks = 0
        f.analyze { if (++checks >= 5) throw CancellationException() }
    }
    @Test fun textCrossingBorderCannotBeAccepted() {
        val f = BoundaryFixture(); f.bubble()
        val r = f.analyze(f.group(members = listOf(f.quad(30f, 65f, 80f, 125f)))).results.single()
        assertEquals(BoundaryConfidence.LOW, r.confidence)
        assertNull(r.interior)
    }
}
