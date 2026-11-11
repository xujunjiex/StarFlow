package com.moe.starflow.mangaimport.translate

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.manga.types.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReaderEraseSessionTest {
    private fun source() = Bitmap.createBitmap(20,20,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
    private fun bubble() = TranslatedBubble(Rect(3,3,12,15),"原文","译文",Color.WHITE,
        originalGeometry=OcrSourceGeometry.fromBoxes(20,20,listOf(floatArrayOf(3f,3f,12f,3f,12f,15f,3f,15f))).group(0,listOf(0)))

    @Test fun exactPayloadAndPixelsReattachButColdSessionDoesNot() {
        val store=ReaderEraseSession();val image=source();val bubbles=listOf(bubble())
        store.commit(1,"payload-a",bubbles,image)
        assertSame(bubbles[0].originalGeometry,store.restore(1,"payload-a",listOf(bubbles[0].copy(originalGeometry=null)),image)[0].originalGeometry)
        assertNull(ReaderEraseSession().restore(1,"payload-a",bubbles,image)[0].originalGeometry)
        assertNull(store.restore(1,"payload-b",bubbles,image)[0].originalGeometry)
        image.setPixel(0,0,Color.BLACK)
        assertNull(store.restore(1,"payload-a",bubbles,image)[0].originalGeometry)
    }

    @Test fun newOcrAndCancellationNeverReattachOldPayload() {
        val store=ReaderEraseSession();val image=source();val bubbles=listOf(bubble())
        store.commit(1,"old",bubbles,image)
        store.invalidate(1)
        assertNull(store.restore(1,"old",bubbles,image)[0].originalGeometry)
        store.commit(1,"new",listOf(bubble()),image)
        assertNull(store.restore(1,"old",bubbles,image)[0].originalGeometry)
        store.clear()
        assertNull(store.restore(1,"new",bubbles,image)[0].originalGeometry)
    }

    @Test fun lateCommitCannotReviveAnInvalidatedOcrGeneration() {
        val store=ReaderEraseSession();val image=source();val old=store.begin(1)
        store.invalidate(1)
        assertFalse(store.commit(1,"late",listOf(bubble()),image,old))
        assertNull(store.restore(1,"late",listOf(bubble()),image)[0].originalGeometry)
        val next=store.begin(1)
        assertTrue(store.commit(1,"new",listOf(bubble()),image,next))
        store.clear()
        assertFalse(store.commit(1,"late",listOf(bubble()),image,next))
    }
}
