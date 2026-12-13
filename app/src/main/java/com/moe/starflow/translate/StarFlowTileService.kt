package com.moe.starflow.translate

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.moe.starflow.R
import com.moe.starflow.manga.MangaFloatingService
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LanguageManager
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.ServiceUtils

/**
 * 系统下拉快捷设置面板开关：一键启停星译悬浮球。
 *
 * - 任一悬浮球（游戏/视频或漫画）正在运行时：显示为激活态，点击直接关闭服务。
 * - 未运行时：显示为未激活态，点击通过独立空 taskAffinity 的 [QuickTileLaunchActivity]
 *   在当前应用上方完成前置校验 / 录屏授权并启动默认模式悬浮球。
 */
class StarFlowTileService : TileService() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LanguageManager.applyLanguage(newBase))
    }

    override fun onTileAdded() {
        super.onTileAdded()
        refreshTileState()
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        val action = {
            if (isAnyBallRunning()) {
                stopRunningBalls()
                refreshTileState()
            } else {
                val prefs = CustomPreference.getInstance(this)
                val targetMode = StarFlowTilePolicy.readPreferredMode(prefs)
                launchViaTrampoline(targetMode)
            }
        }
        if (isLocked) {
            unlockAndRun(action)
        } else {
            action()
        }
    }

    private fun isAnyBallRunning(): Boolean =
        ServiceUtils.isServiceRunning(this, FloatingBallService::class.java) ||
            ServiceUtils.isServiceRunning(this, MangaFloatingService::class.java)

    private fun stopRunningBalls() {
        runCatching {
            if (ServiceUtils.isServiceRunning(this, FloatingBallService::class.java)) {
                stopService(Intent(this, FloatingBallService::class.java))
            }
        }.onFailure { LogCollector.w(TAG, "Failed to stop FloatingBallService from QS tile", it) }
        runCatching {
            if (ServiceUtils.isServiceRunning(this, MangaFloatingService::class.java)) {
                MangaFloatingService.stop(this)
            }
        }.onFailure { LogCollector.w(TAG, "Failed to stop MangaFloatingService from QS tile", it) }
    }

    private fun launchViaTrampoline(mode: FloatingBallMode) {
        val intent = QuickTileLaunchActivity.createIntent(this, mode)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_LAUNCH,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        val prefs = CustomPreference.getInstance(this)
        val presentation = StarFlowTilePolicy.resolvePresentation(
            gameRunning = ServiceUtils.isServiceRunning(this, FloatingBallService::class.java),
            mangaRunning = ServiceUtils.isServiceRunning(this, MangaFloatingService::class.java),
            preferredMode = StarFlowTilePolicy.readPreferredMode(prefs),
        )
        tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_floating_ball)
        tile.label = getString(R.string.qs_tile_floating_ball_label)
        tile.state = if (presentation.isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val modeLabel = when (presentation.displayMode) {
            FloatingBallMode.GAME -> getString(R.string.qs_tile_mode_game_short)
            FloatingBallMode.MANGA -> getString(R.string.qs_tile_mode_manga_short)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = modeLabel
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val stateDesc = if (presentation.isActive) {
                getString(R.string.qs_tile_state_on)
            } else {
                getString(R.string.qs_tile_state_off)
            }
            tile.stateDescription = "$modeLabel · $stateDesc"
        }
        tile.contentDescription = "${tile.label} ($modeLabel)"
        tile.updateTile()
    }

    companion object {
        private const val TAG = "StarFlowTileService"
        private const val REQUEST_CODE_LAUNCH = 4101

        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, StarFlowTileService::class.java),
                )
            }.onFailure {
                LogCollector.w(TAG, "requestListeningState failed", it)
            }
        }
    }
}
