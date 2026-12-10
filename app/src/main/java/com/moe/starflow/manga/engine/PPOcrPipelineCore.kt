package com.moe.starflow.manga.engine

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.moe.starflow.manga.config.PPOcrDefault
import com.moe.starflow.manga.types.DebugRecResult
import com.moe.starflow.manga.types.OcrResult
import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.PPOcrTextLine
import com.moe.starflow.manga.types.QuadBox
import com.moe.starflow.manga.types.RecResult
import com.moe.starflow.manga.types.captureOriginalGeometry
import com.moe.starflow.utils.LogCollector
import org.locationtech.jts.geom.Coordinate
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 调试用 DET 结果：保留与被丢弃的选区。V5/V6 共用，字段与旧引擎内嵌类型一致。 */
data class PPOcrDebugDetResult(
    val keptBoxes: List<FloatArray>,
    val keptScores: List<Float>,
    val discardedBoxes: List<FloatArray>,
    val discardedScores: List<Float>,
    val discardedReasons: List<String>,
    /** Same DET run before REC/page-size filtering; debug proposals are separate. */
    val sourceMembers: List<FloatArray> = keptBoxes
)

/**
 * V5/V6 DET→后处理→长条分片→OCR→文本行转换流水线的全部可变差异。
 * 引擎每次调用前由 `refreshParams()` 生成快照；核心不再读取 prefs。
 */
internal data class PPOcrPipelineConfig(
    val tag: String,
    val detThresh: Float,
    val boxThresh: Float,
    val unclipRatio: Double,
    val maxCandidates: Int,
    val minSize: Int = 3,
    val limitSideLen: Int,
    val limitType: String,
    val textScoreThresh: Float,
    val largeBoxEnabled: Boolean,
    val largeBoxRatio: Float,
    val useDilation: Boolean = false,
    val scoreMode: String = "fast",
    val minHeight: Int = 0,
    val widthHeightRatio: Float = -1f,
    val logDetailedDetInput: Boolean = false,
)

/**
 * PP-OCR V5/V6 唯一一份 det / 后处理 / 长条分片 / OCR / 文本行转换实现。
 *
 * 模型会话、字典、参数状态与生命周期仍归各自引擎所有；核心只接收调用快照，
 * 并通过回调把诊断值写回调用方，避免两个引擎的诊断字段互相串扰。
 */
internal object PPOcrPipelineCore {

    private val DET_MEAN = floatArrayOf(0.5f, 0.5f, 0.5f)
    private val DET_STD = floatArrayOf(0.5f, 0.5f, 0.5f)

    // ========================================================================
    // DetPreProcess (ch_ppocr_det/utils.py)
    // ========================================================================

    /**
     * 检测预处理。
     * 返回 (FloatArray CHW, resizedH, resizedW)。
     */
    fun preprocessDet(bitmap: Bitmap, cfg: PPOcrPipelineConfig): Triple<FloatArray, Int, Int> {
        val srcH = bitmap.height
        val srcW = bitmap.width

        // 1. 计算缩放 — 对齐官方 RapidOCR DetPreProcess.resize()
        // 官方只有 limit_side_len + limit_type，没有 Global.max_side_len / min_side_len
        var resizeH = srcH
        var resizeW = srcW

        val sideLen = cfg.limitSideLen

        val ratio: Float
        if (cfg.limitType == "min") {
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

        // 2a. 安全保护：防止极薄横屏框选（如 2400x20）触发 min_side 缩放产生极端尺寸。
        // All DET paths share the configured 2048 long-side ceiling, including min-side expansion.
        val absoluteMax = PPOcrDefault.LIMIT_SIDE_MAX
        if (resizeW > absoluteMax || resizeH > absoluteMax) {
            val capRatio = absoluteMax.toFloat() / max(resizeW, resizeH)
            resizeH = (resizeH * capRatio).roundToInt()
            resizeW = (resizeW * capRatio).roundToInt()
            // 重新对齐 32
            resizeH = PPOcrDetGeometry.alignTo32(resizeH)
            resizeW = PPOcrDetGeometry.alignTo32(resizeW)
            LogCollector.w(cfg.tag, "!!! det 尺寸超限已截断到 ${resizeW}x${resizeH}（原图 ${bitmap.width}x${bitmap.height}）")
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

    /** 检测后处理：pred → bounding boxes（原图坐标）。 */
    fun postprocessDet(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        origH: Int,
        origW: Int,
        cfg: PPOcrPipelineConfig,
    ): PPOcrDetGeometry.BoxScoreResult =
        postprocessDetInternal(pred, predH, predW, origH, origW, applyLargeBox = cfg.largeBoxEnabled, cfg = cfg)

    fun postprocessDetInternal(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        origH: Int,
        origW: Int,
        applyLargeBox: Boolean,
        cfg: PPOcrPipelineConfig,
    ): PPOcrDetGeometry.BoxScoreResult {
        // 1. 阈值化（纯 ByteArray，零 Bitmap 分配与 JNI setPixel）
        val total = predH * predW
        val rawMask = ByteArray(total)
        val thresh = cfg.detThresh
        for (i in 0 until total) {
            if (pred[i] > thresh) rawMask[i] = 1
        }

        // use_dilation: 形态学膨胀处理（对应 RapidOCR Det.use_dilation）
        val finalMask = if (cfg.useDilation) dilateMaskBytes(rawMask, predW, predH) else rawMask

        // 2. BFS 连通域
        val contours = PPOcrDetGeometry.findContours(finalMask, predW, predH, cfg.minSize)

        if (contours.isEmpty()) return PPOcrDetGeometry.BoxScoreResult(emptyList(), emptyList())

        // 3. 限制候选数量 — 使用可调字段
        val limitedContours = if (contours.size > cfg.maxCandidates) {
            contours.sortedByDescending { it.size }.take(cfg.maxCandidates)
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
            if (w < cfg.minSize || h < cfg.minSize) continue

            // 概率评分 — 使用可调字段 score_mode
            val boxCoords = boxPoints.map { Coordinate(it.x.toDouble(), it.y.toDouble()) }
            val score = if (cfg.scoreMode == "slow") {
                GeometryUtils.boxScoreSlow(pred, predW, predH, boxCoords)
            } else {
                GeometryUtils.boxScoreFast(pred, predW, predH, boxCoords)
            }

            // box_thresh 过滤：低于阈值的候选框直接跳过
            if (score < cfg.boxThresh) continue

            // unclip
            val unclipBoxes = PPOcrDetGeometry.unclip(boxPoints, cfg.unclipRatio)
            for (ub in unclipBoxes) {
                val (expPts, _, _, ew, eh) = PPOcrDetGeometry.getMiniBoxes(ub.map { Point(it.x.roundToInt(), it.y.roundToInt()) })
                if (expPts == null) continue
                if (ew < cfg.minSize + 2 || eh < cfg.minSize + 2) continue

                val pts = expPts.map { PointF(it.x.toFloat(), it.y.toFloat()) }.toTypedArray()
                val mapped = mapBoxToOriginal(pts, predH.toFloat(), predW.toFloat(), origH, origW)
                boxes.add(mapped)
                scores.add(score)
            }
        }

        // 5. 过滤 + 按阅读顺序重排（竖排列序随 Manga_Text_Direction；横排恒左→右）
        val filtered = PPOcrDetGeometry.filterDetRes(
            boxes, scores, origH, origW, cfg.minSize, applyLargeBox, cfg.largeBoxRatio
        )
        return PPOcrDetGeometry.sortDetCandidates(
            filtered.boxes, filtered.scores, PPOcrDetGeometry.verticalScanFlowIsLr
        )
    }

    /** 调试版后处理：返回保留与被丢弃的候选框。 */
    fun postprocessDetDebug(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        origH: Int,
        origW: Int,
        cfg: PPOcrPipelineConfig,
    ): PPOcrDebugDetResult =
        postprocessDetDebugInternal(pred, predH, predW, origH, origW, applyLargeBox = cfg.largeBoxEnabled, cfg = cfg)

    fun postprocessDetDebugInternal(
        pred: FloatArray,
        predH: Int,
        predW: Int,
        origH: Int,
        origW: Int,
        applyLargeBox: Boolean,
        cfg: PPOcrPipelineConfig,
    ): PPOcrDebugDetResult {
        // 1. 与正常检测使用同一可调阈值（纯 ByteArray，零 Bitmap/JNI 拷贝）
        val total = predH * predW
        val rawMask = ByteArray(total)
        val thresh = cfg.detThresh
        for (i in 0 until total) {
            if (pred[i] > thresh) rawMask[i] = 1
        }

        // use_dilation: 形态学膨胀处理
        val finalMask = if (cfg.useDilation) dilateMaskBytes(rawMask, predW, predH) else rawMask

        // 2. BFS 连通域
        val contours = PPOcrDetGeometry.findContours(finalMask, predW, predH, cfg.minSize)

        if (contours.isEmpty()) return emptyDebugResult()

        // 3. 限制候选数量 — 使用可调字段
        val limitedContours = if (contours.size > cfg.maxCandidates) {
            contours.sortedByDescending { it.size }.take(cfg.maxCandidates)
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
            if (w < cfg.minSize || h < cfg.minSize) continue

            val boxCoords = boxPoints.map { Coordinate(it.x.toDouble(), it.y.toDouble()) }
            val score = if (cfg.scoreMode == "slow") {
                GeometryUtils.boxScoreSlow(pred, predW, predH, boxCoords)
            } else {
                GeometryUtils.boxScoreFast(pred, predW, predH, boxCoords)
            }

            // box_thresh 过滤
            if (score < cfg.boxThresh) {
                val pts = boxPoints.map { PointF(it.x.toFloat(), it.y.toFloat()) }.toTypedArray()
                val mapped = mapBoxToOriginal(pts, predH.toFloat(), predW.toFloat(), origH, origW)
                discBoxes.add(mapped)
                discScores.add(score)
                discReasons.add("score=${String.format("%.3f", score)}<${cfg.boxThresh}")
                continue
            }

            // unclip
            val unclipBoxes = PPOcrDetGeometry.unclip(boxPoints, cfg.unclipRatio)
            for (ub in unclipBoxes) {
                val (expPts, _, _, ew, eh) = PPOcrDetGeometry.getMiniBoxes(ub.map { Point(it.x.roundToInt(), it.y.roundToInt()) })
                if (expPts == null) continue
                if (ew < cfg.minSize + 2 || eh < cfg.minSize + 2) {
                    val pts = expPts.map { PointF(it.x.toFloat(), it.y.toFloat()) }.toTypedArray()
                    val mapped = mapBoxToOriginal(pts, predH.toFloat(), predW.toFloat(), origH, origW)
                    discBoxes.add(mapped)
                    discScores.add(score)
                    discReasons.add("unclip过小 ${ew.toInt()}×${eh.toInt()}")
                    continue
                }

                val pts = expPts.map { PointF(it.x.toFloat(), it.y.toFloat()) }.toTypedArray()
                val mapped = mapBoxToOriginal(pts, predH.toFloat(), predW.toFloat(), origH, origW)
                keptBoxes.add(mapped)
                keptScores.add(score)
            }
        }

        // 5. 过滤保留的
        // Only candidates that passed the DET probability/unclip gates are OCR members.
        // Keep later size rejects as veto evidence, without promoting weak debug proposals.
        val sizeRejectedMembers = mutableListOf<FloatArray>()
        val filtered = PPOcrDetGeometry.filterDetRes(keptBoxes, keptScores, origH, origW, cfg.minSize, applyLargeBox, cfg.largeBoxRatio) { box, score, reason ->
            sizeRejectedMembers.add(box)
            discBoxes.add(box); discScores.add(score); discReasons.add(reason)
        }

        LogCollector.d(cfg.tag, "det debug: 保留=${filtered.boxes.size}, 丢弃=${discBoxes.size} (连通域=${contours.size})")
        if (LogCollector.isVerboseDebugEnabled()) {
            for (i in discBoxes.indices) {
                val b = discBoxes[i]
                LogCollector.v(cfg.tag, "  丢弃[$i]: ${discReasons[i]} [${b[0].toInt()},${b[1].toInt()}→${b[4].toInt()},${b[5].toInt()}]")
            }
        }

        return PPOcrDebugDetResult(
            filtered.boxes, filtered.scores,
            discBoxes, discScores, discReasons, filtered.boxes + sizeRejectedMembers
        )
    }

    /**
     * 形态学膨胀（纯 ByteArray 4-邻域十字核，与原 Bitmap 版逐像素等价）。
     * 仅当 `cfg.useDilation == true` 时由后处理调用。
     */
    fun dilateMaskBytes(src: ByteArray, w: Int, h: Int): ByteArray {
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

    /**
     * RapidOCR `Global.min_height` + `Global.width_height_ratio` 预检查：
     * 低于最小高度且宽高比过大时跳过检测，直接全图识别（单行文本加速）。
     * V5 的 `minHeight = 0` 恒返回 false。
     */
    fun shouldSkipDet(width: Int, height: Int, cfg: PPOcrPipelineConfig): Boolean =
        cfg.minHeight > 0 && height < cfg.minHeight &&
            (cfg.widthHeightRatio < 0 || width.toFloat() / height > cfg.widthHeightRatio)

    // ========================================================================
    // 主 pipeline
    // ========================================================================

    /**
     * 运行完整 OCR 流水线。
     *
     * @param recognize 引擎的批量识别入口（V5 需要 recLang，V6 使用默认模型）。
     * @param onDetSize 诊断值写回调用方 `lastDetSize`。
     * @param onRecInputCount 诊断值写回调用方 `lastRecInputCount`。
     */
    fun runOCR(
        bitmap: Bitmap,
        useDet: Boolean,
        mangaSizeFilter: PpRegionSizeFilter.Config?,
        onDetection: ((PPOcrDebugDetResult) -> Unit)?,
        cfg: PPOcrPipelineConfig,
        ortEnvProvider: () -> OrtEnvironment?,
        detSessionProvider: () -> OrtSession?,
        lock: Any,
        recognize: (List<Bitmap>) -> List<RecResult>,
        onDetSize: (String) -> Unit,
        onRecInputCount: (Int) -> Unit,
        detModelLabel: String? = null,
    ): OcrResult {
        val t0 = System.currentTimeMillis()

        // min_height + width_height_ratio 预检查
        // 对应 RapidOCR Global.min_height + Global.width_height_ratio：
        // 低于最小高度 + 宽高比过大时跳过检测，直接全图识别（单行文本加速）
        // width_height_ratio = -1 时不启用此过滤
        val effectiveUseDet = if (!useDet) {
            false
        } else if (shouldSkipDet(bitmap.width, bitmap.height, cfg)) {
            LogCollector.d(cfg.tag, "跳过检测: h=${bitmap.height}<${cfg.minHeight}, whRatio=${"%.1f".format(bitmap.width.toFloat() / bitmap.height)}>${cfg.widthHeightRatio}")
            false
        } else {
            true
        }

        // 1. Det. This request's unfiltered roster is independent of REC output filtering.
        var detectedMembers = emptyList<FloatArray>()
        val (boxes, detTime) = if (effectiveUseDet && detSessionProvider() != null) {
            val dt = System.currentTimeMillis()
            val det = PpRegionSizeFilter.filterPage(
                runDet(bitmap, cfg, ortEnvProvider, detSessionProvider, lock, onDetSize, detModelLabel) { debug ->
                    detectedMembers = debug.sourceMembers
                    val selection = PpRegionSizeFilter.selectPage(debug.keptBoxes, mangaSizeFilter, cfg.tag)
                    onDetection?.invoke(debug.copy(
                        keptBoxes = selection.keptIndices.map { debug.keptBoxes[it] },
                        keptScores = selection.keptIndices.map { debug.keptScores[it] },
                        discardedBoxes = debug.discardedBoxes + selection.discarded.map { debug.keptBoxes[it.index] },
                        discardedScores = debug.discardedScores + selection.discarded.map { debug.keptScores[it.index] },
                        discardedReasons = debug.discardedReasons + selection.discarded.map { selection.reasonText(it) }
                    ))
                },
                mangaSizeFilter, cfg.tag
            )
            Pair(det, System.currentTimeMillis() - dt)
        } else {
            onDetection?.invoke(emptyDebugResult())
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
                    LogCollector.w(cfg.tag, "裁剪失败 box[$idx]: ${e.message}")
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
        onRecInputCount(cropResults.size)
        val recT0 = System.currentTimeMillis()
        if (cropResults.isNotEmpty()) {
            val recResults = try {
                recognize(cropResults.map { it.first })
            } finally {
                cropResults.forEach { (crop, _, _) -> if (!crop.isRecycled) crop.recycle() }
            }
            for (i in cropResults.indices) {
                if (i < recResults.size) {
                    val sourceIndex = cropResults[i].third
                    allTexts[sourceIndex] = recResults[i].text
                    allScores[sourceIndex] = recResults[i].score
                }
            }
        }
        recTime = System.currentTimeMillis() - recT0

        // 3. 过滤低置信度
        val filtered = filterByTextScore(boxes, allTexts, allScores, cfg)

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

        LogCollector.d(cfg.tag, "runOCR: det=${boxes.size}(${detTime}ms), crop=${cropTime}ms, " +
                "cls=${clsTime}ms, rec=${allTexts.size}(${recTime}ms), total=${totalTime}ms")

        return OcrResult(
            boxes = filtered.boxes,
            texts = filtered.texts,
            scores = filtered.scores,
            elapseList = elapseList,
            recDebug = recDebug,
            originalGeometries = captureOriginalGeometry(bitmap.width, bitmap.height, detectedMembers, filtered.boxes)
        )
    }

    /**
     * 将 OcrResult 转换为 TextLine 列表。
     * 统一 OcrResult → TextLineMerger 输入的转换逻辑。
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
            val tl = PointF(box[0], box[1])
            val tr = PointF(box[2], box[3])
            val br = PointF(box[4], box[5])
            val bl = PointF(box[6], box[7])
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
            val center = PointF(rect.exactCenterX(), rect.exactCenterY())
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
     */
    fun recResultsToTextLines(
        recResults: List<RecResult>,
        rects: List<Rect>,
        angles: List<Float> = emptyList(),
        centers: List<PointF> = emptyList(),
        originalGeometries: List<OriginalTextGeometry?> = emptyList(),
        cfg: PPOcrPipelineConfig,
    ): List<PPOcrTextLine> {
        val mergedInput = mutableListOf<PPOcrTextLine>()
        for (i in recResults.indices) {
            val r = recResults[i]
            if (r.text.isNotBlank() && r.score >= cfg.textScoreThresh && i < rects.size) {
                val rect = rects[i]
                val angle = angles.getOrElse(i) { 0f }
                val center = centers.getOrElse(i) { PointF(rect.exactCenterX(), rect.exactCenterY()) }
                val origGeom = originalGeometries.getOrNull(i)
                // 优先直接复用 DET 原始 4 顶点多边形，避免对已膨大的 AABB 二次旋转放大（倾斜竖列合并与振假名归附口径与整页完全一致）
                val exactMember = origGeom?.members?.singleOrNull()?.takeIf { it.isReliable && it.points.size == 8 }
                val quadPoints = if (exactMember != null) {
                    val p = exactMember.points
                    arrayOf(
                        PointF(p[0], p[1]),
                        PointF(p[2], p[3]),
                        PointF(p[4], p[5]),
                        PointF(p[6], p[7]),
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
                    val realW = abs(w * kotlin.math.cos(rad).toFloat() - h * kotlin.math.sin(rad).toFloat())
                    val realH = abs(w * kotlin.math.sin(rad).toFloat() + h * kotlin.math.cos(rad).toFloat())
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
        center: PointF
    ): Array<PointF> {
        val rad = Math.toRadians(angleDeg.toDouble())
        val cosA = kotlin.math.cos(rad).toFloat()
        val sinA = kotlin.math.sin(rad).toFloat()
        val l = rect.left.toFloat()
        val t = rect.top.toFloat()
        val r = rect.right.toFloat()
        val b = rect.bottom.toFloat()
        val cx = center.x
        val cy = center.y
        fun rot(x: Float, y: Float): PointF {
            val dx = x - cx
            val dy = y - cy
            return PointF(cx + dx * cosA - dy * sinA, cy + dx * sinA + dy * cosA)
        }
        return arrayOf(rot(l, t), rot(r, t), rot(r, b), rot(l, b))
    }

    /** 公开检测方法：返回原始坐标系的 box 数组（增量渲染的 det 阶段）。 */
    fun runDetForBoxes(
        bitmap: Bitmap,
        mangaSizeFilter: PpRegionSizeFilter.Config?,
        captureRoster: ((List<FloatArray>) -> Unit)?,
        cfg: PPOcrPipelineConfig,
        ortEnvProvider: () -> OrtEnvironment?,
        detSessionProvider: () -> OrtSession?,
        lock: Any,
        onDetSize: (String) -> Unit,
        detModelLabel: String? = null,
    ): List<FloatArray> {
        val boxes = PpRegionSizeFilter.filterPage(
            runDet(bitmap, cfg, ortEnvProvider, detSessionProvider, lock, onDetSize, detModelLabel,
                captureRoster?.let { capture ->
                    { debug -> capture(debug.sourceMembers) }
                }
            ),
            mangaSizeFilter, cfg.tag
        )
        LogCollector.d(cfg.tag, "runDetForBoxes: ${boxes.size} 个文字行")
        return boxes
    }

    /** 调试用检测：返回保留和被丢弃的选区。 */
    fun runDetForDebug(
        bitmap: Bitmap,
        mangaSizeFilter: PpRegionSizeFilter.Config?,
        cfg: PPOcrPipelineConfig,
        ortEnvProvider: () -> OrtEnvironment?,
        detSessionProvider: () -> OrtSession?,
        lock: Any,
        onDetSize: (String) -> Unit,
        detModelLabel: String? = null,
    ): PPOcrDebugDetResult {
        // min_height + width_height_ratio 预检查
        if (shouldSkipDet(bitmap.width, bitmap.height, cfg)) return emptyDebugResult()

        var captured: PPOcrDebugDetResult? = null
        runDet(bitmap, cfg, ortEnvProvider, detSessionProvider, lock, onDetSize, detModelLabel) { debug -> captured = debug }
        val debug = captured ?: emptyDebugResult()
        val selection = PpRegionSizeFilter.selectPage(debug.keptBoxes, mangaSizeFilter, cfg.tag)
        return debug.copy(
            keptBoxes = selection.keptIndices.map { debug.keptBoxes[it] },
            keptScores = selection.keptIndices.map { debug.keptScores[it] },
            discardedBoxes = debug.discardedBoxes + selection.discarded.map { debug.keptBoxes[it.index] },
            discardedScores = debug.discardedScores + selection.discarded.map { debug.keptScores[it.index] },
            discardedReasons = debug.discardedReasons + selection.discarded.map { selection.reasonText(it) }
        )
    }

    private fun emptyDebugResult() =
        PPOcrDebugDetResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

    private data class SingleDetResult(
        val boxes: List<FloatArray>,
        val scores: List<Float>,
        val debug: PPOcrDebugDetResult?
    )

    private fun runSingleDetLocked(
        bitmap: Bitmap,
        needDebug: Boolean,
        logDetail: Boolean,
        applyLargeBox: Boolean,
        cfg: PPOcrPipelineConfig,
        ortEnv: OrtEnvironment?,
        detSession: OrtSession,
        onDetSize: (String) -> Unit,
        detModelLabel: String?,
    ): SingleDetResult {
        val t0 = System.currentTimeMillis()
        val (input, detH, detW) = preprocessDet(bitmap, cfg)
        val preMs = System.currentTimeMillis() - t0
        if (logDetail) {
            val size = "${bitmap.width}×${bitmap.height} → ${detW}×${detH}"
            onDetSize(size)
            if (cfg.logDetailedDetInput) {
                LogCollector.d(cfg.tag, "det input: ${bitmap.width}x${bitmap.height} → ${detW}x${detH} (limit_side_len=${cfg.limitSideLen}, ${cfg.limitType}, model=${detModelLabel ?: "unloaded"})")
            } else {
                LogCollector.d(cfg.tag, "det input: $size")
            }
        }

        val buffer = FloatBuffer.wrap(input)
        val inputTensor = OnnxTensor.createTensor(
            ortEnv!!, buffer,
            longArrayOf(1, 3, detH.toLong(), detW.toLong())
        )

        val tOrt = System.currentTimeMillis()
        val results = try {
            OcrExecution.run(detSession, mapOf("x" to inputTensor))
        } finally {
            inputTensor.close()
        }
        val ortMs = System.currentTimeMillis() - tOrt

        try {
            var detOutputTensor: OnnxTensor? = null
            for (name in detSession.outputNames) {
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
                val res = postprocessDetInternal(pred, predH, predW, bitmap.height, bitmap.width, applyLargeBox, cfg)
                SingleDetResult(res.boxes, res.scores, null)
            } else {
                val debug = postprocessDetDebugInternal(pred, predH, predW, bitmap.height, bitmap.width, applyLargeBox, cfg)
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
                LogCollector.d(cfg.tag, "det 耗时: pre=${preMs}ms ort=${ortMs}ms post=${postMs}ms total=${System.currentTimeMillis() - t0}ms boxes=${single.boxes.size}")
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
    fun runDet(
        bitmap: Bitmap,
        cfg: PPOcrPipelineConfig,
        ortEnvProvider: () -> OrtEnvironment?,
        detSessionProvider: () -> OrtSession?,
        lock: Any,
        onDetSize: (String) -> Unit,
        detModelLabel: String? = null,
        onDetection: ((PPOcrDebugDetResult) -> Unit)? = null,
    ): List<FloatArray> = synchronized(lock) {
        val ortEnv = ortEnvProvider()
        val detSession = detSessionProvider()
            ?: throw IllegalStateException("${cfg.tag} detSession 已释放")
        val needDebug = onDetection != null
        if (!LongStripSlicer.shouldSlice(bitmap.width, bitmap.height, cfg.limitSideLen, cfg.limitType)) {
            val single = runSingleDetLocked(bitmap, needDebug, logDetail = true, applyLargeBox = cfg.largeBoxEnabled,
                cfg = cfg, ortEnv = ortEnv, detSession = detSession, onDetSize = onDetSize, detModelLabel = detModelLabel)
            if (onDetection != null && single.debug != null) {
                onDetection(single.debug)
            }
            return@synchronized single.boxes
        }

        val t0 = System.currentTimeMillis()
        val slices = LongStripSlicer.plan(bitmap, cfg.limitSideLen, cfg.limitType) { OcrExecution.checkCancellation() }
        if (slices.size <= 1) {
            val single = runSingleDetLocked(bitmap, needDebug, logDetail = true, applyLargeBox = cfg.largeBoxEnabled,
                cfg = cfg, ortEnv = ortEnv, detSession = detSession, onDetSize = onDetSize, detModelLabel = detModelLabel)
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
                runSingleDetLocked(sliceBmp, needDebug, logDetail = false, applyLargeBox = false,
                    cfg = cfg, ortEnv = ortEnv, detSession = detSession, onDetSize = onDetSize, detModelLabel = detModelLabel)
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
        val wholePageFiltered = if (cfg.largeBoxEnabled) {
            PPOcrDetGeometry.filterDetRes(
                merged.keptBoxes, merged.keptScores, bitmap.height, bitmap.width, cfg.minSize, true, cfg.largeBoxRatio
            ) { box, score, reason ->
                discBoxes.add(box); discScores.add(score); discReasons.add(reason)
            }
        } else {
            PPOcrDetGeometry.BoxScoreResult(merged.keptBoxes, merged.keptScores)
        }
        val sorted = PPOcrDetGeometry.sortDetCandidates(
            wholePageFiltered.boxes, wholePageFiltered.scores, PPOcrDetGeometry.verticalScanFlowIsLr
        )
        onDetSize("${bitmap.width}×${bitmap.height} → ${activeSlices}/${slices.size}片")
        val modelSuffix = detModelLabel?.let { ", model=$it" } ?: ""
        LogCollector.d(
            cfg.tag,
            "det long-strip: ${bitmap.width}x${bitmap.height} → ${slices.size}片 (推理=$activeSlices, 纯色跳过=$skippedBlankSlices, 重叠缝=$overlapSeams, boxes=${sorted.boxes.size}, total=${System.currentTimeMillis() - t0}ms$modelSuffix)"
        )
        if (onDetection != null) {
            onDetection(
                PPOcrDebugDetResult(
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

    /** 将 8 元素 box 数组转为 4 点 [TL, TR, BR, BL]。 */
    fun boxToQuadPoints(box: FloatArray): Array<PointF> {
        return arrayOf(
            PointF(box[0], box[1]),
            PointF(box[2], box[3]),
            PointF(box[4], box[5]),
            PointF(box[6], box[7])
        )
    }

    /** 将 4 点映射回原图坐标系（pred 空间 → 原图空间）。 */
    fun mapBoxToOriginal(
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
    // filterByTextScore
    // -----------------------------------------------------------------------

    fun filterByTextScore(
        boxes: List<FloatArray>,
        texts: List<String>,
        scores: List<Float>,
        cfg: PPOcrPipelineConfig,
    ): FilteredResult {
        val fBoxes = mutableListOf<FloatArray>()
        val fTexts = mutableListOf<String>()
        val fScores = mutableListOf<Float>()
        val dBoxes = mutableListOf<FloatArray>()
        val dTexts = mutableListOf<String>()
        val dScores = mutableListOf<Float>()

        val n = min(boxes.size, min(texts.size, scores.size))
        for (i in 0 until n) {
            if (scores[i] > cfg.textScoreThresh) {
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

    data class FilteredResult(
        val boxes: List<FloatArray>,
        val texts: List<String>,
        val scores: List<Float>,
        val discardedBoxes: List<FloatArray>,
        val discardedTexts: List<String>,
        val discardedScores: List<Float>
    )
}
