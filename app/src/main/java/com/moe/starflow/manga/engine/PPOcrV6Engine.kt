package com.moe.starflow.manga.engine
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*
import com.moe.starflow.manga.state.*
import com.moe.starflow.manga.render.*
import com.moe.starflow.manga.merge.*
import com.moe.starflow.manga.*

import com.moe.starflow.manga.types.*
import com.moe.starflow.manga.config.*
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import com.moe.starflow.R
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.GeometryFactory
import org.locationtech.jts.operation.buffer.BufferOp
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

// det 后处理共享类型（提取到 PPOcrDetGeometry，保留内部引用简洁）

// Data classes reused from PPOcrV5Engine.kt (same package)
// ============================================================================
// PP-OCRv6 OCR Engine
// ============================================================================

/**
 * PP-OCRv6 完整 OCR 引擎（det + cls + rec）。
 *
 * 对齐 RapidOCR Python 实现：det → crop → cls → rec → CTCLabelDecode。
 * 所有模型输入名均为 `x`。
 */
object PPOcrV6Engine {

    private const val TAG = "PPOcrV6Engine"

    // det 后处理共享类型（4c-3 提取到 PPOcrDetGeometry）

    // -----------------------------------------------------------------------
    // Det 常量 (ch_ppocr_det/utils.py DetPreProcess + DBPostProcess)
    // -----------------------------------------------------------------------
    // 用户可调参数的"默认值"已迁到 PPOcrDefault（manga/PPOcrParams.kt）作为单一来源。
    // 这里保留 *_DEFAULT 常量仅用于字段初始化（冷启动 fallback），refreshParams() 会从 prefs 覆盖。
    private const val DET_LIMIT_SIDE_LEN = 1200      // 必须与 PPOcrDefault.LIMIT_SIDE_LEN 一致
    private const val DET_LIMIT_TYPE = "max"          // 必须与 PPOcrDefault.LIMIT_TYPE 一致
    private val DET_MEAN = floatArrayOf(0.5f, 0.5f, 0.5f)  // same
    private val DET_STD = floatArrayOf(0.5f, 0.5f, 0.5f)   // same
    private const val DET_THRESH = 0.3f               // was 0.1f
    private const val DET_BOX_THRESH_DEFAULT = PPOcrDefault.DET_BOX_THRESH_V6   // must match PPOcrDefault.DET_BOX_THRESH_V6
    private const val DET_UNCLIP_RATIO_DEFAULT = 1.6  // must match PPOcrDefault.DET_UNCLIP_RATIO
    private const val DET_MAX_CANDIDATES_DEFAULT = 500  // must match PPOcrDefault.V6_MAX_CANDIDATES
    private const val DET_MIN_SIZE = 3                 // same

    // cls removed — direction classification is no longer used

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

                    // cls removed — direction classification is no longer used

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
    // DetPreProcess (ch_ppocr_det/utils.py)
    // ========================================================================

    /**
     * 检测预处理。
     * 返回 (FloatArray CHW, resizedH, resizedW)。
     */
    private fun preprocessDet(bitmap: Bitmap): Triple<FloatArray, Int, Int> {
        val srcH = bitmap.height
        val srcW = bitmap.width

        // 1. 计算缩放 — 对齐官方 RapidOCR DetPreProcess.resize()
        // 官方只有 limit_side_len + limit_type，没有 Global.max_side_len / min_side_len
        // 之前版本 PPOcrV6Engine 凭空捏造了这两步导致极薄横屏框选级联放大 → OOM 闪退
        var resizeH = srcH
        var resizeW = srcW

        val sideLen = limitSideLen

        val ratio: Float
        if (limitType == "min") {
            val minSide = min(resizeH, resizeW).toFloat()
            if (minSide < sideLen) {
                ratio = sideLen / minSide
                resizeH = (resizeH * ratio).roundToInt()
                resizeW = (resizeW * ratio).roundToInt()
            } else {
                val maxSide = max(resizeH, resizeW).toFloat()
                if (maxSide > sideLen) {
                    ratio = sideLen / maxSide
                    resizeH = (resizeH * ratio).roundToInt()
                    resizeW = (resizeW * ratio).roundToInt()
                }
            }
        } else {
            val maxSide = max(resizeH, resizeW).toFloat()
            if (maxSide > sideLen) {
                ratio = sideLen / maxSide
                resizeH = (resizeH * ratio).roundToInt()
                resizeW = (resizeW * ratio).roundToInt()
            }
        }

        // 2. 对齐 32 的倍数
        // ⚠️ 必须走 PPOcrDetGeometry.alignTo32（**四舍五入**，对齐官方 RapidOCR）。
        // 曾写成 `(resizeH / 32) * 32`（整数截断）→ 两轴各自最多白扔 31px →
        // 小尺寸裁剪被**压扁**（94x258 变 64x256，横 −32%），竖排小字认不出、
        // det 框数暴涨。见 alignTo32 的文档。
        resizeH = PPOcrDetGeometry.alignTo32(resizeH)
        resizeW = PPOcrDetGeometry.alignTo32(resizeW)

        // 2a. 安全保护：防止极薄横屏框选（如 2400x20）触发 min_side 缩放产生极端尺寸
        // 案例：min_side=20 → ratio=1.5 → resizeW=3529 → limit_side 阶段再 ratio=24.5 → 86,558x736
        // FloatArray(3*736*86558) ≈ 190M floats ≈ 760 MB → OOM
        // All DET paths share the configured 2048 long-side ceiling, including min-side expansion.
        val absoluteMax = PPOcrDefault.LIMIT_SIDE_MAX
        if (resizeW > absoluteMax || resizeH > absoluteMax) {
            val capRatio = absoluteMax.toFloat() / max(resizeW, resizeH)
            resizeH = (resizeH * capRatio).roundToInt()
            resizeW = (resizeW * capRatio).roundToInt()
            // 重新对齐 32
            resizeH = PPOcrDetGeometry.alignTo32(resizeH)
            resizeW = PPOcrDetGeometry.alignTo32(resizeW)
            LogCollector.w(TAG, "!!! det 尺寸超限已截断到 ${resizeW}x${resizeH}（原图 ${bitmap.width}x${bitmap.height}）")
        }

        // 3. Resize
        val resized = Bitmap.createScaledBitmap(bitmap, resizeW, resizeH, true)

        // 4. 提取像素
        val pixels = IntArray(resizeH * resizeW)
        resized.getPixels(pixels, 0, resizeW, 0, 0, resizeW, resizeH)
        if (resized !== bitmap) resized.recycle()

        // 5. HWC→CHW, normalize = (pixel/255 - mean) / std
        val floatArr = FloatArray(3 * resizeH * resizeW)
        for (c in 0 until 3) {
            for (i in 0 until (resizeH * resizeW)) {
                val pixel = pixels[i]
                val v = when (c) {
                    0 -> (pixel shr 16 and 0xFF) / 255.0f // R
                    1 -> (pixel shr 8 and 0xFF) / 255.0f  // G
                    2 -> (pixel and 0xFF) / 255.0f         // B
                    else -> 0f
                }
                floatArr[c * resizeH * resizeW + i] = (v - DET_MEAN[c]) / DET_STD[c]
            }
        }

        return Triple(floatArr, resizeH, resizeW)
    }

    // ========================================================================
    // DBPostProcess (ch_ppocr_det/utils.py)
    // ========================================================================

    /**
     * 检测后处理：pred → bounding boxes（原图坐标）。
     */
    private fun postprocessDet(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        srcH: Int,
        srcW: Int
    ): PPOcrDetGeometry.BoxScoreResult =
        postprocessDetInternal(pred, predH, predW, srcH, srcW, applyLargeBox = largeBoxEnabled)

    private fun postprocessDetInternal(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        srcH: Int,
        srcW: Int,
        applyLargeBox: Boolean,
    ): PPOcrDetGeometry.BoxScoreResult {
        // 1. 阈值化（纯 ByteArray，零 Bitmap 分配与 JNI setPixel）
        val total = predH * predW
        val rawMask = ByteArray(total)
        val thresh = detThresh
        for (i in 0 until total) {
            if (pred[i] > thresh) rawMask[i] = 1
        }

        // use_dilation: 形态学膨胀处理（对应 RapidOCR Det.use_dilation）
        val finalMask = if (useDilation) dilateMaskBytes(rawMask, predW, predH) else rawMask

        // 2. BFS 连通域
        val contours = PPOcrDetGeometry.findContours(finalMask, predW, predH, DET_MIN_SIZE)

        if (contours.isEmpty()) return PPOcrDetGeometry.BoxScoreResult(emptyList(), emptyList())

        // 3. 限制候选数量 — 使用可调字段
        val limitedContours = if (contours.size > maxCandidates) {
            contours.sortedByDescending { it.size }.take(maxCandidates)
        } else {
            contours
        }

        // 4. 处理每个连通域
        val boxes = mutableListOf<FloatArray>()
        val scores = mutableListOf<Float>()

        for (contour in limitedContours) {
            // getMiniBoxes
            val (boxPoints, _, _, w, h) = PPOcrDetGeometry.getMiniBoxes(contour)
            if (boxPoints == null) continue
            if (w < DET_MIN_SIZE || h < DET_MIN_SIZE) continue

            // 概率评分 — 使用可调字段 score_mode
            val boxCoords = boxPoints.map { Coordinate(it.x.toDouble(), it.y.toDouble()) }
            val score = if (scoreMode == "slow") {
                GeometryUtils.boxScoreSlow(pred, predW, predH, boxCoords)
            } else {
                GeometryUtils.boxScoreFast(pred, predW, predH, boxCoords)
            }

            // box_thresh 过滤：低于阈值的候选框直接跳过
            if (score < detBoxThresh) continue

            // unclip
            val unclipBoxes = PPOcrDetGeometry.unclip(boxPoints, detUnclipRatio)
            for (ub in unclipBoxes) {
                val (expPts, _, _, ew, eh) = PPOcrDetGeometry.getMiniBoxes(ub.map { Point(it.x.roundToInt(), it.y.roundToInt()) })
                if (expPts == null) continue
                if (ew < DET_MIN_SIZE + 2 || eh < DET_MIN_SIZE + 2) continue

                val pts = expPts.map { PointF(it.x.toFloat(), it.y.toFloat()) }.toTypedArray()
                val mapped = mapBoxToOriginal(pts, predH.toFloat(), predW.toFloat(), srcH, srcW)
                boxes.add(mapped)
                scores.add(score)
            }
        }

        // 5. 过滤 + 按阅读顺序重排（竖排列序随 Manga_Text_Direction；横排恒左→右）
        val filtered = PPOcrDetGeometry.filterDetRes(
            boxes, scores, srcH, srcW, DET_MIN_SIZE, applyLargeBox, largeBoxRatio
        )
        return PPOcrDetGeometry.sortDetCandidates(
            filtered.boxes, filtered.scores, PPOcrDetGeometry.verticalScanFlowIsLr
        )
    }


    /**
     * 调试用检测结果：包含保留和被丢弃的选区
     */
    data class DebugDetResult(
        val keptBoxes: List<FloatArray>,
        val keptScores: List<Float>,
        val discardedBoxes: List<FloatArray>,
        val discardedScores: List<Float>,
        val discardedReasons: List<String>,
        /** Same DET run before REC/page-size filtering; debug proposals are separate. */
        val sourceMembers: List<FloatArray> = keptBoxes
    )

    /**
     * 过滤检测结果：裁剪到图像范围 + 最小尺寸检查
     */

    // -----------------------------------------------------------------------
    // findContours: BFS 连通域 (对应 cv2.findContours)
    // -----------------------------------------------------------------------


    // -----------------------------------------------------------------------
    // getMiniBoxes: 凸包 + 最小外接矩形
    // -----------------------------------------------------------------------



    // -----------------------------------------------------------------------
    // orderPointsClockwise: 排序四角点 → TL, TR, BR, BL
    // -----------------------------------------------------------------------


    // -----------------------------------------------------------------------
    // unclip: Vatti unclip (JTS BufferOp)
    // -----------------------------------------------------------------------




    // ========================================================================
    // getRotateCropImage (utils/process_img.py)
    // ========================================================================

    /**
     * 透视裁剪 + 自动旋转竖排文字。
     *
     * @param bitmap 原图
     * @param points 4 个顶点 [TL, TR, BR, BL]（原图坐标）
     * @return 裁剪后的正向文字图片
     */

    // cls removed — direction classification code deleted; use recognizeBatch directly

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
    // 主 pipeline
    // ========================================================================

    /**
     * 运行完整 OCR 流水线。
     *
     * @param bitmap 输入图片
     * @param recLang 识别语言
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
        onDetection: ((DebugDetResult) -> Unit)? = null
    ): OcrResult = PpRecRecognizer.withMemoryGuard(context, TAG) {
        if (!isInitialized) throw IllegalStateException("PPOcrV6Engine 未初始化")
        if (bitmap.isRecycled) throw IllegalArgumentException("Bitmap 已回收")
        com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.OCR_PPOCR_V6)

        refreshParams(context)
        val t0 = System.currentTimeMillis()

        // min_height + width_height_ratio 预检查
        // 对应 RapidOCR Global.min_height + Global.width_height_ratio：
        // 低于最小高度 + 宽高比过大时跳过检测，直接全图识别（单行文本加速）
        // width_height_ratio = -1 时不启用此过滤
        val effectiveUseDet = if (!useDet) {
            false
        } else if (minHeight > 0 && bitmap.height < minHeight
            && (widthHeightRatio < 0 || bitmap.width.toFloat() / bitmap.height > widthHeightRatio)
        ) {
            LogCollector.d(TAG, "跳过检测: h=${bitmap.height}<${minHeight}, whRatio=${"%.1f".format(bitmap.width.toFloat() / bitmap.height)}>${widthHeightRatio}")
            false
        } else {
            true
        }

        // 1. Det. This request's unfiltered roster is independent of REC output filtering.
        var detectedMembers=emptyList<FloatArray>()
        val (boxes, detTime) = if (effectiveUseDet && detSession != null) {
            val dt = System.currentTimeMillis()
            val det = PpRegionSizeFilter.filterPage(runDet(bitmap) { debug ->
                detectedMembers=debug.sourceMembers
                val selection = PpRegionSizeFilter.selectPage(debug.keptBoxes, mangaSizeFilter, TAG)
                onDetection?.invoke(debug.copy(
                    keptBoxes = selection.keptIndices.map { debug.keptBoxes[it] },
                    keptScores = selection.keptIndices.map { debug.keptScores[it] },
                    discardedBoxes = debug.discardedBoxes + selection.discarded.map { debug.keptBoxes[it.index] },
                    discardedScores = debug.discardedScores + selection.discarded.map { debug.keptScores[it.index] },
                    discardedReasons = debug.discardedReasons + selection.discarded.map { selection.reasonText(it) }
                ))
            }, mangaSizeFilter, TAG)
            Pair(det, System.currentTimeMillis() - dt)
        } else {
            onDetection?.invoke(DebugDetResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()))
            // 无检测：全图作为一个 box
            Pair(listOf(floatArrayOf(
                0f, 0f,
                (bitmap.width - 1).toFloat(), 0f,
                (bitmap.width - 1).toFloat(), (bitmap.height - 1).toFloat(),
                0f, (bitmap.height - 1).toFloat()
            )), 0L)
        }

        // 2. Crop + Cls + Rec
        val clsTime: Long
        val recTime: Long
        val allTexts = MutableList(boxes.size) { "" }
        val allScores = MutableList(boxes.size) { 0f }

        // 2a. 裁剪
        val cropT0 = System.currentTimeMillis()
        val cropResults = mutableListOf<Triple<Bitmap, FloatArray, Int>>() // crop, box, originalIndex

        try {
            for ((idx, box) in boxes.withIndex()) {
                val pts = boxToQuadPoints(box)
                try {
                    val crop = PPOcrDetGeometry.getRotateCropImage(bitmap, pts)
                    cropResults.add(Triple(crop, box, idx))
                } catch (e: Exception) {
                    LogCollector.w(TAG, "裁剪失败 box[$idx]: ${e.message}")
                }
            }
        } catch (e: OutOfMemoryError) {
            cropResults.forEach { (crop, _, _) -> if (!crop.isRecycled) crop.recycle() }
            throw e
        }
        val cropTime = System.currentTimeMillis() - cropT0

        // 2b. Cls removed — direction classification is no longer used
        clsTime = 0L

        // 2c. Rec
        lastRecInputCount = cropResults.size
        val recT0 = System.currentTimeMillis()
        if (cropResults.isNotEmpty()) {
            val recResults = try {
                recognizeBatch(context, cropResults.map { it.first })
            } finally {
                cropResults.forEach { (crop, _, _) -> if (!crop.isRecycled) crop.recycle() }
            }
            for (i in cropResults.indices) {
                if (i < recResults.size) {
                    val sourceIndex=cropResults[i].third
                    allTexts[sourceIndex]=recResults[i].text
                    allScores[sourceIndex]=recResults[i].score
                }
            }
        }
        recTime = System.currentTimeMillis() - recT0

        // 3. 过滤低置信度
        val filtered = filterByTextScore(boxes, allTexts, allScores)

        // 调试：记录识别阶段丢弃的选区
        val recDebug = DebugRecResult(
            keptBoxes = filtered.boxes,
            keptTexts = filtered.texts,
            keptScores = filtered.scores,
            discardedBoxes = filtered.discardedBoxes,
            discardedTexts = filtered.discardedTexts,
            discardedScores = filtered.discardedScores
        )


        val totalTime = System.currentTimeMillis() - t0
        val elapseList = listOf(
            detTime / 1000f,
            cropTime / 1000f,
            clsTime / 1000f,
            recTime / 1000f,
            totalTime / 1000f
        )

        LogCollector.d(TAG, "runOCR: det=${boxes.size}(${detTime}ms), crop=${cropTime}ms, " +
                "cls=${clsTime}ms, rec=${allTexts.size}(${recTime}ms), total=${totalTime}ms")

        return OcrResult(
            boxes = filtered.boxes,
            texts = filtered.texts,
            scores = filtered.scores,
            elapseList = elapseList,
            recDebug = recDebug,
            originalGeometries = com.moe.starflow.manga.types.captureOriginalGeometry(
                bitmap.width,bitmap.height,detectedMembers,filtered.boxes)
        )
    }

    /**
     * 批量识别（直接委托 recognizeBatch，cls 已删除）。
     * 保留此方法以兼容调用方。
     */
    fun recognizeBatchWithCls(context: Context, imgList: List<Bitmap>): List<RecResult> {
        return recognizeBatch(context, imgList)
    }

    /**
     * 将 OcrResult 转换为 TextLine 列表。
     * 统一 OcrResult → TextLineMerger 输入的转换逻辑。
     *
     * @param result OCR 结果
     * @param bitmapWidth 原图宽度（用于 Rect 裁剪）
     * @param bitmapHeight 原图高度（用于 Rect 裁剪）
     * @return 过滤后的 TextLine 列表（score < 0.5 或空白文本已剔除）
     */
    fun ocrResultToTextLines(
        result: OcrResult,
        bitmapWidth: Int,
        bitmapHeight: Int
    ): List<PPOcrTextLine> {
        return result.texts.indices.mapNotNull { i ->
            val text = result.texts[i]
            if (text.isBlank() || result.scores[i] < 0.5f) return@mapNotNull null
            val box = result.boxes.getOrNull(i) ?: return@mapNotNull null
            if (box.size < 8) return@mapNotNull null
            // 4 顶点：TL, TR, BR, BL
            val tl = android.graphics.PointF(box[0], box[1])
            val tr = android.graphics.PointF(box[2], box[3])
            val br = android.graphics.PointF(box[4], box[5])
            val bl = android.graphics.PointF(box[6], box[7])
            val quadPoints = arrayOf(tl, tr, br, bl)

            // 顶部边向量与真实长度
            val topDx = tr.x - tl.x
            val topDy = tr.y - tl.y
            val topLen = sqrt((topDx * topDx + topDy * topDy).toDouble()).toFloat()
            // 左侧边向量与真实长度
            val leftDx = bl.x - tl.x
            val leftDy = bl.y - tl.y
            val leftLen = sqrt((leftDx * leftDx + leftDy * leftDy).toDouble()).toFloat()

            // 倾斜角（度）：顶部边与水平线夹角
            var angle = atan2(topDy, topDx) * 180f / Math.PI.toFloat()
            // ±3° 阈值：轻微倾斜归零（AA 文字角度一致便于合并判断）
            if (abs(angle) <= 3f) angle = 0f

            // 方向判断：用真实边长，左高 > 顶宽 * 1.5 才视为竖排
            val isVertical = leftLen > topLen * 1.5f

            // AABB 包围盒
            var xMin = Float.MAX_VALUE; var yMin = Float.MAX_VALUE
            var xMax = Float.MIN_VALUE; var yMax = Float.MIN_VALUE
            for (k in box.indices step 2) {
                if (box[k] < xMin) xMin = box[k]
                if (box[k] > xMax) xMax = box[k]
            }
            for (k in 1 until box.size step 2) {
                if (box[k] < yMin) yMin = box[k]
                if (box[k] > yMax) yMax = box[k]
            }
            val rect = Rect(
                xMin.toInt().coerceAtLeast(0), yMin.toInt().coerceAtLeast(0),
                xMax.toInt().coerceAtMost(bitmapWidth - 1), yMax.toInt().coerceAtMost(bitmapHeight - 1)
            )
            // 用 QuadBox 真实边长计算 fontSize，不用 AABB（倾斜时 AABB 会放大）
            // 横排：文字高度 = leftLen；竖排：文字宽度 = topLen
            val fontSize = if (isVertical) topLen else leftLen
            val center = android.graphics.PointF(rect.exactCenterX(), rect.exactCenterY())
            PPOcrTextLine(
                rect = rect, text = text, fontSize = fontSize,
                isVertical = isVertical, score = result.scores[i],
                angle = angle, quadPoints = quadPoints, center = center,
                originalGeometry = result.originalGeometries.getOrNull(i)
            )
        }
    }

    /**
     * 将 RecResult 列表 + 对应 Rect 列表转换为 TextLine 列表。
     * 用于增量渲染场景（先 det 裁剪，再 rec 识别）。
     *
     * @param recResults 识别结果列表
     * @param rects 对应的原图位置列表
     * @return 过滤后的 TextLine 列表
     */
    fun recResultsToTextLines(
        recResults: List<RecResult>,
        rects: List<Rect>,
        angles: List<Float> = emptyList(),
        centers: List<android.graphics.PointF> = emptyList(),
        originalGeometries: List<OriginalTextGeometry?> = emptyList()
    ): List<PPOcrTextLine> {
        val mergedInput = mutableListOf<PPOcrTextLine>()
        for (i in recResults.indices) {
            val r = recResults[i]
            if (r.text.isNotBlank() && r.score >= textScoreThresh && i < rects.size) {
                val rect = rects[i]
                val angle = angles.getOrElse(i) { 0f }
                val center = centers.getOrElse(i) { android.graphics.PointF(rect.exactCenterX(), rect.exactCenterY()) }
                val origGeom = originalGeometries.getOrNull(i)
                // 优先直接复用 DET 原始 4 顶点多边形，避免对已膨大的 AABB 二次旋转放大（倾斜竖列合并与振假名归附口径与整页完全一致）
                val exactMember = origGeom?.members?.singleOrNull()?.takeIf { it.isReliable && it.points.size == 8 }
                val quadPoints = if (exactMember != null) {
                    val p = exactMember.points
                    arrayOf(
                        android.graphics.PointF(p[0], p[1]),
                        android.graphics.PointF(p[2], p[3]),
                        android.graphics.PointF(p[4], p[5]),
                        android.graphics.PointF(p[6], p[7]),
                    )
                } else {
                    aabbToTiltedQuad(rect, angle, center)
                }
                val (isVertical, fontSize) = if (exactMember != null) {
                    val q = QuadBox(quadPoints, text = r.text, prob = r.score)
                    q.isVertical to q.fontSize
                } else {
                    val rad = Math.toRadians(angle.toDouble())
                    val w = rect.width().toFloat()
                    val h = rect.height().toFloat()
                    val realW = kotlin.math.abs(w * kotlin.math.cos(rad).toFloat() - h * kotlin.math.sin(rad).toFloat())
                    val realH = kotlin.math.abs(w * kotlin.math.sin(rad).toFloat() + h * kotlin.math.cos(rad).toFloat())
                    val vert = realH > realW * 1.5f
                    vert to (if (vert) realW else realH)
                }
                mergedInput.add(PPOcrTextLine(
                    rect = rect, text = r.text, fontSize = fontSize,
                    isVertical = isVertical, score = r.score,
                    angle = angle, quadPoints = quadPoints, center = center,
                    originalGeometry = origGeom
                ))
            }
        }
        return mergedInput
    }

    /**
     * 增量路径：从 AABB + angle 反推虚拟 quad 4 顶点。
     * 中心点固定不动，按 angle 旋转 AABB 4 角。
     */
    private fun aabbToTiltedQuad(
        rect: Rect,
        angleDeg: Float,
        center: android.graphics.PointF
    ): Array<android.graphics.PointF> {
        val rad = Math.toRadians(angleDeg.toDouble())
        val cosA = kotlin.math.cos(rad).toFloat()
        val sinA = kotlin.math.sin(rad).toFloat()
        val l = rect.left.toFloat()
        val t = rect.top.toFloat()
        val r = rect.right.toFloat()
        val b = rect.bottom.toFloat()
        val cx = center.x
        val cy = center.y
        fun rot(x: Float, y: Float): android.graphics.PointF {
            val dx = x - cx
            val dy = y - cy
            return android.graphics.PointF(cx + dx * cosA - dy * sinA, cy + dx * sinA + dy * cosA)
        }
        return arrayOf(rot(l, t), rot(r, t), rot(r, b), rot(l, b))
    }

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
        val boxes = PpRegionSizeFilter.filterPage(runDet(bitmap,captureRoster?.let { capture ->
            { debug -> capture(debug.sourceMembers) }
        }), mangaSizeFilter, TAG)
        LogCollector.d(TAG, "runDetForBoxes: ${boxes.size} 个文字行")
        return boxes
    }

    /**
     * 调试用检测：返回保留和被丢弃的选区。
     * 丢弃原因：score<box_thresh、尺寸过小、unclip过小
     */
    fun runDetForDebug(
        context: Context, bitmap: Bitmap, mangaSizeFilter: PpRegionSizeFilter.Config? = null
    ): DebugDetResult = PpRecRecognizer.withMemoryGuard(context, TAG) {
        if (!isInitialized) throw IllegalStateException("PPOcrV6Engine 未初始化")
        refreshParams(context)

        // min_height + width_height_ratio 预检查
        if (minHeight > 0 && bitmap.height < minHeight
            && (widthHeightRatio < 0 || bitmap.width.toFloat() / bitmap.height > widthHeightRatio)
        ) {
            return DebugDetResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }

        var captured: DebugDetResult? = null
        runDet(bitmap) { debug -> captured = debug }
        val debug = captured ?: DebugDetResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        val selection = PpRegionSizeFilter.selectPage(debug.keptBoxes, mangaSizeFilter, TAG)
        return debug.copy(
            keptBoxes = selection.keptIndices.map { debug.keptBoxes[it] },
            keptScores = selection.keptIndices.map { debug.keptScores[it] },
            discardedBoxes = debug.discardedBoxes + selection.discarded.map { debug.keptBoxes[it.index] },
            discardedScores = debug.discardedScores + selection.discarded.map { debug.keptScores[it.index] },
            discardedReasons = debug.discardedReasons + selection.discarded.map { selection.reasonText(it) }
        )
    }

    /**
     * 调试版后处理：用更低阈值捕获弱检测区域，同时返回被丢弃的候选框
     */
    private fun postprocessDetDebug(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        srcH: Int,
        srcW: Int
    ): DebugDetResult =
        postprocessDetDebugInternal(pred, predH, predW, srcH, srcW, applyLargeBox = largeBoxEnabled)

    private fun postprocessDetDebugInternal(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        srcH: Int,
        srcW: Int,
        applyLargeBox: Boolean,
    ): DebugDetResult {
        // 1. 与正常检测使用同一可调阈值（纯 ByteArray，零 Bitmap/JNI 拷贝）
        val total = predH * predW
        val rawMask = ByteArray(total)
        val thresh = detThresh
        for (i in 0 until total) {
            if (pred[i] > thresh) rawMask[i] = 1
        }

        // use_dilation: 形态学膨胀处理
        val finalMask = if (useDilation) dilateMaskBytes(rawMask, predW, predH) else rawMask

        // 2. BFS 连通域
        val contours = PPOcrDetGeometry.findContours(finalMask, predW, predH, DET_MIN_SIZE)

        if (contours.isEmpty()) return DebugDetResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

        // 3. 限制候选数量 — 使用可调字段
        val limitedContours = if (contours.size > maxCandidates) {
            contours.sortedByDescending { it.size }.take(maxCandidates)
        } else {
            contours
        }

        // 4. 处理每个连通域
        val keptBoxes = mutableListOf<FloatArray>()
        val keptScores = mutableListOf<Float>()
        val discBoxes = mutableListOf<FloatArray>()
        val discScores = mutableListOf<Float>()
        val discReasons = mutableListOf<String>()

        for (contour in limitedContours) {
            val (boxPoints, _, _, w, h) = PPOcrDetGeometry.getMiniBoxes(contour)
            if (boxPoints == null) continue
            if (w < DET_MIN_SIZE || h < DET_MIN_SIZE) continue

            val boxCoords = boxPoints.map { Coordinate(it.x.toDouble(), it.y.toDouble()) }
            val score = if (scoreMode == "slow") {
                GeometryUtils.boxScoreSlow(pred, predW, predH, boxCoords)
            } else {
                GeometryUtils.boxScoreFast(pred, predW, predH, boxCoords)
            }

            // box_thresh 过滤
            if (score < detBoxThresh) {
                val pts = boxPoints.map { PointF(it.x.toFloat(), it.y.toFloat()) }.toTypedArray()
                val mapped = mapBoxToOriginal(pts, predH.toFloat(), predW.toFloat(), srcH, srcW)
                discBoxes.add(mapped)
                discScores.add(score)
                discReasons.add("score=${String.format("%.3f", score)}<${detBoxThresh}")
                continue
            }

            // unclip
            val unclipBoxes = PPOcrDetGeometry.unclip(boxPoints, detUnclipRatio)
            for (ub in unclipBoxes) {
                val (expPts, _, _, ew, eh) = PPOcrDetGeometry.getMiniBoxes(ub.map { Point(it.x.roundToInt(), it.y.roundToInt()) })
                if (expPts == null) continue
                if (ew < DET_MIN_SIZE + 2 || eh < DET_MIN_SIZE + 2) {
                    val pts = expPts.map { PointF(it.x.toFloat(), it.y.toFloat()) }.toTypedArray()
                    val mapped = mapBoxToOriginal(pts, predH.toFloat(), predW.toFloat(), srcH, srcW)
                    discBoxes.add(mapped)
                    discScores.add(score)
                    discReasons.add("unclip过小 ${ew.toInt()}×${eh.toInt()}")
                    continue
                }

                val pts = expPts.map { PointF(it.x.toFloat(), it.y.toFloat()) }.toTypedArray()
                val mapped = mapBoxToOriginal(pts, predH.toFloat(), predW.toFloat(), srcH, srcW)
                keptBoxes.add(mapped)
                keptScores.add(score)
            }
        }

        // 5. 过滤保留的
        // Only candidates that passed the DET probability/unclip gates are OCR members.
        // Keep later size rejects as veto evidence, without promoting weak debug proposals.
        val sizeRejectedMembers = mutableListOf<FloatArray>()
        val filtered = PPOcrDetGeometry.filterDetRes(keptBoxes, keptScores, srcH, srcW, DET_MIN_SIZE, applyLargeBox, largeBoxRatio) { box,score,reason ->
            sizeRejectedMembers.add(box)
            discBoxes.add(box);discScores.add(score);discReasons.add(reason)
        }

        LogCollector.d(TAG, "det debug: 保留=${filtered.boxes.size}, 丢弃=${discBoxes.size} (连通域=${contours.size})")
        if (LogCollector.isVerboseDebugEnabled()) {
            for (i in discBoxes.indices) {
                val b = discBoxes[i]
                LogCollector.v(TAG, "  丢弃[$i]: ${discReasons[i]} [${b[0].toInt()},${b[1].toInt()}→${b[4].toInt()},${b[5].toInt()}]")
            }
        }

        return DebugDetResult(
            filtered.boxes, filtered.scores,
            discBoxes, discScores, discReasons, filtered.boxes + sizeRejectedMembers
        )
    }

    /**
     * 公开 boxToQuadPoints：将 8 元素 box 数组转为 4 点。
     */
    fun boxToQuadPointsPublic(box: FloatArray): Array<PointF> = boxToQuadPoints(box)

    private data class SingleDetResult(
        val boxes: List<FloatArray>,
        val scores: List<Float>,
        val debug: DebugDetResult?
    )

    private fun runSingleDetLocked(
        bitmap: Bitmap,
        needDebug: Boolean,
        logDetail: Boolean,
        applyLargeBox: Boolean = largeBoxEnabled,
    ): SingleDetResult {
        val t0 = System.currentTimeMillis()
        val (input, detH, detW) = preprocessDet(bitmap)
        val preMs = System.currentTimeMillis() - t0
        if (logDetail) {
            LogCollector.d(TAG, "det input: ${bitmap.width}x${bitmap.height} → ${detW}x${detH} (limit_side_len=$limitSideLen, $limitType, model=$loadedDetModel)")
            lastDetSize = "${bitmap.width}×${bitmap.height} → ${detW}×${detH}"
        }

        val buffer = FloatBuffer.wrap(input)
        val inputTensor = OnnxTensor.createTensor(
            ortEnv!!, buffer,
            longArrayOf(1, 3, detH.toLong(), detW.toLong())
        )

        val tOrt = System.currentTimeMillis()
        val results = try {
            OcrExecution.run(detSession!!, mapOf("x" to inputTensor))
        } finally {
            inputTensor.close()
        }
        val ortMs = System.currentTimeMillis() - tOrt

        try {
            var detOutputTensor: OnnxTensor? = null
            for (name in detSession!!.outputNames) {
                val value = results.get(name)
                if (value.isPresent && value.get() is OnnxTensor) {
                    detOutputTensor = value.get() as OnnxTensor
                    break
                }
            }
            val outputData = detOutputTensor!!.floatBuffer.array()
            val outputShape = detOutputTensor.info.shape // [1, 1, H, W]

            val predH = outputShape[2].toInt()
            val predW = outputShape[3].toInt()
            val pred = outputData

            val tPost = System.currentTimeMillis()
            val single = if (!needDebug) {
                val res = postprocessDetInternal(pred, predH, predW, bitmap.height, bitmap.width, applyLargeBox)
                SingleDetResult(res.boxes, res.scores, null)
            } else {
                val debug = postprocessDetDebugInternal(pred, predH, predW, bitmap.height, bitmap.width, applyLargeBox)
                val sorted = PPOcrDetGeometry.sortDetCandidates(
                    debug.keptBoxes, debug.keptScores, PPOcrDetGeometry.verticalScanFlowIsLr
                )
                SingleDetResult(
                    sorted.boxes,
                    sorted.scores,
                    debug.copy(keptBoxes = sorted.boxes, keptScores = sorted.scores)
                )
            }
            if (logDetail) {
                val postMs = System.currentTimeMillis() - tPost
                LogCollector.d(TAG, "det 耗时: pre=${preMs}ms ort=${ortMs}ms post=${postMs}ms total=${System.currentTimeMillis() - t0}ms boxes=${single.boxes.size}")
            }
            return single
        } finally {
            results.close()
        }
    }

    /**
     * 运行检测，返回原始坐标系的 box 数组。
     * 常规单页走单次整页检测；仅当超长条漫横向分辨率会被 `limitSideLen` 严重压损时启用纵向切片并汇总回原页坐标。
     */
    private fun runDet(bitmap: Bitmap, onDetection: ((DebugDetResult) -> Unit)? = null): List<FloatArray> = synchronized(lock) {
        val needDebug = onDetection != null
        if (!LongStripSlicer.shouldSlice(bitmap.width, bitmap.height, limitSideLen, limitType)) {
            val single = runSingleDetLocked(bitmap, needDebug = needDebug, logDetail = true)
            if (onDetection != null && single.debug != null) {
                onDetection(single.debug)
            }
            return@synchronized single.boxes
        }

        val t0 = System.currentTimeMillis()
        val slices = LongStripSlicer.plan(bitmap, limitSideLen, limitType) { OcrExecution.checkCancellation() }
        if (slices.size <= 1) {
            val single = runSingleDetLocked(bitmap, needDebug = needDebug, logDetail = true)
            if (onDetection != null && single.debug != null) {
                onDetection(single.debug)
            }
            return@synchronized single.boxes
        }

        var activeSlices = 0
        var skippedBlankSlices = 0
        var overlapSeams = 0
        val sliceOutputs = ArrayList<LongStripBoxMerger.SliceOutput>(slices.size)
        for (slice in slices) {
            OcrExecution.checkCancellation()
            if (slice.hasOverlapBottom) overlapSeams++
            if (slice.isSolidBlank) {
                skippedBlankSlices++
                continue
            }
            activeSlices++
            val sliceBmp = Bitmap.createBitmap(bitmap, 0, slice.top, bitmap.width, slice.height)
            val single = try {
                // 切片阶段不做按单片高度的大框过滤，汇总回整页坐标后再统一执行
                runSingleDetLocked(sliceBmp, needDebug = needDebug, logDetail = false, applyLargeBox = false)
            } finally {
                if (sliceBmp !== bitmap && !sliceBmp.isRecycled) sliceBmp.recycle()
            }
            val dbg = single.debug
            sliceOutputs.add(
                if (dbg != null) {
                    LongStripBoxMerger.SliceOutput(
                        slice = slice,
                        keptBoxes = dbg.keptBoxes,
                        keptScores = dbg.keptScores,
                        discardedBoxes = dbg.discardedBoxes,
                        discardedScores = dbg.discardedScores,
                        discardedReasons = dbg.discardedReasons,
                        sourceMembers = dbg.sourceMembers,
                    )
                } else {
                    LongStripBoxMerger.SliceOutput(
                        slice = slice,
                        keptBoxes = single.boxes,
                        keptScores = single.scores,
                    )
                }
            )
        }

        val merged = LongStripBoxMerger.merge(sliceOutputs, bitmap.height, bitmap.width)
        val discBoxes = merged.discardedBoxes.toMutableList()
        val discScores = merged.discardedScores.toMutableList()
        val discReasons = merged.discardedReasons.toMutableList()
        val wholePageFiltered = if (largeBoxEnabled) {
            PPOcrDetGeometry.filterDetRes(
                merged.keptBoxes, merged.keptScores, bitmap.height, bitmap.width, DET_MIN_SIZE, true, largeBoxRatio
            ) { box, score, reason ->
                discBoxes.add(box); discScores.add(score); discReasons.add(reason)
            }
        } else {
            PPOcrDetGeometry.BoxScoreResult(merged.keptBoxes, merged.keptScores)
        }
        val sorted = PPOcrDetGeometry.sortDetCandidates(
            wholePageFiltered.boxes, wholePageFiltered.scores, PPOcrDetGeometry.verticalScanFlowIsLr
        )
        lastDetSize = "${bitmap.width}×${bitmap.height} → ${activeSlices}/${slices.size}片"
        LogCollector.d(
            TAG,
            "det long-strip: ${bitmap.width}x${bitmap.height} → ${slices.size}片 (推理=$activeSlices, 纯色跳过=$skippedBlankSlices, 重叠缝=$overlapSeams, boxes=${sorted.boxes.size}, total=${System.currentTimeMillis() - t0}ms, model=$loadedDetModel)"
        )
        if (onDetection != null) {
            onDetection(
                DebugDetResult(
                    keptBoxes = sorted.boxes,
                    keptScores = sorted.scores,
                    discardedBoxes = discBoxes,
                    discardedScores = discScores,
                    discardedReasons = discReasons,
                    sourceMembers = merged.sourceMembers,
                )
            )
        }
        sorted.boxes
    }

    /**
     * 将 8 元素 box 数组转为 4 点 [TL, TR, BR, BL]
     */
    private fun boxToQuadPoints(box: FloatArray): Array<PointF> {
        return arrayOf(
            PointF(box[0], box[1]),
            PointF(box[2], box[3]),
            PointF(box[4], box[5]),
            PointF(box[6], box[7])
        )
    }

    /**
     * 将 4 点映射回原图坐标系（pred 空间 → 原图空间）
     */
    private fun mapBoxToOriginal(
        pts: Array<PointF>,
        predH: Float,
        predW: Float,
        srcH: Int,
        srcW: Int
    ): FloatArray {
        val ratioH = srcH.toFloat() / predH
        val ratioW = srcW.toFloat() / predW

        return floatArrayOf(
            (pts[0].x * ratioW).coerceIn(0f, (srcW - 1).toFloat()),
            (pts[0].y * ratioH).coerceIn(0f, (srcH - 1).toFloat()),
            (pts[1].x * ratioW).coerceIn(0f, (srcW - 1).toFloat()),
            (pts[1].y * ratioH).coerceIn(0f, (srcH - 1).toFloat()),
            (pts[2].x * ratioW).coerceIn(0f, (srcW - 1).toFloat()),
            (pts[2].y * ratioH).coerceIn(0f, (srcH - 1).toFloat()),
            (pts[3].x * ratioW).coerceIn(0f, (srcW - 1).toFloat()),
            (pts[3].y * ratioH).coerceIn(0f, (srcH - 1).toFloat())
        )
    }

    // -----------------------------------------------------------------------
    // dilateMask: 形态学膨胀（对应 RapidOCR Det.use_dilation）
    // -----------------------------------------------------------------------

    /**
     * 形态学膨胀（纯 ByteArray 4-邻域十字核，与原 Bitmap 版逐像素等价）。
     */
    private fun dilateMaskBytes(src: ByteArray, w: Int, h: Int): ByteArray {
        val dst = ByteArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (src[idx].toInt() != 0 ||
                    (x > 0 && src[idx - 1].toInt() != 0) ||
                    (x + 1 < w && src[idx + 1].toInt() != 0) ||
                    (y > 0 && src[idx - w].toInt() != 0) ||
                    (y + 1 < h && src[idx + w].toInt() != 0)
                ) {
                    dst[idx] = 1
                }
            }
        }
        return dst
    }

    // -----------------------------------------------------------------------
    // filterByTextScore
    // -----------------------------------------------------------------------

    private fun filterByTextScore(
        boxes: List<FloatArray>,
        texts: List<String>,
        scores: List<Float>
    ): FilteredResult {
        val fBoxes = mutableListOf<FloatArray>()
        val fTexts = mutableListOf<String>()
        val fScores = mutableListOf<Float>()
        val dBoxes = mutableListOf<FloatArray>()
        val dTexts = mutableListOf<String>()
        val dScores = mutableListOf<Float>()

        val n = min(boxes.size, min(texts.size, scores.size))
        for (i in 0 until n) {
            if (scores[i] > textScoreThresh) {
                fBoxes.add(boxes[i])
                fTexts.add(texts[i])
                fScores.add(scores[i])
            } else {
                dBoxes.add(boxes[i])
                dTexts.add(texts[i])
                dScores.add(scores[i])
            }
        }

        return FilteredResult(fBoxes, fTexts, fScores, dBoxes, dTexts, dScores)
    }

    private data class FilteredResult(
        val boxes: List<FloatArray>,
        val texts: List<String>,
        val scores: List<Float>,
        val discardedBoxes: List<FloatArray>,
        val discardedTexts: List<String>,
        val discardedScores: List<Float>
    )
}
