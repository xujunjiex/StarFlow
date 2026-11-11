package com.moe.starflow.manga.engine

import com.moe.starflow.manga.debug.MangaDebugSliders
import com.moe.starflow.utils.CustomPreference
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PpWholePageDetectionTest {
    @Before fun resetPreferences() {
        CustomPreference::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        CustomPreference.getInstance(RuntimeEnvironment.getApplication()).getSharedPreferences().edit().clear().commit()
    }

    @Test fun largerWholePageLimitIsSelectableWithoutClamping() {
        val scale = MangaDebugSliders.SCALE_REGISTRY.first { it.name == "ppocr_limit_side_len" }.scale
        assertEquals(4000, scale.toIntValue(scale.max))
        assertEquals(3072, scale.toIntValue(scale.toSeek(3072f)))
    }

    @Test fun debugAndNormalUseTheSameAdjustableProbabilityThreshold() {
        val context = RuntimeEnvironment.getApplication()
        CustomPreference.getInstance(context).setFloat("ppocrv6_det_thresh", .1f)
        CustomPreference.getInstance(context).setFloat("ppocrv6_det_box_thresh", .1f)
        PPOcrV6Engine.refreshParams(context)
        val pred = FloatArray(64 * 64)
        for (y in 12..40) for (x in 10..38) pred[y * 64 + x] = .2f
        val normal = method("postprocessDet").invoke(PPOcrV6Engine, pred, 64, 64, 640, 640) as PPOcrDetGeometry.BoxScoreResult
        val debug = method("postprocessDetDebug").invoke(PPOcrV6Engine, pred, 64, 64, 640, 640) as PPOcrV6Engine.DebugDetResult
        assertTrue(normal.boxes.isNotEmpty())
        assertEquals(normal.boxes.size, debug.keptBoxes.size)
        for (box in normal.boxes) assertTrue(debug.keptBoxes.any { it.contentEquals(box) })
    }

    @Test fun largerLimitPreservesSourceResolutionForBothEngines() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = CustomPreference.getInstance(context)
        prefs.setInt("ppocr_limit_side_len", 3072)
        prefs.setInt("ppocrv6_limit_side_len", 3072)
        val source = android.graphics.Bitmap.createBitmap(2600, 500, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            PPOcrV5Engine.refreshParams(context)
            PPOcrV6Engine.refreshParams(context)
            for (engine in listOf(PPOcrV5Engine, PPOcrV6Engine)) {
                val method = engine.javaClass.getDeclaredMethod("preprocessDet", android.graphics.Bitmap::class.java).apply { isAccessible = true }
                val input = method.invoke(engine, source) as Triple<*, *, *>
                assertEquals(2592, input.third)
                assertEquals(512, input.second)
            }
            assertFalse(source.isRecycled)
        } finally { source.recycle() }
    }

    /** Desktop inference stays local; the app's actual Kotlin postprocessor consumes the full-page probabilities. */
    @Test fun wholePageModelComparisonUsesProductionPostprocessing() {
        val directory = System.getenv("PP_DESKTOP_PROBES")
        org.junit.Assume.assumeTrue(!directory.isNullOrBlank())
        val root = java.io.File(directory!!)
        PPOcrV6Engine.refreshParams(RuntimeEnvironment.getApplication())
        root.listFiles { f -> f.name.matches(Regex("page-[0-9]+-(small|medium)-[0-9]+\\.json")) }!!.sorted().forEach { file ->
            val row = org.json.JSONObject(file.readText())
            assertEquals(1, row.getInt("detCalls"))
            val bytes = java.io.File(root, row.getString("file")).readBytes()
            val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val pred = FloatArray(buffer.remaining()).also { buffer.get(it) }
            val args = arrayOf(pred, row.getInt("predH"), row.getInt("predW"), row.getInt("height"), row.getInt("width"))
            val started = System.nanoTime()
            val normal = method("postprocessDet").invoke(PPOcrV6Engine, *args) as PPOcrDetGeometry.BoxScoreResult
            row.put("postMs", (System.nanoTime() - started) / 1e6)
            val debug = method("postprocessDetDebug").invoke(PPOcrV6Engine, *args) as PPOcrV6Engine.DebugDetResult
            assertEquals(file.name, normal.boxes.size, debug.keptBoxes.size)
            normal.boxes.forEach { box -> assertTrue(file.name, debug.keptBoxes.any { it.contentEquals(box) }) }
            row.put("boxes", org.json.JSONArray(normal.boxes.mapIndexed { i, quad ->
                org.json.JSONObject().put("quad", org.json.JSONArray(quad.toList())).put("detScore", normal.scores[i])
            }))
            java.io.File(root, file.nameWithoutExtension + "-boxes.json").writeText(row.toString())
        }
    }

    private fun method(name: String) = PPOcrV6Engine.javaClass.getDeclaredMethod(name,
        FloatArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }
}
