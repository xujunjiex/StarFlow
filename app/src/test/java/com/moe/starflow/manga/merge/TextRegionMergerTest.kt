package com.moe.starflow.manga.merge

import android.graphics.PointF
import com.moe.starflow.manga.render.erase.BubbleMaskPage
import com.moe.starflow.manga.types.QuadBox
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.TextRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TextRegionMerger 多场景合并测试。
 *
 * 核心关注：不允许"交叉合并"——即长行+长行、短行+短行跳着合并，
 * 无视垂直相邻关系。正确行为应是按垂直相邻配对（前两两）或整块合并。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextRegionMergerTest {
    @Test fun alignedLobesWithWideGapRemainThreeParagraphsAtBothScalesAndUnderTilt() {
        val lines=listOf(hRegion("middle2",785,1090,831,1276),hRegion("middle1",819,1090,866,1277),
            hRegion("right1",971,1092,1018,1171),hRegion("right2",936,1092,984,1226),
            hRegion("right3",901,1094,948,1282),hRegion("left2",694,1160,743,1347),
            hRegion("left1",727,1159,782,1323),hRegion("left3",660,1163,705,1266))
        val expected=setOf(setOf("right1","right2","right3"),setOf("middle1","middle2"),setOf("left1","left2","left3"))
        for(scale in listOf(1f,2f))for(degrees in listOf(0.0,8.0)) {
            val a=Math.toRadians(degrees)
            val transformed=lines.map { r -> r.copy(quad=QuadBox(r.quad.pts.map { p -> PointF(
                ((p.x*kotlin.math.cos(a)-p.y*kotlin.math.sin(a))*scale).toFloat(),
                ((p.x*kotlin.math.sin(a)+p.y*kotlin.math.cos(a))*scale).toFloat()) }.toTypedArray())) }
            assertEquals("scale=$scale angle=$degrees",expected,textsOf(TextRegionMerger.merge(transformed)).toSet())
        }
    }

    @Test fun overlappingRubyStaysWithItsMainColumnWithoutBridgingOffsetLobes() {
        val lines=listOf(hRegion("ルビ",1189,524,1213,585),hRegion("main1",1157,435,1201,618),
            hRegion("main2",1124,436,1165,643),hRegion("main3",1089,435,1130,617),
            hRegion("main4",1052,433,1097,591),hRegion("other",1225,300,1270,480))
        val groups=TextRegionMerger.merge(lines)
        assertEquals(setOf(setOf("main1","main2","main3","main4"),setOf("other")),textsOf(groups).toSet())
        val mainGroup = groups.first { it.texts.contains("main1") }
        assertTrue("振假名成员必须保留在 members/memberIndices 中以完整擦除", mainGroup.memberIndices.contains(0))
        assertEquals(5, mainGroup.members.size)
        assertTrue("振假名不得拉低主列字号", mainGroup.fontSize >= 40f)
    }
    @Test fun offsetLobesOnRealPage243RemainTwoCompleteParagraphs() {
        val lines=listOf(
            hRegion("right1",866,107,913,209),hRegion("right2",832,108,877,265),
            hRegion("left1",757,77,801,232),hRegion("left2",722,76,765,175),
            hRegion("left3",686,76,730,233),hRegion("left4",652,78,694,204))
        val groups=TextRegionMerger.merge(lines)
        assertEquals(setOf(setOf("right1","right2"),setOf("left1","left2","left3","left4")),textsOf(groups).toSet())
    }

    @Test fun offsetShortLobeOnRealPage236DoesNotJoinLongColumns() {
        val lines=listOf(hRegion("short",789,67,838,221),hRegion("body1",709,151,753,306),
            hRegion("body2",674,149,718,305),hRegion("body3",638,150,684,280))
        assertEquals(setOf(setOf("short"),setOf("body1","body2","body3")),textsOf(TextRegionMerger.merge(lines)).toSet())
    }

    @Test fun pairwiseAlignmentCannotDriftAcrossAWholeParagraph() {
        val lines=(0..4).map { i -> hRegion("column$i",300-i*30,40+i*7,320-i*30,140+i*7) }
        val groups=TextRegionMerger.merge(lines)
        assertNotMerged(groups,"column0","column4")
        assertEquals(lines.size,groups.sumOf { it.members.size })
    }

    @Test fun centeredShortFinalColumnAndTiltedParallelColumnsStillMerge() {
        val lines=listOf(hRegion("long",140,30,160,190),hRegion("short",110,90,130,130))
        for(angle in listOf(0.0,8.0)) {
            val radians=Math.toRadians(angle)
            val rotated=lines.map { r -> r.copy(quad=QuadBox(r.quad.pts.map { p ->
                PointF((p.x*kotlin.math.cos(radians)-p.y*kotlin.math.sin(radians)).toFloat()+100,
                    (p.x*kotlin.math.sin(radians)+p.y*kotlin.math.cos(radians)).toFloat()+100)
            }.toTypedArray())) }
            assertEquals("angle=$angle",1,TextRegionMerger.merge(rotated).size)
        }
    }

    @Test fun tiltedOffsetParagraphsDoNotBypassAlignment() {
        val angle=Math.toRadians(8.0)
        val lines=listOf(hRegion("upper",100,40,120,140),hRegion("lower",70,100,90,200)).map { r ->
            r.copy(quad=QuadBox(r.quad.pts.map { p -> PointF(
                (p.x*kotlin.math.cos(angle)-p.y*kotlin.math.sin(angle)).toFloat()+100,
                (p.x*kotlin.math.sin(angle)+p.y*kotlin.math.cos(angle)).toFloat()+100) }.toTypedArray())) }
        assertEquals(2,TextRegionMerger.merge(lines).size)
    }


    /** 构造横排或竖排 QuadBox（支持浮点坐标，方向由 QuadBox 宽高比自动推导）。 */
    private fun hRegion(text: String, left: Int, top: Int, right: Int, bottom: Int): TextRegion =
        regionF(text, left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())

    private fun regionF(text: String, left: Float, top: Float, right: Float, bottom: Float): TextRegion {
        val quad = QuadBox(
            arrayOf(
                PointF(left, top),
                PointF(right, top),
                PointF(right, bottom),
                PointF(left, bottom)
            ),
            text = text
        )
        return TextRegion(quad, text = text)
    }

    /** 从合并组提取文字集合（去重，用于断言）。 */
    private fun textsOf(groups: List<com.moe.starflow.manga.types.TextRegionGroup>): List<Set<String>> =
        groups.map { it.texts.toSet() }

    /** 断言：没有任何一个合并组同时包含 a 和 b（即 a、b 未被合并到一起）。 */
    private fun assertNotMerged(groups: List<com.moe.starflow.manga.types.TextRegionGroup>, a: String, b: String) {
        for (g in groups) {
            val t = g.texts.joinToString("")
            assertFalse("不应合并 '$a' 和 '$b'（实际组内: $t）", t.contains(a) && t.contains(b))
        }
    }

    /** 断言：a 和 b 在同一个合并组内。 */
    private fun assertMerged(groups: List<com.moe.starflow.manga.types.TextRegionGroup>, a: String, b: String) {
        val merged = groups.any { g ->
            val t = g.texts.joinToString("")
            t.contains(a) && t.contains(b)
        }
        assertTrue("应合并 '$a' 和 '$b'，但未在同一组", merged)
    }

    /**
     * 场景 1：连续短行（对话），全部左对齐垂直紧邻 → 应合并成一大段。
     */
    @Test
    fun consecutiveShortLines_mergeIntoOne() {
        val regions = listOf(
            hRegion("老师，我们学校的", 0, 0, 300, 50),
            hRegion("布，有没有预调剂", 0, 50, 250, 100),
            hRegion("及时关注官网信息", 0, 100, 250, 150),
            hRegion("有没有调剂群?", 0, 150, 200, 200)
        )
        val groups = TextRegionMerger.merge(regions)
        // 4 行左对齐紧邻 → 应合并为 1 组
        assertEquals("连续短行应合并为 1 组", 1, groups.size)
    }

    /**
     * 场景 2：长短交替（用户报的交叉合并）。
     * [长][短][长][短] 垂直排列，左对齐。
     * 合法输出二选一：(a) 前两两 [长0+短1]/[长2+短3]，(b) 整块 4 行合并。
     * 非法输出（交叉）：长行们跳过中间短行互并、或短行们跳着互并。
     */
    @Test
    fun alternatingLongShort_noCrossMerge() {
        val regions = listOf(
            hRegion("老师我还想确认下咱们专业调剂", 0, 0, 500, 50),   // 长
            hRegion("硬性要求呢?", 0, 50, 150, 100),                  // 短
            hRegion("例如本科院校层次是否", 0, 100, 480, 150),        // 长
            hRegion("是否限制相关专业", 0, 150, 160, 200)             // 短
        )
        val groups = TextRegionMerger.merge(regions)

        // 硬约束 1：每个合并组在垂直阅读顺序上必须"连续"——不允许出现
        // 长1+长2 同组但短1 不在同组的"跳行交叉"。检查方式：任一组合并时，
        // 若含长1 与长2，则必须同时含短1（即不是跳着合并）。
        for (g in groups) {
            val t = g.texts.joinToString("")
            val hasL1 = t.contains("老师我还想确认下")
            val hasL2 = t.contains("例如本科院校层次")
            val hasS1 = t.contains("硬性要求呢?")
            if (hasL1 && hasL2) {
                assertTrue(
                    "交叉：长1与长2同组但跳过中间短1（组内: $t）",
                    hasS1
                )
            }
        }
        // 硬约束 2：垂直相邻的长行+短行必须合并（不能拆开相邻的一句话）
        assertMerged(groups, "老师我还想确认下", "硬性要求呢?")
        assertMerged(groups, "例如本科院校层次", "是否限制相关专业")
    }

    /**
     * 场景 3：两栏布局（水平分离）→ 不应合并。
     */
    @Test
    fun twoColumns_horizontallySeparated_notMerged() {
        val regions = listOf(
            hRegion("左栏第一行", 0, 0, 200, 50),
            hRegion("左栏第二行", 0, 50, 200, 100),
            hRegion("右栏第一行", 600, 0, 800, 50),
            hRegion("右栏第二行", 600, 50, 800, 100)
        )
        val groups = TextRegionMerger.merge(regions)
        // 左栏 2 行合并、右栏 2 行合并 → 2 组
        assertEquals("左右两栏应各自合并为 2 组", 2, groups.size)
        assertMerged(groups, "左栏第一行", "左栏第二行")
        assertMerged(groups, "右栏第一行", "右栏第二行")
    }

    /**
     * 场景 4：不同字号相邻 → 不应合并（字号比超出阈值）。
     */
    @Test
    fun differentFontSize_notMerged() {
        // 大字号（fontSize 由 QuadBox 高度推导，两行高差大）
        val regions = listOf(
            hRegion("大标题", 0, 0, 300, 80),
            hRegion("小正文", 0, 80, 200, 110)
        )
        val groups = TextRegionMerger.merge(regions)
        // 字号比 80/30 ≈ 2.67 > 2.0 → 不合并 → 2 组
        assertEquals("不同字号不应合并", 2, groups.size)
    }

    @Test
    fun fontSizeRatioAtBoundary_stillMergesAdjacentLines() {
        val groups = TextRegionMerger.merge(listOf(
            hRegion("较大文字", 0, 0, 400, 60),
            hRegion("较小文字", 0, 60, 400, 90)
        ))
        assertEquals("现有规则允许相差恰好 2 倍的紧邻文字", 1, groups.size)
    }

    @Test
    fun intermediateFontSizeCannotBridgeIncompatibleMembers() {
        val groups = TextRegionMerger.merge(listOf(
            hRegion("大文字", 0, 0, 400, 80),
            hRegion("中等文字", 0, 80, 400, 130),
            hRegion("小文字", 0, 130, 400, 160)
        ))
        assertNotMerged(groups, "大文字", "小文字")
        assertEquals("拆分不能丢失成员", 3, groups.sumOf { it.members.size })
        for (group in groups) {
            val sizes = group.members.map { it.quad.fontSize }
            assertTrue("整组也必须遵循字号比限制", sizes.max() / sizes.min() <= 2f)
        }
    }

    /**
     * 场景 5：远距离分离（垂直间隙大）→ 不合并。
     */
    @Test
    fun farVerticalGap_notMerged() {
        val regions = listOf(
            hRegion("第一段", 0, 0, 300, 50),
            hRegion("第二段", 0, 300, 300, 350)   // 间隙 250，远超 charSize*1
        )
        val groups = TextRegionMerger.merge(regions)
        assertEquals("垂直远距离不应合并", 2, groups.size)
    }

    /**
     * 场景 7：合并开关关闭时，每个 region 独立成组（表格/多栏场景）。
     * 即使相邻行也不合并。
     */
    @Test
    fun mergeDisabled_eachRegionIndependent() {
        // 模拟开关关闭：无法直接设 prefs（单测无 SharedPreferences），
        // 验证 mergeEnabled=false 时逻辑。通过反射设字段避免依赖 Android prefs。
        val field = TextRegionMerger::class.java.getDeclaredField("mergeEnabled")
        field.isAccessible = true
        val oldValue = field.getBoolean(TextRegionMerger)
        try {
            field.setBoolean(TextRegionMerger, false)
            val regions = listOf(
                hRegion("第一行", 0, 0, 200, 50),
                hRegion("第二行", 0, 50, 150, 100)   // 紧邻第一行，正常应合并
            )
            val groups = TextRegionMerger.merge(regions)
            assertEquals("开关关闭时相邻行不合并", 2, groups.size)
        } finally {
            field.setBoolean(TextRegionMerger, oldValue)
        }
    }

    @Test
    fun asterixPage9Bubble1_centeredShortLinesNestedInWideMiddleMergeAsOneParagraph() {
        val regions = listOf(
            regionF("LET ME DO THE", 90.6f, 29.8f, 277.7f, 64.1f),
            regionF("TALKING... YOU DON'T KNOW", 72.4f, 56.6f, 383.3f, 86.4f),
            regionF("THESE GAULS!", 110.2f, 79.0f, 283.7f, 113.3f)
        )
        val groups = TextRegionMerger.merge(regions)
        assertEquals("同一手写气泡三行应合并为 1 组", 1, groups.size)
        assertEquals(
            listOf("LET ME DO THE", "TALKING... YOU DON'T KNOW", "THESE GAULS!"),
            groups[0].texts
        )
    }

    @Test
    fun antiSkipOverBarrier_forbidsTopAndBottomSkippingOverIncompatibleMiddleLine() {
        val regions = listOf(
            regionF("top", 100f, 20f, 280f, 50f),
            regionF("BIG MIDDLE", 70f, 38f, 360f, 118f),
            regionF("bottom", 105f, 102f, 285f, 132f)
        )
        val groups = TextRegionMerger.merge(regions)
        assertNotMerged(groups, "top", "bottom")
        assertEquals("不可跳过不兼容中间框强行首尾直连", 3, groups.size)
    }

    @Test
    fun asterixPage9Bubble2And3_overlappingHandLetteredLinesStayMerged() {
        val bubble2 = listOf(
            regionF("NOW, BE CAREFUL!", 120f, 520f, 320f, 550f),
            regionF("ONE WORD OUT OF PLACE,", 90f, 544f, 345f, 574f),
            regionF("AND WE'LL BE FOR", 95f, 567f, 330f, 597f),
            regionF("IT!", 190f, 593f, 240f, 623f)
        )
        val g2 = TextRegionMerger.merge(bubble2)
        assertEquals("气泡2 四行应合并为 1 组", 1, g2.size)
        assertEquals(4, g2[0].texts.size)

        val bubble3 = listOf(
            regionF("TERRIBLY", 380f, 1005f, 500f, 1032f),
            regionF("SORRY TO DISTURB", 320f, 1028f, 565f, 1055f),
            regionF("YOU, CHIEF, BUT", 310f, 1052f, 550f, 1080f),
            regionF("WE'D LIKE TO PICK UP", 355f, 1075f, 605f, 1104f),
            regionF("A LITTLE BOY", 375f, 1098f, 558f, 1132f),
            regionF("WHO...", 410f, 1126f, 495f, 1154f)
        )
        val g3 = TextRegionMerger.merge(bubble3)
        assertEquals("气泡3 六行应合并为 1 组", 1, g3.size)
        assertEquals(
            listOf(
                "TERRIBLY",
                "SORRY TO DISTURB",
                "YOU, CHIEF, BUT",
                "WE'D LIKE TO PICK UP",
                "A LITTLE BOY",
                "WHO..."
            ),
            g3[0].texts
        )
    }

    @Test
    fun verticalTightOvalBubble_mergesWithoutMergingDistantLobe() {
        val lines = listOf(
            hRegion("v1", 200, 120, 232, 220),
            hRegion("v2", 166, 80, 198, 280),
            hRegion("v3", 130, 105, 162, 265),
            hRegion("v4", 95, 145, 127, 230)
        )
        val groups = TextRegionMerger.merge(lines, verticalDirection = TextDirection.VERTICAL_RL)
        assertEquals("竖排紧邻椭圆气泡四列应合并为 1 组", 1, groups.size)
        assertEquals(listOf("v1", "v2", "v3", "v4"), groups[0].texts)
    }

    @Test
    fun bubbleMaskAssist_mergesSameBubbleComponentAndSeparatesDistinctComponents() {
        val regions = listOf(
            hRegion("lineA", 60, 100, 240, 130),
            hRegion("lineB", 95, 150, 205, 180)
        )
        assertEquals("无气泡掩膜时宽间隙行保持分离", 2, TextRegionMerger.merge(regions).size)

        val w = 320
        val h = 240
        val sameMaskBytes = ByteArray(w * h)
        for (y in 90..190) {
            for (x in 40..270) {
                sameMaskBytes[y * w + x] = 1
            }
        }
        val mergedWithSame = TextRegionMerger.merge(
            regions,
            bubbleMask = BubbleMaskPage(width = w, height = h, mask = sameMaskBytes)
        )
        assertEquals("同一凸形 BubblePop 气泡内居中短行可辅助合并", 1, mergedWithSame.size)

        val splitMaskBytes = ByteArray(w * h)
        for (y in 90..135) {
            for (x in 40..270) splitMaskBytes[y * w + x] = 1
        }
        for (y in 145..190) {
            for (x in 40..270) splitMaskBytes[y * w + x] = 1
        }
        val separatedByMask = TextRegionMerger.merge(
            regions,
            bubbleMask = BubbleMaskPage(width = w, height = h, mask = splitMaskBytes)
        )
        assertEquals("不同 BubblePop 连通气泡保持独立", 2, separatedByMask.size)
    }

    @Test
    fun staggeredDoubleLobeVerticalBubble_separatesEvenWithConnectedBubbleMask() {
        // 复现用户截图中的双瓣连体竖排气泡：右上瓣两列 + 左下瓣两列，中缝紧邻但高度阶梯错位
        val regions = listOf(
            hRegion("お兄ちゃん", 190, 40, 218, 165),
            hRegion("今日はせっかち", 156, 42, 184, 175),
            hRegion("相当我慢", 116, 115, 144, 240),
            hRegion("してたんだ", 82, 120, 110, 242)
        )
        val w = 300
        val h = 290
        val peanutMask = ByteArray(w * h)
        // 右上瓣
        for (y in 30..185) for (x in 150..235) peanutMask[y * w + x] = 1
        // 左下瓣
        for (y in 105..255) for (x in 70..155) peanutMask[y * w + x] = 1
        val doubleLobeGroups = TextRegionMerger.merge(
            regions,
            verticalDirection = TextDirection.VERTICAL_RL,
            bubbleMask = BubbleMaskPage(w, h, peanutMask)
        )
        assertEquals(
            setOf(setOf("お兄ちゃん", "今日はせっかち"), setOf("相当我慢", "してたんだ")),
            textsOf(doubleLobeGroups).toSet()
        )

        // 即便整块掩膜为实心矩形（无凹腰），第一层阶梯错位拦截也应分离两瓣
        val solidMask = ByteArray(w * h)
        for (y in 30..255) for (x in 70..235) solidMask[y * w + x] = 1
        val rectGroups = TextRegionMerger.merge(
            regions,
            verticalDirection = TextDirection.VERTICAL_RL,
            bubbleMask = BubbleMaskPage(w, h, solidMask)
        )
        assertEquals(
            setOf(setOf("お兄ちゃん", "今日はせっかち"), setOf("相当我慢", "してたんだ")),
            textsOf(rectGroups).toSet()
        )
    }

    @Test
    fun pinchedDoubleLobeAlignedHeight_separatesByBubbleMaskWaist() {
        val regions = listOf(
            hRegion("right1", 180, 50, 210, 230),
            hRegion("right2", 140, 50, 170, 230),
            hRegion("left1", 90, 50, 120, 230),
            hRegion("left2", 50, 50, 80, 230)
        )
        val w = 260
        val h = 280
        val pinchedMask = ByteArray(w * h)
        for (y in 35..245) for (x in 135..225) pinchedMask[y * w + x] = 1
        for (y in 35..245) for (x in 35..125) pinchedMask[y * w + x] = 1
        // 中间腰部收窄至 44px（<< 两侧 211px 的 72%）
        for (y in 118..162) for (x in 126..134) pinchedMask[y * w + x] = 1

        val groups = TextRegionMerger.merge(
            regions,
            verticalDirection = TextDirection.VERTICAL_RL,
            bubbleMask = BubbleMaskPage(w, h, pinchedMask)
        )
        assertEquals(
            setOf(setOf("right1", "right2"), setOf("left1", "left2")),
            textsOf(groups).toSet()
        )
    }

    @Test
    fun zSteppedDoubleLobeWithoutPinch_separatesBySourceBarrierOrStagger() {
        // 两列字号 30，高 150，间隙 16px，微错位 20px 在凸形单泡内允许合并；
        // 但若真实图像中两列间存在双瓣气泡黑框隔线，SourceMergeBarrier 会稳定拆分为 2 组
        val regions = listOf(
            hRegion("upperRight", 132, 40, 162, 190),
            hRegion("lowerLeft", 86, 60, 116, 210)
        )
        val w = 240
        val h = 260
        val convexRectMask = ByteArray(w * h).also { arr ->
            for (y in 30..220) for (x in 76..172) arr[y * w + x] = 1
        }
        assertEquals(
            "凸形单泡内 0.67×字号微错位允许合并",
            1,
            TextRegionMerger.merge(
                regions,
                verticalDirection = TextDirection.VERTICAL_RL,
                bubbleMask = BubbleMaskPage(w, h, convexRectMask)
            ).size
        )

        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.WHITE)
        for (y in 40..210) {
            for (x in 123..126) bmp.setPixel(x, y, android.graphics.Color.BLACK)
        }
        try {
            val groups = TextRegionMerger.merge(
                regions,
                verticalDirection = TextDirection.VERTICAL_RL,
                source = bmp,
                bubbleMask = BubbleMaskPage(w, h, convexRectMask)
            )
            assertEquals("中缝存在气泡黑框线应稳定拆分为 2 组", 2, groups.size)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun offsetLobesOnRealPage243And236_remainSeparatedEvenWithConnectedBubbleMask() {
        val page243 = listOf(
            hRegion("right1", 866, 107, 913, 209),
            hRegion("right2", 832, 108, 877, 265),
            hRegion("left1", 757, 77, 801, 232),
            hRegion("left2", 722, 76, 765, 175),
            hRegion("left3", 686, 76, 730, 233),
            hRegion("left4", 652, 78, 694, 204)
        )
        val mask243 = ByteArray(1000 * 320).also { arr ->
            for (y in 60..280) for (x in 640..930) arr[y * 1000 + x] = 1
        }
        assertEquals(
            setOf(setOf("right1", "right2"), setOf("left1", "left2", "left3", "left4")),
            textsOf(TextRegionMerger.merge(page243, bubbleMask = BubbleMaskPage(1000, 320, mask243))).toSet()
        )

        val page236 = listOf(
            hRegion("short", 789, 67, 838, 221),
            hRegion("body1", 709, 151, 753, 306),
            hRegion("body2", 674, 149, 718, 305),
            hRegion("body3", 638, 150, 684, 280)
        )
        val mask236 = ByteArray(900 * 360).also { arr ->
            for (y in 55..320) for (x in 625..850) arr[y * 900 + x] = 1
        }
        assertEquals(
            setOf(setOf("short"), setOf("body1", "body2", "body3")),
            textsOf(TextRegionMerger.merge(page236, bubbleMask = BubbleMaskPage(900, 360, mask236))).toSet()
        )
    }

    @Test
    fun convexOvalBubbleWithShortCenteredLines_stillMergesWithBubbleMask() {
        val regions = listOf(
            hRegion("NOW, BE CAREFUL!", 120, 40, 320, 70),
            hRegion("ONE WORD OUT OF PLACE,", 90, 64, 345, 94),
            hRegion("AND WE'LL BE FOR", 95, 87, 330, 117),
            hRegion("IT!", 190, 113, 240, 143)
        )
        val w = 420
        val h = 190
        val ovalMask = ByteArray(w * h)
        val cx = 217f
        val cy = 91f
        val rx = 145f
        val ry = 66f
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dx = (x - cx) / rx
                val dy = (y - cy) / ry
                if (dx * dx + dy * dy <= 1f) ovalMask[y * w + x] = 1
            }
        }
        val groups = TextRegionMerger.merge(regions, bubbleMask = BubbleMaskPage(w, h, ovalMask))
        assertEquals("单瓣凸椭圆气泡内居中短行应保持合并", 1, groups.size)
        assertEquals(4, groups[0].texts.size)
    }

    @Test
    fun verticalFuriganaBetweenMainColumns_doesNotBlockMergeAndIsExcludedFromTexts() {
        // 复现《间谍过家家》第 4 页：振假名紧贴主列右侧，字号约为主列的 45%（fsRatio=2.2 > 2.0），
        // 夹在两主列之间把列距撑大到 26px，新逻辑应归附主列、补偿列距、合并主列、译文去重且保留擦除成员
        val regions = listOf(
            hRegion("情報部の人間ならば", 200, 50, 236, 320),   // 主列 1（fs=36）
            hRegion("じょうほうぶ", 238, 60, 253, 150),        // 右侧振假名（fs=15）
            hRegion("脳の怠惰を一瞬たりとも", 142, 55, 178, 350), // 主列 2（fs=36）
            hRegion("のうたいだ", 180, 62, 196, 175),          // 夹在主列 1 与主列 2 之间的振假名（fs=16）
            hRegion("許すな！", 100, 60, 136, 195)             // 主列 3（fs=36）
        )
        val groups = TextRegionMerger.merge(regions, verticalDirection = TextDirection.VERTICAL_RL)
        assertEquals("带振假名的三列竖排气泡应合并为 1 组", 1, groups.size)
        assertEquals(
            listOf("情報部の人間ならば", "脳の怠惰を一瞬たりとも", "許すな！"),
            groups[0].texts
        )
        assertEquals("所有 5 个原始框（含 2 个振假名）必须保留在 members 中供擦除", 5, groups[0].members.size)
        assertTrue("组字号应使用主列字号而非振假名字号", groups[0].fontSize >= 35f)
    }

    @Test
    fun verticalCollinearColumnSplitAndSquareTail_coalesceWithoutBubblePop() {
        // 复现竖排同列上下断裂 + 列尾单字误判横排（无 BubblePop 辅助）
        val regions = listOf(
            hRegion("情報部の", 200, 50, 234, 170),
            hRegion("人間ならば", 200, 186, 234, 310),
            hRegion("脳の怠惰を", 156, 54, 190, 240),
            hRegion("な", 154, 252, 192, 282) // 宽 38 高 30 → 误判为横排的列尾短字
        )
        val groups = TextRegionMerger.merge(regions, verticalDirection = TextDirection.VERTICAL_RL)
        assertEquals("同列断裂与列尾单字应合并为 1 组", 1, groups.size)
        assertEquals(4, groups[0].texts.size)
    }

    @Test
    fun noBubblePopMode_cleanUniformCorridorMergesCenteredLineAndSeparatesColorJumpSeam() {
        // 复现无 BubblePop（不擦除模式）：
        // 1) 同一纯白气泡内居中末行 MAKE ANY MOVE（稍宽行距 22px, fs=30, normGap=0.73）经同底无墙走廊成功合并
        // 2) 黄底旁白框紧贴下方白底 Capitol!（间隙仅 1px）经紧缝底色突变硬拦截分离
        val w = 420
        val h = 360
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.WHITE)
        val yellow = android.graphics.Color.rgb(253, 233, 126)
        for (y in 200..260) {
            for (x in 30..240) {
                bmp.setPixel(x, y, yellow)
            }
        }
        try {
            val regions = listOf(
                hRegion("WATCHED. THEY WON'T", 60, 40, 340, 70),
                hRegion("MAKE ANY MOVE", 110, 92, 290, 122),
                hRegion("FORBEAR TO CHEER", 40, 226, 220, 258),
                hRegion("Capitol!", 60, 259, 190, 291) // 紧缝 1px，上黄下白
            )
            val groups = TextRegionMerger.merge(regions, source = bmp, bubbleMask = null)
            assertMerged(groups, "WATCHED. THEY WON'T", "MAKE ANY MOVE")
            assertNotMerged(groups, "FORBEAR TO CHEER", "Capitol!")
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun singleBubbleMaskWithDarkInkHole_doesNotFalseSplitByLobeWaist() {
        // 复现第 11/23 页：BubblePop 单瓣大泡内有粗黑字空洞，网格填洞后不得再触发 bubble lobe split 误拆
        val w = 320
        val h = 260
        val mask = ByteArray(w * h)
        for (y in 30..230) {
            for (x in 40..280) {
                mask[y * w + x] = 1
            }
        }
        // 在气泡中部两列之间挖一个粗黑字空洞（原本会把截面拦腰切断触发假缩腰）
        for (y in 90..170) {
            for (x in 150..168) {
                mask[y * w + x] = 0
            }
        }
        val regions = listOf(
            hRegion("膨らんでて", 172, 60, 206, 200),
            hRegion("さ…触りたい！", 118, 72, 152, 212)
        )
        val groups = TextRegionMerger.merge(
            regions,
            verticalDirection = TextDirection.VERTICAL_RL,
            bubbleMask = BubbleMaskPage(w, h, mask)
        )
        assertEquals("泡内黑字空洞填实后，同单瓣相邻列不得被误拆", 1, groups.size)
    }

    @Test
    fun horizontalSmallEnglishLineAboveShout_isNeverTreatedAsFurigana() {
        val regions = listOf(
            hRegion("HEY!", 120, 40, 200, 62),    // 较小英文行（fs=22）
            hRegion("STOP RIGHT THERE", 80, 66, 320, 108) // 较大喊叫行（fs=42）
        )
        val groups = TextRegionMerger.merge(regions)
        assertEquals("横排小英文行绝不能被当成振假名删字", 1, groups.size)
        assertEquals(listOf("HEY!", "STOP RIGHT THERE"), groups[0].texts)
    }

    @Test
    fun slightlyTiltedHandLetteredBubbleWithModerateHeightJitter_staysMerged() {
        // 复现 asterix_p19 WE'RE/NOT/NUTS!：检测框 4° 微倾斜 + 27% 高度抖动（15.4px vs 19.6px）
        val rad = Math.toRadians(4.0)
        fun tilted(text: String, l: Float, t: Float, r: Float, b: Float): TextRegion {
            val pts = arrayOf(PointF(l, t), PointF(r, t), PointF(r, b), PointF(l, b)).map { p ->
                PointF(
                    (p.x * kotlin.math.cos(rad) - p.y * kotlin.math.sin(rad)).toFloat(),
                    (p.x * kotlin.math.sin(rad) + p.y * kotlin.math.cos(rad)).toFloat()
                )
            }.toTypedArray()
            return TextRegion(QuadBox(pts, text = text), text = text)
        }
        val regions = listOf(
            tilted("WE'RE", 174f, 652f, 214f, 670f),
            tilted("NOT", 178f, 666f, 209f, 681f),
            tilted("NUTS!", 175f, 675f, 222f, 698f)
        )
        val groups = TextRegionMerger.merge(regions)
        assertEquals("微倾斜手写气泡三行不应被 TILTED_FS_DIFF_MAX 拆开", 1, groups.size)
        assertEquals(3, groups[0].texts.size)
    }

    @Test
    fun verticalFuriganaWithUnclipOverlapAndMisreadDigits_attachesCleanlyWithoutSplittingBubble() {
        // 复现间谍过家家 140 话第 4 页：
        // 1) DBNet unclip 1.6x 造成短假名宽度膨胀到 0.68x 宿主宽且左沿压进宿主右沿（あいて/あく/たお）；
        // 2) 极小竖排振假名被 OCR 误识为纯数字 "210"；
        // 所有振假名均应归附对应主列（保留在 members 供擦除，剔除出 texts 防翻译污染），主泡完整合为 1 组。
        val regions = listOf(
            hRegion("我々の仕事は", 113, 48, 142, 171),
            hRegion("われわれ", 134, 51, 150, 95),
            hRegion("相手を悪と決めつけて", 83, 49, 117, 254),
            hRegion("あいて", 106, 59, 122, 99),
            hRegion("あく", 109, 120, 119, 139),
            hRegion("討ち倒すことじゃない", 59, 51, 84, 251),
            hRegion("たお", 77, 86, 94, 115)
        )
        val groups = TextRegionMerger.merge(regions, verticalDirection = TextDirection.VERTICAL_RL)
        assertEquals("主列与归附振假名应完整合并为 1 组", 1, groups.size)
        assertEquals(
            listOf("我々の仕事は", "相手を悪と決めつけて", "討ち倒すことじゃない"),
            groups[0].texts
        )
        assertEquals("全部 7 个框（含 4 个振假名）均须保留在 members 供完整擦除", 7, groups[0].members.size)

        // 误识为 "210" 的竖排振假名夹在两主列之间时，也不得阻断合并或泄漏进译文
        val digitsRubyRegions = listOf(
            hRegion("実際に何を語り", 645, 418, 670, 551),
            hRegion("何を行ったのか", 619, 419, 644, 543),
            hRegion("210", 638, 451, 651, 477)
        )
        val digitGroups = TextRegionMerger.merge(digitsRubyRegions, verticalDirection = TextDirection.VERTICAL_RL)
        assertEquals("误识为数字的竖排振假名不得拆开主泡", 1, digitGroups.size)
        assertEquals(listOf("実際に何を語り", "何を行ったのか"), digitGroups[0].texts)
        assertEquals(3, digitGroups[0].members.size)
    }

    @Test
    fun kanjiMainColumnSlightlyNarrowerThanNeighborAndHostingOwnRuby_isNeverSwallowedAsRuby() {
        // 复现实机间谍过家家 P04 左上角：「我々の仕事は」(w=27, h=123) 略窄于左邻「相手を悪と決めつけて」(w=37, h=204)，
        // 且自身右侧挂着「われわれ」(w=18)；绝不能把正文列「我々の仕事は」误吞成左邻振假名。
        val regions = listOf(
            hRegion("我々の仕事は", 114, 48, 141, 171),
            hRegion("われわれ", 132, 49, 150, 95),
            hRegion("相手を悪と決めつけて", 80, 45, 117, 255),
            hRegion("討ち倒すことじゃない", 56, 48, 82, 252)
        )
        val groups = TextRegionMerger.merge(regions, verticalDirection = TextDirection.VERTICAL_RL)
        assertEquals("正文主列不得被误吞，整泡应合为 1 组", 1, groups.size)
        assertEquals(
            listOf("我々の仕事は", "相手を悪と決めつけて", "討ち倒すことじゃない"),
            groups[0].texts
        )
        assertEquals(4, groups[0].members.size)
    }

    @Test
    fun distinctBubblePopComponents_neverMergeAcrossPanelGutterAndKeepShortFlanksInSameBubble() {
        // 复现间谍过家家 P03「地獄耳！」：
        // 左侧气泡分量 (x=280..344) 与右侧思考泡分量 (x=352..440) 中间隔分镜缝隙；
        // 「地獄耳！」位于右侧分量，绝不得跨泡并入左侧，且应随同泡短侧列归回右侧思考泡。
        val w = 480
        val h = 500
        val mask = ByteArray(w * h)
        for (y in 210..480) for (x in 280..344) mask[y * w + x] = 1
        for (y in 260..430) for (x in 352..440) mask[y * w + x] = 1
        val bp = BubbleMaskPage(w, h, mask)

        val regions = listOf(
            hRegion("いつもと違う行動には", 312, 233, 337, 415),
            hRegion("ちが", 331, 310, 344, 330),
            hRegion("何か重大な理由があるはずだ", 287, 231, 312, 469),
            hRegion("地獄耳！", 353, 314, 381, 395),
            hRegion("さっきの会話…！", 379, 275, 407, 416),
            hRegion("ボクの", 404, 275, 433, 336)
        )
        val groups = TextRegionMerger.merge(
            regions,
            verticalDirection = TextDirection.VERTICAL_RL,
            bubbleMask = bp
        )
        assertEquals("左右两个气泡应严格分为 2 组", 2, groups.size)
        val rightGroup = groups.first { it.texts.any { t -> t.contains("ボクの") } }
        val leftGroup = groups.first { it.texts.any { t -> t.contains("いつもと違う") } }
        assertTrue("「地獄耳！」应归入右侧思考泡", rightGroup.texts.any { it.contains("地獄耳") })
        assertTrue("「地獄耳！」绝不得跨分镜并入左侧气泡", leftGroup.texts.none { it.contains("地獄耳") })
    }

    @Test
    fun multiLobeBubbleSameHeightHorizontalParagraphs_doNotWeldAcrossColumns() {
        // 复现实机图 3/4：连体多瓣白泡内左瓣 CAN I / SIT / DOWN / NOW...? 与中瓣 IS / THIS / GOOD / ..?
        // 的 CAN I 与 GOOD 处于同一水平高度且横向间距很窄；无论有无 BubblePop 均不得把 CAN I 焊入 GOOD。
        val regions = listOf(
            hRegion("I-", 1063, 143, 1113, 190),
            hRegion("IS", 1018, 166, 1052, 192),
            hRegion("THIS", 1008, 194, 1062, 218),
            hRegion("GOOD", 1006, 220, 1068, 246),
            hRegion("..?", 1020, 248, 1054, 268),
            hRegion("CAN I", 916, 218, 994, 246),
            hRegion("SIT", 930, 248, 980, 272),
            hRegion("DOWN", 920, 274, 990, 298),
            hRegion("NOW...?", 908, 300, 998, 324)
        )

        // 1) 无 BubblePop 模式：依靠并行双列段落结构防护拦截
        val noBpGroups = TextRegionMerger.merge(regions)
        val canIGroupNoBp = noBpGroups.first { it.texts.any { t -> t.contains("CAN I") } }
        val goodGroupNoBp = noBpGroups.first { it.texts.any { t -> t.contains("GOOD") } }
        assertTrue("无 BP 时 CAN I 应与 SIT/DOWN/NOW...? 同组", canIGroupNoBp.texts.any { it.contains("SIT") })
        assertTrue("无 BP 时 CAN I 绝不得并入 IS/THIS/GOOD", goodGroupNoBp.texts.none { it.contains("CAN I") })

        // 2) 有 BubblePop 连体双瓣掩膜：左瓣与中瓣在 x=995..1006 处存在上下双侧凹腰
        val w = 1200
        val h = 420
        val mask = ByteArray(w * h)
        for (y in 120..370) for (x in 885..998) mask[y * w + x] = 1
        for (y in 110..295) for (x in 1002..1125) mask[y * w + x] = 1
        for (y in 175..260) for (x in 995..1006) mask[y * w + x] = 1 // 缩腰瓶颈
        val bp = BubbleMaskPage(w, h, mask)

        val bpGroups = TextRegionMerger.merge(regions, bubbleMask = bp)
        val canIGroupBp = bpGroups.first { it.texts.any { t -> t.contains("CAN I") } }
        val goodGroupBp = bpGroups.first { it.texts.any { t -> t.contains("GOOD") } }
        assertTrue("有 BP 时 CAN I 应与 SIT/DOWN/NOW...? 同组", canIGroupBp.texts.any { it.contains("SIT") })
        assertTrue("有 BP 时 CAN I 绝不得并入 IS/THIS/GOOD", goodGroupBp.texts.none { it.contains("CAN I") })

        // 3) 正向对照：同一段落内单行断裂的两段（下有跨两段的整行）仍应正常续接并合为 1 组
        val brokenLine = listOf(
            hRegion("DON'T", 100, 100, 175, 126),
            hRegion("STOP", 183, 101, 248, 126),
            hRegion("ME NOW PLEASE", 104, 130, 246, 156)
        )
        val brokenGroups = TextRegionMerger.merge(brokenLine)
        assertEquals("正常段落内的单行断裂仍须合并为 1 组", 1, brokenGroups.size)
    }

    @Test
    fun horizontalTightLinesWithOpenRimNotchInBubbleMask_stayMerged() {
        // 复现 Asterix P33/P34 紧行手写气泡：末行与前两行上下重叠，气泡掩膜在行间存在通向右侧外部的未封闭缺口
        // （网格填洞无法填回）；spanA/spanB 均有效，但间隙探针在缺口处返回 null，应视为“证据不足”而非双瓣分离。
        val w = 360
        val h = 240
        val mask = ByteArray(w * h)
        for (y in 40..195) {
            for (x in 55..305) {
                mask[y * w + x] = 1
            }
        }
        // 从气泡右侧外部切入到第 2/3 行交界中段的未封闭字迹/边界缺口（连向外部背景，无法被内部填洞补平）
        for (y in 115..123) {
            for (x in 168..305) {
                mask[y * w + x] = 0
            }
        }
        val regions = listOf(
            hRegion("AY, AY, AY!", 90, 58, 270, 100),
            hRegion("AND NO SPARE", 82, 85, 280, 127),
            hRegion("WHEEL EITHER!", 80, 108, 271, 153)
        )
        val groups = TextRegionMerger.merge(regions, bubbleMask = BubbleMaskPage(w, h, mask))
        assertEquals("通向泡边的未封闭缺口不应误判为双瓣分离", 1, groups.size)
        assertEquals(listOf("AY, AY, AY!", "AND NO SPARE", "WHEEL EITHER!"), groups[0].texts)
    }

    @Test
    fun horizontalTightLinesWithLowVoteRimFragment_doNotFalseRejectAsDistinctBubbles() {
        // 复现半透明/遮挡气泡边缘碎片：前两行位于主气泡分量，末行主体落出掩膜、仅 2 个采样点碰到独立碎片；
        // 低于 MIN_LABEL_VOTES(3/9) 的边缘碎片应归为“未知”(0)，不再触发 distinctBubbles 硬否决。
        val w = 420
        val h = 260
        val mask = ByteArray(w * h)
        // 主气泡仅覆盖前两行（y=35..128，不覆盖末行的 y=131/149/166 采样点）
        for (y in 35..128) {
            for (x in 75..345) {
                mask[y * w + x] = 1
            }
        }
        // 末行右下侧仅擦到一个独立碎片（精准命中 (236,166) 与 (315,166) 共 2/9 票）
        for (y in 160..190) {
            for (x in 225..330) {
                mask[y * w + x] = 1
            }
        }
        val regions = listOf(
            hRegion("I'M SLOWLY", 138, 61, 337, 114),
            hRegion("LOSING MY", 138, 92, 337, 145),
            hRegion("CONSCIOUSNESS...", 78, 114, 394, 184)
        )
        val groups = TextRegionMerger.merge(regions, bubbleMask = BubbleMaskPage(w, h, mask))
        assertEquals("仅占 2/9 票的边缘碎片不应拆开同一气泡的末行", 1, groups.size)
        assertEquals(listOf("I'M SLOWLY", "LOSING MY", "CONSCIOUSNESS..."), groups[0].texts)
    }

    @Test
    fun horizontalTightLinesWithSingleSlicePinchNoise_doNotFalseSplit() {
        // 单一网格切片上的尖刺噪点（仅 1 个切片变窄，相邻切片正常）不得触发分瓣误切
        val w = 360
        val h = 240
        val mask = ByteArray(w * h)
        for (y in 35..205) {
            for (x in 55..305) {
                mask[y * w + x] = 1
            }
        }
        // 在 y=118 仅 1px 宽的切片上人为制造双侧深凹（宽度仅 60px < 0.45 * 250px）
        for (x in 55..149) mask[118 * w + x] = 0
        for (x in 211..305) mask[118 * w + x] = 0
        val regions = listOf(
            hRegion("HE MAY BE", 90, 50, 270, 85),
            hRegion("SEEN THAT FACE", 86, 78, 274, 113),
            hRegion("SOMEWHERE BEFORE", 80, 122, 280, 163)
        )
        val groups = TextRegionMerger.merge(regions, bubbleMask = BubbleMaskPage(w, h, mask))
        assertEquals("单个切片的缩腰噪点不应拆开同一气泡", 1, groups.size)
        assertEquals(3, groups[0].texts.size)
    }

    @Test
    fun collinearFragmentsWithOpenNotchBetweenThem_stillCoalesce() {
        // 同行断裂片段之间存在通向泡顶的未封闭缺口（无真实双侧缩腰），同轴续接不应因探针返回 null 而被误拦
        val w = 380
        val h = 220
        val mask = ByteArray(w * h)
        for (y in 35..185) {
            for (x in 40..340) {
                mask[y * w + x] = 1
            }
        }
        // 从气泡上缘切入到两段水平间隙的窄缺口
        for (y in 35..125) {
            for (x in 176..182) {
                mask[y * w + x] = 0
            }
        }
        val regions = listOf(
            hRegion("DON'T", 100, 96, 174, 126),
            hRegion("STOP", 184, 96, 250, 126)
        )
        val groups = TextRegionMerger.merge(regions, bubbleMask = BubbleMaskPage(w, h, mask))
        assertEquals("同轴断裂间隙遇到未封闭边缘缺口时仍应正常续接", 1, groups.size)
        assertEquals(listOf("DON'T", "STOP"), groups[0].texts)
    }

    @Test
    fun offCenterBridgedDoubleLobeBubble_stillSplitsIntoTwoGroups() {
        // 连体双瓣的狭窄桥接偏离两列中心连线 mSeed（甚至落在两列投影交集之外）：
        // 只要是非重叠间隙，走廊扫描应识别到偏移细腰或空走廊，避免双瓣被误焊成 1 组。
        val w = 360
        val h = 300
        val regions = listOf(
            hRegion("右列一", 171, 60, 201, 200),
            hRegion("左列一", 125, 60, 155, 200)
        )

        // 0) 正向对照：完整单瓣无凹腰时应合并为 1 组
        val singleMask = ByteArray(w * h)
        for (y in 30..260) for (x in 60..266) singleMask[y * w + x] = 1
        val mergedSingle = TextRegionMerger.merge(
            regions,
            verticalDirection = TextDirection.VERTICAL_RL,
            bubbleMask = BubbleMaskPage(w, h, singleMask)
        )
        assertEquals("无凹腰单瓣对照组应合并为 1 组", 1, mergedSingle.size)

        // 1) 桥接偏移到下端 (y=185..215)，远离 mSeed=130 但仍在两瓣之间形成双侧缩腰
        val offCenterBridgeMask = ByteArray(w * h)
        for (y in 30..260) {
            for (x in 60..158) offCenterBridgeMask[y * w + x] = 1
            for (x in 168..266) offCenterBridgeMask[y * w + x] = 1
        }
        for (y in 185..215) for (x in 159..167) offCenterBridgeMask[y * w + x] = 1
        val splitOffCenter = TextRegionMerger.merge(
            regions,
            verticalDirection = TextDirection.VERTICAL_RL,
            bubbleMask = BubbleMaskPage(w, h, offCenterBridgeMask)
        )
        assertEquals("偏移桥接的连体双瓣应保持拆分为 2 组", 2, splitOffCenter.size)

        // 2) 桥接完全落在两列文本投影交集 [60, 200] 之外 (y=230..255)，两列走廊内无气泡像素
        val outsideCorridorBridgeMask = ByteArray(w * h)
        for (y in 30..260) {
            for (x in 60..158) outsideCorridorBridgeMask[y * w + x] = 1
            for (x in 168..266) outsideCorridorBridgeMask[y * w + x] = 1
        }
        for (y in 230..255) for (x in 159..167) outsideCorridorBridgeMask[y * w + x] = 1
        val splitOutside = TextRegionMerger.merge(
            regions,
            verticalDirection = TextDirection.VERTICAL_RL,
            bubbleMask = BubbleMaskPage(w, h, outsideCorridorBridgeMask)
        )
        assertEquals("桥接位于文本走廊之外的连体双瓣也应拆分为 2 组", 2, splitOutside.size)
    }

    @Test
    fun overlappingLinesWithDeepSingleSidedRimNotch_stayMergedMonotonically() {
        // 紧贴重叠行遇到单侧边缘深缺口（无论缺口停在 mSeed 之前还是切过 mSeed）都不得触发假分瓣，保持单调一致
        val w = 360
        val h = 240
        val regions = listOf(
            hRegion("LINE ONE", 85, 65, 275, 108),
            hRegion("LINE TWO", 85, 98, 275, 141)
        )
        for (notchLeft in listOf(183, 165)) {
            val mask = ByteArray(w * h)
            for (y in 40..195) for (x in 55..305) mask[y * w + x] = 1
            for (y in 96..112) for (x in notchLeft..305) mask[y * w + x] = 0
            val groups = TextRegionMerger.merge(regions, bubbleMask = BubbleMaskPage(w, h, mask))
            assertEquals("单侧深缺口 (notchLeft=$notchLeft) 在重叠行上不应误拆", 1, groups.size)
        }
    }

    @Test
    fun narrowGapAndTiltedSingleSlicePinchNoise_doNotFalseSplit_whileTwoSlicePinchSplits() {
        val w = 360
        val h = 240
        // 1) 极窄间隙（2px，触发 4 步过采样）中仅 1 个网格行出现双侧缩腰噪点 → 不得误拆
        val singleRowNoiseMask = ByteArray(w * h)
        for (y in 35..205) for (x in 55..305) singleRowNoiseMask[y * w + x] = 1
        for (x in 55..155) singleRowNoiseMask[115 * w + x] = 0
        for (x in 205..305) singleRowNoiseMask[115 * w + x] = 0
        val narrowGapRegions = listOf(
            hRegion("FIRST LINE", 85, 75, 275, 114),
            hRegion("SECOND LINE", 85, 116, 275, 155)
        )
        val narrowMerged = TextRegionMerger.merge(narrowGapRegions, bubbleMask = BubbleMaskPage(w, h, singleRowNoiseMask))
        assertEquals("极窄间隙过采样命中同一网格行 1 次噪点时不应误拆", 1, narrowMerged.size)

        // 2) 5° 倾斜框遇到单行缩腰噪点 → 按实际网格坐标去重后同样不应误拆
        val rad = Math.toRadians(5.0)
        val cx = 180f
        val cy = 115f
        fun tilted(text: String, l: Float, t: Float, r: Float, b: Float): TextRegion {
            val pts = arrayOf(PointF(l, t), PointF(r, t), PointF(r, b), PointF(l, b)).map { p ->
                val dx = p.x - cx
                val dy = p.y - cy
                PointF(
                    (cx + dx * kotlin.math.cos(rad) - dy * kotlin.math.sin(rad)).toFloat(),
                    (cy + dx * kotlin.math.sin(rad) + dy * kotlin.math.cos(rad)).toFloat()
                )
            }.toTypedArray()
            return TextRegion(QuadBox(pts, text = text), text = text)
        }
        val tiltedRegions = listOf(
            tilted("TILT ONE", 90f, 75f, 270f, 113f),
            tilted("TILT TWO", 90f, 117f, 270f, 155f)
        )
        val tiltedMerged = TextRegionMerger.merge(tiltedRegions, bubbleMask = BubbleMaskPage(w, h, singleRowNoiseMask))
        assertEquals("轻微倾斜气泡遇到单网格行噪点不应误拆", 1, tiltedMerged.size)

        // 3) 正向对照：连续 2 个独立网格行出现真实双侧缩腰 → 应正确拆分为 2 组
        val twoRowPinchMask = ByteArray(w * h)
        for (y in 35..205) for (x in 55..305) twoRowPinchMask[y * w + x] = 1
        for (y in 114..115) {
            for (x in 55..155) twoRowPinchMask[y * w + x] = 0
            for (x in 205..305) twoRowPinchMask[y * w + x] = 0
        }
        val twoRowRegions = listOf(
            hRegion("UPPER LOBE", 85, 72, 275, 112),
            hRegion("LOWER LOBE", 85, 118, 275, 158)
        )
        val splitGroups = TextRegionMerger.merge(twoRowRegions, bubbleMask = BubbleMaskPage(w, h, twoRowPinchMask))
        assertEquals("连续 2 个独立网格行同时双侧缩腰应拆分为 2 组", 2, splitGroups.size)
    }

    @Test
    fun tieVoteBubbleMaskMember_isTreatedAsUnknownAndDoesNotVetoMerge() {
        // 成员 9 点采样在两个分量上恰好 3 vs 3 平票（无严格领先者）时必须归 0（未知），不得触发 distinctBubbles 误否决
        val w = 360
        val h = 240
        val mask = ByteArray(w * h)
        // 分量 A 覆盖首行全部与次行上排 3 个采样点 (y=113.4)
        for (y in 40..120) for (x in 60..300) mask[y * w + x] = 1
        // 分量 B 覆盖次行下排 3 个采样点 (y=138.6)，中间行 y=126 留空形成 3 vs 3 平票
        for (y in 132..195) for (x in 60..300) mask[y * w + x] = 1
        val regions = listOf(
            hRegion("TOP LINE", 100, 60, 260, 96),
            hRegion("BOT LINE", 100, 108, 260, 144)
        )
        val groups = TextRegionMerger.merge(regions, bubbleMask = BubbleMaskPage(w, h, mask))
        assertEquals("3 vs 3 平票成员应归为未知，不得误判为跨泡而拆开", 1, groups.size)
        assertEquals(listOf("TOP LINE", "BOT LINE"), groups[0].texts)
    }

    @Test
    fun boldLargeShoutBubbleWithThickStrokesAtProbeColumns_doesNotFalseSplitOnTightSeam() {
        // 复现 P25 (page=24) 粗体大字吼叫气泡 (fs=53..68, overlapY=9..14 <= minH/4)：
        // 粗体字母单根笔画宽达 10-12px，1px×6px 细针直接扎进黑墨水误报“异色背景突变”；
        // 拓宽局部背景采样窗口后必须稳定拿到白纸底色、保持整泡合并，同时异色黄框紧贴白泡仍正常分离。
        val w = 480
        val h = 240
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.WHITE)
        val ink = android.graphics.Color.rgb(18, 18, 18)
        // 在上行 5 个探针列 (low=40, high=420 → fixed=103,166,230,293,356) 精确画 12px 宽的粗黑字母竖笔
        val low = 40
        val high = 420
        for (probe in 1..5) {
            val fx = low + (high - low) * probe / 6
            for (x in (fx - 5)..(fx + 5)) {
                for (y in 42..96) bmp.setPixel(x, y, ink)
            }
        }
        val boldShout = listOf(
            hRegion("WE'VE BEEN CRAWLING", 40, 40, 420, 100),
            hRegion("ALONG LIKE THIS", 40, 88, 420, 148),
        )
        try {
            val groups = TextRegionMerger.merge(boldShout, source = bmp)
            assertEquals("粗体大字吼叫气泡不得因探针落入粗笔画而被拆开", 1, groups.size)
            assertEquals(listOf("WE'VE BEEN CRAWLING", "ALONG LIKE THIS"), groups[0].texts)
        } finally {
            bmp.recycle()
        }

        // 正向对照：真实黄底旁白框紧贴白底气泡（同紧缝重叠），异色背景拦截仍须生效
        val bmpColor = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        bmpColor.eraseColor(android.graphics.Color.WHITE)
        val yellow = android.graphics.Color.rgb(245, 232, 156)
        for (y in 20..92) for (x in 40..420) bmpColor.setPixel(x, y, yellow)
        try {
            val colorGroups = TextRegionMerger.merge(boldShout, source = bmpColor)
            assertEquals("黄底旁白框紧贴白底气泡时仍须按异色背景拆分", 2, colorGroups.size)
        } finally {
            bmpColor.recycle()
        }
    }

    @Test
    fun tiltedVerticalColumnWithRightSideFurigana_attachesBothRubiesAndExcludesFromTexts() {
        // 复现《间谍过家家》140话 P20 左下角：倾斜 -5° 的竖排大字「薬草が繫ぐ家族の絆」右侧贴着
        // 「やくそうつな」「かぞく」两段振假名。旧实现用轴对齐 AABB 导致长竖列右沿虚胖 20px、把两段振假名全拒掉；
        // 按宿主倾角投影后，两段振假名必须归附为主列成员（保留擦除几何）且从译文 texts 剔除，绝不再叠译三遍。
        val rad = Math.toRadians(-5.0)
        val cx = 70f
        val cy = 1070f
        fun tiltedV(text: String, l: Float, t: Float, r: Float, b: Float): TextRegion {
            val pts = arrayOf(PointF(l, t), PointF(r, t), PointF(r, b), PointF(l, b)).map { p ->
                val dx = p.x - cx
                val dy = p.y - cy
                PointF(
                    (cx + dx * kotlin.math.cos(rad) - dy * kotlin.math.sin(rad)).toFloat(),
                    (cy + dx * kotlin.math.sin(rad) + dy * kotlin.math.cos(rad)).toFloat()
                )
            }.toTypedArray()
            return TextRegion(QuadBox(pts, text = text), text = text)
        }

        val regions = listOf(
            tiltedV("薬草が繫ぐ家族の絆", 45f, 954f, 95f, 1186f), // 宽 50 高 232，倾角 -5°
            tiltedV("やくそうつな", 92f, 958f, 112f, 1058f),     // 上半右侧振假名（轻度 unclip 重叠 3px）
            tiltedV("かぞく", 93f, 1074f, 115f, 1134f),          // 下半右侧振假名
        )
        val groups = TextRegionMerger.merge(regions)
        assertEquals("倾斜竖排主列与右侧两段振假名必须合为 1 组", 1, groups.size)
        assertEquals("振假名必须从译文列表剔除，仅保留主文", listOf("薬草が繫ぐ家族の絆"), groups[0].texts)
        assertEquals("擦除成员必须保留主列与两段振假名共 3 框", 3, groups[0].members.size)
    }
}
