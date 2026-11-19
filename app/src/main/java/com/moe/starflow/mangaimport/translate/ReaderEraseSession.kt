package com.moe.starflow.mangaimport.translate

import android.content.Context
import android.graphics.Bitmap
import com.moe.starflow.manga.render.erase.EraseSnapshotCodec
import com.moe.starflow.manga.render.erase.EraseSnapshotPlanner
import com.moe.starflow.manga.render.erase.PersistedEraseSnapshot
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
    private val pages = LinkedHashMap<Int, Bound>()
    private val snapshots = LinkedHashMap<Int, PersistedEraseSnapshot>()
    private val digests = WeakHashMap<Bitmap, String>()
    private val epochs = HashMap<Int,Long>()
    private var serial=0L

    private fun snapshotFile(page: Int): File? {
        require(page >= 0)
        return storageDirectory?.let { File(it, "$page.erase") }
    }

    @Synchronized fun token(page:Int):Long=epochs.getOrPut(page) { ++serial }
    @Synchronized fun hasGeometry(page:Int):Boolean=pages.containsKey(page) || storage?.exists(page)==true
    @Synchronized fun hasSnapshot(page:Int):Boolean=snapshots.containsKey(page) || snapshotFile(page)?.let(EraseSnapshotCodec::exists)==true
    @Synchronized fun begin(page:Int):Long { invalidate(page);return token(page) }

    @Synchronized fun commit(page: Int, payload: String?, bubbles: List<TranslatedBubble>, source: Bitmap,
                             epoch:Long=token(page),check:()->Unit={}):Boolean {
        check()
        if(epoch!=token(page))return false
        pages.remove(page)
        storage?.delete(page)
        if (payload == null || bubbles.none { it.originalGeometry != null }) return false
        val sources=bubbles.mapNotNull { it.originalGeometry?.source }
        val frame=sources.first()
        if(sources.any { it!==frame } || frame.width!=source.width || frame.height!=source.height)return false
        val bound=Bound(ReaderEraseGeometryStore.hash(payload),digest(source,check),bubbles.map { it.originalGeometry })
        try {
            storage?.write(page,ReaderEraseGeometryStore.Record(bound.payloadHash,bound.digest,bound.geometry),check)
            check()
        } catch(cancelled:java.util.concurrent.CancellationException) {
            storage?.delete(page)
            throw cancelled
        } catch(error:Exception) {
            // An optional evidence write must not discard already translated text.
            LogCollector.w("ReaderErase","Geometry persistence failed page=$page: ${error.javaClass.simpleName}")
        }
        pages[page] = bound
        return true
    }

    /**
     * 翻译流水线完成时调用：一次性计算气泡 Mask + 擦除计划 + 填充像素并持久化到 `<page>.erase`。
     * 后续正常查看页面只读取该快照贴回像素，不再实时跑模型或边界/扩散算法，也不受后续设置开关变更影响。
     */
    @Synchronized fun commitTranslation(
        context: Context,
        page: Int,
        payload: String?,
        bubbles: List<TranslatedBubble>,
        source: Bitmap,
        eraseMode: Int,
        bubbleModel: Boolean,
        epoch: Long = token(page),
        check: () -> Unit = {}
    ): PersistedEraseSnapshot? {
        check()
        if (epoch != token(page)) return null
        commit(page, payload, bubbles, source, epoch, check)
        snapshots.remove(page)
        snapshotFile(page)?.let(EraseSnapshotCodec::delete)
        if (payload == null) return null

        val payloadHash = ReaderEraseGeometryStore.hash(payload)
        val pixelHash = digest(source, check)
        val snapshot = EraseSnapshotPlanner.compute(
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
        try {
            snapshotFile(page)?.let { file ->
                if (file.parentFile == null || file.parentFile.exists() || file.parentFile.mkdirs()) {
                    if (file.parentFile?.isDirectory == true) {
                        EraseSnapshotCodec.write(file, snapshot, check)
                    }
                }
            }
            check()
        } catch (cancelled: java.util.concurrent.CancellationException) {
            snapshotFile(page)?.let(EraseSnapshotCodec::delete)
            throw cancelled
        } catch (error: Exception) {
            LogCollector.w("ReaderErase", "Erase snapshot persistence failed page=$page: ${error.javaClass.simpleName}")
        }
        snapshots[page] = snapshot
        return snapshot
    }

    @Synchronized fun restore(page: Int, payload: String?, bubbles: List<TranslatedBubble>, source: Bitmap,
                              check:()->Unit={}): List<TranslatedBubble> {
        check()
        val bound=pages[page] ?: storage?.read(page,check)?.let {
            Bound(it.payloadHash,it.pixelHash,it.geometry).also { bound -> pages[page]=bound }
        }
        val valid=bound!=null && payload!=null && bound.payloadHash==ReaderEraseGeometryStore.hash(payload) &&
            bound.geometry.size==bubbles.size && bound.digest==digest(source,check)
        return bubbles.mapIndexed { i,b -> check();b.copy(originalGeometry=if(valid) bound!!.geometry[i] else null) }
    }

    @Synchronized fun restoreSnapshot(
        page: Int,
        payload: String?,
        bubblesCount: Int,
        source: Bitmap,
        check: () -> Unit = {}
    ): PersistedEraseSnapshot? {
        check()
        if (payload == null) return null
        val snap = snapshots[page] ?: snapshotFile(page)?.let { file ->
            EraseSnapshotCodec.read(file, check)?.also { loaded -> snapshots[page] = loaded }
        } ?: return null
        val valid = snap.payloadHash == ReaderEraseGeometryStore.hash(payload) &&
            snap.sourceWidth == source.width &&
            snap.sourceHeight == source.height &&
            (snap.entries.isEmpty() || snap.entries.size == bubblesCount) &&
            snap.pixelHash == digest(source, check)
        return if (valid) snap else null
    }

    @Synchronized fun invalidate(page: Int) {
        pages.remove(page)
        snapshots.remove(page)
        epochs[page]=++serial
        storage?.delete(page)
        snapshotFile(page)?.let(EraseSnapshotCodec::delete)
    }
    /** Reader close releases decoded evidence; authorized chapter work keeps its captured epoch. */
    @Synchronized fun clear() { pages.clear();snapshots.clear();digests.clear() }
    /** Controller shutdown revokes all in-flight work, but leaves committed private evidence. */
    @Synchronized fun revokeAll() { clear();epochs.clear();serial++ }

    private fun digest(source: Bitmap,check:()->Unit): String {
        // Mutable caller-owned test/source images cannot reuse an earlier pixel digest.
        if (!source.isMutable) digests[source]?.let { return it }
        val md=MessageDigest.getInstance("SHA-256")
        md.update(ByteBuffer.allocate(8).putInt(source.width).putInt(source.height).array())
        val pixels=IntArray(source.width); val bytes=ByteBuffer.allocate(source.width*4)
        for(y in 0 until source.height) {
            check()
            if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
            source.getPixels(pixels,0,source.width,0,y,source.width,1)
            bytes.clear(); pixels.forEach { bytes.putInt(it) }; md.update(bytes.array())
        }
        return md.digest().joinToString("") { "%02x".format(it) }.also { if(!source.isMutable) digests[source]=it }
    }
}
