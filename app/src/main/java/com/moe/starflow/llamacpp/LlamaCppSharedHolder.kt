package com.moe.starflow.llamacpp

import android.content.Context
import com.moe.starflow.model.ModelSlotId
import com.moe.starflow.model.SharedLocalEngineCache
import com.moe.starflow.utils.LogCollector

/**
 * LlamaCpp 引擎的进程级共享实例持有器（沿用老 `HyMT2SharedHolder` 的语义）。
 *
 * - 模型 0.4~3GB，全 app（游戏/漫画/文本/聊天）共享**同一个热实例**：复用前缀 KV 缓存、
 *   避免每次页面切换冷加载（冷加载后解码明显变慢）。
 * - 实例 `keepAlive=true`：各调用方 `release()` 只取消在途任务、不释放模型。
 * - 换模型 / 换参数（提示词、线程、上下文等）时重建实例：key = 模型 id + 参数指纹。
 * - `releaseIfNotCurrent()` 由 `TranslatorFactory.create` 在每次创建引擎前调用：
 *   当前引擎不再是 LlamaCpp（或换了模型）时，把旧模型换出内存。
 * - 锁序、非阻塞租约与后台释放线程统一由 [SharedLocalEngineCache] 维护。
 */
object LlamaCppSharedHolder {

    private const val TAG = "LlamaCppSharedHolder"

    private val cache = SharedLocalEngineCache<LlamaCppTranslation, String>(
        tag = TAG,
        slotId = ModelSlotId.TRANSLATE_LLAMACPP,
        releaseThreadName = "LlamaCpp-Release",
    )

    /**
     * 实例指纹 = **只在加载时生效**的参数（模型文件、上下文、线程数）。
     *
     * ⚠️ 提示词 / 温度 / top_p / top_k / 重复惩罚 / 最大输出 / 思考开关**不进指纹**：
     * 这些是每次推理现读的（见 `LlamaCppTranslation.currentParams()`），改了立即生效，
     * 没必要为了改个温度把几百 MB 的模型重新加载一遍。
     */
    private fun keyOf(model: LlamaCppModel): String {
        val p = model.params
        return buildString {
            append(model.id).append('|')
            append(model.fileName).append('|')
            append(p.contextSize).append('|')
            append(p.threads).append('|')
            append(p.batchThreads)
        }
    }

    fun get(context: Context, model: LlamaCppModel): LlamaCppTranslation {
        val key = keyOf(model)
        // 模型/参数变了，或实例已释放 → 换出旧实例（后台释放，理由见 releaseIfNotCurrent）
        return cache.getOrCreate(
            key = key,
            onKeyChanged = { oldKey, newKey ->
                LogCollector.d(TAG, "实例指纹变化：旧实例交后台释放（$oldKey → $newKey）")
            },
            create = {
                LlamaCppTranslation(context.applicationContext, model).also {
                    LogCollector.d(TAG, "新建共享实例：${model.displayName}")
                }
            },
        )
    }

    fun isLoaded(): Boolean = cache.isLoaded()

    /**
     * 非阻塞空闲回收：供进程级模型回收器在后台线程调用。
     * 正在加载（initializing）、推理（inFlight/requests）或本地翻译互斥锁被占时跳过并返回 false。
     */
    fun tryReleaseIfIdle(): Boolean = cache.tryReleaseIfIdle()

    /**
     * 当前不需要 LlamaCpp 引擎（或换成了别的模型）时释放缓存实例。
     * 只在真换了 key 时释放；key 相同不动（保住热模型）。
     *
     * ⚠️ 摘掉实例后的释放必须**在后台线程**进行（由 [SharedLocalEngineCache] 的守护线程执行），
     * 绝不阻塞调用线程：同步 `release()` 会 `join` 在途推理（最长 3s）、再轮询 `inFlight`
     * 等 native 调用退出（最长 3s），最后 `nativeRelease` 还要抢 native 的 `g_mutex` ——
     * 而 `nativeInit` **整个加载期**都持着那把锁（含首次解码预热，实测 15s 量级）。
     * `get()` / `releaseIfNotCurrent()` 的调用方包含 `TranslatorFactory.create()` 与
     * `MainActivity` 的启动预热，都在主线程，同步做就是 ANR。
     *
     * 代价是换模型期间旧、新两个模型会短暂同时驻留内存（几百 MB ~ 几 GB），
     * 这是与「主线程不卡」权衡后的选择。
     */
    fun releaseIfNotCurrent(model: LlamaCppModel?) {
        val wantKey = model?.let { keyOf(it) }
        cache.releaseIf(
            predicate = { _, curKey -> curKey != wantKey },
            logMessage = { curKey -> "引擎切换：释放旧实例（$curKey → ${wantKey ?: "无"}）" },
        )
    }

    /** 后台预加载（把加载耗时挪到用户第一次翻译之前）。 */
    fun warmUp(context: Context, model: LlamaCppModel?) {
        if (model == null) return
        get(context, model).warmUp()
    }
}
