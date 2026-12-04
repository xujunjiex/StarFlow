package com.moe.starflow.telemetry

import android.os.Build
import com.moe.starflow.utils.LogCollector
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自动诊断摘要生成器 + 脱敏反馈诊断包导出器。
 *
 * - 针对失败、部分失败、降级重试、熔断、暂停、取消与高占比瓶颈生成人话摘要；
 * - 导出 Markdown 反馈包时优先按 `runTag` 精确抽取关联日志（历史无 `runTag` 记录回退时间窗切片），
 *   并全程经 [LogCollector.sanitize] 抹除 API Key / Bearer Token 等敏感凭据。
 */
object PipelineDiagnosticExporter {

    fun buildDiagnosisSummary(snapshot: PipelineTraceSnapshot): String {
        if (snapshot.diagSummary.isNotBlank()) return snapshot.diagSummary

        val errorSpans = snapshot.spans.filter { it.kind == TraceSpanKind.ERROR }
        val fallbackSpans = snapshot.spans.filter { it.kind == TraceSpanKind.FALLBACK }

        return when (snapshot.status) {
            TraceStatus.CIRCUIT_BROKEN -> {
                val at = if (snapshot.breakerMs >= 0L) "在 ${formatSec(snapshot.breakerMs)} " else ""
                val reason = errorSpans.lastOrNull()?.note?.takeIf { it.isNotBlank() }
                    ?: errorSpans.lastOrNull()?.label
                    ?: "连续硬错误"
                "触发翻译熔断：${at}自动中止后续请求（$reason），请检查 API Key、额度或模型配置。"
            }
            TraceStatus.FAILED -> {
                val first = errorSpans.firstOrNull()
                if (first != null) {
                    val detail = first.note.takeIf { it.isNotBlank() } ?: first.label
                    "执行失败（${first.label}）：$detail"
                } else {
                    "执行失败（总耗时 ${formatSec(snapshot.totalMs)}），可展开下方关联日志查看完整堆栈。"
                }
            }
            TraceStatus.PARTIAL -> {
                val fb = if (fallbackSpans.isNotEmpty()) "，已触发 ${fallbackSpans.size} 次自动降级重试" else ""
                val errSample = errorSpans.firstOrNull()?.let { "（${it.label}）" }.orEmpty()
                "部分成功$fb$errSample：共 ${errorSpans.size} 处异常，其余气泡/页面已保留或恢复。"
            }
            TraceStatus.PAUSED -> {
                "用户主动暂停：系统已立即封口当前连续执行段（独立 ${formatSec(snapshot.totalMs)} 时间轴），恢复继续时将开启新段。"
            }
            TraceStatus.CANCELLED -> {
                "任务已取消（已执行 ${formatSec(snapshot.totalMs)}），已记录取消前全部阶段以便排查。"
            }
            else -> {
                if (fallbackSpans.isNotEmpty() || errorSpans.isNotEmpty()) {
                    "执行成功（期间经历 ${errorSpans.size} 次报错与 ${fallbackSpans.size} 次自动降级重试恢复）。"
                } else {
                    ""
                }
            }
        }
    }

    private const val MAX_BUNDLE_LOG_LINES = 200
    private const val MAX_BUNDLE_CHARS = 240_000

    fun buildFeedbackBundle(
        snapshot: PipelineTraceSnapshot,
        appVersion: String = "StarFlow",
        includeVerboseLogs: Boolean = false,
        customLogs: List<LogCollector.LogEntry>? = null,
    ): String {
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(snapshot.createdAt))
        val diag = buildDiagnosisSummary(snapshot)
        val (logs, isExactRunTag) = if (customLogs != null) {
            customLogs to snapshot.runTag.isNotBlank()
        } else {
            resolveCorrelatedLogsWithMode(snapshot, includeVerboseLogs)
        }

        val sb = StringBuilder(2048)
        sb.appendLine("# StarFlow 诊断反馈包${if (snapshot.runTag.isNotBlank()) " (#${snapshot.runTag})" else ""}")
        sb.appendLine()
        sb.appendLine("## 1. 环境与轨迹元信息")
        sb.appendLine("- 应用版本: $appVersion")
        val deviceInfo = runCatching {
            val m = Build.MODEL ?: ""
            val r = Build.VERSION.RELEASE ?: ""
            if (m.isBlank() && r.isBlank()) "JVM/UnitTest" else "Android $r (SDK ${Build.VERSION.SDK_INT}) · $m"
        }.getOrDefault("Unknown")
        sb.appendLine("- 运行环境: $deviceInfo")
        sb.appendLine("- 模块 / 模式: ${snapshot.module} / ${snapshot.mode}${if (snapshot.meta.runKind.isNotBlank()) " (${snapshot.meta.runKind})" else ""}")
        val location = buildList {
            if (snapshot.meta.bookTitle.isNotBlank()) add(snapshot.meta.bookTitle)
            if (snapshot.meta.chapterLabel.isNotBlank()) add(snapshot.meta.chapterLabel)
            if (snapshot.meta.sessionId.isNotBlank()) add("会话 ${snapshot.meta.sessionId}")
            if (snapshot.meta.pageRange.isNotBlank()) add("页范围 ${snapshot.meta.pageRange}")
        }.joinToString(" · ")
        if (location.isNotBlank()) sb.appendLine("- 所属位置: $location")
        sb.appendLine("- 轨迹标题: ${snapshot.title}")
        sb.appendLine("- 执行时间: $dateStr")
        sb.appendLine("- 引擎配置: ${snapshot.engineSummary.ifBlank { "未记录" }}")
        sb.appendLine(
            "- 状态与耗时: ${snapshot.status} | 首屏=${formatSec(snapshot.ttfpMs)} | 总耗时=${formatSec(snapshot.totalMs)} | API=${snapshot.apiCalls}次" +
                if (snapshot.breakerMs >= 0L) " | 熔断=${formatSec(snapshot.breakerMs)}" else ""
        )
        if (snapshot.droppedSpans > 0) {
            sb.appendLine("- 截断提示: 超出单段上限丢弃 ${snapshot.droppedSpans} 个 span")
        }

        if (diag.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("## 2. 自动诊断结论")
            sb.appendLine("> $diag")
        }

        sb.appendLine()
        sb.appendLine("## 3. 阶段时间线 (${snapshot.spans.size} spans)")
        sb.appendLine("| 起止(ms) | 耗时 | 泳道 | 类型 | 标签 | 源码入口 | 说明 |")
        sb.appendLine("|---|---:|---|---|---|---|---|")
        for (s in snapshot.spans) {
            val cleanNote = s.note.replace("\r", " ").replace("\n", " ").replace("|", "/")
            val cleanLabel = s.label.replace("\r", " ").replace("\n", " ").replace("|", "/")
            sb.appendLine("| ${s.startMs}→${s.endMs} | ${s.durationMs}ms | ${s.lane} | ${s.kind.code} | $cleanLabel | `${s.fn.ifBlank { "-" }}` | ${cleanNote.ifBlank { "-" }} |")
        }

        sb.appendLine()
        val displayLogs = if (logs.size > MAX_BUNDLE_LOG_LINES) logs.takeLast(MAX_BUNDLE_LOG_LINES) else logs
        val truncHint = if (logs.size > displayLogs.size) "，已截取最近 ${displayLogs.size} 条" else ""
        val logScopeTitle = if (isExactRunTag && snapshot.runTag.isNotBlank()) {
            "## 4. 精确关联日志 [#${snapshot.runTag}] (${logs.size} 条$truncHint，已脱敏)"
        } else {
            "## 4. 时间窗回退关联日志 (${logs.size} 条$truncHint，已脱敏)"
        }
        sb.appendLine(logScopeTitle)
        sb.appendLine("```log")
        if (displayLogs.isEmpty()) {
            sb.appendLine("(当前日志缓冲中无匹配条目)")
        } else {
            for (entry in displayLogs) {
                val formatted = entry.format()
                if (sb.length + formatted.length > MAX_BUNDLE_CHARS) {
                    sb.appendLine("... (超出诊断包安全长度限制，已截断剩余日志)")
                    break
                }
                sb.appendLine(formatted)
            }
        }
        sb.appendLine("```")

        return LogCollector.sanitize(sb.toString())
    }

    fun resolveCorrelatedLogs(
        snapshot: PipelineTraceSnapshot,
        includeVerbose: Boolean = false,
        stageFilter: String? = null,
    ): List<LogCollector.LogEntry> =
        resolveCorrelatedLogsWithMode(snapshot, includeVerbose, stageFilter).first

    fun resolveCorrelatedLogsWithMode(
        snapshot: PipelineTraceSnapshot,
        includeVerbose: Boolean = false,
        stageFilter: String? = null,
    ): Pair<List<LogCollector.LogEntry>, Boolean> {
        if (snapshot.runTag.isNotBlank()) {
            val byTag = LogCollector.queryLogs(
                runTag = snapshot.runTag,
                stage = stageFilter,
                includeVerbose = includeVerbose,
            )
            if (byTag.isNotEmpty() || !stageFilter.isNullOrBlank()) {
                return byTag to true
            }
        }
        // 兼容老轨迹（无 runTag）或重启后 runTag 缓冲已滚出：按时间窗回退切片
        val start = (snapshot.createdAt - 2_000L).coerceAtLeast(0L)
        val end = snapshot.createdAt + snapshot.totalMs + 2_000L
        return LogCollector.queryByTimeWindow(start, end, maxLines = 80) to false
    }

    private fun formatSec(ms: Long): String =
        if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.2fs", ms / 1000.0)
}
