package com.moe.starflow.novel.reader

import android.content.SharedPreferences
import com.moe.starflow.R
import com.moe.starflow.novel.data.ImportedNovel
import com.moe.starflow.novel.translate.NovelBatchTranslator
import com.moe.starflow.novel.translate.NovelCachedTranslator
import com.moe.starflow.novel.translate.NovelEngineConfig
import com.moe.starflow.novel.translate.NovelImageHost
import com.moe.starflow.novel.translate.NovelImagePipelineHandle
import com.moe.starflow.novel.translate.NovelImageTranslation
import com.moe.starflow.novel.translate.NovelOversizeConfirmer
import com.moe.starflow.novel.translate.NovelQuota
import com.moe.starflow.novel.translate.NovelQueuePhase
import com.moe.starflow.novel.translate.NovelQueueState
import com.moe.starflow.novel.translate.NovelTranslateMode
import com.moe.starflow.novel.translate.NovelTranslationQueue
import com.moe.starflow.novel.translate.NovelWaitingBatch
import com.moe.starflow.translate.batch.ChapterJob
import com.moe.starflow.translate.batch.ChapterJobState
import com.moe.starflow.utils.LogCollector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * 应用级章任务宿主（`NovelChapterJobHost`）的窄句柄。
 *
 * 任务本体与状态流仍归 `NovelTranslationHub` / `NovelChapterJobHost` 所有；controller
 * 只通过它绑定/解绑 UI 回调、撤监听、失效缓存，绝不取消后台整章任务，也不复制任务状态。
 */
interface NovelChapterHostHandle {
    val chapterJobs: StateFlow<List<ChapterJob>>
    var onImageStage: ((chapter: Int, index: Int, total: Int) -> Unit)?
    var onUnitSettled: ((chapter: Int, paraIndexes: List<Int>) -> Unit)?
    var queueInFlightParas: (chapterIndex: Int) -> Set<Int>

    fun bindUi(confirmOversize: suspend (Int, Int) -> Boolean, onChanged: () -> Unit)
    fun unbindUi()
    fun addJobFinishedListener(listener: (Int, Int, Int, Boolean) -> Unit)
    fun removeJobFinishedListener(listener: (Int, Int, Int, Boolean) -> Unit)
    fun invalidateTranslator()
    fun forgetChapterCache(book: ImportedNovel, chapterIndex: Int)
    fun imageStageTextOf(chapterIndex: Int): String?
    fun inFlightAndWaitingParas(chapterIndex: Int): Set<Int>
    fun waitingByChapter(): Map<Int, List<NovelWaitingBatch>>
    fun activeByChapter(): Map<Int, List<NovelWaitingBatch>>
    fun jobOf(chapterIndex: Int): ChapterJob?
    fun cancel(chapterIndex: Int)
    fun pause(chapterIndex: Int)
    fun resume(chapterIndex: Int)
    fun startChapterJob(
        chapterIndex: Int,
        label: String,
        retranslateAll: Boolean,
        onEmpty: (() -> Unit)?,
    )
}

/**
 * E 组：翻译编排状态、缓存资源与前台生命周期的唯一所有者。
 *
 * 以前散落在 `NovelReaderActivity` 的队列/任务/缓存/监听字段全部收口到这里：
 * - 唯一持有队列、前台手动/选段/插图任务、缓存翻译器与图片管线、整章宿主引用与提示状态；
 * - Activity 不再保留第二份副本，只能经只读属性或意图方法访问；
 * - 真正读写库、偏好、UI 与通知的细节都经窄回调 [Host] 注入，保持纯 JVM 可行为单测；
 * - 保留既有不变量：`onStop` 停前台队列/取消页面任务并回退手动、`onDestroy` 不取消应用级
 *   整章任务只解绑 UI 与监听、`onEngineConfigChanged` 显式释放缓存且仅 STARTED 时重启队列、
 *   同一轮只提示一次（`pausedToManualNotified`）、整章任务状态不复制。
 */
class NovelTranslationController(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    companion object {
        private const val TAG = "NovelReader"
    }

    /** 宿主窄回调：提供当前书/章/内容、偏好与 UI/通知动作，不暴露 Activity 或 View。 */
    interface Host {
        fun book(): ImportedNovel?
        fun chapterIndex(): Int
        fun content(): ChapterContent?
        fun selectedParas(): Set<Int>

        fun isStarted(): Boolean
        fun isFinishing(): Boolean
        fun translateMode(): NovelTranslateMode
        fun setTranslateMode(mode: NovelTranslateMode)
        fun translateImagesEnabled(): Boolean
        fun batchSize(): Int
        fun aheadBatches(): Int
        fun textConfigFingerprint(): String
        fun sourceLang(): String
        fun targetLang(): String
        fun isImageExecutionMode(): Boolean
        fun isImageTranslatorConfigured(): Boolean
        suspend fun confirmOversize(estimate: Int, threshold: Int): Boolean

        fun createTranslator(): NovelCachedTranslator?
        fun createQueue(translator: NovelBatchTranslator): NovelTranslationQueue
        fun createImagePipeline(): NovelImagePipelineHandle
        suspend fun imageFileOf(book: ImportedNovel, chapterIndex: Int, paraIndex: Int): File?
        suspend fun saveImageTranslation(
            book: ImportedNovel,
            chapterIndex: Int,
            paraIndex: Int,
            payload: NovelImageTranslation,
            sourceLang: String,
            targetLang: String,
        )
        suspend fun clearParagraphs(book: ImportedNovel, chapterIndex: Int, paraIndexes: List<Int>)
        suspend fun resetTranslating(
            book: ImportedNovel,
            excludedByChapter: Map<Int, Set<Int>> = emptyMap(),
        )
        fun hasImageTranslation(paraIndex: Int): Boolean

        fun registerEnginePrefsListener(listener: SharedPreferences.OnSharedPreferenceChangeListener)
        fun unregisterEnginePrefsListener(listener: SharedPreferences.OnSharedPreferenceChangeListener)

        fun string(resId: Int, vararg args: Any): String
        fun showToast(resId: Int)
        fun showOverlay(text: String?, autoDismiss: Boolean)
        fun showOverlayToast(text: String, error: Boolean)
        fun showPausedNotice()
        fun showForceStoppedToast()
        fun dismissStatusOverlay()
        fun clearTranslationNotify()
        fun bumpTranslateModeChangeId()
        fun runOnUiThread(block: () -> Unit)
        fun onQueueStateChanged(state: NovelQueueState)
        fun onImageStageUi(state: NovelQueueState, stageText: String?)
        fun pushPanelState()
        fun refreshTranslationChrome()
        fun refreshChapterStats()
        fun refreshTranslations()
        fun showRunningChip(text: String): Long
        fun removeRunningChip(id: Long)
        fun onChapterJobProgress()
        fun onUnitSettled(chapter: Int, paras: List<Int>)
        fun onImageTranslationSaved(paraIndex: Int, payload: NovelImageTranslation)
        fun onImageTranslationDeleted(paraIndex: Int)
        fun showImageTextDialog(text: String)
    }

    private var queue: NovelTranslationQueue? = null
    private var queueObserverJob: Job? = null

    var queueRunning: Boolean = false
        private set

    /** 模式切换代次：旧模式切换的异步收尾不得覆盖用户刚选的新模式。 */
    private var modeSwitchGeneration = 0L
    private var pendingSwitchJob: Job? = null

    /** 上一轮前台清理（复位 TRANSLATING）的 Job；连续切模式时新清理要串联等待它。 */
    private var activeCleanupJob: Job? = null

    /** 队列最近一次的模式（与 [queueChapter] 一起做「重复调用短路」）。 */
    private var queueMode: NovelTranslateMode? = null
    private var queueChapter: Int = -1

    /** 队列最近一次状态（插图进度上报时要据此判断"现在确实在翻"，用默认文案兜底）。 */
    @Volatile
    var queueState: NovelQueueState = NovelQueueState()
        private set

    private var translationJob: Job? = null
    @Volatile
    private var imageJob: Job? = null

    /** 前台手动批/选段批/单图任务在飞段（按章隔离，供章任务反向去重）。 */
    private val foregroundInFlightLock = Any()
    private val foregroundInFlight = mutableMapOf<Long, Pair<Int, Set<Int>>>()
    private val foregroundInFlightToken = java.util.concurrent.atomic.AtomicLong(0)

    /** 章批量翻译的应用级宿主；只持有引用与 UI 绑定，任务状态不复制。 */
    var chapterHost: NovelChapterHostHandle? = null
        private set

    private var jobFinishedListener: ((Int, Int, Int, Boolean) -> Unit)? = null
    private var chapterJobsObserverJob: Job? = null

    private var cachedTranslator: NovelCachedTranslator? = null
    private var cachedTranslatorFingerprint: String? = null
    private var imagePipeline: NovelImagePipelineHandle? = null
    private val pipelineLock = Any()

    /** 「正在识别插图 第 i/N 张」的浮层文案；null = 没有插图在跑。 */
    @Volatile
    var imageStageText: String? = null
        private set

    /** [imageStageText] 属于哪一章（`-1` = 没有；用来决定"整章芯片"要不要显示它）。 */
    @Volatile
    private var imageStageChapter: Int = -1

    /** 「已暂停」提示发过没有（`onStop` 与 `onDestroy` 的兜底二选一，别弹两次）。 */
    private var pausedToManualNotified = false

    /** `onDestroy` 兜底用：`onStop` 那一刻队列是否真的在跑。 */
    private var wasQueueRunning = false

    private var enginePrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    /** 整章任务的浮层芯片句柄（章 → 句柄），见 [refreshChapterJobChips]。 */
    private val chapterJobChips = mutableMapOf<Int, Long>()

    /** 正在手动翻的那张图在哪一章哪一段（[manualImageInFlight] 用）。 */
    @Volatile
    private var manualImagePara: Int? = null
    @Volatile
    private var manualImageChapter: Int = -1

    private val oversizeConfirmer = NovelOversizeConfirmer { estimate, threshold ->
        host.confirmOversize(estimate, threshold)
    }

    /** 前台是否有在途的页面级任务（队列 / 手动批次 / 插图）。 */
    val hasActiveJobs: Boolean
        get() = translationJob?.isActive == true || imageJob?.isActive == true

    val isForegroundBusy: Boolean
        get() = queueRunning || hasActiveJobs

    // ===== 资源与配置失效 =====

    /** 注册模型/引擎配置监听；重复调用幂等，退出时由 [onDestroyRelease] 撤销。 */
    fun attachEngineConfigListener() {
        if (enginePrefsListener != null) return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (NovelEngineConfig.affectsEngine(key)) onEngineConfigChanged()
        }
        enginePrefsListener = listener
        host.registerEnginePrefsListener(listener)
    }

    fun releaseCachedTranslator() {
        val old = cachedTranslator
        cachedTranslator = null
        cachedTranslatorFingerprint = null
        old?.release()
    }

    /** 按引擎配置指纹缓存复用翻译器；若共享底层已被回收则重新获取，配置变更或退出阅读器时显式 release()。 */
    fun translatorOrNull(): NovelCachedTranslator? {
        val fp = host.textConfigFingerprint()
        val existing = cachedTranslator
        if (existing != null && cachedTranslatorFingerprint == fp && existing.isEngineAlive()) {
            return existing
        }
        val created = host.createTranslator() ?: return null
        releaseCachedTranslator()
        cachedTranslator = created
        cachedTranslatorFingerprint = fp
        return created
    }

    fun ensureImagePipeline(): NovelImagePipelineHandle = synchronized(pipelineLock) {
        imagePipeline ?: host.createImagePipeline().also { imagePipeline = it }
    }

    /** 原子取出并释放图片管线（并发调用/重复调用只释放一次）。 */
    private fun releaseImagePipeline() {
        val old = synchronized(pipelineLock) {
            val current = imagePipeline
            imagePipeline = null
            current
        }
        old?.release()
    }

    /**
     * 图片翻译宿主（阅读器侧）：把"图在哪"与"怎么 OCR + 翻译"接给 [NovelChapterTranslator]。
     *
     * 返回 null = 面板上的「同时翻译图片」关着 → 图片段一个都不碰（老行为）。
     */
    fun imageHostOrNull(): NovelImageHost? {
        if (!host.translateImagesEnabled()) return null
        val pipeline = ensureImagePipeline()
        return NovelImageHost(
            fileOf = { b, ch, para -> host.imageFileOf(b, ch, para) },
            translate = { file, src, tgt -> pipeline.translate(file, src, tgt) { false } },
        )
    }

    /**
     * 模型 / 引擎配置变了 → 丢掉缓存的队列（连同它捕获的那份引擎），下次用到时按新配置重建。
     *
     * ⚠️ 只在阅读器 STARTED 时才重启队列：回调多半发生在用户已进入设置页（Activity 已 onStop）时，
     * 就地重启会让翻译在后台跑起来；回到前台由 `onStartBind → restartQueueIfNeeded()` 接上。
     */
    fun onEngineConfigChanged() {
        pendingSwitchJob?.cancel()
        pendingSwitchJob = null
        queue?.stop()
        queue = null
        // 先取消在飞的手动/选段/单图任务，再释放它们持有的引擎与图片管线。
        translationJob?.cancel()
        translationJob = null
        imageJob?.cancel()
        imageJob = null
        manualImagePara = null
        manualImageChapter = -1
        releaseCachedTranslator()
        releaseImagePipeline()
        queueRunning = false
        queueChapter = -1
        queueMode = null
        // 章任务的翻译器也按值缓存了，同样要丢（下次用到时按新配置重建）
        chapterHost?.invalidateTranslator()
        if (host.isStarted()) restartQueueIfNeeded()
    }

    // ===== 前台生命周期 =====

    /** 创建/绑定应用级章任务宿主：只挂 UI 回调与收尾监听，任务状态留在宿主。 */
    fun bindChapterHost(host: NovelChapterHostHandle?) {
        attachEngineConfigListener()
        val previous = chapterHost
        if (previous !== host) {
            previous?.onImageStage = null
            previous?.onUnitSettled = null
            previous?.queueInFlightParas = { emptySet() }
            jobFinishedListener?.let { previous?.removeJobFinishedListener(it) }
            jobFinishedListener = null
            // 旧宿主必须完整解绑 UI（含在飞去重回调），否则切换/置空后仍会反向查询已失效的前台状态。
            previous?.unbindUi()
        }
        chapterHost = host
        chapterJobsObserverJob?.cancel()
        chapterJobsObserverJob = null
        if (host == null) return
        host.bindUi(
            confirmOversize = { estimate, threshold -> this.host.confirmOversize(estimate, threshold) },
            onChanged = { this.host.onChapterJobProgress() },
        )
        if (jobFinishedListener == null) {
            val finished: (Int, Int, Int, Boolean) -> Unit = { ch, ok, total, cancelled ->
                this.host.runOnUiThread {
                    if (!cancelled && ch == this.host.chapterIndex() && this.host.isStarted()) {
                        this.host.showOverlayToast(
                            this.host.string(R.string.reader_translate_chapter_finished, ok, total),
                            error = false,
                        )
                    }
                }
            }
            jobFinishedListener = finished
            host.addJobFinishedListener(finished)
        }
        chapterJobsObserverJob = scope.launch {
            host.chapterJobs.collect {
                this@NovelTranslationController.host.pushPanelState()
                refreshChapterJobChips()
            }
        }
    }

    /** 回到前台：接回整章任务 UI 回调、补齐芯片并按当前模式重启/续上队列。 */
    fun onStartBind() {
        pausedToManualNotified = false
        attachEngineConfigListener()
        chapterHost?.let { chHost ->
            chHost.onImageStage = { ch, i, n -> onImageStage(ch, i, n) }
            chHost.onUnitSettled = { ch, paras -> this.host.onUnitSettled(ch, paras) }
        }
        restartQueueIfNeeded()
        refreshChapterJobChips()
    }

    /**
     * 离开前台：停前台队列、取消页面级任务、回退手动并提示一次。
     * ⚠️ 绝不取消应用级的整章后台任务，也不 unbindUi（停止态仍挂 UI 回调是既有行为）。
     */
    fun onStopPause() {
        chapterHost?.onImageStage = null
        chapterHost?.onUnitSettled = null
        imageStageText = null
        imageStageChapter = -1
        wasQueueRunning = queueRunning
        val wasTranslating = host.translateMode() != NovelTranslateMode.MANUAL ||
            queueRunning || translationJob?.isActive == true || imageJob?.isActive == true
        val notifyPause = wasTranslating
        if (notifyPause) pausedToManualNotified = true
        modeSwitchGeneration += 1
        pendingSwitchJob?.cancel()
        pendingSwitchJob = null
        val stop = cancelForeground()
        host.clearTranslationNotify()
        if (wasTranslating) {
            host.setTranslateMode(NovelTranslateMode.MANUAL)
        }
        // 同时收掉整章任务芯片（dismiss 已清掉全部浮层消息）与「已暂停」提示顺序不变
        host.dismissStatusOverlay()
        chapterJobChips.clear()
        scheduleCleanup(stop)
        if (notifyPause) host.showPausedNotice()
    }

    /**
     * 离开前台（`onStop`）：配置变更重建时保留模式与状态；其余任何离开一律中断前台自动翻译并回退手动。
     */
    fun onReaderStopped(changingConfigurations: Boolean) {
        if (changingConfigurations) return
        onStopPause()
    }

    /** 退出：释放所有前台资源；章任务宿主只解绑 UI/监听，不取消应用级任务。 */
    fun onDestroyRelease(recreating: Boolean = false) {
        val hadActiveForeground = host.translateMode() != NovelTranslateMode.MANUAL ||
            queueRunning || translationJob?.isActive == true || imageJob?.isActive == true
        pendingSwitchJob?.cancel()
        pendingSwitchJob = null
        queue?.stop()
        queue = null
        queueObserverJob?.cancel()
        queueObserverJob = null
        enginePrefsListener?.let { host.unregisterEnginePrefsListener(it) }
        enginePrefsListener = null
        translationJob?.cancel()
        translationJob = null
        imageJob?.cancel()
        imageJob = null
        manualImagePara = null
        manualImageChapter = -1
        releaseCachedTranslator()
        releaseImagePipeline()
        chapterJobsObserverJob?.cancel()
        chapterJobsObserverJob = null
        chapterHost?.onImageStage = null
        chapterHost?.onUnitSettled = null
        jobFinishedListener?.let { chapterHost?.removeJobFinishedListener(it) }
        jobFinishedListener = null
        chapterHost?.queueInFlightParas = { emptySet() }
        chapterHost?.unbindUi()
        chapterHost = null
        chapterJobChips.clear()
        if (!recreating &&
            !pausedToManualNotified &&
            (hadActiveForeground ||
                (host.translateMode() != NovelTranslateMode.MANUAL && wasQueueRunning))
        ) {
            host.setTranslateMode(NovelTranslateMode.MANUAL)
            host.showForceStoppedToast()
        }
    }

    // ===== 队列 =====

    /**
     * 按当前模式启动（或重启）自动翻译队列。
     *
     * ⚠️ 每次**换章**都调：模式可能刚从手动切成自动，窗口也随当前章变化。
     * 队列内部会先 cancel 旧 job，重复调用是安全的。
     */
    fun restartQueueIfNeeded(force: Boolean = false) {
        val b = host.book() ?: return
        val mode = host.translateMode()
        if (mode == NovelTranslateMode.MANUAL) {
            queue?.stop()
            queueRunning = false
            queueMode = NovelTranslateMode.MANUAL
            return
        }
        // 同一章的重复调用（译文到达 → 重排 → 又调一次）直接跳过
        if (!force && queueRunning && queueChapter == host.chapterIndex() &&
            queueMode == mode && queue != null
        ) {
            return
        }

        val q = queueOrNull()
        if (q == null) {
            host.showToast(R.string.novel_translate_need_config)
            return
        }

        queueChapter = host.chapterIndex()
        queueMode = mode
        q.start(
            book = b,
            mode = mode,
            quota = NovelQuota.of(host.aheadBatches()),
            // 每轮重新求值：切章不重启队列，锚点自动跟上
            currentChapter = { host.chapterIndex() },
            onBatchSettled = { ch, result ->
                // 无论成败都要刷新：失败也要让面板的「失败」状态与原因立刻出来
                host.refreshChapterStats()
                if (!result.isEmpty && ch == host.chapterIndex()) {
                    host.refreshTranslations()
                }
                // ⚠️ 空批 + 没带原因 = 没有可翻译段，不是失败，别弹红条
                if (result.isEmpty && result.error != null) {
                    host.showOverlayToast(
                        host.string(R.string.novel_translate_failed_reason, result.error),
                        error = true,
                    )
                }
            },
        )
        queueRunning = true
    }

    /**
     * 取（必要时创建）翻译队列。
     *
     * ⚠️ 手动模式是默认模式，队列从没被创建过 —— 少了这句兜底，点翻译按钮会一点反应都没有；
     * 引擎没配好返回 null，由调用方提示。
     */
    fun queueOrNull(): NovelTranslationQueue? {
        val fp = host.textConfigFingerprint()
        val existingQueue = queue
        val existingTranslator = cachedTranslator
        if (existingQueue != null && existingTranslator != null &&
            cachedTranslatorFingerprint == fp && existingTranslator.isEngineAlive()
        ) {
            return existingQueue
        }
        if (existingQueue != null) {
            existingQueue.stop()
            queue = null
        }
        val t = translatorOrNull() ?: return null
        return ensureQueue(t)
    }

    /** 惰性创建队列 + 挂观察。 */
    fun ensureQueue(t: NovelBatchTranslator): NovelTranslationQueue =
        queue ?: host.createQueue(t).also {
            queue = it
            observeQueue(it)
        }

    private fun observeQueue(q: NovelTranslationQueue) {
        // 队列可能被丢弃重建（模型换了）：旧收集器要先撤
        queueObserverJob?.cancel()
        queueObserverJob = scope.launch {
            q.state.collect { st ->
                queueState = st
                // Activity 负责推面板/通知/高亮/浮层文案；先让通知读到旧 stageText，
                // 再按既有顺序清掉非 TRANSLATING 态的插图进度（与旧 observeQueue 一致）。
                host.onQueueStateChanged(st)
                if (st.phase != NovelQueuePhase.TRANSLATING && imageStageText != null) {
                    imageStageText = null
                    imageStageChapter = -1
                }
            }
        }
    }

    fun notifyQueueStateChanged() {
        queue?.notifyStateChanged()
    }

    /**
     * 底部面板开合**不再中断或隐藏自动翻译**。
     *
     * - 打开：仅通知队列（当前实现为空操作），进度浮层保持可见，不切手动。
     * - 关闭：不再强制取消并重启活跃队列；仅在模式非手动且队列未活跃时按需拉起。
     */
    fun setPanelOpen(open: Boolean) {
        queue?.setPanelOpen(open)
        if (!open) resumeQueueIfIdle()
    }

    /** 仅当模式非手动且队列当前未活跃时按需拉起（面板关闭 / 配置重建后用）。 */
    fun resumeQueueIfIdle() {
        if (host.translateMode() == NovelTranslateMode.MANUAL) return
        if (queueRunning || pendingSwitchJob?.isActive == true) return
        restartQueueIfNeeded(force = true)
    }

    fun stopQueue() {
        queue?.stop()
    }

    /**
     * 指定章当前前台在飞的段（自动/增量队列 + 手动批/选段批 + 单图），供章任务反向去重。
     * 按章隔离：别章的在飞段绝不污染本章查询。
     */
    fun queueInFlightParaIndexes(chapterIndex: Int): Set<Int> {
        val result = mutableSetOf<Int>()
        result += queue?.inflightParaIndexes(chapterIndex).orEmpty()
        result += foregroundInFlightSnapshot(chapterIndex)
        result += manualImageInFlight(chapterIndex)
        return result
    }

    private fun markForegroundInFlight(chapterIndex: Int, paras: Collection<Int>): Long {
        val token = foregroundInFlightToken.incrementAndGet()
        synchronized(foregroundInFlightLock) {
            foregroundInFlight[token] = chapterIndex to paras.toSet()
        }
        return token
    }

    private fun clearForegroundInFlight(token: Long) {
        synchronized(foregroundInFlightLock) { foregroundInFlight.remove(token) }
    }

    private fun foregroundInFlightSnapshot(chapterIndex: Int): Set<Int> =
        synchronized(foregroundInFlightLock) {
            val out = mutableSetOf<Int>()
            foregroundInFlight.values.forEach { (chapter, paras) ->
                if (chapter == chapterIndex) out += paras
            }
            out
        }

    /** 该章是否仍有后台章节任务占用（活动任务或仍有在途/等待段）。 */
    fun isChapterBusyByBackgroundJob(chapterIndex: Int): Boolean =
        chapterHost?.jobOf(chapterIndex)?.isActive == true ||
            chapterJobBusyParas(chapterIndex).isNotEmpty()

    /** 该章后台章节任务正在占用/等待的段号集合。 */
    fun chapterJobBusyParas(chapterIndex: Int): Set<Int> =
        chapterHost?.inFlightAndWaitingParas(chapterIndex).orEmpty()

    /** 收集当前所有活跃章节任务占用的段（复位前台 TRANSLATING 时排除，避免打回章节在途段）。 */
    private fun collectChapterExcludedParas(): Map<Int, Set<Int>> {
        val host = chapterHost ?: return emptyMap()
        val result = linkedMapOf<Int, Set<Int>>()
        host.chapterJobs.value.orEmpty().forEach { job ->
            val busy = host.inFlightAndWaitingParas(job.chapterIndex)
            if (busy.isNotEmpty()) result[job.chapterIndex] = busy
        }
        return result
    }

    private class StoppedForeground(
        val hadPageTask: Boolean,
        val queueJob: Job?,
        val translationJob: Job?,
        val imageJob: Job?,
    )

    /**
     * 取消阅读器前台在途任务（队列 / 手动批次 / 单张插图）并清掉提示态。
     * 不提前释放 OcrLock：原调用的 finally 负责释放；也不碰应用级整章任务。
     */
    private fun cancelForeground(): StoppedForeground {
        val oldTranslation = translationJob
        val oldImage = imageJob
        val hadQueueTask = queueRunning
        // 取消 Job 让挂起请求立刻退栈；stop() 同时 abort 该队列引擎的 HTTP 请求。
        // 不等待 native OCR 退出，也不提前释放 OcrLock：原调用的 finally 负责释放。
        val oldQueueJob = queue?.stop()
        val hadPageTask = hadQueueTask ||
            oldTranslation?.isActive == true ||
            oldImage?.isActive == true
        oldTranslation?.cancel()
        translationJob = null
        oldImage?.cancel()
        imageJob = null
        manualImagePara = null
        manualImageChapter = -1
        queueRunning = false
        imageStageText = null
        imageStageChapter = -1
        return StoppedForeground(hadPageTask, oldQueueJob, oldTranslation, oldImage)
    }

    private fun scheduleCleanup(stop: StoppedForeground): Job? {
        val prevCleanup = activeCleanupJob
        if (!stop.hadPageTask && prevCleanup?.isActive != true) return null
        val b = host.book()
        val job = scope.launch(Dispatchers.Unconfined) {
            // 清理链只需等待旧任务退出并复位 DB，一旦前序 Job 落定就应立即推进，
            // 不能被调度器排在其它后台任务之后（否则切模式/退出后新队列迟迟不启动）。
            prevCleanup?.join()
            stop.queueJob?.join()
            stop.translationJob?.join()
            stop.imageJob?.join()
            if (stop.hadPageTask && b != null) {
                try {
                    // ⚠️ 停队列 = 在途批被 cancel：那一批留在库里的「翻译中」没人清，这里顺手复位成 IDLE；
                    // 并行章节任务正在翻的段必须排除，不能把人家在途的段打回未翻译。
                    host.resetTranslating(b, collectChapterExcludedParas())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
        }
        activeCleanupJob = job
        return job
    }

    /**
     * 停止在途翻译并**回退手动**：双击 / 面板显式切手动 / 翻译参数变更 / 清除译文走这里。
     *
     * ⚠️ 不动章批量任务（应用级后台任务，面板上有暂停/取消按钮）。
     * @return 一个可 join 的清理 Job（等待旧前台任务真正退出并复位「翻译中」状态）；
     *         没有前台任务时为 null。
     */
    fun pauseToManual(message: String? = null): Job? {
        host.bumpTranslateModeChangeId()
        modeSwitchGeneration += 1
        pendingSwitchJob?.cancel()
        pendingSwitchJob = null
        val stop = cancelForeground()
        host.setTranslateMode(NovelTranslateMode.MANUAL)
        host.showOverlay(null, autoDismiss = true)
        val cleanupJob = scheduleCleanup(stop)
        message?.let { host.showOverlayToast(it, error = false) }
        host.refreshTranslationChrome()
        host.pushPanelState()
        return cleanupJob
    }

    /**
     * 面板里修改了翻译相关参数：若自动/增量开启或前台有在途任务，统一中断并回退手动。
     *
     * @return true 表示发生了强制回退（调用方通过 AppNotice 提示用户）；手动空闲时静默返回 false。
     */
    fun pauseForTranslationParamChange(): Boolean {
        val active = host.translateMode() != NovelTranslateMode.MANUAL ||
            isForegroundBusy || hasActiveJobs
        if (!active) return false
        pauseToManual()
        return true
    }

    /**
     * 切换翻译模式并立即生效（面板单选项 / 快捷模式弹窗共用）。
     *
     * - 手动：走完整的 [pauseToManual]（取消在途、复位状态、回退手动）。
     * - 自动/增量：停掉旧前台在途任务并等待落定后按新模式重启队列。
     * @return false 表示缺少可用的翻译配置，模式保持不变。
     */
    fun switchMode(mode: NovelTranslateMode): Boolean {
        if (mode == NovelTranslateMode.MANUAL) {
            pauseToManual()
            return true
        }
        if (host.translateMode() == mode && queueRunning) {
            modeSwitchGeneration += 1
            pendingSwitchJob?.cancel()
            pendingSwitchJob = null
            host.refreshTranslationChrome()
            host.pushPanelState()
            return true
        }
        if (queueOrNull() == null) {
            host.showToast(R.string.novel_translate_need_config)
            return false
        }
        host.bumpTranslateModeChangeId()
        modeSwitchGeneration += 1
        val generation = modeSwitchGeneration
        pendingSwitchJob?.cancel()
        pendingSwitchJob = null
        val stop = cancelForeground()
        host.setTranslateMode(mode)
        host.showOverlay(null, autoDismiss = true)
        val cleanupJob = scheduleCleanup(stop)
        if (cleanupJob == null) {
            restartQueueIfNeeded(force = true)
        } else {
            pendingSwitchJob = scope.launch(Dispatchers.Unconfined) {
                // 与清理链同理：等待落定后立即校验代次并启动新队列；宿主回调统一回主线程。
                cleanupJob.join()
                if (generation != modeSwitchGeneration || host.translateMode() != mode) return@launch
                host.runOnUiThread {
                    if (generation != modeSwitchGeneration || host.translateMode() != mode) return@runOnUiThread
                    restartQueueIfNeeded(force = true)
                    host.refreshTranslationChrome()
                    host.pushPanelState()
                }
            }
        }
        host.refreshTranslationChrome()
        host.pushPanelState()
        return true
    }

    // ===== 手动 / 选段 / 插图翻译调度 =====

    /** 手动：从当前页锚点翻**一批**（走队列的同一套规则）。 */
    fun translateOneBatchNow() {
        val b = host.book() ?: return
        val q = queueOrNull()
        if (q == null) {
            host.showToast(R.string.novel_translate_need_config)
            return
        }
        // 显式操作 = 新一轮：超长预警重新允许弹窗
        oversizeConfirmer.reset()
        translationJob?.cancel()
        val chapter = host.chapterIndex()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var inFlightToken: Long? = null
            try {
                val result = try {
                    q.translateOneBatch(b, chapter) { batch ->
                        inFlightToken = markForegroundInFlight(chapter, batch)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogCollector.e(TAG, "手动翻译批次失败", e)
                    null
                }
                if (!isActive) return@launch
                if (result == null || result.isEmpty) {
                    // 失败也要刷面板：不然「失败」状态和原因要等下次开面板才看得到
                    host.refreshChapterStats()
                    host.showOverlayToast(
                        host.string(
                            R.string.novel_translate_failed_reason,
                            result?.error ?: host.string(R.string.reader_translate_failed),
                        ),
                        error = true,
                    )
                    return@launch
                }
                host.refreshChapterStats()
                host.refreshTranslations()
            } finally {
                inFlightToken?.let { clearForegroundInFlight(it) }
                // 旧任务取消后可能晚于新任务收尾，不能清掉新任务的句柄和进度提示。
                if (translationJob === coroutineContext[Job]) {
                    translationJob = null
                    host.showOverlay(null, autoDismiss = true)
                    host.refreshTranslationChrome()
                }
            }
        }
        translationJob = job
        host.showOverlay(host.string(R.string.reader_translate_in_progress), autoDismiss = false)
        job.start()
    }

    /**
     * 翻**选中的这些段**（长按多选 → 翻译 / 重翻 / 翻译+重翻）。
     *
     * ⚠️ 按「每批段数」拆成多次请求；选段原样送出（重翻要能翻已有译文）。
     */
    fun translateSelectionNow() {
        val b = host.book() ?: return
        val wanted = host.selectedParas().sorted()
        if (wanted.isEmpty()) return
        val q = queueOrNull()
        if (q == null) {
            host.showToast(R.string.novel_translate_need_config)
            return
        }
        val chunk = host.batchSize().coerceAtLeast(1)
        val chapter = host.chapterIndex()
        // 显式操作 = 新一轮：超长预警重新允许弹窗
        oversizeConfirmer.reset()
        translationJob?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val inFlightToken = markForegroundInFlight(chapter, wanted)
            try {
                var failed: String? = null
                var done = 0
                for (group in wanted.chunked(chunk)) {
                    val r = try {
                        q.translateExact(b, chapter, group)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        LogCollector.e(TAG, "选段翻译失败", e)
                        null
                    }
                    if (!isActive) return@launch
                    if (r == null || r.isEmpty) {
                        failed = r?.error ?: host.string(R.string.reader_translate_failed)
                        break
                    }
                    done += group.size
                    // 每批上屏一次：选十几段时要能看到逐批出译文
                    host.refreshTranslations()
                }
                host.refreshChapterStats()
                if (failed != null) {
                    host.showOverlayToast(host.string(R.string.novel_translate_failed_reason, failed), error = true)
                } else {
                    host.showOverlayToast(host.string(R.string.novel_translate_selected_done, done), error = false)
                }
            } finally {
                clearForegroundInFlight(inFlightToken)
                if (translationJob === coroutineContext[Job]) {
                    translationJob = null
                    host.showOverlay(null, autoDismiss = true)
                    host.refreshTranslationChrome()
                }
            }
        }
        translationJob = job
        host.showOverlay(host.string(R.string.reader_translate_in_progress), autoDismiss = false)
        job.start()
    }

    /** 用户长按手动翻译的那张插图（在途）→ 让队列/其它入口躲开它。 */
    fun manualImageInFlight(chapter: Int): Set<Int> =
        if (imageJob?.isActive == true && chapter == manualImageChapter) {
            manualImagePara?.let { setOf(it) } ?: emptySet()
        } else {
            emptySet()
        }

    /**
     * 冲突守卫：这张图正被别处翻（整章任务 / 前台队列 / 手动那张）时，不要再发一次。
     */
    private fun imageInFlightElsewhere(paraIndex: Int): Boolean {
        if (chapterHost?.inFlightAndWaitingParas(host.chapterIndex())?.contains(paraIndex) == true) return true
        val st = queueState
        if ((st.phase == NovelQueuePhase.TRANSLATING || st.phase == NovelQueuePhase.WAITING_LOCK) &&
            paraIndex in st.batchParaIndexes
        ) {
            return true
        }
        return manualImageInFlight(host.chapterIndex()).contains(paraIndex)
    }

    /**
     * 翻（或重翻）**一张插图**：`OCR → 翻译 → 落库 → 上屏`。
     *
     * ⚠️ 这是用户对这张图的显式指令，不受「同时翻译图片」开关限制。
     */
    fun translateImageNow(paraIndex: Int) {
        val b = host.book() ?: return
        val chapter = host.chapterIndex()
        // ⚠️ 同一张图已经在别处翻（整章/队列/手动上一张）→ 不重复发
        if (imageInFlightElsewhere(paraIndex)) {
            host.showOverlayToast(host.string(R.string.novel_image_already_translating), error = false)
            return
        }
        if (host.isImageExecutionMode()) {
            if (!host.isImageTranslatorConfigured()) {
                host.showOverlayToast(host.string(R.string.image_translate_api_not_configured), error = true)
                return
            }
        } else if (translatorOrNull() == null) {
            host.showOverlayToast(host.string(R.string.novel_image_need_config), error = true)
            return
        }
        val pipeline = ensureImagePipeline()

        imageJob?.cancel()
        manualImagePara = paraIndex
        manualImageChapter = chapter
        val contentFile = host.content()?.images?.get(paraIndex)?.file
        val chip = host.showRunningChip(host.string(R.string.novel_image_translating))
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val inFlightToken = markForegroundInFlight(chapter, listOf(paraIndex))
            try {
                val file = contentFile ?: try {
                    host.imageFileOf(b, chapter, paraIndex)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogCollector.e(TAG, "读取插图文件失败", e)
                    null
                }
                if (file == null) {
                    LogCollector.w(TAG, "插图文件缺失 ch=$chapter para=$paraIndex")
                    return@launch
                }
                val outcome = try {
                    pipeline.translate(file, ocrLanguageOf(host.sourceLang()), host.targetLang()) { false }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogCollector.e(TAG, "插图翻译失败", e)
                    host.showOverlayToast(host.string(R.string.novel_image_failed, e.message.orEmpty()), error = true)
                    return@launch
                }
                if (!isActive) return@launch
                if (outcome.payload == null) {
                    // 取消了（error 为 null）就不报错；真失败带原始原因。
                    outcome.error?.let {
                        host.showOverlayToast(host.string(R.string.novel_image_failed, it), error = true)
                    }
                    return@launch
                }
                val payload = outcome.payload
                // 落库（走翻译器那一份，保证与批量路径写的是同一套字段/状态）
                try {
                    host.saveImageTranslation(
                        book = b,
                        chapterIndex = chapter,
                        paraIndex = paraIndex,
                        payload = payload,
                        sourceLang = host.sourceLang(),
                        targetLang = host.targetLang(),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    host.showOverlayToast(host.string(R.string.novel_image_failed, e.message.orEmpty()), error = true)
                    return@launch
                }
                if (!isActive) return@launch
                if (chapter == host.chapterIndex()) {
                    host.onImageTranslationSaved(paraIndex, payload)
                }
                host.refreshChapterStats()
                if (payload.blocks.isEmpty() && !payload.plainText.isNullOrBlank()) {
                    host.showOverlayToast(host.string(R.string.image_translate_text_only), error = false)
                    if (chapter == host.chapterIndex() && !host.isFinishing()) {
                        host.showImageTextDialog(payload.translatedText)
                    }
                } else {
                    host.showOverlayToast(
                        host.string(R.string.novel_image_translated, payload.blocks.size),
                        error = false,
                    )
                }
            } finally {
                clearForegroundInFlight(inFlightToken)
                if (imageJob === coroutineContext[Job]) {
                    imageJob = null
                    manualImagePara = null
                    manualImageChapter = -1
                    host.refreshTranslationChrome()
                }
                if (chip != 0L) host.removeRunningChip(chip)
            }
        }
        imageJob = job
        job.start()
    }

    /** 单图翻译入口（与 [translateImageNow] 同义；用例/外部按此名调用）。 */
    fun translateSingleImage(paraIndex: Int) = translateImageNow(paraIndex)

    /** 删除这一张图的译文（回落原图；与文本段的"清除译文"同一语义）。 */
    fun deleteImageTranslation(paraIndex: Int) {
        val b = host.book() ?: return
        val chapter = host.chapterIndex()
        if (!host.hasImageTranslation(paraIndex)) return
        // 与清文本译文同一口径：显式编辑 → 当场停掉前台队列并回退手动；
        // 等待在途任务落定后再删，避免取消中的批把这张图又写回来。
        val cleanupJob = pauseToManual()
        // 后台整章任务不属于前台，pauseToManual 不会停它；它若正占着这张图仍拦下，避免迟到写回。
        if (chapterHost?.inFlightAndWaitingParas(chapter)?.contains(paraIndex) == true) {
            host.showOverlayToast(host.string(R.string.novel_image_already_translating), error = false)
            return
        }
        scope.launch {
            cleanupJob?.join()
            try {
                host.clearParagraphs(b, chapter, listOf(paraIndex))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                host.showOverlayToast(
                    host.string(R.string.novel_translate_failed_reason, e.message.orEmpty()),
                    error = true,
                )
                return@launch
            }
            if (!isActive) return@launch
            if (chapter == host.chapterIndex()) {
                host.onImageTranslationDeleted(paraIndex)
            }
            host.refreshChapterStats()
            host.pushPanelState()
            host.showOverlayToast(host.string(R.string.novel_image_deleted), error = false)
        }
    }

    private fun ocrLanguageOf(source: String): String {
        if (source.isNotBlank() && source != "auto") return source
        val target = host.targetLang()
        return when {
            target.startsWith("zh") || target.startsWith("ja") -> "zh"
            else -> "en"
        }
    }

    // ===== 整章任务芯片与提示 =====

    /**
     * 整章任务在浮层上的常驻进度芯片（每个在跑的章一条）。
     *
     * ⚠️ 用可堆叠的 `showRunning` 而不是 `showImmediate`：整章任务常与自动/增量并存。
     */
    fun refreshChapterJobChips() {
        if (!host.isStarted()) {
            chapterJobChips.values.forEach { host.removeRunningChip(it) }
            chapterJobChips.clear()
            return
        }
        val jobs = chapterHost?.chapterJobs?.value.orEmpty().filter { it.isActive }
        val alive = mutableSetOf<Int>()
        jobs.forEach { job ->
            alive += job.chapterIndex
            // 优先用宿主快照里的 stageText：整章任务可能跑在别的章上（甚至阅读器已关）
            val stage = chapterHost?.imageStageTextOf(job.chapterIndex)
                ?: imageStageText?.takeIf { imageStageChapter == job.chapterIndex }
            val text = when {
                job.state == ChapterJobState.QUEUED -> host.string(R.string.reader_translate_state_waiting)
                stage != null -> stage
                job.state == ChapterJobState.PAUSED ->
                    host.string(R.string.novel_chapter_overlay_paused, job.chapterIndex + 1, job.done, job.total)
                else ->
                    host.string(R.string.novel_chapter_overlay_running, job.chapterIndex + 1, job.done, job.total)
            }
            chapterJobChips.remove(job.chapterIndex)?.let { host.removeRunningChip(it) }
            val id = host.showRunningChip(text)
            if (id != 0L) chapterJobChips[job.chapterIndex] = id
        }
        // 已经收尾/取消的章：把它的芯片摘掉
        chapterJobChips.keys.filter { it !in alive }.forEach { ch ->
            chapterJobChips.remove(ch)?.let { host.removeRunningChip(it) }
        }
    }

    /**
     * 插图进度上报（可能在 IO 线程）：只写一个 `@Volatile` 文案 + 在主线程刷新浮层。
     * `index = 0` = 这一批的插图跑完了（清文案）。
     */
    fun onImageStage(chapter: Int, index: Int, total: Int) {
        if (chapter != host.chapterIndex()) return
        imageStageText = if (index <= 0 || total <= 0) {
            null
        } else {
            host.string(R.string.novel_image_translating_progress, index, total)
        }
        imageStageChapter = if (imageStageText == null) -1 else chapter
        host.runOnUiThread {
            host.onImageStageUi(queueState, imageStageText)
        }
    }

    /** 单批超长预警的「新一轮」复位（翻译本章 / 选段 / 手动批次）。 */
    fun resetOversizeConfirmation() {
        oversizeConfirmer.reset()
    }

    suspend fun confirmOversize(estimate: Int, threshold: Int): Boolean =
        oversizeConfirmer.confirm(estimate, threshold)

    /** 清章后同步失效缓存翻译器与章任务宿主的本章分母标记。 */
    fun forgetChapterCache(book: ImportedNovel, chapterIndex: Int) {
        cachedTranslator?.forgetChapter(book, chapterIndex)
        chapterHost?.forgetChapterCache(book, chapterIndex)
    }
}
