package com.moe.starflow.manga.pipeline

import com.moe.starflow.R

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.moe.starflow.manga.TranslationCancelledException
import com.moe.starflow.manga.engine.OcrMemoryException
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
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.widget.BallStateManager
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.LinkedList

/**
 * 分批管线的编排契约测试。
 *
 * 存在意义：本次是**搬家**类改动，最容易出的错不是编译不过，而是"少调一步"或"顺序变了"
 * —— 编译能过、跑起来不报错、手动测很难穷尽。这里用假引擎记录调用序列，
 * 把"行为零变化"变成可断言的事实。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IncrementalBatchPipelineTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    /** 调用记录。 */
    private data class Call(val name: String, val count: Int = 0)

    private class FakeOps : BatchOcrOps {
        val calls = mutableListOf<Call>()

        /** 每次 detect 返回的行数（决定是否触发分批）。 */
        var lineCount = 10
        var bubbleCount = 10
        var resolveRecLang: PPOcrV5Engine.RecLang? = PPOcrV5Engine.RecLang.JA

        /** true 时识别返回空白文本 → 合并后无文字块，用于验证"整页无文字"分支。 */
        var blankRec = false

        /** true 时**只有第一次识别**返回空白（= 首批无文字、次批有文字）。 */
        var blankFirstCallOnly = false
        private var recCallCount = 0
        var recFailure: Exception? = null
        var failureOnCall = 0
        var onRecognizeV5: ((Int) -> Unit)? = null
        val ownedCrops = mutableListOf<Bitmap>()

        override fun resolveRecLangV5(context: Context, lang: String): Pair<PPOcrV5Engine.RecLang?, String?> {
            calls += Call("resolveRecLangV5")
            return resolveRecLang to null
        }

        /** 最近一次 detect 收到的竖排列序（验证管线真的把 `config.textDirection` 传下去了）。 */
        var lastDetectDirection: TextDirection? = null

        override suspend fun detectLinesV5(
            ctx: Context, bmp: Bitmap, verticalDirection: TextDirection
        ): List<CroppedTextLine> {
            calls += Call("detectLinesV5")
            lastDetectDirection = verticalDirection
            return fakeLines(lineCount)
        }

        override suspend fun detectLinesV6(
            ctx: Context, bmp: Bitmap, verticalDirection: TextDirection
        ): List<CroppedTextLine> {
            calls += Call("detectLinesV6")
            lastDetectDirection = verticalDirection
            return fakeLines(lineCount)
        }

        override suspend fun detectBubblesRTDetr(bmp: Bitmap, keepTextFree: Boolean): List<CroppedBubble> {
            calls += Call("detectBubblesRTDetr")
            return fakeBubbles(bubbleCount)
        }

        override suspend fun recognizeV5(
            context: Context, crops: List<Bitmap>, lang: PPOcrV5Engine.RecLang,
        ): List<RecResult> {
            calls += Call("recognizeV5", crops.size)
            val callIndex = recCallCount++
            onRecognizeV5?.invoke(callIndex)
            recFailure?.takeIf { callIndex == failureOnCall }?.let { throw it }
            val blank = blankRec || (blankFirstCallOnly && callIndex == 0)
            return crops.mapIndexed { i, _ -> RecResult(if (blank) "" else "v5-$i", 1f) }
        }

        override suspend fun recognizeV6(context: Context, crops: List<Bitmap>): List<RecResult> {
            calls += Call("recognizeV6", crops.size)
            val callIndex = recCallCount++
            recFailure?.takeIf { callIndex == failureOnCall }?.let { throw it }
            return crops.mapIndexed { i, _ -> RecResult(if (blankRec) "" else "v6-$i", 1f) }
        }

        override suspend fun recognizeCroppedBubbles(
            crops: List<CroppedBubble>, lang: String, rtDirection: TextDirection,
        ): List<TextBlockInfo> {
            calls += Call("recognizeCroppedBubbles", crops.size)
            lastRtDirection = rtDirection
            return crops.mapIndexed { i, _ ->
                TextBlockInfo(
                    text = "rt-$i",
                    boundingBox = Rect(0, i * 100, 80, i * 100 + 80),
                    cornerPoints = null,
                    isVertical = true,
                    centerX = 40f,
                    centerY = i * 100f + 40f,
                )
            }
        }

        /** 最近一次 MangaOcr 识别收到的渲染方向（RT 路径必须把这个设置传下去）。 */
        var lastRtDirection: TextDirection? = null

        /**
         * 造 [n] 行、分成相距很远的两簇 —— 保证 `groupByProximity` 分出 2 组、
         * `splitAtGroupBoundaries` 均分成两批（target = n*2/5）。
         */
        private fun fakeLines(n: Int): List<CroppedTextLine> {
            val half = n / 2
            return (0 until n).map { i ->
                val second = i >= half
                val idx = if (second) i - half else i
                val top = if (second) 600 else 0
                CroppedTextLine(
                    croppedBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).also { ownedCrops += it },
                    rect = Rect(idx * 60, top + idx * 60, idx * 60 + 50, top + idx * 60 + 50),
                    angle = 0f,
                    centerX = idx * 60f + 25f,
                    centerY = top + idx * 60f + 25f,
                )
            }
        }

        private fun fakeBubbles(n: Int): List<CroppedBubble> = (0 until n).map { i ->
            val second = i >= n / 2
            val idx = if (second) i - n / 2 else i
            val top = if (second) 600 else 0
            CroppedBubble(
                croppedBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888),
                rect = Rect(idx * 60, top + idx * 60, idx * 60 + 50, top + idx * 60 + 50),
                classId = 0,
                confidence = 1f,
            )
        }
    }

    /** 返回固定译文的假翻译器（非 AI → 走 sequential 路径，不依赖网络）。 */
    private class FakeTranslator : TranslationTextAPI {
        override fun getTranslation(
            text: String, sourceLanguage: String, targetLanguage: String,
            callback: (TranslationResult) -> Unit,
        ) = callback(TranslationResult.Success("译:$text"))

        override fun cancelTranslation() {}
        override fun release() {}
    }

    private class FakeHost(
        override val context: Context,
        override val translator: TranslationTextAPI?,
    ) : BatchPipelineHost {
        val progress = mutableListOf<Int>()
        val toasts = mutableListOf<CharSequence>()
        val errors = mutableListOf<CharSequence>()
        val ballStates = mutableListOf<BallStateManager.State>()
        val partialRenders = mutableListOf<Int>()
        val batchResults = mutableListOf<Int>()

        /**
         * 上屏/交付过的气泡方向（断言"方向没被改错"用）。
         *
         * ⚠️ 必须同时收 partial 与 batch 两处：分批时首批结果走 [onPartialRender]，
         * 只看 [batchResults] 会漏掉一半。
         */
        val bubbleDirections = mutableListOf<TextDirection>()
        @Volatile var cancelled = false
        val history = LinkedList<Pair<String, String>>()
        val cache = RegionCacheManager()

        override suspend fun ensureEnginesReady(det: DetEngine, ocr: OcrEngine) {}
        override fun onProgress(textRes: Int) { progress += textRes }
        override fun onToast(text: String, long: Boolean) { toasts += text }
        override fun onError(text: String) { errors += text }
        override fun onBallState(state: BallStateManager.State) { ballStates += state }
        override fun onPartialRender(bubbles: List<TranslatedBubble>) {
            partialRenders += bubbles.size
            bubbleDirections += bubbles.map { it.direction }
        }
        override suspend fun onBatchResult(bubbles: List<TranslatedBubble>) {
            batchResults += bubbles.size
            bubbleDirections += bubbles.map { it.direction }
        }
        override fun isCancelled() = cancelled
        override fun contextHistory() = history
        override fun textCache() = cache
    }

    private lateinit var ops: FakeOps

    @Before
    fun setUp() {
        // withContext(Dispatchers.Main) 在管线里被用到；让它在测试中内联执行，避免 Robolectric 主循环死锁
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ops = FakeOps()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun config(
        det: DetEngine = DetEngine.PP_OCR_V5,
        ocr: OcrEngine = OcrEngine.PPOcrV5,
        incremental: Boolean = true,
        autoTranslating: Boolean = false,
        textDirection: TextDirection = TextDirection.VERTICAL_RL,
        rtTextDirection: TextDirection = TextDirection.VERTICAL_RL,
    ) = BatchPipelineConfig(
        detEngine = det,
        ocrEngine = ocr,
        sourceLang = "ja",
        targetLang = "zh",
        textDirection = textDirection,
        keepTextFree = false,
        prefs = CustomPreference.getInstance(ctx),
        incrementalEnabled = incremental,
        isAutoTranslating = autoTranslating,
        rtTextDirection = rtTextDirection,
    )

    private fun pipeline(host: FakeHost, cfg: BatchPipelineConfig, scope: kotlinx.coroutines.CoroutineScope) =
        IncrementalBatchPipeline(host, scope, cfg, ops)

    private fun bitmap() = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)

    @Test
    fun stopFlagReachesSecondOcrEvenWhenTheFirstBatchHasNoText() = kotlinx.coroutines.runBlocking {
        val host = FakeHost(ctx, FakeTranslator())
        ops.blankFirstCallOnly = true
        val started = java.util.concurrent.CountDownLatch(1)
        val escape = java.util.concurrent.atomic.AtomicBoolean()
        ops.onRecognizeV5 = { index ->
            if (index == 1) {
                started.countDown()
                while (!escape.get()) com.moe.starflow.manga.engine.OcrExecution.checkCancellation()
            }
        }
        val externalScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        val image = bitmap()
        val result = kotlinx.coroutines.CoroutineScope(coroutineContext).async(Dispatchers.Default) {
            runCatching { pipeline(host, config(), externalScope).run(image) }.exceptionOrNull()
        }
        try {
            assertTrue(started.await(3, java.util.concurrent.TimeUnit.SECONDS))
            host.cancelled = true
            val failure = kotlinx.coroutines.withTimeout(3_000) { result.await() }
            assertTrue("Stopping the host must terminate second-batch OCR", failure is kotlinx.coroutines.CancellationException)
            assertTrue(host.errors.isEmpty())
        } finally {
            escape.set(true)
            result.cancelAndJoin()
            externalScope.cancel()
            image.recycle()
        }
    }

    // ---------- 路由判定 ----------

    @Test
    fun `开关关闭时不适用且不调引擎`() = runTest {
        val host = FakeHost(ctx, FakeTranslator())
        val outcome = pipeline(host, config(incremental = false), this).run(bitmap())
        assertEquals(BatchOutcome.NotApplicable, outcome)
        assertTrue("开关关闭不应触碰引擎", ops.calls.isEmpty())
    }

    @Test
    fun `ML Kit 组合不支持时不适用`() = runTest {
        val host = FakeHost(ctx, FakeTranslator())
        val cfg = config(det = DetEngine.MLKIT, ocr = OcrEngine.MLKit)
        assertEquals(BatchOutcome.NotApplicable, pipeline(host, cfg, this).run(bitmap()))
        assertTrue(ops.calls.isEmpty())
    }

    /**
     * ⚠️ 检测阶段必须收到 `config.textDirection`。
     *
     * 检测返回的顺序**直接**进 `groupByProximity` / `splitAtGroupBoundaries`
     * （见 `ppOcrV5` / `ppOcrV6`），分批边界与送进翻译的拼接顺序都建立在此。
     * 这里丢了参数的话检测会用默认右→左 —— 用户切「左→右」整条链路静默不生效。
     */
    @Test
    fun `检测阶段收到配置的竖排方向V5`() = runTest {
        val host = FakeHost(ctx, FakeTranslator())
        pipeline(host, config(textDirection = TextDirection.VERTICAL_LR), this).run(bitmap())
        assertEquals(TextDirection.VERTICAL_LR, ops.lastDetectDirection)
    }

    @Test
    fun `检测阶段收到配置的竖排方向V6`() = runTest {
        val host = FakeHost(ctx, FakeTranslator())
        val cfg = config(det = DetEngine.PP_OCR_V6, ocr = OcrEngine.PPOcrV6,
                         textDirection = TextDirection.VERTICAL_LR)
        pipeline(host, cfg, this).run(bitmap())
        assertEquals(TextDirection.VERTICAL_LR, ops.lastDetectDirection)
    }

    @Test
    fun `翻译器未就绪时不适用`() = runTest {
        // translator == null 走不到分批之外的判断，先验证组合判定仍然成立
        val host = FakeHost(ctx, null)
        val cfg = config(det = DetEngine.MLKIT, ocr = OcrEngine.MLKit)
        assertEquals(BatchOutcome.NotApplicable, pipeline(host, cfg, this).run(bitmap()))
    }

    @Test
    fun smallPpPagesReuseDetectionAndRecognizeOneBatch() = runTest {
        val threshold = IncrementalBatchPipeline.INCREMENTAL_THRESHOLD
        for ((det, ocr) in listOf(DetEngine.PP_OCR_V5 to OcrEngine.PPOcrV5, DetEngine.PP_OCR_V6 to OcrEngine.PPOcrV6)) {
            ops = FakeOps().apply { lineCount = threshold }
            val host = FakeHost(ctx, FakeTranslator())
            val outcome = pipeline(host, config(det = det, ocr = ocr), this).run(bitmap())
            assertTrue("Already detected pages must not ask the host to run DET again", outcome is BatchOutcome.Handled)
            assertEquals(1, ops.calls.count { it.name.startsWith("detectLines") })
            assertEquals(listOf(threshold), ops.calls.filter { it.name.startsWith("recognizeV") }.map { it.count })
            assertTrue(ops.ownedCrops.all { it.isRecycled })
        }
    }

    @Test
    fun ppRecognitionFailureAfterDetectionIsTerminal() = runTest {
        for (count in listOf(3, 10)) for ((det, ocr) in listOf(DetEngine.PP_OCR_V5 to OcrEngine.PPOcrV5, DetEngine.PP_OCR_V6 to OcrEngine.PPOcrV6)) {
            ops = FakeOps().apply { lineCount = count; recFailure = IllegalStateException("REC failed") }
            try {
                pipeline(FakeHost(ctx, FakeTranslator()), config(det = det, ocr = ocr), this).run(bitmap())
                org.junit.Assert.fail("A failed REC must not request a second whole-page DET")
            } catch (e: IllegalStateException) { assertEquals("REC failed", e.message) }
            assertEquals(1, ops.calls.count { it.name.startsWith("detectLines") })
            assertTrue(ops.ownedCrops.all { it.isRecycled })
        }
    }

    @Test
    fun `未检测到文字时返回 HandledEmpty 且提示`() = runTest {
        ops.lineCount = 0
        val host = FakeHost(ctx, FakeTranslator())
        val outcome = pipeline(host, config(), this).run(bitmap())
        assertEquals(BatchOutcome.HandledEmpty, outcome)
        assertEquals(1, host.toasts.size)
    }

    /**
     * 关键回归：未检测到文字的出口【绝不可】返回 Handled ——
     * 调用方会对 Handled 调 finalizeIncremental，而后者即使收到空列表也会写
     * `lastTranslatedHash = currentPHash`，导致自动翻译把空页误判为"已翻译"而永久跳过该页。
     */
    @Test
    fun `未检测到文字不得走收尾路径`() = runTest {
        ops.lineCount = 0
        val host = FakeHost(ctx, FakeTranslator())
        val outcome = pipeline(host, config(), this).run(bitmap())
        assertTrue("未检测到文字必须用 HandledEmpty，实得 $outcome", outcome !is BatchOutcome.Handled)
    }

    @Test
    fun `未检测到气泡同样返回 HandledEmpty`() = runTest {
        ops.bubbleCount = 0
        val host = FakeHost(ctx, FakeTranslator())
        val cfg = config(det = DetEngine.RT_DETR_V2, ocr = OcrEngine.MangaOcr)
        assertEquals(BatchOutcome.HandledEmpty, pipeline(host, cfg, this).run(bitmap()))
    }

    /**
     * 首批识别为空（整组文字被识别成空白/合并掉）时，**第二批必须照常 OCR + 翻译**。
     *
     * 旧实现在首批为空时直接 return：第二批既不识别也不翻译、裁剪图也不回收，而服务侧照样
     * 按「翻译完成」收尾（盖 lastTranslatedHash）——那半页永远翻不回来，自动翻译下还会
     * 从此跳过该页。这条用例锁死「不能吞掉第二批」。
     */
    @Test
    fun `首批识别为空不得丢掉第二批`() = runTest {
        ops.lineCount = 10
        ops.blankFirstCallOnly = true
        val host = FakeHost(ctx, FakeTranslator())
        val outcome = pipeline(host, config(), this).run(bitmap())
        val handled = outcome as? BatchOutcome.Handled
        assertNotNull("首批空、次批有文字时必须按 Handled 收尾，实得 $outcome", handled)
        assertTrue("第二批的译文不能被丢掉", handled!!.translated.isNotEmpty())
    }

    /**
     * 两批都没识别出文字 → 与「未检测到文字」同义：走 HandledEmpty，绝不盖 lastTranslatedHash。
     */
    @Test
    fun `两批都识别为空返回 HandledEmpty`() = runTest {
        ops.lineCount = 10
        ops.blankRec = true
        val host = FakeHost(ctx, FakeTranslator())
        assertEquals(BatchOutcome.HandledEmpty, pipeline(host, config(), this).run(bitmap()))
    }

    @Test
    fun `自动翻译中未检测到文字不提示`() = runTest {
        ops.lineCount = 0
        val host = FakeHost(ctx, FakeTranslator())
        pipeline(host, config(autoTranslating = true), this).run(bitmap())
        assertTrue("自动翻译中不应弹提示", host.toasts.isEmpty())
    }

    // ---------- 编排顺序 ----------

    @Test
    fun `v5 路线先检测再分批识别`() = runTest {
        ops.lineCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        val outcome = pipeline(host, config(), this).run(bitmap())

        assertTrue(outcome is BatchOutcome.Handled)
        val names = ops.calls.map { it.name }
        // ⚠️ v5 路线第一步是 resolveRecLangV5（与旧代码一致），不是检测 —— 别断言 names.first()
        assertTrue("检测必须早于识别", names.indexOf("detectLinesV5") < names.indexOf("recognizeV5"))
        assertEquals("应分两批各识别一次", 2, names.count { it == "recognizeV5" })
    }

    @Test
    fun `v5 两批体量均分`() = runTest {
        ops.lineCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        pipeline(host, config(), this).run(bitmap())

        val counts = ops.calls.filter { it.name == "recognizeV5" }.map { it.count }
        assertEquals(listOf(5, 5), counts)
    }

    @Test
    fun `v6 路线同样分两批`() = runTest {
        ops.lineCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        val cfg = config(det = DetEngine.PP_OCR_V6, ocr = OcrEngine.PPOcrV6)
        pipeline(host, cfg, this).run(bitmap())

        val names = ops.calls.map { it.name }
        assertEquals("detectLinesV6", names.first())
        assertEquals(2, names.count { it == "recognizeV6" })
        assertTrue("v6 路线不应调 v5 识别", names.none { it == "recognizeV5" })
        assertTrue("v6 路线不应调 v5 语言解析", names.none { it == "resolveRecLangV5" })
    }

    @Test
    fun `rt-detr 路线分两批识别气泡`() = runTest {
        ops.bubbleCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        val cfg = config(det = DetEngine.RT_DETR_V2, ocr = OcrEngine.MangaOcr)
        pipeline(host, cfg, this).run(bitmap())

        val names = ops.calls.map { it.name }
        assertEquals("detectBubblesRTDetr", names.first())
        assertEquals(2, names.count { it == "recognizeCroppedBubbles" })
    }

    /**
     * RT 路线「气泡太少」的出口：**把已检测的裁剪结果交回调用方复用**，而不是回收掉让调用方
     * 再检测一遍 —— 普通路径（气泡少的页面恒定走它）本来要付两次整页 RT 前向。
     *
     * 契约有两半，缺一不可：① 带着裁剪图返回；② 管线**不**回收（调用方要么拿去识别、
     * 要么自己 recycle），所以这里断言「还没被回收」，由测试自己收尾。
     */
    @Test
    fun `rt-detr 气泡等于阈值时交回检测结果且不回收`() = runTest {
        val threshold = IncrementalBatchPipeline.INCREMENTAL_THRESHOLD
        ops.bubbleCount = threshold   // == INCREMENTAL_THRESHOLD，判定是 > 而非 >=
        val host = FakeHost(ctx, FakeTranslator())
        val cfg = config(det = DetEngine.RT_DETR_V2, ocr = OcrEngine.MangaOcr)

        val outcome = pipeline(host, cfg, this).run(bitmap())

        val reusable = outcome as BatchOutcome.DetectedNotBatched
        assertEquals(threshold, reusable.bubbles.size)
        assertEquals("只检测一次，识别交给调用方", 1, ops.calls.count { it.name == "detectBubblesRTDetr" })
        assertEquals(0, ops.calls.count { it.name == "recognizeCroppedBubbles" })
        assertTrue(
            "裁剪图不能被管线回收（调用方要拿去复用）",
            reusable.bubbles.none { it.croppedBitmap.isRecycled }
        )
        reusable.bubbles.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
    }

    /**
     * ⚠️ RT-DETR + manga-ocr 路径**不做横竖判断**：方向完全来自 `rtTextDirection`（两态设置）。
     *
     * 契约两半：
     * ① 识别阶段收到的是 `rtTextDirection`（不是 `textDirection`）；
     * ② 上屏的气泡方向就是它 —— 用户把「竖排方向」设成左→右时，RT 路径**不能**跟着变
     *    （日文竖排恒右→左；旧实现还会用 h>w 猜方向，多列竖排的宽气泡必反）。
     */
    @Test
    fun `rt-detr 渲染方向来自 rtTextDirection 而非竖排方向`() = runTest {
        ops.bubbleCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        val cfg = config(
            det = DetEngine.RT_DETR_V2, ocr = OcrEngine.MangaOcr,
            textDirection = TextDirection.VERTICAL_LR,       // 用户把竖排方向设成左→右
            rtTextDirection = TextDirection.VERTICAL_RL,     // RT 设置：竖排右→左（默认）
        )
        pipeline(host, cfg, this).run(bitmap())

        assertEquals(TextDirection.VERTICAL_RL, ops.lastRtDirection)
        assertTrue("RT 路线必须有气泡上屏", host.bubbleDirections.isNotEmpty())
        assertTrue(
            "RT 气泡方向必须是 rtTextDirection（右→左），实际 ${host.bubbleDirections.distinct()}",
            host.bubbleDirections.all { it == TextDirection.VERTICAL_RL }
        )
    }

    /** RT 设置选「横排渲染」时：气泡方向=横排，且识别阶段收到的也是横排。 */
    @Test
    fun `rt-detr 选择横排时气泡方向为横排`() = runTest {
        ops.bubbleCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        val cfg = config(
            det = DetEngine.RT_DETR_V2, ocr = OcrEngine.MangaOcr,
            rtTextDirection = TextDirection.HORIZONTAL,
        )
        pipeline(host, cfg, this).run(bitmap())

        assertEquals(TextDirection.HORIZONTAL, ops.lastRtDirection)
        assertTrue(host.bubbleDirections.isNotEmpty())
        assertTrue(
            "应全部横排，实际 ${host.bubbleDirections.distinct()}",
            host.bubbleDirections.all { it == TextDirection.HORIZONTAL }
        )
    }

    /** PP-OCR 路径**不受 RT 设置影响**：仍用 `textDirection`（PP 自己判横竖，本项对它无效）。 */
    @Test
    fun `pp 路线不看 rtTextDirection`() = runTest {
        ops.lineCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        val cfg = config(
            det = DetEngine.PP_OCR_V5, ocr = OcrEngine.PPOcrV5,
            textDirection = TextDirection.VERTICAL_LR,
            rtTextDirection = TextDirection.HORIZONTAL,   // 只对 RT 生效 → 这里不该有影响
        )
        pipeline(host, cfg, this).run(bitmap())

        // fake 文字块 isVertical=true（见 fakeLines→toTextLine 的映射）→ 方向应取 textDirection=LR
        assertTrue(host.bubbleDirections.isNotEmpty())
        assertTrue(
            "PP 路线应保持竖排方向设置 LR，实际 ${host.bubbleDirections.distinct()}",
            host.bubbleDirections.all { it == TextDirection.VERTICAL_LR }
        )
    }

    @Test
    fun `第一批完整结果会上屏`() = runTest {
        ops.lineCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        pipeline(host, config(), this).run(bitmap())

        assertTrue("首批结果必须上屏（这是分批的意义）", host.batchResults.isNotEmpty())
    }

    // ---------- 上下文回滚 ----------

    @Test
    fun `分批结束后上下文回滚到翻译前`() = runTest {
        ops.lineCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        host.history.add("预置原文" to "预置译文")
        val before = host.history.size

        pipeline(host, config(), this).run(bitmap())

        assertEquals("分批不得污染后续页面的上下文", before, host.history.size)
    }

    // ---------- 取消 ----------

    @Test
    fun `取消时抛 TranslationCancelledException 而非当作失败`() = runTest {
        ops.lineCount = 10
        val host = FakeHost(ctx, FakeTranslator())
        host.cancelled = true

        var thrown = false
        try {
            pipeline(host, config(), this).run(bitmap())
        } catch (e: TranslationCancelledException) {
            thrown = true
        }
        assertTrue("取消必须重抛专用异常，否则会回退重跑 OCR", thrown)
        assertTrue("取消必须等待并行 OCR 退出后回收所有裁剪图", ops.ownedCrops.all { it.isRecycled })
    }

    // ---------- 文本级缓存统计口径 ----------

    @Test
    fun memoryFailureDoesNotFallbackAndRecyclesBothBatches() = runTest {
        for ((det, ocr) in listOf(DetEngine.PP_OCR_V5 to OcrEngine.PPOcrV5, DetEngine.PP_OCR_V6 to OcrEngine.PPOcrV6)) {
            ops = FakeOps().apply {
                lineCount = 10
                recFailure = OcrMemoryException("simulated allocation failure")
            }
            val host = FakeHost(ctx, FakeTranslator())
            try {
                pipeline(host, config(det = det, ocr = ocr), this).run(bitmap())
                org.junit.Assert.fail("memory failure must propagate instead of returning NotApplicable")
            } catch (e: OcrMemoryException) {
                assertTrue(e.diagnostic.contains("allocation"))
            }
            assertEquals(1, ops.calls.count { it.name.startsWith("recognizeV") })
            assertTrue(ops.ownedCrops.isNotEmpty())
            assertTrue("including crops waiting for second OCR", ops.ownedCrops.all { it.isRecycled })
            assertTrue(host.partialRenders.isEmpty())
            assertTrue(host.errors.any { it.toString() == ctx.getString(R.string.error_ocr_memory) })
        }
    }

    @Test
    fun secondBatchMemoryFailureIsTerminalAndRecyclesCompletedAndFailedCrops() = runTest {
        for ((det, ocr) in listOf(DetEngine.PP_OCR_V5 to OcrEngine.PPOcrV5, DetEngine.PP_OCR_V6 to OcrEngine.PPOcrV6)) {
            ops = FakeOps().apply {
                lineCount = 10
                recFailure = OcrMemoryException("second batch allocation")
                failureOnCall = 1
            }
            val host = FakeHost(ctx, FakeTranslator())
            // Production hosts use a supervisor scope: the failed worker is observed via await.
            supervisorScope {
                try {
                    pipeline(host, config(det = det, ocr = ocr), this).run(bitmap())
                    org.junit.Assert.fail("second-batch failure must not trigger ordinary OCR")
                } catch (e: OcrMemoryException) {
                    assertEquals("second batch allocation", e.diagnostic)
                }
            }
            assertEquals(2, ops.calls.count { it.name.startsWith("recognizeV") })
            assertTrue(ops.ownedCrops.all { it.isRecycled })
            assertTrue(host.errors.any { it.toString() == ctx.getString(R.string.error_ocr_memory) })
        }
    }

    private fun bubble(text: String, top: Int = 0) = BubbleRegion(
        rect = Rect(0, top, 100, top + 50),
        texts = listOf(text),
        fontSize = 20f,
        direction = TextDirection.HORIZONTAL,
    )

    private fun cachePipeline(host: FakeHost) = IncrementalBatchPipeline(
        host,
        kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher()),
        config(),
        ops,
    )

    @Test
    fun cacheStats_coldCache_countsCandidatesAndNoHits() = runTest {
        val p = cachePipeline(FakeHost(ctx, FakeTranslator()))
        p.translateWithCache(listOf(bubble("あ"), bubble("い")))
        assertEquals("有文字的气泡都计入分母", 2, p.cacheStats.candidates)
        assertEquals("冷缓存不该有命中", 0, p.cacheStats.hits)
    }

    @Test
    fun cacheStats_warmCache_countsExactHit() = runTest {
        val host = FakeHost(ctx, FakeTranslator())
        cachePipeline(host).translateWithCache(listOf(bubble("あ")))   // 预热：结果写进 host.cache
        val p = cachePipeline(host)
        p.translateWithCache(listOf(bubble("あ")))
        assertEquals(1, p.cacheStats.candidates)
        assertEquals("命中必须被计数", 1, p.cacheStats.hits)
    }

    /**
     * 符号气泡由 `translateBubbles` 直接以原文当译文产出，**也**会被放进 `fromCache` 那个列表。
     * 若把"在 fromCache 里"当成命中，分子会虚高、用户看到"命中 5/5"却全是标点。
     */
    @Test
    fun cacheStats_symbolOnly_countsAsCandidateNotAsHit() = runTest {
        val p = cachePipeline(FakeHost(ctx, FakeTranslator()))
        p.translateWithCache(listOf(bubble("!!!")))
        assertEquals("符号气泡有文字（只是没语义）-> 计入分母", 1, p.cacheStats.candidates)
        assertEquals("符号气泡不是缓存命中", 0, p.cacheStats.hits)
    }

    @Test
    fun cacheStats_blankBubbles_areExcluded() = runTest {
        val p = cachePipeline(FakeHost(ctx, FakeTranslator()))
        p.translateWithCache(listOf(bubble("   "), bubble("")))
        assertEquals("空白气泡不参与判定", 0, p.cacheStats.candidates)
    }

    /** 一条路线会调两次 `translateWithCache`（两批）-> 统计必须相加。 */
    @Test
    fun cacheStats_accumulateAcrossBatches() = runTest {
        val p = cachePipeline(FakeHost(ctx, FakeTranslator()))
        p.translateWithCache(listOf(bubble("あ"), bubble("い")))
        p.translateWithCache(listOf(bubble("う")))
        assertEquals(3, p.cacheStats.candidates)
    }

    @Test
    fun translateWithCache_isolatesByLanguageAndEngineScope() = runTest {
        val sharedCache = RegionCacheManager()
        var realCalls = 0
        val ccPassthrough = object : TranslationTextAPI {
            override val effectiveEngineName: String = "ChineseConversion"
            override fun getTranslation(
                text: String, sourceLanguage: String, targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) = callback(TranslationResult.Success(text))
            override fun cancelTranslation() {}
            override fun release() {}
        }
        val realTranslator = object : TranslationTextAPI {
            override val effectiveEngineName: String = "OpenAITranslation"
            override fun getTranslation(
                text: String, sourceLanguage: String, targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) {
                realCalls++
                callback(TranslationResult.Success("等等我！"))
            }
            override fun cancelTranslation() {}
            override fun release() {}
        }

        val host1 = object : BatchPipelineHost by FakeHost(ctx, ccPassthrough) {
            override fun textCache() = sharedCache
        }
        val p1 = IncrementalBatchPipeline(
            host1,
            kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher()),
            config().copy(sourceLang = "zh-TW", targetLang = "zh"),
            ops,
        )
        val first = p1.translateWithCache(listOf(bubble("WAIT FOR ME!")))
        assertEquals("WAIT FOR ME!", first.single().translatedText)

        val host2 = object : BatchPipelineHost by FakeHost(ctx, realTranslator) {
            override fun textCache() = sharedCache
        }
        val p2 = IncrementalBatchPipeline(
            host2,
            kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher()),
            config().copy(sourceLang = "en", targetLang = "zh"),
            ops,
        )
        val second = p2.translateWithCache(listOf(bubble("WAIT FOR ME!")))
        assertEquals("切换语言/引擎后绝不能命中旧作用域缓存", 0, p2.cacheStats.hits)
        assertEquals(1, realCalls)
        assertEquals("等等我！", second.single().translatedText)
    }

    @Test
    fun translateWithCache_skipTextCache_bypassesStaleEntryAndOverwritesCache() = runTest {
        var calls = 0
        var nextReply = "旧错译"
        val dynamicTranslator = object : TranslationTextAPI {
            override val effectiveEngineName: String = "DynamicEngine"
            override fun getTranslation(
                text: String, sourceLanguage: String, targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) {
                calls++
                callback(TranslationResult.Success(nextReply))
            }
            override fun cancelTranslation() {}
            override fun release() {}
        }
        val host = FakeHost(ctx, dynamicTranslator)

        // 第 1 次写入旧错译
        val p1 = IncrementalBatchPipeline(
            host,
            kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher()),
            config().copy(sourceLang = "en", targetLang = "zh", skipTextCache = false),
            ops,
        )
        assertEquals("旧错译", p1.translateWithCache(listOf(bubble("WAIT FOR ME!"))).single().translatedText)
        assertEquals(1, calls)

        // 第 2 次手动重译：skipTextCache = true 必须跳过缓存、调真实 API，并覆盖旧缓存
        nextReply = "等等我！"
        val p2 = IncrementalBatchPipeline(
            host,
            kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher()),
            config().copy(sourceLang = "en", targetLang = "zh", skipTextCache = true),
            ops,
        )
        val retranslated = p2.translateWithCache(listOf(bubble("WAIT FOR ME!")))
        assertEquals(0, p2.cacheStats.hits)
        assertEquals(2, calls)
        assertEquals("等等我！", retranslated.single().translatedText)

        // 第 3 次普通翻译：命中被新译文覆盖后的缓存，不再返回旧错译
        nextReply = "不应被调用"
        val p3 = IncrementalBatchPipeline(
            host,
            kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher()),
            config().copy(sourceLang = "en", targetLang = "zh", skipTextCache = false),
            ops,
        )
        val cachedAgain = p3.translateWithCache(listOf(bubble("WAIT FOR ME!")))
        assertEquals(1, p3.cacheStats.hits)
        assertEquals(2, calls)
        assertEquals("等等我！", cachedAgain.single().translatedText)
    }
}
