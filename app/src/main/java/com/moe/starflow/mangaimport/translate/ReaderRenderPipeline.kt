package com.moe.starflow.mangaimport.translate

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.LruCache
import com.moe.starflow.R
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.manga.TranslateUtils
import com.moe.starflow.manga.config.RtTextDirection
import com.moe.starflow.manga.render.OverlayRenderer
import com.moe.starflow.manga.render.erase.EraseRenderContext
import com.moe.starflow.manga.render.erase.PersistedEraseSnapshot
import com.moe.starflow.manga.render.readerRenderScale
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.OcrEngine
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Reader page rendering, tri-state switching and the Webtoon render-cache/prewarm subsystem.
 *
 * The facade owns page records, translation pipelines and the UI callbacks; this component
 * borrows them through [Host]. Cached bitmaps are borrowed by views and are only evicted here,
 * never recycled while a view may still retain them. Export copies belong to their callers.
 */
internal class ReaderRenderPipeline(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: Host,
) {
    interface Host {
        val mangaKey: String
        val rows: StateFlow<Map<Int, ImportedPageTranslation>>
        val cacheManager: TranslationCacheManager
        val eraseSession: ReaderEraseSession
        val superResolution: ReaderSuperResolution
        val appPrefs: SharedPreferences
        val customPrefs: CustomPreference
        val uiAttached: Boolean
        val lastDet: DetEngine

        fun isOcrOnlyMode(): Boolean
        fun isPageAvailable(page: Int): Boolean
        fun stateOf(page: Int): Int
        fun hasOcr(page: Int): Boolean
        fun isWebtoonActive(): Boolean
        fun webtoonTargetWidth(): Int
        fun visiblePages(): List<Int>
        fun isPageVisibleOnScreen(page: Int): Boolean
        fun shouldPrewarmWebtoonPage(page: Int): Boolean
        fun webtoonOverlayModeFor(page: Int): TranslationCacheManager.OverlayMode?
        fun loadFull(page: Int): Bitmap?
        fun loadWebtoon(page: Int): Bitmap?
        fun originalWidthOf(page: Int): Int
        fun displayWidth(): Int
        fun pageCount(): Int

        /** Null = whole-view refresh; a page number refreshes only that slot. */
        fun onVisualChanged(page: Int? = null)
        fun bumpVersion()
    }

    companion object {
        private const val TAG = "ReaderTranslate"
        private const val RENDER_CACHE_KB = 100 * 1024 // 100MB 预算（原图同量级，够 3 态来回切）
        private const val WEBTOON_CACHE_KB = 64 * 1024
        private const val MAX_RENDER_SCALE = 2f
    }

    /**
     * The nested payload identity stays owned by the facade so the reflection contract
     * (`ReaderTranslationController$RenderPayload`) is unchanged when the wiring step
     * widens it from `private` to `internal`.
     */
    private data class RenderKey(
        val page: Int,
        val variant: String,
        val base: String,
        val payload: ReaderTranslationController.RenderPayload? = null,
    )

    internal fun payloadOf(page: Int) =
        host.rows.value[page]?.let(ReaderTranslationController.RenderPayload::from)

    internal fun baseSig(pageIndex: Int): String = host.superResolution.baseSig(pageIndex)

    private fun renderKey(
        pageIndex: Int,
        mode: TranslationCacheManager.OverlayMode,
        baseSig: String,
        payload: ReaderTranslationController.RenderPayload?,
    ) = RenderKey(pageIndex, mode.name, baseSig, payload)

    private fun partialKey(pageIndex: Int, baseSig: String) = RenderKey(pageIndex, "PARTIAL", baseSig)

    private fun webtoonKey(
        pageIndex: Int,
        mode: TranslationCacheManager.OverlayMode,
        baseSig: String,
        targetWidth: Int,
        payload: ReaderTranslationController.RenderPayload?,
    ) = RenderKey(pageIndex, "WEBTOON:${mode.name}:w$targetWidth", baseSig, payload)

    // ========== 渲染缓存 ==========

    private val renderLru = object : LruCache<RenderKey, Bitmap>(RENDER_CACHE_KB) {
        override fun sizeOf(key: RenderKey, value: Bitmap) =
            value.allocationByteCount.coerceAtLeast(value.rowBytes * value.height) / 1024
    }

    /** 各页当前三态（内存态）。并发安全（IO 页图提供者 + 主线程切换都会读写）。 */
    private val currentVisualByPage = ConcurrentHashMap<Int, TranslationCacheManager.OverlayMode>()

    /**
     * 渲染代次：替换表一变就 +1。
     *
     * ⚠️ 光 `evictAll()` 不够：在途的 `prewarmWebtoon` / `showPartial` 渲染完仍会把**旧规则**的位图
     * 写回缓存（它们的 `isActive` 检查在循环开头，渲染返回后就不再检查），而预热又按
     * `webtoonLru.get(p) == null` 挑页 → 这些页会被永久跳过，规则永远不生效。
     * 所以每个渲染任务开工时记下代次，写缓存前比对，代次变了就丢弃结果。
     */
    @Volatile
    private var renderGeneration = 0L

    internal val currentRenderGeneration: Long get() = renderGeneration

    internal fun isRenderCurrent(gen: Long, sig: String, pageIndex: Int): Boolean =
        gen == renderGeneration && sig == baseSig(pageIndex)

    /** 作废已渲染译图（代次 +1、取消在途、清两级缓存与底图缓存）。 */
    internal fun invalidateRenders() {
        renderGeneration++
        cancelPageWork()
        renderLru.evictAll()
        // 底图签名里含 Anime4K 档位 → 档位变了缓存里那份底图就不再对应当前设置
        host.superResolution.invalidateBaseCache()
        clearWebtoonCache()
    }

    /** 彻底收尾：作废缓存、代次与三态记录，供控制器的 `shutdownAll()` 使用。 */
    internal fun clearAllPageState() {
        invalidateRenders()
        currentVisualByPage.clear()
    }

    /** 取消所有页面级渲染工作（半成品 / Webtoon 预热），保留已完成的缓存。 */
    internal fun cancelPageWork() {
        partialJob?.cancel()
        partialJob = null
        webtoonPrewarmJob?.cancel()
        webtoonPrewarmJob = null
    }

    internal fun evictPageRenders(pageIndex: Int) {
        renderLru.snapshot().keys.filter { it.page == pageIndex }.forEach { renderLru.remove(it) }
        webtoonLru.snapshot().keys.filter { it.page == pageIndex }.forEach { webtoonLru.remove(it) }
        clearWebtoonPartial(pageIndex)
    }

    internal suspend fun evictAllRendersForChapter() = withContext(Dispatchers.Main) {
        renderLru.evictAll()
        clearWebtoonCache()
        if (host.uiAttached) host.onVisualChanged()
    }

    internal fun evictPageCaches(pageIndex: Int) {
        evictPageRenders(pageIndex)
        currentVisualByPage.remove(pageIndex)
        host.superResolution.evictPageCache(pageIndex)
    }

    /** 在途的半成品渲染（每页只允许一个，见 [showPartial]）。 */
    private var partialJob: Job? = null

    internal fun inFlightJobs(): List<Job> = listOfNotNull(partialJob, webtoonPrewarmJob)

    internal fun cancelPartialRender() {
        partialJob?.cancel()
    }

    internal suspend fun cancelPartialAndJoin() {
        partialJob?.cancelAndJoin()
    }

    /** 丢弃该页已缓存的 PARTIAL 图（不动在途任务）。 */
    internal fun dropPartial(pageIndex: Int) {
        renderLru.remove(partialKey(pageIndex, baseSig(pageIndex)))
    }

    internal fun putPartial(pageIndex: Int, sig: String, bitmap: Bitmap) {
        renderLru.put(partialKey(pageIndex, sig), bitmap)
    }

    // ========== 渲染 ==========

    /** 上一版整页译图（取消重翻 / 重翻在途时的显示回退）。无则 null。 */
    private fun lastFullRender(pageIndex: Int): Bitmap? {
        val mode = currentVisual(pageIndex)
        // 纯原图态**没有 overlay**，不进 renderLru —— 返回 null 让调用方回落到超分/增强底图
        // （`cachedDisplayBitmap` 里"没有译图就看底图"那一步）
        if (mode == TranslationCacheManager.OverlayMode.PLAIN) return null
        return renderLru.get(renderKey(pageIndex, mode, baseSig(pageIndex), payloadOf(pageIndex)))
    }

    /** 该页行里是否还留着可渲染的译文载荷（取消/失败后 upsertState 会保留）。 */
    private fun rowHasPayload(pageIndex: Int): Boolean {
        val row = host.rows.value[pageIndex] ?: return false
        return !row.bubbleRects.isNullOrBlank() || !row.translatedText.isNullOrBlank()
    }

    /**
     * 供适配器同步取图（IO 线程安全）：该页当前应显示的图，无则 null（适配器回退源图）。
     *
     * 优先级：**译图 > 超分/增强底图 > 源图**。
     * ⚠️ 本函数在 `onBindViewHolder` 路径上，**只读内存缓存**：底图的磁盘读取全部发生在
     * `srBaseFor` / `warmSrBase`（IO 侧），这里只 `LruCache.get`。
     */
    internal fun cachedDisplayBitmap(pageIndex: Int): Bitmap? {
        if (!host.isPageAvailable(pageIndex)) return null
        val rendered = when (host.stateOf(pageIndex)) {
            ImportedPageTranslation.STATE_SUCCESS,
            ImportedPageTranslation.STATE_PARTIAL -> lastFullRender(pageIndex)

            // 翻译中：返回「首批半成品」如果有 —— 否则用户翻走再翻回时看不到已经翻好的那半页。
            // ⚠️ 必须用独立 key（PARTIAL）：不能用 renderKey(TRANSLATED)，
            // 否则会和最终整页结果混在一起，且失败/取消后残留一张永远刷不掉的半成品。
            // 半成品还没出来时回退到上一版整页译图：重翻期间页面不该突然退回原图（翻页也会闪一下）
            ImportedPageTranslation.STATE_TRANSLATING ->
                renderLru.get(partialKey(pageIndex, baseSig(pageIndex))) ?: lastFullRender(pageIndex)

            // 未翻译但行里还带着上一次成功的载荷（典型：重翻被取消 / 切后台中断）：
            // 继续显示旧译文。⚠️ 状态必须是 IDLE，队列才会重新挑中这一页去翻 —— 退回 SUCCESS 会让
            // 「点了重翻」的页永远排不进队列（用户看到的是"重翻了却没变"）
            ImportedPageTranslation.STATE_IDLE ->
                if (rowHasPayload(pageIndex)) lastFullRender(pageIndex) else null

            ImportedPageTranslation.STATE_OCR -> lastFullRender(pageIndex)

            ImportedPageTranslation.STATE_FAILED ->
                renderLru.get(renderKey(pageIndex, TranslationCacheManager.OverlayMode.ORIGINAL, baseSig(pageIndex), payloadOf(pageIndex)))
                    ?: if (rowHasPayload(pageIndex)) lastFullRender(pageIndex) else null

            else -> null
        }
        if (rendered != null) return rendered
        // 没有译图（未翻译 / 纯原图态）→ 有超分/增强底图就用它，否则 null（适配器显示源图）
        // ⚠️ 必须**校验签名**（另两处读取都校验，只有这里原来没有）：缓存里可能还留着旧签名的
        //    那一份（超分已关 / 文件已删 / 换了模型），直接返回会让屏幕一直显示过期底图 ——
        //    属于「不崩不报错、只是显示不对」那类最难查的问题。
        return host.superResolution.cachedBase(pageIndex)
    }

    /**
     * 把「首批/流式半成品」渲染上屏 —— 仅当该页正是用户在看的那页。
     *
     * ⚠️ 必须传**已经解码好的** [bitmap]，不能在这里再调 `loadFull`：
     * `ReaderPageSource.loadFull` 对 zip 会**每次重开 ZipFile 并全尺寸解码**（~10-30MB），
     * 而本方法由流式回调**每出一个气泡调用一次** → 20 气泡的页 = 20 次重解码 + 20 次全页渲染。
     *
     * ⚠️ 同时做**合并**：已有渲染在途就直接丢弃本次回调（最终整页结果走 `renderInto`，不会丢）。
     * 否则并发的全页渲染会把内存顶爆（截屏翻译路径复用同一张截图 bitmap，无此问题）。
     */
    internal fun showPartial(page: Int, bubbles: List<TranslatedBubble>, bitmap: Bitmap, det: DetEngine) {
        if (bubbles.isEmpty()) return
        val webtoon = host.isWebtoonActive()
        val visibleNow = host.isPageVisibleOnScreen(page)
        if (!visibleNow) return
        if (partialJob?.isActive == true) return
        partialJob = scope.launch(Dispatchers.IO) {
            val gen = renderGeneration
            val sig = baseSig(page)
            val cfg = host.cacheManager.getOverlayConfig(host.appPrefs)
            val partialSnapshot = computePartialEraseSnapshot(page, bitmap, bubbles)
            if (webtoon) {
                val target = host.webtoonTargetWidth()
                if (target <= 0) return@launch
                val out = renderWebtoonPartialBitmap(page, bitmap, bubbles, cfg, det, partialSnapshot) ?: return@launch
                if (gen != renderGeneration || sig != baseSig(page) || target != host.webtoonTargetWidth() ||
                    host.stateOf(page) != ImportedPageTranslation.STATE_TRANSLATING
                ) {
                    out.recycle()
                    return@launch
                }
                putWebtoonPartial(page, target, sig, out)
                withContext(Dispatchers.Main) { host.onVisualChanged(page) }
                return@launch
            }
            val out = renderPage(
                page, bitmap, bubbles, TranslationCacheManager.OverlayMode.TRANSLATED, cfg, det,
                complete = partialSnapshot != null, eraseSnapshot = partialSnapshot
            )
            // 代次变了或该页已退出翻译态 → 丢弃旧半成品（避免反超终稿）
            if (gen != renderGeneration || sig != baseSig(page) ||
                host.stateOf(page) != ImportedPageTranslation.STATE_TRANSLATING
            ) {
                out.recycle()
                LogCollector.d(TAG, "showPartial: 替换表或页面状态已变，丢弃半成品 page=$page")
                return@launch
            }
            renderLru.put(partialKey(page, sig), out)
            withContext(Dispatchers.Main) { host.onVisualChanged() }
        }
    }

    /**
     * 分批管线首批/第二批结果上屏：取消逐气泡半成品，按当前可见页写入 PARTIAL 槽位。
     *
     * 与 [showPartial] 的区别是结果来自批量管线（调用方已经等到完整批次），因此同步渲染，
     * 不再另起 Job；可见性/宽高/代次校验与 [showPartial] 保持一致。
     */
    internal suspend fun showBatchPartial(
        page: Int,
        bubbles: List<TranslatedBubble>,
        bitmap: Bitmap,
        det: DetEngine,
    ) {
        if (bubbles.isEmpty()) return
        partialJob?.cancel()
        if (!host.isPageVisibleOnScreen(page)) return
        val webtoon = host.isWebtoonActive()
        val cfg = host.cacheManager.getOverlayConfig(host.appPrefs)
        val sig = baseSig(page)
        val gen = renderGeneration
        val partialSnapshot = computePartialEraseSnapshot(page, bitmap, bubbles)
        if (webtoon) {
            val target = host.webtoonTargetWidth()
            if (target <= 0) return
            val out = renderWebtoonPartialBitmap(page, bitmap, bubbles, cfg, det, partialSnapshot) ?: return
            if (gen != renderGeneration || sig != baseSig(page) || target != host.webtoonTargetWidth() ||
                host.stateOf(page) != ImportedPageTranslation.STATE_TRANSLATING
            ) {
                out.recycle()
                return
            }
            putWebtoonPartial(page, target, sig, out)
            withContext(Dispatchers.Main) { host.onVisualChanged(page) }
            return
        }
        val out = renderPage(
            page, bitmap, bubbles, TranslationCacheManager.OverlayMode.TRANSLATED, cfg, det,
            complete = partialSnapshot != null, eraseSnapshot = partialSnapshot,
        )
        if (gen != renderGeneration || sig != baseSig(page) ||
            host.stateOf(page) != ImportedPageTranslation.STATE_TRANSLATING
        ) {
            out.recycle()
            return
        }
        renderLru.put(partialKey(page, sig), out)
        withContext(Dispatchers.Main) { host.onVisualChanged() }
    }

    /**
     * 取某页某态的图。纯原图态（PLAIN）返回**底图本身**（超分开着就是超分底图，否则原图）；
     * 译文/原文态返回缓存命中或实时渲染。
     *
     * ⚠️ PLAIN 分支返回值可能是 `srBaseLru` 里那份底图（**不归调用方**）——调用方只读不改；
     * 这与原来"返回 `loadFull` 结果"的约定一致（那份也由数据源自持/现解码，非调用方所有）。
     */
    internal suspend fun visualBitmap(
        pageIndex: Int,
        mode: TranslationCacheManager.OverlayMode,
    ): Bitmap? {
        if (!host.isPageAvailable(pageIndex)) return null
        if (mode == TranslationCacheManager.OverlayMode.PLAIN) {
            val orig = host.loadFull(pageIndex) ?: return null
            val base = host.superResolution.srBaseFor(pageIndex, orig, orig.width)
            if (base != null) {
                // 底图不是 orig（超分/Anime4K 产物）→ 本次现解码的 orig 要回收
                if (base.bitmap !== orig && !orig.isRecycled) orig.recycle()
                return base.bitmap
            }
            return orig
        }
        val sig = baseSig(pageIndex)
        val gen = renderGeneration
        val row = host.rows.value[pageIndex] ?: return null
        val payload = ReaderTranslationController.RenderPayload.from(row)
        val key = renderKey(pageIndex, mode, sig, payload)
        renderLru.get(key)?.let { return it }
        val config = host.cacheManager.getOverlayConfig(host.appPrefs)
        val bubbles = PageTranslationCodec.fromRow(row, config.fontSize, config.bgColor)
            ?: (if (mode == TranslationCacheManager.OverlayMode.ORIGINAL) {
                PageTranslationCodec.fromOcrRow(row, config.fontSize, config.bgColor)
            } else null)
            ?: return null
        val orig = host.loadFull(pageIndex) ?: return null
        val restoreContext = currentCoroutineContext()
        val (attached, eraseSnapshot) = host.eraseSession.restoreForRender(pageIndex, row.bubbleRects, bubbles, orig) {
            restoreContext.ensureActive()
        }
        val out = try {
            renderPage(pageIndex, orig, attached, mode, config, complete = true, eraseSnapshot = eraseSnapshot)
        } finally {
            if (!orig.isRecycled) orig.recycle()
        }
        if (sig != baseSig(pageIndex) || gen != renderGeneration || payload != payloadOf(pageIndex)) {
            out.recycle()
            return null
        }
        renderLru.put(key, out)
        return out
    }

    /**
     * 导出用：按所选底图的实际分辨率渲染某页译文。仅成功页可渲染。
     *
     * ⚠️ 不能复用 [visualBitmap]：它会把结果放进 100MB 的 `renderLru`，而导出动辄上百页 →
     * 一路把 LRU 冲干净，把用户正在看的那页译图也挤掉，退回阅读器还得重渲。
     *
     * [exportBase] 是调用方持有的超分底图；按实际尺寸缩放气泡，保留产物分辨率。
     * 不读取阅读器显示开关，不占用显示缓存，也不回收调用方的底图。
     *
     * ⚠️ **必须在 IO 线程调用**（全尺寸解码 + 全页渲染）；调用方负责 `recycle()` 返回值。
     *
     * ⚠️ 渲染倍率固定 **1f**（导出不上屏、不吃屏幕分辨率）：按 2f 栅格化会把导出图放大 4 倍像素
     * （内存/时间白花，见 manga/CLAUDE.md 的「低分辨率漫画译文模糊」一节里"导出/查看器一律传 1f"）。
     */
    internal fun renderForExport(
        pageIndex: Int,
        exportBase: Bitmap? = null,
        check: () -> Unit = {},
    ): Bitmap? {
        check()
        if (!host.isPageAvailable(pageIndex)) return null
        val row = host.rows.value[pageIndex] ?: return null
        if (!ImportedPageTranslation.hasTranslatedOverlay(row.state)) return null
        val config = host.cacheManager.getOverlayConfig(host.appPrefs)
        val bubbles = PageTranslationCodec.fromRow(row, config.fontSize, config.bgColor) ?: return null
        val source = host.loadFull(pageIndex) ?: return null
        val selected = exportBase ?: source
        val scale = selected.width.toFloat() / source.width
        if (kotlin.math.abs(selected.height.toFloat() / source.height - scale) > .01f) {
            source.recycle()
            return null
        }
        return try {
            val (attached, eraseSnapshot) = host.eraseSession.restoreForRender(pageIndex, row.bubbleRects, bubbles, source, check)
            renderBubbles(
                original = source, bubbles = attached, mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                cfg = config, base = if (selected !== source) ReaderSuperResolution.SrBase(selected, scale, "export") else null,
                det = host.lastDet, renderScale = scale, complete = true, check = check, preserveBaseSize = true,
                eraseSnapshot = eraseSnapshot
            )
        } finally {
            if (!source.isRecycled) source.recycle()
        }
    }

    /** IO 线程读取独立超分副本；与当前显示模式、模型选择无关，由调用方回收。 */
    internal fun loadSrForExport(pageIndex: Int): Bitmap? =
        host.superResolution.loadForExport(pageIndex)

    /**
     * 把气泡从原图坐标等比缩放到目标底图坐标；用于 Webtoon 采样与超分导出。
     * 角度不随缩放变化。
     */
    private fun TranslatedBubble.scaledBy(s: Float): TranslatedBubble = copy(
        rect = Rect(
            (rect.left * s).roundToInt(),
            (rect.top * s).roundToInt(),
            (rect.right * s).roundToInt(),
            (rect.bottom * s).roundToInt(),
        ),
        fontSize = fontSize * s,
        originalGeometry = null,
        centerX = if (centerX >= 0f) centerX * s else centerX,
        centerY = if (centerY >= 0f) centerY * s else centerY,
    )

    // ========== 日志与缓存提示 ==========

    /**
     * 逐气泡日志：序号 + 矩形 + 竖排标记 + 原文 → 译文 + **来源**。
     *
     * 阅读器以前整条链路没有一条气泡级日志，出问题只能靠猜（哪块漏翻、哪块被合并、哪块命中了缓存
     * 全看不出来）。格式与截屏翻译的 `RT-DETR-V2(MangaOcr) [i]: rect=..., text='...'` 对齐，方便
     * 两边对照。来源按「本次有没有真的调过 API」判定，不用渲染时的 `fromCache` —— 那个标志还被
     * 「缓存命中标记」设置控制，不能当作事实来源。
     */
    internal fun logBubbles(page: Int, bubbles: List<TranslatedBubble>, det: DetEngine, ocr: OcrEngine) {
        if (bubbles.isEmpty()) return
        val cacheCount = bubbles.count { it.isInMemoryCache || it.fromCache }
        val apiCount = bubbles.size - cacheCount
        LogCollector.d(TAG, "page=$page 气泡汇总: 共 ${bubbles.size} 个 (API=$apiCount, 缓存=$cacheCount, 引擎=$det/$ocr)")
        if (!LogCollector.isVerboseDebugEnabled()) return
        bubbles.forEachIndexed { i, b ->
            val origin = originOf(b)
            val vertical = b.direction != TextDirection.HORIZONTAL
            LogCollector.v(
                TAG,
                "  [$i] rect=[${b.rect.left},${b.rect.top},${b.rect.right},${b.rect.bottom}] " +
                    "v=$vertical fs=${b.fontSize.roundToInt()} 来源=$origin\n" +
                    "      src='${b.originalText}'\n" +
                    "      dst='${b.translatedText}'"
            )
        }
    }

    /**
     * 气泡的来源：唯一权威是数据本身带的两个缓存标志（阅读器路径上只有「精确命中」与
     * 「模糊命中」两处会置位），不靠计数推算 —— 推算在分批/流式下容易错位。
     *
     * 模糊命中时**拿不到**当时那条缓存原文（`TranslatedBubble` 不带这个字段），要看它得翻
     * 管线打印的 `Text cache hit (fuzzy): 'A' ~ 'B' → 'C'`。
     */
    private fun originOf(b: TranslatedBubble): String = when {
        b.isInMemoryCache -> "精确缓存"
        b.fromCache -> "模糊缓存"
        else -> "API"
    }

    /**
     * 完成提示里的缓存说明；没有缓存命中时返回 null（走原来的「翻译完成」文案）。
     *
     * 用户要求：提示「12 条里面命中 3 条」这个口径，而不是笼统说一句"有缓存"。
     */
    internal fun cacheNotice(page: Int, total: Int, cache: CacheOutcome): String? {
        if (cache.failedCount > 0) {
            LogCollector.w(
                TAG,
                "page=$page 部分气泡翻译失败：失败 ${cache.failedCount} 个，成功 $total 个，示例原因=${cache.sampleError}"
            )
            return TranslateUtils.formatPartialFailureNotice(context, cache.failedCount, cache.sampleError)
        }
        if (cache.hits <= 0) return null
        val fromApi = (cache.candidates - cache.hits).coerceIn(0, total)
        LogCollector.d(
            TAG,
            "page=$page 缓存命中 ${cache.hits}/${cache.candidates}（译文 $fromApi 条来自 API，共 $total 条）"
        )
        return when {
            fromApi <= 0 -> context.getString(R.string.reader_translate_all_cached, total)
            else -> context.getString(R.string.reader_translate_partial_cached, cache.hits, cache.candidates, fromApi)
        }
    }

    /**
     * 渲染一行气泡到页图（阅读器渲染的统一出口）。**纯函数式、非 suspend** ——
     * 底图由调用方先经 `srBaseFor` 解析好传进来（那是唯一要读磁盘的一步）。
     *
     * @param base 显示底图；null = 用 [original] 本身（原图，baseScale = 1）
     * @param det 产出这页气泡的**识别引擎**（决定竖排方向是取 RT 设置还是竖排方向设置）。
     *   ⚠️ **必须是参数**，不能在函数里读控制器字段：并发下会被别的页改写，
     *   表现就是那类最难查的「同一页有时竖排有时横排」。
     *
     * ⚠️ **气泡坐标永远是"原图空间"**（v2 不做 OCR 前超分），超分底图只是**更密的像素**：
     * `base.scale = 底图宽 / 坐标空间宽` 交给 `OverlayRenderer` 反算坐标空间，这里不手动乘任何坐标。
     */
    internal fun renderBubbles(
        original: Bitmap,
        bubbles: List<TranslatedBubble>,
        mode: TranslationCacheManager.OverlayMode,
        cfg: TranslationCacheManager.OverlayConfig,
        base: ReaderSuperResolution.SrBase?,
        det: DetEngine,
        /**
         * 上屏超采样倍率，由 [renderScaleFor] 按显示宽度算出。
         * ⚠️ 导出（不上屏、且结果进 BitmapLruCache）与 Webtoon 预热（源图已按屏宽采样解码，
         * 文字本来就在最终分辨率上）都必须传 **1f**。
         */
        renderScale: Float = 1f,
        complete: Boolean = false,
        check: () -> Unit = {},
        preserveBaseSize: Boolean = false,
        eraseSnapshot: PersistedEraseSnapshot? = null,
    ): Bitmap {
        val useOriginal = mode == TranslationCacheManager.OverlayMode.ORIGINAL
        // 正常查看/渲染仅使用翻译流水线阶段固化并存盘的 eraseSnapshot（不受后续设置页擦除开关变更影响）
        val lockedMode = if (!useOriginal && complete && eraseSnapshot != null) {
            eraseSnapshot.eraseMode
        } else {
            com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF
        }
        val precomputedPlan = if (lockedMode != com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF) {
            eraseSnapshot?.toErasePagePlan()
        } else null
        val eraser = if (precomputedPlan != null) {
            com.moe.starflow.manga.render.erase.EraserFactory.fromMode(lockedMode)
        } else null
        return OverlayRenderer.renderOverlay(
            original = base?.bitmap ?: original,
            regions = bubbles,
            fontSize = cfg.fontSize,
            autoFit = cfg.autoFit,
            fontScale = cfg.fontScale,
            textColor = cfg.textColor,
            bgColor = cfg.bgColor,
            useOriginalText = useOriginal,
            // 渲染时的竖排方向覆盖：RT-DETR + manga-ocr 用「RT-DETR 渲染方向」（不看竖排方向设置，
            // 日文竖排恒右→左）；PP/ML Kit 用竖排方向设置
            verticalDirection = RtTextDirection.resolve(
                det, RtTextDirection.load(host.appPrefs), cfg.textDirection
            ),
            // 阅读器译图渲染也要用自定义结果字体（Custom_Result_Font），否则恒为系统字体
            fontTypeface = OverlayRenderer.loadResultTypeface(context, host.customPrefs),
            align = cfg.horizontalAlign,
            trackingRatio = cfg.trackingRatio,
            leadingRatio = cfg.leadingRatio,
            mergeOverlap = cfg.mergeOverlap,
            allowOverlapDisplace = cfg.allowOverlapDisplace,
            bgCornerDp = cfg.bgCornerDp,
            bgFeatherDp = cfg.bgFeatherDp,
            // 用户译文替换表（渲染时套用 → 改完规则返回阅读器即生效，见 refreshIfRulesChanged）
            replacementRules = cfg.replacementRules,
            density = context.resources.displayMetrics.density,
            // 超采样渲染（2026-10）：上屏译图按「显示宽 / 页图宽」栅格化，让**文字**在低分辨率
            // 页上也清晰。底图不变（该多糊还多糊，那是图源决定的）；只有文字从"插值放大的像素"
            // 变成"按最终分辨率栅格化"。
            // ⚠️ 只有**上屏**这一条路径传 >1：导出 / Webtoon 预热都传默认 1f（见参数说明）。
            renderScale = renderScale,
            // 超分底图的倍率（v2）：底图 2x 时把 overlay 坐标空间反算回去。
            // ⚠️ `resetScale` 与底图倍率无关，输出尺寸恒为 `坐标空间宽 × renderScale`。
            baseScale = base?.scale ?: 1f,
            // 原文擦除：只贴回翻译时存盘的预计算补丁，不实时重跑检测或扩散算法
            eraser = eraser,
            eraseContext = if (complete) EraseRenderContext(original, check = check, precomputedPlan = precomputedPlan) else null,
            preserveBaseSize = preserveBaseSize,
        )
    }

    /** 上屏译图的超采样倍率 = **显示宽度 / 坐标空间宽度**，夹在 `[1f, MAX_RENDER_SCALE]`。 */
    internal fun renderScaleFor(spaceWidth: Int): Float {
        val dw = host.displayWidth()
        if (dw <= 0 || spaceWidth <= 0) return 1f
        return (dw.toFloat() / spaceWidth).coerceIn(1f, MAX_RENDER_SCALE)
    }

    /** 解析该页底图后再渲染（分页路径的统一入口：底图 + 渲染一起做完）。 */
    internal suspend fun renderPage(
        pageIndex: Int,
        original: Bitmap,
        bubbles: List<TranslatedBubble>,
        mode: TranslationCacheManager.OverlayMode,
        cfg: TranslationCacheManager.OverlayConfig,
        /** 该页的识别引擎；缺省取"最近一次跑过的"（渲染历史行时手上没有，见 host.lastDet）。 */
        det: DetEngine = host.lastDet,
        complete: Boolean = false,
        eraseSnapshot: PersistedEraseSnapshot? = null,
    ): Bitmap {
        val base = host.superResolution.srBaseFor(pageIndex, original, original.width)
        val display = renderScaleFor(original.width)
        // ⚠️ **上屏倍率必须 ≥ 超分底图倍率**（`readerRenderScale`）：
        //    页图比屏幕宽时显示倍率恒为 1，若照它渲染，`outW` 会小于底图宽 →
        //    `OverlayRenderer` 走"重采样铺满"分支，把 2160px 的超分底图压回 1650px，
        //    超分的像素一个都进不了画面（2026-10 真机：「有记录、两态切换毫无变化」）。
        //    抬到 baseScale 后 `outW == 底图宽` → 1:1 零重采样。
        val scale = readerRenderScale(display, base?.scale ?: 1f)
        if (base != null && scale > display) {
            LogCollector.d(
                TAG,
                "上屏倍率按超分底图抬到 $scale（显示倍率 $display，" +
                    "底图 ${base.bitmap.width}px / 页宽 ${original.width}px）page=$pageIndex",
            )
        }
        return renderBubbles(
            original = original, bubbles = bubbles, mode = mode, cfg = cfg,
            base = base,
            det = det,
            renderScale = scale,
            complete = complete,
            check = currentCoroutineContext().let { ctx -> { ctx.ensureActive() } },
            eraseSnapshot = eraseSnapshot,
        )
    }

    /**
     * 渲染并预热译文图缓存，同时切到该态。最终结果写入后**丢弃半成品**，避免残留旧图。
     *
     * @param det 产出这页气泡的识别引擎（必须由调用方传，见 [renderBubbles] 的 `det` 说明）
     */
    internal suspend fun renderInto(
        pageIndex: Int,
        bubbles: List<TranslatedBubble>,
        mode: TranslationCacheManager.OverlayMode,
        original: Bitmap,
        cfg: TranslationCacheManager.OverlayConfig,
        det: DetEngine = host.lastDet,
        precomputedSnapshot: PersistedEraseSnapshot? = null,
        precomputedBubbleRects: String? = null,
        precomputedPayload: ReaderTranslationController.RenderPayload? = null,
    ) {
        val sig = baseSig(pageIndex)
        val gen = renderGeneration
        val previousPayload = payloadOf(pageIndex)
        // saveOcrRecord persists null translatedText, rather than numbered empty strings.
        val payload = precomputedPayload ?: ReaderTranslationController.RenderPayload.from(bubbles).let {
            if (mode == TranslationCacheManager.OverlayMode.ORIGINAL && bubbles.all { b -> b.translatedText.isEmpty() })
                it.copy(translation = null) else it
        }
        val ctx = currentCoroutineContext()
        val (attached, eraseSnapshot) = if (precomputedSnapshot != null) {
            bubbles to precomputedSnapshot
        } else {
            val payloadStr = precomputedBubbleRects ?: PageTranslationCodec.bubbleRects(bubbles)
            host.eraseSession.restoreForRender(pageIndex, payloadStr, bubbles, original) {
                ctx.ensureActive()
            }
        }
        val out = renderPage(pageIndex, original, attached, mode, cfg, det, complete = true, eraseSnapshot = eraseSnapshot)
        if (sig != baseSig(pageIndex) || gen != renderGeneration || previousPayload != payloadOf(pageIndex)) {
            out.recycle()
            return
        }
        renderLru.put(renderKey(pageIndex, mode, sig, payload), out)
        renderLru.remove(partialKey(pageIndex, sig))
        currentVisualByPage[pageIndex] = mode
    }

    // ========== 三态切换 ==========

    /** 译文页（含部分完成）循环三态；仅 OCR 页在 PLAIN 与 ORIGINAL 之间切换。没有 OCR 载荷的页忽略。 */
    internal fun cycleVisual(pageIndex: Int) {
        val state = host.stateOf(pageIndex)
        val order = if (ImportedPageTranslation.hasTranslatedOverlay(state) && !host.isOcrOnlyMode()) {
            listOf(
                TranslationCacheManager.OverlayMode.PLAIN,
                TranslationCacheManager.OverlayMode.ORIGINAL,
                TranslationCacheManager.OverlayMode.TRANSLATED,
            )
        } else if (host.hasOcr(pageIndex)) {
            listOf(
                TranslationCacheManager.OverlayMode.PLAIN,
                TranslationCacheManager.OverlayMode.ORIGINAL,
            )
        } else return
        val cur = order.indexOf(currentVisual(pageIndex)).let { if (it < 0) 0 else it }
        val next = order[(cur + 1) % order.size]
        currentVisualByPage[pageIndex] = next
        host.bumpVersion()
        host.onVisualChanged(pageIndex)
        if (host.isWebtoonActive() && next != TranslationCacheManager.OverlayMode.PLAIN && webtoonCachedBitmap(pageIndex) == null) {
            prewarmWebtoon(pageIndex)
        }
    }

    /** 当前页显示态（成功/部分完成页默认译文，其余有 OCR 默认原文，否则原图）。 */
    internal fun currentVisual(pageIndex: Int): TranslationCacheManager.OverlayMode =
        currentVisualByPage[pageIndex]?.let { stored ->
            if (host.isOcrOnlyMode() && stored == TranslationCacheManager.OverlayMode.TRANSLATED) {
                TranslationCacheManager.OverlayMode.ORIGINAL
            } else stored
        } ?: when {
            ImportedPageTranslation.hasTranslatedOverlay(host.stateOf(pageIndex)) && !host.isOcrOnlyMode() ->
                TranslationCacheManager.OverlayMode.TRANSLATED
            host.hasOcr(pageIndex) -> TranslationCacheManager.OverlayMode.ORIGINAL
            else -> TranslationCacheManager.OverlayMode.PLAIN
        }

    // ========== Webtoon 译图缓存与预热 ==========

    /** Webtoon 单槽半成品缓存（最多保留 1 页，不挤占 64MB webtoonLru）。 */
    private data class WebtoonPartialEntry(
        val page: Int,
        val targetWidth: Int,
        val sig: String,
        val bitmap: Bitmap,
    )

    private val webtoonPartialLock = Any()
    private var webtoonPartial: WebtoonPartialEntry? = null

    internal fun putWebtoonPartial(page: Int, targetWidth: Int, sig: String, bitmap: Bitmap) {
        synchronized(webtoonPartialLock) {
            webtoonPartial = WebtoonPartialEntry(page, targetWidth, sig, bitmap)
        }
    }

    internal fun clearWebtoonPartial(page: Int? = null) {
        synchronized(webtoonPartialLock) {
            val cur = webtoonPartial ?: return
            if (page == null || cur.page == page) {
                webtoonPartial = null
            }
        }
    }

    /** Webtoon 模式下计算缩放译图的安全超采样倍率：放大低清页时保持译文清晰，同时限制总像素 ≤ 6M 防 OOM。 */
    private fun webtoonSafeRenderScale(srcW: Int, srcH: Int, targetW: Int): Float {
        if (srcW <= 0 || srcH <= 0 || targetW <= srcW) return 1f
        val wanted = (targetW.toFloat() / srcW).coerceIn(1f, MAX_RENDER_SCALE)
        val maxByPixels = kotlin.math.sqrt(6_000_000.0 / (srcW.toLong() * srcH).coerceAtLeast(1L)).toFloat()
        return minOf(wanted, maxByPixels).coerceAtLeast(1f)
    }

    internal suspend fun renderWebtoonPartialBitmap(
        pageIndex: Int,
        fullSource: Bitmap,
        bubbles: List<TranslatedBubble>,
        cfg: TranslationCacheManager.OverlayConfig,
        det: DetEngine,
        partialSnapshot: PersistedEraseSnapshot?,
    ): Bitmap? {
        val target = host.webtoonTargetWidth()
        if (target <= 0 || fullSource.isRecycled) return null
        val src = host.loadWebtoon(pageIndex) ?: return null
        val fullW = fullSource.width.coerceAtLeast(1)
        val scale = src.width.toFloat() / fullW
        val scaled = if (scale != 1f && scale > 0f) bubbles.map { it.scaledBy(scale) } else bubbles
        val outScale = webtoonSafeRenderScale(src.width, src.height, target)
        val ctx = currentCoroutineContext()
        return runCatching {
            if (partialSnapshot != null && partialSnapshot.eraseMode != 0) {
                renderBubbles(
                    original = fullSource,
                    bubbles = bubbles,
                    mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                    cfg = cfg,
                    base = ReaderSuperResolution.SrBase(src, src.width.toFloat() / fullW, "webtoon-partial"),
                    det = det,
                    renderScale = (src.width.toFloat() / fullW) * outScale,
                    complete = true,
                    check = { ctx.ensureActive() },
                    preserveBaseSize = outScale <= 1.05f,
                    eraseSnapshot = partialSnapshot,
                )
            } else {
                renderBubbles(
                    original = src,
                    bubbles = scaled,
                    mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                    cfg = cfg,
                    base = null,
                    det = det,
                    renderScale = outScale,
                )
            }
        }.getOrNull()
    }

    /** Webtoon 译图/原文覆盖层缓存（key = [webtoonKey]，含模式、底图签名与上屏宽度）。 */
    private val webtoonLru = object : LruCache<RenderKey, Bitmap>(WEBTOON_CACHE_KB) {
        override fun sizeOf(key: RenderKey, value: Bitmap) =
            value.allocationByteCount.coerceAtLeast(value.rowBytes * value.height) / 1024
    }

    private var webtoonPrewarmJob: Job? = null

    /**
     * Webtoon 适配器同步取图（IO 线程安全）：该页当前三态下**已渲染好**的覆盖层图，无则 null → 适配器回落原图。
     * 只读缓存，不做渲染（渲染由 [renderWebtoonInto] / [prewarmWebtoon] 在后台完成）。
     *
     * ⚠️ 查询宽度必须与渲染时用的列表宽度一致（见 [webtoonKey]）：
     *    旋转/分屏/连续滚动缩放后宽度变了就查不到旧图，于是回落到原图、由预热按新宽度重渲。
     */
    internal fun webtoonCachedBitmap(pageIndex: Int): Bitmap? {
        val target = host.webtoonTargetWidth()
        if (target <= 0) return null
        val sig = baseSig(pageIndex)
        if (host.stateOf(pageIndex) == ImportedPageTranslation.STATE_TRANSLATING &&
            !host.isOcrOnlyMode() &&
            currentVisualByPage[pageIndex] != TranslationCacheManager.OverlayMode.PLAIN
        ) {
            val partial = synchronized(webtoonPartialLock) { webtoonPartial }
            if (partial != null && partial.page == pageIndex && partial.targetWidth == target && partial.sig == sig) {
                return partial.bitmap
            }
        }
        val overlayMode = host.webtoonOverlayModeFor(pageIndex) ?: return null
        val payload = payloadOf(pageIndex)
        val exact = webtoonLru.get(webtoonKey(pageIndex, overlayMode, sig, target, payload))
        if (exact != null) return exact
        // 捏合缩放提交 / 宽度刚变而新宽度译图仍在后台预热时，临时回退到同页同模式同载荷的最近宽度译图，避免退回原图闪屏
        val modePrefix = "WEBTOON:${overlayMode.name}:w"
        var bestBmp: Bitmap? = null
        var bestDiff = Int.MAX_VALUE
        for ((k, bmp) in webtoonLru.snapshot()) {
            if (k.page != pageIndex || k.base != sig || k.payload != payload || !k.variant.startsWith(modePrefix)) continue
            if (bmp.isRecycled) continue
            val w = k.variant.removePrefix(modePrefix).toIntOrNull() ?: continue
            val diff = kotlin.math.abs(w - target)
            if (diff < bestDiff) {
                bestDiff = diff
                bestBmp = bmp
            }
        }
        return bestBmp
    }

    /**
     * Webtoon 模式下刚落库的一页立即渲染写入 `webtoonLru`（复用已在内存中的全尺寸原图，避免二次重解码），
     * 并把该页单页显示态重置为刚产出的 [mode]（与分页 `renderInto` 一致：重翻后自动回到译文/原文态）。
     */
    internal suspend fun renderWebtoonInto(
        pageIndex: Int,
        bubbles: List<TranslatedBubble>,
        mode: TranslationCacheManager.OverlayMode,
        fullSource: Bitmap?,
        cfg: TranslationCacheManager.OverlayConfig,
        det: DetEngine = host.lastDet,
        payload: ReaderTranslationController.RenderPayload? = payloadOf(pageIndex),
        precomputedSnapshot: PersistedEraseSnapshot? = null,
        precomputedBubbleRects: String? = null,
    ) {
        currentVisualByPage[pageIndex] = mode
        if (!host.shouldPrewarmWebtoonPage(pageIndex)) return
        if (bubbles.isEmpty()) return
        val target = host.webtoonTargetWidth()
        if (target <= 0) return
        val gen = renderGeneration
        val sig = baseSig(pageIndex)
        val key = webtoonKey(pageIndex, mode, sig, target, payload)
        // 新译文/新擦除快照写入时不短路跳过（与 renderInto 一致），避免同页重翻后沿用旧擦除结果的过期译图
        val src = host.loadWebtoon(pageIndex) ?: return
        val fullW = fullSource?.width?.takeIf { it > 0 } ?: host.originalWidthOf(pageIndex)
        val scale = if (fullW > 0) src.width.toFloat() / fullW else 1f
        val scaled = if (scale != 1f && scale > 0f) bubbles.map { it.scaledBy(scale) } else bubbles
        val ctx = currentCoroutineContext()
        var ownClean: Bitmap? = null
        val out = try {
            val source = if (mode == TranslationCacheManager.OverlayMode.ORIGINAL) {
                null
            } else if (fullSource != null && !fullSource.isRecycled) {
                fullSource
            } else if (precomputedSnapshot != null || host.eraseSession.hasSnapshot(pageIndex)) {
                ownClean = host.loadFull(pageIndex)
                ownClean
            } else {
                null
            }
            val (attached, eraseSnapshot) = if (source != null && precomputedSnapshot != null) {
                bubbles to precomputedSnapshot
            } else {
                val payloadStr = precomputedBubbleRects ?: host.rows.value[pageIndex]?.bubbleRects ?: PageTranslationCodec.bubbleRects(bubbles)
                val restored = source?.let {
                    host.eraseSession.restoreForRender(pageIndex, payloadStr, bubbles, it) { ctx.ensureActive() }
                }
                restored?.first to restored?.second
            }
            val outScale = webtoonSafeRenderScale(src.width, src.height, target)
            if (source != null && eraseSnapshot != null && eraseSnapshot.eraseMode != 0) {
                val baseScale = src.width.toFloat() / source.width
                renderBubbles(
                    original = source,
                    bubbles = attached ?: bubbles,
                    mode = mode,
                    cfg = cfg,
                    base = ReaderSuperResolution.SrBase(src, baseScale, "webtoon"),
                    det = det,
                    renderScale = baseScale * outScale,
                    complete = true,
                    check = { ctx.ensureActive() },
                    preserveBaseSize = outScale <= 1.05f,
                    eraseSnapshot = eraseSnapshot,
                )
            } else {
                renderBubbles(
                    original = src,
                    bubbles = scaled,
                    mode = mode,
                    cfg = cfg,
                    base = null,
                    det = det,
                    renderScale = outScale,
                )
            }
        } catch (oom: OutOfMemoryError) {
            LogCollector.e(TAG, "renderWebtoonInto 内存不足 page=$pageIndex", oom)
            trimMemoryCaches()
            return
        } finally {
            ownClean?.recycle()
        }
        if (gen != renderGeneration || sig != baseSig(pageIndex) || payload != payloadOf(pageIndex) || target != host.webtoonTargetWidth()) {
            out.recycle()
            LogCollector.d(TAG, "renderWebtoonInto: 渲染代次、底图、宽度或载荷已变，丢弃旧译图 page=$pageIndex")
            return
        }
        // 清理同页同显示模式下的旧宽度条目，避免重翻后缩放回退命中旧擦除/旧译图
        val modePrefix = "WEBTOON:${mode.name}:w"
        webtoonLru.snapshot().keys
            .filter { it.page == pageIndex && it.variant.startsWith(modePrefix) && it != key }
            .forEach { webtoonLru.remove(it) }
        webtoonLru.put(key, out)
    }

    /**
     * 预热 Webtoon 当前位置**上下各 [radius] 页**（以及当前屏幕内全部可见短页）的译图。
     *
     * ⚠️ 不能一次渲染全部：一本 Webtoon 可能上百页，每页译图 ~7-30MB。
     * 只渲染已翻译(SUCCESS)或仅OCR模式已有OCR的页；未翻译页不需要任何渲染（直接显示原图）。
     * 每次调用会取消上一次预热，避免快速滚动时堆积。
     */
    internal fun prewarmWebtoon(center: Int, radius: Int = ReaderTranslationController.WEBTOON_PREWARM_RADIUS) {
        webtoonPrewarmJob?.cancel()
        val total = host.pageCount()
        if (total <= 0) return
        // 渲染宽度 = 当前列表宽。0 = 还没布局，等布局后的那次预热。
        val target = host.webtoonTargetWidth()
        if (target <= 0) return

        val from = (center - radius).coerceAtLeast(0)
        val to = (center + radius).coerceAtMost(total - 1)
        val candidates = LinkedHashSet<Int>()
        if (center in 0 until total) candidates.add(center)
        for (p in host.visiblePages()) {
            if (p in 0 until total) candidates.add(p)
        }
        for (p in from..to) candidates.add(p)
        val pending = candidates.mapNotNull { p ->
            val overlayMode = host.webtoonOverlayModeFor(p) ?: return@mapNotNull null
            if (webtoonLru.get(webtoonKey(p, overlayMode, baseSig(p), target, payloadOf(p))) != null) return@mapNotNull null
            p to overlayMode
        }
        if (pending.isEmpty()) return

        webtoonPrewarmJob = scope.launch(Dispatchers.IO) {
            val gen = renderGeneration
            val cfg = host.cacheManager.getOverlayConfig(host.appPrefs)
            for ((p, overlayMode) in pending) {
                if (!isActive) break
                val row = host.rows.value[p] ?: continue
                val payload = ReaderTranslationController.RenderPayload.from(row)
                val sig = baseSig(p)
                val bubbles = if (overlayMode == TranslationCacheManager.OverlayMode.ORIGINAL) {
                    PageTranslationCodec.fromOcrRow(row, cfg.fontSize, cfg.bgColor)
                } else {
                    PageTranslationCodec.fromRow(row, cfg.fontSize, cfg.bgColor)
                } ?: continue
                // 按列表宽精确缩放解码（防超长页 OOM），再把「原图空间」的气泡坐标等比缩到上屏图
                val src = host.loadWebtoon(p) ?: continue
                val fullW = host.originalWidthOf(p)
                val scale = if (fullW > 0) src.width.toFloat() / fullW else 1f
                val scaled = if (scale != 1f && scale > 0f) bubbles.map { it.scaledBy(scale) } else bubbles
                // ⚠️ **不用超分底图**：Webtoon 页是**按列表宽精确缩放**的（超长条防 OOM），
                //    而超分产物是"原图精确 2x"，拿它当底图要重算一套缩放倍率，
                //    且 Webtoon 右下角不开放超分按钮（用户口径）。
                // Rebind against the original pixels, then map once into the sampled list base.
                // Cold caches keep the bounded legacy display path and never load a full page for erasure.
                var clean: Bitmap? = null
                val out = try {
                    clean = if (overlayMode != TranslationCacheManager.OverlayMode.ORIGINAL && host.eraseSession.hasSnapshot(p)) {
                        host.loadFull(p)
                    } else null
                    val source = clean
                    val ctx = currentCoroutineContext()
                    val restored = source?.let {
                        host.eraseSession.restoreForRender(p, row.bubbleRects, bubbles, it) { ctx.ensureActive() }
                    }
                    val attached = restored?.first
                    val eraseSnapshot = restored?.second
                    val outScale = webtoonSafeRenderScale(src.width, src.height, target)
                    if (source != null && eraseSnapshot != null && eraseSnapshot.eraseMode != 0) {
                        val baseScale = src.width.toFloat() / source.width
                        renderBubbles(
                            original = source, bubbles = attached ?: bubbles, mode = overlayMode, cfg = cfg,
                            base = ReaderSuperResolution.SrBase(src, baseScale, "webtoon"),
                            det = host.lastDet, renderScale = baseScale * outScale, complete = true,
                            check = { ctx.ensureActive() }, preserveBaseSize = outScale <= 1.05f, eraseSnapshot = eraseSnapshot
                        )
                    } else renderBubbles(
                        original = src, bubbles = scaled,
                        mode = overlayMode, cfg = cfg, base = null,
                        det = host.lastDet, renderScale = outScale,
                    )
                } catch (oom: OutOfMemoryError) {
                    LogCollector.e(TAG, "prewarmWebtoon 内存不足 page=$p", oom)
                    trimMemoryCaches()
                    break
                } finally { clean?.recycle() }
                // 代次变了 = 渲染期间替换表被改过 → 这张是旧规则的，写进去会被预热的
                // 「webtoonLru.get(p) == null」过滤永久跳过（规则再也生效不了）
                if (gen != renderGeneration || sig != baseSig(p) || payload != payloadOf(p) || target != host.webtoonTargetWidth()) {
                    out.recycle()
                    LogCollector.d(TAG, "prewarmWebtoon: 渲染代次、底图、宽度或载荷已变，丢弃旧译图 page=$p")
                    break
                }
                webtoonLru.put(webtoonKey(p, overlayMode, sig, target, payload), out)
                withContext(Dispatchers.Main) { host.onVisualChanged(p) }
            }
        }
    }

    /** 低内存或 OOM 兜底时释放可再生内存缓存（保留磁盘快照与翻译记录）。 */
    internal fun trimMemoryCaches() {
        renderLru.evictAll()
        webtoonLru.evictAll()
        clearWebtoonPartial()
        host.eraseSession.clearRamCaches()
    }

    /** 分页模式下后台预热单个已译（含部分完成）邻页，使翻页直接命中 renderLru。 */
    internal suspend fun prewarmPage(pageIndex: Int) {
        if (!host.isPageAvailable(pageIndex)) return
        if (!ImportedPageTranslation.hasTranslatedOverlay(host.stateOf(pageIndex))) return
        val visual = currentVisual(pageIndex)
        if (visual == TranslationCacheManager.OverlayMode.PLAIN) return
        if (cachedDisplayBitmap(pageIndex) != null) return
        try {
            visualBitmap(pageIndex, visual)
        } catch (oom: OutOfMemoryError) {
            LogCollector.e(TAG, "预热邻页译图内存不足 page=$pageIndex", oom)
            trimMemoryCaches()
        }
    }

    /** 缓存与模式作废（切出 Webtoon / 重新翻译后调用）。 */
    internal fun clearWebtoonCache() {
        webtoonPrewarmJob?.cancel()
        webtoonPrewarmJob = null
        webtoonLru.evictAll()
        clearWebtoonPartial()
    }

    /**
     * 为首批/半成品气泡在内存中计算 BubblePop 擦除预览快照（不落盘、复用缓存掩膜、不弹失败提示），
     * 让第一批上屏即呈现干净擦除后的气泡与真实版心排版，避免第一批出现未擦除遮罩块与气泡重叠。
     */
    internal suspend fun computePartialEraseSnapshot(
        page: Int,
        source: Bitmap,
        bubbles: List<TranslatedBubble>,
    ): PersistedEraseSnapshot? {
        if (source.isRecycled || bubbles.isEmpty()) return null
        val eraseMode = com.moe.starflow.manga.render.erase.EraserFactory.effectiveModeFromPrefs(host.appPrefs)
        if (eraseMode == com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF) return null
        if (!com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(host.appPrefs)) return null
        if (bubbles.none { it.originalGeometry != null }) return null
        // 仅当 BubblePop 掩膜已在 OCR 阶段缓存命中时才做零推理内存预览（PP 命中、RT-DETR 跳过），
        // 防止流式/分批半成品渲染拉起首次 BubblePop ORT 推理与仍在跑的 OCR 争抢 CPU。
        if (!com.moe.starflow.manga.engine.BubblePopMaskDetector.hasCachedMask(context, source)) return null
        val ctx = currentCoroutineContext()
        return runCatching {
            com.moe.starflow.manga.render.erase.EraseSnapshotPlanner.compute(
                context = context,
                sourceBitmap = source,
                regions = bubbles,
                eraseMode = eraseMode,
                bubbleModel = true,
                payloadHash = "partial",
                pixelHash = "partial",
                pageKey = "reader:${host.mangaKey}:page=$page:partial",
                showToastOnFailure = false,
                check = { ctx.ensureActive() }
            ).takeIf {
                it.eraseMode != com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF &&
                    it.entries.any { entry -> entry.accepted }
            }
        }.getOrNull()
    }
}
