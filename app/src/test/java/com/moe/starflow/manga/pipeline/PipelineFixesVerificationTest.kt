package com.moe.starflow.manga.pipeline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.manga.config.MangaPageRequestMode
import com.moe.starflow.manga.engine.PPOcrV5Engine
import com.moe.starflow.manga.state.RegionCacheManager
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.CroppedBubble
import com.moe.starflow.manga.types.CroppedTextLine
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.OcrEngine
import com.moe.starflow.manga.types.RecResult
import com.moe.starflow.manga.types.TextBlockInfo
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.translate.FloatingBallService
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.autotranslate.AutoTranslateEngine
import com.moe.starflow.translate.widget.BallStateManager
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import translationapi.SharedHttpClient
import java.util.LinkedList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 代码层真实行为验证：覆盖 SharedHttpClient 连接池共享、RT-DETR 小页复用、
 * 分批提早释放 OcrLock + 预擦除钩子时机，以及游戏自动翻译 OCR_ONLY 拦截。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PipelineFixesVerificationTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUpMain() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDownMain() {
        Dispatchers.resetMain()
    }

    private class SimpleHost(
        override val context: Context,
        override val translator: TranslationTextAPI?,
        private val onOcrDone: () -> Unit = {},
        private val onOcrBubbles: (List<BubbleRegion>) -> Unit = {},
        override val traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ) : BatchPipelineHost {
        private val cache = RegionCacheManager()
        private val history = LinkedList<Pair<String, String>>()
        override suspend fun ensureEnginesReady(det: DetEngine, ocr: OcrEngine) = Unit
        override fun onProgress(textRes: Int) = Unit
        override fun onAllOcrFinished() = onOcrDone()
        override fun onAllOcrBubblesReady(bubbles: List<BubbleRegion>) = onOcrBubbles(bubbles)
        override fun onToast(text: String, long: Boolean) = Unit
        override fun onError(text: String) = Unit
        override fun onBallState(state: BallStateManager.State) = Unit
        override fun onPartialRender(bubbles: List<TranslatedBubble>) = Unit
        override suspend fun onBatchResult(bubbles: List<TranslatedBubble>) = Unit
        override fun isCancelled(): Boolean = false
        override fun contextHistory(): LinkedList<Pair<String, String>> = history
        override fun textCache(): RegionCacheManager = cache
    }

    @Test
    fun sharedHttpClient_sharesConnectionPoolAndDispatcherWithIsolatedTimeouts() {
        val baseReadTimeout = SharedHttpClient.base.readTimeoutMillis
        val clientA = SharedHttpClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
        val clientB = SharedHttpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        assertSame("Derived clients must share the process ConnectionPool", SharedHttpClient.base.connectionPool, clientA.connectionPool)
        assertSame("Derived clients must share the process ConnectionPool", clientA.connectionPool, clientB.connectionPool)
        assertSame("Derived clients must share the process Dispatcher", SharedHttpClient.base.dispatcher, clientA.dispatcher)
        assertSame("Derived clients must share the process Dispatcher", clientA.dispatcher, clientB.dispatcher)
        assertEquals(45_000, clientA.readTimeoutMillis)
        assertEquals(15_000, clientB.readTimeoutMillis)
        assertEquals("Deriving custom timeouts must not mutate SharedHttpClient.base", baseReadTimeout, SharedHttpClient.base.readTimeoutMillis)
    }

    @Test
    fun rtDetrSmallPage_detectedNotBatched_preservesUnrecycledCropsAndHoldsOcrLockForFallback() = runBlocking(Dispatchers.Default) {
        val ocrFinishedCount = AtomicInteger(0)
        val ocrReadyCount = AtomicInteger(0)
        val crops = List(3) { i ->
            CroppedBubble(
                rect = Rect(i * 40, 10, i * 40 + 30, 50),
                croppedBitmap = Bitmap.createBitmap(30, 40, Bitmap.Config.ARGB_8888),
                confidence = 0.95f,
                classId = 0,
            )
        }
        val ops = object : BatchOcrOps {
            override fun resolveRecLangV5(ctx: Context, lang: String) = PPOcrV5Engine.RecLang.JA to null
            override suspend fun detectLinesV5(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
            override suspend fun detectLinesV6(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
            override suspend fun detectBubblesRTDetr(bmp: Bitmap, keepTextFree: Boolean) = crops
            override suspend fun recognizeV5(ctx: Context, crops: List<Bitmap>, lang: PPOcrV5Engine.RecLang) = emptyList<RecResult>()
            override suspend fun recognizeV6(ctx: Context, crops: List<Bitmap>) = emptyList<RecResult>()
            override suspend fun recognizeCroppedBubbles(crops: List<CroppedBubble>, lang: String, rtDirection: TextDirection) = emptyList<TextBlockInfo>()
        }
        val host = SimpleHost(
            context = ctx,
            translator = null,
            onOcrDone = { ocrFinishedCount.incrementAndGet() },
            onOcrBubbles = { ocrReadyCount.incrementAndGet() },
        )
        val config = BatchPipelineConfig(
            detEngine = DetEngine.RT_DETR_V2,
            ocrEngine = OcrEngine.MangaOcr,
            sourceLang = "ja",
            targetLang = "zh",
            textDirection = TextDirection.VERTICAL_RL,
            keepTextFree = false,
            prefs = CustomPreference.getInstance(ctx),
            incrementalEnabled = true,
            isAutoTranslating = false,
            rtTextDirection = TextDirection.VERTICAL_RL,
            pageRequestMode = MangaPageRequestMode.SPLIT_TWO,
            splitTwoContextEnabled = false,
        )
        val source = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        try {
            val pipeline = IncrementalBatchPipeline(host, this, config, ops)
            val outcome = pipeline.run(source)
            assertTrue("Small RT-DETR page (3 bubbles) must return DetectedNotBatched for reuse", outcome is BatchOutcome.DetectedNotBatched)
            val reused = (outcome as BatchOutcome.DetectedNotBatched).bubbles
            assertEquals(3, reused.size)
            assertTrue("Cropped bitmaps must remain unrecycled for caller reuse", reused.all { !it.croppedBitmap.isRecycled })
            assertEquals("OcrLock must NOT be released before fallback recognizeCroppedBubbles runs", 0, ocrFinishedCount.get())
            assertEquals("Pre-erase hook must NOT fire before OCR text is recognized", 0, ocrReadyCount.get())
            reused.forEach { it.croppedBitmap.recycle() }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun splitTwo_firesOcrFinishedAndPreEraseReadyBeforeCloudApiCompletes() = runBlocking(Dispatchers.Default) {
        val allowApiFinish = CompletableDeferred<Unit>()
        val ocrFinishedBeforeApi = CompletableDeferred<Boolean>()
        val bubblesReadyBeforeApi = CompletableDeferred<Int>()
        val apiCalls = AtomicInteger(0)

        val fakeTranslator = object : TranslationTextAPI {
            override val supportsNumberedBatch: Boolean = true
            override fun cancelTranslation() = Unit
            override fun release() = Unit
            override fun getTranslation(
                text: String,
                sourceLanguage: String,
                targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) {
                apiCalls.incrementAndGet()
                Thread {
                    runBlocking { allowApiFinish.await() }
                    val numbered = Regex("^\\[(\\d+)]\\s*(.*)$")
                    val out = text.lines()
                        .mapNotNull { numbered.matchEntire(it.trim()) }
                        .joinToString("\n") { m -> "[${m.groupValues[1]}] 译:${m.groupValues[2]}" }
                        .ifBlank { "译:$text" }
                    callback(TranslationResult.Success(out))
                }.start()
            }
        }
        val ops = object : BatchOcrOps {
            override fun resolveRecLangV5(ctx: Context, lang: String) = PPOcrV5Engine.RecLang.JA to null
            override suspend fun detectLinesV5(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
            override suspend fun detectLinesV6(ctx: Context, bmp: Bitmap, verticalDirection: TextDirection) = emptyList<CroppedTextLine>()
            override suspend fun detectBubblesRTDetr(bmp: Bitmap, keepTextFree: Boolean) = List(6) { i ->
                val top = if (i < 3) 80 + i * 160 else 820 + (i - 3) * 160
                val left = if (i < 3) 720 else 120
                CroppedBubble(
                    rect = Rect(left, top, left + 120, top + 80),
                    croppedBitmap = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888),
                    confidence = 0.95f,
                    classId = 0,
                )
            }
            override suspend fun recognizeV5(ctx: Context, crops: List<Bitmap>, lang: PPOcrV5Engine.RecLang) = emptyList<RecResult>()
            override suspend fun recognizeV6(ctx: Context, crops: List<Bitmap>) = emptyList<RecResult>()
            override suspend fun recognizeCroppedBubbles(crops: List<CroppedBubble>, lang: String, rtDirection: TextDirection): List<TextBlockInfo> {
                return crops.mapIndexed { idx, b ->
                    TextBlockInfo("原文$idx", b.rect, null, isVertical = true)
                }.also { crops.forEach { c -> if (!c.croppedBitmap.isRecycled) c.croppedBitmap.recycle() } }
            }
        }
        val recorder = com.moe.starflow.telemetry.PipelineTraceRecorder(
            module = com.moe.starflow.telemetry.PipelineModule.MANGA_READER,
            mode = "SPLIT_TWO",
            title = "P1",
        )
        val host = SimpleHost(
            context = ctx,
            translator = fakeTranslator,
            onOcrDone = { ocrFinishedBeforeApi.complete(!allowApiFinish.isCompleted) },
            onOcrBubbles = { bubbles -> bubblesReadyBeforeApi.complete(bubbles.size) },
            traceRecorder = recorder,
        )
        val config = BatchPipelineConfig(
            detEngine = DetEngine.RT_DETR_V2,
            ocrEngine = OcrEngine.MangaOcr,
            sourceLang = "ja",
            targetLang = "zh",
            textDirection = TextDirection.VERTICAL_RL,
            keepTextFree = false,
            prefs = CustomPreference.getInstance(ctx),
            incrementalEnabled = true,
            isAutoTranslating = false,
            rtTextDirection = TextDirection.VERTICAL_RL,
            pageRequestMode = MangaPageRequestMode.SPLIT_TWO,
            splitTwoContextEnabled = false,
        )
        val source = Bitmap.createBitmap(1000, 1400, Bitmap.Config.ARGB_8888)
        try {
            val pipeline = IncrementalBatchPipeline(host, this, config, ops)
            val runJob = async { pipeline.run(source) }

            // 在云端 API 尚未返回时，OcrLock 放锁回调与整页气泡预擦除回调必须都已经触发！
            kotlinx.coroutines.withTimeout(10_000L) {
                assertTrue("onAllOcrFinished must fire BEFORE cloud API completes", ocrFinishedBeforeApi.await())
                assertEquals("onAllOcrBubblesReady must deliver all 6 bubbles while API is still in flight", 6, bubblesReadyBeforeApi.await())
            }

            allowApiFinish.complete(Unit)
            val outcome = kotlinx.coroutines.withTimeout(10_000L) { runJob.await() }
            assertTrue(outcome is BatchOutcome.Handled)
            assertEquals(6, (outcome as BatchOutcome.Handled).translated.size)
            assertEquals(2, apiCalls.get())
            val snap = recorder.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.SUCCESS)
            assertEquals(2, snap.apiCalls)
            assertTrue("Trace must capture OCR spans", snap.spans.count { it.kind == com.moe.starflow.telemetry.TraceSpanKind.OCR } >= 3)
            assertTrue("Trace must capture both API batch spans", snap.spans.count { it.kind == com.moe.starflow.telemetry.TraceSpanKind.API } == 2)
        } finally {
            allowApiFinish.complete(Unit)
            source.recycle()
        }
    }

    @Test
    fun gameAutoTranslate_ocrOnlyMode_neverReplaysLruOrDbCacheAndNeverCallsTranslate() = runBlocking {
        var dbLookupCalls = 0

        // 1. OCR_ONLY + 命中内存 LRU 缓存 → 必须直接展示原文，绝不回放历史译文
        val ocrOnlyLru = FloatingBallService.resolveAutoOcrAction(
            decision = AutoTranslateEngine.Decision.CacheHit(ocrText = "こんにちは", cachedText = "你好"),
            isOcrOnly = true,
            lookupDbCache = { dbLookupCalls++; "数据库译文" },
        )
        assertEquals(FloatingBallService.Companion.AutoOcrAction.ShowOcrOnly("こんにちは"), ocrOnlyLru)
        assertEquals(0, dbLookupCalls)

        // 2. OCR_ONLY + Translate 决策（即便数据库已有缓存译文）→ 绝不查 DB 也不调翻译 API
        val ocrOnlyNew = FloatingBallService.resolveAutoOcrAction(
            decision = AutoTranslateEngine.Decision.Translate(ocrText = "ありがとう"),
            isOcrOnly = true,
            lookupDbCache = { dbLookupCalls++; "谢谢" },
        )
        assertEquals(FloatingBallService.Companion.AutoOcrAction.ShowOcrOnly("ありがとう"), ocrOnlyNew)
        assertEquals("OCR_ONLY must skip DB translation lookup completely", 0, dbLookupCalls)

        // 3. 正常 TRANSLATE 模式 → 完整保留 LRU / DB / RunTranslate 三条分支
        val normalLru = FloatingBallService.resolveAutoOcrAction(
            decision = AutoTranslateEngine.Decision.CacheHit(ocrText = "こんにちは", cachedText = "你好"),
            isOcrOnly = false,
            lookupDbCache = { dbLookupCalls++; "数据库译文" },
        )
        assertEquals(FloatingBallService.Companion.AutoOcrAction.ShowLruCache("こんにちは", "你好"), normalLru)
        assertEquals(0, dbLookupCalls)

        val normalDb = FloatingBallService.resolveAutoOcrAction(
            decision = AutoTranslateEngine.Decision.Translate(ocrText = "ありがとう"),
            isOcrOnly = false,
            lookupDbCache = { dbLookupCalls++; "谢谢" },
        )
        assertEquals(FloatingBallService.Companion.AutoOcrAction.ShowDbCache("ありがとう", "谢谢"), normalDb)
        assertEquals(1, dbLookupCalls)

        val normalMiss = FloatingBallService.resolveAutoOcrAction(
            decision = AutoTranslateEngine.Decision.Translate(ocrText = "さようなら"),
            isOcrOnly = false,
            lookupDbCache = { dbLookupCalls++; null },
        )
        assertEquals(FloatingBallService.Companion.AutoOcrAction.RunTranslate("さようなら"), normalMiss)
        assertEquals(2, dbLookupCalls)
    }

    @Test
    fun autoTranslateEngine_afterMarkIdle_skipsUnchangedFrameAndTriggersOnNewFrame() {
        val prefs = CustomPreference.getInstance(ctx).getSharedPreferences()
        prefs.edit().putBoolean("pixel_stability_check", true).commit()
        val cacheManager = com.moe.starflow.data.TranslationCacheManager(ctx)
        val engine = AutoTranslateEngine(
            context = ctx,
            cacheManager = cacheManager,
            scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Default),
            getSourceLanguage = { "ja" },
            getTargetLanguage = { "zh" },
        )
        engine.start()
        val frameA = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val frameB = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            // 首次帧：PixelChanging → 稳定 1/2 → 稳定 2/2 触发 OCR
            assertTrue(engine.checkPixel(frameA) is AutoTranslateEngine.Decision.PixelChanging)
            val s1 = engine.checkPixel(frameA)
            assertTrue(s1 is AutoTranslateEngine.Decision.PixelStabilizing && s1.stableCount == 1)
            val s2 = engine.checkPixel(frameA)
            assertTrue(s2 is AutoTranslateEngine.Decision.PixelStabilizing && s2.stableCount == 2)

            // 仅 OCR 完成后调用 markIdle()：相同画面必须保持 Idle，不重复触发 OCR
            engine.markIdle()
            assertTrue(engine.checkPixel(frameA) is AutoTranslateEngine.Decision.Idle)

            // 开启稳定检测时切到新画面：退出 Idle 进入 PixelChanging
            val changed = engine.checkPixel(frameB)
            assertTrue(changed is AutoTranslateEngine.Decision.PixelChanging)
            assertNotEquals(0f, (changed as AutoTranslateEngine.Decision.PixelChanging).diffRatio)

            // 关闭稳定检测时切回 frameA：像素变化立即返回 stableCount=2 触发 OCR
            prefs.edit().putBoolean("pixel_stability_check", false).commit()
            engine.markIdle()
            val fastTrigger = engine.checkPixel(frameA)
            assertTrue(fastTrigger is AutoTranslateEngine.Decision.PixelStabilizing && fastTrigger.stableCount == 2)
        } finally {
            engine.stop()
            frameA.recycle()
            frameB.recycle()
        }
    }

    @Test
    fun autoTranslateEngine_stabilityOffTriggersOnFirstFrameAndSupportsUnchangedShortcut() {
        val prefs = CustomPreference.getInstance(ctx).getSharedPreferences()
        prefs.edit().putBoolean("pixel_stability_check", false).commit()
        val cacheManager = com.moe.starflow.data.TranslationCacheManager(ctx)
        val engine = AutoTranslateEngine(
            context = ctx,
            cacheManager = cacheManager,
            scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Default),
            getSourceLanguage = { "ja" },
            getTargetLanguage = { "zh" },
        )
        engine.start()
        val frameA = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        try {
            assertTrue(engine.needsFrameForNextUnchangedStep())
            val first = engine.checkPixel(frameA)
            assertTrue(
                "关闭稳定检测时首帧应直接触发首次 OCR",
                first is AutoTranslateEngine.Decision.PixelStabilizing && first.stableCount == 2
            )

            engine.markIdle()
            assertTrue(engine.isIdleState())
            assertFalse(engine.needsFrameForNextUnchangedStep())
            assertTrue(engine.checkUnchangedFrame() is AutoTranslateEngine.Decision.Idle)

            // 自动翻译 IDLE 下手动点击强制翻译：必须穿透像素门控直接触发 OCR
            engine.isManualForceTranslate = true
            assertTrue(engine.needsFrameForNextUnchangedStep())
            val forced = engine.checkPixel(frameA)
            assertTrue(
                "IDLE 态手动强制翻译必须穿透像素门控触发 OCR",
                forced is AutoTranslateEngine.Decision.PixelStabilizing && forced.stableCount == 2
            )
        } finally {
            engine.stop()
            frameA.recycle()
        }
    }

    @Test
    fun pixelCompare_downsamplesLargeBitmapsAndEarlyExitsAtThreshold() {
        val large = Bitmap.createBitmap(1000, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        try {
            val sampled = com.moe.starflow.utils.PixelCompare.sampleBitmapPixels(large)
            assertTrue(
                "大裁剪区应自动降采样到阈值内，实际=${sampled.width * sampled.height}",
                sampled.width * sampled.height <= com.moe.starflow.utils.PixelCompare.DEFAULT_MAX_SAMPLE_PIXELS
            )
        } finally {
            large.recycle()
        }

        val w = 100
        val h = 100
        val black = IntArray(w * h) { Color.BLACK }
        val white = IntArray(w * h) { Color.WHITE }
        val result = com.moe.starflow.utils.PixelCompare.comparePixels(
            black,
            white,
            w,
            h,
            diffThreshold = 0.05f,
            earlyExit = true
        )
        assertFalse(result.isSimilar)
        assertTrue("早退时 diffRatio 必须严格达到阈值", result.diffRatio >= 0.05f)
        assertTrue("早退后不应继续遍历全部像素", result.diffPixels < w * h)
    }
}
