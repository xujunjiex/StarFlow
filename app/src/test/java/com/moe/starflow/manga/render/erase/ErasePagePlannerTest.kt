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

    @Test fun fillWithMask_outwardFeatherKeepsCoreOpaqueAndBlendsOuterRing() {
        val innerPaper = 0xfff5eed8.toInt()
        val mildTone = 0xffe8e0c8.toInt() // 与内底差 13..16 (< bgTol)，不被误认作字迹的同时呈现明显羽化渐变
        val ringTone = 0xffdfd4b8.toInt() // 差异 ~32 (< STRONG_EDGE + 24)，用于柔边纯色外羽化测试
        val maskCfg = EraseEdgeConfig(expandPx = 0, featherPx = 5)
        val cfg = EraseEdgeConfig(expandPx = 0, featherPx = 4)
        val w = 200; val h = 200

        // 1. 精细模式：泡内文本邻侧存在温和渐变底色，仅向外扩展羽化，原黑字核保持 100% 实心填充
        val maskPixels = IntArray(w * h) { 0xff222222.toInt() }
        val fullBubbleMask = ByteArray(w * h)
        for (y in 30..160) for (x in 30..160) {
            maskPixels[y * w + x] = innerPaper
            fullBubbleMask[y * w + x] = 1
        }
        // 文字右侧间隔到 outerBaseX(=118) 后再分布阴影条，使核心边界为 innerPaper 并验证向外第 1..5px 渐变过渡
        for (y in 88..102) for (x in 119..150) maskPixels[y * w + x] = mildTone
        for (y in 80..110) for (x in 84..108) maskPixels[y * w + x] = 0xff101010.toInt()
        val mQuad = floatArrayOf(82f, 78f, 110f, 78f, 110f, 112f, 82f, 112f)
        val mRegion = TranslatedBubble(
            Rect(82, 78, 110, 112), "src", "译", android.graphics.Color.WHITE, 20f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(mQuad)).group(0, listOf(0))
        )
        val mBoundary = BubblePopBoundaryAdapter.build(w, h, listOf(mRegion), BubbleMaskPage(w, h, fullBubbleMask))
        val maskEntry = ErasePagePlanner.planFromBoundary(w, h, listOf(mRegion), mBoundary, { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) System.arraycopy(maskPixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
            }
        }).entries.single()
        assertEquals(EraseRefusal.ACCEPTED, maskEntry.reason)
        val mRoi = maskEntry.roi!!
        val maskBase = ErasePagePlanner.writeMask(maskEntry, EraserFactory.MODE_MASK)!!
        val maskNoFeather = ErasePagePlanner.fillWithMask(maskEntry, EraserFactory.MODE_MASK, EraseEdgeConfig(0, 0))!!
        val maskRes = ErasePagePlanner.fillWithMask(maskEntry, EraserFactory.MODE_MASK, maskCfg)!!
        for (y in 80 until 110) for (x in 84 until 108) {
            val idx = (y - mRoi.top) * mRoi.width + (x - mRoi.left)
            assertEquals(1, maskRes.writeMask[idx].toInt())
            val rgb = maskRes.pixels[idx]
            val lum = (((rgb ushr 16) and 255) + ((rgb ushr 8) and 255) + (rgb and 255)) / 3
            assertTrue("Original dark ink must not bleed back in MODE_MASK, lum=$lum", lum > 200)
        }
        var outerBaseX = 108
        while (outerBaseX < 130 && maskBase[(95 - mRoi.top) * mRoi.width + (outerBaseX - mRoi.left)].toInt() != 0) {
            outerBaseX++
        }
        assertTrue("Expected feather edge near x=109..122, got $outerBaseX", outerBaseX in 108..122)
        val mRow = (95 - mRoi.top) * mRoi.width
        assertEquals(0, maskNoFeather.writeMask[mRow + (outerBaseX - mRoi.left)].toInt())
        val mildRed = (mildTone ushr 16) and 255
        val md1 = (maskRes.pixels[mRow + (outerBaseX - mRoi.left)] ushr 16) and 255
        val md2 = (maskRes.pixels[mRow + (outerBaseX + 1 - mRoi.left)] ushr 16) and 255
        val md3 = (maskRes.pixels[mRow + (outerBaseX + 2 - mRoi.left)] ushr 16) and 255
        val md4 = (maskRes.pixels[mRow + (outerBaseX + 3 - mRoi.left)] ushr 16) and 255
        val md5 = (maskRes.pixels[mRow + (outerBaseX + 4 - mRoi.left)] ushr 16) and 255
        val mOut = (maskRes.pixels[mRow + (outerBaseX + 6 - mRoi.left)] ushr 16) and 255
        assertEquals(1, maskRes.writeMask[mRow + (outerBaseX - mRoi.left)].toInt())
        assertEquals(1, maskRes.writeMask[mRow + (outerBaseX + 4 - mRoi.left)].toInt())
        assertEquals(0, maskRes.writeMask[mRow + (outerBaseX + 6 - mRoi.left)].toInt())
        assertTrue("MODE_MASK feather must fade outward monotonically ($md1 >= $md2 >= $md3 >= $md4 >= $md5 > $mildRed)",
            md1 >= md2 && md2 >= md3 && md3 >= md4 && md4 >= md5 && md3 > mildRed)
        assertEquals(mildRed, mOut)

        // 2. 快速（纯色）模式：无黑框柔边气泡，核心保持 100% 纯色清除，仅向气泡外柔和羽化 1..4px
        val softPixels = IntArray(w * h) { ringTone }
        val softMask = ByteArray(w * h)
        for (y in 40..135) for (x in 40..135) {
            softPixels[y * w + x] = innerPaper
            softMask[y * w + x] = 1
        }
        for (y in 75..105) for (x in 75..105) softPixels[y * w + x] = 0xff101010.toInt()
        val quad = floatArrayOf(72f, 72f, 108f, 72f, 108f, 108f, 72f, 108f)
        val region = TranslatedBubble(
            Rect(72, 72, 108, 108), "src", "译", android.graphics.Color.WHITE, 20f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        )
        val boundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, softMask))
        val solidEntry = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundary, { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) System.arraycopy(softPixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
            }
        }).entries.single()
        assertEquals(EraseRefusal.ACCEPTED, solidEntry.reason)
        val sRoi = solidEntry.roi!!
        val solidBase = ErasePagePlanner.writeMask(solidEntry, EraserFactory.MODE_SOLID)!!
        val solidRes = ErasePagePlanner.fillWithMask(solidEntry, EraserFactory.MODE_SOLID, cfg)!!
        for (y in 75..105) for (x in 75..105) {
            assertEquals("Core ink must stay 100% solid in MODE_SOLID", innerPaper,
                solidRes.pixels[(y - sRoi.top) * sRoi.width + (x - sRoi.left)])
        }
        var sEdgeX = 106
        while (sEdgeX < sRoi.right - 6 && solidBase[(90 - sRoi.top) * sRoi.width + (sEdgeX - sRoi.left)].toInt() != 0) {
            sEdgeX++
        }
        assertTrue("Expected solid edge before ROI margin, got $sEdgeX (roi.right=${sRoi.right})", sEdgeX < sRoi.right - 5)
        val sRow = (90 - sRoi.top) * sRoi.width
        val sd1 = (solidRes.pixels[sRow + (sEdgeX - sRoi.left)] ushr 16) and 255
        val sd2 = (solidRes.pixels[sRow + (sEdgeX + 1 - sRoi.left)] ushr 16) and 255
        val sd4 = (solidRes.pixels[sRow + (sEdgeX + 3 - sRoi.left)] ushr 16) and 255
        val sOut = solidRes.pixels[sRow + (sEdgeX + 5 - sRoi.left)]
        assertEquals(1, solidRes.writeMask[sRow + (sEdgeX - sRoi.left)].toInt())
        assertEquals(0, solidRes.writeMask[sRow + (sEdgeX + 5 - sRoi.left)].toInt())
        assertTrue("MODE_SOLID outward feather must fade monotonically ($sd1 >= $sd2 >= $sd4)",
            sd1 >= sd2 && sd2 >= sd4 && sd1 > ((ringTone ushr 16) and 255))
        assertEquals(ringTone, sOut)
    }

    @Test fun fillWithMask_expandAndContractRespectProtectionAndThinStrokeFallback() {
        val f = BoundaryFixture()
        f.bubble()
        // A: 紧贴左侧黑框线的文字（用于测试 expand 不越过保护带）+ 右侧粗块（用于测试收缩）
        f.box(38, 72, 54, 88, f.ink)
        f.box(96, 72, 120, 96, f.ink)
        val boxes = listOf(f.quad(92f, 68f, 124f, 100f).points, f.quad(36f, 68f, 60f, 94f).points)
        val entry = plan(f, regions(f, boxes, translated = 1)).entries.single()
        assertTrue(entry.reason.toString(), entry.accepted)
        val roi = entry.roi!!

        val zeroRes = ErasePagePlanner.fillWithMask(entry, EraserFactory.MODE_MASK, EraseEdgeConfig(0, 0))!!
        val expandRes = ErasePagePlanner.fillWithMask(entry, EraserFactory.MODE_MASK, EraseEdgeConfig(3, 0))!!
        val contractRes = ErasePagePlanner.fillWithMask(entry, EraserFactory.MODE_MASK, EraseEdgeConfig(-2, 0))!!

        val zeroArea = zeroRes.writeMask.count { it.toInt() != 0 }
        val expandArea = expandRes.writeMask.count { it.toInt() != 0 }
        val contractArea = contractRes.writeMask.count { it.toInt() != 0 }
        assertTrue("expand=+3 should cover more area ($expandArea > $zeroArea)", expandArea > zeroArea)
        assertTrue("expand=-2 should cover less area ($contractArea in 1..${zeroArea - 1})", contractArea in 1 until zeroArea)
        for (y in 30 until 160) for (x in 35..36) {
            assertEquals("Zero-expand base erase must preserve bubble border", f.ink,
                zeroRes.pixels[(y - roi.top) * roi.width + (x - roi.left)])
        }

        // B: 极细 3px 竖直笔画，收缩 4px 后全灭时应安全回退保留原始 baseMask
        val thinF = BoundaryFixture()
        thinF.bubble()
        thinF.box(106, 68, 109, 108, thinF.ink)
        val thinEntry = plan(thinF, regions(thinF, listOf(thinF.quad(96f, 64f, 120f, 112f).points))).entries.single()
        assertTrue("${thinEntry.reason}", thinEntry.accepted)
        val thinRoi = thinEntry.roi!!
        val thinRes = ErasePagePlanner.fillWithMask(thinEntry, EraserFactory.MODE_MASK, EraseEdgeConfig(-4, 0))!!
        assertEquals("Thin stroke fallback must still erase ink", thinF.background,
            thinRes.pixels[(88 - thinRoi.top) * thinRoi.width + (107 - thinRoi.left)])
    }

    @Test fun partialBubblePopMaskOverUniformYellowNarrationBox_erasesFullTextWithoutTouchingBorder() {
        // 复现 Asterix P19 中部黄底旁白框：BubblePop 仅覆盖左侧 67%，右侧文字 "EVERYONE AT" 落在模型缺口中；
        // 同色安全洪泛应完整清除右侧文字，同时严格停在分镜黑框线内侧不损边框与外部画稿。
        val w = 360
        val h = 160
        val yellow = 0xffecd53f.toInt()
        val border = 0xff141414.toInt()
        val pinkArt = 0xffd88890.toInt()
        val pixels = IntArray(w * h) { pinkArt }
        val mask = ByteArray(w * h)
        // 黄底旁白框 (20..320, 20..120)，外围 2px 黑框线
        for (y in 20..120) {
            for (x in 20..320) {
                val isFrame = x < 22 || x > 318 || y < 22 || y > 118
                pixels[y * w + x] = if (isFrame) border else yellow
                // 模拟 BubblePop 仅覆盖 x in 22..220（缺失右侧 221..318 的 1/3 区域）
                if (!isFrame && x <= 220) {
                    mask[y * w + x] = 1
                }
            }
        }
        // 第一行横跨整个黄框（右侧 230..308 处于模型掩膜之外，模拟 "EVERYONE AT"）
        for (y in 34..54) {
            for (x in 32..308) {
                if ((x % 12) in 2..6) pixels[y * w + x] = 0xff161616.toInt()
            }
        }
        // 第二、三行完全在掩膜内
        for (y in 62..82) for (x in 32..210) if ((x % 12) in 2..6) pixels[y * w + x] = 0xff161616.toInt()
        for (y in 88..108) for (x in 32..160) if ((x % 12) in 2..6) pixels[y * w + x] = 0xff161616.toInt()

        val quads = listOf(
            floatArrayOf(28f, 30f, 312f, 30f, 312f, 58f, 28f, 58f),
            floatArrayOf(28f, 58f, 214f, 58f, 214f, 86f, 28f, 86f),
            floatArrayOf(28f, 86f, 164f, 86f, 164f, 112f, 28f, 112f)
        )
        val region = TranslatedBubble(
            Rect(28, 30, 312, 112), "src", "虽然大家看起来都很开心", android.graphics.Color.WHITE, 28f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, quads).group(0, listOf(0, 1, 2))
        )
        val boundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val entry = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundary, { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) {
                    System.arraycopy(pixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
                }
            }
        }).entries.single()
        assertEquals("${entry.reason}/${entry.boundaryReason}", EraseRefusal.ACCEPTED, entry.reason)
        val roi = entry.roi!!
        for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
            val filled = ErasePagePlanner.fill(entry, mode)!!
            // 右侧 230..308 原在模型缺口中的文字必须 100% 擦除
            for (y in 34..54) {
                for (x in 230..308) {
                    assertEquals(
                        "Uncovered right-side text at ($x,$y) must be cleanly erased in mode=$mode",
                        yellow,
                        filled[(y - roi.top) * roi.width + (x - roi.left)]
                    )
                }
            }
            // 右侧黑框线 (x=319) 与外部粉色画稿 (x=325) 必须保持完好
            assertEquals("Right panel border must stay intact", border,
                filled[(44 - roi.top) * roi.width + (319 - roi.left)])
            assertEquals("Outside pink art must stay intact", pinkArt,
                filled[(44 - roi.top) * roi.width + (325 - roi.left)])
        }
    }

    @Test fun outwardFeathering_stopsAtStrongBlackBubbleBorderWithoutWashingItOut() {
        val w = 200
        val h = 160
        val paper = 0xfffefefe.toInt()
        val border = 0xff101010.toInt()
        val outerArt = 0xff808080.toInt()
        val pixels = IntArray(w * h) { outerArt }
        val mask = ByteArray(w * h)
        for (y in 20..140) {
            for (x in 20..180) {
                val isBorder = x < 22 || x > 178 || y < 22 || y > 138
                pixels[y * w + x] = if (isBorder) border else paper
                if (!isBorder) mask[y * w + x] = 1
            }
        }
        for (y in 60..100) for (x in 60..140) pixels[y * w + x] = 0xff121212.toInt()
        val quad = floatArrayOf(56f, 56f, 144f, 56f, 144f, 104f, 56f, 104f)
        val region = TranslatedBubble(
            Rect(56, 56, 144, 104), "src", "译文", android.graphics.Color.WHITE, 28f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        )
        val boundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val entry = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundary, { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) {
                    System.arraycopy(pixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
                }
            }
        }).entries.single()
        assertEquals(EraseRefusal.ACCEPTED, entry.reason)
        val roi = entry.roi!!
        val res = ErasePagePlanner.fillWithMask(entry, EraserFactory.MODE_SOLID, EraseEdgeConfig.DEFAULT)!!
        // 气泡 2px 细黑边框（x=21 与 x=179）在默认 featherPx=2 下必须完全无损，不被羽化洗淡
        assertEquals("Left black border must not be washed out by default feathering",
            border, res.pixels[(80 - roi.top) * roi.width + (21 - roi.left)])
        assertEquals("Right black border must not be washed out by default feathering",
            border, res.pixels[(80 - roi.top) * roi.width + (179 - roi.left)])
        assertEquals("Top black border must not be washed out by default feathering",
            border, res.pixels[(21 - roi.top) * roi.width + (100 - roi.left)])
    }

    @Test fun overshotBubblePopMaskPastThinBlackOutline_trimsToInnerOutlineAtZeroExpand() {
        // 复现用户反馈「掩膜阈值怎么调都会侵蚀气泡黑框，必须边缘扩展设为负值才行」：
        // 模拟 BubblePop 上采样过冲 3px，把 2px 细黑气泡框整条包进 mask 内部，外沿落到泡外白底上。
        val w = 240
        val h = 180
        val paper = 0xffffffff.toInt()
        val border = 0xff101010.toInt()
        val outerWhite = 0xfff8f8f8.toInt()
        val pixels = IntArray(w * h) { outerWhite }
        val mask = ByteArray(w * h)
        // 气泡实际范围 40..200, 30..150，黑框占 40..41 / 199..200 / 30..31 / 149..150
        for (y in 30..150) {
            for (x in 40..200) {
                val isBorder = x <= 41 || x >= 199 || y <= 31 || y >= 149
                pixels[y * w + x] = if (isBorder) border else paper
            }
        }
        // 模型掩膜向外过冲 3px（37..203, 27..153），完全越过黑框落到外部白底上
        for (y in 27..153) for (x in 37..203) mask[y * w + x] = 1
        // 泡内文字
        for (y in 70..110) for (x in 80..160) pixels[y * w + x] = 0xff141414.toInt()
        val quad = floatArrayOf(76f, 66f, 164f, 66f, 164f, 114f, 76f, 114f)
        val region = TranslatedBubble(
            Rect(76, 66, 164, 114), "src", "译文", android.graphics.Color.WHITE, 28f,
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
        val res = ErasePagePlanner.fillWithMask(entry, EraserFactory.MODE_SOLID, EraseEdgeConfig.DEFAULT)!!
        // 文字必须清除
        assertEquals("Text must be erased", paper, res.pixels[(90 - roi.top) * roi.width + (120 - roi.left)])
        // 即使 expand=0、feather=2，被模型过冲包进去的 2px 黑框线必须 100% 无损保留！
        assertEquals("Left black outline must stay intact despite mask overshoot",
            border, res.pixels[(90 - roi.top) * roi.width + (40 - roi.left)])
        assertEquals("Left inner black outline must stay intact",
            border, res.pixels[(90 - roi.top) * roi.width + (41 - roi.left)])
        assertEquals("Right black outline must stay intact despite mask overshoot",
            border, res.pixels[(90 - roi.top) * roi.width + (199 - roi.left)])
        assertEquals("Overshoot pixel outside black outline must not be written",
            0, res.writeMask[(90 - roi.top) * roi.width + (202 - roi.left)].toInt())
    }

    @Test fun pageEdgeClippedBubble_erasesUpToImageBoundaryWithoutFakeWall() {
        // 复现图片右边缘被裁切的气泡：图边 (x=w-1) 不应被误判为气泡黑框保护墙
        val w = 180
        val h = 160
        val paper = 0xfffefefe.toInt()
        val border = 0xff101010.toInt()
        val pixels = IntArray(w * h) { 0xff505050.toInt() }
        val mask = ByteArray(w * h)
        for (y in 20..140) {
            for (x in 80 until w) {
                val isBorder = x <= 81 || y <= 21 || y >= 139
                pixels[y * w + x] = if (isBorder) border else paper
                if (!isBorder) mask[y * w + x] = 1
            }
        }
        // 文字紧贴图片最右边缘 (x=150..179)
        for (y in 50..110) for (x in 150 until w) pixels[y * w + x] = 0xff121212.toInt()
        val quad = floatArrayOf(148f, 48f, 179f, 48f, 179f, 112f, 148f, 112f)
        val region = TranslatedBubble(
            Rect(148, 48, 179, 112), "src", "译文", android.graphics.Color.WHITE, 28f,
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
        val res = ErasePagePlanner.fillWithMask(entry, EraserFactory.MODE_SOLID, EraseEdgeConfig.DEFAULT)!!
        assertEquals("Text right at image right edge (x=w-1) must be erased",
            paper, res.pixels[(80 - roi.top) * roi.width + (w - 1 - roi.left)])
        assertEquals("Real left bubble border must stay intact",
            border, res.pixels[(80 - roi.top) * roi.width + (80 - roi.left)])
    }

    @Test fun spikyNarrowBubbleWithOversizedTextQuad_neverPaintsExteriorRectangleOutsideOutline() {
        // 复现实机图 1/2（要出来了！/ 别……不要！）：窄/尖角气泡的 OCR 矩形框四角探出黑框外，
        // 无论是灰底泡在白底上，还是白底泡在白底上，MODE_SOLID 与 MODE_MASK 均绝不得跨过黑框在泡外涂出矩形补丁。
        fun verifyNoExteriorLeak(bubbleColor: Int, exteriorColor: Int, label: String) {
            val w = 180
            val h = 180
            val border = 0xff101010.toInt()
            val ink = 0xff141414.toInt()
            val pixels = IntArray(w * h) { exteriorColor }
            val mask = ByteArray(w * h)
            // 菱形/尖角细长气泡：中心 (90, 90)，竖半轴 62，横半轴 26，外围 2px 黑框
            for (y in 20..160) {
                for (x in 55..125) {
                    val norm = kotlin.math.abs(x - 90) / 26f + kotlin.math.abs(y - 90) / 62f
                    if (norm <= 1.0f) {
                        pixels[y * w + x] = bubbleColor
                        mask[y * w + x] = 1
                    } else if (norm <= 1.12f) {
                        pixels[y * w + x] = border
                    }
                }
            }
            // 泡内文字墨迹
            for (y in 64..116) for (x in 84..96) pixels[y * w + x] = ink
            // OCR 检测大长方形四角明显探出尖角黑框外（例如 (68, 46) 和 (112, 134) 都在气泡黑框外侧）
            val quad = floatArrayOf(66f, 44f, 114f, 44f, 114f, 136f, 66f, 136f)
            val region = TranslatedBubble(
                Rect(66, 44, 114, 136), "src", "要出来了！", android.graphics.Color.WHITE, 26f,
                originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
            )
            val boundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
            val entry = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundary, { roi ->
                IntArray(roi.area).also { out ->
                    for (yy in 0 until roi.height) System.arraycopy(pixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
                }
            }).entries.single()
            assertEquals("$label should be accepted", EraseRefusal.ACCEPTED, entry.reason)
            val roi = entry.roi!!
            for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
                val res = ErasePagePlanner.fillWithMask(entry, mode, EraseEdgeConfig.DEFAULT)!!
                // 泡内中心文字必须被清除
                assertEquals("$label mode=$mode center text must be erased",
                    bubbleColor, res.pixels[(90 - roi.top) * roi.width + (90 - roi.left)])
                // 探出气泡黑框外的 OCR 矩形四角绝不得被写入掩膜或涂改颜色
                val exteriorCorners = listOf(68 to 48, 112 to 48, 68 to 132, 112 to 132)
                for ((ex, ey) in exteriorCorners) {
                    val idx = (ey - roi.top) * roi.width + (ex - roi.left)
                    assertEquals("$label mode=$mode exterior ($ex,$ey) must not be written",
                        0, res.writeMask[idx].toInt())
                    assertEquals("$label mode=$mode exterior ($ex,$ey) pixel must stay untouched",
                        exteriorColor, res.pixels[idx])
                }
            }
        }

        verifyNoExteriorLeak(0xff8c8c8c.toInt(), 0xfffefefe.toInt(), "gray-bubble-on-white")
        verifyNoExteriorLeak(0xfffefefe.toInt(), 0xfffefefe.toInt(), "white-bubble-on-white")
    }

    @Test fun narrowCaptionBox_adaptiveRimDoesNotFreezeEdgeGlyphsWhilePreservingBlackFrame() {
        // 复现高分辨率页上的矮窄小地名框（总高 24px、2px 黑框、内部高 20px、含紧贴左缘的前导 * 与贴边字母）：
        // 自适应 rimRadius 不得吞噬框内核心并把前导 * / 贴边笔尖误冻结进 wp，同时 2px 黑框与泡外画稿完好。
        val w = 1200
        val h = 1600
        val yellow = 0xffecd53f.toInt()
        val border = 0xff121212.toInt()
        val outerArt = 0xff5a7d52.toInt()
        val ink = 0xff141414.toInt()

        val boxL = 100
        val boxR = 260
        val boxT = 200
        val boxB = 223 // 总高 24px（黑框 200..201 & 222..223，内部黄底 202..221 共 20px）

        val mask = ByteArray(w * h)
        // 模拟 BubblePop 对矮窄框略微过冲 1px 到黑框内层（boxL+1..boxR-1, boxT+1..boxB-1）
        for (y in (boxT + 1)..(boxB - 1)) {
            for (x in (boxL + 1)..(boxR - 1)) {
                mask[y * w + x] = 1
            }
        }
        fun pixelAt(x: Int, y: Int): Int {
            if (x !in boxL..boxR || y !in boxT..boxB) return outerArt
            val isFrame = x <= boxL + 1 || x >= boxR - 1 || y <= boxT + 1 || y >= boxB - 1
            if (isFrame) return border
            // 前导 '*'（3x3..5x5 位于 x=104..108, y=209..213），紧贴左侧且略在 OCR 紧框外 2px
            if (x in 104..108 && y in 209..213 && (x == 106 || y == 211 || (x - 104 == y - 209))) return ink
            // 正文字母（高度贴近上下内壁 y=204..219，右侧贴近右壁 x=112..252）
            if (x in 112..252 && y in 204..219 && ((x - 112) % 10) in 0..3) return ink
            return yellow
        }

        // OCR 紧框覆盖主体文字（x=110..254, y=204..219），恰好漏掉左侧 2px 的前导 '*'
        val quad = floatArrayOf(110f, 204f, 254f, 204f, 254f, 219f, 110f, 219f)
        val region = TranslatedBubble(
            Rect(110, 204, 254, 219), "*塞哥维亚", "*塞哥维亚", android.graphics.Color.WHITE, 16f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        )
        val boundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val entry = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundary, { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) {
                    val py = roi.top + yy
                    val rowOff = yy * roi.width
                    for (xx in 0 until roi.width) {
                        out[rowOff + xx] = pixelAt(roi.left + xx, py)
                    }
                }
            }
        }).entries.single()
        assertEquals("${entry.reason}/${entry.boundaryReason}", EraseRefusal.ACCEPTED, entry.reason)
        val roi = entry.roi!!
        for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
            val res = ErasePagePlanner.fillWithMask(entry, mode, EraseEdgeConfig.DEFAULT)!!
            // 前导 '*' 与全部正文字母必须彻底清除为黄底
            assertEquals("Leading '*' center must be erased in mode=$mode", yellow,
                res.pixels[(211 - roi.top) * roi.width + (106 - roi.left)])
            for (y in listOf(204, 211, 219)) {
                for (x in listOf(113, 183, 252)) {
                    assertEquals("Edge glyph at ($x,$y) must be erased in mode=$mode", yellow,
                        res.pixels[(y - roi.top) * roi.width + (x - roi.left)])
                }
            }
            // 四周 2px 黑框与框外画稿保持完好
            assertEquals("Top black frame must stay intact in mode=$mode", border,
                res.pixels[(boxT + 1 - roi.top) * roi.width + (180 - roi.left)])
            assertEquals("Bottom black frame must stay intact in mode=$mode", border,
                res.pixels[(boxB - 1 - roi.top) * roi.width + (180 - roi.left)])
            assertEquals("Left black frame must stay intact in mode=$mode", border,
                res.pixels[(211 - roi.top) * roi.width + (boxL + 1 - roi.left)])
            assertEquals("Right black frame must stay intact in mode=$mode", border,
                res.pixels[(211 - roi.top) * roi.width + (boxR - 1 - roi.left)])
            assertEquals("Outside art above frame must stay intact in mode=$mode", outerArt,
                res.pixels[(boxT - 4 - roi.top) * roi.width + (180 - roi.left)])
        }
    }

    @Test fun clippedBubblePopCornerCuttingThroughLetter_erasesClippedLetterWithoutFreezingStrongBorder() {
        // 复现黄底旁白框左上角 BubblePop 圆角内缩恰好切过首字母粗笔画：
        // 首字母位于 own 内且掩膜边沿切过字母，不得被 strongBorder 误冻结，双模式均彻底擦净且左侧黑框无损。
        val w = 360
        val h = 150
        val yellow = 0xffecd53f.toInt()
        val border = 0xff141414.toInt()
        val outerArt = 0xff6b8299.toInt()
        val ink = 0xff161616.toInt()
        val pixels = IntArray(w * h) { outerArt }
        val mask = ByteArray(w * h)

        // 黄底旁白框 (30..330, 24..104)，外围 2px 黑框
        for (y in 24..104) {
            for (x in 30..330) {
                val isFrame = x <= 31 || x >= 329 || y <= 25 || y >= 103
                pixels[y * w + x] = if (isFrame) border else yellow
                if (!isFrame) {
                    // 模拟左上角圆角内缩：切掉左侧 x < 43 且 y < 74 的区域，使掩膜边沿 x=43 恰好纵向切过首字母中间
                    val clippedCorner = (x < 43 && y < 74)
                    if (!clippedCorner) mask[y * w + x] = 1
                }
            }
        }
        // 首字母粗体笔画 (x=37..47, y=34..64)：左半 x=37..42 在掩膜外，右半 x=43..47 在掩膜内（x=43 为切边）
        for (y in 34..64) {
            for (x in 37..47) {
                pixels[y * w + x] = ink
            }
        }
        // 后续主体文字在掩膜内
        for (y in 34..64) {
            for (x in 58..310) {
                if ((x % 14) in 2..7) pixels[y * w + x] = ink
            }
        }

        val quad = floatArrayOf(35f, 32f, 314f, 32f, 314f, 68f, 35f, 68f)
        val region = TranslatedBubble(
            Rect(35, 32, 314, 68), "MEANWHILE", "与此同时", android.graphics.Color.WHITE, 28f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        )
        val boundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, mask))
        val entry = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundary, { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) {
                    System.arraycopy(pixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
                }
            }
        }).entries.single()
        assertEquals("${entry.reason}/${entry.boundaryReason}", EraseRefusal.ACCEPTED, entry.reason)
        val roi = entry.roi!!
        for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
            val res = ErasePagePlanner.fillWithMask(entry, mode, EraseEdgeConfig.DEFAULT)!!
            // 首字母被切开的左半、切边处、右半全部必须擦净为黄底
            for (y in 34..64) {
                for (x in 37..47) {
                    assertEquals("Clipped first letter at ($x,$y) must be erased in mode=$mode", yellow,
                        res.pixels[(y - roi.top) * roi.width + (x - roi.left)])
                }
            }
            // 左侧 2px 黑框与框外画稿完好无损
            assertEquals("Left black frame outer px must stay intact in mode=$mode", border,
                res.pixels[(50 - roi.top) * roi.width + (30 - roi.left)])
            assertEquals("Left black frame inner px must stay intact in mode=$mode", border,
                res.pixels[(50 - roi.top) * roi.width + (31 - roi.left)])
            assertEquals("Outside art left of frame must stay intact in mode=$mode", outerArt,
                res.pixels[(50 - roi.top) * roi.width + (25 - roi.left)])
        }
    }

    @Test fun letterTouchingInnerBlackFrameAntialias_erasesLetterWithoutDamagingOuterFrame() {
        // 复现字母笔画紧贴矩形黑框内缘（含 1px 抗锯齿粘连），分别验证：
        // 1) 黑框位于模型掩膜外侧、掩膜左侧整体内缩（经同色洪泛 + extFrameWall 隔离吸纳）；
        // 2) 黑框内层已进入 writeProtection、字母缺口单侧紧贴 writeProtection 黑框（经 touchesProtectedFrame 吸纳）。
        val w = 280
        val h = 130
        val yellow = 0xffecd53f.toInt()
        val border = 0xff121212.toInt()
        val aaEdge = 0xff8a7d28.toInt() // 字母贴框处 1px 抗锯齿粘连
        val outerArt = 0xff705070.toInt()
        val ink = 0xff141414.toInt()
        val pixels = IntArray(w * h) { outerArt }

        // 矩形黄底框 (30..250, 24..100)，2px 黑框 (30..31, 249..250, 24..25, 99..100)
        for (y in 24..100) {
            for (x in 30..250) {
                val isFrame = x <= 31 || x >= 249 || y <= 25 || y >= 99
                pixels[y * w + x] = if (isFrame) border else yellow
            }
        }
        // 贴框首字母紧靠黑框内壁绘制 (x=33..44, y=46..72)，并在 x=32 处与黑框形成 1px 抗锯齿粘连
        for (y in 46..72) {
            pixels[y * w + 32] = aaEdge
            for (x in 33..44) pixels[y * w + x] = ink
        }
        // 右侧后续文字
        for (y in 46..72) for (x in 56..230) if ((x % 14) in 2..7) pixels[y * w + x] = ink

        val quad = floatArrayOf(32f, 44f, 234f, 44f, 234f, 74f, 32f, 74f)
        val region = TranslatedBubble(
            Rect(32, 44, 234, 74), "AT LAST", "终于", android.graphics.Color.WHITE, 26f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        )
        val readRoi: (BoundaryRoi) -> IntArray = { roi ->
            IntArray(roi.area).also { out ->
                for (yy in 0 until roi.height) {
                    System.arraycopy(pixels, (roi.top + yy) * w + roi.left, out, yy * roi.width, roi.width)
                }
            }
        }

        fun assertResult(entry: ErasePlanEntry, label: String) {
            assertEquals("$label: ${entry.reason}/${entry.boundaryReason}", EraseRefusal.ACCEPTED, entry.reason)
            val roi = entry.roi!!
            for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
                val res = ErasePagePlanner.fillWithMask(entry, mode, EraseEdgeConfig.DEFAULT)!!
                // 字母笔画与紧贴黑框的 1px 抗锯齿粘连必须彻底擦净
                for (y in 46..72) {
                    for (x in 32..44) {
                        assertEquals("$label mode=$mode letter/aa at ($x,$y) must be erased", yellow,
                            res.pixels[(y - roi.top) * roi.width + (x - roi.left)])
                    }
                }
                // 2px 真实黑框与框外画稿 100% 保持原像素
                for (y in 46..72) {
                    assertEquals("$label mode=$mode outer black frame x=30 at y=$y must stay intact", border,
                        res.pixels[(y - roi.top) * roi.width + (30 - roi.left)])
                    assertEquals("$label mode=$mode inner black frame x=31 at y=$y must stay intact", border,
                        res.pixels[(y - roi.top) * roi.width + (31 - roi.left)])
                }
                assertEquals("$label mode=$mode outside art must stay intact", outerArt,
                    res.pixels[(60 - roi.top) * roi.width + (25 - roi.left)])
            }
        }

        // 1. 黑框位于模型掩膜外侧：掩膜左侧整体内缩至 x=40，首字母与 1px 抗锯齿落在漏角内
        val maskOutside = ByteArray(w * h)
        for (y in 26..98) for (x in 40..248) maskOutside[y * w + x] = 1
        val boundaryOutside = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, maskOutside))
        val entryOutside = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundaryOutside, readRoi).entries.single()
        assertResult(entryOutside, "frame-outside-mask")

        // 2. 黑框内层 x=31 进入 interior 并成为 writeProtection=1，同时字母贴框段 x=32..38 存在缺口
        val maskInner = ByteArray(w * h)
        for (y in 25..99) for (x in 31..249) maskInner[y * w + x] = 1
        val baseBoundary = BubblePopBoundaryAdapter.build(w, h, listOf(region), BubbleMaskPage(w, h, maskInner))
        val baseRes = baseBoundary.results.single()
        val bRoi = baseRes.roi!!
        val gapInterior = baseRes.interior!!.copyOf()
        val gapProtection = baseRes.boundary!!.copyOf()
        for (y in 44..74) {
            for (x in 32..38) {
                val idx = (y - bRoi.top) * bRoi.width + (x - bRoi.left)
                gapInterior[idx] = 0
                gapProtection[idx] = 0
            }
        }
        val boundaryInner = baseBoundary.copy(
            results = listOf(baseRes.copy(interior = gapInterior, boundary = gapProtection))
        )
        val entryInner = ErasePagePlanner.planFromBoundary(w, h, listOf(region), boundaryInner, readRoi).entries.single()
        assertResult(entryInner, "frame-inner-in-writeProtection")
    }

    @Test fun longPanelCornerNarrationBoxWithMultipleDarkArtJunctions_keepsExtFrameWallAndErasesEdgeGlyph() {
        // 复现真实分镜角 320px 长黄底旁白框：黑框四周与多条暗色画稿/分镜线交汇（beyondEdgePixels > 12），
        // 按比例门槛自适应放宽后，extFrameWall 仍应识别整条长黑框，使贴框首字母被安全吸纳清除且黑框无损。
        val w = 380
        val h = 150
        val yellow = 0xffecd53f.toInt()
        val border = 0xff141414.toInt()
        val outerArt = 0xff708090.toInt()
        val ink = 0xff161616.toInt()
        val pixels = IntArray(w * h) { outerArt }
        val mask = ByteArray(w * h)

        // 320px 宽黄底旁白框 (30..350, 24..96)，外围 2px 黑框
        for (y in 24..96) {
            for (x in 30..350) {
                val isFrame = x <= 31 || x >= 349 || y <= 25 || y >= 95
                pixels[y * w + x] = if (isFrame) border else yellow
                // 掩膜左侧内缩至 x=42，使贴框首字母落在漏角中
                if (!isFrame && x >= 42) mask[y * w + x] = 1
            }
        }
        // 在黑框外侧制造 8 处 3px 宽暗色分镜/长矛交汇线（总计 > 20 个 beyondEdgePixels，远超旧 12px 固定上限）
        for (jx in listOf(50, 90, 130, 170, 210, 250, 290, 330)) {
            for (y in 97..125) for (x in jx..(jx + 2)) pixels[y * w + x] = border
        }
        // 贴左侧黑框内壁的首字母 (x=32..41, y=42..70)
        for (y in 42..70) for (x in 32..41) pixels[y * w + x] = ink
        for (y in 42..70) for (x in 56..330) if ((x % 14) in 2..7) pixels[y * w + x] = ink

        val quad = floatArrayOf(32f, 40f, 334f, 40f, 334f, 72f, 32f, 72f)
        val region = TranslatedBubble(
            Rect(32, 40, 334, 72), "IN SPAIN", "在西班牙", android.graphics.Color.WHITE, 26f,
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
            val res = ErasePagePlanner.fillWithMask(entry, mode, EraseEdgeConfig.DEFAULT)!!
            for (y in 42..70) for (x in 32..41) {
                assertEquals("Edge glyph at ($x,$y) must be erased despite >12 frame junctions in mode=$mode", yellow,
                    res.pixels[(y - roi.top) * roi.width + (x - roi.left)])
            }
            assertEquals("Left black frame must stay intact in mode=$mode", border,
                res.pixels[(56 - roi.top) * roi.width + (30 - roi.left)])
        }
    }

    @Test fun overshotMaskCombinedWithOversizedQuadCrossingOutline_bridgesRimWallWithoutExteriorLeak() {
        // 组合回归（B-2）：菱形尖角气泡同时发生「BubblePop 掩膜向外过冲 3px」且「OCR 大矩形横跨黑框四边」，
        // rimWall 跨 own 桥接必须完整保住黑框并阻止 trimmed 洪泛向过冲外部泄漏。
        val w = 180
        val h = 180
        val bubbleColor = 0xff8c8c8c.toInt()
        val exteriorColor = 0xfffefefe.toInt()
        val border = 0xff101010.toInt()
        val ink = 0xff141414.toInt()
        val pixels = IntArray(w * h) { exteriorColor }
        val mask = ByteArray(w * h)
        for (y in 18..162) {
            for (x in 50..130) {
                val norm = kotlin.math.abs(x - 90) / 26f + kotlin.math.abs(y - 90) / 62f
                when {
                    norm <= 1.0f -> {
                        pixels[y * w + x] = bubbleColor
                        mask[y * w + x] = 1
                    }
                    norm <= 1.12f -> {
                        pixels[y * w + x] = border
                        mask[y * w + x] = 1 // 过冲包住黑框
                    }
                    norm <= 1.24f -> {
                        mask[y * w + x] = 1 // 继续过冲 3px 到泡外白底
                    }
                }
            }
        }
        for (y in 66..114) for (x in 84..96) pixels[y * w + x] = ink
        // 过大 OCR 矩形横跨尖角黑框四侧
        val quad = floatArrayOf(66f, 44f, 114f, 44f, 114f, 136f, 66f, 136f)
        val region = TranslatedBubble(
            Rect(66, 44, 114, 136), "src", "要出来了！", android.graphics.Color.WHITE, 26f,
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
            val res = ErasePagePlanner.fillWithMask(entry, mode, EraseEdgeConfig.DEFAULT)!!
            assertEquals("Center ink must be erased in mode=$mode", bubbleColor,
                res.pixels[(90 - roi.top) * roi.width + (90 - roi.left)])
            for ((ex, ey) in listOf(68 to 48, 112 to 48, 68 to 132, 112 to 132)) {
                val idx = (ey - roi.top) * roi.width + (ex - roi.left)
                assertEquals("Exterior ($ex,$ey) must not be painted in mode=$mode", exteriorColor, res.pixels[idx])
            }
        }
    }
}
