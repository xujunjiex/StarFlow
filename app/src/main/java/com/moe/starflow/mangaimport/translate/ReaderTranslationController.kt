package com.moe.starflow.mangaimport.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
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
import com.moe.starflow.manga.render.erase.PersistedEraseSnapshot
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
import com.moe.starflow.translate.ImageTranslationPayload
import com.moe.starflow.translate.ImageTranslatorFactory
import com.moe.starflow.translate.TranslationPicAPI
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import translationapi.TranslatorFactory
import java.util.LinkedList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
 * 阅读器翻译编排器：每页记录（Room）+ **三种翻译模式**；渲染/Webtoon 缓存、两阶段批量与
 * 文本缓存分别委托同包的 [ReaderRenderPipeline]、[ReaderBatchPhases]、[ReaderTextCacheSupport]。
 *
 * 三种模式（[MODE_MANUAL] / [MODE_AUTO] / [MODE_AHEAD]）共用同一个**串行队列引擎**，只有窗口大小不同：
 * - 自动 = 窗口 1 页（只翻当前页）
 * - 增量 = 窗口 N 页（当前页 + 往后 N 页）
 *
 * 队列每轮都**重新读取当前页**并重算窗口，因此翻页不需要重启队列；正在翻译的那页不会被重复挑中，
 * 也不会被打断（翻完当前页才进下一轮）。
 */
class ReaderTranslationController(
    private val context: Context,
    private val manga: ImportedManga,
    private val scope: CoroutineScope,
) {

    /** Exact immutable content identity; status/timestamps do not change displayed paragraphs. */
    internal data class RenderPayload(val source:String?,val translation:String?,val regions:String?) {
        companion object {
            fun from(row:ImportedPageTranslation)=RenderPayload(row.sourceText,row.translatedText,row.bubbleRects)
            fun from(bubbles:List<TranslatedBubble>)=RenderPayload(PageTranslationCodec.sourceText(bubbles),
                PageTranslationCodec.translatedText(bubbles),PageTranslationCodec.bubbleRects(bubbles))
        }
    }

    companion object {
        private const val TAG = "ReaderTranslate"

        /** Webtoon 预热半径：当前页 ± [WEBTOON_PREWARM_RADIUS] 页。 */
        const val WEBTOON_PREWARM_RADIUS = 2

        const val MODE_MANUAL = 0
        const val MODE_AUTO = 1
        const val MODE_AHEAD = 2

        /** 队列每轮之间的等待下限，避免窗口内无活时死循环空转。 */
        private const val QUEUE_IDLE_TICK_MS = 200L

        private const val OCR_LOCK_POLL_MS = 50L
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
        LogCollector.d(TAG, "渲染参数已变更 → 作废已渲染译图（代次 ${renderPipeline.currentRenderGeneration}）")
        return true
    }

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
        invalidateRenders()
        LogCollector.d(
            TAG,
            "译文替换表已变更 → 作废已渲染译图（代次 ${renderPipeline.currentRenderGeneration}），等待重渲染",
        )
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
        renderPipeline.invalidateRenders()
        LogCollector.d(
            TAG,
            "渲染参数已变更 → 作废已渲染译图（代次 ${renderPipeline.currentRenderGeneration}）",
        )
    }

    /** Captured physical library, kind and UUID. Titles do not affect processing identity. */
    private val mangaKey: String = manga.translationKey

    private val superResolution: ReaderSuperResolution = ReaderSuperResolution(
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

    private fun evictPageRenders(pageIndex: Int) = renderPipeline.evictPageRenders(pageIndex)

    private suspend fun evictAllRendersForChapter() = renderPipeline.evictAllRendersForChapter()

    private suspend fun onSrBaseChanged(pageIndex: Int) {
        renderPipeline.evictPageRenders(pageIndex)
        renderPipeline.clearWebtoonCache()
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
     * 阅读器关闭：解除 UI 绑定，**保留后台章节任务**。
     *
     * ⚠️ 必须把 [loadFull] 换回自持数据源、把 UI 回调清空：不然后台任务会继续调用
     * 已销毁 Activity 的页图加载器与状态浮层（泄漏 + 往桌面贴芯片）。
     */
    fun unbindUi() {
        val lastChapters = runCatching { chaptersProvider() }.getOrDefault(emptyList())
        renderPipeline.cancelPageWork()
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

    /** 前台状态锁：保护 queueJob / manualJob / activeResetJob / pendingModeStartJob 与 translateMode 转换。 */
    private val foregroundLock = Any()
    private val foregroundGen = AtomicLong(0)
    private var activeResetJob: Job? = null
    private var pendingModeStartJob: Job? = null
    private val editMutex = Mutex()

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
        synchronized(foregroundLock) {
            if (translateMode.value == mode) return
            // 切模式时先让旧页面任务退出。只 cancel Job 会留下仍在执行的请求和旧页状态；
            // cancelEverything 同时置取消标志，锁由原任务的 finally 在 native 真正返回后释放。
            cancelEverything()
            val gen = foregroundGen.get()
            setPageModeBusy(mode != MODE_MANUAL)
            translateMode.value = mode
            version.update { it + 1 }
            if (mode == MODE_MANUAL) return
            val resetJob = activeResetJob
            if (resetJob == null) {
                restartQueue()
            } else {
                pendingModeStartJob = scope.launch {
                    resetJob.join()
                    synchronized(foregroundLock) {
                        if (foregroundGen.get() != gen || translateMode.value != mode) return@launch
                        restartQueue()
                    }
                }
            }
        }
    }

    /**
     * 翻译面板开合。
     * - 打开：**不再暂停/回退/隐藏进度**（面板只是设置界面，自动/增量继续跑）
     * - 关闭：不再强制取消并重启活跃队列；仅在模式非手动且队列未活跃时按需拉起
     */
    fun setPanelOpen(open: Boolean) {
        if (!open) resumeQueueIfIdle()
    }

    /** 仅在模式非手动且队列当前未活跃时按需拉起（面板关闭 / 回到前台 / 配置重建后用）。 */
    fun resumeQueueIfIdle() {
        synchronized(foregroundLock) {
            if (closed) return
            if (translateMode.value == MODE_MANUAL) return
            if (queueJob?.isActive == true) return
            if (pendingModeStartJob?.isActive == true) return
            setPageModeBusy(true)
            restartQueue()
        }
    }

    /**
     * 离开前台（`onStop`）：非配置变更一律中断前台自动翻译并回退手动；配置变更重建时保留模式与状态。
     *
     * @return true 表示确实中断了自动/增量模式或前台在途任务；配置变更或手动空闲时返回 false。
     */
    fun onReaderStopped(changingConfigurations: Boolean): Boolean {
        if (changingConfigurations) return false
        return pauseToManual()
    }

    /** @deprecated 使用 [onReaderStopped] / [pauseToManual]；保留兼容旧调用方。 */
    @Deprecated("Use onReaderStopped(changingConfigurations)")
    fun pauseForBackground() = onReaderStopped(changingConfigurations = false)

    /** @deprecated 使用 [resumeQueueIfIdle]；保留兼容旧调用方。 */
    @Deprecated("Use resumeQueueIfIdle")
    fun resumeFromBackground() = resumeQueueIfIdle()

    /**
     * 阅读器关闭时调用：停掉自动/增量队列与在途手动翻译、解除 UI 绑定
     * —— 但**保留章节批量任务**（那是应用级后台任务，用户明确要求它继续跑）。
     *
     * @param recreating 配置变更（旋转/重建）时为 true：停止前台在途任务但不回退手动模式，
     *   由重建后的阅读器继续当前模式。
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
        synchronized(foregroundLock) {
            cancelEverything()
            // 章节翻译和超分均由应用级宿主持有；关闭阅读器只解除 UI，通知栏继续提供控制。
            if (!recreating) translateMode.value = MODE_MANUAL
            setPageModeBusy(false)
            version.update { it + 1 }
        }
        unbindUi()
    }

    /** 彻底停掉（连章节批量任务一起）—— 换书 / 控制器被回收时用。 */
    suspend fun shutdownAndJoin() {
        closed = true
        val running = synchronized(foregroundLock) {
            listOfNotNull(queueJob, manualJob, pendingModeStartJob, activeResetJob)
        } + renderPipeline.inFlightJobs() + superResolution.cancelPageTasks()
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
        synchronized(foregroundLock) {
            cancelEverything()
            renderPipeline.clearAllPageState()
            chapterContextHistories.clear()
            cancelSrChapterJob()
            chapterRunner.shutdown()
            translateMode.value = MODE_MANUAL
            setPageModeBusy(false)
            version.update { it + 1 }
        }
        unbindUi()
        // ⚠️ 数据源自持的文件句柄要一起释放：PDF 的 `PdfRenderer` 占着一个 FD（有限资源），
        //    而控制器是**应用级缓存**（`ReaderTranslationHub`），不关就会随"开过的书"一路累积。
        //    放在 `unbindUi()` 之后：那里刚把 loadFull 换回 ownSource，先关再换就白关了。
        //    ⚠️ 只在**真创建过**时才关（见 [ownSourceCreated]）：直接 close() 会触发 lazy 初始化，
        //       对 PDF 等于"进程收尾时白解析整本 PDF 再立刻关掉"。
        if (ownSourceCreated) com.moe.starflow.library.LibrarySessions.release { ownSource.close() }
    }

    private fun isPageModeActive(): Boolean = synchronized(foregroundLock) {
        translateMode.value != MODE_MANUAL ||
            queueJob?.isActive == true ||
            manualJob?.isActive == true
    }

    /** 取消前台页面任务并回退手动；返回被取消的前台 Job（调用方可等待落定）。 */
    private fun cancelForegroundToManual(): List<Job> = synchronized(foregroundLock) {
        val jobs = cancelEverything()
        setPageModeBusy(false)
        if (translateMode.value != MODE_MANUAL) {
            translateMode.value = MODE_MANUAL
            version.update { it + 1 }
        }
        jobs
    }

    /**
     * 停止一切前台在途翻译并回退到手动模式。
     *
     * @return true 表示确实中断了自动/增量模式或前台在途任务；手动且空闲时返回 false。
     */
    fun pauseToManual(): Boolean = synchronized(foregroundLock) {
        val wasActive = isPageModeActive()
        cancelForegroundToManual()
        wasActive
    }

    /** 停止前台并等待旧任务真正退出（清除/删除译文前用，避免刚删又被在途写回）。 */
    private suspend fun pauseToManualAndAwait() {
        while (true) {
            val jobs = synchronized(foregroundLock) { cancelForegroundToManual() }
            for (job in jobs) job.join()
            val idle = synchronized(foregroundLock) {
                translateMode.value == MODE_MANUAL &&
                    queueJob?.isActive != true &&
                    manualJob?.isActive != true &&
                    pendingModeStartJob?.isActive != true &&
                    activeResetJob?.isActive != true
            }
            if (idle) return
        }
    }

    /**
     * 面板里修改了翻译相关参数：若自动/增量开启或前台有在途任务，统一中断并回退手动。
     *
     * @return true 表示发生了强制回退（调用方通过 AppNotice 提示用户）；手动空闲时静默返回 false。
     */
    fun pauseForTranslationParamChange(): Boolean = synchronized(foregroundLock) {
        if (!isPageModeActive()) return@synchronized false
        cancelForegroundToManual()
        true
    }

    /**
     * 翻页落定后调用。
     *
     * **若队列已跑完（窗口没活了）而模式仍是自动/增量，则重新启动** —— 窗口是跟着当前页滑动的，
     * 翻页后就有了新工作，不重启的话用户翻到新页会一直不翻。底部面板打开不影响它。
     *
     * ⚠️ **这里刻意不做任何超分动作**：翻页不等于要超分（见类注释里 2026-10-05 的用户口径），
     * 超分只跟「翻译时自动超分」开关 + 翻译模式 / 手动按钮 / 超分本章走。
     */
    fun onCurrentPageChanged() {
        synchronized(foregroundLock) {
            if (translateMode.value != MODE_MANUAL &&
                queueJob?.isActive != true &&
                pendingModeStartJob?.isActive != true
            ) {
                restartQueue()
            }
        }
    }

    private fun restartQueue() {
        synchronized(foregroundLock) {
            queueJob?.cancel()
            queueJob = null
            queuePage.value = -1
            if (translateMode.value == MODE_MANUAL) return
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
        synchronized(foregroundLock) {
            translateMode.value != MODE_MANUAL || manualJob?.isActive == true
        } -> BusySource.PAGE_MODE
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
            synchronized(foregroundLock) {
                cancelEverything()
                setPageModeBusy(false)
                translateMode.value = MODE_MANUAL
                version.update { it + 1 }
            }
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
            if (cancelled) resetTranslatingRowsAsync(foregroundGen.get())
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

    /** 该页是否正被章节批量任务占用（排队 / 在途）；占用期间禁止删除或清空该页。 */
    fun isPageOwnedByChapterJob(pageIndex: Int): Boolean =
        pageIndex in chapterRunner.runningOwnedPages() ||
            pageIndex in chapterRunner.inFlightPages()

    /** [from]..[to] 是否与任一活跃章节任务占用的页有交集。 */
    fun hasChapterJobOverlap(from: Int, to: Int): Boolean {
        if (from > to) return false
        val owned = chapterRunner.runningOwnedPages() + chapterRunner.inFlightPages()
        return owned.any { it in from..to }
    }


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

    /** 取出并移除该页的一次性重试策略（消费语义，调用后不得残留）。 */
    private fun takePageRetryPolicy(page: Int): PageRetryPolicy =
        pageRetryPolicies.remove(page) ?: PageRetryPolicy()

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
        pauseToManual()
        if (forceReOcr || !onlyFailedBubblesForPartial) {
            readerTextCache.clear()
        }
        val policy = PageRetryPolicy(
            forceReOcr = forceReOcr,
            onlyFailedBubbles = onlyFailedBubblesForPartial,
        )
        targets.forEach { pageRetryPolicies[it] = policy }
        // ⚠️⚠️ **必须把 cancelFlag 复位**（2026-09-28 定位到的致命 bug）：
        // `pauseToManual()` 内部的 `cancelEverything()` 会把队列取消标志置 true，而这个标志是**手动/增量队列**的取消信号；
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
     * 一次提交多章（整部漫画）批量翻译：只调用一次 [pauseToManual]（停前台自动并回退手动），随后按章节顺序逐章入队至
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
        pauseToManual()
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

    // ========== 两阶段 / 批量阶段（委托 ReaderBatchPhases） ==========

    private suspend fun cachedPreparedPage(
        page: Int,
        policy: PageRetryPolicy = PageRetryPolicy(),
    ): PreparedPage? = batchPhases.cachedPreparedPage(page, policy)

    private suspend fun showOcrOnlyPageSafely(page: Int, prep: PreparedPage): Boolean =
        batchPhases.showOcrOnlyPageSafely(page, prep)

    private suspend fun ocrPhase(page: Int, trackForegroundPage: Boolean = false): PreparedPage? =
        batchPhases.ocrPhase(page, trackForegroundPage)

    private suspend fun imagePhase(page: Int): PreparedPage? = batchPhases.imagePhase(page)

    private suspend fun translatePagesBatch(
        items: List<Pair<Int, PreparedPage>>,
        label: String,
        allowAutoSr: Boolean,
        externalTrace: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ): Map<Int, Boolean> = batchPhases.translatePagesBatch(items, label, allowAutoSr, externalTrace)

    private suspend fun translatePhase(
        page: Int,
        prep: PreparedPage,
        label: String = "章节",
        allowAutoSr: Boolean = false,
        externalTrace: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
        skipTextCache: Boolean = false,
    ): Boolean = batchPhases.translatePhase(page, prep, label, allowAutoSr, externalTrace, skipTextCache)

    private fun launchPreEraseAsync(
        page: Int,
        bitmap: Bitmap,
        ocrBubbles: List<BubbleRegion>,
        eraseMode: Int,
        bubbleModel: Boolean,
        traceRecorder: com.moe.starflow.telemetry.PipelineTraceRecorder? = null,
    ): Deferred<com.moe.starflow.manga.render.erase.PrecomputedErasePlan?>? =
        batchPhases.launchPreEraseAsync(page, bitmap, ocrBubbles, eraseMode, bubbleModel, traceRecorder)

    private fun startAutoSrAfterJob(
        page: Int,
        bitmap: Bitmap,
        prerequisite: Job?,
        onSrDone: ((startElapsed: Long, endElapsed: Long) -> Unit)? = null,
    ): Job? = batchPhases.startAutoSrAfterJob(page, bitmap, prerequisite, onSrDone)

    // ========== 删除翻译数据（面板「详情 → 删除」/「清除本章译文」） ==========

    /**
     * 删除**一页的翻译数据**（整行：原文/译文/气泡坐标/状态）。
     *
     * ⚠️ 三个缓存都要一起作废，否则删完页面上还挂着旧译图：分页 `renderLru`（三态各一份）、
     * 半成品 `PARTIAL`、Webtoon `webtoonLru`，以及内存里的三态记录。
     */
    suspend fun deletePage(pageIndex: Int): Boolean = editMutex.withLock {
        withContext(Dispatchers.IO) {
            if (isPageOwnedByChapterJob(pageIndex)) return@withContext false
            pauseToManualAndAwait()
            if (isPageOwnedByChapterJob(pageIndex)) return@withContext false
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
            version.update { it + 1 }
            withContext(Dispatchers.Main) { onPageVisual(pageIndex) }
            true
        }
    }

    /**
     * 清除一段页号的翻译数据（**清除本章译文**；`from`/`to` 都是全书页号，含两端）。
     * 返回真正删掉的行数。
     */
    suspend fun clearPageRange(from: Int, to: Int): Int = editMutex.withLock {
        withContext(Dispatchers.IO) {
            if (to < from) return@withContext 0
            if (hasChapterJobOverlap(from, to)) return@withContext 0
            pauseToManualAndAwait()
            if (hasChapterJobOverlap(from, to)) return@withContext 0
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
            version.update { it + 1 }
            withContext(Dispatchers.Main) { onVisual() }
            affected.size
        }
    }

    private fun evictPageCaches(pageIndex: Int) = renderPipeline.evictPageCaches(pageIndex)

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
        synchronized(foregroundLock) {
            queuePage.value = page
            val job = scope.launch(Dispatchers.IO) {
                runTranslate(page, fromQueue = false)
            }
            manualJob = job
            job.invokeOnCompletion {
                synchronized(foregroundLock) {
                    if (manualJob === job) {
                        manualJob = null
                        if (queuePage.value == page) queuePage.value = -1
                    }
                }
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
        synchronized(foregroundLock) {
            val job = scope.launch(Dispatchers.IO) {
                runTranslate(page, fromQueue = false)
            }
            manualJob = job
            job.invokeOnCompletion {
                synchronized(foregroundLock) {
                    if (manualJob === job) {
                        manualJob = null
                        if (queuePage.value == page) queuePage.value = -1
                    }
                }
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
    private fun cancelEverything(): List<Job> {
        synchronized(foregroundLock) {
            val gen = foregroundGen.incrementAndGet()
            pendingModeStartJob?.cancel()
            pendingModeStartJob = null
            activeResetJob?.cancel()
            activeResetJob = null
            // 只取消**阅读器前台**在途任务（手动/自动/增量）。章节批量任务有各自的标志，不受影响 ——
            // 以前这里是唯一把"共用取消标志"置 true 的地方，而章节页读的是同一个标志，
            // 于是"启动章节任务前先停队列"这一步会把整章打成"已取消"（见 ReaderCancelSignals）。
            readerCancel.cancelAll()
            setPageModeBusy(false)
            superResolution.cancelPageTasks()
            val oldQueueJob = queueJob
            val oldManualJob = manualJob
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
            val resetJob = resetTranslatingRowsAsync(gen)
            activeResetJob = resetJob
            return listOfNotNull(oldQueueJob, oldManualJob, resetJob)
        }
    }

    /**
     * 把当前仍标着「翻译中」的行退回「未翻译」。
     *
     * ⚠️ 待重置的页号必须**在这里（同步）抓下来**，不能在协程里再读 `rows.value`：
     * 那样会读到一个更晚的快照 —— 例如本章批量翻译刚开始、第一页已置 TRANSLATING，
     * 清理协程才执行，就会把**正在翻的那一页**打回未翻译（完成时又变 SUCCESS，
     * 但中途取消就会留下一条状态错乱的行）。
     * @return 清理协程（无残留行时为 null），供删除/清空前等待落定。
     */
    private fun resetTranslatingRowsAsync(gen: Long): Job? {
        // ⚠️ **排除章节任务在途的那几页**：`cancelEverything()` 在本章批量翻译开始时就会跑一次，
        // 而别的章此刻可能正翻着某一页 —— 不排除就会把人家在途的页打回「未翻译」
        // （面板闪一下、取消时还会留下状态错乱的行）。收尾事件发下来时 runner 已清空在途，
        // 所以"取消自己这一章"要清的那几页照旧会被清掉。
        val busy = chapterRunner.inFlightPages()
        val stale = rows.value
            .filterValues { it.state == ImportedPageTranslation.STATE_TRANSLATING && it.pageIndex !in busy }
            .keys.toList()
        if (stale.isEmpty()) return null
        return scope.launch(Dispatchers.IO) {
            // 取消 = 不存库、不算失败：把开始翻译时预写的 TRANSLATING 退回 IDLE，
            // 否则该页会永久卡在「翻译中」而再也翻不了。
            stale.forEach { page ->
                if (foregroundGen.get() != gen) return@launch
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
        version.update { it + 1 }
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
            renderPipeline.dropPartial(page)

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

            val outcome: ReaderTextCacheSupport.TranslateOutcome =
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
                renderPipeline.logBubbles(page, allBubbles, det, ocr)
                // 半成品不论是否上屏都要清：先取消在途 partialJob，防旧半成品在清完后回写覆盖
                renderPipeline.cancelPartialRender()
                renderPipeline.dropPartial(page)
                renderPipeline.clearWebtoonPartial(page)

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
                version.update { it + 1 }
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
                runCatching { renderPipeline.cancelPartialAndJoin() }
                renderPipeline.clearWebtoonPartial(page)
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
    ): ReaderTextCacheSupport.TranslateOutcome? {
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
                return ReaderTextCacheSupport.TranslateOutcome(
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
    ): ReaderTextCacheSupport.TranslateOutcome? {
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
        val scopeKey = textCacheSupport.textCacheScopeKey(srcLang, tgtLang, translator)
        val partition = textCacheSupport.partitionWithTextCache(bubbleRegions, scopeKey, skipCache = skipTextCache)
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
            return ReaderTextCacheSupport.TranslateOutcome(partition.mergeInReadingOrder(emptyList()), cacheOutcome)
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
                            renderPipeline.showPartial(page, partition.mergeInReadingOrder(partial), bitmap, det)
                        }
                    },
                    onPartialFailure = { partialFailures.record(it) },
                    requestMode = pageRequestMode,
                )
            }
            textCacheSupport.recordFreshTextCache(fresh, scopeKey)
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
                textCacheSupport.recordFreshTextCache(e.succeededBubbles, scopeKey)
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
        return ReaderTextCacheSupport.TranslateOutcome(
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
            renderPipeline.showPartial(page, bubbles, pageBitmap, det)
        }

        override suspend fun onBatchResult(bubbles: List<TranslatedBubble>) {
            if (bubbles.isEmpty()) return
            // 首批已出 → 后续进度就是第二批（管线回调不带批次，只能这样推）
            batchIndex = 2
            renderPipeline.showBatchPartial(page, bubbles, pageBitmap, det)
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
    private val textCacheSupport = ReaderTextCacheSupport(readerTextCache, context, customPrefs)

    private val eraseSession = ReaderEraseSession(ReaderEraseGeometryStore.directory(context,mangaKey))

    /**
     * 最近一次真正跑过的识别引擎 —— **只作兜底**。
     *
     * ⚠️ `visualBitmap`（渲染历史行：进阅读器看上一轮的译文、三态切回原文）手上没有"这一页
     * 是哪个引擎跑的"，只能拿最近一次的值。**渲染路径本身一律把 det/ocr 当参数传**
     * （见 `ReaderRenderPipeline.renderPage` / `ReaderBatchPhases`），否则并发下同一页会
     * "有时竖排有时横排"。
     */
    @Volatile private var lastDet: DetEngine = DetEngine.PP_OCR_V6
    @Volatile private var lastOcr: OcrEngine = OcrEngine.PPOcrV6

    // ========== 渲染（委托 ReaderRenderPipeline） ==========

    private val renderPipeline = ReaderRenderPipeline(context, scope, object : ReaderRenderPipeline.Host {
        override val mangaKey get() = this@ReaderTranslationController.mangaKey
        override val rows get() = this@ReaderTranslationController.rows
        override val cacheManager get() = this@ReaderTranslationController.cacheManager
        override val eraseSession get() = this@ReaderTranslationController.eraseSession
        override val superResolution get() = this@ReaderTranslationController.superResolution
        override val appPrefs get() = this@ReaderTranslationController.appPrefs
        override val customPrefs get() = this@ReaderTranslationController.customPrefs
        override val uiAttached get() = this@ReaderTranslationController.uiAttached
        override val lastDet get() = this@ReaderTranslationController.lastDet

        override fun isOcrOnlyMode() = this@ReaderTranslationController.isOcrOnlyMode()
        override fun isPageAvailable(page: Int) = sourcePageAvailable(page)
        override fun stateOf(page: Int) = this@ReaderTranslationController.stateOf(page)
        override fun hasOcr(page: Int) = this@ReaderTranslationController.hasOcr(page)
        override fun isWebtoonActive() = this@ReaderTranslationController.isWebtoonActive()
        override fun webtoonTargetWidth() = this@ReaderTranslationController.webtoonTargetWidth()
        override fun visiblePages(): List<Int> = visiblePagesProvider()
        override fun isPageVisibleOnScreen(page: Int) =
            this@ReaderTranslationController.isPageVisibleOnScreen(page)
        override fun shouldPrewarmWebtoonPage(page: Int) =
            this@ReaderTranslationController.shouldPrewarmWebtoonPage(page)
        override fun webtoonOverlayModeFor(page: Int) =
            this@ReaderTranslationController.webtoonOverlayModeFor(page)
        override fun loadFull(page: Int): Bitmap? = this@ReaderTranslationController.loadFull.invoke(page)
        override fun loadWebtoon(page: Int): Bitmap? =
            this@ReaderTranslationController.loadWebtoon?.invoke(page)
        override fun originalWidthOf(page: Int): Int =
            this@ReaderTranslationController.originalWidthOf?.invoke(page) ?: 0
        override fun displayWidth(): Int = displayWidthProvider()
        override fun pageCount(): Int = this@ReaderTranslationController.pageCount()

        override fun onVisualChanged(page: Int?) {
            if (page == null) onVisual() else onPageVisual(page)
        }

        override fun bumpVersion() {
            version.update { it + 1 }
        }
    })

    private val batchPhases = ReaderBatchPhases(context, scope, object : ReaderBatchPhases.Host {
        override val manga get() = this@ReaderTranslationController.manga
        override val mangaKey get() = this@ReaderTranslationController.mangaKey
        override val dao get() = this@ReaderTranslationController.dao
        override val rows get() = this@ReaderTranslationController.rows
        override val cacheManager get() = this@ReaderTranslationController.cacheManager
        override val eraseSession get() = this@ReaderTranslationController.eraseSession
        override val superResolution get() = this@ReaderTranslationController.superResolution
        override val appPrefs get() = this@ReaderTranslationController.appPrefs
        override val customPrefs get() = this@ReaderTranslationController.customPrefs
        override val foregroundOcrPages get() = this@ReaderTranslationController.foregroundOcrPages
        override val textCache get() = textCacheSupport
        override val lastDet get() = this@ReaderTranslationController.lastDet
        override val lastOcr get() = this@ReaderTranslationController.lastOcr
        override val uiAttached get() = this@ReaderTranslationController.uiAttached

        override fun currentPage() = currentPageProvider()
        override fun isWebtoonActive() = this@ReaderTranslationController.isWebtoonActive()
        override fun isPageVisibleOnScreen(page: Int) =
            this@ReaderTranslationController.isPageVisibleOnScreen(page)
        override fun isOcrOnlyMode() = this@ReaderTranslationController.isOcrOnlyMode()
        override fun isImageMode() = this@ReaderTranslationController.isImageMode()
        override fun imageTranslator(): TranslationPicAPI? = this@ReaderTranslationController.imageTranslator()
        override fun sourcePageAvailable(page: Int) = this@ReaderTranslationController.sourcePageAvailable(page)
        override fun loadFull(page: Int): Bitmap? = this@ReaderTranslationController.loadFull.invoke(page)
        override fun loadError(page: Int): String? = this@ReaderTranslationController.loadError.invoke(page)
        override fun chapterIndexForPage(page: Int) = this@ReaderTranslationController.chapterIndexForPage(page)
        override fun displayPageNumber(page: Int) = this@ReaderTranslationController.displayPageNumber(page)
        override fun contextHistoryForChapter(chapterIndex: Int): LinkedList<Pair<String, String>> =
            this@ReaderTranslationController.contextHistoryForChapter(chapterIndex)
        override fun traceMetaFor(pages: Collection<Int>, runKind: String) =
            this@ReaderTranslationController.traceMetaFor(pages, runKind)
        override fun takePageRetryPolicy(page: Int) =
            this@ReaderTranslationController.takePageRetryPolicy(page)
        override fun stateOf(page: Int) = this@ReaderTranslationController.stateOf(page)

        override fun bumpVersion() {
            version.update { it + 1 }
        }

        override fun notifySlowApiIfNeeded(label: String, msg: String) =
            this@ReaderTranslationController.notifySlowApiIfNeeded(label, msg)
        override fun onImageText(page: Int, text: String) =
            this@ReaderTranslationController.onImageText.invoke(page, text)
        override fun onVisual() = this@ReaderTranslationController.onVisual.invoke()
        override fun onPageVisual(page: Int) = this@ReaderTranslationController.onPageVisual.invoke(page)
        override fun evictPartialRender(page: Int) = renderPipeline.dropPartial(page)
        override fun clearWebtoonPartial(page: Int) = renderPipeline.clearWebtoonPartial(page)
        override fun payloadOf(page: Int): BatchRenderPayload? =
            renderPipeline.payloadOf(page)?.let { BatchRenderPayload(it.source, it.translation, it.regions) }

        override suspend fun upsertState(page: Int, state: Int) =
            this@ReaderTranslationController.upsertState(page, state)
        override suspend fun fail(page: Int, code: String, message: String, preserveGeometry: Boolean) =
            this@ReaderTranslationController.fail(page, code, message, preserveGeometry)
        override suspend fun preservePartialOnRetryFailure(
            page: Int,
            prep: PreparedPage,
            code: String,
            errMsg: String,
        ) = this@ReaderTranslationController.preservePartialOnRetryFailure(page, prep, code, errMsg)
        override fun restoredStateOnCancel(page: Int) =
            this@ReaderTranslationController.restoredStateOnCancel(page)

        override suspend fun renderPage(
            page: Int,
            bubbles: List<TranslatedBubble>,
            mode: TranslationCacheManager.OverlayMode,
            original: Bitmap,
            cfg: TranslationCacheManager.OverlayConfig,
            det: DetEngine,
            precomputedSnapshot: PersistedEraseSnapshot?,
            precomputedBubbleRects: String?,
            precomputedPayload: BatchRenderPayload?,
        ) {
            renderPipeline.renderInto(
                page, bubbles, mode, original, cfg, det,
                precomputedSnapshot, precomputedBubbleRects,
                precomputedPayload?.let { RenderPayload(it.source, it.translation, it.regions) },
            )
        }

        override suspend fun renderWebtoon(
            page: Int,
            bubbles: List<TranslatedBubble>,
            mode: TranslationCacheManager.OverlayMode,
            fullSource: Bitmap?,
            cfg: TranslationCacheManager.OverlayConfig,
            det: DetEngine,
            payload: BatchRenderPayload?,
            precomputedSnapshot: PersistedEraseSnapshot?,
            precomputedBubbleRects: String?,
        ) {
            renderPipeline.renderWebtoonInto(
                page, bubbles, mode, fullSource, cfg, det,
                payload?.let { RenderPayload(it.source, it.translation, it.regions) },
                precomputedSnapshot, precomputedBubbleRects,
            )
        }
    })

    private fun payloadOf(page: Int): RenderPayload? = renderPipeline.payloadOf(page)

    fun cachedDisplayBitmap(pageIndex: Int): Bitmap? = renderPipeline.cachedDisplayBitmap(pageIndex)

    suspend fun visualBitmap(pageIndex: Int, mode: TranslationCacheManager.OverlayMode): Bitmap? =
        renderPipeline.visualBitmap(pageIndex, mode)

    fun renderForExport(pageIndex: Int, exportBase: Bitmap? = null, check: () -> Unit = {}): Bitmap? =
        renderPipeline.renderForExport(pageIndex, exportBase, check)

    fun loadSrForExport(pageIndex: Int): Bitmap? = renderPipeline.loadSrForExport(pageIndex)

    internal fun cacheNotice(page: Int, total: Int, cache: CacheOutcome): String? =
        renderPipeline.cacheNotice(page, total, cache)

    private suspend fun renderInto(
        pageIndex: Int,
        bubbles: List<TranslatedBubble>,
        mode: TranslationCacheManager.OverlayMode,
        base: Bitmap,
        config: TranslationCacheManager.OverlayConfig,
        det: DetEngine,
        precomputedSnapshot: PersistedEraseSnapshot? = null,
        precomputedBubbleRects: String? = null,
        precomputedPayload: RenderPayload? = null,
    ) {
        renderPipeline.renderInto(
            pageIndex = pageIndex,
            bubbles = bubbles,
            mode = mode,
            original = base,
            cfg = config,
            det = det,
            precomputedSnapshot = precomputedSnapshot,
            precomputedBubbleRects = precomputedBubbleRects,
            precomputedPayload = precomputedPayload,
        )
    }

    fun cycleVisual(pageIndex: Int) = renderPipeline.cycleVisual(pageIndex)

    fun currentVisual(pageIndex: Int): TranslationCacheManager.OverlayMode =
        renderPipeline.currentVisual(pageIndex)

    private fun putWebtoonPartial(page: Int, targetWidth: Int, sig: String, bitmap: Bitmap) =
        renderPipeline.putWebtoonPartial(page, targetWidth, sig, bitmap)

    fun webtoonCachedBitmap(pageIndex: Int): Bitmap? = renderPipeline.webtoonCachedBitmap(pageIndex)

    private suspend fun renderWebtoonInto(
        pageIndex: Int,
        bubbles: List<TranslatedBubble>,
        mode: TranslationCacheManager.OverlayMode,
        fullSource: Bitmap?,
        cfg: TranslationCacheManager.OverlayConfig,
        det: DetEngine = lastDet,
        payload: RenderPayload? = payloadOf(pageIndex),
        precomputedSnapshot: PersistedEraseSnapshot? = null,
        precomputedBubbleRects: String? = null,
    ) {
        renderPipeline.renderWebtoonInto(
            pageIndex = pageIndex,
            bubbles = bubbles,
            mode = mode,
            fullSource = fullSource,
            cfg = cfg,
            det = det,
            payload = payload,
            precomputedSnapshot = precomputedSnapshot,
            precomputedBubbleRects = precomputedBubbleRects,
        )
    }

    fun prewarmWebtoon(center: Int, radius: Int = WEBTOON_PREWARM_RADIUS) =
        renderPipeline.prewarmWebtoon(center, radius)

    fun trimMemoryCaches() = renderPipeline.trimMemoryCaches()

    suspend fun prewarmPage(pageIndex: Int) = renderPipeline.prewarmPage(pageIndex)

    fun clearWebtoonCache() = renderPipeline.clearWebtoonCache()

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
        version.update { it + 1 }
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
        version.update { it + 1 }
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
        version.update { it + 1 }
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
        version.update { it + 1 }
        onPageVisual(pageIndex)
    }
}
