package com.moe.starflow.manga.merge

import android.graphics.Bitmap
import android.graphics.Rect
import com.moe.starflow.manga.engine.OcrExecution
import com.moe.starflow.manga.types.TextRegion
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A veto for geometric merges, never evidence authorizing erasure. Borrows the current page. */
internal class SourceMergeBarrier(private val source:Bitmap,private val regions:List<TextRegion>) {
    private val cache=HashMap<Long,Boolean>()
    private val textBounds=regions.map { it.quad.aabb }

    fun allows(a:Int,b:Int):Boolean {
        val key=(min(a,b).toLong() shl 32) or max(a,b).toLong()
        return cache.getOrPut(key) { !separated(regions[a].quad.aabb,regions[b].quad.aabb) }
    }

    private fun separated(a:Rect,b:Rect):Boolean {
        val overlapX=min(a.right,b.right)-max(a.left,b.left)
        val overlapY=min(a.bottom,b.bottom)-max(a.top,b.top)
        // Probe only the corridor outside both original text boxes. OCR ink and padding
        // cannot be used to invent a contour. A crossing on >=3/5 probes is a hard veto.
        val horizontal=overlapY>0 && (a.right<b.left || b.right<a.left)
        val vertical=overlapX>0 && (a.bottom<b.top || b.bottom<a.top)
        if(!horizontal && !vertical) {
            if(overlapX<0 && overlapY<0)return diagonalSeparator(a,b)
            return false
        }
        val start=if(horizontal) min(a.right,b.right) else min(a.bottom,b.bottom)
        val end=if(horizontal) max(a.left,b.left) else max(a.top,b.top)
        val low=if(horizontal) max(a.top,b.top) else max(a.left,b.left)
        val high=if(horizontal) min(a.bottom,b.bottom) else min(a.right,b.right)
        if(end-start<2)return false
        var crossings=0
        for(probe in 1..5) {
            OcrExecution.checkCancellation()
            val fixed=low+(high-low)*probe/6
            val values=ArrayList<Int>()
            var occluded=false
            for(p in start until end) {
                if(p%64==0)OcrExecution.checkCancellation()
                val x=if(horizontal)p else fixed; val y=if(horizontal)fixed else p
                if(x !in 0 until source.width || y !in 0 until source.height)return true
                // A third text member in this corridor makes a probe inconclusive.
                if(textBounds.any { it.contains(x,y) }) { occluded=true;break }
                val c=source.getPixel(x,y)
                values+=(((c ushr 16)and 255)*77+((c ushr 8)and 255)*150+(c and 255)*29) shr 8
            }
            if(occluded || values.size<2)continue
            if(crossing(values))crossings++
        }
        return crossings>=3
    }

    private fun diagonalSeparator(a:Rect,b:Rect):Boolean {
        val ax=if(a.right<b.left)a.right.toFloat() else a.left.toFloat()
        val bx=if(a.right<b.left)b.left.toFloat() else b.right.toFloat()
        val ay=if(a.bottom<b.top)a.bottom.toFloat() else a.top.toFloat()
        val by=if(a.bottom<b.top)b.top.toFloat() else b.bottom.toFloat()
        val dx=bx-ax;val dy=by-ay;val length=kotlin.math.hypot(dx,dy)
        val span=min(abs(dx),abs(dy))*.4f
        val steps=kotlin.math.ceil(length*2).toInt().coerceAtLeast(2)
        var crossings=0
        for(probe in -2..2) {
            val offset=span*probe/2f
            val values=ArrayList<Int>()
            var occluded=false
            for(step in 0..steps) {
                if(step%64==0)OcrExecution.checkCancellation()
                val x=kotlin.math.floor(ax+dx*step/steps-dy/length*offset).toInt()
                val y=kotlin.math.floor(ay+dy*step/steps+dx/length*offset).toInt()
                if(x !in 0 until source.width || y !in 0 until source.height)return true
                if(a.contains(x,y) || b.contains(x,y))continue
                if(textBounds.any { it!==a && it!==b && it.contains(x,y) }) { occluded=true;break }
                val c=source.getPixel(x,y)
                values+=(((c ushr 16)and 255)*77+((c ushr 8)and 255)*150+(c and 255)*29) shr 8
            }
            if(!occluded && values.size>=2 && crossing(values))crossings++
        }
        return crossings>=3
    }

    private fun crossing(values:List<Int>):Boolean {
        val sorted=values.sorted();val background=sorted[sorted.size/2]
        return values.indices.any { i -> abs(values[i]-background)>=48 &&
            ((i>0 && abs(values[i]-values[i-1])>=32) || (i+1<values.size && abs(values[i]-values[i+1])>=32)) }
    }
}
