package com.moe.starflow.ui.telemetry

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import androidx.core.view.ViewCompat
import com.moe.starflow.telemetry.PipelineTraceSnapshot
import com.moe.starflow.telemetry.TraceSpanKind
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 原生 1×–12× 双指缩放多泳道甘特图控件（v2 竖屏极窄泳道 + 防重叠刻度 + 故障/降级/熔断渲染）。
 *
 * 特性：
 * - 左侧固定 `48dp` 极窄泳道栏（3dp 语义色条 + 2–3 字短名），竖屏释放 >85% 时间轴宽度；
 * - 顶部 `38dp` 双层刻度带：上层防碰撞时间刻度（`visibleTickIndices` 根治 `156s` 重叠），下层独立 `TTFP` / `⚡ 熔断` 徽标带；
 * - 原生绘制 `ERROR`（深红斜纹）、`FALLBACK`（琥珀虚线边框）与 `breakerX`（红色熔断竖线）；
 * - 支持页聚焦高亮（`setHighlightPage`）与打开异常轨迹时自动选中首个 `ERROR` 色块。
 */
class PipelineGanttView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity

    private val darkMode: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private val metrics = PipelineGanttLayout.Metrics(
        axisHeightPx = dp(38f),
        laneLabelWidthPx = dp(48f),
        subRowHeightPx = dp(30f),
        barHeightPx = dp(22f),
        lanePadVerticalPx = dp(5f),
        minBarWidthPx = dp(10f),
    )

    private var snapshot: PipelineTraceSnapshot? = null
    private var layoutResult: PipelineGanttLayout.Result? = null
    private var zoom: Float = 1f
    private var scrollXOffset: Float = 0f
    private var scrollYOffset: Float = 0f
    private var selectedBarIndex: Int = -1
    private var highlightPageLabel: String? = null

    var onZoomChanged: ((Float) -> Unit)? = null
    var onBarSelected: ((PipelineGanttLayout.PlacedBar?) -> Unit)? = null

    private val scroller = OverScroller(context)
    private val rectF = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stickyBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1f) }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1f) }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val fallbackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(2.5f)), 0f)
    }
    private val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val errorHatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        color = 0x557F1D1D
    }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val ttfpPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
    }
    private val breakerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(2.5f)), 0f)
    }
    private val axisTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = sp(10f) }
    private val laneTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(10.5f)
        isFakeBoldText = true
    }
    private val barTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(10f)
        isFakeBoldText = true
    }
    private val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(9.5f)
        isFakeBoldText = true
        color = 0xFFFFFFFF.toInt()
    }

    private var wasScaling = false
    private var downX = 0f
    private var downY = 0f

    private fun Paint.setColorWithAlphaFactor(argb: Int, factorAlpha: Int) {
        color = argb
        val baseAlpha = (argb ushr 24) and 0xFF
        alpha = (baseAlpha * factorAlpha.coerceIn(0, 255)) / 255
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            wasScaling = true
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val w = width.toFloat()
            if (w <= metrics.laneLabelWidthPx) return false
            val factor = detector.scaleFactor
            if (!factor.isFinite() || factor <= 0f) return false
            val oldZoom = zoom
            val nextZoom = (zoom * factor).coerceIn(PipelineGanttLayout.MIN_ZOOM, PipelineGanttLayout.MAX_ZOOM)
            if (abs(nextZoom - oldZoom) < 0.005f) return false
            val baseTrack = max(120f, w - metrics.laneLabelWidthPx)
            scrollXOffset = PipelineGanttLayout.zoomScrollX(
                oldZoom = oldZoom,
                newZoom = nextZoom,
                oldScrollX = scrollXOffset,
                focalScreenX = detector.focusX,
                laneLabelWidthPx = metrics.laneLabelWidthPx,
                baseTrackWidthPx = baseTrack,
            )
            zoom = nextZoom
            recomputeLayout()
            onZoomChanged?.invoke(zoom)
            invalidate()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            if (!scroller.isFinished) scroller.forceFinished(true)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val res = layoutResult ?: return false
            val hit = PipelineGanttLayout.hitTest(
                result = res,
                touchX = e.x,
                touchY = e.y,
                scrollX = scrollXOffset,
                scrollY = scrollYOffset,
                laneLabelWidthPx = metrics.laneLabelWidthPx,
                touchSlopPx = dp(6f),
            )
            if (hit != null) {
                selectedBarIndex = hit.index
                onBarSelected?.invoke(hit)
                invalidate()
                return true
            }
            return false
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val targetZoom = if (zoom < 2.5f) 4f else 1f
            setZoomLevel(targetZoom, focalX = e.x)
            return true
        }

        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float,
        ): Boolean {
            scrollXOffset = (scrollXOffset + distanceX).coerceIn(0f, maxScrollX())
            scrollYOffset = (scrollYOffset + distanceY).coerceIn(0f, maxScrollY())
            invalidate()
            return true
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float,
        ): Boolean {
            scroller.fling(
                scrollXOffset.roundToInt(),
                scrollYOffset.roundToInt(),
                (-velocityX).roundToInt(),
                (-velocityY).roundToInt(),
                0,
                maxScrollX().roundToInt(),
                0,
                maxScrollY().roundToInt(),
            )
            ViewCompat.postInvalidateOnAnimation(this@PipelineGanttView)
            return true
        }
    })

    fun setTrace(trace: PipelineTraceSnapshot?, focusStage: String? = null) {
        snapshot = trace
        zoom = 1f
        scrollXOffset = 0f
        scrollYOffset = 0f
        highlightPageLabel = null
        selectedBarIndex = pickInitialSelectedIndex(trace, focusStage)
        recomputeLayout()
        onZoomChanged?.invoke(zoom)
        onBarSelected?.invoke(layoutResult?.bars?.firstOrNull { it.index == selectedBarIndex })
        invalidate()
    }

    private fun pickInitialSelectedIndex(trace: PipelineTraceSnapshot?, focusStage: String?): Int {
        if (trace == null || trace.spans.isEmpty()) return -1
        if (!focusStage.isNullOrBlank()) {
            val exactErr = trace.spans.indexOfFirst {
                it.effectiveStage().equals(focusStage, ignoreCase = true) && it.kind == TraceSpanKind.ERROR
            }
            if (exactErr >= 0) return exactErr
            val exactAny = trace.spans.indexOfFirst {
                it.effectiveStage().equals(focusStage, ignoreCase = true)
            }
            if (exactAny >= 0) return exactAny
        }
        val firstErr = trace.spans.indexOfFirst { it.kind == TraceSpanKind.ERROR }
        if (firstErr >= 0) return firstErr
        val firstFallback = trace.spans.indexOfFirst { it.kind == TraceSpanKind.FALLBACK }
        return if (firstFallback >= 0) firstFallback else 0
    }

    fun setHighlightPage(pageLabel: String?) {
        highlightPageLabel = pageLabel?.takeIf { it.isNotBlank() }
        invalidate()
    }

    fun setZoomLevel(newZoom: Float, focalX: Float = width * 0.55f) {
        val clamped = newZoom.coerceIn(PipelineGanttLayout.MIN_ZOOM, PipelineGanttLayout.MAX_ZOOM)
        val w = width.toFloat()
        if (w > metrics.laneLabelWidthPx) {
            val baseTrack = max(120f, w - metrics.laneLabelWidthPx)
            scrollXOffset = PipelineGanttLayout.zoomScrollX(
                oldZoom = zoom,
                newZoom = clamped,
                oldScrollX = scrollXOffset,
                focalScreenX = focalX,
                laneLabelWidthPx = metrics.laneLabelWidthPx,
                baseTrackWidthPx = baseTrack,
            )
        } else {
            scrollXOffset = 0f
        }
        zoom = clamped
        recomputeLayout()
        onZoomChanged?.invoke(zoom)
        invalidate()
    }

    fun currentZoom(): Float = zoom

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeLayout()
        if (selectedBarIndex >= 0) {
            onBarSelected?.invoke(layoutResult?.bars?.firstOrNull { it.index == selectedBarIndex })
        }
    }

    private fun recomputeLayout() {
        val snap = snapshot ?: run {
            layoutResult = null
            return
        }
        if (width <= 0) return
        val res = PipelineGanttLayout.compute(snap, width.toFloat(), zoom, metrics)
        layoutResult = res
        scrollXOffset = scrollXOffset.coerceIn(0f, maxScrollX())
        scrollYOffset = scrollYOffset.coerceIn(0f, maxScrollY())
    }

    private fun maxScrollX(): Float {
        val res = layoutResult ?: return 0f
        val visibleTrack = max(0f, width.toFloat() - metrics.laneLabelWidthPx)
        return max(0f, res.trackWidthPx - visibleTrack)
    }

    private fun maxScrollY(): Float {
        val res = layoutResult ?: return 0f
        return max(0f, res.totalContentHeightPx - height.toFloat())
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollXOffset = scroller.currX.toFloat().coerceIn(0f, maxScrollX())
            scrollYOffset = scroller.currY.toFloat().coerceIn(0f, maxScrollY())
            ViewCompat.postInvalidateOnAnimation(this)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                wasScaling = false
                downX = event.x
                downY = event.y
                parent?.requestDisallowInterceptTouchEvent(maxScrollX() > 0f || maxScrollY() > 0f)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                wasScaling = true
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else if (!wasScaling) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val horizontal = abs(dx) > abs(dy)
                    val canScroll = if (horizontal) {
                        maxScrollX() > 0f
                    } else {
                        maxScrollY() > 0f && ((dy > 0f && scrollYOffset > 0f) || (dy < 0f && scrollYOffset < maxScrollY()))
                    }
                    parent?.requestDisallowInterceptTouchEvent(canScroll)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        val scaled = scaleDetector.onTouchEvent(event)
        val skipGesture = scaleDetector.isInProgress || wasScaling
        val gestured = if (!skipGesture) gestureDetector.onTouchEvent(event) else true
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            wasScaling = false
        }
        return scaled || gestured || super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        applyPalette()

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        val res = layoutResult ?: return
        val labelW = metrics.laneLabelWidthPx
        val axisH = metrics.axisHeightPx
        val viewW = width.toFloat()
        val viewH = height.toFloat()

        // 1. Timeline scrollable area
        canvas.save()
        canvas.clipRect(labelW, axisH, viewW, viewH)
        canvas.translate(labelW - scrollXOffset, -scrollYOffset)

        val contentBottom = max(res.totalContentHeightPx, viewH + scrollYOffset)
        for (tick in res.ticksMs) {
            val x = (tick.toFloat() / res.maxTimeMs.toFloat()) * res.trackWidthPx
            canvas.drawLine(x, axisH, x, contentBottom, gridPaint)
        }
        for (lane in res.lanes) {
            val y = lane.topPx + lane.heightPx
            canvas.drawLine(0f, y, res.trackWidthPx, y, gridPaint)
        }

        val radius = dp(4.5f)
        val padH = dp(4f)
        for (bar in res.bars) {
            if (bar.bottomPx - scrollYOffset < axisH || bar.topPx - scrollYOffset > viewH) continue
            if (bar.rightPx - scrollXOffset < 0f || bar.leftPx - scrollXOffset > viewW - labelW) continue
            rectF.set(bar.leftPx, bar.topPx, bar.rightPx, bar.bottomPx)

            val dimmed = highlightPageLabel != null &&
                bar.span.pageLabel.isNotBlank() &&
                !bar.span.pageLabel.equals(highlightPageLabel, ignoreCase = true)
            val alpha = if (dimmed) 64 else 255

            when (bar.span.kind) {
                TraceSpanKind.WAIT -> {
                    barPaint.setColorWithAlphaFactor(if (darkMode) 0x22FFFFFF else 0x16000000, alpha)
                    canvas.drawRoundRect(rectF, radius, radius, barPaint)
                    drawDiagonalHatch(canvas, rectF, hatchPaint, scrollXOffset, scrollXOffset + viewW - labelW)
                    barStrokePaint.setColorWithAlphaFactor(if (darkMode) 0x669EA7B3 else 0x6659636E, alpha)
                    canvas.drawRoundRect(rectF, radius, radius, barStrokePaint)
                    barTextPaint.color = if (darkMode) 0xFFE6EDF3.toInt() else 0xFF1F2328.toInt()
                }
                TraceSpanKind.LOCK -> {
                    barPaint.setColorWithAlphaFactor(if (darkMode) 0x3A8B949E else 0x2A6E7781, alpha)
                    canvas.drawRoundRect(rectF, radius, radius, barPaint)
                    barStrokePaint.setColorWithAlphaFactor(if (darkMode) 0x888B949E.toInt() else 0x886E7781.toInt(), alpha)
                    canvas.drawRoundRect(rectF, radius, radius, barStrokePaint)
                    barTextPaint.color = if (darkMode) 0xFFE6EDF3.toInt() else 0xFF1F2328.toInt()
                }
                TraceSpanKind.ERROR -> {
                    barPaint.setColorWithAlphaFactor(0xFFDC2626.toInt(), alpha)
                    canvas.drawRoundRect(rectF, radius, radius, barPaint)
                    drawDiagonalHatch(canvas, rectF, errorHatchPaint, scrollXOffset, scrollXOffset + viewW - labelW)
                    barStrokePaint.setColorWithAlphaFactor(0xFFFCA5A5.toInt(), alpha)
                    canvas.drawRoundRect(rectF, radius, radius, barStrokePaint)
                    barTextPaint.color = 0xFFFFFFFF.toInt()
                }
                TraceSpanKind.FALLBACK -> {
                    barPaint.setColorWithAlphaFactor(0xFFEA580C.toInt(), alpha)
                    canvas.drawRoundRect(rectF, radius, radius, barPaint)
                    fallbackStrokePaint.setColorWithAlphaFactor(0xFFFDE68A.toInt(), alpha)
                    canvas.drawRoundRect(rectF, radius, radius, fallbackStrokePaint)
                    barTextPaint.color = 0xFFFFFFFF.toInt()
                }
                else -> {
                    barPaint.setColorWithAlphaFactor(colorForKind(bar.span.kind), alpha)
                    canvas.drawRoundRect(rectF, radius, radius, barPaint)
                    barTextPaint.color = 0xFFFFFFFF.toInt()
                }
            }
            barPaint.alpha = 255
            barStrokePaint.alpha = 255

            if (bar.index == selectedBarIndex) {
                canvas.drawRoundRect(rectF, radius, radius, selectedPaint)
            }

            val availW = bar.widthPx - padH * 2f
            if (availW > dp(16f)) {
                barTextPaint.alpha = alpha
                val durLabel = if (availW > dp(88f)) " ${bar.span.durationMs}ms" else ""
                val text = TextUtils.ellipsize(bar.span.label + durLabel, barTextPaint, availW, TextUtils.TruncateAt.END)
                val baseline = rectF.centerY() - (barTextPaint.descent() + barTextPaint.ascent()) / 2f
                canvas.drawText(text, 0, text.length, rectF.left + padH, baseline, barTextPaint)
                barTextPaint.alpha = 255
            }
        }

        // TTFP & Circuit-Breaker vertical dashed lines
        if (res.ttfpX >= 0f) {
            canvas.drawLine(res.ttfpX, axisH, res.ttfpX, contentBottom, ttfpPaint)
        }
        if (res.breakerX >= 0f) {
            canvas.drawLine(res.breakerX, axisH, res.breakerX, contentBottom, breakerPaint)
        }
        canvas.restore()

        // 2. Sticky 48dp left lane column with 3dp semantic color accent bar
        canvas.save()
        canvas.clipRect(0f, axisH, labelW, viewH)
        canvas.drawRect(0f, axisH, labelW, viewH, stickyBgPaint)
        canvas.translate(0f, -scrollYOffset)
        val accentW = dp(3f)
        for (lane in res.lanes) {
            val y = lane.topPx + lane.heightPx
            canvas.drawLine(0f, y, labelW, y, gridPaint)
            accentPaint.color = lane.spec.accentColorArgb
            rectF.set(0f, lane.topPx + dp(4f), accentW, y - dp(4f))
            canvas.drawRoundRect(rectF, dp(2f), dp(2f), accentPaint)
            val label = TextUtils.ellipsize(lane.spec.defaultTitle, laneTextPaint, labelW - dp(9f), TextUtils.TruncateAt.END)
            val baseline = lane.topPx + lane.heightPx / 2f - (laneTextPaint.descent() + laneTextPaint.ascent()) / 2f
            canvas.drawText(label, 0, label.length, dp(6f), baseline, laneTextPaint)
        }
        canvas.restore()

        // 3. Top fixed 2-tier axis bar (Row 1: collision-free ticks; Row 2: TTFP / Breaker badges)
        canvas.drawRect(0f, 0f, viewW, axisH, stickyBgPaint)
        canvas.drawLine(0f, axisH, viewW, axisH, dividerPaint)
        val headerBase = axisH / 2f - (axisTextPaint.descent() + axisTextPaint.ascent()) / 2f
        canvas.drawText("泳道", dp(7f), headerBase, axisTextPaint)

        canvas.save()
        canvas.clipRect(labelW, 0f, viewW, axisH)
        canvas.translate(labelW - scrollXOffset, 0f)

        val visibleIndices = PipelineGanttLayout.visibleTickIndices(
            ticksMs = res.ticksMs,
            maxTimeMs = res.maxTimeMs,
            trackWidthPx = res.trackWidthPx,
            minLabelGapPx = dp(40f),
        )
        val tickRowCenterY = dp(10f)
        val tickBase = tickRowCenterY - (axisTextPaint.descent() + axisTextPaint.ascent()) / 2f
        for ((idx, tick) in res.ticksMs.withIndex()) {
            if (idx !in visibleIndices) continue
            val x = (tick.toFloat() / res.maxTimeMs.toFloat()) * res.trackWidthPx
            val label = PipelineGanttLayout.formatTickLabel(tick, res.maxTimeMs, res.tickStepMs)
            val tw = axisTextPaint.measureText(label)
            val drawX = when (idx) {
                0 -> x + dp(2f)
                res.ticksMs.lastIndex -> (x - tw - dp(2f)).coerceAtLeast(0f)
                else -> x - tw / 2f
            }
            canvas.drawText(label, drawX, tickBase, axisTextPaint)
        }

        // Dedicated Row 2 micro-badge band (never overlaps tick labels!)
        val badgeTop = dp(19f)
        val badgeBottom = axisH - dp(3f)
        if (res.ttfpX >= 0f) {
            val badgeText = "TTFP ${formatCompactSec(snapshot?.ttfpMs ?: 0L)}"
            drawMarkerBadge(
                canvas = canvas,
                centerX = res.ttfpX,
                trackWidthPx = res.trackWidthPx,
                top = badgeTop,
                bottom = badgeBottom,
                text = badgeText,
                bgColor = if (darkMode) 0xFF16A34A.toInt() else 0xFF15803D.toInt(),
            )
        }
        if (res.breakerX >= 0f) {
            val badgeText = "⚡ 熔断 ${formatCompactSec(snapshot?.breakerMs ?: 0L)}"
            drawMarkerBadge(
                canvas = canvas,
                centerX = res.breakerX,
                trackWidthPx = res.trackWidthPx,
                top = badgeTop,
                bottom = badgeBottom,
                text = badgeText,
                bgColor = 0xFFDC2626.toInt(),
            )
        }
        canvas.restore()

        canvas.drawLine(labelW, 0f, labelW, viewH, dividerPaint)
    }

    private fun drawDiagonalHatch(canvas: Canvas, bounds: RectF, paint: Paint, visLeft: Float, visRight: Float) {
        val clippedLeft = max(bounds.left, visLeft)
        val clippedRight = kotlin.math.min(bounds.right, visRight)
        if (clippedRight <= clippedLeft) return
        canvas.save()
        canvas.clipRect(clippedLeft, bounds.top, clippedRight, bounds.bottom)
        val step = dp(7f)
        val h = bounds.height()
        val startOffset = max(0f, kotlin.math.floor(((clippedLeft - h - (bounds.left - h)) / step).toDouble()).toFloat() * step)
        var hx = bounds.left - h + startOffset
        while (hx < clippedRight) {
            canvas.drawLine(hx, bounds.bottom, hx + h, bounds.top, paint)
            hx += step
        }
        canvas.restore()
    }

    private fun drawMarkerBadge(
        canvas: Canvas,
        centerX: Float,
        trackWidthPx: Float,
        top: Float,
        bottom: Float,
        text: String,
        bgColor: Int,
    ) {
        val bw = badgeTextPaint.measureText(text) + dp(8f)
        val bx = (centerX - bw / 2f).coerceIn(dp(2f), max(dp(2f), trackWidthPx - bw - dp(2f)))
        barPaint.color = bgColor
        rectF.set(bx, top, bx + bw, bottom)
        canvas.drawRoundRect(rectF, dp(3.5f), dp(3.5f), barPaint)
        val base = rectF.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
        canvas.drawText(text, rectF.left + dp(4f), base, badgeTextPaint)
    }

    private fun formatCompactSec(ms: Long): String =
        if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.2fs", ms / 1000.0)

    private fun applyPalette() {
        val dark = darkMode
        bgPaint.color = if (dark) 0xFF0D1320.toInt() else 0xFFF7F9FC.toInt()
        stickyBgPaint.color = if (dark) 0xFF131B2B.toInt() else 0xFFFFFFFF.toInt()
        dividerPaint.color = if (dark) 0xFF28354D.toInt() else 0xFFD0D7DE.toInt()
        gridPaint.color = if (dark) 0xFF1E293B.toInt() else 0xFFEAEFF4.toInt()
        hatchPaint.color = if (dark) 0x558B949E else 0x4459636E
        selectedPaint.color = if (dark) 0xFFFFFFFF.toInt() else 0xFF0F172A.toInt()
        ttfpPaint.color = if (dark) 0xFF34D399.toInt() else 0xFF15803D.toInt()
        breakerPaint.color = 0xFFEF4444.toInt()
        axisTextPaint.color = if (dark) 0xFF94A3B8.toInt() else 0xFF59636E.toInt()
        laneTextPaint.color = if (dark) 0xFFE2E8F0.toInt() else 0xFF1F2328.toInt()
    }

    private fun colorForKind(kind: TraceSpanKind): Int {
        val dark = darkMode
        return when (kind) {
            TraceSpanKind.OCR -> if (dark) 0xFFD97706.toInt() else 0xFFB45309.toInt()
            TraceSpanKind.API -> if (dark) 0xFF8B5CF6.toInt() else 0xFF7C3AED.toInt()
            TraceSpanKind.ERASE -> if (dark) 0xFFEA580C.toInt() else 0xFFC2410C.toInt()
            TraceSpanKind.SR -> if (dark) 0xFFDB2777.toInt() else 0xFFBE185D.toInt()
            TraceSpanKind.RENDER -> if (dark) 0xFF0891B2.toInt() else 0xFF0E7490.toInt()
            TraceSpanKind.CACHE -> if (dark) 0xFF0D9488.toInt() else 0xFF0F766E.toInt()
            TraceSpanKind.POLL -> if (dark) 0xFF0284C7.toInt() else 0xFF0369A1.toInt()
            TraceSpanKind.ERROR -> 0xFFDC2626.toInt()
            TraceSpanKind.FALLBACK -> 0xFFEA580C.toInt()
            TraceSpanKind.LOCK, TraceSpanKind.WAIT -> 0xFF64748B.toInt()
        }
    }
}
