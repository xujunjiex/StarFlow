package com.moe.starflow.novel.reader

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.moe.starflow.R
import com.moe.starflow.manga.config.OcrEngineGroup
import com.moe.starflow.mangaimport.translate.ReaderTranslationInfo
import com.moe.starflow.novel.translate.NovelBatchWarning
import com.moe.starflow.novel.translate.NovelQuota
import com.moe.starflow.novel.translate.NovelTranslateMode
import com.moe.starflow.translate.CustomLocale
import com.moe.starflow.translate.LanguageSelectionDialog
import com.moe.starflow.translate.TranslateTools
import com.moe.starflow.llamacpp.LlamaCppLanguages
import com.moe.starflow.llamacpp.LlamaCppModelStore
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.OcrEngineManager
import com.moe.starflow.utils.ReaderDialogs
import com.moe.starflow.utils.TranslationConcurrency

/**
 * 翻译 Tab 的无状态绑定器：模式 / 防抖 / 增量与批次滑块 / 并发 / 预警 /
 * 章节任务列表与筛选 / 模型与语言行。
 *
 * 不再持有 `translateMode`、`chapterJobs`、`currentFilterKey` 等宿主快照副本：
 * 筛选键读 `chapterAdapter.filterKey`，任务快照直接读适配器，模式读当前选中的 RadioButton。
 */
internal object NovelPanelTranslateSection {

    /** 「批次处理」折叠组的展开态（默认折叠；用户特意要求把四个批次参数收起来）。 */
    private const val KEY_BATCH_GROUP_EXPANDED = "novel_batch_group_expanded"

    private val modeRadios = listOf(
        NovelTranslateMode.MANUAL to R.id.translate_mode_manual,
        NovelTranslateMode.AUTO to R.id.translate_mode_auto,
        NovelTranslateMode.AHEAD to R.id.translate_mode_incremental,
    )

    fun bind(
        view: View,
        state: NovelPanelState,
        prefs: SharedPreferences,
        adapter: NovelChapterStateAdapter,
        isDark: () -> Boolean,
        isSyncing: () -> Boolean,
        cb: NovelPanelCallbacks,
        languagesList: (Int, OcrEngineGroup?) -> List<CustomLocale>,
        onRefreshDerivedUi: () -> Unit,
    ) {
        val translateMode = cb.currentTranslateMode()
        bindTranslateMode(view, translateMode, isSyncing, cb)

        val sbDebounce = view.findViewById<SeekBar>(R.id.sb_debounce)
        val tvDebounce = view.findViewById<TextView>(R.id.tv_debounce_value)
        // ⚠️ 设了 android:min 的 SeekBar，progress 是**绝对值**（不是相对 0 的偏移）
        sbDebounce.progress = state.debounceMs
            .coerceIn(NovelPanelStyle.DEBOUNCE_MIN, NovelPanelStyle.DEBOUNCE_MAX)
        tvDebounce.text = "${state.debounceMs} ms"
        sbDebounce.setOnSeekBarChangeListener(NovelPanelViewBinding.slider {
            tvDebounce.text = "${sbDebounce.progress} ms"
            cb.onDebounceMs(sbDebounce.progress)
        })

        val sbAhead = view.findViewById<SeekBar>(R.id.sb_ahead)
        val tvAhead = view.findViewById<TextView>(R.id.tv_ahead_value)
        sbAhead.progress = state.aheadBatches.coerceIn(NovelQuota.MIN, NovelQuota.MAX)
        tvAhead.text = NovelPanelViewBinding.aheadLabel(view, state.aheadBatches, state.batchSize)
        sbAhead.setOnSeekBarChangeListener(NovelPanelViewBinding.slider {
            // ⚠️ 文案要**实时换算成段落数**（用户要求）：批数本身说明不了向后翻多少内容，
            // "3 批 × 每批 5 段 = 15 段"才是用户能对上号的数字。
            // 每批段数直接读兄弟滑块（它就排在下面几行，读 View 比记一份状态更不容易走错）
            tvAhead.text = NovelPanelViewBinding.aheadLabel(
                view,
                sbAhead.progress,
                view.findViewById<SeekBar>(R.id.sb_batch).progress,
            )
            cb.onAheadBatches(sbAhead.progress)
        })

        val sbBatch = view.findViewById<SeekBar>(R.id.sb_batch)
        val tvBatch = view.findViewById<TextView>(R.id.tv_batch_value)
        sbBatch.progress = state.batchSize
        tvBatch.text = "${state.batchSize}"
        sbBatch.setOnSeekBarChangeListener(NovelPanelViewBinding.slider {
            tvBatch.text = "${sbBatch.progress}"
            cb.onBatchSize(sbBatch.progress)
            // 每批段数变了 → 增量那行的「= 多少段」跟着变（走唯一的派生出口）
            onRefreshDerivedUi()
        })
        applyAheadRowVisibility(view, translateMode)

        // 单批预警阈值（滑块位置 = 档位下标；默认 2048 落在**中间那格**，两边都能拖）
        val sbWarn = view.findViewById<SeekBar>(R.id.sb_batch_warn)
        val tvWarn = view.findViewById<TextView>(R.id.tv_batch_warn_value)
        sbWarn.max = NovelBatchWarning.maxIndex()
        sbWarn.progress = state.batchWarnIndex.coerceIn(0, NovelBatchWarning.maxIndex())
        tvWarn.text = "${NovelBatchWarning.thresholdAt(sbWarn.progress)}"
        sbWarn.setOnSeekBarChangeListener(NovelPanelViewBinding.slider {
            tvWarn.text = "${NovelBatchWarning.thresholdAt(sbWarn.progress)}"
            cb.onBatchWarn(sbWarn.progress)
        })

        // 同时 API 请求数（文本翻译 1-10，默认 5）—— ⚠️ `android:min` 让 progress 是**绝对值**
        val sbConcurrency = view.findViewById<SeekBar>(R.id.sb_concurrency)
        val tvConcurrency = view.findViewById<TextView>(R.id.tv_concurrency_value)
        sbConcurrency.min = TranslationConcurrency.NOVEL_MIN
        sbConcurrency.max = TranslationConcurrency.NOVEL_MAX
        sbConcurrency.progress = state.concurrency
            .coerceIn(TranslationConcurrency.NOVEL_MIN, TranslationConcurrency.NOVEL_MAX)
        tvConcurrency.text = "${sbConcurrency.progress}"
        sbConcurrency.setOnSeekBarChangeListener(NovelPanelViewBinding.slider {
            tvConcurrency.text = "${sbConcurrency.progress}"
            cb.onConcurrency(sbConcurrency.progress)
        })

        bindBatchGroup(view, prefs)
        bindTranslateImages(view, state.translateImages, isSyncing, cb)
        refreshModelRow(view)
        view.findViewById<View>(R.id.btn_model_translate).setOnClickListener { cb.onOpenApiConfig() }

        bindLanguage(view, isDark, languagesList, cb)
        bindChapters(view, state, adapter, isDark, cb)
    }

    fun render(
        view: View,
        state: NovelPanelHostState,
        adapter: NovelChapterStateAdapter,
    ) {
        adapter.stats = state.chapterStats
        adapter.totals = state.chapterTotals
        adapter.chars = state.chapterChars
        adapter.failures = state.chapterFailures
        adapter.jobs = state.chapterJobs
        adapter.waiting = state.waitingBatches
        adapter.active = state.activeBatches
        adapter.currentChapter = state.chapterIndex

        val buttons = modeRadios.associate { (mode, id) -> mode to view.findViewById<RadioButton>(id) }
        buttons.forEach { (mode, rb) -> rb.isChecked = mode == state.translateMode }
        applyAheadRowVisibility(view, state.translateMode)

        NovelPanelViewBinding.applySlider(
            view, R.id.sb_debounce, R.id.tv_debounce_value,
            state.debounceMs, "${state.debounceMs} ms",
        )
        NovelPanelViewBinding.applySlider(
            view, R.id.sb_ahead, R.id.tv_ahead_value, state.aheadBatches,
            NovelPanelViewBinding.aheadLabel(view, state.aheadBatches, state.batchSize),
        )
        NovelPanelViewBinding.applySlider(
            view, R.id.sb_batch, R.id.tv_batch_value, state.batchSize, "${state.batchSize}",
        )
        // 单批预警阈值：滑块位置是**档位下标**，右侧显示 token 值
        val warnIndex = state.batchWarnIndex.coerceIn(0, NovelBatchWarning.maxIndex())
        NovelPanelViewBinding.applySlider(
            view, R.id.sb_batch_warn, R.id.tv_batch_warn_value, warnIndex,
            "${NovelBatchWarning.thresholdAt(warnIndex)}",
        )
        // 同时 API 请求数（用户设的值；本地引擎实际恒 1，提示文案里写明了）
        val concurrency = state.concurrency
            .coerceIn(TranslationConcurrency.NOVEL_MIN, TranslationConcurrency.NOVEL_MAX)
        NovelPanelViewBinding.applySlider(
            view, R.id.sb_concurrency, R.id.tv_concurrency_value, concurrency, "$concurrency",
        )
        view.findViewById<Switch>(R.id.sw_translate_images).isChecked = state.translateImages
    }

    /** 派生文案：批数 × 每批段数 = 向后翻多少段（改任一个滑块都要跟着变）。 */
    fun refreshAheadLabel(view: View) {
        val sbAhead = view.findViewById<SeekBar>(R.id.sb_ahead)
        val sbBatch = view.findViewById<SeekBar>(R.id.sb_batch)
        view.findViewById<TextView>(R.id.tv_ahead_value).text =
            NovelPanelViewBinding.aheadLabel(view, sbAhead.progress, sbBatch.progress)
    }

    fun refreshModelRow(view: View) {
        view.findViewById<TextView>(R.id.tv_translator_model_row).text =
            view.context.getString(
                R.string.reader_translate_translator_model,
                ReaderTranslationInfo.translatorModelLabel(view.context),
            )
    }

    private fun bindTranslateMode(
        view: View,
        initialMode: NovelTranslateMode,
        isSyncing: () -> Boolean,
        cb: NovelPanelCallbacks,
    ) {
        val buttons = modeRadios.associate { (mode, id) -> mode to view.findViewById<RadioButton>(id) }
        // 先写初值再挂监听器，避免初始化阶段把回调打回宿主
        buttons.forEach { (mode, rb) -> rb.isChecked = mode == initialMode }
        buttons.forEach { (mode, rb) ->
            rb.setOnCheckedChangeListener { _, checked ->
                if (checked) {
                    if (!isSyncing()) cb.onTranslateMode(mode)
                    applyAheadRowVisibility(view, mode)
                }
            }
        }
    }

    /** 向后翻译批数滑块只在「增量」模式显示（与漫画面板的 row_ahead_pages 同义）。 */
    private fun applyAheadRowVisibility(view: View, mode: NovelTranslateMode) {
        view.findViewById<View>(R.id.row_ahead_chapters).visibility =
            if (mode == NovelTranslateMode.AHEAD) View.VISIBLE else View.GONE
    }

    private fun bindBatchGroup(view: View, prefs: SharedPreferences) {
        val groupContent = view.findViewById<View>(R.id.batch_group_content)
        val groupArrow = view.findViewById<TextView>(R.id.tv_batch_group_arrow)
        fun applyBatchGroup(expanded: Boolean) {
            groupContent.visibility = if (expanded) View.VISIBLE else View.GONE
            groupArrow.text = if (expanded) "▾" else "▸"
            prefs.edit().putBoolean(KEY_BATCH_GROUP_EXPANDED, expanded).apply()
        }
        // 展开态记在 prefs 里（默认折叠）—— 用户特意要求"折叠起来"，别每次打开又弹开。
        applyBatchGroup(prefs.getBoolean(KEY_BATCH_GROUP_EXPANDED, false))
        view.findViewById<View>(R.id.btn_batch_group).setOnClickListener {
            applyBatchGroup(groupContent.visibility != View.VISIBLE)
        }
    }

    private fun bindTranslateImages(
        view: View,
        initial: Boolean,
        isSyncing: () -> Boolean,
        cb: NovelPanelCallbacks,
    ) {
        // 同时翻译图片（⚠️ 在**折叠组之外**、常显：用户点名要的开关，藏起来等于没做）
        val swImages = view.findViewById<Switch>(R.id.sw_translate_images)
        swImages.isChecked = initial
        swImages.setOnCheckedChangeListener { _, checked ->
            // ⚠️ 回推（renderHostState）时不能回调，否则会与"宿主刚写进 prefs 的值"打架
            if (!isSyncing()) cb.onTranslateImages(checked)
        }
    }

    // ===== 语言 =====

    fun refreshLangRow(view: View) {
        val prefs = CustomPreference.getInstance(view.context)
        view.findViewById<TextView>(R.id.tv_source_lang_value).text =
            CustomLocale.getInstance(prefs.getString("Source_Language", "auto")).getDisplayName()
        view.findViewById<TextView>(R.id.tv_target_lang_value).text =
            CustomLocale.getInstance(prefs.getString("Target_Language", "zh")).getDisplayName()
    }

    private fun bindLanguage(
        view: View,
        isDark: () -> Boolean,
        languagesList: (Int, OcrEngineGroup?) -> List<CustomLocale>,
        cb: NovelPanelCallbacks,
    ) {
        refreshLangRow(view)
        view.findViewById<View>(R.id.btn_source_lang).setOnClickListener {
            showLangDialog(view, 1, isDark(), languagesList, cb)
        }
        view.findViewById<View>(R.id.btn_target_lang).setOnClickListener {
            showLangDialog(view, 2, isDark(), languagesList, cb)
        }
        view.findViewById<View>(R.id.btn_swap_lang).setOnClickListener {
            val prefs = CustomPreference.getInstance(view.context)
            val s = prefs.getString("Source_Language", "auto")
            val t = prefs.getString("Target_Language", "zh")
            prefs.setString("Source_Language", t)
            prefs.setString("Target_Language", s)
            refreshLangRow(view)
            if (s != t) cb.onTranslationParamChanged()
        }
    }

    private fun showLangDialog(
        view: View,
        type: Int,
        dark: Boolean,
        languagesList: (Int, OcrEngineGroup?) -> List<CustomLocale>,
        cb: NovelPanelCallbacks,
    ) {
        val ctx = view.context
        val appPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
        val customPrefs = CustomPreference.getInstance(ctx)
        val ocrGroup = if (type == 1) OcrEngineManager.getOcrEngineGroup(appPrefs) else null
        val locales = languagesList(type, ocrGroup)
        if (locales.isEmpty()) return
        // ⚠️ 用 [LlamaCppModelStore.isHyMt2ActiveFromPrefs] 而不是自己比 prefs：它还要求
        // 「当前是**内置**预制模型」。少了那一半，用户**导入的任意 GGUF** 也会被套上官方
        // 38 种目标语言白名单 —— 明明能用却被置灰。（与 `ReaderMenuSheet` 同一口径。）
        val isHyMt2 = LlamaCppModelStore.isHyMt2ActiveFromPrefs(customPrefs)
        val disabledTargets = if (type == 2) TranslateTools.getDisabledTargetLangs(customPrefs) else emptySet()
        val enabled = when (type) {
            1 -> locales.map { ReaderTranslationInfo.isSourceSupported(it.getOriCode(), ocrGroup!!.sourceLangs) }
            2 -> locales.map {
                ReaderTranslationInfo.isTargetSupported(
                    it.getOriCode(), isHyMt2, LlamaCppLanguages.hyMt2SupportedCodes, disabledTargets,
                )
            }
            else -> null
        }
        LanguageSelectionDialog(
            ctx, type, locales,
            enabled = enabled,
            dark = dark,
            lightBg = R.drawable.bg_dialog_white,
            fixedLightText = !dark,
            onDisabledClick = when (type) {
                1 -> { loc ->
                    val supportedNames = OcrEngineGroup.entries
                        .filter { it.sourceLangs.contains(loc.getOriCode()) }
                        .joinToString(" / ") { ctx.getString(it.labelRes) }
                    val msg = if (supportedNames.isEmpty()) ctx.getString(R.string.reader_lang_ocr_unsupported_none)
                    else ctx.getString(R.string.reader_lang_ocr_unsupported, supportedNames)
                    showHintDialog(ctx, dark, msg)
                }
                2 -> { _ -> showHintDialog(ctx, dark, ctx.getString(R.string.reader_lang_translate_unsupported)) }
                else -> null
            },
            onLanguageSelected = { locale ->
                val key = if (type == 1) "Source_Language" else "Target_Language"
                val fallback = if (type == 1) "auto" else "zh"
                val previous = customPrefs.getString(key, fallback)
                val next = locale.getOriCode()
                if (previous != next) {
                    customPrefs.setString(key, next)
                    refreshLangRow(view)
                    cb.onTranslationParamChanged()
                } else {
                    refreshLangRow(view)
                }
            }
        ).show()
    }

    private fun showHintDialog(ctx: Context, dark: Boolean, msg: String) {
        // 共享实现：底与字同源（见 ReaderDialogs）
        ReaderDialogs.show(ctx, dark) {
            setMessage(msg)
            setPositiveButton(R.string.user_known, null)
        }
    }

    // ===== 章节目录 / 状态筛选 =====

    private fun bindChapters(
        view: View,
        state: NovelPanelState,
        adapter: NovelChapterStateAdapter,
        isDark: () -> Boolean,
        cb: NovelPanelCallbacks,
    ) {
        val rv = view.findViewById<RecyclerView>(R.id.rv_translate_chapters)
        rv.layoutManager = LinearLayoutManager(view.context)
        rv.adapter = adapter
        adapter.chapters = state.chapters
        adapter.stats = state.chapterStats
        adapter.jobs = state.chapterJobs
        adapter.waiting = state.waitingBatches
        adapter.active = state.activeBatches
        adapter.onNeedTotal = { cb.onNeedChapterTotal(it) }
        adapter.currentChapter = state.currentChapter
        setupTranslateFilter(view, adapter, isDark)
    }

    private fun setupTranslateFilter(
        view: View,
        adapter: NovelChapterStateAdapter,
        isDark: () -> Boolean,
    ) {
        val row = view.findViewById<ViewGroup>(R.id.translate_filter_row)
        row.removeAllViews()
        // 状态标签（与漫画面板的筛选项同一套 chip 样式）：按**状态**筛，不是只筛「没翻完」
        val options = listOf(
            0 to R.string.reader_translate_filter_all,
            1 to R.string.novel_translate_filter_done,
            2 to R.string.novel_translate_filter_running,
            3 to R.string.reader_translate_filter_failed,
        )
        val density = view.context.resources.displayMetrics.density
        val dp8 = (8 * density).toInt().coerceAtLeast(1)
        for ((key, label) in options) {
            val chip = TextView(view.context).apply {
                text = view.context.getString(label)
                textSize = 15f
                setPadding(dp8 * 2, dp8, dp8 * 2, dp8)
                tag = key
                setOnClickListener { applyFilter(view, adapter, key, isDark) }
            }
            NovelPanelViewBinding.setChipStyle(chip, key == adapter.filterKey, isDark())
            row.addView(chip)
        }
    }

    fun applyFilter(
        view: View,
        adapter: NovelChapterStateAdapter,
        key: Int,
        isDark: () -> Boolean,
    ) {
        adapter.filterKey = key
        refreshFilterChipStyle(view, adapter.filterKey, isDark())
    }

    fun refreshFilterChipStyle(view: View, selectedKey: Int, dark: Boolean) {
        val row = view.findViewById<ViewGroup>(R.id.translate_filter_row)
        for (i in 0 until row.childCount) {
            val tv = row.getChildAt(i) as? TextView ?: continue
            NovelPanelViewBinding.setChipStyle(tv, (tv.tag as? Int) == selectedKey, dark)
        }
    }

    /**
     * **清除本章译文**的二次确认（用户明确要求：不要点一下就直接清空）。
     *
     * ⚠️ 章卡片上那颗按钮在有任务时是「取消」，**不弹确认**（取消是可恢复的：已翻好的译文保留）；
     * 只有"清除本章译文"这条会丢数据，所以确认只留在这里。
     */
    fun confirmClearChapter(
        context: Context,
        dark: Boolean,
        chapterIndex: Int,
        cb: NovelPanelCallbacks,
    ) {
        // 共享实现：底与字同源（见 ReaderDialogs）
        ReaderDialogs.show(context, dark) {
            setTitle(R.string.novel_translate_clear_chapter)
            setMessage(R.string.novel_translate_clear_chapter_confirm)
            setNegativeButton(R.string.user_cancel, null)
            setPositiveButton(R.string.novel_translate_clear_ok) { _, _ -> cb.onChapterClear(chapterIndex) }
        }
    }
}
