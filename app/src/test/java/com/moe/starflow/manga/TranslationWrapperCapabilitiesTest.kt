package com.moe.starflow.manga

import android.graphics.Rect
import androidx.preference.PreferenceManager
import com.moe.starflow.manga.config.MangaPageRequestMode
import com.moe.starflow.manga.config.MangaRequestPolicy
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.translate.LocalHeavyAware
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.cc.ChineseConversionTranslation
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 防止「简繁转换路由器包装器遮蔽底层 AI 引擎能力」事故复发：
 * 1) ChineseConversionTranslation 包裹云端 AI / 本地流式 AI / 机器翻译时，能力属性与真实引擎名必须透明穿透；
 * 2) 被包装的云端 AI 在 WHOLE_PAGE / SPLIT_TWO / PER_BUBBLE 下分别按整页 1 次、分两次、逐气泡发请求并支持逐气泡实时回传；
 * 3) 本地离线模型与机器翻译的多页合并页数恒锁定为 1 页；
 * 4) 被包装的云端 AI 在跨页批量路径中也能正常合并，不会因包装器退化。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranslationWrapperCapabilitiesTest {

    private class FakeCloudAiTranslator : TranslationTextAPI {
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        override val modelName: String get() = "qwen3.8-flash"
        override val supportsNumberedBatch: Boolean get() = true
        override val supportsMultiPageBatch: Boolean get() = true
        override val effectiveEngineName: String get() = "OpenAITranslation"

        override fun getTranslation(
            text: String,
            sourceLanguage: String,
            targetLanguage: String,
            callback: (TranslationResult) -> Unit,
        ) {
            requests += text
            val lines = text.lines().filter { it.isNotBlank() }
            val reply = lines.mapIndexed { idx, line ->
                val clean = line.replaceFirst(Regex("""^\[\d+]\s*"""), "")
                "[${idx + 1}] 译:$clean"
            }.joinToString("\n")
            callback(TranslationResult.Success(reply))
        }

        override fun cancelTranslation() {}
        override fun release() {}
    }

    private class FakeLocalStreamAiTranslator : TranslationTextAPI, LocalHeavyAware {
        override val modelName: String get() = "Hy-MT2-1.8B"
        override val supportsNumberedBatch: Boolean get() = true
        override val prefersSingleBatchStreaming: Boolean get() = true
        override val supportsMultiPageBatch: Boolean get() = false
        override val effectiveEngineName: String get() = "LlamaCppTranslation"
        override fun isLocalHeavyNow(): Boolean = true
        override fun getTranslation(text: String, sourceLanguage: String, targetLanguage: String, callback: (TranslationResult) -> Unit) {}
        override fun cancelTranslation() {}
        override fun release() {}
    }

    private class FakeMachineTranslator : TranslationTextAPI {
        override val effectiveEngineName: String get() = "BingTranslation"
        override fun getTranslation(text: String, sourceLanguage: String, targetLanguage: String, callback: (TranslationResult) -> Unit) {}
        override fun cancelTranslation() {}
        override fun release() {}
    }

    private fun bubble(text: String, top: Int) = BubbleRegion(
        rect = Rect(0, top, 120, top + 40),
        texts = listOf(text),
        fontSize = 22f,
        direction = TextDirection.HORIZONTAL,
    )

    @Test
    fun wrappedCloudAi_preservesBatchCapabilitiesAndSendsSingleBatchRequest() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val sp = PreferenceManager.getDefaultSharedPreferences(app)
        sp.edit()
            .putString("Source_Language", "en")
            .putString("Target_Language", "zh")
            .putInt("Text_API", Constants.TextApi.OPENAI.id)
            .apply()

        val inner = FakeCloudAiTranslator()
        val wrapped = ChineseConversionTranslation(
            context = app,
            prefs = sp,
            preloadedDelegate = inner,
            delegateFactory = { inner },
        )

        assertTrue("包装后必须保留编号批量能力", wrapped.supportsNumberedBatch)
        assertTrue("包装后必须保留跨页合并能力", wrapped.supportsMultiPageBatch)
        assertFalse("云端 AI 不应误判为本地流式引擎", wrapped.prefersSingleBatchStreaming)
        assertEquals("包装后必须透传真实底层引擎名", "OpenAITranslation", wrapped.effectiveEngineName)

        val out = TranslateUtils.translateBubbles(
            translator = wrapped,
            bubbles = (1..5).map { bubble("LINE_$it", it * 50) },
            sourceLang = "en",
            targetLang = "zh",
            prefs = CustomPreference.getInstance(app),
            requestMode = MangaPageRequestMode.WHOLE_PAGE,
        )

        assertEquals("5 个气泡在整页模式下必须合并为 1 次 API 请求", 1, inner.requests.size)
        assertEquals(listOf("译:LINE_1", "译:LINE_2", "译:LINE_3", "译:LINE_4", "译:LINE_5"), out.map { it.translatedText })
    }

    @Test
    fun wrappedLocalAndMachineTranslators_lockMultiPageBatchToOnePage() {
        val app = RuntimeEnvironment.getApplication()
        val sp = PreferenceManager.getDefaultSharedPreferences(app)
        sp.edit()
            .putString("Source_Language", "ja")
            .putString("Target_Language", "zh")
            .apply()
        MangaRequestPolicy.setBatchPages(sp, 5)

        val local = FakeLocalStreamAiTranslator()
        val wrappedLocal = ChineseConversionTranslation(app, sp, preloadedDelegate = local, delegateFactory = { local })
        assertTrue(wrappedLocal.supportsNumberedBatch)
        assertTrue(wrappedLocal.prefersSingleBatchStreaming)
        assertFalse(wrappedLocal.supportsMultiPageBatch)
        assertEquals("LlamaCppTranslation", wrappedLocal.effectiveEngineName)
        assertEquals("本地模型多页合并必须锁定为 1 页", 1, MangaRequestPolicy.effectiveBatchPages(sp, wrappedLocal))

        val mt = FakeMachineTranslator()
        val wrappedMt = ChineseConversionTranslation(app, sp, preloadedDelegate = mt, delegateFactory = { mt })
        assertFalse(wrappedMt.supportsNumberedBatch)
        assertFalse(wrappedMt.supportsMultiPageBatch)
        assertEquals("BingTranslation", wrappedMt.effectiveEngineName)
        assertEquals("机器翻译多页合并必须锁定为 1 页", 1, MangaRequestPolicy.effectiveBatchPages(sp, wrappedMt))

        val cloud = FakeCloudAiTranslator()
        val wrappedCloud = ChineseConversionTranslation(app, sp, preloadedDelegate = cloud, delegateFactory = { cloud })
        assertEquals("云端 AI 必须放行用户设置的 5 页合并", 5, MangaRequestPolicy.effectiveBatchPages(sp, wrappedCloud))
    }

    @Test
    fun wrappedCloudAi_splitTwoAndPerBubbleStreamingBehavior() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val sp = PreferenceManager.getDefaultSharedPreferences(app)
        sp.edit()
            .putString("Source_Language", "en")
            .putString("Target_Language", "zh")
            .putInt("Text_API", Constants.TextApi.OPENAI.id)
            .apply()
        val customPrefs = CustomPreference.getInstance(app)

        // 1) SPLIT_TWO: 4 个气泡分成 2 批并发/分批请求
        val splitInner = FakeCloudAiTranslator()
        val splitWrapped = ChineseConversionTranslation(app, sp, preloadedDelegate = splitInner, delegateFactory = { splitInner })
        val splitOut = TranslateUtils.translateBubbles(
            translator = splitWrapped,
            bubbles = (1..4).map { bubble("S_$it", it * 50) },
            sourceLang = "en",
            targetLang = "zh",
            prefs = customPrefs,
            requestMode = MangaPageRequestMode.SPLIT_TWO,
        )
        assertEquals("分两次请求模式应对 4 个气泡发出 2 次批量请求", 2, splitInner.requests.size)
        assertEquals(listOf("译:S_1", "译:S_2", "译:S_3", "译:S_4"), splitOut.map { it.translatedText })

        // 2) PER_BUBBLE: 3 个气泡逐个请求，且每完成 1 个气泡就实时触发 onPartialBubbles
        val perInner = FakeCloudAiTranslator()
        val perWrapped = ChineseConversionTranslation(app, sp, preloadedDelegate = perInner, delegateFactory = { perInner })
        val partialSnapshots = mutableListOf<Int>()
        val perOut = TranslateUtils.translateBubbles(
            translator = perWrapped,
            bubbles = (1..3).map { bubble("P_$it", it * 50) },
            sourceLang = "en",
            targetLang = "zh",
            prefs = customPrefs,
            requestMode = MangaPageRequestMode.PER_BUBBLE,
            onPartialBubbles = { snapshot ->
                partialSnapshots += snapshot.count { it.translatedText.isNotBlank() }
            },
        )
        assertEquals("单气泡请求模式应对 3 个气泡发出 3 次请求", 3, perInner.requests.size)
        assertTrue(
            "单气泡模式应在全部完成前就开始实时回传增量结果，实际=$partialSnapshots",
            partialSnapshots.size >= 2 &&
                partialSnapshots.first() == 1 &&
                partialSnapshots.last() == 3 &&
                partialSnapshots == partialSnapshots.sorted(),
        )
        assertEquals(listOf("译:P_1", "译:P_2", "译:P_3"), perOut.map { it.translatedText })
    }

    @Test
    fun wrappedCloudAi_globalZhTwPrefs_stillUsesBatchAndStripsPrefixForForeignManga() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val sp = PreferenceManager.getDefaultSharedPreferences(app)
        // 全局语向为繁->简，但漫画本身是英文->简体中文
        sp.edit()
            .putString("Source_Language", "zh-TW")
            .putString("Target_Language", "zh")
            .putInt("Text_API", Constants.TextApi.OPENAI.id)
            .apply()

        val inner = FakeCloudAiTranslator()
        val wrapped = ChineseConversionTranslation(app, sp, preloadedDelegate = inner, delegateFactory = { inner })

        assertTrue("外语漫画语向应穿透底层 AI 的编号批量能力", wrapped.supportsNumberedBatchFor("en", "zh"))
        assertTrue("外语漫画语向应穿透底层 AI 的跨页合并能力", wrapped.supportsMultiPageBatchFor("en", "zh"))

        val singleOut = TranslateUtils.translateBubbles(
            translator = wrapped,
            bubbles = listOf(bubble("The next day, Ivan...", 50)),
            sourceLang = "en",
            targetLang = "zh",
            prefs = CustomPreference.getInstance(app),
            requestMode = MangaPageRequestMode.WHOLE_PAGE,
        )
        assertEquals(listOf("译:The next day, Ivan..."), singleOut.map { it.translatedText })
    }
}
