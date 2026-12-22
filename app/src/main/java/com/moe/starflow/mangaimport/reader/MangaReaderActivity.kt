package com.moe.starflow.mangaimport.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.text.TextUtils
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.PopupWindow
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.moe.starflow.R
import com.moe.starflow.databinding.ActivityMangaReaderBinding
import com.moe.starflow.data.ImportedPageSr
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.mangaimport.data.ImportedManga
import com.moe.starflow.mangaimport.data.ImportedMangaStore
import com.moe.starflow.mangaimport.data.MangaPageOrderMigrator
import com.moe.starflow.sr.SuperResolutionEngines
import com.moe.starflow.sr.anime4k.Anime4kMode
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.mangaimport.data.MangaChapter
import com.moe.starflow.mangaimport.data.chapterIndexOf
import com.moe.starflow.mangaimport.data.chapterPageNumber
import com.moe.starflow.mangaimport.data.mangaChapterLabel
import com.moe.starflow.mangaimport.translate.BusySource
import com.moe.starflow.mangaimport.translate.ReaderTranslatePhase
import com.moe.starflow.mangaimport.translate.ReaderTranslationHub
import com.moe.starflow.utils.TranslationExecutionMode
import com.moe.starflow.translate.batch.ChapterJobState
import com.moe.starflow.translate.batch.ChapterTaskStage
import com.moe.starflow.translate.batch.InFlightTask
import com.moe.starflow.translate.batch.TranslationJobService
import com.moe.starflow.translate.batch.TranslationJobRegistry
import com.moe.starflow.mangaimport.translate.ReaderTranslationController
import com.moe.starflow.mangaimport.translate.TranslateClick
import com.moe.starflow.me.settings.SettingPageActivity
import com.moe.starflow.translate.TranslationStatusOverlay
import com.moe.starflow.ui.reader.ReaderTranslateModePopup
import com.moe.starflow.utils.AppNotice
import com.moe.starflow.utils.LogCollector
import androidx.preference.PreferenceManager
import com.moe.starflow.utils.TranslationConcurrency
import com.moe.starflow.utils.ReaderDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

/**
 * 漫画阅读器（复刻 Kototoro）：4 阅读模式(LTR/RTL/竖排/Webtoon) +
 * 4 翻页动画 + 6 阅读背景 + 颜色矫正 + 自动翻页 + 底部四图标工具栏 + 薄进度条(拖拽/长按预览) +
 * 右下角单个翻页按钮 + 右上角菜单键。横屏与竖屏同为单页（双页显示已移除）。
 */
class MangaReaderActivity : AppCompatActivity() {
    private var pageDebug: ReaderMangaDebugController? = null

    private fun activeDebugEngine(): com.moe.starflow.manga.types.DetEngine? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val engine = com.moe.starflow.utils.OcrEngineManager.getOcrEngineGroup(prefs).mangaDet
        return engine.takeIf { com.moe.starflow.manga.debug.MangaPageDebugRunner.enabled(prefs,it) }
    }

    private fun tryDebugCurrentPage(): Boolean {
        val engine = activeDebugEngine() ?: return false
        val controller = translationController ?: return true
        controller.setMode(ReaderTranslationController.MODE_MANUAL)
        if (controller.busySource() != BusySource.NONE) {
            notifyUser(getString(R.string.reader_translate_ocr_busy))
            return true
        }
        cancelPendingManualTranslateClick()
        val debug = pageDebug ?: ReaderMangaDebugController(this,lifecycleScope,
            { source.loadFull(it) },{ currentPage },::isDarkBackground,
            { text,error -> notifyUser(text,if(error) AppNotice.Style.ERROR else AppNotice.Style.PROGRESS) },
            { displayPageNumber(it) }).also { pageDebug = it }
        debug.toggle(currentPage,engine)
        return true
    }
    private val chapterNotificationAccess = com.moe.starflow.translate.batch.ChapterTaskNotificationAccess(this) { isDarkBackground() }

    companion object {
        /** 面板推送最小间隔：状态每页要变 4 次（QUEUED/OCR/TRANSLATE/结算），不节流会持续重排整表。 */
        private const val PANEL_PUSH_MIN_MS = 300L
        const val EXTRA_MANGA_ID = "manga_id"

        /** 导出落盘用的 MIME（`writeToDownloads` 写错类型会让部分文件管理器打不开/不认后缀）。 */
        private const val ZIP_MIME = "application/zip"
        private const val PDF_MIME = "application/pdf"

        /** 通知栏点进来时带的目标页（该章第一页）；不传 = 按断点续读。 */
        const val EXTRA_START_PAGE = "start_page"

        /** ReaderAnim 日志最小间隔（逐帧打日志会把 300 行日志窗口冲光，见 `onPageScrolled`）。 */
        private const val ANIM_LOG_MIN_MS = 250L

        /** 章节目录弹窗的实时刷新间隔（只在弹窗打开时跑。见 `openChapterDialog`）。 */
        private const val CHAPTER_TOC_REFRESH_MS = 400L

        private const val PREFS = "manga_reader"
        private const val KEY_MODE = "reader_mode"          // 0 LTR 1 RTL 2 竖排 3 Webtoon
        private const val KEY_ANIM = "reader_animation"     // 0 无 1 默认 2 高级 3 仿真
        private const val KEY_BG = "reader_background"      // 0 默认 1 浅 2 深 3 白 4 黑 5 自动
        private const val KEY_AUTO_TURN = "reader_auto_turn"
        private const val KEY_INTERVAL = "reader_auto_turn_interval"
        private const val KEY_BRIGHTNESS = "reader_color_brightness"
        private const val KEY_CONTRAST = "reader_color_contrast"
        private const val KEY_INVERT = "reader_color_invert"
        private const val KEY_GRAY = "reader_color_grayscale"
        private const val KEY_BOOK = "reader_color_book"
        private const val KEY_ROTATE = "reader_rotate_mode"

        /** 翻译按钮双击判定窗口（与悬浮球 LONG/DOUBLE 语义一致）。 */
        private const val DOUBLE_CLICK_MS = 300L

        /** 上下 UI 显隐的淡入淡出时长（短促，跟随系统「动画时长」缩放）。 */
        private const val CHROME_FADE_MS = 160L

        /**
         * 切章提示的最小间隔（见 [notifyChapterIfChanged]）：连按箭头 / 在章边界来回滑时不再排队刷屏
         * —— 提示浮层只有 3 个槽位，多出来的会排队，晚到的「已切换到第 N 章」反而在说别的章。
         */
        private const val CHAPTER_NOTICE_MIN_MS = 1000L


        /** 重建时恢复现场用（见 [onSaveInstanceState]）。 */
        private const val STATE_CURRENT_PAGE = "reader_state_page"
        private const val STATE_FROM_SETTINGS = "reader_state_from_settings"
        private const val STATE_TRANSLATE_MODE = "reader_state_translate_mode"
    }

    private lateinit var binding: ActivityMangaReaderBinding
    private lateinit var manga: ImportedManga
    private lateinit var source: ReaderPageSource
    private lateinit var prefs: android.content.SharedPreferences

    /**
     * 章节表（由 [ReaderPageSource] **按实际文件**推导，不是清单里那份）。
     *
     * 「当前章」不做独立状态：它恒等于**当前页所在章**（[currentChapterIndex]）——
     * 面板选中、顶部胶囊、批量翻译都取同一个值，翻页即跟随，不存在两套状态对不上的可能。
     */
    private var chapters: List<MangaChapter> = emptyList()

    /**
     * 上一次提示过的章下标（-1 = 还没提示过）。
     * 见 [notifyChapterIfChanged]：进阅读器落点那一章不提示，之后换到别的章才提示。
     */
    private var notifiedChapterIndex = -1

    /** 顶部胶囊允许的最大宽度（px）；屏幕宽度变化时重算，见 [chapterPillText]。 */
    private var pillMaxWidthPx = 0

    /** 上一次切章提示的时刻（elapsedRealtime，节流用，见 [notifyChapterIfChanged]）。 */
    private var lastChapterNoticeMs = 0L

    private var currentPage = 0
    private var colorFilter = ReaderColorFilter.EMPTY
    private var autoTurnEnabled = false
    private var autoTurnIntervalSec = 5
    private var autoTurnJob: Job? = null

    /** 连续滚动的「页面分隔线」（仅 Webtoon 生效）：值来自 `manga_reader`，面板改完立即重灌适配器。 */
    private var pageDividerEnabled = false
    private var pageDividerColor = ReaderPageDivider.DEFAULT_COLOR

    /** 在途的打包下载任务（原文/译文/双语共用一个槽位，防并发导出）。 */
    private var exportJob: Job? = null
    private var lastInteractionMs: Long = 0L
    private var rotateMode = 0

    private var mode = 0

    /** Webtoon 当前屏幕内的可见页号（升序），供自动/增量队列与图片纯文本弹窗判定。 */
    private var webtoonVisiblePages: List<Int> = emptyList()
    /** Webtoon 列表滚动状态；非 IDLE 时队列暂缓取页，停稳后再防抖。 */
    private var webtoonScrollState: Int = RecyclerView.SCROLL_STATE_IDLE
    /** 显式跳页（`goToPage`）后的临时锚定页；防止短页落位后的 `dy==0` 布局回调把焦点拽到下一页。 */
    private var pinnedWebtoonPage: Int = -1
    private var animationMode = 1
    private var bgMode = 0

    private var pageAdapter: ReaderPageAdapter? = null

    /** 翻译按钮双击判定用的上次单击时刻（elapsedRealtime）。 */
    private var lastTranslateClickMs = 0L

    /** 手动空闲时暂缓第一次单击，给第二击留出开启自动模式的 300ms 窗口。 */
    private var pendingManualTranslateClick: Runnable? = null
    private var pendingManualTranslateClickMs = 0L
    private var translateModePopup: PopupWindow? = null

    /** 超分/重新超分按钮双击判定用的上次单击时刻（与翻译按钮同一套语义，见 `onSrEnhanceClicked`）。 */
    private var lastSrClickMs = 0L

    /**
     * 上下 UI（顶部返回/菜单/页码 + 底部进度条/翻译浮层组）是否隐藏。
     * 点屏幕正中间切换，**状态一直保持**（没有自动恢复计时）—— 隐藏后一直隐藏，再点中间才恢复。
     * 只在本次阅读会话内有效，不持久化（重进阅读器恢复显示）。
     */
    private var chromeHidden = false

    /** 尺寸变化（旋转/分屏）之前所在的页；-1 = 无待对齐。见 [realignPagerAfterResize]。 */
    private var pendingRealignPage = -1

    /** 本次离开是去「个性化设置」页 —— 返回时重建 Activity，让设置项真正生效（见 onStart）。 */
    private var returnedFromSettings = false

    /**
     * 重建前记下的翻译模式；**-1 表示本次不是"从设置页返回"触发的重建**（全新进入阅读器时就是这个值）。
     *
     * ⚠️ 恢复时必须判 `>= 0`，不能判 `!= MODE_MANUAL` —— 后者对 -1 为真，
     * 会把 -1 当成模式塞进控制器（历史 bug：一进阅读器就自动开翻）。
     */
    private var restoredTranslateMode = -1

    /** 章节任务的收尾监听器（onDestroy 要摘掉，否则后台任务回调到已销毁的 Activity）。 */
    private var jobFinishedListener: ((Int, Int, Int, Boolean) -> Unit)? = null

    /** 「已暂停回退手动」这次退出是否已经提示过（避免 onStop + onDestroy 重复弹）。 */
    private var pausedToManualNotified = false

    /**
     * 每页那条「正在超分…」芯片的句柄（页号 → `AppNotice.showRunning` 返回的 id）。
     *
     * ⚠️ 必须**按页**存，不能只存一个：整章批量时几页会同时在等 `OcrLock`，
     * 单变量会让后一页覆盖前一页的句柄 → 前一页收尾时摘掉后一页的芯片。
     * 见 [showSrRunning] / [clearAllSrRunningChips]。
     */
    private val srRunningChipByPage = HashMap<Int, Long>()

    /** 仿真/高级动画共享状态（折线触点 + 翻页方向）。 */
    private val animState = ReaderAnimationState()
    private var webtoonTapDetector: GestureDetector? = null
    private var translationController: ReaderTranslationController? = null
    private var pageVisualJob: Job? = null
    private var adjacentPrewarmJob: Job? = null
    @Volatile private var pendingProgressPage = -1
    private var progressSaveJob: Job? = null
    @Volatile private var progressFlushJob: Job? = null
    @Volatile private var needsSourceReload = false

    internal fun prepareForExternalSourceMutation(): Job? {
        needsSourceReload = true
        pendingProgressPage = -1
        progressSaveJob?.cancel()
        progressSaveJob = null
        if (::source.isInitialized) source.close()
        return progressFlushJob
    }

    private val libraryUse by lazy { com.moe.starflow.library.LibrarySessions.use() }
    override fun onCreate(savedInstanceState: Bundle?) {
        libraryUse
        // UI 同步字体（开关开启时）：挂 Factory2，inflate 即应用。须在 super.onCreate 前挂。
        com.moe.starflow.utils.FontSync.install(this)
        super.onCreate(savedInstanceState)
        binding = ActivityMangaReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enterImmersive()

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        mode = prefs.getInt(KEY_MODE, 0)
        animationMode = prefs.getInt(KEY_ANIM, 1)
        bgMode = prefs.getInt(KEY_BG, 0)
        autoTurnEnabled = prefs.getBoolean(KEY_AUTO_TURN, false)
        autoTurnIntervalSec = prefs.getInt(KEY_INTERVAL, 5)
        pageDividerEnabled = ReaderPageDivider.isEnabled(prefs)
        pageDividerColor = ReaderPageDivider.color(prefs)
        rotateMode = prefs.getInt(KEY_ROTATE, 0)
        colorFilter = loadColor()

        val id = intent.getLongExtra(EXTRA_MANGA_ID, -1L)
        lifecycleScope.launch {
            var opened: ReaderPageSource? = null
            try {
                withContext(Dispatchers.IO) {
                    com.moe.starflow.library.LibrarySessions.prepare(this@MangaReaderActivity)
                    com.moe.starflow.library.LibrarySessions.checkReaderIntent(this@MangaReaderActivity, intent, "manga", id)
                    val session = com.moe.starflow.library.LibrarySessions.current(this@MangaReaderActivity)
                    val pendingBook = session.database.catalog().book("manga", id)
                    if (pendingBook != null && session.sourcePresence[pendingBook.source] == null)
                        session.sourcePresence[pendingBook.source] = session.storage.exists(pendingBook.source)
                    if (pendingBook != null) com.moe.starflow.library.MangaDirectoryUpdates.refresh(
                        session.context(this@MangaReaderActivity), session, listOf(pendingBook), mutableListOf())
                    manga = ImportedMangaStore.load(this@MangaReaderActivity).firstOrNull { it.id == id }
                        ?: throw java.io.IOException("作品入口已失效")
                    opened = ReaderPageSource(manga.isArchive, manga.localRoot, isPdf = manga.isPdf)
                    manga = ImportedMangaStore.load(this@MangaReaderActivity).first { it.id == id }
                }
                source = opened!!
                ReaderActivityRegistry.register(manga.translationKey, this@MangaReaderActivity)
            } catch (e: Exception) {
                com.moe.starflow.library.LibrarySessions.release { opened?.close() }
                if (e is kotlinx.coroutines.CancellationException) throw e
                notifyUser(e.message ?: getString(R.string.reader_file_lost), AppNotice.Style.BRIEF_ERROR)
                finish(); return@launch
            }
            if (source.size == 0) {
                // 本地文件已丢失/损坏（可能被手动删除）：不再展示空白阅读器。
                // ⚠️ 走「短时报错」：这里紧跟着就 finish()，`onDestroy` 那次浮层清屏会吃掉普通提示，
                //    而底部 Toast 在 Activity 收尾时也常被系统吞掉 —— 那就是用户报的「点了没反应」。
                notifyUser(getString(R.string.reader_file_lost), AppNotice.Style.BRIEF_ERROR)
                finish()
                return@launch
            }
            chapters = source.chapters
            setupOverlays()
            applyBackground()
            updateRotateMode(rotateMode, persist = false)
            applyPager()

            // 重建（旋转 / 从设置页返回）时恢复现场：当前页、翻译模式、以及"这是从设置页返回"
            if (savedInstanceState != null && savedInstanceState.getString("source_revision") == manga.sourceIndexPath) {
                returnedFromSettings = savedInstanceState.getBoolean(STATE_FROM_SETTINGS, false)
                restoredTranslateMode = savedInstanceState.getInt(STATE_TRANSLATE_MODE, -1)
                pendingRealignPage = savedInstanceState.getInt(STATE_CURRENT_PAGE, -1)
            }
            // 从设置返回触发的重建：回到用户当时那一页（lastReadPage 只在翻页时写库，可能滞后）
            // 通知栏点进来时带 EXTRA_START_PAGE：优先落在那张（该章第一页）
            val intentPage = intent.getIntExtra(EXTRA_START_PAGE, -1)
            val startPage = when {
                intentPage >= 0 -> intentPage
                pendingRealignPage >= 0 -> pendingRealignPage
                else -> manga.lastReadPage
            }
            goToPage(startPage.coerceIn(0, (source.size - 1).coerceAtLeast(0)))
            scheduleSaveReadProgress(startPage)
            com.moe.starflow.library.BookSourceChangeDialog.show(this@MangaReaderActivity, manga)

            // 阅读器内嵌翻译：载入每页记录（含失败/成功态），接右下角翻译按钮与进度条。
            // ⚠️ 控制器从 **ReaderTranslationHub** 取（应用级 scope + 按书缓存）：章节批量任务是
            // 后台任务，控制器不能在 Activity 销毁时一起消失；重进阅读器要拿回同一个实例
            // （任务、页记录、渲染缓存都还在）。
            // 把绑定抽成局部函数：bind 之后要自检一次「是不是刚被 hub 回收了」并重绑（见下）
            fun bindController(c: ReaderTranslationController) {
                c.bind(
                    loadFull = { source.loadFull(it) },
                    pageError = { source.pageError(it) },
                    currentPage = { currentPage },
                    pageCount = { source.size },
                    // 上屏超采样倍率 = 显示宽 / 页图宽（见 ReaderTranslationController.renderScaleFor）。
                    // 取实际阅读区宽度；未布局时退回屏幕宽（两者在这套全屏布局里一致）。
                    displayWidth = {
                        binding.viewPager.width.takeIf { it > 0 }
                            ?: resources.displayMetrics.widthPixels
                    },
                    chapters = { source.chapters },
                )
                // Webtoon 译图按列表宽精确缩放（超长页直接全解析会 OOM），气泡坐标按缩放比例还原
                c.bindWebtoonSource(
                    loadWebtoon = { p ->
                        source.loadWebtoon(p, webtoonTargetWidth())
                    },
                    originalWidth = { p -> source.originalWidth(p) },
                    // 上屏宽度也是译图缓存 key 的一环：旋转/分屏/整列缩放后按新宽度重渲
                    targetWidth = { webtoonTargetWidth() },
                    isWebtoonMode = { mode == 3 },
                    visiblePages = { webtoonVisiblePages },
                    isScrollBusy = {
                        mode == 3 && (
                            webtoonScrollState != RecyclerView.SCROLL_STATE_IDLE ||
                                binding.webtoonZoom.isScaling
                            )
                    },
                )
                c.onVisual = { runOnUiThread { applyPageVisual(currentPage) } }
                c.onPageVisual = { page ->
                    runOnUiThread {
                        if (mode == 3) applyWebtoonPageVisual(page)
                        else applyPageVisual(currentPage)
                    }
                }
                c.onPhase = ::onTranslatePhase
                c.onImageText = { page, text ->
                    runOnUiThread {
                        val visible = page == currentPage || (mode == 3 && page in webtoonVisiblePages)
                        if (!isFinishing && visible &&
                            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        ) {
                            showImageTextDialog(text)
                        }
                    }
                }
                // 超分提示（失败原因 / 其它）统一走 app 状态浮层。⚠️ 必须在主线程调：
                // 控制器可能从 IO 协程发过来（它内部只在自动超分那条路径 `withContext(Main)`）。
                c.onSrNotice = { text, isError ->
                    runOnUiThread { if (!isFinishing && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) showSrNotice(text, isError) }
                }
                // 超分「进行中」的开合（控制器保证 true/false 成对，含失败与取消）。同一约定：
                // 回调已经在主线程，`runOnUiThread` 只是防御性兜底。
                c.onSrProgress = { page, running ->
                    runOnUiThread { if (!isFinishing) showSrRunning(page, running) }
                }
            }
            var controller = ReaderTranslationHub.controllerFor(applicationContext, manga)
            bindController(controller)
            // ⚠️ `controllerFor()` 与 `bind()` 之间，hub 的收集协程可能已判定「无 UI 且无任务」把它回收
            //（那一刻 `uiAttached` 还是 false）→ 手上这个实例已 shut down，之后「翻译本章」全都不动。
            // 发现已关闭就换一个新实例重绑一次（hub 里那份也已被移除，controllerFor 会新建）。
            if (controller.closed) {
                controller = ReaderTranslationHub.controllerFor(applicationContext, manga)
                bindController(controller)
            }
            translationController = controller
            // ⚠️ 只有**确实是从设置页返回触发的重建**才恢复翻译模式（`>= 0` 就是那个判据）。
            // 绝不能只看"模式 != 手动"：控制器是刚新建的，translateMode 恒为手动，
            // 而 `restoredTranslateMode` 在全新进入阅读器时是 **-1**，
            // `-1 != MODE_MANUAL` 为真 → 把 -1 当模式塞进控制器 → **一进阅读器就自动开翻**（踩过）。
            if (activeDebugEngine() != null) {
                val hadBatch = restoredTranslateMode > ReaderTranslationController.MODE_MANUAL ||
                    controller.translateMode.value != ReaderTranslationController.MODE_MANUAL
                controller.setMode(ReaderTranslationController.MODE_MANUAL)
                restoredTranslateMode = -1
                if (hadBatch) notifyUser(getString(R.string.manga_debug_requires_off))
            } else if (restoredTranslateMode >= 0) {
                translationController?.setMode(restoredTranslateMode)
            }
            lifecycleScope.launch {
                // ⚠️ **页序迁移必须在 load() 之前**：load() 一读就是按 `pageIndex` 取行，而章节系统
                // 改变了权威页序（最外层散图排到第 0 章最前）→ 对「根散图 + 子目录混放」的老书，
                // 同一个下标指向的是另一张图，不迁移就会把译文/气泡挂到错页上（详见 `MangaPageOrder`）。
                runCatching { MangaPageOrderMigrator.migrateIfNeeded(applicationContext, manga, source) }
                    .onFailure { LogCollector.w("MangaReader", "页序迁移失败（不影响阅读）", it) }
                translationController?.load()
                refreshTranslationChrome()
                refreshProgressTranslation()
                if (mode != 3) applyPageVisual(currentPage)
                // ⚠️ 启动就处于 Webtoon 时，onCreate 里的 applyPager() 早于控制器创建 → 那次预热是空跑。
                // 等 load() 拿到记录后再预热一次（此时才知道哪些页是已翻译的）。
                if (mode == 3) {
                    translationController?.prewarmWebtoon(currentPage)
                    refreshWebtoonRange(currentPage)
                }
            }
            setupTranslationUi()
            setupChapterBatchUi()
        }
    }

    override fun onStart() {
        super.onStart()
        if (needsSourceReload) {
            needsSourceReload = false
            intent.removeExtra(EXTRA_START_PAGE)
            recreate()
            return
        }
        if (!::source.isInitialized) return
        // 提示条紧贴顶部胶囊下沿（用户口径：「放在当前章节胶囊的下面就行，不重叠就行，
        // 不要间隔那么大的空间」）。⚠️ 只覆盖顶距、不动用户的 `Status_Position` 设置。
        pushNoticeTopBelowPill()
        updateAutoTurn()
        // ⚠️ 从设置页返回必须**重建阅读器**：个性化里那一批参数（字号/颜色/字距行距/竖排方向/
        // 文字合并…）是在 Activity 创建时被读进缓存、并由已经渲染好的译图固化的，
        // 就地刷新既漏项又容易只改一半 —— 直接重建是最可靠、也最容易解释的做法。
        // 首次 onStart 不算「返回」，不会触发。
        if (returnedFromSettings) {
            // 先置回再 recreate：onSaveInstanceState 会把当时的字段值再存一次，
            // 不在这儿清掉的话，重建出来的那个实例仍带着 true → 无限重建。
            returnedFromSettings = false
            recreate()
            return
        }
        // 「译文替换表」或字号/字距/对齐等**渲染期参数**可能在设置页被改过
        // （从**主设置页**进来时不会走上面的 recreate）：译文只存文本，作废已渲染译图后
        // 重渲染当前页即可 —— 从数据库行重建，**不调翻译 API、不需要重翻**。
        translationController?.let { controller ->
            val rulesChanged = controller.refreshIfRulesChanged()
            val renderParamsChanged = controller.refreshIfRenderParamsChanged()
            if (rulesChanged || renderParamsChanged) {
                if (mode == 3) {
                    // Webtoon：译图由 prewarmWebtoon 逐页重渲染，每渲染完一页自己会经 onVisual 重绑。
                    // ⚠️ 这里若先 applyPageVisual（rebind），缓存已清空 → 适配器回落到 source.loadWebtoon
                    // 原图 → 可见页先闪回"未翻译"再变译文。
                    controller.prewarmWebtoon(currentPage)
                } else {
                    applyPageVisual(currentPage)
                }
            }
        }
        // ⚠️ 从「超分模型管理」等外部页面回来时，面板与右下角都是**打开那一刻的快照** ——
        // 用户在那边换了模型，这里必须重读（真机反馈「切换超分模型返回后颜色面板没有刷新更新」）。
        refreshTranslationChrome()
        (supportFragmentManager.findFragmentByTag(ReaderMenuSheet.TAG) as? ReaderMenuSheet)?.notifySrChanged()
        if (activeDebugEngine() != null) {
            // 从设置开调试返回 / 后台恢复时，自动/增量及章节批量任务均强制回退/暂停；不能静默，给一次提示
            val wasBatch = translationController?.translateMode?.value != ReaderTranslationController.MODE_MANUAL
            translationController?.setMode(ReaderTranslationController.MODE_MANUAL)
            val pausedChapters = translationController?.pauseAllChapterJobs() ?: 0
            (supportFragmentManager.findFragmentByTag(ReaderMenuSheet.TAG) as? ReaderMenuSheet)
                ?.setTranslateMode(ReaderTranslationController.MODE_MANUAL)
            if (wasBatch || pausedChapters > 0) notifyUser(getString(R.string.manga_debug_requires_off))
        }
        pausedToManualNotified = false
        translationController?.resumeQueueIfIdle()
        pushPanelNow()
        if (TranslationJobService.hasActiveJobs()) TranslationJobService.start(applicationContext)

    }

    override fun onStop() {
        pageDebug?.close()
        super.onStop()
        pageVisualJob?.cancel()
        pageVisualJob = null
        adjacentPrewarmJob?.cancel()
        adjacentPrewarmJob = null
        flushReadProgress()
        dismissTranslateModePopup()
        cancelPendingManualTranslateClick()
        lastTranslateClickMs = 0L
        autoTurnJob?.cancel()
        autoTurnJob = null
        // 任何离开阅读器（退出 / 切后台 / 跳设置页等非配置变更的 onStop）均中断前台自动翻译并回退手动；
        // 配置变更（屏幕旋转等）保留当前模式与状态，由重建后的阅读器续跑。
        // ⚠️ 先 dismiss() 再发提示：先发会被浮层清掉；窗口此刻还在，提示不会被系统吞掉。
        if (!isChangingConfigurations) {
            val wasAuto = translationController?.translateMode?.value != ReaderTranslationController.MODE_MANUAL
            val interrupted = translationController?.onReaderStopped(changingConfigurations = false) == true
            TranslationStatusOverlay.getInstance(this@MangaReaderActivity).dismiss()
            if (interrupted) {
                pausedToManualNotified = true
                showForceStoppedNotice(toManual = wasAuto, sticky = true)
            }
            refreshTranslationChrome()
            pushPanelNow()
        } else {
            TranslationStatusOverlay.getInstance(this@MangaReaderActivity).dismiss()
        }
        // ⚠️ **不复位顶距**（用户口径 2026-10-03：「整个提示系统顶部就固定在当前计算过尺寸的位置，
        //    不管是阅读器还是截屏位置固定在这个位置」）——复位就等于回到"两条链路两个位置"。
        //    顶距留在单例里，下一屏（游戏/截屏）的提示也落在同一条线上。
    }

    /**
     * 「翻译进程已强制退出（，回退到手动模式）」的提示。
     *
     * 用户口径（2026-09-28）：**所有**打断翻译的入口（打开面板 / 退出阅读器 / 取消整章任务）都要
     * 说清"进程已被强制结束"；只有**确实发生了"回退到手动"**时才接后半句
     * （整章任务本来就跑在手动模式下 → 只报前半句）。
     *
     * 状态浮层开着时优先用它（**系统窗口，阅读器正在关闭也看得见**），
     * 画不出来时由 [notifyUser] 统一退回 Toast。
     */
    private fun showForceStoppedNotice(toManual: Boolean, sticky: Boolean = false) {
        notifyUser(
            getString(
                when {
                    translationController?.isOcrOnlyMode() == true && toManual -> R.string.reader_ocr_force_stopped_to_manual
                    translationController?.isOcrOnlyMode() == true -> R.string.reader_ocr_force_stopped
                    toManual -> R.string.reader_translate_force_stopped_to_manual
                    else -> R.string.reader_translate_force_stopped
                }
            ),
            sticky = sticky,
        )
    }

    /** 打开面板 / 退出阅读器：把在途翻译**强制退出**并回退手动 → 提示带"回退到手动模式"。 */
    private fun showPausedToManualNotice() = showForceStoppedNotice(toManual = true)

    /**
     * ⚠️ **少了它，点第二条章节通知「点了没反应」**：`TranslationJobService.openReaderIntent`
     * 用 `FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_SINGLE_TOP` 发起，阅读器已经在前台时
     * 走的是本回调，**不再走 `onCreate` 里那段读 `EXTRA_START_PAGE` 的逻辑** → 页面不跳转。
     * 小说阅读器为同一个功能实现了它（`NovelReaderActivity.onNewIntent`），漫画侧此前漏了。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!::source.isInitialized || !::manga.isInitialized) return
        try { com.moe.starflow.library.LibrarySessions.checkReaderIntent(this, intent, "manga", manga.id) }
        catch (e: Exception) { notifyUser(e.message ?: "入口已失效"); return }
        if (intent.getLongExtra(EXTRA_MANGA_ID, manga.id) != manga.id) return
        setIntent(intent)
        val target = intent.getIntExtra(EXTRA_START_PAGE, -1)
        if (target < 0 || target >= source.size) return
        if (target == currentPage) return
        goToPage(target)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::source.isInitialized) return
        if (hasFocus) {
            hideSystemBars()
            updateAutoTurn()
        } else {
            autoTurnJob?.cancel()
            autoTurnJob = null
        }
    }

    // ===== 分页 / Webtoon 切换 =====

    private fun applyPager() {
        // 重建分页器（含 Webtoon ↔ 翻页互切）后，尺寸变化前记下的那一页已无意义：
        // ⚠️ Webtoon 下 viewPager 是 GONE → 它的布局回调**永远不触发** → realignPagerAfterResize
        // 拿不到机会清空，pendingRealignPage 会一直武装着；等用户切回左右/竖排时 viewPager
        // 首次布局就命中「有 old 尺寸」的分支 → 把阅读位置拽回旋转时那一页，还会写回 lastReadPage
        pendingRealignPage = -1
        if (mode == 3) {
            webtoonScrollState = RecyclerView.SCROLL_STATE_IDLE
            webtoonVisiblePages = emptyList()
            pinnedWebtoonPage = currentPage
            // Webtoon：连续竖滚列表只承载当前章，到章末不自动切章（必须通过切章按钮或目录手动切换）
            val scope = progressScopeForPage(currentPage)
            val range = scope.pageRange(source.size)
            val chapStart = if (range.isEmpty()) 0 else range.first
            val chapCount = if (range.isEmpty()) 0 else range.last - range.first + 1
            binding.webtoonList.adapter = WebtoonAdapter(source, startPage = chapStart, pageCount = chapCount) { colorFilter }.also { a ->
                // 已翻译页显示渲染好的译图（未翻译页回落原图）。
                // 渲染由 prewarmWebtoon 按当前位置上下几页限范围预热，适配器只读缓存。
                a.setPageImageProvider { p -> translationController?.webtoonCachedBitmap(p) }
                // 页间分隔线（「更多」面板的开关）：只影响可见页，不重绑、不解码
                a.setPageDivider(pageDividerEnabled, pageDividerColor)
            }
            binding.webtoonList.layoutManager = LinearLayoutManager(this)
            // ⚠️ 必须关掉默认 item 动画。Webtoon 靠 notifyItemChanged（译图渲染完成）刷新单页，
            // 默认的 DefaultItemAnimator 会给每次刷新叠一层**淡出淡入** → 页面持续闪、像"一直在变"。
            // 同理 notifyDataSetChanged（切原图/译文）也会整体过一遍淡入淡出。
            binding.webtoonList.itemAnimator = null
            // 整列缩放容器（双指/双击放大；上下滚动仍由列表自己处理）
            binding.webtoonZoom.resetZoom()
            binding.webtoonZoom.visibility = View.VISIBLE
            binding.viewPager.visibility = View.GONE
            translationController?.prewarmWebtoon(currentPage)
            return
        }
        // 离开 Webtoon：作废 Webtoon 渲染缓存（换回翻页模式后不再需要），缩放复位
        webtoonScrollState = RecyclerView.SCROLL_STATE_IDLE
        webtoonVisiblePages = emptyList()
        pinnedWebtoonPage = -1
        translationController?.clearWebtoonCache()
        binding.webtoonList.adapter = null
        binding.webtoonZoom.resetZoom()
        binding.webtoonZoom.visibility = View.GONE
        binding.viewPager.visibility = View.VISIBLE

        // 竖排模式（Koto VERTICAL）= 竖向整页 Pager，逐页上/下切换；其余横向
        binding.viewPager.orientation =
            if (mode == 2) ViewPager2.ORIENTATION_VERTICAL else ViewPager2.ORIENTATION_HORIZONTAL
        // 预绑定邻页：当前页停住后空闲期即后台解码下一页 → 滑动翻页时邻页图已就位，
        // 消除「翻页瞬间旧页颜色/空白闪烁」（配 loadTo 绑定即清残留，快速连翻不显旧图）
        // ⚠️ **恒为 1，不跟超分预加载走**（2026-10-05 用户口径）：超分不再做"翻页预加载"，
        //    多留的邻页只是平白多解码 + 多占内存（曾经跟 `SrOptions.preloadPages`）。
        binding.viewPager.offscreenPageLimit = 1
        // 禁用 RecyclerView 默认 item 动画：notifyItemChanged（翻页落定/三态重绑）会触发 change alpha
        // 淡入淡出 → 刚落定的页「透明渐变、轻微变白/变黑」。分页器无 item 动画需求，直接关掉。
        (binding.viewPager.getChildAt(0) as? androidx.recyclerview.widget.RecyclerView)?.itemAnimator = null

        // 横竖屏都是单页（双页显示已移除）：旋转不需要重建 adapter
        pageAdapter = ReaderPageAdapter(source, { colorFilter }, ::onInteraction, ::handleTap) { currentPage }
        binding.viewPager.adapter = pageAdapter
        applyDirection()
        applyAnimation()
        applyPageImageSource()
    }

    /**
     * 连续滚动当前的上屏宽度（px）。
     *
     * ⚠️ 列表宽度会变：旋转/分屏会变，**整列缩放**（连续滚动双指放大）也会变。
     * 页图解码与译图渲染都按这个宽度走，缓存 key 里也带着它 —— 不能缓存成定值。
     */
    private fun webtoonTargetWidth(): Int =
        binding.webtoonList.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels

    /**
     * 翻页动画：0无(直接跳) / 1默认(滑动) / 2高级(封面叠放) / 3仿真(页脚卷曲翻页)。
     * 高级/仿真按当前横/竖模式 + 正/反向选择 transformer（Koto 语义）。
     */
    private fun applyAnimation() {
        if (mode == 3) return // Webtoon 无翻页动画
        // 关键：先清除所有已附加页上旧 transformer 残留的 alpha/缩放/旋转/折叠，
        // 否则切动画（尤其切到 0/1 = null transformer）时旧效果粘在页面上 → 堆叠/黑屏
        resetPageTransforms()
        // 清空上一动画的共享锚点/导航状态，避免跨动画切换残留（切到无/默认/高级/仿真互相干扰）
        animState.anchorPage = currentPage
        animState.navigationProgress = 0f
        animState.isBackward = false
        animState.foldStartFraction = 0.85f
        binding.viewPager.setPageTransformer(
            when (animationMode) {
                0 -> NoneTransformer(isVertical = mode == 2, animState)   // 无动画：全程静止，落整直接换页
                1 -> null                                       // 默认滑动
                2 -> CoverTransformer(isVertical = mode == 2, isReversed = mode == 1, animState)
                3 -> SimulationTransformer(isVertical = mode == 2, isReversed = mode == 1, animState)
                else -> null
            }
        )
    }

    /** 复位 viewPager 内所有页面 View 的 transform + 折叠状态（换 transformer 前调用）。 */
    private fun resetPageTransforms() {
        val rv = binding.viewPager.getChildAt(0) as? androidx.recyclerview.widget.RecyclerView ?: return
        for (i in 0 until rv.childCount) {
            val page = rv.getChildAt(i)
            page.alpha = 1f
            page.translationX = 0f
            page.translationY = 0f
            page.scaleX = 1f
            page.scaleY = 1f
            page.rotationX = 0f
            page.rotationY = 0f
            page.rotation = 0f
            page.pivotX = page.width / 2f
            page.pivotY = page.height / 2f
            page.translationZ = 0f
            (page as? CurlPageView)?.clearFold()
        }
    }

    /**
     * 视口尺寸变化后重新对齐分页器（旋转 / 分屏 / 折叠），由 [setupOverlays] 里的
     * viewPager 布局回调触发 —— 只有在新尺寸的布局跑完之后才拿得到正确的几何。
     *
     * ① 吸附回**尺寸变化前**那一页：⚠️ 必须直接对**内部 RecyclerView** 调 `scrollToPosition`。
     *    `ViewPager2.setCurrentItem(当前页, false)` 在「已经是当前页且滚动空闲」时**直接 return**
     *    （ViewPager2 源码里的早退分支），根本不会重新吸附 —— 旋转后正是这个状态。
     * ② 重绑目标页：让页 item 按新尺寸重新测量/布局、页内 ZoomableImageView 重新 fitCenter。
     *    ⚠️ 走 [applyPageVisual] 而不是裸 `notifyItemChanged`：它会先把译图渲染/预热进缓存再重绑，
     *    否则译图恰好被 LRU 淘汰时重绑会退回显示原图。同槽位重绑不清图（见 ReaderAdapters.loadTo）→ 不闪白。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 设置页返回时本 Activity 已被销毁重建，字段不保留 —— 当前页、翻译模式、和
        // 「这次重建正是从设置页返回」都要带过去，否则会跳回上次写库的页并把模式打回手动。
        if (::manga.isInitialized) outState.putString("source_revision", manga.sourceIndexPath)
        outState.putInt(STATE_CURRENT_PAGE, currentPage)
        outState.putBoolean(STATE_FROM_SETTINGS, returnedFromSettings)
        // 仅配置变更（旋转等）保留当前翻译模式；跳设置页返回或退出均已回退手动，不再静默恢复。
        outState.putInt(
            STATE_TRANSLATE_MODE,
            if (isChangingConfigurations) (translationController?.translateMode?.value ?: -1) else -1,
        )
    }

    private fun realignPagerAfterResize() {
        if (mode == 3) { pendingRealignPage = -1; return } // Webtoon 行高由 webtoonList 的宽度监听重算
        // 目标页用**尺寸变化前**记下的那一页：新布局可能让 ViewPager2 把「吸附页」重算成别页
        // 并派发 onPageSelected，那时 currentPage 已被改掉，照它对齐会停到错的一页上。
        val target = if (pendingRealignPage >= 0) pendingRealignPage else currentPage
        pendingRealignPage = -1
        val rv = binding.viewPager.getChildAt(0) as? RecyclerView ?: return
        rv.scrollToPosition(target)
        // 上面那次重排若让 ViewPager2 派发了 onPageSelected，currentPage 会漂到别页 → 拉回来
        // （与 onPageSelected 相同的副作用集合：断点续读 / 队列窗口 / 页码；无动画模式的锚点也要同步）
        if (currentPage != target) {
            currentPage = target
            if (animationMode == 0) animState.anchorPage = target
            lastTranslateClickMs = 0L
            scheduleSaveReadProgress(target)
            translationController?.onCurrentPageChanged()
            refreshOverlay()
        }
        applyPageVisual(target)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 趁布局还没跑（currentPage 还没被 resize 期间的 onPageSelected 改掉）先记下当前页
        pendingRealignPage = currentPage
        // 旋转/分屏后列宽变了：连续滚动缩放回 1×（与分页模式旋转后 fitCenter 复位同一语义）
        binding.webtoonZoom.resetZoom()
        applyBackground()
        applyAnimation()
        // ⚠️ 旋转/分屏会改变浮层窗口的系统栏内缩量，而**胶囊高度可能一点没变** → 不主动重推的话
        //    浮层那边没有重新校准的机会（提示条会带着旧内缩量偏上去压住胶囊，2026-10-03 修）
        pushNoticeTopBelowPill()
        // 横竖屏都是单页、翻译也不再按朝向禁用 → 旋转后无需重建 adapter，也不用停翻译队列
        refreshTranslationChrome()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            translationController?.trimMemoryCaches()
        }
    }

    override fun onDestroy() {
        pageVisualJob?.cancel()
        pageVisualJob = null
        adjacentPrewarmJob?.cancel()
        adjacentPrewarmJob = null
        flushReadProgress()
        val pendingFlush = progressFlushJob
        // 退出阅读器：停止前台队列并回退手动模式（章节后台任务保留）。
        // ⚠️ 提示统一在 onStop 里发（`isFinishing` 那条路径），这里**只兜底**：
        // Activity 正在销毁时弹的东西经常看不见
        cancelPendingManualTranslateClick()
        lastTranslateClickMs = 0L
        setTranslatingPulse(false)
        val wasActive = translationController?.translateMode?.value != ReaderTranslationController.MODE_MANUAL
        translationController?.let { c ->
            jobFinishedListener?.let { l -> c.removeJobFinishedListener(l) }
            jobFinishedListener = null
            // ⚠️ 只停前台队列 + 解除 UI 绑定，**保留章节后台任务**（用户要求关掉阅读器也继续翻）
            c.onReaderClosed(recreating = isChangingConfigurations)
        }
        // ⚠️ 关闭后再问一次 hub 能不能回收：任务跑完就再也没有 `chapterJobs` 发射了，
        // 只靠那个收集协程等不到这次机会 → 控制器（renderLru 预算 100MB）+ 页图数据源常驻到进程结束。
        // 有任务在跑时 `releaseIfIdle` 会自己判断并拒绝。
        if (::manga.isInitialized) {
            ReaderActivityRegistry.unregister(manga.translationKey, this)
            ReaderTranslationHub.onReaderClosed(manga.id, manga.translationKey)
        }
        // ⚠️ 必须清掉状态浮层：它是**进程级单例 + TYPE_APPLICATION_OVERLAY 系统窗口**，
        // 退出阅读器后「检测中…／翻译中…」会挂在桌面/其它页面上，且没有任何入口能消掉
        // （直到下一次翻译成功或失败）。翻译在途时退出阅读器就会触发。
        // ⚠️ 先清「正在超分…」的句柄表再 dismiss：`dismiss()` 会把芯片一起收走，
        // 但**不会**动我们这张表 —— 留着过期 id 没害处（id 永不复用），但没必要攒着。
        clearAllSrRunningChips()
        TranslationStatusOverlay.getInstance(this@MangaReaderActivity).dismiss()
        // 兜底：onStop 没发过（进程被杀/未走 onStop 的路径）而当时确实在自动翻 → 补一次（旋转重建不弹）
        if (wasActive && !pausedToManualNotified && !isChangingConfigurations) {
            showForceStoppedNotice(toManual = true)
        }
        // ⚠️ 释放本 Activity 自持的页数据源：PDF 的 `PdfRenderer` 占着 FD（有限资源）。
        //    控制器那份是**另一个实例**（它自己的 ownSource），在 `shutdownAll` 里释放 —— 两边各关各的。
        val closingSource = if (::source.isInitialized) source else null
        val finishingLifecycle = lifecycleScope.coroutineContext[kotlinx.coroutines.Job]
        com.moe.starflow.library.LibrarySessions.release {
            finishingLifecycle?.join()
            pendingFlush?.join()
            try { closingSource?.close() } finally { libraryUse.close() }
        }
        super.onDestroy()
    }

    /** 章节目录弹窗打开期间的实时刷新任务（关闭即结束）。 */
    private var chapterTocRefresh: Job? = null

    /** 「正在翻译」时翻译按钮的呼吸动画（结束/取消时停掉）。 */
    private var translatingPulse: AnimatorSet? = null

    /** ReaderAnim 日志限流（见 onPageScrolled：逐帧打日志会把 300 行日志窗口冲光）。 */
    private var lastAnimLogMs = 0L
    private var lastAnimLogPage = -1

    private val pageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
            // 滚动标记（连续）。回翻判定用「标记相对锚点」而非瞬时增量：
            // 瞬时增量（marker < prev）会在用户中途反向/松手时立刻翻转 isBackward → 折叠镜像瞬间
            // 跳到另一边。相对锚点判定只在 marker 越过 anchor、那次折叠归零（不可见）时才翻转 → 反向平滑。
            val marker = position + positionOffset
            // 锚点：仅在静止（吸附到整数）时更新为当前停留页；转场期间保持不变
            if (kotlin.math.abs(marker - kotlin.math.round(marker)) < 0.02f) {
                animState.anchorPage = currentPage
            }
            animState.isBackward = marker < animState.anchorPage
            // 导航进度 = 滚动标记 - 锚点（Kototoro resolveAdvancedNavigationProgress）
            animState.navigationProgress = (marker - animState.anchorPage).coerceIn(-1f, 1f)
            if (mode == 1 || animationMode >= 2) {
                // ⚠️ **不要每帧都打**：`onPageScrolled` 每帧回调一次（~8ms），I 级日志会把
                // `starflow.log` 的 300 行窗口几秒内冲光 —— 用户报"翻译没反应，日志里什么都没有"，
                // 根因就是翻译日志被打进来几秒后被这些刷屏挤掉了（排查时完全看不到真凶）。
                // 只在「翻到新页」或「停稳（offset≈0）」时打一条，并限流到 ≥250ms。
                val now = SystemClock.elapsedRealtime()
                val settled = positionOffset < 0.01f
                val pageChanged = position != lastAnimLogPage
                if ((pageChanged || settled) && now - lastAnimLogMs >= ANIM_LOG_MIN_MS) {
                    lastAnimLogPage = position
                    lastAnimLogMs = now
                    LogCollector.i(
                        "ReaderAnim",
                        "scroll p=$position off=$positionOffset marker=$marker nav=${animState.navigationProgress} " +
                            "anchor=${animState.anchorPage} mode=$mode anim=$animationMode bw=${animState.isBackward}"
                    )
                }
            }
        }

        override fun onPageSelected(position: Int) {
            currentPage = position.coerceIn(0, (source.size - 1).coerceAtLeast(0))
            // 无动画模式：选中后锚点同步到新页，避免下次拖拽时还把上一页钉在中心
            if (animationMode == 0) animState.anchorPage = currentPage
            scheduleSaveReadProgress(currentPage)
            // 翻页后重置双击判定窗口：否则「单击 → 翻页 → 300ms 内再单击」会被当成双击，
            // 直接取消翻译（连击状态在 Activity 这侧，controller 的 onCurrentPageChanged 管不到）
            cancelPendingManualTranslateClick()
            lastTranslateClickMs = 0L
            translationController?.onCurrentPageChanged()
            refreshOverlay()
            refreshTranslationChrome()
            applyPageVisual(currentPage)
        }
    }

    private fun applyDirection() {
        // Webtoon / 竖排 无左右方向概念
        if (mode == 3 || mode == 2) return
        val isRtl = mode == 1
        val dir = if (isRtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        binding.viewPager.layoutDirection = dir
        (binding.viewPager.getChildAt(0) as? androidx.recyclerview.widget.RecyclerView)?.layoutDirection = dir
    }

    private fun handleTap(x: Float, y: Float) {
        val w = binding.viewPager.width.toFloat()
        val h = binding.viewPager.height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (consumeChromeOrMenuTap(x, y, w, h)) return
        if (mode == 2) {
            // 竖排：点击上半=上一页，下半=下一页
            turnPage(if (y >= h / 2f) 1 else -1)
            return
        }
        val isRtl = mode == 1
        val goNext = if (isRtl) x < w / 2f else x >= w / 2f
        turnPage(if (goNext) 1 else -1)
    }

    /**
     * 单击的「非翻页」分区（分页 / Webtoon 共用），返回 true 表示这次点击已被消费、不要再翻页。
     * - 右上角（y 顶部 22% 且 x 右侧 28%）：弹出菜单
     * - 屏幕正中间的一格（Koto 九宫格的中格，横竖各三等分）：显隐上下 UI
     *
     * ⚠️ 只有**单击确认**（[GestureDetector.onSingleTapConfirmed]）才会走到这里：滑动翻页会把
     * 事件交给 ViewPager2/RecyclerView 并触发 ACTION_CANCEL，双击缩放走 onDoubleTap —— 两者都
     * 不会产生单击确认，所以不会误触；左右/上下翻页区也都在中格之外。
     */
    private fun consumeChromeOrMenuTap(x: Float, y: Float, w: Float, h: Float): Boolean {
        if (y < h * 0.22f && x > w * 0.72f) {
            showMenu()
            return true
        }
        if (isCenterTapZone(x, y, w, h)) {
            toggleChrome()
            return true
        }
        return false
    }

    /** 屏幕正中间一格的判定（Koto 九宫格：横竖各三等分取中格）。 */
    private fun isCenterTapZone(x: Float, y: Float, w: Float, h: Float): Boolean =
        x >= w / 3f && x < w * 2f / 3f && y >= h / 3f && y < h * 2f / 3f

    /** 点屏幕中间：切换上下 UI 显隐（一直保持，无自动恢复）。 */
    private fun toggleChrome() {
        chromeHidden = !chromeHidden
        lastInteractionMs = SystemClock.elapsedRealtime()
        applyChromeVisibility()
    }

    /**
     * 应用上下 UI 显隐（淡入淡出）。翻译浮层组与**独立的超分浮层组**各有自己的显隐约束，
     * 显示前先让 [refreshTranslationChrome] 把它们定到位，不该显示的就不参与淡入。
     */
    private fun applyChromeVisibility() {
        if (!chromeHidden) refreshTranslationChrome()
        // 本就不显示的（Webtoon / 未译页 / 超分关闭）不参与动画，否则会把它强行淡出来
        val shown = listOf(binding.translateGroup, binding.srGroup)
            .filter { it.visibility == View.VISIBLE }
        for (v in chromeViews() + shown) {
            if (chromeHidden) fadeOutChrome(v) else fadeInChrome(v)
        }
    }

    /** 固定四件套：顶部返回 / 菜单 / 页码 + 底部进度条（翻译浮层组按页状态单独判定）。 */
    private fun chromeViews(): List<View> = listOf(
        binding.btnBack, binding.btnMenu, binding.tvPageIndicator, binding.bottomProgress,
    )

    /** 淡出并在结束后置 GONE —— ⚠️ 只把 alpha 打到 0 的话控件**仍然可点**（会误触到看不见的按钮）。 */
    private fun fadeOutChrome(v: View) {
        // 淡出的 160ms 里控件还在屏上（alpha 渐到 0），期间点上去仍会触发返回/菜单/翻译 ——
        // 必须**立刻**关掉可交互（GONE 要等动画结束才设得上）。禁用后可点控件只吞事件不响应，
        // 所以这段窗口最多丢一次点击，不会误触发任何动作。
        setChromeInteractive(v, false)
        v.animate().cancel()
        v.animate().alpha(0f).setDuration(CHROME_FADE_MS)
            // 动画被新动画打断时 end action 也会跑，用「已确实淡到 0」兜住，避免提前 GONE
            .withEndAction { if (chromeHidden && v.alpha == 0f) v.visibility = View.GONE }
            .start()
    }

    private fun fadeInChrome(v: View) {
        v.animate().cancel()
        v.alpha = 0f
        v.visibility = View.VISIBLE
        setChromeInteractive(v, true)
        v.animate().alpha(1f).setDuration(CHROME_FADE_MS).start()
    }

    /**
     * 递归开关整棵子树的 `isEnabled`（含 SubView 上的可点控件：返回/菜单在 FrameLayout 里，
     * 上一页/下一页与三个翻译按钮是各容器里的叶子）。禁用而不是改 `isClickable`：恢复时把
     * clickable 一律置 true 会让原本**不可点**的层开始吞事件，反而挡住底下翻页器的手势。
     */
    private fun setChromeInteractive(v: View, interactive: Boolean) {
        v.isEnabled = interactive
        if (v is ViewGroup) for (i in 0 until v.childCount) setChromeInteractive(v.getChildAt(i), interactive)
    }

    private fun onInteraction() {
        lastInteractionMs = SystemClock.elapsedRealtime()
    }

    private fun turnPage(delta: Int) {
        if (mode == 3) return // webtoon 用滚动，不含自动翻页
        val clamped = (currentPage + delta).coerceIn(0, (source.size - 1).coerceAtLeast(0))
        binding.viewPager.setCurrentItem(clamped, animationSupportsAnim())
    }

    /** 动画开关：无动画(0)时点击/自动翻页直接跳（setCurrentItem 无平滑），其余模式走 transformer 补间。 */
    private fun animationSupportsAnim(): Boolean = animationMode != 0

    private fun goToPage(page: Int) {
        val p = page.coerceIn(0, (source.size - 1).coerceAtLeast(0))
        // 显式跳页后，尺寸变化前记下的「待对齐页」已过期（见 realignPagerAfterResize）
        pendingRealignPage = -1
        if (mode == 3) {
            // Webtoon：定位到顶部（scrollToPosition 不保证贴顶）；锚定目标页防止短页布局回调把焦点拽走。
            // 若跳到另一章（切章按钮/章节目录/翻译记录），先把列表范围切换到目标章再定位章内下标。
            binding.webtoonList.stopScroll()
            val adapter = binding.webtoonList.adapter as? WebtoonAdapter
            if (adapter != null && !adapter.containsGlobalPage(p)) {
                val range = progressScopeForPage(p).pageRange(source.size)
                val chapStart = if (range.isEmpty()) 0 else range.first
                val chapCount = if (range.isEmpty()) 0 else range.last - range.first + 1
                webtoonVisiblePages = emptyList()
                binding.webtoonZoom.resetZoom()
                adapter.setPageRange(chapStart, chapCount)
            }
            val localPos = adapter?.localPosition(p)?.takeIf { it != RecyclerView.NO_POSITION } ?: 0
            pinnedWebtoonPage = p
            (binding.webtoonList.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(localPos, 0)
            currentPage = p
            cancelPendingManualTranslateClick()
            lastTranslateClickMs = 0L
            scheduleSaveReadProgress(p)
            refreshOverlay()
            refreshTranslationChrome()
            translationController?.prewarmWebtoon(p)
            translationController?.onCurrentPageChanged()
            return
        }
        if (binding.viewPager.currentItem != p) {
            binding.viewPager.setCurrentItem(p, false)
        } else {
            currentPage = p
            refreshOverlay()
        }
    }

    // ===== 覆盖层 =====

    private fun setupOverlays() {
        binding.btnBack.setOnClickListener { finish() }
        // 底部进度条两侧的箭头 = **切章**（用户口径）：不再是上一页/下一页。
        // 翻页改由滑动 / 点击左右（竖排为上下）半屏完成；到头给「当前已是第一/最后一章」提示。
        binding.btnPrev.setOnClickListener { switchChapter(-1) }
        binding.btnNext.setOnClickListener { switchChapter(1) }
        binding.btnMenu.setOnClickListener { showMenu() }
        // 顶部页码胶囊带章节信息，点它打开章节目录（与小说阅读器的顶部章名同一个入口语义）
        binding.tvPageIndicator.setOnClickListener { openChapterDialog() }
        // 首次布局、旋转和分屏缩放后按实际窗口宽度重排；当前页不变时也必须更新。
        // 监听根布局，同时覆盖分页与 Webtoon，且只刷新胶囊，不触发切章提示或进度计算。
        binding.root.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or_, _ ->
            if (r - l > 0 && r - l != or_ - ol) refreshPageIndicator()
        }
        // ⚠️ 提示条要**紧贴**胶囊下沿 → 按**实测**的胶囊下沿推给浮层，不猜固定 dp
        //    （猜的在小字号下留一条缝、在大字号下把胶囊压住）。胶囊自己高度变了（换章、标题换行）
        //    也要重推 —— 只在 `bottom` 真的变了时才推，避免每帧刷窗口布局。
        binding.tvPageIndicator.addOnLayoutChangeListener { _, _, _, _, b, _, _, _, ob ->
            if (b != ob) pushNoticeTopBelowPill()
        }

        // 分页进度：只注册一次（applyPager 会重建 adapter，但回调挂在 viewPager 上，无需重复注册）
        binding.viewPager.registerOnPageChangeCallback(pageChangeCallback)
        // ⚠️ 视口尺寸变化（旋转 / 分屏 / 折叠）后必须重新对齐分页器。
        // ViewPager2 内部的 RecyclerView 把滚动位置按**像素**保留，旧视口下的偏移量在新视口里
        // 不再落在页边界上 → 画面停在两页之间（各露半张），要等用户点一下/滑一下触发真实滚动
        // 才吸附回来。原先靠「旋转时重建 adapter」隐式兜住（换 adapter → 整体重绑 + 重新吸附），
        // 单页重构去掉那条链后就暴露了。这里在布局完成后显式补回来（旧尺寸为 0 = 首次布局，跳过）。
        binding.viewPager.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or_, ob ->
            if (r - l == or_ - ol && b - t == ob - ot) return@addOnLayoutChangeListener
            if (or_ - ol == 0 || ob - ot == 0) return@addOnLayoutChangeListener
            realignPagerAfterResize()
        }
        // Webtoon：行高是按「绑定那一刻的 View 宽度」钉死的，视口宽度一变（旋转/分屏）旧值就失真
        // （图片按错误宽高比 fitCenter，两侧留白带），必须重绑让适配器按新宽度重算。
        // ⚠️ 监听**缩放容器**而不是列表：列表宽度现在还会随「整列缩放」变化，
        //    用它判断会把缩放提交误当成旋转再重绑一次。
        // 只注册一次；重绑后宽度不变 → 不会再次触发，无循环风险。
        binding.webtoonZoom.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or_, _ ->
            if (r - l != or_ - ol && mode == 3) {
                val a = binding.webtoonList.adapter ?: return@addOnLayoutChangeListener
                if (a.itemCount > 0) a.notifyItemRangeChanged(0, a.itemCount)
                translationController?.prewarmWebtoon(currentPage)
            }
        }
        // 整列缩放。⚠️ 捏合期间**逐帧真换列宽**（不做 transform 预览，否则缩小会在上下露出背景 =
        // 用户报的"黑屏"）：每一帧先把可见页行高按新列宽重算（只改 layoutParams，不重绑/解码），
        // 再按手指下方那一页预滚；松手后才重绑，按最终宽度重新解码 + 预热译图。
        binding.webtoonZoom.anchorProvider = ::webtoonAnchor
        binding.webtoonZoom.onZoomPreview = { newZoom, heightRatio, focusY, anchor ->
            if (mode == 3 && anchor != null && anchor.page >= 0) {
                val newWidth = (binding.webtoonZoom.width * newZoom).roundToInt().coerceAtLeast(1)
                (binding.webtoonList.adapter as? WebtoonAdapter)?.repinItemHeights(newWidth)
                scrollWebtoonToAnchor(focusY, heightRatio, anchor)
            }
        }
        binding.webtoonZoom.onZoomCommitted = { _ ->
            val a = binding.webtoonList.adapter
            if (a != null && a.itemCount > 0) a.notifyItemRangeChanged(0, a.itemCount)
            updateFromWebtoonScroll(userScrolled = false)
            translationController?.prewarmWebtoon(currentPage)
            translationController?.onCurrentPageChanged()
        }
        // 手势：仿真记录折线触点（返回 false 不打断手势）
        binding.viewPager.setOnTouchListener { _, e ->
            if (animationMode == 3 && mode != 3) {
                val size = if (mode == 2) binding.viewPager.width.toFloat() else binding.viewPager.height.toFloat()
                if (size > 0f) {
                    animState.foldStartFraction = ((if (mode == 2) e.x else e.y) / size).coerceIn(0f, 1f)
                }
            }
            false
        }
        // 高级动画：保证叠放绘制顺序——按 translationZ 升序画（z 高者后画=在上层）。
        // ViewPager2 重叠页的 z 排序不可靠，显式设置绘制回调后封面/卷曲的「上/下层」才稳定
        (binding.viewPager.getChildAt(0) as? androidx.recyclerview.widget.RecyclerView)?.setChildDrawingOrderCallback(
            object : androidx.recyclerview.widget.RecyclerView.ChildDrawingOrderCallback {
                override fun onGetChildDrawingOrder(count: Int, i: Int): Int {
                    if (count <= 1) return i
                    val rv = binding.viewPager.getChildAt(0) as? androidx.recyclerview.widget.RecyclerView ?: return i
                    return (0 until count).sortedBy { rv.getChildAt(it).translationZ }[i]
                }
            }
        )
        // Webtoon 滚动进度与翻译停稳调度：滚动时更新焦点页/可见页/进度条/lastReadPage，停稳后通知队列
        binding.webtoonList.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                webtoonScrollState = newState
                if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING) {
                    pinnedWebtoonPage = -1
                } else if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) {
                    updateFromWebtoonScroll(userScrolled = false)
                    translationController?.onCurrentPageChanged()
                }
            }

            override fun onScrolled(rv: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 && webtoonScrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING) {
                    pinnedWebtoonPage = -1
                }
                updateFromWebtoonScroll(userScrolled = dy != 0)
            }
        })
        // Webtoon 点击 = 按 80% 视口高度平滑步进（仅底板进度条长按才弹当前章页面选择，页面自身不触发长按选页）
        webtoonTapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (mode != 3) return false
                webtoonTapToPage(e.y, e.x)
                return true
            }
        }).apply {
            setIsLongpressEnabled(false)
        }
        binding.webtoonList.setOnTouchListener { _, e ->
            webtoonTapDetector?.onTouchEvent(e)
            false // 不消费，交给 RecyclerView 正常滚动
        }

        // 进度条是**章内**坐标 → 寻页时换算回全书页号（见 [progressScope]）
        binding.readerProgress.onSeek = { page -> goToPage(progressScope().globalPage(page)) }
        binding.readerProgress.onLongPress = {
            lastInteractionMs = SystemClock.elapsedRealtime()
            openPagePreview()
        }
    }

    /** 滚动后：按视口中心/最大可见面积同步焦点页与可见页列表，刷新 UI/进度/译图预热并唤醒翻译队列。 */
    private fun updateFromWebtoonScroll(userScrolled: Boolean = false) {
        if (mode != 3) return
        val rv = binding.webtoonList
        val adapter = rv.adapter as? WebtoonAdapter ?: return
        val lm = rv.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        if (first == androidx.recyclerview.widget.RecyclerView.NO_POSITION) return
        val spans = ArrayList<WebtoonViewportPolicy.VisibleItemSpan>(rv.childCount)
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            val pos = rv.getChildAdapterPosition(child)
            if (pos == androidx.recyclerview.widget.RecyclerView.NO_POSITION) continue
            spans.add(WebtoonViewportPolicy.VisibleItemSpan(adapter.globalPage(pos), child.top, child.bottom))
        }
        val snapshot = WebtoonViewportPolicy.resolveViewport(
            items = spans,
            viewportHeight = rv.height,
            pageCount = source.size,
            fallbackPage = adapter.globalPage(first),
            pinnedPage = if (userScrolled) -1 else pinnedWebtoonPage,
        )
        if (pinnedWebtoonPage >= 0 && pinnedWebtoonPage !in snapshot.visiblePages) {
            pinnedWebtoonPage = -1
        }
        val pageChanged = snapshot.focusPage != currentPage
        val visibleChanged = snapshot.visiblePages != webtoonVisiblePages
        webtoonVisiblePages = snapshot.visiblePages
        if (pageChanged) {
            currentPage = snapshot.focusPage
            cancelPendingManualTranslateClick()
            lastTranslateClickMs = 0L
            scheduleSaveReadProgress(currentPage)
            refreshOverlay()
            refreshTranslationChrome()
        }
        if (pageChanged || visibleChanged) {
            // 只预热当前位置上下几页 + 当前屏幕可见页：Webtoon 可能上百页，一次渲染全部会爆内存
            translationController?.prewarmWebtoon(currentPage)
            translationController?.onCurrentPageChanged()
        }
    }

    /** Webtoon：把当前位置附近几页重绑（译图渲染完成后刷上去）。
     *  ⚠️ 必须并入**当前可见页范围**：预热的中心是首个可见页，遇到一屏装得下 3 页以上的短页时，
     *  屏幕尾部会落出 ±半径 之外 —— 只按中心重绑，那几页在切回「原图」后仍停在旧译图上。 */
    private fun refreshWebtoonRange(center: Int) {
        val adapter = binding.webtoonList.adapter as? WebtoonAdapter ?: return
        if (adapter.itemCount <= 0) return
        val radius = ReaderTranslationController.WEBTOON_PREWARM_RADIUS
        val centerLocal = adapter.localPosition(center)
        var from = if (centerLocal != RecyclerView.NO_POSITION) centerLocal - radius else Int.MAX_VALUE
        var to = if (centerLocal != RecyclerView.NO_POSITION) centerLocal + radius else Int.MIN_VALUE
        val lm = binding.webtoonList.layoutManager as? LinearLayoutManager
        val first = lm?.findFirstVisibleItemPosition() ?: androidx.recyclerview.widget.RecyclerView.NO_POSITION
        val last = lm?.findLastVisibleItemPosition() ?: androidx.recyclerview.widget.RecyclerView.NO_POSITION
        if (first != androidx.recyclerview.widget.RecyclerView.NO_POSITION &&
            last != androidx.recyclerview.widget.RecyclerView.NO_POSITION
        ) {
            from = minOf(from, first)
            to = maxOf(to, last)
        }
        if (from > to) return
        val clampedFrom = from.coerceIn(0, adapter.itemCount - 1)
        val clampedTo = to.coerceIn(clampedFrom, adapter.itemCount - 1)
        for (p in clampedFrom..clampedTo) adapter.notifyItemChanged(p)
    }

    /**
     * Webtoon 点击：点下半屏/上半屏按 80% 视口高度平滑滚动（保留 20% 重叠区，长页不会整张跳过）；
     * 中间一格=显隐 UI，右上角=菜单。
     *
     * ⚠️ 触摸坐标是**列表坐标**（整列放大后列表比视口宽），而分区必须按**视口**算：
     *    减去横向滚动量，宽度取缩放容器宽度 —— 否则放大后「右上角菜单」「中间格」都会整体右移。
     */
    private fun webtoonTapToPage(y: Float, x: Float) {
        val w = binding.webtoonZoom.width.toFloat()
        val h = binding.webtoonZoom.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val viewportX = x - binding.webtoonZoom.scrollX
        if (consumeChromeOrMenuTap(viewportX, y, w, h)) return
        val rv = binding.webtoonList
        val adapter = rv.adapter ?: return
        if (adapter.itemCount <= 0) return
        val dy = WebtoonViewportPolicy.tapScrollDeltaPx(
            viewportHeight = rv.height.takeIf { it > 0 } ?: h.roundToInt(),
            forward = y >= h / 2f,
        )
        if (dy == 0) return
        pinnedWebtoonPage = -1
        rv.smoothScrollBy(0, dy)
        lastInteractionMs = SystemClock.elapsedRealtime()
    }

    /**
     * 连续滚动在 `focusY` 处的阅读锚点：**手指下方那一页** + 页内比例 + 该页当前像素高度。
     *
     * ⚠️ 必须按手指选页：一屏可能同时出现两页（短页/放大前），取「首个可见页」会让缩放中心
     *    偏到上一页去；高度也要一起带上，提交发生在布局之前，宿主只能按
     *    `高度 × 缩放比` 推算新位置（等布局完再问就已经晚一帧）。
     */
    private fun webtoonAnchor(focusY: Float): WebtoonZoomView.Anchor? {
        val rv = binding.webtoonList
        val lm = rv.layoutManager as? LinearLayoutManager ?: return null
        // 找手指正下方的那一页
        var hit: View? = null
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            if (child.height <= 0) continue
            if (focusY < child.top || focusY >= child.bottom) continue
            if (rv.getChildAdapterPosition(child) == RecyclerView.NO_POSITION) continue
            hit = child
            break
        }
        val view = hit ?: lm.findViewByPosition(lm.findFirstVisibleItemPosition()) ?: return null
        val page = rv.getChildAdapterPosition(view)
        if (page == RecyclerView.NO_POSITION) return null
        val height = view.height
        val fraction = if (height > 0) ((focusY - view.top).toFloat() / height).coerceIn(0f, 1f) else 0f
        return WebtoonZoomView.Anchor(page, fraction, height)
    }

    /**
     * 把列表滚到「手指下方那一页的同一比例点仍在 [focusY]」的位置（缩放过程中每帧调用）。
     *
     * 该页新高度 = 当前行高 × [heightRatio]；页顶屏幕位置 = 手指y - 比例 × 新行高。
     *
     * ⚠️ **必须在内容两端做钳制**：手指锚定允许页顶跑到视口上方/下方，但在书首/书尾继续按它算
     *    会把内容滚到起点之前（上方留白）或终点之后（下方留白）—— 那正是"松手后上下黑边"的来源。
     */
    private fun scrollWebtoonToAnchor(focusY: Float, heightRatio: Float, anchor: WebtoonZoomView.Anchor) {
        val rv = binding.webtoonList
        val lm = rv.layoutManager as? LinearLayoutManager ?: return
        val newHeight = anchor.heightPx * heightRatio
        var offset = focusY - anchor.fraction * newHeight
        val count = rv.adapter?.itemCount ?: 0
        when (anchor.page) {
            // 书首：页顶不能停在视口顶之下（起点之上留白）；允许为负（放大时页顶被推到屏幕外）
            0 -> if (offset > 0f) offset = 0f
            // 书尾：页底不能停在视口底之上（终点之下留白）
            count - 1 -> {
                val bottomAligned = rv.height - newHeight
                if (offset < bottomAligned) offset = bottomAligned
            }
        }
        lm.scrollToPositionWithOffset(anchor.page, offset.roundToInt())
    }

    /**
     * 顶部胶囊文案：**章名超宽时只截章名，页码永远完整**。
     *
     * 以前直接用 `wrap_content` 拼「章名 · 页/共页」：章名一长（网文/日漫的回目动辄十几个字），
     * 胶囊横向撑到左右两个圆钮底下，把返回/菜单挡住（用户反馈）。
     * 宽度预算见 [ReaderPillLayout]；`maxWidth` 兜底，章名再长也只会被省略号截断。
     */
    private fun chapterPillText(chapter: MangaChapter): CharSequence {
        val title = mangaChapterLabel(this, chapter)
        val page = (currentPage - chapter.startPage + 1).coerceAtLeast(1)
        val pages = getString(R.string.reader_page_indicator_chapter, "", page, chapter.pageCount)
        val view = binding.tvPageIndicator
        // 优先用窗口实际宽度：分屏/小窗下 displayMetrics 未必等于本窗口的可用宽度，
        // 取错会让 maxWidth 偏大，章名仍可能压到两侧按钮底下。
        val widthPx = binding.root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val density = resources.displayMetrics.density
        if (widthPx <= 0 || density <= 0f) {
            return getString(R.string.reader_page_indicator_chapter, title, page, chapter.pageCount)
        }
        val maxPill = ReaderPillLayout.maxPillWidthPx(widthPx, density)
        if (pillMaxWidthPx != maxPill) {
            pillMaxWidthPx = maxPill
            view.maxWidth = maxPill
        }
        val budget = ReaderPillLayout.titleBudgetPx(
            maxPill,
            view.paint.measureText(pages),
            view.paddingStart,
            view.paddingEnd,
        )
        val fitted = TextUtils.ellipsize(title, view.paint, budget, TextUtils.TruncateAt.END)
        return getString(R.string.reader_page_indicator_chapter, fitted, page, chapter.pageCount)
    }

    private fun refreshPageIndicator() {
        // 顶部胶囊 = 章标题 · 章内第几页/本章共几页（用户口径：页码组件也要有章节信息）。
        // 章标题走 mangaChapterLabel（有文件夹名就显示它），与目录弹窗/翻译面板同一份
        val chapter = currentChapter()
        binding.tvPageIndicator.text = if (chapter != null) {
            chapterPillText(chapter)
        } else {
            getString(R.string.reader_page_indicator, currentPage + 1, source.size)
        }
    }

    private fun refreshOverlay() {
        pageDebug?.onPageChanged()
        refreshPageIndicator()
        // 进度条 = **当前章**口径（拖拽寻页 / 绿条 / 紫条都只表达本章），与胶囊的
        // 「章内第几页 / 本章共几页」同一个坐标系。整本口径下几百页挤在一条线上，一像素好几页，
        // 拖起来落不准（用户口径：按当前章节选择移动跳转，不是所有章节）。
        val scope = progressScope()
        binding.readerProgress.setPage(scope.localPage(currentPage), scope.pageCount)
        // 翻页也可能跨了章（Webtoon 那条路只走到这里）→ 绿条/紫条的章内区间跟着重算
        refreshProgressMarks(scope)
        // 换章时用 app 内提示条告知当前章（进度条按章走，归零不该被当成丢进度）
        notifyChapterIfChanged()
    }

    // ===== 阅读器内嵌翻译 =====

    /** 右下角翻译浮层组接线（逻辑走 ReaderTranslationController）。 */
    private fun setupTranslationUi() {
        // 先按当前模式收一次浮层组：启动即 Webtoon 时不能等到 load() 返回才隐藏，
        // 否则开屏几十毫秒内右下角会闪一个翻译按钮（此时点它只会弹"该模式不支持"）
        refreshTranslationChrome()
        val controller = translationController ?: return
        binding.btnTranslate.setOnClickListener { onTranslateButtonTapped() }
        binding.btnTranslate.setOnLongClickListener {
            showTranslateModePopup()
            true
        }
        // 翻译成功页三态循环（译文/原文/纯原图）；OCR-only 页两态切换（原文/纯原图）。
        // Webtoon 没有单页三态（连续滚动下"当前页"语义不唯一），整屏切换改由阅读模式分段器
        // 上「连续滑动」按钮的两态控制（见 ReaderMenuSheet），本按钮在 Webtoon 下整组隐藏。
        binding.btnToggleTranslate.setOnClickListener {
            // 图片接口没有坐标时三态没有可切换的图，按钮改为打开整段译文。
            val imageText = controller.imageTextOf(currentPage)
            if (imageText != null) {
                showImageTextDialog(imageText)
            } else {
                // ⚠️ 三态切换**不要旋转**（用户口径：三态别用旋转、重新翻译才用旋转）
                controller.cycleVisual(currentPage)
            }
        }
        // 失败页：感叹号 → 小气泡显示失败原因（不弹窗）
        binding.btnFailTranslate.setOnClickListener { showFailBubble() }
        // 超分三件套（与翻译三件套对称，都在 [refreshTranslationChrome] 里统一定显隐）：
        //   · 超分 / 重新超分 —— 无条件跑一次
        //   · 原图 ⇄ 超分底图 —— 瞬时切换，不挂进度提示
        //   · 删除本页超分结果 —— 二次确认
        // ⚠️ 提示一律走 **app 状态浮层**（用户口径："应该也用 app 系统提示，不要用手机底部 Toast"）。
        binding.btnSrPage.setOnClickListener { onSrEnhanceClicked() }
        binding.btnSrToggle.setOnClickListener { onSrToggleClicked() }
        binding.btnSrClear.setOnClickListener { onSrClearClicked() }
        // 清除本页译文：**必须先二次确认**（用户口径：所有删除/清空操作都要确认）
        binding.btnClearTranslate.setOnClickListener { confirmClearPage(currentPage) }
        // 右下角按钮组 + 底部左右翻页键：按下缩放反馈（原先点了完全没有视觉反馈）
        attachPressFeedback(
            // 并集：master 补了 btnClearTranslate，超分线补了超分三件套（2026-09-30 合并）
            binding.btnClearTranslate, binding.btnTranslate, binding.btnToggleTranslate, binding.btnFailTranslate,
            binding.btnSrPage, binding.btnSrToggle, binding.btnSrClear, binding.btnPrev, binding.btnNext,
        )
        applyPageImageSource()
    }

    /**
     * 手动空闲时先等一个双击窗口：单击照常翻当前页，双击则直接开启自动模式。
     * 已有任务时不延迟，继续保留单击提示、双击取消的既有行为。
     */
    private fun onTranslateButtonTapped() {
        if (activeDebugEngine() != null) {
            // 调试模式下按钮是「当前页调试」入口：单击直接打开；双击是自动模式的快捷手势，
            // 这里先关掉调试窗再提示，避免用户以为「双击没反应」。
            val now = SystemClock.elapsedRealtime()
            val isDouble = now - lastTranslateClickMs <= DOUBLE_CLICK_MS
            lastTranslateClickMs = if (isDouble) 0L else now
            if (isDouble) {
                pageDebug?.close()
                notifyUser(getString(R.string.manga_debug_requires_off))
            } else {
                tryDebugCurrentPage()
            }
            return
        }
        val controller = translationController ?: return
        LogCollector.d(
            "ReaderTranslate",
            "翻译按钮点击：page=$currentPage mode=$mode"
        )

        val now = SystemClock.elapsedRealtime()
        val pending = pendingManualTranslateClick
        if (pending != null) {
            val isDouble = now - pendingManualTranslateClickMs <= DOUBLE_CLICK_MS
            cancelPendingManualTranslateClick()
            if (isDouble) {
                lastTranslateClickMs = 0L
                performTranslateButtonClick(controller, isDouble = true)
                return
            }
            // 主线程延迟回调若被阻塞，补交已经超时的第一次单击，再处理这一次。
            lastTranslateClickMs = now - DOUBLE_CLICK_MS - 1L
            performTranslateButtonClick(controller, isDouble = false)
        }

        if (controller.canStartAutoFromTranslateButton()) {
            lastTranslateClickMs = 0L
            val action = object : Runnable {
                override fun run() {
                    if (pendingManualTranslateClick !== this) return
                    pendingManualTranslateClick = null
                    pendingManualTranslateClickMs = 0L
                    if (isFinishing || isDestroyed) return
                    val currentController = translationController ?: return
                    performTranslateButtonClick(currentController, isDouble = false)
                }
            }
            pendingManualTranslateClick = action
            pendingManualTranslateClickMs = now
            binding.btnTranslate.postDelayed(action, DOUBLE_CLICK_MS)
            return
        }

        val isDouble = now - lastTranslateClickMs <= DOUBLE_CLICK_MS
        lastTranslateClickMs = if (isDouble) 0L else now
        performTranslateButtonClick(controller, isDouble)
    }

    private fun cancelPendingManualTranslateClick() {
        pendingManualTranslateClick?.let { action ->
            if (::binding.isInitialized) binding.btnTranslate.removeCallbacks(action)
        }
        pendingManualTranslateClick = null
        pendingManualTranslateClickMs = 0L
    }

    private fun showTranslateModePopup() {
        if (activeDebugEngine() != null) {
            notifyUser(getString(R.string.manga_debug_requires_off))
            return
        }
        val controller = translationController ?: return
        cancelPendingManualTranslateClick()
        lastTranslateClickMs = 0L
        dismissTranslateModePopup()
        translateModePopup = ReaderTranslateModePopup.show(
            anchor = binding.btnTranslate,
            selectedMode = controller.translateMode.value,
            ocrOnly = controller.isOcrOnlyMode(),
        ) { mode ->
            translateModePopup = null
            applyQuickTranslateMode(mode)
        }
    }

    private fun dismissTranslateModePopup() {
        translateModePopup?.dismiss()
        translateModePopup = null
    }

    private fun applyQuickTranslateMode(mode: Int) {
        val controller = translationController ?: return
        if (mode != ReaderTranslationController.MODE_MANUAL && activeDebugEngine() != null) {
            notifyUser(getString(R.string.manga_debug_requires_off))
            return
        }
        val wasActive = controller.translateMode.value != ReaderTranslationController.MODE_MANUAL ||
            controller.busySource() == BusySource.PAGE_MODE
        if (mode == ReaderTranslationController.MODE_MANUAL) {
            if (wasActive) {
                controller.cancelBusy(BusySource.PAGE_MODE)
                setTranslatingPulse(false)
                TranslationStatusOverlay.getInstance(this).dismiss()
                notifyUser(getString(
                    if (controller.isOcrOnlyMode()) R.string.reader_ocr_force_stopped_to_manual
                    else R.string.reader_translate_force_stopped_to_manual
                ))
            }
        } else {
            controller.setMode(mode)
        }
        refreshTranslationChrome()
        refreshProgressTranslation()
    }

    private data class ReaderActionOption(
        val title: CharSequence,
        val subtitle: CharSequence? = null,
        val accent: Boolean = false,
        val enabled: Boolean = true,
        val onClick: () -> Unit,
    )

    /**
     * 统一竖排选项卡片弹窗（参照 `dialog_reader_download.xml` 与 `ReaderDialogs` 规范）：
     * - 顶部标题 + 摘要 + 可选勾选区；
     * - 每个动作占一整行（主标题 + 灰色副说明 + 1dp 分隔线），彻底杜绝 3 按钮竖排错序与误触；
     * - 底部系统按钮栏仅保留 1 个取消/关闭按钮。
     */
    private fun showReaderActionSheet(
        title: CharSequence,
        message: CharSequence? = null,
        extraHeaderView: ((android.content.Context, android.widget.LinearLayout) -> Unit)? = null,
        options: List<ReaderActionOption>,
        cancelTextRes: Int = R.string.cancel,
        onBuildComplete: ((AlertDialog, List<android.widget.LinearLayout>) -> Unit)? = null,
    ) {
        val dark = isDarkBackground()
        val themed = ReaderDialogs.context(this, dark)
        val dp = resources.displayMetrics.density
        val padH = (18 * dp).toInt()
        val root = android.widget.LinearLayout(themed).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(padH, (18 * dp).toInt(), padH, (4 * dp).toInt())
        }
        val titleView = android.widget.TextView(themed).apply {
            text = title
            textSize = 16.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ReaderDialogs.LABEL_LIGHT)
        }
        root.addView(titleView)
        if (!message.isNullOrBlank()) {
            val msgView = android.widget.TextView(themed).apply {
                text = message
                textSize = 13.5f
                setTextColor(ReaderDialogs.SUB_LIGHT)
                setLineSpacing(2 * dp, 1f)
                setPadding(0, (6 * dp).toInt(), 0, (10 * dp).toInt())
            }
            root.addView(msgView)
        } else {
            titleView.setPadding(0, 0, 0, (10 * dp).toInt())
        }
        extraHeaderView?.invoke(themed, root)

        fun addDivider() {
            val div = View(themed).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    (1 * dp).toInt().coerceAtLeast(1),
                )
                setBackgroundColor(if (dark) ReaderDialogs.DIVIDER_DARK else ReaderDialogs.DIVIDER_LIGHT)
            }
            root.addView(div)
        }

        val maxScrollHeight = (resources.displayMetrics.heightPixels * 0.72f).toInt().coerceAtLeast((240 * dp).toInt())
        val scrollWrap = object : android.widget.ScrollView(themed) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = View.MeasureSpec.makeMeasureSpec(maxScrollHeight, View.MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            addView(
                root,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

        val rippleAttr = android.util.TypedValue()
        themed.theme.resolveAttribute(android.R.attr.selectableItemBackground, rippleAttr, true)
        val dialog = AlertDialog.Builder(themed)
            .setView(scrollWrap)
            .setNegativeButton(cancelTextRes, null)
            .create()

        val rowViews = ArrayList<android.widget.LinearLayout>(options.size)
        if (options.isNotEmpty()) addDivider()
        options.forEachIndexed { idx, opt ->
            val row = android.widget.LinearLayout(themed).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding((4 * dp).toInt(), (13 * dp).toInt(), (4 * dp).toInt(), (13 * dp).toInt())
                isClickable = true
                isFocusable = true
                isEnabled = opt.enabled
                alpha = if (opt.enabled) 1f else 0.42f
                if (rippleAttr.resourceId != 0) setBackgroundResource(rippleAttr.resourceId)
            }
            val rowTitle = android.widget.TextView(themed).apply {
                text = opt.title
                textSize = 15f
                if (opt.accent) {
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(0xFF55AEEA.toInt())
                } else {
                    setTextColor(ReaderDialogs.LABEL_LIGHT)
                }
            }
            row.addView(rowTitle)
            if (!opt.subtitle.isNullOrBlank()) {
                val rowSub = android.widget.TextView(themed).apply {
                    text = opt.subtitle
                    textSize = 12f
                    setTextColor(ReaderDialogs.SUB_LIGHT)
                    setPadding(0, (2 * dp).toInt(), 0, 0)
                }
                row.addView(rowSub)
            }
            row.setOnClickListener {
                if (!row.isEnabled) return@setOnClickListener
                dialog.dismiss()
                opt.onClick()
            }
            root.addView(row)
            rowViews += row
            if (idx < options.lastIndex) addDivider()
        }

        dialog.show()
        ReaderDialogs.style(dialog, dark)
        ReaderDialogs.tintCustomView(root, dark)
        onBuildComplete?.invoke(dialog, rowViews)
    }

    private fun performTranslateButtonClick(controller: ReaderTranslationController, isDouble: Boolean) {
        // 单击时：若当前页是「部分完成」或「失败但已保留 OCR」，弹出竖排选项卡片选择重试方式
        if (!isDouble && !controller.isOcrOnlyMode() && controller.busySource() == BusySource.NONE) {
            val page = currentPage
            val info = controller.retryInfoOf(page)
            if (info.state == ImportedPageTranslation.STATE_PARTIAL && info.failedCount > 0) {
                showReaderActionSheet(
                    title = getString(R.string.reader_retry_dialog_title, displayPageNumber(page)),
                    message = getString(
                        R.string.reader_retry_partial_msg,
                        info.translatedCount,
                        info.translatedCount + info.failedCount,
                        info.failedCount,
                    ),
                    options = listOf(
                        ReaderActionOption(
                            title = getString(R.string.reader_retry_only_failed_title),
                            subtitle = getString(R.string.reader_retry_only_failed_desc, info.failedCount),
                            accent = true,
                        ) {
                            val r = controller.translatePageWithPolicy(page, forceReOcr = false, onlyFailedBubbles = true)
                            if (r == TranslateClick.StartedManual) {
                                binding.ivTranslate.animate().rotationBy(360f).setDuration(420).start()
                            }
                            handleTranslateClickResult(controller, r)
                        },
                        ReaderActionOption(
                            title = getString(R.string.reader_retry_full_reocr_title),
                            subtitle = getString(R.string.reader_retry_full_reocr_desc),
                        ) {
                            val r = controller.translatePageWithPolicy(page, forceReOcr = true, onlyFailedBubbles = false)
                            if (r == TranslateClick.StartedManual) {
                                binding.ivTranslate.animate().rotationBy(360f).setDuration(420).start()
                            }
                            handleTranslateClickResult(controller, r)
                        },
                    ),
                )
                return
            } else if (info.state == ImportedPageTranslation.STATE_FAILED && info.hasOcrPayload) {
                showReaderActionSheet(
                    title = getString(R.string.reader_retry_dialog_title, displayPageNumber(page)),
                    message = getString(R.string.reader_retry_ocr_msg),
                    options = listOf(
                        ReaderActionOption(
                            title = getString(R.string.reader_retry_skip_ocr_title),
                            subtitle = getString(R.string.reader_retry_skip_ocr_desc),
                            accent = true,
                        ) {
                            val r = controller.translatePageWithPolicy(page, forceReOcr = false, onlyFailedBubbles = false)
                            if (r == TranslateClick.StartedManual) {
                                binding.ivTranslate.animate().rotationBy(360f).setDuration(420).start()
                            }
                            handleTranslateClickResult(controller, r)
                        },
                        ReaderActionOption(
                            title = getString(R.string.reader_retry_full_reocr_title),
                            subtitle = getString(R.string.reader_retry_full_reocr_desc),
                        ) {
                            val r = controller.translatePageWithPolicy(page, forceReOcr = true, onlyFailedBubbles = false)
                            if (r == TranslateClick.StartedManual) {
                                binding.ivTranslate.animate().rotationBy(360f).setDuration(420).start()
                            }
                            handleTranslateClickResult(controller, r)
                        },
                    ),
                )
                return
            }
        }
        // 「重新翻译 / 重新 OCR」才转一圈；快捷开自动与状态提示都不旋转。
        val shouldSpin = !isDouble && (
            ImportedPageTranslation.hasTranslatedOverlay(controller.stateOf(currentPage)) ||
                (controller.isOcrOnlyMode() && controller.hasOcr(currentPage))
            )
        val result = controller.onTranslateButtonClick(isDouble)
        if (shouldSpin && result == TranslateClick.StartedManual) {
            binding.ivTranslate.animate().rotationBy(360f).setDuration(420).start()
        }
        handleTranslateClickResult(controller, result)
    }

    private fun handleTranslateClickResult(controller: ReaderTranslationController, r: TranslateClick) {
        when (r) {
            is TranslateClick.Hint -> notifyUser(r.text, AppNotice.Style.PROGRESS)
            TranslateClick.CancelledToManual -> {
                setTranslatingPulse(false)
                TranslationStatusOverlay.getInstance(this).dismiss()
                notifyUser(
                    getString(
                        if (controller.isOcrOnlyMode()) R.string.reader_ocr_force_stopped_to_manual
                        else R.string.reader_translate_force_stopped_to_manual
                    )
                )
                refreshTranslationChrome()
                refreshProgressTranslation()
            }
            is TranslateClick.CancelledBatch -> {
                setTranslatingPulse(false)
                notifyUser(r.text)
                refreshTranslationChrome()
                refreshProgressTranslation()
            }
            TranslateClick.Busy -> {
                notifyUser(getString(
                    if (controller.isOcrOnlyMode()) R.string.reader_ocr_busy
                    else R.string.reader_translate_busy
                ))
                refreshTranslationChrome()
            }
            TranslateClick.StartedAuto -> {
                lastTranslateClickMs = 0L
                notifyUser(getString(R.string.reader_auto_mode_started))
                refreshTranslationChrome()
            }
            TranslateClick.StartedManual, TranslateClick.Ignored -> Unit
        }
    }

    /**
     * 按下反馈：按下缩到 0.9、抬起/取消弹回。
     *
     * ⚠️ 监听器**返回 false**（不消费事件）：这样点击照旧走 `OnClickListener`，
     * 只是额外多一层动画 —— 若返回 true 就得自己补 `performClick()`，容易把别人的点击逻辑吃掉。
     */
    private fun attachPressFeedback(vararg views: View) {
        views.forEach { v ->
            v.setOnTouchListener { view, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        view.animate().scaleX(0.9f).scaleY(0.9f).setDuration(80).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                }
                false
            }
        }
    }

    /**
     * 「正在翻译」时的呼吸动画（翻译按钮轻微脉动）。
     *
     * 用户口径：点翻译/三态等按钮**必须有反馈**。除了按下缩放，翻译期间也让按钮"活着"，
     * 一眼能看出任务在跑；结束（成功/失败/取消）时停掉并复位。
     */
    private fun setTranslatingPulse(on: Boolean) {
        val v = binding.btnTranslate
        if (on) {
            if (translatingPulse != null) return
            // ⚠️ X/Y 两个动画要装进**同一个 AnimatorSet** 一并持有：只存其中一个的话，
            // 取消时另一个会一直循环下去（按钮永远在抖）。
            val sx = ObjectAnimator.ofFloat(v, View.SCALE_X, 1f, 1.08f)
            val sy = ObjectAnimator.ofFloat(v, View.SCALE_Y, 1f, 1.08f)
            listOf(sx, sy).forEach {
                it.duration = 520
                it.repeatMode = ValueAnimator.REVERSE
                it.repeatCount = ValueAnimator.INFINITE
            }
            translatingPulse = AnimatorSet().apply {
                playTogether(sx, sy)
                start()
            }
        } else {
            translatingPulse?.cancel()
            translatingPulse = null
            v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
        }
    }

    // ===== 章节：导航 / 目录 / 本章批量翻译 =====

    /** 当前页所在的章下标（章节表为空时恒 0）。 */
    private fun currentChapterIndex(): Int = chapterIndexOf(chapters, currentPage)

    private fun currentChapter(): MangaChapter? = chapters.getOrNull(currentChapterIndex())

    /** 将全书 0-based 页号转换为面向用户的 1-based 章内页码（与顶部胶囊/进度条同口径）。 */
    private fun displayPageNumber(page: Int): Int = chapterPageNumber(chapters, page)

    private fun progressScopeForPage(page: Int): ReaderProgressScope =
        ReaderProgressScope.of(chapters.getOrNull(chapterIndexOf(chapters, page)), page, source.size)

    /**
     * 底部进度条的坐标域：**当前章**（章表与当前页对不上时退回整本，见 [ReaderProgressScope]）。
     * 拖拽寻页、绿条（已翻译）、紫条（已超分）都必须用同一个 scope，否则区间会落到别的章上。
     */
    private fun progressScope(): ReaderProgressScope = progressScopeForPage(currentPage)

    /**
     * 切章提示（用户口径 2026-10）：换到另一章时用 **app 内提示条**（[notifyUser] → `AppNotice`，
     * 与阅读器其它提示同一个出口，位置就在顶部章节胶囊下方）告知当前章 —— 进度条按章走，
     * 归零不该被当成丢进度。
     *
     * 判据是**章下标的变化**，所以箭头切章、目录/面板跳章、翻页跨章都会提示一次（Webtoon 仅承载当前章，须手动切章）。
     * ⚠️ 首次落点不提示（进阅读器 / 从设置返回重建不是"切换"），同章也不重复提示；
     * 章表为空（异常来源）时什么都不做。连按箭头那种高频切换按 [CHAPTER_NOTICE_MIN_MS] 节流：
     * 提示可以少发一条，但**不能排队**——晚到的「已切换到第 2 章」会跟用户眼前那一章对不上。
     */
    private fun notifyChapterIfChanged() {
        val index = currentChapterIndex()
        val chapter = chapters.getOrNull(index) ?: return
        if (notifiedChapterIndex < 0) {
            notifiedChapterIndex = index
            return
        }
        if (index == notifiedChapterIndex) return
        // 先记账再判节流：被节流吞掉的那次也算"已提示"，回头翻到这一章不该补一条迟到的提示
        notifiedChapterIndex = index
        val now = SystemClock.elapsedRealtime()
        if (now - lastChapterNoticeMs < CHAPTER_NOTICE_MIN_MS) return
        lastChapterNoticeMs = now
        notifyUser(
            getString(R.string.reader_chapter_switched, mangaChapterLabel(this, chapter), chapter.pageCount)
        )
    }

    /**
     * 切到 [index] 章（跳到该章第一页）。
     * 阅读记录只记一个位置（[ImportedManga.lastReadPage]）—— 这正是不做「每章记忆」的原因。
     */
    private fun goToChapterIndex(index: Int) {
        val chapter = chapters.getOrNull(index) ?: return
        goToPage(chapter.startPage)
        // Webtoon 下 goToPage 直接改 currentPage、不派发 onPageSelected；分页模式下 setCurrentItem
        // 的 onPageSelected 也在下一帧。这里显式刷一次，保证胶囊与面板立刻是新章
        refreshOverlay()
        refreshTranslationChrome()
        refreshProgressTranslation()
    }

    /** 上一章 / 下一章；到头给提示（用户口径：「当前已是第一章 / 最后一章」）。 */
    private fun switchChapter(delta: Int) {
        val target = currentChapterIndex() + delta
        if (chapters.isEmpty() || target !in chapters.indices) {
            notifyUser(
                getString(if (delta < 0) R.string.reader_chapter_first else R.string.reader_chapter_last)
            )
            return
        }
        goToChapterIndex(target)
    }

    /** 章节目录弹窗（顶部页码胶囊 / 翻译面板章标题点开，同一个）。 */
    private fun openChapterDialog() {
        if (chapters.isEmpty()) return
        val handle = ReaderChapterDialog.show(
            context = this,
            chapters = chapters,
            currentIndex = currentChapterIndex(),
            statusOf = { index -> chapterTocStatus(index) },
            dark = isDarkBackground(),
        ) { index -> goToChapterIndex(index) }

        // 弹窗打开期间**持续推状态**（用户要"看得到各章的实时反应状态"）：
        // 任务进度/等待页数/译文数都在变，只取打开那一刻的快照就会出现"翻译在涨、目录不动"。
        // 轮询 400ms 足够（只在弹窗开着时跑，关闭即结束）。
        chapterTocRefresh?.cancel()
        chapterTocRefresh = lifecycleScope.launch {
            while (handle.isShowing && isActive) {
                delay(CHAPTER_TOC_REFRESH_MS)
                handle.refresh()
            }
        }
    }

    /** 章节目录里某章的实时状态（与面板的章卡片同一批数据源）。 */
    private fun chapterTocStatus(index: Int): ReaderChapterDialog.Status {
        val controller = translationController ?: return ReaderChapterDialog.Status()
        val chapter = chapters.getOrNull(index) ?: return ReaderChapterDialog.Status()
        val job = controller.chapterJob(index)
        val waiting = controller.panelWaitingPages().count { it in chapter.startPage..chapter.endPage }
        return ReaderChapterDialog.Status(
            success = controller.successCount(chapter.startPage, chapter.endPage),
            total = chapter.pageCount,
            ocrOnly = controller.isOcrOnlyMode(),
            running = job?.state == ChapterJobState.RUNNING || job?.state == ChapterJobState.QUEUED,
            paused = job?.state == ChapterJobState.PAUSED,
            jobDone = job?.done ?: 0,
            jobTotal = job?.total ?: 0,
            waiting = waiting,
        )
    }

    /**
     * 面板回读的章节快照。
     *
     * ⚠️ 这是「宿主 → 面板」的唯一真值来源：面板是打开那一刻的快照，翻页/跑批期间必须能取到此刻状态
     * （与小说面板的 `NovelPanelHostState` 同一约定）。
     */
    private fun chapterPanelState(): ChapterPanelState {
        val c = translationController
        val jobs = c?.chapterJobs?.value.orEmpty()
        return ChapterPanelState(
            chapters = chapters,
            currentChapter = currentChapterIndex(),
            records = c?.records() ?: emptyList(),
            ocrOnly = c?.isOcrOnlyMode() == true,
            jobs = jobs.associate { it.chapterIndex to it.state },
            jobDone = jobs.associate { it.chapterIndex to it.done },
            jobTotal = jobs.associate { it.chapterIndex to it.total },
            waitingPages = c?.panelWaitingPages() ?: emptySet(),
            ocrPages = c?.ocrPages() ?: emptySet(),
            translatingPages = c?.translatingPages() ?: emptySet(),
            // 超分那一路（记录列表切到「超分」页签时显示）
            srRecords = c?.srRecords() ?: emptyList(),
            srJobs = c?.srChapterJobs?.value.orEmpty(),
        )
    }

    /** 章节批量任务的进度浮层 + 收尾提示（在 [onCreate] 里接线）。 */
    private fun setupChapterBatchUi() {
        val controller = translationController ?: return
        // ⚠️ 监听器式而不是单个回调：hub（通知栏）也要收这个事件，单个 var 会被后设的覆盖
        val finished: (Int, Int, Int, Boolean) -> Unit = { _, ok, total, cancelled ->
            runOnUiThread {
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@runOnUiThread
                val allJobs = controller.chapterJobs.value
                val hasMoreRunning = allJobs.any {
                    it.state == ChapterJobState.RUNNING || it.state == ChapterJobState.QUEUED
                }
                // 多章连续跑批期间不提前闪灭下一章的进度浮层，也不每章刷屏弹 Toast；全部队列收尾后再汇总播报
                if (!hasMoreRunning) {
                    TranslationStatusOverlay.getInstance(this@MangaReaderActivity).dismiss()
                    if (!cancelled) {
                        val doneJobs = allJobs.filter { it.state == ChapterJobState.DONE }
                        val sumOk = if (doneJobs.size > 1) doneJobs.sumOf { it.ok } else ok
                        val sumTotal = if (doneJobs.size > 1) doneJobs.sumOf { it.total } else total
                        val failedPages = (sumTotal - sumOk).coerceAtLeast(0)
                        if (controller.isOcrOnlyMode()) {
                            notifyUser(getString(R.string.reader_ocr_chapter_finished, sumOk, sumTotal))
                        } else if (failedPages > 0) {
                            notifyUser(
                                getString(
                                    R.string.reader_translate_chapter_finished_with_failures,
                                    sumOk, sumTotal, failedPages,
                                ),
                                AppNotice.Style.BRIEF_ERROR,
                            )
                        } else {
                            notifyUser(getString(R.string.reader_translate_chapter_finished, sumOk, sumTotal))
                        }
                    }
                }
                refreshProgressTranslation()
                refreshTranslationChrome()
            }
        }
        controller.addJobFinishedListener(finished)
        jobFinishedListener = finished
        // **超分本章**：任务每推进一步就把面板刷新一次。
        // ⚠️ 必须有：面板是「打开那一刻的快照」，宿主不推它就永远停在开始那一下 ——
        //    用户会看到"点了超分本章，面板一动不动"。一页一次（每页几秒），不会掉帧。
        lifecycleScope.launch {
            controller.srChapterJobs.collect { pushPanelNow() }
        }
        // 超分**记录**的变化（手动超分单页 / 面板里删除 / 清空本章）也要推面板 ——
        // 只跟 srChapterJob 的话，手动超一页后面板上的那一行不会出现，要重开面板才看得到。
        // ⚠️ 走**节流版**：整章批量时每页写两次记录（开始 + 收尾），不节流就是每页两次整表重建。
        lifecycleScope.launch {
            controller.srVersion.collect { refreshProgressTranslation() }
        }
        // 进度浮层同时跟**任务进度**与**在途阶段**（识别中 / 翻译中）走：
        // 只跟 jobs 的话，阶段变化（OCR → 翻译）不改 done，用户会看到「明明在调 API，还写着识别中」。
        lifecycleScope.launch {
            combine(controller.chapterJobs, controller.chapterInFlight) { jobs, inFlight -> jobs to inFlight }
                .collect { (jobs, inFlight) ->
                    val running = jobs.filter { it.state == ChapterJobState.RUNNING }
                    refreshProgressTranslation()
                    if (running.isEmpty() || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return@collect
                    val done = running.sumOf { it.done }
                    val total = running.sumOf { it.total }
                    if (!statusOverlayEnabled()) return@collect
                    val base = getString(
                        if (controller.isOcrOnlyMode()) R.string.reader_ocr_chapter_running
                        else R.string.reader_translate_chapter_running,
                        done, total,
                    )
                    // 「识别中 P3 · 翻译中 P4, P5」——用户口径：进行中只有这两个状态，必须说清是哪个
                    val stages = chapterStageText(inFlight)
                    val text = if (stages.isEmpty()) base else "$base · $stages"
                    TranslationStatusOverlay.getInstance(this@MangaReaderActivity)
                        .showImmediate(text, autoDismiss = false)
                }
        }
    }

    /**
     * 在途阶段的文案：`识别中 P3 · 翻译中 P4, P5`。
     *
     * 识别（OCR）恒串行 → 最多 1 页；翻译按并发设置 → 最多 N 页。
     * 两者都为空（例如任务刚提交、还没排到页）时返回空串，调用方就不追加这一段。
     */
    private fun chapterStageText(
        inFlight: List<InFlightTask>,
    ): String {
        val controller = translationController
        fun pageLabel(pageIndex: Int): String = "P${controller?.displayPageNumber(pageIndex) ?: (pageIndex + 1)}"
        fun pages(stage: ChapterTaskStage) =
            inFlight.filter { it.stage == stage }.map { it.page }.sorted().distinct()
        val entries = ArrayList<String>(2)
        pages(ChapterTaskStage.OCR).takeIf { it.isNotEmpty() }?.let { ps ->
            entries += getString(
                R.string.reader_translate_stage_entry,
                getString(R.string.reader_translate_state_ocr),
                ps.joinToString(", ", transform = ::pageLabel),
            )
        }
        if (!TranslationExecutionMode.isOcrOnly(this)) pages(ChapterTaskStage.TRANSLATE).takeIf { it.isNotEmpty() }?.let { ps ->
            entries += getString(
                R.string.reader_translate_stage_entry,
                getString(R.string.reader_translate_state_translating),
                ps.joinToString(", ", transform = ::pageLabel),
            )
        }
        return entries.joinToString(" · ")
    }

    /**
     * 章卡片的**主按钮**（用户口径：没有任务 = 翻译本章；跑着 = 暂停；暂停了 = 继续）。
     *
     * - 首次点击 → 弹确认（默认**只翻未完成**、不覆盖已成功的页；可强行「全部重翻」）
     * - 跑批中 → 暂停（等待中的页留在队列里，不清除）
     * - 已暂停 → 继续
     */
    private fun onChapterPrimaryClicked(chapterIndex: Int) {
        // ⚠️ 这两个"静默 return"以前什么都不打 —— 用户报"点了没反应"时无从下手。
        // 现在各留一条 W 级日志：面板按钮点了没反应时，看日志立刻能分清是哪一种。
        val controller = translationController
        if (controller == null) {
            LogCollector.w("ReaderTranslate", "翻译本章：控制器为空（阅读器还没准备好）")
            return
        }
        val chapter = chapters.getOrNull(chapterIndex)
        if (chapter == null) {
            LogCollector.w("ReaderTranslate", "翻译本章：章节 $chapterIndex 不在章节表（size=${chapters.size}）")
            return
        }
        when (controller.chapterJob(chapterIndex)?.state) {
            ChapterJobState.RUNNING, ChapterJobState.QUEUED -> {
                controller.pauseChapterJob(chapterIndex)
                refreshProgressTranslation()
                return
            }
            ChapterJobState.PAUSED -> {
                if (activeDebugEngine() != null) {
                    notifyUser(getString(R.string.manga_debug_requires_off))
                    return
                }
                controller.resumeChapterJob(chapterIndex)
                TranslationJobService.start(applicationContext)
                chapterNotificationAccess.ensureForTask()
                refreshProgressTranslation()
                return
            }
            else -> Unit
        }
        if (activeDebugEngine() != null) {
            notifyUser(getString(R.string.manga_debug_requires_off))
            return
        }
        val pages = chapter.startPage..chapter.endPage
        val ocrOnly = controller.isOcrOnlyMode()
        val all = pages.toList()
        val idleAndOcrPages = if (ocrOnly) all.filterNot(controller::hasOcr)
        else all.filter {
            val s = controller.stateOf(it)
            s == ImportedPageTranslation.STATE_IDLE || s == ImportedPageTranslation.STATE_OCR
        }
        val partialPages = if (ocrOnly) emptyList()
        else all.filter { controller.stateOf(it) == ImportedPageTranslation.STATE_PARTIAL }
        val failedOnlyPages = if (ocrOnly) all.filter {
            controller.stateOf(it) == ImportedPageTranslation.STATE_FAILED && !controller.hasOcr(it)
        } else all.filter { controller.stateOf(it) == ImportedPageTranslation.STATE_FAILED }
        val failedOrPartialPages = (partialPages + failedOnlyPages).distinct().sorted()
        val untranslated = idleAndOcrPages.size
        val done = if (ocrOnly) pages.count(controller::hasOcr)
        else controller.successCount(chapter.startPage, chapter.endPage)
        val hasFailedOrPartial = !ocrOnly && failedOrPartialPages.isNotEmpty()
        val hasReusableCache = !ocrOnly && controller.hasReusableOcrOrPartial(all)
        val summaryMsg = when {
            ocrOnly -> getString(
                R.string.reader_ocr_chapter_confirm_msg,
                chapter.pageCount, untranslated, failedOnlyPages.size, done
            )
            partialPages.isNotEmpty() -> getString(
                R.string.reader_chapter_confirm_summary_partial,
                chapter.pageCount, untranslated, partialPages.size, failedOnlyPages.size, done
            )
            else -> getString(
                R.string.reader_translate_chapter_confirm_msg,
                chapter.pageCount, untranslated, failedOnlyPages.size, done
            )
        }

        if (ocrOnly) {
            showReaderActionSheet(
                title = getString(R.string.reader_ocr_chapter_confirm_title),
                message = summaryMsg,
                options = listOf(
                    ReaderActionOption(
                        title = getString(R.string.reader_ocr_chapter_only_pending),
                        subtitle = getString(R.string.reader_chapter_action_pending_title, idleAndOcrPages.size),
                        accent = true,
                        enabled = idleAndOcrPages.isNotEmpty(),
                    ) {
                        startChapterBatch(chapterIndex, idleAndOcrPages)
                    },
                    ReaderActionOption(
                        title = getString(R.string.reader_ocr_chapter_overwrite),
                        subtitle = getString(R.string.reader_chapter_action_overwrite_title, all.size),
                    ) {
                        startChapterBatch(chapterIndex, all, forceReOcr = true, onlyFailedBubblesForPartial = false)
                    },
                ),
            )
            return
        }

        var includeFailedCheck: android.widget.CheckBox? = null
        var reuseCacheCheck: android.widget.CheckBox? = null
        fun currentPendingPages(): List<Int> =
            if (includeFailedCheck?.isChecked != false) {
                (idleAndOcrPages + failedOrPartialPages).distinct().sorted()
            } else {
                idleAndOcrPages
            }
        val initialPendingCount = (idleAndOcrPages + failedOrPartialPages).distinct().size
        showReaderActionSheet(
            title = getString(R.string.reader_translate_chapter_confirm_title),
            message = summaryMsg,
            extraHeaderView = if (hasFailedOrPartial || hasReusableCache) { themed, root ->
                val dp = resources.displayMetrics.density
                if (hasFailedOrPartial) {
                    includeFailedCheck = android.widget.CheckBox(themed).apply {
                        text = getString(R.string.reader_chapter_include_failed_check, failedOrPartialPages.size)
                        isChecked = true
                        textSize = 13.5f
                        setTextColor(ReaderDialogs.LABEL_LIGHT)
                    }
                    root.addView(includeFailedCheck)
                }
                if (hasReusableCache) {
                    reuseCacheCheck = android.widget.CheckBox(themed).apply {
                        text = getString(R.string.reader_chapter_only_failed_bubbles_check)
                        isChecked = true
                        textSize = 13.5f
                        setTextColor(ReaderDialogs.LABEL_LIGHT)
                        setPadding(paddingLeft, paddingTop, paddingRight, (6 * dp).toInt())
                    }
                    root.addView(reuseCacheCheck)
                }
            } else null,
            options = listOf(
                ReaderActionOption(
                    title = getString(R.string.reader_chapter_action_pending_title, initialPendingCount),
                    subtitle = getString(R.string.reader_chapter_action_pending_desc),
                    accent = true,
                    enabled = initialPendingCount > 0,
                ) {
                    val chosenPages = currentPendingPages()
                    val reuseCache = reuseCacheCheck?.let { it.isEnabled && it.isChecked } ?: true
                    startChapterBatch(
                        chapterIndex = chapterIndex,
                        pages = chosenPages,
                        forceReOcr = !reuseCache,
                        onlyFailedBubblesForPartial = reuseCache,
                    )
                },
                ReaderActionOption(
                    title = getString(R.string.reader_chapter_action_overwrite_title, all.size),
                    subtitle = getString(R.string.reader_chapter_action_overwrite_desc),
                ) {
                    startChapterBatch(
                        chapterIndex = chapterIndex,
                        pages = all,
                        forceReOcr = true,
                        onlyFailedBubblesForPartial = false,
                    )
                },
            ),
            onBuildComplete = { _, rows ->
                val pendingRow = rows.firstOrNull()
                val pendingTitle = pendingRow?.getChildAt(0) as? android.widget.TextView
                fun syncCheckboxes() {
                    val chosen = currentPendingPages()
                    val canReuse = controller.hasReusableOcrOrPartial(chosen)
                    reuseCacheCheck?.apply {
                        isEnabled = canReuse
                        alpha = if (canReuse) 1f else 0.42f
                    }
                    pendingTitle?.text = getString(R.string.reader_chapter_action_pending_title, chosen.size)
                    pendingRow?.apply {
                        isEnabled = chosen.isNotEmpty()
                        alpha = if (chosen.isNotEmpty()) 1f else 0.42f
                    }
                }
                includeFailedCheck?.setOnCheckedChangeListener { _, _ -> syncCheckboxes() }
                syncCheckboxes()
            },
        )
    }

    /**
     * 章卡片的**次按钮**：有任务 = 取消该章任务（丢弃等待中的页，**已翻好的译文保留**）；
     * 没任务 = 清除本章译文（二次确认）。
     */
    private fun onChapterSecondaryClicked(chapterIndex: Int) {
        val controller = translationController ?: return
        val job = controller.chapterJob(chapterIndex)
        if (job != null && job.isActive) {
            controller.cancelChapterJob(chapterIndex)
            TranslationStatusOverlay.getInstance(this).dismiss()
            // 取消 = **强制结束在途页**（不入库、不等待）。整章任务跑在手动模式下，
            // 所以只报「翻译进程已强制退出」，不接"回退到手动模式"（用户口径）
            showForceStoppedNotice(toManual = false)
            refreshProgressTranslation()
            return
        }
        confirmClearChapter(chapterIndex)
    }

    /** 面板「整部漫画」主按钮：空闲 = 弹整部确认弹窗；运行中 = 全部暂停；已暂停 = 全部继续。 */
    private fun onWholeBookPrimaryClicked() {
        val controller = translationController ?: return
        if (chapters.isEmpty()) return
        val jobs = controller.chapterJobs.value
        val anyRunning = jobs.any { it.state == ChapterJobState.RUNNING || it.state == ChapterJobState.QUEUED }
        val anyPaused = !anyRunning && jobs.any { it.state == ChapterJobState.PAUSED }
        if (anyRunning) {
            controller.pauseAllChapterJobs()
            refreshProgressTranslation()
            pushPanelNow()
            return
        }
        if (anyPaused) {
            if (activeDebugEngine() != null) {
                notifyUser(getString(R.string.manga_debug_requires_off))
                return
            }
            controller.resumeAllChapterJobs()
            TranslationJobService.start(applicationContext)
            chapterNotificationAccess.ensureForTask()
            refreshProgressTranslation()
            pushPanelNow()
            return
        }
        if (activeDebugEngine() != null) {
            notifyUser(getString(R.string.manga_debug_requires_off))
            return
        }
        val ocrOnly = controller.isOcrOnlyMode()
        val allPages = chapters.flatMap { (it.startPage..it.endPage).toList() }
        val idleAndOcrPages = if (ocrOnly) allPages.filterNot(controller::hasOcr)
        else allPages.filter {
            val s = controller.stateOf(it)
            s == ImportedPageTranslation.STATE_IDLE ||
                s == ImportedPageTranslation.STATE_OCR ||
                s == ImportedPageTranslation.STATE_TRANSLATING
        }
        val partialPages = if (ocrOnly) emptyList()
        else allPages.filter { controller.stateOf(it) == ImportedPageTranslation.STATE_PARTIAL }
        val failedOnlyPages = if (ocrOnly) allPages.filter {
            controller.stateOf(it) == ImportedPageTranslation.STATE_FAILED && !controller.hasOcr(it)
        } else allPages.filter { controller.stateOf(it) == ImportedPageTranslation.STATE_FAILED }
        val failedOrPartialPages = (partialPages + failedOnlyPages).distinct().sorted()
        val totalPages = allPages.size
        val done = if (ocrOnly) allPages.count(controller::hasOcr)
        else allPages.count { controller.stateOf(it) == ImportedPageTranslation.STATE_SUCCESS }

        fun buildTargets(chosenSet: Set<Int>): List<ReaderTranslationController.ChapterBatchTarget> =
            chapters.mapIndexedNotNull { idx, ch ->
                val chPages = (ch.startPage..ch.endPage).filter { it in chosenSet }
                if (chPages.isEmpty()) null
                else ReaderTranslationController.ChapterBatchTarget(
                    chapterIndex = idx,
                    pages = chPages,
                    label = mangaChapterLabel(this, ch),
                    startPage = ch.startPage,
                )
            }

        val summaryMsg = when {
            ocrOnly -> getString(
                R.string.reader_whole_book_ocr_summary,
                chapters.size, totalPages, idleAndOcrPages.size, failedOnlyPages.size, done
            )
            partialPages.isEmpty() -> getString(
                R.string.reader_whole_book_summary,
                chapters.size, totalPages, idleAndOcrPages.size, failedOnlyPages.size, done
            )
            else -> getString(
                R.string.reader_whole_book_summary_partial,
                chapters.size, totalPages, idleAndOcrPages.size, partialPages.size, failedOnlyPages.size, done
            )
        }

        if (ocrOnly) {
            val pendingTargets = buildTargets(idleAndOcrPages.toSet())
            val allTargets = buildTargets(allPages.toSet())
            showReaderActionSheet(
                title = getString(R.string.reader_whole_book_ocr_confirm_title),
                message = summaryMsg,
                options = listOf(
                    ReaderActionOption(
                        title = getString(R.string.reader_ocr_chapter_only_pending),
                        subtitle = getString(R.string.reader_whole_book_ocr_action_pending_sub, idleAndOcrPages.size, pendingTargets.size),
                        accent = true,
                        enabled = pendingTargets.isNotEmpty(),
                    ) {
                        startWholeBookBatch(pendingTargets, forceReOcr = false, onlyFailedBubblesForPartial = false)
                    },
                    ReaderActionOption(
                        title = getString(R.string.reader_ocr_chapter_overwrite),
                        subtitle = getString(R.string.reader_whole_book_ocr_action_overwrite_sub, totalPages, allTargets.size),
                    ) {
                        startWholeBookBatch(allTargets, forceReOcr = true, onlyFailedBubblesForPartial = false)
                    },
                ),
            )
            return
        }

        val hasFailedOrPartial = failedOrPartialPages.isNotEmpty()
        val hasReusableCache = controller.hasReusableOcrOrPartial(allPages)
        var includeFailedCheck: android.widget.CheckBox? = null
        var reuseCacheCheck: android.widget.CheckBox? = null
        fun currentPendingPages(): List<Int> =
            if (includeFailedCheck?.isChecked != false) {
                (idleAndOcrPages + failedOrPartialPages).distinct().sorted()
            } else {
                idleAndOcrPages
            }
        val initialPending = (idleAndOcrPages + failedOrPartialPages).distinct()
        val initialTargets = buildTargets(initialPending.toSet())
        val allTargets = buildTargets(allPages.toSet())

        showReaderActionSheet(
            title = getString(R.string.reader_whole_book_confirm_title),
            message = summaryMsg,
            extraHeaderView = if (hasFailedOrPartial || hasReusableCache) { themed, root ->
                val dp = resources.displayMetrics.density
                if (hasFailedOrPartial) {
                    includeFailedCheck = android.widget.CheckBox(themed).apply {
                        text = getString(R.string.reader_chapter_include_failed_check, failedOrPartialPages.size)
                        isChecked = true
                        textSize = 13.5f
                        setTextColor(ReaderDialogs.LABEL_LIGHT)
                    }
                    root.addView(includeFailedCheck)
                }
                if (hasReusableCache) {
                    reuseCacheCheck = android.widget.CheckBox(themed).apply {
                        text = getString(R.string.reader_chapter_only_failed_bubbles_check)
                        isChecked = true
                        textSize = 13.5f
                        setTextColor(ReaderDialogs.LABEL_LIGHT)
                        setPadding(paddingLeft, paddingTop, paddingRight, (6 * dp).toInt())
                    }
                    root.addView(reuseCacheCheck)
                }
            } else null,
            options = listOf(
                ReaderActionOption(
                    title = getString(R.string.reader_whole_book_action_pending_title, initialPending.size, initialTargets.size),
                    subtitle = getString(R.string.reader_whole_book_action_pending_desc),
                    accent = true,
                    enabled = initialTargets.isNotEmpty(),
                ) {
                    val chosen = currentPendingPages()
                    val reuseCache = reuseCacheCheck?.let { it.isEnabled && it.isChecked } ?: true
                    startWholeBookBatch(
                        targets = buildTargets(chosen.toSet()),
                        forceReOcr = !reuseCache,
                        onlyFailedBubblesForPartial = reuseCache,
                    )
                },
                ReaderActionOption(
                    title = getString(R.string.reader_whole_book_action_overwrite_title, totalPages, allTargets.size),
                    subtitle = getString(R.string.reader_whole_book_action_overwrite_desc),
                ) {
                    startWholeBookBatch(
                        targets = allTargets,
                        forceReOcr = true,
                        onlyFailedBubblesForPartial = false,
                    )
                },
            ),
            onBuildComplete = { _, rows ->
                val pendingRow = rows.firstOrNull()
                val pendingTitle = pendingRow?.getChildAt(0) as? android.widget.TextView
                fun syncCheckboxes() {
                    val chosen = currentPendingPages()
                    val targetsNow = buildTargets(chosen.toSet())
                    val canReuse = controller.hasReusableOcrOrPartial(chosen)
                    reuseCacheCheck?.apply {
                        isEnabled = canReuse
                        alpha = if (canReuse) 1f else 0.42f
                    }
                    pendingTitle?.text = getString(
                        R.string.reader_whole_book_action_pending_title,
                        chosen.size,
                        targetsNow.size,
                    )
                    pendingRow?.apply {
                        isEnabled = targetsNow.isNotEmpty()
                        alpha = if (targetsNow.isNotEmpty()) 1f else 0.42f
                    }
                }
                includeFailedCheck?.setOnCheckedChangeListener { _, _ -> syncCheckboxes() }
                syncCheckboxes()
            },
        )
    }

    /** 面板「整部漫画」取消按钮：二次确认后停掉全部排队/运行中的章节翻译任务，已译内容保留。 */
    private fun onWholeBookCancelClicked() {
        val controller = translationController ?: return
        val dark = isDarkBackground()
        val themed = ReaderDialogs.context(this, dark)
        val dialog = AlertDialog.Builder(themed)
            .setTitle(R.string.reader_whole_book_cancel_confirm_title)
            .setMessage(R.string.reader_whole_book_cancel_confirm_msg)
            .setPositiveButton(R.string.confirm) { _, _ ->
                controller.cancelAllChapterJobs()
                TranslationStatusOverlay.getInstance(this).dismiss()
                showForceStoppedNotice(toManual = false)
                refreshProgressTranslation()
                pushPanelNow()
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.show()
        ReaderDialogs.style(dialog, dark)
    }

    private fun startWholeBookBatch(
        targets: List<ReaderTranslationController.ChapterBatchTarget>,
        forceReOcr: Boolean = false,
        onlyFailedBubblesForPartial: Boolean = true,
    ) {
        if (activeDebugEngine() != null) {
            notifyUser(getString(R.string.manga_debug_requires_off))
            return
        }
        val controller = translationController ?: return
        if (targets.isEmpty()) {
            notifyUser(
                getString(
                    if (controller.isOcrOnlyMode()) R.string.reader_ocr_chapter_nothing
                    else R.string.reader_whole_book_nothing
                )
            )
            return
        }
        if (controller.translateBatchBlockedBySr()) {
            notifyUser(
                getString(
                    if (controller.isOcrOnlyMode()) R.string.reader_ocr_blocked_by_sr
                    else R.string.reader_translate_blocked_by_sr
                ),
                AppNotice.Style.ERROR,
            )
            return
        }
        val wasAuto = controller.translateMode.value != ReaderTranslationController.MODE_MANUAL
        val interrupted = controller.pauseToManual()
        if (interrupted) {
            TranslationStatusOverlay.getInstance(this).dismiss()
            showForceStoppedNotice(toManual = wasAuto, sticky = true)
        }
        if (controller.startChaptersBatch(
                targets = targets,
                forceReOcr = forceReOcr,
                onlyFailedBubblesForPartial = onlyFailedBubblesForPartial,
            )
        ) {
            TranslationJobService.start(applicationContext)
            chapterNotificationAccess.ensureForTask()
            refreshTranslationChrome()
            refreshProgressTranslation()
            pushPanelNow()
        }
    }

    // ========== 超分本章（面板「超分」记录页签） ==========

    /**
     * 超分章卡片的**主按钮**：没在跑 = 超分本章；跑着 = 取消。
     *
     * ## 互斥（用户口径 2026-10）
     * 「不能出现两边都开启批量翻译某章和超分某章」—— 翻译在跑时**直接提示并返回**，
     * 不静默（静默就是"点了没反应"）。
     */
    private fun onSrChapterPrimaryClicked(chapterIndex: Int) {
        val controller = translationController ?: return
        if (controller.srChapterJobs.value.any { it.chapterIndex == chapterIndex }) {
            controller.cancelSrChapterJob(chapterIndex)
            pushPanelNow()
            notifyUser(getString(R.string.reader_sr_chapter_cancelled))
            return
        }
        if (controller.srBatchBlockedByTranslate()) {
            notifyUser(
                getString(
                    if (controller.isOcrOnlyMode()) R.string.reader_sr_blocked_by_ocr
                    else R.string.reader_sr_blocked_by_translate
                ),
                AppNotice.Style.ERROR,
            )
            return
        }
        val chapter=chapters.getOrNull(chapterIndex) ?: return
        val all=(chapter.startPage..chapter.endPage).toList()
        val request=com.moe.starflow.sr.SrRequest.capture(this,PreferenceManager.getDefaultSharedPreferences(this))
        lifecycleScope.launch {
            val counts=withContext(Dispatchers.IO){controller.srChapterAvailability(all,request)}
            fun start(redo: Boolean) {
                if(controller.srBatchBlockedByTranslate())return
                val targets=if(redo)all else all.filter {it !in controller.srPages()}
                if(targets.isEmpty()){notifyUser(getString(R.string.reader_sr_chapter_nothing));return}
                if (controller.startSrChapterJob(chapterIndex, targets, request)) {
                    TranslationJobRegistry.notifyChanged()
                    TranslationJobService.start(applicationContext)
                    chapterNotificationAccess.ensureForTask()
                    val queued = controller.srChapterJobs.value.firstOrNull { it.chapterIndex == chapterIndex }?.queued == true
                    notifyUser(getString(if (queued) R.string.reader_sr_chapter_queued else R.string.reader_sr_chapter_started))
                }
                pushPanelNow()
            }
            if(counts.second>0 || counts.third>0) {
                androidx.appcompat.app.AlertDialog.Builder(ReaderDialogs.context(this@MangaReaderActivity, isDarkBackground()))
                    .setTitle(R.string.reader_sr_chapter_choose_title)
                    .setMessage(getString(R.string.reader_sr_chapter_choose_msg,all.size,counts.first,counts.second,counts.third,all.size-counts.first-counts.second-counts.third))
                    .setPositiveButton(R.string.reader_sr_chapter_skip_existing){_,_->start(false)}
                    .setNeutralButton(R.string.reader_sr_chapter_redo_all){_,_->start(true)}
                    .setNegativeButton(R.string.cancel,null).show()
            } else start(false)
        }
    }

    /** 超分章卡片的**次按钮**：清除本章超分（**二次确认** —— 所有删除都要确认）。 */
    private fun confirmClearChapterSr(chapterIndex: Int) {
        val controller = translationController ?: return
        val chapter = chapters.getOrNull(chapterIndex) ?: return
        ReaderDialogs.show(this, isDarkBackground()) {
            setTitle(R.string.reader_sr_clear_chapter_title)
            setMessage(getString(R.string.reader_sr_clear_chapter_msg))
            setPositiveButton(R.string.reader_sr_clear_chapter_ok) { _, _ ->
                lifecycleScope.launch {
                    controller.clearChapterSr(chapter, chapterIndex)
                    pushPanelNow()
                    invalidateRenderInputsAndReRender()
                    notifyUser(getString(R.string.reader_sr_chapter_cleared))
                }
            }
            setNegativeButton(R.string.cancel, null)
        }
    }

    /** 超分记录行内的「删除」：删这一页的超分结果（与右下角那枚删除按钮同一件事）。 */
    private fun confirmDeleteSrPage(page: Int) {
        val controller = translationController ?: return
        ReaderDialogs.show(this, isDarkBackground()) {
            setTitle(R.string.reader_sr_clear_confirm_title)
            setMessage(getString(R.string.reader_sr_clear_confirm_msg, displayPageNumber(page)))
            setPositiveButton(R.string.reader_sr_clear_ok) { _, _ ->
                lifecycleScope.launch {
                    controller.deleteSrResult(page, dropRecord = true)
                    pushPanelNow()
                    if (page == currentPage) invalidateRenderInputsAndReRender()
                    notifyUser(getString(R.string.reader_sr_page_deleted))
                }
            }
            setNegativeButton(R.string.cancel, null)
        }
    }

    /**
     * 把提示条推到**章节胶囊正下方**（`TranslationStatusOverlay.setTopScreenY`，单位像素）。
     *
     * ⚠️ 为什么按实测推：胶囊高度随字号/章名换行变，猜一个固定 dp 要么留缝、要么压住胶囊
     * （用户两次反馈都在这条线上：「太靠下了」→「不要间隔那么大的空间」）。
     * 胶囊还没布局时用 [TranslationStatusOverlay.READER_TOP_OFFSET_DP] 兜底，之后由实测覆盖。
     *
     * ⚠️ 取的是**屏幕坐标**（`getLocationOnScreen` + `height`），不是视图的 `pill.bottom`：
     * 后者相对父布局，只在「阅读器窗口恰好整屏且根布局贴顶」时才等于屏幕坐标 ——
     * 浮层的窗口坐标被系统栏内缩过（真机 138px），两边一旦不同源就整体偏一条系统栏高
     * （用户报「提示还是太靠下，一直在原地都没动」的根因）。
     */
    private fun pushNoticeTopBelowPill() {
        if (!::binding.isInitialized) return
        val pill = binding.tvPageIndicator
        val density = resources.displayMetrics.density
        val overlay = TranslationStatusOverlay.getInstance(this)
        // 胶囊还没布局（刚进阅读器 / 刚重建）→ 先用**全局固定值**；布局完成后下面那个
        // 「高度变化」回调会推一次实测值，此后一直用它。
        // ⚠️ 不做"每条提示都重新量"（用户口径 2026-10-03：顶距固定下来就行，别把通知系统搞复杂）。
        if (pill.height <= 0) {
            overlay.setTopScreenY((TranslationStatusOverlay.READER_TOP_OFFSET_DP * density).toInt())
            return
        }
        val loc = IntArray(2)
        pill.getLocationOnScreen(loc)
        overlay.setTopScreenY(loc[1] + pill.height + (2 * density).toInt())
    }

    private fun startChapterBatch(
        chapterIndex: Int,
        pages: List<Int>,
        forceReOcr: Boolean = false,
        onlyFailedBubblesForPartial: Boolean = true,
    ) {
        if (activeDebugEngine() != null) {
            notifyUser(getString(R.string.manga_debug_requires_off))
            return
        }
        val controller = translationController ?: return
        val chapter = chapters.getOrNull(chapterIndex) ?: return
        if (pages.isEmpty()) {
            notifyUser(
                getString(
                    if (controller.isOcrOnlyMode()) R.string.reader_ocr_chapter_nothing
                    else R.string.reader_translate_chapter_nothing
                ),
            )
            return
        }
        // **互斥**（用户口径 2026-10）：超分本章在跑时不许再开翻译本章 —— 两个批量任务都要抢
        // `OcrLock`，同时开就是互相拖死；而且用户根本分不清哪条进度是哪条。要有提示，不静默。
        if (controller.translateBatchBlockedBySr()) {
            notifyUser(
                getString(
                    if (controller.isOcrOnlyMode()) R.string.reader_ocr_blocked_by_sr
                    else R.string.reader_translate_blocked_by_sr
                ),
                AppNotice.Style.ERROR,
            )
            return
        }
        // 章标题一起带过去：后台任务要靠它显示通知栏文案（阅读器关掉后拿不到 chapters）
        val wasAuto = controller.translateMode.value != ReaderTranslationController.MODE_MANUAL
        val interrupted = controller.pauseToManual()
        if (interrupted) {
            TranslationStatusOverlay.getInstance(this).dismiss()
            showForceStoppedNotice(toManual = wasAuto, sticky = true)
        }
        controller.startChapterJob(
            chapterIndex = chapterIndex,
            pages = pages,
            label = mangaChapterLabel(this, chapter),
            startPage = chapter.startPage,
            forceReOcr = forceReOcr,
            onlyFailedBubblesForPartial = onlyFailedBubblesForPartial,
        )
        // 任务在应用级后台跑：把前台服务拉起来（通知栏进度 + 暂停/取消按钮）
        TranslationJobService.start(applicationContext)
        chapterNotificationAccess.ensureForTask()
        refreshTranslationChrome()
        refreshProgressTranslation()
        pushPanelNow()
    }

    /**
     * 面板里改了译文字号 / 自动字号。
     *
     * ⚠️ 译文字号**不在渲染缓存 key 里**（key 只有 `page:idx:MODE`）→ 必须先把已渲染的译图作废，
     * 再按新字号重渲染当前页，否则拖完滑块屏幕上还是旧字号（`invalidateRenders` 就是干这个的）。
     */
    /**
     * 底图/排版输入变了 → 作废渲染缓存并重渲染当前页。
     *
     * ⚠️ 两处共用（字号变更 / Anime4K 档位变更）：它们改的都不是「译文」而是**渲染的输入**
     * —— 字号影响排版，Anime4K 影响底图（控制器会按显示设置作废增强缓存）。
     * 不作废的话屏幕上还是旧档/旧字号的图。
     */
    private fun invalidateRenderInputsAndReRender() {
        val c = translationController ?: return
        c.invalidateRenders()
        if (mode == 3) {
            // Webtoon：译图是逐页预热的，作废后重新预热可见范围
            c.prewarmWebtoon(currentPage)
            refreshWebtoonRange(currentPage)
        } else {
            applyPageVisual(currentPage)
        }
    }

    private fun onFontSizeChangedFromPanel() = invalidateRenderInputsAndReRender()

    /** Anime4K 档位变更（阅读器调色面板）：与字号同一条链路 */
    /**
     * 调色面板「处理后」格子用的 **Anime4K** 增强图（超分**没有**产出时走的那条路）。
     *
     * ⚠️ **必须在 IO 线程调**：`enhanceWithAnime4k` 要建 EGL 上下文 + 编译着色器 +
     * 跑最多 49 趟 pass，放主线程就是"一开面板就卡死"。
     * ⚠️ 关着 / 失败 → null（面板回落原图）。失败**只记日志**：这是被动预览，用户没主动要求什么。
     * ⚠️ 开关一律读 `CustomPreference` 的默认 prefs —— 本 Activity 自持的 `prefs` 是**另一个
     * 命名文件**，读它永远看不到用户在调色面板改的 Anime4K 档位。
     */
    private suspend fun anime4kPreviewFor(src: Bitmap): Bitmap? = withContext(Dispatchers.IO) {
        val p = CustomPreference.getInstance(applicationContext).getSharedPreferences()
        if (!Anime4kMode.isEnabled(p)) return@withContext null
        val r = SuperResolutionEngines.enhanceWithAnime4k(applicationContext, p, src)
        if (!r.ok) LogCollector.d("MangaReader", "面板 Anime4K 预览未产出: ${r.reason} ${r.detail ?: ""}")
        r.bitmap
    }

    private fun onAnime4kModeChangedFromPanel() = invalidateRenderInputsAndReRender()
    /** 清除本章译文（二次确认，防误删；用户口径：**只清当前章**，不做整本清理入口）。 */
    private fun confirmClearChapter(chapterIndex: Int = currentChapterIndex()) {
        val controller = translationController ?: return
        val chapter = chapters.getOrNull(chapterIndex) ?: return
        if (controller.hasChapterJobOverlap(chapter.startPage, chapter.endPage)) {
            notifyUser(getString(R.string.reader_clear_blocked_by_chapter_task))
            return
        }
        val ocrOnly = controller.isOcrOnlyMode()
        val affected = (chapter.startPage..chapter.endPage).count {
            controller.stateOf(it) != ImportedPageTranslation.STATE_IDLE || (ocrOnly && controller.hasOcr(it))
        }
        if (affected == 0) {
            notifyUser(getString(if (ocrOnly) R.string.reader_ocr_chapter_nothing else R.string.reader_translate_chapter_nothing))
            return
        }
        // 清空本章也要跟阅读背景（用户口径：所有弹窗都要适配主题配色）
        ReaderDialogs.show(this, isDarkBackground()) {
            setTitle(if (ocrOnly) R.string.reader_ocr_clear_chapter_confirm_title else R.string.reader_translate_clear_confirm_title)
            setMessage(getString(if (ocrOnly) R.string.reader_ocr_clear_chapter_confirm_msg else R.string.reader_translate_clear_confirm_msg, affected))
            setPositiveButton(R.string.confirm) { _, _ ->
                lifecycleScope.launch {
                    val removed = controller.clearPageRange(chapter.startPage, chapter.endPage)
                    refreshProgressTranslation()
                    // ⚠️ 显式推一次面板：主按钮的可点性由「本章已译页数」算（整章译完 = 置灰），
                    //    清空后必须**立刻**恢复成可点 —— 只靠 `refreshProgressTranslation` 那次的
                    //    节流推送，刚推过就被吞掉，用户会看到"删了还是灰的"。
                    pushPanelNow()
                    refreshTranslationChrome()
                    applyPageVisual(currentPage)
                    if (removed > 0) {
                        notifyUser(getString(if (ocrOnly) R.string.reader_ocr_chapter_cleared else R.string.reader_translate_chapter_cleared))
                    }
                }
            }
            setNegativeButton(R.string.cancel, null)
        }
    }

    /**
     * 清除**本页**译文（右下角清除图标 + 面板行内「删除」共用）。
     *
     * ⚠️ **所有删除/清空操作都要二次确认**（用户口径）——以前这两个入口都是点了立刻删。
     */
    private fun confirmClearPage(page: Int) {
        val controller = translationController ?: return
        if (controller.isPageOwnedByChapterJob(page)) {
            notifyUser(getString(R.string.reader_clear_blocked_by_chapter_task))
            return
        }
        // ⚠️ 走 ReaderDialogs.show（= 跟随**阅读背景**深浅）：裸 AlertDialog 跟系统主题走，
        // 深色阅读背景 + 浅色系统下就是一块突兀的白底（用户报的"弹窗没适配主题配色"）
        ReaderDialogs.show(this, isDarkBackground()) {
            val ocrOnly = translationController?.isOcrOnlyMode() == true
            setTitle(if (ocrOnly) R.string.reader_ocr_clear_page_confirm_title else R.string.reader_clear_page_confirm_title)
            setMessage(getString(if (ocrOnly) R.string.reader_ocr_clear_page_confirm_msg else R.string.reader_clear_page_confirm_msg, displayPageNumber(page)))
            setNegativeButton(R.string.user_cancel, null)
            setPositiveButton(R.string.reader_clear_page_confirm_ok) { _, _ -> deletePageTranslation(page) }
        }
    }

    /** 删除某一页的翻译数据（确认之后才调）。删完该页回落原图、进度条绿条同步缩短。 */
    private fun deletePageTranslation(page: Int) {
        val controller = translationController ?: return
        if (controller.isPageOwnedByChapterJob(page)) {
            notifyUser(getString(R.string.reader_clear_blocked_by_chapter_task))
            return
        }
        lifecycleScope.launch {
            val deleted = controller.deletePage(page)
            refreshProgressTranslation()
            // ⚠️ 同上：删一页译文要让章卡片的「翻译本章」从置灰**立刻**变回可点
            pushPanelNow()
            refreshTranslationChrome()
            applyPageVisual(currentPage)
            if (deleted) {
                notifyUser(
                    getString(
                        if (controller.isOcrOnlyMode()) R.string.reader_ocr_page_deleted
                        else R.string.reader_translate_page_deleted
                    )
                )
            }
        }
    }

    /** 状态浮层总开关（关闭后所有提示必须改走 Toast，否则用户点按钮毫无反馈）。 */
    private fun statusOverlayEnabled(): Boolean =
        PreferenceManager.getDefaultSharedPreferences(this)
            .getBoolean("status_overlay_enabled", true)

    /**
     * **阅读器所有用户提示的唯一出口**（用户口径 2026-10：「阅读器所有的提示报错信息全部使用
     * 顶部系统弹窗」，即截屏翻译那套 `TranslationStatusOverlay` —— 显示位置 / 时长走个性化设置，
     * 见 `Status_Position` / `Status_Duration`）。
     *
     * 判断与兜底只剩一份：[AppNotice]（全应用共用，书架也用同一套）。它内部判两条 ——
     * ① `status_overlay_enabled` 开关被关掉；② 没有「显示在其他应用上层」权限（浮层**静默失败**）
     * —— 任一成立就退回系统 Toast，否则用户点了按钮「毫无反馈」。
     *
     * @param autoDismiss 只有 [AppNotice.Style.PROGRESS] 用得上：false = 常驻到被替换
     *   （「正在超分…」这类进行中状态）。
     */
    private fun notifyUser(
        text: String,
        style: AppNotice.Style = AppNotice.Style.INFO,
        autoDismiss: Boolean = true,
        sticky: Boolean = false,
    ) = AppNotice.show(this, text, style, autoDismiss = autoDismiss, sticky = sticky)

    /**
     * **超分结果提示的统一出口**（用户口径：超分也要用 app 的「系统提示」，不要用手机底部 Toast）。
     *
     * ⚠️ **只收超分自己那条「正在超分…」，不再 `dismiss()` 清屏**（用户口径 2026-10）：
     * 「超分执行的时候也要有提示信息，而且要和翻译中**一起出现**」—— `dismiss()` 会把并排的
     * 「翻译中…」一起抹掉，那正是"两条并存"做不到的原因。收尾改由 [clearAllSrRunningChips]
     * 精确完成。（守卫 `SrReaderWiringTest.everySrNoticeClearsOnlyItsOwnRunningChip` 盯着这条。）
     *
     * @param isError 失败原因 → 红色 chip（可点复制，方便用户把原文发出来）；普通提示 → 黑底 chip
     */
    private fun showSrNotice(text: String, isError: Boolean) {
        clearAllSrRunningChips()
        notifyUser(text, if (isError) AppNotice.Style.ERROR else AppNotice.Style.INFO)
    }

    /**
     * 超分「进行中」提示的开合（**与「翻译中…」并排共存**，用户口径 2026-10）。
     *
     * ⚠️ 走 `AppNotice.showRunning` 而**不是** `Style.PROGRESS`：后者是 `showImmediate` =
     * **替换**顶部那一条 —— 超分一开始就把「翻译中…」顶掉，用户永远看不到两条并存
     * （`TranslationStatusOverlay.showRunning` 的注释里列了三个入口各自为什么不行）。
     *
     * ⚠️ **按页记账**：整章批量时每页都会起一次超分，几页可以同时在等 `OcrLock`。
     * 只存一个句柄的话后一页会覆盖前一页 → 前一页收尾时把**后一页**的芯片摘掉，
     * 屏幕上就是"芯片随机消失"。
     */
    private fun showSrRunning(page: Int, running: Boolean, toastIfUnavailable: Boolean = false) {
        clearSrRunningChip(page)   // 同页重复进入（重试 / 重翻）先收掉上一条，避免叠成两条
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
        if (running) {
            srRunningChipByPage[page] = AppNotice.showRunning(
                this,
                getString(R.string.sr_enhancing_page, displayPageNumber(page)),
                toastIfUnavailable = toastIfUnavailable,
            )
        }
    }

    /**
     * 手动点「超分 / 重新超分」时的进行中提示（与自动超分走同一条路）。
     *
     * ⚠️ 传 `toastIfUnavailable = true`：这是**一次用户点击**，只发一条 —— 浮层没权限时
     * 退化成 Toast，而不是像批量那样静默。静默的后果用户已经反馈过：
     * 「点了超分，屏幕上什么提示都没有」（2026-10 真机，浮层权限被拒）。
     */
    private fun showSrProgress(page: Int) = showSrRunning(page, running = true, toastIfUnavailable = true)

    private fun clearSrRunningChip(page: Int) {
        AppNotice.clearRunning(this, srRunningChipByPage.remove(page) ?: 0L)
    }

    /**
     * 收掉**全部**「正在超分…」芯片（超分出结果时要顶掉它们）。
     *
     * ⚠️ 只动超分自己这一类芯片：并排的「翻译中…」「正在翻译本章…」一条都不能碰 ——
     * 这正是它取代原来那句 `overlay.dismiss()` 的原因。
     */
    private fun clearAllSrRunningChips() {
        for (id in srRunningChipByPage.values) AppNotice.clearRunning(this, id)
        srRunningChipByPage.clear()
    }

    /** 注入「页图提供者」：适配器绑定页时优先取译文/原文渲染图（无则原图），
     *  避免 RecyclerView 重绑/复用把已显示的译图覆盖回原图。 */
    private fun applyPageImageSource() {
        val controller = translationController ?: return
        val provider: (Int) -> android.graphics.Bitmap? = { page -> controller.cachedDisplayBitmap(page) }
        pageAdapter?.setPageImageProvider(provider)
    }

    /**
     * 状态浮层（与截屏翻译路线一致）：检测中 / 翻译中 / 完成 / 失败。
     *
     * ⚠️ 两类消息的口径不同：
     * - **进行中**（DETECTING/TRANSLATING）是**连续状态**，直接走浮层的常驻芯片：
     *   浮层开关关掉时保持静默是那个设置本身的语义，不能退化成每页两条 Toast 刷屏。
     * - **结果/报错**（完成 / 失败 / 队列耗尽）走 [notifyUser] 统一出口，
     *   浮层画不出来（没权限）时至少还有 Toast，不会「翻完什么都没说」。
     * 成功/失败必须 dismiss 掉常驻的「翻译中」进度芯片，否则一直挂着（还会跨场景残留）。
     */
    private fun onTranslatePhase(phase: ReaderTranslatePhase, message: String?) {
        runOnUiThread {
            val p = translationController?.queuePage?.value ?: -1
            // 带页码：增量连续翻页时用户要看得出进度走到哪一页（与顶部章节胶囊统一为章内页码）
            fun withPage(base: String) =
                if (p >= 0) getString(R.string.reader_translate_status_page, base, displayPageNumber(p)) else base
            // 进行中的常驻芯片：唯一一处**有意**不走 notifyUser 的浮层用法（见上面的口径）
            fun progress(text: String) =
                TranslationStatusOverlay.getInstance(this).showImmediate(text, autoDismiss = false)

            when (phase) {
                // message 优先：分批时管线会给出「识别中（1/2）…」这类带批次的文案（与截屏翻译对齐）
                ReaderTranslatePhase.DETECTING -> {
                    setTranslatingPulse(true)
                    val fallback = if (translationController?.isOcrOnlyMode() == true) {
                        getString(R.string.reader_ocr_running)
                    } else {
                        getString(R.string.reader_translate_detecting)
                    }
                    progress(withPage(message ?: fallback))
                }
                ReaderTranslatePhase.TRANSLATING -> {
                    setTranslatingPulse(true)
                    progress(withPage(message ?: getString(R.string.reader_translate_in_progress)))
                }
                ReaderTranslatePhase.SUCCESS -> {
                    setTranslatingPulse(false)
                    TranslationStatusOverlay.getInstance(this).dismiss()
                    // message 携带缓存说明（「12 条里命中 3 条」）；无缓存命中时它是 null，走原文案。
                    // 用户必须能分辨「真的调了 API」和「全部命中缓存」——否则同页重翻会像凭空成功。
                    notifyUser(message ?: getString(R.string.reader_translate_done))
                    refreshProgressTranslation()
                    // 成功页要立刻出现三态按钮（此前要等下一次 onVisual 重绑才出现）
                    refreshTranslationChrome()
                }
                ReaderTranslatePhase.PARTIAL -> {
                    setTranslatingPulse(false)
                    TranslationStatusOverlay.getInstance(this).dismiss()
                    // 部分完成使用醒目警告提示（而非绿色成功），并立即刷新右下角琥珀色 ! 与三态按钮
                    notifyUser(
                        message ?: getString(R.string.reader_translate_state_partial),
                        AppNotice.Style.BRIEF_ERROR,
                    )
                    refreshProgressTranslation()
                    refreshTranslationChrome()
                }
                ReaderTranslatePhase.FAILED -> {
                    setTranslatingPulse(false)
                    TranslationStatusOverlay.getInstance(this).dismiss()
                    notifyUser(message ?: getString(R.string.reader_translate_failed), AppNotice.Style.ERROR)
                    refreshProgressTranslation()
                    // ⚠️ 必须刷新：失败感叹号只在 refreshTranslationChrome 里被置 VISIBLE，
                    // 而错误 chip 几秒后就自动消失 —— 不刷的话用户此后再也没有入口看失败原因
                    //（控制器发 FAILED 时不走 onVisual）
                    refreshTranslationChrome()
                }
                // 队列跑完：提示一下随即消失，翻页后队列会自动重启
                ReaderTranslatePhase.QUEUE_DRAINED -> {
                    setTranslatingPulse(false)
                    TranslationStatusOverlay.getInstance(this).dismiss()
                    notifyUser(
                        getString(
                            if (translationController?.isOcrOnlyMode() == true) R.string.reader_ocr_queue_drained
                            else R.string.reader_translate_queue_drained
                        )
                    )
                    refreshProgressTranslation()
                }
            }
        }
    }

    /** 翻到失败/部分完成页时点感叹号：竖排选项卡片展示失败原因，并支持快捷重试、查看日志或耗时甘特图。 */
    private fun showFailBubble() {
        val controller = translationController ?: return
        val pageIdx = currentPage
        val displayPage = displayPageNumber(pageIdx)
        val state = controller.stateOf(pageIdx)
        val isPartial = state == ImportedPageTranslation.STATE_PARTIAL
        val reason = controller.failMessageOf(pageIdx) ?: getString(R.string.reader_translate_failed)
        val title = getString(
            if (isPartial) R.string.reader_partial_page_title else R.string.reader_failed_page_title,
            displayPage,
        )
        val options = ArrayList<ReaderActionOption>(3)
        if (!controller.isOcrOnlyMode() && controller.busySource() == BusySource.NONE) {
            val info = controller.retryInfoOf(pageIdx)
            if (info.state == ImportedPageTranslation.STATE_PARTIAL && info.failedCount > 0) {
                options += ReaderActionOption(
                    title = getString(R.string.reader_retry_only_failed_title),
                    subtitle = getString(R.string.reader_fail_action_retry_partial_desc),
                    accent = true,
                ) {
                    val r = controller.translatePageWithPolicy(pageIdx, forceReOcr = false, onlyFailedBubbles = true)
                    if (r == TranslateClick.StartedManual) {
                        binding.ivTranslate.animate().rotationBy(360f).setDuration(420).start()
                    }
                    handleTranslateClickResult(controller, r)
                }
            } else if (info.state == ImportedPageTranslation.STATE_FAILED && info.hasOcrPayload) {
                options += ReaderActionOption(
                    title = getString(R.string.reader_retry_skip_ocr_title),
                    subtitle = getString(R.string.reader_fail_action_retry_ocr_desc),
                    accent = true,
                ) {
                    val r = controller.translatePageWithPolicy(pageIdx, forceReOcr = false, onlyFailedBubbles = false)
                    if (r == TranslateClick.StartedManual) {
                        binding.ivTranslate.animate().rotationBy(360f).setDuration(420).start()
                    }
                    handleTranslateClickResult(controller, r)
                }
            }
        }
        options += ReaderActionOption(
            title = getString(R.string.log_viewer_title),
            subtitle = getString(R.string.reader_fail_action_logs_desc),
            accent = options.isEmpty(),
        ) {
            com.moe.starflow.ui.telemetry.PipelineTraceExplorerActivity.openLogs(this@MangaReaderActivity)
        }
        options += ReaderActionOption(
            title = getString(R.string.pipeline_gantt_action),
            subtitle = getString(R.string.reader_fail_action_gantt_desc),
        ) {
            com.moe.starflow.ui.telemetry.PipelineGanttSheet.showForRecordKey(
                this@MangaReaderActivity,
                com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(controller.translationKeyOf(), pageIdx),
                "P$displayPage",
            )
        }
        showReaderActionSheet(
            title = title,
            message = reason,
            options = options,
            cancelTextRes = R.string.close,
        )
    }

    /** 同步翻译浮层组：成功页显示三态按钮、失败页显示感叹号；隐藏态 / Webtoon 整组隐藏。 */
    /** 图片接口只返回文本：可滚动译文弹窗；复制按钮与清除/删除确认同一套阅读器配色。 */
    private fun showImageTextDialog(text: String) {
        if (text.isBlank()) return
        ReaderDialogs.show(this, isDarkBackground()) {
            setTitle(R.string.image_translate_text_title)
            setMessage(text)
            setPositiveButton(R.string.user_known, null)
            setNeutralButton(R.string.image_translate_copy) { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("image translation", text))
            }
        }
    }

    private fun refreshTranslationChrome() {
        // 用户在中间点过一下的「隐藏上下 UI」：整组收起，直到再点一次中间。
        // ⚠️ 必须在 controller 判空之前：否则控制器未就绪时整组会留在屏幕上没人收。
        if (chromeHidden) {
            dismissTranslateModePopup()
            binding.translateGroup.visibility = View.GONE
            binding.srGroup.visibility = View.GONE
            return
        }
        binding.translateGroup.visibility = View.VISIBLE
        // Webtoon 不使用超分底图，超分组保持隐藏（即使 controller 尚未就绪也不闪出）
        if (mode == 3) binding.srGroup.visibility = View.GONE

        val controller = translationController ?: return
        val state = controller.stateOf(currentPage)
        val ocrOnly = controller.isOcrOnlyMode()
        val translated = !ocrOnly && ImportedPageTranslation.hasTranslatedOverlay(state)
        val ocrComplete = ocrOnly && controller.hasOcr(currentPage)
        val failedOrPartial = ImportedPageTranslation.isFailedOrPartial(state)
        val partial = state == ImportedPageTranslation.STATE_PARTIAL
        val hasImageText = controller.imageTextOf(currentPage) != null

        // 全阅读模式（含 Webtoon）统一展示单页三态按钮（图片无坐标纯文本页则用于重开文本弹窗）。
        binding.btnToggleTranslate.visibility = if (translated || ocrComplete) View.VISIBLE else View.GONE
        binding.btnFailTranslate.visibility = if (failedOrPartial) View.VISIBLE else View.GONE
        if (failedOrPartial) {
            binding.ivFailTranslate.imageTintList = android.content.res.ColorStateList.valueOf(
                if (partial) 0xFFFFB74D.toInt() else 0xFFFF8A80.toInt()
            )
            val warnDesc = getString(
                if (partial) R.string.reader_translate_partial_badge_desc
                else R.string.reader_translate_failed_badge
            )
            binding.btnFailTranslate.contentDescription = warnDesc
            binding.ivFailTranslate.contentDescription = warnDesc
        }
        // 清除本页译文（**最右边**，用户口径）：只在当前页**有译文（含部分完成）**时出现
        binding.btnClearTranslate.visibility = if (translated) View.VISIBLE else View.GONE
        refreshSrButtons(controller)
        // 窄屏/大显示比例保护：当右下 4 枚按钮与左下超分组同屏出现时，略微收紧按钮宽防碰撞
        val dm = resources.displayMetrics
        val compactChrome = translated && failedOrPartial &&
            binding.srGroup.visibility == View.VISIBLE &&
            dm.widthPixels < (380f * dm.density)
        val targetBtnWidthPx = ((if (compactChrome) 35f else 40f) * dm.density).toInt()
        listOf(binding.btnToggleTranslate, binding.btnFailTranslate, binding.btnTranslate, binding.btnClearTranslate)
            .forEach { btn ->
                val lp = btn.layoutParams
                if (lp != null && lp.width != targetBtnWidthPx) {
                    lp.width = targetBtnWidthPx
                    btn.layoutParams = lp
                }
            }
        // 翻译按钮图标：成功 → 重翻图标；未译/失败 → 翻译图标
        binding.ivTranslate.setImageResource(
            if (translated || ocrComplete) R.drawable.ic_refresh else R.drawable.ic_reader_translate
        )
        if (translated || ocrComplete) {
            binding.ivToggleTranslate.setImageResource(overlayModeIcon(controller.currentVisual(currentPage)))
        }
        val toggleDescription = if (hasImageText) {
            getString(R.string.image_translate_text_title)
        } else {
            getString(if (ocrOnly) R.string.reader_ocr_toggle_desc else R.string.reader_toggle_desc)
        }
        binding.btnToggleTranslate.contentDescription = toggleDescription
        binding.ivToggleTranslate.contentDescription = toggleDescription
    }

    /** 三态图标（与截屏翻译一致：相机=译文 / 图库=原文 / 眼睛=纯原图）。 */
    private fun overlayModeIcon(mode: TranslationCacheManager.OverlayMode): Int = when (mode) {
        TranslationCacheManager.OverlayMode.TRANSLATED -> android.R.drawable.ic_menu_camera
        TranslationCacheManager.OverlayMode.ORIGINAL -> android.R.drawable.ic_menu_gallery
        else -> android.R.drawable.ic_menu_view
    }

    /**
     * 超分三件套的显隐与图标（**与翻译三件套完全对称**，用户口径 2026-10）：
     *
     * | 元素 | 何时显示 | 图标 |
     * |---|---|---|
     * | `btn_sr_page` 超分/重新超分 | 超分开启时**恒显示** | 有结果 → `ic_refresh`（同"重翻"）；无 → `ic_reader_sr` |
     * | `btn_sr_toggle` 原图⇄超分 | **有结果才显示**（同三态按钮） | 正显示超分图 → `ic_reader_sr` + 高亮蓝；显示原图 → 图库图标 + 白 |
     * | `btn_sr_clear` 删除超分结果 | **有结果才显示**（同清除译文） | 删除图标 |
     *
     * ⚠️ 超分关闭时三枚一起 GONE（用户口径：阅读器不显示超分相关按钮）。
     * ⚠️ 以前只有一枚按钮既跑超分又切换 —— 用户看不出点下去会发生什么
     *    （真机反馈「切换按钮和超分按钮重复了」「超分完之后为什么没办法切换」）。
     */
    private fun refreshSrButtons(controller: ReaderTranslationController) {
        val action = controller.srActionOf(currentPage)
        // ⚠️ **整组的显隐在这里统一决定**（它现在是独立的一组，不再挂在翻译组里）：
        // 超分关闭 → 整组 GONE；Webtoon（mode==3）/ 隐藏上下 UI 时也整组 GONE。
        // ⚠️ 注意：**只有"超分功能关闭"才 GONE** —— 用户把某一页切回原图**不是**关闭超分，
        //    那一页的三枚按钮必须留着（否则就再也切不回超分图了，真机踩过）。
        if (action == ReaderTranslationController.SrAction.HIDDEN || chromeHidden || mode == 3) {
            binding.srGroup.visibility = View.GONE
            return
        }
        binding.srGroup.visibility = View.VISIBLE
        val hasResult = controller.hasSrResult(currentPage)
        // ① 超分 / 重新超分：恒显示
        binding.btnSrPage.visibility = View.VISIBLE
        binding.ivSrPage.setImageResource(if (hasResult) R.drawable.ic_refresh else R.drawable.ic_reader_sr)
        val busy = action == ReaderTranslationController.SrAction.BUSY
        binding.btnSrPage.isEnabled = !busy
        binding.ivSrPage.alpha = if (busy) 0.4f else 1f
        // ② 二态切换 + ③ 删除：**有超分结果才出现**
        binding.btnSrToggle.visibility = if (hasResult) View.VISIBLE else View.GONE
        binding.btnSrClear.visibility = if (hasResult) View.VISIBLE else View.GONE
        if (hasResult) {
            val showingSr = controller.srBaseOn(currentPage)
            binding.ivSrToggle.setImageResource(
                if (showingSr) R.drawable.ic_reader_sr else android.R.drawable.ic_menu_gallery
            )
            binding.ivSrToggle.imageTintList = android.content.res.ColorStateList.valueOf(
                if (showingSr) 0xFF55AEEA.toInt() else Color.WHITE
            )
        }
    }

    /**
     * 「超分 / 重新超分」：无条件跑一次（有结果就覆盖）。
     *
     * ⚠️ **只有这一路才挂「正在超分…」常驻提示**；二态切换是瞬时的（真机日志实证：
     * 切换时冒一句「正在超分第 N 页…」会让用户以为"没法切换，它又重超了一遍"）。
     *
     * ## 被"自动进程"挡住时：单击提示、双击关掉它（用户口径 2026-10-01）
     * 「自动翻译 / 增量翻译 / 翻译本章 / 超分本章 开启状态，**不管有没有开翻译自动超分**，
     *  都不能点超分和重新超分按钮进行工作；第一次提示，第二次关闭自动进程后才能正常使用，
     *  关闭也要有对应提示」—— 与右下角翻译按钮**完全同一套语义**（那里也是单击 Hint、双击取消）。
     *
     * ⚠️ **按钮保持可点**（不置灰）：置灰就没有"第一次提示"了，用户只会觉得按钮坏了。
     */
    private fun onSrEnhanceClicked() {
        val controller = translationController ?: return
        // ⚠️ **页号必须在点击这一刻抓下来**（用户报的 bug 2026-10-01：「超分第二页，翻到第三页
        //    却显示第三页超分完成」）。超分单页要跑几十秒到几分钟，协程恢复时 `currentPage`
        //    早就跟着手指翻走了 —— 超分本身打的是 `page`（参数在挂起前求值，没错），
        //    但**提示文案**在 `await` 之后才拼 `currentPage + 1` → 报成了用户当下停留的那一页。
        //    凡是"先挂起、再报页码"的地方都要用这个快照。
        val page = currentPage
        // 单击 = 只提示、绝不打断；快速双击 = 关掉挡路的那个进程
        val now = SystemClock.elapsedRealtime()
        val isDouble = now - lastSrClickMs <= DOUBLE_CLICK_MS
        lastSrClickMs = if (isDouble) 0L else now

        // ① 本页自己正在超分：维持原样（那是"这一页的产物还在写"，与"别的进程挡着"不是一回事）
        if (controller.srActionOf(page) == ReaderTranslationController.SrAction.BUSY) {
            showSrNotice(getString(R.string.sr_fail_busy), isError = false)
            return
        }
        // ② 有「自动进程」在跑 → 第一次提示、第二次关掉它，两次都不动手超分
        val busy = controller.busySource()
        if (busy != BusySource.NONE) {
            showSrNotice(
                if (isDouble) controller.cancelBusy(busy) else controller.busyHint(busy),
                isError = false,
            )
            refreshTranslationChrome()
            return
        }
        binding.btnSrPage.isEnabled = false
        showSrProgress(page)
        lifecycleScope.launch {
            val result = controller.onSrButtonClicked(page)
            binding.btnSrPage.isEnabled = true
            refreshTranslationChrome()
            when (result) {
                is ReaderTranslationController.SrClickResult.Failed -> showSrNotice(result.message, isError = true)
                // ⚠️ 报的是**发起时那一页**，不是"现在停在哪一页"
                is ReaderTranslationController.SrClickResult.Done ->
                    showSrNotice(getString(R.string.sr_done_page, displayPageNumber(page)), isError = false)
            }
        }
    }

    /**
     * 「原图 ⇄ 超分底图」二态切换（瞬时，**不发任何提示**）。
     *
     * ⚠️ 不提示是**用户明确要求**（2026-10-01：「切换超分原图不要提示」）。原来切换会报一句
     * 「第 N 页已切回原图显示（超分文件保留）」—— 那是**解释性**文案，而二态切换的结果
     * 用户一眼就看得见（画面变了、图标高亮了），再弹一条只会盖住别的提示条；
     * "超分文件保留"更是答非所问（用户没问文件去哪了）。
     * ⚠️ 页号仍要**先抓下来**：`toggleSrBase` 是挂起函数，返回后 `currentPage` 可能已经翻页
     * （同 `onSrEnhanceClicked` 那个 bug 的成因）。
     */
    private fun onSrToggleClicked() {
        val controller = translationController ?: return
        val page = currentPage
        lifecycleScope.launch {
            controller.toggleSrBase(page)
            refreshTranslationChrome()
        }
    }

    /** 「删除本页超分结果」：**二次确认**（与清除译文同一约定：所有删除都要确认）。 */
    private fun onSrClearClicked() {
        val controller = translationController ?: return
        // ⚠️ 页号在**弹确认框之前**抓：确认框是异步的，用户完全可能在框开着的时候翻页 ——
        //    不抓的话「第 3 页的超分图会被删除」这句提示写着第 3 页，实际删的却是翻过去之后的第 5 页。
        //    （与 `onSrEnhanceClicked` 的报错页号是同一个成因，见那里的注释。）
        val page = currentPage
        ReaderDialogs.show(this, isDarkBackground()) {
            setTitle(R.string.reader_sr_clear_confirm_title)
            setMessage(getString(R.string.reader_sr_clear_confirm_msg, displayPageNumber(page)))
            setPositiveButton(R.string.reader_sr_clear_ok) { _, _ ->
                lifecycleScope.launch {
                    val deleted = controller.deleteSrResult(page)
                    refreshTranslationChrome()
                    showSrNotice(
                        getString(
                            if (deleted) R.string.sr_clear_done_page else R.string.sr_clear_none_page,
                            displayPageNumber(page),
                        ),
                        isError = false,
                    )
                }
            }
            setNegativeButton(R.string.cancel, null)
        }
    }
    /** 刷新进度条上的「已翻译」绿色区间。 */
    private fun refreshProgressTranslation() {
        refreshProgressMarks(progressScope())
        // 顺带把打开着的面板一起刷新：面板是打开那一刻的快照，宿主不推它就停在旧状态
        // （`ReaderMenuSheet.notifyTranslateChanged` 以前从来没有调用方 —— 面板开着时
        // 译文在涨、每页列表与汇总却一直不动）
        //
        // ⚠️ **必须节流**：本方法在每页的每个阶段变化（QUEUED/OCR/TRANSLATE/结算 ≈ 4 次/页）都会被调，
        // 而面板推送要排序全部页记录 + 整表重建（`notifyDataSetChanged` + childRowsOf 扫描）——
        // 章节任务跑起来就是主线程持续掉帧。300ms 合并一次，肉眼无差别。
        val sheet = supportFragmentManager.findFragmentByTag(ReaderMenuSheet.TAG) as? ReaderMenuSheet ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastPanelPushMs < PANEL_PUSH_MIN_MS) return
        lastPanelPushMs = now
        // 状态由面板自己从 `cb.currentChapterState()` 回读（唯一状态源），宿主只负责"叫它刷新"
        sheet.notifyTranslateChanged()
    }

    /** 上一次把状态推给面板的时刻（节流用，见 [refreshProgressTranslation]）。 */
    private var lastPanelPushMs = 0L

    /**
     * 进度条上的两条细色带（绿=已翻译、紫=已超分）。
     *
     * ⚠️ 两者都喂**章内**页号（[scope]）：整本的集合原样传进去，本章以外的页会被
     * `computeTranslatedRuns` 当越界页丢掉，剩下的又会按整本刻度落到别的章的位置上。
     * 超分与翻译是**互相独立**的两个维度（一页可以"翻了没超"或"超了没翻"），所以各喂各的集合。
     */
    private fun refreshProgressMarks(scope: ReaderProgressScope) {
        binding.readerProgress.setTranslatedPages(
            scope.localPages(translationController?.completedPages() ?: emptySet())
        )
        // 超分那一条**独立**的紫色区间（用户口径：超分过的页也要在进度条上有标记）。
        // 与绿色分居粗带两侧：绿在粗带中间、紫在粗带下方，一页可以"翻了没超"或"超了没翻"，互不遮盖。
        binding.readerProgress.setSrPages(
            scope.localPages(translationController?.srPages() ?: emptySet())
        )
    }

    /**
     * 把面板状态**立即**推一次。
     *
     * ⚠️ 与 [refreshProgressTranslation] 的节流版分工不同：那个是**高频**路径（每页四个阶段变化）
     * 必须合并；这里是**用户显式操作**（点了超分本章 / 清空本章），晚 300ms 才更新会被当成"点了没反应"。
     */
    private fun pushPanelNow() {
        val sheet = supportFragmentManager.findFragmentByTag(ReaderMenuSheet.TAG) as? ReaderMenuSheet ?: return
        lastPanelPushMs = android.os.SystemClock.elapsedRealtime()
        sheet.notifyTranslateChanged()
    }

    private fun scheduleSaveReadProgress(page: Int) {
        if (!::manga.isInitialized || !::source.isInitialized || source.size <= 0) return
        val clamped = page.coerceIn(0, source.size - 1)
        pendingProgressPage = clamped
        progressSaveJob?.cancel()
        progressSaveJob = lifecycleScope.launch(Dispatchers.IO) {
            delay(300)
            val target = pendingProgressPage
            if (target < 0) return@launch
            pendingProgressPage = -1
            runCatching {
                ImportedMangaStore.patch(applicationContext, manga) {
                    it.copy(lastReadPage = target, lastReadAt = System.currentTimeMillis())
                }
            }
        }
    }

    private fun flushReadProgress() {
        progressSaveJob?.cancel()
        progressSaveJob = null
        if (!::manga.isInitialized) return
        val target = pendingProgressPage
        if (target < 0) return
        pendingProgressPage = -1
        val appCtx = applicationContext
        val book = manga
        val prevFlush = progressFlushJob
        progressFlushJob = ReaderActivityRegistry.progressFlushScope.launch {
            prevFlush?.join()
            runCatching {
                ImportedMangaStore.patch(appCtx, book) {
                    it.copy(lastReadPage = target, lastReadAt = System.currentTimeMillis())
                }
            }
        }
    }

    /** Webtoon 单页视觉更新：只重绑刚完成/删除/预热的那一页（仅当前章内有效），避免无谓重绑邻页。 */
    private fun applyWebtoonPageVisual(pageIndex: Int) {
        if (translationController == null) return
        refreshTranslationChrome()
        refreshProgressTranslation()
        val adapter = binding.webtoonList.adapter as? WebtoonAdapter ?: return
        val local = adapter.localPosition(pageIndex)
        if (local != RecyclerView.NO_POSITION) {
            adapter.notifyItemChanged(local)
        }
    }

    /** 把指定页显示切到 controller 的当前态（译文/原文/原图）。
     *  不直接写 visibleImage（它可能是邻页，写错视图 = 错图）；而是把该页当前态渲染图预热进缓存后
     *  `notifyItemChanged` 重绑，由适配器经「页图提供者」按【槽位】取回正确的图。 */
    private fun applyPageVisual(pageIndex: Int) {
        val controller = translationController ?: return
        refreshTranslationChrome()
        // 进度条的绿色「已翻译」区间在每次翻译完成后都要刷新。
        // ⚠️ 必须挂在这里：后台队列页翻完时 `onPhase` 被有意静音（不给非当前页刷状态浮层），
        // 而本方法由控制器的 onVisual 对**每一页**完成都会调用 → 是唯一能覆盖队列页的刷新点。
        refreshProgressTranslation()
        // Webtoon：译图由 prewarmWebtoon 限范围预热，这里只把附近几页重绑即可
        if (mode == 3) {
            refreshWebtoonRange(pageIndex)
            return
        }
        val state = controller.stateOf(pageIndex)
        val hasOverlay = ImportedPageTranslation.hasTranslatedOverlay(state) || controller.hasOcr(pageIndex)
        val visual = if (hasOverlay) controller.currentVisual(pageIndex) else null
        adjacentPrewarmJob?.cancel()
        adjacentPrewarmJob = null
        if (visual != null && visual != TranslationCacheManager.OverlayMode.PLAIN &&
            controller.cachedDisplayBitmap(pageIndex) != null
        ) {
            pageVisualJob?.cancel()
            pageVisualJob = null
            pageAdapter?.notifyItemChanged(pageIndex)
            scheduleAdjacentPrewarm(pageIndex)
            return
        }
        pageVisualJob?.cancel()
        pageVisualJob = lifecycleScope.launch(Dispatchers.IO) {
            if (visual != null && visual != TranslationCacheManager.OverlayMode.PLAIN) {
                try {
                    controller.visualBitmap(pageIndex, visual) // 渲染 + 预热缓存
                } catch (oom: OutOfMemoryError) {
                    LogCollector.e("MangaReader", "渲染译图内存不足 page=$pageIndex", oom)
                    controller.trimMemoryCaches()
                }
            } else {
                // 没有 overlay 可渲染（未翻译 / 纯原图态）：仍要把**显示底图**预热进内存 ——
                // 适配器取图走 `cachedDisplayBitmap`，它只读内存；不预热的话开着超分也只显示糊的原图。
                controller.warmSrBase(pageIndex)
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                // 底图的探测发生在 IO 侧（`srModelByPage` 在那里 seed）→ 回来后再刷一次右下角按钮
                refreshTranslationChrome()
                pageAdapter?.notifyItemChanged(pageIndex)
                if (pageIndex == currentPage) {
                    scheduleAdjacentPrewarm(pageIndex)
                }
            }
        }
    }

    private fun scheduleAdjacentPrewarm(center: Int) {
        if (mode == 3 || !::source.isInitialized || isFinishing || isDestroyed) return
        val controller = translationController ?: return
        val total = source.size
        if (total <= 1) return
        val targets = listOf(center + 1, center - 1).filter { it in 0 until total }.distinct()
        if (targets.isEmpty()) return
        adjacentPrewarmJob?.cancel()
        adjacentPrewarmJob = lifecycleScope.launch(Dispatchers.IO) {
            for (p in targets) {
                if (!isActive) break
                controller.prewarmPage(p)
            }
        }
    }

    private fun openPagePreview() {
        // 预览网格 = **当前章**口径（与进度条/胶囊同一个 scope）：长按的是本章的进度条，
        // 网格里就不该混进整本书别的章（用户口径 2026-11：「长按应该是选择当前章节的预览，
        // 而不是整部书所有的章节」）。章表缺失/过期时 scope 已退回整本，这里不用再判。
        val scope = progressScope()
        // dark = 阅读背景深浅（缩略图预览弹窗也要适配，不再恒白底）
        ReaderPagePreviewDialog(
            context = this,
            source = source,
            pages = scope.pageRange(source.size),
            currentPage = currentPage,
            chapterLabel = currentChapter()?.let { mangaChapterLabel(this, it) },
            dark = isDarkBackground(),
        ) { page ->
            goToPage(page)
            refreshOverlay()
        }.show()
    }

    // ===== 底部工具栏 =====

    private fun showMenu() {
        dismissTranslateModePopup()
        cancelPendingManualTranslateClick()
        lastTranslateClickMs = 0L
        if (supportFragmentManager.findFragmentByTag(ReaderMenuSheet.TAG) != null) return
        val dark = isDarkBackground()
        // 调色对比图：异步加载当前页
        lifecycleScope.launch {
            val previewBmp = withContext(Dispatchers.IO) { source.loadFull(currentPage) }
            // 「处理后」预览格要能看到**超分结果**（用户口径）：必须在 IO 侧准备好，
            // 面板是主线程构建的，绝不能在里面读盘/缩放（那正是"开面板卡死"的老毛病）。
            val srPreview = previewBmp?.let { bmp ->
                withContext(Dispatchers.IO) {
                    translationController?.srPreviewFor(currentPage, bmp.width)
                }
            }
            // ⚠️ 超分没有产出时（超分关着 / 没下载模型 → 没有已落盘的超分图），「处理后」预览格
            //    必须自己跑一遍 **Anime4K**：否则右侧永远等于原图，切 Anime4K 档位看不到任何变化
            //    （用户报的"切了档预览没反应"）。而在面板里跑推理就是"一点就卡"，
            //    所以和 srPreview 一样**在 IO 侧算好**再交给面板。
            val anime4kPreview = if (previewBmp != null && srPreview == null) {
                withContext(Dispatchers.IO) { anime4kPreviewFor(previewBmp) }
            } else {
                null
            }

            // 面板打开时不再回退手动；这里取当前模式作为初始快照，后续一切变化仍经 currentTranslateMode 单源回读。
            val modeBeforeOpen = translationController?.translateMode?.value
                ?: ReaderTranslationController.MODE_MANUAL
            val sheet = ReaderMenuSheet(
                ReaderMenuState(
                    mode = mode,
                    animation = animationMode,
                    bg = bgMode,
                    autoTurn = autoTurnEnabled,
                    intervalSec = autoTurnIntervalSec,
                    pageDivider = pageDividerEnabled,
                    pageDividerColor = pageDividerColor,
                    colorFilter = colorFilter,
                    rotateLabel = rotateLabel(),
                    downloadLabel = getString(R.string.reader_download_original),
                    isDarkPanel = dark,
                    previewBitmap = previewBmp,
                    srPreviewBitmap = srPreview,
                    anime4kPreviewBitmap = anime4kPreview,
                    ocrOnly = translationController?.isOcrOnlyMode() == true,
                    translateMode = modeBeforeOpen,
                    debounceMs = translationController?.debounceMs?.value ?: 500,
                    aheadPages = translationController?.aheadPages?.value ?: 5,
                    pageTranslations = translationController?.records() ?: emptyList(),
                    chapters = chapters,
                    currentChapter = currentChapterIndex(),
                    chapterJobs = translationController?.chapterJobs?.value.orEmpty()
                        .associate { it.chapterIndex to it.state },
                    chapterJobDone = translationController?.chapterJobs?.value.orEmpty()
                        .associate { it.chapterIndex to it.done },
                    chapterJobTotal = translationController?.chapterJobs?.value.orEmpty()
                        .associate { it.chapterIndex to it.total },
                    waitingPages = translationController?.panelWaitingPages() ?: emptySet(),
                    ocrPages = translationController?.ocrPages() ?: emptySet(),
                    translatingPages = translationController?.translatingPages() ?: emptySet(),
                    // ⚠️ 读默认 prefs（与控制器/写入侧同一个文件，别用阅读器自己的 `prefs`）
                    concurrency = TranslationConcurrency.mangaConcurrency(
                        applicationContext,
                        PreferenceManager.getDefaultSharedPreferences(applicationContext),
                    )
                ),
            ReaderMenuCallbacks(
                onMode = { m ->
                    prefs.edit().putInt(KEY_MODE, m).apply()
                    mode = m
                    applyPager()
                    goToPage(currentPage)
                    // 切模式后按钮组显隐（含超分组）重刷
                    refreshTranslationChrome()
                    // Webtoon ↔ 分页切换后重算自动翻页（webtoon 禁用、分页按开关恢复）
                    updateAutoTurn()
                },
                onAnimation = { a -> prefs.edit().putInt(KEY_ANIM, a).apply(); animationMode = a; applyAnimation() },
                onBackground = { b -> prefs.edit().putInt(KEY_BG, b).apply(); bgMode = b; applyBackground() },
                onAutoTurn = { enabled, interval ->
                    prefs.edit().putBoolean(KEY_AUTO_TURN, enabled).putInt(KEY_INTERVAL, interval).apply()
                    autoTurnEnabled = enabled
                    autoTurnIntervalSec = interval
                    updateAutoTurn()
                },
                // 「页面分隔线」（仅连续滚动）：写 prefs + 立即灌给适配器（不重绑、不重解码）
                onPageDivider = { enabled ->
                    prefs.edit().putBoolean(ReaderPageDivider.KEY_ENABLED, enabled).apply()
                    pageDividerEnabled = enabled
                    (binding.webtoonList.adapter as? WebtoonAdapter)?.setPageDivider(enabled, pageDividerColor)
                },
                onPageDividerColor = { color ->
                    prefs.edit().putInt(ReaderPageDivider.KEY_COLOR, color).apply()
                    pageDividerColor = color
                    (binding.webtoonList.adapter as? WebtoonAdapter)?.setPageDivider(pageDividerEnabled, color)
                },
                onColorFilterChanged = { f -> applyColorFilter(f) },
                onResetColor = {
                    // 复用 applyColorFilter：它写 prefs + 更新 colorFilter + 给**两条适配器**上实时滤镜。
                    // 原来这里手写 prefs 后调 reloadCurrentPageColor()（notifyItemChanged 触发重绑，
                    // 重新解码是异步的）→ 点重置后页面不会立刻恢复，面板侧也拿不到任何刷新信号。
                    applyColorFilter(ReaderColorFilter.EMPTY)
                },
                onRotate = { updateRotateMode((rotateMode + 1) % 3, persist = true) },
                onDownload = { showDownloadDialog() },
                onBookData = { com.moe.starflow.library.BookDataActivity.open(this@MangaReaderActivity,
                    com.moe.starflow.library.BookRef(manga.libraryLocationId, "manga", manga.bookUuid),
                    currentPage = currentPage) },
                onSettings = {
                    // 从个性化设置返回后重建阅读器（配置项要重新读取才生效，见 onStart）。
                    // 离开阅读器时 onStop 已将自动翻译回退手动，返回后不自动恢复旧模式。
                    returnedFromSettings = true
                    restoredTranslateMode = -1
                    startActivity(Intent(this@MangaReaderActivity, SettingPageActivity::class.java)
                        .putExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, SettingPageActivity.TYPE_FRAGMENT_PERSONALIZATION))
                },
                onDeveloperSettings = {
                    startActivity(Intent(this@MangaReaderActivity, SettingPageActivity::class.java)
                        .putExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, SettingPageActivity.TYPE_FRAGMENT_DEVELOPER))
                },
                // ⚠️ 面板必须能回读宿主**真实**模式：onPanelOpened 里 setPanelOpen(true) 会把模式
                // 回退到手动（ReaderTranslationController.pauseToManual）。面板若只认打开时的旧快照，
                // 就会显示「自动」而实际是手动 —— 用户想切回自动时点的正是那个已勾选的条目，
                // RadioButton 同组内重复选中不派发回调 → 模式彻底切不动。
                currentTranslateMode = { translationController?.translateMode?.value ?: 0 },
                onTranslateMode = { m ->
                    cancelPendingManualTranslateClick()
                    lastTranslateClickMs = 0L
                    if (activeDebugEngine() != null && m != ReaderTranslationController.MODE_MANUAL) {
                        // 调试模式只分析当前页；批处理模式必须先关调试，不能静默改成手动
                        translationController?.setMode(ReaderTranslationController.MODE_MANUAL)
                        (supportFragmentManager.findFragmentByTag(ReaderMenuSheet.TAG) as? ReaderMenuSheet)
                            ?.setTranslateMode(ReaderTranslationController.MODE_MANUAL)
                        notifyUser(getString(R.string.manga_debug_requires_off))
                    } else {
                        translationController?.setMode(m)
                        // 切回手动时队列已停，「翻译中…」常驻芯片必须清掉，否则会一直挂在屏幕上
                        if (m == ReaderTranslationController.MODE_MANUAL) {
                            TranslationStatusOverlay.getInstance(this@MangaReaderActivity).dismiss()
                        }
                    }
                    refreshTranslationChrome()
                },
                onDebounceMs = { ms ->
                    val controller = translationController
                    if (controller != null && controller.debounceMs.value != ms) {
                        controller.debounceMs.value = ms
                        onTranslationParamChangedFromPanel()
                    }
                },
                onAheadPages = { n ->
                    val controller = translationController
                    if (controller != null && controller.aheadPages.value != n) {
                        controller.aheadPages.value = n
                        onTranslationParamChangedFromPanel()
                    }
                },
                onTranslationParamChanged = { onTranslationParamChangedFromPanel() },
                onTranslatePageJump = { page -> goToPage(page) },
                // 底部面板开合不再中断/回退自动翻译，也不隐藏顶部进度浮层；关闭时不打断已在运行的队列
                onPanelOpened = {
                    cancelPendingManualTranslateClick()
                    lastTranslateClickMs = 0L
                    translationController?.setPanelOpen(true)
                },
                onPanelClosed = {
                    if (activeDebugEngine() != null) translationController?.setMode(ReaderTranslationController.MODE_MANUAL)
                    translationController?.setPanelOpen(false)
                },
                onOpenExecutionModeSettings = {
                    startActivity(Intent(this@MangaReaderActivity, SettingPageActivity::class.java)
                        .putExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, SettingPageActivity.TYPE_FRAGMENT_TRANSLATE_MODE))
                },
                onOpenModelManagement = {
                    startActivity(Intent(this@MangaReaderActivity, SettingPageActivity::class.java)
                        .putExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, SettingPageActivity.TYPE_FRAGMENT_MODEL_MANAGEMENT))
                },
                onOpenApiConfig = {
                    startActivity(Intent(this@MangaReaderActivity, SettingPageActivity::class.java)
                        .putExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, SettingPageActivity.TYPE_FRAGMENT_API_CONFIG))
                },
                // 超分模型行：跳模型管理页的「超分」Tab（EXTRA_MODEL_SHOW_SR 让页面直接落在超分那一页）
                onOpenSrModelManagement = {
                    startActivity(Intent(this@MangaReaderActivity, SettingPageActivity::class.java)
                        .putExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, SettingPageActivity.TYPE_FRAGMENT_MODEL_MANAGEMENT)
                        .putExtra(SettingPageActivity.EXTRA_MODEL_SHOW_SR, true))
                },
                // 阅读器独立超分开关：值已由面板写入 prefs，这里只负责提示。
                // ⚠️ 不在这里预热引擎：2x 模型加载要 1s+，开关一拨就卡一下体感很差；
                //   首次真正翻页时自然建立，失败也会按约定静默降级回原图。
                onReaderSrChanged = { enabled ->
                    // 用户口径：超分的提示也走 app 状态浮层，不用手机底部 Toast
                    showSrNotice(
                        getString(if (enabled) R.string.reader_sr_switch_on else R.string.reader_sr_switch_off),
                        isError = false,
                    )
                    // 开关改的是**显示的底图**（超分底图 ⇄ 原图）→ 与字号/Anime4K 同一条链路：
                    // 作废渲染缓存 + 重渲染当前页。不作废的话关掉开关画面上还是超分图。
                    onAnime4kModeChangedFromPanel()
                    refreshTranslationChrome()
                },
                onReaderSrAutoChanged = { enabled ->
                    showSrNotice(
                        getString(if (enabled) R.string.reader_sr_auto_on else R.string.reader_sr_auto_off),
                        isError = false,
                    )
                },
                // ===== 章节卡片：主按钮（翻译本章/暂停/继续）+ 次按钮（清除本章译文/取消）=====
                onChapterSelected = { index -> goToChapterIndex(index) },
                // 超分记录列表（面板切到「超分」页签）同源接线
                onSrChapterPrimary = { index -> onSrChapterPrimaryClicked(index) },
                onSrChapterSecondary = { index -> confirmClearChapterSr(index) },
                onSrDeletePage = { page -> confirmDeleteSrPage(page) },
                onChapterPrimary = { index -> onChapterPrimaryClicked(index) },
                onChapterSecondary = { index -> onChapterSecondaryClicked(index) },
                onWholeBookPrimary = { onWholeBookPrimaryClicked() },
                onWholeBookCancel = { onWholeBookCancelClicked() },
                // 面板行内「删除」与右下角清除图标共用同一个确认流程
                onDeletePage = { page -> confirmClearPage(page) },
                currentChapterState = { chapterPanelState() },
                onConcurrency = { n ->
                    // ⚠️ 必须写**默认 prefs**：控制器（`ReaderTranslationController.appPrefs`）与
                    // `TranslationConcurrency.mangaConcurrency` 都读 `getDefaultSharedPreferences`。
                    // 写到阅读器自己的 `manga_reader` 文件里，滑块看着能调、值也存下来了，
                    // 但批量翻译永远用默认值 —— 静默失效（典型的"两个 prefs 文件"坑）。
                    val sp = PreferenceManager.getDefaultSharedPreferences(applicationContext)
                    val prev = TranslationConcurrency.mangaConcurrency(applicationContext, sp)
                    sp.edit().putInt(TranslationConcurrency.KEY_MANGA, n).apply()
                    if (prev != n) onTranslationParamChangedFromPanel()
                },
                // 面板里拖字号滑块 / 切「自动」：作废已渲染译图并重渲染当前页
                onFontSizeChanged = { onFontSizeChangedFromPanel() },
                // Anime4K 档位变更：与字号同一条链路（作废渲染缓存 + 重渲染当前页）
                onAnime4kModeChanged = { onAnime4kModeChangedFromPanel() }
            )
        )
        sheet.show(supportFragmentManager, ReaderMenuSheet.TAG)
        }
    }

    /**
     * 面板里改了翻译相关参数：若自动/增量开启或前台有在途任务，统一中断并回退手动并提示；
     * 手动空闲时静默生效。随后同步宿主状态到面板（单源回读）。
     */
    private fun onTranslationParamChangedFromPanel() {
        val controller = translationController ?: return
        val wasAuto = controller.translateMode.value != ReaderTranslationController.MODE_MANUAL
        val interrupted = controller.pauseForTranslationParamChange()
        if (interrupted) {
            TranslationStatusOverlay.getInstance(this).dismiss()
            showForceStoppedNotice(toManual = wasAuto)
        }
        refreshTranslationChrome()
        pushPanelNow()
    }

    // ===== 背景（含面板配色来源判断） =====

    private fun applyBackground() {
        val bg = resolveBgColor()
        binding.root.setBackgroundColor(bg)
        binding.viewPager.setBackgroundColor(bg)
        // 整列缩放时列表比视口宽，容器露出的部分也要是阅读背景色（不能是黑底）
        binding.webtoonZoom.setBackgroundColor(bg)
        binding.webtoonList.setBackgroundColor(bg)
        // 进度条配色固定（压在半透明深色胶囊上），不随页面背景深浅变化
        binding.tvPageIndicator.setTextColor(if (isDarkBackground()) Color.WHITE else Color.BLACK)
    }

    private fun resolveBgColor(): Int = when (bgMode) {
        1 -> Color.rgb(0xF0, 0xF0, 0xEE)          // Light
        2 -> Color.rgb(0x18, 0x18, 0x1C)          // Dark
        3 -> Color.WHITE
        4 -> Color.BLACK
        5 -> {
            // 自动：跟系统夜间（与 isDarkBackground() 同一判断源，避免 app 强制主题把两者拆散）
            if (isSystemDark()) Color.BLACK else Color.WHITE
        }
        else -> if (isSystemDark()) Color.BLACK else Color.WHITE
    }

    /**
     * 系统是否深色（独立于 app 强制主题）。⚠️ 全局主题切换不得影响阅读器「默认/自动」背景——
     * 读 Resources.getSystem()（框架系统资源），不受 AppCompat 强制日夜影响。
     */
    private fun isSystemDark(): Boolean =
        (android.content.res.Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun isDarkBackground(): Boolean = when (bgMode) {
        2, 4 -> true
        3 -> false
        5 -> isSystemDark()
        1 -> false
        else -> isSystemDark()
    }

    // ===== 自动翻页 =====

    private fun updateAutoTurn() {
        autoTurnJob?.cancel()
        autoTurnJob = null
        if (!autoTurnEnabled || mode == 3 || source.size < 2) return
        autoTurnJob = lifecycleScope.launch {
            val intervalMs = autoTurnIntervalSec.toLong() * 1000
            while (isActive) {
                delay(intervalMs)
                if (SystemClock.elapsedRealtime() - lastInteractionMs < 2000L) continue
                turnPage(1)
            }
        }
    }

    // ===== 颜色矫正 =====

    private fun loadColor(): ReaderColorFilter = ReaderColorFilter(
        brightness = prefs.getFloat(KEY_BRIGHTNESS, 0f),
        contrast = prefs.getFloat(KEY_CONTRAST, 0f),
        isInverted = prefs.getBoolean(KEY_INVERT, false),
        isGrayscale = prefs.getBoolean(KEY_GRAY, false),
        isBookBackground = prefs.getBoolean(KEY_BOOK, false)
    )

    private fun applyColorFilter(f: ReaderColorFilter) {
        prefs.edit()
            .putFloat(KEY_BRIGHTNESS, f.brightness)
            .putFloat(KEY_CONTRAST, f.contrast)
            .putBoolean(KEY_INVERT, f.isInverted)
            .putBoolean(KEY_GRAY, f.isGrayscale)
            .putBoolean(KEY_BOOK, f.isBookBackground)
            .apply()
        colorFilter = f
        // 实时预览当前可见页。⚠️ **两条适配器都要刷**：分页只有一页（visibleImage 单槽），
        // Webtoon 同屏多页（按 attached child 逐页上滤镜）。只刷分页那条的话，
        // 「连续滑动」模式下拖滑块/点重置完全没反应，要滚动一下才生效。
        pageAdapter?.applyLiveColor(f)
        (binding.webtoonList.adapter as? WebtoonAdapter)?.applyLiveColor(f)
    }

    // ===== 旋转（configChanges 声明，不重建 Activity） =====

    private fun updateRotateMode(mode: Int, persist: Boolean) {
        rotateMode = mode
        if (persist) prefs.edit().putInt(KEY_ROTATE, mode).apply()
        requestedOrientation = when (mode) {
            1 -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            2 -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun rotateLabel(): String = when (rotateMode) {
        1 -> getString(R.string.reader_rotate_landscape)
        2 -> getString(R.string.reader_rotate_follow)
        else -> getString(R.string.reader_rotate_portrait)
    }

    // ===== 原文下载 =====

    private fun showDownloadDialog() {
        val dark = isDarkBackground()
        // ⚠️ 用**对应 night 模式的上下文**建弹窗（面板/按钮色由主题给），
        // 自定义内容视图再过 tintCustomView 按亮度翻转 —— 不再"换底 + 一律刷浅色"
        // （那正是"白底白字"的来源：面板底是主题给的白色，文字却被刷成了浅色）
        val themed = ReaderDialogs.context(this, dark)
        val view = LayoutInflater.from(themed).inflate(R.layout.dialog_reader_download, null, false)
        if (manga.isPdf) {
            view.findViewById<android.widget.TextView>(R.id.text_download_sr_hint)
                .setText(R.string.reader_download_prefer_sr_pdf_hint)
        }
        val dialog = AlertDialog.Builder(themed).setView(view).setNegativeButton(R.string.cancel, null).create()
        dialog.show()
        ReaderDialogs.style(dialog, dark)
        ReaderDialogs.tintCustomView(view, dark)

        val preferSr = view.findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.switch_download_sr)
        preferSr.isChecked = prefs.getBoolean("reader_export_prefer_sr", false)
        preferSr.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("reader_export_prefer_sr", checked).apply()
        }
        view.findViewById<View>(R.id.row_download_original).setOnClickListener {
            dialog.dismiss(); exportOriginal(preferSr.isChecked)
        }
        view.findViewById<View>(R.id.row_download_translated).setOnClickListener {
            dialog.dismiss(); exportTranslated(both = false, preferSr = preferSr.isChecked)
        }
        view.findViewById<View>(R.id.row_download_both).setOnClickListener {
            dialog.dismiss(); exportTranslated(both = true, preferSr = preferSr.isChecked)
        }
    }

    private data class OriginalExport(val name: String, val skipped: Int = 0)

    private fun exportOriginal(preferSr: Boolean) {
        if (exportJob?.isActive == true) {
            notifyUser(getString(R.string.reader_download_busy))
            return
        }
        notifyUser(getString(R.string.reader_download_started))
        exportJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                // 超分选项决定是否逐页重建；关闭时保留原有直接复制路径。
                if (manga.isPdf) exportOriginalPdf(preferSr) else exportOriginalZip(preferSr)
            }
            if (result != null) {
                notifyUser(if (result.skipped > 0) {
                    getString(R.string.reader_download_done_skipped, result.name, result.skipped)
                } else getString(R.string.reader_download_done, result.name))
            } else {
                notifyUser(getString(R.string.reader_download_failed), AppNotice.Style.ERROR)
            }
        }
    }

    /**
     * 打包导出（译文 / 双语）。
     *
     * 口径（用户口径 2026-10）：
     * - **译文包**：**全书页** —— 没有译文的页（纯图片页 OCR 空、翻译失败、还没翻）用**原图回填**，
     *   包内页数 = 原书页数，文件名仍沿用原序号（见 [ExportNaming]）。**zip 书**确实存在未译页时，
     *   导出前先问一句「是否一并导出」；选否就退回旧口径（只出已译页），收尾提示也会如实说「只导出已翻译页」。
     *   ⚠️ **PDF 书不问**：它本来就全页回填（见 [ReaderPdfExport]），页码不能缺。
     * - **双语包**：已译页「原文原名 + `_译文.jpg`」两个条目，未译页**只出原文那一半** ——
     *   同一张图不重复放两次，包同样是全书页。
     *
     * 渲染在 IO 逐页进行，进度走状态浮层。
     */
    private fun exportTranslated(both: Boolean, preferSr: Boolean) {
        val controller = translationController ?: return
        if (exportJob?.isActive == true) {
            notifyUser(getString(R.string.reader_download_busy))
            return
        }
        val translatedCount = controller.exportableTranslatedPages().size
        // 一页都没译过：全书原图等于「原文下载」，别给用户一个名不副实的译文包
        if (translatedCount == 0) {
            notifyUser(getString(R.string.reader_download_nothing))
            return
        }
        // 双语恒全书页（未译页只出原文那一半）；译文模式只在**确实有未译页且是 zip 书**时问一句 ——
        // ⚠️ PDF 书不问：它本来就「全页回填、页码不能缺」（见 ReaderPdfExport），问也只会给出无效选项
        val missing = (source.size - translatedCount).coerceAtLeast(0)
        if (both || missing == 0 || manga.isPdf) {
            startTranslatedExport(both, includeUntranslated = true, translatedCount = translatedCount, preferSr = preferSr)
            return
        }
        ReaderDialogs.show(this, isDarkBackground()) {
            setTitle(R.string.reader_download_untranslated_title)
            setMessage(getString(R.string.reader_download_untranslated_message, missing))
            setPositiveButton(R.string.reader_download_untranslated_yes) { _, _ ->
                startTranslatedExport(both = false, includeUntranslated = true, translatedCount = translatedCount, preferSr = preferSr)
            }
            setNegativeButton(R.string.reader_download_untranslated_no) { _, _ ->
                startTranslatedExport(both = false, includeUntranslated = false, translatedCount = translatedCount, preferSr = preferSr)
            }
        }
    }

    /**
     * 导出执行体（弹窗选择已经定下来）。
     *
     * [includeUntranslated] 只对译文包有意义：双语包恒全书页（见 [ReaderExport.exportTranslated]）。
     */
    private fun startTranslatedExport(both: Boolean, includeUntranslated: Boolean, translatedCount: Int, preferSr: Boolean) {
        val controller = translationController ?: return
        notifyUser(getString(R.string.reader_download_started))
        val isPdf = manga.isPdf
        // 用户明确选了「只导已翻译页」：收尾提示要如实说，不能再说"全部"
        val translatedOnly = !both && !includeUntranslated
        exportJob = lifecycleScope.launch {
            val overlay = TranslationStatusOverlay.getInstance(this@MangaReaderActivity)
            val showProgress = statusOverlayEnabled()
            // 「我到底显示过没有」：dismiss 只能按这个判据，不能只看开关。
            // 浮层是进程级共享单例，dismiss() 会清掉**全部**堆叠消息 —— 后台导出（跨 onStop 继续跑）
            // 在开关开着但从未显示过的情况下收尾，就会顺手清掉悬浮窗服务正在显示的翻译状态芯片。
            var progressShown = false
            // 进度只在**前台**显示：状态浮层是进程级 TYPE_APPLICATION_OVERLAY 窗口，而导出是
            // lifecycleScope 上**跨 onStop 继续跑**的任务（翻译队列 onStop 会暂停，导出不会）——
            // 不在前台还继续 showImmediate，就会把「正在导出」芯片重新贴到别的应用上挂到导出结束。
            fun progressVisible() = showProgress && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            // 进度分母：PDF 恒全书页（未译页回填原图）；zip 按**本次真正参与导出的页数**
            val denominator = if (isPdf || both || includeUntranslated) source.size else translatedCount
            if (progressVisible()) {
                progressShown = true
                overlay.showImmediate(getString(R.string.reader_download_progress, 0, denominator), autoDismiss = false)
            }
            // zip 需要临时文件；PDF 直写 Downloads（不落第二份，见 streamToDownloads 的说明）
            var tmp: File? = null
            try {
                fun onStep(done: Int, sum: Int) {
                    if (progressVisible()) {
                        progressShown = true
                        overlay.showImmediate(getString(R.string.reader_download_progress, done, sum), autoDismiss = false)
                    }
                }
                // PDF 书出 PDF（`ReaderPdfExport`，全页口径），其余出 zip（`ReaderExport`，全书页口径：
                // 未译页原图回填；用户选了「只导译文」时退回旧口径）
                val outcome = if (isPdf) {
                    exportPdfToDownloads(controller, both, preferSr, ::onStep)
                } else {
                    val zipTmp = File(cacheDir, "manga_export_${System.currentTimeMillis()}.zip")
                    tmp = zipTmp
                    ReaderExport.exportTranslated(
                        source = source,
                        controller = controller,
                        both = both,
                        includeUntranslated = includeUntranslated,
                        // 后缀随界面语言（中文 `_译文` / 英文 `_translated`），不在导出层硬编码
                        translatedSuffix = getString(R.string.reader_export_suffix_translated),
                        tempFile = zipTmp,
                        preferSr = preferSr,
                        onProgress = ::onStep,
                    )
                }
                // ⚠️ 只在自己显示过时才 dismiss（progressShown，不是开关）：浮层是共享单例且
                // dismiss() 清空**全部**堆叠消息，开关开着但没显示过时静默收尾会误伤别的芯片
                if (progressShown) overlay.dismiss()
                // 结果同样走 app 顶部浮层（用户口径：阅读器的提示全部用它），失败 = 红底芯片
                val notice = exportMessage(outcome, both, translatedOnly, tmp)
                notifyUser(notice.text, if (notice.isError) AppNotice.Style.ERROR else AppNotice.Style.INFO)
            } finally {
                // ⚠️ 清理必须在 finally：导出中途退出阅读器会取消 lifecycleScope，上面所有
                // delete 都跑不到 —— 几百 MB 的临时包会一直躺在 cacheDir 里没人清
                tmp?.delete()
            }
        }
    }

    /**
     * PDF 书的译文/双语导出：**边生成边写进下载目录**（不落临时文件 —— PDF 动辄几百 MB~1GB，
     * 在 `cacheDir` 再存一份等于同一份数据占两次空间，还可能是 2~3 倍瞬时占用）。
     *
     * ⚠️ 失败（insert 失败 / 写一半抛异常 / **没写完 trailer**）→ 由 [streamToDownloads] 删掉那条
     * MediaStore 记录并返回 false：截断的 PDF 没有 xref，阅读器根本打不开，绝不能当成功交付
     * （zip 截断至少还能解开一部分，PDF 不能）。
     */
    private suspend fun exportPdfToDownloads(
        controller: ReaderTranslationController,
        both: Boolean,
        preferSr: Boolean,
        onProgress: (done: Int, total: Int) -> Unit,
    ): ExportOutcome {
        val display = displayNameFor(both)
        var outcome: ExportOutcome = ExportOutcome.Failed
        val exportContext=kotlinx.coroutines.currentCoroutineContext()
        val ok = streamToDownloads(display, PDF_MIME) { out ->
            outcome = ReaderPdfExport.export(
                pageCount = source.size,
                // ⚠️ 快照在这一刻取：导出是长任务，中途用户可能删译文（这时 renderTranslated 会给 null，
                //    由导出侧如实计入 untranslated，见 ReaderPdfExport 的说明）
                translatedPages = controller.exportableTranslatedPages(),
                readOriginal = { page ->
                    (if (preferSr) controller.loadSrForExport(page) else null) ?: source.loadFull(page)
                },
                renderTranslated = { page ->
                    val sr = if (preferSr) controller.loadSrForExport(page) else null
                    try { controller.renderForExport(page, sr) { exportContext.ensureActive() } } finally { sr?.recycle() }
                },
                both = both,
                out = out,
                onProgress = onProgress,
                pageDimensions = { page -> source.originalWidth(page) to source.originalHeight(page) },
            )
            // 只有真的写完 trailer（Done）才算成功：Failed/Empty 都要让 streamToDownloads 删行
            outcome is ExportOutcome.Done
        }
        return if (ok) outcome else ExportOutcome.Failed
    }

    /**
     * 导出结束后的用户可见结果：区分「没得导」「失败」「成功但跳过了页」。
     *
     * [tmp] = null 表示**内容已经写进下载目录了**（PDF 直写路径），这里只剩措辞；
     * 非 null 表示还要把临时 zip 搬进下载目录（zip 路径）。
     *
     * 文案带上「是不是报错」：调用方要据此选红底芯片还是普通芯片（阅读器的提示全部走
     * [notifyUser]）。别在调用方拿文案去和 `reader_download_failed` 比字符串 ——
     * 那样一改文案就静默退化成普通提示。
     */
    private data class ExportNotice(val text: String, val isError: Boolean)

    private suspend fun exportMessage(
        outcome: ExportOutcome,
        both: Boolean,
        translatedOnly: Boolean,
        tmp: File?,
    ): ExportNotice = when (outcome) {
        ExportOutcome.Empty -> ExportNotice(getString(R.string.reader_download_nothing), false)
        ExportOutcome.Failed -> ExportNotice(getString(R.string.reader_download_failed), true)
        is ExportOutcome.Done -> {
            if (outcome.written == 0) {
                // 一页都没成功 → 不能把空包当成功交付（跳过的页已在日志里）
                ExportNotice(getString(R.string.reader_download_failed), true)
            } else {
                val display = displayNameFor(both)
                // tmp == null → PDF 内容已在流里落盘，不需要再搬一次（zip 才走 writeToDownloads）
                val saved = tmp == null || withContext(Dispatchers.IO) {
                    writeToDownloads(display, tmp, ZIP_MIME)
                }
                when {
                    !saved -> ExportNotice(getString(R.string.reader_download_failed), true)
                    // 真·少页：包不完整时用户必须知道
                    outcome.skipped > 0 -> ExportNotice(
                        getString(R.string.reader_download_done_skipped, display, outcome.skipped), false
                    )
                    // ⚠️ **页在、只是没译文**（未译页回填原图 / 双语只出了原图页）：
                    //    这**不是**"跳过"，说成跳过会让用户以为下载的包缺页。
                    outcome.untranslated > 0 -> ExportNotice(
                        getString(R.string.reader_download_done_untranslated, display, outcome.untranslated), false
                    )
                    // 用户在弹窗里明确选了「只导译文」：包就是旧口径，如实说明（别再说"全部"）
                    translatedOnly -> ExportNotice(
                        getString(R.string.reader_download_done_translated_only, display), false
                    )
                    else -> ExportNotice(getString(R.string.reader_download_done, display), false)
                }
            }
        }
    }

    /** 下载文件名：书名（已过滤非法字符）+ 后缀（后缀随界面语言与**导出格式**，见 strings）。 */
    private fun displayNameFor(both: Boolean): String = safeTitle() + getString(
        when {
            manga.isPdf && both -> R.string.reader_export_pdf_suffix_both
            manga.isPdf -> R.string.reader_export_pdf_suffix_translated
            both -> R.string.reader_export_zip_suffix_both
            else -> R.string.reader_export_zip_suffix_translated
        }
    )

    /**
     * 书名取出用于文件名：过滤 `\ / : * ? " < > |` 与**控制字符**（换行/制表符同样非法），
     * 结果为空时给个兜底名 —— MediaStore 对非法 DISPLAY_NAME 会直接抛异常，表现为「导出失败」。
     */
    private fun safeTitle(): String =
        manga.title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").ifBlank { "manga" }

    /**
     * 原文导出（**PDF 书**）：原样复制那个 PDF。
     *
     * 关闭超分选项时原样复制，保留矢量与文本层；开启时按页生成，优先使用超分图。
     *
     * ⚠️ **也不经过 `cacheDir`**：先用临时文件再复制 = 同一份数据在磁盘上出现两次，
     * 几百 MB~1GB 的书很容易在"空间不足"上翻车，而且失败时只报一句「导出失败」。
     */
    private suspend fun exportOriginalPdf(preferSr: Boolean): OriginalExport? {
        val display = safeTitle() + getString(R.string.reader_export_pdf_suffix_original)
        var skipped = 0
        // 流式直写（见 streamToDownloads）——调用方在 IO 协程里，所以直接调 suspend 版本
        val ok = streamToDownloads(display, PDF_MIME) { out ->
            if (preferSr) {
                ReaderPdfExport.export(
                    pageCount = source.size,
                    translatedPages = emptySet(),
                    readOriginal = { page -> translationController?.loadSrForExport(page) ?: source.loadFull(page) },
                    renderTranslated = { null },
                    both = false,
                    out = out,
                    onProgress = { _, _ -> },
                    originalOnly = true,
                    pageDimensions = { page -> source.originalWidth(page) to source.originalHeight(page) },
                ).let {
                    if (it is ExportOutcome.Done) skipped = it.skipped
                    it is ExportOutcome.Done && it.written > 0
                }
            } else {
                File(manga.localRoot).inputStream().use { it.copyTo(out) }
                true
            }
        }
        return if (ok) OriginalExport(display, skipped) else null
    }

    private suspend fun exportOriginalZip(preferSr: Boolean): OriginalExport? {
        val display = safeTitle() + getString(R.string.reader_export_zip_suffix_original)
        val tmp = File(cacheDir, "manga_export_${System.currentTimeMillis()}.zip")
        return try {
            if (preferSr) {
                val outcome = ReaderExport.exportOriginal(source, tmp) { page -> translationController?.loadSrForExport(page) }
                if (outcome !is ExportOutcome.Done || outcome.written == 0) return null
                if (!writeToDownloads(display, tmp)) return null
                return OriginalExport(display, outcome.skipped)
            } else if (manga.isArchive) {
                File(manga.localRoot).inputStream().use { i -> FileOutputStream(tmp).use { o -> i.copyTo(o) } }
            } else {
                ZipOutputStream(FileOutputStream(tmp)).use { zip ->
                    val root = File(manga.localRoot)
                    val nodes = com.moe.starflow.library.LibrarySources.listFiles(root)?.filter { !it.directory }?.map {
                        val session = com.moe.starflow.library.LibrarySessions.current(this)
                        it.path.removePrefix(session.relative(root) + "/")
                    } ?: root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
                    for (key in nodes.filter { path -> path.split('/').none { it.startsWith('.') } }) {
                        require(File(root, key).canonicalPath.startsWith(root.canonicalPath + File.separator))
                        zip.putNextEntry(java.util.zip.ZipEntry(key))
                        com.moe.starflow.library.LibrarySources.open(File(root, key)).use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
            val ok = writeToDownloads(display, tmp)
            if (ok) OriginalExport(display) else null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            LogCollector.e("MangaReader", "exportOriginalZip failed tmp=$tmp", e)
            null
        } finally {
            tmp.delete()
        }
    }

    /**
     * 建 MediaStore 记录 → 打开输出流 → 交给 [write] 边写边落盘 → 失败就删掉那条记录。
     *
     * ⚠️ **大文件（PDF）不落临时副本**：先在 `cacheDir` 写一份再复制到 Downloads 等于同一份数据
     * 占两次空间（大书还要 2~3 倍瞬时空间），而失败只能用「导出失败」一句话搪塞用户。
     * 直写之后，"写坏了"与"没写"是同一件事 —— 删行即可，绝不会在下载目录留一个打不开的文件。
     *
     * ⚠️ `insert` 与 `openOutputStream` **都必须在 try 内**：MediaProvider 不可用（存储未挂载/受限）
     * 会抛 SecurityException / IllegalArgumentException，而调用方多是协程 —— 抛出去就是进程崩溃。
     *
     * ⚠️ **`CancellationException` 必须重抛**（catch 的具体类型写在前面）：取消不是"导出失败"。
     *    被这里吞掉的话，用户退出阅读器取消导出后还会弹一句「导出失败」；
     *    重抛前已经把那条 MediaStore 记录删掉了，所以取消同样不会留下半截文件。
     *
     * @return 是否成功落盘（失败时已尽力回滚，返回值不会说谎）
     */
    private suspend fun streamToDownloads(
        displayName: String,
        mime: String,
        write: suspend (java.io.OutputStream) -> Boolean,
    ): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        var uri: Uri? = null
        return try {
            uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            val ok = uri?.let { target ->
                contentResolver.openOutputStream(target)?.use { out ->
                    // 写完才 flush：flush 抛异常也算失败（下面统一删行）
                    write(out).also { success -> if (success) out.flush() }
                } ?: false
            } ?: false
            if (!ok) uri?.let { runCatching { contentResolver.delete(it, null, null) } }
            ok
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 退出阅读器 / 被取消：先删掉半截文件（否则下载目录留一个打不开的 PDF），再把取消往上抛
            // —— 取消不是"导出失败"，吞掉它会让用户走后还看到一句「导出失败」。
            uri?.let { runCatching { contentResolver.delete(it, null, null) } }
            throw e
        } catch (e: Exception) {
            // 半截文件必须删：截断的 PDF 没有 xref，阅读器打不开，留着就是"看得见用不了"
            LogCollector.e("MangaReader", "streamToDownloads failed name=$displayName", e)
            uri?.let { runCatching { contentResolver.delete(it, null, null) } }
            false
        }
    }

    private fun writeToDownloads(displayName: String, file: File, mime: String = ZIP_MIME): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        var uri: Uri? = null
        return try {
            // ⚠️ insert 也必须在 try 里：MediaProvider 不可用（存储未挂载/受限）会抛
            // SecurityException / IllegalArgumentException，而本方法由协程直接调用 ——
            // 抛出去就是未捕获异常 → 进程崩溃
            uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            val ok = uri?.let {
                contentResolver.openOutputStream(it)?.use { o -> file.inputStream().use { s -> s.copyTo(o) } } != null
            } ?: false
            // 写失败要把 MediaStore 里的空行删掉，否则下载目录留一个 0 字节的「已导出」幽灵文件
            if (!ok) uri?.let { runCatching { contentResolver.delete(it, null, null) } }
            ok
        } catch (e: Exception) {
            LogCollector.e("MangaReader", "writeToDownloads failed name=$displayName", e)
            uri?.let { runCatching { contentResolver.delete(it, null, null) } }
            false
        }
    }

    // ===== 沉浸 =====

    private fun enterImmersive() {
        @Suppress("DEPRECATION")
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
