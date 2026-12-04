package com.moe.starflow.mangaimport.translate

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import androidx.preference.PreferenceManager
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.data.TranslationCacheManager.OverlayMode
import com.moe.starflow.manga.render.RecordingCanvasFixture
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.mangaimport.data.ImportedManga
import com.moe.starflow.utils.TranslationExecutionMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [RecordingCanvasFixture::class])
class WebtoonTranslationRenderTest {

    private class Fixture(pageCount: Int = 6) {
        val context = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = ReaderTranslationController(
            context,
            ImportedManga(
                id = 2L,
                title = "webtoon-test",
                localRoot = "/tmp/webtoon-render-test",
                isArchive = false,
                coverPath = null,
                pageCount = pageCount,
                addedAt = 1L,
            ),
            scope,
        )
        val rows: MutableStateFlow<Map<Int, ImportedPageTranslation>> =
            ReflectionHelpers.getField(controller, "rows")
        var currentPage = 0
        var visiblePages = listOf(0)
        val notifiedPages = mutableListOf<Int>()

        init {
            TranslationExecutionMode.set(context, TranslationExecutionMode.TRANSLATE)
            controller.bind(
                loadFull = { Bitmap.createBitmap(200, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) } },
                currentPage = { currentPage },
                pageCount = { pageCount },
            )
            controller.bindWebtoonSource(
                loadWebtoon = { Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) } },
                originalWidth = { 200 },
                targetWidth = { 100 },
                isWebtoonMode = { true },
                visiblePages = { visiblePages },
                isScrollBusy = { false },
            )
            controller.onPageVisual = { notifiedPages += it }
        }
    }

    private fun translatedRow(page: Int): ImportedPageTranslation {
        val bubbles = listOf(TranslatedBubble(Rect(10, 10, 100, 80), "原文$page", "译文$page", Color.WHITE, 18f))
        return ImportedPageTranslation(
            mangaId = 2L,
            pageIndex = page,
            state = ImportedPageTranslation.STATE_SUCCESS,
            sourceText = PageTranslationCodec.sourceText(bubbles),
            translatedText = PageTranslationCodec.translatedText(bubbles),
            bubbleRects = PageTranslationCodec.bubbleRects(bubbles),
        )
    }

    private fun ocrOnlyRow(page: Int): ImportedPageTranslation {
        val bubbles = listOf(TranslatedBubble(Rect(10, 10, 100, 80), "识别原文$page", "", Color.TRANSPARENT, 18f))
        return ImportedPageTranslation(
            mangaId = 2L,
            pageIndex = page,
            state = ImportedPageTranslation.STATE_OCR,
            sourceText = PageTranslationCodec.sourceText(bubbles),
            translatedText = null,
            bubbleRects = PageTranslationCodec.bubbleRects(bubbles),
        )
    }

    private suspend fun invokeRenderWebtoonInto(
        controller: ReaderTranslationController,
        page: Int,
        bubbles: List<TranslatedBubble>,
        mode: OverlayMode,
        fullSource: Bitmap,
        payload: Any?,
    ) {
        val payloadClass = Class.forName("com.moe.starflow.mangaimport.translate.ReaderTranslationController\$RenderPayload")
        val method = ReaderTranslationController::class.java.getDeclaredMethod(
            "renderWebtoonInto",
            Int::class.javaPrimitiveType,
            List::class.java,
            OverlayMode::class.java,
            Bitmap::class.java,
            TranslationCacheManager.OverlayConfig::class.java,
            DetEngine::class.java,
            payloadClass,
            com.moe.starflow.manga.render.erase.PersistedEraseSnapshot::class.java,
            String::class.java,
            Continuation::class.java,
        ).apply { isAccessible = true }
        val context = RuntimeEnvironment.getApplication()
        val cfg = TranslationCacheManager(context)
            .getOverlayConfig(PreferenceManager.getDefaultSharedPreferences(context))
        suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
            method.invoke(controller, page, bubbles, mode, fullSource, cfg, DetEngine.PP_OCR_V6, payload, null, null, cont)
        }
    }

    @Test
    fun renderWebtoonInto_populatesCacheAndSupportsPerPageTriState() = runBlocking {
        val f = Fixture()
        val full = Bitmap.createBitmap(200, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            val row = translatedRow(1)
            f.currentPage = 0
            f.visiblePages = listOf(0, 1)
            f.rows.value = mapOf(1 to row)
            val bubbles = PageTranslationCodec.fromRow(row, 18f, Color.WHITE)!!
            val payloadMethod = ReaderTranslationController::class.java
                .getDeclaredMethod("payloadOf", Int::class.javaPrimitiveType).apply { isAccessible = true }
            val payload = payloadMethod.invoke(f.controller, 1)

            invokeRenderWebtoonInto(f.controller, 1, bubbles, OverlayMode.TRANSLATED, full, payload)
            val translatedBmp = f.controller.webtoonCachedBitmap(1)
            assertNotNull("刚完成翻译的 Webtoon 可见页必须直接命中 webtoonLru", translatedBmp)

            // 三态 1：TRANSLATED → PLAIN（纯原图，返回 null，不驱逐缓存）
            f.controller.cycleVisual(1)
            assertEquals(OverlayMode.PLAIN, f.controller.currentVisual(1))
            assertNull("切回纯原图态后 webtoonCachedBitmap 返回 null", f.controller.webtoonCachedBitmap(1))

            // 三态 2：PLAIN → ORIGINAL（自动预热渲染原文气泡覆盖层，独立缓存不与译文冲突）
            f.controller.cycleVisual(1)
            assertEquals(OverlayMode.ORIGINAL, f.controller.currentVisual(1))
            var waited = 0
            while (f.controller.webtoonCachedBitmap(1) == null && waited < 3000) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20)
                waited += 20
            }
            val originalBmp = f.controller.webtoonCachedBitmap(1)
            assertNotNull("切到原文态后必须异步渲染并命中 webtoonLru", originalBmp)
            assertTrue("原文态与译文态缓存应为独立位图", originalBmp !== translatedBmp)

            // 三态 3：ORIGINAL → TRANSLATED（秒回先前缓存的译文位图）
            f.controller.cycleVisual(1)
            assertEquals(OverlayMode.TRANSLATED, f.controller.currentVisual(1))
            assertSame("切回译文态秒回原缓存位图，无需重渲", translatedBmp, f.controller.webtoonCachedBitmap(1))
        } finally {
            full.recycle()
            f.scope.cancel()
        }
    }

    @Test
    fun prewarmWebtoon_coversOcrOnlyRowsAndVisiblePagesOutsideRadius() = runBlocking {
        val f = Fixture(pageCount = 8)
        try {
            TranslationExecutionMode.set(f.context, TranslationExecutionMode.OCR_ONLY)
            f.currentPage = 1
            // 第 5 页超出 center(1)+radius(2)=3，但位于屏幕可见列表内
            f.visiblePages = listOf(0, 1, 2, 3, 4, 5)
            f.rows.value = mapOf(5 to ocrOnlyRow(5))

            f.controller.prewarmWebtoon(center = 1, radius = 2)
            var waited = 0
            while ((f.controller.webtoonCachedBitmap(5) == null || 5 !in f.notifiedPages) && waited < 3000) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20)
                waited += 20
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertNotNull("仅 OCR 模式下 Webtoon 预热必须覆盖可见页并命中缓存", f.controller.webtoonCachedBitmap(5))
            assertTrue("预热完成后应按单页触发 onPageVisual", 5 in f.notifiedPages)

            // 切回普通翻译模式且尚未翻译时，与分页模式一致继续展示 OCR 原文态；
            // 一旦该页完成翻译升级为 STATE_SUCCESS（默认 TRANSLATED），不得复用旧 ORIGINAL 缓存冒充译文
            TranslationExecutionMode.set(f.context, TranslationExecutionMode.TRANSLATE)
            assertEquals(OverlayMode.ORIGINAL, f.controller.currentVisual(5))
            f.rows.value = mapOf(5 to translatedRow(5))
            assertEquals(OverlayMode.TRANSLATED, f.controller.currentVisual(5))
            assertNull("升级为已翻译行后不得误用 ORIGINAL 缓存", f.controller.webtoonCachedBitmap(5))
        } finally {
            TranslationExecutionMode.set(f.context, TranslationExecutionMode.TRANSLATE)
            f.scope.cancel()
        }
    }

    @Test
    fun pageTranslationCodec_fromOcrRowRebuildsOriginalBubblesWithoutTranslation() {
        val row = ocrOnlyRow(0)
        assertNull("fromRow 继续严格要求译文非空", PageTranslationCodec.fromRow(row, 18f, Color.WHITE))
        val ocrBubbles = PageTranslationCodec.fromOcrRow(row, 18f, Color.WHITE)
        assertNotNull(ocrBubbles)
        assertEquals(1, ocrBubbles!!.size)
        assertEquals("识别原文0", ocrBubbles[0].originalText)
    }

    @Test
    fun webtoonPartialSlot_servesFirstBatchDuringTranslatingAndClearsOnCacheClear() {
        val f = Fixture()
        val partialBmp = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        try {
            f.rows.value = mapOf(
                0 to ImportedPageTranslation(
                    mangaId = 2L,
                    pageIndex = 0,
                    state = ImportedPageTranslation.STATE_TRANSLATING,
                    sourceText = null,
                    translatedText = null,
                    bubbleRects = null,
                )
            )
            val baseSigMethod = ReaderTranslationController::class.java
                .getDeclaredMethod("baseSig", Int::class.javaPrimitiveType).apply { isAccessible = true }
            val sig = baseSigMethod.invoke(f.controller, 0) as String
            val putPartialMethod = ReaderTranslationController::class.java.getDeclaredMethod(
                "putWebtoonPartial",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                Bitmap::class.java,
            ).apply { isAccessible = true }
            putPartialMethod.invoke(f.controller, 0, 100, sig, partialBmp)

            assertSame(
                "Webtoon 翻译中应通过单槽半成品缓存立即展示首批译图",
                partialBmp,
                f.controller.webtoonCachedBitmap(0),
            )
            f.controller.clearWebtoonCache()
            assertNull("清缓存后必须释放 Webtoon 单槽半成品", f.controller.webtoonCachedBitmap(0))
        } finally {
            partialBmp.recycle()
            f.scope.cancel()
        }
    }

    @Test
    fun groupByProximity_withBubbleMask_neverSplitsSameBubbleAcrossBatches() {
        val w = 300
        val h = 400
        val mask = ByteArray(w * h)
        // 单个竖长气泡 (x=80..220, y=40..360)
        for (y in 40..360) for (x in 80..220) mask[y * w + x] = 1
        val bp = com.moe.starflow.manga.render.erase.BubbleMaskPage(w, h, mask)
        // 气泡顶部与底部两行文字纵距 240px（dy*5 = 1200 >> 250，无掩膜时会被拆成两簇）
        val lines = listOf(
            Rect(100, 50, 200, 76),
            Rect(100, 316, 200, 342),
        )
        val groups = com.moe.starflow.manga.merge.MangaSpatialGrouping.groupByProximity(
            lines, { it }, "test-bp", bp
        )
        assertEquals("同一 BubblePop 气泡内的文字行在分批聚类时不得被劈开", 1, groups.size)
    }
}
