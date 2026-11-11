package com.moe.starflow.manga.debug

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.manga.types.TextRegionGroup
import java.util.Locale

internal data class BoundaryDebugFrame(val source: Bitmap, val page: BoundaryPage, val erasePlan: ErasePagePlan? = null)
internal data class BoundaryDebugOptions(val selectedGroup: Int? = null, val showRejected: Boolean = false)

internal object BubbleBoundaryDebugOverlay {
    const val KEY_ENABLED = "Manga_Bubble_Boundary_Debug"

    fun groups(regions: List<TextRegionGroup>): List<BoundaryGroup> = regions.mapIndexed { i, group ->
        BoundaryGroup(i, group.members.map { member ->
            BoundaryQuad(FloatArray(8) { j -> if (j % 2 == 0) member.quad.pts[j / 2].x else member.quad.pts[j / 2].y })
        }, group.fontSize, group.direction.name, group.memberIndices.toList())
    }

    /** Changes a private copy only. Geometry already belongs to the source page, including tilted quads. */
    fun render(source: Bitmap, page: BoundaryPage, layer: BoundaryDebugLayer,
               options: BoundaryDebugOptions = BoundaryDebugOptions(), check: () -> Unit): Bitmap =
        render(source,page,layer,options,null,check)

    fun render(source: Bitmap, page: BoundaryPage, layer: BoundaryDebugLayer,
               options: BoundaryDebugOptions, plan: ErasePagePlan?, check: () -> Unit): Bitmap {
        val output = source.copy(Bitmap.Config.ARGB_8888, true)
        try {
            check()
            if(layer == BoundaryDebugLayer.ORIGINAL) return output
            if(layer == BoundaryDebugLayer.TEXT_MASK) {
                for(entry in plan?.entries.orEmpty()) {
                    check()
                    if(!entry.accepted || (options.selectedGroup != null && entry.regionIndex != options.selectedGroup)) continue
                    val roi=entry.roi ?: continue
                    val mask=entry.textMask ?: continue
                    val pixels=IntArray(roi.area)
                    output.getPixels(pixels,0,roi.width,roi.left,roi.top,roi.width,roi.height)
                    for(i in pixels.indices) {
                        if(i%4096==0) check()
                        if(mask[i].toInt()!=0) pixels[i]=tint(pixels[i],0xff20b0,190)
                    }
                    output.setPixels(pixels,0,roi.width,roi.left,roi.top,roi.width,roi.height)
                }
                check(); return output
            }
            for (result in page.regions(options.selectedGroup)) {
                check()
                if (options.selectedGroup != null && result.group.id != options.selectedGroup) continue
                val roi = result.roi ?: continue
                if (result.confidence == BoundaryConfidence.LOW || layer == BoundaryDebugLayer.GEOMETRY) continue
                val pixels = IntArray(roi.area)
                output.getPixels(pixels, 0, roi.width, roi.left, roi.top, roi.width, roi.height)
                for (i in pixels.indices) {
                    if (i % 4096 == 0) check()
                    if ((layer == BoundaryDebugLayer.ALL || layer == BoundaryDebugLayer.INTERIOR) && result.interior!![i].toInt() != 0)
                        pixels[i] = tint(pixels[i], 0x00ff00, 64)
                    if ((layer == BoundaryDebugLayer.ALL || layer == BoundaryDebugLayer.BOUNDARY) && result.boundary!![i].toInt() != 0)
                        pixels[i] = tint(pixels[i], 0x2080ff, 144)
                }
                output.setPixels(pixels, 0, roi.width, roi.left, roi.top, roi.width, roi.height)
            }
            val canvas = Canvas(output)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
            for (result in page.results) {
                check()
                if (options.selectedGroup != null && result.group.id != options.selectedGroup) continue
                val rejected = result.confidence == BoundaryConfidence.LOW
                if (rejected && !options.showRejected && options.selectedGroup == null) continue
                val roi = result.roi ?: continue
                if (options.selectedGroup != null) {
                    paint.color = Color.YELLOW
                    paint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(8f, 6f), 0f)
                    canvas.drawRect(roi.left.toFloat(), roi.top.toFloat(), roi.right.toFloat(), roi.bottom.toFloat(), paint)
                    paint.pathEffect = null
                }
                if (layer == BoundaryDebugLayer.GEOMETRY || rejected || options.selectedGroup != null) {
                    for (member in result.group.members) {
                        val supported = !rejected || result.candidates.any { candidate ->
                            candidate.group.members.any { it.points.contentEquals(member.points) }
                        }
                        paint.color = if (supported) Color.rgb(0, 165, 190) else Color.rgb(205, 78, 66)
                        for (i in 0..3) {
                            val j = (i + 1) % 4; val p = member.points
                            canvas.drawLine(p[2 * i], p[2 * i + 1], p[2 * j], p[2 * j + 1], paint)
                        }
                    }
                }
                val p = result.group.members.firstOrNull()?.points ?: continue
                paint.style = Paint.Style.FILL
                paint.color = when {
                    !rejected -> Color.rgb(0,120,90)
                    result.candidates.isNotEmpty() -> Color.rgb(185,110,10)
                    else -> Color.rgb(205,78,66)
                }
                paint.textSize = 16f; paint.setShadowLayer(2f,0f,0f,Color.WHITE)
                canvas.drawText("${result.group.id + 1}", p[0], maxOf(16f,p[1]-3f), paint)
                paint.clearShadowLayer()
                paint.style = Paint.Style.STROKE
            }
            check()
            return output
        } catch (e: Throwable) { output.recycle(); throw e }
    }

    fun summary(page: BoundaryPage): String = "${BoundaryPolicy.VERSION} groups=${page.results.size} " +
        "regions=${page.regions().size} " +
        BoundaryConfidence.entries.joinToString(" ") { level -> "$level=${page.results.count { it.confidence == level }}" } +
        " analyze=${ms(page.elapsedNanos)}ms pixels=${page.analyzedPixels} peakRoi=${page.peakRoiPixels}"

    fun details(page: BoundaryPage): List<String> = listOf(summary(page)) + page.results.map {
        "#${it.group.id+1} members=${it.group.memberIndices} ${it.confidence}/${it.reason} ${ms(it.elapsedNanos)}ms " +
            "coverage=${fmt(it.metrics.textCoverage)} edge=${fmt(it.metrics.edgeSupport)} spread=${fmt(it.metrics.colorSpread)} compact=${fmt(it.metrics.compactness)} candidates=${it.candidates.size}"
    }
    private fun fmt(v: Float) = String.format(Locale.ROOT, "%.2f", v)
    private fun ms(n: Long) = String.format(Locale.ROOT, "%.1f", n / 1_000_000.0)
    private fun tint(p: Int, c: Int, alpha: Int): Int {
        var out = p and (0xff shl 24)
        for (shift in intArrayOf(0, 8, 16)) {
            val value = (((p ushr shift) and 255) * (255 - alpha) + ((c ushr shift) and 255) * alpha) / 255
            out = out or (value shl shift)
        }
        return out
    }
}
