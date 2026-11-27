package com.moe.starflow.manga.debug

import com.moe.starflow.manga.types.OcrResult
import com.moe.starflow.manga.render.erase.BoundaryPage
import com.moe.starflow.manga.render.erase.BoundaryConfidence
import com.moe.starflow.manga.render.erase.BoundaryReason
import java.util.Locale

/** Counts observed losses; no ground truth is inferred from a surviving DET box. */
internal object PpPageDiagnostics {
    fun lines(version: String, detModel: String, recModel: String, input: String,
              detected: Int, detDiscarded: Int, ocr: OcrResult, groupDiscarded: Int,
              groups: Int, page: BoundaryPage?, recInputCount: Int,
              eraseSummary: String? = null, boundaryStatus: String? = null): List<String> {
        val rec = ocr.recDebug
        val emptyRec = rec?.discardedTexts?.count { it.isBlank() } ?: 0
        val recDiscarded = (rec?.discardedBoxes?.size ?: 0) - emptyRec
        val budget = page?.results?.count { it.reason == BoundaryReason.PAGE_BUDGET_EXCEEDED || it.reason == BoundaryReason.ROI_TOO_LARGE } ?: 0
        val boundary = page?.results?.count { it.confidence == BoundaryConfidence.LOW && it.reason != BoundaryReason.PAGE_BUDGET_EXCEEDED && it.reason != BoundaryReason.ROI_TOO_LARGE } ?: 0
        return buildList {
            add("$version DET=$detModel REC=$recModel")
            if (!eraseSummary.isNullOrBlank()) add(eraseSummary)
            add("input=$input; whole-page DET calls=1; REC inputs=$recInputCount; DET retained=$detected")
            add("timing DET=${ms(ocr.elapseList.getOrElse(0) { 0f })}ms REC=${ms(ocr.elapseList.getOrElse(3) { 0f })}ms")
            add("loss DET-filter=$detDiscarded REC-empty=$emptyRec REC-filter=$recDiscarded group-filter=$groupDiscarded; groups=$groups")
            add("loss boundary=$boundary budget=$budget render=not-run (debug); boundary-analysis=${boundaryStatus ?: if(page == null) "off" else "on"}")
            add("Unseen DET omissions require annotated source pages; these counts do not measure recall.")
        }
    }
    private fun ms(seconds: Float) = String.format(Locale.ROOT, "%.1f", seconds * 1000)
}
