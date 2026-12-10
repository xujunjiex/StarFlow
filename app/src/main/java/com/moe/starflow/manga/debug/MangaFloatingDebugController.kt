package com.moe.starflow.manga.debug

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.moe.starflow.manga.config.MangaModeConfig
import com.moe.starflow.manga.config.PPOcrDefault
import com.moe.starflow.manga.engine.DetectionBridge
import com.moe.starflow.manga.engine.OcrExecution
import com.moe.starflow.manga.engine.PPOcrDebugDetResult
import com.moe.starflow.manga.engine.PPOcrV6Engine
import com.moe.starflow.manga.render.erase.BoundaryPage
import com.moe.starflow.manga.render.erase.EraserFactory
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.MLKitDebugResult
import com.moe.starflow.manga.types.OcrResult
import com.moe.starflow.manga.types.OcrSourceGeometry
import com.moe.starflow.manga.types.RTDetrV2DebugResult
import com.moe.starflow.manga.types.TextRegionGroup
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.manga.types.originalGeometryFrom
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.UiUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 漫画悬浮窗的 service-scoped 调试委托：PP-OCRv5/v6、ML Kit、RT-DETR 调试视图、气泡边界调试，
 * 以及 [MangaDebugPanelController] 窗口与 [MangaDebugSliders] 提示条的生命周期。
 *
 * 所有权：由 [com.moe.starflow.manga.MangaFloatingService] 创建并持有；调试窗口、调试位图与
 * 边界分析 session 全部归本委托，服务 `onDestroy` 调 [release] 统一移除窗口并释放资源。
 * 宿主通过回调提供配置快照（`config` / `cropRect` / 屏幕尺寸 / 翻译代次），委托不反向持有服务。
 */
class MangaFloatingDebugController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val scope: CoroutineScope,
    private val prefs: CustomPreference,
    private val config: () -> MangaModeConfig,
    private val cropRect: () -> RectF?,
    private val screenSize: () -> Size,
    private val dpToPx: (Int) -> Int,
    private val translationGeneration: () -> Long,
    private val translationCancelled: () -> Boolean,
    private val onDismissResultOverlay: () -> Unit,
    private val onBringFloatingBallToFront: () -> Unit,
) {
    companion object {
        /** 沿用服务侧 tag：调试日志的过滤方式保持不变。 */
        private const val TAG = "MangaFloatingService"
    }

    /** 全屏调试覆盖层与折叠状态；窗口由委托独占。 */
    internal val panel = MangaDebugPanelController(
        context, windowManager, onDismissAll = onDismissResultOverlay, onBringFront = onBringFloatingBallToFront
    )

    /** 当前气泡边界调试 session；迟到结果由 [boundaryDebugGeneration] 拒绝。 */
    internal var boundaryDebugSession: BoundaryDebugSession<BoundaryDebugFrame, Bitmap>? = null
    internal val boundaryDebugGeneration = AtomicLong()

    /** 调试开关键切换 / 新截图进入前：撤下边界 session 与调试窗口，避免旧帧继续回填。 */
    fun dismissAll() {
        dismissBoundaryDebug()
        panel.dismiss()
    }

    /**
     * 新翻译帧开始：原逻辑只在存在边界 session 时额外收起面板；
     * 无 session 时仅清理 session（面板保持由新一轮调试视图接管）。
     */
    fun dismissForNewFrame() {
        val hadSession = boundaryDebugSession != null
        dismissBoundaryDebug()
        if (hadSession) panel.dismiss()
    }

    fun dismissBoundaryDebug() {
        MangaDebugSliders.dismissActiveTooltip()
        boundaryDebugGeneration.incrementAndGet()
        boundaryDebugSession?.close()
        boundaryDebugSession = null
    }

    /** 服务销毁：移除全部调试窗口并释放位图 / session。 */
    fun release() {
        dismissBoundaryDebug()
        panel.dismiss()
    }

    fun dismissPanel() = panel.dismiss()

    /** ML Kit 调试识别；调用方保证仅在调试模式下进入。 */
    suspend fun detectWithMLKitDebug(bitmap: Bitmap, language: String): MLKitDebugResult =
        DetectionBridge.detectWithMLKitDebug(bitmap, language)

    /** RT-DETR-V2 调试模式：渲染检测结果到图片上并显示。 */
    fun showRTDetrV2DebugView(bitmap: Bitmap, debugResult: RTDetrV2DebugResult) {
        val debugBitmap = MangaDebugOverlays.renderRTDetrV2DebugOverlay(bitmap, debugResult)
        panel.showDebugOverlay(
            debugBitmap, cropRect(), screenSize(), initialCollapsed = false, errorTag = "RT-DETR-V2 Debug"
        ) { container ->
            val infoLines = listOf(BubbleBoundaryDebugOverlay.describeEraseConfig(prefs.getSharedPreferences())) +
                MangaDebugOverlays.buildRTDetrInfoLines(debugResult, config().keepTextFree)
            val infoPanel = MangaDebugOverlays.createInfoPanelView(context, infoLines)
            container.addView(infoPanel, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM })
            val toggle = MangaDebugOverlays.createToggleButton(context, onToggle = { panel.toggleCollapse() })
            container.addView(toggle, FrameLayout.LayoutParams(dpToPx(48), dpToPx(48)).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                marginEnd = dpToPx(16)
                bottomMargin = dpToPx(16)
            })
            panel.setToggleButton(toggle)
            infoPanel
        }
    }

    /** ML Kit 调试模式：渲染所有识别数据到图片上。 */
    fun showMLKitDebugView(bitmap: Bitmap, result: MLKitDebugResult) {
        val debugBitmap = MangaDebugOverlays.renderMLKitDebugOverlay(bitmap, result)
        panel.showDebugOverlay(
            debugBitmap, cropRect(), screenSize(), initialCollapsed = false, errorTag = "ML Kit Debug"
        ) { container ->
            val infoLines = listOf(BubbleBoundaryDebugOverlay.describeEraseConfig(prefs.getSharedPreferences())) +
                MangaDebugOverlays.buildMLKitInfoLines(result)
            val infoPanel = MangaDebugOverlays.createInfoPanelView(
                context, infoLines,
                scrollable = true, maxHeight = screenSize().height / 2
            )
            container.addView(infoPanel, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM })
            val toggle = MangaDebugOverlays.createToggleButton(context, onToggle = { panel.toggleCollapse() })
            container.addView(toggle, FrameLayout.LayoutParams(dpToPx(48), dpToPx(48)).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                marginEnd = dpToPx(16)
                bottomMargin = dpToPx(16)
            })
            panel.setToggleButton(toggle)
            infoPanel
        }
    }

    /** PP-OCRv5 调试模式：渲染检测 + 识别 + 合并结果并显示。 */
    fun showPPOcrV5DebugView(
        bitmap: Bitmap,
        ocrResult: OcrResult,
        mergedRegions: List<TextRegionGroup>,
        debugDet: PPOcrDebugDetResult? = null,
    ) {
        val debugBitmap = MangaDebugOverlays.renderPPOcrV5DebugWithMerge(
            bitmap, ocrResult, mergedRegions, debugDet, prefs.getFloat("ppocr_text_score_thresh", 0.5f)
        )
        panel.showDebugOverlay(
            debugBitmap, cropRect(), screenSize(), initialCollapsed = true, errorTag = "PP-OCRv5 Debug"
        ) { container ->
            val recDebug = ocrResult.recDebug
            val discCount = debugDet?.discardedBoxes?.size ?: 0
            val scoreDisc = recDebug?.discardedReasons?.count { it == "score" } ?: 0
            val contentDisc = recDebug?.discardedReasons?.count { it != "score" } ?: 0
            val infoLines = MangaDebugOverlays.buildPPOcrInfoLines(
                headerLines = listOf(
                    "PP-OCRv5 调试模式 | 检测: ${ocrResult.boxes.size}  检测丢弃: $discCount  识别丢弃: $scoreDisc  内容丢弃: $contentDisc  输出: ${ocrResult.texts.size}  合并: ${mergedRegions.size}区域",
                    BubbleBoundaryDebugOverlay.describeEraseConfig(prefs.getSharedPreferences())
                ),
                ocrResult = ocrResult,
                mergedRegions = mergedRegions,
                detDiscardBoxes = debugDet?.discardedBoxes ?: emptyList(),
                detDiscardScores = debugDet?.discardedScores ?: emptyList(),
                detDiscardReasons = debugDet?.discardedReasons ?: emptyList(),
                prefs = prefs,
                detBoxKey = "ppocr_det_box_thresh", detBoxDefault = 0.3f,
                unclipKey = "ppocr_det_unclip_ratio",
                textKey = "ppocr_text_score_thresh", textDefault = 0.5f
            )
            val infoPanel = MangaDebugOverlays.createInfoPanelView(
                context, infoLines, scrollable = true, maxHeight = screenSize().height / 2
            )
            val slidersView = MangaDebugSliders.createPPOcrParamSlidersView(prefs, context)
            val foldableContent = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            foldableContent.addView(slidersView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            foldableContent.addView(infoPanel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            foldableContent.visibility = View.GONE  // 默认折叠
            container.addView(foldableContent, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM })
            val toggle = MangaDebugOverlays.createToggleButton(context, onToggle = { panel.toggleCollapse() })
            toggle.text = "▲"  // 初始折叠
            container.addView(toggle, FrameLayout.LayoutParams(dpToPx(48), dpToPx(48)).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                marginEnd = dpToPx(16)
                bottomMargin = dpToPx(16)
            })
            panel.setToggleButton(toggle)
            foldableContent
        }
    }

    /** PP-OCRv6 调试模式：渲染检测 + 识别 + 合并结果并显示。 */
    fun showPPOcrV6DebugView(
        bitmap: Bitmap,
        ocrResult: OcrResult,
        mergedRegions: List<TextRegionGroup>,
        debugDet: PPOcrDebugDetResult? = null,
    ) {
        val debugBitmap = MangaDebugOverlays.renderPPOcrV6DebugWithMerge(
            bitmap, ocrResult, mergedRegions, debugDet,
            prefs.getFloat("ppocrv6_text_score", PPOcrDefault.TEXT_SCORE_THRESH),
        )
        panel.showDebugOverlay(
            debugBitmap, cropRect(), screenSize(), initialCollapsed = true, errorTag = "PP-OCRv6 Debug"
        ) { container ->
            val recDebug = ocrResult.recDebug
            val discCount = debugDet?.discardedBoxes?.size ?: 0
            val scoreDisc = recDebug?.discardedReasons?.count { it == "score" } ?: 0
            val contentDisc = recDebug?.discardedReasons?.count { it != "score" } ?: 0
            val infoLines = MangaDebugOverlays.buildPPOcrInfoLines(
                headerLines = listOf(
                    "PP-OCRv6 调试模式 | det尺寸: ${PPOcrV6Engine.lastDetSize}",
                    "检测: ${ocrResult.boxes.size}  丢弃: $discCount  识别丢: $scoreDisc  内容丢: $contentDisc  输出: ${ocrResult.texts.size}  合并: ${mergedRegions.size}",
                    BubbleBoundaryDebugOverlay.describeEraseConfig(prefs.getSharedPreferences())
                ),
                ocrResult = ocrResult,
                mergedRegions = mergedRegions,
                detDiscardBoxes = debugDet?.discardedBoxes ?: emptyList(),
                detDiscardScores = debugDet?.discardedScores ?: emptyList(),
                detDiscardReasons = debugDet?.discardedReasons ?: emptyList(),
                prefs = prefs,
                detBoxKey = "ppocrv6_det_box_thresh", detBoxDefault = PPOcrDefault.DET_BOX_THRESH_V6,
                unclipKey = "ppocrv6_det_unclip_ratio",
                textKey = "ppocrv6_text_score", textDefault = PPOcrDefault.TEXT_SCORE_THRESH
            )
            val infoPanel = MangaDebugOverlays.createInfoPanelView(
                context, infoLines, scrollable = true, maxHeight = screenSize().height / 2
            )
            val slidersView = MangaDebugSliders.createPPOcrV6ParamSlidersView(prefs, context)
            slidersView.visibility = View.GONE  // 参数面板默认隐藏
            container.addView(slidersView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM
                bottomMargin = dpToPx(80)  // 给 info 面板留空间
            })
            container.addView(infoPanel, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM })
            // 两个折叠按钮：📊信息 / ⚙参数（右下角，左右排列，无背景）
            val btnSize = dpToPx(36)
            val margin = dpToPx(12)
            val toggleButton = android.widget.TextView(context).apply {
                text = "📊"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(Color.argb(220, 255, 255, 255))
                isClickable = true; isFocusable = true
                setOnClickListener {
                    infoPanel.visibility = if (infoPanel.visibility == View.GONE) View.VISIBLE else View.GONE
                    text = "📊"
                }
            }
            container.addView(toggleButton, FrameLayout.LayoutParams(btnSize, btnSize).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                marginEnd = margin
                bottomMargin = margin
            })
            val paramsToggle = android.widget.TextView(context).apply {
                text = "⚙"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(Color.argb(220, 255, 255, 255))
                isClickable = true; isFocusable = true
                setOnClickListener {
                    slidersView.visibility = if (slidersView.visibility == View.GONE) View.VISIBLE else View.GONE
                }
            }
            container.addView(paramsToggle, FrameLayout.LayoutParams(btnSize, btnSize).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                marginEnd = margin + btnSize + 2
                bottomMargin = margin
            })
            toggleButton.text = "▼"  // 初始显示（原实现 addView 后设置）
            panel.setToggleButton(toggleButton)
            infoPanel
        }
    }

    /**
     * 气泡边界调试：分析、分层合成与过期帧拒绝都沿用原服务实现。
     * session 归本委托创建 / 更新 / 关闭，服务不另持平行状态。
     */
    suspend fun showBubbleBoundaryDebug(
        bitmap: Bitmap,
        mergedRegions: List<TextRegionGroup>,
        engine: DetEngine,
        geometry: OcrSourceGeometry?,
    ) {
        // Clear existing windows before creating this session. Its first publication must not invalidate itself.
        onDismissResultOverlay()
        val frame = boundaryDebugGeneration.get()
        val generation = translationGeneration()
        val screen = screenSize()
        val crop = cropRect()?.let { RectF(it) }
        val groups = BubbleBoundaryDebugOverlay.groups(mergedRegions)
        val requestJob = currentCoroutineContext()[Job]
        val debugKey = if (engine == DetEngine.PP_OCR_V6) "PPOcrV6_Debug_View" else "PPOcrV5_Debug_View"
        fun current() = boundaryDebugGeneration.get() == frame && translationGeneration() == generation &&
            !translationCancelled() && config().detEngine == engine && prefs.getBoolean(debugKey, false) &&
            prefs.getBoolean(BubbleBoundaryDebugOverlay.KEY_ENABLED, false)
        val options = AtomicReference(BoundaryDebugOptions())
        var shown = false
        var page: BoundaryPage? = null
        var methodLabel: String = BubbleBoundaryDebugOverlay.METHOD_ALGO
        boundaryDebugSession = BoundaryDebugSession.start(
            scope, current(), ::current,
            prepare = {
                fun check() {
                    requestJob?.ensureActive()
                    OcrExecution.checkCancellation()
                    if (!current()) throw CancellationException("Boundary debug frame expired")
                }
                check()
                val source = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                try {
                    val debugRegions = mergedRegions.map { group ->
                        TranslatedBubble(group.rect, group.texts.joinToString(""), "debug", Color.WHITE, group.fontSize, group.direction,
                            originalGeometry = geometry?.let { group.originalGeometryFrom(it) })
                    }
                    val analysis = BubbleBoundaryDebugOverlay.analyzePageForDebug(
                        context = context,
                        source = source,
                        groups = groups,
                        regions = debugRegions,
                        prefs = prefs.getSharedPreferences(),
                        check = ::check
                    )
                    methodLabel = analysis.methodLabel
                    val result = analysis.page
                        ?: throw IllegalStateException("${analysis.methodLabel}: ${analysis.statusLabel}")
                    page = result
                    BoundaryDebugFrame(source, result, analysis.erasePlan)
                } catch (e: Throwable) { source.recycle(); throw e }
            },
            render = { data, layer ->
                val job = currentCoroutineContext()[Job]
                val check = {
                    job?.ensureActive()
                    if (!current()) throw CancellationException("Boundary debug frame expired")
                }
                val started = System.nanoTime()
                val livePrefs = prefs.getSharedPreferences()
                val overlay = BubbleBoundaryDebugOverlay.render(
                    data.source,
                    data.page,
                    layer,
                    options.get(),
                    data.erasePlan,
                    EraserFactory.fillModeFromPrefs(livePrefs),
                    EraserFactory.edgeConfigFromPrefs(livePrefs),
                    check
                )
                var display: Bitmap? = null
                var completed = false
                try {
                    check()
                    display = MangaDebugOverlays.applyCropDimming(overlay, crop, screen)
                    check()
                    LogCollector.d(TAG, "BoundaryDebug compose layer=$layer ms=${(System.nanoTime() - started) / 1_000_000.0}")
                    completed = true
                    display
                } catch (e: Throwable) {
                    if (display !== overlay) display?.recycle()
                    throw e
                } finally { if (display !== overlay || !completed) overlay.recycle() }
            },
            publish = { display ->
                if (shown) panel.replacePreparedBitmap(display) else {
                    panel.showDebugOverlay(display, null, screen, false, "Bubble boundary", preparedDisplay = true,
                        dismissExisting = false, onDismiss = ::dismissBoundaryDebug) { container ->
                        var currentLayers = BoundaryDebugLayers.load(prefs.getSharedPreferences())
                        val eraseSliders = MangaDebugSliders.createEraseParamSlidersView(
                            prefs = prefs,
                            context = context,
                            readerDark = null,
                            onEraseEdgeChanged = { boundaryDebugSession?.select(currentLayers) }
                        ).apply { visibility = View.GONE }
                        container.addView(eraseSliders, FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            gravity = Gravity.BOTTOM
                            bottomMargin = dpToPx(56)
                        })
                        val slidersToggle = android.widget.TextView(context).apply {
                            text = "⚙"
                            textSize = 15f
                            gravity = Gravity.CENTER
                            setTextColor(Color.WHITE)
                            setBackgroundColor(0xFF2B2B32.toInt())
                            isClickable = true; isFocusable = true
                            setOnClickListener {
                                MangaDebugSliders.dismissActiveTooltip()
                                eraseSliders.visibility = if (eraseSliders.visibility == View.GONE) {
                                    View.VISIBLE
                                } else {
                                    View.GONE
                                }
                            }
                        }
                        container.addView(slidersToggle, FrameLayout.LayoutParams(dpToPx(38), dpToPx(38)).apply {
                            gravity = Gravity.BOTTOM or Gravity.END
                            marginEnd = dpToPx(12)
                            bottomMargin = dpToPx(60)
                        })
                        val controls = BubbleBoundaryDebugControls(context, page!!,
                            onSelection = { layers, selected ->
                                currentLayers = layers
                                BoundaryDebugLayers.save(prefs.getSharedPreferences(), layers)
                                options.set(selected)
                                boundaryDebugSession?.select(layers)
                            }, onClose = { onDismissResultOverlay() }, initialLayers = currentLayers)
                        container.addView(controls, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.BOTTOM })
                        controls
                    }
                    shown = true
                    if (current()) {
                        LogCollector.d(TAG, BubbleBoundaryDebugOverlay.summary(page!!, methodLabel))
                        BubbleBoundaryDebugOverlay.details(page!!, methodLabel).drop(1).forEach { LogCollector.d(TAG, "BoundaryDebug $it") }
                    }
                }
            },
            discard = { it.recycle() }, dispose = { it.source.recycle() },
            onFailure = { failure ->
                LogCollector.e(TAG, "Boundary debug composition failed", failure)
                if (failure !is CancellationException && !failure.message.isNullOrBlank()) {
                    UiUtils.showToast(context, failure.message!!)
                }
                panel.dismiss()
            },
            initialLayers = BoundaryDebugLayers.load(prefs.getSharedPreferences())
        )
    }
}
