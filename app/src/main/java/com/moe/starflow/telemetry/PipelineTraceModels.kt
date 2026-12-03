package com.moe.starflow.telemetry

/** 全应用 4 大视觉/长文工作流模块标识（用于存储、筛选与泳道模板；文本页不再采集）。 */
object PipelineModule {
    const val MANGA_READER = "manga_reader"
    const val MANGA_FLOATING = "manga_floating"
    const val GAME_FLOATING = "game_floating"
    const val NOVEL_READER = "novel_reader"

    /** 历史兼容常量（已从业务采集与总览 Tab 移除，仅用于容忍旧库记录反序列化）。 */
    const val TEXT_PAGE = "text_page"

    val ALL: List<String> = listOf(MANGA_READER, NOVEL_READER, MANGA_FLOATING, GAME_FLOATING)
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

/** 连续流水线执行模式标识（用于在阅读器章节下区分整章段、增量窗口、单页手动等）。 */
object TraceRunKind {
    const val SINGLE = "SINGLE"
    const val AHEAD_WINDOW = "AHEAD_WINDOW"
    const val CHAPTER_SEGMENT = "CHAPTER_SEG"
    const val NOVEL_CHAPTER = "NOVEL_CHAPTER"
    const val SCREENSHOT = "SCREENSHOT"
    const val GAME = "GAME"
}

/** 色块语义类型（决定颜色与条纹样式）。 */
enum class TraceSpanKind(val code: String) {
    LOCK("LOCK"),
    OCR("OCR"),
    ERASE("ERASE"),
    API("API"),
    FALLBACK("FALLBACK"),
    ERROR("ERROR"),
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
    const val PAUSED = "PAUSED"
    const val FAILED = "FAILED"
    const val CANCELLED = "CANCELLED"
    const val CIRCUIT_BROKEN = "CIRCUIT_BROKEN"

    fun isIssue(status: String): Boolean = when (status) {
        FAILED, PARTIAL, CANCELLED, PAUSED, CIRCUIT_BROKEN -> true
        else -> false
    }
}

/**
 * 业务域分组元信息（存在 `trace_json` 内，零 Room Schema 迁移风险）。
 * - 漫画/小说阅读器使用 `bookKey / bookTitle / chapterIndex / chapterLabel / runKind / pageRange`；
 * - 漫画截屏/游戏悬浮窗使用 `sessionId` 对齐 `HistoryFragment` 会话分组。
 */
data class TraceGroupMeta(
    val bookKey: String = "",
    val bookTitle: String = "",
    val chapterIndex: Int = -1,
    val chapterLabel: String = "",
    val sessionId: String = "",
    val runKind: String = "",
    val pageRange: String = "",
) {
    fun isEmpty(): Boolean =
        bookKey.isEmpty() && bookTitle.isEmpty() && chapterIndex < 0 &&
            chapterLabel.isEmpty() && sessionId.isEmpty() && runKind.isEmpty() && pageRange.isEmpty()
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
    val pageLabel: String = "",
    val stage: String = "",
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)

    /** 用于关联日志阶段过滤的规范阶段名。 */
    fun effectiveStage(): String = stage.ifBlank {
        when (kind) {
            TraceSpanKind.FALLBACK -> "FALLBACK"
            TraceSpanKind.ERROR -> when (lane) {
                TraceLane.OCR -> "OCR"
                TraceLane.ERASE -> "ERASE"
                TraceLane.RENDER -> "RENDER"
                else -> "API"
            }
            else -> when (lane) {
                TraceLane.SCHEDULE -> "DECODE"
                TraceLane.LOCK, TraceLane.OCR -> "OCR"
                TraceLane.ERASE -> "ERASE"
                TraceLane.CACHE -> "CACHE"
                TraceLane.API -> "API"
                TraceLane.SR -> "SR"
                TraceLane.RENDER -> "RENDER"
                else -> kind.code
            }
        }
    }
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
    val runTag: String = "",
    val breakerMs: Long = -1L,
    val diagSummary: String = "",
    val meta: TraceGroupMeta = TraceGroupMeta(),
)

/**
 * 统一的 `pipeline_trace_link.record_key` 规范键构造器。
 * 读写两端一律复用本对象，确保阅读器、作品数据页、历史详情、悬浮窗与日志中心 100% 对齐。
 */
object PipelineTraceKeys {
    fun mangaPagePrefix(mangaKey: String): String = "manga:$mangaKey:"
    fun mangaPage(mangaKey: String, pageIndex: Int): String = "manga:$mangaKey:$pageIndex"
    fun mangaChapter(mangaKey: String, chapterIndex: Int): String = "manga_ch:$mangaKey:$chapterIndex"
    fun history(historyId: Long): String = "history:$historyId"
    fun novelChapter(novelKey: String, chapterIndex: Int): String = "novel:$novelKey:$chapterIndex"
    fun novelImage(novelKey: String, chapterIndex: Int, paraIndex: Int): String =
        "novel_img:$novelKey:$chapterIndex:$paraIndex"
    fun runTag(runTag: String): String = "run:${runTag.trim().removePrefix("#")}"
}
