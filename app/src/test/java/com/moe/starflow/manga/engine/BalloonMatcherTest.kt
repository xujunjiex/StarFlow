package com.moe.starflow.manga.engine

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 文字框 ↔ 气泡框配对的行为测试。
 *
 * 关键约定：只有「文字 90% 以上在气泡内」才算配对；配不上返回 null，
 * 宁可让擦除回退到"文字框外扩"，也不拿一个不相干的框去擦。
 */
@RunWith(RobolectricTestRunner::class)
class BalloonMatcherTest {

    @Test
    fun containedText_matchesEnclosingBalloon() {
        val balloon = Rect(100, 100, 400, 300)
        val text = Rect(160, 150, 340, 250)

        assertEquals(balloon, BalloonMatcher.match(text, listOf(balloon)))
    }

    @Test
    fun textMostlyOutside_doesNotMatch() {
        val balloon = Rect(100, 100, 200, 200)
        // 文字只有约 50% 落在气泡内
        val text = Rect(150, 150, 250, 250)

        assertNull(BalloonMatcher.match(text, listOf(balloon)))
    }

    @Test
    fun nestedBalloons_picksSmallest() {
        val outer = Rect(0, 0, 500, 500)
        val inner = Rect(120, 120, 380, 320)
        val text = Rect(180, 170, 320, 260)

        assertEquals(inner, BalloonMatcher.match(text, listOf(outer, inner)))
    }

    @Test
    fun noBalloons_returnsNull() {
        assertNull(BalloonMatcher.match(Rect(10, 10, 50, 50), emptyList()))
    }

    @Test
    fun containment_isRatioOfInnerArea() {
        // inner 完全在 outer 内 → 1.0
        assertEquals(1f, BalloonMatcher.containment(Rect(0, 0, 100, 100), Rect(10, 10, 90, 90)), 0.0001f)
        // 完全不相交 → 0
        assertEquals(0f, BalloonMatcher.containment(Rect(0, 0, 100, 100), Rect(200, 200, 300, 300)), 0.0001f)
        // 一半面积相交 → 0.5
        assertEquals(0.5f, BalloonMatcher.containment(Rect(0, 0, 100, 100), Rect(50, 0, 150, 100)), 0.0001f)
    }
}
