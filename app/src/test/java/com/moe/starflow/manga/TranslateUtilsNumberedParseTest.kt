package com.moe.starflow.manga

import android.graphics.Rect
import com.moe.starflow.manga.config.MangaPageRequestMode
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment

/**
 * 编号译文解析里的省略号归一化。
 *
 * 真实反馈的原始形态：模型把**一条**译文写成三行
 * ```
 * [1] .
 * .
 * .
 * [2] ...
 * ```
 * 而 `NUMBERED_TRANSLATION_REGEX` 的 `([\s\S]*?)` 是**跨行**捕获 → 第一条译文变成 `".\n.\n."`。
 * 横排渲染就是三行各一个点；竖排里 `\n` 还各占一个字符格，更难看，并且白占 overlay 空间
 * 把字号压小（用户原话：「非常难看」「破坏字体大小平衡」）。
 *
 * 契约：解析阶段就把「两侧都是点」的换行接回去；正文换行保持不动。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranslateUtilsNumberedParseTest {

    @Test
    fun singleRegion_keepsMultilineBodyAndRepeatedParagraphNumbers() {
        assertEquals(listOf("第一段\n第二段\n[1] 第三段\n[2] 第四段"),
            TranslateUtils.parseNumberedTranslations("[1] 第一段\n第二段\n[1] 第三段\n[2] 第四段", 1))
        assertEquals(listOf("第一段\n第二段"), TranslateUtils.parseNumberedTranslations("第一段\n第二段", 1))
        assertEquals(listOf(1 to "第一段\n[1] 第二段"),
            TranslateUtils.parseNumberedTranslationsPartial("[1] 第一段\n[1] 第二段", 1))
    }

    @Test
    fun completeButReorderedNumbers_areMappedById() {
        assertEquals(listOf("甲", "乙"), TranslateUtils.parseNumberedTranslations("[2] 乙\n[1] 甲", 2))
    }

    @Test
    fun ambiguousBatch_retriesRegionsWithoutLosingParagraphsOrChangingRectangles() = runBlocking {
        val translator = CustomNumberedTranslator()
        val input = listOf(
            BubbleRegion(Rect(0, 0, 100, 300), listOf("source-A"), 16f),
            BubbleRegion(Rect(150, 0, 250, 300), listOf("source-B"), 16f))
        val partials = mutableListOf<List<TranslatedBubble>>()
        val result = TranslateUtils.translateBubbles(translator, input, "en", "zh",
            CustomPreference.getInstance(RuntimeEnvironment.getApplication()),
            onPartialBubbles = { partials.add(it) },
            requestMode = MangaPageRequestMode.WHOLE_PAGE)
        assertEquals(listOf("[1] source-A\n[2] source-B", "[1] source-A", "[1] source-B"), translator.requests)
        assertEquals(input.map { it.rect }, result.map { it.rect })
        assertEquals(listOf("source-A", "source-B"), result.map { it.originalText })
        assertEquals(listOf("A第一段\n[1] A第二段", "B第一段\n[1] B第二段"), result.map { it.translatedText })
        assertTrue(partials.any { it.size == 2 && it[1].translatedText.contains("B第二段") })
    }

    @Test
    fun cancelledAmbiguousBatch_doesNotIssueRecoveryRequests() = runBlocking {
        var cancelled = false
        val translator = CustomNumberedTranslator { cancelled = true }
        try {
            TranslateUtils.translateBubbles(translator, listOf(
                BubbleRegion(Rect(0, 0, 100, 300), listOf("source-A"), 16f),
                BubbleRegion(Rect(150, 0, 250, 300), listOf("source-B"), 16f)), "en", "zh",
                CustomPreference.getInstance(RuntimeEnvironment.getApplication()),
                isCancelled = { cancelled },
                requestMode = MangaPageRequestMode.WHOLE_PAGE)
            org.junit.Assert.fail("Expected cancellation before retry")
        } catch (_: TranslationCancelledException) {
            assertEquals(1, translator.requests.size)
        }
    }

    private class CustomNumberedTranslator(val onBatch: () -> Unit = {}) : TranslationTextAPI {
        override val supportsNumberedBatch: Boolean get() = true
        val requests = mutableListOf<String>()
        override fun getTranslation(text: String, sourceLanguage: String, targetLanguage: String,
            callback: (TranslationResult) -> Unit) {
            requests.add(text)
            val output = if (text.contains("[2]")) {
                onBatch()
                "[1] wrong-A\n[1] wrong-B"
            } else {
                val name = if (text.contains("source-A")) "A" else "B"
                "[1] ${name}第一段\n[1] ${name}第二段"
            }
            callback(TranslationResult.Success(output))
        }
        override fun cancelTranslation() = Unit
        override fun release() = Unit
    }

    @Test
    fun numberedParse_joinsEllipsisSplitAcrossLines() {
        val text = "[1] .\n.\n.\n[2] 你好"
        assertEquals(listOf("...", "你好"), TranslateUtils.parseNumberedTranslations(text, 2))
    }

    @Test
    fun numberedParse_joinsSixDots() {
        val text = "[1] ...\n...\n[2] 你好"
        assertEquals(listOf("......", "你好"), TranslateUtils.parseNumberedTranslations(text, 2))
    }

    /** 正文内部的换行是正常排版，必须原样保留（只处理点与点之间的换行）。 */
    @Test
    fun numberedParse_keepsNormalMultilineText() {
        val text = "[1] 第一句\n第二句\n[2] x"
        assertEquals(listOf("第一句\n第二句", "x"), TranslateUtils.parseNumberedTranslations(text, 2))
    }

    @Test
    fun partialParse_alsoJoinsEllipsis() {
        val text = "[1] .\n.\n.\n[2] 你好\n[3] 未完"
        assertEquals(
            listOf(1 to "...", 2 to "你好"),
            TranslateUtils.parseNumberedTranslationsPartial(text)
        )
    }

    // ===== 2026-09-25 用户日志实证：prefill 吃掉 [1] + 正文里有裸数字行 = 整批前移 + 末尾空 =====
    //
    // 火山(standard)/DeepSeek(prefix) 的续写 prefill `"[1] "` 被服务端吞掉，content 里只有
    // `[2]..[N]`；恰好 OCR 把页脚页码当文字行识别成第 1 个气泡，模型原样返回 `330`。
    // 旧实现走「按行拆」降级，清洗正则 `^\[?\d+]?[.、\s]*` 把 `330` 整行吃掉 → 少一条 →
    // 补齐空串 → 每个气泡拿到**下一个**气泡的译文，末条是空串（用户看到的"漏翻"）。

    /** 火山 page=371 第一批的真实 Response（4 条，首行是页码 330）。 */
    @Test
    fun numberedParse_prefillOffset_doesNotDropNumericFirstLine() {
        val text = "330\n[2] 一片寂静……\n[3] 啥！？别这样我……这好奇怪……\n[4] 不行——我忍不住了，能重新做回自己真的太开心了！"
        assertEquals(
            listOf("330", "一片寂静……", "啥！？别这样我……这好奇怪……", "不行——我忍不住了，能重新做回自己真的太开心了！"),
            TranslateUtils.parseNumberedTranslations(text, 4)
        )
    }

    /** 火山 page=372 第一批的真实 Response（首行是页码 331）。 */
    @Test
    fun numberedParse_prefillOffset_page372() {
        val text = "331\n[2] 呼 呼 呼 呼 呼！\n[3] 没事的，大家都知道步骤。\n[4] 不，不，不，重点不是这个！！"
        assertEquals(
            listOf("331", "呼 呼 呼 呼 呼！", "没事的，大家都知道步骤。", "不，不，不，重点不是这个！！"),
            TranslateUtils.parseNumberedTranslations(text, 4)
        )
    }

    /** 裸数字行在任何位置都不能被当成编号标记吃掉。 */
    @Test
    fun numberedParse_bareNumberLineIsNeverSwallowed() {
        // 无任何编号标记 → 走按行拆降级
        assertEquals(
            listOf("330", "一片寂静……"),
            TranslateUtils.parseNumberedTranslations("330\n一片寂静……", 2)
        )
        // 带编号标记时，正文里的数字（含 "330 号" 这种）也不能被削掉
        assertEquals(
            listOf("330 号", "乙"),
            TranslateUtils.parseNumberedTranslations("330 号\n[2] 乙", 2)
        )
    }

    /** 模型跳号时**留空对位**，不允许整批前移（空条目由调用方回退原文）。 */
    @Test
    fun numberedParse_skippedNumber_keepsAlignment() {
        val text = "330\n[2] 甲\n[4] 丁"
        assertEquals(
            listOf("330", "甲", "", "丁"),
            TranslateUtils.parseNumberedTranslations(text, 4)
        )
    }

    /** 没有 prefill 偏移（模型自报 [1]）时行为不变。 */
    @Test
    fun numberedParse_fullNumbering_unchanged() {
        assertEquals(
            listOf("甲", "乙", "丙"),
            TranslateUtils.parseNumberedTranslations("[1] 甲\n[2] 乙\n[3] 丙", 3)
        )
    }

    /**
     * 回归测试：模型在批量响应里合并碎片行导致前段顺移、末尾留下空编号（如 `[3] ` 或 `[9]\n[10]\n[11]`），
     * 即使编号 1..N 全数出现，也必须判定为歧义并触发逐区域重试，禁止把错位译文或原文英文写入气泡。
     */
    @Test
    fun blankNumberedEntryInBatch_triggersPerRegionRetry() = runBlocking {
        val requests = mutableListOf<String>()
        class CustomBlankTranslator : TranslationTextAPI {
            override val supportsNumberedBatch: Boolean get() = true
            override fun getTranslation(
                text: String,
                sourceLanguage: String,
                targetLanguage: String,
                callback: (TranslationResult) -> Unit
            ) {
                requests.add(text)
                val out = when {
                    text.contains("[3]") -> "[1] 合并一二\n[2] 错位三\n[3] "
                    text.contains("FIRST") -> "[1] 第一句"
                    text.contains("SECOND") -> "[1] 第二句"
                    else -> "[1] 第三句"
                }
                callback(TranslationResult.Success(out))
            }
            override fun cancelTranslation() = Unit
            override fun release() = Unit
        }
        val translator = CustomBlankTranslator()
        val input = listOf(
            BubbleRegion(Rect(0, 0, 100, 40), listOf("FIRST"), 16f),
            BubbleRegion(Rect(0, 50, 100, 90), listOf("SECOND"), 16f),
            BubbleRegion(Rect(0, 100, 100, 140), listOf("THIRD"), 16f)
        )
        val result = TranslateUtils.translateBubbles(
            translator, input, "en", "zh",
            CustomPreference.getInstance(RuntimeEnvironment.getApplication())
        )
        assertEquals(4, requests.size)
        assertEquals(listOf("第一句", "第二句", "第三句"), result.map { it.translatedText })
    }

    @Test
    fun stripLeadingNumberPrefix_cleansRepeatedAndFullWidthWhilePreservingOriginalMarkers() {
        assertEquals("第二天，伊万……", TranslateUtils.stripLeadingNumberPrefix("[1] 第二天，伊万……", 1))
        assertEquals("第二天，伊万……", TranslateUtils.stripLeadingNumberPrefix("[1] [1] 第二天，伊万……", 1))
        assertEquals("第二天，伊万……", TranslateUtils.stripLeadingNumberPrefix("【1】第二天，伊万……", 1))
        assertEquals("第二天，伊万……", TranslateUtils.stripLeadingNumberPrefix("［1］ 第二天，伊万……", 1))
        assertEquals(
            "[1] 第1章",
            TranslateUtils.stripLeadingNumberPrefix("[1] 第1章", expectedNumber = 1, originalText = "[1] Chapter 1"),
        )
        assertEquals("330", TranslateUtils.stripLeadingNumberPrefix("330", 1))
    }

    @Test
    fun parseJsonTranslations_stripsLeakedIndexPrefixes() {
        val json = """{"translations":["[1] 第二天，伊万……","【2】你好","[3] 第三章"]}"""
        assertEquals(
            listOf("第二天，伊万……", "你好", "[3] 第三章"),
            TranslateUtils.parseJsonTranslations(json, 3, listOf("The next day, Ivan...", "Hello", "[3] Chapter 3")),
        )
    }

    /**
     * 复现用户截图现场：自定义 API 返回孤立 `</think>\n[1] ... [2] ... [3] ...`。
     * 必须在单次批量请求内完成解析（不得误判编号歧义触发 3 次逐气泡重发），且最终译文不含 `</think>` 和 `[1]`。
     */
    @Test
    fun orphanClosingThinkTagInBatch_doesNotTriggerAmbiguousRetryOrLeakPrefix() = runBlocking {
        val requests = mutableListOf<String>()
        val translator = object : TranslationTextAPI {
            override val supportsNumberedBatch: Boolean get() = true
            override fun getTranslation(
                text: String,
                sourceLanguage: String,
                targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) {
                requests.add(text)
                callback(TranslationResult.Success("</think>\n[1] 译文甲\n[2] 译文乙\n[3] 译文丙"))
            }
            override fun cancelTranslation() = Unit
            override fun release() = Unit
        }
        val input = listOf(
            BubbleRegion(Rect(0, 0, 100, 40), listOf("A"), 16f),
            BubbleRegion(Rect(0, 50, 100, 90), listOf("B"), 16f),
            BubbleRegion(Rect(0, 100, 100, 140), listOf("C"), 16f),
        )
        val result = TranslateUtils.translateBubbles(
            translator, input, "en", "zh",
            CustomPreference.getInstance(RuntimeEnvironment.getApplication()),
            requestMode = MangaPageRequestMode.WHOLE_PAGE,
        )
        assertEquals("带 </think> 的完整批量回复不得误判歧义重发", 1, requests.size)
        assertEquals(listOf("译文甲", "译文乙", "译文丙"), result.map { it.translatedText })
    }

    @Test
    fun thinkingTagBeforeJsonOrSingleBubbleOrPartial_isCleanedBeforeParsing() = runBlocking {
        assertEquals(
            listOf("甲", "乙"),
            TranslateUtils.parseJsonTranslations("</think>\n{\"translations\":[\"甲\",\"乙\"]}", 2),
        )
        assertEquals(
            listOf(1 to "甲"),
            TranslateUtils.parseNumberedTranslationsPartial("</think>\n[1] 甲\n[2] 未完", 2),
        )
        val singleTranslator = object : TranslationTextAPI {
            override val supportsNumberedBatch: Boolean get() = true
            override fun getTranslation(
                text: String,
                sourceLanguage: String,
                targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) {
                callback(TranslationResult.Success("</think>\n[1] 单气泡译文"))
            }
            override fun cancelTranslation() = Unit
            override fun release() = Unit
        }
        val singleResult = TranslateUtils.translateBubbles(
            singleTranslator,
            listOf(BubbleRegion(Rect(0, 0, 100, 40), listOf("Hello"), 16f)),
            "en", "zh",
            CustomPreference.getInstance(RuntimeEnvironment.getApplication()),
            requestMode = MangaPageRequestMode.PER_BUBBLE,
        )
        assertEquals(listOf("单气泡译文"), singleResult.map { it.translatedText })
    }

    @Test
    fun singleBubbleSequential_stripsLeakedHalfFullAndJsonPrefixes() = runBlocking {
        val replies = ArrayDeque(
            listOf(
                "[1] [1] 第二天，伊万……",
                "【1】第二天，伊万……",
                """{"translations":["[1] 第二天，伊万……"]}""",
            )
        )
        val translator = object : TranslationTextAPI {
            override val supportsNumberedBatch: Boolean get() = true
            override fun getTranslation(
                text: String,
                sourceLanguage: String,
                targetLanguage: String,
                callback: (TranslationResult) -> Unit,
            ) {
                callback(TranslationResult.Success(replies.removeFirst()))
            }
            override fun cancelTranslation() = Unit
            override fun release() = Unit
        }
        val prefs = CustomPreference.getInstance(RuntimeEnvironment.getApplication())
        val single = listOf(BubbleRegion(Rect(0, 0, 200, 60), listOf("The next day, Ivan..."), 18f))

        repeat(3) {
            val out = TranslateUtils.translateBubbles(translator, single, "en", "zh", prefs)
            assertEquals("第 ${it + 1} 次单气泡回复不应泄漏 [1] 前缀", listOf("第二天，伊万……"), out.map { b -> b.translatedText })
        }
    }
}
