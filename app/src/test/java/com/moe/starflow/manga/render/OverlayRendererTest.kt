package com.moe.starflow.manga.render

import com.moe.starflow.manga.types.*
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * OverlayRenderer 渲染回归测试。
 * 重点：非自动大字号时扩展 drawRect 不得侵入相邻气泡区域（intrudesOtherBubble），
 * 否则白色背景块会相互覆盖，气泡间露出原图的间隙被吃掉。
 */
@RunWith(RobolectricTestRunner::class)
class OverlayRendererTest {

    private fun solidBitmap(w: Int, h: Int, color: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.eraseColor(color) }

    /** 与字号等宽的假字体，用于面积预检；不依赖 Robolectric 的字体度量。 */
    private class WidthMeasurer : TextMeasurer {
        override var fontSize: Float = 16f
        override fun measure(text: String): Float = text.length * fontSize
        override fun breakText(text: String, maxWidth: Float): Int =
            (maxWidth / fontSize).toInt().coerceAtLeast(1).coerceAtMost(text.length)
        override fun glyphWidth(): Float = fontSize
        override fun glyphHeight(): Float = fontSize
    }

    @Test
    fun largeFontNonAuto_adjacentNonIntersectingBubbles_keepGapWithoutOverlapping() {
        // 原图绿色背景，两个水平相邻但源框不相交的气泡（间隙 x∈(80,90)），固定大字号 + VERTICAL_LR。
        // 源框不相交不会触发 mergeAllowed 合并；接入固定字号防重叠后，两个白块在间隙处留出安全缝隙、不再互相压盖。
        val green = Color.rgb(0, 255, 0)
        val bitmap = solidBitmap(200, 100, green)

        val bubbleA = TranslatedBubble(
            rect = Rect(10, 20, 80, 80),
            originalText = "あああああ",
            translatedText = "いいいいい",
            backgroundColor = Color.WHITE,
            fontSize = 40f,
            direction = TextDirection.VERTICAL_LR
        )
        val bubbleB = TranslatedBubble(
            rect = Rect(90, 20, 160, 80),
            originalText = "ううううう",
            translatedText = "えええええ",
            backgroundColor = Color.WHITE,
            fontSize = 40f,
            direction = TextDirection.VERTICAL_LR
        )

        val out = OverlayRenderer.renderOverlay(
            original = bitmap,
            regions = listOf(bubbleA, bubbleB),
            fontSize = 40f,
            autoFit = false,
            textColor = Color.BLACK,
            bgColor = Color.WHITE
        )

        assertNotEquals("左侧气泡仍正常绘制", green, out.getPixel(45, 50))
        assertNotEquals("右侧气泡仍正常绘制", green, out.getPixel(125, 50))
        // 两泡间隙中至少保留连续绿色安全缝隙，不互相压盖
        val greenInGap = (80..90).count { x -> out.getPixel(x, 50) == green }
        assertTrue("两个独立源框在固定大字号下必须保留安全间隙: greenInGap=$greenInGap", greenInGap >= 3)
        bitmap.recycle()
        out.recycle()
    }

    @Test
    fun autoFit_intersectingSourceBubbles_mergeIntoSourceUnion() {
        // 两个源框本身相交的同方向气泡，在 mergeOverlap = true 时合并为一个白块（严格等于源框并集）。
        val green = Color.rgb(0, 255, 0)
        val bitmap = solidBitmap(200, 100, green)

        val bubbleA = TranslatedBubble(
            rect = Rect(10, 20, 95, 80),
            originalText = "ああああああ",
            translatedText = "いいいいいいいい",
            backgroundColor = Color.WHITE,
            fontSize = 24f,
            direction = TextDirection.VERTICAL_LR
        )
        val bubbleB = TranslatedBubble(
            rect = Rect(85, 20, 160, 80),
            originalText = "うううううう",
            translatedText = "ええええええええ",
            backgroundColor = Color.WHITE,
            fontSize = 24f,
            direction = TextDirection.VERTICAL_LR
        )

        val out = OverlayRenderer.renderOverlay(
            original = bitmap,
            regions = listOf(bubbleA, bubbleB),
            fontSize = 24f,
            autoFit = true,
            textColor = Color.BLACK,
            bgColor = Color.WHITE,
            mergeOverlap = true,
        )

        assertNotEquals("并集区域内应绘制合并白块", green, out.getPixel(90, 50))
        assertEquals("并集外左侧保持原图", green, out.getPixel(5, 50))
        assertEquals("并集外右侧保持原图", green, out.getPixel(165, 50))
        bitmap.recycle()
        out.recycle()
    }

    /**
     * ⚠️ 用户要求：译文替换表必须**在渲染时**套用（overlay 是后期渲染到原图上的），
     * 所以「加一条规则」不该逼用户重新翻译 —— 重新渲染当前页就行。
     *
     * 用「把整条译文替换成空串」做判据：命中后该气泡没有文字可画，白块也不会画 →
     * 输出应与输入**逐像素一致**。规则若没进渲染层，这里会画出一块白色（旧实现就是如此）。
     */
    @Test
    fun replacementRules_areAppliedAtRenderTime() {
        val green = Color.rgb(0, 255, 0)
        val bitmap = solidBitmap(200, 100, green)
        val bubble = TranslatedBubble(
            rect = Rect(10, 20, 180, 80),
            originalText = "……",
            translatedText = "...",
            backgroundColor = Color.WHITE,
            fontSize = 30f,
            direction = TextDirection.HORIZONTAL
        )

        val plain = OverlayRenderer.renderOverlay(
            original = bitmap, regions = listOf(bubble),
            fontSize = 30f, autoFit = false, bgColor = Color.WHITE
        )
        assertNotEquals("无规则时应画白块", green, plain.getPixel(95, 50))

        val ruled = OverlayRenderer.renderOverlay(
            original = bitmap, regions = listOf(bubble),
            fontSize = 30f, autoFit = false, bgColor = Color.WHITE,
            replacementRules = listOf(
                com.moe.starflow.manga.config.ReplacementRule("...", "")
            )
        )
        assertEquals("规则命中（译文变空）后不该再画任何东西", green, ruled.getPixel(95, 50))
        assertEquals("整图应与输入一致", green, ruled.getPixel(20, 30))

        bitmap.recycle()
        plain.recycle()
        ruled.recycle()
    }

    /** 替换表**只**作用于译文：三态切到「原文」时不能把用户规则套在识别原文上。 */
    @Test
    fun replacementRules_doNotTouchOriginalTextMode() {
        val green = Color.rgb(0, 255, 0)
        val bitmap = solidBitmap(200, 100, green)
        val bubble = TranslatedBubble(
            rect = Rect(10, 20, 180, 80),
            originalText = "...",
            translatedText = "...",
            backgroundColor = Color.WHITE,
            fontSize = 30f,
            direction = TextDirection.HORIZONTAL
        )

        // 原文模式 + 规则「...→空」：若规则误作用到原文，这里就什么都不画了
        val out = OverlayRenderer.renderOverlay(
            original = bitmap, regions = listOf(bubble),
            fontSize = 30f, autoFit = false, bgColor = Color.WHITE,
            useOriginalText = true,
            replacementRules = listOf(com.moe.starflow.manga.config.ReplacementRule("...", ""))
        )

        assertNotEquals(
            "原文模式必须原样画出识别到的原文（规则只作用于译文）",
            green, out.getPixel(95, 50)
        )
        bitmap.recycle()
        out.recycle()
    }

    /**
     * ⚠️ 用户要求：**非自动模式也要应用用户填的字间距/行间距**（不只是自动模式）。
     *
     * 用较小字号让白块必然收缩在气泡内，然后断言「设了字距的白块更宽」——
     * 若间距被忽略，两次结果会一模一样（旧实现正是如此）。
     */
    @Test
    fun nonAuto_spacingSettingsAffectDrawRect() {
        val green = Color.rgb(0, 255, 0)
        fun render(tracking: Float): Bitmap {
            val bmp = solidBitmap(200, 200, green)
            val bubble = TranslatedBubble(
                rect = Rect(20, 20, 180, 180),
                originalText = "ああ",
                translatedText = "いいい",   // 3 字，留出字距空间
                backgroundColor = Color.WHITE,
                fontSize = 20f,             // 小字号 → 白块收缩在气泡内
                direction = TextDirection.HORIZONTAL
            )
            val out = OverlayRenderer.renderOverlay(
                original = bmp, regions = listOf(bubble),
                fontSize = 20f, autoFit = false,
                textColor = Color.BLACK, bgColor = Color.WHITE,
                trackingRatio = tracking, density = 1f
            )
            bmp.recycle()
            return out
        }

        val noSpacing = render(0f)
        val withSpacing = render(1f)

        // 沿白块中线量白色像素宽度（白底 + 黑字；只数纯白像素避免被字形干扰）
        fun whiteRun(b: Bitmap): Int {
            val y = b.height / 2
            var count = 0
            for (x in 0 until b.width) if (b.getPixel(x, y) == Color.WHITE) count++
            return count
        }
        val w0 = whiteRun(noSpacing)
        val w1 = whiteRun(withSpacing)
        assertTrue("设了字距的白块应更宽（$w0 → $w1），否则说明间距没生效", w1 > w0)

        noSpacing.recycle()
        withSpacing.recycle()
    }

    /**
     * ⚠️ 用户要求（2026-11）：「横排对齐」是**段落内行对齐**，不是白块在选区里的锚点。
     * 短文本的白块必须**始终居中**在气泡内 —— 旧实现按左/右对齐把白块推到气泡一侧，
     * 另一侧空出一大片（RT-DETR 选「横排渲染」时最明显：选区是宽矩形气泡框，文字远窄于框）。
     *
     * 判据用**白块位置**（Robolectric 能栅格化矩形、画不出字形）：
     * 沿气泡中线取白色像素区间，三种对齐的白块中心都必须落在气泡中心。
     */
    @Test
    fun nonAuto_align_noLongerMovesWhiteBlock() {
        val green = Color.rgb(0, 255, 0)

        fun blockCenterX(align: TextAlign): Float {
            val bmp = solidBitmap(200, 100, green)
            val bubble = TranslatedBubble(
                rect = Rect(20, 20, 180, 80),          // 宽气泡（RT 横排渲染的典型选区）
                originalText = "",
                translatedText = "译文",          // 短文本 → 白块必然装得进气泡
                backgroundColor = Color.WHITE,
                fontSize = 12f,                  // 非自动模式：字号由用户定 → 白块收缩
                direction = TextDirection.HORIZONTAL,   // RT 选「横排渲染」时就是这个方向
            )
            val out = OverlayRenderer.renderOverlay(
                original = bmp, regions = listOf(bubble),
                fontSize = 12f, autoFit = false,
                textColor = Color.BLACK, bgColor = Color.WHITE,
                align = align, density = 1f
            )
            val y = 50
            var first = -1
            var last = -1
            for (x in 0 until out.width) {
                if (out.getPixel(x, y) == Color.WHITE) {
                    if (first < 0) first = x
                    last = x
                }
            }
            bmp.recycle()
            out.recycle()
            if (first < 0) return -1f
            return (first + last) / 2f
        }

        val bubbleCenterX = 100f
        for (align in TextAlign.entries) {
            val center = blockCenterX(align)
            assertTrue("三种对齐都应画出白块（$align=$center）", center > 0f)
            assertTrue(
                "白块应居中、不随对齐左右移动（$align=$center，气泡中心=$bubbleCenterX）",
                kotlin.math.abs(center - bubbleCenterX) <= 2f
            )
        }
    }

    /**
     * ⚠️ 用户要求：**「竖排方向 / RT 渲染方向」在自动字号关闭时也必须生效**。
     *
     * 判据用白块尺寸（Robolectric 能画矩形、画不出字形）：
     * 同一段文字，**竖排白块必须显著高于横排白块** —— 竖排把字往一列里堆（越长越高），
     * 横排摊成一行（长的是宽）。方向若没进排版，两者会一模一样。
     *
     * ⚠️ **不要用"横排宽 > 高 / 竖排高 > 宽"这种绝对形状断言**：Robolectric 对 CJK 的
     * `Paint.measureText` 不准（实测 6 个汉字 ≈ 6px，横排白块反而变成 12×20 的高块），
     * 绝对形状会被这个假度量带偏。相对比较（竖 vs 横）不受影响。
     */
    @Test
    fun nonAuto_directionChangesBlockSize() {
        val green = Color.rgb(0, 255, 0)

        /** 返回白块尺寸 (w, h)；无白块返回 (0,0)。 */
        fun blockSize(direction: TextDirection): Pair<Int, Int> {
            val bmp = solidBitmap(200, 200, green)
            val bubble = TranslatedBubble(
                rect = Rect(40, 40, 160, 160),
                originalText = "",
                translatedText = "译文内容测试",       // 足够长 → 一列堆起来明显更高
                backgroundColor = Color.WHITE,
                fontSize = 14f,
                direction = direction,
            )
            val out = OverlayRenderer.renderOverlay(
                original = bmp, regions = listOf(bubble),
                fontSize = 14f, autoFit = false,          // 自动字号关闭
                textColor = Color.BLACK, bgColor = Color.WHITE, density = 1f
            )
            var minX = Int.MAX_VALUE; var maxX = -1
            var minY = Int.MAX_VALUE; var maxY = -1
            for (y in 0 until out.height) {
                for (x in 0 until out.width) {
                    if (out.getPixel(x, y) == Color.WHITE) {
                        if (x < minX) minX = x; if (x > maxX) maxX = x
                        if (y < minY) minY = y; if (y > maxY) maxY = y
                    }
                }
            }
            bmp.recycle()
            out.recycle()
            return if (maxX < 0) (0 to 0) else ((maxX - minX + 1) to (maxY - minY + 1))
        }

        val (hw, hh) = blockSize(TextDirection.HORIZONTAL)
        val (vw, vh) = blockSize(TextDirection.VERTICAL_RL)

        assertTrue("横排必须画出白块（$hw x $hh）", hw > 0 && hh > 0)
        assertTrue("竖排必须画出白块（$vw x $vh）", vw > 0 && vh > 0)
        assertTrue(
            "竖排白块应显著高于横排（竖 $vw x $vh vs 横 $hw x $hh）—— 否则方向没进排版",
            vh > hh * 2
        )
    }

    /**
     * ⚠️ 用户要求：**行间距在自动字号关闭时也必须生效**（`Manga_Auto_Font_Size` 关掉后
     * 「间距调整」里的行间距不能失效）。
     *
     * 判据：同一个两行文本（用 `\n` 强制两行 —— Robolectric 的 `Paint.breakText` 不按宽度换行），
     * 行间距 0 → 行间距 1×字号，白块**高度必须变大**。两次一样就说明间距没进排版。
     */
    @Test
    fun nonAuto_leadingRatio_growsBlockHeight() {
        val green = Color.rgb(0, 255, 0)

        fun blockHeight(leading: Float): Int {
            val bmp = solidBitmap(200, 200, green)
            val bubble = TranslatedBubble(
                rect = Rect(40, 40, 160, 160),
                originalText = "",
                translatedText = "译文\n两行",
                backgroundColor = Color.WHITE,
                fontSize = 14f,
                direction = TextDirection.HORIZONTAL,
            )
            val out = OverlayRenderer.renderOverlay(
                original = bmp, regions = listOf(bubble),
                fontSize = 14f, autoFit = false,          // 自动字号关闭
                textColor = Color.BLACK, bgColor = Color.WHITE,
                align = TextAlign.CENTER,
                leadingRatio = leading, density = 1f
            )
            var minY = Int.MAX_VALUE; var maxY = -1
            for (y in 0 until out.height) {
                for (x in 0 until out.width) {
                    if (out.getPixel(x, y) == Color.WHITE) {
                        if (y < minY) minY = y; if (y > maxY) maxY = y
                    }
                }
            }
            bmp.recycle()
            out.recycle()
            return if (maxY < 0) 0 else maxY - minY + 1
        }

        val tight = blockHeight(0f)
        val loose = blockHeight(1f)
        assertTrue("必须画出白块（$tight）", tight > 0)
        assertTrue("行间距调大后白块应变高（$tight → $loose）", loose > tight)
    }

    /**
     * 竖排方向覆盖是**纯函数**，单独钉住它的两条语义：
     * 只改写竖排（横排不动）、null = 不改。它发生在排版之前，与字号模式无关 ——
     * 所以「自动字号关闭时竖排方向失效」不可能出在这里，只可能出在排版/绘制入口。
     */
    @Test
    fun verticalDirectionOverride_onlyRewritesVertical() {
        fun bubble(dir: TextDirection) = TranslatedBubble(
            rect = Rect(0, 0, 10, 10),
            originalText = "a", translatedText = "b",
            backgroundColor = Color.WHITE, fontSize = 12f, direction = dir,
        )
        val stored = listOf(
            bubble(TextDirection.VERTICAL_RL),
            bubble(TextDirection.VERTICAL_LR),
            bubble(TextDirection.HORIZONTAL),
        )

        val toLr = OverlayRenderer.applyVerticalDirectionOverride(stored, TextDirection.VERTICAL_LR)
        assertEquals(TextDirection.VERTICAL_LR, toLr[0].direction)
        assertEquals(TextDirection.VERTICAL_LR, toLr[1].direction)
        assertEquals("横排不能被改写", TextDirection.HORIZONTAL, toLr[2].direction)

        val toRl = OverlayRenderer.applyVerticalDirectionOverride(stored, TextDirection.VERTICAL_RL)
        assertEquals(TextDirection.VERTICAL_RL, toRl[0].direction)
        assertEquals(TextDirection.VERTICAL_RL, toRl[1].direction)

        val untouched = OverlayRenderer.applyVerticalDirectionOverride(stored, null)
        assertEquals(TextDirection.VERTICAL_RL, untouched[0].direction)
        assertEquals(TextDirection.VERTICAL_LR, untouched[1].direction)
    }

    @Test
    fun smallFontNonAuto_compactRectCenteredInsideBubble() {        // 小字号非自动：drawRect 收缩居中，气泡内左边缘应露出原图（无大片空白），
        // 且中心点附近为文字背景（白底）。这里验证不崩溃 + 尺寸正确 + 气泡外像素不变。
        val green = Color.rgb(0, 255, 0)
        val bitmap = solidBitmap(100, 100, green)

        val bubble = TranslatedBubble(
            rect = Rect(20, 20, 80, 80),
            originalText = "あ",
            translatedText = "い",
            backgroundColor = Color.WHITE,
            fontSize = 10f,
            direction = TextDirection.VERTICAL_LR
        )

        val out = OverlayRenderer.renderOverlay(
            original = bitmap,
            regions = listOf(bubble),
            fontSize = 10f,
            autoFit = false,
            textColor = Color.BLACK,
            bgColor = Color.WHITE
        )

        assertEquals(100, out.width)
        assertEquals(100, out.height)
        // 气泡外（左上角）保持原图
        assertEquals(green, out.getPixel(5, 5))
        bitmap.recycle()
        out.recycle()
    }

    // ================= renderScale（2026-10：修「低分辨率漫画译文模糊」）=================

    private fun solid(w: Int, h: Int, color: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.eraseColor(color) }

    /**
     * ⚠️ **超采样的视觉效果在 Robolectric 里验不了 —— 别再试着写这类断言。**
     *
     * 实测（两次踩坑记录，别重走）：
     * 1. `canvas.scale(2,2)` **不兑现** —— `renderScale = 2f` 时白块仍在 (20,20)，而非应有的 (40,40)；
     * 2. `drawBitmap(src, srcRect, dstRect, paint)` 的**目标矩形也不兑现** ——
     *    2 倍输出的右下角是全透明(0)，说明底图仍按 1:1 画在左上角。
     *
     * 所以「文字变清晰」只能靠**真机验证**；这里只锁**能锁的契约**（尺寸与夹取）。
     * 「排版不变」那条由**构造**保证：`renderScale` 分支只建大位图 + `canvas.scale`，
     * **没有动任何绘制坐标** —— 坐标仍全是原坐标系，与 scale = 1 时逐字相同。
     */

    /** 默认必须是 1f：导出/查看器/历史都不吃屏幕分辨率，放大只会白占 BitmapLruCache */
    @Test
    fun renderScale_default_isOne_andKeepsSize() {
        val src = solid(200, 100, Color.WHITE)
        val out = OverlayRenderer.renderOverlay(src, emptyList())
        assertEquals(200, out.width)
        assertEquals(100, out.height)
    }

    @Test
    fun renderScale_two_doublesOutputSize() {
        val src = solid(200, 100, Color.WHITE)
        val out = OverlayRenderer.renderOverlay(src, emptyList(), renderScale = 2f)
        assertEquals(400, out.width)
        assertEquals(200, out.height)
    }

    /** 越界必须夹到 [1,2]：倍率是**平方级**内存代价，不能让人传 8 倍把手机打爆 */
    @Test
    fun renderScale_isClamped() {
        val src = solid(200, 100, Color.WHITE)
        val big = OverlayRenderer.renderOverlay(src, emptyList(), renderScale = 8f)
        assertEquals("上界必须夹到 2", 400, big.width)
        assertEquals(200, big.height)

        val small = OverlayRenderer.renderOverlay(src, emptyList(), renderScale = 0.1f)
        assertEquals("下界必须夹到 1（缩小没意义，还会丢像素）", 200, small.width)
        assertEquals(100, small.height)
    }

    /** 2 倍渲染仍然画得出来（不崩、不空）；位置在 Robolectric 里不作数，见上方说明 */
    @Test
    fun renderScale_two_stillRenders() {
        val src = solid(200, 100, Color.rgb(0, 255, 0))
        val bubble = TranslatedBubble(
            rect = Rect(20, 20, 120, 80),
            originalText = "あああ",
            translatedText = "いいい",
            backgroundColor = Color.WHITE,
            fontSize = 20f,
            direction = TextDirection.VERTICAL_LR
        )
        val two = OverlayRenderer.renderOverlay(src, listOf(bubble), renderScale = 2f)
        assertEquals(400, two.width)
        var white = 0
        for (y in 0 until two.height) for (x in 0 until two.width) {
            val c = two.getPixel(x, y)
            if (Color.red(c) > 200 && Color.green(c) > 200 && Color.blue(c) > 200) white++
        }
        assertTrue("2 倍输出里必须画出了气泡白块", white > 0)
    }

    @Test
    fun autoExpand_longTranslation_expandsTenPercentAroundCenter() {
        val rect = Rect(100, 100, 200, 180) // 100x80, center 150,140
        val out = OverlayRenderer.expandedAutoRect(
            rect, "あ".repeat(10), "a".repeat(12), 16f, 0f, WidthMeasurer(), 400, 300
        )
        assertEquals("宽度 +10%", 110, out.width())
        assertEquals("高度 +10%", 88, out.height())
        assertEquals("仍以原中心为中心", 150, out.centerX())
        assertEquals("仍以原中心为中心", 140, out.centerY())
        assertTrue("必须落在屏幕内", out.left >= 0 && out.top >= 0 && out.right <= 400 && out.bottom <= 300)
    }

    @Test
    fun autoExpand_wideGlyphsThatOverflowArea_expandEvenWhenCharCountIsEqual() {
        val rect = Rect(100, 100, 200, 120) // 100x20, ref 16 → 只容得下 1 行
        val out = OverlayRenderer.expandedAutoRect(
            rect, "a".repeat(10), "中".repeat(10), 16f, 0f, WidthMeasurer(), 400, 300
        )
        assertEquals("面积压力也要扩宽", 110, out.width())
        assertEquals("面积压力也要扩高", 22, out.height())
    }

    @Test
    fun autoExpand_shortOrEqualTranslation_doesNothing() {
        val rect = Rect(100, 100, 200, 180)
        assertEquals(
            "等长译文不扩",
            rect,
            OverlayRenderer.expandedAutoRect(
                rect, "あ".repeat(10), "a".repeat(10), 16f, 0f, WidthMeasurer(), 400, 300
            )
        )
        assertEquals(
            "短译不扩",
            rect,
            OverlayRenderer.expandedAutoRect(
                rect, "あ".repeat(10), "a".repeat(8), 16f, 0f, WidthMeasurer(), 400, 300
            )
        )
        assertEquals(
            "原文为空不扩",
            rect,
            OverlayRenderer.expandedAutoRect(
                rect, "", "a".repeat(20), 16f, 0f, WidthMeasurer(), 400, 300
            )
        )
    }

    @Test
    fun autoExpand_clampsToScreen() {
        val rect = Rect(0, 0, 100, 80)
        val out = OverlayRenderer.expandedAutoRect(
            rect, "あ".repeat(10), "a".repeat(20), 16f, 0f, WidthMeasurer(), 100, 80
        )
        assertEquals("不能超出屏幕宽（已顶满时不扩）", 100, out.width())
        assertEquals("不能超出屏幕高（已顶满时不扩）", 80, out.height())
        assertEquals(0, out.left)
        assertEquals(0, out.top)
    }

    @Test
    @org.robolectric.annotation.Config(shadows = [RecordingCanvasFixture::class])
    fun erasedBubble_autoScaleEnlargesAndDrawsSoftBubbleHaloOutsideBubble() {
        val w = 240
        val h = 240
        val bgScene = 0xff223344.toInt()
        val bubbleFill = Color.rgb(250, 240, 200)
        val pixels = IntArray(w * h) { bgScene }
        val mask = ByteArray(w * h)
        for (y in 80 until 150) {
            for (x in 80 until 150) {
                pixels[y * w + x] = bubbleFill
                mask[y * w + x] = 1
            }
        }
        val quad = floatArrayOf(92f, 92f, 138f, 92f, 138f, 138f, 92f, 138f)
        val region = TranslatedBubble(
            rect = Rect(92, 92, 138, 138),
            originalText = "你好世界",
            translatedText = "这一段稍微长一点需要更大空间才能全部排开",
            backgroundColor = Color.WHITE,
            fontSize = 16f,
            direction = TextDirection.VERTICAL_RL,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0)),
        )
        val roi = com.moe.starflow.manga.render.erase.BoundaryRoi(80, 80, 150, 150)
        val roiPixels = IntArray(roi.area) { bubbleFill }
        val interior = ByteArray(roi.area) { 1 }
        val textMask = ByteArray(roi.area) { i ->
            val lx = i % roi.width
            val ly = i / roi.width
            if (lx in 12..58 && ly in 12..58) 1 else 0
        }
        val entry = com.moe.starflow.manga.render.erase.ErasePlanEntry(
            regionIndex = 0,
            frameId = region.originalGeometry?.source?.frameId,
            groupId = 0,
            roi = roi,
            reason = com.moe.starflow.manga.render.erase.EraseRefusal.ACCEPTED,
            interior = interior,
            protection = ByteArray(roi.area),
            textMask = textMask,
            safeBackground = ByteArray(roi.area) { 1 },
            sourcePixels = roiPixels,
            backgroundColor = bubbleFill,
        )
        val page = com.moe.starflow.manga.render.erase.BoundaryPage(emptyList(), 0, 0, 0)
        val plan = com.moe.starflow.manga.render.erase.ErasePagePlan(w, h, listOf(entry), page)
        val source = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        val ctx = com.moe.starflow.manga.render.erase.EraseRenderContext(source, precomputedPlan = plan)
        RecordingCanvasFixture.clear()
        val normal = OverlayRenderer.renderOverlay(
            original = source,
            regions = listOf(region),
            autoFit = true,
            eraser = com.moe.starflow.manga.render.erase.EraserFactory.fromMode(com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK),
            eraseContext = ctx,
            fontScale = 1.0f,
        )
        assertTrue("1.0x 自动模式不应绘制柔边外扩托底", RecordingCanvasFixture.roundRects.isEmpty())
        val normalFontSize = RecordingCanvasFixture.textPaints.maxOf { it.textSize }

        RecordingCanvasFixture.clear()
        val scaled = OverlayRenderer.renderOverlay(
            original = source,
            regions = listOf(region),
            autoFit = true,
            eraser = com.moe.starflow.manga.render.erase.EraserFactory.fromMode(com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK),
            eraseContext = ctx,
            fontScale = 1.8f,
        )
        try {
            assertEquals("1.8x 放大超框后应绘制 1 次同色柔边托底", 1, RecordingCanvasFixture.roundRects.size)
            val halo = RecordingCanvasFixture.roundRects.single()
            assertTrue("柔边托底必须启用 BlurMaskFilter 虚化", halo.hasBlurMask)
            assertEquals(Color.red(bubbleFill), Color.red(halo.color))
            assertEquals(Color.green(bubbleFill), Color.green(halo.color))
            assertEquals(Color.blue(bubbleFill), Color.blue(halo.color))
            assertTrue(
                "柔边托底应按原宽高比向四周均衡外扩出原气泡 ROI (80..150): ${halo.rect}",
                halo.rect.left < 80f && halo.rect.right > 150f && halo.rect.top < 80f && halo.rect.bottom > 150f
            )
            assertTrue(
                "1.8x 倍率下的实际绘制字号应大于 1.0x",
                RecordingCanvasFixture.textPaints.maxOf { it.textSize } > normalFontSize
            )
            val haloOp = RecordingCanvasFixture.operations.indexOf("halo")
            val textOp = RecordingCanvasFixture.operations.indexOf("text")
            assertTrue("柔边托底必须先于译文绘制: haloOp=$haloOp textOp=$textOp", haloOp in 0 until textOp)
        } finally {
            normal.recycle()
            scaled.recycle()
            source.recycle()
        }
    }

    @Test
    @org.robolectric.annotation.Config(shadows = [RecordingCanvasFixture::class])
    fun erasedBubble_manualSmallFontSizeFitsInsideWithoutHaloOutsideBubble() {
        val w = 220
        val h = 220
        val bgScene = 0xff223344.toInt()
        val bubbleFill = Color.WHITE
        val pixels = IntArray(w * h) { bgScene }
        for (y in 40 until 180) {
            for (x in 40 until 180) {
                pixels[y * w + x] = bubbleFill
            }
        }
        val quad = floatArrayOf(60f, 60f, 160f, 60f, 160f, 160f, 60f, 160f)
        val region = TranslatedBubble(
            rect = Rect(60, 60, 160, 160),
            originalText = "短词",
            translatedText = "短词",
            backgroundColor = Color.WHITE,
            fontSize = 16f,
            direction = TextDirection.VERTICAL_RL,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0)),
        )
        val roi = com.moe.starflow.manga.render.erase.BoundaryRoi(40, 40, 180, 180)
        val roiPixels = IntArray(roi.area) { bubbleFill }
        val textMask = ByteArray(roi.area) { 1 }
        val entry = com.moe.starflow.manga.render.erase.ErasePlanEntry(
            regionIndex = 0,
            frameId = region.originalGeometry?.source?.frameId,
            groupId = 0,
            roi = roi,
            reason = com.moe.starflow.manga.render.erase.EraseRefusal.ACCEPTED,
            interior = ByteArray(roi.area) { 1 },
            protection = ByteArray(roi.area),
            textMask = textMask,
            safeBackground = ByteArray(roi.area) { 1 },
            sourcePixels = roiPixels,
            backgroundColor = bubbleFill,
        )
        val page = com.moe.starflow.manga.render.erase.BoundaryPage(emptyList(), 0, 0, 0)
        val plan = com.moe.starflow.manga.render.erase.ErasePagePlan(w, h, listOf(entry), page)
        val source = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        RecordingCanvasFixture.clear()
        val out = OverlayRenderer.renderOverlay(
            original = source,
            regions = listOf(region),
            fontSize = 10f,
            autoFit = false,
            eraser = com.moe.starflow.manga.render.erase.EraserFactory.fromMode(com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK),
            eraseContext = com.moe.starflow.manga.render.erase.EraseRenderContext(source, precomputedPlan = plan),
        )
        try {
            assertTrue("气泡内放得下的手动小字号不应画柔边外扩", RecordingCanvasFixture.roundRects.isEmpty())
            assertTrue(
                "手动 10f 小字号应被尊重",
                RecordingCanvasFixture.textPaints.isNotEmpty() && RecordingCanvasFixture.textPaints.all { it.textSize == 10f }
            )
            var outsideChanged = 0
            for (y in 0 until h) {
                for (x in 0 until w) {
                    if (x in 40 until 180 && y in 40 until 180) continue
                    if (out.getPixel(x, y) != bgScene) outsideChanged++
                }
            }
            assertEquals("气泡内放得下的手动小字号不应向外画柔边外扩", 0, outsideChanged)
        } finally {
            out.recycle()
            source.recycle()
        }
    }

    @Test
    @org.robolectric.annotation.Config(shadows = [RecordingCanvasFixture::class])
    fun nonErasedAutoScale_enlargesTextAndExpandsOverlayWithoutIntrudingNeighbor() {
        val green = Color.rgb(0, 255, 0)
        val bitmap = solidBitmap(260, 220, green)
        val bubble = TranslatedBubble(
            rect = Rect(70, 70, 120, 120),
            originalText = "你好世界",
            translatedText = "这一段文字在倍率放大后需要适度外扩白块",
            backgroundColor = Color.WHITE,
            fontSize = 16f,
            direction = TextDirection.VERTICAL_RL,
        )
        val neighbor = TranslatedBubble(
            rect = Rect(142, 70, 192, 120),
            originalText = "邻泡",
            translatedText = "邻泡",
            backgroundColor = Color.WHITE,
            fontSize = 16f,
            direction = TextDirection.VERTICAL_RL,
        )
        RecordingCanvasFixture.clear()
        val normal = OverlayRenderer.renderOverlay(
            original = bitmap,
            regions = listOf(bubble, neighbor),
            autoFit = true,
            bgColor = Color.WHITE,
            fontScale = 1.0f,
        )
        val normalMinSize = RecordingCanvasFixture.textPaints.minOf { it.textSize }

        RecordingCanvasFixture.clear()
        val scaled = OverlayRenderer.renderOverlay(
            original = bitmap,
            regions = listOf(bubble, neighbor),
            autoFit = true,
            bgColor = Color.WHITE,
            fontScale = 1.8f,
        )
        try {
            val scaledMinSize = RecordingCanvasFixture.textPaints.minOf { it.textSize }
            assertTrue(
                "未擦除自动模式下调高倍率应实际放大字号: normal=$normalMinSize scaled=$scaledMinSize",
                scaledMinSize > normalMinSize
            )
            // 左侧无障碍应明显向左扩展，同时上方也同步外扩（2D 均衡外扩）
            assertNotEquals("未擦除白块应向左外扩", green, scaled.getPixel(58, 95))
            assertNotEquals("未擦除白块应向上外扩", green, scaled.getPixel(95, 58))
            // 两气泡之间经公平同步生长后应保留连续原图绿色安全间隔，互不压穿
            val greenGapCount = (120..142).count { x -> scaled.getPixel(x, 95) == green }
            assertTrue("两气泡外扩之间应保留安全绿色间隙: greenGapCount=$greenGapCount", greenGapCount >= 3)
        } finally {
            normal.recycle()
            scaled.recycle()
            bitmap.recycle()
        }
    }

    @Test
    @org.robolectric.annotation.Config(shadows = [RecordingCanvasFixture::class])
    fun erasedBubble_scaleStillInsideCertifiedInterior_skipsRedundantHalo() {
        // 气泡认证内区(40..200)远大于原文字框(95..145)；1.3x 轻度放大扩框仍在内区内 → 不画多余柔边托底
        val w = 240
        val h = 240
        val bubbleFill = Color.rgb(255, 245, 200)
        val pixels = IntArray(w * h) { bubbleFill }
        val quad = floatArrayOf(95f, 95f, 145f, 95f, 145f, 145f, 95f, 145f)
        val region = TranslatedBubble(
            rect = Rect(95, 95, 145, 145),
            originalText = "你好世界",
            translatedText = "稍微长一点的译文测试",
            backgroundColor = Color.WHITE,
            fontSize = 16f,
            direction = TextDirection.VERTICAL_RL,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0)),
        )
        val roi = com.moe.starflow.manga.render.erase.BoundaryRoi(40, 40, 200, 200)
        val entry = com.moe.starflow.manga.render.erase.ErasePlanEntry(
            regionIndex = 0,
            frameId = region.originalGeometry?.source?.frameId,
            groupId = 0,
            roi = roi,
            reason = com.moe.starflow.manga.render.erase.EraseRefusal.ACCEPTED,
            interior = ByteArray(roi.area) { 1 },
            protection = ByteArray(roi.area),
            textMask = ByteArray(roi.area) { 1 },
            safeBackground = ByteArray(roi.area) { 1 },
            sourcePixels = IntArray(roi.area) { bubbleFill },
            backgroundColor = bubbleFill,
        )
        val plan = com.moe.starflow.manga.render.erase.ErasePagePlan(
            w, h, listOf(entry), com.moe.starflow.manga.render.erase.BoundaryPage(emptyList(), 0, 0, 0)
        )
        val source = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        RecordingCanvasFixture.clear()
        val out = OverlayRenderer.renderOverlay(
            original = source,
            regions = listOf(region),
            autoFit = true,
            eraser = com.moe.starflow.manga.render.erase.EraserFactory.fromMode(com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK),
            eraseContext = com.moe.starflow.manga.render.erase.EraseRenderContext(source, precomputedPlan = plan),
            fontScale = 1.3f,
        )
        try {
            assertTrue("扩框仍在已认证擦除内区中时不应画多余柔边托底", RecordingCanvasFixture.roundRects.isEmpty())
        } finally {
            out.recycle()
            source.recycle()
        }
    }

    @Test
    @org.robolectric.annotation.Config(shadows = [RecordingCanvasFixture::class])
    fun erasedBubble_haloOutsideInterior_clipsOutNeighborTextArea() {
        val w = 260
        val h = 220
        val bubbleFill = Color.rgb(250, 240, 200)
        val source = Bitmap.createBitmap(IntArray(w * h) { 0xff223344.toInt() }, w, h, Bitmap.Config.ARGB_8888)
        val quadA = floatArrayOf(70f, 80f, 116f, 80f, 116f, 126f, 70f, 126f)
        val quadB = floatArrayOf(132f, 80f, 178f, 80f, 178f, 126f, 132f, 126f)
        val geo = OcrSourceGeometry.fromBoxes(w, h, listOf(quadA, quadB))
        val regionA = TranslatedBubble(
            rect = Rect(70, 80, 116, 126),
            originalText = "你好世界",
            translatedText = "这一段稍微长一点需要更大空间排开",
            backgroundColor = Color.WHITE,
            fontSize = 16f,
            direction = TextDirection.VERTICAL_RL,
            originalGeometry = geo.group(0, listOf(0)),
        )
        val regionB = TranslatedBubble(
            rect = Rect(132, 80, 178, 126),
            originalText = "邻泡",
            translatedText = "邻泡短句",
            backgroundColor = Color.WHITE,
            fontSize = 16f,
            direction = TextDirection.VERTICAL_RL,
            originalGeometry = geo.group(1, listOf(1)),
        )
        fun mkEntry(idx: Int, r: Rect) = com.moe.starflow.manga.render.erase.ErasePlanEntry(
            regionIndex = idx,
            frameId = geo.frameId,
            groupId = idx,
            roi = com.moe.starflow.manga.render.erase.BoundaryRoi(r.left - 4, r.top - 4, r.right + 4, r.bottom + 4),
            reason = com.moe.starflow.manga.render.erase.EraseRefusal.ACCEPTED,
            interior = ByteArray((r.width() + 8) * (r.height() + 8)) { 1 },
            protection = ByteArray((r.width() + 8) * (r.height() + 8)),
            textMask = ByteArray((r.width() + 8) * (r.height() + 8)) { 1 },
            safeBackground = ByteArray((r.width() + 8) * (r.height() + 8)) { 1 },
            sourcePixels = IntArray((r.width() + 8) * (r.height() + 8)) { bubbleFill },
            backgroundColor = bubbleFill,
        )
        val plan = com.moe.starflow.manga.render.erase.ErasePagePlan(
            w, h,
            listOf(mkEntry(0, regionA.rect), mkEntry(1, regionB.rect)),
            com.moe.starflow.manga.render.erase.BoundaryPage(emptyList(), 0, 0, 0)
        )
        RecordingCanvasFixture.clear()
        val out = OverlayRenderer.renderOverlay(
            original = source,
            regions = listOf(regionA, regionB),
            autoFit = true,
            eraser = com.moe.starflow.manga.render.erase.EraserFactory.fromMode(com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK),
            eraseContext = com.moe.starflow.manga.render.erase.EraseRenderContext(source, precomputedPlan = plan),
            fontScale = 1.8f,
        )
        try {
            assertTrue("外溢柔边托底应触发绘制", RecordingCanvasFixture.roundRects.any { it.hasBlurMask })
            assertTrue("绘制邻近气泡柔边托底前必须调用 clipOutPath 裁除邻泡文字区", RecordingCanvasFixture.clipOutPaths.isNotEmpty())
            val neighborCenterClipped = RecordingCanvasFixture.clipOutPaths.any { path ->
                RecordingCanvasFixture.Background(path, 0).covers(regionB.rect.centerX(), regionB.rect.centerY())
            }
            assertTrue("clipOutPath 必须实际覆盖邻泡中心区域以保护邻泡文字", neighborCenterClipped)
        } finally {
            out.recycle()
            source.recycle()
        }
    }

    @Test
    @org.robolectric.annotation.Config(shadows = [RecordingCanvasFixture::class])
    fun erasedBubble_scaleTouchingProtectionBorder_stillDrawsHalo() {
        // 扩框虽在 interior 矩形内，但边缘压到了 protection == 1 的气泡黑框像素 → 必须视为超内区并绘制柔边托底
        val w = 240
        val h = 240
        val bubbleFill = Color.rgb(255, 245, 200)
        val pixels = IntArray(w * h) { bubbleFill }
        val quad = floatArrayOf(95f, 95f, 145f, 95f, 145f, 145f, 95f, 145f)
        val region = TranslatedBubble(
            rect = Rect(95, 95, 145, 145),
            originalText = "你好世界",
            translatedText = "这一段文字放大后会压到保护带边缘",
            backgroundColor = Color.WHITE,
            fontSize = 16f,
            direction = TextDirection.VERTICAL_RL,
            originalGeometry = OcrSourceGeometry.fromBoxes(w, h, listOf(quad)).group(0, listOf(0)),
        )
        val roi = com.moe.starflow.manga.render.erase.BoundaryRoi(40, 40, 200, 200)
        val protection = ByteArray(roi.area) { i ->
            val lx = i % roi.width
            val ly = i / roi.width
            // 把 50..110 外侧标成 protection=1（即世界坐标 90..150 外全在保护带中）
            if (lx < 50 || lx > 110 || ly < 50 || ly > 110) 1 else 0
        }
        val textMask = ByteArray(roi.area) { i ->
            val lx = i % roi.width
            val ly = i / roi.width
            if (lx in 55..105 && ly in 55..105) 1 else 0
        }
        val entry = com.moe.starflow.manga.render.erase.ErasePlanEntry(
            regionIndex = 0,
            frameId = region.originalGeometry?.source?.frameId,
            groupId = 0,
            roi = roi,
            reason = com.moe.starflow.manga.render.erase.EraseRefusal.ACCEPTED,
            interior = ByteArray(roi.area) { 1 },
            protection = protection,
            textMask = textMask,
            safeBackground = ByteArray(roi.area) { 1 },
            sourcePixels = IntArray(roi.area) { bubbleFill },
            backgroundColor = bubbleFill,
        )
        val plan = com.moe.starflow.manga.render.erase.ErasePagePlan(
            w, h, listOf(entry), com.moe.starflow.manga.render.erase.BoundaryPage(emptyList(), 0, 0, 0)
        )
        val source = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        RecordingCanvasFixture.clear()
        val out = OverlayRenderer.renderOverlay(
            original = source,
            regions = listOf(region),
            autoFit = true,
            eraser = com.moe.starflow.manga.render.erase.EraserFactory.fromMode(com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK),
            eraseContext = com.moe.starflow.manga.render.erase.EraseRenderContext(source, precomputedPlan = plan),
            fontScale = 1.6f,
        )
        try {
            assertTrue("扩框压到 protection==1 边框像素时必须绘制柔边托底", RecordingCanvasFixture.roundRects.any { it.hasBlurMask })
        } finally {
            out.recycle()
            source.recycle()
        }
    }

    @Test
    fun overlayRenderFingerprint_changesWhenAllowOverlapDisplaceToggles() {
        val base = com.moe.starflow.data.TranslationCacheManager.OverlayConfig(allowOverlapDisplace = false)
        val shifted = base.copy(allowOverlapDisplace = true)
        assertNotEquals(
            "切换防重叠挪位开关必须改变渲染指纹以作废缓存",
            com.moe.starflow.data.TranslationCacheManager.overlayRenderFingerprint(base),
            com.moe.starflow.data.TranslationCacheManager.overlayRenderFingerprint(shifted)
        )
    }

    @Test
    fun resolveTiltedOrientedBox_recoversTrueRibbonDimensionsInsteadOfInflatedAabb() {
        // 一条 400x30、斜 -15° 的标语：世界 AABB 高度会膨胀到 ~133px（4.4×真实行高）
        val angleDeg = -15f
        val rad = Math.toRadians(angleDeg.toDouble())
        val cosA = kotlin.math.cos(rad).toFloat()
        val sinA = kotlin.math.sin(rad).toFloat()
        val cx = 300f
        val cy = 180f
        val hw = 200f
        val hh = 15f
        fun pt(lx: Float, ly: Float) = (cx + lx * cosA - ly * sinA) to (cy + lx * sinA + ly * cosA)
        val corners = listOf(pt(-hw, -hh), pt(hw, -hh), pt(hw, hh), pt(-hw, hh))
        val quad = floatArrayOf(
            corners[0].first, corners[0].second,
            corners[1].first, corners[1].second,
            corners[2].first, corners[2].second,
            corners[3].first, corners[3].second,
        )
        val aabb = Rect(
            corners.minOf { it.first }.toInt(),
            corners.minOf { it.second }.toInt(),
            corners.maxOf { it.first }.toInt(),
            corners.maxOf { it.second }.toInt(),
        )
        assertTrue("世界 AABB 高度应远大于真实行高 30px", aabb.height() > 120)

        val fromQuad = OverlayRenderer.resolveTiltedOrientedBox(
            fallbackRect = aabb,
            angleDeg = angleDeg,
            ocrFontSize = 30f,
            memberQuads = listOf(quad),
        )
        assertEquals("精确四边形投影应恢复真实宽 400", 400f, fromQuad.width, 1.5f)
        assertEquals("精确四边形投影应恢复真实高 30", 30f, fromQuad.height, 1.5f)

        val fromAabbFallback = OverlayRenderer.resolveTiltedOrientedBox(
            fallbackRect = aabb,
            angleDeg = angleDeg,
            ocrFontSize = 30f,
            memberQuads = emptyList(),
        )
        assertEquals("缓存缺四边形时逆 AABB 反解也应恢复近似真实宽", 400f, fromAabbFallback.width, 5f)
        assertEquals("缓存缺四边形时逆 AABB 反解也应恢复近似真实高", 30f, fromAabbFallback.height, 5f)
    }

    @Test
    fun capOutlierAutoFonts_capsGiantGarbledOutlierWithoutTouchingNormalOrShoutingDialogue() {
        // 4 个普通对话（20px）+ 1 个强调大字台词（44px，OCR 实测 40px）+ 1 个异常大框短字（150px，OCR 实测 32px）
        val raw = floatArrayOf(18f, 20f, 20f, 22f, 44f, 150f)
        val ocr = floatArrayOf(18f, 20f, 20f, 22f, 40f, 32f)
        val capped = OverlayRenderer.capOutlierAutoFonts(raw, ocr)

        assertEquals("普通对话字号不受影响", 20f, capped[1], 0.01f)
        assertEquals("强调大字台词（2.2×中位、1.1×OCR）不受影响", 44f, capped[4], 0.01f)
        assertTrue("异常巨字（7.5×中位、4.7×OCR）应被温和封顶: ${capped[5]}", capped[5] <= 75f && capped[5] >= 50f)
    }

    @Test
    @org.robolectric.annotation.Config(shadows = [RecordingCanvasFixture::class])
    fun overlayBgStyle_changesFingerprintAndDrawsRoundedFeatheredBackground() {
        val base = com.moe.starflow.data.TranslationCacheManager.OverlayConfig(bgCornerDp = 0f, bgFeatherDp = 0f)
        val styled = base.copy(bgCornerDp = 8f, bgFeatherDp = 4f)
        assertNotEquals(
            "修改原始覆盖背景圆角/羽化必须作废渲染缓存指纹",
            com.moe.starflow.data.TranslationCacheManager.overlayRenderFingerprint(base),
            com.moe.starflow.data.TranslationCacheManager.overlayRenderFingerprint(styled),
        )

        val src = solidBitmap(200, 120, Color.GRAY)
        val bubble = TranslatedBubble(
            rect = Rect(30, 20, 170, 100),
            originalText = "Hello",
            translatedText = "你好世界",
            backgroundColor = Color.WHITE,
            fontSize = 18f,
            direction = TextDirection.HORIZONTAL,
        )
        RecordingCanvasFixture.clear()
        val out = OverlayRenderer.renderOverlay(
            original = src,
            regions = listOf(bubble),
            autoFit = true,
            bgColor = Color.WHITE,
            mergeOverlap = false,
            bgCornerDp = 8f,
            bgFeatherDp = 4f,
            density = 1f,
        )
        try {
            assertTrue(
                "开启圆角与羽化后原始覆盖白块应通过带 BlurMaskFilter 的 drawRoundRect 绘制",
                RecordingCanvasFixture.roundRects.any { it.hasBlurMask && it.rx >= 7.5f }
            )
        } finally {
            out.recycle()
            src.recycle()
        }
    }
}
