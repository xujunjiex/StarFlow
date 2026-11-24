package com.moe.starflow.mangaimport.translate

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.manga.render.OverlayRenderer
import com.moe.starflow.manga.render.erase.EraseRenderContext
import com.moe.starflow.manga.render.erase.EraserFactory
import com.moe.starflow.manga.types.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReaderEraseSessionTest {
    @get:Rule val temporary=TemporaryFolder()
    private fun source() = Bitmap.createBitmap(20,20,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
    private fun bubble() = TranslatedBubble(Rect(3,3,12,15),"原文","译文",Color.WHITE,
        originalGeometry=OcrSourceGeometry.fromBoxes(20,20,listOf(floatArrayOf(3f,3f,12f,3f,12f,15f,3f,15f))).group(0,listOf(0)))
    private fun framedBubbleSource() = Bitmap.createBitmap(180,180,Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.GRAY)
        for(y in 20..159) for(x in 20..159) setPixel(x,y,if(x<23||x>156||y<23||y>156) Color.BLACK else Color.WHITE)
        for(y in 70..105) for(x in 75..83) setPixel(x,y,Color.BLACK)
    }
    private fun framedBubble() = TranslatedBubble(Rect(67,63,110,115),"原文","译文",Color.WHITE,20f,
        originalGeometry=OcrSourceGeometry.fromBoxes(180,180,listOf(floatArrayOf(67f,63f,110f,63f,110f,115f,67f,115f))).group(0,listOf(0)))

    @Test fun exactPayloadAndPixelsReattachButColdSessionDoesNot() {
        val store=ReaderEraseSession();val image=source();val bubbles=listOf(bubble())
        store.commit(1,"payload-a",bubbles,image)
        assertSame(bubbles[0].originalGeometry,store.restore(1,"payload-a",listOf(bubbles[0].copy(originalGeometry=null)),image)[0].originalGeometry)
        assertNull(ReaderEraseSession().restore(1,"payload-a",bubbles,image)[0].originalGeometry)
        assertNull(store.restore(1,"payload-b",bubbles,image)[0].originalGeometry)
        image.setPixel(0,0,Color.BLACK)
        assertNull(store.restore(1,"payload-a",bubbles,image)[0].originalGeometry)
    }

    @Test fun newOcrAndCancellationNeverReattachOldPayload() {
        val store=ReaderEraseSession();val image=source();val bubbles=listOf(bubble())
        store.commit(1,"old",bubbles,image)
        store.invalidate(1)
        assertNull(store.restore(1,"old",bubbles,image)[0].originalGeometry)
        store.commit(1,"new",listOf(bubble()),image)
        assertNull(store.restore(1,"old",bubbles,image)[0].originalGeometry)
        store.clear()
        assertNull(store.restore(1,"new",bubbles,image)[0].originalGeometry)
    }

    @Test fun lateCommitCannotReviveAnInvalidatedOcrGeneration() {
        val store=ReaderEraseSession();val image=source();val old=store.begin(1)
        store.invalidate(1)
        assertFalse(store.commit(1,"late",listOf(bubble()),image,old))
        assertNull(store.restore(1,"late",listOf(bubble()),image)[0].originalGeometry)
        val next=store.begin(1)
        assertTrue(store.commit(1,"new",listOf(bubble()),image,next))
        store.invalidate(1)
        store.clear()
        assertFalse(store.commit(1,"late",listOf(bubble()),image,next))
    }

    @Test fun reopeningAReaderRestoresExactOriginalGeometryWithoutOcr() {
        val directory=temporary.newFolder()
        val source=source();val b=bubble();val payload=PageTranslationCodec.bubbleRects(listOf(b))
        val first=ReaderEraseSession(directory)
        assertTrue(first.commit(1,payload,listOf(b),source))
        first.clear()
        val cold=ReaderEraseSession(directory)
        assertTrue("Webtoon must be able to discover persisted geometry before loading the source",cold.hasGeometry(1))
        val restored=cold.restore(1,payload,listOf(b.copy(originalGeometry=null)),source).single().originalGeometry
        assertNotNull("Closing the reader or restarting the process must not discard successful erasure evidence",restored)
        val original=b.originalGeometry!!
        assertEquals(original.source.frameId,restored!!.source.frameId)
        assertEquals(original.memberIds,restored.memberIds)
        assertEquals(original.members.single().points,restored.members.single().points)
        assertEquals(original.source.members.size,restored.source.members.size)
        source.recycle()
    }

    @Test fun persistedGeometryRequiresExactPayloadPixelsPageAndBook() {
        val directory=temporary.newFolder();val image=source();val b=bubble()
        ReaderEraseSession(directory).commit(1,"saved",listOf(b),image)
        val cold=ReaderEraseSession(directory)
        assertNull(cold.restore(1,"different",listOf(b),image).single().originalGeometry)
        assertNull(cold.restore(2,"saved",listOf(b),image).single().originalGeometry)
        assertNull(ReaderEraseSession(temporary.newFolder()).restore(1,"saved",listOf(b),image).single().originalGeometry)
        image.setPixel(0,0,Color.BLACK)
        assertNull(cold.restore(1,"saved",listOf(b),image).single().originalGeometry)
        image.setPixel(0,0,Color.WHITE)
        assertNotNull(cold.restore(1,"saved",listOf(b),image).single().originalGeometry)
        image.recycle()
    }

    @Test fun persistentRoundTripKeepsUntranslatedMembersAndSharedOcrGeneration() {
        val directory=temporary.newFolder();val image=source()
        val geometry=OcrSourceGeometry.fromBoxes(20,20,listOf(
            floatArrayOf(3f,3f,7f,3f,7f,15f,3f,15f),
            floatArrayOf(9f,3f,13f,3f,13f,15f,9f,15f),
            floatArrayOf(14f,3f,18f,3f,18f,15f,14f,15f)))
        val bubbles=listOf(bubble().copy(originalGeometry=geometry.group(7,listOf(0))),
            bubble().copy(originalGeometry=geometry.group(8,listOf(1))))
        assertTrue(ReaderEraseSession(directory).commit(1,"saved",bubbles,image))
        val restored=ReaderEraseSession(directory).restore(1,"saved",bubbles.map { it.copy(originalGeometry=null) },image)
        val a=restored[0].originalGeometry!!;val b=restored[1].originalGeometry!!
        assertSame(a.source,b.source)
        assertEquals(geometry.frameId,a.source.frameId)
        assertEquals(listOf(0,1,2),a.source.members.map { it.id })
        assertEquals(7,a.groupId);assertEquals(listOf(0),a.memberIds)
        assertEquals(8,b.groupId);assertEquals(listOf(1),b.memberIds)
        image.recycle()
    }

    @Test fun cancellationAndNewOcrCannotRevivePersistedOldEvidence() {
        val directory=temporary.newFolder();val image=source();val b=bubble()
        val session=ReaderEraseSession(directory)
        session.commit(1,"old",listOf(b),image)
        val epoch=session.begin(1)
        assertFalse(ReaderEraseSession(directory).hasGeometry(1))
        var checks=0
        try {
            session.commit(1,"cancelled",listOf(b),image,epoch) {
                if(++checks==24)throw java.util.concurrent.CancellationException()
            }
            fail("The write must observe cancellation")
        } catch(_:java.util.concurrent.CancellationException) { }
        assertNull(ReaderEraseSession(directory).restore(1,"cancelled",listOf(b),image).single().originalGeometry)
        session.invalidate(1)
        assertFalse(session.commit(1,"late",listOf(b),image,epoch))
        assertFalse(ReaderEraseSession(directory).hasGeometry(1))
        assertTrue(session.commit(1,"new",listOf(b),image))
        session.clear()
        assertNotNull(ReaderEraseSession(directory).restore(1,"new",listOf(b),image).single().originalGeometry)
        image.recycle()
    }

    @Test fun corruptPrivateEvidenceFallsBackWithoutLosingTranslation() {
        val directory=temporary.newFolder();val image=source();val b=bubble()
        ReaderEraseSession(directory).commit(1,"saved",listOf(b),image)
        directory.resolve("1.bin").writeBytes(byteArrayOf(1,2,3))
        val cold=ReaderEraseSession(directory)
        val restored=cold.restore(1,"saved",listOf(b),image).single()
        assertNull(restored.originalGeometry)
        assertEquals("译文",restored.translatedText)
        assertFalse(cold.hasGeometry(1))
        image.recycle()
    }

    @Test fun closingReaderReleasesMemoryButAllowsAuthorizedChapterToFinish() {
        val directory=temporary.newFolder();val image=source();val b=bubble()
        val session=ReaderEraseSession(directory)
        val epoch=session.begin(1)
        assertTrue(session.commit(1,"ocr-only",listOf(b.copy(translatedText="")),image,epoch))
        session.clear() // Reader closes; chapter translation still owns this epoch.
        assertTrue("Reader close must not revoke ongoing background chapter work",
            session.commit(1,"final-translation",listOf(b),image,epoch))
        val cold=ReaderEraseSession(directory)
        assertNotNull(cold.restore(1,"final-translation",listOf(b),image).single().originalGeometry)
        assertNull(cold.restore(1,"ocr-only",listOf(b),image).single().originalGeometry)
        image.recycle()
    }

    @Test fun validFormatCoordinateCorruptionCannotAuthorizeErasure() {
        val directory=temporary.newFolder();val image=source();val b=bubble()
        ReaderEraseSession(directory).commit(1,"saved",listOf(b),image)
        val file=directory.resolve("1.bin");val bytes=file.readBytes()
        // Change a finite coordinate from 3f to 3.25f, keeping format, hashes and geometry valid.
        val coordinate=java.nio.ByteBuffer.allocate(4).putFloat(3f).array()
        val offset=(0..bytes.size-4).first { i -> coordinate.indices.all { bytes[i+it]==coordinate[it] } }
        bytes[offset+1]=0x50.toByte()
        file.writeBytes(bytes)
        val restored=ReaderEraseSession(directory).restore(1,"saved",listOf(b),image).single()
        assertNull("Even valid-format evidence must be covered by an integrity digest",restored.originalGeometry)
        assertEquals("译文",restored.translatedText)
        image.recycle()
    }

    @Test fun unavailableEvidenceDirectoryDoesNotDiscardSuccessfulTranslation() {
        val directory=temporary.newFile();val image=source();val b=bubble()
        val session=ReaderEraseSession(directory)
        assertTrue(session.commit(1,"saved",listOf(b),image))
        assertNotNull(session.restore(1,"saved",listOf(b),image).single().originalGeometry)
        assertNull(ReaderEraseSession(directory).restore(1,"saved",listOf(b),image).single().originalGeometry)
        assertEquals("译文",b.translatedText)
        image.recycle()
    }

    @Test fun controllerShutdownRejectsLateChapterCommitWithoutDeletingSavedPage() {
        val directory=temporary.newFolder();val image=source();val b=bubble()
        val session=ReaderEraseSession(directory);val epoch=session.begin(1)
        assertTrue(session.commit(1,"saved",listOf(b),image,epoch))
        session.revokeAll()
        assertFalse(session.commit(1,"late",listOf(b),image,epoch))
        assertNotNull(ReaderEraseSession(directory).restore(1,"saved",listOf(b),image).single().originalGeometry)
        image.recycle()
    }

    @Test fun commitTranslationPersistsPrecomputedMaskAndFillAndRendersFromColdDiskSnapshot() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val directory = temporary.newFolder()
        val source = framedBubbleSource()
        val b = framedBubble()
        val payload = PageTranslationCodec.bubbleRects(listOf(b))

        for (mode in listOf(EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK)) {
            val writer = ReaderEraseSession(directory)
            val epoch = writer.begin(1)
            val committed = writer.commitTranslation(
                context = ctx,
                page = 1,
                payload = payload,
                bubbles = listOf(b),
                source = source,
                eraseMode = mode,
                bubbleModel = false,
                epoch = epoch
            )
            assertNotNull(committed)
            assertTrue(directory.resolve("1.erase").isFile)
            writer.clear()

            val cold = ReaderEraseSession(directory)
            assertTrue(cold.hasSnapshot(1))
            val restoredBubbles = cold.restore(1, payload, listOf(b.copy(originalGeometry = null)), source)
            val snapshot = cold.restoreSnapshot(1, payload, restoredBubbles.size, source)
            assertNotNull("Cold session must restore precomputed erase snapshot from disk", snapshot)
            assertEquals(mode, snapshot!!.eraseMode)
            assertFalse(snapshot.bubbleModel)
            assertEquals(1, snapshot.entries.size)
            val entry = snapshot.entries.single()
            assertTrue(entry.accepted)
            val roi = entry.roi!!
            val bgSampleIdx = (40 - roi.top) * roi.width + (40 - roi.left)
            if (mode == EraserFactory.MODE_MASK) {
                assertNotNull(entry.filledTextColors)
                assertTrue(entry.filledTextColors!!.isNotEmpty())
                assertEquals(0, entry.textMask!![bgSampleIdx].toInt())
            } else {
                assertNull(entry.filledTextColors)
                assertEquals(1, entry.textMask!![bgSampleIdx].toInt())
            }

            // 使用持久化快照渲染（不重新运行边界分析或 BFS 填充，且擦除成功时强制透明不叠半透明背景）
            val out = OverlayRenderer.renderOverlay(
                original = source,
                regions = restoredBubbles,
                textColor = Color.WHITE,
                bgColor = Color.argb(200, 255, 0, 0),
                fontSize = 8f,
                autoFit = false,
                eraser = EraserFactory.fromMode(snapshot.eraseMode),
                eraseContext = EraseRenderContext(source, precomputedPlan = snapshot.toErasePagePlan())
            )
            assertEquals("Original ink must be erased directly from persisted snapshot fill", Color.WHITE, out.getPixel(77, 75))
            assertEquals("Erased bubble must stay transparent without bgColor overlay", Color.WHITE, out.getPixel(80, 89))
            out.recycle()
        }
        source.recycle()
    }

    @Test fun persistedSnapshotLocksInTranslationTimeSettingsUntilRetranslated() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val directory = temporary.newFolder()
        val source = framedBubbleSource()
        val b = framedBubble()
        val payload = PageTranslationCodec.bubbleRects(listOf(b))

        // 1. 首次翻译时原文擦除关闭（MODE_OFF）：持久化 MODE_OFF 快照
        val session = ReaderEraseSession(directory)
        val epoch1 = session.begin(1)
        assertNotNull(
            session.commitTranslation(
                context = ctx,
                page = 1,
                payload = payload,
                bubbles = listOf(b),
                source = source,
                eraseMode = EraserFactory.MODE_OFF,
                bubbleModel = false,
                epoch = epoch1
            )
        )
        val offSnapshot = ReaderEraseSession(directory).restoreSnapshot(1, payload, 1, source)
        assertNotNull(offSnapshot)
        assertEquals(EraserFactory.MODE_OFF, offSnapshot!!.eraseMode)
        assertNull(EraserFactory.fromMode(offSnapshot.eraseMode))
        assertTrue(offSnapshot.entries.isEmpty())

        // 2. 点击重新翻译并启用精细擦除（MODE_MASK）：覆盖持久化快照为 MODE_MASK
        val epoch2 = session.begin(1)
        assertNotNull(
            session.commitTranslation(
                context = ctx,
                page = 1,
                payload = payload,
                bubbles = listOf(b),
                source = source,
                eraseMode = EraserFactory.MODE_MASK,
                bubbleModel = false,
                epoch = epoch2
            )
        )
        val maskSnapshot = ReaderEraseSession(directory).restoreSnapshot(1, payload, 1, source)
        assertNotNull(maskSnapshot)
        assertEquals(EraserFactory.MODE_MASK, maskSnapshot!!.eraseMode)
        assertNotNull(EraserFactory.fromMode(maskSnapshot.eraseMode))
        assertEquals(1, maskSnapshot.entries.size)
        source.recycle()
    }

    @Test fun restoreForRenderReattachesGeometryAndSnapshotAndRejectsSinglePixelEdit() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val directory = temporary.newFolder()
        val source = framedBubbleSource()
        val b = framedBubble()
        val payload = PageTranslationCodec.bubbleRects(listOf(b))

        val writer = ReaderEraseSession(directory)
        val epoch = writer.begin(1)
        assertNotNull(
            writer.commitTranslation(
                context = ctx,
                page = 1,
                payload = payload,
                bubbles = listOf(b),
                source = source,
                eraseMode = EraserFactory.MODE_MASK,
                bubbleModel = false,
                epoch = epoch
            )
        )
        writer.clear()

        val cold = ReaderEraseSession(directory)
        val (restoredBubbles, restoredSnap) = cold.restoreForRender(1, payload, listOf(b.copy(originalGeometry = null)), source)
        assertNotNull(restoredBubbles.single().originalGeometry)
        assertNotNull(restoredSnap)

        val originalCorner = source.getPixel(0, 0)
        source.setPixel(0, 0, Color.RED)
        val (tamperedBubbles, tamperedSnap) = cold.restoreForRender(1, payload, listOf(b.copy(originalGeometry = null)), source)
        assertNull("Striped digest must still detect a 1-pixel change", tamperedBubbles.single().originalGeometry)
        assertNull(tamperedSnap)

        source.setPixel(0, 0, originalCorner)
        val (recoveredBubbles, recoveredSnap) = cold.restoreForRender(1, payload, listOf(b.copy(originalGeometry = null)), source)
        assertNotNull(recoveredBubbles.single().originalGeometry)
        assertNotNull(recoveredSnap)
        source.recycle()
    }

    @Test fun snapshotCacheEvictsOldPagesAboveByteBudgetAndRecoversFromDisk() {
        val directory = temporary.newFolder()
        val source = source() // 20x20
        val b = bubble()
        val payload = PageTranslationCodec.bubbleRects(listOf(b))
        val payloadHash = ReaderEraseGeometryStore.hash(payload)

        // 读取相同像素源 1 次算出准确 SHA-256
        val refWriter = ReaderEraseSession(directory)
        refWriter.commit(0, payload, listOf(b), source)
        val pixelHash = ReaderEraseGeometryStore(directory).read(0) {}.let { it!!.pixelHash }

        // 每页 8 MB (interior 4MB + textMask 4MB)，3 页 = 24 MB > MAX_SNAPSHOT_CACHE_BYTES (20 MB)
        val roi = com.moe.starflow.manga.render.erase.BoundaryRoi(0, 0, 2000, 2000)
        val interior = ByteArray(roi.area) { 1 }
        val textMask = ByteArray(roi.area) { 0 }
        val session = ReaderEraseSession(directory)
        for (page in 1..3) {
            val snap = com.moe.starflow.manga.render.erase.PersistedEraseSnapshot(
                payloadHash = payloadHash,
                pixelHash = pixelHash,
                sourceWidth = source.width,
                sourceHeight = source.height,
                eraseMode = EraserFactory.MODE_SOLID,
                bubbleModel = false,
                entries = listOf(
                    com.moe.starflow.manga.render.erase.PersistedEraseEntry(
                        regionIndex = 0,
                        reason = com.moe.starflow.manga.render.erase.EraseRefusal.ACCEPTED,
                        roi = roi,
                        backgroundColor = Color.WHITE,
                        interior = interior,
                        textMask = textMask
                    )
                )
            )
            com.moe.starflow.manga.render.erase.EraseSnapshotCodec.write(directory.resolve("$page.erase"), snap)
            assertNotNull(session.restoreSnapshot(page, payload, 1, source))
        }

        // 先验证超预算前淘汰的 page=1 在磁盘存在时仍可无缝重读
        assertNotNull(session.restoreSnapshot(1, payload, 1, source))

        // 重新读入 page=2 与 page=3 挤出 page=1，再删磁盘文件检验谁留在 LRU 中
        assertNotNull(session.restoreSnapshot(2, payload, 1, source))
        assertNotNull(session.restoreSnapshot(3, payload, 1, source))
        assertTrue(directory.resolve("1.erase").delete())
        assertTrue(directory.resolve("3.erase").delete())
        assertNull("Page 1 exceeds 20MB LRU budget and should be evicted from RAM",
            session.restoreSnapshot(1, payload, 1, source))
        assertNotNull("Most-recent page 3 should remain cached in RAM",
            session.restoreSnapshot(3, payload, 1, source))
        source.recycle()
    }
}
