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

    @Test
    fun neighborBubbleInSameRoi_isIsolatedFromYellowCaptionBox() {
        val w = 260
        val h = 220
        val pixels = IntArray(w * h) { 0xff224466.toInt() }
        val mask = ByteArray(w * h)
        // 目标黄色旁白框 (20..120, 40..160)
        val yellowBg = 0xfffde97e.toInt()
        for (y in 40..160) {
            for (x in 20..120) {
                pixels[y * w + x] = yellowBg
                mask[y * w + x] = 1
            }
        }
        // 同一 ROI 内的相邻纯白对白泡 (140..240, 40..160) —— 不与黄色框连通
        for (y in 40..160) {
            for (x in 140..240) {
                pixels[y * w + x] = Color.WHITE
                mask[y * w + x] = 1
            }
        }
        // 在黄色框内绘制深色文字
        for (y in 80..120) {
            for (x in 50..90) {
                pixels[y * w + x] = 0xff101010.toInt()
            }
        }

        val region = testRegion(w, h, Rect(45, 75, 95, 125))
        val boundaryPage = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val boundaryResult = boundaryPage.results.single()
        assertEquals(BoundaryReason.ACCEPTED, boundaryResult.reason)
        val roi = boundaryResult.roi!!
        // 邻近白泡的像素 (x=180, y=100) 不得进入本组的 interior
        assertEquals(0, boundaryResult.interior!![(100 - roi.top) * roi.width + (180 - roi.left)].toInt())

        val plan = ErasePagePlanner.planFromBoundary(
            width = w,
            height = h,
            regions = listOf(region),
            page = boundaryPage,
            read = { r ->
                IntArray(r.area).also { out ->
                    for (yy in 0 until r.height) {
                        System.arraycopy(pixels, (r.top + yy) * w + r.left, out, yy * r.width, r.width)
                    }
                }
            }
        )
        val entry = plan.entries.single()
        assertEquals(EraseRefusal.ACCEPTED, entry.reason)
        assertEquals(yellowBg, entry.backgroundColor)
        assertNotNull(ErasePagePlanner.fill(entry, EraserFactory.MODE_SOLID))
        assertNotNull(ErasePagePlanner.fill(entry, EraserFactory.MODE_MASK))
    }

    @Test
    fun enclosedHoleInsideMaskFromThickText_isFilledIntoInterior() {
        val w = 180
        val h = 180
        val mask = ByteArray(w * h)
        for (y in 40..140) {
            for (x in 40..140) {
                mask[y * w + x] = 1
            }
        }
        // 模拟粗黑字中心在模型输出里留下封闭空洞
        for (y in 80..100) {
            for (x in 80..100) {
                mask[y * w + x] = 0
            }
        }
        val page = BubblePopBoundaryAdapter.build(w, h, listOf(testRegion(w, h)), BubbleMaskPage(w, h, mask))
        val result = page.results.single()
        assertEquals(BoundaryReason.ACCEPTED, result.reason)
        val roi = result.roi!!
        assertEquals(1, result.interior!![(90 - roi.top) * roi.width + (90 - roi.left)].toInt())
        assertEquals(0, result.boundary!![(90 - roi.top) * roi.width + (90 - roi.left)].toInt())
    }

    @Test
    fun cropAndBoundaryChannel_preserveModelBoundaryNearEdgeWhileIgnoringInteriorNoise() {
        val w = 220
        val h = 220
        val mask = ByteArray(w * h)
        val modelBoundary = ByteArray(w * h)
        for (y in 60..160) {
            for (x in 60..160) {
                mask[y * w + x] = 1
                // 气泡内沿 2px 处有模型 boundary 信号
                if (x in 60..61 || x in 159..160 || y in 60..61 || y in 159..160) {
                    modelBoundary[y * w + x] = 1
                }
            }
        }
        // 气泡正中心误报的 boundary 噪点不应进入 protection
        modelBoundary[110 * w + 110] = 1
        val full = BubbleMaskPage(w, h, mask, boundary = modelBoundary)
        val cropped = full.crop(20, 20, 200, 200)
        assertNotNull(cropped.boundary)
        val page = BubblePopBoundaryAdapter.build(180, 180, listOf(testRegion(180, 180)), cropped)
        val result = page.results.single()
        assertEquals(BoundaryReason.ACCEPTED, result.reason)
        val roi = result.roi!!
        val edgeInnerIdx = (90 - roi.top) * roi.width + (41 - roi.left)
        val centerIdx = (90 - roi.top) * roi.width + (90 - roi.left)
        val boundary = result.boundary!!
        assertEquals(1, boundary[edgeInnerIdx].toInt())
        assertEquals(0, boundary[centerIdx].toInt())
    }

    @Test
    fun concaveBayOverBoldTextAtBubbleEdge_isClosedAndFilledIntoInterior() {
        val w = 220
        val h = 200
        val mask = ByteArray(w * h)
        // 气泡在 (20..180, 30..160)，但在顶部中央文字区 (75..110, 30..62) 被模型啃出 35x32 非封闭凹陷缺口
        for (y in 30..160) {
            for (x in 20..180) {
                if (x in 75..110 && y in 30..62) continue
                mask[y * w + x] = 1
            }
        }
        val textRect = Rect(65, 36, 120, 76) // fontSize = 40 -> closeR = 28 -> 足以闭合 35px 宽凹陷
        val region = testRegion(w, h, textRect).copy(fontSize = 40f)
        val page = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val result = page.results.single()
        assertEquals(BoundaryReason.ACCEPTED, result.reason)
        val roi = result.roi!!
        // 原本顶部凹陷缺口中心 (92, 46) 必须被闭运算填实成 interior = 1
        assertEquals(1, result.interior!![(46 - roi.top) * roi.width + (92 - roi.left)].toInt())
    }

    @Test
    fun circularBubbleTouchingRoiEdges_closingNeverGrowsSquareEarsAndSkipsFakeRoiBorders() {
        val w = 600
        val h = 600
        val cx = 300
        val cy = 300
        val r = 200
        val mask = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy <= r * r) {
                    mask[y * w + x] = 1
                }
            }
        }
        // OcrSourceGeometry 从检测框短边推导 fontSize（16×80 竖排字行 → fontSize=16, pad=128 → roi=164..436）
        val region = testRegion(w, h, Rect(292, 260, 308, 340))
        val page = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val result = page.results.single()
        assertEquals(BoundaryReason.ACCEPTED, result.reason)
        val roi = result.roi!!
        assertTrue(roi.top > cy - r && roi.bottom < cy + r)
        assertTrue(roi.left > cx - r && roi.right < cx + r)

        val interior = result.interior!!
        val protection = result.boundary!!
        var croppedEdgeBubblePixels = 0
        for (ly in 0 until roi.height) {
            val py = roi.top + ly
            for (lx in 0 until roi.width) {
                val px = roi.left + lx
                val idx = ly * roi.width + lx
                if (mask[py * w + px].toInt() == 0) {
                    assertEquals(
                        "Circle exterior pixel ($px,$py) must never turn into a square closing ear",
                        0,
                        interior[idx].toInt(),
                    )
                }
                val onRoiEdge = lx == 0 || lx == roi.width - 1 || ly == 0 || ly == roi.height - 1
                if (onRoiEdge && interior[idx].toInt() != 0) {
                    val continuesOutside = (lx == 0 && mask[py * w + (px - 1)].toInt() != 0) ||
                        (lx == roi.width - 1 && mask[py * w + (px + 1)].toInt() != 0) ||
                        (ly == 0 && mask[(py - 1) * w + px].toInt() != 0) ||
                        (ly == roi.height - 1 && mask[(py + 1) * w + px].toInt() != 0)
                    if (continuesOutside) {
                        croppedEdgeBubblePixels++
                        assertEquals(
                            "ROI cut across continuous bubble at ($px,$py) must not produce fake border protection",
                            0,
                            protection[idx].toInt(),
                        )
                    }
                }
            }
        }
        assertTrue("Expected bubble to cross ROI edges", croppedEdgeBubblePixels > 0)
    }

    @Test
    fun externalGroupSlightlyClippingBubbleEdge_isRejectedWithInsufficientTextCoverage() {
        val w = 320
        val h = 320
        val mask = ByteArray(w * h)
        // 左侧气泡掩膜在 x=40..170, y=40..200
        for (y in 40..200) {
            for (x in 40..170) {
                mask[y * w + x] = 1
            }
        }
        // 模拟泡外文本分组（如截图中第 3 组）：第 1 行约 40% 擦进气泡右下角，第 2 行约 15% 擦进气泡边缘
        val line1 = floatArrayOf(140f, 172f, 215f, 172f, 215f, 192f, 140f, 192f) // x in 140..215 (width 75, in mask 140..170 -> ~41%)
        val line2 = floatArrayOf(158f, 194f, 238f, 194f, 238f, 214f, 158f, 214f) // x in 158..238, y in 194..214 -> tiny top-left corner in mask
        val geometry = OcrSourceGeometry.fromBoxes(w, h, listOf(line1, line2)).group(0, listOf(0, 1))
        val region = TranslatedBubble(
            rect = Rect(140, 172, 238, 214),
            originalText = "We're getting fewer customers too.",
            translatedText = "我们的客人也越来越少了。",
            backgroundColor = Color.WHITE,
            fontSize = 20f,
            originalGeometry = geometry,
        )

        val result = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask)).results.single()
        assertEquals(BoundaryReason.INSUFFICIENT_TEXT_COVERAGE, result.reason)
        assertEquals(BoundaryConfidence.LOW, result.confidence)
    }

    @Test
    fun multiLineGroupWithOneLineOutsideBubble_isRejectedByPerMemberCoverage() {
        val w = 260
        val h = 260
        val mask = ByteArray(w * h)
        // 气泡在 x=40..180, y=40..180
        for (y in 40..180) {
            for (x in 40..180) {
                mask[y * w + x] = 1
            }
        }
        // 3 行完全在气泡内，第 4 行只有 ~15% 擦进底部气泡边缘 → 整组平均 > 60%，但单行 < 40%
        val boxes = listOf(
            floatArrayOf(60f, 70f, 150f, 70f, 150f, 90f, 60f, 90f),
            floatArrayOf(60f, 95f, 150f, 95f, 150f, 115f, 60f, 115f),
            floatArrayOf(60f, 120f, 150f, 120f, 150f, 140f, 60f, 140f),
            floatArrayOf(165f, 175f, 245f, 175f, 245f, 195f, 165f, 195f),
        )
        val geometry = OcrSourceGeometry.fromBoxes(w, h, boxes).group(0, listOf(0, 1, 2, 3))
        val region = TranslatedBubble(
            rect = Rect(60, 70, 245, 195),
            originalText = "line1 line2 line3 outside",
            translatedText = "译文",
            backgroundColor = Color.WHITE,
            fontSize = 20f,
            originalGeometry = geometry,
        )

        val result = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask)).results.single()
        assertEquals(BoundaryReason.INSUFFICIENT_TEXT_COVERAGE, result.reason)
        assertEquals(BoundaryConfidence.LOW, result.confidence)
        assertTrue(result.metrics.textCoverage >= BubblePopBoundaryAdapter.MIN_TEXT_COVERAGE)
    }

    @Test
    fun tightBubbleWithCornersSlightlyOutside_stillAcceptedAboveBalancedThreshold() {
        val w = 220
        val h = 220
        val mask = ByteArray(w * h)
        for (y in 40..160) {
            for (x in 40..160) {
                mask[y * w + x] = 1
            }
        }
        // 文本区 x=40..176, y=80..104（约 88% 在气泡内，边角略探出）
        val region = testRegion(w, h, Rect(40, 80, 176, 104))
        val result = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask)).results.single()
        assertEquals(BoundaryReason.ACCEPTED, result.reason)
        assertEquals(BoundaryConfidence.HIGH, result.confidence)
    }
}
