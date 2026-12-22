package com.moe.starflow.novel.parser

import java.util.Locale
import kotlin.math.abs

/** Extracts the same plain text as [HtmlTextExtractor], while retaining CSS font-size ranges. */
internal object EpubFontSizeExtractor {

    data class ExtractedChapter(
        val text: String,
        val fontSizeSpans: List<NovelFontSizeSpan>,
        val imageSources: List<String>,
    )

    private val blockMarkup = Regex(
        """</?(p|div|h[1-6]|li|tr|blockquote|section|article|dd|dt|pre)\b[^>]*>""",
        RegexOption.IGNORE_CASE,
    )
    private val imageMarkup = Regex("""<(?:img|image)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val linkMarkup = Regex("""<link\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val styleBlock = Regex(
        """<style\b[^>]*>(.*?)</style\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val attribute = Regex("""([\w:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
    private val rule = Regex("""([^{}]+)\{([^{}]*)\}""")
    private val declaration = Regex("""([\w-]+)\s*:\s*([^;]+)""")
    private val cssComment = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
    private val whitespace = Regex("""\s+""")
    private val importantSuffix = Regex("""\s*!important\s*$""", RegexOption.IGNORE_CASE)
    private val simpleTag = Regex("""^[a-zA-Z][\w-]*""")
    private val simpleId = Regex("""#([\w-]+)""")
    private val simpleClass = Regex("""\.([\w-]+)""")
    private val specificityId = Regex("""#[\w-]+""")
    private val specificityClass = Regex("""\.[\w-]+|\[[^]]+]""")
    private val sizeValue = Regex("""^([0-9]*\.?[0-9]+)(px|pt|pc|em|rem|%)?$""")

    private const val RULE_CACHE_CAPACITY = 16

    private data class SimpleSelector(
        val tag: String?,
        val ids: List<String>,
        val classes: List<String>,
        val unsupported: Boolean,
    )

    private data class SelectorPart(val simple: SimpleSelector, val directParent: Boolean)

    private data class FontDeclaration(
        val value: String,
        val important: Boolean,
    )

    private data class RuleTemplate(
        val selector: List<SelectorPart>,
        val specificity: Int,
        val declaration: FontDeclaration,
    )

    private data class CssRule(
        val selector: List<SelectorPart>,
        val specificity: Int,
        val order: Int,
        val declaration: FontDeclaration,
    )

    private class Element(
        val name: String,
        val attrs: Map<String, String>,
        val classes: Set<String>,
        val id: String?,
        val scale: Float,
    )

    private class RuleIndex(
        val hasRules: Boolean,
        val byTag: Map<String, List<CssRule>>,
        val byId: Map<String, List<CssRule>>,
        val byClass: Map<String, List<CssRule>>,
        val universal: List<CssRule>,
    )

    private data class ParsedTag(
        val name: String,
        val closing: Boolean,
        val selfClosing: Boolean,
        val attrs: Map<String, String>,
    )

    private val EMPTY_RULE_INDEX = RuleIndex(false, emptyMap(), emptyMap(), emptyMap(), emptyList())

    /** Bounded, access-ordered LRU; synchronized to keep concurrent chapter loads safe. */
    private val ruleCache = object : LinkedHashMap<String, List<RuleTemplate>>(RULE_CACHE_CAPACITY, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, List<RuleTemplate>>?,
        ): Boolean = size > RULE_CACHE_CAPACITY
    }

    /** Stylesheet hrefs in document order. The caller resolves them relative to the XHTML entry. */
    fun stylesheetHrefs(html: String): List<String> = linkMarkup.findAll(html).mapNotNull { match ->
        val attrs = attrsOf(match.value)
        val rel = attrs["rel"].orEmpty().split(whitespace).any { it.equals("stylesheet", true) }
        val href = attrs["href"]?.trim()?.takeIf(String::isNotEmpty)
        href?.takeIf { rel }
    }.toList()

    fun extract(html: String, stylesheets: List<String>): ChapterText =
        extractChapter(html, stylesheets).let { ChapterText(it.text, it.fontSizeSpans) }

    fun extractChapter(html: String, stylesheets: List<String>): ExtractedChapter {
        // 样式表要看到 CDATA 里的 CSS 原文；正文交给带占位保护的预处理，标签扫描后再还原。
        val styleCleaned = HtmlTextExtractor.stripCommentsAndCdata(html, protectCdata = false)
        val inlineStyles = styleBlock.findAll(styleCleaned).map { it.groupValues[1] }.toList()
        val rules = parseRules(stylesheets + inlineStyles)
        val index = indexRules(rules)
        val source = HtmlTextExtractor.preprocessStripped(
            HtmlTextExtractor.stripCommentsAndCdata(html, protectCdata = true),
        )
        val output = StyledTextBuilder()
        val imageSources = mutableListOf<String>()
        val stack = mutableListOf<Element>()
        var cursor = 0
        while (cursor < source.length) {
            if (source[cursor] != '<') {
                val end = source.indexOf('<', cursor).let { if (it < 0) source.length else it }
                val raw = source.substring(cursor, end)
                output.append(
                    HtmlTextExtractor.decodeEntities(HtmlTextExtractor.restoreCdata(raw)),
                    stack.lastOrNull()?.scale ?: 1f,
                )
                cursor = end
                continue
            }
            val end = source.indexOf('>', cursor + 1)
            if (end < 0) {
                output.append(
                    HtmlTextExtractor.decodeEntities(
                        HtmlTextExtractor.restoreCdata(source.substring(cursor)),
                    ),
                    stack.lastOrNull()?.scale ?: 1f,
                )
                break
            }
            val markup = source.substring(cursor, end + 1)
            val tag = parseTag(markup)
            cursor = end + 1
            if (tag == null) {
                if (markup == "<>") output.append("<>", stack.lastOrNull()?.scale ?: 1f)
                continue
            }
            val name = tag.name
            val closing = tag.closing
            val selfClosing = tag.selfClosing
            val attrs = tag.attrs
            if (imageMarkup.matches(markup)) {
                imageSources.add(HtmlTextExtractor.firstImageSource(markup).orEmpty())
                output.append("\n\n${HtmlTextExtractor.IMAGE_MARK}\n\n", 1f)
                continue
            }
            if (blockMarkup.matches(markup)) {
                output.append("\n\n", 1f)
                continue
            }
            if (closing) {
                val found = stack.indexOfLast { it.name == name }
                if (found >= 0) while (stack.size > found) stack.removeAt(stack.lastIndex)
                continue
            }
            val parentScale = stack.lastOrNull()?.scale ?: 1f
            val classes = parseClasses(attrs["class"])
            val id = attrs["id"]
            val scale = computedScale(name, attrs, id, classes, stack, index, parentScale)
            if (!selfClosing && name !in VOID_TAGS) {
                stack.add(Element(name, attrs, classes, id, scale))
            }
        }
        val chapter = output.finish()
        return ExtractedChapter(chapter.text, chapter.fontSizeSpans, imageSources)
    }

    private fun parseTag(markup: String): ParsedTag? {
        if (markup.length < 3) return null
        var start = 1
        while (start < markup.length - 1 && markup[start].isWhitespace()) start++
        val closing = start < markup.length - 1 && markup[start] == '/'
        if (closing) start++
        val nameStart = start
        while (start < markup.length - 1 && (markup[start].isLetterOrDigit() || markup[start] in "-:_")) start++
        if (start == nameStart) return null
        val name = markup.substring(nameStart, start).lowercase(Locale.ROOT)
        val selfClosing = markup.dropLast(1).trimEnd().endsWith('/')
        return ParsedTag(name, closing, selfClosing, if (closing) emptyMap() else attrsOf(markup))
    }

    private fun attrsOf(markup: String): Map<String, String> = attribute.findAll(markup).associate {
        it.groupValues[1].lowercase(Locale.ROOT) to it.groupValues.drop(2).firstOrNull(String::isNotEmpty).orEmpty()
    }

    private fun parseClasses(raw: String?): Set<String> {
        if (raw.isNullOrEmpty()) return emptySet()
        return raw.split(whitespace).filter(String::isNotEmpty).toSet()
    }

    private fun parseRules(stylesheets: List<String>): List<CssRule> {
        val out = mutableListOf<CssRule>()
        var order = 0
        for (css in stylesheets) {
            for (template in cachedRules(css)) {
                out.add(CssRule(template.selector, template.specificity, order++, template.declaration))
            }
        }
        return out
    }

    private fun cachedRules(css: String): List<RuleTemplate> {
        synchronized(ruleCache) {
            val cached = ruleCache[css]
            if (cached != null) return cached
        }
        val parsed = parseStylesheet(css)
        synchronized(ruleCache) {
            val existing = ruleCache[css]
            if (existing != null) return existing
            ruleCache[css] = parsed
            return parsed
        }
    }

    private fun parseStylesheet(css: String): List<RuleTemplate> {
        val out = mutableListOf<RuleTemplate>()
        val clean = cssComment.replace(css, "")
        for (match in rule.findAll(clean)) {
            val selectors = match.groupValues[1].split(',')
            val font = declaration.findAll(match.groupValues[2]).firstNotNullOfOrNull { d ->
                if (d.groupValues[1].equals("font-size", true)) d.groupValues[2].trim() else null
            } ?: continue
            val important = font.endsWith("!important", true)
            val value = importantSuffix.replace(font, "").trim()
            for (selectorText in selectors) {
                val parsed = parseSelector(selectorText.trim()) ?: continue
                out.add(RuleTemplate(parsed.first, parsed.second, FontDeclaration(value, important)))
            }
        }
        return out
    }

    private fun parseSelector(source: String): Pair<List<SelectorPart>, Int>? {
        if (source.isEmpty() || source.startsWith('@')) return null
        val parts = mutableListOf<SelectorPart>()
        val token = StringBuilder()
        var pendingDirect = false
        var quote: Char? = null
        var bracketDepth = 0
        var specificity = 0
        fun flush() {
            val simple = token.toString().trim()
            if (simple.isNotEmpty()) {
                parts.add(SelectorPart(parseSimpleSelector(simple), if (parts.isEmpty()) false else pendingDirect))
                specificity += specificityOf(simple)
                token.setLength(0)
                pendingDirect = false
            }
        }
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (quote != null) {
                token.append(c)
                if (c == quote) quote = null
            } else when (c) {
                '\'', '"' -> { quote = c; token.append(c) }
                '[' -> { bracketDepth++; token.append(c) }
                ']' -> { bracketDepth--; token.append(c) }
                '>' -> if (bracketDepth == 0) { flush(); pendingDirect = true }
                    else token.append(c)
                else -> if (c.isWhitespace() && bracketDepth == 0) flush() else token.append(c)
            }
            i++
        }
        flush()
        if (parts.isEmpty()) return null
        return parts to specificity
    }

    private fun parseSimpleSelector(selector: String): SimpleSelector {
        val unsupported = selector.contains(':') || selector.contains('[')
        val tag = simpleTag.find(selector)?.value?.lowercase(Locale.ROOT)
        val ids = simpleId.findAll(selector).map { it.groupValues[1] }.toList()
        val classes = simpleClass.findAll(selector).map { it.groupValues[1] }.toList()
        return SimpleSelector(tag, ids, classes, unsupported)
    }

    private fun specificityOf(simple: String): Int {
        val ids = specificityId.findAll(simple).count()
        val classes = specificityClass.findAll(simple).count()
        val tag = simpleTag.containsMatchIn(simple)
        return ids * 100 + classes * 10 + if (tag) 1 else 0
    }

    private fun indexRules(rules: List<CssRule>): RuleIndex {
        if (rules.isEmpty()) return EMPTY_RULE_INDEX
        val byTag = HashMap<String, MutableList<CssRule>>()
        val byId = HashMap<String, MutableList<CssRule>>()
        val byClass = HashMap<String, MutableList<CssRule>>()
        val universal = mutableListOf<CssRule>()
        for (rule in rules) {
            val simple = rule.selector.last().simple
            if (simple.unsupported) continue
            when {
                simple.ids.isNotEmpty() -> byId.getOrPut(simple.ids.first()) { mutableListOf() }.add(rule)
                simple.classes.isNotEmpty() -> byClass.getOrPut(simple.classes.first()) { mutableListOf() }.add(rule)
                simple.tag != null -> byTag.getOrPut(simple.tag) { mutableListOf() }.add(rule)
                else -> universal.add(rule)
            }
        }
        val hasRules = byTag.isNotEmpty() || byId.isNotEmpty() || byClass.isNotEmpty() || universal.isNotEmpty()
        return RuleIndex(hasRules, byTag, byId, byClass, universal)
    }

    private fun computedScale(
        name: String,
        attrs: Map<String, String>,
        id: String?,
        classes: Set<String>,
        ancestors: List<Element>,
        index: RuleIndex,
        parentScale: Float,
    ): Float {
        val inline = attrs["style"]?.let { inlineFontDeclaration(it) }
        if (!index.hasRules && inline == null) return parentScale
        val winner = if (index.hasRules) bestRule(index, ancestors, name, id, classes) else null
        val selected = when {
            inline == null -> winner?.declaration
            winner == null -> inline
            inline.important && !winner.declaration.important -> inline
            winner.declaration.important && !inline.important -> winner.declaration
            else -> inline
        } ?: return parentScale
        var ancestorRoot = 0f
        for (element in ancestors) {
            if (element.name == "html") {
                ancestorRoot = element.scale
                break
            }
        }
        val rootScale = when {
            ancestorRoot > 0f -> ancestorRoot
            name == "html" -> parentScale
            else -> 1f
        }
        val scale = parseSize(selected.value, parentScale, rootScale) ?: return parentScale
        return scale.coerceIn(MIN_SCALE, MAX_SCALE)
    }

    private fun bestRule(
        index: RuleIndex,
        ancestors: List<Element>,
        name: String,
        id: String?,
        classes: Set<String>,
    ): CssRule? {
        var best: CssRule? = null
        fun consider(rule: CssRule) {
            if (!matches(rule.selector, ancestors, name, id, classes)) return
            val current = best
            if (current == null || compareRules(rule, current) > 0) best = rule
        }
        for (rule in index.universal) consider(rule)
        index.byTag[name]?.forEach(::consider)
        if (id != null) index.byId[id]?.forEach(::consider)
        for (className in classes) index.byClass[className]?.forEach(::consider)
        return best
    }

    private fun compareRules(a: CssRule, b: CssRule): Int {
        if (a.declaration.important != b.declaration.important) {
            return if (a.declaration.important) 1 else -1
        }
        if (a.specificity != b.specificity) return a.specificity.compareTo(b.specificity)
        return a.order.compareTo(b.order)
    }

    private fun inlineFontDeclaration(style: String): FontDeclaration? = declaration.findAll(style)
        .firstNotNullOfOrNull { d ->
            if (!d.groupValues[1].equals("font-size", true)) return@firstNotNullOfOrNull null
            val raw = d.groupValues[2].trim()
            FontDeclaration(
                importantSuffix.replace(raw, "").trim(),
                raw.endsWith("!important", true),
            )
        }

    private fun parseSize(value: String, parentScale: Float, rootScale: Float): Float? {
        val v = value.trim().lowercase(Locale.ROOT)
        return when (v) {
            "inherit", "unset" -> parentScale
            "initial", "medium" -> 1f
            "xx-small" -> 0.6f
            "x-small" -> 0.75f
            "small" -> 0.89f
            "large" -> 1.2f
            "x-large" -> 1.5f
            "xx-large" -> 2f
            "smaller" -> parentScale * 0.8f
            "larger" -> parentScale * 1.2f
            else -> {
                val m = sizeValue.matchEntire(v) ?: return null
                val n = m.groupValues[1].toFloatOrNull()?.takeIf { it > 0f } ?: return null
                when (m.groupValues[2]) {
                    "px" -> n / 16f
                    "pt" -> n / 12f
                    "pc" -> n
                    "em" -> n * parentScale
                    "rem" -> n * rootScale
                    "%" -> n / 100f * parentScale
                    else -> n
                }
            }
        }
    }

    private fun matches(
        selector: List<SelectorPart>,
        ancestors: List<Element>,
        name: String,
        id: String?,
        classes: Set<String>,
    ): Boolean {
        val last = selector.last()
        if (!matchesSimple(last.simple, name, id, classes)) return false
        var elementIndex = ancestors.size
        for (partIndex in selector.lastIndex - 1 downTo 0) {
            val part = selector[partIndex + 1]
            if (part.directParent) {
                elementIndex--
                if (elementIndex < 0 || elementIndex >= ancestors.size) return false
                val parent = ancestors[elementIndex]
                if (!matchesSimple(selector[partIndex].simple, parent.name, parent.id, parent.classes)) return false
            } else {
                var found = -1
                for (i in elementIndex - 1 downTo 0) {
                    val candidate = ancestors[i]
                    if (matchesSimple(selector[partIndex].simple, candidate.name, candidate.id, candidate.classes)) {
                        found = i
                        break
                    }
                }
                if (found < 0) return false
                elementIndex = found
            }
        }
        return true
    }

    private fun matchesSimple(
        selector: SimpleSelector,
        name: String,
        id: String?,
        classes: Set<String>,
    ): Boolean {
        if (selector.unsupported) return false
        if (selector.tag != null && selector.tag != name) return false
        if (selector.ids.isNotEmpty()) {
            if (id == null) return false
            for (selectedId in selector.ids) if (selectedId != id) return false
        }
        for (selectedClass in selector.classes) if (selectedClass !in classes) return false
        return true
    }

    private class StyledTextBuilder {
        private val text = StringBuilder()
        private val spans = mutableListOf<NovelFontSizeSpan>()
        private var pendingSpace: Float? = null
        private var afterNewline = false
        private var newlineCount = 0

        fun append(value: String, scale: Float) {
            for (c in value) {
                when {
                    c == ' ' || c == '\t' -> {
                        if (!afterNewline && pendingSpace == null) pendingSpace = scale
                    }
                    c == '\n' -> {
                        pendingSpace = null
                        if (newlineCount < 2) appendChar('\n', 1f)
                        newlineCount++
                        afterNewline = true
                    }
                    else -> {
                        if (!afterNewline) pendingSpace?.let { appendChar(' ', it) }
                        pendingSpace = null
                        afterNewline = false
                        newlineCount = 0
                        appendChar(c, scale)
                    }
                }
            }
        }

        fun finish(): ChapterText {
            if (!afterNewline) pendingSpace?.let { appendChar(' ', it) }
            var start = 0
            var end = text.length
            while (start < end && text[start].isWhitespace()) start++
            while (end > start && text[end - 1].isWhitespace()) end--
            if (start == 0 && end == text.length) return ChapterText(text.toString(), spans.toList())
            val clipped = spans.mapNotNull { span ->
                val from = maxOf(span.start, start)
                val to = minOf(span.end, end)
                if (from >= to) null else NovelFontSizeSpan(from - start, to - start, span.scale)
            }
            return ChapterText(text.substring(start, end), clipped)
        }

        private fun appendChar(char: Char, scale: Float) {
            val start = text.length
            text.append(char)
            if (abs(scale - 1f) <= 0.0001f) return
            val last = spans.lastOrNull()
            if (last != null && last.end == start && abs(last.scale - scale) <= 0.0001f) {
                spans[spans.lastIndex] = last.copy(end = start + 1)
            } else {
                spans.add(NovelFontSizeSpan(start, start + 1, scale))
            }
        }
    }

    private val VOID_TAGS = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr", "image")
    private const val MIN_SCALE = 0.5f
    private const val MAX_SCALE = 3f
}
