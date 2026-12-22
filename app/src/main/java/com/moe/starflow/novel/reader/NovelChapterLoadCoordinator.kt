package com.moe.starflow.novel.reader

import com.moe.starflow.data.NovelChapterStat
import com.moe.starflow.data.NovelFailureRow
import com.moe.starflow.novel.data.ImportedNovel
import com.moe.starflow.novel.model.NovelChapterMeta
import com.moe.starflow.novel.translate.NovelImageTranslation
import com.moe.starflow.novel.translate.NovelParagraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 章加载 / 重排 / 统计刷新的唯一状态所有者（A + B 组字段）。
 *
 * 以前这些字段散落在 `NovelReaderActivity`：加载序号、用户导航代次、带位锚点、目录统计缓存、
 * 三个在途 Job 各改各的，取消边界和"谁是最新结果"只能靠调用方自觉。现在全部收口到这里：
 * - 唯一持有 [book]/[chapterIndex]/[content]/[translations] 等状态，Activity 只读；
 * - [chapterLoadJob] / [repaginateJob] / [refreshTranslationsJob] 的创建、更新、取消只在这里；
 * - 真正读写库与 View 的细节都经窄回调 [Host] 注入，保持纯 JVM 可行为单测；
 * - 保留既有不变量：[loadToken] 过期丢弃、同章在途加载期间用户导航后按最新
 *   [pendingAnchor] 落位（H4）、`refreshTranslations` 单飞可取消（M7）、滚动模式不分页（H6）、
 *   `carryAnchor` 钉住逻辑位置且 `atLastPage` 钉实际落位页。
 */
class NovelChapterLoadCoordinator(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    companion object {
        /** 视口尺寸变化后的重排防抖（尺寸是连续事件）。 */
        const val REPAGINATE_DEBOUNCE_MS = 180L
    }

    /** 宿主提供的当前视口尺寸（px）。 */
    data class Viewport(val widthPx: Int, val heightPx: Int)

    /** 一次章节内容加载请求（由 [Host.loadContent] 转给仓库/解析器）。 */
    data class ChapterLoadRequest(
        val book: ImportedNovel,
        val chapterIndex: Int,
        val translations: Map<Int, String>,
        val displayMode: NovelDisplayMode,
        val style: NovelTextStyle,
        val widthPx: Int,
        val heightPx: Int,
        val anchor: NovelAnchor?,
        val imageTranslations: Map<Int, NovelImageTranslation>,
        val includeImages: Boolean,
        val paginate: Boolean,
    )

    /** 一次加载完成后的渲染结果；状态已经写入 coordinator，宿主只负责把它画上屏。 */
    data class ChapterRender(
        val content: ChapterContent,
        val style: NovelTextStyle,
        val scrollMode: Boolean,
        val anchor: NovelAnchor,
        val atLastPage: Boolean,
        val pagerBusy: Boolean,
        val page: Int,
        val pinned: NovelAnchor?,
        val scrollPosition: Int,
        val token: Int,
        val navigationGeneration: Long,
    )

    /**
     * 窄回调：数据读写经 suspend 函数，渲染/提示经无返回值回调。
     *
     * 宿主不得保留第二份字段副本；需要最新状态时读 coordinator 的只读属性。
     */
    interface Host {
        fun isScrollMode(): Boolean
        fun imagesEnabled(): Boolean
        fun displayMode(): NovelDisplayMode
        fun textStyle(): NovelTextStyle
        fun viewport(): Viewport
        fun isPagerBusy(): Boolean

        suspend fun loadTranslations(book: ImportedNovel, chapterIndex: Int): Map<Int, String>
        suspend fun loadImageTranslations(
            book: ImportedNovel,
            chapterIndex: Int,
        ): Map<Int, NovelImageTranslation>
        suspend fun loadContent(request: ChapterLoadRequest): ChapterContent
        suspend fun loadChapterStats(book: ImportedNovel): Map<Int, NovelChapterStat>
        suspend fun loadChapterFailures(book: ImportedNovel): Map<Int, List<NovelFailureRow>>
        suspend fun loadChapterTotal(
            book: ImportedNovel,
            chapterIndex: Int,
            includeImages: Boolean,
        ): Int
        suspend fun loadChapterChars(book: ImportedNovel, chapterIndex: Int): Int

        /** 换章请求入口：清掉上一章「刚翻完」高亮。 */
        fun onChapterSwitch()

        fun onChapterLoadingStarted(token: Int)
        fun onChapterLoadingFinished(token: Int)

        /** 读到新章译文后同步插图显示态（保留/聚焦由宿主 D 组状态负责）。 */
        fun onImageTranslationsReplaced(imageTranslations: Map<Int, NovelImageTranslation>)

        /**
         * 章节内容与插图译文已在同一提交点落定：
         * 跨章切换由宿主整表清空插图显示态并退出聚焦，同章重载只按新键集保留。
         */
        fun onChapterImagesCommitted(
            chapterChanged: Boolean,
            imageTranslations: Map<Int, NovelImageTranslation>,
        ) {
        }

        /** 内容/锚点已就绪，请宿主更新适配器、落位、刷新浮层与进度。 */
        fun onChapterRendered(render: ChapterRender)

        /** 译文快照未变化时的轻量刷新（只刷翻译浮层）。 */
        fun onTranslationChromeRefreshOnly()

        fun onChapterStatsRefreshed()

        /** 某章总段数/字数解析完成（宿主刷新目录与面板）。 */
        fun onChapterTotalResolved(index: Int, total: Int, chars: Int)
    }

    // ===== A 组：当前书与章状态（只读对外） =====

    var book: ImportedNovel? = null
        private set
    var chapterIndex = 0
        private set
    var chapterCount = 0
        private set
    var content: ChapterContent? = null
        private set
    var translations: Map<Int, String> = emptyMap()
        private set
    var imageTranslations: Map<Int, NovelImageTranslation> = emptyMap()
        private set
    var paragraphsByIndex: Map<Int, NovelParagraph> = emptyMap()
        private set

    /** 章目录缓存（章任务标题 / 通知栏文案）。 */
    private val chapterTitles = mutableMapOf<Int, String?>()
    val chaptersCache: Map<Int, String?> get() = chapterTitles

    /** 滚动模式「已翻译」格集合（进度条绿条），随内容/译文重算。 */
    var scrollTranslated: Set<Int> = emptySet()
        private set

    /**
     * 当前阅读锚点（段号 + 段内比例）。所有"重新加载但保持位置"的路径都传它。
     *
     * ⚠️ 只有段号不够：段可以长到跨好几页，按段号恢复会落到段首那一页/段顶。
     */
    var pendingAnchor = NovelAnchor(0)
        private set

    /**
     * 带位重排期间钉住的逻辑锚点（见 `onPaged`）。
     *
     * 清除时机只能是用户真导航；落位后不许按页首重取，否则误差逐批累积单向后退。
     */
    var carryAnchor: NovelAnchor? = null
        private set

    /** 最近一次分页用的视口尺寸（px）。 */
    var pagedWidth = 0
        private set
    var pagedHeight = 0
        private set

    /**
     * `loadChapter` 的序号：并发加载按序号丢弃过期结果。
     *
     * 触发路径很多（进入、尺寸变化、译文到达、改排版），不丢弃过期结果就会把用户
     * 已经翻好的位置拽回旧章旧页。
     */
    var loadToken = 0
        private set

    /**
     * 用户主动导航代次（turnPage / goToPage / pager 拖动 / 滚动用户拖动时递增）。
     * 在途 loadChapter 完成时若同章但代次已变，仍更新内容/适配器，但落位按最新
     * [pendingAnchor]，绝不把用户拽回旧页（H4）。
     */
    var userNavigationGeneration = 0L
        private set

    // ===== B 组：统计与后台任务 =====

    var chapterStats: Map<Int, NovelChapterStat> = emptyMap()
        private set

    /** 失败明细（章行展开显示原因）；与 chapterStats 一起推给面板。 */
    var chapterFailures: Map<Int, List<NovelFailureRow>> = emptyMap()
        private set

    /** 每章总段数（章行分母）缓存：同一个章只解析一次。 */
    private val chapterTotalsCache = mutableMapOf<Int, Int>()

    /** 每章可翻译正文字数。与 [chapterTotalsCache] 一起懒解析。 */
    private val chapterCharsCache = mutableMapOf<Int, Int>()
    private val pendingTotalFetches = mutableSetOf<Int>()
    private var totalsGeneration = 0L
    private val totalFetchJobs = mutableMapOf<Int, Job>()

    val chapterTotals: Map<Int, Int> get() = chapterTotalsCache
    val chapterChars: Map<Int, Int> get() = chapterCharsCache

    /** 刷新译文的单飞任务：新请求取消旧请求，避免旧 Room 快照晚到覆盖新快照（M7）。 */
    private var refreshTranslationsJob: Job? = null

    /** 加载新章/重排取代旧的整章解析与分页任务。 */
    private var chapterLoadJob: Job? = null

    /** 在途的防抖重排（尺寸变化用）。 */
    private var repaginateJob: Job? = null

    /** 统计刷新代次：乱序完成的旧查询不得覆盖新统计。 */
    private val statsGeneration = java.util.concurrent.atomic.AtomicLong(0)
    private var refreshStatsJob: Job? = null

    /** 统计/总段数等辅助任务，退出阅读器时一并取消。 */
    private val auxiliaryJobs = mutableSetOf<Job>()
    private val auxiliaryLock = Any()

    private var destroyed = false

    // ===== 意图方法：状态写入的唯一入口 =====

    fun setBook(value: ImportedNovel?) {
        book = value
    }

    fun setChapterCount(count: Int) {
        chapterCount = count
    }

    /** 初始化/恢复阅读位置（创建时读断点、通知目标章、savedInstanceState）。 */
    fun restorePosition(chapterIndex: Int, anchor: NovelAnchor) {
        this.chapterIndex = chapterIndex
        pendingAnchor = anchor
    }

    /** 显式设置阅读锚点（滚动落点等）。 */
    fun setPendingAnchor(anchor: NovelAnchor) {
        pendingAnchor = anchor
    }

    /** 用户主动导航：递增代次，保护在途同章加载落位（H4）。 */
    fun markUserNavigation() {
        userNavigationGeneration += 1
    }

    fun clearCarryAnchor() {
        carryAnchor = null
    }

    fun cacheChapterTitles(list: List<NovelChapterMeta>) {
        list.forEachIndexed { i, meta -> chapterTitles[i] = meta.title }
    }

    fun updateChapterStats(stats: Map<Int, NovelChapterStat>) {
        chapterStats = stats
    }

    fun clearTranslations() {
        translations = emptyMap()
    }

    /** 「同时翻译图片」开关变化后失效章分母缓存，让章行按新口径重新拉取。 */
    fun invalidateChapterTotals() {
        totalsGeneration += 1
        val pending = totalFetchJobs.values.toList()
        totalFetchJobs.clear()
        pending.forEach { it.cancel() }
        chapterTotalsCache.clear()
        pendingTotalFetches.clear()
    }

    fun replaceImageTranslations(map: Map<Int, NovelImageTranslation>) {
        imageTranslations = map
    }

    fun putImageTranslation(paraIndex: Int, payload: NovelImageTranslation) {
        imageTranslations = imageTranslations + (paraIndex to payload)
    }

    fun removeImageTranslation(paraIndex: Int) {
        imageTranslations = imageTranslations - paraIndex
    }

    /** 当前加载序号是否仍有效（延迟回调/UI 异步收尾用）。 */
    fun isCurrentLoad(token: Int): Boolean = token == loadToken

    /**
     * 页落定 / 显式跳页后更新锚点。
     *
     * 非滚动模式：带位重排期间钉住 [carryAnchor]（不许按页首重取），用户真导航时
     * carryAnchor 已被清掉，才按当前页首重取。
     */
    fun onPageSettled(position: Int) {
        val c = content ?: return
        if (!host.isScrollMode()) {
            pendingAnchor = carryAnchor ?: NovelAnchors.ofPage(c.pages, c.displayTexts, position)
        }
    }

    /** 译文开关（是否算插图）变化后重算滚动进度绿条。 */
    fun refreshScrollTranslated() {
        val c = content ?: return
        scrollTranslated = computeScrollTranslated(c)
    }

    // ===== 加载 / 重排 =====

    /**
     * 加载并渲染一章。
     *
     * @param anchor 要定位到的阅读锚点（译文到达 / 改排版都会重排，必须回到同一个位置）
     * @param atLastPage 本章末尾（切上一章时停在末页）
     */
    fun loadChapter(index: Int, anchor: NovelAnchor = NovelAnchor(0), atLastPage: Boolean = false) {
        if (destroyed) return
        val b = book ?: return
        // 换章 → 「刚翻的是哪几段」作废。判据是入口处的 chapterIndex（真正换章时它还是旧章）：
        // 同一章的译文到达重排也会走这里，那时不能清。
        if (index != chapterIndex) host.onChapterSwitch()
        val navigationAtRequest = userNavigationGeneration
        val token = ++loadToken
        chapterLoadJob?.cancel()
        host.onChapterLoadingStarted(token)
        val job = scope.launch {
            val style = host.textStyle()
            val viewport = host.viewport()
            val w = viewport.widthPx
            val h = viewport.heightPx

            // ⚠️ 本章译文必须在这里按章取，不能沿用上一次的 translations：
            // 表是「paraIndex -> 译文」，换章后段号会撞上，新章会显示上一章同一段号的译文。
            val map = try {
                host.loadTranslations(b, index)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (index == chapterIndex) translations else emptyMap()
            }
            // 图片段的译文载荷与文本译文分开读，缺了它插图就画不出覆盖层
            val imageMap = try {
                host.loadImageTranslations(b, index)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyMap()
            }
            if (!isActive || token != loadToken) return@launch

            // 同章加载期间用户若已主动导航（读库/排版都可能耗时几百毫秒），不能再用请求时
            // 捕获的旧锚点强制分页或落位 —— 取最新 pendingAnchor（H4）。
            val sameChapterAtLoad = index == chapterIndex
            val paginateAnchor = if (sameChapterAtLoad) {
                resolveLandingAnchor(anchor, pendingAnchor, navigationAtRequest, userNavigationGeneration)
            } else {
                anchor
            }
            // 分页模式把锚点交给分页器：锚点必须落在页首；滚动模式不用页，不传。
            val pageAnchor = if (host.isScrollMode() || atLastPage) null else paginateAnchor
            val requestedPaginate = !host.isScrollMode()
            val loaded = host.loadContent(
                ChapterLoadRequest(
                    book = b,
                    chapterIndex = index,
                    translations = map,
                    displayMode = host.displayMode(),
                    style = style,
                    widthPx = w,
                    heightPx = h,
                    anchor = pageAnchor,
                    imageTranslations = imageMap,
                    includeImages = host.imagesEnabled(),
                    paginate = requestedPaginate,
                )
            )
            if (!isActive || token != loadToken) return@launch
            // 分页本身也是挂起点：完成后重新算一次落位锚点，期间用户再次导航也要跟上最新位置。
            val landingAnchor = if (sameChapterAtLoad) {
                resolveLandingAnchor(anchor, pendingAnchor, navigationAtRequest, userNavigationGeneration)
            } else {
                anchor
            }
            val navigationAtLanding = userNavigationGeneration
            // 原子提交：读取期间（loadContent 挂起/异常）绝不提前改写旧章状态；
            // 换章判定与译文/图片译文/内容/锚点在同一提交点一起落定。
            val chapterChanged = index != chapterIndex
            pagedWidth = w
            pagedHeight = h
            chapterIndex = index
            content = loaded
            paragraphsByIndex = loaded.paragraphs.associateBy { it.index }
            translations = map
            imageTranslations = imageMap
            scrollTranslated = computeScrollTranslated(loaded)
            host.onImageTranslationsReplaced(imageMap)
            host.onChapterImagesCommitted(chapterChanged, imageMap)

            if (host.isScrollMode()) {
                val pos = if (atLastPage) {
                    (NovelScrollMapping.visibleParagraphs(loaded).size - 1).coerceAtLeast(0)
                } else {
                    NovelScrollMapping.positionOf(loaded, landingAnchor.paraIndex)
                }
                host.onChapterRendered(
                    ChapterRender(
                        content = loaded,
                        style = style,
                        scrollMode = true,
                        anchor = landingAnchor,
                        atLastPage = atLastPage,
                        pagerBusy = false,
                        page = -1,
                        pinned = null,
                        scrollPosition = pos,
                        token = token,
                        navigationGeneration = navigationAtLanding,
                    )
                )
            } else {
                val pagerBusy = sameChapterAtLoad && host.isPagerBusy()
                if (pagerBusy) {
                    // 用户正在拖动/吸附：只更新适配器里的最新内容，绝不 setCurrentItem 抢位置。
                    // 等 pager 落定后 onPageSelected → onPaged 会基于新内容重取 pendingAnchor。
                    carryAnchor = null
                    host.onChapterRendered(
                        ChapterRender(
                            content = loaded,
                            style = style,
                            scrollMode = false,
                            anchor = landingAnchor,
                            atLastPage = atLastPage,
                            pagerBusy = true,
                            page = -1,
                            pinned = null,
                            scrollPosition = 0,
                            token = token,
                            navigationGeneration = navigationAtLanding,
                        )
                    )
                } else {
                    val page = if (atLastPage) {
                        loaded.pages.lastIndex.coerceAtLeast(0)
                    } else {
                        // 必须用 anchor 版而不是 pageOfParagraph：后者给的是含该段的第一页，
                        // 段跨页时会把读者从段中间拽回段首。
                        NovelAnchors.pageOf(loaded.pages, loaded.displayTexts, landingAnchor)
                    }
                    // 带位重排：把逻辑锚点钉住（见 [carryAnchor]），落位后 onPaged 不许重取。
                    // ⚠️ atLastPage 不能钉传进来的 anchor（那条路传的是默认 NovelAnchor(0)）：
                    // 钉的必须是实际落位那一页的锚点（或用户已导航后的最新锚点）。
                    val pinned =
                        if (atLastPage) NovelAnchors.ofPage(loaded.pages, loaded.displayTexts, page)
                        else landingAnchor
                    carryAnchor = pinned
                    // 等价于紧随其后的 onPaged(page)：carryAnchor 已钉住，锚点即 pinned。
                    pendingAnchor = pinned
                    host.onChapterRendered(
                        ChapterRender(
                            content = loaded,
                            style = style,
                            scrollMode = false,
                            anchor = landingAnchor,
                            atLastPage = atLastPage,
                            pagerBusy = false,
                            page = page,
                            pinned = pinned,
                            scrollPosition = 0,
                            token = token,
                            navigationGeneration = navigationAtLanding,
                        )
                    )
                }
            }
        }
        chapterLoadJob = job
        job.invokeOnCompletion { host.onChapterLoadingFinished(token) }
    }

    /** 重新加载当前章（改排版/显示模式/译文清理后回到当前阅读位置）。 */
    fun reloadCurrentChapter(atLastPage: Boolean = false) {
        loadChapter(chapterIndex, anchor = pendingAnchor, atLastPage = atLastPage)
    }

    /**
     * 尺寸变了要重排，但必须防抖（旋转/分屏会连着一串布局回调）。
     */
    fun scheduleRepaginate() {
        if (destroyed) return
        repaginateJob?.cancel()
        repaginateJob = scope.launch {
            delay(REPAGINATE_DEBOUNCE_MS)
            loadChapter(chapterIndex, anchor = pendingAnchor)
        }
    }

    // ===== 译文 / 统计刷新 =====

    /**
     * 译文到达后重新分页 + 回到同一个阅读位置。
     *
     * ⚠️ 取锚点必须在读译文之后（而不是调用时捕获）：中间隔着一次 IO，用户/自动翻页
     * 可能已经落位，用旧锚点会把读者拽回上一处。
     * ⚠️ 单飞可取消（M7）：新请求取消旧请求，旧 Room 快照晚到也不会覆盖新快照。
     */
    fun refreshTranslations() {
        if (destroyed) return
        val b = book ?: return
        val ch = chapterIndex
        refreshTranslationsJob?.cancel()
        val job = scope.launch {
            val map = try {
                host.loadTranslations(b, ch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyMap()
            }
            // 读译文期间可能已取消/换章：旧结果作废。
            if (!isActive || ch != chapterIndex) return@launch
            // ⚠️ content == null 时必须照样往下走：首次进入本章一句译文都没有时
            // map == translations（都是空表）成立，早退会让正文永远不加载。
            if (map == translations && content != null) {
                host.onTranslationChromeRefreshOnly()
                return@launch
            }
            translations = map
            loadChapter(chapterIndex, anchor = pendingAnchor)
        }
        refreshTranslationsJob = job
    }

    fun refreshChapterStats() {
        if (destroyed) return
        val b = book ?: return
        val generation = statsGeneration.incrementAndGet()
        refreshStatsJob?.cancel()
        val job = scope.launch {
            val stats = try {
                host.loadChapterStats(b)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyMap()
            }
            val failures = try {
                host.loadChapterFailures(b)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyMap()
            }
            // 旧查询（乱序完成/被取消）不得回填新统计。
            if (!isActive || destroyed || generation != statsGeneration.get()) return@launch
            chapterStats = stats
            chapterFailures = failures
            host.onChapterStatsRefreshed()
        }
        refreshStatsJob = job
        trackAuxiliary(job)
    }

    /**
     * 章行要某章的段数：解析一次并回推（懒解析：章行一次只显示几行）。
     *
     * 同一章已有缓存或在途 → 直接返回；0 也要落账，否则「还不知道」判据永远为真。
     */
    fun ensureChapterTotal(index: Int) {
        if (destroyed) return
        val b = book ?: return
        if (chapterTotalsCache.containsKey(index) || !pendingTotalFetches.add(index)) return
        val gen = totalsGeneration
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // 分母跟着「同时翻译图片」走：开着时插图段也算一个可翻单位。
                val includeImages = host.imagesEnabled()
                val n = try {
                    host.loadChapterTotal(b, index, includeImages)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    0
                }
                // 字数与分母同一份解析（段落缓存命中），顺手一起取；字数不含图片是刻意口径。
                val chars = try {
                    host.loadChapterChars(b, index)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    0
                }
                if (!isActive || gen != totalsGeneration) return@launch
                chapterTotalsCache[index] = n
                chapterCharsCache[index] = chars
                host.onChapterTotalResolved(index, n, chars)
            } finally {
                if (gen == totalsGeneration) {
                    pendingTotalFetches.remove(index)
                    totalFetchJobs.remove(index)
                }
            }
        }
        totalFetchJobs[index] = job
        trackAuxiliary(job)
        job.start()
    }

    // ===== 所有权与取消边界 =====

    fun cancelRepaginate() {
        repaginateJob?.cancel()
        repaginateJob = null
    }

    fun cancelLoads() {
        chapterLoadJob?.cancel()
        chapterLoadJob = null
        refreshTranslationsJob?.cancel()
        refreshTranslationsJob = null
    }

    fun destroy() {
        destroyed = true
        statsGeneration.incrementAndGet()
        refreshStatsJob?.cancel()
        refreshStatsJob = null
        cancelRepaginate()
        cancelLoads()
        val pending = synchronized(auxiliaryLock) {
            auxiliaryJobs.toList().also { auxiliaryJobs.clear() }
        }
        pending.forEach { it.cancel() }
    }

    private fun trackAuxiliary(job: Job) {
        synchronized(auxiliaryLock) { auxiliaryJobs += job }
        job.invokeOnCompletion {
            synchronized(auxiliaryLock) { auxiliaryJobs -= job }
        }
    }

    private fun computeScrollTranslated(c: ChapterContent): Set<Int> {
        val translatable =
            if (host.imagesEnabled()) c.translatableIndexes + c.images.keys
            else c.translatableIndexes - c.images.keys
        val translated = translations.keys + imageTranslations.keys
        val visible = c.visibleParas
        val hits = mutableSetOf<Int>()
        for (i in visible.indices) {
            val pi = visible[i].index
            if (pi !in translatable || pi in translated) hits += i
        }
        return NovelScrollProgress.stepsOfItems(hits, visible.size)
    }
}
