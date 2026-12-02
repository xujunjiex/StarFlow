package com.moe.starflow.ui.telemetry

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.moe.starflow.R
import com.moe.starflow.telemetry.PipelineTraceCodec
import com.moe.starflow.telemetry.PipelineTraceSnapshot
import com.moe.starflow.telemetry.PipelineTraceStore
import com.moe.starflow.utils.UiUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 复用型原生甘特图底部面板（对齐 `BookDataSheet` 视觉语言）：
 * - 支持按 `recordKey` 加载同一页/同一记录的历次执行追踪，并提供顶部版本切换条；
 * - 内置 `1× / 2× / 4× / 8× / 12×` 快捷缩放 + 双指无级捏合缩放 + 点击色块查看源码/线程/锁详情；
 * - 支持一键复制完整 JSON 以便排查与分享；旧记录无数据时温和显示空态。
 */
object PipelineGanttSheet {

    fun showForRecordKey(context: Context, recordKey: String, fallbackTitle: String? = null): BottomSheetDialog {
        return showInternal(context, fallbackTitle ?: context.getString(R.string.pipeline_gantt_title)) {
            PipelineTraceStore.loadForRecordKey(context, recordKey)
        }
    }

    fun showForTraceId(context: Context, traceId: Long, fallbackTitle: String? = null): BottomSheetDialog {
        return showInternal(context, fallbackTitle ?: context.getString(R.string.pipeline_gantt_title)) {
            listOfNotNull(PipelineTraceStore.loadById(context, traceId))
        }
    }

    fun showSnapshot(context: Context, snapshot: PipelineTraceSnapshot): BottomSheetDialog {
        return showInternal(context, snapshot.title) { listOf(snapshot) }
    }

    private fun showInternal(
        context: Context,
        initialTitle: String,
        loader: suspend () -> List<PipelineTraceSnapshot>,
    ): BottomSheetDialog {
        fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()
        fun color(id: Int) = ContextCompat.getColor(context, id)
        val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        val dialog = BottomSheetDialog(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        dialog.setOnDismissListener { scope.cancel() }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.90f).toInt(),
            )
        }

        // Drag handle
        root.addView(
            View(context).apply {
                background = GradientDrawable().apply {
                    setColor(color(R.color.divider))
                    cornerRadius = dp(2).toFloat()
                }
            },
            LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(8)
            },
        )

        var activeSnapshot: PipelineTraceSnapshot? = null

        // Header
        val titleView = TextView(context).apply {
            text = initialTitle
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
        }
        val subtitleView = TextView(context).apply {
            textSize = 12f
            setTextColor(color(R.color.text_secondary))
        }
        val titleBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(subtitleView)
        }

        fun iconBtn(drawable: Int, descRes: Int, action: () -> Unit) = AppCompatImageButton(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setPadding(dp(9), dp(9), dp(9), dp(9))
            setImageResource(drawable)
            imageTintList = android.content.res.ColorStateList.valueOf(color(R.color.text_primary))
            contentDescription = context.getString(descRes)
            val tv = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
            setBackgroundResource(tv.resourceId)
            setOnClickListener { action() }
        }

        val copyBtn = TextView(context).apply {
            text = context.getString(R.string.pipeline_gantt_copy_json)
            textSize = 12f
            setTextColor(color(R.color.primary))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
            setOnClickListener {
                val snap = activeSnapshot ?: return@setOnClickListener
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("starflow_pipeline_trace", PipelineTraceCodec.toPrettyExportJson(snap)))
                UiUtils.showToast(context, context.getString(R.string.pipeline_gantt_json_copied))
            }
        }

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(titleBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(copyBtn)
            addView(iconBtn(R.drawable.ic_close, R.string.close) { dialog.dismiss() })
        }
        root.addView(header)

        // Content container (scrollable)
        val contentHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(16))
        }
        val statusMsg = TextView(context).apply {
            text = context.getString(R.string.pipeline_gantt_loading)
            textSize = 13f
            setTextColor(color(R.color.text_secondary))
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(36), dp(16), dp(36))
        }
        contentHost.addView(statusMsg)

        // Run selector strip (visible when >1 runs exist)
        val runChipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val runStrip = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(runChipRow)
        }
        contentHost.addView(runStrip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // KPI row
        val kpiRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        contentHost.addView(kpiRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // Zoom toolbar
        val zoomLabel = TextView(context).apply {
            text = "1.0×"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(color(R.color.text_primary))
        }
        val zoomButtons = mutableListOf<Pair<Float, TextView>>()
        val zoomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val ganttView = PipelineGanttView(context).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF12161C.toInt() else 0xFFF7F9FC.toInt())
                setStroke(dp(1), color(R.color.divider))
                cornerRadius = dp(10).toFloat()
            }
            clipToOutline = true
        }

        zoomBar.addView(TextView(context).apply {
            text = context.getString(R.string.pipeline_gantt_zoom_hint)
            textSize = 11.5f
            setTextColor(color(R.color.text_secondary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        for (preset in listOf(1f, 2f, 4f, 8f, 12f)) {
            val btn = TextView(context).apply {
                text = "${preset.toInt()}×"
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener { ganttView.setZoomLevel(preset) }
            }
            zoomButtons += preset to btn
            zoomBar.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(4)
            })
        }
        zoomBar.addView(zoomLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
        contentHost.addView(zoomBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        contentHost.addView(ganttView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(290)).apply {
            bottomMargin = dp(10)
        })

        // Bar inspector card
        val inspectorCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF1B212A.toInt() else 0xFFF1F5F9.toInt())
                setStroke(dp(1), color(R.color.divider))
                cornerRadius = dp(10).toFloat()
            }
        }
        val inspTitle = TextView(context).apply {
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
        }
        val inspTiming = TextView(context).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(color(R.color.primary))
        }
        val inspMeta = TextView(context).apply {
            textSize = 12f
            setTextColor(color(R.color.text_secondary))
            setTextIsSelectable(true)
        }
        inspectorCard.addView(inspTitle)
        inspectorCard.addView(inspTiming, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        inspectorCard.addView(inspMeta, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        contentHost.addView(inspectorCard)

        val scroll = NestedScrollView(context).apply {
            isFillViewport = true
            addView(contentHost)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fun styleZoomChips(current: Float) {
            zoomLabel.text = String.format(Locale.US, "%.1f×", current)
            for ((preset, btn) in zoomButtons) {
                val active = kotlin.math.abs(current - preset) < 0.25f
                btn.background = GradientDrawable().apply {
                    setColor(if (active) color(R.color.primary) else if (dark) 0xFF21262D.toInt() else 0xFFEAEFF4.toInt())
                    cornerRadius = dp(6).toFloat()
                }
                btn.setTextColor(if (active) Color.WHITE else color(R.color.text_primary))
            }
        }

        ganttView.onZoomChanged = { z -> styleZoomChips(z) }
        ganttView.onBarSelected = { bar ->
            if (bar == null) {
                inspectorCard.visibility = View.GONE
            } else {
                inspectorCard.visibility = View.VISIBLE
                inspTitle.text = bar.span.label
                inspTiming.text = "${bar.span.startMs}ms → ${bar.span.endMs}ms（${bar.span.durationMs}ms）"
                val parts = buildList {
                    if (bar.span.fn.isNotBlank()) add("${context.getString(R.string.pipeline_gantt_fn)}: ${bar.span.fn}")
                    val tl = listOf(bar.span.thread, bar.span.lockState).filter { it.isNotBlank() }.joinToString(" · ")
                    if (tl.isNotBlank()) add("${context.getString(R.string.pipeline_gantt_thread_lock)}: $tl")
                    if (bar.span.note.isNotBlank()) add(bar.span.note)
                }
                inspMeta.text = parts.joinToString("\n").ifBlank { bar.span.kind.code }
            }
        }

        fun makeKpi(label: String, value: String): View = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF1B212A.toInt() else 0xFFF1F5F9.toInt())
                setStroke(dp(1), color(R.color.divider))
                cornerRadius = dp(8).toFloat()
            }
            addView(TextView(context).apply {
                text = label
                textSize = 10.5f
                setTextColor(color(R.color.text_secondary))
            })
            addView(TextView(context).apply {
                text = value
                textSize = 13.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text_primary))
            })
        }

        fun bindSnapshot(snap: PipelineTraceSnapshot) {
            activeSnapshot = snap
            titleView.text = snap.title.ifBlank { initialTitle }
            val timeStr = DateFormat.format("MM-dd HH:mm:ss", snap.createdAt)
            subtitleView.text = listOf(snap.mode, snap.engineSummary, timeStr.toString())
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            copyBtn.visibility = View.VISIBLE
            statusMsg.visibility = View.GONE
            kpiRow.visibility = View.VISIBLE
            zoomBar.visibility = View.VISIBLE
            ganttView.visibility = View.VISIBLE

            kpiRow.removeAllViews()
            val items = listOf(
                context.getString(R.string.pipeline_gantt_kpi_ttfp) to formatSec(snap.ttfpMs),
                context.getString(R.string.pipeline_gantt_kpi_total) to formatSec(snap.totalMs),
                context.getString(R.string.pipeline_gantt_kpi_api) to "${snap.apiCalls}",
                context.getString(R.string.pipeline_gantt_kpi_status) to snap.status,
            )
            items.forEachIndexed { i, (k, v) ->
                kpiRow.addView(
                    makeKpi(k, v),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i > 0) marginStart = dp(6)
                    },
                )
            }
            ganttView.setTrace(snap)
            styleZoomChips(1f)
        }

        dialog.setContentView(root)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundResource(if (dark) R.drawable.bg_bottom_sheet_dark else R.drawable.bg_bottom_sheet_light)
            dialog.behavior.apply {
                skipCollapsed = true
                state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
        dialog.show()

        scope.launch {
            val traces = loader()
            if (traces.isEmpty()) {
                statusMsg.text = context.getString(R.string.pipeline_gantt_empty)
                return@launch
            }
            if (traces.size > 1) {
                runStrip.visibility = View.VISIBLE
                var selectedIdx = 0
                fun renderChips() {
                    runChipRow.removeAllViews()
                    traces.forEachIndexed { idx, item ->
                        val active = idx == selectedIdx
                        val chip = TextView(context).apply {
                            text = "#${traces.size - idx} · ${formatSec(item.totalMs)} · ${item.status}"
                            textSize = 11.5f
                            setPadding(dp(10), dp(5), dp(10), dp(5))
                            background = GradientDrawable().apply {
                                setColor(if (active) color(R.color.primary) else if (dark) 0xFF21262D.toInt() else 0xFFEAEFF4.toInt())
                                cornerRadius = dp(14).toFloat()
                            }
                            setTextColor(if (active) Color.WHITE else color(R.color.text_primary))
                            setOnClickListener {
                                selectedIdx = idx
                                renderChips()
                                bindSnapshot(item)
                            }
                        }
                        runChipRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            if (idx > 0) marginStart = dp(6)
                        })
                    }
                }
                renderChips()
            }
            bindSnapshot(traces.first())
        }
        return dialog
    }

    private fun formatSec(ms: Long): String =
        if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.2fs", ms / 1000.0)
}
