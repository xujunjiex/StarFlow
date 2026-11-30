package com.moe.starflow.mangaimport.reader

import android.app.Dialog
import android.graphics.Bitmap
import android.view.ViewGroup
import android.view.Window
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceManager
import com.moe.starflow.R
import com.moe.starflow.manga.OcrLock
import com.moe.starflow.manga.debug.*
import com.moe.starflow.manga.engine.OcrExecution
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.ui.viewer.ZoomableImageView
import com.moe.starflow.utils.FontSync
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.ReaderDialogs
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean

/** Activity-owned single-page debug viewer; never enters the translation/Room/cache pipeline. */
internal class ReaderMangaDebugController(
    private val activity: AppCompatActivity,
    private val scope: CoroutineScope,
    private val loadPage: suspend (Int) -> Bitmap?,
    private val currentPage: () -> Int,
    private val dark: () -> Boolean,
    private val notice: (String, Boolean) -> Unit
) {
    private val generation = AtomicLong()
    private var job: Job? = null
    private var session: BoundaryDebugSession<MangaPageDebugFrame,Bitmap>? = null
    private var dialog: Dialog? = null
    private var toolsDialog: Dialog? = null
    private var paramsPanel: android.view.View? = null
    private var image: ZoomableImageView? = null
    private var displayed: Bitmap? = null
    private var page = -1
    fun onPageChanged() { if (page != -1 && currentPage() != page) close() }
    fun toggle(target: Int, engine: DetEngine) {
        if (job?.isActive == true || dialog != null) { close(); return }
        close()
        page = target
        val ticket = generation.get()
        val prefs = PreferenceManager.getDefaultSharedPreferences(activity)
        val boundaryEnabled = prefs.getBoolean(BubbleBoundaryDebugOverlay.KEY_ENABLED,false)
        fun current() = generation.get() == ticket && currentPage() == target && !activity.isFinishing && !activity.isDestroyed &&
            com.moe.starflow.utils.OcrEngineManager.getOcrEngineGroup(prefs).mangaDet == engine &&
            MangaPageDebugRunner.enabled(prefs,engine) && prefs.getBoolean(BubbleBoundaryDebugOverlay.KEY_ENABLED,false) == boundaryEnabled
        val options = AtomicReference(BoundaryDebugOptions())
        val original = AtomicBoolean(false)
        var frame: MangaPageDebugFrame? = null
        notice(activity.getString(R.string.reader_debug_running),false)
        job = scope.launch {
            val request = currentCoroutineContext()[Job]
            try {
                session = BoundaryDebugSession.start(scope,true,::current,
                    prepare = {
                        val token = OcrLock.acquire(currentCoroutineContext()[Job],"reader debug page=$target")
                        if (token == 0L) error(activity.getString(R.string.reader_translate_ocr_busy))
                        val heartbeat = OcrLock.startHeartbeat(token)
                        var released=false
                        var source: Bitmap? = null
                        var transferred = false
                        try {
                            // Retain the reference if cancellation discards withContext's return value.
                            withContext(Dispatchers.IO) { source = loadPage(target) }
                            fun check() {
                                request?.ensureActive()
                                if (!current()) throw CancellationException("Reader debug page expired")
                                OcrExecution.checkCancellation()
                            }
                            check()
                            val clean = source ?: error(activity.getString(R.string.reader_translate_load_failed))
                            val prepared = OcrExecution.cancellable { MangaPageDebugRunner.prepare(activity,clean,engine,::check) {
                                heartbeat.cancel();OcrLock.release(token);released=true
                            } }
                            check()
                            frame = prepared
                            transferred = true
                            prepared
                        } finally {
                            if (!transferred) source?.recycle()
                            heartbeat.cancel(); if(!released) OcrLock.release(token)
                        }
                    },
                    render = { data, layer ->
                        val composeJob = currentCoroutineContext()[Job]
                        fun check() { composeJob?.ensureActive(); if (!current()) throw CancellationException("Reader debug frame expired") }
                        val start = System.nanoTime()
                        val livePrefs = PreferenceManager.getDefaultSharedPreferences(activity)
                        val fillMode = com.moe.starflow.manga.render.erase.EraserFactory.fillModeFromPrefs(livePrefs)
                        val edgeConfig = com.moe.starflow.manga.render.erase.EraserFactory.edgeConfigFromPrefs(livePrefs)
                        val bitmap = if (data.boundary != null && !original.get()) BubbleBoundaryDebugOverlay.render(data.source,data.boundary,layer,options.get(),data.erasePlan,fillMode,edgeConfig,::check)
                            else data.legacy!!.invoke()
                        try { check() } catch(e: Throwable) { bitmap.recycle(); throw e }
                        LogCollector.d("ReaderDebug","compose ms=${(System.nanoTime()-start)/1e6}")
                        bitmap
                    },
                    publish = { bitmap ->
                        if (dialog == null) show(target,engine,frame!!,options,original)
                        val old = displayed
                        image!!.setImageBitmap(bitmap)
                        displayed = bitmap
                        old?.recycle()
                    },
                    discard = { it.recycle() }, dispose = { it.source.recycle() },
                    onFailure = { failure ->
                        LogCollector.e("ReaderDebug","Composition failed",failure)
                        close(); notice(failure.message.orEmpty(),true)
                    })
                frame?.let { prepared ->
                    LogCollector.d("ReaderDebug", "=== Debug frame page=${target + 1} engine=$engine ===")
                    prepared.info.take(5).forEach { line -> LogCollector.d("ReaderDebug", line) }
                    prepared.boundary?.let { boundary ->
                        BubbleBoundaryDebugOverlay.details(boundary, prepared.boundaryMethodLabel).forEach { line ->
                            LogCollector.d("ReaderDebug", "boundary $line")
                        }
                    }
                    prepared.erasePlan?.entries?.forEach { entry ->
                        val maskCount = entry.textMask?.count { it.toInt() != 0 } ?: 0
                        val solidCount = entry.solidMask?.count { it.toInt() != 0 } ?: 0
                        val interiorCount = entry.interior?.count { it.toInt() != 0 } ?: 0
                        LogCollector.d(
                            "ReaderDebug",
                            "erase-plan #${entry.regionIndex + 1} reason=${entry.reason} boundary=${entry.boundaryReason} " +
                                "roi=${entry.roi?.let { "${it.left},${it.top}-${it.right},${it.bottom}" }} " +
                                "interior=$interiorCount fine=$maskCount solid=$solidCount detail=${entry.detail}"
                        )
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: OutOfMemoryError) { if(current()) { close(); notice(activity.getString(R.string.error_ocr_memory),true) } }
            catch (e: Exception) {
                LogCollector.e("ReaderDebug","Page debug failed",e)
                if (current()) { close(); notice(e.message.orEmpty(),true) }
            }
        }
    }
    private fun show(target: Int, engine: DetEngine, data: MangaPageDebugFrame, options: AtomicReference<BoundaryDebugOptions>,original: AtomicBoolean) {
        val isDark = dark()
        val context = ReaderDialogs.context(activity, isDark)
        val window = Dialog(context).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        fun dp(n: Int) = (n*context.resources.displayMetrics.density).toInt()
        val surface = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground)).let {
            try { it.getColor(0, if (isDark) 0xFF121214.toInt() else 0xFFFAFAFA.toInt()) } finally { it.recycle() }
        }
        val dockBg = if (isDark) 0xFF18181B.toInt() else 0xFFFAFAFA.toInt()
        val panelBg = if (isDark) 0xFF202024.toInt() else 0xFFFAFAFA.toInt()
        val dividerColor = if (isDark) 0xFF2E2E34.toInt() else 0xFFE0E0E5.toInt()
        val maxControlWidth = (context.resources.displayMetrics.widthPixels - dp(16)).coerceAtMost(dp(420))

        val root = FrameLayout(context).apply { setBackgroundColor(surface) }
        image = ZoomableImageView(context)
        root.addView(image,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        // 顶部不透明标题条，避免浅色漫画内容透出导致文字看不清
        root.addView(TextView(context).apply {
            text = activity.getString(R.string.reader_debug_title,target+1); textSize = 15f
            setBackgroundColor(dockBg)
            elevation = dp(2).toFloat()
            setPadding(dp(16), dp(12), dp(16), dp(12))
        },FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity=Gravity.TOP })

        // 底部统一不透明容器：自上而下依次容纳「参数面板（折叠）→ 图层选择栏 → 底部操作栏」
        val bottomDock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(dockBg)
            elevation = dp(8).toFloat()
            isClickable = true
            isFocusable = true
        }
        bottomDock.addView(android.view.View(context).apply {
            setBackgroundColor(dividerColor)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))

        var rawToggle: TextView?=null
        var boundaryLayer=BoundaryDebugLayer.ALL
        val tools=LinearLayout(context).apply {
            gravity=Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(2), dp(8), dp(6))
        }
        fun action(parent: LinearLayout,label: Int,click: ()->Unit): TextView {
            val button=TextView(context).apply {
                text=activity.getString(label);textSize=12f;gravity=Gravity.CENTER;isClickable=true;isFocusable=true
                setOnClickListener { click() }
                val attrs=context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
                try { background=attrs.getDrawable(0) } finally { attrs.recycle() }
            }
            parent.addView(button,
                LinearLayout.LayoutParams(0,dp(44),1f))
            return button
        }
        action(tools,R.string.reader_debug_details) {
            showTools(activity.getString(R.string.reader_debug_details),TextView(context).apply {
                text=data.info.joinToString("\n");textSize=13f;setTextIsSelectable(true)
                val pad=(16*resources.displayMetrics.density).toInt();setPadding(pad,pad,pad,pad)
            })
        }
        if(engine==DetEngine.PP_OCR_V5 || engine==DetEngine.PP_OCR_V6) {
            val prefs = com.moe.starflow.utils.CustomPreference.getInstance(activity)
            val refreshEdgePreview: () -> Unit = {
                if (data.boundary != null && !original.get()) session?.select(boundaryLayer)
            }
            val slidersView = if (engine == DetEngine.PP_OCR_V6) {
                MangaDebugSliders.createPPOcrV6ParamSlidersView(prefs, context, isDark, refreshEdgePreview)
            } else {
                MangaDebugSliders.createPPOcrParamSlidersView(prefs, context, isDark, refreshEdgePreview)
            }
            val drawerMaxHeight = minOf(
                (context.resources.displayMetrics.heightPixels * 0.42f).toInt().coerceAtLeast(dp(200)),
                dp(320)
            )
            val drawer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(panelBg)
                setPadding(dp(8), dp(6), dp(8), dp(4))
                visibility = android.view.View.GONE
                addView(TextView(context).apply {
                    text = activity.getString(R.string.reader_debug_parameters_hint)
                    textSize = 11f
                    setPadding(dp(4), 0, dp(4), dp(4))
                })
                val contentView = if (slidersView is ScrollView) {
                    slidersView.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            drawerMaxHeight
                        )
                    }
                } else {
                    ScrollView(context).apply {
                        addView(slidersView)
                        isVerticalScrollBarEnabled = true
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            drawerMaxHeight
                        )
                    }
                }
                addView(contentView)
                addView(android.view.View(context).apply {
                    setBackgroundColor(dividerColor)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                    topMargin = dp(4)
                })
            }
            paramsPanel = drawer
            bottomDock.addView(
                drawer,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            action(tools, R.string.reader_debug_parameters) {
                toolsDialog?.dismiss()
                MangaDebugSliders.dismissActiveTooltip()
                drawer.visibility = if (drawer.visibility == android.view.View.VISIBLE) {
                    android.view.View.GONE
                } else {
                    android.view.View.VISIBLE
                }
            }
        }
        if (data.boundary != null) {
            bottomDock.addView(
                BubbleBoundaryDebugControls(context, data.boundary,
                    { layer, selected ->
                        boundaryLayer = layer; original.set(false)
                        rawToggle?.setText(R.string.reader_debug_ocr_layer)
                        options.set(selected); session?.select(layer)
                    }, ::close),
                LinearLayout.LayoutParams(maxControlWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                    marginStart = dp(8); marginEnd = dp(8)
                }
            )
        } else {
            root.addView(TextView(context).apply {
                text = activity.getString(R.string.reader_debug_legacy_hint)
                textSize = 14f; val p = (16 * resources.displayMetrics.density).toInt(); setPadding(p, p, p, p)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.START
                topMargin = dp(48)
            })
        }
        if(data.boundary!=null && data.legacy!=null) rawToggle=action(tools,R.string.reader_debug_ocr_layer) {
            original.set(!original.get());session?.select(boundaryLayer)
            rawToggle?.setText(if(original.get()) R.string.reader_debug_boundary_layer else R.string.reader_debug_ocr_layer)
        }
        action(tools,R.string.reader_debug_rerun) { close();toggle(target,engine) }
        if(data.boundary==null) action(tools,R.string.dev_boundary_close,::close)
        bottomDock.addView(
            tools,
            LinearLayout.LayoutParams(maxControlWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8); marginEnd = dp(8)
            }
        )
        root.addView(
            bottomDock,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
            }
        )
        FontSync.applyToTree(root)
        ReaderDialogs.tintCustomView(root, isDark)
        window.setContentView(root)
        window.setOnDismissListener { close() }
        dialog = window
        window.show()
        ReaderDialogs.style(window, isDark)
        window.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT)
    }
    private fun showTools(title: String,content: android.view.View) {
        toolsDialog?.dismiss()
        val context=ReaderDialogs.context(activity,dark())
        val scroll=ScrollView(context).apply { addView(content) }
        FontSync.applyToTree(scroll);ReaderDialogs.tintCustomView(scroll,dark())
        toolsDialog=ReaderDialogs.show(activity,dark()) {
            setTitle(title);setView(scroll);setPositiveButton(R.string.dev_boundary_close,null)
        }
    }
    fun close() {
        generation.incrementAndGet()
        job?.cancel(); job = null
        session?.close(); session = null
        image?.setImageDrawable(null); image = null
        displayed?.recycle(); displayed = null
        MangaDebugSliders.dismissActiveTooltip()
        toolsDialog?.dismiss();toolsDialog=null
        paramsPanel = null
        val previous = dialog; dialog = null
        previous?.setOnDismissListener(null); previous?.dismiss()
        page = -1
    }
}
