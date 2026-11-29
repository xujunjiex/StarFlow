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
    private val layerSelector = TextView(context)
    private val selector = TextView(context)
    private var groupPopup: ListPopupWindow? = null
    private var layerPopup: ListPopupWindow? = null
    private val primaryColor = ContextCompat.getColor(context, R.color.text_primary)
    private val secondary = ContextCompat.getColor(context, R.color.text_secondary)
    private val surface = run {
        val a = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground))
        try { a.getColor(0, 0xfffafafa.toInt()) } finally { a.recycle() }
    }
    private val layers = listOf(BoundaryDebugLayer.ORIGINAL, BoundaryDebugLayer.GEOMETRY,
        BoundaryDebugLayer.INTERIOR, BoundaryDebugLayer.BOUNDARY, BoundaryDebugLayer.TEXT_MASK, BoundaryDebugLayer.ERASE_PREVIEW, BoundaryDebugLayer.ALL)
    private val labels = listOf(R.string.dev_boundary_original, R.string.dev_boundary_geometry,
        R.string.dev_boundary_interior, R.string.dev_boundary_protection, R.string.dev_boundary_text_mask, R.string.dev_boundary_erase_preview, R.string.dev_boundary_all)
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(2), dp(6), dp(2))
        background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(18).toFloat() }
        elevation = dp(6).toFloat()
        layerSelector.apply {
            textSize = 12f; setTextColor(primaryColor); gravity = Gravity.CENTER
            setPadding(dp(8),0,dp(8),0); setOnClickListener { showLayerPicker() }
        }
        addView(layerSelector, LayoutParams(LayoutParams.WRAP_CONTENT,dp(44)))
        selector.apply {
            setTextColor(primaryColor); textSize = 12f; gravity = Gravity.CENTER_VERTICAL
            setSingleLine(); ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6),0,dp(6),0); setOnClickListener { showGroupPicker() }
        }
        addView(selector,LayoutParams(0,dp(44),1f))
        addView(CheckBox(context).apply {
            text = context.getString(R.string.dev_boundary_show_rejected); textSize = 11f; setTextColor(secondary)
            setOnCheckedChangeListener { _, checked -> rejected = checked; changed() }
        },LayoutParams(LayoutParams.WRAP_CONTENT,dp(44)))
        addView(TextView(context).apply {
            text = "×"; contentDescription=context.getString(R.string.dev_boundary_close)
            setTextColor(secondary); textSize = 20f; gravity = Gravity.CENTER; setOnClickListener { onClose() }
        },LayoutParams(dp(36),dp(44)))
        refresh()
        FontSync.applyToTree(this)
    }
    private fun showLayerPicker() {
        val popup = layerPopup ?: ListPopupWindow(context).also { layerPopup=it }
        popup.anchorView=layerSelector; popup.isModal=true; popup.width=dp(180)
        popup.height=dp(264); popup.inputMethodMode=PopupWindow.INPUT_METHOD_NOT_NEEDED
        popup.setAdapter(ArrayAdapter(context,android.R.layout.simple_list_item_1,labels.map { context.getString(it) }))
        popup.setOnItemClickListener { _,_,position,_ ->
            popup.dismiss(); layer=layers[position]; changed()
        }
        popup.show()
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
        layerPopup?.dismiss(); layerPopup=null
        super.onDetachedFromWindow()
    }
    private fun status(result: BoundaryResult): String = if (result.confidence == BoundaryConfidence.LOW && result.candidates.isNotEmpty())
        context.getString(R.string.dev_boundary_partial) else context.getString(reasonLabel(result.reason))
    private fun changed() { refresh(); onSelection(layer,BoundaryDebugOptions(selected,rejected)) }
    private fun refresh() {
        layerSelector.text = context.getString(labels.getOrElse(layers.indexOf(layer)) { R.string.dev_boundary_interior }) + " ▾"
        val result = page.results.firstOrNull { it.group.id == selected }
        selector.text = (result?.let { "${it.group.id+1} · ${status(it)}" }
            ?: context.getString(R.string.dev_boundary_whole_page)) + " ▾"
        contentDescription = context.getString(R.string.dev_boundary_summary,page.regions().size,
            page.results.count { it.confidence == BoundaryConfidence.LOW },page.elapsedNanos/1_000_000)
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
