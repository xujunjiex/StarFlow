package com.moe.starflow.mangaimport.translate

import android.content.Context
import com.moe.starflow.mangaimport.data.ImportedManga
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 漫画阅读器自动翻译退出机制契约测试（通过 [ReaderTranslationController] 公共接缝验证）：
 * - 打开/关闭底部面板不中断自动模式；
 * - 修改翻译相关参数在自动模式下回退手动、手动空闲时静默；
 * - 离开阅读器（非配置变更 onStop）回退手动，屏幕旋转（配置变更）保留模式；
 * - 启动章节批量任务先回退手动，避免模式仍亮着自动但前台队列已停。
 */
@RunWith(RobolectricTestRunner::class)
class ReaderTranslationAutoExitTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun withController(
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        block: (ReaderTranslationController) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val controller = ReaderTranslationController(
            ctx,
            ImportedManga(
                id = 99L,
                title = "exit-test",
                localRoot = "/tmp/manga-exit-test",
                isArchive = false,
                coverPath = null,
                pageCount = 5,
                addedAt = 1L,
            ),
            scope,
        )
        try {
            block(controller)
        } finally {
            controller.shutdownAll()
            scope.cancel()
        }
    }

    @Test
    fun setPanelOpen_keepsAutoModeRunningOnOpenAndClose() = withController { c ->
        c.setMode(ReaderTranslationController.MODE_AUTO)
        assertEquals(ReaderTranslationController.MODE_AUTO, c.translateMode.value)
        val versionBefore = c.version.value

        c.setPanelOpen(true)
        assertEquals("打开面板不得回退手动", ReaderTranslationController.MODE_AUTO, c.translateMode.value)
        assertEquals("打开面板不得触发额外状态版本号变动", versionBefore, c.version.value)

        c.setPanelOpen(false)
        assertEquals("关闭面板应保持自动模式", ReaderTranslationController.MODE_AUTO, c.translateMode.value)
        assertEquals("关闭面板不得打断已在运行的自动队列", versionBefore, c.version.value)
    }

    @Test
    fun pauseForTranslationParamChange_revertsAutoAndStaysSilentWhenManualIdle() = withController { c ->
        assertFalse("手动且空闲改参数应静默返回 false", c.pauseForTranslationParamChange())
        assertEquals(ReaderTranslationController.MODE_MANUAL, c.translateMode.value)

        c.setMode(ReaderTranslationController.MODE_AHEAD)
        assertTrue("增量模式改参数应中断并回退手动", c.pauseForTranslationParamChange())
        assertEquals(ReaderTranslationController.MODE_MANUAL, c.translateMode.value)
    }

    @Test
    fun onReaderStopped_preservesModeOnConfigChangeAndRevertsOnLeave() = withController { c ->
        c.setMode(ReaderTranslationController.MODE_AUTO)

        assertFalse("屏幕旋转（配置变更）不应中断回退", c.onReaderStopped(changingConfigurations = true))
        assertEquals(ReaderTranslationController.MODE_AUTO, c.translateMode.value)

        c.onReaderClosed(recreating = true)
        assertEquals("配置变更重建应保留模式", ReaderTranslationController.MODE_AUTO, c.translateMode.value)

        assertTrue("离开阅读器（非配置变更 onStop）必须回退手动", c.onReaderStopped(changingConfigurations = false))
        assertEquals(ReaderTranslationController.MODE_MANUAL, c.translateMode.value)
    }

    @Test
    fun startChapterJob_revertsAutoModeToManualBeforeQueueingChapter() = withController(StandardTestDispatcher()) { c ->
        c.setMode(ReaderTranslationController.MODE_AUTO)
        c.startChapterJob(chapterIndex = 0, pages = listOf(0, 1), label = "Ch1", startPage = 0)
        assertEquals(
            "启动章节批量任务必须把前台模式回退手动，避免状态分裂",
            ReaderTranslationController.MODE_MANUAL,
            c.translateMode.value,
        )
        assertTrue(
            "启动章节任务后应保留章节归属，不受前台取消信号误伤",
            c.isPageOwnedByChapterJob(0) && c.hasChapterJobOverlap(0, 1),
        )
    }

    @Test
    fun deletePageAndClearRange_areBlockedWhenOverlappingActiveChapterJob() = withController(StandardTestDispatcher()) { c ->
        c.startChapterJob(chapterIndex = 0, pages = listOf(0, 1), label = "Ch1", startPage = 0)
        assertTrue("前提：第 0/1 页应归属活跃章节任务", c.isPageOwnedByChapterJob(0))
        assertTrue("前提：范围 0..1 应与活跃章节任务重叠", c.hasChapterJobOverlap(0, 1))

        val deleted = kotlinx.coroutines.runBlocking { c.deletePage(0) }
        val cleared = kotlinx.coroutines.runBlocking { c.clearPageRange(0, 1) }

        assertFalse("章节任务进行中不得删除重叠页，避免迟到写回", deleted)
        assertEquals("章节任务进行中不得清空重叠章节范围，避免迟到写回", 0, cleared)
    }
}
