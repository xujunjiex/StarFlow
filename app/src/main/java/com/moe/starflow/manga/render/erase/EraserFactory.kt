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
    fun fromPrefs(prefs: SharedPreferences): BubbleEraser? = fromMode(modeFromPrefs(prefs))

    /**
     * 读档位。**不能用 `getInt`**：设置页的 `ListPreference` 用 `persistString` 写入 String，
     * 用 `getInt` 会在用户选过档位后抛 `ClassCastException`（已用测试复现）。
     * 这里同时兼容 String / Int（旧数据或代码写入），未知值一律按关处理。
     */
    fun modeFromPrefs(prefs: SharedPreferences): Int {
        val raw = prefs.all[KEY_ERASE_MODE]
        val mode = when (raw) {
            is Int -> raw
            is String -> raw.toIntOrNull()
            else -> null
        }
        return when (mode) {
            MODE_OFF, MODE_SOLID, MODE_MASK -> mode
            else -> MODE_OFF
        }
    }

    fun fromMode(mode: Int): BubbleEraser? = when (mode) {
        MODE_SOLID -> SolidFillEraser()
        MODE_MASK -> OtsuMaskEraser()
        else -> null
    }
}



