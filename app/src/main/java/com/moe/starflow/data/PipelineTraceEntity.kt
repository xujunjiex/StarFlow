package com.moe.starflow.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 全应用翻译/识别/擦除/超分管线的单次执行耗时追踪主表。
 *
 * 每条记录对应一次独立执行（单页翻译、多页合批、截屏翻译、游戏自动翻译、文本翻译或小说章节批），
 * [traceJson] 采用短键紧凑 JSON（约 0.6–1.2 KB），供原生双指缩放甘特图随时复盘。
 */
@Entity(
    tableName = "pipeline_trace",
    indices = [
        Index(value = ["module", "created_at"], name = "index_pipeline_trace_module_created_at"),
        Index(value = ["created_at"], name = "index_pipeline_trace_created_at"),
    ],
)
data class PipelineTraceEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val module: String,
    val mode: String,
    val title: String,
    @ColumnInfo(name = "engine_summary")
    val engineSummary: String,
    @ColumnInfo(name = "total_ms")
    val totalMs: Long,
    @ColumnInfo(name = "ttfp_ms")
    val ttfpMs: Long,
    @ColumnInfo(name = "api_calls")
    val apiCalls: Int,
    val status: String,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "trace_json")
    val traceJson: String,
)

/**
 * 业务记录键到 [PipelineTraceEntity.id] 的轻量关联表。
 *
 * 多页合批（如漫画 K=3）或小说整批仅写入 1 份 [PipelineTraceEntity]，
 * 再通过本表挂接多个 [recordKey]，避免 JSON 重复存储并支持同页多次重翻对比。
 */
@Entity(
    tableName = "pipeline_trace_link",
    primaryKeys = ["record_key", "trace_id"],
    indices = [
        Index(value = ["trace_id"], name = "index_pipeline_trace_link_trace_id"),
    ],
)
data class PipelineTraceLinkEntity(
    @ColumnInfo(name = "record_key")
    val recordKey: String,
    @ColumnInfo(name = "trace_id")
    val traceId: Long,
)
