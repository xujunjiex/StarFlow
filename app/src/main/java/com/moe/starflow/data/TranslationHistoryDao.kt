package com.moe.starflow.data
import com.moe.starflow.translate.widget.*

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface TranslationHistoryDao {

    // ========== History ==========

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertHistory(entry: HistoryEntity): Long

    /**
     * **只用于监听表变化**的轻量查询（主窗口历史页自动刷新）：`translation_history` 任何插入/
     * 更新/删除都会让 Room 的 InvalidationTracker 重跑它，从而向下游发一次通知。
     *
     * ⚠️ 返回的是「最新一条的 id」，不是页面数据，别拿它渲染列表。
     * ⚠️ 调用方**不要**加 `distinctUntilChanged`：替换或原地更新旧记录时最新 id 可能不变，
     * 但列表内容已经变了，仍需要刷新。
     */
    @Query("SELECT id FROM translation_history ORDER BY updated_at DESC LIMIT 1")
    fun observeHistoryChange(): Flow<List<Long>>

    @Update
    suspend fun updateHistory(entry: HistoryEntity)

    @Query("SELECT * FROM translation_history WHERE type = :type ORDER BY created_at DESC LIMIT :limit")
    suspend fun getHistoryByType(type: Int, limit: Int = 50): List<HistoryEntity>

    @Query("SELECT * FROM translation_history WHERE session_id = :sessionId ORDER BY updated_at DESC")
    suspend fun getHistoryBySessionId(sessionId: String): List<HistoryEntity>

    @Query("SELECT * FROM translation_history ORDER BY updated_at DESC LIMIT :limit")
    suspend fun getAllHistory(limit: Int = 50): List<HistoryEntity>

    @Query("SELECT * FROM translation_history WHERE id = :id")
    suspend fun getHistoryById(id: Long): HistoryEntity?

    @Query("SELECT * FROM translation_history WHERE id IN (:ids)")
    suspend fun getHistoryByIds(ids: List<Long>): List<HistoryEntity>

    @Query("DELETE FROM translation_history WHERE id = :id")
    suspend fun deleteHistoryById(id: Int)

    @Query("DELETE FROM translation_history WHERE type = :type")
    suspend fun deleteHistoryByType(type: Int)

    @Query("DELETE FROM translation_history")
    suspend fun deleteAllHistory()

    // ========== Page Cache ==========

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCache(entry: PageCacheEntity): Long

    @Update
    suspend fun updateCache(entry: PageCacheEntity)

    @Query("SELECT * FROM page_cache WHERE pHash = :pHash AND mode = :mode")
    suspend fun findAllCacheByHash(pHash: Long, mode: Int): List<PageCacheEntity>

    /**
     * 按原文+语言对查找游戏翻译历史（精确匹配 sourceText，含仅 OCR 记录，供 refreshGameCache 升级/替换）。
     */
    @Query(
        "SELECT * FROM translation_history " +
            "WHERE sourceText = :sourceText COLLATE NOCASE AND type = 0 " +
            "AND sourceLang = :sourceLang COLLATE NOCASE AND targetLang = :targetLang COLLATE NOCASE " +
            "ORDER BY updated_at DESC LIMIT 1"
    )
    suspend fun findHistoryBySourceText(sourceText: String, sourceLang: String, targetLang: String): HistoryEntity?

    /**
     * 按原文+语言对查找**已有非空译文**的游戏翻译历史（供 findGameCache 命中，跳过 OCR_ONLY 空译文记录）。
     */
    @Query(
        "SELECT * FROM translation_history " +
            "WHERE sourceText = :sourceText COLLATE NOCASE AND type = 0 " +
            "AND sourceLang = :sourceLang COLLATE NOCASE AND targetLang = :targetLang COLLATE NOCASE " +
            "AND translatedText IS NOT NULL AND translatedText != '' " +
            "ORDER BY updated_at DESC LIMIT 1"
    )
    suspend fun findTranslatedGameHistoryBySourceText(
        sourceText: String,
        sourceLang: String,
        targetLang: String,
    ): HistoryEntity?

    @Query("SELECT * FROM page_cache WHERE mode = :mode")
    suspend fun getAllCacheByMode(mode: Int): List<PageCacheEntity>

    @Query("UPDATE page_cache SET lastAccessedAt = :time WHERE id = :id")
    suspend fun updateLastAccessed(id: Long, time: Long)

    @Query("UPDATE translation_history SET updated_at = :time WHERE id = :id")
    suspend fun updateHistoryTimestamp(id: Long, time: Long)

    @Query("UPDATE translation_history SET updated_at = :time, last_session_id = :lastSessionId WHERE id = :id")
    suspend fun updateHistoryTimestampAndLastSession(id: Long, time: Long, lastSessionId: String)

    @Query("DELETE FROM page_cache WHERE id = :id")
    suspend fun deleteCacheById(id: Long)

    @Query("DELETE FROM page_cache WHERE historyId = :historyId")
    suspend fun deleteCacheByHistoryId(historyId: Long)

    @Query("SELECT * FROM page_cache WHERE historyId = :historyId LIMIT 1")
    suspend fun findCacheByHistoryId(historyId: Long): PageCacheEntity?

    @Query("SELECT * FROM page_cache WHERE historyId IN (:ids)")
    suspend fun getPageCachesByHistoryIds(ids: List<Long>): List<PageCacheEntity>

    @Query("SELECT COUNT(*) FROM page_cache WHERE mode = :mode")
    suspend fun getCacheCount(mode: Int): Int

    @Query("SELECT * FROM page_cache WHERE mode = :mode ORDER BY lastAccessedAt ASC LIMIT 1")
    suspend fun getOldestCache(mode: Int): PageCacheEntity?

    /**
     * 按 OCR 原文查找漫画历史（用于文本匹配缓存）。
     * 传入排序后的原文指纹（各气泡原文去编号后排序拼接）。
     */
    @Query("SELECT * FROM translation_history WHERE sourceText = :sourceTextFingerprint AND type = 1 AND sourceLang = :sourceLang AND targetLang = :targetLang LIMIT 1")
    suspend fun findMangaHistoryByText(sourceTextFingerprint: String, sourceLang: String, targetLang: String): HistoryEntity?

    @Query("SELECT * FROM page_cache WHERE pHash = :pHash AND mode = :mode LIMIT 1")
    suspend fun findCacheByPHash(pHash: Long, mode: Int): PageCacheEntity?

    /**
     * 按 pHash + cropWidth + cropHeight 精确查找缓存（用于保存时去重）。
     */
    @Query("SELECT * FROM page_cache WHERE pHash = :pHash AND mode = :mode AND cropWidth = :cropWidth AND cropHeight = :cropHeight LIMIT 1")
    suspend fun findCacheByHashAndSize(pHash: Long, mode: Int, cropWidth: Int, cropHeight: Int): PageCacheEntity?

    /**
     * 按 pHash + crop rect 精确查找缓存（使用新的 cropLeft/cropTop/cropRight/cropBottom 字段）。
     */
    @Query("SELECT * FROM page_cache WHERE pHash = :pHash AND mode = :mode AND crop_left = :cropLeft AND crop_top = :cropTop AND crop_right = :cropRight AND crop_bottom = :cropBottom LIMIT 1")
    suspend fun findCacheByHashAndCropRect(pHash: Long, mode: Int, cropLeft: Int, cropTop: Int, cropRight: Int, cropBottom: Int): PageCacheEntity?

    // ========== Extended 256-bit hash (version 10+) ==========

    @Query("SELECT * FROM page_cache WHERE pHash = :pHash AND pHash2 = :pHash2 AND pHash3 = :pHash3 AND pHash4 = :pHash4 AND mode = :mode LIMIT 1")
    suspend fun findCacheByExactHashExtended(pHash: Long, pHash2: Long, pHash3: Long, pHash4: Long, mode: Int): PageCacheEntity?

    /**
     * 同页多语向缓存：4 段 hash 全同的候选再按 history 的 sourceLang/targetLang 过滤。
     * 传 null 表示该维度不限制；两者都为 null 时等价于不过滤（保持旧行为）。
     */
    @Query(
        "SELECT pc.* FROM page_cache pc " +
            "INNER JOIN translation_history th ON th.id = pc.historyId " +
            "WHERE pc.pHash = :pHash AND pc.pHash2 = :pHash2 AND pc.pHash3 = :pHash3 AND pc.pHash4 = :pHash4 " +
            "AND pc.mode = :mode " +
            "AND (:sourceLang IS NULL OR th.sourceLang = :sourceLang COLLATE NOCASE) " +
            "AND (:targetLang IS NULL OR th.targetLang = :targetLang COLLATE NOCASE)"
    )
    suspend fun findCacheByExactHashExtendedScoped(
        pHash: Long,
        pHash2: Long,
        pHash3: Long,
        pHash4: Long,
        mode: Int,
        sourceLang: String?,
        targetLang: String?,
    ): List<PageCacheEntity>

    /** 语言感知的去重查询：只替换同语向的旧记录，保留同页其他语向缓存。 */
    @Query(
        "SELECT pc.* FROM page_cache pc " +
            "INNER JOIN translation_history th ON th.id = pc.historyId " +
            "WHERE pc.pHash = :pHash AND pc.mode = :mode " +
            "AND pc.crop_left = :cropLeft AND pc.crop_top = :cropTop " +
            "AND pc.crop_right = :cropRight AND pc.crop_bottom = :cropBottom " +
            "AND th.sourceLang = :sourceLang COLLATE NOCASE " +
            "AND th.targetLang = :targetLang COLLATE NOCASE LIMIT 1"
    )
    suspend fun findCacheByHashAndCropRectAndLangs(
        pHash: Long,
        mode: Int,
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int,
        sourceLang: String,
        targetLang: String,
    ): PageCacheEntity?

    @Query(
        "SELECT pc.* FROM page_cache pc " +
            "INNER JOIN translation_history th ON th.id = pc.historyId " +
            "WHERE pc.pHash = :pHash AND pc.mode = :mode " +
            "AND pc.cropWidth = :cropWidth AND pc.cropHeight = :cropHeight " +
            "AND th.sourceLang = :sourceLang COLLATE NOCASE " +
            "AND th.targetLang = :targetLang COLLATE NOCASE LIMIT 1"
    )
    suspend fun findCacheByHashAndSizeAndLangs(
        pHash: Long,
        mode: Int,
        cropWidth: Int,
        cropHeight: Int,
        sourceLang: String,
        targetLang: String,
    ): PageCacheEntity?

}
