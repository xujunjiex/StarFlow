package com.moe.starflow.translate.widget

import android.view.ContextThemeWrapper
import com.moe.starflow.R
import com.moe.starflow.StarFlowApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = StarFlowApplication::class)
class FloatingMenuModeSwitchTest {

    private fun themedContext() =
        ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Base_Theme_MT)

    @Test
    fun gameMenu_hidesSwitchByDefault_andShowsWhenEnabled() {
        val ctx = themedContext()
        val hidden = Dialogs.menuDialog(
            ctx = ctx,
            isAutoTranslating = false,
            ocrEngineLabel = "PP-OCRv5",
            showModeSwitch = false,
        )
        assertFalse(GameMenuAction.SWITCH_MANGA in hidden.actions)

        val shown = Dialogs.menuDialog(
            ctx = ctx,
            isAutoTranslating = false,
            ocrEngineLabel = "PP-OCRv5",
            showModeSwitch = true,
        )
        assertTrue(GameMenuAction.SWITCH_MANGA in shown.actions)
        val idx = shown.actions.indexOf(GameMenuAction.SWITCH_MANGA)
        assertEquals(ctx.getString(R.string.floating_menu_switch_to_manga), shown.listView.adapter.getItem(idx))
    }

    @Test
    fun mangaMenu_hidesSwitchByDefault_andShowsWhenEnabled() {
        val ctx = themedContext()
        val hidden = Dialogs.mangaMenuDialogSimple(
            ctx = ctx,
            isAutoTranslating = false,
            cropLabel = "Full",
            modelLabel = "PP-OCRv6",
            showModeSwitch = false,
        )
        assertFalse(MangaMenuAction.SWITCH_GAME in hidden.actions)

        val shown = Dialogs.mangaMenuDialogSimple(
            ctx = ctx,
            isAutoTranslating = true,
            cropLabel = "Full",
            modelLabel = "PP-OCRv6",
            showModeSwitch = true,
        )
        assertTrue(MangaMenuAction.SWITCH_GAME in shown.actions)
        val switchIdx = shown.actions.indexOf(MangaMenuAction.SWITCH_GAME)
        assertEquals(ctx.getString(R.string.floating_menu_switch_to_game), shown.listView.adapter.getItem(switchIdx))

        val autoIdx = shown.actions.indexOf(MangaMenuAction.AUTO_TRANSLATE)
        assertEquals(ctx.resources.getStringArray(R.array.manga_menu_items_simple_auto_on)[3], shown.listView.adapter.getItem(autoIdx))
    }
}
