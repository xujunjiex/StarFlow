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

package com.moe.starflow.translate.widget

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.moe.starflow.R
import com.moe.starflow.translate.CustomLocale
import com.moe.starflow.translate.FloatingLanguageCatalog
import com.moe.starflow.translate.FloatingLanguageCatalog.FloatingMode
import com.moe.starflow.translate.FloatingLanguageCatalog.PickerSpec
import com.moe.starflow.translate.FloatingLanguageCatalog.SwapOutcome
import com.moe.starflow.translate.LanguageSelectionDialog
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.DisplaySize
import com.moe.starflow.utils.FontSync
import com.moe.starflow.utils.ThemeManager
import com.moe.starflow.utils.TranslationExecutionMode

/**
 * 悬浮菜单内嵌「源语言 ⇄ 目标语言」条的控制器。
 *
 * 生命周期归父菜单：父菜单 dismiss / 主题重建时必须调用 [dismissSubDialog]，否则
 * 语言选择器或提示框会以 overlay 窗口残留并触发 WindowLeaked。
 */
class FloatingLanguageMenuController(
    private val service: Context,
    private val mode: FloatingMode,
    rootView: View,
    private val prefs: CustomPreference,
    private val isAutoTranslating: () -> Boolean,
    private val onToast: (String) -> Unit,
    private val onLanguageChanged: () -> Unit,
) {
    private val dlgCtx: Context = ThemeManager.dialogContext(service)

    private val sourceBlock: View? = rootView.findViewById(R.id.floating_lang_source_block)
    private val sourceValue: TextView? = rootView.findViewById(R.id.floating_lang_source_value)
    private val targetBlock: View? = rootView.findViewById(R.id.floating_lang_target_block)
    private val targetValue: TextView? = rootView.findViewById(R.id.floating_lang_target_value)
    private val swapButton: View? = rootView.findViewById(R.id.floating_lang_swap)

    private var activePickerDialog: AlertDialog? = null
    private var activeHintDialog: AlertDialog? = null

    init {
        sourceBlock?.setOnClickListener { onSourceClicked() }
        targetBlock?.setOnClickListener { onTargetClicked() }
        swapButton?.setOnClickListener { onSwapClicked() }
        refresh()
    }

    /** 语言或执行模式变化后刷新三段条文案与置灰。 */
    fun refresh() {
        val source = prefs.getString("Source_Language", "ja")
        val target = prefs.getString("Target_Language", "zh")
        sourceValue?.text = displayName(source)
        targetValue?.text = displayName(target)

        val auto = isAutoTranslating()
        val ocrOnly = TranslationExecutionMode.isOcrOnly(service)
        sourceBlock?.alpha = if (auto) DIM_ALPHA else 1f
        targetBlock?.alpha = if (auto || ocrOnly) DIM_ALPHA else 1f
        swapButton?.alpha = if (auto || ocrOnly) DIM_ALPHA else 1f
    }

    /** 父菜单 dismiss / 主题重建 / 服务销毁时调用；可安全重复调用。 */
    fun dismissSubDialog() {
        activeHintDialog?.dismiss()
        activeHintDialog = null
        activePickerDialog?.dismiss()
        activePickerDialog = null
    }

    private fun onSourceClicked() {
        if (blockAutoSwitch()) return
        showPicker(type = 1)
    }

    private fun onTargetClicked() {
        if (blockAutoSwitch()) return
        if (TranslationExecutionMode.isOcrOnly(service)) {
            onToast(dlgCtx.getString(R.string.floating_lang_ocr_only_target))
            return
        }
        showPicker(type = 2)
    }

    private fun onSwapClicked() {
        if (blockAutoSwitch()) return
        if (TranslationExecutionMode.isOcrOnly(service)) {
            onToast(dlgCtx.getString(R.string.floating_lang_swap_blocked_ocr))
            return
        }
        val source = prefs.getString("Source_Language", "ja")
        val target = prefs.getString("Target_Language", "zh")
        when (val outcome = FloatingLanguageCatalog.validateSwap(dlgCtx, prefs, mode, source, target)) {
            is SwapOutcome.Swapped -> {
                // 单次 edit 原子写回两键，避免双写触发两次偏好事件与中间态。
                prefs.getSharedPreferences().edit()
                    .putString("Source_Language", outcome.newSource)
                    .putString("Target_Language", outcome.newTarget)
                    .apply()
                refresh()
                onToast(
                    dlgCtx.getString(
                        R.string.floating_lang_swapped,
                        displayName(outcome.newSource),
                        displayName(outcome.newTarget),
                    )
                )
                onLanguageChanged()
            }
            is SwapOutcome.Blocked -> {
                if (outcome.messageRes == R.string.floating_lang_custom_api_blocked) {
                    showCustomApiHint()
                } else {
                    onToast(blockedText(outcome))
                }
            }
            SwapOutcome.NoOp -> Unit
        }
    }

    private fun blockAutoSwitch(): Boolean {
        if (!isAutoTranslating()) return false
        onToast(dlgCtx.getString(R.string.auto_translate_no_switch))
        return true
    }

    private fun showPicker(type: Int) {
        when (val spec = FloatingLanguageCatalog.resolvePicker(dlgCtx, prefs, mode, type)) {
            is PickerSpec.Available -> {
                dismissSubDialog()
                // 不用 Service 的 configuration.orientation（可能冻结在进程初始方向），按实测显示几何判断。
                val landscape = DisplaySize.geometry(service).let { it.width > it.height }
                val dialog = LanguageSelectionDialog(
                    context = dlgCtx,
                    type = type,
                    locales = spec.locales,
                    enabled = spec.enabled,
                    onDisabledClick = { locale -> showDisabledHint(type, locale) },
                    overlayWindow = true,
                    maxVisibleRows = if (landscape) {
                        MAX_VISIBLE_ROWS_LANDSCAPE
                    } else {
                        MAX_VISIBLE_ROWS_PORTRAIT
                    },
                    onLanguageSelected = { locale -> applySelection(type, locale.getOriCode()) },
                ).show()
                dialog.window?.setBackgroundDrawableResource(ThemeManager.dialogBackgroundRes(dlgCtx))
                trackPicker(dialog)
            }
            PickerSpec.BlockedCustomApi -> showCustomApiHint()
            PickerSpec.BlockedOcrOnly ->
                onToast(dlgCtx.getString(R.string.floating_lang_ocr_only_target))
            PickerSpec.Empty ->
                onToast(dlgCtx.getString(R.string.no_available_ocr_model))
        }
    }

    private fun showDisabledHint(type: Int, locale: CustomLocale) {
        val code = locale.getOriCode()
        if (type == 1) {
            showHintDialog(
                titleRes = R.string.select_source_language,
                message = FloatingLanguageCatalog.unsupportedSourceHint(dlgCtx, mode, code),
            )
        } else {
            showHintDialog(
                titleRes = R.string.select_target_language,
                message = dlgCtx.getString(R.string.toast_lang_not_supported),
            )
        }
    }

    private fun showCustomApiHint() {
        showHintDialog(
            titleRes = R.string.custom_api_select_language_title,
            message = dlgCtx.getString(R.string.custom_api_select_language_content),
        )
    }

    /** Service 内提示框：overlay 窗口 + 主题背景 + 字体同步（不关闭已打开的语言选择弹窗）。 */
    private fun showHintDialog(titleRes: Int, message: String) {
        val dialog = AlertDialog.Builder(dlgCtx)
            .setTitle(titleRes)
            .setMessage(message)
            .setPositiveButton(R.string.user_known, null)
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(ThemeManager.dialogBackgroundRes(dlgCtx))
        dialog.window?.decorView?.let { FontSync.applyToTree(it) }
        trackHint(dialog)
    }

    private fun trackPicker(dialog: AlertDialog) {
        dismissSubDialog()
        activePickerDialog = dialog
        dialog.setOnDismissListener {
            if (activePickerDialog === dialog) activePickerDialog = null
        }
    }

    private fun trackHint(dialog: AlertDialog) {
        activeHintDialog?.dismiss()
        activeHintDialog = dialog
        dialog.setOnDismissListener {
            if (activeHintDialog === dialog) activeHintDialog = null
        }
    }

    private fun applySelection(type: Int, code: String) {
        prefs.getSharedPreferences().edit()
            .apply {
                if (type == 1) putString("Source_Language", code) else putString("Target_Language", code)
            }
            .apply()
        refresh()
        onToast(
            dlgCtx.getString(
                R.string.floating_lang_swapped,
                displayName(prefs.getString("Source_Language", "ja")),
                displayName(prefs.getString("Target_Language", "zh")),
            )
        )
        onLanguageChanged()
    }

    private fun blockedText(outcome: SwapOutcome.Blocked): String =
        outcome.formatArg?.let { dlgCtx.getString(outcome.messageRes, it) }
            ?: dlgCtx.getString(outcome.messageRes)

    private fun displayName(code: String): String =
        CustomLocale.getInstance(code).getDisplayName(dlgCtx)

    private companion object {
        const val DIM_ALPHA = 0.45f
        const val MAX_VISIBLE_ROWS_PORTRAIT = 10
        const val MAX_VISIBLE_ROWS_LANDSCAPE = 5
    }
}
