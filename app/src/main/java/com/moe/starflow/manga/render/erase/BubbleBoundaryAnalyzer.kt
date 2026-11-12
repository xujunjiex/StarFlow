package com.moe.starflow.manga.render.erase

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Pure ROI processing. The caller owns the source; only this page owns the returned mask arrays. */
internal object BubbleBoundaryAnalyzer {
    fun analyzePage(width: Int, height: Int, groups: List<BoundaryGroup>, read: (BoundaryRoi) -> IntArray,
                    check: () -> Unit = {}, completeMembers: List<BoundaryQuad>? = null,
                    onAnalyzed: ((BoundaryResult, IntArray) -> Unit)? = null): BoundaryPage {
        val start = System.nanoTime()
        val pageMembers = completeMembers ?: groups.flatMap { it.members }
        val rois = BoundaryGeometry.pageRois(groups,width,height,check)
        var used = 0L; var peak = 0; var exhausted = false
        val results = groups.mapIndexed { index, group ->
            check()
            val blockStart = System.nanoTime()
            val roi = rois[index]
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
                analyze(group, roi, pixels, pageMembers, width, height, check).also { onAnalyzed?.invoke(it,pixels) }
            }
            check()
            result.copy(elapsedNanos = System.nanoTime() - blockStart)
        }
        return BoundaryPage(results, used, peak, System.nanoTime() - start)
    }

    private fun analyze(group: BoundaryGroup, roi: BoundaryRoi, pixels: IntArray, pageMembers: List<BoundaryQuad>,
                        pageWidth: Int, pageHeight: Int, check: () -> Unit): BoundaryResult {
        val w = roi.width; val h = roi.height; val n = pixels.size
        fun rejected(reason: BoundaryReason, metrics: BoundaryMetrics = BoundaryMetrics()) =
            BoundaryResult(group, roi, BoundaryConfidence.LOW, reason, metrics = metrics)

        val text = ByteArray(n)
        val pageText = ByteArray(n)
        val ring = ceil(group.fontSize * BoundaryPolicy.BACKGROUND_RING_FONT_FACTOR).toInt().coerceAtLeast(2)
        val members = group.members.map { rasterMember(it, roi, ring, check) }
        members.forEach { member -> member.full.forEach { text[it] = 1 } }
        pageMembers.forEach { quad -> rasterQuad(quad, roi, check) { pageText[it] = 1 } }
        val edge = ByteArray(n)
        val histogram = IntArray(4096)
        val surroundingHistogram = IntArray(4096)
        val surrounding = ByteArray(n)
        members.forEach { member -> member.support.forEach { surrounding[it] = 1 } }
        for (y in 0 until h) {
            check()
            for (x in 0 until w) {
                val i = y * w + x
                val p = pixels[i]
                if ((x > 0 && distance(p, pixels[i - 1]) >= BoundaryPolicy.STRONG_EDGE) ||
                    (x + 1 < w && distance(p, pixels[i + 1]) >= BoundaryPolicy.STRONG_EDGE) ||
                    (y > 0 && distance(p, pixels[i - w]) >= BoundaryPolicy.STRONG_EDGE) ||
                    (y + 1 < h && distance(p, pixels[i + w]) >= BoundaryPolicy.STRONG_EDGE)) edge[i] = 1
                if (text[i].toInt() != 0 && edge[i].toInt() == 0) histogram[bin(p)]++
                if (surrounding[i].toInt() != 0 && pageText[i].toInt() == 0 && edge[i].toInt() == 0)
                    surroundingHistogram[bin(p)]++ else surrounding[i] = 0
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
        val sizes = mutableListOf(0)
        val seeds = ByteArray(n)
        members.forEach { member -> member.support.forEach { seeds[it] = 1 } }
        // Label every background component reached by OCR support. A scan-order pixel can belong
        // to a glyph counter or the outside of an expanded OCR quad, not the bubble background.
        for (seed in 0 until n) {
            if (seed % 4096 == 0) check()
            if (seeds[seed].toInt() == 0 || allowed[seed].toInt() == 0 || barrier[seed].toInt() != 0 || labels[seed] != 0) continue
            label++
            var head = 0; var tail = 0
            labels[seed] = label; queue[tail++] = seed
            fun visit(j: Int) {
                if (labels[j] == 0 && allowed[j].toInt() != 0 && barrier[j].toInt() == 0) {
                    labels[j] = label; queue[tail++] = j
                }
            }
            var touches = false; var pageSides = 0
            while (head < tail) {
                if (head % 4096 == 0) check()
                val i = queue[head++]; val x = i % w; val y = i / w
                // 停用规则（保留备查）：真实源页裁切也一律当成泄漏，会拒绝跨页边的正常气泡。
                // if (x == 0 || x == w - 1 || y == 0 || y == h - 1) touches = true
                // Only an artificial ROI edge is a leak. Reaching every side of the page
                // still cannot pass the real contour/perimeter and area evidence below.
                if ((x == 0 && roi.left > 0) || (x == w - 1 && roi.right < pageWidth) ||
                    (y == 0 && roi.top > 0) || (y == h - 1 && roi.bottom < pageHeight)) touches = true
                if(x==0 && roi.left==0)pageSides=pageSides or 1
                if(x==w-1 && roi.right==pageWidth)pageSides=pageSides or 2
                if(y==0 && roi.top==0)pageSides=pageSides or 4
                if(y==h-1 && roi.bottom==pageHeight)pageSides=pageSides or 8
                if (x > 0) visit(i - 1)
                if (x + 1 < w) visit(i + 1)
                if (y > 0) visit(i - w)
                if (y + 1 < h) visit(i + w)
            }
            touchesBoundary += touches || Integer.bitCount(pageSides) >= 3
            sizes += tail
        }
        val choices = members.map { member ->
            fun votes(indices: IntArray): IntArray {
                val counts = IntArray(label + 1)
                for ((j, i) in indices.withIndex()) {
                    if (j % 4096 == 0) check()
                    val id = labels[i]
                    // A glyph counter cannot supply a page region.
                    if (id != 0 && sizes[id] >= group.fontSize * group.fontSize) counts[id]++
                }
                return counts
            }
            // The margin provides seeds, but also reaches white exterior around small bubbles.
            // Prefer evidence inside the original text core when it has usable background.
            // Solid glyphs without core background still need the surrounding seed evidence.
            val coreVotes = votes(member.core)
            val votes = if (coreVotes.any { it > 0 }) coreVotes else votes(member.support)
            val bestLabel = (1..label).maxByOrNull { votes[it] } ?: 0
            val runnerUp = (1..label).filter { it != bestLabel }.maxOfOrNull { votes[it] } ?: 0
            val reason = when {
                bestLabel == 0 || votes[bestLabel] == 0 -> BoundaryReason.NO_SEED
                touchesBoundary[bestLabel] -> BoundaryReason.LEAKED_TO_ROI
                runnerUp >= votes[bestLabel]*BoundaryPolicy.AMBIGUOUS_SUPPORT_RATIO -> BoundaryReason.MULTIPLE_CANDIDATES
                else -> null
            }
            bestLabel to reason
        }
        val partitions = choices.indices.filter { choices[it].second == null }.groupBy { choices[it].first }
        val outcomes = partitions.map { (candidate, indices) ->
            val candidateGroup = if (indices.size == members.size) group else group.copy(
                members=indices.map { group.members[it] }, memberIndices=emptyList())
            finishCandidate(candidateGroup,roi,pixels,pageText,edge,background,labels,candidate,
                indices.map { members[it] },queue,check).let {
                if (it.interior != null && (partitions.size > 1 || choices.any { choice -> choice.second != null }))
                    compactCandidate(it,check) else it
            }
        }
        if (partitions.size == 1 && choices.all { it.second == null }) return outcomes.single()
        val reason = if (partitions.size > 1) BoundaryReason.MULTIPLE_CANDIDATES else
            choices.firstNotNullOfOrNull { it.second } ?: BoundaryReason.NO_SEED
        return rejected(reason).copy(candidates=outcomes.flatMap { if (it.interior != null) listOf(it) else it.candidates })
    }

    private fun finishCandidate(group: BoundaryGroup, roi: BoundaryRoi, pixels: IntArray,
                                pageText: ByteArray, edge: ByteArray, background: Int, labels: IntArray,
                                candidate: Int, members: List<MemberRaster>, queue: IntArray,
                                check: () -> Unit): BoundaryResult {
        val w = roi.width; val h = roi.height; val n = pixels.size
        fun rejected(reason: BoundaryReason, metrics: BoundaryMetrics = BoundaryMetrics()) =
            BoundaryResult(group,roi,BoundaryConfidence.LOW,reason,metrics=metrics)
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
        if (!supportedHoles(inside, outside, pageText, members, roi, group.fontSize, queue, check))
            return rejected(BoundaryReason.TEXTURE_OR_GRADIENT)
        val enclosedText = ByteArray(n)
        for (i in 0 until n) {
            if (i % 4096 == 0) check()
            if (outside[i].toInt() == 0) {
                if (inside[i].toInt() == 0) enclosedText[i] = 1
                inside[i] = 1
            }
        }
        val coverages = members.map { member ->
            var covered = 0
            for ((j, i) in member.core.withIndex()) {
                if (j % 4096 == 0) check()
                if (inside[i].toInt() != 0) covered++
            }
            if (member.core.isNotEmpty()) covered.toFloat()/member.core.size else 0f
        }
        val radius = ceil(group.fontSize * BoundaryPolicy.BOUNDARY_RADIUS_FONT_FACTOR).toInt()
            .coerceIn(BoundaryPolicy.MIN_BOUNDARY_RADIUS, BoundaryPolicy.MAX_BOUNDARY_RADIUS)
        val geometryEligible = members.indices.filter { index ->
            if(coverages[index]>=BoundaryPolicy.MIN_TEXT_COVERAGE)true else {
                // A rectangular DET margin can cross a curved contour while every glyph is
                // inside. Require an internal member center AND actual enclosed ink instead
                // of allowing empty rectangle corners to veto the region. The full original
                // quad's external ink is still checked below; no mask is clipped to pass.
                val p=group.members[index].points
                val cx=floor((p[0]+p[2]+p[4]+p[6])/4f).toInt()-roi.left
                val cy=floor((p[1]+p[3]+p[5]+p[7])/4f).toInt()-roi.top
                cx in 0 until w && cy in 0 until h && inside[cy*w+cx].toInt()!=0 &&
                    members[index].full.withIndex().any { (j,i) ->
                        if(j%4096==0)check()
                        inside[i].toInt()!=0 && distance(pixels[i],background)>=BoundaryPolicy.STRONG_EDGE
                    }
            }
        }
        // The alternative proof may exempt real contour ink, never an isolated outside
        // character merely close to it. Trace only exterior foreground connected to the
        // actual internal contour; reuse the page-owned queue and honor cancellation.
        val contourInk=if(geometryEligible.any { coverages[it]<BoundaryPolicy.MIN_TEXT_COVERAGE })ByteArray(n).also { mask ->
            var front=0;var end=0
            fun push(i:Int) {
                if(mask[i].toInt()==0 && inside[i].toInt()==0 && distance(pixels[i],background)>BoundaryPolicy.COLOR_DISTANCE) {
                    mask[i]=1;queue[end++]=i
                }
            }
            for(y in 1 until h-1) { check(); for(x in 1 until w-1) {
                val i=y*w+x
                if(inside[i].toInt()==0 && (inside[i-1].toInt()!=0 || inside[i+1].toInt()!=0 ||
                    inside[i-w].toInt()!=0 || inside[i+w].toInt()!=0))push(i)
            } }
            while(front<end) {
                if(front%4096==0)check()
                val i=queue[front++];val x=i%w;val y=i/w
                for(yy in max(0,y-1)..min(h-1,y+1))for(xx in max(0,x-1)..min(w-1,x+1))push(yy*w+xx)
            }
        } else null
        val eligible = geometryEligible.filter { index ->
            // Removing recognition whitespace must not hide actual ink outside the region's
            // protected outline. Check the original quad, including every excluded margin.
            members[index].full.withIndex().none { (j, i) ->
                if (j % 4096 == 0) check()
                if (inside[i].toInt() != 0 || distance(pixels[i],background) <= BoundaryPolicy.COLOR_DISTANCE) false
                else if(coverages[index]<BoundaryPolicy.MIN_TEXT_COVERAGE && contourInk?.get(i)?.toInt()!=1)true
                else {
                    val x=i%w; val y=i/w
                    var protected=false
                    for (yy in max(0,y-radius)..min(h-1,y+radius)) {
                        for (xx in max(0,x-radius)..min(w-1,x+radius)) {
                            if (inside[yy*w+xx].toInt() != 0) { protected=true; break }
                        }
                        if (protected) break
                    }
                    !protected
                }
            }
        }
        val coverage = coverages.minOrNull() ?: 0f
        val coverageReason = if (geometryEligible.size != members.size) BoundaryReason.INSUFFICIENT_TEXT_COVERAGE
            else BoundaryReason.TEXT_OUTSIDE_BOUNDARY
        if (eligible.isEmpty()) return rejected(coverageReason,BoundaryMetrics(textCoverage=coverage))
        val outline = ByteArray(n)
        var perimeter = 0; var edgeSupported = 0; var area = 0
        var left = w; var right = 0; var top = h; var bottom = 0
        val distances = IntArray(256)
        var samples = 0
        for (y in 1 until h - 1) {
            check()
            for (x in 1 until w - 1) {
                val i = y * w + x
                if (inside[i].toInt() == 0) continue
                area++
                left = min(left,x); right = max(right,x+1); top = min(top,y); bottom = max(bottom,y+1)
                // Only the edge against the flooded exterior is contour antialiasing.
                // Internal dots/texture have enclosed holes and must remain in the samples.
                val contourEdge = edge[i].toInt() != 0 && (outside[i-1].toInt() != 0 ||
                    outside[i+1].toInt() != 0 || outside[i-w].toInt() != 0 || outside[i+w].toInt() != 0)
                if (pageText[i].toInt() == 0 && !contourEdge && labels[i] == candidate) {
                    distances[distance(pixels[i], background)]++; samples++
                }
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
        val sourceBounds = BoundaryRoi(roi.left+left,roi.top+top,roi.left+right,roi.top+bottom)
        val metrics = BoundaryMetrics(area,eligible.minOf { coverages[it] },support,spread,compactness,sourceBounds)
        if (support < BoundaryPolicy.MIN_EDGE_SUPPORT) return rejected(BoundaryReason.UNSUPPORTED_BOUNDARY, metrics)
        if (spread > BoundaryPolicy.MAX_COLOR_SPREAD) return rejected(BoundaryReason.TEXTURE_OR_GRADIENT, metrics)
        val textArea = eligible.sumOf { members[it].full.size }
        if (area > textArea*BoundaryPolicy.MAX_INTERIOR_TO_TEXT_RATIO)
            return rejected(BoundaryReason.UNSUPPORTED_BOUNDARY,metrics)
        if (compactness < BoundaryPolicy.MIN_COMPACTNESS)
            return rejected(BoundaryReason.UNSUPPORTED_BOUNDARY,metrics)
        // A glyph can touch the contour in the source pixels. Separate only short gaps
        // inside actual DET quads with certified interior on both ends of the same scanline.
        // Keep both passes on the original mask: repaired pixels cannot grow another repair.
        val attached = ByteArray(n)
        val gapLimit = ceil(group.fontSize*BoundaryPolicy.ATTACHED_TEXT_GAP_FONT_FACTOR).toInt()
        /* 停用规则（保留备查）：逐段墙线同色/连续证据会保留贴边文字。用户接受真实 DET 内少量线损，
         * 不再以该证据阻断已认证气泡的局部字迹恢复。
        fun straightWall(start: Int, step: Int, begin: Int, end: Int): Boolean {
            val crossStep=if(step==1)w else 1
            val first=start+(begin-1)*step;val last=start+end*step
            val firstPosition=if(step==1)first/w else first%w
            val crossLength=if(step==1)h else w
            for(direction in listOf(-1,1)) {
                fun wall(at: Int): Int? {
                    var offset=direction
                    while(firstPosition+offset in 0 until crossLength && abs(offset)<=gapLimit) {
                        val i=at+offset*crossStep
                        if(inside[i].toInt()==0) {
                            // The first non-interior pixel can be contour AA. Locate actual
                            // original foreground, preserving it rather than fitting a line.
                            var strongest: Int?=null;var contrast=BoundaryPolicy.COLOR_DISTANCE
                            for(extra in 0..2) {
                                val d=offset+direction*extra
                                if(firstPosition+d !in 0 until crossLength)break
                                val value=distance(pixels[at+d*crossStep],background)
                                if(value>contrast) { contrast=value;strongest=d }
                            }
                            return strongest
                        }
                        offset+=direction
                    }
                    return null
                }
                val a=wall(first) ?: continue;val b=wall(last) ?: continue
                if(abs(a-b)>1)continue
                var continuous=true
                val wallColor=pixels[first+a*crossStep]
                for(k in begin-1..end) {
                    if(k%4096==0)check()
                    val expected=kotlin.math.round(a+(b-a)*(k-begin+1).toFloat()/(end-begin+1)).toInt()
                    val observed=(expected-1..expected+1).filter { d ->
                        val position=firstPosition+d;val i=start+k*step+d*crossStep
                        position in 1 until crossLength-1 && d*direction>0 &&
                            distance(pixels[i],background)>BoundaryPolicy.COLOR_DISTANCE &&
                            distance(pixels[i],wallColor)<=BoundaryPolicy.ATTACHED_CONTOUR_COLOR_DISTANCE &&
                            outside[i+direction*crossStep].toInt()!=0
                    }
                    if(observed.isEmpty()) {
                        continuous=false;break
                    }
                }
                // Real exterior white/gray gaps in a concave contour cannot become text.
                if(continuous && (begin until end).all { k ->
                    val p=pixels[start+k*step]
                    distance(p,background)>BoundaryPolicy.COLOR_DISTANCE &&
                        distance(p,wallColor)<=BoundaryPolicy.ATTACHED_CONTOUR_COLOR_DISTANCE
                })return true
            }
            return false
        }
        */
        fun scan(start: Int, step: Int, length: Int) {
            var at=0
            while(at<length) {
                if(inside[start+at*step].toInt()!=0) { at++;continue }
                val begin=at
                var supported=true
                while(at<length && inside[start+at*step].toInt()==0) {
                    if(at%4096==0)check()
                    if(pageText[start+at*step].toInt()==0)supported=false
                    at++
                }
                if(begin>0 && at<length && at-begin<=gapLimit && supported)
                    for(k in begin until at) {
                        val i=start+k*step
                        // Favor removing high-contrast remnants, accepting local line loss.
                        // Real DET ownership and the original short gap bound this repair.
                        if(distance(pixels[i],background)>BoundaryPolicy.COLOR_DISTANCE)attached[i]=1
                    }
            }
        }
        for(y in 0 until h) { check();scan(y*w,1,w) }
        for(x in 0 until w) { check();scan(x,w,h) }
        for(i in 0 until n) {
            if(i%4096==0)check()
            if(attached[i].toInt()!=0) { inside[i]=1;outside[i]=0;enclosedText[i]=1 }
        }
        val band = ByteArray(n)
        for (y in 0 until h) {
            check()
            for (x in 0 until w) if (outline[y * w + x].toInt() != 0) {
                for (yy in max(0, y - radius)..min(h - 1, y + radius))
                    for (xx in max(0, x - radius)..min(w - 1, x + radius)) band[yy * w + xx] = 1
            }
        }
        // A fixed-width geometric band can overlap a nearby isolated glyph. The exterior
        // flood has already separated that glyph from actual contour ink; protect the real
        // contour, not an empty margin that would preserve half of the original character.
        for (y in 0 until h) {
            check()
            for (x in 0 until w) if (enclosedText[y*w+x].toInt() != 0)
                for (yy in max(0,y-2)..min(h-1,y+2)) for (xx in max(0,x-2)..min(w-1,x+2)) {
                    val i=yy*w+xx
                    // One AA pixel plus one clean sampling pixel. Unrelated exterior stays
                    // protected; locally repaired DET foreground can include contour ink.
                    if (inside[i].toInt()!=0) band[i]=0
                }
        }
        val confidence = if (spread <= BoundaryPolicy.HIGH_COLOR_SPREAD && compactness >= BoundaryPolicy.HIGH_COMPACTNESS) BoundaryConfidence.HIGH else BoundaryConfidence.MEDIUM
        val candidateGroup = if (eligible.size == members.size) group else group.copy(
            members=eligible.map { group.members[it] },memberIndices=emptyList())
        val result = BoundaryResult(candidateGroup,roi,confidence,BoundaryReason.ACCEPTED,inside,band,metrics,
            enclosedText=enclosedText)
        return if (eligible.size == members.size) result else
            rejected(coverageReason,metrics.copy(textCoverage=coverage)).copy(candidates=listOf(compactCandidate(result,check)))
    }

    /** Parents retain the planned analysis ROI. Diagnostic children own only their local
     * region and band, so N candidates cannot retain N full-size copies of the same ROI. */
    private fun compactCandidate(result: BoundaryResult, check: () -> Unit): BoundaryResult {
        val roi = result.roi ?: return result
        val b = result.metrics.sourceBounds ?: return result
        val radius = ceil(result.group.fontSize*BoundaryPolicy.BOUNDARY_RADIUS_FONT_FACTOR).toInt()
            .coerceIn(BoundaryPolicy.MIN_BOUNDARY_RADIUS,BoundaryPolicy.MAX_BOUNDARY_RADIUS)
        val local = BoundaryRoi(max(roi.left,b.left-radius),max(roi.top,b.top-radius),
            min(roi.right,b.right+radius),min(roi.bottom,b.bottom+radius))
        if (local == roi) return result
        fun crop(mask: ByteArray) = ByteArray(local.area).also { out ->
            for (y in 0 until local.height) {
                check()
                mask.copyInto(out,y*local.width,
                    (local.top-roi.top+y)*roi.width+local.left-roi.left,
                    (local.top-roi.top+y)*roi.width+local.right-roi.left)
            }
        }
        return result.copy(roi=local,interior=crop(result.interior!!),boundary=crop(result.boundary!!),
            enclosedText=result.enclosedText?.let(::crop))
    }

    private data class MemberRaster(val full: IntArray, val core: IntArray, val support: IntArray,
                                    val bounds: BoundaryRoi)

    private fun bounds(quad: BoundaryQuad, roi: BoundaryRoi, pad: Int = 0): BoundaryRoi {
        val p = quad.points
        return BoundaryRoi(
            (floor(minOf(p[0],p[2],p[4],p[6])).toInt()-roi.left-pad).coerceIn(0,roi.width),
            (floor(minOf(p[1],p[3],p[5],p[7])).toInt()-roi.top-pad).coerceIn(0,roi.height),
            (ceil(maxOf(p[0],p[2],p[4],p[6])).toInt()-roi.left+pad).coerceIn(0,roi.width),
            (ceil(maxOf(p[1],p[3],p[5],p[7])).toInt()-roi.top+pad).coerceIn(0,roi.height))
    }

    private fun rasterQuad(quad: BoundaryQuad, roi: BoundaryRoi, check: () -> Unit, put: (Int) -> Unit) {
        if (quad.points.size != 8 || quad.points.any { !it.isFinite() }) return
        val b = bounds(quad,roi)
        for (y in b.top until b.bottom) {
            check()
            for (x in b.left until b.right)
                if (BoundaryGeometry.contains(quad,roi.left+x+.5f,roi.top+y+.5f)) put(y*roi.width+x)
        }
    }

    private fun rasterMember(quad: BoundaryQuad, roi: BoundaryRoi, ring: Int,
                             check: () -> Unit): MemberRaster {
        val b = bounds(quad,roi)
        val full = IntArray(b.area); val core = IntArray(b.area)
        var count = 0; var coreCount = 0
        // Recognition boxes include whitespace, not just glyphs. Use a scale-relative core
        // perpendicular to the original edges; never mutate the OCR/merge quad or the mask.
        val p = quad.points
        val lengths = FloatArray(4) { i ->
            val j = (i+1)%4
            kotlin.math.hypot(p[2*j]-p[2*i],p[2*j+1]-p[2*i+1])
        }
        val inset = (lengths.minOrNull() ?: 0f)*BoundaryPolicy.OCR_PADDING_SIDE_FACTOR
        rasterQuad(quad,roi,check) { i ->
            full[count++] = i
            val x = roi.left+i%roi.width+.5f; val y = roi.top+i/roi.width+.5f
            if ((0..3).all { k ->
                val j = (k+1)%4
                lengths[k] > 0 && abs((p[2*j]-p[2*k])*(y-p[2*k+1])-(p[2*j+1]-p[2*k+1])*(x-p[2*k]))/lengths[k] >= inset
            }) core[coreCount++] = i
        }
        val supportBounds = bounds(quad,roi,ring)
        val support = IntArray(supportBounds.area)
        var supportCount = 0
        for (y in supportBounds.top until supportBounds.bottom) {
            check()
            for (x in supportBounds.left until supportBounds.right) support[supportCount++] = y*roi.width+x
        }
        return MemberRaster(full.copyOf(count),core.copyOf(coreCount),support,b)
    }

    private fun supportedHoles(inside: ByteArray, outside: ByteArray, pageText: ByteArray,
                               members: List<MemberRaster>, roi: BoundaryRoi, font: Float,
                               queue: IntArray, check: () -> Unit): Boolean {
        val w = roi.width; val h = roi.height
        val seen = ByteArray(inside.size)
        val vicinity = font*BoundaryPolicy.MISSED_TEXT_REACH_FONT_FACTOR
        val l = members.minOf { it.bounds.left }-vicinity; val r = members.maxOf { it.bounds.right }+vicinity
        val t = members.minOf { it.bounds.top }-vicinity; val b = members.maxOf { it.bounds.bottom }+vicinity
        var unsupported = 0; var area = 0; var holes = 0; var supportedHoles = 0; var invalidHole = false
        val dots = mutableMapOf<Triple<Int,Int,Int>,MutableList<Pair<Int,Int>>>()
        for (seed in inside.indices) {
            if (seed%4096 == 0) check()
            if (outside[seed].toInt() == 0) area++
            if (inside[seed].toInt() != 0 || outside[seed].toInt() != 0 || seen[seed].toInt() != 0) continue
            var head = 0; var tail = 0; var supported = 0
            var left = w; var top = h; var right = 0; var bottom = 0
            fun visit(i: Int) {
                if (inside[i].toInt() == 0 && outside[i].toInt() == 0 && seen[i].toInt() == 0) {
                    seen[i] = 1; queue[tail++] = i
                }
            }
            visit(seed)
            while (head < tail) {
                if (head%4096 == 0) check()
                val i = queue[head++]; val x = i%w; val y = i/w
                left = min(left,x); right = max(right,x+1); top = min(top,y); bottom = max(bottom,y+1)
                if (pageText[i].toInt() != 0) supported++
                if (x>0) visit(i-1)
                if (x+1<w) visit(i+1)
                if (y>0) visit(i-w)
                if (y+1<h) visit(i+w)
            }
            holes += tail; supportedHoles += supported
            val width = right-left; val height = bottom-top
            if (tail >= BoundaryPolicy.MIN_DOT_AREA && width <= BoundaryPolicy.MAX_DOT_SIDE &&
                height <= BoundaryPolicy.MAX_DOT_SIDE && tail >= width*height*BoundaryPolicy.MIN_DOT_DENSITY)
                dots.getOrPut(Triple(width,height,tail)) { mutableListOf() }.add(left to top)
            if (supported.toFloat()/tail >= BoundaryPolicy.MIN_HOLE_TEXT_SUPPORT) continue
            // Sparse, glyph-sized missed characters near recognized text are compatible with
            // a uniform interior. Large illustrations and repeated texture remain hard rejects.
            if (right-left > font*BoundaryPolicy.MAX_MISSED_GLYPH_SIDE_FONT_FACTOR ||
                bottom-top > font*BoundaryPolicy.MAX_MISSED_GLYPH_SIDE_FONT_FACTOR ||
                tail > font*font*BoundaryPolicy.MAX_MISSED_GLYPH_AREA_FONT_FACTOR ||
                left<l || right>r || top<t || bottom>b) invalidHole = true
            unsupported += tail-supported
        }
        check()
        if (dots.values.any { points ->
            points.size >= BoundaryPolicy.MIN_REPEATED_DOTS &&
                points.map { it.first }.distinct().size >= BoundaryPolicy.MIN_DOT_GRID_SIDE &&
                points.map { it.second }.distinct().size >= BoundaryPolicy.MIN_DOT_GRID_SIDE
        }) return false
        return holes == 0 || supportedHoles.toFloat()/holes >= BoundaryPolicy.MIN_HOLE_TEXT_SUPPORT ||
            (!invalidHole && unsupported <= area*BoundaryPolicy.MAX_UNSUPPORTED_HOLE_AREA_RATIO)
    }

    private fun bin(p: Int) = ((p ushr 12) and 0xf00) or ((p ushr 8) and 0xf0) or ((p ushr 4) and 15)
    private fun distance(a: Int, b: Int): Int = maxOf(abs(((a ushr 16) and 255) - ((b ushr 16) and 255)),
        abs(((a ushr 8) and 255) - ((b ushr 8) and 255)), abs((a and 255) - (b and 255)))
}
