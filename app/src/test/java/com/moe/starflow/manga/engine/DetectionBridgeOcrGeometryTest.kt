package com.moe.starflow.manga.engine

import android.graphics.Rect
import com.moe.starflow.manga.types.TextBlockInfo
import com.moe.starflow.manga.types.TextDirection
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DetectionBridgeOcrGeometryTest {
    @Test fun finalDetSizeFilterReportsMembersBeforeTheyDisappear() {
        val box=floatArrayOf(1f,1f,20f,1f,20f,20f,1f,20f)
        val discarded=mutableListOf<FloatArray>()
        val result=PPOcrDetGeometry.filterDetRes(listOf(box),listOf(.9f),30,30,3,true,.5f) { q,_,_ -> discarded+=q }
        assertEquals(0,result.boxes.size)
        assertEquals(1,discarded.size)
    }
    @Test fun originalRosterRetainsFilteredMembersWithoutMatchingByRectangle() {
        val a=floatArrayOf(1f,1f,10f,1f,10f,15f,1f,15f)
        val b=floatArrayOf(12f,1f,20f,1f,20f,15f,12f,15f)
        val captured=com.moe.starflow.manga.types.captureOriginalGeometry(30,30,listOf(a,b),listOf(b,a.copyOf()))
        assertEquals(2,captured[0]!!.source.members.size)
        assertEquals(listOf(1),captured[0]!!.memberIds)
        org.junit.Assert.assertNull(captured[1])
    }
    @Test
    fun ocrToBubbleRegionsKeepsDetectedCharacterSizeForMergedVerticalColumns() {
        val block = TextBlockInfo(
            text = "今日晴朗\n天空湛蓝",
            boundingBox = Rect(20, 10, 160, 260),
            cornerPoints = null,
            isVertical = true,
            fontSize = 24f
        )

        val bubble = DetectionBridge.ocrToBubbleRegions(listOf(block), TextDirection.VERTICAL_LR).single()

        assertEquals(24f, bubble.fontSize, 0f)
        assertEquals(TextDirection.VERTICAL_LR, bubble.direction)
    }

    @Test
    fun missingCharacterSizeUsesDynamicGeometryEstimateInsteadOfMergedBounds() {
        val block = TextBlockInfo(
            text = "两列文字",
            boundingBox = Rect(20, 10, 160, 260),
            cornerPoints = null,
            isVertical = true,
            fontSize = null
        )

        val bubble = DetectionBridge.ocrToBubbleRegions(listOf(block), TextDirection.VERTICAL_LR).single()

        assertEquals(62.5f, bubble.fontSize, 0f)
    }
}
