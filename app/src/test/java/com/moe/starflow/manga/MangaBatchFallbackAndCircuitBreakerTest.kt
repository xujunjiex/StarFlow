package com.moe.starflow.manga

import android.graphics.Rect
import com.moe.starflow.manga.config.MangaPageRequestMode
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * 验证：
 * 1) 单页 PER_BUBBLE 模式逐气泡实时推送 onPartialBubbles，且能正确剥离模型带回的 `[1] `；
 * 2) 多页合批（translateMultiPageBatch）正常时合并为 1 次请求并准确拆回各页；
 * 3) 多页合批遇 HTTP 400 内容审核拦截 → 触发降级通知 → 拆单页各试 1 次 → 违规页再拆逐气泡救回正常气泡并记录 PartialFailureInfo；
 * 4) 连续 3 次超时/5xx 或 1 次 401 致命鉴权错误立即熔断，不再继续无意义重试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MangaBatchFallbackAndCircuitBreakerTest {

    private fun bubble(text: String, top: Int) = BubbleRegion(
        rect = Rect(0, top, 120, top + 40),
        texts = listOf(text),
        fontSize = 22f,
        direction = TextDirection.HORIZONTAL,
    )

    private class ScriptedAiTranslator(
        private val handler: (String) -> TranslationResult,
    ) : TranslationTextAPI {
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        override val supportsNumberedBatch: Boolean get() = true
        override val supportsMultiPageBatch: Boolean get() = true
        override val effectiveEngineName: String get() = "OpenAITranslation"

        override fun getTranslation(
            text: String,
            sourceLanguage: String,
            targetLanguage: String,
            callback: (TranslationResult) -> Unit,
        ) {
            calls += text
            callback(handler(text))
        }

        override fun cancelTranslation() {}
        override fun release() {}
    }

    private fun echoNumbered(text: String): TranslationResult.Success {
        val lines = text.lines().filter { it.isNotBlank() }
        val reply = lines.mapIndexed { idx, line ->
            val clean = line.replaceFirst(Regex("""^\[\d+]\s*"""), "")
            "[${idx + 1}] 译:$clean"
        }.joinToString("\n")
        return TranslationResult.Success(reply)
    }

    @Test
    fun perBubbleMode_emitsLivePartialBubblesAndSendsOneRequestPerBubble() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val translator = ScriptedAiTranslator { text ->
            // 模拟 OpenAI MANGA 续写模式在单气泡响应里带回前导 `[1] `
            TranslationResult.Success("[1] 译:$text")
        }
        val partialCounts = java.util.Collections.synchronizedList(mutableListOf<Int>())

        val out = TranslateUtils.translateBubbles(
            translator = translator,
            bubbles = (1..4).map { bubble("B$it", it * 40) },
            sourceLang = "en",
            targetLang = "zh",
            prefs = CustomPreference.getInstance(app),
            onPartialBubbles = { list -> partialCounts += list.size },
            requestMode = MangaPageRequestMode.PER_BUBBLE,
        )

        assertEquals("逐气泡模式应对 4 个气泡发出 4 次独立请求", 4, translator.calls.size)
        assertEquals(listOf("译:B1", "译:B2", "译:B3", "译:B4"), out.map { it.translatedText })
        assertTrue("逐气泡模式必须实时回调 onPartialBubbles，至少包含首次与末次：$partialCounts", partialCounts.isNotEmpty() && partialCounts.last() == 4)
    }

    @Test
    fun multiPageBatch_mergesThreePagesIntoSingleRequest() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val translator = ScriptedAiTranslator { text -> echoNumbered(text) }

        val pages = listOf(
            TranslateUtils.PageBubbleInput(0, listOf(bubble("P0_A", 0), bubble("P0_B", 50))),
            TranslateUtils.PageBubbleInput(1, listOf(bubble("P1_A", 0), bubble("P1_B", 50), bubble("P1_C", 100))),
            TranslateUtils.PageBubbleInput(2, listOf(bubble("P2_A", 0))),
        )
        val outcomes = TranslateUtils.translateMultiPageBatch(
            translator = translator,
            pages = pages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = CustomPreference.getInstance(app),
        )

        assertEquals("3 页合批应只发 1 次 AI 请求", 1, translator.calls.size)
        assertEquals(listOf("译:P0_A", "译:P0_B"), outcomes[0].translated.map { it.translatedText })
        assertEquals(listOf("译:P1_A", "译:P1_B", "译:P1_C"), outcomes[1].translated.map { it.translatedText })
        assertEquals(listOf("译:P2_A"), outcomes[2].translated.map { it.translatedText })
    }

    @Test
    fun multiPageBatch_onContentFilter_degradesToSinglePageThenPerBubbleAndNotifies() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val translator = ScriptedAiTranslator { text ->
            if (text.contains("SENSITIVE")) {
                TranslationResult.Error(IOException("HTTP 400：Output data may contain inappropriate content."))
            } else {
                echoNumbered(text)
            }
        }
        val notices = mutableListOf<String>()
        val pages = listOf(
            TranslateUtils.PageBubbleInput(0, listOf(bubble("CLEAN_0A", 0), bubble("CLEAN_0B", 50))),
            TranslateUtils.PageBubbleInput(1, listOf(bubble("CLEAN_1A", 0), bubble("SENSITIVE_1B", 50), bubble("CLEAN_1C", 100))),
        )

        val outcomes = TranslateUtils.translateMultiPageBatch(
            translator = translator,
            pages = pages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = CustomPreference.getInstance(app),
            onDegradeNotice = { notices += it },
        )

        // 请求序列：1 次合批(400) + 1 次 P0 单页(成功) + 1 次 P1 单页(400) + 3 次 P1 逐气泡(2成1败) = 6 次
        assertEquals(6, translator.calls.size)
        assertEquals(listOf("译:CLEAN_0A", "译:CLEAN_0B"), outcomes[0].translated.map { it.translatedText })
        assertNull(outcomes[0].partialFailure)
        assertEquals(listOf("译:CLEAN_1A", "译:CLEAN_1C"), outcomes[1].translated.map { it.translatedText })
        assertNotNull("P1 应记录 1 条被拦截的气泡统计", outcomes[1].partialFailure)
        assertEquals(1, outcomes[1].partialFailure!!.failedCount)
        assertEquals("应产生 2 条降级状态栏提示（多页→单页、单页→逐气泡）", 2, notices.size)
    }

    @Test
    fun multiPageBatch_tripsCircuitBreakerAfterThreeConsecutiveTimeouts() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val translator = ScriptedAiTranslator {
            TranslationResult.Error(IOException("HTTP 504 request timed out"))
        }
        val notices = mutableListOf<String>()
        val pages = (0..4).map { idx ->
            TranslateUtils.PageBubbleInput(idx, listOf(bubble("P${idx}_A", 0), bubble("P${idx}_B", 50)))
        }

        val outcomes = TranslateUtils.translateMultiPageBatch(
            translator = translator,
            pages = pages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = CustomPreference.getInstance(app),
            circuitBreaker = TranslationCircuitBreaker(maxConsecutiveFailures = 3),
            onDegradeNotice = { notices += it },
        )

        // 1 次 5 页合批失败(streak=1) → 拆单页：P0 失败(streak=2) → P1 失败(streak=3，触发熔断!) → P2/P3/P4 直接中断不再发请求！
        assertEquals("达到连续 3 次超时后必须立刻熔断，总请求数应恒为 3 次", 3, translator.calls.size)
        assertTrue("全部 5 页应标记失败而非卡住", outcomes.all { it.error != null })
        assertTrue("熔断时必须触发状态栏提示：$notices", notices.size >= 2)
    }

    @Test
    fun multiPageBatch_tripsImmediatelyOnFatalAuthErrorWithoutSplitting() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val translator = ScriptedAiTranslator {
            TranslationResult.Error(IOException("HTTP 401 unauthorized invalid_api_key"))
        }
        val notices = mutableListOf<String>()
        val pages = (0..2).map { idx ->
            TranslateUtils.PageBubbleInput(idx, listOf(bubble("P${idx}_A", 0)))
        }

        val outcomes = TranslateUtils.translateMultiPageBatch(
            translator = translator,
            pages = pages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = CustomPreference.getInstance(app),
            onDegradeNotice = { notices += it },
        )

        assertEquals("401 致命鉴权错误应 1 次即熔断，绝不拆批重试", 1, translator.calls.size)
        assertTrue(outcomes.all { it.error != null })
        assertEquals(1, notices.size)
    }

    @Test
    fun batchFallbackModes_respectOffSinglePageAndOnePageLock() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val sp = androidx.preference.PreferenceManager.getDefaultSharedPreferences(app)
        val prefs = CustomPreference.getInstance(app)

        // 1) fallbackMode = OFF：多页合并遇审核拦截直接失败，不拆单页也不拆气泡
        val offTranslator = ScriptedAiTranslator { text ->
            if (text.contains("SENSITIVE")) {
                TranslationResult.Error(IOException("HTTP 400: Output data may contain inappropriate content"))
            } else {
                TranslationResult.Success("[1] 正常")
            }
        }
        val pages = listOf(
            TranslateUtils.PageBubbleInput(0, listOf(bubble("SAFE_0", 0))),
            TranslateUtils.PageBubbleInput(1, listOf(bubble("SENSITIVE", 0), bubble("SAFE_1", 60))),
        )
        val offOutcomes = TranslateUtils.translateMultiPageBatch(
            translator = offTranslator,
            pages = pages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = prefs,
            fallbackMode = com.moe.starflow.manga.config.MangaBatchFallbackMode.OFF,
        )
        assertEquals("关闭自动降级时失败只发 1 次请求，不拆单页", 1, offTranslator.calls.size)
        assertTrue("关闭自动降级时整批各页均标记失败", offOutcomes.all { it.error != null })

        // 2) fallbackMode = SINGLE_PAGE：多页失败拆单页（P0 成功、P1 单页遇 400 直接失败，不再拆逐气泡）
        val singleTranslator = ScriptedAiTranslator { text ->
            if (text.contains("SENSITIVE")) {
                TranslationResult.Error(IOException("HTTP 400: Output data may contain inappropriate content"))
            } else {
                TranslationResult.Success("[1] 正常")
            }
        }
        val singleOutcomes = TranslateUtils.translateMultiPageBatch(
            translator = singleTranslator,
            pages = pages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = prefs,
            fallbackMode = com.moe.starflow.manga.config.MangaBatchFallbackMode.SINGLE_PAGE,
        )
        // 1 次 2 页合批失败 + 2 次单页（P0 成功、P1 失败后不拆逐气泡）= 3 次请求
        assertEquals("仅拆单页策略应发 3 次请求，不对 P1 再拆逐气泡", 3, singleTranslator.calls.size)
        assertEquals(null, singleOutcomes[0].error)
        assertEquals(1, singleOutcomes[0].translated.size)
        assertTrue("仅拆单页策略下 P1 遇 400 应直接失败", singleOutcomes[1].error != null)

        // 3) 策略门控：batchPages = 1 时 effectiveBatchFallbackMode 强制为 OFF；> 1 页时才生效
        com.moe.starflow.manga.config.MangaRequestPolicy.setBatchFallbackMode(
            sp,
            com.moe.starflow.manga.config.MangaBatchFallbackMode.PER_BUBBLE,
        )
        com.moe.starflow.manga.config.MangaRequestPolicy.setBatchPages(sp, 1)
        assertEquals(
            com.moe.starflow.manga.config.MangaBatchFallbackMode.OFF,
            com.moe.starflow.manga.config.MangaRequestPolicy.effectiveBatchFallbackMode(sp, singleTranslator),
        )
        com.moe.starflow.manga.config.MangaRequestPolicy.setBatchPages(sp, 3)
        assertEquals(
            com.moe.starflow.manga.config.MangaBatchFallbackMode.PER_BUBBLE,
            com.moe.starflow.manga.config.MangaRequestPolicy.effectiveBatchFallbackMode(sp, singleTranslator),
        )
    }

    @Test
    fun singleBubbleAndPartialParsing_handlesZhipuJsonAndPrefillOmittedNumberOne() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val prefs = CustomPreference.getInstance(app)

        // 1) 智谱 JSON 模式单气泡回复必须解包出真实译文，不能直接渲染原始 JSON
        val zhipuTranslator = ScriptedAiTranslator { _ ->
            TranslationResult.Success("""{"translations":["你好世界"]}""")
        }
        val singleOut = TranslateUtils.translateBubbles(
            translator = zhipuTranslator,
            bubbles = listOf(bubble("Hello world", 0)),
            sourceLang = "en",
            targetLang = "zh",
            prefs = prefs,
            requestMode = com.moe.starflow.manga.config.MangaPageRequestMode.PER_BUBBLE,
        )
        assertEquals(listOf("你好世界"), singleOut.map { it.translatedText })

        // 2) 续写 prefill 吞掉 [1] 时，流式解析在 [2] 出现后应立刻吐出第 1 条译文
        assertEquals(
            listOf(1 to "第一句"),
            TranslateUtils.parseNumberedTranslationsPartial("第一句\n[2] 第二", expectedCount = 2),
        )
        assertEquals(
            listOf(1 to "第一句", 2 to "第二句"),
            TranslateUtils.parseNumberedTranslationsPartial("第一句\n[2] 第二句\n[3] 第", expectedCount = 3),
        )
        // 模型输出多余前言 + [1] 时仍保持保守返回空，防止把前言误渲染到气泡 #1
        assertEquals(
            emptyList<Pair<Int, String>>(),
            TranslateUtils.parseNumberedTranslationsPartial("好的译文如下：\n[1] 第一句\n[2] 第二", expectedCount = 2),
        )
    }

    @Test
    fun multiPageBatch_malformedJsonTriggersFallback_andEnglishNoModelIsFatal() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val prefs = CustomPreference.getInstance(app)

        // 1) 英文 "No model selected" 必须归类为 FATAL（1 次即熔断）
        assertEquals(
            TranslationCircuitBreaker.ErrorKind.FATAL,
            TranslationCircuitBreaker.classify(IllegalStateException("No model selected")),
        )

        // 2) 多页合并拿到残缺 JSON 时不能静默写空译文，必须触发单页降级
        val translator = ScriptedAiTranslator { text ->
            if (text.contains("[2]")) {
                TranslationResult.Success("""{"translations": ["broken""")
            } else {
                TranslationResult.Success("""{"translations": ["正常译文"]}""")
            }
        }
        val pages = listOf(
            TranslateUtils.PageBubbleInput(0, listOf(bubble("A", 0))),
            TranslateUtils.PageBubbleInput(1, listOf(bubble("B", 0))),
        )
        val outcomes = TranslateUtils.translateMultiPageBatch(
            translator = translator,
            pages = pages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = prefs,
            fallbackMode = com.moe.starflow.manga.config.MangaBatchFallbackMode.SINGLE_PAGE,
        )
        assertEquals("残缺 JSON 应触发拆单页重试（1 次合批 + 2 次单页 = 3 次）", 3, translator.calls.size)
        assertTrue("拆单页后 2 页均应成功恢复", outcomes.all { it.error == null && it.translated.single().translatedText == "正常译文" })
    }

    @Test
    fun singlePagePerBubbleDegradeNotice_usesChapterDisplayPageNumber() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val prefs = CustomPreference.getInstance(app)
        val notices = mutableListOf<String>()
        val translator = ScriptedAiTranslator { text ->
            if (text.contains("[2]")) {
                TranslationResult.Error(IOException("HTTP 400: Output data may contain inappropriate content"))
            } else {
                TranslationResult.Success("正常译文")
            }
        }
        // pageIndex=42（全书第 43 页），但属于第 2 章第 3 页（displayPageNumber=3）
        val pages = listOf(
            TranslateUtils.PageBubbleInput(
                pageIndex = 42,
                bubbles = listOf(bubble("SAFE_A", 0), bubble("SAFE_B", 60)),
                displayPageNumber = 3,
            )
        )
        TranslateUtils.translateMultiPageBatch(
            translator = translator,
            pages = pages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = prefs,
            fallbackMode = com.moe.starflow.manga.config.MangaBatchFallbackMode.PER_BUBBLE,
            onDegradeNotice = { notices += it },
        )
        assertTrue("降级提示应包含章内页码 P3 而非全书 P43：$notices", notices.any { it.contains("P3") && !it.contains("P43") })
    }

    @Test
    fun multiPageDegrade_runsBoundedTwoParallelOnContentFilter_andStaysSerialOnRateLimit() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val prefs = CustomPreference.getInstance(app)

        // 1) 400 内容审核拦截 + 关上下文：拆单页重试应受控 2 并发（maxInFlight == 2 且不超过 2）
        val filterInFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val filterMax = java.util.concurrent.atomic.AtomicInteger(0)
        val twoSingleStarted = java.util.concurrent.CountDownLatch(2)
        val filterTranslator = object : TranslationTextAPI {
            override val supportsNumberedBatch = true
            override val supportsMultiPageBatch = true
            override fun getTranslation(text: String, sourceLanguage: String, targetLanguage: String, callback: (TranslationResult) -> Unit) {
                if (text.contains("[2]")) {
                    callback(TranslationResult.Error(IOException("HTTP 400: Output data may contain inappropriate content")))
                    return
                }
                Thread {
                    val cur = filterInFlight.incrementAndGet()
                    filterMax.accumulateAndGet(cur, Math::max)
                    twoSingleStarted.countDown()
                    twoSingleStarted.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
                    Thread.sleep(30)
                    filterInFlight.decrementAndGet()
                    callback(TranslationResult.Success("[1] 恢复译文"))
                }.start()
            }
            override fun cancelTranslation() {}
            override fun release() {}
        }
        val threePages = listOf(
            TranslateUtils.PageBubbleInput(0, listOf(bubble("P0", 0))),
            TranslateUtils.PageBubbleInput(1, listOf(bubble("P1", 0))),
            TranslateUtils.PageBubbleInput(2, listOf(bubble("P2", 0))),
        )
        val filterOut = TranslateUtils.translateMultiPageBatch(
            translator = filterTranslator,
            pages = threePages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = prefs,
            forceContext = false,
            fallbackMode = com.moe.starflow.manga.config.MangaBatchFallbackMode.SINGLE_PAGE,
        )
        assertTrue("3 页均应恢复成功", filterOut.all { it.error == null && it.translated.single().translatedText == "恢复译文" })
        assertEquals("审核拦截拆单页应保持受控 2 并发（既提速又不超上限）", 2, filterMax.get())

        // 2) 429 限流：拆单页必须保持严格串行（maxInFlight == 1）避免限流雪崩
        val rateInFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val rateMax = java.util.concurrent.atomic.AtomicInteger(0)
        val rateTranslator = object : TranslationTextAPI {
            override val supportsNumberedBatch = true
            override val supportsMultiPageBatch = true
            override fun getTranslation(text: String, sourceLanguage: String, targetLanguage: String, callback: (TranslationResult) -> Unit) {
                if (text.contains("[2]")) {
                    callback(TranslationResult.Error(IOException("HTTP 429 Too Many Requests")))
                    return
                }
                Thread {
                    val cur = rateInFlight.incrementAndGet()
                    rateMax.accumulateAndGet(cur, Math::max)
                    Thread.sleep(50)
                    rateInFlight.decrementAndGet()
                    callback(TranslationResult.Success("[1] 串行恢复"))
                }.start()
            }
            override fun cancelTranslation() {}
            override fun release() {}
        }
        val rateOut = TranslateUtils.translateMultiPageBatch(
            translator = rateTranslator,
            pages = threePages,
            sourceLang = "en",
            targetLang = "zh",
            prefs = prefs,
            forceContext = false,
            fallbackMode = com.moe.starflow.manga.config.MangaBatchFallbackMode.SINGLE_PAGE,
        )
        assertTrue(rateOut.all { it.error == null })
        assertEquals("429 限流拆单页必须保持串行防止雪崩", 1, rateMax.get())
    }
}
