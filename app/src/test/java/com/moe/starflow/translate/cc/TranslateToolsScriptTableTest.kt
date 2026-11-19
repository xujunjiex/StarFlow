package com.moe.starflow.translate.cc

import android.app.Application
import com.moe.starflow.translate.TranslateTools
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 目标语言表守卫：替换表就绪时必须能选到 `zh-TW`（否则功能对 NLLB/DeepL 用户等于不存在）。
 *
 * NLLB 的语言资源里没有 `zh-TW`，替换表就绪时必须补进去；表没下载时**不能**补
 * （否则 NLLB 会收到不支持的目标语言，报一个看不懂的错）。
 */
@RunWith(RobolectricTestRunner::class)
class TranslateToolsScriptTableTest {

    private lateinit var app: Application
    private lateinit var prefs: CustomPreference

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        prefs = CustomPreference.getInstance(app)
        // 用 NLLB（语言资源里确实没有 zh-TW）作为「缺 zh-TW 的引擎」样本
        prefs.setInt("Text_API", Constants.TextApi.AI.id)
        prefs.setInt("Text_AI", Constants.TextAI.NLLB.id)
        prefs.getSharedPreferences().edit().putBoolean(CcPack.KEY_ENABLED, true).commit()
    }

    @After
    fun tearDown() {
        CcTestFixtures.remove(app)
    }

    private fun targetCodes(): List<String> =
        TranslateTools.getLanguagesList(app, 2, forImage = false).orEmpty()
            .map { it.getOriCode().lowercase() }

    @Test
    fun injectsTraditionalTargetOnlyWhenTableIsReady() {
        CcTestFixtures.remove(app)
        val withoutTable = targetCodes()
        assertFalse("表没下载时不该假装支持 zh-TW：$withoutTable", withoutTable.contains("zh-tw"))

        CcTestFixtures.install(app)
        val withTable = targetCodes()
        assertTrue("表就绪后必须能选到中文（台湾）：$withTable", withTable.contains("zh-tw"))
        assertTrue("简体目标也要在：$withTable", withTable.contains("zh"))
    }

    @Test
    fun switchOffDoesNotInject() {
        CcTestFixtures.install(app)
        prefs.getSharedPreferences().edit().putBoolean(CcPack.KEY_ENABLED, false).commit()
        assertFalse(targetCodes().contains("zh-tw"))
        prefs.getSharedPreferences().edit().putBoolean(CcPack.KEY_ENABLED, true).commit()
    }
}
