package com.moe.starflow.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语言连续双写回归：`APIConfig` / 语言菜单会先写 `Source_Language` 再写
 * `Target_Language`（或原子互换）。偏好监听与控制器回调可能在 50ms 内各来一次，
 * 第二次对应的是**另一个语向对**，不能被时间窗当成重复而吞掉。
 */
class LanguagePairChangeGateTest {

    @Test
    fun consecutiveSourceThenTargetWrites_keepSecondPairEvenWithinWindow() {
        val gate = LanguagePairChangeGate(windowMs = 50L)
        val accepted = mutableListOf<Pair<String, String>>()
        fun onCallback(pair: Pair<String, String>, nowMs: Long) {
            // 与真实服务一致：状态失效无条件执行，只把提示/重建交给 gate。
            if (gate.shouldHandle(pair, nowMs)) accepted += pair
        }

        // 第一次切换：ja→zh 的 Source/Target 回调（例如控制器回调）。
        onCallback("ja" to "zh", nowMs = 1_000L)

        // 紧接着写 Source_Language = en（偏好监听，距上次仅 5ms）——语向对已经变了。
        onCallback("en" to "zh", nowMs = 1_005L)

        // 紧接着写 Target_Language = zh-TW（仍在上次 50ms 内）——再次是新的语向对。
        onCallback("en" to "zh-TW", nowMs = 1_010L)

        // 最终语向以第二次合法更新为准，而不是停在 ja→zh。
        assertEquals(
            listOf("ja" to "zh", "en" to "zh", "en" to "zh-TW"),
            accepted,
        )
        assertEquals("en" to "zh-TW", accepted.last())
    }

    @Test
    fun samePairWithinWindow_isCoalesced_butRepeatsAfterWindowRunAgain() {
        val gate = LanguagePairChangeGate(windowMs = 50L)

        assertTrue(gate.shouldHandle("ja" to "zh", nowMs = 2_000L))
        assertFalse("同一语向对的重复回调应在窗口内合并", gate.shouldHandle("ja" to "zh", nowMs = 2_020L))
        assertTrue("超出窗口后同一语向对仍应重新执行提示/重建检查", gate.shouldHandle("ja" to "zh", nowMs = 2_050L))
    }

    @Test
    fun pairChangedBackWithinWindow_isNotDeduplicated() {
        val gate = LanguagePairChangeGate(windowMs = 50L)

        assertTrue(gate.shouldHandle("ja" to "zh", nowMs = 3_000L))
        assertTrue(gate.shouldHandle("en" to "zh", nowMs = 3_010L))
        assertTrue("语向对改回旧值也是新语向，不能误判为重复", gate.shouldHandle("ja" to "zh", nowMs = 3_020L))
    }
}
