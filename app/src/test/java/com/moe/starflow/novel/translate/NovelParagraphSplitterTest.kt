package com.moe.starflow.novel.translate

import com.moe.starflow.novel.parser.NovelFontSizeSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NovelParagraphSplitterTest {

    @Test
    fun `双换行分段且段内单换行保留`() {
        val ps = NovelParagraphSplitter.split("第一段\n第一段第二行\n\n第二段")
        assertEquals(2, ps.size)
        assertEquals("第一段\n第一段第二行", ps[0].originalText)
        assertEquals("第二段", ps[1].originalText)
    }

    @Test
    fun `index 是数组下标且连续`() {
        val ps = NovelParagraphSplitter.split("段落一\n\n段落二\n\n段落三")
        assertEquals(listOf(0, 1, 2), ps.map { it.index })
    }

    @Test
    fun `连续空行被压缩且不占 index`() {
        val ps = NovelParagraphSplitter.split("一\n\n\n\n\n二")
        assertEquals(2, ps.size)
        assertEquals(listOf(0, 1), ps.map { it.index })
        assertEquals(listOf("一", "二"), ps.map { it.originalText })
    }

    @Test
    fun `CRLF 被归一`() {
        assertEquals(listOf("一", "二"), NovelParagraphSplitter.split("一\r\n\r\n二").map { it.originalText })
    }

    @Test
    fun `图片占位段被标为 IMAGE`() {
        val ps = NovelParagraphSplitter.split("正文一\n\n📷 [图片]\n\n正文二")
        assertEquals(NovelParagraphType.IMAGE, ps[1].type)
    }

    @Test
    fun `仅标点符号段落被标为 SKIP`() {
        val ps = NovelParagraphSplitter.split("正文一\n\n……\n\n正文二")
        assertEquals(NovelParagraphType.SKIP, ps[1].type)
    }

    @Test
    fun `段落分类按内容判据而不是长度`() {
        val samples = listOf(
            "うん。" to NovelParagraphType.TEXT,
            "「え？」" to NovelParagraphType.TEXT,
            "「はい」" to NovelParagraphType.TEXT,
            "No." to NovelParagraphType.TEXT,
            "あー" to NovelParagraphType.TEXT,
            "■" to NovelParagraphType.SKIP,
            "……。" to NovelParagraphType.SKIP,
            "***" to NovelParagraphType.SKIP,
            "---" to NovelParagraphType.SKIP,
            "！？" to NovelParagraphType.SKIP,
            "ーーー" to NovelParagraphType.SKIP,
            "……！！" to NovelParagraphType.SKIP,
        )
        val ps = NovelParagraphSplitter.split(samples.joinToString("\n\n") { it.first })
        assertEquals(samples.map { it.second }, ps.map { it.type })
        assertEquals(samples.map { it.first }, ps.map { it.originalText })
        assertEquals((0 until samples.size).toList(), ps.map { it.index })
    }

    /** SKIP / IMAGE 段**照样占 index** —— 它们的译文行也存在于库里，只是状态恒为 IDLE。 */
    @Test
    fun `跳过翻译的段也占 index 保证与译文表对齐`() {
        val ps = NovelParagraphSplitter.split("正文一\n\n……\n\n正文二")
        assertEquals(listOf(0, 1, 2), ps.map { it.index })
        assertEquals(NovelParagraphType.SKIP, ps[1].type)
    }

    @Test
    fun `全部是 TEXT 的文本切出全 TEXT`() {
        val ps = NovelParagraphSplitter.split("这是第一段正文\n\n这是第二段正文")
        assertTrue(ps.all { it.type == NovelParagraphType.TEXT })
    }

    @Test
    fun `空文本返回空列表`() {
        assertEquals(0, NovelParagraphSplitter.split("").size)
        assertEquals(0, NovelParagraphSplitter.split("   \n\n   ").size)
    }

    /**
     * 确定性：同一输入两次切分结果必须**完全一致**。
     * 任何依赖哈希迭代序或 locale 的实现都会在这里炸 —— 而译文错位后是看不出错的。
     */
    @Test
    fun `切分是确定性的`() {
        val text = (1..200).joinToString("\n\n") { "第$it 段的内容，长度不一。".repeat(it % 3 + 1) }
        val a = NovelParagraphSplitter.split(text)
        val b = NovelParagraphSplitter.split(text)
        assertEquals(a, b)
        for (i in a.indices) {
            assertEquals(a[i].index, b[i].index)
            assertEquals(a[i].originalText, b[i].originalText)
            assertEquals(a[i].type, b[i].type)
        }
    }

    /** 本次只改 TEXT/SKIP 分类判据，不改变段号映射，版本保持 3。 */
    @Test
    fun `切分版本号保持 3`() {
        assertEquals(3, NovelParagraphSplitter.SPLIT_VERSION)
    }

    @Test
    fun `段首段尾空白被裁掉`() {
        val ps = NovelParagraphSplitter.split("  正文一  \n\n\t正文二\t")
        assertEquals(listOf("正文一", "正文二"), ps.map { it.originalText })
    }

    @Test
    fun `行首行尾的空格被裁但段内保留`() {
        val ps = NovelParagraphSplitter.split("行一   \n行二   \n\n次段")
        assertEquals("行一\n行二", ps[0].originalText)
    }

    @Test
    fun `只有空白的段被整段丢掉`() {
        val ps = NovelParagraphSplitter.split("正文\n\n   \n\n正文二")
        assertEquals(2, ps.size)
        assertFalse(ps.any { it.originalText.isBlank() })
    }
    // ===== TXT 的「一行一段」归一化（用户报的「三国演义只有 2 段，原文明明很多段」）=====

    /**
     * 网文/公版 txt 是**一行一段、行间不留空行**，而 [NovelParagraphSplitter.split] 只认空行 ——
     * 不先过这一步，整章（几千字）会被当成**一个**段落：阅读器里是一堵墙、翻译按整章发一个请求
     * （远超模型上下文）、章行分母恒为 1。所以 `TxtParser` / `FolderNovelParser` 取章时要先归一化。
     *
     * ⚠️ 只对 txt 用：HTML/EPUB 的单换行是**段内**换行（`<br>`），归一化会把整段切碎。
     */
    @Test
    fun `一行一段的文本被提升成空行分段`() {
        val out = NovelParagraphSplitter.linesToParagraphs("第一段正文。\n第二段正文。\n第三段正文。")
        assertEquals(
            listOf("第一段正文。", "第二段正文。", "第三段正文。"),
            NovelParagraphSplitter.split(out).map { it.originalText },
        )
    }

    /** CRLF / 空行 / 行首行尾空白都要处理干净（Windows 下的 txt 很常见）。 */
    @Test
    fun `归一化处理 CRLF 空行与首尾空白`() {
        val out = NovelParagraphSplitter.linesToParagraphs("  甲  \r\n\r\n\t乙\t\r\n\n丙")
        assertEquals(listOf("甲", "乙", "丙"), NovelParagraphSplitter.split(out).map { it.originalText })
    }

    @Test
    fun `归一化空文本得到空串`() {
        assertEquals("", NovelParagraphSplitter.linesToParagraphs(""))
        assertEquals("", NovelParagraphSplitter.linesToParagraphs("   \n\n  "))
    }

    // ===== 字号范围与线性切分 =====

    @Test
    fun `normalizeWithSpans 与 normalize 文本逐字节等价`() {
        val samples = listOf(
            "第一段\n\n第二段",
            "  甲  \r\n\r\n\t乙\t\r\n\n丙",
            "行一   \n行二   \n\n次段",
            "a \t \n \n\n\n b  ",
            "\r\r\n\n",
            "\n \n",
            "   ",
            "",
            "正文\n\n📷 [图片]\n\n尾段",
            "  开头空格\n\n中间 两空格\n\n结尾空格   ",
        )
        val spans = listOf(
            NovelFontSizeSpan(0, 1, 1.5f),
            NovelFontSizeSpan(2, 4, 2f),
        )
        for (content in samples) {
            val expected = NovelParagraphSplitter.normalize(content)
            val actual = NovelParagraphSplitter.normalizeWithSpans(content, spans).text
            assertEquals("content=<$content>", expected, actual)
        }
    }

    @Test
    fun `字号范围裁剪到段落局部坐标`() {
        val content = "  第一段  \r\n\r\n第二段"
        val spans = listOf(
            NovelFontSizeSpan(2, 5, 1.5f),
            NovelFontSizeSpan(11, 14, 2f),
        )
        val paragraphs = NovelParagraphSplitter.split(content, spans)
        assertEquals(listOf("第一段", "第二段"), paragraphs.map { it.originalText })
        assertEquals(listOf(0, 1), paragraphs.map { it.index })
        assertEquals(listOf(NovelFontSizeSpan(0, 3, 1.5f)), paragraphs[0].fontSizeSpans)
        assertEquals(listOf(NovelFontSizeSpan(0, 3, 2f)), paragraphs[1].fontSizeSpans)
    }

    @Test
    fun `跨越段落的字号范围在两段各自裁剪`() {
        val content = "第一段\n\n第二段"
        val paragraphs = NovelParagraphSplitter.split(content, listOf(NovelFontSizeSpan(0, 8, 1.5f)))
        assertEquals(listOf("第一段", "第二段"), paragraphs.map { it.originalText })
        assertEquals(listOf(NovelFontSizeSpan(0, 3, 1.5f)), paragraphs[0].fontSizeSpans)
        assertEquals(listOf(NovelFontSizeSpan(0, 3, 1.5f)), paragraphs[1].fontSizeSpans)
    }

    /** 段落与字号范围都很大时，逐段全量扫描 spans 会退化成 O(P×S)；线性双指针必须很快完成。 */
    @Test(timeout = 2_000)
    fun `大量段落与字号范围在线性时间内切分`() {
        val count = 60_000
        val text = StringBuilder(count * 5)
        val spans = ArrayList<NovelFontSizeSpan>(count)
        for (i in 0 until count) {
            if (i > 0) text.append("\n\n")
            val start = text.length
            text.append("段").append(i % 10).append('文')
            spans.add(NovelFontSizeSpan(start, start + 1, 1.5f))
        }
        val paragraphs = NovelParagraphSplitter.split(text.toString(), spans)
        assertEquals(count, paragraphs.size)
        assertEquals(0, paragraphs.first().index)
        assertEquals(count - 1, paragraphs.last().index)
        assertEquals(listOf(NovelFontSizeSpan(0, 1, 1.5f)), paragraphs.first().fontSizeSpans)
        assertEquals(listOf(NovelFontSizeSpan(0, 1, 1.5f)), paragraphs.last().fontSizeSpans)
    }
}
