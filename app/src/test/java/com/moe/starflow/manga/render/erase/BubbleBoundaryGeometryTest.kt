package com.moe.starflow.manga.render.erase

import org.junit.Assert.*
import org.junit.Test

class BubbleBoundaryGeometryTest {
    @Test fun roiUsesOriginalQuadAndFloorCeil() {
        val f = BoundaryFixture()
        val g = f.group(members = listOf(f.quad(85.2f, 65.7f, 135.1f, 125.2f)), font = 5f)
        assertEquals(BoundaryRoi(45, 25, 176, 166), BoundaryGeometry.roi(g, f.w, f.h))
    }
    @Test fun invalidAndPageEdgeAreExplicitlyRejected() {
        val f = BoundaryFixture(); f.bubble(0, 25, 185, 165); f.box(0,25,2,165,-1)
        val edge = f.analyze().results.single()
        assertEquals(BoundaryConfidence.LOW, edge.confidence)
        val invalid = listOf(f.quad(1f, 2f, Float.NaN, 3f))
        assertNull(BoundaryGeometry.roi(f.group(members = invalid), f.w, f.h))
        assertNull(BoundaryGeometry.roi(f.group(members = listOf(f.quad(-2f, 2f, 10f, 15f))), f.w, f.h))
        assertNull(BoundaryGeometry.roi(f.group(members = listOf(f.quad(5f, 5f, 5f, 5f))), f.w, f.h))
    }
    @Test fun roiLimitDoesNotReadPixelsAndPageBudgetNeverSkipsAhead() {
        val f = BoundaryFixture(2000, 2000)
        var reads = 0
        val huge = f.group(members = listOf(f.quad(100f, 100f, 1800f, 1800f)))
        val r = BubbleBoundaryAnalyzer.analyzePage(f.w, f.h, listOf(huge), { reads++; f.read(it) })
        assertEquals(0, reads)
        assertEquals(BoundaryReason.ROI_TOO_LARGE, r.results.single().reason)
        val small = BoundaryFixture(); small.bubble()
        val groups = (0 until 200).map { small.group(id = it) }
        val page = BubbleBoundaryAnalyzer.analyzePage(small.w, small.h, groups, small::read)
        assertTrue(page.analyzedPixels <= 6_000_000)
        val first = page.results.indexOfFirst { it.reason == BoundaryReason.PAGE_BUDGET_EXCEEDED }
        assertTrue(first > 0)
        assertTrue(page.results.drop(first).all { it.reason == BoundaryReason.PAGE_BUDGET_EXCEEDED })
    }
}
