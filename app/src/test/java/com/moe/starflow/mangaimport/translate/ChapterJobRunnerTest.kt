package com.moe.starflow.mangaimport.translate

import com.moe.starflow.translate.batch.ChapterJobRunner
import com.moe.starflow.translate.batch.ChapterJobState
import com.moe.starflow.translate.batch.ChapterTaskStage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * 章节批量流水线的守卫（纯 JVM，无 Android 依赖）。
 *
 * 钉死四条用户口径：
 * 1. **OCR 串行**（引擎单例，绝不能并发）
 * 2. **翻译并发** 且 **OCR 与 API 请求重叠**（「第一页 OCR 结束发出请求后立刻开始第二页 OCR」）
 * 3. **按章暂停/取消**：暂停只停取页（队列留着＝「等待」），取消丢队列、在途页跑完
 * 4. **暂停/取消不影响别的章**（多章同时提交时按提交顺序排队）
 */
class ChapterJobRunnerTest {

    @Test
    fun repeatedResumeDoesNotRequeueTheRunningChapter() = runBlocking {
        // 共用事件循环：先连续操作状态，再让工人启动，覆盖两页之间没有在途项的窗口。
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 2 },
                ocr = { page -> page },
                translate = { _, _ -> true },
            )
            runner.submit(0, listOf(1))
            runner.pause(0)
            runner.submit(1, listOf(2))
            runner.resume(0)
            runner.resume(1)
            assertEquals(ChapterJobState.RUNNING, runner.stateOf(1))
            assertEquals(ChapterJobState.QUEUED, runner.stateOf(0))
            awaitIdle(runner)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun chapters_waitForEveryPreviousRequest_andFollowSubmissionOrder() = runBlocking {
        val scope = newScope()
        try {
            val gates = (1..4).associateWith { CompletableDeferred<Unit>() }
            val started = (1..4).associateWith { CompletableDeferred<Unit>() }
            val prepared = Collections.synchronizedList(mutableListOf<Int>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 3 },
                ocr = { page -> prepared += page; page },
                translate = { page, _ ->
                    started.getValue(page).complete(Unit)
                    gates.getValue(page).await()
                    true
                },
            )
            runner.submit(7, listOf(1, 2))
            runner.submit(2, listOf(3))
            runner.submit(4, listOf(4))
            withTimeout(4_000) { started.getValue(1).await(); started.getValue(2).await() }
            assertEquals(ChapterJobState.QUEUED, runner.stateOf(2))
            assertEquals(ChapterJobState.QUEUED, runner.stateOf(4))
            assertTrue(runner.runningOwnedPages().containsAll(listOf(3, 4)))
            delay(200)
            assertEquals("下一章连准备阶段也必须等待", listOf(1, 2), prepared.toList())

            gates.getValue(2).complete(Unit)
            withTimeout(4_000) { while (runner.jobOf(7)?.done != 1) delay(10) }
            delay(200)
            assertFalse("上一章最后一个请求未返回时不能放行", started.getValue(3).isCompleted)
            gates.getValue(1).complete(Unit)
            withTimeout(4_000) { started.getValue(3).await() }
            assertEquals(ChapterJobState.DONE, runner.stateOf(7))
            assertEquals(ChapterJobState.RUNNING, runner.stateOf(2))
            assertEquals(ChapterJobState.QUEUED, runner.stateOf(4))
            assertFalse(started.getValue(4).isCompleted)
            gates.getValue(3).complete(Unit)
            withTimeout(4_000) { started.getValue(4).await() }
            gates.getValue(4).complete(Unit)
            awaitIdle(runner)
            assertEquals(listOf(1, 2, 3, 4), prepared.toList())
            assertTrue(runner.jobs.value.all { it.state == ChapterJobState.DONE })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pauseDrainsCurrentChapter_resumeDoesNotPreemptNextChapter() = runBlocking {
        val scope = newScope()
        try {
            val first = CompletableDeferred<Unit>()
            val next = CompletableDeferred<Unit>()
            val secondPrepared = CompletableDeferred<Unit>()
            val allowSecondPreparation = CompletableDeferred<Unit>()
            val started = (1..3).associateWith { CompletableDeferred<Unit>() }
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 3 },
                ocr = { page ->
                    if (page == 2) {
                        secondPrepared.complete(Unit)
                        allowSecondPreparation.await()
                    }
                    page
                },
                translate = { page, _ ->
                    started.getValue(page).complete(Unit)
                    when (page) {
                        1 -> first.await()
                        3 -> next.await()
                    }
                    true
                },
            )
            runner.submit(0, listOf(1, 2))
            withTimeout(4_000) { started.getValue(1).await(); secondPrepared.await() }
            runner.pause(0)
            runner.submit(1, listOf(3))
            allowSecondPreparation.complete(Unit)
            delay(200)
            assertEquals(ChapterJobState.QUEUED, runner.stateOf(1))
            assertFalse(started.getValue(3).isCompleted)
            first.complete(Unit)
            withTimeout(4_000) { started.getValue(3).await() }
            assertEquals(ChapterJobState.PAUSED, runner.stateOf(0))
            runner.resume(0)
            assertEquals(ChapterJobState.QUEUED, runner.stateOf(0))
            delay(200)
            assertFalse("恢复或重新提交不能抢占当前章", started.getValue(2).isCompleted)
            next.complete(Unit)
            awaitIdle(runner)
            assertTrue(started.getValue(2).isCompleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelWaitingChapter_skipsIt_andActiveCancellationWaitsForCleanup() = runBlocking {
        val scope = newScope()
        try {
            val started = CompletableDeferred<Unit>()
            val cleanupStarted = CompletableDeferred<Unit>()
            val cleanupFinished = CompletableDeferred<Unit>()
            val prepared = Collections.synchronizedList(mutableListOf<Int>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 3 },
                ocr = { page -> prepared += page; page },
                translate = { page, _ ->
                    if (page == 1) {
                        started.complete(Unit)
                        try {
                            CompletableDeferred<Unit>().await()
                        } finally {
                            withContext(NonCancellable) {
                                cleanupStarted.complete(Unit)
                                cleanupFinished.await()
                            }
                        }
                    }
                    true
                },
            )
            runner.submit(0, listOf(1))
            withTimeout(4_000) { started.await() }
            runner.submit(1, listOf(2))
            runner.submit(2, listOf(3))
            runner.cancel(1)
            assertEquals(ChapterJobState.CANCELLED, runner.stateOf(1))
            assertFalse(2 in runner.waitingPages.value)
            runner.cancel(0)
            withTimeout(4_000) { cleanupStarted.await() }
            delay(200)
            assertEquals("取消正在收尾时，下一章仍需等待", listOf(1), prepared.toList())
            assertEquals(ChapterJobState.QUEUED, runner.stateOf(2))
            cleanupFinished.complete(Unit)
            awaitIdle(runner)
            assertEquals(listOf(1, 3), prepared.toList())
            assertEquals(ChapterJobState.DONE, runner.stateOf(2))
        } finally {
            scope.cancel()
        }
    }

    /** 等 runner 空下来（带超时兜底防挂死）。 */
    private suspend fun awaitIdle(runner: ChapterJobRunner<Int>, timeoutMs: Long = 8_000) {
        withTimeout(timeoutMs) {
            while (runner.isBusy()) delay(10)
        }
    }

    private fun newScope() = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // ===== 1. OCR 串行 + 翻译并发 =====

    @Test
    fun ocr_isSerialized_translateIsConcurrent() = runBlocking {
        val scope = newScope()
        try {
            val ocrNow = AtomicInteger()
            val ocrMax = AtomicInteger()
            val trNow = AtomicInteger()
            val trMax = AtomicInteger()
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 3 },
                ocr = { page ->
                    ocrMax.set(max(ocrMax.get(), ocrNow.incrementAndGet()))
                    delay(15)
                    ocrNow.decrementAndGet()
                    page
                },
                translate = { _, _ ->
                    trMax.set(max(trMax.get(), trNow.incrementAndGet()))
                    delay(40)
                    trNow.decrementAndGet()
                    true
                },
            )
            runner.submit(chapterIndex = 0, pages = (1..9).toList())
            awaitIdle(runner)

            assertEquals("OCR 必须串行（引擎是单例）", 1, ocrMax.get())
            assertTrue("翻译应该并发起来，实测最大并发 ${trMax.get()}", trMax.get() >= 2)
            assertTrue("并发数不得超过设置值 3，实测 ${trMax.get()}", trMax.get() <= 3)
            assertEquals(1, runner.jobs.value.size)
            assertEquals(ChapterJobState.DONE, runner.jobs.value.single().state)
            assertEquals(9, runner.jobs.value.single().done)
        } finally {
            scope.cancel()
        }
    }

    // ===== 2. OCR 与翻译重叠（流水线） =====

    @Test
    fun ocrOfNextPage_startsBeforeTranslateOfPreviousFinishes() = runBlocking {
        val scope = newScope()
        try {
            val pages = 6
            val ocrFinished = AtomicInteger()
            val sawOverlap = AtomicBoolean(false)
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 3 },
                ocr = { page ->
                    delay(25)
                    ocrFinished.incrementAndGet()
                    page
                },
                translate = { _, _ ->
                    // 翻译开始时如果 OCR 还没全做完 → 说明两者重叠了
                    if (ocrFinished.get() < pages) sawOverlap.set(true)
                    delay(30)
                    true
                },
            )
            runner.submit(chapterIndex = 0, pages = (1..pages).toList())
            awaitIdle(runner)
            assertTrue("OCR 必须与翻译请求重叠（否则就是逐页串行）", sawOverlap.get())
        } finally {
            scope.cancel()
        }
    }

    // ===== 3. 等待标签 =====

    @Test
    fun waitingPages_reflectsQueuedPagesOnly() = runBlocking {
        val scope = newScope()
        try {
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(60); page },
                translate = { _, _ -> delay(60); true },
            )
            runner.submit(chapterIndex = 0, pages = listOf(1, 2, 3, 4))
            // 刚开始：除了在途的那一页，其它都还在「等待」
            delay(30)
            val waiting = runner.waitingPages.value
            assertTrue("应有等待中的页，实际 $waiting", waiting.isNotEmpty())
            assertTrue("已开始翻的页不该标等待，实际 $waiting", waiting.size < 4)
            awaitIdle(runner)
            assertTrue("跑完就没有等待页了", runner.waitingPages.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    // ===== 4. 按章暂停：队列留着、别的章继续 =====

    @Test
    fun pause_stopsThatChapterButOthersKeepGoing() = runBlocking {
        val scope = newScope()
        try {
            val translated = Collections.synchronizedList(mutableListOf<Int>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(10); page },
                translate = { page, _ ->
                    translated += page
                    delay(25)
                    true
                },
            )
            runner.submit(chapterIndex = 0, pages = listOf(1, 2, 3, 4))
            runner.submit(chapterIndex = 1, pages = listOf(11, 12))
            delay(40)
            val beforePause = runner.jobOf(0)?.done ?: 0
            runner.pause(0)
            // ⚠️ **在途的那一页照旧跑完**（设计口径：暂停只停"取页"，已经发出去的请求不作废）——
            // 并发 1 时最多再多落地 1 页。真正要钉死的是「之后就再也不前进」。
            delay(250)
            val settledAfterPause = runner.jobOf(0)?.done ?: 0
            delay(250)
            val settledLater = runner.jobOf(0)?.done ?: 0

            assertEquals(ChapterJobState.PAUSED, runner.stateOf(0))
            assertTrue(
                "暂停后最多只该有在途的 1 页落地：before=$beforePause after=$settledAfterPause",
                settledAfterPause <= beforePause + 1
            )
            assertEquals("暂停后不该再前进", settledAfterPause, settledLater)
            assertTrue("暂停的章仍有等待页", runner.waitingPages.value.any { it in 1..4 })
            assertEquals("暂停的那章不该挡住别的章", ChapterJobState.DONE, runner.stateOf(1))

            runner.resume(0)
            awaitIdle(runner)
            assertEquals(ChapterJobState.DONE, runner.stateOf(0))
            assertTrue("恢复后 1..4 都要翻到，实际 $translated", translated.containsAll(listOf(1, 2, 3, 4)))
        } finally {
            scope.cancel()
        }
    }

    // ===== 5. 取消：丢等待、留已完成 =====

    @Test
    fun cancel_dropsWaitingPages_keepsFinishedOnes() = runBlocking {
        val scope = newScope()
        try {
            val finishRecords = Collections.synchronizedList(mutableListOf<Triple<Int, Int, Boolean>>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(10); page },
                translate = { _, _ -> delay(40); true },
                onJobFinished = { chapter, ok, total, cancelled -> finishRecords += Triple(chapter, ok, cancelled) },
            )
            runner.submit(chapterIndex = 0, pages = listOf(1, 2, 3, 4, 5, 6))
            delay(90)
            val doneBefore = runner.jobOf(0)?.done ?: 0
            assertTrue("取消前应该已经翻了一部分", doneBefore >= 1)
            runner.cancel(0)
            awaitIdle(runner)

            assertEquals(ChapterJobState.CANCELLED, runner.stateOf(0))
            assertTrue("取消后不该再有等待页", runner.waitingPages.value.isEmpty())
            assertTrue("已完成的页数不该被取消抹掉", (runner.jobOf(0)?.done ?: 0) >= doneBefore)
            assertEquals(1, finishRecords.size)
            assertEquals(0, finishRecords.single().first)
            assertTrue("取消要如实上报 cancelled=true", finishRecords.single().third)
        } finally {
            scope.cancel()
        }
    }

    // ===== 6. 收尾后可再次提交（通道重建） =====

    @Test
    fun canSubmitAgainAfterPipelineFinished() = runBlocking {
        val scope = newScope()
        try {
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 2 },
                ocr = { page -> delay(5); page },
                translate = { _, _ -> delay(5); true },
            )
            runner.submit(0, listOf(1, 2))
            awaitIdle(runner)
            assertFalse(runner.isBusy())

            // ⚠️ 通道是一次性的：跑完后再提交必须能重新工作（换新通道）
            runner.submit(1, listOf(3, 4))
            awaitIdle(runner)
            assertEquals(ChapterJobState.DONE, runner.stateOf(1))
            assertEquals(2, runner.jobOf(1)?.done)
        } finally {
            scope.cancel()
        }
    }

    // ===== 7. 在途项可查（宿主用它避免把别人在翻的页当残留状态清掉） =====

    @Test
    fun inFlightPages_exposesRunningItems() = runBlocking {
        val scope = newScope()
        try {
            val gate = java.util.concurrent.CountDownLatch(1)
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(5); page },
                translate = { _, _ ->
                    // 卡住翻译阶段，让在途项稳定停留在翻译中
                    withContext(Dispatchers.IO) { gate.await() }
                    true
                },
            )
            runner.submit(0, listOf(7, 8, 9))
            // 等到真的有一项进了翻译阶段
            withTimeout(4_000) {
                while (runner.inFlightPages().isEmpty()) delay(10)
            }
            val busy = runner.inFlightPages()
            assertTrue("在途项要能被查到，实际 $busy", busy.isNotEmpty())
            assertTrue("在途页号必须在提交的范围内，实际 $busy", busy.all { it in 7..9 })

            gate.countDown()
            awaitIdle(runner)
            assertTrue("收尾后在途必须清空", runner.inFlightPages().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    // ===== 8. 掐掉流水线要给被中止的章派发收尾事件 =====

    @Test
    fun shutdown_reportsAbortedChaptersAsCancelled() = runBlocking {
        val scope = newScope()
        try {
            val finishRecords = Collections.synchronizedList(mutableListOf<Triple<Int, Int, Boolean>>())
            val gate = java.util.concurrent.CountDownLatch(1)
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(5); page },
                translate = { _, _ ->
                    withContext(Dispatchers.IO) { gate.await() }
                    true
                },
                onJobFinished = { chapter, ok, total, cancelled -> finishRecords += Triple(chapter, ok, cancelled) },
            )
            runner.submit(0, listOf(1, 2, 3))
            runner.submit(1, listOf(4, 5, 6))
            withTimeout(4_000) {
                while (runner.jobs.value.none { it.state == ChapterJobState.RUNNING }) delay(10)
            }
            // ⚠️ 关掉流水线必须给**每个还没收尾的章**报一次 cancelled：否则那一刻标着「翻译中」的
            // 行没人负责退回「未翻译」→ 永久卡在翻译中、面板看着像还在跑
            runner.shutdown()

            assertEquals("两个在跑的章都要被中止上报", 2, finishRecords.size)
            assertTrue("中止上报必须带 cancelled=true", finishRecords.all { it.third })
            assertTrue("收尾后在途必须清空", runner.inFlightPages().isEmpty())
            assertFalse(runner.isBusy())
            gate.countDown()
        } finally {
            scope.cancel()
        }
    }

    // ===== 9. 每一页都必须结算（防"静默跳过"复活） =====

    /**
     * 用户报的「进度从 0 涨到 10，但什么都没翻、卡片翻完就消失」就是**页被静默结算**：
     * 进度在涨（done+1），可这一页既没翻、也没记失败、日志还是空的。
     *
     * 这条钉死：翻译阶段返回 false（= 这一页没翻出来）时，**每一页仍然要走到结算**
     * （done 必须走满 total、ok 如实为 0），且不能在途表里留下残项。
     */
    @Test
    fun everyPageSettles_evenWhenTranslateFailsImmediately() = runBlocking {
        val scope = newScope()
        try {
            val finished = Collections.synchronizedList(mutableListOf<Triple<Int, Int, Int>>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 3 },
                ocr = { page -> delay(5); page },
                // 全部"翻失败"（等价于每页都在翻译阶段直接返回 false）
                translate = { _, _ -> false },
                onJobFinished = { chapter, ok, total, _ -> finished += Triple(chapter, ok, total) },
            )
            runner.submit(0, (1..6).toList())
            awaitIdle(runner)

            val job = runner.jobOf(0)!!
            assertEquals("失败的页也必须结算，否则任务永远收不了尾", 6, job.done)
            assertEquals(ChapterJobState.DONE, job.state)
            assertEquals("收尾要如实上报成功 0 页", Triple(0, 0, 6), finished.single())
            assertTrue("收尾后在途必须清空", runner.inFlightPages().isEmpty())
            assertTrue("收尾后阶段表也要清空", runner.inFlightTasks.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    // ===== 10. 阶段（识别中 / 翻译中）可查 =====

    /**
     * 用户口径：「进行中的状态只包含两个：**识别中（OCR）**和**翻译中**，提示系统和历史记录
     * 要分清楚这两个状态」——两个阶段必须能从 runner 查出来，且切换阶段时立刻更新。
     */
    @Test
    fun stage_isOcrWhileRecognizing_andTranslateWhileRequesting() = runBlocking {
        val scope = newScope()
        try {
            val ocrGate = java.util.concurrent.CountDownLatch(1)
            val trGate = java.util.concurrent.CountDownLatch(1)
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page ->
                    withContext(Dispatchers.IO) { ocrGate.await() }
                    page
                },
                translate = { _, _ ->
                    withContext(Dispatchers.IO) { trGate.await() }
                    true
                },
            )
            runner.submit(0, listOf(5))
            withTimeout(4_000) { while (runner.ocrPages().isEmpty()) delay(10) }
            assertTrue("识别阶段必须报「识别中」，实际 ${runner.ocrPages()}", runner.ocrPages().contains(5))
            assertTrue("还没进翻译阶段，不该有「翻译中」", runner.translatingPages().isEmpty())
            assertEquals(ChapterTaskStage.OCR, runner.inFlightTasks.value.single().stage)

            ocrGate.countDown()
            withTimeout(4_000) { while (runner.translatingPages().isEmpty()) delay(10) }
            assertTrue(
                "翻译阶段必须报「翻译中」，实际 ${runner.translatingPages()}",
                runner.translatingPages().contains(5)
            )
            assertTrue("进入翻译后就不该再算「识别中」", runner.ocrPages().isEmpty())
            assertEquals(ChapterTaskStage.TRANSLATE, runner.inFlightTasks.value.single().stage)

            trGate.countDown()
            awaitIdle(runner)
            assertTrue("收尾后阶段表必须清空", runner.inFlightTasks.value.isEmpty())
        } finally {
            scope.cancel()        }
    }

    // ===== 10b. 「识别中」同一时刻只能有 1 页（预取中的页算「等待」） =====

    /**
     * ⚠️ 回归守卫（2026-09-28 用户追问「为什么第一次启动会同时显示 3 个识别中？OCR 不是串行吗」）：
     * 泵会把后面几页**预取**进流水线（在途表里有它们、但还排在 OCR 通道里 / 泵正等着交班）。
     * 曾经泵一取页就标「识别中」→ 屏幕上同时 3 个「识别中」，与"OCR 串行"直接矛盾。
     *
     * 现在：真正在识别工人手里的才是 `OCR`（恒 ≤1），预取中的是 `QUEUED`（界面显示「等待」）。
     */
    @Test
    fun onlyOnePageIsInOcrStage_whilePipelinePrefetches() = runBlocking {
        val scope = newScope()
        try {
            val ocrGate = java.util.concurrent.CountDownLatch(1)
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page ->
                    withContext(Dispatchers.IO) { ocrGate.await() }
                    page
                },
                translate = { _, _ -> true },
            )
            runner.submit(0, (1..6).toList())
            withTimeout(4_000) { while (runner.ocrPages().isEmpty()) delay(10) }
            delay(200)   // 让泵把能预取的都预取掉（通道容量 0 → 深度很小，但预取项一定存在）

            assertEquals(
                "「识别中」恒 ≤1 页（OCR 是单例、必须串行），实际 ${runner.ocrPages()}",
                1, runner.ocrPages().size
            )
            assertTrue(
                "预取中的页必须报 QUEUED（界面显示「等待」），实际 ${runner.inFlightTasks.value.map { it.page to it.stage }}",
                runner.queuedPages().isNotEmpty()
            )
            assertTrue("预取中的页绝不能算「识别中」", runner.queuedPages().none { it in runner.ocrPages() })
            assertTrue("没有工人接手，此时不该有「翻译中」", runner.translatingPages().isEmpty())
            assertTrue(
                "在途页总数 = 1 识别中 + 预取等待（+ 至多 1 页在泵手上）",
                runner.inFlightPages().size <= 3
            )

            ocrGate.countDown()
            awaitIdle(runner)
        } finally {
            scope.cancel()
        }
    }

    // ===== 10c. 取消 = 在途页强制结束、不等待、只收尾一次 =====

    /**
     * 用户口径（2026-09-28）：「取消 = 正在识别 / 正在等 API 的那页**强制结束、不入库、不等待**，
     * 与手动/自动/增量打开面板或退出阅读器时一样」。
     *
     * 这条钉死三件事：
     * ① 取消**立刻**派发收尾事件（不等在途项 unwind —— 界面必须马上变回确定状态）；
     * ② 在途项被**单独掐掉**（API 一直不返回也拦得住），且不计成功；
     * ③ 在途项稍后结算时**不会再派发一次**收尾（宿主会被重复通知）。
     */
    @Test
    fun cancel_forceAbortsInFlight_immediatelyAndFinishesOnce() = runBlocking {
        val scope = newScope()
        try {
            val gate = java.util.concurrent.CountDownLatch(1)
            val finishes = Collections.synchronizedList(mutableListOf<Triple<Int, Int, Boolean>>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(5); page },
                translate = { _, _ ->
                    // 模拟"正在等 API 返回"：阻塞在非协程感知的等待上（和真实 HTTP 一样，
                    // 取消**不能**从中途打断它，但可以不再等它、不采用它的结果）
                    withContext(Dispatchers.IO) { gate.await() }
                    true
                },
                onJobFinished = { ch, ok, total, cancelled -> finishes += Triple(ch, ok, cancelled) },
            )
            runner.submit(0, (1..4).toList())
            withTimeout(4_000) { while (runner.translatingPages().isEmpty()) delay(10) }

            runner.cancel(0)
            // ⚠️ 用**同步性**断言"不等待"，不要用墙钟阈值（满负载/CI 上会假红）：
            // cancel() 是同步派发收尾事件的，返回时事件必须已经在手上。
            assertTrue("取消必须立刻收尾（用户口径：不等待）", finishes.isNotEmpty())
            assertTrue("取消要如实上报 cancelled=true", finishes.single().third)
            assertEquals(ChapterJobState.CANCELLED, runner.stateOf(0))

            // 放掉被卡的翻译（现实里 = HTTP 请求返回）→ 被掐掉的那一项自行结算
            gate.countDown()
            awaitIdle(runner)
            assertEquals("收尾事件只该派发一次（在途项稍后结算不得再派发）", 1, finishes.size)
            assertEquals("被强制结束的页不算成功", 0, finishes.single().second)
            assertTrue("收尾后在途必须清空", runner.inFlightPages().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    /**
     * ⚠️ 审查回归：`runningOwnedPages()` 只算**正在跑**那一章占住的页。
     *
     * 宿主的增量窗口用它去重（别重复翻同一页），用 `waitingPages`（含 PAUSED 章）的话，
     * 一个被暂停的章会把它的整条队列一直扣住 → 增量/自动模式永远挑不到那些页（直接判「队列耗尽」）。
     */
    @Test
    fun runningOwnedPages_excludesPausedChapterQueue() = runBlocking {
        val scope = newScope()
        try {
            val gate = java.util.concurrent.CountDownLatch(1)
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(5); page },
                translate = { page, _ ->
                    if (page == 1) withContext(Dispatchers.IO) { gate.await() }
                    true
                },
            )
            // 6 页（并发 1）：流水线最多吃掉 4 页（1 翻译中 + 1 卡在交班 + 1 在 OCR 通道 + 1 卡在 send），
            // 队列里必然还剩 ≥2 页 —— 这样"暂停后队列仍在"才是确定性的
            runner.submit(0, listOf(1, 2, 3, 4, 5, 6))
            withTimeout(4_000) { while (runner.waitingPages.value.isEmpty()) delay(10) }
            withTimeout(4_000) { while (runner.translatingPages().isEmpty()) delay(10) }
            runner.pause(0)
            val held = runner.waitingPages.value
            assertTrue("暂停后队列仍在（面板「等待」）", held.isNotEmpty())
            val owned = runner.runningOwnedPages()
            assertTrue(
                "暂停章的队列页不许算作「正在跑占住」：owned=$owned waiting=$held",
                owned.none { it in held },
            )
            gate.countDown()
            // 先取消：暂停的章队列还在 → isBusy() 一直为 true（暂停=队列留着，面板仍显示「等待」）
            runner.cancel(0)
            awaitIdle(runner)
        } finally {
            scope.cancel()
        }
    }

    // ===== 12. 审查回归：shutdown 后再提交 / 取消后立刻重提交 / 识别中被取消 =====

    /**
     * ⚠️ 审查回归（CRITICAL）：`shutdown()` 关了通道却**没置 `channelsClosed = true`**，
     * 于是之后任何 `submit()` 都会复用已关闭的通道 —— 泵 `send` 抛 `ClosedSendChannelException`，
     * 异常抛在应用级 scope 的协程里（无异常处理器）= **崩进程 / 任务永久卡在进行中**。
     */
    @Test
    fun canSubmitAgain_afterShutdown() = runBlocking {
        val scope = newScope()
        try {
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(5); page },
                translate = { _, _ -> delay(30); true },
            )
            runner.submit(0, listOf(1, 2, 3))
            withTimeout(4_000) { while (runner.translatingPages().isEmpty()) delay(10) }
            runner.shutdown()

            runner.submit(1, listOf(4, 5))
            withTimeout(6_000) { while (runner.isBusy()) delay(10) }
            assertEquals("shutdown 之后再提交必须照旧跑完", 2, runner.jobOf(1)?.done)
            assertEquals(ChapterJobState.DONE, runner.stateOf(1))
        } finally {
            scope.cancel()
        }
    }

    /**
     * ⚠️ 审查回归：取消后**立刻重新提交同一章**会换一份新 Runtime，而老的在途项稍后才结算 ——
     * 按 chapterIndex 现查会把 done/ok 加到新任务头上（面板/通知出现 "23/20"、成功数虚高）。
     */
    @Test
    fun resubmitAfterCancel_oldInFlightDoesNotInflateNewJob() = runBlocking {
        val scope = newScope()
        try {
            val gate = java.util.concurrent.CountDownLatch(1)
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(5); page },
                translate = { page, _ ->
                    if (page == 1) withContext(Dispatchers.IO) { gate.await() }
                    true
                },
            )
            runner.submit(0, listOf(1))
            withTimeout(4_000) { while (runner.translatingPages().isEmpty()) delay(10) }
            runner.cancel(0)
            // 立刻重提交同一章（卡片上就是这么点的：取消后马上又点「翻译本章」）
            runner.submit(0, listOf(7))

            gate.countDown()   // 老的 in-flight 现在才结算
            awaitIdle(runner)
            val job = runner.jobOf(0)!!
            assertEquals("新任务只该结算自己那一页", 1, job.done)
            assertTrue("done 不许超过 total（老在途项不得记到新任务头上）：${job.done}/${job.total}", job.done <= job.total)
        } finally {
            scope.cancel()
        }
    }

    /**
     * ⚠️ 审查回归：取消发生在 **OCR 阶段**（不是翻译阶段）这条路径以前没有测试。
     * 要求：立刻收尾且如实 cancelled、被取消的页不计成功、**别的章照旧跑完**。
     */
    @Test
    fun cancelDuringOcr_finishesImmediately_andOtherChapterKeepsGoing() = runBlocking {
        val scope = newScope()
        try {
            val ocrGate = java.util.concurrent.CountDownLatch(1)
            val finishes = Collections.synchronizedList(mutableListOf<Triple<Int, Int, Boolean>>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page ->
                    if (page in 1..3) withContext(Dispatchers.IO) { ocrGate.await() }
                    page
                },
                translate = { _, _ -> true },
                onJobFinished = { ch, ok, _, cancelled -> finishes += Triple(ch, ok, cancelled) },
            )
            runner.submit(0, listOf(1, 2, 3))
            runner.submit(1, listOf(9))
            withTimeout(4_000) { while (runner.ocrPages().isEmpty()) delay(10) }

            runner.cancel(0)
            assertTrue("识别中被取消也要立刻收尾", finishes.any { it.first == 0 })
            assertTrue(finishes.first { it.first == 0 }.third)
            assertEquals(ChapterJobState.CANCELLED, runner.stateOf(0))

            ocrGate.countDown()
            awaitIdle(runner)
            assertEquals("被取消的章不许计成功", 0, finishes.first { it.first == 0 }.second)
            assertEquals("别的章必须照旧跑完", ChapterJobState.DONE, runner.stateOf(1))
        } finally {
            scope.cancel()
        }
    }

    // ===== 11. 预取深度：通道重建后仍是「1 项识别 + N 项翻译」 =====

    /**
     * ⚠️ 回归守卫（2026-09-28 复查发现的真 bug）：通道是**一次性**的，收尾时关闭、下次提交重建 ——
     * 而重建那处曾手写 `Channel(8)`，与字段声明的 `capacity = 0` 不一致。
     * 于是**第一次任务**深度是对的（1+N），**第二次起** preparedChannel 变成 8：
     * 泵在毫秒内把整章从队列抽干 → 面板「等待」页数对不上、暂停/取消拦不住已预取的页。
     *
     * 判据用「队列还剩多少」而不是精确深度：容量 0 时最多 1 项在识别 + 1 项在翻译（+ 通道里排队），
     * 容量 8 时 8 页短任务会被一次抽干（waitingPages 直接空）。
     */
    @Test
    fun prefetchDepth_staysTiny_afterChannelRebuild() = runBlocking {
        val scope = newScope()
        try {
            val blocking = AtomicBoolean(false)
            val gate = java.util.concurrent.CountDownLatch(1)
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(5); page },
                translate = { _, _ ->
                    if (blocking.get()) withContext(Dispatchers.IO) { gate.await() }
                    true
                },
            )
            // 第一次任务：正常跑完 → 通道被关闭（channelsClosed = true）
            runner.submit(0, listOf(100, 101))
            awaitIdle(runner)

            // 第二次任务：翻译阶段卡住，看泵能把多少页预取出去
            blocking.set(true)
            runner.submit(1, (1..10).toList())
            withTimeout(4_000) { while (runner.translatingPages().isEmpty()) delay(10) }
            delay(200)   // 给泵足够时间把"能预取的"全预取掉

            val depth = runner.inFlightPages().size
            val waiting = runner.waitingPages.value.size
            assertTrue(
                "预取深度失控（preparedChannel 容量不是 0？）：在途 $depth 页、等待 $waiting 页",
                depth <= 5
            )
            assertTrue("队列被抽干 → 「等待」页数不对、暂停/取消拦不住已预取的页", waiting >= 5)
            // ⚠️ 并发 1 时「翻译中」最多 2 页：1 页在工人手里 + **至多 1 页刚识别完、正在交班**
            // （OCR 一结束就归翻译段，见 ChapterTaskStage.TRANSLATE；通道容量 0 ⇒ 至多多出这 1 页）
            assertTrue(
                "并发 1 时「翻译中」最多 2 页（1 在工人手里 + 1 刚识别完待交班），实际 ${runner.translatingPages()}",
                runner.translatingPages().size <= 2
            )

            gate.countDown()
            awaitIdle(runner)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun multiPageBatchSize_groupsConsecutivePagesAndFlushesTailCleanly() = runBlocking {
        val scope = newScope()
        try {
            val batches = Collections.synchronizedList(mutableListOf<List<Int>>())
            val singleCalls = Collections.synchronizedList(mutableListOf<Int>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> delay(5); page },
                translate = { page, _ ->
                    singleCalls += page
                    true
                },
                batchSize = { 2 },
                translateBatch = { items ->
                    batches += items.map { it.first }
                    delay(10)
                    items.associate { it.first to true }
                },
            )
            runner.submit(0, listOf(1, 2, 3, 4, 5))
            awaitIdle(runner)

            assertEquals(ChapterJobState.DONE, runner.stateOf(0))
            assertEquals(5, runner.jobOf(0)?.done)
            assertEquals(5, runner.jobOf(0)?.ok)
            assertEquals("前 4 页应按 2 页合批发送", listOf(listOf(1, 2), listOf(3, 4)), batches)
            assertEquals("尾部剩余 1 页应正常单页结算", listOf(5), singleCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun multiPageBatch_pauseMidBatch_requeuesPendingWithoutDeadlockingOtherChapter() = runBlocking {
        val scope = newScope()
        try {
            val page1OcrDone = CompletableDeferred<Unit>()
            val allowPage2Ocr = CompletableDeferred<Unit>()
            val discarded = Collections.synchronizedList(mutableListOf<Int>())
            val translated = Collections.synchronizedList(mutableListOf<Int>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page ->
                    if (page == 1 && !page1OcrDone.isCompleted) {
                        page1OcrDone.complete(Unit)
                    } else if (page == 2) {
                        allowPage2Ocr.await()
                    }
                    page
                },
                translate = { page, _ ->
                    translated += page
                    true
                },
                batchSize = { 3 },
                translateBatch = { items ->
                    items.forEach { translated += it.first }
                    items.associate { it.first to true }
                },
                discard = { page, _ -> discarded += page },
            )

            runner.submit(chapterIndex = 0, pages = listOf(1, 2, 3))
            withTimeout(3_000) { page1OcrDone.await() }
            // 等一小会确保 page 1 已进入 ocrLoop 的 pending，而 page 2 卡在 ocr 之前或被暂停
            delay(30)
            runner.pause(0)
            allowPage2Ocr.complete(Unit)
            runner.submit(chapterIndex = 1, pages = listOf(11, 12))

            withTimeout(4_000) {
                while (runner.stateOf(1) != ChapterJobState.DONE) delay(15)
            }
            assertEquals("暂停第 0 章的半成品批次不得阻塞第 1 章", ChapterJobState.DONE, runner.stateOf(1))
            assertEquals(ChapterJobState.PAUSED, runner.stateOf(0))
            assertTrue("被暂停退回的 pending 页产物必须被回收", discarded.contains(1))
            assertTrue("第 0 章被退回的页应回到等待队列", runner.waitingPages.value.contains(1))

            runner.resume(0)
            withTimeout(4_000) { awaitIdle(runner) }
            assertEquals(ChapterJobState.DONE, runner.stateOf(0))
            assertTrue("恢复后第 0 章全部页都要翻译完成：$translated", translated.containsAll(listOf(1, 2, 3, 11, 12)))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun multiPageBatch_cancelMidBatch_discardsPendingAndDoesNotDeadlock() = runBlocking {
        val scope = newScope()
        try {
            val page1OcrDone = CompletableDeferred<Unit>()
            val discarded = Collections.synchronizedList(mutableListOf<Int>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page ->
                    if (page == 1) page1OcrDone.complete(Unit)
                    delay(20)
                    page
                },
                translate = { _, _ -> true },
                batchSize = { 3 },
                translateBatch = { items -> items.associate { it.first to true } },
                discard = { page, _ -> discarded += page },
            )
            runner.submit(chapterIndex = 0, pages = listOf(1, 2, 3, 4))
            withTimeout(3_000) { page1OcrDone.await() }
            delay(10)
            runner.cancel(0)

            withTimeout(4_000) { awaitIdle(runner) }
            assertEquals(ChapterJobState.CANCELLED, runner.stateOf(0))
            assertTrue("取消后等待队列必须清空", runner.waitingPages.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    // ===== 14. 整部多章原子提交 / 原子全部暂停与恢复 / 重提同章取消旧在途 =====

    @Test
    fun pauseAll_atomicallyPausesRunningAndQueuedWithoutPromotingNextChapter() = runBlocking {
        val scope = newScope()
        try {
            val ch0FirstPageStarted = CompletableDeferred<Unit>()
            val releaseCh0 = CompletableDeferred<Unit>()
            val startedPages = Collections.synchronizedList(mutableListOf<Int>())
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page ->
                    startedPages += page
                    if (page == 0) {
                        ch0FirstPageStarted.complete(Unit)
                        releaseCh0.await()
                    }
                    page
                },
                translate = { _, _ -> true },
            )
            runner.submitAll(
                listOf(
                    ChapterJobRunner.SubmitSpec(0, listOf(0, 1)),
                    ChapterJobRunner.SubmitSpec(1, listOf(10, 11)),
                    ChapterJobRunner.SubmitSpec(2, listOf(20, 21)),
                )
            )
            withTimeout(3_000) { ch0FirstPageStarted.await() }
            val paused = runner.pauseAll()
            assertEquals(listOf(0, 1, 2), paused)
            assertEquals(ChapterJobState.PAUSED, runner.stateOf(0))
            assertEquals(ChapterJobState.PAUSED, runner.stateOf(1))
            assertEquals(ChapterJobState.PAUSED, runner.stateOf(2))

            releaseCh0.complete(Unit)
            delay(200)
            assertTrue(
                "全部暂停后第 1/2 章不得偷跑任何页，实际=$startedPages",
                startedPages.none { it >= 10 },
            )

            val resumed = runner.resumeAll()
            assertEquals(listOf(0, 1, 2), resumed)
            withTimeout(4_000) { awaitIdle(runner) }
            assertEquals(ChapterJobState.DONE, runner.stateOf(0))
            assertEquals(ChapterJobState.DONE, runner.stateOf(1))
            assertEquals(ChapterJobState.DONE, runner.stateOf(2))
            assertTrue(startedPages.containsAll(listOf(0, 1, 10, 11, 20, 21)))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun submitAll_prunesPreviousTerminalChaptersForFreshWholeBookBatch() = runBlocking {
        val scope = newScope()
        try {
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> page },
                translate = { _, _ -> true },
            )
            runner.submit(0, listOf(0, 1))
            withTimeout(3_000) { awaitIdle(runner) }
            assertEquals(ChapterJobState.DONE, runner.stateOf(0))

            runner.submitAll(
                listOf(
                    ChapterJobRunner.SubmitSpec(1, listOf(10)),
                    ChapterJobRunner.SubmitSpec(2, listOf(20)),
                ),
                pruneTerminal = true,
            )
            assertEquals("新一轮整部提交应清理旧已完成章，避免混入进度分母", null, runner.stateOf(0))
            withTimeout(3_000) { awaitIdle(runner) }
            assertEquals(listOf(1, 2), runner.jobs.value.map { it.chapterIndex })
            assertTrue(runner.jobs.value.all { it.state == ChapterJobState.DONE })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resubmitSameChapter_cancelsOldInFlightTask() = runBlocking {
        val scope = newScope()
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val oldTaskCancelled = CompletableDeferred<Unit>()
            var attempt = 0
            val runner = ChapterJobRunner(
                scope = scope,
                concurrency = { 1 },
                ocr = { page -> page },
                translate = { _, _ ->
                    val runNo = ++attempt
                    if (runNo == 1) {
                        firstStarted.complete(Unit)
                        try {
                            delay(60_000)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            oldTaskCancelled.complete(Unit)
                            throw e
                        }
                    }
                    true
                },
            )
            runner.submit(0, listOf(5))
            withTimeout(3_000) { firstStarted.await() }

            // 覆盖重提同一章：旧在途协程必须被取消，新任务顺利完成
            runner.submit(0, listOf(6))
            withTimeout(3_000) { oldTaskCancelled.await() }
            withTimeout(4_000) { awaitIdle(runner) }
            assertEquals(ChapterJobState.DONE, runner.stateOf(0))
            assertEquals(1, runner.jobOf(0)?.ok)
            assertEquals(1, runner.jobOf(0)?.total)
        } finally {
            scope.cancel()
        }
    }
}
