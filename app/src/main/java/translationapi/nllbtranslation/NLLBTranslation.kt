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

package translationapi.nllbtranslation

import android.content.Context
import com.moe.starflow.R
import com.moe.starflow.model.ManagedLocalEngine
import com.moe.starflow.translate.*
import com.moe.starflow.utils.LocalTranslationCoordinator
import com.moe.starflow.utils.LogCollector
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal interface NllbCoreHandle : AutoCloseable {
    fun awaitReady(timeoutMs: Long): Boolean
    val initError: Exception?
    val isInitialized: Boolean
    fun translateBlocking(
        text: String,
        source: CustomLocale,
        target: CustomLocale,
        progress: Runnable,
    ): String
}

private class RealNllbCoreHandle(ctx: Context) : NllbCoreHandle {
    private val ready = CountDownLatch(1)
    @Volatile override var initError: Exception? = null
        private set
    @Volatile override var isInitialized: Boolean = false
        private set

    private val core = TranslationCore(ctx, object : InitializationListener {
        override fun onInitializationComplete() {
            isInitialized = true
            ready.countDown()
        }

        override fun onInitializationError(e: Exception) {
            initError = e
            ready.countDown()
        }
    })

    override fun awaitReady(timeoutMs: Long): Boolean = ready.await(timeoutMs, TimeUnit.MILLISECONDS)

    override fun translateBlocking(
        text: String,
        source: CustomLocale,
        target: CustomLocale,
        progress: Runnable,
    ): String = core.translateBlocking(text, source, target, progress)

    override fun close() {
        core.close()
    }
}

/** NLLB is a sentence translator; it intentionally has no conversational context. */
class NLLBTranslation internal constructor(
    private val notReadyMessage: () -> String,
    private val core: NllbCoreHandle,
) : TranslationTextAPI, ManagedLocalEngine {

    constructor(context: Context) : this(
        notReadyMessage = { context.applicationContext.getString(R.string.initialization_not_complete) },
        core = RealNllbCoreHandle(context.applicationContext),
    )

    private val requests = ConcurrentHashMap.newKeySet<LocalTranslationRequest>()
    private val inFlight = AtomicInteger(0)
    private val coreClosed = AtomicBoolean(false)

    /** 进程级共享持有器接管释放时为 true：调用方 release() 只取消在途任务，不卸载模型。 */
    @Volatile override var keepAlive: Boolean = false

    @Volatile var released: Boolean = false
        private set

    override val isReleased: Boolean
        get() = released

    override val isLoaded: Boolean
        get() = !released

    /** 正在初始化、排队或推理中时为 true，供进程级回收器避免误杀。 */
    override val isBusy: Boolean
        get() = inFlight.get() > 0 || requests.isNotEmpty() || (!core.isInitialized && core.initError == null && !released)

    override fun getTranslation(
        text: String, sourceLanguage: String, targetLanguage: String,
        callback: (TranslationResult) -> Unit,
    ) { startTranslation(text, sourceLanguage, targetLanguage, {}, {}, callback) }

    override fun startTranslation(
        text: String, sourceLanguage: String, targetLanguage: String,
        onPhase: (String) -> Unit, onPartial: (String) -> Unit,
        callback: (TranslationResult) -> Unit,
    ): TranslationRequest {
        val request = LocalTranslationRequest(callback)
        requests.add(request)
        request.start(onFinished = { requests.remove(request) }) { task ->
            inFlight.incrementAndGet()
            com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.TRANSLATE_NLLB)
            try {
                check(!released) { "NLLB translation engine has been released" }
                check(core.awaitReady(120_000L)) { notReadyMessage() }
                core.initError?.let { throw it }
                check(!released) { "NLLB translation engine has been released" }
                task.ensureActive()
                onPhase("generate")
                val worker = Thread.currentThread()
                val textOut = task.abortable(abort = { worker.interrupt() }) {
                    core.translateBlocking(text, CustomLocale(sourceLanguage), CustomLocale(targetLanguage)) {
                        task.reportProgress()
                    }
                }
                task.ensureActive()
                TranslationResult.Success(textOut)
            } finally {
                inFlight.decrementAndGet()
                com.moe.starflow.model.ModelLifecycleManager.touch(com.moe.starflow.model.ModelSlotId.TRANSLATE_NLLB)
            }
        }
        return request
    }

    override fun cancelTranslation() { requests.toList().forEach { it.cancel() } }

    override fun release() {
        cancelTranslation()
        if (keepAlive) return
        destroyFromHolder()
    }

    /** 仅供共享持有器在拆离实例后调用：无条件取消在途任务并串行关闭原生核心。 */
    override fun destroyFromHolder() {
        keepAlive = false
        released = true
        cancelTranslation()
        if (!coreClosed.compareAndSet(false, true)) return
        val deadline = System.currentTimeMillis() + 5_000L
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(25)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        try {
            LocalTranslationCoordinator.runNative {
                core.close()
            }
        } catch (e: Throwable) {
            LogCollector.w("NLLBTranslation", "释放 NLLB 原生资源失败: ${e.message}", e)
            // 仅确认无在途推理时才在互斥外兜底关闭，避免对仍在运行中的 native Session 触发 UAF。
            if (inFlight.get() == 0) {
                runCatching { core.close() }
            }
        }
    }
}
