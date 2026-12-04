package com.moe.starflow.ui.telemetry

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.moe.starflow.R
import com.moe.starflow.telemetry.PipelineDiagnosticExporter
import com.moe.starflow.telemetry.PipelineTraceCodec
import com.moe.starflow.telemetry.PipelineTraceSnapshot
import com.moe.starflow.telemetry.PipelineTraceStore
import com.moe.starflow.telemetry.TraceSpanKind
import com.moe.starflow.telemetry.TraceStatus
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.UiUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 复用型原生甘特图诊断底部面板（v2 竖屏垂直堆叠头部 + 自动诊断条 + 一键反馈诊断包 + 内嵌关联日志）。
 */
object PipelineGanttSheet {

    fun showForRecordKey(context: Context, recordKey: String, fallbackTitle: String? = null): BottomSheetDialog {
        return showInternal(context, fallbackTitle ?: context.getString(R.string.pipeline_gantt_title), null) {
            PipelineTraceStore.loadForRecordKey(context, recordKey)
        }
    }

    fun showForTraceId(
        context: Context,
        traceId: Long,
        fallbackTitle: String? = null,
        focusStage: String? = null,
    ): BottomSheetDialog {
        return showInternal(context, fallbackTitle ?: context.getString(R.string.pipeline_gantt_title), focusStage) {
            listOfNotNull(PipelineTraceStore.loadById(context, traceId))
        }
    }

    fun showForRunTag(
        context: Context,
        runTag: String,
        focusStage: String? = null,
    ): BottomSheetDialog {
        val cleanTag = runTag.trim().removePrefix("#")
        return showInternal(context, "#$cleanTag", focusStage) {
            listOfNotNull(PipelineTraceStore.loadByRunTag(context, cleanTag))
        }
    }

    fun showSnapshot(
        context: Context,
        snapshot: PipelineTraceSnapshot,
        focusStage: String? = null,
    ): BottomSheetDialog {
        return showInternal(context, snapshot.title, focusStage) { listOf(snapshot) }
    }

    private fun showInternal(
        context: Context,
        initialTitle: String,
        initialFocusStage: String?,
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
            setPadding(dp(14), dp(8), dp(14), dp(12))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.92f).toInt(),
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
        var selectedStage: String? = initialFocusStage
        var filterLogsBySelectedStage = !initialFocusStage.isNullOrBlank()
        var activePageFocus: String? = null

        val appVersion = runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            "StarFlow ${pi.versionName}"
        }.getOrDefault("StarFlow")

        // ===== CLEAN VERTICAL-STACKED HEADER (NEVER SQUISHED) =====
        val titleView = TextView(context).apply {
            text = initialTitle
            textSize = 16f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
        }
        val statusBadge = TextView(context).apply {
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            visibility = View.GONE
        }
        val closeBtn = AppCompatImageButton(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setPadding(dp(7), dp(7), dp(7), dp(7))
            setImageResource(R.drawable.ic_close)
            imageTintList = android.content.res.ColorStateList.valueOf(color(R.color.text_primary))
            contentDescription = context.getString(R.string.close)
            val tv = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
            setBackgroundResource(tv.resourceId)
            setOnClickListener { dialog.dismiss() }
        }
        val headerRow1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(statusBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            })
            addView(closeBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                marginStart = dp(4)
            })
        }
        root.addView(headerRow1)

        val subtitleView = TextView(context).apply {
            textSize = 11.5f
            setTextColor(color(R.color.text_secondary))
            setPadding(0, dp(2), 0, dp(6))
        }
        root.addView(subtitleView)

        // Row 3: Full-width compact action bar (Copy Bundle | Preview | JSON)
        fun makeActionButton(label: String, primary: Boolean, onClick: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = GradientDrawable().apply {
                    if (primary) {
                        setColor(color(R.color.primary))
                    } else {
                        setColor(if (dark) 0xFF1F2937.toInt() else 0xFFEFF4F9.toInt())
                        setStroke(dp(1), color(R.color.divider))
                    }
                    cornerRadius = dp(8).toFloat()
                }
                setTextColor(if (primary) Color.WHITE else color(R.color.text_primary))
                setOnClickListener { onClick() }
            }

        var previewDialog: AlertDialog? = null
        fun safeCopyToClipboard(label: String, raw: String, toastRes: Int) {
            val safeText = if (raw.length > 256_000) raw.take(256_000) + "\n...[truncated]" else raw
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            runCatching { cm?.setPrimaryClip(ClipData.newPlainText(label, safeText)) }
                .onSuccess { UiUtils.showToast(context, context.getString(toastRes)) }
                .onFailure { UiUtils.showToast(context, context.getString(R.string.log_export_failed_details)) }
        }

        fun showPreviewDialog(title: String, body: String) {
            previewDialog?.dismiss()
            val tv = TextView(context).apply {
                text = body
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(color(R.color.text_primary))
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setTextIsSelectable(true)
            }
            val sv = ScrollView(context).apply { addView(tv) }
            previewDialog = AlertDialog.Builder(context)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton(R.string.log_copy) { _, _ ->
                    safeCopyToClipboard("starflow_diag", body, R.string.pipeline_gantt_bundle_copied)
                }
                .setNegativeButton(R.string.close, null)
                .create().also { it.show() }
        }

        dialog.setOnDismissListener {
            previewDialog?.dismiss()
            previewDialog = null
        }

        val actionBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            addView(
                makeActionButton(context.getString(R.string.pipeline_gantt_copy_bundle), primary = true) {
                    val snap = activeSnapshot ?: return@makeActionButton
                    val bundle = PipelineDiagnosticExporter.buildFeedbackBundle(snap, appVersion = appVersion)
                    safeCopyToClipboard("starflow_diagnostic_bundle", bundle, R.string.pipeline_gantt_bundle_copied)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.55f),
            )
            addView(
                makeActionButton(context.getString(R.string.pipeline_gantt_preview_bundle), primary = false) {
                    val snap = activeSnapshot ?: return@makeActionButton
                    val bundle = PipelineDiagnosticExporter.buildFeedbackBundle(snap, appVersion = appVersion)
                    showPreviewDialog(context.getString(R.string.pipeline_gantt_copy_bundle), bundle)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply { marginStart = dp(6) },
            )
            addView(
                makeActionButton("JSON", primary = false) {
                    val snap = activeSnapshot ?: return@makeActionButton
                    val json = PipelineTraceCodec.toPrettyExportJson(snap)
                    safeCopyToClipboard("starflow_pipeline_trace", json, R.string.pipeline_gantt_json_copied)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.75f).apply { marginStart = dp(6) },
            )
        }
        root.addView(actionBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // Scrollable content body
        val contentHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(16))
        }
        val statusMsg = TextView(context).apply {
            text = context.getString(R.string.pipeline_gantt_loading)
            textSize = 13f
            setTextColor(color(R.color.text_secondary))
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(36), dp(16), dp(36))
        }
        contentHost.addView(statusMsg)

        // Auto diagnosis banner
        val diagBanner = TextView(context).apply {
            textSize = 12f
            setPadding(dp(11), dp(8), dp(11), dp(8))
            visibility = View.GONE
            setTextIsSelectable(true)
        }
        contentHost.addView(diagBanner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // Run selector strip (multiple runs for same key)
        val runChipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val runStrip = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(runChipRow)
        }
        contentHost.addView(runStrip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        // Page focus strip (for multi-page continuous Run Segments)
        val pageChipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val pageStrip = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(pageChipRow)
        }
        contentHost.addView(pageStrip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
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
            textSize = 11.5f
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
                setColor(if (dark) 0xFF0D1320.toInt() else 0xFFF7F9FC.toInt())
                setStroke(dp(1), color(R.color.divider))
                cornerRadius = dp(10).toFloat()
            }
            clipToOutline = true
        }

        zoomBar.addView(TextView(context).apply {
            text = context.getString(R.string.pipeline_gantt_zoom_hint)
            textSize = 11f
            setTextColor(color(R.color.text_secondary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        for (preset in listOf(1f, 2f, 4f, 8f, 12f)) {
            val btn = TextView(context).apply {
                text = "${preset.toInt()}×"
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setPadding(dp(7), dp(3), dp(7), dp(3))
                setOnClickListener { ganttView.setZoomLevel(preset) }
            }
            zoomButtons += preset to btn
            zoomBar.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(4)
            })
        }
        zoomBar.addView(zoomLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        contentHost.addView(zoomBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        contentHost.addView(ganttView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(270)).apply {
            bottomMargin = dp(8)
        })

        // Bar inspector card
        val inspectorCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF172033.toInt() else 0xFFF1F5F9.toInt())
                setStroke(dp(1), color(R.color.divider))
                cornerRadius = dp(10).toFloat()
            }
        }
        val inspTitle = TextView(context).apply {
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
        }
        val inspTiming = TextView(context).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(color(R.color.primary))
        }
        val inspMeta = TextView(context).apply {
            textSize = 11.5f
            setTextColor(color(R.color.text_secondary))
            setTextIsSelectable(true)
        }
        inspectorCard.addView(inspTitle)
        inspectorCard.addView(inspTiming, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        inspectorCard.addView(inspMeta, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })
        contentHost.addView(inspectorCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // ===== EMBEDDED CORRELATED LOGS PANEL =====
        val linkedLogsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF0B101D.toInt() else 0xFFF8FAFC.toInt())
                setStroke(dp(1), color(R.color.divider))
                cornerRadius = dp(10).toFloat()
            }
        }
        val linkedLogsHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(6))
        }
        val linkedLogsTitle = TextView(context).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
        }
        val linkedLogsScopeBtn = TextView(context).apply {
            textSize = 11f
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        val openInCenterBtn = TextView(context).apply {
            text = context.getString(R.string.pipeline_gantt_open_in_log_center)
            textSize = 11f
            setTextColor(color(R.color.primary))
            setPadding(dp(8), dp(3), dp(4), dp(3))
            setOnClickListener {
                val tag = activeSnapshot?.runTag.orEmpty()
                dialog.dismiss()
                PipelineTraceExplorerActivity.openLogs(
                    context,
                    initialQuery = if (tag.isNotBlank()) "#$tag" else null,
                )
            }
        }
        linkedLogsHeader.addView(linkedLogsTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        linkedLogsHeader.addView(linkedLogsScopeBtn)
        linkedLogsHeader.addView(openInCenterBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(4)
        })
        val linkedLogsContent = TextView(context).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(color(R.color.text_secondary))
            setPadding(dp(10), dp(4), dp(10), dp(10))
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        linkedLogsBox.addView(linkedLogsHeader)
        linkedLogsBox.addView(linkedLogsContent)
        contentHost.addView(linkedLogsBox)

        val scroll = NestedScrollView(context).apply {
            isFillViewport = true
            addView(contentHost)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fun refreshLinkedLogs() {
            val snap = activeSnapshot ?: return
            linkedLogsBox.visibility = View.VISIBLE
            val hasStage = !selectedStage.isNullOrBlank()
            if (!hasStage) filterLogsBySelectedStage = false
            val stageQuery = if (filterLogsBySelectedStage) selectedStage else null
            val entries = PipelineDiagnosticExporter.resolveCorrelatedLogs(
                snapshot = snap,
                includeVerbose = LogCollector.isVerboseDebugEnabled(),
                stageFilter = stageQuery,
            )
            val tagPart = if (snap.runTag.isNotBlank()) " #${snap.runTag}" else ""
            val countPart = if (entries.size > 40) "40/${entries.size}" else "${entries.size}"
            linkedLogsTitle.text = "${context.getString(R.string.pipeline_gantt_linked_logs)}$tagPart ($countPart)"

            linkedLogsScopeBtn.isEnabled = hasStage
            linkedLogsScopeBtn.alpha = if (hasStage) 1f else 0.45f
            linkedLogsScopeBtn.text = if (filterLogsBySelectedStage && hasStage) {
                "${context.getString(R.string.pipeline_gantt_linked_logs_stage)} ($selectedStage)"
            } else {
                context.getString(R.string.pipeline_gantt_linked_logs_all)
            }
            linkedLogsScopeBtn.background = GradientDrawable().apply {
                setColor(if (filterLogsBySelectedStage && hasStage) color(R.color.primary) else if (dark) 0xFF1F2937.toInt() else 0xFFE2E8F0.toInt())
                cornerRadius = dp(12).toFloat()
            }
            linkedLogsScopeBtn.setTextColor(if (filterLogsBySelectedStage && hasStage) Color.WHITE else color(R.color.text_primary))

            if (entries.isEmpty()) {
                linkedLogsContent.text = context.getString(R.string.pipeline_gantt_linked_logs_empty)
                return
            }
            val ssb = SpannableStringBuilder()
            val tail = entries.takeLast(40)
            for (e in tail) {
                val start = ssb.length
                ssb.append(LogCollector.sanitize(e.format())).append("\n")
                val c = when (e.level) {
                    "E" -> 0xFFF87171.toInt()
                    "W" -> 0xFFFBBF24.toInt()
                    "I" -> if (dark) 0xFF7DD3FC.toInt() else 0xFF0369A1.toInt()
                    else -> color(R.color.text_secondary)
                }
                ssb.setSpan(ForegroundColorSpan(c), start, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            linkedLogsContent.text = ssb
        }

        linkedLogsScopeBtn.setOnClickListener {
            if (selectedStage.isNullOrBlank()) return@setOnClickListener
            filterLogsBySelectedStage = !filterLogsBySelectedStage
            refreshLinkedLogs()
        }

        fun styleZoomChips(current: Float) {
            zoomLabel.text = String.format(Locale.US, "%.1f×", current)
            for ((preset, btn) in zoomButtons) {
                val active = kotlin.math.abs(current - preset) < 0.25f
                btn.background = GradientDrawable().apply {
                    setColor(if (active) color(R.color.primary) else if (dark) 0xFF1F2937.toInt() else 0xFFEAEFF4.toInt())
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
                selectedStage = bar.span.effectiveStage()
                inspTitle.text = "${bar.span.label}  [${bar.span.kind.code}]"
                inspTiming.text = "${bar.span.startMs}ms → ${bar.span.endMs}ms（${bar.span.durationMs}ms）"
                val parts = buildList {
                    if (bar.span.fn.isNotBlank()) add("${context.getString(R.string.pipeline_gantt_fn)}: ${bar.span.fn}")
                    val tl = listOf(bar.span.thread, bar.span.lockState).filter { it.isNotBlank() }.joinToString(" · ")
                    if (tl.isNotBlank()) add("${context.getString(R.string.pipeline_gantt_thread_lock)}: $tl")
                    if (bar.span.note.isNotBlank()) add(bar.span.note)
                }
                inspMeta.text = parts.joinToString("\n").ifBlank { bar.span.kind.code }
                if (filterLogsBySelectedStage) refreshLinkedLogs()
            }
        }

        fun makeKpi(label: String, value: String, accentColor: Int? = null): View = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(if (dark) 0xFF172033.toInt() else 0xFFF1F5F9.toInt())
                setStroke(dp(1), color(R.color.divider))
                cornerRadius = dp(8).toFloat()
            }
            addView(TextView(context).apply {
                text = label
                textSize = 10f
                maxLines = 1
                setTextColor(color(R.color.text_secondary))
            })
            addView(TextView(context).apply {
                text = value
                textSize = 13f
                maxLines = 1
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(accentColor ?: color(R.color.text_primary))
            })
        }

        fun renderPageFocusChips(snap: PipelineTraceSnapshot) {
            val pages = snap.spans.mapNotNull { it.pageLabel.takeIf(String::isNotBlank) }.distinct()
            if (pages.size <= 1) {
                pageStrip.visibility = View.GONE
                return
            }
            pageStrip.visibility = View.VISIBLE
            pageChipRow.removeAllViews()
            val allOptions = listOf<String?>(null) + pages
            allOptions.forEachIndexed { idx, p ->
                val selected = activePageFocus == p
                val chip = TextView(context).apply {
                    text = p ?: context.getString(R.string.pipeline_mod_all)
                    textSize = 11f
                    setPadding(dp(9), dp(4), dp(9), dp(4))
                    background = GradientDrawable().apply {
                        setColor(if (selected) color(R.color.primary) else if (dark) 0xFF1F2937.toInt() else 0xFFEAEFF4.toInt())
                        cornerRadius = dp(14).toFloat()
                    }
                    setTextColor(if (selected) Color.WHITE else color(R.color.text_primary))
                    setOnClickListener {
                        activePageFocus = p
                        ganttView.setHighlightPage(p)
                        renderPageFocusChips(snap)
                    }
                }
                pageChipRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) marginStart = dp(5)
                })
            }
        }

        fun bindSnapshot(snap: PipelineTraceSnapshot, focusStage: String? = null) {
            activeSnapshot = snap
            activePageFocus = null
            selectedStage = focusStage
            if (focusStage.isNullOrBlank()) filterLogsBySelectedStage = false
            titleView.text = snap.title.ifBlank { initialTitle }
            val (badgeBg, badgeFg, badgeLabel) = statusStyle(snap.status)
            statusBadge.visibility = View.VISIBLE
            statusBadge.text = badgeLabel
            statusBadge.setTextColor(badgeFg)
            statusBadge.background = GradientDrawable().apply {
                setColor(badgeBg)
                cornerRadius = dp(12).toFloat()
            }

            val timeStr = DateFormat.format("MM-dd HH:mm:ss", snap.createdAt).toString()
            val loc = listOf(snap.meta.bookTitle, snap.meta.chapterLabel).filter { it.isNotBlank() }.joinToString(" / ")
            subtitleView.text = listOf(
                loc,
                snap.engineSummary,
                if (snap.runTag.isNotBlank()) "#${snap.runTag}" else "",
                timeStr,
            ).filter { it.isNotBlank() }.joinToString(" · ")

            actionBar.visibility = View.VISIBLE
            statusMsg.visibility = View.GONE
            kpiRow.visibility = View.VISIBLE
            zoomBar.visibility = View.VISIBLE
            ganttView.visibility = View.VISIBLE

            val diag = PipelineDiagnosticExporter.buildDiagnosisSummary(snap)
            if (diag.isNotBlank()) {
                diagBanner.visibility = View.VISIBLE
                diagBanner.text = diag
                val isErr = snap.status == TraceStatus.FAILED || snap.status == TraceStatus.CIRCUIT_BROKEN
                val isWarn = snap.status == TraceStatus.PARTIAL || snap.status == TraceStatus.PAUSED || snap.status == TraceStatus.CANCELLED
                val bg = when {
                    isErr -> if (dark) 0x26EF4444 else 0x18DC2626
                    isWarn -> if (dark) 0x26F59E0B else 0x18D97706
                    else -> if (dark) 0x2210B981 else 0x1516A34A
                }
                val fg = when {
                    isErr -> if (dark) 0xFFFECACA.toInt() else 0xFF991B1B.toInt()
                    isWarn -> if (dark) 0xFFFDE68A.toInt() else 0xFF92400E.toInt()
                    else -> if (dark) 0xFFA7F3D0.toInt() else 0xFF065F46.toInt()
                }
                diagBanner.setTextColor(fg)
                diagBanner.background = GradientDrawable().apply {
                    setColor(bg)
                    setStroke(dp(1), fg and 0x55FFFFFF)
                    cornerRadius = dp(8).toFloat()
                }
            } else {
                diagBanner.visibility = View.GONE
            }

            renderPageFocusChips(snap)

            val issueCount = snap.spans.count { it.kind == TraceSpanKind.ERROR || it.kind == TraceSpanKind.FALLBACK }
            kpiRow.removeAllViews()
            val items = listOf(
                Triple(context.getString(R.string.pipeline_gantt_kpi_ttfp), if (snap.ttfpMs > 0L) formatSec(snap.ttfpMs) else "—", if (snap.ttfpMs > 0L) 0xFF10B981.toInt() else null),
                Triple(context.getString(R.string.pipeline_gantt_kpi_total), formatSec(snap.totalMs), null),
                Triple(context.getString(R.string.pipeline_gantt_kpi_api), "${snap.apiCalls}", 0xFFA855F7.toInt()),
                Triple("异常/降级", "$issueCount 处", if (issueCount > 0) 0xFFEF4444.toInt() else 0xFF10B981.toInt()),
            )
            items.forEachIndexed { i, (k, v, c) ->
                kpiRow.addView(
                    makeKpi(k, v, c),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i > 0) marginStart = dp(5)
                    },
                )
            }
            ganttView.setTrace(snap, focusStage = focusStage)
            refreshLinkedLogs()
        }

        dialog.setContentView(root)
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            if (bottomSheet != null) {
                BottomSheetBehavior.from(bottomSheet).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
            }
        }

        scope.launch {
            val traces = loader()
            if (traces.isEmpty()) {
                statusMsg.text = context.getString(R.string.pipeline_gantt_empty)
                return@launch
            }
            if (traces.size > 1) {
                runStrip.visibility = View.VISIBLE
                var selectedIdx = 0
                fun renderRunChips() {
                    runChipRow.removeAllViews()
                    traces.forEachIndexed { idx, t ->
                        val chip = TextView(context).apply {
                            val ts = DateFormat.format("HH:mm:ss", t.createdAt)
                            val tagStr = if (t.runTag.isNotBlank()) "#${t.runTag} " else ""
                            text = "${tagStr}${ts} (${formatSec(t.totalMs)})"
                            textSize = 11f
                            setPadding(dp(9), dp(4), dp(9), dp(4))
                            background = GradientDrawable().apply {
                                setColor(if (idx == selectedIdx) color(R.color.primary) else if (dark) 0xFF1F2937.toInt() else 0xFFEAEFF4.toInt())
                                cornerRadius = dp(14).toFloat()
                            }
                            setTextColor(if (idx == selectedIdx) Color.WHITE else color(R.color.text_primary))
                            setOnClickListener {
                                selectedIdx = idx
                                renderRunChips()
                                bindSnapshot(t)
                            }
                        }
                        runChipRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            if (idx > 0) marginStart = dp(6)
                        })
                    }
                }
                renderRunChips()
            }
            bindSnapshot(traces.first(), focusStage = initialFocusStage)
        }

        dialog.show()
        return dialog
    }

    private fun statusStyle(status: String): Triple<Int, Int, String> = when (status) {
        TraceStatus.SUCCESS -> Triple(0x2810B981, 0xFF10B981.toInt(), "成功")
        TraceStatus.CACHE_HIT -> Triple(0x2814B8A6, 0xFF14B8A6.toInt(), "缓存命中")
        TraceStatus.OCR_ONLY -> Triple(0x2838BDF8, 0xFF38BDF8.toInt(), "仅 OCR")
        TraceStatus.PARTIAL -> Triple(0x28F97316, 0xFFF97316.toInt(), "部分失败")
        TraceStatus.PAUSED -> Triple(0x28F59E0B, 0xFFF59E0B.toInt(), "已暂停")
        TraceStatus.CANCELLED -> Triple(0x28F59E0B, 0xFFF59E0B.toInt(), "已取消")
        TraceStatus.CIRCUIT_BROKEN -> Triple(0x28EF4444, 0xFFEF4444.toInt(), "已熔断")
        else -> Triple(0x28EF4444, 0xFFEF4444.toInt(), "失败")
    }

    private fun formatSec(ms: Long): String =
        if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.2fs", ms / 1000.0)
}
