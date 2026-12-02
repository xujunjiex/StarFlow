package com.moe.starflow.mangaimport.translate

import android.content.Context
import android.graphics.Bitmap
import com.moe.starflow.manga.render.erase.EraseSnapshotCodec
import com.moe.starflow.manga.render.erase.EraseSnapshotPlanner
import com.moe.starflow.manga.render.erase.PersistedEraseSnapshot
import com.moe.starflow.manga.render.erase.PrecomputedErasePlan
import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.utils.LogCollector
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.WeakHashMap

/** Controller-owned geometry and erase snapshot binding. Close drops RAM; new OCR/deletion also revoke private evidence.
 * Source Bitmaps are borrowed for hashing/planning and are never retained or recycled here. */
internal class ReaderEraseSession(private val storageDirectory: File? = null) {
    private data class Bound(val payloadHash: String, val digest: String, val geometry: List<OriginalTextGeometry?>)
    private val storage=storageDirectory?.let(::ReaderEraseGeometryStore)
    private val lock = Any()
    private val diskWriteLock = Any()
    private val pages = object : LinkedHashMap<Int, Bound>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Bound>?): Boolean =
            size > MAX_GEOMETRY_CACHE_PAGES
    }
    private val snapshots = LinkedHashMap<Int, PersistedEraseSnapshot>(16, 0.75f, true)
    private var snapshotCacheBytes = 0L
    private val digests = WeakHashMap<Bitmap, String>()
    private val epochs = HashMap<Int,Long>()
    private var serial=0L
    private var cacheEpoch = 0L

    companion object {
        private const val MAX_GEOMETRY_CACHE_PAGES = 64
        const val MAX_SNAPSHOT_CACHE_BYTES = 20L * 1024 * 1024
    }

    private fun snapshotBytes(snapshot: PersistedEraseSnapshot): Long =
        snapshot.entries.sumOf { e ->
            (e.interior?.size?.toLong() ?: 0L) +
                (e.textMask?.size?.toLong() ?: 0L) +
                (e.filledTextColors?.size?.toLong() ?: 0L) * 4L
        }

    private fun putSnapshotLocked(page: Int, snapshot: PersistedEraseSnapshot) {
        snapshots.remove(page)?.let { old -> snapshotCacheBytes -= snapshotBytes(old) }
        val size = snapshotBytes(snapshot)
        if (size > MAX_SNAPSHOT_CACHE_BYTES) return
        while (snapshotCacheBytes + size > MAX_SNAPSHOT_CACHE_BYTES && snapshots.isNotEmpty()) {
            val it = snapshots.entries.iterator()
            val eldest = it.next()
            snapshotCacheBytes -= snapshotBytes(eldest.value)
            it.remove()
        }
        snapshots[page] = snapshot
        snapshotCacheBytes += size
    }

    private fun removeSnapshotLocked(page: Int) {
        snapshots.remove(page)?.let { old -> snapshotCacheBytes -= snapshotBytes(old) }
    }

    private fun snapshotFile(page: Int): File? {
        require(page >= 0)
        return storageDirectory?.let { File(it, "$page.erase") }
    }

    fun token(page:Int):Long = synchronized(lock) { epochs.getOrPut(page) { ++serial } }
    fun hasGeometry(page:Int):Boolean {
        if (synchronized(lock) { pages.containsKey(page) }) return true
        return storage?.exists(page) == true
    }
    fun hasSnapshot(page:Int):Boolean {
        if (synchronized(lock) { snapshots.containsKey(page) }) return true
        return snapshotFile(page)?.let(EraseSnapshotCodec::exists) == true
    }
    fun begin(page:Int):Long {
        val next = synchronized(lock) {
            pages.remove(page)
            removeSnapshotLocked(page)
            cacheEpoch++
            val token = ++serial
            epochs[page] = token
            token
        }
        synchronized(diskWriteLock) {
            storage?.delete(page)
            snapshotFile(page)?.let(EraseSnapshotCodec::delete)
        }
        return next
    }

    fun commit(page: Int, payload: String?, bubbles: List<TranslatedBubble>, source: Bitmap,
               epoch:Long=token(page),check:()->Unit={}):Boolean =
        commitInternal(page, payload, bubbles, source, epoch, check, precomputedDigest = null)

    private fun commitInternal(
        page: Int,
        payload: String?,
        bubbles: List<TranslatedBubble>,
        source: Bitmap,
        epoch: Long,
        check: () -> Unit,
        precomputedDigest: String?
    ): Boolean {
        check()
        synchronized(lock) {
            if (epochs.getOrPut(page) { ++serial } != epoch) return false
            pages.remove(page)
        }
        if (payload == null || bubbles.none { it.originalGeometry != null }) {
            synchronized(diskWriteLock) { storage?.delete(page) }
            return false
        }
        val sources=bubbles.mapNotNull { it.originalGeometry?.source }
        val frame=sources.first()
        if(sources.any { it!==frame } || frame.width!=source.width || frame.height!=source.height) {
            synchronized(diskWriteLock) { storage?.delete(page) }
            return false
        }
        val payloadHash = ReaderEraseGeometryStore.hash(payload)
        val pixelDigest = precomputedDigest ?: digest(source, check)
        val bound = Bound(payloadHash, pixelDigest, bubbles.map { it.originalGeometry })
        val committed = synchronized(diskWriteLock) {
            if (synchronized(lock) { epochs[page] != epoch }) return false
            storage?.delete(page)
            try {
                storage?.write(page, ReaderEraseGeometryStore.Record(bound.payloadHash, bound.digest, bound.geometry), check)
                check()
            } catch (cancelled: java.util.concurrent.CancellationException) {
                storage?.delete(page)
                throw cancelled
            } catch (error: Exception) {
                // An optional evidence write must not discard already translated text.
                LogCollector.w("ReaderErase", "Geometry persistence failed page=$page: ${error.javaClass.simpleName}")
            }
            if (synchronized(lock) { epochs[page] != epoch }) {
                storage?.delete(page)
                false
            } else {
                true
            }
        }
        if (!committed) return false
        synchronized(lock) {
            if (epochs[page] == epoch) {
                pages[page] = bound
            }
        }
        return true
    }

    /**
     * 翻译流水线完成时调用：一次性计算气泡 Mask + 擦除计划 + 填充像素并持久化到 `<page>.erase`。
     * 后续正常查看页面只读取该快照贴回像素，不再实时跑模型或边界/扩散算法，也不受后续设置开关变更影响。
     */
    fun commitTranslation(
        context: Context,
        page: Int,
        payload: String?,
        bubbles: List<TranslatedBubble>,
        source: Bitmap,
        eraseMode: Int,
        bubbleModel: Boolean,
        epoch: Long = token(page),
        precomputed: PrecomputedErasePlan? = null,
        check: () -> Unit = {}
    ): PersistedEraseSnapshot? {
        check()
        val startCacheEpoch = synchronized(lock) {
            if (epochs.getOrPut(page) { ++serial } != epoch) return null
            removeSnapshotLocked(page)
            cacheEpoch
        }
        if (payload == null) {
            commitInternal(page, null, bubbles, source, epoch, check, precomputedDigest = null)
            synchronized(diskWriteLock) { snapshotFile(page)?.let(EraseSnapshotCodec::delete) }
            return null
        }
        val pixelHash = digest(source, check)
        commitInternal(page, payload, bubbles, source, epoch, check, precomputedDigest = pixelHash)
        synchronized(diskWriteLock) { snapshotFile(page)?.let(EraseSnapshotCodec::delete) }

        val payloadHash = ReaderEraseGeometryStore.hash(payload)
        val snapshot = precomputed?.takeIf {
            it.requestedEraseMode == eraseMode &&
                it.bubbleModel == bubbleModel &&
                it.sourceWidth == source.width &&
                it.sourceHeight == source.height
        }?.let { plan ->
            EraseSnapshotPlanner.bindFinalBubbles(plan, bubbles, payloadHash, pixelHash)
        } ?: EraseSnapshotPlanner.compute(
            context = context,
            sourceBitmap = source,
            regions = bubbles,
            eraseMode = eraseMode,
            bubbleModel = bubbleModel,
            payloadHash = payloadHash,
            pixelHash = pixelHash,
            pageKey = "reader-page:$page:$pixelHash",
            check = check
        )
        val written = synchronized(diskWriteLock) {
            if (synchronized(lock) { epochs[page] != epoch }) return null
            try {
                snapshotFile(page)?.let { file ->
                    val parent = file.parentFile
                    if (parent == null || ((parent.exists() || parent.mkdirs()) && parent.isDirectory)) {
                        EraseSnapshotCodec.write(file, snapshot, check)
                    }
                }
                check()
            } catch (cancelled: java.util.concurrent.CancellationException) {
                snapshotFile(page)?.let(EraseSnapshotCodec::delete)
                throw cancelled
            } catch (error: Exception) {
                LogCollector.w("ReaderErase", "Erase snapshot persistence failed page=$page: ${error.javaClass.simpleName}")
            }
            if (synchronized(lock) { epochs[page] != epoch }) {
                snapshotFile(page)?.let(EraseSnapshotCodec::delete)
                false
            } else {
                true
            }
        }
        if (!written) return null
        synchronized(lock) {
            if (epochs[page] == epoch && cacheEpoch == startCacheEpoch) {
                putSnapshotLocked(page, snapshot)
            }
        }
        return snapshot
    }

    /** 一次像素哈希同时校验几何 `.bin` 与预计算擦除 `.erase`，避免在锁内解压和重复全图哈希。 */
    fun restoreForRender(
        page: Int,
        payload: String?,
        bubbles: List<TranslatedBubble>,
        source: Bitmap,
        check: () -> Unit = {}
    ): Pair<List<TranslatedBubble>, PersistedEraseSnapshot?> {
        check()
        if (payload == null) {
            return bubbles.map { check(); it.copy(originalGeometry = null) } to null
        }
        val (pageEpoch, startCacheEpoch, memBound, memSnap) = synchronized(lock) {
            arrayOf<Any?>(epochs[page], cacheEpoch, pages[page], snapshots[page])
        }.let {
            @Suppress("UNCHECKED_CAST")
            RestoreLookup(it[0] as Long?, it[1] as Long, it[2] as Bound?, it[3] as PersistedEraseSnapshot?)
        }
        val expectedPayloadHash = ReaderEraseGeometryStore.hash(payload)
        var loadedBound = memBound
        if (loadedBound == null) {
            loadedBound = storage?.read(page, check)?.let { Bound(it.payloadHash, it.pixelHash, it.geometry) }
            if (loadedBound != null) {
                synchronized(lock) {
                    if (epochs[page] == pageEpoch && cacheEpoch == startCacheEpoch && !pages.containsKey(page)) {
                        pages[page] = loadedBound
                    }
                }
            }
        }
        var loadedSnap = memSnap
        if (loadedSnap == null) {
            loadedSnap = snapshotFile(page)?.let { EraseSnapshotCodec.read(it, check) }
            if (loadedSnap != null) {
                synchronized(lock) {
                    if (epochs[page] == pageEpoch && cacheEpoch == startCacheEpoch && !snapshots.containsKey(page)) {
                        putSnapshotLocked(page, loadedSnap)
                    }
                }
            }
        }
        if (loadedBound == null && loadedSnap == null) {
            return bubbles.map { check(); it.copy(originalGeometry = null) } to null
        }
        val boundMetaOk = loadedBound != null &&
            loadedBound.payloadHash == expectedPayloadHash &&
            loadedBound.geometry.size == bubbles.size
        val snapMetaOk = loadedSnap != null &&
            loadedSnap.payloadHash == expectedPayloadHash &&
            loadedSnap.sourceWidth == source.width &&
            loadedSnap.sourceHeight == source.height &&
            (loadedSnap.entries.isEmpty() || loadedSnap.entries.size == bubbles.size)
        if (!boundMetaOk && !snapMetaOk) {
            return bubbles.map { check(); it.copy(originalGeometry = null) } to null
        }
        val pixelDigest = digest(source, check)
        val restoredBubbles = if (boundMetaOk && loadedBound!!.digest == pixelDigest) {
            bubbles.mapIndexed { i, b -> check(); b.copy(originalGeometry = loadedBound.geometry[i]) }
        } else {
            bubbles.map { check(); it.copy(originalGeometry = null) }
        }
        val restoredSnap = if (snapMetaOk && loadedSnap!!.pixelHash == pixelDigest) loadedSnap else null
        return restoredBubbles to restoredSnap
    }

    private data class RestoreLookup(
        val pageEpoch: Long?,
        val cacheEpoch: Long,
        val bound: Bound?,
        val snap: PersistedEraseSnapshot?
    )

    fun restore(page: Int, payload: String?, bubbles: List<TranslatedBubble>, source: Bitmap,
                check:()->Unit={}): List<TranslatedBubble> {
        check()
        if (payload == null) return bubbles.map { check(); it.copy(originalGeometry = null) }
        val (pageEpoch, startCacheEpoch, memBound) = synchronized(lock) {
            Triple(epochs[page], cacheEpoch, pages[page])
        }
        val bound = memBound ?: storage?.read(page, check)?.let { rec ->
            Bound(rec.payloadHash, rec.pixelHash, rec.geometry).also { loaded ->
                synchronized(lock) {
                    if (epochs[page] == pageEpoch && cacheEpoch == startCacheEpoch && !pages.containsKey(page)) {
                        pages[page] = loaded
                    }
                }
            }
        }
        val valid = bound != null &&
            bound.payloadHash == ReaderEraseGeometryStore.hash(payload) &&
            bound.geometry.size == bubbles.size &&
            bound.digest == digest(source, check)
        return bubbles.mapIndexed { i, b -> check(); b.copy(originalGeometry = if (valid) bound!!.geometry[i] else null) }
    }

    fun restoreSnapshot(
        page: Int,
        payload: String?,
        bubblesCount: Int,
        source: Bitmap,
        check: () -> Unit = {}
    ): PersistedEraseSnapshot? {
        check()
        if (payload == null) return null
        val (pageEpoch, startCacheEpoch, memSnap) = synchronized(lock) {
            Triple(epochs[page], cacheEpoch, snapshots[page])
        }
        val snap = memSnap ?: snapshotFile(page)?.let { file ->
            EraseSnapshotCodec.read(file, check)?.also { loaded ->
                synchronized(lock) {
                    if (epochs[page] == pageEpoch && cacheEpoch == startCacheEpoch && !snapshots.containsKey(page)) {
                        putSnapshotLocked(page, loaded)
                    }
                }
            }
        } ?: return null
        val valid = snap.payloadHash == ReaderEraseGeometryStore.hash(payload) &&
            snap.sourceWidth == source.width &&
            snap.sourceHeight == source.height &&
            (snap.entries.isEmpty() || snap.entries.size == bubblesCount) &&
            snap.pixelHash == digest(source, check)
        return if (valid) snap else null
    }

    fun invalidate(page: Int) {
        synchronized(lock) {
            pages.remove(page)
            removeSnapshotLocked(page)
            cacheEpoch++
            epochs[page] = ++serial
        }
        synchronized(diskWriteLock) {
            storage?.delete(page)
            snapshotFile(page)?.let(EraseSnapshotCodec::delete)
        }
    }

    fun clearRamCaches() {
        synchronized(lock) {
            cacheEpoch++
            pages.clear()
            snapshots.clear()
            snapshotCacheBytes = 0L
            digests.clear()
        }
    }

    /** Reader close releases decoded evidence; authorized chapter work keeps its captured epoch. */
    fun clear() { clearRamCaches() }
    /** Controller shutdown revokes all in-flight work, but leaves committed private evidence. */
    fun revokeAll() {
        synchronized(lock) {
            cacheEpoch++
            pages.clear()
            snapshots.clear()
            snapshotCacheBytes = 0L
            digests.clear()
            epochs.clear()
            serial++
        }
    }

    private fun digest(source: Bitmap,check:()->Unit): String {
        // Mutable caller-owned test/source images cannot reuse an earlier pixel digest.
        if (!source.isMutable) {
            synchronized(lock) { digests[source] }?.let { return it }
        }
        val w = source.width
        val h = source.height
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ByteBuffer.allocate(8).putInt(w).putInt(h).array())
        if (w > 0 && h > 0) {
            val rowsPerStrip = (262_144 / w).coerceIn(1, 64)
            val pixels = IntArray(w * rowsPerStrip)
            val bytes = ByteArray(w * rowsPerStrip * 4)
            val ints = ByteBuffer.wrap(bytes).asIntBuffer()
            var y = 0
            while (y < h) {
                if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
                val countRows = minOf(rowsPerStrip, h - y)
                val countPixels = w * countRows
                source.getPixels(pixels, 0, w, 0, y, w, countRows)
                for (r in 0 until countRows) check()
                ints.clear()
                ints.put(pixels, 0, countPixels)
                md.update(bytes, 0, countPixels * 4)
                y += countRows
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }.also {
            if (!source.isMutable) {
                synchronized(lock) { digests[source] = it }
            }
        }
    }
}
