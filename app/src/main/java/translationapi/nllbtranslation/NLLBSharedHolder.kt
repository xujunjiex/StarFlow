package translationapi.nllbtranslation

import android.content.Context
import com.moe.starflow.utils.LocalTranslationCoordinator
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.TranslationBusyRegistry

/**
 * NLLB 引擎的进程级共享实例持有器（参照 [com.moe.starflow.llamacpp.LlamaCppSharedHolder]）。
 *
 * - 避免阅读器/悬浮窗/批量翻译每次创建引擎都重复加载 4 个 ONNX Session 与 C++ SentencePiece。
 * - 实例 `keepAlive = true`：各调用方 `release()` 只取消在途任务，不卸载共享模型。
 * - 切到其他翻译引擎时由 `TranslatorFactory` 调用 [releaseIfNotCurrent] 在后台完整释放。
 * - 进程级空闲/退后台/内存压力回收由 [tryReleaseIfIdle] 执行（绝不打断正在进行的推理）。
 */
object NLLBSharedHolder {

    private const val TAG = "NLLBSharedHolder"

    @Volatile
    private var instance: NLLBTranslation? = null

    /** 纯 JVM 单测可替换工厂以注入假核心。 */
    @Volatile
    internal var instanceFactory: (Context) -> NLLBTranslation = { ctx -> NLLBTranslation(ctx) }

    @Synchronized
    fun get(context: Context): NLLBTranslation {
        val cur = instance
        if (cur != null && !cur.released) {
            com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.TRANSLATE_NLLB)
            return cur
        }
        val created = instanceFactory(context.applicationContext).also { it.keepAlive = true }
        instance = created
        com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.TRANSLATE_NLLB)
        LogCollector.d(TAG, "新建 NLLB 共享实例")
        return created
    }

    fun isLoaded(): Boolean = instance?.let { !it.released } == true

    /** 当前不再使用 NLLB（切换引擎 / 简繁直出 / 删除模型）时在后台释放缓存实例。 */
    @Synchronized
    fun releaseIfNotCurrent(isNllbSelected: Boolean) {
        if (isNllbSelected) return
        val cur = instance ?: return
        if (cur.released) {
            instance = null
            return
        }
        LogCollector.d(TAG, "引擎切换：后台释放 NLLB 共享实例")
        detachAndReleaseAsync(cur)
    }

    /** 显式立即异步释放（例如模型管理页删除 NLLB 模型时）。 */
    @Synchronized
    fun releaseAsync() {
        val cur = instance ?: return
        detachAndReleaseAsync(cur)
    }

    /**
     * 非阻塞空闲回收：供进程级模型回收器在后台线程调用。
     * 若当前正忙（有在途翻译、初始化中、或本地翻译互斥锁被占），直接跳过并返回 false。
     */
    fun tryReleaseIfIdle(): Boolean {
        val cur = instance ?: return false
        if (cur.released) {
            synchronized(this) { if (instance === cur) instance = null }
            return false
        }
        if (TranslationBusyRegistry.isBusy || cur.isBusy) return false
        val lease = LocalTranslationCoordinator.tryAcquire() ?: return false
        val detached = try {
            synchronized(this) {
                val active = instance
                if (active !== cur || active.released || active.isBusy || TranslationBusyRegistry.isBusy) {
                    null
                } else {
                    instance = null
                    active.keepAlive = false
                    active
                }
            }
        } finally {
            lease.close()
        }
        if (detached == null) return false
        LogCollector.i(TAG, "空闲回收：释放 NLLB 共享实例")
        detached.destroyFromHolder()
        return true
    }

    /** 删除模型前同步等待后台释放结束，避免删除文件与销毁/重建竞态。 */
    @Synchronized
    fun releaseAndAwaitForDelete(timeoutMs: Long = 5_000L) {
        val cur = instance ?: return
        val t = detachAndReleaseAsync(cur)
        runCatching { t.join(timeoutMs) }
    }

    private fun detachAndReleaseAsync(cur: NLLBTranslation): Thread {
        instance = null
        cur.keepAlive = false
        com.moe.starflow.model.ModelLifecycleManager.notifyUnloaded(com.moe.starflow.model.ModelSlotId.TRANSLATE_NLLB)
        return Thread { cur.destroyFromHolder() }.apply {
            name = "NLLB-Release"
            isDaemon = true
            start()
        }
    }

    /** 仅供单测重置状态。 */
    @Synchronized
    internal fun resetForTest() {
        val cur = instance
        instance = null
        cur?.destroyFromHolder()
        instanceFactory = { ctx -> NLLBTranslation(ctx) }
    }
}
