package com.moe.starflow.manga.render

import android.graphics.BitmapFactory
import android.graphics.Color
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.manga.render.erase.*
import com.moe.starflow.mangaimport.translate.PageTranslationCodec
import com.moe.starflow.mangaimport.translate.ReaderEraseGeometryStore
import com.moe.starflow.mangaimport.translate.ReaderEraseSession
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Exact saved page payload/geometry replay. Private book assets are optional, never committed. */
@RunWith(RobolectricTestRunner::class)
@Config(shadows=[RecordingCanvasFixture::class])
class ReaderMappingWholePageTest {
    @get:Rule val temporary=TemporaryFolder()
    @Test fun savedReaderPagesUseFreshSourceAndKeepTranslationsAtTheirOriginalLocation() {
        val path=System.getenv("MANGA_MAPPING_CORPUS")
        assumeTrue(!path.isNullOrBlank())
        val root=File(path!!);val report=JSONArray()
        for(page in listOf(7,18)) {
            val row=JSONObject(File(root,"phone-page-$page.json").readText())
            val payload=row.getString("bubbleRects")
            val recordDirectory=temporary.newFolder("page-$page")
            File(root,"geometry-$page.bin").copyTo(File(recordDirectory,"${page-1}.bin"))
            val record=ReaderEraseGeometryStore(recordDirectory).read(page-1,{})!!
            assertEquals(ReaderEraseGeometryStore.hash(payload),record.payloadHash)
            val base=PageTranslationCodec.fromRow(ImportedPageTranslation(1,page-1,2,
                row.getString("sourceText"),row.getString("translatedText"),payload),48f,Color.WHITE)!!
            val bubbles=base.mapIndexed { i,b -> b.copy(originalGeometry=record.geometry[i]) }
            val source=BitmapFactory.decodeFile(File(root,"91559-p${page.toString().padStart(3,'0')}.png").path)!!
            assertEquals(source.width,record.geometry.first()!!.source.width)
            assertTrue("Exact payload and decoded source must restore the same frame's evidence",
                ReaderEraseSession(recordDirectory).restore(page-1,payload,base,source).all { it.originalGeometry!=null })
            val plan=ErasePagePlanner.plan(source.width,source.height,bubbles,{ roi -> IntArray(roi.area).also {
                source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height)
            } })
            val details=JSONArray(plan.entries.mapIndexed { i,e -> JSONObject().put("id",i).put("rect",base[i].rect)
                .put("reason",e.reason).put("boundary",e.boundaryReason).put("metrics",e.metrics).put("detail",e.detail) })
            for((mode,eraser) in listOf("quick" to SolidFillEraser(),"fine" to OtsuMaskEraser())) {
                RecordingCanvasFixture.texts.clear();RecordingCanvasFixture.translations.clear()
                val before=IntArray(source.width*source.height).also { source.getPixels(it,0,source.width,0,0,source.width,source.height) }
                val result=OverlayRenderer.renderOverlay(source,bubbles,mergeOverlap=false,bgColor=-805306369,autoFit=true,
                    eraser=eraser,eraseContext=EraseRenderContext(source),density=3.25f)
                val shifts=RecordingCanvasFixture.translations.filter { it.first!=0f || it.second!=0f }
                val drawn=RecordingCanvasFixture.texts.joinToString("").count { it in '\u4e00'..'\u9fff' }
                assertEquals("Every translated CJK glyph must reach Canvas",bubbles.sumOf { b -> b.translatedText.count { it in '\u4e00'..'\u9fff' } },drawn)
                assertArrayEquals(before,IntArray(before.size).also { source.getPixels(it,0,source.width,0,0,source.width,source.height) })
                report.put(JSONObject().put("page",page).put("mode",mode).put("shifts",JSONArray(shifts.map { listOf(it.first,it.second) }))
                    .put("plan",details).put("render",org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg))
                File(root,"replay-results.json").writeText(report.toString(2))
                result.recycle()
                assertTrue("Page $page $mode translations must not jump elsewhere: $shifts",shifts.isEmpty())
            }
            source.recycle()
        }
    }
}
