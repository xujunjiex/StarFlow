package com.moe.starflow.ui.telemetry

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.moe.starflow.BaseActivity
import com.moe.starflow.R
import com.moe.starflow.telemetry.PipelineModule
import com.moe.starflow.telemetry.PipelineTraceSnapshot
import com.moe.starflow.telemetry.PipelineTraceStore
import com.moe.starflow.telemetry.TraceStatus
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.LogDomain
import com.moe.starflow.utils.LogExporter
import com.moe.starflow.utils.UiUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全屏统一「诊断与日志中心」：
 * - **Tab 1（流水线甘特图）**：按 4 大业务域分类（导入漫画/导入小说按「作品 → 章节」，
 *   漫画截屏/游戏悬浮窗按「日期 → 会话」，已彻底移除文本翻译页），支持「仅异常」筛选；
 * - **Tab 2（结构化日志）**：级别胶囊（全部/仅异常/关键流程）+ 业务模块胶囊 + 关键词搜索
 *   + 降噪状态提示与详细档开关 + 点击蓝色 `[#rXX·STAGE]` 胶囊直跳对应甘特图！
 */
class PipelineTraceExplorerActivity : BaseActivity() {

    companion object {
        private const val EXTRA_MODULE = "extra_module"
        private const val EXTRA_TAB = "extra_tab"
        private const val EXTRA_LOG_QUERY = "extra_log_query"
        const val TAB_GANTT = 0
        const val TAB_LOGS = 1

        fun open(context: Context, initialModule: String? = null) {
            val intent = Intent(context, PipelineTraceExplorerActivity::class.java).apply {
                putExtra(EXTRA_TAB, TAB_GANTT)
                if (!initialModule.isNullOrBlank()) putExtra(EXTRA_MODULE, initialModule)
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        fun openLogs(context: Context, initialQuery: String? = null) {
            val intent = Intent(context, PipelineTraceExplorerActivity::class.java).apply {
                putExtra(EXTRA_TAB, TAB_LOGS)
                if (!initialQuery.isNullOrBlank()) putExtra(EXTRA_LOG_QUERY, initialQuery)
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private var activeTab: Int = TAB_GANTT
    private var selectedModule: String = PipelineModule.MANGA_READER
    private var onlyIssues: Boolean = false

    // Log Center filter states
    private var logLevelMode: Int = 0 // 0=ALL, 1=WARN+ERR, 2=KEY(I+W+E)
    private var selectedLogDomain: LogDomain? = null
    private var logSearchQuery: String = ""

    private lateinit var tabGanttBtn: TextView
    private lateinit var tabLogsBtn: TextView
    private lateinit var ganttContainer: LinearLayout
    private lateinit var logsContainer: LinearLayout

    // Gantt UI
    private lateinit var domainChipRow: LinearLayout
    private lateinit var ganttEmptyView: TextView
    private lateinit var ganttRecycler: RecyclerView
    private val ganttAdapter = GroupedTraceAdapter { item ->
        PipelineGanttSheet.showForTraceId(this, item.id, item.title)
    }

    // Logs UI
    private lateinit var logModeBanner: TextView
    private lateinit var logModeToggleBtn: TextView
    private lateinit var logSearchInput: EditText
    private lateinit var logLevelChipRow: LinearLayout
    private lateinit var logDomainChipRow: LinearLayout
    private lateinit var logCountTv: TextView
    private lateinit var logRecycler: RecyclerView
    private val logAdapter = StructuredLogAdapter { runTag, stage ->
        jumpFromLogToGantt(runTag, stage)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)
    private val dark: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeTab = intent.getIntExtra(EXTRA_TAB, TAB_GANTT)
        val extraMod = intent.getStringExtra(EXTRA_MODULE)
        if (!extraMod.isNullOrBlank() && extraMod in PipelineModule.ALL) {
            selectedModule = extraMod
        }
        logSearchQuery = intent.getStringExtra(EXTRA_LOG_QUERY).orEmpty()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(if (dark) 0xFF0B101B.toInt() else 0xFFF5F7FB.toInt())
            fitsSystemWindows = true
        }

        // Top Toolbar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(12), dp(8))
        }
        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 20f
            setTextColor(color(R.color.text_primary))
            setPadding(dp(8), dp(4), dp(10), dp(4))
            setOnClickListener { finish() }
        }
        val titleTv = TextView(this).apply {
            text = getString(R.string.diagnostic_center_title)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
        }
        val clearBtn = TextView(this).apply {
            text = getString(R.string.pipeline_explorer_clear)
            textSize = 13f
            setTextColor(color(R.color.primary))
            setPadding(dp(10), dp(6), dp(6), dp(6))
            setOnClickListener { confirmClearActiveTab() }
        }
        topBar.addView(backBtn)
        topBar.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(clearBtn)
        root.addView(topBar)

        // 2-Tab Segmented Switcher
        val segWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF151E2E.toInt() else 0xFFE6ECF4.toInt())
                cornerRadius = dp(10).toFloat()
            }
        }
        tabGanttBtn = TextView(this).apply {
            text = getString(R.string.diagnostic_tab_gantt)
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { switchTab(TAB_GANTT) }
        }
        tabLogsBtn = TextView(this).apply {
            text = getString(R.string.diagnostic_tab_logs)
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { switchTab(TAB_LOGS) }
        }
        segWrap.addView(tabGanttBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        segWrap.addView(tabLogsBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(segWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
            bottomMargin = dp(8)
        })

        // ===== TAB 1: GANTT EXPLORER =====
        ganttContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        domainChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(2), dp(12), dp(8))
        }
        ganttContainer.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(domainChipRow)
        })
        ganttEmptyView = TextView(this).apply {
            text = getString(R.string.pipeline_gantt_empty)
            textSize = 13.5f
            setTextColor(color(R.color.text_secondary))
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(48), dp(24), dp(48))
            visibility = View.GONE
        }
        ganttContainer.addView(ganttEmptyView)
        ganttRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PipelineTraceExplorerActivity)
            adapter = ganttAdapter
            setPadding(dp(12), dp(2), dp(12), dp(16))
            clipToPadding = false
        }
        ganttContainer.addView(ganttRecycler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(ganttContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ===== TAB 2: STRUCTURED LOG CENTER =====
        logsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Verbose mode status banner
        val bannerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF132234.toInt() else 0xFFEBF5FF.toInt())
                setStroke(dp(1), if (dark) 0xFF233B57.toInt() else 0xFFBFDBFE.toInt())
                cornerRadius = dp(9).toFloat()
            }
        }
        logModeBanner = TextView(this).apply {
            textSize = 11.5f
            setTextColor(if (dark) 0xFFA7F3D0.toInt() else 0xFF065F46.toInt())
        }
        logModeToggleBtn = TextView(this).apply {
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                val next = !LogCollector.isVerboseDebugEnabled()
                LogCollector.setVerboseDebugEnabled(this@PipelineTraceExplorerActivity, next)
                refreshLogs()
            }
        }
        bannerRow.addView(logModeBanner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bannerRow.addView(logModeToggleBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
        logsContainer.addView(bannerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
            bottomMargin = dp(8)
        })

        // Search input
        logSearchInput = EditText(this).apply {
            hint = getString(R.string.log_search_hint)
            setText(logSearchQuery)
            textSize = 12.5f
            setSingleLine(true)
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_secondary))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF141C2B.toInt() else Color.WHITE)
                setStroke(dp(1), color(R.color.divider))
                cornerRadius = dp(9).toFloat()
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    logSearchQuery = s?.toString().orEmpty()
                    refreshLogs()
                }
            })
        }
        logsContainer.addView(logSearchInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
            bottomMargin = dp(6)
        })

        // Level filter chips
        logLevelChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(2), dp(12), dp(4))
        }
        logsContainer.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(logLevelChipRow)
        })

        // Domain filter chips
        logDomainChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(2), dp(12), dp(6))
        }
        logsContainer.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(logDomainChipRow)
        })

        logRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PipelineTraceExplorerActivity)
            adapter = logAdapter
            setPadding(dp(12), dp(2), dp(12), dp(8))
            clipToPadding = false
        }
        logsContainer.addView(logRecycler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom footer bar for logs
        val logFooter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(10))
            setBackgroundColor(if (dark) 0xFF111827.toInt() else Color.WHITE)
        }
        logCountTv = TextView(this).apply {
            textSize = 11.5f
            setTextColor(color(R.color.text_secondary))
        }
        val copyFilteredBtn = TextView(this).apply {
            text = getString(R.string.log_copy_filtered)
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.primary))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                val text = logAdapter.formattedSanitizedText()
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("starflow_filtered_logs", text))
                UiUtils.showToast(this@PipelineTraceExplorerActivity, getString(R.string.log_copied))
            }
        }
        val exportBtn = TextView(this).apply {
            text = getString(R.string.log_export)
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.primary))
            setPadding(dp(10), dp(6), dp(6), dp(6))
            setOnClickListener { btn ->
                btn.isEnabled = false
                lifecycleScope.launch {
                    try {
                        val exported = withContext(Dispatchers.IO) { LogExporter.export(applicationContext) }
                        UiUtils.showToast(this@PipelineTraceExplorerActivity, getString(R.string.log_exported, exported.location))
                    } catch (_: Exception) {
                        UiUtils.showToast(this@PipelineTraceExplorerActivity, getString(R.string.log_export_failed_details))
                    } finally {
                        btn.isEnabled = true
                    }
                }
            }
        }
        logFooter.addView(logCountTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        logFooter.addView(copyFilteredBtn)
        logFooter.addView(exportBtn)
        logsContainer.addView(logFooter)

        root.addView(logsContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        switchTab(activeTab)
    }

    private fun switchTab(tab: Int) {
        activeTab = tab
        val isGantt = tab == TAB_GANTT
        ganttContainer.visibility = if (isGantt) View.VISIBLE else View.GONE
        logsContainer.visibility = if (isGantt) View.GONE else View.VISIBLE

        tabGanttBtn.background = GradientDrawable().apply {
            setColor(if (isGantt) color(R.color.primary) else Color.TRANSPARENT)
            cornerRadius = dp(8).toFloat()
        }
        tabGanttBtn.setTextColor(if (isGantt) Color.WHITE else color(R.color.text_secondary))

        tabLogsBtn.background = GradientDrawable().apply {
            setColor(if (!isGantt) color(R.color.primary) else Color.TRANSPARENT)
            cornerRadius = dp(8).toFloat()
        }
        tabLogsBtn.setTextColor(if (!isGantt) Color.WHITE else color(R.color.text_secondary))

        if (isGantt) {
            renderDomainChips()
            loadTraces()
        } else {
            renderLogFilterChips()
            refreshLogs()
        }
    }

    private fun makeChip(label: String, active: Boolean, danger: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 12f
            setTypeface(typeface, if (active) Typeface.BOLD else Typeface.NORMAL)
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = GradientDrawable().apply {
                val bg = when {
                    active && danger -> 0xFFDC2626.toInt()
                    active -> color(R.color.primary)
                    else -> if (dark) 0xFF1A2438.toInt() else 0xFFE8EEF6.toInt()
                }
                setColor(bg)
                cornerRadius = dp(15).toFloat()
            }
            setTextColor(if (active) Color.WHITE else color(R.color.text_primary))
            setOnClickListener { onClick() }
        }

    private fun renderDomainChips() {
        domainChipRow.removeAllViews()
        val domains = listOf(
            PipelineModule.MANGA_READER to getString(R.string.pipeline_mod_manga_reader),
            PipelineModule.NOVEL_READER to getString(R.string.pipeline_mod_novel_reader),
            PipelineModule.MANGA_FLOATING to getString(R.string.pipeline_mod_manga_floating),
            PipelineModule.GAME_FLOATING to getString(R.string.pipeline_mod_game_floating),
        )
        domains.forEachIndexed { idx, (mod, label) ->
            val chip = makeChip(label, active = selectedModule == mod) {
                selectedModule = mod
                renderDomainChips()
                loadTraces()
            }
            domainChipRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) marginStart = dp(6)
            })
        }
        val issueChip = makeChip("⚠ ${getString(R.string.diagnostic_only_issues)}", active = onlyIssues, danger = true) {
            onlyIssues = !onlyIssues
            renderDomainChips()
            loadTraces()
        }
        domainChipRow.addView(issueChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
    }

    private fun loadTraces() {
        lifecycleScope.launch {
            val raw = PipelineTraceStore.loadRecent(this@PipelineTraceExplorerActivity, selectedModule, limit = 300)
            val filtered = if (onlyIssues) raw.filter { TraceStatus.isIssue(it.status) } else raw
            val rows = buildGroupedRows(selectedModule, filtered)
            ganttAdapter.submit(rows)
            ganttEmptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            ganttRecycler.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private sealed class GroupRow {
        data class PrimaryHeader(val icon: String, val title: String, val count: Int) : GroupRow()
        data class SecondaryHeader(val title: String) : GroupRow()
        data class TraceItem(val trace: PipelineTraceSnapshot) : GroupRow()
    }

    private fun buildGroupedRows(module: String, list: List<PipelineTraceSnapshot>): List<GroupRow> {
        if (list.isEmpty()) return emptyList()
        val isReader = module == PipelineModule.MANGA_READER || module == PipelineModule.NOVEL_READER
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        val g1Map = LinkedHashMap<String, LinkedHashMap<String, MutableList<PipelineTraceSnapshot>>>()
        for (item in list) {
            val g1 = if (isReader) {
                item.meta.bookTitle.ifBlank { "未分组作品（旧记录）" }
            } else {
                dayFmt.format(Date(item.createdAt))
            }
            val g2 = if (isReader) {
                item.meta.chapterLabel.ifBlank {
                    if (item.meta.chapterIndex >= 0) "第 ${item.meta.chapterIndex + 1} 章" else "未分章节"
                }
            } else {
                val sid = item.meta.sessionId
                if (sid.isNotBlank()) "会话 #${sid.take(8)}" else "默认会话（旧记录）"
            }
            val subMap = g1Map.getOrPut(g1) { LinkedHashMap() }
            subMap.getOrPut(g2) { mutableListOf() }.add(item)
        }

        val out = ArrayList<GroupRow>(list.size + g1Map.size * 2)
        for ((g1, subMap) in g1Map) {
            val totalInGroup = subMap.values.sumOf { it.size }
            out += GroupRow.PrimaryHeader(if (isReader) "📕" else "📅", g1, totalInGroup)
            for ((g2, traces) in subMap) {
                out += GroupRow.SecondaryHeader(if (isReader) "📑 $g2 (${traces.size})" else "🧩 $g2 (${traces.size})")
                for (t in traces) out += GroupRow.TraceItem(t)
            }
        }
        return out
    }

    private fun renderLogFilterChips() {
        logLevelChipRow.removeAllViews()
        val levels = listOf(
            0 to getString(R.string.log_filter_all),
            1 to getString(R.string.log_filter_warn_err),
            2 to getString(R.string.log_filter_key),
        )
        levels.forEachIndexed { idx, (mode, label) ->
            val chip = makeChip(label, active = logLevelMode == mode, danger = mode == 1) {
                logLevelMode = mode
                renderLogFilterChips()
                refreshLogs()
            }
            logLevelChipRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) marginStart = dp(6)
            })
        }

        logDomainChipRow.removeAllViews()
        val domains: List<Pair<LogDomain?, String>> = listOf(
            null to getString(R.string.pipeline_mod_all),
            LogDomain.MANGA to "漫画",
            LogDomain.NOVEL to "小说",
            LogDomain.SCREENSHOT to "截屏",
            LogDomain.GAME to "游戏",
            LogDomain.MODEL to "模型",
            LogDomain.NETWORK to "网络",
            LogDomain.CRASH to "崩溃",
        )
        domains.forEachIndexed { idx, (dom, label) ->
            val chip = makeChip(label, active = selectedLogDomain == dom) {
                selectedLogDomain = dom
                renderLogFilterChips()
                refreshLogs()
            }
            logDomainChipRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) marginStart = dp(5)
            })
        }
    }

    private fun refreshLogs() {
        val verboseOn = LogCollector.isVerboseDebugEnabled()
        if (verboseOn) {
            logModeBanner.text = getString(R.string.log_mode_verbose_hint)
            logModeBanner.setTextColor(if (dark) 0xFFFDE68A.toInt() else 0xFF92400E.toInt())
            logModeToggleBtn.text = "切精简"
        } else {
            logModeBanner.text = getString(R.string.log_mode_compact_hint, LogCollector.getSuppressedVerboseCount())
            logModeBanner.setTextColor(if (dark) 0xFFA7F3D0.toInt() else 0xFF065F46.toInt())
            logModeToggleBtn.text = "开详细"
        }
        logModeToggleBtn.background = GradientDrawable().apply {
            setColor(if (verboseOn) 0xFFD97706.toInt() else color(R.color.primary))
            cornerRadius = dp(12).toFloat()
        }
        logModeToggleBtn.setTextColor(Color.WHITE)

        val levelSet = when (logLevelMode) {
            1 -> setOf("W", "E")
            2 -> setOf("I", "W", "E")
            else -> null
        }
        val domSet = selectedLogDomain?.let { setOf(it) }
        val entries = LogCollector.queryLogs(
            levels = levelSet,
            domains = domSet,
            keyword = logSearchQuery,
            includeVerbose = verboseOn,
        ).asReversed() // 最新日志在最上方，便于手机端第一眼看刚发生的报错
        logAdapter.submit(entries)
        logCountTv.text = "${entries.size} 条 · 点击 #rXX 跳甘特图"
    }

    private fun jumpFromLogToGantt(runTag: String, stage: String?) {
        lifecycleScope.launch {
            val found = PipelineTraceStore.loadByRunTag(this@PipelineTraceExplorerActivity, runTag)
            if (found != null) {
                PipelineGanttSheet.showSnapshot(this@PipelineTraceExplorerActivity, found, focusStage = stage)
            } else {
                UiUtils.showToast(this@PipelineTraceExplorerActivity, getString(R.string.log_jump_gantt_not_found, runTag))
            }
        }
    }

    private fun confirmClearActiveTab() {
        if (activeTab == TAB_GANTT) {
            AlertDialog.Builder(this)
                .setTitle(R.string.pipeline_explorer_clear)
                .setMessage(R.string.pipeline_explorer_clear_confirm)
                .setPositiveButton(R.string.pipeline_explorer_clear) { _, _ ->
                    lifecycleScope.launch {
                        PipelineTraceStore.clearAll(this@PipelineTraceExplorerActivity)
                        loadTraces()
                    }
                }
                .setNegativeButton(R.string.user_cancel, null)
                .show()
        } else {
            LogCollector.clear()
            refreshLogs()
            UiUtils.showToast(this, getString(R.string.log_clear))
        }
    }

    // ===== GROUPED GANTT ADAPTER =====
    private inner class GroupedTraceAdapter(
        private val onClick: (PipelineTraceSnapshot) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val rows = mutableListOf<GroupRow>()

        fun submit(newRows: List<GroupRow>) {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is GroupRow.PrimaryHeader -> 0
            is GroupRow.SecondaryHeader -> 1
            is GroupRow.TraceItem -> 2
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder = when (viewType) {
            0 -> object : RecyclerView.ViewHolder(TextView(parent.context).apply {
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text_primary))
                setPadding(dp(4), dp(12), dp(4), dp(4))
            }) {}
            1 -> object : RecyclerView.ViewHolder(TextView(parent.context).apply {
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text_secondary))
                setPadding(dp(10), dp(4), dp(4), dp(4))
            }) {}
            else -> {
                val card = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    background = GradientDrawable().apply {
                        setColor(if (dark) 0xFF141C2B.toInt() else Color.WHITE)
                        setStroke(dp(1), color(R.color.divider))
                        cornerRadius = dp(10).toFloat()
                    }
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(7)
                    }
                }
                val row1 = LinearLayout(parent.context).apply { gravity = Gravity.CENTER_VERTICAL }
                val titleTv = TextView(parent.context).apply {
                    textSize = 13.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(color(R.color.text_primary))
                }
                val timingTv = TextView(parent.context).apply {
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                }
                row1.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row1.addView(timingTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(6)
                })
                val subTv = TextView(parent.context).apply {
                    textSize = 11f
                    setTextColor(color(R.color.text_secondary))
                }
                card.addView(row1)
                card.addView(subTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(3)
                })
                TraceHolder(card, titleTv, timingTv, subTv)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is GroupRow.PrimaryHeader -> {
                    (holder.itemView as TextView).text = "${row.icon} ${row.title} (${row.count})"
                }
                is GroupRow.SecondaryHeader -> {
                    (holder.itemView as TextView).text = row.title
                }
                is GroupRow.TraceItem -> {
                    val h = holder as TraceHolder
                    val item = row.trace
                    h.titleTv.text = item.title
                    h.timingTv.text = "${formatMs(item.totalMs)} · ${item.status}"
                    h.timingTv.setTextColor(
                        when (item.status) {
                            TraceStatus.FAILED, TraceStatus.CIRCUIT_BROKEN -> 0xFFEF4444.toInt()
                            TraceStatus.PARTIAL, TraceStatus.PAUSED, TraceStatus.CANCELLED -> 0xFFF59E0B.toInt()
                            else -> if (dark) 0xFF34D399.toInt() else 0xFF15803D.toInt()
                        }
                    )
                    val ts = DateFormat.format("HH:mm:ss", item.createdAt).toString()
                    val runStr = if (item.runTag.isNotBlank()) "#${item.runTag}" else ""
                    h.subTv.text = listOf(
                        runStr,
                        item.mode,
                        "首屏 ${if (item.ttfpMs > 0L) formatMs(item.ttfpMs) else "—"}",
                        "API ${item.apiCalls}",
                        item.engineSummary,
                        ts,
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                    h.card.setOnClickListener { onClick(item) }
                }
            }
        }

        private inner class TraceHolder(
            val card: LinearLayout,
            val titleTv: TextView,
            val timingTv: TextView,
            val subTv: TextView,
        ) : RecyclerView.ViewHolder(card)

        private fun formatMs(ms: Long): String =
            if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.2fs", ms / 1000.0)
    }

    // ===== STRUCTURED LOG ADAPTER =====
    private inner class StructuredLogAdapter(
        private val onJumpRun: (runTag: String, stage: String?) -> Unit,
    ) : RecyclerView.Adapter<StructuredLogAdapter.LogHolder>() {
        private val items = mutableListOf<LogCollector.LogEntry>()
        private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

        fun submit(newItems: List<LogCollector.LogEntry>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        fun formattedSanitizedText(): String =
            LogCollector.sanitize(items.asReversed().joinToString("\n") { it.format() })

        inner class LogHolder(
            val card: LinearLayout,
            val metaTv: TextView,
            val runPill: TextView,
            val msgTv: TextView,
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogHolder {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(5)
                }
            }
            val topRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val metaTv = TextView(parent.context).apply {
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
            }
            val runPill = TextView(parent.context).apply {
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                visibility = View.GONE
            }
            topRow.addView(metaTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            topRow.addView(runPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            })
            val msgTv = TextView(parent.context).apply {
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            }
            card.addView(topRow)
            card.addView(msgTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            })
            return LogHolder(card, metaTv, runPill, msgTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: LogHolder, position: Int) {
            val e = items[position]
            val ts = timeFmt.format(Date(e.timestamp))
            holder.metaTv.text = "[$ts] ${e.level}/${e.tag}"
            val lvlColor = when (e.level) {
                "E" -> 0xFFEF4444.toInt()
                "W" -> 0xFFF59E0B.toInt()
                "I" -> if (dark) 0xFF38BDF8.toInt() else 0xFF0284C7.toInt()
                "V" -> 0xFF64748B.toInt()
                else -> color(R.color.text_secondary)
            }
            holder.metaTv.setTextColor(lvlColor)

            val bgColor = when (e.level) {
                "E" -> if (dark) 0x22EF4444 else 0x12DC2626
                "W" -> if (dark) 0x1DF59E0B else 0x10D97706
                else -> if (dark) 0xFF131B2B.toInt() else Color.WHITE
            }
            holder.card.background = GradientDrawable().apply {
                setColor(bgColor)
                setStroke(dp(1), if (e.level == "E") 0x55EF4444 else color(R.color.divider))
                cornerRadius = dp(8).toFloat()
            }

            if (!e.runTag.isNullOrBlank()) {
                holder.runPill.visibility = View.VISIBLE
                val stagePart = if (!e.stage.isNullOrBlank()) "·${e.stage}" else ""
                holder.runPill.text = "#${e.runTag}$stagePart 📊"
                holder.runPill.setTextColor(if (dark) 0xFF7DD3FC.toInt() else 0xFF0369A1.toInt())
                holder.runPill.background = GradientDrawable().apply {
                    setColor(if (dark) 0x2638BDF8 else 0x180284C7)
                    setStroke(dp(1), if (dark) 0x5538BDF8 else 0x550284C7)
                    cornerRadius = dp(6).toFloat()
                }
                holder.runPill.setOnClickListener { onJumpRun(e.runTag, e.stage) }
            } else {
                holder.runPill.visibility = View.GONE
                holder.runPill.setOnClickListener(null)
            }

            holder.msgTv.text = LogCollector.sanitize(e.message)
            holder.msgTv.setTextColor(if (e.level == "V") 0xFF64748B.toInt() else color(R.color.text_primary))
        }
    }
}
