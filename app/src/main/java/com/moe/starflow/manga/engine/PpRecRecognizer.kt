package com.moe.starflow.manga.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.moe.starflow.R
import com.moe.starflow.manga.types.RecResult
import com.moe.starflow.utils.LogCollector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.WeakHashMap
import kotlin.math.ceil

/** PP recognition using reusable, caller-owned ORT output buffers instead of Java tensor copies. */
internal object PpRecRecognizer {
    internal data class OutputShape(val name: String, val seqLen: Int, val classes: Int)
    // Shape depends on the model session and normalized width. Never retain released sessions.
    private val shapes = WeakHashMap<OrtSession, MutableMap<Int, OutputShape>>()

    internal inline fun <T> withMemoryGuard(context: Context, tag: String, stage: String = "OCR", block: () -> T): T = try {
        PpRecBatching.guard(stage) { block() }
    } catch (e: OcrMemoryException) {
        if (!e.logged) logAllocationFailure(tag, e)
        val message = context.getString(R.string.error_ocr_memory)
        if (e.message == message) throw e
        throw OcrMemoryException(e.diagnostic, e, message).also { it.logged = true }
    }

    /** Same allocation guard for OCR routes that suspend while a native call is in progress. */
    internal suspend fun <T> withMemoryGuardSuspend(
        context: Context,
        tag: String,
        stage: String,
        block: suspend () -> T,
    ): T = try {
        block()
    } catch (e: OcrMemoryException) {
        if (!e.logged) logAllocationFailure(tag, e)
        val message = context.getString(R.string.error_ocr_memory)
        if (e.message == message) throw e
        throw OcrMemoryException(e.diagnostic, e, message).also { it.logged = true }
    } catch (e: OutOfMemoryError) {
        val failure = OcrMemoryException("$stage: memory allocation failed", e)
        logAllocationFailure(tag, failure)
        throw OcrMemoryException(failure.diagnostic, failure, context.getString(R.string.error_ocr_memory))
            .also { it.logged = true }
    } catch (e: OrtException) {
        if (!PpRecBatching.isAllocationFailure(e.message)) throw e
        val failure = OcrMemoryException("$stage: ORT memory allocation failed: ${e.message}", e)
        logAllocationFailure(tag, failure)
        throw OcrMemoryException(failure.diagnostic, failure, context.getString(R.string.error_ocr_memory))
            .also { it.logged = true }
    }

    fun logAllocationFailure(tag: String, error: OcrMemoryException) {
        val runtime = Runtime.getRuntime()
        LogCollector.e(tag, "${error.diagnostic}; heapMax=${runtime.maxMemory()} " +
            "heapAllocated=${runtime.totalMemory()} heapFree=${runtime.freeMemory()}", error)
        error.logged = true
    }

    fun recognize(
        env: OrtEnvironment,
        session: OrtSession,
        images: List<Bitmap>,
        dict: List<String>,
        maxBatch: Int,
        tag: String,
    ): List<RecResult> {
        val widths = images.map { PpRecBatching.normalizedWidth(it.width, it.height) }
        var reusableInput: FloatBuffer? = null
        var reusableOutput: FloatBuffer? = null
        var ctcRowScratch: FloatArray? = null
        var preMs = 0L
        var ortMs = 0L
        var ctcMs = 0L
        var batchCalls = 0
        var probeCalls = 0
        fun ensureScratch(classes: Int): FloatArray =
            ctcRowScratch?.takeIf { it.size >= classes } ?: FloatArray(classes).also { ctcRowScratch = it }

        val results = PpRecBatching.recognize(widths, maxBatch,
            onAllocationFailure = { error, _, _ ->
                // Called for recovered retries too, so the original allocator error is not lost.
                reusableInput = null
                reusableOutput = null
                logAllocationFailure(tag, error)
            },
        ) { indices, width ->
            OcrExecution.checkCancellation()
            var stage = "input allocation bytes=${PpRecBatching.inputBytes(width, indices.size)}"
            PpRecBatching.guard({ "$stage width=$width batch=${indices.size}" }) {
                val sampleElements = Math.toIntExact(PpRecBatching.inputBytes(width, 1) / 4)
                val elements = Math.multiplyExact(sampleElements, indices.size)
                val buffer = reusableInput?.takeIf { it.capacity() >= elements } ?: directFloats(elements)
                    .also { reusableInput = it }
                buffer.clear()
                buffer.limit(elements)
                stage = "input preprocessing"
                val tPre = System.currentTimeMillis()
                val pixels = IntArray(Math.multiplyExact(width, PpRecBatching.HEIGHT))
                indices.forEach { fillInput(images[it], width, buffer, pixels) }
                buffer.flip()
                preMs += System.currentTimeMillis() - tPre

                stage = "output shape discovery"
                var probeFirstResult: RecResult? = null
                val shape = synchronized(shapes) { shapes[session]?.get(width) } ?: run {
                    // Discover dynamic dimensions once and immediately decode sample 0 from the probe
                    // output so we never waste a full redundant inference on the first sample.
                    probeCalls++
                    val probeBuffer = buffer.duplicate().apply { position(0); limit(sampleElements) }
                    OnnxTensor.createTensor(env, probeBuffer, longArrayOf(1, 3, 48, width.toLong())).use { probe ->
                        val tProbe = System.currentTimeMillis()
                        OcrExecution.run(session, mapOf("x" to probe)).use { result ->
                            ortMs += System.currentTimeMillis() - tProbe
                            session.outputNames.asSequence().mapNotNull { name ->
                                (result.get(name).orElse(null) as? OnnxTensor)?.let { output ->
                                    val dims = output.info.shape
                                    require(dims.size == 3 && dims[0] == 1L) {
                                        "Invalid PP output shape: ${dims.contentToString()}"
                                    }
                                    val discovered = OutputShape(name, Math.toIntExact(dims[1]), Math.toIntExact(dims[2]))
                                        .also { require(it.seqLen > 0 && it.classes > 0) }
                                    val tCtc = System.currentTimeMillis()
                                    probeFirstResult = PpRecCtcDecoder.decode(
                                        output.floatBuffer, 0, discovered.seqLen, discovered.classes, dict,
                                        ensureScratch(discovered.classes),
                                    )
                                    ctcMs += System.currentTimeMillis() - tCtc
                                    discovered
                                }
                            }.firstOrNull() ?: error("PP recognition returned no tensor")
                        }
                    }.also { synchronized(shapes) { shapes.getOrPut(session) { mutableMapOf() }[width] = it } }
                }

                val firstDecoded = probeFirstResult
                if (firstDecoded != null && indices.size == 1) {
                    return@guard PpRecBatching.BatchOutput(shape.seqLen, shape.classes, listOf(firstDecoded))
                }

                val runCount = if (firstDecoded != null) indices.size - 1 else indices.size
                val runInputBuffer = if (firstDecoded != null) {
                    buffer.duplicate().apply { position(sampleElements); limit(elements) }.slice()
                } else {
                    buffer
                }
                stage = "input tensor creation"
                OnnxTensor.createTensor(env, runInputBuffer, longArrayOf(runCount.toLong(), 3, 48, width.toLong())).use { input ->
                    val outputElements = Math.toIntExact(Math.multiplyExact(
                        runCount.toLong(), Math.multiplyExact(shape.seqLen.toLong(), shape.classes.toLong())))
                    stage = "output allocation shape=[$runCount,${shape.seqLen},${shape.classes}] bytes=${outputElements.toLong() * 4}"
                    val predictions = reusableOutput?.takeIf { it.capacity() >= outputElements } ?: directFloats(outputElements)
                        .also { reusableOutput = it }
                    predictions.clear()
                    predictions.limit(outputElements)
                    OnnxTensor.createTensor(env, predictions,
                        longArrayOf(runCount.toLong(), shape.seqLen.toLong(), shape.classes.toLong())).use { output ->
                        stage = "recognition inference shape=[$runCount,${shape.seqLen},${shape.classes}] outputBytes=${outputElements.toLong() * 4}"
                        batchCalls++
                        val tOrt = System.currentTimeMillis()
                        OcrExecution.run(session, mapOf("x" to input), mapOf(shape.name to output)).use {
                            ortMs += System.currentTimeMillis() - tOrt
                            // ORT writes directly into predictions. Result does not own pinned output;
                            // the surrounding use closes its tensor exactly once, after decoding.
                            stage = "CTC decoding"
                            val tCtc = System.currentTimeMillis()
                            val scratch = ensureScratch(shape.classes)
                            val decoded = ArrayList<RecResult>(indices.size)
                            if (firstDecoded != null) decoded.add(firstDecoded)
                            for (i in 0 until runCount) {
                                decoded.add(PpRecCtcDecoder.decode(predictions, i, shape.seqLen, shape.classes, dict, scratch))
                            }
                            ctcMs += System.currentTimeMillis() - tCtc
                            PpRecBatching.BatchOutput(shape.seqLen, shape.classes, decoded)
                        }
                    }
                }
            }
        }
        LogCollector.d(tag, "rec 细分: imgs=${images.size} batches=$batchCalls probes=$probeCalls pre=${preMs}ms ort=${ortMs}ms ctc=${ctcMs}ms")
        return results
    }

    private fun directFloats(elements: Int): FloatBuffer = ByteBuffer
        .allocateDirect(Math.toIntExact(elements.toLong() * 4)).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun fillInput(bitmap: Bitmap, paddedWidth: Int, buffer: FloatBuffer, pixels: IntArray) {
        val width = ceil(48.0 * bitmap.width / bitmap.height).toInt().coerceIn(1, paddedWidth)
        val resized = Bitmap.createScaledBitmap(bitmap, width, 48, true)
        try {
            resized.getPixels(pixels, 0, width, 0, 0, width, 48)
            for (channel in 0 until 3) {
                val shift = 16 - channel * 8
                for (y in 0 until 48) {
                    for (x in 0 until paddedWidth) {
                        val value = if (x < width) {
                            val pixel = ((pixels[y * width + x] shr shift) and 255) / 255f
                            (pixel - 0.5f) / 0.5f
                        } else 0f
                        buffer.put(value)
                    }
                }
            }
        } finally {
            if (resized !== bitmap) resized.recycle()
        }
    }
}
