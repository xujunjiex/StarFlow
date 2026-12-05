package com.moe.starflow.mangaimport.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.LruCache
import androidx.preference.PreferenceManager
import com.moe.starflow.R
import com.moe.starflow.data.ImportedPageSr
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.data.TranslationCacheUtils
import com.moe.starflow.mangaimport.data.MangaChapter
import com.moe.starflow.mangaimport.data.chapterPageNumber
import com.moe.starflow.manga.OcrLock
import com.moe.starflow.manga.TranslationCancelledException
import com.moe.starflow.manga.TranslationCircuitBreaker
import com.moe.starflow.manga.TranslateUtils
import com.moe.starflow.manga.config.MangaModeConfig
import com.moe.starflow.manga.config.MangaPageRequestMode
import com.moe.starflow.manga.config.MangaRequestPolicy
import com.moe.starflow.manga.config.RtTextDirection
import com.moe.starflow.manga.config.TranslationTextRules
import com.moe.starflow.utils.AppNotice
import com.moe.starflow.manga.engine.OcrMemoryException
import com.moe.starflow.manga.engine.DetectionBridge
import com.moe.starflow.manga.pipeline.BatchOutcome
import com.moe.starflow.manga.pipeline.BatchPipelineConfig
import com.moe.starflow.manga.pipeline.BatchPipelineHost
import com.moe.starflow.manga.pipeline.IncrementalBatchPipeline
import com.moe.starflow.manga.render.erase.EraseRenderContext
import com.moe.starflow.manga.render.OverlayRenderer
import com.moe.starflow.manga.render.readerRenderScale
import com.moe.starflow.manga.state.RegionCacheManager
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.CroppedBubble
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.OcrEngine
import com.moe.starflow.manga.types.TextBlockInfo
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.mangaimport.data.ImportedManga
import com.moe.starflow.mangaimport.reader.ReaderPageSource
import com.moe.starflow.mangaimport.reader.WebtoonViewportPolicy
import com.moe.starflow.translate.ImageTextBlock
import com.moe.starflow.translate.ImageTranslationLog
import com.moe.starflow.translate.ImageTranslationPayload
import com.moe.starflow.translate.ImageTranslatorFactory
import com.moe.starflow.translate.TranslationPicAPI
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.isLocalHeavyEngine
import com.moe.starflow.sr.SrRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import com.moe.starflow.sr.SrProcessor
import com.moe.starflow.translate.batch.ChapterJob
import com.moe.starflow.translate.batch.ChapterJobRunner
import com.moe.starflow.translate.batch.ChapterJobState
import com.moe.starflow.translate.batch.InFlightTask
import com.moe.starflow.translate.widget.BallStateManager
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.TranslationConcurrency
import com.moe.starflow.utils.TranslationExecutionMode
import com.moe.starflow.utils.TranslationBusyRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import translationapi.TranslatorFactory
import java.util.LinkedList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** 翻译阶段（供状态浮层显示进度：检测/翻译/成功/失败/队列耗尽）。 */
enum class ReaderTranslatePhase {
    DETECTING,
    TRANSLATING,
    SUCCESS,
    /** 部分气泡成功、部分失败（保留已译气泡且需醒目警告提示，不可走绿色 SUCCESS）。 */
    PARTIAL,
    FAILED,
    /** 增量队列跑完（窗口内无可翻页）—— 提示用户"翻页后继续"，随后自动消失。 */
    QUEUE_DRAINED,
}

/** 翻译按钮点击的结果，由 Activity 负责呈现（提示/浮层）。 */
sealed interface TranslateClick {
    /** 单击：**只提示，不打断**（取消必须双击）。[text] 已含页码等信息。 */
    data class Hint(val text: String) : TranslateClick
    /** 双击：已强制取消并回退到手动模式。 */
    data object CancelledToManual : TranslateClick
    /**
     * 双击：关掉的是**批量任务**（超分本章 / 翻译本章），不是页面模式 → 不变模式。
     * [text] 是给用户的收尾提示（文案按关掉的是谁）。
     */
    data class CancelledBatch(val text: String) : TranslateClick
    /** 手动模式下开始翻译当前页（已在控制器内启动）。 */
    data object StartedManual : TranslateClick
    /** 手动空闲时双击：已切到自动模式并启动队列。 */
    data object StartedAuto : TranslateClick
    /** OCR 引擎被占用（截屏翻译正在翻 / 上一次取消的任务还没退出 native）→ 提示用户稍后。 */
    data object Busy : TranslateClick
    /** 无事可做（Webtoon 模式禁用）。 */
    data object Ignored : TranslateClick
}

/**
 * 当前占着引擎的**「自动进程」**（用户口径 2026-10-01）。
 *
 * ⚠️ 存在的理由：右下角两枚单页按钮（超分 / 重新超分、翻译）以前各判各的 ——
 * 超分按钮**只看"本页自己是不是正在超分"**，于是「翻译本章 / 自动 / 增量 / 超分本章」
 * 在跑时它照常可点，点下去只是去 `OcrLock` 上排队等（单页可等几分钟），
 * 用户看到的就是「点了没反应」。翻译按钮同理漏了「超分本章」。
 * 现在两边共用这一个判据，语义也统一成**单击提示、双击关掉挡路的那个**。
 */
enum class BusySource {
    NONE,

    /** 页面模式：自动 / 增量（模式开着），或手动单页在途。 */
    PAGE_MODE,

    /** 「翻译本章」的章节任务（跑 / 暂停中）。 */
    CHAPTER_TRANSLATE,

    /** 「超分本章」的逐页任务。 */
    CHAPTER_SR,
}

/**
 * 阅读器翻译编排器：每页记录（Room）+ 渲染缓存（LRU）+ 三态 + **三种翻译模式**。
 *
 * 三种模式（[MODE_MANUAL] / [MODE_AUTO] / [MODE_AHEAD]）共用同一个**串行队列引擎**，只有窗口大小不同：
 * - 自动 = 窗口 1 页（只翻当前页）
 * - 增量 = 窗口 N 页（当前页 + 往后 N 页）
 *
 * 队列每轮都**重新读取当前页**并重算窗口，因此翻页不需要重启队列；正在翻译的那页不会被重复挑中，
 * 也不会被打断（翻完当前页才进下一轮）。
 */
/**
 * 阅读器上屏译图的**超采样倍率上限**。
 *
 * 实际倍率 = 显示宽度 / 页图宽度（见 `ReaderTranslationController.renderScaleFor`），
 * 夹在 `[1f, MAX_RENDER_SCALE]`。
 * ⚠️ **不要写死成 2f**：输出位图是 `页宽 × renderScale`，×2 就是 **4 倍像素**
 * （1080×2400 的页 → 41.5MB/张），而多数漫画页本身就比屏幕宽（倍率会夹到 1）
 * —— 无条件按 2 栅格化等于白占 4 倍内存，100MB 的 renderLru 从"装 8 张"掉到"装 2 张"。
 */
private const val MAX_RENDER_SCALE = 2f

class ReaderTranslationController(
    private val context: Context,
    private val manga: ImportedManga,
    private val scope: CoroutineScope,
) {

    /** Exact immutable content identity; status/timestamps do not change displayed paragraphs. */
    private data class RenderPayload(val source:String?,val translation:String?,val regions:String?) {
        companion object {
            fun from(row:ImportedPageTranslation)=RenderPayload(row.sourceText,row.translatedText,row.bubbleRects)
            fun from(bubbles:List<TranslatedBubble>)=RenderPayload(PageTranslationCodec.sourceText(bubbles),
                PageTranslationCodec.translatedText(bubbles),PageTranslationCodec.bubbleRects(bubbles))
        }
    }
    private data class RenderKey(val page:Int,val variant:String,val base:String,val payload:RenderPayload?=null)
    private fun payloadOf(page:Int)=rows.value[page]?.let(RenderPayload::from)

    companion object {
        private const val TAG = "ReaderTranslate"
        private const val RENDER_CACHE_KB = 100 * 1024 // 100MB 预算（原图同量级，够 3 态来回切）

        /**
         * Webtoon 译图缓存。比翻页模式小得多：Webtoon 只预热**当前位置上下几页**
         * （见 [prewarmWebtoon]），同时live的译图本就少。
         */
        private const val WEBTOON_CACHE_KB = 64 * 1024

        /** Webtoon 预热半径：当前页 ± [WEBTOON_PREWARM_RADIUS] 页。 */
        const val WEBTOON_PREWARM_RADIUS = 2

        const val MODE_MANUAL = 0
        const val MODE_AUTO = 1
        const val MODE_AHEAD = 2

        /** 队列每轮之间的等待下限，避免窗口内无活时死循环空转。 */
        private const val QUEUE_IDLE_TICK_MS = 200L

        /**
         * 等 OCR 引擎锁的最长时间 / 轮询间隔。
         *
         * ⚠️ **超时必须记失败 + 记日志**，不能静默跳过：静默跳过会让「进度在涨、什么都没翻，
         * 面板上正在翻译的卡片直接消失」且毫无线索（2026-09-28 用户报的三个症状同一个根因）。
         */
        private const val OCR_LOCK_WAIT_TIMEOUT_MS = 60_000L
        private const val OCR_LOCK_POLL_MS = 50L

        /**
         * 渲染缓存 key：载荷使用精确值，避免旧原文与新译文的分组混用。
         *
         * ⚠️ **必须带底图签名** [baseSig]：同一页在「原图底图 / 超分底图 / Anime4K 底图」下
         * 渲出来的位图是不同的，key 不带它就会把旧底图的译图当成新底图的结果返回
         * （表现为：超分做完了、译文还是在糊的原图上）。
         */
        private fun renderKey(
            pageIndex: Int,
            mode: TranslationCacheManager.OverlayMode,
            baseSig: String,
            payload: RenderPayload?,
        ) = RenderKey(pageIndex,mode.name,baseSig,payload)

        /** 首批半成品的独立缓存 key（见 [cachedDisplayBitmap]）。同样带底图签名。 */
        private fun partialKey(pageIndex: Int, baseSig: String) = RenderKey(pageIndex,"PARTIAL",baseSig)

        /**
         * Webtoon 译图 key：显示模式（译文/仅OCR原文）+ 底图签名 + **上屏目标宽**。
         *
         * ⚠️ 宽度必须进 key：同一页在旋转/分屏/连续滚动缩放后列表宽度会变，
         * 旧宽度渲染出来的译图被新行宽拉伸就是"整页糊"。换宽度后由预热按新宽度重渲。
         */
        private fun webtoonKey(
            pageIndex: Int,
            mode: TranslationCacheManager.OverlayMode,
            baseSig: String,
            targetWidth: Int,
            payload: RenderPayload?,
        ) = RenderKey(pageIndex, "WEBTOON:${mode.name}:w$targetWidth", baseSig, payload)
    }

    val version = MutableStateFlow(0L)
    val translateMode = MutableStateFlow(MODE_MANUAL)

    /** 翻译启动前的停留防抖（翻页/窗口重算都走它）。面板可调。 */
    val debounceMs = MutableStateFlow(500)

    /** 增量模式向后翻多少页（1..10）。面板可调。 */
    val aheadPages = MutableStateFlow(5)

    /** 队列正在翻译的页（-1 = 空闲）。供状态浮层显示"正在翻译第 N 页"。 */
    val queuePage = MutableStateFlow(-1)

    /** 前台单页/自动/增量流水线此刻真正持有 OCR 锁的页；整章任务由 ChapterJobRunner 单独跟踪。 */
    private val foregroundOcrPages = ConcurrentHashMap.newKeySet<Int>()

    private val db = com.moe.starflow.library.LibrarySessions.current(context)
    private val dao = db.importedPageTranslationDao()
    private val cacheManager = TranslationCacheManager(context)
    private val rows = MutableStateFlow<Map<Int, ImportedPageTranslation>>(emptyMap())

    private val appPrefs get() = PreferenceManager.getDefaultSharedPreferences(context)
    private val customPrefs get() = CustomPreference.getInstance(context)

    /** 当前全局执行模式：仅 OCR 时仍跑阅读器的手动/自动/增量调度，但跳过翻译阶段。 */
    fun isOcrOnlyMode(): Boolean = TranslationExecutionMode.isOcrOnly(context)

    /** 图片模式：图片接口结果有坐标就画回原图，无坐标则用文本弹窗。 */
    fun isImageMode(): Boolean = TranslationExecutionMode.isImage(context)

    /** 图片接口实例（按 Pic_API/Custom_Pic_API 指纹复用；配置变化时重建）。 */
    private var picTranslator: TranslationPicAPI? = null
    private var picTranslatorKey: String = ""

    /**
     * 图片接口只返回文本时的 UI 回调；由 Activity 挂载，`unbindUi()` 清空。
     * 参数为页号和**可显示的整段译文**（无 [N] 前缀）。
     */
    @Volatile
    var onImageText: (page: Int, text: String) -> Unit = { _, _ -> }

    private fun imageTranslator(): TranslationPicAPI? {
        val key = "${appPrefs.getInt("Pic_API", 0)}:${appPrefs.getInt("Custom_Pic_API", 0)}"
        if (picTranslator == null || key != picTranslatorKey) {
            picTranslator?.release()
            picTranslator = ImageTranslatorFactory.create(context, customPrefs)
            picTranslatorKey = key
            LogCollector.d(
                TAG,
                "图片翻译接口已重建 provider=${ImageTranslatorFactory.providerId(customPrefs)} key=$key",
            )
        }
        return picTranslator
    }

    /**
     * 「译文替换表」的原始存储串（指纹，**不解析 JSON**）：它一变就说明规则被改过。
     * 见 [refreshIfRulesChanged] —— 替换表在**渲染时**套用，改了就必须作废已渲染的译图。
     */
    private fun rulesRaw(): String =
        appPrefs.getString(TranslationTextRules.KEY_REPLACEMENTS, "").orEmpty()

    private var appliedRulesRaw: String = rulesRaw()

    /** 渲染期参数指纹（不含替换表；替换表由 [refreshIfRulesChanged] 单独负责）。 */
    private fun renderParamsRaw(): String {
        val config = cacheManager.getOverlayConfig(appPrefs)
        return TranslationCacheManager.overlayRenderFingerprint(
            config,
            appPrefs.getString("Custom_Result_Font", "").orEmpty()
        )
    }

    private var appliedRenderParamsRaw: String = renderParamsRaw()

    /**
     * 设置页/悬浮窗改了字号、字距、行距、对齐、颜色等渲染参数 → 作废已渲染译图。
     * 译文数据不动，随后由宿主重渲染当前页，不调用 OCR/翻译。
     */
    fun refreshIfRenderParamsChanged(): Boolean {
        val now = renderParamsRaw()
        if (now == appliedRenderParamsRaw) return false
        appliedRenderParamsRaw = now
        invalidateRenders()
        LogCollector.d(TAG, "渲染参数已变更 → 作废已渲染译图（代次 $renderGeneration）")
        return true
    }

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

    /**
     * 替换表变过 → 作废所有已渲染译图（分页 `renderLru` + Webtoon `webtoonLru`），并让在途渲染作废。
     *
     * ⚠️ 为什么需要它：替换表是**渲染时**套用的（译文只存文本，overlay 后期才画），
     * 所以「改完规则不用重翻」；但已渲染好的位图还在缓存里，不作废就永远看不到新规则。
     * 调用方（阅读器 `onStart`）拿到 true 后触发重渲染，译文从数据库行重建 —— **不调翻译 API**。
     */
    fun refreshIfRulesChanged(): Boolean {
        val now = rulesRaw()
        if (now == appliedRulesRaw) return false
        appliedRulesRaw = now
        renderGeneration++
        // 在途任务先取消：它们的产物已按旧规则渲染，写回缓存就是脏数据
        webtoonPrewarmJob?.cancel()
        webtoonPrewarmJob = null
        partialJob?.cancel()
        partialJob = null
        renderLru.evictAll()
        superResolution.invalidateBaseCache()
        clearWebtoonCache()
        LogCollector.d(TAG, "译文替换表已变更 → 作废已渲染译图（代次 $renderGeneration），等待重渲染")
        return true
    }

    /**
     * 作废已渲染译图（**渲染期参数**变了就用它：字号 / 自动字号 / 颜色 / 字距行距 / 合并重叠…）。
     *
     * ⚠️ 这些参数**不在 `renderLru` 的 key 里**（key 绑定页、模式、底图和载荷），所以改完不作废，
     * 屏幕上永远还是旧字号 —— 面板里的字号滑块必须调它。
     * 与 [refreshIfRulesChanged] 同一套动作（代次 +1、取消在途、清两级缓存），只是不做规则比较。
     */
    fun invalidateRenders() {
        renderGeneration++
        webtoonPrewarmJob?.cancel()
        webtoonPrewarmJob = null
        partialJob?.cancel()
        partialJob = null
        renderLru.evictAll()
        // 底图签名里含 Anime4K 档位 → 档位变了缓存里那份底图就不再对应当前设置
        superResolution.invalidateBaseCache()
        clearWebtoonCache()
        LogCollector.d(TAG, "渲染参数已变更 → 作废已渲染译图（代次 $renderGeneration）")
    }

    /** Captured physical library, kind and UUID. Titles do not affect processing identity. */
    private val mangaKey: String = manga.translationKey

    private val superResolution = ReaderSuperResolution(
        context, manga, scope,
        source = object : ReaderSuperResolution.Source {
            override val pageSource get() = ownSource
            override fun loadFull(page: Int) = this@ReaderTranslationController.loadFull(page)
            override fun isAvailable(page: Int) = sourcePageAvailable(page)
        },
        host = object : ReaderSuperResolution.Host {
            override val uiAttached get() = this@ReaderTranslationController.uiAttached
            override suspend fun onBaseChanged(page: Int) = onSrBaseChanged(page)
            override fun evictPageRenders(page: Int) = this@ReaderTranslationController.evictPageRenders(page)
            override fun clearWebtoonCache() = this@ReaderTranslationController.clearWebtoonCache()
            override suspend fun evictAllRendersForChapter() = this@ReaderTranslationController.evictAllRendersForChapter()
            override fun onVisual() = this@ReaderTranslationController.onVisual()
            override fun onSrNotice(text: String, isError: Boolean) = this@ReaderTranslationController.onSrNotice(text, isError)
            override fun onSrProgress(page: Int, running: Boolean) = this@ReaderTranslationController.onSrProgress(page, running)
        },
    )

    private val renderLru = object : LruCache<RenderKey, Bitmap>(RENDER_CACHE_KB) {
        override fun sizeOf(key: RenderKey, value: Bitmap) =
            value.allocationByteCount.coerceAtLeast(value.rowBytes * value.height) / 1024
    }

    /** 各页当前三态（内存态）。并发安全（IO 页图提供者 + 主线程切换都会读写）。 */
    private val currentVisualByPage = ConcurrentHashMap<Int, TranslationCacheManager.OverlayMode>()

    // Super-resolution state and work belong to the book-owned component. The facade keeps
    // its public types and delegates so readers and notification sources retain the same API.
    enum class SrAction {
        /** 超分功能关闭 → 整个按钮不显示（用户口径） */
        HIDDEN,

        /** 正在超分 → 置灰 */
        BUSY,

        /** 未超分（或该页是别的模型超的）→ 点击 = 用当前模型超分（覆盖） */
        ENHANCE,

        /** 已超分、正显示超分底图 → 点击 = 切回原图（文件保留） */
        SHOW_ORIGINAL,

        /** 已超分、正显示原图 → 点击 = 切回超分底图 */
        SHOW_SR,
    }

    sealed interface SrClickResult {
        /** 动作成功：切了显示态，或超分产出并已切到超分底图 */
        data class Done(val action: SrAction) : SrClickResult

        /** 超分没成功 —— [message] 已经是**可直接展示的完整原因**（本地化 + 带参数） */
        data class Failed(val message: String) : SrClickResult
    }

    fun isSrVisualOn(pageIndex: Int): Boolean = superResolution.isSrVisualOn(pageIndex)
    private fun baseSig(pageIndex: Int): String = superResolution.baseSig(pageIndex)
    private suspend fun srBaseFor(pageIndex: Int, space: Bitmap, spaceWidth: Int) =
        superResolution.srBaseFor(pageIndex, space, spaceWidth)
    suspend fun warmSrBase(pageIndex: Int) = superResolution.warmSrBase(pageIndex)
    suspend fun srPreviewFor(pageIndex: Int, targetWidth: Int): Bitmap? =
        superResolution.srPreviewFor(pageIndex, targetWidth)
    fun srActionOf(pageIndex: Int): SrAction = superResolution.srActionOf(pageIndex)
    fun hasSrResult(pageIndex: Int): Boolean = superResolution.hasSrResult(pageIndex)
    fun srBaseOn(pageIndex: Int): Boolean = superResolution.srBaseOn(pageIndex)
    suspend fun toggleSrBase(pageIndex: Int): SrAction = superResolution.toggleSrBase(pageIndex)
    suspend fun deleteSrResult(pageIndex: Int, dropRecord: Boolean = false): Boolean =
        superResolution.deleteSrResult(pageIndex, dropRecord)
    suspend fun clearChapterSr(chapter: MangaChapter, chapterIndex: Int) =
        superResolution.clearChapterSr(chapter, chapterIndex)
    suspend fun onSrButtonClicked(pageIndex: Int): SrClickResult = superResolution.onSrButtonClicked(pageIndex)
    fun srRecords(): List<ImportedPageSr> = superResolution.srRecords()
    fun srSuccessCount(from: Int, to: Int): Int = superResolution.srSuccessCount(from, to)
    fun srPages(): Set<Int> = superResolution.srPages()
    val srVersion: MutableStateFlow<Long> get() = superResolution.srVersion
    suspend fun srChapterAvailability(pages: List<Int>, request: SrRequest): Triple<Int, Int, Int> =
        superResolution.srChapterAvailability(pages, request)
    private fun startAutoSr(page: Int): Job? = superResolution.startAutoSr(page)
    private fun maybeStartSrAfterTranslate(page: Int) { startAutoSr(page) }

    private fun evictPageRenders(pageIndex: Int) {
        renderLru.snapshot().keys.filter { it.page == pageIndex }.forEach { renderLru.remove(it) }
        webtoonLru.snapshot().keys.filter { it.page == pageIndex }.forEach { webtoonLru.remove(it) }
        clearWebtoonPartial(pageIndex)
    }

    private suspend fun evictAllRendersForChapter() = withContext(Dispatchers.Main) {
        renderLru.evictAll()
        clearWebtoonCache()
        if (uiAttached) onVisual()
    }

    private suspend fun onSrBaseChanged(pageIndex: Int) {
        evictPageRenders(pageIndex)
        clearWebtoonCache()
        withContext(Dispatchers.Main) {
            if (uiAttached && pageIndex == currentPageProvider()) onVisual()
        }
    }

    // ========== 宿主注入（避免控制器反向依赖 Activity / ReaderPageSource） ==========

    // ⚠️ 默认就走**自持数据源**（而不是 { null }）：后台任务/通知栏进来时 Activity 没 bind，
    // 用 { null } 的话每一页都会"原图加载失败"（静默 → 全页标失败 → 队列跳过 → 看着像没反应）
    // ⚠️ 这几个 lambda 都是**主线程写（bind/unbindUi）、应用级后台任务读**，
    // 必须 @Volatile：否则（JMM 无 happens-before）unbindUi() 之后后台仍可能看到旧 lambda
    // → 继续调用已销毁 Activity 的页图加载器/浮层回调（正是这段注释声称要避免的泄漏）。
    @Volatile private var loadFull: (Int) -> Bitmap? = { ownSource.loadFull(it) }
    @Volatile private var loadError: (Int) -> String? = { ownSource.pageError(it) }
    @Volatile private var loadWebtoon: ((Int) -> Bitmap?)? = null
    @Volatile private var originalWidthOf: ((Int) -> Int)? = null
    /** 连续滚动列表当前宽度（px）；0 = 未知（未绑定/未布局）。译图缓存 key 的一环。 */
    @Volatile private var webtoonTargetWidth: () -> Int = { 0 }
    /** 宿主当前是否处于连续滚动（Webtoon）阅读模式。 */
    @Volatile private var webtoonModeProvider: () -> Boolean = { false }
    /** 连续滚动当前屏幕内的可见页号列表（升序）；分页模式可留空。 */
    @Volatile private var visiblePagesProvider: () -> List<Int> = { emptyList() }
    /** 连续滚动是否正在拖动/惯性滑行/双指缩放（期间队列暂缓取页，停稳后再防抖）。 */
    @Volatile private var scrollBusyProvider: () -> Boolean = { false }
    @Volatile private var currentPageProvider: () -> Int = { -1 }
    @Volatile private var pageCount: () -> Int = { 0 }

    /**
     * 阅读器 UI 是否还挂着。
     *
     * 章节批量任务是**应用级后台任务**：阅读器关掉之后它照跑（前台服务显示进度），
     * 但那时不该再渲染上屏、也不该往状态浮层推消息 —— 渲染产物没人看，纯烧 CPU 和渲染缓存。
     */
    @Volatile
    var uiAttached: Boolean = false
        private set

    /**
     * 是否**曾经**被阅读器挂上过。
     *
     * ⚠️ 用途：`ReaderTranslationHub` 的收集协程订阅 `chapterJobs` 时会**立刻收到一次当前值**，
     * 而那一刻 Activity 还在 `bind()` 之前（`uiAttached` 仍是 false）→ 会把**刚创建**的控制器
     * 当场 `releaseIfIdle` 回收掉，Activity 手上留下一个已经 `shutdownAll()` 的实例，
     * 下次再进阅读器又新建一个（日志里能看到"创建→回收→再创建"）。
     * 所以回收必须等它至少被挂过一次。
     */
    @Volatile
    var everAttached: Boolean = false
        private set

    /**
     * 是否已被 [shutdownAll] 关掉（hub 回收后就**不能再 bind**）。
     *
     * ⚠️ 竞态：`controllerFor()` 与 Activity 的 `bind()` 之间，hub 的收集协程可能判定
     * 「无 UI 且无任务」把它回收（那一刻 `uiAttached` 还是 false）→ Activity 手上留一个已关实例，
     * 之后「翻译本章」全都不动。阅读器 bind 后自检这个标志并换一个新实例即可闭合窗口。
     */
    @Volatile
    var closed: Boolean = false
        private set

    /**
     * 后台任务自己读页图用的数据源。
     *
     * ⚠️ 必须有它：以前页图靠 Activity `bind(loadFull = { source.loadFull(it) })` 注入，
     * 阅读器一关这个 lambda 就指向已销毁的 Activity（既拿不到图、又把 Activity 泄漏住）。
     * 后台任务改成用这条**自持**数据源后，OCR 阶段与 UI 完全解耦。
     */
    /** Read the captured immutable index without creating a reader during shutdown or deletion. */
    private val unavailableSourcePages: Set<Int> by lazy {
        if (manga.sourceIndexPath.isBlank()) emptySet() else runCatching {
            val session = com.moe.starflow.library.LibrarySessions.forLocation(context, manga.libraryLocationId)
            val index = com.moe.starflow.mangaimport.data.MangaSourceIndex.load(session, manga.sourceIndexPath)
                ?: error("Source index unavailable")
            index.pages.mapIndexedNotNull { i, page ->
                i.takeIf { page.missing || page.path in index.problems }
            }.toSet()
        }.getOrElse { (0 until manga.pageCount).toSet() }
    }
    private fun sourcePageAvailable(page: Int) = page !in unavailableSourcePages

    private val ownSource: ReaderPageSource by lazy {
        ownSourceCreated = true
        ReaderPageSource(manga.isArchive, manga.localRoot, isPdf = manga.isPdf)
    }

    /**
     * 自持数据源**有没有被创建过**。
     *
     * ⚠️ 收尾时不能直接 `ownSource.close()`：那会触发 lazy 初始化 —— 对 PDF 是"白解析整本 PDF
     * 只为立刻关掉它"，对目录/zip 是白列一次目录。只在真用过时才关。
     */
    @Volatile private var ownSourceCreated = false

    /**
     * 阅读区宽度（px）。**0 = 未知**（未绑定 / 已解绑）→ [renderScaleFor] 退化成 1f。
     *
     * 用途：算上屏译图的超采样倍率（显示宽 / 页图宽）。解绑后必须归零，
     * 否则后台任务会按已销毁 Activity 的宽度去渲染。
     */
    @Volatile
    private var displayWidthProvider: () -> Int = { 0 }

    @Volatile
    private var chaptersProvider: () -> List<MangaChapter> = {
        if (ownSourceCreated) ownSource.chapters else emptyList()
    }

    /** 页图 / 当前页 / 总页数 由 Activity 注入。 */
    fun bind(
        loadFull: (Int) -> Bitmap?,
        currentPage: () -> Int,
        pageCount: () -> Int,
        displayWidth: () -> Int = { 0 },
        pageError: (Int) -> String? = { ownSource.pageError(it) },
        chapters: () -> List<MangaChapter> = { if (ownSourceCreated) ownSource.chapters else emptyList() },
    ) {
        this.loadFull = loadFull
        this.loadError = pageError
        this.currentPageProvider = currentPage
        this.pageCount = pageCount
        this.displayWidthProvider = displayWidth
        this.chaptersProvider = chapters
        this.uiAttached = true
        this.everAttached = true
    }

    /**
     * 上屏译图的超采样倍率 = **显示宽度 / 坐标空间宽度**，夹在 `[1f, MAX_RENDER_SCALE]`。
     *
     * 为什么要按显示宽度算（而不是恒定 2f）：倍率的意义是"译文最终会在屏幕上被放大多少"。
     * 页图本来就比屏幕宽 → 只缩不放 → 1f 就够（按 2f 渲染纯属白占 4 倍像素）；
     * 低分辨率页（800px 显示在 1080px 屏上）→ 1.35 → 文字按最终分辨率栅格化才不糊。
     */
    private fun renderScaleFor(spaceWidth: Int): Float {
        val dw = displayWidthProvider()
        if (dw <= 0 || spaceWidth <= 0) return 1f
        return (dw.toFloat() / spaceWidth).coerceIn(1f, MAX_RENDER_SCALE)
    }

    /**
     * 阅读器关闭：解除 UI 绑定，**保留后台章节任务**。
     *
     * ⚠️ 必须把 [loadFull] 换回自持数据源、把 UI 回调清空：不然后台任务会继续调用
     * 已销毁 Activity 的页图加载器与状态浮层（泄漏 + 往桌面贴芯片）。
     */
    fun unbindUi() {
        val lastChapters = runCatching { chaptersProvider() }.getOrDefault(emptyList())
        uiAttached = false
        loadFull = { ownSource.loadFull(it) }
        loadError = { ownSource.pageError(it) }
        chaptersProvider = { lastChapters.ifEmpty { if (ownSourceCreated) ownSource.chapters else emptyList() } }
        loadWebtoon = null
        originalWidthOf = null
        webtoonTargetWidth = { 0 }
        webtoonModeProvider = { false }
        visiblePagesProvider = { emptyList() }
        scrollBusyProvider = { false }
        displayWidthProvider = { 0 }
        currentPageProvider = { -1 }
        pageCount = { ownSource.size }
        onVisual = {}
        onPageVisual = { onVisual() }
        onPhase = { _, _ -> }
        onSrNotice = { _, _ -> }
        onSrProgress = { _, _ -> }
        onImageText = { _, _ -> }
    }

    /**
     * Webtoon 页图来源：上屏解码器 + 原图宽查询 + 当前列表宽度 + 视口状态提供者。
     *
     * ⚠️ 不能用 [loadFull]：Webtoon 页可能是 1080×12000 的超长条，全解析一页就 50MB+，
     * 而 Webtoon 显示宽度只有屏宽 —— 必须按屏宽精确缩放，再把气泡坐标等比缩回去。
     *
     * [targetWidth] 是渲染 key 的一部分：连续滚动缩放后列表变宽，译图必须按新宽度重渲。
     */
    fun bindWebtoonSource(
        loadWebtoon: (Int) -> Bitmap?,
        originalWidth: (Int) -> Int,
        targetWidth: () -> Int = { 0 },
        isWebtoonMode: () -> Boolean = { false },
        visiblePages: () -> List<Int> = { emptyList() },
        isScrollBusy: () -> Boolean = { false },
    ) {
        this.loadWebtoon = loadWebtoon
        this.originalWidthOf = originalWidth
        this.webtoonTargetWidth = targetWidth
        this.webtoonModeProvider = isWebtoonMode
        this.visiblePagesProvider = visiblePages
        this.scrollBusyProvider = isScrollBusy
    }

    private fun isWebtoonActive(): Boolean = uiAttached && webtoonModeProvider()

    /** 该页当前是否在用户屏幕上可见（分页模式为当前页，Webtoon 为屏幕内任一可见页）。 */
    private fun isPageVisibleOnScreen(page: Int): Boolean {
        if (!uiAttached) return false
        if (webtoonModeProvider()) {
            val visible = visiblePagesProvider()
            return if (visible.isNotEmpty()) page in visible else page == currentPageProvider()
        }
        return page == currentPageProvider()
    }

    /** Webtoon 模式下刚落库的页是否应立即渲染进 `webtoonLru`（屏幕可见页或邻近预热半径内）。 */
    private fun shouldPrewarmWebtoonPage(page: Int): Boolean {
        if (!isWebtoonActive()) return false
        if (isPageVisibleOnScreen(page)) return true
        val cur = currentPageProvider()
        return cur >= 0 && kotlin.math.abs(page - cur) <= WEBTOON_PREWARM_RADIUS
    }

    /** Webtoon 该页当前需要从 `webtoonLru` 取的覆盖层模式（PLAIN / 无数据时返回 null，直接显原图）。 */
    private fun webtoonOverlayModeFor(pageIndex: Int): TranslationCacheManager.OverlayMode? {
        val visual = currentVisual(pageIndex)
        if (visual == TranslationCacheManager.OverlayMode.PLAIN) return null
        return when (visual) {
            TranslationCacheManager.OverlayMode.TRANSLATED ->
                if (ImportedPageTranslation.hasTranslatedOverlay(stateOf(pageIndex))) visual else null
            TranslationCacheManager.OverlayMode.ORIGINAL ->
                if (hasOcr(pageIndex) || ImportedPageTranslation.hasTranslatedOverlay(stateOf(pageIndex))) visual else null
            else -> null
        }
    }

    // ========== 队列引擎 ==========

    /** 队列引擎是否在跑（用于状态浮层/按钮文案）。 */
    private var queueJob: Job? = null

    /**
     * 阅读器前台路径（手动 / 自动 / 增量）在途任务的取消信号集合。
     *
     * ⚠️ **章节批量任务刻意不用它**，各自持一个"永远不会被 [cancelAll] 触碰"的标志 ——
     * 共用一份会出两个方向的错，详见 [ReaderCancelSignals] 的类注释（其中一个是
     * "翻译本章一页都翻不出来"这种静默重故障）。
     */
    private val readerCancel = ReaderCancelSignals()

    /** 翻译面板是否打开：打开时暂停队列（用户在调设置，不该后台继续翻），关闭时恢复。 */
    private var panelOpen = false

    /** 已切到后台（onStop）：暂停队列但**保留模式**，回前台自动恢复。 */
    private var backgroundPaused = false

    /**
     * 切到后台：暂停队列与在途翻译，**保留翻译模式**。
     *
     * ⚠️ 必须做：队列挂在 `lifecycleScope` 上，`onStop` 并不会取消它 ——
     * 按 Home / 息屏后 OCR + 翻译 + HyMT2 推理会整段在后台跑，
     * 而且常驻状态芯片（`TYPE_APPLICATION_OVERLAY` 系统窗口）会一直盖在别的应用上。
     */
    fun pauseForBackground() {
        if (backgroundPaused) return
        backgroundPaused = true
        cancelEverything()
    }

    /** 回到前台：恢复队列（模式不变）。 */
    fun resumeFromBackground() {
        if (!backgroundPaused) return
        backgroundPaused = false
        setPageModeBusy(translateMode.value != MODE_MANUAL)
        restartQueue()
    }

    private var manualJob: Job? = null
    @Volatile private var pageModeBusyHeld = false

    @Synchronized private fun setPageModeBusy(active: Boolean) {
        if (active && !pageModeBusyHeld) {
            pageModeBusyHeld = true
            TranslationBusyRegistry.enter()
        } else if (!active && pageModeBusyHeld) {
            pageModeBusyHeld = false
            TranslationBusyRegistry.exit()
        }
    }

    /** 切换模式。离开手动模式会启动队列；回到手动模式会停止队列。 */
    fun setMode(mode: Int) {
        if (translateMode.value == mode) return
        // 切模式时先让旧页面任务退出。只 cancel Job 会留下仍在执行的请求和旧页状态；
        // cancelEverything 同时置取消标志，锁由原任务的 finally 在 native 真正返回后释放。
        cancelEverything()
        setPageModeBusy(mode != MODE_MANUAL)
        translateMode.value = mode
        restartQueue()
        version.value += 1
    }

    /**
     * 翻译面板开合。
     * - 打开：**暂停并回退到手动模式**（用户要调设置，后台不该继续烧）
     * - 关闭：恢复队列（模式已是手动则不动）—— 即"翻译要等退出面板后才开始"
     *
     * ⚠️ 本方法**不负责提示**：「回退到手动」的提示由宿主按回退前的模式判断
     * （见阅读器 `onPanelOpened`）。放在这里的话，判据会是"原本有没有任务在跑"，
     * 而最需要提示的那种情况（面板打开前本来就是手动、队列空闲）恰好不满足。
     */
    fun setPanelOpen(open: Boolean) {
        if (panelOpen == open) return
        panelOpen = open
        if (open) {
            pauseToManual()
        } else {
            restartQueue()
        }
    }

    /**
     * 阅读器关闭时调用：停掉自动/增量队列与在途手动翻译、回退手动、解除 UI 绑定
     * —— 但**保留章节批量任务**（那是应用级后台任务，用户明确要求它继续跑）。
     *
     * 不弹提示，提示由调用方决定（见阅读器 `onDestroy`）。
     */
    @Volatile var awaitingUiRecreation: Boolean = false
        private set

    fun endRecreationHold(expired:Boolean=false) {
        awaitingUiRecreation = false
        if(expired)eraseSession.clear()
    }

    fun onReaderClosed(recreating: Boolean = false) {
        awaitingUiRecreation = recreating
        if (!recreating) eraseSession.clear()
        superResolution.cancelPageTasks()
        cancelEverything()
        // 章节翻译和超分均由应用级宿主持有；关闭阅读器只解除 UI，通知栏继续提供控制。
        translateMode.value = MODE_MANUAL
        setPageModeBusy(false)
        version.value += 1
        unbindUi()
    }

    /** 彻底停掉（连章节批量任务一起）—— 换书 / 控制器被回收时用。 */
    suspend fun shutdownAndJoin() {
        closed = true
        val running = listOfNotNull(queueJob, manualJob, partialJob, webtoonPrewarmJob) + superResolution.cancelPageTasks()
        running.forEach { it.cancel() }
        superResolution.cancelChaptersAndJoin()
        chapterRunner.shutdownAndJoin()
        shutdownAll()
        running.forEach { it.join() }
    }

    fun shutdownAll() {
        eraseSession.revokeAll()
        superResolution.stopPageWork()
        closed = true
        picTranslator?.release()
        picTranslator = null
        cancelEverything()
        chapterContextHistories.clear()
        cancelSrChapterJob()
        chapterRunner.shutdown()
        translateMode.value = MODE_MANUAL
        setPageModeBusy(false)
        version.value += 1
        unbindUi()
        // ⚠️ 数据源自持的文件句柄要一起释放：PDF 的 `PdfRenderer` 占着一个 FD（有限资源），
        //    而控制器是**应用级缓存**（`ReaderTranslationHub`），不关就会随"开过的书"一路累积。
        //    放在 `unbindUi()` 之后：那里刚把 loadFull 换回 ownSource，先关再换就白关了。
        //    ⚠️ 只在**真创建过**时才关（见 [ownSourceCreated]）：直接 close() 会触发 lazy 初始化，
        //       对 PDF 等于"进程收尾时白解析整本 PDF 再立刻关掉"。
        if (ownSourceCreated) com.moe.starflow.library.LibrarySessions.release { ownSource.close() }
    }

    /**
     * 停止一切在途翻译并回退到手动模式。
     *
     * ⚠️ **曾经**这里靠 `wasActive`（原本有没有在跑）决定要不要回调 `onPaused` 弹提示，结果
     * 最需要提示的那种情况——面板打开前本来就是手动、队列空闲——恰好**不**触发提示。
     * 现在统一由宿主按「回退前的模式」自己判断（见阅读器 `onPanelOpened`），
     * 判据少了一层间接，也不会再出现"该提示却没提示"。
     */
    private fun pauseToManual() {
        cancelEverything()
        setPageModeBusy(false)
        if (translateMode.value != MODE_MANUAL) {
            translateMode.value = MODE_MANUAL
            version.value += 1
        }
    }

    /**
     * 翻页落定后调用。
     *
     * **若队列已跑完（窗口没活了）而模式仍是自动/增量，则重新启动** —— 窗口是跟着当前页滑动的，
     * 翻页后就有了新工作，不重启的话用户翻到新页会一直不翻。（面板打开期间不启动，等退出面板。）
     *
     * ⚠️ **这里刻意不做任何超分动作**：翻页不等于要超分（见类注释里 2026-10-05 的用户口径），
     * 超分只跟「翻译时自动超分」开关 + 翻译模式 / 手动按钮 / 超分本章走。
     */
    fun onCurrentPageChanged() {
        if (translateMode.value != MODE_MANUAL && queueJob?.isActive != true) {
            restartQueue()
        }
    }

    private fun restartQueue() {
        queueJob?.cancel()
        queueJob = null
        queuePage.value = -1
        if (translateMode.value == MODE_MANUAL) return
        // 面板打开 / 已切后台时都不启动
        if (panelOpen || backgroundPaused) return

        queueJob = scope.launch(Dispatchers.IO) {
            LogCollector.d(TAG, "queue start mode=${translateMode.value}")
            // 窗口跑完（而非被取消/切模式）→ 收官时提示"队列已耗尽，翻页后继续"
            var drained = false
            // 引擎被别的翻译占用时只提示一次，避免每轮都刷同一条
            var waitingNotified = false
            try {
                while (isActive) {
                    // 防抖：翻页/连续滚动停稳并停留够久才开始翻；若期间仍在拖拽/甩屏/缩放则等停稳后再重新防抖
                    do {
                        while (isActive && scrollBusyProvider()) {
                            delay(QUEUE_IDLE_TICK_MS)
                        }
                        delay(debounceMs.value.toLong().coerceAtLeast(QUEUE_IDLE_TICK_MS))
                    } while (isActive && scrollBusyProvider())
                    if (translateMode.value == MODE_MANUAL) break

                    // ⚠️ 必须先查锁：OCR 拿不到锁这一页就白跑，而循环下一轮又会重选到同一个仍是
                    // IDLE 的页 → **每 500ms 空转一次，永远翻不动、也永远走不到"队列耗尽"**。
                    // 这里原地等待并提示，锁一释放就继续。
                    if (OcrLock.isRunning) {
                        if (!waitingNotified) {
                            waitingNotified = true
                            LogCollector.d(TAG, "queue: OCR busy, ${OcrLock.describeOwner()}")
                            onPhase(
                                if (isOcrOnlyMode()) ReaderTranslatePhase.DETECTING else ReaderTranslatePhase.TRANSLATING,
                                context.getString(
                                    if (isOcrOnlyMode()) R.string.reader_ocr_waiting_other
                                    else R.string.reader_translate_waiting_other
                                )
                            )
                        }
                        continue
                    }
                    waitingNotified = false

                    val total = pageCount()
                    if (total <= 0) break
                    val cur = currentPageProvider().coerceIn(0, total - 1)
                    val isWebtoon = webtoonModeProvider()
                    val visible = if (isWebtoon) visiblePagesProvider() else emptyList()

                    if (translateMode.value == MODE_AUTO) {
                        // **自动**：分页模式窗口恒 1 页（保留页内分批 + 流式）；
                        // Webtoon 模式按视口停稳后的焦点页优先、覆盖同屏其余可见页，确保整屏译全。
                        val target = WebtoonViewportPolicy.planAutoTarget(
                            focusPage = cur,
                            visiblePages = visible,
                            pageCount = total,
                            isWebtoon = isWebtoon,
                            isTranslatable = ::isTranslatable,
                        )
                        if (target == null) {
                            LogCollector.d(TAG, "queue drained: 当前视图 P${cur + 1}（visible=$visible）无需翻译")
                            drained = true
                            break
                        }
                        queuePage.value = target
                        try {
                            runTranslate(target, fromQueue = true)
                        } finally {
                            queuePage.value = -1
                        }
                        continue
                    }

                    // **增量**：一个窗口一次 —— OCR 逐页串行 + 翻译请求并发 `同时请求数`。
                    // Webtoon 模式下把当前屏幕可见页也并入窗口前部，防止多短页同屏时漏翻屏幕上方页。
                    val targets = WebtoonViewportPolicy.planAheadTargets(
                        focusPage = cur,
                        visiblePages = visible,
                        aheadPages = aheadPages.value,
                        pageCount = total,
                        isWebtoon = isWebtoon,
                        isTranslatable = ::isTranslatable,
                    )
                    if (targets.isEmpty()) {
                        LogCollector.d(TAG, "queue drained: 窗口 [cur=$cur, ahead=${aheadPages.value}, visible=$visible] 无待翻页")
                        drained = true
                        break
                    }
                    val dispatched = runWindow(targets)
                    if (dispatched == 0) {
                        // 整窗口都在 OCR 阶段失败（失败已各自落库）→ 别原地空转
                        LogCollector.d(TAG, "queue drained: 窗口 [$targets] 全部未产出")
                        drained = true
                        break
                    }
                }
            } finally {
                queuePage.value = -1
                LogCollector.d(TAG, "queue end")
                if (drained) onPhase(ReaderTranslatePhase.QUEUE_DRAINED, null)
            }
        }
    }

    /**
     * 该页是否需要翻译。
     * **只有「未翻译(IDLE)」才翻**：`SUCCESS` 显然跳过；`FAILED` 也跳过 ——
     * 否则内容性失败（如空白页 OCR 为空）会被窗口反复重挑，**无限重试**。
     */
    private fun isTranslatable(page: Int): Boolean {
        // ⚠️ 还要排除**章节任务已经拿走的页**：它们在库里的状态可能仍是 IDLE（识别中/预取中不写库），
        // 只看库状态会让增量窗口与整章任务翻同一页 → OCR 两遍 + API 请求两份（白烧额度）。
        if (page in chapterRunner.runningOwnedPages()) return false
        if (isOcrOnlyMode()) return stateOf(page) == ImportedPageTranslation.STATE_IDLE
        return when (stateOf(page)) {
            ImportedPageTranslation.STATE_IDLE -> true
            ImportedPageTranslation.STATE_OCR -> hasOcr(page)
            // STATE_FAILED 与 STATE_PARTIAL 均排除出后台自动/增量队列，避免失败页触发无限重试循环；
            // 用户可通过单页点击重试或整章翻译勾选「包含失败页」主动补翻。
            else -> false
        }
    }

    /**
     * **增量模式的一个窗口**：OCR 逐页串行 + 翻译请求**并发 N**（`manga_concurrent_requests`）。
     *
     * 用户口径（2026-09-28）：「最大请求数对增量翻译也应该生效」——语义与整章任务**完全一致**：
     * - OCR 仍逐页串行（引擎是单例、持 `OcrLock`）→ 界面恒为「1 页识别中」；
     * - 识别完**立刻**把这一页交给翻译段（并发 N 个请求在飞，多的排队）；
     * - 取消 = 协程取消：在途页**强制结束、不入库**（`translatePhase` 的取消分支退回未翻译），
     *   与「打开面板 / 退出阅读器」时的强制退出同一套；
     * - 只有"用户正在看的那页"渲染上屏（[translatePhase] 内部判定）。
     *
     * ⚠️ **先占槽位再 OCR**：把流水线深度压在「1 页识别 + N 页翻译」，
     * 内存（每页一张全尺寸 page bitmap）不随窗口大小（最多 10 页）膨胀。
     *
     * @return 本窗口真的进入翻译阶段的页数（0 = 窗口内全都没产出 → 队列耗尽）
     */
    /** 当前对增量/整章生效的多页合并页数（图片模式/仅OCR/本地模型/纯机器翻译自动锁定为 1 页）。 */
    private fun configuredBatchPages(): Int {
        if (isImageMode() || isOcrOnlyMode()) return MangaRequestPolicy.MIN_BATCH_PAGES
        if (!MangaRequestPolicy.supportsMultiPageFromPrefs(appPrefs, context)) return MangaRequestPolicy.MIN_BATCH_PAGES
        return MangaRequestPolicy.batchPages(appPrefs)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun runWindow(targets: List<Int>): Int {
        val targetBatch = configuredBatchPages()
        val rawConcurrency = TranslationConcurrency.mangaConcurrency(context, appPrefs).coerceAtLeast(1)
        val effectiveSlots = if (targetBatch >= 3) minOf(rawConcurrency, 2) else rawConcurrency
        val slots = kotlinx.coroutines.sync.Semaphore(effectiveSlots)
        var dispatched = 0
        val pending = ArrayList<Pair<Int, PreparedPage>>(targetBatch)
        val touchedPages = java.util.Collections.synchronizedSet(LinkedHashSet<Int>())
        val okPages = java.util.Collections.synchronizedSet(LinkedHashSet<Int>())
        val failPages = java.util.Collections.synchronizedSet(LinkedHashSet<Int>())
        val windowTrace = com.moe.starflow.telemetry.PipelineTraceRecorder(
            module = com.moe.starflow.telemetry.PipelineModule.MANGA_READER,
            mode = "AHEAD_WINDOW",
            title = "${formatPageRange(targets)} · 增量窗口",
            maxSpans = com.moe.starflow.telemetry.PipelineTraceRecorder.MAX_SEGMENT_SPANS,
            meta = traceMetaFor(targets, com.moe.starflow.telemetry.TraceRunKind.AHEAD_WINDOW),
        )
        var windowCancelled = false
        try {
            withContext(com.moe.starflow.utils.TraceLogContext(windowTrace.logScope(com.moe.starflow.utils.LogDomain.MANGA, "OCR"))) {
                coroutineScope {
                    suspend fun dispatchBatch(batch: List<Pair<Int, PreparedPage>>) {
                        if (batch.isEmpty()) return
                        try {
                            slots.acquire()
                        } catch (e: CancellationException) {
                            batch.forEach { (_, prep) -> if (!prep.bitmap.isRecycled) prep.bitmap.recycle() }
                            throw e
                        }
                        if (!isActive || translateMode.value != MODE_AHEAD) {
                            slots.release()
                            batch.forEach { (_, prep) -> if (!prep.bitmap.isRecycled) prep.bitmap.recycle() }
                            return
                        }
                        dispatched += batch.size
                        batch.forEach { (p, _) ->
                            touchedPages.add(p)
                            reportQueuePhase(p, ReaderTranslatePhase.TRANSLATING, null)
                        }
                        launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
                            try {
                                if (!isActive) {
                                    batch.forEach { (_, prep) -> if (!prep.bitmap.isRecycled) prep.bitmap.recycle() }
                                    return@launch
                                }
                                val outcomes = translatePagesBatch(batch, label = "增量", allowAutoSr = true, externalTrace = windowTrace)
                                for ((p, _) in batch) {
                                    if (outcomes[p] == true) {
                                        okPages.add(p)
                                        reportQueuePhase(p, ReaderTranslatePhase.SUCCESS, null)
                                    } else {
                                        failPages.add(p)
                                    }
                                }
                            } finally {
                                slots.release()
                            }
                        }
                    }

                    try {
                        for (page in targets) {
                            if (!isActive || translateMode.value != MODE_AHEAD) break
                            if (!isTranslatable(page)) continue
                            queuePage.value = page
                            if (isImageMode()) {
                                reportQueuePhase(page, ReaderTranslatePhase.TRANSLATING, context.getString(R.string.image_translating))
                            } else {
                                reportQueuePhase(page, ReaderTranslatePhase.DETECTING, null)
                            }
                            val prep = ocrPhase(page, trackForegroundPage = true)
                            if (prep == null) {
                                touchedPages.add(page)
                                failPages.add(page)
                                windowTrace.recordError(
                                    lane = com.moe.starflow.telemetry.TraceLane.OCR,
                                    label = "P${displayPageNumber(page)} OCR 失败",
                                    note = failMessageOf(page) ?: context.getString(R.string.reader_translate_ocr_empty),
                                    fn = "ocrPhase()",
                                    pageLabel = "P${displayPageNumber(page)}",
                                    stage = "OCR",
                                )
                                reportQueuePhase(
                                    page,
                                    ReaderTranslatePhase.FAILED,
                                    failMessageOf(page) ?: context.getString(R.string.reader_translate_ocr_empty),
                                )
                                if (currentCoroutineContext().isActive) startAutoSr(page)
                                continue
                            }
                            if (isOcrOnlyMode()) {
                                touchedPages.add(page)
                                if (showOcrOnlyPageSafely(page, prep)) {
                                    dispatched++
                                    okPages.add(page)
                                    reportQueuePhase(
                                        page,
                                        ReaderTranslatePhase.SUCCESS,
                                        context.getString(R.string.execution_ocr_only_done),
                                    )
                                } else {
                                    failPages.add(page)
                                    reportQueuePhase(
                                        page,
                                        ReaderTranslatePhase.FAILED,
                                        failMessageOf(page) ?: context.getString(R.string.reader_translate_ocr_empty),
                                    )
                                }
                                continue
                            }
                            if (targetBatch <= 1 || prep.image != null) {
                                dispatchBatch(listOf(page to prep))
                            } else if (isPageVisibleOnScreen(page)) {
                                if (pending.isEmpty()) {
                                    dispatchBatch(listOf(page to prep))
                                } else {
                                    pending += page to prep
                                    val batch = pending.toList()
                                    pending.clear()
                                    dispatchBatch(batch)
                                }
                            } else {
                                pending += page to prep
                                if (pending.size >= targetBatch) {
                                    val batch = pending.toList()
                                    pending.clear()
                                    dispatchBatch(batch)
                                }
                            }
                        }
                        if (pending.isNotEmpty() && isActive && translateMode.value == MODE_AHEAD) {
                            val tail = pending.toList()
                            pending.clear()
                            dispatchBatch(tail)
                        }
                    } finally {
                        if (pending.isNotEmpty()) {
                            pending.forEach { (_, prep) -> if (!prep.bitmap.isRecycled) prep.bitmap.recycle() }
                            pending.clear()
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            windowCancelled = true
            throw e
        } finally {
            queuePage.value = -1
            val pagesCopy = synchronized(touchedPages) { touchedPages.toList() }
            if (pagesCopy.isNotEmpty() || windowTrace.spanCount() > 0) {
                val range = formatPageRange(pagesCopy.ifEmpty { targets })
                windowTrace.title = "$range · 增量窗口 (${pagesCopy.size}页)"
                windowTrace.meta = traceMetaFor(pagesCopy.ifEmpty { targets }, com.moe.starflow.telemetry.TraceRunKind.AHEAD_WINDOW)
                val probeSnap = windowTrace.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.SUCCESS)
                val st = when {
                    probeSnap.breakerMs >= 0L -> com.moe.starflow.telemetry.TraceStatus.CIRCUIT_BROKEN
                    windowCancelled -> com.moe.starflow.telemetry.TraceStatus.CANCELLED
                    failPages.isEmpty() && okPages.isNotEmpty() && isOcrOnlyMode() -> com.moe.starflow.telemetry.TraceStatus.OCR_ONLY
                    failPages.isEmpty() -> com.moe.starflow.telemetry.TraceStatus.SUCCESS
                    okPages.isNotEmpty() -> com.moe.starflow.telemetry.TraceStatus.PARTIAL
                    else -> com.moe.starflow.telemetry.TraceStatus.FAILED
                }
                val keys = buildList {
                    val chSet = pagesCopy.ifEmpty { targets }.map { chapterIndexForPage(it) }.distinct()
                    for (ch in chSet) add(com.moe.starflow.telemetry.PipelineTraceKeys.mangaChapter(mangaKey, ch))
                    for (p in pagesCopy) add(com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(mangaKey, p))
                }
                com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(context, windowTrace.buildSnapshot(st), keys)
            }
        }
        LogCollector.d(TAG, "增量窗口 [$targets] 已提交 $dispatched 页（合批=$targetBatch，并发=$effectiveSlots）")
        return dispatched
    }

    /**
     * 队列（自动/增量）的阶段性提示。
     *
     * ⚠️ 与旧 `runTranslate` 的口径一致：**检测/翻译阶段照常上报**（顶部状态栏要跟着当前页走），
     * 成功/失败**只有当前页才报**（连续翻 10 页会弹 10 次"翻译完成"，太吵）。
     */
    private fun reportQueuePhase(page: Int, phase: ReaderTranslatePhase, message: String?) {
        if (phase == ReaderTranslatePhase.SUCCESS || phase == ReaderTranslatePhase.FAILED) {
            if (isPageVisibleOnScreen(page)) onPhase(phase, message)
        } else {
            onPhase(phase, message)
        }
    }

    // ========== 超分本章（与「翻译本章」互斥的第二个批量任务） ==========

    /** 超分章节的内存进度；等待章可取消，正在停止的章保留到原生任务退出。 */
    data class SrChapterJob(
        val chapterIndex: Int,
        /** 已结算（成功或失败）的页数。 */
        val done: Int,
        val total: Int,
        /** 刚处理完的页码 +1（0 = 还没开始）。 */
        val page: Int,
        val stopping: Boolean = false,
        val queued: Boolean = false,
        val currentPage: Int? = null,
    )

    val srChapterJob: StateFlow<SrChapterJob?> get() = superResolution.srChapterJob
    /** Current and queued chapters in submission order. */
    val srChapterJobs: StateFlow<List<SrChapterJob>> get() = superResolution.srChapterJobs

    @Synchronized
    fun startSrChapterJob(chapterIndex: Int, pages: List<Int>, request: SrRequest = SrRequest.capture(context, appPrefs)): Boolean {
        if (closed || srBatchBlockedByTranslate()) return false
        return superResolution.startSrChapterJob(chapterIndex, pages, request)
    }

    fun cancelSrChapterJob(chapterIndex: Int? = null) = superResolution.cancelSrChapterJob(chapterIndex)

    // ── 互斥判据（宿主在点击入口处调，负责给出提示） ──

    /**
     * 当前占着引擎的「自动进程」（**唯一判据**，两枚单页按钮 + 批量入口共用）。
     *
     * ⚠️ **顺序即优先级**：同一时刻可能同时成立（「超分本章」**不会**自动停掉页面模式）。
     * 提示必须报最"重"的那个 —— 报轻的那个，用户照着关完会发现按钮还是不能用。
     * 超分本章最重（每页 native 推理、可跑几分钟），其次翻译本章，最后页面模式。
     */
    fun busySource(): BusySource = when {
        srChapterJob.value != null -> BusySource.CHAPTER_SR
        isChapterBatchRunning() -> BusySource.CHAPTER_TRANSLATE
        translateMode.value != MODE_MANUAL || manualJob?.isActive == true -> BusySource.PAGE_MODE
        else -> BusySource.NONE
    }

    /** 手动空闲且共享执行锁未占用时，Activity 可暂缓单击以识别「双击开启自动」。 */
    fun canStartAutoFromTranslateButton(): Boolean =
        translateMode.value == MODE_MANUAL && busySource() == BusySource.NONE && !OcrLock.isRunning

    /**
     * 被挡时的**单击提示**（只说"先关掉谁"，不打断）。`NONE` 不该被调，兜底给空串。
     *
     * ⚠️ 页面模式复用 [busyHintText]：那边会带上"正在翻第几页"，比一句笼统的"正在翻译中"有用。
     */
    fun busyHint(source: BusySource): String = when (source) {
        BusySource.PAGE_MODE -> busyHintText(translateMode.value)
        BusySource.CHAPTER_TRANSLATE -> busyHintText(translateMode.value)
        BusySource.CHAPTER_SR -> context.getString(R.string.reader_blocked_by_chapter_sr)
        BusySource.NONE -> ""
    }

    /**
     * **第二次点击**：关掉挡路的那个进程，返回给用户的收尾提示（用户口径 2026-10-01
     * 「第二次关闭自动进程后才能正常使用，关闭也要有对应提示」）。
     *
     * ⚠️ 只关掉**挡路的那一个**，不做"顺手全清"：超分本章在跑时双击翻译按钮，
     * 不该把用户另一个章正在跑的翻译也停掉。取消语义一律沿用各自的既有口径
     * （丢还没开始做的，已完成的产物保留）。
     */
    fun cancelBusy(source: BusySource): String = when (source) {
        // 页面模式 = 翻译按钮的老语义：强制退出 + 回退手动
        BusySource.PAGE_MODE -> {
            cancelEverything()
            setPageModeBusy(false)
            translateMode.value = MODE_MANUAL
            version.value += 1
            context.getString(
                if (isOcrOnlyMode()) R.string.reader_ocr_force_stopped_to_manual
                else R.string.reader_translate_force_stopped_to_manual
            )
        }
        BusySource.CHAPTER_TRANSLATE -> {
            cancelAllChapterJobs()
            context.getString(
                if (isOcrOnlyMode()) R.string.reader_ocr_force_stopped_chapter
                else R.string.reader_translate_force_stopped_chapter
            )
        }
        BusySource.CHAPTER_SR -> {
            cancelSrChapterJob()
            context.getString(R.string.reader_sr_chapter_cancelled)
        }
        BusySource.NONE -> ""
    }

    /** 「超分本章」被翻译挡住（有任一章的翻译任务在跑/暂停）**或**页面模式开着（自动/增量）。 */
    fun srBatchBlockedByTranslate(): Boolean = when (busySource()) {
        // ⚠️ 页面模式（自动/增量）也要挡：它们是**持续模式**，不会自己停 ——
        //    放它进来两条链路会一直抢 OcrLock，用户看到的是"两边都很慢"。
        BusySource.CHAPTER_TRANSLATE, BusySource.PAGE_MODE -> true
        else -> false
    }

    /** 「翻译本章」被超分批量挡住。 */
    fun translateBatchBlockedBySr(): Boolean = srChapterJob.value != null

    // ========== 章节批量翻译（应用级后台任务 · 章卡片上的「翻译本章 / 暂停 / 取消」） ==========

    /**
     * 章节批量翻译的流水线：OCR 串行 + 翻译并发 + 按章暂停/取消（见 [ChapterJobRunner]）。
     *
     * ⚠️ **这是应用级后台任务**（用户口径）：控制器由 `ReaderTranslationHub` 持有、跑在应用级 scope 上，
     * 阅读器关掉也继续翻，进度在前台服务的通知栏里（`TranslationJobService`）。
     * 所以章节任务**不走** `lifecycleScope`，`cancelEverything()` 也不再取消它。
     */
    private class ActiveChapterSegment(
        val chapterIndex: Int,
        val segmentNo: Int,
        val recorder: com.moe.starflow.telemetry.PipelineTraceRecorder,
    ) {
        val pages: MutableSet<Int> = java.util.Collections.synchronizedSet(LinkedHashSet())
        val okPages: MutableSet<Int> = java.util.Collections.synchronizedSet(LinkedHashSet())
        val failPages: MutableSet<Int> = java.util.Collections.synchronizedSet(LinkedHashSet())
        val sealed = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private val chapterSegments = java.util.concurrent.ConcurrentHashMap<Int, ActiveChapterSegment>()
    private val chapterSegmentSeq = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicInteger>()

    private fun formatPageRange(pages: Collection<Int>): String {
        val sorted = pages.distinct().sorted()
        if (sorted.isEmpty()) return ""
        val byChapter = LinkedHashMap<Int, MutableList<Int>>()
        for (p in sorted) {
            byChapter.getOrPut(chapterIndexForPage(p)) { mutableListOf() }.add(p)
        }
        if (byChapter.size == 1) {
            val first = displayPageNumber(sorted.first())
            val last = displayPageNumber(sorted.last())
            return if (first == last) "P$first" else "P$first–P$last"
        }
        return byChapter.entries.joinToString(", ") { (chIdx, chPages) ->
            val first = displayPageNumber(chPages.first())
            val last = displayPageNumber(chPages.last())
            val rangeStr = if (first == last) "P$first" else "P$first–P$last"
            "Ch${chIdx + 1} $rangeStr"
        }
    }

    private fun traceMetaFor(
        pages: Collection<Int>,
        runKind: String,
        chapterIndexOverride: Int? = null,
    ): com.moe.starflow.telemetry.TraceGroupMeta {
        val sorted = pages.distinct().sorted()
        val distinctChapters = sorted.map { chapterIndexForPage(it) }.distinct()
        val samplePage = sorted.firstOrNull() ?: 0
        val chIdx = chapterIndexOverride ?: distinctChapters.firstOrNull() ?: chapterIndexForPage(samplePage)
        val chLabel = if (chapterIndexOverride == null && distinctChapters.size > 1) {
            val firstLabel = chapterLabel(distinctChapters.first()).ifBlank { "第 ${distinctChapters.first() + 1} 话" }
            val lastLabel = chapterLabel(distinctChapters.last()).ifBlank { "第 ${distinctChapters.last() + 1} 话" }
            "$firstLabel ~ $lastLabel"
        } else {
            chapterLabel(chIdx).ifBlank { "第 ${chIdx + 1} 话" }
        }
        return com.moe.starflow.telemetry.TraceGroupMeta(
            bookKey = mangaKey,
            bookTitle = manga.title.ifBlank { mangaKey },
            chapterIndex = chIdx,
            chapterLabel = chLabel,
            runKind = runKind,
            pageRange = formatPageRange(sorted),
        )
    }

    private val chapterSegmentLock = Any()

    private fun acquireChapterSegment(chapterIndex: Int): ActiveChapterSegment = synchronized(chapterSegmentLock) {
        val existing = chapterSegments[chapterIndex]
        if (existing != null && !existing.sealed.get()) {
            if (!existing.recorder.shouldSplitSegment()) return existing
            sealChapterSegment(chapterIndex, forcedStatus = null)
        }
        val seq = chapterSegmentSeq.computeIfAbsent(chapterIndex) { java.util.concurrent.atomic.AtomicInteger(0) }
            .incrementAndGet()
        val chLabel = chapterLabel(chapterIndex).ifBlank { "第 ${chapterIndex + 1} 话" }
        val rec = com.moe.starflow.telemetry.PipelineTraceRecorder(
            module = com.moe.starflow.telemetry.PipelineModule.MANGA_READER,
            mode = "CHAPTER_SEG",
            title = "$chLabel · 整章段 #$seq",
            maxSpans = com.moe.starflow.telemetry.PipelineTraceRecorder.MAX_SEGMENT_SPANS,
            meta = traceMetaFor(emptyList(), com.moe.starflow.telemetry.TraceRunKind.CHAPTER_SEGMENT, chapterIndexOverride = chapterIndex),
        )
        val seg = ActiveChapterSegment(chapterIndex, seq, rec)
        chapterSegments[chapterIndex] = seg
        return seg
    }

    private fun sealChapterSegment(chapterIndex: Int, forcedStatus: String?) {
        val seg = synchronized(chapterSegmentLock) {
            val removed = chapterSegments.remove(chapterIndex) ?: return
            if (!removed.sealed.compareAndSet(false, true)) return
            removed
        }
        if (seg.recorder.spanCount() == 0 && seg.pages.isEmpty()) return
        val pagesCopy = synchronized(seg.pages) { seg.pages.toList() }
        val range = formatPageRange(pagesCopy)
        val chLabel = chapterLabel(chapterIndex).ifBlank { "第 ${chapterIndex + 1} 话" }
        if (range.isNotEmpty()) {
            seg.recorder.title = "$range · $chLabel 整章段 #${seg.segmentNo}"
        }
        seg.recorder.meta = traceMetaFor(pagesCopy, com.moe.starflow.telemetry.TraceRunKind.CHAPTER_SEGMENT, chapterIndexOverride = chapterIndex)
        val st = forcedStatus ?: when {
            seg.recorder.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.SUCCESS).breakerMs >= 0L ->
                com.moe.starflow.telemetry.TraceStatus.CIRCUIT_BROKEN
            seg.failPages.isEmpty() -> com.moe.starflow.telemetry.TraceStatus.SUCCESS
            seg.okPages.isNotEmpty() -> com.moe.starflow.telemetry.TraceStatus.PARTIAL
            else -> com.moe.starflow.telemetry.TraceStatus.FAILED
        }
        val keys = buildList {
            add(com.moe.starflow.telemetry.PipelineTraceKeys.mangaChapter(mangaKey, chapterIndex))
            for (p in pagesCopy) add(com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(mangaKey, p))
        }
        com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(context, seg.recorder.buildSnapshot(st), keys)
    }

    private val chapterRunner = ChapterJobRunner(
        scope = scope,
        concurrency = {
            val raw = TranslationConcurrency.mangaConcurrency(context, appPrefs)
            if (configuredBatchPages() >= 3) minOf(raw, 2) else raw
        },
        ocr = { page -> ocrPhase(page) },
        translate = { page, prep ->
            val chIdx = chapterIndexForPage(page)
            val seg = acquireChapterSegment(chIdx)
            seg.pages.add(page)
            val ok = withContext(com.moe.starflow.utils.TraceLogContext(seg.recorder.logScope(com.moe.starflow.utils.LogDomain.MANGA, "API"))) {
                translatePhase(page, prep, externalTrace = seg.recorder)
            }
            if (ok) seg.okPages.add(page) else seg.failPages.add(page)
            ok
        },
        onJobFinished = { chapterIndex, ok, total, cancelled ->
            // 本章收尾或取消时释放该章独立上下文历史，避免跨章或后续重翻串联
            chapterContextHistories.remove(chapterIndex)
            sealChapterSegment(
                chapterIndex,
                forcedStatus = if (cancelled) com.moe.starflow.telemetry.TraceStatus.CANCELLED else null,
            )
            // 取消时把残留的「翻译中」退回未翻译（正常跑完每页已各自落库）
            if (cancelled) resetTranslatingRowsAsync()
            jobFinishedListeners.forEach { runCatching { it(chapterIndex, ok, total, cancelled) } }
        },
        // ⚠️ 被退回/丢弃的预取页不会进翻译阶段 → 它那张全尺寸页图必须在这里回收
        discard = { _, prep -> if (!prep.bitmap.isRecycled) prep.bitmap.recycle() },
        batchSize = { configuredBatchPages() },
        translateBatch = { items ->
            val chIdx = items.firstOrNull()?.let { chapterIndexForPage(it.first) } ?: 0
            val seg = acquireChapterSegment(chIdx)
            items.forEach { (p, _) -> seg.pages.add(p) }
            val outcomes = withContext(com.moe.starflow.utils.TraceLogContext(seg.recorder.logScope(com.moe.starflow.utils.LogDomain.MANGA, "API"))) {
                translatePagesBatch(items, label = "章节", allowAutoSr = false, externalTrace = seg.recorder)
            }
            outcomes.forEach { (p, ok) -> if (ok) seg.okPages.add(p) else seg.failPages.add(p) }
            outcomes
        },
    )

    /** 每章一个任务（含暂停/取消状态）—— 面板据此切按钮文案与「等待」标签。 */
    val chapterJobs: StateFlow<List<ChapterJob>> = chapterRunner.jobs

    /** 排队中（还没开始翻）的页。 */
    val waitingPages: StateFlow<Set<Int>> = chapterRunner.waitingPages

    /**
     * 一章收尾（含取消）的监听器：章下标 / 成功页数 / 总页数 / 是否取消。
     *
     * ⚠️ 用**监听器列表**而不是单个 `var`：宿主（阅读器）与 `ReaderTranslationHub`（通知栏）
     * 都要收这个事件 —— 单个 var 会被后设的那个覆盖（曾经 `onTranslateChanged` 没有调用方
     * 就是这类"回调只有一个坑位"的坑）。宿主关掉阅读器时要记得 `remove`。
     */
    private val jobFinishedListeners =
        java.util.concurrent.CopyOnWriteArrayList<(Int, Int, Int, Boolean) -> Unit>()

    fun addJobFinishedListener(listener: (chapterIndex: Int, ok: Int, total: Int, cancelled: Boolean) -> Unit) {
        jobFinishedListeners += listener
    }

    fun removeJobFinishedListener(listener: (chapterIndex: Int, ok: Int, total: Int, cancelled: Boolean) -> Unit) {
        jobFinishedListeners -= listener
    }

    /** 这本书的 id / 标题（通知栏与本控制器对外汇总用）。 */
    val mangaId: Long get() = manga.id

    /** Captured library location, manga kind and book UUID; independent of numeric id and title. */
    fun translationKeyOf(): String = mangaKey
    val mangaTitle: String get() = manga.title

    /** 目录来自自持来源，不依赖已销毁 Activity；通知点击直接返回章节起始页。 */
    fun chapterStartPage(chapterIndex: Int): Int = ownSource.chapters.getOrNull(chapterIndex)?.startPage ?: 0

    fun chapterLabel(chapterIndex: Int): String = ownSource.chapters.getOrNull(chapterIndex)?.let {
        com.moe.starflow.mangaimport.data.mangaChapterLabel(context, it)
    }.orEmpty()

    fun isChapterBatchRunning(): Boolean = chapterRunner.isBusy()

    fun chapterJob(chapterIndex: Int): ChapterJob? = chapterRunner.jobOf(chapterIndex)


    /**
     * **正在被章节任务处理的页**（OCR 中 / 翻译中）。
     *
     * ⚠️ 面板必须能拿到它：在途页的库状态在"OCR 中"这段还是 IDLE（`translatePhase` 开始才写 TRANSLATING），
     * 而面板**不显示 IDLE 行** → 不额外补这些页的话，用户会看到"正在翻译的页卡片直接消失"
     * （2026-09-28 用户报的）。
     */
    fun inFlightPages(): Set<Int> = chapterRunner.inFlightPages()

    /** **识别中**（OCR 阶段）的页 —— 面板与状态浮层要把它和「翻译中」分开显示（用户口径）。恒 ≤1 页。 */
    fun ocrPages(): Set<Int> = chapterRunner.ocrPages() + foregroundOcrPages.toSet()

    /** **翻译中**（请求已发出 / 本地推理中）的页。 */
    fun translatingPages(): Set<Int> =
        if (isOcrOnlyMode()) emptySet() else chapterRunner.translatingPages()

    /**
     * 面板/浮层口径的**「等待」**：队列里还没取的页 **+ 已被流水线预取、但还没轮到识别的页**。
     *
     * ⚠️ 两者必须合并显示：预取项（`QUEUED`）的 OCR 还没开始，对用户就是「等待」——
     * 只用 `waitingPages` 的话这些页会掉进「在途但既非识别中、也非翻译中」的空档，
     * 界面要么不显示它们、要么（更糟）把它们标成「识别中」（用户报的"一启动同时 3 个识别中"）。
     */
    fun panelWaitingPages(): Set<Int> = waitingPages.value + chapterRunner.queuedPages()

    /** 在途项快照（含阶段）：状态浮层按它拼「识别中 P8 · 翻译中 P5, P6」。 */
    val chapterInFlight: StateFlow<List<InFlightTask>> = chapterRunner.inFlightTasks

    /** 单页重试/补翻上下文信息，供 UI 决定是否弹出「仅重试失败气泡 / 跳过 OCR / 重新 OCR」确认对话框。 */
    data class PageRetryInfo(
        val state: Int,
        val translatedCount: Int,
        val failedCount: Int,
        val hasOcrPayload: Boolean,
    )

    private data class PageRetryPolicy(
        val forceReOcr: Boolean = false,
        val onlyFailedBubbles: Boolean = true,
    )

    /** 针对即将执行单页或整章重试的页保存一次性策略（消费后移除）。 */
    private val pageRetryPolicies = ConcurrentHashMap<Int, PageRetryPolicy>()

    fun retryInfoOf(pageIndex: Int): PageRetryInfo {
        val row = rows.value[pageIndex] ?: return PageRetryInfo(
            state = ImportedPageTranslation.STATE_IDLE,
            translatedCount = 0,
            failedCount = 0,
            hasOcrPayload = false,
        )
        val hasOcr = hasOcrPayload(row)
        if (row.state == ImportedPageTranslation.STATE_PARTIAL) {
            val bubbles = PageTranslationCodec.fromOcrRow(
                row, appPrefs.getFloat("Manga_Font_Size", 16f), Color.TRANSPARENT
            ).orEmpty()
            val ok = bubbles.count { !it.failed && it.translatedText.isNotBlank() }
            val fail = bubbles.count { it.failed || it.translatedText.isBlank() }
            return PageRetryInfo(
                state = row.state,
                translatedCount = ok,
                failedCount = fail,
                hasOcrPayload = hasOcr,
            )
        }
        return PageRetryInfo(
            state = row.state,
            translatedCount = 0,
            failedCount = 0,
            hasOcrPayload = hasOcr,
        )
    }

    /** 供章节弹窗判断候选页中是否包含可复用 OCR / 部分译文缓存的页。 */
    fun hasReusableOcrOrPartial(pages: Collection<Int>): Boolean = pages.any { page ->
        val row = rows.value[page] ?: return@any false
        (row.state == ImportedPageTranslation.STATE_PARTIAL ||
            row.state == ImportedPageTranslation.STATE_FAILED ||
            row.state == ImportedPageTranslation.STATE_OCR) && hasOcrPayload(row)
    }

    /**
     * 提交一章的批量翻译。[pages] 由调用方按状态筛好（默认「未成功」的页）。
     *
     * 会先停掉自动/增量队列与在途手动翻译（它们与本任务抢同一把 `OcrLock`），
     * 已有章节任务继续执行，新章按提交顺序排队，等前章在途项结束后再启动。
     */
    fun startChapterJob(
        chapterIndex: Int,
        pages: List<Int>,
        label: String = "",
        startPage: Int = 0,
        forceReOcr: Boolean = false,
        onlyFailedBubblesForPartial: Boolean = true,
    ) {
        val targets = pages.filter { it >= 0 }
        if (targets.isEmpty()) return
        // **互斥**（用户口径 2026-10）：超分本章在跑或调试模式开启时不许再开翻译本章。
        if (translateBatchBlockedBySr()) return
        if (debugBlocksBatch()) {
            AppNotice.show(context, context.getString(R.string.manga_debug_requires_off))
            return
        }
        cancelEverything()
        if (forceReOcr || !onlyFailedBubblesForPartial) {
            readerTextCache.clear()
        }
        val policy = PageRetryPolicy(
            forceReOcr = forceReOcr,
            onlyFailedBubbles = onlyFailedBubblesForPartial,
        )
        targets.forEach { pageRetryPolicies[it] = policy }
        // ⚠️⚠️ **必须把 cancelFlag 复位**（2026-09-28 定位到的致命 bug）：
        // `cancelEverything()` 会把队列取消标志置 true，而这个标志是**手动/增量队列**的取消信号；
        // 章节批量任务以前**没人复位它**（只有 `runTranslate` 开头会复位），于是：
        //   启动 → cancelFlag=true → `translatePhase` → 管线第一句
        //   `if (host.isCancelled()) throw TranslationCancelledException()` 立刻抛出
        //   → 这一页既不调 API、也不记失败、**连日志都没有**（该 catch 分支静默）→ 退回 IDLE。
        // 表现就是用户报的那一串：「进度在涨但阅读器毫无变化、没有译文、没有成功卡片、
        // 进行中的卡片一翻完就消失、取消后什么都没有」——**章节翻译 100% 无效**。
        // 章节任务自己的取消走协程取消（`ChapterJobRunner.cancel/shutdown`），不靠这个标志。
        // ⚠️ 这里**不重置任何取消标志**：分支的取消是每页一个新 flag，
        //    章节任务的取消判据恒为 `{ false }`（由 ChapterJobRunner 用协程取消来停）。
        //    master 侧那行「把队列取消标志复位」随旧字段一起作废 —— 当年正是"读同一个字段"
        //    让 startChapterJob 把整章打成已取消（章节翻译 100% 无效）。
        chapterRunner.submit(chapterIndex, targets, label, startPage)
    }

    /** 整部多章批量提交项（每章独立入队、按序执行、按章隔离上下文与暂停/取消）。 */
    data class ChapterBatchTarget(
        val chapterIndex: Int,
        val pages: List<Int>,
        val label: String = "",
        val startPage: Int = 0,
    )

    /**
     * 一次提交多章（整部漫画）批量翻译：只调用一次 [cancelEverything]，随后按章节顺序逐章入队至
     * [chapterRunner]（支持后台通知栏进度、按章隔离上下文、随时整体暂停/继续/取消）。
     */
    fun startChaptersBatch(
        targets: List<ChapterBatchTarget>,
        forceReOcr: Boolean = false,
        onlyFailedBubblesForPartial: Boolean = true,
    ): Boolean {
        val cleaned = targets.mapNotNull { t ->
            val pages = t.pages.filter { it >= 0 }
            if (pages.isEmpty()) null else t.copy(pages = pages)
        }
        if (cleaned.isEmpty()) return false
        if (translateBatchBlockedBySr()) return false
        if (debugBlocksBatch()) {
            AppNotice.show(context, context.getString(R.string.manga_debug_requires_off))
            return false
        }
        cancelEverything()
        if (forceReOcr || !onlyFailedBubblesForPartial) {
            readerTextCache.clear()
        }
        val policy = PageRetryPolicy(
            forceReOcr = forceReOcr,
            onlyFailedBubbles = onlyFailedBubblesForPartial,
        )
        for (t in cleaned) {
            t.pages.forEach { pageRetryPolicies[it] = policy }
        }
        chapterRunner.submitAll(
            cleaned.map { t ->
                ChapterJobRunner.SubmitSpec(
                    chapterIndex = t.chapterIndex,
                    pages = t.pages,
                    label = t.label,
                    startPage = t.startPage,
                )
            },
            pruneTerminal = true,
        )
        return true
    }

    /** 开发者调试模式开启时禁止启动或恢复章节批量翻译（统一守卫，拦截通知栏继续等所有入口）。 */
    fun debugBlocksBatch(): Boolean {
        val engine = com.moe.starflow.utils.OcrEngineManager.getOcrEngineGroup(appPrefs).mangaDet
        return com.moe.starflow.manga.debug.MangaPageDebugRunner.enabled(appPrefs, engine)
    }

    fun pauseChapterJob(chapterIndex: Int) {
        chapterRunner.pause(chapterIndex)
        // 立即封口当前整章连续段（独立 0ms 时间轴），数小时后再点继续时新开下一段绝不拉长空白死区
        sealChapterSegment(chapterIndex, forcedStatus = com.moe.starflow.telemetry.TraceStatus.PAUSED)
    }

    fun resumeChapterJob(chapterIndex: Int) {
        if (debugBlocksBatch()) {
            AppNotice.show(context, context.getString(R.string.manga_debug_requires_off))
            return
        }
        chapterRunner.resume(chapterIndex)
    }

    /** 原子暂停当前全部运行中/排队中的章节任务（防止逐章暂停时下一章抢先升格偷跑）；返回实际暂停的章节数。 */
    fun pauseAllChapterJobs(): Int {
        val paused = chapterRunner.pauseAll()
        paused.forEach { ch ->
            sealChapterSegment(ch, forcedStatus = com.moe.starflow.telemetry.TraceStatus.PAUSED)
        }
        return paused.size
    }

    /** 原子恢复当前全部已暂停的章节任务。 */
    fun resumeAllChapterJobs() {
        if (debugBlocksBatch()) {
            AppNotice.show(context, context.getString(R.string.manga_debug_requires_off))
            return
        }
        chapterRunner.resumeAll()
    }

    /** 取消：丢掉该章还没开始翻的页，**已翻好的译文保留**（用户口径）。 */
    fun cancelChapterJob(chapterIndex: Int) {
        chapterRunner.cancel(chapterIndex)
        ownSource.chapters.getOrNull(chapterIndex)?.let { ch ->
            for (p in ch.startPage..ch.endPage) pageRetryPolicies.remove(p)
        }
        sealChapterSegment(chapterIndex, forcedStatus = com.moe.starflow.telemetry.TraceStatus.CANCELLED)
    }

    /** 取消全部章节任务（换书 / 用户明确要停）。 */
    fun cancelAllChapterJobs() {
        chapterRunner.shutdown()
        pageRetryPolicies.clear()
        chapterSegments.keys.toList().forEach { ch ->
            sealChapterSegment(ch, forcedStatus = com.moe.starflow.telemetry.TraceStatus.CANCELLED)
        }
    }

    /** OCR 阶段的产物：页图 + 气泡（含识别文本）；若来自 STATE_PARTIAL 增量补翻则携带已保留的成功槽位。 */
    private class PreparedPage(
        val bitmap: Bitmap,
        val bubbles: List<BubbleRegion>,
        val det: DetEngine,
        val ocr: OcrEngine,
        val srcLang: String,
        val tgtLang: String,
        /** 图片模式产物；非空时 [bubbles] 必为空，普通 OCR 管线不会创建它。 */
        val image: ImageTranslationPayload? = null,
        val eraseEpoch: Long? = null,
        val ocrStartElapsedMs: Long = 0L,
        val ocrEndElapsedMs: Long = 0L,
        /** STATE_PARTIAL 仅补翻失败气泡时，保留原有已成功气泡及其在整页阅读顺序中的槽位。 */
        val preservedSlots: Map<Int, TranslatedBubble> = emptyMap(),
        val retrySlotIndices: List<Int> = emptyList(),
        val totalOriginalSlots: Int = 0,
    ) {
        val hasPreservedSucceeded: Boolean get() = preservedSlots.isNotEmpty()

        /**
         * 将本次重试结果（含成功与仍失败的气泡）按原始阅读顺序回填到整页气泡列表中。
         * 若本次并非部分补翻，直接原样返回 [attemptAll]。
         */
        fun mergeWithPreserved(attemptAll: List<TranslatedBubble>): List<TranslatedBubble> {
            if (preservedSlots.isEmpty() || totalOriginalSlots <= 0) return attemptAll
            val ordered = arrayOfNulls<TranslatedBubble>(totalOriginalSlots)
            for ((slotIdx, tb) in preservedSlots) {
                if (slotIdx in ordered.indices) ordered[slotIdx] = tb
            }
            val matched = BooleanArray(retrySlotIndices.size)
            for (tb in attemptAll) {
                var targetK = -1
                for (k in retrySlotIndices.indices) {
                    if (!matched[k] && k < bubbles.size && bubbles[k].rect == tb.rect) {
                        targetK = k
                        break
                    }
                }
                if (targetK < 0) {
                    targetK = matched.indexOfFirst { !it }
                }
                if (targetK >= 0) {
                    matched[targetK] = true
                    val origSlot = retrySlotIndices[targetK]
                    if (origSlot in ordered.indices) ordered[origSlot] = tb
                }
            }
            for (k in retrySlotIndices.indices) {
                if (!matched[k] && k < bubbles.size) {
                    val b = bubbles[k]
                    val origSlot = retrySlotIndices[k]
                    if (origSlot in ordered.indices) {
                        ordered[origSlot] = TranslatedBubble(
                            rect = b.rect,
                            originalText = b.texts.map { TranslateUtils.cleanOcrText(it) }
                                .filter { it.isNotBlank() }.joinToString(""),
                            translatedText = "",
                            backgroundColor = Color.TRANSPARENT,
                            fontSize = b.fontSize,
                            direction = b.direction,
                            angle = b.angle,
                            centerX = b.centerX,
                            centerY = b.centerY,
                            originalGeometry = b.originalGeometry,
                            balloonRect = b.balloonRect,
                            failed = true,
                        )
                    }
                }
            }
            return ordered.filterNotNull()
        }
    }

    /**
     * OCR 阶段：检测 + 识别，**持 `OcrLock`（全局串行）**。
     *
     * ⚠️ 与旧实现的关键区别：以前 `runTranslate` **从 OCR 一直持锁到翻译结束**，
     * 所以两页之间不可能重叠。这里锁只覆盖 OCR —— 翻译请求不碰 OCR 引擎单例，
     * 放开之后「第 1 页发出请求」与「第 2 页开始 OCR」才能并行（用户要的提速）。
     */
    /**
     * 等 OCR 引擎锁（带超时）。拿到 true；超时 false。
     *
     * ⚠️ 超时**必须**由调用方如实记账（记失败 + 日志）：静默跳过会让"进度在涨但什么都没翻"
     * 且完全没有线索（见 [ocrPhase] 的注释）。
     */
    /** 从已保存的 OCR / 部分译文载荷恢复准备页，翻译时不再重新 OCR。 */
    private suspend fun cachedPreparedPage(
        page: Int,
        policy: PageRetryPolicy = PageRetryPolicy(),
    ): PreparedPage? {
        if (policy.forceReOcr) return null
        if (!sourcePageAvailable(page)) return null
        val row = rows.value[page] ?: return null
        if (row.state != ImportedPageTranslation.STATE_OCR &&
            row.state != ImportedPageTranslation.STATE_FAILED &&
            row.state != ImportedPageTranslation.STATE_PARTIAL
        ) return null
        val allDecoded = PageTranslationCodec.fromOcrRow(
            row, appPrefs.getFloat("Manga_Font_Size", 16f), Color.TRANSPARENT
        ) ?: return null
        if (allDecoded.isEmpty()) return null
        val bitmap = loadFull(page) ?: return null
        val restoreContext = currentCoroutineContext()
        val attached = eraseSession.restore(page, row.bubbleRects, allDecoded, bitmap) {
            restoreContext.ensureActive()
        }
        fun toRegion(tb: TranslatedBubble) = BubbleRegion(
            rect = tb.rect,
            texts = listOf(tb.originalText),
            fontSize = tb.fontSize,
            direction = tb.direction,
            angle = tb.angle,
            centerX = tb.centerX,
            centerY = tb.centerY,
            balloonRect = tb.balloonRect,
            originalGeometry = tb.originalGeometry,
        )
        val srcLang = row.sourceLang ?: customPrefs.getString("Source_Language", "ja")
        val tgtLang = row.targetLang ?: customPrefs.getString("Target_Language", "zh")
        if (row.state == ImportedPageTranslation.STATE_PARTIAL && policy.onlyFailedBubbles) {
            val preservedSlots = LinkedHashMap<Int, TranslatedBubble>()
            val retryIndices = ArrayList<Int>()
            val retryRegions = ArrayList<BubbleRegion>()
            attached.forEachIndexed { idx, tb ->
                if (!tb.failed && tb.translatedText.isNotBlank()) {
                    preservedSlots[idx] = tb
                } else {
                    retryIndices += idx
                    retryRegions += toRegion(tb)
                }
            }
            if (retryRegions.isNotEmpty() && preservedSlots.isNotEmpty()) {
                return PreparedPage(
                    bitmap = bitmap,
                    bubbles = retryRegions,
                    det = lastDet,
                    ocr = lastOcr,
                    srcLang = srcLang,
                    tgtLang = tgtLang,
                    eraseEpoch = eraseSession.token(page),
                    preservedSlots = preservedSlots,
                    retrySlotIndices = retryIndices,
                    totalOriginalSlots = attached.size,
                )
            }
        }
        val allRegions = attached.map(::toRegion)
        return PreparedPage(
            bitmap = bitmap,
            bubbles = allRegions,
            det = lastDet,
            ocr = lastOcr,
            srcLang = srcLang,
            tgtLang = tgtLang,
            eraseEpoch = eraseSession.token(page),
        )
    }

    /** 把 OCR 气泡先保存成「原文态」记录；翻译完成后再原地替换为 SUCCESS。 */
    private suspend fun saveOcrRecord(
        page: Int,
        bubbles: List<BubbleRegion>,
        sourceLang: String,
        targetLang: String,
        source: Bitmap,
        eraseEpoch: Long,
    ) {
        val originals = bubbles.map { bubble ->
            TranslatedBubble(
                rect = bubble.rect,
                originalText = bubble.texts.map { TranslateUtils.cleanOcrText(it) }
                    .filter { it.isNotBlank() }.joinToString(""),
                translatedText = "",
                backgroundColor = Color.TRANSPARENT,
                fontSize = bubble.fontSize,
                direction = bubble.direction,
                angle = bubble.angle,
                centerX = bubble.centerX,
                centerY = bubble.centerY,
                balloonRect = bubble.balloonRect,
                originalGeometry = bubble.originalGeometry,
            )
        }
        val sourceText = PageTranslationCodec.sourceText(originals)
        val bubbleRects = PageTranslationCodec.bubbleRects(originals)
        eraseSession.commit(page, bubbleRects, originals, source,eraseEpoch)
        val old = rows.value[page]
        val row = ImportedPageTranslation(
            mangaId = manga.id,
            pageIndex = page,
            state = ImportedPageTranslation.STATE_OCR,
            sourceText = sourceText,
            translatedText = null,
            bubbleRects = bubbleRects,
            failCode = null,
            failMessage = null,
            updatedAtMs = System.currentTimeMillis(),
            mangaKey = mangaKey,
            translatorName = old?.translatorName,
            sourceLang = sourceLang,
            targetLang = targetLang,
        )
        rows.update { it + (page to row) }
        dao.upsert(row)
        version.value += 1
    }

    private suspend fun showOcrOnlyPageSafely(page: Int, prep: PreparedPage): Boolean {
        return try {
            showOcrOnlyPage(page, prep)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogCollector.e(TAG, "OCR 结果上屏失败 page=$page", e)
            withContext(NonCancellable) {
                runCatching {
                    fail(page, "OCR_DISPLAY_FAILED", e.message ?: context.getString(R.string.reader_translate_failed))
                }
            }
            false
        }
    }

    private suspend fun showOcrOnlyPage(page: Int, prep: PreparedPage): Boolean {
        if (prep.bubbles.isEmpty()) {
            if (!prep.bitmap.isRecycled) prep.bitmap.recycle()
            return false
        }
        val originals = prep.bubbles.map { bubble ->
            TranslatedBubble(
                rect = bubble.rect,
                originalText = bubble.texts.map { TranslateUtils.cleanOcrText(it) }
                    .filter { it.isNotBlank() }.joinToString(""),
                translatedText = "",
                backgroundColor = Color.TRANSPARENT,
                fontSize = bubble.fontSize,
                direction = bubble.direction,
                angle = bubble.angle,
                centerX = bubble.centerX,
                centerY = bubble.centerY,
                balloonRect = bubble.balloonRect,
                originalGeometry = bubble.originalGeometry,
            )
        }
        try {
            if (isWebtoonActive()) {
                val cfg = cacheManager.getOverlayConfig(appPrefs)
                renderWebtoonInto(
                    pageIndex = page,
                    bubbles = originals,
                    mode = TranslationCacheManager.OverlayMode.ORIGINAL,
                    fullSource = prep.bitmap,
                    cfg = cfg,
                    det = prep.det,
                    payload = payloadOf(page),
                )
                withContext(Dispatchers.Main) { onPageVisual(page) }
            } else if (page == currentPageProvider()) {
                val cfg = cacheManager.getOverlayConfig(appPrefs)
                renderInto(page, originals, TranslationCacheManager.OverlayMode.ORIGINAL, prep.bitmap, cfg, prep.det)
                withContext(Dispatchers.Main) { onVisual() }
            }
        } finally {
            if (!prep.bitmap.isRecycled) prep.bitmap.recycle()
        }
        return true
    }

    private suspend fun acquireOcrLockWithWait(page: Int): Long {
        OcrLock.acquire(currentCoroutineContext()[Job], "reader OCR page=$page").let { if (it != 0L) return it }
        var waited = 0L
        while (waited < OCR_LOCK_WAIT_TIMEOUT_MS) {
            delay(OCR_LOCK_POLL_MS)
            waited += OCR_LOCK_POLL_MS
            OcrLock.acquire(currentCoroutineContext()[Job], "reader OCR page=$page").let { if (it != 0L) return it }
            if (waited % 5_000L < OCR_LOCK_POLL_MS) {
                LogCollector.d(TAG, "OCR 阶段：等待引擎锁 ${waited}ms（page=$page，持有 ${OcrLock.heldMs()}ms）")
            }
        }
        return 0L
    }
    /**
     * OCR 阶段的**入口**：只负责登记「OCR 有需求」这个窗口，真正的活在 [ocrPhaseLocked]。
     *
     * ⚠️ 为什么要多包这一层：`OcrLock.beginOcrDemand()` / `endOcrDemand()` 必须**成对**，
     * 而 `ocrPhaseLocked` 里有十几处 `return`（等锁超时、模型缺失、位图加载失败、取消…）——
     * 在函数体里逐个补 `end` 是必漏的写法。包一层 `try/finally` 就构造性保证了配对。
     *
     * 窗口**只包 OCR 阶段、不包整章任务**：超分据此让路（见 `OcrLock.beginOcrDemand` 的注释），
     * 但整章翻译期间超分仍然跑得起来（用户口径：超分要和翻译中一起出现）。
     */
    private suspend fun ocrPhase(page: Int, trackForegroundPage: Boolean = false): PreparedPage? {
        val retryPolicy = pageRetryPolicies.remove(page) ?: PageRetryPolicy()
        if (!sourcePageAvailable(page)) return null
        // 图片模式：整条本地 OCR/检测链路都不进入，直接走云端图片接口。
        if (isImageMode()) return imagePhase(page)
        // 翻译模式下已有 OCR / 部分译文载荷时，按本次重试策略直接复用（除非用户明确要求重新 OCR）。
        if (!isOcrOnlyMode()) {
            cachedPreparedPage(page, retryPolicy)?.let { return it }
        }
        val eraseEpoch = eraseSession.begin(page)
        val prep = run {
            OcrLock.beginOcrDemand()
            try {
                ocrPhaseLocked(page, trackForegroundPage, eraseEpoch)
            } finally {
                OcrLock.endOcrDemand()
            }
        } ?: return null
        // OCR 识别与 OcrLock 已全部释放：在锁外落盘 .bin 与写库，避免像素 SHA-256 与磁盘 IO 阻塞超分/下一识别
        try {
            withContext(NonCancellable) {
                saveOcrRecord(page, prep.bubbles, prep.srcLang, prep.tgtLang, prep.bitmap, eraseEpoch)
            }
        } catch (e: Exception) {
            LogCollector.w(TAG, "OCR 落库失败（保留内存产物继续翻译）page=$page: ${e.message}")
        }
        return prep
    }

    /**
     * 图片模式准备阶段：加载页图 → 云端图片接口。不获取 `OcrLock`，也不初始化本地 OCR。
     * 失败/取消时自行回收位图；成功时位图交给 [translatePhase] 的 finally 回收。
     *
     * ⚠️ **同一宿主的图片请求必须保持串行**：取消用的是 `api.cancelTranslation()`（接口没有
     * 单个请求句柄）= **取消该实例上全部在飞请求**。现在手动/自动/增量/章节四条路径都在
     * “准备”阶段发出请求且是串行的，所以取消只会命中自己那一条；如果以后把图片请求改成
     * 并发 N（像文本翻译那样），必须先让每个请求持有自己的接口实例，否则取消一页会把别人的
     * 在飞请求一起掐掉 —— 而被掐的那条**不会回调**，等待方会永久挂起（见 `InFlightRequests` 注释）。
     */
    private suspend fun imagePhase(page: Int): PreparedPage? {
        val bitmap = loadFull(page)
        if (bitmap == null) {
            val msg = loadError(page) ?: context.getString(R.string.reader_translate_load_failed)
            withContext(NonCancellable) { runCatching { fail(page, "PROCESS_EXCEPTION", msg) } }
            return null
        }
        val api = imageTranslator()
        if (api == null) {
            bitmap.recycle()
            ImageTranslationLog.configMissing(
                ImageTranslatorFactory.providerId(customPrefs),
                "reader page=$page",
                missing = "factory returned null（见 ImageTranslatorFactory 的同段日志）",
            )
            val msg = context.getString(R.string.image_translate_api_not_configured)
            withContext(NonCancellable) { runCatching { fail(page, "IMAGE_API_NOT_CONFIGURED", msg) } }
            return null
        }

        val srcLang = customPrefs.getString("Source_Language", "ja")
        val tgtLang = customPrefs.getString("Target_Language", "zh")
        TranslationBusyRegistry.enter()
        try {
            val result = suspendCancellableCoroutine<TranslationResult> { cont ->
                api.getTranslation(bitmap, srcLang, tgtLang, "reader page=$page") { outcome ->
                    if (cont.isActive) cont.resume(outcome)
                }
                cont.invokeOnCancellation { api.cancelTranslation() }
            }
            when (result) {
                is TranslationResult.Success -> {
                    val payload = result.image
                        ?: ImageTranslationPayload(blocks = emptyList(), text = result.translatedText)
                    val text = payload.text.ifBlank {
                        payload.blocks.joinToString("\n") { it.translatedText }
                    }
                    if (text.isBlank() && payload.blocks.isEmpty()) {
                        bitmap.recycle()
                        val msg = context.getString(R.string.image_translate_empty)
                        withContext(NonCancellable) { runCatching { fail(page, "IMAGE_EMPTY", msg) } }
                        return null
                    }
                    return PreparedPage(
                        bitmap = bitmap,
                        bubbles = emptyList(),
                        det = lastDet,
                        ocr = lastOcr,
                        srcLang = srcLang,
                        tgtLang = tgtLang,
                        image = if (payload.text.isBlank()) payload.copy(text = text) else payload,
                    )
                }
                is TranslationResult.Error -> {
                    bitmap.recycle()
                    // 失败详情已由 ImageTranslate 的 ✗ 行落盘（ctx 带页号）；这里只负责把行标失败
                    val msg = result.error.message ?: context.getString(R.string.image_translate_empty)
                    withContext(NonCancellable) {
                        runCatching { fail(page, "IMAGE_TRANSLATE_FAILED", msg) }
                    }
                    return null
                }
            }
        } catch (e: CancellationException) {
            if (!bitmap.isRecycled) bitmap.recycle()
            throw e
        } catch (e: Exception) {
            if (!bitmap.isRecycled) bitmap.recycle()
            LogCollector.e(TAG, "图片翻译异常 page=$page", e)
            withContext(NonCancellable) {
                runCatching { fail(page, "PROCESS_EXCEPTION", e.message ?: context.getString(R.string.image_translate_empty)) }
            }
            return null
        } finally {
            TranslationBusyRegistry.exit()
        }
    }

    private suspend fun ocrPhaseLocked(page: Int, trackForegroundPage: Boolean, eraseEpoch: Long): PreparedPage? {
        // 先在锁外从磁盘/压缩包解码全尺寸原图，避免磁盘 IO 白占全局 OcrLock 阻塞其他任务或自动超分。
        val bitmap = loadFull(page)
        if (bitmap == null) {
            val msg = loadError(page) ?: context.getString(R.string.reader_translate_load_failed)
            withContext(NonCancellable) { runCatching { fail(page, "PROCESS_EXCEPTION", msg) } }
            return null
        }
        // ⚠️ **等锁必须有超时，且超时要如实记账**（2026-09-28 用户报的"进度在涨、什么都没翻、
        // 正在翻译的卡片直接消失"就是这个静默 return null 造成的）：
        // 以前 `while (isRunning) delay()` 之后 `tryAcquire()` 一旦被别人抢先就**静默返回 null** ——
        // 这一页于是既不翻、也不记失败、连日志都没有，而流水线照样把它算作"已结算"（done+1）
        // → 面板上那一行消失、进度在涨、取消后"什么都没留下"。
        val ocrToken = try {
            acquireOcrLockWithWait(page)
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (!bitmap.isRecycled) bitmap.recycle()
            throw e
        }
        if (ocrToken == 0L) {
            if (!bitmap.isRecycled) bitmap.recycle()
            val msg = context.getString(R.string.reader_translate_ocr_busy)
            LogCollector.w(TAG, "OCR 阶段：等待引擎锁超时 page=$page（别的翻译一直占着）→ 本页记为失败")
            withContext(kotlinx.coroutines.NonCancellable) { runCatching { fail(page, "PROCESS_EXCEPTION", msg) } }
            return null
        }
        // 识别调用可能超过 OcrLock 的 30s 自愈窗口；必须在整个锁区间持续心跳，
        // 否则下一页等待时会误判当前 PP-OCR 单例已失主并并发进入同一会话。
        val heartbeatJob = OcrLock.startHeartbeat(ocrToken)
        try {
            if (trackForegroundPage) {
                foregroundOcrPages += page
                withContext(NonCancellable + Dispatchers.Main) { onVisual() }
            }
            val (det, ocr) = try {
                // startHeartbeat 覆盖模型加载和后续 native OCR，避免长页识别触发 30s 锁自愈。
                TranslationEngineInit.ensureReady(context)
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!bitmap.isRecycled) bitmap.recycle()
                throw e
            } catch (e: Exception) {
                if (!bitmap.isRecycled) bitmap.recycle()
                LogCollector.e(TAG, "engine init failed page=$page", e)
                val msg = context.getString(R.string.reader_translate_model_missing, e.message.orEmpty())
                withContext(NonCancellable) { runCatching { upsertState(page, ImportedPageTranslation.STATE_IDLE) } }
                // 失败原因落库，面板行里能看到
                withContext(NonCancellable) { runCatching { fail(page, "OCR_MODEL_MISSING", msg) } }
                return null
            }
            val srcLang = customPrefs.getString("Source_Language", "ja")
            val tgtLang = customPrefs.getString("Target_Language", "zh")
            val overlayConfig = cacheManager.getOverlayConfig(appPrefs)
            val rtDirection = RtTextDirection.load(appPrefs)
            return try {
                val ocrStartElapsed = android.os.SystemClock.elapsedRealtime()
                val blocks = DetectionBridge.runOCR(
                    bitmap, srcLang, det.value, ocr.value, context,
                    appPrefs.getBoolean(MangaModeConfig.KEY_KEEP_TEXT_FREE, true),
                    rtDirection,
                )
                val bubbles = DetectionBridge.ocrToBubbleRegions(
                    blocks, RtTextDirection.resolve(det, rtDirection, overlayConfig.textDirection)
                )
                val ocrEndElapsed = android.os.SystemClock.elapsedRealtime()
                val hasRecognizedText = bubbles.any { bubble ->
                    bubble.texts.any { TranslateUtils.cleanOcrText(it).isNotBlank() }
                }
                if (!hasRecognizedText) {
                    withContext(NonCancellable) {
                        fail(page, "OCR_EMPTY", context.getString(R.string.reader_translate_ocr_empty))
                    }
                    if (!bitmap.isRecycled) bitmap.recycle()
                    null
                } else {
                    PreparedPage(
                        bitmap, bubbles, det, ocr, srcLang, tgtLang,
                        eraseEpoch = eraseEpoch,
                        ocrStartElapsedMs = ocrStartElapsed,
                        ocrEndElapsedMs = ocrEndElapsed,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // ⚠️ **取消不是失败**：掐流水线/退出时，正在 OCR 的这一页会被取消 ——
                // 若照 `catch (Exception)` 处理就会把它标成「失败」（面板上冒出一堆用户没见过的失败页，
                // 还得手动清）。取消就原样抛出：页留在原状态，任务按"未完成"结算。
                if (!bitmap.isRecycled) bitmap.recycle()
                throw e
            } catch (e: Exception) {
                if (!bitmap.isRecycled) bitmap.recycle()
                LogCollector.e(TAG, "OCR 阶段失败 page=$page", e)
                withContext(NonCancellable) {
                    runCatching { fail(page, "PROCESS_EXCEPTION", e.message ?: "OCR failed") }
                }
                null
            }
        } finally {
            if (trackForegroundPage) {
                foregroundOcrPages -= page
                withContext(NonCancellable + Dispatchers.Main) { onVisual() }
            }
            heartbeatJob.cancel()
            OcrLock.release(ocrToken)
        }
    }

    /**
     * 翻译阶段：文本缓存 → 调翻译 API（**并发，不持 OcrLock**）→（当前页才）渲染 → 写库。
     *
     * ⚠️ **本阶段绝不受手动/队列的 `cancelFlag` 影响**（见 [ReaderBatchHost] 的取消判据）：
     * 章节任务由 `ChapterJobRunner` 用协程取消来停，抢用同一个标志会让**整章翻译直接报废**
     * （2026-09-28 的致命 bug，注释见 [startChapterJob]）。
     *
     * @return true = 这一页真的翻出来了（用于任务面板上的成功计数）
     */
    /**
     * 图片模式落库/上屏：有 blocks 就复用 OCR 那套气泡渲染与序列化；
     * 没有 blocks 就存“成功但无坐标”的行，当前页用文本弹窗展示。
     */
    private suspend fun applyImageTranslation(page: Int, prep: PreparedPage): Boolean {
        currentCoroutineContext().ensureActive()
        val payload = prep.image ?: return false
        val bubbles = payload.blocks.mapNotNull { it.toTranslatedBubble() }
        val sourceText: String?
        val translatedText: String
        val bubbleRects: String?
        if (bubbles.isNotEmpty()) {
            sourceText = PageTranslationCodec.sourceText(bubbles)
            translatedText = PageTranslationCodec.translatedText(bubbles)
            bubbleRects = PageTranslationCodec.bubbleRects(bubbles)
            if (!isWebtoonActive() && page == currentPageProvider()) {
                val overlayConfig = cacheManager.getOverlayConfig(appPrefs)
                renderInto(
                    page,
                    bubbles,
                    TranslationCacheManager.OverlayMode.TRANSLATED,
                    prep.bitmap,
                    overlayConfig,
                    prep.det,
                )
            }
        } else {
            val plain = payload.text.ifBlank {
                payload.blocks.joinToString("\n") { it.translatedText }
            }
            if (plain.isBlank()) {
                fail(page, "IMAGE_EMPTY", context.getString(R.string.image_translate_empty))
                return false
            }
            sourceText = null
            translatedText = plain
            bubbleRects = null
            if (isPageVisibleOnScreen(page)) {
                withContext(Dispatchers.Main) { onImageText(page, plain) }
            }
        }
        currentCoroutineContext().ensureActive()

        val row = ImportedPageTranslation(
            mangaId = manga.id,
            pageIndex = page,
            state = ImportedPageTranslation.STATE_SUCCESS,
            sourceText = sourceText,
            translatedText = translatedText,
            bubbleRects = bubbleRects,
            failCode = null,
            failMessage = null,
            updatedAtMs = System.currentTimeMillis(),
            mangaKey = mangaKey,
            translatorName = ImageTranslatorFactory.label(context, customPrefs),
            sourceLang = prep.srcLang,
            targetLang = prep.tgtLang,
            ocrModel = "image",
        )
        rows.update { it + (page to row) }
        dao.upsert(row)
        version.value += 1
        if (bubbles.isNotEmpty() && isWebtoonActive()) {
            val overlayConfig = cacheManager.getOverlayConfig(appPrefs)
            renderWebtoonInto(
                pageIndex = page,
                bubbles = bubbles,
                mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                fullSource = prep.bitmap,
                cfg = overlayConfig,
                det = prep.det,
                payload = RenderPayload.from(row),
            )
        }
        withContext(Dispatchers.Main) { onPageVisual(page) }
        // 只额外记「无坐标」这一跳：有坐标的成功由 ImageTranslate 的 ✓ 行覆盖，别每页刷三行
        if (bubbles.isEmpty()) {
            LogCollector.d(TAG, "图片翻译落库 page=$page textOnly=true chars=${translatedText.length}")
        }
        return true
    }

    private fun ImageTextBlock.toTranslatedBubble(): TranslatedBubble? {
        if (right <= left || bottom <= top) return null
        val translated = translatedText.ifBlank { sourceText }
        if (translated.isBlank()) return null
        return TranslatedBubble(
            rect = Rect(left, top, right, bottom),
            originalText = sourceText,
            translatedText = translated,
            backgroundColor = Color.TRANSPARENT,
            fontSize = fontSize.coerceAtLeast(1f),
            direction = if (vertical) TextDirection.VERTICAL_RL else TextDirection.HORIZONTAL,
        )
    }

    /**
     * 增量与整章批量共用的单页/多页合并翻译入口：
     * - 仅增量与整章路径走 [TranslateUtils.translateMultiPageBatch]，自带降级拆批 + 连续失败熔断 + 日志与状态栏提示；
     * - 单页或图片/仅OCR任务自动落回 [translatePhase]。
     */
    private suspend fun translatePagesBatch(
        items: List<Pair<Int, PreparedPage>>,
        label: String,
        allowAutoSr: Boolean,
        externalTrace: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ): Map<Int, Boolean> {
        if (items.isEmpty()) return emptyMap()
        if (items.size == 1 || isOcrOnlyMode() || items.any { it.second.image != null }) {
            val res = LinkedHashMap<Int, Boolean>(items.size)
            for ((page, prep) in items) {
                res[page] = translatePhase(page, prep, label = label, allowAutoSr = allowAutoSr, externalTrace = externalTrace)
            }
            return res
        }

        val results = LinkedHashMap<Int, Boolean>(items.size)
        val srJobs = LinkedHashMap<Int, Job>()
        val preErasePlans = LinkedHashMap<Int, CompletableDeferred<com.moe.starflow.manga.render.erase.PrecomputedErasePlan?>>()
        var batchPreEraseJob: Job? = null
        var translator: TranslationTextAPI? = null
        val startedAt = System.currentTimeMillis()
        val pagesLabel = items.joinToString(",") { "P${displayPageNumber(it.first)}" }
        val earliestOcrStart = items.map { it.second.ocrStartElapsedMs }.filter { it > 0L }.minOrNull()
        val ownsTrace = externalTrace == null
        val batchTrace = externalTrace ?: com.moe.starflow.telemetry.PipelineTraceRecorder(
            module = com.moe.starflow.telemetry.PipelineModule.MANGA_READER,
            mode = "${label}_BATCH_${items.size}",
            title = "$pagesLabel · $label ${items.size} 页合批",
            initialStartElapsedMs = earliestOcrStart,
            meta = traceMetaFor(
                items.map { it.first },
                if (label == "增量") com.moe.starflow.telemetry.TraceRunKind.AHEAD_WINDOW
                else com.moe.starflow.telemetry.TraceRunKind.CHAPTER_SEGMENT,
            ),
        )
        val savedTraceRef = java.util.concurrent.atomic.AtomicReference<Deferred<Long>?>(null)
        for ((pIdx, prep) in items) {
            val pLabel = "P${displayPageNumber(pIdx)}"
            if (prep.ocrStartElapsedMs > 0L && prep.ocrEndElapsedMs >= prep.ocrStartElapsedMs) {
                batchTrace.recordElapsedSpan(
                    com.moe.starflow.telemetry.TraceLane.LOCK,
                    com.moe.starflow.telemetry.TraceSpanKind.LOCK,
                    "OcrLock $pLabel",
                    prep.ocrStartElapsedMs,
                    prep.ocrEndElapsedMs,
                    fn = "ocrPhaseLocked()",
                    pageLabel = pLabel,
                    stage = "OCR",
                )
                batchTrace.recordElapsedSpan(
                    com.moe.starflow.telemetry.TraceLane.OCR,
                    com.moe.starflow.telemetry.TraceSpanKind.OCR,
                    "$pLabel OCR (${prep.bubbles.size}泡)",
                    prep.ocrStartElapsedMs,
                    prep.ocrEndElapsedMs,
                    fn = "DetectionBridge.runOCR()",
                    pageLabel = pLabel,
                    stage = "OCR",
                )
            }
        }
        LogCollector.d(
            TAG,
            "$label 多页合批 [$pagesLabel] 开始：共 ${items.size} 页，总气泡=${items.sumOf { it.second.bubbles.size }}"
        )

        var batchCancelled = false
        try {
            val validItems = mutableListOf<Pair<Int, PreparedPage>>()
            for ((page, prep) in items) {
                if (!sourcePageAvailable(page)) {
                    results[page] = false
                    continue
                }
                if (prep.bubbles.isEmpty()) {
                    fail(page, "OCR_EMPTY", context.getString(R.string.reader_translate_ocr_empty))
                    results[page] = false
                    continue
                }
                upsertState(page, ImportedPageTranslation.STATE_TRANSLATING)
                renderLru.remove(partialKey(page, baseSig(page)))
                clearWebtoonPartial(page)
                validItems += page to prep
            }
            if (validItems.isEmpty()) return results

            translator = TranslatorFactory.create(context, customPrefs, TranslatorFactory.Mode.MANGA)
            val activeTranslator = translator
            if (activeTranslator == null) {
                val msg = context.getString(R.string.reader_translate_api_not_configured)
                validItems.forEach { (page, prep) ->
                    if (prep.hasPreservedSucceeded) {
                        preservePartialOnRetryFailure(page, prep, "TRANSLATION_API_NOT_CONFIGURED", msg)
                    } else {
                        fail(page, "TRANSLATION_API_NOT_CONFIGURED", msg, preserveGeometry = true)
                    }
                    results[page] = false
                }
                return results
            }

            // 按页先查文本缓存（精确/模糊，按语向与引擎/配置作用域隔离），未命中的气泡才打包进多页 AI 请求；保留原阅读顺序
            val partitionsByPage = LinkedHashMap<Int, TextCachePartition>(validItems.size)
            val scopeKeysByPage = HashMap<Int, String>(validItems.size)
            val apiInputs = mutableListOf<TranslateUtils.PageBubbleInput>()
            for ((page, prep) in validItems) {
                val scopeKey = textCacheScopeKey(prep.srcLang, prep.tgtLang, activeTranslator)
                scopeKeysByPage[page] = scopeKey
                val partition = partitionWithTextCache(prep.bubbles, scopeKey)
                partitionsByPage[page] = partition
                if (partition.needApiBubbles.isNotEmpty()) {
                    apiInputs += TranslateUtils.PageBubbleInput(
                        pageIndex = page,
                        bubbles = partition.needApiBubbles,
                        displayPageNumber = displayPageNumber(page),
                    )
                }
            }

            val lockedEraseMode = com.moe.starflow.manga.render.erase.EraserFactory.effectiveModeFromPrefs(appPrefs)
            val lockedBubbleModel = com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(appPrefs)
            val isLocalHeavy = activeTranslator.isLocalHeavyEngine()
            batchTrace.engineSummary = listOf(
                validItems.first().second.ocr.name,
                activeTranslator.effectiveEngineName,
                if (lockedEraseMode != com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF) "擦除" else "",
                if (allowAutoSr) "SR" else "",
            ).filter { it.isNotBlank() }.joinToString(" · ")
            fun attachBatchSrTrace(pageIdx: Int): (Long, Long) -> Unit = { srS, srE ->
                val span = com.moe.starflow.telemetry.TraceSpan(
                    lane = com.moe.starflow.telemetry.TraceLane.SR,
                    kind = com.moe.starflow.telemetry.TraceSpanKind.SR,
                    label = "P${displayPageNumber(pageIdx)} 自动超分",
                    startMs = (srS - batchTrace.startElapsedMs).coerceAtLeast(0L),
                    endMs = (srE - batchTrace.startElapsedMs).coerceAtLeast((srS - batchTrace.startElapsedMs).coerceAtLeast(0L)),
                    fn = "startAutoSrAfterJob()",
                )
                val saved = savedTraceRef.get()
                if (saved != null) {
                    com.moe.starflow.telemetry.PipelineTraceStore.appendLateSpanAsync(context, saved, span)
                } else {
                    batchTrace.recordElapsedSpan(span.lane, span.kind, span.label, srS, srE, fn = span.fn)
                }
            }
            if (isLocalHeavy) {
                // 本地重计算引擎：先跑完自动超分再跑本地翻译，且不与翻译并发预擦除
                if (allowAutoSr) {
                    for ((page, prep) in validItems) {
                        startAutoSrAfterJob(page, prep.bitmap, null, attachBatchSrTrace(page))?.let { srJobs[page] = it }
                    }
                    srJobs.values.forEach { it.join() }
                }
            } else {
                // 云端引擎：在多页大包 API 等待期内顺序预跑各页擦除规划，全部预擦除结束后再起自动超分（保译文 0ms 上屏、CPU 零争抢）
                val needPreErase = lockedEraseMode != com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF &&
                    apiInputs.isNotEmpty()
                if (needPreErase) {
                    for ((page, _) in validItems) {
                        preErasePlans[page] = CompletableDeferred()
                    }
                    val preTraceCtx = currentCoroutineContext()[com.moe.starflow.utils.TraceLogContext] ?: kotlin.coroutines.EmptyCoroutineContext
                    batchPreEraseJob = scope.launch(Dispatchers.Default + preTraceCtx) {
                        val ctx = currentCoroutineContext()
                        try {
                            for ((page, prep) in validItems) {
                                if (!isActive) break
                                val preSpan = batchTrace.beginSpan(
                                    com.moe.starflow.telemetry.TraceLane.ERASE,
                                    com.moe.starflow.telemetry.TraceSpanKind.ERASE,
                                    "P${displayPageNumber(page)} 批内预擦除",
                                    lockState = "藏进大包 RTT",
                                    fn = "precomputeFromOcr()",
                                )
                                val plan = try {
                                    if (!prep.hasPreservedSucceeded && prep.eraseEpoch != null && !prep.bitmap.isRecycled) {
                                        runCatching {
                                            com.moe.starflow.manga.render.erase.EraseSnapshotPlanner.precomputeFromOcr(
                                                context = context,
                                                sourceBitmap = prep.bitmap,
                                                ocrBubbles = prep.bubbles,
                                                eraseMode = lockedEraseMode,
                                                bubbleModel = lockedBubbleModel,
                                                pageKey = "reader-pre:$mangaKey:page=$page",
                                                check = { ctx.ensureActive() },
                                            )
                                        }.onFailure { err ->
                                            if (err is CancellationException) throw err
                                            LogCollector.w(TAG, "多页异步预擦除失败 page=$page: ${err.javaClass.simpleName}")
                                        }.getOrNull()
                                    } else null
                                } finally {
                                    preSpan.end()
                                }
                                preErasePlans[page]?.complete(plan)
                            }
                        } finally {
                            preErasePlans.values.forEach { if (!it.isCompleted) it.complete(null) }
                        }
                    }
                    if (allowAutoSr) {
                        val preJob = batchPreEraseJob
                        for ((page, prep) in validItems) {
                            startAutoSrAfterJob(page, prep.bitmap, preJob, attachBatchSrTrace(page))?.let { srJobs[page] = it }
                        }
                    }
                } else if (allowAutoSr) {
                    for ((page, prep) in validItems) {
                        startAutoSrAfterJob(page, prep.bitmap, null, attachBatchSrTrace(page))?.let { srJobs[page] = it }
                    }
                }
            }

            val firstPrep = validItems.first().second
            val contextEnabled = appPrefs.getBoolean("game_context_enabled", false)
            val batchCoroutineContext = currentCoroutineContext()
            val outcomesByPage = if (apiInputs.isNotEmpty()) {
                // 按章节隔离上下文与多页请求：不同章节绝不共用同一个上下文历史，增量跨章边界也自然拆开
                val groupedByChapter = apiInputs.groupBy { chapterIndexForPage(it.pageIndex) }
                val merged = LinkedHashMap<Int, TranslateUtils.PageBatchOutcome>(apiInputs.size)
                for ((chIdx, chInputs) in groupedByChapter) {
                    val chHistory = contextHistoryForChapter(chIdx)
                    val apiSpan = batchTrace.beginSpan(
                        com.moe.starflow.telemetry.TraceLane.API,
                        com.moe.starflow.telemetry.TraceSpanKind.API,
                        "${chInputs.size} 页合批 API",
                        lockState = if (contextEnabled) "按章上下文" else "无上下文",
                        fn = "TranslateUtils.translateMultiPageBatch()",
                    )
                    batchTrace.incrementApiCalls(1)
                    val batchOutcomes = try {
                        com.moe.starflow.utils.withTraceStage("API") {
                            TranslateUtils.translateMultiPageBatch(
                                translator = activeTranslator,
                                pages = chInputs,
                                sourceLang = firstPrep.srcLang,
                                targetLang = firstPrep.tgtLang,
                                prefs = customPrefs,
                                contextHistory = chHistory,
                                forceContext = contextEnabled,
                                isCancelled = { !batchCoroutineContext.isActive },
                                circuitBreaker = TranslationCircuitBreaker(),
                                fallbackMode = MangaRequestPolicy.effectiveBatchFallbackMode(appPrefs, activeTranslator),
                                onDegradeNotice = { notice ->
                                    LogCollector.w(TAG, "$label 降级提示：$notice")
                                    if (uiAttached) AppNotice.show(context, notice, AppNotice.Style.BRIEF_ERROR)
                                },
                                onPhase = { msg ->
                                    notifySlowApiIfNeeded(label, msg)
                                },
                                onTraceEvent = { ev ->
                                    when (ev) {
                                        is TranslateUtils.BatchTraceEvent.MultiPageError -> {
                                            batchTrace.recordElapsedSpan(
                                                lane = com.moe.starflow.telemetry.TraceLane.API,
                                                kind = com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                                                label = "合批失败 ${ev.kind.name}",
                                                startElapsed = ev.startElapsedMs,
                                                endElapsed = ev.endElapsedMs,
                                                fn = "translateMultiPageBatch()",
                                                note = "${ev.pagesLabel}: ${ev.message}",
                                                stage = "API",
                                            )
                                        }
                                        is TranslateUtils.BatchTraceEvent.DegradeToSinglePage -> {
                                            batchTrace.recordFallback(
                                                lane = com.moe.starflow.telemetry.TraceLane.API,
                                                label = if (ev.parallel) "拆单页重试(2并发)" else "拆单页重试(串行)",
                                                note = "${ev.pagesLabel}: ${ev.reason}",
                                                fn = "translateMultiPageBatch()",
                                                stage = "FALLBACK",
                                            )
                                        }
                                        is TranslateUtils.BatchTraceEvent.SinglePageAttempt -> {
                                            if (ev.isFallback || !ev.ok) {
                                                batchTrace.incrementApiCalls(1)
                                                val pLbl = "P${ev.displayPage}"
                                                batchTrace.recordElapsedSpan(
                                                    lane = com.moe.starflow.telemetry.TraceLane.API,
                                                    kind = if (ev.ok) com.moe.starflow.telemetry.TraceSpanKind.FALLBACK else com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                                                    label = if (ev.ok) "降级单页 $pLbl ✓" else "单页 $pLbl 失败",
                                                    startElapsed = ev.startElapsedMs,
                                                    endElapsed = ev.endElapsedMs,
                                                    fn = "translateBubblesBatch($pLbl)",
                                                    note = ev.message,
                                                    pageLabel = pLbl,
                                                    stage = if (ev.ok) "FALLBACK" else "API",
                                                )
                                            }
                                        }
                                        is TranslateUtils.BatchTraceEvent.PerBubbleFallback -> {
                                            batchTrace.incrementApiCalls(ev.bubbleCount)
                                            val pLbl = "P${ev.displayPage}"
                                            val okCnt = (ev.bubbleCount - ev.failedCount).coerceAtLeast(0)
                                            batchTrace.recordElapsedSpan(
                                                lane = com.moe.starflow.telemetry.TraceLane.API,
                                                kind = if (ev.failedCount == 0) com.moe.starflow.telemetry.TraceSpanKind.FALLBACK else com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                                                label = "$pLbl 逐气泡 $okCnt/${ev.bubbleCount}",
                                                startElapsed = ev.startElapsedMs,
                                                endElapsed = ev.endElapsedMs,
                                                fn = "translateBubblesSequential($pLbl)",
                                                note = if (ev.failedCount > 0) "失败 ${ev.failedCount} 泡: ${ev.sampleError}" else "逐气泡全部恢复",
                                                pageLabel = pLbl,
                                                stage = "FALLBACK",
                                            )
                                        }
                                        is TranslateUtils.BatchTraceEvent.CircuitBreakerTripped -> {
                                            batchTrace.markBreaker(
                                                reason = ev.reason,
                                                atMs = (ev.atElapsedMs - batchTrace.startElapsedMs).coerceAtLeast(0L),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    } finally {
                        apiSpan.end()
                    }
                    batchTrace.markTtfp()
                    batchOutcomes.forEach { merged[it.pageIndex] = it }
                }
                merged
            } else {
                emptyMap()
            }

            val overlayConfig = cacheManager.getOverlayConfig(appPrefs)
            val partialPages = HashSet<Int>()

            for ((page, prep) in validItems) {
                currentCoroutineContext().ensureActive()
                val outcome = outcomesByPage[page]
                val partition = partitionsByPage[page]
                val apiFailedWithError = outcome?.error != null
                val apiErrorMsg = outcome?.error?.message ?: context.getString(R.string.reader_translate_empty)
                if (apiFailedWithError && partition?.cachedSlots.isNullOrEmpty()) {
                    if (prep.hasPreservedSucceeded) {
                        preservePartialOnRetryFailure(page, prep, "PROCESS_EXCEPTION", apiErrorMsg)
                        partialPages += page
                    } else {
                        fail(page, "PROCESS_EXCEPTION", apiErrorMsg, preserveGeometry = true)
                    }
                    results[page] = false
                    continue
                }
                val fresh = if (apiFailedWithError) emptyList() else outcome?.translated.orEmpty()
                recordFreshTextCache(
                    fresh,
                    scopeKeysByPage[page] ?: textCacheScopeKey(prep.srcLang, prep.tgtLang, activeTranslator),
                )
                val freshFailed = if (apiFailedWithError) {
                    regionsToFailedBubbles(partition?.needApiBubbles.orEmpty())
                } else {
                    outcome?.partialFailure?.failedBubbles.orEmpty()
                }
                val attemptMerged = partition?.mergeInReadingOrder(fresh + freshFailed) ?: (fresh + freshFailed)
                val allBubbles = prep.mergeWithPreserved(attemptMerged)
                val okBubbles = allBubbles.filter { !it.failed && it.translatedText.isNotBlank() }
                val failedBubbles = allBubbles.filter { it.failed || it.translatedText.isBlank() }
                if (okBubbles.isEmpty()) {
                    val errMsg = context.getString(R.string.reader_translate_empty)
                    fail(page, "TRANSLATE_EMPTY", errMsg, preserveGeometry = true)
                    results[page] = false
                    continue
                }
                val sampleErr = if (apiFailedWithError) apiErrorMsg else outcome?.partialFailure?.sampleError
                val isPartial = apiFailedWithError || failedBubbles.isNotEmpty() || (outcome?.partialFailure?.failedCount ?: 0) > 0
                outcome?.partialFailure?.let { pf ->
                    val notice = TranslateUtils.formatPartialFailureNotice(context, pf.failedCount, pf.sampleError)
                    LogCollector.w(TAG, "$label P${displayPageNumber(page)} (idx=$page) $notice")
                    if (uiAttached) AppNotice.show(context, "P${displayPageNumber(page)} $notice", AppNotice.Style.BRIEF_ERROR)
                }
                val sourceText = PageTranslationCodec.sourceText(allBubbles)
                val translatedText = PageTranslationCodec.translatedText(allBubbles)
                val bubbleRects = PageTranslationCodec.bubbleRects(allBubbles)
                val precomputedPlan = if (prep.hasPreservedSucceeded) null else preErasePlans[page]?.await()
                val committedSnapshot = prep.eraseEpoch?.let { epoch ->
                    eraseSession.commitTranslation(
                        context = context,
                        page = page,
                        payload = bubbleRects,
                        bubbles = allBubbles,
                        source = prep.bitmap,
                        eraseMode = lockedEraseMode,
                        bubbleModel = lockedBubbleModel,
                        epoch = epoch,
                        precomputed = precomputedPlan,
                        check = currentCoroutineContext().let { ctx -> { ctx.ensureActive() } },
                    )
                }
                val renderPayload = RenderPayload(sourceText, translatedText, bubbleRects)
                if (uiAttached && !isWebtoonActive() && page == currentPageProvider()) {
                    renderInto(
                        page, allBubbles, TranslationCacheManager.OverlayMode.TRANSLATED,
                        prep.bitmap, overlayConfig, prep.det,
                        precomputedSnapshot = committedSnapshot,
                        precomputedBubbleRects = bubbleRects,
                        precomputedPayload = renderPayload,
                    )
                }
                renderLru.remove(partialKey(page, baseSig(page)))
                val row = ImportedPageTranslation(
                    mangaId = manga.id,
                    pageIndex = page,
                    state = if (isPartial) ImportedPageTranslation.STATE_PARTIAL else ImportedPageTranslation.STATE_SUCCESS,
                    sourceText = sourceText,
                    translatedText = translatedText,
                    bubbleRects = bubbleRects,
                    failCode = if (isPartial) "PARTIAL_FAILURE" else null,
                    failMessage = if (isPartial) {
                        buildPartialFailMessage(okBubbles.size, allBubbles.size, sampleErr)
                    } else null,
                    updatedAtMs = System.currentTimeMillis(),
                    mangaKey = mangaKey,
                    translatorName = TranslateUtils.buildTranslatorDisplayName(activeTranslator, prep.det, prep.ocr, appPrefs),
                    sourceLang = prep.srcLang,
                    targetLang = prep.tgtLang,
                    ocrModel = prep.ocr.name,
                )
                rows.update { it + (page to row) }
                dao.upsert(row)
                version.value += 1
                if (isWebtoonActive()) {
                    renderWebtoonInto(
                        pageIndex = page,
                        bubbles = allBubbles,
                        mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                        fullSource = prep.bitmap,
                        cfg = overlayConfig,
                        det = prep.det,
                        payload = renderPayload,
                        precomputedSnapshot = committedSnapshot,
                        precomputedBubbleRects = bubbleRects,
                    )
                }
                onPageVisual(page)
                if (isPartial) partialPages += page
                results[page] = !isPartial
                // 本页已落库且不再需要源图：若预擦除与超分均已结束则立刻回收，否则待该页任务结束即回收，降低 K=3..5 峰值内存
                val srJobForPage = srJobs[page]
                val preDone = batchPreEraseJob?.isCompleted != false
                if (preDone && (srJobForPage == null || srJobForPage.isCompleted)) {
                    synchronized(prep) { if (!prep.bitmap.isRecycled) prep.bitmap.recycle() }
                } else if (preDone && srJobForPage != null) {
                    srJobForPage.invokeOnCompletion {
                        synchronized(prep) { if (!prep.bitmap.isRecycled) prep.bitmap.recycle() }
                    }
                }
            }
            return results
        } catch (e: TranslationCancelledException) {
            batchCancelled = true
            LogCollector.w(TAG, "$label 多页合批 [$pagesLabel] 被取消 → 未落库页恢复原状态")
            withContext(NonCancellable) {
                items.forEach { (page, _) ->
                    if (results[page] == null) runCatching { upsertState(page, restoredStateOnCancel(page)) }
                }
            }
            return results
        } catch (e: CancellationException) {
            batchCancelled = true
            LogCollector.d(TAG, "$label 多页合批 [$pagesLabel] 协程被取消 → 未落库页恢复原状态")
            withContext(NonCancellable) {
                items.forEach { (page, _) ->
                    if (results[page] == null) runCatching { upsertState(page, restoredStateOnCancel(page)) }
                }
            }
            throw e
        } catch (e: Exception) {
            LogCollector.e(TAG, "$label 多页合批 [$pagesLabel] 异常", e)
            val msg = e.message ?: "Unknown error"
            items.forEach { (page, prep) ->
                if (results[page] == null) {
                    if (prep.hasPreservedSucceeded) {
                        preservePartialOnRetryFailure(page, prep, "PROCESS_EXCEPTION", msg)
                    } else {
                        fail(page, "PROCESS_EXCEPTION", msg, preserveGeometry = true)
                    }
                    results[page] = false
                }
            }
            return results
        } finally {
            runCatching { translator?.release() }
            if (!currentCoroutineContext().isActive) srJobs.values.forEach { it.cancel() }
            withContext(NonCancellable) {
                runCatching { batchPreEraseJob?.cancelAndJoin() }
                srJobs.values.forEach { runCatching { it.join() } }
            }
            items.forEach { (_, prep) -> synchronized(prep) { if (!prep.bitmap.isRecycled) prep.bitmap.recycle() } }
            val okCount = results.values.count { it }
            val anyPartial = items.any { (p, _) -> stateOf(p) == ImportedPageTranslation.STATE_PARTIAL }
            if (ownsTrace) {
                val probeSnap = batchTrace.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.SUCCESS)
                val batchStatus = when {
                    batchCancelled -> com.moe.starflow.telemetry.TraceStatus.CANCELLED
                    probeSnap.breakerMs >= 0L -> com.moe.starflow.telemetry.TraceStatus.CIRCUIT_BROKEN
                    okCount == items.size -> com.moe.starflow.telemetry.TraceStatus.SUCCESS
                    okCount > 0 || anyPartial -> com.moe.starflow.telemetry.TraceStatus.PARTIAL
                    else -> com.moe.starflow.telemetry.TraceStatus.FAILED
                }
                val keys = buildList {
                    val chSet = items.map { chapterIndexForPage(it.first) }.distinct()
                    for (ch in chSet) add(com.moe.starflow.telemetry.PipelineTraceKeys.mangaChapter(mangaKey, ch))
                    for ((p, _) in items) add(com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(mangaKey, p))
                }
                val saved = com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                    context,
                    batchTrace.buildSnapshot(batchStatus),
                    keys,
                )
                savedTraceRef.set(saved)
            }
            LogCollector.d(
                TAG,
                "$label 多页合批 [$pagesLabel] 结束：成功 $okCount/${items.size}，耗时 ${System.currentTimeMillis() - startedAt}ms"
            )
        }
    }

    private suspend fun translatePhase(
        page: Int,
        prep: PreparedPage,
        /** 日志前缀（"章节" / "增量"）——两条路径共用这一段，日志要能分清是谁在翻。 */
        label: String = "章节",
        /**
         * 「翻译时自动超分」是否适用于这一条路径。
         *
         * ⚠️ **只有增量传 true**（用户口径 2026-10-01）：
         * > 「翻译本章或者超分本章都不受"翻译时自动超分"开关的影响，这个开关只影响手动/自动/增量这三个模式」
         *
         * 翻译本章是**纯翻译**批量 —— 要超分就再开一轮「超分本章」（两个批量已被互斥规则串起来，
         * 不会打架）。以前这里无条件走 `maybeStartAutoSr`，于是开关开着时**翻译本章会顺带把整章也超了**，
         * 与"这个开关只管三个页面模式"直接矛盾。
         */
        allowAutoSr: Boolean = false,
        externalTrace: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
        skipTextCache: Boolean = false,
    ): Boolean {
        if (!sourcePageAvailable(page)) {
            if (!prep.bitmap.isRecycled) prep.bitmap.recycle()
            return false
        }
        // ⚠️ 声明在 try 之外：`finally` 里要 `join()` 它再回收 prep.bitmap
        //    （并行超分时那张图还在用）。—— 分支的超分接线，合并时保留
        var srJob: Job? = null
        var preEraseJob: Deferred<com.moe.starflow.manga.render.erase.PrecomputedErasePlan?>? = null
        var translator: TranslationTextAPI? = null
        val startedAt = System.currentTimeMillis()
        val ownsTrace = externalTrace == null
        val pageTrace = externalTrace ?: com.moe.starflow.telemetry.PipelineTraceRecorder(
            module = com.moe.starflow.telemetry.PipelineModule.MANGA_READER,
            mode = if (prep.image != null) "IMAGE" else if (isOcrOnlyMode()) "OCR_ONLY" else label,
            title = "P${displayPageNumber(page)} · $label",
            engineSummary = "${prep.ocr.name}",
            initialStartElapsedMs = prep.ocrStartElapsedMs.takeIf { it > 0L },
            meta = traceMetaFor(
                listOf(page),
                if (label == "增量") com.moe.starflow.telemetry.TraceRunKind.AHEAD_WINDOW
                else com.moe.starflow.telemetry.TraceRunKind.CHAPTER_SEGMENT,
            ),
        )
        val savedTraceRef = java.util.concurrent.atomic.AtomicReference<Deferred<Long>?>(null)
        val pLabel = "P${displayPageNumber(page)}"
        if (prep.ocrStartElapsedMs > 0L && prep.ocrEndElapsedMs >= prep.ocrStartElapsedMs) {
            pageTrace.recordElapsedSpan(
                com.moe.starflow.telemetry.TraceLane.LOCK,
                com.moe.starflow.telemetry.TraceSpanKind.LOCK,
                "OcrLock $pLabel",
                prep.ocrStartElapsedMs,
                prep.ocrEndElapsedMs,
                fn = "ocrPhaseLocked()",
                pageLabel = pLabel,
                stage = "OCR",
            )
            pageTrace.recordElapsedSpan(
                com.moe.starflow.telemetry.TraceLane.OCR,
                com.moe.starflow.telemetry.TraceSpanKind.OCR,
                "$pLabel OCR (${prep.bubbles.size}泡)",
                prep.ocrStartElapsedMs,
                prep.ocrEndElapsedMs,
                fn = "DetectionBridge.runOCR()",
                pageLabel = pLabel,
                stage = "OCR",
            )
        }
        fun onSrDone(srS: Long, srE: Long) {
            val span = com.moe.starflow.telemetry.TraceSpan(
                lane = com.moe.starflow.telemetry.TraceLane.SR,
                kind = com.moe.starflow.telemetry.TraceSpanKind.SR,
                label = "P${displayPageNumber(page)} 自动超分",
                startMs = (srS - pageTrace.startElapsedMs).coerceAtLeast(0L),
                endMs = (srE - pageTrace.startElapsedMs).coerceAtLeast((srS - pageTrace.startElapsedMs).coerceAtLeast(0L)),
                fn = "startAutoSrAfterJob()",
            )
            val saved = savedTraceRef.get()
            if (saved != null) com.moe.starflow.telemetry.PipelineTraceStore.appendLateSpanAsync(context, saved, span)
            else pageTrace.recordElapsedSpan(span.lane, span.kind, span.label, srS, srE, fn = span.fn)
        }
        var traceStatus = com.moe.starflow.telemetry.TraceStatus.FAILED
        // ⚠️ **进入/离开翻译阶段各留一条日志**：这段以前只有"成功"才打日志，
        // 于是"进没进来、是不是卡住了"完全看不出来（排查 2026-09-28 那个 bug 时吃了大亏）。
        LogCollector.d(
            TAG,
            "$label 翻译 page=$page 开始：气泡=${prep.bubbles.size}，引擎=${prep.det}/${prep.ocr}，" +
                "${prep.srcLang}->${prep.tgtLang}"
        )
        var result = "未完成"
        try {
            if (prep.image != null) {
                val ok = applyImageTranslation(page, prep)
                result = if (ok) "图片翻译" else "失败(图片)"
                return ok
            }
            if (isOcrOnlyMode()) {
                if (allowAutoSr) srJob = maybeStartAutoSr(page, prep)
                val shown = showOcrOnlyPageSafely(page, prep)
                result = if (shown) "OCR" else "失败(OCR 空)"
                return shown
            }
            if (prep.bubbles.isEmpty()) {
                if (allowAutoSr) srJob = maybeStartAutoSr(page, prep)
                val msg = context.getString(R.string.reader_translate_ocr_empty)
                fail(page, "OCR_EMPTY", msg)
                result = "失败(OCR 空)"
                return false
            }
            upsertState(page, ImportedPageTranslation.STATE_TRANSLATING)
            renderLru.remove(partialKey(page, baseSig(page)))

            translator = TranslatorFactory.create(context, customPrefs, TranslatorFactory.Mode.MANGA)
            val activeTranslator = translator
            if (activeTranslator == null) {
                if (allowAutoSr) srJob = maybeStartAutoSr(page, prep)
                val msg = context.getString(R.string.reader_translate_api_not_configured)
                if (prep.hasPreservedSucceeded) {
                    preservePartialOnRetryFailure(page, prep, "TRANSLATION_API_NOT_CONFIGURED", msg)
                    traceStatus = com.moe.starflow.telemetry.TraceStatus.PARTIAL
                } else {
                    fail(page, "TRANSLATION_API_NOT_CONFIGURED", msg, preserveGeometry = true)
                }
                result = "失败(翻译引擎未配置)"
                return false
            }
            val overlayConfig = cacheManager.getOverlayConfig(appPrefs)
            val lockedEraseMode = com.moe.starflow.manga.render.erase.EraserFactory.effectiveModeFromPrefs(appPrefs)
            val lockedBubbleModel = com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(appPrefs)
            val contextEnabled = appPrefs.getBoolean("game_context_enabled", false)
            // 单页增量/整章也走 translateMultiPageBatch 的单页降级通道（遇 400 审核拦截自动拆逐气泡 + 状态栏提示），
            // 与多页合批共享同一套容错与熔断口径，同时保持文本缓存命中与原始阅读顺序。
            val scopeKey = textCacheScopeKey(prep.srcLang, prep.tgtLang, activeTranslator)
            val partition = partitionWithTextCache(prep.bubbles, scopeKey, skipCache = skipTextCache)
            // ── 擦除与超分协调（OCR 已完成）──
            // • 本地重计算引擎（LlamaCpp/NLLB）：与超分串行（先 join 超分），且不并发预擦除；
            // • 网络 API：等网窗口内先异步预跑擦除规划（~0.3s），结束后再自动启动超分（保译文 0ms 上屏、CPU 零争抢）。
            if (activeTranslator.isLocalHeavyEngine()) {
                if (allowAutoSr) {
                    srJob = startAutoSrAfterJob(page, prep.bitmap, null, ::onSrDone)
                    srJob?.join()
                }
            } else {
                if (!prep.hasPreservedSucceeded && prep.eraseEpoch != null && partition.needApiBubbles.isNotEmpty()) {
                    preEraseJob = launchPreEraseAsync(page, prep.bitmap, prep.bubbles, lockedEraseMode, lockedBubbleModel, pageTrace)
                }
                if (allowAutoSr) {
                    srJob = startAutoSrAfterJob(page, prep.bitmap, preEraseJob, ::onSrDone)
                }
            }
            pageTrace.engineSummary = listOf(
                prep.ocr.name,
                activeTranslator.effectiveEngineName,
                if (lockedEraseMode != com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF) "擦除" else "",
                if (allowAutoSr) "SR" else "",
            ).filter { it.isNotBlank() }.joinToString(" · ")
            val singleCoroutineContext = currentCoroutineContext()
            val pageOutcome = if (partition.needApiBubbles.isNotEmpty()) {
                val apiSpan = pageTrace.beginSpan(
                    com.moe.starflow.telemetry.TraceLane.API,
                    com.moe.starflow.telemetry.TraceSpanKind.API,
                    "P${displayPageNumber(page)} 翻译 API (${partition.needApiBubbles.size}泡)",
                    lockState = if (contextEnabled) "按章上下文" else "无上下文",
                    fn = "TranslateUtils.translateMultiPageBatch()",
                    pageLabel = "P${displayPageNumber(page)}",
                    stage = "API",
                )
                pageTrace.incrementApiCalls(1)
                var outcomeErr: String? = null
                try {
                    val out = com.moe.starflow.utils.withTraceStage("API") {
                        TranslateUtils.translateMultiPageBatch(
                            translator = activeTranslator,
                            pages = listOf(
                                TranslateUtils.PageBubbleInput(
                                    pageIndex = page,
                                    bubbles = partition.needApiBubbles,
                                    displayPageNumber = displayPageNumber(page),
                                )
                            ),
                            sourceLang = prep.srcLang,
                            targetLang = prep.tgtLang,
                            prefs = customPrefs,
                            contextHistory = contextHistoryForChapter(chapterIndexForPage(page)),
                            forceContext = contextEnabled,
                            isCancelled = { !singleCoroutineContext.isActive },
                            circuitBreaker = TranslationCircuitBreaker(),
                            fallbackMode = MangaRequestPolicy.effectiveBatchFallbackMode(appPrefs, activeTranslator),
                            onDegradeNotice = { notice ->
                                LogCollector.w(TAG, "$label 降级提示：$notice")
                                if (uiAttached) AppNotice.show(context, notice, AppNotice.Style.BRIEF_ERROR)
                            },
                            onPhase = { msg ->
                                if (label == "重译") {
                                    if (uiAttached) {
                                        com.moe.starflow.translate.TranslationStatusOverlay.getInstance(context)
                                            .showImmediate(
                                                context.getString(R.string.reader_translate_status_page, msg, displayPageNumber(page)),
                                                autoDismiss = false,
                                            )
                                    }
                                } else {
                                    notifySlowApiIfNeeded(label, "P${displayPageNumber(page)} · $msg")
                                }
                            },
                            onTraceEvent = { ev ->
                                when (ev) {
                                    is TranslateUtils.BatchTraceEvent.CircuitBreakerTripped -> pageTrace.markBreaker(
                                        reason = ev.reason,
                                        atMs = (ev.atElapsedMs - pageTrace.startElapsedMs).coerceAtLeast(0L),
                                    )
                                    is TranslateUtils.BatchTraceEvent.PerBubbleFallback -> {
                                        pageTrace.incrementApiCalls(ev.bubbleCount)
                                        val okCnt = (ev.bubbleCount - ev.failedCount).coerceAtLeast(0)
                                        pageTrace.recordElapsedSpan(
                                            lane = com.moe.starflow.telemetry.TraceLane.API,
                                            kind = if (ev.failedCount == 0) com.moe.starflow.telemetry.TraceSpanKind.FALLBACK else com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                                            label = "P${displayPageNumber(page)} 逐气泡 $okCnt/${ev.bubbleCount}",
                                            startElapsed = ev.startElapsedMs,
                                            endElapsed = ev.endElapsedMs,
                                            fn = "translateBubblesSequential()",
                                            note = if (ev.failedCount > 0) "失败 ${ev.failedCount} 泡: ${ev.sampleError}" else "逐气泡全部恢复",
                                            pageLabel = "P${displayPageNumber(page)}",
                                            stage = "FALLBACK",
                                        )
                                    }
                                    is TranslateUtils.BatchTraceEvent.MultiPageError -> pageTrace.recordElapsedSpan(
                                        lane = com.moe.starflow.telemetry.TraceLane.API,
                                        kind = com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                                        label = "P${displayPageNumber(page)} API 失败 ${ev.kind.name}",
                                        startElapsed = ev.startElapsedMs,
                                        endElapsed = ev.endElapsedMs,
                                        fn = "translateMultiPageBatch()",
                                        note = "${ev.pagesLabel}: ${ev.message}",
                                        pageLabel = "P${displayPageNumber(page)}",
                                        stage = "API",
                                    )
                                    is TranslateUtils.BatchTraceEvent.SinglePageAttempt -> if (ev.isFallback || !ev.ok) {
                                        pageTrace.incrementApiCalls(1)
                                        pageTrace.recordElapsedSpan(
                                            lane = com.moe.starflow.telemetry.TraceLane.API,
                                            kind = if (ev.ok) com.moe.starflow.telemetry.TraceSpanKind.FALLBACK else com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                                            label = if (ev.ok) "降级单页 P${ev.displayPage} ✓" else "单页 P${ev.displayPage} 失败",
                                            startElapsed = ev.startElapsedMs,
                                            endElapsed = ev.endElapsedMs,
                                            fn = "translateBubblesBatch()",
                                            note = ev.message,
                                            pageLabel = "P${ev.displayPage}",
                                            stage = if (ev.ok) "FALLBACK" else "API",
                                        )
                                    }
                                    is TranslateUtils.BatchTraceEvent.DegradeToSinglePage -> pageTrace.recordFallback(
                                        lane = com.moe.starflow.telemetry.TraceLane.API,
                                        label = "拆单页重试",
                                        note = "${ev.pagesLabel}: ${ev.reason}",
                                        fn = "translateMultiPageBatch()",
                                        pageLabel = "P${displayPageNumber(page)}",
                                        stage = "FALLBACK",
                                    )
                                }
                            },
                        ).firstOrNull()
                    }
                    if (out?.error != null) outcomeErr = out.error.message ?: out.error.javaClass.simpleName
                    out
                } finally {
                    if (outcomeErr != null) {
                        apiSpan.end(
                            extraNote = outcomeErr,
                            overrideLabel = "P${displayPageNumber(page)} API 失败",
                            overrideKind = com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                        )
                    } else {
                        apiSpan.end()
                    }
                }
            } else null
            val apiFailedWithError = pageOutcome?.error != null
            val apiErrorMsg = pageOutcome?.error?.message ?: context.getString(R.string.reader_translate_empty)
            if (apiFailedWithError && partition.cachedSlots.isEmpty()) {
                if (prep.hasPreservedSucceeded) {
                    preservePartialOnRetryFailure(page, prep, "PROCESS_EXCEPTION", apiErrorMsg)
                    traceStatus = com.moe.starflow.telemetry.TraceStatus.PARTIAL
                } else {
                    fail(page, "PROCESS_EXCEPTION", apiErrorMsg, preserveGeometry = true)
                }
                result = "失败($apiErrorMsg)"
                return false
            }
            val freshTranslated = if (apiFailedWithError) emptyList() else pageOutcome?.translated.orEmpty()
            recordFreshTextCache(freshTranslated, scopeKey)
            val freshFailed = if (apiFailedWithError) {
                regionsToFailedBubbles(partition.needApiBubbles)
            } else {
                pageOutcome?.partialFailure?.failedBubbles.orEmpty()
            }
            val attemptMerged = partition.mergeInReadingOrder(freshTranslated + freshFailed)
            val allBubbles = prep.mergeWithPreserved(attemptMerged)
            val okBubbles = allBubbles.filter { !it.failed && it.translatedText.isNotBlank() }
            val failedBubbles = allBubbles.filter { it.failed || it.translatedText.isBlank() }
            if (okBubbles.isEmpty()) {
                val errMsg = context.getString(R.string.reader_translate_empty)
                fail(page, "TRANSLATE_EMPTY", errMsg, preserveGeometry = true)
                result = "失败(译文空)"
                return false
            }
            val sampleErr = if (apiFailedWithError) apiErrorMsg else pageOutcome?.partialFailure?.sampleError
            val isPartial = apiFailedWithError || failedBubbles.isNotEmpty() || (pageOutcome?.partialFailure?.failedCount ?: 0) > 0
            pageOutcome?.partialFailure?.let { pf ->
                val notice = TranslateUtils.formatPartialFailureNotice(context, pf.failedCount, pf.sampleError)
                LogCollector.w(TAG, "$label P${displayPageNumber(page)} (idx=$page) $notice")
                if (uiAttached) AppNotice.show(context, "P${displayPageNumber(page)} $notice", AppNotice.Style.BRIEF_ERROR)
            }
            currentCoroutineContext().ensureActive()
            val sourceText = PageTranslationCodec.sourceText(allBubbles)
            val translatedText = PageTranslationCodec.translatedText(allBubbles)
            val bubbleRects = PageTranslationCodec.bubbleRects(allBubbles)
            val precomputedPlan = if (prep.hasPreservedSucceeded) null else preEraseJob?.await()
            val committedSnapshot = prep.eraseEpoch?.let { epoch ->
                eraseSession.commitTranslation(
                    context = context,
                    page = page,
                    payload = bubbleRects,
                    bubbles = allBubbles,
                    source = prep.bitmap,
                    eraseMode = lockedEraseMode,
                    bubbleModel = lockedBubbleModel,
                    epoch = epoch,
                    precomputed = precomputedPlan,
                    check = currentCoroutineContext().let { ctx -> { ctx.ensureActive() } }
                )
            }
            val renderPayload = RenderPayload(sourceText, translatedText, bubbleRects)
            // 只有"用户正在看的那一页"才渲染上屏（后台页只写库）；Webtoon 走下方 webtoonLru 渲染
            if (uiAttached && !isWebtoonActive() && page == currentPageProvider()) {
                renderInto(
                    page, allBubbles, TranslationCacheManager.OverlayMode.TRANSLATED,
                    prep.bitmap, overlayConfig, prep.det,
                    precomputedSnapshot = committedSnapshot,
                    precomputedBubbleRects = bubbleRects,
                    precomputedPayload = renderPayload,
                )
            }
            renderLru.remove(partialKey(page, baseSig(page)))
            val row = ImportedPageTranslation(
                mangaId = manga.id, pageIndex = page,
                state = if (isPartial) ImportedPageTranslation.STATE_PARTIAL else ImportedPageTranslation.STATE_SUCCESS,
                sourceText = sourceText,
                translatedText = translatedText,
                bubbleRects = bubbleRects,
                failCode = if (isPartial) "PARTIAL_FAILURE" else null,
                failMessage = if (isPartial) {
                    buildPartialFailMessage(okBubbles.size, allBubbles.size, sampleErr)
                } else null,
                updatedAtMs = System.currentTimeMillis(),
                mangaKey = mangaKey,
                translatorName = TranslateUtils.buildTranslatorDisplayName(activeTranslator, prep.det, prep.ocr, appPrefs),
                sourceLang = prep.srcLang,
                targetLang = prep.tgtLang,
                ocrModel = prep.ocr.name,
            )
            rows.update { it + (page to row) }
            dao.upsert(row)
            version.value += 1
            if (isWebtoonActive()) {
                renderWebtoonInto(
                    pageIndex = page,
                    bubbles = allBubbles,
                    mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                    fullSource = prep.bitmap,
                    cfg = overlayConfig,
                    det = prep.det,
                    payload = renderPayload,
                    precomputedSnapshot = committedSnapshot,
                    precomputedBubbleRects = bubbleRects,
                )
            }
            onPageVisual(page)
            pageTrace.markTtfp()
            traceStatus = if (isPartial) {
                com.moe.starflow.telemetry.TraceStatus.PARTIAL
            } else {
                com.moe.starflow.telemetry.TraceStatus.SUCCESS
            }
            LogCollector.d(TAG, "批量翻译完成 page=$page ok=${okBubbles.size}/${allBubbles.size} partial=$isPartial")
            result = if (isPartial) "部分完成(${okBubbles.size}/${allBubbles.size})" else "成功(译文 ${okBubbles.size} 条)"
            return !isPartial
        } catch (e: TranslationCancelledException) {
            traceStatus = com.moe.starflow.telemetry.TraceStatus.CANCELLED
            // ⚠️ 这个分支以前**完全静默**（只有它会让整章翻译悄无声息地作废：进度在涨、
            // 没有译文、没有成功卡片、日志空白）。现在必须留下痕迹。
            LogCollector.w(TAG, "$label 翻译 page=$page 被判为「已取消」→ 恢复原状态")
            withContext(NonCancellable) { runCatching { upsertState(page, restoredStateOnCancel(page)) } }
            result = "取消"
            return false
        } catch (e: kotlinx.coroutines.CancellationException) {
            traceStatus = com.moe.starflow.telemetry.TraceStatus.CANCELLED
            // 任务被整体取消：按原有载荷恢复状态（在 NonCancellable 里写库，否则写不进去）
            LogCollector.d(TAG, "$label 翻译 page=$page 协程被取消（强制退出，不入库）")
            withContext(NonCancellable) { runCatching { upsertState(page, restoredStateOnCancel(page)) } }
            result = "任务取消"
            throw e
        } catch (e: Exception) {
            traceStatus = if (prep.hasPreservedSucceeded) {
                com.moe.starflow.telemetry.TraceStatus.PARTIAL
            } else {
                com.moe.starflow.telemetry.TraceStatus.FAILED
            }
            pageTrace.recordError(
                lane = com.moe.starflow.telemetry.TraceLane.API,
                label = "P${displayPageNumber(page)} 翻译失败",
                note = e.message ?: e.javaClass.simpleName,
                fn = "translatePhase()",
                pageLabel = "P${displayPageNumber(page)}",
                stage = "API",
            )
            LogCollector.e(TAG, "批量翻译失败 page=$page", e)
            val errMsg = e.message ?: "Unknown error"
            if (prep.hasPreservedSucceeded) {
                preservePartialOnRetryFailure(page, prep, "PROCESS_EXCEPTION", errMsg)
            } else {
                fail(page, "PROCESS_EXCEPTION", errMsg, preserveGeometry = true)
            }
            result = "异常($errMsg)"
            return false
        } finally {
            runCatching { translator?.release() }
            if (result == "图片翻译") traceStatus = com.moe.starflow.telemetry.TraceStatus.SUCCESS
            else if (result == "OCR") traceStatus = com.moe.starflow.telemetry.TraceStatus.OCR_ONLY
            // ⚠️ 先等预擦除退出再生成 trace 快照与回收 bitmap，避免漏掉在途 ERASE span 或 native use-after-recycle。
            if (!currentCoroutineContext().isActive) srJob?.cancel()
            withContext(NonCancellable) {
                runCatching { preEraseJob?.cancelAndJoin() }
            }
            if (ownsTrace) {
                savedTraceRef.set(
                    com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                        context,
                        pageTrace.buildSnapshot(traceStatus),
                        listOf(
                            com.moe.starflow.telemetry.PipelineTraceKeys.mangaChapter(mangaKey, chapterIndexForPage(page)),
                            com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(mangaKey, page),
                        ),
                    )
                )
            }
            withContext(NonCancellable) {
                runCatching { srJob?.join() }
            }
            if (!prep.bitmap.isRecycled) prep.bitmap.recycle()
            LogCollector.d(
                TAG,
                "$label 翻译 page=$page 结束：$result，耗时 ${System.currentTimeMillis() - startedAt}ms"
            )
        }
    }

    /**
     * 「翻译时自动超分」的启动点 —— **在这里是因为 OCR 已经完成了**。
     *
     * ## 时机（用户口径 2026-10，别改）
     * ```
     * 点翻译 → ① 原图 OCR（持 OcrLock）→ ② 本函数被 translatePhase 调用
     *                                        ├─ 超分（本函数）
     *                                        └─ 翻译请求
     * ```
     * - **不与 OCR 同时启动**：`translatePhase` 收到 `prep` 就说明 OCR 已经结束
     * - **可与网络 API 请求并行**：返回的 Job 不 join，让它在后台与请求重叠
     * - **本地引擎必须串行**：本地翻译（LlamaCpp / NLLB）也是 CPU 重活，
     *   同时跑只会互相抢核 —— 这种情况下由调用方 `join`（见 [isLocalHeavyEngine]）
     *
     * ## 输入永远是**原图**
     * `prep.bitmap` 是 `ocrPhase` 里从 `loadFull` 拿到的**原图**（v2 起 `loadFull` 零增强）。
     * ⚠️ **绝不能传渲染后的译图** —— 那会把画好的字当像素放大，坐标就真的无解了。
     *
     * @return 超分任务（未开启/未选中模型 → null）
     */
    private fun maybeStartAutoSr(page: Int, prep: PreparedPage): Job? =
        superResolution.maybeStartAutoSr(page, prep.bitmap)

    /**
     * 云端 API 飞行期间异步预跑擦除规划（仅非本地重计算引擎启用），
     * 把 300–600ms 的 BubblePop + 掩膜/填色藏进网络等待期。
     */
    private fun launchPreEraseAsync(
        page: Int,
        bitmap: Bitmap,
        ocrBubbles: List<BubbleRegion>,
        eraseMode: Int,
        bubbleModel: Boolean,
        traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ): Deferred<com.moe.starflow.manga.render.erase.PrecomputedErasePlan?>? {
        if (eraseMode == com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF) return null
        if (bitmap.isRecycled || ocrBubbles.isEmpty() || ocrBubbles.none { it.originalGeometry != null }) return null
        val traceCtx = traceRecorder?.let {
            com.moe.starflow.utils.TraceLogContext(it.logScope(com.moe.starflow.utils.LogDomain.MANGA, "ERASE"))
        } ?: kotlin.coroutines.EmptyCoroutineContext
        return scope.async(Dispatchers.Default + traceCtx) {
            val ctx = currentCoroutineContext()
            val span = traceRecorder?.beginSpan(
                com.moe.starflow.telemetry.TraceLane.ERASE,
                com.moe.starflow.telemetry.TraceSpanKind.ERASE,
                "P${displayPageNumber(page)} 等网异步预擦除",
                lockState = "藏进云端 RTT",
                fn = "EraseSnapshotPlanner.precomputeFromOcr()",
            )
            try {
                runCatching {
                    com.moe.starflow.manga.render.erase.EraseSnapshotPlanner.precomputeFromOcr(
                        context = context,
                        sourceBitmap = bitmap,
                        ocrBubbles = ocrBubbles,
                        eraseMode = eraseMode,
                        bubbleModel = bubbleModel,
                        pageKey = "reader-pre:$mangaKey:page=$page",
                        check = { ctx.ensureActive() },
                    )
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    LogCollector.w(TAG, "异步预计算擦除失败 page=$page: ${err.javaClass.simpleName}")
                }.getOrNull()
            } finally {
                span?.end()
            }
        }
    }

    /**
     * 等前置擦除预计算（~0.2–0.4s）完成后再启动自动超分（复用已解码的 [bitmap]，免二次磁盘解码），
     * 取消时联动取消内层超分并等待退出后再返回，保障调用方回收 [bitmap] 的内存安全。
     */
    private fun startAutoSrAfterJob(
        page: Int,
        bitmap: Bitmap,
        prerequisite: Job?,
        onSrDone: ((startElapsed: Long, endElapsed: Long) -> Unit)? = null,
    ): Job? {
        if (prerequisite == null) {
            val srStart = android.os.SystemClock.elapsedRealtime()
            val inner = superResolution.maybeStartAutoSr(page, bitmap) ?: return null
            if (onSrDone != null) {
                inner.invokeOnCompletion { err ->
                    if (err == null) onSrDone(srStart, android.os.SystemClock.elapsedRealtime())
                }
            }
            return inner
        }
        if (!uiAttached ||
            !com.moe.starflow.sr.SrSettings.isAutoEnabledForReader(appPrefs) ||
            !com.moe.starflow.sr.SrSettings.isEnabledForReader(appPrefs) ||
            bitmap.isRecycled
        ) return null
        return scope.launch(Dispatchers.IO) {
            runCatching { prerequisite.join() }
            if (!isActive || prerequisite.isCancelled || bitmap.isRecycled) return@launch
            val srStart = android.os.SystemClock.elapsedRealtime()
            val inner = superResolution.maybeStartAutoSr(page, bitmap) ?: return@launch
            try {
                inner.join()
                onSrDone?.invoke(srStart, android.os.SystemClock.elapsedRealtime())
            } catch (e: CancellationException) {
                inner.cancel()
                withContext(NonCancellable) { runCatching { inner.join() } }
                throw e
            }
        }
    }

    // ========== 删除翻译数据（面板「详情 → 删除」/「清除本章译文」） ==========

    /**
     * 删除**一页的翻译数据**（整行：原文/译文/气泡坐标/状态）。
     *
     * ⚠️ 三个缓存都要一起作废，否则删完页面上还挂着旧译图：分页 `renderLru`（三态各一份）、
     * 半成品 `PARTIAL`、Webtoon `webtoonLru`，以及内存里的三态记录。
     */
    suspend fun deletePage(pageIndex: Int): Boolean = withContext(Dispatchers.IO) {
        try {
            dao.deletePage(manga.id, mangaKey, pageIndex)
        } catch (e: Exception) {
            LogCollector.e(TAG, "删除单页译文失败 page=$pageIndex", e)
            return@withContext false
        }
        pageRetryPolicies.remove(pageIndex)
        rows.update { it - pageIndex }
        eraseSession.invalidate(pageIndex)
        evictPageCaches(pageIndex)
        version.value += 1
        withContext(Dispatchers.Main) { onPageVisual(pageIndex) }
        true
    }

    /**
     * 清除一段页号的翻译数据（**清除本章译文**；`from`/`to` 都是全书页号，含两端）。
     * 返回真正删掉的行数。
     */
    suspend fun clearPageRange(from: Int, to: Int): Int = withContext(Dispatchers.IO) {
        if (to < from) return@withContext 0
        val affected = rows.value.filterKeys { it in from..to }
        try {
            dao.deletePageRange(manga.id, mangaKey, from, to)
        } catch (e: Exception) {
            LogCollector.e(TAG, "清除译文失败 range=$from..$to", e)
            return@withContext 0
        }
        for (p in from..to) pageRetryPolicies.remove(p)
        readerTextCache.clear()
        rows.update { it.filterKeys { page -> page !in from..to } }
        affected.keys.forEach { eraseSession.invalidate(it);evictPageCaches(it) }
        version.value += 1
        withContext(Dispatchers.Main) { onVisual() }
        affected.size
    }

    private fun evictPageCaches(pageIndex: Int) {
        evictPageRenders(pageIndex)
        webtoonLru.snapshot().keys.filter { it.page==pageIndex }.forEach { webtoonLru.remove(it) }
        clearWebtoonPartial(pageIndex)
        currentVisualByPage.remove(pageIndex)
        superResolution.evictPageCache(pageIndex)
    }

    /** 该段页号里当前模式已完成的页数（OCR-only 按有有效 OCR 载荷计数）。 */
    fun successCount(from: Int, to: Int): Int = rows.value.count { (page, row) ->
        page in from..to && if (isOcrOnlyMode()) hasOcrPayload(row)
        else row.state == ImportedPageTranslation.STATE_SUCCESS
    }

    /** Pages complete for the current execution mode: translated in translation mode, recognized in OCR-only mode. */
    fun completedPages(): Set<Int> = if (isOcrOnlyMode()) recognizedPages() else translatedPages()

    /** Pages with persisted OCR source text and bubble geometry. */
    fun recognizedPages(): Set<Int> = rows.value.filterValues(::hasOcrPayload).keys

    private fun hasOcrPayload(row: ImportedPageTranslation): Boolean =
        !row.bubbleRects.isNullOrBlank() &&
            TranslationCacheUtils.readBubbleTexts(row.sourceText, row.translatedText, row.bubbleRects)
                .first.any { it.isNotBlank() }

    /** 该段页号里**未成功**（未翻译 + 失败 + 翻译中）的页数。 */
    fun pendingCount(from: Int, to: Int): Int =
        rows.value.count { it.key in from..to && it.value.state != ImportedPageTranslation.STATE_SUCCESS }

    /** 该段页号里有失败（含部分完成）记录的页数。 */
    fun failedCount(from: Int, to: Int): Int =
        rows.value.count { it.key in from..to && ImportedPageTranslation.isFailedOrPartial(it.value.state) }

    // ========== 翻译按钮 ==========

    /**
     * 翻译按钮点击（三模式统一）：
     * - 页面模式 / 前台任务运行时：**单击**只提示，**双击**取消并回退手动模式
     * - 手动空闲时：**单击**开始翻当前页，**双击**切到自动模式
     *
     * [isDouble] 由 Activity 按双击时间窗判定后传入；手动空闲时 Activity 会延迟单击 300ms，
     * 避免双击快捷开启自动时先误启动一页手动翻译。
     */
    fun onTranslateButtonClick(isDouble: Boolean): TranslateClick {
        // ⚠️ 判据收敛到 [busySource]（用户口径 2026-10-01）：以前这里只认"页面模式 + 翻译本章"，
        //    漏了**超分本章** —— 那种情况下这一击会直接开翻，然后卡在 `OcrLock` 上等超分那一页
        //    跑完（可几分钟），用户看到的是"点了没反应"。现在超分本章同样进 busy 分支：
        //    单击提示、双击取消它。
        val source = busySource()
        if (source != BusySource.NONE) {
            if (!isDouble) return TranslateClick.Hint(busyHint(source))
            // 双击：关掉挡路的那个进程。**只关它一个**，不顺手全清。
            if (source == BusySource.PAGE_MODE) {
                // 页面模式维持老语义（强制取消 + 回退手动）→ 宿主还要做收尾动画/清屏，单独一个返回值
                cancelBusy(source)
                return TranslateClick.CancelledToManual
            }
            return TranslateClick.CancelledBatch(cancelBusy(source))
        }

        // 引擎被占用（截屏翻译在翻 / 上一次取消的任务仍卡在 native OCR 中，PP-OCR 要 1~3s 才退出）：
        // 单击直接反馈；双击也不能把「引擎忙」误判成「手动空闲」，更不能启动自动队列。
        if (OcrLock.isRunning) {
            // ⚠️ "点了没反应"排查关键：这条说明锁被别的翻译占着（截屏翻译在跑 / 上一次取消的任务
            // 还卡在 native OCR 里）。频繁出现 = 有地方没释放锁，别当成用户没点。
            LogCollector.w(TAG, "翻译按钮：OcrLock 被占用 → 提示忙（page=${currentPageProvider()}，${OcrLock.describeOwner()}）")
            // ⚠️ **超分也抢这把锁**（v2 起自动超分在翻译结束、锁释放后立刻启动）——
            //    那种情况下面文案必须说清是谁在占，否则用户看到"翻译引擎被占用"会以为坏了。
            //    （R6.5 把手动路径的锁范围缩到 OCR 之后，这条提示自然就消失了。）
            return if (OcrLock.isStopping) {
                TranslateClick.Hint(context.getString(R.string.reader_ocr_stopping))
            } else if (SrProcessor.isBusy()) {
                TranslateClick.Hint(context.getString(R.string.reader_translate_busy_sr))
            } else {
                TranslateClick.Busy
            }
        }
        // 手动模式空闲时，Activity 已用 300ms 窗口确认这是真正的双击。
        // 开启自动模式会取消任何残留的手动态并启动同一条页面队列。
        if (isDouble) {
            setMode(MODE_AUTO)
            return TranslateClick.StartedAuto
        }

        val page = currentPageProvider()
        queuePage.value = page
        val job = scope.launch(Dispatchers.IO) {
            runTranslate(page, fromQueue = false)
        }
        manualJob = job
        job.invokeOnCompletion {
            if (manualJob === job) {
                manualJob = null
                if (queuePage.value == page) queuePage.value = -1
            }
        }
        return TranslateClick.StartedManual
    }

    /**
     * 按明确的重试策略手动翻译指定页（供单页重试对话框与面板单页重试入口调用）：
     * - [forceReOcr] = false, [onlyFailedBubbles] = true：跳过 OCR，仅重试 STATE_PARTIAL 中的失败气泡（或 STATE_FAILED 中的全部 OCR 气泡）；
     * - [forceReOcr] = true：忽略已有 OCR / 部分译文，重新执行整页 OCR 并整页重翻。
     */
    fun translatePageWithPolicy(
        page: Int,
        forceReOcr: Boolean,
        onlyFailedBubbles: Boolean = true,
    ): TranslateClick {
        val source = busySource()
        if (source != BusySource.NONE) return TranslateClick.Hint(busyHint(source))
        val needsOcrLock = forceReOcr || !hasOcr(page)
        if (needsOcrLock && OcrLock.isRunning) {
            LogCollector.w(TAG, "重试翻译：OcrLock 被占用 → 提示忙（page=$page，${OcrLock.describeOwner()}）")
            return if (OcrLock.isStopping) {
                TranslateClick.Hint(context.getString(R.string.reader_ocr_stopping))
            } else if (SrProcessor.isBusy()) {
                TranslateClick.Hint(context.getString(R.string.reader_translate_busy_sr))
            } else {
                TranslateClick.Busy
            }
        }
        pageRetryPolicies[page] = PageRetryPolicy(
            forceReOcr = forceReOcr,
            onlyFailedBubbles = onlyFailedBubbles,
        )
        queuePage.value = page
        val job = scope.launch(Dispatchers.IO) {
            runTranslate(page, fromQueue = false)
        }
        manualJob = job
        job.invokeOnCompletion {
            if (manualJob === job) {
                manualJob = null
                if (queuePage.value == page) queuePage.value = -1
            }
        }
        return TranslateClick.StartedManual
    }

    /**
     * 单击提示文案。判据是**有没有正在翻的页**，不是"队列在不在跑"：
     * - `queuePage >= 0`：正在翻某一页 → 报状态 + 页码
     * - `queuePage < 0`（**队列耗尽 / 防抖等待 / 稳定性检测中**）：其实没在翻 →
     *   提示"请双击退出…后重试"。若这里仍报"正在翻译中"，用户会看到一条永远不动的假进度。
     */
    private fun busyHintText(mode: Int): String {
        // 章节批量任务优先：它跑的时候模式恒为手动，落到下面会报「请双击退出增量翻译」，
        // 而用户根本没开增量 —— 提示要说清楚「正在翻哪一章、翻到第几页」
        val running = chapterRunner.jobs.value.filter { it.state == ChapterJobState.RUNNING }
        if (running.isNotEmpty()) {
            val done = running.sumOf { it.done }
            val total = running.sumOf { it.total }
            if (isOcrOnlyMode()) {
                return context.getString(R.string.reader_ocr_chapter_hint, done, total)
            }
            return context.getString(R.string.reader_translate_chapter_hint, done, total)
        }
        val p = queuePage.value
        val displayPage = if (p >= 0) displayPageNumber(p) else -1
        if (isOcrOnlyMode()) {
            return when {
                p >= 0 && mode == MODE_AUTO -> context.getString(R.string.reader_ocr_hint_auto_page, displayPage)
                p >= 0 && mode == MODE_AHEAD -> context.getString(R.string.reader_ocr_hint_ahead_page, displayPage)
                p >= 0 -> context.getString(R.string.reader_ocr_hint_page, displayPage)
                mode == MODE_AUTO -> context.getString(R.string.reader_ocr_hint_auto_idle)
                mode == MODE_AHEAD -> context.getString(R.string.reader_ocr_hint_ahead_idle)
                else -> context.getString(R.string.reader_ocr_busy)
            }
        }
        return when {
            p >= 0 && mode == MODE_AUTO ->
                context.getString(R.string.reader_translate_hint_auto_page, displayPage)
            p >= 0 ->
                context.getString(R.string.reader_translate_hint_ahead_page, displayPage)
            mode == MODE_AUTO ->
                context.getString(R.string.reader_translate_hint_auto_idle)
            else ->
                context.getString(R.string.reader_translate_hint_ahead_idle)
        }
    }

    /**
     * 取消在途翻译与队列，并把「翻译中」的记录退回「未翻译」。
     *
     * ⚠️ **不碰章节批量任务**：那是应用级后台任务（用户要求关掉阅读器也继续翻），
     * 只有显式 [cancelChapterJob] / [cancelAllChapterJobs] 才停。
     */
    private fun cancelEverything() {
        // 只取消**阅读器前台**在途任务（手动/自动/增量）。章节批量任务有各自的标志，不受影响 ——
        // 以前这里是唯一把"共用取消标志"置 true 的地方，而章节页读的是同一个标志，
        // 于是"启动章节任务前先停队列"这一步会把整章打成"已取消"（见 ReaderCancelSignals）。
        readerCancel.cancelAll()
        setPageModeBusy(false)
        superResolution.cancelPageTasks()
        queueJob?.cancel()
        queueJob = null
        manualJob?.cancel()
        manualJob = null
        queuePage.value = -1
        // 清理非章节任务持有的单页重试策略，防止被后续队列错消费
        val chapterOwned = chapterRunner.runningOwnedPages()
        pageRetryPolicies.keys.toList().forEach { p ->
            if (p !in chapterOwned) pageRetryPolicies.remove(p)
        }
        // ⚠️ 这里**不**调 OcrLock.release()：在途的 runTranslate 会在 finally 里释放。
        // 若此处提前释放，新翻译可能在旧协程仍处于 native 调用中时抢到锁 → 引擎单例并发崩溃。
        resetTranslatingRowsAsync()
    }

    /**
     * 把当前仍标着「翻译中」的行退回「未翻译」。
     *
     * ⚠️ 待重置的页号必须**在这里（同步）抓下来**，不能在协程里再读 `rows.value`：
     * 那样会读到一个更晚的快照 —— 例如本章批量翻译刚开始、第一页已置 TRANSLATING，
     * 清理协程才执行，就会把**正在翻的那一页**打回未翻译（完成时又变 SUCCESS，
     * 但中途取消就会留下一条状态错乱的行）。
     */
    private fun resetTranslatingRowsAsync() {
        // ⚠️ **排除章节任务在途的那几页**：`cancelEverything()` 在本章批量翻译开始时就会跑一次，
        // 而别的章此刻可能正翻着某一页 —— 不排除就会把人家在途的页打回「未翻译」
        // （面板闪一下、取消时还会留下状态错乱的行）。收尾事件发下来时 runner 已清空在途，
        // 所以"取消自己这一章"要清的那几页照旧会被清掉。
        val busy = chapterRunner.inFlightPages()
        val stale = rows.value
            .filterValues { it.state == ImportedPageTranslation.STATE_TRANSLATING && it.pageIndex !in busy }
            .keys.toList()
        if (stale.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            // 取消 = 不存库、不算失败：把开始翻译时预写的 TRANSLATING 退回 IDLE，
            // 否则该页会永久卡在「翻译中」而再也翻不了。
            stale.forEach { page ->
                try {
                    // 按已有载荷恢复最合适的状态：有部分译文回 STATE_PARTIAL，有完整译文回 STATE_SUCCESS，有 OCR 回 STATE_OCR，否则回 IDLE。
                    upsertState(page, restoredStateOnCancel(page))
                } catch (e: Exception) {
                    LogCollector.e(TAG, "取消后重置状态失败 page=$page", e)
                }
            }
        }
    }

    // ========== 记录读取 ==========

    /** 打开阅读器时载入全部记录，并按载荷精确恢复上次异常退出遗留的「翻译中」。 */
    suspend fun load() {
        // 先清残留：按真实载荷恢复为 STATE_PARTIAL / STATE_SUCCESS / STATE_FAILED / STATE_OCR / STATE_IDLE，
        // 避免简单 SQL 把重翻中的 STATE_PARTIAL / STATE_SUCCESS 误降级成 STATE_OCR。
        try {
            val staleRows = dao.translatingRows(manga.id, mangaKey)
            for (stale in staleRows) {
                val restored = restoredStateForRow(stale)
                dao.upsert(stale.copy(state = restored))
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "resetTranslating failed", e)
            runCatching { dao.resetTranslating(manga.id, mangaKey) }
        }
        rows.value = dao.forManga(manga.id, mangaKey).associateBy { it.pageIndex }
        superResolution.load()
        version.value += 1
    }

    fun stateOf(pageIndex: Int): Int =
        rows.value[pageIndex]?.state ?: ImportedPageTranslation.STATE_IDLE

    fun hasOcr(pageIndex: Int): Boolean {
        val row = rows.value[pageIndex] ?: return false
        return hasOcrPayload(row)
    }

    /**
     * 「成功但只有文本」的页（图片接口没有返回坐标，行里 `bubbleRects` 为空）。
     * 三态按钮据此改为打开文本弹窗。
     *
     * ⚠️ **不按当前执行模式过滤**：这些行是图片接口写下的，用户之后切回文本模式时它们仍然是
     * SUCCESS（绿条上也算已翻译）—— 如果这里跟着 `isImageMode()` 返回 null，切回文本模式后
     * 这些页就变成「显示已翻译、画面什么都没有、三态按钮也点不出译文」的死页面。
     * 判据只看行的形状：成功 + 无气泡坐标 + 有译文，文本模式下的 OCR 成功行不可能长这样
     * （OCR 成功必有 bubbles → `bubbleRects` 非空）。
     */
    fun imageTextOf(pageIndex: Int): String? {
        val row = rows.value[pageIndex] ?: return null
        if (!ImportedPageTranslation.hasTranslatedOverlay(row.state)) return null
        if (!row.bubbleRects.isNullOrBlank()) return null
        return row.translatedText?.takeIf { it.isNotBlank() }
    }

    fun failMessageOf(pageIndex: Int): String? = rows.value[pageIndex]?.failMessage

    /** 全部记录（pageIndex 升序），供面板。 */
    fun records(): List<ImportedPageTranslation> = rows.value.values.sortedBy { it.pageIndex }

    /** 已完整成功翻译的页码集合，供进度条绿色区间与完成统计。 */
    fun translatedPages(): Set<Int> =
        rows.value.filterValues { it.state == ImportedPageTranslation.STATE_SUCCESS }.keys

    /** 可导出译图的页码集合（含完整成功与部分完成页），与 [renderForExport] 口径严格一致。 */
    fun exportableTranslatedPages(): Set<Int> =
        rows.value.filterValues { ImportedPageTranslation.hasTranslatedOverlay(it.state) }.keys

    // ========== 单页翻译（手动 / 队列共用） ==========

    /**
     * 翻译一页（**手动**与**自动**模式共用；增量模式走 [runWindow] 的并发窗口）。
     *
     * 全程在 [OcrLock] 互斥下（与截屏翻译共用同一把锁）。
     *
     * [fromQueue] = true 时表示这是自动模式排队的页：**只有该页恰好是用户正在看的那页才渲染上屏** ——
     * 后台预翻的页面渲染出来没人看，纯烧 CPU 和 100MB 渲染缓存。
     */
    /** 图片模式的手动/自动单页路径：图片接口完成后落库/上屏，不进入 OCR 锁。 */
    private suspend fun runImageTranslate(page: Int, fromQueue: Boolean) {
        val shouldRender = { isPageVisibleOnScreen(page) }
        val phase: (ReaderTranslatePhase, String?) -> Unit = { p, msg ->
            if (fromQueue && (p == ReaderTranslatePhase.SUCCESS || p == ReaderTranslatePhase.FAILED)) {
                if (shouldRender()) onPhase(p, msg)
            } else {
                onPhase(p, msg)
            }
        }
        phase(ReaderTranslatePhase.TRANSLATING, context.getString(R.string.image_translating))
        val prep = imagePhase(page)
        if (prep == null) {
            phase(
                ReaderTranslatePhase.FAILED,
                failMessageOf(page) ?: context.getString(R.string.image_translate_empty),
            )
            return
        }
        val ok = translatePhase(page, prep, label = "图片", allowAutoSr = false)
        if (ok) {
            phase(ReaderTranslatePhase.SUCCESS, context.getString(R.string.image_translate_done))
        } else {
            phase(
                ReaderTranslatePhase.FAILED,
                failMessageOf(page) ?: context.getString(R.string.image_translate_empty),
            )
        }
    }

    private suspend fun runTranslate(page: Int, fromQueue: Boolean) {
        if (!sourcePageAvailable(page)) {
            pageRetryPolicies.remove(page)
            if (!fromQueue || isPageVisibleOnScreen(page))
                onPhase(ReaderTranslatePhase.FAILED, context.getString(R.string.manga_source_page_placeholder, displayPageNumber(page), ""))
            return
        }
        // 已有 OCR 的页在普通翻译模式下直接复用；仅 OCR 模式只执行 OCR 并上屏原文。
        if (isOcrOnlyMode()) {
            pageRetryPolicies.remove(page)
            if (fromQueue) reportQueuePhase(page, ReaderTranslatePhase.DETECTING, null)
            else onPhase(ReaderTranslatePhase.DETECTING, null)
            val prep = ocrPhase(page, trackForegroundPage = true)
            if (prep == null) {
                val message = failMessageOf(page) ?: context.getString(R.string.reader_translate_ocr_empty)
                if (fromQueue) reportQueuePhase(page, ReaderTranslatePhase.FAILED, message)
                else onPhase(ReaderTranslatePhase.FAILED, message)
            } else if (showOcrOnlyPageSafely(page, prep)) {
                val message = context.getString(R.string.execution_ocr_only_done)
                if (fromQueue) reportQueuePhase(page, ReaderTranslatePhase.SUCCESS, message)
                else onPhase(ReaderTranslatePhase.SUCCESS, message)
            } else {
                val message = failMessageOf(page) ?: context.getString(R.string.reader_translate_ocr_empty)
                if (fromQueue) reportQueuePhase(page, ReaderTranslatePhase.FAILED, message)
                else onPhase(ReaderTranslatePhase.FAILED, message)
            }
            return
        }
        if (isImageMode()) {
            pageRetryPolicies.remove(page)
            runImageTranslate(page, fromQueue)
            return
        }
        // 放在缓存复用分支之前：该分支同样需要状态提示，而且不需要先拿 OCR 锁。
        val shouldRender = { isPageVisibleOnScreen(page) }
        val phase: (ReaderTranslatePhase, String?) -> Unit = { p, msg ->
            if (fromQueue && (p == ReaderTranslatePhase.SUCCESS || p == ReaderTranslatePhase.PARTIAL || p == ReaderTranslatePhase.FAILED)) {
                if (shouldRender()) onPhase(p, msg)
            } else {
                onPhase(p, msg)
            }
        }
        val priorState = stateOf(page)
        val retryPolicy = pageRetryPolicies.remove(page) ?: PageRetryPolicy()
        // 用户手动重译已有译文/失败/部分完成页，或显式要求重新 OCR / 整页重译时，强制跳过内存文本缓存读取，
        // 直接请求翻译 API，并用新译文覆盖对应作用域的缓存条目。首次手动翻译未译页与后台队列仍享受同作用域缓存。
        val skipTextCache = !fromQueue && (
            retryPolicy.forceReOcr ||
                !retryPolicy.onlyFailedBubbles ||
                priorState != ImportedPageTranslation.STATE_IDLE
        )
        if (!retryPolicy.forceReOcr && (
                priorState == ImportedPageTranslation.STATE_OCR ||
                priorState == ImportedPageTranslation.STATE_FAILED ||
                priorState == ImportedPageTranslation.STATE_PARTIAL
            )) {
            val cached = cachedPreparedPage(page, retryPolicy)
            if (cached != null) {
                phase(ReaderTranslatePhase.TRANSLATING, context.getString(R.string.reader_translate_skip_ocr))
                val ok = try {
                    translatePhase(
                        page,
                        cached,
                        label = if (fromQueue) "缓存" else "重译",
                        allowAutoSr = true,
                        skipTextCache = skipTextCache,
                    )
                } finally {
                    if (!cached.bitmap.isRecycled) cached.bitmap.recycle()
                }
                if (ok) {
                    phase(ReaderTranslatePhase.SUCCESS, null)
                } else if (stateOf(page) == ImportedPageTranslation.STATE_PARTIAL) {
                    phase(ReaderTranslatePhase.PARTIAL, failMessageOf(page))
                } else if (stateOf(page) == ImportedPageTranslation.STATE_FAILED) {
                    phase(
                        ReaderTranslatePhase.FAILED,
                        failMessageOf(page) ?: context.getString(R.string.reader_translate_failed),
                    )
                }
                return
            }
        }
        if (OcrLock.isRunning) {
            LogCollector.d(TAG, "runTranslate: OcrLock 被占用，跳过 page=$page")
            return
        }
        val eraseEpoch=eraseSession.begin(page)
        val pageRequestModeForTrace = MangaRequestPolicy.pageRequestMode(appPrefs)
        val runTrace = com.moe.starflow.telemetry.PipelineTraceRecorder(
            module = com.moe.starflow.telemetry.PipelineModule.MANGA_READER,
            mode = pageRequestModeForTrace.name,
            title = "P${displayPageNumber(page)} · ${pageRequestModeForTrace.name}",
            meta = traceMetaFor(listOf(page), com.moe.starflow.telemetry.TraceRunKind.SINGLE),
        )
        withContext(com.moe.starflow.utils.TraceLogContext(runTrace.logScope(com.moe.starflow.utils.LogDomain.MANGA, "OCR"))) {
            runTranslateWithTrace(page, fromQueue, eraseEpoch, runTrace, shouldRender, phase, skipTextCache)
        }
    }

    private suspend fun runTranslateWithTrace(
        page: Int,
        fromQueue: Boolean,
        eraseEpoch: Long,
        runTrace: com.moe.starflow.telemetry.PipelineTraceRecorder,
        shouldRender: () -> Boolean,
        phase: (ReaderTranslatePhase, String?) -> Unit,
        skipTextCache: Boolean = false,
    ) {
        // 先在锁外完成与 OCR 单例无关的准备（构建翻译器 + 解码原图），缩小 OcrLock 持锁范围
        val prepSpan = runTrace.beginSpan(
            com.moe.starflow.telemetry.TraceLane.SCHEDULE,
            com.moe.starflow.telemetry.TraceSpanKind.WAIT,
            "加载原图 P${displayPageNumber(page)}",
            lockState = "无锁",
            fn = "TranslatorFactory.create() + loadFull()",
            pageLabel = "P${displayPageNumber(page)}",
            stage = "DECODE",
        )
        var preCreatedTranslator: TranslationTextAPI? = null
        val preLoadedBitmap: Bitmap? = try {
            preCreatedTranslator = TranslatorFactory.create(context, customPrefs, TranslatorFactory.Mode.MANGA)
            if (preCreatedTranslator != null) loadFull(page) else null
        } catch (t: Throwable) {
            runCatching { preCreatedTranslator?.release() }
            throw t
        } finally {
            prepSpan.end()
        }
        if (preCreatedTranslator == null) {
            val msg = context.getString(R.string.reader_translate_api_not_configured)
            runTrace.recordError(
                lane = com.moe.starflow.telemetry.TraceLane.API,
                label = "未配置翻译引擎",
                note = msg,
                fn = "TranslatorFactory.create()",
                pageLabel = "P${displayPageNumber(page)}",
                stage = "API",
            )
            com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                context,
                runTrace.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.FAILED),
                listOf(
                    com.moe.starflow.telemetry.PipelineTraceKeys.mangaChapter(mangaKey, chapterIndexForPage(page)),
                    com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(mangaKey, page),
                ),
            )
            fail(page, "TRANSLATION_API_NOT_CONFIGURED", msg)
            phase(ReaderTranslatePhase.FAILED, msg)
            return
        }
        if (preLoadedBitmap == null) {
            runCatching { preCreatedTranslator.release() }
            val msg = loadError(page) ?: context.getString(R.string.reader_translate_load_failed)
            runTrace.recordError(
                lane = com.moe.starflow.telemetry.TraceLane.SCHEDULE,
                label = "原图解码失败",
                note = msg,
                fn = "loadFull()",
                pageLabel = "P${displayPageNumber(page)}",
                stage = "DECODE",
            )
            com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                context,
                runTrace.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.FAILED),
                listOf(
                    com.moe.starflow.telemetry.PipelineTraceKeys.mangaChapter(mangaKey, chapterIndexForPage(page)),
                    com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(mangaKey, page),
                ),
            )
            fail(page, "PROCESS_EXCEPTION", msg)
            phase(ReaderTranslatePhase.FAILED, msg)
            return
        }

        val ocrToken = OcrLock.acquire(currentCoroutineContext()[Job], "reader OCR page=$page")
        if (ocrToken == 0L) {
            runCatching { preCreatedTranslator.release() }
            if (!preLoadedBitmap.isRecycled) preLoadedBitmap.recycle()
            LogCollector.d(TAG, "runTranslate: OcrLock 被占用，跳过 page=$page")
            return
        }
        // ⚠️ 分支的取消语义是**每页一个新 flag**（`readerCancel.newFlag()`，配对注销），
        //    没有可重置的队列取消标志字段 —— master 侧那行复位随旧字段一起作废。
        val cancel = readerCancel.newFlag()
        // ⚠️ 三个原子标志与资源引用必须声明在 try 之外：
        //   · `lockHeld`：`onOcrDone` / `onAllOcrFinished` 会把锁提前放掉，`finally` 里不能再放第二次；
        //   · `preEraseStarted` / `srStarted`：防止回调与 `finally` 兜底重复启动；
        //   · `sourceBitmap` / `preEraseJob` / `srJob`：复用已解码源图给预擦除和超分，并在退出后安全回收。
        val lockHeld = java.util.concurrent.atomic.AtomicBoolean(true)
        val preEraseStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        val srStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        var activeTranslatorRef: TranslationTextAPI? = preCreatedTranslator
        var sourceBitmap: Bitmap? = preLoadedBitmap
        val preEraseJobRef = java.util.concurrent.atomic.AtomicReference<Deferred<com.moe.starflow.manga.render.erase.PrecomputedErasePlan?>?>(null)
        val srJobRef = java.util.concurrent.atomic.AtomicReference<Job?>(null)
        val runLockSpan = runTrace.beginSpan(
            com.moe.starflow.telemetry.TraceLane.LOCK,
            com.moe.starflow.telemetry.TraceSpanKind.LOCK,
            "OcrLock P${displayPageNumber(page)}",
            lockState = "仅模型就绪 + OCR",
            fn = "OcrLock.acquire() -> release()",
        )
        val savedRunTraceRef = java.util.concurrent.atomic.AtomicReference<Deferred<Long>?>(null)
        var runTraceStatus = com.moe.starflow.telemetry.TraceStatus.FAILED
        fun onRunSrDone(srS: Long, srE: Long) {
            val span = com.moe.starflow.telemetry.TraceSpan(
                lane = com.moe.starflow.telemetry.TraceLane.SR,
                kind = com.moe.starflow.telemetry.TraceSpanKind.SR,
                label = "P${displayPageNumber(page)} 自动超分 SR",
                startMs = (srS - runTrace.startElapsedMs).coerceAtLeast(0L),
                endMs = (srE - runTrace.startElapsedMs).coerceAtLeast((srS - runTrace.startElapsedMs).coerceAtLeast(0L)),
                fn = "startAutoSrAfterJob()",
            )
            val saved = savedRunTraceRef.get()
            if (saved != null) com.moe.starflow.telemetry.PipelineTraceStore.appendLateSpanAsync(context, saved, span)
            else runTrace.recordElapsedSpan(span.lane, span.kind, span.label, srS, srE, fn = span.fn)
        }
        // 分批路径仍在交错识别；其余路径在 onOcrDone 释放，文本推理不持 OCR 锁。
        val heartbeatJob = OcrLock.startHeartbeat(ocrToken, OCR_LOCK_POLL_MS * 100)

        // 引擎组与语言先解析出来：逐气泡日志的「来源/引擎」字段要它们，失败记录也要它们兜底
        val initSpan = runTrace.beginSpan(
            com.moe.starflow.telemetry.TraceLane.OCR,
            com.moe.starflow.telemetry.TraceSpanKind.OCR,
            "OCR 模型就绪",
            lockState = "OcrLock",
            fn = "TranslationEngineInit.ensureReady()",
        )
        val (det, ocr) = try {
            TranslationEngineInit.ensureReady(context)
        } catch (e: kotlinx.coroutines.CancellationException) {
            initSpan.end()
            runLockSpan.end()
            heartbeatJob.cancel()
            OcrLock.release(ocrToken)
            readerCancel.retire(cancel)
            runCatching { preCreatedTranslator.release() }
            if (!preLoadedBitmap.isRecycled) preLoadedBitmap.recycle()
            throw e
        } catch (e: Exception) {
            initSpan.end()
            runLockSpan.end()
            LogCollector.e(TAG, "engine init failed page=$page", e)
            val msg = context.getString(R.string.reader_translate_model_missing, e.message.orEmpty())
            runTrace.recordError(
                lane = com.moe.starflow.telemetry.TraceLane.OCR,
                label = "OCR 模型缺失",
                note = msg,
                fn = "TranslationEngineInit.ensureReady()",
                pageLabel = "P${displayPageNumber(page)}",
                stage = "OCR",
            )
            com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                context,
                runTrace.buildSnapshot(com.moe.starflow.telemetry.TraceStatus.FAILED),
                listOf(
                    com.moe.starflow.telemetry.PipelineTraceKeys.mangaChapter(mangaKey, chapterIndexForPage(page)),
                    com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(mangaKey, page),
                ),
            )
            withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { fail(page, "OCR_MODEL_MISSING", msg) }
            }
            phase(ReaderTranslatePhase.FAILED, msg)
            // ⚠️ 这条提前 return **在下面那个 try/finally 之外**：必须显式停掉独立心跳 ticker。
            heartbeatJob.cancel()
            OcrLock.release(ocrToken)
            // ⚠️ 注销取消标志 —— 这条 return 在下面那个 try/finally **之外**，漏掉的话每失败
            //     一轮就在 `readerCancel.live` 里留一个永不回收的 AtomicBoolean（队列每
            //     debounceMs 重试一次 → 集合一直涨，`cancelAll()` 也跟着越来越慢）。
            readerCancel.retire(cancel)
            runCatching { preCreatedTranslator.release() }
            if (!preLoadedBitmap.isRecycled) preLoadedBitmap.recycle()
            if(currentCoroutineContext().isActive)startAutoSr(page)
            return
        }
        initSpan.end()
        // ⚠️ 这两个只作为**兜底**（渲染历史行时 `visualBitmap` 拿不到本次引擎，见 [lastDet] 注释）；
        // 真正的渲染路径一律把 det/ocr **当参数**往下传，不再读实例字段。
        lastDet = det
        lastOcr = ocr

        try {
            upsertState(page, ImportedPageTranslation.STATE_TRANSLATING)
            // 清掉上一轮可能残留的半成品：否则重翻时 cachedDisplayBitmap 会先把旧半成品显示出来
            renderLru.remove(partialKey(page, baseSig(page)))

            phase(ReaderTranslatePhase.DETECTING, null)

            val translator: TranslationTextAPI = preCreatedTranslator
            val bitmap: Bitmap = preLoadedBitmap

            val srcLang = customPrefs.getString("Source_Language", "ja")
            val tgtLang = customPrefs.getString("Target_Language", "zh")
            val overlayConfig = cacheManager.getOverlayConfig(appPrefs)
            val lockedEraseMode = com.moe.starflow.manga.render.erase.EraserFactory.effectiveModeFromPrefs(appPrefs)
            val lockedBubbleModel = com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(appPrefs)

            // 前台手动/自动：SPLIT_TWO（拆两批并行）与 PER_BUBBLE（边 OCR 边并发发请求）均走 OCR↔API 流水线，
            // WHOLE_PAGE 走完整单次 OCR + 整页合并请求；Webtoon 仅对当前可见页开启流水线
            val pageRequestMode = MangaRequestPolicy.pageRequestMode(appPrefs)
            val batchingOn = translateMode.value != MODE_AHEAD &&
                (pageRequestMode == MangaPageRequestMode.SPLIT_TWO || pageRequestMode == MangaPageRequestMode.PER_BUBBLE) &&
                (!isWebtoonActive() || isPageVisibleOnScreen(page))
            runTrace.engineSummary = listOf(
                ocr.name,
                translator.effectiveEngineName,
                if (lockedEraseMode != com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF) "擦除" else "",
            ).filter { it.isNotBlank() }.joinToString(" · ")
            LogCollector.d(
                TAG,
                "translate page=$page 开始: 引擎=$det/$ocr, ${srcLang}->${tgtLang}, " +
                    "单页策略=$pageRequestMode, 分批=$batchingOn, 位图=${bitmap.width}x${bitmap.height}, mode=${translateMode.value}"
            )

            val outcome: TranslateOutcome =
                translateWithPipelineOn(
                    enabled = batchingOn,
                    bitmap = bitmap, det = det, ocr = ocr,
                    srcLang = srcLang, tgtLang = tgtLang,
                    translator = translator,
                    phase = phase,
                    page = page,
                    cancelled = { cancel.get() },
                    onOcrDone = ocrDone@{ t, ocrBubbles ->
                        // ① 放锁：往下只剩翻译请求，不碰 OCR 引擎单例
                        if (lockHeld.compareAndSet(true, false)) {
                            heartbeatJob.cancel()
                            OcrLock.release(ocrToken)
                            runLockSpan.end()
                        }
                        if (cancel.get()) return@ocrDone
                        // ② 云端引擎先异步预跑擦除（~0.3s）再自动起超分（复用已解码 bitmap，保译文 0ms 上屏）；
                        //    本地重计算引擎仍先 join 超分退化串行且不并发预擦除。
                        if (!t.isLocalHeavyEngine()) {
                            if (preEraseStarted.compareAndSet(false, true)) {
                                preEraseJobRef.set(launchPreEraseAsync(page, bitmap, ocrBubbles, lockedEraseMode, lockedBubbleModel, runTrace))
                            }
                            if (srStarted.compareAndSet(false, true)) {
                                val job = startAutoSrAfterJob(page, bitmap, preEraseJobRef.get(), ::onRunSrDone)
                                srJobRef.set(job)
                                if (job == null) srStarted.set(false)
                            }
                        } else if (srStarted.compareAndSet(false, true)) {
                            val job = startAutoSrAfterJob(page, bitmap, null, ::onRunSrDone)
                            srJobRef.set(job)
                            if (job == null) {
                                srStarted.set(false)
                            } else {
                                job.join()
                            }
                        }
                    },
                    onPipelineOcrFinished = {
                        // SPLIT_TWO 第 2 批 OCR / PER_BUBBLE 最后一组 OCR 一结束立即放锁
                        if (lockHeld.compareAndSet(true, false)) {
                            heartbeatJob.cancel()
                            OcrLock.release(ocrToken)
                            runLockSpan.end()
                        }
                    },
                    onPipelineOcrBubblesReady = { ocrBubbles ->
                        // SPLIT_TWO / PER_BUBBLE 所有 OCR 气泡齐备后：云端引擎立刻异步预跑擦除，完成后自动起超分（复用 bitmap）
                        if (!translator.isLocalHeavyEngine() && !cancel.get()) {
                            if (preEraseStarted.compareAndSet(false, true)) {
                                preEraseJobRef.set(launchPreEraseAsync(page, bitmap, ocrBubbles, lockedEraseMode, lockedBubbleModel, runTrace))
                            }
                            if (srStarted.compareAndSet(false, true)) {
                                val job = startAutoSrAfterJob(page, bitmap, preEraseJobRef.get(), ::onRunSrDone)
                                srJobRef.set(job)
                                if (job == null) srStarted.set(false)
                            }
                        }
                    },
                    traceRecorder = runTrace,
                    eraseEpoch = eraseEpoch,
                    skipTextCache = skipTextCache,
                ) ?: return   // 已写失败记录
            val allBubbles = outcome.bubbles
            val okBubbles = allBubbles.filter { !it.failed && it.translatedText.isNotBlank() }
            val failedBubbles = allBubbles.filter { it.failed || it.translatedText.isBlank() }

            if (okBubbles.isEmpty()) {
                val msg = context.getString(R.string.reader_translate_empty)
                if (failedBubbles.isNotEmpty()) {
                    failPreservingOcr(page, "TRANSLATE_EMPTY", msg, failedBubbles, srcLang, tgtLang, bitmap, eraseEpoch)
                } else {
                    fail(page, "TRANSLATE_EMPTY", msg)
                }
                phase(ReaderTranslatePhase.FAILED, msg)
                return
            }

            val isPartial = failedBubbles.isNotEmpty() || outcome.cache.failedCount > 0
            val partialFailMsg = if (isPartial) {
                buildPartialFailMessage(okBubbles.size, allBubbles.size, outcome.cache.sampleError)
            } else null

            currentCoroutineContext().ensureActive()
            val sourceText = PageTranslationCodec.sourceText(allBubbles)
            val translatedText = PageTranslationCodec.translatedText(allBubbles)
            val bubbleRects = PageTranslationCodec.bubbleRects(allBubbles)
            val precomputedPlan = preEraseJobRef.get()?.await()
            val commitSpan = runTrace.beginSpan(
                com.moe.starflow.telemetry.TraceLane.ERASE,
                com.moe.starflow.telemetry.TraceSpanKind.ERASE,
                if (precomputedPlan != null) "绑定预擦除 + 落盘" else "终稿擦除落盘",
                fn = "eraseSession.commitTranslation()",
            )
            val committedSnapshot = try {
                if (!cancel.get()) {
                    eraseSession.commitTranslation(
                        context = context,
                        page = page,
                        payload = bubbleRects,
                        bubbles = allBubbles,
                        source = bitmap,
                        eraseMode = lockedEraseMode,
                        bubbleModel = lockedBubbleModel,
                        epoch = eraseEpoch,
                        precomputed = precomputedPlan,
                        check = currentCoroutineContext().let { ctx -> { ctx.ensureActive() } }
                    )
                } else null
            } finally {
                commitSpan.end()
            }
            val renderSpan = runTrace.beginSpan(
                com.moe.starflow.telemetry.TraceLane.RENDER,
                com.moe.starflow.telemetry.TraceSpanKind.RENDER,
                "快照透传上屏 + Room 落库",
                fn = "renderInto() + dao.upsert()",
            )
            try {
                val renderPayload = RenderPayload(sourceText, translatedText, bubbleRects)
                // 渲染：分页模式仅"正在看的那页"预热 renderLru；Webtoon 落库后走 webtoonLru
                if (!isWebtoonActive() && shouldRender()) {
                    renderInto(
                        page, allBubbles, TranslationCacheManager.OverlayMode.TRANSLATED, bitmap, overlayConfig, det,
                        precomputedSnapshot = committedSnapshot,
                        precomputedBubbleRects = bubbleRects,
                        precomputedPayload = renderPayload,
                    )
                }
                // 逐气泡明细（rect / 原文 / 译文 / 来源）：阅读器排查时唯一能看清"这页到底翻了什么"的地方
                logBubbles(page, allBubbles, det, ocr)
                // 半成品不论是否上屏都要清：先取消在途 partialJob，防旧半成品在清完后回写覆盖
                partialJob?.cancel()
                renderLru.remove(partialKey(page, baseSig(page)))
                clearWebtoonPartial(page)

                val row = ImportedPageTranslation(
                    mangaId = manga.id, pageIndex = page,
                    state = if (isPartial) ImportedPageTranslation.STATE_PARTIAL else ImportedPageTranslation.STATE_SUCCESS,
                    sourceText = sourceText,
                    translatedText = translatedText,
                    bubbleRects = bubbleRects,
                    failCode = if (isPartial) "PARTIAL_FAILURE" else null,
                    failMessage = partialFailMsg,
                    updatedAtMs = System.currentTimeMillis(),
                    mangaKey = mangaKey,
                    translatorName = TranslateUtils.buildTranslatorDisplayName(translator, det, ocr, appPrefs),
                    sourceLang = srcLang,
                    targetLang = tgtLang,
                    ocrModel = ocr.name,
                )
                rows.update { it + (page to row) }
                dao.upsert(row)
                version.value += 1
                if (isWebtoonActive()) {
                    renderWebtoonInto(
                        pageIndex = page,
                        bubbles = allBubbles,
                        mode = TranslationCacheManager.OverlayMode.TRANSLATED,
                        fullSource = bitmap,
                        cfg = overlayConfig,
                        det = det,
                        payload = renderPayload,
                        precomputedSnapshot = committedSnapshot,
                        precomputedBubbleRects = bubbleRects,
                    )
                }
                onPageVisual(page)
            } finally {
                renderSpan.end()
            }
            runTrace.markTtfp()
            runTraceStatus = if (isPartial) {
                com.moe.starflow.telemetry.TraceStatus.PARTIAL
            } else {
                com.moe.starflow.telemetry.TraceStatus.SUCCESS
            }
            if (isPartial) {
                phase(ReaderTranslatePhase.PARTIAL, partialFailMsg ?: cacheNotice(page, okBubbles.size, outcome.cache))
            } else {
                phase(ReaderTranslatePhase.SUCCESS, cacheNotice(page, okBubbles.size, outcome.cache))
            }
            LogCollector.d(TAG, "translated page=$page ok=${okBubbles.size}/${allBubbles.size} partial=$isPartial fromQueue=$fromQueue")
        } catch (e: TranslationCancelledException) {
            runTraceStatus = com.moe.starflow.telemetry.TraceStatus.CANCELLED
            // 用户主动停止：**不能**保持 TRANSLATING（会永久卡死该页），按已有载荷恢复原状态
            LogCollector.d(TAG, "translate cancelled page=$page")
            withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { upsertState(page, restoredStateOnCancel(page)) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            runTraceStatus = com.moe.starflow.telemetry.TraceStatus.CANCELLED
            // 协程被取消（退出阅读器 / 强制取消）：必须在 NonCancellable 里恢复原状态。
            LogCollector.d(TAG, "translate coroutine cancelled page=$page")
            withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { upsertState(page, restoredStateOnCancel(page)) }
            }
            throw e
        } catch (e: TranslateUtils.PartialTranslationException) {
            runTraceStatus = com.moe.starflow.telemetry.TraceStatus.FAILED
            val msg = e.sampleError.ifBlank { e.message ?: "Unknown error" }
            if (!runTrace.hasErrorSpan()) {
                runTrace.recordError(
                    lane = com.moe.starflow.telemetry.TraceLane.API,
                    label = "P${displayPageNumber(page)} 翻译失败(已保OCR)",
                    note = msg,
                    fn = "runTranslate()",
                    pageLabel = "P${displayPageNumber(page)}",
                    stage = "API",
                )
            }
            LogCollector.e(TAG, "translate page=$page failed (OCR preserved=${e.failedBubbles.size}): $msg")
            failPreservingOcr(
                pageIndex = page,
                code = "PROCESS_EXCEPTION",
                message = msg,
                failedBubbles = e.failedBubbles,
                srcLang = customPrefs.getString("Source_Language", "ja"),
                tgtLang = customPrefs.getString("Target_Language", "zh"),
                source = sourceBitmap,
                eraseEpoch = eraseEpoch,
            )
            phase(ReaderTranslatePhase.FAILED, msg)
        } catch (e: Exception) {
            runTraceStatus = com.moe.starflow.telemetry.TraceStatus.FAILED
            val msg = e.message ?: "Unknown error"
            runTrace.recordError(
                lane = com.moe.starflow.telemetry.TraceLane.API,
                label = "P${displayPageNumber(page)} 执行失败",
                note = msg,
                fn = "runTranslate()",
                pageLabel = "P${displayPageNumber(page)}",
                stage = "API",
            )
            LogCollector.e(TAG, "translate page=$page failed", e)
            fail(page, "PROCESS_EXCEPTION", msg)
            phase(ReaderTranslatePhase.FAILED, msg)
        } finally {
            runCatching { activeTranslatorRef?.release() }
            // ⚠️ 心跳必须停：这条 finally 是唯一兜底点，漏停会让独立 ticker 永久运行。
            heartbeatJob.cancel()
            // ⚠️ **注销与登记必须配对**：不注销的话 `readerCancel` 集合会一直涨
            //    （每页一个永不回收的 AtomicBoolean，一本 200 页的书翻一遍就多 200 个）。
            readerCancel.retire(cancel)
            // ⚠️ **条件释放**：`onOcrDone` / `onPipelineOcrFinished` 可能已经把锁提前放掉。
            if (lockHeld.compareAndSet(true, false)) OcrLock.release(ocrToken)
            runLockSpan.end()
            // 等待半成品渲染与预擦除彻底退出再保存追踪并决定源图回收，防止漏录 ERASE span 或 native use-after-recycle；
            // 取消路径先停 SR 再取消预擦除，防止 preEraseJob 提前结束唤醒 startAutoSrAfterJob
            val initialSr = srJobRef.get()
            val stillActive = currentCoroutineContext().isActive
            withContext(NonCancellable) {
                runCatching { partialJob?.cancelAndJoin() }
                clearWebtoonPartial(page)
                if (!stillActive) {
                    initialSr?.cancel()
                    runCatching { initialSr?.join() }
                }
                runCatching { preEraseJobRef.get()?.cancelAndJoin() }
                val latestSr = srJobRef.get()
                if (!stillActive && latestSr != null && latestSr !== initialSr) {
                    latestSr.cancel()
                    runCatching { latestSr.join() }
                }
            }
            savedRunTraceRef.set(
                com.moe.starflow.telemetry.PipelineTraceStore.saveAsync(
                    context,
                    runTrace.buildSnapshot(runTraceStatus),
                    listOf(
                        com.moe.starflow.telemetry.PipelineTraceKeys.mangaChapter(mangaKey, chapterIndexForPage(page)),
                        com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(mangaKey, page),
                    ),
                )
            )
            val runningSr = srJobRef.get()
            val bmp = sourceBitmap
            if (bmp != null) {
                if (stillActive && !cancel.get() && !srStarted.get()) {
                    // 兜底自动超分（本地重计算引擎或 OCR 提前返回）：直接复用现成 bitmap，免二次解码
                    val fallbackSr = if (srStarted.compareAndSet(false, true)) {
                        superResolution.maybeStartAutoSr(page, bmp)
                    } else null
                    if (fallbackSr != null && !fallbackSr.isCompleted) {
                        fallbackSr.invokeOnCompletion {
                            synchronized(bmp) { if (!bmp.isRecycled) bmp.recycle() }
                        }
                    } else {
                        synchronized(bmp) { if (!bmp.isRecycled) bmp.recycle() }
                    }
                } else if (stillActive && runningSr != null && !runningSr.isCompleted) {
                    runningSr.invokeOnCompletion {
                        synchronized(bmp) { if (!bmp.isRecycled) bmp.recycle() }
                    }
                } else {
                    synchronized(bmp) { if (!bmp.isRecycled) bmp.recycle() }
                }
            } else if (!srStarted.get() && !cancel.get() && stillActive) {
                maybeStartSrAfterTranslate(page)
            }
        }
    }

    /**
     * 走分批管线（可在半途上屏）或普通一次性路径。
     *
     * @return null = 失败记录已写好，调用方直接结束
     */
    private suspend fun translateWithPipelineOn(
        enabled: Boolean,
        bitmap: Bitmap,
        det: DetEngine,
        ocr: OcrEngine,
        srcLang: String,
        tgtLang: String,
        translator: TranslationTextAPI,
        phase: (ReaderTranslatePhase, String?) -> Unit,
        page: Int,
        /** 本次调用自己的取消信号（**按页**，见 [ReaderCancelSignals]）。 */
        cancelled: () -> Boolean,
        /**
         * **OCR 阶段结束**的回调 —— 只有"OCR 与翻译能分开"的两条路线会触发（见 [translatePlain]）。
         *
         * 分批路线（[BatchOutcome.Handled]）把识别与两批翻译交错在管线里，拿不到"OCR 结束点"，
         * 所以**不回调**：那条路线整段持 `OcrLock`，超分只能等它收尾。
         */
        onOcrDone: suspend (TranslationTextAPI, List<BubbleRegion>) -> Unit = { _, _ -> },
        onPipelineOcrFinished: () -> Unit = {},
        onPipelineOcrBubblesReady: (List<BubbleRegion>) -> Unit = {},
        traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
        eraseEpoch: Long? = null,
        skipTextCache: Boolean = false,
    ): TranslateOutcome? {
        val pageRequestMode = MangaRequestPolicy.pageRequestMode(appPrefs)
        val cfg = BatchPipelineConfig(
            detEngine = det,
            ocrEngine = ocr,
            sourceLang = srcLang,
            targetLang = tgtLang,
            textDirection = cacheManager.getOverlayConfig(appPrefs).textDirection,
            keepTextFree = appPrefs.getBoolean(MangaModeConfig.KEY_KEEP_TEXT_FREE, true),
            prefs = customPrefs,
            // SPLIT_TWO（两批交错）与 PER_BUBBLE（边 OCR 边并发发请求）均进入 OCR↔API 流水线；WHOLE_PAGE 走整页单次请求
            incrementalEnabled = enabled && (pageRequestMode == MangaPageRequestMode.SPLIT_TWO || pageRequestMode == MangaPageRequestMode.PER_BUBBLE),
            isAutoTranslating = false,
            // RT-DETR + manga-ocr 的渲染方向（两态，默认竖排右→左；该路径不判横竖）
            rtTextDirection = RtTextDirection.load(appPrefs),
            pageRequestMode = pageRequestMode,
            splitTwoContextEnabled = appPrefs.getBoolean("game_context_enabled", false),
            skipTextCache = skipTextCache,
        )
        val host = ReaderBatchHost(
            bitmap, translator, phase, page, det, ocr, cancelled,
            onPipelineOcrFinished, onPipelineOcrBubblesReady, traceRecorder,
        )
        val pipeline = IncrementalBatchPipeline(host, scope, cfg)

        var pipelineErrorMessage: String? = null
        var preservedOcrFailedBubbles: List<TranslatedBubble> = emptyList()
        val outcome = try {
            pipeline.run(bitmap)
        } catch (e: TranslationCancelledException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程取消（切模式 / 退出阅读器）：必须重抛，不能当"处理异常"写成 FAILED ——
            // 那会先污染一次内存态（UI 闪一下失败），再由外层 catch 改回 IDLE，日志也会误导。
            throw e
        } catch (e: OcrMemoryException) {
            LogCollector.e(TAG, "pipeline memory limit page=$page: ${e.diagnostic}", e)
            val msg = context.getString(R.string.error_ocr_memory)
            traceRecorder?.recordError(
                lane = com.moe.starflow.telemetry.TraceLane.OCR,
                label = "P${displayPageNumber(page)} 内存不足",
                note = msg,
                fn = "pipeline.run()",
                pageLabel = "P${displayPageNumber(page)}",
                stage = "OCR",
            )
            fail(page, "PROCESS_EXCEPTION", msg)
            phase(ReaderTranslatePhase.FAILED, msg)
            return null
        } catch (e: TranslateUtils.PartialTranslationException) {
            pipelineErrorMessage = e.sampleError.ifBlank { e.message ?: "Unknown error" }
            preservedOcrFailedBubbles = e.failedBubbles
            LogCollector.e(TAG, "pipeline failed page=$page (OCR preserved=${e.failedBubbles.size}): $pipelineErrorMessage")
            if (traceRecorder != null && !traceRecorder.hasErrorSpan()) {
                traceRecorder.recordError(
                    lane = com.moe.starflow.telemetry.TraceLane.API,
                    label = "P${displayPageNumber(page)} 管线失败",
                    note = pipelineErrorMessage.orEmpty(),
                    fn = "pipeline.run()",
                    pageLabel = "P${displayPageNumber(page)}",
                    stage = "API",
                )
            }
            null
        } catch (e: Exception) {
            pipelineErrorMessage = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            if (e is java.io.IOException && !LogCollector.isVerboseDebugEnabled()) {
                LogCollector.e(TAG, "pipeline failed page=$page: $pipelineErrorMessage")
            } else {
                LogCollector.e(TAG, "pipeline failed page=$page", e)
            }
            if (traceRecorder != null && !traceRecorder.hasErrorSpan()) {
                traceRecorder.recordError(
                    lane = com.moe.starflow.telemetry.TraceLane.API,
                    label = "P${displayPageNumber(page)} 管线失败",
                    note = pipelineErrorMessage.orEmpty(),
                    fn = "pipeline.run()",
                    pageLabel = "P${displayPageNumber(page)}",
                    stage = "API",
                )
            }
            null
        }

        // 管线每次 run 新建，缓存统计按「两条路线相加」取回。
        // ⚠️ **取成局部量**：以前 += 到实例字段上，两页（或一页普通翻译与一章批量翻译）
        //    并发时数字会互串 —— 提示里说的"命中了 3 条"根本不是这一页的。
        val stats = CacheOutcome(pipeline.cacheStats.candidates, pipeline.cacheStats.hits)

        when (outcome) {
            null -> {
                // 保留真实上游错误原因（如 data_inspection_failed / HTTP 401 / 429），并在有 OCR 结果时同步落库以便免 OCR 重试
                val msg = pipelineErrorMessage ?: context.getString(R.string.reader_translate_failed)
                if (preservedOcrFailedBubbles.isNotEmpty()) {
                    failPreservingOcr(page, "PROCESS_EXCEPTION", msg, preservedOcrFailedBubbles, srcLang, tgtLang, bitmap, eraseEpoch)
                } else {
                    fail(page, "PROCESS_EXCEPTION", msg)
                }
                phase(ReaderTranslatePhase.FAILED, msg)
                return null
            }
            // 分批路线（Handled）：识别与两批翻译在管线里交错，**OCR 结束点拿不到**
            // → 不回调 [onOcrDone]，锁整段持有（超分只能等这次翻译收尾）。
            is BatchOutcome.Handled -> {
                val failed = pipeline.partialFailureStats
                // orderedAll 已在管线内部按原始阅读顺序与 slotId 就位（含 failed=true 占位），严禁再尾部拼接 failedBubbles 破坏顺序
                val orderedAll = outcome.orderedAll
                val failedCount = orderedAll.count { it.failed }.coerceAtLeast(failed.failedCount)
                return TranslateOutcome(
                    orderedAll,
                    stats.withPartialFailure(failedCount, failed.sampleError),
                )
            }
            // 分批路径处理了但没结果（未检测到文字）：翻失败，落 OCR_EMPTY
            is BatchOutcome.HandledEmpty -> {
                val msg = context.getString(R.string.reader_translate_ocr_empty)
                fail(page, "OCR_EMPTY", msg)
                phase(ReaderTranslatePhase.FAILED, msg)
                return null
            }
            is BatchOutcome.DetectedNotBatched -> {
                val partialFailures = IncrementalBatchPipeline.PartialFailureStats()
                return translatePlain(
                    bitmap, det, ocr, srcLang, tgtLang, translator, phase, page,
                    cfg.keepTextFree, outcome.bubbles, cfg.rtTextDirection, cancelled, onOcrDone, partialFailures, traceRecorder,
                    skipTextCache = skipTextCache,
                )
            }
            is BatchOutcome.NotApplicable -> {
                val partialFailures = IncrementalBatchPipeline.PartialFailureStats()
                return translatePlain(
                    bitmap, det, ocr, srcLang, tgtLang, translator, phase, page, cfg.keepTextFree, null,
                    cfg.rtTextDirection, cancelled, onOcrDone, partialFailures, traceRecorder,
                    skipTextCache = skipTextCache,
                )
            }
        }
    }

    /** 不分批的一次性路径（原阶段一实现）。增量模式也走这里，且**不接流式回调**。 */
    private suspend fun translatePlain(
        bitmap: Bitmap,
        det: DetEngine,
        ocr: OcrEngine,
        srcLang: String,
        tgtLang: String,
        translator: TranslationTextAPI,
        phase: (ReaderTranslatePhase, String?) -> Unit,
        page: Int,
        /** RT-DETR-V2 是否保留自由文字。由分批配置带过来，两条路径必须一致。 */
        keepTextFree: Boolean,
        /**
         * 非 null = 复用分批路径**已经跑完**的检测（只补跑识别，不再整页检测）。
         * 成功识别时 `recognizeCroppedBubbles` 会自己回收这些裁剪图；失败则本函数兜底回收。
         */
        preDetected: List<CroppedBubble>?,
        /**
         * RT-DETR + manga-ocr 的渲染方向（`RtTextDirection`）。由分批配置带过来，两条路径必须一致 ——
         * RT 路径不判横竖，方向完全由它决定。
         */
        rtTextDirection: TextDirection = TextDirection.VERTICAL_RL,
        /** 本次调用自己的取消信号（见 [ReaderCancelSignals]）。 */
        cancelled: () -> Boolean = { false },
        /**
         * **OCR 阶段结束**（检测 + 识别都做完）的回调。
         *
         * ⚠️ **调用点必须在"识别完成、翻译请求发出之前"**，这是 v2 超分能与 API 请求并行的唯一落点：
         * ```
         * 持 OcrLock：检测 + 识别  →  ← 这里放锁
         * 不持锁：  超分 ∥ 翻译请求 → 渲染
         * ```
         * 放在更后面（比如翻译完）就等于回到"超分只能等翻译"，用户要的并行没了。
         */
        onOcrDone: suspend (TranslationTextAPI, List<BubbleRegion>) -> Unit = { _, _ -> },
        partialFailures: IncrementalBatchPipeline.PartialFailureStats = IncrementalBatchPipeline.PartialFailureStats(),
        traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
        skipTextCache: Boolean = false,
    ): TranslateOutcome? {
        val ocrSpan = traceRecorder?.beginSpan(
            com.moe.starflow.telemetry.TraceLane.OCR,
            com.moe.starflow.telemetry.TraceSpanKind.OCR,
            if (preDetected != null) "复用检测 REC (${preDetected.size}泡)" else "整页 OCR (${det.name})",
            lockState = "OcrLock",
            fn = if (preDetected != null) "DetectionBridge.recognizeCroppedBubbles()" else "DetectionBridge.runOCR()",
        )
        val blocks: List<TextBlockInfo> = try {
            if (preDetected != null) {
                LogCollector.d(TAG, "translatePlain: 复用分批检测的 ${preDetected.size} 个气泡，只跑识别")
                try {
                    DetectionBridge.recognizeCroppedBubbles(preDetected, srcLang, rtTextDirection)
                } catch (e: Exception) {
                    // 成功路径由 recognizeCroppedBubbles 内部回收；抛异常时可能一张都没回收 → 这里兜底
                    preDetected.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
                    throw e
                }
            } else {
                DetectionBridge.runOCR(bitmap, srcLang, det.value, ocr.value, context, keepTextFree, rtTextDirection)
            }
        } finally {
            ocrSpan?.end()
        }
        val overlayConfig = cacheManager.getOverlayConfig(appPrefs)
        // RT-DETR 用 RT 自己的渲染方向（不看竖排方向设置）；PP/ML Kit 用竖排方向设置
        val bubbleRegions = DetectionBridge.ocrToBubbleRegions(
            blocks, RtTextDirection.resolve(det, rtTextDirection, overlayConfig.textDirection)
        )
        if (bubbleRegions.isEmpty()) {
            val msg = context.getString(R.string.reader_translate_ocr_empty)
            fail(page, "OCR_EMPTY", msg)
            phase(ReaderTranslatePhase.FAILED, msg)
            return null
        }

        // ⚠️ **放锁点**：检测 + 识别都做完了，往下只剩翻译请求（不碰 OCR 引擎单例），并触发异步预擦除/超分。
        onOcrDone(translator, bubbleRegions)

        // 统一接入内存文本缓存（与分批/批量同口径），命中项免调 API 并严格保留原阅读顺序
        val scopeKey = textCacheScopeKey(srcLang, tgtLang, translator)
        val partition = partitionWithTextCache(bubbleRegions, scopeKey, skipCache = skipTextCache)
        val cacheOutcome = CacheOutcome(
            candidates = partition.totalSlots,
            hits = partition.cachedSlots.size,
        )
        LogCollector.d(
            TAG,
            "translatePlain: OCR ${blocks.size} 个文字块 -> ${bubbleRegions.size} 个气泡，" +
                "缓存命中 ${partition.cachedSlots.size}/${partition.totalSlots}（skipTextCache=$skipTextCache），需调 API ${partition.needApiBubbles.size}"
        )
        if (partition.needApiBubbles.isEmpty()) {
            return TranslateOutcome(partition.mergeInReadingOrder(emptyList()), cacheOutcome)
        }

        phase(ReaderTranslatePhase.TRANSLATING, null)
        val pageRequestMode = MangaRequestPolicy.pageRequestMode(appPrefs)
        val streamingOn = translateMode.value != MODE_AHEAD &&
            (!isWebtoonActive() || isPageVisibleOnScreen(page)) &&
            (pageRequestMode == MangaPageRequestMode.PER_BUBBLE ||
                pageRequestMode == MangaPageRequestMode.SPLIT_TWO ||
                (pageRequestMode == MangaPageRequestMode.WHOLE_PAGE && MangaRequestPolicy.isStreamOutputEnabled(appPrefs)) ||
                translator.prefersSingleBatchStreaming)
        val apiSpan = traceRecorder?.beginSpan(
            com.moe.starflow.telemetry.TraceLane.API,
            com.moe.starflow.telemetry.TraceSpanKind.API,
            "整页翻译 API (${partition.needApiBubbles.size}泡)",
            fn = "TranslateUtils.translateBubbles()",
        )
        traceRecorder?.incrementApiCalls(1)
        var apiErrorNote: String? = null
        val freshAndFailed: List<TranslatedBubble> = try {
            val fresh = com.moe.starflow.utils.withTraceStage("API") {
                TranslateUtils.translateBubbles(
                    translator, partition.needApiBubbles, srcLang, tgtLang, customPrefs,
                    onPhase = { msg -> phase(ReaderTranslatePhase.TRANSLATING, msg) },
                    isCancelled = cancelled,
                    onPartialBubbles = { partial ->
                        if (streamingOn && partial.isNotEmpty()) {
                            traceRecorder?.markTtfp()
                            showPartial(page, partition.mergeInReadingOrder(partial), bitmap, det)
                        }
                    },
                    onPartialFailure = { partialFailures.record(it) },
                    requestMode = pageRequestMode,
                )
            }
            recordFreshTextCache(fresh, scopeKey)
            val failedSnap = partialFailures.failedBubblesSnapshot()
            if (failedSnap.isNotEmpty()) fresh + failedSnap else fresh
        } catch (e: TranslationCancelledException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: TranslateUtils.PartialTranslationException) {
            val errMsg = e.sampleError.ifBlank { e.message ?: "Partial translation failed" }
            apiErrorNote = errMsg
            if (e.succeededBubbles.isNotEmpty()) {
                recordFreshTextCache(e.succeededBubbles, scopeKey)
                partialFailures.record(
                    TranslateUtils.PartialFailureInfo(
                        failedCount = e.failedBubbles.size,
                        sampleError = errMsg,
                        failedBubbles = e.failedBubbles,
                    )
                )
                e.succeededBubbles + e.failedBubbles
            } else if (partition.cachedSlots.isNotEmpty()) {
                partialFailures.record(
                    TranslateUtils.PartialFailureInfo(
                        failedCount = e.failedBubbles.size,
                        sampleError = errMsg,
                        failedBubbles = e.failedBubbles,
                    )
                )
                e.failedBubbles
            } else {
                throw e
            }
        } catch (e: Exception) {
            val errMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            apiErrorNote = errMsg
            val failedRegions = regionsToFailedBubbles(partition.needApiBubbles)
            if (partition.cachedSlots.isNotEmpty() && failedRegions.isNotEmpty()) {
                partialFailures.record(
                    TranslateUtils.PartialFailureInfo(
                        failedCount = failedRegions.size,
                        sampleError = errMsg,
                        failedBubbles = failedRegions,
                    )
                )
                failedRegions
            } else if (failedRegions.isNotEmpty()) {
                throw TranslateUtils.PartialTranslationException(
                    succeededBubbles = emptyList(),
                    failedBubbles = failedRegions,
                    sampleError = errMsg,
                    cause = e,
                )
            } else {
                throw e
            }
        } finally {
            val err = apiErrorNote
            if (err != null) {
                apiSpan?.end(
                    extraNote = err,
                    overrideLabel = "整页翻译 API 失败",
                    overrideKind = com.moe.starflow.telemetry.TraceSpanKind.ERROR,
                )
            } else {
                apiSpan?.end()
            }
        }
        val mergedAll = partition.mergeInReadingOrder(freshAndFailed)
        return TranslateOutcome(
            mergedAll,
            cacheOutcome.withPartialFailure(partialFailures.failedCount, partialFailures.sampleError),
        )
    }

    private inner class ReaderBatchHost(
        private val pageBitmap: Bitmap,
        override val translator: TranslationTextAPI,
        private val phase: (ReaderTranslatePhase, String?) -> Unit,
        private val page: Int,
        /** 产出这一页的识别引擎（渲染方向要用它，见 [renderBubbles] 的 `det` 参数）。 */
        private val det: DetEngine,
        private val ocr: OcrEngine,
        private val cancelled: () -> Boolean,
        private val onPipelineOcrFinished: () -> Unit = {},
        private val onPipelineOcrBubblesReady: (List<BubbleRegion>) -> Unit = {},
        override val traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ) : BatchPipelineHost {

        override fun onAllOcrFinished() = onPipelineOcrFinished()
        override fun onAllOcrBubblesReady(bubbles: List<BubbleRegion>) = onPipelineOcrBubblesReady(bubbles)

        override val context: Context get() = this@ReaderTranslationController.context

        override suspend fun ensureEnginesReady(det: DetEngine, ocr: OcrEngine) {
            TranslationEngineInit.ensureReady(this@ReaderTranslationController.context)
        }

        /** 当前是第几批（1/2）。首批结果上屏后置 2 —— 管线的进度回调只给 resId，不带批次。 */
        private var batchIndex = 1

        override fun onProgress(textRes: Int) {
            val (p, text) = when (textRes) {
                // 与截屏翻译对齐：分批时明确写出「第几批」，用户才知道现在在干什么
                R.string.recognizing_half -> ReaderTranslatePhase.DETECTING to
                    context.getString(R.string.reader_translate_batch_detect, batchIndex)
                // translating_do_not_tap 只在第一批翻译前发（translateFirstThenSecondBatch 里），
                // 用 batchIndex 而非字面量 1，避免管线将来改发射时机后这里静默出错
                R.string.translating_do_not_tap -> ReaderTranslatePhase.TRANSLATING to
                    context.getString(R.string.reader_translate_batch_translate, batchIndex)
                R.string.manga_translating -> ReaderTranslatePhase.TRANSLATING to
                    context.getString(R.string.reader_translate_batch_translate, batchIndex)
                R.string.manga_reading -> ReaderTranslatePhase.TRANSLATING to
                    context.getString(R.string.manga_reading)
                else -> ReaderTranslatePhase.DETECTING to context.getString(textRes)
            }
            phase(p, text)
        }

        override fun onParallelProgress(ocrText: String?, translateText: String?) {
            if (!uiAttached) return
            val qp = queuePage.value
            fun withPage(base: String) =
                if (qp >= 0) context.getString(R.string.reader_translate_status_page, base, displayPageNumber(qp)) else base
            com.moe.starflow.translate.TranslationStatusOverlay.getInstance(context).showParallelProgress(
                ocrText?.let(::withPage),
                translateText?.let(::withPage),
            )
        }

        override fun onToast(text: String, long: Boolean) = Unit   // 阅读器用状态浮层，不弹 Toast
        override fun onError(text: String) = Unit                  // 错误由 fail() 记录，不弹浮层
        override fun onBallState(state: BallStateManager.State) = Unit  // 阅读器没有悬浮球

        override fun onPartialRender(bubbles: List<TranslatedBubble>) {
            // 阅读器已关（后台任务）或该页当前不在屏幕上 → 不渲染半成品
            val visibleNow = if (isWebtoonActive()) isPageVisibleOnScreen(page) else page == currentPageProvider()
            if (!uiAttached || !visibleNow) return
            showPartial(page, bubbles, pageBitmap, det)
        }

        override suspend fun onBatchResult(bubbles: List<TranslatedBubble>) {
            // ⚠️ 必须写 PARTIAL key（分页）或单槽 webtoonPartial（条漫），不能写正式 renderKey（此时状态仍是 TRANSLATING）。
            if (bubbles.isEmpty()) return
            // 先取消可能还在跑的旧逐气泡半成品任务，避免旧结果反超覆盖完整第一批译图
            partialJob?.cancel()
            // 首批已出 → 后续进度就是第二批（管线回调不带批次，只能这样推）
            batchIndex = 2
            val webtoon = isWebtoonActive()
            val visibleNow = if (webtoon) isPageVisibleOnScreen(page) else page == currentPageProvider()
            if (!visibleNow) return
            val cfg = cacheManager.getOverlayConfig(appPrefs)
            val sig = baseSig(page)
            val gen = renderGeneration
            val partialSnapshot = computePartialEraseSnapshot(page, pageBitmap, bubbles)
            if (webtoon) {
                val target = webtoonTargetWidth()
                if (target <= 0) return
                val out = renderWebtoonPartialBitmap(page, pageBitmap, bubbles, cfg, det, partialSnapshot) ?: return
                if (sig != baseSig(page) || gen != renderGeneration || target != webtoonTargetWidth() ||
                    stateOf(page) != ImportedPageTranslation.STATE_TRANSLATING
                ) {
                    out.recycle()
                    return
                }
                putWebtoonPartial(page, target, sig, out)
                withContext(Dispatchers.Main) { onPageVisual(page) }
                return
            }
            val out = renderPage(
                page, pageBitmap, bubbles, TranslationCacheManager.OverlayMode.TRANSLATED, cfg, det,
                complete = partialSnapshot != null, eraseSnapshot = partialSnapshot
            )
            if (sig != baseSig(page) || gen != renderGeneration ||
                stateOf(page) != ImportedPageTranslation.STATE_TRANSLATING
            ) {
                out.recycle()
                return
            }
            renderLru.put(partialKey(page, sig), out)
            withContext(Dispatchers.Main) { onVisual() }
        }

        /** 单页分批专用的页内临时上下文（与整章按章隔离的上下文互不干扰）。 */
        private val pageContextHistory = LinkedList<Pair<String, String>>()

        override fun isCancelled(): Boolean = cancelled()

        override fun contextHistory(): LinkedList<Pair<String, String>> = pageContextHistory

        override fun textCache(): RegionCacheManager = readerTextCache
    }

    /** 按章节隔离的 AI 上下文历史（chapterIndex → 该章独立历史），避免跨章串文与相互污染。 */
    private val chapterContextHistories = ConcurrentHashMap<Int, LinkedList<Pair<String, String>>>()

    private fun chapterIndexForPage(page: Int): Int {
        val chapters = runCatching { chaptersProvider() }.getOrDefault(emptyList())
        if (chapters.isEmpty()) return 0
        return chapters.indexOfLast { page >= it.startPage }.coerceAtLeast(0)
    }

    /** 将全书 0-based 页号转换为面向用户的 1-based 章内页码（无章表时退回全书页码）。 */
    fun displayPageNumber(page: Int): Int =
        chapterPageNumber(runCatching { chaptersProvider() }.getOrDefault(emptyList()), page)

    private fun contextHistoryForChapter(chapterIndex: Int): LinkedList<Pair<String, String>> =
        chapterContextHistories.computeIfAbsent(chapterIndex) { LinkedList() }
    private val readerTextCache = RegionCacheManager()

    /**
     * 将本页 OCR 气泡按内存文本缓存拆分为「命中槽位」与「待调 API 槽位」，
     * 并在译文回流时严格按原始漫画阅读顺序重组（避免缓存命中项整体前移破坏顺序）。
     */
    private class TextCachePartition(
        val totalSlots: Int,
        val cachedSlots: Map<Int, TranslatedBubble>,
        val needApiIndices: List<Int>,
        val needApiBubbles: List<BubbleRegion>,
    ) {
        fun mergeInReadingOrder(fresh: List<TranslatedBubble>): List<TranslatedBubble> {
            val ordered = arrayOfNulls<TranslatedBubble>(totalSlots)
            for ((idx, tb) in cachedSlots) ordered[idx] = tb
            val matched = BooleanArray(needApiIndices.size)
            for (tb in fresh) {
                var targetK = -1
                // 优先按 originalGeometry 引用精确匹配，避免部分失败拼接或 passthrough 直通导致下标错位
                if (tb.originalGeometry != null) {
                    for (k in needApiIndices.indices) {
                        if (!matched[k] && needApiBubbles[k].originalGeometry === tb.originalGeometry) {
                            targetK = k
                            break
                        }
                    }
                }
                if (targetK < 0) {
                    for (k in needApiIndices.indices) {
                        if (!matched[k] && needApiBubbles[k].rect == tb.rect) {
                            targetK = k
                            break
                        }
                    }
                }
                if (targetK < 0) {
                    targetK = matched.indexOfFirst { !it }
                }
                if (targetK >= 0) {
                    matched[targetK] = true
                    ordered[needApiIndices[targetK]] = tb
                }
            }
            return ordered.filterNotNull()
        }
    }

    private fun textCacheScopeKey(
        srcLang: String,
        tgtLang: String,
        translator: TranslationTextAPI,
    ): String = RegionCacheManager.scopeKeyFor(
        sourceLang = srcLang,
        targetLang = tgtLang,
        engineKey = translator.effectiveEngineName,
        configFingerprint = runCatching {
            TranslatorFactory.textConfigFingerprint(context, customPrefs)
        }.getOrDefault(""),
    )

    private fun partitionWithTextCache(
        bubbles: List<BubbleRegion>,
        scopeKey: String,
        skipCache: Boolean = false,
    ): TextCachePartition {
        val cachedSlots = LinkedHashMap<Int, TranslatedBubble>()
        val needApiIndices = ArrayList<Int>()
        val needApiBubbles = ArrayList<BubbleRegion>()
        var slot = 0
        for (bubble in bubbles) {
            val combinedText = bubble.texts.map { TranslateUtils.cleanOcrText(it) }
                .filter { it.isNotBlank() }.joinToString("")
            if (combinedText.isBlank()) continue
            val currentSlot = slot++
            if (skipCache) {
                needApiIndices += currentSlot
                needApiBubbles += bubble
                continue
            }
            val exact = readerTextCache.findExact(combinedText, combinedText.hashCode(), scopeKey)
            if (exact != null) {
                cachedSlots[currentSlot] = TranslatedBubble(
                    rect = bubble.rect,
                    originalText = combinedText,
                    translatedText = exact.translation,
                    backgroundColor = Color.TRANSPARENT,
                    fontSize = bubble.fontSize,
                    direction = bubble.direction,
                    angle = bubble.angle,
                    centerX = bubble.centerX,
                    centerY = bubble.centerY,
                    isInMemoryCache = true,
                    fromCache = true,
                    originalGeometry = bubble.originalGeometry,
                    balloonRect = bubble.balloonRect,
                )
                readerTextCache.remove(exact)
                readerTextCache.add(exact.copy(translatedAt = System.currentTimeMillis()))
            } else {
                val fuzzy = readerTextCache.findFuzzyMatch(combinedText, scopeKey)
                if (fuzzy != null) {
                    cachedSlots[currentSlot] = TranslatedBubble(
                        rect = bubble.rect,
                        originalText = combinedText,
                        translatedText = fuzzy.translation,
                        backgroundColor = Color.TRANSPARENT,
                        fontSize = bubble.fontSize,
                        direction = bubble.direction,
                        angle = bubble.angle,
                        centerX = bubble.centerX,
                        centerY = bubble.centerY,
                        isInMemoryCache = false,
                        fromCache = true,
                        originalGeometry = bubble.originalGeometry,
                        balloonRect = bubble.balloonRect,
                    )
                    readerTextCache.remove(fuzzy)
                    readerTextCache.add(fuzzy.copy(translatedAt = System.currentTimeMillis()))
                } else {
                    needApiIndices += currentSlot
                    needApiBubbles += bubble
                }
            }
        }
        return TextCachePartition(slot, cachedSlots, needApiIndices, needApiBubbles)
    }

    private fun recordFreshTextCache(fresh: List<TranslatedBubble>, scopeKey: String) {
        for (tb in fresh) {
            if (!tb.failed && tb.translatedText.isNotBlank()) {
                readerTextCache.add(
                    RegionCacheManager.TranslatedRegion(
                        ocrText = tb.originalText,
                        ocrTextHash = tb.originalText.hashCode(),
                        translation = tb.translatedText,
                        scopeKey = scopeKey,
                    )
                )
            }
        }
    }
    private val eraseSession = ReaderEraseSession(ReaderEraseGeometryStore.directory(context,mangaKey))

    /**
     * 一次翻译（管线路线 + 普通路线）的产物：气泡 + 缓存统计。
     * 调用方拿到 null 表示"失败记录已写好"，直接结束。
     */
    private class TranslateOutcome(val bubbles: List<TranslatedBubble>, val cache: CacheOutcome)

    /**
     * 最近一次真正跑过的识别引擎 —— **只作兜底**。
     *
     * ⚠️ `visualBitmap`（渲染历史行：进阅读器看上一轮的译文、三态切回原文）手上没有"这一页
     * 是哪个引擎跑的"，只能拿最近一次的值。**渲染路径本身一律把 det/ocr 当参数传**
     * （见 `renderPage`/`ReaderBatchHost`），否则并发下同一页会"有时竖排有时横排"。
     */
    @Volatile private var lastDet: DetEngine = DetEngine.PP_OCR_V6
    @Volatile private var lastOcr: OcrEngine = OcrEngine.PPOcrV6

    // ========== 渲染 ==========

    /** 上一版整页译图（取消重翻 / 重翻在途时的显示回退）。无则 null。 */
    private fun lastFullRender(pageIndex: Int): Bitmap? {
        val mode = currentVisual(pageIndex)
        // 纯原图态**没有 overlay**，不进 renderLru —— 返回 null 让调用方回落到超分/增强底图
        // （`cachedDisplayBitmap` 里"没有译图就看底图"那一步）
        if (mode == TranslationCacheManager.OverlayMode.PLAIN) return null
        return renderLru.get(renderKey(pageIndex, mode, baseSig(pageIndex),payloadOf(pageIndex)))
    }

    /** 该页行里是否还留着可渲染的译文载荷（取消/失败后 upsertState 会保留）。 */
    private fun rowHasPayload(pageIndex: Int): Boolean {
        val row = rows.value[pageIndex] ?: return false
        return !row.bubbleRects.isNullOrBlank() || !row.translatedText.isNullOrBlank()
    }

    /**
     * 供适配器同步取图（IO 线程安全）：该页当前应显示的图，无则 null（适配器回退源图）。
     *
     * 优先级：**译图 > 超分/增强底图 > 源图**。
     * ⚠️ 本函数在 `onBindViewHolder` 路径上，**只读内存缓存**：底图的磁盘读取全部发生在
     * [srBaseFor] / [warmSrBase]（IO 侧），这里只 `LruCache.get`。
     */
    fun cachedDisplayBitmap(pageIndex: Int): Bitmap? {
        if (!sourcePageAvailable(pageIndex)) return null
        val rendered = when (stateOf(pageIndex)) {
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
                renderLru.get(renderKey(pageIndex, TranslationCacheManager.OverlayMode.ORIGINAL, baseSig(pageIndex),payloadOf(pageIndex)))
                    ?: if (rowHasPayload(pageIndex)) lastFullRender(pageIndex) else null

            else -> null
        }
        if (rendered != null) return rendered
        // 没有译图（未翻译 / 纯原图态）→ 有超分/增强底图就用它，否则 null（适配器显示源图）
        // ⚠️ 必须**校验签名**（另两处读取都校验，只有这里原来没有）：缓存里可能还留着旧签名的
        //    那一份（超分已关 / 文件已删 / 换了模型），直接返回会让屏幕一直显示过期底图 ——
        //    属于「不崩不报错、只是显示不对」那类最难查的问题。
        return superResolution.cachedBase(pageIndex)
    }

    /** 在途的半成品渲染（每页只允许一个，见 [showPartial]）。 */
    private var partialJob: Job? = null

    /**
     * 把「首批/流式半成品」渲染上屏 —— 仅当该页正是用户在看的那页。
     *
     * ⚠️ 必须传**已经解码好的** [bitmap]，不能在这里再调 `loadFull`：
     * `ReaderPageSource.loadFull` 对 zip 会**每次重开 ZipFile 并全尺寸解码**（~10-30MB），
     * 而本方法由流式回调**每出一个气泡调用一次** → 20 气泡的页 = 20 次重解码 + 20 次全页渲染。
     *
     * ⚠️ 同时做**合并**：已有渲染在途就直接丢弃本次回调（最终整页结果走 [renderInto]，不会丢）。
     * 否则并发的全页渲染会把内存顶爆（截屏翻译路径复用同一张截图 bitmap，无此问题）。
     */
    /**
     * 为首批/半成品气泡在内存中计算 BubblePop 擦除预览快照（不落盘、复用缓存掩膜、不弹失败提示），
     * 让第一批上屏即呈现干净擦除后的气泡与真实版心排版，避免第一批出现未擦除遮罩块与气泡重叠。
     */
    private suspend fun computePartialEraseSnapshot(
        page: Int,
        source: Bitmap,
        bubbles: List<TranslatedBubble>
    ): com.moe.starflow.manga.render.erase.PersistedEraseSnapshot? {
        if (source.isRecycled || bubbles.isEmpty()) return null
        val eraseMode = com.moe.starflow.manga.render.erase.EraserFactory.effectiveModeFromPrefs(appPrefs)
        if (eraseMode == com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF) return null
        if (!com.moe.starflow.manga.render.erase.EraserFactory.isBubbleMaskModelEnabled(appPrefs)) return null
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
                pageKey = "reader:$mangaKey:page=$page:partial",
                showToastOnFailure = false,
                check = { ctx.ensureActive() }
            ).takeIf {
                it.eraseMode != com.moe.starflow.manga.render.erase.EraserFactory.MODE_OFF &&
                    it.entries.any { entry -> entry.accepted }
            }
        }.getOrNull()
    }

    private fun showPartial(page: Int, bubbles: List<TranslatedBubble>, bitmap: Bitmap, det: DetEngine) {
        if (bubbles.isEmpty()) return
        val webtoon = isWebtoonActive()
        val visibleNow = if (webtoon) isPageVisibleOnScreen(page) else page == currentPageProvider()
        if (!visibleNow) return
        if (partialJob?.isActive == true) return
        partialJob = scope.launch(Dispatchers.IO) {
            val gen = renderGeneration
            val sig = baseSig(page)
            val cfg = cacheManager.getOverlayConfig(appPrefs)
            val partialSnapshot = computePartialEraseSnapshot(page, bitmap, bubbles)
            if (webtoon) {
                val target = webtoonTargetWidth()
                if (target <= 0) return@launch
                val out = renderWebtoonPartialBitmap(page, bitmap, bubbles, cfg, det, partialSnapshot) ?: return@launch
                if (gen != renderGeneration || sig != baseSig(page) || target != webtoonTargetWidth() ||
                    stateOf(page) != ImportedPageTranslation.STATE_TRANSLATING
                ) {
                    out.recycle()
                    return@launch
                }
                putWebtoonPartial(page, target, sig, out)
                withContext(Dispatchers.Main) { onPageVisual(page) }
                return@launch
            }
            val out = renderPage(
                page, bitmap, bubbles, TranslationCacheManager.OverlayMode.TRANSLATED, cfg, det,
                complete = partialSnapshot != null, eraseSnapshot = partialSnapshot
            )
            // 代次变了或该页已退出翻译态 → 丢弃旧半成品（避免反超终稿）
            if (gen != renderGeneration || sig != baseSig(page) ||
                stateOf(page) != ImportedPageTranslation.STATE_TRANSLATING
            ) {
                out.recycle()
                LogCollector.d(TAG, "showPartial: 替换表或页面状态已变，丢弃半成品 page=$page")
                return@launch
            }
            renderLru.put(partialKey(page, sig), out)
            withContext(Dispatchers.Main) { onVisual() }
        }
    }

    /**
     * 取某页某态的图。纯原图态（PLAIN）返回**底图本身**（超分开着就是超分底图，否则原图）；
     * 译文/原文态返回缓存命中或实时渲染。
     *
     * ⚠️ PLAIN 分支返回值可能是 `srBaseLru` 里那份底图（**不归调用方**）——调用方只读不改；
     * 这与原来"返回 `loadFull` 结果"的约定一致（那份也由数据源自持/现解码，非调用方所有）。
     */
    suspend fun visualBitmap(
        pageIndex: Int,
        mode: TranslationCacheManager.OverlayMode,
    ): Bitmap? {
        if (!sourcePageAvailable(pageIndex)) return null
        if (mode == TranslationCacheManager.OverlayMode.PLAIN) {
            val orig = loadFull(pageIndex) ?: return null
            val base = srBaseFor(pageIndex, orig, orig.width)
            if (base != null) {
                // 底图不是 orig（超分/Anime4K 产物）→ 本次现解码的 orig 要回收
                if (base.bitmap !== orig && !orig.isRecycled) orig.recycle()
                return base.bitmap
            }
            return orig
        }
        val sig = baseSig(pageIndex);val gen=renderGeneration
        val row = rows.value[pageIndex] ?: return null
        val payload=RenderPayload.from(row)
        val key = renderKey(pageIndex, mode, sig,payload)
        renderLru.get(key)?.let { return it }
        val config = cacheManager.getOverlayConfig(appPrefs)
        val bubbles = PageTranslationCodec.fromRow(row, config.fontSize, config.bgColor)
            ?: (if (mode == TranslationCacheManager.OverlayMode.ORIGINAL) {
                PageTranslationCodec.fromOcrRow(row, config.fontSize, config.bgColor)
            } else null)
            ?: return null
        val orig = loadFull(pageIndex) ?: return null
        val restoreContext=currentCoroutineContext()
        val (attached, eraseSnapshot) = eraseSession.restoreForRender(pageIndex, row.bubbleRects, bubbles, orig) {
            restoreContext.ensureActive()
        }
        val out = try {
            renderPage(pageIndex, orig, attached, mode, config, complete=true, eraseSnapshot=eraseSnapshot)
        } finally {
            if (!orig.isRecycled) orig.recycle()
        }
        if(sig!=baseSig(pageIndex) || gen!=renderGeneration || payload!=payloadOf(pageIndex)) {out.recycle();return null}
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
    fun renderForExport(pageIndex: Int, exportBase: Bitmap? = null,check:()->Unit={}): Bitmap? {
        check()
        if (!sourcePageAvailable(pageIndex)) return null
        val row = rows.value[pageIndex] ?: return null
        if (!ImportedPageTranslation.hasTranslatedOverlay(row.state)) return null
        val config = cacheManager.getOverlayConfig(appPrefs)
        val bubbles = PageTranslationCodec.fromRow(row, config.fontSize, config.bgColor) ?: return null
        val source = loadFull(pageIndex) ?: return null
        val selected = exportBase ?: source
        val scale = selected.width.toFloat()/source.width
        if(kotlin.math.abs(selected.height.toFloat()/source.height-scale)>.01f) {
            source.recycle();return null
        }
        return try {
            val (attached, eraseSnapshot) = eraseSession.restoreForRender(pageIndex, row.bubbleRects, bubbles, source, check)
            renderBubbles(original=source,bubbles=attached,mode=TranslationCacheManager.OverlayMode.TRANSLATED,
                cfg=config,base=if(selected!==source) ReaderSuperResolution.SrBase(selected,scale,"export") else null,
                det=lastDet,renderScale=scale,complete=true,check=check,preserveBaseSize=true,eraseSnapshot=eraseSnapshot)
        } finally {
            if (!source.isRecycled) source.recycle()
        }
    }

    /** IO 线程读取独立超分副本；与当前显示模式、模型选择无关，由调用方回收。 */
    fun loadSrForExport(pageIndex: Int): Bitmap? =
        superResolution.loadForExport(pageIndex)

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
    private fun logBubbles(page: Int, bubbles: List<TranslatedBubble>, det: DetEngine, ocr: OcrEngine) {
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
     * 底图由调用方先经 [srBaseFor] 解析好传进来（那是唯一要读磁盘的一步）。
     *
     * @param base 显示底图；null = 用 [original] 本身（原图，baseScale = 1）
     * @param det 产出这页气泡的**识别引擎**（决定竖排方向是取 RT 设置还是竖排方向设置）。
     *   ⚠️ **必须是参数**，不能在函数里读控制器字段：并发下会被别的页改写，
     *   表现就是那类最难查的「同一页有时竖排有时横排」。
     *
     * ⚠️ **气泡坐标永远是"原图空间"**（v2 不做 OCR 前超分），超分底图只是**更密的像素**：
     * `base.scale = 底图宽 / 坐标空间宽` 交给 `OverlayRenderer` 反算坐标空间，这里不手动乘任何坐标。
     */
    private fun renderBubbles(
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
        eraseSnapshot: com.moe.starflow.manga.render.erase.PersistedEraseSnapshot? = null,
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
                det, RtTextDirection.load(appPrefs), cfg.textDirection
            ),
            // 阅读器译图渲染也要用自定义结果字体（Custom_Result_Font），否则恒为系统字体
            fontTypeface = OverlayRenderer.loadResultTypeface(context, customPrefs),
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

    /** 解析该页底图后再渲染（分页路径的统一入口：底图 + 渲染一起做完）。 */
    private suspend fun renderPage(
        pageIndex: Int,
        original: Bitmap,
        bubbles: List<TranslatedBubble>,
        mode: TranslationCacheManager.OverlayMode,
        cfg: TranslationCacheManager.OverlayConfig,
        /** 该页的识别引擎；缺省取"最近一次跑过的"（渲染历史行时手上没有，见 [lastDet]）。 */
        det: DetEngine = lastDet,
        complete: Boolean = false,
        eraseSnapshot: com.moe.starflow.manga.render.erase.PersistedEraseSnapshot? = null,
    ): Bitmap {
        val base = srBaseFor(pageIndex, original, original.width)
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
    private suspend fun renderInto(
        pageIndex: Int,
        bubbles: List<TranslatedBubble>,
        mode: TranslationCacheManager.OverlayMode,
        original: Bitmap,
        cfg: TranslationCacheManager.OverlayConfig,
        det: DetEngine = lastDet,
        precomputedSnapshot: com.moe.starflow.manga.render.erase.PersistedEraseSnapshot? = null,
        precomputedBubbleRects: String? = null,
        precomputedPayload: RenderPayload? = null,
    ) {
        val sig = baseSig(pageIndex)
        val gen = renderGeneration
        val previousPayload=payloadOf(pageIndex)
        // saveOcrRecord persists null translatedText, rather than numbered empty strings.
        val payload = precomputedPayload ?: RenderPayload.from(bubbles).let {
            if(mode==TranslationCacheManager.OverlayMode.ORIGINAL && bubbles.all { b -> b.translatedText.isEmpty() })
                it.copy(translation=null) else it
        }
        val ctx=currentCoroutineContext()
        val (attached, eraseSnapshot) = if (precomputedSnapshot != null) {
            bubbles to precomputedSnapshot
        } else {
            val payloadStr = precomputedBubbleRects ?: PageTranslationCodec.bubbleRects(bubbles)
            eraseSession.restoreForRender(pageIndex, payloadStr, bubbles, original) {
                ctx.ensureActive()
            }
        }
        val out = renderPage(pageIndex, original, attached, mode, cfg, det, complete=true, eraseSnapshot=eraseSnapshot)
        if(sig != baseSig(pageIndex) || gen != renderGeneration || previousPayload!=payloadOf(pageIndex)) {out.recycle();return}
        renderLru.put(renderKey(pageIndex, mode, sig,payload), out)
        renderLru.remove(partialKey(pageIndex, sig))
        currentVisualByPage[pageIndex] = mode
    }

    // ========== 三态切换 ==========

    /** 译文页（含部分完成）循环三态；仅 OCR 页在 PLAIN 与 ORIGINAL 之间切换。没有 OCR 载荷的页忽略。 */
    fun cycleVisual(pageIndex: Int) {
        val state = stateOf(pageIndex)
        val order = if (ImportedPageTranslation.hasTranslatedOverlay(state) && !isOcrOnlyMode()) {
            listOf(
                TranslationCacheManager.OverlayMode.PLAIN,
                TranslationCacheManager.OverlayMode.ORIGINAL,
                TranslationCacheManager.OverlayMode.TRANSLATED,
            )
        } else if (hasOcr(pageIndex)) {
            listOf(
                TranslationCacheManager.OverlayMode.PLAIN,
                TranslationCacheManager.OverlayMode.ORIGINAL,
            )
        } else return
        val cur = order.indexOf(currentVisual(pageIndex)).let { if (it < 0) 0 else it }
        val next = order[(cur + 1) % order.size]
        currentVisualByPage[pageIndex] = next
        version.value += 1
        onPageVisual(pageIndex)
        if (isWebtoonActive() && next != TranslationCacheManager.OverlayMode.PLAIN && webtoonCachedBitmap(pageIndex) == null) {
            prewarmWebtoon(pageIndex)
        }
    }

    /** 当前页显示态（成功/部分完成页默认译文，其余有 OCR 默认原文，否则原图）。 */
    fun currentVisual(pageIndex: Int): TranslationCacheManager.OverlayMode =
        currentVisualByPage[pageIndex]?.let { stored ->
            if (isOcrOnlyMode() && stored == TranslationCacheManager.OverlayMode.TRANSLATED) {
                TranslationCacheManager.OverlayMode.ORIGINAL
            } else stored
        } ?: when {
            ImportedPageTranslation.hasTranslatedOverlay(stateOf(pageIndex)) && !isOcrOnlyMode() ->
                TranslationCacheManager.OverlayMode.TRANSLATED
            hasOcr(pageIndex) -> TranslationCacheManager.OverlayMode.ORIGINAL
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

    private fun putWebtoonPartial(page: Int, targetWidth: Int, sig: String, bitmap: Bitmap) {
        synchronized(webtoonPartialLock) {
            webtoonPartial = WebtoonPartialEntry(page, targetWidth, sig, bitmap)
        }
    }

    private fun clearWebtoonPartial(page: Int? = null) {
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

    private suspend fun renderWebtoonPartialBitmap(
        pageIndex: Int,
        fullSource: Bitmap,
        bubbles: List<TranslatedBubble>,
        cfg: TranslationCacheManager.OverlayConfig,
        det: DetEngine,
        partialSnapshot: com.moe.starflow.manga.render.erase.PersistedEraseSnapshot?,
    ): Bitmap? {
        val loader = loadWebtoon ?: return null
        val target = webtoonTargetWidth()
        if (target <= 0 || fullSource.isRecycled) return null
        val src = loader(pageIndex) ?: return null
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
    fun webtoonCachedBitmap(pageIndex: Int): Bitmap? {
        val target = webtoonTargetWidth()
        if (target <= 0) return null
        val sig = baseSig(pageIndex)
        if (stateOf(pageIndex) == ImportedPageTranslation.STATE_TRANSLATING &&
            !isOcrOnlyMode() &&
            currentVisualByPage[pageIndex] != TranslationCacheManager.OverlayMode.PLAIN
        ) {
            val partial = synchronized(webtoonPartialLock) { webtoonPartial }
            if (partial != null && partial.page == pageIndex && partial.targetWidth == target && partial.sig == sig) {
                return partial.bitmap
            }
        }
        val overlayMode = webtoonOverlayModeFor(pageIndex) ?: return null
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
     * Webtoon 模式下刚落库的一页立即渲染写入 [webtoonLru]（复用已在内存中的全尺寸原图，避免二次重解码），
     * 并把该页单页显示态重置为刚产出的 [mode]（与分页 `renderInto` 一致：重翻后自动回到译文/原文态）。
     */
    private suspend fun renderWebtoonInto(
        pageIndex: Int,
        bubbles: List<TranslatedBubble>,
        mode: TranslationCacheManager.OverlayMode,
        fullSource: Bitmap?,
        cfg: TranslationCacheManager.OverlayConfig,
        det: DetEngine = lastDet,
        payload: RenderPayload? = payloadOf(pageIndex),
        precomputedSnapshot: com.moe.starflow.manga.render.erase.PersistedEraseSnapshot? = null,
        precomputedBubbleRects: String? = null,
    ) {
        currentVisualByPage[pageIndex] = mode
        if (!shouldPrewarmWebtoonPage(pageIndex)) return
        if (bubbles.isEmpty()) return
        val target = webtoonTargetWidth()
        if (target <= 0) return
        val loader = loadWebtoon ?: return
        val widthOf = originalWidthOf ?: { 0 }
        val gen = renderGeneration
        val sig = baseSig(pageIndex)
        val key = webtoonKey(pageIndex, mode, sig, target, payload)
        // 新译文/新擦除快照写入时不短路跳过（与 renderInto 一致），避免同页重翻后沿用旧擦除结果的过期译图
        val src = loader(pageIndex) ?: return
        val fullW = fullSource?.width?.takeIf { it > 0 } ?: widthOf(pageIndex)
        val scale = if (fullW > 0) src.width.toFloat() / fullW else 1f
        val scaled = if (scale != 1f && scale > 0f) bubbles.map { it.scaledBy(scale) } else bubbles
        val ctx = currentCoroutineContext()
        var ownClean: Bitmap? = null
        val out = try {
            val source = if (mode == TranslationCacheManager.OverlayMode.ORIGINAL) {
                null
            } else if (fullSource != null && !fullSource.isRecycled) {
                fullSource
            } else if (precomputedSnapshot != null || eraseSession.hasSnapshot(pageIndex)) {
                ownClean = loadFull(pageIndex)
                ownClean
            } else {
                null
            }
            val (attached, eraseSnapshot) = if (source != null && precomputedSnapshot != null) {
                bubbles to precomputedSnapshot
            } else {
                val payloadStr = precomputedBubbleRects ?: rows.value[pageIndex]?.bubbleRects ?: PageTranslationCodec.bubbleRects(bubbles)
                val restored = source?.let {
                    eraseSession.restoreForRender(pageIndex, payloadStr, bubbles, it) { ctx.ensureActive() }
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
        if (gen != renderGeneration || sig != baseSig(pageIndex) || payload != payloadOf(pageIndex) || target != webtoonTargetWidth()) {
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
    fun prewarmWebtoon(center: Int, radius: Int = WEBTOON_PREWARM_RADIUS) {
        webtoonPrewarmJob?.cancel()
        val total = pageCount()
        if (total <= 0) return
        // 渲染宽度 = 当前列表宽。0 = 还没布局，等布局后的那次预热。
        val target = webtoonTargetWidth()
        if (target <= 0) return

        val from = (center - radius).coerceAtLeast(0)
        val to = (center + radius).coerceAtMost(total - 1)
        val candidates = LinkedHashSet<Int>()
        if (center in 0 until total) candidates.add(center)
        for (p in visiblePagesProvider()) {
            if (p in 0 until total) candidates.add(p)
        }
        for (p in from..to) candidates.add(p)
        val pending = candidates.mapNotNull { p ->
            val overlayMode = webtoonOverlayModeFor(p) ?: return@mapNotNull null
            if (webtoonLru.get(webtoonKey(p, overlayMode, baseSig(p), target, payloadOf(p))) != null) return@mapNotNull null
            p to overlayMode
        }
        if (pending.isEmpty()) return

        webtoonPrewarmJob = scope.launch(Dispatchers.IO) {
            val gen = renderGeneration
            val cfg = cacheManager.getOverlayConfig(appPrefs)
            val loader = loadWebtoon ?: return@launch
            val widthOf = originalWidthOf ?: { 0 }
            for ((p, overlayMode) in pending) {
                if (!isActive) break
                val row = rows.value[p] ?: continue
                val payload = RenderPayload.from(row)
                val sig = baseSig(p)
                val bubbles = if (overlayMode == TranslationCacheManager.OverlayMode.ORIGINAL) {
                    PageTranslationCodec.fromOcrRow(row, cfg.fontSize, cfg.bgColor)
                } else {
                    PageTranslationCodec.fromRow(row, cfg.fontSize, cfg.bgColor)
                } ?: continue
                // 按列表宽精确缩放解码（防超长页 OOM），再把「原图空间」的气泡坐标等比缩到上屏图
                val src = loader(p) ?: continue
                val fullW = widthOf(p)
                val scale = if (fullW > 0) src.width.toFloat() / fullW else 1f
                val scaled = if (scale != 1f && scale > 0f) bubbles.map { it.scaledBy(scale) } else bubbles
                // ⚠️ **不用超分底图**：Webtoon 页是**按列表宽精确缩放**的（超长条防 OOM），
                //    而超分产物是"原图精确 2x"，拿它当底图要重算一套缩放倍率，
                //    且 Webtoon 右下角不开放超分按钮（用户口径）。
                // Rebind against the original pixels, then map once into the sampled list base.
                // Cold caches keep the bounded legacy display path and never load a full page for erasure.
                var clean: Bitmap? = null
                val out = try {
                    clean = if (overlayMode != TranslationCacheManager.OverlayMode.ORIGINAL && eraseSession.hasSnapshot(p)) {
                        loadFull(p)
                    } else null
                    val source = clean
                    val ctx = currentCoroutineContext()
                    val restored = source?.let {
                        eraseSession.restoreForRender(p, row.bubbleRects, bubbles, it) { ctx.ensureActive() }
                    }
                    val attached = restored?.first
                    val eraseSnapshot = restored?.second
                    val outScale = webtoonSafeRenderScale(src.width, src.height, target)
                    if (source != null && eraseSnapshot != null && eraseSnapshot.eraseMode != 0) {
                        val baseScale = src.width.toFloat() / source.width
                        renderBubbles(
                            original = source, bubbles = attached ?: bubbles, mode = overlayMode, cfg = cfg,
                            base = ReaderSuperResolution.SrBase(src, baseScale, "webtoon"),
                            det = lastDet, renderScale = baseScale * outScale, complete = true,
                            check = { ctx.ensureActive() }, preserveBaseSize = outScale <= 1.05f, eraseSnapshot = eraseSnapshot
                        )
                    } else renderBubbles(
                        original = src, bubbles = scaled,
                        mode = overlayMode, cfg = cfg, base = null,
                        det = lastDet, renderScale = outScale,
                    )
                } catch (oom: OutOfMemoryError) {
                    LogCollector.e(TAG, "prewarmWebtoon 内存不足 page=$p", oom)
                    trimMemoryCaches()
                    break
                } finally { clean?.recycle() }
                // 代次变了 = 渲染期间替换表被改过 → 这张是旧规则的，写进去会被预热的
                // 「webtoonLru.get(p) == null」过滤永久跳过（规则再也生效不了）
                if (gen != renderGeneration || sig != baseSig(p) || payload != payloadOf(p) || target != webtoonTargetWidth()) {
                    out.recycle()
                    LogCollector.d(TAG, "prewarmWebtoon: 渲染代次、底图、宽度或载荷已变，丢弃旧译图 page=$p")
                    break
                }
                webtoonLru.put(webtoonKey(p, overlayMode, sig, target, payload), out)
                withContext(Dispatchers.Main) { onPageVisual(p) }
            }
        }
    }

    /** 低内存或 OOM 兜底时释放可再生内存缓存（保留磁盘快照与翻译记录）。 */
    fun trimMemoryCaches() {
        renderLru.evictAll()
        webtoonLru.evictAll()
        clearWebtoonPartial()
        eraseSession.clearRamCaches()
    }

    /** 分页模式下后台预热单个已译（含部分完成）邻页，使翻页直接命中 renderLru。 */
    suspend fun prewarmPage(pageIndex: Int) {
        if (!sourcePageAvailable(pageIndex)) return
        if (!ImportedPageTranslation.hasTranslatedOverlay(stateOf(pageIndex))) return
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
    fun clearWebtoonCache() {
        webtoonPrewarmJob?.cancel()
        webtoonPrewarmJob = null
        webtoonLru.evictAll()
        clearWebtoonPartial()
    }

    // ========== UI 回调（由 Activity 注入） ==========

    /** 页面显示需要刷新（三态切换 / 批量变化）。主线程写、应用级任务读 → @Volatile。 */
    @Volatile var onVisual: () -> Unit = {}

    /** 指定页显示需要刷新（单页翻译完成 / 删除 / Webtoon 预热命中）。默认回落 [onVisual]。 */
    @Volatile var onPageVisual: (Int) -> Unit = { onVisual() }

    /** 翻译阶段变化（检测中/翻译中/完成/失败/队列耗尽）。同上。 */
    @Volatile var onPhase: (ReaderTranslatePhase, String?) -> Unit = { _, _ -> }

    /** 批量/增量请求超过 12s 未返回时节流弹出慢响应提示（10s 内最多提示一次，避免多并发同时刷屏）。 */
    private val lastSlowApiNoticeElapsedMs = java.util.concurrent.atomic.AtomicLong(0L)

    private fun notifySlowApiIfNeeded(label: String, msg: String) {
        if (msg.isBlank()) return
        LogCollector.w(TAG, "$label 接口慢响应：$msg")
        if (!uiAttached) return
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = lastSlowApiNoticeElapsedMs.get()
        if (now - prev >= 10_000L && lastSlowApiNoticeElapsedMs.compareAndSet(prev, now)) {
            AppNotice.show(context, msg, AppNotice.Style.INFO)
        }
    }

    /**
     * **超分提示**（失败原因 / 进度 / 完成）：宿主负责呈现。
     *
     * ⚠️ 用户口径：「超分的提示信息应该也用 app 系统提示，不要用手机底部 Toast」——
     * 阅读器宿主把它接到 `TranslationStatusOverlay`（app 内的状态浮层），
     * 拿不到悬浮窗权限 / 浮层被关时才退回 Toast。
     * ⚠️ 控制器**不直接碰 UI**（与 `onPhase`/`onVisual` 同一约定），否则后台章节任务
     * 会往已销毁的 Activity 上贴东西。
     *
     * @param isError true = 失败原因（浮层用红色、可点复制，方便用户把原文发出来）
     * ⚠️ `@Volatile` 与 [onVisual] / [onPhase] 同理：主线程写（宿主注入）、
     * `unbindUi()` 也可能在 hub 的 IO 收集协程里调 → 没有 happens-before 的话超分任务
     * 可能读到旧 lambda，仍然调用已销毁 Activity 的回调。
     */
    @Volatile
    var onSrNotice: (text: String, isError: Boolean) -> Unit = { _, _ -> }

    /**
     * **超分「进行中」的开合**（`running = true` 起、`false` 收）：宿主负责呈现成一条
     * **与别的提示并存**的常驻芯片（`AppNotice.showRunning` / `clearRunning`）。
     *
     * ⚠️ 与 [onSrNotice]（结果类）**刻意分开**：结果那条要能顶掉旧的、还要会自己消失，
     * 而进行中这条必须**和「翻译中…」并排**（用户口径 2026-10：「超分执行的时候也要有提示信息，
     * 而且会和翻译中一起出现」）。合成一个回调的话，宿主只能二选一：要么把「翻译中…」顶掉，
     * 要么让进行中那条永远挂着。
     *
     * 落点在 [ReaderSuperResolution] 与 [maybeStartAutoSr] 两处（手动按钮 + 自动/批量），
     * 由 [ReaderSuperResolution] 保证 **true/false 严格成对** —— 超分失败、抛异常、协程被取消
     * 都必须收到 `false`，否则那条芯片会一直挂在屏幕上。
     *
     * @param page 第几页（0 基）。整章批量时**每页都会发一对**，宿主按页记账才不会互相覆盖。
     */
    @Volatile
    var onSrProgress: (page: Int, running: Boolean) -> Unit = { _, _ -> }

    // ========== 私有：写记录 ==========

    private suspend fun upsertState(pageIndex: Int, state: Int) {
        if (state == ImportedPageTranslation.STATE_IDLE) eraseSession.invalidate(pageIndex)
        if (!sourcePageAvailable(pageIndex)) return
        val old = rows.value[pageIndex]
        val row = ImportedPageTranslation(
            mangaId = manga.id, pageIndex = pageIndex, state = state,
            sourceText = old?.sourceText, translatedText = old?.translatedText,
            bubbleRects = old?.bubbleRects, failCode = old?.failCode,
            failMessage = old?.failMessage, updatedAtMs = System.currentTimeMillis(),
            mangaKey = mangaKey,
            // ⚠️ 这三列也必须带上：行主键是 (mangaId, pageIndex) 且 REPLACE 写入，
            // 漏掉就等于「任何一次状态流转（翻译中 / 退回未翻译）都清空翻译器与语言元数据」，
            // 详情面板那行会变空且不可恢复（fail() 的注释同样依赖这一点）
            translatorName = old?.translatorName, sourceLang = old?.sourceLang, targetLang = old?.targetLang,
            ocrModel = old?.ocrModel,
        )
        // ⚠️ 用 update{} 而非 `rows.value = rows.value + x`：
        // 后者是「读-改-写」，与取消清理协程并发时会丢更新。
        rows.update { it + (pageIndex to row) }
        dao.upsert(row)
        version.value += 1
    }

    private suspend fun fail(
        pageIndex: Int,
        code: String,
        message: String,
        preserveGeometry: Boolean = false,
    ) {
        if (!preserveGeometry) {
            eraseSession.invalidate(pageIndex)
        }
        if (!sourcePageAvailable(pageIndex)) return
        // ⚠️ **每次失败都记日志**：以前 fail() 只写库不记日志 —— 页被标失败后队列会**跳过**它
        // （队列只翻 IDLE），表现就是"自动/增量都没反应、日志里什么都没有"（cbz 那个问题）。
        LogCollector.w(TAG, "页失败 page=$pageIndex code=$code msg=$message")
        val old = rows.value[pageIndex]
        val row = ImportedPageTranslation(
            mangaId = manga.id, pageIndex = pageIndex, state = ImportedPageTranslation.STATE_FAILED,
            // ⚠️ 必须保留上一次成功的译文载荷：行主键是 (mangaId, pageIndex) 且用 REPLACE 写入，
            // 若不带上这些字段，**重翻一次失败就会把已有译文整行抹掉**（用户之前花过 API 额度的结果
            // 不可恢复）。upsertState 一直是有意保留的，fail 必须与之一致。
            sourceText = old?.sourceText, translatedText = old?.translatedText,
            bubbleRects = old?.bubbleRects,
            failCode = code, failMessage = message, updatedAtMs = System.currentTimeMillis(),
            mangaKey = mangaKey,
            translatorName = old?.translatorName, sourceLang = old?.sourceLang, targetLang = old?.targetLang,
            ocrModel = old?.ocrModel,
        )
        // ⚠️ 必须 upsert 局部变量 row，不能写 `dao.upsert(rows.value.getValue(pageIndex))`：
        // 并发写入下 rows.value 可能已被别的协程换成不含本页的新 map → NoSuchElementException 崩溃。
        rows.update { it + (pageIndex to row) }
        dao.upsert(row)
        version.value += 1
    }

    private fun buildPartialFailMessage(okCount: Int, totalCount: Int, sampleError: String?): String {
        val failCount = (totalCount - okCount).coerceAtLeast(1)
        val reason = sampleError?.trim()?.takeIf { it.isNotEmpty() }?.take(140)
        return if (reason != null) {
            context.getString(R.string.reader_partial_fail_msg_with_reason, okCount, totalCount, failCount, reason)
        } else {
            context.getString(R.string.reader_partial_fail_msg, okCount, totalCount, failCount)
        }
    }

    private fun regionsToFailedBubbles(regions: List<BubbleRegion>): List<TranslatedBubble> =
        regions.mapNotNull { b ->
            val clean = b.texts.map { TranslateUtils.cleanOcrText(it) }
                .filter { it.isNotBlank() }.joinToString("")
            if (clean.isBlank()) return@mapNotNull null
            TranslatedBubble(
                rect = b.rect,
                originalText = clean,
                translatedText = "",
                backgroundColor = Color.TRANSPARENT,
                fontSize = b.fontSize,
                direction = b.direction,
                angle = b.angle,
                centerX = b.centerX,
                centerY = b.centerY,
                originalGeometry = b.originalGeometry,
                balloonRect = b.balloonRect,
                failed = true,
            )
        }

    /** 取消在途翻译或异常重启恢复时，按已有载荷推导最准确的持久态，避免抹掉部分译文或把失败页误退回 OCR 触发自动重试。 */
    private fun restoredStateForRow(old: ImportedPageTranslation?): Int {
        if (old == null) return ImportedPageTranslation.STATE_IDLE
        if (!old.sourceText.isNullOrBlank() && !old.bubbleRects.isNullOrBlank()) {
            val decoded = PageTranslationCodec.fromOcrRow(
                old, appPrefs.getFloat("Manga_Font_Size", 16f), Color.TRANSPARENT
            ).orEmpty()
            val hasTranslated = decoded.any { !it.failed && it.translatedText.isNotBlank() }
            val hasFailed = decoded.any { it.failed || it.translatedText.isBlank() }
            return when {
                hasTranslated && hasFailed -> ImportedPageTranslation.STATE_PARTIAL
                hasTranslated -> ImportedPageTranslation.STATE_SUCCESS
                !old.failCode.isNullOrBlank() -> ImportedPageTranslation.STATE_FAILED
                else -> ImportedPageTranslation.STATE_OCR
            }
        }
        if (!old.translatedText.isNullOrBlank()) return ImportedPageTranslation.STATE_SUCCESS
        if (!old.failCode.isNullOrBlank()) return ImportedPageTranslation.STATE_FAILED
        return ImportedPageTranslation.STATE_IDLE
    }

    private fun restoredStateOnCancel(pageIndex: Int): Int = restoredStateForRow(rows.value[pageIndex])

    /**
     * 0 气泡成功但 OCR 已完成时落库为 STATE_FAILED 并保留完整 OCR 坐标与原文，
     * 用户再次点击重试时可选择「跳过 OCR 直接重翻」。
     */
    private suspend fun failPreservingOcr(
        pageIndex: Int,
        code: String,
        message: String,
        failedBubbles: List<TranslatedBubble>,
        srcLang: String? = null,
        tgtLang: String? = null,
        source: Bitmap? = null,
        eraseEpoch: Long? = null,
    ) {
        if (failedBubbles.isEmpty()) {
            fail(pageIndex, code, message)
            return
        }
        if (!sourcePageAvailable(pageIndex)) return
        LogCollector.w(TAG, "页失败(已保留 ${failedBubbles.size} 个 OCR 气泡) page=$pageIndex code=$code msg=$message")
        val normalized = failedBubbles.map { it.copy(translatedText = "", failed = true) }
        val sourceText = PageTranslationCodec.sourceText(normalized)
        val bubbleRects = PageTranslationCodec.bubbleRects(normalized)
        if (source != null && !source.isRecycled && eraseEpoch != null) {
            runCatching { eraseSession.commit(pageIndex, bubbleRects, normalized, source, eraseEpoch) }
        }
        val old = rows.value[pageIndex]
        val row = ImportedPageTranslation(
            mangaId = manga.id,
            pageIndex = pageIndex,
            state = ImportedPageTranslation.STATE_FAILED,
            sourceText = sourceText,
            translatedText = null,
            bubbleRects = bubbleRects,
            failCode = code,
            failMessage = message,
            updatedAtMs = System.currentTimeMillis(),
            mangaKey = mangaKey,
            translatorName = old?.translatorName,
            sourceLang = srcLang ?: old?.sourceLang,
            targetLang = tgtLang ?: old?.targetLang,
            ocrModel = old?.ocrModel,
        )
        rows.update { it + (pageIndex to row) }
        dao.upsert(row)
        version.value += 1
    }

    /**
     * STATE_PARTIAL 页面仅补翻失败气泡却再次全部失败时，绝不降级抹掉原有已成功的译文，
     * 而是保留 STATE_PARTIAL 并更新最新失败说明。
     */
    private suspend fun preservePartialOnRetryFailure(
        pageIndex: Int,
        prep: PreparedPage,
        code: String,
        errMsg: String,
    ) {
        if (!sourcePageAvailable(pageIndex)) return
        val stillFailed = regionsToFailedBubbles(prep.bubbles)
        val allBubbles = prep.mergeWithPreserved(stillFailed)
        val okCount = allBubbles.count { !it.failed && it.translatedText.isNotBlank() }
        if (okCount <= 0) {
            fail(pageIndex, code, errMsg)
            return
        }
        val msg = buildPartialFailMessage(okCount, allBubbles.size, errMsg)
        LogCollector.w(TAG, "部分页重试仍失败(已保留 $okCount/${allBubbles.size} 泡) page=$pageIndex code=$code msg=$errMsg")
        val old = rows.value[pageIndex]
        val row = ImportedPageTranslation(
            mangaId = manga.id,
            pageIndex = pageIndex,
            state = ImportedPageTranslation.STATE_PARTIAL,
            sourceText = PageTranslationCodec.sourceText(allBubbles),
            translatedText = PageTranslationCodec.translatedText(allBubbles),
            bubbleRects = PageTranslationCodec.bubbleRects(allBubbles),
            failCode = "PARTIAL_FAILURE",
            failMessage = msg,
            updatedAtMs = System.currentTimeMillis(),
            mangaKey = mangaKey,
            translatorName = old?.translatorName,
            sourceLang = prep.srcLang,
            targetLang = prep.tgtLang,
            ocrModel = old?.ocrModel ?: prep.ocr.name,
        )
        rows.update { it + (pageIndex to row) }
        dao.upsert(row)
        version.value += 1
        onPageVisual(pageIndex)
    }
}
