package com.moe.starflow.manga.engine

import kotlin.math.max
import kotlin.math.min

/**
 * 超长条漫跨切片 DET 框坐标还原、内部切缝残框退让与去重合并器（PP-OCRv6 / PP-OCRv5 共用）。
 *
 * 约定：
 * - 只对来自**不同切片**的检测框执行去重，绝不误删同一切片内紧邻重叠的正常文字行；
 * - 仅在重叠切缝（`hasOverlapTop` / `hasOverlapBottom`）触发切缝残框判定；纯色空白带切缝与原页首尾边不受影响；
 * - 切缝残框若被邻片非截断框覆盖则自动退让丢弃，若周围无非截断框覆盖（如巨型跨缝特效字）则保守保留。
 */
internal object LongStripBoxMerger {

    private const val SEAM_MARGIN_PX = 6f
    private const val DUP_IOU_THRESH = 0.45f
    private const val DUP_MIN_COVER_THRESH = 0.72f
    private const val CLIPPED_SUPPRESS_IOU = 0.15f
    private const val CLIPPED_SUPPRESS_COVER = 0.20f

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
        val sliceIndex: Int,
        val box: FloatArray,
        val score: Float,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val area: Float,
        val seamClipped: Boolean,
        val seamClearance: Float,
        val priorityBias: Int = 0,
    )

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
        val mergedDiscBoxes = ArrayList<FloatArray>()
        val mergedDiscScores = ArrayList<Float>()
        val mergedDiscReasons = ArrayList<String>()

        for ((sliceIdx, out) in sliceOutputs.withIndex()) {
            val slice = out.slice
            val keptCount = out.keptBoxes.size
            for (i in 0 until keptCount) {
                val mapped = offsetBox(out.keptBoxes[i], slice.top, srcHeight, srcWidth)
                val score = out.keptScores.getOrElse(i) { 0f }
                keptCandidates.add(buildCandidate(sliceIdx, mapped, score, slice, priorityBias = 1))
            }
            // sourceMembers 通常包含 keptBoxes + 尺寸被拒的真实 DET 成员；保留额外的尺寸被拒成员供擦除名册使用
            for (i in keptCount until out.sourceMembers.size) {
                val mapped = offsetBox(out.sourceMembers[i], slice.top, srcHeight, srcWidth)
                extraRosterCandidates.add(buildCandidate(sliceIdx, mapped, 0f, slice, priorityBias = 0))
            }
            for (i in out.discardedBoxes.indices) {
                mergedDiscBoxes.add(offsetBox(out.discardedBoxes[i], slice.top, srcHeight, srcWidth))
                mergedDiscScores.add(out.discardedScores.getOrElse(i) { 0f })
                mergedDiscReasons.add(out.discardedReasons.getOrElse(i) { "" })
            }
        }

        val survivingKept = dedupCandidates(keptCandidates)
        val rosterMerged = if (extraRosterCandidates.isEmpty()) {
            survivingKept.map { it.box }
        } else {
            dedupCandidates(survivingKept + extraRosterCandidates).map { it.box }
        }

        return MergedOutput(
            keptBoxes = survivingKept.map { it.box },
            keptScores = survivingKept.map { it.score },
            discardedBoxes = mergedDiscBoxes,
            discardedScores = mergedDiscScores,
            discardedReasons = mergedDiscReasons,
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
        val seamClipped = clippedTop || clippedBot

        var clearance = Float.POSITIVE_INFINITY
        if (slice.hasOverlapTop) {
            clearance = min(clearance, minY - slice.top)
        }
        if (slice.hasOverlapBottom) {
            clearance = min(clearance, slice.bottom - maxY)
        }
        return Candidate(
            sliceIndex = sliceIndex,
            box = box,
            score = score,
            left = minX,
            top = minY,
            right = maxX,
            bottom = maxY,
            area = area,
            seamClipped = seamClipped,
            seamClearance = clearance,
            priorityBias = priorityBias,
        )
    }

    private fun dedupCandidates(candidates: List<Candidate>): List<Candidate> {
        if (candidates.size <= 1) return candidates
        val ordered = candidates.sortedWith(
            compareByDescending<Candidate> { it.priorityBias }
                .thenBy { it.seamClipped }
                .thenByDescending { it.seamClearance }
                .thenByDescending { it.score }
                .thenByDescending { it.area }
        )
        val kept = ArrayList<Candidate>(ordered.size)
        for (cand in ordered) {
            var suppressed = false
            for (prev in kept) {
                if (prev.sliceIndex == cand.sliceIndex) continue
                val interW = min(cand.right, prev.right) - max(cand.left, prev.left)
                if (interW <= 0f) continue
                val interH = min(cand.bottom, prev.bottom) - max(cand.top, prev.top)
                if (interH <= 0f) continue
                val inter = interW * interH
                val minArea = min(cand.area, prev.area)
                if (minArea <= 0f) continue
                val union = cand.area + prev.area - inter
                val iou = if (union > 0f) inter / union else 0f
                val minCover = inter / minArea
                val isDup = if (cand.seamClipped && !prev.seamClipped) {
                    iou >= CLIPPED_SUPPRESS_IOU || minCover >= CLIPPED_SUPPRESS_COVER
                } else {
                    iou >= DUP_IOU_THRESH || minCover >= DUP_MIN_COVER_THRESH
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
}
