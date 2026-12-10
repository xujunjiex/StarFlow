package com.moe.starflow.translate.screenshot

import android.content.Context
import android.content.SharedPreferences

/**
 * 游戏 / 漫画悬浮窗共用的截图 Provider 工厂。
 *
 * 只做无状态的模式分派与构造：`Screenshot_Method` 为 1（无障碍）时按调用方目标建
 * [AccessibilityProvider]，其余值（含未设置 / 无法解析）沿用默认录屏 [MediaProjectionProvider]。
 * 实例所有权仍归创建它的 Service，由 Service 在 `onDestroy` 调用各自 `release()`。
 *
 * 前台服务类型选择不在这里：录屏先报 `MEDIA_PROJECTION`、无障碍无投影、API 34+ 用
 * `SPECIAL_USE` 的差异属于各 Service 的启动策略，保持原位。
 */
object ScreenshotProviderFactory {

    const val KEY_METHOD = "Screenshot_Method"
    const val METHOD_MEDIA_PROJECTION = 0
    const val METHOD_ACCESSIBILITY = 1

    fun method(prefs: SharedPreferences): Int =
        prefs.getString(KEY_METHOD, METHOD_MEDIA_PROJECTION.toString())?.toIntOrNull()
            ?: METHOD_MEDIA_PROJECTION

    fun create(context: Context, prefs: SharedPreferences, target: ScreenshotTarget): ScreenshotProvider =
        when (method(prefs)) {
            METHOD_ACCESSIBILITY -> AccessibilityProvider(target)
            else -> MediaProjectionProvider(context)
        }
}
