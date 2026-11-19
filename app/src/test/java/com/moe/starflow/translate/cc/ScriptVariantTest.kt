package com.moe.starflow.translate.cc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 语向判定守卫：只认「一侧简体 / 另一侧繁体」，`auto` 与同侧必须为 null。
 *
 * 这些代码来自各引擎的语言表（`res/raw` 下的 `xxx_support_languages.xml`），形态不统一，
 * 所以大小写、`zh-Hant-xx`/`zh-xx-Hant` 两种后缀顺序、以及火山用的 `zh-tw-Hant` 都要覆盖。
 */
class ScriptVariantTest {

    @Test
    fun simplifiedCodes() {
        listOf("zh", "zh-CN", "zh-SG", "zh-Hans", "zh-Hans-CN").forEach {
            assertEquals("$it 应判为简体", ScriptKind.SIMPLIFIED, ScriptVariant.kindOf(it))
        }
    }

    @Test
    fun taiwanCodes() {
        listOf("zh-TW", "zh-tw", "zh-Hant-TW", "zh-TW-Hant", "zh-tw-Hant").forEach {
            assertEquals("$it 应判为台湾繁体", ScriptKind.TRADITIONAL_TW, ScriptVariant.kindOf(it))
        }
    }

    @Test
    fun hongKongCodes() {
        listOf("zh-HK", "zh-hk", "zh-MO", "zh-Hant-HK", "zh-hk-Hant").forEach {
            assertEquals("$it 应判为香港繁体", ScriptKind.TRADITIONAL_HK, ScriptVariant.kindOf(it))
        }
    }

    @Test
    fun genericTraditionalAndOtherCodes() {
        assertEquals(ScriptKind.TRADITIONAL, ScriptVariant.kindOf("zh-Hant"))
        assertEquals(ScriptKind.OTHER, ScriptVariant.kindOf("auto"))
        assertEquals(ScriptKind.OTHER, ScriptVariant.kindOf("ja"))
        assertEquals(ScriptKind.OTHER, ScriptVariant.kindOf("en-US"))
        assertEquals(ScriptKind.OTHER, ScriptVariant.kindOf(null))
        assertEquals(ScriptKind.OTHER, ScriptVariant.kindOf(""))
    }

    @Test
    fun directionOnlyForCrossScriptPairs() {
        assertEquals(ConversionDirection.S2T, ScriptVariant.directionOf("zh", "zh-TW"))
        assertEquals(ConversionDirection.S2T, ScriptVariant.directionOf("zh-Hans", "zh-Hant"))
        assertEquals(ConversionDirection.T2S, ScriptVariant.directionOf("zh-HK", "zh"))
        assertEquals(ConversionDirection.T2S, ScriptVariant.directionOf("zh-TW", "zh-CN"))

        // 同侧 / auto / 非中文：一律不接管
        assertNull(ScriptVariant.directionOf("zh", "zh-CN"))
        assertNull(ScriptVariant.directionOf("zh-TW", "zh-HK"))
        assertNull(ScriptVariant.directionOf("auto", "zh-TW"))
        assertNull(ScriptVariant.directionOf("ja", "zh-TW"))
        assertNull(ScriptVariant.directionOf("zh", "ja"))
    }
}
