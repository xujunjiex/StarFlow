package com.moe.starflow.manga.render.erase

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class BubbleBoundaryAnalyzerTest {
    @Test fun openPagePanelTouchingThreeSourceEdgesIsNotAClippedBubble() {
        val f=BoundaryFixture();f.pixels.fill(f.background)
        f.box(105,0,108,f.h,f.ink);f.box(35,75,55,115,f.ink);f.box(75,85,82,98,f.ink)
        val result=f.analyze(f.group(members=listOf(f.quad(25f,65f,65f,125f)))).results.single()
        assertEquals(BoundaryReason.LEAKED_TO_ROI,result.reason)
        assertNull(result.interior)
    }

    @Test fun bubbleClippedBySourcePageCanUseRealContourWithoutInventingAnRoiWall() {
        val f=BoundaryFixture();f.box(35,25,185,f.h,f.ink);f.box(37,27,183,f.h,f.background)
        f.box(92,75,128,115,f.ink)
        assertEquals("A source page crop is not an opening into artwork",BoundaryReason.ACCEPTED,
            f.analyze().results.single().reason)
        val large=BoundaryFixture(1000,1000);large.bubble(35,25,185,950);large.box(92,75,128,115,large.ink)
        assertEquals("An artificial search-window edge still cannot close a bubble",BoundaryReason.LEAKED_TO_ROI,
            large.analyze().results.single().reason)
    }

    @Test fun tightEllipseRecognitionWhitespaceMayCrossContourWhileAllGlyphsStayInside() {
        val f=BoundaryFixture(240,220)
        f.box(0,0,f.w,f.h,f.background)
        for(y in 15..205)for(x in 30..210) {
            val d=(x-120)*(x-120)/8100.0+(y-110)*(y-110)/9025.0
            if(d<=1.0)f.pixels[y*f.w+x]=if(d>.92)f.ink else f.background
        }
        for(y in 45..175 step 20)f.box(114,y,126,y+9,f.ink)
        val original=f.quad(44f,0f,196f,220f)
        val result=f.analyze(f.group(members=listOf(original),font=48f)).results.single()
        assertNotEquals("OCR whitespace is not text outside: ${result.reason}/${result.metrics}",BoundaryConfidence.LOW,result.confidence)
        assertTrue("Measured rectangle coverage must remain visible, not forged",result.metrics.textCoverage<.95f)
        assertArrayEquals(original.points,result.group.members.single().points,0f)
    }
    @Test fun lowRectangleCoverageCannotIgnoreDetachedInkJustOutsideTheOutline() {
        val f=BoundaryFixture(220,190)
        f.box(0,0,f.w,f.h,f.background)
        f.bubble(80,25,120,165,border=2)
        f.box(97,65,104,125,f.ink)
        f.box(76,80,78,90,f.ink)
        val result=f.analyze(f.group(members=listOf(f.quad(74f,50f,126f,150f)),font=52f)).results.single()
        assertEquals("Detached original ink is not the bubble's protected outline",BoundaryConfidence.LOW,result.confidence)
        assertNull(result.interior)
    }
    @Test fun antialiasedSinglePixelHalftoneStillCountsAsInternalTexture() {
        val f=BoundaryFixture()
        f.box(0,0,f.w,f.h,f.background); f.bubble()
        for (y in 35..155 step 5) for (x in 45..170 step 5) {
            f.box(x,y,x+1,y+1,f.ink)
            for ((dx,dy) in listOf(-1 to 0,1 to 0,0 to -1,0 to 1))
                f.box(x+dx,y+dy,x+dx+1,y+dy+1,0xffeaeaea.toInt())
        }
        val page=f.analyze()
        assertEquals(BoundaryConfidence.LOW,page.results.single().confidence)
        assertTrue(page.regions().isEmpty())
    }
    @Test fun antialiasedOutlineIsNotTheBackgroundOfANarrowUniformBubble() {
        val f=BoundaryFixture(background=0xfffcfcfc.toInt())
        f.box(0,0,f.w,f.h,f.background)
        f.bubble(90,25,130,165)
        f.box(92,27,128,163,0xffe7e7e7.toInt())
        f.box(93,28,127,162,f.background)
        f.box(105,65,115,120,f.ink)
        val result=f.analyze(f.group(members=listOf(f.quad(90f,40f,130f,150f)),font=40f)).results.single()
        assertNotEquals(result.reason.toString(),BoundaryConfidence.LOW,result.confidence)
        assertTrue(result.metrics.colorSpread <= 8f)
    }
    @Test fun recognitionMarginOverANarrowBubbleOutlineUsesTextScaleWithoutChangingOcrGeometry() {
        for (scale in listOf(1,2)) {
            val f = BoundaryFixture(220*scale,190*scale)
            f.box(0,0,f.w,f.h,f.background)
            f.bubble(100*scale,25*scale,130*scale,165*scale,border=2*scale)
            f.box(111*scale,65*scale,119*scale,115*scale,f.ink)
            val quad = f.quad(98f*scale,50f*scale,132f*scale,140f*scale)
            val before = quad.points.copyOf()
            val original = f.pixels.copyOf()
            val result = f.analyze(f.group(members=listOf(quad),font=34f*scale)).results.single()
            assertNotEquals("scale=$scale ${result.reason}",BoundaryConfidence.LOW,result.confidence)
            assertTrue(result.metrics.textCoverage >= .95f)
            assertArrayEquals(before,result.group.members.single().points,0f)
            assertArrayEquals(original,f.pixels)
            val roi=result.roi!!
            assertEquals(0,result.interior!![(95*scale-roi.top)*roi.width+100*scale-roi.left].toInt())
        }
    }
    @Test fun inkInTheIgnoredMarginOutsideTheProtectionBandStillRejects() {
        val f=BoundaryFixture(240,200)
        f.box(0,0,f.w,f.h,f.background)
        f.bubble(85,25,155,175)
        // A closed cutout removes a corner from the bubble. The OCR quad's center is
        // inside, but its outer corner contains real, detached ink outside the border.
        f.box(85,25,111,67,f.ink); f.box(85,25,109,65,f.background)
        f.box(99,56,102,59,f.ink)
        f.box(121,100,132,140,f.ink)
        val result=f.analyze(f.group(members=listOf(f.quad(96f,53f,144f,153f)),font=48f)).results.single()
        assertEquals(BoundaryConfidence.LOW,result.confidence)
        assertEquals(BoundaryReason.TEXT_OUTSIDE_BOUNDARY,result.reason)
        assertTrue(result.candidates.isEmpty())
    }
    @Test fun whiteOutsideTheOcrMarginDoesNotCompeteWithAContainedTextCore() {
        val f = BoundaryFixture()
        f.box(0,0,f.w,f.h,f.background)
        f.bubble(85,25,115,165)
        val result = f.analyze(f.group(members=listOf(f.quad(85f,50f,115f,140f)),font=32f)).results.single()
        assertNotEquals(result.reason.toString(),BoundaryConfidence.LOW,result.confidence)
        assertEquals(1f,result.metrics.textCoverage,0f)
        val roi = result.roi!!
        assertEquals(0,result.interior!![(95-roi.top)*roi.width+80-roi.left].toInt())
    }
    @Test fun sparseRegularHalftoneDotsAreNotMissedCharacters() {
        val f = BoundaryFixture(); f.bubble()
        for (y in 45 until 145 step 6) for (x in 50 until 170 step 6) f.box(x,y,x+2,y+2,f.ink)
        val page = f.analyze(f.group(font=25f))
        assertEquals(BoundaryConfidence.LOW,page.results.single().confidence)
        assertTrue(page.regions().isEmpty())
    }
    @Test fun manyClosedCandidatesStoreLocalMasksWithinThePageBudget() {
        val f = BoundaryFixture(440,440)
        val quads = buildList {
            for (y in 20 until 420 step 40) for (x in 20 until 420 step 40) {
                f.bubble(x,y,x+34,y+34); add(f.quad((x+9).toFloat(),(y+9).toFloat(),(x+25).toFloat(),(y+25).toFloat()))
            }
        }
        val page = f.analyze(f.group(members=quads,font=10f))
        assertEquals(100,page.regions().size)
        val storedBytes = page.regions().sumOf { it.interior!!.size.toLong()+it.boundary!!.size }
        assertTrue("Masks must stay local: $storedBytes",storedBytes <= page.analyzedPixels*2)
    }
    @Test fun raggedPanelContourAroundFreeLetteringIsRejected() {
        val f = BoundaryFixture(400,300); f.bubble(20,20,380,280)
        // A figure silhouette encloses the white frame background. Its deep notches are
        // real edges, but do not provide a usable smooth bubble interior.
        for (x in 25 until 375 step 20) f.box(x,20,x+9,110,f.ink)
        val page = f.analyze(f.group(members=listOf(f.quad(160f,145f,240f,220f)),font=25f))
        assertTrue(page.regions().isEmpty())
    }
    @Test fun mixedGroupRetainsIndependentClosedRegionsWithoutAuthorizingGroup() {
        val f = BoundaryFixture(300,190)
        f.bubble(15,25,140,165); f.bubble(155,25,280,165)
        val a = f.quad(55f,65f,100f,120f); val b = f.quad(195f,65f,240f,120f)
        val page = f.analyze(f.group(members=listOf(a,b)))
        assertEquals(BoundaryReason.MULTIPLE_CANDIDATES,page.results.single().reason)
        assertNull(page.results.single().interior)
        assertEquals(2,page.regions().size)
        assertTrue(page.regions().all { it.metrics.textCoverage >= .95f })
    }
    @Test fun duplicateOcrGroupsShareOneVisibleBoundary() {
        val f = BoundaryFixture(); f.bubble()
        val page = BubbleBoundaryAnalyzer.analyzePage(f.w,f.h,listOf(f.group(0),f.group(1)),f::read)
        assertEquals(1,page.regions().size)
        assertEquals(1,page.regions(1).size)
    }
    @Test fun frameAndCharacterSilhouetteDoNotQualifyAsAnOversizedTextEnclosure() {
        val f = BoundaryFixture(400,300); f.bubble(10,10,390,290)
        val r = f.analyze(f.group(members=listOf(f.quad(175f,100f,190f,180f)),font=35f))
        assertTrue(r.regions().isEmpty())
    }
    @Test fun missedColumnInkIsNotUsedToMeasureBackgroundStability() {
        val f = BoundaryFixture(); f.bubble()
        for (y in 55 until 140 step 18) {
            f.box(132,y,148,y+14,f.ink); f.box(112,y,127,y+14,f.ink)
        }
        val r = f.analyze(f.group(members=listOf(f.quad(80f,50f,100f,145f)),font=25f)).results.single()
        assertNotEquals(r.reason.toString(),BoundaryConfidence.LOW,r.confidence)
        assertEquals(0f,r.metrics.colorSpread,0f)
    }
    @Test fun tightFuriganaCounterUsesSurroundingBubbleInsteadOfGlyphInterior() {
        val f = BoundaryFixture(); f.bubble()
        f.box(115,70,125,100,f.ink); f.box(118,73,122,97,f.background)
        val r = f.analyze(f.group(members=listOf(f.quad(85f,65f,105f,125f),
            f.quad(115f,70f,125f,100f)))).results.single()
        assertNotEquals(r.reason.toString(),BoundaryConfidence.LOW,r.confidence)
        assertTrue(r.metrics.interiorArea > 19_000)
    }
    @Test fun smallOcrPaddingOverOutlineDoesNotRejectInkSafelyInside() {
        val f = BoundaryFixture(); f.bubble(); f.box(43,75,65,115,f.ink)
        val r = f.analyze(f.group(members=listOf(f.quad(34f,65f,74f,125f)))).results.single()
        assertNotEquals(r.reason.toString(),BoundaryConfidence.LOW,r.confidence)
        assertTrue(r.metrics.textCoverage >= .95f)
        assertEquals(0,r.interior!![(95-r.roi!!.top)*r.roi!!.width+35-r.roi!!.left].toInt())
    }
    @Test fun missedCompactCharactersNearRecognizedColumnDoNotBecomeTexture() {
        val f = BoundaryFixture(); f.bubble()
        f.box(92,70,100,120,f.ink)
        for (y in 70 until 120 step 18) f.box(135,y,144,y+12,f.ink)
        val r = f.analyze(f.group(members=listOf(f.quad(85f,65f,110f,125f)))).results.single()
        assertNotEquals(r.reason.toString(),BoundaryConfidence.LOW,r.confidence)
        assertTrue(r.metrics.interiorArea > 19_000)
    }
    @Test fun unsupportedLargePictureInBubbleStillRejects() {
        val f = BoundaryFixture(); f.bubble()
        f.box(125,50,170,140,f.ink)
        val r = f.analyze(f.group(members=listOf(f.quad(75f,65f,105f,125f)))).results.single()
        assertEquals(BoundaryConfidence.LOW,r.confidence)
        assertNull(r.interior)
    }
    @Test fun otherOcrMembersInsideSameClosedBubbleAreTextNotTexture() {
        val f = BoundaryFixture(400,300); f.bubble(70,60,330,240)
        val left = f.group(0,listOf(f.quad(140f,110f,170f,190f)),20f)
        val right = f.group(1,listOf(f.quad(230f,110f,260f,190f)),20f)
        f.box(145,115,165,185,f.ink); f.box(235,115,255,185,f.ink)
        val page = BubbleBoundaryAnalyzer.analyzePage(f.w,f.h,listOf(left,right),f::read)
        assertTrue(page.results.all { it.confidence != BoundaryConfidence.LOW })
    }
    @Test fun closedBubbleWithWideWhitespaceFitsThePlannedWindow() {
        val f = BoundaryFixture(400,300); f.bubble(70,60,330,240)
        val r = f.analyze(f.group(members=listOf(f.quad(175f,120f,225f,180f)),font=20f)).results.single()
        assertNotEquals(r.reason.toString(), BoundaryConfidence.LOW, r.confidence)
        assertEquals(1f,r.metrics.textCoverage,0f)
    }
    @Test fun smallEnclosedGlyphPocketCannotReplaceBubbleBackground() {
        val f = BoundaryFixture(); f.bubble()
        f.box(85, 65, 135, 80, f.ink)
        f.box(88, 68, 132, 77, f.background)
        val r = f.analyze().results.single()
        assertNotEquals(r.reason.toString(), BoundaryConfidence.LOW, r.confidence)
        assertTrue(r.metrics.textCoverage >= .95f)
    }
    @Test fun onePixelWhiteCorridorsBetweenThickGlyphsRemainConnected() {
        val f = BoundaryFixture(); f.bubble()
        for (y in 65 until 125 step 8) {
            f.box(85, y, 135, y + 7, f.ink)
        }
        val r = f.analyze().results.single()
        assertNotEquals(r.reason.toString(), BoundaryConfidence.LOW, r.confidence)
        assertTrue(r.metrics.textCoverage >= .95f)
    }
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
