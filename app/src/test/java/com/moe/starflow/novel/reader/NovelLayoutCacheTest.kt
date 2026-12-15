package com.moe.starflow.novel.reader

import com.moe.starflow.novel.translate.NovelParagraph
import com.moe.starflow.novel.translate.NovelParagraphType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 段级排版缓存的守卫（「译文每来一批就重排整章」的性能修复）。
 *
 * 这一块**必须**测：缓存命中错就会把**另一段的排版**画在这一段上 ——
 * 那是静默错位，不报错、只是"看着不对"，比不缓存难查得多。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NovelLayoutCacheTest {

    private val style = NovelTextStyle(40f, 1.2f, 10f, 20f)
    private val text = "他抬起头，看了看窗外的天色。"

    private fun Counter() = object { var builds = 0 }

    @Test
    fun `同样输入复用同一份排版`() {
        val cache = NovelLayoutCache()
        val c = Counter()

        val a = cache.metrics(0, text, style, 300) { c.builds++; NovelTextRenderer.build(text, style, 300) }
        val b = cache.metrics(0, text, style, 300) { c.builds++; NovelTextRenderer.build(text, style, 300) }

        assertSame("同一段同一份文本必须复用", a, b)
        assertEquals(1, c.builds)
    }

    /** 文本变了必须重排：复用旧排版等于把上一段的文字画到这一段上。 */
    @Test
    fun `文本变化后不复用`() {
        val cache = NovelLayoutCache()
        val c = Counter()

        val a = cache.metrics(0, text, style, 300) { c.builds++; NovelTextRenderer.build(text, style, 300) }
        val b = cache.metrics(0, "$text 多了一句", style, 300) {
            c.builds++; NovelTextRenderer.build("$text 多了一句", style, 300)
        }

        assertNotSame(a, b)
        assertEquals(2, c.builds)
    }

    /** 排版参数变了必须重排：改字号后复用旧排版就是「改了没反应」。 */
    @Test
    fun `排版参数变化后不复用`() {
        val cache = NovelLayoutCache()
        val bigger = style.copy(fontSizePx = 60f)
        val c = Counter()

        val a = cache.metrics(0, text, style, 300) { c.builds++; NovelTextRenderer.build(text, style, 300) }
        val b = cache.metrics(0, text, bigger, 300) { c.builds++; NovelTextRenderer.build(text, bigger, 300) }

        assertNotSame(a, b)
        assertEquals(2, c.builds)
    }

    /** 宽度变了必须重排（横竖屏 / 改页宽，换行位置整段都不同）。 */
    @Test
    fun `宽度变化后不复用`() {
        val cache = NovelLayoutCache()
        val c = Counter()

        val a = cache.metrics(0, text, style, 300) { c.builds++; NovelTextRenderer.build(text, style, 300) }
        val b = cache.metrics(0, text, style, 500) { c.builds++; NovelTextRenderer.build(text, style, 500) }

        assertNotSame(a, b)
        assertEquals(2, c.builds)
    }

    @Test
    fun `clear 之后必须重排`() {
        val cache = NovelLayoutCache()
        val c = Counter()

        cache.metrics(0, text, style, 300) { c.builds++; NovelTextRenderer.build(text, style, 300) }
        cache.clear()
        cache.metrics(0, text, style, 300) { c.builds++; NovelTextRenderer.build(text, style, 300) }

        assertEquals(2, c.builds)
    }

    /**
     * **分页真的把排版交给了缓存**。
     *
     * 上面几条只测缓存本身；这一条证明 `NovelPaginator.paginate` 确实把 `layoutCache` 用上了 ——
     * 不然缓存永远是空的，整章重排的性能修复等于没接线，而单测不会红。
     */
    @Test
    fun `paginate 会把整章的排版填进缓存`() {
        val cache = NovelLayoutCache()
        val paras = listOf(NovelParagraph(0, NovelParagraphType.TEXT, text))
        val width = 320

        NovelPaginator.paginate(paras, style, width, 640, null, cache)

        val c = Counter()
        // 命中缓存的调用不会执行 builder；执行了说明 paginate 没往里写
        cache.metrics(0, text, style, style.contentWidthPx(width)) {
            c.builds++
            NovelTextRenderer.build(text, style, style.contentWidthPx(width))
        }
        assertEquals("paginate 必须把每段的排版存进缓存，实际重建了 ${c.builds} 次", 0, c.builds)
    }

    @Test
    fun `字体改变后旧段排版不可复用`() {
        val cache = NovelLayoutCache()
        val original = cache.metrics(0, text, style, 300) { NovelTextRenderer.build(text, style, 300) }
        val serif = style.copy(fontKey = "serif-font", typeface = android.graphics.Typeface.SERIF)
        var builtSerif = false
        val changed = cache.metrics(0, text, serif, 300) {
            builtSerif = true
            NovelTextRenderer.build(text, serif, 300)
        }
        assertTrue("字体变化后必须重新测量", builtSerif)
        assertNotSame(original, changed)
        assertSame(changed, cache.metrics(0, text, serif, 300) { error("字体和文本均未变化时应命中缓存") })
    }

    /**
     * 容量必须超过 256：整章 1000 段只改 3 段重排时，只该重建那 3 段（>99% 命中率）。
     * 旧容量 256 会把前面的段全淘汰掉，重排时几乎整章重来。
     */
    @Test
    fun `超过 256 段时改 3 段只重建 3 段`() {
        val cache = NovelLayoutCache()
        var builds = 0
        val total = 1000

        fun measure(i: Int, body: String) = cache.metrics(i, body, style, 300) {
            builds++
            NovelTextRenderer.build(body, style, 300)
        }

        for (i in 0 until total) measure(i, "第${i}段正文")
        assertEquals(total, builds)

        builds = 0
        val changed = setOf(10, 500, 999)
        for (i in 0 until total) {
            measure(i, if (i in changed) "第${i}段正文-改" else "第${i}段正文")
        }
        assertEquals("1000 段改 3 段应只重建 3 段", 3, builds)
    }

    /** 锚点行号直接对 lineStarts 二分查找，边界/越界行为与 StaticLayout 一致。 */
    @Test
    fun `锚点行号二分查找覆盖行边界与越界`() {
        val metrics = LineMetrics(
            intArrayOf(0, 5, 12, 20),
            floatArrayOf(40f, 40f, 40f, 40f),
        )
        assertEquals(0, metrics.lineForOffset(-1))
        assertEquals(0, metrics.lineForOffset(0))
        assertEquals(0, metrics.lineForOffset(4))
        assertEquals(1, metrics.lineForOffset(5))
        assertEquals(1, metrics.lineForOffset(11))
        assertEquals(2, metrics.lineForOffset(12))
        assertEquals(2, metrics.lineForOffset(19))
        assertEquals(3, metrics.lineForOffset(20))
        assertEquals(3, metrics.lineForOffset(999))
    }

    @Test
    fun `行号二分查找与 StaticLayout getLineForOffset 等价`() {
        val layout = NovelTextRenderer.build(text, style, 300)
        val metrics = LineMetrics(
            IntArray(layout.lineCount) { layout.getLineStart(it) },
            FloatArray(layout.lineCount) { (layout.getLineBottom(it) - layout.getLineTop(it)).toFloat() },
        )
        for (off in -1..(text.length + 1)) {
            val expected = layout.getLineForOffset(off.coerceIn(0, text.length))
            assertEquals("offset=$off", expected, metrics.lineForOffset(off))
        }
    }
}
