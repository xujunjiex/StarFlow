package com.moe.starflow.manga.render.erase

import android.graphics.Bitmap

/** Borrowed clean source. Creator keeps it alive until render exits; renderer never recycles it. */
class EraseRenderContext internal constructor(
    val source: Bitmap,
    val complete: Boolean = true,
    val check: () -> Unit = {},
    internal val precomputedPlan: ErasePagePlan? = null,
    val edgeConfig: EraseEdgeConfig = EraseEdgeConfig.NONE
) {
    constructor(
        source: Bitmap,
        complete: Boolean = true,
        check: () -> Unit = {},
        edgeConfig: EraseEdgeConfig = EraseEdgeConfig.NONE
    ) : this(source, complete, check, null, edgeConfig)
}

internal data class EraseTargetPatch(val roi: BoundaryRoi, val colors: IntArray, val mask: ByteArray)

/** Maps pixel centers once from the actual output base into OCR source coordinates. */
internal object EraseTargetMapping {
    /** Actual post-fill pixels under the layout, including its rotation on the target base. */
    fun backgrounds(target:Bitmap,rect:android.graphics.Rect,sourceWidth:Int,sourceHeight:Int,
                    patches:List<EraseTargetPatch>,angle:Float,cx:Float,cy:Float,check:()->Unit):IntArray {
        val sx=target.width.toDouble()/sourceWidth;val sy=target.height.toDouble()/sourceHeight
        val radians=Math.toRadians(angle.toDouble());val c=kotlin.math.cos(radians);val s=kotlin.math.sin(radians)
        val corners=listOf(rect.left to rect.top,rect.right to rect.top,rect.right to rect.bottom,rect.left to rect.bottom)
            .map { (x,y) -> (cx+(x-cx)*c-(y-cy)*s)*sx to (cy+(x-cx)*s+(y-cy)*c)*sy }
        val l=kotlin.math.floor(corners.minOf { it.first }).toInt().coerceIn(0,target.width)
        val r=kotlin.math.ceil(corners.maxOf { it.first }).toInt().coerceIn(0,target.width)
        val t=kotlin.math.floor(corners.minOf { it.second }).toInt().coerceIn(0,target.height)
        val b=kotlin.math.ceil(corners.maxOf { it.second }).toInt().coerceIn(0,target.height)
        if(r<=l || b<=t || (r-l).toLong()*(b-t)>6_000_000L)return intArrayOf()
        val colors=IntArray((r-l)*(b-t));val row=IntArray(r-l);var n=0
        for(y in t until b) {
            check();target.getPixels(row,0,r-l,l,y,r-l,1)
            for(x in l until r) {
                val dx=(x+.5)/sx-cx;val dy=(y+.5)/sy-cy
                val ux=cx+dx*c+dy*s;val uy=cy-dx*s+dy*c
                if(ux<rect.left || ux>=rect.right || uy<rect.top || uy>=rect.bottom)continue
                var color=row[x-l]
                for(p in patches) if(x in p.roi.left until p.roi.right && y in p.roi.top until p.roi.bottom) {
                    val i=(y-p.roi.top)*p.roi.width+x-p.roi.left
                    if(p.mask[i].toInt()!=0)color=p.colors[i]
                }
                colors[n++]=color
            }
        }
        return colors.copyOf(n)
    }
    private fun mappedTargetRoi(roi: BoundaryRoi, target: Bitmap, sourceWidth: Int, sourceHeight: Int): BoundaryRoi? {
        if (sourceWidth <= 0 || sourceHeight <= 0 || target.width <= 0 || target.height <= 0) return null
        val sx = target.width.toDouble() / sourceWidth
        val sy = target.height.toDouble() / sourceHeight
        val out = BoundaryRoi(
            kotlin.math.floor(roi.left * sx).toInt().coerceIn(0, target.width),
            kotlin.math.floor(roi.top * sy).toInt().coerceIn(0, target.height),
            kotlin.math.ceil(roi.right * sx).toInt().coerceIn(0, target.width),
            kotlin.math.ceil(roi.bottom * sy).toInt().coerceIn(0, target.height)
        )
        return if (out.longArea in 1L..6_000_000L) out else null
    }

    fun canCommitPrecomputed(entry: ErasePlanEntry, target: Bitmap, sourceWidth: Int, sourceHeight: Int): Boolean {
        if (!entry.accepted || sourceWidth <= 0 || sourceHeight <= 0) return false
        val roi = entry.roi ?: return false
        val mask = entry.textMask ?: return false
        if (mask.size != roi.area) return false
        val dense = entry.precomputedFill
        val hasPrecomputed = entry.hasPrecomputedFill || (dense != null && dense.size == roi.area)
        if (!hasPrecomputed) return false
        return mappedTargetRoi(roi, target, sourceWidth, sourceHeight) != null
    }

    /** 直接按源行/目标行流式写入预计算填充像素，不在渲染阶段按 ROI 面积分配稠密 IntArray。 */
    fun commitPrecomputed(target: Bitmap, entry: ErasePlanEntry, sourceWidth: Int, sourceHeight: Int,
                          check: () -> Unit = {}) {
        if (!canCommitPrecomputed(entry, target, sourceWidth, sourceHeight)) return
        val roi = entry.roi!!
        val mask = entry.textMask!!
        val dense = entry.precomputedFill?.takeIf { it.size == roi.area }
        val compact = entry.precomputedCompactColors
        val bg = entry.backgroundColor
        if (target.width == sourceWidth && target.height == sourceHeight &&
            roi.left >= 0 && roi.top >= 0 && roi.right <= target.width && roi.bottom <= target.height
        ) {
            val row = IntArray(roi.width)
            var cursor = 0
            for (y in 0 until roi.height) {
                check()
                val start = y * roi.width
                if ((0 until roi.width).none { mask[start + it].toInt() != 0 }) continue
                target.getPixels(row, 0, roi.width, roi.left, roi.top + y, roi.width, 1)
                for (x in 0 until roi.width) {
                    val i = start + x
                    if (mask[i].toInt() != 0) {
                        row[x] = when {
                            dense != null -> dense[i]
                            compact != null && cursor < compact.size -> compact[cursor++]
                            else -> bg
                        }
                    }
                }
                target.setPixels(row, 0, roi.width, roi.left, roi.top + y, roi.width, 1)
            }
            return
        }

        val out = mappedTargetRoi(roi, target, sourceWidth, sourceHeight) ?: return
        val sx = target.width.toDouble() / sourceWidth
        val sy = target.height.toDouble() / sourceHeight
        val xMap = IntArray(out.width) { x ->
            val sourceX = kotlin.math.floor((out.left + x + 0.5) / sx).toInt()
            if (sourceX in roi.left until roi.right) sourceX - roi.left else -1
        }
        val useCompact = dense == null && compact != null
        val rowOffsets = if (useCompact) {
            IntArray(roi.height).also { offsets ->
                var cur = 0
                for (ly in 0 until roi.height) {
                    if (ly % 64 == 0) check()
                    offsets[ly] = cur
                    val start = ly * roi.width
                    for (lx in 0 until roi.width) {
                        if (mask[start + lx].toInt() != 0) cur++
                    }
                }
            }
        } else null
        val srcRowColors = if (useCompact) IntArray(roi.width) else null
        var cachedSourceY = -1
        val row = IntArray(out.width)
        for (y in 0 until out.height) {
            check()
            val sourceY = kotlin.math.floor((out.top + y + 0.5) / sy).toInt()
            if (sourceY !in roi.top until roi.bottom) continue
            val localY = sourceY - roi.top
            val srcStart = localY * roi.width
            var hasHit = false
            for (x in 0 until out.width) {
                val lx = xMap[x]
                if (lx >= 0 && mask[srcStart + lx].toInt() != 0) {
                    hasHit = true
                    break
                }
            }
            if (!hasHit) continue
            if (useCompact && localY != cachedSourceY) {
                cachedSourceY = localY
                var rowCursor = rowOffsets!![localY]
                val colorsOut = srcRowColors!!
                val c = compact!!
                for (lx in 0 until roi.width) {
                    if (mask[srcStart + lx].toInt() != 0) {
                        colorsOut[lx] = if (rowCursor < c.size) c[rowCursor++] else bg
                    }
                }
            }
            target.getPixels(row, 0, out.width, out.left, out.top + y, out.width, 1)
            for (x in 0 until out.width) {
                val lx = xMap[x]
                if (lx < 0) continue
                val srcIdx = srcStart + lx
                if (mask[srcIdx].toInt() != 0) {
                    row[x] = when {
                        dense != null -> dense[srcIdx]
                        srcRowColors != null -> srcRowColors[lx]
                        else -> bg
                    }
                }
            }
            target.setPixels(row, 0, out.width, out.left, out.top + y, out.width, 1)
        }
    }

    fun prepare(entry: ErasePlanEntry, target: Bitmap, sourceWidth: Int, sourceHeight: Int,
                mode: Int, edgeConfig: EraseEdgeConfig = EraseEdgeConfig.NONE,
                check: () -> Unit = {}): EraseTargetPatch? {
        if(!entry.accepted || sourceWidth<=0 || sourceHeight<=0) return null
        val roi=entry.roi ?: return null
        val sx=target.width.toDouble()/sourceWidth; val sy=target.height.toDouble()/sourceHeight
        val out=mappedTargetRoi(roi, target, sourceWidth, sourceHeight) ?: return null
        val sourceIndices=IntArray(out.area) { -1 }
        for(y in 0 until out.height) {
            check()
            val sourceY=kotlin.math.floor((out.top+y+.5)/sy).toInt()
            for(x in 0 until out.width) {
                val sourceX=kotlin.math.floor((out.left+x+.5)/sx).toInt()
                if(sourceX in roi.left until roi.right && sourceY in roi.top until roi.bottom)
                    sourceIndices[y*out.width+x]=(sourceY-roi.top)*roi.width+sourceX-roi.left
            }
        }
        fun mapped(mask: ByteArray?) = ByteArray(out.area) { i ->
            val j=sourceIndices[i]; if(j>=0 && mask!=null && j<mask.size) mask[j] else 0
        }
        val precomputed = entry.precomputedFill
        val srcTextMask = entry.textMask
        if (srcTextMask != null && srcTextMask.size == roi.area &&
            (entry.hasPrecomputedFill || (precomputed != null && precomputed.size == roi.area))
        ) {
            val mappedMask = mapped(srcTextMask)
            val colors = IntArray(out.area)
            val compact = entry.precomputedCompactColors
            val dense = when {
                precomputed != null && precomputed.size == roi.area -> precomputed
                compact != null -> {
                    val bg = entry.backgroundColor
                    var cursor = 0
                    IntArray(roi.area) { k ->
                        if (srcTextMask[k].toInt() != 0) {
                            if (cursor < compact.size) compact[cursor++] else bg
                        } else 0
                    }
                }
                else -> null
            }
            val bg = entry.backgroundColor
            for (i in 0 until out.area) {
                if (i % 4096 == 0) check()
                if (mappedMask[i].toInt() != 0) {
                    val j = sourceIndices[i]
                    if (j in 0 until roi.area) {
                        colors[i] = dense?.get(j) ?: bg
                    }
                }
            }
            return EraseTargetPatch(out, colors, mappedMask)
        }
        val srcWriteMask = ErasePagePlanner.writeMask(entry, mode) ?: return null
        val mappedWriteMask = mapped(srcWriteMask)
        val pixels=IntArray(out.area)
        target.getPixels(pixels,0,out.width,out.left,out.top,out.width,out.height)
        val known=mapped(entry.safeBackground)
        // Fill samples come from the actual selected target base, including SR pixels.
        var r=0L;var g=0L;var b=0L;var count=0
        for(i in pixels.indices) {
            if(i%4096==0) check()
            if(known[i].toInt()!=0) { val p=pixels[i];r+=(p ushr 16)and 255;g+=(p ushr 8)and 255;b+=p and 255;count++ }
        }
        val bg = if (count > 0) {
            0xff000000.toInt() or ((r/count).toInt() shl 16) or ((g/count).toInt() shl 8) or (b/count).toInt()
        } else {
            entry.backgroundColor
        }
        val mapped=entry.copy(roi=out,sourcePixels=pixels,interior=mapped(entry.interior),
            protection=mapped(entry.protection),textMask=mappedWriteMask,
            solidMask=if(mode==EraserFactory.MODE_SOLID) mappedWriteMask else null,
            safeBackground=known,backgroundColor=bg)
        val fillResult = ErasePagePlanner.fillWithMask(mapped, mode, edgeConfig, check) ?: return null
        return EraseTargetPatch(out, fillResult.pixels, fillResult.writeMask)
    }

    fun commit(target:Bitmap,patch:EraseTargetPatch,check:()->Unit={}) {
        val roi=patch.roi;val row=IntArray(roi.width)
        for(y in 0 until roi.height) {
            check()
            val start=y*roi.width
            if((0 until roi.width).none { patch.mask[start+it].toInt()!=0 }) continue
            target.getPixels(row,0,roi.width,roi.left,roi.top+y,roi.width,1)
            for(x in row.indices) if(patch.mask[start+x].toInt()!=0) row[x]=patch.colors[start+x]
            target.setPixels(row,0,roi.width,roi.left,roi.top+y,roi.width,1)
        }
    }
}

/** Bounded process cache contains only geometry/pixels/masks, never a Bitmap or View. */
internal object ErasePlanCache {
    const val POLICY_VERSION=ErasePagePlanner.POLICY_VERSION
    private const val MAX_BYTES=16L*1024*1024
    private val plans=LinkedHashMap<String,ErasePagePlan>(8,.75f,true)
    private var bytes=0L
    private fun cost(p:ErasePagePlan):Long {
        val seen=java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any,Boolean>())
        fun array(a:ByteArray?)=if(a!=null && seen.add(a))a.size.toLong() else 0L
        fun result(r:BoundaryResult):Long=array(r.interior)+array(r.boundary)+array(r.enclosedText)+r.candidates.sumOf { result(it) }
        return p.entries.sumOf { e ->
            (if(e.sourcePixels!=null && seen.add(e.sourcePixels))e.sourcePixels.size*4L else 0L)+
                array(e.interior)+array(e.protection)+array(e.textMask)+array(e.solidMask)+array(e.safeBackground)
        }+p.boundaryPage.results.sumOf { result(it) }
    }
    @Synchronized fun get(key:String)=plans[key]
    @Synchronized fun put(key:String,plan:ErasePagePlan) {
        plans.remove(key)?.let { bytes-=cost(it) }
        val size=cost(plan);if(size>MAX_BYTES)return
        while(bytes+size>MAX_BYTES && plans.isNotEmpty()) {
            val it=plans.entries.iterator();val old=it.next();bytes-=cost(old.value);it.remove()
        }
        plans[key]=plan;bytes+=size
    }
}
