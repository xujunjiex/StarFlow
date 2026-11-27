package com.moe.starflow.manga.render.erase

import org.junit.Assert.*
import org.junit.Test

class BubbleBoundaryGeometryTest {
    @Test fun ordinaryBubbleOnLargePageFitsTheBudgetBeforeReadingPixels() {
        val f = BoundaryFixture(1280,1816)
        f.bubble(600,250,850,650)
        val group = f.group(members=listOf(f.quad(660f,350f,735f,580f)),font=75f)
        val original = f.pixels.copyOf()
        var reads = 0
        val page = BubbleBoundaryAnalyzer.analyzePage(f.w,f.h,listOf(group), { roi ->
            reads++
            assertTrue(roi.longArea <= 600_000L)
            f.read(roi)
        })
        val result = page.results.single()
        assertEquals(1,reads)
        assertNotEquals(result.reason.toString(),BoundaryConfidence.LOW,result.confidence)
        assertTrue(result.metrics.textCoverage >= .95f)
        assertArrayEquals(original,f.pixels)
        val roi=result.roi!!
        assertEquals(1,result.interior!![(400-roi.top)*roi.width+700-roi.left].toInt())
        assertEquals(0,result.interior!![(400-roi.top)*roi.width+600-roi.left].toInt())
    }

    @Test fun boundedWindowDoesNotInventClosureWhenTheBubbleLiesOutsideIt() {
        val f = BoundaryFixture(1280,1816)
        f.pixels.fill(-1)
        val group=f.group(members=listOf(f.quad(560f,750f,640f,1050f)),font=80f)
        val result=f.analyze(group).results.single()
        assertEquals(BoundaryReason.LEAKED_TO_ROI,result.reason)
        assertNull(result.interior)
    }

    @Test fun earlyLargeSearchMarginsCannotStarveLaterOrdinaryBubbles() {
        val f=BoundaryFixture(1280,1816)
        val groups=buildList {
            for (row in 0 until 4) for (col in 0 until 3) {
                val x=100+col*380; val y=80+row*400
                f.bubble(x,y,x+250,y+300)
                add(f.group(id=size,members=listOf(f.quad(x+85f,y+70f,x+160f,y+230f)),font=75f))
            }
        }
        val page=BubbleBoundaryAnalyzer.analyzePage(f.w,f.h,groups,f::read)
        assertTrue(page.analyzedPixels <= 6_000_000L)
        assertEquals(12,page.results.count { it.confidence != BoundaryConfidence.LOW })
        assertEquals(12,page.regions().size)
    }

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
        // Even minimum search windows cannot fit this many groups in the page budget.
        val groups = (0 until 2000).map { small.group(id = it) }
        val page = BubbleBoundaryAnalyzer.analyzePage(small.w, small.h, groups, small::read)
        assertTrue(page.analyzedPixels <= 6_000_000)
        val first = page.results.indexOfFirst { it.reason == BoundaryReason.PAGE_BUDGET_EXCEEDED }
        assertTrue(first > 0)
        assertTrue(page.results.drop(first).all { it.reason == BoundaryReason.PAGE_BUDGET_EXCEEDED })
    }
}
