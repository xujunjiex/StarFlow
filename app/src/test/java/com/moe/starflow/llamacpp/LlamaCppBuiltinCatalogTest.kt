package com.moe.starflow.llamacpp

import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 内置 LlamaCpp 模型补种与激活行为测试：
 * 1. 补种出的两个内置模型各自带自己的下载 key、均走 hy 专用通道；
 * 2. 选中任一内置模型都会把 `PREF_ACTIVE_IS_BUILTIN` 镜像置 true，切回导入模型则置 false。
 */
@RunWith(RobolectricTestRunner::class)
class LlamaCppBuiltinCatalogTest {

    @Test
    fun seedingRegistersBothBuiltinsWithOwnKeyAndHyProfile() {
        val app = RuntimeEnvironment.getApplication()
        LlamaCppModelStore.init(app)
        LlamaCppModelStore.ensureLoadedSync()

        val builtins = LlamaCppModelStore.models.value
            .filter { it.source == LlamaCppModelSource.BUILTIN }
        val a = builtins.firstOrNull { it.id == LlamaCppModelStore.BUILTIN_HYMT2_ID }
            ?: error("缺少 1.25-bit 内置条目")
        val b = builtins.firstOrNull { it.id == LlamaCppModelStore.BUILTIN_HYMT2_Q4KM_ID }
            ?: error("缺少 Q4_K_M 内置条目")

        // 各自带自己的下载 key（共用同一个 key 会让两行显示同一份下载状态）
        assertEquals("HY_MT2_GROUP", a.builtinModelKey)
        assertEquals("HY_MT2_Q4_KM", b.builtinModelKey)
        assertEquals("Hy-MT2-1.8B-Q4_K_M.gguf", b.fileName)
        // 内置模型的 gguf 由下载流水线放在 files/models/
        assertEquals("models", a.dirName)
        assertEquals("models", b.dirName)
        // 两个都走 hy 专用 prompt 通道
        assertTrue(a.hyProfile)
        assertTrue(b.hyProfile)
        // 内置默认参数同源
        val dflt = LlamaCppParams.forSource(LlamaCppModelSource.BUILTIN)
        assertEquals(dflt.topP, b.params.topP, 0.0001f)
        assertEquals(dflt.promptTemplate, b.params.promptTemplate)
    }

    /**
     * 激活**第二个**内置模型（Q4_K_M）同样要算「内置 Hy-MT2 激活」。
     * 否则 `TranslateTools` 的语言白名单与提示词通道都会按通用模型走。
     */
    @Test
    fun activatingSecondBuiltinAlsoMarksHyMt2Active() {
        val app = RuntimeEnvironment.getApplication()
        LlamaCppModelStore.init(app)
        LlamaCppModelStore.ensureLoadedSync()

        val prefs = CustomPreference.getInstance(app)
        prefs.setInt("Text_API", Constants.TextApi.AI.id)
        prefs.setInt("Text_AI", Constants.TextAI.HYMT2.id)

        LlamaCppModelStore.setActive(LlamaCppModelStore.BUILTIN_HYMT2_Q4KM_ID)
        assertTrue("选中 Q4_K_M 也算内置 Hy-MT2 激活", LlamaCppModelStore.isHyMt2Active())
        assertTrue(
            "prefs 镜像必须为 true（只有 prefs 的调用点靠它判断）",
            LlamaCppModelStore.isHyMt2ActiveFromPrefs(prefs),
        )

        // 导入的模型不该被算成内置
        val imported = LlamaCppModel(
            id = "imported:qwen.gguf",
            displayName = "Qwen",
            fileName = "qwen.gguf",
            sizeBytes = 0L,
            md5 = null,
            source = LlamaCppModelSource.IMPORTED,
            dirName = LlamaCppPaths.DIR_NAME,
            builtinModelKey = null,
            hyProfile = false,
        )
        LlamaCppModelStore.upsert(imported)
        LlamaCppModelStore.setActive(imported.id)
        assertTrue(!LlamaCppModelStore.isHyMt2Active())
        assertTrue(!LlamaCppModelStore.isHyMt2ActiveFromPrefs(prefs))
    }
}
