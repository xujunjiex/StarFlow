package com.moe.starflow.ui.telemetry

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 全局执行流水线甘特图浏览页（供调试模式快捷入口、历史页设置菜单与开发者页随时打开）。
 * 按 4 大模块筛选查看全部近期执行轨迹（含缓存命中、OCR_ONLY、失败与取消记录）。
 */
class PipelineTraceExplorerActivity : BaseActivity() {

    companion object {
        private const val EXTRA_MODULE = "extra_module"

        fun open(context: Context, initialModule: String? = null) {
            val intent = Intent(context, PipelineTraceExplorerActivity::class.java).apply {
                if (!initialModule.isNullOrBlank()) putExtra(EXTRA_MODULE, initialModule)
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private var selectedModule: String? = null
    private lateinit var chipRow: LinearLayout
    private lateinit var emptyView: TextView
    private lateinit var recycler: RecyclerView
    private val adapter = TraceAdapter { item ->
        PipelineGanttSheet.showForTraceId(this, item.id, item.title)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)
    private val dark: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedModule = intent.getStringExtra(EXTRA_MODULE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(if (dark) 0xFF0D1117.toInt() else 0xFFF6F8FA.toInt())
            fitsSystemWindows = true
        }

        // Top toolbar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 20f
            setTextColor(color(R.color.text_primary))
            setPadding(dp(8), dp(4), dp(12), dp(4))
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = getString(R.string.pipeline_explorer_title)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
        }
        val clearBtn = TextView(this).apply {
            text = getString(R.string.pipeline_explorer_clear)
            textSize = 13f
            setTextColor(color(R.color.primary))
            setPadding(dp(10), dp(6), dp(8), dp(6))
            setOnClickListener { confirmClear() }
        }
        topBar.addView(backBtn)
        topBar.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(clearBtn)
        root.addView(topBar)

        // Filter chips
        chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        })

        emptyView = TextView(this).apply {
            text = getString(R.string.pipeline_gantt_empty)
            textSize = 14f
            setTextColor(color(R.color.text_secondary))
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(48), dp(24), dp(48))
            visibility = View.GONE
        }
        root.addView(emptyView)

        recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PipelineTraceExplorerActivity)
            adapter = this@PipelineTraceExplorerActivity.adapter
            setPadding(dp(12), dp(4), dp(12), dp(16))
            clipToPadding = false
        }
        root.addView(recycler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        renderFilterChips()
        loadTraces()
    }

    private fun renderFilterChips() {
        chipRow.removeAllViews()
        val filters = listOf(
            null to getString(R.string.pipeline_mod_all),
            PipelineModule.MANGA_READER to getString(R.string.pipeline_mod_manga_reader),
            PipelineModule.MANGA_FLOATING to getString(R.string.pipeline_mod_manga_floating),
            PipelineModule.GAME_FLOATING to getString(R.string.pipeline_mod_game_floating),
            PipelineModule.TEXT_PAGE to getString(R.string.pipeline_mod_text_page),
            PipelineModule.NOVEL_READER to getString(R.string.pipeline_mod_novel_reader),
        )
        filters.forEachIndexed { idx, (mod, label) ->
            val active = selectedModule == mod
            val chip = TextView(this).apply {
                text = label
                textSize = 12.5f
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = GradientDrawable().apply {
                    setColor(if (active) color(R.color.primary) else if (dark) 0xFF21262D.toInt() else 0xFFEAEFF4.toInt())
                    cornerRadius = dp(16).toFloat()
                }
                setTextColor(if (active) Color.WHITE else color(R.color.text_primary))
                setOnClickListener {
                    selectedModule = mod
                    renderFilterChips()
                    loadTraces()
                }
            }
            chipRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) marginStart = dp(6)
            })
        }
    }

    private fun loadTraces() {
        lifecycleScope.launch {
            val list = PipelineTraceStore.loadRecent(this@PipelineTraceExplorerActivity, selectedModule, limit = 250)
            adapter.submit(list)
            emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            recycler.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun confirmClear() {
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
    }

    private inner class TraceAdapter(
        private val onClick: (PipelineTraceSnapshot) -> Unit,
    ) : RecyclerView.Adapter<TraceAdapter.Holder>() {
        private val items = mutableListOf<PipelineTraceSnapshot>()

        fun submit(newItems: List<PipelineTraceSnapshot>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        inner class Holder(
            val card: LinearLayout,
            val titleTv: TextView,
            val timingTv: TextView,
            val subTv: TextView,
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(if (dark) 0xFF181E26.toInt() else Color.WHITE)
                    setStroke(dp(1), color(R.color.divider))
                    cornerRadius = dp(10).toFloat()
                }
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            val row1 = LinearLayout(parent.context).apply { gravity = Gravity.CENTER_VERTICAL }
            val titleTv = TextView(parent.context).apply {
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text_primary))
            }
            val timingTv = TextView(parent.context).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
            }
            row1.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row1.addView(timingTv)
            val subTv = TextView(parent.context).apply {
                textSize = 11.5f
                setTextColor(color(R.color.text_secondary))
            }
            card.addView(row1)
            card.addView(subTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            })
            return Holder(card, titleTv, timingTv, subTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.titleTv.text = item.title
            holder.timingTv.text = "${formatMs(item.totalMs)} · ${item.status}"
            holder.timingTv.setTextColor(
                when (item.status) {
                    TraceStatus.FAILED -> 0xFFE5534B.toInt()
                    TraceStatus.CANCELLED, TraceStatus.PARTIAL -> 0xFFD29922.toInt()
                    else -> if (dark) 0xFF3FB950.toInt() else 0xFF1A7F37.toInt()
                }
            )
            val ts = DateFormat.format("MM-dd HH:mm:ss", item.createdAt)
            holder.subTv.text = listOf(
                moduleLabel(item.module),
                item.mode,
                "TTFP ${formatMs(item.ttfpMs)}",
                "API ${item.apiCalls}",
                item.engineSummary,
                ts.toString(),
            ).filter { it.isNotBlank() }.joinToString(" · ")
            holder.card.setOnClickListener { onClick(item) }
        }

        private fun formatMs(ms: Long): String =
            if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.2fs", ms / 1000.0)

        private fun moduleLabel(mod: String): String = when (mod) {
            PipelineModule.MANGA_READER -> getString(R.string.pipeline_mod_manga_reader)
            PipelineModule.MANGA_FLOATING -> getString(R.string.pipeline_mod_manga_floating)
            PipelineModule.GAME_FLOATING -> getString(R.string.pipeline_mod_game_floating)
            PipelineModule.TEXT_PAGE -> getString(R.string.pipeline_mod_text_page)
            PipelineModule.NOVEL_READER -> getString(R.string.pipeline_mod_novel_reader)
            else -> mod
        }
    }
}
