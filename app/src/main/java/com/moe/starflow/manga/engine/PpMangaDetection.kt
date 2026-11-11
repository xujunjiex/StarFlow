package com.moe.starflow.manga.engine

import android.graphics.Bitmap
import com.moe.starflow.utils.LogCollector
import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.GeometryFactory
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Page-scoped detection orchestration; caller retains the source and the OCR lock. */
internal object PpMangaDetection {
    data class Tile(val left: Int,val top: Int,val right: Int,val bottom: Int)
    data class Pass(
        val boxes: List<FloatArray>,val scores: List<Float>,
        val discarded: List<FloatArray> = emptyList(),val discardedScores: List<Float> = emptyList(),
        val reasons: List<String> = emptyList(),val fragments: List<Fragment> = emptyList()
    )
    data class Fragment(val box: FloatArray,val score: Float,val cuts: Int)
    private const val MAX_TILES = 32
    private const val DUPLICATE_COVERAGE = .7
    private const val TILE_EDGE_MARGIN = 2f
    private const val MAX_DUPLICATE_WIDTH_RATIO = 1.8
    private const val LEFT = 1
    private const val TOP = 2
    private const val RIGHT = 4
    private const val BOTTOM = 8

    private val factory=GeometryFactory()
    private fun polygon(box: FloatArray)=factory.createPolygon((0..4).map { i ->
        val j=i%4; Coordinate(box[2*j].toDouble(),box[2*j+1].toDouble()) }.toTypedArray())
    private fun comparable(a: FloatArray,b: FloatArray): Boolean {
        fun shortSide(q: FloatArray)=min(kotlin.math.hypot(q[2]-q[0],q[3]-q[1]),kotlin.math.hypot(q[6]-q[0],q[7]-q[1]))
        val small=min(shortSide(a),shortSide(b));val large=max(shortSide(a),shortSide(b))
        val ax=a[2]-a[0];val ay=a[3]-a[1];val bx=b[2]-b[0];val by=b[3]-b[1]
        val norm=kotlin.math.hypot(ax,ay)*kotlin.math.hypot(bx,by)
        return small>0 && large/small<=MAX_DUPLICATE_WIDTH_RATIO && norm>0 && abs(ax*bx+ay*by)/norm>.94f
    }

    fun filterLargeBoxes(page: Pass,width: Int,height: Int,enabled: Boolean,ratio: Float,minSize: Int): Pass {
        if(!enabled) return page
        val keep=page.boxes.indices.filter { i ->
            PPOcrDetGeometry.filterDetRes(listOf(page.boxes[i]),listOf(page.scores[i]),height,width,minSize,true,ratio).boxes.isNotEmpty()
        }
        val rejected=page.boxes.indices.filter { it !in keep }
        return page.copy(boxes=keep.map { page.boxes[it] },scores=keep.map { page.scores[it] },
            discarded=page.discarded+rejected.map { page.boxes[it] },
            discardedScores=page.discardedScores+rejected.map { page.scores[it] },
            reasons=page.reasons+rejected.map { "page large-box ratio > $ratio" })
    }

    /** Join only overlapping fragments on the same line with complementary crop cuts. */
    private fun stitch(fragments: List<Fragment>): List<Fragment> {
        val pending=fragments.toMutableList()
        var changed=true
        fun bounds(q: FloatArray)=floatArrayOf((0..3).minOf { q[2*it] },(0..3).minOf { q[2*it+1] },
            (0..3).maxOf { q[2*it] },(0..3).maxOf { q[2*it+1] })
        while(changed) {
            changed=false
            outer@ for(i in pending.indices) for(j in i+1 until pending.size) {
                OcrExecution.checkCancellation()
                val a=pending[i];val b=pending[j]
                val complementary=((a.cuts and RIGHT != 0 && b.cuts and LEFT != 0) ||
                    (a.cuts and LEFT != 0 && b.cuts and RIGHT != 0) ||
                    (a.cuts and BOTTOM != 0 && b.cuts and TOP != 0) ||
                    (a.cuts and TOP != 0 && b.cuts and BOTTOM != 0))
                if(!complementary || !comparable(a.box,b.box)) continue
                // Similar parallel columns may overlap after unclip; their centers must still
                // align across the short axis before fragments can represent the same line.
                val q=a.box
                val topLength=kotlin.math.hypot(q[2]-q[0],q[3]-q[1]);val leftLength=kotlin.math.hypot(q[6]-q[0],q[7]-q[1])
                val end=if(topLength<leftLength) 2 else 6
                val sx=q[end]-q[0];val sy=q[end+1]-q[1];val length=min(topLength,leftLength)
                val cx=(0..3).sumOf { (a.box[2*it]-b.box[2*it]).toDouble() }/4
                val cy=(0..3).sumOf { (a.box[2*it+1]-b.box[2*it+1]).toDouble() }/4
                if(abs(cx*sx+cy*sy)/length>length*.35) continue
                val pa=polygon(a.box);val pb=polygon(b.box)
                // The common seam is fixed in pixels; a long line can span many tiles.
                // Require two character widths of shared evidence, bounded for short pieces.
                val requiredOverlap=min(2.0*length*length,min(pa.area,pb.area)*.25)
                if(!pa.isValid || !pb.isValid || !pa.envelopeInternal.intersects(pb.envelopeInternal) ||
                    pa.intersection(pb).area<requiredOverlap) continue
                val points=(a.box.toList()+b.box.toList()).chunked(2).map { android.graphics.Point(it[0].roundToInt(),it[1].roundToInt()) }
                val p=PPOcrDetGeometry.getMiniBoxes(points).points ?: continue
                val box=FloatArray(8) { if(it%2==0) p[it/2].x.toFloat() else p[it/2].y.toFloat() }
                val ba=bounds(a.box);val bb=bounds(b.box)
                var cuts=0
                for(k in 0..3) {
                    val bit=1 shl k
                    val equal=abs(ba[k]-bb[k])<=TILE_EDGE_MARGIN
                    val cut=if(equal) a.cuts and bit != 0 && b.cuts and bit != 0
                        else if((k<2 && ba[k]<bb[k]) || (k>=2 && ba[k]>bb[k])) a.cuts and bit != 0 else b.cuts and bit != 0
                    if(cut) cuts=cuts or bit
                }
                pending[i]=Fragment(box,min(a.score,b.score),cuts);pending.removeAt(j)
                changed=true;break@outer
            }
        }
        return pending
    }

    /** Deterministic coverage; extreme pages trade resolution for a bounded number of passes. */
    fun tiles(width: Int,height: Int,limit: Int): List<Tile> {
        require(width>0 && height>0)
        var side=limit.coerceIn(640,2048)
        fun starts(length: Int): List<Int> {
            if(length<=side) return listOf(0)
            val step=side-min(side/4,256)
            val count=(length-side+step-1L)/step+1
            if(count>MAX_TILES) return emptyList()
            return (0 until count.toInt()).map { min(it.toLong()*step,(length-side).toLong()).toInt() }
        }
        while(true) {
            OcrExecution.checkCancellation()
            val xs=starts(width);val ys=starts(height)
            if(xs.isNotEmpty() && ys.isNotEmpty() && xs.size*ys.size<=MAX_TILES)
                return ys.flatMap { y -> xs.map { x -> Tile(x,y,min(width,x+side),min(height,y+side)) } }
            side += max(32,side/8)
        }
    }

    /** Polygon overlap avoids suppressing nearby columns just because their AABBs intersect. */
    fun merge(passes: List<Pass>,pageFilter: (Pass)->Pass = { it }): Pass {
        data class Candidate(val box: FloatArray,val score: Float) {
            val polygon=polygon(box)
        }
        val stitched=stitch(passes.flatMap { it.fragments })
        // Preserve existing overview geometry/crops; only supplemental detections are deduplicated.
        val overview=pageFilter(passes.first())
        val kept=overview.boxes.mapIndexed { i,b -> Candidate(b,overview.scores[i]) }.toMutableList()
        val additional=passes.drop(1).flatMap { pass -> pass.boxes.mapIndexed { i,b -> Candidate(b,pass.scores[i]) } }+
            stitched.filter { it.cuts==0 }.map { Candidate(it.box,it.score) }
        val eligible=pageFilter(Pass(additional.map { it.box },additional.map { it.score }))
        val candidates=eligible.boxes.mapIndexed { i,b -> Candidate(b,eligible.scores[i]) }
        for(candidate in candidates.sortedByDescending { it.polygon.area }) {
            OcrExecution.checkCancellation()
            if(!candidate.polygon.isValid || candidate.polygon.area<=0) continue
            val duplicate=kept.any { prior ->
                if(!prior.polygon.envelopeInternal.intersects(candidate.polygon.envelopeInternal)) false
                else {
                    // A skewed box on another line must not be swallowed by a broad candidate.
                    comparable(candidate.box,prior.box) &&
                        prior.polygon.intersection(candidate.polygon).area/min(prior.polygon.area,candidate.polygon.area)>=DUPLICATE_COVERAGE
                }
            }
            if(!duplicate) kept+=candidate
        }
        val unresolved=stitched.filter { it.cuts!=0 }
        return Pass(kept.map { it.box },kept.map { it.score },overview.discarded+passes.drop(1).flatMap { it.discarded }+eligible.discarded+unresolved.map { it.box },
            overview.discardedScores+passes.drop(1).flatMap { it.discardedScores }+eligible.discardedScores+unresolved.map { it.score },
            overview.reasons+passes.drop(1).flatMap { it.reasons }+eligible.reasons+unresolved.map { "tile boundary unresolved" })
    }

    fun run(source: Bitmap,limit: Int,manga: Boolean,pageFilter: (Pass)->Pass = { it },detect: (Bitmap)->Pass): Pass {
        OcrExecution.checkCancellation()
        val overview=detect(source)
        if(!manga || max(source.width,source.height)<=limit.coerceAtLeast(1)) return pageFilter(overview)
        val plan=tiles(source.width,source.height,limit)
        val passes=mutableListOf(overview)
        for(tile in plan) {
            OcrExecution.checkCancellation()
            val crop=Bitmap.createBitmap(source,tile.left,tile.top,tile.right-tile.left,tile.bottom-tile.top)
            try {
                val result=detect(crop)
                OcrExecution.checkCancellation()
                fun mapped(box: FloatArray)=FloatArray(8) { box[it]+if(it%2==0) tile.left else tile.top }
                val fragments=mutableListOf<Fragment>()
                val keep=result.boxes.indices.filter { i ->
                    val b=result.boxes[i]
                    val xs=(0..3).map { b[2*it] };val ys=(0..3).map { b[2*it+1] }
                    var cuts=0
                    if(tile.left>0 && xs.min()<=TILE_EDGE_MARGIN) cuts=cuts or LEFT
                    if(tile.top>0 && ys.min()<=TILE_EDGE_MARGIN) cuts=cuts or TOP
                    if(tile.right<source.width && xs.max()>=crop.width-1-TILE_EDGE_MARGIN) cuts=cuts or RIGHT
                    if(tile.bottom<source.height && ys.max()>=crop.height-1-TILE_EDGE_MARGIN) cuts=cuts or BOTTOM
                    if(cuts!=0) fragments+=Fragment(mapped(b),result.scores[i],cuts)
                    cuts==0
                }
                passes+=Pass(keep.map { mapped(result.boxes[it]) },keep.map { result.scores[it] },
                    result.discarded.map(::mapped),result.discardedScores,result.reasons,fragments)
            } finally { if(crop!==source) crop.recycle() }
        }
        val merged=merge(passes,pageFilter)
        val sorted=PPOcrDetGeometry.sortDetCandidates(merged.boxes,merged.scores,PPOcrDetGeometry.verticalScanFlowIsLr)
        LogCollector.d("PpMangaDetection","page=${source.width}x${source.height} limit=$limit overview=${overview.boxes.size} tiles=${plan.size} merged=${sorted.boxes.size}")
        return merged.copy(boxes=sorted.boxes,scores=sorted.scores)
    }
}
