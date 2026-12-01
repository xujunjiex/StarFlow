package com.moe.starflow.mangaimport.data

import com.moe.starflow.utils.LibraryScanFixtures
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * 目录书（文件夹导入/扫描）的章键守卫。
 *
 * 口径与 [MangaChapterSplitter] **同一条**：先剥掉所有页共有的外层目录，再按第一层分章。
 * 以前目录书直接取 `path.substringBefore('/')`，书多包一层目录（下载站常见的
 * `书名/书名/ch1/...`、`书名/书名/ch1.cbz`）时整本并成一章 → 阅读器顶部胶囊
 * 翻页时显示的是**整本页数**，而不是当前章页数（用户报的 bug）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DirectoryChapterScopeTest {

    private lateinit var root: File

    @Before
    fun setup() {
        root = File(System.getProperty("java.io.tmpdir"), "dir-chapters-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun book(name: String = "Book") = File(root, name).apply { mkdirs() }

    private fun png(file: File) {
        file.parentFile!!.mkdirs()
        file.writeBytes(LibraryScanFixtures.png())
    }

    private fun zip(file: File, vararg entries: Pair<String, ByteArray>) {
        LibraryScanFixtures.zip(file, *entries)
    }

    private fun pngBytes() = LibraryScanFixtures.png()

    private fun MangaSourceIndex.describe() = chapters.map { "${it.number}:${it.title}:${it.startPage}+${it.pageCount}" }

    private fun assertCoversAllPages(index: MangaSourceIndex) {
        assertEquals("章区间必须覆盖全部页", index.pages.size, index.chapters.sumOf { it.pageCount })
        index.chapters.forEachIndexed { i, chapter ->
            assertEquals(if (i == 0) 0 else index.chapters[i - 1].endPage + 1, chapter.startPage)
            assertTrue("章 ${chapter.title} 的区间越界", chapter.endPage < index.pages.size)
        }
    }

    @Test
    fun wrapperImageFoldersSplitPerChapter() {
        val dir = book()
        png(File(dir, "Wrapper/ch1/001.png"))
        png(File(dir, "Wrapper/ch1/002.png"))
        png(File(dir, "Wrapper/ch2/001.png"))

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("1:ch1:0+2", "2:ch2:2+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun rootCoverPlusWrapperFolderSplitsPerChapter() {
        val dir = book()
        png(File(dir, "cover.png"))
        png(File(dir, "Series/ch1/001.png"))
        png(File(dir, "Series/ch2/001.png"))

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("0::0+1", "1:ch1:1+1", "2:ch2:2+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun rootCoverPlusSingleChapterFolderStaysTwoChapters() {
        val dir = book()
        png(File(dir, "cover.png"))
        png(File(dir, "ch1/001.png"))

        val index = MangaSourceIndex.build(dir)

        // 唯一章目录不能被当成包装层剥掉，否则封面会和这一章并进第0章。
        assertEquals(listOf("0::0+1", "1:ch1:1+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun wrapperArchiveFolderSplitsPerArchive() {
        val dir = book()
        zip(File(dir, "Wrapper/ch1.cbz"), "001.png" to pngBytes(), "002.png" to pngBytes())
        zip(File(dir, "Wrapper/ch2.cbz"), "001.png" to pngBytes())

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("1:ch1:0+2", "2:ch2:2+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun directSubFoldersKeepTheirNames() {
        val dir = book()
        png(File(dir, "ch1/001.png"))
        png(File(dir, "ch2/001.png"))

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("1:ch1:0+1", "2:ch2:1+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun singleImageFolderKeepsItsNameInsteadOfCollapsingToUnnamedRoot() {
        val dir = book()
        png(File(dir, "ch1/001.png"))
        png(File(dir, "ch1/002.png"))

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("1:ch1:0+2"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun wrapperWithSingleImageFolderUsesInnerFolderName() {
        val dir = book()
        png(File(dir, "Wrapper/ch1/001.png"))

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("1:ch1:0+1"), index.describe())
    }

    @Test
    fun looseImagesInWrapperBecomeChapterZero() {
        val dir = book()
        png(File(dir, "Wrapper/cover.png"))
        png(File(dir, "Wrapper/ch1/001.png"))

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("0::0+1", "1:ch1:1+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun containerAtBookRootStaysOneChapter() {
        // 单文件整包内的子文件夹不单独成章（包 = 一章）；与「容器直接导入」一致。
        val dir = book()
        zip(
            File(dir, "vol1.cbz"),
            "ch1/001.png" to pngBytes(),
            "ch2/001.png" to pngBytes(),
        )

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("1:vol1:0+2"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun nestedArchivesInsideDirectoryKeepOneChapterPerArchive() {
        val dir = book()
        val ch1 = zipBytes("001.png" to pngBytes())
        val ch2 = zipBytes("001.png" to pngBytes())
        zip(File(dir, "vol1.cbz"), "ch1.cbz" to ch1, "ch2.cbz" to ch2)

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("1:vol1 · ch1:0+1", "2:vol1 · ch2:1+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun wrapperNestedArchiveStillSplitsPerInnerArchive() {
        val dir = book()
        val ch1 = zipBytes("001.png" to pngBytes())
        val ch2 = zipBytes("001.png" to pngBytes())
        zip(File(dir, "Wrapper/vol1.cbz"), "ch1.cbz" to ch1, "ch2.cbz" to ch2)

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("1:vol1 · ch1:0+1", "2:vol1 · ch2:1+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun nestedArchivesInSameSubfolderDoNotCollide() {
        val dir = book()
        val inner = zipBytes("001.png" to pngBytes())
        zip(File(dir, "S1/a.cbz"), "ch1.cbz" to inner)
        zip(File(dir, "S1/b.cbz"), "ch1.cbz" to inner)

        val index = MangaSourceIndex.build(dir)

        // 两个容器的同名子章不能并成一章（否则页数又变成整组）。
        assertEquals(listOf("1:a · ch1:0+1", "2:b · ch1:1+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun wrapperPrefixIsRecomputedWhenPagesAreCached() {
        val dir = book()
        png(File(dir, "Wrapper/ch1/001.png"))
        png(File(dir, "Wrapper/ch2/001.png"))
        val first = MangaSourceIndex.build(dir)

        // 第二次扫描走缓存页（bytes/mtime 未变）→ 章键仍必须按当前规则重算，不能沿用旧值。
        val second = MangaSourceIndex.build(dir, previous = first)

        assertEquals(first.chapters, second.chapters)
        assertEquals(listOf("ch1", "ch2"), second.chapters.map { it.title })
    }

    @Test
    fun chapterMetadataSourceUsesRealDirectoryNotTheStrippedChapterKey() {
        val dir = book()
        png(File(dir, "Wrapper/ch1/001.png"))
        png(File(dir, "Wrapper/ch2/001.png"))
        val index = MangaSourceIndex.build(dir)

        // 章键是 `ch1`，真实目录是 `Wrapper/ch1`；元数据读取必须落到真实目录。
        assertEquals(
            File(dir, "Wrapper/ch1").absolutePath,
            com.moe.starflow.library.BookMetadataReader.chapterSource(dir, index.chapters[0], index).absolutePath,
        )
    }

    @Test
    fun dottedFolderContainingArchiveKeepsFullFolderTitle() {
        val dir = book()
        zip(File(dir, "Vol.1/part1.cbz"), "001.png" to pngBytes())
        zip(File(dir, "Vol.2/part1.cbz"), "001.png" to pngBytes())

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("1:Vol.1:0+1", "2:Vol.2:1+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun rootCoverPlusMultipleWrapperArchivesSplitsPerArchive() {
        val dir = book()
        png(File(dir, "cover.png"))
        zip(File(dir, "Series/ch1.cbz"), "001.png" to pngBytes())
        zip(File(dir, "Series/ch2.cbz"), "001.png" to pngBytes())

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("0::0+1", "1:ch1:1+1", "2:ch2:2+1"), index.describe())
        assertCoversAllPages(index)
    }

    @Test
    fun rootCoverPlusSingleWrapperArchiveKeepsWrapperName() {
        val dir = book()
        png(File(dir, "cover.png"))
        zip(File(dir, "Series/vol1.cbz"), "001.png" to pngBytes(), "002.png" to pngBytes())

        val index = MangaSourceIndex.build(dir)

        assertEquals(listOf("0::0+1", "1:Series:1+2"), index.describe())
        assertCoversAllPages(index)
    }

    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
