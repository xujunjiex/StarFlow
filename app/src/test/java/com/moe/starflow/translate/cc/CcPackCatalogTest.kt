package com.moe.starflow.translate.cc

import com.moe.starflow.download.ModelKey
import com.moe.starflow.novel.translate.NovelEngineConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 下载清单守卫：8 个文件、固定上游 commit、MD5/大小与本地实测一致。
 *
 * 这些数值只要和上游文件对不上，下载流水线的 MD5 校验就会「下完即判损坏 → 删除 → 重下」循环，
 * 而界面上只会看到「未下载」。所以在这里钉死（做法同 `LlamaCppBuiltinCatalogTest`）。
 */
@RunWith(RobolectricTestRunner::class)
class CcPackCatalogTest {

    private fun entry(): JSONObject {
        val text = RuntimeEnvironment.getApplication().assets
            .open("models/downloadinfo.json").bufferedReader().use { it.readText() }
        val models = JSONObject(text).getJSONArray("models")
        return (0 until models.length())
            .map { models.getJSONObject(it) }
            .firstOrNull { it.getString("model_key") == CcPack.MODEL_KEY }
            ?: error("downloadinfo.json 缺少 ${CcPack.MODEL_KEY}")
    }

    @Test
    fun modelKeyEnumMatchesManifestKey() {
        assertEquals(CcPack.MODEL_KEY, ModelKey.ZH_SCRIPT_CC_GROUP.name)
    }

    @Test
    fun hasExactlyTheEightTables() {
        val files = entry().getJSONArray("files")
        val names = (0 until files.length()).map { files.getJSONObject(it).getString("file_name") }
        assertEquals(CcPack.FILES, names)
        assertEquals(CcPack.FILES.size, names.size)
    }

    @Test
    fun urlsArePinnedToUpstreamCommit() {
        val files = entry().getJSONArray("files")
        val prefix = "https://raw.githubusercontent.com/BYVoid/OpenCC/${CcPack.COMMIT}/data/dictionary/"
        (0 until files.length()).forEach { i ->
            val f = files.getJSONObject(i)
            val name = f.getString("file_name")
            assertEquals("$name 的下载地址必须钉在 ${CcPack.COMMIT}", prefix + name, f.getString("download_url"))
            assertEquals("https://github.com/BYVoid/OpenCC", entry().getString("browser_url"))
        }
    }

    @Test
    fun sizesAndChecksumsAreTheMeasuredUpstreamValues() {
        val expected = mapOf(
            "STCharacters.txt" to (36_026L to "f23030d441cdcf89fd3ba163ec44b6e6"),
            "STPhrases.txt" to (1_008_747L to "7ffc4a93d739f0c9eeb3261ba36c8718"),
            "TSCharacters.txt" to (104_520L to "d34fb766a0a6e31c849d9444dd19c82d"),
            "TSPhrases.txt" to (9_177L to "fd30968433f68e11ee32d9d88f7901a4"),
            "TWVariants.txt" to (978L to "b12ced336536fa47117c45df397f434d"),
            "TWPhrases.txt" to (20_253L to "3981abe01e17a6a4d13f8833ce1b02c8"),
            "TWPhrasesRev.txt" to (20_016L to "fe9fe2bf96359ae3538ce5514aefac66"),
            "HKVariants.txt" to (1_001L to "258a90b165cb0c8a16f5ea995825820c"),
        )
        val files = entry().getJSONArray("files")
        var total = 0L
        (0 until files.length()).forEach { i ->
            val f = files.getJSONObject(i)
            val name = f.getString("file_name")
            val (size, md5) = expected[name] ?: error("未钉住的文件：$name")
            assertEquals("$name 的 file_size 与实测不符", size, f.getLong("file_size"))
            assertEquals("$name 的 MD5 与实测不符", md5, f.getString("checksum"))
            assertTrue("$name 的 MD5 必须是 32 位", f.getString("checksum").length == 32)
            total += f.getLong("file_size")
        }
        assertEquals("8 个文件的总字节数变了：同步更新 CcPack.TOTAL_BYTES", CcPack.TOTAL_BYTES, total)
    }

    @Test
    fun novelEngineConfigWatchesTheSwitch() {
        // 小说队列缓存引擎实例：不改这里就会出现「开关改了不生效」
        assertTrue(NovelEngineConfig.affectsEngine(CcPack.KEY_ENABLED))
        assertTrue(NovelEngineConfig.affectsEngine(CcPack.KEY_TW_WORDING))
    }
}
