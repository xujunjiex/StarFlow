package com.moe.starflow.manga.render
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*
import com.moe.starflow.manga.state.*
import com.moe.starflow.manga.*

import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.config.*
import com.moe.starflow.manga.render.erase.*
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import com.moe.starflow.manga.types.*
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.TextAlign
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector

private const val MAX_RENDER_SCALE = 2f
private const val MAX_ERASE_FONT_EXPANSION = 1.85f

private val FILTER_PAINT = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

/**
 * 叠加层画布的几何 —— **纯函数**，`OverlayCanvasGeometryTest` 钉死。
 *
 * 抽出来是因为这里有一类**只能靠构造保证、又极易写错**的东西：
 * Robolectric 的 Canvas **既不兑现 `canvas.scale()`，也不兑现 `drawBitmap(src, srcRect, dstRect, paint)`
 * 的目标矩形**（见 `manga/CLAUDE.md`）→ "叠加层会不会被放在正确的位置/大小"在单测里**看不到**。
 * 所以把"要不要铺底图 / 叠加层放大多少"变成可断言的数据。
 *
 * 三个量的关系（全部由 `bubbleRects` 的坐标空间推出）：
 * ```
 * 底图宽 bitmapW = 坐标空间宽 spaceW × baseScale        （超分底图：baseScale = 2）
 * 输出宽 outW    = spaceW × renderScale                （阅读器上屏：renderScale = 2）
 * ```
 *
 * @property fillBase 底图要不要按目标矩形铺满输出。
 *   ⚠️ `false` **不等于**"不用缩放叠加层" —— 超分底图那一路
 *   （`baseScale == renderScale`）`outW` 恰好等于底图宽，走的是"直接 copy 底图"分支，
 *   但叠加层**仍然**必须按 [scale] 放大。把这两件事混为一谈，译文就会缩在左上角 1/4 里。
 */
internal data class OverlayCanvasGeometry(
    val spaceW: Int,
    val spaceH: Int,
    val outW: Int,
    val outH: Int,
    /** 叠加层的放大倍率（= 夹取后的 `renderScale`）。**恒要应用**。 */
    val scale: Float,
    /** true = 需要 `drawBitmap` 把底图铺满输出；false = 输出尺寸已等于底图，直接 copy。 */
    val fillBase: Boolean,
)

internal fun solveOverlayCanvas(
    bitmapW: Int,
    bitmapH: Int,
    baseScale: Float,
    renderScale: Float,
): OverlayCanvasGeometry {
    val scale = renderScale.coerceIn(1f, MAX_RENDER_SCALE)
    val base = baseScale.coerceAtLeast(0.01f)
    // 坐标空间（= bubbleRects 的空间）尺寸。底图是 2x 超分图时它就是源图尺寸。
    val spaceW = (bitmapW / base).toInt().coerceAtLeast(1)
    val spaceH = (bitmapH / base).toInt().coerceAtLeast(1)
    val outW = (spaceW * scale).toInt().coerceAtLeast(1)
    val outH = (spaceH * scale).toInt().coerceAtLeast(1)
    return OverlayCanvasGeometry(
        spaceW = spaceW,
        spaceH = spaceH,
        outW = outW,
        outH = outH,
        scale = scale,
        fillBase = outW != bitmapW || outH != bitmapH,
    )
}

/**
 * 阅读器**上屏倍率**：`max(显示倍率, 超分底图倍率)`，夹在 `[1f, MAX_RENDER_SCALE]`。
 *
 * ## 为什么底图倍率必须参与
 * `outW = 坐标空间宽 × renderScale`，而坐标空间宽 = `底图宽 / baseScale`。于是只有当
 * **`renderScale ≥ baseScale`** 时 `outW ≥ 底图宽`；若显示倍率更小（**页图比屏幕宽时它恒为 1**），
 * `outW` 就小于底图宽 → `fillBase = true` → 那张超分底图会被 **`drawBitmap` 重采样压小**，
 * 超分多出来的像素**一个都进不了最终画面**。
 *
 * 2026-10 真机反馈的「超分有记录、两态切换毫无变化」就是这条：
 * ```
 * PDF 页 1650×2146（比 1220px 屏幕宽）→ 显示倍率夹到 1
 * 超分底图 2160×2808（baseScale 1.309）→ outW 却只有 1650 → 底图被压回 1650 → 白超
 * ```
 * 抬到 1.309 之后 `outW == 底图宽`，命中 `fillBase = false` 的"底图 1:1 直接铺"分支，
 * 零重采样；屏幕再整体缩放这张图（一直如此，`ZoomableImageView` 的 `imageMatrix`）。
 *
 * @param displayScale 显示宽 / 页图宽（`[1f, MAX_RENDER_SCALE]` 内）
 * @param baseScale 底图宽 / 页图宽（无超分底图时传 1f）
 */
internal fun readerRenderScale(displayScale: Float, baseScale: Float): Float =
    maxOf(displayScale, baseScale).coerceIn(1f, MAX_RENDER_SCALE)

object OverlayRenderer {

    /**
     * 加载自定义结果字体（`Custom_Result_Font`，文件在 `getExternalFilesDir/font/`）。
     * 无设置/文件缺失/加载失败返回 null（调用方用默认字体）。游戏与漫画模式共用。
     */
    fun loadResultTypeface(context: Context, prefs: CustomPreference): Typeface? {
        val name = prefs.getString("Custom_Result_Font", "")
        if (name.isEmpty()) return null
        return try {
            val file = java.io.File(context.getExternalFilesDir(null), "font/$name")
            if (file.exists()) Typeface.createFromFile(file) else null
        } catch (e: Exception) {
            null
        }
    }

    /** 合并 overlay 的分隔记号：竖排组间 / 横排组间 */
    private const val VERTICAL_SEPARATOR = "◇"
    private const val HORIZONTAL_SEPARATOR = "──"

    /**
     * 自动模式的「长译扩框」：译文比原文长到 [AUTO_EXPAND_TEXT_GROWTH] 倍以上，
     * 或按参考字号量出的自然宽度超过「框宽 × 可容纳行数」时，
     * 把单气泡的绘制区最多放大 [AUTO_EXPAND_RATIO]。
     *
     * 只放大，不缩小；只对单气泡生效（[renderOverlay] 在 `mergeOverlap` 开时跳过），
     * 因此「合并块 = 成员矩形并集」的硬约束不被破坏。短译/装得下的译文原样返回。
     */
    private const val AUTO_EXPAND_RATIO = 1.10f
    private const val AUTO_EXPAND_TEXT_GROWTH = 1.15f

    internal fun expandedAutoRect(
        rect: Rect,
        sourceText: String,
        translatedText: String,
        sourceFontSize: Float,
        trackingRatio: Float,
        measurer: TextMeasurer,
        spaceW: Int,
        spaceH: Int
    ): Rect {
        val source = countTextUnits(sourceText)
        val target = countTextUnits(translatedText)
        if (source <= 0 || target <= 0) return Rect(rect)

        // 参考 calc_horizontal 的面积判据：不仅看字符数，还看真实字形宽度是否超过
        // “框宽 × 可容纳行数”。参考字号来自 OCR 估计，异常时回退 16。
        val referenceFont = sourceFontSize.takeIf { it.isFinite() && it > 0f } ?: 16f
        val maxLines = ((rect.height() / referenceFont).toInt()).coerceAtLeast(1)
        val capacity = rect.width().toFloat() * maxLines
        val previousFontSize = measurer.fontSize
        val naturalWidth = try {
            measurer.fontSize = referenceFont
            measurer.measure(translatedText) +
                trackingRatio.coerceAtLeast(0f) * referenceFont *
                (translatedText.length - 1).coerceAtLeast(0)
        } finally {
            measurer.fontSize = previousFontSize
        }
        val longText = target > source * AUTO_EXPAND_TEXT_GROWTH
        val areaPressure = naturalWidth > capacity * 1.05f
        if (!longText && !areaPressure) return Rect(rect)
        return expandRectBy(rect, AUTO_EXPAND_RATIO, spaceW, spaceH)
    }

    /** 以原中心为中心按 [ratio] 放大，夹在坐标空间内；顶满时返回原矩形。 */
    internal fun expandRectBy(rect: Rect, ratio: Float, spaceW: Int, spaceH: Int): Rect {
        if (rect.width() <= 0 || rect.height() <= 0 || spaceW <= 0 || spaceH <= 0) return Rect(rect)
        val w = (rect.width() * ratio).toInt().coerceAtMost(spaceW).coerceAtLeast(rect.width())
        val h = (rect.height() * ratio).toInt().coerceAtMost(spaceH).coerceAtLeast(rect.height())
        val left = (rect.centerX() - w / 2).coerceIn(0, maxOf(0, spaceW - w))
        val top = (rect.centerY() - h / 2).coerceIn(0, maxOf(0, spaceH - h))
        return Rect(left, top, left + w, top + h)
    }

    private fun countTextUnits(text: String): Int =
        text.count { !it.isWhitespace() && it != '⚡' }

    /** 单气泡的绘制参数（Phase 1 产物） */
    private data class Param(
        val region: TranslatedBubble,
        val displayText: String,
        val fitFontSize: Float,
        val neededRect: Rect,
        val sourceIndex: Int
    )

    /** 一个绘制单元：单气泡，或同方向合并组（多气泡文本用记号连接成一个白块） */
    private data class DrawItem(
        val drawRect: Rect,
        val displayTexts: List<String>,
        val direction: TextDirection,
        val fitFontSize: Float,
        val merged: Boolean,
        val angle: Float = 0f,
        val centerX: Float = -1f,
        val centerY: Float = -1f,
        /** 成员气泡的检测外框（class 0）；为空表示没有气泡框，擦除时回退到文字框外扩。 */
        val balloonRects: List<Rect> = emptyList(),
        val sourceIndices: List<Int> = emptyList()
    )

    fun renderOverlay(
        original: Bitmap,
        regions: List<TranslatedBubble>,
        fontSize: Float = 16f,
        autoFit: Boolean = true,
        textColor: Int = Color.BLACK,
        bgColor: Int = Color.argb(240, 255, 255, 255),
        useOriginalText: Boolean = false,
        verticalDirection: TextDirection? = null,
        fontTypeface: Typeface? = null,
        showCacheMarker: Boolean = false,  // 缓存命中标记开关（⚡，默认关闭）
        align: TextAlign = TextAlign.CENTER,          // 横排对齐（竖排不受影响）
        trackingRatio: Float = LayoutEngine.TRACKING_DEFAULT_RATIO,  // 用户字间距（×字号）
        leadingRatio: Float = LayoutEngine.LEADING_DEFAULT_RATIO,    // 用户行间距（×字号）
        /** 渲染阶段重叠合并开关（个性化页可关，见 OverlayConfig.mergeOverlap）。 */
        mergeOverlap: Boolean = true,
        /**
         * 用户「译文替换表」（漫画翻译结果设置 → 二级面板），**在渲染时套用**。
         *
         * 为什么不是翻译时：译文只存文本，overlay 是后期画上去的 —— 改完规则重新渲染该页即可，
         * 没必要（也不该）逼用户重翻一遍 API。顺带覆盖历史/缓存里的老译文。
         */
        replacementRules: List<com.moe.starflow.manga.config.ReplacementRule> = emptyList(),
        density: Float = 1f,                           // 用于把 MIN_PADDING_DP 换算成 px
        /**
         * 渲染超采样倍率（2026-10，修「低分辨率漫画译文模糊」）。
         *
         * **为什么需要它**：此前输出位图恒等于原图尺寸，气泡白块与译文就按**源分辨率**栅格化；
         * 低分辨率页（如 800px 宽）被 `ZoomableImageView` 拉到屏幕宽（1080）时，
         * **文字是被插值放大的像素** → 糊。而 Canvas 绘制时**字形是按当前 CTM 的有效缩放栅格化的**，
         * 所以只要让文字在"已被放大的坐标系"里落笔，它天然清晰 —— 不需要超分、也不需要放大底图。
         *
         * ⚠️ **默认 1f 是刻意的**：导出 / `MangaViewerActivity` / `HistoryFragment` 不吃屏幕分辨率，
         * 而它们的渲染结果还进 `BitmapLruCache`，放大尺寸纯属白占内存。只有阅读器上屏该传 >1f。
         *
         * ⚠️ 上限 [MAX_RENDER_SCALE]（2f）：倍率是**平方级**的内存代价（×2 = 4 倍像素）。
         */
        renderScale: Float = 1f,
        /**
         * **底图相对「坐标空间」的倍率**（2026-10 v2，超分底图用）。
         *
         * 默认 1f = 底图尺寸**就是**坐标空间（`bubbleRects` 所在的源图空间）。
         * 传 2f 表示：底图是源图的精确 2x（超分底图）→
         * - **坐标空间 = `original.width / baseScale`**（气泡坐标仍按源图解释）
         * - 输出 = 坐标空间 × [renderScale]
         * - 底图铺满输出：`baseScale == renderScale` 时**恰好 1:1 落上去、零重采样**
         *
         * ⚠️ **为什么必须是"精确"的倍率**：超分图的尺寸由 [com.moe.starflow.sr.NcnnSrEngine]
         * 的硬契约保证（`out.width == src.width * 2`，靠补边 + 精确裁剪，不是"大约 2 倍"）。
         * 模型原始输出其实比 2x 少 72px（cunet）/ 32px（swin），直接按同一个倍率去映射会
         * **整体平移**；所以契约必须由引擎兜住，这里才敢用纯缩放。
         */
        baseScale: Float = 1f,
        /**
         * 原文擦除器（**默认 null = 完全保持原行为**）。
         *
         * 选择快速或精细填充；只有完整源图与真实 OCR 成员才允许生成擦除事务。
         * 先提交获准文字 Mask，再绘制可读性背景和译文；拒绝的事务保留原字。
         */
        eraser: com.moe.starflow.manga.render.erase.BubbleEraser? = null,
        eraseContext: EraseRenderContext? = null,
        preserveBaseSize: Boolean = false,
        bubbleMask: BubbleMaskPage? = null,
        /** 自动字号模式下的整体相对倍率（默认 1.0f；超框时按气泡采样底色做柔边虚化外扩）。 */
        fontScale: Float = com.moe.starflow.utils.MangaFontSize.DEFAULT_SCALE
    ): Bitmap {
        val g = when {
            preserveBaseSize && eraseContext != null -> OverlayCanvasGeometry(
                spaceW = eraseContext.source.width,
                spaceH = eraseContext.source.height,
                outW = original.width,
                outH = original.height,
                scale = original.width.toFloat() / eraseContext.source.width.coerceAtLeast(1),
                fillBase = false,
            )
            eraseContext != null && baseScale < 0.999f -> {
                val spaceW = eraseContext.source.width.coerceAtLeast(1)
                val spaceH = eraseContext.source.height.coerceAtLeast(1)
                val effScale = renderScale.coerceIn(0.01f, MAX_RENDER_SCALE)
                val outW = kotlin.math.round(spaceW * effScale).toInt().coerceAtLeast(1)
                val outH = kotlin.math.round(spaceH * effScale).toInt().coerceAtLeast(1)
                OverlayCanvasGeometry(
                    spaceW = spaceW,
                    spaceH = spaceH,
                    outW = outW,
                    outH = outH,
                    scale = effScale,
                    fillBase = outW != original.width || outH != original.height,
                )
            }
            else -> solveOverlayCanvas(original.width, original.height, baseScale, renderScale)
        }

        val result: Bitmap = if (!g.fillBase) {
            // 输出尺寸 == 底图尺寸 → 直接复制（底图 1:1 落上去，零重采样）
            original.copy(Bitmap.Config.ARGB_8888, true)
        } else {
            Bitmap.createBitmap(g.outW, g.outH, Bitmap.Config.ARGB_8888)
        }
        try {
        val canvas = Canvas(result)
        if (g.fillBase) {
            // 底图铺满输出。⚠️ baseScale < renderScale 时这里是放大（底图该多糊还多糊 —— 那是图源决定的）。
            canvas.drawBitmap(
                original, null,
                android.graphics.RectF(0f, 0f, g.outW.toFloat(), g.outH.toFloat()),
                FILTER_PAINT
            )
        }
        // ⚠️ **无条件**按 [OverlayCanvasGeometry.scale] 放大 —— 所有绘制坐标都在**坐标空间**
        // （`bubbleRects` 所在空间），字号/字距/气泡位置靠这一层自动跟着放大。
        //
        // ⚠️ **绝不能把它放进上面的 `if (g.fillBase)` 里**：超分底图那一路恰好是
        // `baseScale == renderScale`（2x 底图 + renderScale 2）→ `outW` 正好等于底图宽 →
        // 走的是"直接 copy 底图"分支，`fillBase = false`。放进 if 里就会漏掉缩放，
        // 叠加层缩在左上角 1/4 区域里（底图铺满整张，译文却只有一半大小、位置全错）。
        canvas.scale(g.scale, g.scale)

        // 竖排方向覆盖：所有竖排气泡（RL 或 LR）统一用当前配置方向，横排保持。
        // 保证历史/缓存命中的气泡（方向可能是旧设置时存的）也按当前设置实时渲染。
        // ⚠️ 与字号模式（自动/非自动）**无关**：覆盖发生在排版之前，两条路径吃的是同一份 direction。
        val effectiveRegions = applyVerticalDirectionOverride(regions, verticalDirection)
        // Phase 3 的绘制度量器；字体/字号由 LayoutEngine 每次设置。
        val textMeasurer = PaintTextMeasurer(Paint().apply { isAntiAlias = true; typeface = fontTypeface })

        // 先行规划擦除计划：每个气泡是否获准擦除决定它走「自动适配气泡」还是「用户固定字号与紧凑块」。
        val precomputedPlan = eraseContext?.precomputedPlan
        val hasPrecomputedPlan = !useOriginalText && eraser != null &&
            precomputedPlan != null &&
            precomputedPlan.sourceWidth == g.spaceW &&
            precomputedPlan.sourceHeight == g.spaceH &&
            precomputedPlan.entries.size == effectiveRegions.size
        val production = hasPrecomputedPlan || (!useOriginalText && eraser != null && eraseContext?.complete == true &&
            eraseContext.source.width == g.spaceW && eraseContext.source.height == g.spaceH &&
            effectiveRegions.any { it.originalGeometry != null })
        val erasePlan=if(hasPrecomputedPlan) {
            precomputedPlan
        } else if(production) {
            val context=eraseContext!!
            val maskSuffix=bubbleMask?.let { "|${it.version}:${it.width}x${it.height}:${it.mask.contentHashCode()}" } ?: ""
            val frameKey=effectiveRegions.joinToString(";") {
                val geo=it.originalGeometry
                "${geo?.source?.frameId}:${geo?.groupId}:${geo?.memberIds}:${!it.failed && it.translatedText.isNotBlank()}"
            }+"|"+ErasePlanCache.POLICY_VERSION+maskSuffix
            val read:(BoundaryRoi)->IntArray={ roi ->
                IntArray(roi.area).also { context.source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
            }
            ErasePlanCache.get(frameKey) ?: (if(bubbleMask!=null) {
                val boundaryPage=BubblePopBoundaryAdapter.build(g.spaceW,g.spaceH,effectiveRegions,bubbleMask,context.check)
                ErasePagePlanner.planFromBoundary(g.spaceW,g.spaceH,effectiveRegions,boundaryPage,read,check=context.check)
            } else {
                ErasePagePlanner.plan(g.spaceW,g.spaceH,effectiveRegions,read,check=context.check)
            }).also { ErasePlanCache.put(frameKey,it) }
        } else null

        // Phase 1: 每气泡的绘制参数（文字、字号、所需矩形）
        val params = effectiveRegions.mapIndexed { sourceIndex, region ->
            // 实际显示的文字：原文模式用 originalText，否则用译文
            // 注意：⚡ 标志只用于翻译进程中的内存缓存命中（isInMemoryCache），数据库反序列化的 bubbles 永远不显示 ⚡
            // ⚠️ 这里跑译文文本规则：① 点串归一化（修复前存进库的 `.\n.\n.` 也要正常显示）
            // ② 用户「译文替换表」。两步都幂等；放在渲染层 = 改完规则**重新渲染即生效，不用重翻**。
            val rawText = if (useOriginalText) {
                region.originalText
            } else if (region.failed) {
                ""
            } else if (region.isInMemoryCache && showCacheMarker) {
                "⚡${region.translatedText}"
            } else {
                region.translatedText
            }
            // ⚠️ 替换表只作用于**译文**：三态切到「原文」时不能把用户规则套在识别原文上
            // （否则用户看到的"原文"是被改过的）。点串归一化两边都做 —— 它只是显示层修复。
            val displayText = if (useOriginalText) {
                TranslationTextRules.normalizeEllipsis(rawText)
            } else {
                TranslationTextRules.process(rawText, replacementRules)
            }
            val regionWillErase = erasePlan?.entries?.getOrNull(sourceIndex)?.accepted == true
            val regionAutoFit = autoFit || regionWillErase
            // 自动模式的字号由 LayoutEngine 在绘制时按最终 drawRect 二分选定，此处不预估。
            // ⚠️ 估计值只服务非自动路径的 calculateCompactRect：它决定 drawRect（收缩贴合 / 扩展），
            // 而自动模式或预计擦除成功的气泡 drawRect 走气泡范围。
            val fitFontSize = if (regionAutoFit) {
                region.fontSize
            } else {
                fontSize
            }
            // 自动模式 / 已擦除气泡：drawRect 用原始气泡；内核按最终区域选最大可容纳字号，不受 OCR 字号限制。
            // 长译或面积超容量时给单气泡多 10% 空间；短译/装得下的译文不动。
            // mergeOverlap 开时跳过 —— 合并块必须严格等于成员矩形并集。
            // 非自动模式（且未擦除）：drawRect 贴合文字（收缩居中/平衡扩展）
            val drawRect = if (regionAutoFit) {
                if (!mergeOverlap && !useOriginalText && displayText.isNotEmpty()) {
                    expandedAutoRect(
                        region.rect,
                        region.originalText,
                        displayText,
                        region.fontSize,
                        trackingRatio,
                        textMeasurer,
                        g.spaceW,
                        g.spaceH
                    )
                } else {
                    region.rect
                }
            } else {
                // 非自动模式：字号由用户定，矩形随文字实际尺寸扩展/收缩（见 calculateCompactRect）
                calculateCompactRect(
                    region.rect, displayText, region.direction, fitFontSize,
                    trackingRatio, leadingRatio, LayoutEngine.MIN_PADDING_DP * density
                )
            }
            Param(region, displayText, fitFontSize, drawRect,sourceIndex)
        }
        // Expansion is layout only. It cannot authorize merging independent source groups.
        val groupOf = if (mergeOverlap) mergeOverlapping(params,erasePlan) else IntArray(params.size) { it }

        // Phase 3: 构建绘制单元。同方向合并组 → 一个大白块 + 记号分隔；异方向/倾斜/字号不一致 → 独立绘制
        val drawItems = mutableListOf<DrawItem>()
        params.indices.groupBy { groupOf[it] }.forEach { (_, ids) ->
            val members = ids.map { params[it] }.filter { it.displayText.isNotEmpty() }
            if (members.isEmpty()) return@forEach
            // ⚠️ 「字号一致」这条只对**非自动**模式成立：那里字号由用户定，差异大时合并会比例失调。
            // 自动模式下（含合并组全体获准擦除）合并块由 LayoutEngine 的一次排版统一决定字号。
            val sameFontOk = autoFit ||
                members.all { erasePlan?.entries?.getOrNull(it.sourceIndex)?.accepted == true } ||
                members.all { kotlin.math.abs(it.fitFontSize - members[0].fitFontSize) < 2f }
            if (members.size == 1) {
                val m = members[0]
                drawItems += DrawItem(
                    m.neededRect, listOf(m.displayText), m.region.direction, m.fitFontSize,
                    merged = false, m.region.angle, m.region.centerX, m.region.centerY,
                    balloonRects = listOfNotNull(m.region.balloonRect), sourceIndices=listOf(m.sourceIndex)
                )
            } else if (members.all { !hasTilt(it.region) } &&
                members.all { it.region.direction == members[0].region.direction } &&
                sameFontOk
            ) {
                // 同方向、无倾斜、字号一致 → 合并为一个白块，组内用记号分隔
                drawItems += buildMergedItem(members)
            } else {
                // 异方向/倾斜/字号差异 → 各自独立绘制（不合并，允许重叠）
                members.forEach { m ->
                    drawItems += DrawItem(
                        m.neededRect, listOf(m.displayText), m.region.direction, m.fitFontSize,
                        merged = false, m.region.angle, m.region.centerX, m.region.centerY,
                        balloonRects = listOfNotNull(m.region.balloonRect), sourceIndices=listOf(m.sourceIndex)
                    )
                }
            }
        }

        if(!production && eraser!=null) {
            val reason=when {
                useOriginalText -> "ORIGINAL_MODE"
                eraseContext==null -> "CONTEXT_MISSING"
                !eraseContext.complete -> "PARTIAL_RESULT"
                eraseContext.source.width!=g.spaceW || eraseContext.source.height!=g.spaceH -> "SOURCE_SIZE_MISMATCH"
                else -> "MISSING_RUNTIME_GEOMETRY"
            }
            LogCollector.d("MangaErase","skip=$reason regions=${effectiveRegions.size} " +
                "geometry=${effectiveRegions.count { it.originalGeometry!=null }} source=${g.spaceW}x${g.spaceH}")
        }
        if(eraser==null || useOriginalText) {
        // 绘制（面积降序，避免小单元被大单元的白块覆盖）
        val bgPaint = Paint().apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        // 看原文时不擦：擦掉原文再显示原文没有意义，也会把用户原图信息抹掉。
        val activeEraser: BubbleEraser? = null
        val minPaddingPx = LayoutEngine.MIN_PADDING_DP * density
        val clampedScale = fontScale.coerceIn(
            com.moe.starflow.utils.MangaFontSize.MIN_SCALE,
            com.moe.starflow.utils.MangaFontSize.MAX_SCALE
        )
        val scaleActive = !useOriginalText && autoFit && kotlin.math.abs(clampedScale - 1f) >= 0.01f
        val sortedItems = drawItems.sortedByDescending { it.drawRect.width().toLong() * it.drawRect.height() }
        val occupiedRects = if (scaleActive) sortedItems.map { Rect(it.drawRect) }.toMutableList() else mutableListOf()
        sortedItems.forEachIndexed { idx, item ->
            val text = if (item.merged) {
                val sep = if (item.direction == TextDirection.HORIZONTAL) HORIZONTAL_SEPARATOR else VERTICAL_SEPARATOR
                item.displayTexts.joinToString(sep)
            } else {
                item.displayTexts[0]
            }
            val effectiveRect: Rect
            val layout: TextLayout
            if (!scaleActive) {
                effectiveRect = item.drawRect
                // 统一排版内核：字号选择 + 断行/分列 + 字距行距分配一次算完，产物保证不越出 drawRect。
                // 自动模式由内核二分选字号；非自动模式字号原样、间距不拉伸（见三态行为矩阵）。
                layout = LayoutEngine.plan(
                    measurer = textMeasurer,
                    text = text,
                    region = Box.from(effectiveRect),
                    direction = item.direction,
                    requestedFontSize = item.fitFontSize,
                    autoFit = autoFit,
                    align = align,
                    trackingRatio = trackingRatio,
                    leadingRatio = leadingRatio,
                    // 绝对内边距：竖排左右、横排上下都留白，文字不贴 overlay 边缘。
                    // 用 px 而非「字号×比例」—— 自动字号会把字缩小，比例边距同步退化成 0。
                    minPaddingPx = minPaddingPx
                )
            } else {
                val baseAutoLayout = LayoutEngine.plan(
                    measurer = textMeasurer,
                    text = text,
                    region = Box.from(item.drawRect),
                    direction = item.direction,
                    requestedFontSize = item.fitFontSize,
                    autoFit = true,
                    align = align,
                    trackingRatio = trackingRatio,
                    leadingRatio = leadingRatio,
                    minPaddingPx = minPaddingPx
                )
                val baseFontSize = baseAutoLayout.fontSize
                val targetSize = (baseFontSize * clampedScale).coerceAtLeast(
                    minOf(baseFontSize, com.moe.starflow.utils.MangaFontSize.MIN_SIZE.toFloat())
                )
                if (targetSize <= baseFontSize + 0.25f) {
                    effectiveRect = item.drawRect
                    layout = LayoutEngine.plan(
                        measurer = textMeasurer,
                        text = text,
                        region = Box.from(effectiveRect),
                        direction = item.direction,
                        requestedFontSize = targetSize,
                        autoFit = false,
                        align = align,
                        trackingRatio = trackingRatio,
                        leadingRatio = leadingRatio,
                        minPaddingPx = minPaddingPx
                    )
                } else {
                    val (expandRect, ceiling) = expandRectForTargetFont(
                        baseRect = item.drawRect,
                        text = text,
                        direction = item.direction,
                        targetFontSize = targetSize,
                        textMeasurer = textMeasurer,
                        align = align,
                        trackingRatio = trackingRatio,
                        leadingRatio = leadingRatio,
                        minPaddingPx = minPaddingPx,
                        obstacles = occupiedRects,
                        ownReservation = occupiedRects[idx],
                        pageW = g.spaceW,
                        pageH = g.spaceH,
                        density = density,
                    )
                    occupiedRects[idx] = expandRect
                    val effectiveSize = minOf(targetSize, ceiling).coerceAtLeast(baseFontSize)
                    effectiveRect = expandRect
                    layout = LayoutEngine.plan(
                        measurer = textMeasurer,
                        text = text,
                        region = Box.from(effectiveRect),
                        direction = item.direction,
                        requestedFontSize = effectiveSize,
                        autoFit = false,
                        align = align,
                        trackingRatio = trackingRatio,
                        leadingRatio = leadingRatio,
                        minPaddingPx = minPaddingPx
                    )
                }
            }

            val erased = activeEraser?.erase(
                result,
                com.moe.starflow.manga.render.erase.EraseRequest(
                    rect = effectiveRect,
                    balloonRects = item.balloonRects,
                    merged = item.merged,
                    angle = item.angle,
                    centerX = item.centerX,
                    centerY = item.centerY
                ),
                g.scale, g.spaceW, g.spaceH
            ) == true

            canvas.save()
            if (kotlin.math.abs(item.angle) > 0.5f) {
                canvas.rotate(item.angle, item.centerX, item.centerY)
            }
            if (!erased) {
                canvas.save()
                canvas.clipRect(effectiveRect)
                // 在气泡框内重新铺一遍底图（白块是**半透明**的，底下这层原画是"透出来"的来源）。
                //
                // ⚠️ **必须映射到「坐标空间」的矩形，不能写 `drawBitmap(original, 0f, 0f, null)`**：
                // 上面已经 `canvas.scale(scale, scale)`，而 `original` 的**像素尺寸**是
                // `坐标空间 × baseScale` —— 直接按 0,0 落笔在超分底图那一路（baseScale = 2）
                // 会画出 2 倍大的图，框内透出的是**放大的左上角裁片**（错位内容）。
                // 映射到 `(0,0,spaceW,spaceH)` 之后，无论 baseScale 是多少都与结果位图逐像素对齐，
                // 也就是"重新铺一层已经在那儿的底图"（baseScale = 1 时与原写法逐像素等价）。
                canvas.drawBitmap(
                    original, null,
                    android.graphics.RectF(0f, 0f, g.spaceW.toFloat(), g.spaceH.toFloat()),
                    null
                )
                canvas.restore()

                canvas.drawRect(effectiveRect, bgPaint)
            }

            canvas.save()
            canvas.clipRect(effectiveRect)
            VerticalTextRenderer.draw(canvas, layout, textColor, fontTypeface)
            canvas.restore()
            canvas.restore()
        }

        } else {
            val check=eraseContext?.check ?: {}
            val plan=erasePlan
            val mode=if(eraser is SolidFillEraser) EraserFactory.MODE_SOLID else EraserFactory.MODE_MASK
            val sorted=drawItems.sortedByDescending { it.drawRect.width().toLong()*it.drawRect.height() }
            fun text(item:DrawItem):String=if(item.merged) item.displayTexts.joinToString(
                if(item.direction==TextDirection.HORIZONTAL) HORIZONTAL_SEPARATOR else VERTICAL_SEPARATOR) else item.displayTexts[0]
            fun layout(item:DrawItem,rect:Rect,itemAutoFit:Boolean)=LayoutEngine.plan(
                textMeasurer,text(item),Box.from(rect),item.direction,
                if(itemAutoFit) item.fitFontSize else fontSize,
                itemAutoFit,align,trackingRatio,leadingRatio,LayoutEngine.MIN_PADDING_DP*density)
            val visible=sorted.flatMap { it.sourceIndices }.toSet()
            val states=Array(effectiveRegions.size) { EraseDisplayState.NOT_ERASED }
            val transactions=plan?.let { EraseTransactions.groups(it,effectiveRegions,sorted.map { item -> item.sourceIndices },check) } ?: emptyList()
            val staged=mutableListOf<Pair<List<Int>,List<EraseTargetPatch>>>()
            val stagedPrecomputed=mutableListOf<List<ErasePlanEntry>>()
            val transactionRefusals=linkedMapOf<String,Int>()
            val refusedGroups=linkedMapOf<Int,String>()
            fun refused(ids:List<Int>,reason:String) {
                transactionRefusals[reason]=(transactionRefusals[reason] ?: 0)+1
                ids.forEach { refusedGroups[it]=reason }
            }
            for(ids in transactions) {
                check()
                if(ids.any { it !in visible || !plan!!.entries[it].accepted }) { refused(ids,"PLAN_OR_INCOMPLETE");continue }
                // A layout conflict falls back to the paragraph anchor. It cannot veto
                // a pixel-proven text Mask; that would leave original ink under translations.
                val allPrecomputed = ids.all {
                    val entry = plan!!.entries[it]
                    entry.hasPrecomputedFill || (entry.precomputedFill != null && entry.precomputedFill.size == entry.roi?.area)
                }
                if (allPrecomputed) {
                    if (ids.any { !EraseTargetMapping.canCommitPrecomputed(plan!!.entries[it], result, g.spaceW, g.spaceH) }) {
                        refused(ids, "TARGET_FILL"); continue
                    }
                    ids.forEach { states[it] = EraseDisplayState.ERASED_NO_BG }
                    stagedPrecomputed += ids.map { plan!!.entries[it] }
                } else {
                    val patches=ids.map {
                        EraseTargetMapping.prepare(
                            plan!!.entries[it],
                            result,
                            g.spaceW,
                            g.spaceH,
                            mode,
                            eraseContext?.edgeConfig ?: EraseEdgeConfig.NONE,
                            check
                        )
                    }
                    if(patches.any { it==null }) { refused(ids,"TARGET_FILL");continue }
                    // 擦除成功的气泡直接保持透明，不再根据对比度叠回半透明 overlay 背景块
                    ids.forEach { states[it]=EraseDisplayState.ERASED_NO_BG }
                    staged += ids to patches.filterNotNull()
                }
            }
            check()
            stagedPrecomputed.forEach { group ->
                group.forEach { EraseTargetMapping.commitPrecomputed(result, it, g.spaceW, g.spaceH, check) }
            }
            staged.forEach { (_,patches) -> patches.forEach { EraseTargetMapping.commit(result,it,check) } }
            val fallback=sorted.map { item -> item.sourceIndices.any { states[it]==EraseDisplayState.NOT_ERASED } }
            val reservations=sorted.map { item ->
                val rects=item.sourceIndices.map { effectiveRegions[it].rect }
                Rect(rects.minOf { it.left },rects.minOf { it.top },rects.maxOf { it.right },rects.maxOf { it.bottom })
            }
            // 已擦除组从源框开始自动适配气泡；未擦除组若用户关闭自动字号则按设定字号与紧凑矩形排版。
            val anchors=sorted.mapIndexed { i,item ->
                if(!fallback[i] || autoFit) Rect(reservations[i])
                else calculateCompactRect(
                    reservations[i],text(item),item.direction,fontSize,
                    trackingRatio,leadingRatio,LayoutEngine.MIN_PADDING_DP*density
                )
            }
            val unowned=effectiveRegions.indices.filter { it !in visible }.map { effectiveRegions[it].rect }
            val deferred=sorted.indices.filter { fallback[it] }.toSet()
            val occupiedAnchors=anchors.mapIndexed { i,rect -> sorted[i].let {
                BubbleLayoutAllocation.rotatedBounds(rect,it.angle,it.centerX,it.centerY)
            } }
            val ranked=sorted.mapIndexed { i,item ->
                val itemAutoFit=!fallback[i] || autoFit
                if(fallback[i] || !itemAutoFit || item.merged || kotlin.math.abs(item.angle)>.5f || item.sourceIndices.size!=1) emptyList()
                else {
                    val entry=plan?.entries?.get(item.sourceIndices.single())
                    val candidates=if(entry?.accepted==true && !entry.unframed) entry.layoutCandidates else emptyList()
                    val baseline=layout(item,anchors[i],true)
                    val members=effectiveRegions[item.sourceIndices.single()].originalGeometry?.takeIf { it.isReliable }?.members.orEmpty()
                    val centers=if(members.isNotEmpty()) {
                        members.map { member -> member.points.let { p ->
                            android.graphics.PointF((p[0]+p[2]+p[4]+p[6])/4f,(p[1]+p[3]+p[5]+p[7])/4f)
                        } }
                    } else {
                        listOf(android.graphics.PointF(anchors[i].exactCenterX(),anchors[i].exactCenterY()))
                    }
                    BubbleLayoutAllocation.localCandidates(candidates.map { Rect(it.left,it.top,it.right,it.bottom) },
                        BubbleLayoutAllocation.obstaclesFor(i,occupiedAnchors,reservations,unowned,deferred),centers)
                        .map { it to layout(item,it,true) }
                        .filter { !it.second.isEmpty && it.second.fontSize>=maxOf(8f,baseline.fontSize*.85f) }
                        .sortedWith(compareByDescending<Pair<Rect,TextLayout>> { it.second.fontSize }.thenByDescending { it.first.width()*it.first.height() })
                        .map { it.first }
                }
            }
            val allocated=BubbleLayoutAllocation.choose(anchors,ranked,reservations,
                unowned,deferred=deferred) { i,rect ->
                val item=sorted[i]
                BubbleLayoutAllocation.rotatedBounds(rect,item.angle,item.centerX,item.centerY)
            }
            val plannedRects=allocated.mapIndexed { i,rect -> rect ?: anchors[i] }
            val liveObstacles=(reservations + unowned).toMutableList()
            val clampedScale = fontScale.coerceIn(
                com.moe.starflow.utils.MangaFontSize.MIN_SCALE,
                com.moe.starflow.utils.MangaFontSize.MAX_SCALE
            )
            data class PlannedErasedItem(
                val drawRect: Rect,
                val layout: TextLayout,
                val haloColor: Int?,
            )
            val minPaddingPx = LayoutEngine.MIN_PADDING_DP * density
            val resolved=sorted.mapIndexed { i,item ->
                val baseRect = plannedRects[i]
                if (fallback[i]) {
                    if (!autoFit || kotlin.math.abs(clampedScale - 1f) < 0.01f) {
                        PlannedErasedItem(baseRect, layout(item, baseRect, autoFit), null)
                    } else {
                        val baseAutoLayout = layout(item, baseRect, true)
                        val baseFontSize = baseAutoLayout.fontSize
                        val targetSize = (baseFontSize * clampedScale).coerceAtLeast(
                            minOf(baseFontSize, com.moe.starflow.utils.MangaFontSize.MIN_SIZE.toFloat())
                        )
                        if (targetSize <= baseFontSize + 0.25f) {
                            val fitLayout = LayoutEngine.plan(
                                textMeasurer, text(item), Box.from(baseRect), item.direction,
                                targetSize, false, align, trackingRatio, leadingRatio, minPaddingPx
                            )
                            PlannedErasedItem(baseRect, fitLayout, null)
                        } else {
                            val (expandRect, ceiling) = expandRectForTargetFont(
                                baseRect = baseRect,
                                text = text(item),
                                direction = item.direction,
                                targetFontSize = targetSize,
                                textMeasurer = textMeasurer,
                                align = align,
                                trackingRatio = trackingRatio,
                                leadingRatio = leadingRatio,
                                minPaddingPx = minPaddingPx,
                                obstacles = liveObstacles,
                                ownReservation = liveObstacles[i],
                                pageW = g.spaceW,
                                pageH = g.spaceH,
                                density = density,
                            )
                            liveObstacles[i] = expandRect
                            val effectiveSize = minOf(targetSize, ceiling).coerceAtLeast(baseFontSize)
                            val fitLayout = LayoutEngine.plan(
                                textMeasurer, text(item), Box.from(expandRect), item.direction,
                                effectiveSize, false, align, trackingRatio, leadingRatio, minPaddingPx
                            )
                            PlannedErasedItem(expandRect, fitLayout, null)
                        }
                    }
                } else {
                    val baseAutoLayout = layout(item, baseRect, true)
                    val baseFontSize = baseAutoLayout.fontSize
                    val targetSize = if (autoFit) {
                        if (kotlin.math.abs(clampedScale - 1f) < 0.01f) null
                        else (baseFontSize * clampedScale).coerceAtLeast(
                            minOf(baseFontSize, com.moe.starflow.utils.MangaFontSize.MIN_SIZE.toFloat())
                        )
                    } else {
                        fontSize
                    }
                    if (targetSize == null) {
                        PlannedErasedItem(baseRect, baseAutoLayout, null)
                    } else if (targetSize <= baseFontSize + 0.25f) {
                        val fitLayout = LayoutEngine.plan(
                            textMeasurer, text(item), Box.from(baseRect), item.direction,
                            targetSize, false, align, trackingRatio, leadingRatio, minPaddingPx
                        )
                        PlannedErasedItem(baseRect, fitLayout, null)
                    } else {
                        val (expandRect, ceiling) = expandRectForTargetFont(
                            baseRect = baseRect,
                            text = text(item),
                            direction = item.direction,
                            targetFontSize = targetSize,
                            textMeasurer = textMeasurer,
                            align = align,
                            trackingRatio = trackingRatio,
                            leadingRatio = leadingRatio,
                            minPaddingPx = minPaddingPx,
                            obstacles = liveObstacles,
                            ownReservation = liveObstacles[i],
                            pageW = g.spaceW,
                            pageH = g.spaceH,
                            density = density,
                        )
                        liveObstacles[i] = expandRect
                        val effectiveSize = minOf(targetSize, ceiling).coerceAtLeast(baseFontSize)
                        val fitLayout = LayoutEngine.plan(
                            textMeasurer, text(item), Box.from(expandRect), item.direction,
                            effectiveSize, false, align, trackingRatio, leadingRatio, minPaddingPx
                        )
                        val expandedOutside = expandRect.left < baseRect.left || expandRect.top < baseRect.top ||
                            expandRect.right > baseRect.right || expandRect.bottom > baseRect.bottom
                        val haloColor = if (expandedOutside) {
                            val bgs = item.sourceIndices.mapNotNull { idx ->
                                plan?.entries?.getOrNull(idx)?.backgroundColor?.takeIf { (it ushr 24) != 0 }
                            }.ifEmpty {
                                sampleResultColors(result, baseRect, item.angle, item.centerX, item.centerY, g.spaceW, g.spaceH)
                            }
                            val rawBg = bgs.firstOrNull() ?: bgColor
                            Color.argb(242, Color.red(rawBg), Color.green(rawBg), Color.blue(rawBg))
                        } else null
                        PlannedErasedItem(expandRect, fitLayout, haloColor)
                    }
                }
            }
            val finalRects = resolved.map { it.drawRect }
            val layouts = resolved.map { it.layout }
            val desired=sorted.mapIndexed { i,item -> BubbleLayoutAllocation.rotatedBounds(finalRects[i],item.angle,item.centerX,item.centerY) }
            LogCollector.d("MangaErase","mode=$mode regions=${effectiveRegions.size} " +
                "geometry=${effectiveRegions.count { it.originalGeometry!=null }} accepted=${plan?.entries?.count { it.accepted } ?: 0} " +
                "committed=${states.count { it!=EraseDisplayState.NOT_ERASED }} transactions=${staged.size + stagedPrecomputed.size}/${transactions.size} " +
                "covered=${visible.count { states[it]==EraseDisplayState.NOT_ERASED }} " +
                "coverCollisions=${desired.indices.sumOf { i -> (i+1 until desired.size).count { j -> Rect.intersects(desired[i],desired[j]) } }} " +
                "plan=${plan?.entries?.groupingBy { it.reason.name }?.eachCount() ?: emptyMap<String,Int>()} refused=$transactionRefusals refusedGroups=$refusedGroups " +
                "pixels=${plan?.boundaryPage?.analyzedPixels ?: 0}")
            // 擦除成功的气泡保持透明并按填充底色自动选高对比黑/白字；仅未擦除气泡使用用户设置的文字色与背景块。
            val bgPaint=Paint().apply { color=bgColor;style=Paint.Style.FILL }
            // One winding fill for the union: intersecting source members and translated layouts
            // must not compound the configured alpha. This path belongs only to this render.
            val background=Path().apply { fillType=Path.FillType.WINDING }
            var hasFallback=false
            sorted.forEachIndexed { i,item ->
                check()
                if(fallback[i]) {
                    hasFallback=true
                    TranslationCover.sourceRects(effectiveRegions,item.sourceIndices,g.spaceW,g.spaceH)
                        .forEach { background.addRect(it.left.toFloat(),it.top.toFloat(),it.right.toFloat(),it.bottom.toFloat(),Path.Direction.CW) }
                    val rect=finalRects[i]
                    val layoutBackground=Path().apply { addRect(rect.left.toFloat(),rect.top.toFloat(),
                        rect.right.toFloat(),rect.bottom.toFloat(),Path.Direction.CW) }
                    val transform=Matrix().apply {
                        if(kotlin.math.abs(item.angle)>.5f)setRotate(item.angle,item.centerX,item.centerY)
                    }
                    background.addPath(layoutBackground,transform)
                }
            }
            if(hasFallback) canvas.drawPath(background,bgPaint)
            // 超框放大的已擦除气泡：在所有文字绘制之前，先用该气泡采样底色画高斯柔边虚化托底。
            sorted.forEachIndexed { i, item ->
                check()
                val haloColor = resolved[i].haloColor ?: return@forEachIndexed
                val rect = finalRects[i]
                val effectiveSize = layouts[i].fontSize.coerceAtLeast(8f)
                val blurR = (effectiveSize * 0.35f).coerceIn(5f * density, 14f * density)
                val cornerR = (effectiveSize * 0.55f).coerceIn(8f * density, 24f * density)
                val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = haloColor
                    style = Paint.Style.FILL
                    maskFilter = android.graphics.BlurMaskFilter(blurR, android.graphics.BlurMaskFilter.Blur.NORMAL)
                }
                val padF = blurR * 0.35f
                val haloRect = android.graphics.RectF(
                    (rect.left - padF).coerceAtLeast(0f),
                    (rect.top - padF).coerceAtLeast(0f),
                    (rect.right + padF).coerceAtMost(g.spaceW.toFloat()),
                    (rect.bottom + padF).coerceAtMost(g.spaceH.toFloat()),
                )
                canvas.save()
                if (kotlin.math.abs(item.angle) > 0.5f) canvas.rotate(item.angle, item.centerX, item.centerY)
                canvas.drawRoundRect(haloRect, cornerR, cornerR, haloPaint)
                canvas.restore()
            }
            sorted.forEachIndexed { i,item ->
                check();canvas.save()
                if(kotlin.math.abs(item.angle)>.5f)canvas.rotate(item.angle,item.centerX,item.centerY)
                canvas.clipRect(finalRects[i])
                val drawTextColor = if (fallback[i]) {
                    textColor
                } else {
                    val halo = resolved[i].haloColor
                    val bgs = if (halo != null) {
                        listOf(halo)
                    } else {
                        item.sourceIndices.mapNotNull { idx ->
                            plan?.entries?.getOrNull(idx)?.backgroundColor?.takeIf { (it ushr 24) != 0 }
                        }.ifEmpty {
                            sampleResultColors(result, finalRects[i], item.angle, item.centerX, item.centerY, g.spaceW, g.spaceH)
                        }
                    }
                    EraseReadability.autoTextColor(bgs)
                }
                VerticalTextRenderer.draw(canvas,layouts[i],drawTextColor,fontTypeface)
                canvas.restore()
            }
        }

        return result
        } catch(error:Throwable) {
            result.recycle()
            throw error
        }
    }

    private fun hasTilt(region: TranslatedBubble): Boolean = kotlin.math.abs(region.angle) > 0.5f

    /**
     * 渲染时的**竖排方向覆盖**（纯函数，供 [renderOverlay] 与单测共用）：
     * 所有竖排气泡（RL/LR）统一改成 [direction]；横排原样保留；[direction] 为 null = 不改。
     *
     * 语义边界（两条都别动）：
     * - **只改写竖排**：横排的列序语义是"上→下、左→右"，被改成 RL/LR 会把送进翻译/显示的顺序弄错。
     * - **与字号模式无关**：覆盖只改 `direction` 字段，自动/非自动字号吃的是同一份结果 ——
     *   「自动字号关闭时设置失效」那类问题只可能出在排版/绘制入口，不会出在这里。
     */
    internal fun applyVerticalDirectionOverride(
        regions: List<TranslatedBubble>,
        direction: TextDirection?
    ): List<TranslatedBubble> {
        if (direction == null) return regions
        return regions.map { r ->
            if (r.direction == TextDirection.VERTICAL_RL || r.direction == TextDirection.VERTICAL_LR) {
                r.copy(direction = direction)
            } else r
        }
    }

    /** Physical connection authorizes an erase transaction, never a second paragraph merge. */
    private fun mergeOverlapping(params: List<Param>,plan:ErasePagePlan?): IntArray {
        val n = params.size
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            if (parent[x] != x) parent[x] = find(parent[x])
            return parent[x]
        }
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val a=params[i].region.originalGeometry
                val b=params[j].region.originalGeometry
                if(a?.isReliable==true && b?.isReliable==true &&
                    a.source.frameId==b.source.frameId && a.memberIds.none { it in b.memberIds })continue
                if (BubbleLayoutAllocation.mergeAllowed(params[i].region.rect,params[j].region.rect,
                        params[i].neededRect,params[j].neededRect) &&
                    (plan==null || EraseTransactions.sameInterior(plan.entries[i],plan.entries[j]))) {
                    val ri = find(i)
                    val rj = find(j)
                    if (ri != rj) parent[rj] = ri
                }
            }
        }
        return IntArray(n) { find(it) }
    }

    /**
     * 同方向合并组：各成员文本用记号连接成一个绘制单元。
     *
     * ⚠️ **绘制区恒等于「成员气泡区域的并集」，与合并后文字有多长无关** —— 这是硬约束，
     * 踩过很惨的一次：旧实现按**文本长度**反推块尺寸（`balancedVerticalSize(合并文本长度, …)`
     * 定宽、`maxOf(高度, 文字块高)` 定高，还不够就 `maxOf(blockSize, …)` 撑），
     * 而块内字号又由 `LayoutEngine` 按**块尺寸**二分选定（区域越大字号上限越高），
     * 于是「文本越长 → 块越大 → 字号越大 → 文本需要更多地方」形成正反馈 ——
     * 真机上直接并出一个盖住大半页、里面文字同样巨大的白块。
     * 按气泡取并集后，块永远不会超出这些气泡原本占的地方，字号也就跟着落回正常量级。
     *
     * 组内文本按阅读顺序用记号（[VERTICAL_SEPARATOR]/[HORIZONTAL_SEPARATOR]）连接后交给
     * `LayoutEngine` 排版；文本超出并集区域时由它自行缩字号/断行，**不截断、也不越界**。
     */
    private fun buildMergedItem(members: List<Param>): DrawItem {
        val direction = members[0].region.direction
        val fontSize = members[0].fitFontSize
        // 按各方向阅读顺序排列成员：
        // VERTICAL_RL 列从右往左（右列先、同列上先）；VERTICAL_LR/HORIZONTAL 左→右、上→下
        val sorted = when (direction) {
            TextDirection.VERTICAL_RL -> members.sortedWith(
                compareByDescending<Param> { it.neededRect.right }.thenBy { it.neededRect.top }
            )
            TextDirection.VERTICAL_LR -> members.sortedWith(
                compareBy<Param> { it.neededRect.left }.thenBy { it.neededRect.top }
            )
            TextDirection.HORIZONTAL -> members.sortedWith(
                compareBy<Param> { it.neededRect.top }.thenBy { it.neededRect.left }
            )
        }
        val texts = sorted.map { it.displayText }
        // 并集：必须用**成员的气泡矩形**（region.rect），不是非自动模式下扩过的 neededRect ——
        // 「绝不超出原始两个气泡占据的空间」以气泡为准。
        val drawRect = Rect(
            members.minOf { it.region.rect.left },
            members.minOf { it.region.rect.top },
            members.maxOf { it.region.rect.right },
            members.maxOf { it.region.rect.bottom }
        )
        return DrawItem(
            drawRect, texts, direction, fontSize, merged = true,
            balloonRects = members.mapNotNull { it.region.balloonRect },
            sourceIndices=members.map { it.sourceIndex }
        )
    }

    /**
     * 非自动模式专用：计算文字实际所需矩形（字号由用户定，本函数只决定白块大小）。
     *
     * 用户明确要求：**大文字超出原气泡就扩展、小文字就收缩**，且边距统一、
     * 字号/字间距/行间距严格等于用户设定值。因此这里用 [LayoutEngine] 在**不限尺寸**的
     * 虚构区域里量一次文字块的真实尺寸：
     * - 任意文本都能精确量出（旧实现套用「平衡扩展」公式，与绘制未必一致 → 极长文本可能裁切）
     * - 用户字距/行距被如实计入（旧实现只加 padding，间距调大了就会被裁）
     *
     * 两侧边距严格相等：增长时以原气泡中心为锚点双向扩展（旧实现锚在「文字流向起始角」，
     * 只往一侧长，看着像偏了）。
     *
     * ⚠️ **白块水平位置恒居中**（不再按用户「横排对齐」往左/右推）：对齐是**段落内行对齐**，
     * 由 `LayoutEngine.plan` 在块内落笔。白块一旦按对齐贴边，非自动模式下
     * 短译文的白块会被推到气泡一侧、另一侧空出一大片 —— RT-DETR 选「横排渲染」时最明显
     * （它的选区是宽矩形气泡框，文字远窄于框）。竖排同样居中。
     */
    private fun calculateCompactRect(
        rect: Rect,
        text: String,
        direction: TextDirection,
        fontSize: Float,
        trackingRatio: Float,
        leadingRatio: Float,
        minPaddingPx: Float
    ): Rect {
        if (text.isEmpty() || fontSize <= 0f) return rect
        val pad = LayoutEngine.paddingFor(
            rect.width().toFloat(), rect.height().toFloat(), minPaddingPx
        ).toInt()

        // 量尺寸的区域：**只让「生长轴」无界**，另一轴沿用气泡尺寸以保持原有形状比例。
        // ⚠️ 两轴都设无界是错的：竖排的每列容量由高度决定，高度无界 ⇒ 永远 1 列 ⇒ 文字块变成
        // 一根极细极高的柱子（实测踩过）。横排向右排、向下生长；竖排向下排、向两侧生长。
        val huge = if (direction == TextDirection.HORIZONTAL) {
            Rect(0, 0, rect.width(), 1 shl 20)
        } else {
            Rect(0, 0, 1 shl 20, rect.height())
        }
        val measured = LayoutEngine.plan(
            measurer = PaintTextMeasurer(Paint().apply { textSize = fontSize; isAntiAlias = true }),
            text = text,
            region = Box.from(huge),
            direction = direction,
            requestedFontSize = fontSize,
            autoFit = false,
            align = TextAlign.LEFT,
            trackingRatio = trackingRatio,
            leadingRatio = leadingRatio,
            minPaddingPx = 0f          // 尺寸已含 padding，这里不再叠加
        )
        if (measured.isEmpty) return rect

        val w = (measured.totalWidth + 2 * pad).toInt().coerceAtLeast(1)
        val h = (measured.totalHeight + 2 * pad).toInt().coerceAtLeast(1)

        // 以原气泡中心为锚点：文字块比气泡小就收缩（露出原图），大就向两侧对称扩展。
        // 水平位置不再按 align 贴边 —— 对齐只作用于白块内部的行（见上文）。
        val left = rect.centerX() - w / 2
        val top = rect.centerY() - h / 2
        return Rect(left, top, left + w, top + h)
    }

    /**
     * 为放大超框的气泡按原宽高比向四周均衡外扩（最多约 [MAX_ERASE_FONT_EXPANSION] 倍，避免压到邻泡或出画布），
     * 二分选取刚好能容纳 [targetFontSize] 的最小外扩矩形。
     */
    private fun expandRectForTargetFont(
        baseRect: Rect,
        text: String,
        direction: TextDirection,
        targetFontSize: Float,
        textMeasurer: TextMeasurer,
        align: TextAlign,
        trackingRatio: Float,
        leadingRatio: Float,
        minPaddingPx: Float,
        obstacles: List<Rect>,
        ownReservation: Rect,
        pageW: Int,
        pageH: Int,
        density: Float,
    ): Pair<Rect, Float> {
        val padPx = (24f * density).toInt()
        val maxW = maxOf((baseRect.width() * MAX_ERASE_FONT_EXPANSION).toInt(), baseRect.width() + padPx).coerceAtMost(pageW)
        val maxH = maxOf((baseRect.height() * MAX_ERASE_FONT_EXPANSION).toInt(), baseRect.height() + padPx).coerceAtMost(pageH)
        var maxLeft = (baseRect.centerX() - maxW / 2).coerceIn(0, (pageW - maxW).coerceAtLeast(0))
        var maxTop = (baseRect.centerY() - maxH / 2).coerceIn(0, (pageH - maxH).coerceAtLeast(0))
        var maxRight = (maxLeft + maxW).coerceAtMost(pageW)
        var maxBottom = (maxTop + maxH).coerceAtMost(pageH)
        val gap = maxOf(2, (4f * density).toInt())
        for (obs in obstacles) {
            if (obs == ownReservation || Rect.intersects(baseRect, obs) || Rect.intersects(ownReservation, obs)) continue
            if (!Rect.intersects(Rect(maxLeft, maxTop, maxRight, maxBottom), obs)) continue
            if (obs.right <= baseRect.left) maxLeft = maxOf(maxLeft, obs.right + gap)
            if (obs.left >= baseRect.right) maxRight = minOf(maxRight, obs.left - gap)
            if (obs.bottom <= baseRect.top) maxTop = maxOf(maxTop, obs.bottom + gap)
            if (obs.top >= baseRect.bottom) maxBottom = minOf(maxBottom, obs.top - gap)
        }
        val maxRect = Rect(
            minOf(maxLeft, baseRect.left).coerceAtLeast(0),
            minOf(maxTop, baseRect.top).coerceAtLeast(0),
            maxOf(maxRight, baseRect.right).coerceAtMost(pageW),
            maxOf(maxBottom, baseRect.bottom).coerceAtMost(pageH),
        )
        fun fitFont(r: Rect): Float = LayoutEngine.plan(
            measurer = textMeasurer,
            text = text,
            region = Box.from(r),
            direction = direction,
            requestedFontSize = targetFontSize,
            autoFit = true,
            align = align,
            trackingRatio = trackingRatio,
            leadingRatio = leadingRatio,
            minPaddingPx = minPaddingPx,
        ).fontSize
        val maxFit = fitFont(maxRect)
        if (maxFit <= targetFontSize - 0.1f) {
            return maxRect to maxFit
        }
        var lo = 0f
        var hi = 1f
        var bestRect = maxRect
        var bestFit = maxFit
        repeat(8) {
            val mid = (lo + hi) * 0.5f
            val cand = Rect(
                minOf(baseRect.left, (baseRect.left + (maxRect.left - baseRect.left) * mid).toInt()),
                minOf(baseRect.top, (baseRect.top + (maxRect.top - baseRect.top) * mid).toInt()),
                maxOf(baseRect.right, (baseRect.right + (maxRect.right - baseRect.right) * mid).toInt()),
                maxOf(baseRect.bottom, (baseRect.bottom + (maxRect.bottom - baseRect.bottom) * mid).toInt()),
            )
            val candFit = fitFont(cand)
            if (candFit >= targetFontSize - 0.1f) {
                bestRect = cand
                bestFit = candFit
                hi = mid
            } else {
                lo = mid
            }
        }
        return bestRect to bestFit
    }

    /** 兜底从已提交擦除像素的结果位图中采样 3×3 背景色（仅在未记录 backgroundColor 时使用）。 */
    private fun sampleResultColors(
        result: Bitmap,
        rect: Rect,
        angle: Float,
        centerX: Float,
        centerY: Float,
        spaceW: Int,
        spaceH: Int,
    ): List<Int> {
        if (result.width <= 0 || result.height <= 0 || spaceW <= 0 || spaceH <= 0 || rect.isEmpty) {
            return emptyList()
        }
        val rotated = kotlin.math.abs(angle) > 0.5f
        val rad = Math.toRadians(angle.toDouble())
        val cos = kotlin.math.cos(rad)
        val sin = kotlin.math.sin(rad)
        val sx = result.width.toFloat() / spaceW
        val sy = result.height.toFloat() / spaceH
        val samples = ArrayList<Int>(9)
        for (ry in 0..2) {
            val fy = rect.top + rect.height() * (ry + 1) / 4f
            for (rx in 0..2) {
                val fx = rect.left + rect.width() * (rx + 1) / 4f
                val gx = if (rotated) (centerX + (fx - centerX) * cos - (fy - centerY) * sin).toFloat() else fx
                val gy = if (rotated) (centerY + (fx - centerX) * sin + (fy - centerY) * cos).toFloat() else fy
                val px = (gx * sx).toInt().coerceIn(0, result.width - 1)
                val py = (gy * sy).toInt().coerceIn(0, result.height - 1)
                samples.add(result.getPixel(px, py))
            }
        }
        return samples
    }
}
