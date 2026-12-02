package com.moe.starflow.telemetry

/** 全应用 4 大工作流模块标识（用于存储、筛选与泳道模板）。 */
object PipelineModule {
    const val MANGA_READER = "manga_reader"
    const val MANGA_FLOATING = "manga_floating"
    const val GAME_FLOATING = "game_floating"
    const val TEXT_PAGE = "text_page"
    const val NOVEL_READER = "novel_reader"

    val ALL: List<String> = listOf(MANGA_READER, MANGA_FLOATING, GAME_FLOATING, TEXT_PAGE, NOVEL_READER)
}

/** 甘特图泳道标识。 */
object TraceLane {
    const val SCHEDULE = "sched"
    const val LOCK = "lock"
    const val OCR = "ocr"
    const val ERASE = "erase"
    const val CACHE = "cache"
    const val API = "api"
    const val SR = "sr"
    const val RENDER = "render"
}

/** 色块语义类型（决定颜色与条纹样式）。 */
enum class TraceSpanKind(val code: String) {
    LOCK("LOCK"),
    OCR("OCR"),
    ERASE("ERASE"),
    API("API"),
    SR("SR"),
    RENDER("RENDER"),
    CACHE("CACHE"),
    POLL("POLL"),
    WAIT("WAIT");

    companion object {
        fun fromCode(code: String?): TraceSpanKind =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: API
    }
}

/** 单次追踪执行状态。 */
object TraceStatus {
    const val SUCCESS = "SUCCESS"
    const val PARTIAL = "PARTIAL"
    const val CACHE_HIT = "CACHE_HIT"
    const val OCR_ONLY = "OCR_ONLY"
    const val FAILED = "FAILED"
    const val CANCELLED = "CANCELLED"
}

/**
 * 单条耗时阶段事件（全部时间戳均相对该次追踪起点，单位毫秒）。
 */
data class TraceSpan(
    val lane: String,
    val kind: TraceSpanKind,
    val label: String,
    val startMs: Long,
    val endMs: Long,
    val thread: String = "",
    val lockState: String = "",
    val fn: String = "",
    val note: String = "",
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/**
 * 完整追踪快照（同时对应数据库行与内存甘特图数据模型）。
 */
data class PipelineTraceSnapshot(
    val id: Long = 0L,
    val module: String,
    val mode: String,
    val title: String,
    val engineSummary: String,
    val totalMs: Long,
    val ttfpMs: Long,
    val apiCalls: Int,
    val status: String,
    val createdAt: Long,
    val spans: List<TraceSpan>,
    val droppedSpans: Int = 0,
)

/**
 * 统一的 `pipeline_trace_link.record_key` 规范键构造器。
 * 读写两端一律复用本对象，确保阅读器、作品数据页、历史详情与悬浮窗 100% 对齐。
 */
object PipelineTraceKeys {
    fun mangaPagePrefix(mangaKey: String): String = "manga:$mangaKey:"
    fun mangaPage(mangaKey: String, pageIndex: Int): String = "manga:$mangaKey:$pageIndex"
    fun history(historyId: Long): String = "history:$historyId"
    fun textRecord(recordId: Long): String = "text:$recordId"
    fun novelChapter(novelKey: String, chapterIndex: Int): String = "novel:$novelKey:$chapterIndex"
    fun novelImage(novelKey: String, chapterIndex: Int, paraIndex: Int): String =
        "novel_img:$novelKey:$chapterIndex:$paraIndex"
}
