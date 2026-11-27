package com.moe.starflow.manga.engine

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

    @Test fun rejectedProbabilityProposalsCannotVetoTranslatedBubbleErasure() {
        val context=RuntimeEnvironment.getApplication()
        val prefs=CustomPreference.getInstance(context)
        for(v6 in listOf(true,false)) {
            val prefix=if(v6) "ppocrv6" else "ppocr"
            prefs.setFloat("${prefix}_det_thresh",.3f)
            prefs.setFloat("${prefix}_det_box_thresh",.5f)
            if(v6) PPOcrV6Engine.refreshParams(context) else PPOcrV5Engine.refreshParams(context)
            val pred=FloatArray(180*180)
            for(y in 70..105) for(x in 73..85) pred[y*180+x]=.95f
            for(y in 45..55) for(x in 115..130) pred[y*180+x]=.35f
            val engine:Any=if(v6) PPOcrV6Engine else PPOcrV5Engine
            val debug=method("postprocessDetDebug",engine).invoke(engine,pred,180,180,180,180)
            val (kept,discarded,roster)=when(debug) {
                is PPOcrV6Engine.DebugDetResult -> Triple(debug.keptBoxes,debug.discardedBoxes,debug.sourceMembers)
                is PPOcrV5Engine.DebugDetResult -> Triple(debug.keptBoxes,debug.discardedBoxes,debug.sourceMembers)
                else -> error("Unexpected DET result")
            }
            assertEquals(1,kept.size)
            assertEquals(1,discarded.size)
            val source=android.graphics.Bitmap.createBitmap(180,180,android.graphics.Bitmap.Config.ARGB_8888).apply {
                eraseColor(android.graphics.Color.GRAY)
                for(y in 20..159) for(x in 20..159) setPixel(x,y,
                    if(x<23||x>156||y<23||y>156) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
                for(y in 70..105) for(x in 75..83) setPixel(x,y,android.graphics.Color.BLACK)
            }
            val captured=com.moe.starflow.manga.types.captureOriginalGeometry(180,180,roster,kept)
            val bubble=com.moe.starflow.manga.types.TranslatedBubble(android.graphics.Rect(65,60,110,120),"原文",".",
                android.graphics.Color.WHITE,20f,originalGeometry=captured.single())
            val result=com.moe.starflow.manga.render.OverlayRenderer.renderOverlay(source,listOf(bubble),
                bgColor=android.graphics.Color.TRANSPARENT,fontSize=8f,autoFit=false,
                eraser=com.moe.starflow.manga.render.erase.SolidFillEraser(),
                eraseContext=com.moe.starflow.manga.render.erase.EraseRenderContext(source))
            assertTrue("A score-rejected diagnostic proposal over blank background must not block actual ink removal",
                (70..105).sumOf { y -> (75..83).count { x -> result.getPixel(x,y)==android.graphics.Color.WHITE } }>100)
            result.recycle();source.recycle()
        }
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
            val output=java.io.File(root, file.nameWithoutExtension + "-boxes.json")
            val previous=output.takeIf { it.exists() }?.let { org.json.JSONObject(it.readText()) }
            row.put("detRoster",org.json.JSONArray(debug.sourceMembers.map { org.json.JSONArray(it.toList()) }))
            row.put("boxes", org.json.JSONArray(normal.boxes.mapIndexed { i, quad ->
                val prior=previous?.getJSONArray("boxes")?.optJSONObject(i)
                if(prior!=null)assertEquals(prior.getJSONArray("quad").toString(),org.json.JSONArray(quad.toList()).toString())
                (prior ?: org.json.JSONObject()).put("quad", org.json.JSONArray(quad.toList())).put("detScore", normal.scores[i])
                    .put("sourceId",debug.keptBoxes.indices.filter { debug.keptBoxes[it].contentEquals(quad) }.singleOrNull() ?: -1)
            }))
            if(previous?.optBoolean("recComplete")==true) {
                row.put("recComplete",true).put("recMs",previous.getDouble("recMs")).put("recModelSha256",previous.getString("recModelSha256"))
            }
            output.writeText(row.toString())
        }
    }

    private fun method(name: String, engine:Any=PPOcrV6Engine) = engine.javaClass.getDeclaredMethod(name,
        FloatArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }
}
