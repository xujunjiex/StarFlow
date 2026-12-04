package com.moe.starflow.manga.debug

import android.content.Context
import android.graphics.Typeface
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

/**
 * One control surface for screenshot overlays and the imported-page viewer. Owns UI selection only.
 *
 * 图层菜单里的 5 个标记可任意多选、叠加渲染；“擦除预览”是控制行上的独立按钮，
 * 开启时只显示擦除结果，不与其他标记叠加。
 */
internal class BubbleBoundaryDebugControls(
    context: Context,
    private val page: BoundaryPage,
    private val onSelection: (BoundaryDebugLayers, BoundaryDebugOptions) -> Unit,
    onClose: () -> Unit,
    initialLayers: BoundaryDebugLayers = BoundaryDebugLayers.DEFAULT,
) : LinearLayout(context) {
    private var markers = if (initialLayers.erasePreview) BoundaryDebugLayers.DEFAULT else initialLayers
    private var preview = initialLayers.erasePreview
    private var selected: Int? = null
    private var rejected = false
    private val layersButton = TextView(context)
    private val previewButton = TextView(context)
    private val selector = TextView(context)
    private val rejectedBox = CheckBox(context)
    private var groupPopup: ListPopupWindow? = null
    private var layerPopup: ListPopupWindow? = null
    private var layerAdapter: LayerAdapter? = null
    private val primaryColor = ContextCompat.getColor(context, R.color.text_primary)
    private val secondary = ContextCompat.getColor(context, R.color.text_secondary)
    private val accent = ContextCompat.getColor(context, R.color.accent)
    private val surface = run {
        val a = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground))
        try { a.getColor(0, 0xfffafafa.toInt()) } finally { a.recycle() }
    }
    private val markerLabels = listOf(
        R.string.dev_boundary_ocr_boxes,
        R.string.dev_boundary_merge_boxes,
        R.string.dev_boundary_interior,
        R.string.dev_boundary_protection,
        R.string.dev_boundary_text_mask
    )
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(2), dp(6), dp(2))
        background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(18).toFloat() }
        elevation = dp(6).toFloat()
        layersButton.apply {
            textSize = 12f; setTextColor(primaryColor); gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(6), 0); isClickable = true; isFocusable = true
            setOnClickListener { showLayerPicker() }
        }
        addView(layersButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(44)))
        previewButton.apply {
            text = context.getString(R.string.dev_boundary_erase_preview); textSize = 12f
            setTextColor(primaryColor); gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(6), 0); isClickable = true; isFocusable = true
            setOnClickListener {
                preview = !preview
                if (preview) layerPopup?.dismiss()
                changed()
            }
        }
        addView(previewButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(44)))
        selector.apply {
            setTextColor(primaryColor); textSize = 12f; gravity = Gravity.CENTER_VERTICAL
            setSingleLine(); ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), 0, dp(6), 0); setOnClickListener { showGroupPicker() }
        }
        addView(selector, LayoutParams(0, dp(44), 1f))
        rejectedBox.apply {
            text = context.getString(R.string.dev_boundary_show_rejected); textSize = 11f; setTextColor(secondary)
            setOnCheckedChangeListener { _, checked -> rejected = checked; changed() }
        }
        addView(rejectedBox, LayoutParams(LayoutParams.WRAP_CONTENT, dp(44)))
        addView(TextView(context).apply {
            text = "×"; contentDescription = context.getString(R.string.dev_boundary_close)
            setTextColor(secondary); textSize = 20f; gravity = Gravity.CENTER; setOnClickListener { onClose() }
        }, LayoutParams(dp(36), dp(44)))
        refresh()
        FontSync.applyToTree(this)
    }

    private fun showLayerPicker() {
        if (preview) return
        val popup = layerPopup ?: ListPopupWindow(context).also { layerPopup = it }
        val adapter = layerAdapter ?: LayerAdapter().also { layerAdapter = it }
        popup.anchorView = layersButton
        popup.isModal = true
        popup.width = dp(180)
        popup.height = dp(220)
        popup.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        popup.setBackgroundDrawable(GradientDrawable().apply {
            setColor(surface); cornerRadius = dp(12).toFloat()
        })
        popup.setAdapter(adapter)
        popup.setOnItemClickListener { _, _, position, _ ->
            if (position !in markerLabels.indices) return@setOnItemClickListener
            markers = when (position) {
                0 -> markers.copy(ocr = !markers.ocr)
                1 -> markers.copy(merge = !markers.merge)
                2 -> markers.copy(interior = !markers.interior)
                3 -> markers.copy(protection = !markers.protection)
                else -> markers.copy(textMask = !markers.textMask)
            }
            adapter.notifyDataSetChanged()
            changed()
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
        popup.width = minOf(dp(280), (width - paddingLeft - paddingRight).coerceAtLeast(dp(160)))
        popup.height = minOf(dp(264), names.size * dp(44))
        popup.setAdapter(object : ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, names) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    textSize = 13f; setTextColor(primaryColor); setSingleLine(); ellipsize = TextUtils.TruncateAt.END
                    height = dp(44); setPadding(dp(12), 0, dp(12), 0); gravity = Gravity.CENTER_VERTICAL
                    FontSync.applyToTree(this)
                }
        })
        popup.setOnItemClickListener { _, _, position, _ ->
            val next = page.results.getOrNull(position - 1)?.group?.id
            popup.dismiss()
            if (selected != next) { selected = next; changed() }
        }
        popup.show()
        popup.setSelection(page.results.indexOfFirst { it.group.id == selected } + 1)
    }

    override fun onDetachedFromWindow() {
        groupPopup?.dismiss()
        groupPopup = null
        layerPopup?.dismiss(); layerPopup = null
        layerAdapter = null
        super.onDetachedFromWindow()
    }

    private fun status(result: BoundaryResult): String = if (result.confidence == BoundaryConfidence.LOW && result.candidates.isNotEmpty())
        context.getString(R.string.dev_boundary_partial) else context.getString(reasonLabel(result.reason))

    private fun changed() {
        refresh()
        onSelection(
            if (preview) BoundaryDebugLayers(erasePreview = true) else markers,
            BoundaryDebugOptions(selected, rejected)
        )
    }

    private fun refresh() {
        // 控制条在 360dp 窄屏/英文下空间有限：按钮只留短标签，勾选数量放 contentDescription。
        layersButton.text = context.getString(R.string.dev_boundary_layers) + " ▾"
        layersButton.contentDescription = context.getString(R.string.dev_boundary_layers_count, markers.markerCount)
        layersButton.isEnabled = !preview
        layersButton.alpha = if (preview) 0.45f else 1f
        previewButton.isSelected = preview
        previewButton.setTextColor(if (preview) accent else primaryColor)
        previewButton.setTypeface(null, if (preview) Typeface.BOLD else Typeface.NORMAL)
        rejectedBox.isEnabled = !preview
        rejectedBox.alpha = if (preview) 0.45f else 1f
        val result = page.results.firstOrNull { it.group.id == selected }
        selector.text = (result?.let { "${it.group.id + 1} · ${status(it)}" }
            ?: context.getString(R.string.dev_boundary_whole_page)) + " ▾"
        contentDescription = context.getString(R.string.dev_boundary_summary, page.regions().size,
            page.results.count { it.confidence == BoundaryConfidence.LOW }, page.elapsedNanos / 1_000_000)
    }

    /** Rows are plain checkboxes; the ListView row owns the click so multi-select can stay open. */
    private inner class LayerAdapter : BaseAdapter() {
        override fun getCount() = markerLabels.size
        override fun getItem(position: Int): Any = markerLabels[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val box = (convertView as? CheckBox) ?: CheckBox(context).apply {
                isFocusable = false; isClickable = false
                textSize = 13f; minHeight = dp(44)
                setPadding(dp(12), 0, dp(12), 0)
                setTextColor(primaryColor)
            }
            box.text = context.getString(markerLabels[position])
            box.isChecked = markerFlag(position)
            FontSync.applyToTree(box)
            return box
        }
        private fun markerFlag(position: Int): Boolean = when (position) {
            0 -> markers.ocr
            1 -> markers.merge
            2 -> markers.interior
            3 -> markers.protection
            else -> markers.textMask
        }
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
