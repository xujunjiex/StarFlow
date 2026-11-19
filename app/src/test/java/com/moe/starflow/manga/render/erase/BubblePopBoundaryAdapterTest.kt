package com.moe.starflow.manga.render.erase

import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.manga.types.OcrSourceGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BubblePopBoundaryAdapterTest {

    private fun testRegion(
        w: Int = 180,
        h: Int = 180,
        rect: Rect = Rect(60, 60, 120, 120)
    ): TranslatedBubble {
        val quad = floatArrayOf(
            rect.left.toFloat(), rect.top.toFloat(),
            rect.right.toFloat(), rect.top.toFloat(),
            rect.right.toFloat(), rect.bottom.toFloat(),
            rect.left.toFloat(), rect.bottom.toFloat()
        )
        val geometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        return TranslatedBubble(
            rect = rect,
            originalText = "原文",
            translatedText = "译文",
            backgroundColor = Color.WHITE,
            fontSize = 20f,
            originalGeometry = geometry
        )
    }

    @Test
    fun maskCoveringText_isAccepted_andBuildsInteriorAndProtection() {
        val w = 180
        val h = 180
        val mask = ByteArray(w * h)
        for (y in 40..140) {
            for (x in 40..140) {
                mask[y * w + x] = 1
            }
        }
        val maskPage = BubbleMaskPage(w, h, mask)
        val page = BubblePopBoundaryAdapter.build(w, h, listOf(testRegion(w, h)), maskPage)
        val result = page.results.single()

        assertEquals(BoundaryReason.ACCEPTED, result.reason)
        assertEquals(BoundaryConfidence.HIGH, result.confidence)
        assertEquals(1.0f, result.metrics.textCoverage, 0.001f)
        val interior = result.interior!!
        val boundary = result.boundary!!
        val roi = result.roi!!
        // 气泡边缘 1px 处于 protection 带内，而中心点在 interior 内且不在 protection 带内
        val edgeIdx = (40 - roi.top) * roi.width + (70 - roi.left)
        val centerIdx = (90 - roi.top) * roi.width + (90 - roi.left)
        assertEquals(1, interior[edgeIdx].toInt())
        assertEquals(1, boundary[edgeIdx].toInt())
        assertEquals(1, interior[centerIdx].toInt())
        assertEquals(0, boundary[centerIdx].toInt())
    }

    @Test
    fun emptyMask_isRejectedWithNoBackground() {
        val w = 180
        val h = 180
        val maskPage = BubbleMaskPage(w, h, ByteArray(w * h))
        assertFalse(maskPage.hasMask)
        val page = BubblePopBoundaryAdapter.build(w, h, listOf(testRegion(w, h)), maskPage)
        val result = page.results.single()

        assertEquals(BoundaryReason.NO_BACKGROUND, result.reason)
        assertEquals(BoundaryConfidence.LOW, result.confidence)
    }

    @Test
    fun shiftedMaskWithLowTextCoverage_isRejectedWithInsufficientTextCoverage() {
        val w = 180
        val h = 180
        val mask = ByteArray(w * h)
        // 文字在 60..120，mask 仅覆盖 50..75（覆盖率 < 0.80）
        for (y in 50..75) {
            for (x in 50..75) {
                mask[y * w + x] = 1
            }
        }
        val maskPage = BubbleMaskPage(w, h, mask)
        val page = BubblePopBoundaryAdapter.build(w, h, listOf(testRegion(w, h)), maskPage)
        val result = page.results.single()

        assertEquals(BoundaryReason.INSUFFICIENT_TEXT_COVERAGE, result.reason)
        assertEquals(BoundaryConfidence.LOW, result.confidence)
        assertTrue(result.metrics.textCoverage < BubblePopBoundaryAdapter.MIN_TEXT_COVERAGE)
    }

    @Test
    fun crop_preservesCoordinatesAndAdaptsCroppedRegion() {
        val fullW = 300
        val fullH = 300
        val fullMask = ByteArray(fullW * fullH)
        // 在全图 (140..240, 140..240) 画一个气泡掩膜
        for (y in 140..240) {
            for (x in 140..240) {
                fullMask[y * fullW + x] = 1
            }
        }
        val fullPage = BubbleMaskPage(fullW, fullH, fullMask)
        // 裁剪子区域 (100, 100) - (280, 280)，宽高 180x180，气泡在子图中位于 (40..140, 40..140)
        val cropped = fullPage.crop(100, 100, 280, 280)
        assertEquals(180, cropped.width)
        assertEquals(180, cropped.height)
        assertTrue(cropped.hasMask)
        assertEquals(1, cropped.mask[40 * 180 + 40].toInt())
        assertEquals(0, cropped.mask[10 * 180 + 10].toInt())

        val page = BubblePopBoundaryAdapter.build(180, 180, listOf(testRegion(180, 180)), cropped)
        val result = page.results.single()
        assertEquals(BoundaryReason.ACCEPTED, result.reason)
        assertEquals(1.0f, result.metrics.textCoverage, 0.001f)
    }
}
