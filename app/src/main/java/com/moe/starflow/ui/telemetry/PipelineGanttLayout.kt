package com.moe.starflow.ui.telemetry

import com.moe.starflow.telemetry.PipelineModule
import com.moe.starflow.telemetry.PipelineTraceSnapshot
import com.moe.starflow.telemetry.TraceLane
import com.moe.starflow.telemetry.TraceSpan
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 纯几何布局引擎（不依赖 Android Canvas，便于单测锁死排布、刻度、缩放与命中检测）。
 */
object PipelineGanttLayout {
    const val MIN_ZOOM = 1f
    const val MAX_ZOOM = 12f
    private val NICE_STEPS = longArrayOf(10L, 25L, 50L, 100L, 200L, 250L, 500L, 1_000L, 2_000L, 2_500L, 5_000L, 10_000L, 20_000L, 30_000L)

    data class LaneSpec(
        val id: String,
        val defaultTitle: String,
    )

    data class PlacedBar(
        val index: Int,
        val span: TraceSpan,
        val laneIndex: Int,
        val subRow: Int,
        val leftPx: Float,
        val widthPx: Float,
        val topPx: Float,
        val bottomPx: Float,
    ) {
        val rightPx: Float get() = leftPx + widthPx
    }

    data class PlacedLane(
        val spec: LaneSpec,
        val topPx: Float,
        val heightPx: Float,
        val subRowCount: Int,
    )

    data class Metrics(
        val axisHeightPx: Float,
        val laneLabelWidthPx: Float,
        val subRowHeightPx: Float,
        val barHeightPx: Float,
        val lanePadVerticalPx: Float,
        val minBarWidthPx: Float,
    )

    data class Result(
        val maxTimeMs: Long,
        val trackWidthPx: Float,
        val totalContentHeightPx: Float,
        val ticksMs: List<Long>,
        val tickStepMs: Long,
        val lanes: List<PlacedLane>,
        val bars: List<PlacedBar>,
        val ttfpX: Float,
    )

    fun defaultLanesForModule(module: String): List<LaneSpec> = when (module) {
        PipelineModule.MANGA_FLOATING -> listOf(
            LaneSpec(TraceLane.SCHEDULE, "截屏 & 判重"),
            LaneSpec(TraceLane.LOCK, "OcrLock 互斥锁"),
            LaneSpec(TraceLane.OCR, "OCR 流水线"),
            LaneSpec(TraceLane.ERASE, "预擦除 / BP"),
            LaneSpec(TraceLane.API, "翻译 / 网络IO"),
            LaneSpec(TraceLane.RENDER, "悬浮层 & 历史"),
        )
        PipelineModule.GAME_FLOATING -> listOf(
            LaneSpec(TraceLane.SCHEDULE, "像素轮询"),
            LaneSpec(TraceLane.LOCK, "OcrLock 互斥锁"),
            LaneSpec(TraceLane.OCR, "GameOcr"),
            LaneSpec(TraceLane.CACHE, "缓存 & 脚本"),
            LaneSpec(TraceLane.API, "翻译 / SSE"),
            LaneSpec(TraceLane.RENDER, "浮窗 & 历史"),
        )
        PipelineModule.TEXT_PAGE, PipelineModule.NOVEL_READER -> listOf(
            LaneSpec(TraceLane.SCHEDULE, "防抖 & 调度"),
            LaneSpec(TraceLane.LOCK, "OcrLock"),
            LaneSpec(TraceLane.OCR, "插图 OCR"),
            LaneSpec(TraceLane.API, "翻译 / 并发槽"),
            LaneSpec(TraceLane.CACHE, "流式刷新"),
            LaneSpec(TraceLane.RENDER, "Room 落库"),
        )
        else -> listOf(
            LaneSpec(TraceLane.SCHEDULE, "解码 & 准备"),
            LaneSpec(TraceLane.LOCK, "OcrLock 互斥锁"),
            LaneSpec(TraceLane.OCR, "OCR 流水线"),
            LaneSpec(TraceLane.ERASE, "擦除 / BP"),
            LaneSpec(TraceLane.API, "翻译 / 网络IO"),
            LaneSpec(TraceLane.SR, "自动超分 SR"),
            LaneSpec(TraceLane.RENDER, "上屏 & 落库"),
        )
    }

    fun compute(
        snapshot: PipelineTraceSnapshot,
        viewportWidthPx: Float,
        zoom: Float,
        metrics: Metrics,
    ): Result {
        val clampedZoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val baseTrack = max(120f, viewportWidthPx - metrics.laneLabelWidthPx)
        val trackWidth = baseTrack * clampedZoom

        val rawMax = max(snapshot.totalMs, snapshot.spans.maxOfOrNull { it.endMs } ?: 0L)
        val maxTimeMs = when {
            rawMax <= 0L -> 100L
            rawMax <= 500L -> ceil(rawMax / 50.0).toLong().coerceAtLeast(1L) * 50L
            rawMax <= 3_000L -> ceil(rawMax / 250.0).toLong().coerceAtLeast(1L) * 250L
            else -> ceil(rawMax / 500.0).toLong().coerceAtLeast(1L) * 500L
        }

        val targetTicks = max(4, (trackWidth / 160f).toInt())
        val rawStep = max(1L, maxTimeMs / targetTicks)
        val step = NICE_STEPS.firstOrNull { it >= rawStep } ?: (ceil(rawStep / 10_000.0).toLong().coerceAtLeast(1L) * 10_000L)
        val ticks = ArrayList<Long>()
        var t = 0L
        while (t <= maxTimeMs) {
            ticks += t
            t += step
        }
        if (ticks.lastOrNull() != maxTimeMs) ticks += maxTimeMs

        // Preserve default lanes that have spans, plus any extra lane id present in snapshot
        val baseLanes = defaultLanesForModule(snapshot.module)
        val presentLaneIds = snapshot.spans.mapTo(linkedSetOf()) { it.lane }
        val activeLanes = ArrayList<LaneSpec>()
        for (spec in baseLanes) {
            if (spec.id in presentLaneIds || presentLaneIds.isEmpty()) {
                activeLanes += spec
            }
        }
        for (id in presentLaneIds) {
            if (activeLanes.none { it.id == id }) {
                activeLanes += LaneSpec(id, id.uppercase())
            }
        }
        if (activeLanes.isEmpty()) {
            activeLanes += baseLanes.first()
        }

        val placedLanes = ArrayList<PlacedLane>(activeLanes.size)
        val placedBars = ArrayList<PlacedBar>(snapshot.spans.size)
        var currentY = metrics.axisHeightPx

        val indexedSpans = snapshot.spans.mapIndexed { idx, s -> idx to s }
        for ((laneIdx, spec) in activeLanes.withIndex()) {
            val laneItems = indexedSpans
                .filter { it.second.lane == spec.id }
                .sortedWith(compareBy<Pair<Int, TraceSpan>> { it.second.startMs }.thenBy { it.second.endMs })

            val subRowEnds = ArrayList<Long>()
            val assigned = ArrayList<Triple<Int, TraceSpan, Int>>(laneItems.size)
            for ((origIdx, span) in laneItems) {
                var row = -1
                for (r in subRowEnds.indices) {
                    if (subRowEnds[r] <= span.startMs + 2L) {
                        row = r
                        subRowEnds[r] = span.endMs
                        break
                    }
                }
                if (row < 0) {
                    row = subRowEnds.size
                    subRowEnds += span.endMs
                }
                assigned += Triple(origIdx, span, row)
            }
            val rowCount = max(1, subRowEnds.size)
            val laneHeight = rowCount * metrics.subRowHeightPx + metrics.lanePadVerticalPx * 2f
            placedLanes += PlacedLane(spec, currentY, laneHeight, rowCount)

            val barVerticalMargin = (metrics.subRowHeightPx - metrics.barHeightPx) / 2f
            for ((origIdx, span, subRow) in assigned) {
                val left = (span.startMs.toFloat() / maxTimeMs.toFloat()) * trackWidth
                val rawWidth = (span.durationMs.toFloat() / maxTimeMs.toFloat()) * trackWidth
                val width = max(metrics.minBarWidthPx, rawWidth)
                val clampedLeft = min(left, max(0f, trackWidth - metrics.minBarWidthPx))
                val top = currentY + metrics.lanePadVerticalPx + subRow * metrics.subRowHeightPx + barVerticalMargin
                placedBars += PlacedBar(
                    index = origIdx,
                    span = span,
                    laneIndex = laneIdx,
                    subRow = subRow,
                    leftPx = clampedLeft,
                    widthPx = min(width, max(metrics.minBarWidthPx, trackWidth - clampedLeft)),
                    topPx = top,
                    bottomPx = top + metrics.barHeightPx,
                )
            }
            currentY += laneHeight
        }

        val ttfpX = if (snapshot.ttfpMs > 0L) {
            ((snapshot.ttfpMs.coerceAtMost(maxTimeMs).toFloat() / maxTimeMs.toFloat()) * trackWidth)
        } else -1f

        return Result(
            maxTimeMs = maxTimeMs,
            trackWidthPx = trackWidth,
            totalContentHeightPx = currentY,
            ticksMs = ticks,
            tickStepMs = step,
            lanes = placedLanes,
            bars = placedBars,
            ttfpX = ttfpX,
        )
    }

    /** 以双指焦点为锚点计算缩放后的新横向滚动偏移，防越界与 NaN。 */
    fun zoomScrollX(
        oldZoom: Float,
        newZoom: Float,
        oldScrollX: Float,
        focalScreenX: Float,
        laneLabelWidthPx: Float,
        baseTrackWidthPx: Float,
    ): Float {
        if (oldZoom <= 0f || baseTrackWidthPx <= 0f) return 0f
        val clampedNew = newZoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val focalInTrack = (focalScreenX - laneLabelWidthPx).coerceIn(0f, baseTrackWidthPx)
        val contentX = oldScrollX + focalInTrack
        val ratio = clampedNew / oldZoom
        val newScroll = contentX * ratio - focalInTrack
        val maxScroll = max(0f, baseTrackWidthPx * clampedNew - baseTrackWidthPx)
        return if (newScroll.isNaN() || newScroll.isInfinite()) 0f else newScroll.coerceIn(0f, maxScroll)
    }

    /** 命中检测：优先返回被点击坐标包含的最窄（最精细）色块。 */
    fun hitTest(
        result: Result,
        touchX: Float,
        touchY: Float,
        scrollX: Float,
        scrollY: Float,
        laneLabelWidthPx: Float,
        touchSlopPx: Float = 4f,
    ): PlacedBar? {
        if (touchX < laneLabelWidthPx) return null
        val contentX = (touchX - laneLabelWidthPx) + scrollX
        val contentY = touchY + scrollY
        return result.bars
            .filter { bar ->
                contentX >= bar.leftPx - touchSlopPx &&
                    contentX <= bar.rightPx + touchSlopPx &&
                    contentY >= bar.topPx - touchSlopPx &&
                    contentY <= bar.bottomPx + touchSlopPx
            }
            .minByOrNull { it.widthPx }
    }

    fun formatTickLabel(ms: Long, maxTimeMs: Long, stepMs: Long): String =
        if (maxTimeMs <= 2_500L || stepMs < 500L) {
            "${ms}ms"
        } else {
            val sec = ms / 1000.0
            if (ms % 1000L == 0L) "${ms / 1000L}s" else String.format(java.util.Locale.US, "%.1fs", sec)
        }
}
