package com.moe.starflow.novel.reader

import com.moe.starflow.novel.translate.NovelParagraph
import com.moe.starflow.novel.translate.NovelParagraphType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「本章为空」与可见段的判据回归守卫。
 *
 * SKIP 只表示不参与翻译（纯标点/符号），不是不可显示：整章都是 `■`/`……` 时
 * 段落仍要全部可见、页表仍有内容，只有 `paragraphs` 本身为空才算空章。
 */
class ChapterContentTest {

    private fun content(paras: List<NovelParagraph>) = ChapterContent(
        chapterIndex = 0,
        title = "第一章",
        paragraphs = paras,
        displayTexts = emptyMap(),
        pages = emptyList(),
        translatableIndexes = emptySet(),
    )

    @Test
    fun `整章只有 SKIP 段也不算空`() {
        val only = listOf(NovelParagraph(0, NovelParagraphType.SKIP, "……"))
        assertFalse("SKIP 段仍要显示，整章只有它也不算空", content(only).isEmpty)
        assertEquals(listOf(0), content(only).visibleParas.map { it.index })
    }

    @Test
    fun `段表本身就空时判为空`() {
        assertTrue(content(emptyList()).isEmpty)
    }

    @Test
    fun `有可显示段时不算空`() {
        val paras = listOf(NovelParagraph(0, NovelParagraphType.TEXT, "正文"))
        assertFalse(content(paras).isEmpty)
    }

    /** 图片段也**算**可显示（要画「📷 [图片]」），不能因为不可翻译就被判成空。 */
    @Test
    fun `只有图片段时不算空`() {
        val paras = listOf(NovelParagraph(0, NovelParagraphType.IMAGE, "📷 [图片]"))
        assertFalse(content(paras).isEmpty)
    }

    /** `visibleParas` 是派生属性：手写的夹具不传它也不能是空表（否则滚动列表会全空）。 */
    @Test
    fun `可见段由段表派生而不是另外传进来`() {
        val paras = listOf(
            NovelParagraph(0, NovelParagraphType.TEXT, "正文"),
            NovelParagraph(1, NovelParagraphType.SKIP, "……"),
            NovelParagraph(2, NovelParagraphType.TEXT, "再一段"),
        )
        assertEquals(listOf(0, 1, 2), content(paras).visibleParas.map { it.index })
    }
}
