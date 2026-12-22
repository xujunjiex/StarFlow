package com.moe.starflow.novel.parser

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HtmlTextExtractorTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun zip(name: String, vararg entries: Pair<String, String>): File {
        val f = File(tmp.root, name)
        ZipOutputStream(f.outputStream()).use { zos ->
            entries.forEach { (n, body) ->
                zos.putNextEntry(ZipEntry(n)); zos.write(body.toByteArray()); zos.closeEntry()
            }
        }
        return f
    }

    // ===== 标签 → 文本 =====

    @Test
    fun `段落标签转成空行分隔`() {
        assertEquals("第一段\n\n第二段", HtmlTextExtractor.extract("<p>第一段</p><p>第二段</p>"))
    }

    @Test
    fun `br 转单换行`() {
        assertEquals("上行\n下行", HtmlTextExtractor.extract("上行<br/>下行"))
    }

    @Test
    fun `带属性的 br 也转单换行`() {
        assertEquals("上行\n下行", HtmlTextExtractor.extract("""<p>上行<br class="calibre"/>下行</p>"""))
        assertEquals("甲\n乙", HtmlTextExtractor.extract("""<p>甲<br clear="all">乙</p>"""))
    }

    @Test
    fun `HTML 注释被剥离且不泄漏正文或图片`() {
        val withGt = HtmlTextExtractor.extractWithImages(
            """<p>前</p><!-- 注释 > 内容 --><p>后</p>""",
        )
        assertEquals("前\n\n后", withGt.text)
        assertTrue(withGt.imageSources.isEmpty())

        val withImg = HtmlTextExtractor.extractWithImages(
            """<p>前</p><!-- <img src="hidden.png"/> --><p>后</p><img src="real.png"/>""",
        )
        assertEquals("前\n\n后\n\n${HtmlTextExtractor.IMAGE_MARK}", withImg.text)
        assertEquals(listOf("real.png"), withImg.imageSources)
    }

    @Test
    fun `未闭合的 HTML 注释安全停止且不吞正文`() {
        val out = HtmlTextExtractor.extract("<p>前</p><!-- 未闭合 <p>正文</p>")
        assertTrue("实际: $out", out.contains("前"))
        assertTrue("实际: $out", out.contains("正文"))
    }

    @Test
    fun `CDATA 解包保留内部文本`() {
        assertEquals("正文内容", HtmlTextExtractor.extract("<p><![CDATA[正文内容]]></p>"))
        assertEquals("前文中间后续", HtmlTextExtractor.extract("<p>前文<![CDATA[中间]]>后续</p>"))
    }

    @Test
    fun `ruby 的 rt 与 rp 注音不会重复进正文`() {
        assertEquals(
            "漢字です",
            HtmlTextExtractor.extract("<p><ruby>漢字<rt>かんじ</rt></ruby>です</p>"),
        )
        assertEquals(
            "漢字",
            HtmlTextExtractor.extract("<ruby>漢字<rp>(</rp><rt>かんじ</rt><rp>)</rp></ruby>"),
        )
    }

    @Test
    fun `标题标签当段落处理`() {
        assertEquals("第一章\n\n正文", HtmlTextExtractor.extract("<h1>第一章</h1><p>正文</p>"))
    }

    @Test
    fun `script 与 style 被剔除`() {
        val html = "<style>p{color:red}</style><script>var a=1;</script><p>正文</p>"
        assertEquals("正文", HtmlTextExtractor.extract(html))
    }

    /**
     * `head` 整段要被剥掉。EPUB 每章 XHTML 的 head 都带 `<title>`，不剥的话**每章正文开头
     * 都多出一行书名/章名**，而那行还会被当正文送去翻译。
     */
    @Test
    fun `head 里的 title 不会漏进正文`() {
        val html = "<html><head><title>书名</title><meta charset=\"utf-8\"/></head><body><p>正文</p></body></html>"
        assertEquals("正文", HtmlTextExtractor.extract(html))
    }

    /** 畸形文档（head 没闭合）时宁可留着，也不能把整个正文吃掉。 */
    @Test
    fun `head 未闭合时不吞掉正文`() {
        val out = HtmlTextExtractor.extract("<html><head><title>书名</title><body><p>正文</p></body></html>")
        assertTrue("实际: $out", out.contains("正文"))
    }

    @Test
    fun `img 转成占位标记`() {
        val out = HtmlTextExtractor.extract("<p>前</p><img src=\"a.png\"/><p>后</p>")
        assertTrue("实际: $out", out.contains(HtmlTextExtractor.IMAGE_MARK))
        assertFalse(out.contains("<img"))
    }

    @Test
    fun `连续空行压缩为最多两个换行`() {
        val out = HtmlTextExtractor.extract("<p>一</p><br/><br/><br/><p>二</p>")
        assertFalse("实际: ${out.replace("\n", "\\n")}", out.contains("\n\n\n"))
    }

    // ===== 实体解码 =====

    @Test
    fun `常用命名实体被解码`() {
        assertEquals(
            "A & B \"引号\" 空格",
            HtmlTextExtractor.extract("<p>A &amp; B &quot;引号&quot; &nbsp;空格</p>"),
        )
    }

    @Test
    fun `数字实体被解码`() {
        assertEquals("'引号'…", HtmlTextExtractor.extract("<p>&#39;引号&#39;&hellip;</p>"))
        assertEquals("A", HtmlTextExtractor.extract("<p>&#x41;</p>"))
    }

    /**
     * 关键守卫：**不得二次解码**。
     *
     * 原文里的 `&amp;lt;` 想表达的是**字面量四个字符** `&lt;`；串行 `replace` 的写法会先还原
     * `&amp;` 得到 `&lt;`，再被 `&lt;` 规则吃掉变成 `<` —— 于是正文里的 HTML 示例文本
     * 凭空变成一个尖括号。单趟解码不会出这个问题。
     */
    @Test
    fun `实体不被二次解码`() {
        assertEquals("&lt;div&gt;", HtmlTextExtractor.extract("<p>&amp;lt;div&amp;gt;</p>"))
        assertEquals("&#39;", HtmlTextExtractor.extract("<p>&amp;#39;</p>"))
    }

    @Test
    fun `CDATA 内字面尖括号不被误当 HTML 标签剥离且与 Epub 抽取一致`() {
        val html = "<p><![CDATA[if (a < b && c > d)]]></p>"
        assertEquals("if (a < b && c > d)", HtmlTextExtractor.extract(html))
        assertEquals("if (a < b && c > d)", EpubFontSizeExtractor.extractChapter(html, emptyList()).text)
    }

    @Test
    fun `认不出的实体原样保留而不是吞掉`() {
        assertEquals("&foo; bar", HtmlTextExtractor.extract("<p>&foo; bar</p>"))
    }

    // ===== 元数据与边界 =====

    @Test
    fun `取 title`() {
        assertEquals("书名", HtmlTextExtractor.titleOf("<html><head><title>书名</title></head></html>"))
        assertNull(HtmlTextExtractor.titleOf("<p>没有标题</p>"))
    }

    @Test
    fun `空 HTML 返回空串`() {
        assertEquals("", HtmlTextExtractor.extract(""))
        assertEquals("", HtmlTextExtractor.extract("<html><body></body></html>"))
    }

    /** 电子书里未闭合的标签很常见，不该因此读不出正文。 */
    @Test
    fun `未闭合标签也能抽出正文`() {
        val out = HtmlTextExtractor.extract("<p>第一段<p>第二段<div>第三段")
        assertTrue(out.contains("第一段"))
        assertTrue(out.contains("第二段"))
        assertTrue(out.contains("第三段"))
        assertFalse(out.contains("<p"))
    }

    /**
     * 病态输入守卫：5 万个未闭合的 `<script` 标签。
     *
     * 旧实现是 `<(script|style)\b[^>]*>.*?</\1>` 与 `<[^>]+>` 两条正则，共同形状是「后面必须有
     * 一个 `>` 或 `</x>` 才收口」，而引擎不会为它预扫 —— 每个起始 `<` / `<script` 都要把后面
     * 整篇重扫一遍再回溯。实测 400KB 的这类输入在旧实现上要 **21 秒**（`<div ` / `<h1` 那种
     * 未闭合标签更糟），导入 / 翻页线程被钉死，用户看到的就是「卡住」。
     *
     * 两种形状都钉：`<script `（连 `>` 都没有，考验开标签扫描）与 `<script>`（有开无闭，
     * 考验闭合标签查找）。阈值 5 秒很宽松：线性扫描实测几十毫秒，而旧实现 21 秒起步。
     */
    @Test
    fun `未闭合 script 的畸形文档不会退化成二次扫描`() {
        listOf("<script ", "<script>").forEach { token ->
            val html = "<p>正文</p>" + token.repeat(50_000)
            val start = System.nanoTime()
            val out = HtmlTextExtractor.extract(html)
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue("「$token」x50k 应在 5s 内返回，实际 ${ms}ms", ms < 5_000)
            assertTrue("「$token」时正文不能被吃掉: $out", out.contains("正文"))
        }
    }

    // ===== EpubFontSizeExtractor =====

    @Test
    fun `Epub 抽取器与 Html 抽取器正文和图片列表完全一致`() {
        val cases = listOf(
            "<p>第一段</p><p>第二段</p>",
            "<html><head><title>书名</title></head><body><h1>章</h1><p>正文 &amp; 内容</p></body></html>",
            """<p>上行<br class="calibre"/>下行</p>""",
            "<p><ruby>漢字<rt>かんじ</rt></ruby>です</p>",
            "<p><![CDATA[CDATA 正文]]></p>",
            """<p>前</p><!-- 注释 > <img src="hidden.png"/> --><p>后</p><img src="real.png"/>""",
            "<p>前</p><!-- 未闭合 <p>正文</p>",
            """<p>文字<img src="a.png"/>文字</p>""",
            """<svg><image xlink:href="cover.jpg"/></svg>""",
            "<p>第一段<p>第二段<div>第三段",
            "<p>a < b 且 c > d</p>",
            "<p>&amp;lt;div&amp;gt;</p>",
            "<>",
            """<image-card src="x.png"></image-card>""",
        )
        for (html in cases) {
            val plain = HtmlTextExtractor.extractWithImages(html)
            val styled = EpubFontSizeExtractor.extractChapter(html, emptyList())
            assertEquals("正文不一致: $html", plain.text, styled.text)
            assertEquals("图片列表不一致: $html", plain.imageSources, styled.imageSources)
        }
    }

    @Test
    fun `Epub 抽取器复用预处理后 ruby 注音不重复且字号落在汉字上`() {
        val html =
            """<style>.styled { font-size: 2em; }</style>""" +
                """<html><body><span class="styled"><ruby>漢字<rt>かんじ</rt></ruby></span></body></html>"""
        val chapter = EpubFontSizeExtractor.extractChapter(html, emptyList())
        assertEquals("漢字", chapter.text)
        assertEquals(listOf(NovelFontSizeSpan(0, 2, 2f)), chapter.fontSizeSpans)
    }

    @Test
    fun `Epub 抽取器忽略注释里的图片且保留正文字号`() {
        val html =
            """<style>.styled { font-size: 1.5em; }</style>""" +
                """<span class="styled">正文<!-- <img src="hidden.png"/> --></span>""" +
                """<img src="real.png"/>"""
        val chapter = EpubFontSizeExtractor.extractChapter(html, emptyList())
        assertEquals("正文\n\n${HtmlTextExtractor.IMAGE_MARK}", chapter.text)
        assertEquals(listOf("real.png"), chapter.imageSources)
        assertEquals(listOf(NovelFontSizeSpan(0, 2, 1.5f)), chapter.fontSizeSpans)
    }

    @Test
    fun `Epub 抽取器解包 CDATA 并保留内联字号`() {
        val html = """<span style="font-size: 200%">前<![CDATA[正文]]>后</span>"""
        val chapter = EpubFontSizeExtractor.extractChapter(html, emptyList())
        assertEquals("前正文后", chapter.text)
        assertEquals(listOf(NovelFontSizeSpan(0, 4, 2f)), chapter.fontSizeSpans)
    }

    @Test
    fun `Epub 抽取器支持带属性 br 并保留分段字号`() {
        val html = """<span style="font-size: 2em">上行<br class="calibre"/>下行</span>"""
        val chapter = EpubFontSizeExtractor.extractChapter(html, emptyList())
        assertEquals("上行\n下行", chapter.text)
        assertEquals(
            listOf(
                NovelFontSizeSpan(0, 2, 2f),
                NovelFontSizeSpan(3, 5, 2f),
            ),
            chapter.fontSizeSpans,
        )
    }

    @Test
    fun `Epub 抽取器按最右选择器分桶并遵守特异性与组合符`() {
        val css = "body > .direct { font-size: 1.5em; } " +
            ".outer .deep { font-size: 2em; } " +
            ".x { font-size: 0.5em; } " +
            "#y { font-size: 2em; }"
        val html =
            "<style>$css</style>" +
                """<body class="outer">""" +
                """<span class="direct">甲</span>""" +
                """<span class="wrap"><span class="deep">乙</span></span>""" +
                """<span class="x">丙</span>""" +
                """<span id="y" class="x">丁</span>""" +
                "</body>"
        val chapter = EpubFontSizeExtractor.extractChapter(html, emptyList())
        assertEquals("甲乙丙丁", chapter.text)
        assertEquals(
            listOf(
                NovelFontSizeSpan(0, 1, 1.5f),
                NovelFontSizeSpan(1, 2, 2f),
                NovelFontSizeSpan(2, 3, 0.5f),
                NovelFontSizeSpan(3, 4, 2f),
            ),
            chapter.fontSizeSpans,
        )
    }

    @Test
    fun `Epub 抽取器处理 important 与多份样式表的层叠顺序`() {
        val html =
            "<style>span { font-size: 2em !important; }</style>" +
                """<span style="font-size: 1.5em">甲</span>""" +
                """<span style="font-size: 1.5em !important">乙</span>"""
        val chapter = EpubFontSizeExtractor.extractChapter(html, emptyList())
        assertEquals("甲乙", chapter.text)
        assertEquals(
            listOf(
                NovelFontSizeSpan(0, 1, 2f),
                NovelFontSizeSpan(1, 2, 1.5f),
            ),
            chapter.fontSizeSpans,
        )

        val laterWins = EpubFontSizeExtractor.extractChapter(
            "<span>丙</span>",
            listOf("span { font-size: 1.5em; }", "span { font-size: 2em; }"),
        )
        assertEquals(listOf(NovelFontSizeSpan(0, 1, 2f)), laterWins.fontSizeSpans)
    }

    @Test
    fun `Epub 抽取器复用缓存规则并发安全`() {
        val css = "span { font-size: 2em; }"
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..16).map {
                pool.submit(java.util.concurrent.Callable {
                    EpubFontSizeExtractor.extractChapter("<span>字</span>", listOf(css))
                })
            }
            tasks.forEach { task ->
                val chapter = task.get()
                assertEquals("字", chapter.text)
                assertEquals(listOf(NovelFontSizeSpan(0, 1, 2f)), chapter.fontSizeSpans)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // ===== HtmlParser =====

    @Test
    fun `单 html 整篇一章且标题取 title`() = runBlocking {
        val f = File(tmp.root, "a.html").apply {
            writeText("<html><head><title>书名</title></head><body><p>正文</p></body></html>")
        }
        val book = HtmlParser.parse(f)
        assertEquals("书名", book.title)
        assertEquals(1, book.chapters.size)
        assertEquals("书名", book.chapters[0].title)
        assertEquals("正文", HtmlParser.loadChapter(f, book.chapters[0].locator))
    }

    @Test
    fun `单 html 没有 title 时退回文件名`() = runBlocking {
        val f = File(tmp.root, "无标题.html").apply { writeText("<p>正文</p>") }
        assertEquals("无标题", HtmlParser.parse(f).title)
    }

    // ===== ZipHtmlParser =====

    /**
     * 自然序是硬要求：字典序会把 `ch10` 排到 `ch2` 前面，用户读到第 2 章直接跳第 10 章。
     */
    @Test
    fun `zip 小说包按自然序排章而不是字典序`() = runBlocking {
        val f = zip(
            "novel.zip",
            "ch1.html" to "<p>一</p>",
            "ch10.html" to "<p>十</p>",
            "ch2.html" to "<p>二</p>",
        )
        val titles = ZipHtmlParser.parse(f).chapters.map { it.title }
        assertEquals(listOf("ch1", "ch2", "ch10"), titles)
    }

    @Test
    fun `zip 里只有文本条目才算章 目录条目被忽略`() = runBlocking {
        val f = File(tmp.root, "n2.zip")
        ZipOutputStream(f.outputStream()).use { zos ->
            fun put(n: String, b: String) {
                zos.putNextEntry(ZipEntry(n)); zos.write(b.toByteArray()); zos.closeEntry()
            }
            put("text/", "")
            put("text/ch1.html", "<p>一</p>")
            put("text/ch2.xhtml", "<p>二</p>")
            put("cover.jpg", "notreallyanimage")
        }
        assertEquals(2, ZipHtmlParser.parse(f).chapters.size)
    }

    /** `.txt` 条目是纯文本，不能再走 HTML 提取（否则正文里的 `<` 会被当标签吃掉）。 */
    @Test
    fun `zip 里的 txt 条目按纯文本读`() = runBlocking {
        val f = zip("n3.zip", "1.txt" to "条件是 a < b 且 c > d")
        val book = ZipHtmlParser.parse(f)
        val text = ZipHtmlParser.loadChapter(f, book.chapters[0].locator)
        assertTrue("实际: $text", text.contains("a < b"))
    }

    @Test
    fun `zip 里 html 条目被转成纯文本`() = runBlocking {
        val f = zip("n4.zip", "ch1.html" to "<h1>第一章</h1><p>正文一</p>")
        val book = ZipHtmlParser.parse(f)
        val text = ZipHtmlParser.loadChapter(f, book.chapters[0].locator)
        assertEquals("第一章\n\n正文一", text)
    }

    @Test
    fun `尾部未闭合尖括号后的实体在两套抽取器结果一致`() {
        val html = "<p>条件 a < b &amp; c</p"
        val plain = HtmlTextExtractor.extract(html)
        val styled = EpubFontSizeExtractor.extractChapter(html, listOf("p:hover { font-size: 2em; }"))
        assertEquals(plain, styled.text)
        assertTrue(styled.text.contains("a < b & c"))
        assertTrue(styled.fontSizeSpans.isEmpty())
    }

    @Test
    fun `缺失条目返回空串而不是抛异常`() = runBlocking {
        val f = zip("n5.zip", "ch1.html" to "<p>一</p>")
        assertEquals("", ZipHtmlParser.loadChapter(f, "does/not/exist.html"))
    }
}
