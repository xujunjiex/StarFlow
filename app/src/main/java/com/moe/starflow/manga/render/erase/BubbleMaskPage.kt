package com.moe.starflow.manga.render.erase

import kotlin.math.max
import kotlin.math.min

/**
 * 整页或裁剪区域的 BubblePop 气泡二值掩膜（1 = 气泡内部，0 = 非气泡），
 * 可选附带模型通道 1 的边界掩膜以及通道 0 的 0..255 量化概率图（用于迟滞补全与弱信号安全召回）。
 */
class BubbleMaskPage(
    val width: Int,
    val height: Int,
    val mask: ByteArray,
    val version: String = DEFAULT_VERSION,
    val boundary: ByteArray? = null,
    val probability: ByteArray? = null,
    val maskThreshold: Float = EraserFactory.DEFAULT_BUBBLE_MASK_THRESHOLD
) {
    init {
        require(width > 0 && height > 0) { "Invalid mask dimensions: ${width}x${height}" }
        require(mask.size == width * height) { "Mask array size ${mask.size} does not match ${width}x${height}" }
        require(boundary == null || boundary.size == width * height) {
            "Boundary array size ${boundary?.size} does not match ${width}x${height}"
        }
        require(probability == null || probability.size == width * height) {
            "Probability array size ${probability?.size} does not match ${width}x${height}"
        }
    }

    val hasMask: Boolean = mask.any { it.toInt() != 0 } || (probability != null && hasSoftCandidate(probability, maskThreshold))

    /**
     * 按源图坐标裁剪子区域掩膜；越界坐标会自动夹取到有效范围。
     */
    fun crop(left: Int, top: Int, right: Int, bottom: Int): BubbleMaskPage {
        val safeLeft = left.coerceIn(0, width)
        val safeTop = top.coerceIn(0, height)
        val safeRight = right.coerceIn(safeLeft, width)
        val safeBottom = bottom.coerceIn(safeTop, height)
        val cropW = max(1, safeRight - safeLeft)
        val cropH = max(1, safeBottom - safeTop)
        if (safeLeft == 0 && safeTop == 0 && safeRight == width && safeBottom == height) {
            return this
        }
        val out = ByteArray(cropW * cropH)
        val outBoundary = boundary?.let { ByteArray(cropW * cropH) }
        val outProbability = probability?.let { ByteArray(cropW * cropH) }
        val copyW = min(cropW, width - safeLeft)
        val copyH = min(cropH, height - safeTop)
        if (copyW > 0 && copyH > 0) {
            for (y in 0 until copyH) {
                val srcStart = (safeTop + y) * width + safeLeft
                mask.copyInto(out, destinationOffset = y * cropW, startIndex = srcStart, endIndex = srcStart + copyW)
                if (boundary != null && outBoundary != null) {
                    boundary.copyInto(
                        outBoundary,
                        destinationOffset = y * cropW,
                        startIndex = srcStart,
                        endIndex = srcStart + copyW
                    )
                }
                if (probability != null && outProbability != null) {
                    probability.copyInto(
                        outProbability,
                        destinationOffset = y * cropW,
                        startIndex = srcStart,
                        endIndex = srcStart + copyW
                    )
                }
            }
        }
        return BubbleMaskPage(
            width = cropW,
            height = cropH,
            mask = out,
            version = "$version@${safeLeft},${safeTop}-${safeRight},${safeBottom}",
            boundary = outBoundary,
            probability = outProbability,
            maskThreshold = maskThreshold
        )
    }

    companion object {
        const val DEFAULT_VERSION = "bubblepop-v1"

        internal fun softRecallThreshold(maskThreshold: Float): Float =
            (maskThreshold * 0.42f).coerceIn(0.18f, min(0.35f, maskThreshold))

        private fun hasSoftCandidate(probability: ByteArray, maskThreshold: Float): Boolean {
            val minByte = (softRecallThreshold(maskThreshold) * 255f).toInt().coerceIn(1, 255)
            for (b in probability) {
                if ((b.toInt() and 0xFF) >= minByte) return true
            }
            return false
        }
    }
}
