package com.moe.starflow.telemetry

import com.moe.starflow.data.PipelineTraceEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * 紧凑短键 JSON 编解码器（零 Room Schema 迁移，向后兼容 v1/v2 `trace_json`）。
 *
 * 字段缩写：
 * - 根对象：`v` 版本、`d` 丢弃 span 数、`rt` runTag、`bm` breakerMs、`dg` diagSummary、`mt` TraceGroupMeta、`s` spans 数组
 * - `mt` 元信息：`bk` bookKey、`bt` bookTitle、`ci` chapterIndex、`cl` chapterLabel、`si` sessionId、`rk` runKind、`pr` pageRange
 * - span 对象：`l` lane、`k` kind、`t` label、`a` startMs、`b` endMs、`th` thread、`lk` lockState、`f` fn、`n` note、`p` pageLabel、`st` stage
 */
object PipelineTraceCodec {
    const val SCHEMA_VERSION = 2

    fun encodeSpans(
        spans: List<TraceSpan>,
        droppedSpans: Int = 0,
        runTag: String = "",
        breakerMs: Long = -1L,
        diagSummary: String = "",
        meta: TraceGroupMeta = TraceGroupMeta(),
    ): String {
        val root = JSONObject()
        root.put("v", SCHEMA_VERSION)
        if (droppedSpans > 0) root.put("d", droppedSpans)
        if (runTag.isNotEmpty()) root.put("rt", runTag)
        if (breakerMs >= 0L) root.put("bm", breakerMs)
        if (diagSummary.isNotEmpty()) root.put("dg", diagSummary)
        if (!meta.isEmpty()) {
            val mt = JSONObject()
            if (meta.bookKey.isNotEmpty()) mt.put("bk", meta.bookKey)
            if (meta.bookTitle.isNotEmpty()) mt.put("bt", meta.bookTitle)
            if (meta.chapterIndex >= 0) mt.put("ci", meta.chapterIndex)
            if (meta.chapterLabel.isNotEmpty()) mt.put("cl", meta.chapterLabel)
            if (meta.sessionId.isNotEmpty()) mt.put("si", meta.sessionId)
            if (meta.runKind.isNotEmpty()) mt.put("rk", meta.runKind)
            if (meta.pageRange.isNotEmpty()) mt.put("pr", meta.pageRange)
            root.put("mt", mt)
        }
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
            if (span.pageLabel.isNotEmpty()) obj.put("p", span.pageLabel)
            if (span.stage.isNotEmpty()) obj.put("st", span.stage)
            arr.put(obj)
        }
        root.put("s", arr)
        return root.toString()
    }

    data class DecodedPayload(
        val spans: List<TraceSpan>,
        val droppedSpans: Int,
        val runTag: String = "",
        val breakerMs: Long = -1L,
        val diagSummary: String = "",
        val meta: TraceGroupMeta = TraceGroupMeta(),
    )

    fun decodeSpans(rawJson: String?): DecodedPayload? {
        if (rawJson.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(rawJson)
            val arr = root.optJSONArray("s") ?: return null
            val dropped = root.optInt("d", 0).coerceAtLeast(0)
            val runTag = root.optString("rt", "")
            val breakerMs = root.optLong("bm", -1L)
            val diagSummary = root.optString("dg", "")
            val mtObj = root.optJSONObject("mt")
            val meta = if (mtObj != null) {
                TraceGroupMeta(
                    bookKey = mtObj.optString("bk", ""),
                    bookTitle = mtObj.optString("bt", ""),
                    chapterIndex = mtObj.optInt("ci", -1),
                    chapterLabel = mtObj.optString("cl", ""),
                    sessionId = mtObj.optString("si", ""),
                    runKind = mtObj.optString("rk", ""),
                    pageRange = mtObj.optString("pr", ""),
                )
            } else {
                TraceGroupMeta()
            }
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
                    pageLabel = obj.optString("p", ""),
                    stage = obj.optString("st", ""),
                )
            }
            DecodedPayload(
                spans = list,
                droppedSpans = dropped,
                runTag = runTag,
                breakerMs = breakerMs,
                diagSummary = diagSummary,
                meta = meta,
            )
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
        traceJson = encodeSpans(
            spans = snapshot.spans,
            droppedSpans = snapshot.droppedSpans,
            runTag = snapshot.runTag,
            breakerMs = snapshot.breakerMs,
            diagSummary = snapshot.diagSummary,
            meta = snapshot.meta,
        ),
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
            runTag = decoded.runTag,
            breakerMs = decoded.breakerMs,
            diagSummary = decoded.diagSummary,
            meta = decoded.meta,
        )
    }

    /** 供详情页「复制 / 导出 JSON」使用的人类可读完整 JSON。 */
    fun toPrettyExportJson(snapshot: PipelineTraceSnapshot): String {
        val root = JSONObject()
        root.put("id", snapshot.id)
        if (snapshot.runTag.isNotEmpty()) root.put("runTag", snapshot.runTag)
        root.put("module", snapshot.module)
        root.put("mode", snapshot.mode)
        root.put("title", snapshot.title)
        root.put("engineSummary", snapshot.engineSummary)
        root.put("status", snapshot.status)
        root.put("totalMs", snapshot.totalMs)
        root.put("ttfpMs", snapshot.ttfpMs)
        if (snapshot.breakerMs >= 0L) root.put("breakerMs", snapshot.breakerMs)
        root.put("apiCalls", snapshot.apiCalls)
        root.put("createdAt", snapshot.createdAt)
        val diag = PipelineDiagnosticExporter.buildDiagnosisSummary(snapshot)
        if (diag.isNotEmpty()) root.put("diagSummary", diag)
        if (!snapshot.meta.isEmpty()) {
            root.put(
                "meta",
                JSONObject().apply {
                    if (snapshot.meta.bookKey.isNotEmpty()) put("bookKey", snapshot.meta.bookKey)
                    if (snapshot.meta.bookTitle.isNotEmpty()) put("bookTitle", snapshot.meta.bookTitle)
                    if (snapshot.meta.chapterIndex >= 0) put("chapterIndex", snapshot.meta.chapterIndex)
                    if (snapshot.meta.chapterLabel.isNotEmpty()) put("chapterLabel", snapshot.meta.chapterLabel)
                    if (snapshot.meta.sessionId.isNotEmpty()) put("sessionId", snapshot.meta.sessionId)
                    if (snapshot.meta.runKind.isNotEmpty()) put("runKind", snapshot.meta.runKind)
                    if (snapshot.meta.pageRange.isNotEmpty()) put("pageRange", snapshot.meta.pageRange)
                },
            )
        }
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
                    .apply {
                        if (s.pageLabel.isNotEmpty()) put("page", s.pageLabel)
                        if (s.stage.isNotEmpty()) put("stage", s.stage)
                    }
            )
        }
        root.put("spans", arr)
        return root.toString(2)
    }
}
