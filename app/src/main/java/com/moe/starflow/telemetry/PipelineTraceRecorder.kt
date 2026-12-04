package com.moe.starflow.telemetry

import android.os.SystemClock
import com.moe.starflow.utils.LogDomain
import com.moe.starflow.utils.TraceLogScope
import com.moe.starflow.utils.TraceRunTagGenerator
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 线程安全的单调时钟管线耗时采集器。
 *
 * 特性：
 * - 基于 `SystemClock.elapsedRealtime()`（可注入自定义时钟供单测控制），不受系统校时回跳影响；
 * - 每次创建自动生成短号 [runTag]（如 `r42`），配合 `TraceLogContext` 实现甘特图 ↔ 日志双向强关联；
 * - 单页上限 [MAX_SPANS]（120 条），连续流水线 Run Segment 支持 [MAX_SEGMENT_SPANS]（240 条）与 [shouldSplitSegment] 自动切段；
 * - 原生支持 [recordError]、[recordFallback] 与 [markBreaker] 故障/降级/熔断事件采集。
 */
class PipelineTraceRecorder(
    val module: String,
    @Volatile var mode: String,
    @Volatile var title: String,
    @Volatile var engineSummary: String = "",
    private val monotonicClockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    initialStartElapsedMs: Long? = null,
    val maxSpans: Int = MAX_SPANS,
    @Volatile var meta: TraceGroupMeta = TraceGroupMeta(),
    initialRunTag: String? = null,
) {
    companion object {
        const val MAX_SPANS = 120
        const val MAX_SEGMENT_SPANS = 240
    }

    val runTag: String = initialRunTag?.takeIf { it.isNotBlank() } ?: TraceRunTagGenerator.next()
    val startElapsedMs: Long = initialStartElapsedMs ?: monotonicClockMs()
    val createdAtWallMs: Long = wallClockMs()

    private val lock = Any()
    private val spans = ArrayList<TraceSpan>(16)
    private val openHandles = LinkedHashSet<SpanHandle>()
    private var droppedSpans = 0
    private var ttfpMs = -1L
    private var breakerMs = -1L
    private var diagSummaryOverride = ""
    private var apiCalls = 0

    fun logScope(domain: LogDomain = defaultLogDomain(module), stage: String = ""): TraceLogScope =
        TraceLogScope(runTag = runTag, domain = domain, stage = stage)

    inner class SpanHandle internal constructor(
        private val lane: String,
        private val kind: TraceSpanKind,
        private val label: String,
        private val startOffsetMs: Long,
        private val thread: String,
        private val lockState: String,
        private val fn: String,
        private val baseNote: String,
        private val pageLabel: String,
        private val stage: String,
    ) {
        private val ended = AtomicBoolean(false)

        fun end(
            extraNote: String? = null,
            overrideLabel: String? = null,
            overrideKind: TraceSpanKind? = null,
        ) {
            if (!ended.compareAndSet(false, true)) return
            val endOffset = elapsedNowMs().coerceAtLeast(startOffsetMs)
            finishAt(endOffset, extraNote, overrideLabel, overrideKind)
        }

        internal fun autoCloseAt(endOffsetMs: Long) {
            if (!ended.compareAndSet(false, true)) return
            finishAt(endOffsetMs.coerceAtLeast(startOffsetMs), extraNote = "未显式关闭/中断", overrideLabel = null, overrideKind = null)
        }

        private fun finishAt(
            endOffset: Long,
            extraNote: String?,
            overrideLabel: String?,
            overrideKind: TraceSpanKind?,
        ) {
            val finalNote = when {
                extraNote.isNullOrBlank() -> baseNote
                baseNote.isBlank() -> extraNote
                else -> "$baseNote · $extraNote"
            }
            synchronized(lock) {
                openHandles.remove(this)
                val span = TraceSpan(
                    lane = lane,
                    kind = overrideKind ?: kind,
                    label = overrideLabel?.takeIf { it.isNotBlank() } ?: label,
                    startMs = startOffsetMs,
                    endMs = endOffset,
                    thread = thread,
                    lockState = lockState,
                    fn = fn,
                    note = finalNote,
                    pageLabel = pageLabel,
                    stage = stage,
                )
                if (spans.size < maxSpans) {
                    spans += span
                } else {
                    droppedSpans++
                }
            }
        }
    }

    fun elapsedNowMs(): Long = (monotonicClockMs() - startElapsedMs).coerceAtLeast(0L)

    fun spanCount(): Int = synchronized(lock) { spans.size }

    fun hasErrorSpan(): Boolean = synchronized(lock) { spans.any { it.kind == TraceSpanKind.ERROR } }

    /** 连续流水线 Run Segment 达到安全阈值时返回 true，提示调用方按页界封口并续开下一段。 */
    fun shouldSplitSegment(headroom: Int = 12): Boolean = synchronized(lock) {
        spans.size >= (maxSpans - headroom).coerceAtLeast(16)
    }

    fun beginSpan(
        lane: String,
        kind: TraceSpanKind,
        label: String,
        thread: String = currentThreadShortName(),
        lockState: String = "",
        fn: String = "",
        note: String = "",
        pageLabel: String = "",
        stage: String = "",
    ): SpanHandle = SpanHandle(
        lane = lane,
        kind = kind,
        label = label,
        startOffsetMs = elapsedNowMs(),
        thread = thread,
        lockState = lockState,
        fn = fn,
        baseNote = note,
        pageLabel = pageLabel,
        stage = stage,
    ).also { handle ->
        synchronized(lock) { openHandles.add(handle) }
    }

    fun recordSpan(
        lane: String,
        kind: TraceSpanKind,
        label: String,
        startMs: Long,
        endMs: Long,
        thread: String = currentThreadShortName(),
        lockState: String = "",
        fn: String = "",
        note: String = "",
        pageLabel: String = "",
        stage: String = "",
    ) {
        val s = startMs.coerceAtLeast(0L)
        val e = endMs.coerceAtLeast(s)
        addSpanInternal(
            TraceSpan(
                lane = lane,
                kind = kind,
                label = label,
                startMs = s,
                endMs = e,
                thread = thread,
                lockState = lockState,
                fn = fn,
                note = note,
                pageLabel = pageLabel,
                stage = stage,
            )
        )
    }

    /** 记录故障/拦截/超时/缺模型事件色块（红色斜纹）。 */
    fun recordError(
        lane: String,
        label: String,
        note: String,
        fn: String = "",
        startMs: Long = (elapsedNowMs() - 120L).coerceAtLeast(0L),
        endMs: Long = elapsedNowMs(),
        pageLabel: String = "",
        stage: String = "",
    ) {
        recordSpan(
            lane = lane,
            kind = TraceSpanKind.ERROR,
            label = label,
            startMs = startMs,
            endMs = maxOf(endMs, startMs + 40L),
            fn = fn,
            note = note,
            pageLabel = pageLabel,
            stage = stage,
        )
    }

    /** 记录自动降级 / 拆单页 / 拆逐气泡 / 限流退避重试事件色块（琥珀虚线）。 */
    fun recordFallback(
        lane: String = TraceLane.API,
        label: String,
        note: String,
        fn: String = "",
        startMs: Long = (elapsedNowMs() - 80L).coerceAtLeast(0L),
        endMs: Long = elapsedNowMs(),
        pageLabel: String = "",
        stage: String = "FALLBACK",
    ) {
        recordSpan(
            lane = lane,
            kind = TraceSpanKind.FALLBACK,
            label = label,
            startMs = startMs,
            endMs = maxOf(endMs, startMs + 40L),
            fn = fn,
            note = note,
            pageLabel = pageLabel,
            stage = stage,
        )
    }

    /** 标记 `TranslationCircuitBreaker` 熔断竖线时刻（保留最早触发的一次）。 */
    fun markBreaker(reason: String = "", atMs: Long = elapsedNowMs()) {
        val clamped = atMs.coerceAtLeast(0L)
        synchronized(lock) {
            if (breakerMs < 0L) {
                breakerMs = clamped
            }
            if (reason.isNotBlank() && diagSummaryOverride.isBlank()) {
                diagSummaryOverride = reason
            }
        }
    }

    fun setDiagnosisSummary(summary: String) {
        synchronized(lock) { diagSummaryOverride = summary }
    }

    /** 以单调时钟绝对起止值记录（便于记录外部状态机如像素稳定等待或迟到超分）。 */
    fun recordElapsedSpan(
        lane: String,
        kind: TraceSpanKind,
        label: String,
        startElapsed: Long,
        endElapsed: Long = monotonicClockMs(),
        thread: String = currentThreadShortName(),
        lockState: String = "",
        fn: String = "",
        note: String = "",
        pageLabel: String = "",
        stage: String = "",
    ) {
        val s = (startElapsed - startElapsedMs).coerceAtLeast(0L)
        val e = (endElapsed - startElapsedMs).coerceAtLeast(s)
        recordSpan(lane, kind, label, s, e, thread, lockState, fn, note, pageLabel, stage)
    }

    /** 仅记录首次首屏/首包时刻（多次调用保留最早一次，支持 0ms 瞬时命中）。 */
    fun markTtfp(atMs: Long = elapsedNowMs()) {
        val clamped = atMs.coerceAtLeast(0L)
        synchronized(lock) {
            ttfpMs = if (ttfpMs < 0L) clamped else minOf(ttfpMs, clamped)
        }
    }

    fun incrementApiCalls(delta: Int = 1) {
        if (delta <= 0) return
        synchronized(lock) { apiCalls += delta }
    }

    fun buildSnapshot(status: String): PipelineTraceSnapshot {
        val nowOffset = elapsedNowMs()
        val dangling = synchronized(lock) { openHandles.toList() }
        for (handle in dangling) {
            handle.autoCloseAt(nowOffset)
        }
        return synchronized(lock) {
            val copy = spans.sortedWith(compareBy<TraceSpan> { it.startMs }.thenBy { it.endMs })
            val maxSpanEnd = copy.maxOfOrNull { it.endMs } ?: 0L
            val total = maxOf(nowOffset, maxSpanEnd, breakerMs.coerceAtLeast(0L))
            val effectiveTtfp = when {
                status == TraceStatus.FAILED || status == TraceStatus.CIRCUIT_BROKEN ->
                    if (ttfpMs >= 0L) ttfpMs.coerceAtMost(total) else 0L
                ttfpMs >= 0L -> ttfpMs.coerceAtMost(total)
                else -> total
            }
            val effectiveBreaker = if (breakerMs >= 0L) breakerMs.coerceAtMost(total) else -1L
            val raw = PipelineTraceSnapshot(
                module = module,
                mode = mode,
                title = title,
                engineSummary = engineSummary,
                totalMs = total,
                ttfpMs = effectiveTtfp,
                apiCalls = apiCalls,
                status = status,
                createdAt = createdAtWallMs,
                spans = copy,
                droppedSpans = droppedSpans,
                runTag = runTag,
                breakerMs = effectiveBreaker,
                diagSummary = diagSummaryOverride,
                meta = meta,
            )
            val autoDiag = PipelineDiagnosticExporter.buildDiagnosisSummary(raw)
            if (autoDiag == raw.diagSummary) raw else raw.copy(diagSummary = autoDiag)
        }
    }

    private fun addSpanInternal(span: TraceSpan) {
        synchronized(lock) {
            if (spans.size < maxSpans) {
                spans += span
            } else {
                droppedSpans++
            }
        }
    }

    private fun defaultLogDomain(module: String): LogDomain = when (module) {
        PipelineModule.MANGA_READER -> LogDomain.MANGA
        PipelineModule.NOVEL_READER -> LogDomain.NOVEL
        PipelineModule.MANGA_FLOATING -> LogDomain.SCREENSHOT
        PipelineModule.GAME_FLOATING -> LogDomain.GAME
        else -> LogDomain.SYSTEM
    }

    private fun currentThreadShortName(): String {
        val name = Thread.currentThread().name
        return when {
            name.equals("main", ignoreCase = true) -> "Main"
            name.startsWith("DefaultDispatcher-worker") -> "Coroutines.IO/Default"
            name.length > 26 -> name.take(26)
            else -> name
        }
    }
}
