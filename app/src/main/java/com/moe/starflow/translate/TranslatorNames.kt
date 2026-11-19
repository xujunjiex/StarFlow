package com.moe.starflow.translate

import android.content.Context
import com.moe.starflow.R
import com.moe.starflow.me.apiconfig.ConfigurationStorage
import com.moe.starflow.translate.cc.CcPack
import com.moe.starflow.translate.cc.ScriptVariant
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference

/** 翻译模型显示名单一来源（主页状态栏 / 阅读器翻译面板共用）。 */
object TranslatorNames {

    /**
     * 当前翻译模型名（NLLB / 本地 GGUF 模型 / 各 API），从 Text_API/Text_AI + 激活模型判断。
     *
     * ⚠️ 简繁语向且替换表已就绪时要**先**返回「简繁转换表」：这时确实没有在用任何模型，
     * 继续显示「Bing」之类的名字会让人以为整条链路还在联网。
     */
    fun of(context: Context, prefs: CustomPreference): String {
        val shared = prefs.getSharedPreferences()
        if (CcPack.enabled(shared) && CcPack.isAvailable(context) &&
            ScriptVariant.directionOf(
                shared.getString("Source_Language", "ja"),
                shared.getString("Target_Language", "zh"),
            ) != null
        ) {
            return context.getString(R.string.cc_pack_name)
        }
        return when (prefs.getInt("Text_API", Constants.TextApi.BING.id)) {
            Constants.TextApi.AI.id ->
                if (prefs.getInt("Text_AI", Constants.TextAI.NLLB.id) == Constants.TextAI.HYMT2.id) {
                    com.moe.starflow.llamacpp.LlamaCppModelStore.init(context)
                    com.moe.starflow.llamacpp.LlamaCppModelStore.active()?.displayName
                        ?: context.getString(R.string.llamacpp_name)
                } else "NLLB"
            Constants.TextApi.BING.id -> context.getString(R.string.bingapi_name)
            Constants.TextApi.NIUTRANS.id -> context.getString(R.string.niuapi_name)
            Constants.TextApi.OPENAI.id -> {
                val list = ConfigurationStorage.loadAllProviders(prefs)
                val i = prefs.getInt("OpenAI_Selected_Provider", 0)
                if (i < list.size) list[i].displayName(context) else context.getString(R.string.uniaiapi_name)
            }
            Constants.TextApi.VOLC.id -> context.getString(R.string.volcapi_name)
            Constants.TextApi.AZURE.id -> context.getString(R.string.azureapi_name)
            Constants.TextApi.DEEPL.id -> context.getString(R.string.deeplapi_name)
            Constants.TextApi.BAIDU.id -> context.getString(R.string.baiduapi_name)
            Constants.TextApi.TENCENT.id -> context.getString(R.string.tencentapi_name)
            Constants.TextApi.CUSTOM_TEXT.id -> context.getString(R.string.custom)
            else -> context.getString(R.string.bingapi_name)
        }
    }
}
