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
    @Test fun disabledDoesNotPrepareOrPublish() = runBlocking {
        var calls = 0
        val session = BoundaryDebugSession.start(this, false, { true }, { calls++; Unit }, { _, _ -> 1 }, { calls++ })
        assertNull(session); assertEquals(0, calls)
    }
    @Test fun layersReuseAnalysisAndLateCompositionCannotPublish() = runBlocking {
        var prepared = 0; var disposed = 0
        val firstStarted = CompletableDeferred<Unit>(); val firstRelease = CompletableDeferred<Unit>()
        val published = mutableListOf<Int>(); val discarded = mutableListOf<Int>()
        val session = BoundaryDebugSession.start(this, true, { true }, { prepared++; Unit }, { _, layer ->
            if (layer == BoundaryDebugLayer.ALL) withContext(NonCancellable) { firstStarted.complete(Unit); firstRelease.await() }
            layer.ordinal
        }, { published += it }, { discarded += it }, { disposed++ })!!
        firstStarted.await()
        session.select(BoundaryDebugLayer.BOUNDARY)
        yield()
        firstRelease.complete(Unit)
        session.awaitIdle()
        assertEquals(1, prepared)
        assertEquals(listOf(BoundaryDebugLayer.BOUNDARY.ordinal), published)
        assertTrue(discarded.contains(BoundaryDebugLayer.ALL.ordinal))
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
        val output = BubbleBoundaryDebugOverlay.render(source, f.analyze(), BoundaryDebugLayer.INTERIOR) {}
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
        val type = service.javaClass
        type.getDeclaredField("boundaryDebugSession").apply { isAccessible = true }.set(service, session)
        val generation = type.getDeclaredField("boundaryDebugGeneration").apply { isAccessible = true }.get(service) as java.util.concurrent.atomic.AtomicLong
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        type.getDeclaredField("debugPanel").apply { isAccessible = true }.set(service,
            MangaDebugPanelController(context, context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager, {}, {}))
        try {
            type.getDeclaredMethod("dismissResultOverlay").apply { isAccessible = true }.invoke(service)
            assertTrue(generation.get() > 0)
            assertNull(type.getDeclaredField("boundaryDebugSession").apply { isAccessible = true }.get(service))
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
        val session = BoundaryDebugSession.start(this, true, { true }, { Unit }, { _, layer ->
            if (layer == BoundaryDebugLayer.ALL) withContext(NonCancellable) {
                started.complete(Unit); release.await()
                throw IllegalStateException("Obsolete composition failed")
            }
            layer
        }, { currentPublished.complete(Unit) }, dispose = { disposed++ }, onFailure = { errors++ })!!
        try {
            started.await()
            session.select(BoundaryDebugLayer.INTERIOR)
            withTimeout(3000) { currentPublished.await() }
            release.complete(Unit)
            session.awaitIdle()
            assertEquals(0, errors)
            assertEquals(0, disposed)
        } finally { release.complete(Unit); session.close(); session.awaitClosed() }
        assertEquals(1, disposed)
    }
}
