package com.moe.starflow.utils

import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs

/**
 * 游戏 / 漫画悬浮球共用的触控判定：拖拽、显示边界夹取、单击 / 双击 / 长按。
 *
 * 所有权：[com.moe.starflow.translate.FloatingBallService] /
 * [com.moe.starflow.manga.MangaFloatingService] 各自创建并 [attach] 到自己的 `floatingBallView`，
 * 在服务 `onDestroy` 调 [cancelPending] 清掉 Handler 回调。Helper 只持有本服务的视图、
 * `WindowManager` 与 `LayoutParams`（同一实例由服务继续持有），不引入额外进程级状态。
 *
 * 两服务唯一的历史差异是长按延迟（都读 `Custom_Long_Press_Delay`，默认 300ms），
 * 通过 [Config.longPressDelayMs] 注入，不复制实现。拖拽坐标按球尺寸夹进显示区域：
 * 窗口 x/y 是左上角、球只向右下生长，夹取避免球被拖到屏外后无法再拖回。
 */
class FloatingBallTouchHelper(
    private val ballView: View,
    private val params: WindowManager.LayoutParams,
    private val windowManager: WindowManager,
    private val screenSize: () -> Size,
    private val ballSizePx: () -> Int,
    private val ballAlpha: () -> Float,
    private val onSingleTap: () -> Unit,
    private val onDoubleTap: () -> Unit,
    private val onLongPress: () -> Unit,
    private val onDragMove: (() -> Unit)? = null,
    private val onDragEnd: (() -> Unit)? = null,
    private val config: Config = Config(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Config(
        val clickSlop: Float = 5f,
        val longPressSlop: Float = 10f,
        val longPressDelayMs: Long = 300L,
        val doubleClickDelayMs: Long = 300L,
    )

    private enum class Gesture { LongPress, Drag }

    private val handler = Handler(Looper.getMainLooper())
    private var gesture: Gesture? = null
    private var lastClickTime = 0L
    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f

    private val singleClickRunnable = Runnable { onSingleTap() }
    private val longPressRunnable = Runnable {
        gesture = Gesture.LongPress
        playLongPressFeedback()
        onLongPress()
    }

    fun attach() {
        ballView.setOnTouchListener { _, event -> onTouch(event) }
    }

    /** 服务销毁时清理所有待执行的单击 / 长按回调，避免迟到的 Handler 消息碰已移除的视图。 */
    fun cancelPending() {
        handler.removeCallbacks(singleClickRunnable)
        handler.removeCallbacks(longPressRunnable)
        lastClickTime = 0L
        gesture = null
    }

    private fun onTouch(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                initialX = params.x
                initialY = params.y
                initialTouchX = event.rawX
                initialTouchY = event.rawY
                handler.postDelayed(longPressRunnable, config.longPressDelayMs)
                gesture = null
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - initialTouchX
                val dy = event.rawY - initialTouchY
                if (abs(dx) > config.longPressSlop || abs(dy) > config.longPressSlop) {
                    handler.removeCallbacks(longPressRunnable)
                }
                if (abs(dx) > config.clickSlop || abs(dy) > config.clickSlop) {
                    gesture = Gesture.Drag
                    dragTo(initialX + dx, initialY + dy)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                if (gesture == null) {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (abs(dx) <= config.clickSlop && abs(dy) <= config.clickSlop) {
                        handleTap()
                    }
                } else if (gesture == Gesture.Drag) {
                    onDragEnd?.invoke()
                }
                gesture = null
                return true
            }
            else -> return false
        }
    }

    private fun dragTo(rawX: Float, rawY: Float) {
        val screen = screenSize()
        val size = ballSizePx()
        val maxX = (screen.width - size).coerceAtLeast(0)
        val maxY = (screen.height - size).coerceAtLeast(0)
        params.x = rawX.toInt().coerceIn(0, maxX)
        params.y = rawY.toInt().coerceIn(0, maxY)
        windowManager.updateViewLayout(ballView, params)
        onDragMove?.invoke()
    }

    private fun handleTap() {
        val now = clock()
        if (now - lastClickTime < config.doubleClickDelayMs) {
            handler.removeCallbacks(singleClickRunnable)
            lastClickTime = 0L
            playDoubleTapFeedback()
            onDoubleTap()
        } else {
            lastClickTime = now
            handler.removeCallbacks(singleClickRunnable)
            handler.postDelayed(singleClickRunnable, config.doubleClickDelayMs)
        }
    }

    private fun playDoubleTapFeedback() {
        ballView.animate()
            .scaleX(0.85f).scaleY(0.85f)
            .setDuration(60)
            .withEndAction {
                ballView.animate()
                    .scaleX(1.1f).scaleY(1.1f)
                    .setDuration(60)
                    .withEndAction {
                        ballView.animate()
                            .scaleX(1f).scaleY(1f)
                            .setDuration(60)
                            .start()
                    }
                    .start()
            }
            .start()
    }

    private fun playLongPressFeedback() {
        val alpha = ballAlpha()
        ballView.animate()
            .scaleX(1.2f).scaleY(1.2f)
            .alpha(alpha * 0.7f)
            .setDuration(100)
            .withEndAction {
                ballView.animate()
                    .scaleX(1f).scaleY(1f)
                    .alpha(alpha)
                    .setDuration(100)
                    .start()
            }
            .start()
    }
}
