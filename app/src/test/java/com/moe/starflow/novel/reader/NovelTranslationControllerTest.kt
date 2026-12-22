package com.moe.starflow.novel.reader

import android.content.SharedPreferences
import com.moe.starflow.novel.data.ImportedNovel
import com.moe.starflow.novel.model.NovelFormat
import com.moe.starflow.novel.translate.NovelBatchResult
import com.moe.starflow.novel.translate.NovelBatchTranslator
import com.moe.starflow.novel.translate.NovelCachedTranslator
import com.moe.starflow.novel.translate.NovelImageOutcome
import com.moe.starflow.novel.translate.NovelImagePipelineHandle
import com.moe.starflow.novel.translate.NovelImageTranslation
import com.moe.starflow.novel.translate.NovelParagraph
import com.moe.starflow.novel.translate.NovelParagraphType
import com.moe.starflow.novel.translate.NovelQueueState
import com.moe.starflow.novel.translate.NovelTranslateMode
import com.moe.starflow.novel.translate.NovelTranslationQueue
import com.moe.starflow.novel.translate.NovelWaitingBatch
import com.moe.starflow.translate.batch.ChapterJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `NovelTranslationController` 的纯 JVM 行为单测（不依赖 Android View / Room / 源码文本守卫）。
 *
 * 用注入的假宿主/假资源验证公共接缝：
 * - 配置变化显式释放缓存、使章宿主失效，且只有 STARTED 才重启队列；
 * - onStop 停前台队列、取消在途手动/插图任务、回退手动并只提示一次，不取消应用级章任务；
 * - translatorOrNull 按配置指纹复用、指纹变化/引擎失活时释放旧实例重建；
 * - onDestroyRelease 释放队列/翻译器/图片管线并解绑章宿主监听与 UI。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NovelTranslationControllerTest {

    @Test
    fun `onEngineConfigChanged 释放缓存并失效章宿主且未 STARTED 不重启队列`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = false
            mode = NovelTranslateMode.AUTO
            bookValue = bookOf()
        }
        val translator = FakeTranslator()
        val pipeline = FakeImagePipeline()
        host.nextTranslator = { translator }
        host.nextPipeline = { pipeline }
        val chapterHost = FakeChapterHost()
        val controller = NovelTranslationController(backgroundScope, host)
        controller.bindChapterHost(chapterHost)

        assertSame(translator, controller.translatorOrNull())
        assertSame(pipeline, controller.ensureImagePipeline())
        controller.restartQueueIfNeeded(force = true)
        assertTrue(controller.queueRunning)
        assertEquals(1, host.queueCreateCalls)

        controller.onEngineConfigChanged()

        assertEquals("旧翻译器必须显式 release()", 1, translator.releaseCount)
        assertEquals("旧图片管线必须显式 release()", 1, pipeline.releaseCount)
        assertEquals("章任务宿主缓存翻译器必须失效", 1, chapterHost.invalidateCalls)
        assertFalse(controller.queueRunning)
        assertEquals("未 STARTED 不得重启队列", 1, host.queueCreateCalls)
        assertEquals("旧队列必须 stop 并 abortAll", 1, translator.abortCount)
        assertEquals("不得重建翻译器", 1, host.translatorCreateCalls)
        controller.onDestroyRelease()
    }

    @Test
    fun `onEngineConfigChanged 在 STARTED 时释放旧缓存并重启队列`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.AUTO
            bookValue = bookOf()
        }
        val oldTranslator = FakeTranslator()
        val newTranslator = FakeTranslator()
        var translatorCreates = 0
        host.nextTranslator = {
            if (translatorCreates++ == 0) oldTranslator else newTranslator
        }
        val pipeline = FakeImagePipeline()
        host.nextPipeline = { pipeline }
        val chapterHost = FakeChapterHost()
        val controller = NovelTranslationController(backgroundScope, host)
        controller.bindChapterHost(chapterHost)

        assertSame(oldTranslator, controller.translatorOrNull())
        assertSame(pipeline, controller.ensureImagePipeline())
        controller.restartQueueIfNeeded(force = true)
        assertTrue(controller.queueRunning)
        assertEquals(1, host.queueCreateCalls)
        val oldAbortCount = oldTranslator.abortCount

        controller.onEngineConfigChanged()

        assertEquals(1, oldTranslator.releaseCount)
        assertEquals(1, pipeline.releaseCount)
        assertEquals(1, chapterHost.invalidateCalls)
        assertEquals(oldAbortCount + 1, oldTranslator.abortCount)
        assertEquals("STARTED 时按新配置重建队列", 2, host.queueCreateCalls)
        assertEquals("按新配置重建翻译器", 2, host.translatorCreateCalls)
        assertTrue("新队列应处于运行态", controller.queueRunning)
        assertSame(newTranslator, controller.translatorOrNull())
        assertEquals(0, newTranslator.releaseCount)
        controller.onDestroyRelease()
    }

    @Test
    fun `translatorOrNull 按配置指纹命中复用并在指纹变化时释放旧实例重建`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply { fingerprint = "fp-1" }
        val first = FakeTranslator()
        val second = FakeTranslator()
        val third = FakeTranslator()
        val pool = mutableListOf<FakeTranslator>(first, second, third)
        host.nextTranslator = { pool.removeAt(0) }
        val controller = NovelTranslationController(backgroundScope, host)

        val a = controller.translatorOrNull()
        assertSame(first, a)
        assertEquals(1, host.translatorCreateCalls)

        assertSame(a, controller.translatorOrNull())
        assertEquals("指纹命中必须复用", 1, host.translatorCreateCalls)
        assertEquals(0, first.releaseCount)

        host.fingerprint = "fp-2"
        val b = controller.translatorOrNull()
        assertSame(second, b)
        assertEquals("指纹变化必须重建", 2, host.translatorCreateCalls)
        assertEquals("旧实例必须显式 release()", 1, first.releaseCount)
        assertEquals(0, second.releaseCount)

        second.alive = false
        val c = controller.translatorOrNull()
        assertSame(third, c)
        assertEquals("引擎已被回收也要重建", 3, host.translatorCreateCalls)
        assertEquals(1, second.releaseCount)
        assertEquals(0, third.releaseCount)
    }

    @Test
    fun `onStop 停止前台队列取消在途手动任务并只提示一次`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.AUTO
            bookValue = bookOf()
            batchSizeValue = 2
        }
        val translator = FakeTranslator()
        host.nextTranslator = { translator }
        host.queueFactory = { t ->
            host.buildQueue(
                t,
                chapterParas = listOf(0),
                paragraphs = listOf(NovelParagraph(0, NovelParagraphType.TEXT, "需要翻译的段落")),
            )
        }
        val chapterHost = FakeChapterHost()
        val controller = NovelTranslationController(backgroundScope, host)
        controller.bindChapterHost(chapterHost)
        controller.onStartBind()
        assertTrue("STARTED + AUTO 应启动前台队列", controller.queueRunning)
        assertNotNull(chapterHost.onImageStage)
        assertNotNull(chapterHost.onUnitSettled)

        translator.gate = CompletableDeferred()
        controller.translateOneBatchNow()
        runCurrent()
        assertTrue("手动批次应处于在途", controller.hasActiveJobs)
        assertTrue("翻译器应已进入请求", translator.translateCalls >= 1)

        controller.onStopPause()

        assertFalse(controller.queueRunning)
        assertFalse(controller.hasActiveJobs)
        assertEquals(NovelTranslateMode.MANUAL, host.mode)
        assertEquals("回退提示只发一次", 1, host.pauseNotifications)
        assertTrue("onStop 必须停止前台队列（abortAll）", translator.abortCount >= 1)
        assertEquals("不得取消应用级整章任务", 0, chapterHost.cancelCalls)
        assertEquals("onStop 只摘 UI 回调，不解绑章宿主", 0, chapterHost.unbindUiCalls)
        assertSame(chapterHost, controller.chapterHost)
        assertNull(chapterHost.onImageStage)
        assertNull(chapterHost.onUnitSettled)
        assertEquals(1, host.clearNotifyCalls)
        assertEquals(1, host.dismissOverlayCalls)

        runCurrent()
        assertTrue("在途请求必须被取消", translator.cancelledCalls >= 1)

        controller.onDestroyRelease()

        assertEquals("onDestroy 兜底不得重复提示", 1, host.pauseNotifications)
        assertEquals(1, chapterHost.unbindUiCalls)
        assertEquals(1, chapterHost.removedListeners.size)
        assertNull(controller.chapterHost)
    }

    @Test
    fun `onStop 取消在途插图任务并只提示一次`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.MANUAL
            bookValue = bookOf()
            contentValue = contentWithImage(File("/tmp/cover.png"))
        }
        val translator = FakeTranslator()
        val pipeline = FakeImagePipeline()
        host.nextTranslator = { translator }
        host.nextPipeline = { pipeline }
        val controller = NovelTranslationController(backgroundScope, host)
        pipeline.gate = CompletableDeferred()

        controller.translateImageNow(0)
        runCurrent()
        assertTrue("插图任务应处于在途", controller.hasActiveJobs)
        assertEquals(1, pipeline.translateCalls)

        controller.onStopPause()

        assertFalse(controller.hasActiveJobs)
        assertEquals(NovelTranslateMode.MANUAL, host.mode)
        assertEquals("回退提示只发一次", 1, host.pauseNotifications)
        assertEquals(1, host.clearNotifyCalls)
        assertEquals(1, host.dismissOverlayCalls)

        runCurrent()
        assertTrue("在途插图任务必须被取消", pipeline.cancelled)

        controller.onDestroyRelease()

        assertEquals("onDestroy 兜底不得重复提示", 1, host.pauseNotifications)
        assertEquals("退出必须释放缓存翻译器", 1, translator.releaseCount)
        assertEquals("退出必须释放图片管线", 1, pipeline.releaseCount)
    }

    @Test
    fun `onDestroy 释放所有资源并解绑章宿主监听与 UI`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.MANUAL
            bookValue = bookOf()
        }
        val translator = FakeTranslator()
        val pipeline = FakeImagePipeline()
        host.nextTranslator = { translator }
        host.nextPipeline = { pipeline }
        val chapterHost = FakeChapterHost()
        val controller = NovelTranslationController(backgroundScope, host)

        controller.bindChapterHost(chapterHost)
        controller.onStartBind()
        assertNotNull(chapterHost.onImageStage)
        assertNotNull(chapterHost.onUnitSettled)
        assertSame(translator, controller.translatorOrNull())
        assertSame(pipeline, controller.ensureImagePipeline())
        controller.ensureQueue(translator)
        assertEquals(1, host.registeredListeners.size)

        controller.onDestroyRelease()

        assertEquals("队列必须 stop 并 abortAll", 1, translator.abortCount)
        assertEquals("缓存翻译器必须显式 release()", 1, translator.releaseCount)
        assertEquals("图片管线必须显式 release()", 1, pipeline.releaseCount)
        assertEquals(1, chapterHost.unbindUiCalls)
        assertEquals(1, chapterHost.addedListeners.size)
        assertEquals(1, chapterHost.removedListeners.size)
        assertSame(chapterHost.addedListeners.single(), chapterHost.removedListeners.single())
        assertNull("退出必须摘掉章任务 UI 回调", chapterHost.onImageStage)
        assertNull("退出必须摘掉章任务 UI 回调", chapterHost.onUnitSettled)
        assertNull(controller.chapterHost)
        assertEquals(1, host.registeredListeners.size)
        assertEquals(1, host.unregisteredListeners.size)
        assertSame(host.registeredListeners.single(), host.unregisteredListeners.single())
        assertEquals(0, host.pauseNotifications)
    }

    @Test
    fun `bindChapterHost 切换宿主时摘掉旧监听并挂到新宿主`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply { bookValue = bookOf() }
        val firstHost = FakeChapterHost()
        val secondHost = FakeChapterHost()
        val controller = NovelTranslationController(backgroundScope, host)

        controller.bindChapterHost(firstHost)
        assertEquals(1, firstHost.addedListeners.size)
        assertEquals(0, firstHost.removedListeners.size)

        controller.bindChapterHost(secondHost)
        assertEquals("旧宿主监听必须先摘除", 1, firstHost.removedListeners.size)
        assertEquals("新宿主必须挂上监听", 1, secondHost.addedListeners.size)

        controller.onDestroyRelease()
        assertEquals(1, secondHost.removedListeners.size)
    }

    @Test
    fun `setPanelOpen 打开和关闭不中断自动翻译且不强制重启活跃队列`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.AUTO
            bookValue = bookOf()
        }
        val translator = FakeTranslator().apply { gate = CompletableDeferred() }
        host.nextTranslator = { translator }
        host.queueFactory = { t ->
            host.buildQueue(
                t,
                chapterParas = listOf(0),
                paragraphs = listOf(NovelParagraph(0, NovelParagraphType.TEXT, "测试正文段落")),
            )
        }
        val controller = NovelTranslationController(backgroundScope, host)
        controller.onStartBind()
        runCurrent()
        assertTrue(controller.queueRunning)
        assertEquals("前提：队列首批次已在途", 1, translator.translateCalls)
        val abortsBefore = translator.abortCount
        val createsBefore = host.queueCreateCalls

        controller.setPanelOpen(true)
        runCurrent()
        assertEquals(NovelTranslateMode.AUTO, host.mode)
        assertTrue("打开面板不得停掉自动队列", controller.queueRunning)
        assertEquals("打开面板不得取消在途请求", 0, translator.cancelledCalls)
        assertEquals("打开面板不得 abort 在途请求", abortsBefore, translator.abortCount)
        assertEquals(0, host.pauseNotifications)

        controller.setPanelOpen(false)
        runCurrent()
        assertEquals(NovelTranslateMode.AUTO, host.mode)
        assertTrue("关闭面板不得取消已在运行的队列", controller.queueRunning)
        assertEquals("关闭面板不得取消并重启活跃队列", 0, translator.cancelledCalls)
        assertEquals("关闭面板不得重复发起请求", 1, translator.translateCalls)
        assertEquals("关闭面板不得强制重建队列", createsBefore, host.queueCreateCalls)
        assertEquals("关闭面板不得 abort 活跃队列", abortsBefore, translator.abortCount)
        controller.onDestroyRelease()
    }

    @Test
    fun `switchMode 连续快速切模式会串联上一轮 cleanup 避免旧清理覆盖新队列`() = runControllerTest { scope ->
        val resetGate = CompletableDeferred<Unit>()
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.AUTO
            bookValue = bookOf()
            resetTranslatingGate = resetGate
        }
        val translator = FakeTranslator()
        host.nextTranslator = { translator }
        val controller = NovelTranslationController(backgroundScope, host)
        controller.onStartBind()
        assertTrue(controller.queueRunning)

        // 第一次切模式：触发 cleanup（阻塞在 resetGate）
        assertTrue(controller.switchMode(NovelTranslateMode.AHEAD))
        runCurrent()
        assertFalse("上一轮 cleanup 未落定前不得启动新队列", controller.queueRunning)

        // 在 cleanup 尚未结束前立刻再切回 AUTO：必须串联等待上一轮 cleanup，绝不能抢跑启动新队列
        assertTrue(controller.switchMode(NovelTranslateMode.AUTO))
        runCurrent()
        assertFalse("连续切模式期间旧 cleanup 未完成前不得提前启动新队列", controller.queueRunning)

        // 放行 cleanup：落定后按最终模式 AUTO 启动新队列
        resetGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(NovelTranslateMode.AUTO, host.mode)
        assertTrue("cleanup 落定后应按最终模式启动队列", controller.queueRunning)
        assertEquals("整轮快速切换只执行一次实际复位", 1, host.resetTranslatingCalls)
        controller.onDestroyRelease()
    }

    @Test
    fun `pauseToManual 与 onStopPause 复位前台 TRANSLATING 且排除并行章节任务段落`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.AUTO
            bookValue = bookOf()
        }
        val translator = FakeTranslator()
        host.nextTranslator = { translator }
        val chapterHost = FakeChapterHost().apply {
            inFlightByChapter[0] = setOf(5, 6)
            activeJobs = listOf(
                ChapterJob(
                    chapterIndex = 0,
                    label = "第一章",
                    state = com.moe.starflow.translate.batch.ChapterJobState.RUNNING,
                    done = 1,
                    total = 10,
                ),
            )
        }
        val controller = NovelTranslationController(backgroundScope, host)
        controller.bindChapterHost(chapterHost)
        controller.onStartBind()
        assertTrue(controller.queueRunning)

        val cleanup1 = controller.pauseToManual()
        cleanup1?.join()
        advanceUntilIdle()
        assertEquals(1, host.resetTranslatingCalls)
        assertEquals(
            "pauseToManual 清理必须排除后台章节任务在途段落",
            setOf(5, 6),
            host.lastResetExcluded[0],
        )

        // 重新开启自动并走 onStopPause：也必须复位前台残留 TRANSLATING 且排除章节在途段落
        host.mode = NovelTranslateMode.AUTO
        controller.restartQueueIfNeeded(force = true)
        assertTrue(controller.queueRunning)
        controller.onStopPause()
        advanceUntilIdle()
        assertEquals("onStopPause 取消在途队列后必须复位前台 TRANSLATING 行", 2, host.resetTranslatingCalls)
        assertEquals(
            "onStopPause 清理必须排除后台章节任务在途段落",
            setOf(5, 6),
            host.lastResetExcluded[0],
        )
        assertTrue("章节任务活跃时应可查询该章占用状态", controller.isChapterBusyByBackgroundJob(0))
        assertEquals(setOf(5, 6), controller.chapterJobBusyParas(0))
        controller.onDestroyRelease()
    }

    @Test
    fun `onDestroyRelease 未经 onStop 直接销毁时仍回退手动并发出兜底提示`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.AUTO
            bookValue = bookOf()
        }
        val translator = FakeTranslator()
        host.nextTranslator = { translator }
        val controller = NovelTranslationController(backgroundScope, host)
        controller.onStartBind()
        assertTrue(controller.queueRunning)

        // 不调用 onStopPause，直接进入 onDestroyRelease(recreating = false)
        controller.onDestroyRelease(recreating = false)

        assertEquals("未经 onStop 直接销毁也必须回退手动", NovelTranslateMode.MANUAL, host.mode)
        assertEquals("未经 onStop 直接销毁也必须发出一次兜底提示", 1, host.pauseNotifications)
    }

    @Test
    fun `pauseForTranslationParamChange 自动模式回退手动而手动空闲静默`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.MANUAL
            bookValue = bookOf()
        }
        val translator = FakeTranslator()
        host.nextTranslator = { translator }
        val controller = NovelTranslationController(backgroundScope, host)

        assertFalse("手动且空闲修改参数应静默不回退", controller.pauseForTranslationParamChange())
        assertEquals(NovelTranslateMode.MANUAL, host.mode)

        host.mode = NovelTranslateMode.AUTO
        controller.restartQueueIfNeeded(force = true)
        assertTrue(controller.queueRunning)

        assertTrue("自动模式修改参数必须中断并回退手动", controller.pauseForTranslationParamChange())
        assertEquals(NovelTranslateMode.MANUAL, host.mode)
        assertFalse(controller.queueRunning)
        assertTrue("中断应调用 abortAll", translator.abortCount >= 1)
        controller.onDestroyRelease()
    }

    @Test
    fun `onReaderStopped 配置变更保留模式而离开阅读器回退手动`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.AHEAD
            bookValue = bookOf()
        }
        val translator = FakeTranslator()
        host.nextTranslator = { translator }
        val controller = NovelTranslationController(backgroundScope, host)
        controller.onStartBind()
        assertTrue(controller.queueRunning)

        // 旋转屏幕（配置变更）：保留模式且不发回退提示
        controller.onReaderStopped(changingConfigurations = true)
        assertEquals(NovelTranslateMode.AHEAD, host.mode)
        assertEquals(0, host.pauseNotifications)
        controller.onDestroyRelease(recreating = true)
        assertEquals("配置变更重建不得把模式重置为手动", NovelTranslateMode.AHEAD, host.mode)
        assertEquals("配置变更重建不得弹回退提示", 0, host.pauseNotifications)

        // 正常离开阅读器（非配置变更）：中断并回退手动且只提示一次
        val controller2 = NovelTranslationController(backgroundScope, host)
        controller2.onStartBind()
        assertTrue(controller2.queueRunning)
        controller2.onReaderStopped(changingConfigurations = false)
        assertEquals(NovelTranslateMode.MANUAL, host.mode)
        assertFalse(controller2.queueRunning)
        assertEquals(1, host.pauseNotifications)
        controller2.onDestroyRelease(recreating = false)
        assertEquals(1, host.pauseNotifications)
    }

    @Test
    fun `switchMode 切自动立即启动且切手动回退停止`() = runControllerTest { scope ->
        val host = FakeHost(scope).apply {
            started = true
            mode = NovelTranslateMode.MANUAL
            bookValue = bookOf()
        }
        val translator = FakeTranslator()
        host.nextTranslator = { translator }
        val controller = NovelTranslationController(backgroundScope, host)

        assertTrue(controller.switchMode(NovelTranslateMode.AUTO))
        assertEquals(NovelTranslateMode.AUTO, host.mode)
        assertTrue("面板选自动应立即启动队列", controller.queueRunning)

        assertTrue(controller.switchMode(NovelTranslateMode.MANUAL))
        assertEquals(NovelTranslateMode.MANUAL, host.mode)
        assertFalse("面板选手动应立刻停队列", controller.queueRunning)
        controller.onDestroyRelease()
    }

    private fun runControllerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    private fun bookOf() = ImportedNovel(
        id = 1L,
        title = "测试书",
        localRoot = "/tmp/novel",
        format = NovelFormat.TXT,
        chapterCount = 3,
        addedAt = 1L,
    )

    private fun contentWithImage(file: File): ChapterContent = ChapterContent(
        chapterIndex = 0,
        title = "章0",
        paragraphs = listOf(NovelParagraph(0, NovelParagraphType.IMAGE, "📷 [图片]")),
        displayTexts = mapOf(0 to "📷 [图片]"),
        pages = emptyList(),
        images = mapOf(0 to NovelImage(file, 100, 100)),
    )

    private class FakeTranslator : NovelCachedTranslator {
        var alive = true
        var releaseCount = 0
        var abortCount = 0
        var translateCalls = 0
        var cancelledCalls = 0
        var gate: CompletableDeferred<NovelBatchResult>? = null

        override fun isEngineAlive(): Boolean = alive
        override fun release() { releaseCount++ }
        override fun forgetChapter(book: ImportedNovel, chapterIndex: Int) = Unit
        override fun abortAll() { abortCount++ }

        override suspend fun translateBatch(
            book: ImportedNovel,
            chapterIndex: Int,
            paragraphs: List<NovelParagraph>,
            paraIndexes: List<Int>,
            sourceLang: String,
            targetLang: String,
            translatorName: String,
        ): NovelBatchResult {
            translateCalls++
            return try {
                gate?.await() ?: NovelBatchResult(paraIndexes.associateWith { "译$it" })
            } catch (e: CancellationException) {
                cancelledCalls++
                throw e
            }
        }
    }

    private class FakeImagePipeline : NovelImagePipelineHandle {
        var releaseCount = 0
        var translateCalls = 0
        var cancelled = false
        var gate: CompletableDeferred<NovelImageOutcome>? = null

        override fun release() { releaseCount++ }

        override suspend fun translate(
            file: File,
            sourceLang: String,
            targetLang: String,
            isCancelled: () -> Boolean,
        ): NovelImageOutcome {
            translateCalls++
            return try {
                gate?.await() ?: NovelImageOutcome(null, null)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
    }

    private class FakeChapterHost : NovelChapterHostHandle {
        override val chapterJobs = MutableStateFlow<List<ChapterJob>>(emptyList())
        override var onImageStage: ((chapter: Int, index: Int, total: Int) -> Unit)? = null
        override var onUnitSettled: ((chapter: Int, paraIndexes: List<Int>) -> Unit)? = null
        override var queueInFlightParas: (chapterIndex: Int) -> Set<Int> = { emptySet() }

        var bindUiCalls = 0
        var unbindUiCalls = 0
        val addedListeners = mutableListOf<(Int, Int, Int, Boolean) -> Unit>()
        val removedListeners = mutableListOf<(Int, Int, Int, Boolean) -> Unit>()
        var invalidateCalls = 0
        var cancelCalls = 0

        override fun bindUi(confirmOversize: suspend (Int, Int) -> Boolean, onChanged: () -> Unit) {
            bindUiCalls++
        }
        override fun unbindUi() { unbindUiCalls++ }
        override fun addJobFinishedListener(listener: (Int, Int, Int, Boolean) -> Unit) {
            addedListeners += listener
        }
        override fun removeJobFinishedListener(listener: (Int, Int, Int, Boolean) -> Unit) {
            removedListeners += listener
        }
        override fun invalidateTranslator() { invalidateCalls++ }
        override fun forgetChapterCache(book: ImportedNovel, chapterIndex: Int) = Unit
        override fun imageStageTextOf(chapterIndex: Int): String? = null
        val inFlightByChapter = mutableMapOf<Int, Set<Int>>()
        var activeJobs: List<ChapterJob> = emptyList()
            set(value) {
                field = value
                chapterJobs.value = value
            }

        override fun inFlightAndWaitingParas(chapterIndex: Int): Set<Int> =
            inFlightByChapter[chapterIndex] ?: emptySet()
        override fun waitingByChapter(): Map<Int, List<NovelWaitingBatch>> = emptyMap()
        override fun activeByChapter(): Map<Int, List<NovelWaitingBatch>> = emptyMap()
        override fun jobOf(chapterIndex: Int): ChapterJob? =
            activeJobs.firstOrNull { it.chapterIndex == chapterIndex }
        override fun cancel(chapterIndex: Int) { cancelCalls++ }
        override fun pause(chapterIndex: Int) = Unit
        override fun resume(chapterIndex: Int) = Unit
        override fun startChapterJob(
            chapterIndex: Int,
            label: String,
            retranslateAll: Boolean,
            onEmpty: (() -> Unit)?,
        ) = Unit
    }

    private class FakeHost(private val scope: CoroutineScope) : NovelTranslationController.Host {
        var bookValue: ImportedNovel? = null
        var chapterIndexValue = 0
        var contentValue: ChapterContent? = null
        var selectedParasValue: Set<Int> = emptySet()
        var started = false
        var finishing = false
        var mode = NovelTranslateMode.MANUAL
        var imagesEnabled = false
        var batchSizeValue = 2
        var aheadBatchesValue = 1
        var fingerprint = "fp-1"
        var sourceLangValue = "ja"
        var targetLangValue = "zh"
        var imageExecutionMode = false
        var imageTranslatorConfigured = true
        var oversizeAnswer = true

        var nextTranslator: () -> NovelCachedTranslator? = { FakeTranslator() }
        var nextPipeline: () -> FakeImagePipeline = { FakeImagePipeline() }
        var queueFactory: (NovelBatchTranslator) -> NovelTranslationQueue = { translator -> buildQueue(translator) }

        var translatorCreateCalls = 0
        var queueCreateCalls = 0
        var pipelineCreateCalls = 0
        var resetTranslatingCalls = 0
        var resetTranslatingGate: CompletableDeferred<Unit>? = null
        var lastResetExcluded: Map<Int, Set<Int>> = emptyMap()
        var clearParagraphCalls = 0
        var saveImageCalls = 0
        var clearNotifyCalls = 0
        var dismissOverlayCalls = 0
        var pauseNotifications = 0
        var bumpModeChangeCalls = 0
        var panelPushCalls = 0
        var chromeRefreshCalls = 0
        var chapterStatsRefreshCalls = 0
        var translationRefreshCalls = 0
        val overlayToastCalls = mutableListOf<Pair<String, Boolean>>()
        val registeredListeners = mutableListOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        val unregisteredListeners = mutableListOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        fun buildQueue(
            translator: NovelBatchTranslator,
            chapterParas: List<Int> = emptyList(),
            paragraphs: List<NovelParagraph> = emptyList(),
        ): NovelTranslationQueue = NovelTranslationQueue(
            scope = scope,
            translator = translator,
            paragraphsOf = { _, _ -> paragraphs },
            sourceLang = { sourceLangValue },
            targetLang = { targetLangValue },
            translatorName = { "novel" },
            batchSize = { 1 },
            debounceMs = { 0 },
            currentPageParaIndexes = { chapterParas },
            currentPageSpanIndexes = { chapterParas },
            chapterParaIndexes = { _, _ -> chapterParas },
            translatedIndexes = { _, _ -> emptySet() },
            eventDrivenIdle = true,
        )

        override fun book(): ImportedNovel? = bookValue
        override fun chapterIndex(): Int = chapterIndexValue
        override fun content(): ChapterContent? = contentValue
        override fun selectedParas(): Set<Int> = selectedParasValue
        override fun isStarted(): Boolean = started
        override fun isFinishing(): Boolean = finishing
        override fun translateMode(): NovelTranslateMode = mode
        override fun setTranslateMode(mode: NovelTranslateMode) { this.mode = mode }
        override fun translateImagesEnabled(): Boolean = imagesEnabled
        override fun batchSize(): Int = batchSizeValue
        override fun aheadBatches(): Int = aheadBatchesValue
        override fun textConfigFingerprint(): String = fingerprint
        override fun sourceLang(): String = sourceLangValue
        override fun targetLang(): String = targetLangValue
        override fun isImageExecutionMode(): Boolean = imageExecutionMode
        override fun isImageTranslatorConfigured(): Boolean = imageTranslatorConfigured
        override suspend fun confirmOversize(estimate: Int, threshold: Int): Boolean = oversizeAnswer

        override fun createTranslator(): NovelCachedTranslator? {
            translatorCreateCalls++
            return nextTranslator()
        }

        override fun createQueue(translator: NovelBatchTranslator): NovelTranslationQueue {
            queueCreateCalls++
            return queueFactory(translator)
        }

        override fun createImagePipeline(): NovelImagePipelineHandle {
            pipelineCreateCalls++
            return nextPipeline()
        }

        override suspend fun imageFileOf(
            book: ImportedNovel,
            chapterIndex: Int,
            paraIndex: Int,
        ): File? = null

        override suspend fun saveImageTranslation(
            book: ImportedNovel,
            chapterIndex: Int,
            paraIndex: Int,
            payload: NovelImageTranslation,
            sourceLang: String,
            targetLang: String,
        ) {
            saveImageCalls++
        }

        override suspend fun clearParagraphs(
            book: ImportedNovel,
            chapterIndex: Int,
            paraIndexes: List<Int>,
        ) {
            clearParagraphCalls++
        }

        override suspend fun resetTranslating(
            book: ImportedNovel,
            excludedByChapter: Map<Int, Set<Int>>,
        ) {
            resetTranslatingGate?.await()
            lastResetExcluded = excludedByChapter
            resetTranslatingCalls++
        }

        override fun hasImageTranslation(paraIndex: Int): Boolean = false

        override fun registerEnginePrefsListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            registeredListeners += listener
        }

        override fun unregisterEnginePrefsListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            unregisteredListeners += listener
        }

        override fun string(resId: Int, vararg args: Any): String =
            if (args.isEmpty()) resId.toString() else "$resId:${args.joinToString(",")}"

        override fun showToast(resId: Int) = Unit
        override fun showOverlay(text: String?, autoDismiss: Boolean) = Unit
        override fun showOverlayToast(text: String, error: Boolean) {
            overlayToastCalls += text to error
        }
        override fun showPausedNotice() { pauseNotifications++ }
        override fun showForceStoppedToast() { pauseNotifications++ }
        override fun dismissStatusOverlay() { dismissOverlayCalls++ }
        override fun clearTranslationNotify() { clearNotifyCalls++ }
        override fun bumpTranslateModeChangeId() { bumpModeChangeCalls++ }
        override fun runOnUiThread(block: () -> Unit) { block() }
        override fun onQueueStateChanged(state: NovelQueueState) = Unit
        override fun onImageStageUi(state: NovelQueueState, stageText: String?) = Unit
        override fun pushPanelState() { panelPushCalls++ }
        override fun refreshTranslationChrome() { chromeRefreshCalls++ }
        override fun refreshChapterStats() { chapterStatsRefreshCalls++ }
        override fun refreshTranslations() { translationRefreshCalls++ }
        override fun showRunningChip(text: String): Long = 1L
        override fun removeRunningChip(id: Long) = Unit
        override fun onChapterJobProgress() = Unit
        override fun onUnitSettled(chapter: Int, paras: List<Int>) = Unit
        override fun onImageTranslationSaved(paraIndex: Int, payload: NovelImageTranslation) = Unit
        override fun onImageTranslationDeleted(paraIndex: Int) = Unit
        override fun showImageTextDialog(text: String) = Unit
    }

    @Test
    fun `queueInFlightParaIndexes 按章节隔离并包含单图在飞段`() = runTest {
        val pipeline = FakeImagePipeline().apply { gate = CompletableDeferred() }
        val host = FakeHost(this).apply {
            bookValue = bookOf()
            chapterIndexValue = 1
            started = true
            imagesEnabled = true
            nextPipeline = { pipeline }
        }
        val ctrl = NovelTranslationController(this, host)
        val tmpImg = File.createTempFile("starflow-img-", ".png").apply { deleteOnExit() }
        // 覆盖 imageFileOf 返回临时图以便启动单图在飞任务
        val imgHost = object : NovelTranslationController.Host by host {
            override suspend fun imageFileOf(book: ImportedNovel, chapterIndex: Int, paraIndex: Int): File? = tmpImg
        }
        val imgCtrl = NovelTranslationController(this, imgHost)
        imgCtrl.translateSingleImage(5)
        runCurrent()

        assertTrue("同章单图在飞段应纳入去重集合", 5 in imgCtrl.queueInFlightParaIndexes(1))
        assertTrue("其他章节不得被本章单图在飞段污染", imgCtrl.queueInFlightParaIndexes(0).isEmpty())

        pipeline.gate!!.complete(NovelImageOutcome(null, "done"))
        advanceUntilIdle()
        assertTrue("单图任务结束后在飞集合应清空", imgCtrl.queueInFlightParaIndexes(1).isEmpty())
        assertTrue("空闲控制器跨章查询为空", ctrl.queueInFlightParaIndexes(0).isEmpty())
    }

    @Test
    fun `并发调用 ensureImagePipeline 只创建一个实例不泄漏`() = runTest {
        val host = FakeHost(this).apply {
            nextPipeline = {
                Thread.sleep(20)
                FakeImagePipeline()
            }
        }
        val ctrl = NovelTranslationController(this, host)
        val results = java.util.Collections.synchronizedList(mutableListOf<NovelImagePipelineHandle>())
        val threads = (1..8).map {
            Thread { results += ctrl.ensureImagePipeline() }.apply { start() }
        }
        threads.forEach { it.join() }

        assertEquals("并发初始化只能创建一个图片管线", 1, host.pipelineCreateCalls)
        assertEquals("所有线程必须拿到同一个实例", 1, results.distinct().size)
    }

    @Test
    fun `onEngineConfigChanged 取消在飞单图任务后再释放图片管线`() = runTest {
        val pipeline = FakeImagePipeline().apply { gate = CompletableDeferred() }
        val tmpImg = File.createTempFile("starflow-cfg-", ".png").apply { deleteOnExit() }
        val baseHost = FakeHost(this).apply {
            bookValue = bookOf()
            chapterIndexValue = 0
            started = true
            imagesEnabled = true
            nextPipeline = { pipeline }
        }
        val host = object : NovelTranslationController.Host by baseHost {
            override suspend fun imageFileOf(book: ImportedNovel, chapterIndex: Int, paraIndex: Int): File? = tmpImg
        }
        val ctrl = NovelTranslationController(this, host)
        ctrl.translateSingleImage(2)
        runCurrent()

        ctrl.onEngineConfigChanged()
        advanceUntilIdle()

        assertTrue("配置变更必须先取消在飞单图任务", pipeline.cancelled)
        assertEquals("图片管线应恰好释放一次", 1, pipeline.releaseCount)
    }

    @Test
    fun `bindChapterHost 切换或置空时完整解绑旧宿主并清空 queueInFlightParas`() = runTest {
        val host = FakeHost(this)
        val ctrl = NovelTranslationController(this, host)
        val chHost1 = FakeChapterHost().apply {
            onImageStage = { _, _, _ -> }
            onUnitSettled = { _, _ -> }
            queueInFlightParas = { setOf(7, 8) }
        }
        val chHost2 = FakeChapterHost()

        ctrl.bindChapterHost(chHost1)
        chHost1.queueInFlightParas = { setOf(7, 8) }
        ctrl.bindChapterHost(chHost2)

        assertEquals("切换到新宿主时必须对旧宿主调 unbindUi", 1, chHost1.unbindUiCalls)
        assertNull("旧宿主 onImageStage 必须清空", chHost1.onImageStage)
        assertNull("旧宿主 onUnitSettled 必须清空", chHost1.onUnitSettled)
        assertTrue("旧宿主 queueInFlightParas 闭包必须清空", chHost1.queueInFlightParas(0).isEmpty())

        ctrl.bindChapterHost(null)
        assertEquals("置空宿主时也必须对旧宿主调 unbindUi", 1, chHost2.unbindUiCalls)
    }

    @Test
    fun `onDestroyRelease 先取消在飞单图任务再释放图片管线`() = runTest {
        val events = mutableListOf<String>()
        val gate = CompletableDeferred<NovelImageOutcome>()
        val pipeline = object : NovelImagePipelineHandle {
            override fun release() {
                events += "release"
            }

            override suspend fun translate(
                file: File,
                sourceLang: String,
                targetLang: String,
                isCancelled: () -> Boolean,
            ): NovelImageOutcome {
                return try {
                    gate.await()
                } catch (e: CancellationException) {
                    events += "cancel"
                    throw e
                }
            }
        }
        val tmpImg = File.createTempFile("starflow-destroy-", ".png").apply { deleteOnExit() }
        val baseHost = FakeHost(this).apply {
            bookValue = bookOf()
            chapterIndexValue = 0
            started = true
            imagesEnabled = true
        }
        val host = object : NovelTranslationController.Host by baseHost {
            override fun createImagePipeline(): NovelImagePipelineHandle = pipeline
            override suspend fun imageFileOf(book: ImportedNovel, chapterIndex: Int, paraIndex: Int): File? = tmpImg
        }
        val ctrl = NovelTranslationController(this, host)
        ctrl.translateSingleImage(3)
        runCurrent()

        ctrl.onDestroyRelease()
        advanceUntilIdle()

        assertTrue("onDestroyRelease 必须取消在飞单图任务", "cancel" in events)
        assertTrue("onDestroyRelease 必须释放图片管线", "release" in events)
    }
}
