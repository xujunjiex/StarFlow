package com.moe.starflow.download

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class BubblePopModelCatalogTest {

    @Test
    fun modelKeyBubblePopHasUniqueStableId() {
        val all = ModelKey.values()
        assertEquals(1010, ModelKey.BUBBLE_POP.stableId)
        assertEquals("All ModelKey stableIds must be unique", all.size, all.map { it.stableId }.toSet().size)
    }

    @Test
    fun downloadInfoJsonContainsBubblePopWithExpectedSizeAndChecksum() {
        val ctx = RuntimeEnvironment.getApplication()
        val json = ctx.assets.open("models/downloadinfo.json").bufferedReader().use { it.readText() }
        val models = JSONObject(json).getJSONArray("models")
        var found: JSONObject? = null
        for (i in 0 until models.length()) {
            val item = models.getJSONObject(i)
            if (item.optString("model_key") == ModelKey.BUBBLE_POP.name) {
                found = item
                break
            }
        }
        assertNotNull("downloadinfo.json must contain BUBBLE_POP", found)
        val entry = found!!
        assertEquals("https://github.com/letmutex/bubble-pop", entry.getString("browser_url"))
        val files = entry.getJSONArray("files")
        assertEquals(1, files.length())
        val fileObj = files.getJSONObject(0)
        assertEquals("model.onnx", fileObj.getString("file_name"))
        assertEquals("https://raw.githubusercontent.com/letmutex/bubble-pop/main/model_fp16.onnx", fileObj.getString("download_url"))
        assertEquals(1904999L, fileObj.getLong("file_size"))
        assertEquals("ad3913a39a3fc15cd06107176b7f89be", fileObj.getString("checksum"))

        val repo = ModelDownloadRepository.getInstance(ctx)
        val info = repo.getModelInfo(ModelKey.BUBBLE_POP)
        assertNotNull(info)
        assertEquals(File(ctx.getExternalFilesDir(null), "bubblepop/model.onnx"), repo.targetFilePath(ModelKey.BUBBLE_POP))
    }
}
