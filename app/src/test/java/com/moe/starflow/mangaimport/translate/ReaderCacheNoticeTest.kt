package com.moe.starflow.mangaimport.translate

import android.content.Context
import com.moe.starflow.mangaimport.data.ImportedManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 「翻译完成（3/12 命中缓存，9 条调用 API）」这条提示的口径。
 *
 * 这是用户明确要的东西：**同页重翻时日志里一条 API 调用都没有，界面必须说得出来这次是缓存**，
 * 而且要说清命中多少条 —— 只写"有缓存"用户没法判断是不是坏了。
 *
 * 分子分母的定义有一处极易写错：分母是「有文字可判定的气泡数」，不是「气泡数」——
 * 只含符号的气泡不走翻译、但也确实没调 API，漏掉它们会让分母比用户数出来的少。
 *
 * ⚠️ 2026-10 R6.5：统计从"控制器的两个实例字段"改成**按次调用的产物** [CacheOutcome]
 * （两页并发时字段会互串，而且章节批量路径只写不读、纯污染）。所以这里改成直接调新签名。
 */
@RunWith(RobolectricTestRunner::class)
class ReaderCacheNoticeTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun controller(): ReaderTranslationController = ReaderTranslationController(
        ctx,
        ImportedManga(id = 1L, title = "t", localRoot = "/tmp/x", isArchive = false,
            coverPath = null, pageCount = 1, addedAt = 1L),
        CoroutineScope(Dispatchers.Unconfined),
    )

    private fun ReaderTranslationController.notice(hits: Int, candidates: Int, total: Int): String? =
        cacheNotice(page = 1, total = total, cache = CacheOutcome(candidates = candidates, hits = hits))

    @Test
    fun noCacheHit_returnsNull_soCallerKeepsPlainDoneText() {
        val c = controller()
        assertNull("没有命中缓存就不该改文案", c.notice(hits = 0, candidates = 5, total = 5))
    }

    @Test
    fun allFromCache_saysSoExplicitly() {
        val text = controller().notice(hits = 12, candidates = 12, total = 12)!!
        assertTrue("必须点明一条都没调 API：$text", text.contains("12"))
    }

    @Test
    fun partialCache_reportsBothHitCountAndApiCount() {
        val text = controller().notice(hits = 3, candidates = 12, total = 12)!!
        // 用户要的正是「12 条里面命中 3 条」这个口径
        assertTrue("要给出命中数：$text", text.contains("3"))
        assertTrue("要给出分母：$text", text.contains("12"))
        assertTrue("要给出真正调 API 的条数：$text", text.contains("9"))
    }

    @Test
    fun apiCountIsDerivedFromCandidatesMinusHits_neverNegative() {
        // API 条数 = 候选 - 命中；即便 total 传得离谱也不能出现负数
        val text = controller().notice(hits = 12, candidates = 12, total = 1)!!
        assertTrue("不能出现负数：$text", !text.contains("-"))
    }

    @Test
    fun cacheNotice_neverThrowsOnZeroTotal() {
        assertNotNull(controller().notice(hits = 1, candidates = 1, total = 0))
    }

    @Test
    fun failureNoticeWinsOverPureCacheHit() {
        val text = controller().cacheNotice(
            page = 12,
            total = 4,
            cache = CacheOutcome(
                candidates = 4,
                hits = 4,
                failedCount = 1,
                sampleError = "HTTP 400：Output data may contain inappropriate content.",
            ),
        )
        assertNotNull("失败气泡必须优先于「全部命中缓存」提示", text)
        assertTrue("提示应包含失败气泡数：$text", text!!.contains("1"))
        assertTrue(
            "提示应包含审核拦截说明：$text",
            text.contains(ctx.getString(com.moe.starflow.R.string.translate_failure_reason_filtered)),
        )
        assertFalse(
            "存在失败气泡时不能被纯缓存提示覆盖：$text",
            text.contains(ctx.getString(com.moe.starflow.R.string.reader_translate_all_cached, 4)),
        )
    }

    @Test
    fun hitsAboveCandidates_clampsApiCountInsteadOfGoingNegative() {
        val text = controller().notice(hits = 12, candidates = 5, total = 5)!!
        assertFalse("API 条数不能为负数：$text", text.contains("-"))
        assertTrue("分母仍应取本次候选/总数：$text", text.contains("5"))
    }

    @Test
    fun failedCountAboveCandidates_clampsWithoutCrashingOrGoingNegative() {
        val text = controller().cacheNotice(
            page = 3,
            total = 2,
            cache = CacheOutcome(candidates = 2, hits = 2, failedCount = 5, sampleError = null),
        )
        assertNotNull("失败数超过候选数时仍须给出可读提示", text)
        assertTrue("提示应包含失败气泡数：$text", text!!.contains("5"))
        assertFalse("失败条数不能为负数：$text", text.contains("-"))
    }

    @Test
    fun partialFailure_reportsFailedCountAndContentFilterReason() {
        val text = controller().cacheNotice(
            page = 20,
            total = 6,
            cache = CacheOutcome(
                candidates = 8,
                hits = 0,
                failedCount = 2,
                sampleError = "HTTP 400：Output data may contain inappropriate content.",
            ),
        )
        assertNotNull("部分气泡失败时必须返回可见提示，不能回落为普通「翻译完成」", text)
        assertTrue("提示应包含失败气泡数：$text", text!!.contains("2"))
        assertTrue(
            "提示应包含审核拦截说明：$text",
            text.contains(ctx.getString(com.moe.starflow.R.string.translate_failure_reason_filtered)),
        )
    }
}
