package com.moe.starflow.translate

/**
 * 悬浮窗语言切换回调的「状态失效 / 昂贵副作用」分离器。
 *
 * 一次切换可能同时触发偏好监听与控制器回调；而偏好本身还可能被连续写两次
 * （先 `Source_Language` 再 `Target_Language`，或互换的原子双键）。这两次回调对应
 * **两个不同语向对**，第二次绝不能被时间窗吞掉。
 *
 * 约定：
 * - 调用方必须每次回调先无条件执行状态失效（config 快照、区域/翻译缓存、结果窗等）；
 * - 只把「弹语言提示、重建翻译器」等昂贵且有副作用的动作交给本类判定；
 * - 语向对变了 ⇒ 即使距上次不足 [windowMs] 也立即执行；
 * - 同一语向对在 [windowMs] 内重复 ⇒ 合并，只执行一次。
 */
class LanguagePairChangeGate(private val windowMs: Long = 50L) {

    private var lastPair: Pair<String, String>? = null
    private var lastHandledAtMs = 0L

    /** 当前语向对是否需要执行后续昂贵动作。必须在状态失效之后调用。 */
    fun shouldHandle(pair: Pair<String, String>, nowMs: Long): Boolean {
        val duplicate = pair == lastPair && nowMs - lastHandledAtMs < windowMs
        if (!duplicate) {
            lastPair = pair
            lastHandledAtMs = nowMs
        }
        return !duplicate
    }
}
