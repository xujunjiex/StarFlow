package com.moe.starflow.download
import com.moe.starflow.translate.widget.*

import android.content.Context
import com.moe.starflow.utils.LogCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class ModelDownloadRepository private constructor(private val context: Context) {

    private val stateMutex = Mutex()
    private val stateMap = ConcurrentHashMap<ModelKey, DownloadState>()
    private val modelListCached = MutableStateFlow<List<ModelInfo>>(emptyList())

    private val _snapshot = MutableStateFlow(DownloadSnapshot(emptyMap(), emptySet()))
    fun observe(): StateFlow<DownloadSnapshot> = _snapshot.asStateFlow()

    data class DownloadSnapshot(
        val states: Map<ModelKey, DownloadState>,
        val activeNotifications: Set<ModelKey>
    )

    fun getState(modelKey: ModelKey): DownloadState = stateMap[modelKey] ?: DownloadState.Idle

    /**
     * 按 key 取模型元数据（**自带"确保清单已加载"**）。
     *
     * ⚠️ 这里必须自愈，不能只读那个缓存：清单原本只在 `StarFlowApplication` 里
     * `GlobalScope.launch { repo.loadModelList() }` 异步载入一次。缓存还没填上（冷启动后马上进阅读器、
     * 或者那次协程失败）时，所有 `getModelInfo(...) == null` 的调用都会把**已下载的模型**判成
     * 「未下载」——真机反馈正是这个：模型管理页下载好了、阅读器面板却显示「未下载」，
     * 而且超分还会报「模型文件不存在」。
     *
     * `loadModelList` 本身只是读 assets 里的 JSON（几 KB，纯同步），所以按需同步补一次是安全的。
     */
    fun getModelInfo(modelKey: ModelKey): ModelInfo? {
        ensureModelListLoaded()
        return modelListCached.value.firstOrNull { it.modelKey == modelKey }
    }

    /**
     * 清单为空就同步补加载一次（幂等、有锁、失败只记日志不抛）。
     * 供 [getModelInfo] 与其它"按 key 查文件"的路径兜底。
     */
    @Synchronized
    private fun ensureModelListLoaded() {
        if (modelListCached.value.isNotEmpty()) return
        runCatching { loadModelListBlocking() }
            .onFailure { LogCollector.e(TAG, "同步加载模型清单失败（按 key 查文件会失准）", it) }
    }

    fun getBrowserUrl(modelKey: ModelKey): String? =
        getModelInfo(modelKey)?.browserUrl

    /**
     * 检查模型是否已完整下载（所有文件都有非空 target）。
     * 用于替代旧的 Download_NLLB 布尔标记（新下载架构不再写该标记）。
     */
    fun isFullyDownloaded(modelKey: ModelKey): Boolean {
        if(modelKey in com.moe.starflow.sr.SrModelManager.allKeys)return com.moe.starflow.sr.SrModelManager.isDownloaded(context,modelKey)
        val info = getModelInfo(modelKey) ?: return false
        val baseDir = baseDirFor(modelKey)
        return info.files.all { fileInfo ->
            val t = File(baseDir, fileInfo.fileName)
            t.exists() && t.length() > 0
        }
    }

    suspend fun initialize() {
        withContext(Dispatchers.IO) {
            stateMutex.withLock {
                for (key in ModelKey.values()) {
                    stateMap[key] = computeStateFromDisk(key)
                }
                emitSnapshot()
            }
        }
    }

    /**
     * 从磁盘重新计算单个模型的状态。
     *
     * 用于页面进入时识别「目录里已有文件但状态还是 Idle/Partial」的模型：
     * 例如下载完成后状态未更新、或文件由外部放入。Running/Paused/Done 保持原样不打断。
     */
    suspend fun refreshFromDisk(modelKey: ModelKey) = withContext(Dispatchers.IO) { updateState(modelKey) {
        val current = stateMap[modelKey]
        if (current is DownloadState.Running || current is DownloadState.Paused) {
            current
        } else {
            computeStateFromDisk(modelKey)
        }
    }

    }

    /**
     * 根据磁盘上的 target/.part 文件计算模型状态（Idle / Partial / Done）。
     *
     * ⚠️ 多文件模型必须**所有文件**都有完整 target 才算 Done，不能只检查第一个文件
     * （否则只下载了第一个文件就被误判为「已下载」——曾导致强退后 NLLB 显示已完成）。
     */
    private fun computeStateFromDisk(modelKey: ModelKey): DownloadState {
        val info = getModelInfo(modelKey)
        val files = info?.files.orEmpty()
        val baseDir = baseDirFor(modelKey)

        if (files.isNotEmpty()) {
            val allComplete = files.all { fileInfo ->
                val t = File(baseDir, fileInfo.fileName)
                t.exists() && t.length() > 0
            }
            if (allComplete) {
                if (modelKey !in com.moe.starflow.sr.SrModelManager.allKeys ||
                    com.moe.starflow.sr.SrModelManager.validate(context, modelKey) == null) return DownloadState.Done
                return DownloadState.Partial(0L, files.sumOf { it.fileSize }, 0, files.size,
                    com.moe.starflow.sr.SrModelManager.validationError(context, modelKey) ?: "Model checksum failed", 0L, 0L)
            }

            // 没有任何文件被下载（无 target 也无 .part）→ Idle
            val anyPartial = files.any { fileInfo ->
                val t = File(baseDir, fileInfo.fileName)
                val p = File(baseDir, fileInfo.fileName + ".part")
                (t.exists() && t.length() > 0) || (p.exists() && p.length() > 0)
            }
            if (!anyPartial) return DownloadState.Idle

            // 部分完成：用 computeFileProgress 计算进度（含 .part）
            val p = computeFileProgress(modelKey)
                ?: return DownloadState.Partial(0L, 0L, 0, 1, "", 0L, 0L)
            return DownloadState.Partial(
                p.downloadedBytes, p.totalBytes,
                p.currentFileIndex, p.currentFileCount, p.currentFileName,
                p.currentFileBytesDownloaded, p.currentFileTotalBytes
            )
        }

        // 无模型信息时退回只检查第一个文件（旧行为）
        val targetFile = targetFileFor(modelKey)
        val partFile = partFileFor(modelKey)
        return when {
            targetFile.exists() && targetFile.length() > 0 -> DownloadState.Done
            partFile.exists() && partFile.length() > 0 -> DownloadState.Partial(
                partFile.length(), 0L, 0, 1, "", partFile.length(), 0L
            )
            else -> DownloadState.Idle
        }
    }

    suspend fun markRunning(
        modelKey: ModelKey,
        currentFileIndex: Int = 0,
        currentFileCount: Int = 1,
        currentFileName: String = "",
        bytesDownloaded: Long = 0
    ) = updateState(modelKey) {
        val info = getModelInfo(modelKey)
        val totalBytes = info?.files?.sumOf { it.fileSize } ?: 0L
        val currentFileTotal = info?.files?.getOrNull(currentFileIndex)?.fileSize ?: 0L
        DownloadState.Running(
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes,
            speedBytesPerSec = 0,
            currentFileIndex = currentFileIndex,
            currentFileCount = currentFileCount,
            currentFileName = currentFileName,
            currentFileProgress = 0,
            currentFileBytesDownloaded = 0,
            currentFileTotalBytes = currentFileTotal
        )
    }

    suspend fun markPartial(modelKey: ModelKey) = updateState(modelKey) {
        val p = computeFileProgress(modelKey)
            ?: return@updateState DownloadState.Partial(0L, 0L, 0, 1, "", 0L, 0L)
        DownloadState.Partial(
            p.downloadedBytes, p.totalBytes,
            p.currentFileIndex, p.currentFileCount, p.currentFileName,
            p.currentFileBytesDownloaded, p.currentFileTotalBytes
        )
    }

    suspend fun markPaused(modelKey: ModelKey) = updateState(modelKey) {
        val p = computeFileProgress(modelKey)
            ?: return@updateState DownloadState.Paused(0L, 0L, 0, 1, "", 0L, 0L)
        DownloadState.Paused(
            p.downloadedBytes, p.totalBytes,
            p.currentFileIndex, p.currentFileCount, p.currentFileName,
            p.currentFileBytesDownloaded, p.currentFileTotalBytes
        )
    }

    suspend fun markDone(modelKey: ModelKey) = withContext(Dispatchers.IO) {
        updateState(modelKey) { if(modelKey in com.moe.starflow.sr.SrModelManager.allKeys) computeStateFromDisk(modelKey) else DownloadState.Done }
    }

    private data class FileProgress(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val currentFileIndex: Int,
        val currentFileCount: Int,
        val currentFileName: String,
        val currentFileBytesDownloaded: Long,
        val currentFileTotalBytes: Long
    )

    /**
     * 计算模型当前下载进度（含 .part 文件）。
     *
     * 已完成的目标文件计入 completedBytes；第一个「未完成」的文件（target 不存在，
     * 但有 .part 或尚未开始）作为当前文件返回。返回 null 当 modelInfo 不存在或 files 为空。
     */
    private fun computeFileProgress(modelKey: ModelKey): FileProgress? {
        val info = getModelInfo(modelKey) ?: return null
        val files = info.files
        if (files.isEmpty()) return null
        val baseDir = targetFileFor(modelKey).parentFile
        val totalBytes = files.sumOf { it.fileSize }
        var completedBytes = 0L

        for ((i, fileInfo) in files.withIndex()) {
            val target = File(baseDir, fileInfo.fileName)
            val part = File(baseDir, fileInfo.fileName + ".part")
            if (target.exists() && target.length() > 0) {
                completedBytes += target.length()
            } else {
                val partBytes = if (part.exists() && part.length() > 0) part.length() else 0L
                completedBytes += partBytes
                return FileProgress(
                    downloadedBytes = completedBytes,
                    totalBytes = totalBytes,
                    currentFileIndex = i,
                    currentFileCount = files.size,
                    currentFileName = fileInfo.fileName,
                    currentFileBytesDownloaded = partBytes,
                    currentFileTotalBytes = fileInfo.fileSize
                )
            }
        }
        // 全部完成（Paused/Partial 理论不会出现，防御）
        return FileProgress(
            downloadedBytes = completedBytes,
            totalBytes = totalBytes,
            currentFileIndex = files.size - 1,
            currentFileCount = files.size,
            currentFileName = files.last().fileName,
            currentFileBytesDownloaded = 0L,
            currentFileTotalBytes = files.last().fileSize
        )
    }

    suspend fun updateProgress(
        modelKey: ModelKey,
        bytes: Long,
        total: Long,
        speed: Long,
        currentFileIndex: Int,
        currentFileCount: Int,
        currentFileName: String,
        currentFileProgress: Int,
        currentFileBytesDownloaded: Long,
        currentFileTotalBytes: Long
    ) = updateState(modelKey) {
        // 取消/暂停后，迟到的 onProgress 回调不应把 Paused 复活成 Running
        val current = stateMap[modelKey]
        if (current !is DownloadState.Running) {
            current ?: DownloadState.Idle
        } else {
            DownloadState.Running(
                bytesDownloaded = bytes,
                totalBytes = total,
                speedBytesPerSec = speed,
                currentFileIndex = currentFileIndex,
                currentFileCount = currentFileCount,
                currentFileName = currentFileName,
                currentFileProgress = currentFileProgress,
                currentFileBytesDownloaded = currentFileBytesDownloaded,
                currentFileTotalBytes = currentFileTotalBytes
            )
        }
    }

    suspend fun cancelDownload(modelKey: ModelKey) = withContext(Dispatchers.IO) {
        stateMutex.withLock {
            val info = getModelInfo(modelKey) ?: return@withContext
            queuedKeys.remove(modelKey)
            if (modelKey == ModelKey.BUBBLE_POP) {
                com.moe.starflow.manga.engine.BubblePopMaskDetector.release()
            }  // 取消排队中的下载，避免当前完成后又被自动重启
            if (modelKey == ModelKey.ZH_SCRIPT_CC_GROUP) {
                com.moe.starflow.translate.cc.ChineseScriptConverter.clearCache()
            }
            for (fileInfo in info.files) {
                val partFile = File(targetFileFor(modelKey).parentFile, fileInfo.fileName + ".part")
                if (partFile.exists()) {
                    partFile.delete()
                    LogCollector.d(TAG, "Cancelled: deleted .part for ${fileInfo.fileName}")
                }
            }
            stateMap[modelKey] = DownloadState.Idle
            emitSnapshot()
        }
    }

    enum class DeleteResult {
        DELETED,
        ENGINE_IN_USE,
        FAILED,
    }

    suspend fun deleteDownload(modelKey: ModelKey): DeleteResult = withContext(Dispatchers.IO) {
        stateMutex.withLock {
            val info = getModelInfo(modelKey) ?: return@withContext DeleteResult.FAILED
            if (!releaseLoadedEngineForModel(modelKey)) {
                LogCollector.w(TAG, "引擎正在使用中，拒绝删除模型: $modelKey")
                return@withContext DeleteResult.ENGINE_IN_USE
            }
            queuedKeys.remove(modelKey)
            // ⚠️ 必须看 delete() 的返回值：删不掉（文件被占用 / 外部目录异常）却无条件写成 Idle，
            //    结果是「界面说没下载、磁盘上文件还在」—— 超分照样能用（`SrModelManager.isDownloaded`
            //    直接查文件），重进页面 `computeStateFromDisk` 又会把它翻回「已下载」，前后矛盾且零反馈。
            var failed = false
            for (fileInfo in info.files) {
                val target = File(targetFileFor(modelKey).parentFile, fileInfo.fileName)
                if (target.exists() && !target.delete()) failed = true
                val part = File(targetFileFor(modelKey).parentFile, fileInfo.fileName + ".part")
                if (part.exists() && !part.delete()) failed = true
                // ⚠️ 必须一并删掉重打标标记 `<file>.retagged`：它记的是**重打标后**的 MD5，
                //    留着的话下次下载完 verifyFile 会拿它校验刚下好的官方原件 → 判损坏 → 删 →
                //    重下 → 死循环；即便侥幸过了，ensureRetagged 也会以为文件已改好而跳过改写。
                com.moe.starflow.llamacpp.LlamaCppPaths.retagMarker(target).delete()
            }
            if (failed) {
                LogCollector.e(TAG, "删除模型文件失败（文件被占用或目录异常）: $modelKey")
            }
            // 状态取**磁盘真值**而不是无条件 Idle：真删干净才是 Idle，没删掉就仍是「未下载完整」可重试
            stateMap[modelKey] = computeStateFromDisk(modelKey)
            emitSnapshot()
            if (failed) DeleteResult.FAILED else DeleteResult.DELETED
        }
    }

    /**
     * 删除磁盘模型前释放对应内存单例（OCR 共享单例经 OcrLock.tryRunExclusive 保护，不与在途推理竞争）。
     * 返回 `false` 表示引擎正持有 OcrLock 正在推理，调用方应拒绝删除磁盘文件，避免磁盘与内存状态分裂。
     */
    private fun releaseLoadedEngineForModel(modelKey: ModelKey): Boolean {
        return when (modelKey) {
            ModelKey.BUBBLE_POP -> {
                com.moe.starflow.manga.engine.BubblePopMaskDetector.release()
                true
            }
            ModelKey.ZH_SCRIPT_CC_GROUP -> {
                com.moe.starflow.translate.cc.ChineseScriptConverter.clearCache()
                true
            }
            ModelKey.RT_DETR_V2 -> com.moe.starflow.manga.OcrLock.tryRunExclusive {
                com.moe.starflow.manga.engine.ComicBubbleDetector.release()
            }
            ModelKey.MANGA_OCR_GROUP -> com.moe.starflow.manga.OcrLock.tryRunExclusive {
                com.moe.starflow.manga.engine.MangaOcrRecognizer.release()
            }
            ModelKey.PP_OCR_V5_DET,
            ModelKey.PP_OCR_V5_REC_ZH,
            ModelKey.PP_OCR_V5_REC_EN,
            ModelKey.PP_OCR_V5_REC_KO,
            ModelKey.PP_OCR_V5_REC_RU -> com.moe.starflow.manga.OcrLock.tryRunExclusive {
                com.moe.starflow.manga.engine.PPOcrV5Engine.release()
            }
            ModelKey.PP_OCR_V6_MEDIUM_DET,
            ModelKey.PP_OCR_V6_MEDIUM_REC -> com.moe.starflow.manga.OcrLock.tryRunExclusive {
                com.moe.starflow.manga.engine.PPOcrV6Engine.release()
            }
            ModelKey.NLLB_GROUP -> {
                translationapi.nllbtranslation.NLLBSharedHolder.releaseAndAwaitForDelete()
                true
            }
            ModelKey.HY_MT2_GROUP,
            ModelKey.HY_MT2_Q4_KM -> {
                com.moe.starflow.llamacpp.LlamaCppSharedHolder.releaseIfNotCurrent(null)
                true
            }
            else -> {
                if (modelKey.name.startsWith("SR_")) {
                    com.moe.starflow.sr.SuperResolutionEngines.releaseSrModel()
                }
                true
            }
        }
    }

    /** Test-only: clear all state */
    fun clearAll() {
        stateMap.clear()
    }

    /**
     * Load model metadata from the bundled assets JSON.
     * Must be called after getInstance() and before any download.
     *
     * ⚠️ 保留 `suspend` 只是为了让既有调用方（`StarFlowApplication` 里在协程中调）不用改；
     * 函数体是**纯同步**的（读 assets + JSON 解析），所以 [ensureModelListLoaded] 可以同步调它。
     */
    suspend fun loadModelList() = loadModelListBlocking()

    private fun loadModelListBlocking() {
        val json = context.assets.open("models/downloadinfo.json")
            .bufferedReader().use { it.readText() }
        val root = org.json.JSONObject(json)
        val modelsArray = root.getJSONArray("models")
        val models = mutableListOf<ModelInfo>()
        for (i in 0 until modelsArray.length()) {
            val modelObj = modelsArray.getJSONObject(i)
            val keyStr = modelObj.optString("model_key", "")
            val modelKey = try {
                ModelKey.valueOf(keyStr)
            } catch (e: IllegalArgumentException) {
                LogCollector.w(TAG, "Unknown model_key: $keyStr, skip")
                continue
            }
            val browserUrl = modelObj.optString("browser_url", "")
            val filesArray = modelObj.getJSONArray("files")
            val files = mutableListOf<FileInfo>()
            for (j in 0 until filesArray.length()) {
                val fileObj = filesArray.getJSONObject(j)
                val fileName = fileObj.optString("file_name", "")
                if (fileName.isEmpty()) continue
                files.add(FileInfo(
                    fileName = fileName,
                    downloadUrl = fileObj.optString("download_url", ""),
                    fileSize = fileObj.optLong("file_size", 0L),
                    checksum = fileObj.optString("checksum", "")
                ))
            }
            models.add(ModelInfo(
                modelKey = modelKey,
                browserUrl = browserUrl,
                files = files,
                srFamily = modelObj.optString("family", "").ifEmpty { null },
                srScale = modelObj.optInt("scale", 0),
                srNoise = modelObj.optInt("noise", 0),
                srPrepad = modelObj.optInt("prepad", 0),
                // 默认 true（对齐 TachiyomiX 模型包的 fp16Arithmetic 默认）：缺字段 = 用 FP16 算术。
                // 只有在模型/机型上实测出画质问题才逐条写 false。
                srFp16Arithmetic = modelObj.optBoolean("fp16Arithmetic", true),
                srBlobIn = modelObj.optString("blobIn", ""),
                srBlobOut = modelObj.optString("blobOut", ""),
                srBgr = modelObj.optBoolean("bgr", false),
                srSyncGap = modelObj.optInt("syncGap", 3)
            ))
        }
        modelListCached.value = models
        LogCollector.d(TAG, "loadModelList: loaded ${models.size} models")
    }

    private suspend fun updateState(modelKey: ModelKey, transform: () -> DownloadState) {
        stateMutex.withLock {
            stateMap[modelKey] = transform()
            emitSnapshot()
        }
    }

    private fun emitSnapshot() {
        _snapshot.value = DownloadSnapshot(
            stateMap.toMap(),
            stateMap.filter { it.value is DownloadState.Running }.keys.toSet()
        )
    }

    private val queuedKeys = ConcurrentHashMap.newKeySet<ModelKey>()

    /**
     * 如果该 modelKey 当前不是 Running，将其加入待处理队列。
     * 返回 true 表示需要调用方启动下载；返回 false 表示已在下载中（已自动入队，当前完成后会再次启动）。
     */
    suspend fun enqueueDownload(modelKey: ModelKey): Boolean {
        stateMutex.withLock {
            val current = stateMap[modelKey]
            return if (current is DownloadState.Running) {
                queuedKeys.add(modelKey)
                false
            } else {
                true
            }
        }
    }

    fun dequeueNext(): ModelKey? {
        // 跳过已取消/已删除（Idle）的排队项，避免自动重启被取消的下载
        val iterator = queuedKeys.iterator()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (stateMap[key] is DownloadState.Idle) {
                iterator.remove()
                continue
            }
            iterator.remove()
            return key
        }
        return null
    }

    /**
     * Single-file models return the expected target file path.
     * Multi-file models return a sentinel path (Use fileName from FileInfo instead).
     */
    private fun targetFileFor(modelKey: ModelKey): File {
        val baseDir = baseDirFor(modelKey)
        if (!baseDir.exists()) baseDir.mkdirs()
        val firstName = getModelInfo(modelKey)?.files?.firstOrNull()?.fileName ?: "model.onnx"
        return File(baseDir, firstName)
    }

    private fun partFileFor(modelKey: ModelKey): File {
        val t = targetFileFor(modelKey)
        return File(t.parentFile, t.name + ".part")
    }

    private fun baseDirFor(modelKey: ModelKey): File = when (modelKey) {
        ModelKey.NLLB_GROUP -> File(context.getExternalFilesDir(null), "models")
        ModelKey.HY_MT2_GROUP -> File(context.getExternalFilesDir(null), "models")
        ModelKey.HY_MT2_Q4_KM -> File(context.getExternalFilesDir(null), "models")
        // 简繁替换表（纯文本词典，不是模型）：目录名与 CcPack 保持同源
        ModelKey.ZH_SCRIPT_CC_GROUP -> File(context.getExternalFilesDir(null), com.moe.starflow.translate.cc.CcPack.DIR)
        ModelKey.MANGA_OCR_GROUP -> File(context.getExternalFilesDir(null), "manga_ocr_download")
        ModelKey.BUBBLE_POP -> File(context.getExternalFilesDir(null), "bubblepop")
        ModelKey.RT_DETR_V2 -> File(context.getExternalFilesDir(null), "rt_detr")
        ModelKey.PP_OCR_V6_MEDIUM_DET, ModelKey.PP_OCR_V6_MEDIUM_REC ->
            File(context.getExternalFilesDir(null), "ppocrv6")
        ModelKey.PP_OCR_V5_DET, ModelKey.PP_OCR_V5_REC_ZH,
        ModelKey.PP_OCR_V5_REC_EN, ModelKey.PP_OCR_V5_REC_KO,
        ModelKey.PP_OCR_V5_REC_RU -> File(context.getExternalFilesDir(null), "ppocrv5")
        ModelKey.SR_REALCUGAN_SE, ModelKey.SR_REALCUGAN_PRO, ModelKey.SR_REALCUGAN_NOSE, ModelKey.SR_WAIFU2X_CUNET,
        ModelKey.SR_WAIFU2X_FAST, ModelKey.SR_REALESRGAN, ModelKey.SR_W2XEX_UNIVERSAL_FAST,
        ModelKey.SR_W2XEX_OMNI_MINI_V2, ModelKey.SR_W2XEX_PHOTO_SMALL, ModelKey.SR_SUDO_ULTRA_COMPACT,
        ModelKey.SR_SPAN_NOMOSUNI ->
            File(context.getExternalFilesDir(null), "sr")
        // 超分模型统一放一个目录；文件名自带族/档位前缀，不会重名
        // （⚠️ waifu2x 的 cunet 与 upconv_7 上游**同名**，清单里的 file_name 必须各自改名）
        // ⚠️ 5 族 13 档（upconv_7 有动漫/照片两套权重，各两档），别漏也别重复
        //（这里曾把 SR_W2X_UP7_PHOTO_M1 写了两次、看起来像"少了一档"）
    }

    /** 返回某模型的目标文件（未下载时为期望路径；仅用于已完整下载的模型）。 */
    fun targetFilePath(modelKey: ModelKey): File = targetFileFor(modelKey)

    companion object {
        private const val TAG = "ModelDownloadRepo"

        @Volatile
        private var INSTANCE: ModelDownloadRepository? = null

        fun getInstance(context: Context): ModelDownloadRepository =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: ModelDownloadRepository(context.applicationContext).also { INSTANCE = it }
            }
    }
}
