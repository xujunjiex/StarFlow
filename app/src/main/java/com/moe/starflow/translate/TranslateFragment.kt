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

package com.moe.starflow.translate
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*

import android.app.ActivityManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import com.moe.starflow.utils.LogCollector
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.moe.starflow.launch.FirstLaunchPage
import com.moe.starflow.manga.MangaFloatingService
import com.moe.starflow.me.about.AboutMe
import com.moe.starflow.utils.UpdateChecker
import com.moe.starflow.R
import com.moe.starflow.databinding.FragmentTranslateBinding
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.NotificationChecker
import com.moe.starflow.utils.NotificationResult
import com.moe.starflow.utils.ServiceUtils
import com.moe.starflow.utils.ThemeManager
import com.moe.starflow.utils.TranslationExecutionMode
import com.moe.starflow.utils.UiUtils
import com.moe.starflow.utils.UpdateResult
import kotlinx.coroutines.launch
import java.io.File

val TAG = "TranslateFragment"

class TranslateFragment : Fragment() {
    private lateinit var binding: FragmentTranslateBinding
    private lateinit var updateChecker: UpdateChecker
    private lateinit var notificationChecker: NotificationChecker
    private lateinit var prefs: CustomPreference
    private lateinit var serviceStopReceiver: BroadcastReceiver
    private lateinit var mangaServiceStopReceiver: BroadcastReceiver
    private var languagePrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    companion object {
        private var updateCheckedThisSession = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 初始化广播接收器
        serviceStopReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == BroadcastAction.ACTION_FLOATING_BALL_SERVICE_STOPPED) {
                    setTitleAndButton(false)
                }
            }
        }

        mangaServiceStopReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == BroadcastAction.ACTION_MANGA_SERVICE_STOPPED) {
                    setMangaButtonState(false)
                }
            }
        }

        // 创建文件夹
        val modelDir = File(requireContext().getExternalFilesDir(null), "models")
        if (!modelDir.exists()) {
            modelDir.mkdirs()
        }

        prefs = CustomPreference.getInstance(requireContext())
        updateChecker = UpdateChecker(requireContext())
        notificationChecker = NotificationChecker()
    }

    override fun onStart() {
        super.onStart()

        LogCollector.d(TAG, "onStart")

        // 注册广播接收器
        LocalBroadcastManager.getInstance(requireContext()).registerReceiver(
            serviceStopReceiver,
            IntentFilter(BroadcastAction.ACTION_FLOATING_BALL_SERVICE_STOPPED)
        )
        LocalBroadcastManager.getInstance(requireContext()).registerReceiver(
            mangaServiceStopReceiver,
            IntentFilter(BroadcastAction.ACTION_MANGA_SERVICE_STOPPED)
        )

        // 监听语言/OCR组/翻译引擎 prefs 变化：实时刷新首页语言标签 + 顶部双行状态栏
        if (languagePrefsListener == null) {
            languagePrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "Source_Language" || key == "Target_Language") {
                    refreshLanguageLabels()
                }
                if (key == "Ocr_Engine_Group" || key == "Text_API" || key == "Text_AI" ||
                    key == TranslationExecutionMode.KEY || key == "Pic_API" || key == "Custom_Pic_API"
                ) {
                    refreshLanguageLabels()
                    refreshEngineStatusBar()
                }
            }
        }
        prefs.getSharedPreferences().registerOnSharedPreferenceChangeListener(languagePrefsListener)

        // 主题按钮图标随上次选择（跟随系统/浅/暗）
        refreshThemeIcon(ThemeManager.currentMode(requireContext()))
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = FragmentTranslateBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 显示版本号
        binding.versionText.text = "v${com.moe.starflow.BuildConfig.VERSION_NAME}"

        if (!updateCheckedThisSession) {
            updateCheckedThisSession = true
            checkForUpdate()
        }
        checkNotification()
        setTitleAndButton(ServiceUtils.isServiceRunning(requireContext(), FloatingBallService::class.java))
        setMangaButtonState(ServiceUtils.isServiceRunning(requireContext(), MangaFloatingService::class.java))

        val helpIntent = Intent(requireContext(), FirstLaunchPage::class.java)
        binding.help.setOnClickListener {
            startActivity(helpIntent)
        }

        binding.notice.setOnClickListener {
            UiUtils.showToast(requireContext(), getString(R.string.getting_notification), isShort = false)
            checkNotification(true)
        }

        binding.startButton.setOnClickListener {
            if (!ServiceUtils.isServiceRunning(requireContext(), FloatingBallService::class.java)) {
                // Stop manga translation if running
                if (ServiceUtils.isServiceRunning(requireContext(), MangaFloatingService::class.java)) {
                    MangaFloatingService.stop(requireContext())
                    setMangaButtonState(false)
                }
                when (val outcome = FloatingBallLaunchPrecheck.evaluate(requireContext(), prefs, FloatingBallMode.GAME)) {
                    PrecheckOutcome.NeedMediaProjection ->
                        ScreenCapturePermissionActivity.start(requireContext(), FloatingBallMode.GAME.serviceType)
                    PrecheckOutcome.ReadyAccessibility -> {
                        if (!TranslationExecutionMode.isImage(requireContext()) &&
                            prefs.getInt("Text_API", Constants.TextApi.BING.id) == Constants.TextApi.AI.id &&
                            prefs.getInt("Text_AI", Constants.TextAI.NLLB.id) == Constants.TextAI.NLLB.id
                        ) {
                            checkRAM()
                        }
                        launchFloatingBallService()
                    }
                    is PrecheckOutcome.Blocked ->
                        FloatingBallLaunchPrecheck.showIssueDialog(requireContext(), outcome.issue)
                }
            } else {
                stopFloatingBallService()
            }
        }

        // 漫画翻译按钮
        binding.mangaButton.setOnClickListener {
            if (!ServiceUtils.isServiceRunning(requireContext(), MangaFloatingService::class.java)) {
                // Stop normal translation if running
                if (ServiceUtils.isServiceRunning(requireContext(), FloatingBallService::class.java)) {
                    stopFloatingBallService()
                }
                when (val outcome = FloatingBallLaunchPrecheck.evaluate(requireContext(), prefs, FloatingBallMode.MANGA)) {
                    PrecheckOutcome.NeedMediaProjection ->
                        ScreenCapturePermissionActivity.start(requireContext(), FloatingBallMode.MANGA.serviceType)
                    PrecheckOutcome.ReadyAccessibility -> {
                        MangaFloatingService.start(requireContext())
                        UiUtils.showToast(requireContext(), getString(R.string.manga_started), isShort = false)
                        setMangaButtonState(true)
                    }
                    is PrecheckOutcome.Blocked ->
                        FloatingBallLaunchPrecheck.showIssueDialog(requireContext(), outcome.issue)
                }
            } else {
                MangaFloatingService.stop(requireContext())
                UiUtils.showToast(requireContext(), getString(R.string.manga_stopped), isShort = false)
                setMangaButtonState(false)
            }
        }

        refreshLanguageLabels()
        refreshEngineStatusBar()

        binding.oriLanguage.setOnClickListener {
            showLanguageListDialog(1)
        }

        binding.tarLanguage.setOnClickListener {
            showLanguageListDialog(2)
        }

        // 全局主题三态切换（跟随系统/浅色/暗色）：主页右上角按钮
        binding.themeBtn.setOnClickListener {
            val mode = ThemeManager.cycle(requireContext())
            refreshThemeIcon(mode)
            UiUtils.showToast(requireContext(), themeLabel(mode), isShort = true)
        }
    }

    /** 主题三态按钮图标 + 无障碍描述（跟随系统/浅/暗）。 */
    private fun refreshThemeIcon(mode: String) {
        val res = when (mode) {
            ThemeManager.MODE_LIGHT -> R.drawable.ic_theme_light
            ThemeManager.MODE_DARK -> R.drawable.ic_theme_dark
            else -> R.drawable.ic_theme_auto
        }
        binding.themeBtn.setImageResource(res)
        binding.themeBtn.contentDescription = themeLabel(mode)
    }

    private fun themeLabel(mode: String): String = when (mode) {
        ThemeManager.MODE_LIGHT -> getString(R.string.theme_light)
        ThemeManager.MODE_DARK -> getString(R.string.theme_dark)
        else -> getString(R.string.theme_follow_system)
    }

    /**
     * 刷新首页源/目标语言标签。从 prefs 读取当前值。
     * 调用时机：onViewCreated 初始化、首页手动选择语言、prefs 变化（悬浮窗内切换语言）时。
     */
    private fun refreshLanguageLabels() {
        val imageMode = TranslationExecutionMode.isImage(requireContext())
        if (!imageMode && prefs.getInt("Text_API", Constants.TextApi.BING.id) == Constants.TextApi.CUSTOM_TEXT.id) {
            binding.SourceLanguageName.text =
                CustomLocale.getInstance(prefs.getString("Source_Language", "ja")).getDisplayName()
            binding.TargetLanguageName.text = getString(R.string.custom_api_select_language)
        } else if (imageMode && prefs.getInt("Pic_API", Constants.PicApi.BAIDU.id) == Constants.PicApi.CUSTOM_PIC.id) {
            binding.SourceLanguageName.text = getString(R.string.custom_api_select_language)
            binding.TargetLanguageName.text = getString(R.string.custom_api_select_language)
        } else {
            binding.SourceLanguageName.text =
                CustomLocale.getInstance(prefs.getString("Source_Language", "ja")).getDisplayName()
            binding.TargetLanguageName.text =
                CustomLocale.getInstance(prefs.getString("Target_Language", "zh")).getDisplayName()
        }
    }

    /**
     * 刷新首页 top_bar 双行状态栏：上=OCR 模型，下=翻译模型（位于通知/问号图标之间）。
     * 调用时机：onViewCreated 初始化、OCR组/翻译引擎 prefs 变化。
     */
    private fun refreshEngineStatusBar() {
        if (TranslationExecutionMode.isImage(requireContext())) {
            binding.selectedAPI.text = getString(
                R.string.engine_status_image,
                com.moe.starflow.translate.ImageTranslatorFactory.label(requireContext(), prefs),
            )
            binding.engineSubtitle.text = getString(
                R.string.engine_status_text_unaffected,
                getCurrentTranslatorName(),
            )
            return
        }
        val group = com.moe.starflow.utils.OcrEngineManager.getOcrEngineGroup(prefs.getSharedPreferences())
        binding.selectedAPI.text = getString(R.string.engine_status_ocr, getString(group.labelRes))
        binding.engineSubtitle.text = getString(R.string.engine_status_translator, getCurrentTranslatorName())
    }

    /** 当前翻译模型名（NLLB/Hy-MT2/各 API），统一走 TranslatorNames。 */
    private fun getCurrentTranslatorName(): String =
        com.moe.starflow.translate.TranslatorNames.of(requireContext(), prefs)

    private fun checkForUpdate() {
        viewLifecycleOwner.lifecycleScope.launch {
            when (val result = updateChecker.checkForUpdate()) {
                is UpdateResult.UpdateAvailable -> {
                    LogCollector.d(TAG, "Update available: ${result.versionName}")
                    if (prefs.getLong("Ignore_Version", 0) != result.versionCode) showUpdateDialog(
                        result
                    )
                }

                is UpdateResult.NoUpdate -> {
                    LogCollector.d(TAG, "Already latest version")
                }

                is UpdateResult.Error -> {
                    LogCollector.e(TAG, "Update check failed (network error)")
                }
            }
        }
    }

    private fun checkNotification(userGet: Boolean = false) {
        viewLifecycleOwner.lifecycleScope.launch {
            when (val result = notificationChecker.checkNotification()) {
                is NotificationResult.NotificationAvailable -> {
                    val readNotice = prefs.getLong("Read_Notice", 0)
                    LogCollector.d(TAG, "Notification available: code=${result.notificationCode}, readNotice=$readNotice, userGet=$userGet")
                    if (readNotice != result.notificationCode || userGet) {
                        showNotificationDialog(result)
                    } else {
                        LogCollector.d(TAG, "Notification already read, skip")
                    }
                }

                is NotificationResult.Error -> {
                    LogCollector.e(TAG, "Notification check failed")
                    if (userGet) UiUtils.showToast(requireContext(), getString(R.string.get_notification_error), isShort = false)
                }
            }
        }
    }

    private fun setTitleAndButton(isRunning: Boolean) {
        // selectedAPI/engineSubtitle 双行状态栏（OCR 模型/翻译模型）由 refreshEngineStatusBar() 统一管理，
        // 服务启停广播不覆盖（否则双行会被欢迎文案冲掉）
        refreshEngineStatusBar()
        if (!isRunning) {
            binding.startButton.text = getString(R.string.start_ball)
            binding.startButton.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(requireContext(), R.color.primary))
        } else {
            binding.startButton.text = getString(R.string.stop_ball)
            binding.startButton.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(requireContext(), R.color.red))
        }
    }

    private fun setMangaButtonState(isRunning: Boolean) {
        if (isRunning) {
            binding.mangaButton.text = getString(R.string.manga_button_stop)
            binding.mangaButton.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(requireContext(), R.color.red))
        } else {
            binding.mangaButton.text = getString(R.string.manga_button)
            binding.mangaButton.backgroundTintList =
                ColorStateList.valueOf(Color.parseColor("#6200EE"))
        }
    }

    private fun checkRAM() {
        val activityManager =
            requireContext().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)

        val totalMemoryGB = memoryInfo.totalMem / (1024 * 1024 * 1024.0)

        if (totalMemoryGB < 6) {
            val dialog = AlertDialog.Builder(requireContext())
                .setTitle(R.string.small_ram_title)
                .setMessage(R.string.small_ram_content)
                .setCancelable(false)
                .setPositiveButton(R.string.user_known, null)
                .create()
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
        }
    }

    private fun showUpdateDialog(update: UpdateResult.UpdateAvailable) {
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.find_new_version)
            .setMessage(
                getString(R.string.version_name) + update.versionName + "\n${update.versionDescription}\n" + getString(
                    R.string.update_prompt
                )
            )
            .setCancelable(false)
            .setNeutralButton(R.string.ignore_update) { _, _ ->
                prefs.setLong("Ignore_Version", update.versionCode)
            }
            .setPositiveButton(R.string.go_to_update) { _, _ ->
                prefs.setBoolean(AboutMe.ARG_AUTO_CHECK_UPDATE, true)
                requireActivity().findViewById<com.google.android.material.bottomnavigation.BottomNavigationView>(R.id.bottomNavigation).selectedItemId = R.id.me_fragment
            }
            .setNegativeButton(R.string.not_update, null)
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
        dialog.window?.let { win ->
            val dm = resources.displayMetrics
            val maxW = (dm.widthPixels * 0.90).toInt()
            val maxH = (dm.heightPixels * 0.70).toInt()
            win.setLayout(maxW, maxH)
        }
    }

    private fun showNotificationDialog(notification: NotificationResult.NotificationAvailable) {
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(notification.notificationName)
            .setMessage(android.text.Html.fromHtml(notification.notificationContent, android.text.Html.FROM_HTML_MODE_LEGACY))
            .setCancelable(false)
            .setPositiveButton(R.string.user_known) { _, _ ->
                prefs.setLong("Read_Notice", notification.notificationCode)
            }
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
        dialog.window?.let { win ->
            val dm = resources.displayMetrics
            val maxW = (dm.widthPixels * 0.90).toInt()
            // 高度用 WRAP_CONTENT 让公告内容少时自适应、内容多时由 setMessage 内置 ScrollView 自动滚动，
            // 避免固定 maxH 导致短内容时底部大片空白（CLAUDE.md 「弹窗高度」踩坑）
            val desiredH = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            win.setLayout(maxW, desiredH)
        }
    }

    private fun showLanguageListDialog(type: Int) {
        val imageMode = TranslationExecutionMode.isImage(requireContext())
        val customTextSelection =
            !imageMode && type == 2 && prefs.getInt("Text_API", Constants.TextApi.BING.id) == Constants.TextApi.CUSTOM_TEXT.id
        val customPicSelection =
            imageMode && prefs.getInt("Pic_API", Constants.PicApi.BAIDU.id) == Constants.PicApi.CUSTOM_PIC.id
        if (customTextSelection || customPicSelection) {
            val dialog = AlertDialog.Builder(requireContext())
                .setTitle(R.string.custom_api_select_language_title)
                .setMessage(R.string.custom_api_select_language_content)
                .setCancelable(false)
                .setPositiveButton(R.string.user_known, null)
                .create()
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
        } else {
            // 源语言(type=1)：文本模式按 OCR 组排序置灰；图片模式按图片接口语言表，不置灰。
            // 目标语言(type=2)：文本模式按翻译模型过滤；图片模式只受图片接口语言表限制。
            val ocrGroup = if (type == 1 && !imageMode) {
                com.moe.starflow.utils.OcrEngineManager.getGameVideoOcrEngineGroup(prefs.getSharedPreferences())
            } else null
            val locales = TranslateTools.getLanguagesList(
                requireContext(), type, ocrGroup, forImage = imageMode,
            ) ?: return
            LogCollector.d(TAG, locales.toString())
            val disabledTargets = if (type == 2 && !imageMode) {
                TranslateTools.getDisabledTargetLangs(prefs)
            } else {
                emptySet()
            }
            // 只有「预制 Hy-MT2」才套官方 38 种目标语言白名单；用户导入的任意 GGUF 不限制（模型能力未知，交给用户）
            val isLlamaCppEngine = !imageMode &&
                prefs.getInt("Text_API", Constants.TextApi.BING.id) == Constants.TextApi.AI.id &&
                prefs.getInt("Text_AI", Constants.TextAI.NLLB.id) == Constants.TextAI.HYMT2.id
            val isHyMt2 = if (isLlamaCppEngine) {
                com.moe.starflow.llamacpp.LlamaCppModelStore.init(requireContext())
                com.moe.starflow.llamacpp.LlamaCppModelStore.isHyMt2Active()
            } else false
            val enabled = when (type) {
                1 -> if (imageMode) null else locales.map { ocrGroup!!.sourceLangs.contains(it.getOriCode()) }
                2 -> if (imageMode) {
                    null
                } else if (isHyMt2) {
                    locales.map { it.getOriCode() in com.moe.starflow.llamacpp.LlamaCppLanguages.hyMt2SupportedCodes }
                } else {
                    locales.map { it.getOriCode() !in disabledTargets }
                }
                else -> null
            }
            LanguageSelectionDialog(
                requireContext(),
                type,
                locales,
                onLanguageSelected = { selectedLocale ->
                    if (type == 1) {
                        LogCollector.d(TAG, "Source_Language：" + selectedLocale.getOriCode())
                        prefs.setString("Source_Language", selectedLocale.getOriCode())
                        binding.SourceLanguageName.text =
                            CustomLocale.getInstance(prefs.getString("Source_Language", "ja"))
                                .getDisplayName()
                    } else {
                        LogCollector.d(TAG, "Target_Language：" + selectedLocale.getOriCode())
                        prefs.setString("Target_Language", selectedLocale.getOriCode())
                        binding.TargetLanguageName.text =
                            CustomLocale.getInstance(prefs.getString("Target_Language", "zh"))
                                .getDisplayName()
                    }
                },
                enabled = enabled,
                onDisabledClick = when (type) {
                    1 -> { locale ->
                        if (imageMode) {
                            AlertDialog.Builder(requireContext())
                                .setMessage(getString(R.string.toast_lang_not_supported))
                                .setPositiveButton(R.string.user_known, null)
                                .create().also { it.window?.setBackgroundDrawableResource(R.drawable.dialog_background) }.show()
                        } else {
                            val supportedNames = com.moe.starflow.manga.config.OcrEngineGroup.entries
                                .map { com.moe.starflow.utils.OcrEngineManager.gameVideoGroup(it) }
                                .distinct()
                                .filter { it.sourceLangs.contains(locale.getOriCode()) }
                                .joinToString(" / ") { getString(it.labelRes) }
                            val msg = if (supportedNames.isEmpty()) {
                                "该语言当前 OCR 模型不支持"
                            } else {
                                "该语言当前 OCR 模型不支持，请使用 $supportedNames"
                            }
                            AlertDialog.Builder(requireContext())
                                .setMessage(msg)
                                .setPositiveButton(R.string.user_known, null)
                                .create().also { it.window?.setBackgroundDrawableResource(R.drawable.dialog_background) }.show()
                        }
                    }
                    2 -> { _ ->
                        AlertDialog.Builder(requireContext())
                            .setMessage(getString(R.string.toast_lang_not_supported))
                            .setPositiveButton(R.string.user_known, null)
                            .create().also { it.window?.setBackgroundDrawableResource(R.drawable.dialog_background) }.show()
                    }
                    else -> null
                }
            ).show()
        }
    }

    override fun onPause() {
        super.onPause()
    }

    override fun onStop() {
        super.onStop()

        LogCollector.d(TAG, "onStop")

        // 注销广播接收器
        LocalBroadcastManager.getInstance(requireContext())
            .unregisterReceiver(serviceStopReceiver)
        LocalBroadcastManager.getInstance(requireContext())
            .unregisterReceiver(mangaServiceStopReceiver)

        // 注销语言 prefs 监听（onStart 注册，onStop 注销，与 binding 生命周期对齐）
        languagePrefsListener?.let { prefs.getSharedPreferences().unregisterOnSharedPreferenceChangeListener(it) }
    }

    override fun onResume() {
        super.onResume()

        LogCollector.d(TAG, "onResume")

        // 刷新语言标签：后台期间（onStop 未监听时）悬浮窗切换语言后回到首页，prefs 变化事件已错过
        refreshLanguageLabels()
        setTitleAndButton(ServiceUtils.isServiceRunning(requireContext(), FloatingBallService::class.java))
        setMangaButtonState(ServiceUtils.isServiceRunning(requireContext(), MangaFloatingService::class.java))
    }

    // 实际启动服务的方法
    private fun launchFloatingBallService() {
        try {
            // 检查服务是否已经在运行
            if (!ServiceUtils.isServiceRunning(requireContext(), FloatingBallService::class.java)) {
                val serviceIntent = Intent(requireContext(), FloatingBallService::class.java)
                requireContext().startService(serviceIntent)
                UiUtils.showToast(requireContext(), getString(R.string.startup_success), isShort = true)
                setTitleAndButton(true)
            } else {
                setTitleAndButton(true)
                UiUtils.showToast(requireContext(), getString(R.string.toast_already_running), isShort = false)
            }
        } catch (e: Exception) {
            UiUtils.showToast(requireContext(), getString(R.string.startup_failure, e.toString()), isShort = false)
        }
    }

    private fun stopFloatingBallService() {
        try {
            // 检查服务是否已经停止
            if (ServiceUtils.isServiceRunning(requireContext(), FloatingBallService::class.java)) {
                val intent = Intent(requireContext(), FloatingBallService::class.java)
                requireContext().stopService(intent)
                UiUtils.showToast(requireContext(), getString(R.string.stop_success), isShort = true)
                setTitleAndButton(false)
            } else {
                setTitleAndButton(false)
                UiUtils.showToast(requireContext(), getString(R.string.toast_already_stopped), isShort = false)
            }
        } catch (e: Exception) {
            UiUtils.showToast(requireContext(), getString(R.string.stop_failed, e.toString()), isShort = false)
        }
    }
}
