package com.moe.starflow.translate

import androidx.preference.PreferenceManager
import com.moe.starflow.llamacpp.LlamaCppModelStore
import com.moe.starflow.manga.config.OcrEngineGroup
import com.moe.starflow.translate.cc.CcPack
import com.moe.starflow.translate.FloatingLanguageCatalog.FloatingMode
import com.moe.starflow.translate.FloatingLanguageCatalog.PickerSpec
import com.moe.starflow.translate.FloatingLanguageCatalog.SwapOutcome
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.OcrEngineManager
import com.moe.starflow.utils.TranslationExecutionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 悬浮窗语言目录的全矩阵：游戏/漫画 × 文本源/文本目标/仅 OCR/图片 ×
 * OCR 组、Hy-MT2、自定义 API、语言表与互换校验。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class FloatingLanguageCatalogTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = CustomPreference.getInstance(app)
    private val sp get() = PreferenceManager.getDefaultSharedPreferences(app)

    @Before
    fun setUp() {
        // Robolectric 可能复用 sandbox：清掉 CustomPreference 的单例，避免持有上一个
        // Application 的 SharedPreferences 实例（否则写入 sp 后这里读不到）。
        CustomPreference::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
        sp.edit().clear().commit()
        TranslationExecutionMode.set(app, TranslationExecutionMode.TRANSLATE)
        OcrEngineManager.setOcrEngineGroup(sp, OcrEngineGroup.PP_OCR_V6)
    }

    @After
    fun tearDown() {
        CustomPreference::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
        sp.edit().clear().commit()
    }

    private fun available(spec: PickerSpec): PickerSpec.Available {
        assertTrue("expected Available, got $spec", spec is PickerSpec.Available)
        return spec as PickerSpec.Available
    }

    private fun enabledMap(spec: PickerSpec.Available): Map<String, Boolean> =
        spec.locales.mapIndexed { index, locale ->
            locale.getOriCode() to (spec.enabled?.getOrNull(index) ?: true)
        }.toMap()

    // ---- 源语言：游戏/漫画 OCR 组 ----

    @Test
    fun gameSource_rtMangaMapsToMlKitGroup() {
        OcrEngineManager.setOcrEngineGroup(sp, OcrEngineGroup.RT_MANGA)
        val spec = available(
            FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.GAME, 1)
        )
        assertEquals(OcrEngineGroup.MLKIT, spec.ocrGroup)
        assertFalse(spec.imageMode)
        assertTrue(enabledMap(spec)["ja"] == true)
        assertTrue("游戏/视频的 RT-MANGA 固定 ML Kit，韩语应可用", enabledMap(spec)["ko"] == true)
    }

    @Test
    fun mangaSource_rtMangaOnlyEnablesJapanese() {
        OcrEngineManager.setOcrEngineGroup(sp, OcrEngineGroup.RT_MANGA)
        val spec = available(
            FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.MANGA, 1)
        )
        assertEquals(OcrEngineGroup.RT_MANGA, spec.ocrGroup)
        assertTrue(enabledMap(spec)["ja"] == true)
        assertFalse("manga-ocr 仅支持日语", enabledMap(spec)["ko"] == true)
    }

    @Test
    fun source_v5_disablesKoreanButEnablesRussian() {
        OcrEngineManager.setOcrEngineGroup(sp, OcrEngineGroup.PP_OCR_V5)
        val spec = available(
            FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.GAME, 1)
        )
        assertTrue(enabledMap(spec)["ko"] == true)
        assertTrue(enabledMap(spec)["ru"] == true)
        assertFalse(enabledMap(spec)["fr"] == true)
    }

    // ---- 文本目标语言 ----

    @Test
    fun textTarget_ocrOnlyIsBlocked() {
        TranslationExecutionMode.set(app, TranslationExecutionMode.OCR_ONLY)
        val spec = FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.GAME, 2)
        assertTrue(spec is PickerSpec.BlockedOcrOnly)
    }

    @Test
    fun textTarget_customTextApiIsBlocked() {
        prefs.setInt("Text_API", Constants.TextApi.CUSTOM_TEXT.id)
        val spec = FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.GAME, 2)
        assertTrue(spec is PickerSpec.BlockedCustomApi)
    }

    @Test
    fun textTarget_defaultTableHasNoDisabledEntries() {
        prefs.setInt("Text_API", Constants.TextApi.BING.id)
        val spec = available(
            FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.MANGA, 2)
        )
        assertNull(spec.ocrGroup)
        assertFalse(spec.imageMode)
        assertTrue(spec.locales.any { it.getOriCode() == "ja" })
        assertTrue("非 Hy-MT2 不应置灰普通目标语言", spec.enabled.orEmpty().all { it })
    }

    @Test
    fun textTarget_hyMt2UsesOfficialWhitelist() {
        prefs.setInt("Text_API", Constants.TextApi.AI.id)
        prefs.setInt("Text_AI", Constants.TextAI.HYMT2.id)
        prefs.setBoolean(LlamaCppModelStore.PREF_ACTIVE_IS_BUILTIN, true)
        val spec = available(
            FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.GAME, 2)
        )
        val enabled = enabledMap(spec)
        assertTrue(enabled["ja"] == true)
        assertFalse("Hy-MT2 不支持瑞典语", enabled["sv"] == true)
    }

    @Test
    fun textTarget_scriptTableAddsZhTwOnlyWhenDownloaded() {
        prefs.setInt("Text_API", Constants.TextApi.AI.id)
        prefs.setInt("Text_AI", Constants.TextAI.NLLB.id)
        org.junit.Assume.assumeTrue("测试环境已有简繁表时跳过", CcPack.missingFiles(app).isNotEmpty())

        val before = available(
            FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.MANGA, 2)
        )
        assertFalse("表未下载时不应伪造 zh-TW", before.locales.any { it.getOriCode() == "zh-TW" })

        val dir = CcPack.dir(app).apply { mkdirs() }
        val created = CcPack.FILES.map { name -> java.io.File(dir, name).apply { writeText("# test\n") } }
        try {
            val after = available(
                FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.MANGA, 2)
            )
            assertTrue("表就绪后应补 zh-TW", after.locales.any { it.getOriCode() == "zh-TW" })
            assertTrue(enabledMap(after)["zh-TW"] == true)
        } finally {
            created.forEach { it.delete() }
        }
    }

    // ---- 图片直传 ----

    @Test
    fun imageCustomPicIsBlocked() {
        TranslationExecutionMode.set(app, TranslationExecutionMode.IMAGE)
        prefs.setInt("Pic_API", Constants.PicApi.CUSTOM_PIC.id)
        val spec = FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.GAME, 1)
        assertTrue(spec is PickerSpec.BlockedCustomApi)
    }

    @Test
    fun imageProviderReturnsLanguageTableWithoutDisabledEntries() {
        TranslationExecutionMode.set(app, TranslationExecutionMode.IMAGE)
        prefs.setInt("Pic_API", Constants.PicApi.BAIDU.id)
        val spec = available(
            FloatingLanguageCatalog.resolvePicker(app, prefs, FloatingMode.MANGA, 2)
        )
        assertTrue(spec.imageMode)
        assertNull("图片模式不置灰", spec.enabled)
        assertNull(spec.ocrGroup)
        assertTrue(spec.locales.any { it.getOriCode() == "ja" })
    }

    // ---- 互换校验 ----

    @Test
    fun swap_sameLanguageIsNoOp() {
        val outcome = FloatingLanguageCatalog.validateSwap(app, prefs, FloatingMode.GAME, "ja", "ja")
        assertTrue(outcome is SwapOutcome.NoOp)
    }

    @Test
    fun swap_ocrOnlyIsBlocked() {
        TranslationExecutionMode.set(app, TranslationExecutionMode.OCR_ONLY)
        val outcome = FloatingLanguageCatalog.validateSwap(app, prefs, FloatingMode.GAME, "ja", "zh")
        assertTrue(outcome is SwapOutcome.Blocked)
    }

    @Test
    fun swap_customTextApiIsBlocked() {
        prefs.setInt("Text_API", Constants.TextApi.CUSTOM_TEXT.id)
        val outcome = FloatingLanguageCatalog.validateSwap(app, prefs, FloatingMode.GAME, "ja", "zh")
        assertTrue(outcome is SwapOutcome.Blocked)
    }

    @Test
    fun swap_customPicApiIsBlocked() {
        TranslationExecutionMode.set(app, TranslationExecutionMode.IMAGE)
        prefs.setInt("Pic_API", Constants.PicApi.CUSTOM_PIC.id)
        val outcome = FloatingLanguageCatalog.validateSwap(app, prefs, FloatingMode.GAME, "ja", "zh")
        assertTrue(outcome is SwapOutcome.Blocked)
    }

    @Test
    fun swap_textPairSupportedByOcrGroupAndModel() {
        prefs.setInt("Text_API", Constants.TextApi.BING.id)
        val outcome = FloatingLanguageCatalog.validateSwap(app, prefs, FloatingMode.GAME, "ja", "zh")
        assertEquals(SwapOutcome.Swapped("zh", "ja"), outcome)
    }

    @Test
    fun swap_targetAsSourceUnsupportedByOcrGroupIsBlocked() {
        OcrEngineManager.setOcrEngineGroup(sp, OcrEngineGroup.PP_OCR_V5)
        prefs.setInt("Text_API", Constants.TextApi.BING.id)
        // fr 不是 V5 的源语言 → 不允许把 fr 换到源语言。
        val outcome = FloatingLanguageCatalog.validateSwap(app, prefs, FloatingMode.GAME, "ja", "fr")
        assertTrue(outcome is SwapOutcome.Blocked)
    }

    @Test
    fun swap_imagePairMustExistInBothImageTables() {
        TranslationExecutionMode.set(app, TranslationExecutionMode.IMAGE)
        prefs.setInt("Pic_API", Constants.PicApi.BAIDU.id)
        assertEquals(
            SwapOutcome.Swapped("zh", "ja"),
            FloatingLanguageCatalog.validateSwap(app, prefs, FloatingMode.GAME, "ja", "zh"),
        )
        // 百度图片语言表没有泰语 → 不能把 th 换到源语言。
        val unsupported = FloatingLanguageCatalog.validateSwap(app, prefs, FloatingMode.MANGA, "ja", "th")
        assertTrue(unsupported is SwapOutcome.Blocked)
    }

    @Test
    fun unsupportedSourceHint_gameDedupesMappedGroups() {
        val hint = FloatingLanguageCatalog.unsupportedSourceHint(app, FloatingMode.GAME, "ja")
        assertTrue(hint.isNotBlank())
        // RT-MANGA 映射成 ML Kit 后与 MLKIT 重复，名称最多出现一次。
        assertEquals(1, hint.split(" / ").count { it.contains("ML Kit", ignoreCase = true) })
    }
}
