package com.moe.starflow.mangaimport.translate

import android.graphics.Bitmap
import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.TranslatedBubble
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.WeakHashMap

/** Controller-owned, runtime-only payload binding. Holds geometry/digests, never owns Bitmaps. */
internal class ReaderEraseSession {
    private data class Bound(val payload: String, val digest: String, val geometry: List<OriginalTextGeometry?>)
    private val pages = LinkedHashMap<Int, Bound>()
    private val digests = WeakHashMap<Bitmap, String>()
    private val epochs = HashMap<Int,Long>()
    private var serial=0L
    @Synchronized fun token(page:Int):Long=epochs.getOrPut(page) { ++serial }
    @Synchronized fun hasGeometry(page:Int):Boolean=pages.containsKey(page)
    @Synchronized fun begin(page:Int):Long { invalidate(page);return token(page) }

    @Synchronized fun commit(page: Int, payload: String?, bubbles: List<TranslatedBubble>, source: Bitmap,
                             epoch:Long=token(page),check:()->Unit={}):Boolean {
        check()
        if(epoch!=token(page))return false
        pages.remove(page)
        if (payload == null || bubbles.none { it.originalGeometry != null }) return false
        val ids = bubbles.mapNotNull { it.originalGeometry?.source?.frameId }.distinct()
        if (ids.size != 1) return false
        pages[page] = Bound(payload, digest(source,check), bubbles.map { it.originalGeometry })
        return true
    }

    @Synchronized fun restore(page: Int, payload: String?, bubbles: List<TranslatedBubble>, source: Bitmap,
                              check:()->Unit={}): List<TranslatedBubble> {
        val bound=pages[page]
        val valid=bound!=null && bound.payload==payload && bound.geometry.size==bubbles.size && bound.digest==digest(source,check)
        return bubbles.mapIndexed { i,b -> b.copy(originalGeometry=if(valid) bound!!.geometry[i] else null) }
    }

    @Synchronized fun invalidate(page: Int) { pages.remove(page);epochs[page]=++serial }
    @Synchronized fun clear() { pages.clear(); digests.clear();epochs.clear();serial++ }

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
