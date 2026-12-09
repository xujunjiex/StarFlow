package com.moe.starflow.model

import com.moe.starflow.utils.LocalTranslationCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [SharedLocalEngineCache] 的纯 JVM 行为测试（不依赖 Robolectric）。
 *
 * 覆盖复用、换 key 后台释放、空闲回收的三类跳过条件，以及「先释放互斥租约再销毁」的锁序。
 */
class SharedLocalEngineCacheTest {

    private class FakeManagedEngine(
        @Volatile var loaded: Boolean = true,
        @Volatile var busy: Boolean = false,
        private val blockDestroy: Boolean = false,
    ) : ManagedLocalEngine {
        @Volatile override var isReleased: Boolean = false
        override val isLoaded: Boolean get() = loaded && !isReleased
        override val isBusy: Boolean get() = busy
        @Volatile override var keepAlive: Boolean = false

        val destroyCount = AtomicInteger(0)
        val destroyStarted = CountDownLatch(1)
        val destroyed = CountDownLatch(1)

        /** destroyFromHolder 执行时本地翻译互斥锁是否可用（验证租约已提前释放）。 */
        @Volatile var acquiredLeaseDuringDestroy: Boolean? = null

        private val allowDestroy = CountDownLatch(1)

        fun allowDestroyToFinish() = allowDestroy.countDown()

        override fun destroyFromHolder() {
            destroyCount.incrementAndGet()
            keepAlive = false
            isReleased = true
            destroyStarted.countDown()
            acquiredLeaseDuringDestroy = LocalTranslationCoordinator.tryAcquire()?.let { lease ->
                lease.close()
                true
            } ?: false
            if (blockDestroy) allowDestroy.await(5, TimeUnit.SECONDS)
            destroyed.countDown()
        }
    }

    private fun newCache() = SharedLocalEngineCache<FakeManagedEngine, String>(
        tag = "SharedLocalEngineCacheTest",
        slotId = ModelSlotId.TRANSLATE_NLLB,
        releaseThreadName = "Test-Release",
    )

    @Test
    fun sameKeyReusesInstanceWithoutRecreating() {
        val cache = newCache()
        val creates = AtomicInteger(0)

        val first = cache.getOrCreate("same-key") {
            creates.incrementAndGet()
            FakeManagedEngine()
        }
        val second = cache.getOrCreate("same-key") {
            creates.incrementAndGet()
            FakeManagedEngine()
        }

        assertSame(first, second)
        assertEquals(1, creates.get())
        assertTrue("缓存实例应接管 keepAlive", first.keepAlive)
        assertTrue(cache.isLoaded())
    }

    @Test
    fun keyChangeReleasesOldInstanceAsynchronouslyAndCreatesNewOne() {
        val cache = newCache()
        val created = mutableListOf<FakeManagedEngine>()
        val keyChanges = mutableListOf<Pair<String?, String>>()

        val first = cache.getOrCreate(
            key = "key-a",
            onKeyChanged = { oldKey, newKey -> keyChanges += oldKey to newKey },
        ) {
            FakeManagedEngine().also { created += it }
        }
        assertTrue("首次创建不应触发 onKeyChanged", keyChanges.isEmpty())
        val second = cache.getOrCreate(
            key = "key-b",
            onKeyChanged = { oldKey, newKey -> keyChanges += oldKey to newKey },
        ) {
            FakeManagedEngine().also { created += it }
        }

        assertNotSame(first, second)
        assertEquals(2, created.size)
        assertEquals(listOf<Pair<String?, String>>("key-a" to "key-b"), keyChanges)
        assertTrue("旧实例应在后台被销毁", first.destroyed.await(3, TimeUnit.SECONDS))
        assertTrue(first.isReleased)
        assertEquals(1, first.destroyCount.get())
        assertFalse(second.isReleased)
        assertTrue(cache.isLoaded())
    }

    @Test
    fun tryReleaseIfIdleSkipsBusyInstance() {
        val cache = newCache()
        val engine = FakeManagedEngine(busy = true)
        cache.getOrCreate("busy") { engine }

        assertFalse(cache.tryReleaseIfIdle())
        assertEquals(0, engine.destroyCount.get())
        assertFalse(engine.isReleased)
        assertTrue(cache.isLoaded())
    }

    @Test
    fun tryReleaseIfIdleSkipsNotLoadedInstance() {
        val cache = newCache()
        val engine = FakeManagedEngine(loaded = false)
        cache.getOrCreate("not-loaded") { engine }

        assertFalse(cache.tryReleaseIfIdle())
        assertEquals(0, engine.destroyCount.get())
        assertFalse(engine.isReleased)
    }

    @Test
    fun tryReleaseIfIdleSkipsWhenCoordinatorLeaseIsHeld() {
        val cache = newCache()
        val engine = FakeManagedEngine()
        cache.getOrCreate("lease-held") { engine }

        val lease = LocalTranslationCoordinator.tryAcquire()
            ?: error("测试开始前本地翻译互斥锁应空闲")
        try {
            assertFalse(cache.tryReleaseIfIdle())
            assertEquals(0, engine.destroyCount.get())
            assertFalse(engine.isReleased)
            assertTrue(cache.isLoaded())
        } finally {
            lease.close()
        }
    }

    @Test
    fun tryReleaseIfIdleDestroysEngineOnlyAfterReleasingCoordinatorLease() {
        val cache = newCache()
        val engine = FakeManagedEngine()
        cache.getOrCreate("idle") { engine }

        assertTrue(cache.tryReleaseIfIdle())

        assertEquals(1, engine.destroyCount.get())
        assertTrue(engine.isReleased)
        assertFalse(cache.isLoaded())
        assertTrue(
            "destroyFromHolder 内必须能立刻拿到互斥租约（销毁前已释放，绝不死锁）",
            engine.acquiredLeaseDuringDestroy == true,
        )
        val lease = LocalTranslationCoordinator.tryAcquire()
        assertNotNull("销毁完成后互斥锁应保持空闲", lease)
        lease?.close()
    }

    @Test
    fun releaseAndAwaitWaitsForBackgroundDestroy() {
        val cache = newCache()
        val engine = FakeManagedEngine(blockDestroy = true)
        cache.getOrCreate("await") { engine }

        val returned = CountDownLatch(1)
        val caller = Thread {
            cache.releaseAndAwait(timeoutMs = 3_000L)
            returned.countDown()
        }.apply {
            name = "releaseAndAwait-caller"
            isDaemon = true
            start()
        }

        assertTrue("后台销毁应已开始", engine.destroyStarted.await(3, TimeUnit.SECONDS))
        assertFalse(
            "销毁未完成时 releaseAndAwait 不得返回",
            returned.await(150, TimeUnit.MILLISECONDS),
        )

        engine.allowDestroyToFinish()

        assertTrue("销毁完成后 releaseAndAwait 应返回", returned.await(3, TimeUnit.SECONDS))
        assertTrue(engine.destroyed.await(1, TimeUnit.SECONDS))
        assertEquals(1, engine.destroyCount.get())
        assertFalse(cache.isLoaded())
        caller.join(1_000L)
    }
}
