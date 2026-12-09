package com.moe.starflow.model

import android.content.ComponentCallbacks2
import com.moe.starflow.utils.LogCollector
import java.util.EnumMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

enum class ModelCategory {
    VISION,
    SR,
    LOCAL_TRANSLATE,
}

enum class ModelSlotId(
    val category: ModelCategory,
    val defaultIdleTtlMs: Long,
) {
    OCR_PPOCR_V5(ModelCategory.VISION, 180_000L),
    OCR_PPOCR_V6(ModelCategory.VISION, 180_000L),
    OCR_MANGA(ModelCategory.VISION, 180_000L),
    DET_BUBBLE(ModelCategory.VISION, 180_000L),
    ERASE_BUBBLEPOP(ModelCategory.VISION, 180_000L),
    SR_NCNN(ModelCategory.SR, 180_000L),
    SR_ANIME4K(ModelCategory.SR, 180_000L),
    TRANSLATE_NLLB(ModelCategory.LOCAL_TRANSLATE, 300_000L),
    TRANSLATE_LLAMACPP(ModelCategory.LOCAL_TRANSLATE, 300_000L),
}

data class ModelSlot(
    val id: ModelSlotId,
    val idleTtlMs: Long = id.defaultIdleTtlMs,
    val isLoaded: () -> Boolean,
    /** 非阻塞尝试释放底层资源；成功卸载返回 true，正忙或无需释放返回 false。 */
    val tryReclaim: () -> Boolean,
)

/** 可替换调度抽象（生产走单线程 daemon ScheduledExecutorService，单测走虚拟时钟调度器）。 */
interface ReclaimScheduler {
    interface Handle {
        fun cancel()
    }

    fun schedule(delayMs: Long, task: Runnable): Handle
    fun execute(task: Runnable)
}

private class DaemonReclaimScheduler : ReclaimScheduler {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "Model-Reclaim").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    override fun schedule(delayMs: Long, task: Runnable): ReclaimScheduler.Handle {
        val future: ScheduledFuture<*> = executor.schedule(task, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return object : ReclaimScheduler.Handle {
            override fun cancel() {
                future.cancel(false)
            }
        }
    }

    override fun execute(task: Runnable) {
        executor.execute(task)
    }
}

/**
 * 进程级模型生命周期与回收协调器。
 *
 * 所有权约定：
 * - 各模型引擎负责自身原生/ONNX/GL 资源的创建、并发保护与释放，注册为 [ModelSlot]；
 * - 本协调器仅记录使用时间戳、宿主活跃态与前后台状态，在后台线程调用非阻塞 [ModelSlot.tryReclaim]；
 * - 当所有槽位均未加载时，自动取消定时任务，空闲期间 0 CPU 唤醒。
 */
class ModelReclaimCoordinator(
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val scheduler: ReclaimScheduler = DaemonReclaimScheduler(),
    private val hasBackgroundJobs: () -> Boolean = { false },
    private val backgroundGraceMs: Long = DEFAULT_BACKGROUND_GRACE_MS,
    private val hostClosedGraceMs: Long = DEFAULT_HOST_CLOSED_GRACE_MS,
    private val busyRetryDelayMs: Long = DEFAULT_BUSY_RETRY_DELAY_MS,
    private val moderateTrimTtlMs: Long = DEFAULT_MODERATE_TRIM_TTL_MS,
    private val logger: (String) -> Unit = { msg -> LogCollector.i(TAG, msg) },
) {
    companion object {
        private const val TAG = "ModelLifecycle"
        const val DEFAULT_BACKGROUND_GRACE_MS = 30_000L
        const val DEFAULT_HOST_CLOSED_GRACE_MS = 15_000L
        const val DEFAULT_BUSY_RETRY_DELAY_MS = 30_000L
        const val DEFAULT_MODERATE_TRIM_TTL_MS = 60_000L
    }

    private val lock = Any()
    private val slots = EnumMap<ModelSlotId, ModelSlot>(ModelSlotId::class.java)
    private val lastUsedMs = EnumMap<ModelSlotId, Long>(ModelSlotId::class.java)
    private val retryAfterMs = EnumMap<ModelSlotId, Long>(ModelSlotId::class.java)

    private var startedActivities = 0
    private val activeHosts = LinkedHashSet<String>()
    private var backgroundSinceMs: Long? = null
    private var hostClosedAtMs: Long? = null
    private var hostClosedDeadlineMs: Long? = null

    private var scheduledHandle: ReclaimScheduler.Handle? = null
    private var scheduledForMs: Long = Long.MAX_VALUE
    private var scheduleGeneration: Long = 0L

    fun registerSlot(slot: ModelSlot) {
        synchronized(lock) {
            slots[slot.id] = slot
            if (safeIsLoaded(slot)) {
                lastUsedMs.putIfAbsent(slot.id, clockMs())
                rescheduleLocked()
            }
        }
    }

    /** 引擎加载或推理前后记录一次活跃心跳；绝不阻塞调用方。 */
    fun touch(slotId: ModelSlotId) {
        synchronized(lock) {
            val now = clockMs()
            lastUsedMs[slotId] = now
            retryAfterMs.remove(slotId)
            if (slotId.category == ModelCategory.VISION) {
                hostClosedDeadlineMs = null
                hostClosedAtMs = null
            }
            rescheduleLocked()
        }
    }

    /** 外部主动卸载某槽位后刷新调度（全部卸载后自动取消定时器）。 */
    fun notifyUnloaded(slotId: ModelSlotId) {
        synchronized(lock) {
            lastUsedMs.remove(slotId)
            retryAfterMs.remove(slotId)
            rescheduleLocked()
        }
    }

    fun onActivityStarted() {
        synchronized(lock) {
            startedActivities++
            backgroundSinceMs = null
            rescheduleLocked()
        }
    }

    fun onActivityStopped() {
        synchronized(lock) {
            startedActivities = (startedActivities - 1).coerceAtLeast(0)
            if (startedActivities == 0 && activeHosts.isEmpty() && !safeHasBackgroundJobs()) {
                if (backgroundSinceMs == null) {
                    backgroundSinceMs = clockMs()
                }
            }
            rescheduleLocked()
        }
    }

    fun registerHost(hostId: String) {
        synchronized(lock) {
            activeHosts.add(hostId)
            backgroundSinceMs = null
            hostClosedDeadlineMs = null
            hostClosedAtMs = null
            rescheduleLocked()
        }
    }

    fun unregisterHost(hostId: String) {
        synchronized(lock) {
            activeHosts.remove(hostId)
            val now = clockMs()
            if (activeHosts.isEmpty() && !safeHasBackgroundJobs()) {
                hostClosedAtMs = now
                hostClosedDeadlineMs = now + hostClosedGraceMs
                if (startedActivities == 0 && backgroundSinceMs == null) {
                    backgroundSinceMs = now
                }
            }
            rescheduleLocked()
        }
    }

    fun onBackgroundJobsChanged(hasActiveJobs: Boolean) {
        synchronized(lock) {
            if (hasActiveJobs) {
                backgroundSinceMs = null
                hostClosedDeadlineMs = null
            } else if (startedActivities == 0 && activeHosts.isEmpty()) {
                if (backgroundSinceMs == null) {
                    backgroundSinceMs = clockMs()
                }
            }
            rescheduleLocked()
        }
    }

    fun onTrimMemory(level: Int) {
        when {
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                synchronized(lock) {
                    if (activeHosts.isEmpty() && !safeHasBackgroundJobs() && backgroundSinceMs == null) {
                        backgroundSinceMs = clockMs()
                    }
                    rescheduleLocked()
                }
            }
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                scheduler.execute {
                    sweep(forceAll = false, overrideTtlMs = moderateTrimTtlMs, reason = "trim_moderate")
                }
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                scheduler.execute {
                    sweep(forceAll = true, overrideTtlMs = null, reason = "trim_level_$level")
                }
            }
        }
    }

    /** 是否当前存在排程中的定时回收任务（供单测验证空闲 0 唤醒）。 */
    fun hasScheduledSweep(): Boolean = synchronized(lock) { scheduledHandle != null }

    internal fun sweep(forceAll: Boolean, overrideTtlMs: Long?, reason: String): Int {
        val candidates: List<ModelSlot>
        val now = clockMs()
        synchronized(lock) {
            val inBackgroundGraceDue = backgroundSinceMs != null &&
                startedActivities == 0 &&
                activeHosts.isEmpty() &&
                !safeHasBackgroundJobs() &&
                now >= (backgroundSinceMs!! + backgroundGraceMs)

            val hostClosedVisionDue = hostClosedDeadlineMs != null &&
                activeHosts.isEmpty() &&
                !safeHasBackgroundJobs() &&
                now >= hostClosedDeadlineMs!!

            val closedAt = hostClosedAtMs ?: now
            val due = ArrayList<ModelSlot>()

            for ((id, slot) in slots) {
                if (!safeIsLoaded(slot)) {
                    lastUsedMs.remove(id)
                    retryAfterMs.remove(id)
                    continue
                }
                val last = lastUsedMs[id] ?: now.also { lastUsedMs[id] = it }
                val retryAfter = retryAfterMs[id]
                if (!forceAll && retryAfter != null && now < retryAfter) continue

                val ttl = overrideTtlMs ?: slot.idleTtlMs
                val idleExpired = (now - last) >= ttl
                val visionHostClosedExpired = hostClosedVisionDue &&
                    id.category == ModelCategory.VISION &&
                    last <= closedAt

                if (forceAll || inBackgroundGraceDue || idleExpired || visionHostClosedExpired) {
                    due.add(slot)
                }
            }
            candidates = due
        }

        var reclaimedCount = 0
        val busySlots = ArrayList<ModelSlotId>()
        for (slot in candidates) {
            val ok = runCatching { slot.tryReclaim() }.getOrDefault(false)
            if (ok) {
                reclaimedCount++
                logger("已回收模型槽位 ${slot.id} (reason=$reason)")
                synchronized(lock) {
                    lastUsedMs.remove(slot.id)
                    retryAfterMs.remove(slot.id)
                }
            } else if (safeIsLoaded(slot)) {
                busySlots.add(slot.id)
            }
        }

        synchronized(lock) {
            val afterNow = clockMs()
            for (id in busySlots) {
                retryAfterMs[id] = afterNow + busyRetryDelayMs
            }
            // 若本次仍有 VISION 槽位因正忙延后重试，保留宿主关闭标记以便 30s 后重试仍享快速回收。
            if (hostClosedDeadlineMs != null &&
                activeHosts.isEmpty() &&
                !safeHasBackgroundJobs() &&
                afterNow >= hostClosedDeadlineMs!! &&
                busySlots.none { it.category == ModelCategory.VISION }
            ) {
                hostClosedDeadlineMs = null
                hostClosedAtMs = null
            }
            rescheduleLocked()
        }
        return reclaimedCount
    }

    private fun rescheduleLocked() {
        val now = clockMs()
        var earliestDue = Long.MAX_VALUE
        var anyLoaded = false

        val backgroundEligible = backgroundSinceMs != null &&
            startedActivities == 0 &&
            activeHosts.isEmpty() &&
            !safeHasBackgroundJobs()

        val hostClosedEligible = hostClosedDeadlineMs != null &&
            activeHosts.isEmpty() &&
            !safeHasBackgroundJobs()

        val bgDue = if (backgroundEligible) backgroundSinceMs!! + backgroundGraceMs else Long.MAX_VALUE
        val hostDue = if (hostClosedEligible) hostClosedDeadlineMs!! else Long.MAX_VALUE
        val closedAt = hostClosedAtMs ?: now

        for ((id, slot) in slots) {
            if (!safeIsLoaded(slot)) {
                lastUsedMs.remove(id)
                retryAfterMs.remove(id)
                continue
            }
            anyLoaded = true
            val last = lastUsedMs[id] ?: now.also { lastUsedMs[id] = it }
            var slotDue = last + slot.idleTtlMs
            if (bgDue < slotDue) slotDue = bgDue
            if (hostDue < slotDue && id.category == ModelCategory.VISION && last <= closedAt) {
                slotDue = hostDue
            }
            val retryAfter = retryAfterMs[id]
            if (retryAfter != null && retryAfter > slotDue) {
                slotDue = retryAfter
            }
            if (slotDue < earliestDue) earliestDue = slotDue
        }

        if (!anyLoaded || earliestDue == Long.MAX_VALUE) {
            scheduledHandle?.cancel()
            scheduledHandle = null
            scheduledForMs = Long.MAX_VALUE
            scheduleGeneration++
            return
        }

        // 已有相同或更早时刻的定时任务时无需重复重建。
        if (scheduledHandle != null && scheduledForMs <= earliestDue) {
            return
        }

        scheduledHandle?.cancel()
        val gen = ++scheduleGeneration
        scheduledForMs = earliestDue
        val delayMs = (earliestDue - now).coerceAtLeast(0L)
        scheduledHandle = scheduler.schedule(delayMs) {
            synchronized(lock) {
                if (gen != scheduleGeneration) return@schedule
                scheduledHandle = null
                scheduledForMs = Long.MAX_VALUE
            }
            sweep(forceAll = false, overrideTtlMs = null, reason = "scheduled")
        }
    }

    private fun safeIsLoaded(slot: ModelSlot): Boolean =
        runCatching { slot.isLoaded() }.getOrDefault(false)

    private fun safeHasBackgroundJobs(): Boolean =
        runCatching { hasBackgroundJobs() }.getOrDefault(false)
}

/** 进程级统一模型回收门面。 */
object ModelLifecycleManager {
    private val coordinator = ModelReclaimCoordinator(
        hasBackgroundJobs = {
            com.moe.starflow.translate.batch.TranslationJobRegistry.hasActiveJobs.value
        },
    )

    fun registerSlot(slot: ModelSlot) = coordinator.registerSlot(slot)
    fun touch(slotId: ModelSlotId) = coordinator.touch(slotId)
    fun notifyUnloaded(slotId: ModelSlotId) = coordinator.notifyUnloaded(slotId)
    fun onActivityStarted() = coordinator.onActivityStarted()
    fun onActivityStopped() = coordinator.onActivityStopped()
    fun registerHost(hostId: String) = coordinator.registerHost(hostId)
    fun unregisterHost(hostId: String) = coordinator.unregisterHost(hostId)
    fun onBackgroundJobsChanged(hasActiveJobs: Boolean) = coordinator.onBackgroundJobsChanged(hasActiveJobs)
    fun onTrimMemory(level: Int) = coordinator.onTrimMemory(level)
}
