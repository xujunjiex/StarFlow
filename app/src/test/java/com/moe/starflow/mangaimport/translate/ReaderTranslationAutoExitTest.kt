package com.moe.starflow.mangaimport.translate

import android.content.Context
import com.moe.starflow.mangaimport.data.ImportedManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

    private fun withController(block: (ReaderTranslationController) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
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

        c.setPanelOpen(true)
        assertEquals("打开面板不得回退手动", ReaderTranslationController.MODE_AUTO, c.translateMode.value)

        c.setPanelOpen(false)
        assertEquals("关闭面板应保持自动模式", ReaderTranslationController.MODE_AUTO, c.translateMode.value)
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
    fun startChapterJob_revertsAutoModeToManualBeforeQueueingChapter() = withController { c ->
        c.setMode(ReaderTranslationController.MODE_AUTO)
        c.startChapterJob(chapterIndex = 0, pages = listOf(0, 1), label = "Ch1", startPage = 0)
        assertEquals(
            "启动章节批量任务必须把前台模式回退手动，避免状态分裂",
            ReaderTranslationController.MODE_MANUAL,
            c.translateMode.value,
        )
    }
}
