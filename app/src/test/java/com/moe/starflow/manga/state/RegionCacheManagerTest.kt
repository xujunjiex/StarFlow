package com.moe.starflow.manga.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RegionCacheManagerTest {

    private fun region(text: String, age: Long = 0L) = RegionCacheManager.TranslatedRegion(
        ocrText = text,
        ocrTextHash = text.hashCode(),
        translation = "译:$text",
        translatedAt = System.currentTimeMillis() - age
    )

    @Test
    fun findFuzzyMatch_exactHit() {
        val cache = RegionCacheManager()
        cache.add(region("こんにちは"))
        assertNotNull(cache.findFuzzyMatch("こんにちは"))
    }

    @Test
    fun findFuzzyMatch_similarHit() {
        val cache = RegionCacheManager()
        cache.add(region("テスト"))
        assertNotNull(cache.findFuzzyMatch("テスト"))
    }

    @Test
    fun findFuzzyMatch_noMatch_returnsNull() {
        val cache = RegionCacheManager()
        cache.add(region("こんにちは"))
        assertNull(cache.findFuzzyMatch("世界"))
    }

    @Test
    fun findFuzzyMatch_emptyInput_returnsNull() {
        val cache = RegionCacheManager()
        cache.add(region("こんにちは"))
        assertNull(cache.findFuzzyMatch(""))
    }

    @Test
    fun add_evictsOldestBeyondLimit() {
        val cache = RegionCacheManager()
        repeat(55) { cache.add(region("text$it")) }
        assertEquals(RegionCacheManager.MAX_CACHED_REGIONS, cache.size())
        // 最旧的被淘汰
        assertNull(cache.findFuzzyMatch("text0"))
    }

    @Test
    fun evictExpiredRegions_removesExpired() {
        val cache = RegionCacheManager()
        cache.add(region("old", age = RegionCacheManager.REGION_TTL_MS + 1))
        cache.add(region("new", age = 0L))
        cache.evictExpiredRegions(System.currentTimeMillis())
        assertEquals(1, cache.size())
        assertNotNull(cache.findFuzzyMatch("new"))
    }

    @Test
    fun findExact_matchesHashAndText() {
        val cache = RegionCacheManager()
        cache.add(region("こんにちは"))
        assertNotNull(cache.findExact("こんにちは", "こんにちは".hashCode()))
        assertNull(cache.findExact("こんにちは", 0))
    }

    @Test
    fun findExact_and_findFuzzyMatch_areIsolatedByScopeKey() {
        val cache = RegionCacheManager()
        val ccScope = RegionCacheManager.scopeKeyFor("zh-TW", "zh", "ChineseConversion")
        val enScope = RegionCacheManager.scopeKeyFor("en", "zh", "OpenAITranslation")
        cache.add(
            RegionCacheManager.TranslatedRegion(
                ocrText = "WAIT FOR ME!",
                ocrTextHash = "WAIT FOR ME!".hashCode(),
                translation = "WAIT FOR ME!",
                scopeKey = ccScope,
            )
        )

        assertNotNull(cache.findExact("WAIT FOR ME!", "WAIT FOR ME!".hashCode(), ccScope))
        assertNull(cache.findExact("WAIT FOR ME!", "WAIT FOR ME!".hashCode(), enScope))
        assertNull(cache.findFuzzyMatch("WAIT FOR ME!", enScope))
    }

    @Test
    fun add_upsertsExistingEntryInSameScopeAndReturnsLatestTranslation() {
        val cache = RegionCacheManager()
        val scope = RegionCacheManager.scopeKeyFor("en", "zh", "OpenAITranslation")
        cache.add(
            RegionCacheManager.TranslatedRegion(
                ocrText = "WAIT FOR ME!",
                ocrTextHash = "WAIT FOR ME!".hashCode(),
                translation = "WAIT FOR ME!",
                scopeKey = scope,
            )
        )
        cache.add(
            RegionCacheManager.TranslatedRegion(
                ocrText = "WAIT FOR ME!",
                ocrTextHash = "WAIT FOR ME!".hashCode(),
                translation = "等等我！",
                scopeKey = scope,
            )
        )

        assertEquals(1, cache.size())
        assertEquals("等等我！", cache.findExact("WAIT FOR ME!", "WAIT FOR ME!".hashCode(), scope)?.translation)
    }

    @Test
    fun add_preservesDistinctScopesForSameOcrText() {
        val cache = RegionCacheManager()
        val scopeA = RegionCacheManager.scopeKeyFor("en", "zh", "EngineA")
        val scopeB = RegionCacheManager.scopeKeyFor("en", "ja", "EngineA")
        cache.add(
            RegionCacheManager.TranslatedRegion(
                ocrText = "HELLO",
                ocrTextHash = "HELLO".hashCode(),
                translation = "你好",
                scopeKey = scopeA,
            )
        )
        cache.add(
            RegionCacheManager.TranslatedRegion(
                ocrText = "HELLO",
                ocrTextHash = "HELLO".hashCode(),
                translation = "こんにちは",
                scopeKey = scopeB,
            )
        )

        assertEquals(2, cache.size())
        assertEquals("你好", cache.findExact("HELLO", "HELLO".hashCode(), scopeA)?.translation)
        assertEquals("こんにちは", cache.findExact("HELLO", "HELLO".hashCode(), scopeB)?.translation)
    }
}
