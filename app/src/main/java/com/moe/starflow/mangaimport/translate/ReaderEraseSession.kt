package com.moe.starflow.mangaimport.translate

import android.graphics.Bitmap
import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import com.moe.starflow.utils.LogCollector
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.WeakHashMap

/** Controller-owned geometry binding. Close drops RAM; new OCR/deletion also revoke private evidence.
 * Source Bitmaps are borrowed for hashing and are never retained or recycled here. */
internal class ReaderEraseSession(storageDirectory: File? = null) {
    private data class Bound(val payloadHash: String, val digest: String, val geometry: List<OriginalTextGeometry?>)
    private val storage=storageDirectory?.let(::ReaderEraseGeometryStore)
    private val pages = LinkedHashMap<Int, Bound>()
    private val digests = WeakHashMap<Bitmap, String>()
    private val epochs = HashMap<Int,Long>()
    private var serial=0L
    @Synchronized fun token(page:Int):Long=epochs.getOrPut(page) { ++serial }
    @Synchronized fun hasGeometry(page:Int):Boolean=pages.containsKey(page) || storage?.exists(page)==true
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

    @Synchronized fun invalidate(page: Int) { pages.remove(page);epochs[page]=++serial;storage?.delete(page) }
    /** Reader close releases decoded evidence; authorized chapter work keeps its captured epoch. */
    @Synchronized fun clear() { pages.clear();digests.clear() }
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
