package com.moe.starflow.model

import com.moe.starflow.llamacpp.LlamaCppSharedHolder
import com.moe.starflow.manga.OcrLock
import com.moe.starflow.manga.engine.BubblePopMaskDetector
import com.moe.starflow.manga.engine.ComicBubbleDetector
import com.moe.starflow.manga.engine.MangaOcrRecognizer
import com.moe.starflow.manga.engine.PPOcrV5Engine
import com.moe.starflow.manga.engine.PPOcrV6Engine
import com.moe.starflow.sr.SuperResolutionEngines
import translationapi.nllbtranslation.NLLBSharedHolder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 进程内所有本地模型槽位的集中注册入口（在 `StarFlowApplication.onCreate` 调用一次）。
 */
object ModelSlotRegistry {

    private val registered = AtomicBoolean(false)

    fun registerAll() {
        if (!registered.compareAndSet(false, true)) return

        ModelLifecycleManager.registerSlot(
            ModelSlot(
                id = ModelSlotId.OCR_PPOCR_V5,
                isLoaded = { PPOcrV5Engine.isInitialized },
                tryReclaim = {
                    if (!PPOcrV5Engine.isInitialized) return@ModelSlot false
                    OcrLock.tryRunExclusive { PPOcrV5Engine.release() }
                },
            ),
        )

        ModelLifecycleManager.registerSlot(
            ModelSlot(
                id = ModelSlotId.OCR_PPOCR_V6,
                isLoaded = { PPOcrV6Engine.isInitialized },
                tryReclaim = {
                    if (!PPOcrV6Engine.isInitialized) return@ModelSlot false
                    OcrLock.tryRunExclusive { PPOcrV6Engine.release() }
                },
            ),
        )

        ModelLifecycleManager.registerSlot(
            ModelSlot(
                id = ModelSlotId.OCR_MANGA,
                isLoaded = { MangaOcrRecognizer.isInitialized },
                tryReclaim = {
                    if (!MangaOcrRecognizer.isInitialized) return@ModelSlot false
                    OcrLock.tryRunExclusive { MangaOcrRecognizer.release() }
                },
            ),
        )

        ModelLifecycleManager.registerSlot(
            ModelSlot(
                id = ModelSlotId.DET_BUBBLE,
                isLoaded = { ComicBubbleDetector.isInitialized },
                tryReclaim = {
                    if (!ComicBubbleDetector.isInitialized) return@ModelSlot false
                    OcrLock.tryRunExclusive { ComicBubbleDetector.release() }
                },
            ),
        )

        ModelLifecycleManager.registerSlot(
            ModelSlot(
                id = ModelSlotId.ERASE_BUBBLEPOP,
                isLoaded = { BubblePopMaskDetector.isLoaded() },
                tryReclaim = { BubblePopMaskDetector.tryReleaseIfIdle() },
            ),
        )

        ModelLifecycleManager.registerSlot(
            ModelSlot(
                id = ModelSlotId.SR_NCNN,
                isLoaded = { SuperResolutionEngines.isSrModelLoaded() },
                tryReclaim = { SuperResolutionEngines.tryReleaseSrModelIfIdle() },
            ),
        )

        ModelLifecycleManager.registerSlot(
            ModelSlot(
                id = ModelSlotId.SR_ANIME4K,
                isLoaded = { SuperResolutionEngines.isAnime4kLoaded() },
                tryReclaim = { SuperResolutionEngines.tryReleaseAnime4kIfIdle() },
            ),
        )

        ModelLifecycleManager.registerSlot(
            ModelSlot(
                id = ModelSlotId.TRANSLATE_NLLB,
                isLoaded = { NLLBSharedHolder.isLoaded() },
                tryReclaim = { NLLBSharedHolder.tryReleaseIfIdle() },
            ),
        )

        ModelLifecycleManager.registerSlot(
            ModelSlot(
                id = ModelSlotId.TRANSLATE_LLAMACPP,
                isLoaded = { LlamaCppSharedHolder.isLoaded() },
                tryReclaim = { LlamaCppSharedHolder.tryReleaseIfIdle() },
            ),
        )
    }
}
