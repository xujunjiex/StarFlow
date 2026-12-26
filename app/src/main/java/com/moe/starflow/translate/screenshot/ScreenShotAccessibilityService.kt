/*
 * Copyright (C) 2024 murangogo
 *
 * This library is free software; you can redistribute it and/or modify it under
 * the terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation; either version 3 of the License, or (at your option)
 * any later version.
 *
 * This library is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License along
 * with this library; if not, write to the Free Software Foundation, Inc.,
 * 59 Temple Place, Suite 330, Boston, MA 02111-1307 USA
 */

package com.moe.starflow.translate.screenshot
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.*
import com.moe.starflow.manga.*
import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.types.*
import com.moe.starflow.manga.config.*

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import com.moe.starflow.R
import com.moe.starflow.utils.LogCollector
import android.view.Display.DEFAULT_DISPLAY
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import com.moe.starflow.translate.TranslationStatusOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class ScreenShotAccessibilityService: AccessibilityService() {
    companion object {
        private const val TAG = "AccessibilityScreenshot"
        /** 上次无障碍截图成功时的单调时间戳，用于按需补齐系统 350ms 冷却。 */
        @Volatile
        var lastSuccessElapsedMs: Long = 0L
            private set
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var statusOverlay: TranslationStatusOverlay
    private val eventHandler = AccessibilityEventHandler(
        onTriggerDetection = { ScreenshotManager.notifyEventTrigger(it) },
        onActiveChanged = { enabled -> updateDynamicEventSubscription(enabled) }
    )

    private fun updateDynamicEventSubscription(active: Boolean) {
        try {
            val info = serviceInfo ?: return
            val targetTypes = if (active) {
                AccessibilityEvent.TYPE_VIEW_FOCUSED or
                    AccessibilityEvent.TYPE_VIEW_SCROLLED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            } else {
                AccessibilityEvent.TYPE_VIEW_FOCUSED
            }
            if (info.eventTypes != targetTypes) {
                info.eventTypes = targetTypes
                serviceInfo = info
                LogCollector.d(TAG, "Dynamic accessibility eventTypes updated: active=$active, mask=$targetTypes")
            }
        } catch (e: Exception) {
            LogCollector.w(TAG, "Failed to update dynamic eventTypes: ${e.message}")
        }
    }

    // 当用户点击悬浮球时调用此方法
    fun takeScreenshot(mRectF: RectF?, offset: Point, target: ScreenshotTarget = ScreenshotTarget.MANGA, requestId: Long = 0) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {  // Android 11及以上
            takeScreenshotImpl(mRectF, offset, target, requestId)
        } else {
            LogCollector.w(TAG, "Screenshot requires API 30; sdk=${Build.VERSION.SDK_INT}")
            ScreenshotManager.emitFailure(ScreenshotFailure(target, requestId, -1))
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun takeScreenshotImpl(mRectF: RectF?, offset: Point, target: ScreenshotTarget, requestId: Long) {
        val requestedGeometry = com.moe.starflow.utils.DisplaySize.geometry(this)
        val requestedCrop = mRectF?.let { RectF(it) }
        val requestedOffset = Point(offset)
        try {
            LogCollector.d(TAG, "request: display=$DEFAULT_DISPLAY crop=$mRectF offset=$offset")
            takeScreenshot(
                DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        lastSuccessElapsedMs = SystemClock.elapsedRealtime()
                        val bufferClosed = AtomicBoolean(false)
                        val closeBufferOnce = {
                            if (bufferClosed.compareAndSet(false, true)) {
                                try {
                                    screenshot.hardwareBuffer.close()
                                } catch (_: Exception) {
                                }
                            }
                        }
                        if (!serviceScope.isActive) {
                            closeBufferOnce()
                            ScreenshotManager.emitFailure(ScreenshotFailure(target, requestId, ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
                            return
                        }
                        // 在后台线程执行 GPU→CPU 整屏回读与裁剪，避免阻塞主线程；
                        // invokeOnCompletion 兜底确保即使协程未启动即被取消，hardwareBuffer 也精确关闭一次
                        val job = serviceScope.launch(Dispatchers.Default) {
                            var fullBitmap: Bitmap? = null
                            var croppedBitmap: Bitmap? = null
                            var delivered = false
                            try {
                                val hardwareBitmap = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                ) ?: error("Cannot wrap screenshot hardware buffer")
                                val full = try {
                                    hardwareBitmap.copy(Bitmap.Config.ARGB_8888, true)
                                        ?: error("Cannot copy screenshot bitmap")
                                } finally {
                                    hardwareBitmap.recycle()
                                    closeBufferOnce()
                                }
                                fullBitmap = full
                                val currentGeometry = com.moe.starflow.utils.DisplaySize.geometry(this@ScreenShotAccessibilityService)
                                if (full.width != requestedGeometry.width || full.height != requestedGeometry.height) {
                                    LogCollector.w(
                                        TAG,
                                        "screenshot buffer size mismatch: full=${full.width}x${full.height} " +
                                            "requested=$requestedGeometry current=$currentGeometry"
                                    )
                                    ScreenshotManager.emitFailure(ScreenshotFailure(target, requestId, ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
                                    return@launch
                                }
                                // cropBitmap 裁不出有效区域时返回 null（不再退化成返回 fullBitmap 本身）
                                val data = if (requestedGeometry == currentGeometry) {
                                    ScreenshotManager.createData(CapturedScreen(full, requestedGeometry), requestedCrop, requestedOffset, requestId)
                                } else ScreenshotData(full, null, requestId = requestId)
                                val cropped = data.croppedBitmap
                                croppedBitmap = cropped

                                // 使用 sharedflow 发送截图完成信号以及全屏+裁剪 bitmap
                                LogCollector.d(TAG, "success: full=${full.width}x${full.height} cropped=${cropped?.let { "${it.width}x${it.height}" }}")
                                val accepted = ScreenshotManager.emitScreenshot(data, target)
                                // emitScreenshot 返回 false 时已自行回收 data 内 bitmap，此处仅在未投递时通知宿主失败防止卡死
                                delivered = true
                                if (!accepted) {
                                    ScreenshotManager.emitFailure(ScreenshotFailure(target, requestId, ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
                                }
                            } catch (e: OutOfMemoryError) {
                                LogCollector.e(TAG, "Screenshot bitmap allocation failed", e)
                                ScreenshotManager.emitFailure(ScreenshotFailure(target, requestId, ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
                                launch(Dispatchers.Main) { showToast(getString(R.string.error_screenshot_memory)) }
                            } catch (e: Exception) {
                                LogCollector.e(TAG, "Error processing screenshot", e)
                                ScreenshotManager.emitFailure(ScreenshotFailure(target, requestId, ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
                                launch(Dispatchers.Main) {
                                    showToast(getString(R.string.toast_screenshot_failed_format, e.message.orEmpty()))
                                }
                            } finally {
                                if (!delivered) {
                                    croppedBitmap?.takeIf { it !== fullBitmap && !it.isRecycled }?.recycle()
                                    fullBitmap?.takeIf { !it.isRecycled }?.recycle()
                                }
                                closeBufferOnce()
                            }
                        }
                        job.invokeOnCompletion { closeBufferOnce() }
                    }

                    override fun onFailure(errorCode: Int) {
                        val errorText = when (errorCode){
                            ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> getString(R.string.error_screenshot_internal)
                            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> getString(R.string.error_screenshot_access)
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> getString(R.string.error_screenshot_interval)
                            ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> getString(R.string.error_screenshot_display)
                            else -> getString(R.string.error_screenshot_code, errorCode)
                        }
                        val delivered = ScreenshotManager.emitFailure(ScreenshotFailure(target, requestId, errorCode))
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && delivered) {
                            // 频率限流已交由宿主自动退避，不再反复弹 Toast 刷屏
                            LogCollector.w(TAG, "onFailure(rate-limited): errorCode=$errorCode, $errorText")
                        } else {
                            LogCollector.e(TAG, "onFailure: errorCode=$errorCode, $errorText", null)
                            showToast(errorText)
                        }
                    }
                }
            )
        } catch (e: Exception) {
            LogCollector.e(TAG, "Screenshot request failed", e)
            ScreenshotManager.emitFailure(ScreenshotFailure(target, requestId, -1))
            showToast(getString(com.moe.starflow.R.string.toast_screenshot_failed_format, e.toString()))
        }
    }


    fun showToast(message: String) {
        statusOverlay.show(message)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        statusOverlay = TranslationStatusOverlay.getInstance(this)
        AccessibilityServiceManager.setService(this)
        ScreenshotManager.registerEventHandler(eventHandler)
        LogCollector.d(TAG, "Service connected: sdk=${Build.VERSION.SDK_INT} capabilities=${serviceInfo?.capabilities}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.let { eventHandler.onEvent(it) }
    }

    override fun onInterrupt() {
        LogCollector.d(TAG, "Service interrupted")
    }

    override fun onDestroy() {
        LogCollector.d(TAG, "Service disconnected")
        super.onDestroy()
        // 取消服务
        AccessibilityServiceManager.setService(null)
        // 释放悬浮提示条
        if (::statusOverlay.isInitialized) {
            statusOverlay.release()
        }
        // 取消事件处理并从 ScreenshotManager 注销
        ScreenshotManager.unregisterEventHandler(eventHandler)
        eventHandler.cancel()
        // 取消所有协程
        serviceScope.cancel()
    }
}
