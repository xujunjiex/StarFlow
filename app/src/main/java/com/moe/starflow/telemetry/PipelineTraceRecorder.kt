package com.moe.starflow.telemetry

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 线程安全的单调时钟管线耗时采集器。
 *
 * 特性：
 * - 基于 `SystemClock.elapsedRealtime()`（可注入自定义时钟供单测控制），不受系统校时回跳影响；
 * - 所有写入受轻量内部锁保护，支持 `OcrLock` / 预擦除 / API / 渲染多线程并发记录；
 * - 单次上限 [MAX_SPANS]（120 条），防御异常高频重试或流式循环打爆存储；
 * - 支持记录 `startElapsedMs`，供异步后置任务（如漫画自动超分 `SrProcessor`）计算精确相对坐标并迟到追加。
 */
class PipelineTraceRecorder(
    val module: String,
    @Volatile var mode: String,
    @Volatile var title: String,
    @Volatile var engineSummary: String = "",
    private val monotonicClockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    initialStartElapsedMs: Long? = null,
) {
    companion object {
        const val MAX_SPANS = 120
    }

    val startElapsedMs: Long = initialStartElapsedMs ?: monotonicClockMs()
    val createdAtWallMs: Long = wallClockMs()

    private val lock = Any()
    private val spans = ArrayList<TraceSpan>(16)
    private var droppedSpans = 0
    private var ttfpMs = 0L
    private var apiCalls = 0

    inner class SpanHandle internal constructor(
        private val lane: String,
        private val kind: TraceSpanKind,
        private val label: String,
        private val startOffsetMs: Long,
        private val thread: String,
        private val lockState: String,
        private val fn: String,
        private val baseNote: String,
    ) {
        private val ended = AtomicBoolean(false)

        fun end(extraNote: String? = null, overrideLabel: String? = null) {
            if (!ended.compareAndSet(false, true)) return
            val endOffset = elapsedNowMs().coerceAtLeast(startOffsetMs)
            val finalNote = when {
                extraNote.isNullOrBlank() -> baseNote
                baseNote.isBlank() -> extraNote
                else -> "$baseNote · $extraNote"
            }
            addSpanInternal(
                TraceSpan(
                    lane = lane,
                    kind = kind,
                    label = overrideLabel?.takeIf { it.isNotBlank() } ?: label,
                    startMs = startOffsetMs,
                    endMs = endOffset,
                    thread = thread,
                    lockState = lockState,
                    fn = fn,
                    note = finalNote,
                )
            )
        }
    }

    fun elapsedNowMs(): Long = (monotonicClockMs() - startElapsedMs).coerceAtLeast(0L)

    fun beginSpan(
        lane: String,
        kind: TraceSpanKind,
        label: String,
        thread: String = currentThreadShortName(),
        lockState: String = "",
        fn: String = "",
        note: String = "",
    ): SpanHandle = SpanHandle(
        lane = lane,
        kind = kind,
        label = label,
        startOffsetMs = elapsedNowMs(),
        thread = thread,
        lockState = lockState,
        fn = fn,
        baseNote = note,
    )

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
            )
        )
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
    ) {
        val s = (startElapsed - startElapsedMs).coerceAtLeast(0L)
        val e = (endElapsed - startElapsedMs).coerceAtLeast(s)
        recordSpan(lane, kind, label, s, e, thread, lockState, fn, note)
    }

    /** 仅记录首次首屏/首包时刻（多次调用保留最早一次）。 */
    fun markTtfp(atMs: Long = elapsedNowMs()) {
        val clamped = atMs.coerceAtLeast(0L)
        synchronized(lock) {
            if (ttfpMs == 0L && clamped > 0L) {
                ttfpMs = clamped
            }
        }
    }

    fun incrementApiCalls(delta: Int = 1) {
        if (delta <= 0) return
        synchronized(lock) { apiCalls += delta }
    }

    fun buildSnapshot(status: String): PipelineTraceSnapshot {
        val nowOffset = elapsedNowMs()
        return synchronized(lock) {
            val copy = spans.sortedWith(compareBy<TraceSpan> { it.startMs }.thenBy { it.endMs })
            val maxSpanEnd = copy.maxOfOrNull { it.endMs } ?: 0L
            val total = maxOf(nowOffset, maxSpanEnd)
            val effectiveTtfp = if (ttfpMs > 0L) ttfpMs.coerceAtMost(total) else total
            PipelineTraceSnapshot(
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
            )
        }
    }

    private fun addSpanInternal(span: TraceSpan) {
        synchronized(lock) {
            if (spans.size < MAX_SPANS) {
                spans += span
            } else {
                droppedSpans++
            }
        }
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
