package com.moe.starflow.manga.merge
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*
import com.moe.starflow.manga.state.*
import com.moe.starflow.manga.*

import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.render.erase.BubbleMaskPage
import com.moe.starflow.manga.types.*
import com.moe.starflow.manga.config.*
import android.content.Context
import android.graphics.PointF
import android.graphics.Rect
import com.moe.starflow.utils.LogCollector
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * PP-OCRv5/v6 文字行/区域合并器。
 *
 * 使用原始四边形的文字轴对齐、相邻间隙和整段一致性分组。
 * 来源于 textline_merge；安全分段规则按本项目漫画输入维护。
 *
 * **统一入口**：OCR 前/后都通过 merge() 入口；text 字段决定是否拼接文字。
 *
 * **调试日志**：受 enableDebugLogging() 控制，默认关闭，零开销。
 */
object TextRegionMerger {

    private const val TAG = "TextRegionMerger"

    // ========== 硬编码参数（对齐 manga 调用值） ==========
    private const val ASPECT_RATIO_TOL = 1.3f        // 长宽比交叉阈值（manga 调用 1.3）
    private const val CHAR_GAP_TOLERANCE = .6f      // A wide blank column/line gap starts another paragraph.
    private const val ALIGNMENT_FONT_FACTOR = .55f
    private const val FONT_SIZE_RATIO_AA = 2.0f      // AA 分支字号比（manga 调用 2.0）
    private const val TILTED_ANGLE_DIFF_MAX = 15f    // 15° 倾斜角度差
    private const val TILTED_FS_DIFF_MAX = 0.25f     // 字号差比

    // ========== 可调参数 ==========
    @Volatile private var discardConnectionGap: Float = MergeParams.DISCARD_CONNECTION_GAP_DEFAULT
    @Volatile private var charGapTolerance2: Float = MergeParams.CHAR_GAP_TOLERANCE2_DEFAULT
    @Volatile private var debugEnabled: Boolean = false
    /** 文本合并总开关：关闭时跳过合并（每个区域独立成组），适合表格/多栏等场景 */
    @Volatile private var mergeEnabled: Boolean = true

    /**
     * 启用/禁用调试日志（默认关闭，零开销）。
     */
    fun enableDebugLogging(enabled: Boolean) {
        debugEnabled = enabled
    }

    /** 是否启用文本合并（关闭时跳过合并）。默认开启。 */
    fun isMergeEnabled(): Boolean = mergeEnabled

    /**
     * 从 SharedPreferences 刷新可调参数。
     */
    fun refreshParams(context: Context) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        discardConnectionGap = prefs.getFloat(
            "merge_discard_gap",
            MergeParams.DISCARD_CONNECTION_GAP_DEFAULT
        ).coerceIn(MergeParams.MIN_DISCARD_GAP, MergeParams.MAX_DISCARD_GAP)
        charGapTolerance2 = prefs.getFloat(
            "merge_char_gap2",
            MergeParams.CHAR_GAP_TOLERANCE2_DEFAULT
        ).coerceIn(MergeParams.MIN_CHAR_GAP2, MergeParams.MAX_CHAR_GAP2)
        mergeEnabled = prefs.getBoolean("Manga_Text_Merge", true)
    }

    /**
     * 重置参数为默认值。
     */
    fun resetParams(context: Context) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit()
            .putFloat("merge_discard_gap", MergeParams.DISCARD_CONNECTION_GAP_DEFAULT)
            .putFloat("merge_char_gap2", MergeParams.CHAR_GAP_TOLERANCE2_DEFAULT)
            .apply()
        refreshParams(context)
    }

    // ========== 工具类 ==========

    /**
     * 加权平均。
     */
    private fun weightedAverage(values: List<Float>, weights: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val totalWeight = weights.sum()
        if (totalWeight <= 0f) return values.average().toFloat()
        return values.zip(weights).sumOf { (v, w) -> (v * w).toDouble() }.toFloat() / totalWeight
    }

    /**
     * AABB 距离（Chebyshev 距离）：两个 AABB 之间的最大轴向间隙。
     * 对齐 Shapely Polygon.distance()，重叠时返回 0。
     */
    private fun aabbDistance(a: TextRegion, b: TextRegion): Float {
        val ra = a.quad.aabb
        val rb = b.quad.aabb
        val dx = max(0, max(rb.left - ra.right, ra.left - rb.right))
        val dy = max(0, max(rb.top - ra.bottom, ra.top - rb.bottom))
        return max(dx, dy).toFloat()
    }

    /**
     * 从 quad 顶边向量计算文字角度（弧度）。
     * 不使用 QuadBox.angle（结构线方向可能反向 180°）。
     * 对齐 ocrResultToTextLines 的 atan2(topDy, topDx) 算法。
     */
    private fun quadTopEdgeAngle(quad: QuadBox): Float {
        val topDx = quad.pts[1].x - quad.pts[0].x
        val topDy = quad.pts[1].y - quad.pts[0].y
        return atan2(topDy, topDx)
    }

    /**
     * 从 quad 顶边向量计算文字角度（度），±3° 内归零。
     */
    private fun quadTopEdgeAngleDeg(quad: QuadBox): Float {
        var angleDeg = quadTopEdgeAngle(quad) * 180f / PI.toFloat()
        if (abs(angleDeg) <= 3f) angleDeg = 0f
        return angleDeg
    }

    /**
     * 判断近似轴对齐。
     * 从顶边向量计算角度，归一化到 [0, 180°) 后判断。
     */
    private fun isApproxAxisAligned(quad: QuadBox): Boolean {
        val angleDeg = abs(quadTopEdgeAngle(quad)) * 180f / PI.toFloat()
        val normalized = angleDeg % 180f
        return normalized <= 3f || normalized >= 177f
    }

    /**
     * 判断两个 TextRegion 是否应合并。
     * 原始四边形在共同文字轴上验证相邻与对齐；倾斜不能绕过对齐。
     * 紧邻且主轴强重叠/嵌套的手写气泡行在几何上放宽居中漂移限制；开启气泡模型时同连通域可辅助判定。
     *
     * @return true 表示应合并
     */
    private fun canMergeRegion(
        a: TextRegion,
        b: TextRegion,
        aIndex: Int,
        bIndex: Int,
        sameBubbleLobe: Boolean = false,
        bubbleLobeSplit: Boolean = false
    ): Boolean {
        val charSize = min(a.quad.fontSize, b.quad.fontSize)
        if (charSize <= 0f) return false

        // 编号 = 输入框索引（与调试面板「原始识别」的 [i] 对应）
        val tagA = "[$aIndex]\"${(a.text ?: "").take(8)}\""
        val tagB = "[$bIndex]\"${(b.text ?: "").take(8)}\""

        val aAA = isApproxAxisAligned(a.quad)
        val bAA = isApproxAxisAligned(b.quad)

        // 距离粗筛（AA + Tilted 共用，对齐 Shapely Polygon.distance）
        val dist = aabbDistance(a, b)
        val maxGap = discardConnectionGap * charSize
        if (dist > maxGap) {
            if (debugEnabled) LogCollector.d(TAG, "canMerge $tagA + $tagB → REJECT dist=${String.format("%.1f", dist)} > $maxGap")
            return false
        }

        // 字号比（AA + Tilted 共用）
        val fsRatio = max(a.quad.fontSize, b.quad.fontSize) / charSize
        if (fsRatio > FONT_SIZE_RATIO_AA) {
            if (debugEnabled) LogCollector.d(TAG, "canMerge $tagA + $tagB → REJECT fsRatio=${String.format("%.2f", fsRatio)} > $FONT_SIZE_RATIO_AA")
            return false
        }

        // 方向一致性（AA + Tilted 共用）
        // 近似正方形的框方向不可靠（对角线结构向量无意义），跳过方向检查
        val aSquare = a.quad.aspectRatio < ASPECT_RATIO_TOL
        val bSquare = b.quad.aspectRatio < ASPECT_RATIO_TOL
        if (!aSquare && !bSquare && a.quad.isVertical != b.quad.isVertical) {
            if (debugEnabled) LogCollector.d(TAG, "canMerge $tagA + $tagB → REJECT direction mismatch")
            return false
        }

        // Slight rotation must not bypass paragraph alignment. Project the original quads
        // into one text coordinate system; an AABB changes both alignment and gaps under tilt.
        if (!aAA || !bAA) {
            val angleDiff = abs(quadTopEdgeAngle(a.quad) - quadTopEdgeAngle(b.quad)) * 180f / PI.toFloat()
            if (angleDiff > TILTED_ANGLE_DIFF_MAX ||
                abs(a.quad.fontSize-b.quad.fontSize)/charSize > TILTED_FS_DIFF_MAX) return false
        }
        val vertical = if (!aSquare) a.quad.isVertical else b.quad.isVertical
        val angle = (quadTopEdgeAngle(a.quad)+quadTopEdgeAngle(b.quad))/2f
        val pa = projected(a,vertical,angle)
        val pb = projected(b,vertical,angle)
        if(rubyOf(a,b,pa,pb) || rubyOf(b,a,pb,pa))return true
        if (bubbleLobeSplit) {
            if (debugEnabled) LogCollector.d(TAG, "canMerge $tagA + $tagB → REJECT bubble lobe split")
            return false
        }
        val lineGap = max(0f,max(pa.crossStart-pb.crossEnd,pb.crossStart-pa.crossEnd))
        val aligned = aligned(listOf(pa,pb),charSize,vertical)
        val tightHandLettered = isTightOverlappingPair(pa, pb, charSize, lineGap)
        val bubbleAssisted = sameBubbleLobe && isBubbleAssistedPair(pa, pb, charSize, lineGap, vertical)
        val accepted = (lineGap < charSize * CHAR_GAP_TOLERANCE && (aligned || tightHandLettered)) || bubbleAssisted
        if (debugEnabled) LogCollector.d(
            TAG,
            "canMerge $tagA + $tagB → $accepted gap=$lineGap aligned=$aligned tight=$tightHandLettered bubble=$bubbleAssisted lobeSplit=$bubbleLobeSplit"
        )
        return accepted
    }

    /** Major axis is along the text; cross axis advances to the next line/column. */
    private data class Projection(val start:Float,val end:Float,val crossStart:Float,val crossEnd:Float) {
        val center get()=(start+end)/2f
    }
    private fun projected(region:TextRegion,vertical:Boolean,angle:Float):Projection {
        val c=kotlin.math.cos(angle);val s=kotlin.math.sin(angle)
        val xs=region.quad.pts.map { it.x*c+it.y*s }
        val ys=region.quad.pts.map { -it.x*s+it.y*c }
        val major=if(vertical)ys else xs;val cross=if(vertical)xs else ys
        return Projection(major.min(),major.max(),cross.min(),cross.max())
    }
    private fun aligned(lines:List<Projection>,font:Float,vertical:Boolean):Boolean {
        // One common alignment must hold for the ENTIRE paragraph, not just every graph edge.
        // 2-character center proximity previously joined offset lobes and allowed gradual drift.
        val tolerance=max(charGapTolerance2,font*ALIGNMENT_FONT_FACTOR)
        fun range(value:(Projection)->Float)=lines.maxOf(value)-lines.minOf(value)
        return range { it.start }<=tolerance || range { it.center }<=tolerance ||
            (!vertical && range { it.end }<=tolerance)
    }

    private fun majorOverlapRatio(pa: Projection, pb: Projection): Float {
        val overlap = max(0f, min(pa.end, pb.end) - max(pa.start, pb.start))
        val minLen = min(pa.end - pa.start, pb.end - pb.start)
        return if (minLen <= 0f) 0f else overlap / minLen
    }

    private fun majorIou(pa: Projection, pb: Projection): Float {
        val overlap = max(0f, min(pa.end, pb.end) - max(pa.start, pb.start))
        val unionLen = max(pa.end, pb.end) - min(pa.start, pb.start)
        return if (unionLen <= 0f) 0f else overlap / unionLen
    }

    /**
     * Tightly-adjacent hand-lettered speech bubble lines (horizontal or vertical) that either nest the
     * shorter line inside the adjacent wider line or share high bidirectional major-axis overlap.
     */
    private fun isTightOverlappingPair(
        pa: Projection,
        pb: Projection,
        charSize: Float,
        lineGap: Float
    ): Boolean {
        if (charSize <= 0f || lineGap > charSize * 0.35f) return false
        val containment = majorOverlapRatio(pa, pb)
        if (containment >= 0.88f) return true
        val iou = majorIou(pa, pb)
        val minLen = min(pa.end - pa.start, pb.end - pb.start)
        val centerDiff = abs(pa.center - pb.center)
        return iou >= 0.65f && containment >= 0.78f && centerDiff <= max(charSize * 2.0f, minLen * 0.35f)
    }

    private fun tightParagraphAligned(
        bodyRegions: List<TextRegion>,
        bodyProjs: List<Projection>,
        bodyMinFont: Float
    ): Boolean {
        if (bodyProjs.size < 2) return true
        val widest = bodyProjs.maxBy { it.end - it.start }
        val widestLen = widest.end - widest.start
        if (widestLen <= 0f) return false
        var minCenter = Float.MAX_VALUE
        var maxCenter = -Float.MAX_VALUE
        for (i in bodyProjs.indices) {
            val p = bodyProjs[i]
            if (p.center < widest.start || p.center > widest.end) return false
            if (p.center < minCenter) minCenter = p.center
            if (p.center > maxCenter) maxCenter = p.center
            if (i > 0) {
                val prev = bodyProjs[i - 1]
                val pairChar = min(bodyRegions[i - 1].quad.fontSize, bodyRegions[i].quad.fontSize)
                val pairGap = max(0f, max(prev.crossStart - p.crossEnd, p.crossStart - prev.crossEnd))
                if (!isTightOverlappingPair(prev, p, pairChar, pairGap)) return false
            }
        }
        return (maxCenter - minCenter) <= max(widestLen * 0.40f, bodyMinFont * 1.8f)
    }

    /**
     * Staggered step offset check (balanced mode): detects when both ends of two lines/columns
     * shift in the same direction along the major axis, avoiding false splits on centered/nested short lines.
     */
    private fun isStaggeredOffset(pa: Projection, pb: Projection, charSize: Float, lineGap: Float): Boolean {
        if (charSize <= 0f) return false
        val startDiff = pb.start - pa.start
        val endDiff = pb.end - pa.end
        val sameDirection = (startDiff > 0f && endDiff > 0f) || (startDiff < 0f && endDiff < 0f)
        if (!sameDirection) return false
        val centerDiff = abs(pa.center - pb.center)
        val absStart = abs(startDiff)
        val absEnd = abs(endDiff)
        if (absStart > charSize * 0.90f && centerDiff > charSize * 0.90f && absEnd > charSize * 0.45f) {
            return true
        }
        return min(absStart, absEnd) > charSize * 0.70f &&
            centerDiff > charSize * 0.70f &&
            (majorIou(pa, pb) < 0.65f || lineGap >= charSize * CHAR_GAP_TOLERANCE)
    }

    private fun isBubbleAssistedPair(
        pa: Projection,
        pb: Projection,
        charSize: Float,
        lineGap: Float,
        vertical: Boolean
    ): Boolean {
        if (charSize <= 0f || lineGap >= charSize * 0.85f) return false
        if (isStaggeredOffset(pa, pb, charSize, lineGap)) return false
        val overlap = majorOverlapRatio(pa, pb)
        val relaxedTol = max(charGapTolerance2, charSize * 0.90f)
        val mildAligned = overlap >= 0.35f && (
            abs(pa.start - pb.start) <= relaxedTol ||
                abs(pa.center - pb.center) <= relaxedTol ||
                (!vertical && abs(pa.end - pb.end) <= relaxedTol)
            )
        if (mildAligned) return true
        val minLen = min(pa.end - pa.start, pb.end - pb.start)
        return overlap >= 0.80f && abs(pa.center - pb.center) <= max(charSize * 1.4f, minLen * 0.40f)
    }

    private fun bubbleAssistedParagraphOk(
        bodyIndices: List<Int>,
        regions: List<TextRegion>,
        projections: Map<Int, Projection>,
        isVertical: Boolean,
        sameBubbleLobe: (Int, Int) -> Boolean
    ): Boolean {
        if (bodyIndices.size < 2) return false
        val anchor = bodyIndices.first()
        for (idx in bodyIndices) {
            if (!sameBubbleLobe(anchor, idx)) return false
        }
        for (i in 1 until bodyIndices.size) {
            val prevIdx = bodyIndices[i - 1]
            val curIdx = bodyIndices[i]
            val prev = projections.getValue(prevIdx)
            val cur = projections.getValue(curIdx)
            val pairChar = min(regions[prevIdx].quad.fontSize, regions[curIdx].quad.fontSize)
            if (pairChar <= 0f) return false
            val pairGap = max(0f, max(prev.crossStart - cur.crossEnd, cur.crossStart - prev.crossEnd))
            if (!isBubbleAssistedPair(prev, cur, pairChar, pairGap, isVertical)) return false
        }
        val bodyProjs = bodyIndices.map { projections.getValue(it) }
        val bodyMinFont = bodyIndices.minOf { regions[it].quad.fontSize }
        val driftTol = max(charGapTolerance2, bodyMinFont * 1.15f)
        fun range(value: (Projection) -> Float) = bodyProjs.maxOf(value) - bodyProjs.minOf(value)
        if (range { it.start } <= driftTol ||
            range { it.center } <= driftTol ||
            (!isVertical && range { it.end } <= driftTol)
        ) {
            return true
        }
        val widest = bodyProjs.maxBy { it.end - it.start }
        val widestLen = widest.end - widest.start
        return widestLen > 0f &&
            bodyProjs.all { it.center in widest.start..widest.end } &&
            range { it.center } <= max(widestLen * 0.35f, bodyMinFont * 1.5f)
    }

    /**
     * Prevents non-adjacent lines from skip-connecting over an intervening box sitting between them
     * along the cross-axis (e.g. top+bottom short lines skipping over a wider middle line).
     */
    private fun hasInterveningBox(
        regions: List<TextRegion>,
        aIndex: Int,
        bIndex: Int
    ): Boolean {
        val a = regions[aIndex]
        val b = regions[bIndex]
        val aSquare = a.quad.aspectRatio < ASPECT_RATIO_TOL
        val bSquare = b.quad.aspectRatio < ASPECT_RATIO_TOL
        val vertical = if (!aSquare) a.quad.isVertical else b.quad.isVertical
        val angle = (quadTopEdgeAngle(a.quad) + quadTopEdgeAngle(b.quad)) / 2f
        val pa = projected(a, vertical, angle)
        val pb = projected(b, vertical, angle)
        val cA = (pa.crossStart + pa.crossEnd) / 2f
        val cB = (pb.crossStart + pb.crossEnd) / 2f
        val loC = min(cA, cB)
        val hiC = max(cA, cB)
        val minCross = min(pa.crossEnd - pa.crossStart, pb.crossEnd - pb.crossStart)
        if (hiC - loC <= minCross * 0.7f) return false

        val unionMajorStart = min(pa.start, pb.start)
        val unionMajorEnd = max(pa.end, pb.end)
        val minABMajor = min(pa.end - pa.start, pb.end - pb.start)
        val loCrossBound = loC + minCross * 0.35f
        val hiCrossBound = hiC - minCross * 0.35f

        for (k in regions.indices) {
            if (k == aIndex || k == bIndex) continue
            val rk = regions[k]
            val pk = projected(rk, vertical, angle)
            if (rubyOf(rk, a, pk, pa) || rubyOf(rk, b, pk, pb)) continue
            val cK = (pk.crossStart + pk.crossEnd) / 2f
            if (cK <= loCrossBound || cK >= hiCrossBound) continue
            val majorOverlap = min(pk.end, unionMajorEnd) - max(pk.start, unionMajorStart)
            val refLen = min(minABMajor, pk.end - pk.start)
            if (refLen > 0f && majorOverlap >= refLen * 0.30f) {
                return true
            }
        }
        return false
    }

    private fun rubyOf(small:TextRegion,large:TextRegion,s:Projection,l:Projection):Boolean =
        small.quad.fontSize<large.quad.fontSize*.7f && s.start>=l.start && s.end<=l.end &&
            min(s.crossEnd,l.crossEnd)-max(s.crossStart,l.crossStart)>=(s.crossEnd-s.crossStart)*.25f

    // ========== splitTextRegion：连续阅读顺序与整段对齐 ==========

    /**
     * 拆分过大的文本区域。
     *
     * 核心思路：按阅读顺序排序后，**只在相邻行/列之间找断点**（相邻间隙显著偏大处切分）。
     * 绝不使用全对全 MST 建边——那会在不相邻的行之间连接（长行中心偏右、短行中心偏左，
     * 中心距离把"长行+长行"或"短行+短行"误连），导致交叉合并（如用户日志：
     * [4]长行被单独拆出、[5][6][7]短行连成错误一行，而 [4]+[5] 明明是一句话）。
     *
     * 排序后组内成员必然连续，从根本上杜绝交叉：结果只能是"相邻的行合并"或"整块合并"。
     */
    private fun splitTextRegion(
        regions: List<TextRegion>,
        connectedIndices: Set<Int>,
        verticalDirection: TextDirection = TextDirection.VERTICAL_RL,
        sameBubbleLobe: (Int, Int) -> Boolean = { _, _ -> false },
        bubbleLobeSplit: (Int, Int) -> Boolean = { _, _ -> false }
    ): List<Set<Int>> {
        val indices = connectedIndices.toList()
        if (indices.size == 1) return listOf(setOf(indices[0]))

        if (indices.size == 2) {
            if (bubbleLobeSplit(indices[0], indices[1])) {
                return listOf(setOf(indices[0]), setOf(indices[1]))
            }
            // 2 元素组件无传递性：能组成连通分量说明 canMergeRegion 已认可这对
            // （投影行列间隙 < 0.6×字符宽 + 字号/方向/对齐校验）。阶段二在此没有"防过度合并"
            // 职责，直接保留——旧实现用中心距离 < 1.5×字号 重判，与 canMerge 的 AABB 间隙
            // 指标矛盾，导致竖排相邻行（如 [2][3]、[7][8]）被错误拆开。
            if (debugEnabled) LogCollector.d(TAG, "splitTextRegion[2]: keep（canMerge 已认可）")
            return listOf(setOf(indices[0], indices[1]))
        }

        // 方向投票（只统计有明确方向的框，正方形不参与）
        val directional = indices.filter { regions[it].quad.aspectRatio >= ASPECT_RATIO_TOL }
        val voters = if (directional.isNotEmpty()) directional else indices
        val vCount = voters.count { regions[it].quad.isVertical }
        val isVertical = vCount > voters.size - vCount

        // 按阅读顺序排序：横排 top→bottom（同 top 用 x 二级），竖排按列序
        // （VERTICAL_RL 右→左 / VERTICAL_LR 左→右；同列用 y 二级）
        val isRl = verticalDirection != TextDirection.VERTICAL_LR
        val sorted = if (isVertical) {
            indices.sortedWith(Comparator { a, b ->
                val xa = if (isRl) -regions[a].quad.aabb.right else regions[a].quad.aabb.left
                val xb = if (isRl) -regions[b].quad.aabb.right else regions[b].quad.aabb.left
                if (xa != xb) xa.compareTo(xb)
                else regions[a].quad.aabb.top.compareTo(regions[b].quad.aabb.top)
            })
        } else {
            indices.sortedWith(Comparator { a, b ->
                val ya = regions[a].quad.aabb.top
                val yb = regions[b].quad.aabb.top
                if (ya != yb) ya.compareTo(yb)
                else regions[a].quad.aabb.left.compareTo(regions[b].quad.aabb.left)
            })
        }

        val angle=indices.map { quadTopEdgeAngle(regions[it].quad) }.average().toFloat()
        val projections=sorted.associateWith { projected(regions[it],isVertical,angle) }
        val result=mutableListOf<Set<Int>>()
        var current=linkedSetOf<Int>()
        for(index in sorted) {
            val candidate=current+index
            val minFont=candidate.minOf { regions[it].quad.fontSize }
            val maxFont=candidate.maxOf { regions[it].quad.fontSize }
            val previous=current.lastOrNull()
            val crossesLobe = current.any { bubbleLobeSplit(it, index) }
            val linked = previous == null || (!crossesLobe && canMergeRegion(
                regions[previous],
                regions[index],
                previous,
                index,
                sameBubbleLobe(previous, index),
                bubbleLobeSplit(previous, index)
            ))
            val body=candidate.filter { small -> candidate.none { large -> small!=large &&
                rubyOf(regions[small],regions[large],projections.getValue(small),projections.getValue(large)) } }
            val bodyProjs = body.map { projections.getValue(it) }
            val bodyMinFont = body.minOf { regions[it].quad.fontSize }
            val alignOk = aligned(bodyProjs, bodyMinFont, isVertical) ||
                tightParagraphAligned(body.map { regions[it] }, bodyProjs, bodyMinFont) ||
                bubbleAssistedParagraphOk(body, regions, projections, isVertical, sameBubbleLobe)
            if (current.isNotEmpty() && (!linked || crossesLobe || minFont <= 0f || maxFont / minFont > FONT_SIZE_RATIO_AA || !alignOk)) {
                result+=current
                current=linkedSetOf()
            }
            current+=index
        }
        if(current.isNotEmpty())result+=current
        return result
    }

    private class BubbleMaskComponents(
        private val regionLabels: IntArray,
        private val labels: IntArray,
        private val gw: Int,
        private val gh: Int,
        private val step: Int,
        private val w: Int,
        private val h: Int
    ) {
        fun sameBubble(i: Int, j: Int): Boolean {
            val li = regionLabels[i]
            return li > 0 && li == regionLabels[j]
        }

        fun sameBubbleLobe(i: Int, j: Int, regions: List<TextRegion>): Boolean =
            sameBubble(i, j) && !isLobeSplit(i, j, regions)

        private fun labelAtProjected(
            cross: Float,
            major: Float,
            vertical: Boolean,
            cosA: Float,
            sinA: Float
        ): Int {
            val rx = if (vertical) cross else major
            val ry = if (vertical) major else cross
            val imgX = (rx * cosA - ry * sinA).toInt()
            val imgY = (rx * sinA + ry * cosA).toInt()
            if (imgX !in 0 until w || imgY !in 0 until h) return 0
            return labels[(imgY / step).coerceIn(0, gh - 1) * gw + (imgX / step).coerceIn(0, gw - 1)]
        }

        private fun maskSpanAt(
            lbl: Int,
            cross: Float,
            majorSeed: Float,
            majorMinLimit: Float,
            majorMaxLimit: Float,
            vertical: Boolean,
            cosA: Float,
            sinA: Float
        ): Float {
            val stepF = step.toFloat().coerceAtLeast(1f)
            var seed = majorSeed
            if (labelAtProjected(cross, seed, vertical, cosA, sinA) != lbl) {
                var found = false
                for (delta in listOf(-stepF, stepF, -2f * stepF, 2f * stepF)) {
                    val candidate = majorSeed + delta
                    if (candidate in majorMinLimit..majorMaxLimit &&
                        labelAtProjected(cross, candidate, vertical, cosA, sinA) == lbl
                    ) {
                        seed = candidate
                        found = true
                        break
                    }
                }
                if (!found) return 0f
            }
            var lo = seed
            while (lo - stepF >= majorMinLimit && labelAtProjected(cross, lo - stepF, vertical, cosA, sinA) == lbl) {
                lo -= stepF
            }
            var hi = seed
            while (hi + stepF <= majorMaxLimit && labelAtProjected(cross, hi + stepF, vertical, cosA, sinA) == lbl) {
                hi += stepF
            }
            return hi - lo + stepF
        }

        /**
         * Detects a pinched waist or diagonal out-of-mask lobe step between two regions sharing
         * one connected BubblePop component, preventing cross-lobe double-bubble merging.
         */
        fun isLobeSplit(i: Int, j: Int, regions: List<TextRegion>): Boolean {
            val lbl = regionLabels[i]
            if (lbl <= 0 || lbl != regionLabels[j]) return false
            val a = regions[i]
            val b = regions[j]
            val charSize = min(a.quad.fontSize, b.quad.fontSize)
            if (charSize <= 0f) return false
            val aSquare = a.quad.aspectRatio < ASPECT_RATIO_TOL
            val vertical = if (!aSquare) a.quad.isVertical else b.quad.isVertical
            val angle = (quadTopEdgeAngle(a.quad) + quadTopEdgeAngle(b.quad)) / 2f
            val cosA = kotlin.math.cos(angle)
            val sinA = kotlin.math.sin(angle)
            val pa = projected(a, vertical, angle)
            val pb = projected(b, vertical, angle)
            val cA = (pa.crossStart + pa.crossEnd) / 2f
            val cB = (pb.crossStart + pb.crossEnd) / 2f
            val crossDist = abs(cB - cA)
            if (crossDist < step * 2f) return false

            // 信号 A：两段之间的气泡掩膜截面显著收窄（凹腰缩颈）
            val majorMin = min(pa.start, pb.start) - charSize * 2.5f
            val majorMax = max(pa.end, pb.end) + charSize * 2.5f
            val spanA = maskSpanAt(lbl, cA, pa.center, majorMin, majorMax, vertical, cosA, sinA)
            val spanB = maskSpanAt(lbl, cB, pb.center, majorMin, majorMax, vertical, cosA, sinA)
            val refSpan = min(spanA, spanB)
            if (refSpan > charSize * 1.2f) {
                val steps = max(4, (crossDist / step).toInt().coerceAtMost(24))
                var minGapSpan = refSpan
                for (k in 1 until steps) {
                    val t = k.toFloat() / steps
                    val c = cA + (cB - cA) * t
                    val mSeed = pa.center + (pb.center - pa.center) * t
                    val gapSpan = maskSpanAt(lbl, c, mSeed, majorMin, majorMax, vertical, cosA, sinA)
                    if (gapSpan < minGapSpan) minGapSpan = gapSpan
                }
                if (minGapSpan < refSpan * 0.72f) return true
            }

            // 信号 B：同向错位下对角端点落出气泡掩膜之外（无明显缩腰的 Z 形/斜拼双瓣）
            val startDiff = pb.start - pa.start
            val endDiff = pb.end - pa.end
            val sameDirection = (startDiff > 0f && endDiff > 0f) || (startDiff < 0f && endDiff < 0f)
            if (sameDirection && max(abs(startDiff), abs(endDiff)) > charSize * 0.65f) {
                val (hiP, hiC, loP, loC) = if (pa.start <= pb.start) {
                    arrayOf(pa, cA, pb, cB)
                } else {
                    arrayOf(pb, cB, pa, cA)
                }
                val hiProj = hiP as Projection
                val hiCross = hiC as Float
                val loProj = loP as Projection
                val loCross = loC as Float
                val probeHiMajor = hiProj.start + min(charSize * 0.35f, (hiProj.end - hiProj.start) * 0.15f)
                val probeLoMajor = loProj.end - min(charSize * 0.35f, (loProj.end - loProj.start) * 0.15f)
                val hiOut = labelAtProjected(loCross, probeHiMajor, vertical, cosA, sinA) != lbl
                val loOut = labelAtProjected(hiCross, probeLoMajor, vertical, cosA, sinA) != lbl
                if ((hiOut && loOut) || ((hiOut || loOut) && abs(pa.center - pb.center) > charSize * 0.85f)) {
                    return true
                }
            }
            return false
        }

        companion object {
            fun build(regions: List<TextRegion>, bubbleMask: BubbleMaskPage?): BubbleMaskComponents? {
                if (bubbleMask == null || regions.isEmpty()) return null
                val w = bubbleMask.width
                val h = bubbleMask.height
                if (w <= 0 || h <= 0 || bubbleMask.mask.size < w * h) return null
                val step = max(1, max(w, h) / 640)
                val gw = (w + step - 1) / step
                val gh = (h + step - 1) / step
                val gridCount = gw * gh
                val labels = IntArray(gridCount)
                val mask = bubbleMask.mask
                val queue = IntArray(gridCount)
                var nextLabel = 0
                val halfStep = step / 2

                for (gy in 0 until gh) {
                    val srcY = min(h - 1, gy * step + halfStep)
                    val srcRow = srcY * w
                    val gridRow = gy * gw
                    for (gx in 0 until gw) {
                        val gIdx = gridRow + gx
                        if (labels[gIdx] != 0) continue
                        val srcX = min(w - 1, gx * step + halfStep)
                        if (mask[srcRow + srcX].toInt() == 0) continue
                        nextLabel++
                        var head = 0
                        var tail = 0
                        labels[gIdx] = nextLabel
                        queue[tail++] = gIdx
                        while (head < tail) {
                            val cur = queue[head++]
                            val cx = cur % gw
                            val cy = cur / gw
                            if (cx > 0) {
                                val nIdx = cur - 1
                                val nx = min(w - 1, (cx - 1) * step + halfStep)
                                val ny = min(h - 1, cy * step + halfStep)
                                if (labels[nIdx] == 0 && mask[ny * w + nx].toInt() != 0) {
                                    labels[nIdx] = nextLabel
                                    queue[tail++] = nIdx
                                }
                            }
                            if (cx + 1 < gw) {
                                val nIdx = cur + 1
                                val nx = min(w - 1, (cx + 1) * step + halfStep)
                                val ny = min(h - 1, cy * step + halfStep)
                                if (labels[nIdx] == 0 && mask[ny * w + nx].toInt() != 0) {
                                    labels[nIdx] = nextLabel
                                    queue[tail++] = nIdx
                                }
                            }
                            if (cy > 0) {
                                val nIdx = cur - gw
                                val nx = min(w - 1, cx * step + halfStep)
                                val ny = min(h - 1, (cy - 1) * step + halfStep)
                                if (labels[nIdx] == 0 && mask[ny * w + nx].toInt() != 0) {
                                    labels[nIdx] = nextLabel
                                    queue[tail++] = nIdx
                                }
                            }
                            if (cy + 1 < gh) {
                                val nIdx = cur + gw
                                val nx = min(w - 1, cx * step + halfStep)
                                val ny = min(h - 1, (cy + 1) * step + halfStep)
                                if (labels[nIdx] == 0 && mask[ny * w + nx].toInt() != 0) {
                                    labels[nIdx] = nextLabel
                                    queue[tail++] = nIdx
                                }
                            }
                        }
                    }
                }
                if (nextLabel == 0) return null

                val regionLabels = IntArray(regions.size)
                val weights = floatArrayOf(0.25f, 0.5f, 0.75f)
                val counts = HashMap<Int, Int>(4)
                for (rIdx in regions.indices) {
                    val pts = regions[rIdx].quad.pts
                    val p0 = pts[0]; val p1 = pts[1]; val p2 = pts[2]; val p3 = pts[3]
                    counts.clear()
                    var bestLabel = 0
                    var bestCount = 0
                    for (v in weights) {
                        for (u in weights) {
                            val px = ((1f - u) * (1f - v) * p0.x + u * (1f - v) * p1.x +
                                u * v * p2.x + (1f - u) * v * p3.x).toInt().coerceIn(0, w - 1)
                            val py = ((1f - u) * (1f - v) * p0.y + u * (1f - v) * p1.y +
                                u * v * p2.y + (1f - u) * v * p3.y).toInt().coerceIn(0, h - 1)
                            val lbl = labels[(py / step).coerceIn(0, gh - 1) * gw + (px / step).coerceIn(0, gw - 1)]
                            if (lbl > 0) {
                                val c = (counts[lbl] ?: 0) + 1
                                counts[lbl] = c
                                if (c > bestCount) {
                                    bestCount = c
                                    bestLabel = lbl
                                }
                            }
                        }
                    }
                    regionLabels[rIdx] = bestLabel
                }
                return BubbleMaskComponents(regionLabels, labels, gw, gh, step, w, h)
            }
        }
    }

    // ========== merge 主入口 ==========

    /**
     * 主入口：合并 text regions 为文本组。
     *
     * @param regions 待合并的 text region 列表
     * @param params 可调参数（不传则使用当前 refreshParams 后的值）
     * @return 合并后的 text region groups（按阅读顺序：横排 top→bottom，竖排 right→left）
     */
    fun merge(
        regions: List<TextRegion>,
        params: MergeParams = MergeParams(discardConnectionGap, charGapTolerance2),
        verticalDirection: TextDirection = TextDirection.VERTICAL_RL,
        source: android.graphics.Bitmap? = null,
        bubbleMask: BubbleMaskPage? = null
    ): List<TextRegionGroup> {
        if (regions.isEmpty()) return emptyList()

        // 临时覆盖可调参数
        val savedGap = discardConnectionGap
        val savedGap2 = charGapTolerance2
        discardConnectionGap = params.discardConnectionGap
        charGapTolerance2 = params.charGapTolerance2

        try {
            if (regions.size == 1) {
                val region = regions[0]
                val rect = region.quad.aabb
                val quadPoints = arrayOf(
                    PointF(rect.left.toFloat(), rect.top.toFloat()),
                    PointF(rect.right.toFloat(), rect.top.toFloat()),
                    PointF(rect.right.toFloat(), rect.bottom.toFloat()),
                    PointF(rect.left.toFloat(), rect.bottom.toFloat())
                )
                val direction = if (region.quad.isVertical) verticalDirection else TextDirection.HORIZONTAL
                return listOf(
                    TextRegionGroup(
                        rect = rect,
                        quadPoints = quadPoints,
                        texts = listOf(region.text ?: ""),
                        direction = direction,
                        fontSize = region.quad.fontSize,
                        angle = quadTopEdgeAngleDeg(region.quad),
                        score = region.score,
                        center = PointF(rect.exactCenterX(), rect.exactCenterY()),
                        members = listOf(region),
                        memberIndices = listOf(0)
                    )
                )
            }

            if (debugEnabled) LogCollector.d(TAG, "merge: 输入 ${regions.size} 个 region")

            // 合并开关：关闭时跳过合并，每个 region 独立成组（表格/多栏等场景）
            if (!mergeEnabled) {
                if (debugEnabled) LogCollector.d(TAG, "merge: 合并已关闭（Manga_Text_Merge=false），每个 region 独立")
                return regions.mapIndexed { idx, region ->
                    val rect = region.quad.aabb
                    val quadPoints = arrayOf(
                        PointF(rect.left.toFloat(), rect.top.toFloat()),
                        PointF(rect.right.toFloat(), rect.top.toFloat()),
                        PointF(rect.right.toFloat(), rect.bottom.toFloat()),
                        PointF(rect.left.toFloat(), rect.bottom.toFloat())
                    )
                    val direction = if (region.quad.isVertical) verticalDirection else TextDirection.HORIZONTAL
                    TextRegionGroup(
                        rect = rect,
                        quadPoints = quadPoints,
                        texts = listOf(region.text ?: ""),
                        direction = direction,
                        fontSize = region.quad.fontSize,
                        angle = quadTopEdgeAngleDeg(region.quad),
                        score = region.score,
                        center = PointF(rect.exactCenterX(), rect.exactCenterY()),
                        members = listOf(region),
                        memberIndices = listOf(idx)
                    )
                }
            }

            // The source can veto an edge; geometric proximity alone cannot cross an outline.
            val barrier=source?.let { SourceMergeBarrier(it,regions) }
            val bubbleComponents = BubbleMaskComponents.build(regions, bubbleMask)
            val sameBubbleLobe: (Int, Int) -> Boolean =
                bubbleComponents?.let { bc -> { i, j -> bc.sameBubbleLobe(i, j, regions) } } ?: { _, _ -> false }
            val bubbleLobeSplit: (Int, Int) -> Boolean =
                bubbleComponents?.let { bc -> { i, j -> bc.isLobeSplit(i, j, regions) } } ?: { _, _ -> false }
            // Step 1: canMergeRegion 建图 → 连通分量（禁止跳过中间框跨行直连）
            val n = regions.size
            val adjacency = Array(n) { mutableSetOf<Int>() }
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    if (canMergeRegion(regions[i], regions[j], i, j, sameBubbleLobe(i, j), bubbleLobeSplit(i, j)) &&
                        !hasInterveningBox(regions, i, j) &&
                        barrier?.allows(i,j)!=false) {
                        adjacency[i].add(j)
                        adjacency[j].add(i)
                    }
                }
            }

            val visited = BooleanArray(n)
            val connectedComponents = mutableListOf<Set<Int>>()
            for (i in 0 until n) {
                if (visited[i]) continue
                val component = mutableSetOf<Int>()
                val queue = ArrayDeque<Int>()
                queue.add(i)
                visited[i] = true
                while (queue.isNotEmpty()) {
                    val node = queue.removeFirst()
                    component.add(node)
                    for (neighbor in adjacency[node]) {
                        if (!visited[neighbor]) {
                            visited[neighbor] = true
                            queue.add(neighbor)
                        }
                    }
                }
                connectedComponents.add(component)
            }
            if (debugEnabled) LogCollector.d(TAG, "merge: 连通分量 ${connectedComponents.size} 个")

            // Step 2: ordered splitting. A third member must not bridge an image veto or double-lobe split.
            val regionIndices = mutableListOf<Set<Int>>()
            for (component in connectedComponents) {
                for (segment in splitTextRegion(regions, component, verticalDirection, sameBubbleLobe, bubbleLobeSplit)) {
                    var current = linkedSetOf<Int>()
                    for (index in segment) {
                        if (current.any { barrier?.allows(it, index) == false || bubbleLobeSplit(it, index) }) {
                            regionIndices += current
                            current = linkedSetOf()
                        }
                        current += index
                    }
                    if (current.isNotEmpty()) regionIndices += current
                }
            }
            if (debugEnabled) LogCollector.d(TAG, "merge: 拆分后 ${regionIndices.size} 个区域")

            // Step 3: 方向投票 + 排序 + 合并
            val result = mutableListOf<TextRegionGroup>()
            for (nodeSet in regionIndices) {
                val nodes = nodeSet.toList()
                val members = nodes.map { regions[it] }

                // 方向投票（只统计有明确方向的框，正方形不参与投票）
                val directionalMembers = members.filter { it.quad.aspectRatio >= ASPECT_RATIO_TOL }
                val voters = if (directionalMembers.isNotEmpty()) directionalMembers else members
                val directionCounts = voters.groupBy { it.quad.isVertical }.mapValues { it.value.size }
                val majorityVertical = (directionCounts[true] ?: 0) > (directionCounts[false] ?: 0)
                val direction = if (majorityVertical) verticalDirection else TextDirection.HORIZONTAL

                // 按方向排序（同行/列时用 x/y 坐标做二级排序，保证稳定性）
                val sortedNodes = if (direction == TextDirection.HORIZONTAL) {
                    nodes.sortedWith(Comparator { a, b ->
                        val ya = regions[a].quad.centroidY
                        val yb = regions[b].quad.centroidY
                        if (ya != yb) ya.compareTo(yb) else regions[a].quad.centroidX.compareTo(regions[b].quad.centroidX)
                    })
                } else {
                    // RL = centroidX 降序（右列先）；LR = 升序。统一写成「升序 + RL 取反」，
                    // 避免两条分支各写一个方向、再把极性写反（本行出过这个错）。
                    val isRl = verticalDirection != TextDirection.VERTICAL_LR
                    nodes.sortedWith(Comparator { a, b ->
                        val xa = if (isRl) -regions[a].quad.centroidX else regions[a].quad.centroidX
                        val xb = if (isRl) -regions[b].quad.centroidX else regions[b].quad.centroidX
                        if (xa != xb) xa.compareTo(xb) else regions[a].quad.centroidY.compareTo(regions[b].quad.centroidY)
                    })
                }

                // AABB union
                val aabbs = sortedNodes.map { regions[it].quad.aabb }
                val unionRect = Rect(
                    aabbs.minOf { it.left },
                    aabbs.minOf { it.top },
                    aabbs.maxOf { it.right },
                    aabbs.maxOf { it.bottom }
                )

                val combinedTexts = sortedNodes.map { regions[it].text ?: "" }
                val minFontSize = members.minOf { it.quad.fontSize }
                val avgScore = members.map { it.score }.average().toFloat()
                val weightedAngle = weightedAverage(
                    members.map { quadTopEdgeAngleDeg(it.quad) },
                    members.map { it.quad.fontSize }
                )
                val mergedCenter = PointF(unionRect.exactCenterX(), unionRect.exactCenterY())

                // 中心加权 quad 角点（简化版：用 unionRect）
                val quadPoints = arrayOf(
                    PointF(unionRect.left.toFloat(), unionRect.top.toFloat()),
                    PointF(unionRect.right.toFloat(), unionRect.top.toFloat()),
                    PointF(unionRect.right.toFloat(), unionRect.bottom.toFloat()),
                    PointF(unionRect.left.toFloat(), unionRect.bottom.toFloat())
                )

                result.add(TextRegionGroup(
                    rect = unionRect,
                    quadPoints = quadPoints,
                    texts = combinedTexts,
                    direction = direction,
                    fontSize = minFontSize,
                    angle = weightedAngle,
                    score = avgScore,
                    center = mergedCenter,
                    members = members,
                    memberIndices = sortedNodes
                ))

                if (debugEnabled) {
                    // 组编号（result 顺序 index）+ 组内成员原始索引，与调试面板标签对应
                    val idx = result.size - 1
                    val memberStr = sortedNodes.joinToString(",")
                    LogCollector.d(TAG, "merge: 组$idx 成员[$memberStr] ${members.size}行, dir=$direction, " +
                            "fs=${String.format("%.1f", minFontSize)}, text='${combinedTexts.first().take(20)}'")
                }
            }

            if (debugEnabled) LogCollector.d(TAG, "merge: 输出 ${result.size} 个文本区域")
            return result
        } finally {
            // 恢复参数
            if (params.discardConnectionGap != savedGap ||
                params.charGapTolerance2 != savedGap2) {
                discardConnectionGap = savedGap
                charGapTolerance2 = savedGap2
            }
        }
    }
}
