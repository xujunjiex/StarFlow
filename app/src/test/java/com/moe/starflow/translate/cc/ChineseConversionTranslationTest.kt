package com.moe.starflow.translate.cc

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.moe.starflow.translate.TranslationRequest
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 路由器守卫：简繁请求**不创建**翻译引擎；其它语向照旧委托；开关/表缺失时回退。
 *
 * 「不创建引擎」是这整个功能的核心承诺（本地模型几百 MB~GB，创建一次很贵），
 * 所以用「创建计数」而不是「调用计数」来断言。
 */
@RunWith(RobolectricTestRunner::class)
class ChineseConversionTranslationTest {

    private lateinit var app: Application
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        CcTestFixtures.install(app)
        prefs = app.getSharedPreferences("cc-router-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    private class FakeEngine : TranslationTextAPI {
        var calls = 0
        override val modelName: String get() = "FakeEngine"

        override fun getTranslation(
            text: String,
            sourceLanguage: String,
            targetLanguage: String,
            callback: (TranslationResult) -> Unit,
        ) {
            calls++
            callback(TranslationResult.Success("engine:$text"))
        }

        override fun cancelTranslation() {}
        override fun release() {}
    }

    private fun await(
        router: ChineseConversionTranslation,
        text: String,
        source: String,
        target: String,
    ): TranslationResult {
        val latch = CountDownLatch(1)
        var result: TranslationResult? = null
        router.startTranslation(text, source, target, callback = { r ->
            result = r
            latch.countDown()
        })
        assertTrue("回调超时（路由器没回结果）", latch.await(10, TimeUnit.SECONDS))
        return result!!
    }

    @Test
    fun convertiblePairConvertsWithoutCreatingEngine() {
        var created = 0
        val router = ChineseConversionTranslation(app, prefs) {
            created++
            FakeEngine()
        }
        val result = await(router, "头发", "zh", "zh-TW")
        assertEquals("頭髮", (result as TranslationResult.Success).translatedText)
        assertEquals("简繁请求绝不能创建翻译引擎", 0, created)
    }

    @Test
    fun otherPairsDelegateAndCreateEngineLazily() {
        var created = 0
        var engine: FakeEngine? = null
        val router = ChineseConversionTranslation(app, prefs) {
            created++
            FakeEngine().also { engine = it }
        }
        val result = await(router, "こんにちは", "ja", "zh")
        assertEquals("engine:こんにちは", (result as TranslationResult.Success).translatedText)
        assertEquals(1, created)
        assertEquals(1, engine?.calls)

        // 第二次非简繁请求复用同一个委托实例（不重复创建）
        await(router, "ありがとう", "ja", "zh")
        assertEquals(1, created)
        assertEquals(2, engine?.calls)
    }

    @Test
    fun switchOffDelegatesEverything() {
        prefs.edit().putBoolean(CcPack.KEY_ENABLED, false).commit()
        var created = 0
        val router = ChineseConversionTranslation(app, prefs) {
            created++
            FakeEngine()
        }
        val result = await(router, "头发", "zh", "zh-TW")
        assertEquals("engine:头发", (result as TranslationResult.Success).translatedText)
        assertEquals(1, created)
    }

    @Test
    fun missingTableFallsBackToEngine() {
        CcTestFixtures.remove(app)
        var created = 0
        val router = ChineseConversionTranslation(app, prefs) {
            created++
            FakeEngine()
        }
        val result = await(router, "头发", "zh", "zh-TW")
        assertEquals("engine:头发", (result as TranslationResult.Success).translatedText)
        assertEquals("表缺失时必须回退引擎，而不是报错", 1, created)
        CcTestFixtures.install(app)
    }

    @Test
    fun noEngineAndNotConvertibleReportsClearError() {
        val router = ChineseConversionTranslation(app, prefs) { null }
        val result = await(router, "こんにちは", "ja", "zh")
        assertTrue(result is TranslationResult.Error)
        assertTrue(
            "报错要能指路（文案来自 R.string.cc_engine_missing）",
            (result as TranslationResult.Error).error.message?.isNotBlank() == true,
        )
    }

    @Test
    fun modelNameReflectsCurrentRouteOnly() {
        val router = ChineseConversionTranslation(app, prefs) { FakeEngine() }
        // 偏好语向是默认的 ja→zh：显示委托引擎名（还没创建时为空）
        assertEquals("", router.modelName)

        prefs.edit()
            .putString("Source_Language", "zh")
            .putString("Target_Language", "zh-TW")
            .commit()
        assertEquals(app.getString(com.moe.starflow.R.string.cc_pack_name), router.modelName)
    }

    @Test
    fun localHeavyIsReportedPerRequest() {
        // 偏好语向是简繁：转换是毫秒级替换，不该算本地重计算（否则会去抢超分那把锁）
        prefs.edit()
            .putString("Source_Language", "zh")
            .putString("Target_Language", "zh-TW")
            .putInt("Text_API", 0)   // AI
            .putInt("Text_AI", 2)    // LlamaCpp
            .commit()
        val router = ChineseConversionTranslation(app, prefs) { FakeEngine() }
        assertFalse(router.isLocalHeavyNow())

        // 偏好语向是 ja→zh：会委托给本地模型，必须如实上报（占用本地锁 + stall 超时）
        prefs.edit()
            .putString("Source_Language", "ja")
            .putString("Target_Language", "zh")
            .commit()
        assertTrue(router.isLocalHeavyNow())
    }

    @Test
    fun cancelBeforeCallbackDropsResult() {
        val router = ChineseConversionTranslation(app, prefs) { FakeEngine() }
        val latch = CountDownLatch(1)
        var called = false
        val handle: TranslationRequest = router.startTranslation(
            "头发", "zh", "zh-TW",
            callback = {
                called = true
                latch.countDown()
            },
        )
        handle.cancel()
        latch.await(300, TimeUnit.MILLISECONDS)
        assertFalse("取消后不应再回调结果", called)
    }

    @Test
    fun conversionFailureMidFlightFallsBackToDelegateEngine() {
        var created = 0
        val router = ChineseConversionTranslation(app, prefs) {
            created++
            FakeEngine()
        }
        val latch = CountDownLatch(1)
        var result: TranslationResult? = null
        // convertibleNow() 通过后，在异步执行前移走词典夹具，模拟读取/转换失败
        router.startTranslation(
            "头发", "zh", "zh-TW",
            onPhase = {
                CcTestFixtures.remove(app)
            },
            callback = { r ->
                result = r
                latch.countDown()
            },
        )
        assertTrue("回退回调超时", latch.await(10, TimeUnit.SECONDS))
        assertEquals("engine:头发", (result as TranslationResult.Success).translatedText)
        assertEquals("转换失败时必须创建并回退到委托引擎", 1, created)
        CcTestFixtures.install(app)
    }
}
