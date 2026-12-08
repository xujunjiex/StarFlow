package com.moe.starflow.me.settings

import android.content.Intent
import android.os.Looper
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import com.google.android.material.tabs.TabLayout
import com.moe.starflow.R
import com.moe.starflow.manga.engine.BubblePopModelFiles
import com.moe.starflow.manga.render.erase.EraserFactory
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.MangaFontSize
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class PersonalizationSectionsTest {
    private fun launch(key: String? = null) = Robolectric.buildActivity(
        SettingPageActivity::class.java,
        Intent(RuntimeEnvironment.getApplication(), SettingPageActivity::class.java).apply {
            putExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, SettingPageActivity.TYPE_FRAGMENT_PERSONALIZATION)
            key?.let { putExtra(SettingPageActivity.EXTRA_PREFERENCE_KEY, it) }
        }
    ).setup().also { shadowOf(Looper.getMainLooper()).idle() }

    private fun screen(activity: SettingPageActivity): PersonalizationConfig =
        activity.supportFragmentManager.fragments.filterIsInstance<PersonalizationConfig>().single()

    @Test
    fun defaultsToGeneralAndSwitchesToMangaControls() {
        val activity = launch().get()
        val fragment = screen(activity)
        val tabs = fragment.requireView().findViewById<TabLayout>(R.id.personalization_tabs)
        assertEquals(1, tabs.selectedTabPosition)
        assertTrue(fragment.findPreference<Preference>("personalization_floating")!!.isVisible)
        assertFalse(fragment.findPreference<Preference>("personalization_manga_result")!!.isVisible)
        assertFalse(fragment.findPreference<Preference>("personalization_manga_erase")!!.isVisible)
        assertFalse(fragment.findPreference<Preference>("personalization_manga_ocr")!!.isVisible)
        tabs.getTabAt(2)!!.select()
        assertTrue(fragment.findPreference<Preference>("personalization_manga_result")!!.isVisible)
        assertTrue(fragment.findPreference<Preference>("personalization_manga_erase")!!.isVisible)
        assertTrue(fragment.findPreference<Preference>("personalization_manga_ocr")!!.isVisible)
        assertFalse(fragment.findPreference<Preference>("personalization_floating")!!.isVisible)
        assertFalse(fragment.findPreference<Preference>("personalization_game_result")!!.isVisible)
        assertNotNull(fragment.findPreference<Preference>(PpRegionSizeFilterPreferences.KEY_THRESHOLDS))
    }

    @Test
    fun mangaEraseControlsFollowTotalSwitchAndBubblePopDownloadState() {
        val app = RuntimeEnvironment.getApplication()
        val sp = CustomPreference.getInstance(app).getSharedPreferences()
        sp.edit().clear().commit()
        val modelFile = BubblePopModelFiles.getModelFile(app)
        modelFile.parentFile?.mkdirs()
        if (modelFile.exists()) modelFile.delete()

        val controller = launch(EraserFactory.KEY_ERASE_ENABLED)
        val fragment = screen(controller.get())
        val eraseSwitch = fragment.findPreference<SwitchPreference>(EraserFactory.KEY_ERASE_ENABLED)!!
        val modelSwitch = fragment.findPreference<SwitchPreference>(EraserFactory.KEY_BUBBLE_MASK_MODEL)!!
        val downloadPref = fragment.findPreference<Preference>(EraserFactory.KEY_BUBBLE_MASK_MODEL_DOWNLOAD)!!
        val fillModePref = fragment.findPreference<ListPreference>(EraserFactory.KEY_ERASE_MODE)!!

        // 填充方式只有“快速/精细”2 项，无“0”
        assertEquals(listOf("1", "2"), fillModePref.entryValues.map { it.toString() })

        // 默认总开关关闭：模型开关、填充方式、下载提示均不可调整（下载提示隐藏）
        assertFalse(eraseSwitch.isChecked)
        assertFalse(modelSwitch.isEnabled)
        assertFalse(fillModePref.isEnabled)
        assertFalse(downloadPref.isVisible)

        // 开启总开关（模型未下载）：填充方式可用，模型开关置灰 + 下载提示可见
        sp.edit().putBoolean(EraserFactory.KEY_ERASE_ENABLED, true).commit()
        fragment.syncMangaEraseState()
        assertTrue(eraseSwitch.isChecked)
        assertTrue(fillModePref.isEnabled)
        assertFalse(modelSwitch.isEnabled)
        assertFalse(modelSwitch.isChecked)
        assertTrue(downloadPref.isVisible)

        // 模拟 BubblePop 下载完成并回到设置页：模型开关可用，下载提示消失
        modelFile.writeBytes(ByteArray(128) { 1 })
        try {
            fragment.syncMangaEraseState()
            assertTrue(modelSwitch.isEnabled)
            assertFalse(downloadPref.isVisible)

            // 用户开启模型开关后删除模型：UI 重新置灰，但不篡改已保存的 true 偏好
            sp.edit().putBoolean(EraserFactory.KEY_BUBBLE_MASK_MODEL, true).commit()
            fragment.syncMangaEraseState()
            assertTrue(modelSwitch.isChecked)

            modelFile.delete()
            fragment.syncMangaEraseState()
            assertFalse(modelSwitch.isEnabled)
            assertFalse(modelSwitch.isChecked)
            assertTrue("Deleting model must not silently overwrite stored preference to pure algorithm",
                EraserFactory.rawBubbleMaskModelPref(sp))
        } finally {
            modelFile.delete()
        }
    }

    @Test
    fun preferenceDeepLinkSelectsItsMangaSection() {
        val activity = launch(PpRegionSizeFilterPreferences.KEY_THRESHOLDS).get()
        val fragment = screen(activity)
        assertEquals(2, fragment.requireView().findViewById<TabLayout>(R.id.personalization_tabs).selectedTabPosition)
        assertTrue(fragment.findPreference<Preference>("personalization_manga_result")!!.isVisible)
    }

    @Test
    fun activityRecreationPreservesSelectedTabAndSingleSettingsFragment() {
        val controller = launch()
        screen(controller.get()).requireView().findViewById<TabLayout>(R.id.personalization_tabs)
            .getTabAt(0)!!.select()
        controller.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        val restored = screen(controller.get())
        assertEquals(0, restored.requireView().findViewById<TabLayout>(R.id.personalization_tabs).selectedTabPosition)
        assertTrue(restored.findPreference<Preference>("personalization_game_result")!!.isVisible)
        assertFalse(restored.findPreference<Preference>("personalization_floating")!!.isVisible)
    }

    @Test
    fun mangaFontSizePreference_locksWithHintWhenEraseEnabledAndRestoresSavedSizeWhenDisabled() {
        val app = RuntimeEnvironment.getApplication()
        val sp = CustomPreference.getInstance(app).getSharedPreferences()
        sp.edit().clear().commit()
        MangaFontSize.setSize(app, 20f)
        try {
            sp.edit().putBoolean(EraserFactory.KEY_ERASE_ENABLED, true).commit()
            val activity = launch().get()
            val fragment = screen(activity)
            val fontPref = fragment.findPreference<Preference>("manga_font_size")!!
            val textColorPref = fragment.findPreference<Preference>("manga_text_color")!!
            val bgColorPref = fragment.findPreference<Preference>("manga_bg_color")!!
            assertTrue("开启原文擦除后字体大小仍保持可调（作用于未擦除气泡）", fontPref.isEnabled)
            assertEquals(
                app.getString(R.string.manga_font_size_erase_summary_fmt, "20 sp"),
                fontPref.summary.toString(),
            )
            assertEquals(app.getString(R.string.manga_text_color_summary_erase), textColorPref.summary.toString())
            assertEquals(app.getString(R.string.manga_bg_color_summary_erase), bgColorPref.summary.toString())
            assertFalse("不得覆盖用户原本保存的自动/固定偏好", MangaFontSize.isAuto(app))
            assertEquals(20f, MangaFontSize.size(app), 0.01f)

            sp.edit().putBoolean(EraserFactory.KEY_ERASE_ENABLED, false).commit()
            fragment.syncMangaEraseState()
            assertTrue("关闭原文擦除后字体大小应保持可用", fontPref.isEnabled)
            assertEquals("20 sp", fontPref.summary.toString())
            assertEquals(app.getString(R.string.manga_text_color_summary), textColorPref.summary.toString())
            assertEquals(app.getString(R.string.manga_bg_color_summary), bgColorPref.summary.toString())
        } finally {
            sp.edit().clear().commit()
        }
    }

    @Test
    fun mangaEraseEdgePreference_isRemovedFromPersonalizationSettings() {
        val app = RuntimeEnvironment.getApplication()
        val sp = CustomPreference.getInstance(app).getSharedPreferences()
        sp.edit().clear().commit()
        try {
            val activity = launch(EraserFactory.KEY_ERASE_ENABLED).get()
            val fragment = screen(activity)
            assertNull(
                "擦除边缘扩展与羽化已迁入调试模式参数面板，个性化设置页不应再保留该入口",
                fragment.findPreference<Preference>(EraserFactory.KEY_ERASE_EDGE),
            )
            assertNull(
                "已废弃的重叠合并开关不应再出现在个性化设置页",
                fragment.findPreference<Preference>(com.moe.starflow.data.TranslationCacheManager.KEY_OVERLAP_MERGE),
            )
            val bgStylePref = fragment.findPreference<Preference>(com.moe.starflow.manga.config.MangaOverlayBgStyle.KEY_PREF)
            assertNotNull("原始覆盖背景圆角与羽化入口应存在", bgStylePref)
            assertEquals(app.getString(R.string.manga_bg_style_summary_none), bgStylePref!!.summary.toString())
            assertNull(
                "游戏自动翻译检测间隔已改为自适应调度，个性化页不再暴露手动毫秒选项",
                fragment.findPreference<Preference>("pixel_check_interval"),
            )
            assertNotNull(fragment.findPreference<Preference>("pixel_stability_check"))
            assertNotNull(fragment.findPreference<Preference>("pixel_threshold"))
        } finally {
            sp.edit().clear().commit()
        }
    }
}
