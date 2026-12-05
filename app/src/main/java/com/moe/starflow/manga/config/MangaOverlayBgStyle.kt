package com.moe.starflow.manga.config

import android.content.SharedPreferences

/**
 * 漫画原始译文覆盖块（未开启擦除或擦除回退白块）的圆角与边缘羽化配置。
 *
 * - 单位为 dp 整数，渲染层按 `density` 换算为 px；
 * - 两项默认均为 0（直角、硬边，与旧版完全一致），调大后在 `OverlayRenderer` 中自动按圆角与柔边绘制，
 *   且接入渲染指纹，修改后只需重绘缓存无需重翻。
 */
object MangaOverlayBgStyle {
    const val KEY_PREF = "manga_bg_style"
    const val KEY_CORNER_DP = "manga_bg_corner_dp"
    const val KEY_FEATHER_DP = "manga_bg_feather_dp"

    const val DEFAULT_CORNER_DP = 0
    const val DEFAULT_FEATHER_DP = 0
    const val MAX_CORNER_DP = 16
    const val MAX_FEATHER_DP = 12

    data class Style(
        val cornerDp: Int = DEFAULT_CORNER_DP,
        val featherDp: Int = DEFAULT_FEATHER_DP,
    )

    fun read(prefs: SharedPreferences): Style = Style(
        cornerDp = prefs.getInt(KEY_CORNER_DP, DEFAULT_CORNER_DP).coerceIn(0, MAX_CORNER_DP),
        featherDp = prefs.getInt(KEY_FEATHER_DP, DEFAULT_FEATHER_DP).coerceIn(0, MAX_FEATHER_DP),
    )
}
