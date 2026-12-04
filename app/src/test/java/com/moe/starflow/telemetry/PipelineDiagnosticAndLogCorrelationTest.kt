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

    @Test
    fun logBlockGrouper_mergesByRunTagAndSystemSegmentsAndAppliesDefaultExpandRule() {
        val entries = listOf(
            // Older normal system logs (merged into 1 block)
            LogCollector.LogEntry("I", "LibraryScanner", "scan start", timestamp = 1_000L, domain = LogDomain.SYSTEM),
            LogCollector.LogEntry("I", "PPOcrV6Engine", "loaded small", timestamp = 1_500L, domain = LogDomain.MODEL),
            // Older error run #r10 (must stay expanded even at index >= 3)
            LogCollector.LogEntry("I", "ReaderTranslate", "start r10", timestamp = 2_000L, runTag = "r10", stage = "OCR", domain = LogDomain.MANGA),
            LogCollector.LogEntry("E", "OpenAITranslation", "HTTP 401", timestamp = 2_500L, runTag = "r10", stage = "API", domain = LogDomain.MANGA),
            // 3 newer normal runs #r11, #r12, #r13 (interleaved with #r12 to test grouping)
            LogCollector.LogEntry("I", "ReaderTranslate", "r11 a", timestamp = 3_000L, runTag = "r11", stage = "OCR", domain = LogDomain.MANGA),
            LogCollector.LogEntry("I", "ReaderTranslate", "r12 a", timestamp = 4_000L, runTag = "r12", stage = "OCR", domain = LogDomain.MANGA),
            LogCollector.LogEntry("I", "ReaderTranslate", "r11 b", timestamp = 4_100L, runTag = "r11", stage = "RENDER", domain = LogDomain.MANGA),
            LogCollector.LogEntry("I", "ReaderTranslate", "r12 b", timestamp = 5_000L, runTag = "r12", stage = "RENDER", domain = LogDomain.MANGA),
            LogCollector.LogEntry("I", "NovelChapterTranslator", "r13 done", timestamp = 6_000L, runTag = "r13", stage = "RENDER", domain = LogDomain.NOVEL),
        )

        val blocks = com.moe.starflow.ui.telemetry.LogBlockGrouper.group(entries)
        assertEquals("9 entries should merge into 5 cohesive blocks", 5, blocks.size)

        // Newest-first ordering: r13, r12, r11, r10(err), sys
        assertEquals("r13", blocks[0].runTag)
        assertEquals("r12", blocks[1].runTag)
        assertEquals("r11", blocks[2].runTag)
        assertEquals("r10", blocks[3].runTag)
        assertNull(blocks[4].runTag)
        assertEquals(2, blocks[2].entries.size)
        assertEquals(2, blocks[4].entries.size)

        // Default expand: latest 3 normal blocks expanded, older error block (#r10 at index 3) expanded, older normal system block (index 4) collapsed
        assertTrue(com.moe.starflow.ui.telemetry.LogBlockGrouper.defaultExpanded(blocks[0], 0))
        assertTrue(com.moe.starflow.ui.telemetry.LogBlockGrouper.defaultExpanded(blocks[1], 1))
        assertTrue(com.moe.starflow.ui.telemetry.LogBlockGrouper.defaultExpanded(blocks[2], 2))
        assertTrue("Older block with E/W must default to expanded", com.moe.starflow.ui.telemetry.LogBlockGrouper.defaultExpanded(blocks[3], 3))
        assertFalse("Older normal block should default to collapsed", com.moe.starflow.ui.telemetry.LogBlockGrouper.defaultExpanded(blocks[4], 4))
    }

    @Test
    fun redaction_coversJsonKeysNonBearerAuthUrlCredsAndPrettyExport() {
        val raw = """
            {"api_key": "jsonSecret111", "secretKey": "compoundSecret222", "password": "pw333"}
            Authorization: DeepL-Auth-Key deeplKey444
            Proxy-Authorization: Basic dXNlcjpwYXNz555
            https://alice:proxyPass666@example.com/v1?key=AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz12345
            Ocp-Apim-Subscription-Key: azureKey777
        """.trimIndent()
        val redacted = LogCollector.sanitize(raw)
        assertFalse(redacted.contains("jsonSecret111"))
        assertFalse(redacted.contains("compoundSecret222"))
        assertFalse(redacted.contains("pw333"))
        assertFalse(redacted.contains("deeplKey444"))
        assertFalse(redacted.contains("dXNlcjpwYXNz555"))
        assertFalse(redacted.contains("proxyPass666"))
        assertFalse(redacted.contains("AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz12345"))
        assertFalse(redacted.contains("azureKey777"))

        val recorder = PipelineTraceRecorder(
            module = PipelineModule.MANGA_READER,
            mode = "WHOLE_PAGE",
            title = "P1",
            engineSummary = "PP-OCRv6",
        )
        recorder.recordError(TraceLane.API, "err", note = """{"api_key": "exportLeak999"}""")
        val pretty = PipelineTraceCodec.toPrettyExportJson(recorder.buildSnapshot(TraceStatus.FAILED))
        assertFalse("Pretty export JSON must sanitize notes", pretty.contains("exportLeak999"))
    }
}
