package com.moe.starflow.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationOutputSanitizerTest {

    @Test
    fun clean_stripsOrphanClosingThinkTagAndLeadingWhitespace() {
        assertEquals(
            "[1] 阿斯特里克斯，你觉得我们来这儿是不是个错误？",
            TranslationOutputSanitizer.clean("</think>\n[1] 阿斯特里克斯，你觉得我们来这儿是不是个错误？"),
        )
        assertEquals(
            "[1] 译文",
            TranslationOutputSanitizer.clean("  < /THINK > \r\n\n[1] 译文  "),
        )
    }

    @Test
    fun clean_discardsServerPrefilledThinkingBeforeOrphanClosingTag() {
        val raw = "Let me carefully analyze this comic panel.\n[1] draft thought\n</think>\n[1] 真正译文"
        assertEquals("[1] 真正译文", TranslationOutputSanitizer.clean(raw))
    }

    @Test
    fun clean_stripsPairedAndMultipleThinkingBlocksAcrossTagVariants() {
        assertEquals(
            "[1] 你好",
            TranslationOutputSanitizer.clean("<think>内部推理 [1] 假译文</think>\n[1] 你好"),
        )
        assertEquals(
            "甲乙",
            TranslationOutputSanitizer.clean("<thinking>a</thinking>甲<THOUGHT>b</THOUGHT>乙"),
        )
        assertEquals(
            "最终答案",
            TranslationOutputSanitizer.clean("<reasoning>step 1</reasoning><redacted_thinking>secret</redacted_thinking>\n最终答案"),
        )
    }

    @Test
    fun clean_discardsUnclosedOpeningThinkBlockAndThinkingOnlyReplies() {
        assertEquals("", TranslationOutputSanitizer.clean("<think>still reasoning without closing"))
        assertEquals("前缀译文", TranslationOutputSanitizer.clean("前缀译文<think>truncated tail"))
        assertEquals("", TranslationOutputSanitizer.clean("only reasoning before close</think>"))
        assertEquals("", TranslationOutputSanitizer.clean("</think>"))
    }

    @Test
    fun clean_preservesNormalAngleBracketsAndHtml() {
        assertEquals("<i>斜体</i> 与 a < b > c", TranslationOutputSanitizer.clean("<i>斜体</i> 与 a < b > c"))
        assertEquals("<1>保留尖括号", TranslationOutputSanitizer.clean("<1>保留尖括号"))
    }

    @Test
    fun isReasoningPartType_identifiesReasoningBlocksOnly() {
        assertTrue(TranslationOutputSanitizer.isReasoningPartType("reasoning"))
        assertTrue(TranslationOutputSanitizer.isReasoningPartType("THINKING"))
        assertTrue(TranslationOutputSanitizer.isReasoningPartType(" thought "))
        assertTrue(TranslationOutputSanitizer.isReasoningPartType("redacted_thinking"))
        assertFalse(TranslationOutputSanitizer.isReasoningPartType("text"))
        assertFalse(TranslationOutputSanitizer.isReasoningPartType("output_text"))
        assertFalse(TranslationOutputSanitizer.isReasoningPartType(""))
        assertFalse(TranslationOutputSanitizer.isReasoningPartType(null))
    }

    @Test
    fun streamFilter_neverFlashesSplitOrphanClosingTag() {
        val filter = TranslationOutputSanitizer.createStreamFilter()
        val chunks = listOf("<", "/", "th", "ink", ">\n", "[1] 你", "好世界")
        val emissions = chunks.map { filter.feed(it) }
        for (partial in emissions) {
            assertFalse("流式中间态不能泄漏 </think> 或半截标签: '$partial'", partial.contains("<"))
            assertFalse("流式中间态不能泄漏 think: '$partial'", partial.contains("think", ignoreCase = true))
        }
        assertEquals("[1] 你好世界", filter.finish())
    }

    @Test
    fun streamFilter_suppressesSplitPairedThinkBlockAndStreamsRealTranslation() {
        val filter = TranslationOutputSanitizer.createStreamFilter()
        val chunks = listOf("<th", "ink>推理 [1] 假", "译文</th", "ink>\n[1] 真", "实译文")
        val emissions = chunks.map { filter.feed(it) }
        assertTrue("思考中不应输出任何内容: ${emissions.take(3)}", emissions.take(3).all { it.isEmpty() })
        assertEquals("[1] 真", emissions[3])
        assertEquals("[1] 真实译文", emissions[4])
        assertEquals("[1] 真实译文", filter.finish())
    }

    @Test
    fun streamFilter_resetsVisibleBufferWhenOrphanClosingTagArrivesAfterImplicitReasoning() {
        val filter = TranslationOutputSanitizer.createStreamFilter()
        filter.feed("Implicit reasoning text\n")
        val afterClose = filter.feed("</think>\n[1] 译文")
        assertEquals("[1] 译文", afterClose)
        assertEquals("[1] 译文", filter.finish())
    }

    @Test
    fun streamFilter_discardsUnclosedThinkOnFinish() {
        val filter = TranslationOutputSanitizer.createStreamFilter()
        filter.feed("<think>truncated reasoning")
        assertEquals("", filter.finish())
    }

    @Test
    fun streamFilter_streamsNormalTextImmediately() {
        val filter = TranslationOutputSanitizer.createStreamFilter()
        assertEquals("你好", filter.feed("你好"))
        assertEquals("你好世界", filter.feed("世界"))
        assertEquals("你好世界", filter.finish())
    }
}
