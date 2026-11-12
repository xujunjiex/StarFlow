package com.moe.starflow.manga.render

import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.manga.render.erase.EraseReadability
import com.moe.starflow.manga.types.TranslatedBubble

/** Display-only fallback. It never authorizes an erase mask or changes the borrowed source. */
internal object TranslationCover {
    fun place(desired:List<Rect>,movable:List<Boolean>,reservations:List<Rect>,width:Int,height:Int,
              unowned:List<Rect> = emptyList(),check:()->Unit={}):List<Rect> {
        val placed=desired.map(::Rect).toMutableList()
        val assigned=BooleanArray(desired.size) { !movable[it] }
        for(i in desired.indices) {
            check()
            if(!movable[i])continue
            val original=desired[i];val w=original.width();val h=original.height()
            if(w<=0 || h<=0 || w>width || h>height) { assigned[i]=true;continue }
            val others=placed.indices.filter { it!=i && assigned[it] }.map { placed[it] }
            val reserved=reservations.indices.filter { it!=i }.map { reservations[it] }+unowned
            fun free(r:Rect,protectSource:Boolean)=r.left>=0 && r.top>=0 && r.right<=width && r.bottom<=height &&
                others.none { Rect.intersects(r,it) } && unowned.none { Rect.intersects(r,it) } &&
                (!protectSource || reserved.none { Rect.intersects(r,it) })
            if(free(original,true)) { assigned[i]=true;continue }
            val obstacles=others+reserved
            val xs=linkedSetOf(original.left.coerceIn(0,width-w),0,width-w)
            val ys=linkedSetOf(original.top.coerceIn(0,height-h),0,height-h)
            obstacles.forEach { r ->
                xs+=(r.left-w-1).coerceIn(0,width-w);xs+=(r.right+1).coerceIn(0,width-w)
                ys+=(r.top-h-1).coerceIn(0,height-h);ys+=(r.bottom+1).coerceIn(0,height-h)
            }
            fun nearest(protectSource:Boolean):Rect? {
                var best:Rect?=null;var distance=Long.MAX_VALUE;var n=0
                for(y in ys)for(x in xs) {
                    if(n++%128==0)check()
                    val dx=x.toLong()-original.left;val dy=y.toLong()-original.top
                    val d=dx*dx+dy*dy
                    if(d>=distance)continue
                    val candidate=Rect(x,y,x+w,y+h)
                    if(free(candidate,protectSource)) { best=candidate;distance=d }
                }
                return best
            }
            // Display has priority over retaining unused layout reservations. Never remove text
            // when an oversized manual layout or a densely packed page has no free position.
            placed[i]=nearest(true) ?: nearest(false) ?: Rect(original)
            assigned[i]=true
        }
        return placed
    }

    fun background(textColor:Int,configured:Int):Int {
        val opaque=configured or Color.BLACK
        if(EraseReadability.contrast(textColor,opaque)>=4.5)return opaque
        return listOf(Color.WHITE,Color.BLACK).maxBy { EraseReadability.contrast(textColor,it) }
    }

    fun sourceRects(regions:List<TranslatedBubble>,indices:List<Int>,width:Int,height:Int):List<Rect> =
        indices.flatMap { index ->
            val region=regions[index]
            val members=region.originalGeometry?.takeIf { it.isReliable }?.members
            if(members==null)listOf(Rect(region.rect)) else members.map { member ->
                val xs=member.points.filterIndexed { i,_ -> i%2==0 }
                val ys=member.points.filterIndexed { i,_ -> i%2==1 }
                Rect(kotlin.math.floor(xs.min()).toInt(),kotlin.math.floor(ys.min()).toInt(),
                    kotlin.math.ceil(xs.max()).toInt(),kotlin.math.ceil(ys.max()).toInt())
            }
        }.mapNotNull { rect -> rect.takeIf { it.intersect(0,0,width,height) && !it.isEmpty } }
}
