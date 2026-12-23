package translationapi.openaitranslation

import com.moe.starflow.me.apiconfig.OpenAIProviderConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * `OpenAITranslation` 请求构建的特征化测试。
 *
 * 这段逻辑是 CLAUDE.md 里记的「易踩坑重灾区」，此前完全没有测试覆盖：
 * - **assistant prefill 白名单守卫**：用户自定义 API 的 `continuationType` 默认是空字符串，
 *   给不支持续写的服务端发假 prefill 会让它 hang 到 30s 超时。
 *   所以只有 `standard` / `partial` / `prefix` 三种才放行，其余（含空串、未知值）一律不发。
 * - **thinkingMode 三态**：0=跟随模型默认（**必须完全不发参数**）／1=强制关闭／2=强制开启。
 *   0 时若误发 `thinking` 会让硅基流动等严格校验参数的模型直接 400。
 * - **JSON 模式**：智谱走 `response_format`，**不发** prefill。
 * - **上下文历史**：`updateContext(history, enabled)` 决定是否插入 user/assistant 对。
 *
 * ⚠️ `buildRequestBody` 是 private，这里用反射调用。签名叫法改了会在这里报
 * `NoSuchMethodException` —— 那就是提醒你同步更新本文件的契约。
 */
@RunWith(RobolectricTestRunner::class)
class OpenAITranslationRequestBodyTest {

    private fun api(
        continuationType: String = OpenAIProviderConfig.CONTINUATION_NONE,
        prefillContent: String = "",
        thinkingMode: Int = OpenAIProviderConfig.THINKING_DEFAULT,
        baseUrl: String = "https://api.example.com/v1",
        systemPrompt: String = "SYS usetolang",
        userPrompt: String = "USR usesourcetext",
        singleSystemPrompt: String = "",
        singleUserPrompt: String = "",
    ) = OpenAITranslation(
        apiKey = "test-key",
        baseUrl = baseUrl,
        model = "test-model",
        systemPrompt = systemPrompt,
        userPrompt = userPrompt,
        continuationType = continuationType,
        prefillContent = prefillContent,
        thinkingMode = thinkingMode,
        // appContext 只用于把错误文案本地化；Robolectric 下拿应用 Context 即可
        appContext = RuntimeEnvironment.getApplication(),
        singleSystemPrompt = singleSystemPrompt,
        singleUserPrompt = singleUserPrompt,
    )

    /**
     * 与生产路径一致：直接调用 `internal` 的 `buildRequestBody`，其中 `thinkingMode` 取自构造字段。
     */
    private fun buildBody(
        api: OpenAITranslation,
        systemPrompt: String = "SYS",
        userPrompt: String = "USR"
    ): JSONObject {
        val field = OpenAITranslation::class.java.getDeclaredField("thinkingMode")
        field.isAccessible = true
        val raw = api.buildRequestBody(systemPrompt, userPrompt, field.getInt(api))
        return JSONObject(raw)
    }

    private fun messages(body: JSONObject): JSONArray = body.getJSONArray("messages")

    private fun roles(body: JSONObject): List<String> {
        val arr = messages(body)
        return (0 until arr.length()).map { arr.getJSONObject(it).getString("role") }
    }

    private fun assistantMessageOrNull(body: JSONObject): JSONObject? {
        val arr = messages(body)
        for (i in 0 until arr.length()) {
            val msg = arr.getJSONObject(i)
            if (msg.getString("role") == "assistant") return msg
        }
        return null
    }

    // ── 基本结构 ──

    @Test
    fun messagesStartWithSystemAndEndWithUser() {
        val body = buildBody(api(), systemPrompt = "S", userPrompt = "U")
        assertEquals(listOf("system", "user"), roles(body))
        assertEquals("S", messages(body).getJSONObject(0).getString("content"))
        assertEquals("U", messages(body).getJSONObject(1).getString("content"))
    }

    @Test
    fun basicSamplingFieldsPresent() {
        val body = buildBody(api())
        assertEquals("test-model", body.getString("model"))
        assertEquals(1000, body.getInt("max_tokens"))
        assertEquals(false, body.getBoolean("stream"))
        assertTrue("必须带 temperature", body.has("temperature"))
    }

    // ── thinkingMode 三态 ──

    /** 0 = 跟随模型默认：**完全不发** thinking 参数（发出去会让严格校验的模型 400） */
    @Test
    fun thinkingDefaultOmitsParameterEntirely() {
        val body = buildBody(api(thinkingMode = OpenAIProviderConfig.THINKING_DEFAULT))
        assertFalse("THINKING_DEFAULT 不能发送 thinking 参数", body.has("thinking"))
    }

    @Test
    fun thinkingForceDisabledSendsDisabled() {
        val body = buildBody(api(thinkingMode = OpenAIProviderConfig.THINKING_FORCE_DISABLED))
        assertEquals(
            "disabled",
            body.getJSONObject("thinking").getString("type")
        )
    }

    @Test
    fun thinkingForceEnabledSendsEnabled() {
        val body = buildBody(api(thinkingMode = OpenAIProviderConfig.THINKING_FORCE_ENABLED))
        assertEquals(
            "enabled",
            body.getJSONObject("thinking").getString("type")
        )
    }

    /** 构造时传入的 thinkingMode 必须原样进入请求体（生产路径就是构造字段 → 方法参数） */
    @Test
    fun constructorThinkingModeReachesRequestBody() {
        val body = buildBody(api(thinkingMode = OpenAIProviderConfig.THINKING_FORCE_ENABLED))
        assertEquals("enabled", body.getJSONObject("thinking").getString("type"))
    }

    // ── assistant prefill 白名单守卫 ──

    @Test
    fun prefillStandardAddsAssistantWithoutExtraFlags() {
        val body = buildBody(
            api(continuationType = OpenAIProviderConfig.CONTINUATION_STANDARD, prefillContent = "[1]")
        )
        assertEquals(listOf("system", "user", "assistant"), roles(body))
        val assistant = assistantMessageOrNull(body)!!
        assertEquals("[1]", assistant.getString("content"))
        assertFalse("standard 不该带 partial", assistant.has("partial"))
        assertFalse("standard 不该带 prefix", assistant.has("prefix"))
    }

    @Test
    fun prefillPartialAddsPartialFlag() {
        val body = buildBody(
            api(continuationType = OpenAIProviderConfig.CONTINUATION_PARTIAL, prefillContent = "[1]")
        )
        assertEquals(true, assistantMessageOrNull(body)!!.getBoolean("partial"))
    }

    @Test
    fun prefillPrefixAddsPrefixFlag() {
        val body = buildBody(
            api(continuationType = OpenAIProviderConfig.CONTINUATION_PREFIX, prefillContent = "[1]")
        )
        assertEquals(true, assistantMessageOrNull(body)!!.getBoolean("prefix"))
    }

    /** ⚠️ 核心守卫：自定义 API 的 continuationType 默认是空串，绝不能因此发出 prefill */
    @Test
    fun emptyContinuationTypeSendsNoPrefill() {
        val body = buildBody(api(continuationType = "", prefillContent = "[1]"))
        assertEquals(listOf("system", "user"), roles(body))
        assertFalse("空 continuationType 必须不发 prefill", body.has("response_format"))
    }

    @Test
    fun unknownContinuationTypeSendsNoPrefill() {
        val body = buildBody(api(continuationType = "whatever", prefillContent = "[1]"))
        assertEquals(listOf("system", "user"), roles(body))
    }

    @Test
    fun noneContinuationTypeSendsNoPrefill() {
        val body = buildBody(
            api(continuationType = OpenAIProviderConfig.CONTINUATION_NONE, prefillContent = "[1]")
        )
        assertEquals(listOf("system", "user"), roles(body))
    }

    @Test
    fun blankPrefillContentSendsNoAssistantEvenForAllowedType() {
        val body = buildBody(
            api(continuationType = OpenAIProviderConfig.CONTINUATION_STANDARD, prefillContent = "")
        )
        assertEquals(listOf("system", "user"), roles(body))
    }

    // ── JSON 模式（智谱）──

    @Test
    fun jsonModeSendsResponseFormatAndNoPrefill() {
        val body = buildBody(
            api(continuationType = OpenAIProviderConfig.CONTINUATION_JSON, prefillContent = "[1]")
        )
        assertEquals(
            "json_object",
            body.getJSONObject("response_format").getString("type")
        )
        assertEquals("JSON 模式靠 response_format 控制，不能发 prefill", listOf("system", "user"), roles(body))
    }

    @Test
    fun nonJsonModeSendsNoResponseFormat() {
        val body = buildBody(api(continuationType = OpenAIProviderConfig.CONTINUATION_STANDARD))
        assertFalse(body.has("response_format"))
    }

    // ── 上下文历史 ──

    @Test
    fun enabledContextInsertsHistoryPairs() {
        val api = api()
        api.updateContext(listOf("原文1" to "译文1", "原文2" to "译文2"), enabled = true)
        val body = buildBody(api, systemPrompt = "S", userPrompt = "U")

        assertEquals(
            listOf("system", "user", "assistant", "user", "assistant", "user"),
            roles(body)
        )
        val arr = messages(body)
        assertEquals("翻译：原文1", arr.getJSONObject(1).getString("content"))
        assertEquals("译文1", arr.getJSONObject(2).getString("content"))
        assertEquals("翻译：原文2", arr.getJSONObject(3).getString("content"))
        assertEquals("译文2", arr.getJSONObject(4).getString("content"))
        assertEquals("U", arr.getJSONObject(5).getString("content"))
    }

    @Test
    fun disabledContextSkipsHistory() {
        val api = api()
        api.updateContext(listOf("原文1" to "译文1"), enabled = false)
        assertEquals(listOf("system", "user"), roles(buildBody(api)))
    }

    @Test
    fun enabledButEmptyContextSkipsHistory() {
        val api = api()
        api.updateContext(emptyList(), enabled = true)
        assertEquals(listOf("system", "user"), roles(buildBody(api)))
    }

    @Test
    fun contextAndPrefillCombineInOrder() {
        val api = api(continuationType = OpenAIProviderConfig.CONTINUATION_STANDARD, prefillContent = "[1]")
        api.updateContext(listOf("原文" to "译文"), enabled = true)
        assertEquals(
            listOf("system", "user", "assistant", "user", "assistant"),
            roles(buildBody(api))
        )
    }

    // ── buildSystemPrompt：上下文前缀 ──

    private fun buildSystemPrompt(api: OpenAITranslation, toLang: String): String =
        api.buildSystemPrompt(toLang)

    @Test
    fun systemPromptReplacesTargetLanguagePlaceholder() {
        val api = OpenAITranslation(
            apiKey = "k", model = "m",
            appContext = RuntimeEnvironment.getApplication(),
            systemPrompt = "翻译为usetolang", userPrompt = "u"
        )
        assertEquals("翻译为中文", buildSystemPrompt(api, "中文"))
    }

    @Test
    fun systemPromptGetsContextPrefixOnlyWhenContextIsOnAndNonEmpty() {
        val api = OpenAITranslation(
            apiKey = "k", model = "m",
            appContext = RuntimeEnvironment.getApplication(),
            systemPrompt = "P", userPrompt = "u"
        )
        // 上下文关
        assertFalse(buildSystemPrompt(api, "中文").startsWith("根据上下文"))

        // 开了但历史为空 → 也不加前缀
        api.updateContext(emptyList(), enabled = true)
        assertFalse(buildSystemPrompt(api, "中文").startsWith("根据上下文"))

        // 开了且有历史 → 加前缀
        api.updateContext(listOf("a" to "b"), enabled = true)
        val withPrefix = buildSystemPrompt(api, "中文")
        assertTrue(withPrefix.startsWith("根据上下文剧情进行翻译"))
        assertTrue("原提示词必须保留在前缀之后", withPrefix.endsWith("P"))
    }

    // ── buildUserPrompt：占位符替换 ──

    private fun buildUserPrompt(api: OpenAITranslation, text: String, from: String, to: String): String =
        api.buildUserPrompt(text, from, to)

    @Test
    fun userPromptReplacesSourceTextPlaceholder() {
        val api = OpenAITranslation(
            apiKey = "k", model = "m",
            appContext = RuntimeEnvironment.getApplication(),
            systemPrompt = "s", userPrompt = "将以下文本翻译：\n\nusesourcetext"
        )
        val out = buildUserPrompt(api, "こんにちは\n世界", "ja", "zh")
        assertTrue("原文必须被完整替换进模板", out.endsWith("こんにちは\n世界"))
        assertFalse(out.contains("usesourcetext"))
    }

    @Test
    fun userPromptLeavesNoUnreplacedPlaceholders() {
        val api = OpenAITranslation(
            apiKey = "k", model = "m",
            appContext = RuntimeEnvironment.getApplication(),
            systemPrompt = "s",
            userPrompt = "从usefromlang翻到usetolang：usesourcetext"
        )
        val out = buildUserPrompt(api, "hello", "en", "zh")
        assertFalse("usefromlang 必须被替换", out.contains("usefromlang"))
        assertFalse("usetolang 必须被替换", out.contains("usetolang"))
        assertFalse("usesourcetext 必须被替换", out.contains("usesourcetext"))
        assertTrue(out.contains("hello"))
    }

    // ── prepareRequest：单条纯文本 / 编号批量 / 思考模式精准门控 ──

    @Test
    fun prepareRequest_deepseekBatchUsesBetaPrefix_singlePlainUsesStandardWithoutPrefill() {
        val deepseek = api(
            baseUrl = "https://api.deepseek.com",
            continuationType = OpenAIProviderConfig.CONTINUATION_PREFIX,
            prefillContent = "[1] ",
            thinkingMode = OpenAIProviderConfig.THINKING_FORCE_DISABLED,
            systemPrompt = "BATCH_PROMPT usetolang [1]",
            singleSystemPrompt = "SINGLE_PROMPT usetolang",
        )

        val batch = deepseek.prepareRequest("[1] Hello\n[2] World", "en", "zh")
        assertEquals("https://api.deepseek.com/beta/chat/completions", batch.endpoint)
        assertTrue(batch.usingPrefill)
        assertFalse(batch.usingSinglePlainMode)
        val batchJson = JSONObject(batch.body)
        assertEquals(listOf("system", "user", "assistant"), roles(batchJson))
        assertTrue(assistantMessageOrNull(batchJson)!!.getBoolean("prefix"))
        assertTrue(messages(batchJson).getJSONObject(0).getString("content").startsWith("BATCH_PROMPT"))

        val single = deepseek.prepareRequest("The next day, Ivan...", "en", "zh")
        assertEquals("https://api.deepseek.com/chat/completions", single.endpoint)
        assertFalse(single.usingPrefill)
        assertTrue(single.usingSinglePlainMode)
        val singleJson = JSONObject(single.body)
        assertEquals(listOf("system", "user"), roles(singleJson))
        assertTrue(messages(singleJson).getJSONObject(0).getString("content").startsWith("SINGLE_PROMPT"))
    }

    @Test
    fun prepareRequest_forcedThinkingSuppressesPrefillEvenOnNumberedBatch() {
        val qwenThinking = api(
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            continuationType = OpenAIProviderConfig.CONTINUATION_PARTIAL,
            prefillContent = "[1] ",
            thinkingMode = OpenAIProviderConfig.THINKING_FORCE_ENABLED,
            systemPrompt = "BATCH_PROMPT usetolang",
            singleSystemPrompt = "SINGLE_PROMPT usetolang",
        )

        val batch = qwenThinking.prepareRequest("[1] Hello\n[2] World", "en", "zh")
        assertFalse("强制思考模式下不应发送 partial prefill", batch.usingPrefill)
        val json = JSONObject(batch.body)
        assertEquals(listOf("system", "user"), roles(json))
        assertEquals("enabled", json.getJSONObject("thinking").getString("type"))
    }

    @Test
    fun prepareRequest_zhipuJsonBatchKeepsResponseFormat_singlePlainOmitsResponseFormat() {
        val zhipu = api(
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            continuationType = OpenAIProviderConfig.CONTINUATION_JSON,
            prefillContent = "",
            systemPrompt = "JSON_PROMPT usetolang",
            singleSystemPrompt = "SINGLE_PROMPT usetolang",
        )

        val batch = zhipu.prepareRequest("[1] Hello\n[2] World", "en", "zh")
        assertTrue(batch.usingJsonMode)
        assertEquals("json_object", JSONObject(batch.body).getJSONObject("response_format").getString("type"))

        val single = zhipu.prepareRequest("The next day, Ivan...", "en", "zh")
        assertFalse(single.usingJsonMode)
        assertTrue(single.usingSinglePlainMode)
        assertFalse(JSONObject(single.body).has("response_format"))
        assertTrue(messages(JSONObject(single.body)).getJSONObject(0).getString("content").startsWith("SINGLE_PROMPT"))
    }

    @Test
    fun prepareRequest_customProviderSinglePlainSwitchesPromptAndNeverSendsPrefill() {
        val custom = api(
            continuationType = OpenAIProviderConfig.CONTINUATION_NONE,
            prefillContent = "",
            systemPrompt = "BATCH_PROMPT usetolang",
            singleSystemPrompt = "SINGLE_PROMPT usetolang",
        )

        val single = custom.prepareRequest("The next day, Ivan...", "en", "zh")
        assertFalse(single.usingPrefill)
        assertTrue(single.usingSinglePlainMode)
        val json = JSONObject(single.body)
        assertEquals(listOf("system", "user"), roles(json))
        assertTrue(messages(json).getJSONObject(0).getString("content").startsWith("SINGLE_PROMPT"))
    }

    @Test
    fun parseResponse_stripsOrphanAndPairedThinkTagsAndSkipsReasoningArrayParts() {
        val client = api()
        val orphanBody = """{"choices":[{"message":{"content":"</think>\n[1] 译文"}}]}"""
        assertEquals("[1] 译文", client.parseResponse(orphanBody))

        val arrayBody = """{"choices":[{"message":{"content":[{"type":"reasoning","text":"秘密推理"},{"type":"text","text":"<think>再想一下</think>\n正式译文"}]}}]}"""
        assertEquals("正式译文", client.parseResponse(arrayBody))
    }

    @Test
    fun parseResponse_rejectsReasoningOnlyResponseWithDiagnosticError() {
        val client = api()
        val body = """{"choices":[{"finish_reason":"length","message":{"content":"<think>仍在思考</think>","reasoning_content":"长思考内容"}}]}"""
        try {
            client.parseResponse(body)
            org.junit.Assert.fail("仅返回思考内容时必须抛出 IOException")
        } catch (e: java.io.IOException) {
            assertTrue("错误文案应提示思考/reasoning: ${e.message}",
                e.message.orEmpty().contains("reasoning", ignoreCase = true) ||
                    e.message.orEmpty().contains("thinking", ignoreCase = true))
        }
    }

    @Test
    fun parseSseStream_stripsSplitThinkTagsWithoutFlashingToOnPartial() {
        val client = api()
        val sse = listOf(
            """data: {"choices":[{"delta":{"content":"</th"}}]}""",
            """data: {"choices":[{"delta":{"content":"ink>\n[1] "}}]}""",
            """data: {"choices":[{"delta":{"content":"你好"}}]}""",
            """data: {"choices":[{"delta":{"content":"世界"},"finish_reason":"stop"}]}""",
            "data: [DONE]",
        ).joinToString("\n") + "\n"
        val partials = mutableListOf<String>()
        val source = okio.Buffer().writeUtf8(sse)
        val result = client.parseSseStream(source, onPartial = { partials.add(it) })
        assertEquals("[1] 你好世界", result)
        assertTrue(partials.isNotEmpty())
        assertTrue("onPartial 不得闪出 </think>: $partials", partials.none { it.contains("<") || it.contains("think", ignoreCase = true) })
    }

    @Test
    fun translatorFactory_customProviderWithDefaultSavedMangaPromptStillEnablesSinglePrompt() {
        val defaultSaved = OpenAIProviderConfig(
            name = "MyRelay",
            apiKey = "k",
            baseUrl = "https://relay.example.com/v1",
            modelName = "qwen3",
            systemPrompt = "S",
            userPrompt = "U",
            providerType = OpenAIProviderConfig.PROVIDER_TYPE_USER,
            mangaSystemPrompt = com.moe.starflow.me.apiconfig.BuiltinProviders.DEFAULT_MANGA_SYSTEM_PROMPT,
            mangaUserPrompt = com.moe.starflow.me.apiconfig.BuiltinProviders.DEFAULT_MANGA_USER_PROMPT,
        )
        val resolvedDefault = translationapi.TranslatorFactory.resolveEffectiveMangaPrompts(defaultSaved)
        assertEquals(
            com.moe.starflow.me.apiconfig.BuiltinProviders.DEFAULT_MANGA_SINGLE_SYSTEM_PROMPT,
            resolvedDefault.singleSystemPrompt,
        )

        val customized = defaultSaved.copy(mangaSystemPrompt = "自定义漫画提示词 usetolang")
        val resolvedCustom = translationapi.TranslatorFactory.resolveEffectiveMangaPrompts(customized)
        assertEquals("", resolvedCustom.singleSystemPrompt)
    }
}
