package com.moe.starflow.manga.config

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference

/**
 * 漫画前台单页翻译（手动 / 自动 / 截屏）的请求方式三态：
 * - [SPLIT_TWO]：一页拆两次请求，OCR 与 API 并行，首屏最快；
 * - [WHOLE_PAGE]：整页合并为 1 次请求，请求次数和 token 最省，需等整页译完才显示（配合流式输出可边吐边显）；
 * - [PER_BUBBLE]：每个气泡独立发请求，边 OCR 边并发发包并实时渲染，单句拦截互不影响，但请求最多、最耗 token。
 */
enum class MangaPageRequestMode(val prefValue: String) {
    SPLIT_TWO("split_2"),
    WHOLE_PAGE("whole_page"),
    PER_BUBBLE("per_bubble");

    companion object {
        fun fromPrefValue(raw: String?): MangaPageRequestMode? = when (raw?.trim()?.lowercase()) {
            SPLIT_TWO.prefValue -> SPLIT_TWO
            WHOLE_PAGE.prefValue -> WHOLE_PAGE
            PER_BUBBLE.prefValue -> PER_BUBBLE
            else -> null
        }
    }
}

/**
 * 多页合并请求（>1 页）失败时的自动降级策略：
 * - [OFF]：不自动降级，合并请求失败直接报错；
 * - [SINGLE_PAGE]：仅拆为单页各重试 1 次；
 * - [PER_BUBBLE]：先拆为单页，单页遇审核拦截或编号异常再拆为逐气泡各重试 1 次。
 */
enum class MangaBatchFallbackMode(val prefValue: String) {
    OFF("off"),
    SINGLE_PAGE("single_page"),
    PER_BUBBLE("per_bubble");

    companion object {
        fun fromPrefValue(raw: String?): MangaBatchFallbackMode = when (raw?.trim()?.lowercase()) {
            OFF.prefValue -> OFF
            SINGLE_PAGE.prefValue -> SINGLE_PAGE
            PER_BUBBLE.prefValue -> PER_BUBBLE
            else -> PER_BUBBLE
        }
    }
}

/**
 * 漫画翻译请求策略的单一读写入口（与阅读器面板、个性化漫画配置页共用默认 SharedPreferences）。
 */
object MangaRequestPolicy {
    const val KEY_PAGE_REQUEST_MODE = "Manga_Page_Request_Mode"
    const val KEY_LEGACY_INCREMENTAL_RENDER = "Incremental_Render"
    const val KEY_BATCH_PAGES = "Manga_Batch_Pages"
    const val KEY_BATCH_FALLBACK_MODE = "Manga_Batch_Fallback_Mode"
    const val KEY_STREAM_OUTPUT = "OpenAI_Stream_Output"

    const val MIN_BATCH_PAGES = 1
    const val MAX_BATCH_PAGES = 5
    const val DEFAULT_BATCH_PAGES = 1
    const val DEFAULT_STREAM_OUTPUT = true

    /** 跨页合并请求的单次安全软上限，避免超密多页撑爆模型输出或导致编号漂移。 */
    const val MAX_MULTI_PAGE_BUBBLES = 80
    const val MAX_MULTI_PAGE_CHARS = 3500

    fun pageRequestMode(prefs: SharedPreferences): MangaPageRequestMode {
        val explicit = MangaPageRequestMode.fromPrefValue(prefs.getString(KEY_PAGE_REQUEST_MODE, null))
        if (explicit != null) return explicit
        val legacySplit = prefs.getBoolean(KEY_LEGACY_INCREMENTAL_RENDER, true)
        return if (legacySplit) MangaPageRequestMode.SPLIT_TWO else MangaPageRequestMode.WHOLE_PAGE
    }

    fun pageRequestMode(prefs: CustomPreference): MangaPageRequestMode =
        pageRequestMode(prefs.getSharedPreferences())

    fun setPageRequestMode(prefs: SharedPreferences, mode: MangaPageRequestMode) {
        prefs.edit()
            .putString(KEY_PAGE_REQUEST_MODE, mode.prefValue)
            .putBoolean(KEY_LEGACY_INCREMENTAL_RENDER, mode == MangaPageRequestMode.SPLIT_TWO)
            .apply()
    }

    fun batchPages(prefs: SharedPreferences): Int =
        prefs.getInt(KEY_BATCH_PAGES, DEFAULT_BATCH_PAGES).coerceIn(MIN_BATCH_PAGES, MAX_BATCH_PAGES)

    fun setBatchPages(prefs: SharedPreferences, pages: Int) {
        prefs.edit()
            .putInt(KEY_BATCH_PAGES, pages.coerceIn(MIN_BATCH_PAGES, MAX_BATCH_PAGES))
            .apply()
    }

    /** 云端 OpenAI 兼容接口是否启用 SSE 流式输出（默认开启；非兼容中转站可手动关闭）。 */
    fun isStreamOutputEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_STREAM_OUTPUT, DEFAULT_STREAM_OUTPUT)

    fun isStreamOutputEnabled(context: Context): Boolean =
        isStreamOutputEnabled(PreferenceManager.getDefaultSharedPreferences(context.applicationContext))

    fun setStreamOutputEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STREAM_OUTPUT, enabled).apply()
    }

    /** 用户配置的多页合并自动降级策略（默认：先单页再逐气泡）。 */
    fun batchFallbackMode(prefs: SharedPreferences): MangaBatchFallbackMode =
        MangaBatchFallbackMode.fromPrefValue(prefs.getString(KEY_BATCH_FALLBACK_MODE, null))

    fun setBatchFallbackMode(prefs: SharedPreferences, mode: MangaBatchFallbackMode) {
        prefs.edit().putString(KEY_BATCH_FALLBACK_MODE, mode.prefValue).apply()
    }

    /**
     * 实际生效的降级策略：仅当实际合并页数 > 1 时启用用户所选降级策略；
     * 合并页数为 1（或本地模型/机翻锁定 1 页）时统一为 [MangaBatchFallbackMode.OFF]，不自动拆逐气泡。
     */
    fun effectiveBatchFallbackMode(prefs: SharedPreferences, translator: TranslationTextAPI?): MangaBatchFallbackMode {
        if (effectiveBatchPages(prefs, translator) <= MIN_BATCH_PAGES) return MangaBatchFallbackMode.OFF
        return batchFallbackMode(prefs)
    }

    /** UI 层判定「多页自动降级策略」当前是否可操作（需云端 AI 支持多页且滑块 > 1 页）。 */
    fun isBatchFallbackConfigurableFromPrefs(prefs: SharedPreferences, context: android.content.Context? = null): Boolean =
        supportsMultiPageFromPrefs(prefs, context) && batchPages(prefs) > MIN_BATCH_PAGES

    /**
     * 实际生效的多页合并页数：
     * - 仅云端 AI 批量引擎（`translator.supportsMultiPageBatch == true`）可合并 2~5 页；
     * - 本地离线模型（如 Hy-MT2）受小上下文窗口限制、纯机器翻译无编号批量能力，恒锁定为 1 页。
     */
    fun effectiveBatchPages(prefs: SharedPreferences, translator: TranslationTextAPI?): Int {
        if (translator == null || !translator.supportsMultiPageBatch) return MIN_BATCH_PAGES
        return batchPages(prefs)
    }

    /**
     * UI 层轻量判定当前选中的文本引擎是否支持多页合并（不触发引擎实例化）。
     * 与 [TranslationTextAPI.supportsMultiPageBatch] 保持同源口径：仅 OpenAI 兼容 / 自定义文本 API 支持，
     * 且当简繁离线转换表接管当前简繁语向时禁用多页合批。
     */
    fun supportsMultiPageFromPrefs(prefs: SharedPreferences, context: android.content.Context? = null): Boolean {
        if (com.moe.starflow.translate.cc.CcPack.enabled(prefs) &&
            com.moe.starflow.translate.cc.ScriptVariant.directionOf(
                prefs.getString("Source_Language", "ja"),
                prefs.getString("Target_Language", "zh"),
            ) != null &&
            (context == null || com.moe.starflow.translate.cc.CcPack.isAvailable(context))
        ) {
            return false
        }
        val textApi = prefs.getInt("Text_API", Constants.TextApi.BING.id)
        return textApi == Constants.TextApi.OPENAI.id || textApi == Constants.TextApi.CUSTOM_TEXT.id
    }

    /** UI 层判定当前是否选中了本地离线 AI 模型（如 Hy-MT2 / NLLB），用于明确区分提示文案。 */
    fun isLocalEngineFromPrefs(prefs: SharedPreferences): Boolean =
        prefs.getInt("Text_API", Constants.TextApi.BING.id) == Constants.TextApi.AI.id
}
