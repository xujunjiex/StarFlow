package com.moe.starflow.manga.render.erase

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Pure ROI processing. The caller owns the source; only this page owns the returned mask arrays. */
internal object BubbleBoundaryAnalyzer {
    fun analyzePage(width: Int, height: Int, groups: List<BoundaryGroup>, read: (BoundaryRoi) -> IntArray,
                    check: () -> Unit = {}): BoundaryPage {
        val start = System.nanoTime()
        var used = 0L; var peak = 0; var exhausted = false
        val results = groups.map { group ->
            check()
            val blockStart = System.nanoTime()
            val roi = BoundaryGeometry.roi(group, width, height)
            val reason = when {
                exhausted -> BoundaryReason.PAGE_BUDGET_EXCEEDED
                roi == null -> BoundaryReason.INVALID_GEOMETRY
                roi.longArea > BoundaryPolicy.MAX_ROI_PIXELS -> BoundaryReason.ROI_TOO_LARGE
                used + roi.longArea > BoundaryPolicy.MAX_PAGE_PIXELS -> {
                    exhausted = true
                    BoundaryReason.PAGE_BUDGET_EXCEEDED
                }
                else -> null
            }
            val result = if (reason != null) BoundaryResult(group, roi, BoundaryConfidence.LOW, reason) else {
                roi!!
                used += roi.longArea; peak = max(peak, roi.area)
                val pixels = read(roi)
                require(pixels.size == roi.area) { "ROI pixel count must match its geometry" }
                analyze(group, roi, pixels, check)
            }
            check()
            result.copy(elapsedNanos = System.nanoTime() - blockStart)
        }
        return BoundaryPage(results, used, peak, System.nanoTime() - start)
    }

    private fun analyze(group: BoundaryGroup, roi: BoundaryRoi, pixels: IntArray, check: () -> Unit): BoundaryResult {
        val w = roi.width; val h = roi.height; val n = pixels.size
        fun rejected(reason: BoundaryReason, metrics: BoundaryMetrics = BoundaryMetrics()) =
            BoundaryResult(group, roi, BoundaryConfidence.LOW, reason, metrics = metrics)

        val text = ByteArray(n)
        val edge = ByteArray(n)
        val histogram = IntArray(4096)
        for (y in 0 until h) {
            check()
            for (x in 0 until w) {
                val i = y * w + x
                if (group.members.any { BoundaryGeometry.contains(it, roi.left + x + .5f, roi.top + y + .5f) }) text[i] = 1
                val p = pixels[i]
                if ((x > 0 && distance(p, pixels[i - 1]) >= BoundaryPolicy.STRONG_EDGE) ||
                    (x + 1 < w && distance(p, pixels[i + 1]) >= BoundaryPolicy.STRONG_EDGE) ||
                    (y > 0 && distance(p, pixels[i - w]) >= BoundaryPolicy.STRONG_EDGE) ||
                    (y + 1 < h && distance(p, pixels[i + w]) >= BoundaryPolicy.STRONG_EDGE)) edge[i] = 1
                if (text[i].toInt() != 0 && edge[i].toInt() == 0) histogram[bin(p)]++
            }
        }
        val best = histogram.indices.maxByOrNull { histogram[it] } ?: return rejected(BoundaryReason.NO_BACKGROUND)
        if (histogram[best] < BoundaryPolicy.MIN_BACKGROUND_SAMPLES) return rejected(BoundaryReason.NO_BACKGROUND)
        var rr = 0L; var gg = 0L; var bb = 0L; var count = 0
        for (i in 0 until n) {
            if (i % 4096 == 0) check()
            if (text[i].toInt() != 0 && edge[i].toInt() == 0 && bin(pixels[i]) == best) {
                rr += (pixels[i] ushr 16) and 255; gg += (pixels[i] ushr 8) and 255; bb += pixels[i] and 255; count++
            }
        }
        val background = (0xff000000.toInt() or ((rr / count).toInt() shl 16) or ((gg / count).toInt() shl 8) or (bb / count).toInt())
        val allowed = ByteArray(n) { i -> if (edge[i].toInt() == 0 && distance(pixels[i], background) <= BoundaryPolicy.COLOR_DISTANCE) 1 else 0 }
        // Close only an isolated one-pixel discontinuity in a strong edge, never a larger opening.
        val barrier = edge.copyOf()
        for (y in 1 until h - 1) {
            check()
            for (x in 1 until w - 1) {
                val i = y * w + x
                if ((edge[i - 1].toInt() != 0 && edge[i + 1].toInt() != 0) ||
                    (edge[i - w].toInt() != 0 && edge[i + w].toInt() != 0)) barrier[i] = 1
            }
        }
        val labels = IntArray(n)
        val queue = IntArray(n)
        var label = 0
        val candidates = mutableListOf<Int>()
        var leaked = false
        for (member in group.members) {
            check()
            var seed = -1
            for (i in 0 until n) {
                if (i % 4096 == 0) check()
                if (allowed[i].toInt() != 0 && barrier[i].toInt() == 0 &&
                    BoundaryGeometry.contains(member, roi.left + i % w + .5f, roi.top + i / w + .5f)) { seed = i; break }
            }
            if (seed < 0) return rejected(BoundaryReason.NO_SEED)
            if (labels[seed] != 0) continue
            label++
            var head = 0; var tail = 0
            labels[seed] = label; queue[tail++] = seed
            fun visit(j: Int) {
                if (labels[j] == 0 && allowed[j].toInt() != 0 && barrier[j].toInt() == 0) {
                    labels[j] = label; queue[tail++] = j
                }
            }
            var touches = false
            while (head < tail) {
                if (head % 4096 == 0) check()
                val i = queue[head++]; val x = i % w; val y = i / w
                if (x == 0 || x == w - 1 || y == 0 || y == h - 1) touches = true
                if (x > 0) visit(i - 1)
                if (x + 1 < w) visit(i + 1)
                if (y > 0) visit(i - w)
                if (y + 1 < h) visit(i + w)
            }
            leaked = leaked || touches
            candidates += label
        }
        if (leaked) return rejected(BoundaryReason.LEAKED_TO_ROI)
        if (candidates.size != 1) return rejected(BoundaryReason.MULTIPLE_CANDIDATES)
        val inside = ByteArray(n) { if (labels[it] == candidates[0]) 1 else 0 }
        // Exterior flood distinguishes enclosed glyph holes from the outside. Only OCR-supported holes may be filled.
        val outside = ByteArray(n)
        var head = 0; var tail = 0
        fun push(i: Int) {
            if (inside[i].toInt() == 0 && outside[i].toInt() == 0) { outside[i] = 1; queue[tail++] = i }
        }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
        while (head < tail) {
            if (head % 4096 == 0) check()
            val i = queue[head++]; val x = i % w; val y = i / w
            if (x > 0) push(i - 1)
            if (x + 1 < w) push(i + 1)
            if (y > 0) push(i - w)
            if (y + 1 < h) push(i + w)
        }
        var holes = 0; var supportedHoles = 0
        for (i in 0 until n) {
            if (i % 4096 == 0) check()
            if (inside[i].toInt() == 0 && outside[i].toInt() == 0) {
                holes++; if (text[i].toInt() != 0) supportedHoles++
            }
        }
        val rawArea = inside.count { it.toInt() != 0 }
        if (holes > rawArea * BoundaryPolicy.MAX_HOLE_TO_INTERIOR_RATIO ||
            (holes > 0 && supportedHoles.toFloat() / holes < BoundaryPolicy.MIN_HOLE_TEXT_SUPPORT)) return rejected(BoundaryReason.TEXTURE_OR_GRADIENT)
        for (i in 0 until n) if (outside[i].toInt() == 0) inside[i] = 1
        var coverage = 1f
        for (member in group.members) {
            var all = 0; var covered = 0
            for (y in 0 until h) {
                check()
                for (x in 0 until w) if (BoundaryGeometry.contains(member, roi.left + x + .5f, roi.top + y + .5f)) {
                    all++; if (inside[y * w + x].toInt() != 0) covered++
                }
            }
            coverage = min(coverage, if (all > 0) covered.toFloat() / all else 0f)
        }
        if (coverage < BoundaryPolicy.MIN_TEXT_COVERAGE) return rejected(BoundaryReason.INSUFFICIENT_TEXT_COVERAGE, BoundaryMetrics(textCoverage = coverage))
        val outline = ByteArray(n)
        var perimeter = 0; var edgeSupported = 0; var area = 0
        val distances = IntArray(256)
        var samples = 0
        for (y in 1 until h - 1) {
            check()
            for (x in 1 until w - 1) {
                val i = y * w + x
                if (inside[i].toInt() == 0) continue
                area++
                if (text[i].toInt() == 0) { distances[distance(pixels[i], background)]++; samples++ }
                if (inside[i - 1].toInt() == 0 || inside[i + 1].toInt() == 0 || inside[i - w].toInt() == 0 || inside[i + w].toInt() == 0) {
                    outline[i] = 1; perimeter++
                    var supported = false
                    val radius = BoundaryPolicy.EDGE_SUPPORT_RADIUS
                    for (dy in -radius..radius) for (dx in -radius..radius) {
                        val xx = x + dx; val yy = y + dy
                        if (xx in 0 until w && yy in 0 until h && edge[yy * w + xx].toInt() != 0) supported = true
                    }
                    if (supported) edgeSupported++
                }
            }
        }
        val support = if (perimeter > 0) edgeSupported.toFloat() / perimeter else 0f
        var seen = 0; var spread = 255f
        for (d in distances.indices) { seen += distances[d]; if (samples > 0 && seen >= ceil(samples * BoundaryPolicy.COLOR_SPREAD_PERCENTILE).toInt()) { spread = d.toFloat(); break } }
        val compactness = if (perimeter > 0) (4 * Math.PI * area / (perimeter.toDouble() * perimeter)).toFloat() else 0f
        val metrics = BoundaryMetrics(area, coverage, support, spread, compactness)
        if (support < BoundaryPolicy.MIN_EDGE_SUPPORT) return rejected(BoundaryReason.UNSUPPORTED_BOUNDARY, metrics)
        if (spread > BoundaryPolicy.MAX_COLOR_SPREAD) return rejected(BoundaryReason.TEXTURE_OR_GRADIENT, metrics)
        val band = ByteArray(n)
        val radius = ceil(group.fontSize * BoundaryPolicy.BOUNDARY_RADIUS_FONT_FACTOR).toInt()
            .coerceIn(BoundaryPolicy.MIN_BOUNDARY_RADIUS, BoundaryPolicy.MAX_BOUNDARY_RADIUS)
        for (y in 0 until h) {
            check()
            for (x in 0 until w) if (outline[y * w + x].toInt() != 0) {
                for (yy in max(0, y - radius)..min(h - 1, y + radius))
                    for (xx in max(0, x - radius)..min(w - 1, x + radius)) band[yy * w + xx] = 1
            }
        }
        val confidence = if (spread <= BoundaryPolicy.HIGH_COLOR_SPREAD && compactness >= BoundaryPolicy.HIGH_COMPACTNESS) BoundaryConfidence.HIGH else BoundaryConfidence.MEDIUM
        return BoundaryResult(group, roi, confidence, BoundaryReason.ACCEPTED, inside, band, metrics)
    }

    private fun bin(p: Int) = ((p ushr 12) and 0xf00) or ((p ushr 8) and 0xf0) or ((p ushr 4) and 15)
    private fun distance(a: Int, b: Int): Int = maxOf(abs(((a ushr 16) and 255) - ((b ushr 16) and 255)),
        abs(((a ushr 8) and 255) - ((b ushr 8) and 255)), abs((a and 255) - (b and 255)))
}
