package com.moe.starflow.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface PipelineTraceDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTrace(entity: PipelineTraceEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertLinks(links: List<PipelineTraceLinkEntity>)

    @Transaction
    suspend fun insertTraceWithLinks(entity: PipelineTraceEntity, recordKeys: Collection<String>): Long {
        val traceId = insertTrace(entity)
        val distinct = recordKeys.asSequence().filter { it.isNotBlank() }.distinct().toList()
        if (distinct.isNotEmpty()) {
            insertLinks(distinct.map { PipelineTraceLinkEntity(recordKey = it, traceId = traceId) })
        }
        return traceId
    }

    @Query("SELECT * FROM pipeline_trace WHERE id = :id LIMIT 1")
    suspend fun getTraceById(id: Long): PipelineTraceEntity?

    @Query(
        "SELECT t.* FROM pipeline_trace t " +
            "INNER JOIN pipeline_trace_link l ON l.trace_id = t.id " +
            "WHERE l.record_key = :recordKey " +
            "ORDER BY t.created_at DESC, t.id DESC LIMIT :limit"
    )
    suspend fun getTracesForRecordKey(recordKey: String, limit: Int = 20): List<PipelineTraceEntity>

    @Query("SELECT * FROM pipeline_trace ORDER BY created_at DESC, id DESC LIMIT :limit")
    suspend fun getRecentTraces(limit: Int = 200): List<PipelineTraceEntity>

    @Query("SELECT * FROM pipeline_trace WHERE module = :module ORDER BY created_at DESC, id DESC LIMIT :limit")
    suspend fun getRecentTracesByModule(module: String, limit: Int = 200): List<PipelineTraceEntity>

    @Query(
        "UPDATE pipeline_trace SET total_ms = :totalMs, ttfp_ms = :ttfpMs, status = :status, trace_json = :traceJson " +
            "WHERE id = :id"
    )
    suspend fun updateTracePayload(
        id: Long,
        totalMs: Long,
        ttfpMs: Long,
        status: String,
        traceJson: String,
    )

    @Query("SELECT * FROM pipeline_trace_link WHERE substr(record_key, 1, length(:prefix)) = :prefix")
    suspend fun getLinksByPrefix(prefix: String): List<PipelineTraceLinkEntity>

    @Query("DELETE FROM pipeline_trace_link WHERE substr(record_key, 1, length(:prefix)) = :prefix")
    suspend fun deleteLinksByPrefix(prefix: String)

    @Transaction
    suspend fun replacePrefixLinks(prefix: String, newLinks: List<PipelineTraceLinkEntity>) {
        deleteLinksByPrefix(prefix)
        if (newLinks.isNotEmpty()) {
            insertLinks(newLinks)
        }
    }

    @Transaction
    suspend fun rekeyPrefixLinks(prefix: String, remap: (String) -> String?) {
        val oldLinks = getLinksByPrefix(prefix)
        if (oldLinks.isEmpty()) return
        val newLinks = ArrayList<PipelineTraceLinkEntity>(oldLinks.size)
        for (link in oldLinks) {
            val nextKey = remap(link.recordKey) ?: continue
            newLinks += PipelineTraceLinkEntity(recordKey = nextKey, traceId = link.traceId)
        }
        deleteLinksByPrefix(prefix)
        if (newLinks.isNotEmpty()) {
            insertLinks(newLinks)
        }
    }

    @Query("SELECT COUNT(*) FROM pipeline_trace")
    suspend fun countTraces(): Int

    @Query(
        "DELETE FROM pipeline_trace WHERE id NOT IN (" +
            "SELECT id FROM pipeline_trace ORDER BY created_at DESC, id DESC LIMIT :keepCount" +
            ")"
    )
    suspend fun pruneOldTraces(keepCount: Int)

    @Query("DELETE FROM pipeline_trace_link WHERE trace_id NOT IN (SELECT id FROM pipeline_trace)")
    suspend fun deleteOrphanLinks()

    @Transaction
    suspend fun pruneAndCleanup(keepCount: Int) {
        pruneOldTraces(keepCount)
        deleteOrphanLinks()
    }

    @Query("DELETE FROM pipeline_trace_link")
    suspend fun deleteAllLinks()

    @Query("DELETE FROM pipeline_trace")
    suspend fun deleteAllTraces()

    @Transaction
    suspend fun clearAll() {
        deleteAllLinks()
        deleteAllTraces()
    }
}
