package com.moe.starflow.manga.pipeline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.preference.PreferenceManager
import com.moe.starflow.manga.config.MangaPageRequestMode
import com.moe.starflow.manga.engine.PPOcrV5Engine
import com.moe.starflow.manga.state.RegionCacheManager
import com.moe.starflow.manga.types.CroppedBubble
import com.moe.starflow.manga.types.CroppedTextLine
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.OcrEngine
import com.moe.starflow.manga.types.RecResult
import com.moe.starflow.manga.types.TextBlockInfo
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.translate.ContextAwareTranslation
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.widget.BallStateManager
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import translationapi.openaitranslation.OpenAITranslation
import java.io.IOException
import java.util.LinkedList
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 覆盖三项核心提速能力：
 * 1) OpenAI SSE 流式解析（逐片回调、非流式 JSON 兼容兜底、流内错误传播）；
 * 2) SPLIT_TWO 在关闭 AI 上下文时两批 API 并发飞行，开启上下文时才串行传前文；
 * 3) PER_BUBBLE 下 RT-DETR+MangaOcr 与 PP-OCRv6 真正「边 OCR 边并发发请求」。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MangaStreamingPipelineAndSseTest {

    @Before
    fun setUpMain() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDownMain() {
        Dispatchers.resetMain()
    }

    private fun appContext(): Context = RuntimeEnvironment.getApplication()
    private fun pageBitmap(): Bitmap = Bitmap.createBitmap(1000, 1400, Bitmap.Config.ARGB_8888)

    private fun makeHost(translator: TranslationTextAPI): TestHost = TestHost(appContext(), translator)

    private class TestHost(
        override val context: Context,
        override val translator: TranslationTextAPI?,
    ) : BatchPipelineHost {
        private val cache = RegionCacheManager()
        private val history = LinkedList<Pair<String, String>>()
        val partialRenders = CopyOnWriteArrayList<List<TranslatedBubble>>()
        val batchResults = CopyOnWriteArrayList<List<TranslatedBubble>>()
        val progressResIds = CopyOnWriteArrayList<Int>()
        val parallelUpdates = CopyOnWriteArrayList<Pair<String?, String?>>()

        override suspend fun ensureEnginesReady(det: DetEngine, ocr: OcrEngine) {}
        override fun textCache(): RegionCacheManager = cache
        override fun contextHistory(): LinkedList<Pair<String, String>> = history
        override fun isCancelled(): Boolean = false
        override fun onProgress(textRes: Int) { progressResIds += textRes }
        override fun onParallelProgress(ocrText: String?, translateText: String?) {
            parallelUpdates += ocrText to translateText
        }
        override fun onBallState(state: BallStateManager.State) {}
        override fun onToast(text: String, long: Boolean) {}
        override fun onError(text: String) {}
        override fun onPartialRender(bubbles: List<TranslatedBubble>) {
            partialRenders += bubbles
        }
        override suspend fun onBatchResult(bubbles: List<TranslatedBubble>) {
            batchResults += bubbles
        }
    }

    // ───────────────────────── 1. OpenAI SSE 流式解析 ─────────────────────────

    @Test
    fun openAiSseStream_parsesChunksEmitsPartialsAndSupportsJsonFallback() {
        val api = OpenAITranslation(
            apiKey = "test-key",
            baseUrl = "https://example.com/v1",
            model = "qwen3.8-flash",
            systemPrompt = "translate",
            userPrompt = "usesourcetext",
            appContext = appContext(),
        )

        // 1) 标准 OpenAI SSE 多分片流
        val ssePayload = buildString {
            appendLine(": keepalive")
            appendLine("""data: {"choices":[{"delta":{"role":"assistant"}}]}""")
            appendLine("""data: {"choices":[{"delta":{"content":"[1] 你好\n"}}]}""")
            appendLine("""data: {"choices":[{"delta":{"content":"[2] 世界"}}]}""")
            appendLine("data: [DONE]")
        }
        val partials = mutableListOf<String>()
        val result = api.parseSseStream(
            source = Buffer().writeUtf8(ssePayload),
            onPartial = { partials += it },
        )
        assertEquals("[1] 你好\n[2] 世界", result)
        assertEquals(listOf("[1] 你好\n", "[1] 你好\n[2] 世界"), partials)

        // 2) 中转站忽略 stream=true 直接吐普通 JSON（即使 Content-Type 不是 application/json）
        val plainJson = """{"choices":[{"message":{"content":"[1] 兼容结果"}}]}"""
        val fallback = api.parseSseStream(source = Buffer().writeUtf8(plainJson))
        assertEquals("[1] 兼容结果", fallback)

        // 3) 流中返回 error 对象必须抛出 IOException
        val errSse = """data: {"error":{"type":"content_filter","message":"blocked"}}""" + "\n"
        var threw = false
        try {
            api.parseSseStream(source = Buffer().writeUtf8(errSse))
        } catch (e: IOException) {
            threw = e.message?.contains("blocked") == true
        }
        assertTrue("SSE 错误分片应抛出带错误信息的 IOException", threw)
    }

    // ───────────────────────── 2. SPLIT_TWO 并行 / 上下文串行 ─────────────────────────

    @Test
    fun splitTwo_withoutContext_runsSecondApiConcurrentlyBeforeFirstFinishes() = runBlocking(Dispatchers.Default) {
        val ctx = appContext()
        val customPrefs = CustomPreference.getInstance(ctx)
        customPrefs.setBoolean("game_context_enabled", false)

        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStartedBeforeFirstDone = CompletableDeferred<Boolean>()
        val callIndex = AtomicInteger(0)

        val translator = object : TranslationTextAPI, ContextAwareTranslation {
            override val supportsNumberedBatch: Boolean get() = true
            override val supportsMultiPageBatch: Boolean get() = true
            override fun updateContext(history: List<Pair<String, String>>, enabled: Boolean, budgetTokens: Int) {}
            override fun getTranslation(
                text: String,
                sourceLanguage: String,
                targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) {
                val n = callIndex.incrementAndGet()
                Thread {
                    if (n == 1) {
                        firstStarted.complete(Unit)
                        runBlocking { releaseFirst.await() }
                    } else if (n == 2) {
                        // 第 1 批尚未被放行时第 2 批就已发出，说明两批 API 真正并行
                        secondStartedBeforeFirstDone.complete(!releaseFirst.isCompleted)
                        releaseFirst.complete(Unit)
                    }
                    val reply = text.lines().filter { it.isNotBlank() }.mapIndexed { idx, line ->
                        "[${idx + 1}] 译:${line.replaceFirst(Regex("""^\[\d+]\s*"""), "")}"
                    }.joinToString("\n")
                    callback(TranslationResult.Success(reply))
                }.start()
            }
            override fun cancelTranslation() {}
            override fun release() {}
        }

        val ops = object : BatchOcrOps {
            override fun resolveRecLangV5(ctx: Context, lang: String) = PPOcrV5Engine.RecLang.JA to null
            override suspend fun detectLinesV5(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
            override suspend fun detectLinesV6(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
            override suspend fun detectBubblesRTDetr(bmp: Bitmap, keepTextFree: Boolean): List<CroppedBubble> =
                (0 until 6).map { i ->
                    CroppedBubble(
                        croppedBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888),
                        rect = Rect(10, i * 220, 120, i * 220 + 60),
                        classId = 1,
                        confidence = 0.95f,
                    )
                }
            override suspend fun recognizeV5(ctx: Context, crops: List<Bitmap>, lang: PPOcrV5Engine.RecLang) = emptyList<RecResult>()
            override suspend fun recognizeV6(ctx: Context, crops: List<Bitmap>) = emptyList<RecResult>()
            override suspend fun recognizeCroppedBubbles(
                crops: List<CroppedBubble>,
                lang: String,
                rtDirection: TextDirection,
            ): List<TextBlockInfo> = crops.mapIndexed { idx, b ->
                b.croppedBitmap.recycle()
                TextBlockInfo("BUBBLE_${b.rect.top}_$idx", b.rect, null, isVertical = true)
            }
        }

        val cfg = BatchPipelineConfig(
            detEngine = DetEngine.RT_DETR_V2,
            ocrEngine = OcrEngine.MangaOcr,
            sourceLang = "ja",
            targetLang = "zh",
            textDirection = TextDirection.VERTICAL_RL,
            keepTextFree = true,
            prefs = CustomPreference.getInstance(ctx),
            incrementalEnabled = true,
            isAutoTranslating = false,
            pageRequestMode = MangaPageRequestMode.SPLIT_TWO,
        )

        val outcome = withTimeout(5_000) {
            IncrementalBatchPipeline(makeHost(translator), this, cfg, ops).run(pageBitmap())
        }
        assertTrue(outcome is BatchOutcome.Handled)
        assertEquals(6, (outcome as BatchOutcome.Handled).translated.size)
        assertTrue("关闭上下文时第 2 批 API 必须在第 1 批返回前就并发发出", secondStartedBeforeFirstDone.await())
    }

    @Test
    fun splitTwo_withContextEnabled_waitsForFirstBatchAndInjectsContext() = runBlocking(Dispatchers.Default) {
        val ctx = appContext()
        val customPrefs = CustomPreference.getInstance(ctx)
        customPrefs.setBoolean("game_context_enabled", true)

        val observedContextSizes = CopyOnWriteArrayList<Int>()
        val translator = object : TranslationTextAPI, ContextAwareTranslation {
            @Volatile private var lastHistorySize = 0
            override val supportsNumberedBatch: Boolean get() = true
            override val supportsMultiPageBatch: Boolean get() = true
            override fun updateContext(history: List<Pair<String, String>>, enabled: Boolean, budgetTokens: Int) {
                lastHistorySize = if (enabled) history.size else 0
            }
            override fun getTranslation(
                text: String,
                sourceLanguage: String,
                targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) {
                observedContextSizes += lastHistorySize
                val reply = text.lines().filter { it.isNotBlank() }.mapIndexed { idx, line ->
                    "[${idx + 1}] 译:${line.replaceFirst(Regex("""^\[\d+]\s*"""), "")}"
                }.joinToString("\n")
                callback(TranslationResult.Success(reply))
            }
            override fun cancelTranslation() {}
            override fun release() {}
        }

        val ops = object : BatchOcrOps {
            override fun resolveRecLangV5(ctx: Context, lang: String) = PPOcrV5Engine.RecLang.JA to null
            override suspend fun detectLinesV5(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
            override suspend fun detectLinesV6(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
            override suspend fun detectBubblesRTDetr(bmp: Bitmap, keepTextFree: Boolean): List<CroppedBubble> =
                (0 until 6).map { i ->
                    CroppedBubble(
                        croppedBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888),
                        rect = Rect(10, i * 220, 120, i * 220 + 60),
                        classId = 1,
                        confidence = 0.95f,
                    )
                }
            override suspend fun recognizeV5(ctx: Context, crops: List<Bitmap>, lang: PPOcrV5Engine.RecLang) = emptyList<RecResult>()
            override suspend fun recognizeV6(ctx: Context, crops: List<Bitmap>) = emptyList<RecResult>()
            override suspend fun recognizeCroppedBubbles(
                crops: List<CroppedBubble>,
                lang: String,
                rtDirection: TextDirection,
            ): List<TextBlockInfo> = crops.mapIndexed { idx, b ->
                b.croppedBitmap.recycle()
                TextBlockInfo("CTX_${b.rect.top}_$idx", b.rect, null, isVertical = true)
            }
        }

        val host = makeHost(translator)
        val cfg = BatchPipelineConfig(
            detEngine = DetEngine.RT_DETR_V2,
            ocrEngine = OcrEngine.MangaOcr,
            sourceLang = "ja",
            targetLang = "zh",
            textDirection = TextDirection.VERTICAL_RL,
            keepTextFree = true,
            prefs = CustomPreference.getInstance(ctx),
            incrementalEnabled = true,
            isAutoTranslating = false,
            pageRequestMode = MangaPageRequestMode.SPLIT_TWO,
        )

        val outcome = IncrementalBatchPipeline(host, this, cfg, ops).run(pageBitmap())
        assertTrue(outcome is BatchOutcome.Handled)
        assertEquals(2, observedContextSizes.size)
        assertEquals(0, observedContextSizes[0])
        assertTrue("开启上下文时第 2 批必须携带第 1 批译文作为前文", observedContextSizes[1] > 0)
        assertEquals("分批结束后临时上下文必须回滚", 0, host.contextHistory().size)
    }

    // ───────────────────────── 3. PER_BUBBLE 边 OCR 边并发发请求 ─────────────────────────

    @Test
    fun perBubble_rtDetrMangaOcr_dispatchesApiBeforeSubsequentOcrCompletesAndIsolatesErrors() =
        runBlocking(Dispatchers.Default) {
            val ctx = appContext()
            val bubble0ApiStarted = CompletableDeferred<Unit>()
            val bubble1DecodeStarted = AtomicInteger(0)
            val apiStartedBeforeBubble1Decode = CompletableDeferred<Boolean>()

            val translator = object : TranslationTextAPI {
                override val supportsNumberedBatch: Boolean get() = true
                override fun getTranslation(
                    text: String,
                    sourceLanguage: String,
                    targetLanguage: String,
                    callback: (TranslationResult) -> Unit,
                ) {
                    if (text.contains("B0")) {
                        apiStartedBeforeBubble1Decode.complete(bubble1DecodeStarted.get() == 0)
                        bubble0ApiStarted.complete(Unit)
                    }
                    if (text.contains("B1_SENSITIVE")) {
                        callback(TranslationResult.Error(IOException("HTTP 400: Output data may contain inappropriate content")))
                        return
                    }
                    callback(TranslationResult.Success("译:$text"))
                }
                override fun cancelTranslation() {}
                override fun release() {}
            }

            val cropsCreated = CopyOnWriteArrayList<Bitmap>()
            val ops = object : BatchOcrOps {
                override fun resolveRecLangV5(ctx: Context, lang: String) = PPOcrV5Engine.RecLang.JA to null
                override suspend fun detectLinesV5(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
                override suspend fun detectLinesV6(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
                override suspend fun detectBubblesRTDetr(bmp: Bitmap, keepTextFree: Boolean): List<CroppedBubble> =
                    (0 until 3).map { i ->
                        val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                        cropsCreated += b
                        CroppedBubble(b, Rect(10, i * 240, 120, i * 240 + 60), classId = 1, confidence = 0.95f)
                    }
                override suspend fun recognizeV5(ctx: Context, crops: List<Bitmap>, lang: PPOcrV5Engine.RecLang) = emptyList<RecResult>()
                override suspend fun recognizeV6(ctx: Context, crops: List<Bitmap>) = emptyList<RecResult>()
                override suspend fun recognizeCroppedBubbles(
                    crops: List<CroppedBubble>,
                    lang: String,
                    rtDirection: TextDirection,
                ): List<TextBlockInfo> = emptyList()

                override suspend fun recognizeCroppedBubblesStreaming(
                    crops: List<CroppedBubble>,
                    lang: String,
                    rtDirection: TextDirection,
                    onBlock: suspend (index: Int, block: TextBlockInfo) -> Unit,
                ) {
                    try {
                        onBlock(0, TextBlockInfo("B0_FIRST", crops[0].rect, null, isVertical = true))
                        // 等待 B0 的 API 已经发出后，才继续解码 B1 —— 若串行等待整页 OCR 完这里会超时死锁
                        withTimeout(3_000) { bubble0ApiStarted.await() }
                        bubble1DecodeStarted.incrementAndGet()
                        onBlock(1, TextBlockInfo("B1_SENSITIVE", crops[1].rect, null, isVertical = true))
                        onBlock(2, TextBlockInfo("B2_THIRD", crops[2].rect, null, isVertical = true))
                    } finally {
                        crops.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
                    }
                }
            }

            val host = makeHost(translator)
            val cfg = BatchPipelineConfig(
                detEngine = DetEngine.RT_DETR_V2,
                ocrEngine = OcrEngine.MangaOcr,
                sourceLang = "ja",
                targetLang = "zh",
                textDirection = TextDirection.VERTICAL_RL,
                keepTextFree = true,
                prefs = CustomPreference.getInstance(ctx),
                incrementalEnabled = true,
                isAutoTranslating = false,
                pageRequestMode = MangaPageRequestMode.PER_BUBBLE,
            )
            val pipeline = IncrementalBatchPipeline(host, this, cfg, ops)
            val outcome = withTimeout(5_000) { pipeline.run(pageBitmap()) }

            assertTrue(outcome is BatchOutcome.Handled)
            assertTrue("第 0 个气泡的 API 必须在第 1 个气泡解码前就已发出", apiStartedBeforeBubble1Decode.await())
            val texts = (outcome as BatchOutcome.Handled).translated.map { it.translatedText }
            assertEquals(listOf("译:B0_FIRST", "译:B2_THIRD"), texts)
            assertEquals("敏感气泡 400 应只记局部失败 1 条而不影响其他气泡", 1, pipeline.partialFailureStats.failedCount)
            assertTrue("全部裁剪图必须释放", cropsCreated.all { it.isRecycled })
            assertTrue(
                "单气泡模式不得再显示「识别中（1/2）」旧提示",
                host.progressResIds.none { it == com.moe.starflow.R.string.recognizing_half },
            )
            assertTrue(
                "单气泡模式必须在并行阶段同时推送 OCR 与翻译两行进度：${host.parallelUpdates}",
                host.parallelUpdates.any { (ocrLine, transLine) -> ocrLine != null && transLine != null },
            )
        }

    @Test
    fun perBubble_ppOcrV6_dispatchesApiPerBubbleGroupWhileOcrContinues() = runBlocking(Dispatchers.Default) {
        val ctx = appContext()
        val group0ApiStarted = CompletableDeferred<Unit>()
        val recCallCount = AtomicInteger(0)
        val group1RecCompleted = java.util.concurrent.atomic.AtomicBoolean(false)
        val group0ApiFiredBeforeGroup1Rec = CompletableDeferred<Boolean>()

        val groupTexts = listOf("ALPHA_FIRST", "BETA_SECOND", "GAMMA_THIRD")
        val translator = object : TranslationTextAPI {
            override val supportsNumberedBatch: Boolean get() = true
            override fun getTranslation(
                text: String,
                sourceLanguage: String,
                targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) {
                if (text.contains("ALPHA_FIRST")) {
                    group0ApiFiredBeforeGroup1Rec.complete(!group1RecCompleted.get())
                    group0ApiStarted.complete(Unit)
                }
                callback(TranslationResult.Success("译:$text"))
            }
            override fun cancelTranslation() {}
            override fun release() {}
        }

        val cropsCreated = CopyOnWriteArrayList<Bitmap>()
        val ops = object : BatchOcrOps {
            override fun resolveRecLangV5(ctx: Context, lang: String) = PPOcrV5Engine.RecLang.JA to null
            override suspend fun detectLinesV5(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
            override suspend fun detectLinesV6(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection): List<CroppedTextLine> =
                // 3 个空间相距甚远的气泡组（各 1 行），groupByProximity 分为 3 组
                (0 until 3).map { i ->
                    val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                    cropsCreated += b
                    val top = i * 420
                    CroppedTextLine(
                        croppedBitmap = b,
                        rect = Rect(40, top, 240, top + 36),
                        angle = 0f,
                        centerX = 140f,
                        centerY = top + 18f,
                    )
                }
            override suspend fun detectBubblesRTDetr(bmp: Bitmap, keepTextFree: Boolean) = emptyList<CroppedBubble>()
            override suspend fun recognizeV5(ctx: Context, crops: List<Bitmap>, lang: PPOcrV5Engine.RecLang) = emptyList<RecResult>()
            override suspend fun recognizeV6(ctx: Context, crops: List<Bitmap>): List<RecResult> {
                val n = recCallCount.incrementAndGet()
                if (n == 2) {
                    // 验证第 0 组的 API 在第 1 组 Rec 完成前就已经发出（若串行等全页 OCR 完这里必超时）
                    withTimeout(3_000) { group0ApiStarted.await() }
                    group1RecCompleted.set(true)
                }
                return crops.map { RecResult(groupTexts[n - 1], 0.96f) }
            }
            override suspend fun recognizeCroppedBubbles(crops: List<CroppedBubble>, lang: String, rtDirection: TextDirection) =
                emptyList<TextBlockInfo>()
        }

        val cfg = BatchPipelineConfig(
            detEngine = DetEngine.PP_OCR_V6,
            ocrEngine = OcrEngine.PPOcrV6,
            sourceLang = "en",
            targetLang = "zh",
            textDirection = TextDirection.HORIZONTAL,
            keepTextFree = true,
            prefs = CustomPreference.getInstance(ctx),
            incrementalEnabled = true,
            isAutoTranslating = false,
            pageRequestMode = MangaPageRequestMode.PER_BUBBLE,
        )
        val outcome = withTimeout(5_000) {
            IncrementalBatchPipeline(makeHost(translator), this, cfg, ops).run(pageBitmap())
        }
        assertTrue(outcome is BatchOutcome.Handled)
        assertTrue("第 0 气泡组识别完成后必须立即发出 API，不等第 1 组 Rec 完成", group0ApiFiredBeforeGroup1Rec.await())
        assertEquals(3, recCallCount.get())
        assertEquals(listOf("译:ALPHA_FIRST", "译:BETA_SECOND", "译:GAMMA_THIRD"), (outcome as BatchOutcome.Handled).translated.map { it.translatedText })
        assertTrue("全部裁剪图必须释放", cropsCreated.all { it.isRecycled })
    }
}
