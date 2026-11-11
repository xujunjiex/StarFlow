package com.moe.starflow.manga.engine

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PpMangaDetectionTest {
    private fun box(l: Float, t: Float, r: Float, b: Float) = floatArrayOf(l,t,r,t,r,b,l,b)

    @Test fun smallPagesAndNonMangaKeepSingleOriginalCall() {
        for ((width,height,manga) in listOf(Triple(764,1200,true),Triple(1600,3000,false))) {
            val source = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
            var calls=0
            PpMangaDetection.run(source,1200,manga) { pass ->
                calls++; assertSame(source,pass); PpMangaDetection.Pass(emptyList(),emptyList())
            }
            assertEquals(1,calls); assertFalse(source.isRecycled); source.recycle()
        }
    }

    @Test fun tilesCoverCompleteLongPageWithinBoundIncludingLastPixel() {
        for ((w,h) in listOf(1080 to 12000,4000 to 8000,100 to 100000)) {
            val tiles=PpMangaDetection.tiles(w,h,1200)
            assertTrue(tiles.size in 1..32)
            if(h==12000) assertTrue(tiles.all { it.bottom-it.top<=1200 && it.right-it.left<=1200 })
            assertTrue(tiles.all { it.left>=0 && it.top>=0 && it.right<=w && it.bottom<=h })
            for (y in 0 until h step 137) for (x in 0 until w step 113)
                assertTrue("Uncovered $x,$y",tiles.any { x>=it.left && x<it.right && y>=it.top && y<it.bottom })
            assertTrue(tiles.any { it.right==w && it.bottom==h })
        }
    }

    @Test fun overlapDeduplicatesMappedQuadsButKeepsAdjacentColumns() {
        val a=box(100f,100f,120f,250f);val b=box(102f,101f,122f,249f);val c=box(130f,100f,150f,250f)
        val result=PpMangaDetection.merge(listOf(PpMangaDetection.Pass(listOf(a,c),listOf(.8f,.8f)),PpMangaDetection.Pass(listOf(b),listOf(.9f))))
        assertEquals(2,result.boxes.size)
        assertTrue(result.boxes.any { it.contentEquals(c) })
        assertEquals(result.boxes.size,result.scores.size)
    }

    @Test fun broadOverviewCannotSuppressTwoSeparateNarrowTextColumns() {
        val broad=box(100f,100f,220f,500f)
        val a=box(110f,110f,140f,490f);val b=box(170f,110f,200f,490f)
        val result=PpMangaDetection.merge(listOf(PpMangaDetection.Pass(listOf(broad),listOf(.8f)),
            PpMangaDetection.Pass(listOf(a,b),listOf(.9f,.9f))))
        assertEquals(3,result.boxes.size)
    }

    @Test fun sameLineKeepsOverviewGeometryAndRecognitionCropStable() {
        val overview=box(100f,100f,120f,300f);val larger=box(98f,98f,123f,302f)
        val result=PpMangaDetection.merge(listOf(PpMangaDetection.Pass(listOf(overview),listOf(.8f)),
            PpMangaDetection.Pass(listOf(larger),listOf(.9f))))
        assertEquals(1,result.boxes.size);assertArrayEquals(overview,result.boxes.single(),0f)
    }

    @Test fun largeBoxRatioUsesWholePageDimensions() {
        val b=box(100f,100f,130f,900f)
        val input=PpMangaDetection.Pass(listOf(b),listOf(.9f))
        assertEquals(1,PpMangaDetection.filterLargeBoxes(input,1080,3000,true,.6f,3).boxes.size)
        assertEquals(0,PpMangaDetection.filterLargeBoxes(input,1080,1200,true,.6f,3).boxes.size)
    }

    @Test fun globallyRejectedOverviewDoesNotSuppressValidSupplement() {
        val source=Bitmap.createBitmap(1080,3000,Bitmap.Config.ARGB_8888)
        var calls=0
        val result=PpMangaDetection.run(source,1200,true,
            { PpMangaDetection.filterLargeBoxes(it,1080,3000,true,.6f,3) }) {
            calls++
            val b=if(calls==1) box(100f,100f,130f,2100f) else if(calls==2) box(100f,100f,130f,800f) else null
            PpMangaDetection.Pass(listOfNotNull(b),if(b==null) emptyList() else listOf(.9f))
        }
        val filtered=PpMangaDetection.filterLargeBoxes(result,1080,3000,true,.6f,3)
        assertEquals(1,filtered.boxes.size)
        source.recycle()
    }

    @Test fun cancellationRecyclesPrivateTileAndNeverRecyclesOriginal() {
        val source=Bitmap.createBitmap(1800,1500,Bitmap.Config.ARGB_8888)
        var tile: Bitmap?=null;var calls=0
        try {
            PpMangaDetection.run(source,1200,true) { input ->
                calls++
                if(input!==source) { tile=input; throw CancellationException("stop") }
                PpMangaDetection.Pass(emptyList(),emptyList())
            }
            fail("Expected cancellation")
        } catch(_: CancellationException) { }
        assertEquals(2,calls);assertTrue(tile!!.isRecycled);assertFalse(source.isRecycled);source.recycle()
    }

    @Test fun tileCoordinatesReturnToSourceAndCutFragmentsAreExcluded() {
        val source=Bitmap.createBitmap(1800,900,Bitmap.Config.ARGB_8888)
        var call=0
        val result=PpMangaDetection.run(source,1200,true) { input ->
            call++
            when(call) {
                1 -> PpMangaDetection.Pass(emptyList(),emptyList())
                2 -> PpMangaDetection.Pass(listOf(box(1100f,100f,1199f,200f)),listOf(.9f))
                else -> PpMangaDetection.Pass(listOf(box(500f,100f,599f,200f)),listOf(.9f))
            }
        }
        assertEquals(3,call);assertEquals(1,result.boxes.size)
        assertArrayEquals(box(1100f,100f,1199f,200f),result.boxes.single(),.01f)
        source.recycle()
    }

    @Test fun longColumnCrossingSeamIsReconstructedFromOverlappingDetections() {
        val source=Bitmap.createBitmap(1080,3000,Bitmap.Config.ARGB_8888)
        var call=0
        val result=PpMangaDetection.run(source,1200,true) {
            call++
            val boxes=when(call) {
                2 -> listOf(box(100f,900f,130f,1199f))
                3 -> listOf(box(100f,0f,130f,456f))
                else -> emptyList()
            }
            PpMangaDetection.Pass(boxes,List(boxes.size) { .9f })
        }
        assertEquals(4,call);assertEquals(1,result.boxes.size)
        assertArrayEquals(box(100f,900f,130f,1400f),result.boxes.single(),1f)
        source.recycle()
    }

    @Test fun threeTileColumnAndNeighborColumnRemainCompleteAndSeparate() {
        val source=Bitmap.createBitmap(1080,3000,Bitmap.Config.ARGB_8888)
        var call=0
        val result=PpMangaDetection.run(source,1200,true) {
            call++
            val range=when(call) { 2 -> 100f to 1199f;3 -> 0f to 1199f;4 -> 0f to 400f;else -> null }
            val boxes=range?.let { (t,b)->listOf(box(100f,t,130f,b),box(120f,t,150f,b)) } ?: emptyList()
            PpMangaDetection.Pass(boxes,List(boxes.size) { .9f })
        }
        assertEquals(2,result.boxes.size)
        assertTrue(result.boxes.any { kotlin.math.abs(it[1]-100f)<1 && kotlin.math.abs(it[5]-2200f)<1 })
        source.recycle()
    }

    /** Opt-in: desktop ONNX probabilities, actual application postprocessing and tile orchestration. */
    @Test fun realWholePageProbabilitiesUseProductionPostprocessing() {
        val directory=System.getenv("PP_DESKTOP_PROBES")
        org.junit.Assume.assumeTrue(!directory.isNullOrBlank())
        val root=java.io.File(directory!!)
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        PPOcrV6Engine.refreshParams(context)
        val normal=PPOcrV6Engine.javaClass.getDeclaredMethod("postprocessDet",FloatArray::class.java,
            Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Boolean::class.javaPrimitiveType).apply { isAccessible=true }
        val debug=PPOcrV6Engine.javaClass.getDeclaredMethod("postprocessDetDebug",FloatArray::class.java,
            Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Boolean::class.javaPrimitiveType).apply { isAccessible=true }
        root.listFiles { f -> f.name.matches(Regex("page-[0-9]+\\.json")) }!!.sorted().forEach { file ->
            val data=org.json.JSONObject(file.readText());val rows=data.getJSONArray("passes")
            val source=android.graphics.BitmapFactory.decodeFile(data.getString("source"))!!
            var index=0
            fun pass(input: Bitmap,debugging: Boolean): PpMangaDetection.Pass {
                val row=rows.getJSONObject(index++)
                assertEquals(row.getInt("width"),input.width);assertEquals(row.getInt("height"),input.height)
                val bytes=java.io.File(root,row.getString("file")).readBytes()
                val buffer=java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val p=FloatArray(buffer.remaining()).also { buffer.get(it) }
                if(debugging) {
                    val r=debug.invoke(PPOcrV6Engine,p,row.getInt("predH"),row.getInt("predW"),input.height,input.width,false) as PPOcrV6Engine.DebugDetResult
                    return PpMangaDetection.Pass(r.keptBoxes,r.keptScores,r.discardedBoxes,r.discardedScores,r.discardedReasons)
                }
                val r=normal.invoke(PPOcrV6Engine,p,row.getInt("predH"),row.getInt("predW"),input.height,input.width,false) as PPOcrDetGeometry.BoxScoreResult
                return PpMangaDetection.Pass(r.boxes,r.scores)
            }
            val before=pass(source,false)
            index=0
            val after=PpMangaDetection.run(source,1200,true) { pass(it,false) }
            assertEquals(rows.length(),index)
            index=0
            val debugAfter=PpMangaDetection.run(source,1200,true) { pass(it,true) }
            assertEquals(after.boxes.size,debugAfter.boxes.size)
            for(box in after.boxes) assertTrue(debugAfter.boxes.any { b -> box.indices.all { kotlin.math.abs(box[it]-b[it])<.01f } })
            fun json(result: PpMangaDetection.Pass)=org.json.JSONArray(result.boxes.mapIndexed { i,b ->
                org.json.JSONObject().put("quad",org.json.JSONArray(b.toList())).put("score",result.scores[i]) })
            java.io.File(root,file.nameWithoutExtension+"-result.json").writeText(org.json.JSONObject()
                .put("source",data.getString("source")).put("before",json(before)).put("after",json(after)).toString())
            println("REAL_PP ${file.name} before=${before.boxes.size} after=${after.boxes.size} passes=${rows.length()}")
            source.recycle()
        }
    }
}
