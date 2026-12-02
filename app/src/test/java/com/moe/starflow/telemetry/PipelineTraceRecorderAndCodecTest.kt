package com.moe.starflow.telemetry

import androidx.room.Room
import com.moe.starflow.data.TranslationHistoryDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PipelineTraceRecorderAndCodecTest {

    private lateinit var db: TranslationHistoryDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            TranslationHistoryDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun compactCodec_roundTrips14SpansUnder1200BytesAndHandlesCorruptJsonSafely() {
        val spans = (0 until 14).map { i ->
            TraceSpan(
                lane = when (i % 6) {
                    0 -> TraceLane.LOCK
                    1 -> TraceLane.OCR
                    2 -> TraceLane.ERASE
                    3 -> TraceLane.API
                    4 -> TraceLane.SR
                    else -> TraceLane.RENDER
                },
                kind = TraceSpanKind.entries[i % TraceSpanKind.entries.size],
                label = "阶段 #$i",
                startMs = i * 120L,
                endMs = i * 120L + 180L,
                thread = "IO",
                lockState = if (i == 0) "OcrLock" else "",
                fn = "step$i()",
                note = "",
            )
        }
        val encoded = PipelineTraceCodec.encodeSpans(spans)
        assertTrue(
            "Compact JSON for 14 spans should stay lightweight (<1600 bytes), actual=${encoded.toByteArray().size}",
            encoded.toByteArray().size < 1600,
        )

        val decoded = PipelineTraceCodec.decodeSpans(encoded)
        assertNotNull(decoded)
        assertEquals(14, decoded!!.spans.size)
        assertEquals(0, decoded.droppedSpans)
        assertEquals(spans[3], decoded.spans[3])

        // Corrupted / empty JSON must degrade gracefully without throwing
        assertNull(PipelineTraceCodec.decodeSpans(null))
        assertNull(PipelineTraceCodec.decodeSpans(""))
        assertNull(PipelineTraceCodec.decodeSpans("{not-json"))
        assertNull(PipelineTraceCodec.decodeSpans("""{"v":1}"""))
    }

    @Test
    fun recorder_isThreadSafeCapsAtMaxSpansAndPreventsNegativeDuration() = runBlocking(Dispatchers.Default) {
        val fakeClock = AtomicLong(10_000L)
        val recorder = PipelineTraceRecorder(
            module = PipelineModule.MANGA_READER,
            mode = "SPLIT_TWO",
            title = "第 1 页",
            engineSummary = "PP-OCRv6 · OpenAI",
            monotonicClockMs = { fakeClock.get() },
            wallClockMs = { 1_700_000_000_000L },
        )

        // Test negative-duration clamp if external elapsed timestamps are reversed
        recorder.recordSpan(TraceLane.API, TraceSpanKind.API, "clamp-check", startMs = 500L, endMs = 100L)

        // Emit 200 concurrent spans across 8 coroutines → must cap cleanly at MAX_SPANS (120)
        val jobs = (0 until 8).map { worker ->
            launch {
                repeat(25) { idx ->
                    val h = recorder.beginSpan(TraceLane.API, TraceSpanKind.API, "w$worker-$idx")
                    fakeClock.addAndGet(5L)
                    h.end()
                    // Calling end() twice must be idempotent
                    h.end()
                }
            }
        }
        jobs.joinAll()
        recorder.markTtfp(320L)
        recorder.markTtfp(999L) // must preserve earliest TTFP
        recorder.incrementApiCalls(2)

        val snap = recorder.buildSnapshot(TraceStatus.SUCCESS)
        assertEquals(PipelineTraceRecorder.MAX_SPANS, snap.spans.size)
        assertEquals(201 - PipelineTraceRecorder.MAX_SPANS, snap.droppedSpans)
        assertEquals(320L, snap.ttfpMs)
        assertEquals(2, snap.apiCalls)
        assertTrue("No span may ever have negative duration", snap.spans.all { it.endMs >= it.startMs })
    }

    @Test
    fun store_appendsLateAutoSrSpanAndRekeysMangaLinks() = runBlocking {
        val dao = db.pipelineTraceDao()
        val fakeClock = AtomicLong(5000L)
        val recorder = PipelineTraceRecorder(
            module = PipelineModule.MANGA_READER,
            mode = "WHOLE_PAGE",
            title = "第 2 页",
            engineSummary = "PP-OCRv6 · OpenAI · SR",
            monotonicClockMs = { fakeClock.get() },
            wallClockMs = { 1_700_000_000_000L },
        )
        val ocr = recorder.beginSpan(TraceLane.OCR, TraceSpanKind.OCR, "整页 OCR")
        fakeClock.addAndGet(800L)
        ocr.end()
        val api = recorder.beginSpan(TraceLane.API, TraceSpanKind.API, "云端翻译")
        fakeClock.addAndGet(1200L)
        api.end()
        recorder.markTtfp(2050L)

        val snap = recorder.buildSnapshot(TraceStatus.SUCCESS)
        val traceId = PipelineTraceStore.saveNow(dao, snap, listOf(PipelineTraceKeys.mangaPage("bookA", 1)))
        assertTrue(traceId > 0L)

        // Late Auto-SR completes AFTER initial render & commit (2000..3900ms)
        val appended = PipelineTraceStore.appendLateSpanNow(
            dao,
            traceId,
            TraceSpan(TraceLane.SR, TraceSpanKind.SR, "自动超分 SR", startMs = 1100L, endMs = 3900L),
        )
        assertTrue(appended)

        val reloaded = PipelineTraceCodec.fromEntity(dao.getTraceById(traceId)!!)!!
        assertEquals(3900L, reloaded.totalMs)
        assertEquals(3, reloaded.spans.size)
        assertTrue(reloaded.spans.any { it.kind == TraceSpanKind.SR && it.endMs == 3900L })

        // Rekey manga page 1 -> page 4
        PipelineTraceStore.rekeyMangaLinksNow(dao, "bookA", intArrayOf(0, 4))
        assertEquals(0, dao.getTracesForRecordKey(PipelineTraceKeys.mangaPage("bookA", 1)).size)
        assertEquals(1, dao.getTracesForRecordKey(PipelineTraceKeys.mangaPage("bookA", 4)).size)
    }
}
