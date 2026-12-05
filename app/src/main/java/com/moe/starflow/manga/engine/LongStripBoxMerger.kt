package com.moe.starflow.manga.engine

import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * 超长条漫跨切片 DET 框坐标还原、内部切缝残框退让、跨缝长框拼接与去重合并器（PP-OCRv6 / PP-OCRv5 共用）。
 *
 * 约定：
 * - 只对来自**不同切片**的检测框执行去重，绝不误删同一切片内紧邻重叠的正常文字行；
 * - 仅在重叠切缝（`hasOverlapTop` / `hasOverlapBottom`）触发切缝残框判定；纯色空白带切缝与原页首尾边不受影响；
 * - 对安全边距内的非截断框按面积与置信度优先，并使用有向包含判定（`inter / cand.area`），避免残缺短框反杀完整长框；
 * - 纵跨整个重叠带的竖排长列/巨型特效字（上下两片在相反切缝均被截断且无非截断框覆盖）自动纵向拼接，不丢字。
 */
internal object LongStripBoxMerger {

    private const val SEAM_MARGIN_PX = 6f
    private const val SAFE_SEAM_CLEARANCE_PX = 48f
    private const val DUP_IOU_THRESH = 0.45f
    private const val DUP_CONTAIN_THRESH = 0.72f
    private const val CLIPPED_SUPPRESS_IOU = 0.15f
    private const val CLIPPED_SUPPRESS_COVER = 0.20f
    private const val STITCH_HORIZ_OVERLAP_MIN = 0.65f
    private const val STITCH_WIDTH_RATIO_MAX = 1.6f
    private const val DISC_DUP_IOU_THRESH = 0.50f

    data class SliceOutput(
        val slice: LongStripSlicer.StripSlice,
        val keptBoxes: List<FloatArray>,
        val keptScores: List<Float>,
        val discardedBoxes: List<FloatArray> = emptyList(),
        val discardedScores: List<Float> = emptyList(),
        val discardedReasons: List<String> = emptyList(),
        val sourceMembers: List<FloatArray> = keptBoxes,
    )

    data class MergedOutput(
        val keptBoxes: List<FloatArray>,
        val keptScores: List<Float>,
        val discardedBoxes: List<FloatArray>,
        val discardedScores: List<Float>,
        val discardedReasons: List<String>,
        val sourceMembers: List<FloatArray>,
    )

    private class Candidate(
        val sliceStart: Int,
        val sliceEnd: Int,
        val box: FloatArray,
        val score: Float,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val area: Float,
        val clippedTop: Boolean,
        val clippedBot: Boolean,
        val safeClearance: Float,
        val priorityBias: Int = 0,
        val reason: String = "",
    ) {
        val seamClipped: Boolean get() = clippedTop || clippedBot
        fun sharesSliceWith(other: Candidate): Boolean =
            sliceStart <= other.sliceEnd && other.sliceStart <= sliceEnd
    }

    fun merge(
        sliceOutputs: List<SliceOutput>,
        srcHeight: Int,
        srcWidth: Int,
    ): MergedOutput {
        if (sliceOutputs.isEmpty()) {
            return MergedOutput(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }

        val keptCandidates = ArrayList<Candidate>()
        val extraRosterCandidates = ArrayList<Candidate>()
        val discCandidates = ArrayList<Candidate>()

        for ((sliceIdx, out) in sliceOutputs.withIndex()) {
            val slice = out.slice
            val keptRefs = Collections.newSetFromMap(IdentityHashMap<FloatArray, Boolean>())
            for (i in out.keptBoxes.indices) {
                val raw = out.keptBoxes[i]
                keptRefs.add(raw)
                val mapped = offsetBox(raw, slice.top, srcHeight, srcWidth)
                val score = out.keptScores.getOrElse(i) { 0f }
                keptCandidates.add(buildCandidate(sliceIdx, mapped, score, slice, priorityBias = 1))
            }
            // 按对象引用筛出 sourceMembers 中额外的尺寸被拒真实 DET 成员，不依赖排序后的下标前缀顺序
            for (member in out.sourceMembers) {
                if (member !in keptRefs) {
                    val mapped = offsetBox(member, slice.top, srcHeight, srcWidth)
                    extraRosterCandidates.add(buildCandidate(sliceIdx, mapped, 0f, slice, priorityBias = 0))
                }
            }
            for (i in out.discardedBoxes.indices) {
                val mapped = offsetBox(out.discardedBoxes[i], slice.top, srcHeight, srcWidth)
                val score = out.discardedScores.getOrElse(i) { 0f }
                val reason = out.discardedReasons.getOrElse(i) { "" }
                discCandidates.add(buildCandidate(sliceIdx, mapped, score, slice, priorityBias = 0, reason = reason))
            }
        }

        val stitchedKept = stitchCrossSeamClippedPairs(keptCandidates, srcHeight, srcWidth)
        val survivingKept = dedupCandidates(stitchedKept)
        val rosterMerged = if (extraRosterCandidates.isEmpty()) {
            survivingKept.map { it.box }
        } else {
            dedupCandidates(survivingKept + extraRosterCandidates).map { it.box }
        }
        val survivingDisc = dedupDiscards(discCandidates, survivingKept)

        return MergedOutput(
            keptBoxes = survivingKept.map { it.box },
            keptScores = survivingKept.map { it.score },
            discardedBoxes = survivingDisc.map { it.box },
            discardedScores = survivingDisc.map { it.score },
            discardedReasons = survivingDisc.map { it.reason },
            sourceMembers = rosterMerged,
        )
    }

    private fun offsetBox(box: FloatArray, offsetY: Int, srcHeight: Int, srcWidth: Int): FloatArray {
        val maxX = (srcWidth - 1).coerceAtLeast(0).toFloat()
        val maxY = (srcHeight - 1).coerceAtLeast(0).toFloat()
        val out = FloatArray(8)
        for (k in 0 until 4) {
            out[k * 2] = box[k * 2].coerceIn(0f, maxX)
            out[k * 2 + 1] = (box[k * 2 + 1] + offsetY).coerceIn(0f, maxY)
        }
        return out
    }

    private fun buildCandidate(
        sliceIndex: Int,
        box: FloatArray,
        score: Float,
        slice: LongStripSlicer.StripSlice,
        priorityBias: Int,
        reason: String = "",
    ): Candidate {
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (k in 0 until 4) {
            val x = box[k * 2]
            val y = box[k * 2 + 1]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        val area = max(0f, maxX - minX) * max(0f, maxY - minY)
        val clippedTop = slice.hasOverlapTop && minY < slice.top + SEAM_MARGIN_PX
        val clippedBot = slice.hasOverlapBottom && maxY > slice.bottom - SEAM_MARGIN_PX

        var clearance = Float.POSITIVE_INFINITY
        if (slice.hasOverlapTop) {
            clearance = min(clearance, minY - slice.top)
        }
        if (slice.hasOverlapBottom) {
            clearance = min(clearance, slice.bottom - maxY)
        }
        return Candidate(
            sliceStart = sliceIndex,
            sliceEnd = sliceIndex,
            box = box,
            score = score,
            left = minX,
            top = minY,
            right = maxX,
            bottom = maxY,
            area = area,
            clippedTop = clippedTop,
            clippedBot = clippedBot,
            safeClearance = clearance.coerceIn(0f, SAFE_SEAM_CLEARANCE_PX),
            priorityBias = priorityBias,
            reason = reason,
        )
    }

    /**
     * 纵跨整个重叠带的超长竖列/巨型特效字在相邻两片会分别在底缝与顶缝被裁断（`a.clippedBot && b.clippedTop`）。
     * 若无非截断框覆盖，将两半沿纵轴拼接为完整外框，避免普通去重丢弃其中一端。
     */
    private fun stitchCrossSeamClippedPairs(
        candidates: List<Candidate>,
        srcHeight: Int,
        srcWidth: Int,
    ): List<Candidate> {
        if (candidates.size <= 1) return candidates
        val nonClipped = candidates.filter { !it.seamClipped }
        fun coveredByIntact(c: Candidate): Boolean {
            if (c.area <= 0f) return false
            for (intact in nonClipped) {
                if (c.sharesSliceWith(intact)) continue
                val inter = intersectArea(c, intact)
                if (inter <= 0f) continue
                val union = c.area + intact.area - inter
                if ((union > 0f && inter / union >= CLIPPED_SUPPRESS_IOU) || inter / c.area >= CLIPPED_SUPPRESS_COVER) {
                    return true
                }
            }
            return false
        }

        val working = candidates.toMutableList()
        val maxX = (srcWidth - 1).coerceAtLeast(0).toFloat()
        val maxY = (srcHeight - 1).coerceAtLeast(0).toFloat()
        var mergedAny = true
        while (mergedAny) {
            mergedAny = false
            outer@ for (i in working.indices) {
                val a = working[i]
                if (!a.clippedBot || coveredByIntact(a)) continue
                val aW = a.right - a.left
                if (aW <= 0f) continue
                for (j in working.indices) {
                    if (i == j) continue
                    val b = working[j]
                    if (b.sliceStart != a.sliceEnd + 1 || !b.clippedTop || coveredByIntact(b)) continue
                    if (a.bottom <= b.top) continue
                    val bW = b.right - b.left
                    if (bW <= 0f) continue
                    val interW = min(a.right, b.right) - max(a.left, b.left)
                    if (interW <= 0f) continue
                    val minW = min(aW, bW)
                    val maxW = max(aW, bW)
                    if (interW / minW < STITCH_HORIZ_OVERLAP_MIN || maxW / minW > STITCH_WIDTH_RATIO_MAX) continue

                    val l = min(a.left, b.left).coerceIn(0f, maxX)
                    val t = min(a.top, b.top).coerceIn(0f, maxY)
                    val r = max(a.right, b.right).coerceIn(0f, maxX)
                    val bt = max(a.bottom, b.bottom).coerceIn(0f, maxY)
                    val stitchedBox = floatArrayOf(l, t, r, t, r, bt, l, bt)
                    val stitched = Candidate(
                        sliceStart = a.sliceStart,
                        sliceEnd = b.sliceEnd,
                        box = stitchedBox,
                        score = max(a.score, b.score),
                        left = l,
                        top = t,
                        right = r,
                        bottom = bt,
                        area = max(0f, r - l) * max(0f, bt - t),
                        clippedTop = a.clippedTop,
                        clippedBot = b.clippedBot,
                        safeClearance = if (!a.clippedTop && !b.clippedBot) SAFE_SEAM_CLEARANCE_PX else min(a.safeClearance, b.safeClearance),
                        priorityBias = max(a.priorityBias, b.priorityBias),
                    )
                    if (i > j) {
                        working.removeAt(i)
                        working.removeAt(j)
                    } else {
                        working.removeAt(j)
                        working.removeAt(i)
                    }
                    working.add(stitched)
                    mergedAny = true
                    break@outer
                }
            }
        }
        return working
    }

    private fun dedupCandidates(candidates: List<Candidate>): List<Candidate> {
        if (candidates.size <= 1) return candidates
        val ordered = candidates.sortedWith(
            compareByDescending<Candidate> { it.priorityBias }
                .thenBy { it.seamClipped }
                .thenByDescending { it.safeClearance }
                .thenByDescending { it.area }
                .thenByDescending { it.score }
        )
        val kept = ArrayList<Candidate>(ordered.size)
        for (cand in ordered) {
            var suppressed = false
            for (prev in kept) {
                if (prev.sharesSliceWith(cand)) continue
                val inter = intersectArea(cand, prev)
                if (inter <= 0f || cand.area <= 0f) continue
                val union = cand.area + prev.area - inter
                val iou = if (union > 0f) inter / union else 0f
                val candCover = inter / cand.area
                val isDup = if (cand.seamClipped && !prev.seamClipped) {
                    iou >= CLIPPED_SUPPRESS_IOU || candCover >= CLIPPED_SUPPRESS_COVER
                } else {
                    iou >= DUP_IOU_THRESH || candCover >= DUP_CONTAIN_THRESH
                }
                if (isDup) {
                    suppressed = true
                    break
                }
            }
            if (!suppressed) {
                kept.add(cand)
            }
        }
        return kept
    }

    private fun dedupDiscards(discards: List<Candidate>, survivingKept: List<Candidate>): List<Candidate> {
        if (discards.isEmpty()) return emptyList()
        val ordered = discards.sortedWith(
            compareBy<Candidate> { it.seamClipped }
                .thenByDescending { it.score }
        )
        val kept = ArrayList<Candidate>(ordered.size)
        for (cand in ordered) {
            if (cand.seamClipped && cand.area > 0f) {
                val coveredByKept = survivingKept.any { intact ->
                    !intact.seamClipped && !intact.sharesSliceWith(cand) && run {
                        val inter = intersectArea(cand, intact)
                        inter > 0f && inter / cand.area >= CLIPPED_SUPPRESS_COVER
                    }
                }
                if (coveredByKept) continue
            }
            val dupDiscard = kept.any { prev ->
                !prev.sharesSliceWith(cand) && run {
                    val inter = intersectArea(cand, prev)
                    if (inter <= 0f) false
                    else {
                        val union = cand.area + prev.area - inter
                        union > 0f && inter / union >= DISC_DUP_IOU_THRESH
                    }
                }
            }
            if (!dupDiscard) {
                kept.add(cand)
            }
        }
        return kept
    }

    private fun intersectArea(a: Candidate, b: Candidate): Float {
        val interW = min(a.right, b.right) - max(a.left, b.left)
        if (interW <= 0f) return 0f
        val interH = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (interH <= 0f) return 0f
        return interW * interH
    }
}
