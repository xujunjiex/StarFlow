package com.moe.starflow.novel.reader

import com.moe.starflow.data.NovelChapterStat
import com.moe.starflow.data.NovelFailureRow
import com.moe.starflow.novel.data.ImportedNovel
import com.moe.starflow.novel.model.NovelFormat
import com.moe.starflow.novel.translate.NovelImageTranslation
import com.moe.starflow.novel.translate.NovelParagraph
import com.moe.starflow.novel.translate.NovelParagraphType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `NovelChapterLoadCoordinator` 的行为单测（纯 JVM，不依赖 Android View 或源码文本守卫）。
 *
 * 用测试协程调度器与可控挂起点验证公共接缝：
 * - 过期加载按 loadToken 丢弃；
 * - 同章在途加载期间用户导航后按最新 pendingAnchor 落位（H4）；
 * - refreshTranslations 单飞可取消，旧快照不得覆盖新快照（M7）；
 * - scheduleRepaginate 防抖合并与 destroy 取消在途任务；
 * - ensureChapterTotal 去重与 totals/chars 通知；
 * - 滚动模式 paginate=false（H6）与 atLastPage 钉实际落位页。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NovelChapterLoadCoordinatorTest {

    @Test
    fun `loadToken 后发覆盖先发并丢弃过期结果`() = runTest {
        val host = RecordingHost()
        val coordinator = coordinator(this, host)

        val firstGate = CompletableDeferred<ChapterContent>()
        val secondGate = CompletableDeferred<ChapterContent>()
        var calls = 0
        host.contentLoader = {
            val gate = if (calls++ == 0) firstGate else secondGate
            // 模拟不响应取消的旧请求：即使旧结果晚回，也只能被 loadToken 丢弃
            withContext(NonCancellable) { gate.await() }
        }
        val oldContent = pageContent(0)
        val newContent = pageContent(1)

        coordinator.loadChapter(0, anchor = NovelAnchor(0, 0.1f))
        runCurrent()
        coordinator.loadChapter(0, anchor = NovelAnchor(0, 0.75f))
        runCurrent()

        secondGate.complete(newContent)
        advanceUntilIdle()
        assertEquals(1, host.renders.size)
        assertSame(newContent, coordinator.content)
        assertSame(newContent, host.renders.last().content)

        firstGate.complete(oldContent)
        advanceUntilIdle()
        assertEquals("过期结果不得覆盖最新内容", 1, host.renders.size)
        assertSame(newContent, coordinator.content)
    }

    @Test
    fun `同章在途加载期间用户导航后按最新 pendingAnchor 落位`() = runTest {
        val host = RecordingHost()
        val coordinator = coordinator(this, host)

        val gate = CompletableDeferred<ChapterContent>()
        host.contentLoader = { gate.await() }
        val loaded = pageContent(0)
        val requested = NovelAnchor(0, 0.1f)
        val latest = NovelAnchor(0, 0.75f)

        coordinator.loadChapter(0, anchor = requested)
        runCurrent()

        coordinator.markUserNavigation()
        coordinator.setPendingAnchor(latest)
        gate.complete(loaded)
        advanceUntilIdle()

        val render = host.renders.single()
        assertEquals("落位锚点必须是导航后的最新 pendingAnchor", latest, render.anchor)
        assertEquals(2, render.page)
        assertEquals(latest, render.pinned)
        assertEquals("carryAnchor 钉住逻辑位置", latest, coordinator.carryAnchor)
        assertEquals("pendingAnchor 跟随落位", latest, coordinator.pendingAnchor)
    }

    @Test
    fun `refreshTranslations 单飞可取消且旧快照不覆盖新快照`() = runTest {
        val host = RecordingHost()
        val coordinator = coordinator(this, host)

        val oldGate = CompletableDeferred<Map<Int, String>>()
        val oldMap = mapOf(0 to "旧译文")
        val newMap = mapOf(0 to "新译文")
        var calls = 0
        host.translationsLoader = { _, _ ->
            when (++calls) {
                1 -> withContext(NonCancellable) { oldGate.await() }
                else -> newMap
            }
        }

        coordinator.refreshTranslations()
        runCurrent() // 第一次刷新挂在旧快照上

        coordinator.refreshTranslations()
        runCurrent()
        advanceUntilIdle()
        assertEquals("新快照生效", newMap, coordinator.translations)
        val request = host.contentRequests.single()
        assertEquals(newMap, request.translations)

        oldGate.complete(oldMap)
        advanceUntilIdle()
        assertEquals("旧快照晚到不得覆盖新快照", newMap, coordinator.translations)
        assertEquals("旧请求不得再触发加载", 1, host.contentRequests.size)
    }

    @Test
    fun `scheduleRepaginate 防抖合并为一次加载`() = runTest {
        val host = RecordingHost()
        val coordinator = coordinator(this, host)

        coordinator.scheduleRepaginate()
        advanceTimeBy(NovelChapterLoadCoordinator.REPAGINATE_DEBOUNCE_MS / 2)
        coordinator.scheduleRepaginate()
        advanceTimeBy(NovelChapterLoadCoordinator.REPAGINATE_DEBOUNCE_MS / 2)
        assertEquals("防抖窗口内不触发加载", 0, host.contentRequests.size)

        advanceUntilIdle()
        assertEquals("连续尺寸变化合并成一次加载", 1, host.contentRequests.size)
        assertEquals(1, host.renders.size)
    }

    @Test
    fun `destroy 取消在途防抖任务与章节加载`() = runTest {
        val host = RecordingHost()
        val coordinator = coordinator(this, host)
        coordinator.scheduleRepaginate()
        advanceTimeBy(1)
        coordinator.destroy()
        advanceUntilIdle()
        assertEquals(0, host.contentRequests.size)
        assertTrue(host.renders.isEmpty())

        val loadHost = RecordingHost()
        val loading = coordinator(this, loadHost)
        val gate = CompletableDeferred<ChapterContent>()
        loadHost.contentLoader = {
            withContext(NonCancellable) { gate.await() }
        }
        loading.loadChapter(0)
        runCurrent()
        assertEquals(1, loadHost.contentRequests.size)
        loading.destroy()
        gate.complete(pageContent(0))
        advanceUntilIdle()
        assertTrue("destroy 后在途加载不得再上屏", loadHost.renders.isEmpty())
    }

    @Test
    fun `ensureChapterTotal 去重且更新 chapterTotals chapterChars 并通知`() = runTest {
        val host = RecordingHost()
        val coordinator = coordinator(this, host)
        val gate = CompletableDeferred<Unit>()
        host.images = true
        host.totalLoader = { _, _, _ ->
            gate.await()
            42
        }
        host.charsLoader = { _, _ -> 1234 }

        coordinator.ensureChapterTotal(1)
        coordinator.ensureChapterTotal(1)
        runCurrent()
        coordinator.ensureChapterTotal(1)
        assertEquals("同一章只拉取一次总段数", 1, host.totalCalls)
        assertTrue(host.totalResolved.isEmpty())
        assertTrue(host.lastTotalIncludeImages)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("同一章只拉取一次字数", 1, host.charsCalls)
        assertEquals(42, coordinator.chapterTotals[1])
        assertEquals(1234, coordinator.chapterChars[1])
        assertEquals(listOf(Triple(1, 42, 1234)), host.totalResolved)

        coordinator.ensureChapterTotal(1)
        advanceUntilIdle()
        assertEquals("已有缓存不再重复拉取", 1, host.totalCalls)
        assertEquals(1, host.totalResolved.size)
    }

    @Test
    fun `滚动模式加载传 paginate false 并按段定位`() = runTest {
        val host = RecordingHost()
        host.scrollMode = true
        val coordinator = coordinator(this, host)

        coordinator.loadChapter(0, anchor = NovelAnchor(0, 0.75f))
        advanceUntilIdle()

        val request = host.contentRequests.single()
        assertFalse("滚动模式必须跳过分页", request.paginate)
        assertNull("滚动模式不向分页器传锚点", request.anchor)
        val render = host.renders.single()
        assertTrue(render.scrollMode)
        assertEquals(
            NovelScrollMapping.positionOf(render.content, 0),
            render.scrollPosition,
        )
    }

    @Test
    fun `atLastPage 钉实际落位末页锚点`() = runTest {
        val host = RecordingHost()
        val coordinator = coordinator(this, host)
        val loaded = pageContent(0)
        host.contentLoader = { loaded }

        coordinator.loadChapter(0, atLastPage = true)
        advanceUntilIdle()

        val expected = NovelAnchors.ofPage(loaded.pages, loaded.displayTexts, loaded.pages.lastIndex)
        val render = host.renders.single()
        assertEquals(loaded.pages.lastIndex, render.page)
        assertEquals(expected, render.pinned)
        assertEquals("atLastPage 不得钉默认 NovelAnchor(0)", expected, coordinator.carryAnchor)
        assertEquals(expected, coordinator.pendingAnchor)
    }

    private fun coordinator(scope: TestScope, host: RecordingHost): NovelChapterLoadCoordinator {
        val coordinator = NovelChapterLoadCoordinator(scope, host)
        coordinator.setBook(bookOf())
        coordinator.setChapterCount(3)
        coordinator.restorePosition(0, NovelAnchor(0))
        return coordinator
    }

    private fun bookOf() = ImportedNovel(
        id = 1L,
        title = "测试书",
        localRoot = "/tmp/novel",
        format = NovelFormat.TXT,
        chapterCount = 3,
        addedAt = 1L,
    )

    /** 整章一段 400 字，被切成 4 页（每页 100 字），方便断言锚点落位页。 */
    private fun pageContent(chapter: Int = 0): ChapterContent {
        val text = "x".repeat(400)
        val paragraphs = listOf(NovelParagraph(0, NovelParagraphType.TEXT, text))
        val pages = (0 until 4).map { i ->
            NovelPage(listOf(PageSegment(0, i * 100, (i + 1) * 100, i * 5, (i + 1) * 5)))
        }
        return ChapterContent(
            chapterIndex = chapter,
            title = "章$chapter",
            paragraphs = paragraphs,
            displayTexts = mapOf(0 to text),
            pages = pages,
            translatableIndexes = setOf(0),
        )
    }

    private class RecordingHost : NovelChapterLoadCoordinator.Host {
        var scrollMode = false
        var images = false
        var display = NovelDisplayMode.TRANSLATED
        var style = NovelTextStyle(40f, 1f, 0f, 21f, keepParagraphsWhole = false)
        var pagerBusy = false

        var translationsLoader: suspend (ImportedNovel, Int) -> Map<Int, String> =
            { _, _ -> emptyMap() }
        var imageTranslationsLoader: suspend (ImportedNovel, Int) -> Map<Int, NovelImageTranslation> =
            { _, _ -> emptyMap() }
        var contentLoader: suspend (NovelChapterLoadCoordinator.ChapterLoadRequest) -> ChapterContent =
            { request ->
                ChapterContent(request.chapterIndex, "", emptyList(), emptyMap(), emptyList())
            }
        var statsLoader: suspend (ImportedNovel) -> Map<Int, NovelChapterStat> =
            { emptyMap() }
        var failuresLoader: suspend (ImportedNovel) -> Map<Int, List<NovelFailureRow>> =
            { emptyMap() }
        var totalLoader: suspend (ImportedNovel, Int, Boolean) -> Int =
            { _, _, _ -> 0 }
        var charsLoader: suspend (ImportedNovel, Int) -> Int =
            { _, _ -> 0 }

        val contentRequests = mutableListOf<NovelChapterLoadCoordinator.ChapterLoadRequest>()
        val renders = mutableListOf<NovelChapterLoadCoordinator.ChapterRender>()
        val totalResolved = mutableListOf<Triple<Int, Int, Int>>()
        var statsRefreshedCount = 0
        var chromeRefreshOnlyCount = 0
        var switchCount = 0
        var totalCalls = 0
        var charsCalls = 0
        var lastTotalIncludeImages = false

        override fun isScrollMode(): Boolean = scrollMode
        override fun imagesEnabled(): Boolean = images
        override fun displayMode(): NovelDisplayMode = display
        override fun textStyle(): NovelTextStyle = style
        override fun viewport(): NovelChapterLoadCoordinator.Viewport =
            NovelChapterLoadCoordinator.Viewport(1080, 1920)
        override fun isPagerBusy(): Boolean = pagerBusy

        override suspend fun loadTranslations(
            book: ImportedNovel,
            chapterIndex: Int,
        ): Map<Int, String> = translationsLoader(book, chapterIndex)

        override suspend fun loadImageTranslations(
            book: ImportedNovel,
            chapterIndex: Int,
        ): Map<Int, NovelImageTranslation> = imageTranslationsLoader(book, chapterIndex)

        override suspend fun loadContent(
            request: NovelChapterLoadCoordinator.ChapterLoadRequest,
        ): ChapterContent {
            contentRequests += request
            return contentLoader(request)
        }

        override suspend fun loadChapterStats(book: ImportedNovel): Map<Int, NovelChapterStat> =
            statsLoader(book)

        override suspend fun loadChapterFailures(
            book: ImportedNovel,
        ): Map<Int, List<NovelFailureRow>> = failuresLoader(book)

        override suspend fun loadChapterTotal(
            book: ImportedNovel,
            chapterIndex: Int,
            includeImages: Boolean,
        ): Int {
            totalCalls++
            lastTotalIncludeImages = includeImages
            return totalLoader(book, chapterIndex, includeImages)
        }

        override suspend fun loadChapterChars(book: ImportedNovel, chapterIndex: Int): Int {
            charsCalls++
            return charsLoader(book, chapterIndex)
        }

        override fun onChapterSwitch() {
            switchCount++
        }

        override fun onChapterLoadingStarted(token: Int) = Unit

        override fun onChapterLoadingFinished(token: Int) = Unit

        val imageReplacedCalls = mutableListOf<Map<Int, NovelImageTranslation>>()

        override fun onImageTranslationsReplaced(
            imageTranslations: Map<Int, NovelImageTranslation>,
        ) {
            imageReplacedCalls += imageTranslations
        }

        override fun onChapterRendered(render: NovelChapterLoadCoordinator.ChapterRender) {
            renders += render
        }

        override fun onTranslationChromeRefreshOnly() {
            chromeRefreshOnlyCount++
        }

        override fun onChapterStatsRefreshed() {
            statsRefreshedCount++
        }

        override fun onChapterTotalResolved(index: Int, total: Int, chars: Int) {
            totalResolved += Triple(index, total, chars)
        }
    }

    @Test
    fun `invalidateChapterTotals 清空分母缓存并按新图片开关重算`() = runTest {
        val host = RecordingHost().apply {
            images = false
            totalLoader = { _, _, includeImages -> if (includeImages) 12 else 10 }
        }
        val coord = NovelChapterLoadCoordinator(this, host)
        coord.setBook(bookOf())

        coord.ensureChapterTotal(0)
        advanceUntilIdle()
        assertEquals(10, coord.chapterTotals[0])
        assertEquals(1, host.totalCalls)

        host.images = true
        coord.invalidateChapterTotals()
        coord.ensureChapterTotal(0)
        advanceUntilIdle()
        assertEquals(12, coord.chapterTotals[0])
        assertEquals(2, host.totalCalls)
    }

    @Test
    fun `切到新章读译文失败不沿用上一章译文`() = runTest {
        val host = RecordingHost().apply {
            translationsLoader = { _, ch ->
                if (ch == 0) mapOf(0 to "第0章译文") else error("boom")
            }
        }
        val coord = NovelChapterLoadCoordinator(this, host)
        coord.setBook(bookOf())

        coord.loadChapter(0)
        advanceUntilIdle()
        assertEquals(mapOf(0 to "第0章译文"), coord.translations)

        coord.loadChapter(1)
        advanceUntilIdle()
        assertTrue("跨章读译文异常不能残留上一章译文", coord.translations.isEmpty())
    }

    @Test
    fun `invalidateChapterTotals 取消或作废在途旧分母拉取不回填旧值`() = runTest {
        val oldGate = kotlinx.coroutines.CompletableDeferred<Int>()
        val host = RecordingHost().apply {
            images = false
            totalLoader = { _, _, includeImages ->
                if (!includeImages) oldGate.await() else 12
            }
        }
        val coord = NovelChapterLoadCoordinator(this, host)
        coord.setBook(bookOf())

        // 发起旧口径（不含图片）的分母拉取并挂起在途
        coord.ensureChapterTotal(0)
        runCurrent()
        assertEquals(1, host.totalCalls)

        // 切换「同时翻译图片」并失效分母缓存，立即发起新口径拉取
        host.images = true
        coord.invalidateChapterTotals()
        coord.ensureChapterTotal(0)
        advanceUntilIdle()
        assertEquals("新口径应先落账为 12", 12, coord.chapterTotals[0])

        // 若旧请求晚到完成，不得覆盖新分母，也不得再回调旧结果
        oldGate.complete(10)
        advanceUntilIdle()
        assertEquals("迟到旧分母不得覆盖新口径", 12, coord.chapterTotals[0])
        assertEquals(12, host.totalResolved.last().second)
    }

    @Test
    fun `切章加载 loadContent 挂起期间不提前发布新章译文与图片状态`() = runTest {
        val ch1ContentGate = kotlinx.coroutines.CompletableDeferred<ChapterContent>()
        val ch0Img = NovelImageTranslation(
            sourceLang = "ja",
            targetLang = "zh",
            ocrEngine = "test",
            blocks = emptyList(),
        )
        val ch1Img = NovelImageTranslation(
            sourceLang = "ja",
            targetLang = "zh",
            ocrEngine = "test-ch1",
            blocks = emptyList(),
        )
        val host = RecordingHost().apply {
            translationsLoader = { _, ch -> mapOf(0 to "第${ch}章译文") }
            imageTranslationsLoader = { _, ch -> if (ch == 0) mapOf(1 to ch0Img) else mapOf(1 to ch1Img) }
            contentLoader = { req ->
                if (req.chapterIndex == 1) ch1ContentGate.await()
                else pageContent(req.chapterIndex)
            }
        }
        val coord = NovelChapterLoadCoordinator(this, host)
        coord.setBook(bookOf())

        coord.loadChapter(0)
        advanceUntilIdle()
        assertEquals(0, coord.chapterIndex)
        assertEquals(mapOf(0 to "第0章译文"), coord.translations)
        assertEquals(mapOf(1 to ch0Img), coord.imageTranslations)
        val replacedAfterCh0 = host.imageReplacedCalls.size

        // 发起切章到第 1 章，在 loadContent 挂起期间必须仍保持第 0 章的译文与图片状态
        coord.loadChapter(1)
        runCurrent()
        assertEquals("loadContent 未完成前 chapterIndex 仍为旧章", 0, coord.chapterIndex)
        assertEquals("loadContent 未完成前不得提前发布新章译文", mapOf(0 to "第0章译文"), coord.translations)
        assertEquals("loadContent 未完成前不得提前发布新章图片译文", mapOf(1 to ch0Img), coord.imageTranslations)
        assertEquals("loadContent 未完成前不得提前回调 onImageTranslationsReplaced", replacedAfterCh0, host.imageReplacedCalls.size)

        // loadContent 完成后同一提交点发布新章状态并通知宿主
        ch1ContentGate.complete(pageContent(1))
        advanceUntilIdle()
        assertEquals(1, coord.chapterIndex)
        assertEquals(mapOf(0 to "第1章译文"), coord.translations)
        assertEquals(mapOf(1 to ch1Img), coord.imageTranslations)
        assertEquals(replacedAfterCh0 + 1, host.imageReplacedCalls.size)
        assertEquals(mapOf(1 to ch1Img), host.imageReplacedCalls.last())
    }

    @Test
    fun `切章 loadContent 抛非取消异常时不污染旧章译文与图片状态`() = runTest {
        val ch0Img = NovelImageTranslation(sourceLang = "ja", targetLang = "zh", ocrEngine = "test", blocks = emptyList())
        val ch1Img = NovelImageTranslation(sourceLang = "ja", targetLang = "zh", ocrEngine = "test-ch1", blocks = emptyList())
        val host = RecordingHost().apply {
            translationsLoader = { _, ch -> mapOf(0 to "第${ch}章译文") }
            imageTranslationsLoader = { _, ch -> if (ch == 0) mapOf(1 to ch0Img) else mapOf(1 to ch1Img) }
            contentLoader = { req ->
                if (req.chapterIndex == 1) throw IllegalStateException("parse failed")
                else pageContent(req.chapterIndex)
            }
        }
        val caught = mutableListOf<Throwable>()
        val supervisedScope = kotlinx.coroutines.CoroutineScope(
            coroutineContext + kotlinx.coroutines.SupervisorJob() +
                kotlinx.coroutines.CoroutineExceptionHandler { _, e -> caught += e }
        )
        val coord = NovelChapterLoadCoordinator(supervisedScope, host)
        coord.setBook(bookOf())

        coord.loadChapter(0)
        advanceUntilIdle()
        val replacedAfterCh0 = host.imageReplacedCalls.size

        coord.loadChapter(1)
        advanceUntilIdle()
        assertEquals("应捕获 loadContent 抛出的非取消异常", 1, caught.size)
        assertEquals(0, coord.chapterIndex)
        assertEquals("加载失败后旧章译文必须保持完好", mapOf(0 to "第0章译文"), coord.translations)
        assertEquals("加载失败后旧章图片译文必须保持完好", mapOf(1 to ch0Img), coord.imageTranslations)
        assertEquals(replacedAfterCh0, host.imageReplacedCalls.size)
        coord.destroy()
    }

    @Test
    fun `refreshChapterStats 乱序完成时旧统计不得覆盖新统计`() = runTest {
        val oldStatsGate = kotlinx.coroutines.CompletableDeferred<Map<Int, NovelChapterStat>>()
        var callCount = 0
        val staleStat = NovelChapterStat(chapterIndex = 0, total = 5, success = 1)
        val freshStat = NovelChapterStat(chapterIndex = 0, total = 5, success = 5)
        val staleFailure = NovelFailureRow(chapterIndex = 0, paraIndex = 1, failCode = "OLD_ERR", sourceText = "src")
        val host = RecordingHost().apply {
            statsLoader = { _ ->
                if (++callCount == 1) oldStatsGate.await() else mapOf(0 to freshStat)
            }
            failuresLoader = { _ ->
                if (callCount == 1) mapOf(0 to listOf(staleFailure)) else emptyMap()
            }
        }
        val coord = NovelChapterLoadCoordinator(this, host)
        coord.setBook(bookOf())

        coord.refreshChapterStats()
        runCurrent()
        coord.refreshChapterStats()
        advanceUntilIdle()
        assertEquals(mapOf(0 to freshStat), coord.chapterStats)
        assertTrue(coord.chapterFailures.isEmpty())

        // 旧查询迟到完成，绝不能把新统计覆盖回旧值
        oldStatsGate.complete(mapOf(0 to staleStat))
        advanceUntilIdle()
        assertEquals("迟到旧统计不得覆盖新统计", mapOf(0 to freshStat), coord.chapterStats)
        assertTrue("迟到旧失败列表不得覆盖新状态", coord.chapterFailures.isEmpty())
    }
}
