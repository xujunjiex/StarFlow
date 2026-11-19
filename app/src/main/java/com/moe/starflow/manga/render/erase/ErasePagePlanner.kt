package com.moe.starflow.manga.render.erase

import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.SourceTextMember
import com.moe.starflow.manga.types.TranslatedBubble
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Source-pixel policy values. Safety evidence is independent of the selected fill mode. */
internal object ErasePolicy {
    const val BACKGROUND_P95 = 8
    const val BACKGROUND_MAX = 18
    const val BUBBLE_CLUSTER_RADIUS = 32
    const val MIN_BUBBLE_INLIER_RATIO = .55f
    const val MAX_BUBBLE_INLIER_P95 = 26
    /* 停用规则（保留备查）：粗体墨迹占比与低对比度碎点不再作为整组否决。
    const val MAX_INK_OCCUPANCY = .65f
    const val PRESERVED_AA_COMPONENT_PIXELS = 2
    */
    const val MIN_INK_CONTRAST = 32
    const val MAX_ADAPTIVE_BG_TOLERANCE = MIN_INK_CONTRAST - 4
    // 停用：不再要求整泡连通块有 95% 位于本组 OCR 四边形。
    // const val MIN_GLYPH_SUPPORT = .95f
    const val HIGH_INK_RATIO = .8f
}

/** A refusal is terminal for this group; callers may never substitute diagnostic children. */
internal enum class EraseRefusal {
    ACCEPTED, MISSING_GEOMETRY, INVALID_GEOMETRY, FRAME_MISMATCH, UNTRANSLATED,
    BOUNDARY_REJECTED, INCOMPLETE_ROSTER, BACKGROUND_UNPROVEN, TEXTURE_OR_GRADIENT,
    NO_GLYPH, UNSUPPORTED_INK, PROTECTION_CROSSING,
    // LOW_CONFIDENCE, // 置信组合的额外否决已停用。
    NO_BACKGROUND,
    ROI_TOO_LARGE, PAGE_BUDGET_EXCEEDED
}

internal data class ErasePlanEntry(
    val regionIndex: Int,
    val frameId: String?,
    val groupId: Int?,
    val roi: BoundaryRoi?,
    val reason: EraseRefusal,
    val boundaryReason: BoundaryReason? = null,
    val boundaryConfidence: BoundaryConfidence = BoundaryConfidence.LOW,
    val glyphConfidence: BoundaryConfidence = BoundaryConfidence.LOW,
    val interior: ByteArray? = null,
    val protection: ByteArray? = null,
    val textMask: ByteArray? = null,
    val safeBackground: ByteArray? = null,
    val sourcePixels: IntArray? = null,
    val backgroundColor: Int = 0,
    val metrics: BoundaryMetrics = BoundaryMetrics(),
    val layoutCandidates: List<BoundaryRoi> = emptyList(),
    val unframed: Boolean = false,
    val detail: String? = null,
    val precomputedFill: IntArray? = null
) { val accepted get() = reason == EraseRefusal.ACCEPTED }

/** Owned by one render invocation. Arrays are source-resolution ROI pixels, never target pixels. */
internal data class ErasePagePlan(val sourceWidth: Int, val sourceHeight: Int,
    val entries: List<ErasePlanEntry>, val boundaryPage: BoundaryPage)

/** Pure analysis/fill. The caller owns source reads, cancellation, target mapping and atomic commit. */
internal object ErasePagePlanner {
    const val POLICY_VERSION = "erase-v11-enclosed-text"
    fun plan(width: Int, height: Int, regions: List<TranslatedBubble>, read: (BoundaryRoi) -> IntArray,
             check: () -> Unit = {}, allowUnframed: Boolean = false): ErasePagePlan {
        val groups = regions.mapIndexedNotNull { i, r -> boundaryGroup(i,r.originalGeometry) }
        val members = regions.mapNotNull { it.originalGeometry?.source }.distinctBy { it.frameId }
            .flatMap { it.members }.map { BoundaryQuad(it.points.toFloatArray()) }
        // Exactly the original ordered boundary pass and its existing page/ROI budgets.
        val frames=regions.mapNotNull { it.originalGeometry?.source?.frameId }.distinct()
        val completed=mutableMapOf<Int,ErasePlanEntry>()
        val page = BubbleBoundaryAnalyzer.analyzePage(width,height,groups,read,check,members) { result,pixels ->
            val index=result.group.id
            completed[index]=entry(index,regions[index],result,width,height,frames,regions,{ pixels },check,allowUnframed)
        }
        val entries=regions.mapIndexed { index,region -> completed[index] ?:
            entry(index,region,page.results.firstOrNull { it.group.id==index },width,height,frames,regions,read,check,allowUnframed) }
        return ErasePagePlan(width,height,entries,page)
    }

    fun planFromBoundary(width: Int, height: Int, regions: List<TranslatedBubble>, page: BoundaryPage,
                         read: (BoundaryRoi) -> IntArray, check: () -> Unit = {}, allowUnframed: Boolean = false): ErasePagePlan {
        val frames=regions.mapNotNull { it.originalGeometry?.source?.frameId }.distinct()
        val entries=regions.mapIndexed { index, region ->
            check()
            val result=page.results.firstOrNull { it.group.id == index }
            entry(index,region,result,width,height,frames,regions,read,check,allowUnframed)
        }
        return ErasePagePlan(width,height,entries,page)
    }

    private fun entry(index:Int,region:TranslatedBubble,result:BoundaryResult?,width:Int,height:Int,
                      frames:List<String>,regions:List<TranslatedBubble>,read:(BoundaryRoi)->IntArray,
                      check:()->Unit,allowUnframed:Boolean):ErasePlanEntry {
        check()
        val geometry=region.originalGeometry
        val base=ErasePlanEntry(index,geometry?.source?.frameId,geometry?.groupId,result?.roi,
            EraseRefusal.MISSING_GEOMETRY,boundaryReason=result?.reason,metrics=result?.metrics ?: BoundaryMetrics())
        return when {
            geometry==null -> base
            !geometry.isReliable || geometry.source.members.any { it.points.size!=8 || it.points.any { p -> !p.isFinite() } } ||
                geometry.source.members.map { it.id }.distinct().size!=geometry.source.members.size -> base.copy(reason=EraseRefusal.INVALID_GEOMETRY)
            frames.size!=1 || geometry.source.width!=width || geometry.source.height!=height -> base.copy(reason=EraseRefusal.FRAME_MISMATCH)
            region.translatedText.isBlank() -> base.copy(reason=EraseRefusal.UNTRANSLATED)
            result==null || result.roi==null -> base.copy(reason=EraseRefusal.BOUNDARY_REJECTED)
            result.reason==BoundaryReason.ROI_TOO_LARGE -> base.copy(reason=EraseRefusal.ROI_TOO_LARGE)
            result.reason==BoundaryReason.PAGE_BUDGET_EXCEEDED -> base.copy(reason=EraseRefusal.PAGE_BUDGET_EXCEEDED)
            result.group.members.map { it.points.toList() }.groupingBy { it }.eachCount()!=
                geometry.members.map { it.points }.groupingBy { it }.eachCount() -> base.copy(reason=EraseRefusal.INVALID_GEOMETRY)
            else -> build(base,result,geometry,regions,read,check,allowUnframed)
        }
    }

    private fun boundaryGroup(index: Int, geometry: OriginalTextGeometry?): BoundaryGroup? {
        if (geometry==null || !geometry.isReliable) return null
        return BoundaryGroup(index,geometry.members.map { BoundaryQuad(it.points.toFloatArray()) },
            geometry.members.minOf { it.fontSize },geometry.members.first().direction.name,geometry.memberIds)
    }

    private fun build(base: ErasePlanEntry, result: BoundaryResult, geometry: OriginalTextGeometry,
                      regions: List<TranslatedBubble>, read: (BoundaryRoi)->IntArray,
                      check: ()->Unit, allowUnframed: Boolean): ErasePlanEntry {
        val roi=result.roi!!; val w=roi.width; val h=roi.height
        // Only an otherwise valid, unpartitioned open background may attempt independent M3 proof.
        val unframed=allowUnframed && result.confidence==BoundaryConfidence.LOW && result.reason==BoundaryReason.LEAKED_TO_ROI && result.candidates.isEmpty()
        if (!unframed && (result.confidence==BoundaryConfidence.LOW || result.reason!=BoundaryReason.ACCEPTED))
            return base.copy(reason=EraseRefusal.BOUNDARY_REJECTED)
        val pixels=read(roi); require(pixels.size==roi.area)
        val own=ByteArray(roi.area)
        geometry.members.forEach { raster(it,roi,check) { i -> own[i]=1 } }
        val allText=ByteArray(roi.area)
        geometry.source.members.forEach { raster(it,roi,check) { i -> allText[i]=1 } }
        /* 停用规则（保留备查）：不再扫描其他 OCR 框来否决本段，原始四边形本身界定文字权限。
        val otherText=ByteArray(roi.area)
        geometry.source.members.filter { it.id !in geometry.memberIds }.forEach { raster(it,roi,check) { i -> otherText[i]=1 } }
        */
        var interior=result.interior
        var protection=result.boundary
        if (unframed) {
            val proven=unframedInterior(pixels,roi,geometry.members,allText,check)
                ?: return base.copy(reason=EraseRefusal.BACKGROUND_UNPROVEN)
            interior=proven; protection=ByteArray(roi.area) { if(proven[it].toInt()==0) 1 else 0 }
        }
        if(interior==null || protection==null || interior.size!=roi.area || protection.size!=roi.area)
            return base.copy(reason=EraseRefusal.BOUNDARY_REJECTED)
        /* 停用规则（保留备查）：完整 OCR 已结束；未译/过滤成员不撤销其他已识别四边形的权限。
        val represented=regions.filter { it.translatedText.isNotBlank() && it.originalGeometry?.source?.frameId==geometry.source.frameId }
            .flatMap { it.originalGeometry!!.memberIds }.toSet()
        */
        // Only evidence overlapping this paragraph's original quads can veto its pixels.
        // Other paragraphs sharing a physical interior retain their own erasure decision.
        for (member in geometry.source.members) {
            check()
            if(!member.isReliable) {
                // Malformed but finite source bounds may only veto nearby work, never authorize it.
                val p=member.points
                val l=max(roi.left,floor(p.filterIndexed { i,_ -> i%2==0 }.min()).toInt())
                val r=min(roi.right,ceil(p.filterIndexed { i,_ -> i%2==0 }.max()).toInt()+1)
                val t=max(roi.top,floor(p.filterIndexed { i,_ -> i%2==1 }.min()).toInt())
                val b=min(roi.bottom,ceil(p.filterIndexed { i,_ -> i%2==1 }.max()).toInt()+1)
                for(y in t until b) { check();for(x in l until r)
                    if(own[(y-roi.top)*w+x-roi.left].toInt()!=0)return base.copy(reason=EraseRefusal.INVALID_GEOMETRY) }
                continue
            }
        }
        val samples=IntArray(roi.area); var sampleCount=0
        for(i in pixels.indices) {
            if(i%4096==0) check()
            if(interior[i].toInt()!=0 && protection[i].toInt()==0 && allText[i].toInt()==0) samples[sampleCount++]=pixels[i]
        }
        // Reuse the accepted interior to estimate fill color, excluding all OCR foreground.
        val bgEstimate = if (unframed) {
            uniform(samples, sampleCount)?.let { it to ErasePolicy.BACKGROUND_P95 }
        } else {
            bubbleBackground(samples, sampleCount)
        } ?: return base.copy(reason = EraseRefusal.TEXTURE_OR_GRADIENT)
        val (bg, bgTolerance) = bgEstimate
        /* 停用规则（保留备查）：未译框及其中心/墨迹不再对其他已识别四边形触发整段否决。
        // A DET quad includes whitespace. An outside, filtered member's empty corner is not
        // missing text in this bubble. Every actual ink pixel under that corner still vetoes;
        // the contour itself remains protected and can never become a fill permission.
        for(member in geometry.source.members.filter { it.isReliable && it.id !in represented }) {
            check()
            val p=member.points
            val cx=floor((p[0]+p[2]+p[4]+p[6])/4f).toInt();val cy=floor((p[1]+p[3]+p[5]+p[7])/4f).toInt()
            if(cx in roi.left until roi.right && cy in roi.top until roi.bottom && interior[(cy-roi.top)*w+cx-roi.left].toInt()!=0)
                return base.copy(reason=EraseRefusal.INCOMPLETE_ROSTER,detail="untranslated core member=${member.id}")
            var ink=false
            raster(member,roi,check) { i ->
                if(interior[i].toInt()!=0 && protection[i].toInt()==0 &&
                    distance(pixels[i],bg)>ErasePolicy.BACKGROUND_P95) ink=true
            }
            if(ink)return base.copy(reason=EraseRefusal.INCOMPLETE_ROSTER,detail="untranslated ink member=${member.id}")
        }
        */
        val raw=ByteArray(roi.area)
        val enclosed=result.enclosedText?.takeIf { !unframed && it.size==roi.area }
        for(i in pixels.indices) {
            if(i%4096==0) check()
            // 停用规则（保留备查）：仅本组保留的 REC 四边形授权会留下已认证同泡中的漏检/过滤文字。
            // if(own[i].toInt()!=0 && interior[i].toInt()!=0 && protection[i].toInt()==0 && distance(pixels[i],bg)>ErasePolicy.BACKGROUND_P95) raw[i]=1
            if((own[i].toInt()!=0 || enclosed?.get(i)?.toInt()==1) && interior[i].toInt()!=0 &&
                protection[i].toInt()==0 && distance(pixels[i],bg)>bgTolerance) raw[i]=1
        }
        /* 停用规则（保留备查）：整泡连通块 95% 归属、粗体占比和连接保护带不再重复否决；当前直接由三个像素 Mask 限制写入。
        // Reject a drawing/unknown stroke rather than hiding it in a large OCR rectangle.
        val seen=ByteArray(roi.area); val queue=IntArray(roi.area)
        var glyphPixels=0; var outsideOwn=0
        for(seed in raw.indices) {
            if(seed%4096==0) check()
            if(raw[seed].toInt()==0 || seen[seed].toInt()!=0) continue
            var head=0; var tail=0; var supported=0
            fun push(i:Int) { if(raw[i].toInt()!=0 && seen[i].toInt()==0) { seen[i]=1; queue[tail++]=i } }
            push(seed)
            while(head<tail) {
                if(head%4096==0) check()
                val i=queue[head++]; val x=i%w; val y=i/w
                if(own[i].toInt()!=0) supported++
                // Trace actual ink into protection, rather than treating OCR whitespace over
                // an isolated outline as text. Neither the outline nor its padding is erased.
                fun crossing(j:Int)=(interior[j].toInt()==0 || protection[j].toInt()!=0) && distance(pixels[j],bg)>ErasePolicy.BACKGROUND_P95
                if((x>0 && crossing(i-1)) || (x+1<w && crossing(i+1)) ||
                    (y>0 && crossing(i-w)) || (y+1<h && crossing(i+w)))
                    return base.copy(reason=EraseRefusal.PROTECTION_CROSSING)
                if(x>0) push(i-1); if(x+1<w) push(i+1); if(y>0) push(i-w); if(y+1<h) push(i+w)
            }
            val siblingSupport=(0 until tail).count { otherText[queue[it]].toInt()!=0 }
            val harmlessAA=supported==0 && tail<=ErasePolicy.PRESERVED_AA_COMPONENT_PIXELS && (0 until tail).all { distance(pixels[queue[it]],bg)<ErasePolicy.MIN_INK_CONTRAST }
            if((supported.toFloat()/tail<ErasePolicy.MIN_GLYPH_SUPPORT && siblingSupport.toFloat()/tail>=ErasePolicy.MIN_GLYPH_SUPPORT) || harmlessAA) {
                for(j in 0 until tail) raw[queue[j]]=0
                continue
            }
            if(supported==0 || supported.toFloat()/tail<ErasePolicy.MIN_GLYPH_SUPPORT) return base.copy(reason=EraseRefusal.UNSUPPORTED_INK,
                detail="ink=$tail own=$supported roster=${(0 until tail).count { allText[queue[it]].toInt()!=0 }}")
            glyphPixels+=tail; outsideOwn+=tail-supported
        }
        if(glyphPixels==0) return base.copy(reason=EraseRefusal.NO_GLYPH)
        if(glyphPixels>own.count { it.toInt()!=0 }*ErasePolicy.MAX_INK_OCCUPANCY) return base.copy(reason=EraseRefusal.UNSUPPORTED_INK,detail="ink occupancy too high")
        */
        val glyphPixels=raw.count { it.toInt()!=0 }
        if(glyphPixels==0)return base.copy(reason=EraseRefusal.NO_GLYPH)
        val textMask=raw.copyOf()
        /* 停用规则（保留备查）：一像素边缘扩展直接限制在原始四边形、内部与非保护带交集，不再因边缘相邻字迹整段否决。
        // One source pixel includes low contrast AA; never clip a crossing mask to protection.
        for(y in 0 until h) {
            check()
            for(x in 0 until w) if(raw[y*w+x].toInt()!=0) {
                for(yy in max(0,y-1)..min(h-1,y+1)) for(xx in max(0,x-1)..min(w-1,x+1)) {
                    val i=yy*w+xx
                    if(interior[i].toInt()==0 || protection[i].toInt()!=0) {
                        if(distance(pixels[i],bg)>ErasePolicy.BACKGROUND_P95)return base.copy(reason=EraseRefusal.PROTECTION_CROSSING)
                        continue // Already proven background needs no AA replacement.
                    }
                    textMask[i]=1
                }
            }
        }
        */
        // The boundary pass has already certified enclosed glyph holes, independently of
        // REC retention. Include their AA fringe; interior/protection still bound every write.
        for(y in 0 until h) {
            check()
            for(x in 0 until w) if(raw[y*w+x].toInt()!=0)
                for(yy in max(0,y-1)..min(h-1,y+1)) for(xx in max(0,x-1)..min(w-1,x+1)) {
                    val i=yy*w+xx
                    // if(own[i].toInt()!=0 && interior[i].toInt()!=0 && protection[i].toInt()==0)textMask[i]=1
                    if(interior[i].toInt()!=0 && protection[i].toInt()==0 &&
                        (own[i].toInt()!=0 || enclosed?.get(y*w+x)?.toInt()==1))textMask[i]=1
                }
        }
        val safe=ByteArray(roi.area) { if(interior[it].toInt()!=0 && protection[it].toInt()==0 && textMask[it].toInt()==0 && distance(pixels[it],bg)<=bgTolerance) 1 else 0 }
        var strongInk=0; var maximumContrast=0
        for(i in raw.indices) if(raw[i].toInt()!=0) {
            val contrast=distance(pixels[i],bg); maximumContrast=max(maximumContrast,contrast)
            if(contrast>=ErasePolicy.MIN_INK_CONTRAST) strongInk++
        }
        if(maximumContrast<ErasePolicy.MIN_INK_CONTRAST) return base.copy(reason=EraseRefusal.NO_GLYPH)
        val boundaryConfidence=if(unframed) BoundaryConfidence.HIGH else result.confidence
        val glyphConfidence=if(strongInk>=glyphPixels*ErasePolicy.HIGH_INK_RATIO) BoundaryConfidence.HIGH else BoundaryConfidence.MEDIUM
        /* 停用规则（保留备查）：边界已通过，等级组合和逐像素四向支撑不再重复否决。
        if(boundaryConfidence==BoundaryConfidence.MEDIUM && glyphConfidence==BoundaryConfidence.MEDIUM)
            return base.copy(reason=EraseRefusal.LOW_CONFIDENCE)
        if((boundaryConfidence==BoundaryConfidence.MEDIUM || glyphConfidence==BoundaryConfidence.MEDIUM) &&
            !oppositeSupport(textMask,safe,w,h,check)) return base.copy(reason=EraseRefusal.LOW_CONFIDENCE)
        */
        // Confidence grades describe already-checked evidence. They cannot override a
        // passed boundary and local ink proof with another global confidence veto.
        return base.copy(reason=EraseRefusal.ACCEPTED,boundaryConfidence=boundaryConfidence,glyphConfidence=glyphConfidence,
            interior=interior,protection=protection,textMask=textMask,safeBackground=safe,sourcePixels=pixels,
            backgroundColor=bg,metrics=if(unframed) BoundaryMetrics(interiorArea=interior.count { it.toInt()!=0 },textCoverage=1f,
                sourceBounds=maskBounds(roi,interior)) else base.metrics,
            layoutCandidates=if(unframed) emptyList() else certifiedRectangles(roi,interior,protection,check,
                geometry.members.map { m -> m.points.let { p -> (p[0]+p[2]+p[4]+p[6])/4f to (p[1]+p[3]+p[5]+p[7])/4f } },
                paragraphBounds(geometry,regions,roi,interior)),unframed=unframed)
    }

    /** A physical interior can contain several independent paragraphs. Allocate local search
     * space before retaining rectangles, so the largest cross-lobe strip cannot win every slot. */
    private fun paragraphBounds(own:OriginalTextGeometry,regions:List<TranslatedBubble>,roi:BoundaryRoi,inside:ByteArray):BoundaryRoi {
        fun bounds(members:List<SourceTextMember>):BoundaryRoi {
            val x=members.flatMap { m -> m.points.filterIndexed { i,_ -> i%2==0 } }
            val y=members.flatMap { m -> m.points.filterIndexed { i,_ -> i%2==1 } }
            return BoundaryRoi(floor(x.min()).toInt(),floor(y.min()).toInt(),ceil(x.max()).toInt(),ceil(y.max()).toInt())
        }
        val a=bounds(own.members)
        var l=roi.left;var t=roi.top;var r=roi.right;var b=roi.bottom
        for(region in regions) {
            val other=region.originalGeometry ?: continue
            if(!other.isReliable || other.source.frameId!=own.source.frameId || other.memberIds.any { it in own.memberIds })continue
            val c=bounds(other.members);val cx=(c.left+c.right)/2;val cy=(c.top+c.bottom)/2
            if(cx !in roi.left until roi.right || cy !in roi.top until roi.bottom || inside[(cy-roi.top)*roi.width+cx-roi.left].toInt()==0)continue
            when {
                c.right<=a.left -> l=max(l,(c.right+a.left)/2)
                a.right<=c.left -> r=min(r,(a.right+c.left)/2)
                c.bottom<=a.top -> t=max(t,(c.bottom+a.top)/2)
                a.bottom<=c.top -> b=min(b,(a.bottom+c.top)/2)
            }
        }
        return BoundaryRoi(l,t,r,b)
    }

    /** Four independent collars, all neutral, uniform and agreeing; no tolerated strong edge. */
    private fun unframedInterior(pixels:IntArray,roi:BoundaryRoi,members:List<SourceTextMember>,roster:ByteArray,check:()->Unit):ByteArray? {
        val l=floor(members.minOf { m -> m.points.filterIndexed { i,_ -> i%2==0 }.min() }).toInt()-roi.left
        val r=ceil(members.maxOf { m -> m.points.filterIndexed { i,_ -> i%2==0 }.max() }).toInt()-roi.left
        val t=floor(members.minOf { m -> m.points.filterIndexed { i,_ -> i%2==1 }.min() }).toInt()-roi.top
        val b=ceil(members.maxOf { m -> m.points.filterIndexed { i,_ -> i%2==1 }.max() }).toInt()-roi.top
        val pad=ceil(members.minOf { it.fontSize }*.25f).toInt().coerceAtLeast(3)
        if(l-pad<1 || t-pad<1 || r+pad>=roi.width-1 || b+pad>=roi.height-1) return null
        val collars=listOf(BoundaryRoi(l-pad,t-pad,r+pad,t),BoundaryRoi(l-pad,b,r+pad,b+pad),
            BoundaryRoi(l-pad,t,l,b),BoundaryRoi(r,t,r+pad,b))
        val colors=collars.map { band ->
            val samples=IntArray(band.area); var count=0
            for(y in band.top until band.bottom) { check(); for(x in band.left until band.right) {
                val i=y*roi.width+x; val p=pixels[i]
                if(distance(p,pixels[i-1])>=40 || distance(p,pixels[i+1])>=40 || distance(p,pixels[i-roi.width])>=40 || distance(p,pixels[i+roi.width])>=40) return null
                samples[count++]=p
            } }
            uniform(samples,count) ?: return null
        }
        if(colors.any { distance(it,colors[0])>8 }) return null
        // A distant broken outline is still a leaked bubble, not free lettering. Require
        // independent neutral support throughout this already-budgeted ROI outside exact DET quads.
        val outside=IntArray(pixels.size); var count=0
        for(i in pixels.indices) { if(i%4096==0) check(); if(roster[i].toInt()==0) outside[count++]=pixels[i] }
        val outsideColor=uniform(outside,count) ?: return null
        if(colors.any { distance(it,outsideColor)>8 }) return null
        // Independently certified local support, never the leaked flood-fill candidate.
        return ByteArray(roi.area).also { inside -> for(y in t-pad until b+pad) { check(); for(x in l-pad until r+pad) inside[y*roi.width+x]=1 } }
    }

    private fun maskBounds(roi:BoundaryRoi,mask:ByteArray):BoundaryRoi? {
        var l=roi.width; var r=0; var t=roi.height; var b=0
        for(i in mask.indices) if(mask[i].toInt()!=0) { val x=i%roi.width; val y=i/roi.width
            l=min(l,x); r=max(r,x+1); t=min(t,y); b=max(b,y+1) }
        return if(l<r && t<b) BoundaryRoi(roi.left+l,roi.top+t,roi.left+r,roi.top+b) else null
    }

    private fun uniform(samples:IntArray,size:Int):Int? {
        if(size<4) return null
        val channels=Array(3) { IntArray(256) }
        for(i in 0 until size) for(c in 0..2) channels[c][(samples[i] ushr (16-c*8)) and 255]++
        val med=IntArray(3) { c ->
            var count=0; var median=255
            for(v in 0..255) { count+=channels[c][v]; if(count>size/2) { median=v; break } }
            median
        }
        if(med.max()-med.min()>ErasePolicy.BACKGROUND_P95) return null
        val color=0xff000000.toInt() or (med[0] shl 16) or (med[1] shl 8) or med[2]
        val spread=IntArray(256)
        for(i in 0 until size) {
            val p=samples[i]; val r=(p ushr 16) and 255; val g=(p ushr 8) and 255; val b=p and 255
            if(maxOf(r,g,b)-minOf(r,g,b)>ErasePolicy.BACKGROUND_MAX || distance(p,color)>ErasePolicy.BACKGROUND_MAX) return null
            spread[distance(p,color)]++
        }
        var n=0
        for(d in spread.indices) { n+=spread[d]; if(n>=ceil(size*.95).toInt()) return color.takeIf { d<=ErasePolicy.BACKGROUND_P95 } }
        return null
    }

    private fun bubbleBackground(samples:IntArray,size:Int):Pair<Int,Int>? {
        if(size<BoundaryPolicy.MIN_BACKGROUND_SAMPLES) return null
        val coarseColor=channelMedianColor(samples,size)
        val inliers=IntArray(size); var inlierCount=0
        for(i in 0 until size) {
            if(distance(samples[i],coarseColor)<=ErasePolicy.BUBBLE_CLUSTER_RADIUS) {
                inliers[inlierCount++]=samples[i]
            }
        }
        if(inlierCount<BoundaryPolicy.MIN_BACKGROUND_SAMPLES ||
            inlierCount.toFloat()/size<ErasePolicy.MIN_BUBBLE_INLIER_RATIO) return null
        val bgColor=channelMedianColor(inliers,inlierCount)
        val spread=IntArray(256)
        for(i in 0 until inlierCount) spread[distance(inliers[i],bgColor)]++
        var seen=0; var p95=255
        val target=ceil(inlierCount*.95).toInt()
        for(d in spread.indices) {
            seen+=spread[d]
            if(seen>=target) { p95=d; break }
        }
        if(p95>ErasePolicy.MAX_BUBBLE_INLIER_P95) return null
        val tolerance=max(ErasePolicy.BACKGROUND_P95,min(p95+4,ErasePolicy.MAX_ADAPTIVE_BG_TOLERANCE))
        return bgColor to tolerance
    }

    private fun channelMedianColor(samples:IntArray,size:Int):Int {
        val bins=Array(3) { IntArray(256) }
        for(i in 0 until size)for(c in 0..2)bins[c][(samples[i] ushr (16-c*8)) and 255]++
        var color=0xff000000.toInt()
        for(c in 0..2) {
            var count=0
            for(v in 0..255) { count+=bins[c][v];if(count>size/2) { color=color or (v shl (16-c*8));break } }
        }
        return color
    }

    private fun raster(member:SourceTextMember,roi:BoundaryRoi,check:()->Unit,put:(Int)->Unit) {
        if(!member.isReliable) return
        val p=member.points
        val l=max(0,floor(p.filterIndexed { i,_ -> i%2==0 }.min()).toInt()-roi.left)
        val r=min(roi.width,ceil(p.filterIndexed { i,_ -> i%2==0 }.max()).toInt()-roi.left)
        val t=max(0,floor(p.filterIndexed { i,_ -> i%2==1 }.min()).toInt()-roi.top)
        val b=min(roi.height,ceil(p.filterIndexed { i,_ -> i%2==1 }.max()).toInt()-roi.top)
        val q=BoundaryQuad(p.toFloatArray())
        for(y in t until b) { check(); for(x in l until r) if(BoundaryGeometry.contains(q,roi.left+x+.5f,roi.top+y+.5f)) put(y*roi.width+x) }
    }

    /* 停用规则（保留备查）：逐像素四向背景检查会被同泡的其他字迹打断；填充仍只使用已证明背景。
    private fun oppositeSupport(mask:ByteArray,safe:ByteArray,w:Int,h:Int,check:()->Unit):Boolean {
        val left=ByteArray(mask.size); val right=ByteArray(mask.size); val up=ByteArray(mask.size); val down=ByteArray(mask.size)
        for(y in 0 until h) { check(); var yes=false; for(x in 0 until w) { val i=y*w+x; if(safe[i].toInt()!=0) yes=true else if(mask[i].toInt()==0) yes=false; left[i]=if(yes) 1 else 0 }; yes=false
            for(x in w-1 downTo 0) { val i=y*w+x; if(safe[i].toInt()!=0) yes=true else if(mask[i].toInt()==0) yes=false; right[i]=if(yes) 1 else 0 } }
        for(x in 0 until w) { check(); var yes=false; for(y in 0 until h) { val i=y*w+x; if(safe[i].toInt()!=0) yes=true else if(mask[i].toInt()==0) yes=false; up[i]=if(yes) 1 else 0 }; yes=false
            for(y in h-1 downTo 0) { val i=y*w+x; if(safe[i].toInt()!=0) yes=true else if(mask[i].toInt()==0) yes=false; down[i]=if(yes) 1 else 0 } }
        return mask.indices.all { mask[it].toInt()==0 || (left[it].toInt()!=0 && right[it].toInt()!=0 && up[it].toInt()!=0 && down[it].toInt()!=0) }
    }
    */
    /** Maximal histogram rectangles are certified pixel by pixel, with one extra pixel of padding. */
    fun certifiedRectangles(roi:BoundaryRoi,interior:ByteArray,protection:ByteArray,check:()->Unit={},
                            centers:List<Pair<Float,Float>> = emptyList(),layoutBounds:BoundaryRoi=roi):List<BoundaryRoi> {
        val w=roi.width; val h=roi.height
        if(interior.size!=roi.area || protection.size!=roi.area) return emptyList()
        val safe=ByteArray(roi.area)
        for(y in 1 until h-1) { check(); for(x in 1 until w-1) {
            var ok=true
            for(yy in y-1..y+1) for(xx in x-1..x+1) if(interior[yy*w+xx].toInt()==0 || protection[yy*w+xx].toInt()!=0) ok=false
            if(ok && roi.left+x in layoutBounds.left until layoutBounds.right &&
                roi.top+y in layoutBounds.top until layoutBounds.bottom) safe[y*w+x]=1
        } }
        val heights=IntArray(w); val stack=IntArray(w+1); val candidates=ArrayList<BoundaryRoi>()
        for(y in 0 until h) { check(); for(x in 0 until w) heights[x]=if(safe[y*w+x].toInt()!=0) heights[x]+1 else 0
            var top=0
            for(x in 0..w) { val height=if(x==w) 0 else heights[x]
                while(top>0 && heights[stack[top-1]]>height) {
                    val hh=heights[stack[--top]]; val l=if(top==0) 0 else stack[top-1]+1
                    if(hh>=4 && x-l>=4) {
                        val r=BoundaryRoi(roi.left+l,roi.top+y-hh+1,roi.left+x,roi.top+y+1)
                        // Filter before bounded retention: a large connected lobe must not
                        // consume every candidate slot belonging to its smaller neighbour.
                        if(centers.all { (cx,cy) -> cx>=r.left && cx<r.right && cy>=r.top && cy<r.bottom })candidates+=r
                    }
                }
                stack[top++]=x
            }
            // Bound candidate retention to O(width + a small constant), including tall narrow ROIs.
            if(candidates.size>32) { val best=rank(candidates).take(16); candidates.clear(); candidates.addAll(best) }
        }
        val ranked=rank(candidates)
        return ranked.filterIndexed { index,b -> ranked.take(index).none { a -> a.left<=b.left && a.top<=b.top && a.right>=b.right && a.bottom>=b.bottom } }.take(8)
    }
    private fun rank(rects:List<BoundaryRoi>)=rects.distinct().sortedWith(compareByDescending<BoundaryRoi> { it.longArea }.thenBy { it.top }.thenBy { it.left }.thenBy { it.bottom }.thenBy { it.right })

    /** Returns a staged ROI, or null. No source/target bitmap is mutated, including cancellation. */
    fun fill(entry:ErasePlanEntry,mode:Int,check:()->Unit={}):IntArray? {
        if(!entry.accepted || (mode!=EraserFactory.MODE_SOLID && mode!=EraserFactory.MODE_MASK)) return null
        val roi=entry.roi ?: return null; val colors=entry.sourcePixels ?: return null
        val text=entry.textMask ?: return null; val protection=entry.protection ?: return null
        val inside=entry.interior ?: return null; val known=entry.safeBackground ?: return null
        val n=roi.area; val w=roi.width; val h=roi.height
        if(listOf(colors.size,text.size,protection.size,inside.size,known.size).any { it!=n }) return null
        for(i in 0 until n) if(text[i].toInt()!=0 && (protection[i].toInt()!=0 || inside[i].toInt()==0)) return null
        val out=colors.copyOf()
        if(mode==EraserFactory.MODE_SOLID) { for(i in 0 until n) { if(i%4096==0) check(); if(text[i].toInt()!=0) out[i]=entry.backgroundColor }; return out }
        val filled=known.copyOf(); val queue=IntArray(n); var head=0; var tail=0
        for(i in 0 until n) if(known[i].toInt()!=0 && protection[i].toInt()==0 && inside[i].toInt()!=0) queue[tail++]=i
        fun visit(i:Int,color:Int) { if(filled[i].toInt()==0 && text[i].toInt()!=0 && protection[i].toInt()==0 && inside[i].toInt()!=0) { out[i]=color; filled[i]=1; queue[tail++]=i } }
        while(head<tail) { if(head%4096==0) check(); val i=queue[head++]; val x=i%w; val y=i/w
            if(x>0) visit(i-1,out[i]); if(x+1<w) visit(i+1,out[i]); if(y>0) visit(i-w,out[i]); if(y+1<h) visit(i+w,out[i]) }
        for(i in text.indices) {
            if(text[i].toInt()!=0 && filled[i].toInt()==0) {
                out[i]=entry.backgroundColor; filled[i]=1
            }
        }
        repeat(2) { val src=out.copyOf(); for(y in 0 until h) { check(); for(x in 0 until w) {
            val i=y*w+x; if(text[i].toInt()==0) continue
            var r=0; var g=0; var b=0; var count=0
            for(yy in max(0,y-1)..min(h-1,y+1)) for(xx in max(0,x-1)..min(w-1,x+1)) {
                val j=yy*w+xx
                if(protection[j].toInt()!=0 || inside[j].toInt()==0 || filled[j].toInt()==0 || (text[j].toInt()==0 && known[j].toInt()==0)) continue
                val p=src[j]; r+=(p ushr 16) and 255; g+=(p ushr 8) and 255; b+=p and 255; count++
            }
            if(count>0) out[i]=0xff000000.toInt() or ((r/count) shl 16) or ((g/count) shl 8) or (b/count)
        } } }
        return out
    }
    private fun distance(a:Int,b:Int)=maxOf(abs(((a ushr 16) and 255)-((b ushr 16) and 255)),abs(((a ushr 8) and 255)-((b ushr 8) and 255)),abs((a and 255)-(b and 255)))
}
