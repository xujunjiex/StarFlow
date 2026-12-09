package translationapi.nllbtranslation

import android.content.Context
import com.moe.starflow.model.ModelSlotId
import com.moe.starflow.model.SharedLocalEngineCache
import com.moe.starflow.utils.LogCollector

/**
 * NLLB 引擎的进程级共享实例持有器（参照 [com.moe.starflow.llamacpp.LlamaCppSharedHolder]）。
 *
 * - 避免阅读器/悬浮窗/批量翻译每次创建引擎都重复加载 4 个 ONNX Session 与 C++ SentencePiece。
 * - 实例 `keepAlive = true`：各调用方 `release()` 只取消在途任务，不卸载共享模型。
 * - 切到其他翻译引擎时由 `TranslatorFactory` 调用 [releaseIfNotCurrent] 在后台完整释放。
 * - 进程级空闲/退后台/内存压力回收由 [tryReleaseIfIdle] 执行（绝不打断正在进行的推理）。
 * - 锁序、非阻塞租约与后台释放线程统一由 [SharedLocalEngineCache] 维护。
 */
object NLLBSharedHolder {

    private const val TAG = "NLLBSharedHolder"

    private val cache = SharedLocalEngineCache<NLLBTranslation, Unit>(
        tag = TAG,
        slotId = ModelSlotId.TRANSLATE_NLLB,
        releaseThreadName = "NLLB-Release",
    )

    /** 纯 JVM 单测可替换工厂以注入假核心。 */
    @Volatile
    internal var instanceFactory: (Context) -> NLLBTranslation = { ctx -> NLLBTranslation(ctx) }

    fun get(context: Context): NLLBTranslation = cache.getOrCreate(Unit) {
        instanceFactory(context.applicationContext).also {
            LogCollector.d(TAG, "新建 NLLB 共享实例")
        }
    }

    fun isLoaded(): Boolean = cache.isLoaded()

    /** 当前不再使用 NLLB（切换引擎 / 简繁直出 / 删除模型）时在后台释放缓存实例。 */
    fun releaseIfNotCurrent(isNllbSelected: Boolean) {
        if (isNllbSelected) return
        cache.releaseIf(
            predicate = { _, _ -> true },
            logMessage = { "引擎切换：后台释放 NLLB 共享实例" },
        )
    }

    /** 显式立即异步释放（例如模型管理页删除 NLLB 模型时）。 */
    fun releaseAsync() {
        cache.releaseAsync()
    }

    /**
     * 非阻塞空闲回收：供进程级模型回收器在后台线程调用。
     * 若当前正忙（有在途翻译、初始化中、或本地翻译互斥锁被占），直接跳过并返回 false。
     */
    fun tryReleaseIfIdle(): Boolean = cache.tryReleaseIfIdle()

    /** 删除模型前同步等待后台释放结束，避免删除文件与销毁/重建竞态。 */
    fun releaseAndAwaitForDelete(timeoutMs: Long = 5_000L) {
        cache.releaseAndAwait(timeoutMs)
    }

    /** 仅供单测重置状态。 */
    @Synchronized
    internal fun resetForTest() {
        cache.resetForTest()
        instanceFactory = { ctx -> NLLBTranslation(ctx) }
    }
}
