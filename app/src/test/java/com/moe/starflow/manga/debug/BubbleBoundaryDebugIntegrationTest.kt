package com.moe.starflow.manga.debug

import android.graphics.Bitmap
import com.moe.starflow.manga.render.erase.BoundaryFixture
import com.moe.starflow.manga.types.OcrResult
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BubbleBoundaryDebugIntegrationTest {
    @Test fun groupPickerStaysCompactSelectsLastGroupAndClosesWithItsOwner() {
        val activity = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val fixture = BoundaryFixture().apply { bubble() }
        val result = fixture.analyze().results.single()
        val page = com.moe.starflow.manga.render.erase.BoundaryPage(
            List(30) { result.copy(group=result.group.copy(id=it)) },0,0,0)
        val selections = mutableListOf<BoundaryDebugOptions>()
        val controls = BubbleBoundaryDebugControls(activity,page,{ _, options -> selections += options },{})
        val root = android.widget.FrameLayout(activity).apply { addView(controls,android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.WRAP_CONTENT)) }
        activity.setContentView(root)
        root.measure(android.view.View.MeasureSpec.makeMeasureSpec(400,android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(800,android.view.View.MeasureSpec.EXACTLY))
        root.layout(0,0,400,800)
        try {
            assertTrue("Debug controls must occupy one compact floating row",controls.measuredHeight <= 52*activity.resources.displayMetrics.density)
            fun wholePage(v: android.view.View): android.view.View? {
                if (v is android.widget.TextView && v.text.toString().contains(activity.getString(com.moe.starflow.R.string.dev_boundary_whole_page))) return v
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) wholePage(v.getChildAt(i))?.let { return it }
                return null
            }
            val selector = wholePage(controls)
            assertNotNull("Whole-page selector must be directly reachable",selector)
            selector!!.performClick()
            val popup = org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).latestListPopupWindow
            assertNotNull("Group picker must open an anchored list",popup)
            assertTrue(popup.isShowing)
            val density = activity.resources.displayMetrics.density
            assertTrue("Long pages need a bounded, scrolling list",popup.height <= 264*density)
            assertTrue("Picker must leave the page visible",popup.width <= 280*density)
            popup.listView!!.performItemClick(null,30,30)
            assertEquals(29,selections.single().selectedGroup)
            assertFalse(popup.isShowing)
            selector.performClick()
            assertTrue(popup.isShowing)
            root.removeView(controls)
            assertFalse("Detached debug controls must dismiss their popup",popup.isShowing)
        } finally { activity.finish() }
    }
    @Test fun rejectedMergedGroupStillShowsItsIndependentBoundaryCandidates() {
        val f = BoundaryFixture(300,190)
        f.bubble(15,25,140,165); f.bubble(155,25,280,165)
        val page = f.analyze(f.group(members=listOf(f.quad(55f,65f,100f,120f),f.quad(195f,65f,240f,120f))))
        assertNull(page.results.single().interior)
        assertEquals(2,page.regions().size)
        val source = Bitmap.createBitmap(f.pixels,f.w,f.h,Bitmap.Config.ARGB_8888)
        val output = BubbleBoundaryDebugOverlay.render(source,page,BoundaryDebugLayers(interior = true)) {}
        try {
            assertNotEquals(source.getPixel(75,95),output.getPixel(75,95))
            assertNotEquals(source.getPixel(215,95),output.getPixel(215,95))
            assertEquals(source.getPixel(145,95),output.getPixel(145,95))
        } finally { output.recycle(); source.recycle() }
    }
    @Test fun readerPreparedFrameExposesDetailsAndExistingPpParameterControls() = runBlocking {
        val activity=org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val source=Bitmap.createBitmap(20,20,Bitmap.Config.ARGB_8888)
        val controller=com.moe.starflow.mangaimport.reader.ReaderMangaDebugController(activity,this,{ source },{0},{false},{_,_->})
        val fixture=BoundaryFixture().apply { bubble() }
        val frame=MangaPageDebugFrame(source,fixture.analyze(),listOf("frame detail")) { source.copy(Bitmap.Config.ARGB_8888,true) }
        var renderedLayers=BoundaryDebugLayers.DEFAULT
        val session=BoundaryDebugSession.start(this,true,{true},{Unit},{_,layers -> renderedLayers=layers;layers},{})!!
        controller.javaClass.getDeclaredField("session").apply { isAccessible=true }.set(controller,session)
        try {
            val method=controller.javaClass.getDeclaredMethod("show",Int::class.javaPrimitiveType,com.moe.starflow.manga.types.DetEngine::class.java,
                MangaPageDebugFrame::class.java,java.util.concurrent.atomic.AtomicReference::class.java).apply { isAccessible=true }
            method.invoke(controller,0,com.moe.starflow.manga.types.DetEngine.PP_OCR_V6,frame,
                java.util.concurrent.atomic.AtomicReference(BoundaryDebugOptions()))
            fun find(root: android.view.View,text: String): android.view.View? {
                if(root is android.widget.TextView && root.text.toString()==text) return root
                if(root is android.view.ViewGroup) for(i in 0 until root.childCount) find(root.getChildAt(i),text)?.let { return it }
                return null
            }
            val dialog=controller.javaClass.getDeclaredField("dialog").apply { isAccessible=true }.get(controller) as android.app.Dialog
            val decor=dialog.window!!.decorView
            assertNotNull(find(decor,activity.getString(com.moe.starflow.R.string.reader_debug_details)))
            val paramsPanel = controller.javaClass.getDeclaredField("paramsPanel").apply { isAccessible = true }.get(controller) as android.view.View
            val bottomDock = paramsPanel.parent as android.view.View
            val dockColor = (bottomDock.background as? android.graphics.drawable.ColorDrawable)?.color
            assertNotNull("底部菜单栏必须具备纯色背景", dockColor)
            assertEquals("底部菜单栏不得透明", 255, android.graphics.Color.alpha(dockColor!!))
            assertEquals("参数面板初始应折叠隐藏", android.view.View.GONE, paramsPanel.visibility)
            val paramsBtn = find(decor,activity.getString(com.moe.starflow.R.string.reader_debug_parameters))!!
            paramsBtn.performClick()
            assertEquals("点击参数调节应展开非遮挡底部面板", android.view.View.VISIBLE, paramsPanel.visibility)
            assertNull("参数调节不应再弹出居中遮挡 Dialog", controller.javaClass.getDeclaredField("toolsDialog").apply { isAccessible = true }.get(controller))
            fun sliders(v: android.view.View): Int = (if(v is android.widget.SeekBar) 1 else 0)+
                if(v is android.view.ViewGroup) (0 until v.childCount).sumOf { sliders(v.getChildAt(it)) } else 0
            assertTrue(sliders(paramsPanel)>0)
            fun unsafeDarkPanel(v: android.view.View): Boolean {
                val bg=(v.background as? android.graphics.drawable.ColorDrawable)?.color
                if(bg!=null && android.graphics.Color.alpha(bg)>150 && android.graphics.Color.red(bg)<60 &&
                    android.graphics.Color.green(bg)<60 && android.graphics.Color.blue(bg)<60) return true
                return v is android.view.ViewGroup && (0 until v.childCount).any { unsafeDarkPanel(v.getChildAt(it)) }
            }
            assertFalse("Light reader must not contain a fixed dark slider surface",unsafeDarkPanel(paramsPanel))
            paramsBtn.performClick()
            assertEquals("再次点击参数调节应收起面板", android.view.View.GONE, paramsPanel.visibility)
            find(decor,activity.getString(com.moe.starflow.R.string.reader_debug_details))!!.performClick()
            val tools=controller.javaClass.getDeclaredField("toolsDialog").apply { isAccessible=true }.get(controller) as android.app.Dialog
            assertTrue(tools.isShowing)
            tools.dismiss()
            val layersButton = find(decor,activity.getString(com.moe.starflow.R.string.dev_boundary_layers)+" ▾")!!
            layersButton.performClick()
            val layerPopup=org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).latestListPopupWindow
            layerPopup.listView!!.performItemClick(null,4,4)
            session.awaitIdle()
            assertEquals(BoundaryDebugLayers.DEFAULT.copy(textMask = true), renderedLayers)
            controller.close();assertFalse(dialog.isShowing);assertFalse(tools.isShowing)
        } finally { controller.close();session.awaitClosed();source.recycle();activity.finish() }
    }
    @Test fun originalLayerReturnsUnmodifiedCopyAndMaskLayerUsesOnlyAcceptedPlanPixels() {
        val f=BoundaryFixture().apply { bubble() }
        val page=f.analyze()
        val source=Bitmap.createBitmap(f.pixels,f.w,f.h,Bitmap.Config.ARGB_8888)
        val roi=com.moe.starflow.manga.render.erase.BoundaryRoi(10,10,20,20)
        val mask=ByteArray(roi.area).apply { this[22]=1 }
        val entry=com.moe.starflow.manga.render.erase.ErasePlanEntry(0,"frame",0,roi,
            com.moe.starflow.manga.render.erase.EraseRefusal.ACCEPTED,textMask=mask)
        val plan=com.moe.starflow.manga.render.erase.ErasePagePlan(f.w,f.h,listOf(entry),page)
        val original=BubbleBoundaryDebugOverlay.render(source,page,BoundaryDebugLayers.NONE) {}
        val output=BubbleBoundaryDebugOverlay.render(source,page,BoundaryDebugLayers(textMask = true),BoundaryDebugOptions(),plan) {}
        try {
            val raw=IntArray(f.w*f.h); original.getPixels(raw,0,f.w,0,0,f.w,f.h)
            assertArrayEquals(f.pixels,raw)
            var changed=0
            for(y in 0 until f.h) for(x in 0 until f.w) if(source.getPixel(x,y)!=output.getPixel(x,y)) {
                changed++;assertEquals(12,x);assertEquals(12,y)
            }
            assertEquals(1,changed)
        } finally { original.recycle();output.recycle();source.recycle() }
    }

    @Test fun erasePreviewLayerDrawsRealErasedPixelsReflectingEdgeConfig() {
        val f = BoundaryFixture().apply {
            bubble()
            box(96, 80, 124, 110, ink)
        }
        val quad = f.quad().points
        val regions = listOf(
            com.moe.starflow.manga.types.TranslatedBubble(
                android.graphics.Rect(85, 65, 135, 125),
                "src",
                "译",
                android.graphics.Color.WHITE,
                20f,
                originalGeometry = com.moe.starflow.manga.types.OcrSourceGeometry.fromBoxes(f.w, f.h, listOf(quad)).group(0, listOf(0))
            )
        )
        val page = f.analyze()
        val plan = com.moe.starflow.manga.render.erase.ErasePagePlanner.planFromBoundary(
            f.w, f.h, regions, page, f::read
        )
        assertTrue(plan.entries.single().reason.toString(), plan.entries.single().accepted)
        val source = Bitmap.createBitmap(f.pixels, f.w, f.h, Bitmap.Config.ARGB_8888)
        val tight = BubbleBoundaryDebugOverlay.render(
            source, page, BoundaryDebugLayers(erasePreview = true), BoundaryDebugOptions(), plan,
            com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK,
            com.moe.starflow.manga.render.erase.EraseEdgeConfig(expandPx = 0, featherPx = 0)
        ) {}
        val expanded = BubbleBoundaryDebugOverlay.render(
            source, page, BoundaryDebugLayers(erasePreview = true), BoundaryDebugOptions(), plan,
            com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK,
            com.moe.starflow.manga.render.erase.EraseEdgeConfig(expandPx = 4, featherPx = 2)
        ) {}
        try {
            assertEquals("中心墨迹必须被真实底色擦除", f.background, tight.getPixel(110, 95))
            assertEquals("气泡外背景保持原样", f.pixels[5 * f.w + 5], tight.getPixel(5, 5))
            val tightMask = BubbleBoundaryDebugOverlay.render(
                source, page, BoundaryDebugLayers(textMask = true), BoundaryDebugOptions(), plan,
                com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK,
                com.moe.starflow.manga.render.erase.EraseEdgeConfig(expandPx = 0, featherPx = 0)
            ) {}
            val expandedMask = BubbleBoundaryDebugOverlay.render(
                source, page, BoundaryDebugLayers(textMask = true), BoundaryDebugOptions(), plan,
                com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK,
                com.moe.starflow.manga.render.erase.EraseEdgeConfig(expandPx = 4, featherPx = 2)
            ) {}
            try {
                var tightCount = 0
                var expandedCount = 0
                for (y in 0 until f.h) for (x in 0 until f.w) {
                    if (tightMask.getPixel(x, y) != source.getPixel(x, y)) tightCount++
                    if (expandedMask.getPixel(x, y) != source.getPixel(x, y)) expandedCount++
                }
                assertTrue("文字 Mask 应随扩展/羽化参数放大 ($expandedCount > $tightCount)", expandedCount > tightCount)
            } finally {
                tightMask.recycle(); expandedMask.recycle()
            }
        } finally {
            tight.recycle(); expanded.recycle(); source.recycle()
        }
    }

    @Test fun ppDiagnosticsSeparatesEmptyRecognitionAndObservedFilterLosses() {
        val box=floatArrayOf(0f,0f,10f,0f,10f,10f,0f,10f)
        val rec=com.moe.starflow.manga.types.DebugRecResult(listOf(box),listOf("text"),listOf(1f),
            listOf(box,box),listOf("","low"),listOf(0f,.1f))
        val ocr=OcrResult(listOf(box),listOf("text"),listOf(1f),listOf(.1f,0f,0f,.2f),rec)
        val text=PpPageDiagnostics.lines("v6","actual-medium","actual-small","100×200 → 96×192",3,2,ocr,1,1,null,3).joinToString("\n")
        assertTrue(text.contains("REC inputs=3"));assertTrue(text.contains("REC-empty=1 REC-filter=1 group-filter=1"))
        assertTrue(text.contains("render=not-run"));assertTrue(text.contains("actual-medium"))
    }

    @Test fun everyReaderEngineUsesOnlyItsOwnDebugSwitch() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("reader-debug-routing-test",0)
        for (engine in com.moe.starflow.manga.types.DetEngine.entries) {
            prefs.edit().clear().putBoolean(BubbleBoundaryDebugOverlay.KEY_ENABLED,true).commit()
            assertFalse(MangaPageDebugRunner.enabled(prefs,engine))
            prefs.edit().putBoolean(MangaPageDebugRunner.key(engine),true).commit()
            assertTrue(MangaPageDebugRunner.enabled(prefs,engine))
            com.moe.starflow.manga.types.DetEngine.entries.filter { it != engine }.forEach {
                assertFalse(MangaPageDebugRunner.enabled(prefs,it))
            }
        }
    }
    @Test fun readerCloseDuringPageLoadRetainsLockUntilSourceIsReleased() = runBlocking {
        val activity = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).get()
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity)
        prefs.edit().putBoolean("PPOcrV6_Debug_View",true).commit()
        val source = Bitmap.createBitmap(10,10,Bitmap.Config.ARGB_8888)
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val controller = com.moe.starflow.mangaimport.reader.ReaderMangaDebugController(activity,this,
            { withContext(NonCancellable) { started.complete(Unit); release.await() }; source },{ 0 },{ false },{ _,_ -> })
        try {
            controller.toggle(0,com.moe.starflow.manga.types.DetEngine.PP_OCR_V6)
            withTimeout(3000) { started.await() }
            controller.close()
            assertTrue(com.moe.starflow.manga.OcrLock.isRunning)
            assertFalse(source.isRecycled)
            release.complete(Unit)
            withTimeout(3000) { while (com.moe.starflow.manga.OcrLock.isRunning) delay(10) }
            assertTrue(source.isRecycled)
        } finally { release.complete(Unit); controller.close(); prefs.edit().remove("PPOcrV6_Debug_View").commit() }
    }
    /** Opt-in desktop real-page diagnostic. OCR input is generated automatically from full original pages. */
    @Test fun desktopWholePagesWithProductionGrouping() {
        val directory = System.getenv("BOUNDARY_DESKTOP_PAGES")
        org.junit.Assume.assumeTrue("Local whole-page corpus is opt-in", !directory.isNullOrBlank())
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        java.io.File(directory!!).listFiles { f -> f.name.matches(Regex("page-[0-9]+\\.json")) }!!.sorted().forEach { file ->
            val input = org.json.JSONObject(file.readText())
            val sourceFile = java.io.File(input.getString("source"))
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(sourceFile.readBytes()).joinToString("") { "%02x".format(it) }
            assertEquals("Full-page source changed", input.getString("sha256"), hash)
            val source = android.graphics.BitmapFactory.decodeFile(input.getString("source"))!!
            if (input.has("width")) assertEquals("Desktop decoder width",input.getInt("width"),source.width)
            if (input.has("height")) assertEquals("Desktop decoder height",input.getInt("height"),source.height)
            val rows = input.getJSONArray("boxes")
            val boxes = (0 until rows.length()).map { i ->
                val q = rows.getJSONObject(i).getJSONArray("quad")
                FloatArray(8) { q.getDouble(it).toFloat() }
            }
            val ocr = OcrResult(boxes, (0 until rows.length()).map { rows.getJSONObject(it).getString("text") },
                (0 until rows.length()).map { rows.getJSONObject(it).getDouble("score").toFloat() }, emptyList())
            val merged = com.moe.starflow.manga.merge.PPOcrPostProcessing.runTextLineMerge(context, ocr, source.width, source.height,
                isV6 = true, textDirection = com.moe.starflow.manga.types.TextDirection.VERTICAL_RL)
            val kept = com.moe.starflow.manga.merge.PPOcrPostProcessing.filterMergedRegions(merged).first
            val groups = BubbleBoundaryDebugOverlay.groups(kept)
            val page = com.moe.starflow.manga.render.erase.BubbleBoundaryAnalyzer.analyzePage(source.width, source.height, groups, { roi ->
                IntArray(roi.area).also { source.getPixels(it, 0, roi.width, roi.left, roi.top, roi.width, roi.height) }
            })
            // Optional frozen source-pixel annotations, independent of OCR group numbering.
            input.optJSONArray("boundaryProbes")?.let { probes ->
                for (i in 0 until probes.length()) {
                    val probe=probes.getJSONObject(i); val x=probe.getInt("x"); val y=probe.getInt("y")
                    val found=page.regions().any { region ->
                        val roi=region.roi!!
                        x in roi.left until roi.right && y in roi.top until roi.bottom &&
                            region.interior!![(y-roi.top)*roi.width+x-roi.left].toInt() != 0
                    }
                    assertEquals("${file.name} source point ($x,$y)",probe.getBoolean("inside"),found)
                }
            }
            fun encode(result: com.moe.starflow.manga.render.erase.BoundaryResult): org.json.JSONObject {
                val roi = result.roi
                return org.json.JSONObject().put("id", result.group.id).put("confidence", result.confidence.name)
                    .put("reason", result.reason.name).put("roi", roi?.let { org.json.JSONArray(listOf(it.left,it.top,it.right,it.bottom)) })
                    .put("members", org.json.JSONArray(result.group.members.map { org.json.JSONArray(it.points.toList()) }))
                    .put("fontSize", result.group.fontSize).put("direction", result.group.direction)
                    .put("coverage", result.metrics.textCoverage).put("edge", result.metrics.edgeSupport)
                    .put("spread", result.metrics.colorSpread).put("area", result.metrics.interiorArea)
                    .put("compactness", result.metrics.compactness).put("elapsedMs",result.elapsedNanos/1e6)
                    .put("interior", result.interior?.let { java.util.Base64.getEncoder().encodeToString(it) })
            }
            val results = org.json.JSONArray(page.results.map(::encode))
            val regions = org.json.JSONArray(page.regions().map(::encode))
            val report = org.json.JSONObject().put("source", input.getString("source")).put("sha256", input.getString("sha256"))
                .put("raw", rows.length()).put("groups", groups.size).put("pixels", page.analyzedPixels)
                .put("elapsedMs", page.elapsedNanos/1e6).put("results",results).put("regions",regions)
            if (file.name == "page-4.json") {
                val tenGroups = groups.take(10)
                fun measure(): Double {
                    val measured = com.moe.starflow.manga.render.erase.BubbleBoundaryAnalyzer.analyzePage(source.width,source.height,tenGroups,{ roi ->
                        IntArray(roi.area).also { source.getPixels(it,0,roi.width,roi.left,roi.top,roi.width,roi.height) }
                    })
                    return measured.elapsedNanos/1e6
                }
                repeat(3) { measure() }
                report.put("desktop10GroupsMs",org.json.JSONArray(List(10) { measure() }))
            }
            java.io.File(file.parentFile, file.nameWithoutExtension + "-result.json").writeText(report.toString())
            println("WHOLE_PAGE ${file.name} raw=${rows.length()} groups=${groups.size} accepted=${page.results.count { it.confidence != com.moe.starflow.manga.render.erase.BoundaryConfidence.LOW }} reasons=${page.results.groupingBy { it.reason }.eachCount()}")
            assertEquals(groups.size, page.results.size)
            source.recycle()
        }
    }

    @Test fun disabledDoesNotPrepareOrPublish() = runBlocking {
        var calls = 0
        val session = BoundaryDebugSession.start(this, false, { true }, { calls++; Unit }, { _, _ -> 1 }, { calls++ })
        assertNull(session); assertEquals(0, calls)
    }
    @Test fun rejectedGroupsStayOffTheOverviewUntilRequested() {
        val f = BoundaryFixture()
        val source = Bitmap.createBitmap(f.w, f.h, Bitmap.Config.ARGB_8888)
        source.eraseColor(-1)
        val page = com.moe.starflow.manga.render.erase.BubbleBoundaryAnalyzer.analyzePage(f.w, f.h, listOf(f.group()), { roi -> IntArray(roi.area) { -1 } })
        val rendered = BubbleBoundaryDebugOverlay.render(source, page, BoundaryDebugLayers.DEFAULT) {}
        val pixels = IntArray(f.w*f.h)
        rendered.getPixels(pixels,0,f.w,0,0,f.w,f.h)
        assertTrue(pixels.all { it == -1 })
        source.recycle(); rendered.recycle()
    }
    @Test fun layersReuseAnalysisAndLateCompositionCannotPublish() = runBlocking {
        var prepared = 0; var disposed = 0
        val firstStarted = CompletableDeferred<Unit>(); val firstRelease = CompletableDeferred<Unit>()
        val published = mutableListOf<BoundaryDebugLayers>(); val discarded = mutableListOf<BoundaryDebugLayers>()
        val startLayers = BoundaryDebugLayers.DEFAULT
        val protectionLayers = BoundaryDebugLayers(protection = true)
        val session = BoundaryDebugSession.start(this, true, { true }, { prepared++; Unit }, { _, layers ->
            if (layers == startLayers) withContext(NonCancellable) { firstStarted.complete(Unit); firstRelease.await() }
            layers
        }, { published += it }, { discarded += it }, { disposed++ })!!
        firstStarted.await()
        session.select(protectionLayers)
        yield()
        firstRelease.complete(Unit)
        session.awaitIdle()
        assertEquals(1, prepared)
        assertEquals(listOf(protectionLayers), published)
        assertTrue(discarded.contains(startLayers))
        session.close(); session.awaitClosed()
        assertEquals(1, disposed)
    }
    @Test fun staleGenerationAndCloseRejectResults() = runBlocking {
        var current = true; var published = 0; var disposed = 0
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val session = BoundaryDebugSession.start(this, true, { current }, { Unit }, { _, _ ->
            withContext(NonCancellable) { started.complete(Unit); release.await() }; 1
        }, { published++ }, {}, { disposed++ })!!
        started.await(); current = false; session.close(); release.complete(Unit); session.awaitClosed()
        assertEquals(0, published); assertEquals(1, disposed)
    }

    @Test fun disabledKeepsLegacyDebugPixelsAndEnabledRenderingKeepsSource() = runBlocking {
        val f = BoundaryFixture(); f.bubble()
        val source = Bitmap.createBitmap(f.w, f.h, Bitmap.Config.ARGB_8888)
        source.setPixels(f.pixels, 0, f.w, 0, 0, f.w, f.h)
        val ocr = OcrResult(emptyList(), emptyList(), emptyList(), emptyList())
        fun pixels(bitmap: Bitmap) = IntArray(f.w * f.h).also { bitmap.getPixels(it, 0, f.w, 0, 0, f.w, f.h) }
        for (v6 in listOf(false, true)) {
            fun legacy() = if (v6) MangaDebugOverlays.renderPPOcrV6DebugWithMerge(source, ocr, emptyList(), null, .5f)
                else MangaDebugOverlays.renderPPOcrV5DebugWithMerge(source, ocr, emptyList(), null, .5f)
            val before = legacy()
            BoundaryDebugSession.start(this, false, { true }, { error("Disabled analysis") }, { _: Unit, _ -> error("Disabled render") }, { _: Unit -> error("Disabled publish") })
            val after = legacy()
            assertArrayEquals(pixels(before), pixels(after))
            before.recycle(); after.recycle()
        }
        val output = BubbleBoundaryDebugOverlay.render(source, f.analyze(), BoundaryDebugLayers(interior = true)) {}
        assertArrayEquals(f.pixels, pixels(source))
        assertNotEquals(f.pixels[95 * f.w + 100], pixels(output)[95 * f.w + 100])
        output.recycle(); source.recycle()
    }

    @Test fun stalePreparationIsDisposedAndCompositionFailureClosesSession() = runBlocking {
        var current = true; var disposed = 0; var errors = 0
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val preparing = async {
            BoundaryDebugSession.start(this, true, { current }, {
                withContext(NonCancellable) { started.complete(Unit); release.await() }; Unit
            }, { _, _ -> 1 }, { error("Stale frame published") }, dispose = { disposed++ })
        }
        started.await(); current = false; release.complete(Unit)
        assertNull(preparing.await()); assertEquals(1, disposed)
        val session = BoundaryDebugSession.start(this, true, { true }, { Unit }, { _, _ -> throw IllegalArgumentException("Composition failed") },
            { _: Int -> error("Failed frame published") }, dispose = { disposed++ }, onFailure = { errors++ })!!
        session.awaitClosed()
        assertEquals(1, errors); assertEquals(2, disposed)
    }

    @Test fun dismissBeforeFirstWindowInvalidatesGenerationAndReleasesFrame() = runBlocking {
        val service = org.robolectric.Robolectric.buildService(com.moe.starflow.manga.MangaFloatingService::class.java).get()
        val released = CompletableDeferred<Unit>()
        val preparing = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        val session = BoundaryDebugSession.start(this, true, { true }, { Unit }, { _, _ ->
            withContext(NonCancellable) { preparing.complete(Unit); finish.await() }; 1
        }, {}, dispose = { released.complete(Unit) })!!
        preparing.await()
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val debug = MangaFloatingDebugController(
            context = context,
            windowManager = context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager,
            scope = this,
            prefs = com.moe.starflow.utils.CustomPreference.getInstance(context),
            config = { com.moe.starflow.manga.config.MangaModeConfig() },
            cropRect = { null },
            screenSize = { android.util.Size(1080, 2400) },
            dpToPx = { it },
            translationGeneration = { 0L },
            translationCancelled = { false },
            onDismissResultOverlay = {},
            onBringFloatingBallToFront = {},
        )
        @Suppress("UNCHECKED_CAST")
        debug.boundaryDebugSession = session as BoundaryDebugSession<BoundaryDebugFrame, Bitmap>
        val generation = debug.boundaryDebugGeneration
        service.javaClass.getDeclaredField("debugController").apply { isAccessible = true }.set(service, debug)
        try {
            service.javaClass.getDeclaredMethod(
                "dismissResultOverlay", Boolean::class.javaPrimitiveType
            ).apply { isAccessible = true }.invoke(service, true)
            assertTrue(generation.get() > 0)
            assertNull(debug.boundaryDebugSession)
        } finally { session.close(); finish.complete(Unit); session.awaitClosed() }
        assertTrue(released.isCompleted)
    }

    @Test fun allocationFailureReportsAndReleasesSource() = runBlocking {
        val failure = CompletableDeferred<Exception>(); var disposed = 0
        val session = BoundaryDebugSession.start(this, true, { true }, { Unit }, { _, _ -> throw OutOfMemoryError("test allocation") },
            { _: Int -> error("Failed allocation published") }, dispose = { disposed++ }, onFailure = { failure.complete(it) })!!
        try {
            withTimeout(3000) { failure.await() }
            assertTrue(failure.await().cause is OutOfMemoryError)
        } finally { session.close(); session.awaitClosed() }
        assertEquals(1, disposed)
    }

    @Test fun lateFailureCannotCloseCurrentLayer() = runBlocking {
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val currentPublished = CompletableDeferred<Unit>()
        var errors = 0; var disposed = 0
        val session = BoundaryDebugSession.start(this, true, { true }, { Unit }, { _, layers ->
            if (layers == BoundaryDebugLayers.DEFAULT) withContext(NonCancellable) {
                started.complete(Unit); release.await()
                throw IllegalStateException("Obsolete composition failed")
            }
            layers
        }, { currentPublished.complete(Unit) }, dispose = { disposed++ }, onFailure = { errors++ })!!
        try {
            started.await()
            session.select(BoundaryDebugLayers(interior = true))
            withTimeout(3000) { currentPublished.await() }
            release.complete(Unit)
            session.awaitIdle()
            assertEquals(0, errors)
            assertEquals(0, disposed)
        } finally { release.complete(Unit); session.close(); session.awaitClosed() }
        assertEquals(1, disposed)
    }

    @Test fun debugAnalysisAndDiagnostics_explicitlyDistinguishModelVsAlgorithmWithoutSilentFallback() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("debug_mask_source_test", android.content.Context.MODE_PRIVATE)
        val f = BoundaryFixture().apply { bubble(); box(92, 75, 128, 115, -16777216) }
        val source = Bitmap.createBitmap(f.pixels, f.w, f.h, Bitmap.Config.ARGB_8888)
        val region = com.moe.starflow.manga.types.TranslatedBubble(
            android.graphics.Rect(85, 65, 135, 125),
            "src",
            "dst",
            android.graphics.Color.WHITE,
            20f,
            originalGeometry = com.moe.starflow.manga.types.OcrSourceGeometry
                .fromBoxes(f.w, f.h, listOf(f.quad(85f, 65f, 135f, 125f).points))
                .group(0, listOf(0))
        )
        val group = com.moe.starflow.manga.render.erase.BoundaryGroup(
            0, listOf(f.quad(85f, 65f, 135f, 125f)), 20f, "HORIZONTAL", listOf(0)
        )

        try {
            // 1. 纯算法配置：返回纯算法边界并明确标注“纯算法”
            prefs.edit()
                .putBoolean(com.moe.starflow.manga.render.erase.EraserFactory.KEY_ERASE_ENABLED, true)
                .putString(com.moe.starflow.manga.render.erase.EraserFactory.KEY_ERASE_MODE, "2")
                .putBoolean(com.moe.starflow.manga.render.erase.EraserFactory.KEY_BUBBLE_MASK_MODEL, false)
                .commit()
            val algoAnalysis = BubbleBoundaryDebugOverlay.analyzePageForDebug(
                context, source, listOf(group), listOf(region), prefs
            )
            assertFalse(algoAnalysis.usingModel)
            assertEquals(BubbleBoundaryDebugOverlay.METHOD_ALGO, algoAnalysis.methodLabel)
            assertNotNull(algoAnalysis.page)
            assertTrue(algoAnalysis.eraseConfigSummary.contains(BubbleBoundaryDebugOverlay.METHOD_ALGO))
            assertTrue(BubbleBoundaryDebugOverlay.summary(algoAnalysis.page!!, algoAnalysis.methodLabel).contains(BubbleBoundaryDebugOverlay.METHOD_ALGO))

            // 2. 开启 BubblePop 模型且未下载模型时：明确标注模型状态，绝不静默回退到纯算法
            prefs.edit()
                .putBoolean(com.moe.starflow.manga.render.erase.EraserFactory.KEY_BUBBLE_MASK_MODEL, true)
                .commit()
            val modelAnalysis = BubbleBoundaryDebugOverlay.analyzePageForDebug(
                context, source, listOf(group), listOf(region), prefs
            )
            assertTrue(modelAnalysis.usingModel)
            assertEquals(BubbleBoundaryDebugOverlay.METHOD_MODEL, modelAnalysis.methodLabel)
            assertNull("模型不可用时调试模式不得静默回退纯算法", modelAnalysis.page)
            assertTrue(modelAnalysis.eraseConfigSummary.contains(BubbleBoundaryDebugOverlay.METHOD_MODEL))
            assertTrue(modelAnalysis.eraseConfigSummary.contains("未回退纯算法"))

            val diag = PpPageDiagnostics.lines(
                "PP-OCRv6", "det", "rec", "640", 1, 0,
                OcrResult(emptyList(), emptyList(), emptyList(), emptyList()),
                0, 1, null, 1,
                eraseSummary = modelAnalysis.eraseConfigSummary,
                boundaryStatus = "${modelAnalysis.methodLabel} (${modelAnalysis.statusLabel})"
            )
            assertTrue(diag.any { it.contains(BubbleBoundaryDebugOverlay.METHOD_MODEL) })
            assertTrue(diag.any { it.contains("未回退纯算法") })
        } finally {
            prefs.edit().clear().commit()
            source.recycle()
        }
    }

    @Test fun detOnlyOcrResult_survivesOcrConversionAndPreservesOriginalGeometry() {
        val box1 = floatArrayOf(40f, 30f, 220f, 30f, 220f, 60f, 40f, 60f)
        val box2 = floatArrayOf(45f, 68f, 215f, 68f, 215f, 98f, 45f, 98f)
        val ocr = BubbleBoundaryDebugOverlay.detOnlyOcrResult(
            width = 400,
            height = 300,
            keptBoxes = listOf(box1, box2),
            detElapsedSec = 0.05f
        )
        assertEquals(listOf(1.0f, 1.0f), ocr.scores)
        assertEquals(listOf("det#1", "det#2"), ocr.texts)
        assertEquals(2, ocr.originalGeometries.filterNotNull().size)

        val v6Lines = com.moe.starflow.manga.engine.PPOcrV6Engine.ocrResultToTextLines(ocr, 400, 300)
        val v5Lines = com.moe.starflow.manga.engine.PPOcrV5Engine.ocrResultToTextLines(ocr, 400, 300)
        assertEquals(2, v6Lines.size)
        assertEquals(2, v5Lines.size)

        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val merged = com.moe.starflow.manga.merge.PPOcrPostProcessing.runTextLineMerge(
            context = context,
            ocrResult = ocr,
            bitmapWidth = 400,
            bitmapHeight = 300,
            isV6 = true,
            textDirection = com.moe.starflow.manga.types.TextDirection.VERTICAL_RL
        )
        assertEquals(1, merged.size)
        assertEquals(listOf("det#1", "det#2"), merged[0].texts)
    }

    @Test fun renderAllAndBoundaryLayers_tintRgbWithoutModifyingOriginalAlpha() {
        val f = BoundaryFixture().apply { bubble() }
        val page = f.analyze()
        val source = Bitmap.createBitmap(f.pixels, f.w, f.h, Bitmap.Config.ARGB_8888)
        val boundaryRender = BubbleBoundaryDebugOverlay.render(source, page, BoundaryDebugLayers(protection = true)) {}
        val allRender = BubbleBoundaryDebugOverlay.render(source, page, BoundaryDebugLayers.DEFAULT) {}
        try {
            var boundaryChanged = 0
            var allChanged = 0
            for (y in 0 until f.h) {
                for (x in 0 until f.w) {
                    val srcPx = source.getPixel(x, y)
                    val bPx = boundaryRender.getPixel(x, y)
                    val aPx = allRender.getPixel(x, y)
                    if (srcPx != bPx) {
                        boundaryChanged++
                        assertEquals(android.graphics.Color.alpha(srcPx), android.graphics.Color.alpha(bPx))
                    }
                    if (srcPx != aPx) {
                        allChanged++
                        assertEquals(android.graphics.Color.alpha(srcPx), android.graphics.Color.alpha(aPx))
                    }
                }
            }
            assertTrue("BOUNDARY layer should tint boundary pixels", boundaryChanged > 0)
            assertTrue("ALL layer should tint at least interior+boundary pixels", allChanged >= boundaryChanged)
        } finally {
            boundaryRender.recycle()
            allRender.recycle()
            source.recycle()
        }
    }

    @Test fun overlappingAcceptedGroupsRenderUniformInteriorWithoutDoubleTintBox() {
        val w = 560
        val h = 360
        val mask = ByteArray(w * h)
        for (y in 40..320) {
            for (x in 40..520) {
                mask[y * w + x] = 1
            }
        }
        val quad1 = floatArrayOf(90f, 130f, 106f, 130f, 106f, 210f, 90f, 210f)
        val quad2 = floatArrayOf(290f, 130f, 306f, 130f, 306f, 210f, 290f, 210f)
        val geo = com.moe.starflow.manga.types.OcrSourceGeometry.fromBoxes(w, h, listOf(quad1, quad2))
        val regions = listOf(
            com.moe.starflow.manga.types.TranslatedBubble(
                rect = android.graphics.Rect(90, 130, 106, 210),
                originalText = "A",
                translatedText = "甲",
                backgroundColor = android.graphics.Color.WHITE,
                fontSize = 16f,
                originalGeometry = geo.group(0, listOf(0)),
            ),
            com.moe.starflow.manga.types.TranslatedBubble(
                rect = android.graphics.Rect(290, 130, 306, 210),
                originalText = "B",
                translatedText = "乙",
                backgroundColor = android.graphics.Color.WHITE,
                fontSize = 16f,
                originalGeometry = geo.group(1, listOf(1)),
            ),
        )
        val page = com.moe.starflow.manga.render.erase.BubblePopBoundaryAdapter.build(
            w, h, regions, com.moe.starflow.manga.render.erase.BubbleMaskPage(w, h, mask)
        )
        assertEquals(2, page.regions().size)

        // 找到一个同时被组 0 与组 1 覆盖的像素，以及一个仅被组 0 覆盖的内部像素（均非文字/边界）
        val r0 = page.results[0]; val r1 = page.results[1]
        val roi0 = r0.roi!!
        fun hasInterior(r: com.moe.starflow.manga.render.erase.BoundaryResult, x: Int, y: Int): Boolean {
            val roi = r.roi!!
            return x in roi.left until roi.right && y in roi.top until roi.bottom &&
                r.interior!![(y - roi.top) * roi.width + (x - roi.left)].toInt() != 0 &&
                r.boundary!![(y - roi.top) * roi.width + (x - roi.left)].toInt() == 0
        }
        var overlapPt: Pair<Int, Int>? = null
        var singlePt: Pair<Int, Int>? = null
        for (y in 80..280) {
            for (x in 60..500) {
                val in0 = hasInterior(r0, x, y)
                val in1 = hasInterior(r1, x, y)
                if (in0 && in1 && overlapPt == null) overlapPt = x to y
                if (in0 && !in1 && singlePt == null) singlePt = x to y
            }
        }
        assertNotNull("Expected overlapping ROI interior pixels", overlapPt)
        assertNotNull("Expected single-ROI interior pixels", singlePt)

        val source = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.WHITE)
        }
        val rendered = BubbleBoundaryDebugOverlay.render(
            source, page, BoundaryDebugLayers.DEFAULT, BoundaryDebugOptions(selectedGroup = null)
        ) {}
        try {
            assertEquals(
                "Overlapping group ROIs must tint interior once without creating a brighter box",
                rendered.getPixel(singlePt!!.first, singlePt.second),
                rendered.getPixel(overlapPt!!.first, overlapPt.second),
            )
            // 同时验证跨越双文字组的公共泡内不出现 ROI 裁切假蓝边（x = roi0.right - 1 处仍在同一气泡内）
            assertEquals(
                "ROI seam inside bubble must not show blue boundary tint",
                rendered.getPixel(singlePt.first, singlePt.second),
                rendered.getPixel(roi0.right - 1, 150),
            )
        } finally {
            rendered.recycle()
            source.recycle()
        }
    }

    @Test fun layerMenuTogglesMultipleMarkersWithoutClosing() {
        val activity = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val page = BoundaryFixture().apply { bubble() }.analyze()
        val selections = mutableListOf<BoundaryDebugLayers>()
        val controls = BubbleBoundaryDebugControls(activity, page, { layers, _ -> selections += layers }, {})
        activity.setContentView(android.widget.FrameLayout(activity).apply { addView(controls) })
        try {
            val button = viewWithText(controls, activity.getString(com.moe.starflow.R.string.dev_boundary_layers) + " ▾")!!
            button.performClick()
            val popup = org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).latestListPopupWindow
            assertTrue("图层菜单应弹出", popup.isShowing)
            popup.listView!!.performItemClick(null, 1, 1)
            assertEquals("合并框应被取消", false, selections.last().merge)
            assertTrue("多选菜单点击后不能关闭", popup.isShowing)
            popup.listView!!.performItemClick(null, 4, 4)
            assertEquals("文字 Mask 应被勾选", true, selections.last().textMask)
            assertTrue("连续勾选后菜单仍应显示", popup.isShowing)
        } finally { activity.finish() }
    }

    @Test fun erasePreviewButtonIsExclusive() {
        val activity = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val page = BoundaryFixture().apply { bubble() }.analyze()
        val selections = mutableListOf<BoundaryDebugLayers>()
        val controls = BubbleBoundaryDebugControls(activity, page, { layers, _ -> selections += layers }, {})
        activity.setContentView(android.widget.FrameLayout(activity).apply { addView(controls) })
        try {
            val preview = viewWithText(controls, activity.getString(com.moe.starflow.R.string.dev_boundary_erase_preview))!!
            preview.performClick()
            assertTrue("擦除预览应是独立视图", selections.last().erasePreview)
            assertFalse("擦除预览不叠加任何标记", selections.last().anyMarker)
            val layersButton = viewWithText(controls, activity.getString(com.moe.starflow.R.string.dev_boundary_layers) + " ▾")!!
            assertFalse("预览开启时标记菜单应禁用", layersButton.isEnabled)
            preview.performClick()
            assertEquals("退出预览后恢复原来的标记", BoundaryDebugLayers.DEFAULT, selections.last())
            assertTrue("退出预览后标记菜单恢复可用", layersButton.isEnabled)
        } finally { activity.finish() }
    }

    @Test fun geometryLayerDrawsMergedGroupBox() {
        val f = BoundaryFixture().apply { bubble() }
        val page = f.analyze(f.group(members = listOf(f.quad(60f, 50f, 100f, 120f), f.quad(105f, 50f, 145f, 120f))))
        val source = Bitmap.createBitmap(f.pixels, f.w, f.h, Bitmap.Config.ARGB_8888)
        val rendered = BubbleBoundaryDebugOverlay.render(
            source, page, BoundaryDebugLayers(merge = true), BoundaryDebugOptions(showRejected = true)
        ) {}
        try {
            assertEquals("合并框描边应为青色", android.graphics.Color.CYAN, rendered.getPixel(103, 50))
            assertEquals("合并框外不应被涂色", source.getPixel(10, 10), rendered.getPixel(10, 10))
        } finally { rendered.recycle(); source.recycle() }
    }

    @Test fun rejectedGroupWithoutRoiStillDrawsMergeBox() {
        val f = BoundaryFixture().apply { bubble() }
        val group = f.group(members = listOf(f.quad(60f, 50f, 100f, 120f)))
        val page = com.moe.starflow.manga.render.erase.BoundaryPage(
            listOf(
                com.moe.starflow.manga.render.erase.BoundaryResult(
                    group = group,
                    roi = null,
                    confidence = com.moe.starflow.manga.render.erase.BoundaryConfidence.LOW,
                    reason = com.moe.starflow.manga.render.erase.BoundaryReason.INVALID_GEOMETRY
                )
            ), 0, 0, 0
        )
        val source = Bitmap.createBitmap(f.pixels, f.w, f.h, Bitmap.Config.ARGB_8888)
        val rendered = BubbleBoundaryDebugOverlay.render(
            source, page, BoundaryDebugLayers(merge = true), BoundaryDebugOptions(showRejected = true)
        ) {}
        try {
            assertEquals("缺 ROI 的拒绝组也必须画合并框", android.graphics.Color.CYAN, rendered.getPixel(60, 85))
        } finally { rendered.recycle(); source.recycle() }
    }

    @Test fun protectionLayerDrawsOpaqueOuterContour() {
        val f = BoundaryFixture().apply { bubble() }
        val page = f.analyze()
        val result = page.results.single()
        val roi = result.roi!!
        val interior = result.interior!!
        val boundary = result.boundary!!
        var target: Pair<Int, Int>? = null
        for (y in roi.top until roi.bottom) {
            for (x in roi.left until roi.right) {
                val i = (y - roi.top) * roi.width + (x - roi.left)
                if (boundary[i].toInt() == 0) continue
                fun free(nx: Int, ny: Int): Boolean {
                    if (nx !in roi.left until roi.right || ny !in roi.top until roi.bottom) return true
                    val j = (ny - roi.top) * roi.width + (nx - roi.left)
                    return boundary[j].toInt() == 0 && interior[j].toInt() == 0
                }
                if (free(x - 1, y) || free(x + 1, y) || free(x, y - 1) || free(x, y + 1)) {
                    target = x to y; break
                }
            }
            if (target != null) break
        }
        assertNotNull("fixture 必须存在保护带外沿像素", target)
        val source = Bitmap.createBitmap(f.pixels, f.w, f.h, Bitmap.Config.ARGB_8888)
        val rendered = BubbleBoundaryDebugOverlay.render(source, page, BoundaryDebugLayers(protection = true)) {}
        try {
            assertEquals("保护带外沿必须是不透明蓝实线", android.graphics.Color.rgb(30, 136, 229),
                rendered.getPixel(target!!.first, target.second))
        } finally { rendered.recycle(); source.recycle() }
    }

    @Test fun erasePreviewIsExclusiveView() {
        val f = BoundaryFixture().apply { bubble(); box(96, 80, 124, 110, ink) }
        val quad = f.quad().points
        val regions = listOf(
            com.moe.starflow.manga.types.TranslatedBubble(
                android.graphics.Rect(85, 65, 135, 125),
                "src",
                "译",
                android.graphics.Color.WHITE,
                20f,
                originalGeometry = com.moe.starflow.manga.types.OcrSourceGeometry
                    .fromBoxes(f.w, f.h, listOf(quad)).group(0, listOf(0))
            )
        )
        val page = f.analyze()
        val plan = com.moe.starflow.manga.render.erase.ErasePagePlanner.planFromBoundary(
            f.w, f.h, regions, page, f::read
        )
        assertTrue(plan.entries.single().reason.toString(), plan.entries.single().accepted)
        val source = Bitmap.createBitmap(f.pixels, f.w, f.h, Bitmap.Config.ARGB_8888)
        val rendered = BubbleBoundaryDebugOverlay.render(
            source, page, BoundaryDebugLayers(erasePreview = true, ocr = true), BoundaryDebugOptions(), plan,
            com.moe.starflow.manga.render.erase.EraserFactory.MODE_MASK,
            com.moe.starflow.manga.render.erase.EraseEdgeConfig(expandPx = 0, featherPx = 0)
        ) {}
        try {
            assertEquals("擦除像素仍然生效", f.background, rendered.getPixel(110, 95))
            assertEquals("擦除预览不叠加 OCR 框", source.getPixel(85, 65), rendered.getPixel(85, 65))
        } finally { rendered.recycle(); source.recycle() }
    }

    private fun viewWithText(root: android.view.View, text: String): android.view.View? {
        if (root is android.widget.TextView && root.text.toString() == text) return root
        if (root is android.view.ViewGroup) for (i in 0 until root.childCount) viewWithText(root.getChildAt(i), text)?.let { return it }
        return null
    }
}
