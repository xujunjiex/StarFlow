package com.moe.starflow.translate.autotranslate

import android.graphics.RectF
import com.moe.starflow.utils.PixelCompare

/**
 * 游戏手动模式第一层缓存（同画面像素快检）：
 * 仅持有下采样后的 `IntArray`（≤64k 像素，不持有 Bitmap），
 * 当框选区域、语向、OCR 引擎一致且像素差异未超阈值时直接跳过 OCR 与 API。
 */
internal class GameManualFrameCache {

    data class Hit(
        val sourceText: String,
        val translatedText: String,
    )

    private data class Snapshot(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        val cropRect: RectF?,
        val sourceLang: String,
        val targetLang: String,
        val ocrEngine: Int,
        val sourceText: String,
        val translatedText: String,
    )

    private val lock = Any()
    private var last: Snapshot? = null

    fun match(
        sampled: PixelCompare.SampledPixels,
        cropRect: RectF?,
        sourceLang: String,
        targetLang: String,
        ocrEngine: Int,
        diffThreshold: Float,
    ): Hit? {
        val snap = synchronized(lock) { last } ?: return null
        if (snap.width != sampled.width || snap.height != sampled.height) return null
        if (snap.ocrEngine != ocrEngine) return null
        if (!snap.sourceLang.equals(sourceLang, ignoreCase = true)) return null
        if (!snap.targetLang.equals(targetLang, ignoreCase = true)) return null
        if (!sameCrop(snap.cropRect, cropRect)) return null
        val cmp = PixelCompare.comparePixels(
            snap.pixels,
            sampled.pixels,
            sampled.width,
            sampled.height,
            diffThreshold = diffThreshold,
            earlyExit = true,
        )
        return if (cmp.isSimilar) Hit(snap.sourceText, snap.translatedText) else null
    }

    fun record(
        sampled: PixelCompare.SampledPixels,
        cropRect: RectF?,
        sourceLang: String,
        targetLang: String,
        ocrEngine: Int,
        sourceText: String,
        translatedText: String,
    ) {
        if (sourceText.isBlank() || translatedText.isBlank()) return
        synchronized(lock) {
            last = Snapshot(
                pixels = sampled.pixels,
                width = sampled.width,
                height = sampled.height,
                cropRect = cropRect?.let { RectF(it) },
                sourceLang = sourceLang,
                targetLang = targetLang,
                ocrEngine = ocrEngine,
                sourceText = sourceText,
                translatedText = translatedText,
            )
        }
    }

    fun clear() {
        synchronized(lock) { last = null }
    }

    private fun sameCrop(a: RectF?, b: RectF?): Boolean {
        if (a == null && b == null) return true
        if (a == null || b == null) return false
        return a.left.toInt() == b.left.toInt() &&
            a.top.toInt() == b.top.toInt() &&
            a.right.toInt() == b.right.toInt() &&
            a.bottom.toInt() == b.bottom.toInt()
    }
}
