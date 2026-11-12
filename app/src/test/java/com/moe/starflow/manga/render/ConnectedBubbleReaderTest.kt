package com.moe.starflow.manga.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PointF
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.manga.merge.TextRegionMerger
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.manga.types.*
import com.moe.starflow.mangaimport.translate.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File

/** Replays one intact page and its exact private reader evidence, without any model call. */
@RunWith(RobolectricTestRunner::class)
@Config(shadows=[RecordingCanvasFixture::class])
class ConnectedBubbleReaderTest {
    @get:Rule val temporary=TemporaryFolder()
    @Test fun savedConnectedLobesRemainErasableAndWideParagraphGapStaysSeparate() {
        val path=System.getenv("MANGA_CONNECTED_CORPUS")
        assumeTrue(!path.isNullOrBlank())
        val root=File(path!!)
        val row=JSONObject(File(root,"phone-20-4144.json").readText())
        val directory=temporary.newFolder()
        File(root,"geometry-4144.bin").copyTo(File(directory,"4144.bin"))
        val source=BitmapFactory.decodeFile(File(root,"source.png").path)!!
        assertEquals(1280,source.width);assertEquals(1807,source.height)
        val before=IntArray(source.width*source.height).also { source.getPixels(it,0,source.width,0,0,source.width,source.height) }
        val payload=row.getString("bubbleRects")
        val decoded=PageTranslationCodec.fromRow(ImportedPageTranslation(20,4144,2,row.getString("sourceText"),
            row.getString("translatedText"),payload),48f,Color.WHITE)!!
        val bubbles=ReaderEraseSession(directory).restore(4144,payload,decoded,source)
        assertTrue(bubbles.all { it.originalGeometry!=null })
        val plan=ErasePagePlanner.plan(source.width,source.height,bubbles,{ roi -> IntArray(roi.area).also {
            source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height)
        } })
        val report=JSONObject().put("plan",JSONArray(plan.entries.map { JSONObject().put("index",it.regionIndex)
            .put("boundary",it.boundaryReason).put("erase",it.reason).put("detail",it.detail).put("metrics",it.metrics) }))
        val sourceFrame=bubbles.first().originalGeometry!!.source
        val retained=bubbles.flatMap { it.originalGeometry!!.memberIds }.toSet()
        val members=sourceFrame.members.filter { it.id in retained }
        val lines=members.map { m -> TextRegion(QuadBox(Array(4) { PointF(m.points[it*2],m.points[it*2+1]) }),
            text="member${m.id}",sourceMemberId=m.id) }
        TextRegionMerger.refreshParams(RuntimeEnvironment.getApplication())
        val groups=TextRegionMerger.merge(lines,source=source)
        report.put("freshGroups",JSONArray(groups.map { g -> g.members.map { it.sourceMemberId } }))
        val fresh=groups.map { g -> TranslatedBubble(g.rect,g.texts.joinToString(""),"完整测试译文",Color.WHITE,
            g.fontSize,g.direction,angle=g.angle,centerX=g.center.x,centerY=g.center.y,originalGeometry=g.originalGeometryFrom(sourceFrame)) }
        for((generation,regions) in listOf("saved" to bubbles,"fresh" to fresh))
        for((name,eraser) in listOf("quick" to SolidFillEraser(),"fine" to OtsuMaskEraser())) {
          for(density in listOf(1f,3.25f))for(scale in listOf(1f,2f)) {
            RecordingCanvasFixture.texts.clear()
            val factor=scale.toInt()
            val base=if(factor==1)source else Bitmap.createBitmap(source.width*factor,source.height*factor,Bitmap.Config.ARGB_8888).apply {
                setPixels(IntArray(width*height) { before[(it/width/factor)*source.width+(it%width/factor)] },0,width,0,0,width,height)
            }
            val out=OverlayRenderer.renderOverlay(base,regions,mergeOverlap=false,bgColor=-805306369,
                eraser=eraser,eraseContext=EraseRenderContext(source),autoFit=true,density=density,renderScale=scale,baseScale=scale)
            val log=ShadowLog.getLogsForTag("MangaErase").last().msg
            report.put("$generation-$name-$density-$scale",log)
            assertTrue("Every pixel-proven group must commit: $log",log.contains("committed=${regions.size} "))
            if(generation=="saved" && factor==1) {
                val allowed=BooleanArray(before.size)
                plan.entries.forEach { e -> val roi=e.roi!!;val mask=e.textMask!!
                    for(i in mask.indices)if(mask[i].toInt()!=0)allowed[(roi.top+i/roi.width)*source.width+roi.left+i%roi.width]=true
                }
                val after=IntArray(before.size).also { out.getPixels(it,0,source.width,0,0,source.width,source.height) }
                var changed=0
                for(i in before.indices)if(before[i]!=after[i]) {
                    assertTrue("Erasure cannot write outside its text Mask at $i",allowed[i]);changed++
                }
                assertTrue("Accepted plans must actually erase ink",changed>0)
                report.put("$name-changedInk",changed)
                if(name=="quick" && density==3.25f)File(root,"erased-base.png").outputStream().use {
                    out.compress(Bitmap.CompressFormat.PNG,100,it)
                }
            }
            out.recycle()
            if(base!==source)base.recycle()
          }
        }
        assertArrayEquals(before,IntArray(before.size).also { source.getPixels(it,0,source.width,0,0,source.width,source.height) })
        File(root,"replay-results.json").writeText(report.toString(2))
        source.recycle()
        assertTrue("Exact closed connected lobes must produce a text Mask: $report",plan.entries[2].accepted && plan.entries[3].accepted)
        val memberSets=groups.map { it.members.mapNotNull { m -> m.sourceMemberId }.toSet() }.toSet()
        for(expected in listOf(setOf(23,24,25),setOf(22,21),setOf(27,26,28)))
            assertTrue("Each connected lobe must remain one independent paragraph: $report",expected in memberSets)
    }
}
