package com.moe.starflow.telemetry

import android.content.Context
import com.moe.starflow.data.PipelineTraceDao
import com.moe.starflow.data.PipelineTraceLinkEntity
import com.moe.starflow.data.TranslationHistoryDatabase
import com.moe.starflow.utils.LogCollector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * 管线耗时追踪异步仓库：
 * - 所有写入/追加/淘汰在独立 `Dispatchers.IO` 作用域执行，绝不阻塞翻译主路径；
 * - 自动按 [MAX_TRACES]（3,000 条，总库 < 4 MB）滚动淘汰最旧记录与孤儿关联索引；
 * - 支持后置异步任务（如自动超分）在页面已上屏后把真实 span 追加回已落库的 trace。
 */
object PipelineTraceStore {
    private const val TAG = "PipelineTraceStore"
    const val MAX_TRACES = 3_000
    private const val PRUNE_EVERY_N_WRITES = 40
    private val SEGMENT_RUN_KINDS = setOf(
        TraceRunKind.AHEAD_WINDOW,
        TraceRunKind.CHAPTER_SEGMENT,
        TraceRunKind.NOVEL_CHAPTER,
    )

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writesSincePrune = AtomicInteger(0)
    private val appendMutex = Mutex()

    private fun dao(context: Context): PipelineTraceDao =
        TranslationHistoryDatabase.getInstance(context.applicationContext).pipelineTraceDao()

    fun saveAsync(
        context: Context,
        snapshot: PipelineTraceSnapshot,
        recordKeys: Collection<String> = emptyList(),
    ): Deferred<Long> {
        val appCtx = context.applicationContext
        return ioScope.async {
            saveNow(dao(appCtx), snapshot, recordKeys)
        }
    }

    internal suspend fun saveNow(
        traceDao: PipelineTraceDao,
        snapshot: PipelineTraceSnapshot,
        recordKeys: Collection<String> = emptyList(),
        maxTraces: Int = MAX_TRACES,
    ): Long = try {
        val entity = PipelineTraceCodec.toEntity(snapshot)
        val mergedKeys = LinkedHashSet<String>(recordKeys.size + 1).apply {
            addAll(recordKeys)
            if (snapshot.runTag.isNotBlank()) {
                add(PipelineTraceKeys.runTag(snapshot.runTag))
            }
        }
        val id = traceDao.insertTraceWithLinks(entity, mergedKeys)
        // 每次启动的首写即检查一次容量，之后每 PRUNE_EVERY_N_WRITES 次触发，避免短会话永远不裁剪
        if (writesSincePrune.getAndIncrement() % PRUNE_EVERY_N_WRITES == 0) {
            if (traceDao.countTraces() > maxTraces) {
                traceDao.pruneAndCleanup(maxTraces)
            }
        }
        id
    } catch (e: CancellationException) {
        throw e
    } catch (err: Exception) {
        LogCollector.w(TAG, "保存管线追踪失败: ${err.javaClass.simpleName}: ${err.message}")
        0L
    }

    /**
     * 迟到追加 span（典型场景：漫画阅读器云端翻译已上屏落库后，后台自动超分 `SrProcessor` 才完成）。
     * 会等待前置 [traceIdDeferred] 落库拿到真实 `traceId` 后原地合并 span 并更新 `totalMs`。
     */
    fun appendLateSpanAsync(
        context: Context,
        traceIdDeferred: Deferred<Long>,
        span: TraceSpan,
    ) {
        val appCtx = context.applicationContext
        ioScope.launch {
            try {
                val traceId = traceIdDeferred.await()
                if (traceId > 0L) {
                    appendLateSpanNow(dao(appCtx), traceId, span)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                LogCollector.w(TAG, "追加后置追踪失败: ${err.javaClass.simpleName}")
            }
        }
    }

    internal suspend fun appendLateSpanNow(
        traceDao: PipelineTraceDao,
        traceId: Long,
        span: TraceSpan,
    ): Boolean = appendMutex.withLock {
        val existing = traceDao.getTraceById(traceId) ?: return@withLock false
        val snapshot = PipelineTraceCodec.fromEntity(existing) ?: return@withLock false
        val spanLimit = if (snapshot.meta.runKind in SEGMENT_RUN_KINDS) {
            PipelineTraceRecorder.MAX_SEGMENT_SPANS
        } else {
            PipelineTraceRecorder.MAX_SPANS
        }
        val kept = snapshot.spans.size < spanLimit
        val newSpans = if (kept) {
            (snapshot.spans + span).sortedWith(compareBy<TraceSpan> { it.startMs }.thenBy { it.endMs })
        } else {
            snapshot.spans
        }
        val dropped = if (kept) snapshot.droppedSpans else snapshot.droppedSpans + 1
        val newTotal = if (kept) maxOf(snapshot.totalMs, span.endMs) else snapshot.totalMs
        val newJson = PipelineTraceCodec.encodeSpans(
            spans = newSpans,
            droppedSpans = dropped,
            runTag = snapshot.runTag,
            breakerMs = snapshot.breakerMs,
            diagSummary = snapshot.diagSummary,
            meta = snapshot.meta,
        )
        traceDao.updateTracePayload(
            id = traceId,
            totalMs = newTotal,
            ttfpMs = snapshot.ttfpMs,
            status = snapshot.status,
            traceJson = newJson,
        )
        true
    }

    /** 漫画页序重排（`rekeyPages`）时同步重排该书的 `manga:<mangaKey>:<pageIndex>` 关联索引。 */
    fun rekeyMangaLinksAsync(context: Context, mangaKey: String, mapping: IntArray) {
        if (mangaKey.isBlank() || mapping.isEmpty()) return
        val appCtx = context.applicationContext
        ioScope.launch {
            try {
                rekeyMangaLinksNow(dao(appCtx), mangaKey, mapping)
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                LogCollector.w(TAG, "重排追踪页序失败: ${err.javaClass.simpleName}")
            }
        }
    }

    internal suspend fun rekeyMangaLinksNow(
        traceDao: PipelineTraceDao,
        mangaKey: String,
        mapping: IntArray,
    ) {
        val prefix = PipelineTraceKeys.mangaPagePrefix(mangaKey)
        traceDao.rekeyPrefixLinks(prefix) { key ->
            val oldPage = key.removePrefix(prefix).toIntOrNull() ?: return@rekeyPrefixLinks null
            val newPage = mapping.getOrNull(oldPage)
            if (newPage != null && newPage >= 0) PipelineTraceKeys.mangaPage(mangaKey, newPage) else null
        }
    }

    suspend fun loadForRecordKey(context: Context, recordKey: String, limit: Int = 20): List<PipelineTraceSnapshot> =
        withContext(Dispatchers.IO) {
            try {
                dao(context).getTracesForRecordKey(recordKey, limit).mapNotNull { PipelineTraceCodec.fromEntity(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    suspend fun loadById(context: Context, traceId: Long): PipelineTraceSnapshot? =
        withContext(Dispatchers.IO) {
            try {
                dao(context).getTraceById(traceId)?.let { PipelineTraceCodec.fromEntity(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    /** 通过日志行中的 `#r42` 短号 O(1) 反查对应甘特图轨迹。 */
    suspend fun loadByRunTag(context: Context, runTag: String): PipelineTraceSnapshot? =
        withContext(Dispatchers.IO) {
            val key = PipelineTraceKeys.runTag(runTag)
            try {
                dao(context).getTracesForRecordKey(key, limit = 1)
                    .firstOrNull()
                    ?.let { PipelineTraceCodec.fromEntity(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    suspend fun loadRecent(context: Context, module: String? = null, limit: Int = 200): List<PipelineTraceSnapshot> =
        withContext(Dispatchers.IO) {
            try {
                val rows = if (module.isNullOrBlank()) {
                    dao(context).getRecentTraces(limit)
                } else {
                    dao(context).getRecentTracesByModule(module, limit)
                }
                rows.mapNotNull { PipelineTraceCodec.fromEntity(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    suspend fun clearAll(context: Context) = withContext(Dispatchers.IO) {
        try {
            dao(context).clearAll()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
}
