package com.moe.starflow.translate

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import androidx.preference.PreferenceManager
import androidx.room.Room
import com.moe.starflow.data.CacheEntry
import com.moe.starflow.data.HistoryEntity
import com.moe.starflow.data.PageCacheEntity
import com.moe.starflow.data.TranslationCacheManager
import com.moe.starflow.data.TranslationHistoryDatabase
import com.moe.starflow.translate.autotranslate.AutoTranslateEngine
import com.moe.starflow.translate.autotranslate.GameManualFrameCache
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.PixelCompare
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

/**
 * 游戏翻译缓存全链路行为回归：
 * 1. `findGameCache` 忽略 OCR_ONLY 空译文记录、大小写不敏感匹配语向，且按 `historyId` 刷新正确的 `page_cache.id`；
 * 2. `AutoTranslateEngine` 切语言 / 切 API / 切 OCR / 改框选均清 LRU 并重置 `IDLE` 像素基线；
 * 3. `GameManualFrameCache` 同画面像素快检免 OCR 命中，且画面/语向/框选/OCR 变更后正确失效。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GameCachePipelineTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var db: TranslationHistoryDatabase
    private lateinit var cacheManager: TranslationCacheManager

    private fun resetSingletons() {
        CustomPreference::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
        TranslationHistoryDatabase::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
    }

    @Before
    fun setUp() {
        resetSingletons()
        PreferenceManager.getDefaultSharedPreferences(app).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(app, TranslationHistoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        TranslationHistoryDatabase::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, db)
        }
        cacheManager = TranslationCacheManager(app)
    }

    @After
    fun tearDown() {
        db.close()
        resetSingletons()
    }

    @Test
    fun findGameCache_skipsBlankOcrOnlyRow_matchesCaseInsensitive_andUpdatesOwnPageCacheRow() = runBlocking {
        val dao = db.historyDao()
        // 先插入一条不相关的漫画 page_cache，让它的 page_cache.id 故意撞上后面游戏 history.id
        val unrelatedHistoryId = dao.insertHistory(
            HistoryEntity(
                type = TranslationCacheManager.MODE_MANGA,
                sourceText = "manga",
                translatedText = "漫画",
                imagePath = null,
                thumbnailPath = null,
                sourceLang = "ja",
                targetLang = "zh",
                translatorName = "Test",
                createdAt = 1_000L,
                updatedAt = 1_000L,
                pHash = 123L,
                sessionId = "s0",
                lastSessionId = "s0",
            )
        )
        val unrelatedCacheId = dao.insertCache(
            PageCacheEntity(
                historyId = unrelatedHistoryId,
                pHash = 123L,
                mode = TranslationCacheManager.MODE_MANGA,
                createdAt = 1_000L,
                lastAccessedAt = 1_000L,
            )
        )

        // 插入一条同原文的 OCR_ONLY 空译文记录（更新时间戳更新）与一条有效译文记录
        val translatedHistoryId = dao.insertHistory(
            HistoryEntity(
                type = TranslationCacheManager.MODE_GAME,
                sourceText = "Hello World",
                translatedText = "你好世界",
                imagePath = null,
                thumbnailPath = null,
                sourceLang = "en",
                targetLang = "zh-tw",
                translatorName = "Test",
                createdAt = 2_000L,
                updatedAt = 2_000L,
                pHash = 0L,
                sessionId = "s1",
                lastSessionId = "s1",
                processingState = HistoryEntity.PROCESS_TRANSLATED,
            )
        )
        val gameCacheId = dao.insertCache(
            PageCacheEntity(
                historyId = translatedHistoryId,
                pHash = 0L,
                mode = TranslationCacheManager.MODE_GAME,
                createdAt = 2_000L,
                lastAccessedAt = 2_000L,
            )
        )
        dao.insertHistory(
            HistoryEntity(
                type = TranslationCacheManager.MODE_GAME,
                sourceText = "Hello World",
                translatedText = null,
                imagePath = null,
                thumbnailPath = null,
                sourceLang = "en",
                targetLang = "zh-TW",
                translatorName = "OCR",
                createdAt = 3_000L,
                updatedAt = 3_000L,
                pHash = 0L,
                sessionId = "s2",
                lastSessionId = "s2",
                processingState = HistoryEntity.PROCESS_OCR,
            )
        )

        val hit = cacheManager.findGameCache("hello world", "EN", "zh-TW")
        assertNotNull("应跳过 OCR_ONLY 空译文行并大小写不敏感命中有效译文", hit)
        assertEquals("你好世界", hit!!.translatedText)
        assertEquals(translatedHistoryId, hit.historyId)

        val refreshedGameCache = dao.findCacheByHistoryId(translatedHistoryId)!!
        val untouchedMangaCache = dao.findCacheByHistoryId(unrelatedHistoryId)!!
        assertEquals(gameCacheId, refreshedGameCache.id)
        assertTrue("应刷新游戏自身 page_cache.lastAccessedAt", refreshedGameCache.lastAccessedAt > 2_000L)
        assertEquals("绝不得按 history.id 误刷无关缓存行", 1_000L, untouchedMangaCache.lastAccessedAt)
        assertTrue(unrelatedCacheId > 0L)
    }

    @Test
    fun autoTranslateEngine_languageAndApiChangesEvictLruAndExitIdleBaseline() {
        val engine = AutoTranslateEngine(
            context = app,
            cacheManager = cacheManager,
            scope = CoroutineScope(Dispatchers.Unconfined),
            getSourceLanguage = { "ja" },
            getTargetLanguage = { "zh" },
        )
        engine.start()
        val bmp = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)

        // 首帧建立基线并标记 IDLE + 写 LRU
        engine.checkPixel(bmp)
        engine.onTranslationSuccess("こんにちは", "你好")
        engine.markIdle()
        assertEquals("你好", engine.getCachedTranslation("こんにちは"))
        assertTrue(engine.checkPixel(bmp) is AutoTranslateEngine.Decision.Idle)

        // 切语言：LRU 必须清空，且下一帧哪怕像素没变也必须退出 IDLE 重新触发识别
        engine.onLanguageChanged()
        assertNull(engine.getCachedTranslation("こんにちは"))
        val afterLang = engine.checkPixel(bmp)
        assertTrue("切语言后不能停在 IDLE，应触发重翻: $afterLang", afterLang !is AutoTranslateEngine.Decision.Idle)

        // 再次进入 IDLE 后切 API：同样清 LRU 并退出 IDLE
        engine.onTranslationSuccess("こんにちは", "您好")
        engine.markIdle()
        assertTrue(engine.checkPixel(bmp) is AutoTranslateEngine.Decision.Idle)
        engine.onApiConfigChanged()
        assertNull(engine.getCachedTranslation("こんにちは"))
        val afterApi = engine.checkPixel(bmp)
        assertTrue("切 API 后不能停在 IDLE: $afterApi", afterApi !is AutoTranslateEngine.Decision.Idle)

        bmp.recycle()
        engine.stop()
    }

    @Test
    fun manualFrameCache_hitsSameFrameAndInvalidatesOnLanguageCropOrPixelChange() {
        val cache = GameManualFrameCache()
        val bmp1 = Bitmap.createBitmap(60, 60, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val bmpSame = Bitmap.createBitmap(60, 60, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val bmpChanged = Bitmap.createBitmap(60, 60, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val crop = RectF(10f, 20f, 70f, 80f)

        val s1 = PixelCompare.sampleBitmapPixels(bmp1)
        val sSame = PixelCompare.sampleBitmapPixels(bmpSame)
        val sChanged = PixelCompare.sampleBitmapPixels(bmpChanged)

        cache.record(s1, crop, "en", "zh", ocrEngine = 3, sourceText = "Start", translatedText = "开始")

        val hit = cache.match(sSame, RectF(10f, 20f, 70f, 80f), "EN", "zh", ocrEngine = 3, diffThreshold = 0.01f)
        assertNotNull("同画面+同框选+同语向应直接命中 Layer 1", hit)
        assertEquals("开始", hit!!.translatedText)

        assertNull("目标语言变化必须未命中", cache.match(sSame, crop, "en", "ja", 3, 0.01f))
        assertNull("OCR 引擎变化必须未命中", cache.match(sSame, crop, "en", "zh", 1, 0.01f))
        assertNull("框选区域变化必须未命中", cache.match(sSame, RectF(15f, 20f, 75f, 80f), "en", "zh", 3, 0.01f))
        assertNull("画面像素变化必须未命中", cache.match(sChanged, crop, "en", "zh", 3, 0.01f))

        cache.clear()
        assertNull("clear 后必须未命中", cache.match(sSame, crop, "en", "zh", 3, 0.01f))

        bmp1.recycle()
        bmpSame.recycle()
        bmpChanged.recycle()
    }
}
