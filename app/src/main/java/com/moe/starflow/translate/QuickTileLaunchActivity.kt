package com.moe.starflow.translate

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.moe.starflow.R
import com.moe.starflow.manga.MangaFloatingService
import com.moe.starflow.translate.screenshot.MediaProjectionIntentHolder
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LanguageManager
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.ServiceUtils
import com.moe.starflow.utils.ThemeManager
import com.moe.starflow.utils.UiUtils

/**
 * 透明且独立空 taskAffinity 的悬浮球快速启动/切换过渡页。
 *
 * 服务于两个入口：
 * 1. 系统下拉快捷开关 [StarFlowTileService]
 * 2. 两个悬浮窗菜单内的互相切换动作
 *
 * 通过在前台完成权限/引擎校验与录屏授权，避免把 MainActivity 拉到前台遮挡用户当前界面，
 * 同时绕开 Android 8+ 后台启动服务限制；仅在真正准备启动目标服务时停止对侧旧服务。
 */
class QuickTileLaunchActivity : Activity() {

    private var targetMode: FloatingBallMode = FloatingBallMode.GAME

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LanguageManager.applyLanguage(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetMode = FloatingBallMode.fromServiceType(intent.getStringExtra(EXTRA_TARGET_MODE))
        val prefs = CustomPreference.getInstance(this)

        when (val outcome = FloatingBallLaunchPrecheck.evaluate(this, prefs, targetMode)) {
            is PrecheckOutcome.Blocked -> {
                val dialogCtx = ThemeManager.dialogContext(this)
                FloatingBallLaunchPrecheck.showIssueDialog(
                    context = dialogCtx,
                    issue = outcome.issue,
                    addNewTaskFlag = true,
                    onFinished = { finish() },
                )
            }
            PrecheckOutcome.ReadyAccessibility -> {
                startTargetService(targetMode)
                finish()
            }
            PrecheckOutcome.NeedMediaProjection -> {
                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                @Suppress("DEPRECATION")
                val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                } else {
                    mgr.createScreenCaptureIntent()
                }
                @Suppress("DEPRECATION")
                startActivityForResult(captureIntent, REQUEST_MEDIA_PROJECTION)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                MediaProjectionIntentHolder.set(data)
                startTargetService(targetMode)
            } else {
                LogCollector.w(TAG, "MediaProjection permission denied for quick launch: $targetMode")
                UiUtils.showToast(this, getString(R.string.toast_need_capture_permission), isShort = true)
                val action = when (targetMode) {
                    FloatingBallMode.GAME -> BroadcastAction.ACTION_FLOATING_BALL_SERVICE_STOPPED
                    FloatingBallMode.MANGA -> BroadcastAction.ACTION_MANGA_SERVICE_STOPPED
                }
                LocalBroadcastManager.getInstance(this).sendBroadcast(Intent(action))
            }
            finish()
        }
    }

    private fun startTargetService(mode: FloatingBallMode) {
        when (mode) {
            FloatingBallMode.GAME -> {
                if (ServiceUtils.isServiceRunning(this, MangaFloatingService::class.java)) {
                    MangaFloatingService.stop(this)
                }
                if (!ServiceUtils.isServiceRunning(this, FloatingBallService::class.java)) {
                    startService(Intent(this, FloatingBallService::class.java))
                    UiUtils.showToast(this, getString(R.string.toast_game_started), isShort = true)
                } else {
                    startService(Intent(this, FloatingBallService::class.java).apply {
                        putExtra("PERMISSION_RESULT", true)
                    })
                }
            }
            FloatingBallMode.MANGA -> {
                if (ServiceUtils.isServiceRunning(this, FloatingBallService::class.java)) {
                    stopService(Intent(this, FloatingBallService::class.java))
                }
                if (!ServiceUtils.isServiceRunning(this, MangaFloatingService::class.java)) {
                    MangaFloatingService.start(this)
                    UiUtils.showToast(this, getString(R.string.manga_started), isShort = true)
                } else {
                    startService(Intent(this, MangaFloatingService::class.java).apply {
                        putExtra("PERMISSION_RESULT", true)
                    })
                }
            }
        }
        StarFlowTileService.requestRefresh(this)
    }

    companion object {
        private const val TAG = "QuickTileLaunch"
        private const val REQUEST_MEDIA_PROJECTION = 223
        const val EXTRA_TARGET_MODE = "target_mode"

        fun createIntent(context: Context, mode: FloatingBallMode): Intent =
            Intent(context, QuickTileLaunchActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(EXTRA_TARGET_MODE, mode.serviceType)
            }

        fun launch(context: Context, mode: FloatingBallMode) {
            context.startActivity(createIntent(context, mode))
        }
    }
}
