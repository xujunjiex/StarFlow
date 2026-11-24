package com.moe.starflow.manga.render.erase

import android.graphics.Rect
import com.moe.starflow.manga.types.OcrSourceGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CancellationException

@RunWith(RobolectricTestRunner::class)
class ErasePagePlannerTest {
    @Test fun localContourRepairCannotEscapeTheOriginalDet() {
        val f=BoundaryFixture();f.bubble()
        f.box(100,25,104,60,f.ink);f.box(101,0,103,58,0xff888888.toInt())
        f.box(92,75,128,115,f.ink)
        val entry=plan(f,regions(f,listOf(f.quad(85f,40f,135f,125f).points))).entries.single()
        assertTrue(entry.reason.toString(),entry.accepted)
        val roi=entry.roi!!
        for(mode in listOf(EraserFactory.MODE_SOLID,EraserFactory.MODE_MASK)) {
            val filled=ErasePagePlanner.fill(entry,mode)!!
            // Local line loss is accepted to remove attached text. The permitted repair
            // remains bounded to high-contrast pixels inside the original DET.
            for(y in 27 until 40)for(x in 99 until 105)assertEquals("No repair outside the source DET",
                f.pixels[y*f.w+x],filled[(y-roi.top)*roi.width+x-roi.left])
        }
    }

    @Test fun glyphAttachedToAStraightOutlineIsSeparatedWithoutErasingTheOutline() {
        val f=BoundaryFixture();f.bubble();f.box(92,75,128,115,f.ink)
        f.box(36,77,52,89,f.ink)
        val boxes=listOf(f.quad().points,f.quad(34f,68f,58f,100f).points)
        val entry=plan(f,regions(f,boxes,translated=1)).entries.single()
        assertTrue(entry.reason.toString(),entry.accepted)
        val roi=entry.roi!!
        for(mode in listOf(EraserFactory.MODE_SOLID,EraserFactory.MODE_MASK)) {
            val filled=ErasePagePlanner.fill(entry,mode)!!
            for(y in 77 until 89)for(x in 37 until 52)assertEquals("Attached interior glyph",f.background,
                filled[(y-roi.top)*roi.width+x-roi.left])
            for(y in 30 until 160)for(x in 35..36)assertEquals("Continuous original contour",f.ink,
                filled[(y-roi.top)*roi.width+x-roi.left])
        }
    }

    @Test fun acceptedBubbleErasesEnclosedFilteredAndUndetectedGlyphs() {
        val f=BoundaryFixture();f.bubble();f.box(92,75,128,115,f.ink)
        // The first extra glyph has a DET quad but no retained REC. The second has no DET.
        f.box(145,75,155,90,f.ink);f.box(145,100,155,115,f.ink)
        val boxes=listOf(f.quad().points,f.quad(140f,70f,160f,95f).points)
        val entry=plan(f,regions(f,boxes,translated=1)).entries.single()
        assertTrue(entry.reason.toString(),entry.accepted)
        val roi=entry.roi!!
        for(mode in listOf(EraserFactory.MODE_SOLID,EraserFactory.MODE_MASK)) {
            val filled=ErasePagePlanner.fill(entry,mode)!!
            for(y in listOf(80,105))assertEquals("Enclosed text must not survive a passed bubble",f.background,
                filled[(y-roi.top)*roi.width+150-roi.left])
            assertEquals("The real outline stays intact",f.ink,filled[(90-roi.top)*roi.width+35-roi.left])
        }
    }

    @Test fun invalidUnrelatedDetMemberCannotInvalidateEveryOtherBubble() {
        val f=BoundaryFixture();f.bubble();f.box(92,75,128,115,-16777216)
        val own=f.quad().points
        val far=floatArrayOf(1f,1f,4f,1f,4f,1f,1f,1f)
        val source=OcrSourceGeometry.fromBoxes(f.w,f.h,listOf(own,far))
        val r=regions(f).single().copy(originalGeometry=source.group(0,listOf(0)))
        assertTrue(plan(f,listOf(r)).entries.single().accepted)
        val overlapping=floatArrayOf(100f,85f,105f,85f,105f,85f,100f,85f)
        val bad=OcrSourceGeometry.fromBoxes(f.w,f.h,listOf(own,overlapping))
        assertFalse(plan(f,listOf(r.copy(originalGeometry=bad.group(0,listOf(0))))).entries.single().accepted)
    }

    @Test fun isolatedLowContrastCompressionPixelIsPreservedOutsideFineMaskButFlattenedInSolidMode() {
        val f=BoundaryFixture();f.bubble();f.box(92,75,128,115,-16777216)
        f.pixels[55*f.w+70]=0xffeeeeee.toInt()
        val entry=plan(f).entries.single()
        assertTrue(entry.reason.toString(),entry.accepted)
        val i=(55-entry.roi!!.top)*entry.roi.width+70-entry.roi.left
        assertEquals(0,entry.textMask!![i].toInt())
        assertEquals(1,entry.solidMask!![i].toInt())
        assertEquals(0xffeeeeee.toInt(),ErasePagePlanner.fill(entry,EraserFactory.MODE_MASK)!![i])
        assertEquals(-1,ErasePagePlanner.fill(entry,EraserFactory.MODE_SOLID)!![i])
    }
    private fun regions(f: BoundaryFixture, boxes: List<FloatArray> = listOf(f.quad().points), translated: Int = boxes.size): List<TranslatedBubble> {
        val source = OcrSourceGeometry.fromBoxes(f.w, f.h, boxes)
        return boxes.take(translated).mapIndexed { i, _ -> TranslatedBubble(Rect(), "original", "translation", -1,
            originalGeometry=source.group(i,listOf(i))) }
    }
    private fun plan(f: BoundaryFixture, regions: List<TranslatedBubble> = regions(f)) =
        ErasePagePlanner.plan(f.w,f.h,regions,f::read,allowUnframed=true)

    @Test fun fastModeFillsEntireSafeInteriorWhileFineModeOnlyFillsExpandedTextMask() {
        val f=BoundaryFixture(); f.bubble(); f.box(92,75,128,115,-16777216)
        f.pixels[45*f.w+50]=0xffeeeeee.toInt()
        val entry=plan(f).entries.single()
        assertTrue("${entry.reason}",entry.accepted)
        val quick=ErasePagePlanner.fill(entry,EraserFactory.MODE_SOLID)!!
        val fine=ErasePagePlanner.fill(entry,EraserFactory.MODE_MASK)!!
        val roi=entry.roi!!
        for (i in quick.indices) {
            if (entry.solidMask!![i].toInt()==0 || entry.protection!![i].toInt()!=0) {
                assertEquals(entry.sourcePixels!![i],quick[i])
            }
            if (entry.textMask!![i].toInt()==0 || entry.protection!![i].toInt()!=0) {
                assertEquals(entry.sourcePixels!![i],fine[i])
            }
        }
        val textCenter=(90-roi.top)*roi.width+100-roi.left
        val bgSpot=(45-roi.top)*roi.width+50-roi.left
        assertEquals(-1,quick[textCenter]); assertEquals(-1,fine[textCenter])
        assertEquals(-1,quick[bgSpot]); assertEquals(0xffeeeeee.toInt(),fine[bgSpot])
    }

    @Test fun filteredIndependentHalfInACertifiedBubbleIsAlsoErased() {
        val f=BoundaryFixture(); f.bubble(); f.box(80,70,95,110,-16777216); f.box(115,70,130,110,-16777216)
        val boxes=listOf(f.quad(75f,65f,100f,120f).points,f.quad(110f,65f,135f,120f).points)
        val entry=plan(f,regions(f,boxes,1)).entries.single()
        assertTrue(entry.reason.name,entry.accepted)
        val out=ErasePagePlanner.fill(entry,EraserFactory.MODE_SOLID)!!;val roi=entry.roi!!
        assertEquals(-1,out[(90-roi.top)*roi.width+85-roi.left])
        assertEquals(-1,out[(90-roi.top)*roi.width+120-roi.left])
    }

    @Test fun certifiedSiblingInkUsesTheSamePhysicalBubbleMask() {
        val f=BoundaryFixture(); f.bubble(); f.box(80,70,95,110,-16777216); f.box(115,70,130,110,-16777216)
        val boxes=listOf(f.quad(75f,65f,100f,120f).points,f.quad(110f,65f,135f,120f).points)
        val entries=plan(f,regions(f,boxes)).entries
        assertTrue(entries.all { it.accepted })
        val first=entries.first(); val i=(80-first.roi!!.top)*first.roi.width+120-first.roi.left
        assertEquals(1,first.textMask!![i].toInt())
        assertEquals(-1,ErasePagePlanner.fill(first,EraserFactory.MODE_MASK)!![i])
    }

    @Test fun productionReadsEachPlannedRoiOnlyOnce() {
        val f=BoundaryFixture(); f.bubble(); f.box(92,75,128,115,-16777216)
        var reads=0
        val result=ErasePagePlanner.plan(f.w,f.h,regions(f),{ reads++; f.read(it) })
        assertTrue(result.entries.single().accepted); assertEquals(1,reads)
    }

    @Test fun neutralUnframedTextNeedsFourCleanCollars() {
        val f=BoundaryFixture(); f.box(0,0,f.w,f.h,-1); f.box(92,75,128,115,-16777216)
        assertTrue(plan(f).entries.single().accepted)
        f.box(80,40,82,150,-16777216)
        assertFalse(plan(f).entries.single().accepted)
    }

    @Test fun openBubbleLeakDoesNotBecomeAnUnframedPermission() {
        val f=BoundaryFixture(); f.box(0,0,f.w,f.h,-1); f.bubble(); f.box(60,25,160,29,-1); f.box(92,75,128,115,-16777216)
        assertEquals(BoundaryReason.LEAKED_TO_ROI,f.analyze().results.single().reason)
        assertFalse(plan(f).entries.single().accepted)
    }

    @Test fun coloredAndGradientUnframedBackgroundsRefuse() {
        val f=BoundaryFixture(); f.box(0,0,f.w,f.h,0xffddaaaa.toInt()); f.box(92,75,128,115,-16777216)
        assertFalse(plan(f).entries.single().accepted)
        for (y in 0 until f.h) for (x in 0 until f.w) { val c=180+x/4; f.pixels[y*f.w+x]=(0xff000000.toInt() or (c shl 16) or (c shl 8) or c) }
        f.box(92,75,128,115,-16777216); assertFalse(plan(f).entries.single().accepted)
    }

    @Test fun supportedBlackWhiteAndNeutralGrayBackgroundsRemoveAntialiasedThickInk() {
        for((background,ink) in listOf(-1 to -16777216,-16777216 to -1,0xffaaaaaa.toInt() to -16777216)) {
            val f=BoundaryFixture(background=background,ink=ink); f.bubble()
            val edge=if(ink==-1) 0xffe0e0e0.toInt() else 0xff202020.toInt()
            f.box(91,74,129,116,edge); f.box(92,75,128,115,ink)
            val entry=plan(f).entries.single(); assertTrue("${entry.reason}",entry.accepted)
            for(mode in listOf(EraserFactory.MODE_SOLID,EraserFactory.MODE_MASK)) {
                val out=ErasePagePlanner.fill(entry,mode)!!; val roi=entry.roi!!
                for(y in 74 until 116) for(x in 91 until 129) assertEquals(background,out[(y-roi.top)*roi.width+x-roi.left])
            }
        }
    }

    @Test fun hardBoundaryFailuresCannotUseUnframedProofOrReadPixels() {
        val box=floatArrayOf(1f,1f,1999f,1f,1999f,1999f,1f,1999f)
        val geometry=OcrSourceGeometry.fromBoxes(2000,2000,listOf(box)).group(0,listOf(0))
        val region=TranslatedBubble(Rect(),"a","b",-1,originalGeometry=geometry)
        var reads=0
        val entry=ErasePagePlanner.plan(2000,2000,listOf(region),{ reads++; IntArray(it.area) { -1 } },allowUnframed=true).entries.single()
        assertFalse(entry.accepted); assertEquals(0,reads)
    }

    @Test fun uniformUnframedIsGatedOffUntilExplicitlyEnabled() {
        val f=BoundaryFixture(); f.box(0,0,f.w,f.h,-1); f.box(92,75,128,115,-16777216)
        assertFalse(ErasePagePlanner.plan(f.w,f.h,regions(f),f::read).entries.single().accepted)
    }

    @Test fun constrainedFineFillNeverSamplesProtectedInk() {
        val roi=BoundaryRoi(0,0,5,3)
        val colors=IntArray(15) { -16777216 }; colors[6]=-1; colors[8]=-1
        val inside=ByteArray(15) { 1 }; val protection=ByteArray(15) { if(it in listOf(6,7,8)) 0 else 1 }
        val mask=ByteArray(15) { if(it==7) 1 else 0 }; val known=ByteArray(15) { if(it==6 || it==8) 1 else 0 }
        val entry=ErasePlanEntry(0,"frame",0,roi,EraseRefusal.ACCEPTED,interior=inside,protection=protection,textMask=mask,safeBackground=known,sourcePixels=colors,backgroundColor=-1)
        val out=ErasePagePlanner.fill(entry,EraserFactory.MODE_MASK)!!
        assertEquals(-1,out[7]); assertEquals(-16777216,out[2]); assertArrayEquals(IntArray(15) { if(it==6 || it==8) -1 else -16777216 },colors)
    }

    @Test fun acceptedBoundaryAndProvenInkDoNotNeedASecondConfidenceGate() {
        val f=BoundaryFixture(); f.bubble(); f.box(92,75,128,95,0xffeeeeee.toInt()); f.box(92,95,128,115,-16777216)
        val regions=regions(f)
        val group=BoundaryGroup(0,listOf(f.quad()),50f,"VERTICAL_RL",listOf(0))
        val page=BubbleBoundaryAnalyzer.analyzePage(f.w,f.h,listOf(group),f::read)
        val highMedium=ErasePagePlanner.planFromBoundary(f.w,f.h,regions,page,f::read).entries.single()
        assertTrue("${highMedium.reason}",highMedium.accepted); assertEquals(BoundaryConfidence.MEDIUM,highMedium.glyphConfidence)
        val mediumPage=page.copy(results=page.results.map { it.copy(confidence=BoundaryConfidence.MEDIUM) })
        val medium=ErasePagePlanner.planFromBoundary(f.w,f.h,regions,mediumPage,f::read).entries.single()
        assertTrue("Hard pixel evidence must authorize even two medium diagnostic scores: ${medium.reason}",medium.accepted)
        assertEquals(BoundaryConfidence.MEDIUM,medium.glyphConfidence)
        f.box(92,75,128,115,-16777216)
        val mediumHigh=ErasePagePlanner.planFromBoundary(f.w,f.h,regions,mediumPage,f::read).entries.single()
        assertTrue("${mediumHigh.reason}",mediumHigh.accepted); assertEquals(BoundaryConfidence.HIGH,mediumHigh.glyphConfidence)
        val rejected=page.copy(results=page.results.map { it.copy(confidence=BoundaryConfidence.LOW) })
        assertFalse("A rejected boundary still cannot authorize erasure",
            ErasePagePlanner.planFromBoundary(f.w,f.h,regions,rejected,f::read).entries.single().accepted)
    }

    @Test fun certifiedSmallGlyphHolesAreErasedWithOrWithoutDetRosterEntries() {
        for(inRoster in listOf(false,true)) {
            val f=BoundaryFixture();f.bubble();f.box(92,75,128,115,-16777216)
            f.box(145,45,155,58,-16777216)
            val boxes=listOf(f.quad().points)+if(inRoster)listOf(f.quad(140f,40f,160f,60f).points) else emptyList()
            val entry=plan(f,regions(f,boxes,translated=1)).entries.single()
            assertTrue("A different paragraph must not veto certified own ink: ${entry.reason}",entry.accepted)
            val roi=entry.roi!!
            for(mode in listOf(EraserFactory.MODE_SOLID,EraserFactory.MODE_MASK)) {
                val filled=ErasePagePlanner.fill(entry,mode)!!
                assertEquals(-1,filled[(90-roi.top)*roi.width+100-roi.left])
                assertEquals(-1,filled[(50-roi.top)*roi.width+150-roi.left])
            }
        }
    }

    @Test fun thickSupportedInkDoesNotFailAnArbitraryQuadOccupancyLimit() {
        val f=BoundaryFixture();f.bubble();f.box(89,69,131,121,-16777216)
        val entry=plan(f).entries.single()
        assertTrue("Supported thick text with a proven background must remain erasable: ${entry.reason}",entry.accepted)
        assertEquals(-1,ErasePagePlanner.fill(entry,EraserFactory.MODE_SOLID)!![
            (95-entry.roi!!.top)*entry.roi.width+110-entry.roi.left])
    }

    @Test fun acceptedInteriorDifferentiatesWholeInteriorSolidFromBoundedFineMask() {
        val f=BoundaryFixture();f.bubble()
        val accepted=f.analyze()
        assertEquals(BoundaryReason.ACCEPTED,accepted.results.single().reason)
        f.box(80,75,175,115,-16777216)
        val entry=ErasePagePlanner.planFromBoundary(f.w,f.h,regions(f),accepted,f::read).entries.single()
        assertTrue("Accepted interior plus exact DET geometry must produce a local mask: ${entry.reason}",entry.accepted)
        val roi=entry.roi!!
        val fine=ErasePagePlanner.fill(entry,EraserFactory.MODE_MASK)!!
        assertEquals(-1,fine[(90-roi.top)*roi.width+110-roi.left])
        assertEquals("Outside fine reach stays untouched in fine mode",-16777216,fine[(90-roi.top)*roi.width+170-roi.left])
        for(i in fine.indices)if(fine[i]!=entry.sourcePixels!![i]) {
            assertEquals(1,entry.textMask!![i].toInt())
            assertEquals(0,entry.protection!![i].toInt())
        }
        val quick=ErasePagePlanner.fill(entry,EraserFactory.MODE_SOLID)!!
        assertEquals(-1,quick[(90-roi.top)*roi.width+110-roi.left])
        assertEquals("Solid mode clears entire safe bubble interior",-1,quick[(90-roi.top)*roi.width+170-roi.left])
        assertEquals("Bubble outline stays protected",-16777216,quick[(90-roi.top)*roi.width+35-roi.left])
    }

    @Test fun untranslatedOverlappingDetectionDoesNotWithdrawRecognizedTextPermission() {
        val f=BoundaryFixture();f.bubble();f.box(92,75,128,115,-16777216)
        f.box(145,80,155,110,-16777216)
        val boxes=listOf(f.quad().points,f.quad(115f,65f,165f,125f).points)
        val entry=plan(f,regions(f,boxes,translated=1)).entries.single()
        assertTrue("An overlapping detector proposal cannot veto recognized text: ${entry.reason}",entry.accepted)
        val out=ErasePagePlanner.fill(entry,EraserFactory.MODE_MASK)!!;val roi=entry.roi!!
        assertEquals(-1,out[(90-roi.top)*roi.width+120-roi.left])
        assertEquals(-1,out[(90-roi.top)*roi.width+150-roi.left])
    }

    @Test(expected=CancellationException::class) fun fillCancellationLeavesInputUntouched() {
        val f=BoundaryFixture(); f.bubble(); f.box(92,75,128,115,-16777216)
        val entry=plan(f).entries.single(); val original=entry.sourcePixels!!.copyOf()
        try { ErasePagePlanner.fill(entry,EraserFactory.MODE_MASK) { throw CancellationException() } }
        finally { assertArrayEquals(original,entry.sourcePixels) }
    }

    @Test fun layoutCandidatesContainOnlyCertifiedInteriorWithoutProtection() {
        val f=BoundaryFixture(); f.bubble(); f.box(92,75,128,115,-16777216)
        val entry=plan(f).entries.single(); assertTrue(entry.accepted)
        assertTrue(entry.layoutCandidates.isNotEmpty()); assertTrue(entry.layoutCandidates.size<=8)
        for (b in entry.layoutCandidates) for (y in b.top until b.bottom) for (x in b.left until b.right) {
            val i=(y-entry.roi!!.top)*entry.roi.width+x-entry.roi.left
            assertEquals(1,entry.interior!![i].toInt()); assertEquals(0,entry.protection!![i].toInt())
        }
    }

    @Test fun lowParentDiagnosticChildCannotAuthorizeErasure() {
        val f=BoundaryFixture(); f.bubble(20,20,100,160); f.bubble(120,20,200,160)
        f.box(55,60,70,110,-16777216); f.box(150,60,165,110,-16777216)
        val source=OcrSourceGeometry.fromBoxes(f.w,f.h,listOf(f.quad(45f,50f,80f,120f).points,f.quad(140f,50f,175f,120f).points))
        val region=TranslatedBubble(Rect(),"a","b",-1,originalGeometry=source.group(0,listOf(0,1)))
        assertFalse(plan(f,listOf(region)).entries.single().accepted)
    }

    @Test fun precomputedBoundaryMustMatchExactOriginalMemberQuads() {
        val f=BoundaryFixture(); f.bubble(); f.box(92,75,128,115,-16777216)
        val page=f.analyze().let { p -> p.copy(results=p.results.map { it.copy(group=it.group.copy(members=listOf(f.quad(86f,65f,136f,125f)))) }) }
        val entry=ErasePagePlanner.planFromBoundary(f.w,f.h,regions(f),page,f::read).entries.single()
        assertEquals(EraseRefusal.INVALID_GEOMETRY,entry.reason)
    }

    @Test(expected=CancellationException::class) fun cancellationNeverReturnsPartialPlan() {
        val f=BoundaryFixture(); ErasePagePlanner.plan(f.w,f.h,regions(f),f::read,check={ throw CancellationException() })
    }

    @Test fun compressedOffWhiteAndColoredBubblesAcceptAndFillInBothModes() {
        // 1. 暖白纸底（R-B=21 > 旧阈值 8）+ 压缩块状噪点：纯算法路径经 ErasePagePlanner.bubbleBackground 必须通过并支持两种填充
        val offWhite=BoundaryFixture(background=0xfff7efe2.toInt()); offWhite.bubble()
        for(y in 27 until 163) for(x in 37 until 183) {
            val jitter=(((x/4)*7+(y/4)*11)%17)-8
            val r=(247+jitter).coerceIn(0,255); val g=(239+jitter).coerceIn(0,255); val b=(226+jitter).coerceIn(0,255)
            offWhite.pixels[y*offWhite.w+x]=0xff000000.toInt() or (r shl 16) or (g shl 8) or b
        }
        offWhite.box(92,75,128,115,0xff121212.toInt())
        val algoEntry=plan(offWhite).entries.single()
        assertEquals("${algoEntry.reason}/${algoEntry.boundaryReason}",EraseRefusal.ACCEPTED,algoEntry.reason)
        assertNotNull(ErasePagePlanner.fill(algoEntry,EraserFactory.MODE_SOLID))
        assertNotNull(ErasePagePlanner.fill(algoEntry,EraserFactory.MODE_MASK))

        // 2. 强颗粒扫描噪点（p95≈14）与彩色（黄底）气泡通过 BubblePop 模型掩膜进入 planFromBoundary：不得因噪声或非中性灰而被拒绝
        val w=200; val h=200
        val quad=floatArrayOf(68f,78f,132f,78f,132f,122f,68f,122f)
        val region=TranslatedBubble(Rect(68,78,132,122),"src","译",android.graphics.Color.WHITE,20f,
            originalGeometry=OcrSourceGeometry.fromBoxes(w,h,listOf(quad)).group(0,listOf(0)))
        for ((baseR, baseG, baseB) in listOf(Triple(245, 244, 240), Triple(252, 234, 126))) {
            val pixels=IntArray(w*h) { 0xff203040.toInt() }
            val mask=ByteArray(w*h)
            for(y in 30..170) for(x in 30..170) {
                val jitter=((x*5+y*11)%29)-14
                val r=(baseR+jitter).coerceIn(0,255); val g=(baseG+jitter).coerceIn(0,255); val b=(baseB+jitter).coerceIn(0,255)
                pixels[y*w+x]=0xff000000.toInt() or (r shl 16) or (g shl 8) or b
                mask[y*w+x]=1
            }
            for(y in 80..120) for(x in 70..130) pixels[y*w+x]=0xff101010.toInt()
            val boundary=BubblePopBoundaryAdapter.build(w,h,listOf(region),BubbleMaskPage(w,h,mask))
            val modelEntry=ErasePagePlanner.planFromBoundary(w,h,listOf(region),boundary,{ roi ->
                IntArray(roi.area).also { out -> for(yy in 0 until roi.height) System.arraycopy(pixels,(roi.top+yy)*w+roi.left,out,yy*roi.width,roi.width) }
            }).entries.single()
            assertEquals("base=($baseR,$baseG,$baseB) ${modelEntry.reason}",EraseRefusal.ACCEPTED,modelEntry.reason)
            assertNotNull(ErasePagePlanner.fill(modelEntry,EraserFactory.MODE_SOLID))
            assertNotNull(ErasePagePlanner.fill(modelEntry,EraserFactory.MODE_MASK))
        }
    }

    @Test fun gradientBubbleDistinguishesSolidFlatFillFromFineSmoothInterpolation() {
        val w = 220; val h = 180
        val pixels = IntArray(w * h) { 0xff222222.toInt() }
        val mask = ByteArray(w * h)
        for (y in 25 until 155) {
            for (x in 25 until 195) {
                val t = (x - 25f) / 169f
                val r = (180 + (255 - 180) * t).toInt()
                val g = (210 + (255 - 210) * t).toInt()
                pixels[y * w + x] = (0xff shl 24) or (r shl 16) or (g shl 8) or 255
                mask[y * w + x] = 1
            }
        }
        for (y in 70 until 110) {
            for (x in 85 until 135) {
                pixels[y * w + x] = 0xff101010.toInt()
            }
        }
        val quad = floatArrayOf(82f, 68f, 138f, 68f, 138f, 112f, 82f, 112f)
        val region = TranslatedBubble(
            Rect(82, 68, 138, 112), "src", "译", android.graphics.Color.WHITE, 20f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        )
        val boundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val entry = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundary, { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) System.arraycopy(pixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
            }
        }).entries.single()
        assertEquals("Gradient bubble must be accepted instead of TEXTURE_OR_GRADIENT", EraseRefusal.ACCEPTED, entry.reason)
        val roi = entry.roi!!
        val quick = ErasePagePlanner.fill(entry, EraserFactory.MODE_SOLID)!!
        val fine = ErasePagePlanner.fill(entry, EraserFactory.MODE_MASK)!!

        // 1. 快速模式整块平涂单一主色，左右相同
        val leftIdx = (90 - roi.top) * roi.width + (40 - roi.left)
        val rightIdx = (90 - roi.top) * roi.width + (180 - roi.left)
        assertEquals(entry.backgroundColor, quick[leftIdx])
        assertEquals(entry.backgroundColor, quick[rightIdx])

        // 2. 精细模式保留选区外渐变，且选区内文字清空并呈左暗右亮平滑渐变
        assertEquals(pixels[90 * w + 40], fine[leftIdx])
        assertEquals(pixels[90 * w + 180], fine[rightIdx])
        val clearedLeftRed = (fine[(90 - roi.top) * roi.width + (90 - roi.left)] ushr 16) and 255
        val clearedMidRed = (fine[(90 - roi.top) * roi.width + (110 - roi.left)] ushr 16) and 255
        val clearedRightRed = (fine[(90 - roi.top) * roi.width + (130 - roi.left)] ushr 16) and 255
        assertTrue("All text ink must be removed (got R=$clearedLeftRed,$clearedMidRed,$clearedRightRed)",
            clearedLeftRed > 180 && clearedMidRed > clearedLeftRed && clearedRightRed > clearedMidRed)
    }

    @Test fun edgeTouchingTextClearsCompletelyWhileRealDarkBorderRemainsProtected() {
        val w = 180; val h = 160
        val pixels = IntArray(w * h) { 0xff808080.toInt() }
        val mask = ByteArray(w * h)
        // 气泡黑框在 x=20..21，气泡白色内区从 x=22 开始；但模型 mask 重叠了最内侧黑框 x=21
        for (y in 20 until 140) {
            for (x in 20 until 160) {
                val isBorder = x < 22 || x >= 158 || y < 22 || y >= 138
                pixels[y * w + x] = if (isBorder) 0xff000000.toInt() else -1
                if (x in 21..158 && y in 21..138) mask[y * w + x] = 1
            }
        }
        // 文字紧贴白色内沿 x=22 处（仅在 x=22..38 绘制）
        for (y in 60 until 100) for (x in 22 until 38) pixels[y * w + x] = 0xff000000.toInt()
        val quad = floatArrayOf(22f, 58f, 45f, 58f, 45f, 102f, 22f, 102f)
        val region = TranslatedBubble(
            Rect(22, 58, 45, 102), "src", "译", android.graphics.Color.WHITE, 20f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        )
        val boundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val entry = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundary, { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) System.arraycopy(pixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
            }
        }).entries.single()
        assertEquals(EraseRefusal.ACCEPTED, entry.reason)
        val roi = entry.roi!!
        for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
            val out = ErasePagePlanner.fill(entry, mode)!!
            for (y in 60 until 100) {
                assertEquals("Real dark border at x=21 must remain intact", 0xff000000.toInt(),
                    out[(y - roi.top) * roi.width + (21 - roi.left)])
                assertEquals("Edge-touching text at x=22 must be completely cleared", -1,
                    out[(y - roi.top) * roi.width + (22 - roi.left)])
            }
        }
    }

    @Test fun antialiasedLightGrayHalosInsideExpandedTextZoneAreCompletelyCleared() {
        val f = BoundaryFixture(); f.bubble()
        // 外圈 3px 极浅灰抗锯齿（色差 13..23）+ 内圈黑字
        f.box(87, 72, 133, 118, 0xfff2f2f2.toInt())
        f.box(89, 74, 131, 116, 0xffe8e8e8.toInt())
        f.box(92, 77, 128, 113, 0xff000000.toInt())
        val quad = f.quad(85f, 65f, 135f, 125f).points
        val entry = plan(f, regions(f, listOf(quad))).entries.single()
        assertEquals("${entry.reason}/${entry.boundaryReason}", EraseRefusal.ACCEPTED, entry.reason)
        val roi = entry.roi!!
        for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
            val out = ErasePagePlanner.fill(entry, mode)!!
            for (y in 72 until 118) {
                for (x in 87 until 133) {
                    assertEquals("AA halo at ($x,$y) must be cleared in mode=$mode", -1,
                        out[(y - roi.top) * roi.width + (x - roi.left)])
                }
            }
        }
    }

    @Test fun bubblePopDentedMaskOverBoldTextAndMissedWord_clearsCompletelyInBothModes() {
        val w = 260; val h = 240
        val warmPaper = 0xfff6f4ee.toInt()
        val pixels = IntArray(w * h) { 0xff303030.toInt() }
        val mask = ByteArray(w * h)
        // 暖白气泡 (30..230, 30..200)
        for (y in 30..200) {
            for (x in 30..230) {
                val isBorder = x < 32 || x > 228 || y < 32 || y > 198
                pixels[y * w + x] = if (isBorder) 0xff101010.toInt() else warmPaper
                if (!isBorder) {
                    // 模拟顶部中央被贴边粗文字啃出非封闭凹陷缺口 (100..150, 32..60)
                    if (x in 100..150 && y in 32..60) continue
                    mask[y * w + x] = 1
                }
            }
        }
        // 顶部已识别粗体文字（部分落入模型掩膜凹陷区）
        for (y in 38..68) for (x in 85..170) pixels[y * w + x] = 0xff121212.toInt()
        // 泡内底部存在 OCR 漏检的粗体词（约 72x26，超过旧 2.5*fontSize 限制）
        for (y in 120..146) for (x in 85..157) pixels[y * w + x] = 0xff121212.toInt()

        val quad = floatArrayOf(82f, 36f, 172f, 36f, 172f, 70f, 82f, 70f)
        val region = TranslatedBubble(
            Rect(82, 36, 172, 70), "src", "译文", android.graphics.Color.WHITE, 34f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        )
        val boundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val entry = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundary, { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) System.arraycopy(pixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
            }
        }).entries.single()
        assertEquals("${entry.reason}/${entry.boundaryReason}", EraseRefusal.ACCEPTED, entry.reason)
        val roi = entry.roi!!
        for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
            val out = ErasePagePlanner.fill(entry, mode)!!
            // 1. 顶部模型凹陷区的粗文字 100% 清除
            for (y in 38..68) for (x in 85..170) {
                assertEquals("Top text at ($x,$y) must be cleared in mode=$mode", warmPaper,
                    out[(y - roi.top) * roi.width + (x - roi.left)])
            }
            // 2. 泡内漏检的粗体词（如 YOUR）也 100% 清除
            for (y in 120..146) for (x in 85..157) {
                assertEquals("Missed bold word at ($x,$y) must be cleared in mode=$mode", warmPaper,
                    out[(y - roi.top) * roi.width + (x - roi.left)])
            }
            // 3. 气泡顶部黑框线保持完整
            assertEquals("Top border must stay intact", 0xff101010.toInt(),
                out[(31 - roi.top) * roi.width + (125 - roi.left)])
        }
    }
}
