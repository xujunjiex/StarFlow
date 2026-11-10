package com.moe.starflow.manga.render

import org.junit.Assert.assertEquals
import org.junit.Test

/** 横排 `。，、` 的光学宽度（参考实现的 TARGET_PUNCTS / punctAlign=half）。 */
class HorizontalTypographyTest {

    private fun natural(s: String): Float = s.length * 10f

    @Test
    fun advance_compressesOnlyTargetPunctuation() {
        assertEquals(5f, HorizontalTypography.advance('。', 10f, 10f), 0.01f)
        assertEquals(5f, HorizontalTypography.advance('，', 10f, 10f), 0.01f)
        assertEquals(5f, HorizontalTypography.advance('、', 10f, 10f), 0.01f)
        assertEquals(10f, HorizontalTypography.advance('あ', 10f, 10f), 0.01f)
        assertEquals(10f, HorizontalTypography.advance('！', 10f, 10f), 0.01f)
    }

    @Test
    fun lineWidth_compressesTargetPunctuationOnly() {
        assertEquals(25f, HorizontalTypography.lineWidth("あ、い", 10f, 0f, ::natural), 0.01f)
        assertEquals(45f, HorizontalTypography.lineWidth("蜜桃公主，", 10f, 0f, ::natural), 0.01f)
        assertEquals(20f, HorizontalTypography.lineWidth("あい", 10f, 0f, ::natural), 0.01f)
    }

    @Test
    fun lineWidth_trackingCountsEachGapOnce() {
        assertEquals(27f, HorizontalTypography.lineWidth("あ、い", 10f, 1f, ::natural), 0.01f)
    }

    /** 不含压缩标点时必须整串量宽（保留拉丁 kerning/连字），不能逐字拆开。 */
    @Test
    fun lineWidth_withoutCompressedPunctuationMeasuresWholeString() {
        val calls = mutableListOf<String>()
        val width = HorizontalTypography.lineWidth("ab", 10f, 0f) { calls += it; 7f }
        assertEquals(7f, width, 0.01f)
        assertEquals(listOf("ab"), calls)
    }

    /** 代理对（emoji）算一个字形，不能拆成两个 0.5 字宽。 */
    @Test
    fun lineWidth_keepsSurrogatePairWhole() {
        val width = HorizontalTypography.lineWidth("😀，", 10f, 0f) { s ->
            if (s == "😀") 10f else s.length * 10f
        }
        assertEquals(15f, width, 0.01f)
    }
}
