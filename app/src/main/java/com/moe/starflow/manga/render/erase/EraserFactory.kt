package com.moe.starflow.manga.render.erase

import android.content.SharedPreferences

/**
 * 擦除档位（`Manga_Erase_Mode`）。
 *
 * 用户可选的两档是 [SOLID]（快速）和 [MASK]（精细）；[OFF] 保持原渲染。
 * 档位之间**不自动切换**：精细档分不开字底时由擦除器返回 `false`，该气泡按原样渲染。
 */
object EraserFactory {

    const val KEY_ERASE_MODE = "Manga_Erase_Mode"

    const val MODE_OFF = 0
    const val MODE_SOLID = 1
    const val MODE_MASK = 2

    /** 现在读取（与 mergeOverlap / 缓存标记同口径），改设置即刻生效。 */
    fun fromPrefs(prefs: SharedPreferences): BubbleEraser? = fromMode(prefs.getInt(KEY_ERASE_MODE, MODE_OFF))

    fun fromMode(mode: Int): BubbleEraser? = when (mode) {
        MODE_SOLID -> SolidFillEraser()
        // 精细档在下一步接入；未接入前按「关」处理，绝不悄悄换成快速档
        else -> null
    }
}

