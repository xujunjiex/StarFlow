package com.moe.starflow.manga.render.erase

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 擦除总开关、填充方式、BubblePop 模型开关及旧档位迁移的行为测试。
 */
@RunWith(RobolectricTestRunner::class)
class EraserFactoryTest {

    private fun prefs(): SharedPreferences =
        RuntimeEnvironment.getApplication().getSharedPreferences("erase_test", Context.MODE_PRIVATE)

    @Before
    fun clearPrefs() {
        prefs().edit().clear().commit()
    }

    @Test
    fun unset_isOff_andDefaultFillIsFine() {
        assertNull(EraserFactory.fromPrefs(prefs()))
        assertFalse(EraserFactory.isEraseEnabled(prefs()))
        assertEquals(EraserFactory.MODE_OFF, EraserFactory.modeFromPrefs(prefs()))
        assertEquals(EraserFactory.MODE_MASK, EraserFactory.fillModeFromPrefs(prefs()))
        assertFalse(EraserFactory.isBubbleMaskModelEnabled(prefs()))
    }

    @Test
    fun legacyListPreferenceString_fastMode_isReadAndEnabledBeforeMigration() {
        prefs().edit().putString(EraserFactory.KEY_ERASE_MODE, "1").commit()
        assertTrue(EraserFactory.isEraseEnabled(prefs()))
        assertEquals(EraserFactory.MODE_SOLID, EraserFactory.fillModeFromPrefs(prefs()))
        assertEquals(EraserFactory.MODE_SOLID, EraserFactory.modeFromPrefs(prefs()))
        assertTrue(EraserFactory.fromPrefs(prefs()) is SolidFillEraser)
    }

    @Test
    fun legacyListPreferenceString_fineMode_isReadAndEnabledBeforeMigration() {
        prefs().edit().putString(EraserFactory.KEY_ERASE_MODE, "2").commit()
        assertTrue(EraserFactory.isEraseEnabled(prefs()))
        assertEquals(EraserFactory.MODE_MASK, EraserFactory.fillModeFromPrefs(prefs()))
        assertEquals(EraserFactory.MODE_MASK, EraserFactory.modeFromPrefs(prefs()))
        assertTrue(EraserFactory.fromPrefs(prefs()) is OtsuMaskEraser)
    }

    @Test
    fun integerValue_isAlsoAccepted() {
        prefs().edit().putInt(EraserFactory.KEY_ERASE_MODE, 1).commit()
        assertEquals(EraserFactory.MODE_SOLID, EraserFactory.modeFromPrefs(prefs()))
    }

    @Test
    fun unknownValue_fallsBackToOff_andFillDefaultsToFine() {
        prefs().edit().putString(EraserFactory.KEY_ERASE_MODE, "9").commit()
        assertEquals(EraserFactory.MODE_OFF, EraserFactory.modeFromPrefs(prefs()))
        assertEquals(EraserFactory.MODE_MASK, EraserFactory.fillModeFromPrefs(prefs()))
        assertNull(EraserFactory.fromPrefs(prefs()))
    }

    @Test
    fun totalSwitchOff_disablesErasure_evenWhenFillModeAndModelAreSet() {
        prefs().edit()
            .putBoolean(EraserFactory.KEY_ERASE_ENABLED, false)
            .putString(EraserFactory.KEY_ERASE_MODE, "1")
            .putBoolean(EraserFactory.KEY_BUBBLE_MASK_MODEL, true)
            .commit()
        assertFalse(EraserFactory.isEraseEnabled(prefs()))
        assertEquals(EraserFactory.MODE_SOLID, EraserFactory.fillModeFromPrefs(prefs()))
        assertEquals(EraserFactory.MODE_OFF, EraserFactory.effectiveModeFromPrefs(prefs()))
        assertNull(EraserFactory.fromPrefs(prefs()))
        assertFalse(EraserFactory.isBubbleMaskModelEnabled(prefs()))
        assertTrue(EraserFactory.rawBubbleMaskModelPref(prefs()))
    }

    @Test
    fun totalSwitchOn_returnsSelectedFillEraser_andDefaultFine() {
        prefs().edit().putBoolean(EraserFactory.KEY_ERASE_ENABLED, true).commit()
        assertEquals(EraserFactory.MODE_MASK, EraserFactory.effectiveModeFromPrefs(prefs()))
        assertTrue(EraserFactory.fromPrefs(prefs()) is OtsuMaskEraser)

        prefs().edit().putString(EraserFactory.KEY_ERASE_MODE, "1").commit()
        assertEquals(EraserFactory.MODE_SOLID, EraserFactory.effectiveModeFromPrefs(prefs()))
        assertTrue(EraserFactory.fromPrefs(prefs()) is SolidFillEraser)

        prefs().edit().putString(EraserFactory.KEY_ERASE_MODE, "2").commit()
        assertEquals(EraserFactory.MODE_MASK, EraserFactory.effectiveModeFromPrefs(prefs()))
        assertTrue(EraserFactory.fromPrefs(prefs()) is OtsuMaskEraser)
    }

    @Test
    fun migrateIfNeeded_convertsLegacyZeroOneTwoAndFreshInstallCorrectly() {
        // 1. 新安装：无任何键 → 总开关 false，填充默认 2（精细）
        EraserFactory.migrateIfNeeded(prefs())
        assertFalse(prefs().getBoolean(EraserFactory.KEY_ERASE_ENABLED, true))
        assertEquals("2", prefs().getString(EraserFactory.KEY_ERASE_MODE, null))
        assertNull(EraserFactory.fromPrefs(prefs()))

        // 2. 旧 0（关闭）→ 总开关 false，填充默认 2
        prefs().edit().clear().putString(EraserFactory.KEY_ERASE_MODE, "0").commit()
        EraserFactory.migrateIfNeeded(prefs())
        assertFalse(prefs().getBoolean(EraserFactory.KEY_ERASE_ENABLED, true))
        assertEquals("2", prefs().getString(EraserFactory.KEY_ERASE_MODE, null))
        assertEquals(EraserFactory.MODE_OFF, EraserFactory.effectiveModeFromPrefs(prefs()))

        // 3. 旧 1（快速）→ 总开关 true，保留填充 1
        prefs().edit().clear().putString(EraserFactory.KEY_ERASE_MODE, "1").commit()
        EraserFactory.migrateIfNeeded(prefs())
        assertTrue(prefs().getBoolean(EraserFactory.KEY_ERASE_ENABLED, false))
        assertEquals("1", prefs().getString(EraserFactory.KEY_ERASE_MODE, null))
        assertTrue(EraserFactory.fromPrefs(prefs()) is SolidFillEraser)

        // 4. 旧 2（精细）→ 总开关 true，保留填充 2
        prefs().edit().clear().putString(EraserFactory.KEY_ERASE_MODE, "2").commit()
        EraserFactory.migrateIfNeeded(prefs())
        assertTrue(prefs().getBoolean(EraserFactory.KEY_ERASE_ENABLED, false))
        assertEquals("2", prefs().getString(EraserFactory.KEY_ERASE_MODE, null))
        assertTrue(EraserFactory.fromPrefs(prefs()) is OtsuMaskEraser)
    }

    @Test
    fun edgeConfigFromPrefs_defaultsAndClampsOutOfRangeValues() {
        assertEquals(EraseEdgeConfig(expandPx = 0, featherPx = 2), EraserFactory.edgeConfigFromPrefs(prefs()))

        prefs().edit()
            .putInt(EraserFactory.KEY_ERASE_EXPAND_PX, 3)
            .putInt(EraserFactory.KEY_ERASE_FEATHER_PX, 6)
            .commit()
        assertEquals(EraseEdgeConfig(expandPx = 3, featherPx = 6), EraserFactory.edgeConfigFromPrefs(prefs()))

        prefs().edit()
            .putInt(EraserFactory.KEY_ERASE_EXPAND_PX, -99)
            .putInt(EraserFactory.KEY_ERASE_FEATHER_PX, -5)
            .commit()
        assertEquals(
            EraseEdgeConfig(expandPx = EraseEdgeConfig.MIN_EXPAND_PX, featherPx = EraseEdgeConfig.MIN_FEATHER_PX),
            EraserFactory.edgeConfigFromPrefs(prefs())
        )

        prefs().edit()
            .putInt(EraserFactory.KEY_ERASE_EXPAND_PX, 99)
            .putInt(EraserFactory.KEY_ERASE_FEATHER_PX, 50)
            .commit()
        assertEquals(
            EraseEdgeConfig(expandPx = EraseEdgeConfig.MAX_EXPAND_PX, featherPx = EraseEdgeConfig.MAX_FEATHER_PX),
            EraserFactory.edgeConfigFromPrefs(prefs())
        )
    }

    @Test
    fun bubbleMaskThresholdFromPrefs_defaultsAndClamps() {
        assertEquals(EraserFactory.DEFAULT_BUBBLE_MASK_THRESHOLD, EraserFactory.bubbleMaskThresholdFromPrefs(prefs()), 1e-5f)

        prefs().edit().putFloat(EraserFactory.KEY_BUBBLE_MASK_THRESHOLD, 0.65f).commit()
        assertEquals(0.65f, EraserFactory.bubbleMaskThresholdFromPrefs(prefs()), 1e-5f)

        prefs().edit().putFloat(EraserFactory.KEY_BUBBLE_MASK_THRESHOLD, 0.01f).commit()
        assertEquals(EraserFactory.MIN_BUBBLE_MASK_THRESHOLD, EraserFactory.bubbleMaskThresholdFromPrefs(prefs()), 1e-5f)

        prefs().edit().putFloat(EraserFactory.KEY_BUBBLE_MASK_THRESHOLD, 0.99f).commit()
        assertEquals(EraserFactory.MAX_BUBBLE_MASK_THRESHOLD, EraserFactory.bubbleMaskThresholdFromPrefs(prefs()), 1e-5f)
    }
}
