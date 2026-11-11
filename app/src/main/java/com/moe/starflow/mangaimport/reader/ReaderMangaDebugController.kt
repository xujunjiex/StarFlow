package com.moe.starflow.mangaimport.reader

import android.app.Dialog
import android.graphics.Bitmap
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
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
                            val prepared = OcrExecution.cancellable { MangaPageDebugRunner.prepare(activity,clean,engine,::check) }
                            check()
                            frame = prepared
                            transferred = true
                            prepared
                        } finally {
                            if (!transferred) source?.recycle()
                            heartbeat.cancel(); OcrLock.release(token)
                        }
                    },
                    render = { data, layer ->
                        val composeJob = currentCoroutineContext()[Job]
                        fun check() { composeJob?.ensureActive(); if (!current()) throw CancellationException("Reader debug frame expired") }
                        val start = System.nanoTime()
                        val bitmap = if (data.boundary != null) BubbleBoundaryDebugOverlay.render(data.source,data.boundary,layer,options.get(),::check)
                            else data.legacy!!.invoke()
                        try { check() } catch(e: Throwable) { bitmap.recycle(); throw e }
                        LogCollector.d("ReaderDebug","compose ms=${(System.nanoTime()-start)/1e6}")
                        bitmap
                    },
                    publish = { bitmap ->
                        if (dialog == null) show(target,frame!!,options)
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
                frame?.boundary?.let { LogCollector.d("ReaderDebug",BubbleBoundaryDebugOverlay.summary(it)) }
            } catch (e: CancellationException) { throw e }
            catch (e: OutOfMemoryError) { if(current()) { close(); notice(activity.getString(R.string.error_ocr_memory),true) } }
            catch (e: Exception) {
                LogCollector.e("ReaderDebug","Page debug failed",e)
                if (current()) { close(); notice(e.message.orEmpty(),true) }
            }
        }
    }
    private fun show(target: Int, data: MangaPageDebugFrame, options: AtomicReference<BoundaryDebugOptions>) {
        val context = ReaderDialogs.context(activity,dark())
        val window = Dialog(context).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        root.addView(TextView(context).apply {
            text = activity.getString(R.string.reader_debug_title,target+1); textSize = 16f
            val pad = (16*resources.displayMetrics.density).toInt(); setPadding(pad,pad,pad,pad)
        })
        image = ZoomableImageView(context)
        root.addView(image,LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,0,1f))
        if (data.boundary != null) root.addView(BubbleBoundaryDebugControls(context,data.boundary,
            { layer, selected -> options.set(selected); session?.select(layer) },::close))
        else root.addView(TextView(context).apply {
            text = activity.getString(R.string.reader_debug_legacy_hint)+"\n"+activity.getString(R.string.dev_boundary_close)
            textSize = 14f; val p = (16*resources.displayMetrics.density).toInt(); setPadding(p,p,p,p)
            setOnClickListener { close() }
        })
        FontSync.applyToTree(root)
        ReaderDialogs.tintCustomView(root,dark())
        window.setContentView(root)
        window.setOnDismissListener { close() }
        dialog = window
        window.show()
        ReaderDialogs.style(window,dark())
        window.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT)
    }
    fun close() {
        generation.incrementAndGet()
        job?.cancel(); job = null
        session?.close(); session = null
        image?.setImageDrawable(null); image = null
        displayed?.recycle(); displayed = null
        val previous = dialog; dialog = null
        previous?.setOnDismissListener(null); previous?.dismiss()
        page = -1
    }
}
