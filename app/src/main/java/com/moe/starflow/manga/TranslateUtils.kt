package com.moe.starflow.manga
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*
import com.moe.starflow.manga.state.*
import com.moe.starflow.manga.render.*
import com.moe.starflow.manga.merge.*

import android.content.Context
import com.moe.starflow.R
import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.types.*
import com.moe.starflow.manga.config.*
import android.graphics.Color
import com.moe.starflow.translate.TranslationOutputSanitizer
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.TranslationAwaiter
import com.moe.starflow.utils.LocalTranslationCoordinator
import com.moe.starflow.utils.ContextBudget
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import com.moe.starflow.translate.isLocalHeavyEngine
import java.util.LinkedList
import kotlin.math.abs

/**
 * 漫画翻译工具类，从 MangaFloatingService 抽取的静态翻译方法。
 * 所有方法均为纯函数，不依赖 Service 实例。
 */
object TranslateUtils {

    private const val TAG = "TranslateUtils"

    /** 由 StarFlowApplication.onCreate 注入（对齐 LogCollector.init），用于本地化错误消息。纯 object 无构造 Context。 */
    private var appContext: Context? = null
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    // 带编号翻译结果的行匹配：`[N] 文本`（N 可为任意数字，前缀 [N]、N.、N、 也兼容）。两个解析器共用，避免行为漂移。
    private val NUMBERED_TRANSLATION_REGEX = Regex("""\[(\d+)]\s*([\s\S]*?)(?=\[\d+]|$)""")

    /**
     * 降级按行拆时用的行首编号前缀（`[N]` / `[N` / `N.` / `N、`）。
     *
     * ⚠️ **不要写回 `^\[?\d+]?[.、\s]*`**：`\[?` 与 `]?` 各自独立可选，合起来就能匹配
     * 「一个裸数字开头的行」，于是把正文里的数字整行吃掉 —— 页码气泡（OCR 出 `330`）恰好是
     * 每批的第 1 条时，这一行被丢掉 → 结果少一条 → 补齐空串 → **整批译文前移一位、末条空白**。
     * 2026-09-25 用户日志实测：火山(standard)/DeepSeek(prefix) 三家同一页稳定复现，
     * 智谱(json，按数组下标) 不受影响。裸数字行必须原样保留。
     */
    private val LINE_MARKER_PREFIX = Regex("""^(?:\[\d+]?|【\d+】|［\d+］|\d+[.、])\s*""")

    // 批量翻译超时策略：
    //  - 网络 API：请求发出起 35s 内必须返回（无响应即超时），12s 无返回时主动发慢响应状态提示
    //  - 本地引擎（Hy-MT2）：不设总时长，改为「30s 无任何新输出」的卡死看门狗
    private const val API_TIMEOUT_MS = 35_000L
    private const val API_SLOW_NOTICE_MS = 12_000L
    private const val LOCAL_STALL_TIMEOUT_MS = 30_000L
    private val NOOP_PARTIAL_BUBBLES: (List<TranslatedBubble>) -> Unit = {}

    private fun formatApiSlowMessage(elapsedSec: Long): String =
        appContext?.getString(R.string.translate_waiting_api_slow, elapsedSec.toInt())
            ?: "Waiting for API response (${elapsedSec}s)..."

    private fun formatApiTimeoutMessage(timeoutMs: Long): String =
        appContext?.getString(R.string.translate_error_api_timeout, (timeoutMs / 1000).toInt())
            ?: "Translation timeout (${timeoutMs / 1000}s)"

    // ========== 对外入口 ==========

    /** 单次气泡翻译中被接口拒绝或报错跳过的统计（不中断其余成功气泡的渲染，同时保留失败气泡几何与原文供增量补翻）。 */
    data class PartialFailureInfo(
        val failedCount: Int,
        val sampleError: String? = null,
        val failedBubbles: List<TranslatedBubble> = emptyList(),
    )

    /**
     * 流式/分批请求中途报错（如 SSE 断流或中段审核拦截）时抛出的带抢救载荷异常：
     * 继承自 `IOException`，未显式捕获它的调用方行为不变；管线捕获它后可完整落库已翻出气泡与失败气泡坐标。
     */
    class PartialTranslationException(
        val succeededBubbles: List<TranslatedBubble>,
        val failedBubbles: List<TranslatedBubble>,
        val sampleError: String,
        cause: Throwable? = null,
    ) : java.io.IOException(sampleError, cause)

    /** 将底层异常文本归纳为面向用户的简短失败原因，避免浮层直接吐出整段 JSON/URL。 */
    fun summarizeFailureReason(context: Context, sampleError: String?): String {
        val msg = sampleError?.lowercase().orEmpty()
        return when {
            msg.contains("inappropriate content") ||
                msg.contains("content_filter") ||
                msg.contains("data_inspection_failed") ||
                msg.contains("content management policy") ||
                msg.contains("safety") ||
                msg.contains("审核") ||
                msg.contains("敏感") ->
                context.getString(R.string.translate_failure_reason_filtered)
            msg.contains("429") ||
                msg.contains("rate limit") ||
                msg.contains("too many requests") ||
                msg.contains("quota") ||
                msg.contains("限流") ||
                msg.contains("配额") ->
                context.getString(R.string.translate_failure_reason_rate_limit)
            msg.contains("timeout") ||
                msg.contains("timed out") ||
                msg.contains("超时") ->
                context.getString(R.string.translate_failure_reason_timeout)
            else ->
                context.getString(R.string.translate_failure_reason_api_error)
        }
    }

    /** 构造「部分气泡失败」的完成提示文案。 */
    fun formatPartialFailureNotice(context: Context, failedCount: Int, sampleError: String?): String =
        context.getString(
            R.string.translate_partial_failed,
            failedCount,
            summarizeFailureReason(context, sampleError),
        )

    /** 构造降级/熔断状态栏提示文案（仅增量与整章批量使用）。 */
    fun formatDegradeToSinglePageNotice(context: Context?, pageCount: Int, sampleError: String?): String {
        val ctx = context ?: appContext
        return if (ctx != null) {
            ctx.getString(R.string.translate_degrade_to_single_page, pageCount, summarizeFailureReason(ctx, sampleError))
        } else {
            "多页合并(${pageCount}页)失败，已拆分为单页重试"
        }
    }

    fun formatDegradeToPerBubbleNotice(context: Context?, displayPage: Int, sampleError: String?): String {
        val ctx = context ?: appContext
        return if (ctx != null) {
            ctx.getString(R.string.translate_degrade_to_per_bubble, displayPage, summarizeFailureReason(ctx, sampleError))
        } else {
            "P$displayPage 请求受限，已拆分为逐气泡重试"
        }
    }

    fun formatCircuitBreakerNotice(context: Context?, sampleError: String?): String {
        val ctx = context ?: appContext
        return if (ctx != null) {
            ctx.getString(R.string.translate_circuit_breaker_tripped, summarizeFailureReason(ctx, sampleError))
        } else {
            "连续多次请求失败/超时，已中断重试"
        }
    }

    /** 跨页合并请求的单页输入与单页产出（供增量与整章批量复用）。 */
    data class PageBubbleInput(
        val pageIndex: Int,
        val bubbles: List<BubbleRegion>,
        /** 面向用户的 1-based 章内页码（用于状态栏降级提示；默认退回 pageIndex + 1）。 */
        val displayPageNumber: Int = pageIndex + 1,
    )

    data class PageBatchOutcome(
        val pageIndex: Int,
        val translated: List<TranslatedBubble>,
        val partialFailure: PartialFailureInfo? = null,
        val error: Throwable? = null,
    )

    /**
     * 翻译全部气泡。按 [requestMode] 与引擎能力 [TranslationTextAPI.supportsNumberedBatch] 决定走批量或逐气泡。
     * 前台手动/自动/截屏严格按所选模式执行，不做隐式拆批降级；[MangaPageRequestMode.PER_BUBBLE] 下每完成 1 个气泡即回调 [onPartialBubbles] 实时渲染。
     */
    suspend fun translateBubbles(
        translator: TranslationTextAPI,
        bubbles: List<BubbleRegion>,
        sourceLang: String,
        targetLang: String,
        prefs: CustomPreference,
        contextHistory: LinkedList<Pair<String, String>> = LinkedList(),
        forceContext: Boolean = false,
        onPhase: (String) -> Unit = {},
        onPartialBubbles: (List<TranslatedBubble>) -> Unit = NOOP_PARTIAL_BUBBLES,
        /** 用户停止翻译的检测回调：返回 true 时立即解除等待并中止翻译（修复网络 API cancel 后回调永不触发导致卡死） */
        isCancelled: (() -> Boolean)? = null,
        /** 部分气泡单条失败/被接口拦截时的回调（整批全失败仍直接抛异常）。 */
        onPartialFailure: (PartialFailureInfo) -> Unit = {},
        /** 单页请求方式（默认从 prefs 读取）。 */
        requestMode: MangaPageRequestMode = MangaRequestPolicy.pageRequestMode(prefs),
        /** 可选熔断器（仅增量与整章批量降级路径传入）。 */
        circuitBreaker: TranslationCircuitBreaker? = null,
    ): List<TranslatedBubble> {
        val local = translator.isLocalHeavyEngine()
        val lease = if (local) LocalTranslationCoordinator.acquire(isCancelled) else null
        try {
            LogCollector.d(
                TAG,
                "translateBubbles: ${bubbles.size} bubbles, translator=${translator.effectiveEngineName}, " +
                    "mode=$requestMode, numberedBatch=${translator.supportsNumberedBatch}"
            )

            // 准备气泡数据：清理文本，过滤空的，分离「不需要翻译」的气泡（纯符号 / 纯数字页码）
            val preparedBubbles = mutableListOf<Pair<BubbleRegion, String>>()
            val passthroughBubbles = mutableListOf<TranslatedBubble>()

            for (bubble in bubbles) {
                val cleaned = bubble.texts.map { cleanOcrText(it) }.filter { it.isNotBlank() }
                if (cleaned.isEmpty()) continue
                val combinedText = cleaned.joinToString("")

                // 纯符号与纯数字（页码 "330"）都原文回填、**不进翻译批次**：
                // 页码本身翻不出内容，却要占掉批量编号里的一位 —— 而模型把它原样返回成"纯数字行"时，
                // 正是 2026-09-25 那批「整批译文前移一位 + 末条空白」的触发源。从源头掐掉最稳。
                val reason = when {
                    isSymbolOnlyText(combinedText) -> "symbol-only"
                    isNumericOnlyText(combinedText) -> "numeric"
                    else -> null
                }
                if (reason != null) {
                    LogCollector.d(TAG, "translateBubbles: skipping $reason: '$combinedText'")
                    passthroughBubbles.add(TranslatedBubble(
                        rect = bubble.rect,
                        originalText = combinedText,
                        translatedText = combinedText,
                        backgroundColor = Color.TRANSPARENT,
                        fontSize = bubble.fontSize,
                        direction = bubble.direction,
                        angle = bubble.angle,
                        centerX = bubble.centerX,
                        centerY = bubble.centerY,
                        originalGeometry = bubble.originalGeometry, balloonRect = bubble.balloonRect
                    ))
                } else {
                    preparedBubbles.add(bubble to combinedText)
                }
            }
            if (preparedBubbles.isEmpty()) return passthroughBubbles

            // 禁止裸写 `is OpenAITranslation` / `is LlamaCppTranslation`：必须读取按实际语向判定的接口能力，
            // 避免被 ChineseConversionTranslation 等包装器遮蔽而退化成逐气泡单发请求。
            val supportsBatch = translator.supportsNumberedBatchFor(sourceLang, targetLang)
            val prefersSingleStreaming = translator.prefersSingleBatchStreamingFor(sourceLang, targetLang)
            val useBatch = requestMode != MangaPageRequestMode.PER_BUBBLE &&
                supportsBatch &&
                (preparedBubbles.size > 1 || prefersSingleStreaming || forceContext)

            val translatedResults = if (useBatch) {
                if (requestMode == MangaPageRequestMode.SPLIT_TWO &&
                    !prefersSingleStreaming &&
                    preparedBubbles.size >= 2
                ) {
                    // 未走 OCR 分批管线（如 MLKit 或 <=3 气泡）时的分两次请求：
                    // 跟随全局 AI 上下文开关（本地重计算引擎强制串行）：开上下文时串行传递页内上下文，关上下文时两批并发飞行。
                    val mid = (preparedBubbles.size + 1) / 2
                    val firstHalf = preparedBubbles.subList(0, mid)
                    val secondHalf = preparedBubbles.subList(mid, preparedBubbles.size)
                    val splitWithContext = forceContext || prefs.getBoolean("game_context_enabled", false) || local
                    fun pairsToFailed(pairs: List<Pair<BubbleRegion, String>>): List<TranslatedBubble> =
                        pairs.map { (b, orig) ->
                            TranslatedBubble(
                                b.rect, orig, "", Color.TRANSPARENT, b.fontSize, b.direction,
                                b.angle, b.centerX, b.centerY,
                                originalGeometry = b.originalGeometry, balloonRect = b.balloonRect,
                                failed = true,
                            )
                        }
                    if (splitWithContext) {
                        val splitContext = LinkedList<Pair<String, String>>()
                        val firstPartialCb: (List<TranslatedBubble>) -> Unit =
                            if (onPartialBubbles === NOOP_PARTIAL_BUBBLES) NOOP_PARTIAL_BUBBLES
                            else { partial -> if (partial.isNotEmpty()) onPartialBubbles(passthroughBubbles + partial) }
                        var firstErr: Exception? = null
                        var firstFailed: List<TranslatedBubble> = emptyList()
                        val firstResults = try {
                            translateBubblesBatch(
                                translator = translator,
                                bubbles = firstHalf,
                                sourceLang = sourceLang,
                                targetLang = targetLang,
                                prefs = prefs,
                                contextHistory = splitContext,
                                forceContext = true,
                                onPhase = onPhase,
                                onPartialBubbles = firstPartialCb,
                                isCancelled = isCancelled,
                            )
                        } catch (e: TranslationCancelledException) {
                            throw e
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: PartialTranslationException) {
                            firstErr = e
                            firstFailed = e.failedBubbles
                            e.succeededBubbles
                        } catch (e: Exception) {
                            firstErr = e
                            firstFailed = pairsToFailed(firstHalf)
                            emptyList()
                        }
                        if (firstResults.isNotEmpty() && onPartialBubbles !== NOOP_PARTIAL_BUBBLES) {
                            onPartialBubbles(passthroughBubbles + firstResults)
                        }
                        if (isCancelled?.invoke() == true) throw TranslationCancelledException()
                        val secondPartialCb: (List<TranslatedBubble>) -> Unit =
                            if (onPartialBubbles === NOOP_PARTIAL_BUBBLES) NOOP_PARTIAL_BUBBLES
                            else { partial -> if (partial.isNotEmpty()) onPartialBubbles(passthroughBubbles + firstResults + partial) }
                        var secondErr: Exception? = null
                        var secondFailed: List<TranslatedBubble> = emptyList()
                        val secondResults = try {
                            translateBubblesBatch(
                                translator = translator,
                                bubbles = secondHalf,
                                sourceLang = sourceLang,
                                targetLang = targetLang,
                                prefs = prefs,
                                contextHistory = splitContext,
                                forceContext = true,
                                onPhase = onPhase,
                                onPartialBubbles = secondPartialCb,
                                isCancelled = isCancelled,
                            )
                        } catch (e: TranslationCancelledException) {
                            throw e
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: PartialTranslationException) {
                            secondErr = e
                            secondFailed = e.failedBubbles
                            e.succeededBubbles
                        } catch (e: Exception) {
                            secondErr = e
                            secondFailed = pairsToFailed(secondHalf)
                            emptyList()
                        }
                        val allFailed = firstFailed + secondFailed
                        if (allFailed.isNotEmpty()) {
                            val err = firstErr ?: secondErr!!
                            throw PartialTranslationException(
                                succeededBubbles = passthroughBubbles + firstResults + secondResults,
                                failedBubbles = allFailed,
                                sampleError = err.message ?: err.javaClass.simpleName,
                                cause = err,
                            )
                        }
                        firstResults + secondResults
                    } else {
                        coroutineScope {
                            val emitLock = Any()
                            var firstBuf: List<TranslatedBubble> = emptyList()
                            var secondBuf: List<TranslatedBubble> = emptyList()
                            fun emitCombined() {
                                if (onPartialBubbles === NOOP_PARTIAL_BUBBLES) return
                                val merged = synchronized(emitLock) { passthroughBubbles + firstBuf + secondBuf }
                                if (merged.isNotEmpty() && isCancelled?.invoke() != true) {
                                    onPartialBubbles(merged)
                                }
                            }
                            data class HalfOutcome(
                                val ok: List<TranslatedBubble>,
                                val failed: List<TranslatedBubble>,
                                val error: Exception?,
                            )
                            val d1 = async(Dispatchers.IO) {
                                try {
                                    val res = translateBubblesBatch(
                                        translator = translator,
                                        bubbles = firstHalf,
                                        sourceLang = sourceLang,
                                        targetLang = targetLang,
                                        prefs = prefs,
                                        forceContext = false,
                                        onPhase = onPhase,
                                        onPartialBubbles = if (onPartialBubbles === NOOP_PARTIAL_BUBBLES) NOOP_PARTIAL_BUBBLES else { p ->
                                            synchronized(emitLock) { firstBuf = p }
                                            emitCombined()
                                        },
                                        isCancelled = isCancelled,
                                    )
                                    synchronized(emitLock) { firstBuf = res }
                                    emitCombined()
                                    HalfOutcome(res, emptyList(), null)
                                } catch (e: TranslationCancelledException) {
                                    throw e
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: PartialTranslationException) {
                                    HalfOutcome(e.succeededBubbles, e.failedBubbles, e)
                                } catch (e: Exception) {
                                    HalfOutcome(emptyList(), pairsToFailed(firstHalf), e)
                                }
                            }
                            val d2 = async(Dispatchers.IO) {
                                try {
                                    val res = translateBubblesBatch(
                                        translator = translator,
                                        bubbles = secondHalf,
                                        sourceLang = sourceLang,
                                        targetLang = targetLang,
                                        prefs = prefs,
                                        forceContext = false,
                                        onPhase = onPhase,
                                        onPartialBubbles = if (onPartialBubbles === NOOP_PARTIAL_BUBBLES) NOOP_PARTIAL_BUBBLES else { p ->
                                            synchronized(emitLock) { secondBuf = p }
                                            emitCombined()
                                        },
                                        isCancelled = isCancelled,
                                    )
                                    synchronized(emitLock) { secondBuf = res }
                                    emitCombined()
                                    HalfOutcome(res, emptyList(), null)
                                } catch (e: TranslationCancelledException) {
                                    throw e
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: PartialTranslationException) {
                                    HalfOutcome(e.succeededBubbles, e.failedBubbles, e)
                                } catch (e: Exception) {
                                    HalfOutcome(emptyList(), pairsToFailed(secondHalf), e)
                                }
                            }
                            val h1 = d1.await()
                            val h2 = d2.await()
                            val allFailed = h1.failed + h2.failed
                            if (allFailed.isNotEmpty()) {
                                val err = h1.error ?: h2.error!!
                                throw PartialTranslationException(
                                    succeededBubbles = passthroughBubbles + h1.ok + h2.ok,
                                    failedBubbles = allFailed,
                                    sampleError = err.message ?: err.javaClass.simpleName,
                                    cause = err,
                                )
                            }
                            h1.ok + h2.ok
                        }
                    }
                } else {
                    // 本地流式引擎（Hy-MT2）即使只有 1 个气泡也走批量+流式路径，享受 30s 无输出卡死看门狗
                    val singlePartialCb: (List<TranslatedBubble>) -> Unit =
                        if (onPartialBubbles === NOOP_PARTIAL_BUBBLES) NOOP_PARTIAL_BUBBLES
                        else { partial -> if (partial.isNotEmpty()) onPartialBubbles(passthroughBubbles + partial) }
                    try {
                        translateBubblesBatch(
                            translator = translator,
                            bubbles = preparedBubbles,
                            sourceLang = sourceLang,
                            targetLang = targetLang,
                            prefs = prefs,
                            contextHistory = contextHistory,
                            forceContext = forceContext,
                            onPhase = onPhase,
                            onPartialBubbles = singlePartialCb,
                            isCancelled = isCancelled,
                        )
                    } catch (e: PartialTranslationException) {
                        if (passthroughBubbles.isNotEmpty()) {
                            throw PartialTranslationException(
                                succeededBubbles = passthroughBubbles + e.succeededBubbles,
                                failedBubbles = e.failedBubbles,
                                sampleError = e.sampleError,
                                cause = e.cause,
                            )
                        }
                        throw e
                    }
                }
            } else {
                translateBubblesSequential(
                    translator = translator,
                    bubbles = preparedBubbles,
                    sourceLang = sourceLang,
                    targetLang = targetLang,
                    isCancelled = isCancelled,
                    onPartialBubbles = { partial ->
                        if (partial.isNotEmpty()) onPartialBubbles(passthroughBubbles + partial)
                    },
                    onPartialFailure = onPartialFailure,
                    circuitBreaker = circuitBreaker,
                    onPhase = onPhase,
                )
            }

            // 译文后处理：只做**点串归一化**（`.\n.\n.` → `...`，硬保证；顺序路径的译文没走
            // parseNumberedTranslations，所以这里兜一次，幂等）。
            // ⚠️ 用户「译文替换表」**不在这里**：它在渲染时套用（OverlayRenderer）—— 译文只存文本、
            // overlay 后期才画，所以改规则只需重新渲染，不必重翻 API。
            //
            // ⚠️ **空译文绝不能进结果**：解析错位、模型漏给、机器翻译返回空串都会产出 `""`，
            // 渲染出来就是「识别到了但没翻」（用户看到的空白格）。回退原文至少让用户看见"这句没翻"，
            // 而不是一片空白；调用方（管道/阅读器）也据此把这条当作"没译出来"。
            val blankCount = (passthroughBubbles + translatedResults).count { it.translatedText.isBlank() }
            if (blankCount > 0) {
                LogCollector.w(TAG, "translateBubbles: $blankCount/${preparedBubbles.size} 条译文为空，已回退原文")
            }
            return (passthroughBubbles + translatedResults).map { bubble ->
                val normalized = TranslationTextRules.normalizeEllipsis(bubble.translatedText)
                val out = normalized.ifBlank { bubble.originalText }
                if (out == bubble.translatedText) bubble else bubble.copy(translatedText = out)
            }
        } finally { lease?.close() }
    }

    // ========== AI 批量翻译 ==========

    /**
     * AI 翻译：所有气泡合并为一次请求，用编号分隔
     */
    private suspend fun translateBubblesBatch(
        translator: TranslationTextAPI,
        bubbles: List<Pair<BubbleRegion, String>>,
        sourceLang: String,
        targetLang: String,
        prefs: CustomPreference,
        contextHistory: LinkedList<Pair<String, String>> = LinkedList(),
        forceContext: Boolean = false,
        onPhase: (String) -> Unit = {},
        onPartialBubbles: (List<TranslatedBubble>) -> Unit = NOOP_PARTIAL_BUBBLES,
        isCancelled: (() -> Boolean)? = null,
        allowAmbiguousAutoRetry: Boolean = true,
    ): List<TranslatedBubble> = withContext(Dispatchers.IO) {
        if (isCancelled?.invoke() == true) throw TranslationCancelledException()
        LogCollector.v(TAG, "translateBubblesBatch: ${bubbles.size} bubbles, forceContext=$forceContext")

        // 构建带编号的文本
        val numberedText = bubbles.mapIndexed { index, (_, text) ->
            "[${index + 1}] $text"
        }.joinToString("\n")


        // 分批渲染强制开启上下文（仅批次间传递）；正常漫画翻译不使用上下文
        val currentContextEnabled = forceContext
        // 上下文预算（token，不再是轮数）：网络 API 用设置值；本地 LlamaCpp 不受它影响
        val currentContextBudget = ContextBudget.budgetOf(prefs)

        val contextSnapshot = synchronized(contextHistory) { contextHistory.toList() }

        var lastRenderedBubbles = emptyList<TranslatedBubble>()
        var lastPartialRenderNs = 0L
        val lastPartialByNumber = java.util.concurrent.atomic.AtomicReference<Map<Int, String>>(emptyMap())
        val originalTexts = bubbles.map { it.second }
        val onPartialCallback: (String) -> Unit = { partialText ->
            val parsedPairs = parseNumberedTranslationsPartial(partialText, bubbles.size, originalTexts)
            if (parsedPairs.isNotEmpty()) {
                val map = LinkedHashMap<Int, String>(parsedPairs.size)
                for ((num, trans) in parsedPairs) map[num] = trans
                val prev = lastPartialByNumber.get()
                if (map.size >= prev.size) {
                    lastPartialByNumber.set(map)
                }
            }
            if (onPartialBubbles !== NOOP_PARTIAL_BUBBLES) {
                val partialBubbles = parsedPairs.mapNotNull { (number, translated) ->
                    val (bubble, originalText) = bubbles.getOrNull(number - 1) ?: return@mapNotNull null
                    TranslatedBubble(bubble.rect, originalText, translated, Color.TRANSPARENT,
                        bubble.fontSize, bubble.direction, bubble.angle, bubble.centerX, bubble.centerY,
                        originalGeometry = bubble.originalGeometry, balloonRect = bubble.balloonRect)
                }
                val now = System.nanoTime()
                if (partialBubbles.isNotEmpty() && partialBubbles != lastRenderedBubbles &&
                    (partialBubbles.size > lastRenderedBubbles.size || now - lastPartialRenderNs >= 250_000_000L)) {
                    lastRenderedBubbles = partialBubbles
                    lastPartialRenderNs = now
                    onPartialBubbles(partialBubbles)
                }
            }
        }
        val response = TranslationAwaiter.await(
            translator, numberedText, sourceLang, targetLang,
            onPhase = onPhase,
            onPartial = onPartialCallback,
            isCancelled = isCancelled,
            timeoutMs = API_TIMEOUT_MS,
            stallMs = LOCAL_STALL_TIMEOUT_MS,
            stallMessage = appContext?.getString(R.string.error_local_engine_stall, (LOCAL_STALL_TIMEOUT_MS / 1000).toInt())
                ?: "Local engine not responding",
            slowNoticeMs = API_SLOW_NOTICE_MS,
            onSlow = { sec -> onPhase(formatApiSlowMessage(sec)) },
            timeoutMessage = formatApiTimeoutMessage(API_TIMEOUT_MS),
            // 更新 AI 上下文与启动请求原子执行，避免多章/前台并发请求共享同一翻译器实例时互相覆写上下文
            beforeStart = {
                ContextBudget.applyTo(translator, contextSnapshot, currentContextEnabled, prefs)
            },
        )
        val resultText = when (response) {
            is TranslationResult.Success -> response.translatedText
            is TranslationResult.Error -> {
                val salvaged = lastPartialByNumber.get()
                val errMsg = response.error.message ?: response.error.javaClass.simpleName
                if (bubbles.isNotEmpty()) {
                    val okList = ArrayList<TranslatedBubble>(salvaged.size)
                    val failList = ArrayList<TranslatedBubble>(bubbles.size)
                    bubbles.forEachIndexed { idx, (bubble, orig) ->
                        val trans = if (bubbles.size > 1) salvaged[idx + 1] else null
                        if (!trans.isNullOrBlank()) {
                            okList += TranslatedBubble(
                                bubble.rect, orig, trans, Color.TRANSPARENT,
                                bubble.fontSize, bubble.direction, bubble.angle, bubble.centerX, bubble.centerY,
                                originalGeometry = bubble.originalGeometry, balloonRect = bubble.balloonRect,
                                failed = false,
                            )
                        } else {
                            failList += TranslatedBubble(
                                bubble.rect, orig, "", Color.TRANSPARENT,
                                bubble.fontSize, bubble.direction, bubble.angle, bubble.centerX, bubble.centerY,
                                originalGeometry = bubble.originalGeometry, balloonRect = bubble.balloonRect,
                                failed = true,
                            )
                        }
                    }
                    if (okList.isNotEmpty()) {
                        LogCollector.w(TAG, "SSE 流中途报错，已抢救 ${okList.size}/${bubbles.size} 个完整气泡（失败 ${failList.size}）：$errMsg")
                    }
                    if (okList.isNotEmpty() || bubbles.size > 1) {
                        throw PartialTranslationException(okList, failList, errMsg, response.error)
                    }
                }
                throw response.error
            }
        }

        // 按编号解析结果（支持 JSON 格式和编号格式）
        val result = TranslationOutputSanitizer.clean(resultText)
        if (!result.startsWith("{") && hasAmbiguousNumbering(result, bubbles.size)) {
            if (!allowAmbiguousAutoRetry) {
                throw IllegalStateException("Ambiguous numbering in batch response (expected ${bubbles.size})")
            }
            // 重复编号可能是一个区域的段落列表，不能靠取前 N 段猜位置。
            // 逐区域重试沿用原翻译器/提示词，单区域响应整体归回该区域；不递归重试单区域。
            LogCollector.w(TAG, "Batch numbering is ambiguous: regions=${bubbles.size}; retrying each region separately")
            val recovered = mutableListOf<TranslatedBubble>()
            for (bubble in bubbles) {
                recovered += translateBubblesBatch(
                    translator, listOf(bubble), sourceLang, targetLang, prefs, contextHistory,
                    forceContext, onPhase, { partial -> onPartialBubbles(recovered.toList() + partial) }, isCancelled,
                    allowAmbiguousAutoRetry = false,
                )
                onPartialBubbles(recovered.toList())
            }
            return@withContext recovered
        }
        val translations = if (result.startsWith("{")) {
            val parsed = parseJsonTranslations(result, bubbles.size, originalTexts)
            if (!allowAmbiguousAutoRetry && (parsed.size != bubbles.size || parsed.any { it.isBlank() })) {
                throw IllegalStateException("Invalid JSON batch response (expected ${bubbles.size})")
            }
            parsed
        } else {
            parseNumberedTranslations(result, bubbles.size, originalTexts)
        }
        LogCollector.v(TAG, "translateBubblesBatch: parsed ${translations.size} translations")

        // 更新 AI 上下文历史（仅支持上下文的引擎；按 token 预算裁剪，唯一实现在 ContextBudget）
        // ⚠️ 写入必须与上面的快照读**共用同一把锁**（对象锁）：`addLast` + `trimInPlace`
        //    是两步结构性修改，N 个并发工人同时做会丢轮次并掀翻别的工人的迭代。
        if (currentContextEnabled && translations.isNotEmpty()) {
            val sourceText = bubbles.map { it.second }.joinToString("\n")
            val translatedText = translations.joinToString("\n")
            val kept = synchronized(contextHistory) {
                contextHistory.addLast(Pair(sourceText, translatedText))
                ContextBudget.trimInPlace(contextHistory, currentContextBudget)
            }
            LogCollector.d(TAG, "上下文已更新: $kept 轮（预算 $currentContextBudget tok）")
        }

        // 输出翻译结果（详细调试日志开启时才逐泡输出，避免刷爆 1500 行缓冲）
        if (LogCollector.isVerboseDebugEnabled()) {
            for (i in translations.indices) {
                val (_, original) = bubbles[i]
                val translated = translations[i]
                LogCollector.v(TAG, "翻译结果[$i]: orig='$original' → trans='$translated'")
            }
        }

        bubbles.mapIndexed { index, (bubble, originalText) ->
            if (abs(bubble.angle) > 0.5f) {
                LogCollector.v(TAG, "TranslatedBubble[$index]: angle=${bubble.angle}, cx=${bubble.centerX}, cy=${bubble.centerY}, text='${originalText.take(15)}'")
            }
            TranslatedBubble(
                rect = bubble.rect,
                originalText = originalText,
                translatedText = translations.getOrElse(index) { originalText },
                backgroundColor = Color.TRANSPARENT,
                fontSize = bubble.fontSize,
                direction = bubble.direction,
                angle = bubble.angle,
                centerX = bubble.centerX,
                centerY = bubble.centerY,
                originalGeometry = bubble.originalGeometry, balloonRect = bubble.balloonRect
            )
        }
    }

    // ========== 逐气泡请求（机器翻译 / 一气泡一次请求模式 / 单页审核拦截降级） ==========

    /**
     * 逐气泡独立请求：每完成 1 个气泡立即通过 [onPartialBubbles] 推送实时渲染快照；
     * 仅整批全失败时抛异常，部分失败保留成功气泡并回调 [onPartialFailure]。
     */
    private suspend fun translateBubblesSequential(
        translator: TranslationTextAPI,
        bubbles: List<Pair<BubbleRegion, String>>,
        sourceLang: String,
        targetLang: String,
        isCancelled: (() -> Boolean)?,
        onPartialBubbles: (List<TranslatedBubble>) -> Unit = {},
        onPartialFailure: (PartialFailureInfo) -> Unit = {},
        circuitBreaker: TranslationCircuitBreaker? = null,
        onPhase: (String) -> Unit = {},
    ): List<TranslatedBubble> = coroutineScope {
        val completed = arrayOfNulls<TranslatedBubble>(bubbles.size)
        val emitLock = Any()
        var lastEmitNs = 0L
        var emittedCount = 0

        fun emitBubble(index: Int, item: TranslatedBubble) {
            // 快照与回调在同一局部锁内串行执行，避免并发单气泡回调乱序把「3 条」覆写成「1 条」导致画面回退闪烁
            synchronized(emitLock) {
                completed[index] = item
                val ready = completed.filterNotNull()
                val now = System.nanoTime()
                val isFirst = emittedCount == 0
                val isFinal = ready.size == bubbles.size
                if (isFirst || isFinal || (ready.size > emittedCount && now - lastEmitNs >= 120_000_000L)) {
                    emittedCount = ready.size
                    lastEmitNs = now
                    if (isCancelled?.invoke() != true) {
                        onPartialBubbles(ready)
                    }
                }
            }
        }

        val supportsBatchForPair = translator.supportsNumberedBatchFor(sourceLang, targetLang)

        fun cleanSingleBubbleReply(raw: String, originalText: String): String {
            val trimmed = TranslationOutputSanitizer.clean(raw)
            if (!supportsBatchForPair) return trimmed
            // 智谱等 JSON 模式提供商在单气泡模式下仍可能返回 {"translations":["..."]} 或 ["..."]
            if (trimmed.startsWith("{") || trimmed.startsWith("[\"") || trimmed.startsWith("[{")) {
                val fromJson = parseJsonTranslations(trimmed, 1, listOf(originalText))
                    .firstOrNull()
                    ?.let { stripLeadingNumberPrefix(it, expectedNumber = 1, originalText = originalText) }
                    ?.takeIf { it.isNotBlank() }
                if (fromJson != null) return fromJson
            }
            return stripLeadingNumberPrefix(trimmed, expectedNumber = 1, originalText = originalText)
        }

        suspend fun one(index: Int, item: Pair<BubbleRegion, String>): Pair<TranslatedBubble?, String?> {
            if (isCancelled?.invoke() == true) throw TranslationCancelledException()
            if (circuitBreaker?.isTripped == true) {
                return null to "circuit breaker tripped"
            }
            val (bubble, text) = item
            val response = TranslationAwaiter.await(
                translator, text, sourceLang, targetLang,
                onPhase = onPhase,
                isCancelled = isCancelled, timeoutMs = 30_000L,
                slowNoticeMs = API_SLOW_NOTICE_MS,
                onSlow = { sec -> onPhase(formatApiSlowMessage(sec)) },
                timeoutMessage = formatApiTimeoutMessage(30_000L),
                beforeStart = { ContextBudget.clear(translator) },
            )
            return when (response) {
                is TranslationResult.Success -> {
                    circuitBreaker?.recordSuccess()
                    val tb = TranslatedBubble(
                        bubble.rect, text, cleanSingleBubbleReply(response.translatedText, text),
                        Color.TRANSPARENT, bubble.fontSize,
                        bubble.direction, bubble.angle, bubble.centerX, bubble.centerY,
                        originalGeometry = bubble.originalGeometry, balloonRect = bubble.balloonRect
                    )
                    emitBubble(index, tb)
                    tb to null
                }
                is TranslationResult.Error -> {
                    circuitBreaker?.recordFailure(response.error)
                    null to response.error.message
                }
            }
        }

        // NLLB/本地引擎必须串行；有熔断器降级时也按批内受控顺序/小并发避免瞬间发出 30 个雪崩请求
        val sequential = translator.isLocalHeavyEngine() || circuitBreaker != null
        val all = if (sequential) {
            bubbles.mapIndexed { idx, item ->
                if (circuitBreaker?.isTripped == true) null to "circuit breaker tripped"
                else one(idx, item)
            }
        } else {
            bubbles.mapIndexed { idx, item -> async(Dispatchers.IO) { one(idx, item) } }.awaitAll()
        }
        val translated = all.mapNotNull { it.first }
        val errors = all.mapNotNull { it.second }
        if (translated.isEmpty() && bubbles.isNotEmpty()) {
            circuitBreaker?.checkOrThrow()
            throw IllegalStateException("All bubbles failed to translate: ${errors.distinct().joinToString("; ")}")
        }
        if (errors.isNotEmpty()) {
            val failedBubbles = all.mapIndexedNotNull { idx, (okBubble, err) ->
                if (okBubble != null || err == null) return@mapIndexedNotNull null
                val (bubble, text) = bubbles[idx]
                TranslatedBubble(
                    bubble.rect, text, "", Color.TRANSPARENT, bubble.fontSize,
                    bubble.direction, bubble.angle, bubble.centerX, bubble.centerY,
                    originalGeometry = bubble.originalGeometry, balloonRect = bubble.balloonRect,
                    failed = true,
                )
            }
            LogCollector.w(
                TAG,
                "translateBubblesSequential: ${errors.size}/${bubbles.size} 个气泡翻译失败，已保留原坐标供补翻；示例原因=${errors.first()}"
            )
            onPartialFailure(PartialFailureInfo(errors.size, errors.firstOrNull(), failedBubbles))
        }
        translated
    }

    // ========== 多页合并翻译（仅增量翻译 & 整章翻译使用：含拆批降级与连续失败熔断） ==========

    /** 供甘特图采集的轻量多页/降级/熔断事件（完全可选，不影响既有调用方）。 */
    sealed class BatchTraceEvent {
        data class MultiPageError(
            val pagesLabel: String,
            val kind: TranslationCircuitBreaker.ErrorKind,
            val message: String,
            val startElapsedMs: Long,
            val endElapsedMs: Long,
        ) : BatchTraceEvent()

        data class DegradeToSinglePage(
            val pagesLabel: String,
            val parallel: Boolean,
            val reason: String,
        ) : BatchTraceEvent()

        data class SinglePageAttempt(
            val pageIndex: Int,
            val displayPage: Int,
            val ok: Boolean,
            val errorKind: TranslationCircuitBreaker.ErrorKind?,
            val message: String,
            val startElapsedMs: Long,
            val endElapsedMs: Long,
            val isFallback: Boolean,
        ) : BatchTraceEvent()

        data class PerBubbleFallback(
            val pageIndex: Int,
            val displayPage: Int,
            val bubbleCount: Int,
            val failedCount: Int,
            val sampleError: String,
            val startElapsedMs: Long,
            val endElapsedMs: Long,
        ) : BatchTraceEvent()

        data class CircuitBreakerTripped(
            val reason: String,
            val atElapsedMs: Long,
        ) : BatchTraceEvent()
    }

    /**
     * 将多页漫画气泡打包合并成尽量少的 AI `[1]..[N]` 编号请求：
     * - 仅对 [TranslationTextAPI.supportsMultiPageBatch] 为 true 的云端 AI 引擎合并多页；
     * - 合并请求受安全软上限（[MangaRequestPolicy.MAX_MULTI_PAGE_BUBBLES] / [MangaRequestPolicy.MAX_MULTI_PAGE_CHARS]）保护，按页边界切分；
     * - 任意非致命报错先拆为单页各试 1 次；单页遇内容审核拦截（400）或编号错位再拆为逐气泡各试 1 次；
     * - 连续多次失败/超时或致命错误（401/402/403）立刻触发 [circuitBreaker] 熔断中止，绝不反复重试；
     * - 每次降级与熔断均写日志并通过 [onDegradeNotice] 回调状态栏提示。
     */
    suspend fun translateMultiPageBatch(
        translator: TranslationTextAPI,
        pages: List<PageBubbleInput>,
        sourceLang: String,
        targetLang: String,
        prefs: CustomPreference,
        contextHistory: LinkedList<Pair<String, String>> = LinkedList(),
        forceContext: Boolean = false,
        isCancelled: (() -> Boolean)? = null,
        circuitBreaker: TranslationCircuitBreaker = TranslationCircuitBreaker(),
        fallbackMode: MangaBatchFallbackMode = MangaBatchFallbackMode.PER_BUBBLE,
        onDegradeNotice: (String) -> Unit = {},
        onPhase: (String) -> Unit = {},
        onTraceEvent: ((BatchTraceEvent) -> Unit)? = null,
    ): List<PageBatchOutcome> {
        if (pages.isEmpty()) return emptyList()
        val local = translator.isLocalHeavyEngine()
        val lease = if (local) LocalTranslationCoordinator.acquire(isCancelled) else null
        try {
            data class PreparedPageData(
                val pageIndex: Int,
                val displayPageNumber: Int,
                val passthrough: List<TranslatedBubble>,
                val prepared: List<Pair<BubbleRegion, String>>,
                val totalChars: Int,
            )

            val preparedPages = pages.map { page ->
                val passthrough = mutableListOf<TranslatedBubble>()
                val prepared = mutableListOf<Pair<BubbleRegion, String>>()
                var chars = 0
                for (bubble in page.bubbles) {
                    val cleaned = bubble.texts.map { cleanOcrText(it) }.filter { it.isNotBlank() }
                    if (cleaned.isEmpty()) continue
                    val combined = cleaned.joinToString("")
                    if (isSymbolOnlyText(combined) || isNumericOnlyText(combined)) {
                        passthrough += TranslatedBubble(
                            rect = bubble.rect,
                            originalText = combined,
                            translatedText = combined,
                            backgroundColor = Color.TRANSPARENT,
                            fontSize = bubble.fontSize,
                            direction = bubble.direction,
                            angle = bubble.angle,
                            centerX = bubble.centerX,
                            centerY = bubble.centerY,
                            originalGeometry = bubble.originalGeometry,
                            balloonRect = bubble.balloonRect,
                        )
                    } else {
                        prepared += bubble to combined
                        chars += combined.length
                    }
                }
                PreparedPageData(page.pageIndex, page.displayPageNumber, passthrough, prepared, chars)
            }

            fun finalizeBubbles(passthrough: List<TranslatedBubble>, translated: List<TranslatedBubble>): List<TranslatedBubble> =
                (passthrough + translated).map { bubble ->
                    val normalized = TranslationTextRules.normalizeEllipsis(bubble.translatedText)
                    val out = normalized.ifBlank { bubble.originalText }
                    if (out == bubble.translatedText) bubble else bubble.copy(translatedText = out)
                }

            val outcomesByPage = LinkedHashMap<Int, PageBatchOutcome>(pages.size)
            val needApiPages = mutableListOf<PreparedPageData>()
            for (p in preparedPages) {
                if (p.prepared.isEmpty()) {
                    outcomesByPage[p.pageIndex] = PageBatchOutcome(p.pageIndex, p.passthrough)
                } else {
                    needApiPages += p
                }
            }
            if (needApiPages.isEmpty()) {
                return pages.map { outcomesByPage[it.pageIndex] ?: PageBatchOutcome(it.pageIndex, emptyList()) }
            }

            val supportsBatchForPair = translator.supportsNumberedBatchFor(sourceLang, targetLang)
            val prefersSingleStreamingForPair = translator.prefersSingleBatchStreamingFor(sourceLang, targetLang)
            val supportsMultiPageForPair = translator.supportsMultiPageBatchFor(sourceLang, targetLang)

            // 按页边界切分满足单次安全软上限的合批 chunk
            val chunks = mutableListOf<List<PreparedPageData>>()
            if (!supportsMultiPageForPair) {
                needApiPages.forEach { chunks += listOf(it) }
            } else {
                var cur = mutableListOf<PreparedPageData>()
                var curBubbles = 0
                var curChars = 0
                for (p in needApiPages) {
                    val wouldOverflow = cur.isNotEmpty() && (
                        curBubbles + p.prepared.size > MangaRequestPolicy.MAX_MULTI_PAGE_BUBBLES ||
                            curChars + p.totalChars > MangaRequestPolicy.MAX_MULTI_PAGE_CHARS
                        )
                    if (wouldOverflow) {
                        chunks += cur
                        cur = mutableListOf()
                        curBubbles = 0
                        curChars = 0
                    }
                    cur += p
                    curBubbles += p.prepared.size
                    curChars += p.totalChars
                }
                if (cur.isNotEmpty()) chunks += cur
            }

            var breakerNoticeSent = false
            fun notifyBreakerOnce(sampleError: String?) {
                if (!breakerNoticeSent) {
                    breakerNoticeSent = true
                    val msg = formatCircuitBreakerNotice(appContext, sampleError)
                    LogCollector.e(TAG, "熔断中断：$msg（sample=$sampleError）")
                    onTraceEvent?.invoke(
                        BatchTraceEvent.CircuitBreakerTripped(
                            reason = msg,
                            atElapsedMs = android.os.SystemClock.elapsedRealtime(),
                        )
                    )
                    onDegradeNotice(msg)
                }
            }

            suspend fun runSinglePageWithFallback(p: PreparedPageData, isFallbackFromMulti: Boolean = false): PageBatchOutcome {
                if (isCancelled?.invoke() == true) throw TranslationCancelledException()
                if (circuitBreaker.isTripped) {
                    val err = runCatching { circuitBreaker.checkOrThrow() }.exceptionOrNull()
                        ?: IllegalStateException("Circuit breaker tripped")
                    return PageBatchOutcome(p.pageIndex, emptyList(), error = err)
                }
                if (!supportsBatchForPair ||
                    (p.prepared.size == 1 && !prefersSingleStreamingForPair && !forceContext)
                ) {
                    var partialInfo: PartialFailureInfo? = null
                    val seqStart = android.os.SystemClock.elapsedRealtime()
                    return try {
                        val res = translateBubblesSequential(
                            translator = translator,
                            bubbles = p.prepared,
                            sourceLang = sourceLang,
                            targetLang = targetLang,
                            isCancelled = isCancelled,
                            onPartialFailure = { partialInfo = it },
                            circuitBreaker = circuitBreaker,
                            onPhase = onPhase,
                        )
                        onTraceEvent?.invoke(
                            BatchTraceEvent.SinglePageAttempt(
                                pageIndex = p.pageIndex,
                                displayPage = p.displayPageNumber,
                                ok = partialInfo == null,
                                errorKind = null,
                                message = partialInfo?.sampleError ?: "${p.prepared.size}泡",
                                startElapsedMs = seqStart,
                                endElapsedMs = android.os.SystemClock.elapsedRealtime(),
                                isFallback = isFallbackFromMulti,
                            )
                        )
                        PageBatchOutcome(p.pageIndex, finalizeBubbles(p.passthrough, res), partialFailure = partialInfo)
                    } catch (e: TranslationCancelledException) {
                        throw e
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (circuitBreaker.isTripped) notifyBreakerOnce(e.message)
                        onTraceEvent?.invoke(
                            BatchTraceEvent.SinglePageAttempt(
                                pageIndex = p.pageIndex,
                                displayPage = p.displayPageNumber,
                                ok = false,
                                errorKind = null,
                                message = e.message ?: e.javaClass.simpleName,
                                startElapsedMs = seqStart,
                                endElapsedMs = android.os.SystemClock.elapsedRealtime(),
                                isFallback = isFallbackFromMulti,
                            )
                        )
                        PageBatchOutcome(p.pageIndex, emptyList(), error = e)
                    }
                }
                val singleStart = android.os.SystemClock.elapsedRealtime()
                return try {
                    val res = translateBubblesBatch(
                        translator = translator,
                        bubbles = p.prepared,
                        sourceLang = sourceLang,
                        targetLang = targetLang,
                        prefs = prefs,
                        contextHistory = contextHistory,
                        forceContext = forceContext,
                        onPhase = onPhase,
                        isCancelled = isCancelled,
                        allowAmbiguousAutoRetry = false,
                    )
                    circuitBreaker.recordSuccess()
                    onTraceEvent?.invoke(
                        BatchTraceEvent.SinglePageAttempt(
                            pageIndex = p.pageIndex,
                            displayPage = p.displayPageNumber,
                            ok = true,
                            errorKind = null,
                            message = "${p.prepared.size}泡成功",
                            startElapsedMs = singleStart,
                            endElapsedMs = android.os.SystemClock.elapsedRealtime(),
                            isFallback = isFallbackFromMulti,
                        )
                    )
                    PageBatchOutcome(p.pageIndex, finalizeBubbles(p.passthrough, res))
                } catch (e: TranslationCancelledException) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val singleEnd = android.os.SystemClock.elapsedRealtime()
                    val kind = circuitBreaker.recordFailure(e)
                    onTraceEvent?.invoke(
                        BatchTraceEvent.SinglePageAttempt(
                            pageIndex = p.pageIndex,
                            displayPage = p.displayPageNumber,
                            ok = false,
                            errorKind = kind,
                            message = e.message ?: e.javaClass.simpleName,
                            startElapsedMs = singleStart,
                            endElapsedMs = singleEnd,
                            isFallback = isFallbackFromMulti,
                        )
                    )
                    val sseOk = (e as? PartialTranslationException)?.succeededBubbles.orEmpty()
                    val sseFailed = (e as? PartialTranslationException)?.failedBubbles.orEmpty()
                    if (circuitBreaker.isTripped) {
                        notifyBreakerOnce(e.message)
                        return if (sseOk.isNotEmpty()) {
                            PageBatchOutcome(
                                p.pageIndex,
                                finalizeBubbles(p.passthrough, sseOk),
                                partialFailure = PartialFailureInfo(sseFailed.size, e.message, sseFailed),
                            )
                        } else {
                            PageBatchOutcome(p.pageIndex, emptyList(), error = e)
                        }
                    }
                    // 仅在启用「先单页再逐气泡」降级且为审核拦截/编号错位时拆逐气泡各试 1 次；超时/5xx 不拆防雪崩
                    if (fallbackMode == MangaBatchFallbackMode.PER_BUBBLE &&
                        (kind == TranslationCircuitBreaker.ErrorKind.CONTENT_FILTER ||
                            kind == TranslationCircuitBreaker.ErrorKind.FORMAT_OR_NUMBERING) &&
                        p.prepared.size > 1
                    ) {
                        // 若 SSE 流已抢救部分完整气泡，仅对剩余失败气泡做逐气泡补翻，不重复消耗已成功泡
                        val retryPrepared = if (sseOk.isNotEmpty() && sseFailed.isNotEmpty()) {
                            val okUsed = BooleanArray(sseOk.size)
                            p.prepared.filter { (region, _) ->
                                val idx = sseOk.indices.firstOrNull { i ->
                                    !okUsed[i] && (
                                        (region.originalGeometry != null && sseOk[i].originalGeometry === region.originalGeometry) ||
                                            sseOk[i].rect == region.rect
                                    )
                                }
                                if (idx != null) {
                                    okUsed[idx] = true
                                    false
                                } else true
                            }.ifEmpty { p.prepared }
                        } else {
                            p.prepared
                        }
                        val reusingSseOk = sseOk.isNotEmpty() && retryPrepared.size < p.prepared.size
                        val notice = formatDegradeToPerBubbleNotice(appContext, p.displayPageNumber, e.message)
                        LogCollector.w(
                            TAG,
                            "单页降级拆气泡：page=${p.pageIndex + 1}, kind=$kind, retry=${retryPrepared.size}/${p.prepared.size}, reason=${e.message}"
                        )
                        onDegradeNotice(notice)
                        var partialInfo: PartialFailureInfo? = null
                        val perStart = android.os.SystemClock.elapsedRealtime()
                        try {
                            val seq = translateBubblesSequential(
                                translator = translator,
                                bubbles = retryPrepared,
                                sourceLang = sourceLang,
                                targetLang = targetLang,
                                isCancelled = isCancelled,
                                onPartialFailure = { partialInfo = it },
                                circuitBreaker = circuitBreaker,
                                onPhase = onPhase,
                            )
                            val perEnd = android.os.SystemClock.elapsedRealtime()
                            onTraceEvent?.invoke(
                                BatchTraceEvent.PerBubbleFallback(
                                    pageIndex = p.pageIndex,
                                    displayPage = p.displayPageNumber,
                                    bubbleCount = retryPrepared.size,
                                    failedCount = partialInfo?.failedCount ?: 0,
                                    sampleError = partialInfo?.sampleError.orEmpty(),
                                    startElapsedMs = perStart,
                                    endElapsedMs = perEnd,
                                )
                            )
                            if (circuitBreaker.isTripped) notifyBreakerOnce(partialInfo?.sampleError ?: e.message)
                            val mergedSeq = if (reusingSseOk) sseOk + seq else seq
                            PageBatchOutcome(p.pageIndex, finalizeBubbles(p.passthrough, mergedSeq), partialFailure = partialInfo)
                        } catch (seqErr: TranslationCancelledException) {
                            throw seqErr
                        } catch (seqErr: kotlinx.coroutines.CancellationException) {
                            throw seqErr
                        } catch (seqErr: Exception) {
                            val perEnd = android.os.SystemClock.elapsedRealtime()
                            onTraceEvent?.invoke(
                                BatchTraceEvent.PerBubbleFallback(
                                    pageIndex = p.pageIndex,
                                    displayPage = p.displayPageNumber,
                                    bubbleCount = retryPrepared.size,
                                    failedCount = retryPrepared.size,
                                    sampleError = seqErr.message ?: seqErr.javaClass.simpleName,
                                    startElapsedMs = perStart,
                                    endElapsedMs = perEnd,
                                )
                            )
                            if (circuitBreaker.isTripped) notifyBreakerOnce(seqErr.message)
                            if (sseOk.isNotEmpty()) {
                                val preservedFailed = sseFailed.ifEmpty {
                                    retryPrepared.map { (b, orig) ->
                                        TranslatedBubble(
                                            b.rect, orig, "", Color.TRANSPARENT, b.fontSize, b.direction,
                                            b.angle, b.centerX, b.centerY,
                                            originalGeometry = b.originalGeometry, balloonRect = b.balloonRect,
                                            failed = true,
                                        )
                                    }
                                }
                                PageBatchOutcome(
                                    p.pageIndex,
                                    finalizeBubbles(p.passthrough, sseOk),
                                    partialFailure = PartialFailureInfo(
                                        preservedFailed.size,
                                        seqErr.message ?: e.message,
                                        preservedFailed,
                                    ),
                                )
                            } else {
                                PageBatchOutcome(p.pageIndex, emptyList(), error = seqErr)
                            }
                        }
                    } else if (sseOk.isNotEmpty()) {
                        LogCollector.w(TAG, "单页翻译中途失败，保留已抢救 ${sseOk.size} 泡：page=${p.pageIndex + 1}, kind=$kind, reason=${e.message}")
                        PageBatchOutcome(
                            p.pageIndex,
                            finalizeBubbles(p.passthrough, sseOk),
                            partialFailure = PartialFailureInfo(sseFailed.size, e.message, sseFailed),
                        )
                    } else {
                        LogCollector.w(TAG, "单页翻译失败(不拆气泡)：page=${p.pageIndex + 1}, kind=$kind, reason=${e.message}")
                        PageBatchOutcome(p.pageIndex, emptyList(), error = e)
                    }
                }
            }

            for (chunk in chunks) {
                if (isCancelled?.invoke() == true) throw TranslationCancelledException()
                if (circuitBreaker.isTripped) {
                    val err = runCatching { circuitBreaker.checkOrThrow() }.exceptionOrNull()
                        ?: IllegalStateException("Circuit breaker tripped")
                    for (p in chunk) outcomesByPage[p.pageIndex] = PageBatchOutcome(p.pageIndex, emptyList(), error = err)
                    continue
                }
                if (chunk.size >= 2 && supportsMultiPageForPair) {
                    val flat = ArrayList<Pair<BubbleRegion, String>>()
                    val ranges = ArrayList<Pair<PreparedPageData, IntRange>>(chunk.size)
                    for (p in chunk) {
                        val start = flat.size
                        flat.addAll(p.prepared)
                        ranges += p to (start until flat.size)
                    }
                    val chunkPagesLabel = chunk.joinToString(",") { "P${it.displayPageNumber}" }
                    LogCollector.d(
                        TAG,
                        "translateMultiPageBatch: 合并 ${chunk.size} 页 [$chunkPagesLabel] " +
                            "共 ${flat.size} 气泡为 1 次 AI 请求 (engine=${translator.effectiveEngineName})"
                    )
                    val multiStart = android.os.SystemClock.elapsedRealtime()
                    val mergedResult = try {
                        val res = translateBubblesBatch(
                            translator = translator,
                            bubbles = flat,
                            sourceLang = sourceLang,
                            targetLang = targetLang,
                            prefs = prefs,
                            contextHistory = contextHistory,
                            forceContext = forceContext,
                            onPhase = onPhase,
                            isCancelled = isCancelled,
                            allowAmbiguousAutoRetry = false,
                        )
                        circuitBreaker.recordSuccess()
                        res
                    } catch (e: TranslationCancelledException) {
                        throw e
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val multiEnd = android.os.SystemClock.elapsedRealtime()
                        val kind = circuitBreaker.recordFailure(e)
                        onTraceEvent?.invoke(
                            BatchTraceEvent.MultiPageError(
                                pagesLabel = chunkPagesLabel,
                                kind = kind,
                                message = e.message ?: e.javaClass.simpleName,
                                startElapsedMs = multiStart,
                                endElapsedMs = multiEnd,
                            )
                        )
                        fun salvageMultiPageBatch(err: Exception) {
                            val partialEx = err as? PartialTranslationException
                            if (partialEx == null || partialEx.succeededBubbles.isEmpty()) {
                                for (p in chunk) outcomesByPage[p.pageIndex] = PageBatchOutcome(p.pageIndex, emptyList(), error = err)
                                return
                            }
                            val okUsed = BooleanArray(partialEx.succeededBubbles.size)
                            for ((p, _) in ranges) {
                                val pageOk = ArrayList<TranslatedBubble>()
                                val pageFailed = ArrayList<TranslatedBubble>()
                                for ((region, orig) in p.prepared) {
                                    val okIdx = partialEx.succeededBubbles.indices.firstOrNull { i ->
                                        !okUsed[i] && (
                                            (region.originalGeometry != null && partialEx.succeededBubbles[i].originalGeometry === region.originalGeometry) ||
                                                partialEx.succeededBubbles[i].rect == region.rect
                                        )
                                    }
                                    if (okIdx != null) {
                                        okUsed[okIdx] = true
                                        pageOk += partialEx.succeededBubbles[okIdx]
                                    } else {
                                        pageFailed += TranslatedBubble(
                                            region.rect, orig, "", Color.TRANSPARENT, region.fontSize, region.direction,
                                            region.angle, region.centerX, region.centerY,
                                            originalGeometry = region.originalGeometry, balloonRect = region.balloonRect,
                                            failed = true,
                                        )
                                    }
                                }
                                outcomesByPage[p.pageIndex] = if (pageOk.isNotEmpty()) {
                                    PageBatchOutcome(
                                        pageIndex = p.pageIndex,
                                        translated = finalizeBubbles(p.passthrough, pageOk),
                                        partialFailure = if (pageFailed.isNotEmpty()) {
                                            PartialFailureInfo(pageFailed.size, partialEx.sampleError, pageFailed)
                                        } else null,
                                    )
                                } else {
                                    PageBatchOutcome(p.pageIndex, emptyList(), error = err)
                                }
                            }
                        }
                        if (kind == TranslationCircuitBreaker.ErrorKind.FATAL || circuitBreaker.isTripped) {
                            notifyBreakerOnce(e.message)
                            salvageMultiPageBatch(e)
                            continue
                        }
                        if (fallbackMode == MangaBatchFallbackMode.OFF) {
                            LogCollector.w(
                                TAG,
                                "多页合并(${chunk.size}页)请求失败且自动降级已关闭(kind=$kind, reason=${e.message}) → 保留已抢救译文并结束"
                            )
                            salvageMultiPageBatch(e)
                            continue
                        }
                        val notice = formatDegradeToSinglePageNotice(appContext, chunk.size, e.message)
                        val allowBoundedParallel = !local && !forceContext && chunk.size >= 2 &&
                            (kind == TranslationCircuitBreaker.ErrorKind.CONTENT_FILTER ||
                                kind == TranslationCircuitBreaker.ErrorKind.FORMAT_OR_NUMBERING)
                        LogCollector.w(
                            TAG,
                            "多页合并(${chunk.size}页)请求失败(kind=$kind, reason=${e.message}) → 拆分为单页各重试 1 次" +
                                if (allowBoundedParallel) "（受控 2 并发）" else "（串行）"
                        )
                        onTraceEvent?.invoke(
                            BatchTraceEvent.DegradeToSinglePage(
                                pagesLabel = chunkPagesLabel,
                                parallel = allowBoundedParallel,
                                reason = e.message ?: kind.name,
                            )
                        )
                        onDegradeNotice(notice)
                        if (allowBoundedParallel) {
                            val sem = kotlinx.coroutines.sync.Semaphore(2)
                            val retryResults = coroutineScope {
                                chunk.map { p ->
                                    async(Dispatchers.IO) {
                                        sem.acquire()
                                        try {
                                            p.pageIndex to runSinglePageWithFallback(p, isFallbackFromMulti = true)
                                        } finally {
                                            sem.release()
                                        }
                                    }
                                }.awaitAll()
                            }
                            retryResults.forEach { (pageIndex, outcome) -> outcomesByPage[pageIndex] = outcome }
                        } else {
                            for (p in chunk) {
                                outcomesByPage[p.pageIndex] = runSinglePageWithFallback(p, isFallbackFromMulti = true)
                            }
                        }
                        continue
                    }
                    for ((p, range) in ranges) {
                        val pageTranslated = mergedResult.subList(range.first, range.last + 1)
                        outcomesByPage[p.pageIndex] = PageBatchOutcome(p.pageIndex, finalizeBubbles(p.passthrough, pageTranslated))
                    }
                } else {
                    for (p in chunk) {
                        outcomesByPage[p.pageIndex] = runSinglePageWithFallback(p)
                    }
                }
            }

            return pages.map { outcomesByPage[it.pageIndex] ?: PageBatchOutcome(it.pageIndex, emptyList()) }
        } finally {
            lease?.close()
        }
    }

    // ========== 结果解析 ==========

    /**
     * 解析 JSON 格式的翻译结果
     * 支持格式:
     *   1. {"translations": ["译文1", "译文2"]}
     *   2. ["译文1", "译文2"]
     *   3. [{"translations": ["译文1"]}, ...] (模型可能返回的混合格式)
     */
    fun parseJsonTranslations(
        text: String,
        expectedCount: Int,
        originalTexts: List<String> = emptyList(),
    ): List<String> {
        val cleaned = TranslationOutputSanitizer.clean(text)
        return try {
            val results = mutableListOf<String>()

            // 尝试解析为 JSON 对象 {"translations": [...]}
            try {
                val jsonObject = org.json.JSONObject(cleaned)
                val translations = jsonObject.getJSONArray("translations")
                for (i in 0 until translations.length().coerceAtMost(expectedCount)) {
                    results.add(
                        stripLeadingNumberPrefix(
                            translations.getString(i),
                            expectedNumber = i + 1,
                            originalText = originalTexts.getOrNull(i),
                        )
                    )
                }
            } catch (_: Exception) {
                // 尝试解析为 JSON 数组
                val jsonArray = org.json.JSONArray(cleaned)
                for (i in 0 until jsonArray.length().coerceAtMost(expectedCount)) {
                    val item = jsonArray.get(i)
                    when (item) {
                        is String -> results.add(
                            stripLeadingNumberPrefix(
                                item,
                                expectedNumber = results.size + 1,
                                originalText = originalTexts.getOrNull(results.size),
                            )
                        )
                        is org.json.JSONObject -> {
                            // 处理 {"translations": ["译文"]} 格式的数组元素
                            if (item.has("translations")) {
                                val arr = item.getJSONArray("translations")
                                if (arr.length() > 0) {
                                    results.add(
                                        stripLeadingNumberPrefix(
                                            arr.getString(0),
                                            expectedNumber = results.size + 1,
                                            originalText = originalTexts.getOrNull(results.size),
                                        )
                                    )
                                }
                            }
                        }
                        // 跳过数字等其他类型（如 [2], [3]）
                    }
                }
            }

            // 补齐不足的部分
            while (results.size < expectedCount) {
                results.add("")
            }
            results.take(expectedCount)
        } catch (e: Exception) {
            LogCollector.e(TAG, "Failed to parse JSON translations: ${cleaned.take(200)}", e)
            List(expectedCount) { "" }
        }
    }

    /**
     * 解析带编号的翻译结果
     * 支持格式: "[1] 翻译文本" 或 "1. 翻译文本" 或 "1、翻译文本"
     *
     * ⚠️ 先做点串归一化：`[\s\S]*?` 抓的是**跨行**内容，模型把一条译文写成
     * `[1] .` / `.` / `.` 三行时，这条译文就真的是 `".\n.\n."`（用户看到的「每个点占一行」）。
     *
     * 三条分支，按可靠性从高到低：
     * 1. **编号齐全**（模型连 `[1]` 一起复述）→ 按编号取，不能按出现位置截断。
     * 2. **编号从 `[2]` 起**（续写 prefill `"[1] "` 被服务端吞掉，content 里没有 `[1]`，
     *    火山 standard / DeepSeek prefix / 千问 partial 都是这个形态）→ **第一个标记之前的正文
     *    就是第 1 条**，按**编号**对位重建。⚠️ 绝不能在这里退化成「按行拆」：只要正文里有以
     *    数字开头的行（页码 `330`），按行拆就会掉行 → 整批前移 + 末尾空串（2026-09-25 日志实证）。
     *    编号有跳号时该号留空，由调用方回退原文 —— 也远好于让整批错位。
     * 3. **一个标记都没有**（模型没按格式答）→ 才按行拆，且只用 [LINE_MARKER_PREFIX] 剥真编号。
     */
    fun parseNumberedTranslations(
        text: String,
        expectedCount: Int,
        originalTexts: List<String> = emptyList(),
    ): List<String> {
        if (expectedCount <= 0) return emptyList()
        val normalized = TranslationTextRules.normalizeEllipsis(
            TranslationOutputSanitizer.clean(text)
        )
        // 单个区域内的换行和编号都是正文；仅剥去批量请求自身开头的 [1] 编号前缀。
        if (expectedCount == 1) return listOf(singleRegionTranslation(normalized, originalTexts.getOrNull(0)))
        val matches = NUMBERED_TRANSLATION_REGEX.findAll(normalized).toList()

        // 有标记 → 按编号对位（包括 prefill 吃掉了 [1] 的情况）。
        val firstMarker = matches.firstOrNull()
        if (firstMarker != null) {
            val byNumber = HashMap<Int, String>(expectedCount)
            normalized.substring(0, firstMarker.range.first).trim()
                .takeIf { it.isNotEmpty() }
                ?.let { byNumber[1] = stripLeadingNumberPrefix(it, expectedNumber = 1, originalText = originalTexts.getOrNull(0)) }
            matches.forEach { m ->
                m.groupValues[1].toIntOrNull()?.let { num ->
                    byNumber[num] = stripLeadingNumberPrefix(
                        m.groupValues[2],
                        expectedNumber = num,
                        originalText = originalTexts.getOrNull(num - 1),
                    )
                }
            }
            val out = (1..expectedCount).map { byNumber[it].orEmpty() }
            if (out.any { it.isBlank() }) {
                LogCollector.w(
                    TAG,
                    "parseNumberedTranslations: 期望 $expectedCount 条，编号 " +
                        "${matches.mapNotNull { it.groupValues[1].toIntOrNull() }} 中缺号/空条目，原文片段=${normalized.take(120)}"
                )
            }
            return out
        }

        // 分支 3：完全没有编号 → 按行拆（降级）
        val results = mutableListOf<String>()
        val lines = normalized.lines().map { it.trim() }.filter { it.isNotBlank() }
        for (line in lines) {
            val cleaned = line.replace(LINE_MARKER_PREFIX, "").trim()
            if (cleaned.isNotBlank()) {
                results.add(cleaned)
            }
        }
        if (results.size != expectedCount) {
            LogCollector.w(
                TAG,
                "parseNumberedTranslations: 无编号格式，解析 ${results.size} 条、期望 $expectedCount 条，" +
                    "原文片段=${normalized.take(120)}"
            )
        }

        // 补齐不足的部分
        while (results.size < expectedCount) {
            results.add("")
        }
        return results.take(expectedCount)
    }

    /**
     * 解析带编号翻译结果中「已完整」的条目（仅流式显示用）。
     * 一条目后跟有下一个 [N] 才视为完整；最后一条可能仍在生成中，跳过不渲染。
     * 返回 (编号, 文本) 对，调用方按编号匹配气泡，可跳过越界/幻觉编号，防止错位与崩溃。
     * 已知只有一个区域时直接返回当前完整正文，由调用方限频刷新，不等待下一个编号。
     *
     * 同 [parseNumberedTranslations]：先归一化点串，避免流式过程中闪出「每行一个点」。
     */
    fun parseNumberedTranslationsPartial(
        text: String,
        expectedCount: Int = Int.MAX_VALUE,
        originalTexts: List<String> = emptyList(),
    ): List<Pair<Int, String>> {
        val normalized = TranslationTextRules.normalizeEllipsis(
            TranslationOutputSanitizer.clean(text)
        )
        if (expectedCount == 1) {
            val content = singleRegionTranslation(normalized, originalTexts.getOrNull(0))
            return if (content.isBlank()) emptyList() else listOf(1 to content)
        }
        val matches = NUMBERED_TRANSLATION_REGEX.findAll(normalized).toList()
        if (matches.isEmpty()) return emptyList()
        val numbers = matches.map { it.groupValues[1].toIntOrNull() }
        if (numbers.any { it == null || it !in 1..expectedCount } || numbers.distinct().size != numbers.size) {
            return emptyList()
        }
        val results = mutableListOf<Pair<Int, String>>()
        // 续写 prefill 吞掉 [1] 时（DeepSeek prefix / 千问 partial / 火山 standard），
        // 第一个标记（如 [2]）出现后，其前的正文即为已完整的第 1 条译文。
        val prefix = normalized.substring(0, matches[0].range.first).trim()
        if (prefix.isNotEmpty()) {
            if (1 in numbers) return emptyList()
            val cleanedPrefix = stripLeadingNumberPrefix(prefix, expectedNumber = 1, originalText = originalTexts.getOrNull(0))
            if (cleanedPrefix.isNotBlank()) results.add(1 to cleanedPrefix)
        }
        for (idx in 0 until matches.size - 1) {
            val number = matches[idx].groupValues[1].toIntOrNull()
            val content = number?.let {
                stripLeadingNumberPrefix(matches[idx].groupValues[2], expectedNumber = it, originalText = originalTexts.getOrNull(it - 1))
            }.orEmpty()
            if (number != null && content.isNotBlank()) results.add(number to content)
        }
        return results
    }

    /**
     * 剥离译文开头残留的批量编号前缀（`[N]` / `【N】` / `［N］`，兼容模型重复吐出 `[1] [1] ...`）。
     * - 仅匹配括号编号，绝不触碰正文裸数字（如页码 `330`）；
     * - 若 [originalText] 自身本就以同编号开头，则原样保留，防止误删正文本身的编号；
     * - 仅作用于开头连续前缀，正文后续换行中的编号段完整保留。
     */
    internal fun stripLeadingNumberPrefix(
        text: String,
        expectedNumber: Int = 1,
        originalText: String? = null,
    ): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || expectedNumber <= 0) return trimmed
        val prefixRegex = Regex("""^(?:\[$expectedNumber]|【$expectedNumber】|［$expectedNumber］)\s*""")
        if (originalText != null && prefixRegex.containsMatchIn(originalText.trimStart())) {
            return trimmed
        }
        var current = trimmed
        while (true) {
            val stripped = prefixRegex.replaceFirst(current, "").trimStart()
            if (stripped.length == current.length) break
            current = stripped
        }
        return current.trim()
    }

    private fun singleRegionTranslation(text: String, originalText: String? = null): String =
        stripLeadingNumberPrefix(text, expectedNumber = 1, originalText = originalText)

    /** 多区域结果必须有唯一、完整且均非空的编号；允许服务端续写前缀吞掉第一个 [1]。 */
    private fun hasAmbiguousNumbering(text: String, expectedCount: Int): Boolean {
        if (expectedCount <= 1) return false
        val cleaned = TranslationOutputSanitizer.clean(text)
        val matches = NUMBERED_TRANSLATION_REGEX.findAll(cleaned).toList()
        val numbers = matches.map { it.groupValues[1].toIntOrNull() }
        if (numbers.any { it == null || it !in 1..expectedCount } || numbers.distinct().size != numbers.size) return true
        val prefix = matches.firstOrNull()?.let { cleaned.substring(0, it.range.first).trim() }.orEmpty()
        val found = numbers.filterNotNull().toMutableSet()
        val bodies = HashMap<Int, String>(expectedCount)
        if (prefix.isNotEmpty()) {
            if (1 in found) return true
            found.add(1)
            bodies[1] = prefix
        }
        matches.forEach { m ->
            val num = m.groupValues[1].toIntOrNull() ?: return@forEach
            bodies[num] = m.groupValues[2].trim()
        }
        if (found != (1..expectedCount).toSet()) return true
        return (1..expectedCount).any { bodies[it].isNullOrBlank() }
    }

    // ========== 文字处理 ==========

    /**
     * 清理 OCR 文本：移除换行符，合并空格。
     */
    fun cleanOcrText(text: String): String {
        return text
            .replace(Regex("[\\n\\r]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * 检查文本是否为「纯数字」（页码 / 编号 / 年份这类），这类气泡**不需要也翻不出内容**。
     *
     * 除了省一次请求，更重要的是**保住批量编号的对位**：模型对纯数字条目的译文就是原样回一个
     * 数字行（`330`），而按行降级解析时这种行最容易被当成编号前缀吃掉 → 整批译文前移一位、
     * 末条空白。这类气泡直接从批次里摘掉（原文回填），比事后修补稳。
     *
     * 判据：去掉空白后必须**至少有一个数字**，其余只能是数字或数字里常见的分隔符
     * （`.,-/–—:·`）。所以 `100%`、`$100`、`3F`、`第 3 话` 都不算，仍会送去翻译。
     */
    fun isNumericOnlyText(text: String): Boolean {
        val stripped = text.filterNot { it.isWhitespace() }
        if (stripped.isEmpty()) return false
        var digits = 0
        for (ch in stripped) {
            when {
                ch.isDigit() -> digits++
                ch == '.' || ch == ',' || ch == '-' || ch == '/' || ch == '–' ||
                    ch == '—' || ch == ':' || ch == '·' -> Unit
                else -> return false
            }
        }
        return digits > 0
    }

    /**
     * 检查文本是否仅包含符号/标点（不含实际文字内容）。
     * 用于过滤漫画中的纯符号表达，避免提交给翻译模型导致文字被缩小。
     */
    fun isSymbolOnlyText(text: String): Boolean {
        if (text.isBlank()) return true
        val stripped = text.replace(Regex("\\s+"), "")
        if (stripped.isEmpty()) return true
        return stripped.all { ch ->
            val type = Character.getType(ch).toByte()
            type == Character.START_PUNCTUATION ||
            type == Character.END_PUNCTUATION ||
            type == Character.DASH_PUNCTUATION ||
            type == Character.OTHER_PUNCTUATION ||
            type == Character.MATH_SYMBOL ||
            type == Character.CURRENCY_SYMBOL ||
            type == Character.MODIFIER_SYMBOL ||
            type == Character.OTHER_SYMBOL ||
            ch == '♡' || ch == '♥' || ch == '♪' || ch == '♫' ||
            ch == '〜' || ch == '～' || ch == '…' || ch == '─'
        }
    }

    /**
     * 构建翻译器显示名（调试信息：引擎 + det/ocr 组合 + 分批/自由文字开关 + PP-OCRv5 参数）。
     * 从 MangaFloatingService 阶段 4b 提取（纯函数，参数化无 Service 依赖）。
     */
    fun buildTranslatorDisplayName(
        translator: TranslationTextAPI?,
        detEngine: DetEngine,
        ocrEngine: OcrEngine,
        prefs: android.content.SharedPreferences
    ): String {
        val apiName = translator?.effectiveEngineName ?: "Unknown"
        val model = translator?.modelName ?: ""
        val apiStr = if (model.isNotEmpty()) "$apiName($model)" else apiName

        val det = when (detEngine) {
            DetEngine.MLKIT -> "MLKit"
            DetEngine.RT_DETR_V2 -> "RT-DETR"
            DetEngine.PP_OCR_V5 -> "PP-OCRv5"
            DetEngine.PP_OCR_V6 -> "PP-OCRv6"
        }
        val ocr = when (ocrEngine) {
            OcrEngine.MLKit -> "MLKit"
            OcrEngine.MangaOcr -> "manga-ocr"
            OcrEngine.PPOcrV5 -> "PP-OCRv5"
            OcrEngine.PPOcrV6 -> "PP-OCRv6"
        }

        val parts = mutableListOf(apiStr, "$det+$ocr")

        // 请求方式：读取新三态 MangaPageRequestMode（兼容旧 Incremental_Render）
        val pageMode = MangaRequestPolicy.pageRequestMode(prefs)
        val isRTDetrMangaOcr = detEngine == DetEngine.RT_DETR_V2 && ocrEngine == OcrEngine.MangaOcr
        val isPPOcrV5Standalone = detEngine == DetEngine.PP_OCR_V5 && ocrEngine == OcrEngine.PPOcrV5
        val isPPOcrV6Standalone2 = detEngine == DetEngine.PP_OCR_V6 && ocrEngine == OcrEngine.PPOcrV6
        val supportsOcrSplit = isRTDetrMangaOcr || isPPOcrV5Standalone || isPPOcrV6Standalone2
        when (pageMode) {
            MangaPageRequestMode.SPLIT_TWO -> parts.add(if (supportsOcrSplit) "分批✓" else "分批✗")
            MangaPageRequestMode.WHOLE_PAGE -> parts.add("整页")
            MangaPageRequestMode.PER_BUBBLE -> parts.add(if (supportsOcrSplit) "逐泡流式✓" else "逐泡")
        }

        // 自由文字：开关打开 + 检测器是 RT-DETR-V2
        val keepTextFreeEnabled = prefs.getBoolean(MangaModeConfig.KEY_KEEP_TEXT_FREE, true)
        if (keepTextFreeEnabled && detEngine == DetEngine.RT_DETR_V2) {
            parts.add("自由文字✓")
        } else if (keepTextFreeEnabled) {
            parts.add("自由文字✗")  // 开关打开但检测器不是 RT-DETR
        }

        // PP-OCRv5 参数（仅当检测器或识别器为 PP-OCRv5 时显示）
        if (detEngine == DetEngine.PP_OCR_V5 || ocrEngine == OcrEngine.PPOcrV5) {
            val boxThresh = prefs.getFloat("ppocr_det_box_thresh", 0.3f)
            val unclipRatio = prefs.getFloat("ppocr_det_unclip_ratio", 1.6f)
            val textScore = prefs.getFloat("ppocr_text_score_thresh", 0.5f)
            parts.add("box=%.2f unclip=%.1f score=%.2f".format(boxThresh, unclipRatio, textScore))
        }

        return parts.joinToString(" | ")
    }
}

/**
 * 用户主动停止翻译的专用异常。
 * 用独立类型而非普通 RuntimeException：漫画 collector 据此可靠识别「已取消」，
 * 不依赖 translationCancelled 标志（该标志可能被下一次翻译抢先重置导致竞态误报错）。
 */
class TranslationCancelledException : Exception("翻译已取消")
