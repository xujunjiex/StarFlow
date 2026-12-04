package com.moe.starflow.library

import android.content.Context
import com.moe.starflow.mangaimport.data.MangaChapter
import com.moe.starflow.mangaimport.data.MangaSourceIndex
import com.moe.starflow.mangaimport.data.NestedArchiveSupport
import com.moe.starflow.mangaimport.reader.ReaderActivityRegistry
import com.moe.starflow.mangaimport.translate.ReaderEraseGeometryStore
import com.moe.starflow.mangaimport.translate.ReaderTranslationHub
import com.moe.starflow.sr.SrProcessor
import com.moe.starflow.sr.SrStore
import com.moe.starflow.utils.LogCollector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

enum class ChapterDeleteMode {
    /** 文件夹漫画的独立子目录/子压缩包/子 PDF：物理删除原文件并清理记录。 */
    DELETE_DIRECTORY_CHAPTER,
    /** 原文件已被外部删除留下的缺失占位章节：移除占位并重排后续页码。 */
    REMOVE_MISSING_PLACEHOLDER,
    /** 单文件整包内的虚拟章节：不支持物理删单章文件，仅清理本章处理记录。 */
    CLEAR_RECORDS_ONLY,
}

data class ChapterInspection(
    val chapter: MangaChapter,
    val chapterKey: String,
    val mode: ChapterDeleteMode,
    val isLastChapter: Boolean,
    val translationCount: Int,
    val srCount: Int,
    val missingPageCount: Int,
    val totalPageCount: Int,
    val canCleanPartialMissing: Boolean,
)

/** 漫画单章删除、缺失占位清理及页码/擦除几何/超分记录重排。 */
object MangaChapterManager {

    private const val TAG = "MangaChapterManager"
    private const val LOCK_WAIT_TIMEOUT_MS = 10_000L
    /** 应用级破坏性提交协程域：不随 Activity 旋转/返回取消，防止 DB 与磁盘状态撕裂。 */
    private val mutationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 统一判定章节删除模式：目录书中若任一页路径仍被其他章共享，仅清理记录不删容器。 */
    internal fun classifyDeleteMode(
        isDirectoryBook: Boolean,
        index: MangaSourceIndex?,
        range: IntRange,
        chapterPages: List<com.moe.starflow.mangaimport.data.MangaPageRef>,
        allMissing: Boolean,
        clearOnly: Boolean = false,
    ): ChapterDeleteMode {
        if (clearOnly) return ChapterDeleteMode.CLEAR_RECORDS_ONLY
        if (allMissing && index != null) return ChapterDeleteMode.REMOVE_MISSING_PLACEHOLDER
        val sharesContainerFile = isDirectoryBook && index != null && chapterPages.any { page ->
            index.pages.withIndex().any { (idx, other) -> idx !in range && other.path == page.path }
        }
        return if (isDirectoryBook && !sharesContainerFile) {
            ChapterDeleteMode.DELETE_DIRECTORY_CHAPTER
        } else {
            ChapterDeleteMode.CLEAR_RECORDS_ONLY
        }
    }

    suspend fun inspectChapter(context: Context, ref: BookRef, chapter: MangaChapter): ChapterInspection = withContext(Dispatchers.IO) {
        LibrarySessions.inspectionLease().use {
            val (session, book) = BookData.resolve(context, ref)
            require(book.kind == "manga") { "仅支持漫画章节管理" }
            val body = JSONObject(book.body)
            val index = MangaSourceIndex.load(session, body.optString("sourceIndexPath"))
            val chapters = index?.chapters ?: MangaChapter.listFromJson(body.optString("chapters"))
            val chapterKey = ChapterMetadataStore.chapterKey(chapter, index)
            val catalog = session.database.catalog()
            val range = chapter.startPage..chapter.endPage
            val translationCount = catalog.bookTranslations(book.id, ref.key).count { it.pageIndex in range }
            val srCount = catalog.bookResolutions(book.id, ref.key).count { it.pageIndex in range }

            val isArchive = body.optBoolean("isArchive")
            val isPdf = body.optBoolean("isPdf")
            val chapterPages = if (index != null && chapter.startPage in index.pages.indices) {
                index.pages.subList(chapter.startPage, (chapter.endPage + 1).coerceAtMost(index.pages.size))
            } else emptyList()
            val bookMissing = session.sourcePresence[book.source] == false || !session.storage.exists(book.source)
            val missingPages = if (bookMissing) chapter.pageCount else chapterPages.count { it.missing }
            val allMissing = chapterPages.isNotEmpty() && chapterPages.all { it.missing }
            val isDirectoryBook = !isArchive && !isPdf && index != null && !index.standalone

            val mode = classifyDeleteMode(
                isDirectoryBook = isDirectoryBook,
                index = index,
                range = range,
                chapterPages = chapterPages,
                allMissing = allMissing,
            )

            ChapterInspection(
                chapter = chapter,
                chapterKey = chapterKey,
                mode = mode,
                isLastChapter = chapters.size <= 1,
                translationCount = translationCount,
                srCount = srCount,
                missingPageCount = missingPages,
                totalPageCount = chapter.pageCount,
                canCleanPartialMissing = isDirectoryBook && !allMissing && missingPages > 0 && index != null,
            )
        }
    }

    suspend fun deleteOrCleanChapter(
        context: Context,
        ref: BookRef,
        chapter: MangaChapter,
        clearOnly: Boolean = false,
    ) {
        val appContext = context.applicationContext
        mutationScope.async {
            val pinned = LibrarySessions.pin(appContext)
            LibraryWork.sourceMutations.withLock {
                val (initialSession, initialBook) = BookData.resolve(pinned, ref)
                val app = initialSession.context(pinned.applicationContext)
                val locked = withTimeoutOrNull(LOCK_WAIT_TIMEOUT_MS) {
                    while (!BookRecordLocks.tryExclusive(ref, includeSources = false)) delay(100)
                    true
                } == true
                if (!locked) throw IOException("作品正在导出或处理中，请稍后重试")
                try {
                    ReaderActivityRegistry.prepareForChapterMutation(ref.key)
                    ReaderTranslationHub.shutdownBook(ref.key)
                    SrProcessor.stopManga(initialBook.id, ref.key)
                    val sourceRoot = initialSession.local(initialBook.source)
                    withTimeoutOrNull(3000) {
                        while (LibrarySources.hasReaders(sourceRoot)) delay(50)
                    }
                    check(!LibrarySources.hasReaders(sourceRoot)) { "阅读器仍在读取该作品，请退出阅读后重试" }

                    val (session, book) = BookData.resolve(pinned, ref)
                    val body = JSONObject(book.body)
                    check(!book.deleting) { "作品正在删除" }
                    val index = MangaSourceIndex.load(session, body.optString("sourceIndexPath"))
                    val chapters = index?.chapters ?: MangaChapter.listFromJson(body.optString("chapters"))
                    val targetChapter = chapters.firstOrNull {
                        it.startPage == chapter.startPage && it.pageCount == chapter.pageCount && it.number == chapter.number
                    } ?: throw IOException("章节列表已变化，请刷新后重试")
                    val range = targetChapter.startPage..targetChapter.endPage
                    val chapterKey = ChapterMetadataStore.chapterKey(targetChapter, index)

                    val isArchive = body.optBoolean("isArchive")
                    val isPdf = body.optBoolean("isPdf")
                    val chapterPages = if (index != null && targetChapter.startPage in index.pages.indices) {
                        index.pages.subList(targetChapter.startPage, (targetChapter.endPage + 1).coerceAtMost(index.pages.size))
                    } else emptyList()
                    val allMissing = chapterPages.isNotEmpty() && chapterPages.all { it.missing }
                    val isDirectoryBook = !isArchive && !isPdf && index != null && !index.standalone

                    val effectiveMode = classifyDeleteMode(
                        isDirectoryBook = isDirectoryBook,
                        index = index,
                        range = range,
                        chapterPages = chapterPages,
                        allMissing = allMissing,
                        clearOnly = clearOnly,
                    )

                    if (effectiveMode == ChapterDeleteMode.CLEAR_RECORDS_ONLY) {
                        withContext(NonCancellable) {
                            session.assertWritable(ref.key)
                            session.importedPageTranslationDao().deletePageRange(book.id, ref.key, range.first, range.last)
                            session.importedPageSrDao().deletePageRange(book.id, ref.key, range.first, range.last)
                            for (p in range) {
                                val pageKey = index?.pages?.getOrNull(p)?.key
                                if (pageKey != null) SrStore.deleteForSource(app, book.id, ref.key, pageKey)
                                else SrStore.deletePage(app, book.id, p, ref.key)
                            }
                            ReaderEraseGeometryStore.deletePageRange(app, ref.key, range.first, range.last)
                            LibrarySessions.changes.value += 1
                        }
                        return@withLock
                    }

                    require(index != null) { "缺少来源索引，无法移除章节" }
                    val remainingPages = index.pages.filterIndexed { i, _ -> i !in range }
                    require(remainingPages.isNotEmpty()) { "不能只剩 0 页，请直接删除整部作品" }

                    val diskTargets = if (effectiveMode == ChapterDeleteMode.DELETE_DIRECTORY_CHAPTER) {
                        resolveAndValidateDiskTargets(session, book, chapterPages, remainingPages)
                    } else emptyList()

                    var nextIndex = 0
                    val mapping = IntArray(index.pages.size) { oldIdx ->
                        if (oldIdx in range) -1 else nextIndex++
                    }
                    val remainingPaths = remainingPages.mapTo(HashSet()) { it.path }
                    val updatedIndex = index.copy(
                        pages = remainingPages,
                        problems = index.problems.filter { it in remainingPaths },
                    )

                    // 先原子提交索引与数据库，再执行磁盘文件、超分产物与擦除几何清理，避免半途取消或校验失败造成文件已删但索引未变。
                    withContext(NonCancellable) {
                        commitIndexMutation(session, book, body, updatedIndex, mapping, range, removedChapterKey = chapterKey)
                        for (p in range) {
                            val pageKey = index.pages.getOrNull(p)?.key ?: continue
                            runCatching { SrStore.deleteForSource(app, book.id, ref.key, pageKey) }
                        }
                        runCatching { ReaderEraseGeometryStore.rekeyPages(app, ref.key, mapping) }
                        if (diskTargets.isNotEmpty()) {
                            deleteValidatedTargetsOnDisk(session, diskTargets)
                        }
                    }
                } finally {
                    BookRecordLocks.endExclusive(ref)
                }
                runCatching { initialSession.flushPending() }
            }
        }.await()
    }

    /** 仅清理某一章中「部分手动删除」留下的缺失页占位。 */
    suspend fun cleanMissingPagesInChapter(
        context: Context,
        ref: BookRef,
        chapter: MangaChapter,
    ) {
        val appContext = context.applicationContext
        mutationScope.async {
            val pinned = LibrarySessions.pin(appContext)
            LibraryWork.sourceMutations.withLock {
                val (initialSession, initialBook) = BookData.resolve(pinned, ref)
                val app = initialSession.context(pinned.applicationContext)
                val locked = withTimeoutOrNull(LOCK_WAIT_TIMEOUT_MS) {
                    while (!BookRecordLocks.tryExclusive(ref, includeSources = false)) delay(100)
                    true
                } == true
                if (!locked) throw IOException("作品正在导出或处理中，请稍后重试")
                try {
                    ReaderActivityRegistry.prepareForChapterMutation(ref.key)
                    ReaderTranslationHub.shutdownBook(ref.key)
                    SrProcessor.stopManga(initialBook.id, ref.key)
                    val sourceRoot = initialSession.local(initialBook.source)
                    withTimeoutOrNull(3000) {
                        while (LibrarySources.hasReaders(sourceRoot)) delay(50)
                    }
                    check(!LibrarySources.hasReaders(sourceRoot)) { "阅读器仍在读取该作品，请退出阅读后重试" }

                    val (session, book) = BookData.resolve(pinned, ref)
                    val body = JSONObject(book.body)
                    val index = MangaSourceIndex.load(session, body.optString("sourceIndexPath"))
                        ?: throw IOException("缺少来源索引")
                    val chapters = index.chapters
                    val targetChapter = chapters.firstOrNull {
                        it.startPage == chapter.startPage && it.pageCount == chapter.pageCount && it.number == chapter.number
                    } ?: throw IOException("章节列表已变化，请刷新后重试")
                    val range = targetChapter.startPage..targetChapter.endPage
                    val removedIndices = range.filter { index.pages.getOrNull(it)?.missing == true }.toSet()
                    if (removedIndices.isEmpty()) return@withLock

                    val remainingPages = index.pages.filterIndexed { i, _ -> i !in removedIndices }
                    require(remainingPages.isNotEmpty()) { "不能只剩 0 页，请直接删除整部作品" }

                    var nextIndex = 0
                    val mapping = IntArray(index.pages.size) { oldIdx ->
                        if (oldIdx in removedIndices) -1 else nextIndex++
                    }
                    val remainingPaths = remainingPages.mapTo(HashSet()) { it.path }
                    val updatedIndex = index.copy(
                        pages = remainingPages,
                        problems = index.problems.filter { it in remainingPaths },
                    )

                    withContext(NonCancellable) {
                        commitIndexMutation(session, book, body, updatedIndex, mapping, removedIndices, removedChapterKey = null)
                        removedIndices.forEach { p ->
                            index.pages.getOrNull(p)?.key?.let {
                                runCatching { SrStore.deleteForSource(app, book.id, ref.key, it) }
                            }
                        }
                        runCatching { ReaderEraseGeometryStore.rekeyPages(app, ref.key, mapping) }
                    }
                } finally {
                    BookRecordLocks.endExclusive(ref)
                }
                runCatching { initialSession.flushPending() }
            }
        }.await()
    }

    private suspend fun commitIndexMutation(
        session: LibrarySession,
        book: LibraryBook,
        body: JSONObject,
        updatedIndex: MangaSourceIndex,
        mapping: IntArray,
        removedIndices: Iterable<Int>,
        removedChapterKey: String?,
    ) {
        val removedSet = removedIndices.toHashSet()
        val remainingKeys = updatedIndex.pages.mapTo(HashSet()) { it.key }
        fun filterKeys(raw: String): String {
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return "[]"
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val k = arr.optString(i)
                if (k in remainingKeys) out.put(k)
            }
            return out.toString()
        }

        val newIndexPath = updatedIndex.store(session, book.uuid)
        body.put("sourceIndexPath", newIndexPath)
            .put("pageCount", updatedIndex.pages.size)
            .put("chapters", MangaChapter.listToJson(updatedIndex.chapters))
            .put("missingPages", updatedIndex.pages.count { it.missing })
            .put("changedPages", updatedIndex.pages.count { !it.missing && it.path in updatedIndex.problems })
            .put("missingRecordKeys", filterKeys(body.optString("missingRecordKeys", "[]")))
            .put("ignoredMissingRecordKeys", filterKeys(body.optString("ignoredMissingRecordKeys", "[]")))
        val metadataRevision = removedChapterKey?.let { ChapterMetadataStore.removeChapterKeyInBody(body, it) }
        val oldReadPage = body.optInt("lastReadPage", 0)
        if (oldReadPage in removedSet) {
            body.put("lastReadPage", 0).put("lastReadAt", 0L)
            if (body.has("lastReadChapter")) body.put("lastReadChapter", 0)
        } else {
            val mapped = mapping.getOrNull(oldReadPage) ?: -1
            if (mapped >= 0) {
                body.put("lastReadPage", mapped)
                if (body.has("lastReadChapter")) {
                    val mappedChapter = updatedIndex.chapters.indexOfFirst { it.containsPage(mapped) }.coerceAtLeast(0)
                    body.put("lastReadChapter", mappedChapter)
                }
            } else {
                body.put("lastReadPage", 0).put("lastReadAt", 0L)
                if (body.has("lastReadChapter")) body.put("lastReadChapter", 0)
            }
        }
        session.updateMangaLayout(book, body, mapping)
        runCatching { MangaSourceIndex.pruneOldFiles(session, book.uuid, newIndexPath) }
        if (metadataRevision != null) {
            runCatching {
                session.database.runInTransaction {
                    MangaDescriptions.enqueue(session, book.uuid, metadataRevision, scope = "chapter")
                }
            }
        }
        SrStore.bindPages(book.id, "${session.locationId}:manga:${book.uuid}", updatedIndex.pages.map { it.key })
        LibrarySessions.changes.value += 1
    }

    private fun resolveAndValidateDiskTargets(
        session: LibrarySession,
        book: LibraryBook,
        chapterPages: List<com.moe.starflow.mangaimport.data.MangaPageRef>,
        remainingPages: List<com.moe.starflow.mangaimport.data.MangaPageRef>,
    ): List<String> {
        val remainingNormalized = remainingPages.mapTo(HashSet()) { it.path.replace('\\', '/') }
        // ⚠️ 删除目标一律从**页路径**推导：章键是剥过公共外层目录的标签（`Book/Series/ch1` 的键是 `ch1`），
        // 拿章键拼路径会删错位置甚至删到别的章。见 MangaSourceIndex.applyDirectoryChapterKeys。
        val dir = if (chapterPages.any { it.chapter.isNotEmpty() }) {
            MangaSourceIndex.commonDirPrefix(
                chapterPages.map { it.path.replace('\\', '/').substringBeforeLast('/', "") }
            )
        } else ""
        // 整章独占该目录（含混排图+包、独占子包及章目录元数据）→ 直接删目录不留孤儿文件；
        // 若目录下还有其它章的页（如 `Series/ch1.cbz` 与 `Series/ch2.cbz` 共用 `Series/`）→ 只删本章独占的文件。
        val exclusiveDir = dir.isNotEmpty() &&
            remainingNormalized.none { it == dir || it.startsWith("$dir/") }
        val relativeTargets: List<String> = if (exclusiveDir) {
            listOf(dir)
        } else {
            chapterPages
                .map { it.path }
                .filter { it.replace('\\', '/') !in remainingNormalized }
                .distinct()
        }
        if (relativeTargets.isEmpty()) {
            throw IOException("未找到可安全删除的章节文件")
        }
        val bookPrefix = safeLibraryPath(book.source) + "/"
        return relativeTargets.map { relative ->
            val target = safeLibraryPath("${book.source}/$relative")
            require(target.startsWith(bookPrefix)) { "章节删除路径越界：$target" }
            if (session.storage is FileLibraryStorage) {
                val root = session.storage.root.canonicalPath + File.separator
                val file = File(session.storage.root, target)
                if (java.nio.file.Files.isSymbolicLink(file.toPath()) || !file.canonicalPath.startsWith(root)) {
                    throw IOException("章节路径包含符号链接或越出书库：$target")
                }
            }
            target
        }
    }

    private fun deleteValidatedTargetsOnDisk(
        session: LibrarySession,
        targets: List<String>,
    ) {
        targets.forEach { target ->
            try {
                // 若是单个子压缩包/子 PDF 文件，同时删去仅属于它的同名侧车元数据
                if (session.storage.exists(target)) {
                    val parent = target.substringBeforeLast('/', "")
                    val siblings = runCatching { session.storage.list(parent) }.getOrDefault(emptyList())
                    val isFileTarget = siblings.singleOrNull { it.path == target }?.directory == false
                    if (isFileTarget) {
                        val sourceName = target.substringAfterLast('/')
                        siblings.filter { !it.directory && BookMetadataReader.namedSidecar(sourceName, it.path.substringAfterLast('/')) }
                            .forEach { sidecar ->
                                if (session.storage.exists(sidecar.path)) session.storage.delete(sidecar.path)
                                if (session.storage !is FileLibraryStorage) session.local(sidecar.path).delete()
                            }
                    }
                    session.storage.delete(target)
                }
                if (session.storage !is FileLibraryStorage) {
                    session.local(target).deleteRecursively()
                }
            } catch (e: Exception) {
                LogCollector.e(TAG, "章节磁盘文件清理失败: $target", e)
            }
        }
    }
}
