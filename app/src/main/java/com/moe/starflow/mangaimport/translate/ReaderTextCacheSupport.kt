package com.moe.starflow.mangaimport.translate

import android.content.Context
import android.graphics.Color
import com.moe.starflow.manga.TranslateUtils
import com.moe.starflow.manga.state.RegionCacheManager
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.utils.CustomPreference
import translationapi.TranslatorFactory

/**
 * 阅读器内存文本缓存的作用域、切分与回填。
 *
 * 只借用控制器持有的 [RegionCacheManager]，不创建/清空缓存：清空时机（整章重翻、
 * 强制重 OCR）仍由宿主决定。缓存条目与 [TranslatedBubble] 都是纯数据，没有位图所有权。
 */
internal class ReaderTextCacheSupport(
    private val cache: RegionCacheManager,
    private val context: Context,
    private val customPrefs: CustomPreference,
) {

    /**
     * 将本页 OCR 气泡按内存文本缓存拆分为「命中槽位」与「待调 API 槽位」，
     * 并在译文回流时严格按原始漫画阅读顺序重组（避免缓存命中项整体前移破坏顺序）。
     */
    class TextCachePartition(
        val totalSlots: Int,
        val cachedSlots: Map<Int, TranslatedBubble>,
        val needApiIndices: List<Int>,
        val needApiBubbles: List<BubbleRegion>,
    ) {
        fun mergeInReadingOrder(fresh: List<TranslatedBubble>): List<TranslatedBubble> {
            val ordered = arrayOfNulls<TranslatedBubble>(totalSlots)
            for ((idx, tb) in cachedSlots) ordered[idx] = tb
            val matched = BooleanArray(needApiIndices.size)
            for (tb in fresh) {
                var targetK = -1
                // 优先按 originalGeometry 引用精确匹配，避免部分失败拼接或 passthrough 直通导致下标错位
                if (tb.originalGeometry != null) {
                    for (k in needApiIndices.indices) {
                        if (!matched[k] && needApiBubbles[k].originalGeometry === tb.originalGeometry) {
                            targetK = k
                            break
                        }
                    }
                }
                if (targetK < 0) {
                    for (k in needApiIndices.indices) {
                        if (!matched[k] && needApiBubbles[k].rect == tb.rect) {
                            targetK = k
                            break
                        }
                    }
                }
                if (targetK < 0) {
                    targetK = matched.indexOfFirst { !it }
                }
                if (targetK >= 0) {
                    matched[targetK] = true
                    ordered[needApiIndices[targetK]] = tb
                }
            }
            return ordered.filterNotNull()
        }
    }

    /**
     * 一次翻译（管线路线 + 普通路线）的产物：气泡 + 缓存统计。
     * 调用方拿到 null 表示"失败记录已写好"，直接结束。
     */
    class TranslateOutcome(val bubbles: List<TranslatedBubble>, val cache: CacheOutcome)

    fun textCacheScopeKey(
        srcLang: String,
        tgtLang: String,
        translator: TranslationTextAPI,
    ): String = RegionCacheManager.scopeKeyFor(
        sourceLang = srcLang,
        targetLang = tgtLang,
        engineKey = translator.effectiveEngineName,
        configFingerprint = runCatching {
            TranslatorFactory.textConfigFingerprint(context, customPrefs)
        }.getOrDefault(""),
    )

    fun partitionWithTextCache(
        bubbles: List<BubbleRegion>,
        scopeKey: String,
        skipCache: Boolean = false,
    ): TextCachePartition {
        val cachedSlots = LinkedHashMap<Int, TranslatedBubble>()
        val needApiIndices = ArrayList<Int>()
        val needApiBubbles = ArrayList<BubbleRegion>()
        var slot = 0
        for (bubble in bubbles) {
            val combinedText = bubble.texts.map { TranslateUtils.cleanOcrText(it) }
                .filter { it.isNotBlank() }.joinToString("")
            if (combinedText.isBlank()) continue
            val currentSlot = slot++
            if (skipCache) {
                needApiIndices += currentSlot
                needApiBubbles += bubble
                continue
            }
            val exact = cache.findExact(combinedText, combinedText.hashCode(), scopeKey)
            if (exact != null) {
                cachedSlots[currentSlot] = TranslatedBubble(
                    rect = bubble.rect,
                    originalText = combinedText,
                    translatedText = exact.translation,
                    backgroundColor = Color.TRANSPARENT,
                    fontSize = bubble.fontSize,
                    direction = bubble.direction,
                    angle = bubble.angle,
                    centerX = bubble.centerX,
                    centerY = bubble.centerY,
                    isInMemoryCache = true,
                    fromCache = true,
                    originalGeometry = bubble.originalGeometry,
                    balloonRect = bubble.balloonRect,
                )
                cache.remove(exact)
                cache.add(exact.copy(translatedAt = System.currentTimeMillis()))
            } else {
                val fuzzy = cache.findFuzzyMatch(combinedText, scopeKey)
                if (fuzzy != null) {
                    cachedSlots[currentSlot] = TranslatedBubble(
                        rect = bubble.rect,
                        originalText = combinedText,
                        translatedText = fuzzy.translation,
                        backgroundColor = Color.TRANSPARENT,
                        fontSize = bubble.fontSize,
                        direction = bubble.direction,
                        angle = bubble.angle,
                        centerX = bubble.centerX,
                        centerY = bubble.centerY,
                        isInMemoryCache = false,
                        fromCache = true,
                        originalGeometry = bubble.originalGeometry,
                        balloonRect = bubble.balloonRect,
                    )
                    cache.remove(fuzzy)
                    cache.add(fuzzy.copy(translatedAt = System.currentTimeMillis()))
                } else {
                    needApiIndices += currentSlot
                    needApiBubbles += bubble
                }
            }
        }
        return TextCachePartition(slot, cachedSlots, needApiIndices, needApiBubbles)
    }

    fun recordFreshTextCache(fresh: List<TranslatedBubble>, scopeKey: String) {
        for (tb in fresh) {
            if (!tb.failed && tb.translatedText.isNotBlank()) {
                cache.add(
                    RegionCacheManager.TranslatedRegion(
                        ocrText = tb.originalText,
                        ocrTextHash = tb.originalText.hashCode(),
                        translation = tb.translatedText,
                        scopeKey = scopeKey,
                    )
                )
            }
        }
    }
}
