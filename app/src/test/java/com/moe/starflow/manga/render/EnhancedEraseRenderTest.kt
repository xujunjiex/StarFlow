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

@RunWith(RobolectricTestRunner::class)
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
        val source=image();val b=listOf(bubble().copy(originalGeometry=null))
        val ordinary=OverlayRenderer.renderOverlay(source,b)
        val result=OverlayRenderer.renderOverlay(source,b,eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source))
        assertArrayEquals(pixels(ordinary),pixels(result))
        val partial=OverlayRenderer.renderOverlay(source,listOf(bubble()),eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source,complete=false))
        val baseline=OverlayRenderer.renderOverlay(source,listOf(bubble()))
        assertArrayEquals(pixels(baseline),pixels(partial))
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
        val result=OverlayRenderer.renderOverlay(source,listOf(bubble().copy(translatedText=".")),
            eraser=SolidFillEraser(),eraseContext=EraseRenderContext(source),fontSize=8f,autoFit=false)
        assertTrue((70..105).sumOf { y -> (75..83).count { x -> result.getPixel(x,y)==Color.WHITE } }>100)
        assertArrayEquals(before,pixels(source))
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
