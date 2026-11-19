package com.moe.starflow.manga.debug

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.moe.starflow.manga.engine.BubblePopDetectResult
import com.moe.starflow.manga.engine.BubblePopMaskDetector
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.manga.types.TextRegionGroup
import com.moe.starflow.manga.types.TranslatedBubble
import java.util.Locale

internal data class BoundaryDebugFrame(val source: Bitmap, val page: BoundaryPage, val erasePlan: ErasePagePlan? = null)
internal data class BoundaryDebugOptions(val selectedGroup: Int? = null, val showRejected: Boolean = false)

internal data class DebugBoundaryAnalysis(
    val page: BoundaryPage?,
    val erasePlan: ErasePagePlan?,
    val usingModel: Boolean,
    val methodLabel: String,
    val statusLabel: String,
    val eraseConfigSummary: String
)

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

    const val METHOD_MODEL = "BubblePop 模型"
    const val METHOD_ALGO = "纯算法"

    fun describeEraseConfig(prefs: SharedPreferences): String {
        val eraseEnabled = EraserFactory.isEraseEnabled(prefs)
        val fillMode = EraserFactory.fillModeFromPrefs(prefs)
        val fillLabel = if (fillMode == EraserFactory.MODE_SOLID) "快速填充" else "精细填充"
        val useModel = EraserFactory.isBubbleMaskModelEnabled(prefs)
        val rawModel = EraserFactory.rawBubbleMaskModelPref(prefs)
        return when {
            !eraseEnabled && rawModel -> "原文擦除=关($fillLabel) | 气泡识别=纯算法(调试默认，BubblePop开关已保存但总开关关闭)"
            !eraseEnabled -> "原文擦除=关($fillLabel) | 气泡识别=纯算法(仅调试)"
            useModel -> "原文擦除=开($fillLabel) | 气泡识别=$METHOD_MODEL"
            else -> "原文擦除=开($fillLabel) | 气泡识别=$METHOD_ALGO"
        }
    }

    /** 根据设置严格选择 BubblePop 模型或纯算法生成调试气泡边界与擦除计划；模型失败时绝不回退纯算法。 */
    fun analyzePageForDebug(
        context: Context,
        source: Bitmap,
        groups: List<BoundaryGroup>,
        regions: List<TranslatedBubble>,
        prefs: SharedPreferences,
        read: (BoundaryRoi) -> IntArray = { roi ->
            IntArray(roi.area).also { source.getPixels(it, 0, roi.width, roi.left, roi.top, roi.width, roi.height) }
        },
        check: () -> Unit = {}
    ): DebugBoundaryAnalysis {
        val configLine = describeEraseConfig(prefs)
        if (EraserFactory.isBubbleMaskModelEnabled(prefs)) {
            return when (val detectResult = BubblePopMaskDetector.detect(context, source, check)) {
                is BubblePopDetectResult.Success -> {
                    val page = BubblePopBoundaryAdapter.build(
                        width = source.width,
                        height = source.height,
                        regions = regions,
                        maskPage = detectResult.page,
                        check = check
                    )
                    val plan = ErasePagePlanner.planFromBoundary(
                        width = source.width,
                        height = source.height,
                        regions = regions,
                        page = page,
                        read = read,
                        check = check
                    )
                    val status = "成功(${detectResult.page.version})"
                    DebugBoundaryAnalysis(
                        page = page,
                        erasePlan = plan,
                        usingModel = true,
                        methodLabel = METHOD_MODEL,
                        statusLabel = status,
                        eraseConfigSummary = "$configLine | 状态=$status"
                    )
                }
                is BubblePopDetectResult.Unavailable -> DebugBoundaryAnalysis(
                    page = null,
                    erasePlan = null,
                    usingModel = true,
                    methodLabel = METHOD_MODEL,
                    statusLabel = "未下载或不可用（未回退纯算法）",
                    eraseConfigSummary = "$configLine | 状态=未下载或不可用（未回退纯算法）"
                )
                is BubblePopDetectResult.Empty -> DebugBoundaryAnalysis(
                    page = null,
                    erasePlan = null,
                    usingModel = true,
                    methodLabel = METHOD_MODEL,
                    statusLabel = "整页无可用掩膜（未回退纯算法）",
                    eraseConfigSummary = "$configLine | 状态=整页无可用掩膜（未回退纯算法）"
                )
                is BubblePopDetectResult.Failed -> {
                    val reason = detectResult.error.message ?: detectResult.error.javaClass.simpleName
                    DebugBoundaryAnalysis(
                        page = null,
                        erasePlan = null,
                        usingModel = true,
                        methodLabel = METHOD_MODEL,
                        statusLabel = "推理失败: $reason（未回退纯算法）",
                        eraseConfigSummary = "$configLine | 状态=推理失败:$reason（未回退纯算法）"
                    )
                }
            }
        }
        val page = BubbleBoundaryAnalyzer.analyzePage(source.width, source.height, groups, read, check)
        val plan = ErasePagePlanner.planFromBoundary(source.width, source.height, regions, page, read, check)
        return DebugBoundaryAnalysis(
            page = page,
            erasePlan = plan,
            usingModel = false,
            methodLabel = METHOD_ALGO,
            statusLabel = BoundaryPolicy.VERSION,
            eraseConfigSummary = "$configLine | 算法版本=${BoundaryPolicy.VERSION}"
        )
    }

    fun summary(page: BoundaryPage, methodLabel: String = METHOD_ALGO): String = "[$methodLabel] ${BoundaryPolicy.VERSION} groups=${page.results.size} " +
        "regions=${page.regions().size} " +
        BoundaryConfidence.entries.joinToString(" ") { level -> "$level=${page.results.count { it.confidence == level }}" } +
        " analyze=${ms(page.elapsedNanos)}ms pixels=${page.analyzedPixels} peakRoi=${page.peakRoiPixels}"

    fun details(page: BoundaryPage, methodLabel: String = METHOD_ALGO): List<String> = listOf(summary(page, methodLabel)) + page.results.map {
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
