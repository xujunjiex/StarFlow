package com.moe.starflow.utils

import android.app.AlertDialog
import android.app.Application
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [FloatingWindowOps] 的窗口探活与菜单尺寸守卫。
 *
 * 关键窗口期：`addView()` 同步登记，但 `isAttachedToWindow` 要等下一帧。这里用 mock
 * WindowManager 模拟「updateViewLayout 成功 = 已登记 / 抛 IllegalArgumentException = 未登记」，
 * 锁住两件事：首帧窗口期不能误判为未添加；不确定是否在窗口时不能直接 removeView。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FloatingWindowOpsTest {

    private val ctx: Application get() = RuntimeEnvironment.getApplication()

    private fun newWindowManager(): WindowManager = mock(WindowManager::class.java)

    private fun viewWithParams(params: WindowManager.LayoutParams = WindowManager.LayoutParams()): View =
        View(ctx).apply { layoutParams = params }

    /** 让探活表现为「视图未登记」：已移除的视图 updateViewLayout 会抛 IllegalArgumentException。 */
    private fun rejectUpdate(wm: WindowManager, view: View) {
        doThrow(IllegalArgumentException("view is not attached"))
            .`when`(wm)
            .updateViewLayout(view, view.layoutParams as WindowManager.LayoutParams)
    }

    @Test
    fun isViewAdded_withoutWindowManagerParams_isFalse() {
        val wm = newWindowManager()
        val view = View(ctx)

        assertFalse(FloatingWindowOps.isViewAdded(wm, view))
        verifyNoInteractions(wm)
    }

    @Test
    fun isViewAdded_whenUpdateSucceeds_isTrue() {
        val wm = newWindowManager()
        val view = viewWithParams()

        assertTrue(FloatingWindowOps.isViewAdded(wm, view))
        verify(wm).updateViewLayout(view, view.layoutParams)
    }

    @Test
    fun isViewAdded_whenUpdateThrowsIllegalArgument_isFalse() {
        val wm = newWindowManager()
        val view = viewWithParams()
        rejectUpdate(wm, view)

        assertFalse(FloatingWindowOps.isViewAdded(wm, view))
    }

    /** addView 后首帧 attach 前：`isAttachedToWindow` 还是 false，但窗口登记已生效。 */
    @Test
    fun isViewInWindow_preAttachWindow_isTrueWhenUpdateSucceeds() {
        val wm = newWindowManager()
        val view = viewWithParams()

        assertFalse("裸 View 不应已 attach", view.isAttachedToWindow)
        assertTrue(FloatingWindowOps.isViewInWindow(wm, view))
    }

    @Test
    fun isViewInWindow_notRegistered_isFalse() {
        val wm = newWindowManager()
        val view = viewWithParams()
        rejectUpdate(wm, view)

        assertFalse(FloatingWindowOps.isViewInWindow(wm, view))
    }

    @Test
    fun removeViewSafely_inWindow_removesAndReturnsTrue() {
        val wm = newWindowManager()
        val view = viewWithParams()

        assertTrue(FloatingWindowOps.removeViewSafely(wm, view))
        verify(wm).removeView(view)
    }

    @Test
    fun removeViewSafely_notInWindow_doesNotCallRemoveView() {
        val wm = newWindowManager()
        val view = viewWithParams()
        rejectUpdate(wm, view)

        assertFalse(FloatingWindowOps.removeViewSafely(wm, view))
        verify(wm, never()).removeView(any(View::class.java))
    }

    @Test
    fun removeViewSafely_removeThrows_returnsFalse() {
        val wm = newWindowManager()
        val view = viewWithParams()
        doThrow(IllegalArgumentException("already removed")).`when`(wm).removeView(view)

        assertFalse(FloatingWindowOps.removeViewSafely(wm, view))
    }

    @Test
    fun bringToFront_inWindow_removesThenAddsWithSameParams() {
        val wm = newWindowManager()
        val params = WindowManager.LayoutParams()
        val view = viewWithParams(params)

        FloatingWindowOps.bringToFront(wm, view, params)

        val order = inOrder(wm)
        order.verify(wm).updateViewLayout(view, params)
        order.verify(wm).removeView(view)
        order.verify(wm).addView(view, params)
    }

    @Test
    fun bringToFront_nullParams_doesNothing() {
        val wm = newWindowManager()
        val view = viewWithParams()

        FloatingWindowOps.bringToFront(wm, view, null)

        verifyNoInteractions(wm)
    }

    @Test
    fun bringToFront_notInWindow_doesNotRemoveOrAdd() {
        val wm = newWindowManager()
        val params = WindowManager.LayoutParams()
        val view = viewWithParams(params)
        rejectUpdate(wm, view)

        FloatingWindowOps.bringToFront(wm, view, params)

        verify(wm, never()).removeView(any(View::class.java))
        verify(wm, never()).addView(any(View::class.java), any(WindowManager.LayoutParams::class.java))
    }

    @Test
    fun applyMenuWindowSize_portrait_limitsWidthTo80Percent() {
        val dialog = newDialog()

        FloatingWindowOps.applyMenuWindowSize(dialog, ctx.resources, 1000, 2000)

        val attrs = dialog.window!!.attributes
        assertEquals(800, attrs.width)
        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, attrs.height)
    }

    @Test
    fun applyMenuWindowSize_landscape_uses40x70Percent() {
        val dialog = newDialog()
        val config = Configuration(ctx.resources.configuration).apply {
            orientation = Configuration.ORIENTATION_LANDSCAPE
        }
        val landscape = ctx.createConfigurationContext(config).resources

        FloatingWindowOps.applyMenuWindowSize(dialog, landscape, 1000, 2000)

        val attrs = dialog.window!!.attributes
        assertEquals(400, attrs.width)
        assertEquals(1400, attrs.height)
    }

    private fun newDialog(): AlertDialog =
        AlertDialog.Builder(ctx, android.R.style.Theme_Material_Dialog_Alert).create()
}
