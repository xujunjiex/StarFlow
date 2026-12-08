package com.moe.starflow.translate.screenshot
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.*
import com.moe.starflow.manga.*
import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.types.*
import com.moe.starflow.manga.config.*

import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.moe.starflow.utils.LogCollector

/**
 * 无障碍事件去抖处理器。
 * 漫画模式监听滚动停止、屏幕内容变化等事件，去抖后触发检测。
 */
class AccessibilityEventHandler(
    private val onTriggerDetection: (String) -> Unit,
    private val onActiveChanged: ((Boolean) -> Unit)? = null
) {
    private val handler = Handler(Looper.getMainLooper())
    private val debounceRunnables = mutableMapOf<Int, Runnable>()

    enum class Mode { MANGA }
    private var currentMode = Mode.MANGA
    @Volatile private var active = false

    companion object {
        private const val DEBOUNCE_SCROLL_MS = 200L
        private const val DEBOUNCE_CONTENT_CHANGE_MS = 150L

        private val mangaDebounceTimes = mapOf(
            AccessibilityEvent.TYPE_VIEW_SCROLLED to DEBOUNCE_SCROLL_MS,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED to DEBOUNCE_CONTENT_CHANGE_MS
        )
    }

    fun setActive(enabled: Boolean) {
        if (active == enabled) return
        active = enabled
        if (!enabled) cancel()
        handler.post { onActiveChanged?.invoke(enabled) }
    }

    fun setMode(mode: Mode) {
        if (currentMode == mode) return
        currentMode = mode
        debounceRunnables.values.forEach { handler.removeCallbacks(it) }
        debounceRunnables.clear()
    }

    fun onEvent(event: AccessibilityEvent) {
        if (!active) return
        val eventType = event.eventType
        val debounceTime = mangaDebounceTimes[eventType] ?: return

        val label = eventTypeToString(eventType)
        debounceRunnables[eventType]?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            if (!active) return@Runnable
            LogCollector.d("EventHandler", "去抖触发: $label")
            onTriggerDetection(label)
        }
        debounceRunnables[eventType] = runnable
        handler.postDelayed(runnable, debounceTime)
    }

    fun cancel() {
        debounceRunnables.values.forEach { handler.removeCallbacks(it) }
        debounceRunnables.clear()
    }

    private fun eventTypeToString(eventType: Int): String = when (eventType) {
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> "滚动停止"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "屏幕内容变化"
        else -> "未知($eventType)"
    }
}
