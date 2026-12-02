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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 原生 1×–12× 双指缩放多泳道甘特图控件。
 *
 * 特性：
 * - 左侧固定泳道名列（[laneLabelWidthPx]），右侧时间轴支持双指焦点锚定缩放、双击 `1×↔4×` 与惯性横滑；
 * - 纵向上若单泳道并发子行较多，自动支持垂直滚动；
 * - 点击任意色块回调 [onBarSelected] 并高亮选中边框；
 * - 零 WebView 依赖，明暗主题自适应。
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
        axisHeightPx = dp(28f),
        laneLabelWidthPx = dp(96f),
        subRowHeightPx = dp(30f),
        barHeightPx = dp(22f),
        lanePadVerticalPx = dp(6f),
        minBarWidthPx = dp(12f),
    )

    private var snapshot: PipelineTraceSnapshot? = null
    private var layoutResult: PipelineGanttLayout.Result? = null
    private var zoom: Float = 1f
    private var scrollXOffset: Float = 0f
    private var scrollYOffset: Float = 0f
    private var selectedBarIndex: Int = -1

    var onZoomChanged: ((Float) -> Unit)? = null
    var onBarSelected: ((PipelineGanttLayout.PlacedBar?) -> Unit)? = null

    private val scroller = OverScroller(context)
    private val rectF = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stickyBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1f) }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1f) }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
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
    private val axisTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = sp(10.5f) }
    private val laneTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(11.5f)
        isFakeBoldText = true
    }
    private val barTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(10.5f)
        isFakeBoldText = true
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val w = width.toFloat()
            if (w <= metrics.laneLabelWidthPx) return false
            val oldZoom = zoom
            val nextZoom = (zoom * detector.scaleFactor).coerceIn(PipelineGanttLayout.MIN_ZOOM, PipelineGanttLayout.MAX_ZOOM)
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
            val maxSX = maxScrollX()
            val maxSY = maxScrollY()
            scrollXOffset = (scrollXOffset + distanceX).coerceIn(0f, maxSX)
            scrollYOffset = (scrollYOffset + distanceY).coerceIn(0f, maxSY)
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

    fun setTrace(trace: PipelineTraceSnapshot?) {
        snapshot = trace
        zoom = 1f
        scrollXOffset = 0f
        scrollYOffset = 0f
        selectedBarIndex = if (trace != null && trace.spans.isNotEmpty()) 0 else -1
        recomputeLayout()
        onZoomChanged?.invoke(zoom)
        onBarSelected?.invoke(layoutResult?.bars?.firstOrNull { it.index == selectedBarIndex })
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
        // 避免底部 BottomSheet 在用户捏合缩放或横向拖拽甘特图时误收起
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.pointerCount > 1) {
            parent?.requestDisallowInterceptTouchEvent(true)
        } else if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        val scaled = scaleDetector.onTouchEvent(event)
        val gestured = if (!scaleDetector.isInProgress) gestureDetector.onTouchEvent(event) else true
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

        // 1. Timeline scrollable area (clipped right of sticky lane labels and below axis)
        canvas.save()
        canvas.clipRect(labelW, axisH, viewW, viewH)
        canvas.translate(labelW - scrollXOffset, -scrollYOffset)

        // Vertical grid lines
        for (tick in res.ticksMs) {
            val x = (tick.toFloat() / res.maxTimeMs.toFloat()) * res.trackWidthPx
            canvas.drawLine(x, axisH, x, max(res.totalContentHeightPx, viewH + scrollYOffset), gridPaint)
        }

        // Horizontal lane dividers
        for (lane in res.lanes) {
            val y = lane.topPx + lane.heightPx
            canvas.drawLine(0f, y, res.trackWidthPx, y, gridPaint)
        }

        // Bars
        val radius = dp(5f)
        val padH = dp(5f)
        for (bar in res.bars) {
            if (bar.bottomPx - scrollYOffset < axisH || bar.topPx - scrollYOffset > viewH) continue
            if (bar.rightPx - scrollXOffset < 0f || bar.leftPx - scrollXOffset > viewW - labelW) continue
            rectF.set(bar.leftPx, bar.topPx, bar.rightPx, bar.bottomPx)

            when (bar.span.kind) {
                TraceSpanKind.WAIT -> {
                    barPaint.color = if (darkMode) 0x22FFFFFF else 0x16000000
                    canvas.drawRoundRect(rectF, radius, radius, barPaint)
                    canvas.save()
                    canvas.clipRect(rectF)
                    var hx = rectF.left - rectF.height()
                    while (hx < rectF.right) {
                        canvas.drawLine(hx, rectF.bottom, hx + rectF.height(), rectF.top, hatchPaint)
                        hx += dp(7f)
                    }
                    canvas.restore()
                    barStrokePaint.color = if (darkMode) 0x669EA7B3 else 0x6659636E
                    canvas.drawRoundRect(rectF, radius, radius, barStrokePaint)
                    barTextPaint.color = if (darkMode) 0xFFE6EDF3.toInt() else 0xFF1F2328.toInt()
                }
                TraceSpanKind.LOCK -> {
                    barPaint.color = if (darkMode) 0x448B949E else 0x336E7781
                    canvas.drawRoundRect(rectF, radius, radius, barPaint)
                    barStrokePaint.color = if (darkMode) 0x888B949E.toInt() else 0x886E7781.toInt()
                    canvas.drawRoundRect(rectF, radius, radius, barStrokePaint)
                    barTextPaint.color = if (darkMode) 0xFFE6EDF3.toInt() else 0xFF1F2328.toInt()
                }
                else -> {
                    barPaint.color = colorForKind(bar.span.kind)
                    canvas.drawRoundRect(rectF, radius, radius, barPaint)
                    barTextPaint.color = 0xFFFFFFFF.toInt()
                }
            }

            if (bar.index == selectedBarIndex) {
                canvas.drawRoundRect(rectF, radius, radius, selectedPaint)
            }

            val availW = bar.widthPx - padH * 2f
            if (availW > dp(16f)) {
                val durLabel = if (availW > dp(92f)) " ${bar.span.durationMs}ms" else ""
                val text = TextUtils.ellipsize(bar.span.label + durLabel, barTextPaint, availW, TextUtils.TruncateAt.END)
                val baseline = rectF.centerY() - (barTextPaint.descent() + barTextPaint.ascent()) / 2f
                canvas.drawText(text, 0, text.length, rectF.left + padH, baseline, barTextPaint)
            }
        }

        // TTFP dashed marker
        if (res.ttfpX >= 0f) {
            canvas.drawLine(res.ttfpX, axisH, res.ttfpX, max(res.totalContentHeightPx, viewH + scrollYOffset), ttfpPaint)
        }
        canvas.restore()

        // 2. Sticky left lane headers (clipped below axis)
        canvas.save()
        canvas.clipRect(0f, axisH, labelW, viewH)
        canvas.drawRect(0f, axisH, labelW, viewH, stickyBgPaint)
        canvas.translate(0f, -scrollYOffset)
        for (lane in res.lanes) {
            val y = lane.topPx + lane.heightPx
            canvas.drawLine(0f, y, labelW, y, gridPaint)
            val label = TextUtils.ellipsize(lane.spec.defaultTitle, laneTextPaint, labelW - dp(12f), TextUtils.TruncateAt.END)
            val baseline = lane.topPx + lane.heightPx / 2f - (laneTextPaint.descent() + laneTextPaint.ascent()) / 2f
            canvas.drawText(label, 0, label.length, dp(8f), baseline, laneTextPaint)
        }
        canvas.restore()

        // 3. Top fixed time axis bar
        canvas.drawRect(0f, 0f, viewW, axisH, stickyBgPaint)
        canvas.drawLine(0f, axisH, viewW, axisH, dividerPaint)
        val axisBase = axisH / 2f - (axisTextPaint.descent() + axisTextPaint.ascent()) / 2f
        canvas.drawText("泳道", dp(8f), axisBase, axisTextPaint)

        canvas.save()
        canvas.clipRect(labelW, 0f, viewW, axisH)
        canvas.translate(labelW - scrollXOffset, 0f)
        for ((idx, tick) in res.ticksMs.withIndex()) {
            val x = (tick.toFloat() / res.maxTimeMs.toFloat()) * res.trackWidthPx
            val label = PipelineGanttLayout.formatTickLabel(tick, res.maxTimeMs, res.tickStepMs)
            val tw = axisTextPaint.measureText(label)
            val drawX = when (idx) {
                0 -> x + dp(2f)
                res.ticksMs.lastIndex -> x - tw - dp(2f)
                else -> x - tw / 2f
            }
            canvas.drawText(label, drawX, axisBase, axisTextPaint)
        }
        if (res.ttfpX >= 0f) {
            val badgeText = "TTFP ${snapshot?.ttfpMs ?: 0}ms"
            val bw = axisTextPaint.measureText(badgeText) + dp(8f)
            val bx = (res.ttfpX - bw / 2f).coerceIn(0f, max(0f, res.trackWidthPx - bw))
            barPaint.color = if (darkMode) 0xFF2EA043.toInt() else 0xFF1A7F37.toInt()
            rectF.set(bx, dp(4f), bx + bw, axisH - dp(4f))
            canvas.drawRoundRect(rectF, dp(4f), dp(4f), barPaint)
            barTextPaint.color = 0xFFFFFFFF.toInt()
            val bBase = rectF.centerY() - (barTextPaint.descent() + barTextPaint.ascent()) / 2f
            canvas.drawText(badgeText, rectF.left + dp(4f), bBase, barTextPaint)
        }
        canvas.restore()

        // Vertical separator between sticky column and timeline
        canvas.drawLine(labelW, 0f, labelW, viewH, dividerPaint)
    }

    private fun applyPalette() {
        val dark = darkMode
        bgPaint.color = if (dark) 0xFF12161C.toInt() else 0xFFF7F9FC.toInt()
        stickyBgPaint.color = if (dark) 0xFF181E26.toInt() else 0xFFFFFFFF.toInt()
        dividerPaint.color = if (dark) 0xFF30363D.toInt() else 0xFFD0D7DE.toInt()
        gridPaint.color = if (dark) 0xFF222831.toInt() else 0xFFEAEFF4.toInt()
        hatchPaint.color = if (dark) 0x558B949E else 0x4459636E
        selectedPaint.color = if (dark) 0xFFFFFFFF.toInt() else 0xFF0F172A.toInt()
        ttfpPaint.color = if (dark) 0xFF3FB950.toInt() else 0xFF1A7F37.toInt()
        axisTextPaint.color = if (dark) 0xFF9EA7B3.toInt() else 0xFF59636E.toInt()
        laneTextPaint.color = if (dark) 0xFFE6EDF3.toInt() else 0xFF1F2328.toInt()
    }

    private fun colorForKind(kind: TraceSpanKind): Int {
        val dark = darkMode
        return when (kind) {
            TraceSpanKind.OCR -> if (dark) 0xFF388BFD.toInt() else 0xFF0969DA.toInt()
            TraceSpanKind.API -> if (dark) 0xFF8957E5.toInt() else 0xFF7C3AED.toInt()
            TraceSpanKind.ERASE -> if (dark) 0xFFD97706.toInt() else 0xFFC2410C.toInt()
            TraceSpanKind.SR -> if (dark) 0xFF2EA043.toInt() else 0xFF15803D.toInt()
            TraceSpanKind.RENDER -> if (dark) 0xFF0891B2.toInt() else 0xFF0E7490.toInt()
            TraceSpanKind.CACHE -> if (dark) 0xFFCA8A04.toInt() else 0xFFB45309.toInt()
            TraceSpanKind.POLL -> if (dark) 0xFF16A34A.toInt() else 0xFF15803D.toInt()
            TraceSpanKind.LOCK, TraceSpanKind.WAIT -> 0xFF6B7280.toInt()
        }
    }
}
