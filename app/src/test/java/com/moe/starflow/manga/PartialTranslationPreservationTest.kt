package com.moe.starflow.manga

import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.data.TranslationCacheUtils
import com.moe.starflow.manga.config.MangaPageRequestMode
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.mangaimport.translate.PageTranslationCodec
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * 覆盖「部分翻译结果保留（STATE_PARTIAL）与气泡级失败标记」核心行为：
 * 1) TranslatedBubble.failed 经 TranslationCacheUtils / PageTranslationCodec 序列化与反序列化完整往返；
 * 2) SSE 流式中途报错时抢救所有已闭合的完整气泡（丢弃半截尾部），并通过 PartialTranslationException 带出失败气泡；
 * 3) SSE 在产生首个完整气泡前失败时，保留全部 OCR 气泡为 failed=true 以便「跳过 OCR 直接重翻」；
 * 4) 逐气泡降级模式返回成功气泡，同时在 PartialFailureInfo.failedBubbles 中精确回传失败气泡坐标与原文。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PartialTranslationPreservationTest {

    private fun bubble(text: String, top: Int) = BubbleRegion(
        rect = Rect(10, top, 140, top + 40),
        texts = listOf(text),
        fontSize = 20f,
        direction = TextDirection.HORIZONTAL,
    )

    private class StreamingFailingTranslator(
        private val chunks: List<String>,
        private val failure: Exception,
    ) : TranslationTextAPI {
        override val supportsNumberedBatch: Boolean get() = true
        override val supportsMultiPageBatch: Boolean get() = true
        override val effectiveEngineName: String get() = "OpenAITranslation"

        override fun getTranslation(
            text: String,
            sourceLanguage: String,
            targetLanguage: String,
            callback: (TranslationResult) -> Unit,
        ) {
            callback(TranslationResult.Error(failure))
        }

        override fun getTranslationStreaming(
            text: String,
            sourceLanguage: String,
            targetLanguage: String,
            onPhase: (String) -> Unit,
            onPartial: (String) -> Unit,
            callback: (TranslationResult) -> Unit,
        ) {
            val acc = StringBuilder()
            for (c in chunks) {
                acc.append(c)
                onPartial(acc.toString())
            }
            callback(TranslationResult.Error(failure))
        }

        override fun cancelTranslation() {}
        override fun release() {}
    }

    private class SelectiveFailingTranslator(
        private val badSubstring: String,
    ) : TranslationTextAPI {
        override val supportsNumberedBatch: Boolean get() = true
        override val effectiveEngineName: String get() = "OpenAITranslation"

        override fun getTranslation(
            text: String,
            sourceLanguage: String,
            targetLanguage: String,
            callback: (TranslationResult) -> Unit,
        ) {
            if (text.contains(badSubstring)) {
                callback(TranslationResult.Error(IOException("HTTP 400 data_inspection_failed")))
            } else {
                val clean = text.replaceFirst(Regex("""^\[\d+]\s*"""), "").trim()
                callback(TranslationResult.Success("[1] 译:$clean"))
            }
        }

        override fun cancelTranslation() {}
        override fun release() {}
    }

    @Test
    fun bubbleFailedFlag_roundTripsThroughCacheUtilsAndCodec() {
        assertTrue(ImportedPageTranslation.hasTranslatedOverlay(ImportedPageTranslation.STATE_SUCCESS))
        assertTrue(ImportedPageTranslation.hasTranslatedOverlay(ImportedPageTranslation.STATE_PARTIAL))
        assertFalse(ImportedPageTranslation.hasTranslatedOverlay(ImportedPageTranslation.STATE_FAILED))
        assertTrue(ImportedPageTranslation.isFailedOrPartial(ImportedPageTranslation.STATE_PARTIAL))
        assertTrue(ImportedPageTranslation.isFailedOrPartial(ImportedPageTranslation.STATE_FAILED))
        assertFalse(ImportedPageTranslation.isFailedOrPartial(ImportedPageTranslation.STATE_SUCCESS))

        val input = listOf(
            TranslatedBubble(
                rect = Rect(10, 20, 100, 60),
                originalText = "おはよう",
                translatedText = "早上好",
                backgroundColor = Color.TRANSPARENT,
                fontSize = 18f,
                direction = TextDirection.VERTICAL_RL,
                failed = false,
            ),
            TranslatedBubble(
                rect = Rect(120, 20, 220, 80),
                originalText = "問題文",
                translatedText = "",
                backgroundColor = Color.TRANSPARENT,
                fontSize = 20f,
                direction = TextDirection.HORIZONTAL,
                failed = true,
            ),
        )

        val row = ImportedPageTranslation(
            mangaId = 1L,
            pageIndex = 0,
            state = ImportedPageTranslation.STATE_PARTIAL,
            sourceText = PageTranslationCodec.sourceText(input),
            translatedText = PageTranslationCodec.translatedText(input),
            bubbleRects = PageTranslationCodec.bubbleRects(input),
            failCode = "PARTIAL_FAILURE",
            failMessage = "已保留 1/2 个气泡译文，1 个失败",
        )

        val rebuilt = PageTranslationCodec.fromRow(row, 16f, Color.WHITE)
        assertNotNull(rebuilt)
        assertEquals(2, rebuilt!!.size)
        assertFalse(rebuilt[0].failed)
        assertEquals("早上好", rebuilt[0].translatedText)
        assertEquals("おはよう", rebuilt[0].originalText)
        assertTrue(rebuilt[1].failed)
        assertEquals("", rebuilt[1].translatedText)
        assertEquals("問題文", rebuilt[1].originalText)
        assertEquals(Rect(120, 20, 220, 80), rebuilt[1].rect)

        // JSON 解析也保留 failed 标记
        val entries = TranslationCacheUtils.parseBubbleEntriesJson(row.bubbleRects, 16f)
        assertEquals(2, entries.size)
        assertFalse(entries[0].failed)
        assertTrue(entries[1].failed)
    }

    @Test
    fun sseMidStreamFailure_salvagesCompleteBubblesAndMarksRemainingFailed() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val translator = StreamingFailingTranslator(
            chunks = listOf("[1] 你好\n", "[2] 世界\n", "[3] 截断未完"),
            failure = IOException("HTTP 400 data_inspection_failed"),
        )
        val bubbles = listOf(
            bubble("Hello", 0),
            bubble("World", 50),
            bubble("Forbidden", 100),
        )

        var caught: TranslateUtils.PartialTranslationException? = null
        try {
            TranslateUtils.translateBubbles(
                translator = translator,
                bubbles = bubbles,
                sourceLang = "en",
                targetLang = "zh",
                prefs = CustomPreference.getInstance(app),
                requestMode = MangaPageRequestMode.WHOLE_PAGE,
            )
        } catch (e: TranslateUtils.PartialTranslationException) {
            caught = e
        }

        assertNotNull("SSE 中途报错应抛出 PartialTranslationException 并抢救已闭合气泡", caught)
        val ex = caught!!
        assertEquals("前两个已闭合气泡应被抢救", 2, ex.succeededBubbles.size)
        assertEquals("你好", ex.succeededBubbles[0].translatedText)
        assertEquals("世界", ex.succeededBubbles[1].translatedText)
        assertTrue(ex.succeededBubbles.none { it.failed })

        assertEquals("第 3 个未闭合/失败气泡应记入 failedBubbles", 1, ex.failedBubbles.size)
        assertTrue(ex.failedBubbles[0].failed)
        assertEquals("", ex.failedBubbles[0].translatedText)
        assertEquals("Forbidden", ex.failedBubbles[0].originalText)
        assertEquals(Rect(10, 100, 140, 140), ex.failedBubbles[0].rect)
        assertTrue(ex.sampleError.contains("data_inspection_failed"))
    }

    @Test
    fun sseFailureBeforeAnyCompleteBubble_preservesAllOcrRegionsAsFailed() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val translator = StreamingFailingTranslator(
            chunks = listOf("[1] 才吐了半句"),
            failure = IOException("HTTP 502 Bad Gateway"),
        )
        val bubbles = listOf(bubble("A", 0), bubble("B", 50), bubble("C", 100))

        var caught: TranslateUtils.PartialTranslationException? = null
        try {
            TranslateUtils.translateBubbles(
                translator = translator,
                bubbles = bubbles,
                sourceLang = "en",
                targetLang = "zh",
                prefs = CustomPreference.getInstance(app),
                requestMode = MangaPageRequestMode.WHOLE_PAGE,
            )
        } catch (e: TranslateUtils.PartialTranslationException) {
            caught = e
        }

        assertNotNull(caught)
        assertTrue("未闭合的唯一气泡不得当成完整译文", caught!!.succeededBubbles.isEmpty())
        assertEquals("全部 3 个 OCR 气泡应保留为 failed=true 供免 OCR 重试", 3, caught.failedBubbles.size)
        assertTrue(caught.failedBubbles.all { it.failed && it.translatedText.isEmpty() })
        assertEquals(listOf("A", "B", "C"), caught.failedBubbles.map { it.originalText })
    }

    @Test
    fun perBubbleModePartialFailure_reportsFailedBubblesWhileReturningSucceededOnly() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val translator = SelectiveFailingTranslator(badSubstring = "BAD")
        val bubbles = listOf(
            bubble("OK1", 0),
            bubble("BAD_TEXT", 50),
            bubble("OK2", 100),
        )
        var reported: TranslateUtils.PartialFailureInfo? = null

        val out = TranslateUtils.translateBubbles(
            translator = translator,
            bubbles = bubbles,
            sourceLang = "en",
            targetLang = "zh",
            prefs = CustomPreference.getInstance(app),
            onPartialFailure = { reported = it },
            requestMode = MangaPageRequestMode.PER_BUBBLE,
        )

        assertEquals("主返回值仍保持仅包含成功气泡的向后兼容契约", 2, out.size)
        assertEquals(listOf("译:OK1", "译:OK2"), out.map { it.translatedText })
        assertNotNull(reported)
        assertEquals(1, reported!!.failedCount)
        assertEquals(1, reported!!.failedBubbles.size)
        assertTrue(reported!!.failedBubbles[0].failed)
        assertEquals("BAD_TEXT", reported!!.failedBubbles[0].originalText)
        assertEquals("", reported!!.failedBubbles[0].translatedText)
    }
}
