package com.moe.starflow.translate.widget

import android.app.AlertDialog
import android.view.LayoutInflater
import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.preference.PreferenceManager
import com.moe.starflow.R
import com.moe.starflow.manga.config.OcrEngineGroup
import com.moe.starflow.translate.FloatingLanguageCatalog.FloatingMode
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.OcrEngineManager
import com.moe.starflow.utils.ThemeManager
import com.moe.starflow.utils.TranslationExecutionMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * [FloatingLanguageMenuController] 交互与弹窗生命周期行为契约：
 * - 自动翻译中点击源/目标/互换全部拦截并降透明度；
 * - 仅 OCR 模式下目标与互换拦截；
 * - 合法互换单次原子写回 prefs 并触发回调；
 * - 在语言选择器中点击置灰语言弹提示框时，不得关闭已打开的选择器；
 * - `dismissSubDialog()` 同时关闭选择器与提示框，防止父菜单销毁后残留窗口。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class FloatingLanguageMenuControllerTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val sp get() = PreferenceManager.getDefaultSharedPreferences(app)
    private val prefs get() = CustomPreference.getInstance(app)

    private fun resetCustomPrefSingleton() {
        CustomPreference::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
    }

    @Before
    fun setUp() {
        resetCustomPrefSingleton()
        sp.edit().clear().commit()
        TranslationExecutionMode.set(app, TranslationExecutionMode.TRANSLATE)
        OcrEngineManager.setOcrEngineGroup(sp, OcrEngineGroup.PP_OCR_V6)
        sp.edit()
            .putString("Source_Language", "ja")
            .putString("Target_Language", "zh")
            .commit()
    }

    @After
    fun tearDown() {
        ShadowDialog.getShownDialogs().forEach { if (it.isShowing) it.dismiss() }
        resetCustomPrefSingleton()
        sp.edit().clear().commit()
    }

    private fun inflateBar(): View =
        LayoutInflater.from(ThemeManager.dialogContext(app))
            .inflate(R.layout.view_floating_menu_lang_bar, null, false)

    @Test
    fun autoTranslating_dimsAllControlsAndBlocksClicks() {
        val root = inflateBar()
        val toasts = mutableListOf<String>()
        var changed = 0
        FloatingLanguageMenuController(
            service = app,
            mode = FloatingMode.GAME,
            rootView = root,
            prefs = prefs,
            isAutoTranslating = { true },
            onToast = { toasts += it },
            onLanguageChanged = { changed++ },
        )

        assertEquals(0.45f, root.findViewById<View>(R.id.floating_lang_source_block).alpha, 0.01f)
        assertEquals(0.45f, root.findViewById<View>(R.id.floating_lang_target_block).alpha, 0.01f)
        assertEquals(0.45f, root.findViewById<View>(R.id.floating_lang_swap).alpha, 0.01f)

        root.findViewById<View>(R.id.floating_lang_source_block).performClick()
        root.findViewById<View>(R.id.floating_lang_target_block).performClick()
        root.findViewById<View>(R.id.floating_lang_swap).performClick()

        assertEquals(3, toasts.size)
        assertEquals(0, changed)
        assertEquals("ja", sp.getString("Source_Language", ""))
        assertEquals("zh", sp.getString("Target_Language", ""))
    }

    @Test
    fun ocrOnlyMode_dimsAndBlocksTargetAndSwap() {
        TranslationExecutionMode.set(app, TranslationExecutionMode.OCR_ONLY)
        val root = inflateBar()
        val toasts = mutableListOf<String>()
        var changed = 0
        FloatingLanguageMenuController(
            service = app,
            mode = FloatingMode.MANGA,
            rootView = root,
            prefs = prefs,
            isAutoTranslating = { false },
            onToast = { toasts += it },
            onLanguageChanged = { changed++ },
        )

        assertEquals(1f, root.findViewById<View>(R.id.floating_lang_source_block).alpha, 0.01f)
        assertEquals(0.45f, root.findViewById<View>(R.id.floating_lang_target_block).alpha, 0.01f)
        assertEquals(0.45f, root.findViewById<View>(R.id.floating_lang_swap).alpha, 0.01f)

        root.findViewById<View>(R.id.floating_lang_target_block).performClick()
        root.findViewById<View>(R.id.floating_lang_swap).performClick()

        assertEquals(2, toasts.size)
        assertEquals(0, changed)
        assertTrue(ShadowDialog.getShownDialogs().none { it.isShowing })
    }

    @Test
    fun validSwap_updatesBothPrefsAndRefreshesBar() {
        val root = inflateBar()
        val toasts = mutableListOf<String>()
        var changed = 0
        FloatingLanguageMenuController(
            service = app,
            mode = FloatingMode.GAME,
            rootView = root,
            prefs = prefs,
            isAutoTranslating = { false },
            onToast = { toasts += it },
            onLanguageChanged = { changed++ },
        )

        root.findViewById<View>(R.id.floating_lang_swap).performClick()

        assertEquals("zh", sp.getString("Source_Language", ""))
        assertEquals("ja", sp.getString("Target_Language", ""))
        assertEquals(1, changed)
        assertEquals(1, toasts.size)
        val srcText = root.findViewById<TextView>(R.id.floating_lang_source_value).text.toString()
        val tgtText = root.findViewById<TextView>(R.id.floating_lang_target_value).text.toString()
        assertTrue(srcText.contains("Chinese", ignoreCase = true))
        assertTrue(tgtText.contains("Japanese", ignoreCase = true))
    }

    @Test
    fun disabledLanguageHint_keepsPickerOpen_andDismissSubDialogClosesBoth() {
        val root = inflateBar()
        val controller = FloatingLanguageMenuController(
            service = app,
            mode = FloatingMode.MANGA,
            rootView = root,
            prefs = prefs,
            isAutoTranslating = { false },
            onToast = {},
            onLanguageChanged = {},
        )

        root.findViewById<View>(R.id.floating_lang_source_block).performClick()
        val picker = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(picker.isShowing)

        val listView = picker.findViewById<ListView>(R.id.languages_list)
        val disabledPos = (0 until listView.adapter.count).first { pos ->
            val v = listView.adapter.getView(pos, null, listView)
            !v.findViewById<TextView>(android.R.id.text1).isEnabled
        }
        listView.performItemClick(
            listView.adapter.getView(disabledPos, null, listView),
            disabledPos,
            listView.adapter.getItemId(disabledPos),
        )

        val hint = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue("点击置灰语言应弹出提示框", hint !== picker && hint.isShowing)
        assertTrue("弹出置灰提示框不得关闭语言选择框", picker.isShowing)

        controller.dismissSubDialog()
        assertFalse("dismissSubDialog 必须关闭提示框", hint.isShowing)
        assertFalse("dismissSubDialog 必须关闭语言选择框", picker.isShowing)
    }
}
