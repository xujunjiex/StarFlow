package com.moe.starflow.translate.cc

import android.content.Context
import android.content.SharedPreferences
import com.moe.starflow.R
import com.moe.starflow.translate.ContextAwareTranslation
import com.moe.starflow.translate.LocalHeavyAware
import com.moe.starflow.translate.TranslationRequest
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationStatusOverlay
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.TranslationConcurrency
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 简繁转换「路由器」：**按每次请求**决定走替换表还是走真正的翻译引擎。
 *
 * ## 为什么是路由器，而不是在工厂里一次性决定
 * 主页允许翻译过程中切语言（`Source_Language` / `Target_Language` 全局偏好随时会变），
 * 阅读器还会按行传不同的源语言。若在建对象时判一次，就会出现
 * 「已经切成简繁却还在调模型」「切成日语却进了转换表」这两种错误。
 *
 * ## 委托引擎**延迟创建**
 * 简繁请求永远不实例化 NLLB / LlamaCpp / 任何在线 API（本地模型几百 MB~GB，加载一次很贵）。
 * 只有真的来了非简繁请求时才调 [delegateFactory] 创建，并缓存在本实例上。
 *
 * ## 取消语义
 * 转换本身是毫秒级同步任务：这里给每次请求一个 [AtomicBoolean] 作废标记，
 * `TranslationRequest.cancel()` 只作废**这一次**转换的结果，不碰共享执行器。
 */
class ChineseConversionTranslation(
    private val context: Context,
    private val prefs: SharedPreferences,
    preloadedDelegate: TranslationTextAPI? = null,
    private val delegateFactory: () -> TranslationTextAPI?,
) : TranslationTextAPI, ContextAwareTranslation, LocalHeavyAware {

    private companion object {
        const val TAG = "CcTranslate"

        /**
         * 进程级共享执行器：转换是毫秒级任务，串行足够；刻意不随实例销毁
         * （服务重建会造新路由器，每实例一个线程会漏）。
         */
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "cc-convert").apply { isDaemon = true }
        }
    }

    private val appContext = context.applicationContext

    @Volatile
    private var delegate: TranslationTextAPI? = null

    @Volatile
    private var released = false

    private val delegateLock = Any()
    private val live = Collections.newSetFromMap(ConcurrentHashMap<AtomicBoolean, Boolean>())

    /** 委托还没创建时先攒着 [ContextAwareTranslation.updateContext]，创建后补投。 */
    @Volatile
    private var pendingContext: Triple<List<Pair<String, String>>, Boolean, Int>? = null

    init {
        // 工厂在「当前语向不是简繁」时会预建委托，保持原有「建对象即建引擎」的语义
        delegate = preloadedDelegate
        // 当前语向就是简繁：在后台把 8 张表解析好，别等用户第一次点翻译时现读 1.2 MB
        if (prefsPairIsConvertible() && convertibleNow()) {
            executor.execute { ChineseScriptConverter.warmUp(appContext) }
        }
    }

    // ───────────────────────── 判定 ─────────────────────────

    fun enabled(): Boolean = CcPack.enabled(prefs)

    /** 当前全局偏好语向是否「简 ⇄ 繁」（不看是否已下载）。 */
    private fun prefsPairIsConvertible(): Boolean =
        ScriptVariant.directionOf(
            prefs.getString("Source_Language", "ja"),
            prefs.getString("Target_Language", "zh"),
        ) != null

    /** 此刻能否真的用表转换：开关开 + 已下载 + 表可读。 */
    fun convertibleNow(): Boolean = enabled() && ChineseScriptConverter.isAvailable(appContext)

    /** 给定本次请求语向，是否会命中本地简繁转换表。 */
    private fun isConvertiblePairNow(sourceLanguage: String, targetLanguage: String): Boolean =
        ScriptVariant.directionOf(sourceLanguage, targetLanguage) != null && convertibleNow()

    private fun delegateSupportsNumberedBatch(): Boolean {
        delegate?.let { return it.supportsNumberedBatch }
        val textApi = prefs.getInt("Text_API", com.moe.starflow.utils.Constants.TextApi.BING.id)
        return when (textApi) {
            com.moe.starflow.utils.Constants.TextApi.OPENAI.id,
            com.moe.starflow.utils.Constants.TextApi.CUSTOM_TEXT.id -> true
            com.moe.starflow.utils.Constants.TextApi.AI.id ->
                prefs.getInt("Text_AI", com.moe.starflow.utils.Constants.TextAI.NLLB.id) ==
                    com.moe.starflow.utils.Constants.TextAI.HYMT2.id
            else -> false
        }
    }

    private fun delegatePrefersSingleBatchStreaming(): Boolean {
        delegate?.let { return it.prefersSingleBatchStreaming }
        return prefs.getInt("Text_API", com.moe.starflow.utils.Constants.TextApi.BING.id) ==
            com.moe.starflow.utils.Constants.TextApi.AI.id &&
            prefs.getInt("Text_AI", com.moe.starflow.utils.Constants.TextAI.NLLB.id) ==
            com.moe.starflow.utils.Constants.TextAI.HYMT2.id
    }

    private fun delegateSupportsMultiPageBatch(): Boolean {
        delegate?.let { return it.supportsMultiPageBatch }
        val textApi = prefs.getInt("Text_API", com.moe.starflow.utils.Constants.TextApi.BING.id)
        return textApi == com.moe.starflow.utils.Constants.TextApi.OPENAI.id ||
            textApi == com.moe.starflow.utils.Constants.TextApi.CUSTOM_TEXT.id
    }

    // ───────────────────────── TranslationTextAPI ─────────────────────────

    override val modelName: String
        get() = if (prefsPairIsConvertible() && convertibleNow()) {
            appContext.getString(R.string.cc_pack_name)
        } else {
            delegate?.modelName ?: ""
        }

    override val supportsNumberedBatch: Boolean
        get() = if (prefsPairIsConvertible() && convertibleNow()) false else delegateSupportsNumberedBatch()

    override val prefersSingleBatchStreaming: Boolean
        get() = if (prefsPairIsConvertible() && convertibleNow()) false else delegatePrefersSingleBatchStreaming()

    override val supportsMultiPageBatch: Boolean
        get() = if (prefsPairIsConvertible() && convertibleNow()) false else delegateSupportsMultiPageBatch()

    override fun supportsNumberedBatchFor(sourceLanguage: String, targetLanguage: String): Boolean {
        if (isConvertiblePairNow(sourceLanguage, targetLanguage)) return false
        return delegate?.supportsNumberedBatchFor(sourceLanguage, targetLanguage) ?: delegateSupportsNumberedBatch()
    }

    override fun prefersSingleBatchStreamingFor(sourceLanguage: String, targetLanguage: String): Boolean {
        if (isConvertiblePairNow(sourceLanguage, targetLanguage)) return false
        return delegate?.prefersSingleBatchStreamingFor(sourceLanguage, targetLanguage) ?: delegatePrefersSingleBatchStreaming()
    }

    override fun supportsMultiPageBatchFor(sourceLanguage: String, targetLanguage: String): Boolean {
        if (isConvertiblePairNow(sourceLanguage, targetLanguage)) return false
        return delegate?.supportsMultiPageBatchFor(sourceLanguage, targetLanguage) ?: delegateSupportsMultiPageBatch()
    }

    override val effectiveEngineName: String
        get() = if (prefsPairIsConvertible() && convertibleNow()) {
            "ChineseConversion"
        } else {
            delegate?.effectiveEngineName ?: javaClass.simpleName
        }

    override val contextLockTarget: Any
        get() = delegate?.contextLockTarget ?: this

    override fun getTranslation(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        callback: (TranslationResult) -> Unit,
    ) {
        startTranslation(text, sourceLanguage, targetLanguage, callback = callback)
    }

    override fun getTranslationStreaming(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        onPhase: (String) -> Unit,
        onPartial: (String) -> Unit,
        callback: (TranslationResult) -> Unit,
    ) {
        startTranslation(text, sourceLanguage, targetLanguage, onPhase, onPartial, callback)
    }

    override fun startTranslation(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        onPhase: (String) -> Unit,
        onPartial: (String) -> Unit,
        callback: (TranslationResult) -> Unit,
    ): TranslationRequest {
        val direction = ScriptVariant.directionOf(sourceLanguage, targetLanguage)
        if (direction != null && enabled()) {
            if (convertibleNow()) {
                return convertAsync(text, sourceLanguage, targetLanguage, onPhase, onPartial, callback)
            }
            // 语向是简繁但表没下载：提示一次，然后照常回退翻译模型（不打断用户）
            ChineseConversionHint.showOnce(appContext, prefs)
        }
        val engine = delegateOrCreate() ?: run {
            callback(
                TranslationResult.Error(
                    IllegalStateException(appContext.getString(R.string.cc_engine_missing))
                )
            )
            return TranslationRequest {}
        }
        return engine.startTranslation(text, sourceLanguage, targetLanguage, onPhase, onPartial, callback)
    }

    override fun cancelTranslation() {
        live.forEach { it.set(true) }
        delegate?.cancelTranslation()
    }

    override val isReleased: Boolean
        get() = released

    override fun release() {
        released = true
        live.forEach { it.set(true) }
        synchronized(delegateLock) {
            delegate?.release()
            delegate = null
        }
    }

    // ───────────────────────── 上下文 ─────────────────────────

    override fun updateContext(history: List<Pair<String, String>>, enabled: Boolean, budgetTokens: Int) {
        val copied = history.toList()
        pendingContext = Triple(copied, enabled, budgetTokens)
        (delegate as? ContextAwareTranslation)?.updateContext(copied, enabled, budgetTokens)
    }

    // ───────────────────────── 本地重计算语义 ─────────────────────────

    /**
     * 简繁转换**不是**本地重计算引擎（毫秒级、不抢 CPU），不该占
     * `LocalTranslationCoordinator`（否则正在超分时会提示「等待其他翻译」）。
     * 只有「当前要委托给本地模型」时才如实上报。
     */
    override fun isLocalHeavyNow(): Boolean =
        !(prefsPairIsConvertible() && convertibleNow()) && TranslationConcurrency.isLocalEngine(prefs)

    // ───────────────────────── 内部 ─────────────────────────

    private fun convertAsync(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        onPhase: (String) -> Unit,
        onPartial: (String) -> Unit,
        callback: (TranslationResult) -> Unit,
    ): TranslationRequest {
        val cancelled = AtomicBoolean(false)
        val fallbackRef = AtomicReference<TranslationRequest?>()
        live.add(cancelled)
        onPhase("generate")
        executor.execute {
            var converted: String? = null
            try {
                converted = ChineseScriptConverter.convert(
                    context = appContext,
                    text = text,
                    source = sourceLanguage,
                    target = targetLanguage,
                    twWording = ChineseScriptConverter.twWordingEnabled(prefs),
                )
            } catch (t: Throwable) {
                LogCollector.w(TAG, "转换异常: ${t.javaClass.simpleName} ${t.message}")
            } finally {
                live.remove(cancelled)
            }
            if (cancelled.get()) {
                LogCollector.d(TAG, "转换结果已取消，丢弃")
                return@execute
            }
            if (converted != null) {
                callback(TranslationResult.Success(converted))
                return@execute
            }
            // 词典转换失败（如文件在校验后被删/损坏）：回退到委托翻译模型，不直接中断用户
            val engine = delegateOrCreate()
            if (engine != null) {
                LogCollector.w(TAG, "本地简繁替换失败，回退委托引擎")
                val req = engine.startTranslation(
                    text, sourceLanguage, targetLanguage, onPhase, onPartial, callback,
                )
                fallbackRef.set(req)
                if (cancelled.get()) {
                    fallbackRef.getAndSet(null)?.cancel()
                }
            } else {
                callback(
                    TranslationResult.Error(
                        IllegalStateException(appContext.getString(R.string.cc_convert_failed))
                    )
                )
            }
        }
        return TranslationRequest {
            cancelled.set(true)
            live.remove(cancelled)
            fallbackRef.getAndSet(null)?.cancel()
        }
    }

    private fun delegateOrCreate(): TranslationTextAPI? {
        if (released) return null
        delegate?.let { if (!it.isReleased) return it }
        synchronized(delegateLock) {
            delegate?.let { if (!it.isReleased) return it }
            delegate = null
            if (released) return null
            val created = try {
                delegateFactory()
            } catch (t: Throwable) {
                LogCollector.e(TAG, "委托引擎创建失败: ${t.javaClass.simpleName} ${t.message}")
                null
            } ?: return null
            pendingContext?.let { (history, enabled, budget) ->
                (created as? ContextAwareTranslation)?.updateContext(history, enabled, budget)
            }
            delegate = created
            return created
        }
    }
}

/** 「简繁转换表还没下载」的**一次性**提示（不打断翻译，只是告诉用户去下载）。 */
internal object ChineseConversionHint {

    private const val KEY_SHOWN = "cc_need_download_hint_shown"
    private const val TAG = "CcTranslate"

    fun showOnce(context: Context, prefs: SharedPreferences) {
        val shown = runCatching { prefs.getBoolean(KEY_SHOWN, false) }.getOrDefault(true)
        if (shown) return
        runCatching { prefs.edit().putBoolean(KEY_SHOWN, true).apply() }
        val text = context.getString(R.string.cc_need_download_hint)
        LogCollector.i(TAG, "本地简繁替换表未下载，已回退翻译模型并提示用户")
        runCatching {
            if (TranslationStatusOverlay.canDraw(context)) {
                TranslationStatusOverlay.getInstance(context).showSticky(text)
            }
        }
    }
}
