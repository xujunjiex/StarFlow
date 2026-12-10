package com.moe.starflow.utils

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * [TranslationBusyRegistry] 计数与幂等 Token 行为契约：
 * - 多路并发登记时只有全部退出后 `isBusy` 才回落为 false；
 * - 额外 `exit()` 不得减穿为负导致下一次 `enter()` 失效；
 * - `begin()` 返回的 `Token.release()` 在取消/迟到回调并发双释放下严格只生效一次。
 */
class TranslationBusyRegistryTest {

    private fun drainRegistry() {
        repeat(16) {
            if (!TranslationBusyRegistry.isBusy) return
            TranslationBusyRegistry.exit()
        }
    }

    @Before
    fun setUp() = drainRegistry()

    @After
    fun tearDown() = drainRegistry()

    @Test
    fun enterAndExit_tracksNestedWorkAndClampsAtZero() {
        assertFalse(TranslationBusyRegistry.isBusy)
        TranslationBusyRegistry.exit()
        assertFalse("空状态调用 exit 不应破坏后续计数", TranslationBusyRegistry.isBusy)

        TranslationBusyRegistry.enter()
        TranslationBusyRegistry.enter()
        assertTrue(TranslationBusyRegistry.isBusy)

        TranslationBusyRegistry.exit()
        assertTrue("尚有一路未退出时必须保持 busy", TranslationBusyRegistry.isBusy)

        TranslationBusyRegistry.exit()
        assertFalse(TranslationBusyRegistry.isBusy)
    }

    @Test
    fun tokenRelease_isIdempotentAndDoesNotUnderflowPeerToken() {
        val t1 = TranslationBusyRegistry.begin()
        val t2 = TranslationBusyRegistry.begin()
        assertTrue(TranslationBusyRegistry.isBusy)

        t1.release()
        t1.release()
        t1.release()
        assertTrue("t1 重复释放不得把 t2 的计数减穿", TranslationBusyRegistry.isBusy)

        t2.release()
        assertFalse(TranslationBusyRegistry.isBusy)
    }

    @Test
    fun tokenRelease_concurrentDoubleReleaseOnlyDecrementsOnce() {
        val keeper = TranslationBusyRegistry.begin()
        val raced = TranslationBusyRegistry.begin()
        val pool = Executors.newFixedThreadPool(4)
        val ready = CountDownLatch(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        try {
            repeat(4) {
                pool.submit {
                    ready.countDown()
                    start.await()
                    raced.release()
                    done.countDown()
                }
            }
            ready.await()
            start.countDown()
            done.await()
            assertTrue("并发多次释放同一 Token 不得误伤并行任务", TranslationBusyRegistry.isBusy)
        } finally {
            pool.shutdownNow()
            keeper.release()
        }
        assertFalse(TranslationBusyRegistry.isBusy)
    }
}
