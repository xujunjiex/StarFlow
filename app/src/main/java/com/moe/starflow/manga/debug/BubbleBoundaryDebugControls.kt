package com.moe.starflow.manga.debug

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.text.TextUtils
import android.widget.*
import androidx.core.content.ContextCompat
import com.moe.starflow.R
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.utils.FontSync

/** One control surface for screenshot overlays and the imported-page viewer. Owns UI selection only. */
internal class BubbleBoundaryDebugControls(
    context: Context,
    private val page: BoundaryPage,
    private val onSelection: (BoundaryDebugLayer, BoundaryDebugOptions) -> Unit,
    onClose: () -> Unit
) : LinearLayout(context) {
    private var layer = BoundaryDebugLayer.ALL
    private var selected: Int? = null
    private var rejected = false
    private val explanation = TextView(context)
    private val detail = TextView(context)
    private val selector = TextView(context)
    private var groupPopup: ListPopupWindow? = null
    private val buttons = mutableListOf<TextView>()
    private val primaryColor = ContextCompat.getColor(context, R.color.text_primary)
    private val secondary = ContextCompat.getColor(context, R.color.text_secondary)
    private val surface = run {
        val a = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground))
        try { a.getColor(0, 0xfffafafa.toInt()) } finally { a.recycle() }
    }
    private val labels = listOf(R.string.dev_boundary_all, R.string.dev_boundary_geometry, R.string.dev_boundary_interior, R.string.dev_boundary_protection)
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    init {
        orientation = VERTICAL
        setPadding(dp(16),dp(10),dp(16),dp(12))
        background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(18).toFloat() }
        elevation = dp(6).toFloat()
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val regions = page.regions().size
        val rejectedGroups = page.results.count { it.confidence == BoundaryConfidence.LOW }
        header.addView(TextView(context).apply {
            text = context.getString(R.string.dev_boundary_summary, regions, rejectedGroups, page.elapsedNanos/1_000_000)
            setTextColor(primaryColor); textSize = 14f
        }, LayoutParams(0,dp(40),1f))
        header.addView(TextView(context).apply {
            text = context.getString(R.string.dev_boundary_close); setTextColor(secondary); textSize = 13f
            gravity = Gravity.CENTER; setPadding(dp(12),0,dp(8),0); setOnClickListener { onClose() }
        }, LayoutParams(LayoutParams.WRAP_CONTENT,dp(40)))
        addView(header)
        val tabs = LinearLayout(context)
        labels.forEachIndexed { index, label ->
            val button = TextView(context).apply {
                text = context.getString(label); textSize = 13f; gravity = Gravity.CENTER
                setOnClickListener { layer = BoundaryDebugLayer.entries[index]; changed() }
            }
            buttons += button
            tabs.addView(button,LayoutParams(0,dp(40),1f).apply { marginEnd = dp(4) })
        }
        addView(tabs)
        explanation.apply { setTextColor(secondary); textSize = 12f; setPadding(0,dp(8),0,dp(4)) }
        addView(explanation)
        val selectionRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        selector.apply {
            setTextColor(primaryColor); textSize = 14f; gravity = Gravity.CENTER_VERTICAL
            setSingleLine(); ellipsize = TextUtils.TruncateAt.END
            setPadding(0,0,dp(12),0)
            setOnClickListener { showGroupPicker() }
        }
        selectionRow.addView(selector,LayoutParams(0,dp(44),1f))
        selectionRow.addView(CheckBox(context).apply {
            text = context.getString(R.string.dev_boundary_show_rejected); textSize = 12f; setTextColor(secondary)
            setOnCheckedChangeListener { _, checked -> rejected = checked; changed() }
        },LayoutParams(LayoutParams.WRAP_CONTENT,dp(44)))
        addView(selectionRow)
        detail.apply { setTextColor(secondary); textSize = 12f; maxLines = 3 }
        addView(detail)
        refresh()
        FontSync.applyToTree(this)
    }
    /** This view owns the anchored popup, including dismissal when its frame is removed. */
    private fun showGroupPicker() {
        val names = listOf(context.getString(R.string.dev_boundary_whole_page)) + page.results.map {
            "${it.group.id + 1} · ${status(it)}"
        }
        val popup = groupPopup ?: ListPopupWindow(context).also { groupPopup = it }
        popup.anchorView = selector
        popup.isModal = true
        popup.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        popup.setBackgroundDrawable(GradientDrawable().apply {
            setColor(surface); cornerRadius = dp(12).toFloat()
        })
        popup.width = minOf(dp(280), (width-paddingLeft-paddingRight).coerceAtLeast(dp(160)))
        popup.height = minOf(dp(264),names.size*dp(44))
        popup.setAdapter(object : ArrayAdapter<String>(context,android.R.layout.simple_list_item_1,names) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position,convertView,parent) as TextView).apply {
                    textSize = 13f; setTextColor(primaryColor); setSingleLine(); ellipsize = TextUtils.TruncateAt.END
                    height = dp(44); setPadding(dp(12),0,dp(12),0); gravity = Gravity.CENTER_VERTICAL
                    FontSync.applyToTree(this)
                }
        })
        popup.setOnItemClickListener { _, _, position, _ ->
            val next = page.results.getOrNull(position-1)?.group?.id
            popup.dismiss()
            if (selected != next) { selected = next; changed() }
        }
        popup.show()
        popup.setSelection(page.results.indexOfFirst { it.group.id == selected }+1)
    }
    override fun onDetachedFromWindow() {
        groupPopup?.dismiss()
        groupPopup = null
        super.onDetachedFromWindow()
    }
    private fun status(result: BoundaryResult): String = if (result.confidence == BoundaryConfidence.LOW && result.candidates.isNotEmpty())
        context.getString(R.string.dev_boundary_partial) else context.getString(reasonLabel(result.reason))
    private fun changed() { refresh(); onSelection(layer,BoundaryDebugOptions(selected,rejected)) }
    private fun refresh() {
        buttons.forEachIndexed { index, button ->
            val active = index == layer.ordinal
            button.setTextColor(if (active) primaryColor else secondary)
            button.background = GradientDrawable().apply {
                setColor(if (active) (primaryColor and 0xffffff) or 0x18000000 else 0)
                cornerRadius = dp(10).toFloat()
            }
            button.isSelected = active
        }
        explanation.setText(when(layer) {
            BoundaryDebugLayer.ALL -> R.string.dev_boundary_desc_all
            BoundaryDebugLayer.GEOMETRY -> R.string.dev_boundary_desc_geometry
            BoundaryDebugLayer.INTERIOR -> R.string.dev_boundary_desc_interior
            BoundaryDebugLayer.BOUNDARY -> R.string.dev_boundary_desc_protection
        })
        val result = page.results.firstOrNull { it.group.id == selected }
        selector.text = (result?.let { "${it.group.id+1} · ${status(it)}" }
            ?: context.getString(R.string.dev_boundary_whole_page)) + " ▾"
        detail.text = if (result == null) context.getString(R.string.dev_boundary_select_hint) else
            context.getString(R.string.dev_boundary_detail,result.group.id+1,
                if (result.candidates.isNotEmpty()) "${status(result)} · ${context.getString(reasonLabel(result.reason))}" else status(result),
                if (result.metrics.interiorArea > 0 || result.reason == BoundaryReason.INSUFFICIENT_TEXT_COVERAGE || result.reason == BoundaryReason.TEXT_OUTSIDE_BOUNDARY)
                    String.format("%.1f%%",result.metrics.textCoverage*100) else "—",
                if (result.metrics.interiorArea > 0) String.format("%.1f%%",result.metrics.edgeSupport*100) else "—",
                result.elapsedNanos/1_000_000,page.regions(result.group.id).size)
    }
    companion object {
        fun reasonLabel(reason: BoundaryReason): Int = when(reason) {
            BoundaryReason.ACCEPTED -> R.string.dev_boundary_reason_accepted
            BoundaryReason.INVALID_GEOMETRY -> R.string.dev_boundary_reason_geometry
            BoundaryReason.ROI_TOO_LARGE -> R.string.dev_boundary_reason_size
            BoundaryReason.PAGE_BUDGET_EXCEEDED -> R.string.dev_boundary_reason_budget
            BoundaryReason.NO_BACKGROUND -> R.string.dev_boundary_reason_background
            BoundaryReason.NO_SEED -> R.string.dev_boundary_reason_seed
            BoundaryReason.LEAKED_TO_ROI -> R.string.dev_boundary_reason_leak
            BoundaryReason.MULTIPLE_CANDIDATES -> R.string.dev_boundary_reason_multiple
            BoundaryReason.INSUFFICIENT_TEXT_COVERAGE -> R.string.dev_boundary_reason_coverage
            BoundaryReason.TEXT_OUTSIDE_BOUNDARY -> R.string.dev_boundary_reason_outside_ink
            BoundaryReason.UNSUPPORTED_BOUNDARY -> R.string.dev_boundary_reason_edge
            BoundaryReason.TEXTURE_OR_GRADIENT -> R.string.dev_boundary_reason_texture
        }
    }
}
