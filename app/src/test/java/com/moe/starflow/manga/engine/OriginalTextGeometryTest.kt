package com.moe.starflow.manga.engine

import android.graphics.PointF
import android.graphics.Rect
import com.moe.starflow.manga.types.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OriginalTextGeometryTest {
    private fun page() = OcrSourceGeometry(120, 160, listOf(
        SourceTextMember(3, listOf(20f, 30f, 50f, 30f, 50f, 80f, 20f, 80f), 20f, TextDirection.VERTICAL_RL),
        SourceTextMember(9, listOf(65f, 30f, 85f, 30f, 85f, 80f, 65f, 80f), 20f, TextDirection.VERTICAL_RL)
    ))

    @Test fun originalMembersSurviveDetectionToRenderingWithoutLayoutGeometry() {
        val geometry = OriginalTextGeometry(page(), 4, listOf(3))
        val block = TextBlockInfo("原文", Rect(0, 0, 115, 150), null,
            fontSize = 20f, originalGeometry = geometry)
        val region = DetectionBridge.ocrToBubbleRegions(listOf(block)).single()
        assertSame(geometry, region.originalGeometry)
        assertEquals(listOf(20f,30f,50f,30f,50f,80f,20f,80f), geometry.members.single().points)
        assertEquals(listOf(3,9), geometry.source.members.map { it.id })
    }

    @Test fun geometryCopiesMutableInputsAndDoesNotReuseFrameIdentity() {
        val coords = mutableListOf(1f,2f,6f,2f,6f,9f,1f,9f)
        val member = SourceTextMember(0, coords, 5f, TextDirection.HORIZONTAL)
        coords[0] = 999f
        assertEquals(1f, member.points[0])
        assertNotEquals(page().frameId, page().frameId)
    }

    @Test fun missingMembersAndInvalidQuadsCannotAuthorizeErasure() {
        val source = page()
        assertFalse(OriginalTextGeometry(source, 1, listOf(88)).isReliable)
        val invalid = OcrSourceGeometry(30,30,listOf(SourceTextMember(0,listOf(1f,1f),4f,TextDirection.HORIZONTAL)))
        assertFalse(OriginalTextGeometry(invalid,0,listOf(0)).isReliable)
    }

    @Test fun incrementalRecognitionRetainsRealQuadAndFullRosterDespiteFiltering() {
        val source = page()
        val input = listOf(source.group(3,listOf(3)),source.group(9,listOf(9)))
        val lines = PPOcrV5Engine.recResultsToTextLines(
            listOf(RecResult("",0f), RecResult("文字",.95f)),
            listOf(Rect(1,1,119,159),Rect(1,1,119,159)),
            originalGeometries = input)
        assertEquals(1, lines.size)
        assertEquals(listOf(9), lines.single().originalGeometry!!.memberIds)
        assertSame(source, lines.single().originalGeometry!!.source)
        assertEquals(2, lines.single().originalGeometry!!.source.members.size)
    }
}
