package com.moe.starflow.translate

private val THINKING_TAG_NAMES = listOf("think", "thinking", "thought", "reasoning", "redacted_thinking")
private val THINKING_TAG_PATTERN = THINKING_TAG_NAMES.joinToString("|")
private val THINKING_REASONING_PART_TYPES =
    setOf("reasoning", "thinking", "thought", "redacted_thinking")

/**
 * 清洗模型响应中泄漏的思考/推理标签，并过滤流式增量。
 *
 * 只识别思考标签（`think`/`thinking`/`thought`/`reasoning`/`redacted_thinking`），
 * 绝不触碰普通 HTML 或尖括号文本。
 */
object TranslationOutputSanitizer {

    private val PAIRED_TAG_REGEXES = THINKING_TAG_NAMES.map { name ->
        Regex("""<\s*$name\s*>[\s\S]*?<\s*/\s*$name\s*>""", RegexOption.IGNORE_CASE)
    }
    private val CLOSING_TAG_REGEX =
        Regex("""<\s*/\s*(?:$THINKING_TAG_PATTERN)\s*>""", RegexOption.IGNORE_CASE)
    private val OPENING_TAG_REGEX =
        Regex("""<\s*(?:$THINKING_TAG_PATTERN)\s*>""", RegexOption.IGNORE_CASE)

    /** 剥离成对思考块、孤立闭合标签及其前文、未闭合开启标签及其后文。 */
    fun clean(raw: String): String {
        var current = raw
        while (true) {
            var next = current
            for (regex in PAIRED_TAG_REGEXES) {
                next = regex.replace(next, "")
            }
            if (next == current) break
            current = next
        }
        CLOSING_TAG_REGEX.findAll(current).lastOrNull()?.let { match ->
            current = current.substring(match.range.last + 1)
        }
        OPENING_TAG_REGEX.find(current)?.let { match ->
            current = current.substring(0, match.range.first)
        }
        return current.trim()
    }

    fun isReasoningPartType(type: String?): Boolean =
        type?.trim()?.lowercase() in THINKING_REASONING_PART_TYPES

    fun createStreamFilter(): ThinkingStreamFilter = ThinkingStreamFilter()
}

/**
 * 增量流式清洗器：只缓冲可能是思考标签前缀的 `<...` 片段，
 * 思考块内的内容在闭合前不会进入可见输出。
 */
class ThinkingStreamFilter internal constructor() {

    private enum class TagKind { OPEN, CLOSE, INCOMPLETE, DIVERGE }

    private data class TagMatch(val kind: TagKind, val length: Int = 0)

    private val buffer = StringBuilder()
    private val visible = StringBuilder()
    private var insideThink = false
    private var finished = false

    fun feed(delta: String): String {
        if (finished) return visible.toString().trimStart()
        buffer.append(delta)
        drain()
        return visible.toString().trimStart()
    }

    fun finish(): String {
        if (finished) return visible.toString().trim()
        finished = true
        // 未闭合的思考块内容与尾部残缺标签前缀一律丢弃。
        buffer.setLength(0)
        return visible.toString().trim()
    }

    private fun drain() {
        while (buffer.isNotEmpty()) {
            if (insideThink) {
                val lt = buffer.indexOf("<")
                if (lt < 0) {
                    buffer.setLength(0)
                    break
                }
                if (lt > 0) buffer.delete(0, lt)
                val match = classifyTag(buffer)
                when (match.kind) {
                    TagKind.INCOMPLETE -> break
                    TagKind.CLOSE -> {
                        buffer.delete(0, match.length)
                        insideThink = false
                    }
                    TagKind.OPEN -> buffer.delete(0, match.length)
                    TagKind.DIVERGE -> buffer.deleteCharAt(0)
                }
            } else {
                val lt = buffer.indexOf("<")
                if (lt < 0) {
                    visible.append(buffer)
                    buffer.setLength(0)
                    break
                }
                if (lt > 0) {
                    visible.append(buffer, 0, lt)
                    buffer.delete(0, lt)
                }
                val match = classifyTag(buffer)
                when (match.kind) {
                    TagKind.INCOMPLETE -> break
                    TagKind.OPEN -> {
                        buffer.delete(0, match.length)
                        insideThink = true
                    }
                    TagKind.CLOSE -> {
                        // 孤立闭合标签：其前已累计的隐式推理文本全部作废。
                        buffer.delete(0, match.length)
                        visible.setLength(0)
                    }
                    TagKind.DIVERGE -> {
                        visible.append('<')
                        buffer.deleteCharAt(0)
                    }
                }
            }
        }
    }

    private fun classifyTag(text: CharSequence): TagMatch {
        val n = text.length
        var pos = 1
        while (pos < n && text[pos].isWhitespace()) pos++
        var closing = false
        if (pos < n && text[pos] == '/') {
            closing = true
            pos++
            while (pos < n && text[pos].isWhitespace()) pos++
        }
        val nameStart = pos
        while (pos < n && (text[pos].isLetter() || text[pos] == '_')) pos++
        val name = text.substring(nameStart, pos).lowercase()
        if (name.isEmpty()) {
            return if (pos == n) TagMatch(TagKind.INCOMPLETE) else TagMatch(TagKind.DIVERGE)
        }
        if (THINKING_TAG_NAMES.none { it.startsWith(name) }) {
            return TagMatch(TagKind.DIVERGE)
        }
        if (name !in THINKING_TAG_NAMES) {
            return if (pos == n) TagMatch(TagKind.INCOMPLETE) else TagMatch(TagKind.DIVERGE)
        }
        while (pos < n && text[pos].isWhitespace()) pos++
        if (pos == n) return TagMatch(TagKind.INCOMPLETE)
        if (text[pos] != '>') return TagMatch(TagKind.DIVERGE)
        val kind = if (closing) TagKind.CLOSE else TagKind.OPEN
        return TagMatch(kind, pos + 1)
    }
}
