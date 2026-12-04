package com.moe.starflow.ui.telemetry

import android.content.Context
import com.moe.starflow.R
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.LogDomain

/**
 * 日志正文合理合并引擎（告别“每一句一个小气泡”）：
 * 1. 同一条翻译流水线（相同 `runTag`，如 `#r42`）的所有日志合并为 1 个紧凑执行块（内部按时间正序连续展示）；
 * 2. 无 `runTag` 的系统/模型/崩溃日志按连续时间段（间距 <= 60s 且同类）合并为 1 个连续文本块；
 * 3. 输出块按最新时间倒序排列（刚发生的执行或报错置顶）；
 * 4. 默认展开策略：含 `W`/`E` 异常的块 + 最近 3 个块默认展开，更早的正常块默认折叠成 1 行摘要。
 */
object LogBlockGrouper {

    private const val SYSTEM_BLOCK_MAX_GAP_MS = 60_000L

    data class LogBlock(
        val key: String,
        val runTag: String?,
        val domain: LogDomain,
        val title: String,
        val summary: String,
        val entries: List<LogCollector.LogEntry>,
        val errorCount: Int,
        val warnCount: Int,
        val firstTimestamp: Long,
        val lastTimestamp: Long,
        val focusStage: String?,
    ) {
        val hasIssues: Boolean get() = errorCount > 0 || warnCount > 0
    }

    fun group(entries: List<LogCollector.LogEntry>, context: Context? = null): List<LogBlock> {
        if (entries.isEmpty()) return emptyList()
        val sorted = entries.sortedBy { it.timestamp }

        // 1. 流水线日志按 runTag 聚合（即使并发协程日志交错，同一流水线仍合并为整块）
        val byRunTag = LinkedHashMap<String, MutableList<LogCollector.LogEntry>>()
        val systemChunks = ArrayList<MutableList<LogCollector.LogEntry>>()
        var currentSys: MutableList<LogCollector.LogEntry>? = null

        for (e in sorted) {
            val tag = e.runTag?.takeIf { it.isNotBlank() }
            if (tag != null) {
                byRunTag.getOrPut(tag) { ArrayList() }.add(e)
                // 系统块遇到流水线穿插不必强行打碎，除非时间跨度大或崩溃独立成块
            } else {
                val cur = currentSys
                val sameGroup = cur != null &&
                    (e.timestamp - cur.last().timestamp) <= SYSTEM_BLOCK_MAX_GAP_MS &&
                    isSameSystemBucket(cur.last().domain, e.domain)
                if (sameGroup) {
                    cur!!.add(e)
                } else {
                    val fresh = ArrayList<LogCollector.LogEntry>()
                    fresh.add(e)
                    systemChunks.add(fresh)
                    currentSys = fresh
                }
            }
        }

        val blocks = ArrayList<LogBlock>(byRunTag.size + systemChunks.size)

        for ((runTag, list) in byRunTag) {
            val dom = resolvePrimaryDomain(list)
            val errCnt = list.count { it.level == "E" }
            val warnCnt = list.count { it.level == "W" }
            val focus = list.firstOrNull { it.level == "E" }?.stage
                ?: list.firstOrNull { it.level == "W" }?.stage
                ?: list.lastOrNull { !it.stage.isNullOrBlank() }?.stage
            blocks += LogBlock(
                key = "run:$runTag",
                runTag = runTag,
                domain = dom,
                title = "#$runTag · ${domainDisplayName(dom, context)}",
                summary = buildSummary(list),
                entries = list,
                errorCount = errCnt,
                warnCount = warnCnt,
                firstTimestamp = list.first().timestamp,
                lastTimestamp = list.last().timestamp,
                focusStage = focus,
            )
        }

        for (list in systemChunks) {
            val dom = resolvePrimaryDomain(list)
            val errCnt = list.count { it.level == "E" }
            val warnCnt = list.count { it.level == "W" }
            val title = systemBlockTitle(dom, list, context)
            val stableKey = "sys:${dom.name}:${list.first().timestamp}:${list.first().tag}"
            blocks += LogBlock(
                key = stableKey,
                runTag = null,
                domain = dom,
                title = title,
                summary = buildSummary(list),
                entries = list,
                errorCount = errCnt,
                warnCount = warnCnt,
                firstTimestamp = list.first().timestamp,
                lastTimestamp = list.last().timestamp,
                focusStage = null,
            )
        }

        return blocks.sortedByDescending { it.lastTimestamp }
    }

    /** 默认展开策略：含报错/告警(W/E)的块 + 最近 3 个块默认展开；其余折叠为 1 行摘要。 */
    fun defaultExpanded(block: LogBlock, indexNewestFirst: Int): Boolean =
        block.hasIssues || indexNewestFirst < 3

    private fun isSameSystemBucket(a: LogDomain, b: LogDomain): Boolean =
        (a == LogDomain.CRASH) == (b == LogDomain.CRASH)

    private fun systemBlockTitle(dom: LogDomain, list: List<LogCollector.LogEntry>, context: Context?): String = when {
        dom == LogDomain.CRASH || list.any { it.domain == LogDomain.CRASH } ->
            context?.getString(R.string.log_block_title_crash) ?: "崩溃与退出记录"
        dom == LogDomain.MODEL ->
            context?.getString(R.string.log_block_title_model) ?: "模型加载与管理"
        dom == LogDomain.NETWORK ->
            context?.getString(R.string.log_block_title_network) ?: "网络与接口日志"
        dom == LogDomain.MANGA || dom == LogDomain.NOVEL || dom == LogDomain.SCREENSHOT || dom == LogDomain.GAME ->
            domainDisplayName(dom, context)
        else ->
            context?.getString(R.string.log_block_title_system) ?: "系统与应用日志"
    }

    private fun resolvePrimaryDomain(list: List<LogCollector.LogEntry>): LogDomain {
        val business = list.firstOrNull {
            it.domain == LogDomain.MANGA || it.domain == LogDomain.NOVEL ||
                it.domain == LogDomain.SCREENSHOT || it.domain == LogDomain.GAME
        }
        if (business != null) return business.domain
        if (list.any { it.domain == LogDomain.CRASH }) return LogDomain.CRASH
        if (list.any { it.domain == LogDomain.MODEL }) return LogDomain.MODEL
        if (list.any { it.domain == LogDomain.NETWORK }) return LogDomain.NETWORK
        return list.first().domain
    }

    private fun buildSummary(list: List<LogCollector.LogEntry>): String {
        val pick = list.firstOrNull { it.level == "E" }
            ?: list.firstOrNull { it.level == "W" }
            ?: list.lastOrNull { it.level == "I" }
            ?: list.last()
        val clean = LogCollector.sanitize(pick.message).replace('\n', ' ').trim()
        return if (clean.length > 96) clean.take(95) + "…" else clean
    }

    fun domainDisplayName(domain: LogDomain, context: Context? = null): String {
        if (context != null) {
            return when (domain) {
                LogDomain.MANGA -> context.getString(R.string.log_domain_manga)
                LogDomain.NOVEL -> context.getString(R.string.log_domain_novel)
                LogDomain.SCREENSHOT -> context.getString(R.string.log_domain_screenshot)
                LogDomain.GAME -> context.getString(R.string.log_domain_game)
                LogDomain.MODEL -> context.getString(R.string.log_domain_model)
                LogDomain.NETWORK -> context.getString(R.string.log_domain_network)
                LogDomain.CRASH -> context.getString(R.string.log_domain_crash)
                LogDomain.SYSTEM -> context.getString(R.string.log_domain_system)
            }
        }
        return when (domain) {
            LogDomain.MANGA -> "导入漫画"
            LogDomain.NOVEL -> "导入小说"
            LogDomain.SCREENSHOT -> "漫画截屏"
            LogDomain.GAME -> "游戏悬浮"
            LogDomain.MODEL -> "模型管理"
            LogDomain.NETWORK -> "网络接口"
            LogDomain.CRASH -> "崩溃记录"
            LogDomain.SYSTEM -> "系统"
        }
    }
}
