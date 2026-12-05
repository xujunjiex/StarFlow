package com.moe.starflow.manga.debug

import com.moe.starflow.manga.types.originalGeometryFrom

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import androidx.preference.PreferenceManager
import com.moe.starflow.manga.config.MangaModeConfig
import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.merge.PPOcrPostProcessing
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.manga.types.TranslatedBubble
import android.graphics.Color
import com.moe.starflow.manga.render.erase.BubbleBoundaryAnalyzer
import com.moe.starflow.manga.types.DetEngine
import com.moe.starflow.manga.types.VerticalFlow
import com.moe.starflow.utils.CustomPreference

/** Owns one original page and immutable analysis. No translation, history, or reader cache writes. */
internal class MangaPageDebugFrame(
    val source: Bitmap,
    val boundary: BoundaryPage?,
    val info: List<String> = emptyList(),
    val erasePlan: ErasePagePlan? = null,
    val boundaryMethodLabel: String = BubbleBoundaryDebugOverlay.METHOD_ALGO,
    val legacy: (() -> Bitmap)?
)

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
        val eraseConfigLine = BubbleBoundaryDebugOverlay.describeEraseConfig(prefs)
        when(engine) {
            DetEngine.MLKIT -> {
                val data = DetectionBridge.detectWithMLKitDebug(source,lang)
                check()
                return MangaPageDebugFrame(source,null,listOf(eraseConfigLine) + MangaDebugOverlays.buildMLKitInfoLines(data)) { MangaDebugOverlays.renderMLKitDebugOverlay(source,data) }
            }
            DetEngine.RT_DETR_V2 -> {
                ComicBubbleDetector.initialize(context)
                val data = DetectionBridge.detectWithRTDetrV2Debug(source,prefs.getBoolean(MangaModeConfig.KEY_KEEP_TEXT_FREE,true))
                check()
                return MangaPageDebugFrame(source,null,listOf(eraseConfigLine) + MangaDebugOverlays.buildRTDetrInfoLines(data,prefs.getBoolean(MangaModeConfig.KEY_KEEP_TEXT_FREE,true))) { MangaDebugOverlays.renderRTDetrV2DebugOverlay(source,data) }
            }
            else -> Unit
        }
        val v6 = engine == DetEngine.PP_OCR_V6
        val bubbleDebug = prefs.getBoolean(BubbleBoundaryDebugOverlay.KEY_ENABLED, false)
        val filter = PpRegionSizeFilter.read(prefs)
        lateinit var v6Det: PPOcrV6Engine.DebugDetResult
        lateinit var v5Det: PPOcrV5Engine.DebugDetResult
        val detStartNs = System.nanoTime()
        val ocr = if (bubbleDebug) {
            if (v6) {
                PPOcrV6Engine.initialize(context)
                v6Det = PPOcrV6Engine.runDetForDebug(context, source, mangaSizeFilter = filter)
                val detSec = (System.nanoTime() - detStartNs) / 1_000_000_000f
                BubbleBoundaryDebugOverlay.detOnlyOcrResult(
                    source.width, source.height, v6Det.keptBoxes, v6Det.sourceMembers, detSec
                )
            } else {
                PPOcrV5Engine.initialize(context)
                v5Det = PPOcrV5Engine.runDetForDebug(context, source, mangaSizeFilter = filter)
                val detSec = (System.nanoTime() - detStartNs) / 1_000_000_000f
                BubbleBoundaryDebugOverlay.detOnlyOcrResult(
                    source.width, source.height, v5Det.keptBoxes, v5Det.sourceMembers, detSec
                )
            }
        } else if (v6) {
            PPOcrV6Engine.initialize(context)
            PPOcrV6Engine.runOCR(context,source,useDet=true,mangaSizeFilter=filter,onDetection={ v6Det=it })
        } else {
            PPOcrV5Engine.initialize(context)
            val recLang = PPOcrV5Engine.resolveRecLang(context,lang).first
                ?: error(context.getString(com.moe.starflow.R.string.toast_lang_unsupported_v5,lang))
            PPOcrV5Engine.runOCR(context,source,recLang,useDet=true,mangaSizeFilter=filter,onDetection={ v5Det=it })
        }
        val detMs = (System.nanoTime() - detStartNs) / 1_000_000L
        check()
        val direction = VerticalFlow.fromPref(prefs.getString("Manga_Text_Direction","0")).toTextDirection()
        val mergeStartNs = System.nanoTime()
        val rawMerged = try {
            com.moe.starflow.manga.merge.TextRegionMerger.enableDebugLogging(true)
            PPOcrPostProcessing.runTextLineMerge(context, ocr, source.width, source.height,
                isV6 = v6, textDirection = direction, source = source)
        } finally {
            com.moe.starflow.manga.merge.TextRegionMerger.enableDebugLogging(false)
        }
        val mergeMs = (System.nanoTime() - mergeStartNs) / 1_000_000L
        val (merged, groupDiscarded) = if (bubbleDebug) {
            rawMerged to emptyList()
        } else {
            PPOcrPostProcessing.filterMergedRegions(rawMerged)
        }
        val actualModels = when {
            bubbleDebug && v6 -> PPOcrV6Engine.loadedDetModel to "已跳过 REC（气泡边界调试）"
            bubbleDebug -> "det_v5.onnx · mobile · downloaded" to "已跳过 REC（气泡边界调试）"
            v6 -> PPOcrV6Engine.loadedDetModel to PPOcrV6Engine.loadedRecModel
            else -> "det_v5.onnx · mobile · downloaded" to "rec_${PPOcrV5Engine.resolveRecLang(context,lang).first?.let { if(it==PPOcrV5Engine.RecLang.JA) "zh" else it.code }}.onnx · downloaded"
        }
        val detSize=if(v6) PPOcrV6Engine.lastDetSize else PPOcrV5Engine.lastDetSize
        val recCount=if(bubbleDebug) 0 else if(v6) PPOcrV6Engine.lastRecInputCount else PPOcrV5Engine.lastRecInputCount
        // Native inference has exited. Boundary/glyph analysis must not block the next OCR page.
        afterOcr()
        // Reuse the production roster/IDs; weak debug proposals never become OCR members.
        val geometry = ocr.originalGeometries.firstNotNullOfOrNull { it?.source }
        val debugRegions = merged.map { group ->
            TranslatedBubble(group.rect,group.texts.joinToString(""),"debug",Color.WHITE,group.fontSize,group.direction,
                originalGeometry=geometry?.let { group.originalGeometryFrom(it) })
        }
        val boundaryAnalysis = if (bubbleDebug) {
            BubbleBoundaryDebugOverlay.analyzePageForDebug(
                context = context,
                source = source,
                groups = BubbleBoundaryDebugOverlay.groups(merged),
                regions = debugRegions,
                prefs = prefs,
                check = check
            )
        } else null
        val page = boundaryAnalysis?.page
        val threshold = prefs.getFloat(
            if (v6) "ppocrv6_text_score" else "ppocr_text_score_thresh",
            com.moe.starflow.manga.config.PPOcrDefault.TEXT_SCORE_THRESH,
        )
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
        val plan = boundaryAnalysis?.erasePlan
        val boundaryStatus = boundaryAnalysis?.let { "${it.methodLabel} (${it.statusLabel})" } ?: "off"
        val timingLine = if (boundaryAnalysis != null) {
            listOf("调试耗时: DET=${detMs}ms | 合并=${mergeMs}ms | 气泡检测=${boundaryAnalysis.bubbleMs}ms | 规划=${boundaryAnalysis.planMs}ms (已跳过REC)")
        } else emptyList()
        val diagnostics = timingLine + PpPageDiagnostics.lines(if(v6) "PP-OCRv6" else "PP-OCRv5",actualModels.first,actualModels.second,
            detSize,
            if(v6) v6Det.keptBoxes.size else v5Det.keptBoxes.size,discarded.first.size,ocr,groupDiscarded.size,merged.size,page,
            recCount, eraseSummary = boundaryAnalysis?.eraseConfigSummary ?: eraseConfigLine, boundaryStatus = boundaryStatus)
        val info=MangaDebugOverlays.buildPPOcrInfoLines(
            diagnostics,
            ocr,merged,discarded.first,discarded.second,discarded.third,CustomPreference.getInstance(context),
            if(v6) "ppocrv6_det_box_thresh" else "ppocr_det_box_thresh",
            if(v6) com.moe.starflow.manga.config.PPOcrDefault.DET_BOX_THRESH_V6 else com.moe.starflow.manga.config.PPOcrDefault.DET_BOX_THRESH_V5,
            if(v6) "ppocrv6_det_unclip_ratio" else "ppocr_det_unclip_ratio",
            if(v6) "ppocrv6_text_score" else "ppocr_text_score_thresh",
            com.moe.starflow.manga.config.PPOcrDefault.TEXT_SCORE_THRESH)+
            (page?.let { BubbleBoundaryDebugOverlay.details(it, boundaryAnalysis.methodLabel) } ?: emptyList())
        return MangaPageDebugFrame(
            source = source,
            boundary = page,
            info = info + (plan?.entries?.map { "erase-plan #${it.regionIndex+1} ${it.reason} mask=${it.textMask?.count { pixel -> pixel.toInt()!=0 } ?: 0}" } ?: emptyList()),
            erasePlan = plan,
            legacy = if (page != null) null else render,
            boundaryMethodLabel = boundaryAnalysis?.methodLabel ?: BubbleBoundaryDebugOverlay.METHOD_ALGO
        )
    }
}
