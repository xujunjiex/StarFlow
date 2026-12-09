package translationapi.nllbtranslation

import android.content.Context
import com.moe.starflow.translate.CustomLocale
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.utils.LocalTranslationCoordinator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class NLLBSharedHolderTest {

    private class FakeCore(
        private val onTranslate: ((String) -> String)? = null,
    ) : NllbCoreHandle {
        val closeCount = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        @Volatile override var initError: Exception? = null
        @Volatile override var isInitialized: Boolean = true

        override fun awaitReady(timeoutMs: Long): Boolean = true

        override fun translateBlocking(
            text: String,
            source: CustomLocale,
            target: CustomLocale,
            progress: Runnable,
        ): String {
            progress.run()
            return onTranslate?.invoke(text) ?: "out:$text"
        }

        override fun close() {
            closed.set(true)
            closeCount.incrementAndGet()
        }
    }

    private fun fakeContext(): Context {
        val ctx = Mockito.mock(Context::class.java)
        Mockito.`when`(ctx.applicationContext).thenReturn(ctx)
        return ctx
    }

    @After
    fun tearDown() {
        NLLBSharedHolder.resetForTest()
    }

    @Test
    fun getReusesSingleInstanceAndCallerReleaseDoesNotCloseSharedCore() {
        val created = AtomicInteger(0)
        val cores = mutableListOf<FakeCore>()
        NLLBSharedHolder.instanceFactory = {
            created.incrementAndGet()
            val core = FakeCore().also { cores += it }
            NLLBTranslation({ "not ready" }, core)
        }
        val ctx = fakeContext()

        val first = NLLBSharedHolder.get(ctx)
        val second = NLLBSharedHolder.get(ctx)

        assertSame(first, second)
        assertEquals(1, created.get())
        assertTrue(NLLBSharedHolder.isLoaded())

        // Caller release on a shared keepAlive instance must not tear down native core.
        first.release()
        assertTrue(NLLBSharedHolder.isLoaded())
        assertEquals(0, cores.single().closeCount.get())
    }

    @Test
    fun releaseIfNotCurrentClosesCoreAndAllowsSubsequentRecreate() {
        val cores = mutableListOf<FakeCore>()
        NLLBSharedHolder.instanceFactory = {
            val core = FakeCore().also { cores += it }
            NLLBTranslation({ "not ready" }, core)
        }
        val ctx = fakeContext()

        val first = NLLBSharedHolder.get(ctx)
        NLLBSharedHolder.releaseIfNotCurrent(isNllbSelected = true)
        assertTrue(NLLBSharedHolder.isLoaded())

        NLLBSharedHolder.releaseIfNotCurrent(isNllbSelected = false)
        assertFalse(NLLBSharedHolder.isLoaded())

        val deadline = System.currentTimeMillis() + 3_000L
        while (!cores[0].closed.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(1, cores[0].closeCount.get())

        val second = NLLBSharedHolder.get(ctx)
        assertNotSame(first, second)
        assertEquals(2, cores.size)
    }

    @Test
    fun tryReleaseIfIdleSkipsWhileBusyAndReclaimsOnceIdle() {
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val done = CountDownLatch(1)
        val core = FakeCore { text ->
            entered.countDown()
            allowFinish.await(3, TimeUnit.SECONDS)
            "ok:$text"
        }
        NLLBSharedHolder.instanceFactory = { NLLBTranslation({ "not ready" }, core) }
        val ctx = fakeContext()

        val translator = NLLBSharedHolder.get(ctx)
        translator.getTranslation("hello", "en", "zh") { result ->
            assertTrue(result is TranslationResult.Success)
            done.countDown()
        }

        assertTrue(entered.await(3, TimeUnit.SECONDS))
        assertFalse("Must not evict while inference is in flight", NLLBSharedHolder.tryReleaseIfIdle())
        assertTrue(NLLBSharedHolder.isLoaded())
        assertEquals(0, core.closeCount.get())

        allowFinish.countDown()
        assertTrue(done.await(3, TimeUnit.SECONDS))

        // Wait briefly for onFinished cleanup to decrement inFlight/requests.
        val waitIdleDeadline = System.currentTimeMillis() + 2_000L
        while (translator.isBusy && System.currentTimeMillis() < waitIdleDeadline) {
            Thread.sleep(10)
        }

        assertTrue("Idle instance must be reclaimed", NLLBSharedHolder.tryReleaseIfIdle())
        assertFalse(NLLBSharedHolder.isLoaded())
        assertEquals(1, core.closeCount.get())
    }

    @Test
    fun tryReleaseIfIdleSkipsWhenCoordinatorLeaseIsHeld() {
        val core = FakeCore()
        NLLBSharedHolder.instanceFactory = { NLLBTranslation({ "not ready" }, core) }
        val ctx = fakeContext()

        NLLBSharedHolder.get(ctx)
        val lease = LocalTranslationCoordinator.tryAcquire()!!
        try {
            assertFalse(NLLBSharedHolder.tryReleaseIfIdle())
            assertTrue(NLLBSharedHolder.isLoaded())
            assertEquals(0, core.closeCount.get())
        } finally {
            lease.close()
        }

        assertTrue(NLLBSharedHolder.tryReleaseIfIdle())
        assertEquals(1, core.closeCount.get())
    }

    @Test
    fun reclaimedInstanceMarksIsReleasedAndNovelAdapterRefreshesWhenRecreated() {
        val cores = mutableListOf<FakeCore>()
        NLLBSharedHolder.instanceFactory = {
            val core = FakeCore().also { cores += it }
            NLLBTranslation({ "not ready" }, core)
        }
        val ctx = fakeContext()

        val first = NLLBSharedHolder.get(ctx)
        val adapter = com.moe.starflow.novel.translate.TranslationTextApiAdapter(first)
        assertFalse(first.isReleased)
        assertFalse(adapter.isReleased)

        assertTrue(NLLBSharedHolder.tryReleaseIfIdle())
        assertTrue(first.isReleased)
        assertTrue("Adapter must reflect reclaimed underlying engine", adapter.isReleased)

        val second = NLLBSharedHolder.get(ctx)
        assertNotSame(first, second)
        assertFalse(second.isReleased)
    }
}
