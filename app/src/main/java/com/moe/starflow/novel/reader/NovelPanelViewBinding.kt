package com.moe.starflow.novel.reader

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import com.moe.starflow.R

/**
 * 面板各 Section 共用的无状态视图绑定工具（分段控件 / 滑块 / 筛选 chip）。
 *
 * 全部是纯函数：选中态直接体现在视图上，不再由 `NovelPanelSheet` 另存一份
 * `selection` / `segIds` / `segPicks` 之类的副本。
 */
internal object NovelPanelViewBinding {

    /** 背景 glyph 分段（不 tint 图标，只用选中容器高亮）——行为与漫画面板一致。 */
    private val bgSegIds = setOf(
        R.id.seg_bg_default, R.id.seg_bg_light, R.id.seg_bg_dark,
        R.id.seg_bg_white, R.id.seg_bg_black, R.id.seg_bg_custom,
    )

    /** 增量「向后批数」的文案：换算成段落数显示（批数 × 每批段数）。 */
    fun aheadLabel(view: View, batches: Int, batchSize: Int): String =
        view.context.getString(R.string.novel_translate_ahead_value, batches, batches * batchSize)

    /** 立即回调的滑块（只响应用户拖动，不响应程序化 setProgress）。 */
    fun slider(onRefresh: () -> Unit): SeekBar.OnSeekBarChangeListener =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onRefresh()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }

    /**
     * 滑块：数值标签实时跟手，但只在松手时才回调宿主（重排整章很重，见原注释）。
     */
    fun sliderLabel(onLabel: (Int) -> Unit, onSettle: (Int) -> Unit): SeekBar.OnSeekBarChangeListener =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onLabel(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekBar?.let { onSettle(it.progress) }
            }
        }

    /** 程序化设滑块（含数值文本）——同样不回环。 */
    fun applySlider(view: View, barId: Int, valueId: Int, progress: Int, label: String) {
        view.findViewById<SeekBar>(barId).progress = progress
        view.findViewById<TextView>(valueId).text = label
    }

    fun setSegEnabled(container: ViewGroup, enabled: Boolean) {
        for (i in 0 until container.childCount) {
            val cell = container.getChildAt(i)
            cell.isEnabled = enabled
            cell.alpha = if (enabled) 1f else 0.45f
        }
    }

    /**
     * 初始化一组分段控件。
     *
     * @param shouldSelect 点击后是否把选中态切到该格（默认 true；自定义配色是打开编辑弹窗，
     *   取消时必须保留原选中项，所以不切）
     */
    fun setupSeg(
        view: View,
        containerId: Int,
        segments: List<Pair<Int, Boolean>>,
        isDark: () -> Boolean,
        shouldSelect: (Int) -> Boolean = { true },
        onPick: (Int) -> Unit,
    ) {
        val container = view.findViewById<ViewGroup>(containerId)
        val initialDark = isDark()
        segments.forEach { (id, selected) ->
            val cell = container.findViewById<View>(id)
            setSegStyle(cell, id, selected, initialDark)
            cell.setOnClickListener {
                if (shouldSelect(id)) {
                    val nowDark = isDark()
                    segments.forEach { (oid, _) ->
                        setSegStyle(container.findViewById(oid), oid, oid == id, nowDark)
                    }
                }
                onPick(id)
            }
        }
    }

    /** 程序化重选某个分段（宿主改了状态后由 renderHostState 调；点回调不会被触发）。 */
    fun applySeg(
        view: View,
        containerId: Int,
        ids: List<Int>,
        checkedId: Int,
        isDark: () -> Boolean,
        shouldSelect: (Int) -> Boolean = { true },
        onPick: (Int) -> Unit,
    ) {
        setupSeg(view, containerId, ids.map { it to (it == checkedId) }, isDark, shouldSelect, onPick)
    }

    /** 主题变了就按视图里现有的 sel 可见性重放所有分段样式（含当前选中项）。 */
    fun reapplySegments(view: View, dark: Boolean) {
        for (containerId in listOf(R.id.seg_mode, R.id.seg_animation, R.id.seg_background)) {
            val container = view.findViewById<ViewGroup>(containerId)
            for (i in 0 until container.childCount) {
                val cell = container.getChildAt(i)
                val sel = (cell as? ViewGroup)?.getChildAt(0) as? ImageView
                setSegStyle(cell, cell.id, sel?.visibility == View.VISIBLE, dark)
            }
        }
    }

    fun setSegStyle(cell: View, id: Int, selected: Boolean, dark: Boolean) {
        val group = cell as? ViewGroup
        val sel = group?.getChildAt(0) as? ImageView
        val icon = (group?.getChildAt(1) as? ImageView) ?: findDescendantIcon(group, skip = sel)
        if (selected) {
            sel?.visibility = View.VISIBLE
            sel?.setImageResource(if (dark) R.drawable.ic_sel_active_dark else R.drawable.ic_sel_active)
        } else {
            sel?.visibility = View.GONE
        }
        // 背景 glyph 不 tint；模式/动画图标随选中/深浅着色
        if (icon != null && id !in bgSegIds) {
            icon.setColorFilter(
                if (selected) 0xFF55AEEA.toInt() else if (dark) 0xFFB8BCC2.toInt() else 0xFF777777.toInt()
            )
        }
    }

    private fun findDescendantIcon(v: View?, skip: View?): ImageView? {
        if (v == null || v === skip) return null
        if (v is ImageView) return v
        if (v !is ViewGroup) return null
        for (i in 0 until v.childCount) {
            findDescendantIcon(v.getChildAt(i), skip)?.let { return it }
        }
        return null
    }

    fun setChipStyle(tv: TextView, selected: Boolean, dark: Boolean) {
        val radius = 10f * tv.resources.displayMetrics.density
        // ⚠️ 底色走 backgroundTintList 而不是 GradientDrawable.setColor：
        // 观感完全一样（不透明底片 + SRC_IN 叠加），但 tint 的颜色能读回来
        // （`backgroundTintList?.defaultColor`），程序化 GradientDrawable 读不回来。
        tv.background = GradientDrawable().apply {
            cornerRadius = radius
            // 底片必须不透明，否则 tint 叠上去还是透明的
            setColor(0xFFFFFFFF.toInt())
        }
        tv.backgroundTintList = ColorStateList.valueOf(
            when {
                !selected -> 0
                dark -> 0xFF2E3A45.toInt()
                else -> 0xFFE4E4E6.toInt()
            }
        )
        tv.setTextColor(
            when {
                !selected -> if (dark) 0xFF9A9A9F.toInt() else 0xFF888888.toInt()
                dark -> 0xFFB8D9FF.toInt()
                else -> 0xFF1D6FB8.toInt()
            }
        )
    }
}
