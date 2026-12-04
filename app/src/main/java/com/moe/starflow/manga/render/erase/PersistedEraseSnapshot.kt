package com.moe.starflow.manga.render.erase

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.AtomicFile
import com.moe.starflow.manga.types.BubbleRegion
import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.utils.LogCollector
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater

/**
 * 单个气泡在翻译阶段定稿并持久化的擦除补丁。
 *
 * - 仅保存被擦除文字笔画的掩膜 [textMask]、气泡内部掩膜 [interior]、排版候选框 [layoutCandidates]
 *   以及已算好的填充颜色（快速模式存单个 [backgroundColor]；精细模式只存 `textMask == 1` 像素对应的 [filledTextColors]）。
 */
internal data class PersistedEraseEntry(
    val regionIndex: Int,
    val reason: EraseRefusal,
    val roi: BoundaryRoi? = null,
    val backgroundColor: Int = 0,
    val unframed: Boolean = false,
    val layoutCandidates: List<BoundaryRoi> = emptyList(),
    val interior: ByteArray? = null,
    val textMask: ByteArray? = null,
    val filledTextColors: IntArray? = null
) {
    val accepted: Boolean get() = reason == EraseRefusal.ACCEPTED

    fun toPlanEntry(): ErasePlanEntry {
        if (!accepted || roi == null || interior == null || textMask == null ||
            interior.size != roi.area || textMask.size != roi.area
        ) {
            return ErasePlanEntry(
                regionIndex = regionIndex,
                frameId = null,
                groupId = regionIndex,
                roi = roi,
                reason = if (accepted) EraseRefusal.BOUNDARY_REJECTED else reason
            )
        }
        // 直接携带紧凑前景颜色切片与状态标记，渲染时按行流式提交，避免按每个 ROI 膨胀分配稠密 IntArray
        return ErasePlanEntry(
            regionIndex = regionIndex,
            frameId = null,
            groupId = regionIndex,
            roi = roi,
            reason = EraseRefusal.ACCEPTED,
            boundaryReason = BoundaryReason.ACCEPTED,
            boundaryConfidence = BoundaryConfidence.HIGH,
            glyphConfidence = BoundaryConfidence.HIGH,
            interior = interior,
            textMask = textMask,
            backgroundColor = backgroundColor,
            layoutCandidates = layoutCandidates,
            unframed = unframed,
            precomputedFill = null,
            precomputedCompactColors = filledTextColors,
            hasPrecomputedFill = true
        )
    }

    fun translatedBy(dx: Int, dy: Int): PersistedEraseEntry = copy(
        roi = roi?.let { BoundaryRoi(it.left + dx, it.top + dy, it.right + dx, it.bottom + dy) },
        layoutCandidates = layoutCandidates.map {
            BoundaryRoi(it.left + dx, it.top + dy, it.right + dx, it.bottom + dy)
        }
    )
}

/**
 * 单页在翻译流水线阶段定稿的完整擦除快照。
 *
 * 翻译完成时把当时生效的 [eraseMode]（0=未擦除 / 1=快速 / 2=精细）、[bubbleModel] 及所有气泡的擦除填充像素
 * 一起冻结落盘；之后正常查看该页直接贴回预计算像素并绘制译文，不再受设置开关变更影响，只有重新翻译才覆盖。
 */
internal data class PersistedEraseSnapshot(
    val payloadHash: String,
    val pixelHash: String,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val eraseMode: Int,
    val bubbleModel: Boolean,
    val entries: List<PersistedEraseEntry>
) {
    fun toErasePagePlan(): ErasePagePlan? {
        if (eraseMode == EraserFactory.MODE_OFF || entries.isEmpty()) return null
        val planEntries = entries.map { it.toPlanEntry() }
        return ErasePagePlan(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            entries = planEntries,
            boundaryPage = BoundaryPage(emptyList(), 0L, 0, 0L)
        )
    }

    fun translatedBy(dx: Int, dy: Int, fullWidth: Int, fullHeight: Int): PersistedEraseSnapshot = copy(
        sourceWidth = fullWidth,
        sourceHeight = fullHeight,
        entries = entries.map { it.translatedBy(dx, dy) }
    )
}

/**
 * 云端 API 飞行期间基于 OCR 几何提前算好的整页擦除规划。
 * 待译文返回后仅按最终气泡顺序重排 `regionIndex` 并校验非空译文后直接落盘，
 * 把 300–600ms 的 BubblePop + 掩膜/填色计算藏进网络 RTT。
 */
internal data class PrecomputedErasePlan(
    val requestedEraseMode: Int,
    val resolvedEraseMode: Int,
    val bubbleModel: Boolean,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val sourceGeometries: List<OriginalTextGeometry?>,
    val sourceRects: List<Rect>,
    val entries: List<PersistedEraseEntry>,
)

/**
 * 翻译流水线阶段的擦除快照计算器。
 */
internal object EraseSnapshotPlanner {

    /**
     * 在 OCR 结束、云端翻译请求在途时预先计算整页气泡擦除补丁（不写磁盘、不依赖译文文本）。
     */
    fun precomputeFromOcr(
        context: Context,
        sourceBitmap: Bitmap,
        ocrBubbles: List<BubbleRegion>,
        eraseMode: Int,
        bubbleModel: Boolean,
        pageKey: String,
        showToastOnFailure: Boolean = true,
        edgeConfig: EraseEdgeConfig = EraserFactory.edgeConfigFromPrefs(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        ),
        check: () -> Unit = {},
    ): PrecomputedErasePlan? {
        check()
        if (sourceBitmap.isRecycled || eraseMode == EraserFactory.MODE_OFF || ocrBubbles.isEmpty()) return null
        if (ocrBubbles.none { it.originalGeometry != null }) return null
        val placeholderRegions = ocrBubbles.map { bubble ->
            TranslatedBubble(
                rect = bubble.rect,
                originalText = "",
                translatedText = "placeholder",
                backgroundColor = Color.TRANSPARENT,
                fontSize = bubble.fontSize,
                direction = bubble.direction,
                angle = bubble.angle,
                centerX = bubble.centerX,
                centerY = bubble.centerY,
                balloonRect = bubble.balloonRect,
                originalGeometry = bubble.originalGeometry,
            )
        }
        val snapshot = compute(
            context = context,
            sourceBitmap = sourceBitmap,
            regions = placeholderRegions,
            eraseMode = eraseMode,
            bubbleModel = bubbleModel,
            payloadHash = "precompute",
            pixelHash = "precompute",
            pageKey = pageKey,
            showToastOnFailure = showToastOnFailure,
            edgeConfig = edgeConfig,
            check = check,
        )
        return PrecomputedErasePlan(
            requestedEraseMode = eraseMode,
            resolvedEraseMode = snapshot.eraseMode,
            bubbleModel = bubbleModel,
            sourceWidth = snapshot.sourceWidth,
            sourceHeight = snapshot.sourceHeight,
            sourceGeometries = ocrBubbles.map { it.originalGeometry },
            sourceRects = ocrBubbles.map { it.rect },
            entries = snapshot.entries,
        )
    }

    /**
     * 将预计算擦除规划绑定到最终译文气泡列表：
     * - 严格按最终气泡索引重排 `regionIndex`，兼容部分失败丢泡与纯符号直通重排；
     * - 最终译文为空的气泡强制标为 [EraseRefusal.UNTRANSLATED]，绝不误擦未译气泡；
     * - 若出现未能匹配的带几何气泡则返回 null，交由调用方回落实时计算（仍复用 BubblePop 内存掩膜）。
     */
    fun bindFinalBubbles(
        precomputed: PrecomputedErasePlan,
        regions: List<TranslatedBubble>,
        payloadHash: String,
        pixelHash: String,
    ): PersistedEraseSnapshot? {
        if (precomputed.resolvedEraseMode == EraserFactory.MODE_OFF || precomputed.entries.isEmpty()) {
            return PersistedEraseSnapshot(
                payloadHash = payloadHash,
                pixelHash = pixelHash,
                sourceWidth = precomputed.sourceWidth,
                sourceHeight = precomputed.sourceHeight,
                eraseMode = EraserFactory.MODE_OFF,
                bubbleModel = precomputed.bubbleModel,
                entries = emptyList(),
            )
        }
        // 预计算阶段把全部 OCR 气泡视为“将译文占位”，若终稿存在部分失败/未译气泡，
        // 共享同一气泡物理内区的兄弟段落可能已在 solidMask 中覆盖该未译区域；
        // 返回 null 触发快速回算（复用内存中的 BubblePop 掩膜），让 untranslatedOwn 生效保护未译原文。
        if (regions.any { it.failed || it.translatedText.isBlank() }) {
            return null
        }
        val totalPre = precomputed.entries.size
        val used = BooleanArray(totalPre)
        val mapped = ArrayList<PersistedEraseEntry>(regions.size)
        for ((finalIdx, region) in regions.withIndex()) {
            if (region.failed || region.translatedText.isBlank()) {
                mapped += PersistedEraseEntry(regionIndex = finalIdx, reason = EraseRefusal.UNTRANSLATED)
                continue
            }
            val geom = region.originalGeometry
            if (geom == null) {
                mapped += PersistedEraseEntry(regionIndex = finalIdx, reason = EraseRefusal.MISSING_GEOMETRY)
                continue
            }
            var matchedIdx = -1
            if (finalIdx < totalPre && !used[finalIdx] && precomputed.sourceGeometries[finalIdx] === geom) {
                matchedIdx = finalIdx
            }
            if (matchedIdx < 0) {
                for (k in 0 until totalPre) {
                    if (!used[k] && precomputed.sourceGeometries[k] === geom) {
                        matchedIdx = k
                        break
                    }
                }
            }
            if (matchedIdx < 0) {
                for (k in 0 until totalPre) {
                    if (!used[k] && precomputed.sourceGeometries[k] == geom) {
                        matchedIdx = k
                        break
                    }
                }
            }
            if (matchedIdx < 0) {
                for (k in 0 until totalPre) {
                    if (!used[k] && precomputed.sourceRects[k] == region.rect) {
                        matchedIdx = k
                        break
                    }
                }
            }
            if (matchedIdx < 0) return null
            used[matchedIdx] = true
            mapped += precomputed.entries[matchedIdx].copy(regionIndex = finalIdx)
        }
        return PersistedEraseSnapshot(
            payloadHash = payloadHash,
            pixelHash = pixelHash,
            sourceWidth = precomputed.sourceWidth,
            sourceHeight = precomputed.sourceHeight,
            eraseMode = precomputed.resolvedEraseMode,
            bubbleModel = precomputed.bubbleModel,
            entries = mapped,
        )
    }

    fun compute(
        context: Context,
        sourceBitmap: Bitmap,
        regions: List<TranslatedBubble>,
        eraseMode: Int,
        bubbleModel: Boolean,
        payloadHash: String,
        pixelHash: String,
        pageKey: String,
        showToastOnFailure: Boolean = true,
        edgeConfig: EraseEdgeConfig = EraserFactory.edgeConfigFromPrefs(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        ),
        check: () -> Unit = {}
    ): PersistedEraseSnapshot {
        check()
        val width = sourceBitmap.width
        val height = sourceBitmap.height
        if (eraseMode == EraserFactory.MODE_OFF ||
            regions.isEmpty() ||
            regions.none { it.originalGeometry != null }
        ) {
            return PersistedEraseSnapshot(
                payloadHash = payloadHash,
                pixelHash = pixelHash,
                sourceWidth = width,
                sourceHeight = height,
                eraseMode = EraserFactory.MODE_OFF,
                bubbleModel = bubbleModel,
                entries = emptyList()
            )
        }

        val selection = BubblePopRenderHelper.resolveForBitmap(
            context = context,
            sourceBitmap = sourceBitmap,
            regions = regions,
            eraseMode = eraseMode,
            bubbleModel = bubbleModel,
            useOriginalText = false,
            complete = true,
            pageKey = pageKey,
            showToastOnFailure = showToastOnFailure,
            check = check
        )
        if (selection.eraser == null) {
            // 模型不可用/失败/空掩膜：已在翻译阶段弹过提示，本页锁定为不擦除（原始 overlay）
            return PersistedEraseSnapshot(
                payloadHash = payloadHash,
                pixelHash = pixelHash,
                sourceWidth = width,
                sourceHeight = height,
                eraseMode = EraserFactory.MODE_OFF,
                bubbleModel = bubbleModel,
                entries = emptyList()
            )
        }

        val read: (BoundaryRoi) -> IntArray = { roi ->
            IntArray(roi.area).also {
                sourceBitmap.getPixels(it, 0, roi.width, roi.left, roi.top, roi.width, roi.height)
            }
        }
        val plan = if (selection.bubbleMask != null) {
            val boundaryPage = BubblePopBoundaryAdapter.build(
                width = width,
                height = height,
                regions = regions,
                maskPage = selection.bubbleMask,
                check = check
            )
            ErasePagePlanner.planFromBoundary(
                width = width,
                height = height,
                regions = regions,
                page = boundaryPage,
                read = read,
                check = check
            )
        } else {
            ErasePagePlanner.plan(
                width = width,
                height = height,
                regions = regions,
                read = read,
                check = check
            )
        }

        val persistedEntries = plan.entries.map { entry ->
            check()
            val roi = entry.roi
            val interior = entry.interior
            val fillResult = ErasePagePlanner.fillWithMask(entry, eraseMode, edgeConfig, check)
            if (!entry.accepted || roi == null || interior == null || fillResult == null || fillResult.pixels.size != roi.area) {
                PersistedEraseEntry(
                    regionIndex = entry.regionIndex,
                    reason = if (!entry.accepted || roi == null || interior == null) entry.reason else EraseRefusal.BACKGROUND_UNPROVEN,
                    roi = roi
                )
            } else {
                val activeMask = fillResult.writeMask
                val filledRoi = fillResult.pixels
                val needPerPixelColors = eraseMode == EraserFactory.MODE_MASK || edgeConfig.featherPx > 0
                val compactColors = if (needPerPixelColors) {
                    val count = activeMask.count { it.toInt() != 0 }
                    val arr = IntArray(count)
                    var idx = 0
                    for (i in 0 until roi.area) {
                        if (activeMask[i].toInt() != 0) {
                            arr[idx++] = filledRoi[i]
                        }
                    }
                    arr
                } else null
                PersistedEraseEntry(
                    regionIndex = entry.regionIndex,
                    reason = EraseRefusal.ACCEPTED,
                    roi = roi,
                    backgroundColor = entry.backgroundColor,
                    unframed = entry.unframed,
                    layoutCandidates = entry.layoutCandidates,
                    interior = interior,
                    textMask = activeMask,
                    filledTextColors = compactColors
                )
            }
        }

        return PersistedEraseSnapshot(
            payloadHash = payloadHash,
            pixelHash = pixelHash,
            sourceWidth = width,
            sourceHeight = height,
            eraseMode = eraseMode,
            bubbleModel = bubbleModel,
            entries = persistedEntries
        )
    }
}

/**
 * [PersistedEraseSnapshot] 的二进制压缩读写器（Deflate 压缩 + SHA-256 完整性校验 + AtomicFile）。
 */
internal object EraseSnapshotCodec {

    private const val TAG = "EraseSnapshotCodec"
    private const val MAGIC = 0x45525331 // "ERS1"
    private const val VERSION = 1
    private const val MAX_ENTRIES = 16384
    private const val MAX_CANDIDATES = 32
    private const val MAX_ROI_AREA = 6_000_000
    private const val MAX_FILE_BYTES = 16L * 1024 * 1024

    fun exists(baseFile: File): Boolean =
        baseFile.exists() || File(baseFile.path + ".bak").exists()

    fun delete(baseFile: File) {
        AtomicFile(baseFile).delete()
    }

    fun write(baseFile: File, snapshot: PersistedEraseSnapshot, check: () -> Unit = {}) {
        require(snapshot.entries.size <= MAX_ENTRIES)
        baseFile.parentFile?.mkdirs()
        val atomic = AtomicFile(baseFile)
        var stream: java.io.FileOutputStream? = null
        try {
            check()
            stream = atomic.startWrite()
            val checksum = MessageDigest.getInstance("SHA-256")
            val out = DataOutputStream(DigestOutputStream(stream, checksum).buffered())
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeUTF(snapshot.payloadHash)
            out.writeUTF(snapshot.pixelHash)
            out.writeInt(snapshot.sourceWidth)
            out.writeInt(snapshot.sourceHeight)
            out.writeInt(snapshot.eraseMode)
            out.writeBoolean(snapshot.bubbleModel)
            out.writeInt(snapshot.entries.size)

            for (entry in snapshot.entries) {
                check()
                out.writeInt(entry.regionIndex)
                out.writeUTF(entry.reason.name)
                val roi = entry.roi
                val hasAcceptedPayload = entry.accepted &&
                    roi != null &&
                    entry.interior != null &&
                    entry.textMask != null &&
                    entry.interior.size == roi.area &&
                    entry.textMask.size == roi.area
                out.writeBoolean(hasAcceptedPayload)
                if (hasAcceptedPayload) {
                    roi!!
                    out.writeInt(roi.left)
                    out.writeInt(roi.top)
                    out.writeInt(roi.right)
                    out.writeInt(roi.bottom)
                    out.writeInt(entry.backgroundColor)
                    out.writeBoolean(entry.unframed)
                    val candidates = entry.layoutCandidates.take(MAX_CANDIDATES)
                    out.writeInt(candidates.size)
                    for (c in candidates) {
                        out.writeInt(c.left)
                        out.writeInt(c.top)
                        out.writeInt(c.right)
                        out.writeInt(c.bottom)
                    }
                    writeCompressedBytes(out, entry.interior!!)
                    writeCompressedBytes(out, entry.textMask!!)
                    val colors = entry.filledTextColors
                    if (colors != null && colors.isNotEmpty()) {
                        out.writeBoolean(true)
                        writeCompressedInts(out, colors)
                    } else {
                        out.writeBoolean(false)
                    }
                }
            }
            out.flush()
            check()
            stream.write(checksum.digest())
            require(stream.channel.size() <= MAX_FILE_BYTES)
            check()
            atomic.finishWrite(stream)
        } catch (error: Throwable) {
            stream?.let(atomic::failWrite)
            throw error
        }
    }

    fun read(baseFile: File, check: () -> Unit = {}): PersistedEraseSnapshot? {
        if (!exists(baseFile)) return null
        val atomic = AtomicFile(baseFile)
        return try {
            atomic.openRead().use { stream ->
                require(stream.channel.size() in 1..MAX_FILE_BYTES)
                val checksum = MessageDigest.getInstance("SHA-256")
                val checked = DigestInputStream(stream.buffered(), checksum)
                val input = DataInputStream(checked)
                require(input.readInt() == MAGIC && input.readInt() == VERSION)
                val payloadHash = input.readUTF()
                val pixelHash = input.readUTF()
                val sourceWidth = input.readInt()
                val sourceHeight = input.readInt()
                val eraseMode = input.readInt()
                val bubbleModel = input.readBoolean()
                require(sourceWidth > 0 && sourceHeight > 0)
                require(eraseMode in listOf(EraserFactory.MODE_OFF, EraserFactory.MODE_SOLID, EraserFactory.MODE_MASK))
                val entryCount = input.readInt()
                require(entryCount in 0..MAX_ENTRIES)

                val inflater = Inflater()
                val scratch = ByteArray(16 * 1024)
                val entries = try {
                    List(entryCount) {
                        check()
                        val regionIndex = input.readInt()
                        val reasonName = input.readUTF()
                        val reason = runCatching { EraseRefusal.valueOf(reasonName) }
                            .getOrDefault(EraseRefusal.BOUNDARY_REJECTED)
                        val hasPayload = input.readBoolean()
                        if (!hasPayload) {
                            PersistedEraseEntry(regionIndex = regionIndex, reason = reason)
                        } else {
                            val roi = BoundaryRoi(
                                left = input.readInt(),
                                top = input.readInt(),
                                right = input.readInt(),
                                bottom = input.readInt()
                            )
                            require(roi.width > 0 && roi.height > 0 && roi.longArea <= MAX_ROI_AREA)
                            val bg = input.readInt()
                            val unframed = input.readBoolean()
                            val candCount = input.readInt()
                            require(candCount in 0..MAX_CANDIDATES)
                            val candidates = List(candCount) {
                                BoundaryRoi(input.readInt(), input.readInt(), input.readInt(), input.readInt())
                            }
                            val interior = readCompressedBytes(input, roi.area, inflater)
                            val textMask = readCompressedBytes(input, roi.area, inflater)
                            val hasFineColors = input.readBoolean()
                            val textPixelCount = textMask.count { b -> b.toInt() != 0 }
                            val fineColors = if (hasFineColors) {
                                readCompressedInts(input, textPixelCount, inflater, scratch)
                            } else null
                            PersistedEraseEntry(
                                regionIndex = regionIndex,
                                reason = reason,
                                roi = roi,
                                backgroundColor = bg,
                                unframed = unframed,
                                layoutCandidates = candidates,
                                interior = interior,
                                textMask = textMask,
                                filledTextColors = fineColors
                            )
                        }
                    }
                } finally {
                    inflater.end()
                }
                checked.on(false)
                val expected = ByteArray(32)
                input.readFully(expected)
                require(MessageDigest.isEqual(expected, checksum.digest()) && input.read() == -1)
                PersistedEraseSnapshot(
                    payloadHash = payloadHash,
                    pixelHash = pixelHash,
                    sourceWidth = sourceWidth,
                    sourceHeight = sourceHeight,
                    eraseMode = eraseMode,
                    bubbleModel = bubbleModel,
                    entries = entries
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LogCollector.w(TAG, "丢弃损坏的擦除快照 ${baseFile.name}: ${error.javaClass.simpleName}")
            atomic.delete()
            null
        }
    }

    private fun writeCompressedBytes(out: DataOutputStream, raw: ByteArray) {
        val baos = ByteArrayOutputStream()
        DeflaterOutputStream(baos, Deflater(Deflater.BEST_SPEED)).use { it.write(raw) }
        val compressed = baos.toByteArray()
        out.writeInt(raw.size)
        out.writeInt(compressed.size)
        out.write(compressed)
    }

    private fun readCompressedBytes(input: DataInputStream, expectedSize: Int, inflater: Inflater): ByteArray {
        val rawSize = input.readInt()
        val compSize = input.readInt()
        require(rawSize == expectedSize && compSize in 1..(expectedSize * 2 + 1024))
        val compressed = ByteArray(compSize)
        input.readFully(compressed)
        val out = ByteArray(rawSize)
        inflateExactBytes(inflater, compressed, out)
        return out
    }

    private fun inflateExactBytes(inflater: Inflater, compressed: ByteArray, dst: ByteArray) {
        if (dst.isEmpty()) return
        inflater.reset()
        inflater.setInput(compressed)
        var offset = 0
        while (offset < dst.size) {
            val n = inflater.inflate(dst, offset, dst.size - offset)
            if (n > 0) {
                offset += n
            } else if (inflater.finished() || inflater.needsInput() || inflater.needsDictionary()) {
                throw java.io.EOFException("Unexpected end of compressed bytes: $offset/${dst.size}")
            }
        }
    }

    private fun writeCompressedInts(out: DataOutputStream, raw: IntArray) {
        val byteBuf = ByteBuffer.allocate(raw.size * 4)
        for (v in raw) byteBuf.putInt(v)
        val baos = ByteArrayOutputStream()
        DeflaterOutputStream(baos, Deflater(Deflater.BEST_SPEED)).use { it.write(byteBuf.array()) }
        val compressed = baos.toByteArray()
        out.writeInt(raw.size)
        out.writeInt(compressed.size)
        out.write(compressed)
    }

    private fun readCompressedInts(
        input: DataInputStream,
        expectedCount: Int,
        inflater: Inflater,
        scratch: ByteArray
    ): IntArray {
        val count = input.readInt()
        val compSize = input.readInt()
        require(count == expectedCount && count in 0..MAX_ROI_AREA && compSize in 1..(count * 8 + 1024))
        val compressed = ByteArray(compSize)
        input.readFully(compressed)
        return inflateExactInts(inflater, compressed, count, scratch)
    }

    private fun inflateExactInts(
        inflater: Inflater,
        compressed: ByteArray,
        expectedCount: Int,
        scratch: ByteArray
    ): IntArray {
        if (expectedCount == 0) return IntArray(0)
        inflater.reset()
        inflater.setInput(compressed)
        val out = IntArray(expectedCount)
        val totalBytes = expectedCount * 4
        var intPos = 0
        var carry = 0
        var bytesRead = 0
        while (intPos < expectedCount) {
            val remaining = totalBytes - bytesRead
            val maxInflate = minOf(scratch.size - carry, remaining)
            val n = inflater.inflate(scratch, carry, maxInflate)
            if (n > 0) {
                bytesRead += n
                val avail = carry + n
                val fullInts = avail / 4
                var p = 0
                for (k in 0 until fullInts) {
                    out[intPos++] = ((scratch[p].toInt() and 0xFF) shl 24) or
                        ((scratch[p + 1].toInt() and 0xFF) shl 16) or
                        ((scratch[p + 2].toInt() and 0xFF) shl 8) or
                        (scratch[p + 3].toInt() and 0xFF)
                    p += 4
                }
                val rem = avail - p
                if (rem > 0) {
                    System.arraycopy(scratch, p, scratch, 0, rem)
                }
                carry = rem
            } else if (inflater.finished() || inflater.needsInput() || inflater.needsDictionary()) {
                throw java.io.EOFException("Unexpected end of compressed ints: $intPos/$expectedCount")
            }
        }
        return out
    }
}
