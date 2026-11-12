package com.moe.starflow.manga.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.manga.types.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(shadows=[RecordingCanvasFixture::class])
class EnhancedEraseRenderTest {
    private fun image()=Bitmap.createBitmap(180,180,Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.GRAY)
        for(y in 20..159) for(x in 20..159) setPixel(x,y,if(x<23||x>156||y<23||y>156) Color.BLACK else Color.WHITE)
        for(y in 70..105) for(x in 75..83) setPixel(x,y,Color.BLACK)
    }
    private fun bubble()=TranslatedBubble(Rect(67,63,110,115),"原文","译文",Color.WHITE,20f,
        originalGeometry=OcrSourceGeometry.fromBoxes(180,180,listOf(floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f))).group(0,listOf(0)))
    private fun pixels(b:Bitmap)=IntArray(b.width*b.height).also { b.getPixels(it,0,b.width,0,0,b.width,b.height) }

    @Test fun disabledErasureIgnoresContextAndPreservesOldPixels() {
        val source=image(); val b=listOf(bubble())
        val old=OverlayRenderer.renderOverlay(source,b)
        val result=OverlayRenderer.renderOverlay(source,b,eraseContext=EraseRenderContext(source))
        assertArrayEquals(pixels(old),pixels(result))
    }

    @Test fun missingOrPartialGeometryNeverUsesOldEllipseFallback() {
        val source=image();val before=pixels(source)
        for(context in listOf(null,EraseRenderContext(source),EraseRenderContext(source,complete=false))) {
            RecordingCanvasFixture.texts.clear()
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(originalGeometry=null,
                translatedText="OK",direction=TextDirection.HORIZONTAL)),eraser=SolidFillEraser(),eraseContext=context,bgColor=Color.TRANSPARENT)
            assertEquals("Missing/partial geometry must not hide translation","OK",RecordingCanvasFixture.texts.joinToString(""))
            assertEquals("Original ink must be covered even without erasure permission",Color.WHITE,result.getPixel(77,100))
            assertEquals("Fallback must stay local",Color.BLACK,result.getPixel(21,90))
            result.recycle()
        }
        assertArrayEquals(before,pixels(source));source.recycle()
    }

    @Test fun refusedErasureShowsTranslationAndCoversOriginalBeyondShortTextLayout() {
        for(background in listOf(Color.TRANSPARENT,Color.argb(200,255,255,255),Color.WHITE)) {
            val source=image()
            for(y in 45..55)for(x in 115..122)source.setPixel(x,y,Color.BLACK)
            val before=pixels(source)
            for(eraser in listOf(SolidFillEraser(),OtsuMaskEraser())) {
                RecordingCanvasFixture.texts.clear()
                val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(translatedText="OK",direction=TextDirection.HORIZONTAL)),bgColor=background,
                    fontSize=8f,autoFit=false,
                    eraser=eraser,eraseContext=EraseRenderContext(source))
                assertEquals("A rejected erase plan must still draw translation","OK",RecordingCanvasFixture.texts.joinToString(""))
                assertEquals("Short text layout must not expose bottom original ink",Color.WHITE,result.getPixel(77,103))
                assertEquals("Unknown ink outside the cover must survive",Color.BLACK,result.getPixel(118,48))
                assertEquals(Color.BLACK,result.getPixel(21,90))
                result.recycle()
            }
            assertArrayEquals(before,pixels(source))
            source.recycle()
        }
    }

    @Test fun fallbackChoosesOpaqueContrastForActualTextColor() {
        val source=image()
        for((text,bg,want) in listOf(Triple(Color.BLACK,Color.BLACK,Color.WHITE),Triple(Color.WHITE,Color.WHITE,Color.BLACK),
            Triple(Color.BLACK,Color.TRANSPARENT,Color.WHITE))) {
            RecordingCanvasFixture.texts.clear()
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(originalGeometry=null,
                translatedText="OK",direction=TextDirection.HORIZONTAL)),eraser=SolidFillEraser(),bgColor=bg,textColor=text)
            assertEquals("Fallback must obscure source ink and contrast with text",want,result.getPixel(77,100))
            assertEquals("OK",RecordingCanvasFixture.texts.joinToString(""))
            result.recycle()
        }
        source.recycle()
    }

    @Test fun mixedErasedAndCoveredGroupsBothDrawAfterEveryBackground() {
        val tile=image()
        val source=Bitmap.createBitmap(360,180,Bitmap.Config.ARGB_8888)
        for(y in 0 until 180)for(x in 0 until 360)source.setPixel(x,y,tile.getPixel(x%180,y))
        for(y in 45..55)for(x in 295..302)source.setPixel(x,y,Color.BLACK)
        tile.recycle()
        val geo=OcrSourceGeometry.fromBoxes(360,180,listOf(
            floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f),floatArrayOf(247f,63f,290f,63f,290f,115f,247f,115f)))
        val regions=listOf(bubble().copy(translatedText="A",direction=TextDirection.HORIZONTAL,originalGeometry=geo.group(0,listOf(0))),
            bubble().copy(rect=Rect(247,63,290,115),translatedText="B",direction=TextDirection.HORIZONTAL,originalGeometry=geo.group(1,listOf(1))))
        RecordingCanvasFixture.texts.clear();RecordingCanvasFixture.operations.clear()
        val result=OverlayRenderer.renderOverlay(source,regions,mergeOverlap=false,bgColor=Color.TRANSPARENT,
            eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source))
        val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
        assertTrue(log,log.contains("committed=1") && log.contains("covered=1"))
        assertEquals(listOf("A","B"),RecordingCanvasFixture.texts.sorted())
        assertTrue("Later backgrounds must never overwrite earlier translated glyphs",
            RecordingCanvasFixture.operations.indexOfLast { it=="background" }<RecordingCanvasFixture.operations.indexOfFirst { it=="text" })
        assertEquals("Erasure and covering both obscure old ink",Color.WHITE,result.getPixel(77,100))
        assertEquals(Color.WHITE,result.getPixel(257,100))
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

    @Test fun actualBaseMappingChangesOnlyScaledTextMaskAndNeverOutline() {
        val source=image();val entry=ErasePagePlanner.plan(180,180,listOf(bubble()),{ roi ->
            IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        }).entries.single()
        assertTrue(entry.reason.toString(),entry.accepted)
        val target=Bitmap.createScaledBitmap(source,360,360,false).copy(Bitmap.Config.ARGB_8888,true)
        val before=pixels(target)
        val patch=EraseTargetMapping.prepare(entry,target,180,180,EraserFactory.MODE_SOLID)!!
        EraseTargetMapping.commit(target,patch)
        val after=pixels(target)
        assertNotEquals(before[150*360+155],after[150*360+155])
        for(i in after.indices) if(before[i]!=after[i]) {
            val x=(i%360)/2-entry.roi!!.left;val y=(i/360)/2-entry.roi.top
            assertTrue(x in 0 until entry.roi.width && y in 0 until entry.roi.height)
            assertEquals(1,entry.textMask!![y*entry.roi.width+x].toInt())
            assertEquals(0,entry.protection!![y*entry.roi.width+x].toInt())
        }
    }

    @Test fun eraseModeChangesRenderFingerprint() {
        val c=TranslationCacheManager.OverlayConfig()
        assertNotEquals(TranslationCacheManager.overlayRenderFingerprint(c),TranslationCacheManager.overlayRenderFingerprint(c.copy(eraseMode=1)))
    }

    @Test fun missingGeometryInsideAcceptedBubbleJoinsRefusalTransaction() {
        val source=image();val first=bubble()
        val plan=ErasePagePlanner.plan(180,180,listOf(first),{ roi ->
            IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        })
        assertTrue(plan.entries.single().accepted)
        val missing=first.copy(rect=Rect(105,60,130,100),originalGeometry=null)
        val full=plan.copy(entries=plan.entries+ErasePlanEntry(1,null,null,null,EraseRefusal.MISSING_GEOMETRY))
        assertEquals(listOf(listOf(0,1)),EraseTransactions.groups(full,listOf(first,missing),listOf(listOf(0),listOf(1)),{}))
    }

    @Test fun readabilityRequiresAllActualProcessedBackgroundPixels() {
        assertEquals(EraseDisplayState.NOT_ERASED,EraseReadability.decidePixels(Color.BLACK,
            intArrayOf(Color.WHITE,Color.DKGRAY),Color.TRANSPARENT))
        assertEquals(EraseDisplayState.ERASED_NEEDS_BG,EraseReadability.decidePixels(Color.BLACK,
            intArrayOf(Color.WHITE,Color.DKGRAY),Color.WHITE))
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

    @Test fun untranslatedRealDetectionAndUnknownInkStillPreventErasure() {
        for(includeInRoster in listOf(false,true)) {
            val source=image()
            for(y in 45..55) for(x in 115..122) source.setPixel(x,y,Color.BLACK)
            val quads=mutableListOf(floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f))
            if(includeInRoster)quads+=floatArrayOf(112f,42f,130f,42f,130f,58f,112f,58f)
            val geometry=OcrSourceGeometry.fromBoxes(180,180,quads).group(0,listOf(0))
            val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(translatedText=".",originalGeometry=geometry)),
                bgColor=Color.TRANSPARENT,fontSize=8f,autoFit=false,eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source))
            val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
            assertTrue("Untranslated ink must veto erasure, independently of display covering: $log",log.contains("committed=0"))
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
}
