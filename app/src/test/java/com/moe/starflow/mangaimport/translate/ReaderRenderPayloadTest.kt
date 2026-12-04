package com.moe.starflow.mangaimport.translate

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.data.TranslationCacheManager.OverlayMode
import com.moe.starflow.manga.render.RecordingCanvasFixture
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.mangaimport.data.ImportedManga
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

@RunWith(RobolectricTestRunner::class)
@Config(shadows=[RecordingCanvasFixture::class])
class ReaderRenderPayloadTest {
    private suspend fun renderInto(controller:ReaderTranslationController,bubbles:List<TranslatedBubble>,mode:OverlayMode,base:Bitmap) {
        val payloadClass=Class.forName("com.moe.starflow.mangaimport.translate.ReaderTranslationController\$RenderPayload")
        val method=ReaderTranslationController::class.java.getDeclaredMethod("renderInto",Int::class.javaPrimitiveType,
            List::class.java,OverlayMode::class.java,Bitmap::class.java,TranslationCacheManager.OverlayConfig::class.java,
            DetEngine::class.java,com.moe.starflow.manga.render.erase.PersistedEraseSnapshot::class.java,
            String::class.java,payloadClass,Continuation::class.java).apply { isAccessible=true }
        val context=RuntimeEnvironment.getApplication()
        val config=TranslationCacheManager(context).getOverlayConfig(androidx.preference.PreferenceManager.getDefaultSharedPreferences(context))
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
            method.invoke(controller,0,bubbles,mode,base,config,DetEngine.PP_OCR_V6,null,null,null,continuation)
        }
    }
    private fun row(separate:Boolean):ImportedPageTranslation {
        val bubbles=if(separate)listOf(
            TranslatedBubble(Rect(20,20,60,90),"原甲","译甲",Color.WHITE,20f),
            TranslatedBubble(Rect(80,20,120,90),"原乙","译乙",Color.WHITE,20f))
        else listOf(TranslatedBubble(Rect(20,20,120,90),"原甲原乙","译甲译乙",Color.WHITE,20f))
        return ImportedPageTranslation(1,0,ImportedPageTranslation.STATE_SUCCESS,
            PageTranslationCodec.sourceText(bubbles),PageTranslationCodec.translatedText(bubbles),PageTranslationCodec.bubbleRects(bubbles))
    }
    private class Fixture {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val controller=ReaderTranslationController(RuntimeEnvironment.getApplication(),
            ImportedManga(id=1L,title="test",localRoot="/tmp/render-payload",isArchive=false,coverPath=null,pageCount=1,addedAt=1L),scope)
        val rows:MutableStateFlow<Map<Int,ImportedPageTranslation>> = ReflectionHelpers.getField(controller,"rows")
        init {
            controller.bind({ Bitmap.createBitmap(160,140,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) } },{0},{1})
        }
    }
    @Test fun ocrOnlyOriginalRenderMatchesThePersistedNullTranslationPayload()=runBlocking {
        val f=Fixture()
        val originals=listOf(TranslatedBubble(Rect(20,20,120,90),"识别原文","",Color.TRANSPARENT,20f))
        val source=Bitmap.createBitmap(160,140,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            f.rows.value=mapOf(0 to ImportedPageTranslation(1,0,ImportedPageTranslation.STATE_OCR,
                PageTranslationCodec.sourceText(originals),null,PageTranslationCodec.bubbleRects(originals)))
            renderInto(f.controller,originals,OverlayMode.ORIGINAL,source)
            assertNotNull("OCR-only rows persist null translation, not numbered empty strings",f.controller.cachedDisplayBitmap(0))
        } finally { source.recycle();f.scope.cancel() }
    }
    @Test fun finalTranslatedRenderBecomesAvailableWhenItsExactPayloadIsPublished()=runBlocking {
        val f=Fixture()
        val source=Bitmap.createBitmap(160,140,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            f.rows.value=mapOf(0 to row(false))
            val next=row(true)
            val bubbles=PageTranslationCodec.fromRow(next,20f,Color.WHITE)!!
            renderInto(f.controller,bubbles,OverlayMode.TRANSLATED,source)
            assertNull("A not-yet-published payload cannot replace the current page",f.controller.cachedDisplayBitmap(0))
            f.rows.value=mapOf(0 to next)
            val committed=f.controller.cachedDisplayBitmap(0)
            assertNotNull("The final row must reuse the prepared render",committed)
            assertSame(committed,f.controller.visualBitmap(0,OverlayMode.TRANSLATED))
        } finally { source.recycle();f.scope.cancel() }
    }
    @Test fun newPayloadCannotReuseOldOriginalWhileCancellationKeepsTheSamePayloadVisible()=runBlocking {
        val f=Fixture()
        try {
            val old=row(false)
            f.rows.value=mapOf(0 to old)
            val rendered=f.controller.visualBitmap(0,OverlayMode.ORIGINAL)!!
            f.controller.cycleVisual(0) // TRANSLATED -> PLAIN
            f.controller.cycleVisual(0) // PLAIN -> ORIGINAL
            assertSame(rendered,f.controller.cachedDisplayBitmap(0))
            for(state in listOf(ImportedPageTranslation.STATE_TRANSLATING,ImportedPageTranslation.STATE_IDLE,ImportedPageTranslation.STATE_FAILED)) {
                f.rows.value=mapOf(0 to old.copy(state=state))
                assertSame("State-only changes retain the last complete payload",rendered,f.controller.cachedDisplayBitmap(0))
            }
            f.rows.value=mapOf(0 to row(true))
            assertNull("New grouping must not display the old original bitmap",f.controller.cachedDisplayBitmap(0))
            val updated=f.controller.visualBitmap(0,OverlayMode.ORIGINAL)!!
            assertNotSame(rendered,updated)
            assertFalse("A displayed old bitmap is borrowed and must not be recycled",rendered.isRecycled)
            assertSame(updated,f.controller.cachedDisplayBitmap(0))
        } finally { f.scope.cancel() }
    }
    @Test fun lateOriginalRenderIsDiscardedWhenThePagePayloadChanges()=runBlocking {
        val f=Fixture()
        val entered=CountDownLatch(1)
        val resume=CountDownLatch(1)
        val first=AtomicBoolean(true)
        try {
            f.rows.value=mapOf(0 to row(false))
            f.controller.bind({
                if(first.getAndSet(false)) {
                    entered.countDown()
                    check(resume.await(15,TimeUnit.SECONDS))
                }
                Bitmap.createBitmap(160,140,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            },{0},{1})
            val late=async(Dispatchers.Default) { f.controller.visualBitmap(0,OverlayMode.ORIGINAL) }
            assertTrue(entered.await(15,TimeUnit.SECONDS))
            f.rows.value=mapOf(0 to row(true))
            val current=f.controller.visualBitmap(0,OverlayMode.ORIGINAL)!!
            resume.countDown()
            assertNull("A stale original cannot be returned or republished",late.await())
            assertSame(current,f.controller.visualBitmap(0,OverlayMode.ORIGINAL))
        } finally { resume.countDown();f.scope.cancel() }
    }
}
