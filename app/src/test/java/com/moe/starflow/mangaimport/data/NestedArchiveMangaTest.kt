package com.moe.starflow.mangaimport.data

import android.content.Context
import com.moe.starflow.library.BookMetadataReader
import com.moe.starflow.library.LibraryScanner
import com.moe.starflow.library.LibrarySessions
import com.moe.starflow.mangaimport.reader.ReaderPageSource
import com.moe.starflow.utils.LibraryScanFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NestedArchiveMangaTest {

    private lateinit var app: Context
    private lateinit var root: File

    @Before
    fun setup() = runBlocking {
        app = RuntimeEnvironment.getApplication()
        root = File(app.cacheDir, "nested-archive-${UUID.randomUUID()}").apply { mkdirs() }
        app.getSharedPreferences("library_locations", 0).edit().clear().putString("defaultPath", root.path).commit()
        LibrarySessions.prepare(app)
    }

    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun mainArchiveWithInnerArchivesImportsReadsAndExtractsChapterMetadataWithoutUnpacking() = runBlocking {
        val ch1Bytes = zipBytes(
            "002.png" to LibraryScanFixtures.png(),
            "001.png" to LibraryScanFixtures.png(),
            "ComicInfo.xml" to "<ComicInfo><Title>First Chapter</Title><Writer>Alice</Writer></ComicInfo>".toByteArray(),
        )
        val ch10Bytes = zipBytes(
            "001.png" to LibraryScanFixtures.png(),
            "meta.json" to """{"summary":"Tenth chapter summary","tags":["action"]}""".toByteArray(),
        )
        val mainZip = File(root, "manga_import/NestedSeries.zip")
        LibraryScanFixtures.zip(
            mainZip,
            "SeriesWrapper/ComicInfo.xml" to "<ComicInfo><Summary>Series root summary</Summary></ComicInfo>".toByteArray(),
            "SeriesWrapper/ch10.cbz" to ch10Bytes,
            "SeriesWrapper/ch2.cbz" to ch1Bytes,
        )
        val originalMainBytes = mainZip.readBytes()

        val scan = LibraryScanner.scan(app, "manga")
        assertEquals(scan.failures.joinToString(), 1, scan.added)

        val book = ImportedMangaStore.load(app).single()
        assertTrue(book.isArchive)
        assertEquals(3, book.pageCount)
        assertEquals(listOf("ch2", "ch10"), book.chapters.map { it.title })
        assertEquals(listOf(1, 2), book.chapters.map { it.number })
        assertEquals("Series root summary", book.effectiveDescription)
        assertNotNull(book.coverPath)
        assertTrue(File(book.coverPath!!).isFile)

        val session = LibrarySessions.current(app)
        val index = MangaSourceIndex.load(session, book.sourceIndexPath)!!
        assertEquals(listOf("First Chapter", null), listOf(
            BookMetadataReader.chapterMetadata(mainZip, index.chapters[0], index)?.title,
            BookMetadataReader.chapterMetadata(mainZip, index.chapters[1], index)?.title,
        ))
        assertEquals("Tenth chapter summary", BookMetadataReader.chapterMetadata(mainZip, index.chapters[1], index)?.summary)

        val reader = ReaderPageSource(isArchive = true, localRoot = book.localRoot)
        try {
            assertEquals(3, reader.size)
            assertEquals(listOf("ch2", "ch10"), reader.chapters.map { it.title })
            assertEquals("SeriesWrapper/ch2.cbz/001.png", reader.exportKey(0))
            assertEquals("SeriesWrapper/ch10.cbz/001.png", reader.exportKey(2))
            for (i in 0 until reader.size) {
                assertNotNull("loadFull($i)", reader.loadFull(i))
                assertNotNull("loadThumb($i)", reader.loadThumb(i))
                assertTrue("width($i)", reader.originalWidth(i) > 0)
                assertTrue("height($i)", reader.originalHeight(i) > 0)
            }
        } finally {
            reader.close()
        }

        // 外层主压缩包保持原样单文件不拆包
        assertTrue(mainZip.isFile)
        assertArrayEquals(originalMainBytes, mainZip.readBytes())
    }

    @Test
    fun mainArchiveWithRootImageAndInnerArchivesAssignsChapterZeroAndChapterNumbers() {
        val mainZip = File(root, "Mixed.zip")
        LibraryScanFixtures.zip(
            mainZip,
            "000_cover.png" to LibraryScanFixtures.png(),
            "ep01.zip" to zipBytes("001.png" to LibraryScanFixtures.png()),
            "ep02.zip" to zipBytes("001.png" to LibraryScanFixtures.png(), "002.png" to LibraryScanFixtures.png()),
        )

        val reader = ReaderPageSource(isArchive = true, localRoot = mainZip.path)
        try {
            assertEquals(4, reader.size)
            assertEquals(listOf(0, 1, 2), reader.chapters.map { it.number })
            assertEquals(listOf("", "ep01", "ep02"), reader.chapters.map { it.title })
            assertNotNull(reader.loadFull(0))
            assertNotNull(reader.loadFull(1))
            assertNotNull(reader.loadFull(3))
        } finally {
            reader.close()
        }
    }

    @Test
    fun archiveWithRootCoverAndWrapperFolderSplitsInnerChapters() = runBlocking {
        LibraryScanFixtures.zip(
            File(root, "manga_import/Covered.cbz"),
            "cover.png" to LibraryScanFixtures.png(),
            "Series/ch1/001.png" to LibraryScanFixtures.png(),
            "Series/ch2/001.png" to LibraryScanFixtures.png(),
        )
        LibraryScanner.scan(app, "manga")
        val book = ImportedMangaStore.load(app).single()
        assertEquals(listOf("", "ch1", "ch2"), book.chapters.map { it.title })
        assertEquals(listOf(1, 1, 1), book.chapters.map { it.pageCount })

        val reader = ReaderPageSource(isArchive = true, localRoot = book.localRoot)
        try {
            assertEquals(listOf("", "ch1", "ch2"), reader.chapters.map { it.title })
            assertEquals(listOf(1, 1, 1), reader.chapters.map { it.pageCount })
            assertEquals(listOf(0, 1, 2), (0 until reader.size).map { chapterIndexOf(reader.chapters, it) })
            for (i in 0 until reader.size) assertNotNull("page $i", reader.loadFull(i))
        } finally {
            reader.close()
        }
    }

    @Test
    fun directoryBookWithWrapperFolderExposesPerChapterPageCounts() = runBlocking {
        val dir = File(root, "manga_import/Wrapped").apply { mkdirs() }
        listOf("Series/ch1/001.png", "Series/ch1/002.png", "Series/ch2/001.png").forEach { rel ->
            File(dir, rel).apply {
                parentFile!!.mkdirs()
                writeBytes(LibraryScanFixtures.png())
            }
        }
        LibraryScanner.scan(app, "manga")
        val book = ImportedMangaStore.load(app).single()
        assertEquals(listOf("ch1", "ch2"), book.chapters.map { it.title })
        assertEquals(listOf(2, 1), book.chapters.map { it.pageCount })

        val reader = ReaderPageSource(isArchive = false, localRoot = book.localRoot)
        try {
            assertEquals(listOf("ch1", "ch2"), reader.chapters.map { it.title })
            assertEquals(listOf(2, 1), reader.chapters.map { it.pageCount })
            // 每一页都必须落在自己的章里；否则顶部胶囊会退回整本页数。
            assertEquals(listOf(0, 0, 1), (0 until reader.size).map { chapterIndexOf(reader.chapters, it) })
            for (i in 0 until reader.size) assertNotNull("page $i", reader.loadFull(i))
        } finally {
            reader.close()
        }
    }

    @Test
    fun directoryBookWithMixedNestedArchiveOrdersRootThenFolderThenSubArchive() = runBlocking {
        val dir = File(root, "manga_import/DirBook").apply { mkdirs() }
        LibraryScanFixtures.zip(
            File(dir, "Vol1.zip"),
            "00_cover.png" to LibraryScanFixtures.png(),
            "01_folder/p1.png" to LibraryScanFixtures.png(),
            "02_sub.cbz" to zipBytes("p1.png" to LibraryScanFixtures.png()),
        )
        LibraryScanner.scan(app, "manga")
        val book = ImportedMangaStore.load(app).single()
        assertFalse(book.isArchive)
        assertEquals(3, book.pageCount)
        assertEquals(listOf("Vol1", "Vol1 · 01_folder", "Vol1 · 02_sub"), book.chapters.map { it.title })

        val reader = ReaderPageSource(isArchive = false, localRoot = book.localRoot)
        try {
            assertEquals(3, reader.size)
            for (i in 0 until reader.size) {
                assertNotNull("page $i", reader.loadFull(i))
            }
        } finally {
            reader.close()
        }
    }

    @Test
    fun standaloneNestedArchiveStripsWrapperDirEvenWithRootCoverAndBonusArchive() = runBlocking {
        val mainZip = File(root, "manga_import/CoveredNested.zip")
        LibraryScanFixtures.zip(
            mainZip,
            "cover.png" to LibraryScanFixtures.png(),
            "Series/ch1/001.png" to LibraryScanFixtures.png(),
            "Series/ch2/001.png" to LibraryScanFixtures.png(),
            "Series/ch3.cbz" to zipBytes("001.png" to LibraryScanFixtures.png()),
        )
        val scan = LibraryScanner.scan(app, "manga")
        assertEquals(scan.failures.joinToString(), 1, scan.added)
        val book = ImportedMangaStore.load(app).single()
        assertEquals(listOf("", "ch1", "ch2", "ch3"), book.chapters.map { it.title })
        assertEquals(listOf(1, 1, 1, 1), book.chapters.map { it.pageCount })
    }

    @Test
    fun nestedArchiveRejectsZipSlipAndNormalizedDuplicateEntries() {
        val slipZip = File(root, "slip.zip")
        LibraryScanFixtures.zip(
            slipZip,
            "../evil.png" to LibraryScanFixtures.png(),
            "ch1.cbz" to zipBytes("001.png" to LibraryScanFixtures.png()),
        )
        try {
            NestedArchiveSupport.enumerate(slipZip, File(root, "tmp_slip"))
            fail("Expected IOException for Zip Slip entry")
        } catch (_: java.io.IOException) {
            // expected
        }

        val dupZip = File(root, "dup.zip")
        LibraryScanFixtures.zip(
            dupZip,
            "a\\001.png" to LibraryScanFixtures.png(),
            "a/001.png" to LibraryScanFixtures.png(),
        )
        try {
            NestedArchiveSupport.enumerate(dupZip, File(root, "tmp_dup"))
            fail("Expected IOException for normalized duplicate entry")
        } catch (_: java.io.IOException) {
            // expected
        }
    }

    @Test
    fun deletingExclusiveNestedArchiveChapterRemovesContainerFromDiskWithoutResurrection() = runBlocking {
        val dir = File(root, "manga_import/DirNestedDelete").apply { mkdirs() }
        val ch1Zip = File(dir, "ch1.zip")
        val ch2Zip = File(dir, "ch2.zip")
        LibraryScanFixtures.zip(
            ch1Zip,
            "inner.cbz" to zipBytes("001.png" to LibraryScanFixtures.png()),
        )
        LibraryScanFixtures.zip(
            ch2Zip,
            "inner2.cbz" to zipBytes("001.png" to LibraryScanFixtures.png()),
        )

        LibraryScanner.scan(app, "manga")
        val book = ImportedMangaStore.load(app).single()
        val ref = com.moe.starflow.library.BookRef(book.libraryLocationId, "manga", book.bookUuid)
        assertEquals(2, book.chapters.size)

        val inspection = com.moe.starflow.library.MangaChapterManager.inspectChapter(app, ref, book.chapters[0])
        assertEquals(com.moe.starflow.library.ChapterDeleteMode.DELETE_DIRECTORY_CHAPTER, inspection.mode)

        com.moe.starflow.library.MangaChapterManager.deleteOrCleanChapter(app, ref, book.chapters[0])
        assertFalse("exclusive nested archive container must be deleted on disk", ch1Zip.exists())
        assertTrue("remaining chapter container must stay intact", ch2Zip.exists())

        val reloaded = ImportedMangaStore.load(app).single()
        assertEquals(1, reloaded.chapters.size)
        assertEquals(1, reloaded.pageCount)

        // Rescanning must not resurrect the deleted chapter
        LibraryScanner.scan(app, "manga")
        val afterRescan = ImportedMangaStore.load(app).single()
        assertEquals(1, afterRescan.chapters.size)
    }
}
