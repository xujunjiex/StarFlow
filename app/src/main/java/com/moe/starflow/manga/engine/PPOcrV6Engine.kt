package com.moe.starflow.manga.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.moe.starflow.manga.config.PPOcrDefault
import com.moe.starflow.manga.config.PPOcrPrefs
import com.moe.starflow.manga.types.OcrResult
import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.PPOcrTextLine
import com.moe.starflow.manga.types.RecResult
import com.moe.starflow.manga.types.VerticalFlow
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import java.io.File

// ============================================================================
// PP-OCRv6 OCR Engine
// ============================================================================

/**
 * PP-OCRv6 完整 OCR 引擎（det + rec）。
 *
 * 对齐 RapidOCR Python 实现：det → crop → rec → CTCLabelDecode。
 * 所有模型输入名均为 `x`。
 *
 * DET / 后处理 / 长条分片 / OCR / 文本行转换统一实现在 [PPOcrPipelineCore]；
 * 本对象只保留模型定位、会话/字典生命周期与诊断字段。
 */
object PPOcrV6Engine {

    private const val TAG = "PPOcrV6Engine"

    // -----------------------------------------------------------------------
    // Det 常量 (ch_ppocr_det/utils.py DetPreProcess + DBPostProcess)
    // -----------------------------------------------------------------------
    // 用户可调参数的"默认值"已迁到 PPOcrDefault（manga/PPOcrParams.kt）作为单一来源。
    // 这里保留 *_DEFAULT 常量仅用于字段初始化（冷启动 fallback），refreshParams() 会从 prefs 覆盖。
    private const val DET_LIMIT_SIDE_LEN = 1200      // 必须与 PPOcrDefault.LIMIT_SIDE_LEN 一致
    private const val DET_LIMIT_TYPE = "max"          // 必须与 PPOcrDefault.LIMIT_TYPE 一致
    private const val DET_THRESH = 0.3f               // was 0.1f
    private const val DET_BOX_THRESH_DEFAULT = PPOcrDefault.DET_BOX_THRESH_V6   // must match PPOcrDefault.DET_BOX_THRESH_V6
    private const val DET_UNCLIP_RATIO_DEFAULT = 1.6  // must match PPOcrDefault.DET_UNCLIP_RATIO
    private const val DET_MAX_CANDIDATES_DEFAULT = 500  // must match PPOcrDefault.V6_MAX_CANDIDATES

    // -----------------------------------------------------------------------
    // Rec 常量 (ch_ppocr_rec/main.py)
    // -----------------------------------------------------------------------
    private const val REC_BATCH_NUM = 6            // was 16

    // -----------------------------------------------------------------------
    // 全局常量
    // -----------------------------------------------------------------------
    private const val TEXT_SCORE_THRESH_DEFAULT = PPOcrDefault.TEXT_SCORE_THRESH   // must match PPOcrDefault.TEXT_SCORE_THRESH

    // -----------------------------------------------------------------------
    // 用户可调参数（从 SharedPreferences 动态读取）
    // -----------------------------------------------------------------------
    // All params, with ppocrv6_ prefix
    @Volatile private var detThresh = DET_THRESH
    @Volatile private var detBoxThresh = DET_BOX_THRESH_DEFAULT
    @Volatile private var detUnclipRatio = DET_UNCLIP_RATIO_DEFAULT.toDouble()  // note: double
    @Volatile private var limitSideLen = DET_LIMIT_SIDE_LEN
    @Volatile private var limitType = DET_LIMIT_TYPE
    @Volatile private var textScoreThresh = TEXT_SCORE_THRESH_DEFAULT
    @Volatile private var recBatchNum = REC_BATCH_NUM
    @Volatile private var largeBoxEnabled = false
    @Volatile private var largeBoxRatio = 0.6f  // 宽/高/面积占图片比例阈值

    // v6 新增可调参数（对齐 RapidOCR 官方参数表）
    // 参考: https://rapidai.github.io/RapidOCRDocs/latest/install_usage/rapidocr/parameters/
    @Volatile private var useDilation = true           // Det.use_dilation
    @Volatile private var scoreMode = "fast"           // Det.score_mode: "fast" | "slow"
    @Volatile private var maxCandidates = DET_MAX_CANDIDATES_DEFAULT  // Det.max_candidates (默认 500)
    // 注：Global.max_side_len / Global.min_side_len 已删除——官方 RapidOCR 没有这两个参数，
    // 之前 PPOcrV6Engine 凭空捏造导致极薄横屏框选级联放大 → OOM 闪退
    @Volatile private var minHeight = 30               // Global.min_height (px)
    @Volatile private var widthHeightRatio = -1f  // Global.width_height_ratio (-1 不启用，默认关闭)

    /**
     * 从 SharedPreferences 刷新可调参数。
     * 在每次 OCR 前调用，确保用户调整的滑块立即生效。
     */
    fun refreshParams(context: Context) {
        val prefs = CustomPreference.getInstance(context)
        PPOcrPrefs.ensureDefaultsMigrated(prefs)
        // 默认值单一来源见 PPOcrDefault；prefs key 见 PPOcrKey。改默认值时只动 PPOcrParams.kt。
        detThresh = PPOcrPrefs.detThreshV6(prefs)
        detBoxThresh = PPOcrPrefs.boxThreshV6(prefs)
        detUnclipRatio = PPOcrPrefs.unclipRatioV6(prefs).toDouble()
        limitSideLen = PPOcrPrefs.limitSideLenV6(prefs)
        limitType = PPOcrPrefs.limitTypeV6(prefs)
        textScoreThresh = PPOcrPrefs.textScoreV6(prefs)
        recBatchNum = PPOcrPrefs.recBatchNumV6(prefs)
        largeBoxEnabled = PPOcrPrefs.largeBoxEnabledV6(prefs)
        largeBoxRatio = PPOcrPrefs.largeBoxRatioV6(prefs)

        // v6 新增参数
        useDilation = PPOcrPrefs.useDilationV6(prefs)
        scoreMode = PPOcrPrefs.scoreModeV6(prefs)
        maxCandidates = PPOcrPrefs.maxCandidatesV6(prefs)
        minHeight = PPOcrPrefs.minHeightV6(prefs)
        widthHeightRatio = PPOcrPrefs.widthHeightRatioV6(prefs)
        // 竖排扫描/识别流向（Manga_Text_Direction）：影响 det 候选顺序 → 识别顺序 → 源文拼接顺序
        PPOcrDetGeometry.verticalScanFlowIsLr =
            VerticalFlow.fromPref(prefs.getString("Manga_Text_Direction", "0")) == VerticalFlow.LR
    }

    /** 当前参数快照；每次流水线入口调用前先 [refreshParams]。 */
    private fun currentPipelineConfig(): PPOcrPipelineConfig = PPOcrPipelineConfig(
        tag = TAG,
        detThresh = detThresh,
        boxThresh = detBoxThresh,
        unclipRatio = detUnclipRatio,
        maxCandidates = maxCandidates,
        limitSideLen = limitSideLen,
        limitType = limitType,
        textScoreThresh = textScoreThresh,
        largeBoxEnabled = largeBoxEnabled,
        largeBoxRatio = largeBoxRatio,
        useDilation = useDilation,
        scoreMode = scoreMode,
        minHeight = minHeight,
        widthHeightRatio = widthHeightRatio,
        logDetailedDetInput = true,
    )

    // -----------------------------------------------------------------------
    // ONNX 会话
    // -----------------------------------------------------------------------
    @Volatile private var ortEnv: OrtEnvironment? = null
    @Volatile private var detSession: OrtSession? = null
    @Volatile private var recSession: OrtSession? = null  // single session, not EnumMap

    // 字典：blank(0) + dict_chars + space(end)
    private var dictionary: List<String> = emptyList()

    @Volatile
    var isInitialized = false
        private set

    /** 当前已加载的完整模型指纹（tier + det/rec 文件大小与时间戳），覆盖切档、后补下载、删除与覆盖更新。 */
    @Volatile
    private var loadedFingerprint: String = ""

    @Volatile
    private var loadedRecStamp: String = ""

    private fun fileStamp(file: File): String =
        if (file.isFile && file.length() > 0L) "${file.length()}:${file.lastModified()}" else "absent"

    /**
     * 解析当前配置对应的实际模型指纹（含 pref 档位、det medium 与 rec medium 文件状态）。
     */
    fun resolveModelFingerprint(context: Context): String {
        val prefTier = CustomPreference.getInstance(context).getString("ppocrv6_tier", "small")
        val dir = PPOcrModelFiles.getV6ModelDir(context)
        val detStamp = if (prefTier == "medium") fileStamp(File(dir, "det_v6_medium.onnx")) else "small"
        val recStamp = if (prefTier == "medium") fileStamp(File(dir, "rec_v6_medium.onnx")) else "small"
        return "$prefTier|det=$detStamp|rec=$recStamp"
    }

    /** 解析当前配置下实际生效的 det 档位（向后兼容便捷方法）。 */
    fun resolveEffectiveTier(context: Context): String {
        val prefTier = CustomPreference.getInstance(context).getString("ppocrv6_tier", "small")
        if (prefTier == "medium") {
            val detFile = File(PPOcrModelFiles.getV6ModelDir(context), "det_v6_medium.onnx")
            if (detFile.isFile && detFile.length() > 0L) return "medium"
        }
        return "small"
    }

    /** 当前已初始化的档位或磁盘模型文件是否与当前配置不一致（切档/删改/补下模型后自动重载）。 */
    fun needsTierReload(context: Context): Boolean =
        isInitialized && loadedFingerprint != resolveModelFingerprint(context)

    /** 最近一次 det 的输入尺寸（原图→预处理后），用于调试面板显示 */
    @Volatile var lastRecInputCount: Int = 0
        private set
    @Volatile var lastDetSize: String = ""
        private set

    // rec 会话加载锁
    private val recLock = Any()

    // 初始化/释放锁
    private val lock = Any()

    // ========================================================================
    // 初始化 / 释放
    // ========================================================================

    /**
     * 初始化引擎：加载 det + cls ONNX 会话 + 字典。
     * rec 会话按需懒加载（首次调用 [getRecSession] 时）。
     */
    fun initialize(context: Context) {
        OcrExecution.checkCancellation()
        PpRecRecognizer.withMemoryGuard(context, TAG, "PP-OCRv6 initialization") {
            synchronized(lock) {
                val targetFp = resolveModelFingerprint(context)
                if (isInitialized) {
                    if (loadedFingerprint == targetFp) return
                    LogCollector.d(TAG, "PP-OCRv6 档位/文件变更 ($loadedFingerprint → $targetFp)，释放旧会话并重载...")
                    release()
                }
                try {
                    LogCollector.d(TAG, "开始初始化 PP-OCRv6 引擎 (fp=$targetFp)...")
                    ortEnv = OrtEnvironment.getEnvironment()
                    // det（tier 感知：medium 外部优先，small assets 兜底）
                    val detBytes = loadDetModelBytes(context)
                    detSession = OnnxUtils.createSessionOptions(
                        intraOpThreads = 4,
                        optLevel = OrtSession.SessionOptions.OptLevel.ALL_OPT,
                        memoryPattern = true,
                        cpuArena = true,
                    ).use { sessionOpts ->
                        ortEnv!!.createSession(detBytes, sessionOpts)
                    }

                    // 字典
                    loadDictionary(context)

                    loadedFingerprint = targetFp
                    isInitialized = true
                    com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.OCR_PPOCR_V6)
                    LogCollector.d(TAG, "PP-OCRv6 引擎初始化完成 (loadedDet=$loadedDetModel)")
                } catch (e: OutOfMemoryError) {
                    release()
                    throw e
                } catch (e: Exception) {
                    LogCollector.e(TAG, "PP-OCRv6 初始化失败", e)
                    release()
                    throw e
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Rec 会话（单模型，懒加载）
    // -----------------------------------------------------------------------
    private fun resolveRecStamp(context: Context): String {
        val prefTier = CustomPreference.getInstance(context).getString("ppocrv6_tier", "small")
        val recStamp = if (prefTier == "medium") {
            fileStamp(File(PPOcrModelFiles.getV6ModelDir(context), "rec_v6_medium.onnx"))
        } else "small"
        return "$prefTier:$recStamp"
    }

    private fun getRecSession(context: Context): OrtSession? {
        val targetRecStamp = resolveRecStamp(context)
        recSession?.let { if (loadedRecStamp == targetRecStamp) return it }
        synchronized(recLock) {
            recSession?.let {
                if (loadedRecStamp == targetRecStamp) return it
                LogCollector.d(TAG, "PP-OCRv6 rec 模型变更 ($loadedRecStamp → $targetRecStamp)，重载 rec 会话...")
                runCatching { it.close() }
                recSession = null
                loadedRecStamp = ""
            }
            return try {
                LogCollector.d(TAG, "懒加载 rec 模型 ($targetRecStamp)...")
                // Try medium first (external), fallback to small (assets)
                val bytes = loadRecModelBytes(context)
                val session = OnnxUtils.createSessionOptions(
                    intraOpThreads = 4,
                    optLevel = OrtSession.SessionOptions.OptLevel.ALL_OPT,
                    memoryPattern = true,
                    cpuArena = true,
                ).use { opts ->
                    ortEnv!!.createSession(bytes, opts)
                }
                recSession = session
                loadedRecStamp = targetRecStamp
                LogCollector.d(TAG, "rec 模型加载完成 ($loadedRecModel)")
                session
            } catch (e: Exception) {
                LogCollector.e(TAG, "rec 模型加载失败", e)
                throw e
            }
        }
    }

    /** Actual loaded artifact, independent of a preference changed while a session is alive. */
    @Volatile var loadedDetModel: String = "unloaded"
        private set
    @Volatile var loadedRecModel: String = "unloaded"
        private set

    private fun loadDetModelBytes(context: Context): ByteArray {
        val tier = CustomPreference.getInstance(context).getString("ppocrv6_tier", "small")
        if (tier == "medium") {
            val file = File(PPOcrModelFiles.getV6ModelDir(context), "det_v6_medium.onnx")
            if (file.exists() && file.length() > 0) {
                loadedDetModel = "det_v6_medium.onnx · medium · external"
                LogCollector.d(TAG, "从外部存储加载 det medium 模型")
                return file.readBytes()
            }
            LogCollector.w(TAG, "det medium 模型不存在，fallback 到 small")
        }
        loadedDetModel = "det_v6_small.onnx · small · assets"
        LogCollector.d(TAG, "从 assets 加载 det small 模型")
        return context.assets.open("ppocrv6/det_v6_small.onnx").use { it.readBytes() }
    }

    private fun loadRecModelBytes(context: Context): ByteArray {
        val tier = CustomPreference.getInstance(context).getString("ppocrv6_tier", "small")
        if (tier == "medium") {
            val file = File(PPOcrModelFiles.getV6ModelDir(context), "rec_v6_medium.onnx")
            if (file.exists() && file.length() > 0) {
                loadedRecModel = "rec_v6_medium.onnx · medium · external"
                LogCollector.d(TAG, "从外部存储加载 rec medium 模型")
                return file.readBytes()
            }
            LogCollector.w(TAG, "rec medium 模型不存在，fallback 到 small")
        }
        loadedRecModel = "rec_v6_small.onnx · small · assets"
        LogCollector.d(TAG, "从 assets 加载 rec small 模型")
        return context.assets.open("ppocrv6/rec_v6_small.onnx").use { it.readBytes() }
    }

    /**
     * 加载字典文件：blank(0) + dict_chars + space(end)
     */
    private fun loadDictionary(context: Context) {
        try {
            val lines = context.assets.open("ppocrv6/ppocrv6_dict.txt")
                .bufferedReader().readLines().filter { it.isNotEmpty() }
            val dict = mutableListOf<String>()
            dict.add("blank")
            dict.addAll(lines)
            dict.add(" ")
            dictionary = dict
            LogCollector.d(TAG, "字典: ${dict.size} 条")
        } catch (e: Exception) {
            LogCollector.e(TAG, "字典加载失败", e)
            dictionary = emptyList()
        }
    }

    /**
     * 释放所有资源
     */
    fun release() {
        synchronized(lock) {
            try {
                detSession?.close()
                recSession?.close()
            } catch (e: Exception) {
                LogCollector.e(TAG, "释放资源失败", e)
            } finally {
                detSession = null
                recSession = null
                ortEnv = null
                dictionary = emptyList()
                loadedDetModel = "unloaded"; loadedRecModel = "unloaded"
                loadedFingerprint = ""; loadedRecStamp = ""
                lastDetSize = ""; lastRecInputCount = 0
                isInitialized = false
                com.moe.starflow.model.ModelLifecycleManager.notifyUnloaded(com.moe.starflow.model.ModelSlotId.OCR_PPOCR_V6)
            }
        }
    }

    // ========================================================================
    // Rec (ch_ppocr_rec/main.py + CTCLabelDecode)
    // ========================================================================

    /** 用户设置是批量上限；实际批量按输出内存动态缩小。 */
    fun recognizeBatch(context: Context, imgList: List<Bitmap>): List<RecResult> = synchronized(lock) {
        com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.OCR_PPOCR_V6)
        PpRecRecognizer.withMemoryGuard(context, TAG) {
            if (imgList.isEmpty()) return@withMemoryGuard emptyList()
            val session = getRecSession(context) ?: return@withMemoryGuard imgList.map { RecResult("", 0f) }
            val started = System.currentTimeMillis()
            val result = PpRecRecognizer.recognize(ortEnv!!, session, imgList, dictionary, recBatchNum, TAG)
            LogCollector.d(TAG, "recognizeBatch: ${imgList.size} 张, 耗时 ${System.currentTimeMillis() - started}ms (model=$loadedRecModel)")
            result
        }
    }

    // ========================================================================
    // 主 pipeline（委托 PPOcrPipelineCore）
    // ========================================================================

    /**
     * 运行完整 OCR 流水线。
     *
     * @param bitmap 输入图片
     * @param useDet 是否使用检测（false 则全图识别）
     * @param mangaSizeFilter 漫画整页尺寸过滤快照；未传入时不启用，游戏 OCR 保持原行为
     * @param onDetection 捕获本次检测的候选明细；调试复用同一次推理，不额外检测。
     * @return OCR 结果
     */
    fun runOCR(
        context: Context,
        bitmap: Bitmap,
        useDet: Boolean = true,
        mangaSizeFilter: PpRegionSizeFilter.Config? = null,
        onDetection: ((PPOcrDebugDetResult) -> Unit)? = null
    ): OcrResult = PpRecRecognizer.withMemoryGuard(context, TAG) {
        if (!isInitialized) throw IllegalStateException("PPOcrV6Engine 未初始化")
        if (bitmap.isRecycled) throw IllegalArgumentException("Bitmap 已回收")
        com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.OCR_PPOCR_V6)

        refreshParams(context)
        PPOcrPipelineCore.runOCR(
            bitmap = bitmap,
            useDet = useDet,
            mangaSizeFilter = mangaSizeFilter,
            onDetection = onDetection,
            cfg = currentPipelineConfig(),
            ortEnvProvider = { ortEnv },
            detSessionProvider = { detSession },
            lock = lock,
            recognize = { imgs -> recognizeBatch(context, imgs) },
            onDetSize = { lastDetSize = it },
            onRecInputCount = { lastRecInputCount = it },
            detModelLabel = loadedDetModel,
        )
    }

    /**
     * 批量识别（直接委托 recognizeBatch，cls 已删除）。
     * 保留此方法以兼容调用方。
     */
    fun recognizeBatchWithCls(context: Context, imgList: List<Bitmap>): List<RecResult> {
        return recognizeBatch(context, imgList)
    }

    /** 将 OcrResult 转换为 TextLine 列表（score < 0.5 或空白文本已剔除）。 */
    fun ocrResultToTextLines(
        result: OcrResult,
        bitmapWidth: Int,
        bitmapHeight: Int
    ): List<PPOcrTextLine> = PPOcrPipelineCore.ocrResultToTextLines(result, bitmapWidth, bitmapHeight)

    /** 将 RecResult 列表 + 对应 Rect 列表转换为 TextLine 列表（增量渲染场景）。 */
    fun recResultsToTextLines(
        recResults: List<RecResult>,
        rects: List<Rect>,
        angles: List<Float> = emptyList(),
        centers: List<PointF> = emptyList(),
        originalGeometries: List<OriginalTextGeometry?> = emptyList()
    ): List<PPOcrTextLine> = PPOcrPipelineCore.recResultsToTextLines(
        recResults, rects, angles, centers, originalGeometries, currentPipelineConfig()
    )

    /**
     * 公开检测方法：返回原始坐标系的 box 数组。
     * 用于增量渲染场景的 det 阶段。
     */
    fun runDetForBoxes(
        context: Context, bitmap: Bitmap, mangaSizeFilter: PpRegionSizeFilter.Config? = null,
        captureRoster: ((List<FloatArray>)->Unit)? = null
    ): List<FloatArray> = PpRecRecognizer.withMemoryGuard(context, TAG) {
        if (!isInitialized) throw IllegalStateException("PPOcrV6Engine 未初始化")
        refreshParams(context)
        PPOcrPipelineCore.runDetForBoxes(
            bitmap = bitmap,
            mangaSizeFilter = mangaSizeFilter,
            captureRoster = captureRoster,
            cfg = currentPipelineConfig(),
            ortEnvProvider = { ortEnv },
            detSessionProvider = { detSession },
            lock = lock,
            onDetSize = { lastDetSize = it },
            detModelLabel = loadedDetModel,
        )
    }

    /**
     * 调试用检测：返回保留和被丢弃的选区。
     * 丢弃原因：score<box_thresh、尺寸过小、unclip过小
     */
    fun runDetForDebug(
        context: Context, bitmap: Bitmap, mangaSizeFilter: PpRegionSizeFilter.Config? = null
    ): PPOcrDebugDetResult = PpRecRecognizer.withMemoryGuard(context, TAG) {
        if (!isInitialized) throw IllegalStateException("PPOcrV6Engine 未初始化")
        refreshParams(context)
        PPOcrPipelineCore.runDetForDebug(
            bitmap = bitmap,
            mangaSizeFilter = mangaSizeFilter,
            cfg = currentPipelineConfig(),
            ortEnvProvider = { ortEnv },
            detSessionProvider = { detSession },
            lock = lock,
            onDetSize = { lastDetSize = it },
            detModelLabel = loadedDetModel,
        )
    }

    /**
     * 公开 boxToQuadPoints：将 8 元素 box 数组转为 4 点。
     */
    fun boxToQuadPointsPublic(box: FloatArray): Array<PointF> = PPOcrPipelineCore.boxToQuadPoints(box)

    // ------------------------------------------------------------------------
    // 反射兼容：PpWholePageDetectionTest 直接调用私有后处理。
    // ------------------------------------------------------------------------

    private fun postprocessDet(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        origH: Int,
        origW: Int
    ): PPOcrDetGeometry.BoxScoreResult =
        PPOcrPipelineCore.postprocessDet(pred, predH, predW, origH, origW, currentPipelineConfig())

    private fun postprocessDetDebug(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        origH: Int,
        origW: Int
    ): PPOcrDebugDetResult =
        PPOcrPipelineCore.postprocessDetDebug(pred, predH, predW, origH, origW, currentPipelineConfig())
}
