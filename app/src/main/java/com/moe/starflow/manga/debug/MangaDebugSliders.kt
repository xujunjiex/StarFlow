package com.moe.starflow.manga.debug
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*
import com.moe.starflow.manga.state.*
import com.moe.starflow.manga.render.*
import com.moe.starflow.manga.merge.*

import com.moe.starflow.manga.engine.*
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.moe.starflow.manga.types.MergeParams
import com.moe.starflow.manga.config.PPOcrDefault
import com.moe.starflow.manga.merge.TextRegionMerger
import com.moe.starflow.manga.render.erase.EraseEdgeConfig
import com.moe.starflow.manga.render.erase.EraserFactory
import com.moe.starflow.utils.CustomPreference
import kotlin.math.roundToInt

/**
 * 调试参数滑块面板构建器：读取/写入 prefs 中的调试参数，构建可交互的滑块 UI。
 * 依赖 prefs + context 通过参数注入，不持有任何服务引用。
 *
 * 两个面板（v5 / v6）共用下面这套控件构造器：
 * 「滑块行」的控件接线、尺寸、配色只在 [addSlider] 等私有函数里写一份，
 * 公开入口只保留**刻度 + prefs key**（每个参数一条 [SliderSpec]）。
 *
 * 回归守卫见 `MangaDebugSlidersTest`。
 */
@SuppressLint("SetTextI18n")
object MangaDebugSliders {

    // =======================================================================
    // 滑块刻度 —— 位置 ↔ 取值
    // =======================================================================

    /**
     * 线性刻度：滑块位置 `k ∈ [0, max]` ↔ 取值 `lo + k * step`。
     *
     * ⚠️ **不用「两个互逆函数」而用 (lo, step, max) 三元组，是因为散写的公式出过一串问题：**
     * - `min_height` 默认 30 落在位置 11，而位置 11 代表 31 —— 加载显示 30、一碰变 31
     * - `max_candidates` 默认 1000 → 1006；`rec_batch_num` 默认 6 → 5
     * - `box_thresh` 默认 0.3 → 0.2991（100 格跨 0.49，0.3 不落在格点上）
     * - `limit_side_len` 的 snap 写法**不是单射**：100 个位置里有两个代表同一个值（拖了没反应）
     *
     * 由三元组导出映射后，这两条性质是构造性保证的：
     * 1. **默认值精确往返** —— `toValue(toSeek(d)) == d`
     * 2. **单射** —— `step > 0` 保证每个位置代表不同的值
     *
     * 加参数时先算好 `(hi - lo) / step` 与 `(default - lo) / step` 是不是整数，
     * 然后把该参数登记进 [SCALE_REGISTRY] —— `MangaDebugSlidersTest` 会逐位置验证上面两条性质。
     */
    internal class LinearScale(val lo: Float, val step: Float, val max: Int) {
        init {
            require(step > 0f) { "step 必须为正，否则刻度不是单射" }
            require(max > 0) { "max 必须为正" }
        }

        fun toSeek(value: Float): Int = ((value - lo) / step).roundToInt().coerceIn(0, max)
        fun toValue(seek: Int): Float = lo + seek * step
        /** 整数取值的参数（min_height / max_candidates / rec_batch_num） */
        fun toIntValue(seek: Int): Int = toValue(seek).roundToInt()
    }

    // 两面板共用
    private val SCALE_UNCLIP = LinearScale(1.0f, 0.02f, 100)          // 1.0~3.0，默认 1.6 → 30
    private val SCALE_TEXT_SCORE = LinearScale(0.1f, 0.01f, 80)       // 0.10~0.90，默认 0.45 → 35
    private val SCALE_RATIO = LinearScale(0.3f, 0.005f, 100)          // 0.3~0.8，默认 0.6 → 60
    private val SCALE_LINE_GAP = LinearScale(0.30f, 0.05f, 24)        // 0.30~1.50，默认 0.65 → 7
    private val SCALE_ALIGN_TOL = LinearScale(0.30f, 0.05f, 30)       // 0.30~1.80，默认 0.75 → 9
    private val SCALE_LIMIT_SIDE = LinearScale(64f, 8f, 248)          // 64~2048，默认 1200 → 142
    // v5 专有
    private val SCALE_BOX_V5 = LinearScale(0.01f, 0.005f, 98)         // 0.01~0.50，默认 0.3 → 58
    // v6 专有
    private val SCALE_DET_THRESH_V6 = LinearScale(0.1f, 0.004f, 100)  // 0.1~0.5，默认 0.3 → 50
    private val SCALE_BOX_V6 = LinearScale(0f, 0.01f, 100)            // 0~1，默认 0.45 → 45
    private val SCALE_BATCH = LinearScale(1f, 1f, 11)                 // 1~12，默认 6 → 5
    private val SCALE_MIN_HEIGHT = LinearScale(10f, 1f, 190)          // 10~200，默认 30 → 20
    private val SCALE_MAX_CANDIDATES = LinearScale(50f, 1f, 1950)     // 50~2000，默认 500 → 450
    // 擦除上游/下游共 3 项
    private val SCALE_BUBBLE_THRESHOLD = LinearScale(0.10f, 0.05f, 15) // 0.10~0.85，默认 0.60 → 10
    private val SCALE_ERASE_EXPAND = LinearScale(-10f, 1f, 26)         // -10~+16，默认 0 → 10
    private val SCALE_ERASE_FEATHER = LinearScale(0f, 1f, 12)          // 0~12，默认 2 → 2

    /**
     * 刻度登记表 —— **测试缝**。
     *
     * 新增滑块参数时**必须**在此登记，否则 `MangaDebugSlidersTest` 覆盖不到它。
     * 登记表逐项验证两条性质（都是历史上真出过问题的）：
     * 1. **默认值精确落在格点上** —— 否则加载时滑块位置与显示值不符，用户一碰参数就跳
     * 2. **位置 → 取值是单射** —— 否则有两个位置代表同一个值（拖了没反应）
     *
     * ⚠️ UI 层面**无法**用 `SeekBar.setProgress(k, true)` 模拟用户拖动 —— 那个参数是 `animate`
     * 不是 `fromUser`，监听器拿到的是 `fromUser=false`，`save` 分支根本不执行。
     * 真实拖动只能走触摸事件（见 `MangaDebugSlidersTest.dragTo`）。
     */
    internal data class ScaleEntry(val name: String, val scale: LinearScale, val default: Float)

    internal val SCALE_REGISTRY: List<ScaleEntry> = listOf(
        ScaleEntry("ppocr_det_box_thresh", SCALE_BOX_V5, PPOcrDefault.DET_BOX_THRESH_V5),
        ScaleEntry("ppocr_det_unclip_ratio", SCALE_UNCLIP, PPOcrDefault.DET_UNCLIP_RATIO),
        ScaleEntry("ppocr_text_score_thresh", SCALE_TEXT_SCORE, PPOcrDefault.TEXT_SCORE_THRESH),
        ScaleEntry("ppocr_large_box_ratio", SCALE_RATIO, PPOcrDefault.LARGE_BOX_RATIO),
        ScaleEntry(MergeParams.KEY_LINE_GAP_FACTOR, SCALE_LINE_GAP, MergeParams.LINE_GAP_FACTOR_DEFAULT),
        ScaleEntry(MergeParams.KEY_ALIGN_TOLERANCE, SCALE_ALIGN_TOL, MergeParams.ALIGN_TOLERANCE_FACTOR_DEFAULT),
        ScaleEntry("ppocr_limit_side_len", SCALE_LIMIT_SIDE, PPOcrDefault.LIMIT_SIDE_LEN.toFloat()),
        ScaleEntry("ppocrv6_det_thresh", SCALE_DET_THRESH_V6, PPOcrDefault.V6_DET_THRESH),
        ScaleEntry("ppocrv6_det_box_thresh", SCALE_BOX_V6, PPOcrDefault.DET_BOX_THRESH_V6),
        ScaleEntry("ppocrv6_rec_batch_num", SCALE_BATCH, PPOcrDefault.V6_REC_BATCH_NUM.toFloat()),
        ScaleEntry("ppocrv6_min_height", SCALE_MIN_HEIGHT, PPOcrDefault.V6_MIN_HEIGHT.toFloat()),
        ScaleEntry("ppocrv6_max_candidates", SCALE_MAX_CANDIDATES, PPOcrDefault.V6_MAX_CANDIDATES.toFloat()),
        ScaleEntry(EraserFactory.KEY_BUBBLE_MASK_THRESHOLD, SCALE_BUBBLE_THRESHOLD, EraserFactory.DEFAULT_BUBBLE_MASK_THRESHOLD),
        ScaleEntry(EraserFactory.KEY_ERASE_EXPAND_PX, SCALE_ERASE_EXPAND, EraseEdgeConfig.DEFAULT_EXPAND_PX.toFloat()),
        ScaleEntry(EraserFactory.KEY_ERASE_FEATHER_PX, SCALE_ERASE_FEATHER, EraseEdgeConfig.DEFAULT_FEATHER_PX.toFloat())
    )

    // ── 共用配色（不透明实底）──
    private val COLOR_TEXT = Color.WHITE
    private val COLOR_PANEL_BG = 0xFF1E1E22.toInt()
    private val COLOR_RESET_BG = 0xFF3A3A42.toInt()
    /** limit_type 选中态（绿） */
    private val COLOR_ACCENT = Color.argb(255, 76, 175, 80)
    /** limit_type 未选中态（灰） */
    private val COLOR_DIM = Color.argb(150, 200, 200, 200)

    internal const val TAG_HELP_BUTTON = "param_help_btn"
    internal const val TAG_ADVANCED_TOGGLE = "advanced_params_toggle"
    internal const val TAG_ADVANCED_PANEL = "advanced_params_panel"

    @Volatile
    private var activeTooltip: PopupWindow? = null

    fun dismissActiveTooltip() {
        val current = activeTooltip
        activeTooltip = null
        runCatching { if (current?.isShowing == true) current.dismiss() }
    }

    internal fun activeTooltipForTest(): PopupWindow? = activeTooltip

    /** 滑块条高度 */
    private const val SEEK_BAR_HEIGHT_DP = 24

    // ── 单参数说明文案（每个参数各自对应独立「?」按钮）──
    private const val HELP_BUBBLE_THRESHOLD =
        "BubblePop 气泡模型判定气泡内部的概率阈值（0.10~0.85，默认 0.60，仅开启气泡掩膜模型时生效）。调高收缩选区、更保护黑框；调低扩大选区、覆盖更全。改完需点「重新分析」生效。"
    private const val HELP_ERASE_EXPAND =
        "PS 式擦除选区扩缩（-10~+16px，默认 0px）。正值向外扩大覆盖范围，负值向内收缩保护周边线条。在「擦除预览 / 文字 Mask」拖动实时生效；已翻译旧页需重新翻译。"
    private const val HELP_ERASE_FEATHER =
        "从擦除核边界向外做渐变羽化的像素宽度（0~12px，默认 2px）。0 为硬边，适当调大可柔化补丁接缝。拖动实时生效；已翻译旧页需重新翻译。"
    private const val HELP_BOX_THRESH =
        "文本框最低置信度阈值（v5 默认 0.30，v6 默认 0.45）。调低可减少漏字，调高可减少把背景线条误检成文字。改完需点「重新分析」生效。"
    private const val HELP_UNCLIP_RATIO =
        "DBNet 检测框向外扩张比例（1.0~3.0，默认 1.6）。调大避免切掉字边，调小减少相邻气泡或两行文字粘连。改完需点「重新分析」生效。"
    private const val HELP_TEXT_SCORE =
        "文字识别（REC）最低分数阈值（0.10~0.90，默认 0.45），用于过滤低分误识噪点。气泡边界调试跳过 REC，仅正常翻译和 OCR 调试图生效。"
    private const val HELP_MERGE_LINE_GAP =
        "相邻文字行/列允许合并的最大间距倍数（0.30~1.50×字号，默认 0.65，有无气泡模型均生效）。调大更容易把行距偏宽的同气泡文字合并成一段，调小可避免相邻两个气泡误粘。改完需点「重新分析」生效。"
    private const val HELP_MERGE_ALIGN_TOL =
        "同气泡内居中短行、椭圆弧边缩进等错位的容忍倍数（0.30~1.80×字号，默认 0.75，有无气泡模型均生效）。调大减少居中末行或弧边列被拆开，调小更严格分离错位双瓣气泡。改完需点「重新分析」生效。"
    private const val HELP_DET_THRESH_V6 =
        "DBNet 概率图像素二值化阈值（0.10~0.50，默认 0.30，仅 v6 开放）。调低更敏感但易连片，调高更干净但细小文字可能漏检。改完需点「重新分析」生效。"
    private const val HELP_LIMIT_SIDE_LEN =
        "送入检测模型前的图片缩放边长上限（64~2048，默认 1200）。调大更利于识别小字，但推理更慢且内存占用更高。改完需点「重新分析」生效。"
    private const val HELP_LIMIT_TYPE =
        "缩放参考边策略（默认 max）：max 限制最长边，防止长条漫爆内存；min 限制最短边，适合超小截图。改完需点「重新分析」生效。"
    private const val HELP_REC_BATCH_NUM =
        "ONNX 文字识别单批并行行数（1~12，默认 6，仅 v6 开放）。仅影响识别速度与内存峰值，不影响识别准确度或擦除效果。"
    private const val HELP_MIN_HEIGHT =
        "整张输入图片高度小于该像素时跳过检测直接整图识别（10~200，默认 30，单行游戏截图加速用）。整页漫画远高于此值，几乎不会触发。"
    private const val HELP_MAX_CANDIDATES =
        "单页保留的最大检测轮廓数量上限（50~2000，默认 500，仅 v6 开放）。漫画单页极少超过 500 个轮廓，保持默认即可。"
    private const val HELP_USE_DILATION =
        "对检测概率图做 2×2 形态学膨胀以连接断裂笔画（默认开启，仅 v6 开放）。关闭后检测框略微收紧。改完需点「重新分析」生效。"
    private const val HELP_LARGE_BOX =
        "开启后自动丢弃占整图宽/高/面积比例超过右侧阈值的超大检测框（默认关闭），用于过滤误框住整格画面的噪点。"
    private const val HELP_LARGE_BOX_RATIO =
        "配合 large_box 开关使用的大框丢弃比例阈值（30%~80%，默认 60%）。数值越小，越容易把大尺寸检测框过滤掉。"

    // =======================================================================
    // 公开入口
    // =======================================================================

    fun createPPOcrParamSlidersView(
        prefs: CustomPreference,
        context: Context,
        readerDark: Boolean? = null,
        onEraseEdgeChanged: (() -> Unit)? = null
    ): View {
        val dp = context.resources.displayMetrics.density

        // 默认值统一从 PPOcrDefault 取（单一来源）。改默认值时只动 PPOcrParams.kt，
        // 但**必须**同时确认新默认值落在刻度格点上（见 LinearScale 注释）。
        val DEF_BOX = PPOcrDefault.DET_BOX_THRESH_V5
        val DEF_UNCLIP = PPOcrDefault.DET_UNCLIP_RATIO
        val DEF_TEXT = PPOcrDefault.TEXT_SCORE_THRESH
        val DEF_LARGE_ENABLED = PPOcrDefault.LARGE_BOX_ENABLED
        val DEF_LARGE_RATIO = PPOcrDefault.LARGE_BOX_RATIO
        val DEF_LIMIT_SIDE_V5 = PPOcrDefault.LIMIT_SIDE_LEN
        val DEF_LIMIT_TYPE_V5 = PPOcrDefault.LIMIT_TYPE
        val DEF_LINE_GAP = MergeParams.LINE_GAP_FACTOR_DEFAULT
        val DEF_ALIGN_TOL = MergeParams.ALIGN_TOLERANCE_FACTOR_DEFAULT

        val box = SCALE_BOX_V5
        val unclip = SCALE_UNCLIP
        val textScore = SCALE_TEXT_SCORE
        val ratio = SCALE_RATIO
        val lineGap = SCALE_LINE_GAP
        val alignTol = SCALE_ALIGN_TOL
        val limitSide = SCALE_LIMIT_SIDE

        val refreshEngine: (Context) -> Unit = { PPOcrV5Engine.refreshParams(it) }
        val refreshMerge: (Context) -> Unit = { TextRegionMerger.refreshParams(it) }

        val outerPanel = panelContainer(context, dp)

        // ── 1. 擦除与气泡掩膜（核心高频，置顶显示）──
        val resetErase = addEraseSlidersSection(context, dp, prefs, outerPanel, readerDark, onEraseEdgeChanged)

        // ── 2. 检测与合并（v5/v6 共用核心 4 项）──
        outerPanel.addView(sectionTitle(context, dp, "── 检测与合并（重新分析生效）──"))
        val row1 = sliderRow(context, dp, topMarginDp = 0)
        val boxRef = addSlider(context, dp, row1, refreshEngine, readerDark, SliderSpec(
            name = "检测置信度",
            max = box.max,
            seekInit = box.toSeek(prefs.getFloat("ppocr_det_box_thresh", DEF_BOX)),
            defaultSeek = box.toSeek(DEF_BOX),
            formatValue = { k -> String.format("%.2f", box.toValue(k)) },
            save = { k -> prefs.setFloat("ppocr_det_box_thresh", box.toValue(k)) },
            helpText = HELP_BOX_THRESH
        ))
        val unclipRef = addSlider(context, dp, row1, refreshEngine, readerDark, SliderSpec(
            name = "扩展比例",
            max = unclip.max,
            seekInit = unclip.toSeek(prefs.getFloat("ppocr_det_unclip_ratio", DEF_UNCLIP)),
            defaultSeek = unclip.toSeek(DEF_UNCLIP),
            formatValue = { k -> String.format("%.1f", unclip.toValue(k)) },
            save = { k -> prefs.setFloat("ppocr_det_unclip_ratio", unclip.toValue(k)) },
            helpText = HELP_UNCLIP_RATIO
        ))
        val textRef = addSlider(context, dp, row1, refreshEngine, readerDark, SliderSpec(
            name = "识别置信度",
            max = textScore.max,
            seekInit = textScore.toSeek(prefs.getFloat("ppocr_text_score_thresh", DEF_TEXT)),
            defaultSeek = textScore.toSeek(DEF_TEXT),
            formatValue = { k -> String.format("%.2f", textScore.toValue(k)) },
            save = { k -> prefs.setFloat("ppocr_text_score_thresh", textScore.toValue(k)) },
            helpText = HELP_TEXT_SCORE
        ))
        outerPanel.addView(row1)

        val rowMerge = sliderRow(context, dp)
        val lineGapRef = addSlider(context, dp, rowMerge, refreshMerge, readerDark, SliderSpec(
            name = "合并行距",
            max = lineGap.max,
            seekInit = lineGap.toSeek(prefs.getFloat(MergeParams.KEY_LINE_GAP_FACTOR, DEF_LINE_GAP)),
            defaultSeek = lineGap.toSeek(DEF_LINE_GAP),
            formatValue = { k -> String.format("%.2f", lineGap.toValue(k)) },
            save = { k -> prefs.setFloat(MergeParams.KEY_LINE_GAP_FACTOR, lineGap.toValue(k)) },
            refresh = refreshMerge,
            helpText = HELP_MERGE_LINE_GAP
        ))
        val alignTolRef = addSlider(context, dp, rowMerge, refreshMerge, readerDark, SliderSpec(
            name = "对齐宽松度",
            max = alignTol.max,
            seekInit = alignTol.toSeek(prefs.getFloat(MergeParams.KEY_ALIGN_TOLERANCE, DEF_ALIGN_TOL)),
            defaultSeek = alignTol.toSeek(DEF_ALIGN_TOL),
            formatValue = { k -> String.format("%.2f", alignTol.toValue(k)) },
            save = { k -> prefs.setFloat(MergeParams.KEY_ALIGN_TOLERANCE, alignTol.toValue(k)) },
            refresh = refreshMerge,
            helpText = HELP_MERGE_ALIGN_TOL
        ))
        outerPanel.addView(rowMerge)

        // ── 3. 高级工程参数（默认折叠收起）──
        val advancedPanel = addAdvancedSection(context, dp, outerPanel)

        val rowLimitV5 = sliderRow(context, dp, topMarginDp = 2)
        val lslV5Ref = addSlider(context, dp, rowLimitV5, refreshEngine, readerDark, SliderSpec(
            name = "limit_side_len",
            max = limitSide.max,
            seekInit = limitSide.toSeek(prefs.getInt("ppocr_limit_side_len", DEF_LIMIT_SIDE_V5).toFloat()),
            defaultSeek = limitSide.toSeek(DEF_LIMIT_SIDE_V5.toFloat()),
            formatValue = { k -> "${limitSide.toIntValue(k)}" },
            save = { k -> prefs.setInt("ppocr_limit_side_len", limitSide.toIntValue(k)) },
            helpText = HELP_LIMIT_SIDE_LEN
        ))
        val ltV5 = addLimitTypeToggle(
            context, dp, rowLimitV5,
            current = prefs.getString("ppocr_limit_type", DEF_LIMIT_TYPE_V5),
            readerDark = readerDark,
            helpText = HELP_LIMIT_TYPE
        ) { picked ->
            prefs.setString("ppocr_limit_type", picked)
            PPOcrV5Engine.refreshParams(context)
        }
        advancedPanel.addView(rowLimitV5)

        val row2 = sliderRow(context, dp, gravity = Gravity.CENTER_VERTICAL)
        val largeBoxToggle = addSwitch(context, dp, row2, "large_box", labelPaddingEndDp = 2,
            checked = prefs.getBoolean("ppocr_large_box_enabled", DEF_LARGE_ENABLED),
            readerDark = readerDark,
            helpText = HELP_LARGE_BOX
        ) { isChecked ->
            prefs.setBoolean("ppocr_large_box_enabled", isChecked)
            PPOcrV5Engine.refreshParams(context)
        }
        val ratioRef = addInlineSlider(
            context, dp, row2,
            initialLabel = ratioText(prefs.getFloat("ppocr_large_box_ratio", DEF_LARGE_RATIO)),
            labelPaddingStartDp = 6, labelPaddingEndDp = 2,
            max = ratio.max,
            seekInit = ratio.toSeek(prefs.getFloat("ppocr_large_box_ratio", DEF_LARGE_RATIO)),
            defaultSeek = ratio.toSeek(DEF_LARGE_RATIO),
            defaultLabel = ratioText(DEF_LARGE_RATIO),
            labelFor = { k -> ratioText(ratio.toValue(k)) },
            save = { k -> prefs.setFloat("ppocr_large_box_ratio", ratio.toValue(k)) },
            refresh = refreshEngine,
            helpTitle = "ratio",
            helpText = HELP_LARGE_BOX_RATIO,
            readerDark = readerDark
        )
        advancedPanel.addView(row2)

        // ── 4. 恢复默认按钮 ──
        val row3 = sliderRow(context, dp, gravity = Gravity.CENTER)
        row3.addView(addResetButton(context, dp) {
            // 重置 SharedPreferences
            prefs.setFloat("ppocr_det_box_thresh", DEF_BOX)
            prefs.setFloat("ppocr_det_unclip_ratio", DEF_UNCLIP)
            prefs.setFloat("ppocr_text_score_thresh", DEF_TEXT)
            prefs.setBoolean("ppocr_large_box_enabled", DEF_LARGE_ENABLED)
            prefs.setFloat("ppocr_large_box_ratio", DEF_LARGE_RATIO)
            prefs.setInt("ppocr_limit_side_len", DEF_LIMIT_SIDE_V5)
            prefs.setString("ppocr_limit_type", DEF_LIMIT_TYPE_V5)
            PPOcrV5Engine.refreshParams(context)

            // 更新 UI（滑块位置在构造时就把默认值换算好了，这里无需再算）
            boxRef.resetToDefault()
            unclipRef.resetToDefault()
            textRef.resetToDefault()
            lslV5Ref.resetToDefault()
            largeBoxToggle.isChecked = DEF_LARGE_ENABLED
            ratioRef.resetToDefault()
            ltV5.highlight(DEF_LIMIT_TYPE_V5)

            // 重置合并参数（合并行距 + 对齐宽松度）
            TextRegionMerger.resetParams(context)
            lineGapRef.resetToDefault()
            alignTolRef.resetToDefault()
            resetErase()
        })
        outerPanel.addView(row3)

        readerDark?.let {
            outerPanel.setBackgroundColor(if(it) 0xff202024.toInt() else 0xfffafafa.toInt())
            com.moe.starflow.utils.ReaderDialogs.tintCustomView(outerPanel,it)
        }
        return outerPanel
    }

    /**
     * 创建 PP-OCRv6 参数滑块视图（v6 独立参数，ppocrv6_ 前缀 prefs）
     */
    fun createPPOcrV6ParamSlidersView(
        prefs: CustomPreference,
        context: Context,
        readerDark: Boolean? = null,
        onEraseEdgeChanged: (() -> Unit)? = null
    ): View {
        val dp = context.resources.displayMetrics.density

        com.moe.starflow.manga.config.PPOcrPrefs.ensureDefaultsMigrated(prefs)
        // 默认值统一从 PPOcrDefault 取（单一来源，与 PPOcrV6Engine.refreshParams 一致）
        val DEF_DET_THRESH = PPOcrDefault.V6_DET_THRESH
        val DEF_BOX = PPOcrDefault.DET_BOX_THRESH_V6
        val DEF_UNCLIP = PPOcrDefault.DET_UNCLIP_RATIO
        val DEF_TEXT = PPOcrDefault.TEXT_SCORE_THRESH
        val DEF_BATCH = PPOcrDefault.V6_REC_BATCH_NUM
        val DEF_LARGE_ENABLED = PPOcrDefault.LARGE_BOX_ENABLED
        val DEF_LARGE_RATIO = PPOcrDefault.LARGE_BOX_RATIO
        val DEF_LINE_GAP = MergeParams.LINE_GAP_FACTOR_DEFAULT
        val DEF_ALIGN_TOL = MergeParams.ALIGN_TOLERANCE_FACTOR_DEFAULT
        val DEF_LIMIT_SIDE = PPOcrDefault.LIMIT_SIDE_LEN
        val DEF_LIMIT_TYPE = PPOcrDefault.LIMIT_TYPE
        val DEF_USE_DILATION = PPOcrDefault.V6_USE_DILATION
        val DEF_MAX_CANDIDATES = PPOcrDefault.V6_MAX_CANDIDATES
        val DEF_MIN_HEIGHT = PPOcrDefault.V6_MIN_HEIGHT

        val detThresh = SCALE_DET_THRESH_V6
        val box = SCALE_BOX_V6
        val unclip = SCALE_UNCLIP
        val textScore = SCALE_TEXT_SCORE
        val batch = SCALE_BATCH
        val ratio = SCALE_RATIO
        val lineGap = SCALE_LINE_GAP
        val alignTol = SCALE_ALIGN_TOL
        val limitSide = SCALE_LIMIT_SIDE
        val minHeight = SCALE_MIN_HEIGHT
        val maxCand = SCALE_MAX_CANDIDATES

        val refreshEngine: (Context) -> Unit = { PPOcrV6Engine.refreshParams(it) }
        val refreshMerge: (Context) -> Unit = { TextRegionMerger.refreshParams(it) }

        val outerPanel = panelContainer(context, dp)

        // ── 1. 擦除与气泡掩膜（核心高频，置顶显示）──
        val resetErase = addEraseSlidersSection(context, dp, prefs, outerPanel, readerDark, onEraseEdgeChanged)

        // ── 2. 检测与合并（v5/v6 共用核心 4 项）──
        outerPanel.addView(sectionTitle(context, dp, "── 检测与合并（重新分析生效）──"))
        val rowCore = sliderRow(context, dp, topMarginDp = 0)
        val boxRef = addSlider(context, dp, rowCore, refreshEngine, readerDark, SliderSpec(
            name = "检测置信度",
            max = box.max,
            seekInit = box.toSeek(prefs.getFloat("ppocrv6_det_box_thresh", DEF_BOX)),
            defaultSeek = box.toSeek(DEF_BOX),
            formatValue = { k -> String.format("%.2f", box.toValue(k)) },
            save = { k -> prefs.setFloat("ppocrv6_det_box_thresh", box.toValue(k)) },
            helpText = HELP_BOX_THRESH
        ))
        val unclipRef = addSlider(context, dp, rowCore, refreshEngine, readerDark, SliderSpec(
            name = "扩展比例",
            max = unclip.max,
            seekInit = unclip.toSeek(prefs.getFloat("ppocrv6_det_unclip_ratio", DEF_UNCLIP)),
            defaultSeek = unclip.toSeek(DEF_UNCLIP),
            formatValue = { k -> String.format("%.1f", unclip.toValue(k)) },
            save = { k -> prefs.setFloat("ppocrv6_det_unclip_ratio", unclip.toValue(k)) },
            helpText = HELP_UNCLIP_RATIO
        ))
        val textRef = addSlider(context, dp, rowCore, refreshEngine, readerDark, SliderSpec(
            name = "识别置信度",
            max = textScore.max,
            seekInit = textScore.toSeek(prefs.getFloat("ppocrv6_text_score", DEF_TEXT)),
            defaultSeek = textScore.toSeek(DEF_TEXT),
            formatValue = { k -> String.format("%.2f", textScore.toValue(k)) },
            save = { k -> prefs.setFloat("ppocrv6_text_score", textScore.toValue(k)) },
            helpText = HELP_TEXT_SCORE
        ))
        outerPanel.addView(rowCore)

        val mergeRow = sliderRow(context, dp)
        val lineGapRef = addSlider(context, dp, mergeRow, refreshMerge, readerDark, SliderSpec(
            name = "合并行距",
            max = lineGap.max,
            seekInit = lineGap.toSeek(prefs.getFloat(MergeParams.KEY_LINE_GAP_FACTOR, DEF_LINE_GAP)),
            defaultSeek = lineGap.toSeek(DEF_LINE_GAP),
            formatValue = { k -> String.format("%.2f", lineGap.toValue(k)) },
            save = { k -> prefs.setFloat(MergeParams.KEY_LINE_GAP_FACTOR, lineGap.toValue(k)) },
            refresh = refreshMerge,
            helpText = HELP_MERGE_LINE_GAP
        ))
        val alignTolRef = addSlider(context, dp, mergeRow, refreshMerge, readerDark, SliderSpec(
            name = "对齐宽松度",
            max = alignTol.max,
            seekInit = alignTol.toSeek(prefs.getFloat(MergeParams.KEY_ALIGN_TOLERANCE, DEF_ALIGN_TOL)),
            defaultSeek = alignTol.toSeek(DEF_ALIGN_TOL),
            formatValue = { k -> String.format("%.2f", alignTol.toValue(k)) },
            save = { k -> prefs.setFloat(MergeParams.KEY_ALIGN_TOLERANCE, alignTol.toValue(k)) },
            refresh = refreshMerge,
            helpText = HELP_MERGE_ALIGN_TOL
        ))
        outerPanel.addView(mergeRow)

        // ── 3. 高级工程参数（默认折叠收起）──
        val advancedPanel = addAdvancedSection(context, dp, outerPanel)

        val rowAdvDet = sliderRow(context, dp, topMarginDp = 2)
        val threshRef = addSlider(context, dp, rowAdvDet, refreshEngine, readerDark, SliderSpec(
            name = "thresh",
            max = detThresh.max,
            seekInit = detThresh.toSeek(prefs.getFloat("ppocrv6_det_thresh", DEF_DET_THRESH)),
            defaultSeek = detThresh.toSeek(DEF_DET_THRESH),
            formatValue = { k -> String.format("%.2f", detThresh.toValue(k)) },
            save = { k -> prefs.setFloat("ppocrv6_det_thresh", detThresh.toValue(k)) },
            helpText = HELP_DET_THRESH_V6
        ))
        val batchRef = addSlider(context, dp, rowAdvDet, refreshEngine, readerDark, SliderSpec(
            name = "rec_batch_num",
            max = batch.max,
            seekInit = batch.toSeek(prefs.getInt("ppocrv6_rec_batch_num", DEF_BATCH).toFloat()),
            defaultSeek = batch.toSeek(DEF_BATCH.toFloat()),
            formatValue = { k -> "${batch.toIntValue(k)}" },
            save = { k -> prefs.setInt("ppocrv6_rec_batch_num", batch.toIntValue(k)) },
            helpText = HELP_REC_BATCH_NUM
        ))
        advancedPanel.addView(rowAdvDet)

        val rowLimit = sliderRow(context, dp)
        val lslRef = addSlider(context, dp, rowLimit, refreshEngine, readerDark, SliderSpec(
            name = "limit_side_len",
            max = limitSide.max,
            seekInit = limitSide.toSeek(prefs.getInt("ppocrv6_limit_side_len", DEF_LIMIT_SIDE).toFloat()),
            defaultSeek = limitSide.toSeek(DEF_LIMIT_SIDE.toFloat()),
            formatValue = { k -> "${limitSide.toIntValue(k)}" },
            save = { k -> prefs.setInt("ppocrv6_limit_side_len", limitSide.toIntValue(k)) },
            helpText = HELP_LIMIT_SIDE_LEN
        ))
        val lt = addLimitTypeToggle(
            context, dp, rowLimit,
            current = prefs.getString("ppocrv6_limit_type", DEF_LIMIT_TYPE),
            readerDark = readerDark,
            helpText = HELP_LIMIT_TYPE
        ) { picked ->
            prefs.setString("ppocrv6_limit_type", picked)
            PPOcrV6Engine.refreshParams(context)
        }
        advancedPanel.addView(rowLimit)

        val rowFilterCand = sliderRow(context, dp)
        val mhRef = addSlider(context, dp, rowFilterCand, refreshEngine, readerDark, SliderSpec(
            name = "min_height",
            max = minHeight.max,
            seekInit = minHeight.toSeek(prefs.getInt("ppocrv6_min_height", DEF_MIN_HEIGHT).toFloat()),
            defaultSeek = minHeight.toSeek(DEF_MIN_HEIGHT.toFloat()),
            formatValue = { k -> "${minHeight.toIntValue(k)}" },
            save = { k -> prefs.setInt("ppocrv6_min_height", minHeight.toIntValue(k)) },
            helpText = HELP_MIN_HEIGHT
        ))
        val mcRef = addSlider(context, dp, rowFilterCand, refreshEngine, readerDark, SliderSpec(
            name = "max_candidates",
            max = maxCand.max,
            seekInit = maxCand.toSeek(prefs.getInt("ppocrv6_max_candidates", DEF_MAX_CANDIDATES).toFloat()),
            defaultSeek = maxCand.toSeek(DEF_MAX_CANDIDATES.toFloat()),
            formatValue = { k -> "${maxCand.toIntValue(k)}" },
            save = { k -> prefs.setInt("ppocrv6_max_candidates", maxCand.toIntValue(k)) },
            helpText = HELP_MAX_CANDIDATES
        ))
        advancedPanel.addView(rowFilterCand)

        val rowDil = sliderRow(context, dp, gravity = Gravity.CENTER_VERTICAL)
        val dilationToggle = addSwitch(context, dp, rowDil, "use_dilation", labelPaddingEndDp = 2,
            checked = prefs.getBoolean("ppocrv6_use_dilation", DEF_USE_DILATION),
            readerDark = readerDark,
            helpText = HELP_USE_DILATION
        ) { isChecked ->
            prefs.setBoolean("ppocrv6_use_dilation", isChecked)
            PPOcrV6Engine.refreshParams(context)
        }
        advancedPanel.addView(rowDil)

        val row3 = sliderRow(context, dp, gravity = Gravity.CENTER_VERTICAL)
        val largeBoxToggle = addSwitch(context, dp, row3, "large_box", labelPaddingEndDp = 2,
            checked = prefs.getBoolean("ppocrv6_large_box_enabled", DEF_LARGE_ENABLED),
            readerDark = readerDark,
            helpText = HELP_LARGE_BOX
        ) { isChecked ->
            prefs.setBoolean("ppocrv6_large_box_enabled", isChecked)
            PPOcrV6Engine.refreshParams(context)
        }
        advancedPanel.addView(row3)

        val row4 = sliderRow(context, dp, gravity = Gravity.CENTER_VERTICAL)
        val ratioRef = addInlineSlider(
            context, dp, row4,
            initialLabel = ratioText(prefs.getFloat("ppocrv6_large_box_ratio", DEF_LARGE_RATIO)),
            labelPaddingStartDp = 0, labelPaddingEndDp = 2,
            max = ratio.max,
            seekInit = ratio.toSeek(prefs.getFloat("ppocrv6_large_box_ratio", DEF_LARGE_RATIO)),
            defaultSeek = ratio.toSeek(DEF_LARGE_RATIO),
            defaultLabel = ratioText(DEF_LARGE_RATIO),
            labelFor = { k -> ratioText(ratio.toValue(k)) },
            save = { k -> prefs.setFloat("ppocrv6_large_box_ratio", ratio.toValue(k)) },
            refresh = refreshEngine,
            helpTitle = "ratio",
            helpText = HELP_LARGE_BOX_RATIO,
            readerDark = readerDark
        )
        advancedPanel.addView(row4)

        // 恢复默认按钮
        val row5 = sliderRow(context, dp, gravity = Gravity.CENTER)
        row5.addView(addResetButton(context, dp) {
            // 重置 SharedPreferences
            prefs.setFloat("ppocrv6_det_thresh", DEF_DET_THRESH)
            prefs.setFloat("ppocrv6_det_box_thresh", DEF_BOX)
            prefs.setFloat("ppocrv6_det_unclip_ratio", DEF_UNCLIP)
            prefs.setFloat("ppocrv6_text_score", DEF_TEXT)
            prefs.setInt("ppocrv6_rec_batch_num", DEF_BATCH)
            prefs.setBoolean("ppocrv6_large_box_enabled", DEF_LARGE_ENABLED)
            prefs.setFloat("ppocrv6_large_box_ratio", DEF_LARGE_RATIO)
            prefs.setInt("ppocrv6_limit_side_len", DEF_LIMIT_SIDE)
            prefs.setString("ppocrv6_limit_type", DEF_LIMIT_TYPE)
            prefs.setBoolean("ppocrv6_use_dilation", DEF_USE_DILATION)
            prefs.setInt("ppocrv6_max_candidates", DEF_MAX_CANDIDATES)
            prefs.setInt("ppocrv6_min_height", DEF_MIN_HEIGHT)
            PPOcrV6Engine.refreshParams(context)

            // 更新 UI（滑块位置在构造时就把默认值换算好了，这里无需再算）
            threshRef.resetToDefault()
            boxRef.resetToDefault()
            unclipRef.resetToDefault()
            textRef.resetToDefault()
            batchRef.resetToDefault()
            lslRef.resetToDefault()
            mhRef.resetToDefault()
            mcRef.resetToDefault()
            dilationToggle.isChecked = DEF_USE_DILATION
            largeBoxToggle.isChecked = DEF_LARGE_ENABLED
            ratioRef.resetToDefault()
            lt.highlight(DEF_LIMIT_TYPE)

            TextRegionMerger.resetParams(context)
            lineGapRef.resetToDefault()
            alignTolRef.resetToDefault()
            resetErase()
        })
        outerPanel.addView(row5)

        // 包裹 ScrollView：内容过多可滚动，避免遮挡全屏（限高屏幕的 50%）
        readerDark?.let {
            outerPanel.setBackgroundColor(if(it) 0xff202024.toInt() else 0xfffafafa.toInt())
            com.moe.starflow.utils.ReaderDialogs.tintCustomView(outerPanel,it)
        }
        return android.widget.ScrollView(context).apply {
            addView(outerPanel)
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.5).toInt()
            )
        }
    }

    /**
     * 独立擦除调参视图（上游 BubblePop 掩膜阈值 + 下游边缘扩展/羽化 + 恢复默认），
     * 供悬浮窗「气泡边界调试」直接挂载以支持实时擦除预览。
     */
    fun createEraseParamSlidersView(
        prefs: CustomPreference,
        context: Context,
        readerDark: Boolean? = null,
        onEraseEdgeChanged: (() -> Unit)? = null
    ): View {
        val dp = context.resources.displayMetrics.density
        val outerPanel = panelContainer(context, dp)
        val resetErase = addEraseSlidersSection(context, dp, prefs, outerPanel, readerDark, onEraseEdgeChanged)
        val resetRow = sliderRow(context, dp, gravity = Gravity.CENTER)
        resetRow.addView(addResetButton(context, dp) { resetErase() })
        outerPanel.addView(resetRow)
        readerDark?.let {
            outerPanel.setBackgroundColor(if (it) 0xff202024.toInt() else 0xfffafafa.toInt())
            com.moe.starflow.utils.ReaderDialogs.tintCustomView(outerPanel, it)
        }
        return outerPanel
    }

    // =======================================================================
    // 控件构造（两个面板共用）
    // =======================================================================

    private fun addAdvancedSection(
        context: Context,
        dp: Float,
        outerPanel: LinearLayout
    ): LinearLayout {
        val advancedPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            tag = TAG_ADVANCED_PANEL
        }
        val toggle = TextView(context).apply {
            text = "▸ 高级工程参数（展开）"
            setTextColor(COLOR_ACCENT)
            textSize = 11.5f
            tag = TAG_ADVANCED_TOGGLE
            isClickable = true
            isFocusable = true
            setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
            setOnClickListener {
                dismissActiveTooltip()
                val opening = advancedPanel.visibility != View.VISIBLE
                advancedPanel.visibility = if (opening) View.VISIBLE else View.GONE
                text = if (opening) "▾ 高级工程参数（收起）" else "▸ 高级工程参数（展开）"
            }
        }
        outerPanel.addView(toggle)
        outerPanel.addView(advancedPanel)
        return advancedPanel
    }

    private fun addEraseSlidersSection(
        context: Context,
        dp: Float,
        prefs: CustomPreference,
        outerPanel: LinearLayout,
        readerDark: Boolean?,
        onEraseEdgeChanged: (() -> Unit)?
    ): () -> Unit {
        val sp = prefs.getSharedPreferences()
        val noop: (Context) -> Unit = {}
        val notifyEdge: (Context) -> Unit = { onEraseEdgeChanged?.invoke() }

        outerPanel.addView(sectionTitle(context, dp, "── 气泡掩膜（上游 · 重新分析生效）──"))
        val rowThreshold = sliderRow(context, dp, topMarginDp = 0)
        val thresholdRef = addSlider(context, dp, rowThreshold, noop, readerDark, SliderSpec(
            name = "掩膜阈值",
            max = SCALE_BUBBLE_THRESHOLD.max,
            seekInit = SCALE_BUBBLE_THRESHOLD.toSeek(EraserFactory.bubbleMaskThresholdFromPrefs(sp)),
            defaultSeek = SCALE_BUBBLE_THRESHOLD.toSeek(EraserFactory.DEFAULT_BUBBLE_MASK_THRESHOLD),
            formatValue = { k -> String.format("%.2f", SCALE_BUBBLE_THRESHOLD.toValue(k)) },
            save = { k -> prefs.setFloat(EraserFactory.KEY_BUBBLE_MASK_THRESHOLD, SCALE_BUBBLE_THRESHOLD.toValue(k)) },
            helpText = HELP_BUBBLE_THRESHOLD
        ))
        outerPanel.addView(rowThreshold)

        outerPanel.addView(sectionTitle(context, dp, "── 擦除边缘（下游 · 擦除预览实时生效）──"))
        val edge = EraserFactory.edgeConfigFromPrefs(sp)
        val rowEdge = sliderRow(context, dp, topMarginDp = 0)
        val expandRef = addSlider(context, dp, rowEdge, notifyEdge, readerDark, SliderSpec(
            name = "边缘扩展",
            max = SCALE_ERASE_EXPAND.max,
            seekInit = SCALE_ERASE_EXPAND.toSeek(edge.expandPx.toFloat()),
            defaultSeek = SCALE_ERASE_EXPAND.toSeek(EraseEdgeConfig.DEFAULT_EXPAND_PX.toFloat()),
            formatValue = { k ->
                val v = SCALE_ERASE_EXPAND.toIntValue(k)
                if (v > 0) "+${v}px" else "${v}px"
            },
            save = { k -> prefs.setInt(EraserFactory.KEY_ERASE_EXPAND_PX, SCALE_ERASE_EXPAND.toIntValue(k)) },
            helpText = HELP_ERASE_EXPAND
        ))
        val featherRef = addSlider(context, dp, rowEdge, notifyEdge, readerDark, SliderSpec(
            name = "边缘羽化",
            max = SCALE_ERASE_FEATHER.max,
            seekInit = SCALE_ERASE_FEATHER.toSeek(edge.featherPx.toFloat()),
            defaultSeek = SCALE_ERASE_FEATHER.toSeek(EraseEdgeConfig.DEFAULT_FEATHER_PX.toFloat()),
            formatValue = { k -> "${SCALE_ERASE_FEATHER.toIntValue(k)}px" },
            save = { k -> prefs.setInt(EraserFactory.KEY_ERASE_FEATHER_PX, SCALE_ERASE_FEATHER.toIntValue(k)) },
            helpText = HELP_ERASE_FEATHER
        ))
        outerPanel.addView(rowEdge)

        return {
            prefs.setFloat(EraserFactory.KEY_BUBBLE_MASK_THRESHOLD, EraserFactory.DEFAULT_BUBBLE_MASK_THRESHOLD)
            prefs.setInt(EraserFactory.KEY_ERASE_EXPAND_PX, EraseEdgeConfig.DEFAULT_EXPAND_PX)
            prefs.setInt(EraserFactory.KEY_ERASE_FEATHER_PX, EraseEdgeConfig.DEFAULT_FEATHER_PX)
            thresholdRef.resetToDefault()
            expandRef.resetToDefault()
            featherRef.resetToDefault()
            onEraseEdgeChanged?.invoke()
        }
    }

    /** 每个参数旁的独立「?」按钮，点击悬浮显示该参数说明。 */
    private fun createHelpButton(
        context: Context,
        dp: Float,
        title: String,
        helpText: String,
        readerDark: Boolean?
    ): TextView {
        val isDark = readerDark != false
        val strokeColor = if (isDark) 0xFF9A9AA4.toInt() else 0xFF707078.toInt()
        val size = (16 * dp).toInt().coerceAtLeast(16)
        return TextView(context).apply {
            text = "?"
            textSize = 9.5f
            gravity = Gravity.CENTER
            setTextColor(if (isDark) 0xFFDADAE0.toInt() else 0xFF44444C.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke((1 * dp).toInt().coerceAtLeast(1), strokeColor)
            }
            contentDescription = "$title 说明"
            tag = TAG_HELP_BUTTON
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginStart = (3 * dp).toInt()
            }
            setOnClickListener { showTooltip(it, title, helpText, readerDark) }
        }
    }

    private fun showTooltip(anchor: View, title: String, message: String, readerDark: Boolean?) {
        dismissActiveTooltip()
        val ctx = anchor.context
        val dp = ctx.resources.displayMetrics.density
        val isDark = readerDark != false
        val maxWidth = minOf((ctx.resources.displayMetrics.widthPixels - (24 * dp).toInt()).coerceAtLeast((180 * dp).toInt()), (260 * dp).toInt())

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (10 * dp).toInt()
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(if (isDark) 0xFF2B2B32.toInt() else 0xFFFFFFFF.toInt())
                cornerRadius = 8 * dp
                setStroke((1 * dp).toInt().coerceAtLeast(1), if (isDark) 0xFF4A4A55.toInt() else 0xFFD0D0D8.toInt())
            }
            elevation = 8 * dp
            addView(TextView(ctx).apply {
                text = title
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (isDark) 0xFFFFFFFF.toInt() else 0xFF1F1F24.toInt())
            })
            addView(TextView(ctx).apply {
                text = message
                textSize = 11.5f
                setLineSpacing(0f, 1.2f)
                setTextColor(if (isDark) 0xFFD8D8DF.toInt() else 0xFF45454E.toInt())
                setPadding(0, (4 * dp).toInt(), 0, 0)
            })
        }

        val popup = PopupWindow(card, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
            isOutsideTouchable = true
            isTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setOnDismissListener {
                if (activeTooltip === this) activeTooltip = null
            }
        }
        card.setOnClickListener { popup.dismiss() }

        card.measure(
            View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val popupW = card.measuredWidth.coerceAtMost(maxWidth)
        val popupH = card.measuredHeight
        popup.width = popupW

        val loc = IntArray(2)
        anchor.getLocationInWindow(loc)
        val screenW = ctx.resources.displayMetrics.widthPixels
        val yOff = if (loc[1] > popupH + (24 * dp).toInt()) {
            -(anchor.height + popupH + (6 * dp).toInt())
        } else {
            (4 * dp).toInt()
        }
        val desiredX = loc[0] - popupW / 2 + anchor.width / 2
        val clampedX = desiredX.coerceIn((12 * dp).toInt(), (screenW - popupW - (12 * dp).toInt()).coerceAtLeast((12 * dp).toInt()))
        val xOff = clampedX - loc[0]

        activeTooltip = popup
        runCatching {
            popup.showAsDropDown(anchor, xOff, yOff)
        }.onFailure {
            activeTooltip = null
        }
    }

    /** 一个调试滑块的完整描述：刻度 + prefs key + 标签格式 + 独立说明 */
    private class SliderSpec(
        val name: String,
        /** SeekBar.max（位置刻度上限，与 [LinearScale.max] 一致） */
        val max: Int,
        /** 初始位置（由当前 pref 值经刻度换算而来） */
        val seekInit: Int,
        /** 「恢复默认」时滑块应回到的位置 */
        val defaultSeek: Int,
        /** 滑块位置 → 标签值文本 */
        val formatValue: (Int) -> String,
        /** 写 prefs（不负责刷新引擎） */
        val save: (Int) -> Unit,
        /** null = 用面板默认的刷新目标（PPOcrV5/V6Engine） */
        val refresh: ((Context) -> Unit)? = null,
        /** 点击参数旁「?」悬浮显示的说明文案 */
        val helpText: String
    )

    /** 已接线的滑块，供「恢复默认」复位 */
    private class SliderRef(
        private val label: TextView,
        private val seekBar: SeekBar,
        private val defaultSeek: Int,
        private val defaultLabelText: String
    ) {
        /** 只改 UI；prefs 由调用方在重置时统一写入 */
        fun resetToDefault() {
            seekBar.progress = defaultSeek
            label.text = defaultLabelText
        }
    }

    /** 外层面板：竖排、半透明深底 */
    private fun panelContainer(context: Context, dp: Float): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
            setBackgroundColor(COLOR_PANEL_BG)
        }

    /** 滑块行容器。[gravity] 传 -1 表示不设置（保持 LinearLayout 默认） */
    private fun sliderRow(
        context: Context,
        dp: Float,
        topMarginDp: Int = 4,
        gravity: Int = -1
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        if (gravity != -1) this.gravity = gravity
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (topMarginDp * dp).toInt() }
    }

    /** 分组标题（v6 面板的「── Det ──」） */
    private fun sectionTitle(context: Context, dp: Float, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(COLOR_ACCENT)
            textSize = 11f
            setPadding(0, (6 * dp).toInt(), 0, (2 * dp).toInt())
        }

    /**
     * 造一个「标签 + 滑块」竖排组接到 [row] 上（等分宽度）。
     * 只负责控件接线与尺寸；刻度换算由 [spec] 提供。
     */
    private fun addSlider(
        context: Context,
        dp: Float,
        row: LinearLayout,
        defaultRefresh: (Context) -> Unit,
        readerDark: Boolean?,
        spec: SliderSpec
    ): SliderRef {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val label = TextView(context).apply {
            text = "${spec.name}\n${spec.formatValue(spec.seekInit)}"
            setTextColor(COLOR_TEXT)
            textSize = 11f
            gravity = Gravity.CENTER
            maxLines = 2
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(label)
            addView(createHelpButton(context, dp, spec.name, spec.helpText, readerDark))
        }

        val seekBar = SeekBar(context).apply {
            max = spec.max
            progress = spec.seekInit
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (SEEK_BAR_HEIGHT_DP * dp).toInt()
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        label.text = "${spec.name}\n${spec.formatValue(progress)}"
                        spec.save(progress)
                        (spec.refresh ?: defaultRefresh)(context)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val ref = SliderRef(
            label, seekBar, spec.defaultSeek,
            "${spec.name}\n${spec.formatValue(spec.defaultSeek)}"
        )
        column.addView(header)
        column.addView(seekBar)
        row.addView(column)
        return ref
    }

    /** 大框丢弃比例的标签文本（v5/v6 共用格式） */
    private fun ratioText(raw: Float) = "ratio ${String.format("%.0f%%", raw * 100)}"

    /**
     * 横排内联滑块：标签 + 独立「?」按钮在左、滑块占满剩余宽度。
     */
    private fun addInlineSlider(
        context: Context,
        dp: Float,
        row: LinearLayout,
        initialLabel: String,
        labelPaddingStartDp: Int,
        labelPaddingEndDp: Int,
        max: Int,
        seekInit: Int,
        defaultSeek: Int,
        defaultLabel: String,
        labelFor: (Int) -> String,
        save: (Int) -> Unit,
        refresh: (Context) -> Unit,
        helpTitle: String,
        helpText: String,
        readerDark: Boolean?
    ): SliderRef {
        val label = TextView(context).apply {
            text = initialLabel
            setTextColor(COLOR_TEXT)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding((labelPaddingStartDp * dp).toInt(), 0, (labelPaddingEndDp * dp).toInt(), 0)
        }
        val seekBar = SeekBar(context).apply {
            this.max = max
            progress = seekInit
            layoutParams = LinearLayout.LayoutParams(0, (SEEK_BAR_HEIGHT_DP * dp).toInt(), 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        label.text = labelFor(progress)
                        save(progress)
                        refresh(context)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        row.addView(label)
        row.addView(createHelpButton(context, dp, helpTitle, helpText, readerDark))
        row.addView(seekBar)
        return SliderRef(label, seekBar, defaultSeek, defaultLabel)
    }

    /** 「标签 + 独立「?」按钮 + 开关」横排 */
    private fun addSwitch(
        context: Context,
        dp: Float,
        row: LinearLayout,
        labelText: String,
        labelPaddingEndDp: Int,
        checked: Boolean,
        readerDark: Boolean?,
        helpText: String,
        onCheckedChange: (Boolean) -> Unit
    ): Switch {
        val label = TextView(context).apply {
            text = labelText
            setTextColor(COLOR_TEXT)
            textSize = 11f
            setPadding(0, 0, (labelPaddingEndDp * dp).toInt(), 0)
        }
        val toggle = Switch(context).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onCheckedChange(isChecked) }
        }
        row.addView(label)
        row.addView(createHelpButton(context, dp, labelText, helpText, readerDark))
        row.addView(toggle)
        return toggle
    }

    /**
     * limit_type 的 min / max 双按钮组（互斥高亮）。
     * 点击时写 pref 由 [onPick] 决定；高亮由本函数自己维护。
     */
    private class LimitTypeToggle(val minBtn: TextView, val maxBtn: TextView, val dimColor: Int) {
        /** [current] 为选中的取值（"min" / "max"） */
        fun highlight(current: String) {
            minBtn.setTextColor(if (current == "min") COLOR_ACCENT else dimColor)
            maxBtn.setTextColor(if (current == "max") COLOR_ACCENT else dimColor)
        }
    }

    private fun addLimitTypeToggle(
        context: Context,
        dp: Float,
        row: LinearLayout,
        current: String,
        readerDark: Boolean? = null,
        helpText: String,
        onPick: (String) -> Unit
    ): LimitTypeToggle {
        val group = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f)
        }
        val label = TextView(context).apply {
            text = "limit_type"
            setTextColor(COLOR_TEXT)
            textSize = 11f
            gravity = Gravity.CENTER
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(label)
            addView(createHelpButton(context, dp, "limit_type", helpText, readerDark))
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        fun button(text: String) = TextView(context).apply {
            this.text = text
            textSize = 10f
            gravity = Gravity.CENTER
            setPadding((4 * dp).toInt(), 2, (4 * dp).toInt(), 2)
            isClickable = true
            isFocusable = true
        }
        val minBtn = button("min")
        val maxBtn = button("max")
        val dimColor=when(readerDark) {
            true -> com.moe.starflow.utils.ReaderDialogs.SUB_DARK
            false -> com.moe.starflow.utils.ReaderDialogs.SUB_LIGHT
            null -> COLOR_DIM
        }
        val toggle = LimitTypeToggle(minBtn, maxBtn, dimColor)

        minBtn.setOnClickListener {
            onPick("min")
            toggle.highlight("min")
        }
        maxBtn.setOnClickListener {
            onPick("max")
            toggle.highlight("max")
        }
        toggle.highlight(current)

        btnRow.addView(minBtn)
        btnRow.addView(maxBtn)
        group.addView(header)
        group.addView(btnRow)
        row.addView(group)
        return toggle
    }

    /** 「恢复默认」按钮；[onClick] 为重置 body */
    private fun addResetButton(context: Context, dp: Float, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = "恢复默认"
            setTextColor(COLOR_TEXT)
            textSize = 12f
            setPadding((16 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
            setBackgroundColor(COLOR_RESET_BG)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
}
