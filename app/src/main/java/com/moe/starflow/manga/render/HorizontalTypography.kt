package com.moe.starflow.manga.render

/**
 * 横排标点的光学宽度。
 *
 * `。，、` 的字面只占 em 框的**左半边**，右半边是给下一字留的空白。按整字宽排会有两个后果：
 * 行尾标点把整行宽度撑大 0.5em（居中/右对齐时视觉重心偏左），行内标点后出现一块空洞。
 * 参考实现（MTU 横排 `TARGET_PUNCTS` + `punctAlign=half`）把这三种标点压到 0.5 em，字面留在
 * 槽位左半边；断行宽度与绘制步进必须共用同一份规则。
 *
 * ⚠️ 只用于横排。竖排的半格规则在 [VerticalTypography]；`！？：；` 横排不压缩。
 */
internal object HorizontalTypography {

    /** 参考实现的 `TARGET_PUNCTS`。 */
    val COMPRESSED: Set<Char> = setOf('。', '，', '、')

    const val COMPRESSED_RATIO = 0.5f

    fun isCompressed(ch: Char): Boolean = ch in COMPRESSED

    /** 单个字符的横向步进：压缩标点按 0.5 em，其余用字体自然 advance。 */
    fun advance(ch: Char, fontSize: Float, naturalAdvance: Float): Float =
        if (isCompressed(ch)) fontSize * COMPRESSED_RATIO else naturalAdvance

    /**
     * 一行的排版宽度。
     *
     * 不含压缩标点的行仍用整串 [natural]（保留拉丁 kerning/连字）；含压缩标点时才逐字累加。
     */
    fun lineWidth(
        text: String,
        fontSize: Float,
        tracking: Float,
        natural: (String) -> Float
    ): Float {
        if (text.isEmpty()) return 0f
        val glyphs = text.codePointCount(0, text.length)
        val gaps = tracking * (glyphs - 1).coerceAtLeast(0)
        if (text.none(::isCompressed)) return natural(text) + gaps
        var width = 0f
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val count = Character.charCount(cp)
            if (count == 1) {
                width += advance(text[i], fontSize, natural(text.substring(i, i + 1)))
            } else {
                // 代理对整体量宽：拆开量会把 emoji 算成两格。
                width += natural(text.substring(i, i + count))
            }
            i += count
        }
        return width + gaps
    }
}
