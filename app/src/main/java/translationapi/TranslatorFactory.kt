package translationapi

import android.content.Context
import com.moe.starflow.R
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.translate.LocalHeavyAware
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.cc.CcPack
import com.moe.starflow.translate.cc.ChineseConversionTranslation
import com.moe.starflow.translate.cc.ScriptVariant
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.KeystoreManager
import com.moe.starflow.utils.LogCollector
import translationapi.azuretranslation.AzureTranslation
import translationapi.baidutranslation.BaiduTranslationText
import translationapi.bingtranslation.BingTranslation
import translationapi.customtranslation.CustomTranslationText
import translationapi.deepltranslation.DeepLTranslation
import com.moe.starflow.llamacpp.LlamaCppModelStore
import com.moe.starflow.llamacpp.LlamaCppSharedHolder
import com.moe.starflow.llamacpp.LlamaCppTranslation
import translationapi.niutrans.NiuTranslation
import translationapi.nllbtranslation.NLLBSharedHolder
import translationapi.nllbtranslation.NLLBTranslation
import com.moe.starflow.me.apiconfig.BuiltinProviders
import com.moe.starflow.me.apiconfig.ConfigurationStorage
import com.moe.starflow.me.apiconfig.OpenAIProviderConfig
import translationapi.openaitranslation.OpenAITranslation
import translationapi.tencentcloud.TencentTranslationText
import translationapi.volctranslation.VolcTranslation

/**
 * 共享翻译引擎工厂：从 prefs（Text_API / Text_AI）创建 TranslationTextAPI。
 * 从 FloatingBallService.initialize / MangaFloatingService.initTranslator 的 when 块抽取，
 * 逻辑逐行保留。mode 决定 OpenAI 分支的提示词与续写格式：
 * - GAME / TEXT：游戏式纯文本 prompt（provider.systemPrompt），无漫画续写格式
 * - MANGA：漫画 prompt（provider.mangaSystemPrompt）+ continuationType + "[1] " prefill
 * 返回 null = 配置缺失或未知引擎（调用方自行提示）。
 */
object TranslatorFactory {

    private const val TAG = "TranslatorFactory"

    enum class Mode { GAME, MANGA, TEXT }

    /**
     * 所有会影响 [create] 返回实例或参数的 SharedPreferences key 唯一真值。
     * 悬浮窗服务与页面监听器统一复用 [isTextTranslatorPrefKey]，避免某处漏听子模型/厂商切换。
     */
    val TEXT_CONFIG_PREF_KEYS: Set<String> = setOf(
        "Text_API",
        "Text_AI",
        "OpenAI_Selected_Provider",
        "OpenAI_Providers",
        "Custom_Text_API",
        "Custom_Text_APIs",
        LlamaCppModelStore.PREF_ACTIVE_ID,
        CcPack.KEY_ENABLED,
        CcPack.KEY_TW_WORDING,
        "Niutrans_EncryptedKey",
        "Volc_ACCOUNT_EncryptedKey",
        "Volc_SECRETKEY_EncryptedKey",
        "Azure_EncryptedKey",
        "DeepL_Translate_HOST_EncryptedKey",
        "DeepL_Translate_APIKEY_EncryptedKey",
        "Baidu_Translate_ACCOUNT_EncryptedKey",
        "Baidu_Translate_SECRETKEY_EncryptedKey",
        "Tencent_Cloud_ACCOUNT_EncryptedKey",
        "Tencent_Cloud_SECRETKEY_EncryptedKey",
    )

    fun isTextTranslatorPrefKey(key: String?): Boolean =
        key != null && (key in TEXT_CONFIG_PREF_KEYS || key.startsWith("Custom_Text_API_"))

    /**
     * 文本翻译器实例的统一配置指纹（单一真值）：任何会影响实际请求引擎/厂商/模型/凭据/简繁策略的变化都会改变指纹。
     */
    fun textConfigFingerprint(context: Context, prefs: CustomPreference): String {
        val shared = prefs.getSharedPreferences()
        val textApi = prefs.getInt("Text_API", Constants.TextApi.BING.id)
        val textAi = prefs.getInt("Text_AI", Constants.TextAI.NLLB.id)
        val ccEnabled = CcPack.enabled(shared)
        val ccTw = shared.getBoolean(CcPack.KEY_TW_WORDING, false)
        val ccAvail = CcPack.isAvailable(context)
        val detail = when (textApi) {
            Constants.TextApi.OPENAI.id -> {
                val idx = prefs.getInt("OpenAI_Selected_Provider", 0)
                val providersHash = prefs.getString("OpenAI_Providers", "").hashCode()
                "oai=$idx:$providersHash"
            }
            Constants.TextApi.CUSTOM_TEXT.id -> {
                val idx = prefs.getInt("Custom_Text_API", 0)
                val listHash = prefs.getString("Custom_Text_APIs", "").hashCode()
                val slotHash = prefs.getString("Custom_Text_API_$idx", "").hashCode()
                "custom=$idx:$listHash:$slotHash"
            }
            Constants.TextApi.AI.id -> {
                if (textAi == Constants.TextAI.HYMT2.id) {
                    LlamaCppModelStore.init(context)
                    val m = LlamaCppModelStore.active()
                    if (m == null) {
                        "llama=none"
                    } else {
                        val p = m.params
                        "llama=${m.id}|${m.fileName}|${p.contextSize}|${p.threads}|${p.batchThreads}|${m.absoluteFile.isFile}"
                    }
                } else {
                    "nllb"
                }
            }
            Constants.TextApi.NIUTRANS.id -> "niu=${prefs.getString("Niutrans_EncryptedKey", "").hashCode()}"
            Constants.TextApi.VOLC.id -> "volc=${prefs.getString("Volc_ACCOUNT_EncryptedKey", "").hashCode()}:${prefs.getString("Volc_SECRETKEY_EncryptedKey", "").hashCode()}"
            Constants.TextApi.AZURE.id -> "azure=${prefs.getString("Azure_EncryptedKey", "").hashCode()}"
            Constants.TextApi.DEEPL.id -> "deepl=${prefs.getString("DeepL_Translate_HOST_EncryptedKey", "").hashCode()}:${prefs.getString("DeepL_Translate_APIKEY_EncryptedKey", "").hashCode()}"
            Constants.TextApi.BAIDU.id -> "baidu=${prefs.getString("Baidu_Translate_ACCOUNT_EncryptedKey", "").hashCode()}:${prefs.getString("Baidu_Translate_SECRETKEY_EncryptedKey", "").hashCode()}"
            Constants.TextApi.TENCENT.id -> "tencent=${prefs.getString("Tencent_Cloud_ACCOUNT_EncryptedKey", "").hashCode()}:${prefs.getString("Tencent_Cloud_SECRETKEY_EncryptedKey", "").hashCode()}"
            else -> "plain"
        }
        return "api=$textApi|ai=$textAi|cc=$ccEnabled:$ccTw:$ccAvail|$detail"
    }

    fun create(context: Context, prefs: CustomPreference, mode: Mode): TranslationTextAPI? {
        val shared = prefs.getSharedPreferences()
        if (!CcPack.enabled(shared)) return createDelegate(context, prefs, mode)
        if (CcPack.isAvailable(context) && isSimplifiedTraditionalPair(shared)) {
            // 简繁语向 + 表已就绪 ⇒ 这次翻译不会用到本地模型：把可能驻留的几百 MB~GB 换出。
            // （原本这件事由 createDelegate 顶部做；走替换表时 delegate 根本不会被创建，必须在这里补一次。
            //  只有「当前偏好语向就是简繁」才动手，否则会把用户接下来要用的模型误释放。）
            LlamaCppSharedHolder.releaseIfNotCurrent(null)
            NLLBSharedHolder.releaseIfNotCurrent(false)
            return ChineseConversionTranslation(
                context = context,
                prefs = shared,
                delegateFactory = { createDelegate(context, prefs, mode) },
            )
        }
        // 非简繁语向：**保持原有「建对象即建引擎」的语义**（配置缺失 / 模型未下载 / 凭据缺失
        // 的报错时机与空返回值都不能变），只是把委托预建好塞给路由器。
        val preloaded = createDelegate(context, prefs, mode) ?: return null
        return ChineseConversionTranslation(
            context = context,
            prefs = shared,
            preloadedDelegate = preloaded,
            delegateFactory = { createDelegate(context, prefs, mode) },
        )
    }

    /** 全局偏好语向是否为「简体 ⇄ 繁体」（决定首页状态栏/引擎名是否显示「简繁转换表」）。 */
    private fun isSimplifiedTraditionalPair(prefs: android.content.SharedPreferences): Boolean =
        ScriptVariant.directionOf(
            prefs.getString("Source_Language", "ja"),
            prefs.getString("Target_Language", "zh"),
        ) != null

    /**
     * 真正创建翻译引擎（原有逻辑逐行保留）。
     *
     * 由 [ChineseConversionTranslation] 在**遇到非简繁请求**时延迟调用：简繁请求永远不碰模型。
     */
    private fun createDelegate(context: Context, prefs: CustomPreference, mode: Mode): TranslationTextAPI? {
        // 引擎切换后换出旧共享模型：切到 NLLB/在线 API 时，缓存的 LlamaCpp 实例不再有调用方，
        // 立即把几百 MB ~ 几 GB 的模型换出内存（get() 只在 LlamaCpp 分支被调，切走后不会自动触发）
        LlamaCppModelStore.init(context)
        val textApi = prefs.getInt("Text_API", Constants.TextApi.BING.id)
        val textAi = prefs.getInt("Text_AI", Constants.TextAI.NLLB.id)
        val isLlamaSelected = textApi == Constants.TextApi.AI.id && textAi == Constants.TextAI.HYMT2.id
        val isNllbSelected = textApi == Constants.TextApi.AI.id && (textAi == Constants.TextAI.NLLB.id || textAi == 1)
        val activeModel = if (isLlamaSelected) LlamaCppModelStore.active() else null
        LlamaCppSharedHolder.releaseIfNotCurrent(activeModel)
        NLLBSharedHolder.releaseIfNotCurrent(isNllbSelected)
        return try {
            when (textApi) {
                Constants.TextApi.AI.id -> {
                    when (prefs.getInt("Text_AI", Constants.TextAI.NLLB.id)) {
                        Constants.TextAI.NLLB.id, 1 -> {  // 1 = 升级前 NLLB 旧值
                            LogCollector.d(TAG, "引擎初始化: NLLB Translation")
                            NLLBSharedHolder.get(context)
                        }
                        // 本地 GGUF 引擎（原 Hy-MT2 分支；Text_AI 持久化值 2 保持不变，老用户配置不失配）
                        Constants.TextAI.HYMT2.id -> {
                            if (activeModel == null) {
                                LogCollector.e(TAG, "未选择 LlamaCpp 模型（清单为空）")
                                null
                            } else {
                                LogCollector.d(TAG, "引擎初始化: LlamaCpp（${activeModel.displayName}）")
                                // 全 app 共享同一热模型实例：避免各自冷加载（冷加载后解码明显变慢）
                                LlamaCppSharedHolder.get(context, activeModel)
                            }
                        }
                        else -> {
                            LogCollector.e(TAG, "Unknown AI Translator: ${prefs.getInt("Text_AI", 0)}")
                            null
                        }
                    }
                }
                Constants.TextApi.BING.id -> BingTranslation()
                Constants.TextApi.NIUTRANS.id -> NiuTranslation(KeystoreManager.retrieveKey(context, "Niutrans")!!)
                Constants.TextApi.OPENAI.id -> createOpenAI(context, prefs, mode)
                Constants.TextApi.VOLC.id -> VolcTranslation(
                    KeystoreManager.retrieveKey(context, "Volc_ACCOUNT")!!,
                    KeystoreManager.retrieveKey(context, "Volc_SECRETKEY")!!
                )
                Constants.TextApi.AZURE.id -> AzureTranslation(KeystoreManager.retrieveKey(context, "Azure")!!)
                Constants.TextApi.DEEPL.id -> DeepLTranslation(
                    KeystoreManager.retrieveKey(context, "DeepL_Translate_HOST")!!,
                    KeystoreManager.retrieveKey(context, "DeepL_Translate_APIKEY")!!
                )
                Constants.TextApi.BAIDU.id -> BaiduTranslationText(
                    KeystoreManager.retrieveKey(context, "Baidu_Translate_ACCOUNT")!!,
                    KeystoreManager.retrieveKey(context, "Baidu_Translate_SECRETKEY")!!
                )
                Constants.TextApi.TENCENT.id -> TencentTranslationText(
                    KeystoreManager.retrieveKey(context, "Tencent_Cloud_ACCOUNT")!!,
                    KeystoreManager.retrieveKey(context, "Tencent_Cloud_SECRETKEY")!!
                )
                Constants.TextApi.CUSTOM_TEXT.id -> createCustom(prefs)
                else -> {
                    LogCollector.e(TAG, "Unknown Text API: $textApi")
                    null
                }
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "引擎创建异常: ${e.message}", e)
            null
        }
    }

    internal data class EffectiveMangaPrompts(
        val systemPrompt: String,
        val userPrompt: String,
        val singleSystemPrompt: String,
        val singleUserPrompt: String,
    )

    /**
     * 解析漫画模式实际生效的四条提示词。
     *
     * 自定义 provider 的漫画提示词若留空或保存的就是默认回退值，视为「未自定义」，
     * 单气泡路径应启用默认单气泡提示词；自定义了其它内容则不再替换单气泡提示词。
     */
    internal fun resolveEffectiveMangaPrompts(provider: OpenAIProviderConfig): EffectiveMangaPrompts {
        val systemPrompt = if (provider.isBuiltin) {
            provider.mangaSystemPrompt.ifEmpty { provider.defaultMangaSystemPrompt }
        } else {
            provider.mangaSystemPrompt.ifEmpty { BuiltinProviders.DEFAULT_MANGA_SYSTEM_PROMPT }
        }
        val userPrompt = if (provider.isBuiltin) {
            provider.mangaUserPrompt.ifEmpty { provider.defaultMangaUserPrompt }
        } else {
            provider.mangaUserPrompt.ifEmpty { BuiltinProviders.DEFAULT_MANGA_USER_PROMPT }
        }
        val usesDefaultSystemPrompt = provider.mangaSystemPrompt.isBlank() ||
            (!provider.isBuiltin &&
                provider.mangaSystemPrompt.trim() == BuiltinProviders.DEFAULT_MANGA_SYSTEM_PROMPT.trim())
        val usesDefaultUserPrompt = provider.mangaUserPrompt.isBlank() ||
            (!provider.isBuiltin &&
                provider.mangaUserPrompt.trim() == BuiltinProviders.DEFAULT_MANGA_USER_PROMPT.trim())
        return EffectiveMangaPrompts(
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            singleSystemPrompt = if (usesDefaultSystemPrompt) {
                BuiltinProviders.DEFAULT_MANGA_SINGLE_SYSTEM_PROMPT
            } else {
                ""
            },
            singleUserPrompt = if (usesDefaultUserPrompt) {
                BuiltinProviders.DEFAULT_MANGA_USER_PROMPT
            } else {
                ""
            },
        )
    }

    private fun createOpenAI(context: Context, prefs: CustomPreference, mode: Mode): OpenAITranslation? {
        val providerList = ConfigurationStorage.loadAllProviders(prefs)
        val selectedIndex = prefs.getInt("OpenAI_Selected_Provider", 0)
        if (providerList.isEmpty() || selectedIndex >= providerList.size) {
            LogCollector.e(TAG, "No OpenAI Provider Config Found")
            return null
        }
        val provider = providerList[selectedIndex]
        return if (mode == Mode.MANGA) {
            // 漫画：manga prompt + 续写格式控制（与 MangaFloatingService 原逻辑逐行一致）
            val effectiveContinuationType = if (provider.isBuiltin) provider.continuationType
            else OpenAIProviderConfig.CONTINUATION_NONE
            val prompts = resolveEffectiveMangaPrompts(provider)
            OpenAITranslation(
                apiKey = provider.apiKey,
                baseUrl = provider.baseUrl,
                model = provider.modelName,
                systemPrompt = prompts.systemPrompt,
                userPrompt = prompts.userPrompt,
                continuationType = effectiveContinuationType,
                prefillContent = if (effectiveContinuationType != OpenAIProviderConfig.CONTINUATION_NONE &&
                    effectiveContinuationType != OpenAIProviderConfig.CONTINUATION_JSON) "[1] " else "",
                autoAppendPath = provider.autoAppendPath,
                thinkingMode = provider.thinkingMode,
                appContext = context,
                singleSystemPrompt = prompts.singleSystemPrompt,
                singleUserPrompt = prompts.singleUserPrompt,
            )
        } else {
            // 游戏/文本：纯文本 prompt，无续写（与 FloatingBallService 原逻辑逐行一致）
            val effectiveSystemPrompt = if (provider.isBuiltin)
                provider.systemPrompt.ifEmpty { provider.defaultSystemPrompt }
            else provider.systemPrompt.ifEmpty { BuiltinProviders.DEFAULT_SYSTEM_PROMPT }
            val effectiveUserPrompt = if (provider.isBuiltin)
                provider.userPrompt.ifEmpty { provider.defaultUserPrompt }
            else provider.userPrompt.ifEmpty { BuiltinProviders.DEFAULT_USER_PROMPT }
            OpenAITranslation(
                apiKey = provider.apiKey,
                baseUrl = provider.baseUrl,
                model = provider.modelName,
                systemPrompt = effectiveSystemPrompt,
                userPrompt = effectiveUserPrompt,
                autoAppendPath = provider.autoAppendPath,
                thinkingMode = provider.thinkingMode,
                appContext = context
            )
        }
    }

    private fun createCustom(prefs: CustomPreference): CustomTranslationText? {
        val apiList = ConfigurationStorage.loadTextConfigList(prefs)
        val selectedIndex = prefs.getInt("Custom_Text_API", 0)
        if (apiList.isEmpty() || selectedIndex >= apiList.size) {
            LogCollector.e(TAG, "No Custom Text API Config Found")
            return null
        }
        return CustomTranslationText(apiList[selectedIndex].config)
    }

    /**
     * 本地引擎判定：NLLB / LlamaCpp（本地 GGUF）为本地离线推理，其余为联网 API。
     * 路由器（简繁）按**当前请求**如实回答（见 [LocalHeavyAware]）。
     */
    fun isLocal(translator: TranslationTextAPI): Boolean = when (translator) {
        is LocalHeavyAware -> translator.isLocalHeavyNow()
        is NLLBTranslation, is LlamaCppTranslation -> true
        else -> false
    }

    /**
     * 文本翻译页专用：createDelegate 内部已通过 LlamaCppSharedHolder 复用进程级热实例，
     * 这里直接委托 create(TEXT)（不再对包装后的实例裸判 `is LlamaCppTranslation`）。
     */
    fun createForText(context: Context, prefs: CustomPreference): TranslationTextAPI? =
        create(context, prefs, Mode.TEXT)

    /**
     * 引擎展示名：OpenAI 兼容显示实际模型名，本地 GGUF 显示当前模型名。用于页面引擎指示条。
     * 传入 [sourceLang] / [targetLang] 时按实际语向判定是否命中简繁替换表（如文本翻译页独立语向）；
     * 未传时按全局 `Source_Language` / `Target_Language` 判定。
     */
    fun engineLabel(
        context: Context,
        prefs: CustomPreference,
        sourceLang: String? = null,
        targetLang: String? = null,
    ): String {
        // 简繁语向且替换表已就绪：这次翻译不走模型，名称也必须如实显示，否则用户会以为还在调模型
        val shared = prefs.getSharedPreferences()
        val isCcPair = if (sourceLang != null && targetLang != null) {
            ScriptVariant.directionOf(sourceLang, targetLang) != null
        } else {
            isSimplifiedTraditionalPair(shared)
        }
        if (CcPack.enabled(shared) && CcPack.isAvailable(context) && isCcPair) {
            return context.getString(R.string.cc_pack_name)
        }
        return when (prefs.getInt("Text_API", Constants.TextApi.BING.id)) {
            Constants.TextApi.AI.id -> when (prefs.getInt("Text_AI", Constants.TextAI.NLLB.id)) {
                Constants.TextAI.NLLB.id, 1 -> "NLLB"
                Constants.TextAI.HYMT2.id -> {
                    LlamaCppModelStore.init(context)
                    LlamaCppModelStore.active()?.displayName ?: context.getString(R.string.llamacpp_name)
                }
                else -> context.getString(R.string.ai_engine_label)
            }
            Constants.TextApi.BING.id -> context.getString(R.string.bingapi_name)
            Constants.TextApi.NIUTRANS.id -> context.getString(R.string.niuapi_name)
            Constants.TextApi.OPENAI.id -> {
                val providers = ConfigurationStorage.loadAllProviders(prefs)
                val idx = prefs.getInt("OpenAI_Selected_Provider", 0)
                providers.getOrNull(idx)?.modelName ?: "OpenAI"
            }
            Constants.TextApi.VOLC.id -> context.getString(R.string.volcapi_name)
            Constants.TextApi.AZURE.id -> "Azure"
            Constants.TextApi.DEEPL.id -> "DeepL"
            Constants.TextApi.BAIDU.id -> context.getString(R.string.baiduapi_name)
            Constants.TextApi.TENCENT.id -> context.getString(R.string.tencentapi_name)
            Constants.TextApi.CUSTOM_TEXT.id -> context.getString(R.string.custom)
            else -> context.getString(R.string.translation_engine_label)
        }
    }
}
