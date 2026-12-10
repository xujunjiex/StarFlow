package com.moe.starflow.translate.screenshot

import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Point
import kotlin.math.abs

/** 截图属于一次确定的 display 配置；180° 翻转同样会使旧坐标失效。 */
data class DisplayGeometry(val width: Int, val height: Int, val rotation: Int, val densityDpi: Int)

/** 不持有可变 RectF，后续框选变化不能重新解释已经识别出的坐标。 */
data class ScreenshotMapping(
    val display: DisplayGeometry,
    val left: Int, val top: Int, val right: Int, val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun matchesBitmap(width: Int, height: Int): Boolean = this.width == width && this.height == height

    fun matchesWindow(width: Int, height: Int, x: Int, y: Int): Boolean =
        matchesBitmap(width, height) && left == x && top == y

    fun rect(): Rect = Rect(left, top, right, bottom)

    fun toDisplayRect(local: Rect): Rect? {
        val clipped = Rect(local)
        if (!clipped.intersect(0, 0, width, height)) return null
        clipped.offset(left, top)
        return clipped
    }

    companion object {
        /** 高度不小于此值的整屏截图在坐标复用比对时跳过顶部状态栏与底部手势条。 */
        private const val FULLSCREEN_BAR_GUARD_MIN_HEIGHT = 1000
        private const val FULLSCREEN_TOP_INSET_RATIO = 0.05f
        private const val FULLSCREEN_BOTTOM_INSET_RATIO = 0.03f
        private const val SAMPLE_GRID_AXIS = 128
        private const val BLOCK_GRID = 4
        private const val SIG_PIXEL_DIFF_THRESHOLD = 28
        private const val MAX_GLOBAL_MEAN_DIFF = 5.0f
        private const val MAX_GLOBAL_SIG_DIFF_RATIO = 0.015f
        private const val MAX_BLOCK_SIG_DIFF_RATIO = 0.06f

        /**
         * 校验是否可复用历史 OCR 坐标（Layer 1 pHash 缓存门槛）。
         *
         * 缓存原图以有损 JPEG(90) 落盘，逐像素 `sameAs` 几乎恒为 false；
         * 因此先走无损快速路径，未命中时对裁剪内容区做网格采样 + 4×4 局部块亮度/通道差校验：
         * 容忍 JPEG(90) 压缩与 4:2:0 色度子采样误差，但拒绝任意页面滚动位移或单气泡内容变化。
         */
        fun canReuseCoordinates(
            current: android.graphics.Bitmap,
            cached: android.graphics.Bitmap,
            cachedCrop: Rect?,
            requestedCrop: Rect,
        ): Boolean {
            if (cachedCrop != requestedCrop || current.isRecycled || cached.isRecycled ||
                current.width != cached.width || current.height != cached.height
            ) return false
            val w = current.width
            val h = current.height
            if (w <= 0 || h <= 0) return false
            if (requestedCrop.left < 0 || requestedCrop.top < 0 ||
                requestedCrop.right > w || requestedCrop.bottom > h ||
                requestedCrop.width() <= 0 || requestedCrop.height() <= 0
            ) return false
            if (current.sameAs(cached)) return true

            val isTallFullscreen = requestedCrop.left == 0 && requestedCrop.top == 0 &&
                requestedCrop.right == w && requestedCrop.bottom == h &&
                h >= FULLSCREEN_BAR_GUARD_MIN_HEIGHT
            val left = requestedCrop.left
            val right = requestedCrop.right
            val top = if (isTallFullscreen) (h * FULLSCREEN_TOP_INSET_RATIO).toInt() else requestedCrop.top
            val bottom = if (isTallFullscreen) h - (h * FULLSCREEN_BOTTOM_INSET_RATIO).toInt() else requestedCrop.bottom
            val cw = right - left
            val ch = bottom - top
            if (cw <= 0 || ch <= 0) return false

            val stepX = (cw / SAMPLE_GRID_AXIS).coerceAtLeast(1)
            val stepY = (ch / SAMPLE_GRID_AXIS).coerceAtLeast(1)
            val rowCur = IntArray(cw)
            val rowCac = IntArray(cw)
            val blockSamples = IntArray(BLOCK_GRID * BLOCK_GRID)
            val blockDiffs = IntArray(BLOCK_GRID * BLOCK_GRID)
            var totalSamples = 0
            var totalDiffs = 0
            var sumDiff = 0L

            var y = top
            while (y < bottom) {
                current.getPixels(rowCur, 0, cw, left, y, cw, 1)
                cached.getPixels(rowCac, 0, cw, left, y, cw, 1)
                val by = (((y - top) * BLOCK_GRID) / ch).coerceIn(0, BLOCK_GRID - 1)
                var x = 0
                while (x < cw) {
                    val d = jpegTolerantPixelDiff(rowCur[x], rowCac[x])
                    sumDiff += d
                    totalSamples++
                    val bx = ((x * BLOCK_GRID) / cw).coerceIn(0, BLOCK_GRID - 1)
                    val b = by * BLOCK_GRID + bx
                    blockSamples[b]++
                    if (d > SIG_PIXEL_DIFF_THRESHOLD) {
                        totalDiffs++
                        blockDiffs[b]++
                    }
                    x += stepX
                }
                y += stepY
            }
            if (totalSamples == 0) return false
            val meanDiff = sumDiff.toFloat() / totalSamples
            val globalDiffRatio = totalDiffs.toFloat() / totalSamples
            if (meanDiff > MAX_GLOBAL_MEAN_DIFF || globalDiffRatio > MAX_GLOBAL_SIG_DIFF_RATIO) {
                return false
            }
            for (b in blockSamples.indices) {
                val n = blockSamples[b]
                if (n > 0 && blockDiffs[b].toFloat() / n > MAX_BLOCK_SIG_DIFF_RATIO) {
                    return false
                }
            }
            return true
        }

        private fun jpegTolerantPixelDiff(p1: Int, p2: Int): Int {
            val da = abs((p1 ushr 24) - (p2 ushr 24))
            val r1 = (p1 ushr 16) and 0xFF
            val g1 = (p1 ushr 8) and 0xFF
            val b1 = p1 and 0xFF
            val r2 = (p2 ushr 16) and 0xFF
            val g2 = (p2 ushr 8) and 0xFF
            val b2 = p2 and 0xFF
            val y1 = (77 * r1 + 150 * g1 + 29 * b1) ushr 8
            val y2 = (77 * r2 + 150 * g2 + 29 * b2) ushr 8
            val dy = abs(y1 - y2)
            val maxRgbHalf = maxOf(abs(r1 - r2), abs(g1 - g2), abs(b1 - b2)) ushr 1
            return maxOf(dy, da, maxRgbHalf)
        }

        fun create(display: DisplayGeometry, crop: RectF?, offset: Point = Point()): ScreenshotMapping? {
            val bounds = if (crop == null) Rect(0, 0, display.width, display.height)
                else exactCropBounds(display.width, display.height, crop, offset) ?: return null
            if (bounds.width() <= 0 || bounds.height() <= 0) return null
            return ScreenshotMapping(display, bounds.left, bounds.top, bounds.right, bounds.bottom)
        }

        /** 越界或退化框必须拒绝，不能夹到边缘后把缩小的图片拉回原框。 */
        fun exactCropBounds(width: Int, height: Int, crop: RectF, offset: Point): Rect? {
            if (!crop.left.isFinite() || !crop.top.isFinite() || !crop.right.isFinite() || !crop.bottom.isFinite()) return null
            val rect = Rect(crop.left.toInt(), crop.top.toInt(), crop.right.toInt(), crop.bottom.toInt())
            rect.offset(offset.x, offset.y)
            return rect.takeIf {
                it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height &&
                    it.width() > 0 && it.height() > 0
            }
        }
    }
}

data class CapturedScreen(val bitmap: android.graphics.Bitmap, val display: DisplayGeometry)
