package com.moe.starflow.manga.engine

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.Half
import com.moe.starflow.manga.render.erase.BubbleMaskPage
import com.moe.starflow.manga.render.erase.EraserFactory
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.WeakHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * BubblePop 气泡掩膜检测结果。
 *
 * 严格区分模型未下载/不可用、推理异常、未识别到气泡与正常产出掩膜，禁止静默回退到纯算法。
 */
sealed class BubblePopDetectResult {
    data class Success(val page: BubbleMaskPage) : BubblePopDetectResult()
    object Unavailable : BubblePopDetectResult()
    object Empty : BubblePopDetectResult()
    data class Failed(val error: Throwable) : BubblePopDetectResult()
}

/**
 * BubblePop（FP16 ONNX）气泡掩膜分割推理器。
 *
 * - 输入：`image` `1×1024×768×1` FP16，letterbox（白色填充 255），均值 `0.449`、标准差 `0.226`
 * - 输出：`logits` `1×1024×768×3` FP16（通道 0 = mask，通道 1 = boundary，通道 2 = confidence）
 * - 后处理：取 letterbox 有效区通道 0/1 → sigmoid → 双线性插值还原到源图尺寸 → 掩膜默认阈值 `0.60`（可调）、边界阈值 `0.50`
 */
object BubblePopMaskDetector {

    private const val TAG = "BubblePopMaskDetector"
    const val INPUT_WIDTH = 768
    const val INPUT_HEIGHT = 1024
    private const val MEAN = 0.449f
    private const val STD = 0.226f
    private const val MASK_THRESHOLD = EraserFactory.DEFAULT_BUBBLE_MASK_THRESHOLD
    private const val BOUNDARY_THRESHOLD = 0.50f
    private const val BOUNDARY_SEED_OVERRIDE = 0.95f
    private const val OUTPUT_CHANNELS = 3

    private data class CachedEntry(
        val width: Int,
        val height: Int,
        val generationId: Int,
        val modelStamp: Long,
        val maskThreshold: Float,
        val page: BubbleMaskPage
    )

    private val sessionLock = ReentrantLock()
    private var ortEnv: OrtEnvironment? = null
    @Volatile
    private var session: OrtSession? = null
    private var loadedFileStamp: Long = 0L
    private val cache = WeakHashMap<Bitmap, CachedEntry>()

    fun isLoaded(): Boolean = session != null

    /**
     * 无推理查询：判断该源图是否已命中同阈值、同模型版本的有效 BubblePop 掩膜缓存。
     * 用于前台半成品预览（SPLIT_TWO / PER_BUBBLE / SSE）按需启用零推理擦除预览，
     * 避免 RT-DETR 等未预热掩膜的路线在 OCR 仍在进行时拉起双 ONNX 争抢 CPU。
     */
    fun hasCachedMask(
        context: Context,
        bitmap: Bitmap,
        maskThreshold: Float? = null,
    ): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        val modelFile = BubblePopModelFiles.getModelFile(context)
        if (!modelFile.isFile || modelFile.length() <= 0L) return false
        val resolvedThreshold = (maskThreshold ?: runCatching {
            EraserFactory.bubbleMaskThresholdFromPrefs(CustomPreference.getInstance(context).getSharedPreferences())
        }.getOrDefault(MASK_THRESHOLD)).coerceIn(
            EraserFactory.MIN_BUBBLE_MASK_THRESHOLD,
            EraserFactory.MAX_BUBBLE_MASK_THRESHOLD,
        )
        val stamp = fileStamp(modelFile)
        val hit = synchronized(cache) { cache[bitmap] } ?: return false
        return hit.width == bitmap.width &&
            hit.height == bitmap.height &&
            hit.generationId == bitmap.generationId &&
            hit.modelStamp == stamp &&
            kotlin.math.abs(hit.maskThreshold - resolvedThreshold) < 1e-4f &&
            hit.page.hasMask
    }

    /**
     * 对整张源图执行 BubblePop 气泡掩膜推理（同页相同阈值复用弱引用缓存）。
     */
    fun detect(
        context: Context,
        bitmap: Bitmap,
        check: () -> Unit = {},
        maskThreshold: Float? = null
    ): BubblePopDetectResult {
        check()
        val resolvedThreshold = (maskThreshold ?: runCatching {
            EraserFactory.bubbleMaskThresholdFromPrefs(CustomPreference.getInstance(context).getSharedPreferences())
        }.getOrDefault(MASK_THRESHOLD)).coerceIn(
            EraserFactory.MIN_BUBBLE_MASK_THRESHOLD,
            EraserFactory.MAX_BUBBLE_MASK_THRESHOLD
        )
        val modelFile = BubblePopModelFiles.getModelFile(context)
        if (!modelFile.isFile || modelFile.length() <= 0L) {
            release()
            return BubblePopDetectResult.Unavailable
        }
        val stamp = fileStamp(modelFile)
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0 || bitmap.isRecycled) {
            return BubblePopDetectResult.Failed(IllegalArgumentException("Invalid source bitmap"))
        }

        return sessionLock.withLock {
            check()
            if (!modelFile.isFile || modelFile.length() <= 0L) {
                releaseLocked()
                return@withLock BubblePopDetectResult.Unavailable
            }
            val currentGen = bitmap.generationId
            val hit = synchronized(cache) { cache[bitmap] }
            if (hit != null &&
                hit.width == width &&
                hit.height == height &&
                hit.generationId == currentGen &&
                hit.modelStamp == stamp &&
                kotlin.math.abs(hit.maskThreshold - resolvedThreshold) < 1e-4f
            ) {
                return@withLock if (hit.page.hasMask) {
                    BubblePopDetectResult.Success(hit.page)
                } else {
                    BubblePopDetectResult.Empty
                }
            }

            try {
                val activeSession = ensureSessionLocked(modelFile, stamp)
                com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.ERASE_BUBBLEPOP)
                check()
                val page = inferMaskLocked(activeSession, bitmap, width, height, stamp, resolvedThreshold, check)
                com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.ERASE_BUBBLEPOP)
                synchronized(cache) {
                    cache[bitmap] = CachedEntry(width, height, bitmap.generationId, stamp, resolvedThreshold, page)
                }
                if (page.hasMask) {
                    BubblePopDetectResult.Success(page)
                } else {
                    BubblePopDetectResult.Empty
                }
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Throwable) {
                LogCollector.e(TAG, "BubblePop 推理失败 (${width}x${height})", e)
                BubblePopDetectResult.Failed(e)
            }
        }
    }

    /**
     * 释放 ORT Session 与弱引用缓存（模型删除或文件变更时调用）。
     */
    fun release() {
        sessionLock.withLock {
            releaseLocked()
        }
        com.moe.starflow.model.ModelLifecycleManager.notifyUnloaded(com.moe.starflow.model.ModelSlotId.ERASE_BUBBLEPOP)
    }

    /** 非阻塞空闲回收：仅在无人持 sessionLock 推理时卸载，绝不阻塞或打断 preEraseJob。 */
    fun tryReleaseIfIdle(): Boolean {
        if (session == null) return false
        if (!sessionLock.tryLock()) return false
        val hadSession = try {
            val loaded = session != null
            if (loaded) releaseLocked()
            loaded
        } finally {
            sessionLock.unlock()
        }
        if (hadSession) {
            com.moe.starflow.model.ModelLifecycleManager.notifyUnloaded(com.moe.starflow.model.ModelSlotId.ERASE_BUBBLEPOP)
        }
        return hadSession
    }

    private fun releaseLocked() {
        runCatching { session?.close() }
        session = null
        loadedFileStamp = 0L
        synchronized(cache) { cache.clear() }
    }

    private fun fileStamp(file: File): Long =
        (file.lastModified() xor (file.length() shl 16))

    private fun ensureSessionLocked(modelFile: File, stamp: Long): OrtSession {
        val existing = session
        if (existing != null && loadedFileStamp == stamp) {
            return existing
        }
        releaseLocked()
        val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
        val loadStartNs = System.nanoTime()
        val created = try {
            createSessionWithOptions(env, modelFile, optimized = true)
        } catch (optError: Throwable) {
            LogCollector.w(TAG, "BubblePop 优化会话创建失败，回退 NO_OPT: ${optError.message}")
            createSessionWithOptions(env, modelFile, optimized = false)
        }
        session = created
        loadedFileStamp = stamp
        val loadMs = (System.nanoTime() - loadStartNs) / 1_000_000L
        LogCollector.d(TAG, "BubblePop 模型已加载: ${modelFile.absolutePath} (${modelFile.length()} bytes, ${loadMs}ms)")
        return created
    }

    private fun createSessionWithOptions(
        env: OrtEnvironment,
        modelFile: File,
        optimized: Boolean
    ): OrtSession {
        val options = OnnxUtils.createSessionOptions(
            intraOpThreads = 4,
            optLevel = if (optimized) OrtSession.SessionOptions.OptLevel.ALL_OPT
            else OrtSession.SessionOptions.OptLevel.NO_OPT,
            memoryPattern = optimized,
            cpuArena = optimized,
        )
        return options.use { env.createSession(modelFile.absolutePath, it) }
    }

    private fun inferMaskLocked(
        activeSession: OrtSession,
        bitmap: Bitmap,
        origW: Int,
        origH: Int,
        stamp: Long,
        maskThreshold: Float,
        check: () -> Unit
    ): BubbleMaskPage {
        val totalStartNs = System.nanoTime()
        val scale = min(INPUT_WIDTH.toFloat() / origW, INPUT_HEIGHT.toFloat() / origH)
        val rw = max(1, (origW * scale).roundToInt()).coerceAtMost(INPUT_WIDTH)
        val rh = max(1, (origH * scale).roundToInt()).coerceAtMost(INPUT_HEIGHT)
        val px = (INPUT_WIDTH - rw) / 2
        val py = (INPUT_HEIGHT - rh) / 2

        val resizedPixels = IntArray(rw * rh)
        val scaledBitmap = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(scaledBitmap)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(bitmap, null, Rect(0, 0, rw, rh), paint)
            scaledBitmap.getPixels(resizedPixels, 0, rw, 0, 0, rw, rh)
        } finally {
            scaledBitmap.recycle()
        }
        check()

        val totalInput = INPUT_HEIGHT * INPUT_WIDTH
        val whiteHalf = Half.toHalf((1.0f - MEAN) / STD)
        val grayHalfLut = ShortArray(256) { g ->
            Half.toHalf(((g / 255.0f) - MEAN) / STD)
        }
        val rawByteBuffer = ByteBuffer
            .allocateDirect(totalInput * 2)
            .order(ByteOrder.nativeOrder())
        val inputBuffer = rawByteBuffer.asShortBuffer()
        val whiteRow = ShortArray(INPUT_WIDTH) { whiteHalf }
        val rowShorts = ShortArray(INPUT_WIDTH)

        for (y in 0 until INPUT_HEIGHT) {
            if (y % 64 == 0) check()
            if (y < py || y >= py + rh) {
                inputBuffer.put(whiteRow)
            } else {
                java.util.Arrays.fill(rowShorts, 0, px, whiteHalf)
                val srcRow = (y - py) * rw
                for (x in 0 until rw) {
                    val c = resizedPixels[srcRow + x]
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    val gray = ((77 * r + 150 * g + 29 * b + 128) ushr 8).coerceIn(0, 255)
                    rowShorts[px + x] = grayHalfLut[gray]
                }
                if (px + rw < INPUT_WIDTH) {
                    java.util.Arrays.fill(rowShorts, px + rw, INPUT_WIDTH, whiteHalf)
                }
                inputBuffer.put(rowShorts)
            }
        }
        rawByteBuffer.position(0)
        rawByteBuffer.limit(totalInput * 2)
        val preMs = (System.nanoTime() - totalStartNs) / 1_000_000L
        check()

        val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
        val probCrop = FloatArray(rw * rh)
        val boundaryProbCrop = FloatArray(rw * rh)
        val ortStartNs = System.nanoTime()
        val ortMs: Long
        OnnxTensor.createTensor(
            env,
            rawByteBuffer,
            longArrayOf(1L, INPUT_HEIGHT.toLong(), INPUT_WIDTH.toLong(), 1L),
            OnnxJavaType.FLOAT16
        ).use { inputTensor: OnnxTensor ->
            OcrExecution.run(activeSession, mapOf("image" to inputTensor)).use { result ->
                ortMs = (System.nanoTime() - ortStartNs) / 1_000_000L
                check()
                val outputTensor = result[0] as OnnxTensor
                val outBuf = outputTensor.shortBuffer
                val rowOutShorts = ShortArray(rw * OUTPUT_CHANNELS)
                for (y in 0 until rh) {
                    if (y % 64 == 0) check()
                    val modelY = py + y
                    val dstRow = y * rw
                    outBuf.position((modelY * INPUT_WIDTH + px) * OUTPUT_CHANNELS)
                    outBuf.get(rowOutShorts)
                    for (x in 0 until rw) {
                        val baseIdx = x * OUTPUT_CHANNELS
                        probCrop[dstRow + x] = halfLogitToProb(rowOutShorts[baseIdx])
                        boundaryProbCrop[dstRow + x] = halfLogitToProb(rowOutShorts[baseIdx + 1])
                    }
                }
            }
        }
        check()

        val postStartNs = System.nanoTime()
        val smallProbBytes = ByteArray(rw * rh) { i ->
            (probCrop[i].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
        }
        val smallBoundaryBytes = ByteArray(rw * rh) { i ->
            if (boundaryProbCrop[i] >= BOUNDARY_THRESHOLD) 1 else 0
        }
        val smallMaskBytes = buildHysteresisMask(
            smallProbBytes,
            smallBoundaryBytes,
            rw,
            rh,
            maskThreshold,
            check
        )
        val (probBytes, boundaryBytes, maskBytes) = resizeOutputsFused(
            probCrop,
            boundaryProbCrop,
            smallMaskBytes,
            rw,
            rh,
            origW,
            origH,
            check
        )
        val postMs = (System.nanoTime() - postStartNs) / 1_000_000L
        val totalMs = (System.nanoTime() - totalStartNs) / 1_000_000L
        LogCollector.d(
            TAG,
            "BubblePop 推理完成 (${origW}x${origH} -> ${rw}x${rh}): pre=${preMs}ms ort=${ortMs}ms post=${postMs}ms total=${totalMs}ms"
        )
        return BubbleMaskPage(
            width = origW,
            height = origH,
            mask = maskBytes,
            version = "${BubbleMaskPage.DEFAULT_VERSION}:$stamp",
            boundary = boundaryBytes,
            probability = probBytes,
            maskThreshold = maskThreshold
        )
    }

    private fun halfLogitToProb(logitHalf: Short): Float {
        val logit = Half.toFloat(logitHalf)
        return if (logit.isNaN()) 0f else 1.0f / (1.0f + exp(-logit))
    }

    private data class ResizedBubbleOutputs(
        val probBytes: ByteArray,
        val boundaryBytes: ByteArray,
        val maskBytes: ByteArray
    )

    /**
     * 单遍融合插值：将模型分辨率 (rw × rh) 的概率图、边界图与迟滞二值掩膜一次映射到原图尺寸 (origW × origH)，
     * 共享坐标映射表，消除 3 遍大数组扫描和原图分辨率 14MB BFS 队列开销。
     */
    private fun resizeOutputsFused(
        prob: FloatArray,
        boundaryProb: FloatArray,
        smallMask: ByteArray,
        rw: Int,
        rh: Int,
        origW: Int,
        origH: Int,
        check: () -> Unit
    ): ResizedBubbleOutputs {
        val total = origW * origH
        val outProb = ByteArray(total)
        val outBoundary = ByteArray(total)
        val outMask = ByteArray(total)
        if (rw <= 0 || rh <= 0 || total <= 0) {
            return ResizedBubbleOutputs(outProb, outBoundary, outMask)
        }
        val scaleX = rw.toFloat() / origW
        val scaleY = rh.toFloat() / origH

        val x0s = IntArray(origW)
        val x1s = IntArray(origW)
        val wxs = FloatArray(origW)
        for (x in 0 until origW) {
            val fx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, (rw - 1).toFloat())
            val ix = floor(fx).toInt().coerceIn(0, rw - 1)
            x0s[x] = ix
            x1s[x] = min(rw - 1, ix + 1)
            wxs[x] = fx - ix
        }

        for (y in 0 until origH) {
            if (y % 64 == 0) check()
            val fy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, (rh - 1).toFloat())
            val y0 = floor(fy).toInt().coerceIn(0, rh - 1)
            val y1 = min(rh - 1, y0 + 1)
            val wy = fy - y0
            val oneMinusWy = 1f - wy
            val row0 = y0 * rw
            val row1 = y1 * rw
            val dstRow = y * origW
            for (x in 0 until origW) {
                val x0 = x0s[x]
                val x1 = x1s[x]
                val wx = wxs[x]
                val oneMinusWx = 1f - wx
                val i00 = row0 + x0
                val i01 = row0 + x1
                val i10 = row1 + x0
                val i11 = row1 + x1

                val pTop = prob[i00] * oneMinusWx + prob[i01] * wx
                val pBot = prob[i10] * oneMinusWx + prob[i11] * wx
                val p = (pTop * oneMinusWy + pBot * wy).coerceIn(0f, 1f)
                outProb[dstRow + x] = (p * 255f).roundToInt().coerceIn(0, 255).toByte()

                val bTop = boundaryProb[i00] * oneMinusWx + boundaryProb[i01] * wx
                val bBot = boundaryProb[i10] * oneMinusWx + boundaryProb[i11] * wx
                val bp = bTop * oneMinusWy + bBot * wy
                if (bp >= BOUNDARY_THRESHOLD) {
                    outBoundary[dstRow + x] = 1
                }

                val mTop = smallMask[i00] * oneMinusWx + smallMask[i01] * wx
                val mBot = smallMask[i10] * oneMinusWx + smallMask[i11] * wx
                if (mTop * oneMinusWy + mBot * wy >= 0.5f && (bp < BOUNDARY_THRESHOLD || p >= BOUNDARY_SEED_OVERRIDE)) {
                    outMask[dstRow + x] = 1
                }
            }
        }
        return ResizedBubbleOutputs(outProb, outBoundary, outMask)
    }

    /**
     * 将 letterbox 有效区域 (rw × rh) 的概率图双线性插值回源图尺寸 (origW × origH)，量化为 0..255 无符号字节。
     */
    internal fun resizeProbabilityToQuantized(
        prob: FloatArray,
        rw: Int,
        rh: Int,
        origW: Int,
        origH: Int,
        check: () -> Unit = {}
    ): ByteArray {
        val out = ByteArray(origW * origH)
        if (rw <= 0 || rh <= 0) return out
        val scaleX = rw.toFloat() / origW
        val scaleY = rh.toFloat() / origH

        val x0s = IntArray(origW)
        val x1s = IntArray(origW)
        val wxs = FloatArray(origW)
        for (x in 0 until origW) {
            val fx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, (rw - 1).toFloat())
            val ix = floor(fx).toInt().coerceIn(0, rw - 1)
            x0s[x] = ix
            x1s[x] = min(rw - 1, ix + 1)
            wxs[x] = fx - ix
        }

        for (y in 0 until origH) {
            if (y % 64 == 0) check()
            val fy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, (rh - 1).toFloat())
            val y0 = floor(fy).toInt().coerceIn(0, rh - 1)
            val y1 = min(rh - 1, y0 + 1)
            val wy = fy - y0
            val row0 = y0 * rw
            val row1 = y1 * rw
            val dstRow = y * origW
            for (x in 0 until origW) {
                val x0 = x0s[x]
                val x1 = x1s[x]
                val wx = wxs[x]
                val top = prob[row0 + x0] * (1f - wx) + prob[row0 + x1] * wx
                val bottom = prob[row1 + x0] * (1f - wx) + prob[row1 + x1] * wx
                val p = (top * (1f - wy) + bottom * wy).coerceIn(0f, 1f)
                out[dstRow + x] = (p * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    /**
     * 双阈值迟滞二值化：以 `highThreshold` 为高置信种子（避开模型标定的非超高置信边界像素），
     * 向 `>= max(0.25, 0.65 * highThreshold)` 且未触及模型边界的连通像素生长，
     * 在修补粗黑字内部凹陷的同时避免低概率外溢侵蚀日漫 1~2px 细黑边框。
     */
    internal fun buildHysteresisMask(
        probBytes: ByteArray,
        boundaryBytes: ByteArray?,
        width: Int,
        height: Int,
        highThreshold: Float = MASK_THRESHOLD,
        check: () -> Unit = {}
    ): ByteArray {
        val total = width * height
        val mask = ByteArray(total)
        if (total <= 0 || probBytes.size < total) return mask
        val highByte = (highThreshold.coerceIn(0.01f, 1f) * 255f).roundToInt().coerceIn(1, 255)
        val lowThreshold = (highThreshold * 0.65f).coerceIn(0.25f, highThreshold)
        val lowByte = (lowThreshold * 255f).roundToInt().coerceIn(1, highByte)
        val boundaryOverrideByte = (BOUNDARY_SEED_OVERRIDE * 255f).roundToInt().coerceIn(highByte, 255)
        val queue = IntArray(total)
        var head = 0
        var tail = 0
        for (i in 0 until total) {
            if (i % 8192 == 0) check()
            val pByte = probBytes[i].toInt() and 0xFF
            val blockedByBoundary = boundaryBytes != null && boundaryBytes[i].toInt() != 0 && pByte < boundaryOverrideByte
            if (pByte >= highByte && !blockedByBoundary) {
                mask[i] = 1
                queue[tail++] = i
            }
        }
        if (tail == 0 || lowByte >= highByte) return mask
        fun tryPush(idx: Int) {
            if (mask[idx].toInt() != 0) return
            if (boundaryBytes != null && boundaryBytes[idx].toInt() != 0) return
            if ((probBytes[idx].toInt() and 0xFF) >= lowByte) {
                mask[idx] = 1
                queue[tail++] = idx
            }
        }
        while (head < tail) {
            if (head % 8192 == 0) check()
            val i = queue[head++]
            val x = i % width
            val y = i / width
            if (x > 0) tryPush(i - 1)
            if (x + 1 < width) tryPush(i + 1)
            if (y > 0) tryPush(i - width)
            if (y + 1 < height) tryPush(i + width)
        }
        return mask
    }

    /**
     * 将 letterbox 有效区域 (rw × rh) 的概率图双线性插值回源图尺寸 (origW × origH)，并按 [threshold] 二值化。
     */
    internal fun resizeProbabilityToMask(
        prob: FloatArray,
        rw: Int,
        rh: Int,
        origW: Int,
        origH: Int,
        check: () -> Unit = {},
        threshold: Float = MASK_THRESHOLD
    ): ByteArray {
        val out = ByteArray(origW * origH)
        if (rw <= 0 || rh <= 0) return out
        val scaleX = rw.toFloat() / origW
        val scaleY = rh.toFloat() / origH

        val x0s = IntArray(origW)
        val x1s = IntArray(origW)
        val wxs = FloatArray(origW)
        for (x in 0 until origW) {
            val fx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, (rw - 1).toFloat())
            val ix = floor(fx).toInt().coerceIn(0, rw - 1)
            x0s[x] = ix
            x1s[x] = min(rw - 1, ix + 1)
            wxs[x] = fx - ix
        }

        for (y in 0 until origH) {
            if (y % 64 == 0) check()
            val fy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, (rh - 1).toFloat())
            val y0 = floor(fy).toInt().coerceIn(0, rh - 1)
            val y1 = min(rh - 1, y0 + 1)
            val wy = fy - y0
            val row0 = y0 * rw
            val row1 = y1 * rw
            val dstRow = y * origW
            for (x in 0 until origW) {
                val x0 = x0s[x]
                val x1 = x1s[x]
                val wx = wxs[x]
                val top = prob[row0 + x0] * (1f - wx) + prob[row0 + x1] * wx
                val bottom = prob[row1 + x0] * (1f - wx) + prob[row1 + x1] * wx
                val p = top * (1f - wy) + bottom * wy
                if (p >= threshold) {
                    out[dstRow + x] = 1
                }
            }
        }
        return out
    }
}
