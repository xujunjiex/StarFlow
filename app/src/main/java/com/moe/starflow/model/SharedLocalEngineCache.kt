package com.moe.starflow.model

import com.moe.starflow.utils.LocalTranslationCoordinator
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.TranslationBusyRegistry

/**
 * 交由 [SharedLocalEngineCache] 统一托管生命周期的本地翻译引擎契约。
 *
 * 仅暴露共享缓存与非阻塞空闲回收必需的 5 个最小成员，避免跨持有器重复维护锁序与后台释放线程。
 */
interface ManagedLocalEngine {
    val isReleased: Boolean
    val isLoaded: Boolean
    val isBusy: Boolean
    var keepAlive: Boolean

    /** 仅供共享持有器在拆离引用后调用：无条件取消在途任务并释放底层 native 资源。 */
    fun destroyFromHolder()
}

/**
 * 进程级共享本地翻译引擎缓存（供 NLLB 与 LlamaCpp 共用）。
 *
 * - 负责按指纹复用单个常驻热实例，并联动 [ModelLifecycleManager] 刷新活跃时间戳。
 * - [tryReleaseIfIdle] 在不阻塞调用线程、不打断在途推理的前提下，先拿非阻塞
 *   [LocalTranslationCoordinator.tryAcquire] 租约并在锁内二次复核，释放租约后再执行销毁，避免死锁。
 * - 主动切换/显式卸载在锁内摘除引用并立即于后台守护线程执行 [ManagedLocalEngine.destroyFromHolder]，
 *   绝不阻塞主线程。
 */
class SharedLocalEngineCache<T : ManagedLocalEngine, K : Any>(
    private val tag: String,
    private val slotId: ModelSlotId,
    private val releaseThreadName: String,
) {
    private val lock = Any()

    @Volatile private var instance: T? = null
    @Volatile private var instanceKey: K? = null
    @Volatile private var lastReleaseThread: Thread? = null

    fun getOrCreate(
        key: K,
        onKeyChanged: (oldKey: K?, newKey: K) -> Unit = { _, _ -> },
        create: () -> T,
    ): T = synchronized(lock) {
        val cur = instance
        val result = if (cur != null && !cur.isReleased && key == instanceKey) {
            cur
        } else {
            if (cur != null && !cur.isReleased) {
                onKeyChanged(instanceKey, key)
                detachAndReleaseAsyncLocked(cur)
            } else if (cur != null) {
                instance = null
                instanceKey = null
            }
            create().also {
                it.keepAlive = true
                instance = it
                instanceKey = key
            }
        }
        ModelLifecycleManager.touch(slotId)
        result
    }

    fun isLoaded(): Boolean = instance?.isLoaded == true

    /**
     * 非阻塞空闲回收：供 [ModelLifecycleManager] 在后台线程调用。
     * 正在加载、推理或本地翻译互斥锁被占用时跳过并返回 false。
     */
    fun tryReleaseIfIdle(): Boolean {
        val cur = instance ?: return false
        if (cur.isReleased) {
            synchronized(lock) {
                if (instance === cur) {
                    instance = null
                    instanceKey = null
                }
            }
            return false
        }
        if (!cur.isLoaded || cur.isBusy || TranslationBusyRegistry.isBusy) return false
        val lease = LocalTranslationCoordinator.tryAcquire() ?: return false
        val detached = try {
            synchronized(lock) {
                val active = instance
                if (active !== cur || active.isReleased || !active.isLoaded || active.isBusy || TranslationBusyRegistry.isBusy) {
                    null
                } else {
                    instance = null
                    instanceKey = null
                    active.keepAlive = false
                    active
                }
            }
        } finally {
            lease.close()
        }
        if (detached == null) return false
        LogCollector.i(tag, "空闲回收：释放共享实例")
        ModelLifecycleManager.notifyUnloaded(slotId)
        runCatching { detached.destroyFromHolder() }
            .onFailure { LogCollector.e(tag, "空闲回收释放共享实例失败", it) }
        return true
    }

    /** 满足 [predicate] 时摘除当前实例并在后台守护线程释放；未触发释放返回 null。 */
    fun releaseIf(
        predicate: (cur: T, curKey: K?) -> Boolean,
        logMessage: (curKey: K?) -> String? = { null },
    ): Thread? = synchronized(lock) {
        val cur = instance ?: return null
        if (cur.isReleased) {
            instance = null
            instanceKey = null
            return null
        }
        val key = instanceKey
        if (!predicate(cur, key)) return null
        logMessage(key)?.let { LogCollector.d(tag, it) }
        detachAndReleaseAsyncLocked(cur)
    }

    /** 立即在后台释放当前缓存实例。 */
    fun releaseAsync(): Thread? = synchronized(lock) {
        val cur = instance ?: return null
        detachAndReleaseAsyncLocked(cur)
    }

    /** 删除模型前同步等待后台释放结束（含已在途的释放线程），避免删除文件与销毁竞态。 */
    fun releaseAndAwait(timeoutMs: Long = 5_000L) {
        val thread = synchronized(lock) {
            val cur = instance
            if (cur != null) detachAndReleaseAsyncLocked(cur) else lastReleaseThread
        } ?: return
        runCatching { thread.join(timeoutMs) }
    }

    /** 仅供单测同步重置状态。 */
    internal fun resetForTest() {
        val cur = synchronized(lock) {
            val existing = instance
            instance = null
            instanceKey = null
            lastReleaseThread = null
            existing
        }
        cur?.destroyFromHolder()
    }

    private fun detachAndReleaseAsyncLocked(cur: T): Thread {
        instance = null
        instanceKey = null
        cur.keepAlive = false
        ModelLifecycleManager.notifyUnloaded(slotId)
        return Thread {
            runCatching { cur.destroyFromHolder() }
                .onFailure { LogCollector.e(tag, "后台释放共享实例失败", it) }
        }.apply {
            name = releaseThreadName
            isDaemon = true
            start()
        }.also { lastReleaseThread = it }
    }
}
