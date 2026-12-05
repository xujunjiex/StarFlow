package com.moe.starflow.manga.render.erase

import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.SourceTextMember
import com.moe.starflow.manga.types.TranslatedBubble
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
    val precomputedFill: IntArray? = null,
    val solidMask: ByteArray? = null,
    val precomputedCompactColors: IntArray? = null,
    val hasPrecomputedFill: Boolean = false
) { val accepted get() = reason == EraseRefusal.ACCEPTED }

/** Owned by one render invocation. Arrays are source-resolution ROI pixels, never target pixels. */
internal data class ErasePagePlan(val sourceWidth: Int, val sourceHeight: Int,
    val entries: List<ErasePlanEntry>, val boundaryPage: BoundaryPage)

internal data class EraseFillResult(val pixels: IntArray, val writeMask: ByteArray)

/** Pure analysis/fill. The caller owns source reads, cancellation, target mapping and atomic commit. */
internal object ErasePagePlanner {
    const val POLICY_VERSION = "erase-v14-no-cross-wall-leak"

    fun writeMask(entry: ErasePlanEntry, mode: Int): ByteArray? = when (mode) {
        EraserFactory.MODE_SOLID -> entry.solidMask ?: entry.textMask
        EraserFactory.MODE_MASK -> entry.textMask
        else -> null
    }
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
            region.failed || region.translatedText.isBlank() -> base.copy(reason=EraseRefusal.UNTRANSLATED)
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
        val sortedFontSizes = geometry.members.map { it.fontSize }.sorted()
        val fontSize = sortedFontSizes[sortedFontSizes.size / 2].coerceAtLeast(8f)
        val padPx=(fontSize*0.28f).roundToInt().coerceIn(6,18)
        val expandedOwn=dilateBox(own,w,h,padPx,check)
        val expandedAllText=dilateBox(allText,w,h,max(4,padPx/2),check)
        val samples=IntArray(roi.area); var sampleCount=0
        for(i in pixels.indices) {
            if(i%4096==0) check()
            if(interior[i].toInt()!=0 && protection[i].toInt()==0 && expandedAllText[i].toInt()==0) samples[sampleCount++]=pixels[i]
        }
        if(sampleCount<BoundaryPolicy.MIN_BACKGROUND_SAMPLES) {
            sampleCount=0
            for(i in pixels.indices) {
                if(i%4096==0) check()
                if(interior[i].toInt()!=0 && protection[i].toInt()==0 && allText[i].toInt()==0) samples[sampleCount++]=pixels[i]
            }
        }
        if(sampleCount<BoundaryPolicy.MIN_BACKGROUND_SAMPLES) {
            sampleCount=0
            for(i in pixels.indices) {
                if(i%4096==0) check()
                if(interior[i].toInt()!=0 && protection[i].toInt()==0) samples[sampleCount++]=pixels[i]
            }
        }
        // 第 4 级窄泡兜底：极细长小泡可能被 5×5 模型边界保护带挤光采样点，退回到泡内非最外 1px 像素采样
        if(sampleCount<BoundaryPolicy.MIN_BACKGROUND_SAMPLES && !unframed) {
            sampleCount=0
            for(y in 0 until h) {
                if(y%64==0) check()
                val row=y*w
                for(x in 0 until w) {
                    val i=row+x
                    if(interior[i].toInt()==0) continue
                    val onOuterRim = x==0 || x==w-1 || y==0 || y==h-1 ||
                        interior[i-1].toInt()==0 || interior[i+1].toInt()==0 ||
                        interior[i-w].toInt()==0 || interior[i+w].toInt()==0
                    if(!onOuterRim) samples[sampleCount++]=pixels[i]
                }
            }
            if(sampleCount<BoundaryPolicy.MIN_BACKGROUND_SAMPLES) {
                sampleCount=0
                for(i in pixels.indices) {
                    if(i%4096==0) check()
                    if(interior[i].toInt()!=0) samples[sampleCount++]=pixels[i]
                }
            }
        }
        val bgCluster=if(unframed) null else bubbleBackground(samples,sampleCount)
        val bgEstimate = if (unframed) {
            uniform(samples, sampleCount)?.let { it to ErasePolicy.BACKGROUND_P95 }
                ?: return base.copy(reason = EraseRefusal.TEXTURE_OR_GRADIENT, detail = "unframed_non_uniform")
        } else {
            if (sampleCount < BoundaryPolicy.MIN_BACKGROUND_SAMPLES) {
                return base.copy(reason = EraseRefusal.TEXTURE_OR_GRADIENT, detail = "insufficient_bg_samples=$sampleCount")
            }
            if (result.metrics.softRecalled && bgCluster == null) {
                return base.copy(reason = EraseRefusal.TEXTURE_OR_GRADIENT, detail = "soft_recall_non_uniform")
            }
            bgCluster ?: (channelMedianColor(samples, sampleCount) to ErasePolicy.MAX_ADAPTIVE_BG_TOLERANCE)
        }
        val (bg, bgTolerance) = bgEstimate
        val bgExpandTol = max(bgTolerance + 14, 38)

        // 实际写入保护带：
        // 1) 图片边沿（贴画幅裁切边）不当作气泡黑框；
        // 2) BubblePop 模型在长图/高分辨率下上采样会存在 2~6px 空间过冲（掩膜外沿越过 1~2px 细黑框落到外部底色上），
        //    因此在原图分辨率的 outerRimBand 内直接识别非文字高对比黑框墙，再从文字内区反向洪泛裁去过冲到黑框外侧的掩膜，
        //    使默认 expandPx=0 也能像素级齐平贴停在真实黑框内侧，不侵蚀气泡边框。
        val pageWidth = geometry.source.width
        val pageHeight = geometry.source.height
        val enclosed = result.enclosedText?.takeIf { !unframed && it.size == roi.area }
        var adaptiveRimRadius = 4
        val writeProtection = if (unframed) {
            protection
        } else {
            val borderAdj = ByteArray(roi.area)
            for (y in 0 until h) {
                if (y % 64 == 0) check()
                val row = y * w
                val pageY = roi.top + y
                for (x in 0 until w) {
                    val i = row + x
                    if (interior[i].toInt() == 0) continue
                    val pageX = roi.left + x
                    var adj = (x == 0 && pageX > 0) ||
                        (x == w - 1 && pageX + 1 < pageWidth) ||
                        (y == 0 && pageY > 0) ||
                        (y == h - 1 && pageY + 1 < pageHeight)
                    if (!adj) {
                        loop@ for (yy in max(0, y - 1)..min(h - 1, y + 1)) {
                            for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                                if (interior[yy * w + xx].toInt() == 0) {
                                    adj = true
                                    break@loop
                                }
                            }
                        }
                    }
                    if (adj) borderAdj[i] = 1
                }
            }
            val strongBorder = ByteArray(roi.area)
            for (y in 0 until h) {
                if (y % 64 == 0) check()
                val row = y * w
                for (x in 0 until w) {
                    val i = row + x
                    if (protection[i].toInt() == 0 || borderAdj[i].toInt() == 0 ||
                        distance(pixels[i], bg) < BoundaryPolicy.STRONG_EDGE
                    ) continue
                    // 纯色气泡下，若 own 内的掩膜边沿在 interior==0 一侧紧邻同色框内背景，
                    // 说明此处是掩膜在框内提前截断（切到字母笔画）而非真实外框，不作为 strongBorder 种子。
                    if (bgCluster != null && own[i].toInt() != 0) {
                        var adjSameBgOutside = false
                        loop@ for (yy in max(0, y - 1)..min(h - 1, y + 1)) {
                            for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                                val nb = yy * w + xx
                                if (interior[nb].toInt() == 0 && distance(pixels[nb], bg) <= bgExpandTol) {
                                    adjSameBgOutside = true
                                    break@loop
                                }
                            }
                        }
                        if (adjSameBgOutside) continue
                    }
                    strongBorder[i] = 1
                }
            }
            val wp = ByteArray(roi.area)
            val wpQueue = IntArray(roi.area)
            var wpHead = 0
            var wpTail = 0
            // 从真实外框种子（own == 0）出发沿连续强边保护带扩散；穿过过大 OCR 框的真实黑框仍因与外框连续而完整受保护，
            // 纯色气泡下 own 内部不与外部强边相连的孤立笔画（如掩膜内缩切字）予以释放，不向 own 内蔓延。
            for (i in pixels.indices) {
                if (i % 4096 == 0) check()
                if (strongBorder[i].toInt() != 0 && own[i].toInt() == 0) {
                    wp[i] = 1
                    wpQueue[wpTail++] = i
                }
            }
            while (wpHead < wpTail) {
                if (wpHead % 4096 == 0) check()
                val cur = wpQueue[wpHead++]
                val cx = cur % w
                val cy = cur / w
                for (yy in max(0, cy - 1)..min(h - 1, cy + 1)) {
                    for (xx in max(0, cx - 1)..min(w - 1, cx + 1)) {
                        val j = yy * w + xx
                        if (wp[j].toInt() != 0 || protection[j].toInt() == 0 ||
                            distance(pixels[j], bg) < BoundaryPolicy.STRONG_EDGE
                        ) continue
                        if (enclosed == null && bgCluster != null &&
                            own[j].toInt() != 0 && borderAdj[j].toInt() == 0
                        ) continue
                        wp[j] = 1
                        wpQueue[wpTail++] = j
                    }
                }
            }
            if (bgCluster == null) {
                for (i in pixels.indices) {
                    if (i % 4096 == 0) check()
                    if (strongBorder[i].toInt() != 0 && wp[i].toInt() == 0) {
                        wp[i] = 1
                    }
                }
            }

            // BubblePop 分支原图级外沿护边：在按气泡短边自适应收窄的 rimRadius 环带内提取 8 连通强暗边分量（排除文字区 allText）；
            // 仅保留具备连续轮廓尺度（面积/跨度）或达到贴边像素门槛的真实黑框线，避免矮窄方框被护边环吃空或误冻孤立笔尖。
            if (enclosed == null) {
                val origInterior = interior
                var intMinX = w
                var intMaxX = -1
                var intMinY = h
                var intMaxY = -1
                for (y in 0 until h) {
                    if (y % 64 == 0) check()
                    val row = y * w
                    for (x in 0 until w) {
                        if (origInterior[row + x].toInt() != 0) {
                            if (x < intMinX) intMinX = x
                            if (x > intMaxX) intMaxX = x
                            if (y < intMinY) intMinY = y
                            if (y > intMaxY) intMaxY = y
                        }
                    }
                }
                val interiorMinSide = if (intMaxX >= intMinX && intMaxY >= intMinY) {
                    min(intMaxX - intMinX + 1, intMaxY - intMinY + 1)
                } else 0
                val baseRimRadius = max(4, ceil(max(pageWidth, pageHeight) / 768f * 2.5f).toInt()).coerceIn(4, 9)
                val rimRadius = min(baseRimRadius, max(2, interiorMinSide / 6))
                adaptiveRimRadius = rimRadius
                val coreInside = erodeInteriorRespectingPageEdge(origInterior, roi, pageWidth, pageHeight, rimRadius, check)
                val insideOuter2 = erodeInteriorRespectingPageEdge(origInterior, roi, pageWidth, pageHeight, min(2, rimRadius - 1).coerceAtLeast(1), check)
                val rimCand = ByteArray(roi.area)
                for (i in pixels.indices) {
                    if (i % 4096 == 0) check()
                    if (origInterior[i].toInt() != 0 && coreInside[i].toInt() == 0 && allText[i].toInt() == 0 &&
                        distance(pixels[i], bg) >= BoundaryPolicy.STRONG_EDGE
                    ) {
                        rimCand[i] = 1
                    }
                }
                val rimWall = ByteArray(roi.area)
                val rimCompId = IntArray(roi.area)
                val rimVisited = ByteArray(roi.area)
                val rimQueue = IntArray(roi.area)
                val minWallPixels = max(12, rimRadius * 3)
                val minWallSpan = max(8, rimRadius * 2)
                val minOuterTouchPixels = max(6, rimRadius * 2)
                var hasRimWall = false
                var nextRimComp = 0
                for (seed in pixels.indices) {
                    if (seed % 4096 == 0) check()
                    if (rimCand[seed].toInt() == 0 || rimVisited[seed].toInt() != 0) continue
                    var head = 0
                    var tail = 0
                    rimVisited[seed] = 1
                    rimQueue[tail++] = seed
                    var touchesOuter = false
                    var minX = seed % w
                    var maxX = minX
                    var minY = seed / w
                    var maxY = minY
                    while (head < tail) {
                        if (head % 4096 == 0) check()
                        val cur = rimQueue[head++]
                        if (insideOuter2[cur].toInt() == 0) touchesOuter = true
                        val cx = cur % w
                        val cy = cur / w
                        if (cx < minX) minX = cx
                        if (cx > maxX) maxX = cx
                        if (cy < minY) minY = cy
                        if (cy > maxY) maxY = cy
                        for (yy in max(0, cy - 1)..min(h - 1, cy + 1)) {
                            for (xx in max(0, cx - 1)..min(w - 1, cx + 1)) {
                                val j = yy * w + xx
                                if (rimCand[j].toInt() != 0 && rimVisited[j].toInt() == 0) {
                                    rimVisited[j] = 1
                                    rimQueue[tail++] = j
                                }
                            }
                        }
                    }
                    val span = max(maxX - minX + 1, maxY - minY + 1)
                    if (tail >= minWallPixels || span >= minWallSpan || (touchesOuter && tail >= minOuterTouchPixels)) {
                        nextRimComp++
                        for (k in 0 until tail) {
                            val idx = rimQueue[k]
                            rimWall[idx] = 1
                            rimCompId[idx] = nextRimComp
                            wp[idx] = 1
                        }
                        hasRimWall = true
                    }
                }
                // 堵住「掩膜过冲 + 过大 OCR 框横跨黑框」组合泄漏口：
                // 当过大 own 将一条连续黑框切成 >= 2 段独立 rimWall 分量时，桥接连接两段以上不同 rimWall 分量的外沿强暗像素；
                // 单侧紧贴同一条黑框墙的字母只会接触 1 个 rimWall 分量，因此绝不会误冻贴框字母。
                if (nextRimComp >= 2) {
                    val bridgeVisited = ByteArray(roi.area)
                    for (seed in pixels.indices) {
                        if (seed % 4096 == 0) check()
                        if (bridgeVisited[seed].toInt() != 0 || own[seed].toInt() == 0 ||
                            origInterior[seed].toInt() == 0 || coreInside[seed].toInt() != 0 ||
                            rimWall[seed].toInt() != 0 || distance(pixels[seed], bg) < BoundaryPolicy.STRONG_EDGE
                        ) continue
                        var bHead = 0
                        var bTail = 0
                        var firstComp = 0
                        var distinctComps = 0
                        bridgeVisited[seed] = 1
                        rimQueue[bTail++] = seed
                        while (bHead < bTail) {
                            if (bHead % 4096 == 0) check()
                            val cur = rimQueue[bHead++]
                            val cx = cur % w
                            val cy = cur / w
                            for (yy in max(0, cy - 1)..min(h - 1, cy + 1)) {
                                for (xx in max(0, cx - 1)..min(w - 1, cx + 1)) {
                                    val j = yy * w + xx
                                    val cid = rimCompId[j]
                                    if (cid != 0) {
                                        if (firstComp == 0) {
                                            firstComp = cid
                                            distinctComps = 1
                                        } else if (cid != firstComp) {
                                            distinctComps = 2
                                        }
                                    } else if (bridgeVisited[j].toInt() == 0 && own[j].toInt() != 0 &&
                                        origInterior[j].toInt() != 0 && coreInside[j].toInt() == 0 &&
                                        distance(pixels[j], bg) >= BoundaryPolicy.STRONG_EDGE
                                    ) {
                                        bridgeVisited[j] = 1
                                        rimQueue[bTail++] = j
                                    }
                                }
                            }
                        }
                        if (distinctComps >= 2) {
                            for (k in 0 until bTail) {
                                val idx = rimQueue[k]
                                rimWall[idx] = 1
                                wp[idx] = 1
                            }
                        }
                    }
                }
                if (hasRimWall) {
                    // 连带保护黑框线紧邻的 1px 抗锯齿灰边（同样排除 own 内文字），防 4 邻域斜向渗漏与细框变细
                    val aaHaloTol = max(bgTolerance + 8, 28)
                    val rimWallExpanded = rimWall.copyOf()
                    for (y in 0 until h) {
                        if (y % 64 == 0) check()
                        val row = y * w
                        for (x in 0 until w) {
                            val i = row + x
                            if (rimWall[i].toInt() == 0) continue
                            for (yy in max(0, y - 1)..min(h - 1, y + 1)) {
                                for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                                    val j = yy * w + xx
                                    if (rimWallExpanded[j].toInt() == 0 && origInterior[j].toInt() != 0 &&
                                        own[j].toInt() == 0 && distance(pixels[j], bg) >= aaHaloTol
                                    ) {
                                        rimWallExpanded[j] = 1
                                        wp[j] = 1
                                    }
                                }
                            }
                        }
                    }
                    // 从文字内区反向洪泛裁剪 interior：自动截断过冲到黑框外侧的虚假掩膜像素
                    val trimmed = ByteArray(roi.area)
                    val trimQueue = IntArray(roi.area)
                    var tHead = 0
                    var tTail = 0
                    var ownInOrig = 0
                    for (i in pixels.indices) {
                        if (i % 4096 == 0) check()
                        if (own[i].toInt() != 0 && origInterior[i].toInt() != 0) {
                            ownInOrig++
                            if (wp[i].toInt() == 0) {
                                trimmed[i] = 1
                                trimQueue[tTail++] = i
                            }
                        }
                    }
                    if (tTail == 0) {
                        for (i in pixels.indices) {
                            if (coreInside[i].toInt() != 0 && wp[i].toInt() == 0) {
                                trimmed[i] = 1
                                trimQueue[tTail++] = i
                            }
                        }
                    }
                    while (tHead < tTail) {
                        if (tHead % 4096 == 0) check()
                        val cur = trimQueue[tHead++]
                        val cx = cur % w
                        val cy = cur / w
                        fun pushTrim(ni: Int) {
                            if (trimmed[ni].toInt() == 0 && origInterior[ni].toInt() != 0 && wp[ni].toInt() == 0) {
                                trimmed[ni] = 1
                                trimQueue[tTail++] = ni
                            }
                        }
                        if (cx > 0) pushTrim(cur - 1)
                        if (cx + 1 < w) pushTrim(cur + 1)
                        if (cy > 0) pushTrim(cur - w)
                        if (cy + 1 < h) pushTrim(cur + w)
                    }
                    var ownInTrimmed = 0
                    for (i in pixels.indices) {
                        if (own[i].toInt() != 0 && trimmed[i].toInt() != 0) ownInTrimmed++
                    }
                    if (tTail > 0 && (ownInOrig == 0 || ownInTrimmed * 2 >= ownInOrig)) {
                        interior = trimmed
                    }
                }
            }
            wp
        }

        val untranslatedOwn=ByteArray(roi.area)
        val otherTranslatedOwn=ByteArray(roi.area)
        for((otherIndex,otherRegion) in regions.withIndex()) {
            if(otherIndex==base.regionIndex) continue
            val otherGeo=otherRegion.originalGeometry ?: continue
            if(!otherGeo.isReliable || otherGeo.source.frameId!=geometry.source.frameId) continue
            if(otherGeo.memberIds.any { it in geometry.memberIds }) continue
            val dst=if(otherRegion.failed || otherRegion.translatedText.isBlank()) untranslatedOwn else otherTranslatedOwn
            for(member in otherGeo.members) raster(member,roi,check) { i -> dst[i]=1 }
        }
        // BubblePop 分支：严格以模型 interior（已由黑框墙线裁边）为安全基准，绝不做跨黑框的几何膨胀；
        // 仅对纯色聚类气泡（bgCluster != null）保留“沿同色背景安全洪泛、撞黑框/异色即停”的漏角补全，
        // 并吸纳被该同色洪泛区包围（或单侧仅贴真实黑框内缘）的框内孤立文字笔画（绝不写入黑框本体或触碰泡外画稿）。
        val effectiveInterior = if (enclosed == null && !unframed) {
            val out = interior.copyOf()
            if (bgCluster != null) {
                var hasUncoveredGap = false
                for (i in pixels.indices) {
                    if (own[i].toInt() != 0 && out[i].toInt() == 0 && writeProtection[i].toInt() == 0 &&
                        untranslatedOwn[i].toInt() == 0 && otherTranslatedOwn[i].toInt() == 0
                    ) {
                        hasUncoveredGap = true
                        break
                    }
                }
                if (!hasUncoveredGap) {
                    val nearOwn = dilateBox(own, w, h, 2, check)
                    outer@ for (y in 0 until h) {
                        if (y % 64 == 0) check()
                        val row = y * w
                        for (x in 0 until w) {
                            val i = row + x
                            if (nearOwn[i].toInt() == 0 || out[i].toInt() != 0 ||
                                writeProtection[i].toInt() != 0 ||
                                untranslatedOwn[i].toInt() != 0 || otherTranslatedOwn[i].toInt() != 0
                            ) continue
                            val adjOut = (x > 0 && out[i - 1].toInt() != 0 && writeProtection[i - 1].toInt() == 0) ||
                                (x + 1 < w && out[i + 1].toInt() != 0 && writeProtection[i + 1].toInt() == 0) ||
                                (y > 0 && out[i - w].toInt() != 0 && writeProtection[i - w].toInt() == 0) ||
                                (y + 1 < h && out[i + w].toInt() != 0 && writeProtection[i + w].toInt() == 0)
                            if (adjOut) {
                                hasUncoveredGap = true
                                break@outer
                            }
                        }
                    }
                }
                if (hasUncoveredGap) {
                    val floodMargin = max(3, min(padPx / 2, 6))
                    val floodAllowed = dilateBox(own, w, h, floodMargin, check)
                    val floodBg = ByteArray(roi.area)
                    val bfsQueue = IntArray(roi.area)
                    var bfsHead = 0
                    var bfsTail = 0
                    for (i in pixels.indices) {
                        if (i % 4096 == 0) check()
                        if (out[i].toInt() != 0 && writeProtection[i].toInt() == 0 &&
                            untranslatedOwn[i].toInt() == 0 && otherTranslatedOwn[i].toInt() == 0 &&
                            distance(pixels[i], bg) <= bgExpandTol
                        ) {
                            floodBg[i] = 1
                            bfsQueue[bfsTail++] = i
                        }
                    }
                    var newBgCount = 0
                    while (bfsHead < bfsTail) {
                        if (bfsHead % 4096 == 0) check()
                        val cur = bfsQueue[bfsHead++]
                        val cx = cur % w
                        val cy = cur / w
                        fun tryFlood(ni: Int) {
                            if (floodBg[ni].toInt() != 0) return
                            if (floodAllowed[ni].toInt() == 0 || writeProtection[ni].toInt() != 0 ||
                                untranslatedOwn[ni].toInt() != 0 || otherTranslatedOwn[ni].toInt() != 0
                            ) return
                            if (distance(pixels[ni], bg) <= bgExpandTol) {
                                floodBg[ni] = 1
                                bfsQueue[bfsTail++] = ni
                                if (out[ni].toInt() == 0) newBgCount++
                            }
                        }
                        if (cx > 0) tryFlood(cur - 1)
                        if (cx + 1 < w) tryFlood(cur + 1)
                        if (cy > 0) tryFlood(cur - w)
                        if (cy + 1 < h) tryFlood(cur + w)
                    }
                    if (newBgCount > 0) {
                        for (i in pixels.indices) {
                            if (floodBg[i].toInt() != 0 && out[i].toInt() == 0) {
                                out[i] = 1
                            }
                        }
                    }
                    // 仅吸纳被同色内区包围（或单侧仅轻触真实黑框保护带且落于 own 内）的孤立墨迹连通块；
                    // 凡触及 ROI 边界、泡外画稿或被黑框隔开的外部区域一律拒绝，且绝不写入真实黑框本体。
                    // inkMargin (2..3) 恒 <= floodMargin (3..6)，天然落于 floodAllowed 内，无需二次裁剪。
                    val inkMargin = min(3, max(2, padPx / 3))
                    val inkAllowed = dilateBox(own, w, h, inkMargin, check)
                    // 快扫确认存在待吸纳的未覆盖墨迹像素后再分配外侧黑框扫描缓冲，避免普通气泡白耗大数组内存与 BFS。
                    var hasRawUncoveredInk = false
                    for (i in pixels.indices) {
                        if (i % 4096 == 0) check()
                        if (inkAllowed[i].toInt() != 0 && out[i].toInt() == 0 &&
                            writeProtection[i].toInt() == 0 && untranslatedOwn[i].toInt() == 0 &&
                            otherTranslatedOwn[i].toInt() == 0 && distance(pixels[i], bg) > bgExpandTol
                        ) {
                            hasRawUncoveredInk = true
                            break
                        }
                    }
                    if (hasRawUncoveredInk) {
                    // 仅识别紧贴 (out ∪ own) 外侧 1..3px 的细条状真实黑框线（排除向泡外大片延伸的外部背景/白底），
                    // 避免把灰泡外的大片白底误标为保护墙，同时允许贴框字母单侧碰到黑框时识别为保护边界。
                    val outOrOwn = ByteArray(roi.area) { i ->
                        if (out[i].toInt() != 0 || own[i].toInt() != 0) 1 else 0
                    }
                    val nearOutFrame = dilateBox(outOrOwn, w, h, 3, check)
                    val extFrameWall = ByteArray(roi.area)
                    val extVisited = ByteArray(roi.area)
                    val extQueue = IntArray(roi.area)
                    val minExtFramePixels = max(12, adaptiveRimRadius * 3)
                    val minExtFrameSpan = max(8, adaptiveRimRadius * 2)
                    fun isExtFrameCand(idx: Int): Boolean =
                        nearOutFrame[idx].toInt() != 0 && out[idx].toInt() == 0 &&
                            writeProtection[idx].toInt() == 0 && allText[idx].toInt() == 0 &&
                            distance(pixels[idx], bg) >= BoundaryPolicy.STRONG_EDGE
                    for (seed in pixels.indices) {
                        if (seed % 4096 == 0) check()
                        if (extVisited[seed].toInt() != 0 || !isExtFrameCand(seed)) continue
                        var eHead = 0
                        var eTail = 0
                        var beyondEdgePixels = 0
                        var minX = seed % w
                        var maxX = minX
                        var minY = seed / w
                        var maxY = minY
                        extVisited[seed] = 1
                        extQueue[eTail++] = seed
                        while (eHead < eTail) {
                            if (eHead % 4096 == 0) check()
                            val cur = extQueue[eHead++]
                            val curColor = pixels[cur]
                            val cx = cur % w
                            val cy = cur / w
                            if (cx < minX) minX = cx
                            if (cx > maxX) maxX = cx
                            if (cy < minY) minY = cy
                            if (cy > maxY) maxY = cy
                            val touchesBeyond4 = (cx > 0 && nearOutFrame[cur - 1].toInt() == 0 && out[cur - 1].toInt() == 0 && distance(pixels[cur - 1], curColor) <= 36) ||
                                (cx + 1 < w && nearOutFrame[cur + 1].toInt() == 0 && out[cur + 1].toInt() == 0 && distance(pixels[cur + 1], curColor) <= 36) ||
                                (cy > 0 && nearOutFrame[cur - w].toInt() == 0 && out[cur - w].toInt() == 0 && distance(pixels[cur - w], curColor) <= 36) ||
                                (cy + 1 < h && nearOutFrame[cur + w].toInt() == 0 && out[cur + w].toInt() == 0 && distance(pixels[cur + w], curColor) <= 36)
                            if (touchesBeyond4) beyondEdgePixels++
                            for (yy in max(0, cy - 1)..min(h - 1, cy + 1)) {
                                for (xx in max(0, cx - 1)..min(w - 1, cx + 1)) {
                                    val nb = yy * w + xx
                                    if (isExtFrameCand(nb) && extVisited[nb].toInt() == 0 &&
                                        distance(pixels[nb], curColor) <= 48
                                    ) {
                                        extVisited[nb] = 1
                                        extQueue[eTail++] = nb
                                    }
                                }
                            }
                        }
                        val span = max(maxX - minX + 1, maxY - minY + 1)
                        // 按轮廓规模自适应放宽外部交汇上限（分镜角长旁白框常在 4~6 处交汇分镜线或暗色画稿），
                        // 同时继续用比例上限拦截泡外大片同色背景填充。
                        if (beyondEdgePixels <= max(12, eTail / 12) && beyondEdgePixels * 5 <= eTail &&
                            (eTail >= minExtFramePixels || span >= minExtFrameSpan)
                        ) {
                            for (k in 0 until eTail) {
                                extFrameWall[extQueue[k]] = 1
                            }
                        }
                    }
                    fun isProtectedFrame(idx: Int): Boolean =
                        writeProtection[idx].toInt() != 0 || extFrameWall[idx].toInt() != 0

                    val visitedInk = ByteArray(roi.area)
                    val maxInkCompArea = max(256, (fontSize * fontSize * 4f).roundToInt())
                    val compQueue = IntArray(roi.area)
                    fun isInkCandidate(idx: Int): Boolean =
                        inkAllowed[idx].toInt() != 0 && out[idx].toInt() == 0 &&
                            !isProtectedFrame(idx) && untranslatedOwn[idx].toInt() == 0 &&
                            otherTranslatedOwn[idx].toInt() == 0 && distance(pixels[idx], bg) > bgExpandTol
                    for (start in pixels.indices) {
                        if (start % 4096 == 0) check()
                        if (visitedInk[start].toInt() != 0 || !isInkCandidate(start)) continue
                        var cHead = 0
                        var cTail = 0
                        var touchesOut = false
                        var touchesProtectedFrame = false
                        var hasOwnPixel = false
                        var leaked = false
                        visitedInk[start] = 1
                        compQueue[cTail++] = start
                        while (cHead < cTail) {
                            val cur = compQueue[cHead++]
                            if (own[cur].toInt() != 0) hasOwnPixel = true
                            val cx = cur % w
                            val cy = cur / w
                            if (cx == 0 || cx + 1 == w || cy == 0 || cy + 1 == h) {
                                leaked = true
                            }
                            fun inspectNb(nb: Int) {
                                if (out[nb].toInt() != 0) {
                                    touchesOut = true
                                } else if (isProtectedFrame(nb)) {
                                    touchesProtectedFrame = true
                                } else if (isInkCandidate(nb)) {
                                    if (visitedInk[nb].toInt() == 0) {
                                        visitedInk[nb] = 1
                                        compQueue[cTail++] = nb
                                    }
                                } else {
                                    leaked = true
                                }
                            }
                            if (cx > 0) inspectNb(cur - 1)
                            if (cx + 1 < w) inspectNb(cur + 1)
                            if (cy > 0) inspectNb(cur - w)
                            if (cy + 1 < h) inspectNb(cur + w)
                        }
                        if (touchesOut && !leaked && cTail <= maxInkCompArea &&
                            (!touchesProtectedFrame || hasOwnPixel)
                        ) {
                            for (k in 0 until cTail) {
                                out[compQueue[k]] = 1
                            }
                        }
                    }
                    }
                }
            }
            out
        } else {
            interior
        }

        // 精细掩膜：外扩文字选区在气泡安全内区无条件清空，同时吸纳孔洞、越界连通笔画及泡内遗漏小字
        val fineMask=ByteArray(roi.area)
        for(i in pixels.indices) {
            if(i%4096==0) check()
            if(expandedOwn[i].toInt()!=0 && effectiveInterior[i].toInt()!=0 &&
                writeProtection[i].toInt()==0 && untranslatedOwn[i].toInt()==0) {
                fineMask[i]=1
            }
        }
        if(enclosed!=null) {
            val expandedEnclosed=dilateBox(enclosed,w,h,2,check)
            for(i in pixels.indices) {
                if(i%4096==0) check()
                if(expandedEnclosed[i].toInt()!=0 && effectiveInterior[i].toInt()!=0 &&
                    writeProtection[i].toInt()==0 && untranslatedOwn[i].toInt()==0) {
                    fineMask[i]=1
                }
            }
        }

        // 渐变气泡用局部极值对比判墨迹，纯色气泡用全局聚类色差判墨迹，避免渐变底色被误当墨迹追踪
        val useLocalInk = !unframed && bgCluster == null
        val localLum = if (useLocalInk) {
            FloatArray(roi.area) { i ->
                val p = pixels[i]
                ((77 * ((p ushr 16) and 255) + 150 * ((p ushr 8) and 255) + 29 * (p and 255)) shr 8).toFloat()
            }
        } else null
        val localRadius = (fontSize * 0.4f).toInt().coerceIn(4, 12)
        val bgDark = localLum?.let { GlyphMasker.extrema(it, w, h, localRadius, true) }
        val bgLight = localLum?.let { GlyphMasker.extrema(it, w, h, localRadius, false) }
        val inkTol = max(bgTolerance, 24)
        fun isInk(idx: Int): Boolean = if (localLum != null && bgDark != null && bgLight != null) {
            (bgDark[idx] - localLum[idx] >= 24f) || (localLum[idx] - bgLight[idx] >= 24f)
        } else {
            distance(pixels[idx], bg) > inkTol
        }

        // 从 expandedOwn 边缘高对比墨迹出发，在气泡安全内区适度追踪越界连通笔画
        val maxReach=ceil(fontSize*0.4f).toInt().coerceIn(4,16)
        val inkTrace=ByteArray(roi.area)
        val traceDist=IntArray(roi.area) { -1 }
        val queue=IntArray(roi.area)
        var traceHead=0; var traceTail=0
        for(y in 0 until h) {
            if(y%64==0) check()
            val row=y*w
            for(x in 0 until w) {
                val i=row+x
                if(expandedOwn[i].toInt()==0 || effectiveInterior[i].toInt()==0 || writeProtection[i].toInt()!=0 ||
                    untranslatedOwn[i].toInt()!=0 || !isInk(i)) continue
                var onEdge=false
                loop@ for(yy in max(0,y-1)..min(h-1,y+1)) for(xx in max(0,x-1)..min(w-1,x+1)) {
                    if(expandedOwn[yy*w+xx].toInt()==0) { onEdge=true; break@loop }
                }
                if(onEdge) { traceDist[i]=0; queue[traceTail++]=i }
            }
        }
        while(traceHead<traceTail) {
            if(traceHead%4096==0) check()
            val i=queue[traceHead++]
            val nextDist=traceDist[i]+1
            if(nextDist>maxReach) continue
            val x=i%w; val y=i/w
            for(yy in max(0,y-1)..min(h-1,y+1)) for(xx in max(0,x-1)..min(w-1,x+1)) {
                val j=yy*w+xx
                if(traceDist[j]==-1 && expandedOwn[j].toInt()==0 && effectiveInterior[j].toInt()!=0 &&
                    writeProtection[j].toInt()==0 && untranslatedOwn[j].toInt()==0 &&
                    otherTranslatedOwn[j].toInt()==0 && isInk(j)) {
                    traceDist[j]=nextDist
                    inkTrace[j]=1
                    queue[traceTail++]=j
                }
            }
        }
        if(traceTail>0) {
            val expandedTrace=dilateBox(inkTrace,w,h,2,check)
            for(i in pixels.indices) {
                if(i%4096==0) check()
                if(expandedTrace[i].toInt()!=0 && effectiveInterior[i].toInt()!=0 &&
                    writeProtection[i].toInt()==0 && untranslatedOwn[i].toInt()==0) {
                    fineMask[i]=1
                }
            }
        }

        // BubblePop 分支下 enclosed 为 null：收集泡内紧邻已识别区的遗漏孤立字/粗体词（非大块插图）
        if(enclosed==null && !unframed) {
            var ownMinX=w; var ownMaxX=-1; var ownMinY=h; var ownMaxY=-1
            for(y in 0 until h) {
                val row=y*w
                for(x in 0 until w) {
                    if(expandedOwn[row+x].toInt()!=0) {
                        ownMinX=min(ownMinX,x); ownMaxX=max(ownMaxX,x)
                        ownMinY=min(ownMinY,y); ownMaxY=max(ownMaxY,y)
                    }
                }
            }
            if(ownMaxX>=ownMinX) {
                val seen=ByteArray(roi.area)
                val isolatedMask=ByteArray(roi.area)
                var hasIsolated=false
                val maxGlyphSide=fontSize*5.0f
                val maxGlyphArea=fontSize*fontSize*8f
                val maxGlyphGap=fontSize*3.0
                for(seed in pixels.indices) {
                    if(seed%4096==0) check()
                    if(seen[seed].toInt()!=0 || fineMask[seed].toInt()!=0 || effectiveInterior[seed].toInt()==0 ||
                        writeProtection[seed].toInt()!=0 || untranslatedOwn[seed].toInt()!=0 ||
                        otherTranslatedOwn[seed].toInt()!=0 || !isInk(seed)) continue
                    var head=0; var tail=0
                    var minX=w; var maxX=0; var minY=h; var maxY=0
                    var touchesBlocked=false
                    seen[seed]=1; queue[tail++]=seed
                    while(head<tail) {
                        if(head%4096==0) check()
                        val i=queue[head++]; val x=i%w; val y=i/w
                        minX=min(minX,x); maxX=max(maxX,x); minY=min(minY,y); maxY=max(maxY,y)
                        for(yy in max(0,y-1)..min(h-1,y+1)) for(xx in max(0,x-1)..min(w-1,x+1)) {
                            val j=yy*w+xx
                            if(otherTranslatedOwn[j].toInt()!=0 || untranslatedOwn[j].toInt()!=0 ||
                                (fineMask[j].toInt()!=0 && isInk(j))) {
                                touchesBlocked=true
                            }
                            if(seen[j].toInt()==0 && fineMask[j].toInt()==0 && effectiveInterior[j].toInt()!=0 &&
                                writeProtection[j].toInt()==0 && untranslatedOwn[j].toInt()==0 &&
                                otherTranslatedOwn[j].toInt()==0 && isInk(j)) {
                                seen[j]=1; queue[tail++]=j
                            }
                        }
                    }
                    if(touchesBlocked) continue
                    val compW=maxX-minX+1; val compH=maxY-minY+1
                    val dx=maxOf(0,ownMinX-maxX-1,minX-ownMaxX-1)
                    val dy=maxOf(0,ownMinY-maxY-1,minY-ownMaxY-1)
                    if(max(compW,compH)<=maxGlyphSide && tail<=maxGlyphArea &&
                        hypot(dx.toDouble(),dy.toDouble())<=maxGlyphGap) {
                        hasIsolated=true
                        for(k in 0 until tail) isolatedMask[queue[k]]=1
                    }
                }
                if(hasIsolated) {
                    val expandedIsolated=dilateBox(isolatedMask,w,h,3,check)
                    for(i in pixels.indices) {
                        if(i%4096==0) check()
                        if(expandedIsolated[i].toInt()!=0 && effectiveInterior[i].toInt()!=0 &&
                            writeProtection[i].toInt()==0 && untranslatedOwn[i].toInt()==0) {
                            fineMask[i]=1
                        }
                    }
                }
            }
        }

        val finePixels=fineMask.count { it.toInt()!=0 }
        if(finePixels==0) return base.copy(reason=EraseRefusal.NO_GLYPH)

        val solidMask=if(unframed) fineMask else ByteArray(roi.area) { i ->
            if(effectiveInterior[i].toInt()!=0 && writeProtection[i].toInt()==0 && untranslatedOwn[i].toInt()==0) 1 else 0
        }

        val safe=ByteArray(roi.area)
        var hasAdjacentSafe=false
        for(i in pixels.indices) {
            if(i%4096==0) check()
            if(effectiveInterior[i].toInt()!=0 && writeProtection[i].toInt()==0 &&
                fineMask[i].toInt()==0 && expandedAllText[i].toInt()==0 && !isInk(i)) {
                safe[i]=1
                if(!hasAdjacentSafe) {
                    val x=i%w; val y=i/w
                    if((x>0 && fineMask[i-1].toInt()!=0) || (x+1<w && fineMask[i+1].toInt()!=0) ||
                        (y>0 && fineMask[i-w].toInt()!=0) || (y+1<h && fineMask[i+w].toInt()!=0)) {
                        hasAdjacentSafe=true
                    }
                }
            }
        }
        if(!hasAdjacentSafe) {
            val fallbackTol=max(bgTolerance,40)
            for(i in pixels.indices) {
                if(i%4096==0) check()
                if(safe[i].toInt()==0 && effectiveInterior[i].toInt()!=0 && writeProtection[i].toInt()==0 &&
                    fineMask[i].toInt()==0 && distance(pixels[i],bg)<=fallbackTol) {
                    safe[i]=1
                }
            }
        }

        var inkPixels=0
        var strongInk=0
        for(i in fineMask.indices) if(fineMask[i].toInt()!=0) {
            val d=distance(pixels[i],bg)
            if(d>bgTolerance) inkPixels++
            if(d>=ErasePolicy.MIN_INK_CONTRAST) strongInk++
        }
        val boundaryConfidence=if(unframed) BoundaryConfidence.HIGH else result.confidence
        val glyphConfidence=if(inkPixels>0 && strongInk>=inkPixels*ErasePolicy.HIGH_INK_RATIO) BoundaryConfidence.HIGH else BoundaryConfidence.MEDIUM
        return base.copy(reason=EraseRefusal.ACCEPTED,boundaryConfidence=boundaryConfidence,glyphConfidence=glyphConfidence,
            interior=effectiveInterior,protection=writeProtection,textMask=fineMask,solidMask=solidMask,safeBackground=safe,sourcePixels=pixels,
            backgroundColor=bg,metrics=if(unframed) BoundaryMetrics(interiorArea=effectiveInterior.count { it.toInt()!=0 },textCoverage=1f,
                sourceBounds=maskBounds(roi,effectiveInterior)) else base.metrics,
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
        if(l>=r || t>=b || l-pad<1 || t-pad<1 || r+pad>=roi.width-1 || b+pad>=roi.height-1) return null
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

    private fun dilateBox(mask: ByteArray, w: Int, h: Int, radius: Int, check: () -> Unit): ByteArray {
        if (w <= 0 || h <= 0 || radius <= 0) return mask.copyOf()
        val tmp = ByteArray(mask.size)
        val out = ByteArray(mask.size)
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val row = y * w
            var count = 0
            val initEnd = min(w - 1, radius)
            for (x in 0..initEnd) if (mask[row + x].toInt() != 0) count++
            for (x in 0 until w) {
                if (count > 0) tmp[row + x] = 1
                val removeIdx = x - radius
                if (removeIdx >= 0 && mask[row + removeIdx].toInt() != 0) count--
                val addIdx = x + radius + 1
                if (addIdx < w && mask[row + addIdx].toInt() != 0) count++
            }
        }
        for (x in 0 until w) {
            if (x % 64 == 0) check()
            var count = 0
            val initEnd = min(h - 1, radius)
            for (y in 0..initEnd) if (tmp[y * w + x].toInt() != 0) count++
            for (y in 0 until h) {
                if (count > 0) out[y * w + x] = 1
                val removeY = y - radius
                if (removeY >= 0 && tmp[removeY * w + x].toInt() != 0) count--
                val addY = y + radius + 1
                if (addY < h && tmp[addY * w + x].toInt() != 0) count++
            }
        }
        return out
    }

    /**
     * 对 interior 执行方形腐蚀以获取内部核心区；落在整页画幅边缘的被裁切气泡开口视作延续（不产生假外环）。
     */
    private fun erodeInteriorRespectingPageEdge(
        mask: ByteArray,
        roi: BoundaryRoi,
        pageW: Int,
        pageH: Int,
        radius: Int,
        check: () -> Unit
    ): ByteArray {
        val w = roi.width
        val h = roi.height
        if (w <= 0 || h <= 0 || radius <= 0) return mask.copyOf()
        val tmp = ByteArray(mask.size)
        val out = ByteArray(mask.size)
        val touchLeft = roi.left == 0
        val touchRight = roi.right >= pageW
        val touchTop = roi.top == 0
        val touchBottom = roi.bottom >= pageH
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val row = y * w
            var zeroCount = 0
            for (x in -radius..radius) {
                val isZero = when {
                    x < 0 -> !touchLeft
                    x >= w -> !touchRight
                    else -> mask[row + x].toInt() == 0
                }
                if (isZero) zeroCount++
            }
            for (x in 0 until w) {
                if (zeroCount == 0) tmp[row + x] = 1
                val remX = x - radius
                val remZero = when {
                    remX < 0 -> !touchLeft
                    remX >= w -> !touchRight
                    else -> mask[row + remX].toInt() == 0
                }
                if (remZero) zeroCount--
                val addX = x + radius + 1
                val addZero = when {
                    addX < 0 -> !touchLeft
                    addX >= w -> !touchRight
                    else -> mask[row + addX].toInt() == 0
                }
                if (addZero) zeroCount++
            }
        }
        for (x in 0 until w) {
            if (x % 64 == 0) check()
            var zeroCount = 0
            for (y in -radius..radius) {
                val isZero = when {
                    y < 0 -> !touchTop
                    y >= h -> !touchBottom
                    else -> tmp[y * w + x].toInt() == 0
                }
                if (isZero) zeroCount++
            }
            for (y in 0 until h) {
                if (zeroCount == 0) out[y * w + x] = 1
                val remY = y - radius
                val remZero = when {
                    remY < 0 -> !touchTop
                    remY >= h -> !touchBottom
                    else -> tmp[remY * w + x].toInt() == 0
                }
                if (remZero) zeroCount--
                val addY = y + radius + 1
                val addZero = when {
                    addY < 0 -> !touchTop
                    addY >= h -> !touchBottom
                    else -> tmp[addY * w + x].toInt() == 0
                }
                if (addZero) zeroCount++
            }
        }
        return out
    }

    private fun erodeBox(mask: ByteArray, w: Int, h: Int, radius: Int, check: () -> Unit): ByteArray {
        if (w <= 0 || h <= 0 || radius <= 0) return mask.copyOf()
        val tmp = ByteArray(mask.size)
        val out = ByteArray(mask.size)
        for (y in 0 until h) {
            if (y % 64 == 0) check()
            val row = y * w
            var zeroCount = 0
            for (x in -radius..radius) {
                if (x < 0 || x >= w || mask[row + x].toInt() == 0) zeroCount++
            }
            for (x in 0 until w) {
                if (zeroCount == 0) tmp[row + x] = 1
                val remX = x - radius
                if (remX < 0 || remX >= w || mask[row + remX].toInt() == 0) zeroCount--
                val addX = x + radius + 1
                if (addX < 0 || addX >= w || mask[row + addX].toInt() == 0) zeroCount++
            }
        }
        for (x in 0 until w) {
            if (x % 64 == 0) check()
            var zeroCount = 0
            for (y in -radius..radius) {
                if (y < 0 || y >= h || tmp[y * w + x].toInt() == 0) zeroCount++
            }
            for (y in 0 until h) {
                if (zeroCount == 0) out[y * w + x] = 1
                val remY = y - radius
                if (remY < 0 || remY >= h || tmp[remY * w + x].toInt() == 0) zeroCount--
                val addY = y + radius + 1
                if (addY < 0 || addY >= h || tmp[addY * w + x].toInt() == 0) zeroCount++
            }
        }
        return out
    }

    /** Returns a staged ROI, or null. No source/target bitmap is mutated, including cancellation. */
    fun fill(entry: ErasePlanEntry, mode: Int, check: () -> Unit = {}): IntArray? =
        fillWithMask(entry, mode, EraseEdgeConfig.NONE, check)?.pixels

    /**
     * Generates filled ROI pixels + actual write mask with optional PS-style expand/contract and
     * outward-only feathering (core region stays 100% opaque so original ink never bleeds back).
     */
    fun fillWithMask(
        entry: ErasePlanEntry,
        mode: Int,
        edgeConfig: EraseEdgeConfig = EraseEdgeConfig.NONE,
        check: () -> Unit = {}
    ): EraseFillResult? {
        if (!entry.accepted || (mode != EraserFactory.MODE_SOLID && mode != EraserFactory.MODE_MASK)) return null
        val roi = entry.roi ?: return null
        val colors = entry.sourcePixels ?: return null
        val baseMask = writeMask(entry, mode) ?: return null
        val protection = entry.protection ?: return null
        val inside = entry.interior ?: return null
        val known = entry.safeBackground ?: return null
        val n = roi.area
        val w = roi.width
        val h = roi.height
        if (listOf(colors.size, baseMask.size, protection.size, inside.size, known.size).any { it != n }) return null
        for (i in 0 until n) if (baseMask[i].toInt() != 0 && (protection[i].toInt() != 0 || inside[i].toInt() == 0)) return null

        val cfg = edgeConfig.coerced
        val coreMask = when {
            cfg.expandPx > 0 -> dilateBox(baseMask, w, h, cfg.expandPx, check)
            cfg.expandPx < 0 -> {
                val eroded = erodeBox(baseMask, w, h, -cfg.expandPx, check)
                if (eroded.any { it.toInt() != 0 }) eroded else baseMask.copyOf()
            }
            else -> baseMask.copyOf()
        }

        val out = colors.copyOf()
        if (mode == EraserFactory.MODE_SOLID) {
            for (i in 0 until n) {
                if (i % 4096 == 0) check()
                if (coreMask[i].toInt() != 0) out[i] = entry.backgroundColor
            }
        } else {
            val filled = ByteArray(n) { i ->
                if (known[i].toInt() != 0 && coreMask[i].toInt() == 0 && protection[i].toInt() == 0 && inside[i].toInt() != 0) 1 else 0
            }
            val queue = IntArray(n)
            var head = 0
            var tail = 0
            for (i in 0 until n) if (filled[i].toInt() != 0) queue[tail++] = i
            fun visit(i: Int, color: Int) {
                if (filled[i].toInt() == 0 && coreMask[i].toInt() != 0) {
                    out[i] = color
                    filled[i] = 1
                    queue[tail++] = i
                }
            }
            while (head < tail) {
                if (head % 4096 == 0) check()
                val i = queue[head++]
                val x = i % w
                val y = i / w
                if (x > 0) visit(i - 1, out[i])
                if (x + 1 < w) visit(i + 1, out[i])
                if (y > 0) visit(i - w, out[i])
                if (y + 1 < h) visit(i + w, out[i])
            }
            var maskCount = 0
            for (i in 0 until n) if (coreMask[i].toInt() != 0) maskCount++
            if (maskCount > 0) {
                val maskIndices = IntArray(maskCount)
                var cursor = 0
                for (i in 0 until n) {
                    if (i % 4096 == 0) check()
                    if (coreMask[i].toInt() != 0) {
                        maskIndices[cursor++] = i
                        if (filled[i].toInt() == 0) {
                            out[i] = entry.backgroundColor
                            filled[i] = 1
                        }
                    }
                }
                val valid = ByteArray(n) { i ->
                    if (coreMask[i].toInt() != 0 ||
                        (protection[i].toInt() == 0 && filled[i].toInt() != 0 && inside[i].toInt() != 0 && known[i].toInt() != 0)
                    ) 1 else 0
                }
                val rf = FloatArray(n) { ((out[it] ushr 16) and 255).toFloat() }
                val gf = FloatArray(n) { ((out[it] ushr 8) and 255).toFloat() }
                val bf = FloatArray(n) { (out[it] and 255).toFloat() }
                val iterations = (max(w, h) / 6).coerceIn(10, 24)
                for (iter in 0 until iterations) {
                    check()
                    val forward = (iter and 1) == 0
                    for (step in 0 until maskCount) {
                        if (step % 4096 == 0) check()
                        val i = maskIndices[if (forward) step else maskCount - 1 - step]
                        val x = i % w
                        val y = i / w
                        var sr = 0f; var sg = 0f; var sb = 0f; var cnt = 0
                        if (x > 0 && valid[i - 1].toInt() != 0) { sr += rf[i - 1]; sg += gf[i - 1]; sb += bf[i - 1]; cnt++ }
                        if (x + 1 < w && valid[i + 1].toInt() != 0) { sr += rf[i + 1]; sg += gf[i + 1]; sb += bf[i + 1]; cnt++ }
                        if (y > 0 && valid[i - w].toInt() != 0) { sr += rf[i - w]; sg += gf[i - w]; sb += bf[i - w]; cnt++ }
                        if (y + 1 < h && valid[i + w].toInt() != 0) { sr += rf[i + w]; sg += gf[i + w]; sb += bf[i + w]; cnt++ }
                        if (cnt > 0) {
                            rf[i] = sr / cnt; gf[i] = sg / cnt; bf[i] = sb / cnt
                        }
                    }
                }
                for (step in 0 until maskCount) {
                    if (step % 4096 == 0) check()
                    val i = maskIndices[step]
                    val x = i % w
                    val y = i / w
                    val ir = rf[i].roundToInt().coerceIn(0, 255)
                    val ig = gf[i].roundToInt().coerceIn(0, 255)
                    val ib = bf[i].roundToInt().coerceIn(0, 255)
                    val inpainted = (0xff shl 24) or (ir shl 16) or (ig shl 8) or ib
                    if (cfg.featherPx == 0) {
                        val outerEdge = ((x > 0 && inside[i - 1].toInt() != 0 && protection[i - 1].toInt() == 0 && coreMask[i - 1].toInt() == 0) ||
                            (x + 1 < w && inside[i + 1].toInt() != 0 && protection[i + 1].toInt() == 0 && coreMask[i + 1].toInt() == 0) ||
                            (y > 0 && inside[i - w].toInt() != 0 && protection[i - w].toInt() == 0 && coreMask[i - w].toInt() == 0) ||
                            (y + 1 < h && inside[i + w].toInt() != 0 && protection[i + w].toInt() == 0 && coreMask[i + w].toInt() == 0))
                        if (outerEdge && distance(colors[i], inpainted) <= ErasePolicy.MAX_ADAPTIVE_BG_TOLERANCE) {
                            val sr = (colors[i] ushr 16) and 255
                            val sg = (colors[i] ushr 8) and 255
                            val sb = colors[i] and 255
                            val br = (ir * 0.65f + sr * 0.35f).roundToInt().coerceIn(0, 255)
                            val bg = (ig * 0.65f + sg * 0.35f).roundToInt().coerceIn(0, 255)
                            val bb = (ib * 0.65f + sb * 0.35f).roundToInt().coerceIn(0, 255)
                            out[i] = (0xff shl 24) or (br shl 16) or (bg shl 8) or bb
                        } else {
                            out[i] = inpainted
                        }
                    } else {
                        out[i] = inpainted
                    }
                }
            }
        }

        if (cfg.featherPx <= 0) {
            return EraseFillResult(out, coreMask)
        }

        // Outward-only BFS feathering: keeps coreMask 100% opaque so original dark ink never leaks back.
        val dist = IntArray(n) { -1 }
        val nearestColor = IntArray(n)
        val featherQueue = IntArray(n)
        var fHead = 0
        var fTail = 0
        for (i in 0 until n) {
            if (i % 4096 == 0) check()
            if (coreMask[i].toInt() != 0) {
                dist[i] = 0
                nearestColor[i] = out[i]
                featherQueue[fTail++] = i
            }
        }
        val effectiveMask = coreMask.copyOf()
        val denom = (cfg.featherPx + 1).toFloat()
        while (fHead < fTail) {
            if (fHead % 4096 == 0) check()
            val cur = featherQueue[fHead++]
            val nextDist = dist[cur] + 1
            if (nextDist > cfg.featherPx) continue
            val cx = cur % w
            val cy = cur / w
            val fillCol = nearestColor[cur]

            fun tryFeather(nb: Int) {
                if (dist[nb] != -1) return
                // 羽化严格避让黑框保护带（含抗锯齿灰沿）与泡外强边，避免默认 2px 羽化把日漫细黑气泡框洗淡
                val d = distance(colors[nb], entry.backgroundColor)
                if (protection[nb].toInt() != 0 && d >= 24) return
                if (inside[nb].toInt() == 0 && d >= BoundaryPolicy.STRONG_EDGE) return
                dist[nb] = nextDist
                nearestColor[nb] = fillCol
                featherQueue[fTail++] = nb
                effectiveMask[nb] = 1
                val t = nextDist.toFloat() / denom
                val alpha = 1f - (t * t * (3f - 2f * t))
                out[nb] = blendColor(fillCol, colors[nb], alpha)
            }

            if (cx > 0) tryFeather(cur - 1)
            if (cx + 1 < w) tryFeather(cur + 1)
            if (cy > 0) tryFeather(cur - w)
            if (cy + 1 < h) tryFeather(cur + w)
        }
        return EraseFillResult(out, effectiveMask)
    }

    private fun blendColor(fg: Int, bg: Int, fgWeight: Float): Int {
        val w = fgWeight.coerceIn(0f, 1f)
        val inv = 1f - w
        val r = (((fg ushr 16) and 255) * w + ((bg ushr 16) and 255) * inv).roundToInt().coerceIn(0, 255)
        val g = (((fg ushr 8) and 255) * w + ((bg ushr 8) and 255) * inv).roundToInt().coerceIn(0, 255)
        val b = ((fg and 255) * w + (bg and 255) * inv).roundToInt().coerceIn(0, 255)
        return (0xff shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun distance(a:Int,b:Int)=maxOf(abs(((a ushr 16) and 255)-((b ushr 16) and 255)),abs(((a ushr 8) and 255)-((b ushr 8) and 255)),abs((a and 255)-(b and 255)))
}
