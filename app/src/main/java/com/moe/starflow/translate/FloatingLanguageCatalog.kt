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

import android.content.Context
import com.moe.starflow.R
import com.moe.starflow.llamacpp.LlamaCppLanguages
import com.moe.starflow.llamacpp.LlamaCppModelStore
import com.moe.starflow.manga.config.OcrEngineGroup
import com.moe.starflow.utils.Constants
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.OcrEngineManager
import com.moe.starflow.utils.TranslationExecutionMode

/**
 * 悬浮窗「源语言 ⇄ 目标语言」条的无状态语言能力目录。
 *
 * 语言表、置灰规则、互换可行性全部收敛在这里，游戏与漫画只传 [FloatingMode]。
 * 无状态：每次点击现读 prefs 与执行模式，避免长命 Service 缓存过期语言表。
 */
object FloatingLanguageCatalog {

    enum class FloatingMode { GAME, MANGA }

    sealed interface PickerSpec {
        data class Available(
            val locales: List<CustomLocale>,
            /** null = 图片直传模式，语言只由图片接口决定，不置灰。 */
            val enabled: List<Boolean>?,
            /** 文本模式源语言使用；图片模式与文本目标语言为 null。 */
            val ocrGroup: OcrEngineGroup?,
            val imageMode: Boolean,
        ) : PickerSpec

        /** 自定义文本/图片接口由 API 配置决定语言，禁止 App 选择。 */
        data object BlockedCustomApi : PickerSpec

        /** 仅 OCR 模式没有目标语言。 */
        data object BlockedOcrOnly : PickerSpec

        /** 当前接口没有语言表。 */
        data object Empty : PickerSpec
    }

    sealed interface SwapOutcome {
        data class Swapped(val newSource: String, val newTarget: String) : SwapOutcome
        data class Blocked(val messageRes: Int, val formatArg: String? = null) : SwapOutcome
        data object NoOp : SwapOutcome
    }

    /**
     * 按当前执行模式解析语言选择器。
     *
     * - 文本源语言：游戏走 gameVideo 组，漫画走当前 OCR 组；`enabled` 按组 `sourceLangs` 置灰。
     * - 文本目标语言：仅 OCR / 自定义文本接口直接拒绝；否则按 Hy-MT2 白名单或禁用集合置灰。
     * - 图片直传：自定义图片接口拒绝；其余接口 `enabled = null`。
     */
    fun resolvePicker(
        context: Context,
        prefs: CustomPreference,
        mode: FloatingMode,
        type: Int,
    ): PickerSpec {
        if (TranslationExecutionMode.isImage(context)) {
            if (prefs.getInt("Pic_API", Constants.PicApi.BAIDU.id) == Constants.PicApi.CUSTOM_PIC.id) {
                return PickerSpec.BlockedCustomApi
            }
            val locales = TranslateTools.getLanguagesList(context, type, forImage = true)
                ?.takeIf { it.isNotEmpty() }
                ?: return PickerSpec.Empty
            return PickerSpec.Available(locales, enabled = null, ocrGroup = null, imageMode = true)
        }

        if (type == 2 && TranslationExecutionMode.isOcrOnly(context)) {
            return PickerSpec.BlockedOcrOnly
        }

        if (type == 2 && prefs.getInt("Text_API", Constants.TextApi.BING.id) == Constants.TextApi.CUSTOM_TEXT.id) {
            return PickerSpec.BlockedCustomApi
        }

        if (type == 1) {
            val group = sourceOcrGroup(prefs, mode)
            val locales = TranslateTools.getLanguagesList(context, 1, group, forImage = false)
                ?.takeIf { it.isNotEmpty() }
                ?: return PickerSpec.Empty
            return PickerSpec.Available(
                locales = locales,
                enabled = locales.map { it.getOriCode() in group.sourceLangs },
                ocrGroup = group,
                imageMode = false,
            )
        }

        val locales = TranslateTools.getLanguagesList(context, type, forImage = false)
            ?.takeIf { it.isNotEmpty() }
            ?: return PickerSpec.Empty
        val hyMt2 = LlamaCppModelStore.isHyMt2ActiveFromPrefs(prefs)
        val disabledTargets = TranslateTools.getDisabledTargetLangs(prefs)
        val enabled = locales.map { locale ->
            if (hyMt2) {
                locale.getOriCode() in LlamaCppLanguages.hyMt2SupportedCodes
            } else {
                locale.getOriCode() !in disabledTargets
            }
        }
        return PickerSpec.Available(locales, enabled, ocrGroup = null, imageMode = false)
    }

    /**
     * 校验把当前语向互换是否可行：新源 = 当前目标，新目标 = 当前源。
     *
     * 图片模式要求两侧都在图片接口对应语言表；文本模式要求新源被当前 OCR 组支持，
     * 新目标在当前翻译模型的目标语言表中且未被禁用。
     */
    fun validateSwap(
        context: Context,
        prefs: CustomPreference,
        mode: FloatingMode,
        currentSrc: String,
        currentTgt: String,
    ): SwapOutcome {
        if (currentSrc == currentTgt) return SwapOutcome.NoOp
        if (TranslationExecutionMode.isOcrOnly(context)) {
            return SwapOutcome.Blocked(R.string.floating_lang_swap_blocked_ocr)
        }

        val imageMode = TranslationExecutionMode.isImage(context)
        if (imageMode) {
            if (prefs.getInt("Pic_API", Constants.PicApi.BAIDU.id) == Constants.PicApi.CUSTOM_PIC.id) {
                return SwapOutcome.Blocked(R.string.floating_lang_custom_api_blocked)
            }
            val imageSources = TranslateTools.getLanguagesList(context, 1, forImage = true)
                ?.map { it.getOriCode() }
                ?.toSet()
                .orEmpty()
            val imageTargets = TranslateTools.getLanguagesList(context, 2, forImage = true)
                ?.map { it.getOriCode() }
                ?.toSet()
                .orEmpty()
            if (currentTgt !in imageSources || currentSrc !in imageTargets) {
                return SwapOutcome.Blocked(R.string.floating_lang_image_pair_unsupported)
            }
            return SwapOutcome.Swapped(currentTgt, currentSrc)
        }

        if (prefs.getInt("Text_API", Constants.TextApi.BING.id) == Constants.TextApi.CUSTOM_TEXT.id) {
            return SwapOutcome.Blocked(R.string.floating_lang_custom_api_blocked)
        }

        val group = sourceOcrGroup(prefs, mode)
        if (currentTgt !in group.sourceLangs) {
            return SwapOutcome.Blocked(
                R.string.reader_lang_ocr_unsupported,
                unsupportedSourceHint(context, mode, currentTgt),
            )
        }

        val targetCodes = TranslateTools.getLanguagesList(context, 2, forImage = false)
            ?.map { it.getOriCode() }
            ?.toSet()
            .orEmpty()
        if (currentSrc !in targetCodes) {
            return SwapOutcome.Blocked(R.string.floating_lang_text_pair_unsupported)
        }

        val hyMt2 = LlamaCppModelStore.isHyMt2ActiveFromPrefs(prefs)
        val targetSupported = if (hyMt2) {
            currentSrc in LlamaCppLanguages.hyMt2SupportedCodes
        } else {
            currentSrc !in TranslateTools.getDisabledTargetLangs(prefs)
        }
        if (!targetSupported) {
            return SwapOutcome.Blocked(
                R.string.floating_lang_target_unsupported,
                CustomLocale.getInstance(currentSrc).getDisplayName(context),
            )
        }
        return SwapOutcome.Swapped(currentTgt, currentSrc)
    }

    /**
     * 当前语言不受 OCR 引擎支持时，按模式列出支持它的引擎组名。
     * 游戏侧按 `gameVideoGroup` 去重（RT-MANGA 在游戏/视频固定 ML Kit）。
     */
    fun unsupportedSourceHint(context: Context, mode: FloatingMode, code: String): String {
        val groups = when (mode) {
            FloatingMode.GAME -> OcrEngineGroup.entries
                .map { OcrEngineManager.gameVideoGroup(it) }
                .distinct()
            FloatingMode.MANGA -> OcrEngineGroup.entries.toList()
        }
        val names = groups
            .filter { code in it.sourceLangs }
            .joinToString(" / ") { context.getString(it.labelRes) }
        return if (names.isEmpty()) {
            context.getString(R.string.reader_lang_ocr_unsupported_none)
        } else {
            context.getString(R.string.reader_lang_ocr_unsupported, names)
        }
    }

    private fun sourceOcrGroup(prefs: CustomPreference, mode: FloatingMode): OcrEngineGroup =
        when (mode) {
            FloatingMode.GAME -> OcrEngineManager.getGameVideoOcrEngineGroup(prefs.getSharedPreferences())
            FloatingMode.MANGA -> OcrEngineManager.getOcrEngineGroup(prefs.getSharedPreferences())
        }
}
