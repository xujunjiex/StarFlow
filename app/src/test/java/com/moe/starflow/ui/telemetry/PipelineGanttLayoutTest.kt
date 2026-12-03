package com.moe.starflow.ui.telemetry

import com.moe.starflow.telemetry.PipelineModule
import com.moe.starflow.telemetry.PipelineTraceSnapshot
import com.moe.starflow.telemetry.TraceLane
import com.moe.starflow.telemetry.TraceSpan
import com.moe.starflow.telemetry.TraceSpanKind
import com.moe.starflow.telemetry.TraceStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineGanttLayoutTest {

    private val metrics = PipelineGanttLayout.Metrics(
        axisHeightPx = 40f,
        laneLabelWidthPx = 120f,
        subRowHeightPx = 36f,
        barHeightPx = 24f,
        lanePadVerticalPx = 6f,
        minBarWidthPx = 14f,
    )

    @Test
    fun overlappingSpansInSameLane_packIntoSeparateSubRowsAndStayClickable() {
        val snap = PipelineTraceSnapshot(
            module = PipelineModule.MANGA_READER,
            mode = "SPLIT_TWO",
            title = "P1",
            engineSummary = "PP-OCRv6",
            totalMs = 2000L,
            ttfpMs = 1100L,
            apiCalls = 2,
            status = TraceStatus.SUCCESS,
            createdAt = 1L,
            spans = listOf(
                TraceSpan(TraceLane.API, TraceSpanKind.API, "批1 API", 400L, 1400L),
                TraceSpan(TraceLane.API, TraceSpanKind.API, "批2 API", 700L, 1800L),
                TraceSpan(TraceLane.RENDER, TraceSpanKind.RENDER, "瞬间上屏", 1400L, 1400L), // 0ms instant span
            ),
        )
        val layout = PipelineGanttLayout.compute(snap, viewportWidthPx = 1000f, zoom = 1f, metrics = metrics)
        val apiBars = layout.bars.filter { it.span.lane == TraceLane.API }
        assertEquals(2, apiBars.size)
        assertEquals(0, apiBars[0].subRow)
        assertEquals(1, apiBars[1].subRow)
        assertTrue("Stacked sub-rows must not vertically overlap", apiBars[1].topPx >= apiBars[0].bottomPx)

        // 0ms instant span must still get minBarWidthPx so it is visible and tappable
        val instant = layout.bars.single { it.span.lane == TraceLane.RENDER }
        assertTrue(instant.widthPx >= metrics.minBarWidthPx)
        val hit = PipelineGanttLayout.hitTest(
            result = layout,
            touchX = metrics.laneLabelWidthPx + instant.leftPx + 4f,
            touchY = (instant.topPx + instant.bottomPx) / 2f,
            scrollX = 0f,
            scrollY = 0f,
            laneLabelWidthPx = metrics.laneLabelWidthPx,
        )
        assertNotNull(hit)
        assertEquals("瞬间上屏", hit!!.span.label)
    }

    @Test
    fun extremeZoomAndZeroDurationTrace_neverProduceNaNOrDivideByZero() {
        val emptySnap = PipelineTraceSnapshot(
            module = PipelineModule.TEXT_PAGE,
            mode = "OPENCC",
            title = "空耗时",
            engineSummary = "OpenCC",
            totalMs = 0L,
            ttfpMs = 0L,
            apiCalls = 0,
            status = TraceStatus.SUCCESS,
            createdAt = 1L,
            spans = listOf(TraceSpan(TraceLane.API, TraceSpanKind.API, "OpenCC", 0L, 0L)),
        )
        val z1 = PipelineGanttLayout.compute(emptySnap, viewportWidthPx = 920f, zoom = 1f, metrics = metrics)
        val z12 = PipelineGanttLayout.compute(emptySnap, viewportWidthPx = 920f, zoom = 12f, metrics = metrics)
        assertTrue(z1.maxTimeMs > 0L)
        assertTrue(z12.tickStepMs <= z1.tickStepMs)
        assertFalse(z12.bars.single().leftPx.isNaN())
        assertFalse(z12.bars.single().widthPx.isNaN())

        // Focal zoom anchor preserves point under fingers cleanly across 1x -> 12x
        val scrolled = PipelineGanttLayout.zoomScrollX(
            oldZoom = 1f,
            newZoom = 12f,
            oldScrollX = 0f,
            focalScreenX = 520f,
            laneLabelWidthPx = 120f,
            baseTrackWidthPx = 800f,
        )
        assertFalse(scrolled.isNaN())
        assertTrue(scrolled > 0f)
        assertEquals(400f * 12f - 400f, scrolled, 0.01f)
    }

    @Test
    fun visibleTickIndices_prevents1571sTailCollisionAndComputesBreakerX() {
        val snap = PipelineTraceSnapshot(
            module = PipelineModule.MANGA_READER,
            mode = "SPLIT_TWO",
            title = "P172",
            engineSummary = "PP-OCRv6",
            totalMs = 15_710L,
            ttfpMs = 10_094L,
            breakerMs = 12_500L,
            apiCalls = 2,
            status = TraceStatus.CIRCUIT_BROKEN,
            createdAt = 1L,
            spans = listOf(
                TraceSpan(TraceLane.LOCK, TraceSpanKind.LOCK, "OcrLock P172", 0L, 13_885L),
                TraceSpan(TraceLane.API, TraceSpanKind.ERROR, "HTTP 401", 10_100L, 12_500L),
            ),
        )
        val portraitMetrics = metrics.copy(laneLabelWidthPx = 48f)
        val layout = PipelineGanttLayout.compute(snap, viewportWidthPx = 360f, zoom = 1f, metrics = portraitMetrics)
        assertTrue("breakerX should be positive inside track", layout.breakerX > 0f && layout.breakerX < layout.trackWidthPx)

        val minGap = 40f
        val visible = PipelineGanttLayout.visibleTickIndices(
            ticksMs = layout.ticksMs,
            maxTimeMs = layout.maxTimeMs,
            trackWidthPx = layout.trackWidthPx,
            minLabelGapPx = minGap,
        )
        assertTrue("First tick (0s) must always be visible", 0 in visible)
        assertTrue("Last tick (maxTimeMs) must always be visible", layout.ticksMs.lastIndex in visible)

        val xs = visible.sorted().map { idx ->
            (layout.ticksMs[idx].toFloat() / layout.maxTimeMs.toFloat()) * layout.trackWidthPx
        }
        for (i in 1 until xs.size) {
            assertTrue(
                "Adjacent visible ticks must not collide (gap=${xs[i] - xs[i - 1]} < $minGap)",
                xs[i] - xs[i - 1] >= minGap - 0.01f,
            )
        }
    }
}
