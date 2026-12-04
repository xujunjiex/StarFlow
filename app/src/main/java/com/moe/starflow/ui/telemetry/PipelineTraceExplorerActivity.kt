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
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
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
 * 统一「应用日志与流水线诊断」全屏页（由「关于 → 查看日志」唯一主入口打开）：
 * - **日志 Tab**：告别每句一个小气泡，按流水线（`#rXX`）与连续系统段合并为可折叠紧凑块；
 *   含报错/告警的块 + 最近 3 块默认展开，更早正常块折叠为 1 行摘要；顶部仅保留 1 行精简筛选，
 *   搜索框与「详细调试日志（记录逐气泡与 Prompt）」开关收至标题栏右侧图标与菜单；
 * - **甘特图 Tab**：按 4 大业务域分类（导入漫画/导入小说按「作品 → 章节」，漫画截屏/游戏悬浮按「日期 → 会话」），
 *   单行业务域下拉 + 仅异常开关，支持从日志块右上角「甘特图 ↗」一键直达对应轨迹。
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

    private var activeTab: Int = TAB_LOGS
    private var selectedModule: String = PipelineModule.MANGA_READER
    private var ganttOnlyIssues: Boolean = false

    // Streamlined Log filter state
    private var logOnlyIssues: Boolean = false
    private var selectedLogDomain: LogDomain? = null
    private var logSearchQuery: String = ""
    private var searchExpanded: Boolean = false
    private val expandedOverrides = HashMap<String, Boolean>()
    private var loadTracesJob: kotlinx.coroutines.Job? = null
    private var refreshLogsJob: kotlinx.coroutines.Job? = null

    private lateinit var tabLogsBtn: TextView
    private lateinit var tabGanttBtn: TextView
    private lateinit var searchIconBtn: TextView
    private lateinit var moreIconBtn: TextView
    private lateinit var ganttContainer: LinearLayout
    private lateinit var logsContainer: LinearLayout

    // Logs UI
    private lateinit var logSearchInput: EditText
    private lateinit var verboseNoticeBar: LinearLayout
    private lateinit var logOnlyIssueBtn: TextView
    private lateinit var logDomainDropBtn: TextView
    private lateinit var logStatsTv: TextView
    private lateinit var logEmptyView: TextView
    private lateinit var logRecycler: RecyclerView
    private val logBlockAdapter: LogBlockAdapter by lazy {
        LogBlockAdapter(
            isExpanded = { block, pos -> expandedOverrides[block.key] ?: LogBlockGrouper.defaultExpanded(block, pos) },
            onToggleExpand = { block, pos ->
                val cur = expandedOverrides[block.key] ?: LogBlockGrouper.defaultExpanded(block, pos)
                expandedOverrides[block.key] = !cur
                logBlockAdapter.notifyItemChanged(pos)
            },
            onOpenGantt = { runTag, stage -> jumpFromLogToGantt(runTag, stage) },
        )
    }

    // Gantt UI
    private lateinit var ganttDomainDropBtn: TextView
    private lateinit var ganttOnlyIssueBtn: TextView
    private lateinit var ganttCountTv: TextView
    private lateinit var ganttEmptyView: TextView
    private lateinit var ganttRecycler: RecyclerView
    private val ganttAdapter = GroupedTraceAdapter { item ->
        PipelineGanttSheet.showForTraceId(this, item.id, item.title)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)
    private val dark: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeTab = intent.getIntExtra(EXTRA_TAB, TAB_LOGS)
        val extraMod = intent.getStringExtra(EXTRA_MODULE)
        if (!extraMod.isNullOrBlank() && extraMod in PipelineModule.ALL) {
            selectedModule = extraMod
        }
        logSearchQuery = intent.getStringExtra(EXTRA_LOG_QUERY).orEmpty()
        searchExpanded = logSearchQuery.isNotBlank()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(if (dark) 0xFF0B101B.toInt() else 0xFFF5F7FB.toInt())
            fitsSystemWindows = true
        }

        // ===== SINGLE-ROW TOP TOOLBAR =====
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(6))
        }
        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 20f
            gravity = Gravity.CENTER
            minWidth = dp(44)
            minHeight = dp(44)
            contentDescription = getString(R.string.log_center_back_cd)
            setTextColor(color(R.color.text_primary))
            setPadding(dp(8), dp(4), dp(10), dp(4))
            setOnClickListener { finish() }
        }
        val titleTv = TextView(this).apply {
            text = getString(R.string.log_viewer_title)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
        }
        searchIconBtn = TextView(this).apply {
            text = "🔍"
            textSize = 16f
            gravity = Gravity.CENTER
            minWidth = dp(44)
            minHeight = dp(44)
            contentDescription = getString(R.string.log_center_search_cd)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                searchExpanded = !searchExpanded
                updateSearchVisibility()
            }
        }
        moreIconBtn = TextView(this).apply {
            text = "⋮"
            textSize = 20f
            gravity = Gravity.CENTER
            minWidth = dp(44)
            minHeight = dp(44)
            contentDescription = getString(R.string.log_center_more_cd)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { showMoreMenu(it) }
        }
        topBar.addView(backBtn)
        topBar.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(searchIconBtn)
        topBar.addView(moreIconBtn)
        root.addView(topBar)

        // ===== COMPACT 2-TAB SWITCHER (日志 | 甘特图) =====
        val segWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF151E2E.toInt() else 0xFFE6ECF4.toInt())
                cornerRadius = dp(9).toFloat()
            }
        }
        tabLogsBtn = TextView(this).apply {
            text = getString(R.string.diagnostic_tab_logs)
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { switchTab(TAB_LOGS) }
        }
        tabGanttBtn = TextView(this).apply {
            text = getString(R.string.diagnostic_tab_gantt)
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { switchTab(TAB_GANTT) }
        }
        segWrap.addView(tabLogsBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        segWrap.addView(tabGanttBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(segWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
            bottomMargin = dp(8)
        })

        // ===== TAB 1: STRUCTURED MERGED LOGS =====
        logsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Collapsible search bar (hidden by default to maximize reading space)
        logSearchInput = EditText(this).apply {
            hint = getString(R.string.log_search_hint)
            setText(logSearchQuery)
            textSize = 12.5f
            setSingleLine(true)
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_secondary))
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF141C2B.toInt() else Color.WHITE)
                setStroke(dp(1), color(R.color.divider))
                cornerRadius = dp(9).toFloat()
            }
            visibility = if (searchExpanded) View.VISIBLE else View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    logSearchQuery = s?.toString().orEmpty()
                    refreshLogs(debounceMs = 150L)
                }
            })
        }
        logsContainer.addView(logSearchInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
            bottomMargin = dp(6)
        })

        // Single-row compact filter bar: [仅看异常] [全部模块 ▾] ... stats
        val logFilterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(0), dp(12), dp(6))
        }
        logOnlyIssueBtn = TextView(this).apply {
            text = getString(R.string.log_filter_warn_err)
            textSize = 12f
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                logOnlyIssues = !logOnlyIssues
                refreshLogs()
            }
        }
        logDomainDropBtn = TextView(this).apply {
            textSize = 12f
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { showLogDomainMenu(it) }
        }
        logStatsTv = TextView(this).apply {
            textSize = 11.5f
            gravity = Gravity.END
            setTextColor(color(R.color.text_secondary))
        }
        logFilterRow.addView(logOnlyIssueBtn)
        logFilterRow.addView(logDomainDropBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        logFilterRow.addView(logStatsTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        logsContainer.addView(logFilterRow)

        // Slim amber reminder ONLY visible when Verbose Debug (Prompt/Bubbles) is turned ON
        verboseNoticeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(if (dark) 0x26F59E0B else 0x1AD97706)
                setStroke(dp(1), 0x55F59E0B)
                cornerRadius = dp(8).toFloat()
            }
            visibility = View.GONE
            addView(
                TextView(this@PipelineTraceExplorerActivity).apply {
                    text = getString(R.string.log_mode_verbose_hint)
                    textSize = 11f
                    setTextColor(if (dark) 0xFFFDE68A.toInt() else 0xFF92400E.toInt())
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                TextView(this@PipelineTraceExplorerActivity).apply {
                    text = getString(R.string.close)
                    textSize = 11f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (dark) 0xFFFBBF24.toInt() else 0xFFB45309.toInt())
                    setPadding(dp(8), dp(2), dp(2), dp(2))
                    setOnClickListener {
                        LogCollector.setVerboseDebugEnabled(this@PipelineTraceExplorerActivity, false)
                        UiUtils.showToast(this@PipelineTraceExplorerActivity, getString(R.string.dev_verbose_log_disabled_toast))
                        refreshLogs()
                    }
                },
            )
        }
        logsContainer.addView(verboseNoticeBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
            bottomMargin = dp(6)
        })

        logEmptyView = TextView(this).apply {
            text = getString(R.string.log_empty)
            textSize = 13.5f
            setTextColor(color(R.color.text_secondary))
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(48), dp(24), dp(48))
            visibility = View.GONE
        }
        logsContainer.addView(logEmptyView)

        logRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PipelineTraceExplorerActivity)
            adapter = logBlockAdapter
            setPadding(dp(12), dp(0), dp(12), dp(16))
            clipToPadding = false
        }
        logsContainer.addView(logRecycler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(logsContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ===== TAB 2: GANTT EXPLORER (SINGLE-ROW STREAMLINED FILTER) =====
        ganttContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val ganttFilterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(0), dp(12), dp(8))
        }
        ganttDomainDropBtn = TextView(this).apply {
            textSize = 12f
            setPadding(dp(11), dp(5), dp(11), dp(5))
            setOnClickListener { showGanttDomainMenu(it) }
        }
        ganttOnlyIssueBtn = TextView(this).apply {
            text = getString(R.string.diagnostic_only_issues)
            textSize = 12f
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                ganttOnlyIssues = !ganttOnlyIssues
                renderGanttFilterBar()
                loadTraces()
            }
        }
        ganttCountTv = TextView(this).apply {
            textSize = 11.5f
            gravity = Gravity.END
            setTextColor(color(R.color.text_secondary))
        }
        ganttFilterRow.addView(ganttDomainDropBtn)
        ganttFilterRow.addView(ganttOnlyIssueBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        ganttFilterRow.addView(ganttCountTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        ganttContainer.addView(ganttFilterRow)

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
            setPadding(dp(12), dp(0), dp(12), dp(16))
            clipToPadding = false
        }
        ganttContainer.addView(ganttRecycler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(ganttContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        switchTab(activeTab)
    }

    private fun updateSearchVisibility() {
        logSearchInput.visibility = if (activeTab == TAB_LOGS && searchExpanded) View.VISIBLE else View.GONE
        if (!searchExpanded && logSearchQuery.isNotEmpty()) {
            logSearchQuery = ""
            logSearchInput.setText("")
            refreshLogs()
        }
    }

    private fun switchTab(tab: Int) {
        activeTab = tab
        val isLogs = tab == TAB_LOGS
        logsContainer.visibility = if (isLogs) View.VISIBLE else View.GONE
        ganttContainer.visibility = if (isLogs) View.GONE else View.VISIBLE
        searchIconBtn.visibility = if (isLogs) View.VISIBLE else View.GONE

        tabLogsBtn.background = GradientDrawable().apply {
            setColor(if (isLogs) color(R.color.primary) else Color.TRANSPARENT)
            cornerRadius = dp(7).toFloat()
        }
        tabLogsBtn.setTextColor(if (isLogs) Color.WHITE else color(R.color.text_secondary))

        tabGanttBtn.background = GradientDrawable().apply {
            setColor(if (!isLogs) color(R.color.primary) else Color.TRANSPARENT)
            cornerRadius = dp(7).toFloat()
        }
        tabGanttBtn.setTextColor(if (!isLogs) Color.WHITE else color(R.color.text_secondary))

        if (isLogs) {
            updateSearchVisibility()
            refreshLogs()
        } else {
            renderGanttFilterBar()
            loadTraces()
        }
    }

    private fun stylePillButton(tv: TextView, active: Boolean, danger: Boolean = false) {
        tv.setTypeface(tv.typeface, if (active) Typeface.BOLD else Typeface.NORMAL)
        tv.background = GradientDrawable().apply {
            val bg = when {
                active && danger -> 0xFFDC2626.toInt()
                active -> color(R.color.primary)
                else -> if (dark) 0xFF1A2438.toInt() else 0xFFE8EEF6.toInt()
            }
            setColor(bg)
            cornerRadius = dp(14).toFloat()
        }
        tv.setTextColor(if (active) Color.WHITE else color(R.color.text_primary))
    }

    private fun showMoreMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        val verboseOn = LogCollector.isVerboseDebugEnabled()
        val verboseItem = menu.menu.add(0, 1, 0, getString(R.string.dev_verbose_log_title)).apply {
            isCheckable = true
            isChecked = verboseOn
        }
        if (activeTab == TAB_LOGS) {
            menu.menu.add(0, 2, 1, getString(R.string.log_copy_filtered))
            menu.menu.add(0, 3, 2, getString(R.string.log_export))
            menu.menu.add(0, 4, 3, getString(R.string.log_clear))
        } else {
            menu.menu.add(0, 5, 1, getString(R.string.pipeline_explorer_clear))
        }
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                verboseItem.itemId -> {
                    val next = !LogCollector.isVerboseDebugEnabled()
                    LogCollector.setVerboseDebugEnabled(this, next)
                    UiUtils.showToast(
                        this,
                        getString(if (next) R.string.dev_verbose_log_enabled_toast else R.string.dev_verbose_log_disabled_toast),
                    )
                    if (activeTab == TAB_LOGS) refreshLogs()
                    true
                }
                2 -> {
                    val raw = logBlockAdapter.formattedSanitizedText()
                    val text = if (raw.length > 256_000) raw.take(256_000) + "\n...[truncated]" else raw
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    runCatching { cm?.setPrimaryClip(ClipData.newPlainText("starflow_filtered_logs", text)) }
                        .onSuccess { UiUtils.showToast(this, getString(R.string.log_copied)) }
                        .onFailure { UiUtils.showToast(this, getString(R.string.log_export_failed_details)) }
                    true
                }
                3 -> {
                    lifecycleScope.launch {
                        try {
                            val exported = withContext(Dispatchers.IO) { LogExporter.export(applicationContext) }
                            if (!isFinishing && !isDestroyed) {
                                UiUtils.showToast(this@PipelineTraceExplorerActivity, getString(R.string.log_exported, exported.location))
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            if (!isFinishing && !isDestroyed) {
                                UiUtils.showToast(this@PipelineTraceExplorerActivity, getString(R.string.log_export_failed_details))
                            }
                        }
                    }
                    true
                }
                4 -> {
                    LogCollector.clear()
                    expandedOverrides.clear()
                    refreshLogs()
                    UiUtils.showToast(this, getString(R.string.log_clear))
                    true
                }
                5 -> {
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
                    true
                }
                else -> false
            }
        }
        menu.show()
    }

    private fun showLogDomainMenu(anchor: View) {
        val options: List<Pair<LogDomain?, String>> = listOf(
            null to getString(R.string.log_domain_all),
            LogDomain.MANGA to LogBlockGrouper.domainDisplayName(LogDomain.MANGA, this),
            LogDomain.NOVEL to LogBlockGrouper.domainDisplayName(LogDomain.NOVEL, this),
            LogDomain.SCREENSHOT to LogBlockGrouper.domainDisplayName(LogDomain.SCREENSHOT, this),
            LogDomain.GAME to LogBlockGrouper.domainDisplayName(LogDomain.GAME, this),
            LogDomain.MODEL to LogBlockGrouper.domainDisplayName(LogDomain.MODEL, this),
            LogDomain.NETWORK to LogBlockGrouper.domainDisplayName(LogDomain.NETWORK, this),
            LogDomain.CRASH to LogBlockGrouper.domainDisplayName(LogDomain.CRASH, this),
            LogDomain.SYSTEM to LogBlockGrouper.domainDisplayName(LogDomain.SYSTEM, this),
        )
        val menu = PopupMenu(this, anchor)
        options.forEachIndexed { i, (_, label) -> menu.menu.add(0, i, i, label) }
        menu.setOnMenuItemClickListener { item ->
            selectedLogDomain = options.getOrNull(item.itemId)?.first
            refreshLogs()
            true
        }
        menu.show()
    }

    private fun showGanttDomainMenu(anchor: View) {
        val options = listOf(
            PipelineModule.MANGA_READER to getString(R.string.pipeline_mod_manga_reader),
            PipelineModule.NOVEL_READER to getString(R.string.pipeline_mod_novel_reader),
            PipelineModule.MANGA_FLOATING to getString(R.string.pipeline_mod_manga_floating),
            PipelineModule.GAME_FLOATING to getString(R.string.pipeline_mod_game_floating),
        )
        val menu = PopupMenu(this, anchor)
        options.forEachIndexed { i, (_, label) -> menu.menu.add(0, i, i, label) }
        menu.setOnMenuItemClickListener { item ->
            val picked = options.getOrNull(item.itemId)?.first ?: return@setOnMenuItemClickListener false
            selectedModule = picked
            renderGanttFilterBar()
            loadTraces()
            true
        }
        menu.show()
    }

    private fun renderGanttFilterBar() {
        val modLabel = when (selectedModule) {
            PipelineModule.NOVEL_READER -> getString(R.string.pipeline_mod_novel_reader)
            PipelineModule.MANGA_FLOATING -> getString(R.string.pipeline_mod_manga_floating)
            PipelineModule.GAME_FLOATING -> getString(R.string.pipeline_mod_game_floating)
            else -> getString(R.string.pipeline_mod_manga_reader)
        }
        ganttDomainDropBtn.text = "$modLabel ▾"
        stylePillButton(ganttDomainDropBtn, active = true)
        stylePillButton(ganttOnlyIssueBtn, active = ganttOnlyIssues, danger = true)
    }

    private fun refreshLogs(debounceMs: Long = 0L) {
        val verboseOn = LogCollector.isVerboseDebugEnabled()
        verboseNoticeBar.visibility = if (verboseOn) View.VISIBLE else View.GONE

        stylePillButton(logOnlyIssueBtn, active = logOnlyIssues, danger = true)
        val domLabel = selectedLogDomain?.let { LogBlockGrouper.domainDisplayName(it, this) }
            ?: getString(R.string.log_domain_all)
        logDomainDropBtn.text = "$domLabel ▾"
        stylePillButton(logDomainDropBtn, active = selectedLogDomain != null)

        val onlyIssuesSnap = logOnlyIssues
        val domainSnap = selectedLogDomain
        val keywordSnap = logSearchQuery
        refreshLogsJob?.cancel()
        refreshLogsJob = lifecycleScope.launch {
            if (debounceMs > 0L) kotlinx.coroutines.delay(debounceMs)
            val (entries, blocks) = withContext(Dispatchers.Default) {
                val queried = LogCollector.queryLogs(
                    levels = if (onlyIssuesSnap) setOf("W", "E") else null,
                    domains = domainSnap?.let { setOf(it) },
                    keyword = keywordSnap,
                    includeVerbose = verboseOn,
                )
                queried to LogBlockGrouper.group(queried, this@PipelineTraceExplorerActivity)
            }
            if (isFinishing || isDestroyed) return@launch
            logBlockAdapter.submit(blocks)
            logStatsTv.text = getString(R.string.log_stats_format, blocks.size, entries.size)
            logEmptyView.visibility = if (blocks.isEmpty()) View.VISIBLE else View.GONE
            logRecycler.visibility = if (blocks.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun loadTraces() {
        val moduleSnap = selectedModule
        val onlyIssuesSnap = ganttOnlyIssues
        loadTracesJob?.cancel()
        loadTracesJob = lifecycleScope.launch {
            val raw = PipelineTraceStore.loadRecent(this@PipelineTraceExplorerActivity, moduleSnap, limit = 300)
            if (isFinishing || isDestroyed) return@launch
            val filtered = if (onlyIssuesSnap) raw.filter { TraceStatus.isIssue(it.status) } else raw
            val rows = buildGroupedRows(moduleSnap, filtered)
            ganttAdapter.submit(rows)
            ganttCountTv.text = getString(R.string.gantt_count_format, filtered.size)
            ganttEmptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            ganttRecycler.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun jumpFromLogToGantt(runTag: String, stage: String?) {
        lifecycleScope.launch {
            val found = PipelineTraceStore.loadByRunTag(this@PipelineTraceExplorerActivity, runTag)
            if (isFinishing || isDestroyed) return@launch
            if (found != null) {
                PipelineGanttSheet.showSnapshot(this@PipelineTraceExplorerActivity, found, focusStage = stage)
            } else {
                UiUtils.showToast(this@PipelineTraceExplorerActivity, getString(R.string.log_jump_gantt_not_found, runTag))
            }
        }
    }

    // ===== MERGED COLLAPSIBLE LOG BLOCK ADAPTER (NO PER-LINE CHAT BUBBLES) =====
    private inner class LogBlockAdapter(
        private val isExpanded: (LogBlockGrouper.LogBlock, Int) -> Boolean,
        private val onToggleExpand: (LogBlockGrouper.LogBlock, Int) -> Unit,
        private val onOpenGantt: (runTag: String, stage: String?) -> Unit,
    ) : RecyclerView.Adapter<LogBlockAdapter.BlockHolder>() {

        private val blocks = mutableListOf<LogBlockGrouper.LogBlock>()
        private val headerTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        private val lineTimeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

        fun submit(newBlocks: List<LogBlockGrouper.LogBlock>) {
            blocks.clear()
            blocks.addAll(newBlocks)
            notifyDataSetChanged()
        }

        fun formattedSanitizedText(): String {
            val allEntries = blocks.asReversed().flatMap { it.entries }
            return LogCollector.sanitize(allEntries.joinToString("\n") { it.format() })
        }

        inner class BlockHolder(
            val card: LinearLayout,
            val headerRow: LinearLayout,
            val chevronTv: TextView,
            val titleTv: TextView,
            val metaTv: TextView,
            val ganttBtn: TextView,
            val summaryTv: TextView,
            val divider: View,
            val bodyTv: TextView,
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BlockHolder {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }

            val headerRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(9), dp(10), dp(7))
            }
            val chevronTv = TextView(parent.context).apply {
                textSize = 12f
                setPadding(0, 0, dp(6), 0)
            }
            val titleBox = LinearLayout(parent.context).apply { orientation = LinearLayout.VERTICAL }
            val titleTv = TextView(parent.context).apply {
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text_primary))
            }
            val metaTv = TextView(parent.context).apply {
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(color(R.color.text_secondary))
            }
            titleBox.addView(titleTv)
            titleBox.addView(metaTv)

            val ganttBtn = TextView(parent.context).apply {
                text = getString(R.string.log_block_gantt_btn)
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                visibility = View.GONE
            }
            headerRow.addView(chevronTv)
            headerRow.addView(titleBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            headerRow.addView(ganttBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            })

            val summaryTv = TextView(parent.context).apply {
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(11), dp(0), dp(11), dp(9))
            }

            val divider = View(parent.context).apply {
                setBackgroundColor(color(R.color.divider))
            }

            val bodyTv = TextView(parent.context).apply {
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setPadding(dp(11), dp(7), dp(11), dp(9))
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextIsSelectable(true)
            }

            card.addView(headerRow)
            card.addView(summaryTv)
            card.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            card.addView(bodyTv)
            return BlockHolder(card, headerRow, chevronTv, titleTv, metaTv, ganttBtn, summaryTv, divider, bodyTv)
        }

        override fun getItemCount(): Int = blocks.size

        override fun onBindViewHolder(holder: BlockHolder, position: Int) {
            val block = blocks[position]
            val expanded = isExpanded(block, position)

            val statusDot = when {
                block.errorCount > 0 -> "●"
                block.warnCount > 0 -> "●"
                else -> "●"
            }
            val dotColor = when {
                block.errorCount > 0 -> 0xFFEF4444.toInt()
                block.warnCount > 0 -> 0xFFF59E0B.toInt()
                block.runTag != null -> if (dark) 0xFF34D399.toInt() else 0xFF15803D.toInt()
                else -> if (dark) 0xFF38BDF8.toInt() else 0xFF0284C7.toInt()
            }

            holder.card.background = GradientDrawable().apply {
                setColor(if (dark) 0xFF131B2B.toInt() else Color.WHITE)
                val stroke = when {
                    block.errorCount > 0 -> 0x66EF4444
                    block.warnCount > 0 -> 0x55F59E0B
                    else -> color(R.color.divider)
                }
                setStroke(dp(1), stroke)
                cornerRadius = dp(10).toFloat()
            }

            holder.chevronTv.text = if (expanded) "▾" else "▸"
            holder.chevronTv.setTextColor(dotColor)

            val titleSp = SpannableStringBuilder("$statusDot ${block.title}")
            titleSp.setSpan(ForegroundColorSpan(dotColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            holder.titleTv.text = titleSp

            val timePart = headerTimeFmt.format(Date(block.lastTimestamp))
            val issuePart = buildList {
                if (block.errorCount > 0) add(getString(R.string.log_block_err_count, block.errorCount))
                if (block.warnCount > 0) add(getString(R.string.log_block_warn_count, block.warnCount))
            }.joinToString(" ")
            holder.metaTv.text = listOf(timePart, getString(R.string.log_block_entry_count, block.entries.size), issuePart)
                .filter { it.isNotBlank() }
                .joinToString(" · ")

            if (!block.runTag.isNullOrBlank()) {
                holder.ganttBtn.visibility = View.VISIBLE
                holder.ganttBtn.setTextColor(if (dark) 0xFF7DD3FC.toInt() else 0xFF0369A1.toInt())
                holder.ganttBtn.background = GradientDrawable().apply {
                    setColor(if (dark) 0x2438BDF8 else 0x160284C7)
                    setStroke(dp(1), if (dark) 0x4D38BDF8 else 0x4D0284C7)
                    cornerRadius = dp(7).toFloat()
                }
                holder.ganttBtn.setOnClickListener { onOpenGantt(block.runTag, block.focusStage) }
            } else {
                holder.ganttBtn.visibility = View.GONE
                holder.ganttBtn.setOnClickListener(null)
            }

            holder.headerRow.setOnClickListener {
                val p = holder.adapterPosition
                if (p == RecyclerView.NO_POSITION) return@setOnClickListener
                onToggleExpand(block, p)
            }

            if (!expanded) {
                holder.summaryTv.visibility = View.VISIBLE
                holder.summaryTv.text = block.summary
                holder.summaryTv.setTextColor(
                    when {
                        block.errorCount > 0 -> if (dark) 0xFFFCA5A5.toInt() else 0xFFB91C1C.toInt()
                        block.warnCount > 0 -> if (dark) 0xFFFDE68A.toInt() else 0xFF92400E.toInt()
                        else -> color(R.color.text_secondary)
                    }
                )
                holder.summaryTv.setOnClickListener {
                    val p = holder.adapterPosition
                    if (p == RecyclerView.NO_POSITION) return@setOnClickListener
                    onToggleExpand(block, p)
                }
                holder.divider.visibility = View.GONE
                holder.bodyTv.visibility = View.GONE
            } else {
                holder.summaryTv.visibility = View.GONE
                holder.divider.visibility = View.VISIBLE
                holder.bodyTv.visibility = View.VISIBLE
                holder.bodyTv.text = buildCompactLogStream(block.entries)
            }
        }

        private fun buildCompactLogStream(entries: List<LogCollector.LogEntry>): SpannableStringBuilder {
            val ssb = SpannableStringBuilder()
            entries.forEachIndexed { idx, e ->
                if (idx > 0) ssb.append('\n')
                val lineStart = ssb.length
                val ts = lineTimeFmt.format(Date(e.timestamp))
                val stagePart = if (!e.stage.isNullOrBlank()) "[${e.stage}] " else ""
                val msg = LogCollector.sanitize(e.message)
                ssb.append(ts).append(' ').append(e.level).append('/').append(e.tag).append(": ").append(stagePart).append(msg)
                if (e.throwable != null) {
                    val stack = LogCollector.sanitize(android.util.Log.getStackTraceString(e.throwable).trimEnd())
                    if (stack.isNotBlank()) ssb.append('\n').append(stack)
                }
                val lineColor = when (e.level) {
                    "E" -> if (dark) 0xFFFCA5A5.toInt() else 0xFFB91C1C.toInt()
                    "W" -> if (dark) 0xFFFDE68A.toInt() else 0xFFB45309.toInt()
                    "I" -> if (dark) 0xFF7DD3FC.toInt() else 0xFF0369A1.toInt()
                    "V" -> 0xFF64748B.toInt()
                    else -> color(R.color.text_primary)
                }
                ssb.setSpan(ForegroundColorSpan(lineColor), lineStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return ssb
        }
    }

    // ===== GROUPED GANTT ADAPTER =====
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
                item.meta.bookTitle.ifBlank { getString(R.string.gantt_group_ungrouped_book) }
            } else {
                dayFmt.format(Date(item.createdAt))
            }
            val g2 = if (isReader) {
                item.meta.chapterLabel.ifBlank {
                    if (item.meta.chapterIndex >= 0) getString(R.string.gantt_group_chapter_fallback, item.meta.chapterIndex + 1)
                    else getString(R.string.gantt_group_unchaptered)
                }
            } else {
                val sid = item.meta.sessionId
                if (sid.isNotBlank()) getString(R.string.gantt_group_session_fmt, sid.take(8))
                else getString(R.string.gantt_group_default_session)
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
                is GroupRow.PrimaryHeader -> (holder.itemView as TextView).text = "${row.icon} ${row.title} (${row.count})"
                is GroupRow.SecondaryHeader -> (holder.itemView as TextView).text = row.title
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
}
