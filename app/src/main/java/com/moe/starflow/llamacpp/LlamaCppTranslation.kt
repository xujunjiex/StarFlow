package com.moe.starflow.llamacpp

import android.content.Context
import com.moe.starflow.R
import com.moe.starflow.model.ManagedLocalEngine
import com.moe.starflow.translate.ContextAwareTranslation
import com.moe.starflow.translate.TranslationOutputSanitizer
import com.moe.starflow.translate.TranslationResult
import com.moe.starflow.translate.TranslationStatusOverlay
import com.moe.starflow.translate.TranslationTextAPI
import com.moe.starflow.translate.TranslationRequest
import com.moe.starflow.translate.LocalTranslationRequest
import com.moe.starflow.utils.LocalTranslationCoordinator
import com.moe.starflow.utils.ContextBudget
import com.moe.starflow.utils.LogCollector
import translationapi.llamacpp.LlamaCppNative
import translationapi.llamacpp.LlamaCppStreamCallback
import java.io.File

/**
 * 通用本地 GGUF 翻译引擎（llama.cpp 设备端推理）。
 *
 * 与老的 `HyMT2Translation` 的关系：那个只会跑内置 Hy-MT2（手工拼 hy 角色标记）；
 * 这个接受**任意模型描述符** [LlamaCppModel]，加载后按 `nativeModelInfo` 的 `has_hy` 决定通道：
 *
 *  - `hyProfile = true`：Hy-MT2 专用通道（`nativeTranslate*`，角色标记由桥接补，前缀缓存＝固定指令）
 *  - 否则：通用通道（`nativeTranslateRaw*`，prompt 由模型自带 Jinja 模板渲染，前缀缓存＝原文之前的渲染片段）
 *
 * ### 历史上下文（[ContextAwareTranslation]）
 * 本地模型也接上下文，但**预算不看设置里的 `ctx_token_budget`**：本地模型必须服从自己的
 * `contextSize`，塞超过 `n_ctx` 的 prompt 会被 native 拒绝（`__PROMPT_TOO_LONG__`）甚至 ggml_abort。
 * 预算 = `contextSize − 预留生成空间（maxTokens，取不到用 ctx/4）`，见 [ContextBudget.localBudgetTokens]。
 *
 * 保留老引擎的全部运行时保障：epoch 世代号 + inFlight 计数（防 use-after-free）、
 * keepAlive 共享热实例、abort 取消、崩溃日志、warmUp 预加载（并**按审计结论把 warmUp 线程也设成
 * MAX_PRIORITY**，否则线程池 worker 会继承普通优先级）。
 */
class LlamaCppTranslation(
    context: Context,
    private val model: LlamaCppModel,
) : TranslationTextAPI, ContextAwareTranslation, ManagedLocalEngine {

    override val modelName: String get() = model.displayName
    override val supportsNumberedBatch: Boolean get() = true
    override val prefersSingleBatchStreaming: Boolean get() = true
    override val supportsMultiPageBatch: Boolean get() = false

    private val ctx = context.applicationContext
    private val statusOverlay = TranslationStatusOverlay.getInstance(ctx)
    private val initLock = Any()

    /** 崩溃日志目录是否已设置（避免重复 native 调用） */
    @Volatile private var crashDirSet = false

    @Volatile private var handle: Long = 0L
    private val requests = java.util.concurrent.ConcurrentHashMap.newKeySet<LocalTranslationRequest>()
    /** 模型释放世代号：release() 递增，使等待加载的旧请求失效 */
    @Volatile private var currentEpoch = 0L
    /** 正在 native 调用中的任务数：release() 等它归零后才释放模型，杜绝 use-after-free */
    @Volatile private var inFlight = 0
    @Volatile private var initializing = false
    @Volatile var released = false
    @Volatile override var keepAlive = false

    override val isReleased: Boolean
        get() = released

    override val isLoaded: Boolean
        get() = !released && handle != 0L

    override val isBusy: Boolean
        get() = initializing || inFlight > 0 || requests.isNotEmpty()

    /** 运行时判定：该模型是否含 hy 角色标记（以模型元数据为准，不信清单里的提示位） */
    @Volatile private var hyProfile: Boolean = model.hyProfile

    /** 模型架构/名字（诊断与 UI 展示） */
    @Volatile var modelArch: String = ""
        private set
    @Volatile var modelDisplayFromGguf: String = ""
        private set

    // ───────────────────────── 历史上下文 ─────────────────────────

    private data class ContextState(
        val enabled: Boolean,
        val history: List<Pair<String, String>>,
    )

    /**
     * 调用方推来的历史（旧 → 新）。**这里刻意存原样、不裁剪**：
     * 预算要用**模型自己的** `contextSize`/`maxTokens`，那两个值每次推理现读
     * （`currentParams()`，见 `LlamaCppSharedHolder.keyOf`），在更新上下文时读会多一次清单 IO，
     * 而且可能读到即将失效的旧值。真正的裁剪在 [contextAwareText] 里做。
     */
    @Volatile private var contextState: ContextState = ContextState(false, emptyList())

    /**
     * 更新历史上下文。**忽略 [budgetTokens]**（那是给网络 API 用的设置值）——
     * 本地模型的预算来自模型自身的 `contextSize`，超了会直接被 native 拒绝甚至闪退。
     */
    override fun updateContext(history: List<Pair<String, String>>, enabled: Boolean, budgetTokens: Int) {
        contextState = if (enabled) {
            ContextState(true, history.toList())
        } else {
            ContextState(false, emptyList())
        }
    }

    /**
     * 把历史按模型预算裁成一段**前缀文本**拼在待翻译原文之前。
     *
     * 为什么拼进 user 文本而不是走多轮 messages：native 侧只有
     * `prompt`(system 段) + `prefix`+`rest`(user 段) 两个字符串（见 `llamacpp_bridge.cpp`
     * 的 `tokenize_str(prefix)` / `tokenize_str(prompt + prefix.size())`），**没有多轮接口**
     * （聊天用的 `nativeTranslateChat` 是另一条实现，翻译通道不走它）。所以历史只能作为
     * user 段里原文之前的一段文本 —— 也正因为它在 `{source_text}` 位置，前缀 KV 缓存
     * （`buildHyPrefix` / `buildGeneric` 的 prefix）仍然只覆盖固定指令，缓存不会被历史破坏。
     */
    private fun contextAwareText(text: String, params: LlamaCppParams, snapshot: ContextState): String {
        if (!snapshot.enabled || snapshot.history.isEmpty()) return text
        val budget = ContextBudget.localHistoryBudget(params.contextSize, params.maxTokens, text)
        val kept = ContextBudget.trim(snapshot.history, budget)
        if (kept.isEmpty()) {
            LogCollector.d(
                TAG,
                "$modelName 上下文：预算 $budget tok（ctx=${params.contextSize} max=${params.maxTokens}，" +
                    "已扣除本轮原文）内塞不下任何一轮，已忽略"
            )
            return text
        }
        LogCollector.d(
            TAG,
            "$modelName 上下文：带 ${kept.size}/${snapshot.history.size} 轮，预算 $budget tok " +
                "(ctx=${params.contextSize} max=${params.maxTokens})"
        )
        return ContextBudget.localContextBlock(kept, budget) + text
    }

    // ───────────────────────── 翻译入口 ─────────────────────────

    override fun getTranslation(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        callback: (TranslationResult) -> Unit
    ) { translateInternal(text, sourceLanguage, targetLanguage, onPhase = null, onPartial = null, callback) }

    override fun getTranslationStreaming(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        onPhase: (String) -> Unit,
        onPartial: (String) -> Unit,
        callback: (TranslationResult) -> Unit
    ) { translateInternal(text, sourceLanguage, targetLanguage, onPhase, onPartial, callback) }

    override fun startTranslation(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        onPhase: (String) -> Unit,
        onPartial: (String) -> Unit,
        callback: (TranslationResult) -> Unit,
    ): TranslationRequest = translateInternal(text, sourceLanguage, targetLanguage, onPhase, onPartial, callback)

    private fun startLocalRequest(
        callback: (TranslationResult) -> Unit,
        block: (Long, LocalTranslationRequest) -> TranslationResult,
    ): TranslationRequest {
        val epoch = currentEpoch
        val request = LocalTranslationRequest(callback)
        requests.add(request)
        request.start(onFinished = { requests.remove(request) }) { task ->
            val h = ensureLoaded()
            task.ensureActive()
            if (h == 0L) return@start TranslationResult.Error(Exception(loadFailureMessage()))
            val nativeHandle = synchronized(initLock) {
                if (!released && handle != 0L && currentEpoch == epoch) { inFlight++; handle } else 0L
            }
            if (nativeHandle == 0L) return@start TranslationResult.Error(Exception(ctx.getString(R.string.llamacpp_released_translate)))
            try {
                com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.TRANSLATE_LLAMACPP)
                task.ensureActive()
                block(nativeHandle, task).also { task.ensureActive() }
            } finally {
                synchronized(initLock) { inFlight-- }
                com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.TRANSLATE_LLAMACPP)
            }
        }
        return request
    }

    private fun translateInternal(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        onPhase: ((String) -> Unit)?,
        onPartial: ((String) -> Unit)?,
        callback: (TranslationResult) -> Unit,
    ): TranslationRequest {
        val targetName = LlamaCppLanguages.getTargetName(targetLanguage)
        val params = currentParams()
        // 在调用线程同步抓拍上下文快照，配合 TranslationAwaiter.beforeStart 避免并发写覆盖
        val contextSnapshot = contextState
        return startLocalRequest(callback) { h, task ->
            val promptText = contextAwareText(text, params, contextSnapshot)
            val prompt: String
            val prefix: String
            if (hyProfile) {
                prompt = LlamaCppPrompt.buildHy(params.promptTemplate, targetName, promptText)
                prefix = LlamaCppPrompt.buildHyPrefix(params.promptTemplate, targetName)
            } else {
                val rendered = LlamaCppPrompt.buildGeneric(h, params, targetName, promptText)
                prompt = rendered.prompt
                prefix = rendered.prefix
            }
            LogCollector.d(TAG, "$modelName 翻译 ${sourceLanguage}→$targetLanguage hy=$hyProfile prefix=${prefix.length}字")
            val started = System.currentTimeMillis()
            val streamFilter = if (onPartial != null) {
                TranslationOutputSanitizer.createStreamFilter()
            } else {
                null
            }
            var lastNativeText = ""
            var lastEmitted = ""
            val result = task.abortable(abort = { LlamaCppNative.nativeAbort(h) }) {
                if (onPartial != null) {
                    val cb = object : LlamaCppStreamCallback {
                        override fun onPhase(phase: String) { if (!task.isCancelled) { task.reportProgress(); onPhase?.invoke(phase) } }
                        override fun onToken(text: String) {
                            if (task.isCancelled) return
                            task.reportProgress()
                            val filter = streamFilter ?: return
                            val delta = if (text.startsWith(lastNativeText)) {
                                text.substring(lastNativeText.length)
                            } else {
                                text
                            }
                            lastNativeText = text
                            val visible = filter.feed(delta)
                            if (visible.isNotEmpty() && visible != lastEmitted) {
                                lastEmitted = visible
                                onPartial(visible)
                            }
                        }
                    }
                    if (hyProfile) LlamaCppNative.nativeTranslateStreaming(
                        h, prompt, prefix, params.temperature, params.topP, params.topK, params.repetitionPenalty, params.maxTokens, cb)
                    else LlamaCppNative.nativeTranslateRawStreaming(
                        h, prompt, prefix, params.temperature, params.topP, params.topK, params.repetitionPenalty, params.maxTokens, cb)
                } else {
                    if (hyProfile) LlamaCppNative.nativeTranslate(
                        h, prompt, prefix, params.temperature, params.topP, params.topK, params.repetitionPenalty, params.maxTokens)
                    else LlamaCppNative.nativeTranslateRaw(
                        h, prompt, prefix, params.temperature, params.topP, params.topK, params.repetitionPenalty, params.maxTokens)
                }
            }.trim()
            LogCollector.d(TAG, "$modelName native 耗时=${System.currentTimeMillis() - started}ms")
            when {
                result == "__PROMPT_TOO_LONG__" -> TranslationResult.Error(Exception(ctx.getString(R.string.llamacpp_error_text_too_long)))
                else -> {
                    val cleaned = TranslationOutputSanitizer.clean(result)
                    if (cleaned.isEmpty()) {
                        TranslationResult.Error(Exception(ctx.getString(R.string.llamacpp_empty_result)))
                    } else {
                        TranslationResult.Success(cleaned)
                    }
                }
            }
        }
    }

    // ───────────────────────── 对话入口（所有对话功能都支持导入模型） ─────────────────────────

    /**
     * 多轮对话推理：Hy-MT2 通道走 `nativeTranslateChat`（角色标记由桥接拼），
     * 通用通道走「模型自带模板渲染 + nativeTranslateRawStreaming」。
     */
    fun chatNative(
        systemPrompt: String,
        roles: IntArray,
        contents: Array<String>,
        onPhase: (String) -> Unit,
        onPartial: (String) -> Unit,
        callback: (TranslationResult) -> Unit,
    ): TranslationRequest {
        val params = currentParams()
        return startLocalRequest(callback) { h, task ->
            val cb = object : LlamaCppStreamCallback {
                override fun onPhase(phase: String) { if (!task.isCancelled) { task.reportProgress(); onPhase(phase) } }
                override fun onToken(text: String) { if (!task.isCancelled) { task.reportProgress(); onPartial(text) } }
            }
            val result = task.abortable(abort = { LlamaCppNative.nativeAbort(h) }) {
                if (hyProfile) LlamaCppNative.nativeTranslateChat(
                    h, systemPrompt, roles, contents, params.temperature, params.topP, params.topK,
                    params.repetitionPenalty, params.maxTokens, cb)
                else {
                    val prompt = LlamaCppPrompt.buildGenericChat(h, systemPrompt, roles, contents, params.enableThinking)
                    LlamaCppNative.nativeTranslateRawStreaming(h, prompt, "", params.temperature, params.topP,
                        params.topK, params.repetitionPenalty, params.maxTokens, cb)
                }
            }.trim()
            if (result.isEmpty()) TranslationResult.Error(Exception(ctx.getString(R.string.llamacpp_empty_result)))
            else TranslationResult.Success(result)
        }
    }

    // ───────────────────────── 加载 / 释放 ─────────────────────────

    /**
     * 每次推理现读参数：采样/提示词类参数改了**不用重载模型**（加载期参数见 LlamaCppSharedHolder.keyOf）。
     * 清单里查不到（模型被删）时退回本实例创建时的快照，保证行为可预期。
     */
    private fun currentParams(): LlamaCppParams =
        LlamaCppModelStore.byId(model.id)?.params ?: model.params
    private fun loadFailureMessage(): String = when {
        released -> ctx.getString(R.string.llamacpp_released_translate)
        !model.absoluteFile.isFile -> ctx.getString(R.string.llamacpp_model_file_missing, model.displayName)
        else -> ctx.getString(R.string.llamacpp_init_failed)
    }

    /** 懒加载：首次使用才初始化模型。失败返回 0。 */
    private fun ensureLoaded(): Long {
        setupCrashDir()
        if (released) return 0L
        if (handle != 0L) return handle
        synchronized(initLock) {
            if (released) return 0L
            if (handle != 0L) return handle
            initializing = true
            try {
                val file: File = model.absoluteFile
                if (!file.isFile) {
                    statusOverlay.showError(ctx.getString(R.string.llamacpp_model_file_missing, model.displayName))
                    return 0L
                }
                // 一次头部扫描同时拿到「兼容性结论」与「张量布局」：原先是 check 与 ensureRetagged
                // 各自解析一遍同一个文件（头部要读整段元数据，含 12 万个 vocab token），没必要读两遍。
                val analysis = GgufQuantCheck.analyze(file)
                // 不支持的量化（如腾讯 2-bit 私有格式）直接给明确提示，不喂给 native ——
                // 喂了只会得到一个看不懂的加载失败，或更糟：按错类型解出垃圾
                if (analysis.compat == GgufQuantCheck.Compat.UNSUPPORTED) {
                    LogCollector.e(TAG, "$modelName 量化类型不被当前引擎支持：${file.name}")
                    statusOverlay.showError(ctx.getString(R.string.llamacpp_error_unsupported_quant))
                    return 0L
                }
                // 内置 1.25-bit（以及用户导入的同款文件）：设备端把张量类型 42 改写成 43。
                // 幂等；判定看**文件内容**而不是标记文件，见 GgufTypeRetag / patches/README.md。
                val retagged = GgufTypeRetag.ensureRetagged(file, analysis)
                if (retagged) {
                    GgufTypeRetag.retaggedMd5(file)?.let { md5 ->
                        Thread { runCatching { LlamaCppModelStore.markRetagged(model.id, md5) } }.start()
                    }
                }

                val params = currentParams()
                val epochAtEntry = currentEpoch
                handle = LlamaCppNative.nativeInit(file.absolutePath, params.threads, params.batchThreads, params.contextSize)
                if (handle == 0L) {
                    statusOverlay.showError(ctx.getString(R.string.llamacpp_init_failed))
                    return 0L
                }
                com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.TRANSLATE_LLAMACPP)
                if (currentEpoch != epochAtEntry) {
                    HyMt2StyleRelease(handle)
                    handle = 0L
                    return 0L
                }
                // 运行时读模型元信息：架构、是否含 hy 角色标记（决定用哪条通道）
                runCatching {
                    val info = LlamaCppNative.nativeModelInfo(handle)
                    info.lineSequence().filter { it.contains('=') }.forEach { line ->
                        val k = line.substringBefore('=')
                        val v = line.substringAfter('=')
                        when (k) {
                            "arch" -> modelArch = v
                            "name" -> modelDisplayFromGguf = v
                            "has_hy" -> hyProfile = v == "1"
                        }
                    }
                    LogCollector.d(TAG, "$modelName 模型信息 arch=$modelArch name=$modelDisplayFromGguf hy=$hyProfile")
                }.onFailure { LogCollector.w(TAG, "读取模型信息失败：${it.message}") }
                return handle
            } finally {
                initializing = false
            }
        }
    }

    private fun HyMt2StyleRelease(h: Long) {
        runCatching { LlamaCppNative.nativeRelease(h) }
    }

    override fun cancelTranslation() {
        requests.toList().forEach { it.cancel() }
    }

    override fun release() {
        // A shared instance has requests owned by other screens/services. Their handles cancel them.
        if (keepAlive) return
        released = true
        synchronized(initLock) { currentEpoch++ }
        cancelTranslation()
        LocalTranslationCoordinator.runNative {
            synchronized(initLock) {
                val oldHandle = handle
                handle = 0L
                if (oldHandle != 0L) HyMt2StyleRelease(oldHandle)
            }
        }
    }

    override fun destroyFromHolder() {
        keepAlive = false
        release()
    }

    /** 后台预加载模型（共享常驻场景），把加载挪到用户第一次翻译之前。 */
    fun warmUp() {
        setupCrashDir()
        if (handle != 0L) return
        Thread {
            try {
                val t0 = System.currentTimeMillis()
                val h = LocalTranslationCoordinator.runNative { ensureLoaded() }
                LogCollector.d(TAG, "$modelName warmUp 完成 h=$h 耗时=${System.currentTimeMillis() - t0}ms")
            } catch (e: Exception) {
                LogCollector.e(TAG, "$modelName warmUp 失败: ${e.message}", e)
            }
        }.apply {
            // 保持普通优先级：避免 worker 继承 MAX_PRIORITY 长期抢占 UI 与系统调度并拉满大核频率发热。
            priority = Thread.NORM_PRIORITY
            name = "LlamaCpp-WarmUp"
            start()
        }
    }

    /** 设置统一日志文件 + 安装 native 崩溃处理器（幂等，线程安全） */
    private fun setupCrashDir() {
        if (crashDirSet) return
        synchronized(initLock) {
            if (crashDirSet) return
            try {
                val file = File(ctx.getExternalFilesDir(null), "logs")
                    .resolve(LogCollector.LOG_FILE_NAME)
                LlamaCppNative.nativeSetLogFile(file.absolutePath)
                crashDirSet = true
            } catch (e: Throwable) {
                LogCollector.d(TAG, "nativeSetLogFile 不可用: ${e.message}")
            }
        }
    }

    companion object {
        private const val TAG = "LlamaCppTranslation"
    }
}
