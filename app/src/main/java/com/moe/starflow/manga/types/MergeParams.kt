package com.moe.starflow.manga.types
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*

/**
 * TextRegionMerger 可调参数。
 *
 * - [lineGapFactor]（`merge_line_gap_factor`）：直接控制相邻行/列允许合并的最大间距倍数（默认 0.65×字号）。
 * - [alignToleranceFactor]（`merge_align_tolerance`）：直接控制主轴对齐与居中/弧边错位容忍倍数（默认 0.75×字号）。
 * - [discardConnectionGap] / [charGapTolerance2] 保留用于向后兼容。
 */
data class MergeParams(
    val discardConnectionGap: Float = DISCARD_CONNECTION_GAP_DEFAULT,
    val charGapTolerance2: Float = CHAR_GAP_TOLERANCE2_DEFAULT,
    val lineGapFactor: Float = LINE_GAP_FACTOR_DEFAULT,
    val alignToleranceFactor: Float = ALIGN_TOLERANCE_FACTOR_DEFAULT
) {
    companion object {
        const val KEY_LINE_GAP_FACTOR = "merge_line_gap_factor"
        const val KEY_ALIGN_TOLERANCE = "merge_align_tolerance"

        const val LINE_GAP_FACTOR_DEFAULT = 0.65f
        const val MIN_LINE_GAP_FACTOR = 0.30f
        const val MAX_LINE_GAP_FACTOR = 1.50f

        const val ALIGN_TOLERANCE_FACTOR_DEFAULT = 0.75f
        const val MIN_ALIGN_TOLERANCE = 0.30f
        const val MAX_ALIGN_TOLERANCE = 1.80f

        const val DISCARD_CONNECTION_GAP_DEFAULT = 1.8f
        const val CHAR_GAP_TOLERANCE2_DEFAULT = 3.0f
        const val MIN_DISCARD_GAP = 1.0f
        const val MAX_DISCARD_GAP = 4.0f
        const val MIN_CHAR_GAP2 = 1.0f
        const val MAX_CHAR_GAP2 = 5.0f
    }
}
