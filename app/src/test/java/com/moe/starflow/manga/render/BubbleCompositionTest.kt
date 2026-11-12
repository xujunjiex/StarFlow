package com.moe.starflow.manga.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import com.moe.starflow.manga.merge.TextRegionMerger
import com.moe.starflow.manga.types.QuadBox
import com.moe.starflow.manga.types.TextRegion
import com.moe.starflow.manga.types.originalGeometryFrom
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(shadows=[RecordingCanvasFixture::class])
class BubbleCompositionTest {
    @Test fun refusedOutsideTranslationMovesAfterCertifiedParagraphAllocation() {
        val anchors=listOf(Rect(789,66,837,223),Rect(770,40,1120,240))
        val reservations=listOf(Rect(789,66,837,223),Rect(833,54,1119,213))
        val candidates=BubbleLayoutAllocation.localCandidates(listOf(Rect(780,77,862,213)),
            BubbleLayoutAllocation.obstaclesFor(0,anchors,reservations,emptyList(),setOf(1)),listOf(PointF(813f,144f)))
        assertTrue("Deferred oversized layout must not delete the safe paragraph's candidates",candidates.isNotEmpty())
        assertTrue("An active translation must still reserve its measured layout",BubbleLayoutAllocation.localCandidates(
            listOf(Rect(780,77,862,213)),BubbleLayoutAllocation.obstaclesFor(0,anchors,reservations,emptyList(),emptySet()),
            listOf(PointF(813f,144f))).isEmpty())
        val selected=BubbleLayoutAllocation.choose(anchors,
            listOf(candidates,emptyList()),reservations,
            deferred=setOf(1))
        assertEquals(Rect(780,77,833,213),selected[0])
        assertNull("Rejected translation is placed by the visible-cover pass",selected[1])
    }
    @Test fun candidateObstacleClippingHappensBeforeFontMeasurementAndStaysWithItsOwner() {
        val candidates=BubbleLayoutAllocation.localCandidates(listOf(Rect(760,45,862,240)),
            listOf(Rect(833,54,1119,213)),listOf(android.graphics.PointF(813f,144f)))
        assertTrue(candidates.isNotEmpty())
        assertTrue(candidates.all { it.contains(813,144) && !Rect.intersects(it,Rect(833,54,1119,213)) })
        assertTrue(candidates.all { Rect(760,45,862,240).contains(it) })
    }
    private fun line(top:Int)=TextRegion(QuadBox(arrayOf(PointF(50f,top.toFloat()),
        PointF(150f,top.toFloat()),PointF(150f,top+20f),PointF(50f,top+20f))),text="sample")

    @Test fun originalSeparatorPreventsOcrMergeEvenWhenTextGeometryIsClose() {
        val source=Bitmap.createBitmap(220,220,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val lines=listOf(line(60),line(95),line(130))
        assertEquals(1,TextRegionMerger.merge(lines,source=source).size)
        for(y in 86..88) for(x in 30..175) source.setPixel(x,y,Color.BLACK)
        val groups=TextRegionMerger.merge(lines,source=source)
        assertEquals("A physical separator must survive the transitive grouping pass",2,groups.size)
        assertEquals(listOf(1,2),groups.map { it.members.size }.sorted())
        assertEquals(3,groups.sumOf { it.members.size })
        source.recycle()
    }

    @Test fun inkInsideOriginalTextGeometryDoesNotActAsBubbleSeparator() {
        val source=Bitmap.createBitmap(220,220,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        for(top in listOf(60,95)) for(y in top+2..top+17) for(x in 55..140) source.setPixel(x,y,Color.BLACK)
        assertEquals(1,TextRegionMerger.merge(listOf(line(60),line(95)),source=source).size)
        source.recycle()
    }

    @Test fun sideBySideAndReverseInkSeparatorsAlsoVetoMerging() {
        for(reverse in listOf(false,true)) {
            val background=if(reverse)Color.BLACK else Color.WHITE
            val ink=if(reverse)Color.WHITE else Color.BLACK
            val source=Bitmap.createBitmap(160,180,Bitmap.Config.ARGB_8888).apply { eraseColor(background) }
            fun column(x:Float)=TextRegion(QuadBox(arrayOf(PointF(x,40f),PointF(x+20,40f),PointF(x+20,140f),PointF(x,140f))),text="sample")
            val lines=listOf(column(40f),column(75f))
            assertEquals(1,TextRegionMerger.merge(lines,source=source).size)
            for(y in 25..150)for(x in 66..68)source.setPixel(x,y,ink)
            assertEquals(2,TextRegionMerger.merge(lines,source=source).size)
            source.recycle()
        }
    }

    @Test fun diagonalDividerCannotBeBypassedByTwoDimensionalCenterAlignment() {
        val source=Bitmap.createBitmap(140,140,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        fun square(x:Float)=TextRegion(QuadBox(arrayOf(PointF(x,x),PointF(x+20,x),PointF(x+20,x+20),PointF(x,x+20))),text="sample")
        val lines=listOf(square(40f),square(65f))
        assertEquals("Diagonal proximity is insufficient even on a blank background",2,TextRegionMerger.merge(lines,source=source).size)
        for(x in 0..125)source.setPixel(x,125-x,Color.BLACK)
        assertEquals("A diagonal outline is still a physical divider",2,TextRegionMerger.merge(lines,source=source).size)
        source.recycle()
    }

    @Test fun realWholePagesKeepEveryOcrMemberAcrossSeparatorGrouping() {
        val directory=System.getenv("ERASE_WHOLE_PAGE_CORPUS")
        org.junit.Assume.assumeTrue(!directory.isNullOrBlank())
        val root=java.io.File(directory!!)
        val reports=org.json.JSONArray()
        root.listFiles { f -> f.name.endsWith("-boxes.json") }!!.sorted().forEach { file ->
            val row=org.json.JSONObject(file.readText())
            assertEquals(1,row.getInt("detCalls"))
            val original=java.io.File(row.getString("source"))
            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(original.readBytes()).joinToString("") { "%02x".format(it) }
            assertEquals(row.getString("sha256"),digest)
            val source=android.graphics.BitmapFactory.decodeFile(original.path)!!
            val boxes=row.getJSONArray("boxes")
            val roster=row.getJSONArray("detRoster")
            val geometry=com.moe.starflow.manga.types.OcrSourceGeometry.fromBoxes(source.width,source.height,
                (0 until roster.length()).map { i -> FloatArray(8) { j -> roster.getJSONArray(i).getDouble(j).toFloat() } })
            val ocr=com.moe.starflow.manga.types.OcrResult(
                (0 until boxes.length()).map { i -> boxes.getJSONObject(i).getJSONArray("quad").let { p -> FloatArray(8) { p.getDouble(it).toFloat() } } },
                (0 until boxes.length()).map { boxes.getJSONObject(it).getString("text") },
                (0 until boxes.length()).map { boxes.getJSONObject(it).getDouble("score").toFloat() },emptyList(),
                originalGeometries=(0 until boxes.length()).map { i -> boxes.getJSONObject(i).getInt("sourceId").takeIf { it>=0 }?.let { geometry.group(it,listOf(it)) } })
            val regions=com.moe.starflow.manga.engine.PPOcrV6Engine.ocrResultToTextLines(ocr,source.width,source.height).map { line ->
                TextRegion(QuadBox(line.quadPoints),line.text,line.score,sourceMemberId=line.originalGeometry?.memberIds?.singleOrNull())
            }
            val baseline=TextRegionMerger.merge(regions)
            val start=System.nanoTime()
            val groups=TextRegionMerger.merge(regions,source=source)
            val groupMs=(System.nanoTime()-start)/1e6
            assertEquals(regions.indices.toSet(),groups.flatMap { it.memberIndices }.toSet())
            assertEquals(regions.size,groups.sumOf { it.members.size })
            for(group in groups)assertTrue("Separators may split, never join across old groups",
                baseline.any { old -> old.memberIndices.containsAll(group.memberIndices) })
            val kept=com.moe.starflow.manga.merge.PPOcrPostProcessing.filterMergedRegions(groups).first
            val bubbles=kept.map { group -> com.moe.starflow.manga.types.TranslatedBubble(group.rect,
                group.texts.joinToString(""),"这里是完整的测试译文。",Color.WHITE,group.fontSize,group.direction,
                originalGeometry=group.originalGeometryFrom(geometry)) }
            val renderCounts=org.json.JSONObject()
            val sourceBefore=IntArray(source.width*source.height).also { source.getPixels(it,0,source.width,0,0,source.width,source.height) }
            for(merge in listOf(false,true)) {
                var quickCommitted:Int?=null
                for((mode,eraser) in listOf("quick" to com.moe.starflow.manga.render.erase.SolidFillEraser(),
                    "fine" to com.moe.starflow.manga.render.erase.OtsuMaskEraser())) {
                    RecordingCanvasFixture.texts.clear()
                    val result=OverlayRenderer.renderOverlay(source,bubbles,autoFit=true,bgColor=Color.TRANSPARENT,
                        mergeOverlap=merge,eraser=eraser,eraseContext=com.moe.starflow.manga.render.erase.EraseRenderContext(source))
                    val log=org.robolectric.shadows.ShadowLog.getLogsForTag("MangaErase").last().msg
                    val committed=Regex("committed=(\\d+)").find(log)!!.groupValues[1].toInt()
                    if(quickCommitted==null)quickCommitted=committed else assertEquals("Fill mode must not change allocation",quickCommitted,committed)
                    assertEquals("Every translation must reach Canvas, including rejected erasure groups",bubbles.size,
                        RecordingCanvasFixture.texts.sumOf { text -> text.count { it=='译' } })
                    renderCounts.put("$mode-merge=$merge",committed)
                    renderCounts.put("$mode-merge=$merge-covered",Regex("covered=(\\d+)").find(log)!!.groupValues[1].toInt())
                    renderCounts.put("$mode-merge=$merge-collisions",Regex("coverCollisions=(\\d+)").find(log)!!.groupValues[1].toInt())
                    assertEquals(source.width,result.width);assertEquals(source.height,result.height)
                    result.recycle()
                }
            }
            assertArrayEquals(sourceBefore,IntArray(source.width*source.height).also { source.getPixels(it,0,source.width,0,0,source.width,source.height) })
            source.recycle()
            reports.put(org.json.JSONObject().put("file",file.name).put("sha256",digest).put("tier",row.getString("tier"))
                .put("members",regions.size).put("oldGroups",baseline.size).put("sourceGroups",groups.size).put("groupMs",groupMs)
                .put("committed",renderCounts))
        }
        assertTrue(reports.length()>0)
        java.io.File(root,"merge-composition-results.json").writeText(org.json.JSONObject().put("pages",reports).toString(2))
    }

    @Test fun twoGroupsCannotBothClaimTheLargestBubbleRectangle() {
        val anchors=listOf(Rect(30,40,80,100),Rect(100,40,150,100))
        val shared=Rect(25,25,155,150)
        val result=BubbleLayoutAllocation.choose(anchors,listOf(listOf(shared),listOf(shared)))
        assertNotNull(result[0]); assertNotNull(result[1])
        assertFalse("Independent translations must have distinct non-overlapping placements",Rect.intersects(result[0]!!,result[1]!!))
        assertTrue(shared.contains(result[0]!!));assertTrue(shared.contains(result[1]!!))
        assertEquals(shared,BubbleLayoutAllocation.choose(listOf(anchors[0]),listOf(listOf(shared))).single())
    }

    @Test fun incompatibleManualPlacementsAreRefusedTogether() {
        val result=BubbleLayoutAllocation.choose(listOf(Rect(20,20,100,100),Rect(70,20,150,100)),listOf(emptyList(),emptyList()))
        assertTrue("Do not shrink the user's font or stack translations",result.all { it==null })
    }

    @Test fun blockedCandidateFallsBackToTheMeasuredAnchorWithoutIntersectingIt() {
        val anchors=listOf(Rect(30,40,80,100),Rect(100,40,150,100))
        val result=BubbleLayoutAllocation.choose(anchors,listOf(listOf(Rect(70,10,155,130)),emptyList()))
        assertEquals("A rejected candidate must not squeeze the original 50px frame into a 10px strip",anchors[0],result[0])
        assertEquals(anchors[1],result[1])
    }

    @Test fun refusedOverlappingLayoutsKeepEveryTranslationInSeparateVisibleCovers() {
        val desired=listOf(Rect(20,20,100,100),Rect(70,20,150,100),Rect(180,20,230,90))
        val placed=TranslationCover.place(desired,listOf(true,true,false),desired,300,260)
        assertEquals(3,placed.size)
        assertEquals(desired[2],placed[2])
        placed.forEachIndexed { i,r ->
            assertEquals("Moving fallback must preserve manual font capacity",desired[i].width(),r.width())
            assertEquals(desired[i].height(),r.height())
            assertTrue(Rect(0,0,300,260).contains(r))
            placed.indices.filter { it!=i }.forEach { j -> assertFalse("Fallback text must not collide",Rect.intersects(r,placed[j])) }
        }
    }

    @Test fun twoMovableCoversCanReleaseEachOthersOldPositions() {
        val desired=listOf(Rect(25,10,65,90),Rect(35,10,75,90))
        val placed=TranslationCover.place(desired,listOf(true,true),listOf(Rect(42,48,48,52),Rect(52,48,58,52)),100,100)
        assertFalse("A feasible packing must not get stuck reserving unplaced translations",Rect.intersects(placed[0],placed[1]))
        placed.forEach { assertEquals(40,it.width());assertEquals(80,it.height());assertTrue(Rect(0,0,100,100).contains(it)) }
    }

    @Test fun rotatedPlacementsCannotOverlapAfterAllocation() {
        val anchors=listOf(Rect(40,20,60,100),Rect(75,20,95,100))
        val result=BubbleLayoutAllocation.choose(anchors,listOf(emptyList(),emptyList())) { i,r ->
            BubbleLayoutAllocation.rotatedBounds(r,45f,anchors[i].exactCenterX(),anchors[i].exactCenterY())
        }
        assertTrue("Rotation must be part of the occupancy check",result.all { it==null })
    }

    @Test fun shrunkenTranslationCannotReleaseOriginalInkForAnotherGroupToCover() {
        val result=BubbleLayoutAllocation.choose(
            listOf(Rect(55,85,65,95),Rect(35,30,155,55)),listOf(emptyList(),emptyList()),
            reservations=listOf(Rect(20,40,100,140),Rect(150,30,170,50)))
        assertNull("Expanded text must not cover another group's retained original",result[1])
        assertNotNull(result[0])
    }

    @Test fun expandedLayoutOverlapCannotAuthorizeAnotherMerge() {
        assertFalse(BubbleLayoutAllocation.mergeAllowed(Rect(20,20,70,80),Rect(80,20,130,80),
            Rect(10,10,90,100),Rect(60,10,150,100)))
        assertTrue(BubbleLayoutAllocation.mergeAllowed(Rect(20,20,90,80),Rect(80,20,130,80),
            Rect(10,10,100,100),Rect(60,10,150,100)))
    }
}
