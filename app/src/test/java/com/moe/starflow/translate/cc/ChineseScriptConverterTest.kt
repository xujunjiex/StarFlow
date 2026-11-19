package com.moe.starflow.translate.cc

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/**
 * 转换链路守卫：词组优先于单字、identity 阻断、台/港变体、双向、失败回退 `null`。
 *
 * 用的是 `app/src/test/resources/cc/` 的迷你夹具（不是上游全量数据），
 * 覆盖的正是最容易写错的那几条语义。
 */
@RunWith(RobolectricTestRunner::class)
class ChineseScriptConverterTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        CcTestFixtures.install(app)
    }

    private fun convert(text: String, source: String, target: String, twWording: Boolean = true): String? =
        ChineseScriptConverter.convert(app, text, source, target, twWording)

    @Test
    fun phraseTableBeatsCharacterTable() {
        // 单字层把「发」映射成「發」，全靠词组表才能得到「頭髮」
        assertEquals("頭髮", convert("头发", "zh", "zh-Hant"))
        assertEquals("出發", convert("出发", "zh", "zh-Hant"))
        assertEquals("乾淨", convert("干净", "zh", "zh-Hant"))
        assertEquals("麪條", convert("面条", "zh", "zh-Hant"))
    }

    @Test
    fun characterTableAppliesToBareCharacters() {
        assertEquals("幹", convert("干", "zh", "zh-Hant"))
    }

    @Test
    fun identityEntriesBlockCharacterLayer() {
        // 词组层命中「一克」，不该继续被单字层改成「一剋」
        assertEquals("一克", convert("一克", "zh", "zh-Hant"))
    }

    @Test
    fun taiwanWordingLayerIsOptional() {
        assertEquals("軟體", convert("软件", "zh", "zh-TW", twWording = true))
        assertEquals("軟件", convert("软件", "zh", "zh-TW", twWording = false))
    }

    @Test
    fun taiwanGlyphLayerOnlyForTaiwanTarget() {
        // 里 → 裏（单字层）→ 台灣字形 裡
        assertEquals("裡", convert("里", "zh", "zh-TW"))
        assertEquals("裏", convert("里", "zh", "zh-Hant"))
    }

    @Test
    fun hongKongGlyphLayerOnlyForHkTarget() {
        assertEquals("衞", convert("卫", "zh", "zh-HK"))
        assertEquals("衛", convert("卫", "zh", "zh-Hant"))
    }

    @Test
    fun traditionalToSimplifiedUsesWordingRevForTaiwanSource() {
        // 台灣用词回退（軟體→軟件）之后才轮到繁→简表，最终得到大陆用词「软件」
        assertEquals("软件", convert("軟體", "zh-TW", "zh"))
        // 同样输入来自香港时不套台湾用词回退，只能按字转换
        assertEquals("软体", convert("軟體", "zh-HK", "zh"))
    }

    @Test
    fun traditionalToSimplifiedPhraseTable() {
        assertEquals("头发", convert("頭髮", "zh-Hant", "zh"))
    }

    @Test
    fun keepsAsciiPunctuationEmojiAndSpaces() {
        assertEquals("Hello, 頭髮! 😀 123", convert("Hello, 头发! 😀 123", "zh", "zh-Hant"))
    }

    @Test
    fun unknownCharactersPassThrough() {
        assertEquals("你好世界", convert("你好世界", "zh", "zh-Hant"))
    }

    @Test
    fun supplementaryPlaneCharactersAreConverted() {
        assertEquals("\uD840\uDC01", convert("\uD840\uDC00", "zh", "zh-Hant"))
    }

    @Test
    fun nonConvertiblePairsReturnNull() {
        assertNull(convert("头发", "auto", "zh-TW"))
        assertNull(convert("头发", "ja", "zh-TW"))
        assertNull(convert("头发", "zh", "zh-CN"))
        assertNull(convert("头发", "zh-TW", "zh-HK"))
    }

    @Test
    fun missingTableFailsOpenWithNull() {
        File(CcPack.dir(app), "STPhrases.txt").delete()
        ChineseScriptConverter.resetCacheForTest()
        // 表缺失 → 返回 null（调用方回退翻译模型），不能抛异常
        assertNull(convert("头发", "zh", "zh-Hant"))
        CcTestFixtures.install(app)
    }

    @Test
    fun longTextStaysLinear() {
        val chunk = "头发出发干净软件面条一克"
        val text = chunk.repeat(1_000) // 约 1.2 万字符
        val started = System.nanoTime()
        val out = convert(text, "zh", "zh-Hant")
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("输出不应为空", !out.isNullOrEmpty())
        assertTrue("1.2 万字符转换耗时异常：${ms}ms", ms < 2_000)
    }
}
