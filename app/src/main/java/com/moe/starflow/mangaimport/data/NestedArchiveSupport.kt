package com.moe.starflow.mangaimport.data

import com.moe.starflow.utils.LogCollector
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.ZipFile

/**
 * 嵌套压缩包枚举与流式解出工具。
 *
 * 保持外层主压缩包单文件不拆包，通过 `"!/"` 虚拟定位内部子压缩包及页条目
 * （例如 `Vol1/ch01.cbz!/001.jpg`），确保导入、索引、阅读与元数据读取使用同一顺序。
 */
internal object NestedArchiveSupport {

    private const val TAG = "NestedArchiveSupport"
    const val SEPARATOR = "!/"
    private const val MAX_DEPTH = 4
    private const val MAX_ENTRIES = 200_000
    private const val ROOT_IMAGES_KEY = "__root_images__"

    data class PageItem(val entry: String, val chapterKey: String)

    data class EnumeratedArchive(
        val pages: List<PageItem>,
        val chapters: List<MangaChapter>,
        val hasNestedArchives: Boolean,
        val skippedProblems: List<String> = emptyList(),
    )

    fun hasNested(entry: String): Boolean = SEPARATOR in entry

    fun splitFirst(entry: String): Pair<String, String> {
        val idx = entry.indexOf(SEPARATOR)
        require(idx > 0) { "Not a nested archive entry: $entry" }
        return entry.substring(0, idx) to entry.substring(idx + SEPARATOR.length)
    }

    /** 供导出命名使用：把 `"ch01.cbz!/001.jpg"` 规整成 `"ch01.cbz/001.jpg"`。 */
    fun exportEntryPath(entry: String): String = entry.replace(SEPARATOR, "/")

    /** 从章节 key 推导界面展示用的章标题（剥去子压缩包扩展名，保留父卷前缀）。 */
    fun displayTitleForNestedKey(chapterKey: String): String {
        if (chapterKey.isEmpty() || chapterKey == ROOT_IMAGES_KEY) return ""
        val clean = chapterKey.removePrefix("dir:")
        if (!hasNested(clean)) {
            return stripArchiveExtension(clean)
        }
        return clean.split(SEPARATOR).joinToString(" · ") { stripArchiveExtension(it) }
    }

    /** 根据已展开的 [MangaPageRef] 生成嵌套归档的章节区间表。 */
    fun chaptersFromStandalonePages(pages: List<MangaPageRef>): List<MangaChapter> {
        if (pages.isEmpty()) return emptyList()
        val groups = LinkedHashMap<String, MutableList<MangaPageRef>>()
        pages.forEach { page -> groups.getOrPut(page.chapter) { mutableListOf() }.add(page) }
        val nonRootDirs = groups.keys
            .filter { it.isNotEmpty() && it != ROOT_IMAGES_KEY && !it.startsWith("dir:") }
            .map { it.substringBefore(SEPARATOR).replace('\\', '/').trim('/') }
        val commonPrefix = if (nonRootDirs.isNotEmpty()) {
            MangaSourceIndex.commonWrapperPrefix(nonRootDirs) { false }
        } else ""
        val hasRootChapter = groups.containsKey(ROOT_IMAGES_KEY) && groups.size > 1
        var start = 0
        var nonRootNumber = 1
        return groups.entries.map { (key, refs) ->
            val title = when {
                key.isEmpty() || key == ROOT_IMAGES_KEY -> ""
                key.startsWith("dir:") -> key.removePrefix("dir:")
                hasNested(key) -> {
                    val first = key.substringBefore(SEPARATOR).removePrefix(commonPrefix)
                    val rest = key.substringAfter(SEPARATOR)
                    "${stripArchiveExtension(first)} · ${displayTitleForNestedKey(rest)}"
                }
                else -> stripArchiveExtension(key.removePrefix(commonPrefix))
            }
            val number = if (key == ROOT_IMAGES_KEY && hasRootChapter) 0 else nonRootNumber++
            MangaChapter(number, title, start, refs.size).also { start += refs.size }
        }
    }

    private fun commonDirPrefix(paths: List<String>): String {
        var current = paths
        var prefix = ""
        while (true) {
            val dirs = current.map { it.substringBeforeLast('/', "") }
            if (dirs.any { it.isEmpty() }) break
            val tops = dirs.map { it.substringBefore('/') }.toSet()
            if (tops.size != 1) break
            val root = tops.first()
            prefix += "$root/"
            current = current.map { it.removePrefix("$root/") }
        }
        return prefix
    }

    private fun stripArchiveExtension(path: String): String {
        val normalized = path.replace('\\', '/').trim('/')
        if (!MangaSourceIndex.supported(normalized)) return normalized.substringAfterLast('/')
        val dot = normalized.lastIndexOf('.')
        val slash = normalized.lastIndexOf('/')
        return if (dot > slash + 1) normalized.substring(0, dot) else normalized
    }

    fun enumerate(
        archive: File,
        tempRoot: File,
        depth: Int = 0,
    ): EnumeratedArchive {
        val inspection = ArchiveTypes.inspect(archive)
        inspection.readFailure?.let { throw it }
        return when (inspection.kind) {
            ArchiveKind.PDF -> {
                val count = PdfPageRenderer(archive).use { pdf ->
                    val c = pdf.pageCount
                    if (c <= 0) throw IOException("PDF 没有可读页面：${archive.name}")
                    c
                }
                val keys = PdfPageKeys.all(count)
                EnumeratedArchive(
                    pages = keys.map { PageItem(it, "") },
                    chapters = listOf(MangaChapter(1, "", 0, count)),
                    hasNestedArchives = false,
                )
            }
            ArchiveKind.ZIP, ArchiveKind.RAR, ArchiveKind.SEVEN_ZIP ->
                enumerateArchive(archive, inspection.kind, tempRoot, depth)
            ArchiveKind.UNKNOWN -> throw IOException("不支持的漫画内容：${archive.name}")
        }
    }

    private fun enumerateArchive(
        archive: File,
        kind: ArchiveKind,
        tempRoot: File,
        depth: Int,
    ): EnumeratedArchive {
        val rawNames = listEntryNames(archive, kind) ?: return EnumeratedArchive(emptyList(), emptyList(), false)
        if (rawNames.size > MAX_ENTRIES) throw IOException("压缩包条目过多：${archive.name}")
        val images = rawNames.filter(ArchivedMangaReader::isImageFile)
        val nestedArchives = if (depth < MAX_DEPTH) rawNames.filter { MangaSourceIndex.supported(it) } else emptyList()

        if (nestedArchives.isEmpty()) {
            val split = MangaChapterSplitter.split(images)
            return EnumeratedArchive(
                pages = split.keys.map { PageItem(it, "") },
                chapters = split.chapters,
                hasNestedArchives = false,
            )
        }

        // 同时存在子压缩包（以及可能的散图 / 子目录）：与目录书共用外壳剥壳规则后分组分章
        val allRaw = images + nestedArchives
        val imageSet = images.toHashSet()
        val stripped = stripCommonRoot(allRaw, imageSet)

        data class Bucket(
            val key: String,
            val title: String,
            val sortKey: String,
            val pages: List<PageItem>,
        )

        val folderGroups = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        val rootImages = mutableListOf<Pair<String, String>>()
        val archiveItems = mutableListOf<Pair<String, String>>() // orig to rel

        for ((orig, rel) in stripped) {
            if (orig in imageSet) {
                val dir = rel.substringBeforeLast('/', "")
                if (dir.isEmpty()) {
                    rootImages += orig to rel
                } else {
                    val top = dir.substringBefore('/')
                    folderGroups.getOrPut(top) { mutableListOf() }.add(orig to rel)
                }
            } else {
                archiveItems += orig to rel
            }
        }

        val natural = ArchivedMangaReader.naturalComparator()
        val buckets = mutableListOf<Bucket>()

        folderGroups.forEach { (dirName, entries) ->
            val sorted = entries.sortedWith(compareBy(natural) { it.second })
            val key = "dir:$dirName"
            buckets += Bucket(
                key = key,
                title = dirName,
                sortKey = dirName,
                pages = sorted.map { PageItem(it.first, key) },
            )
        }

        var firstNestedError: Exception? = null
        val skippedProblems = mutableListOf<String>()
        val nestedWorkDir = File(tempRoot, "enum_${UUID.randomUUID()}")
        try {
            for ((orig, rel) in archiveItems) {
                val ext = orig.substringAfterLast('.', "bin").lowercase()
                val staged = File(nestedWorkDir, "${UUID.randomUUID()}.$ext")
                try {
                    nestedWorkDir.mkdirs()
                    if (!extractEntryToFile(archive, kind, orig, staged)) continue
                    val inner = enumerate(staged, nestedWorkDir, depth + 1)
                    if (inner.skippedProblems.isNotEmpty()) {
                        skippedProblems += inner.skippedProblems.map { "$orig$SEPARATOR$it" }
                    }
                    if (inner.pages.isEmpty()) continue
                    if (inner.hasNestedArchives && inner.chapters.size > 1) {
                        val relBase = stripArchiveExtension(rel)
                        inner.chapters.forEach { subChapter ->
                            val subPages = inner.pages.subList(subChapter.startPage, subChapter.endPage + 1)
                            val firstSubKey = subPages.firstOrNull()?.chapterKey.orEmpty()
                            val combinedKey = if (firstSubKey.isEmpty()) orig else "$orig$SEPARATOR$firstSubKey"
                            val subTitle = subChapter.title.ifBlank {
                                displayTitleForNestedKey(firstSubKey).ifBlank { "第${subChapter.number}章" }
                            }
                            buckets += Bucket(
                                key = combinedKey,
                                title = "$relBase · $subTitle",
                                sortKey = "$rel/${subChapter.number.toString().padStart(6, '0')}_$subTitle",
                                pages = subPages.map { PageItem("$orig$SEPARATOR${it.entry}", combinedKey) },
                            )
                        }
                    } else {
                        buckets += Bucket(
                            key = orig,
                            title = stripArchiveExtension(rel),
                            sortKey = rel,
                            pages = inner.pages.map { PageItem("$orig$SEPARATOR${it.entry}", orig) },
                        )
                    }
                } catch (e: Exception) {
                    if (firstNestedError == null) firstNestedError = e
                    skippedProblems += orig
                    LogCollector.w(TAG, "跳过不可读取的子压缩包 $orig: ${e.message}")
                } finally {
                    staged.delete()
                }
            }
        } finally {
            nestedWorkDir.deleteRecursively()
        }

        if (rootImages.isEmpty() && buckets.isEmpty()) {
            firstNestedError?.let { throw it }
            return EnumeratedArchive(emptyList(), emptyList(), true, skippedProblems)
        }

        val sortedBuckets = buckets.sortedWith(compareBy(natural) { it.sortKey })
        val allPages = mutableListOf<PageItem>()
        val chapters = mutableListOf<MangaChapter>()
        val hasRoot = rootImages.isNotEmpty()
        val hasRootChapter = hasRoot && sortedBuckets.isNotEmpty()

        if (hasRoot) {
            val sortedRoot = rootImages.sortedWith(compareBy(natural) { it.second })
            val start = allPages.size
            sortedRoot.forEach { allPages += PageItem(it.first, ROOT_IMAGES_KEY) }
            chapters += MangaChapter(
                number = if (hasRootChapter) 0 else 1,
                title = "",
                startPage = start,
                pageCount = sortedRoot.size,
            )
        }

        sortedBuckets.forEachIndexed { idx, bucket ->
            val start = allPages.size
            allPages += bucket.pages
            chapters += MangaChapter(
                number = if (hasRootChapter) idx + 1 else idx + 1,
                title = bucket.title,
                startPage = start,
                pageCount = bucket.pages.size,
            )
        }

        return EnumeratedArchive(allPages, chapters, hasNestedArchives = true, skippedProblems = skippedProblems)
    }

    /** 将归档内指定条目流式写出到目标文件（支持嵌套 `"!/"` 路径）。 */
    fun extractNestedToFile(
        rootArchive: File,
        nestedEntryPath: String,
        target: File,
        tempRoot: File,
    ): Boolean {
        val chain = nestedEntryPath.split(SEPARATOR)
        var currentFile = rootArchive
        val cleanup = mutableListOf<File>()
        try {
            for (i in 0 until chain.lastIndex) {
                val part = chain[i]
                val ext = part.substringAfterLast('.', "bin").lowercase()
                val hop = File(tempRoot, "hop_${UUID.randomUUID()}.$ext")
                hop.parentFile?.mkdirs()
                val kind = ArchiveTypes.detect(currentFile)
                if (!extractEntryToFile(currentFile, kind, part, hop)) return false
                cleanup += hop
                currentFile = hop
            }
            val lastPart = chain.last()
            val kind = ArchiveTypes.detect(currentFile)
            target.parentFile?.mkdirs()
            return extractEntryToFile(currentFile, kind, lastPart, target)
        } finally {
            cleanup.forEach { it.delete() }
        }
    }

    fun openStream(archive: File, entryPath: String, tempRoot: File): InputStream? {
        if (!hasNested(entryPath)) {
            return openDirectEntry(archive, ArchiveTypes.detect(archive), entryPath)
        }
        val (containerEntry, innerEntry) = splitFirst(entryPath)
        val ext = containerEntry.substringAfterLast('.', "bin").lowercase()
        val tempFile = File(tempRoot, "stream_${UUID.randomUUID()}.$ext")
        return try {
            tempRoot.mkdirs()
            if (!extractEntryToFile(archive, ArchiveTypes.detect(archive), containerEntry, tempFile)) {
                tempFile.delete()
                null
            } else if (hasNested(innerEntry)) {
                val bytes = openStream(tempFile, innerEntry, tempRoot)?.use { it.readBytes() }
                tempFile.delete()
                bytes?.inputStream()
            } else {
                val kind = ArchiveTypes.detect(tempFile)
                if (kind == ArchiveKind.PDF) {
                    val pageIdx = Regex("(\\d+)").find(innerEntry.substringAfterLast('/'))
                        ?.groupValues?.get(1)?.toIntOrNull()?.minus(1)
                        ?: innerEntry.toIntOrNull() ?: 0
                    val bmp = PdfPageRenderer(tempFile).use { it.renderCanonical(pageIdx) }
                    tempFile.delete()
                    bmp?.let {
                        try {
                            val out = java.io.ByteArrayOutputStream()
                            it.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
                            out.toByteArray().inputStream()
                        } finally { it.recycle() }
                    }
                } else {
                    val bytes = openDirectEntry(tempFile, kind, innerEntry)?.use { it.readBytes() }
                    tempFile.delete()
                    bytes?.inputStream()
                }
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    /** 优先严格 UTF-8 打开 ZIP，若含 GBK 本地代码页中文条目名则回退 GBK（与 LibArchiveExtractor 对齐）。 */
    private fun openZipFile(archive: File): ZipFile {
        return try {
            val utf8 = ZipFile(archive, StandardCharsets.UTF_8)
            try {
                val entries = utf8.entries()
                while (entries.hasMoreElements()) {
                    entries.nextElement()
                }
                utf8
            } catch (e: IllegalArgumentException) {
                runCatching { utf8.close() }
                ZipFile(archive, Charset.forName("GBK"))
            }
        } catch (e: IllegalArgumentException) {
            ZipFile(archive, Charset.forName("GBK"))
        }
    }

    private fun validateAndNormalizeEntryName(raw: String): String {
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith('/') || normalized.split('/').any { it == ".." || it == "." }) {
            throw IOException("压缩包包含越界条目：$raw")
        }
        return normalized
    }

    private fun listEntryNames(archive: File, kind: ArchiveKind): List<String>? = when (kind) {
        ArchiveKind.ZIP -> openZipFile(archive).use { zip ->
            if (zip.getEntry("META-INF/container.xml") != null) return null
            val seen = HashSet<String>()
            val out = mutableListOf<String>()
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val normalized = validateAndNormalizeEntryName(entry.name)
                if (!seen.add(normalized)) {
                    throw IOException("压缩包包含重名条目：${entry.name}")
                }
                out += normalized
            }
            out
        }
        ArchiveKind.RAR, ArchiveKind.SEVEN_ZIP -> LibraryArchiveReader.acquire(archive).use { lease ->
            lease.reader.entries.filter { !it.endsWith("/") }.map { it.replace('\\', '/') }
        }
        else -> null
    }

    private fun openDirectEntry(archive: File, kind: ArchiveKind, entryName: String): InputStream? = when (kind) {
        ArchiveKind.ZIP -> {
            val zip = openZipFile(archive)
            val entry = zip.getEntry(entryName)
                ?: zip.entries().asSequence().firstOrNull { it.name.replace('\\', '/') == entryName }
            if (entry == null) {
                zip.close()
                null
            } else {
                val inner = zip.getInputStream(entry)
                object : InputStream() {
                    override fun read(): Int = inner.read()
                    override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
                    override fun close() {
                        try { inner.close() } finally { zip.close() }
                    }
                }
            }
        }
        ArchiveKind.RAR, ArchiveKind.SEVEN_ZIP -> {
            val lease = LibraryArchiveReader.acquire(archive)
            try {
                val bytes = lease.reader.openEntry(entryName).use { it.readBytes() }
                bytes.inputStream()
            } finally {
                lease.close()
            }
        }
        else -> null
    }

    fun extractEntryToFile(archive: File, kind: ArchiveKind, entryName: String, target: File): Boolean {
        target.parentFile?.mkdirs()
        return when (kind) {
            ArchiveKind.ZIP -> openZipFile(archive).use { zip ->
                val entry = zip.getEntry(entryName)
                    ?: zip.entries().asSequence().firstOrNull { it.name.replace('\\', '/') == entryName }
                    ?: return false
                zip.getInputStream(entry).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                true
            }
            ArchiveKind.RAR, ArchiveKind.SEVEN_ZIP -> LibraryArchiveReader.acquire(archive).use { lease ->
                lease.reader.openEntry(entryName).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                true
            }
            else -> false
        }
    }

    private fun stripCommonRoot(paths: List<String>, imageSet: Set<String>): List<Pair<String, String>> {
        val normalized = paths.map { it.replace('\\', '/').trim('/') }
        val prefix = MangaSourceIndex.commonWrapperPrefix(normalized) { paths[it] in imageSet }
        return paths.indices.map { i ->
            val rel = if (prefix.isNotEmpty() && normalized[i].startsWith(prefix)) {
                normalized[i].removePrefix(prefix)
            } else {
                normalized[i]
            }
            paths[i] to rel
        }
    }
}
