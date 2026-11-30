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
import com.moe.starflow.manga.types.OcrResult
import com.moe.starflow.manga.types.OcrSourceGeometry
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
    val eraseConfigSummary: String,
    val bubbleMs: Long = 0L,
    val planMs: Long = 0L
)

internal object BubbleBoundaryDebugOverlay {
    const val KEY_ENABLED = "Manga_Bubble_Boundary_Debug"

    fun groups(regions: List<TextRegionGroup>): List<BoundaryGroup> = regions.mapIndexed { i, group ->
        BoundaryGroup(i, group.members.map { member ->
            BoundaryQuad(FloatArray(8) { j -> if (j % 2 == 0) member.quad.pts[j / 2].x else member.quad.pts[j / 2].y })
        }, group.fontSize, group.direction.name, group.memberIndices.toList())
    }

    /** Changes a private copy only. Geometry already belongs to the source page, including tilted quads. */
    fun render(source: Bitmap, page: BoundaryPage, layers: BoundaryDebugLayers,
               options: BoundaryDebugOptions = BoundaryDebugOptions(), check: () -> Unit): Bitmap =
        render(source, page, layers, options, null, EraserFactory.MODE_MASK, EraseEdgeConfig.NONE, check)

    fun render(source: Bitmap, page: BoundaryPage, layers: BoundaryDebugLayers,
               options: BoundaryDebugOptions, plan: ErasePagePlan?, check: () -> Unit): Bitmap =
        render(source, page, layers, options, plan, EraserFactory.MODE_MASK, EraseEdgeConfig.NONE, check)

    fun render(source: Bitmap, page: BoundaryPage, layers: BoundaryDebugLayers,
               options: BoundaryDebugOptions, plan: ErasePagePlan?,
               fillMode: Int, edgeConfig: EraseEdgeConfig, check: () -> Unit): Bitmap {
        val output = source.copy(Bitmap.Config.ARGB_8888, true)
        try {
            check()
            // 擦除预览是独立视图：先写真实填充像素，然后直接返回，不叠任何标记。
            if (layers.erasePreview) {
                applyErasePreview(output, plan, options, fillMode, edgeConfig, check)
                check(); return output
            }
            if (!layers.anyMarker) { check(); return output }
            if (layers.interior || layers.protection) {
                applyBoundaryTint(output, page, layers, options, check)
            }
            if (layers.textMask) {
                applyTextMask(output, plan, options, fillMode, edgeConfig, check)
            }
            drawMarkers(output, page, layers, options, check)
            check()
            return output
        } catch (e: Throwable) { output.recycle(); throw e }
    }

    private fun applyErasePreview(output: Bitmap, plan: ErasePagePlan?, options: BoundaryDebugOptions,
                                  fillMode: Int, edgeConfig: EraseEdgeConfig, check: () -> Unit) {
        val outW = output.width
        val outH = output.height
        val outPixels = IntArray(outW * outH)
        output.getPixels(outPixels, 0, outW, 0, 0, outW, outH)
        val effectiveMode = if (fillMode == EraserFactory.MODE_SOLID) EraserFactory.MODE_SOLID else EraserFactory.MODE_MASK
        val cfg = edgeConfig.coerced
        for (entry in plan?.entries.orEmpty()) {
            check()
            if (!entry.accepted || (options.selectedGroup != null && entry.regionIndex != options.selectedGroup)) continue
            val roi = entry.roi ?: continue
            val filled = ErasePagePlanner.fillWithMask(entry, effectiveMode, cfg, check) ?: continue
            val x0 = maxOf(0, roi.left); val y0 = maxOf(0, roi.top)
            val x1 = minOf(outW, roi.right); val y1 = minOf(outH, roi.bottom)
            if (x0 >= x1 || y0 >= y1) continue
            for (py in y0 until y1) {
                if ((py - y0) and 63 == 0) check()
                val maskRow = (py - roi.top) * roi.width - roi.left
                val outRow = py * outW
                for (px in x0 until x1) {
                    val mIdx = maskRow + px
                    if (filled.writeMask[mIdx].toInt() != 0) {
                        outPixels[outRow + px] = filled.pixels[mIdx]
                    }
                }
            }
        }
        output.setPixels(outPixels, 0, outW, 0, 0, outW, outH)
    }

    private fun applyBoundaryTint(output: Bitmap, page: BoundaryPage, layers: BoundaryDebugLayers,
                                  options: BoundaryDebugOptions, check: () -> Unit) {
        val outW = output.width
        val outH = output.height
        val flags = ByteArray(outW * outH)
        var minX = outW; var minY = outH; var maxX = 0; var maxY = 0
        for (result in page.regions(options.selectedGroup)) {
            check()
            if (options.selectedGroup != null && result.group.id != options.selectedGroup) continue
            val roi = result.roi ?: continue
            if (result.confidence == BoundaryConfidence.LOW) continue
            val x0 = maxOf(0, roi.left); val y0 = maxOf(0, roi.top)
            val x1 = minOf(outW, roi.right); val y1 = minOf(outH, roi.bottom)
            if (x0 >= x1 || y0 >= y1) continue
            val interior = result.interior
            val boundary = result.boundary
            for (py in y0 until y1) {
                if ((py - y0) and 63 == 0) check()
                val maskRow = (py - roi.top) * roi.width - roi.left
                val outRow = py * outW
                for (px in x0 until x1) {
                    val mIdx = maskRow + px
                    var bit = 0
                    // 内部位始终记录：保护带外沿要靠它区分内沿/外沿；绿色填充仍只在 interior 开启时应用。
                    if (interior != null && interior[mIdx].toInt() != 0) bit = bit or 1
                    if (layers.protection && boundary != null && boundary[mIdx].toInt() != 0) bit = bit or 2
                    if (bit != 0) {
                        val fIdx = outRow + px
                        flags[fIdx] = (flags[fIdx].toInt() or bit).toByte()
                        if (px < minX) minX = px
                        if (px + 1 > maxX) maxX = px + 1
                        if (py < minY) minY = py
                        if (py + 1 > maxY) maxY = py + 1
                    }
                }
            }
        }
        if (minX >= maxX || minY >= maxY) return
        val spanW = maxX - minX
        val rowPixels = IntArray(spanW)
        for (py in minY until maxY) {
            if ((py - minY) and 63 == 0) check()
            output.getPixels(rowPixels, 0, spanW, minX, py, spanW, 1)
            val outRow = py * outW
            for (dx in 0 until spanW) {
                val fIdx = outRow + minX + dx
                val f = flags[fIdx].toInt()
                if (f == 0) continue
                var p = rowPixels[dx]
                if (layers.interior && (f and 1) != 0) p = tint(p, 0x00ff00, 64)
                if (layers.protection && (f and 2) != 0) {
                    p = tint(p, 0x2196F3, 200)
                    if (outerProtectionEdge(flags, fIdx, outW)) p = PROTECTION_EDGE
                }
                rowPixels[dx] = p
            }
            output.setPixels(rowPixels, 0, spanW, minX, py, spanW, 1)
        }
    }

    /** 保护带外沿：四邻域里存在既不属于内部、也不属于保护带的像素。 */
    private fun outerProtectionEdge(flags: ByteArray, idx: Int, width: Int): Boolean {
        val col = idx % width
        fun outside(n: Int) = (flags[n].toInt() and 3) == 0
        if (col > 0 && outside(idx - 1)) return true
        if (col + 1 < width && outside(idx + 1)) return true
        if (idx - width >= 0 && outside(idx - width)) return true
        if (idx + width < flags.size && outside(idx + width)) return true
        return false
    }

    private fun applyTextMask(output: Bitmap, plan: ErasePagePlan?, options: BoundaryDebugOptions,
                              fillMode: Int, edgeConfig: EraseEdgeConfig, check: () -> Unit) {
        val outW = output.width
        val outH = output.height
        val seen = ByteArray(outW * outH)
        var minX = outW; var minY = outH; var maxX = 0; var maxY = 0
        val effectiveMode = if (fillMode == EraserFactory.MODE_SOLID) EraserFactory.MODE_SOLID else EraserFactory.MODE_MASK
        val cfg = edgeConfig.coerced
        for (entry in plan?.entries.orEmpty()) {
            check()
            if (!entry.accepted || (options.selectedGroup != null && entry.regionIndex != options.selectedGroup)) continue
            val roi = entry.roi ?: continue
            val mask = ErasePagePlanner.fillWithMask(entry, effectiveMode, cfg, check)?.writeMask
                ?: entry.textMask
                ?: continue
            val x0 = maxOf(0, roi.left); val y0 = maxOf(0, roi.top)
            val x1 = minOf(outW, roi.right); val y1 = minOf(outH, roi.bottom)
            if (x0 >= x1 || y0 >= y1) continue
            for (py in y0 until y1) {
                if ((py - y0) and 63 == 0) check()
                val maskRow = (py - roi.top) * roi.width - roi.left
                val outRow = py * outW
                for (px in x0 until x1) {
                    if (mask[maskRow + px].toInt() != 0) {
                        seen[outRow + px] = 1
                        if (px < minX) minX = px
                        if (px + 1 > maxX) maxX = px + 1
                        if (py < minY) minY = py
                        if (py + 1 > maxY) maxY = py + 1
                    }
                }
            }
        }
        if (minX >= maxX || minY >= maxY) return
        val spanW = maxX - minX
        val rowPixels = IntArray(spanW)
        for (py in minY until maxY) {
            if ((py - minY) and 63 == 0) check()
            output.getPixels(rowPixels, 0, spanW, minX, py, spanW, 1)
            val outRow = py * outW + minX
            for (dx in 0 until spanW) {
                if (seen[outRow + dx].toInt() != 0) {
                    rowPixels[dx] = tint(rowPixels[dx], 0xff20b0, 190)
                }
            }
            output.setPixels(rowPixels, 0, spanW, minX, py, spanW, 1)
        }
    }

    private fun drawMarkers(output: Bitmap, page: BoundaryPage, layers: BoundaryDebugLayers,
                            options: BoundaryDebugOptions, check: () -> Unit) {
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
        val mergePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.CYAN
        }
        val mergeFill = Paint().apply { style = Paint.Style.FILL; color = Color.argb(24, 0, 255, 255) }
        for (result in page.results) {
            check()
            if (options.selectedGroup != null && result.group.id != options.selectedGroup) continue
            val rejected = result.confidence == BoundaryConfidence.LOW
            if (rejected && !options.showRejected && options.selectedGroup == null) continue
            // ROI 只用于选中组的黄色虚线框；缺 ROI 的拒绝组（INVALID_GEOMETRY / PAGE_BUDGET_EXCEEDED）
            // 仍要画合并框/成员框/编号，不能整组跳过。
            if (options.selectedGroup != null) {
                val roi = result.roi
                if (roi != null) {
                    paint.color = Color.YELLOW
                    paint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(8f, 6f), 0f)
                    canvas.drawRect(roi.left.toFloat(), roi.top.toFloat(), roi.right.toFloat(), roi.bottom.toFloat(), paint)
                    paint.pathEffect = null
                }
            }
            if (layers.merge) {
                mergeBounds(result.group)?.let { box ->
                    canvas.drawRect(box[0], box[1], box[2], box[3], mergeFill)
                    canvas.drawRect(box[0], box[1], box[2], box[3], mergePaint)
                    drawGroupLabel(canvas, paint, result, box[0], box[1], withMembers = true)
                }
            }
            // 勾选严格生效：成员框只在 OCR 框开启时画；选中组只额外画黄色 ROI，不强制成员框。
            if (layers.ocr) {
                drawMemberQuads(canvas, paint, result, rejected)
            }
            // 编号是框的标签：只有 OCR 框或合并框开启时才画，避免只有 tint 图层时浮着孤立编号。
            if (!layers.merge && layers.ocr) {
                val p = firstFinitePoints(result.group) ?: continue
                drawGroupLabel(canvas, paint, result, p[0], p[1], withMembers = false)
            }
        }
        check()
    }

    private fun firstFinitePoints(group: BoundaryGroup): FloatArray? =
        group.members.firstOrNull { member ->
            member.points.size == 8 && member.points.all { it.isFinite() }
        }?.points

    private fun drawMemberQuads(canvas: Canvas, paint: Paint, result: BoundaryResult, rejected: Boolean) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        for (member in result.group.members) {
            val p = member.points
            if (p.size != 8 || p.any { !it.isFinite() }) continue
            val supported = !rejected || result.candidates.any { candidate ->
                candidate.group.members.any { it.points.contentEquals(p) }
            }
            paint.color = if (supported) Color.rgb(0, 170, 80) else Color.rgb(205, 78, 66)
            for (i in 0..3) {
                val j = (i + 1) % 4
                canvas.drawLine(p[2 * i], p[2 * i + 1], p[2 * j], p[2 * j + 1], paint)
            }
        }
    }

    private fun drawGroupLabel(canvas: Canvas, paint: Paint, result: BoundaryResult,
                               x: Float, y: Float, withMembers: Boolean) {
        paint.style = Paint.Style.FILL
        paint.color = when {
            result.confidence != BoundaryConfidence.LOW -> Color.rgb(0, 120, 90)
            result.candidates.isNotEmpty() -> Color.rgb(185, 110, 10)
            else -> Color.rgb(205, 78, 66)
        }
        paint.textSize = 16f
        paint.setShadowLayer(2f, 0f, 0f, Color.WHITE)
        val label = if (withMembers) {
            val direction = if (result.group.direction.startsWith("VERTICAL")) "V" else "H"
            "[${result.group.id + 1}] $direction×${result.group.members.size}"
        } else "${result.group.id + 1}"
        canvas.drawText(label, x, maxOf(16f, y - 3f), paint)
        paint.clearShadowLayer()
        paint.style = Paint.Style.STROKE
    }

    private fun mergeBounds(group: BoundaryGroup): FloatArray? {
        var left = Float.MAX_VALUE; var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE; var bottom = -Float.MAX_VALUE
        var any = false
        for (member in group.members) {
            val p = member.points
            if (p.size != 8 || p.any { !it.isFinite() }) continue
            any = true
            for (i in 0..3) {
                val x = p[2 * i]; val y = p[2 * i + 1]
                if (x < left) left = x
                if (y < top) top = y
                if (x > right) right = x
                if (y > bottom) bottom = y
            }
        }
        return if (any && left < right && top < bottom) floatArrayOf(left, top, right, bottom) else null
    }

    private val PROTECTION_EDGE = Color.rgb(30, 136, 229)

    const val METHOD_MODEL = "BubblePop 模型"
    const val METHOD_ALGO = "纯算法"

    fun describeEraseConfig(prefs: SharedPreferences): String {
        val eraseEnabled = EraserFactory.isEraseEnabled(prefs)
        val fillMode = EraserFactory.fillModeFromPrefs(prefs)
        val fillLabel = if (fillMode == EraserFactory.MODE_SOLID) "快速填充" else "精细填充"
        val edge = EraserFactory.edgeConfigFromPrefs(prefs)
        val edgeLabel = "扩展${if (edge.expandPx > 0) "+${edge.expandPx}" else "${edge.expandPx}"}px/羽化${edge.featherPx}px"
        val thresholdLabel = String.format(Locale.ROOT, "阈值%.2f", EraserFactory.bubbleMaskThresholdFromPrefs(prefs))
        val useModel = EraserFactory.isBubbleMaskModelEnabled(prefs)
        val rawModel = EraserFactory.rawBubbleMaskModelPref(prefs)
        return when {
            !eraseEnabled && rawModel -> "原文擦除=关($fillLabel) | 气泡识别=纯算法(调试默认，BubblePop开关已保存但总开关关闭)"
            !eraseEnabled -> "原文擦除=关($fillLabel) | 气泡识别=纯算法(仅调试)"
            useModel -> "原文擦除=开($fillLabel, $edgeLabel) | 气泡识别=$METHOD_MODEL($thresholdLabel)"
            else -> "原文擦除=开($fillLabel, $edgeLabel) | 气泡识别=$METHOD_ALGO"
        }
    }

    /** Builds a synthetic DET-only [OcrResult] so boundary debug can skip per-line REC inference. */
    fun detOnlyOcrResult(
        width: Int,
        height: Int,
        keptBoxes: List<FloatArray>,
        rosterBoxes: List<FloatArray> = keptBoxes,
        detElapsedSec: Float = 0f
    ): OcrResult {
        // DET scores can be < 0.5f (e.g. V5 default box_thresh=0.3f); force 1.0f so REC gate never drops DET boxes.
        val scores = List(keptBoxes.size) { 1.0f }
        val texts = List(keptBoxes.size) { i -> "det#${i + 1}" }
        val geometries = com.moe.starflow.manga.types.captureOriginalGeometry(width, height, rosterBoxes, keptBoxes)
        return OcrResult(
            boxes = keptBoxes,
            texts = texts,
            scores = scores,
            elapseList = listOf(detElapsedSec, 0f, 0f, 0f, detElapsedSec),
            recDebug = null,
            originalGeometries = geometries
        )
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
            val bubbleStartNs = System.nanoTime()
            return when (val detectResult = BubblePopMaskDetector.detect(context, source, check)) {
                is BubblePopDetectResult.Success -> {
                    val page = BubblePopBoundaryAdapter.build(
                        width = source.width,
                        height = source.height,
                        regions = regions,
                        maskPage = detectResult.page,
                        check = check
                    )
                    val bubbleMs = (System.nanoTime() - bubbleStartNs) / 1_000_000L
                    val planStartNs = System.nanoTime()
                    val plan = ErasePagePlanner.planFromBoundary(
                        width = source.width,
                        height = source.height,
                        regions = regions,
                        page = page,
                        read = read,
                        check = check
                    )
                    val planMs = (System.nanoTime() - planStartNs) / 1_000_000L
                    val status = "成功(${detectResult.page.version})"
                    DebugBoundaryAnalysis(
                        page = page,
                        erasePlan = plan,
                        usingModel = true,
                        methodLabel = METHOD_MODEL,
                        statusLabel = status,
                        eraseConfigSummary = "$configLine | 状态=$status",
                        bubbleMs = bubbleMs,
                        planMs = planMs
                    )
                }
                is BubblePopDetectResult.Unavailable -> DebugBoundaryAnalysis(
                    page = null,
                    erasePlan = null,
                    usingModel = true,
                    methodLabel = METHOD_MODEL,
                    statusLabel = "未下载或不可用（未回退纯算法）",
                    eraseConfigSummary = "$configLine | 状态=未下载或不可用（未回退纯算法）",
                    bubbleMs = (System.nanoTime() - bubbleStartNs) / 1_000_000L
                )
                is BubblePopDetectResult.Empty -> DebugBoundaryAnalysis(
                    page = null,
                    erasePlan = null,
                    usingModel = true,
                    methodLabel = METHOD_MODEL,
                    statusLabel = "整页无可用掩膜（未回退纯算法）",
                    eraseConfigSummary = "$configLine | 状态=整页无可用掩膜（未回退纯算法）",
                    bubbleMs = (System.nanoTime() - bubbleStartNs) / 1_000_000L
                )
                is BubblePopDetectResult.Failed -> {
                    val reason = detectResult.error.message ?: detectResult.error.javaClass.simpleName
                    DebugBoundaryAnalysis(
                        page = null,
                        erasePlan = null,
                        usingModel = true,
                        methodLabel = METHOD_MODEL,
                        statusLabel = "推理失败: $reason（未回退纯算法）",
                        eraseConfigSummary = "$configLine | 状态=推理失败:$reason（未回退纯算法）",
                        bubbleMs = (System.nanoTime() - bubbleStartNs) / 1_000_000L
                    )
                }
            }
        }
        val bubbleStartNs = System.nanoTime()
        val page = BubbleBoundaryAnalyzer.analyzePage(source.width, source.height, groups, read, check)
        val bubbleMs = (System.nanoTime() - bubbleStartNs) / 1_000_000L
        val planStartNs = System.nanoTime()
        val plan = ErasePagePlanner.planFromBoundary(source.width, source.height, regions, page, read, check)
        val planMs = (System.nanoTime() - planStartNs) / 1_000_000L
        return DebugBoundaryAnalysis(
            page = page,
            erasePlan = plan,
            usingModel = false,
            methodLabel = METHOD_ALGO,
            statusLabel = BoundaryPolicy.VERSION,
            eraseConfigSummary = "$configLine | 算法版本=${BoundaryPolicy.VERSION}",
            bubbleMs = bubbleMs,
            planMs = planMs
        )
    }

    fun summary(page: BoundaryPage, methodLabel: String = METHOD_ALGO): String = "[$methodLabel] ${BoundaryPolicy.VERSION} groups=${page.results.size} " +
        "regions=${page.regions().size} " +
        BoundaryConfidence.entries.joinToString(" ") { level -> "$level=${page.results.count { it.confidence == level }}" } +
        " analyze=${ms(page.elapsedNanos)}ms pixels=${page.analyzedPixels} peakRoi=${page.peakRoiPixels}"

    fun details(page: BoundaryPage, methodLabel: String = METHOD_ALGO): List<String> = listOf(summary(page, methodLabel)) + page.results.map {
        "#${it.group.id+1} members=${it.group.memberIndices} ${it.confidence}/${it.reason} ${ms(it.elapsedNanos)}ms " +
            "coverage=${fmt(it.metrics.textCoverage)} minMem=${fmt(it.metrics.minMemberCoverage)} soft=${if (it.metrics.softRecalled) 1 else 0} " +
            "edge=${fmt(it.metrics.edgeSupport)} spread=${fmt(it.metrics.colorSpread)} compact=${fmt(it.metrics.compactness)} candidates=${it.candidates.size}"
    }
    private fun fmt(v: Float) = String.format(Locale.ROOT, "%.2f", v)
    private fun ms(n: Long) = String.format(Locale.ROOT, "%.1f", n / 1_000_000.0)
    private fun tint(p: Int, c: Int, alpha: Int): Int {
        val inv = 255 - alpha
        val r = (((p ushr 16) and 0xFF) * inv + ((c ushr 16) and 0xFF) * alpha) / 255
        val g = (((p ushr 8) and 0xFF) * inv + ((c ushr 8) and 0xFF) * alpha) / 255
        val b = ((p and 0xFF) * inv + (c and 0xFF) * alpha) / 255
        return (p and (0xFF shl 24)) or (r shl 16) or (g shl 8) or b
    }
}
