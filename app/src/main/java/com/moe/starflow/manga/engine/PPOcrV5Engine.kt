package com.moe.starflow.manga.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.moe.starflow.R
import com.moe.starflow.manga.config.PPOcrDefault
import com.moe.starflow.manga.config.PPOcrPrefs
import com.moe.starflow.manga.types.OcrResult
import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.PPOcrTextLine
import com.moe.starflow.manga.types.RecResult
import com.moe.starflow.manga.types.VerticalFlow
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import java.util.EnumMap

// ============================================================================
// PP-OCRv5 OCR Engine
// ============================================================================

/**
 * PP-OCRv5 完整 OCR 引擎（det + rec）。
 *
 * 对齐 RapidOCR Python 实现：det → crop → rec → CTCLabelDecode。
 * 所有模型输入名均为 `x`。方向分类（cls）已删除。
 *
 * DET / 后处理 / 长条分片 / OCR / 文本行转换统一实现在 [PPOcrPipelineCore]；
 * 本对象只保留模型定位、会话/字典生命周期与诊断字段。
 */
object PPOcrV5Engine {

    private const val TAG = "PPOcrV5Engine"

    // V5 的 DET 概率阈值与候选上限是固定值（不开放给用户调节）。
    private const val DET_THRESH = 0.1f
    private const val DET_MAX_CANDIDATES = 500

    // -----------------------------------------------------------------------
    // Rec 常量 (ch_ppocr_rec/main.py)
    // -----------------------------------------------------------------------
    private const val REC_BATCH_NUM = 16

    // -----------------------------------------------------------------------
    // 全局常量
    // -----------------------------------------------------------------------
    private const val TEXT_SCORE_THRESH_DEFAULT = PPOcrDefault.TEXT_SCORE_THRESH   // must match PPOcrDefault.TEXT_SCORE_THRESH

    // -----------------------------------------------------------------------
    // 用户可调参数（从 SharedPreferences 动态读取）
    // -----------------------------------------------------------------------
    @Volatile private var detBoxThresh = PPOcrDefault.DET_BOX_THRESH_V5
    @Volatile private var detUnclipRatio = 1.6
    @Volatile private var textScoreThresh = TEXT_SCORE_THRESH_DEFAULT
    @Volatile private var largeBoxEnabled = false
    @Volatile private var largeBoxRatio = 0.6f  // 宽/高/面积占图片比例阈值
    @Volatile private var limitSideLen = PPOcrDefault.LIMIT_SIDE_LEN        // Det.limit_side_len
    @Volatile private var limitType = "max"          // Det.limit_type: "min" | "max"

    /**
     * 从 SharedPreferences 刷新可调参数。
     * 在每次 OCR 前调用，确保用户调整的滑块立即生效。
     */
    fun refreshParams(context: Context) {
        val prefs = CustomPreference.getInstance(context)
        PPOcrPrefs.ensureDefaultsMigrated(prefs)
        // 默认值单一来源见 PPOcrDefault；prefs key 见 PPOcrKey。改默认值时只动 PPOcrParams.kt。
        detBoxThresh = PPOcrPrefs.boxThreshV5(prefs)
        detUnclipRatio = PPOcrPrefs.unclipRatio(prefs).toDouble()
        textScoreThresh = PPOcrPrefs.textScoreV5(prefs)
        largeBoxEnabled = PPOcrPrefs.largeBoxEnabled(prefs)
        largeBoxRatio = PPOcrPrefs.largeBoxRatio(prefs)
        limitSideLen = PPOcrPrefs.limitSideLen(prefs)
        limitType = PPOcrPrefs.limitType(prefs)
        // 竖排扫描/识别流向（Manga_Text_Direction）：影响 det 候选顺序 → 识别顺序 → 源文拼接顺序
        PPOcrDetGeometry.verticalScanFlowIsLr =
            VerticalFlow.fromPref(prefs.getString("Manga_Text_Direction", "0")) == VerticalFlow.LR
    }

    /** 当前参数快照；每次流水线入口调用前先 [refreshParams]。 */
    private fun currentPipelineConfig(): PPOcrPipelineConfig = PPOcrPipelineConfig(
        tag = TAG,
        detThresh = DET_THRESH,
        boxThresh = detBoxThresh,
        unclipRatio = detUnclipRatio,
        maxCandidates = DET_MAX_CANDIDATES,
        limitSideLen = limitSideLen,
        limitType = limitType,
        textScoreThresh = textScoreThresh,
        largeBoxEnabled = largeBoxEnabled,
        largeBoxRatio = largeBoxRatio,
        useDilation = false,
        scoreMode = "fast",
        minHeight = 0,
        widthHeightRatio = -1f,
        logDetailedDetInput = false,
    )

    // -----------------------------------------------------------------------
    // Rec 语言枚举
    // -----------------------------------------------------------------------
    /**
     * Rec 模型枚举（全部 PP-OCRv5 mobile）。
     * ZH: 中英日混合（~16MB，内置）
     * JA: 日文专用（复用 ZH 模型，日文由 ZH 模型覆盖）
     * EN: 英文专用（~7.5MB，可选下载）
     * KO: 韩文专用（~13MB，可选下载）
     * RU: 俄文/西里尔文字（~7.7MB，可选下载）
     */
    enum class RecLang(val code: String) {
        ZH("zh"),
        JA("zh"),   // 日文走 rec_zh（PP-OCRv5 中英日混合）
        EN("en"),
        KO("ko"),
        RU("ru");

        fun recModelFile(): String = "ppocrv5/rec_$code.onnx"
        fun dictFile(): String = "ppocrv5/rec_${code}_dict.txt"
    }

    // -----------------------------------------------------------------------
    // ONNX 会话
    // -----------------------------------------------------------------------
    @Volatile
    private var ortEnv: OrtEnvironment? = null
    @Volatile
    private var detSession: OrtSession? = null
    @Volatile var lastRecInputCount: Int = 0
        private set
    @Volatile var lastDetSize: String = ""
        private set
    private val recSessions = java.util.concurrent.ConcurrentHashMap<RecLang, OrtSession>()
    @Volatile
    private var loadedDetStamp: String = ""
    private val loadedRecStamps = java.util.concurrent.ConcurrentHashMap<RecLang, String>()
    private val loadedDictStamps = java.util.concurrent.ConcurrentHashMap<RecLang, String>()

    // 字典：blank(0) + dict_chars + space(end)
    @Volatile
    private var dictionary: Map<RecLang, List<String>> = emptyMap()

    @Volatile
    var isInitialized = false
        private set

    // rec 会话加载锁
    private val recLocks = EnumMap<RecLang, Any>(RecLang::class.java).apply {
        for (lang in RecLang.entries) put(lang, Any())
    }

    // 初始化/释放锁
    private val lock = Any()

    private fun fileStamp(file: java.io.File): String =
        if (file.isFile && file.length() > 0L) "${file.length()}:${file.lastModified()}" else "absent"

    private fun detModelFile(context: Context): java.io.File =
        java.io.File(PPOcrModelFiles.getModelDir(context), "det_v5.onnx")

    private fun recModelFile(context: Context, lang: RecLang): java.io.File? =
        if (lang == RecLang.ZH || lang == RecLang.JA) {
            java.io.File(PPOcrModelFiles.getModelDir(context), "rec_zh.onnx")
        } else {
            PPOcrModelFiles.getRecModelFile(context, lang.code)
        }

    private fun dictModelFile(context: Context, lang: RecLang): java.io.File {
        val dictFileName = if (lang == RecLang.JA) "rec_zh_dict.txt" else "rec_${lang.code}_dict.txt"
        return java.io.File(PPOcrModelFiles.getModelDir(context), dictFileName)
    }

    /** 当前已加载的 det 模型是否与磁盘文件不一致（删除或替换后触发热重载）。 */
    fun needsReload(context: Context): Boolean =
        isInitialized && loadedDetStamp != fileStamp(detModelFile(context))

    // ========================================================================
    // 初始化 / 释放
    // ========================================================================

    /**
     * 初始化引擎：加载 det ONNX 会话 + 字典。
     * rec 会话按需懒加载（首次调用 [getRecSession] 时）。
     */
    fun initialize(context: Context) {
        OcrExecution.checkCancellation()
        PpRecRecognizer.withMemoryGuard(context, TAG, "PP-OCRv5 initialization") {
            synchronized(lock) {
                val detFile = detModelFile(context)
                val targetDetStamp = fileStamp(detFile)
                if (targetDetStamp == "absent") {
                    if (isInitialized) release()
                    LogCollector.e(TAG, "v5 det 模型未下载，请先在模型管理中下载")
                    throw IllegalStateException("PP-OCRv5 检测模型未下载，请在模型管理中下载")
                }
                if (isInitialized) {
                    if (loadedDetStamp == targetDetStamp) return
                    LogCollector.d(TAG, "PP-OCRv5 det 文件变更 ($loadedDetStamp → $targetDetStamp)，释放旧会话并重载...")
                    release()
                }

                try {
                    LogCollector.d(TAG, "开始初始化 PP-OCRv5 引擎...")

                    ortEnv = OrtEnvironment.getEnvironment()

                    // det（从 filesDir 加载）
                    LogCollector.d(TAG, "加载 det 模型...")
                    val detBytes = detFile.readBytes()
                    detSession = OnnxUtils.createSessionOptions(
                        intraOpThreads = 4,
                        optLevel = OrtSession.SessionOptions.OptLevel.ALL_OPT,
                        memoryPattern = true,
                        cpuArena = true,
                    ).use { sessionOpts ->
                        ortEnv!!.createSession(detBytes, sessionOpts)
                    }
                    LogCollector.d(TAG, "det 模型加载完成 (${detBytes.size / 1024}KB)")

                    // 字典
                    loadDictionary(context)

                    loadedDetStamp = targetDetStamp
                    isInitialized = true
                    com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.OCR_PPOCR_V5)
                    LogCollector.d(TAG, "PP-OCRv5 引擎初始化完成")

                } catch (e: OutOfMemoryError) {
                    release()
                    throw e
                } catch (e: Exception) {
                    LogCollector.e(TAG, "PP-OCRv5 初始化失败", e)
                    release()
                    throw e
                }
            }
        }
    }

    /**
     * 懒加载 rec 会话（线程安全，带文件指纹热重载）
     * 所有语言从 filesDir 加载（需用户下载）。
     */
    private fun getRecSession(context: Context, lang: RecLang): OrtSession? {
        val modelFile = recModelFile(context, lang)
        val targetStamp = modelFile?.let { fileStamp(it) } ?: "absent"
        if (targetStamp != "absent" && loadedRecStamps[lang] == targetStamp) {
            recSessions[lang]?.let { return it }
        }

        synchronized(recLocks[lang]!!) {
            val currentFile = recModelFile(context, lang)
            val currentStamp = currentFile?.let { fileStamp(it) } ?: "absent"
            val cached = recSessions[lang]
            if (cached != null) {
                if (currentStamp != "absent" && loadedRecStamps[lang] == currentStamp) {
                    return cached
                }
                LogCollector.d(TAG, "PP-OCRv5 rec 模型变更 (${lang.code}: ${loadedRecStamps[lang]} → $currentStamp)，释放旧会话...")
                runCatching { cached.close() }
                recSessions.remove(lang)
                loadedRecStamps.remove(lang)
            }

            if (currentFile == null || currentStamp == "absent") {
                LogCollector.w(TAG, "rec 模型 ${lang.code} 未下载")
                return null
            }

            return try {
                LogCollector.d(TAG, "懒加载 rec 模型: ${lang.code} ($currentStamp)...")
                val bytes = currentFile.readBytes()
                val session = OnnxUtils.createSessionOptions(
                    intraOpThreads = 4,
                    optLevel = OrtSession.SessionOptions.OptLevel.ALL_OPT,
                    memoryPattern = true,
                    cpuArena = true,
                ).use { opts ->
                    ortEnv!!.createSession(bytes, opts)
                }
                recSessions[lang] = session
                loadedRecStamps[lang] = currentStamp
                LogCollector.d(TAG, "rec 模型 ${lang.code} 加载完成")
                session
            } catch (e: Exception) {
                LogCollector.e(TAG, "rec 模型 ${lang.code} 加载失败", e)
                throw e
            }
        }
    }

    private fun loadDictionaryForLang(context: Context, lang: RecLang): Pair<List<String>, String>? {
        return try {
            val dictFile = dictModelFile(context, lang)
            val stamp = fileStamp(dictFile)
            if (stamp == "absent") {
                LogCollector.w(TAG, "字典 ${lang.code} 未下载，跳过 (${dictFile.name})")
                return null
            }
            LogCollector.d(TAG, "从 filesDir 加载字典: ${lang.code} (${dictFile.name})")
            val lines = dictFile.bufferedReader().readLines().filter { it.isNotEmpty() }
            val dict = mutableListOf<String>()
            dict.add("blank") // index 0
            dict.addAll(lines)
            dict.add(" ")     // end
            LogCollector.d(TAG, "字典 ${lang.code}: ${dict.size} 条 (含 blank+space)")
            dict to stamp
        } catch (e: Exception) {
            LogCollector.e(TAG, "字典 ${lang.code} 加载失败", e)
            null
        }
    }

    /** 按需补载/热重载字典：支持运行期在模型管理页下载、替换或删除 EN/KO/RU 模型后免重启生效。 */
    private fun ensureDictionaryForLang(context: Context, lang: RecLang): List<String>? {
        val currentStamp = fileStamp(dictModelFile(context, lang))
        if (currentStamp == "absent") {
            if (dictionary.containsKey(lang)) {
                dictionary = dictionary - lang
                loadedDictStamps.remove(lang)
            }
            return null
        }
        if (loadedDictStamps[lang] == currentStamp) {
            dictionary[lang]?.let { if (it.isNotEmpty()) return it }
        }
        val (loaded, stamp) = loadDictionaryForLang(context, lang) ?: return null
        dictionary = dictionary + (lang to loaded)
        loadedDictStamps[lang] = stamp
        return loaded
    }

    /**
     * 加载字典文件：blank(0) + dict_chars + space(end)
     * 仅从 filesDir 读取，不 fallback assets。
     */
    private fun loadDictionary(context: Context) {
        val dicts = mutableMapOf<RecLang, List<String>>()
        loadedDictStamps.clear()
        for (lang in RecLang.entries) {
            loadDictionaryForLang(context, lang)?.let { (dict, stamp) ->
                dicts[lang] = dict
                loadedDictStamps[lang] = stamp
            }
        }
        dictionary = dicts
    }

    /**
     * 释放所有资源
     */
    fun release() {
        synchronized(lock) {
            try {
                detSession?.close()
                recSessions.values.forEach { try { it.close() } catch (_: Exception) {} }
            } catch (e: Exception) {
                LogCollector.e(TAG, "释放资源失败", e)
            } finally {
                detSession = null
                recSessions.clear()
                loadedDetStamp = ""
                loadedRecStamps.clear()
                loadedDictStamps.clear()
                ortEnv = null
                dictionary = emptyMap()
                isInitialized = false
                com.moe.starflow.model.ModelLifecycleManager.notifyUnloaded(com.moe.starflow.model.ModelSlotId.OCR_PPOCR_V5)
            }
        }
    }

    /**
     * 将 source language 字符串映射到 RecLang。
     * 日文走 JA（= rec_zh，PP-OCRv5 中英日混合模型）。
     */
    fun getRecLang(language: String): RecLang? = when (language.lowercase()) {
        "zh", "zh-tw", "chinese", "chinese (taiwan)", "中文", "繁体中文" -> RecLang.ZH
        "ja", "japanese", "日本語" -> RecLang.JA
        "en", "english", "英语" -> RecLang.EN
        "ko", "korean", "한국어" -> RecLang.KO
        "ru", "russian", "俄文" -> RecLang.RU
        else -> null
    }

    /**
     * 检查指定语言的 rec 模型是否可用（已下载到 filesDir）。
     * 所有语言（包括 ZH/JA）均需下载。
     */
    fun isRecModelAvailable(context: Context, lang: RecLang): Boolean {
        return if (lang == RecLang.ZH || lang == RecLang.JA) {
            PPOcrModelFiles.isV5RecZhDownloaded(context)
        } else {
            PPOcrModelFiles.isRecModelDownloaded(context, lang.code)
        }
    }

    /**
     * 解析实际使用的 rec 语言（带 fallback）。
     * - ZH/JA：始终可用（内置）
     * - EN：已下载用 EN，否则 fallback 到 ZH（ch 模型也支持英文识别）
     * - KO：已下载用 KO，否则返回 null（需提示用户下载）
     * - RU：已下载用 RU，否则返回 null（需提示用户下载）
     *
     * @return Pair<实际RecLang, 提示消息?> 提示消息不为 null 时应展示给用户
     */
    fun resolveRecLang(context: Context, language: String): Pair<RecLang?, String?> {
        val lang = getRecLang(language) ?: return Pair(null, null)

        val result = when (lang) {
            RecLang.ZH, RecLang.JA -> Pair(lang, null)
            RecLang.EN -> {
                if (isRecModelAvailable(context, RecLang.EN)) {
                    Pair(RecLang.EN, null)
                } else {
                    Pair(RecLang.ZH, null) // fallback: ch 模型支持英文
                }
            }
            RecLang.KO -> {
                if (isRecModelAvailable(context, RecLang.KO)) {
                    Pair(RecLang.KO, null)
                } else {
                    Pair(null, context.getString(R.string.ko_need_download_model))
                }
            }
            RecLang.RU -> {
                if (isRecModelAvailable(context, RecLang.RU)) {
                    Pair(RecLang.RU, null)
                } else {
                    Pair(null, context.getString(R.string.ru_need_download_model))
                }
            }
        }

        val resolved = result.first
        if (resolved != null) {
            val fallback = if (lang != resolved) " (fallback: ${lang.code}→${resolved.code})" else ""
            LogCollector.d(TAG, "识别模型: rec_${resolved.code}${fallback}, 请求语言: $language")
        } else {
            LogCollector.d(TAG, "识别模型: 无可用模型, 请求语言: $language, 提示: ${result.second}")
        }
        return result
    }

    // ========================================================================
    // Rec (ch_ppocr_rec/main.py + CTCLabelDecode)
    // ========================================================================

    /** 用户设置是批量上限；实际批量按输出内存动态缩小。 */
    fun recognizeBatch(context: Context, imgList: List<Bitmap>, lang: RecLang): List<RecResult> = synchronized(lock) {
        com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.OCR_PPOCR_V5)
        PpRecRecognizer.withMemoryGuard(context, TAG) {
            if (imgList.isEmpty()) return@withMemoryGuard emptyList()
            val dict = ensureDictionaryForLang(context, lang) ?: return@withMemoryGuard imgList.map { RecResult("", 0f) }
            val session = getRecSession(context, lang) ?: return@withMemoryGuard imgList.map { RecResult("", 0f) }
            val started = System.currentTimeMillis()
            val result = PpRecRecognizer.recognize(ortEnv!!, session, imgList, dict, REC_BATCH_NUM, TAG)
            LogCollector.d(TAG, "recognizeBatch: ${imgList.size} 张, lang=${lang.code}, 耗时 ${System.currentTimeMillis() - started}ms")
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
     * @param recLang 识别语言
     * @param useDet 是否使用检测（false 则全图识别）
     * @param mangaSizeFilter 漫画整页尺寸过滤快照；未传入时不启用，游戏 OCR 保持原行为
     * @param onDetection 捕获本次检测的候选明细；调试复用同一次推理，不额外检测。
     * @return OCR 结果
     */
    fun runOCR(
        context: Context,
        bitmap: Bitmap,
        recLang: RecLang = RecLang.ZH,
        useDet: Boolean = true,
        mangaSizeFilter: PpRegionSizeFilter.Config? = null,
        onDetection: ((PPOcrDebugDetResult) -> Unit)? = null
    ): OcrResult = PpRecRecognizer.withMemoryGuard(context, TAG) {
        if (!isInitialized) throw IllegalStateException("PPOcrV5Engine 未初始化")
        if (bitmap.isRecycled) throw IllegalArgumentException("Bitmap 已回收")
        com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.OCR_PPOCR_V5)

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
            recognize = { imgs -> recognizeBatch(context, imgs, recLang) },
            onDetSize = { lastDetSize = it },
            onRecInputCount = { lastRecInputCount = it },
        )
    }

    /**
     * 批量识别（直接委托 recognizeBatch，cls 已删除）。
     * 保留此方法以兼容调用方，避免修改 MangaFloatingService。
     */
    fun recognizeBatchWithCls(context: Context, imgList: List<Bitmap>, lang: RecLang): List<RecResult> {
        return recognizeBatch(context, imgList, lang)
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
        if (!isInitialized) throw IllegalStateException("PPOcrV5Engine 未初始化")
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
        )
    }

    /**
     * 调试用检测：返回保留和被丢弃的选区。
     * 丢弃原因：score<box_thresh、尺寸过小、unclip过小
     */
    fun runDetForDebug(
        context: Context, bitmap: Bitmap, mangaSizeFilter: PpRegionSizeFilter.Config? = null
    ): PPOcrDebugDetResult = PpRecRecognizer.withMemoryGuard(context, TAG) {
        if (!isInitialized) throw IllegalStateException("PPOcrV5Engine 未初始化")
        refreshParams(context)
        PPOcrPipelineCore.runDetForDebug(
            bitmap = bitmap,
            mangaSizeFilter = mangaSizeFilter,
            cfg = currentPipelineConfig(),
            ortEnvProvider = { ortEnv },
            detSessionProvider = { detSession },
            lock = lock,
            onDetSize = { lastDetSize = it },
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
