package com.moe.starflow.manga.render.erase

import android.content.SharedPreferences

/**
 * 擦除边缘微调参数（Photoshop 式选区扩展/收缩 + 向外羽化）。
 *
 * - [expandPx]：> 0 向外扩展选区，< 0 向内收缩，0 不变；范围 [-10, 16]（下游纯几何微调，不设隐形墙拦截）。
 * - [featherPx]：从核心填充区**向外侧**扩展羽化过渡的像素宽度，0 关闭，默认 2px 柔化补丁接缝；范围 [0, 12]。
 *   只在核外像素上平滑淡出，核心文字区保持 100% 不透明覆盖，绝不回渗黑字轮廓。
 */
data class EraseEdgeConfig(
    val expandPx: Int = DEFAULT_EXPAND_PX,
    val featherPx: Int = DEFAULT_FEATHER_PX
) {
    val coerced: EraseEdgeConfig
        get() = EraseEdgeConfig(
            expandPx = expandPx.coerceIn(MIN_EXPAND_PX, MAX_EXPAND_PX),
            featherPx = featherPx.coerceIn(MIN_FEATHER_PX, MAX_FEATHER_PX)
        )

    companion object {
        const val MIN_EXPAND_PX = -10
        const val MAX_EXPAND_PX = 16
        const val DEFAULT_EXPAND_PX = 0
        const val MIN_FEATHER_PX = 0
        const val MAX_FEATHER_PX = 12
        const val DEFAULT_FEATHER_PX = 2

        val NONE = EraseEdgeConfig(0, 0)
        val DEFAULT = EraseEdgeConfig(DEFAULT_EXPAND_PX, DEFAULT_FEATHER_PX)
    }
}

/**
 * 原文擦除配置与擦除器工厂。
 *
 * - 总开关：`Manga_Erase_Enabled`（Boolean，默认 false）
 * - 填充方式：`Manga_Erase_Mode`（String/Int：1 = [MODE_SOLID] 快速，2 = [MODE_MASK] 精细，默认 2）
 * - 气泡掩膜来源：`Manga_Bubble_Mask_Model`（Boolean，默认 false = 纯算法，true = BubblePop 模型）
 * - 上游掩膜阈值：`Manga_Bubble_Mask_Threshold`（Float，[0.10, 0.85]，默认 0.50）
 * - 边缘微调：`Manga_Erase_Expand_Px`（Int，[-10, 16]）、`Manga_Erase_Feather_Px`（Int，[0, 12]）
 *
 * 档位与方法之间**禁止静默自动切换**。
 */
object EraserFactory {

    const val KEY_ERASE_ENABLED = "Manga_Erase_Enabled"
    const val KEY_ERASE_MODE = "Manga_Erase_Mode"
    const val KEY_BUBBLE_MASK_MODEL = "Manga_Bubble_Mask_Model"
    const val KEY_BUBBLE_MASK_MODEL_DOWNLOAD = "Manga_Bubble_Mask_Model_Download"
    const val KEY_BUBBLE_MASK_THRESHOLD = "Manga_Bubble_Mask_Threshold"
    const val KEY_ERASE_EDGE = "manga_erase_edge"
    const val KEY_ERASE_EXPAND_PX = "Manga_Erase_Expand_Px"
    const val KEY_ERASE_FEATHER_PX = "Manga_Erase_Feather_Px"

    const val MIN_BUBBLE_MASK_THRESHOLD = 0.10f
    const val MAX_BUBBLE_MASK_THRESHOLD = 0.85f
    const val DEFAULT_BUBBLE_MASK_THRESHOLD = 0.50f

    const val MODE_OFF = 0
    const val MODE_SOLID = 1
    const val MODE_MASK = 2

    /** 现读配置：总开关关闭时返回 null，开启时按所选填充方式返回擦除器。 */
    fun fromPrefs(prefs: SharedPreferences): BubbleEraser? =
        fromMode(effectiveModeFromPrefs(prefs))

    /**
     * 总开关是否开启。
     * - 新键 `Manga_Erase_Enabled` 存在时直接读取；
     * - 未迁移的旧数据按 `Manga_Erase_Mode` 推断：`1` 或 `2` 为 true，`0`/缺失/非法为 false。
     */
    fun isEraseEnabled(prefs: SharedPreferences): Boolean {
        val all = prefs.all
        if (all.containsKey(KEY_ERASE_ENABLED)) {
            return when (val raw = all[KEY_ERASE_ENABLED]) {
                is Boolean -> raw
                is String -> raw.toBoolean()
                else -> false
            }
        }
        val legacy = rawMode(all[KEY_ERASE_MODE])
        return legacy == MODE_SOLID || legacy == MODE_MASK
    }

    /**
     * 读取填充方式（仅 `1` 快速 / `2` 精细）。
     * 旧值 `0`、缺失或未知值统一回落到默认精细档 [MODE_MASK]（2）。
     */
    fun fillModeFromPrefs(prefs: SharedPreferences): Int {
        return when (val mode = rawMode(prefs.all[KEY_ERASE_MODE])) {
            MODE_SOLID, MODE_MASK -> mode
            else -> MODE_MASK
        }
    }

    /**
     * 实际生效的擦除档位：总开关关闭时返回 [MODE_OFF]（0），开启时返回 [fillModeFromPrefs]（1 或 2）。
     */
    fun effectiveModeFromPrefs(prefs: SharedPreferences): Int =
        if (isEraseEnabled(prefs)) fillModeFromPrefs(prefs) else MODE_OFF

    /** 兼容入口：返回实际生效的 0 / 1 / 2 档位。 */
    fun modeFromPrefs(prefs: SharedPreferences): Int = effectiveModeFromPrefs(prefs)

    /**
     * 读取用户持久化的 BubblePop 模型开关原始值（不含总开关门控）。
     */
    fun rawBubbleMaskModelPref(prefs: SharedPreferences): Boolean {
        return when (val raw = prefs.all[KEY_BUBBLE_MASK_MODEL]) {
            is Boolean -> raw
            is String -> raw.toBoolean()
            else -> false
        }
    }

    /**
     * 当前渲染是否启用 BubblePop 模型分支：要求总开关开启且模型开关开启。
     */
    fun isBubbleMaskModelEnabled(prefs: SharedPreferences): Boolean =
        isEraseEnabled(prefs) && rawBubbleMaskModelPref(prefs)

    /**
     * 设置页首次打开或升级时执行一次性迁移：
     * - 旧 `0` 或新安装缺失 → `Manga_Erase_Enabled = false`，`Manga_Erase_Mode = "2"`（精细）
     * - 旧 `1` / `2` → `Manga_Erase_Enabled = true`，保留原填充方式 `"1"` / `"2"`
     */
    fun migrateIfNeeded(prefs: SharedPreferences) {
        val all = prefs.all
        val raw = rawMode(all[KEY_ERASE_MODE])
        if (!all.containsKey(KEY_ERASE_ENABLED)) {
            val enabled = raw == MODE_SOLID || raw == MODE_MASK
            val fillMode = if (raw == MODE_SOLID || raw == MODE_MASK) raw else MODE_MASK
            prefs.edit()
                .putBoolean(KEY_ERASE_ENABLED, enabled)
                .putString(KEY_ERASE_MODE, fillMode.toString())
                .apply()
        } else if (raw != MODE_SOLID && raw != MODE_MASK) {
            prefs.edit()
                .putString(KEY_ERASE_MODE, MODE_MASK.toString())
                .apply()
        }
    }

    private fun rawMode(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is String -> raw.toIntOrNull()
        else -> null
    }

    /**
     * 读取边缘扩展与羽化参数，自动钳制到有效区间；缺失或非法时回落默认值（扩展 0px，羽化 2px）。
     */
    fun edgeConfigFromPrefs(prefs: SharedPreferences): EraseEdgeConfig {
        val all = prefs.all
        val expand = rawMode(all[KEY_ERASE_EXPAND_PX]) ?: EraseEdgeConfig.DEFAULT_EXPAND_PX
        val feather = rawMode(all[KEY_ERASE_FEATHER_PX]) ?: EraseEdgeConfig.DEFAULT_FEATHER_PX
        return EraseEdgeConfig(expandPx = expand, featherPx = feather).coerced
    }

    /**
     * 读取上游 BubblePop 掩膜概率阈值（[MIN_BUBBLE_MASK_THRESHOLD, MAX_BUBBLE_MASK_THRESHOLD]）。
     */
    fun bubbleMaskThresholdFromPrefs(prefs: SharedPreferences): Float {
        val raw = prefs.all[KEY_BUBBLE_MASK_THRESHOLD]
        val parsed = when (raw) {
            is Float -> raw
            is Double -> raw.toFloat()
            is Int -> raw.toFloat()
            is String -> raw.toFloatOrNull()
            else -> null
        }
        val value = parsed?.takeIf { it.isFinite() } ?: DEFAULT_BUBBLE_MASK_THRESHOLD
        return value.coerceIn(MIN_BUBBLE_MASK_THRESHOLD, MAX_BUBBLE_MASK_THRESHOLD)
    }

    fun fromMode(mode: Int): BubbleEraser? = when (mode) {
        MODE_SOLID -> SolidFillEraser()
        MODE_MASK -> OtsuMaskEraser()
        else -> null
    }
}
