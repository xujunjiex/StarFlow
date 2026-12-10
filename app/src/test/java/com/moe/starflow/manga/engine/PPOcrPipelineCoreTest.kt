package com.moe.starflow.manga.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 共享 PP-OCR 流水线核心的纯行为测试。
 * 覆盖 V5/V6 唯一差异（dilation / scoreMode / minHeight / 文本分数）与后处理一致性。
 */
@RunWith(RobolectricTestRunner::class)
class PPOcrPipelineCoreTest {

    private fun config(
        v6: Boolean,
        boxThresh: Float = 0.3f,
        useDilation: Boolean = v6,
        scoreMode: String = "fast",
        minHeight: Int = if (v6) 30 else 0,
        widthHeightRatio: Float = -1f,
        textScoreThresh: Float = 0.45f,
    ) = PPOcrPipelineConfig(
        tag = if (v6) "PPOcrV6Engine" else "PPOcrV5Engine",
        detThresh = if (v6) 0.3f else 0.1f,
        boxThresh = boxThresh,
        unclipRatio = 1.6,
        maxCandidates = 500,
        limitSideLen = 1200,
        limitType = "max",
        textScoreThresh = textScoreThresh,
        largeBoxEnabled = false,
        largeBoxRatio = 0.6f,
        useDilation = useDilation,
        scoreMode = scoreMode,
        minHeight = minHeight,
        widthHeightRatio = widthHeightRatio,
    )

    @Test
    fun dilateMaskBytes_expandsFourNeighbourhoodWithoutWrappingRows() {
        val w = 5
        val h = 5
        val src = ByteArray(w * h)
        // 内部点 (2,2) + 左边界点 (0,1) + 右边界点 (4,3)
        src[2 * w + 2] = 1
        src[1 * w + 0] = 1
        src[3 * w + 4] = 1

        val dst = PPOcrPipelineCore.dilateMaskBytes(src, w, h)

        // 内部点四邻域
        assertEquals(1, dst[1 * w + 2].toInt())
        assertEquals(1, dst[2 * w + 1].toInt())
        assertEquals(1, dst[2 * w + 2].toInt())
        assertEquals(1, dst[2 * w + 3].toInt())
        assertEquals(1, dst[3 * w + 2].toInt())
        // 左边界 (0,1) 不得向左回绕点亮上一行行尾 (4,0)
        assertEquals(0, dst[0 * w + 4].toInt())
        // 右边界 (4,3) 不得向右回绕点亮下一行行首 (0,4)
        assertEquals(0, dst[4 * w + 0].toInt())
        // 内部点 (2,2) 的未被边界点邻接的对角 (3,1) 与 (1,3) 不应被点亮
        assertEquals(0, dst[1 * w + 3].toInt())
        assertEquals(0, dst[3 * w + 1].toInt())
    }

    @Test
    fun shouldSkipDet_v5NeverSkipsWhileV6SkipsThinSingleLine() {
        assertFalse(PPOcrPipelineCore.shouldSkipDet(900, 20, config(v6 = false)))
        assertTrue(PPOcrPipelineCore.shouldSkipDet(900, 20, config(v6 = true)))
        // 达到最小高度即不再跳过
        assertFalse(PPOcrPipelineCore.shouldSkipDet(900, 40, config(v6 = true)))
        // 宽高比未超过配置阈值时不跳过
        assertFalse(PPOcrPipelineCore.shouldSkipDet(100, 20, config(v6 = true, widthHeightRatio = 10f)))
        assertTrue(PPOcrPipelineCore.shouldSkipDet(900, 20, config(v6 = true, widthHeightRatio = 10f)))
    }

    @Test
    fun postprocessDetAndDebug_agreeForEveryScoreModeAndDilationCombination() {
        val pred = FloatArray(64 * 64)
        // 强候选（通过 box_thresh）
        for (y in 10..29) for (x in 10..29) pred[y * 64 + x] = .95f
        // 弱候选（过 detThresh=0.3 但低于 box_thresh=0.5；仅调试结果记录为丢弃）
        for (y in 40..55) for (x in 40..55) pred[y * 64 + x] = .35f

        val prevFlow = PPOcrDetGeometry.verticalScanFlowIsLr
        PPOcrDetGeometry.verticalScanFlowIsLr = false
        try {
            for (scoreMode in listOf("fast", "slow")) {
                for (dilate in listOf(false, true)) {
                    val cfg = config(v6 = true, boxThresh = 0.5f, useDilation = dilate, scoreMode = scoreMode)
                    val normal = PPOcrPipelineCore.postprocessDet(pred, 64, 64, 64, 64, cfg)
                    val debug = PPOcrPipelineCore.postprocessDetDebug(pred, 64, 64, 64, 64, cfg)

                    assertEquals("$scoreMode/dilate=$dilate kept", normal.boxes.size, debug.keptBoxes.size)
                    assertEquals("$scoreMode/dilate=$dilate scores", normal.scores.sorted(), debug.keptScores.sorted())
                    assertTrue(normal.boxes.isNotEmpty())
                    normal.boxes.forEach { box ->
                        assertTrue("$scoreMode/dilate=$dilate missing box", debug.keptBoxes.any { it.contentEquals(box) })
                    }
                    // 弱候选不进 sourceMembers，只作为丢弃证据
                    assertTrue(debug.discardedReasons.any { it.startsWith("score=") })
                    assertEquals(normal.boxes.size, debug.sourceMembers.size)
                }
            }
        } finally {
            PPOcrDetGeometry.verticalScanFlowIsLr = prevFlow
        }
    }

    @Test
    fun boxToQuadPoints_preservesTlTrBrBlOrder() {
        val box = floatArrayOf(1f, 2f, 30f, 2f, 30f, 40f, 1f, 40f)

        val points = PPOcrPipelineCore.boxToQuadPoints(box)

        assertEquals(4, points.size)
        assertEquals(1f, points[0].x, 0f)
        assertEquals(2f, points[0].y, 0f)
        assertEquals(30f, points[1].x, 0f)
        assertEquals(2f, points[1].y, 0f)
        assertEquals(30f, points[2].x, 0f)
        assertEquals(40f, points[2].y, 0f)
        assertEquals(1f, points[3].x, 0f)
        assertEquals(40f, points[3].y, 0f)
    }

    @Test
    fun filterByTextScore_splitsKeptAndDiscardedWithoutReordering() {
        val boxes = listOf(
            floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
            floatArrayOf(2f, 2f, 3f, 2f, 3f, 3f, 2f, 3f),
            floatArrayOf(4f, 4f, 5f, 4f, 5f, 5f, 4f, 5f),
        )
        val texts = listOf("keep", "drop", "")
        val scores = listOf(0.9f, 0.2f, 0.8f)

        val result = PPOcrPipelineCore.filterByTextScore(boxes, texts, scores, config(v6 = true, textScoreThresh = 0.45f))

        assertEquals(listOf("keep", ""), result.texts)
        assertEquals(listOf(0.9f, 0.8f), result.scores)
        assertTrue(result.boxes[0] === boxes[0])
        assertTrue(result.boxes[1] === boxes[2])
        assertEquals(listOf("drop"), result.discardedTexts)
        assertEquals(listOf(0.2f), result.discardedScores)
        assertTrue(result.discardedBoxes.single() === boxes[1])
    }
}
