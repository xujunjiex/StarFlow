package com.moe.starflow.manga.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import com.moe.starflow.manga.merge.TextRegionMerger
import com.moe.starflow.manga.types.QuadBox
import com.moe.starflow.manga.types.TextRegion
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LongStripSlicerTest {

    private fun box(l: Float, t: Float, r: Float, b: Float): FloatArray =
        floatArrayOf(l, t, r, t, r, b, l, b)

    private fun fillBusyContentBand(bmp: Bitmap, top: Int, bottom: Int) {
        val w = bmp.width
        val rowA = IntArray(w) { x ->
            if (x in (w / 4)..(w * 3 / 4)) Color.rgb(180, 40, 40) else Color.rgb(30, 30, 30)
        }
        val rowB = IntArray(w) { x ->
            if (x in (w / 4)..(w * 3 / 4)) Color.rgb(40, 120, 200) else Color.rgb(245, 245, 245)
        }
        for (y in top until bottom) {
            bmp.setPixels(if (y % 4 < 2) rowA else rowB, 0, w, 0, y, w, 1)
        }
    }

    private fun fillSolidBand(bmp: Bitmap, top: Int, bottom: Int, color: Int) {
        val w = bmp.width
        val row = IntArray(w) { color }
        for (y in top until bottom) {
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    @Test
    fun shouldSlice_onlyTriggersWhenLongStripCrushesHorizontalResolution() {
        // 普通单页漫画、欧漫、常规手机全屏截图与小竖框均不触发
        assertFalse("日漫单页 1280x1807 不应切片", LongStripSlicer.shouldSlice(1280, 1807, 1200))
        assertFalse("Asterix 1650x2142 不应切片", LongStripSlicer.shouldSlice(1650, 2142, 1200))
        assertFalse("手机全屏 1080x2400 缩放后宽 540>=512 不应切片", LongStripSlicer.shouldSlice(1080, 2400, 1200))
        assertFalse("小竖框 200x900 未超 limitSideLen 不应切片", LongStripSlicer.shouldSlice(200, 900, 1200))

        // 韩漫/超长条漫应触发
        assertTrue("短条漫 720x4666 缩放后宽仅 185 应触发切片", LongStripSlicer.shouldSlice(720, 4666, 1200))
        assertTrue("超长条漫 720x15000 应触发切片", LongStripSlicer.shouldSlice(720, 15000, 1200))
        assertTrue("宽 800 长 3600 条漫应触发切片", LongStripSlicer.shouldSlice(800, 3600, 1200))

        // 窄图轻度压缩与 min 模式分支
        assertFalse("窄图 480x1201 几乎无缩放损失不应切片", LongStripSlicer.shouldSlice(480, 1201, 1200, "max"))
        assertFalse("min 模式 800x2000 缩放后宽 819 不低于阈值不应切片", LongStripSlicer.shouldSlice(800, 2000, 1200, "min"))
        assertTrue("min 模式 720x4666 被 2048 封顶压至宽 316 应触发切片", LongStripSlicer.shouldSlice(720, 4666, 1200, "min"))
    }

    @Test
    fun plan_cutsAtPureWhiteBlackAndColoredBlankBandsWithoutOverlap() {
        // 宽 600、高 3400（targetH = 960），在 y=940..1020（纯白）、y=1940..2020（纯黑）、y=2600..2680（纯米色）放空白带
        val w = 600
        val h = 3400
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            fillBusyContentBand(bmp, 0, h)
            fillSolidBand(bmp, 940, 1020, Color.WHITE)
            fillSolidBand(bmp, 1940, 2020, Color.BLACK)
            fillSolidBand(bmp, 2600, 2680, Color.rgb(240, 224, 196)) // 纯彩色背景带（非白非黑）

            val slices = LongStripSlicer.plan(bmp, limitSideLen = 1200)
            assertTrue("应切分为多块（实际 ${slices.size}）", slices.size >= 3)
            assertEquals(0, slices.first().top)
            assertEquals(h, slices.last().bottom)
            for (i in 0 until slices.size - 1) {
                assertFalse("命中纯色空白带时底边不应有重叠标记", slices[i].hasOverlapBottom)
                assertFalse("命中纯色空白带时下块顶边不应有重叠标记", slices[i + 1].hasOverlapTop)
                assertEquals("零重叠切分应首尾精确衔接", slices[i].bottom, slices[i + 1].top)
                val cutY = slices[i].bottom
                val inWhite = cutY in 946..1014
                val inBlack = cutY in 1946..2014
                val inBeige = cutY in 2606..2674
                assertTrue("切点 y=$cutY 应落在纯色空白带内部", inWhite || inBlack || inBeige)
            }
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun plan_doesNotMistakeFaintLinesOnWhiteBackgroundAsBlankBand() {
        // 整页偏白，但在每行中央画淡灰线条（RGB 220 vs 255，极差 35 > UNIFORM_TOL=16），不得误判为空白带
        val w = 600
        val h = 3000
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val row = IntArray(w) { x -> if (x in 280 until 320) Color.rgb(220, 220, 220) else Color.WHITE }
            for (y in 0 until h) {
                bmp.setPixels(row, 0, w, 0, y, w, 1)
            }

            val slices = LongStripSlicer.plan(bmp, limitSideLen = 1200)
            assertTrue("应退化为带重叠安全带的切片", slices.size >= 2)
            assertTrue("无纯色缝时切片之间必须有重叠", slices[0].hasOverlapBottom && slices[1].hasOverlapTop)
            assertTrue("重叠带宽度应 >= 200px", slices[0].bottom - slices[1].top >= 200)
            assertTrue("含淡灰内容的块不得标记为纯色跳过", slices.none { it.isSolidBlank })
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun plan_marksPureSolidInterludeSliceForDetSkip() {
        // 上方内容 [0..1000)，中间纯白过场 [1000..2600)，下方内容 [2600..3600)
        val w = 600
        val h = 3600
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(Color.WHITE)
            fillBusyContentBand(bmp, 0, 1000)
            fillBusyContentBand(bmp, 2600, 3600)

            val slices = LongStripSlicer.plan(bmp, limitSideLen = 1200)
            assertTrue("中间纯白过场带应至少产生 1 块 isSolidBlank 切片以跳过 DET", slices.any { it.isSolidBlank })
            assertFalse("首块含内容不得跳过", slices.first().isSolidBlank)
            assertFalse("末块含内容不得跳过", slices.last().isSolidBlank)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun plan_continuousNoBlankStripFallsBackToOverlapAndAvoidsTinyTail() {
        val w = 600
        val h = 3200
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            fillBusyContentBand(bmp, 0, h)

            val slices = LongStripSlicer.plan(bmp, limitSideLen = 1200)
            assertTrue("连续无留白长图应切成至少 3 块", slices.size >= 3)
            assertEquals(0, slices.first().top)
            assertEquals(h, slices.last().bottom)
            for (i in 0 until slices.size - 1) {
                assertTrue("应启用重叠安全带", slices[i].hasOverlapBottom && slices[i + 1].hasOverlapTop)
                val overlap = slices[i].bottom - slices[i + 1].top
                assertTrue("重叠带应覆盖至少 240px（实际 $overlap）", overlap >= 240)
            }
            assertTrue("尾块不应过矮（实际 ${slices.last().height}）", slices.last().height >= 300)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun boxMerger_dedupsAcrossOverlapDropsClippedSeamFragmentAndPreservesTightSameSliceLines() {
        val slice0 = LongStripSlicer.StripSlice(0, 1200, hasOverlapTop = false, hasOverlapBottom = true, isSolidBlank = false)
        val slice1 = LongStripSlicer.StripSlice(900, 2200, hasOverlapTop = true, hasOverlapBottom = false, isSolidBlank = false)

        // 1) 同切片内紧邻重叠的两行（绝不能互相去重）：y=200..250 与 y=236..286
        // 2) 重叠区同一行文字在两片均检出：片 0 在 y=1040..1090（score=0.92），片 1 在局部 y=142..191（全页 1042..1091，score=0.88）
        // 3) 贴近片 0 底缝被截断的半行框：片 0 在 y=1182..1199（距底缝 <6px），片 1 完整检出局部 y=282..332（全页 1182..1232）
        val out0 = LongStripBoxMerger.SliceOutput(
            slice = slice0,
            keptBoxes = listOf(
                box(100f, 200f, 380f, 250f),
                box(100f, 236f, 380f, 286f),
                box(120f, 1040f, 360f, 1090f),
                box(110f, 1182f, 370f, 1199f), // seamClipped
            ),
            keptScores = listOf(0.95f, 0.94f, 0.92f, 0.96f),
        )
        val out1 = LongStripBoxMerger.SliceOutput(
            slice = slice1,
            keptBoxes = listOf(
                box(122f, 142f, 358f, 191f), // 重叠区重复框（全页 y=1042..1091）
                box(110f, 282f, 370f, 332f), // 完整框（全页 y=1182..1232）
            ),
            keptScores = listOf(0.88f, 0.91f),
        )

        val merged = LongStripBoxMerger.merge(listOf(out0, out1), srcHeight = 2200, srcWidth = 720)
        assertEquals("应保留 2 个同片紧邻行 + 1 个重叠去重行 + 1 个完整跨缝行 = 共 4 个框", 4, merged.keptBoxes.size)
        // 验证全页 y=1182 处保留的是完整高度 50px 的框（不是 17px 截断残框）
        val seamBox = merged.keptBoxes.single { it[1] >= 1175f }
        assertEquals("应保留片 1 完整框底边 1232", 1232f, seamBox[5], 0.5f)
    }

    @Test
    fun boxMerger_crossSeamBubbleLinesReuniteCleanlyInTextRegionMerger() {
        // 模拟一个跨重叠切缝的 3 行韩漫气泡：
        // 行 1 在片 0 安全区（全页 y=1080..1130），行 2 在重叠区（两片各检出一次，全页 y=1120..1170），行 3 在片 1 安全区（全页 y=1160..1210）
        val slice0 = LongStripSlicer.StripSlice(0, 1260, hasOverlapTop = false, hasOverlapBottom = true, isSolidBlank = false)
        val slice1 = LongStripSlicer.StripSlice(960, 2200, hasOverlapTop = true, hasOverlapBottom = false, isSolidBlank = false)

        val out0 = LongStripBoxMerger.SliceOutput(
            slice = slice0,
            keptBoxes = listOf(
                box(80f, 1080f, 340f, 1130f),
                box(75f, 1120f, 345f, 1170f),
            ),
            keptScores = listOf(0.95f, 0.93f),
        )
        val out1 = LongStripBoxMerger.SliceOutput(
            slice = slice1,
            keptBoxes = listOf(
                box(76f, 160f, 344f, 210f), // 全页 y=1120..1170（重复）
                box(90f, 200f, 330f, 250f), // 全页 y=1160..1210
            ),
            keptScores = listOf(0.91f, 0.94f),
        )

        val merged = LongStripBoxMerger.merge(listOf(out0, out1), srcHeight = 2200, srcWidth = 720)
        assertEquals("去重后应正好得到 3 行", 3, merged.keptBoxes.size)

        val sorted = PPOcrDetGeometry.sortDetCandidates(merged.keptBoxes, merged.keptScores, false)
        val lineTexts = listOf("MY LOWER PART", "KEEPS THROBBING", "LIKE CRAZY...")
        val regions = sorted.boxes.mapIndexed { idx, b ->
            val pts = arrayOf(PointF(b[0], b[1]), PointF(b[2], b[3]), PointF(b[4], b[5]), PointF(b[6], b[7]))
            TextRegion(QuadBox(pts, text = lineTexts[idx]), text = lineTexts[idx], score = sorted.scores[idx])
        }
        val groups = TextRegionMerger.merge(regions)
        assertEquals("跨切片气泡汇总回全页坐标后应完整合为 1 组", 1, groups.size)
        assertEquals(lineTexts, groups[0].texts)
    }

    @Test
    fun plan_giantBlankBandRightAfterIdealY_cutsNearIdealYNotSafeHi() {
        // 宽 600、targetH = 960；在 idealY=960 右侧紧挨着一大段纯白过场 [970, 2600)
        // 旧实现取该带中点 1785 落到 safeHi(1248) 之外被直接夹到 safeHi；修复后应就近切在空白带安全起点附近
        val w = 600
        val h = 3600
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            fillBusyContentBand(bmp, 0, h)
            fillSolidBand(bmp, 970, 2600, Color.WHITE)

            val slices = LongStripSlicer.plan(bmp, limitSideLen = 1200)
            assertTrue("应切分为多块", slices.size >= 3)
            val firstCut = slices[0].bottom
            assertFalse("首块命中纯白带后不应有重叠", slices[0].hasOverlapBottom)
            assertTrue("首切点应贴近 idealY=960 附近的空白带安全入口（实际 $firstCut，不应跳到 safeHi=1248）", firstCut in 974..1020)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun boxMerger_shorterPartialFragmentWithLargerRawClearance_cannotSuppressCompleteBox() {
        // 片 0 的残缺短框距片 0 底缝 140px，片 1 的完整长框距片 1 顶缝 100px（均已大于安全边距 48px）
        // 完整长框不应被局部残框反杀，最终应只保留完整长框
        val slice0 = LongStripSlicer.StripSlice(0, 1220, hasOverlapTop = false, hasOverlapBottom = true, isSolidBlank = false)
        val slice1 = LongStripSlicer.StripSlice(930, 2200, hasOverlapTop = true, hasOverlapBottom = false, isSolidBlank = false)

        val out0 = LongStripBoxMerger.SliceOutput(
            slice = slice0,
            keptBoxes = listOf(box(120f, 1040f, 260f, 1080f)), // 残缺短框，距底缝 140px
            keptScores = listOf(0.95f),
        )
        val out1 = LongStripBoxMerger.SliceOutput(
            slice = slice1,
            keptBoxes = listOf(box(100f, 100f, 360f, 190f)), // 全页 [100, 1030, 360, 1120]，距顶缝 100px
            keptScores = listOf(0.90f),
        )

        val merged = LongStripBoxMerger.merge(listOf(out0, out1), srcHeight = 2200, srcWidth = 720)
        assertEquals("应仅保留完整长框并抑制重叠残缺短框", 1, merged.keptBoxes.size)
        val kept = merged.keptBoxes.single()
        assertEquals(100f, kept[0], 0.5f)
        assertEquals(1030f, kept[1], 0.5f)
        assertEquals(360f, kept[4], 0.5f)
        assertEquals(1120f, kept[5], 0.5f)
    }

    @Test
    fun boxMerger_tallVerticalColumnSpanningOverlapBand_isStitchedContinuously() {
        // 竖排超长列 [200, 850, 240, 1300] 纵跨整个重叠区 [900, 1216)：
        // 片 0 检出底边被截断的 [200, 850, 240, 1215]，片 1 检出顶边被截断的局部 [200, 1, 240, 400]（全页 y=901..1300）
        // 应自动纵向拼接为单个完整连续框，而不是丢弃其中一端
        val slice0 = LongStripSlicer.StripSlice(0, 1216, hasOverlapTop = false, hasOverlapBottom = true, isSolidBlank = false)
        val slice1 = LongStripSlicer.StripSlice(900, 2200, hasOverlapTop = true, hasOverlapBottom = false, isSolidBlank = false)

        val out0 = LongStripBoxMerger.SliceOutput(
            slice = slice0,
            keptBoxes = listOf(box(200f, 850f, 240f, 1215f)),
            keptScores = listOf(0.93f),
        )
        val out1 = LongStripBoxMerger.SliceOutput(
            slice = slice1,
            keptBoxes = listOf(box(201f, 1f, 239f, 400f)), // 全页 [201, 901, 239, 1300]
            keptScores = listOf(0.91f),
        )

        val merged = LongStripBoxMerger.merge(listOf(out0, out1), srcHeight = 2200, srcWidth = 720)
        assertEquals("纵跨重叠带的双端截断竖列应拼成 1 个连续框", 1, merged.keptBoxes.size)
        val stitched = merged.keptBoxes.single()
        assertEquals(200f, stitched[0], 1f)
        assertEquals(850f, stitched[1], 1f)
        assertEquals(240f, stitched[4], 1f)
        assertEquals(1300f, stitched[5], 1f)
    }

    @Test
    fun boxMerger_reorderedSourceMembersWithSizeRejects_preservesIdentityReferencesForKeptBoxes() {
        // sourceMembers 顺序与 keptBoxes 不一致且混入尺寸过滤淘汰的成员时，
        // merge 后每个 keptBox 都必须能通过引用恒等 (===) 在 merged.sourceMembers 中找回，且额外淘汰成员也应被平移保留
        val slice0 = LongStripSlicer.StripSlice(0, 1200, hasOverlapTop = false, hasOverlapBottom = true, isSolidBlank = false)
        val slice1 = LongStripSlicer.StripSlice(900, 2200, hasOverlapTop = true, hasOverlapBottom = false, isSolidBlank = false)

        val k0a = box(100f, 100f, 300f, 140f)
        val k0b = box(100f, 500f, 300f, 540f)
        val rejected0 = box(50f, 200f, 60f, 210f)
        val k1a = box(100f, 400f, 300f, 440f) // 全页 y=1300..1340
        val rejected1 = box(50f, 500f, 60f, 510f) // 全页 y=1400..1410

        val out0 = LongStripBoxMerger.SliceOutput(
            slice = slice0,
            keptBoxes = listOf(k0a, k0b),
            keptScores = listOf(0.95f, 0.94f),
            sourceMembers = listOf(rejected0, k0b, k0a), // 刻意打乱且把 rejected 放在前面
        )
        val out1 = LongStripBoxMerger.SliceOutput(
            slice = slice1,
            keptBoxes = listOf(k1a),
            keptScores = listOf(0.92f),
            sourceMembers = listOf(rejected1, k1a),
        )

        val merged = LongStripBoxMerger.merge(listOf(out0, out1), srcHeight = 2200, srcWidth = 720)
        assertEquals(3, merged.keptBoxes.size)
        for (kept in merged.keptBoxes) {
            assertTrue(
                "keptBox 必须在 sourceMembers 中以精确引用存在",
                merged.sourceMembers.any { it === kept }
            )
        }
        assertEquals("应保留 3 个 kept + 2 个独立 size-rejected 成员", 5, merged.sourceMembers.size)
        assertTrue(
            "片 1 的 size-rejected 成员必须平移到全页坐标 y=1400",
            merged.sourceMembers.any { it[1] in 1399f..1401f }
        )
    }

    @Test
    fun boxMerger_dedupsOverlapDiscardsAndDropsClippedDiscardsCoveredByIntactKeptBox() {
        val slice0 = LongStripSlicer.StripSlice(0, 1200, hasOverlapTop = false, hasOverlapBottom = true, isSolidBlank = false)
        val slice1 = LongStripSlicer.StripSlice(900, 2200, hasOverlapTop = true, hasOverlapBottom = false, isSolidBlank = false)

        val out0 = LongStripBoxMerger.SliceOutput(
            slice = slice0,
            keptBoxes = emptyList(),
            keptScores = emptyList(),
            discardedBoxes = listOf(
                box(100f, 1000f, 200f, 1030f), // 重叠区低分丢弃框（片 1 也会检出同一个）
                box(110f, 1185f, 350f, 1199f), // 底缝截断且被丢弃的残框（片 1 完整保留覆盖它）
            ),
            discardedScores = listOf(0.35f, 0.40f),
            discardedReasons = listOf("score<0.5", "过小"),
        )
        val out1 = LongStripBoxMerger.SliceOutput(
            slice = slice1,
            keptBoxes = listOf(box(110f, 285f, 350f, 335f)), // 全页 y=1185..1235，完整覆盖上面的截断丢弃框
            keptScores = listOf(0.93f),
            discardedBoxes = listOf(box(102f, 101f, 199f, 129f)), // 全页 y=1001..1029（与片 0 重复）
            discardedScores = listOf(0.42f),
            discardedReasons = listOf("score<0.5"),
        )

        val merged = LongStripBoxMerger.merge(listOf(out0, out1), srcHeight = 2200, srcWidth = 720)
        assertEquals(1, merged.keptBoxes.size)
        assertEquals("重叠区重复丢弃框应去重且被完整保留框覆盖的切缝丢弃框应剔除，仅剩 1 条", 1, merged.discardedBoxes.size)
        assertEquals("应保留分数更高的重复丢弃记录", 0.42f, merged.discardedScores.single(), 0.001f)
    }
}
