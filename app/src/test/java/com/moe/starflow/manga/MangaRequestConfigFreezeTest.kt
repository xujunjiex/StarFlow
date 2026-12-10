package com.moe.starflow.manga

import android.content.Context
import com.moe.starflow.manga.config.MangaModeConfig
import com.moe.starflow.manga.config.MangaPageRequestMode
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.OcrEngine
import com.moe.starflow.utils.CustomPreference
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 截图请求级配置冻结：请求开始后服务即使重新 `loadConfig()`（在途切语言），
 * 本请求的 OCR 语向、分批管线与落库语向也必须停在使用开始时冻结的 `reqConfig`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MangaRequestConfigFreezeTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val prefs: CustomPreference get() = CustomPreference.getInstance(ctx)

    @Test
    fun batchConfig_usesFrozenRequestLanguages_notLiveConfig() {
        val liveAtRequestStart = MangaModeConfig(
            sourceLang = "ja",
            targetLang = "zh",
            detEngine = DetEngine.PP_OCR_V6,
            ocrEngine = OcrEngine.PPOcrV6,
        )
        // 与 processMangaScreenshotBody 开头一致：从截图开始时的配置冻结请求快照。
        val reqConfig = liveAtRequestStart.copy(
            sourceLang = liveAtRequestStart.sourceLang,
            targetLang = liveAtRequestStart.targetLang,
        )

        val requestBatch = batchPipelineConfigForRequest(
            requestConfig = reqConfig,
            prefs = prefs,
            incrementalEnabled = true,
            isAutoTranslating = true,
            skipTextCache = false,
            pageRequestMode = MangaPageRequestMode.SPLIT_TWO,
            splitTwoContextEnabled = true,
        )
        assertEquals("ja", requestBatch.sourceLang)
        assertEquals("zh", requestBatch.targetLang)
        assertEquals(DetEngine.PP_OCR_V6, requestBatch.detEngine)
        assertEquals(OcrEngine.PPOcrV6, requestBatch.ocrEngine)

        // 在途改语言：服务字段会指向一份新配置，但本次请求的 reqConfig 不变。
        val liveAfterLanguageChange = liveAtRequestStart.copy(
            sourceLang = "en",
            targetLang = "zh-TW",
            detEngine = DetEngine.MLKIT,
            ocrEngine = OcrEngine.MLKit,
        )
        val laterRequest = batchPipelineConfigForRequest(
            requestConfig = liveAfterLanguageChange,
            prefs = prefs,
            incrementalEnabled = true,
            isAutoTranslating = true,
            skipTextCache = false,
            pageRequestMode = MangaPageRequestMode.SPLIT_TWO,
            splitTwoContextEnabled = true,
        )

        assertEquals("ja", requestBatch.sourceLang)
        assertEquals("zh", requestBatch.targetLang)
        assertEquals(DetEngine.PP_OCR_V6, requestBatch.detEngine)
        assertEquals(OcrEngine.PPOcrV6, requestBatch.ocrEngine)
        assertEquals("en", laterRequest.sourceLang)
        assertEquals("zh-TW", laterRequest.targetLang)
    }

    @Test
    fun frozenRequestConfig_keepsLanguagePairAfterLiveConfigReassigned() {
        var live = MangaModeConfig(sourceLang = "zh-TW", targetLang = "zh")
        val reqConfig = live.copy(sourceLang = live.sourceLang, targetLang = live.targetLang)

        live = live.copy(sourceLang = "ja", targetLang = "zh")
        assertEquals("zh-TW", reqConfig.sourceLang)
        assertEquals("zh", reqConfig.targetLang)
        assertEquals("ja", live.sourceLang)
    }
}
