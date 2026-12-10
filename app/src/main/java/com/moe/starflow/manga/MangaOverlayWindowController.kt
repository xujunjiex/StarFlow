package com.moe.starflow.manga

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.moe.starflow.R
import com.moe.starflow.manga.config.MangaModeConfig
import com.moe.starflow.manga.config.MangaOverlayBgStyle
import com.moe.starflow.manga.config.renderTextDirection
import com.moe.starflow.manga.config.TranslationTextRules
import com.moe.starflow.manga.render.OverlayRenderer
import com.moe.starflow.manga.render.erase.EraseRenderContext
import com.moe.starflow.manga.render.erase.EraserFactory
import com.moe.starflow.manga.render.erase.PersistedEraseSnapshot
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.translate.screenshot.AlignedResultGuard
import com.moe.starflow.translate.screenshot.OverlayWindow
import com.moe.starflow.translate.screenshot.ScreenshotMapping
import com.moe.starflow.translate.widget.TranslationResultView
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.DisplaySize
import com.moe.starflow.utils.FloatingWindowOps
import com.moe.starflow.utils.FontSync
import com.moe.starflow.utils.LogCollector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.concurrent.atomic.AtomicLong

/**
 * service-scoped 结果覆盖层与复制模式控制器。
 *
 * 所有权：`MangaFloatingService` 创建并持有本类；结果窗口、缓存窗口、文本直出窗口、复制按钮与
 * 气泡点击层都由本类登记，[release] 统一移除并回收源图。服务只传窗口环境与显式回调，
 * 不把 `Service` 实例泄漏给窗口内部实现。
 *
 * ⚠️ 窗口准入/移除必须走 [isResultOverlayAdded] + [FloatingWindowOps.isViewInWindow]，不能只看
 * `isAttachedToWindow`：`addView()` 同步登记到 `WindowManagerGlobal.mViews`，首帧前仍为 false。
 */
class MangaOverlayWindowController(
    private val host: Host,
) {

    /** 服务侧需要提供的窗口环境与行为回调；状态仍由服务/本类各自单点持有。 */
    interface Host {
        val overlayContext: Context
        val overlayWindowManager: WindowManager
        val overlayScope: CoroutineScope
        val overlayPrefs: CustomPreference
        fun overlayConfig(): MangaModeConfig
        fun overlayMapping(): ScreenshotMapping?
        fun isTranslationRunning(): Boolean
        fun isTranslationCancelled(): Boolean
        fun isAutoTranslateActive(): Boolean
        fun dp(value: Int): Int
        fun screenSize(): android.util.Size
        fun hasCropSelection(): Boolean
        fun bringBallToFront()
        fun onDisplayGeometryInvalid()
        fun dismissDebugBoundary()
        fun dismissDebugPanel()
        fun onStopTranslationDialog()
        fun retranslateCurrentPage()
        fun requestForceRefresh()
        fun dismissProgress()
        fun showImmediateStatus(text: String)
        fun onResultClosed()
        fun onCacheOverlayClosed()
    }

    private companion object {
        const val TAG = "MangaOverlayWindow"
    }

    private val context: Context get() = host.overlayContext
    private val windowManager: WindowManager get() = host.overlayWindowManager
    private val scope: CoroutineScope get() = host.overlayScope

    // ---------- 结果覆盖层 ----------

    internal val resultOverlayImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER
    }
    internal val resultOverlayView = FrameLayout(context).apply {
        setBackgroundColor(Color.argb(180, 0, 0, 0))
        addView(
            resultOverlayImage,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }
    private val resultOverlayParams = WindowManager.LayoutParams().apply {
        type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        format = PixelFormat.RGBA_8888
        flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        width = WindowManager.LayoutParams.MATCH_PARENT
        height = WindowManager.LayoutParams.MATCH_PARENT
        gravity = Gravity.START or Gravity.TOP
    }

    /** `resultOverlayView` 是否已注册到 WindowManager（addView 后立即为 true，removeView 后归 false）。 */
    internal var isResultOverlayAdded = false
        private set

    /** 结果浮层当前用的窗口几何（框选模式 = crop 矩形；全屏 = 屏幕尺寸）。null = 窗口未在。 */
    private var overlayGeometry: Rect? = null

    internal var isResultShowing = false
        private set

    internal var isTextResultShowing = false
        private set

    /** 渲染代次：防慢速流式局部渲染晚于批次/终稿/关闭结果回填覆盖。 */
    private val overlayRenderEpoch = AtomicLong(0L)

    private var shownMapping: ScreenshotMapping? = null

    // 文本直出结果窗口（图片接口只返回文本时）
    private var textResultView: TranslationResultView? = null
    private var textResultParams: WindowManager.LayoutParams? = null

    // 缓存回显窗口
    private var cacheOverlayContainer: FrameLayout? = null
    private var cacheOverlayImage: ImageView? = null

    // ---------- 原文/译文切换与复制模式 ----------

    internal var isCopyMode = false
        private set
    private var copyOriginalMode = false // false=译文, true=原文
    private var copyClickLayer: FrameLayout? = null
    private val copyBubbleViews = mutableListOf<View>()
    internal var copyButtonsContainer: LinearLayout? = null
        private set

    private var toggleSegOriginal: TextView? = null
    private var toggleSegTranslation: TextView? = null

    /** 当前显示的翻译气泡（非缓存）；复制模式与原文切换共用。 */
    private var currentShowBubbles: List<TranslatedBubble> = emptyList()

    /** 当前显示结果定稿的擦除快照（切换原文/译文时直接复用，不重新推理或计算）。 */
    private var currentEraseSnapshot: PersistedEraseSnapshot? = null

    @Volatile
    private var currentOriginalBitmap: Bitmap? = null

    private var renderToggleJob: Job? = null

    // 缓存命中回显的文本，供复制模式使用
    private var lastCacheBubbleRects: String? = null
    private var cachedOriginalTextList: List<String> = emptyList()
    private var cachedTranslatedTextList: List<String> = emptyList()

    val isAnyShowing: Boolean get() = isResultShowing || isTextResultShowing

    // ---------- 渲染代次 ----------

    fun nextRenderEpoch(): Long = overlayRenderEpoch.incrementAndGet()

    fun isRenderEpochCurrent(epoch: Long): Boolean = epoch == overlayRenderEpoch.get()

    fun invalidatePendingRenders() {
        overlayRenderEpoch.incrementAndGet()
    }

    // ---------- 结果内容归属 ----------

    /** 终稿/分批渲染成功后登记气泡、擦除快照并持有一份独立源图（用于原文切换重渲染）。 */
    internal fun recordShownFrame(
        bubbles: List<TranslatedBubble>,
        eraseSnapshot: PersistedEraseSnapshot?,
        source: Bitmap,
        replaceEraseSnapshot: Boolean = true,
    ) {
        currentShowBubbles = bubbles
        if (replaceEraseSnapshot) currentEraseSnapshot = eraseSnapshot
        currentOriginalBitmap?.recycle()
        currentOriginalBitmap = source.copy(Bitmap.Config.ARGB_8888, false)
    }

    /** 缓存命中：重建的气泡、擦除快照、复制模式文本都来自同一次缓存记录。 */
    internal fun recordCachedFrame(
        bubbles: List<TranslatedBubble>,
        eraseSnapshot: PersistedEraseSnapshot?,
        source: Bitmap,
        bubbleRects: String?,
        originals: List<String>,
        translations: List<String>,
    ) {
        currentShowBubbles = bubbles
        currentEraseSnapshot = eraseSnapshot
        currentOriginalBitmap?.recycle()
        currentOriginalBitmap = source.copy(Bitmap.Config.ARGB_8888, false)
        lastCacheBubbleRects = bubbleRects
        cachedOriginalTextList = originals
        cachedTranslatedTextList = translations
    }

    // ---------- 结果窗口 ----------

    @SuppressLint("ClickableViewAccessibility")
    fun showResultOverlay(
        bitmap: Bitmap,
        fromCache: Boolean = false,
        showCopyButton: Boolean = true,
    ): Boolean {
        val mapping = host.overlayMapping()
        if (host.isTranslationCancelled() || mapping == null ||
            mapping.display != DisplaySize.geometry(context) ||
            !mapping.matchesBitmap(bitmap.width, bitmap.height)
        ) {
            bitmap.recycle()
            host.onDisplayGeometryInvalid()
            return false
        }
        bitmap.density = Bitmap.DENSITY_NONE
        if (fromCache) {
            if (isResultShowing || isResultOverlayAdded || isViewInWindow(resultOverlayView)) {
                dismissResultOverlay()
            }
            showCacheOverlay(bitmap, mapping)
            return true
        }

        // ⚠️ 原地更新只有在窗口几何没变、且窗口确实登记在同一帧映射上时才能用：
        // 旋转/框选↔全屏切换后直接换图会让新图被压进旧窗口。
        val desired = mapping.rect()
        val overlayInWindow = isResultOverlayAdded && isViewInWindow(resultOverlayView)
        if (isResultShowing && overlayInWindow && desired == overlayGeometry && shownMapping === mapping) {
            updateOverlayInPlace(bitmap, showCopyButton)
            return true
        }

        if (isResultShowing || isResultOverlayAdded || isViewInWindow(resultOverlayView)) {
            dismissResultOverlay(invalidatePendingRenders = false)
        }

        OverlayWindow.setBitmapInPixels(resultOverlayImage, bitmap)
        // touch listener 放在 ImageView 上（FrameLayout 最底层子 View），
        // 按钮作为更上层子 View 先收到触摸，不会被打断
        resultOverlayImage.setOnTouchListener { _, event ->
            if (isCopyMode) {
                false // 复制模式穿透
            } else {
                if (event.action == MotionEvent.ACTION_UP) {
                    if (host.isTranslationRunning() && !host.isTranslationCancelled()) {
                        host.onStopTranslationDialog()
                    } else {
                        dismissResultOverlay()
                    }
                }
                true
            }
        }

        // 框选模式下，结果只显示在框选区域内
        val params = if (mapping.left != 0 || mapping.top != 0 ||
            mapping.width != mapping.display.width || mapping.height != mapping.display.height
        ) {
            val crop = mapping.rect()
            OverlayWindow.fullDisplayParams().apply {
                width = crop.width()
                height = crop.height()
                gravity = Gravity.LEFT or Gravity.TOP
                x = crop.left
                y = crop.top
            }
        } else {
            // 全屏模式：overlay 精确覆盖全屏
            LogCollector.d(
                TAG,
                "showResultOverlay: 图=${DisplaySize.describe(bitmap.width, bitmap.height)} " +
                    "屏幕=${DisplaySize.describe(host.screenSize().width, host.screenSize().height)} " +
                    "模式=${if (host.hasCropSelection()) "框选" else "全屏"}",
            )
            OverlayWindow.fullDisplayParams()
        }
        resultOverlayImage.scaleType = ImageView.ScaleType.CENTER
        windowManager.addView(resultOverlayView, params)
        isResultOverlayAdded = true
        overlayGeometry = desired
        shownMapping = mapping
        isResultShowing = true
        AlignedResultGuard(resultOverlayView, mapping) {
            if (shownMapping === mapping && resultOverlayView.isAttachedToWindow) host.onDisplayGeometryInvalid()
        }
        logOverlayLayout(resultOverlayView, bitmap.width, bitmap.height)

        host.bringBallToFront()
        if (showCopyButton) {
            showCopyButtons()
        }
        return true
    }

    /** 几何一致时的原地换图；终稿必须补出复制按钮，不能依赖上一次是否已显示。 */
    private fun updateOverlayInPlace(bitmap: Bitmap, showCopyButton: Boolean) {
        val old = (resultOverlayImage.drawable as? BitmapDrawable)?.bitmap
        OverlayWindow.setBitmapInPixels(resultOverlayImage, bitmap)
        if (old != null && old !== bitmap) old.recycle()
        if (showCopyButton) {
            showCopyButtons()
        }
    }

    fun dismissResultOverlay(invalidatePendingRenders: Boolean = true) {
        if (invalidatePendingRenders) {
            overlayRenderEpoch.incrementAndGet()
        }
        host.dismissDebugBoundary()
        dismissTextResult()
        shownMapping = null
        renderToggleJob?.cancel()
        overlayGeometry = null
        if (cacheOverlayContainer != null) {
            dismissCacheOverlay()
            if (!isResultOverlayAdded && !isViewInWindow(resultOverlayView)) return
        }
        if (isCopyMode) {
            isCopyMode = false
            copyOriginalMode = false // 退出复制模式时重置为译文，避免下次进入状态错乱
            removeCopyClickLayer()
        }
        removeCopyButtons()
        host.dismissDebugPanel()
        val shouldRemoveView = isResultOverlayAdded || isViewInWindow(resultOverlayView)
        if (isResultShowing || shouldRemoveView) {
            try {
                // 先 removeView 再清 drawable，避免半透明黑底在清 bitmap 后、removeView 前那一帧闪烁
                if (shouldRemoveView) {
                    try {
                        windowManager.removeView(resultOverlayView)
                    } catch (_: IllegalArgumentException) {
                        // 视图已被系统或先前操作移除
                    }
                }
                isResultOverlayAdded = false
                // 先清除引用再回收，避免 Choreographer 待处理帧使用已回收的 bitmap
                val oldBitmap = (resultOverlayImage.drawable as? BitmapDrawable)?.bitmap
                resultOverlayImage.setImageBitmap(null)
                oldBitmap?.recycle()
                resultOverlayView.setOnTouchListener(null)
                resultOverlayImage.setOnTouchListener(null)
            } catch (e: Exception) {
                LogCollector.e(TAG, "Error dismissing overlay", e)
            }
            isResultOverlayAdded = false
            isResultShowing = false
            currentShowBubbles = emptyList()
            currentOriginalBitmap?.recycle()
            currentOriginalBitmap = null
            if (host.isAutoTranslateActive()) host.onResultClosed()
        }
    }

    /** 显示带缓存标记的漫画结果 overlay。 */
    @SuppressLint("ClickableViewAccessibility")
    private fun showCacheOverlay(bitmap: Bitmap, mapping: ScreenshotMapping) {
        host.dismissProgress()

        val container = FrameLayout(context).apply {
            setBackgroundColor(Color.argb(180, 0, 0, 0))
        }

        val imageView = ImageView(context).apply {
            OverlayWindow.setBitmapInPixels(this, bitmap)
        }
        cacheOverlayImage = imageView
        container.addView(
            imageView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // "⚡ 缓存" 标签（左上角）
        val cacheTag = TextView(context).apply {
            text = context.getString(R.string.cache_tag)
            setTextColor(Color.WHITE)
            textSize = 14f
            setBackgroundColor(Color.argb(180, 255, 152, 0))
            setPadding(24, 12, 24, 12)
            FontSync.apply(this)
        }
        container.addView(
            cacheTag,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                setMargins(24, 24, 0, 0)
            },
        )

        // 点击结果区域关闭；复制模式下让气泡和独立按钮接收触摸。
        container.setOnTouchListener { _, event ->
            if (isCopyMode) {
                false
            } else {
                if (event.action == MotionEvent.ACTION_UP) {
                    dismissCacheOverlay()
                }
                true
            }
        }

        val params = if (mapping.left != 0 || mapping.top != 0 ||
            mapping.width != mapping.display.width || mapping.height != mapping.display.height
        ) {
            val crop = mapping.rect()
            OverlayWindow.fullDisplayParams().apply {
                width = crop.width()
                height = crop.height()
                gravity = Gravity.LEFT or Gravity.TOP
                x = crop.left
                y = crop.top
            }
        } else {
            OverlayWindow.fullDisplayParams()
        }

        windowManager.addView(container, params)
        cacheOverlayContainer = container
        shownMapping = mapping
        isResultShowing = true
        AlignedResultGuard(container, mapping) {
            if (shownMapping === mapping && container.isAttachedToWindow) host.onDisplayGeometryInvalid()
        }
        logOverlayLayout(container, bitmap.width, bitmap.height)

        host.bringBallToFront()
        showCopyButtons()
    }

    /** 记录 WMS 真正布局出的尺寸与原点，不能把请求参数当实测值。 */
    private fun logOverlayLayout(view: View, bitmapW: Int, bitmapH: Int) {
        view.post {
            if (!view.isAttachedToWindow) return@post
            val origin = IntArray(2)
            view.getLocationOnScreen(origin)
            LogCollector.d(
                TAG,
                "Overlay laid out: bitmap=${bitmapW}x${bitmapH} " +
                    "window=${view.width}x${view.height}@(${origin[0]},${origin[1]}) crop=${host.hasCropSelection()}",
            )
        }
    }

    /** 关闭缓存 overlay。 */
    fun dismissCacheOverlay() {
        shownMapping = null
        cacheOverlayContainer?.let { container ->
            try {
                val imageView = container.getChildAt(0) as? ImageView
                val bitmap = (imageView?.drawable as? BitmapDrawable)?.bitmap
                windowManager.removeView(container)
                imageView?.setImageDrawable(null)
                // 延迟回收，等 View 绘制完成
                container.post { bitmap?.recycle() }
            } catch (e: Exception) {
                LogCollector.e(TAG, "dismissCacheOverlay: 错误", e)
            }
            cacheOverlayContainer = null
            cacheOverlayImage = null
            isResultShowing = false
            renderToggleJob?.cancel() // 取消正在进行的渲染，避免 recycled bitmap 被使用
            currentShowBubbles = emptyList()
            currentOriginalBitmap?.recycle()
            currentOriginalBitmap = null
            lastCacheBubbleRects = null
            cachedOriginalTextList = emptyList()
            cachedTranslatedTextList = emptyList()

            if (isCopyMode) {
                isCopyMode = false
                copyOriginalMode = false // 退出时重置
                removeCopyClickLayer()
            }
            removeCopyButtons()

            // 重置自动翻译：清除区域缓存，立刻恢复检测
            if (host.isAutoTranslateActive()) host.onCacheOverlayClosed()
        }
    }

    // ---------- 文本直出结果窗口 ----------

    private fun initTextResultView(): TranslationResultView? {
        textResultView?.let { return it }
        val params = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(92)
        }
        textResultParams = params
        return TranslationResultView(context, windowManager, params).apply {
            onClose = { dismissTextResult() }
            onRetranslate = {
                dismissTextResult()
                host.retranslateCurrentPage()
            }
            applyStyle()
        }.also { textResultView = it }
    }

    /** 图片接口只返回文本时的结果窗口；有坐标的图片走 [showResultOverlay]。 */
    fun showTextResult(text: String) {
        val view = initTextResultView() ?: return
        if (isResultShowing) dismissResultOverlay()
        view.setText(text)
        view.hideCacheIndicator()
        if (!FloatingWindowOps.isViewAdded(windowManager, view)) {
            windowManager.addView(view, textResultParams)
        }
        isTextResultShowing = true
        host.bringBallToFront()
    }

    fun dismissTextResult() {
        val wasShowing = isTextResultShowing
        isTextResultShowing = false
        val view = textResultView
        if (view != null) {
            try {
                if (FloatingWindowOps.isViewAdded(windowManager, view)) windowManager.removeView(view)
            } catch (e: Exception) {
                LogCollector.e(TAG, "移除图片文本结果窗口失败", e)
            }
        }
        if (wasShowing && host.isAutoTranslateActive()) host.onResultClosed()
    }

    // ---------- 复制模式 ----------

    private fun parseBubbleRectsJson(json: String?): List<Rect> {
        if (json.isNullOrEmpty()) return emptyList()
        return try {
            val result = mutableListOf<Rect>()
            val jsonArray = JSONArray(json)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                result.add(Rect(obj.getInt("l"), obj.getInt("t"), obj.getInt("r"), obj.getInt("b")))
            }
            result
        } catch (e: Exception) {
            LogCollector.e(TAG, "parseBubbleRectsJson failed", e)
            emptyList()
        }
    }

    /** 创建操作按钮（全部复制、退出等执行动作的按钮）。 */
    private fun createCopyActionBtn(text: String, textSize: Float = 12f): TextView {
        val bg = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.argb(160, 30, 30, 30))
            cornerRadius = dp(6).toFloat()
            setStroke(dp(1), Color.argb(80, 255, 255, 255))
        }
        return TextView(context).apply {
            this.text = text
            this.textSize = textSize
            setTextColor(Color.argb(220, 255, 255, 255))
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = bg
            isClickable = true
            isFocusable = true
            FontSync.apply(this)
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start()
                    }
                }
                false
            }
        }
    }

    /**
     * 创建分段切换控件 [ 原文 | 译文 ]。
     * 激活段白底带圆角，与外层容器边缘对齐。
     */
    private fun createSegmentedToggle(): LinearLayout {
        val r = dp(6).toFloat()
        val padH = dp(12)
        val padV = dp(6)

        val activeBgLeft = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.argb(160, 255, 255, 255))
            cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        }
        val activeBgRight = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.argb(160, 255, 255, 255))
            cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }

        toggleSegOriginal = TextView(context).apply {
            text = context.getString(R.string.copy_original)
            textSize = 11f
            setTextColor(if (copyOriginalMode) Color.argb(220, 30, 30, 30) else Color.argb(200, 255, 255, 255))
            gravity = Gravity.CENTER
            FontSync.apply(this)
            setPadding(padH, padV, padH, padV)
            background = if (copyOriginalMode) activeBgLeft else null
            setOnClickListener {
                if (!copyOriginalMode) {
                    copyOriginalMode = true
                    updateToggleSegments()
                }
            }
        }

        toggleSegTranslation = TextView(context).apply {
            text = context.getString(R.string.copy_translation)
            textSize = 11f
            setTextColor(if (!copyOriginalMode) Color.argb(220, 30, 30, 30) else Color.argb(200, 255, 255, 255))
            gravity = Gravity.CENTER
            FontSync.apply(this)
            setPadding(padH, padV, padH, padV)
            background = if (!copyOriginalMode) activeBgRight else null
            setOnClickListener {
                if (copyOriginalMode) {
                    copyOriginalMode = false
                    updateToggleSegments()
                }
            }
        }

        val outerBg = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.argb(160, 30, 30, 30))
            cornerRadius = r
            setStroke(dp(1), Color.argb(80, 255, 255, 255))
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = outerBg
            addView(toggleSegOriginal)
            addView(toggleSegTranslation)
        }
    }

    /** 更新分段切换的激活状态 + 切换 overlay 显示原文/译文。 */
    internal fun updateToggleSegments() {
        val r = dp(6).toFloat()
        val activeBgLeft = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.argb(160, 255, 255, 255))
            cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        }
        val activeBgRight = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.argb(160, 255, 255, 255))
            cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }
        toggleSegOriginal?.apply {
            background = if (copyOriginalMode) activeBgLeft else null
            setTextColor(if (copyOriginalMode) Color.argb(220, 30, 30, 30) else Color.argb(200, 255, 255, 255))
        }
        toggleSegTranslation?.apply {
            background = if (!copyOriginalMode) activeBgRight else null
            setTextColor(if (!copyOriginalMode) Color.argb(220, 30, 30, 30) else Color.argb(200, 255, 255, 255))
        }
        // 切换 overlay 图片：原文/译文都实时渲染
        renderToggleJob?.cancel()
        renderToggleJob = scope.launch {
            val renderRequest = kotlinx.coroutines.currentCoroutineContext()
            val mapping = shownMapping ?: return@launch
            val original = currentOriginalBitmap?.copy(Bitmap.Config.ARGB_8888, false) ?: return@launch
            val bubbles = currentShowBubbles
            if (bubbles.isEmpty()) {
                original.recycle()
                return@launch
            }
            val config = host.overlayConfig()
            val prefs = host.overlayPrefs
            val renderOriginal = copyOriginalMode
            var pendingOverlay: Bitmap? = null
            try {
                withContext(Dispatchers.Default + NonCancellable) {
                    val check = {
                        renderRequest.ensureActive()
                        if (host.isTranslationCancelled()) throw kotlinx.coroutines.CancellationException("Screenshot cancelled")
                    }
                    val snap = if (!renderOriginal) currentEraseSnapshot else null
                    val precomputedPlan = snap?.toErasePagePlan()
                    val eraser = if (precomputedPlan != null && snap != null) {
                        EraserFactory.fromMode(snap.eraseMode)
                    } else null
                    pendingOverlay = OverlayRenderer.renderOverlay(
                        original = original,
                        regions = bubbles,
                        fontSize = config.fontSize,
                        autoFit = config.autoFontSize,
                        fontScale = config.fontScale,
                        textColor = config.textColor,
                        bgColor = config.bgColor,
                        useOriginalText = renderOriginal,
                        verticalDirection = config.renderTextDirection,
                        fontTypeface = OverlayRenderer.loadResultTypeface(context, prefs),
                        showCacheMarker = prefs.getBoolean(
                            com.moe.starflow.data.TranslationCacheManager.KEY_CACHE_MARKER, false
                        ),
                        align = config.horizontalAlign,
                        trackingRatio = config.trackingRatio,
                        leadingRatio = config.leadingRatio,
                        mergeOverlap = false,
                        allowOverlapDisplace = prefs.getBoolean(
                            com.moe.starflow.data.TranslationCacheManager.KEY_OVERLAP_DISPLACE, false
                        ),
                        bgCornerDp = MangaOverlayBgStyle.read(prefs.getSharedPreferences()).cornerDp.toFloat(),
                        bgFeatherDp = MangaOverlayBgStyle.read(prefs.getSharedPreferences()).featherDp.toFloat(),
                        // 译文替换表：渲染时套用（现读）
                        replacementRules = TranslationTextRules.load(prefs.getSharedPreferences()),
                        density = context.resources.displayMetrics.density,
                        eraser = eraser,
                        eraseContext = if (precomputedPlan != null) {
                            EraseRenderContext(original, check = check, precomputedPlan = precomputedPlan)
                        } else null,
                    )
                }
                withContext(Dispatchers.Main) {
                    val overlay = pendingOverlay ?: return@withContext
                    if (!isResultShowing || shownMapping !== mapping ||
                        mapping.display != DisplaySize.geometry(context) ||
                        !mapping.matchesBitmap(overlay.width, overlay.height)
                    ) {
                        return@withContext
                    }
                    overlay.density = Bitmap.DENSITY_NONE
                    val target = cacheOverlayImage ?: resultOverlayImage
                    // 先回收旧 bitmap，避免全屏 overlay 每次切换都泄漏一张 ~13MB
                    val oldBitmap = (target.drawable as? BitmapDrawable)?.bitmap
                    OverlayWindow.setBitmapInPixels(target, overlay)
                    pendingOverlay = null
                    if (oldBitmap !== overlay) oldBitmap?.recycle()
                }
            } finally {
                original.recycle()
                pendingOverlay?.recycle()
            }
        }
    }

    private fun showCopyButtons() {
        if (copyButtonsContainer != null) return
        buildCopyButtonsLayout()
    }

    /**
     * 重建按钮面板。独立 WindowManager 窗口，始终在屏幕右下角，
     * toggleCopyMode 保证在气泡窗口之后添加，所以 z 层在气泡之上。
     */
    private fun buildCopyButtonsLayout() {
        val oldContainer = copyButtonsContainer
        copyButtonsContainer = null
        toggleSegOriginal = null
        toggleSegTranslation = null

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        if (isCopyMode) {
            val gap = dp(4)
            container.addView(
                createSegmentedToggle(),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = Gravity.END
                    bottomMargin = gap
                },
            )

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            if (cacheOverlayContainer != null) {
                row.addView(
                    createCacheRefreshActionBtn(),
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) },
                )
            }
            row.addView(createCopyActionBtn(context.getString(R.string.copy_all), 11f).apply {
                setOnClickListener { copyAllBubbles() }
            })
            row.addView(createCopyActionBtn(context.getString(R.string.copy_exit), 12f).apply {
                setOnClickListener { toggleCopyMode() }
            })
            container.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { gravity = Gravity.END },
            )
        } else {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            if (cacheOverlayContainer != null) {
                row.addView(
                    createCacheRefreshActionBtn(),
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) },
                )
            }
            row.addView(createCopyActionBtn(context.getString(R.string.copy_text), 12f).apply {
                setOnClickListener { toggleCopyMode() }
            })
            container.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { gravity = Gravity.END },
            )
        }

        copyButtonsContainer = container
        // 独立窗口，屏幕右下角固定位置，不受 crop 影响
        val params = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.BOTTOM or Gravity.END
            x = dp(8)
            y = dp(8)
        }
        windowManager.addView(container, params)

        oldContainer?.let {
            try {
                if (isViewInWindow(it)) windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
    }

    private fun createCacheRefreshActionBtn(): TextView =
        createCopyActionBtn(context.getString(R.string.game_refresh_translation), 12f).apply {
            contentDescription = context.getString(R.string.cache_refresh)
            setOnClickListener { host.requestForceRefresh() }
        }

    private fun removeCopyButtons() {
        toggleSegOriginal = null
        toggleSegTranslation = null
        if (copyButtonsContainer != null) {
            try {
                val v = copyButtonsContainer!!
                if (isViewInWindow(v)) windowManager.removeView(v)
            } catch (_: Exception) {
            }
            copyButtonsContainer = null
        }
    }

    private fun toggleCopyMode() {
        isCopyMode = !isCopyMode
        if (isCopyMode) {
            createCopyClickLayer()
            buildCopyButtonsLayout()
        } else {
            copyOriginalMode = false // 退出时重置为译文模式
            removeCopyClickLayer()
            buildCopyButtonsLayout()
        }
    }

    /**
     * 创建复制模式的可点击气泡覆盖层。
     *
     * 使用与 showResultOverlay / showCacheOverlay 完全相同的坐标映射规则：
     * - 全屏模式：bitmap == screen → 1:1 映射
     * - 框选模式：气泡 rect 在裁剪后 bitmap 坐标系中 → 经 mapping 加窗口偏移
     */
    private fun createCopyClickLayer() {
        removeCopyClickLayer()
        copyBubbleViews.clear()

        // 优先用 currentShowBubbles（新翻译），否则用缓存数据
        val bubbles: List<Rect> = if (currentShowBubbles.isNotEmpty()) {
            currentShowBubbles.map { it.rect }
        } else {
            parseBubbleRectsJson(lastCacheBubbleRects)
        }

        if (bubbles.isEmpty()) {
            LogCollector.d(TAG, "createCopyClickLayer: 无气泡数据，仅支持复制全部")
            return
        }

        val mapping = shownMapping ?: return
        if (mapping.display != DisplaySize.geometry(context)) {
            host.onDisplayGeometryInvalid()
            return
        }
        val overlayScreenX = mapping.left
        val overlayScreenY = mapping.top
        val overlayWidth = mapping.width
        val overlayHeight = mapping.height

        LogCollector.d(
            TAG,
            "createCopyClickLayer: ${bubbles.size} bubbles, " +
                "bitmap=${mapping.width}x${mapping.height}, overlay=${overlayWidth}x${overlayHeight}" +
                "@($overlayScreenX,$overlayScreenY), cropRect=${host.hasCropSelection()}, scale=(1.0,1.0)",
        )

        // 使用与截图绑定的相同像素映射，不读取当前框选或重新计算缩放。
        for ((idx, rect) in bubbles.withIndex()) {
            val targetRect = mapping.toDisplayRect(rect) ?: continue
            val screenLeft = targetRect.left
            val screenTop = targetRect.top
            val bubbleW = targetRect.width()
            val bubbleH = targetRect.height()

            val overlay = View(context).apply {
                setBackgroundColor(Color.argb(40, 100, 200, 255))
                setOnClickListener {
                    copyBubbleText(idx)
                    // 高亮反馈 200ms
                    setBackgroundColor(Color.argb(120, 100, 200, 255))
                    postDelayed({
                        setBackgroundColor(Color.argb(40, 100, 200, 255))
                    }, 200)
                }
            }
            copyBubbleViews.add(overlay)

            val params = OverlayWindow.fullDisplayParams().apply {
                format = PixelFormat.TRANSLUCENT
                flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                width = bubbleW
                height = bubbleH
                gravity = Gravity.LEFT or Gravity.TOP
                x = screenLeft
                y = screenTop
            }
            windowManager.addView(overlay, params)
        }
    }

    private fun removeCopyClickLayer() {
        for (v in copyBubbleViews) {
            try {
                if (isViewInWindow(v)) windowManager.removeView(v)
            } catch (_: Exception) {
            }
        }
        copyBubbleViews.clear()
        // 兼容旧版单容器模式
        if (copyClickLayer != null) {
            try {
                val v = copyClickLayer!!
                if (isViewInWindow(v)) windowManager.removeView(v)
            } catch (_: Exception) {
            }
            copyClickLayer = null
        }
    }

    private fun copyBubbleText(idx: Int) {
        val text = if (currentShowBubbles.isNotEmpty()) {
            val bubble = currentShowBubbles.getOrNull(idx) ?: return
            if (copyOriginalMode) bubble.originalText else bubble.translatedText
        } else {
            val list = if (copyOriginalMode) cachedOriginalTextList else cachedTranslatedTextList
            list.getOrNull(idx) ?: return
        }
        copyToClipboard(text)
    }

    private fun copyAllBubbles() {
        if (currentShowBubbles.isNotEmpty()) {
            val text = currentShowBubbles.mapIndexed { idx, r ->
                val content = if (copyOriginalMode) r.originalText else r.translatedText
                "[${idx + 1}] $content"
            }.joinToString("\n")
            copyToClipboard(text)
        } else {
            val list = if (copyOriginalMode) cachedOriginalTextList else cachedTranslatedTextList
            if (list.isEmpty()) return
            val text = list.mapIndexed { idx, content -> "[${idx + 1}] $content" }.joinToString("\n")
            copyToClipboard(text)
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("copied_text", text))
        host.showImmediateStatus(context.getString(R.string.text_copied))
        LogCollector.d(TAG, "copyToClipboard: ${text.take(50)}...")
    }

    private fun dp(value: Int): Int = host.dp(value)

    private fun isViewInWindow(view: View): Boolean =
        FloatingWindowOps.isViewInWindow(windowManager, view)

    /**
     * 统一释放：取消原文/译文切换渲染、移除全部覆盖层/复制按钮并回收源图。
     * 由 `MangaFloatingService.onDestroy()` 调用；重复调用安全。
     */
    fun release() {
        overlayRenderEpoch.incrementAndGet()
        renderToggleJob?.cancel()
        renderToggleJob = null
        runCatching { dismissTextResult() }
        runCatching { dismissCacheOverlay() }
        runCatching { removeCopyClickLayer() }
        runCatching { removeCopyButtons() }
        if (isResultOverlayAdded || isViewInWindow(resultOverlayView)) {
            runCatching { windowManager.removeView(resultOverlayView) }
        }
        isResultOverlayAdded = false
        isResultShowing = false
        (resultOverlayImage.drawable as? BitmapDrawable)?.bitmap?.recycle()
        resultOverlayImage.setImageBitmap(null)
        resultOverlayView.setOnTouchListener(null)
        resultOverlayImage.setOnTouchListener(null)
        currentOriginalBitmap?.recycle()
        currentOriginalBitmap = null
        currentShowBubbles = emptyList()
        currentEraseSnapshot = null
        lastCacheBubbleRects = null
        cachedOriginalTextList = emptyList()
        cachedTranslatedTextList = emptyList()
    }
}
