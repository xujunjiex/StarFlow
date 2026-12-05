package com.moe.starflow.manga.render

import android.graphics.Path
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

    /**
     * 将未擦除气泡的原文遮罩几何写入 [target]：
     * 具备精确 4 顶点 OCR 四边形时直接写入旋转多边形，避免倾斜长条文本的 AABB 遮住大片背景与邻近气泡；
     * 缺失运行期几何时回退到 [Rect]。
     */
    fun addSourcePaths(
        target: Path,
        regions: List<TranslatedBubble>,
        indices: List<Int>,
        width: Int,
        height: Int,
    ) {
        val maxX = width.toFloat().coerceAtLeast(0f)
        val maxY = height.toFloat().coerceAtLeast(0f)
        for (index in indices) {
            val region = regions[index]
            val members = region.originalGeometry?.takeIf { it.isReliable }?.members
            if (members != null && members.isNotEmpty()) {
                for (member in members) {
                    val pts = member.points
                    if (pts.size == 8 && pts.all { it.isFinite() }) {
                        target.moveTo(pts[0].coerceIn(0f, maxX), pts[1].coerceIn(0f, maxY))
                        target.lineTo(pts[2].coerceIn(0f, maxX), pts[3].coerceIn(0f, maxY))
                        target.lineTo(pts[4].coerceIn(0f, maxX), pts[5].coerceIn(0f, maxY))
                        target.lineTo(pts[6].coerceIn(0f, maxX), pts[7].coerceIn(0f, maxY))
                        target.close()
                    }
                }
            } else {
                val rect = Rect(region.rect)
                if (rect.intersect(0, 0, width, height) && !rect.isEmpty) {
                    target.addRect(
                        rect.left.toFloat(),
                        rect.top.toFloat(),
                        rect.right.toFloat(),
                        rect.bottom.toFloat(),
                        Path.Direction.CW,
                    )
                }
            }
        }
    }
}
