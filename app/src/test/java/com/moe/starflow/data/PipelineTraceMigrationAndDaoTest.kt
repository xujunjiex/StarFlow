package com.moe.starflow.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PipelineTraceMigrationAndDaoTest {

    private lateinit var ctx: Context
    private lateinit var db: TranslationHistoryDatabase

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(ctx, TranslationHistoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun readTableSchema(sqlDb: SupportSQLiteDatabase, table: String): List<String> {
        val rows = mutableListOf<String>()
        sqlDb.query("PRAGMA table_info(`$table`)").use { c ->
            while (c.moveToNext()) {
                val name = c.getString(c.getColumnIndexOrThrow("name"))
                val type = c.getString(c.getColumnIndexOrThrow("type"))
                val notNull = c.getInt(c.getColumnIndexOrThrow("notnull"))
                val dflt = c.getString(c.getColumnIndexOrThrow("dflt_value"))
                val pk = c.getInt(c.getColumnIndexOrThrow("pk"))
                rows += "$name|$type|$notNull|$dflt|$pk"
            }
        }
        return rows
    }

    private fun readIndexNames(sqlDb: SupportSQLiteDatabase, table: String): Set<String> {
        val names = mutableSetOf<String>()
        sqlDb.query("PRAGMA index_list(`$table`)").use { c ->
            val nameIdx = c.getColumnIndexOrThrow("name")
            while (c.moveToNext()) {
                val name = c.getString(nameIdx)
                if (!name.startsWith("sqlite_autoindex_")) {
                    names += name
                }
            }
        }
        return names
    }

    @Test
    fun migration24To25_matchesFreshRoomV25SchemaAndIndexesExactly() {
        // 1. Fresh Room v25 schema (ground truth)
        val freshDb = db.openHelper.writableDatabase
        val expectedTraceCols = readTableSchema(freshDb, "pipeline_trace")
        val expectedLinkCols = readTableSchema(freshDb, "pipeline_trace_link")
        val expectedTraceIndexes = readIndexNames(freshDb, "pipeline_trace")
        val expectedLinkIndexes = readIndexNames(freshDb, "pipeline_trace_link")

        // 2. Scratch SQLite database running MIGRATION_24_25 directly
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(24) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        try {
            val migrated = helper.writableDatabase
            TranslationHistoryDatabase.MIGRATION_24_25.migrate(migrated)
            // Idempotency: running a second time must not fail
            TranslationHistoryDatabase.MIGRATION_24_25.migrate(migrated)

            assertEquals(expectedTraceCols, readTableSchema(migrated, "pipeline_trace"))
            assertEquals(expectedLinkCols, readTableSchema(migrated, "pipeline_trace_link"))
            assertEquals(expectedTraceIndexes, readIndexNames(migrated, "pipeline_trace"))
            assertEquals(expectedLinkIndexes, readIndexNames(migrated, "pipeline_trace_link"))
        } finally {
            helper.close()
        }
    }

    @Test
    fun sharedBatchTrace_linksMultiplePagesAndSupportsPayloadUpdate() = runBlocking {
        val dao = db.pipelineTraceDao()
        val batchEntity = PipelineTraceEntity(
            module = "manga_reader",
            mode = "AHEAD_K3",
            title = "第 2-4 页 · 3 页合批",
            engineSummary = "PP-OCRv6 · OpenAI · BubblePop",
            totalMs = 2400L,
            ttfpMs = 1800L,
            apiCalls = 1,
            status = "SUCCESS",
            createdAt = 1_700_000_000_000L,
            traceJson = """{"v":1,"s":[]}""",
        )
        val keys = listOf("manga:book1:1", "manga:book1:2", "manga:book1:3")
        val traceId = dao.insertTraceWithLinks(batchEntity, keys)

        assertEquals(1, dao.countTraces())
        for (key in keys) {
            val found = dao.getTracesForRecordKey(key)
            assertEquals(1, found.size)
            assertEquals(traceId, found.single().id)
            assertEquals("AHEAD_K3", found.single().mode)
        }

        // Late Auto-SR span attachment updates totalMs + traceJson in place
        dao.updateTracePayload(
            id = traceId,
            totalMs = 4150L,
            ttfpMs = 1800L,
            status = "SUCCESS",
            traceJson = """{"v":1,"s":[{"l":"sr","k":"SR","s":2200,"e":4150}]}""",
        )
        val updated = dao.getTraceById(traceId)
        assertNotNull(updated)
        assertEquals(4150L, updated!!.totalMs)
        assertEquals(true, updated.traceJson.contains("4150"))
    }

    @Test
    fun pruneAndCleanup_keepsNewestTracesAndDeletesOrphanLinks() = runBlocking {
        val dao = db.pipelineTraceDao()
        val ids = (1..5).map { idx ->
            dao.insertTraceWithLinks(
                PipelineTraceEntity(
                    module = if (idx % 2 == 0) "game_floating" else "manga_reader",
                    mode = "WHOLE_PAGE",
                    title = "run-$idx",
                    engineSummary = "test",
                    totalMs = idx * 100L,
                    ttfpMs = idx * 50L,
                    apiCalls = 1,
                    status = "SUCCESS",
                    createdAt = 1000L * idx,
                    traceJson = "{}",
                ),
                listOf("key:$idx"),
            )
        }
        assertEquals(5, dao.countTraces())

        dao.pruneAndCleanup(keepCount = 3)

        assertEquals(3, dao.countTraces())
        assertNull(dao.getTraceById(ids[0]))
        assertNull(dao.getTraceById(ids[1]))
        assertEquals(emptyList<PipelineTraceEntity>(), dao.getTracesForRecordKey("key:1"))
        assertEquals(emptyList<PipelineTraceEntity>(), dao.getTracesForRecordKey("key:2"))
        assertEquals(1, dao.getTracesForRecordKey("key:5").size)

        // Module filtering returns newest first
        val recentGame = dao.getRecentTracesByModule("game_floating")
        assertEquals(listOf("run-4"), recentGame.map { it.title })
    }
}
