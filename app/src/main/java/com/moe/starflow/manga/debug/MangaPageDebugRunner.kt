package com.moe.starflow.manga.debug

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import androidx.preference.PreferenceManager
import com.moe.starflow.manga.config.MangaModeConfig
import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.merge.PPOcrPostProcessing
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.manga.types.OcrSourceGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import android.graphics.Color
import com.moe.starflow.manga.render.erase.BubbleBoundaryAnalyzer
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.VerticalFlow
import com.moe.starflow.utils.CustomPreference

/** Owns one original page and immutable analysis. No translation, history, or reader cache writes. */
internal class MangaPageDebugFrame(val source: Bitmap, val boundary: BoundaryPage?, val info: List<String> = emptyList(), val erasePlan: ErasePagePlan? = null, val legacy: (() -> Bitmap)?)

internal object MangaPageDebugRunner {
    fun enabled(prefs: SharedPreferences, engine: DetEngine): Boolean = prefs.getBoolean(key(engine),false)
    fun key(engine: DetEngine): String = when(engine) {
        DetEngine.PP_OCR_V5 -> "PPOcrV5_Debug_View"
        DetEngine.PP_OCR_V6 -> "PPOcrV6_Debug_View"
        DetEngine.MLKIT -> "MLKit_Debug_View"
        DetEngine.RT_DETR_V2 -> "RTDetrV2_Debug_View"
    }

    /** Caller owns source until this returns, then transfers it to the session. Called under OcrLock. */
    suspend fun prepare(context: Context, source: Bitmap, engine: DetEngine, check: () -> Unit,
                        afterOcr:()->Unit={}): MangaPageDebugFrame {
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
        lateinit var v6Det: PPOcrV6Engine.DebugDetResult
        lateinit var v5Det: PPOcrV5Engine.DebugDetResult
        val ocr = if (v6) {
            PPOcrV6Engine.initialize(context)
            PPOcrV6Engine.runOCR(context,source,useDet=true,mangaSizeFilter=filter,onDetection={ v6Det=it })
        } else {
            PPOcrV5Engine.initialize(context)
            val recLang = PPOcrV5Engine.resolveRecLang(context,lang).first
                ?: error(context.getString(com.moe.starflow.R.string.toast_lang_unsupported_v5,lang))
            PPOcrV5Engine.runOCR(context,source,recLang,useDet=true,mangaSizeFilter=filter,onDetection={ v5Det=it })
        }
        check()
        val direction = VerticalFlow.fromPref(prefs.getString("Manga_Text_Direction","0")).toTextDirection()
        val (merged, groupDiscarded) = PPOcrPostProcessing.filterMergedRegions(PPOcrPostProcessing.runTextLineMerge(context,ocr,source.width,source.height,
            isV6=v6,textDirection=direction))
        val actualModels = if(v6) PPOcrV6Engine.loadedDetModel to PPOcrV6Engine.loadedRecModel
            else "det_v5.onnx · mobile · downloaded" to "rec_${PPOcrV5Engine.resolveRecLang(context,lang).first?.let { if(it==PPOcrV5Engine.RecLang.JA) "zh" else it.code }}.onnx · downloaded"
        val detSize=if(v6) PPOcrV6Engine.lastDetSize else PPOcrV5Engine.lastDetSize
        val recCount=if(v6) PPOcrV6Engine.lastRecInputCount else PPOcrV5Engine.lastRecInputCount
        // Native inference has exited. Boundary/glyph analysis must not block the next OCR page.
        afterOcr()
        val page = if (prefs.getBoolean(BubbleBoundaryDebugOverlay.KEY_ENABLED,false)) {
            BubbleBoundaryAnalyzer.analyzePage(source.width,source.height,BubbleBoundaryDebugOverlay.groups(merged), { roi ->
                IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
            },check)
        } else null
        val threshold = prefs.getFloat(if (v6) "ppocrv6_text_score" else "ppocr_text_score_thresh",.5f)
        val render: ()->Bitmap
        val discarded: Triple<List<FloatArray>,List<Float>,List<String>>
        if (v6) {
            val det = v6Det
            check()
            render = { MangaDebugOverlays.renderPPOcrV6DebugWithMerge(source,ocr,merged,det,threshold) }
            discarded=Triple(det.discardedBoxes,det.discardedScores,det.discardedReasons)
        } else {
            val det = v5Det
            check()
            render = { MangaDebugOverlays.renderPPOcrV5DebugWithMerge(source,ocr,merged,det,threshold) }
            discarded=Triple(det.discardedBoxes,det.discardedScores,det.discardedReasons)
        }
        // Preserve all observed DET members, including REC/content rejects, to protect untranslated ink.
        val roster = (if(v6) v6Det.keptBoxes else v5Det.keptBoxes) + discarded.first
        val geometry = OcrSourceGeometry.fromBoxes(source.width,source.height,roster)
        val debugRegions = merged.mapIndexed { index, group ->
            val ids = group.members.map { member ->
                val points=FloatArray(8) { j -> if(j%2==0) member.quad.pts[j/2].x else member.quad.pts[j/2].y }
                roster.indices.filter { roster[it].contentEquals(points) }.singleOrNull()
            }
            TranslatedBubble(group.rect,group.texts.joinToString(""),"debug",Color.WHITE,group.fontSize,group.direction,
                originalGeometry=if(ids.any { it==null }) null else geometry.group(index,ids.filterNotNull()))
        }
        val plan = page?.let { ErasePagePlanner.planFromBoundary(source.width,source.height,debugRegions,it,{ roi ->
            IntArray(roi.area).also { pixels -> source.getPixels(pixels,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
        },check) }
        val diagnostics = PpPageDiagnostics.lines(if(v6) "PP-OCRv6" else "PP-OCRv5",actualModels.first,actualModels.second,
            detSize,
            if(v6) v6Det.keptBoxes.size else v5Det.keptBoxes.size,discarded.first.size,ocr,groupDiscarded.size,merged.size,page,
            recCount)
        val info=MangaDebugOverlays.buildPPOcrInfoLines(
            diagnostics,
            ocr,merged,discarded.first,discarded.second,discarded.third,CustomPreference.getInstance(context),
            if(v6) "ppocrv6_det_box_thresh" else "ppocr_det_box_thresh",if(v6) .5f else .3f,
            if(v6) "ppocrv6_det_unclip_ratio" else "ppocr_det_unclip_ratio",
            if(v6) "ppocrv6_text_score" else "ppocr_text_score_thresh",.5f)+
            (page?.let { BubbleBoundaryDebugOverlay.details(it) } ?: emptyList())
        return MangaPageDebugFrame(source,page,info + (plan?.entries?.map { "erase-plan #${it.regionIndex+1} ${it.reason} mask=${it.textMask?.count { pixel -> pixel.toInt()!=0 } ?: 0}" } ?: emptyList()),plan,render)
    }
}
