package com.moe.starflow.manga.merge

import android.graphics.BitmapFactory
import android.graphics.Color
import com.moe.starflow.manga.engine.PPOcrV6Engine
import com.moe.starflow.manga.render.OverlayRenderer
import com.moe.starflow.manga.render.erase.*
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

/** Optional replay of saved single-inference, full-page OCR; private pages stay local. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(shadows=[com.moe.starflow.manga.render.RecordingCanvasFixture::class])
class TextGroupingWholePageTest {
    @Test fun replayPreservesMembersAndReportsEveryRefusalStage() {
        val directory=System.getenv("MANGA_GROUPING_CORPUS")
        assumeTrue(!directory.isNullOrBlank())
        val root=File(directory!!)
        val expectations=File(root,"expectations.json").takeIf { it.exists() }?.let { JSONObject(it.readText()) }
        val reports=JSONArray()
        root.listFiles { f -> f.name.endsWith("-boxes.json") }!!.sorted().forEach { file ->
            val row=JSONObject(file.readText())
            assertEquals(1,row.getInt("detCalls"))
            val original=File(row.getString("source"))
            assertEquals(row.getString("sha256"),java.security.MessageDigest.getInstance("SHA-256")
                .digest(original.readBytes()).joinToString("") { "%02x".format(it) })
            val image=BitmapFactory.decodeFile(original.path)!!
            val boxes=row.getJSONArray("boxes")
            fun points(a:JSONArray)=FloatArray(8) { a.getDouble(it).toFloat() }
            val roster=row.getJSONArray("detRoster")
            val source=OcrSourceGeometry.fromBoxes(image.width,image.height,(0 until roster.length()).map { points(roster.getJSONArray(it)) })
            val ocr=OcrResult((0 until boxes.length()).map { points(boxes.getJSONObject(it).getJSONArray("quad")) },
                (0 until boxes.length()).map { boxes.getJSONObject(it).getString("text") },
                (0 until boxes.length()).map { boxes.getJSONObject(it).getDouble("score").toFloat() },emptyList(),
                originalGeometries=(0 until boxes.length()).map { i -> boxes.getJSONObject(i).getInt("sourceId")
                    .takeIf { it>=0 }?.let { source.group(it,listOf(it)) } })
            val lines=PPOcrV6Engine.ocrResultToTextLines(ocr,image.width,image.height).map { it.toTextRegion() }
            TextRegionMerger.refreshParams(RuntimeEnvironment.getApplication())
            val groups=TextRegionMerger.merge(lines,source=image)
            assertEquals(lines.indices.toSet(),groups.flatMap { it.memberIndices }.toSet())
            assertEquals(lines.size,groups.sumOf { it.members.size })
            val kept=PPOcrPostProcessing.filterMergedRegions(groups).first
            val bubbles=kept.map { g -> TranslatedBubble(g.rect,g.texts.joinToString(""),"完整测试译文",Color.WHITE,
                g.fontSize,g.direction,angle=g.angle,centerX=g.center.x,centerY=g.center.y,originalGeometry=g.originalGeometryFrom(source)) }
            val plan=ErasePagePlanner.plan(image.width,image.height,bubbles,{ roi -> IntArray(roi.area).also {
                image.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height)
            } })
            val details=JSONArray(kept.mapIndexed { i,g ->
                val entry=plan.entries[i]
                val boundary=plan.boundaryPage.results.first { it.group.id==i }
                val missing=JSONArray()
                if(boundary.interior!=null && boundary.roi!=null) {
                    val roi=boundary.roi
                    val present=bubbles.flatMap { it.originalGeometry!!.memberIds }.toSet()
                    for(member in source.members.filter { it.id !in present }) {
                        var n=0;var ink=0
                        val xs=member.points.filterIndexed { j,_ -> j%2==0 };val ys=member.points.filterIndexed { j,_ -> j%2==1 }
                        val l=maxOf(roi.left,kotlin.math.floor(xs.min()).toInt());val r=minOf(roi.right,kotlin.math.ceil(xs.max()).toInt())
                        val t=maxOf(roi.top,kotlin.math.floor(ys.min()).toInt());val b=minOf(roi.bottom,kotlin.math.ceil(ys.max()).toInt())
                        for(y in t until b)for(x in l until r) {
                            val at=(y-roi.top)*roi.width+x-roi.left
                            if(boundary.interior[at].toInt()!=0 && BoundaryGeometry.contains(BoundaryQuad(member.points.toFloatArray()),x+.5f,y+.5f)) {
                                n++;if((image.getPixel(x,y)and 255)<200)ink++
                            }
                        }
                        if(n>0)missing.put(JSONObject().put("id",member.id).put("overlap",n).put("ink",ink).put("quad",JSONArray(member.points)))
                    }
                }
                JSONObject().put("members",JSONArray(g.memberIndices)).put("sourceIds",JSONArray(g.members.map { it.sourceMemberId }))
                    .put("texts",JSONArray(g.texts)).put("rect",JSONArray(listOf(g.rect.left,g.rect.top,g.rect.right,g.rect.bottom)))
                    .put("boundary",boundary.reason).put("metrics",boundary.metrics.toString()).put("erase",entry.reason).put("detail",entry.detail).put("missing",missing)
                    .put("candidates",JSONArray(entry.layoutCandidates.map { listOf(it.left,it.top,it.right,it.bottom) })).put("angle",g.angle)
            })
            var changed=0
            for(entry in plan.entries.filter { it.accepted }) {
                val quick=ErasePagePlanner.fill(entry,EraserFactory.MODE_SOLID)!!
                val fine=ErasePagePlanner.fill(entry,EraserFactory.MODE_MASK)
                assertNotNull("${file.name} group=${entry.regionIndex} fine fill must have reachable background",fine)
                fine!!
                for(i in quick.indices) {
                    if(entry.textMask!![i].toInt()==0) {
                        assertEquals(entry.sourcePixels!![i],quick[i]);assertEquals(entry.sourcePixels[i],fine[i])
                    } else {
                        assertEquals(0,entry.protection!![i].toInt());assertEquals(1,entry.interior!![i].toInt())
                        if(quick[i]!=entry.sourcePixels!![i])changed++
                    }
                }
            }
            val sourceBefore=IntArray(image.width*image.height).also { image.getPixels(it,0,image.width,0,0,image.width,image.height) }
            com.moe.starflow.manga.render.RecordingCanvasFixture.texts.clear()
            val rendered=OverlayRenderer.renderOverlay(image,bubbles,bgColor=Color.TRANSPARENT,autoFit=true,
                eraser=SolidFillEraser(),eraseContext=EraseRenderContext(image),density=3.25f)
            assertEquals("Every translation must reach Canvas, including refused erasure groups",bubbles.size,
                com.moe.starflow.manga.render.RecordingCanvasFixture.texts.sumOf { text -> text.count { it=='译' } })
            val renderLog=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
            com.moe.starflow.manga.render.RecordingCanvasFixture.texts.clear()
            val fineRendered=OverlayRenderer.renderOverlay(image,bubbles,bgColor=Color.TRANSPARENT,autoFit=true,
                eraser=OtsuMaskEraser(),eraseContext=EraseRenderContext(image),density=3.25f)
            assertEquals("Fine mode must keep every translated paragraph",bubbles.size,
                com.moe.starflow.manga.render.RecordingCanvasFixture.texts.sumOf { text -> text.count { it=='译' } })
            val fineRenderLog=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
            if(row.optBoolean("exportEraseBase"))File(root,file.nameWithoutExtension+"-erase-base.png").outputStream().use {
                rendered.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
            }
            val lineChanges=JSONArray()
            row.optJSONArray("lineChecks")?.let { checks -> for(c in 0 until checks.length()) {
                val keep=checks.getJSONObject(c);val rect=keep.getJSONArray("rect")
                var changed=0
                for(y in rect.getInt(1) until rect.getInt(3))for(x in rect.getInt(0) until rect.getInt(2)) {
                    if(image.getPixel(x,y)!=rendered.getPixel(x,y))changed++
                }
                lineChanges.put(JSONObject().put("name",keep.getString("name")).put("changedPixels",changed))
            } }
            val eraseChecks=JSONArray()
            row.optJSONArray("eraseChecks")?.let { checks -> for(c in 0 until checks.length()) {
                val expectedInk=checks.getJSONObject(c);val rect=expectedInk.getJSONArray("rect")
                var ink=0;var quickRemoved=0;var fineRemoved=0
                for(y in rect.getInt(1) until rect.getInt(3))for(x in rect.getInt(0) until rect.getInt(2)) {
                    if((image.getPixel(x,y) and 255)>=180)continue
                    ink++
                    if((rendered.getPixel(x,y) and 255)>230)quickRemoved++
                    if((fineRendered.getPixel(x,y) and 255)>230)fineRemoved++
                }
                assertTrue("A manually selected real text region must contain ink",ink>20)
                val name=expectedInk.getString("name")
                eraseChecks.put(JSONObject().put("name",name).put("ink",ink).put("quickRemoved",quickRemoved).put("fineRemoved",fineRemoved))
                assertTrue("${file.name} $name remains: quick=$quickRemoved/$ink fine=$fineRemoved/$ink",
                    quickRemoved>=ink*.98 && fineRemoved>=ink*.98)
            } }
            val expected=expectations?.optJSONArray(file.name)
            if(expected!=null)for(i in 0 until expected.length()) {
                val a=expected.getJSONArray(i)
                val ids=(0 until a.length()).map { a.getInt(it) }.toSet()
                val index=kept.indexOfFirst { it.memberIndices.toSet()==ids }
                assertTrue("${file.name} manual paragraph $ids must stay complete and independent",index>=0)
                assertTrue("${file.name} paragraph $ids must have a safe text Mask",plan.entries[index].accepted)
                for(log in listOf(renderLog,fineRenderLog)) {
                    val refusals=log.substringAfter("refusedGroups=").substringBefore(" pixels=")
                    assertFalse("${file.name} paragraph $ids must commit in both modes: $log",Regex("(?:\\{|, )$index=").containsMatchIn(refusals))
                }
            }
            val layoutLogs=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaEraseLayout").map { it.msg }
            org.robolectric.shadows.ShadowLog.clear()
            assertArrayEquals(sourceBefore,IntArray(image.width*image.height).also { image.getPixels(it,0,image.width,0,0,image.width,image.height) })
            rendered.recycle()
            fineRendered.recycle()
            reports.put(JSONObject().put("file",file.name).put("source",original.path)
                .put("lines",JSONArray(lines.mapIndexed { i,l -> JSONObject().put("id",i).put("text",l.text)
                    .put("quad",JSONArray(l.quad.pts.flatMap { listOf(it.x,it.y) })).put("font",l.quad.fontSize) }))
                .put("groups",details).put("render",renderLog).put("fineRender",fineRenderLog).put("density",3.25).put("layoutRefusals",JSONArray(layoutLogs))
                .put("changedInkPixels",changed).put("outsideMaskChanges",0).put("protectedChanges",0).put("eraseChecks",eraseChecks).put("lineChanges",lineChanges))
            image.recycle()
        }
        assertTrue(reports.length()>0)
        File(root,"grouping-results.json").writeText(reports.toString(2))
    }
}
