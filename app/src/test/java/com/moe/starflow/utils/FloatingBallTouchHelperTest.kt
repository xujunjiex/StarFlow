package com.moe.starflow.utils

import android.app.Application
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * [FloatingBallTouchHelper] 的行为守卫：单击延迟、双击取消单击、长按阈值、拖拽取消点击/长按、
 * 显示边界夹取，以及服务销毁时 [FloatingBallTouchHelper.cancelPending] 对 Handler 回调的清理。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FloatingBallTouchHelperTest {

    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val wm: WindowManager = mock(WindowManager::class.java)
    private val view = View(ctx)
    private val params = WindowManager.LayoutParams().apply { x = 100; y = 100 }

    private var now = 1_000L
    private var singles = 0
    private var doubles = 0
    private var longs = 0
    private var dragEnds = 0

    private fun helper(config: FloatingBallTouchHelper.Config = FloatingBallTouchHelper.Config()) =
        FloatingBallTouchHelper(
            ballView = view,
            params = params,
            windowManager = wm,
            screenSize = { Size(1080, 2400) },
            ballSizePx = { 100 },
            ballAlpha = { 1f },
            onSingleTap = { singles++ },
            onDoubleTap = { doubles++ },
            onLongPress = { longs++ },
            onDragEnd = { dragEnds++ },
            config = config,
            clock = { now },
        ).also { it.attach() }

    private fun dispatch(action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(0L, 0L, action, x, y, 0)
        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun tap(x: Float = 10f, y: Float = 10f) {
        dispatch(MotionEvent.ACTION_DOWN, x, y)
        dispatch(MotionEvent.ACTION_UP, x, y)
    }

    private fun idle(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test fun singleTap_waitsForDoubleClickWindowThenFires() {
        helper()
        tap()
        idle(299)
        assertEquals("双击窗口内不能提前触发单击", 0, singles)
        idle(2)
        assertEquals(1, singles)
        assertEquals(0, doubles)
    }

    @Test fun doubleTap_cancelsPendingSingleClick() {
        helper()
        tap()
        now += 100
        tap()
        assertEquals(1, doubles)
        assertEquals(0, singles)
        idle(400)
        assertEquals("双击必须撤掉第一次点击挂起的单击回调", 0, singles)
    }

    @Test fun longPress_firesAtConfiguredDelayAndSuppressesClick() {
        helper(FloatingBallTouchHelper.Config(longPressDelayMs = 300L))
        dispatch(MotionEvent.ACTION_DOWN, 10f, 10f)
        idle(299)
        assertEquals(0, longs)
        idle(2)
        assertEquals(1, longs)
        dispatch(MotionEvent.ACTION_UP, 10f, 10f)
        idle(400)
        assertEquals("长按之后的抬手不能再算单击", 0, singles)
        assertEquals(0, doubles)
    }

    @Test fun drag_cancelsClickAndLongPress() {
        helper()
        dispatch(MotionEvent.ACTION_DOWN, 10f, 10f)
        dispatch(MotionEvent.ACTION_MOVE, 30f, 30f)
        idle(400)
        assertEquals("移动超过长按阈值必须撤销长按", 0, longs)
        dispatch(MotionEvent.ACTION_UP, 30f, 30f)
        idle(400)
        assertEquals("拖拽结束不能触发单击", 0, singles)
        assertEquals(0, doubles)
        assertEquals("拖拽结束必须回调 onDragEnd", 1, dragEnds)
        verify(wm).updateViewLayout(view, params)
    }

    @Test fun drag_clampsWindowInsideDisplay() {
        helper()
        dispatch(MotionEvent.ACTION_DOWN, 500f, 500f)
        dispatch(MotionEvent.ACTION_MOVE, -5_000f, -5_000f)
        assertEquals(0, params.x)
        assertEquals(0, params.y)

        dispatch(MotionEvent.ACTION_MOVE, 5_000f, 5_000f)
        assertEquals("右下边界 = 屏幕尺寸 - 球尺寸", 980, params.x)
        assertEquals(2_300, params.y)
    }

    @Test fun cancelPending_dropsCallbacksAndResetsDoubleClickBaseline() {
        val helper = helper()
        tap()
        helper.cancelPending()
        idle(400)
        assertEquals("取消后待执行的单击不能触发", 0, singles)

        now += 50
        tap()
        idle(301)
        assertEquals("取消时清除 lastClickTime，下一次点击重新按单击处理", 1, singles)
        assertEquals(0, doubles)

        dispatch(MotionEvent.ACTION_DOWN, 10f, 10f)
        helper.cancelPending()
        idle(400)
        assertEquals("取消后待执行的长按不能触发", 0, longs)
    }
}
