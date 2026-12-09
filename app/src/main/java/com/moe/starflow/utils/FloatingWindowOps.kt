package com.moe.starflow.utils

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager

/**
 * 游戏 / 漫画两个悬浮服务共用的无状态窗口操作：WindowManager 增删改的防御性封装、
 * 悬浮球样式与菜单尺寸。不持有任何视图/窗口/服务引用，状态仍由调用方持有。
 */
object FloatingWindowOps {

    /** 视图是否已登记到 WindowManager（首帧 attach 前 `isAttachedToWindow` 仍为 false）。 */
    fun isViewAdded(windowManager: WindowManager, view: View): Boolean {
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return false
        return try {
            windowManager.updateViewLayout(view, params)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    fun isViewInWindow(windowManager: WindowManager, view: View): Boolean =
        view.isAttachedToWindow || isViewAdded(windowManager, view)

    fun removeViewSafely(windowManager: WindowManager, view: View): Boolean {
        if (!isViewInWindow(windowManager, view)) return false
        return try {
            windowManager.removeView(view)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /** 重新加到窗口栈顶，避免被其他 overlay 遮挡。 */
    fun bringToFront(windowManager: WindowManager, view: View, params: WindowManager.LayoutParams?) {
        if (params == null || !isViewInWindow(windowManager, view)) return
        windowManager.removeView(view)
        windowManager.addView(view, params)
    }

    /** 应用悬浮球大小/透明度；窗口位置被夹回屏内时同步更新。 */
    fun applyBallStyle(
        context: Context, prefs: SharedPreferences, floatingBallView: View,
        ballParams: WindowManager.LayoutParams?, screenWidth: Int, screenHeight: Int,
        windowManager: WindowManager
    ) {
        FloatingBallStyle.apply(floatingBallView, prefs)
        val moved = FloatingBallStyle.clampIntoDisplay(
            ballParams, FloatingBallStyle.sizePx(context, prefs), screenWidth, screenHeight
        )
        if (moved && ballParams != null && isViewInWindow(windowManager, floatingBallView)) {
            windowManager.updateViewLayout(floatingBallView, ballParams)
        }
    }

    /** 菜单窗口尺寸：横屏 40%×70%，竖屏限宽 80%、高度自适应。 */
    fun applyMenuWindowSize(dialog: AlertDialog, resources: Resources, screenWidth: Int, screenHeight: Int) {
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            dialog.window?.setLayout((screenWidth * 0.4).toInt(), (screenHeight * 0.7).toInt())
        } else {
            dialog.window?.setLayout((screenWidth * 0.80f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }
}
