package com.moe.starflow.manga.merge

import android.content.Context
import android.graphics.PointF
import android.graphics.Rect
import com.moe.starflow.manga.render.erase.BubbleMaskPage
import com.moe.starflow.manga.types.*
import com.moe.starflow.utils.LogCollector
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * PP-OCRv5/v6 文字行/区域合并器（有无 BubblePop 辅助均适用）。
 *
 * 合并管线：
 * - 预处理 0A：竖排振假名（ルビ）识别与归附（不阻挡主列、补偿列距、保留擦除几何、译文剔除防重复）
 * - 预处理 0B：同列/同行断裂续接（修复竖排同列上下断、列尾单字误判横排、横排标点断行）
 * - 阶段 1：距离—对齐连续耦合建图（`lineGapFactor` + `alignToleranceFactor` 直控；无 BP 时复用源图同底无墙走廊）
 * - 阶段 2：按投影法向中心排序后连续分段校验（防跨墙/跨双瓣/渐进漂移/跨字号桥接）
 * - 阶段 3：还原原始成员（含归附振假名）并按阅读顺序组装 [TextRegionGroup]
 */
object TextRegionMerger {

    private const val TAG = "TextRegionMerger"

    // ========== 核心几何常数 ==========
    private const val ASPECT_RATIO_TOL = 1.45f        // 短框/近似正方形方向容忍上限
    private const val SHORT_BOX_LEN_FACTOR = 1.85f    // 短词（1~2字）允许随邻近明确方向走
    private const val FONT_SIZE_RATIO_AA = 2.0f       // 主体行字号比上限
    private const val TILTED_ANGLE_DIFF_MAX = 15f     // 倾斜角度差上限
    private const val TILTED_FS_DIFF_MAX = 0.65f      // 倾斜字号差比上限（避免 3.5° 框抖动 + 4px 高度差误拆同泡）

    // ========== 可调参数 ==========
    @Volatile private var discardConnectionGap: Float = MergeParams.DISCARD_CONNECTION_GAP_DEFAULT
    @Volatile private var charGapTolerance2: Float = MergeParams.CHAR_GAP_TOLERANCE2_DEFAULT
    @Volatile private var lineGapFactor: Float = MergeParams.LINE_GAP_FACTOR_DEFAULT
    @Volatile private var alignToleranceFactor: Float = MergeParams.ALIGN_TOLERANCE_FACTOR_DEFAULT
    @Volatile private var debugEnabled: Boolean = false
    /** 文本合并总开关：关闭时跳过合并（每个区域独立成组），适合表格/多栏等场景 */
    @Volatile private var mergeEnabled: Boolean = true

    fun enableDebugLogging(enabled: Boolean) {
        debugEnabled = enabled
    }

    fun isMergeEnabled(): Boolean = mergeEnabled

    fun refreshParams(context: Context) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        lineGapFactor = prefs.getFloat(
            MergeParams.KEY_LINE_GAP_FACTOR,
            MergeParams.LINE_GAP_FACTOR_DEFAULT
        ).coerceIn(MergeParams.MIN_LINE_GAP_FACTOR, MergeParams.MAX_LINE_GAP_FACTOR)
        alignToleranceFactor = prefs.getFloat(
            MergeParams.KEY_ALIGN_TOLERANCE,
            MergeParams.ALIGN_TOLERANCE_FACTOR_DEFAULT
        ).coerceIn(MergeParams.MIN_ALIGN_TOLERANCE, MergeParams.MAX_ALIGN_TOLERANCE)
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

    fun resetParams(context: Context) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit()
            .putFloat(MergeParams.KEY_LINE_GAP_FACTOR, MergeParams.LINE_GAP_FACTOR_DEFAULT)
            .putFloat(MergeParams.KEY_ALIGN_TOLERANCE, MergeParams.ALIGN_TOLERANCE_FACTOR_DEFAULT)
            .putFloat("merge_discard_gap", MergeParams.DISCARD_CONNECTION_GAP_DEFAULT)
            .putFloat("merge_char_gap2", MergeParams.CHAR_GAP_TOLERANCE2_DEFAULT)
            .apply()
        refreshParams(context)
    }

    // ========== 几何与投影工具 ==========

    private fun weightedAverage(values: List<Float>, weights: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val totalWeight = weights.sum()
        if (totalWeight <= 0f) return values.average().toFloat()
        return values.zip(weights).sumOf { (v, w) -> (v * w).toDouble() }.toFloat() / totalWeight
    }

    private fun aabbDistance(a: TextRegion, b: TextRegion): Float {
        val ra = a.quad.aabb
        val rb = b.quad.aabb
        val dx = max(0, max(rb.left - ra.right, ra.left - rb.right))
        val dy = max(0, max(rb.top - ra.bottom, ra.top - rb.bottom))
        return max(dx, dy).toFloat()
    }

    private fun quadTopEdgeAngle(quad: QuadBox): Float {
        val topDx = quad.pts[1].x - quad.pts[0].x
        val topDy = quad.pts[1].y - quad.pts[0].y
        return atan2(topDy, topDx)
    }

    private fun angleDiffRad(a: Float, b: Float): Float {
        var diff = a - b
        val twoPi = (2.0 * PI).toFloat()
        val pi = PI.toFloat()
        while (diff > pi) diff -= twoPi
        while (diff < -pi) diff += twoPi
        return diff
    }

    private fun circularMeanAngle(a: Float, b: Float): Float =
        atan2(sin(a) + sin(b), cos(a) + cos(b))

    private fun circularMeanAngle(angles: Iterable<Float>): Float {
        var sumSin = 0.0
        var sumCos = 0.0
        for (a in angles) {
            sumSin += sin(a.toDouble())
            sumCos += cos(a.toDouble())
        }
        return atan2(sumSin, sumCos).toFloat()
    }

    private fun validFontSize(fs: Float): Boolean = fs.isFinite() && fs > 0f

    private fun quadTopEdgeAngleDeg(quad: QuadBox): Float {
        var angleDeg = quadTopEdgeAngle(quad) * 180f / PI.toFloat()
        if (abs(angleDeg) <= 3f) angleDeg = 0f
        return angleDeg
    }

    private fun isApproxAxisAligned(quad: QuadBox): Boolean {
        val angleDeg = abs(quadTopEdgeAngle(quad)) * 180f / PI.toFloat()
        val normalized = angleDeg % 180f
        return normalized <= 3f || normalized >= 177f
    }

    private fun isShortOrSquare(region: TextRegion): Boolean {
        val q = region.quad
        if (q.aspectRatio < ASPECT_RATIO_TOL) return true
        val fs = q.fontSize
        if (!validFontSize(fs)) return true
        val majorLen = max(q.aabb.width(), q.aabb.height()).toFloat()
        return majorLen <= fs * SHORT_BOX_LEN_FACTOR
    }

    /** Major axis is along the text; cross axis advances to the next line/column. */
    private data class Projection(val start: Float, val end: Float, val crossStart: Float, val crossEnd: Float) {
        val center get() = (start + end) / 2f
        val len get() = (end - start).coerceAtLeast(0f)
        val crossCenter get() = (crossStart + crossEnd) / 2f
        val crossLen get() = (crossEnd - crossStart).coerceAtLeast(0f)
    }

    private fun projected(region: TextRegion, vertical: Boolean, angle: Float): Projection {
        val c = cos(angle)
        val s = sin(angle)
        var minMajor = Float.POSITIVE_INFINITY
        var maxMajor = Float.NEGATIVE_INFINITY
        var minCross = Float.POSITIVE_INFINITY
        var maxCross = Float.NEGATIVE_INFINITY
        val pts = region.quad.pts
        for (i in pts.indices) {
            val pt = pts[i]
            val rx = pt.x * c + pt.y * s
            val ry = -pt.x * s + pt.y * c
            val major = if (vertical) ry else rx
            val cross = if (vertical) rx else ry
            if (major < minMajor) minMajor = major
            if (major > maxMajor) maxMajor = major
            if (cross < minCross) minCross = cross
            if (cross > maxCross) maxCross = cross
        }
        return Projection(minMajor, maxMajor, minCross, maxCross)
    }

    private fun majorOverlapRatio(pa: Projection, pb: Projection): Float {
        val overlap = max(0f, min(pa.end, pb.end) - max(pa.start, pb.start))
        val minLen = min(pa.len, pb.len)
        return if (minLen <= 0f) 0f else overlap / minLen
    }

    private fun majorIou(pa: Projection, pb: Projection): Float {
        val overlap = max(0f, min(pa.end, pb.end) - max(pa.start, pb.start))
        val unionLen = max(pa.end, pb.end) - min(pa.start, pb.start)
        return if (unionLen <= 0f) 0f else overlap / unionLen
    }

    // ========== 预处理 0A：竖排振假名（ルビ）识别与归附 ==========

    private data class RubyAttachments(
        val rubyToHost: Map<Int, Int>,
        val hostToRubies: Map<Int, List<Int>>
    )

    private fun isEnglishWordText(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        if (t.isEmpty() || t.startsWith("det#")) return false
        if (!t.all { it.code < 128 && (it.isLetterOrDigit() || it.isWhitespace() || it in ".,!?'\"-:") }) return false
        return t.count { it in 'A'..'Z' || it in 'a'..'z' } >= 3
    }

    private fun isPureJapaneseKana(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        if (t.isEmpty() || t.startsWith("det#")) return false
        var kanaCount = 0
        for (ch in t) {
            val isKana = ch in '\u3040'..'\u309F' || ch in '\u30A0'..'\u30FF' || ch == 'ー' || ch == '・'
            if (isKana) {
                kanaCount++
            } else if (!ch.isWhitespace()) {
                return false
            }
        }
        return kanaCount > 0
    }

    private fun hasCjkIdeograph(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        if (t.isEmpty() || t.startsWith("det#")) return false
        return t.any { ch -> ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' || ch == '々' }
    }

    private fun hasRecText(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        return t.isNotEmpty() && !t.startsWith("det#")
    }

    /**
     * 严格限定识别日漫竖排汉字右侧紧贴的窄小振假名（ルビ）：
     * - 不受主体 FONT_SIZE_RATIO_AA=2.0 截断，解决细小假名无法归附反倒阻断主列的问题；
     * - 容忍 DBNet unclip 1.6× 造成的轻度左右重叠与短假名宽度膨胀（0.62~0.78×宿主宽，同时严格约束高度与右侧贴边）；
     * - 允许竖排极小假名被误识为纯数字/极短噪声（如 "210"/"26"），仅排除明确 3 字母以上的英文词；
     * - 绝不误伤横排欧美/中韩漫画的大字上方正常小号正文。
     */
    private fun detectRubyAttachments(
        regions: List<TextRegion>,
        barrier: SourceMergeBarrier?,
        bubbleComponents: BubbleMaskComponents?
    ): RubyAttachments {
        val rubyToHost = LinkedHashMap<Int, Int>()
        for (sIdx in regions.indices) {
            val small = regions[sIdx]
            val smallFs = small.quad.fontSize
            if (!validFontSize(smallFs)) continue
            if (!small.quad.isVertical && small.quad.aspectRatio >= 1.35f) continue
            if (isEnglishWordText(small.text)) continue
            val sRect = small.quad.aabb
            val sH = sRect.height().coerceAtLeast(1).toFloat()
            val sCx = small.quad.centroidX
            val pureKana = isPureJapaneseKana(small.text)

            var bestHost = -1
            var bestDist = Float.MAX_VALUE
            for (hIdx in regions.indices) {
                if (hIdx == sIdx) continue
                val host = regions[hIdx]
                // 宿主必须是明确竖排主列
                if (!host.quad.isVertical || host.quad.aspectRatio < 1.35f) continue
                val hostFs = host.quad.fontSize
                if (!validFontSize(hostFs)) continue

                val hRect = host.quad.aabb
                val hH = hRect.height().coerceAtLeast(1).toFloat()
                if (sH > hH * 0.92f && smallFs > hostFs * 0.55f) continue
                val hostHasRealText = hasRecText(host.text)
                val hostHasKanji = hasCjkIdeograph(host.text)
                // 宿主已有真实识别文本且不含任何汉字时，右侧接近正文尺寸（>0.55×）的纯假名列属于正常台词而非振假名
                val allowRelaxedKanaRatio = pureKana && (!hostHasRealText || hostHasKanji)
                val isShortNonKana = sH <= hH * 0.35f && sH <= hostFs * 2.6f
                val maxFsRatio = when {
                    allowRelaxedKanaRatio && sH <= hH * 0.75f -> 0.78f
                    allowRelaxedKanaRatio -> 0.62f
                    isShortNonKana -> 0.68f
                    else -> 0.55f
                }
                if (smallFs > hostFs * maxFsRatio) continue

                // 纵向主轴需绝大部分落在宿主竖列内
                val vOverlap = min(sRect.bottom, hRect.bottom) - max(sRect.top, hRect.top)
                if (vOverlap < sH * 0.78f) continue
                if (sRect.top < hRect.top - smallFs * 0.40f || sRect.bottom > hRect.bottom + smallFs * 0.40f) continue

                // 横向位于宿主右侧（标准日漫振假名侧）：以宿主中轴与右沿做尺度不变锚定，避免被 unclip 膨胀切掉
                if (sCx <= host.quad.centroidX) continue
                if (sRect.left < host.quad.centroidX - hostFs * 0.08f) continue
                if (sRect.right < hRect.right - smallFs * 0.25f) continue
                val hGap = sRect.left - hRect.right
                val minAllowedGap = -max(smallFs * 0.95f, hostFs * 0.45f)
                val maxAllowedGap = if (smallFs > hostFs * 0.60f) smallFs * 0.40f else smallFs * 0.75f
                if (hGap < minAllowedGap || hGap > maxAllowedGap) continue

                if (bubbleComponents != null && bubbleComponents.inDistinctBubbles(sIdx, hIdx)) continue
                if (barrier?.allows(sIdx, hIdx) == false) continue
                val scoreDist = abs(hGap.toFloat())
                if (scoreDist < bestDist) {
                    bestDist = scoreDist
                    bestHost = hIdx
                }
            }
            if (bestHost >= 0) {
                rubyToHost[sIdx] = bestHost
            }
        }
        // 宿主锁定：若某列右侧自身已挂着更小的振假名（例如「我々の仕事は」右侧挂着「われわれ」），
        // 则它本身必然是正文主列，绝不允许再被当成左侧主列的振假名吞掉。
        val lockedHosts = HashSet<Int>()
        for ((rubyIdx, hostIdx) in rubyToHost) {
            val rFs = regions[rubyIdx].quad.fontSize
            val hFs = regions[hostIdx].quad.fontSize
            if (hFs > 0f && rFs <= hFs * 0.78f) {
                lockedHosts.add(hostIdx)
            }
        }
        val cleaned = rubyToHost
            .filterKeys { it !in lockedHosts }
            .let { step1 -> step1.filterValues { host -> host !in step1 } }
        val hostToRubies = LinkedHashMap<Int, MutableList<Int>>()
        for ((rubyIdx, hostIdx) in cleaned) {
            hostToRubies.getOrPut(hostIdx) { mutableListOf() }.add(rubyIdx)
        }
        return RubyAttachments(cleaned, hostToRubies)
    }

    // ========== 预处理 0B：同列 / 同行断裂续接 ==========

    private data class LogicalLine(
        val bodyIndices: List<Int>,
        val representative: TextRegion,
        val isVertical: Boolean,
        val rubies: List<Int>
    )

    private fun buildEnvelopeRegion(
        members: List<TextRegion>,
        vertical: Boolean
    ): TextRegion {
        if (members.size == 1) return members[0]
        val angle = circularMeanAngle(members.map { quadTopEdgeAngle(it.quad) })
        val projs = members.map { projected(it, vertical, angle) }
        val minM = projs.minOf { it.start }
        val maxM = projs.maxOf { it.end }
        val minC = projs.minOf { it.crossStart }
        val maxC = projs.maxOf { it.crossEnd }
        val cosA = cos(angle)
        val sinA = sin(angle)
        fun toImg(major: Float, cross: Float): PointF {
            val rx = if (vertical) cross else major
            val ry = if (vertical) major else cross
            return PointF(rx * cosA - ry * sinA, rx * sinA + ry * cosA)
        }
        val pts = if (vertical) {
            arrayOf(toImg(minM, minC), toImg(minM, maxC), toImg(maxM, maxC), toImg(maxM, minC))
        } else {
            arrayOf(toImg(minM, minC), toImg(maxM, minC), toImg(maxM, maxC), toImg(minM, maxC))
        }
        return TextRegion(
            quad = QuadBox(pts, text = members.joinToString("") { it.text ?: "" }),
            text = members.joinToString("") { it.text ?: "" },
            score = members.map { it.score }.average().toFloat(),
            sourceMemberId = members.first().sourceMemberId
        )
    }

    /**
     * 将同一竖列上下断裂或同一横行极窄断口的片段预合成逻辑行，
     * 解决竖排同列上下断与列尾单字误判横排（在有无 BP 模式下均生效）。
     */
    private fun buildCollinearChains(
        regions: List<TextRegion>,
        bodyIndices: List<Int>,
        rubies: RubyAttachments,
        barrier: SourceMergeBarrier?,
        bubbleComponents: BubbleMaskComponents?,
        params: MergeParams,
    ): List<LogicalLine> {
        val m = bodyIndices.size
        if (m == 0) return emptyList()
        val adj = Array(m) { mutableSetOf<Int>() }

        fun hasMajorIntervening(posA: Int, posB: Int, vertical: Boolean, angle: Float, pa: Projection, pb: Projection): Boolean {
            val gapStart = min(pa.end, pb.end)
            val gapEnd = max(pa.start, pb.start)
            if (gapEnd <= gapStart) return false
            val crossLo = max(pa.crossStart, pb.crossStart)
            val crossHi = min(pa.crossEnd, pb.crossEnd)
            val refCross = max(1f, min(pa.crossLen, pb.crossLen))
            for (k in 0 until m) {
                if (k == posA || k == posB) continue
                val pk = projected(regions[bodyIndices[k]], vertical, angle)
                val cOverlap = min(pk.crossEnd, crossHi) - max(pk.crossStart, crossLo)
                if (cOverlap < refCross * 0.35f) continue
                if (pk.center in gapStart..gapEnd) return true
            }
            return false
        }

        fun hasParallelStackNeighbors(
            posA: Int,
            posB: Int,
            vertical: Boolean,
            angle: Float,
            pa: Projection,
            pb: Projection,
            charSize: Float
        ): Boolean {
            val aFirst = pa.center <= pb.center
            val firstIdx = if (aFirst) bodyIndices[posA] else bodyIndices[posB]
            val secondIdx = if (aFirst) bodyIndices[posB] else bodyIndices[posA]
            val firstP = if (aFirst) pa else pb
            val secondP = if (aFirst) pb else pa
            val maxStackGap = charSize * max(params.lineGapFactor * 1.15f, 0.75f)
            var hasStrictFirst = false
            var hasStrictSecond = false
            var hasSpanning = false
            for (k in 0 until m) {
                if (k == posA || k == posB) continue
                val idxK = bodyIndices[k]
                val rk = regions[idxK]
                val fsK = rk.quad.fontSize
                if (!validFontSize(fsK)) continue
                val fsRatio = max(fsK, charSize) / min(fsK, charSize)
                if (fsRatio > 1.65f) continue
                if (!isShortOrSquare(rk) && rk.quad.isVertical != vertical) continue

                val pk = projected(rk, vertical, angle)
                val cGapFirst = max(0f, max(pk.crossStart - firstP.crossEnd, firstP.crossStart - pk.crossEnd))
                val cOvFirst = min(pk.crossEnd, firstP.crossEnd) - max(pk.crossStart, firstP.crossStart)
                val cGapSecond = max(0f, max(pk.crossStart - secondP.crossEnd, secondP.crossStart - pk.crossEnd))
                val cOvSecond = min(pk.crossEnd, secondP.crossEnd) - max(pk.crossStart, secondP.crossStart)
                val adjacentFirst = cOvFirst <= min(pk.crossLen, firstP.crossLen) * 0.35f && cGapFirst <= maxStackGap
                val adjacentSecond = cOvSecond <= min(pk.crossLen, secondP.crossLen) * 0.35f && cGapSecond <= maxStackGap
                if (!adjacentFirst && !adjacentSecond) continue

                val ovFirst = max(0f, min(pk.end, firstP.end) - max(pk.start, firstP.start))
                val ovSecond = max(0f, min(pk.end, secondP.end) - max(pk.start, secondP.start))
                val minLenFirst = max(1f, min(pk.len, firstP.len))
                val minLenSecond = max(1f, min(pk.len, secondP.len))
                if (ovFirst >= minLenFirst * 0.25f && ovSecond >= minLenSecond * 0.25f) {
                    hasSpanning = true
                    break
                }
                if (adjacentFirst &&
                    (bubbleComponents == null || !bubbleComponents.inDistinctBubbles(firstIdx, idxK)) &&
                    ovFirst >= minLenFirst * 0.45f &&
                    ovSecond <= minLenSecond * 0.10f &&
                    pk.end <= secondP.start + charSize * 0.15f
                ) {
                    hasStrictFirst = true
                }
                if (adjacentSecond &&
                    (bubbleComponents == null || !bubbleComponents.inDistinctBubbles(secondIdx, idxK)) &&
                    ovSecond >= minLenSecond * 0.45f &&
                    ovFirst <= minLenFirst * 0.10f &&
                    pk.start >= firstP.end - charSize * 0.15f
                ) {
                    hasStrictSecond = true
                }
            }
            return !hasSpanning && hasStrictFirst && hasStrictSecond
        }

        for (p1 in 0 until m) {
            val idxA = bodyIndices[p1]
            val a = regions[idxA]
            val fsA = a.quad.fontSize
            if (fsA <= 0f) continue
            for (p2 in p1 + 1 until m) {
                val idxB = bodyIndices[p2]
                val b = regions[idxB]
                val fsB = b.quad.fontSize
                if (!validFontSize(fsA) || !validFontSize(fsB)) continue

                val charSize = min(fsA, fsB)
                val fsRatio = max(fsA, fsB) / charSize
                val aShort = isShortOrSquare(a)
                val bShort = isShortOrSquare(b)
                if (!aShort && !bShort && a.quad.isVertical != b.quad.isVertical) continue

                val vertical = when {
                    !aShort && bShort -> a.quad.isVertical
                    aShort && !bShort -> b.quad.isVertical
                    else -> if (a.quad.aspectRatio >= b.quad.aspectRatio) a.quad.isVertical else b.quad.isVertical
                }
                if (vertical && fsRatio > 1.65f) continue
                if (!vertical && fsRatio > 1.50f) continue

                if (!isApproxAxisAligned(a.quad) || !isApproxAxisAligned(b.quad)) {
                    val angleDiff = abs(angleDiffRad(quadTopEdgeAngle(a.quad), quadTopEdgeAngle(b.quad))) * 180f / PI.toFloat()
                    if (angleDiff > TILTED_ANGLE_DIFF_MAX) continue
                }

                // 廉价的跨 BubblePop 分量拦截前置；耗时的双瓣凹腰扫描放到 collinearOk 之后
                if (bubbleComponents != null && bubbleComponents.inDistinctBubbles(idxA, idxB)) continue

                val angle = circularMeanAngle(quadTopEdgeAngle(a.quad), quadTopEdgeAngle(b.quad))
                val pa = projected(a, vertical, angle)
                val pb = projected(b, vertical, angle)

                val minCross = min(pa.crossLen, pb.crossLen)
                if (minCross <= 0f) continue
                val crossOverlap = min(pa.crossEnd, pb.crossEnd) - max(pa.crossStart, pb.crossStart)
                val crossCenterDiff = abs(pa.crossCenter - pb.crossCenter)
                val majorOverlap = min(pa.end, pb.end) - max(pa.start, pb.start)
                val majorGap = max(0f, max(pa.start - pb.end, pb.start - pa.end))
                val minMajor = min(pa.len, pb.len)
                if (majorOverlap > minMajor * 0.35f) continue

                val collinearOk = if (vertical) {
                    crossOverlap >= minCross * 0.55f &&
                        crossCenterDiff <= charSize * 0.45f &&
                        majorGap <= charSize * 0.85f
                } else {
                    crossOverlap >= minCross * 0.65f &&
                        crossCenterDiff <= charSize * 0.35f &&
                        majorGap <= charSize * 0.50f
                }
                if (!collinearOk) continue
                if (bubbleComponents != null && bubbleComponents.isCollinearLobeSplit(idxA, idxB, regions, vertical)) continue
                if (hasMajorIntervening(p1, p2, vertical, angle, pa, pb)) continue
                if (hasParallelStackNeighbors(p1, p2, vertical, angle, pa, pb, charSize)) continue
                if (barrier?.allows(idxA, idxB) == false) continue

                adj[p1].add(p2)
                adj[p2].add(p1)
            }
        }

        val visited = BooleanArray(m)
        val lines = mutableListOf<LogicalLine>()
        for (i in 0 until m) {
            if (visited[i]) continue
            val comp = mutableListOf<Int>()
            val queue = ArrayDeque<Int>()
            queue.add(i)
            visited[i] = true
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                comp.add(bodyIndices[cur])
                for (nb in adj[cur]) {
                    if (!visited[nb]) {
                        visited[nb] = true
                        queue.add(nb)
                    }
                }
            }
            val directional = comp.filter { !isShortOrSquare(regions[it]) }
            val voters = if (directional.isNotEmpty()) directional else comp
            val vCount = voters.count { regions[it].quad.isVertical }
            val isVert = if (comp.size == 1) regions[comp[0]].quad.isVertical else vCount >= voters.size - vCount
            val ordered = if (isVert) {
                comp.sortedBy { regions[it].quad.centroidY }
            } else {
                comp.sortedBy { regions[it].quad.centroidX }
            }
            val rep = buildEnvelopeRegion(ordered.map { regions[it] }, isVert)
            val attachedRubies = ordered.flatMap { rubies.hostToRubies[it].orEmpty() }.distinct()
            lines.add(LogicalLine(ordered, rep, isVert, attachedRubies))
        }
        return lines
    }

    /**
     * 计算夹在两竖排主列之间的归附振假名宽度，用于扣除振假名撑大的虚假列距。
     */
    private fun interposedRubyCompensation(
        la: LogicalLine,
        lb: LogicalLine,
        regions: List<TextRegion>,
        vertical: Boolean,
        charSize: Float
    ): Float {
        if (!vertical) return 0f
        val allRubies = la.rubies + lb.rubies
        if (allRubies.isEmpty()) return 0f
        val ra = la.representative.quad.aabb
        val rb = lb.representative.quad.aabb
        val gapLeft = min(ra.right, rb.right)
        val gapRight = max(ra.left, rb.left)
        if (gapRight <= gapLeft) return 0f
        val vTop = max(ra.top, rb.top)
        val vBottom = min(ra.bottom, rb.bottom)
        if (vBottom <= vTop) return 0f
        var maxRubyW = 0f
        for (rIdx in allRubies) {
            val rr = regions[rIdx].quad.aabb
            val rCx = regions[rIdx].quad.centroidX
            if (rCx < gapLeft - charSize * 0.25f || rCx > gapRight + charSize * 0.25f) continue
            val rVOverlap = min(rr.bottom, vBottom) - max(rr.top, vTop)
            if (rVOverlap >= rr.height() * 0.35f) {
                maxRubyW = max(maxRubyW, rr.width().toFloat())
            }
        }
        return if (maxRubyW > 0f) maxRubyW + charSize * 0.25f else 0f
    }

    // ========== 阶段 1：距离—对齐连续耦合核心判定 ==========

    private fun isStaggeredOffset(pa: Projection, pb: Projection, charSize: Float, lineGap: Float, params: MergeParams): Boolean {
        if (!validFontSize(charSize)) return false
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
            (majorIou(pa, pb) < 0.65f || lineGap >= charSize * params.lineGapFactor)
    }

    private fun canMergeLine(
        la: LogicalLine,
        lb: LogicalLine,
        regions: List<TextRegion>,
        sameBubbleLobe: Boolean,
        bubbleLobeSplit: Boolean,
        cleanCorridor: Boolean,
        params: MergeParams,
    ): Boolean {
        val a = la.representative
        val b = lb.representative
        if (!validFontSize(a.quad.fontSize) || !validFontSize(b.quad.fontSize)) return false
        val charSize = min(a.quad.fontSize, b.quad.fontSize)

        val tagA = "[${la.bodyIndices.first()}]\"${(a.text ?: "").take(8)}\""
        val tagB = "[${lb.bodyIndices.first()}]\"${(b.text ?: "").take(8)}\""

        val aShort = isShortOrSquare(a)
        val bShort = isShortOrSquare(b)
        val vertical = when {
            !aShort -> la.isVertical
            !bShort -> lb.isVertical
            else -> la.isVertical
        }
        val rubyComp = interposedRubyCompensation(la, lb, regions, vertical, charSize)

        // 外层距离粗筛：由真实 lineGapFactor 联动，绝不静默截断用户拉大的合并行距
        val rawDist = aabbDistance(a, b)
        val effectiveDist = max(0f, rawDist - rubyComp)
        val outerMaxGap = max(params.discardConnectionGap, params.lineGapFactor * 2.4f) * charSize
        if (effectiveDist > outerMaxGap) {
            if (debugEnabled) LogCollector.d(TAG, "canMerge $tagA + $tagB → REJECT dist=${String.format("%.1f", effectiveDist)} > $outerMaxGap")
            return false
        }

        // 字号比校验（主体行之间）
        val fsRatio = max(a.quad.fontSize, b.quad.fontSize) / charSize
        if (fsRatio > FONT_SIZE_RATIO_AA) {
            if (debugEnabled) LogCollector.d(TAG, "canMerge $tagA + $tagB → REJECT fsRatio=${String.format("%.2f", fsRatio)} > $FONT_SIZE_RATIO_AA")
            return false
        }

        // 方向一致性（短词/近似正方形允许随邻近明确方向）
        if (!aShort && !bShort && la.isVertical != lb.isVertical) {
            if (debugEnabled) LogCollector.d(TAG, "canMerge $tagA + $tagB → REJECT direction mismatch")
            return false
        }

        val aAA = isApproxAxisAligned(a.quad)
        val bAA = isApproxAxisAligned(b.quad)
        if (!aAA || !bAA) {
            val angleDiff = abs(angleDiffRad(quadTopEdgeAngle(a.quad), quadTopEdgeAngle(b.quad))) * 180f / PI.toFloat()
            if (angleDiff > TILTED_ANGLE_DIFF_MAX ||
                abs(a.quad.fontSize - b.quad.fontSize) / charSize > TILTED_FS_DIFF_MAX
            ) {
                return false
            }
        }

        if (bubbleLobeSplit) {
            if (debugEnabled) LogCollector.d(TAG, "canMerge $tagA + $tagB → REJECT bubble lobe split")
            return false
        }

        val angle = circularMeanAngle(quadTopEdgeAngle(a.quad), quadTopEdgeAngle(b.quad))
        val pa = projected(a, vertical, angle)
        val pb = projected(b, vertical, angle)
        val rawLineGap = max(0f, max(pa.crossStart - pb.crossEnd, pb.crossStart - pa.crossEnd))
        val lineGap = max(0f, rawLineGap - rubyComp)

        // 有效间距上限：有 BP 同单瓣 > 无 BP 源图同底无墙 > 纯几何默认
        val gapLimitFactor = when {
            sameBubbleLobe -> max(params.lineGapFactor * 1.35f, 0.90f)
            cleanCorridor -> params.lineGapFactor * 1.15f
            else -> params.lineGapFactor
        }
        val maxLineGap = charSize * gapLimitFactor
        if (lineGap > maxLineGap) {
            if (debugEnabled) {
                LogCollector.d(
                    TAG,
                    "canMerge $tagA + $tagB → false gap=${String.format("%.1f", lineGap)} > ${String.format("%.1f", maxLineGap)} bubble=$sameBubbleLobe corridor=$cleanCorridor"
                )
            }
            return false
        }

        val containment = majorOverlapRatio(pa, pb)
        val iou = majorIou(pa, pb)
        // 双瓣阶梯错位拦截：紧贴且高主轴重叠（iou>=0.65, containment>=0.78）的手写气泡行豁免；
        // 居中短行（一端内缩一端外扩）永不触发 isStaggeredOffset。
        val tightHandLettered = lineGap <= charSize * 0.25f && iou >= 0.65f && containment >= 0.78f
        if (!tightHandLettered && isStaggeredOffset(pa, pb, charSize, lineGap, params)) {
            if (debugEnabled) LogCollector.d(TAG, "canMerge $tagA + $tagB → REJECT staggered offset gap=${String.format("%.1f", lineGap)}")
            return false
        }

        // 距离—对齐连续耦合：越紧邻，对齐与居中偏移容忍度越高
        val normGap = (lineGap / max(1f, maxLineGap)).coerceIn(0f, 1f)
        val proximityBoost = 1f - normGap
        val visualBonus = if (sameBubbleLobe || cleanCorridor) 1.15f else 1.0f
        val effAlignTol = max(
            params.charGapTolerance2,
            charSize * params.alignToleranceFactor * visualBonus * (1f + 0.55f * proximityBoost)
        )
        val alignedOk = containment >= 0.25f && (
            abs(pa.start - pb.start) <= effAlignTol ||
                abs(pa.center - pb.center) <= effAlignTol ||
                (!vertical && abs(pa.end - pb.end) <= effAlignTol)
            )

        // 嵌套居中短行 / 椭圆弧边微移列兼容
        val minLen = min(pa.len, pb.len)
        val centerDiff = abs(pa.center - pb.center)
        val nestedOk = if (normGap <= 0.85f) {
            if (sameBubbleLobe || cleanCorridor) {
                containment >= 0.68f ||
                    (iou >= 0.45f && containment >= 0.58f && centerDiff <= max(charSize * 2.2f, minLen * 0.42f))
            } else {
                containment >= 0.78f ||
                    (iou >= 0.55f && containment >= 0.68f && centerDiff <= max(charSize * 2.0f, minLen * 0.35f))
            }
        } else {
            false
        }

        val accepted = alignedOk || nestedOk
        if (debugEnabled) {
            LogCollector.d(
                TAG,
                "canMerge $tagA + $tagB → $accepted gap=${String.format("%.1f", lineGap)}/${String.format("%.1f", maxLineGap)} " +
                    "aligned=$alignedOk nested=$nestedOk bubble=$sameBubbleLobe corridor=$cleanCorridor"
            )
        }
        return accepted
    }

    private fun alignedParagraph(
        lines: List<Projection>,
        font: Float,
        vertical: Boolean,
        tolFactor: Float,
        params: MergeParams,
    ): Boolean {
        val tolerance = max(params.charGapTolerance2, font * tolFactor)
        fun range(value: (Projection) -> Float) = lines.maxOf(value) - lines.minOf(value)
        return range { it.start } <= tolerance ||
            range { it.center } <= tolerance ||
            (!vertical && range { it.end } <= tolerance)
    }

    /**
     * 整段居中/嵌套一致性检查：允许椭圆气泡上下/左右自然收窄的短行合并，
     * 同时拦住多列同向渐进漂移（如每列向下移 7px 累计漂移超过 1.2×字号）。
     */
    private fun nestedParagraphOk(
        projs: List<Projection>,
        bodyMinFont: Float,
        hasVisualSupport: Boolean,
        params: MergeParams,
        allSameBubble: Boolean = false
    ): Boolean {
        if (projs.size < 2) return true
        val widest = projs.maxBy { it.len }
        if (widest.len <= 0f) return false
        var minCenter = Float.MAX_VALUE
        var maxCenter = -Float.MAX_VALUE
        for (p in projs) {
            if (p.center < widest.start || p.center > widest.end) return false
            if (p.center < minCenter) minCenter = p.center
            if (p.center > maxCenter) maxCenter = p.center
        }
        // 拦截等长多列沿同一方向渐进漂移（非气泡内居中/收窄）；
        // 同单瓣气泡内若首尾均为短列且被中间最长列完整包住（如「ボクの / さっきの会話…！ / 地獄耳！」），属于自然泡形收窄而非漂移。
        val first = projs.first()
        val last = projs.last()
        val totalStartShift = last.start - first.start
        val totalEndShift = last.end - first.end
        val sameDirDrift = (totalStartShift > 0f && totalEndShift > 0f) || (totalStartShift < 0f && totalEndShift < 0f)
        val shortFlanksInSameBubble = allSameBubble &&
            projs.size >= 3 &&
            widest !== first && widest !== last &&
            first.len < widest.len * 0.75f &&
            last.len < widest.len * 0.75f &&
            first.start >= widest.start - bodyMinFont * 0.35f &&
            first.end <= widest.end + bodyMinFont * 0.35f &&
            last.start >= widest.start - bodyMinFont * 0.35f &&
            last.end <= widest.end + bodyMinFont * 0.35f
        val driftLimit = max(params.charGapTolerance2, bodyMinFont * params.alignToleranceFactor * 1.25f)
        if (!shortFlanksInSameBubble && sameDirDrift &&
            min(abs(totalStartShift), abs(totalEndShift)) > driftLimit * 0.85f &&
            abs(last.center - first.center) > driftLimit
        ) {
            return false
        }
        val centerRangeLimit = if (hasVisualSupport) {
            max(widest.len * 0.42f, bodyMinFont * max(2.0f, params.alignToleranceFactor * 2.4f))
        } else {
            max(widest.len * 0.38f, bodyMinFont * max(1.8f, params.alignToleranceFactor * 2.1f))
        }
        return (maxCenter - minCenter) <= centerRangeLimit
    }

    private fun hasInterveningLine(
        lines: List<LogicalLine>,
        aIdx: Int,
        bIdx: Int
    ): Boolean {
        val a = lines[aIdx].representative
        val b = lines[bIdx].representative
        val vertical = if (!isShortOrSquare(a)) lines[aIdx].isVertical else lines[bIdx].isVertical
        val angle = circularMeanAngle(quadTopEdgeAngle(a.quad), quadTopEdgeAngle(b.quad))
        val pa = projected(a, vertical, angle)
        val pb = projected(b, vertical, angle)
        val loC = min(pa.crossCenter, pb.crossCenter)
        val hiC = max(pa.crossCenter, pb.crossCenter)
        val minCross = min(pa.crossLen, pb.crossLen)
        if (hiC - loC <= minCross * 0.7f) return false

        // 优先在 a、b 实际正对的公共投影走廊内检查阻挡框（如 L 形气泡中，右上行与下方整行的公共走廊在右半边，
        // 落在左半边角落的旁白框并未挡在两者之间）；仅当 a、b 沿主轴无重叠时退回并集范围。
        val overlapStart = max(pa.start, pb.start)
        val overlapEnd = min(pa.end, pb.end)
        val hasSharedCorridor = overlapEnd > overlapStart
        val corridorStart = if (hasSharedCorridor) overlapStart else min(pa.start, pb.start)
        val corridorEnd = if (hasSharedCorridor) overlapEnd else max(pa.end, pb.end)
        val corridorLen = if (hasSharedCorridor) (overlapEnd - overlapStart) else min(pa.len, pb.len)
        val loCrossBound = loC + minCross * 0.35f
        val hiCrossBound = hiC - minCross * 0.35f

        for (k in lines.indices) {
            if (k == aIdx || k == bIdx) continue
            val pk = projected(lines[k].representative, vertical, angle)
            if (pk.crossCenter <= loCrossBound || pk.crossCenter >= hiCrossBound) continue
            val majorOverlap = min(pk.end, corridorEnd) - max(pk.start, corridorStart)
            val refLen = min(corridorLen, pk.len)
            if (refLen > 0f && majorOverlap >= refLen * 0.30f) {
                return true
            }
        }
        return false
    }

    // ========== 阶段 2：按投影法向排序与整段一致性分段 ==========

    private fun splitLineComponent(
        lines: List<LogicalLine>,
        regions: List<TextRegion>,
        connectedLineIndices: Set<Int>,
        verticalDirection: TextDirection,
        sameBubbleLobe: (Int, Int) -> Boolean,
        bubbleLobeSplit: (Int, Int) -> Boolean,
        cleanCorridor: (Int, Int) -> Boolean,
        params: MergeParams,
    ): List<Set<Int>> {
        val indices = connectedLineIndices.toList()
        if (indices.size == 1) return listOf(setOf(indices[0]))

        if (indices.size == 2) {
            if (bubbleLobeSplit(indices[0], indices[1])) {
                if (debugEnabled) {
                    LogCollector.d(
                        TAG,
                        "stage2 split [${lines[indices[0]].bodyIndices.first()}] / [${lines[indices[1]].bodyIndices.first()}] reason=bubbleLobeSplit"
                    )
                }
                return listOf(setOf(indices[0]), setOf(indices[1]))
            }
            if (debugEnabled) LogCollector.d(TAG, "splitTextRegion[2]: keep（canMerge 已认可）")
            return listOf(setOf(indices[0], indices[1]))
        }

        val directional = indices.filter { !isShortOrSquare(lines[it].representative) }
        val voters = if (directional.isNotEmpty()) directional else indices
        val vCount = voters.count { lines[it].isVertical }
        val isVertical = vCount > voters.size - vCount

        val angle = circularMeanAngle(indices.map { quadTopEdgeAngle(lines[it].representative.quad) })
        val projections = indices.associateWith { projected(lines[it].representative, isVertical, angle) }
        val isRl = verticalDirection != TextDirection.VERTICAL_LR
        val sorted = indices.sortedWith { a, b ->
            val pa = projections.getValue(a)
            val pb = projections.getValue(b)
            val ca = if (isVertical && isRl) -pa.crossCenter else pa.crossCenter
            val cb = if (isVertical && isRl) -pb.crossCenter else pb.crossCenter
            if (abs(ca - cb) > 0.5f) ca.compareTo(cb) else pa.start.compareTo(pb.start)
        }

        val result = mutableListOf<Set<Int>>()
        var current = linkedSetOf<Int>()
        for (lineIdx in sorted) {
            val candidate = current + lineIdx
            val minFont = candidate.minOf { lines[it].representative.quad.fontSize }
            val maxFont = candidate.maxOf { lines[it].representative.quad.fontSize }
            val previous = current.lastOrNull()
            val lobeSplitBy = current.firstOrNull { bubbleLobeSplit(it, lineIdx) }
            val crossesLobe = lobeSplitBy != null
            val linked = previous == null || (!crossesLobe && run {
                val sameLobePrev = sameBubbleLobe(previous, lineIdx)
                canMergeLine(lines[previous], lines[lineIdx], regions, sameLobePrev, bubbleLobeSplit = false, cleanCorridor = false, params = params) ||
                    (!sameLobePrev &&
                        canMergeLine(lines[previous], lines[lineIdx], regions, sameBubbleLobe = false, bubbleLobeSplit = false, cleanCorridor = true, params = params) &&
                        cleanCorridor(previous, lineIdx))
            })
            val candProjs = candidate.map { projections.getValue(it) }
            val anchor = candidate.first()
            val allSameBubble = candidate.all { it == anchor || sameBubbleLobe(anchor, it) }
            val hasVisualSupport = allSameBubble || candidate.zipWithNext().all { (u, v) -> cleanCorridor(u, v) }
            val paragraphTolFactor = if (hasVisualSupport) params.alignToleranceFactor * 1.35f else params.alignToleranceFactor * 1.15f
            val alignOk = alignedParagraph(candProjs, minFont, isVertical, paragraphTolFactor, params) ||
                nestedParagraphOk(candProjs, minFont, hasVisualSupport, params, allSameBubble = allSameBubble)

            if (current.isNotEmpty() && (!linked || crossesLobe || !validFontSize(minFont) || maxFont / minFont > FONT_SIZE_RATIO_AA || !alignOk)) {
                if (debugEnabled && lobeSplitBy != null) {
                    LogCollector.d(
                        TAG,
                        "stage2 split [${lines[lobeSplitBy].bodyIndices.first()}] / [${lines[lineIdx].bodyIndices.first()}] reason=bubbleLobeSplit"
                    )
                }
                result += current
                current = linkedSetOf()
            }
            current += lineIdx
        }
        if (current.isNotEmpty()) result += current
        return result
    }

    // ========== BubblePop 网格连通域（含内部填洞 + 可信标签投票 + 连续探针双侧凹腰） ==========

    private class BubbleMaskComponents(
        private val regionLabels: IntArray,
        private val regionVotes: IntArray,
        private val labels: IntArray,
        private val gw: Int,
        private val gh: Int,
        private val step: Int,
        private val w: Int,
        private val h: Int
    ) {
        private val lineLobeSplitCache = HashMap<Long, Boolean>()

        fun sameBubble(i: Int, j: Int): Boolean {
            val li = regionLabels[i]
            return li > 0 && li == regionLabels[j]
        }

        fun inDistinctBubbles(i: Int, j: Int): Boolean {
            val li = regionLabels[i]
            val lj = regionLabels[j]
            return li > 0 && lj > 0 && li != lj
        }

        fun labelForIndices(indices: List<Int>): Int {
            if (indices.isEmpty()) return 0
            if (indices.size == 1) return regionLabels[indices[0]]
            val scores = HashMap<Int, Int>(4)
            for (idx in indices) {
                val lbl = regionLabels[idx]
                if (lbl <= 0) continue
                val w = regionVotes[idx].coerceAtLeast(1)
                scores[lbl] = (scores[lbl] ?: 0) + w
            }
            var bestLbl = 0
            var bestScore = 0
            var secondScore = 0
            for ((lbl, score) in scores) {
                if (score > bestScore) {
                    secondScore = bestScore
                    bestScore = score
                    bestLbl = lbl
                } else if (score > secondScore) {
                    secondScore = score
                }
            }
            return if (bestLbl > 0 && bestScore > secondScore) bestLbl else 0
        }

        fun votesForIndices(indices: List<Int>, targetLabel: Int): Int {
            if (targetLabel <= 0) return 0
            var sum = 0
            for (idx in indices) {
                if (regionLabels[idx] == targetLabel) {
                    sum += regionVotes[idx]
                }
            }
            return sum
        }

        fun isLineLobeSplit(li: Int, lj: Int, lines: List<LogicalLine>, lineLabels: IntArray): Boolean {
            val lbl = lineLabels[li]
            if (lbl <= 0 || lbl != lineLabels[lj]) return false
            val key = (min(li, lj).toLong() shl 32) or max(li, lj).toLong()
            return lineLobeSplitCache.getOrPut(key) {
                isLobeSplitRegions(lbl, lines[li].representative, lines[lj].representative)
            }
        }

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

        private data class SpanRange(val lo: Float, val hi: Float) {
            val width get() = (hi - lo).coerceAtLeast(0f)
        }

        private fun maskSpanRangeAt(
            lbl: Int,
            cross: Float,
            majorSeed: Float,
            majorMinLimit: Float,
            majorMaxLimit: Float,
            vertical: Boolean,
            cosA: Float,
            sinA: Float
        ): SpanRange? {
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
                if (!found) return null
            }
            var lo = seed
            while (lo - stepF >= majorMinLimit && labelAtProjected(cross, lo - stepF, vertical, cosA, sinA) == lbl) {
                lo -= stepF
            }
            var hi = seed
            while (hi + stepF <= majorMaxLimit && labelAtProjected(cross, hi + stepF, vertical, cosA, sinA) == lbl) {
                hi += stepF
            }
            return SpanRange(lo, hi + stepF)
        }

        private fun findWidestSpanInCorridor(
            lbl: Int,
            cross: Float,
            corridorLo: Float,
            corridorHi: Float,
            majorMinLimit: Float,
            majorMaxLimit: Float,
            vertical: Boolean,
            cosA: Float,
            sinA: Float
        ): SpanRange? {
            if (corridorHi <= corridorLo) return null
            val stepF = step.toFloat().coerceAtLeast(1f)
            var best: SpanRange? = null
            var m = corridorLo
            while (m <= corridorHi) {
                if (labelAtProjected(cross, m, vertical, cosA, sinA) == lbl) {
                    var lo = m
                    while (lo - stepF >= majorMinLimit && labelAtProjected(cross, lo - stepF, vertical, cosA, sinA) == lbl) {
                        lo -= stepF
                    }
                    var hi = m
                    while (hi + stepF <= majorMaxLimit && labelAtProjected(cross, hi + stepF, vertical, cosA, sinA) == lbl) {
                        hi += stepF
                    }
                    val span = SpanRange(lo, hi + stepF)
                    if (best == null || span.width > best.width) {
                        best = span
                    }
                    m = hi + stepF
                } else {
                    m += stepF
                }
            }
            return best
        }

        private fun gridCrossSlice(cross: Float, major: Float, vertical: Boolean, cosA: Float, sinA: Float): Int {
            val rx = if (vertical) cross else major
            val ry = if (vertical) major else cross
            val gx = ((rx * cosA - ry * sinA).toInt() / step).coerceIn(0, gw - 1)
            val gy = ((rx * sinA + ry * cosA).toInt() / step).coerceIn(0, gh - 1)
            return if (abs(cosA) >= abs(sinA)) (if (vertical) gx else gy) else (if (vertical) gy else gx)
        }

        /**
         * 在两段间隙内扫描气泡掩膜跨度，要求连续 [MIN_PINCH_PROBES] 个不同降采样网格切片均命中缩腰才判定分瓣。
         * - 重叠/紧邻行中 `mSeed` 落空（泡边未封闭缺口）或单侧缺口不再误拆；
         * - 非重叠间隙中若 `mSeed` 落空，则补扫文本重叠走廊，识别偏心连体双瓣的真实断桥/双侧缩腰，同时豁免单侧残缺。
         */
        private fun hasConsecutiveWaistPinch(
            lbl: Int,
            pa: Projection,
            pb: Projection,
            spanA: SpanRange,
            spanB: SpanRange,
            refSpan: Float,
            majorMin: Float,
            majorMax: Float,
            vertical: Boolean,
            cosA: Float,
            sinA: Float,
            charSize: Float,
            bilateralWidthRatio: Float,
            narrowWidthRatio: Float,
            allowEmptyCorridorFallback: Boolean,
        ): Boolean {
            val cA = pa.crossCenter
            val cB = pb.crossCenter
            val (firstEnd, secondStart) = if (cA <= cB) pa.crossEnd to pb.crossStart else pb.crossEnd to pa.crossStart
            val isNonOverlappingGap = secondStart - firstEnd >= step * 1.5f
            val scanStart: Float
            val scanEnd: Float
            if (isNonOverlappingGap) {
                scanStart = firstEnd
                scanEnd = secondStart
            } else {
                val loC = min(cA, cB)
                val hiC = max(cA, cB)
                scanStart = loC + (hiC - loC) * 0.30f
                scanEnd = loC + (hiC - loC) * 0.70f
            }

            val steps = max(4, ((scanEnd - scanStart) / step).toInt().coerceAtMost(20))
            val maxOuterLo = max(spanA.lo, spanB.lo)
            val minOuterHi = min(spanA.hi, spanB.hi)
            val pinchIndent = charSize * 0.25f
            val corridorLo = max(pa.start, pb.start)
            val corridorHi = min(pa.end, pb.end)
            var consecutiveSlices = 0
            var lastPinchSlice = Int.MIN_VALUE
            for (k in 0..steps) {
                val t = k.toFloat() / steps
                val c = scanStart + (scanEnd - scanStart) * t
                val ratio = ((c - cA) / (cB - cA)).coerceIn(0f, 1f)
                val mSeed = pa.center + (pb.center - pa.center) * ratio
                val gapRange = maskSpanRangeAt(lbl, c, mSeed, majorMin, majorMax, vertical, cosA, sinA)
                val isPinched = if (gapRange != null) {
                    val bilateralPinch = gapRange.lo > maxOuterLo + pinchIndent && gapRange.hi < minOuterHi - pinchIndent
                    (bilateralPinch && gapRange.width < refSpan * bilateralWidthRatio) ||
                        (isNonOverlappingGap && gapRange.width < refSpan * narrowWidthRatio)
                } else if (allowEmptyCorridorFallback && isNonOverlappingGap && corridorHi > corridorLo) {
                    val corridorSpan = findWidestSpanInCorridor(
                        lbl, c, corridorLo, corridorHi, majorMin, majorMax, vertical, cosA, sinA
                    )
                    if (corridorSpan == null) {
                        true
                    } else {
                        val bilateralPinch = corridorSpan.lo > maxOuterLo + pinchIndent && corridorSpan.hi < minOuterHi - pinchIndent
                        bilateralPinch && corridorSpan.width < refSpan * bilateralWidthRatio
                    }
                } else {
                    consecutiveSlices = 0
                    lastPinchSlice = Int.MIN_VALUE
                    continue
                }
                if (isPinched) {
                    val slice = gridCrossSlice(c, mSeed, vertical, cosA, sinA)
                    if (slice != lastPinchSlice) {
                        consecutiveSlices++
                        lastPinchSlice = slice
                        if (consecutiveSlices >= MIN_PINCH_PROBES) return true
                    }
                } else {
                    consecutiveSlices = 0
                    lastPinchSlice = Int.MIN_VALUE
                }
            }
            return false
        }

        /**
         * 仅在两段边界间隙中检测真实双侧凹腰（如花生形连体双瓣泡）：
         * - 网格已先做内部填洞，杜绝粗黑字空洞造成假缩腰；
         * - 探针落空视为不确定，且要求连续多个独立网格切片缩腰才判分瓣；
         * - 删除旧信号 B（单侧对角探针），避免误切正常椭圆单瓣气泡弧边。
         */
        private fun isLobeSplitRegions(lbl: Int, a: TextRegion, b: TextRegion): Boolean {
            if (!validFontSize(a.quad.fontSize) || !validFontSize(b.quad.fontSize)) return false
            val charSize = min(a.quad.fontSize, b.quad.fontSize)
            val vertical = if (!isShortOrSquare(a)) a.quad.isVertical else b.quad.isVertical
            val angle = circularMeanAngle(quadTopEdgeAngle(a.quad), quadTopEdgeAngle(b.quad))
            val cosA = cos(angle)
            val sinA = sin(angle)
            val pa = projected(a, vertical, angle)
            val pb = projected(b, vertical, angle)
            val cA = pa.crossCenter
            val cB = pb.crossCenter
            val crossDist = abs(cB - cA)
            if (crossDist < step * 2f) return false

            val majorMin = min(pa.start, pb.start) - charSize * 2.5f
            val majorMax = max(pa.end, pb.end) + charSize * 2.5f
            val spanA = maskSpanRangeAt(lbl, cA, pa.center, majorMin, majorMax, vertical, cosA, sinA) ?: return false
            val spanB = maskSpanRangeAt(lbl, cB, pb.center, majorMin, majorMax, vertical, cosA, sinA) ?: return false
            val refSpan = min(spanA.width, spanB.width)
            if (refSpan <= charSize * 1.4f) return false

            return hasConsecutiveWaistPinch(
                lbl = lbl,
                pa = pa,
                pb = pb,
                spanA = spanA,
                spanB = spanB,
                refSpan = refSpan,
                majorMin = majorMin,
                majorMax = majorMax,
                vertical = vertical,
                cosA = cosA,
                sinA = sinA,
                charSize = charSize,
                bilateralWidthRatio = 0.62f,
                narrowWidthRatio = 0.45f,
                allowEmptyCorridorFallback = true,
            )
        }

        /**
         * 同轴续接（同行左右片段或同列上下片段）的跨瓣瓶颈检测：
         * 沿两段主轴间隙扫描垂直方向的气泡掩膜厚度，若两侧均明显向内缩腰（连体双瓣气泡）则拦截误焊。
         */
        fun isCollinearLobeSplit(i: Int, j: Int, regions: List<TextRegion>, textVertical: Boolean): Boolean {
            val lbl = regionLabels[i]
            if (lbl <= 0 || lbl != regionLabels[j]) return false
            val a = regions[i]
            val b = regions[j]
            if (!validFontSize(a.quad.fontSize) || !validFontSize(b.quad.fontSize)) return false
            val charSize = min(a.quad.fontSize, b.quad.fontSize)
            val scanVertical = !textVertical
            val angle = circularMeanAngle(quadTopEdgeAngle(a.quad), quadTopEdgeAngle(b.quad))
            val cosA = cos(angle)
            val sinA = sin(angle)
            val pa = projected(a, scanVertical, angle)
            val pb = projected(b, scanVertical, angle)
            val cA = pa.crossCenter
            val cB = pb.crossCenter
            if (abs(cB - cA) < step * 2f) return false

            val extent = charSize * 8f
            val majorMin = min(pa.start, pb.start) - extent
            val majorMax = max(pa.end, pb.end) + extent
            val spanA = maskSpanRangeAt(lbl, cA, pa.center, majorMin, majorMax, scanVertical, cosA, sinA) ?: return false
            val spanB = maskSpanRangeAt(lbl, cB, pb.center, majorMin, majorMax, scanVertical, cosA, sinA) ?: return false
            val refSpan = min(spanA.width, spanB.width)
            if (refSpan <= charSize * 1.8f) return false

            return hasConsecutiveWaistPinch(
                lbl = lbl,
                pa = pa,
                pb = pb,
                spanA = spanA,
                spanB = spanB,
                refSpan = refSpan,
                majorMin = majorMin,
                majorMax = majorMax,
                vertical = scanVertical,
                cosA = cosA,
                sinA = sinA,
                charSize = charSize,
                bilateralWidthRatio = 0.72f,
                narrowWidthRatio = 0.50f,
                allowEmptyCorridorFallback = false,
            )
        }

        companion object {
            /** 9 点采样至少命中该票数且严格领先次高标签才采信，否则视为“未知”(0)，避免边缘碎片误拒同泡合并。 */
            private const val MIN_LABEL_VOTES = 3
            /** 凹腰判定至少连续命中的独立网格切片数，避免单点噪声误拆同瓣。 */
            private const val MIN_PINCH_PROBES = 2

            fun build(regions: List<TextRegion>, bubbleMask: BubbleMaskPage?): BubbleMaskComponents? {
                if (bubbleMask == null || regions.isEmpty()) return null
                val w = bubbleMask.width
                val h = bubbleMask.height
                if (w <= 0 || h <= 0 || bubbleMask.mask.size < w * h) return null
                // 按面积自适应步长并兼顾窄边精度：超长 Webtoon 条漫保持细粒度网格，不糊掉相邻气泡窄缝
                val areaStep = kotlin.math.ceil(kotlin.math.sqrt(w.toDouble() * h.toDouble() / 409_600.0)).toInt()
                val maxCellStep = kotlin.math.ceil(kotlin.math.sqrt(w.toDouble() * h.toDouble() / 1_000_000.0)).toInt()
                val step = max(maxCellStep, min(areaStep, max(1, min(w, h) / 256))).coerceAtLeast(1)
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
                            fun tryNb(nx: Int, ny: Int) {
                                val nIdx = ny * gw + nx
                                if (labels[nIdx] != 0) return
                                val sx = min(w - 1, nx * step + halfStep)
                                val sy = min(h - 1, ny * step + halfStep)
                                if (mask[sy * w + sx].toInt() != 0) {
                                    labels[nIdx] = nextLabel
                                    queue[tail++] = nIdx
                                }
                            }
                            if (cx > 0) tryNb(cx - 1, cy)
                            if (cx + 1 < gw) tryNb(cx + 1, cy)
                            if (cy > 0) tryNb(cx, cy - 1)
                            if (cy + 1 < gh) tryNb(cx, cy + 1)
                        }
                    }
                }
                if (nextLabel == 0) return null

                // 网格级内部填洞：从四边洪泛标记真实外部背景，把泡内黑字造成的 0 空洞归回对应气泡标签
                val outside = BooleanArray(gridCount)
                var outHead = 0
                var outTail = 0
                fun pushOut(idx: Int) {
                    if (labels[idx] == 0 && !outside[idx]) {
                        outside[idx] = true
                        queue[outTail++] = idx
                    }
                }
                for (gx in 0 until gw) {
                    pushOut(gx)
                    pushOut((gh - 1) * gw + gx)
                }
                for (gy in 0 until gh) {
                    pushOut(gy * gw)
                    pushOut(gy * gw + gw - 1)
                }
                while (outHead < outTail) {
                    val cur = queue[outHead++]
                    val cx = cur % gw
                    val cy = cur / gw
                    if (cx > 0) pushOut(cur - 1)
                    if (cx + 1 < gw) pushOut(cur + 1)
                    if (cy > 0) pushOut(cur - gw)
                    if (cy + 1 < gh) pushOut(cur + gw)
                }
                for (i in 0 until gridCount) {
                    if (labels[i] != 0 || outside[i]) continue
                    // 查找该内部洞相邻的非零气泡标签并整洞填充
                    var holeLabel = 0
                    val holeStart = outTail
                    var hHead = 0
                    var hTail = 0
                    val holeCells = ArrayList<Int>()
                    outside[i] = true
                    queue[hTail++] = i
                    while (hHead < hTail) {
                        val cur = queue[hHead++]
                        holeCells.add(cur)
                        val cx = cur % gw
                        val cy = cur / gw
                        fun inspect(nIdx: Int) {
                            val nl = labels[nIdx]
                            if (nl != 0) {
                                if (holeLabel == 0) holeLabel = nl
                            } else if (!outside[nIdx]) {
                                outside[nIdx] = true
                                queue[hTail++] = nIdx
                            }
                        }
                        if (cx > 0) inspect(cur - 1)
                        if (cx + 1 < gw) inspect(cur + 1)
                        if (cy > 0) inspect(cur - gw)
                        if (cy + 1 < gh) inspect(cur + gw)
                    }
                    if (holeLabel != 0) {
                        for (cell in holeCells) labels[cell] = holeLabel
                    }
                    outTail = holeStart
                }

                val regionLabels = IntArray(regions.size)
                val regionVotes = IntArray(regions.size)
                val weights = floatArrayOf(0.25f, 0.5f, 0.75f)
                val counts = HashMap<Int, Int>(4)
                for (rIdx in regions.indices) {
                    val pts = regions[rIdx].quad.pts
                    val p0 = pts[0]; val p1 = pts[1]; val p2 = pts[2]; val p3 = pts[3]
                    counts.clear()
                    for (v in weights) {
                        for (u in weights) {
                            val px = ((1f - u) * (1f - v) * p0.x + u * (1f - v) * p1.x +
                                u * v * p2.x + (1f - u) * v * p3.x).toInt().coerceIn(0, w - 1)
                            val py = ((1f - u) * (1f - v) * p0.y + u * (1f - v) * p1.y +
                                u * v * p2.y + (1f - u) * v * p3.y).toInt().coerceIn(0, h - 1)
                            val lbl = labels[(py / step).coerceIn(0, gh - 1) * gw + (px / step).coerceIn(0, gw - 1)]
                            if (lbl > 0) {
                                counts[lbl] = (counts[lbl] ?: 0) + 1
                            }
                        }
                    }
                    var bestLabel = 0
                    var bestCount = 0
                    var secondCount = 0
                    for ((lbl, c) in counts) {
                        if (c > bestCount) {
                            secondCount = bestCount
                            bestCount = c
                            bestLabel = lbl
                        } else if (c > secondCount) {
                            secondCount = c
                        }
                    }
                    if (bestLabel > 0 && bestCount >= MIN_LABEL_VOTES && bestCount > secondCount) {
                        regionLabels[rIdx] = bestLabel
                        regionVotes[rIdx] = bestCount
                    }
                }
                return BubbleMaskComponents(regionLabels, regionVotes, labels, gw, gh, step, w, h)
            }
        }
    }

    // ========== merge 主入口 ==========

    fun merge(
        regions: List<TextRegion>,
        params: MergeParams = MergeParams(discardConnectionGap, charGapTolerance2, lineGapFactor, alignToleranceFactor),
        verticalDirection: TextDirection = TextDirection.VERTICAL_RL,
        source: android.graphics.Bitmap? = null,
        bubbleMask: BubbleMaskPage? = null
    ): List<TextRegionGroup> {
        if (regions.isEmpty()) return emptyList()

        // 局部不可变参数副本，避免并发调用 merge() 互相覆写单例可变字段
        val effParams = MergeParams(
            discardConnectionGap = params.discardConnectionGap,
            charGapTolerance2 = params.charGapTolerance2,
            lineGapFactor = params.lineGapFactor.coerceIn(MergeParams.MIN_LINE_GAP_FACTOR, MergeParams.MAX_LINE_GAP_FACTOR),
            alignToleranceFactor = params.alignToleranceFactor.coerceIn(MergeParams.MIN_ALIGN_TOLERANCE, MergeParams.MAX_ALIGN_TOLERANCE),
        )

        if (regions.size == 1) {
            return listOf(singleGroup(regions[0], 0, verticalDirection))
        }

        if (debugEnabled) {
            LogCollector.d(
                TAG,
                "merge: 输入 ${regions.size} 个 region (lineGap=${effParams.lineGapFactor}, alignTol=${effParams.alignToleranceFactor}, hasBP=${bubbleMask != null}, hasSource=${source != null})"
            )
        }

        if (!mergeEnabled) {
            if (debugEnabled) LogCollector.d(TAG, "merge: 合并已关闭（Manga_Text_Merge=false），每个 region 独立")
            return regions.mapIndexed { idx, region -> singleGroup(region, idx, verticalDirection) }
        }

        val barrier = source?.let { SourceMergeBarrier(it, regions) }
        val bubbleComponents = BubbleMaskComponents.build(regions, bubbleMask)

        // 预处理 0A：竖排振假名归附
        val rubyAttachments = detectRubyAttachments(regions, barrier, bubbleComponents)
        val bodyIndices = regions.indices.filter { it !in rubyAttachments.rubyToHost }
        if (debugEnabled && rubyAttachments.rubyToHost.isNotEmpty()) {
            LogCollector.d(TAG, "merge: 识别竖排振假名 ${rubyAttachments.rubyToHost.size} 个: ${rubyAttachments.rubyToHost}")
        }

        // 预处理 0B：同列/同行断裂续接
        val lines = buildCollinearChains(regions, bodyIndices, rubyAttachments, barrier, bubbleComponents, effParams)
        if (debugEnabled && lines.size != bodyIndices.size) {
            LogCollector.d(TAG, "merge: 同轴续接 ${bodyIndices.size} 主框 → ${lines.size} 逻辑行")
        }

        val lineBubbleLabels = if (bubbleComponents != null) {
            IntArray(lines.size) { idx -> bubbleComponents.labelForIndices(lines[idx].bodyIndices) }
        } else null

        fun lineAllows(li: Int, lj: Int): Boolean {
            if (barrier == null) return true
            for (a in lines[li].bodyIndices) {
                for (b in lines[lj].bodyIndices) {
                    if (!barrier.allows(a, b)) return false
                }
            }
            return true
        }

        fun lineCleanCorridor(li: Int, lj: Int): Boolean {
            if (barrier == null) return false
            for (a in lines[li].bodyIndices) {
                for (b in lines[lj].bodyIndices) {
                    if (barrier.hasCleanUniformCorridor(a, b)) return true
                }
            }
            return false
        }

        fun lineSameBubble(li: Int, lj: Int): Boolean {
            val lbls = lineBubbleLabels ?: return false
            val a = lbls[li]
            return a > 0 && a == lbls[lj]
        }

        fun lineBubbleLobeSplit(li: Int, lj: Int): Boolean {
            val bc = bubbleComponents ?: return false
            val lbls = lineBubbleLabels ?: return false
            return bc.isLineLobeSplit(li, lj, lines, lbls)
        }

        fun lineSameBubbleLobe(li: Int, lj: Int): Boolean =
            lineSameBubble(li, lj) && !lineBubbleLobeSplit(li, lj)

        fun lineInDistinctBubbles(li: Int, lj: Int): Boolean {
            val lbls = lineBubbleLabels ?: return false
            val a = lbls[li]
            val b = lbls[lj]
            return a > 0 && b > 0 && a != b
        }

        fun passesFastGeoPrefilter(la: LogicalLine, lb: LogicalLine): Boolean {
            val a = la.representative
            val b = lb.representative
            if (!validFontSize(a.quad.fontSize) || !validFontSize(b.quad.fontSize)) return false
            val charSize = min(a.quad.fontSize, b.quad.fontSize)
            val fsRatio = max(a.quad.fontSize, b.quad.fontSize) / charSize
            if (fsRatio > FONT_SIZE_RATIO_AA) return false
            val aShort = isShortOrSquare(a)
            val bShort = isShortOrSquare(b)
            if (!aShort && !bShort && la.isVertical != lb.isVertical) return false
            val rawDist = aabbDistance(a, b)
            val outerMaxGap = max(effParams.discardConnectionGap, effParams.lineGapFactor * 2.4f) * charSize
            val rubyAllowance = if ((la.rubies.isNotEmpty() || lb.rubies.isNotEmpty()) &&
                (if (!aShort) la.isVertical else lb.isVertical)
            ) {
                max(a.quad.fontSize, b.quad.fontSize) * 1.6f
            } else {
                0f
            }
            return rawDist <= outerMaxGap + rubyAllowance
        }

        // 阶段 1：逻辑行建图 → 连通分量（先纯几何粗筛，仅对紧邻候选对惰性触发 BubblePop / 源图走廊像素采样）
        val n = lines.size
        val adjacency = Array(n) { mutableSetOf<Int>() }
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val la = lines[i]
                val lb = lines[j]
                if (!passesFastGeoPrefilter(la, lb)) continue
                // 已明确落在不同 BubblePop 气泡分量的文本列（如跨分镜黑框的「地獄耳！」与左泡）硬拦截
                if (lineInDistinctBubbles(i, j)) {
                    if (debugEnabled && lineBubbleLabels != null && bubbleComponents != null) {
                        val li = lineBubbleLabels[i]
                        val lj = lineBubbleLabels[j]
                        val vi = bubbleComponents.votesForIndices(la.bodyIndices, li)
                        val vj = bubbleComponents.votesForIndices(lb.bodyIndices, lj)
                        LogCollector.d(
                            TAG,
                            "canMerge [${la.bodyIndices.first()}] + [${lb.bodyIndices.first()}] → REJECT distinctBubbles lbl=$li($vi) vs $lj($vj)"
                        )
                    }
                    continue
                }

                val lobeSplit = lineBubbleLobeSplit(i, j)
                if (lobeSplit) {
                    if (debugEnabled && lineBubbleLabels != null) {
                        LogCollector.d(
                            TAG,
                            "canMerge [${la.bodyIndices.first()}] + [${lb.bodyIndices.first()}] → REJECT bubbleLobeSplit lbl=${lineBubbleLabels[i]}"
                        )
                    }
                    continue
                }
                val sameLobe = lineSameBubble(i, j)

                val directOk = canMergeLine(la, lb, regions, sameLobe, bubbleLobeSplit = false, cleanCorridor = false, params = effParams)
                val mergedOk = if (directOk) {
                    !hasInterveningLine(lines, i, j) && lineAllows(i, j)
                } else if (!sameLobe &&
                    barrier != null &&
                    canMergeLine(la, lb, regions, sameBubbleLobe = false, bubbleLobeSplit = false, cleanCorridor = true, params = effParams)
                ) {
                    !hasInterveningLine(lines, i, j) && lineCleanCorridor(i, j) && lineAllows(i, j)
                } else {
                    false
                }
                if (mergedOk) {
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

        // 阶段 2：按阅读顺序分段校验
        val lineGroups = mutableListOf<Set<Int>>()
        for (component in connectedComponents) {
            for (segment in splitLineComponent(
                lines = lines,
                regions = regions,
                connectedLineIndices = component,
                verticalDirection = verticalDirection,
                sameBubbleLobe = ::lineSameBubbleLobe,
                bubbleLobeSplit = ::lineBubbleLobeSplit,
                cleanCorridor = ::lineCleanCorridor,
                params = effParams,
            )) {
                var current = linkedSetOf<Int>()
                for (lineIdx in segment) {
                    val splitBy = current.firstOrNull { !lineAllows(it, lineIdx) || lineInDistinctBubbles(it, lineIdx) }
                    if (splitBy != null) {
                        if (debugEnabled) {
                            val reason = if (!lineAllows(splitBy, lineIdx)) "barrier" else "distinctBubbles"
                            LogCollector.d(
                                TAG,
                                "stage2 split [${lines[splitBy].bodyIndices.first()}] / [${lines[lineIdx].bodyIndices.first()}] reason=$reason"
                            )
                        }
                        lineGroups += current
                        current = linkedSetOf()
                    }
                    current += lineIdx
                }
                if (current.isNotEmpty()) lineGroups += current
            }
        }
        if (debugEnabled) LogCollector.d(TAG, "merge: 拆分后 ${lineGroups.size} 个区域")

        // 阶段 3：方向投票 + 排序 + 还原原始成员（含振假名几何、剔除振假名重复文本）
        val result = mutableListOf<TextRegionGroup>()
        for (lineSet in lineGroups) {
            val groupLines = lineSet.map { lines[it] }
            val directionalLines = groupLines.filter { !isShortOrSquare(it.representative) }
            val voters = if (directionalLines.isNotEmpty()) directionalLines else groupLines
            val vCount = voters.count { it.isVertical }
            val majorityVertical = vCount > voters.size - vCount
            val direction = if (majorityVertical) verticalDirection else TextDirection.HORIZONTAL

            val isRl = verticalDirection != TextDirection.VERTICAL_LR
            val orderedLines = if (direction == TextDirection.HORIZONTAL) {
                groupLines.sortedWith(Comparator { a, b ->
                    val ya = a.representative.quad.centroidY
                    val yb = b.representative.quad.centroidY
                    if (ya != yb) ya.compareTo(yb) else a.representative.quad.centroidX.compareTo(b.representative.quad.centroidX)
                })
            } else {
                groupLines.sortedWith(Comparator { a, b ->
                    val xa = if (isRl) -a.representative.quad.centroidX else a.representative.quad.centroidX
                    val xb = if (isRl) -b.representative.quad.centroidX else b.representative.quad.centroidX
                    if (xa != xb) xa.compareTo(xb) else a.representative.quad.centroidY.compareTo(b.representative.quad.centroidY)
                })
            }

            // 主体成员（有序，负责翻译文本与字号计算）
            val sortedBodyIndices = orderedLines.flatMap { line ->
                if (direction == TextDirection.HORIZONTAL) {
                    line.bodyIndices.sortedBy { regions[it].quad.centroidX }
                } else {
                    line.bodyIndices.sortedBy { regions[it].quad.centroidY }
                }
            }
            // 归附振假名（进入几何与成员列表以完整擦除，不进入翻译文本）
            val attachedRubyIndices = orderedLines.flatMap { it.rubies }.distinct()
            val allMemberIndices = (sortedBodyIndices + attachedRubyIndices).distinct()
            val allMembers = allMemberIndices.map { regions[it] }
            val bodyMembers = sortedBodyIndices.map { regions[it] }

            val aabbs = allMembers.map { it.quad.aabb }
            val unionRect = Rect(
                aabbs.minOf { it.left },
                aabbs.minOf { it.top },
                aabbs.maxOf { it.right },
                aabbs.maxOf { it.bottom }
            )

            val combinedTexts = bodyMembers.map { it.text ?: "" }
            val bodyMinFontSize = bodyMembers.minOf { it.quad.fontSize }
            val avgScore = bodyMembers.map { it.score }.average().toFloat()
            val weightedAngle = weightedAverage(
                bodyMembers.map { quadTopEdgeAngleDeg(it.quad) },
                bodyMembers.map { it.quad.fontSize }
            )
            val mergedCenter = PointF(unionRect.exactCenterX(), unionRect.exactCenterY())
            val quadPoints = arrayOf(
                PointF(unionRect.left.toFloat(), unionRect.top.toFloat()),
                PointF(unionRect.right.toFloat(), unionRect.top.toFloat()),
                PointF(unionRect.right.toFloat(), unionRect.bottom.toFloat()),
                PointF(unionRect.left.toFloat(), unionRect.bottom.toFloat())
            )

            result.add(
                TextRegionGroup(
                    rect = unionRect,
                    quadPoints = quadPoints,
                    texts = combinedTexts,
                    direction = direction,
                    fontSize = bodyMinFontSize,
                    angle = weightedAngle,
                    score = avgScore,
                    center = mergedCenter,
                    members = allMembers,
                    memberIndices = allMemberIndices
                )
            )

            if (debugEnabled) {
                val idx = result.size - 1
                val memberStr = allMemberIndices.joinToString(",")
                val rubySuffix = if (attachedRubyIndices.isNotEmpty()) " (+ruby:${attachedRubyIndices.size})" else ""
                LogCollector.d(
                    TAG,
                    "merge: 组$idx 成员[$memberStr]$rubySuffix ${bodyMembers.size}行, dir=$direction, " +
                        "fs=${String.format("%.1f", bodyMinFontSize)}, text='${combinedTexts.firstOrNull().orEmpty().take(20)}'"
                )
            }
        }

        if (debugEnabled) LogCollector.d(TAG, "merge: 输出 ${result.size} 个文本区域")
        return result
    }

    private fun singleGroup(region: TextRegion, idx: Int, verticalDirection: TextDirection): TextRegionGroup {
        val rect = region.quad.aabb
        val quadPoints = arrayOf(
            PointF(rect.left.toFloat(), rect.top.toFloat()),
            PointF(rect.right.toFloat(), rect.top.toFloat()),
            PointF(rect.right.toFloat(), rect.bottom.toFloat()),
            PointF(rect.left.toFloat(), rect.bottom.toFloat())
        )
        val direction = if (region.quad.isVertical) verticalDirection else TextDirection.HORIZONTAL
        return TextRegionGroup(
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
