package com.moe.starflow.data

import androidx.room.Room
import com.moe.starflow.utils.CustomPreference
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

/**
 * 同页多语向缓存隔离：真实内存 Room 落两张 history + page_cache，
 * 按 (sourceLang,targetLang) 精确命中；切到另一语向再切回来仍命中旧记录。
 */
@RunWith(RobolectricTestRunner::class)
class MangaHashCacheLanguageScopeTest {

    private lateinit var db: TranslationHistoryDatabase
    private lateinit var manager: TranslationCacheManager

    private val hashes = longArrayOf(0x1111_2222_3333_4444L, 0x5555_6666_7777_8888L, 0x0F0F_0F0F_0F0F_0F0FL, 0x1234_5678_9ABC_DEF0L)
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        CustomPreference.getInstance(app).getSharedPreferences().edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(app, TranslationHistoryDatabase::class.java).build()
        val field = TranslationHistoryDatabase::class.java.getDeclaredField("instance")
        field.isAccessible = true
        field.set(null, db)
        manager = TranslationCacheManager(app)
    }

    @After
    fun tearDown() {
        val field = TranslationHistoryDatabase::class.java.getDeclaredField("instance")
        field.isAccessible = true
        field.set(null, null)
        db.close()
        CustomPreference.getInstance(app).getSharedPreferences().edit().clear().commit()
    }

    private fun entry(sourceLang: String, targetLang: String, suffix: String): CacheEntry = CacheEntry(
        type = TranslationCacheManager.MODE_MANGA,
        sourceText = "src-$suffix",
        translatedText = "tgt-$suffix",
        resultBitmap = null,
        sourceLang = sourceLang,
        targetLang = targetLang,
        translatorName = "test",
        pHash = hashes[0],
        pHash2 = hashes[1],
        pHash3 = hashes[2],
        pHash4 = hashes[3],
        sessionId = "s",
        lastSessionId = "s",
        cropLeft = 0,
        cropTop = 0,
        cropRight = 100,
        cropBottom = 100,
    )

    private fun find(sourceLang: String?, targetLang: String?): CacheResult? = runBlocking {
        manager.findCacheExt(
            hashes,
            TranslationCacheManager.MODE_MANGA,
            currentCropWidth = 100,
            currentCropHeight = 100,
            currentCropLeft = 0,
            currentCropTop = 0,
            lastSessionId = "s",
            sourceLang = sourceLang,
            targetLang = targetLang,
        )
    }

    @Test
    fun samePageDifferentLanguagePairs_areIsolatedAndSwitchBackHits() = runBlocking {
        manager.saveToCache(entry("ja", "zh", "ja-zh"))
        manager.saveToCache(entry("en", "zh", "en-zh"))

        val ja = find("ja", "zh")
        assertNotNull("日语→中文记录不应被英语→中文覆盖", ja)
        assertEquals("ja", ja!!.sourceLang)
        assertEquals("zh", ja.targetLang)
        assertEquals("tgt-ja-zh", ja.translatedText)

        val en = find("en", "zh")
        assertNotNull("英语→中文记录应独立命中", en)
        assertEquals("en", en!!.sourceLang)
        assertEquals("tgt-en-zh", en.translatedText)

        // 切回旧语向仍命中旧记录（回切命中）。
        val jaAgain = find("ja", "zh")
        assertEquals("tgt-ja-zh", jaAgain?.translatedText)

        // 不同语向不会串命中。
        assertNull(find("ko", "zh"))
    }

    @Test
    fun languageScope_isCaseInsensitive() = runBlocking {
        manager.saveToCache(entry("zh-tw", "zh-TW", "tw"))

        // DAO 联表查询与内存过滤都必须大小写无关，不能把 zh-tw / zh-TW 当成两种语向。
        val hit = find("zh-TW", "zh-tw")
        assertNotNull("大小写不同的同一语向对必须命中", hit)
        assertEquals("tgt-tw", hit!!.translatedText)
        assertEquals("zh-tw", hit.sourceLang)
        assertEquals("zh-TW", hit.targetLang)

        // 大小写无关不等于忽略语向本身。
        assertNull(find("zh-TW", "zh"))
    }

    @Test
    fun nullLanguagesKeepOriginalUnscopedBehavior() = runBlocking {
        manager.saveToCache(entry("ja", "zh", "ja-zh"))
        val any = find(null, null)
        assertNotNull("null,null 必须保持原有「任意语向」行为", any)
        assertEquals("ja", any!!.sourceLang)
    }

    @Test
    fun sameLanguagePairStillReplacesOldRecord() = runBlocking {
        manager.saveToCache(entry("ja", "zh", "v1"))
        manager.saveToCache(entry("ja", "zh", "v2"))
        val hit = find("ja", "zh")
        assertEquals("同语向仍应去重替换", "tgt-v2", hit?.translatedText)
        assertEquals(1, db.historyDao().getHistoryByType(TranslationCacheManager.MODE_MANGA).size)
    }
}
