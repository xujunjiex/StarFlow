package com.moe.starflow.mangaimport.translate

import android.content.Context
import com.moe.starflow.mangaimport.data.ImportedManga
import com.moe.starflow.mangaimport.translate.ReaderTranslationController.SrChapterJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [ReaderTranslationController.busySource] / [ReaderTranslationController.cancelBusy] 行为契约：
 * - 优先级顺序恒为 `CHAPTER_SR > CHAPTER_TRANSLATE > PAGE_MODE > NONE`；
 * - `cancelBusy(PAGE_MODE)` 仅停止页面模式并回退手动，不顺手清掉其他源；
 * - `srBatchBlockedByTranslate()` 在 `PAGE_MODE` 下也必须拦截（自动/增量会持续抢占 OcrLock）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderBusySourceTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun controller(): ReaderTranslationController = ReaderTranslationController(
        ctx,
        ImportedManga(
            id = 42L,
            title = "busy-test",
            localRoot = "/tmp/busy-test",
            isArchive = false,
            coverPath = null,
            pageCount = 10,
            addedAt = 1L,
        ),
        CoroutineScope(Dispatchers.Unconfined),
    )

    @Suppress("UNCHECKED_CAST")
    private fun setSrChapterJob(c: ReaderTranslationController, job: SrChapterJob?) {
        val srField = ReaderTranslationController::class.java.getDeclaredField("superResolution")
        srField.isAccessible = true
        val sr = srField.get(c)
        val flowField = sr.javaClass.getDeclaredField("_srChapterJob")
        flowField.isAccessible = true
        (flowField.get(sr) as MutableStateFlow<SrChapterJob?>).value = job
    }

    private fun setManualJob(c: ReaderTranslationController, job: Job?) {
        val f = ReaderTranslationController::class.java.getDeclaredField("manualJob")
        f.isAccessible = true
        f.set(c, job)
    }

    @Test
    fun idleController_reportsNoneAndNotBlocked() {
        val c = controller()
        assertEquals(BusySource.NONE, c.busySource())
        assertFalse(c.srBatchBlockedByTranslate())
        assertFalse(c.translateBatchBlockedBySr())
        assertEquals("", c.busyHint(BusySource.NONE))
        assertEquals("", c.cancelBusy(BusySource.NONE))
    }

    @Test
    fun pageModeAndActiveManualJob_reportPageModeAndBlockSrBatch() {
        val c = controller()
        c.translateMode.value = ReaderTranslationController.MODE_AUTO
        assertEquals(BusySource.PAGE_MODE, c.busySource())
        assertTrue("自动页面模式必须挡住超分本章", c.srBatchBlockedByTranslate())
        assertTrue(c.busyHint(BusySource.PAGE_MODE).isNotBlank())

        c.translateMode.value = ReaderTranslationController.MODE_MANUAL
        val activeJob = Job()
        setManualJob(c, activeJob)
        assertEquals(BusySource.PAGE_MODE, c.busySource())
        assertTrue(c.srBatchBlockedByTranslate())
        activeJob.cancel()
        assertEquals(BusySource.NONE, c.busySource())
    }

    @Test
    fun chapterSrOutranksPageMode_andBlocksTranslateBatch() {
        val c = controller()
        c.translateMode.value = ReaderTranslationController.MODE_AUTO
        setSrChapterJob(c, SrChapterJob(chapterIndex = 0, done = 1, total = 5, page = 1))

        assertEquals("超分本章优先级必须高于页面模式", BusySource.CHAPTER_SR, c.busySource())
        assertTrue(c.translateBatchBlockedBySr())
        assertFalse("已被 CHAPTER_SR 占据时不再报被翻译挡住", c.srBatchBlockedByTranslate())
        assertTrue(c.busyHint(BusySource.CHAPTER_SR).isNotBlank())
    }

    @Test
    fun cancelBusyPageMode_resetsToManualWithoutClearingSrJob() {
        val c = controller()
        c.translateMode.value = ReaderTranslationController.MODE_AHEAD
        val srJob = SrChapterJob(chapterIndex = 1, done = 0, total = 3, page = 0)
        setSrChapterJob(c, srJob)

        val msg = c.cancelBusy(BusySource.PAGE_MODE)
        assertTrue(msg.isNotBlank())
        assertEquals(ReaderTranslationController.MODE_MANUAL, c.translateMode.value)
        assertEquals("cancelBusy(PAGE_MODE) 不得顺手清掉超分本章状态", srJob, c.srChapterJob.value)
    }
}
