package com.moe.starflow.manga.render

import android.graphics.Rect
import com.moe.starflow.manga.render.OverlayAntiOverlapSolver.OrientedBox
import com.moe.starflow.manga.render.OverlayAntiOverlapSolver.SolveInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * [OverlayAntiOverlapSolver] 行为单测：覆盖 OBB SAT 碰撞、公平同步生长、局部封顶、
 * 初始轻度叠角弹开、残余十字交叉兜底、固定大字号与双模式挪位开关。
 */
@RunWith(RobolectricTestRunner::class)
class OverlayAntiOverlapSolverTest {

    /** 按盒子面积与文字数估算单调字号，与真实 LayoutEngine 的“面积越大字号越大”行为一致。 */
    private fun areaFit(chars: Int): (OrientedBox) -> Float = { box ->
        val usableW = (box.width - 6f).coerceAtLeast(1f)
        val usableH = (box.height - 6f).coerceAtLeast(1f)
        sqrt((usableW * usableH) / chars.coerceAtLeast(1).toFloat()).coerceAtLeast(1f)
    }

    @Test
    fun obbSat_detectsRotatedCornerCollisionAndSeparatesNonCollidingTiltedBoxes() {
        // 两个平行斜 45° 的长条框：AABB 会大幅重叠，但 OBB 实际完全分离
        val a = OrientedBox(cx = 100f, cy = 100f, halfW = 60f, halfH = 12f, angleDeg = 45f)
        val b = OrientedBox(cx = 135f, cy = 65f, halfW = 60f, halfH = 12f, angleDeg = 45f)
        assertTrue("AABB 确有重叠", android.graphics.RectF.intersects(a.aabb(), b.aabb()))
        assertNull("OBB SAT 应精确判定平行斜框分离", OverlayAntiOverlapSolver.satOverlap(a, b, pad = 2f))

        // 将 b 移近到真正与 a 擦碰的位置
        val c = OrientedBox(cx = 112f, cy = 88f, halfW = 60f, halfH = 12f, angleDeg = 45f)
        val hit = OverlayAntiOverlapSolver.satOverlap(a, c, pad = 0f)
        assertNotNull("贴近的斜框必须检出碰撞", hit)
        assertTrue("穿透深度应为正数", hit!!.depth > 0f)
        // 按 MTV 推开后必须分离
        val separated = a.translated(hit.axisX * (hit.depth + 0.5f), hit.axisY * (hit.depth + 0.5f))
        assertNull("按 MTV 推开后应不再碰撞", OverlayAntiOverlapSolver.satOverlap(separated, c, pad = 0f))
    }

    @Test
    fun simultaneousGrowth_splitsGapFairlyAndCapsFontWithoutOverlap() {
        // 两个紧邻气泡（中间 20px 空隙 x∈[120,140]），均申请 1.8x 目标字号
        val boxA = OrientedBox.fromRect(Rect(60, 80, 120, 140))
        val boxB = OrientedBox.fromRect(Rect(140, 80, 200, 140))
        val fit = areaFit(12)
        val baseA = fit(boxA)
        val baseB = fit(boxB)

        val out = OverlayAntiOverlapSolver.solve(
            inputs = listOf(
                SolveInput(boxA, baseA, baseA * 1.8f, needExpand = true, fitFont = fit),
                SolveInput(boxB, baseB, baseB * 1.8f, needExpand = true, fitFont = fit),
            ),
            unownedObstacles = emptyList(),
            pageW = 300,
            pageH = 240,
            gapPx = 4f,
            allowDisplace = false,
        )

        val resA = out[0]
        val resB = out[1]
        assertNull(
            "最终两框必须严格不重叠并保持 >= 4px 间隙",
            OverlayAntiOverlapSolver.satOverlap(resA.box, resB.box, pad = 3.9f)
        )
        // 中缝应在中心 130 附近，说明双方公平分摊空隙而非大泡/先算泡独占
        val midGap = ((resA.box.cx + resA.box.halfW) + (resB.box.cx - resB.box.halfW)) * 0.5f
        assertTrue("中缝应位于原间隙中点 130 附近: midGap=$midGap", abs(midGap - 130f) <= 4f)
        assertTrue("A 字号不应超过目标字号", resA.effectiveFontSize <= baseA * 1.8f + 0.01f)
        assertTrue("B 字号不应超过目标字号", resB.effectiveFontSize <= baseB * 1.8f + 0.01f)
        assertTrue("两者都应获得明显放大", resA.effectiveFontSize > baseA && resB.effectiveFontSize > baseB)
    }

    @Test
    fun slightInitialOverlap_separatesAndNeverTriggersRunawayIgnore() {
        // 初始就有 4px 轻微叠边（旧实现 Rect.intersects -> continue 会直接跳过障碍并撞穿！）
        val boxA = OrientedBox.fromRect(Rect(60, 80, 124, 140))
        val boxB = OrientedBox.fromRect(Rect(120, 80, 184, 140))
        val fit = areaFit(14)
        val base = fit(boxA)

        val out = OverlayAntiOverlapSolver.solve(
            inputs = listOf(
                SolveInput(boxA, base, base * 1.6f, needExpand = true, fitFont = fit),
                SolveInput(boxB, base, base * 1.6f, needExpand = true, fitFont = fit),
            ),
            unownedObstacles = emptyList(),
            pageW = 280,
            pageH = 240,
            gapPx = 4f,
            allowDisplace = false,
        )

        assertNull(
            "初始轻微叠边经 Stage 1 弹开及 Stage 2 生长后必须完全不重叠",
            OverlayAntiOverlapSolver.satOverlap(out[0].box, out[1].box, pad = 0f)
        )
        assertFalse(out[0].needsContrastBackplate)
        assertFalse(out[1].needsContrastBackplate)
    }

    @Test
    fun rotatedBubbleExpansion_neverCollidesWithAdjacentUprightBubble() {
        // 左侧一个斜 30° 气泡，右侧一个正排气泡，斜框放大不得扎进正排气泡
        val tilted = OrientedBox(cx = 90f, cy = 120f, halfW = 35f, halfH = 18f, angleDeg = 30f)
        val upright = OrientedBox.fromRect(Rect(136, 90, 200, 150))
        val fitT = areaFit(10)
        val fitU = areaFit(10)

        val out = OverlayAntiOverlapSolver.solve(
            inputs = listOf(
                SolveInput(tilted, fitT(tilted), fitT(tilted) * 1.7f, needExpand = true, fitFont = fitT),
                SolveInput(upright, fitU(upright), fitU(upright) * 1.7f, needExpand = true, fitFont = fitU),
            ),
            unownedObstacles = emptyList(),
            pageW = 280,
            pageH = 240,
            gapPx = 4f,
            allowDisplace = false,
        )

        assertNull(
            "斜框放大后必须与邻近正框保持 4px 安全间距",
            OverlayAntiOverlapSolver.satOverlap(out[0].box, out[1].box, pad = 3.9f)
        )
    }

    @Test
    fun displaceSwitch_preservesLargerFontWithinBoundedShiftWithoutOverlap() {
        // 中间气泡 B 下半部分被左右两个固定邻泡夹住，上方有大片空白：
        // - allowDisplace = false 时左右撞墙只能原地上下扩，字号较低；
        // - allowDisplace = true 时可向上微移（<= 0.8× 气泡尺寸）脱出左右夹缝，左右同步展开拿到更大字号。
        val leftWall = OrientedBox.fromRect(Rect(20, 140, 96, 200))
        val center = OrientedBox.fromRect(Rect(102, 120, 148, 170))   // 46x50，与左右墙在 y∈[140,170] 形成夹缝
        val rightWall = OrientedBox.fromRect(Rect(154, 140, 230, 200))
        val fitCenter = areaFit(16)
        val baseC = fitCenter(center)
        val targetC = baseC * 1.7f
        val fitWall = areaFit(4)

        fun run(allowDisplace: Boolean) = OverlayAntiOverlapSolver.solve(
            inputs = listOf(
                SolveInput(leftWall, fitWall(leftWall), fitWall(leftWall), needExpand = false, movable = false, fitFont = fitWall),
                SolveInput(center, baseC, targetC, needExpand = true, maxExpandRatio = 1.85f, maxPadPx = 24f, fitFont = fitCenter),
                SolveInput(rightWall, fitWall(rightWall), fitWall(rightWall), needExpand = false, movable = false, fitFont = fitWall),
            ),
            unownedObstacles = emptyList(),
            pageW = 260,
            pageH = 240,
            gapPx = 4f,
            allowDisplace = allowDisplace,
        )

        val locked = run(allowDisplace = false)
        val shifted = run(allowDisplace = true)

        assertTrue(
            "开启允许挪位后夹缝气泡应获得更大字号: locked=${locked[1].effectiveFontSize} shifted=${shifted[1].effectiveFontSize}",
            shifted[1].effectiveFontSize > locked[1].effectiveFontSize + 0.5f
        )
        assertTrue("字号绝不超过目标字号", shifted[1].effectiveFontSize <= targetC + 0.01f)
        assertNull("挪位后仍不能与左墙重叠", OverlayAntiOverlapSolver.satOverlap(shifted[1].box, shifted[0].box, 3.9f))
        assertNull("挪位后仍不能与右墙重叠", OverlayAntiOverlapSolver.satOverlap(shifted[1].box, shifted[2].box, 3.9f))
        val shiftDist = hypot((shifted[1].box.cx - center.cx).toDouble(), (shifted[1].box.cy - center.cy).toDouble()).toFloat()
        val maxAllowed = maxOf(center.width, center.height) * OverlayAntiOverlapSolver.STAGE3_MAX_SHIFT_RATIO + 0.5f
        assertTrue("挪位幅度必须严格受限于 0.8× 气泡尺寸: shift=$shiftDist max=$maxAllowed", shiftDist <= maxAllowed)
    }

    @Test
    fun crossOverlapTiltedSfxAndSpeechBubble_marksSmallerBubbleForBackplateWithoutFlyingAway() {
        // 大斜排拟声词十字横穿较小的正文对话泡（交集占比远大于 35%）
        val bigSfx = OrientedBox(cx = 150f, cy = 150f, halfW = 100f, halfH = 30f, angleDeg = -35f)
        val smallBubble = OrientedBox.fromRect(Rect(120, 120, 180, 180))
        val fit = areaFit(8)

        val out = OverlayAntiOverlapSolver.solve(
            inputs = listOf(
                SolveInput(bigSfx, fit(bigSfx), fit(bigSfx), needExpand = false, fitFont = fit),
                SolveInput(smallBubble, fit(smallBubble), fit(smallBubble), needExpand = false, fitFont = fit),
            ),
            unownedObstacles = emptyList(),
            pageW = 300,
            pageH = 300,
            gapPx = 4f,
            allowDisplace = true,
        )

        assertEquals("真·十字交叉不应把小气泡弹飞", smallBubble.cx, out[1].box.cx, 0.5f)
        assertEquals("真·十字交叉不应把小气泡弹飞", smallBubble.cy, out[1].box.cy, 0.5f)
        assertFalse("较大底层拟声词不需要对比底托", out[0].needsContrastBackplate)
        assertTrue("较小上层正文气泡必须标记对比底托以保可读性", out[1].needsContrastBackplate)
    }

    @Test
    fun fixedLargeFont_capsLocallyWhenBoxedInAndNeverExceedsRequestedSize() {
        // 两个紧贴页边的窄气泡，固定要求 36sp（远超夹缝容量）
        val a = OrientedBox.fromRect(Rect(10, 10, 60, 70))
        val b = OrientedBox.fromRect(Rect(64, 10, 114, 70))
        val fit = areaFit(10)

        val out = OverlayAntiOverlapSolver.solve(
            inputs = listOf(
                SolveInput(a, fit(a), 36f, needExpand = true, fitFont = fit),
                SolveInput(b, fit(b), 36f, needExpand = true, fitFont = fit),
            ),
            unownedObstacles = emptyList(),
            pageW = 124,
            pageH = 90,
            gapPx = 4f,
            allowDisplace = false,
        )

        assertNull("固定大字号在夹缝里绝不重叠", OverlayAntiOverlapSolver.satOverlap(out[0].box, out[1].box, 3.9f))
        assertTrue("固定大字号在夹缝中应局部降字号且不超过 36f", out[0].effectiveFontSize < 36f && out[0].effectiveFontSize >= 1f)
        assertTrue("固定大字号在夹缝中应局部降字号且不超过 36f", out[1].effectiveFontSize < 36f && out[1].effectiveFontSize >= 1f)
    }
}
