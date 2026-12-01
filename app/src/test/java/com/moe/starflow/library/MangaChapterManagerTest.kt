package com.moe.starflow.library

import android.content.Context
import android.graphics.Bitmap
import com.moe.starflow.data.ImportedPageSr
import com.moe.starflow.data.ImportedPageTranslation
import com.moe.starflow.mangaimport.data.ComicMetadata
import com.moe.starflow.mangaimport.data.ImportedMangaStore
import com.moe.starflow.mangaimport.data.MangaSourceIndex
import com.moe.starflow.mangaimport.translate.ReaderEraseGeometryStore
import com.moe.starflow.sr.SrStore
import com.moe.starflow.utils.LibraryScanFixtures
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MangaChapterManagerTest {

    private lateinit var app: Context
    private lateinit var root: File
    private lateinit var session: LibrarySession

    @Before
    fun setup() = runBlocking {
        app = RuntimeEnvironment.getApplication()
        root = File(app.cacheDir, "chapter-mgr-${UUID.randomUUID()}").apply { mkdirs() }
        app.getSharedPreferences("library_locations", 0).edit().clear().putString("defaultPath", root.path).commit()
        LibrarySessions.prepare(app)
        session = LibrarySessions.current(app)
    }

    private fun png(rel: String) = File(root, "manga_import/$rel").apply {
        parentFile!!.mkdirs()
        writeBytes(LibraryScanFixtures.png())
    }

    @Test
    fun editAndRestoreChapterMetadataPreservesWorkDescriptionAndOriginalXml() = runBlocking {
        png("Work/ch1/001.png")
        png("Work/ch2/001.png")
        File(root, "manga_import/Work/ch1/ComicInfo.xml").writeText(
            "<ComicInfo><Title>Original Ch1</Title><Writer>OrigAuthor</Writer></ComicInfo>"
        )
        val originalXml = File(root, "manga_import/Work/ch1/ComicInfo.xml").readBytes()

        LibraryScanner.scan(app, "manga")
        val book = ImportedMangaStore.load(app).single()
        val ref = BookRef(session.locationId, "manga", book.bookUuid)
        val index = MangaSourceIndex.load(session, book.sourceIndexPath)!!
        val ch1Key = ChapterMetadataStore.chapterKey(index.chapters[0], index)

        ImportedMangaStore.editDescription(app, book, "Work level note")
        ChapterMetadataStore.editChapterMetadata(
            app,
            ref,
            ch1Key,
            ComicMetadata(
                title = "Edited Ch1",
                writer = "NewAuthor",
                tags = listOf("edited", "manga"),
                summary = "Edited summary",
            ),
        )
        session.flush()

        // 普通 patch 不得丢掉章节元数据覆写
        ImportedMangaStore.patch(app, ImportedMangaStore.load(app).single()) { it.copy(lastReadPage = 1) }
        val updatedRow = session.database.catalog().byUuid(book.bookUuid)!!
        val updatedBody = JSONObject(updatedRow.body)
        assertTrue(ChapterMetadataStore.hasOverride(updatedBody, ch1Key))
        val override = ChapterMetadataStore.overrideFor(updatedBody, ch1Key)!!
        assertEquals("Edited Ch1", override.title)
        assertEquals("NewAuthor", override.writer)
        assertEquals(listOf("edited", "manga"), override.tags)
        assertEquals("Work level note", ImportedMangaStore.load(app).single().effectiveDescription)

        // 第三方 ComicInfo.xml 未被篡改，starflow.json 同步记录了覆写
        assertArrayEquals(originalXml, File(root, "manga_import/Work/ch1/ComicInfo.xml").readBytes())
        val sidecar = JSONObject(File(book.localRoot, "starflow.json").readText())
        assertTrue(sidecar.has("chapterOverrides"))

        // 恢复原始 XML/JSON
        ChapterMetadataStore.editChapterMetadata(app, ref, ch1Key, null)
        session.flush()
        val restoredBody = JSONObject(session.database.catalog().byUuid(book.bookUuid)!!.body)
        assertFalse(ChapterMetadataStore.hasOverride(restoredBody, ch1Key))
        assertEquals("Original Ch1", BookMetadataReader.chapterMetadata(File(book.localRoot), index.chapters[0], index)?.title)
    }

    @Test
    fun deleteChapterInWrapperFolderRemovesOnlyThatChapterFolder() = runBlocking {
        png("Wrapped/Series/ch1/001.png")
        png("Wrapped/Series/ch2/001.png")
        LibraryScanner.scan(app, "manga")
        val book = ImportedMangaStore.load(app).single()
        val ref = BookRef(session.locationId, "manga", book.bookUuid)
        val index = MangaSourceIndex.load(session, book.sourceIndexPath)!!
        assertEquals(listOf("ch1", "ch2"), index.chapters.map { it.title })

        MangaChapterManager.deleteOrCleanChapter(app, ref, index.chapters[0])

        // 章键已剥掉包装目录（`ch1`），删除必须落在真实目录 `Series/ch1`，不能误删整本/包装层。
        assertFalse(File(root, "manga_import/Wrapped/Series/ch1").exists())
        assertTrue(File(root, "manga_import/Wrapped/Series/ch2/001.png").isFile)
        assertTrue(File(root, "manga_import/Wrapped/Series").isDirectory)
        val after = ImportedMangaStore.load(app).single()
        assertEquals(listOf("ch2"), after.chapters.map { it.title })
        assertEquals(1, after.pageCount)
    }

    @Test
    fun deleteContainerChapterInWrapperFolderRemovesOnlyThatArchive() = runBlocking {
        LibraryScanFixtures.zip(
            File(root, "manga_import/WrappedZips/Series/ch1.cbz"),
            "001.png" to LibraryScanFixtures.png(),
        )
        LibraryScanFixtures.zip(
            File(root, "manga_import/WrappedZips/Series/ch2.cbz"),
            "001.png" to LibraryScanFixtures.png(),
        )
        LibraryScanner.scan(app, "manga")
        val book = ImportedMangaStore.load(app).single()
        val ref = BookRef(session.locationId, "manga", book.bookUuid)
        val index = MangaSourceIndex.load(session, book.sourceIndexPath)!!
        assertEquals(listOf("ch1", "ch2"), index.chapters.map { it.title })

        MangaChapterManager.deleteOrCleanChapter(app, ref, index.chapters[0])

        assertFalse(File(root, "manga_import/WrappedZips/Series/ch1.cbz").exists())
        assertTrue(File(root, "manga_import/WrappedZips/Series/ch2.cbz").isFile)
        val after = ImportedMangaStore.load(app).single()
        assertEquals(listOf("ch2"), after.chapters.map { it.title })
    }

    @Test
    fun deleteDirectoryChapterRemovesFilesAndRekeysFollowingRecordsProgressAndEraseFiles() = runBlocking {
        png("Series/ch1/001.png")
        png("Series/ch1/002.png")
        png("Series/ch2/001.png")
        png("Series/ch2/002.png")

        LibraryScanner.scan(app, "manga")
        var book = ImportedMangaStore.load(app).single()
        val ref = BookRef(session.locationId, "manga", book.bookUuid)
        val oldIndex = MangaSourceIndex.load(session, book.sourceIndexPath)!!

        // 写入 ch1 (page 0,1) 和 ch2 (page 2,3) 的翻译、超分、擦除几何及阅读进度（正在看 ch2 第一页 page=2）
        ImportedPageTranslation(book.id, 0, 2, translatedText = "ch1-p0", mangaKey = book.translationKey)
            .let { session.importedPageTranslationDao().upsert(it) }
        ImportedPageTranslation(book.id, 2, 2, translatedText = "ch2-p0", mangaKey = book.translationKey)
            .let { session.importedPageTranslationDao().upsert(it) }

        SrStore.bindPages(book.id, book.translationKey, oldIndex.pages.map { it.key })
        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try {
            assertTrue(SrStore.save(app, book.id, 0, bmp, "TestModel", book.translationKey))
            assertTrue(SrStore.save(app, book.id, 2, bmp, "TestModel", book.translationKey))
        } finally {
            bmp.recycle()
        }
        session.importedPageSrDao().upsert(
            ImportedPageSr(book.id, 0, 2, modelName = "TestModel", mangaKey = book.translationKey, sourcePageKey = oldIndex.pages[0].key)
        )
        session.importedPageSrDao().upsert(
            ImportedPageSr(book.id, 2, 2, modelName = "TestModel", mangaKey = book.translationKey, sourcePageKey = oldIndex.pages[2].key)
        )

        val eraseDir = ReaderEraseGeometryStore.directory(app, ref.key).apply { mkdirs() }
        File(eraseDir, "0.bin").writeText("erase-0")
        File(eraseDir, "0.erase").writeText("snap-0")
        File(eraseDir, "2.bin").writeText("erase-2")
        File(eraseDir, "2.erase").writeText("snap-2")

        ImportedMangaStore.patch(app, book) { it.copy(lastReadPage = 2, lastReadAt = 999L) }
        val ch1Key = ChapterMetadataStore.chapterKey(oldIndex.chapters[0], oldIndex)
        ChapterMetadataStore.editChapterMetadata(app, ref, ch1Key, ComicMetadata(title = "ToDelete"))
        session.flush()

        val inspection = MangaChapterManager.inspectChapter(app, ref, oldIndex.chapters[0])
        assertEquals(ChapterDeleteMode.DELETE_DIRECTORY_CHAPTER, inspection.mode)
        assertEquals(1, inspection.translationCount)
        assertEquals(1, inspection.srCount)
        assertFalse(inspection.isLastChapter)

        MangaChapterManager.deleteOrCleanChapter(app, ref, oldIndex.chapters[0])

        assertFalse(File(root, "manga_import/Series/ch1").exists())
        assertTrue(File(root, "manga_import/Series/ch2").exists())

        book = ImportedMangaStore.load(app).single()
        assertEquals(2, book.pageCount)
        assertEquals(listOf("ch2"), book.chapters.map { it.title })
        assertEquals(0, book.lastReadPage) // 原来在 page 2 (ch2 第1页)，重排后回到 page 0
        val bodyAfter = JSONObject(session.database.catalog().byUuid(book.bookUuid)!!.body)
        assertFalse(ChapterMetadataStore.hasOverride(bodyAfter, ch1Key))
        val sidecarAfter = JSONObject(File(book.localRoot, "starflow.json").readText())
        assertFalse(sidecarAfter.optJSONObject("chapterOverrides")?.has(ch1Key) == true)

        val remainingTrans = session.importedPageTranslationDao().forManga(book.id, book.translationKey)
        assertEquals(1, remainingTrans.size)
        assertEquals(0, remainingTrans.single().pageIndex)
        assertEquals("ch2-p0", remainingTrans.single().translatedText)

        val remainingSr = session.importedPageSrDao().forManga(book.id, book.translationKey)
        assertEquals(1, remainingSr.size)
        assertEquals(0, remainingSr.single().pageIndex)
        assertTrue(SrStore.exists(app, book.id, 0, book.translationKey))
        assertFalse(SrStore.existsForSource(app, book.id, book.translationKey, oldIndex.pages[0].key))
        assertTrue(SrStore.existsForSource(app, book.id, book.translationKey, oldIndex.pages[2].key))

        assertFalse(File(eraseDir, "2.bin").exists())
        assertEquals("erase-2", File(eraseDir, "0.bin").readText())
        assertEquals("snap-2", File(eraseDir, "0.erase").readText())
    }

    @Test
    fun removeMissingChapterPlaceholderCleansRecordsAndRekeysRemainingChapters() = runBlocking {
        png("Book/ch1/001.png")
        png("Book/ch2/001.png")
        LibraryScanner.scan(app, "manga")
        var book = ImportedMangaStore.load(app).single()
        val ref = BookRef(session.locationId, "manga", book.bookUuid)

        session.importedPageTranslationDao().upsert(
            ImportedPageTranslation(book.id, 0, 2, translatedText = "lost-ch1", mangaKey = book.translationKey)
        )
        session.importedPageTranslationDao().upsert(
            ImportedPageTranslation(book.id, 1, 2, translatedText = "kept-ch2", mangaKey = book.translationKey)
        )

        // 模拟用户在文件夹手动删除 ch1，扫描后留下缺失占位
        File(root, "manga_import/Book/ch1").deleteRecursively()
        LibraryScanner.scan(app, "manga")

        book = ImportedMangaStore.load(app).single()
        val indexWithPlaceholder = MangaSourceIndex.load(session, book.sourceIndexPath)!!
        assertEquals(2, indexWithPlaceholder.pages.size)
        assertTrue(indexWithPlaceholder.pages[0].missing)

        val inspection = MangaChapterManager.inspectChapter(app, ref, indexWithPlaceholder.chapters[0])
        assertEquals(ChapterDeleteMode.REMOVE_MISSING_PLACEHOLDER, inspection.mode)

        MangaChapterManager.deleteOrCleanChapter(app, ref, indexWithPlaceholder.chapters[0])

        book = ImportedMangaStore.load(app).single()
        assertEquals(1, book.pageCount)
        assertEquals(0, book.missingPages)
        assertEquals(listOf("ch2"), book.chapters.map { it.title })
        val rows = session.importedPageTranslationDao().forManga(book.id, book.translationKey)
        assertEquals(1, rows.size)
        assertEquals(0, rows.single().pageIndex)
        assertEquals("kept-ch2", rows.single().translatedText)
    }

    @Test
    fun singleArchiveChapterOnlyClearsRecordsAndKeepsArchiveIntact() = runBlocking {
        val cbz = File(root, "manga_import/Packed.cbz")
        LibraryScanFixtures.zip(
            cbz,
            "ch1/001.png" to LibraryScanFixtures.png(),
            "ch2/001.png" to LibraryScanFixtures.png(),
        )
        LibraryScanner.scan(app, "manga")
        val book = ImportedMangaStore.load(app).single()
        val ref = BookRef(session.locationId, "manga", book.bookUuid)
        val index = MangaSourceIndex.load(session, book.sourceIndexPath)!!

        session.importedPageTranslationDao().upsert(
            ImportedPageTranslation(book.id, 0, 2, translatedText = "ch1-t", mangaKey = book.translationKey)
        )
        session.importedPageTranslationDao().upsert(
            ImportedPageTranslation(book.id, 1, 2, translatedText = "ch2-t", mangaKey = book.translationKey)
        )

        val inspection = MangaChapterManager.inspectChapter(app, ref, index.chapters[0])
        assertEquals(ChapterDeleteMode.CLEAR_RECORDS_ONLY, inspection.mode)

        MangaChapterManager.deleteOrCleanChapter(app, ref, index.chapters[0])

        assertTrue(cbz.isFile)
        val rows = session.importedPageTranslationDao().forManga(book.id, book.translationKey)
        assertEquals(1, rows.size)
        assertEquals(1, rows.single().pageIndex)
        assertEquals("ch2-t", rows.single().translatedText)
    }

    @Test
    fun bookDataActivityDefaultsToCurrentReadingChapterShowsAllChaptersAndExpandsRecords() = runBlocking {
        png("BookUi/ch1/001.png")
        png("BookUi/ch2/001.png")
        File(root, "manga_import/BookUi/ch1/meta.json").writeText("""{"summary":"Ch1 XML/JSON summary"}""")
        LibraryScanner.scan(app, "manga")
        val book = ImportedMangaStore.load(app).single()
        val ref = BookRef(session.locationId, "manga", book.bookUuid)
        session.importedPageTranslationDao().upsert(
            ImportedPageTranslation(book.id, 0, 2, sourceText = "src-1", translatedText = "trans-1", mangaKey = book.translationKey)
        )
        session.importedPageTranslationDao().upsert(
            ImportedPageTranslation(book.id, 1, 2, sourceText = "src-2", translatedText = "trans-2", mangaKey = book.translationKey)
        )

        val intent = android.content.Intent(app, BookDataActivity::class.java)
            .putExtra("location", ref.locationId)
            .putExtra("kind", "manga")
            .putExtra("uuid", ref.uuid)
            .putExtra("currentPage", 1)
        val controller = org.robolectric.Robolectric.buildActivity(BookDataActivity::class.java, intent).setup()
        val activity = controller.get()
        fun texts(view: android.view.View = activity.window.decorView): List<String> = when (view) {
            is android.widget.TextView -> if (view.visibility == android.view.View.VISIBLE) listOf(view.text.toString()) else emptyList()
            is android.view.ViewGroup -> if (view.visibility == android.view.View.VISIBLE) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else emptyList()
            else -> emptyList()
        }
        try {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                val visible = texts()
                if ("trans-2" in visible && "ch1" in visible && "ch2" in visible) break
                Thread.sleep(10)
            }
            val visible = texts()
            assertTrue("Should show chapter 1 pill: $visible", "ch1" in visible)
            assertTrue("Should show chapter 2 pill: $visible", "ch2" in visible)
            assertTrue("Should default expand chapter 2 record: $visible", "trans-2" in visible)
            assertTrue("Empty chapter 2 metadata hint should show: $visible",
                visible.any { it.contains("暂无基础信息") || it.contains("No chapter metadata") })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun deleteMixedAndMultiContainerChaptersRemoveWholeChapterDirectories() = runBlocking {
        png("MixedDir/ch1/001.png")
        LibraryScanFixtures.zip(
            File(root, "manga_import/MixedDir/ch1/002.cbz"),
            "001.png" to LibraryScanFixtures.png(),
        )
        File(root, "manga_import/MixedDir/ch1/ComicInfo.xml").writeText("<ComicInfo><Title>Ch1</Title></ComicInfo>")
        png("MixedDir/ch2/001.png")

        LibraryScanFixtures.zip(
            File(root, "manga_import/MultiZip/ch1/part1.cbz"),
            "001.png" to LibraryScanFixtures.png(),
        )
        LibraryScanFixtures.zip(
            File(root, "manga_import/MultiZip/ch1/part2.cbz"),
            "001.png" to LibraryScanFixtures.png(),
        )
        File(root, "manga_import/MultiZip/ch1/ComicInfo.xml").writeText("<ComicInfo><Title>Ch1</Title></ComicInfo>")
        png("MultiZip/ch2/001.png")

        LibraryScanner.scan(app, "manga")
        val books = ImportedMangaStore.load(app).associateBy { it.title }
        val mixed = books.getValue("MixedDir")
        val multi = books.getValue("MultiZip")

        val mixedIndex = MangaSourceIndex.load(session, mixed.sourceIndexPath)!!
        MangaChapterManager.deleteOrCleanChapter(app, BookRef(session.locationId, "manga", mixed.bookUuid), mixedIndex.chapters[0])
        assertFalse(File(root, "manga_import/MixedDir/ch1").exists())
        assertTrue(File(root, "manga_import/MixedDir/ch2/001.png").isFile)
        assertEquals(listOf("ch2"), ImportedMangaStore.load(app).first { it.bookUuid == mixed.bookUuid }.chapters.map { it.title })

        val multiIndex = MangaSourceIndex.load(session, multi.sourceIndexPath)!!
        MangaChapterManager.deleteOrCleanChapter(app, BookRef(session.locationId, "manga", multi.bookUuid), multiIndex.chapters[0])
        assertFalse(File(root, "manga_import/MultiZip/ch1").exists())
        assertTrue(File(root, "manga_import/MultiZip/ch2/001.png").isFile)
        assertEquals(listOf("ch2"), ImportedMangaStore.load(app).first { it.bookUuid == multi.bookUuid }.chapters.map { it.title })
    }
}
