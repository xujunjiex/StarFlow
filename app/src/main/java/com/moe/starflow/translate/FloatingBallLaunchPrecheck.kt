package com.moe.starflow.translate

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.annotation.StringRes
import com.moe.starflow.R
import com.moe.starflow.download.ModelDownloadRepository
import com.moe.starflow.download.ModelKey
import com.moe.starflow.llamacpp.LlamaCppModelStore
import com.moe.starflow.me.ManageActivity
import com.moe.starflow.me.apiconfig.ConfigurationStorage
import com.moe.starflow.me.settings.SettingPageActivity
import com.moe.starflow.translate.screenshot.ScreenShotAccessibilityService
import com.moe.starflow.translate.screenshot.ScreenshotProviderFactory
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import com.moe.starflow.utils.ThemeManager
import com.moe.starflow.utils.TranslationExecutionMode
import com.moe.starflow.utils.UiUtils

/**
 * 悬浮球运行模式（游戏/视频 vs 漫画）。
 */
enum class FloatingBallMode(val serviceType: String) {
    GAME("game"),
    MANGA("manga");

    companion object {
        const val PREF_QUICK_TILE_MODE = "Quick_Tile_Mode"
        const val PREF_MODE_SWITCH_ENABLED = "Ball_Mode_Switch_Enabled"

        fun fromServiceType(value: String?): FloatingBallMode =
            if (value == MANGA.serviceType) MANGA else GAME
    }
}

/**
 * 下拉快捷图块展示态（供 TileService 与单测共用）。
 */
data class TilePresentation(
    val isActive: Boolean,
    val displayMode: FloatingBallMode,
)

object StarFlowTilePolicy {
    fun resolvePresentation(
        gameRunning: Boolean,
        mangaRunning: Boolean,
        preferredMode: FloatingBallMode,
    ): TilePresentation = when {
        gameRunning -> TilePresentation(isActive = true, displayMode = FloatingBallMode.GAME)
        mangaRunning -> TilePresentation(isActive = true, displayMode = FloatingBallMode.MANGA)
        else -> TilePresentation(isActive = false, displayMode = preferredMode)
    }

    fun readPreferredMode(prefs: CustomPreference): FloatingBallMode =
        FloatingBallMode.fromServiceType(
            prefs.getString(FloatingBallMode.PREF_QUICK_TILE_MODE, FloatingBallMode.GAME.serviceType)
        )
}

/**
 * 启动悬浮球前的阻塞原因。
 */
sealed interface PrecheckIssue {
    data object OverlayPermission : PrecheckIssue
    data object NotificationPermission : PrecheckIssue
    data object NllbNotDownloaded : PrecheckIssue
    data object Hymt2Missing : PrecheckIssue
    data class ApiNotConfigured(
        @StringRes val apiNameRes: Int,
        val manageFragmentType: Int,
    ) : PrecheckIssue

    data class CustomApiNotConfigured(
        val manageFragmentType: Int,
    ) : PrecheckIssue

    data object SameLanguageCombination : PrecheckIssue
    data object AccessibilityUnsupportedOnApi : PrecheckIssue
    data object AccessibilityNotEnabled : PrecheckIssue
}

sealed interface PrecheckOutcome {
    data object NeedMediaProjection : PrecheckOutcome
    data object ReadyAccessibility : PrecheckOutcome
    data class Blocked(val issue: PrecheckIssue) : PrecheckOutcome
}

/**
 * 游戏/视频与漫画悬浮球的统一启动前校验与问题提示弹窗。
 * 供首页 [TranslateFragment]、下拉快捷设置 [QuickTileLaunchActivity] 共用，避免重复校验逻辑。
 */
object FloatingBallLaunchPrecheck {

    private const val TAG = "FloatingBallPrecheck"

    fun evaluate(context: Context, prefs: CustomPreference, mode: FloatingBallMode): PrecheckOutcome {
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val isAccessibilityEnabled = isAccessibilityServiceEnabled(context)
        return evaluate(
            context = context,
            prefs = prefs,
            mode = mode,
            canDrawOverlays = Settings.canDrawOverlays(context),
            areNotificationsEnabled = notificationManager.areNotificationsEnabled(),
            isAccessibilityEnabled = isAccessibilityEnabled,
            sdkInt = Build.VERSION.SDK_INT,
        )
    }

    internal fun evaluate(
        context: Context,
        prefs: CustomPreference,
        mode: FloatingBallMode,
        canDrawOverlays: Boolean,
        areNotificationsEnabled: Boolean,
        isAccessibilityEnabled: Boolean,
        sdkInt: Int,
    ): PrecheckOutcome {
        if (!canDrawOverlays) {
            return PrecheckOutcome.Blocked(PrecheckIssue.OverlayPermission)
        }
        if (mode == FloatingBallMode.GAME) {
            if (!areNotificationsEnabled) {
                return PrecheckOutcome.Blocked(PrecheckIssue.NotificationPermission)
            }
            checkTranslateApi(context, prefs)?.let { return PrecheckOutcome.Blocked(it) }
            if (prefs.getString("Source_Language", "ja") == prefs.getString("Target_Language", "zh")) {
                return PrecheckOutcome.Blocked(PrecheckIssue.SameLanguageCombination)
            }
        }
        return when (ScreenshotProviderFactory.method(prefs.getSharedPreferences())) {
            ScreenshotProviderFactory.METHOD_MEDIA_PROJECTION -> PrecheckOutcome.NeedMediaProjection
            ScreenshotProviderFactory.METHOD_ACCESSIBILITY -> when {
                sdkInt < Build.VERSION_CODES.R ->
                    PrecheckOutcome.Blocked(PrecheckIssue.AccessibilityUnsupportedOnApi)
                !isAccessibilityEnabled ->
                    PrecheckOutcome.Blocked(PrecheckIssue.AccessibilityNotEnabled)
                else -> PrecheckOutcome.ReadyAccessibility
            }
            else -> PrecheckOutcome.NeedMediaProjection
        }
    }

    private fun checkTranslateApi(context: Context, prefs: CustomPreference): PrecheckIssue? {
        val imageMode = TranslationExecutionMode.isImage(context)
        if (!imageMode) {
            return when (prefs.getInt("Text_API", Constants.TextApi.BING.id)) {
                Constants.TextApi.AI.id -> {
                    val textAi = prefs.getInt("Text_AI", Constants.TextAI.NLLB.id)
                    if (textAi == Constants.TextAI.NLLB.id) {
                        val downloaded = ModelDownloadRepository.getInstance(context)
                            .isFullyDownloaded(ModelKey.NLLB_GROUP)
                        LogCollector.d(TAG, "NLLB fully downloaded: $downloaded")
                        if (!downloaded) PrecheckIssue.NllbNotDownloaded else null
                    } else if (textAi == Constants.TextAI.HYMT2.id) {
                        LlamaCppModelStore.init(context)
                        val missing = LlamaCppModelStore.active()?.let { LlamaCppModelStore.fileMissing(it) } ?: true
                        if (missing) PrecheckIssue.Hymt2Missing else null
                    } else {
                        null
                    }
                }
                Constants.TextApi.BING.id -> null
                Constants.TextApi.NIUTRANS.id ->
                    requireKey(prefs, "Niutrans_EncryptedKey", R.string.niuapi_name, ManageActivity.TYPE_FRAGMENT_MANAGE_NIU_API)
                Constants.TextApi.OPENAI.id -> {
                    val providerList = ConfigurationStorage.loadAllProviders(prefs)
                    val selectedProvider = prefs.getInt("OpenAI_Selected_Provider", 0)
                    if (providerList.isEmpty() || selectedProvider >= providerList.size) {
                        PrecheckIssue.CustomApiNotConfigured(ManageActivity.TYPE_FRAGMENT_MANAGE_OPENAI_API)
                    } else null
                }
                Constants.TextApi.VOLC.id ->
                    requireKey(prefs, "Volc_ACCOUNT_EncryptedKey", R.string.volcapi_name, ManageActivity.TYPE_FRAGMENT_MANAGE_VOLC_API)
                Constants.TextApi.AZURE.id ->
                    requireKey(prefs, "Azure_EncryptedKey", R.string.azureapi_name, ManageActivity.TYPE_FRAGMENT_MANAGE_AZURE_API)
                Constants.TextApi.DEEPL.id ->
                    requireKey(prefs, "DeepL_Translate_APIKEY_EncryptedKey", R.string.deeplapi_name, ManageActivity.TYPE_FRAGMENT_MANAGE_DEEPL_API)
                Constants.TextApi.BAIDU.id ->
                    requireKey(prefs, "Baidu_Translate_ACCOUNT_EncryptedKey", R.string.baiduapi_name, ManageActivity.TYPE_FRAGMENT_MANAGE_BAIDU_API)
                Constants.TextApi.TENCENT.id ->
                    requireKey(prefs, "Tencent_Cloud_ACCOUNT_EncryptedKey", R.string.tencentapi_name, ManageActivity.TYPE_FRAGMENT_MANAGE_TENCENT_API)
                else -> {
                    val apiList = ConfigurationStorage.loadTextConfigList(prefs)
                    val selectedIndex = prefs.getInt("Custom_Text_API", 0)
                    if (apiList.isEmpty() || selectedIndex >= apiList.size) {
                        PrecheckIssue.CustomApiNotConfigured(ManageActivity.TYPE_FRAGMENT_MANAGE_CUSTOM_TEXT_API)
                    } else null
                }
            }
        }
        return when (prefs.getInt("Pic_API", Constants.PicApi.BAIDU.id)) {
            Constants.PicApi.BAIDU.id ->
                requireKey(prefs, "Baidu_Translate_ACCOUNT_EncryptedKey", R.string.baiduapi_name, ManageActivity.TYPE_FRAGMENT_MANAGE_BAIDU_API)
            Constants.PicApi.TENCENT.id ->
                requireKey(prefs, "Tencent_Cloud_ACCOUNT_EncryptedKey", R.string.tencentapi_name, ManageActivity.TYPE_FRAGMENT_MANAGE_TENCENT_API)
            else -> {
                val apiList = ConfigurationStorage.loadPicConfigList(prefs)
                val selectedIndex = prefs.getInt("Custom_Pic_API", 0)
                if (apiList.isEmpty() || selectedIndex >= apiList.size) {
                    PrecheckIssue.CustomApiNotConfigured(ManageActivity.TYPE_FRAGMENT_MANAGE_CUSTOM_PIC_API)
                } else null
            }
        }
    }

    private fun requireKey(
        prefs: CustomPreference,
        key: String,
        @StringRes apiNameRes: Int,
        manageFragmentType: Int,
    ): PrecheckIssue? =
        if (prefs.getString(key, "") == "") PrecheckIssue.ApiNotConfigured(apiNameRes, manageFragmentType) else null

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val accessibilityManager =
            context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices =
            accessibilityManager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        val expected = ComponentName(context, ScreenShotAccessibilityService::class.java)
        val ret = enabledServices.any { expected == ComponentName.unflattenFromString(it.id) }
        LogCollector.d(TAG, "enabled: ${enabledServices.map { it.id }}, expected: $expected, result: $ret")
        return ret
    }

    /**
     * 展示与首页一致的阻塞引导弹窗（或 Toast）；在所有交互结束后调用 [onFinished]。
     */
    fun showIssueDialog(
        context: Context,
        issue: PrecheckIssue,
        addNewTaskFlag: Boolean = false,
        onFinished: () -> Unit = {},
    ) {
        if (issue is PrecheckIssue.SameLanguageCombination) {
            UiUtils.showToast(context, context.getString(R.string.invalid_combination), isShort = false)
            onFinished()
            return
        }

        fun launch(intent: Intent) {
            if (addNewTaskFlag) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }

        val builder = AlertDialog.Builder(context).setCancelable(false)
        when (issue) {
            PrecheckIssue.OverlayPermission -> {
                builder.setTitle(R.string.not_floating_title)
                    .setMessage(R.string.not_floating_content)
                    .setPositiveButton(R.string.go_to_grant) { _, _ ->
                        launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                        onFinished()
                    }
                    .setNegativeButton(R.string.user_cancel) { _, _ -> onFinished() }
            }
            PrecheckIssue.NotificationPermission -> {
                builder.setTitle(R.string.not_notify_title)
                    .setMessage(R.string.not_notify_content)
                    .setPositiveButton(R.string.go_to_grant) { _, _ ->
                        launch(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        })
                        onFinished()
                    }
                    .setNegativeButton(R.string.user_cancel) { _, _ -> onFinished() }
            }
            PrecheckIssue.NllbNotDownloaded -> {
                builder.setTitle(R.string.nllb_not_download_title)
                    .setMessage(R.string.nllb_not_download_content)
                    .setPositiveButton(R.string.go_to_download) { _, _ ->
                        launch(Intent(context, ManageActivity::class.java).apply {
                            putExtra(ManageActivity.EXTRA_FRAGMENT_TYPE, ManageActivity.TYPE_FRAGMENT_MANAGE_NLLB)
                        })
                        onFinished()
                    }
                    .setNegativeButton(R.string.user_cancel) { _, _ -> onFinished() }
            }
            PrecheckIssue.Hymt2Missing -> {
                builder.setTitle(R.string.llamacpp_no_active_model)
                    .setMessage(R.string.llamacpp_description)
                    .setPositiveButton(R.string.go_to_download) { _, _ ->
                        launch(Intent(context, ManageActivity::class.java).apply {
                            putExtra(ManageActivity.EXTRA_FRAGMENT_TYPE, ManageActivity.TYPE_FRAGMENT_MANAGE_LLAMACPP)
                        })
                        onFinished()
                    }
                    .setNegativeButton(R.string.user_cancel) { _, _ -> onFinished() }
            }
            is PrecheckIssue.ApiNotConfigured -> {
                builder.setTitle(R.string.api_not_config_title)
                    .setMessage(context.getString(R.string.api_not_config_content, context.getString(issue.apiNameRes)))
                    .setPositiveButton(R.string.go_to_config) { _, _ ->
                        launch(Intent(context, ManageActivity::class.java).apply {
                            putExtra(ManageActivity.EXTRA_FRAGMENT_TYPE, issue.manageFragmentType)
                        })
                        onFinished()
                    }
                    .setNegativeButton(R.string.user_cancel) { _, _ -> onFinished() }
            }
            is PrecheckIssue.CustomApiNotConfigured -> {
                builder.setTitle(R.string.api_not_config_title)
                    .setMessage(R.string.custom_api_not_config_content)
                    .setPositiveButton(R.string.go_to_config) { _, _ ->
                        launch(Intent(context, ManageActivity::class.java).apply {
                            putExtra(ManageActivity.EXTRA_FRAGMENT_TYPE, issue.manageFragmentType)
                            putExtra(ManageActivity.EXTRA_CUSTOM_CODE, 0)
                            putExtra(ManageActivity.EXTRA_IS_NEW, true)
                        })
                        onFinished()
                    }
                    .setNegativeButton(R.string.user_cancel) { _, _ -> onFinished() }
            }
            PrecheckIssue.AccessibilityUnsupportedOnApi -> {
                builder.setTitle(R.string.screenshot_accessibility_unsupported_title)
                    .setMessage(R.string.screenshot_accessibility_unsupported_content)
                    .setPositiveButton(R.string.go_to_settings) { _, _ ->
                        launch(Intent(context, SettingPageActivity::class.java).apply {
                            putExtra(SettingPageActivity.EXTRA_FRAGMENT_TYPE, SettingPageActivity.TYPE_FRAGMENT_TRANSLATE_MODE)
                        })
                        onFinished()
                    }
                    .setNegativeButton(R.string.user_cancel) { _, _ -> onFinished() }
            }
            PrecheckIssue.AccessibilityNotEnabled -> {
                builder.setTitle(R.string.not_accessibility_service_title)
                    .setMessage(R.string.not_accessibility_service_content)
                    .setPositiveButton(R.string.go_to_grant) { _, _ ->
                        launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        })
                        onFinished()
                    }
                    .setNegativeButton(R.string.user_cancel) { _, _ -> onFinished() }
            }
            PrecheckIssue.SameLanguageCombination -> Unit
        }
        val dialog = builder.create()
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(ThemeManager.dialogBackgroundRes(context))
    }
}
