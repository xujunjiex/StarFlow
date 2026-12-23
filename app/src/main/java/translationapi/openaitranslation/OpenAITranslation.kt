/*
 * Copyright (C) 2024 murangogo
 *
 * This library is free software; you can redistribute it and/or modify it under
 * the terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation; either version 3 of the License, or (at your option)
 * any later version.
 *
 * This library is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License along
 * with this library; if not, write to the Free Software Foundation, Inc.,
 * 59 Temple Place, Suite 330, Boston, MA 02111-1307 USA
 */

package translationapi.openaitranslation

import translationapi.InFlightRequests
import translationapi.TranslationResponseDiagnostics

import android.content.Context
import com.moe.starflow.R
import com.moe.starflow.manga.config.MangaRequestPolicy
import com.moe.starflow.me.apiconfig.OpenAIProviderConfig
import com.moe.starflow.utils.ContextBudget
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.translate.ContextAwareTranslation
import com.moe.starflow.translate.CustomLocale
import com.moe.starflow.translate.TranslationRequest
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationOutputSanitizer
import com.moe.starflow.translate.TranslationTextAPI
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * OpenAI规范的AI翻译
 * 请求方法：POST
 * URL: {baseUrl}/chat/completions
 * 请求头设置Content-Type为application/json和Authorization
 * 请求参数放在请求体中，以json形式发送
 * 支持各种兼容OpenAI API的服务商
 */

class OpenAITranslation(
    private val apiKey: String,
    private val baseUrl: String = "https://api.openai.com/v1",
    private val model: String = "gpt-3.5-turbo",
    private val systemPrompt: String,
    private val userPrompt: String,
    private val maxTokens: Int = 1000,
    private val temperature: Float = 0.3f,
    private val continuationType: String = "none",
    private val prefillContent: String = "",
    private val autoAppendPath: Boolean = true,
    /** 思考模式：0=跟随模型默认（不发送 thinking 参数）/ 1=强制关闭 / 2=强制开启（见 OpenAIProviderConfig.THINKING_*） */
    private val thinkingMode: Int = OpenAIProviderConfig.THINKING_DEFAULT,
    /** 仅用于把用户可见的错误文案本地化（模型未选择 / HTTP 错误）。必须是可用的 Context，勿传 null。 */
    private val appContext: Context,
    /** 漫画模式下收到非编号单条纯文本时切换使用的无编号提示词（为空则沿用 [systemPrompt]）。 */
    private val singleSystemPrompt: String = "",
    private val singleUserPrompt: String = "",
) : TranslationTextAPI, ContextAwareTranslation {

    override val modelName: String get() = model
    override val supportsNumberedBatch: Boolean get() = true
    override val supportsMultiPageBatch: Boolean get() = true

    internal data class PreparedRequest(
        val endpoint: String,
        val body: String,
        val usingPrefill: Boolean,
        val usingJsonMode: Boolean,
        val usingSinglePlainMode: Boolean,
    )

    companion object {
        private const val TAG = "OpenAITranslation"
        private const val SOCKET_TIMEOUT = 90L // 90秒，AI接口（尤其第三方代理）冷启动/长文本响应偶尔超过 30s
        /** 列表接口超时：只查元数据，够不到基本就是网络/key 不通，早失败早反馈 */
        private const val MODELS_TIMEOUT = 15L
        /** 编号批量输入判定：仅当调用方确实传入 `[1] ...` 编号文本时才启用编号续写协议。 */
        private val NUMBERED_BATCH_INPUT_REGEX = Regex("""^\[1][ \t]""")

        internal fun isNumberedBatchInput(text: String): Boolean =
            NUMBERED_BATCH_INPUT_REGEX.containsMatchIn(text.trimStart())
    }

    // 上下文相关（动态更新，每次翻译前通过 updateContext 设置）
    @Volatile private var currentContextHistory: List<Pair<String, String>> = emptyList()
    @Volatile private var currentContextEnabled: Boolean = false

    /**
     * 更新上下文。每次翻译前调用，传入最新的历史对话。
     *
     * **按 token 预算裁剪**（不再是「按轮数」）：从最新往前累加，
     * `TokenEstimator.estimatePair` 装不下的最旧轮直接丢 —— 这就是「新开上下文」的效果。
     * 裁剪实现只有 `ContextBudget.trim` 一处（`FloatingBallService` / `TranslateUtils` 都走它）。
     *
     * @param budgetTokens 设置项 `ctx_token_budget` 的值；≤0 用默认档（调用方未指定的场合，如聊天引擎）
     */
    override fun updateContext(history: List<Pair<String, String>>, enabled: Boolean, budgetTokens: Int) {
        val budget = if (budgetTokens > 0) budgetTokens else ContextBudget.DEFAULT_TOKEN_BUDGET
        this.currentContextHistory =
            if (enabled) ContextBudget.trim(history, budget) else emptyList()
        this.currentContextEnabled = enabled
        LogCollector.d(
            TAG,
            "上下文: " + if (enabled) {
                "启用，保留 ${currentContextHistory.size}/${history.size} 轮（预算 $budget tok）"
            } else {
                "关闭"
            }
        )
    }

    // 创建协程作用域
    private val coroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val inFlight = InFlightRequests()

    private val JSON = "application/json; charset=utf-8".toMediaType()

    // 共享底层连接池与线程池，避免每页新建实例重复做 TCP/TLS 握手
    private val client = translationapi.SharedHttpClient.newBuilder()
        .connectTimeout(SOCKET_TIMEOUT, TimeUnit.SECONDS)
        .readTimeout(SOCKET_TIMEOUT, TimeUnit.SECONDS)
        .writeTimeout(SOCKET_TIMEOUT, TimeUnit.SECONDS)
        .build()

    /**
     * 「获取模型列表」专用客户端：共享 [client] 的连接池与线程池，只是超时短得多。
     * 用 90s 的话网络不通时按钮会卡在「获取中…」一分半，用户以为死机了。
     */
    private val modelsClient = client.newBuilder()
        .connectTimeout(MODELS_TIMEOUT, TimeUnit.SECONDS)
        .readTimeout(MODELS_TIMEOUT, TimeUnit.SECONDS)
        .writeTimeout(MODELS_TIMEOUT, TimeUnit.SECONDS)
        .build()

    override fun getTranslation(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        callback: (TranslationResult) -> Unit
    ) {
        startRequest(
            text = text,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            allowStream = false,
            onPhase = {},
            onPartial = {},
            callback = callback,
        )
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
    ): TranslationRequest = startRequest(
        text = text,
        sourceLanguage = sourceLanguage,
        targetLanguage = targetLanguage,
        // 仅当调用方显式订阅流式增量（如漫画交互、文本翻译、悬浮窗）且用户开启流式开关时启用 SSE；
        // 小说后台批与多页后台批传入 NOOP_PARTIAL，保持非流式 JSON，避免干扰不支持 SSE 的中转站。
        allowStream = onPartial !== TranslationTextAPI.NOOP_PARTIAL &&
            MangaRequestPolicy.isStreamOutputEnabled(appContext) &&
            continuationType != "json",
        onPhase = onPhase,
        onPartial = onPartial,
        callback = callback,
    )

    private fun startRequest(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        allowStream: Boolean,
        onPhase: (String) -> Unit,
        onPartial: (String) -> Unit,
        callback: (TranslationResult) -> Unit,
    ): TranslationRequest {
        // 在调用线程同步抓拍上下文快照，避免并发请求（不同章节或前台同页分批）在协程切线程前互相覆盖上下文
        val snapshotHistory = currentContextHistory
        val snapshotEnabled = currentContextEnabled
        val activeCall = AtomicReference<Call?>()
        val cancelled = AtomicBoolean(false)
        val job = inFlight.track(coroutineScope) {
            try {
                onPhase("generate")
                val result = translate(
                    text = text,
                    from = sourceLanguage,
                    to = targetLanguage,
                    stream = allowStream,
                    onPartial = onPartial,
                    callRef = activeCall,
                    cancelFlag = cancelled,
                    contextEnabled = snapshotEnabled,
                    contextHistory = snapshotHistory,
                )
                withContext(Dispatchers.Main) {
                    callback(TranslationResult.Success(result))
                }
            } catch (e: CancellationException) {
                // 协程被取消，不调用callback
                throw e
            } catch (e: Exception) {
                if (cancelled.get() || !currentCoroutineContext().isActive) {
                    throw CancellationException("OpenAI request cancelled", e)
                }
                if (e is IOException && !LogCollector.isVerboseDebugEnabled()) {
                    LogCollector.e(TAG, "Translation error: ${e.message ?: e.javaClass.simpleName}")
                } else {
                    LogCollector.e(TAG, "Translation error", e)
                }
                withContext(Dispatchers.Main) {
                    callback(TranslationResult.Error(e))
                }
            } finally {
                activeCall.set(null)
            }
        }
        // 无论来自单请求 cancel() 还是 cancelTranslation()/release() 的整批 cancelAll()，都能真正中断阻塞中的 OkHttp Call
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                cancelled.set(true)
                activeCall.getAndSet(null)?.cancel()
            }
        }
        return TranslationRequest {
            cancelled.set(true)
            activeCall.getAndSet(null)?.cancel()
            job.cancel()
        }
    }

    private suspend fun translate(
        text: String,
        from: String,
        to: String,
        stream: Boolean = false,
        onPartial: (String) -> Unit = {},
        callRef: AtomicReference<Call?>? = null,
        cancelFlag: AtomicBoolean? = null,
        contextEnabled: Boolean = currentContextEnabled,
        contextHistory: List<Pair<String, String>> = currentContextHistory,
    ): String = withContext(Dispatchers.IO) {
        ensureActive()

        // ⚠️ 模型名为空必须在这里拦下：不预置模型的厂商（DeepSeek / 通义千问）老用户升级后
        // selectedModelIndex 失去预设列表，applyMod 会归一成 modelName=""。
        // `"model": ""` 发出去只会拿到服务端一句看不懂的 400，用户不知道要去选模型。
        if (model.isBlank()) {
            throw IllegalStateException(appContext.getString(R.string.api_model_not_selected))
        }

        val prepared = prepareRequest(
            text = text,
            from = from,
            to = to,
            stream = stream,
            contextEnabled = contextEnabled,
            contextHistory = contextHistory,
        )
        LogCollector.v(TAG, "Request (stream=$stream, prefill=${prepared.usingPrefill}, singlePlain=${prepared.usingSinglePlainMode}): ${prepared.body}")

        val requestBuilder = Request.Builder()
            .url(prepared.endpoint)
            .post(prepared.body.toRequestBody(JSON))
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
        if (stream) {
            requestBuilder.addHeader("Accept", "text/event-stream")
        }
        val call = client.newCall(requestBuilder.build())
        callRef?.set(call)
        if (cancelFlag?.get() == true || !currentCoroutineContext().isActive) {
            callRef?.compareAndSet(call, null)
            call.cancel()
            throw CancellationException("OpenAI request cancelled")
        }
        try {
            call.execute().use { response ->
                ensureActive()
                val contentType = response.header("Content-Type")
                val statusCode = response.code

                if (!response.isSuccessful) {
                    val errorBody = response.body?.string() ?: ""
                    // 和「获取模型列表」走同一条文案（服务端说明优先），中文/英文随应用语言
                    throw IOException(extractServerError(errorBody, statusCode, contentType))
                }

                if (stream && contentType?.contains("application/json", ignoreCase = true) != true) {
                    val body = response.body ?: throw TranslationResponseDiagnostics.emptyBody(
                        "OpenAI-compatible API (model=$model)", statusCode, contentType
                    )
                    val ctx = currentCoroutineContext()
                    return@withContext parseSseStream(
                        source = body.source(),
                        statusCode = statusCode,
                        contentType = contentType,
                        onPartial = onPartial,
                        isCancelled = { !ctx.isActive },
                    )
                }

                // 非流式或服务端忽略 stream=true 直接返回了 JSON：按标准 JSON 解析
                val responseBody = response.body?.string().orEmpty()
                if (responseBody.isBlank()) {
                    throw TranslationResponseDiagnostics.emptyBody(
                        "OpenAI-compatible API (model=$model)", statusCode, contentType
                    )
                }
                LogCollector.v(TAG, "Response: $responseBody")
                parseResponse(responseBody)
            }
        } finally {
            callRef?.compareAndSet(call, null)
        }
    }

    /**
     * 按本次输入形态准备最终 endpoint 与 JSON 请求体：
     * - 仅当输入本身是 `[1] ...` 编号批量、厂商在支持续写白名单内且未强制开启思考时，才附带 `assistant` 续写前缀
     *   （DeepSeek 仅在真正发 `prefix: true` 时走 `/beta/chat/completions`，否则走标准 `/chat/completions`）；
     * - 漫画模式下收到非编号单条纯文本且未自定义漫画提示词时，自动切换为无编号单条提示词并关闭 `json_object` 约束，
     *   从协议源头避免单气泡页或逐气泡降级时模型输出 `[1] `。
     */
    internal fun prepareRequest(
        text: String,
        from: String,
        to: String,
        stream: Boolean = false,
        contextEnabled: Boolean = currentContextEnabled,
        contextHistory: List<Pair<String, String>> = currentContextHistory,
    ): PreparedRequest {
        val numberedBatchInput = isNumberedBatchInput(text)
        val useSinglePlainMode = singleSystemPrompt.isNotBlank() && !numberedBatchInput
        val activeSystemTemplate = if (useSinglePlainMode) singleSystemPrompt else systemPrompt
        val activeUserTemplate = if (useSinglePlainMode && singleUserPrompt.isNotBlank()) singleUserPrompt else userPrompt
        val allowPrefill = prefillContent.isNotEmpty() &&
            numberedBatchInput &&
            thinkingMode != OpenAIProviderConfig.THINKING_FORCE_ENABLED &&
            continuationType in setOf("standard", "partial", "prefix")
        val allowJsonResponseFormat = continuationType == "json" && !useSinglePlainMode

        val toLang = CustomLocale.getInstance(to).getDisplayName()
        val builtSystemPrompt = buildSystemPrompt(
            toLang = toLang,
            contextEnabled = contextEnabled,
            contextHistory = contextHistory,
            template = activeSystemTemplate,
        )
        val builtUserPrompt = buildUserPrompt(
            text = text,
            from = from,
            to = to,
            contextEnabled = contextEnabled,
            contextHistory = contextHistory,
            template = activeUserTemplate,
            systemTemplateForLog = activeSystemTemplate,
        )
        val body = buildRequestBody(
            systemPrompt = builtSystemPrompt,
            userPrompt = builtUserPrompt,
            thinkingMode = thinkingMode,
            stream = stream,
            contextEnabled = contextEnabled,
            contextHistory = contextHistory,
            allowPrefill = allowPrefill,
            allowJsonResponseFormat = allowJsonResponseFormat,
        )
        val usePrefixBetaEndpoint = allowPrefill && continuationType == "prefix"
        val endpoint = if (usePrefixBetaEndpoint) {
            if (autoAppendPath) {
                if (baseUrl.endsWith("/")) "${baseUrl}beta/chat/completions" else "$baseUrl/beta/chat/completions"
            } else {
                if (baseUrl.endsWith("/")) "${baseUrl}beta" else baseUrl
            }
        } else {
            if (autoAppendPath) {
                if (baseUrl.endsWith("/")) "${baseUrl}chat/completions" else "$baseUrl/chat/completions"
            } else {
                baseUrl
            }
        }
        return PreparedRequest(
            endpoint = endpoint,
            body = body,
            usingPrefill = allowPrefill,
            usingJsonMode = allowJsonResponseFormat,
            usingSinglePlainMode = useSinglePlainMode,
        )
    }

    internal fun buildSystemPrompt(
        toLang: String,
        contextEnabled: Boolean = currentContextEnabled,
        contextHistory: List<Pair<String, String>> = currentContextHistory,
        template: String = systemPrompt,
    ): String {
        val prompt = template.replace("usetolang", toLang)
        return if (contextEnabled && contextHistory.isNotEmpty()) {
            "根据上下文剧情进行翻译，保持角色语气和用词一致。\n\n$prompt"
        } else {
            prompt
        }
    }

    internal fun buildUserPrompt(
        text: String,
        from: String,
        to: String,
        contextEnabled: Boolean = currentContextEnabled,
        contextHistory: List<Pair<String, String>> = currentContextHistory,
        template: String = userPrompt,
        systemTemplateForLog: String = systemPrompt,
    ): String {
        val fromLang = CustomLocale.getInstance(from).getDisplayName()
        val toLang = CustomLocale.getInstance(to).getDisplayName()

        LogCollector.d(TAG, "翻译配置: model=$model, from=$from($fromLang), to=$to($toLang), continuationType=$continuationType, context=${if (contextEnabled) "${contextHistory.size}轮" else "关闭"}, chars=${text.length}")
        LogCollector.v(TAG, "SystemPrompt: $systemTemplateForLog")
        LogCollector.v(TAG, "UserPrompt模板: $template")

        val fullUserPrompt = template
            .replace("usefromlang", fromLang)
            .replace("usetolang", toLang)
            .replace("usesourcetext", text)

        LogCollector.v(TAG, "UserPrompt: $fullUserPrompt")

        return fullUserPrompt
    }

    internal fun buildRequestBody(
        systemPrompt: String,
        userPrompt: String,
        thinkingMode: Int = OpenAIProviderConfig.THINKING_DEFAULT,
        stream: Boolean = false,
        contextEnabled: Boolean = currentContextEnabled,
        contextHistory: List<Pair<String, String>> = currentContextHistory,
        allowPrefill: Boolean = thinkingMode != OpenAIProviderConfig.THINKING_FORCE_ENABLED,
        allowJsonResponseFormat: Boolean = true,
    ): String {
        val messages = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", systemPrompt)
            })
            // 上下文历史：插入历史 user/assistant 对
            if (contextEnabled && contextHistory.isNotEmpty()) {
                for ((src, tgt) in contextHistory) {
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", "翻译：$src")
                    })
                    put(JSONObject().apply {
                        put("role", "assistant")
                        put("content", tgt)
                    })
                }
            }
            put(JSONObject().apply {
                put("role", "user")
                put("content", userPrompt)
            })
            // 续写模式：添加 assistant prefill（JSON模式不加，靠 response_format 控制）
            // 仅对已知支持的续写类型且本次允许续写时启用，避免未知类型、单气泡纯文本或思考模式发送不兼容的 prefill
            if (allowPrefill && prefillContent.isNotEmpty() && continuationType in setOf("standard", "partial", "prefix")) {
                put(JSONObject().apply {
                    put("role", "assistant")
                    put("content", prefillContent)
                    when (continuationType) {
                        "partial" -> put("partial", true)   // 千问
                        "prefix" -> put("prefix", true)     // DeepSeek
                    }
                })
            }
        }

        val effectiveMaxTokens = maxOf(
            maxTokens,
            (com.moe.starflow.utils.TokenEstimator.estimate(userPrompt) * 2.2f).toInt().coerceIn(1000, 8192)
        )
        return JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("max_tokens", effectiveMaxTokens)
            put("temperature", temperature)
            put("stream", stream)
            // 思考模式三态：0=跟随模型默认（不发送参数，兼容不支持的模型如硅基流动 Hunyuan）；
            // 1=强制关闭（发送 disabled，针对"默认会思考"的推理模型）；2=强制开启（发送 enabled）
            when (thinkingMode) {
                OpenAIProviderConfig.THINKING_FORCE_DISABLED ->
                    put("thinking", JSONObject().apply { put("type", "disabled") })
                OpenAIProviderConfig.THINKING_FORCE_ENABLED ->
                    put("thinking", JSONObject().apply { put("type", "enabled") })
            }
            // 智谱AI结构化输出：强制JSON格式（单条纯文本模式不发）
            if (allowJsonResponseFormat && continuationType == "json") {
                put("response_format", JSONObject().apply {
                    put("type", "json_object")
                })
            }
        }.toString()
    }

    internal fun parseResponse(responseBody: String): String {
        val jsonObject = try {
            JSONObject(responseBody)
        } catch (e: Exception) {
            throw TranslationResponseDiagnostics.invalidResponse("OpenAI-compatible API", responseBody, e)
        }

        // 检查是否有错误
        if (jsonObject.has("error")) {
            val error = jsonObject.optJSONObject("error")
            val message = error?.optString("message")?.takeIf(String::isNotBlank)?.let {
                TranslationResponseDiagnostics.safeMessage(it)
            } ?: "Unknown error; response=${TranslationResponseDiagnostics.responsePreview(responseBody)}"
            val type = error?.optString("type")?.takeIf(String::isNotBlank) ?: "unknown"
            throw IOException("OpenAI API error ($type): $message")
        }

        // 获取翻译结果
        val choices = jsonObject.optJSONArray("choices")
            ?: throw IOException(
                "OpenAI-compatible API response is valid JSON but has no 'choices' array; " +
                    "model=$model, fields=${jsonObject.keys().asSequence().toList()}, " +
                    "response=${TranslationResponseDiagnostics.responsePreview(responseBody)}"
            )
        if (choices.length() == 0) {
            throw IOException(
                "OpenAI-compatible API returned an empty 'choices' array; model=$model, " +
                    "response=${TranslationResponseDiagnostics.responsePreview(responseBody)}"
            )
        }

        val firstChoice = choices.optJSONObject(0)
            ?: throw TranslationResponseDiagnostics.invalidResponse(
                "OpenAI-compatible API (model=$model)", responseBody,
                IllegalStateException("choices[0] is not an object")
            )
        val message = firstChoice.optJSONObject("message")
        val rawContent = message?.opt("content")
        val content = TranslationOutputSanitizer.clean(extractContentText(rawContent))

        LogCollector.v(TAG, "翻译结果: $content")

        if (content.isEmpty()) {
            val finishReason = firstChoice.optString("finish_reason", "unknown")
            val refusal = message?.optString("refusal")?.takeIf(String::isNotBlank)
            val messageState = if (message == null) "message is missing" else "message.content is missing or blank"
            val refusalDetail = refusal?.let {
                "; refusal=${TranslationResponseDiagnostics.responsePreview(it)}"
            }.orEmpty()
            val reasoningOnly = message?.optString("reasoning_content")?.isNotBlank() == true ||
                message?.optString("reasoning")?.isNotBlank() == true ||
                hasNonBlankRawText(rawContent)
            val reasoningNote = if (reasoningOnly) "; reasoning/thinking only" else ""
            throw IOException(
                "OpenAI-compatible API returned no translation text: $messageState$reasoningNote " +
                    "(model=$model, finish_reason=$finishReason$refusalDetail); " +
                    "response=${TranslationResponseDiagnostics.responsePreview(responseBody)}"
            )
        }

        return content
    }

    private fun hasNonBlankRawText(rawContent: Any?): Boolean = when (rawContent) {
        is String -> rawContent.isNotBlank()
        is JSONArray -> (0 until rawContent.length()).any { index ->
            rawContent.optJSONObject(index)?.optString("text")?.isNotBlank() == true
        }
        else -> false
    }

    /**
     * 解析 OpenAI 兼容 SSE 流（`data: {...}`）。
     * 兼容非标准中转站忽略 `stream: true`、直接返回整段 JSON 响应体的情况（首非空行以 `{` 开头时自动转交 [parseResponse]）。
     */
    internal fun parseSseStream(
        source: BufferedSource,
        statusCode: Int = 200,
        contentType: String? = "text/event-stream",
        onPartial: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): String {
        val filter = TranslationOutputSanitizer.createStreamFilter()
        var lastEmitted = ""
        var sawReasoningContent = false
        var sawRawContent = false
        var sawSseData = false
        var lastFinishReason: String? = null
        var lastRefusal: String? = null

        while (true) {
            if (isCancelled()) throw CancellationException("OpenAI SSE stream cancelled")
            val line = source.readUtf8Line() ?: break
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith(":")) continue

            // 中转站未设置 application/json 头却直接吐普通 JSON：读完剩余内容走常规解析
            if (!sawSseData && trimmed.startsWith("{")) {
                val rest = source.readUtf8()
                val fullBody = if (rest.isEmpty()) line else "$line\n$rest"
                LogCollector.v(TAG, "Response (SSE->JSON fallback): $fullBody")
                return parseResponse(fullBody)
            }

            if (!trimmed.startsWith("data:")) continue
            sawSseData = true
            val payload = trimmed.substring(5).trim()
            if (payload.isEmpty()) continue
            if (payload == "[DONE]") break

            val chunk = try {
                JSONObject(payload)
            } catch (e: Exception) {
                LogCollector.w(TAG, "忽略异常 SSE 分片: ${TranslationResponseDiagnostics.responsePreview(payload)}")
                continue
            }

            if (chunk.has("error")) {
                val error = chunk.optJSONObject("error")
                val message = error?.optString("message")?.takeIf(String::isNotBlank)?.let {
                    TranslationResponseDiagnostics.safeMessage(it)
                } ?: "Unknown error; response=${TranslationResponseDiagnostics.responsePreview(payload)}"
                val type = error?.optString("type")?.takeIf(String::isNotBlank) ?: "unknown"
                throw IOException("OpenAI API error ($type): $message")
            }

            val choices = chunk.optJSONArray("choices") ?: continue
            if (choices.length() == 0) continue
            val firstChoice = choices.optJSONObject(0) ?: continue
            if (!firstChoice.isNull("finish_reason")) {
                firstChoice.optString("finish_reason").takeIf(String::isNotBlank)?.let { lastFinishReason = it }
            }

            val delta = firstChoice.optJSONObject("delta") ?: firstChoice.optJSONObject("message") ?: continue
            if (!delta.isNull("refusal")) {
                delta.optString("refusal").takeIf(String::isNotBlank)?.let { lastRefusal = it }
            }
            val reasoningDelta = delta.optString("reasoning_content").takeIf(String::isNotBlank)
                ?: delta.optString("reasoning").takeIf(String::isNotBlank)
            if (reasoningDelta != null) sawReasoningContent = true
            val piece = extractContentText(delta.opt("content"))
            if (piece.isNotEmpty()) {
                sawRawContent = true
                val visible = filter.feed(piece)
                if (visible.isNotEmpty() && visible != lastEmitted) {
                    lastEmitted = visible
                    onPartial(visible)
                }
            }
        }

        val finalContent = filter.finish()
        if (finalContent.isEmpty()) {
            if (!sawSseData) {
                throw TranslationResponseDiagnostics.emptyBody(
                    "OpenAI-compatible API (model=$model)", statusCode, contentType
                )
            }
            val refusalDetail = lastRefusal?.let {
                "; refusal=${TranslationResponseDiagnostics.responsePreview(it)}"
            }.orEmpty()
            val reasoningNote =
                if (sawReasoningContent || sawRawContent) "; reasoning/thinking only" else ""
            throw IOException(
                "OpenAI-compatible API stream returned no translation text " +
                    "(model=$model, finish_reason=${lastFinishReason ?: "unknown"}$refusalDetail$reasoningNote)"
            )
        }
        LogCollector.d(TAG, "流式翻译完成: ${finalContent.length} 字符")
        return finalContent
    }

    private fun extractContentText(rawContent: Any?): String = when (rawContent) {
        is String -> rawContent
        is JSONArray -> (0 until rawContent.length()).mapNotNull { index ->
            val part = rawContent.optJSONObject(index) ?: return@mapNotNull null
            if (TranslationOutputSanitizer.isReasoningPartType(part.optString("type"))) {
                return@mapNotNull null
            }
            part.optString("text").takeIf(String::isNotBlank)
        }.joinToString("\n")
        else -> ""
    }

    override fun cancelTranslation() {
        inFlight.cancelAll()
    }

    override fun release() {
        cancelTranslation()
        coroutineScope.cancel() // 取消整个作用域
    }

    /**
     * 获取支持的模型列表（需要API支持）
     * @param callback 模型列表回调
     */
    fun getSupportedModels(callback: (List<String>?, String?) -> Unit) {
        coroutineScope.launch {
            val url = "$baseUrl/models"
            try {
                // 打 apiKey 长度而不是内容：401 排查时"key 是不是空的/是不是被截断"是最常见原因
                LogCollector.d(TAG, "获取模型列表: GET $url（apiKey 长度=${apiKey.length}）")
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .addHeader("Authorization", "Bearer $apiKey")
                    .build()

                modelsClient.newCall(request).execute().use { response ->
                    val responseBody = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val detail = extractServerError(
                            responseBody, response.code, response.header("Content-Type")
                        )
                        LogCollector.e(TAG, "获取模型列表失败 $detail")
                        throw IOException(detail)
                    }

                    if (responseBody.isBlank()) {
                        throw TranslationResponseDiagnostics.emptyBody(
                            "OpenAI-compatible model-list API", response.code, response.header("Content-Type")
                        )
                    }
                    val jsonObject = try {
                        JSONObject(responseBody)
                    } catch (e: Exception) {
                        throw TranslationResponseDiagnostics.invalidResponse(
                            "OpenAI-compatible model-list API", responseBody, e
                        )
                    }
                    val data = jsonObject.optJSONArray("data")
                        ?: throw TranslationResponseDiagnostics.invalidResponse(
                            "OpenAI-compatible model-list API", responseBody,
                            IllegalStateException("data array is missing")
                        )
                    val models = mutableListOf<String>()

                    for (i in 0 until data.length()) {
                        val model = data.getJSONObject(i)
                        val id = model.optString("id")
                        if (id.isBlank()) {
                            throw TranslationResponseDiagnostics.invalidResponse(
                                "OpenAI-compatible model-list API", responseBody,
                                IllegalStateException("data[$i].id is missing or blank")
                            )
                        }
                        models.add(id)
                    }

                    LogCollector.d(TAG, "获取模型列表成功: ${models.size} 个")
                    withContext(Dispatchers.Main) {
                        callback(models, null)
                    }
                }
            } catch (e: Exception) {
                LogCollector.e(TAG, "获取模型列表异常: $url", e)
                withContext(Dispatchers.Main) {
                    callback(
                        null,
                        TranslationResponseDiagnostics.safeMessage(
                            e.message?.takeIf(String::isNotBlank) ?: e.javaClass.simpleName
                        )
                    )
                }
            }
        }
    }

    /**
     * 从错误响应里取一句能直接展示给用户的说明。
     *
     * OpenAI 兼容格式是 `{"error":{"message":"..."}}` —— 服务端那句话本身最有用
     * （如 DeepSeek 的 "Authentication Fails, Your api key: xxx is invalid"），
     * 直接把原始 JSON 丢给用户既难看又难读。取不到才退回状态码 + 响应体片段。
     */
    private fun extractServerError(body: String, code: Int, contentType: String? = null): String {
        val message = try {
            JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
        } catch (e: Exception) {
            ""   // 响应体不是 JSON（网关/代理返回的 HTML 等）
        }
        val detail = if (message.isNotBlank()) {
            TranslationResponseDiagnostics.safeMessage(message)
        } else {
            TranslationResponseDiagnostics.responsePreview(body)
        }
        val typeSuffix = contentType?.takeIf(String::isNotBlank)?.let { " ($it)" }.orEmpty()
        return when {
            message.isNotBlank() && (code == 401 || code == 403) ->
                appContext.getString(R.string.api_http_unauthorized, code, detail) + typeSuffix
            else -> appContext.getString(R.string.api_http_error, code, detail) + typeSuffix
        }
    }
}
