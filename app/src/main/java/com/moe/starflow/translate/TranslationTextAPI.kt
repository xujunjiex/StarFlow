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

// 定义翻译结果的封装类
sealed class TranslationResult {
    /**
     * @param image 图片翻译的附加载荷（文字块坐标）。文本翻译恒为 null。
     *   图片接口即便只返回整段文本，也应带一个 blocks 为空的 payload，调用方可据此区分
     *   “文字接口的普通成功”与“图片接口只返回文本”。
     */
    data class Success(
        val translatedText: String,
        val image: ImageTranslationPayload? = null,
    ) : TranslationResult()
    data class Error(val error: Exception) : TranslationResult()
}

interface TranslationTextAPI {

    // 模型名称（用于历史记录显示，如 "gpt-4o"、"deepseek-chat"）
    val modelName: String get() = ""

    /**
     * 语义能力声明（禁止业务层对 [TranslationTextAPI] 裸写 `is 具体实现类` 或 `javaClass.simpleName`，
     * 否则被 [com.moe.starflow.translate.cc.ChineseConversionTranslation] 等路由包装器包裹后会静默失效）。
     */
    /** 是否支持 AI `[1]..[N]` 编号批量翻译协议。 */
    val supportsNumberedBatch: Boolean get() = false

    /** 是否偏好单批流式（禁用页内拆两批并启用本地 30s 卡死看门狗，如 LlamaCpp / Hy-MT2）。 */
    val prefersSingleBatchStreaming: Boolean get() = false

    /** 是否支持跨页（2~5 页）合并为单次 AI 请求；本地重计算引擎与纯机器翻译恒为 false。 */
    val supportsMultiPageBatch: Boolean get() = supportsNumberedBatch && !isLocalHeavyEngine()

    /**
     * 按本次请求的实际语向判定能力（默认沿用静态属性）。
     * 简繁转换路由器等按单次请求语向动态分流的包装器必须覆写，避免全局语向为繁简时误把外语漫画请求降级成逐气泡且跳过 `[1]` 清理。
     */
    fun supportsNumberedBatchFor(sourceLanguage: String, targetLanguage: String): Boolean = supportsNumberedBatch

    fun prefersSingleBatchStreamingFor(sourceLanguage: String, targetLanguage: String): Boolean = prefersSingleBatchStreaming

    fun supportsMultiPageBatchFor(sourceLanguage: String, targetLanguage: String): Boolean = supportsMultiPageBatch

    /** 面向日志、历史记录与调试面板的真实底层引擎名（包装器必须穿透转发）。 */
    val effectiveEngineName: String get() = javaClass.simpleName

    /** 上下文同步更新 + 启动请求的原子锁对象（包装器穿透到真实底层引擎，避免跨包装器并发写上下文竞态）。 */
    val contextLockTarget: Any get() = this

    // 异步翻译方法
    fun getTranslation(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        callback: (TranslationResult) -> Unit
    )

    /**
     * 流式翻译：支持边生成边回调部分译文的实现覆盖此方法；不支持的实现用默认实现（= 一次性翻译，onPhase/onPartial 不会被调用）。
     * onPhase / onPartial 在后台线程回调，调用方需自行切到主线程更新 UI。
     * @param onPhase 阶段回调："prefill"（读取原文）/ "generate"（生成译文）
     * @param onPartial 部分译文回调（累积到当前的完整译文）
     */
    fun getTranslationStreaming(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        onPhase: (String) -> Unit,
        onPartial: (String) -> Unit,
        callback: (TranslationResult) -> Unit
    ) {
        // 不流式的引擎（所有 API + NLLB）也上报"生成译文"阶段，
        // 让文本翻译页等调用方在结果返回前显示状态，与 Hy-MT2 流式引擎行为一致。
        onPhase("generate")
        getTranslation(text, sourceLanguage, targetLanguage, callback)
    }

    // 用于取消正在进行的翻译任务
    fun cancelTranslation()

    /** Local shared engines override this with cancellation scoped to the returned request. */
    fun startTranslation(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        onPhase: (String) -> Unit = {},
        onPartial: (String) -> Unit = NOOP_PARTIAL,
        callback: (TranslationResult) -> Unit,
    ): TranslationRequest {
        getTranslationStreaming(text, sourceLanguage, targetLanguage, onPhase, onPartial, callback)
        // Remote implementations may share concurrent requests. Discarding a consumer must not
        // call the engine-wide cancelAll and accidentally cancel somebody else's request.
        return TranslationRequest { }
    }

    // 释放资源
    fun release()

    /** 实例是否已被底层释放（进程级共享实例被空闲回收后返回 true，供缓存方重建）。 */
    val isReleased: Boolean get() = false

    companion object {
        /**
         * 默认空局部回调哨兵：未显式订阅流式增量（如小说后台批、多页后台批）的调用方传它，
         * OpenAI 兼容接口据此保持非流式 JSON 请求，避免干扰不支持 SSE 的后台批场景。
         */
        val NOOP_PARTIAL: (String) -> Unit = {}
    }
}
