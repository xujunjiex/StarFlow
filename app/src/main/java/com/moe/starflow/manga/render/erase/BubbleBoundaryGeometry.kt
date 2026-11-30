package com.moe.starflow.manga.render.erase

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

internal data class BoundaryQuad(val points: FloatArray)
internal data class BoundaryGroup(
    val id: Int,
    val members: List<BoundaryQuad>,
    val fontSize: Float,
    val direction: String,
    val memberIndices: List<Int>
)
internal data class BoundaryRoi(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val area get() = width * height
    val longArea get() = width.toLong() * height
}
internal enum class BoundaryConfidence { HIGH, MEDIUM, LOW }
internal enum class BoundaryReason {
    ACCEPTED, INVALID_GEOMETRY, ROI_TOO_LARGE, PAGE_BUDGET_EXCEEDED,
    NO_BACKGROUND, NO_SEED, LEAKED_TO_ROI, MULTIPLE_CANDIDATES,
    INSUFFICIENT_TEXT_COVERAGE, TEXT_OUTSIDE_BOUNDARY, UNSUPPORTED_BOUNDARY, TEXTURE_OR_GRADIENT
}
internal data class BoundaryMetrics(
    val interiorArea: Int = 0,
    val textCoverage: Float = 0f,
    val edgeSupport: Float = 0f,
    val colorSpread: Float = 0f,
    val compactness: Float = 0f,
    val sourceBounds: BoundaryRoi? = null,
    val minMemberCoverage: Float = 0f,
    val softRecalled: Boolean = false
)
internal data class BoundaryResult(
    val group: BoundaryGroup,
    val roi: BoundaryRoi?,
    val confidence: BoundaryConfidence,
    val reason: BoundaryReason,
    val interior: ByteArray? = null,
    val boundary: ByteArray? = null,
    val metrics: BoundaryMetrics = BoundaryMetrics(),
    val elapsedNanos: Long = 0,
    // Diagnostic candidates are independent of the whole-group safety decision. They are
    // never an erasure permission, and contain only members individually inside that region.
    val candidates: List<BoundaryResult> = emptyList(),
    // Foreground holes already certified by this boundary pass, including filtered/missed
    // glyphs. Owned by this result in ROI coordinates; never inferred from a layout box.
    val enclosedText: ByteArray? = null
)
internal data class BoundaryPage(
    val results: List<BoundaryResult>,
    val analyzedPixels: Long,
    val peakRoiPixels: Int,
    val elapsedNanos: Long
) {
    fun regions(groupId: Int? = null): List<BoundaryResult> = results
        .filter { groupId == null || it.group.id == groupId }
        .flatMap { if (it.interior != null) listOf(it) else it.candidates }
        .distinctBy { it.metrics.sourceBounds to it.metrics.interiorArea }
}
internal object BoundaryGeometry {
    /** Fit search whitespace before any pixel work. The common cap leaves small windows
     * unchanged and shares the remaining page budget between larger ones. If even minimum
     * windows exceed it, analyzePage retains ordered budget exhaustion and hard rejection. */
    fun pageRois(groups: List<BoundaryGroup>, width: Int, height: Int,
                 check: () -> Unit): List<BoundaryRoi?> {
        fun plan(cap: Int) = groups.map { check(); roi(it,width,height,cap) }
        fun cost(rois: List<BoundaryRoi?>) = rois.sumOf {
            it?.longArea?.takeIf { area -> area <= BoundaryPolicy.MAX_ROI_PIXELS } ?: 0L
        }
        val full=plan(BoundaryPolicy.MAX_ROI_PIXELS)
        if (cost(full) <= BoundaryPolicy.MAX_PAGE_PIXELS) return full
        var low=0; var high=BoundaryPolicy.MAX_ROI_PIXELS
        while (low < high) {
            val mid=low+(high-low+1)/2
            if (cost(plan(mid)) <= BoundaryPolicy.MAX_PAGE_PIXELS) low=mid else high=mid-1
        }
        return plan(low)
    }

    fun roi(group: BoundaryGroup, width: Int, height: Int,
            pixelBudget: Int = BoundaryPolicy.MAX_ROI_PIXELS): BoundaryRoi? {
        if (width <= 0 || height <= 0 || group.members.isEmpty() ||
            !group.fontSize.isFinite() || group.fontSize <= 0f) return null
        var l = width.toFloat(); var t = height.toFloat(); var r = 0f; var b = 0f
        for (member in group.members) {
            val p = member.points
            if (p.size != 8 || p.any { !it.isFinite() }) return null
            var area = 0.0
            for (i in 0..3) {
                val j = (i + 1) % 4
                val x = p[2 * i]; val y = p[2 * i + 1]
                if (x < 0 || y < 0 || x > width || y > height) return null
                area += x.toDouble() * p[2 * j + 1] - p[2 * j].toDouble() * y
                l = min(l, x); t = min(t, y); r = max(r, x); b = max(b, y)
            }
            if (kotlin.math.abs(area) < 2 * BoundaryPolicy.MIN_QUAD_AREA) return null
        }
        fun window(pad: Int) = BoundaryRoi(
            floor(l.toDouble() - pad).coerceIn(0.0, width.toDouble()).toInt(),
            floor(t.toDouble() - pad).coerceIn(0.0, height.toDouble()).toInt(),
            ceil(r.toDouble() + pad).coerceIn(0.0, width.toDouble()).toInt(),
            ceil(b.toDouble() + pad).coerceIn(0.0, height.toDouble()).toInt()
        )
        val target = max(BoundaryPolicy.MIN_ROI_PADDING.toDouble(),
            ceil(group.fontSize.toDouble() * BoundaryPolicy.ROI_FONT_PADDING))
            .coerceAtMost(max(width,height).toDouble()).toInt()
        var planned = window(target)
        if (planned.longArea > pixelBudget) {
            // Plan once, before reading pixels. Large source-page glyphs must not cause an
            // otherwise small closed bubble to be rejected for unrelated search whitespace.
            // The minimum window can still exceed the budget; analyzePage rejects it then.
            var low = BoundaryPolicy.MIN_ROI_PADDING
            var high = max(low,target)
            while (low < high) {
                val mid = low + (high.toLong()-low+1).div(2).toInt()
                if (window(mid).longArea <= pixelBudget) low = mid else high = mid-1
            }
            planned = window(low)
        }
        return planned.takeIf { it.width >= BoundaryPolicy.MIN_ROI_SIDE && it.height >= BoundaryPolicy.MIN_ROI_SIDE }
    }

    fun contains(quad: BoundaryQuad, x: Float, y: Float): Boolean {
        var positive = false; var negative = false
        val p = quad.points
        for (i in 0..3) {
            val j = (i + 1) % 4
            val cross = (p[2 * j] - p[2 * i]) * (y - p[2 * i + 1]) -
                (p[2 * j + 1] - p[2 * i + 1]) * (x - p[2 * i])
            if (cross > 0) positive = true
            if (cross < 0) negative = true
        }
        return !(positive && negative)
    }
}

/** Versioned initial thresholds; rejection gates cannot be compensated by a score. */
internal object BoundaryPolicy {
    const val VERSION = "boundary-v3.5-enclosed-text"
    const val MAX_ROI_PIXELS = EraseGeometry.MAX_ERASE_PIXELS
    const val MAX_PAGE_PIXELS = 6_000_000L
    // Search upper bound, fitted once to MAX_ROI_PIXELS before reading source pixels.
    const val ROI_FONT_PADDING = 8
    const val MIN_ROI_PADDING = 16
    const val MIN_ROI_SIDE = 4
    const val MIN_QUAD_AREA = 1.0
    const val MIN_BACKGROUND_SAMPLES = 4
    const val BACKGROUND_RING_FONT_FACTOR = .25f
    const val AMBIGUOUS_SUPPORT_RATIO = .5f
    const val COLOR_DISTANCE = 24
    const val STRONG_EDGE = 40
    const val MIN_HOLE_TEXT_SUPPORT = .9f
    // Retain the middle 75% of the short side for geometry coverage; the full quad's
    // original ink is checked separately against the interior and protected outline.
    const val OCR_PADDING_SIDE_FACTOR = .125f
    const val MISSED_TEXT_REACH_FONT_FACTOR = 2f
    const val MAX_MISSED_GLYPH_SIDE_FONT_FACTOR = 2f
    const val MAX_MISSED_GLYPH_AREA_FONT_FACTOR = 1f
    const val ATTACHED_TEXT_GAP_FONT_FACTOR = 1f
    // const val ATTACHED_CONTOUR_COLOR_DISTANCE = 64 // 停用的墙线同色限制。
    const val MAX_UNSUPPORTED_HOLE_AREA_RATIO = .12f
    const val MAX_INTERIOR_TO_TEXT_RATIO = 20f
    const val MIN_COMPACTNESS = .2f
    const val MIN_DOT_AREA = 4
    const val MAX_DOT_SIDE = 4
    const val MIN_DOT_DENSITY = .7f
    const val MIN_REPEATED_DOTS = 24
    const val MIN_DOT_GRID_SIDE = 4
    const val MIN_TEXT_COVERAGE = .95f
    const val MIN_EDGE_SUPPORT = .85f
    const val EDGE_SUPPORT_RADIUS = 2
    const val COLOR_SPREAD_PERCENTILE = .95
    const val MAX_COLOR_SPREAD = 18f
    const val HIGH_COLOR_SPREAD = 8f
    const val HIGH_COMPACTNESS = .25f
    const val BOUNDARY_RADIUS_FONT_FACTOR = .12f
    const val MIN_BOUNDARY_RADIUS = 2
    const val MAX_BOUNDARY_RADIUS = 8
}
