package com.moe.starflow.manga.config
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*

import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.OcrEngine
import com.moe.starflow.manga.types.TextAlign
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.VerticalFlow

/** 竖排书写流向（仅 RL / LR）。配置值只允许这两种，HORIZONTAL 由检测另行判断。 */
val MangaModeConfig.verticalFlow: VerticalFlow
    get() = VerticalFlow.fromPref(if (textDirection == TextDirection.VERTICAL_LR) "1" else "0")

data class MangaModeConfig(
    val enabled: Boolean = false,
    val textDirection: TextDirection = TextDirection.VERTICAL_RL,
    val smartBackground: Boolean = true,
    val autoDetectBubble: Boolean = true,
    val fontSize: Float = 16f,
    val autoFontSize: Boolean = true,
    val fontScale: Float = 1.0f,
    val sourceLang: String = "ja",
    val targetLang: String = "zh",
    val textColor: Int = android.graphics.Color.BLACK,
    val bgColor: Int = android.graphics.Color.argb(240, 255, 255, 255),
    val ocrEngine: OcrEngine = OcrEngine.PPOcrV6,  // OCR 引擎（默认 PP-OCRv6）
    val detEngine: DetEngine = DetEngine.PP_OCR_V6,  // 检测引擎（默认 PP-OCRv6）
    val keepTextFree: Boolean = true,  // RT-DETR-V2: 是否保留 text_free 区域（自由文字/旁白/音效）
    val horizontalAlign: TextAlign = TextAlign.CENTER,  // 横排段落内行对齐；文本块恒居中（竖排不受影响）
    val trackingRatio: Float = MangaTextSpacing.DEFAULT_RATIO, // 字间距（×字号）
    val leadingRatio: Float = MangaTextSpacing.DEFAULT_RATIO,  // 行／列间距（×字号）
    /**
     * **RT-DETR-V2 + manga-ocr 的渲染方向**（两态：竖排右→左 / 横排），见 [RtTextDirection]。
     *
     * ⚠️ 只对 RT 路径生效：该组合只有矩形气泡框、没有文字行 quad，方向不做几何判断；
     * PP-OCRv5/v6 与 ML Kit 仍自动判断横竖（本值被忽略）。
     */
    val rtTextDirection: TextDirection = TextDirection.VERTICAL_RL
) {
    companion object {
        /**
         * RT-DETR-V2「识别自由文字」开关的 prefs key（设置页 personalization.xml 的
         * SwitchPreference 必须用同一个）。
         *
         * ⚠️ 单一来源：悬浮窗、阅读器、截图查看器、调试面板都从这里取。各写各的字面量正是这类
         * 「设置静默不生效」bug 的温床（`Manga_Source_Language` 就是这么变成死键的）。
         *
         * 默认值两处必须一致：[keepTextFree] 的 data class 默认 = true，prefs 读取默认也是 true。
         */
        const val KEY_KEEP_TEXT_FREE = "Manga_Keep_Text_Free"
    }
}
