package com.moe.starflow.manga.render.erase

import android.graphics.Bitmap

/** Borrowed clean source. Creator keeps it alive until render exits; renderer never recycles it. */
class EraseRenderContext internal constructor(
    val source: Bitmap,
    val complete: Boolean = true,
    val check: () -> Unit = {},
    internal val precomputedPlan: ErasePagePlan? = null
) {
    constructor(
        source: Bitmap,
        complete: Boolean = true,
        check: () -> Unit = {}
    ) : this(source, complete, check, null)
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
    fun prepare(entry: ErasePlanEntry, target: Bitmap, sourceWidth: Int, sourceHeight: Int,
                mode: Int, check: () -> Unit = {}): EraseTargetPatch? {
        if(!entry.accepted || sourceWidth<=0 || sourceHeight<=0) return null
        val roi=entry.roi ?: return null
        val sx=target.width.toDouble()/sourceWidth; val sy=target.height.toDouble()/sourceHeight
        val out=BoundaryRoi(kotlin.math.floor(roi.left*sx).toInt().coerceIn(0,target.width),
            kotlin.math.floor(roi.top*sy).toInt().coerceIn(0,target.height),
            kotlin.math.ceil(roi.right*sx).toInt().coerceIn(0,target.width),
            kotlin.math.ceil(roi.bottom*sy).toInt().coerceIn(0,target.height))
        if(out.longArea<=0 || out.longArea>6_000_000L) return null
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
        if (precomputed != null && srcTextMask != null && precomputed.size == roi.area && srcTextMask.size == roi.area) {
            val mappedMask = mapped(srcTextMask)
            val colors = IntArray(out.area)
            for (i in 0 until out.area) {
                if (i % 4096 == 0) check()
                if (mappedMask[i].toInt() != 0) {
                    val j = sourceIndices[i]
                    if (j in 0 until precomputed.size) {
                        colors[i] = precomputed[j]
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
        val colors=ErasePagePlanner.fill(mapped,mode,check) ?: return null
        return EraseTargetPatch(out,colors,mappedWriteMask)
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
