package com.moe.starflow.novel.reader

import android.content.SharedPreferences
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.moe.starflow.R

/**
 * 翻页 / 样式 Tab 的无状态绑定器：阅读模式、翻页动画、背景、排版滑块与状态配色。
 *
 * 不持有任何宿主状态副本：每次渲染都从传入的 `NovelPanelState` / `NovelPanelHostState`
 * 或控件当前值（例如字号自动开关记在按钮的 `isSelected` 上）读取。
 */
internal object NovelPanelAppearanceSection {

    private val statusRows = listOf(
        Triple(NovelHighlight.SELECTION, R.id.btn_status_selection, R.id.swatch_status_selection),
        Triple(NovelHighlight.ACTIVE, R.id.btn_status_active, R.id.swatch_status_active),
        Triple(NovelHighlight.FAILED, R.id.btn_status_failed, R.id.swatch_status_failed),
        Triple(NovelHighlight.COMPLETED, R.id.btn_status_completed, R.id.swatch_status_completed),
    )
    private val statusTitles = listOf(
        R.string.novel_status_selection, R.string.novel_status_active,
        R.string.novel_status_failed, R.string.novel_status_completed,
    )
    private val modeIds = listOf(
        R.id.seg_mode_paged, R.id.seg_mode_vertical, R.id.seg_mode_scroll,
    )
    private val animationIds = listOf(
        R.id.seg_anim_none, R.id.seg_anim_default, R.id.seg_anim_advanced, R.id.seg_anim_simulation,
    )
    private val backgroundIds = listOf(
        R.id.seg_bg_default, R.id.seg_bg_light, R.id.seg_bg_dark,
        R.id.seg_bg_white, R.id.seg_bg_black, R.id.seg_bg_custom,
    )

    // ===== 翻页 Tab：阅读模式 / 动画 / 背景 =====

    fun bindPaging(
        view: View,
        readerMode: Int,
        animation: Int,
        background: Int,
        customBackground: Int,
        customText: Int,
        isDark: () -> Boolean,
        cb: NovelPanelCallbacks,
        onBackgroundPicked: (Int) -> Unit,
        onReaderModePicked: (Int) -> Unit,
    ) {
        bindPagingControls(
            view = view,
            readerMode = readerMode,
            animation = animation,
            background = background,
            customBackground = customBackground,
            customText = customText,
            isDark = isDark,
            cb = cb,
            onBackgroundPicked = onBackgroundPicked,
            onReaderModePicked = onReaderModePicked,
        )
    }

    fun renderPaging(
        view: View,
        state: NovelPanelHostState,
        isDark: () -> Boolean,
        cb: NovelPanelCallbacks,
        onBackgroundPicked: (Int) -> Unit,
        onReaderModePicked: (Int) -> Unit,
    ) {
        bindPagingControls(
            view = view,
            readerMode = state.readerMode,
            animation = state.animation,
            background = state.background,
            customBackground = state.customBackground,
            customText = state.customText,
            isDark = isDark,
            cb = cb,
            onBackgroundPicked = onBackgroundPicked,
            onReaderModePicked = onReaderModePicked,
        )
    }

    private fun bindPagingControls(
        view: View,
        readerMode: Int,
        animation: Int,
        background: Int,
        customBackground: Int,
        customText: Int,
        isDark: () -> Boolean,
        cb: NovelPanelCallbacks,
        onBackgroundPicked: (Int) -> Unit,
        onReaderModePicked: (Int) -> Unit,
    ) {
        val modeId = when (readerMode) {
            NovelPanelStyle.READER_VERTICAL -> R.id.seg_mode_vertical
            NovelPanelStyle.READER_SCROLL -> R.id.seg_mode_scroll
            else -> R.id.seg_mode_paged
        }
        NovelPanelViewBinding.applySeg(view, R.id.seg_mode, modeIds, modeId, isDark) { id ->
            onReaderModePicked(
                when (id) {
                    R.id.seg_mode_vertical -> NovelPanelStyle.READER_VERTICAL
                    R.id.seg_mode_scroll -> NovelPanelStyle.READER_SCROLL
                    else -> NovelPanelStyle.READER_PAGED
                },
            )
        }

        val animationId = when (animation) {
            NovelPanelStyle.ANIM_NONE -> R.id.seg_anim_none
            NovelPanelStyle.ANIM_COVER -> R.id.seg_anim_advanced
            NovelPanelStyle.ANIM_SIMULATION -> R.id.seg_anim_simulation
            else -> R.id.seg_anim_default
        }
        NovelPanelViewBinding.applySeg(view, R.id.seg_animation, animationIds, animationId, isDark) { id ->
            cb.onAnimation(
                when (id) {
                    R.id.seg_anim_none -> NovelPanelStyle.ANIM_NONE
                    R.id.seg_anim_advanced -> NovelPanelStyle.ANIM_COVER
                    R.id.seg_anim_simulation -> NovelPanelStyle.ANIM_SIMULATION
                    else -> NovelPanelStyle.ANIM_SLIDE
                },
            )
        }

        NovelPanelViewBinding.applySeg(
            view = view,
            containerId = R.id.seg_background,
            ids = backgroundIds,
            checkedId = backgroundSegment(background),
            isDark = isDark,
            // 打开配色编辑器不算选中：取消时必须保留原背景选中项。
            shouldSelect = { it != R.id.seg_bg_custom },
        ) { id ->
            if (id == R.id.seg_bg_custom) {
                NovelColorDialogs.customAppearance(
                    view.context, customBackground, customText, dark = isDark(),
                ) { bg, text -> cb.onCustomColors(bg, text) }
                return@applySeg
            }
            val newBg = when (id) {
                R.id.seg_bg_light -> 1
                R.id.seg_bg_dark -> 2
                R.id.seg_bg_white -> 3
                R.id.seg_bg_black -> 4
                else -> 0
            }
            onBackgroundPicked(newBg)
        }
    }

    // ===== 样式 Tab：折叠组 / 配色 / 字体 / 排版滑块 =====

    fun bindStyle(
        view: View,
        state: NovelPanelState,
        prefs: SharedPreferences,
        isDark: () -> Boolean,
        isSyncing: () -> Boolean,
        cb: NovelPanelCallbacks,
        dismiss: () -> Unit,
        refreshDerivedUi: () -> Unit,
    ) {
        bindFolds(view, prefs)
        view.findViewById<View>(R.id.btn_font_style).setOnClickListener {
            dismiss()
            cb.onOpenFontSettings()
        }
        view.findViewById<View>(R.id.btn_reset_status_colors).setOnClickListener { cb.onResetStatusColors() }
        renderAppearance(
            view = view,
            colors = state.statusColors,
            backgroundArgb = state.customBackground,
            text = state.customText,
            font = state.fontName,
            dark = isDark(),
            isDark = isDark,
            cb = cb,
        )

        val swKeep = view.findViewById<Switch>(R.id.sw_keep_paragraphs)
        swKeep.isChecked = state.keepParagraphsWhole
        swKeep.setOnCheckedChangeListener { _, checked ->
            if (!isSyncing()) cb.onKeepParagraphsWhole(checked)
        }

        val btnFontAuto = view.findViewById<TextView>(R.id.btn_font_size_auto)
        btnFontAuto.setOnClickListener {
            setFontSizeAutoButton(view, !btnFontAuto.isSelected, isDark())
            cb.onFontSizeAuto(btnFontAuto.isSelected)
        }

        view.findViewById<View>(R.id.btn_reset_typography).setOnClickListener {
            cb.onResetTypography()
            // ⚠️ 恢复默认是**宿主**在 prefs 上改的值，而面板持有的是打开面板那一刻的快照 ——
            // 不回读的话滑块还停在旧位置，用户看到的就是「点了恢复默认面板没反应」。
            reloadTypography(view, prefs, isDark, refreshDerivedUi)
        }

        bindTypography(
            view = view,
            fontSp = state.fontSizeSp,
            fontAuto = state.fontSizeAuto,
            lineStep = state.lineSpacingStep,
            paraDp = state.paragraphSpacingDp,
            padDp = state.paddingDp,
            topDp = state.topPaddingDp,
            bottomDp = state.bottomPaddingDp,
            isDark = isDark,
            refreshDerivedUi = refreshDerivedUi,
        )

        val sbFont = view.findViewById<SeekBar>(R.id.sb_font_size)
        val tvFontValue = view.findViewById<TextView>(R.id.tv_font_size_value)
        sbFont.setOnSeekBarChangeListener(
            NovelPanelViewBinding.sliderLabel({ tvFontValue.text = "$it sp" }) {
                if (btnFontAuto.isSelected) {
                    setFontSizeAutoButton(view, false, isDark())
                }
                cb.onFontSize(it.toFloat())
                // 走派生 UI 的统一出口（段距区间现在是**固定**的，这里不会再动任何滑块）
                refreshDerivedUi()
            },
        )

        val sbLine = view.findViewById<SeekBar>(R.id.sb_line_spacing)
        val tvLine = view.findViewById<TextView>(R.id.tv_line_spacing_value)
        sbLine.setOnSeekBarChangeListener(
            NovelPanelViewBinding.sliderLabel(
                onLabel = { tvLine.text = NovelPanelStyle.lineSpacingLabel(it) },
                onSettle = { v ->
                    cb.onLineSpacing(v)
                    // 同上：统一出口，段距不再随行距重算区间
                    refreshDerivedUi()
                },
            ),
        )

        val sbPara = view.findViewById<SeekBar>(R.id.sb_para_spacing)
        val tvPara = view.findViewById<TextView>(R.id.tv_para_spacing_value)
        sbPara.setOnSeekBarChangeListener(
            NovelPanelViewBinding.sliderLabel({ tvPara.text = "$it dp" }) { cb.onParagraphSpacing(it) },
        )

        val sbPad = view.findViewById<SeekBar>(R.id.sb_padding)
        val tvPad = view.findViewById<TextView>(R.id.tv_padding_value)
        sbPad.setOnSeekBarChangeListener(
            NovelPanelViewBinding.sliderLabel({ tvPad.text = "$it dp" }) { cb.onPadding(it) },
        )

        val sbTop = view.findViewById<SeekBar>(R.id.sb_top_padding)
        val tvTopValue = view.findViewById<TextView>(R.id.tv_top_padding_value)
        sbTop.setOnSeekBarChangeListener(
            NovelPanelViewBinding.sliderLabel({ tvTopValue.text = "$it dp" }) { cb.onTopPadding(it) },
        )

        val sbBottom = view.findViewById<SeekBar>(R.id.sb_bottom_padding)
        val tvBottomValue = view.findViewById<TextView>(R.id.tv_bottom_padding_value)
        sbBottom.setOnSeekBarChangeListener(
            NovelPanelViewBinding.sliderLabel({ tvBottomValue.text = "$it dp" }) { cb.onBottomPadding(it) },
        )

        refreshDerivedUi()
    }

    fun render(
        view: View,
        state: NovelPanelHostState,
        isDark: () -> Boolean,
        cb: NovelPanelCallbacks,
        onBackgroundPicked: (Int) -> Unit,
        onReaderModePicked: (Int) -> Unit,
    ) {
        renderPaging(view, state, isDark, cb, onBackgroundPicked, onReaderModePicked)
        applyModeDependence(view, state.readerMode)
        renderAppearance(
            view = view,
            colors = state.statusColors,
            backgroundArgb = state.customBackground,
            text = state.customText,
            font = state.fontName,
            dark = isDark(),
            isDark = isDark,
            cb = cb,
        )
        view.findViewById<Switch>(R.id.sw_keep_paragraphs).isChecked = state.keepParagraphsWhole
    }

    private fun renderAppearance(
        view: View,
        colors: NovelStatusColors,
        backgroundArgb: Int,
        text: Int,
        font: String,
        dark: Boolean,
        isDark: () -> Boolean,
        cb: NovelPanelCallbacks,
    ) {
        statusRows.forEach { (highlight, button, swatch) ->
            view.findViewById<NovelColorSwatch>(swatch).apply {
                color = colors.color(highlight)
                this.dark = dark
            }
            view.findViewById<View>(button).apply {
                contentDescription =
                    view.context.getString(statusTitles[highlight.ordinal]) + " " + NovelColorDialogs.hex(colors.color(highlight))
                setOnClickListener {
                    NovelColorDialogs.picker(
                        view.context, isDark(), statusTitles[highlight.ordinal],
                        colors.color(highlight), highlight.defaultColor,
                    ) { cb.onStatusColor(highlight, it) }
                }
            }
        }
        view.findViewById<TextView>(R.id.tv_font_style_value).text =
            font.ifEmpty { view.context.getString(R.string.novel_font_default) }
        view.findViewById<TextView>(R.id.tv_custom_bg_preview).apply {
            setTextColor(text)
            this.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(backgroundArgb)
                setStroke(
                    view.resources.displayMetrics.density.toInt().coerceAtLeast(1),
                    0xFF888888.toInt(),
                )
            }
        }
    }

    private fun bindFolds(view: View, prefs: SharedPreferences) {
        fun fold(button: Int, content: Int, arrow: Int, key: String) {
            val body = view.findViewById<View>(content)
            val indicator = view.findViewById<TextView>(arrow)
            fun render(expanded: Boolean) {
                body.visibility = if (expanded) View.VISIBLE else View.GONE
                indicator.text = if (expanded) "▾" else "▸"
            }
            render(prefs.getBoolean(key, false))
            view.findViewById<View>(button).setOnClickListener {
                val expanded = body.visibility != View.VISIBLE
                prefs.edit().putBoolean(key, expanded).apply()
                render(expanded)
            }
        }
        fold(R.id.btn_font_group, R.id.font_group_content, R.id.tv_font_group_arrow, "novel_font_group_expanded")
        fold(R.id.btn_status_color_group, R.id.status_color_group_content, R.id.tv_status_color_group_arrow, "novel_status_color_group_expanded")
    }

    /**
     * 把一组排版参数写进控件（滑块位置 + 数值文本），并刷新派生 UI。
     *
     * ⚠️ **只有一个出口**：`onCreateView` 的初始填充与「恢复默认」后的回读都走这里 ——
     * 两边各写一套的话，迟早出现「打开时显示对了、复位后漏刷一个」。
     * 程序化设 `progress` 不会触发回调（sliderLabel 只在 `fromUser` 时回调节点），所以不必额外加锁。
     */
    private fun bindTypography(
        view: View,
        fontSp: Float,
        fontAuto: Boolean,
        lineStep: Int,
        paraDp: Int,
        padDp: Int,
        topDp: Int,
        bottomDp: Int,
        isDark: () -> Boolean,
        refreshDerivedUi: () -> Unit,
    ) {
        val sbFont = view.findViewById<SeekBar>(R.id.sb_font_size)
        sbFont.progress = fontSp.toInt()
            .coerceIn(NovelPanelStyle.FONT_SIZE_MIN.toInt(), NovelPanelStyle.FONT_SIZE_MAX.toInt())
        view.findViewById<TextView>(R.id.tv_font_size_value).text = "${sbFont.progress} sp"
        setFontSizeAutoButton(view, fontAuto, isDark())

        val sbLine = view.findViewById<SeekBar>(R.id.sb_line_spacing)
        sbLine.progress = lineStep
        view.findViewById<TextView>(R.id.tv_line_spacing_value).text =
            NovelPanelStyle.lineSpacingLabel(lineStep)

        val sbPara = view.findViewById<SeekBar>(R.id.sb_para_spacing)
        sbPara.progress = paraDp
        view.findViewById<TextView>(R.id.tv_para_spacing_value).text = "$paraDp dp"

        val sbPad = view.findViewById<SeekBar>(R.id.sb_padding)
        sbPad.progress = padDp
        view.findViewById<TextView>(R.id.tv_padding_value).text = "$padDp dp"

        val sbTop = view.findViewById<SeekBar>(R.id.sb_top_padding)
        sbTop.progress = topDp
        view.findViewById<TextView>(R.id.tv_top_padding_value).text = "$topDp dp"

        val sbBottom = view.findViewById<SeekBar>(R.id.sb_bottom_padding)
        sbBottom.progress = bottomDp
        view.findViewById<TextView>(R.id.tv_bottom_padding_value).text = "$bottomDp dp"

        refreshDerivedUi()
    }

    /** 从 prefs 回读排版参数并刷新控件（见「恢复默认」按钮处的说明）。 */
    private fun reloadTypography(
        view: View,
        prefs: SharedPreferences,
        isDark: () -> Boolean,
        refreshDerivedUi: () -> Unit,
    ) {
        bindTypography(
            view = view,
            fontSp = NovelPanelStyle.fontSizeSp(prefs),
            fontAuto = NovelPanelStyle.fontSizeAuto(prefs),
            lineStep = NovelPanelStyle.lineSpacingStep(prefs),
            paraDp = NovelPanelStyle.paragraphSpacingDp(prefs),
            padDp = NovelPanelStyle.paddingDp(prefs),
            topDp = NovelPanelStyle.topPaddingDp(prefs),
            bottomDp = NovelPanelStyle.bottomPaddingDp(prefs),
            isDark = isDark,
            refreshDerivedUi = refreshDerivedUi,
        )
    }

    fun setFontSizeAutoButton(view: View, auto: Boolean, dark: Boolean) {
        val button = view.findViewById<TextView>(R.id.btn_font_size_auto)
        button.isSelected = auto
        refreshFontSizeAutoButton(view, dark)
    }

    fun refreshFontSizeAutoButton(view: View, dark: Boolean) {
        val button = view.findViewById<TextView>(R.id.btn_font_size_auto)
        val auto = button.isSelected
        val density = view.resources.displayMetrics.density
        button.setTextColor(
            if (auto) 0xFF55AEEA.toInt() else if (dark) 0xFF9A9A9F.toInt() else 0xFF888888.toInt(),
        )
        button.background = GradientDrawable().apply {
            cornerRadius = 8f * density
            setColor(if (auto) (if (dark) 0x332E86C9 else 0x1A2E86C9) else 0x00000000)
            setStroke((1f * density).toInt().coerceAtLeast(1), if (dark) 0x33FFFFFF else 0x22000000)
        }
    }

    // ===== 派生 UI（唯一出口由 Sheet 协调）=====

    fun applyModeDependence(view: View, readerMode: Int) {
        NovelPanelViewBinding.setSegEnabled(
            view.findViewById(R.id.seg_animation),
            readerMode != NovelPanelStyle.READER_SCROLL,
        )
    }

    /**
     * 重算外观侧派生 UI：阅读模式 → 翻页动画置灰；段距区间固定并刷新标签。
     */
    fun refreshReaderModeDependence(view: View) {
        applyModeDependence(view, selectedReaderMode(view))
        val sbPara = view.findViewById<SeekBar>(R.id.sb_para_spacing)
        sbPara.min = NovelPanelStyle.PARA_SPACING_ABS_MIN
        sbPara.max = NovelPanelStyle.PARA_SPACING_MAX
        view.findViewById<TextView>(R.id.tv_para_spacing_value).text = "${sbPara.progress} dp"
    }

    private fun selectedReaderMode(view: View): Int {
        val container = view.findViewById<ViewGroup>(R.id.seg_mode)
        for (i in 0 until container.childCount) {
            val cell = container.getChildAt(i)
            val sel = (cell as? ViewGroup)?.getChildAt(0) as? ImageView
            if (sel?.visibility != View.VISIBLE) continue
            return when (cell.id) {
                R.id.seg_mode_vertical -> NovelPanelStyle.READER_VERTICAL
                R.id.seg_mode_scroll -> NovelPanelStyle.READER_SCROLL
                else -> NovelPanelStyle.READER_PAGED
            }
        }
        return NovelPanelStyle.READER_PAGED
    }

    private fun backgroundSegment(mode: Int): Int = when (mode) {
        1 -> R.id.seg_bg_light
        2 -> R.id.seg_bg_dark
        3 -> R.id.seg_bg_white
        4 -> R.id.seg_bg_black
        NovelAppearance.CUSTOM_MODE -> R.id.seg_bg_custom
        else -> R.id.seg_bg_default
    }
}
