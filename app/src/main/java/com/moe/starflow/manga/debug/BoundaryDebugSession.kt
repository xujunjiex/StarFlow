package com.moe.starflow.manga.debug

import kotlinx.coroutines.*

/**
 * 当前调试视图的合成选择。
 *
 * 前 5 项是可叠加的标记；[erasePreview] 是独立视图：为真时只显示擦除结果，
 * 其余标记一律视为关闭。控件层负责让两者互斥，渲染层再做一次兜底。
 */
internal data class BoundaryDebugLayers(
    val ocr: Boolean = false,
    val merge: Boolean = false,
    val interior: Boolean = false,
    val protection: Boolean = false,
    val textMask: Boolean = false,
    val erasePreview: Boolean = false
) {
    val anyMarker: Boolean get() = ocr || merge || interior || protection || textMask
    val markerCount: Int get() = listOf(ocr, merge, interior, protection, textMask).count { it }

    companion object {
        const val PREF_KEY_LAYERS = "Manga_Boundary_Debug_Layers"
        val NONE = BoundaryDebugLayers()
        val DEFAULT = BoundaryDebugLayers(ocr = true, merge = true, interior = true, protection = true)

        fun load(prefs: android.content.SharedPreferences): BoundaryDebugLayers {
            val mask = prefs.getInt(PREF_KEY_LAYERS, -1)
            if (mask < 0) return DEFAULT
            return BoundaryDebugLayers(
                ocr = (mask and 1) != 0,
                merge = (mask and 2) != 0,
                interior = (mask and 4) != 0,
                protection = (mask and 8) != 0,
                textMask = (mask and 16) != 0,
                erasePreview = (mask and 32) != 0,
            )
        }

        fun save(prefs: android.content.SharedPreferences, layers: BoundaryDebugLayers) {
            val mask = (if (layers.ocr) 1 else 0) or
                (if (layers.merge) 2 else 0) or
                (if (layers.interior) 4 else 0) or
                (if (layers.protection) 8 else 0) or
                (if (layers.textMask) 16 else 0) or
                (if (layers.erasePreview) 32 else 0)
            prefs.edit().putInt(PREF_KEY_LAYERS, mask).apply()
        }
    }
}

/** UI-confined session state. Workers may finish after cancellation; only the current ticket publishes. */
internal class BoundaryDebugSession<D, T> private constructor(
    scope: CoroutineScope,
    private val data: D,
    private val isCurrent: () -> Boolean,
    private val render: suspend (D, BoundaryDebugLayers) -> T,
    private val publish: (T) -> Unit,
    private val discard: (T) -> Unit,
    private val onFailure: (Exception) -> Unit,
    dispose: (D) -> Unit
) {
    private val lifetime = SupervisorJob(scope.coroutineContext[Job])
    private val workers = CoroutineScope(scope.coroutineContext + lifetime)
    private var revision = 0L
    private var rendering: Job? = null
    private var closed = false

    init { lifetime.invokeOnCompletion { dispose(data) } }

    fun select(layers: BoundaryDebugLayers) {
        if (closed || !isCurrent()) { close(); return }
        val ticket = ++revision
        rendering?.cancel()
        rendering = workers.launch {
            // Keep the value reachable if withContext discards a result on cancellation.
            var pending: T? = null
            var delivered = false
            try {
                withContext(Dispatchers.Default) { pending = render(data, layers) }
                ensureActive()
                if (!closed && revision == ticket && isCurrent()) {
                    @Suppress("UNCHECKED_CAST")
                    publish(pending as T)
                    delivered = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                // Allocation failure in the detached composition worker must use the same recoverable path as a frame failure.
                failCurrent(ticket, IllegalStateException("Insufficient memory for boundary debug composition", e))
            } catch (e: Exception) {
                failCurrent(ticket, e)
            } finally {
                if (!delivered) pending?.let(discard)
            }
        }
    }

    private fun failCurrent(ticket: Long, error: Exception) {
        if (!closed && revision == ticket && isCurrent()) {
            try { onFailure(error) } finally { close() }
        }
    }

    fun close() {
        if (closed) return
        closed = true; revision++
        lifetime.cancel()
    }
    suspend fun awaitIdle() { lifetime.children.toList().joinAll() }
    suspend fun awaitClosed() { lifetime.join() }
    companion object {
        suspend fun <D, T> start(scope: CoroutineScope, enabled: Boolean, isCurrent: () -> Boolean,
                                prepare: suspend () -> D, render: suspend (D, BoundaryDebugLayers) -> T,
                                publish: (T) -> Unit, discard: (T) -> Unit = {}, dispose: (D) -> Unit = {},
                                onFailure: (Exception) -> Unit = {},
                                initialLayers: BoundaryDebugLayers = BoundaryDebugLayers.DEFAULT): BoundaryDebugSession<D, T>? {
            if (!enabled || !isCurrent()) return null
            var prepared: D? = null
            var transferred = false
            try {
                withContext(Dispatchers.Default) { prepared = prepare() }
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return null
                @Suppress("UNCHECKED_CAST")
                val session = BoundaryDebugSession(scope, prepared as D, isCurrent, render, publish, discard, onFailure, dispose)
                transferred = true
                session.select(initialLayers)
                return session
            } finally {
                if (!transferred) prepared?.let(dispose)
            }
        }
    }
}
