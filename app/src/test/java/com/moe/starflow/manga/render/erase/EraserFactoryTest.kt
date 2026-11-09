package com.moe.starflow.manga.render.erase

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 档位读取的行为测试。
 *
 * 关键事实：`ListPreference` 持久化的是 **String**（`persistString`），不是 Int。
 * 早期实现按 `getInt` 读，用户一旦在设置页选过档位就会 `ClassCastException`；
 * 这里用"写 String"复现真实存储，锁死两种类型的兼容读取。
 */
@RunWith(RobolectricTestRunner::class)
class EraserFactoryTest {

    private fun prefs(): SharedPreferences =
        RuntimeEnvironment.getApplication().getSharedPreferences("erase_test", Context.MODE_PRIVATE)

    @Test
    fun unset_isOff() {
        assertNull(EraserFactory.fromPrefs(prefs()))
        assertEquals(EraserFactory.MODE_OFF, EraserFactory.modeFromPrefs(prefs()))
    }

    @Test
    fun listPreferenceString_fastMode_isReadCorrectly() {
        prefs().edit().putString(EraserFactory.KEY_ERASE_MODE, "1").commit()
        assertEquals(EraserFactory.MODE_SOLID, EraserFactory.modeFromPrefs(prefs()))
        assertTrue(EraserFactory.fromPrefs(prefs()) is SolidFillEraser)
    }

    @Test
    fun listPreferenceString_fineMode_isReadCorrectly() {
        prefs().edit().putString(EraserFactory.KEY_ERASE_MODE, "2").commit()
        assertEquals(EraserFactory.MODE_MASK, EraserFactory.modeFromPrefs(prefs()))
        assertTrue(EraserFactory.fromPrefs(prefs()) is OtsuMaskEraser)
    }

    @Test
    fun integerValue_isAlsoAccepted() {
        // 兼容以后用 Int 写入的路径（或旧版本遗留）
        prefs().edit().putInt(EraserFactory.KEY_ERASE_MODE, 1).commit()
        assertEquals(EraserFactory.MODE_SOLID, EraserFactory.modeFromPrefs(prefs()))
    }

    @Test
    fun unknownValue_fallsBackToOff() {
        prefs().edit().putString(EraserFactory.KEY_ERASE_MODE, "9").commit()
        assertEquals(EraserFactory.MODE_OFF, EraserFactory.modeFromPrefs(prefs()))
        assertNull(EraserFactory.fromPrefs(prefs()))
    }
}
