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
                analyze(group, roi, pixels, groups.flatMap { it.members }, check)
            }
            check()
            result.copy(elapsedNanos = System.nanoTime() - blockStart)
        }
        return BoundaryPage(results, used, peak, System.nanoTime() - start)
    }

    private fun analyze(group: BoundaryGroup, roi: BoundaryRoi, pixels: IntArray, pageMembers: List<BoundaryQuad>, check: () -> Unit): BoundaryResult {
        val w = roi.width; val h = roi.height; val n = pixels.size
        fun rejected(reason: BoundaryReason, metrics: BoundaryMetrics = BoundaryMetrics()) =
            BoundaryResult(group, roi, BoundaryConfidence.LOW, reason, metrics = metrics)

        val text = ByteArray(n)
        val pageText = ByteArray(n)
        val nearbyMembers = pageMembers.filter { quad ->
            quad.points.size == 8 && quad.points.all { it.isFinite() } &&
                quad.points.filterIndexed { i, _ -> i % 2 == 0 }.let { it.max() >= roi.left && it.min() <= roi.right } &&
                quad.points.filterIndexed { i, _ -> i % 2 != 0 }.let { it.max() >= roi.top && it.min() <= roi.bottom }
        }
        val edge = ByteArray(n)
        val histogram = IntArray(4096)
        val surroundingHistogram = IntArray(4096)
        val ring = ceil(group.fontSize * BoundaryPolicy.BACKGROUND_RING_FONT_FACTOR).toInt().coerceAtLeast(2)
        val memberBounds = group.members.map { q ->
            floatArrayOf(q.points.filterIndexed { i, _ -> i % 2 == 0 }.min(), q.points.filterIndexed { i, _ -> i % 2 != 0 }.min(),
                q.points.filterIndexed { i, _ -> i % 2 == 0 }.max(), q.points.filterIndexed { i, _ -> i % 2 != 0 }.max())
        }
        val surrounding = ByteArray(n)
        for (y in 0 until h) {
            check()
            for (x in 0 until w) {
                val i = y * w + x
                if (group.members.any { BoundaryGeometry.contains(it, roi.left + x + .5f, roi.top + y + .5f) }) text[i] = 1
                if (nearbyMembers.any { BoundaryGeometry.contains(it, roi.left + x + .5f, roi.top + y + .5f) }) pageText[i] = 1
                val p = pixels[i]
                if ((x > 0 && distance(p, pixels[i - 1]) >= BoundaryPolicy.STRONG_EDGE) ||
                    (x + 1 < w && distance(p, pixels[i + 1]) >= BoundaryPolicy.STRONG_EDGE) ||
                    (y > 0 && distance(p, pixels[i - w]) >= BoundaryPolicy.STRONG_EDGE) ||
                    (y + 1 < h && distance(p, pixels[i + w]) >= BoundaryPolicy.STRONG_EDGE)) edge[i] = 1
                if (text[i].toInt() != 0 && edge[i].toInt() == 0) histogram[bin(p)]++
                if (pageText[i].toInt() == 0 && edge[i].toInt() == 0 && memberBounds.any { bounds ->
                    roi.left + x >= bounds[0] - ring && roi.left + x <= bounds[2] + ring &&
                        roi.top + y >= bounds[1] - ring && roi.top + y <= bounds[3] + ring
                }) { surrounding[i] = 1; surroundingHistogram[bin(p)]++ }
            }
        }
        val useSurrounding = surroundingHistogram.max() >= BoundaryPolicy.MIN_BACKGROUND_SAMPLES
        val backgroundHistogram = if (useSurrounding) surroundingHistogram else histogram
        val best = backgroundHistogram.indices.maxByOrNull { backgroundHistogram[it] } ?: return rejected(BoundaryReason.NO_BACKGROUND)
        if (backgroundHistogram[best] < BoundaryPolicy.MIN_BACKGROUND_SAMPLES) return rejected(BoundaryReason.NO_BACKGROUND)
        var rr = 0L; var gg = 0L; var bb = 0L; var count = 0
        for (i in 0 until n) {
            if (i % 4096 == 0) check()
            if ((if (useSurrounding) surrounding[i].toInt() != 0 else text[i].toInt() != 0 && edge[i].toInt() == 0) && bin(pixels[i]) == best) {
                rr += (pixels[i] ushr 16) and 255; gg += (pixels[i] ushr 8) and 255; bb += pixels[i] and 255; count++
            }
        }
        val background = (0xff000000.toInt() or ((rr / count).toInt() shl 16) or ((gg / count).toInt() shl 8) or (bb / count).toInt())
        val allowed = ByteArray(n) { i -> if (distance(pixels[i], background) <= BoundaryPolicy.COLOR_DISTANCE) 1 else 0 }
        // Close only an isolated one-pixel discontinuity in a strong edge, never a larger opening.
        val foregroundEdge = ByteArray(n) { if (edge[it].toInt() != 0 && allowed[it].toInt() == 0) 1 else 0 }
        val barrier = foregroundEdge.copyOf()
        for (y in 1 until h - 1) {
            check()
            for (x in 1 until w - 1) {
                val i = y * w + x
                if (pageText[i].toInt() == 0 && ((foregroundEdge[i - 1].toInt() != 0 && foregroundEdge[i + 1].toInt() != 0) ||
                    (foregroundEdge[i - w].toInt() != 0 && foregroundEdge[i + w].toInt() != 0))) barrier[i] = 1
            }
        }
        val labels = IntArray(n)
        val queue = IntArray(n)
        var label = 0
        val touchesBoundary = mutableListOf(false)
        // Label every background component reached by OCR support. A scan-order pixel can belong
        // to a glyph counter or the outside of an expanded OCR quad, not the bubble background.
        for (seed in 0 until n) {
            if (seed % 4096 == 0) check()
            if (text[seed].toInt() == 0 || allowed[seed].toInt() == 0 || barrier[seed].toInt() != 0 || labels[seed] != 0) continue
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
            touchesBoundary += touches
        }
        var candidate = 0
        for (member in group.members) {
            val votes = IntArray(label + 1)
            for (y in 0 until h) {
                check()
                for (x in 0 until w) {
                    val id = labels[y * w + x]
                    if (id != 0 && BoundaryGeometry.contains(member, roi.left + x + .5f, roi.top + y + .5f)) votes[id]++
                }
            }
            val bestLabel = (1..label).maxByOrNull { votes[it] } ?: return rejected(BoundaryReason.NO_SEED)
            if (votes[bestLabel] == 0) return rejected(BoundaryReason.NO_SEED)
            if (touchesBoundary[bestLabel]) return rejected(BoundaryReason.LEAKED_TO_ROI)
            if (candidate != 0 && candidate != bestLabel) return rejected(BoundaryReason.MULTIPLE_CANDIDATES)
            val runnerUp = (1..label).filter { it != bestLabel }.maxOfOrNull { votes[it] } ?: 0
            if (runnerUp >= votes[bestLabel] * BoundaryPolicy.AMBIGUOUS_SUPPORT_RATIO)
                return rejected(BoundaryReason.MULTIPLE_CANDIDATES)
            candidate = bestLabel
        }
        val inside = ByteArray(n) { if (labels[it] == candidate) 1 else 0 }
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
                holes++; if (pageText[i].toInt() != 0) supportedHoles++
            }
        }
        if (holes > 0 && supportedHoles.toFloat() / holes < BoundaryPolicy.MIN_HOLE_TEXT_SUPPORT)
            return rejected(BoundaryReason.TEXTURE_OR_GRADIENT)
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
                if (pageText[i].toInt() == 0) { distances[distance(pixels[i], background)]++; samples++ }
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
