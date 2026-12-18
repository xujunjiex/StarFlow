package com.moe.starflow.translate

import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.TextSimilarity

/**
 * 游戏/视频翻译的「保留换行」开关（设置键 [KEY_ENABLED]，默认关闭）。
 *
 * 开启时 OCR 按行/块保留换行，游戏源文本用 [TextSimilarity.normalizePreservingLines]
 * 规范化，译文与「同时显示原文」按原文的纵向行布局显示；关闭时维持旧行为，
 * OCR 直接合并成一段，[TextSimilarity.normalize] 压平全部空白。
 */
object GameLineBreaks {

    const val KEY_ENABLED = "game_preserve_line_breaks"
    const val DEFAULT_ENABLED = false

    fun isEnabled(prefs: CustomPreference): Boolean =
        prefs.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun normalizeSource(text: String, enabled: Boolean): String =
        if (enabled) TextSimilarity.normalizePreservingLines(text) else TextSimilarity.normalize(text)
}
