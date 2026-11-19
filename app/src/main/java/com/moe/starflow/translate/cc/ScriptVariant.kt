package com.moe.starflow.translate.cc

/**
 * 语言代码属于哪一套汉字。
 *
 * ⚠️ 「繁体」不是一套：台湾、香港、以及「通用繁体」在**字形**和**用词**上都不同
 * （`裡/裏`、`臺/台`、`衛/衞`、`軟體/軟件`、`硬碟/硬盤`），所以这里把台湾/香港单独分出来，
 * 转换链按目标选择附加层（见 [ChineseScriptConverter]）。
 */
enum class ScriptKind {
    /** 简体：`zh` / `zh-CN` / `zh-SG` / `zh-Hans*` */
    SIMPLIFIED,

    /** 台湾繁体：`zh-TW` / `zh-Hant-TW` …（字形 + 用词都用台湾偏好） */
    TRADITIONAL_TW,

    /** 香港繁体：`zh-HK` / `zh-MO` …（OpenCC 只有字形层，没有官方用词包） */
    TRADITIONAL_HK,

    /** 通用繁体：`zh-Hant`（未指明地区） */
    TRADITIONAL,

    /** 其它：`auto`（小说默认源语言）、`ja`、`en` …… 一律不参与简繁转换 */
    OTHER;

    val isTraditional: Boolean
        get() = this == TRADITIONAL_TW || this == TRADITIONAL_HK || this == TRADITIONAL
}

/** 转换方向。 */
enum class ConversionDirection { S2T, T2S }

/**
 * 语向判定的**唯一来源**：只认「一侧简体 / 另一侧繁体」，其余全部返回 null。
 *
 * ⚠️ `auto` 永远不转换：原文可能就是繁体，s2t 会把 `干 → 幹` 这种字改坏用户原文
 * （OpenCC 自己也不做脚本探测，交给调用方声明）。
 */
object ScriptVariant {

    fun kindOf(code: String?): ScriptKind {
        val c = code?.trim()?.lowercase().orEmpty()
        if (c.isEmpty() || c == "auto") return ScriptKind.OTHER
        return when {
            c == "zh" || c == "zh-cn" || c == "zh-sg" || c.startsWith("zh-hans") -> ScriptKind.SIMPLIFIED
            // 先判地区后缀，再落到通用繁体（`zh-hant-tw` / `zh-tw-hant` 都算台湾）
            c.startsWith("zh-tw") || c.endsWith("-tw") -> ScriptKind.TRADITIONAL_TW
            c.startsWith("zh-hk") || c.startsWith("zh-mo") || c.endsWith("-hk") -> ScriptKind.TRADITIONAL_HK
            c.startsWith("zh-hant") -> ScriptKind.TRADITIONAL
            else -> ScriptKind.OTHER
        }
    }

    fun directionOf(source: String?, target: String?): ConversionDirection? {
        val s = kindOf(source)
        val t = kindOf(target)
        return when {
            s == ScriptKind.SIMPLIFIED && t.isTraditional -> ConversionDirection.S2T
            s.isTraditional && t == ScriptKind.SIMPLIFIED -> ConversionDirection.T2S
            else -> null
        }
    }
}
