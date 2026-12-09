package com.moe.starflow.model

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue

class ModelLifecycleManagerTest {

    private class VirtualScheduler {
        var nowMs: Long = 1_000L
        private var seq: Long = 0L

        private data class Entry(
            val dueMs: Long,
            val seq: Long,
            val task: Runnable,
            var cancelled: Boolean = false,
        ) : Comparable<Entry> {
            override fun compareTo(other: Entry): Int {
                val cmp = dueMs.compareTo(other.dueMs)
                return if (cmp != 0) cmp else seq.compareTo(other.seq)
            }
        }

        private val queue = PriorityQueue<Entry>()
        var executedCount = 0
            private set

        val scheduler = object : ReclaimScheduler {
            override fun schedule(delayMs: Long, task: Runnable): ReclaimScheduler.Handle {
                val entry = Entry(nowMs + delayMs.coerceAtLeast(0L), seq++, task)
                queue.add(entry)
                return object : ReclaimScheduler.Handle {
                    override fun cancel() {
                        entry.cancelled = true
                    }
                }
            }

            override fun execute(task: Runnable) {
                val entry = Entry(nowMs, seq++, task)
                queue.add(entry)
            }
        }

        fun advanceBy(deltaMs: Long) {
            val target = nowMs + deltaMs
            while (true) {
                val next = queue.peek() ?: break
                if (next.cancelled) {
                    queue.poll()
                    continue
                }
                if (next.dueMs > target) break
                queue.poll()
                nowMs = next.dueMs
                executedCount++
                next.task.run()
            }
            nowMs = target
        }

        fun runImmediate() = advanceBy(0L)
    }

    private class FakeSlot(
        val id: ModelSlotId,
        var loaded: Boolean = false,
        var busy: Boolean = false,
    ) {
        var reclaimCalls = 0
        var reclaimedCount = 0

        fun toSlot(): ModelSlot = ModelSlot(
            id = id,
            isLoaded = { loaded },
            tryReclaim = {
                reclaimCalls++
                if (!loaded || busy) {
                    false
                } else {
                    loaded = false
                    reclaimedCount++
                    true
                }
            },
        )
    }

    @Test
    fun foregroundIdleTtlReclaimsByCategoryAndCancelsTimerWhenAllUnloaded() {
        val vs = VirtualScheduler()
        val coordinator = ModelReclaimCoordinator(
            clockMs = { vs.nowMs },
            scheduler = vs.scheduler,
            logger = {},
        )
        val ocr = FakeSlot(ModelSlotId.OCR_PPOCR_V6)
        val llm = FakeSlot(ModelSlotId.TRANSLATE_LLAMACPP)
        coordinator.registerSlot(ocr.toSlot())
        coordinator.registerSlot(llm.toSlot())
        coordinator.onActivityStarted()

        assertFalse("No timer should be scheduled when nothing is loaded", coordinator.hasScheduledSweep())

        ocr.loaded = true
        llm.loaded = true
        coordinator.touch(ModelSlotId.OCR_PPOCR_V6)
        coordinator.touch(ModelSlotId.TRANSLATE_LLAMACPP)
        assertTrue(coordinator.hasScheduledSweep())

        // 179s: neither expired yet
        vs.advanceBy(179_000L)
        assertTrue(ocr.loaded)
        assertTrue(llm.loaded)

        // +1s = 180s: VISION expires (3 min), LOCAL_TRANSLATE still warm (5 min)
        vs.advanceBy(1_000L)
        assertFalse(ocr.loaded)
        assertTrue(llm.loaded)
        assertEquals(1, ocr.reclaimedCount)
        assertTrue(coordinator.hasScheduledSweep())

        // Touch LLM at 250s -> refreshes TTL to 250s + 300s = 550s
        vs.advanceBy(70_000L)
        coordinator.touch(ModelSlotId.TRANSLATE_LLAMACPP)

        vs.advanceBy(299_000L)
        assertTrue("Touch must refresh TTL", llm.loaded)

        vs.advanceBy(1_000L)
        assertFalse(llm.loaded)
        assertEquals(1, llm.reclaimedCount)
        assertFalse("Timer must be cancelled once all models are unloaded", coordinator.hasScheduledSweep())

        val executionsBeforeIdle = vs.executedCount
        vs.advanceBy(600_000L)
        assertEquals("Zero wakeups while no models are loaded", executionsBeforeIdle, vs.executedCount)
    }

    @Test
    fun backgroundGraceReclaimsAfter30sAndCancelsIfReturnedEarly() {
        val vs = VirtualScheduler()
        val coordinator = ModelReclaimCoordinator(
            clockMs = { vs.nowMs },
            scheduler = vs.scheduler,
            logger = {},
        )
        val llm = FakeSlot(ModelSlotId.TRANSLATE_NLLB, loaded = true)
        coordinator.registerSlot(llm.toSlot())
        coordinator.onActivityStarted()
        coordinator.touch(ModelSlotId.TRANSLATE_NLLB)

        // Go to background -> return within 20s -> must stay warm
        coordinator.onActivityStopped()
        vs.advanceBy(20_000L)
        assertTrue(llm.loaded)
        coordinator.onActivityStarted()
        vs.advanceBy(20_000L)
        assertTrue("Returning within grace must cancel background reclaim", llm.loaded)

        // Go to background again -> stay 30s -> must reclaim
        coordinator.onActivityStopped()
        vs.advanceBy(29_000L)
        assertTrue(llm.loaded)
        vs.advanceBy(1_000L)
        assertFalse(llm.loaded)
        assertEquals(1, llm.reclaimedCount)
    }

    @Test
    fun activeFloatingHostPreventsBackground30sReclaimButHonorsIdleTtl() {
        val vs = VirtualScheduler()
        val coordinator = ModelReclaimCoordinator(
            clockMs = { vs.nowMs },
            scheduler = vs.scheduler,
            logger = {},
        )
        val ocr = FakeSlot(ModelSlotId.OCR_PPOCR_V5, loaded = true)
        coordinator.registerSlot(ocr.toSlot())
        coordinator.registerHost("floating_ball")
        coordinator.touch(ModelSlotId.OCR_PPOCR_V5)

        // App in background while floating ball is active -> 30s must NOT unload
        vs.advanceBy(60_000L)
        assertTrue(ocr.loaded)

        // Still idle at 180s -> foreground idle TTL reclaims it to prevent overheating
        vs.advanceBy(120_000L)
        assertFalse(ocr.loaded)
        assertEquals(1, ocr.reclaimedCount)
    }

    @Test
    fun backgroundChapterJobBlocksReclaimUntilJobCompletes() {
        val vs = VirtualScheduler()
        var bgJobActive = true
        val coordinator = ModelReclaimCoordinator(
            clockMs = { vs.nowMs },
            scheduler = vs.scheduler,
            hasBackgroundJobs = { bgJobActive },
            logger = {},
        )
        val nllb = FakeSlot(ModelSlotId.TRANSLATE_NLLB, loaded = true)
        coordinator.registerSlot(nllb.toSlot())
        coordinator.onActivityStarted()
        coordinator.touch(ModelSlotId.TRANSLATE_NLLB)
        coordinator.onActivityStopped()

        // Job active in background: 30s grace must not fire
        vs.advanceBy(60_000L)
        assertTrue(nllb.loaded)

        // Job finishes while still in background -> 30s grace kicks in
        bgJobActive = false
        coordinator.onBackgroundJobsChanged(false)
        vs.advanceBy(29_000L)
        assertTrue(nllb.loaded)
        vs.advanceBy(1_000L)
        assertFalse(nllb.loaded)
    }

    @Test
    fun busySlotIsSkippedAndRetriedLaterWithoutTightLoop() {
        val vs = VirtualScheduler()
        val coordinator = ModelReclaimCoordinator(
            clockMs = { vs.nowMs },
            scheduler = vs.scheduler,
            busyRetryDelayMs = 30_000L,
            logger = {},
        )
        val bubblePop = FakeSlot(ModelSlotId.ERASE_BUBBLEPOP, loaded = true, busy = true)
        coordinator.registerSlot(bubblePop.toSlot())
        coordinator.onActivityStarted()
        coordinator.touch(ModelSlotId.ERASE_BUBBLEPOP)

        // Expires at 180s, but busy -> skipped
        vs.advanceBy(180_000L)
        assertTrue(bubblePop.loaded)
        assertEquals(1, bubblePop.reclaimCalls)

        // Must wait 30s backoff before retrying
        vs.advanceBy(29_000L)
        assertEquals(1, bubblePop.reclaimCalls)

        bubblePop.busy = false
        vs.advanceBy(1_000L)
        assertFalse(bubblePop.loaded)
        assertEquals(2, bubblePop.reclaimCalls)
        assertEquals(1, bubblePop.reclaimedCount)
    }

    @Test
    fun trimMemoryLowImmediatelyReclaimsIdleModelsOffMainThread() {
        val vs = VirtualScheduler()
        val coordinator = ModelReclaimCoordinator(
            clockMs = { vs.nowMs },
            scheduler = vs.scheduler,
            logger = {},
        )
        val sr = FakeSlot(ModelSlotId.SR_NCNN, loaded = true)
        val llm = FakeSlot(ModelSlotId.TRANSLATE_LLAMACPP, loaded = true, busy = true)
        coordinator.registerSlot(sr.toSlot())
        coordinator.registerSlot(llm.toSlot())
        coordinator.onActivityStarted()
        coordinator.touch(ModelSlotId.SR_NCNN)
        coordinator.touch(ModelSlotId.TRANSLATE_LLAMACPP)

        coordinator.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        // Not executed synchronously on caller thread
        assertTrue(sr.loaded)

        vs.runImmediate()
        assertFalse("Idle SR model must be reclaimed on TRIM_MEMORY_RUNNING_LOW", sr.loaded)
        assertTrue("Busy LLM must not be evicted on trim", llm.loaded)
    }

    @Test
    fun hostUnregisterReclaimsUntouchedVisionModelsAfterShortGrace() {
        val vs = VirtualScheduler()
        val coordinator = ModelReclaimCoordinator(
            clockMs = { vs.nowMs },
            scheduler = vs.scheduler,
            hostClosedGraceMs = 15_000L,
            logger = {},
        )
        val det = FakeSlot(ModelSlotId.DET_BUBBLE, loaded = true)
        val llm = FakeSlot(ModelSlotId.TRANSLATE_LLAMACPP, loaded = true)
        coordinator.registerSlot(det.toSlot())
        coordinator.registerSlot(llm.toSlot())
        coordinator.onActivityStarted()
        coordinator.registerHost("manga_floating")
        coordinator.touch(ModelSlotId.DET_BUBBLE)
        coordinator.touch(ModelSlotId.TRANSLATE_LLAMACPP)

        coordinator.unregisterHost("manga_floating")
        vs.advanceBy(14_000L)
        assertTrue(det.loaded)
        vs.advanceBy(1_000L)
        assertFalse("Vision model should reclaim promptly after floating host closes", det.loaded)
        assertTrue("Foreground activity still open, LLM stays warm until its TTL", llm.loaded)
    }

    @Test
    fun hostUnregisterRetryPreservesFastReclaimWhenVisionWasBusy() {
        val vs = VirtualScheduler()
        val coordinator = ModelReclaimCoordinator(
            clockMs = { vs.nowMs },
            scheduler = vs.scheduler,
            hostClosedGraceMs = 15_000L,
            busyRetryDelayMs = 30_000L,
            logger = {},
        )
        val det = FakeSlot(ModelSlotId.DET_BUBBLE, loaded = true, busy = true)
        coordinator.registerSlot(det.toSlot())
        coordinator.onActivityStarted()
        coordinator.registerHost("manga_floating")
        coordinator.touch(ModelSlotId.DET_BUBBLE)

        coordinator.unregisterHost("manga_floating")
        vs.advanceBy(15_000L)
        assertTrue("Busy vision model skips first sweep", det.loaded)
        assertEquals(1, det.reclaimCalls)

        det.busy = false
        vs.advanceBy(30_000L)
        assertFalse("Retry after 30s must still honor host-closed fast reclaim even with Activity open", det.loaded)
        assertEquals(2, det.reclaimCalls)
    }
}
