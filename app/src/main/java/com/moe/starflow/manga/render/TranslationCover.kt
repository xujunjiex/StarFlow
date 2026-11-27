package com.moe.starflow.manga.render

import android.graphics.Rect
import com.moe.starflow.manga.types.TranslatedBubble

/** Display-only fallback. It never authorizes an erase mask or changes the borrowed source. */
internal object TranslationCover {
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
