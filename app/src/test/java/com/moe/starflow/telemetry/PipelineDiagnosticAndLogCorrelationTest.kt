package com.moe.starflow.telemetry

import androidx.room.Room
import com.moe.starflow.data.TranslationHistoryDatabase
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.LogDomain
import com.moe.starflow.utils.TraceLogContext
import com.moe.starflow.utils.TraceLogScope
import com.moe.starflow.utils.withTraceStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PipelineDiagnosticAndLogCorrelationTest {

    private lateinit var db: TranslationHistoryDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            TranslationHistoryDatabase::class.java,
        ).allowMainThreadQueries().build()
        LogCollector.clear()
        LogCollector.setVerboseDebugEnabledForTest(false)
    }

    @After
    fun tearDown() {
        LogCollector.setVerboseDebugEnabledForTest(false)
        LogCollector.clear()
        db.close()
    }

    @Test
    fun verboseGating_filtersSpamByDefaultAndRecordsWhenEnabled() {
        LogCollector.v("BubbleOrientation", "signal=aabb rect=0,0,10,10")
        LogCollector.i("ReaderTranslate", "page=1 summary-unique-marker")

        val testLogsDefault = LogCollector.getAllLogs().filter {
            it.tag == "BubbleOrientation" || it.message == "page=1 summary-unique-marker"
        }
        assertEquals(1, testLogsDefault.size)
        assertEquals("I", testLogsDefault.single().level)
        assertTrue("Suppressed counter should increment", LogCollector.getSuppressedVerboseCount() >= 1L)

        LogCollector.setVerboseDebugEnabledForTest(true)
        LogCollector.v("BubbleOrientation", "verbose-detail-visible")
        val testLogsVerbose = LogCollector.getAllLogs().filter {
            it.tag == "BubbleOrientation" || it.message == "page=1 summary-unique-marker"
        }
        assertEquals(2, testLogsVerbose.size)
        assertEquals("V", testLogsVerbose.last().level)
    }

    @Test
    fun traceLogContext_propagatesAcrossDispatchersAndRoundTripsFormat() = runBlocking {
        withContext(Dispatchers.Default + TraceLogContext(TraceLogScope("r77", LogDomain.MANGA, "API"))) {
            LogCollector.w("TranslateUtils", "HTTP 400 content_filter")
            withContext(Dispatchers.IO) {
                withTraceStage("FALLBACK") {
                    LogCollector.i("TranslateUtils", "split single page ok")
                }
            }
        }
        LogCollector.i("System", "outside pipeline")

        val correlated = LogCollector.queryLogs(runTag = "r77")
        assertEquals(2, correlated.size)
        assertEquals("API", correlated[0].stage)
        assertEquals("FALLBACK", correlated[1].stage)
        assertEquals(LogDomain.MANGA, correlated[0].domain)

        val formattedNew = correlated[1].format()
        assertTrue("Formatted line must embed [#r77·FALLBACK]: $formattedNew", formattedNew.contains("[#r77·FALLBACK]:"))

        val parsedNew = LogCollector.parseLineForTest(formattedNew)
        assertEquals("r77", parsedNew.runTag)
        assertEquals("FALLBACK", parsedNew.stage)
        assertEquals("TranslateUtils", parsedNew.tag)

        val parsedLegacy = LogCollector.parseLineForTest("[12:34:56.789] W/OldTag: legacy message")
        assertNull(parsedLegacy.runTag)
        assertNull(parsedLegacy.stage)
        assertEquals("OldTag", parsedLegacy.tag)
        assertEquals("legacy message", parsedLegacy.message)
    }

    @Test
    fun v2CodecAndStore_preserveMetaBreakerRunTagAndSanitizeBundle() = runBlocking {
        val dao = db.pipelineTraceDao()
        val recorder = PipelineTraceRecorder(
            module = PipelineModule.MANGA_READER,
            mode = "CHAPTER_SEG",
            title = "P4–P6 · 整章段 #2",
            engineSummary = "PP-OCRv6(small) · DeepSeek",
            maxSpans = PipelineTraceRecorder.MAX_SEGMENT_SPANS,
            meta = TraceGroupMeta(
                bookKey = "book_x",
                bookTitle = "异世界漫游记",
                chapterIndex = 11,
                chapterLabel = "第 12 话",
                runKind = TraceRunKind.CHAPTER_SEGMENT,
                pageRange = "P4–P6",
            ),
            initialRunTag = "r204",
        )
        withContext(TraceLogContext(recorder.logScope(LogDomain.MANGA, "API"))) {
            LogCollector.e("OpenAITranslation", "HTTP 401 Authorization: Bearer secretToken12345 key=sk-liveSecret98765 apiKey=rawKey777")
        }
        recorder.recordError(TraceLane.API, "HTTP 401", "Invalid sk-liveSecret98765", fn = "OpenAITranslation", pageLabel = "P5", stage = "API")
        recorder.recordFallback(TraceLane.API, "拆单页重试", "P4/P6 恢复", fn = "translateMultiPageBatch", pageLabel = "P4", stage = "FALLBACK")
        recorder.markBreaker("连续鉴权失败熔断", atMs = 450L)
        recorder.incrementApiCalls(3)

        val snap = recorder.buildSnapshot(TraceStatus.CIRCUIT_BROKEN)
        val traceId = PipelineTraceStore.saveNow(
            dao,
            snap,
            listOf(PipelineTraceKeys.mangaChapter("book_x", 11), PipelineTraceKeys.mangaPage("book_x", 4)),
        )
        assertTrue(traceId > 0L)

        // Verify late span append preserves all v2 metadata & runTag
        assertTrue(
            PipelineTraceStore.appendLateSpanNow(
                dao,
                traceId,
                TraceSpan(TraceLane.SR, TraceSpanKind.SR, "SR", startMs = 500L, endMs = 900L, pageLabel = "P4"),
            )
        )

        // O(1) lookup by runTag via pipeline_trace_link
        val byRun = dao.getTracesForRecordKey(PipelineTraceKeys.runTag("r204"), limit = 1)
            .firstOrNull()
            ?.let { PipelineTraceCodec.fromEntity(it) }
        assertNotNull(byRun)
        assertEquals("r204", byRun!!.runTag)
        assertEquals("异世界漫游记", byRun.meta.bookTitle)
        assertEquals("第 12 话", byRun.meta.chapterLabel)
        assertEquals(450L, byRun.breakerMs)
        assertTrue(byRun.spans.any { it.kind == TraceSpanKind.ERROR })
        assertTrue(byRun.spans.any { it.kind == TraceSpanKind.FALLBACK })

        val bundle = PipelineDiagnosticExporter.buildFeedbackBundle(byRun, appVersion = "StarFlow 0.12.6")
        assertTrue("Bundle must include #r204 correlated log", bundle.contains("[#r204·API]"))
        assertTrue("Bundle must include auto diagnosis", bundle.contains("熔断"))
        assertFalse("Must redact sk- API key", bundle.contains("sk-liveSecret98765"))
        assertFalse("Must redact Bearer token", bundle.contains("secretToken12345"))
        assertFalse("Must redact apiKey param", bundle.contains("rawKey777"))
        assertTrue("Must contain REDACTED marker", bundle.contains("***REDACTED***"))
    }
}
