package com.moe.starflow.download
import com.moe.starflow.translate.widget.*

import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.moe.starflow.R
import com.moe.starflow.sr.SrModelManager
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.UiUtils
import com.moe.starflow.translate.batch.ChapterTaskWakeLock
import com.moe.starflow.translate.batch.TranslationNotifyChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class ModelDownloadService : LifecycleService() {

    private val activeJobs = ConcurrentHashMap<ModelKey, Job>()
    private val lifecycleMutex = Mutex()
    private val repo by lazy { ModelDownloadRepository.getInstance(applicationContext) }
    private lateinit var cpuWakeLock: ChapterTaskWakeLock
    private var pendingCommands = 0
    private var timedOut = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        cpuWakeLock = ChapterTaskWakeLock(this, "StarFlow:ModelDownloads")
        lifecycleScope.launch {
            while (isActive && !timedOut) {
                cpuWakeLock.update(activeJobs.isNotEmpty() || pendingCommands > 0)
                delay(60_000L)
            }
        }
    }

    private var isForegroundStarted = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        startForegroundIfNeeded()

        val action = intent?.action ?: run { checkStopSelf(); return START_NOT_STICKY }
        val modelKey = intent.getStringExtra(EXTRA_MODEL_KEY)
            ?.let { runCatching { ModelKey.valueOf(it) }.getOrNull() } ?: run { checkStopSelf(); return START_NOT_STICKY }
        pendingCommands++
        cpuWakeLock.update(true)
        lifecycleScope.launch {
            try {
                when (action) {
                    ACTION_START_DOWNLOAD, ACTION_RESUME_DOWNLOAD -> lifecycleMutex.withLock {
                        if (repo.enqueueDownload(modelKey)) {
                            startDownload(modelKey = modelKey, isResume = action == ACTION_RESUME_DOWNLOAD)
                        } else {
                            LogCollector.d(TAG, "$modelKey 已在队列中，等待当前下载完成后自动启动")
                        }
                    }
                    ACTION_PAUSE_DOWNLOAD -> pauseDownload(modelKey)
                    ACTION_CANCEL_DOWNLOAD -> cancelDownload(modelKey)
                }
            } finally {
                pendingCommands--
                checkStopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startDownload(modelKey: ModelKey, isResume: Boolean) {
        if (timedOut || activeJobs.containsKey(modelKey)) return
        val job = lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            downloadModelInternal(modelKey, isResume)
        }
        activeJobs[modelKey] = job
        cpuWakeLock.update(true)
        job.start()
    }

    private suspend fun pauseDownload(modelKey: ModelKey) {
        lifecycleMutex.withLock {
            activeJobs[modelKey]?.cancelAndJoin()
            repo.markPaused(modelKey)
            updateNotification(modelKey, repo.getState(modelKey))
            checkStopSelf()
        }
    }

    private suspend fun cancelDownload(modelKey: ModelKey) {
        lifecycleMutex.withLock {
            activeJobs[modelKey]?.cancelAndJoin()
            repo.cancelDownload(modelKey)
            clearNotification(modelKey)
            startNextQueued()
            checkStopSelf()
        }
    }

    private fun checkStopSelf() {
        val active = !timedOut && (activeJobs.isNotEmpty() || pendingCommands > 0)
        cpuWakeLock.update(active)
        if (!active) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            androidx.core.app.NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID_SERVICE)
            stopSelf()
        }
    }

    private fun startNextQueued() {
        if (!timedOut) repo.dequeueNext()?.let { startDownload(it, isResume = true) }
    }

    private fun startForegroundIfNeeded() {
        if (isForegroundStarted) return
        isForegroundStarted = true
        try {
            val placeholder = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_download)
                .setContentTitle(getString(R.string.dl_notify_title))
                .setContentText(getString(R.string.dl_notify_preparing))
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setProgress(0, 0, true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            startForeground(NOTIFICATION_ID_SERVICE, placeholder)
        } catch (e: Exception) {
            LogCollector.e(TAG, "startForeground failed", e)
        }
    }

    private fun ensureNotificationChannel() {
        TranslationNotifyChannel.ensure(this)
    }

    private fun buildModelNotification(modelKey: ModelKey, state: DownloadState): android.app.Notification {

        val (title, text) = when (state) {
            is DownloadState.Running -> {
                val pct = if (state.totalBytes > 0) (state.bytesDownloaded * 100 / state.totalBytes).toInt() else 0
                val fileLabel = if (state.currentFileCount > 1) {
                    "${state.currentFileIndex + 1}/${state.currentFileCount}: ${state.currentFileProgress}%"
                } else {
                    "$pct%"
                }
                getString(R.string.dl_downloading, modelKey.displayName(), fileLabel) to
                    "${formatBytes(state.bytesDownloaded)} / ${formatBytes(state.totalBytes)} · ${formatSpeed(state.speedBytesPerSec)}"
            }
            is DownloadState.Paused -> getString(R.string.dl_paused, modelKey.displayName()) to
                formatPausedOrPartialBody(
                    state.currentFileCount,
                    state.currentFileIndex,
                    state.currentFileBytesDownloaded,
                    state.currentFileTotalBytes,
                    state.bytesDownloaded,
                    state.totalBytes
                )
            is DownloadState.Partial -> getString(R.string.dl_partial, modelKey.displayName()) to
                formatPausedOrPartialBody(
                    state.currentFileCount,
                    state.currentFileIndex,
                    state.currentFileBytesDownloaded,
                    state.currentFileTotalBytes,
                    state.bytesDownloaded,
                    state.totalBytes
                )
            is DownloadState.Done -> getString(R.string.dl_done, modelKey.displayName()) to ""
            DownloadState.Idle -> "" to ""
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        val bytes = when (state) {
            is DownloadState.Running -> state.bytesDownloaded to state.totalBytes
            is DownloadState.Paused -> state.bytesDownloaded to state.totalBytes
            is DownloadState.Partial -> state.bytesDownloaded to state.totalBytes
            else -> null
        }
        bytes?.let { (done, total) -> builder.setProgress(1_000, if (total > 0) (done.toDouble() / total * 1_000).toInt().coerceIn(0, 1_000) else 0, total <= 0) }
        return builder.setPublicVersion(builder.build()).build()
    }

    private fun updateNotification(modelKey: ModelKey, state: DownloadState) {
        try {
            androidx.core.app.NotificationManagerCompat.from(this).run {
                if (state is DownloadState.Running) {
                    cancel(NOTIFICATION_ID_BASE + modelKey.stableId)
                    notify(NOTIFICATION_ID_SERVICE, buildModelNotification(modelKey, state))
                } else if (state is DownloadState.Paused || state is DownloadState.Partial) {
                    notify(NOTIFICATION_ID_BASE + modelKey.stableId, buildModelNotification(modelKey, state))
                }
            }
        } catch (e: SecurityException) {
            LogCollector.w(TAG, "通知权限缺失，无法更新通知: ${e.message}")
        }
    }

    private fun buildAggregateNotification(): android.app.Notification {
        val firstRunning = activeJobs.keys.firstOrNull()
        if (firstRunning != null) return buildModelNotification(firstRunning, repo.getState(firstRunning))
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(getString(R.string.dl_notify_title))
            .setContentText(getString(R.string.dl_notify_preparing))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
    }

    private fun clearNotification(modelKey: ModelKey) {
        try {
            androidx.core.app.NotificationManagerCompat.from(this).run {
                cancel(NOTIFICATION_ID_BASE + modelKey.stableId)
                notify(NOTIFICATION_ID_SERVICE, buildAggregateNotification())
            }
        } catch (e: SecurityException) {
            // 忽略
        }
    }

    private fun ModelKey.displayName(): String = when (this) {
        ModelKey.NLLB_GROUP -> "NLLB"
        ModelKey.HY_MT2_GROUP -> "Hy-MT2"
        ModelKey.HY_MT2_Q4_KM -> "Hy-MT2 Q4_K_M"
        ModelKey.ZH_SCRIPT_CC_GROUP -> getString(R.string.cc_pack_name)
        ModelKey.MANGA_OCR_GROUP -> "manga-ocr"
        ModelKey.BUBBLE_POP -> "BubblePop"
        ModelKey.RT_DETR_V2 -> "RT-DETR-V2"
        ModelKey.PP_OCR_V5_DET -> "PP-OCRv5 DET"
        ModelKey.PP_OCR_V5_REC_ZH -> "PP-OCRv5 REC ZH"
        ModelKey.PP_OCR_V5_REC_EN -> "PP-OCRv5 REC EN"
        ModelKey.PP_OCR_V5_REC_KO -> "PP-OCRv5 REC KO"
        ModelKey.PP_OCR_V5_REC_RU -> "PP-OCRv5 REC RU"
        ModelKey.PP_OCR_V6_MEDIUM_DET -> "PP-OCRv6 DET (medium)"
        ModelKey.PP_OCR_V6_MEDIUM_REC -> "PP-OCRv6 REC (medium)"
        ModelKey.SR_REALCUGAN_SE, ModelKey.SR_REALCUGAN_PRO, ModelKey.SR_REALCUGAN_NOSE, ModelKey.SR_WAIFU2X_CUNET,
        ModelKey.SR_WAIFU2X_FAST, ModelKey.SR_REALESRGAN, ModelKey.SR_W2XEX_UNIVERSAL_FAST,
        ModelKey.SR_W2XEX_OMNI_MINI_V2, ModelKey.SR_W2XEX_PHOTO_SMALL, ModelKey.SR_SUDO_ULTRA_COMPACT,
        ModelKey.SR_SPAN_NOMOSUNI ->
            getString(SrModelManager.nameResOf(this))
    }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1) String.format("%.1f MB", mb) else String.format("%.0f KB", bytes / 1024.0)
    }

    private fun formatSpeed(bytesPerSec: Long): String =
        String.format("%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))

    /** 多文件显示当前文件进度（1/3: 50.0MB/100.0MB），单文件显示聚合进度 */
    private fun formatPausedOrPartialBody(
        currentFileCount: Int,
        currentFileIndex: Int,
        currentFileBytesDownloaded: Long,
        currentFileTotalBytes: Long,
        bytesDownloaded: Long,
        totalBytes: Long
    ): String = if (currentFileCount > 1) {
        "${currentFileIndex + 1}/${currentFileCount}: ${formatBytes(currentFileBytesDownloaded)}/${formatBytes(currentFileTotalBytes)}"
    } else {
        "${formatBytes(bytesDownloaded)} / ${formatBytes(totalBytes)}"
    }

    internal suspend fun downloadModelInternal(modelKey: ModelKey, isResume: Boolean) {
        // 本次是否**报过失败**。决定 finally 里要不要保留通知（见下）。
        var failed = false
        try {
            val modelInfo = repo.getModelInfo(modelKey) ?: run {
                LogCollector.e(TAG, "ModelInfo not found: $modelKey")
                failed = true
                reportDownloadFailure(modelKey, getString(R.string.model_download_err_no_entry))
                return
            }
            if (modelInfo.files.size == 1) {
                downloadSingleFile(modelKey, modelInfo.files[0])
            } else {
                downloadMultiFile(modelKey, modelInfo.files)
            }
        } catch (e: CancellationException) {
            // 服务销毁或系统超时也必须退出 Running，保留 .part 后可再次继续。
            // 用户的暂停/取消随后分别覆盖为 Paused/Idle，不显示失败提示。
            withContext(NonCancellable) { repo.markPartial(modelKey) }
            throw e
        } catch (e: Throwable) {
            // ⚠️ 兜底：编排层任何未预期异常也要让用户看见，不能只进日志
            failed = true
            reportDownloadFailure(modelKey, reasonOf(e))
        } finally {
            val owner = currentCoroutineContext()[Job]
            // ⚠️ **失败时保留通知**：`reportDownloadFailure` 刚把失败通知 post 出去，这里再无条件
            //    `clearNotification` 会在几微秒后把它抹掉（同一个 notification id）——
            //    「③ 通知栏同步」这条渠道等于空操作，用户切到别的 app / 熄屏就只剩一条错过的
            //    Toast。而这正是「下载失败一律给提示、杜绝静默失败」那次要消灭的场景。
            withContext(NonCancellable + Dispatchers.Main) {
                // 资源清理结束才交接，旧请求不能移除重新开始的同模型任务。
                if (activeJobs.remove(modelKey, owner)) {
                    if (!failed) clearNotification(modelKey)
                    if (owner?.isCancelled != true) startNextQueued()
                    checkStopSelf()
                }
            }
        }
    }

    // -- Failure Reporting -- //

    /**
     * 下载失败的**唯一出口** —— 必须让用户看得见。
     *
     * ⚠️ **不允许静默失败**（用户硬要求）。这里统一做三件事：
     *   ① 底部 Toast，**带具体原因**（网络不通 / HTTP 404 / MD5 不匹配 / 磁盘满 / 模型条目缺失…）；
     *   ② 状态回落到 `Partial`，行内文案变成可重试的「未下载」，不会卡在「下载中 x%」；
     *   ③ **失败专用通知**（服务在前台时用户可能不在模型页）。
     *
     * ⚠️ 之所以把原因拼进文案：用户口径「不要搞这么模糊的提示信息，到底是什么原因写清楚」——
     * 只说"下载失败"用户没法判断是自己网络问题还是链接失效。
     */
    private suspend fun reportDownloadFailure(modelKey: ModelKey, reason: String) {
        val name = modelKey.displayName()
        LogCollector.e(TAG, "下载失败: $name — $reason")
        runCatching { repo.markPartial(modelKey) }   // suspend：本函数也是 suspend
        // ⚠️ 走**失败专用**通知，不要走 `updateNotification(state)`：那时状态已回落成 `Partial`，
        //    那条通知写的是「未下载完整」—— 既没说"失败"、也不含原因，而失败恰恰是用户
        //    唯一需要知道原因的场景。
        runCatching { notifyDownloadFailed(modelKey, reason) }
        // UiUtils.showToast 内部会自动切主线程（Service 的协程不在主线程上）
        runCatching {
            UiUtils.showToast(
                this,
                getString(R.string.model_download_failed, "$name：$reason"),
                isShort = false,
            )
        }.onFailure { LogCollector.w(TAG, "失败提示弹不出来: ${it.message}") }
    }

    /**
     * 下载失败的**通知栏**呈现（[reportDownloadFailure] 的第 ③ 条渠道）。
     *
     * ⚠️ 用同一个 `NOTIFICATION_ID_BASE + stableId`（下次下载会自然覆盖），但内容与进度通知
     * 不同：标题就是「下载失败」，正文带**具体原因**。调用方必须保证失败后**不要**再
     * `clearNotification(modelKey)` 把它抹掉（见 `downloadModelInternal` 的 finally）。
     */
    private fun notifyDownloadFailed(modelKey: ModelKey, reason: String) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(getString(R.string.model_download_failed, modelKey.displayName()))
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setOngoing(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        try {
            androidx.core.app.NotificationManagerCompat.from(this)
                .notify(NOTIFICATION_ID_BASE + modelKey.stableId, builder.build())
        } catch (e: SecurityException) {
            LogCollector.w(TAG, "通知权限缺失，无法更新通知: ${e.message}")
        }
    }

    /** 把异常转成一句人话（尽量保留 HTTP 码 / 服务器说明），别把整段堆栈丢给用户。 */
    private fun reasonOf(t: Throwable?): String {
        if (t == null) return getString(R.string.model_download_err_unknown)
        val m = t.message?.takeIf { it.isNotBlank() }
        val base = m ?: (t.javaClass.simpleName)
        return when {
            // 常见网络异常给一句更可行动的说明（用户知道要开 VPN / 换网络）
            t is java.net.UnknownHostException -> getString(R.string.model_download_err_network, base)
            t is java.net.SocketTimeoutException -> getString(R.string.model_download_err_timeout, base)
            t is java.net.ConnectException -> getString(R.string.model_download_err_connect, base)
            t is javax.net.ssl.SSLException -> getString(R.string.model_download_err_ssl, base)
            else -> base
        }
    }

    // -- Download Logic -- //

    private suspend fun downloadSingleFile(
        modelKey: ModelKey,
        fileInfo: FileInfo,
        fileIndex: Int = 0,
        fileCount: Int = 1,
        priorBytes: Long = 0L,
        totalBytes: Long = fileInfo.fileSize
    ) {
        val destFile = targetFileFor(modelKey, fileInfo.fileName)
        if (verifyFile(destFile, fileInfo) == VerifyResult.COMPLETE) {
            LogCollector.d(TAG, "${fileInfo.fileName} 已下载且校验通过，跳过")
            // ⚠️ 调用方 startDownload 已经写了 Running，这里直接 return 会让状态**永久卡在「下载中 0%」**
            // （refreshFromDisk 有意保留 Running/Paused，不会自愈）。文件既然校验通过，就是 Done。
            // 多文件由 downloadMultiFile 在全部文件完成后统一 markDone，这里只处理单文件。
            if (fileCount == 1) {
                repo.markDone(modelKey)
                updateNotification(modelKey, repo.getState(modelKey))
                UiUtils.showToast(this, getString(R.string.model_downloaded), isShort = true)
            }
            return
        }

        repo.markRunning(
            modelKey = modelKey,
            currentFileIndex = fileIndex,
            currentFileCount = fileCount,
            currentFileName = fileInfo.fileName,
            bytesDownloaded = priorBytes
        )
        updateNotification(modelKey, repo.getState(modelKey))

        val result = ModelDownloadManager.downloadModel(
            context = applicationContext,
            url = fileInfo.downloadUrl,
            checksum = fileInfo.checksum,
            destFile = destFile,
            onProgress = object : ModelDownloadManager.ProgressCallback {
                override fun onProgress(bytesRead: Long, fileTotalBytes: Long, speed: Float) {
                    // bytesRead / fileTotalBytes 是当前文件的进度；totalBytes 是整体总大小
                    val currentFilePct = if (fileTotalBytes > 0) (bytesRead * 100 / fileTotalBytes).toInt() else 0
                    val aggregateBytes = priorBytes + bytesRead
                    lifecycleScope.launch {
                        repo.updateProgress(
                            modelKey = modelKey,
                            bytes = aggregateBytes,
                            total = totalBytes,
                            speed = (speed * 1024 * 1024).toLong(),
                            currentFileIndex = fileIndex,
                            currentFileCount = fileCount,
                            currentFileName = fileInfo.fileName,
                            currentFileProgress = currentFilePct,
                            currentFileBytesDownloaded = bytesRead,
                            currentFileTotalBytes = fileTotalBytes
                        )
                        updateNotification(modelKey, repo.getState(modelKey))
                    }
                }
            }
        )

        if (result.isSuccess) {
            // downloadModel 内部已按服务器 Content-Length + MD5 校验，文件有效。
            // 本地 GGUF 再多一步：1.25-bit 类型重打标（42→43，幂等）
            retagIfGguf(destFile)
            if (fileCount == 1) {
                // 单文件模型：下载完成立即标记 Done。
                // 否则状态会停在 Running，只有重启 initialize() 才能识别成 Done。
                repo.markDone(modelKey)
                updateNotification(modelKey, repo.getState(modelKey))
                UiUtils.showToast(this, getString(R.string.model_download_success), isShort = false)
            }
            // 多文件模型由 downloadMultiFile 在全部文件完成后统一 markDone
        } else {
            // ⚠️ 以前这里只 markPartial，**界面上什么都不显示** —— 用户只知道"点了没反应"
            reportDownloadFailure(modelKey, reasonOf(result.exceptionOrNull()))
        }
    }

    private suspend fun downloadMultiFile(
        modelKey: ModelKey,
        files: List<FileInfo>
    ) {
        var completedBytes = 0L
        val totalBytes = files.sumOf { it.fileSize }
        val fileCount = files.size

        for ((index, fileInfo) in files.withIndex()) {
            if (!kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive!!) return

            val destFile = targetFileFor(modelKey, fileInfo.fileName)
            if (verifyFile(destFile, fileInfo) == VerifyResult.COMPLETE) {
                LogCollector.d(TAG, "${fileInfo.fileName} 已下载且校验通过，跳过")
                completedBytes += destFile.length()
                continue
            }

            downloadSingleFile(
                modelKey = modelKey,
                fileInfo = fileInfo,
                fileIndex = index,
                fileCount = fileCount,
                priorBytes = completedBytes,
                totalBytes = totalBytes
            )

            val state = repo.getState(modelKey)
            if (state !is DownloadState.Running && state !is DownloadState.Paused) {
                return
            }

            if (verifyFile(destFile, fileInfo) == VerifyResult.COMPLETE) {
                completedBytes += destFile.length()
            } else {
                // ⚠️ 直接 return 会让下载**静默中断**（用户看不到任何反馈）
                reportDownloadFailure(
                    modelKey,
                    getString(R.string.model_download_err_file_invalid, fileInfo.fileName),
                )
                return
            }
        }

        val allComplete = files.all { verifyFile(targetFileFor(modelKey, it.fileName), it) == VerifyResult.COMPLETE }
        if (allComplete) {
            repo.markDone(modelKey)
            updateNotification(modelKey, repo.getState(modelKey))
            UiUtils.showToast(this, getString(R.string.model_download_success), isShort = false)
        } else {
            val missing = files
                .filter { verifyFile(targetFileFor(modelKey, it.fileName), it) != VerifyResult.COMPLETE }
                .joinToString("、") { it.fileName }
            reportDownloadFailure(
                modelKey,
                getString(R.string.model_download_err_incomplete, missing),
            )
        }
    }

    /**
     * 校验已下载文件。
     *
     * 以 MD5 校验和为准，**不按 fileSize 精确匹配**：JSON 里的 file_size 可能过时或与
     * 服务器实际文件不一致（曾导致已下载完成的文件被误删、重复下载死循环）。
     * 下载本身（ModelDownloadManager）已经按服务器 Content-Length 校验过完整性，
     * 所以这里只需确认文件非空 + 校验和一致（有校验和时）。
     */
    private fun verifyFile(file: File, fileInfo: FileInfo): VerifyResult {
        if (!file.exists()) return VerifyResult.MISSING
        if (file.length() <= 0) {
            file.delete()
            return VerifyResult.DAMAGED
        }
        // ⚠️ 本地 GGUF 有两种**都算正确**的形态：官方原件（未重打标）与重打标后
        //    （张量类型 42→43，MD5 随之改变，见 patches/README.md）。两个 MD5 都必须接受：
        //    只认官方 → 已重打标的文件被当损坏删掉、然后重复下载；
        //    只认标记 → 会被**过期的** `<file>.retagged` 骗到（删掉模型重新下载时该标记还在，
        //    它描述的是上一个文件）。所以一次 MD5、对多个候选比对，避免 GB 级文件算两遍。
        val candidates = buildList {
            if (fileInfo.checksum.isNotEmpty()) add(fileInfo.checksum)
            com.moe.starflow.llamacpp.GgufTypeRetag.retaggedMd5(file)?.let { add(it) }
        }
        if (!ChecksumHelper.verifyChecksum(file, candidates)) {
            file.delete()
            return VerifyResult.DAMAGED
        }
        return VerifyResult.COMPLETE
    }

    /**
     * GGUF 模型下载完成后做量化类型重打标（幂等；只有含 42 号张量的 1.25-bit 文件会被改写），
     * 并把新的 MD5 同步进 LlamaCpp 模型清单。
     */
    private fun retagIfGguf(file: File) {
        if (!file.name.endsWith(".gguf", ignoreCase = true)) return
        if (!com.moe.starflow.llamacpp.GgufTypeRetag.ensureRetagged(file)) return
        val md5 = com.moe.starflow.llamacpp.GgufTypeRetag.retaggedMd5(file)
        LogCollector.d(TAG, "GGUF 重打标完成：${file.name} md5=$md5")
        if (md5 != null) {
            com.moe.starflow.llamacpp.LlamaCppModelStore.init(applicationContext)
            // 内置模型不止一个（1.25-bit / Q4_K_M）→ 按文件名把所有命中的条目都更新
            com.moe.starflow.llamacpp.LlamaCppModelStore.models.value
                .filter {
                    it.fileName == file.name &&
                        it.source == com.moe.starflow.llamacpp.LlamaCppModelSource.BUILTIN
                }
                .forEach { com.moe.starflow.llamacpp.LlamaCppModelStore.markRetagged(it.id, md5) }
        }
    }

    private fun targetFileFor(modelKey: ModelKey, fileName: String): File {
        val baseDir = baseDirFor(modelKey)
        if (!baseDir.exists() && !baseDir.mkdirs() && !baseDir.isDirectory) {
            throw java.io.IOException(getString(R.string.model_download_err_storage, baseDir.absolutePath))
        }
        if (!baseDir.isDirectory) {
            throw java.io.IOException(getString(R.string.model_download_err_storage, baseDir.absolutePath))
        }
        return File(baseDir, fileName)
    }

    private fun baseDirFor(modelKey: ModelKey): File = when (modelKey) {
        ModelKey.NLLB_GROUP -> File(applicationContext.getExternalFilesDir(null), "models")
        ModelKey.HY_MT2_GROUP -> File(applicationContext.getExternalFilesDir(null), "models")
        ModelKey.HY_MT2_Q4_KM -> File(applicationContext.getExternalFilesDir(null), "models")
        // 简繁替换表（纯文本词典，不是模型）：目录名与 CcPack 保持同源
        ModelKey.ZH_SCRIPT_CC_GROUP ->
            File(applicationContext.getExternalFilesDir(null), com.moe.starflow.translate.cc.CcPack.DIR)
        ModelKey.MANGA_OCR_GROUP -> File(applicationContext.getExternalFilesDir(null), "manga_ocr_download")
        ModelKey.BUBBLE_POP -> File(applicationContext.getExternalFilesDir(null), "bubblepop")
        ModelKey.RT_DETR_V2 -> File(applicationContext.getExternalFilesDir(null), "rt_detr")
        ModelKey.PP_OCR_V6_MEDIUM_DET, ModelKey.PP_OCR_V6_MEDIUM_REC ->
            File(applicationContext.getExternalFilesDir(null), "ppocrv6")
        ModelKey.PP_OCR_V5_DET, ModelKey.PP_OCR_V5_REC_ZH,
        ModelKey.PP_OCR_V5_REC_EN, ModelKey.PP_OCR_V5_REC_KO,
        ModelKey.PP_OCR_V5_REC_RU -> File(applicationContext.getExternalFilesDir(null), "ppocrv5")
        ModelKey.SR_REALCUGAN_SE, ModelKey.SR_REALCUGAN_PRO, ModelKey.SR_REALCUGAN_NOSE, ModelKey.SR_WAIFU2X_CUNET,
        ModelKey.SR_WAIFU2X_FAST, ModelKey.SR_REALESRGAN, ModelKey.SR_W2XEX_UNIVERSAL_FAST,
        ModelKey.SR_W2XEX_OMNI_MINI_V2, ModelKey.SR_W2XEX_PHOTO_SMALL, ModelKey.SR_SUDO_ULTRA_COMPACT,
        ModelKey.SR_SPAN_NOMOSUNI ->
            File(applicationContext.getExternalFilesDir(null), "sr")
        // ⚠️ 与 ModelDownloadRepository.baseDirFor 是**两份必须一致的副本**（都要改）：
        //    这里曾把 SR_W2X_UP7_PHOTO_M1 写了两遍、看着像少一档
    }

    override fun onDestroy() {
        cpuWakeLock.release()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        LogCollector.w(TAG, "下载达到系统前台服务时限，保留已下载部分供继续")
        activeJobs.values.forEach { it.cancel() }
        cpuWakeLock.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "ModelDownloadService"
        const val ACTION_START_DOWNLOAD = "com.moe.starflow.action.START_DOWNLOAD"
        const val ACTION_RESUME_DOWNLOAD = "com.moe.starflow.action.RESUME_DOWNLOAD"
        const val ACTION_PAUSE_DOWNLOAD = "com.moe.starflow.action.PAUSE_DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "com.moe.starflow.action.CANCEL_DOWNLOAD"
        const val EXTRA_MODEL_KEY = "model_key"
        const val NOTIFICATION_ID_SERVICE = 9999
        const val NOTIFICATION_ID_BASE = 1000
        const val CHANNEL_ID = TranslationNotifyChannel.ID

        fun startDownload(context: Context, modelKey: ModelKey, isResume: Boolean) {
            val intent = Intent(context, ModelDownloadService::class.java).apply {
                action = if (isResume) ACTION_RESUME_DOWNLOAD else ACTION_START_DOWNLOAD
                putExtra(EXTRA_MODEL_KEY, modelKey.name)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                LogCollector.e(TAG, "Failed to start service", e)
            }
        }

        fun pauseDownload(context: Context, modelKey: ModelKey) {
            val intent = Intent(context, ModelDownloadService::class.java).apply {
                action = ACTION_PAUSE_DOWNLOAD
                putExtra(EXTRA_MODEL_KEY, modelKey.name)
            }
            context.startService(intent)
        }

        fun cancelDownload(context: Context, modelKey: ModelKey) {
            val intent = Intent(context, ModelDownloadService::class.java).apply {
                action = ACTION_CANCEL_DOWNLOAD
                putExtra(EXTRA_MODEL_KEY, modelKey.name)
            }
            context.startService(intent)
        }
    }
}
