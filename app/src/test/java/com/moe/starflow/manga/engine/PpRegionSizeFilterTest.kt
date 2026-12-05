package com.moe.starflow.manga.engine

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class PpRegionSizeFilterTest {
    private val enabled = PpRegionSizeFilter.Config(enabled = true)

    private fun box(size: Double, width: Double = 1000.0, angle: Double = 0.0, scale: Double = 1.0): FloatArray {
        val points = listOf(0.0 to 0.0, width to 0.0, width to size, 0.0 to size)
        return points.flatMap { (x, y) ->
            listOf(((x * cos(angle) - y * sin(angle)) * scale).toFloat(),
                ((x * sin(angle) + y * cos(angle)) * scale).toFloat())
        }.toFloatArray()
    }

    @Test
    fun wholePageRejectsOnlyExtremeSizesAndRetainsOriginalIndices() {
        val boxes = listOf(8.0, 28.0, 29.0, 30.0, 30.0, 31.0, 32.0, 120.0).map { box(it) }
        val before = boxes.map { it.copyOf() }
        val result = PpRegionSizeFilter.evaluate(boxes, enabled)
        assertEquals((1..6).toList(), result.keptIndices)
        assertEquals(listOf(0, 7), result.discarded.map { it.index })
        assertEquals(listOf(PpRegionSizeFilter.Reason.TOO_SMALL, PpRegionSizeFilter.Reason.TOO_LARGE),
            result.discarded.map { it.reason })
        assertEquals(15.0, result.bounds!!.lower, 0.001)
        assertEquals(30.0 * kotlin.math.exp(5.0 * kotlin.math.ln(2.0) / 3.5), result.bounds!!.upper, 0.01)
        boxes.indices.forEach { assertArrayEquals(before[it], boxes[it], 0f) }
    }

    @Test
    fun emphaticDialogueOverTwoTimesMedianIsKeptAtDefaultWhileGiantSfxStillFiltered() {
        // 日漫页内含多段振假名拉低中位数至 ~27px 时，58px 左右的强调大号台词（如黑底独白「今日はよく眠れそうだ」）
        // 在默认配置下不应被误杀，而 120px 巨型拟声字仍被过滤。
        val sizes = listOf(
            14.0, 15.0, 16.0, 26.0, 27.0, 27.0, 28.0, 29.0, 30.0, 32.0,
            58.0, 60.0, 120.0
        )
        val result = PpRegionSizeFilter.evaluate(sizes.map { box(it) }, enabled)
        assertTrue("58px 大号台词应保留", 10 in result.keptIndices)
        assertTrue("60px 大号台词应保留", 11 in result.keptIndices)
        assertTrue("120px 巨型拟声字仍应过滤", result.discarded.any { it.index == 12 && it.reason == PpRegionSizeFilter.Reason.TOO_LARGE })
    }

    @Test
    fun defaultAndNonMangaCallsKeepEverything() {
        val boxes = listOf(box(1.0), box(30.0), floatArrayOf(Float.NaN))
        for (config in listOf(null, PpRegionSizeFilter.Config())) {
            val result = PpRegionSizeFilter.evaluate(boxes, config)
            assertEquals(boxes.indices.toList(), result.keptIndices)
            assertTrue(result.discarded.isEmpty())
            assertNull(result.bounds)
        }
    }

    @Test
    fun fewSamplesDoNotGuessWhichTextSizeIsWrong() {
        val result = PpRegionSizeFilter.evaluate(listOf(1.0, 30.0, 30.0, 600.0).map { box(it) }, enabled)
        assertEquals(listOf(0, 1, 2, 3), result.keptIndices)
        assertTrue(result.discarded.isEmpty())
        assertNull(result.bounds)
        assertTrue(PpRegionSizeFilter.evaluate(emptyList(), enabled).keptIndices.isEmpty())
    }

    @Test
    fun separateTolerancesWorkEvenWhenMadIsZero() {
        val boxes = listOf(15.0, 30.0, 30.0, 30.0, 30.0, 30.0, 60.0).map { box(it) }
        assertTrue(PpRegionSizeFilter.evaluate(boxes, enabled).discarded.isEmpty())
        val smallOnly = PpRegionSizeFilter.evaluate(boxes, enabled.copy(smallTolerance = 1.0, largeTolerance = 8.0))
        val largeOnly = PpRegionSizeFilter.evaluate(boxes, enabled.copy(smallTolerance = 8.0, largeTolerance = 1.0))
        assertEquals(listOf(0), smallOnly.discarded.map { it.index })
        assertEquals(listOf(6), largeOnly.discarded.map { it.index })
    }

    @Test
    fun uniformResizeRotationAndInputOrderDoNotChangeClassification() {
        val sizes = listOf(8.0, 28.0, 29.0, 30.0, 30.0, 31.0, 32.0, 120.0)
        val plain = PpRegionSizeFilter.evaluate(sizes.map { box(it) }, enabled)
        val transformed = PpRegionSizeFilter.evaluate(sizes.map { box(it, angle = 0.6, scale = 3.0) }, enabled)
        val reversed = PpRegionSizeFilter.evaluate(sizes.reversed().map { box(it) }, enabled)
        assertEquals(plain.keptIndices, transformed.keptIndices)
        assertEquals(plain.bounds!!.lower * 3, transformed.bounds!!.lower, 0.001)
        assertEquals(plain.keptIndices.map { sizes[it] }.sorted(), reversed.keptIndices.map { sizes.reversed()[it] }.sorted())
    }

    @Test
    fun longSentencesAndVerticalColumnsAreNotLargerText() {
        val boxes = listOf(60.0, 100.0, 300.0, 800.0, 2000.0, 4000.0).mapIndexed { i, width ->
            box(30.0, width, angle = if (i % 2 == 0) Math.PI / 2 else 0.0)
        }
        assertTrue(PpRegionSizeFilter.evaluate(boxes, enabled).discarded.isEmpty())
    }

    @Test
    fun legitimateMixedSizesExpandTheStatisticalRange() {
        val boxes = List(5) { box(30.0) } + List(5) { box(90.0) }
        assertTrue(PpRegionSizeFilter.evaluate(boxes, enabled).discarded.isEmpty())
    }

    @Test
    fun invalidGeometryIsExcludedFromStatisticsWithoutCorruptingOtherCandidates() {
        val boxes = List(5) { box(30.0) } + listOf(floatArrayOf(1f), box(0.0), box(30.0).apply { this[0] = Float.NaN })
        val result = PpRegionSizeFilter.evaluate(boxes, enabled)
        assertEquals((0..4).toList(), result.keptIndices)
        assertEquals(listOf(5, 6, 7), result.discarded.map { it.index })
        assertTrue(result.discarded.all { it.reason == PpRegionSizeFilter.Reason.INVALID_GEOMETRY })
        assertEquals(30.0, result.bounds!!.median, 0.001)
    }

    @Test
    fun extremeOversizeGuard_discardsGiantSfxOrFusedBlobWhileKeepingShoutingAndMixedPages() {
        // 典型整页（1080×1600）：普通对话 ~25px、黑底强调大字 58px（2.3×），巨型拟声字/误粘大块 115px（4.6×）
        val sizes = listOf(16.0, 24.0, 25.0, 25.0, 26.0, 28.0, 58.0, 115.0)
        val res = PpRegionSizeFilter.selectPage(
            boxes = sizes.map { box(it) },
            config = PpRegionSizeFilter.Config(enabled = false),
            tag = "Test",
            pageWidth = 1080,
            pageHeight = 1600,
        )
        assertTrue("58px 强调大字必须保留", 6 in res.keptIndices)
        assertTrue("16px 正常小字/振假名不被极端巨框守卫误删", 0 in res.keptIndices)
        assertEquals(listOf(7), res.discarded.map { it.index })
        assertEquals(PpRegionSizeFilter.Reason.EXTREME_OVERSIZE, res.discarded.single().reason)

        // 混合字号页（5×30 + 5×90）：不误杀
        val mixed = (List(5) { box(30.0) } + List(5) { box(90.0) })
        assertTrue(PpRegionSizeFilter.evaluateExtremeOversize(mixed, 1080, 1600).discarded.isEmpty())

        // 少量框截图（< 5 框）：直接跳过不误杀
        val sparse = listOf(20.0, 20.0, 20.0, 150.0).map { box(it) }
        assertTrue(PpRegionSizeFilter.evaluateExtremeOversize(sparse, 1080, 1600).discarded.isEmpty())

        // 游戏模式（config == null）：完全不触发
        val gameRes = PpRegionSizeFilter.selectPage(sizes.map { box(it) }, config = null, tag = "Test", pageWidth = 1080, pageHeight = 1600)
        assertTrue(gameRes.discarded.isEmpty())
    }
}
