package com.moe.starflow.manga.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.manga.types.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(shadows=[RecordingCanvasFixture::class])
class EnhancedEraseRenderTest {
    @get:Rule val temporary=TemporaryFolder()
    @Before fun resetCanvasRecording() {
        RecordingCanvasFixture.texts.clear()
        RecordingCanvasFixture.textPaints.clear()
        RecordingCanvasFixture.textPositions.clear()
        RecordingCanvasFixture.translations.clear()
        RecordingCanvasFixture.operations.clear()
        RecordingCanvasFixture.backgrounds.clear()
    }
    private fun assertCoverAt(x:Int,y:Int,color:Int) {
        val draws=RecordingCanvasFixture.backgrounds.filter { it.covers(x,y) }
        assertEquals("A background pixel must be painted once, including overlapping members and text layout",1,draws.size)
        assertEquals("Configured RGB and alpha must reach Canvas unchanged",color,draws.single().color)
    }
    private fun image()=Bitmap.createBitmap(180,180,Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.GRAY)
        for(y in 20..159) for(x in 20..159) setPixel(x,y,if(x<23||x>156||y<23||y>156) Color.BLACK else Color.WHITE)
        for(y in 70..105) for(x in 75..83) setPixel(x,y,Color.BLACK)
    }
    private fun bubble()=TranslatedBubble(Rect(67,63,110,115),"原文","译文",Color.WHITE,20f,
        originalGeometry=OcrSourceGeometry.fromBoxes(180,180,listOf(floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f))).group(0,listOf(0)))
    private fun pixels(b:Bitmap)=IntArray(b.width*b.height).also { b.getPixels(it,0,b.width,0,0,b.width,b.height) }
    private fun overlappingParagraphs():List<TranslatedBubble> {
        val frame=OcrSourceGeometry.fromBoxes(180,180,listOf(
            floatArrayOf(67f,63f,91f,63f,91f,115f,67f,115f),
            floatArrayOf(94f,63f,120f,63f,120f,115f,94f,115f)))
        return listOf(bubble().copy(rect=Rect(67,63,110,115),originalText="甲",translatedText="丙",originalGeometry=frame.group(0,listOf(0))),
            bubble().copy(rect=Rect(85,63,128,115),originalText="乙",translatedText="丁",originalGeometry=frame.group(1,listOf(1))))
    }
    @Test fun originalAndEraseOffPreserveIndependentOcrParagraphsDespiteOverlappingFrames() {
        val source=image()
        for(original in listOf(true,false))for(eraser in listOf(null,SolidFillEraser())) {
            resetCanvasRecording()
            val out=OverlayRenderer.renderOverlay(source,overlappingParagraphs(),mergeOverlap=true,
                useOriginalText=original,eraser=eraser)
            val actual=RecordingCanvasFixture.texts.joinToString("")
            assertEquals("Display mode must not recombine independent OCR paragraphs",if(original)"甲乙" else "丙丁",actual)
            out.recycle()
        }
        source.recycle()
    }
    @Test fun layoutFrameCollisionCannotVetoCertifiedInkErasureAtPhoneDensity() {
        val source=image().apply { for(y in 70..105)for(x in 100..108)setPixel(x,y,Color.BLACK) }
        val regions=overlappingParagraphs()
        val before=pixels(source)
        for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser()))for(scale in listOf(1f,2f)) {
            resetCanvasRecording()
            // Supply an actual 2x base: Legacy Canvas does not rasterize drawBitmap scaling.
            val factor=scale.toInt()
            val base=if(factor==1)source else Bitmap.createBitmap(180*factor,180*factor,Bitmap.Config.ARGB_8888).apply {
                setPixels(IntArray(width*height) { before[(it/width/factor)*180+(it%width/factor)] },0,width,0,0,width,height)
            }
            val out=OverlayRenderer.renderOverlay(base,regions,mergeOverlap=false,eraser=eraser,
                eraseContext=EraseRenderContext(source),bgColor=Color.TRANSPARENT,density=3.25f,renderScale=scale,baseScale=scale)
            val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
            assertTrue(log,log.contains("accepted=2"))
            assertTrue("Layout conflicts must not leave original ink: $log",log.contains("committed=2"))
            assertEquals("Both translations remain visible","丙丁",RecordingCanvasFixture.texts.joinToString(""))
            assertEquals(Color.WHITE,out.getPixel((80*scale).toInt(),(90*scale).toInt()))
            assertEquals(Color.WHITE,out.getPixel((104*scale).toInt(),(90*scale).toInt()))
            assertArrayEquals(before,pixels(source))
            out.recycle()
            if(base!==source)base.recycle()
        }
        source.recycle()
    }
    @Test fun malformedSiblingGeometryRefusesOnlyItsEntryWithoutCrashingThePage() {
        val source=image()
        val good=bubble()
        val roster=good.originalGeometry!!.source
        for(ids in listOf(emptyList(),listOf(999))) {
            val invalid=good.copy(rect=Rect(162,50,178,110),originalGeometry=roster.group(1,ids))
            val plan=ErasePagePlanner.plan(180,180,listOf(good,invalid),{ roi -> IntArray(roi.area).also {
                source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height)
            } })
            assertTrue("Valid sibling analysis must remain available",plan.entries[0].accepted)
            assertEquals(EraseRefusal.INVALID_GEOMETRY,plan.entries[1].reason)
            assertEquals("An unrelated invalid paragraph cannot veto a proven write mask",listOf(listOf(0),listOf(1)),
                EraseTransactions.groups(plan,listOf(good,invalid.copy(rect=good.rect)),listOf(listOf(0),listOf(1)),{}))
        }
        source.recycle()
    }
    @Test fun truncatedMemberCoordinatesStillDisplayTranslationWithoutErasure() {
        val source=image();val before=pixels(source)
        val invalid=OcrSourceGeometry(180,180,listOf(SourceTextMember(0,listOf(67f,63f),20f,TextDirection.HORIZONTAL)))
        val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(translatedText="译",originalGeometry=invalid.group(0,listOf(0)))),
            bgColor=Color.TRANSPARENT,eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source))
        assertEquals("译",RecordingCanvasFixture.texts.joinToString(""))
        assertTrue(org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg.contains("committed=0"))
        assertArrayEquals(before,pixels(source))
        result.recycle();source.recycle()
    }
    @Test fun smallLobeMustNotLoseAllCandidatesToTheLargerLobe() {
        val roi=BoundaryRoi(0,0,260,200)
        val inside=ByteArray(roi.area)
        for(y in 5..190)for(x in 5..190)if(x<175-kotlin.math.abs(y-100)/2)inside[y*roi.width+x]=1
        for(y in 30..110)for(x in 205..240)inside[y*roi.width+x]=1
        val candidates=ErasePagePlanner.certifiedRectangles(roi,inside,ByteArray(roi.area),centers=listOf(220f to 70f))
        assertTrue("Each source paragraph needs its own lobe's candidates",candidates.isNotEmpty())
        assertTrue(candidates.all { 220 in it.left until it.right && 70 in it.top until it.bottom })
    }

    @Test fun whitespaceOfAnUntranslatedNeighbourCannotVetoInkInsideClosedBubble() {
        val source=image()
        // Another detected member is outside the closed contour. Only its empty OCR margin
        // enters the white interior; the real strokes remain entirely outside.
        val roster=OcrSourceGeometry.fromBoxes(180,180,listOf(
            floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f),
            floatArrayOf(140f,50f,178f,50f,178f,110f,140f,110f)))
        val translated=bubble().copy(originalGeometry=roster.group(0,listOf(0)))
        for(inkInside in listOf(false,true)) {
            if(inkInside)for(y in 75..90)for(x in 141..145)source.setPixel(x,y,Color.BLACK)
            val plan=ErasePagePlanner.plan(180,180,listOf(translated),{ roi ->
                IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
            })
            val entry=plan.entries.single()
            assertTrue("A separate unrepresented member cannot veto this paragraph: ${entry.reason}",entry.accepted)
            if(inkInside) {
                val i=(80-entry.roi!!.top)*entry.roi.width+143-entry.roi.left
                assertEquals(1,entry.textMask!![i].toInt())
                assertEquals(Color.WHITE,ErasePagePlanner.fill(entry,EraserFactory.MODE_MASK)!![i])
            }
        }
        source.recycle()
    }

    @Test fun independentTranslationsInOneInteriorDoNotAcquireEachOthersLobes() {
        val source=image()
        for(y in 42..56)for(x in 125..132)source.setPixel(x,y,Color.BLACK)
        val roster=OcrSourceGeometry.fromBoxes(180,180,listOf(
            floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f),
            floatArrayOf(120f,35f,140f,35f,140f,90f,120f,90f)))
        val regions=listOf(bubble().copy(originalGeometry=roster.group(0,listOf(0))),
            bubble().copy(rect=Rect(120,35,140,90),originalText="短句",translatedText="好",originalGeometry=roster.group(1,listOf(1))))
        val plan=ErasePagePlanner.plan(180,180,regions,{ roi -> IntArray(roi.area).also {
            source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height)
        } })
        assertTrue(plan.entries.all { it.accepted })
        val misleading=plan.copy(entries=plan.entries.mapIndexed { i,e -> e.copy(layoutCandidates=
            if(i==0)listOf(BoundaryRoi(25,25,65,150)) else listOf(BoundaryRoi(115,30,145,95))) })
        val key=regions.joinToString(";") { it.originalGeometry!!.let { g -> "${roster.frameId}:${g.groupId}:${g.memberIds}:true" } }+"|"+ErasePlanCache.POLICY_VERSION
        ErasePlanCache.put(key,misleading)
        resetCanvasRecording()
        val rendered=OverlayRenderer.renderOverlay(source,regions,autoFit=true,eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source),
            bgColor=Color.TRANSPARENT)
        val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
        assertTrue("Sibling translations must not choose the same physical lobe: $log",log.contains("committed=2"))
        val first=RecordingCanvasFixture.textPositions.first { it.text=="译" }
        assertTrue("Paragraph must stay with its original text, x=${first.x}",first.x>=67 && first.x<110)
        rendered.recycle();source.recycle()
    }

    @Test fun sourceParagraphsMustNotBeRecombinedByOverlappingLayoutBounds() {
        val source=image()
        for(y in 70..105)for(x in 75..83)source.setPixel(x,y,Color.WHITE)
        for(y in 70..100)for(x in 60..68)source.setPixel(x,y,Color.BLACK)
        for(y in 70..100)for(x in 111..118)source.setPixel(x,y,Color.BLACK)
        val geo=OcrSourceGeometry.fromBoxes(180,180,listOf(
            floatArrayOf(55f,62f,82f,62f,82f,115f,55f,115f),
            floatArrayOf(100f,62f,125f,62f,125f,115f,100f,115f)))
        val regions=listOf(bubble().copy(rect=Rect(55,62,100,115),translatedText="甲",originalGeometry=geo.group(0,listOf(0))),
            bubble().copy(rect=Rect(90,62,125,115),translatedText="乙",originalGeometry=geo.group(1,listOf(1))))
        val rendered=OverlayRenderer.renderOverlay(source,regions,mergeOverlap=true,bgColor=Color.TRANSPARENT,
            eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source))
        val a=RecordingCanvasFixture.textPositions.first { it.text=="甲" }
        val b=RecordingCanvasFixture.textPositions.first { it.text=="乙" }
        assertFalse("Independent OCR paragraphs must not be rejoined by overlapping AABBs",
            RecordingCanvasFixture.texts.joinToString("").contains("◇"))
        assertTrue("Two original paragraphs must retain independent columns",kotlin.math.abs(a.x-b.x)>8f)
        rendered.recycle();source.recycle()
    }

    @Test fun disabledErasureIgnoresContextAndPreservesOldPixels() {
        val source=image(); val b=listOf(bubble())
        val old=OverlayRenderer.renderOverlay(source,b)
        val result=OverlayRenderer.renderOverlay(source,b,eraseContext=EraseRenderContext(source))
        assertArrayEquals(pixels(old),pixels(result))
    }

    @Test fun missingOrPartialGeometryNeverUsesOldEllipseFallback() {
        val source=image();val before=pixels(source)
        for(context in listOf(null,EraseRenderContext(source),EraseRenderContext(source,complete=false))) {
            resetCanvasRecording()
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(originalGeometry=null,
                translatedText="OK",direction=TextDirection.HORIZONTAL)),eraser=SolidFillEraser(),eraseContext=context,bgColor=Color.WHITE)
            assertEquals("Missing/partial geometry must not hide translation","OK",RecordingCanvasFixture.texts.joinToString(""))
            assertCoverAt(77,100,Color.WHITE)
            assertEquals("Fallback must stay local",Color.BLACK,result.getPixel(21,90))
            result.recycle()
        }
        assertArrayEquals(before,pixels(source));source.recycle()
    }

    @Test fun refusedErasureShowsTranslationAndCoversOriginalBeyondShortTextLayout() {
        for(background in listOf(Color.WHITE)) {
            val source=image()
            for(y in 45..55)for(x in 115..122)source.setPixel(x,y,Color.BLACK)
            // A genuinely open page background reaches three sides, distinct from a
            // bubble clipped by one source edge. It still uses configured local covering.
            for(y in 0 until 180)for(x in 156 until 180)source.setPixel(x,y,Color.WHITE)
            val before=pixels(source)
            for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser())) {
                resetCanvasRecording()
                val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(translatedText="OK",direction=TextDirection.HORIZONTAL)),bgColor=background,
                    fontSize=8f,autoFit=false,
                    eraser=eraser,eraseContext=EraseRenderContext(source))
                assertEquals("A rejected erase plan must still draw translation","OK",RecordingCanvasFixture.texts.joinToString(""))
                assertCoverAt(77,103,background)
                assertEquals("Unknown ink outside the cover must survive",Color.BLACK,result.getPixel(118,48))
                assertEquals(Color.BLACK,result.getPixel(21,90))
                result.recycle()
            }
            assertArrayEquals(before,pixels(source))
            source.recycle()
        }
    }
    @Test fun rejectedAutomaticTranslationKeepsItsSourceFrameWithoutExtraExpansion() {
        val source=image();val original=bubble().copy(originalGeometry=null,translatedText="完整的长篇测试译文")
        val result=OverlayRenderer.renderOverlay(source,listOf(original),mergeOverlap=false,autoFit=true,
            bgColor=Color.WHITE,eraser=SolidFillEraser())
        assertTrue(RecordingCanvasFixture.texts.isNotEmpty())
        assertTrue("Failed erase must not enlarge a local fallback over adjacent source text",
            RecordingCanvasFixture.backgrounds.none { it.covers(original.rect.left-1,original.rect.centerY()) })
        assertCoverAt(original.rect.centerX(),original.rect.centerY(),Color.WHITE)
        result.recycle();source.recycle()
    }

    @Test fun overlappingRejectedTranslationsStayAtTheirSourceInsteadOfMovingToPageWhitespace() {
        val source=image()
        val regions=listOf(bubble().copy(rect=Rect(30,30,80,90),translatedText="甲",originalGeometry=null),
            bubble().copy(rect=Rect(60,40,110,100),translatedText="乙",originalGeometry=null))
        for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser())) {
            resetCanvasRecording()
            val result=OverlayRenderer.renderOverlay(source,regions,mergeOverlap=false,autoFit=true,
                bgColor=0x80ffffff.toInt(),eraser=eraser)
            assertEquals("Every translation must stay visible","甲乙",RecordingCanvasFixture.texts.joinToString(""))
            assertEquals(regions.size,RecordingCanvasFixture.translations.size)
            assertTrue("Fallback cannot shift a paragraph into an unrelated panel",
                RecordingCanvasFixture.translations.all { it.first==0f && it.second==0f })
            result.recycle()
        }
        source.recycle()
    }

    @Test fun fallbackPreservesConfiguredColorAndAlphaInBothEraseModes() {
        val source=image()
        for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser()))
        for(text in listOf(Color.BLACK,Color.WHITE))
        for(bg in listOf(Color.TRANSPARENT,Color.argb(64,40,100,180),Color.argb(128,255,255,255),Color.argb(200,180,80,40),Color.WHITE,Color.BLACK)) {
            resetCanvasRecording()
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(originalGeometry=null,
                translatedText="OK",direction=TextDirection.HORIZONTAL)),eraser=eraser,bgColor=bg,textColor=text,fontSize=8f,autoFit=false)
            assertCoverAt(77,103,bg)
            assertEquals("OK",RecordingCanvasFixture.texts.joinToString(""))
            assertTrue(RecordingCanvasFixture.textPaints.all { it.color==text })
            result.recycle()
        }
        source.recycle()
    }

    @Test fun overlappingSourceMembersAndTextUseOneBackgroundLayer() {
        val source=image()
        val geometry=OcrSourceGeometry.fromBoxes(180,180,listOf(
            floatArrayOf(67f,63f,100f,63f,100f,115f,67f,115f),
            floatArrayOf(75f,63f,110f,63f,110f,115f,75f,115f))).group(0,listOf(0,1))
        val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(originalGeometry=geometry,
            translatedText="OK",direction=TextDirection.HORIZONTAL)),eraser=SolidFillEraser(),bgColor=0x8066aa44.toInt())
        assertCoverAt(80,89,0x8066aa44.toInt())
        assertCoverAt(80,103,0x8066aa44.toInt())
        assertEquals(Color.BLACK,source.getPixel(80,103))
        result.recycle();source.recycle()
    }

    @Test fun tiltedFallbackKeepsBackgroundInSourceCoordinatesAtBothRenderScales() {
        val source=image()
        for(scale in listOf(1f,2f)) {
            resetCanvasRecording()
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(originalGeometry=null,
                translatedText="OK",direction=TextDirection.HORIZONTAL,angle=30f,centerX=88.5f,centerY=89f)),
                mergeOverlap=true,bgColor=0x8088aa66.toInt(),eraser=SolidFillEraser(),renderScale=scale)
            // (63.5,90.5) is outside the source AABB but inside its 30-degree rotation.
            assertCoverAt(63,90,0x8088aa66.toInt())
            assertCoverAt(77,103,0x8088aa66.toInt())
            assertTrue(RecordingCanvasFixture.backgrounds.none { it.covers(63,65) })
            assertEquals((180*scale).toInt(),result.width)
            result.recycle()
        }
        source.recycle()
    }

    @Test fun acceptedErasureForcesTransparentOverlayRegardlessOfTextContrast() {
        val source=image()
        for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser())) {
            resetCanvasRecording()
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(translatedText="OK",direction=TextDirection.HORIZONTAL)),
                textColor=Color.WHITE,bgColor=0xc8000000.toInt(),eraser=eraser,eraseContext=EraseRenderContext(source))
            val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
            assertTrue(log,log.contains("committed=1") && log.contains("covered=0"))
            assertTrue("Successful erasure must never draw overlay background on top of erased pixels",
                RecordingCanvasFixture.backgrounds.isEmpty())
            assertTrue("Erased white bubble must auto-select black text instead of configured WHITE",
                RecordingCanvasFixture.textPaints.all { it.color==Color.BLACK })
            result.recycle()
        }
        source.recycle()
    }

    @Test fun narrowCertifiedCandidateMustNotShrinkAnOtherwiseReadableTranslation() {
        val source=image()
        val geometry=OcrSourceGeometry.fromBoxes(180,180,listOf(floatArrayOf(55f,40f,130f,40f,130f,140f,55f,140f))).group(0,listOf(0))
        val b=bubble().copy(rect=Rect(55,40,130,140),translatedText="夏帆酱，你怎么看？",originalGeometry=geometry)
        val baseline=OverlayRenderer.renderOverlay(source,listOf(b),mergeOverlap=true)
        val originalSize=RecordingCanvasFixture.textPaints.first().textSize
        baseline.recycle()
        val plan=ErasePagePlanner.plan(180,180,listOf(b),{ roi ->
            IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        })
        assertTrue(plan.entries.single().reason.name,plan.entries.single().accepted)
        val narrow=plan.copy(entries=listOf(plan.entries.single().copy(layoutCandidates=listOf(BoundaryRoi(70,35,85,145)))))
        // Reuse a real accepted plan and supply the troublesome certified narrow strip.
        val key="${geometry.source.frameId}:${geometry.groupId}:${geometry.memberIds}:true|${ErasePlanCache.POLICY_VERSION}"
        ErasePlanCache.put(key,narrow)
        for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser())) {
            resetCanvasRecording()
            val result=OverlayRenderer.renderOverlay(source,listOf(b),mergeOverlap=true,eraser=eraser,eraseContext=EraseRenderContext(source))
            assertTrue("Boundary layout must not reduce readable $originalSize text to ${RecordingCanvasFixture.textPaints.first().textSize}",
                RecordingCanvasFixture.textPaints.all { it.textSize>=originalSize-.01f })
            assertEquals(b.translatedText,RecordingCanvasFixture.texts.joinToString(""))
            result.recycle()
        }
        source.recycle()
    }

    @Test fun modestInsetCanUseSafeInteriorWithoutHalvingTheFont() {
        val source=image()
        val geometry=OcrSourceGeometry.fromBoxes(180,180,listOf(floatArrayOf(55f,40f,130f,40f,130f,140f,55f,140f))).group(0,listOf(0))
        val b=bubble().copy(rect=Rect(55,40,130,140),translatedText="夏帆酱，你怎么看？",originalGeometry=geometry)
        val baseline=OverlayRenderer.renderOverlay(source,listOf(b))
        val originalSize=RecordingCanvasFixture.textPaints.first().textSize;baseline.recycle()
        val plan=ErasePagePlanner.plan(180,180,listOf(b),{ roi -> IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) } })
        val inset=plan.copy(entries=listOf(plan.entries.single().copy(layoutCandidates=listOf(BoundaryRoi(60,45,125,135)))))
        ErasePlanCache.put("${geometry.source.frameId}:${geometry.groupId}:${geometry.memberIds}:true|${ErasePlanCache.POLICY_VERSION}",inset)
        resetCanvasRecording()
        val output=OverlayRenderer.renderOverlay(source,listOf(b),bgColor=Color.TRANSPARENT,eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source))
        val sizes=RecordingCanvasFixture.textPaints.map { it.textSize }
        assertTrue("Safe 10% inset should be considered instead of the unsafe original corners",sizes.any { it<originalSize-.01f })
        assertTrue(sizes.all { it>=maxOf(8f,originalSize*.85f) })
        output.recycle();source.recycle()
    }

    @Test fun reopeningPersistedPageStillErasesInBothModesWithoutRerecognition() {
        val source=image();val b=bubble();val directory=temporary.newFolder()
        val payload=com.moe.starflow.mangaimport.translate.PageTranslationCodec.bubbleRects(listOf(b))
        val session=com.moe.starflow.mangaimport.translate.ReaderEraseSession(directory)
        assertTrue(session.commit(1,payload,listOf(b),source))
        session.clear()
        val restored=com.moe.starflow.mangaimport.translate.ReaderEraseSession(directory)
            .restore(1,payload,listOf(b.copy(originalGeometry=null)),source)
        for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser())) {
            val result=OverlayRenderer.renderOverlay(source,restored,bgColor=Color.TRANSPARENT,
                eraser=eraser,eraseContext=EraseRenderContext(source))
            val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
            assertTrue(log,log.contains("committed=1"))
            assertEquals("Restored evidence must remove ink, independently of overlay background",Color.WHITE,result.getPixel(77,100))
            assertEquals(Color.BLACK,source.getPixel(77,100))
            result.recycle()
        }
        source.recycle()
    }

    @Test fun mixedErasedAndCoveredGroupsBothDrawAfterEveryBackground() {
        val tile=image()
        val source=Bitmap.createBitmap(360,180,Bitmap.Config.ARGB_8888)
        for(y in 0 until 180)for(x in 0 until 360)source.setPixel(x,y,tile.getPixel(x%180,y))
        for(y in 45..55)for(x in 295..302)source.setPixel(x,y,Color.BLACK)
        for(y in 0 until 180)for(x in 336 until 360)source.setPixel(x,y,Color.WHITE)
        tile.recycle()
        val geo=OcrSourceGeometry.fromBoxes(360,180,listOf(
            floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f),floatArrayOf(247f,63f,290f,63f,290f,115f,247f,115f)))
        val regions=listOf(bubble().copy(translatedText="A",direction=TextDirection.HORIZONTAL,originalGeometry=geo.group(0,listOf(0))),
            bubble().copy(rect=Rect(247,63,290,115),translatedText="B",direction=TextDirection.HORIZONTAL,originalGeometry=geo.group(1,listOf(1))))
        RecordingCanvasFixture.texts.clear();RecordingCanvasFixture.operations.clear()
        val result=OverlayRenderer.renderOverlay(source,regions,mergeOverlap=false,bgColor=Color.WHITE,
            eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source))
        val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
        assertTrue(log,log.contains("committed=1") && log.contains("covered=1"))
        assertEquals(listOf("A","B"),RecordingCanvasFixture.texts.sorted())
        assertTrue("Later backgrounds must never overwrite earlier translated glyphs",
            RecordingCanvasFixture.operations.indexOfLast { it=="background" }<RecordingCanvasFixture.operations.indexOfFirst { it=="text" })
        assertEquals("Erasure and covering both obscure old ink",Color.WHITE,result.getPixel(77,100))
        assertCoverAt(257,100,Color.WHITE)
        assertEquals("Original page remains intact",Color.BLACK,source.getPixel(257,100))
        result.recycle();source.recycle()
    }

    @Test fun multipleGroupsInOneBubbleEraseTogetherWithoutRequiringRenderMerge() {
        val source=image()
        for(y in 70..105)for(x in 75..83)source.setPixel(x,y,Color.WHITE)
        for(y in 70..105)for(x in listOf(62,63,64,65,66,109,110,111,112,113))source.setPixel(x,y,Color.BLACK)
        val geo=OcrSourceGeometry.fromBoxes(180,180,listOf(
            floatArrayOf(55f,62f,82f,62f,82f,115f,55f,115f),
            floatArrayOf(100f,62f,125f,62f,125f,115f,100f,115f)))
        val bubbles=listOf(bubble().copy(rect=Rect(55,62,82,115),originalGeometry=geo.group(0,listOf(0))),
            bubble().copy(rect=Rect(100,62,125,115),originalGeometry=geo.group(1,listOf(1))))
        for(merge in listOf(false,true))for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser())) {
            val result=OverlayRenderer.renderOverlay(source,bubbles,bgColor=Color.TRANSPARENT,
                eraser=eraser,eraseContext=EraseRenderContext(source),mergeOverlap=merge)
            val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
            assertTrue(log,log.contains("committed=2"))
            assertEquals(Color.WHITE,result.getPixel(64,80));assertEquals(Color.WHITE,result.getPixel(111,80))
            result.recycle()
        }
        source.recycle()
    }

    @Test fun actualBaseMappingChangesOnlyScaledWriteMaskAndNeverOutline() {
        val source=image();val entry=ErasePagePlanner.plan(180,180,listOf(bubble()),{ roi ->
            IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        }).entries.single()
        assertTrue(entry.reason.toString(),entry.accepted)
        val writeMask=ErasePagePlanner.writeMask(entry,EraserFactory.MODE_SOLID)!!
        val target=Bitmap.createScaledBitmap(source,360,360,false).copy(Bitmap.Config.ARGB_8888,true)
        val before=pixels(target)
        val patch=EraseTargetMapping.prepare(entry,target,180,180,EraserFactory.MODE_SOLID)!!
        EraseTargetMapping.commit(target,patch)
        val after=pixels(target)
        assertNotEquals(before[150*360+155],after[150*360+155])
        for(i in after.indices) if(before[i]!=after[i]) {
            val x=(i%360)/2-entry.roi!!.left;val y=(i/360)/2-entry.roi.top
            assertTrue(x in 0 until entry.roi.width && y in 0 until entry.roi.height)
            assertEquals(1,writeMask[y*entry.roi.width+x].toInt())
            assertEquals(0,entry.protection!![y*entry.roi.width+x].toInt())
        }
    }

    @Test fun eraseSettingsDoNotInvalidateRenderedImageFingerprint() {
        val c=TranslationCacheManager.OverlayConfig()
        val base=TranslationCacheManager.overlayRenderFingerprint(c)
        assertEquals(base,TranslationCacheManager.overlayRenderFingerprint(c.copy(eraseMode=1)))
        assertEquals(base,TranslationCacheManager.overlayRenderFingerprint(c.copy(eraseMode=2)))
        assertEquals(base,TranslationCacheManager.overlayRenderFingerprint(c.copy(eraseMode=2,bubbleModel=true)))
    }

    @Test fun everyBasicStyleChangeInvalidatesTheRenderedImageFingerprint() {
        val c=TranslationCacheManager.OverlayConfig()
        val original=TranslationCacheManager.overlayRenderFingerprint(c,"font-a")
        val changed=listOf(c.copy(bgColor=Color.argb(128,255,255,255)),c.copy(bgColor=Color.BLUE),
            c.copy(textColor=Color.RED),c.copy(fontSize=30f),c.copy(autoFit=false),
            c.copy(textDirection=TextDirection.VERTICAL_LR),c.copy(horizontalAlign=TextAlign.LEFT),
            c.copy(trackingRatio=.7f),c.copy(leadingRatio=.8f),c.copy(mergeOverlap=!c.mergeOverlap))
        changed.forEach { assertNotEquals("A style-only change must not reuse stale pixels",original,
            TranslationCacheManager.overlayRenderFingerprint(it,"font-a")) }
        assertNotEquals(original,TranslationCacheManager.overlayRenderFingerprint(c,"font-b"))
    }

    @Test fun persistedStyleChangesAreRereadAndReachFallbackDrawingWithoutGeometry() {
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        val prefs=context.getSharedPreferences("erase-style-test",android.content.Context.MODE_PRIVATE)
        val manager=TranslationCacheManager(context)
        val source=image()
        for(alpha in listOf(0,64,128,200,255)) {
            val background=Color.argb(alpha,40,100,180)
            prefs.edit().clear().putInt("Manga_BG_Color",background).putInt("Manga_Text_Color",Color.RED)
                .putFloat("Manga_Font_Size",30f).putBoolean("Manga_Auto_Font_Size",false)
                .putString("Manga_Text_Direction","1").putString("manga_horizontal_align","2")
                .putInt("manga_tracking",70).putInt("manga_leading",80)
                .putBoolean("Manga_Overlap_Merge",false).putString("Manga_Erase_Mode","2").commit()
            val cfg=manager.getOverlayConfig(prefs)
            assertEquals(background,cfg.bgColor);assertEquals(Color.RED,cfg.textColor)
            assertEquals(30f,cfg.fontSize);assertFalse(cfg.autoFit)
            assertEquals(TextDirection.VERTICAL_LR,cfg.textDirection);assertEquals(TextAlign.RIGHT,cfg.horizontalAlign)
            assertEquals(.7f,cfg.trackingRatio);assertEquals(.8f,cfg.leadingRatio)
            assertFalse(cfg.mergeOverlap);assertEquals(2,cfg.eraseMode)
            resetCanvasRecording()
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(originalGeometry=null,
                translatedText="OK",direction=TextDirection.HORIZONTAL)),fontSize=cfg.fontSize,autoFit=cfg.autoFit,
                textColor=cfg.textColor,bgColor=cfg.bgColor,align=cfg.horizontalAlign,trackingRatio=cfg.trackingRatio,
                leadingRatio=cfg.leadingRatio,mergeOverlap=cfg.mergeOverlap,eraser=EraserFactory.fromMode(cfg.eraseMode))
            assertTrue(RecordingCanvasFixture.backgrounds.isNotEmpty())
            assertTrue(RecordingCanvasFixture.backgrounds.all { it.color==background })
            assertEquals("OK",RecordingCanvasFixture.texts.joinToString(""))
            RecordingCanvasFixture.textPaints.forEach {
                assertEquals("Configured text color must reach drawing",Color.RED,it.color)
                assertEquals("Fixed font size must reach drawing",30f,it.textSize,.001f)
            }
            result.recycle()
        }
        source.recycle()
    }

    @Test fun missingGeometryElsewhereInSameInteriorDoesNotJoinEraseTransaction() {
        val source=image();val first=bubble()
        val plan=ErasePagePlanner.plan(180,180,listOf(first),{ roi ->
            IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        })
        assertTrue(plan.entries.single().accepted)
        val missing=first.copy(rect=Rect(105,60,130,100),originalGeometry=null)
        val full=plan.copy(entries=plan.entries+ErasePlanEntry(1,null,null,null,EraseRefusal.MISSING_GEOMETRY))
        assertEquals(listOf(listOf(0),listOf(1)),EraseTransactions.groups(full,listOf(first,missing),listOf(listOf(0),listOf(1)),{}))
    }

    @Test fun poorDisplayContrastRequestsBackgroundInsteadOfRestoringOriginalInk() {
        assertEquals(EraseDisplayState.ERASED_NEEDS_BG,EraseReadability.decidePixels(Color.BLACK,
            intArrayOf(Color.WHITE,Color.DKGRAY)))
        assertEquals(EraseDisplayState.ERASED_NO_BG,EraseReadability.decidePixels(Color.BLACK,
            intArrayOf(Color.WHITE)))
    }

    @Test fun configuredTextAndBackgroundColorsCannotVetoProvenErasure() {
        val source=image();val before=pixels(source)
        for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser()))
        for(bg in listOf(Color.TRANSPARENT,0x40ffffff,0x80337755.toInt())) {
            resetCanvasRecording()
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(translatedText="OK",direction=TextDirection.HORIZONTAL)),
                textColor=Color.WHITE,bgColor=bg,eraser=eraser,eraseContext=EraseRenderContext(source))
            val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
            assertTrue("Display styling cannot undo pixel-proven erasure: $log",log.contains("committed=1") && log.contains("covered=0"))
            assertEquals(Color.WHITE,result.getPixel(80,90))
            assertEquals("OK",RecordingCanvasFixture.texts.joinToString(""))
            assertTrue("Erased white bubble must auto-select black text",
                RecordingCanvasFixture.textPaints.all { it.color==Color.BLACK })
            assertTrue("Erased bubbles stay transparent without drawing bg overlay",
                RecordingCanvasFixture.backgrounds.isEmpty())
            result.recycle()
        }
        assertArrayEquals(before,pixels(source));source.recycle()
    }

    @Test fun mixedPrecomputedAndRejectedGroupsNeverStackOverlayOnErasedGroup() {
        val tile=image()
        val source=Bitmap.createBitmap(360,180,Bitmap.Config.ARGB_8888)
        for(y in 0 until 180)for(x in 0 until 360)source.setPixel(x,y,tile.getPixel(x%180,y))
        for(y in 45..55)for(x in 295..302)source.setPixel(x,y,Color.BLACK)
        for(y in 0 until 180)for(x in 336 until 360)source.setPixel(x,y,Color.WHITE)
        tile.recycle()
        val geo=OcrSourceGeometry.fromBoxes(360,180,listOf(
            floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f),
            floatArrayOf(247f,63f,290f,63f,290f,115f,247f,115f)))
        val regions=listOf(
            bubble().copy(translatedText="A",direction=TextDirection.HORIZONTAL,originalGeometry=geo.group(0,listOf(0))),
            bubble().copy(rect=Rect(247,63,290,115),translatedText="OK",direction=TextDirection.HORIZONTAL,originalGeometry=geo.group(1,listOf(1)))
        )
        val plan=ErasePagePlanner.plan(360,180,regions,{ roi ->
            IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        })
        assertTrue(plan.entries[0].accepted)
        assertFalse(plan.entries[1].accepted)
        val snapshot=PersistedEraseSnapshot(
            payloadHash="p",
            pixelHash="px",
            sourceWidth=360,
            sourceHeight=180,
            eraseMode=EraserFactory.MODE_MASK,
            bubbleModel=false,
            entries=listOf(
                PersistedEraseEntry(
                    regionIndex=0,
                    reason=EraseRefusal.ACCEPTED,
                    roi=plan.entries[0].roi,
                    backgroundColor=Color.WHITE,
                    interior=plan.entries[0].interior,
                    textMask=plan.entries[0].textMask,
                    filledTextColors=IntArray(plan.entries[0].textMask!!.count { it.toInt()!=0 }) { Color.WHITE }
                ),
                PersistedEraseEntry(regionIndex=1,reason=EraseRefusal.BOUNDARY_REJECTED)
            )
        )
        resetCanvasRecording()
        val overlayBg=Color.argb(200,40,90,180)
        val out=OverlayRenderer.renderOverlay(
            original=source,
            regions=regions,
            mergeOverlap=false,
            textColor=Color.WHITE,
            bgColor=overlayBg,
            fontSize=8f,
            autoFit=false,
            eraser=OtsuMaskEraser(),
            eraseContext=EraseRenderContext(source,precomputedPlan=snapshot.toErasePagePlan())
        )
        assertEquals(Color.WHITE,out.getPixel(77,75))
        assertTrue("Erased group must remain transparent even when textColor=WHITE on WHITE",
            RecordingCanvasFixture.backgrounds.none { it.covers(80,89) })
        // Refused group covers union of OCR member box and translation layout box
        assertCoverAt(257,70,overlayBg)
        assertCoverAt(257,103,overlayBg)
        out.recycle();source.recycle()
    }

    @Test fun sameOriginalMembersAndOverlappingWriteMasksRemainAtomic() {
        val source=image();val b=bubble()
        val plan=ErasePagePlanner.plan(180,180,listOf(b,b.copy(translatedText="另一句")),{ roi ->
            IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        })
        assertEquals(listOf(listOf(0,1)),EraseTransactions.groups(plan,listOf(b,b),listOf(listOf(0),listOf(1)),{}))
        val failed=plan.copy(entries=listOf(plan.entries[0],plan.entries[1].copy(reason=EraseRefusal.PROTECTION_CROSSING,textMask=null)))
        assertEquals("The same OCR member remains indivisible even if one plan fails",listOf(listOf(0,1)),
            EraseTransactions.groups(failed,listOf(b,b),listOf(listOf(0),listOf(1)),{}))
        source.recycle()
    }

    @Test fun productionRenderingActuallyRemovesOriginalInk() {
        val source=image();val before=pixels(source)
        for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser())) for(automatic in listOf(false,true)) {
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(translatedText=".")),
                bgColor=Color.TRANSPARENT,eraser=eraser,eraseContext=EraseRenderContext(source),fontSize=8f,autoFit=automatic)
            assertTrue("${eraser.javaClass.simpleName} must remove original ink with no overlay background",
                (70..105).sumOf { y -> (75..83).count { x -> result.getPixel(x,y)==Color.WHITE } }>100)
            result.recycle()
        }
        assertArrayEquals(before,pixels(source))
    }

    @Test fun enclosedFilteredOrMissedInkAlsoErasesWhileEveryTranslationRemainsVisible() {
        for(includeInRoster in listOf(false,true)) {
            val source=image()
            for(y in 45..55) for(x in 115..122) source.setPixel(x,y,Color.BLACK)
            val quads=mutableListOf(floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f))
            if(includeInRoster)quads+=floatArrayOf(112f,42f,130f,42f,130f,58f,112f,58f)
            val geometry=OcrSourceGeometry.fromBoxes(180,180,quads).group(0,listOf(0))
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(translatedText=".",originalGeometry=geometry)),
                bgColor=Color.TRANSPARENT,fontSize=8f,autoFit=false,eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source))
            val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
            assertTrue("Independent ink must not veto the translated paragraph: $log",log.contains("committed=1"))
            assertEquals(Color.WHITE,result.getPixel(77,75))
            assertEquals("Certified same-bubble ink must not remain after REC filtering",Color.WHITE,result.getPixel(117,50))
            assertEquals("Every retained translation still reaches Canvas",".",RecordingCanvasFixture.texts.last())
            assertEquals("Display covering must not modify the borrowed source",Color.BLACK,source.getPixel(77,75))
            result.recycle();source.recycle()
        }
    }

    @Test fun ocrWhitespaceOverOutlineIsNotTextCrossingTheProtectionBand() {
        val source=image()
        val geometry=OcrSourceGeometry.fromBoxes(180,180,listOf(floatArrayOf(21f,63f,110f,63f,110f,115f,21f,115f)))
        val b=bubble().copy(originalGeometry=geometry.group(0,listOf(0)))
        val plan=ErasePagePlanner.plan(180,180,listOf(b),{ roi ->
            IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        })
        assertTrue("${plan.entries.single().reason}/${plan.entries.single().boundaryReason}",plan.entries.single().accepted)
    }

    @Test fun sampledFractionalAndLargeExportBasesMapPixelCentersOnce() {
        val source=image()
        val entry=ErasePagePlanner.plan(180,180,listOf(bubble()),{ roi ->
            IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        }).entries.single()
        for(size in listOf(90,243,720)) {
            val target=Bitmap.createScaledBitmap(source,size,size,false).copy(Bitmap.Config.ARGB_8888,true)
            val before=pixels(target)
            EraseTargetMapping.commit(target,EraseTargetMapping.prepare(entry,target,180,180,EraserFactory.MODE_MASK)!!)
            val after=pixels(target);val roi=entry.roi!!
            assertTrue(after.indices.any { before[it]!=after[it] })
            for(i in after.indices)if(before[i]!=after[i]) {
                val x=kotlin.math.floor((i%size+.5)*180/size).toInt()-roi.left
                val y=kotlin.math.floor((i/size+.5)*180/size).toInt()-roi.top
                assertEquals(1,entry.textMask!![y*roi.width+x].toInt())
            }
        }
    }

    @Test fun cancellationDuringProductionRenderNeverWritesToBorrowedSource() {
        val source=image();val before=pixels(source);var calls=0
        try {
            OverlayRenderer.renderOverlay(source,listOf(bubble()),eraser=SolidFillEraser(),
                eraseContext=EraseRenderContext(source,check={ if(++calls==30)throw java.util.concurrent.CancellationException() }))
            fail("Cancellation must escape without publishing")
        } catch(_:java.util.concurrent.CancellationException) { }
        assertArrayEquals(before,pixels(source))
        assertFalse(source.isRecycled)
    }

    @Test fun bubblePopMaskEntersPlanFromBoundaryAndErasesWithSelectedFillMethod() {
        val source = image()
        val maskBytes = ByteArray(180 * 180)
        for (y in 23..156) for (x in 23..156) maskBytes[y * 180 + x] = 1
        val maskPage = BubbleMaskPage(180, 180, maskBytes, "bubblepop-test-v1")
        for (eraser in listOf(SolidFillEraser(), OtsuMaskEraser())) {
            resetCanvasRecording()
            val out = OverlayRenderer.renderOverlay(
                original = source,
                regions = listOf(bubble().copy(translatedText = "模型译文")),
                bgColor = Color.TRANSPARENT,
                fontSize = 8f,
                autoFit = false,
                eraser = eraser,
                eraseContext = EraseRenderContext(source),
                bubbleMask = maskPage
            )
            // 气泡内原文字迹被擦成白色，且译文正常绘制
            assertEquals(Color.WHITE, out.getPixel(77, 75))
            assertEquals("模型译文", RecordingCanvasFixture.texts.joinToString(""))
            out.recycle()
        }
        source.recycle()
    }

    @Test fun bubblePopPartialCoverageRejectsBubbleErasureWhileKeepingTranslationVisible() {
        val source = image()
        val maskBytes = ByteArray(180 * 180)
        // 仅覆盖局部，低于 0.80 覆盖率门槛
        for (y in 25..70) for (x in 25..70) maskBytes[y * 180 + x] = 1
        val maskPage = BubbleMaskPage(180, 180, maskBytes, "bubblepop-low-cov")
        resetCanvasRecording()
        val out = OverlayRenderer.renderOverlay(
            original = source,
            regions = listOf(bubble().copy(translatedText = "可见译文", direction = TextDirection.HORIZONTAL)),
            bgColor = Color.WHITE,
            fontSize = 8f,
            autoFit = false,
            eraser = SolidFillEraser(),
            eraseContext = EraseRenderContext(source),
            bubbleMask = maskPage
        )
        assertEquals("可见译文", RecordingCanvasFixture.texts.joinToString(""))
        assertCoverAt(77, 103, Color.WHITE)
        out.recycle()
        source.recycle()
    }

    @Test fun bubblePopFailureFallsBackToOriginalOverlayAndNeverCallsPureAlgorithm() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val source = image()
        BubblePopRenderHelper.clearNotifiedPages()
        // 模型未下载 / 推理失败 / 掩膜为空 三种失败均返回 eraser=null, bubbleMask=null
        val failures = listOf(
            com.moe.starflow.manga.engine.BubblePopDetectResult.Unavailable,
            com.moe.starflow.manga.engine.BubblePopDetectResult.Failed(RuntimeException("ORT failure")),
            com.moe.starflow.manga.engine.BubblePopDetectResult.Empty
        )
        for ((idx, failure) in failures.withIndex()) {
            val selection = BubblePopRenderHelper.resolveFromDetectResult(
                context = ctx,
                detectResult = failure,
                regions = listOf(bubble().copy(translatedText = "回退译文")),
                eraseMode = EraserFactory.MODE_MASK,
                pageKey = "test-page-$idx"
            )
            assertNull("Model failure must fall back to raw overlay (eraser=null), never pure algorithm", selection.eraser)
            assertNull(selection.bubbleMask)

            resetCanvasRecording()
            val out = OverlayRenderer.renderOverlay(
                original = source,
                regions = listOf(bubble().copy(translatedText = "回退译文", direction = TextDirection.HORIZONTAL)),
                bgColor = Color.TRANSPARENT,
                fontSize = 8f,
                autoFit = false,
                eraser = selection.eraser,
                eraseContext = EraseRenderContext(source),
                bubbleMask = selection.bubbleMask
            )
            // 纯算法原本会把 (77, 75) 擦成白色；模型失败回退原 overlay 时绝不调用纯算法，原字黑色像素必须保持原样
            assertEquals("Pure algorithm must NOT run when BubblePop fails", Color.BLACK, out.getPixel(77, 75))
            assertEquals("Translation must remain visible on model failure", "回退译文", RecordingCanvasFixture.texts.joinToString(""))
            out.recycle()
        }
        source.recycle()
    }

    @Test fun precomputedSnapshotUsesStreamingCommitWithoutDenseArrayAcrossScales() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val source = image()
        val regions = listOf(bubble().copy(translatedText = "流式"))
        for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
            val snapshot = com.moe.starflow.manga.render.erase.EraseSnapshotPlanner.compute(
                context = ctx,
                sourceBitmap = source,
                regions = regions,
                eraseMode = mode,
                bubbleModel = false,
                payloadHash = "payload",
                pixelHash = "pixel",
                pageKey = "stream-$mode"
            )
            val plan = snapshot.toErasePagePlan()!!
            val entry = plan.entries.single()
            assertNull("toErasePagePlan must not inflate a dense IntArray per ROI", entry.precomputedFill)
            assertTrue("toErasePagePlan must mark precomputed availability for streaming commit", entry.hasPrecomputedFill)

            // 1:1 源分辨率渲染
            val out1x = OverlayRenderer.renderOverlay(
                original = source,
                regions = regions,
                bgColor = Color.TRANSPARENT,
                fontSize = 8f,
                autoFit = false,
                eraser = EraserFactory.fromMode(mode),
                eraseContext = EraseRenderContext(source, precomputedPlan = plan)
            )
            assertEquals("1x ink must be erased in mode=$mode", Color.WHITE, out1x.getPixel(77, 75))
            assertEquals("1x bubble border must remain intact", Color.BLACK, out1x.getPixel(21, 21))
            out1x.recycle()

            // 1.5x 上屏超采样放大渲染
            val outUp = OverlayRenderer.renderOverlay(
                original = source,
                regions = regions,
                bgColor = Color.TRANSPARENT,
                fontSize = 8f,
                autoFit = false,
                renderScale = 1.5f,
                eraser = EraserFactory.fromMode(mode),
                eraseContext = EraseRenderContext(source, precomputedPlan = plan)
            )
            assertEquals("1.5x ink must be erased in mode=$mode", Color.WHITE,
                outUp.getPixel((77 * 1.5f).toInt(), (75 * 1.5f).toInt()))
            outUp.recycle()

            // Webtoon 缩小采样底图映射渲染 (180 -> 90, baseScale=0.5, preserveBaseSize=true)
            val sampled = Bitmap.createScaledBitmap(source, 90, 90, false)
            val outDown = OverlayRenderer.renderOverlay(
                original = sampled,
                regions = regions.map {
                    it.copy(rect = Rect(it.rect.left / 2, it.rect.top / 2, it.rect.right / 2, it.rect.bottom / 2),
                        fontSize = it.fontSize / 2f)
                },
                bgColor = Color.TRANSPARENT,
                fontSize = 8f,
                autoFit = false,
                baseScale = 0.5f,
                preserveBaseSize = true,
                eraser = EraserFactory.fromMode(mode),
                eraseContext = EraseRenderContext(source, precomputedPlan = plan)
            )
            assertEquals("0.5x Webtoon ink must be erased in mode=$mode", Color.WHITE,
                outDown.getPixel(77 / 2, 75 / 2))
            outDown.recycle()
            sampled.recycle()
        }
        source.recycle()
    }

    @Test fun nonPrecomputedFallbackPropagatesEraseEdgeConfigToOutwardFeather() {
        val innerPaper = 0xfff5eed8.toInt()
        val ringTone = 0xffdfd4b8.toInt()
        val w = 180
        val h = 180
        val source = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            eraseColor(ringTone)
            for (y in 40..115) for (x in 40..115) setPixel(x, y, innerPaper)
            for (y in 65..95) for (x in 65..95) setPixel(x, y, 0xff101010.toInt())
        }
        val bubbleMask = ByteArray(w * h)
        for (y in 40..115) for (x in 40..115) bubbleMask[y * w + x] = 1
        val quad = floatArrayOf(62f, 62f, 98f, 62f, 98f, 98f, 62f, 98f)
        val region = TranslatedBubble(
            rect = Rect(62, 62, 98, 98),
            originalText = "原",
            translatedText = "译",
            backgroundColor = Color.WHITE,
            fontSize = 18f,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0))
        )

        val noEdgeOut = OverlayRenderer.renderOverlay(
            original = source,
            regions = listOf(region),
            bgColor = Color.TRANSPARENT,
            fontSize = 8f,
            autoFit = false,
            eraser = SolidFillEraser(),
            eraseContext = EraseRenderContext(source, edgeConfig = EraseEdgeConfig.NONE),
            bubbleMask = BubbleMaskPage(w, h, bubbleMask)
        )
        val featherOut = OverlayRenderer.renderOverlay(
            original = source,
            regions = listOf(region),
            bgColor = Color.TRANSPARENT,
            fontSize = 8f,
            autoFit = false,
            eraser = SolidFillEraser(),
            eraseContext = EraseRenderContext(source, edgeConfig = EraseEdgeConfig(expandPx = 0, featherPx = 4)),
            bubbleMask = BubbleMaskPage(w, h, bubbleMask)
        )

        assertEquals("Core ink must be 100% cleared with outward feather", innerPaper, featherOut.getPixel(80, 80))
        val noneRedAt117 = Color.red(noEdgeOut.getPixel(117, 80))
        val featherRedAt117 = Color.red(featherOut.getPixel(117, 80))
        val featherRedAt119 = Color.red(featherOut.getPixel(119, 80))
        val featherOutside124 = featherOut.getPixel(124, 80)
        assertEquals(Color.red(ringTone), noneRedAt117)
        assertTrue(
            "Fallback prepare() must apply outward feather at 1..3px outside mask ($featherRedAt117 > $featherRedAt119 > $noneRedAt117)",
            featherRedAt117 > featherRedAt119 && featherRedAt119 > noneRedAt117
        )
        assertEquals("Outside feather radius must remain untouched", ringTone, featherOutside124)

        noEdgeOut.recycle()
        featherOut.recycle()
        source.recycle()
    }

    private fun darkImage(): Bitmap = Bitmap.createBitmap(180, 180, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.WHITE)
        for (y in 20..159) for (x in 20..159) {
            setPixel(x, y, if (x < 23 || x > 156 || y < 23 || y > 156) Color.WHITE else Color.BLACK)
        }
        for (y in 70..105) for (x in 75..83) setPixel(x, y, Color.WHITE)
    }

    @Test
    fun darkBubbleErasedAutoSelectsWhiteTextInSolidAndMaskModes() {
        val source = darkImage()
        val geo = OcrSourceGeometry.fromBoxes(180, 180, listOf(floatArrayOf(67f, 63f, 110f, 63f, 110f, 115f, 67f, 115f)))
            .group(0, listOf(0))
        val regions = listOf(bubble().copy(translatedText = "OK", direction = TextDirection.HORIZONTAL, originalGeometry = geo))

        for (eraser in listOf(SolidFillEraser(), OtsuMaskEraser())) {
            resetCanvasRecording()
            val out = OverlayRenderer.renderOverlay(
                original = source,
                regions = regions,
                textColor = Color.BLACK,
                bgColor = Color.argb(240, 255, 255, 255),
                fontSize = 8f,
                autoFit = false,
                eraser = eraser,
                eraseContext = EraseRenderContext(source),
            )
            assertEquals("Dark bubble ink must be erased to black", Color.BLACK, out.getPixel(77, 75))
            assertTrue("No overlay background should cover erased dark bubble", RecordingCanvasFixture.backgrounds.isEmpty())
            assertTrue("Erased dark bubble must auto-select WHITE text even if textColor=BLACK",
                RecordingCanvasFixture.textPaints.all { it.color == Color.WHITE })
            assertTrue("Erased bubble must auto-fit instead of locking to tiny fixed 8f",
                RecordingCanvasFixture.textPaints.all { it.textSize > 10f })
            out.recycle()
        }

        // Precomputed snapshot path on dark bubble
        val plan = ErasePagePlanner.plan(180, 180, regions, { roi ->
            IntArray(roi.area).also { source.getPixels(it, 0, roi.width, roi.left, roi.top, roi.width, roi.height) }
        })
        assertTrue(plan.entries[0].accepted)
        val snapshot = PersistedEraseSnapshot(
            payloadHash = "p",
            pixelHash = "px",
            sourceWidth = 180,
            sourceHeight = 180,
            eraseMode = EraserFactory.MODE_MASK,
            bubbleModel = false,
            entries = listOf(
                PersistedEraseEntry(
                    regionIndex = 0,
                    reason = EraseRefusal.ACCEPTED,
                    roi = plan.entries[0].roi,
                    backgroundColor = Color.BLACK,
                    interior = plan.entries[0].interior,
                    textMask = plan.entries[0].textMask,
                    filledTextColors = IntArray(plan.entries[0].textMask!!.count { it.toInt() != 0 }) { Color.BLACK },
                )
            ),
        )
        resetCanvasRecording()
        val snapOut = OverlayRenderer.renderOverlay(
            original = source,
            regions = regions,
            textColor = Color.BLACK,
            bgColor = Color.argb(240, 255, 255, 255),
            fontSize = 8f,
            autoFit = false,
            eraser = OtsuMaskEraser(),
            eraseContext = EraseRenderContext(source, precomputedPlan = snapshot.toErasePagePlan()),
        )
        assertTrue("Precomputed dark bubble must also auto-select WHITE text",
            RecordingCanvasFixture.textPaints.all { it.color == Color.WHITE })
        snapOut.recycle()
        source.recycle()
    }

    @Test
    fun mixedErasedAndFallbackGroupsApplyAutoStyleToErasedAndUserStyleToFallback() {
        val tile = darkImage()
        val source = Bitmap.createBitmap(360, 180, Bitmap.Config.ARGB_8888)
        for (y in 0 until 180) for (x in 0 until 360) source.setPixel(x, y, tile.getPixel(x % 180, y))
        for (y in 45..55) for (x in 295..302) source.setPixel(x, y, Color.WHITE)
        for (y in 0 until 180) for (x in 336 until 360) source.setPixel(x, y, Color.BLACK)
        tile.recycle()

        val geo = OcrSourceGeometry.fromBoxes(
            360, 180,
            listOf(
                floatArrayOf(67f, 63f, 110f, 63f, 110f, 115f, 67f, 115f),
                floatArrayOf(247f, 63f, 290f, 63f, 290f, 115f, 247f, 115f),
            ),
        )
        val regions = listOf(
            bubble().copy(translatedText = "ER", direction = TextDirection.HORIZONTAL, originalGeometry = geo.group(0, listOf(0))),
            bubble().copy(rect = Rect(247, 63, 290, 115), translatedText = "FB", direction = TextDirection.HORIZONTAL, originalGeometry = geo.group(1, listOf(1))),
        )
        val plan = ErasePagePlanner.plan(360, 180, regions, { roi ->
            IntArray(roi.area).also { source.getPixels(it, 0, roi.width, roi.left, roi.top, roi.width, roi.height) }
        })
        assertTrue(plan.entries[0].accepted)
        assertFalse(plan.entries[1].accepted)

        resetCanvasRecording()
        val userBg = Color.argb(240, 255, 255, 255)
        val out = OverlayRenderer.renderOverlay(
            original = source,
            regions = regions,
            mergeOverlap = false,
            textColor = Color.RED,
            bgColor = userBg,
            fontSize = 30f,
            autoFit = false,
            eraser = SolidFillEraser(),
            eraseContext = EraseRenderContext(source),
        )

        val erIdx = RecordingCanvasFixture.texts.indexOf("ER")
        val fbIdx = RecordingCanvasFixture.texts.indexOf("FB")
        assertTrue(erIdx >= 0 && fbIdx >= 0)
        assertEquals("Erased dark bubble must auto-pick WHITE", Color.WHITE, RecordingCanvasFixture.textPaints[erIdx].color)
        assertEquals("Fallback bubble must keep user RED text color", Color.RED, RecordingCanvasFixture.textPaints[fbIdx].color)
        assertEquals("Fallback bubble must keep fixed user fontSize", 30f, RecordingCanvasFixture.textPaints[fbIdx].textSize, 0.01f)
        assertTrue("Erased bubble should stay without overlay bg", RecordingCanvasFixture.backgrounds.none { it.covers(80, 89) })
        assertCoverAt(257, 70, userBg)
        out.recycle()
        source.recycle()
    }
}
