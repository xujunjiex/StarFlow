package com.moe.starflow.data

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.moe.starflow.manga.render.erase.EraseSnapshotPlanner
import com.moe.starflow.manga.render.erase.EraserFactory
import com.moe.starflow.manga.types.OcrSourceGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.runBlocking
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
class TranslationCacheEraseSnapshotTest {

    private lateinit var cacheManager: TranslationCacheManager
    private lateinit var historyDir: File

    private fun resetDbSingleton() {
        val field = TranslationHistoryDatabase::class.java.getDeclaredField("instance")
        field.isAccessible = true
        runCatching { (field.get(null) as? TranslationHistoryDatabase)?.close() }
        field.set(null, null)
    }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        resetDbSingleton()
        val dbFile = app.getDatabasePath("translation_history.db")
        dbFile?.delete()
        File("${dbFile?.path}-wal").delete()
        File("${dbFile?.path}-shm").delete()
        CustomPreference.getInstance(app).getSharedPreferences().edit().clear().commit()
        cacheManager = TranslationCacheManager(app)
        historyDir = File(app.filesDir, "history")
        runBlocking { cacheManager.clearAllCache() }
    }

    @After
    fun tearDown() {
        val app = RuntimeEnvironment.getApplication()
        runCatching { runBlocking { cacheManager.clearAllCache() } }
        resetDbSingleton()
        CustomPreference.getInstance(app).getSharedPreferences().edit().clear().commit()
    }

    private fun sampleSnapshot(tag: String): com.moe.starflow.manga.render.erase.PersistedEraseSnapshot {
        val app = RuntimeEnvironment.getApplication()
        val src = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.GRAY)
            for (y in 20..100) for (x in 20..100) {
                setPixel(x, y, if (x < 23 || x > 97 || y < 23 || y > 97) Color.BLACK else Color.WHITE)
            }
            for (y in 45..75) for (x in 52..62) setPixel(x, y, Color.BLACK)
        }
        val quad = floatArrayOf(48f, 42f, 66f, 42f, 66f, 78f, 48f, 78f)
        val region = TranslatedBubble(
            rect = Rect(48, 42, 66, 78),
            originalText = "原",
            translatedText = "译",
            backgroundColor = Color.WHITE,
            fontSize = 18f,
            originalGeometry = OcrSourceGeometry.fromBoxes(120, 120, listOf(quad)).group(0, listOf(0))
        )
        return try {
            EraseSnapshotPlanner.compute(
                context = app,
                sourceBitmap = src,
                regions = listOf(region),
                eraseMode = EraserFactory.MODE_MASK,
                bubbleModel = false,
                payloadHash = "payload-$tag",
                pixelHash = "pixel-$tag",
                pageKey = "page-$tag"
            )
        } finally {
            src.recycle()
        }
    }

    private fun mangaEntry(pHash: Long, cropRight: Int = 120) = CacheEntry(
        type = TranslationCacheManager.MODE_MANGA,
        sourceText = "[1] src",
        translatedText = "[1] trans",
        resultBitmap = null,
        sourceLang = "ja",
        targetLang = "zh",
        translatorName = "Test",
        pHash = pHash,
        sessionId = "s1",
        lastSessionId = "s1",
        cropLeft = 0,
        cropTop = 0,
        cropRight = cropRight,
        cropBottom = 120
    )

    private fun snapshotFile(historyId: Long) = File(historyDir, "erase_${historyId}.bin")

    @Test
    fun saveAndDeleteHistory_managesEraseSnapshotLifecycle() = runBlocking {
        val snap = sampleSnapshot("single")
        val id = cacheManager.saveToCache(mangaEntry(101L))
        assertTrue(id > 0L)
        cacheManager.saveEraseSnapshot(id, snap)

        val loaded = cacheManager.loadEraseSnapshot(id)
        assertNotNull("Saved erase snapshot must load cleanly", loaded)
        assertEquals(snap.eraseMode, loaded!!.eraseMode)
        assertTrue(snapshotFile(id).exists())

        cacheManager.deleteHistory(id)
        assertFalse("deleteHistory must delete erase_<id>.bin", snapshotFile(id).exists())
        assertNull(cacheManager.loadEraseSnapshot(id))
    }

    @Test
    fun clearHistoryAndClearAllCache_removeEraseSnapshotFiles() = runBlocking {
        val id1 = cacheManager.saveToCache(mangaEntry(201L))
        val id2 = cacheManager.saveToCache(mangaEntry(202L))
        cacheManager.saveEraseSnapshot(id1, sampleSnapshot("c1"))
        cacheManager.saveEraseSnapshot(id2, sampleSnapshot("c2"))
        assertTrue(snapshotFile(id1).exists())
        assertTrue(snapshotFile(id2).exists())

        cacheManager.clearHistory(TranslationCacheManager.MODE_MANGA)
        assertFalse("clearHistory must delete erase_<id>.bin", snapshotFile(id1).exists())
        assertFalse("clearHistory must delete erase_<id>.bin", snapshotFile(id2).exists())

        val id3 = cacheManager.saveToCache(mangaEntry(203L))
        cacheManager.saveEraseSnapshot(id3, sampleSnapshot("c3"))
        assertTrue(snapshotFile(id3).exists())

        cacheManager.clearAllCache()
        assertFalse("clearAllCache must delete erase_<id>.bin", snapshotFile(id3).exists())
    }

    @Test
    fun lruEviction_deletesEvictedEraseSnapshotFile() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        CustomPreference.getInstance(app).getSharedPreferences()
            .edit().putString("translation_cache_count", "1").commit()

        val id1 = cacheManager.saveToCache(mangaEntry(301L))
        cacheManager.saveEraseSnapshot(id1, sampleSnapshot("lru1"))
        assertTrue(snapshotFile(id1).exists())

        val id2 = cacheManager.saveToCache(mangaEntry(302L))
        cacheManager.saveEraseSnapshot(id2, sampleSnapshot("lru2"))

        assertFalse("LRU eviction must delete evicted erase_<id>.bin", snapshotFile(id1).exists())
        assertTrue("Newest entry snapshot must remain intact", snapshotFile(id2).exists())
    }
}
