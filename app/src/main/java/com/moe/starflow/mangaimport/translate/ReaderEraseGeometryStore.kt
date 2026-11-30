package com.moe.starflow.mangaimport.translate

import android.content.Context
import android.util.AtomicFile
import com.moe.starflow.manga.types.OcrSourceGeometry
import com.moe.starflow.manga.types.OriginalTextGeometry
import com.moe.starflow.manga.types.SourceTextMember
import com.moe.starflow.manga.types.TextDirection
import com.moe.starflow.utils.LogCollector
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.util.concurrent.CancellationException

/** Private binary evidence, scoped by library/book identity. Never stores a bitmap or a mask.
 * The session serializes access and owns invalidation; ordinary reader close only drops RAM. */
internal class ReaderEraseGeometryStore(private val directory:File) {
    data class Record(val payloadHash:String,val pixelHash:String,val geometry:List<OriginalTextGeometry?>)

    companion object {
        private const val MAGIC=0x45524731
        private const val VERSION=2
        private const val MAX_MEMBERS=16384
        private const val MAX_GROUPS=16384
        private const val MAX_BYTES=8L*1024*1024
        private const val ROOT="manga_erase_geometry"

        fun hash(value:String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        fun directory(context:Context,bookKey:String)=File(context.noBackupFilesDir,"$ROOT/${hash(bookKey)}")
        fun deleteBook(context:Context,bookKey:String) {
            // This exact private directory is derived from the captured book identity, never a source path.
            val dir=directory(context,bookKey)
            if(dir.exists() && !dir.deleteRecursively())throw java.io.IOException("Cannot remove erasure evidence")
        }
        fun deletePageRange(context: Context, bookKey: String, from: Int, to: Int) {
            val dir = directory(context, bookKey)
            if (!dir.isDirectory) return
            for (page in from..to) {
                AtomicFile(File(dir, "$page.bin")).delete()
                AtomicFile(File(dir, "$page.erase")).delete()
            }
        }
        fun rekeyPages(context: Context, bookKey: String, mapping: IntArray) {
            val dir = directory(context, bookKey)
            if (!dir.isDirectory || mapping.isEmpty()) return
            val staging = File(dir, ".rekey_${java.util.UUID.randomUUID()}")
            try {
                val files = dir.listFiles()?.filter { it.isFile } ?: return
                val regex = Regex("^(\\d+)\\.(bin|erase)(\\.bak)?$")
                files.forEach { file ->
                    val match = regex.matchEntire(file.name) ?: return@forEach
                    val oldPage = match.groupValues[1].toIntOrNull() ?: return@forEach
                    val ext = match.groupValues[2]
                    val bak = match.groupValues[3]
                    val target = mapping.getOrNull(oldPage)
                    if (target != null && target < 0) {
                        file.delete()
                    } else {
                        val destPage = target ?: oldPage
                        staging.mkdirs()
                        val staged = File(staging, "$destPage.$ext$bak")
                        if (!file.renameTo(staged)) {
                            file.copyTo(staged, overwrite = true)
                            file.delete()
                        }
                    }
                }
                staging.listFiles()?.forEach { staged ->
                    val target = File(dir, staged.name)
                    if (target.exists()) target.delete()
                    if (!staged.renameTo(target)) {
                        staged.copyTo(target, overwrite = true)
                        staged.delete()
                    }
                }
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    private fun file(page:Int):AtomicFile {
        require(page>=0)
        return AtomicFile(File(directory,"$page.bin"))
    }
    fun exists(page:Int):Boolean {
        val base=file(page).baseFile
        return base.exists() || File(base.path+".bak").exists()
    }
    fun delete(page:Int) { file(page).delete() }

    fun write(page:Int,record:Record,check:()->Unit) {
        val sources=record.geometry.mapNotNull { it?.source }
        val source=sources.firstOrNull() ?: return
        require(sources.all { it===source })
        require(source.members.size<=MAX_MEMBERS && record.geometry.size<=MAX_GROUPS)
        require(source.members.all { it.points.size<=64 })
        val target=file(page)
        var stream:java.io.FileOutputStream?=null
        try {
            check()
            stream=target.startWrite()
            val checksum=MessageDigest.getInstance("SHA-256")
            val out=DataOutputStream(DigestOutputStream(stream,checksum).buffered())
            out.writeInt(MAGIC);out.writeInt(VERSION)
            out.writeUTF(record.payloadHash);out.writeUTF(record.pixelHash)
            out.writeInt(source.width);out.writeInt(source.height);out.writeUTF(source.frameId)
            out.writeInt(source.members.size)
            source.members.forEach { m ->
                check()
                out.writeInt(m.id);out.writeFloat(m.fontSize);out.writeUTF(m.direction.name)
                out.writeInt(m.points.size);m.points.forEach(out::writeFloat)
            }
            out.writeInt(record.geometry.size)
            record.geometry.forEach { g ->
                check();out.writeBoolean(g!=null)
                if(g!=null) {
                    require(g.memberIds.size<=MAX_MEMBERS)
                    out.writeInt(g.groupId);out.writeInt(g.memberIds.size);g.memberIds.forEach(out::writeInt)
                }
            }
            out.flush();check()
            stream.write(checksum.digest())
            require(stream.channel.size()<=MAX_BYTES)
            check()
            target.finishWrite(stream)
        } catch(error:Throwable) {
            stream?.let(target::failWrite)
            throw error
        }
    }

    fun read(page:Int,check:()->Unit):Record? {
        val target=file(page)
        if(!exists(page))return null
        return try {
            target.openRead().use { stream ->
                require(stream.channel.size() in 1..MAX_BYTES)
                val checksum=MessageDigest.getInstance("SHA-256")
                val checked=DigestInputStream(stream.buffered(),checksum)
                val input=DataInputStream(checked)
                require(input.readInt()==MAGIC && input.readInt()==VERSION)
                val payload=input.readUTF();val pixels=input.readUTF()
                require(payload.matches(Regex("[0-9a-f]{64}")) && pixels.matches(Regex("[0-9a-f]{64}")))
                val width=input.readInt();val height=input.readInt();val frame=input.readUTF()
                require(width>0 && height>0 && frame.isNotBlank() && frame.length<=128)
                val count=input.readInt();require(count in 1..MAX_MEMBERS)
                val members=List(count) {
                    check()
                    val id=input.readInt();val font=input.readFloat();val direction=TextDirection.valueOf(input.readUTF())
                    val size=input.readInt();require(size in 0..64)
                    SourceTextMember(id,List(size) { input.readFloat() },font,direction)
                }
                require(members.map { it.id }.distinct().size==count)
                val source=OcrSourceGeometry(width,height,members,frame)
                val groups=input.readInt();require(groups in 1..MAX_GROUPS)
                val geometry=List(groups) {
                    check()
                    if(!input.readBoolean())null else {
                        val id=input.readInt();val size=input.readInt();require(size in 0..count)
                        source.group(id,List(size) { input.readInt() })
                    }
                }
                checked.on(false)
                val expected=ByteArray(32);input.readFully(expected)
                require(MessageDigest.isEqual(expected,checksum.digest()) && input.read()==-1)
                Record(payload,pixels,geometry)
            }
        } catch(cancelled:CancellationException) { throw cancelled }
        catch(error:Exception) {
            LogCollector.w("ReaderErase","Discarding unreadable geometry page=$page: ${error.javaClass.simpleName}")
            target.delete()
            null
        }
    }
}
