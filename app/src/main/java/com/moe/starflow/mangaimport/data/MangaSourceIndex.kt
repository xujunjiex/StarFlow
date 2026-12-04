package com.moe.starflow.mangaimport.data

import com.moe.starflow.library.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** Portable page identities contain no local database id or provider document id. */
data class MangaPageRef(val path: String, val kind: String, val entry: String, val chapter: String,
    val bytes: Long, val missing: Boolean = false, val modifiedAt: Long = 0, val sourceMissing: Boolean = false) {
    val key: String get() = JSONArray(listOf(path, kind, entry)).toString()
    fun json() = JSONObject().put("path", path).put("kind", kind).put("entry", entry)
        .put("chapter", chapter).put("bytes", bytes).put("missing", missing).put("modifiedAt", modifiedAt).put("sourceMissing", sourceMissing)
}

data class MangaSourceIndex(val pages: List<MangaPageRef>, val problems: List<String> = emptyList(), val standalone: Boolean = false) {
    val chapters: List<MangaChapter> get() {
        if (standalone) {
            if (pages.any { NestedArchiveSupport.hasNested(it.entry) }) {
                return NestedArchiveSupport.chaptersFromStandalonePages(pages)
            }
            return if (pages.firstOrNull()?.kind == "PDF") listOf(MangaChapter(1, "", 0, pages.size))
                else MangaChapterSplitter.split(pages.map { it.entry }).chapters
        }
        val groups = pages.groupBy { it.chapter }
        var start = 0
        return groups.entries.mapIndexed { i, (key, refs) ->
            val title = when {
                key.isEmpty() -> ""
                NestedArchiveSupport.hasNested(key) -> {
                    val outer = key.substringBefore(NestedArchiveSupport.SEPARATOR).let {
                        if (supported(it)) File(it).nameWithoutExtension else File(it).name
                    }
                    val inner = NestedArchiveSupport.displayTitleForNestedKey(key.substringAfter(NestedArchiveSupport.SEPARATOR))
                    if (inner.isEmpty()) outer else "$outer · $inner"
                }
                // 章单位是**容器文件本身**时去掉扩展名（不能仅凭 `refs.any { kind != "IMAGE" }`：
                // 像 `Vol.1/part1.cbz` 这种带点的章目录也会因此被当成容器而截掉 `.1`）。
                refs.any {
                    it.kind != "IMAGE" &&
                        it.path.replace('\\', '/').substringAfterLast('/') == key &&
                        supported(key)
                } -> File(key).nameWithoutExtension
                else -> File(key).name
            }
            MangaChapter(if (groups.containsKey("") && groups.size > 1) i else i + 1,
                title, start, refs.size).also { start += refs.size }
        }
    }
    fun json() = JSONObject().put("version", VERSION).put("pages", JSONArray(pages.map { it.json() }))
        .put("problems", JSONArray(problems)).put("standalone", standalone)
    fun store(session: LibrarySession, uuid: String): String {
        val path = ".starflow/books/$uuid/source-index/${UUID.randomUUID()}.json"
        val bytes = json().toString().toByteArray(Charsets.UTF_8)
        // The authoritative book records must retain page identities even if the source directory is cleared.
        session.recordArchive(path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
        session.local(path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
        return path
    }
    companion object {
        fun pruneOldFiles(session: LibrarySession, uuid: String, keepPath: String) {
            val keepName = keepPath.substringAfterLast('/')
            if (keepName.isBlank()) return
            val dirRel = ".starflow/books/$uuid/source-index"
            listOf(session.recordArchive(dirRel), session.local(dirRel)).forEach { dir ->
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && file.name.endsWith(".json") && file.name != keepName) {
                        runCatching { file.delete() }
                    }
                }
            }
        }

        const val VERSION = 1
        fun parse(text: String): MangaSourceIndex {
            val json = JSONObject(text)
            require(json.getInt("version") == VERSION) { "Unsupported manga source index" }
            val rows = json.getJSONArray("pages")
            return MangaSourceIndex((0 until rows.length()).map { i -> rows.getJSONObject(i).let {
                MangaPageRef(safeLibraryPath(it.getString("path")), it.getString("kind"), it.getString("entry"),
                    it.getString("chapter"), it.optLong("bytes"), it.optBoolean("missing"), it.optLong("modifiedAt"), it.optBoolean("sourceMissing", it.optBoolean("missing")))
            } }, json.optJSONArray("problems")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty(), json.optBoolean("standalone"))
        }
        fun load(session: LibrarySession, path: String): MangaSourceIndex? = path.takeIf { it.isNotBlank() }?.let {
            require(safeLibraryPath(it).startsWith(".starflow/books/"))
            val retained = session.recordArchive(it)
            parse((if (retained.isFile) retained else LibrarySources.file(session.local(it))).readText(Charsets.UTF_8))
        }
        fun forRoot(root: File): MangaSourceIndex? {
            val (session, path) = LibrarySessions.findFile(root) ?: return null
            val book = session.books("manga").firstOrNull { it.source == path } ?: return null
            return load(session, JSONObject(book.body).optString("sourceIndexPath"))
        }
        fun supported(name: String) = name.substringAfterLast('.').lowercase() in setOf("pdf", "zip", "cbz", "rar", "cbr", "7z")

        /** Enumerate each directory once. Unchanged containers reuse their immutable page table. */
        fun build(root: File, previous: MangaSourceIndex? = null, onlyPath: String? = null, sourceNode: LibraryNode? = null): MangaSourceIndex {
            val located = LibrarySessions.findFile(root)
            val prefix = located?.second.orEmpty()
            val staged = if (onlyPath == null && located?.first?.books("manga")?.none { it.source == prefix } != false)
                root.walkTopDown().onFail { _, error -> throw error }.filter { it.isFile }.map { Triple(it.relativeTo(root).invariantSeparatorsPath, it.length(), it.lastModified()) }.toList() else emptyList()
            val nodes = if (onlyPath != null) {
                val backend = located?.first?.storage
                if (sourceNode != null) listOf(Triple(onlyPath, sourceNode.size, sourceNode.modifiedAt))
                else if (backend != null && backend.exists(prefix)) backend.list(prefix).filter { it.path.substringAfterLast('/') == onlyPath }
                    .map { Triple(onlyPath, it.size, it.modifiedAt) }.ifEmpty {
                        listOf(File(root, onlyPath)).filter { it.isFile }.map { Triple(onlyPath, it.length(), it.lastModified()) }
                    }
                else listOf(File(root, onlyPath)).filter { it.isFile }.map { Triple(onlyPath, it.length(), it.lastModified()) }
            } else if (staged.isNotEmpty()) staged else LibrarySources.listFiles(root)?.filter { !it.directory }?.map {
                Triple(it.path.removePrefix("$prefix/"), it.size, it.modifiedAt)
            } ?: root.walkTopDown().onFail { _, error -> throw error }.filter { it.isFile && !it.isHidden }.map {
                Triple(it.relativeTo(root).invariantSeparatorsPath, it.length(), it.lastModified())
            }.toList()
            val old = previous?.pages.orEmpty().groupBy { it.path }
            val pages = mutableListOf<MangaPageRef>()
            val problems = mutableListOf<String>()
            val present = hashSetOf<String>()
            nodes.forEach { (path, bytes, modifiedAt) ->
                if (path.split('/').any { it.startsWith('.') } || (!ArchivedMangaReader.isImageFile(path) && !supported(path))) return@forEach
                safeLibraryPath(path)
                require(File(root, path).canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Source escapes book directory" }
                present += path
                val chapter = if ('/' in path) path.substringBefore('/') else if (supported(path)) path else ""
                val cached = old[path]
                if (cached != null && bytes >= 0 && modifiedAt > 0 && cached.all { !it.sourceMissing && it.bytes == bytes && it.modifiedAt == modifiedAt }) {
                    pages += cached; return@forEach
                }
                val file = File(root, path)
                if (ArchivedMangaReader.isImageFile(path)) {
                    pages += MangaPageRef(path, "IMAGE", "", chapter, bytes, modifiedAt = modifiedAt)
                }
                else {
                    val local = LibrarySources.file(file, forceReload = previous != null)
                    when (val kind = ArchiveTypes.detect(local)) {
                        ArchiveKind.PDF -> PdfPageRenderer(local).use { pdf ->
                            val count = pdf.pageCount
                            if (count <= 0) throw IOException("PDF 没有可读页面：$path")
                            if (cached != null && cached.size != count) {
                                problems += path
                                pages += cached.map { it.copy(missing = false, sourceMissing = false) }
                            } else repeat(count) { pages += MangaPageRef(path, "PDF", it.toString(), chapter, bytes, modifiedAt = modifiedAt) }
                        }
                        ArchiveKind.ZIP, ArchiveKind.RAR, ArchiveKind.SEVEN_ZIP -> {
                            if (kind == ArchiveKind.ZIP && java.util.zip.ZipFile(local).use { it.getEntry("META-INF/container.xml") != null }) return@forEach
                            val tempRoot = File(located?.first?.app?.cacheDir
                                ?: File(System.getProperty("java.io.tmpdir") ?: local.parent ?: "."), "nested_index")
                            val enumerated = NestedArchiveSupport.enumerate(local, tempRoot)
                            if (enumerated.skippedProblems.isNotEmpty()) {
                                problems += path
                            }
                            val entrySet = enumerated.pages.mapTo(HashSet()) { it.entry }
                            enumerated.pages.forEach { item ->
                                val chap = if (onlyPath != null) {
                                    if (enumerated.hasNestedArchives) item.chapterKey else chapter
                                } else if (enumerated.hasNestedArchives && item.chapterKey.isNotEmpty()) {
                                    "$path${NestedArchiveSupport.SEPARATOR}${item.chapterKey}"
                                } else chapter
                                pages += MangaPageRef(path, kind.name, item.entry, chap, bytes, modifiedAt = modifiedAt)
                            }
                            cached?.filter { it.entry !in entrySet }?.forEach { pages += it.copy(missing = true, sourceMissing = false, bytes = bytes, modifiedAt = modifiedAt) }
                        }
                        else -> throw IOException("不支持的漫画内容：$path")
                    }
                }
            }
            old.filterKeys { it !in present }.values.flatten().forEach { pages += it.copy(missing = true, sourceMissing = true) }
            // 目录书的章键必须在**排序之前**按「剥掉公共外层目录」重推：章分组同时决定页序与章区间。
            if (onlyPath == null) applyDirectoryChapterKeys(pages)
            val natural = ArchivedMangaReader.naturalComparator()
            if (onlyPath != null) {
                val ordered = if (pages.firstOrNull()?.kind == "PDF" && pages.none { NestedArchiveSupport.hasNested(it.entry) }) {
                    pages
                } else if (pages.any { NestedArchiveSupport.hasNested(it.entry) }) {
                    pages
                } else {
                    val byEntry = pages.associateBy { it.entry }
                    MangaChapterSplitter.split(byEntry.keys.toList()).keys.map(byEntry::getValue)
                }
                return MangaSourceIndex(ordered, problems, standalone = true)
            }
            val ordered = pages.groupBy { it.chapter }.toSortedMap(chapterComparator(natural)).values.flatMap { chapterPages ->
                // Containers keep their authoritative page order (PDF numbers are not filename strings).
                chapterPages.groupBy { it.path }.toSortedMap(natural).values.flatMap { sourcePages ->
                    if (sourcePages.first().kind in setOf("ZIP", "RAR", "SEVEN_ZIP") &&
                        sourcePages.none { NestedArchiveSupport.hasNested(it.entry) }) {
                        val byEntry = sourcePages.associateBy { it.entry }
                        MangaChapterSplitter.split(byEntry.keys.toList()).keys.map(byEntry::getValue)
                    } else sourcePages
                }
            }
            return MangaSourceIndex(ordered, problems)
        }

        /**
         * 目录书的章键 = **剥掉所有页共有的外层目录后**的第一层（与 [MangaChapterSplitter] 同规则）。
         *
         * ⚠️ 以前直接取 `path.substringBefore('/')`：书多包一层目录时
         * （`Book/Series/ch1/...`、`Book/Series/ch1.cbz`），整本会被并成「Series」一章 ——
         * 顶部胶囊、进度条、章目录都只剩一章，翻页时显示的是**整本页数**（用户报的 bug）。
         * 同一个压缩包直接导入时切分器会剥壳，两条路径必须同源。
         *
         * 规则：
         * - 图片页：章 = 剥壳后所在目录的第一段；直接躺在公共外层目录里的散图 = 第0章（`""`）。
         * - 容器页（zip/rar/7z/pdf）：章 = 剥壳后的第一段目录；容器在根上就是文件名本身。
         *   嵌套子压缩包保留容器完整相对路径 + `"!/子章"`（同目录两个容器的同名子章不能撞键）。
         * - 整本只有一层图片目录时保留该目录名（单章书不因为剥壳丢掉章名）。
         *
         * 必须在排序前调用：章分组同时决定页序与章区间。
         */
        /**
         * 共享外壳剥壳规则（目录书与独立嵌套压缩包同源）：
         * 当所有子目录项共享同一顶层目录 `top` 时，即使根目录存在封面图或附属文件，
         * 只要剥壳不会把散图掉入根目录且 `top/` 内含 ≥2 个子章，就继续剥除 `top/`。
         */
        internal fun commonWrapperPrefix(paths: List<String>, isImageAt: (Int) -> Boolean): String {
            if (paths.isEmpty()) return ""
            var current = paths.map { it.replace('\\', '/').trim('/') }
            var prefix = ""
            while (true) {
                val dirIndices = current.indices.filter { '/' in current[it] }
                if (dirIndices.isEmpty()) break
                val top = current[dirIndices[0]].substringBefore('/')
                if (dirIndices.any { current[it].substringBefore('/') != top }) break
                val hasRoot = dirIndices.size < current.size
                if (hasRoot) {
                    val dropsImageToRoot = dirIndices.any { i ->
                        val next = current[i].removePrefix("$top/")
                        isImageAt(i) && '/' !in next
                    }
                    if (dropsImageToRoot) break
                    val innerChapters = dirIndices.mapTo(LinkedHashSet()) { i ->
                        val next = current[i].removePrefix("$top/")
                        if ('/' in next) next.substringBefore('/') else next
                    }
                    if (innerChapters.size < 2) break
                }
                prefix += "$top/"
                current = current.map { if ('/' in it) it.removePrefix("$top/") else it }
            }
            return prefix
        }

        internal fun directoryWrapperPrefix(pages: List<MangaPageRef>): String =
            commonWrapperPrefix(pages.map { it.path }) { pages[it].kind == "IMAGE" }

        private fun applyDirectoryChapterKeys(pages: MutableList<MangaPageRef>) {
            val normalized = pages.map { it.path.replace('\\', '/') }
            val prefix = directoryWrapperPrefix(pages)
            val singleImageFolder = prefix.isNotEmpty() && pages.indices.all { i ->
                pages[i].kind == "IMAGE" && '/' !in normalized[i].removePrefix(prefix)
            }
            val rootName = if (singleImageFolder) prefix.trimEnd('/').substringAfterLast('/') else null
            for (i in pages.indices) {
                val page = pages[i]
                val relative = normalized[i].removePrefix(prefix)
                // 嵌套章的后缀与外壳目录无关：老键 "path!/inner"、新键 "rel!/inner" 都取 "!/inner"。
                val nested = if (page.kind != "IMAGE" && NestedArchiveSupport.hasNested(page.chapter)) {
                    NestedArchiveSupport.SEPARATOR + page.chapter.substringAfter(NestedArchiveSupport.SEPARATOR)
                } else ""
                val base = when {
                    page.kind == "IMAGE" -> {
                        val dir = relative.substringBeforeLast('/', "")
                        when {
                            dir.isNotEmpty() -> dir.substringBefore('/')
                            rootName != null -> rootName
                            else -> ""
                        }
                    }
                    // 嵌套子压缩包自带章粒度：保留容器完整相对路径，避免同目录两个容器的同名子章撞键。
                    nested.isNotEmpty() -> relative
                    '/' in relative -> relative.substringBefore('/')
                    else -> relative
                }
                pages[i] = page.copy(chapter = base + nested)
            }
        }

        /** 一组相对目录的公共前缀（按路径段对齐）；空表或没有公共段时返回 `""`。 */
        internal fun commonDirPrefix(dirs: List<String>): String {
            if (dirs.isEmpty()) return ""
            val split = dirs.map { dir ->
                dir.replace('\\', '/').trim('/').split('/').filter { it.isNotEmpty() }
            }
            val limit = split.minOf { it.size }
            var n = 0
            while (n < limit && split.all { it[n] == split.first()[n] }) n++
            return split.first().take(n).joinToString("/")
        }

        private fun chapterComparator(natural: Comparator<String>): Comparator<String> = Comparator { a, b ->
            if (a == b) return@Comparator 0
            val aNested = NestedArchiveSupport.hasNested(a)
            val bNested = NestedArchiveSupport.hasNested(b)
            val aPrefix = if (aNested) a.substringBefore(NestedArchiveSupport.SEPARATOR) else a
            val bPrefix = if (bNested) b.substringBefore(NestedArchiveSupport.SEPARATOR) else b
            val prefixCmp = natural.compare(aPrefix, bPrefix)
            if (prefixCmp != 0) return@Comparator prefixCmp
            if (!aNested || !bNested) return@Comparator aNested.compareTo(bNested)
            val aRest = a.substringAfter(NestedArchiveSupport.SEPARATOR)
            val bRest = b.substringAfter(NestedArchiveSupport.SEPARATOR)
            val aRoot = aRest == "__root_images__"
            val bRoot = bRest == "__root_images__"
            if (aRoot != bRoot) return@Comparator if (aRoot) -1 else 1
            natural.compare(aRest.removePrefix("dir:"), bRest.removePrefix("dir:"))
        }
    }
}
