package com.moe.starflow.novel.translate

import com.moe.starflow.novel.parser.NovelFontSizeSpan

/**
 * 段落类型。
 *
 * [IMAGE] 是图片占位（HTML 里的 `<img>` 转出的 `📷 [图片]` 标记）；
 * [SKIP] 是不含任何文字/数字码点的非空块（纯标点、符号、分隔符，如 `■`、`……。`、`***`、
 * `---`、`！？`、`ーーー`），按内容判据而不是长度分类。
 *
 * 两者都不参与翻译，但**都必须原样显示**（原文/译文/双语、翻页、滚动、导出）：
 * SKIP 只表示「不送翻译」，不是「不可显示」；图片占位有图时渲染成图、无图时显示占位文本。
 */
enum class NovelParagraphType { TEXT, IMAGE, SKIP }

/**
 * 一个段落。
 *
 * [index] 是切分后的数组下标（每个非空块顺序占 `0..N-1`，含 IMAGE / SKIP 段），
 * **是译文对应的唯一 key**。译文表主键里的 `paraIndex` 就是它。
 */
data class NovelParagraph(
    val index: Int,
    val type: NovelParagraphType,
    val originalText: String,
    /** EPUB CSS font-size ranges, local to [originalText]. */
    val fontSizeSpans: List<NovelFontSizeSpan> = emptyList(),
)
