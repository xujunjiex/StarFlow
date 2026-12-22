package com.moe.starflow.novel.reader

import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import androidx.preference.PreferenceManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.moe.starflow.R
import com.moe.starflow.data.NovelChapterStat
import com.moe.starflow.manga.config.OcrEngineGroup
import com.moe.starflow.mangaimport.reader.sheetRecordsHeightPx
import com.moe.starflow.novel.model.NovelChapterMeta
import com.moe.starflow.novel.translate.NovelBatchWarning
import com.moe.starflow.novel.translate.NovelQuota
import com.moe.starflow.novel.translate.NovelTranslateMode
import com.moe.starflow.novel.translate.NovelWaitingBatch
import com.moe.starflow.translate.CustomLocale
import com.moe.starflow.translate.TranslateTools
import com.moe.starflow.translate.batch.ChapterJob
import com.moe.starflow.utils.TranslationConcurrency

/**
 * 小说阅读器底部工具栏的初始状态。
 *
 * 字段与 `ReaderMenuState` 一一对应（同名同义），只是把「页」换成「章」、
 * 把「颜色矫正」换成「排版」。
 */
class NovelPanelState(
    /** 阅读模式：0 左右翻页 / 1 上下翻页 / 2 连续滚动。 */
    val readerMode: Int = NovelPanelStyle.READER_PAGED,
    val animation: Int = NovelPanelStyle.ANIM_SLIDE,
    val bg: Int = 0,
    val fontSizeSp: Float = NovelPanelStyle.FONT_SIZE_DEFAULT,
    val fontSizeAuto: Boolean = true,
    val lineSpacingStep: Int = NovelPanelStyle.LINE_SPACING_DEFAULT,
    val paragraphSpacingDp: Int = NovelPanelStyle.PARA_SPACING_DEFAULT,
    val paddingDp: Int = NovelPanelStyle.SIDE_PADDING_DEFAULT,
    val topPaddingDp: Int = NovelPanelStyle.VERTICAL_PADDING_MIN,
    val bottomPaddingDp: Int = NovelPanelStyle.VERTICAL_PADDING_MIN,
    val autoTurn: Boolean = false,
    val intervalSec: Int = 5,
    val rotateLabel: String = "",
    val isDarkPanel: Boolean = false,
    val translateMode: NovelTranslateMode = NovelTranslateMode.MANUAL,
    val debounceMs: Int = NovelPanelStyle.DEBOUNCE_DEFAULT,
    val aheadBatches: Int = NovelQuota.DEFAULT,
    val batchSize: Int = NovelPanelStyle.BATCH_DEFAULT,
    val currentChapter: Int = 0,
    val chapters: List<NovelChapterMeta> = emptyList(),
    val chapterStats: Map<Int, NovelChapterStat> = emptyMap(),
    val keepParagraphsWhole: Boolean = false,
    /** 每章的后台章节任务（卡片按钮文案 + 进度徽章 + 筛选）。 */
    val chapterJobs: Map<Int, ChapterJob> = emptyMap(),
    /** 每章排队中的批（记录列表里标「等待」的行）。**纯内存态**。 */
    val waitingBatches: Map<Int, List<NovelWaitingBatch>> = emptyMap(),
    /** 正在提交/等待返回的批（高亮行；纯内存态）。 */
    val activeBatches: Map<Int, List<NovelWaitingBatch>> = emptyMap(),
    /** 「同时 API 请求数」用户设的值（1–10，默认 5；本地引擎实际恒 1）。 */
    val concurrency: Int = TranslationConcurrency.NOVEL_DEFAULT,
    /** 单批预警阈值的档位下标（见 `NovelBatchWarning.tiers`）。 */
    val batchWarnIndex: Int = NovelBatchWarning.defaultIndex,
    /** 同时翻译图片（epub 插图当"一个段落"一起翻；默认关）。 */
    val translateImages: Boolean = false,
    val statusColors: NovelStatusColors = NovelStatusColors(),
    val customBackground: Int = NovelAppearance.DEFAULT_BACKGROUND,
    val customText: Int = NovelAppearance.DEFAULT_TEXT,
    val fontName: String = "",
)

/** 小说阅读器底部工具栏回调。 */
class NovelPanelCallbacks(
    val onReaderMode: (Int) -> Unit,
    val onAnimation: (Int) -> Unit,
    val onBackground: (Int) -> Unit,
    val onFontSize: (Float) -> Unit = {},
    val onFontSizeAuto: (Boolean) -> Unit = {},
    val onLineSpacing: (Int) -> Unit,
    val onParagraphSpacing: (Int) -> Unit,
    val onPadding: (Int) -> Unit,
    val onResetTypography: () -> Unit = {},

    /** 保持段落完整（默认关：按间距填满页面）。 */
    val onKeepParagraphsWhole: (Boolean) -> Unit = {},
    val onTopPadding: (Int) -> Unit = {},
    val onBottomPadding: (Int) -> Unit = {},
    val onAutoTurn: (Boolean, Int) -> Unit,
    val onRotate: () -> Unit,
    val onSettings: () -> Unit,
    val onBookData: () -> Unit = {},
    val onOpenFontSettings: () -> Unit = {},
    val onStatusColor: (NovelHighlight, Int?) -> Unit = { _, _ -> },
    val onResetStatusColors: () -> Unit = {},
    val onCustomColors: (Int, Int) -> Unit = { _, _ -> },
    val onTranslateMode: (NovelTranslateMode) -> Unit = {},

    /**
     * 宿主**此刻**的真实模式。
     *
     * ⚠️ 不能用 `state.translateMode`：那是构造面板那一刻的快照，宿主可能已因参数变更、
     * 清除译文或离开阅读器把模式回退成手动 —— 不回读的话面板会停在旧选中项
     * （漫画那份同样处理，见 `cb.currentTranslateMode()`）。
     */
    val currentTranslateMode: () -> NovelTranslateMode = { NovelTranslateMode.MANUAL },

    /** 翻译相关参数（语言 / 批参数 / 并发 / 同时翻译图片）被用户改动：宿主决定是否中断并回退手动。 */
    val onTranslationParamChanged: () -> Unit = {},

    /** 某章有多少段（章行的分母）：宿主懒解析后回推。 */
    val onNeedChapterTotal: (Int) -> Unit = {},
    val onDebounceMs: (Int) -> Unit = {},
    val onAheadBatches: (Int) -> Unit = {},
    val onBatchSize: (Int) -> Unit = {},

    /**
     * 章卡片的**主按钮**：没任务 = 翻译本章；跑着 = 暂停；暂停了 = 继续。
     *
     * ⚠️ 面板只报"点了这一章"，**怎么处置由宿主按任务状态决定**（它才是任务的真值持有者）——
     * 面板手里那份 `chapterJobs` 只是打开那一刻的快照，照它分支会在状态刚变时点错。
     */
    val onChapterPrimary: (Int) -> Unit = {},

    /** 章卡片的**次按钮**：**有任务** = 取消该章任务（丢弃还没开始翻的批，已翻好的保留）。 */
    val onChapterSecondary: (Int) -> Unit = {},

    /** 章卡片的**次按钮**：**没任务** = 清除本章译文（面板里已二次确认）。 */
    val onChapterClear: (Int) -> Unit = {},

    /** 「同时 API 请求数」滑块（传用户设的值）。 */
    val onConcurrency: (Int) -> Unit = {},

    /** 「单批预警阈值」滑块（传的是**档位下标**，见 `NovelBatchWarning.tiers`）。 */
    val onBatchWarn: (Int) -> Unit = {},

    /** 「同时翻译图片」开关。 */
    val onTranslateImages: (Boolean) -> Unit = {},

    /** 下载：[NovelExportKind] 的序号（0 译文 / 1 原文 / 2 双语）。 */
    val onDownload: (Int) -> Unit = {},
    val onChapterJump: (Int) -> Unit = {},
    val onPanelOpened: () -> Unit = {},
    val onPanelClosed: () -> Unit = {},
    val onOpenApiConfig: () -> Unit = {},
)

/**
 * 小说阅读器底部工具栏（四 Tab）：翻页 / 翻译 / 样式 / 更多。
 *
 * ⚠️ **面板骨架与 `ReaderMenuSheet` 是同一套**：同一批 drawable（`ic_sel_circle` /
 * `ic_sel_active` / `ic_tab_sel` / `bg_bottom_sheet_*`）、同样的 52dp Tab 格、同样的
 * 分段控件实现与选中态、同样的行/滑块/RadioButton 配色逻辑。差异只在内容项。
 *
 * 面板配色随阅读背景深浅联动（[darkPanel]），**不随全局主题** —— 与漫画阅读器一致。
 *
 * 本类只保留 Fragment 生命周期、Tab 切换、主题重喷与 `renderHostState` 调度；
 * 各 Tab 的控件绑定拆到无状态的 Section 绑定器，面板内不再保留宿主状态副本。
 */
class NovelPanelSheet(
    private val state: NovelPanelState,
    private val cb: NovelPanelCallbacks,
) : BottomSheetDialogFragment() {

    companion object {
        const val TAG = "NovelPanelSheet"
    }

    /** 面板深浅（随阅读背景切换即时更新）。 */
    private var darkPanel = state.isDarkPanel

    /** 面板自己的 prefs（与 `NovelPanelStyle` 同一份，折叠态等纯 UI 偏好存这里）。 */
    private val prefs: SharedPreferences
        get() = requireContext().getSharedPreferences(NovelPanelStyle.PREFS_NAME, Context.MODE_PRIVATE)

    private var appPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    /** 四个 Tab 的 View（顺序 = 面板顺序），主题重喷时要靠它重放 [setTab]。 */
    private var tabViews: List<View> = emptyList()

    /** 当前选中的 Tab View —— [reapplyTabs] 判定选中态用（`show()` 里记）。 */
    private var currentTab: View? = null

    /** 正在由 [refreshDerivedUi] / [renderHostState] 程序化改控件（避免回调回环）。 */
    private var syncing = false

    private val chapterAdapter: NovelChapterStateAdapter by lazy {
        NovelChapterStateAdapter(
            onJump = { cb.onChapterJump(it) },
            onChapterPrimary = { cb.onChapterPrimary(it) },
            onChapterSecondary = { index -> onChapterSecondaryClicked(index) },
        )
    }

    private fun onChapterSecondaryClicked(index: Int) {
        // 有任务 → 取消（无确认，用户口径）；没任务 → 清除本章译文（**保留二次确认**）
        val job = chapterAdapter.jobs[index]
        if (job != null && job.isActive) cb.onChapterSecondary(index)
        else NovelPanelTranslateSection.confirmClearChapter(requireContext(), darkPanel, index, cb)
    }

    override fun onStart() {
        super.onStart()
        cb.onPanelOpened()
        reapplySheetContainerBg()
        refreshModelRows()
        refreshLangRowIfReady()
        view?.let {
            NovelPanelTranslateSection.applyFilter(it, chapterAdapter, chapterAdapter.filterKey) { darkPanel }
        }
        val sp = PreferenceManager.getDefaultSharedPreferences(requireContext())
        appPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                "Text_API", "Text_AI", "OpenAI_Selected_Provider" -> refreshModelRows()
                "Source_Language", "Target_Language" -> refreshLangRowIfReady()
            }
        }
        sp.registerOnSharedPreferenceChangeListener(appPrefsListener)
    }

    override fun onStop() {
        appPrefsListener?.let {
            PreferenceManager.getDefaultSharedPreferences(requireContext())
                .unregisterOnSharedPreferenceChangeListener(it)
        }
        appPrefsListener = null
        // 面板关闭 → 恢复队列：这就是「选了自动/增量也要等退出面板才开始翻」
        cb.onPanelClosed()
        super.onStop()
    }

    private fun refreshLangRowIfReady() {
        view?.let { NovelPanelTranslateSection.refreshLangRow(it) }
    }

    /** 外层 BottomSheet 容器背景随当前深浅。 */
    private fun reapplySheetContainerBg() {
        (dialog as? BottomSheetDialog)
            ?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundResource(if (darkPanel) R.drawable.bg_bottom_sheet_dark else R.drawable.bg_bottom_sheet_light)
    }

    private fun refreshModelRows() {
        view?.let { NovelPanelTranslateSection.refreshModelRow(it) }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val view = inflater.inflate(R.layout.sheet_novel_menu, container, false)
        val root = view.findViewById<View>(R.id.sheet_root)
        applyPanelTheme(view, root)

        val panels = listOf(
            view.findViewById<View>(R.id.tab_paging) to view.findViewById<View>(R.id.panel_paging),
            view.findViewById<View>(R.id.tab_translate) to view.findViewById<View>(R.id.panel_translate),
            view.findViewById<View>(R.id.tab_style) to view.findViewById<View>(R.id.panel_style),
            view.findViewById<View>(R.id.tab_more) to view.findViewById<View>(R.id.panel_more),
        )
        // 章节列表高度 = 半屏（与漫画面板同一口径）：XML 里那个 200dp 太小，展开后继续上滑
        // 也没内容可滚 —— 详见 `sheetRecordsHeightPx`。
        view.findViewById<View>(R.id.rv_translate_chapters).layoutParams?.let {
            it.height = sheetRecordsHeightPx(resources)
        }
        fun show(selected: View, panel: View) {
            // 记下选中项：主题重喷时 [reapplyTabs] 要靠它把选中态原样重放
            currentTab = selected
            panels.forEach { (tv, p) ->
                setTab(tv, tv === selected)
                p.visibility = if (p === panel) View.VISIBLE else View.GONE
            }
        }
        tabViews = panels.map { it.first }
        panels.forEach { (tv, p) -> tv.setOnClickListener { show(tv, p) } }
        show(panels[0].first, panels[0].second)

        // ---- 翻页 / 样式 Tab ----
        val onReaderModePicked: (Int) -> Unit = { mode ->
            // 切到「连续滚动」要立刻置灰翻页动画、切回来立刻解除 —— 见 refreshDerivedUi
            refreshDerivedUi(view)
            cb.onReaderMode(mode)
        }
        NovelPanelAppearanceSection.bindPaging(
            view = view,
            readerMode = state.readerMode,
            animation = state.animation,
            background = state.bg,
            customBackground = state.customBackground,
            customText = state.customText,
            isDark = { darkPanel },
            cb = cb,
            onBackgroundPicked = { newBg -> applyBackgroundPick(view, root, newBg) },
            onReaderModePicked = onReaderModePicked,
        )
        NovelPanelAppearanceSection.bindStyle(
            view = view,
            state = state,
            prefs = prefs,
            isDark = { darkPanel },
            isSyncing = { syncing },
            cb = cb,
            dismiss = { dismiss() },
            refreshDerivedUi = { refreshDerivedUi(view) },
        )

        // ---- 翻译 Tab ----
        NovelPanelTranslateSection.bind(
            view = view,
            state = state,
            prefs = prefs,
            adapter = chapterAdapter,
            isDark = { darkPanel },
            isSyncing = { syncing },
            cb = cb,
            languagesList = { type, group -> languagesList(type, group) },
            onRefreshDerivedUi = { refreshDerivedUi(view) },
        )

        // ---- 更多 Tab ----
        NovelPanelMoreSection.bind(
            view = view,
            state = state,
            isDark = { darkPanel },
            cb = cb,
            dismiss = { dismiss() },
            isSyncing = { syncing },
        )

        // 连续滚动下没有「翻页动画」这个概念（滚动即翻页）：置灰
        NovelPanelAppearanceSection.applyModeDependence(view, state.readerMode)

        return view
    }

    /** 背景选中后立刻重喷面板主题，再由宿主回推完整状态。 */
    private fun applyBackgroundPick(view: View, root: View, newBg: Int) {
        // 点背景即切，面板深浅立刻跟随
        darkPanel = NovelPanelStyle.isDarkBackground(newBg, prefs)
        applyPanelTheme(view, root)
        cb.onBackground(newBg)
    }

    /**
     * **重算全部派生 UI**（唯一出口）。
     *
     * 只读「当前选中的阅读模式」与两个滑块，所以任何控件改完调它一次就能收敛 ——
     * 不需要（也不允许）在别处再补一句。
     */
    private fun refreshDerivedUi(view: View) {
        syncing = true
        try {
            // ① 阅读模式 → 连续滚动下没有「翻页动画」这个概念：立刻置灰；切回翻页立刻解除
            NovelPanelAppearanceSection.refreshReaderModeDependence(view)
            // ② 段距的区间是**固定**的，不跟字号/行距走；③ 增量行：批数 × 每批段数 = 向后翻多少段
            NovelPanelTranslateSection.refreshAheadLabel(view)
        } finally {
            syncing = false
        }
    }

    // ===== 主题（与 ReaderMenuSheet.applyPanelTheme 同一套取值） =====

    /**
     * 面板主题的**标题色**控件（浅色 `#333333` / 深色 `#E2E2E4`）。
     *
     * ⚠️ **一个控件只能出现在本数组与 [panelSubIds] 之一**：两段 `setTextColor` 后写的赢 ——
     * 同一个 id 两处都登记，它会静默变成次要色（淡色）。守卫：`PanelThemeGuardTest`。
     */
    // PANEL_THEME_LABEL_IDS_BEGIN
    private val panelLabelIds = intArrayOf(
        R.id.tv_mode_label, R.id.tv_animation_label, R.id.tv_background_label,
        R.id.tv_translate_mode_label,
        R.id.tv_rotate_label, R.id.tv_auto_turn_label, R.id.tv_settings_label, R.id.tv_logs_label, R.id.tv_book_data_label, R.id.tv_download_label,
        R.id.tv_translator_model_row,
        R.id.tv_source_lang_value, R.id.tv_target_lang_value,
        R.id.tv_debounce_label, R.id.tv_ahead_label, R.id.tv_batch_label,
        R.id.tv_batch_group_title,
        R.id.tv_batch_warn_label, R.id.tv_concurrency_label,
        R.id.tv_font_size_label,
        R.id.tv_font_group_title, R.id.tv_font_style_label, R.id.tv_status_color_group_title,
        R.id.tv_status_selection_label, R.id.tv_status_active_label,
        R.id.tv_status_failed_label, R.id.tv_status_completed_label,
        R.id.tv_line_spacing_label, R.id.tv_para_spacing_label,
        R.id.tv_padding_label, R.id.tv_keep_paragraphs_label,
        R.id.tv_top_padding_label, R.id.tv_bottom_padding_label,
        R.id.tv_translate_images_label,
    )
    // PANEL_THEME_LABEL_IDS_END

    /** 面板主题的**次要色**控件（值 / 说明行）。⚠️ 不许与 [panelLabelIds] 重复。 */
    // PANEL_THEME_SUB_IDS_BEGIN
    private val panelSubIds = intArrayOf(
        R.id.tv_rotate_value, R.id.tv_interval_value,
        R.id.tv_source_caption, R.id.tv_target_caption,
        R.id.tv_debounce_value, R.id.tv_ahead_value, R.id.tv_batch_value,
        // 说明行（11sp）与「值」同组：都是"依附于某项的次要文字"，深浅一起翻
        R.id.tv_debounce_hint, R.id.tv_ahead_hint, R.id.tv_batch_hint,
        R.id.tv_batch_warn_value, R.id.tv_batch_warn_hint,
        R.id.tv_concurrency_value, R.id.tv_concurrency_hint,
        R.id.tv_font_size_value,
        R.id.tv_font_size_hint, R.id.btn_font_size_auto,
        R.id.tv_font_group_arrow, R.id.tv_font_style_value,
        R.id.tv_status_color_group_arrow, R.id.tv_status_color_hint,
        R.id.tv_line_spacing_value, R.id.tv_para_spacing_value,
        R.id.tv_padding_value, R.id.tv_keep_paragraphs_hint,
        R.id.tv_top_padding_value, R.id.tv_bottom_padding_value,
        R.id.tv_style_hint,
        R.id.tv_batch_group_arrow,
        R.id.tv_translate_images_hint,
    )
    // PANEL_THEME_SUB_IDS_END

    private fun applyPanelTheme(view: View, root: View) {
        val dark = darkPanel
        root.setBackgroundColor(if (dark) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt())
        val labelColor = if (dark) 0xFFE2E2E4.toInt() else 0xFF333333.toInt()
        val subColor = if (dark) 0xFF9A9A9F.toInt() else 0xFF888888.toInt()
        panelLabelIds.forEach { view.findViewById<TextView>(it).setTextColor(labelColor) }
        panelSubIds.forEach { view.findViewById<TextView>(it).setTextColor(subColor) }
        NovelPanelAppearanceSection.refreshFontSizeAutoButton(view, dark)
        NovelPanelViewBinding.reapplySegments(view, dark)
        // ⚠️ Tab 图标与筛选 chip 原来**只在创建/点击时**着色，主题重喷漏了它们 ——
        // 表现就是「切了阅读背景，有几处颜色不跟着变，关掉面板再打开才正常」。
        // 这两句是那个 bug 的修复点，新增控件组时也要在这里补一句（NovelPanelThemeTest 会拦）
        reapplyTabs()
        NovelPanelTranslateSection.refreshFilterChipStyle(view, chapterAdapter.filterKey, dark)
        chapterAdapter.dark = dark
        // Switch 配色（避免与面板背景重叠/看不清）
        val swTrack = if (dark) 0xFF3A4046.toInt() else 0xFFCFD8DC.toInt()
        listOf(R.id.sw_auto_turn, R.id.sw_keep_paragraphs, R.id.sw_translate_images).forEach { id ->
            view.findViewById<Switch>(id).let {
                it.thumbTintList = ColorStateList.valueOf(0xFF55AEEA.toInt())
                it.trackTintList = ColorStateList.valueOf(swTrack)
            }
        }
        val spinnerColor = if (dark) 0xFFB8BCC2.toInt() else 0xFF777777.toInt()
        listOf(R.id.iv_source_spinner, R.id.iv_target_spinner).forEach {
            view.findViewById<ImageView>(it).setColorFilter(spinnerColor)
        }
        applyTranslateModeTheme(view, dark)
        reapplySheetContainerBg()
        val langCellBg = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 10f * resources.displayMetrics.density
            setColor(if (dark) 0xFF2A2A2C.toInt() else 0xFFF2F4F7.toInt())
        }
        listOf(R.id.btn_source_lang, R.id.btn_target_lang).forEach {
            view.findViewById<View>(it).background = langCellBg
        }
    }

    /** 翻译模式三选项（RadioButton）：文字与按钮 tint 必须显式给，否则浅色下白字压白底。 */
    private fun applyTranslateModeTheme(view: View, dark: Boolean) {
        val text = if (dark) 0xFFE2E2E4.toInt() else 0xFF333333.toInt()
        val onColor = 0xFF55AEEA.toInt()
        val offColor = if (dark) 0xFFB8BCC2.toInt() else 0xFF777777.toInt()
        for (id in listOf(R.id.translate_mode_manual, R.id.translate_mode_auto, R.id.translate_mode_incremental)) {
            val rb = view.findViewById<RadioButton>(id) ?: continue
            rb.setTextColor(text)
            rb.buttonTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(onColor, offColor)
            )
        }
    }

    private fun setTab(tab: View, active: Boolean) {
        val sel = (tab as? ViewGroup)?.getChildAt(0) as? ImageView
        val icon = (tab as? ViewGroup)?.getChildAt(1) as? ImageView
        if (active) {
            sel?.visibility = View.VISIBLE
            sel?.setImageResource(if (darkPanel) R.drawable.ic_tab_sel_dark else R.drawable.ic_tab_sel)
        } else {
            sel?.visibility = View.GONE
        }
        // ⚠️ 用 imageTintList 而不是 setColorFilter：单色图标观感一致，但 tint 的颜色
        // 能读回来（`imageTintList?.defaultColor`），setColorFilter 读不回来 ——
        // NovelPanelThemeTest 就是靠这个断言「Tab 图标跟着深浅变了」。
        icon?.imageTintList = ColorStateList.valueOf(
            if (active) 0xFF55AEEA.toInt() else if (darkPanel) 0xFFB8BCC2.toInt() else 0xFF777777.toInt()
        )
    }

    /**
     * 主题变了就把**所有** Tab 重放一遍（含当前选中那个）。
     */
    private fun reapplyTabs() {
        val selected = currentTab ?: return
        tabViews.forEach { setTab(it, it === selected) }
    }

    /** 测试缝：语言下拉数据源（见 `ReaderMenuSheet` 同名属性）。 */
    @androidx.annotation.VisibleForTesting
    var languagesList: (Int, OcrEngineGroup?) -> List<CustomLocale> = { type, group ->
        // 小说正文翻译始终是文本翻译；图片模式只影响插图，不能用图片接口语言表限制正文。
        TranslateTools.getLanguagesList(requireContext(), type, group, forImage = false) ?: emptyList()
    }

    /**
     * **宿主状态的唯一渲染入口**：把 [NovelPanelHostState] 整份画到控件上。
     *
     * ⚠️ 面板是「打开那一刻的快照」，宿主不推就没有第二条路能刷新它 ——
     * 所以这里必须覆盖**所有**依赖宿主的状态。程序化改控件期间的 `syncing`
     * 保证不会把回调又打回宿主；各 Section 自己不持有宿主副本。
     */
    fun renderHostState(s: NovelPanelHostState) {
        val view = view ?: return
        val root = view.findViewById<View>(R.id.sheet_root) ?: view
        if (s.isDarkPanel != darkPanel) {
            darkPanel = s.isDarkPanel
            applyPanelTheme(view, root)
        }
        val onReaderModePicked: (Int) -> Unit = { mode ->
            refreshDerivedUi(view)
            cb.onReaderMode(mode)
        }
        syncing = true
        try {
            NovelPanelAppearanceSection.render(
                view = view,
                state = s,
                isDark = { darkPanel },
                cb = cb,
                onBackgroundPicked = { newBg -> applyBackgroundPick(view, root, newBg) },
                onReaderModePicked = onReaderModePicked,
            )
            NovelPanelTranslateSection.render(view, s, chapterAdapter)
            NovelPanelMoreSection.render(view, s)
        } finally {
            syncing = false
        }
    }
}
