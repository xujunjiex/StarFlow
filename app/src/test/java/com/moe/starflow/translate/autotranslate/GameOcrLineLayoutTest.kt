package com.moe.starflow.translate.autotranslate

import com.moe.starflow.manga.engine.mergeBlockLines
import com.moe.starflow.manga.types.OcrResult
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.translate.GameLineBreaks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GameOcrLineLayoutTest {

    private fun box(l: Float, t: Float, r: Float, b: Float) =
        floatArrayOf(l, t, r, t, r, b, l, b)

    @Test
    fun ppOcrLinesKeepReadOrderAndNewlines() {
        val lower = box(0f, 60f, 300f, 90f)
        val upper = box(0f, 0f, 300f, 30f)
        val result = OcrResult(
            boxes = listOf(lower, upper),
            texts = listOf("second", "first"),
            scores = listOf(1f, 1f),
            elapseList = emptyList()
        )
        assertEquals("first\nsecond", result.toReadOrderText(TextDirection.VERTICAL_RL, true))
        assertEquals("firstsecond", result.toReadOrderText(TextDirection.VERTICAL_RL, false))
    }

    @Test
    fun ppOcrWithoutBoxesKeepsLines() {
        val result = OcrResult(
            boxes = emptyList(),
            texts = listOf("line1", "line2"),
            scores = emptyList(),
            elapseList = emptyList()
        )
        assertEquals("line1\nline2", result.toReadOrderText(TextDirection.VERTICAL_RL, true))
        assertEquals("line1line2", result.toReadOrderText(TextDirection.VERTICAL_RL, false))
    }

    @Test
    fun mlKitBlocksSeparatedByNewlinesLinesJoinedWithinBlock() {
        val blocks = listOf(
            listOf("U CAN SAY CHINESE,", "THAT'S OK."),
            listOf("  "),
            listOf("IDK IT'S TURE OR NOT.")
        )
        assertEquals(
            "U CAN SAY CHINESE, THAT'S OK.\nIDK IT'S TURE OR NOT.",
            mergeBlockLines(blocks, "en", true)
        )
        assertEquals(
            "U CAN SAY CHINESE, THAT'S OK. IDK IT'S TURE OR NOT.",
            mergeBlockLines(blocks, "en", false)
        )
        assertEquals(
            "你好\n世界",
            mergeBlockLines(listOf(listOf("你", "好"), listOf("世", "界")), "ja", true)
        )
        assertEquals(
            "你好世界",
            mergeBlockLines(listOf(listOf("你", "好"), listOf("世", "界")), "ja", false)
        )
    }

    @Test
    fun lineBreakSettingDefaultsOff() {
        assertFalse(GameLineBreaks.DEFAULT_ENABLED)
        assertEquals("game_preserve_line_breaks", GameLineBreaks.KEY_ENABLED)
    }

    @Test
    fun normalizeSourceFollowsLineBreakSetting() {
        val raw = "  Hello   world  \n\n  Second line "
        assertEquals("hello world\nsecond line", GameLineBreaks.normalizeSource(raw, true))
        assertEquals("hello world second line", GameLineBreaks.normalizeSource(raw, false))
    }
}
