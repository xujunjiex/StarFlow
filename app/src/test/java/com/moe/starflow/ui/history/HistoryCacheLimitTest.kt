package com.moe.starflow.ui.history

import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.moe.starflow.MainActivity
import com.moe.starflow.R
import com.moe.starflow.StarFlowApplication
import com.moe.starflow.data.CacheEntry
import com.moe.starflow.data.HistoryEntity
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.data.TranslationHistoryDatabase
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = StarFlowApplication::class)
class HistoryCacheLimitTest {

    private fun resetDbSingleton() {
        val field = TranslationHistoryDatabase::class.java.getDeclaredField("instance")
        field.isAccessible = true
        runCatching { (field.get(null) as? TranslationHistoryDatabase)?.close() }
        field.set(null, null)
    }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        resetDbSingleton()
        val dbFile = app.getDatabasePath("translation_history.db")
        dbFile?.delete()
        File("${dbFile?.path}-wal").delete()
        File("${dbFile?.path}-shm").delete()
        CustomPreference.getInstance(app).getSharedPreferences().edit().clear().commit()
    }

    @After
    fun tearDown() {
        val app = RuntimeEnvironment.getApplication()
        resetDbSingleton()
        CustomPreference.getInstance(app).getSharedPreferences().edit().clear().commit()
    }

    private fun openHistorySettingsDialog(): AlertDialog {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        activity.findViewById<BottomNavigationView>(R.id.bottomNavigation).selectedItemId = R.id.history_fragment
        shadowOf(Looper.getMainLooper()).idle()

        val settingsBtn = activity.findViewById<ImageButton>(R.id.btn_history_settings)
        assertNotNull(settingsBtn)
        settingsBtn.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("History settings AlertDialog should be shown", dialog)
        return dialog
    }

    private fun collectViews(root: View, out: MutableList<View>) {
        out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectViews(root.getChildAt(i), out)
            }
        }
    }

    private fun findSeekBarAndLabel(dialog: AlertDialog): Pair<SeekBar, TextView> {
        val content = dialog.findViewById<ViewGroup>(android.R.id.content)
        val views = mutableListOf<View>()
        collectViews(content, views)
        val seekBar = views.filterIsInstance<SeekBar>().single()
        val cacheTitlePrefix = dialog.context.getString(R.string.cache_count_title)
        val label = views.filterIsInstance<TextView>()
            .first { it.text?.toString()?.startsWith(cacheTitlePrefix) == true }
        return seekBar to label
    }

    @Test
    fun savedZeroLimit_opensSliderAtZeroWithDisabledLabel_andPreservesZeroOnConfirm() {
        val app = RuntimeEnvironment.getApplication()
        CustomPreference.getInstance(app).setString("translation_cache_count", "0")

        val dialog = openHistorySettingsDialog()
        val (seekBar, label) = findSeekBarAndLabel(dialog)

        assertEquals("Saved 0 limit must position SeekBar at index 0", 0, seekBar.progress)
        val expectedDisabled = "${app.getString(R.string.cache_count_title)}: ${app.getString(R.string.cache_disabled)}"
        assertEquals(expectedDisabled, label.text.toString())

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("0", CustomPreference.getInstance(app).getString("translation_cache_count", "100"))
    }

    @Test
    fun savedTwentyAndFiftyLimits_openSliderAtCorrespondingIndices() {
        val app = RuntimeEnvironment.getApplication()
        CustomPreference.getInstance(app).setString("translation_cache_count", "20")
        val d20 = openHistorySettingsDialog()
        val (sb20, lbl20) = findSeekBarAndLabel(d20)
        assertEquals(1, sb20.progress)
        assertEquals("${app.getString(R.string.cache_count_title)}: 20", lbl20.text.toString())
        d20.dismiss()

        CustomPreference.getInstance(app).setString("translation_cache_count", "50")
        val d50 = openHistorySettingsDialog()
        val (sb50, lbl50) = findSeekBarAndLabel(d50)
        assertEquals(2, sb50.progress)
        assertEquals("${app.getString(R.string.cache_count_title)}: 50", lbl50.text.toString())
        d50.dismiss()
    }

    @Test
    fun invalidSavedLimit_fallsBackToDefaultIndexThree() {
        val app = RuntimeEnvironment.getApplication()
        CustomPreference.getInstance(app).setString("translation_cache_count", "777")

        val dialog = openHistorySettingsDialog()
        val (seekBar, label) = findSeekBarAndLabel(dialog)

        assertEquals(3, seekBar.progress)
        assertEquals("${app.getString(R.string.cache_count_title)}: 100", label.text.toString())
    }

    @Test
    fun refreshGameCache_whenLimitIsZero_doesNotDeletePreExistingHistory() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val cacheManager = TranslationCacheManager(app)
        val prefs = CustomPreference.getInstance(app)

        prefs.setString("translation_cache_count", "100")
        val existingId = cacheManager.saveToCache(
            CacheEntry(
                type = TranslationCacheManager.MODE_GAME,
                sourceText = "Hello",
                translatedText = "你好",
                resultBitmap = null,
                sourceLang = "en",
                targetLang = "zh",
                translatorName = "Test",
                pHash = 0L,
                sessionId = "s1",
                lastSessionId = "s1",
                processingState = HistoryEntity.PROCESS_TRANSLATED,
            )
        )
        assertTrue(existingId > 0L)

        prefs.setString("translation_cache_count", "0")
        val newId = cacheManager.refreshGameCache(
            sourceText = "Hello",
            sourceLang = "en",
            targetLang = "zh",
            newEntry = CacheEntry(
                type = TranslationCacheManager.MODE_GAME,
                sourceText = "Hello",
                translatedText = "您好",
                resultBitmap = null,
                sourceLang = "en",
                targetLang = "zh",
                translatorName = "Test",
                pHash = 0L,
                sessionId = "s2",
                lastSessionId = "s2",
                processingState = HistoryEntity.PROCESS_TRANSLATED,
            )
        )
        assertEquals(0L, newId)
        val history = cacheManager.getHistory(TranslationCacheManager.MODE_GAME)
        assertEquals(1, history.size)
        assertEquals("你好", history.single().translatedText)
    }
}
