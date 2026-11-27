package com.moe.starflow.manga.render

import android.graphics.Rect

/** Source-space placements for one composition; no bitmap or session resources are retained. */
internal object BubbleLayoutAllocation {
    /** Retain original reservations, including translations deferred to their local fallback. */
    fun obstaclesFor(index:Int,anchors:List<Rect>,reservations:List<Rect>,unowned:List<Rect>,deferred:Set<Int>):List<Rect> =
        unowned+anchors.indices.filter { it!=index }.flatMap {
            if(it in deferred)listOf(reservations[it]) else listOf(reservations[it],anchors[it])
        }

    /** Subdivide certified rectangles before measuring text; every result stays certified. */
    fun localCandidates(candidates:List<Rect>,obstacles:List<Rect>,centers:List<android.graphics.PointF>):List<Rect> {
        fun owns(r:Rect)=!r.isEmpty && centers.isNotEmpty() && centers.all {
            it.x>=r.left && it.x<r.right && it.y>=r.top && it.y<r.bottom
        }
        var local=candidates.filter(::owns)
        for(obstacle in obstacles) {
            local=local.flatMap { r ->
                if(!Rect.intersects(r,obstacle))listOf(r) else listOf(
                    Rect(r.left,r.top,minOf(r.right,obstacle.left),r.bottom),
                    Rect(maxOf(r.left,obstacle.right),r.top,r.right,r.bottom),
                    Rect(r.left,r.top,r.right,minOf(r.bottom,obstacle.top)),
                    Rect(r.left,maxOf(r.top,obstacle.bottom),r.right,r.bottom)).filter(::owns)
            }.distinct().sortedByDescending { it.width().toLong()*it.height() }.take(8)
        }
        return local
    }
    fun choose(anchors:List<Rect>,ranked:List<List<Rect>>,reservations:List<Rect> = anchors,
               unowned:List<Rect> = emptyList(),deferred:Set<Int> = emptySet(),occupied:(Int,Rect)->Rect={ _,r -> r }):List<Rect?> {
        val occupiedAnchors=anchors.mapIndexed(occupied)
        val obstacles=anchors.indices.map { i -> obstaclesFor(i,occupiedAnchors,reservations,unowned,deferred) }
        fun blocked(i:Int,rect:Rect):Boolean {
            val area=occupied(i,rect)
            return obstacles[i].any { Rect.intersects(area,it) }
        }
        // Candidates have already been measured by the renderer. Intersecting them afterwards
        // invalidates that font measurement and can turn a readable paragraph into a thin strip.
        fun local(i:Int):Rect = Rect(anchors[i])
        val result:MutableList<Rect?> = anchors.indices.map { i ->
            if(i in deferred)null else ranked[i].firstOrNull { candidate -> !blocked(i,candidate) }
                ?.let(::Rect) ?: local(i)
        }.toMutableList()
        // Evaluate simultaneously so the first group cannot monopolize a shared interior.
        val conflicts=anchors.indices.filter { i -> result[i]?.let { a ->
            anchors.indices.any { j -> i!=j && result[j]?.let { Rect.intersects(occupied(i,a),occupied(j,it)) }==true }
        }==true }
        conflicts.forEach { result[it]=local(it) }
        val refused=anchors.indices.filter { i -> result[i]?.let { a -> blocked(i,a) ||
            anchors.indices.any { j -> i!=j && result[j]?.let { Rect.intersects(occupied(i,a),occupied(j,it)) }==true }
        }==true }
        refused.forEach { result[it]=null }
        return result
    }

    fun mergeAllowed(sourceA:Rect,sourceB:Rect,layoutA:Rect,layoutB:Rect):Boolean =
        Rect.intersects(sourceA,sourceB) && Rect.intersects(layoutA,layoutB)

    fun rotatedBounds(rect:Rect,angle:Float,cx:Float,cy:Float):Rect {
        if(kotlin.math.abs(angle)<=.5f)return Rect(rect)
        val radians=Math.toRadians(angle.toDouble())
        val c=kotlin.math.cos(radians);val s=kotlin.math.sin(radians)
        val corners=listOf(rect.left to rect.top,rect.right to rect.top,rect.right to rect.bottom,rect.left to rect.bottom)
            .map { (x,y) -> cx+(x-cx)*c-(y-cy)*s to cy+(x-cx)*s+(y-cy)*c }
        return Rect(kotlin.math.floor(corners.minOf { it.first }).toInt(),kotlin.math.floor(corners.minOf { it.second }).toInt(),
            kotlin.math.ceil(corners.maxOf { it.first }).toInt(),kotlin.math.ceil(corners.maxOf { it.second }).toInt())
    }
}
