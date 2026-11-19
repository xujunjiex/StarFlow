package com.moe.starflow.manga.render.erase

import android.content.Context
import android.graphics.Bitmap
import com.moe.starflow.R
import com.moe.starflow.manga.engine.BubblePopDetectResult
import com.moe.starflow.manga.engine.BubblePopMaskDetector
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.UiUtils

/**
 * 渲染前解析本次应使用的擦除器与 BubblePop 掩膜。
 *
 * 硬性规范：
 * - 总开关关闭或查看原文时：`eraser = null, bubbleMask = null`（不加载、不推理模型）。
 * - 模型开关关闭时：`eraser = EraserFactory.fromMode(eraseMode), bubbleMask = null`（走原纯算法路径）。
 * - 模型开关开启时：
 *   - 仅在模型成功产出可用气泡掩膜时返回 `(eraser, maskPage)`；
 *   - 模型未下载/文件损坏、推理异常、或整页无可用气泡掩膜时：记录 [LogCollector]、每页最多弹一次 Toast，
 *     并返回 `eraser = null, bubbleMask = null`（回退原始 overlay 显示译文，**绝不静默切换回纯算法**）。
 */
object BubblePopRenderHelper {

    private const val TAG = "BubblePopRender"
    private const val MAX_NOTIFIED_KEYS = 64
    private val notifiedPageKeys = LinkedHashSet<String>()

    data class EraseSelection(
        val eraser: BubbleEraser?,
        val bubbleMask: BubbleMaskPage?
    )

    /**
     * 为单张待渲染位图解析擦除器与 BubblePop 掩膜（适用于悬浮窗、阅读器等直接持有渲染源图的路径）。
     */
    fun resolveForBitmap(
        context: Context,
        sourceBitmap: Bitmap,
        regions: List<TranslatedBubble>,
        eraseMode: Int,
        bubbleModel: Boolean,
        useOriginalText: Boolean = false,
        complete: Boolean = true,
        pageKey: String = defaultPageKey(sourceBitmap),
        showToastOnFailure: Boolean = true,
        check: () -> Unit = {}
    ): EraseSelection {
        if (useOriginalText || eraseMode == EraserFactory.MODE_OFF) {
            return EraseSelection(eraser = null, bubbleMask = null)
        }
        val configuredEraser = EraserFactory.fromMode(eraseMode)
            ?: return EraseSelection(eraser = null, bubbleMask = null)
        if (!bubbleModel) {
            return EraseSelection(eraser = configuredEraser, bubbleMask = null)
        }
        // 流式/分批中间态不执行擦除，也不提前触发模型推理或失败提示；同时置 eraser=null 防止落入纯算法
        if (!complete || regions.isEmpty()) {
            return EraseSelection(eraser = null, bubbleMask = null)
        }

        return when (val detectResult = BubblePopMaskDetector.detect(context, sourceBitmap, check)) {
            is BubblePopDetectResult.Unavailable -> {
                notifyFailure(
                    context = context,
                    pageKey = pageKey,
                    msgRes = R.string.manga_bubble_model_unavailable,
                    logMsg = "BubblePop 模型未下载或不可用 (page=$pageKey)",
                    showToast = showToastOnFailure
                )
                EraseSelection(eraser = null, bubbleMask = null)
            }
            is BubblePopDetectResult.Failed -> {
                notifyFailure(
                    context = context,
                    pageKey = pageKey,
                    msgRes = R.string.manga_bubble_model_failed,
                    logMsg = "BubblePop 模型推理失败 (page=$pageKey): ${detectResult.error.message}",
                    error = detectResult.error,
                    showToast = showToastOnFailure
                )
                EraseSelection(eraser = null, bubbleMask = null)
            }
            is BubblePopDetectResult.Empty -> {
                notifyFailure(
                    context = context,
                    pageKey = pageKey,
                    msgRes = R.string.manga_bubble_model_empty,
                    logMsg = "BubblePop 输出掩膜为空 (page=$pageKey)",
                    showToast = showToastOnFailure
                )
                EraseSelection(eraser = null, bubbleMask = null)
            }
            is BubblePopDetectResult.Success -> {
                validateMaskForRegions(
                    context = context,
                    maskPage = detectResult.page,
                    regions = regions,
                    configuredEraser = configuredEraser,
                    pageKey = pageKey,
                    showToastOnFailure = showToastOnFailure,
                    check = check
                )
            }
        }
    }

    /**
     * 为已有检测结果（例如全图检测后按需裁剪）校验并生成 [EraseSelection]。
     */
    internal fun resolveFromDetectResult(
        context: Context,
        detectResult: BubblePopDetectResult,
        cropRect: BoundaryRoi? = null,
        regions: List<TranslatedBubble>,
        eraseMode: Int,
        pageKey: String,
        showToastOnFailure: Boolean = true,
        check: () -> Unit = {}
    ): EraseSelection {
        val configuredEraser = EraserFactory.fromMode(eraseMode)
            ?: return EraseSelection(eraser = null, bubbleMask = null)
        return when (detectResult) {
            is BubblePopDetectResult.Unavailable -> {
                notifyFailure(
                    context = context,
                    pageKey = pageKey,
                    msgRes = R.string.manga_bubble_model_unavailable,
                    logMsg = "BubblePop 模型未下载或不可用 (page=$pageKey)",
                    showToast = showToastOnFailure
                )
                EraseSelection(eraser = null, bubbleMask = null)
            }
            is BubblePopDetectResult.Failed -> {
                notifyFailure(
                    context = context,
                    pageKey = pageKey,
                    msgRes = R.string.manga_bubble_model_failed,
                    logMsg = "BubblePop 模型推理失败 (page=$pageKey): ${detectResult.error.message}",
                    error = detectResult.error,
                    showToast = showToastOnFailure
                )
                EraseSelection(eraser = null, bubbleMask = null)
            }
            is BubblePopDetectResult.Empty -> {
                notifyFailure(
                    context = context,
                    pageKey = pageKey,
                    msgRes = R.string.manga_bubble_model_empty,
                    logMsg = "BubblePop 输出掩膜为空 (page=$pageKey)",
                    showToast = showToastOnFailure
                )
                EraseSelection(eraser = null, bubbleMask = null)
            }
            is BubblePopDetectResult.Success -> {
                val targetMask = if (cropRect != null) {
                    detectResult.page.crop(cropRect.left, cropRect.top, cropRect.right, cropRect.bottom)
                } else {
                    detectResult.page
                }
                if (!targetMask.hasMask) {
                    notifyFailure(
                        context = context,
                        pageKey = pageKey,
                        msgRes = R.string.manga_bubble_model_empty,
                        logMsg = "BubblePop 裁剪区域掩膜为空 (page=$pageKey)",
                        showToast = showToastOnFailure
                    )
                    return EraseSelection(eraser = null, bubbleMask = null)
                }
                validateMaskForRegions(
                    context = context,
                    maskPage = targetMask,
                    regions = regions,
                    configuredEraser = configuredEraser,
                    pageKey = pageKey,
                    showToastOnFailure = showToastOnFailure,
                    check = check
                )
            }
        }
    }

    private fun validateMaskForRegions(
        context: Context,
        maskPage: BubbleMaskPage,
        regions: List<TranslatedBubble>,
        configuredEraser: BubbleEraser,
        pageKey: String,
        showToastOnFailure: Boolean,
        check: () -> Unit
    ): EraseSelection {
        val hasGeometry = regions.any { it.originalGeometry?.isReliable == true }
        if (hasGeometry) {
            val boundaryPage = BubblePopBoundaryAdapter.build(
                width = maskPage.width,
                height = maskPage.height,
                regions = regions,
                maskPage = maskPage,
                check = check
            )
            if (boundaryPage.results.none { it.reason == BoundaryReason.ACCEPTED }) {
                notifyFailure(
                    context = context,
                    pageKey = pageKey,
                    msgRes = R.string.manga_bubble_model_empty,
                    logMsg = "BubblePop 未识别到覆盖达标的可用气泡 (page=$pageKey, groups=${boundaryPage.results.size})",
                    showToast = showToastOnFailure
                )
                return EraseSelection(eraser = null, bubbleMask = null)
            }
        }
        return EraseSelection(eraser = configuredEraser, bubbleMask = maskPage)
    }

    private fun notifyFailure(
        context: Context,
        pageKey: String,
        msgRes: Int,
        logMsg: String,
        error: Throwable? = null,
        showToast: Boolean = true
    ) {
        if (error != null) {
            LogCollector.e(TAG, logMsg, error)
        } else {
            LogCollector.w(TAG, logMsg)
        }
        if (!showToast) return
        val shouldToast = synchronized(notifiedPageKeys) {
            val key = "$pageKey:$msgRes"
            if (notifiedPageKeys.contains(key)) {
                false
            } else {
                if (notifiedPageKeys.size >= MAX_NOTIFIED_KEYS) {
                    val it = notifiedPageKeys.iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                notifiedPageKeys.add(key)
                true
            }
        }
        if (shouldToast) {
            runCatching {
                UiUtils.showToast(context, context.getString(msgRes), isShort = true)
            }
        }
    }

    fun clearNotifiedPages() {
        synchronized(notifiedPageKeys) {
            notifiedPageKeys.clear()
        }
    }

    private fun defaultPageKey(bitmap: Bitmap): String =
        "bmp:${bitmap.width}x${bitmap.height}:${bitmap.generationId}"
}
