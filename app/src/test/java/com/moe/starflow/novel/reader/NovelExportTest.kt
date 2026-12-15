package com.moe.starflow.novel.reader

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.moe.starflow.novel.data.ImportedNovel
import com.moe.starflow.novel.model.NovelFormat
import com.moe.starflow.novel.translate.NovelParagraph
import com.moe.starflow.novel.translate.NovelParagraphType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.StringWriter

/** 导出的文本规则（与阅读器共用 `NovelPageBilingual`）+ 整本拼接的字节。
 *
 * ⚠️ **落点那一层（MediaStore → 手机 Download）单测验不了**：Robolectric 下没有
 * MediaProvider，`insert` 直接返回 null。所以断言落在 [NovelExport.writeBook]
 * （拼进任意 Writer）—— 拼出来的字节就是导出的全部内容，这一层必须能验；
 * 落点只能在真机上确认（导出后去文件管理器的 Download 里看）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NovelExportTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun para(index: Int, text: String) = NovelParagraph(index, NovelParagraphType.TEXT, text)

    @Test
    fun `三种模式各自导出对应的文本`() {
        val paras = listOf(para(0, "one"), para(1, "two"))
        val tr = mapOf(0 to "一", 1 to "二")

        assertEquals("一\n二\n", NovelExport.buildChapterText(paras, tr, NovelExport.Kind.TRANSLATED))
        assertEquals("one\ntwo\n", NovelExport.buildChapterText(paras, tr, NovelExport.Kind.ORIGINAL))
        // 双语 = 原文一行、译文一行（与阅读器双语同序）
        assertEquals(
            "one\n一\ntwo\n二\n",
            NovelExport.buildChapterText(paras, tr, NovelExport.Kind.BILINGUAL),
        )
    }

    /** 未翻译的段在**任何**模式下都回落原文：留空会让导出文件像丢了内容。 */
    @Test
    fun `未翻译的段回落原文`() {
        val paras = listOf(para(0, "one"), para(1, "two"))
        val tr = mapOf(0 to "一")
        assertEquals("一\ntwo\n", NovelExport.buildChapterText(paras, tr, NovelExport.Kind.TRANSLATED))
        assertEquals("one\n一\ntwo\n", NovelExport.buildChapterText(paras, tr, NovelExport.Kind.BILINGUAL))
    }

    @Test
    fun `SKIP 段原样导出一次并忽略译文`() {
        val paras = listOf(
            para(0, "one"),
            NovelParagraph(1, NovelParagraphType.SKIP, "……"),
            para(2, "three"),
        )
        val tr = mapOf(0 to "一", 1 to "误译", 2 to "三")
        assertEquals("one\n……\nthree\n", NovelExport.buildChapterText(paras, tr, NovelExport.Kind.ORIGINAL))
        assertEquals("一\n……\n三\n", NovelExport.buildChapterText(paras, tr, NovelExport.Kind.TRANSLATED))
        assertEquals(
            "one\n一\n……\nthree\n三\n",
            NovelExport.buildChapterText(paras, tr, NovelExport.Kind.BILINGUAL),
        )
    }

    /** 文件名里的非法字符要清掉（书名来自用户文件，什么都可能有）。 */
    @Test
    fun `文件名清洗`() {
        assertEquals("a_b_c", NovelExport.sanitize("a/b:c"))
        assertEquals("novel", NovelExport.sanitize("   "))
        assertEquals("书名", NovelExport.sanitize("书名"))
    }

    // ===== 整本导出（拼字节）=====

    private fun txtFile(text: String): File {
        val dir = File(ctx.cacheDir, "novel_export_${System.nanoTime()}").apply { mkdirs() }
        return File(dir, "book.txt").apply { writeText(text) }
    }

    private fun bookOf(id: Long, title: String, file: File) = ImportedNovel(
        id = id,
        title = title,
        localRoot = file.absolutePath,
        format = NovelFormat.TXT,
        chapterCount = 2,
        addedAt = id * 1000L,
    )

    /**
     * 整本导出：章序、每章的标题行、正文与 [NovelExport.buildChapterText] **逐字一致**，
     * 未翻译的章回落原文（留空会让导出的文件看起来像丢了内容）。
     */
    @Test
    fun `导出整本：章序、标题行、未翻译章回落原文、内容与 buildChapterText 一致`() = runBlocking {
        val book = bookOf(9, "书", txtFile("第一章 起\n\n这是正文第一段\n\n第二章 承\n\n这是正文第二段"))
        val repo = NovelChapterRepository()
        val ch0 = mapOf(0 to "T1", 1 to "T2")

        val w = StringWriter()
        NovelExport.writeBook(w, book, repo, NovelExport.Kind.TRANSLATED) { i ->
            if (i == 0) ch0 else emptyMap()
        }
        val content = w.toString()

        val titles = repo.chaptersOf(book).map { it.title }
        assertEquals("前提：样本必须真有两章", 2, titles.size)
        // 整份文件 = 各章「标题 + 空行 + buildChapterText + 空行」
        val expected = buildString {
            titles.forEachIndexed { i, title ->
                append(title).append('\n').append('\n')
                append(
                    NovelExport.buildChapterText(
                        repo.paragraphsOf(book, i),
                        if (i == 0) ch0 else emptyMap(),
                        NovelExport.Kind.TRANSLATED,
                    )
                ).append('\n')
            }
        }
        assertEquals(expected, content)
        assertTrue("章序必须是 1 → 2", content.indexOf(titles[0]) < content.indexOf(titles[1]))
        assertTrue("有译文的章要出译文：$content", content.contains("T1") && content.contains("T2"))
        assertTrue("未翻译的章必须回落原文：$content", content.contains("这是正文第二段"))
    }

    @Test
    fun `writeBook 取消时传播取消而不是把译文降级成原文`() = runBlocking {
        val book = bookOf(9, "书", txtFile("第一章 起\n\n这是正文第一段\n\n第二章 承\n\n这是正文第二段"))
        val repo = NovelChapterRepository()
        val w = StringWriter()

        var cancelled = false
        try {
            NovelExport.writeBook(w, book, repo, NovelExport.Kind.TRANSLATED) { i ->
                if (i == 0) throw CancellationException("export cancelled")
                mapOf(1 to "T2")
            }
        } catch (e: CancellationException) {
            cancelled = true
        }

        assertTrue("取消必须原样传播，不能被 runCatching 吞成失败或回落原文", cancelled)
        assertEquals("取消时不应写出原文替代译文", "", w.toString())
    }

    @Test
    fun `exportBook 写入中途取消时删除不完整 MediaStore 文件并传播取消`() {
        val file = File(ctx.cacheDir, "novel_export_cancel_${System.nanoTime()}.txt")
        val provider = ExportProvider(file)
        provider.attachInfo(ctx, ProviderInfo().apply { authority = "media"; exported = true })
        ShadowContentResolver.registerProviderInternal("media", provider)
        val book = bookOf(9, "书", txtFile("第一章 起\n\n这是正文第一段\n\n第二章 承\n\n这是正文第二段"))
        val repo = NovelChapterRepository()

        var cancelled = false
        runBlocking {
            try {
                NovelExport.exportBook(ctx, book, repo, NovelExport.Kind.TRANSLATED) { i ->
                    if (i == 0) mapOf(0 to "T1", 1 to "译文一") else throw CancellationException("cancel mid export")
                }
                throw AssertionError("取消必须抛出 CancellationException，而不是返回 Result")
            } catch (e: CancellationException) {
                cancelled = true
            }
        }

        assertTrue("写入中途取消必须传播 CancellationException", cancelled)
        assertTrue("MediaStore 必须真的创建过文件", provider.inserted)
        assertTrue("取消后必须删除未完成的 MediaStore 文件", provider.deleted)
        assertFalse("未完成文件不应留在磁盘上", file.exists())
    }

    private class ExportProvider(val file: File) : ContentProvider() {
        val target = Uri.parse("content://media/external/downloads/42")
        var inserted = false
        var deleted = false

        override fun onCreate(): Boolean = true

        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            inserted = true
            return target
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE or
                    ParcelFileDescriptor.MODE_WRITE_ONLY,
            )

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deleted = true
            file.delete()
            return 1
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 1

        override fun getType(uri: Uri): String = "text/plain"
    }

    /**
     * 文件名 = `书名-模式.txt`（与漫画的「书名 + 后缀」同一套规则）。
     *
     * ⚠️ 重名**不在这里去重**：两本同名的书会得到同一个文件名，MediaStore 自己会写成
     * `名字 (1).txt`（写完把**实际**文件名回读出来提示用户，见 `writeToDownloads`）。
     * 早先这里靠给文件名塞 `<id>_<时间戳>` 防覆盖 —— 那让 Download 里全是一串时间戳，
     * 与漫画那边也不一致；交给系统去重才是对的做法。
     */
    @Test
    fun `导出文件名 = 书名-模式txt`() {
        // 文件名与正文无关，夹具给最小内容即可
        val book = bookOf(9, "a/b:c", txtFile("第一章 A"))
        assertEquals("a_b_c-译文.txt", NovelExport.displayName(book, NovelExport.Kind.TRANSLATED))
        assertEquals("a_b_c-原文.txt", NovelExport.displayName(book, NovelExport.Kind.ORIGINAL))
        assertEquals("a_b_c-双语.txt", NovelExport.displayName(book, NovelExport.Kind.BILINGUAL))
    }
}
