package com.moe.starflow.manga.render.erase

import android.graphics.Color
import android.graphics.BitmapFactory
import com.moe.starflow.manga.render.OverlayRenderer
import com.moe.starflow.manga.merge.PPOcrPostProcessing
import com.moe.starflow.manga.types.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/** Optional real whole-page replay. No bundled private samples or inferred accuracy labels. */
@RunWith(RobolectricTestRunner::class)
class EraseWholePageCorpusTest {
    @Test fun fullPageProductionPlanPreservesMaskAndProtectionInvariants() {
        val directory=System.getenv("ERASE_WHOLE_PAGE_CORPUS")
        assumeTrue(!directory.isNullOrBlank())
        val root=File(directory!!)
        val reports=JSONArray()
        val context=RuntimeEnvironment.getApplication()
        root.listFiles { file -> file.name.endsWith("-boxes.json") }!!.sorted().forEach { file ->
            val row=JSONObject(file.readText())
            assertEquals(1,row.getInt("detCalls"))
            assertEquals(2048,row.getInt("limit"))
            assertTrue(row.getBoolean("recComplete"))
            val sourceFile=File(row.getString("source"))
            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(sourceFile.readBytes()).joinToString("") { "%02x".format(it) }
            assertEquals(row.getString("sha256"),digest)
            val image=BitmapFactory.decodeFile(row.getString("source"))!!
            val w=image.width;val h=image.height
            val pixels=IntArray(w*h).also { image.getPixels(it,0,w,0,0,w,h) }
            assertTrue("Original page must contain decoded ink",pixels.any { (it and 255)<64 })
            val boxes=row.getJSONArray("boxes")
            val quads=(0 until boxes.length()).map { i -> boxes.getJSONObject(i).getJSONArray("quad").let { a -> FloatArray(8) { a.getDouble(it).toFloat() } } }
            val roster=row.getJSONArray("detRoster").let { a -> (0 until a.length()).map { i ->
                FloatArray(8) { j -> a.getJSONArray(i).getDouble(j).toFloat() }
            } }
            val geometry=OcrSourceGeometry.fromBoxes(w,h,roster)
            val captured=(0 until boxes.length()).map { i -> boxes.getJSONObject(i).getInt("sourceId").takeIf { it>=0 }
                ?.let { geometry.group(it,listOf(it)) } }
            val ocr=OcrResult(quads,(0 until boxes.length()).map { boxes.getJSONObject(it).getString("text") },
                (0 until boxes.length()).map { boxes.getJSONObject(it).getDouble("score").toFloat() },emptyList(),originalGeometries=captured)
            val (groups,_)=PPOcrPostProcessing.filterMergedRegions(PPOcrPostProcessing.runTextLineMerge(context,ocr,w,h,true,TextDirection.VERTICAL_RL))
            val source=captured.firstOrNull()?.source
            val regions=groups.map { group -> TranslatedBubble(group.rect,group.texts.joinToString(""),"译文",Color.WHITE,
                group.fontSize,group.direction,originalGeometry=source?.let { group.originalGeometryFrom(it) }) }
            val start=System.nanoTime()
            val plan=ErasePagePlanner.plan(w,h,regions,{ roi -> IntArray(roi.area) { i -> pixels[(roi.top+i/roi.width)*w+roi.left+i%roi.width] } })
            val ms=(System.nanoTime()-start)/1e6
            var changed=0L
            plan.entries.filter { it.accepted }.forEach { entry ->
                val quick=ErasePagePlanner.fill(entry,EraserFactory.MODE_SOLID)!!
                val fine=ErasePagePlanner.fill(entry,EraserFactory.MODE_MASK)!!
                for(i in quick.indices) {
                    if(entry.textMask!![i].toInt()==0) {
                        assertEquals(entry.sourcePixels!![i],quick[i]);assertEquals(entry.sourcePixels[i],fine[i])
                    } else {
                        assertEquals(0,entry.protection!![i].toInt())
                        assertEquals(1,entry.interior!![i].toInt())
                        if(quick[i]!=entry.sourcePixels!![i])changed++
                    }
                }
            }
            val ordinary=OverlayRenderer.renderOverlay(image,regions.map { it.copy(translatedText=".") },
                bgColor=Color.TRANSPARENT,fontSize=8f,autoFit=false)
            val ordinaryPixels=IntArray(w*h).also { ordinary.getPixels(it,0,w,0,0,w,h) }
            ordinary.recycle()
            val renderedChanges=JSONObject()
            val allowedChanges=ByteArray(w*h)
            plan.entries.filter { it.accepted }.forEach { entry ->
                val roi=entry.roi!!
                for(i in entry.textMask!!.indices) if(entry.textMask[i].toInt()!=0)
                    allowedChanges[(roi.top+i/roi.width)*w+roi.left+i%roi.width]=1
            }
            for((name,eraser) in listOf("quick" to SolidFillEraser(),"fine" to OtsuMaskEraser())) {
                val rendered=OverlayRenderer.renderOverlay(image,regions.map { it.copy(translatedText=".") },
                    bgColor=Color.TRANSPARENT,fontSize=8f,autoFit=false,eraser=eraser,eraseContext=EraseRenderContext(image))
                val output=IntArray(w*h).also { rendered.getPixels(it,0,w,0,0,w,h) }
                // Legacy Canvas clears transparent drawRect pixels in the ordinary path. A pixel
                // merely preserved from the source is not ink removal or an erasure-stage write.
                renderedChanges.put(name,output.indices.count { output[it]!=ordinaryPixels[it] && output[it]!=pixels[it] })
                for(i in output.indices) if(output[i]!=ordinaryPixels[i] && output[i]!=pixels[i])
                    assertEquals("${file.name}/$name pixel=${i%w},${i/w} before=${ordinaryPixels[i]} after=${output[i]} source=${pixels[i]} changed a pixel outside the text masks",1,allowedChanges[i].toInt())
                rendered.recycle()
            }
            image.recycle()
            val reasons=JSONObject()
            plan.entries.groupingBy { it.reason.name }.eachCount().forEach { (key,value) -> reasons.put(key,value) }
            val maskRoot=File(root,"masks").apply { mkdirs() }
            val interiors=JSONArray(plan.entries.filter { it.accepted }.map { entry ->
                val name="${file.nameWithoutExtension}-${entry.regionIndex}.bin"
                File(maskRoot,name).writeBytes(entry.interior!!)
                JSONObject().put("group",entry.regionIndex).put("file","masks/$name")
                    .put("roi",JSONArray(listOf(entry.roi!!.left,entry.roi.top,entry.roi.right,entry.roi.bottom)))
            })
            val report=JSONObject().put("file",file.name).put("sha256",row.getString("sha256")).put("tier",row.getString("tier"))
                .put("size",JSONArray(listOf(w,h))).put("detMembers",quads.size).put("detAllMembers",roster.size).put("recRetained",ocr.scores.count { it>=.5f })
                .put("groups",groups.size).put("boundaryAccepted",plan.boundaryPage.results.count { it.reason==BoundaryReason.ACCEPTED })
                .put("eraseAccepted",plan.entries.count { it.accepted }).put("reasons",reasons).put("pixels",plan.boundaryPage.analyzedPixels)
                .put("analysisMs",ms).put("changedInkPixels",changed).put("outsideMaskChanges",0).put("protectedChanges",0)
                .put("productionRenderChangedPixels",renderedChanges)
                .put("interiors",interiors)
                .put("details",JSONArray(plan.entries.map { entry -> JSONObject().put("group",entry.regionIndex).put("reason",entry.reason)
                    .put("detail",entry.detail).put("invalidMembers",JSONArray(source?.members?.filter { !it.isReliable }?.map { it.points } ?: emptyList<List<Float>>())) }))
            reports.put(report)
        }
        assertTrue(reports.length()>0)
        File(root,"erase-results.json").writeText(JSONObject().put("policy",ErasePagePlanner.POLICY_VERSION)
            .put("note","Whole-page replay; no frozen pixel ground truth, counts are not recall or visual acceptance.")
            .put("pages",reports).toString(2))
    }
}
