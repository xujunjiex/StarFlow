package com.moe.starflow.manga.debug

import kotlinx.coroutines.*

internal enum class BoundaryDebugLayer { ALL, GEOMETRY, INTERIOR, BOUNDARY, ORIGINAL, TEXT_MASK, ERASE_PREVIEW }

/** UI-confined session state. Workers may finish after cancellation; only the current ticket publishes. */
internal class BoundaryDebugSession<D, T> private constructor(
    scope: CoroutineScope,
    private val data: D,
    private val isCurrent: () -> Boolean,
    private val render: suspend (D, BoundaryDebugLayer) -> T,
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

    fun select(layer: BoundaryDebugLayer) {
        if (closed || !isCurrent()) { close(); return }
        val ticket = ++revision
        rendering?.cancel()
        rendering = workers.launch {
            // Keep the value reachable if withContext discards a result on cancellation.
            var pending: T? = null
            var delivered = false
            try {
                withContext(Dispatchers.Default) { pending = render(data, layer) }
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
                                prepare: suspend () -> D, render: suspend (D, BoundaryDebugLayer) -> T,
                                publish: (T) -> Unit, discard: (T) -> Unit = {}, dispose: (D) -> Unit = {},
                                onFailure: (Exception) -> Unit = {}): BoundaryDebugSession<D, T>? {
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
                session.select(BoundaryDebugLayer.ALL)
                return session
            } finally {
                if (!transferred) prepared?.let(dispose)
            }
        }
    }
}
