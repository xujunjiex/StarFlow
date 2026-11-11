package com.moe.starflow.manga.debug

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import androidx.preference.PreferenceManager
import com.moe.starflow.manga.config.MangaModeConfig
import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.merge.PPOcrPostProcessing
import com.moe.starflow.manga.render.erase.BoundaryPage
import com.moe.starflow.manga.render.erase.BubbleBoundaryAnalyzer
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.VerticalFlow
import com.moe.starflow.utils.CustomPreference

/** Owns one original page and immutable analysis. No translation, history, or reader cache writes. */
internal class MangaPageDebugFrame(val source: Bitmap, val boundary: BoundaryPage?, val info: List<String> = emptyList(), val legacy: (() -> Bitmap)?)

internal object MangaPageDebugRunner {
    fun enabled(prefs: SharedPreferences, engine: DetEngine): Boolean = prefs.getBoolean(key(engine),false)
    fun key(engine: DetEngine): String = when(engine) {
        DetEngine.PP_OCR_V5 -> "PPOcrV5_Debug_View"
        DetEngine.PP_OCR_V6 -> "PPOcrV6_Debug_View"
        DetEngine.MLKIT -> "MLKit_Debug_View"
        DetEngine.RT_DETR_V2 -> "RTDetrV2_Debug_View"
    }

    /** Caller owns source until this returns, then transfers it to the session. Called under OcrLock. */
    suspend fun prepare(context: Context, source: Bitmap, engine: DetEngine, check: () -> Unit): MangaPageDebugFrame {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val lang = CustomPreference.getInstance(context).getString("Source_Language","ja")
        check()
        when(engine) {
            DetEngine.MLKIT -> {
                val data = DetectionBridge.detectWithMLKitDebug(source,lang)
                check()
                return MangaPageDebugFrame(source,null,MangaDebugOverlays.buildMLKitInfoLines(data)) { MangaDebugOverlays.renderMLKitDebugOverlay(source,data) }
            }
            DetEngine.RT_DETR_V2 -> {
                ComicBubbleDetector.initialize(context)
                val data = DetectionBridge.detectWithRTDetrV2Debug(source,prefs.getBoolean(MangaModeConfig.KEY_KEEP_TEXT_FREE,true))
                check()
                return MangaPageDebugFrame(source,null,MangaDebugOverlays.buildRTDetrInfoLines(data,prefs.getBoolean(MangaModeConfig.KEY_KEEP_TEXT_FREE,true))) { MangaDebugOverlays.renderRTDetrV2DebugOverlay(source,data) }
            }
            else -> Unit
        }
        val v6 = engine == DetEngine.PP_OCR_V6
        val filter = PpRegionSizeFilter.read(prefs)
        val ocr = if (v6) {
            PPOcrV6Engine.initialize(context)
            PPOcrV6Engine.runOCR(context,source,useDet=true,mangaSizeFilter=filter)
        } else {
            PPOcrV5Engine.initialize(context)
            val recLang = PPOcrV5Engine.resolveRecLang(context,lang).first
                ?: error(context.getString(com.moe.starflow.R.string.toast_lang_unsupported_v5,lang))
            PPOcrV5Engine.runOCR(context,source,recLang,useDet=true,mangaSizeFilter=filter)
        }
        check()
        val direction = VerticalFlow.fromPref(prefs.getString("Manga_Text_Direction","0")).toTextDirection()
        val merged = PPOcrPostProcessing.filterMergedRegions(PPOcrPostProcessing.runTextLineMerge(context,ocr,source.width,source.height,
            isV6=v6,textDirection=direction)).first
        val page = if (prefs.getBoolean(BubbleBoundaryDebugOverlay.KEY_ENABLED,false)) {
            BubbleBoundaryAnalyzer.analyzePage(source.width,source.height,BubbleBoundaryDebugOverlay.groups(merged), { roi ->
                IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
            },check)
        } else null
        val threshold = prefs.getFloat(if (v6) "ppocrv6_text_score" else "ppocr_text_score_thresh",.5f)
        val render: ()->Bitmap
        val discarded: PpMangaDetection.Pass
        if (v6) {
            val det = PPOcrV6Engine.runDetForDebug(context,source,filter)
            check()
            render = { MangaDebugOverlays.renderPPOcrV6DebugWithMerge(source,ocr,merged,det,threshold) }
            discarded=PpMangaDetection.Pass(det.keptBoxes,det.keptScores,det.discardedBoxes,det.discardedScores,det.discardedReasons)
        } else {
            val det = PPOcrV5Engine.runDetForDebug(context,source,filter)
            check()
            render = { MangaDebugOverlays.renderPPOcrV5DebugWithMerge(source,ocr,merged,det,threshold) }
            discarded=PpMangaDetection.Pass(det.keptBoxes,det.keptScores,det.discardedBoxes,det.discardedScores,det.discardedReasons)
        }
        val info=MangaDebugOverlays.buildPPOcrInfoLines(
            listOf("$engine ${source.width}×${source.height}","det=${ocr.boxes.size} discarded=${discarded.discarded.size} groups=${merged.size}"),
            ocr,merged,discarded.discarded,discarded.discardedScores,discarded.reasons,CustomPreference.getInstance(context),
            if(v6) "ppocrv6_det_box_thresh" else "ppocr_det_box_thresh",if(v6) .5f else .3f,
            if(v6) "ppocrv6_det_unclip_ratio" else "ppocr_det_unclip_ratio",
            if(v6) "ppocrv6_text_score" else "ppocr_text_score_thresh",.5f)+
            (page?.let { BubbleBoundaryDebugOverlay.details(it) } ?: emptyList())
        return MangaPageDebugFrame(source,page,info,render)
    }
}
