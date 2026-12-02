package com.moe.starflow.telemetry

import com.moe.starflow.data.PipelineTraceEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * 紧凑短键 JSON 编解码器（单次 12–18 个 span 约 0.6–1.1 KB）。
 *
 * 字段缩写：
 * - 根对象：`v` 版本、`d` 被截断丢弃的 span 数、`s` spans 数组
 * - span 对象：`l` lane、`k` kind、`t` label、`a` startMs、`b` endMs、`th` thread、`lk` lockState、`f` fn、`n` note
 */
object PipelineTraceCodec {
    const val SCHEMA_VERSION = 1

    fun encodeSpans(spans: List<TraceSpan>, droppedSpans: Int = 0): String {
        val root = JSONObject()
        root.put("v", SCHEMA_VERSION)
        if (droppedSpans > 0) root.put("d", droppedSpans)
        val arr = JSONArray()
        for (span in spans) {
            val obj = JSONObject()
            obj.put("l", span.lane)
            obj.put("k", span.kind.code)
            obj.put("t", span.label)
            obj.put("a", span.startMs.coerceAtLeast(0L))
            obj.put("b", span.endMs.coerceAtLeast(span.startMs.coerceAtLeast(0L)))
            if (span.thread.isNotEmpty()) obj.put("th", span.thread)
            if (span.lockState.isNotEmpty()) obj.put("lk", span.lockState)
            if (span.fn.isNotEmpty()) obj.put("f", span.fn)
            if (span.note.isNotEmpty()) obj.put("n", span.note)
            arr.put(obj)
        }
        root.put("s", arr)
        return root.toString()
    }

    data class DecodedPayload(
        val spans: List<TraceSpan>,
        val droppedSpans: Int,
    )

    fun decodeSpans(rawJson: String?): DecodedPayload? {
        if (rawJson.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(rawJson)
            val arr = root.optJSONArray("s") ?: return null
            val dropped = root.optInt("d", 0).coerceAtLeast(0)
            val list = ArrayList<TraceSpan>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val lane = obj.optString("l", "").ifBlank { TraceLane.API }
                val kind = TraceSpanKind.fromCode(obj.optString("k", "API"))
                val label = obj.optString("t", "").ifBlank { kind.code }
                val startMs = obj.optLong("a", 0L).coerceAtLeast(0L)
                val endMs = obj.optLong("b", startMs).coerceAtLeast(startMs)
                list += TraceSpan(
                    lane = lane,
                    kind = kind,
                    label = label,
                    startMs = startMs,
                    endMs = endMs,
                    thread = obj.optString("th", ""),
                    lockState = obj.optString("lk", ""),
                    fn = obj.optString("f", ""),
                    note = obj.optString("n", ""),
                )
            }
            DecodedPayload(spans = list, droppedSpans = dropped)
        }.getOrNull()
    }

    fun toEntity(snapshot: PipelineTraceSnapshot): PipelineTraceEntity = PipelineTraceEntity(
        id = snapshot.id,
        module = snapshot.module,
        mode = snapshot.mode,
        title = snapshot.title,
        engineSummary = snapshot.engineSummary,
        totalMs = snapshot.totalMs.coerceAtLeast(0L),
        ttfpMs = snapshot.ttfpMs.coerceAtLeast(0L),
        apiCalls = snapshot.apiCalls.coerceAtLeast(0),
        status = snapshot.status,
        createdAt = snapshot.createdAt,
        traceJson = encodeSpans(snapshot.spans, snapshot.droppedSpans),
    )

    fun fromEntity(entity: PipelineTraceEntity): PipelineTraceSnapshot? {
        val decoded = decodeSpans(entity.traceJson) ?: return null
        return PipelineTraceSnapshot(
            id = entity.id,
            module = entity.module,
            mode = entity.mode,
            title = entity.title,
            engineSummary = entity.engineSummary,
            totalMs = entity.totalMs.coerceAtLeast(0L),
            ttfpMs = entity.ttfpMs.coerceAtLeast(0L),
            apiCalls = entity.apiCalls.coerceAtLeast(0),
            status = entity.status,
            createdAt = entity.createdAt,
            spans = decoded.spans,
            droppedSpans = decoded.droppedSpans,
        )
    }

    /** 供详情页「复制 / 导出 JSON」使用的人类可读完整 JSON。 */
    fun toPrettyExportJson(snapshot: PipelineTraceSnapshot): String {
        val root = JSONObject()
        root.put("id", snapshot.id)
        root.put("module", snapshot.module)
        root.put("mode", snapshot.mode)
        root.put("title", snapshot.title)
        root.put("engineSummary", snapshot.engineSummary)
        root.put("status", snapshot.status)
        root.put("totalMs", snapshot.totalMs)
        root.put("ttfpMs", snapshot.ttfpMs)
        root.put("apiCalls", snapshot.apiCalls)
        root.put("createdAt", snapshot.createdAt)
        if (snapshot.droppedSpans > 0) root.put("droppedSpans", snapshot.droppedSpans)
        val arr = JSONArray()
        for (s in snapshot.spans) {
            arr.put(
                JSONObject()
                    .put("lane", s.lane)
                    .put("kind", s.kind.code)
                    .put("label", s.label)
                    .put("startMs", s.startMs)
                    .put("endMs", s.endMs)
                    .put("durationMs", s.durationMs)
                    .put("thread", s.thread)
                    .put("lock", s.lockState)
                    .put("fn", s.fn)
                    .put("note", s.note)
            )
        }
        root.put("spans", arr)
        return root.toString(2)
    }
}
