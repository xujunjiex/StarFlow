package com.moe.starflow.library

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.moe.starflow.BaseActivity
import com.moe.starflow.R
import com.moe.starflow.databinding.ActivityBookDataBinding
import com.moe.starflow.library.ui.BookMetadataChips
import com.moe.starflow.mangaimport.data.ComicMetadata
import com.moe.starflow.mangaimport.data.MangaChapter
import com.moe.starflow.mangaimport.data.MangaSourceIndex
import com.moe.starflow.mangaimport.data.NestedArchiveSupport
import com.moe.starflow.mangaimport.data.mangaChapterLabel
import com.moe.starflow.utils.AppNotice
import com.moe.starflow.utils.FontSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Inspect internal records, manage manga chapters and edit chapter metadata. */
class BookDataActivity : BaseActivity() {
    companion object {
        private const val PAGE_SIZE = 100
        fun open(context: Context, ref: BookRef, runtimePages: Int? = null, chapterNumber: Int = -1, currentPage: Int = -1) {
            context.startActivity(
                Intent(context, BookDataActivity::class.java)
                    .putExtra("location", ref.locationId)
                    .putExtra("kind", ref.kind)
                    .putExtra("uuid", ref.uuid)
                    .putExtra("runtimePages", runtimePages ?: -1)
                    .putExtra("chapterNumber", chapterNumber)
                    .putExtra("currentPage", currentPage)
            )
        }
    }

    private lateinit var binding: ActivityBookDataBinding
    private lateinit var ref: BookRef
    private lateinit var categories: List<Pair<String, Int>>

    private var type = "translation"
    private var selectedChapterKey = ""
    private var userPinnedChapter = false
    private var initialPage = -1
    private var initialStoredPage: Int? = null
    private var initialReadAt: Long? = null
    private var offset = 0
    private var overview = JSONObject()
    private var currentIndex: MangaSourceIndex? = null

    private var refreshJob: Job? = null
    private var workMetaJob: Job? = null
    private var chapterMetaJob: Job? = null
    private var recordsJob: Job? = null
    private var chapterActionJob: Job? = null

    private var workMetaKey: String? = null
    private var workMetaResult: Result<ComicMetadata?>? = null
    private val chapterMetaCache = HashMap<String, Result<ComicMetadata?>>()

    private var updatingSelector = false
    private var sourceExpanded = false
    private var detailSheet: BottomSheetDialog? = null

    private val chapterSelectorAdapter: ChapterSelectorAdapter by lazy {
        ChapterSelectorAdapter { item ->
            userPinnedChapter = true
            selectedChapterKey = item.chapterKey
            chapterSelectorAdapter.setSelected(item.chapterKey)
            renderSelectedChapterCard()
        }
    }

    private val chapterRecordsAdapter: BookDataChapterRecordsAdapter by lazy {
        BookDataChapterRecordsAdapter { recordType, title, row ->
            showRecord(recordType, title, row)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialPage = savedInstanceState?.getInt("initialPage", -1) ?: intent.getIntExtra("currentPage", -1)
        initialStoredPage = savedInstanceState?.getInt("initialStoredPage", -1)?.takeIf { it >= 0 }
        initialReadAt = savedInstanceState?.getLong("initialReadAt", -1)?.takeIf { it >= 0 }
        selectedChapterKey = savedInstanceState?.getString("selectedChapterKey").orEmpty()
        userPinnedChapter = savedInstanceState?.getBoolean("userPinnedChapter") ?: false
        sourceExpanded = savedInstanceState?.getBoolean("sourceExpanded") ?: false

        ref = BookRef(
            intent.getStringExtra("location").orEmpty(),
            intent.getStringExtra("kind").orEmpty(),
            intent.getStringExtra("uuid").orEmpty(),
        )
        categories = if (ref.kind == "manga") {
            listOf(
                "translation" to R.string.book_record_translation_ocr,
                "sr" to R.string.book_data_sr,
                "source" to R.string.book_data_sources,
            )
        } else {
            listOf("paragraph" to R.string.book_data_paragraph)
        }
        type = savedInstanceState?.getString("type")?.takeIf { key -> categories.any { it.first == key } }
            ?: categories.first().first

        binding = ActivityBookDataBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarsPadding(binding.bookDataRoot, true, true)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnMore.setOnClickListener { showActions(it) }
        binding.btnToggleIdentity.setOnClickListener {
            sourceExpanded = !sourceExpanded
            applyIdentityExpansion()
        }
        binding.btnNovelPrev.setOnClickListener {
            offset = (offset - PAGE_SIZE).coerceAtLeast(0)
            loadNovelRecords()
        }
        binding.btnNovelNext.setOnClickListener {
            offset += PAGE_SIZE
            loadNovelRecords()
        }

        binding.rvChapterSelector.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvChapterSelector.adapter = chapterSelectorAdapter

        binding.rvChapterRecords.layoutManager = LinearLayoutManager(this)
        binding.rvChapterRecords.adapter = chapterRecordsAdapter

        if (categories.size == 1) binding.chipGroupCategories.visibility = View.GONE
        updateSelector()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    val (session, _) = withContext(Dispatchers.IO) { BookData.resolve(this@BookDataActivity, ref) }
                    combine(
                        session.database.catalog().observeBook(ref.uuid).distinctUntilChanged(),
                        session.saveState,
                    ) { row, _ -> row }.collectLatest { row ->
                        if (row == null || row.deleting) {
                            cancelActiveJobs()
                            overview = JSONObject()
                            currentIndex = null
                            binding.cardOverview.visibility = View.GONE
                            binding.sectionChapters.visibility = View.GONE
                            binding.sectionRecords.visibility = View.GONE
                            binding.tvStatusMessage.visibility = View.VISIBLE
                            binding.tvStatusMessage.setText(R.string.book_reference_expired)
                            return@collectLatest
                        }
                        refresh(resetRecords = !overview.has("book"), forceMetadata = false)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    report(e)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("initialPage", initialPage)
        outState.putInt("initialStoredPage", initialStoredPage ?: -1)
        outState.putLong("initialReadAt", initialReadAt ?: -1)
        outState.putString("type", type)
        outState.putString("selectedChapterKey", selectedChapterKey)
        outState.putBoolean("userPinnedChapter", userPinnedChapter)
        outState.putBoolean("sourceExpanded", sourceExpanded)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        if (overview.has("book")) refresh(forceMetadata = true)
    }

    override fun onStop() {
        cancelActiveJobs()
        super.onStop()
    }

    private val activeDialogs = mutableListOf<android.app.Dialog>()

    internal fun trackDialog(dialog: android.app.Dialog) {
        activeDialogs.removeAll { !it.isShowing }
        activeDialogs += dialog
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
    }

    override fun onDestroy() {
        activeDialogs.toList().forEach { runCatching { if (it.isShowing) it.dismiss() } }
        activeDialogs.clear()
        detailSheet?.dismiss()
        detailSheet = null
        super.onDestroy()
    }

    private fun cancelActiveJobs() {
        refreshJob?.cancel()
        workMetaJob?.cancel()
        chapterMetaJob?.cancel()
        recordsJob?.cancel()
        chapterActionJob?.cancel()
        workMetaKey = null
        workMetaResult = null
        chapterMetaCache.clear()
    }

    private fun showActions(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, R.string.book_data_refresh)
            menu.add(0, 2, 1, R.string.book_records_export).isEnabled = overview.has("book")
            menu.add(0, 3, 2, R.string.book_data_raw).isEnabled = overview.has("book")
            menu.add(0, 4, 3, R.string.book_data_storage_help)
            menu.add(0, 5, 4, R.string.library_retry_save)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> refresh(resetRecords = true, forceMetadata = true)
                    2 -> try { BookRecordExport.start(this@BookDataActivity, ref) } catch (e: Exception) { report(e) }
                    3 -> showJson(overview.toString(2))
                    4 -> showText(getString(R.string.book_data_storage_help), getString(R.string.library_record_storage_hint))
                    5 -> lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) { BookData.resolve(this@BookDataActivity, ref).first.flush() }
                            refresh(resetRecords = false, forceMetadata = false)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            report(e)
                        }
                    }
                }
                true
            }
            show()
        }
    }

    private fun refresh(resetRecords: Boolean = false, forceMetadata: Boolean = true) {
        refreshJob?.cancel()
        if (forceMetadata) {
            workMetaJob?.cancel()
            chapterMetaJob?.cancel()
            workMetaKey = null
            workMetaResult = null
            chapterMetaCache.clear()
        }
        if (resetRecords) recordsJob?.cancel()

        refreshJob = lifecycleScope.launch {
            var lease: java.io.Closeable? = null
            try {
                lease = LibrarySessions.inspectionLease()
                val previousIndex = overview.optJSONObject("book")?.optString("sourceIndexPath")
                overview = BookData.snapshot(this@BookDataActivity, ref, false)
                val book = overview.getJSONObject("book")
                val storedPage = book.optInt("lastReadPage")
                val readAt = book.optLong("lastReadAt")
                if (initialStoredPage == null) {
                    initialStoredPage = storedPage
                    initialReadAt = readAt
                } else if (initialStoredPage != storedPage || initialReadAt != readAt) {
                    initialPage = -1
                }

                if (ref.kind == "manga") {
                    currentIndex = withContext(Dispatchers.IO) {
                        val (session, _) = BookData.resolve(this@BookDataActivity, ref)
                        try {
                            MangaSourceIndex.load(session, book.optString("sourceIndexPath"))?.also {
                                book.put("chapters", MangaChapter.listToJson(it.chapters))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            com.moe.starflow.utils.LogCollector.w("BookData", "章节索引暂不可读：${e.message}")
                            null
                        }
                    }
                } else {
                    currentIndex = null
                }

                ensureActive()
                val scrollY = binding.scrollRoot.scrollY
                renderOverview(book)
                if (ref.kind == "manga") {
                    renderChaptersSection(book)
                } else {
                    binding.sectionChapters.visibility = View.GONE
                }
                updateSelector()
                binding.scrollRoot.post { binding.scrollRoot.scrollTo(0, scrollY) }

                if (ref.kind == "manga") {
                    loadMangaRecords(book)
                } else if (resetRecords || forceMetadata || previousIndex != book.optString("sourceIndexPath")) {
                    if (resetRecords) offset = 0
                    loadNovelRecords()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            } finally {
                lease?.close()
            }
        }
    }

    private fun renderOverview(book: JSONObject) {
        binding.tvStatusMessage.visibility = View.GONE
        binding.cardOverview.visibility = View.VISIBLE
        binding.sectionRecords.visibility = View.VISIBLE

        binding.tvTitle.text = value(book, "title")
        FontSync.apply(binding.tvTitle)

        binding.tvAvailability.text = getString(R.string.book_data_source_state, availabilityLabel())
        binding.tvAvailability.setTextColor(
            color(if (overview.optString("availability") == "AVAILABLE") R.color.text_secondary else R.color.red)
        )
        FontSync.apply(binding.tvAvailability)

        renderBookFacts(book)
        renderWorkMetadata(book)

        val pending = overview.optJSONArray("pendingWrites")?.length() ?: 0
        binding.tvSaveState.text = getString(
            if (pending == 0) R.string.book_data_saved else R.string.book_data_pending_files,
            pending,
        )
        FontSync.apply(binding.tvSaveState)

        binding.layoutErrors.removeAllViews()
        val errors = listOf("saveError", "sourceIssue", "deletionError")
            .map { value(overview, it, "") }
            .filter { it.isNotBlank() }
            .distinct()
        if (errors.isEmpty() && !overview.optBoolean("deleting")) {
            binding.layoutErrors.visibility = View.GONE
        } else {
            binding.layoutErrors.visibility = View.VISIBLE
            errors.forEach { msg ->
                binding.layoutErrors.addView(text(msg, 12f).apply { setTextColor(color(R.color.red)) })
            }
            if (overview.optBoolean("deleting")) {
                binding.layoutErrors.addView(text(getString(R.string.book_data_deleting), 12f))
            }
        }

        renderIdentityDetails(book)
        applyIdentityExpansion()
    }

    private fun renderBookFacts(book: JSONObject) {
        val chaptersCount = if (ref.kind == "manga") {
            (currentIndex?.chapters ?: MangaChapter.listFromJson(book.optString("chapters"))).size
        } else {
            book.optInt("chapterCount")
        }
        val readAt = book.optLong("lastReadAt")
        val readingPage = initialPage.takeIf { it >= 0 } ?: book.optInt("lastReadPage")
        val progressText = if (readAt <= 0 && (ref.kind != "manga" || readingPage <= 0 && initialPage < 0)) {
            getString(R.string.book_data_not_read)
        } else if (ref.kind == "manga") {
            val chapters = currentIndex?.chapters ?: MangaChapter.listFromJson(book.optString("chapters"))
            chapters.firstOrNull { it.containsPage(readingPage) }?.let { chapter ->
                getString(
                    R.string.import_read_progress_chapter,
                    mangaChapterLabel(this, chapter),
                    (readingPage - chapter.startPage + 1).coerceAtLeast(1),
                    chapter.pageCount,
                )
            } ?: getString(R.string.book_data_manga_progress, book.optInt("lastReadChapter") + 1, readingPage + 1)
        } else {
            getString(R.string.book_data_novel_progress, book.optInt("lastReadChapter") + 1, book.optInt("lastReadParaIndex") + 1)
        }

        val sb = SpannableStringBuilder()
        fun appendFact(label: String, valueText: String) {
            if (sb.isNotEmpty()) sb.append("\n")
            val start = sb.length
            sb.append(label).append("：")
            sb.setSpan(ForegroundColorSpan(color(R.color.text_secondary)), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(valueText)
        }
        if (ref.kind == "manga") {
            appendFact(
                getString(R.string.book_data_overview_title),
                getString(R.string.book_data_chapter_count_summary, chaptersCount, book.optInt("pageCount")),
            )
        } else {
            appendFact(fieldLabel("chapterCount"), chaptersCount.toString())
            appendFact(
                getString(R.string.book_data_layout_pages),
                intent.getIntExtra("runtimePages", -1).takeIf { it >= 0 }?.toString()
                    ?: getString(R.string.book_data_unknown),
            )
        }
        appendFact(getString(R.string.book_data_progress), progressText)
        if (readAt > 0) appendFact(fieldLabel("lastReadAt"), date(readAt))
        appendFact(fieldLabel("addedAt"), date(book.optLong("addedAt")))
        binding.tvBookFacts.text = sb
        FontSync.apply(binding.tvBookFacts)
    }

    private fun renderWorkMetadata(book: JSONObject) {
        val container = binding.layoutWorkMeta
        if (ref.kind != "manga") {
            container.removeAllViews()
            val desc = book.optString("description").takeIf { it.isNotBlank() && it != "null" }
            val tags = storedTags(book)
            if (desc == null && tags.isEmpty()) {
                container.visibility = View.GONE
            } else {
                container.visibility = View.VISIBLE
                desc?.let { container.addView(text(it, 13f)) }
                if (tags.isNotEmpty()) BookMetadataChips.addRow(container, getString(R.string.book_meta_tags_label), tags) { copyTag(it) }
            }
            return
        }

        fun applyWorkMeta(result: Result<ComicMetadata?>) {
            container.removeAllViews()
            val sourceMeta = result.getOrNull()
            val description = if (!book.isNull("descriptionOverride")) book.optString("descriptionOverride")
            else book.optString("description")
            val tags = sourceMeta?.tags?.ifEmpty { storedTags(book) } ?: storedTags(book)
            val meta = (sourceMeta ?: ComicMetadata()).copy(summary = null, tags = tags)
            val hasAny = description.isNotBlank() || !meta.title.isNullOrBlank() || !meta.series.isNullOrBlank() ||
                !meta.writer.isNullOrBlank() || !meta.translator.isNullOrBlank() || !meta.format.isNullOrBlank() ||
                !meta.languageIso.isNullOrBlank() || !meta.publishedAt.isNullOrBlank() || meta.tags.isNotEmpty()
            if (!hasAny) {
                container.visibility = View.GONE
                return
            }
            container.visibility = View.VISIBLE
            container.addView(text(getString(R.string.book_meta_book_label), 13f).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.text_secondary))
            })
            if (description.isNotBlank()) container.addView(text(description, 13f))
            BookMetadataChips.addRows(container, meta) { copyTag(it) }
        }

        val key = listOf(ref.key, overview.optString("source"), book.optString("sourceIndexPath")).toString()
        if (key == workMetaKey && workMetaResult != null) {
            applyWorkMeta(workMetaResult!!)
            return
        }
        applyWorkMeta(Result.success(null))
        workMetaJob?.cancel()
        workMetaKey = key
        workMetaJob = lifecycleScope.launch {
            var lease: java.io.Closeable? = null
            try {
                lease = LibrarySessions.inspectionLease()
                var readRecord: Pair<LibrarySession, LibraryBook>?
                val result = withContext(Dispatchers.IO) {
                    val (session, record) = BookData.resolve(this@BookDataActivity, ref)
                    readRecord = session to record
                    val source = session.local(record.source)
                    LibrarySources.acquire(source).use {
                        val index = currentIndex ?: MangaSourceIndex.load(session, book.optString("sourceIndexPath"))
                        val chapters = index?.chapters ?: MangaChapter.listFromJson(book.optString("chapters"))
                        runCatching { BookMetadataReader.bookMetadata(source, chapters, index) }
                    }
                }
                ensureActive()
                if (workMetaKey != key) return@launch
                if (result.isSuccess) {
                    readRecord?.let { (session, record) ->
                        withContext(Dispatchers.IO) { MangaDescriptions.cacheSource(session, record, result.getOrNull()) }
                    }
                }
                workMetaResult = result
                applyWorkMeta(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (workMetaKey == key) {
                    workMetaResult = Result.failure(e)
                }
            } finally {
                lease?.close()
            }
        }
    }

    private fun renderIdentityDetails(book: JSONObject) {
        val details = binding.layoutIdentityDetails
        details.removeAllViews()
        details.addView(text(getString(R.string.book_data_copy_hint), 12f).apply {
            setTextColor(color(R.color.text_secondary))
        })
        field(details, "UUID", ref.uuid)
        field(details, getString(R.string.book_data_library_label), value(overview, "library"))
        field(details, getString(R.string.book_data_path_label), value(overview, "source"))
        details.addView(smallButton(R.string.book_open_folder) { openFolderLocation() })
        value(book, "format", "").takeIf { it.isNotBlank() }?.let { field(details, fieldLabel("format"), it) }
        if (ref.kind == "manga") {
            overview.optJSONObject("sourceSummary")?.let { source ->
                field(details, fieldLabel("missingPages"), source.optInt("missingPages").toString())
                field(details, fieldLabel("changedPages"), source.optInt("pagesRequiringReview").toString())
            }
            value(book, "sourceIndexPath", "").takeIf { it.isNotBlank() }?.let {
                field(details, fieldLabel("sourceIndexPath"), it)
            }
        }
    }

    private fun applyIdentityExpansion() {
        binding.tvIdentityHeading.setText(
            if (sourceExpanded) R.string.book_data_source_collapse else R.string.book_data_source_expand
        )
        binding.ivIdentityChevron.setImageResource(
            if (sourceExpanded) R.drawable.baseline_expand_less else R.drawable.baseline_expand_more
        )
        binding.layoutIdentityDetails.visibility = if (sourceExpanded) View.VISIBLE else View.GONE
    }

    private fun mangaChapters(book: JSONObject): List<MangaChapter> {
        val fromIndex = currentIndex?.chapters
        if (!fromIndex.isNullOrEmpty()) return fromIndex
        val stored = MangaChapter.listFromJson(book.optString("chapters"))
        if (stored.isNotEmpty()) return stored
        val pages = book.optInt("pageCount")
        return if (pages > 0) listOf(MangaChapter(1, "", 0, pages)) else emptyList()
    }

    private fun resolveCurrentChapter(book: JSONObject, list: List<MangaChapter>): MangaChapter? {
        if (ref.kind != "manga" || list.isEmpty()) return null
        val preferred = if (initialStoredPage == book.optInt("lastReadPage")) intent.getIntExtra("chapterNumber", -1) else -1
        return list.firstOrNull { initialPage >= 0 && it.containsPage(initialPage) }
            ?: list.firstOrNull { initialPage < 0 && !intent.hasExtra("currentPage") && it.number == preferred }
            ?: list.firstOrNull { it.containsPage(book.optInt("lastReadPage", -1)) }
            ?: list.first()
    }

    private fun renderChaptersSection(book: JSONObject) {
        val chapters = mangaChapters(book)
        if (chapters.isEmpty()) {
            binding.sectionChapters.visibility = View.GONE
            return
        }
        binding.sectionChapters.visibility = View.VISIBLE
        val index = currentIndex
        val reading = resolveCurrentChapter(book, chapters)
        val readingKey = reading?.let { ChapterMetadataStore.chapterKey(it, index) }.orEmpty()
        val bookMissing = overview.optString("availability") == "MISSING"

        val uiItems = chapters.map { ch ->
            val key = ChapterMetadataStore.chapterKey(ch, index)
            val pages = if (index != null && ch.startPage in index.pages.indices) {
                index.pages.subList(ch.startPage, (ch.endPage + 1).coerceAtMost(index.pages.size))
            } else emptyList()
            val allMissing = bookMissing || (pages.isNotEmpty() && pages.all { it.missing })
            val partialMissing = !allMissing && pages.any { it.missing }
            BookChapterUiItem(
                chapter = ch,
                chapterKey = key,
                isReading = key == readingKey,
                isMissing = allMissing,
                isPartialMissing = partialMissing,
            )
        }

        val pinned = selectedChapterKey.takeIf { userPinnedChapter && uiItems.any { item -> item.chapterKey == it } }
        if (userPinnedChapter && pinned == null) userPinnedChapter = false
        val initialSelection = pinned
            ?: readingKey.takeIf { it.isNotEmpty() }
            ?: uiItems.first().chapterKey
        val selectionChanged = selectedChapterKey != initialSelection
        selectedChapterKey = initialSelection

        chapterSelectorAdapter.submit(uiItems, selectedChapterKey)
        if (selectionChanged) {
            val pos = chapterSelectorAdapter.indexOfKey(selectedChapterKey)
            if (pos >= 0) binding.rvChapterSelector.scrollToPosition(pos)
        }
        renderSelectedChapterCard()
    }

    private fun renderSelectedChapterCard() {
        val book = overview.optJSONObject("book") ?: return
        val chapters = mangaChapters(book)
        val index = currentIndex
        val chapter = chapters.firstOrNull { ChapterMetadataStore.chapterKey(it, index) == selectedChapterKey }
            ?: chapters.firstOrNull()
            ?: return
        val chapterKey = ChapterMetadataStore.chapterKey(chapter, index)
        selectedChapterKey = chapterKey

        binding.tvChapterTitle.text = mangaChapterLabel(this, chapter)
        FontSync.apply(binding.tvChapterTitle)

        binding.tvChapterRange.text = getString(
            R.string.book_data_chapter_range,
            chapter.startPage + 1,
            chapter.endPage + 1,
            chapter.pageCount,
        )
        FontSync.apply(binding.tvChapterRange)

        val pages = if (index != null && chapter.startPage in index.pages.indices) {
            index.pages.subList(chapter.startPage, (chapter.endPage + 1).coerceAtMost(index.pages.size))
        } else emptyList()
        val bookMissing = overview.optString("availability") == "MISSING"
        val missingCount = if (bookMissing) chapter.pageCount else pages.count { it.missing }
        val allMissing = bookMissing || (pages.isNotEmpty() && pages.all { it.missing })
        val partialMissing = !allMissing && missingCount > 0

        when {
            allMissing -> {
                binding.tvChapterStatusBadge.visibility = View.VISIBLE
                binding.tvChapterStatusBadge.setText(R.string.book_data_chapter_missing_badge)
            }
            partialMissing -> {
                binding.tvChapterStatusBadge.visibility = View.VISIBLE
                binding.tvChapterStatusBadge.setText(R.string.book_data_chapter_partial_badge)
            }
            else -> binding.tvChapterStatusBadge.visibility = View.GONE
        }

        val hasOverride = ChapterMetadataStore.hasOverride(book, chapterKey)
        val overrideMeta = ChapterMetadataStore.overrideFor(book, chapterKey)
        binding.tvChapterEditedBadge.visibility = if (hasOverride) View.VISIBLE else View.GONE

        val isArchive = book.optBoolean("isArchive")
        val isPdf = book.optBoolean("isPdf")
        val isDirectoryBook = !isArchive && !isPdf && index != null && !index.standalone
        val deleteMode = MangaChapterManager.classifyDeleteMode(
            isDirectoryBook = isDirectoryBook,
            index = index,
            range = chapter.startPage..chapter.endPage,
            chapterPages = pages,
            allMissing = allMissing,
        )

        binding.btnChapterDelete.setText(
            when (deleteMode) {
                ChapterDeleteMode.REMOVE_MISSING_PLACEHOLDER -> R.string.book_data_chapter_remove_placeholder
                ChapterDeleteMode.DELETE_DIRECTORY_CHAPTER -> R.string.book_data_chapter_delete
                ChapterDeleteMode.CLEAR_RECORDS_ONLY -> R.string.book_data_chapter_clear_records
            }
        )

        if (isDirectoryBook && partialMissing) {
            binding.btnChapterCleanMissing.visibility = View.VISIBLE
            binding.btnChapterCleanMissing.text = getString(R.string.book_data_chapter_clean_missing_pages, missingCount)
        } else {
            binding.btnChapterCleanMissing.visibility = View.GONE
        }
        binding.btnChapterOpenFolder.visibility = if (allMissing) View.GONE else View.VISIBLE

        fun displayMeta(sourceResult: Result<ComicMetadata?>?) {
            val container = binding.layoutChapterMeta
            container.removeAllViews()
            val effective = overrideMeta ?: sourceResult?.getOrNull()
            if (effective != null && hasVisibleFields(effective)) {
                BookMetadataChips.addRows(container, effective.copy(pageCount = null)) { copyTag(it) }
            } else if (sourceResult == null && !hasOverride && !allMissing) {
                container.addView(text(getString(R.string.loading), 12f).apply {
                    setTextColor(color(R.color.text_secondary))
                })
            } else if (sourceResult?.isFailure == true && !hasOverride) {
                container.addView(text(getString(R.string.book_chapter_meta_unreadable), 12f).apply {
                    setTextColor(color(R.color.text_secondary))
                })
            } else {
                container.addView(text(getString(R.string.book_data_chapter_empty_meta), 12f).apply {
                    setTextColor(color(R.color.text_secondary))
                })
            }
        }

        val cacheKey = listOf(ref.key, overview.optString("source"), book.optString("sourceIndexPath"), chapterKey).toString()
        val cached = chapterMetaCache[cacheKey]
        displayMeta(cached)
        if (cached == null && !allMissing) {
            chapterMetaJob?.cancel()
            chapterMetaJob = lifecycleScope.launch {
                var lease: java.io.Closeable? = null
                try {
                    lease = LibrarySessions.inspectionLease()
                    val result = withContext(Dispatchers.IO) {
                        val (session, record) = BookData.resolve(this@BookDataActivity, ref)
                        val source = session.local(record.source)
                        LibrarySources.acquire(source).use {
                            runCatching { BookMetadataReader.chapterMetadata(source, chapter, index) }
                        }
                    }
                    ensureActive()
                    chapterMetaCache[cacheKey] = result
                    if (selectedChapterKey == chapterKey) displayMeta(result)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val failure = Result.failure<ComicMetadata?>(e)
                    chapterMetaCache[cacheKey] = failure
                    if (selectedChapterKey == chapterKey) displayMeta(failure)
                } finally {
                    lease?.close()
                }
            }
        }

        binding.btnChapterEdit.setOnClickListener {
            chapterActionJob?.cancel()
            val cachedMeta = chapterMetaCache[cacheKey]
            if (hasOverride || allMissing || cachedMeta != null) {
                val initial = overrideMeta ?: cachedMeta?.getOrNull()
                ChapterMetadataEditor.show(
                    activity = this,
                    scope = lifecycleScope,
                    ref = ref,
                    chapter = chapter,
                    chapterKey = chapterKey,
                    initial = initial,
                    hasOverride = hasOverride,
                    onSaved = { refresh(resetRecords = false, forceMetadata = false) },
                )
            } else {
                chapterActionJob = lifecycleScope.launch {
                    var lease: java.io.Closeable? = null
                    try {
                        lease = LibrarySessions.inspectionLease()
                        val result = withContext(Dispatchers.IO) {
                            val (session, record) = BookData.resolve(this@BookDataActivity, ref)
                            val source = session.local(record.source)
                            LibrarySources.acquire(source).use {
                                runCatching { BookMetadataReader.chapterMetadata(source, chapter, index) }
                            }
                        }
                        ensureActive()
                        chapterMetaCache[cacheKey] = result
                        if (selectedChapterKey == chapterKey) displayMeta(result)
                        if (isFinishing || isDestroyed) return@launch
                        ChapterMetadataEditor.show(
                            activity = this@BookDataActivity,
                            scope = lifecycleScope,
                            ref = ref,
                            chapter = chapter,
                            chapterKey = chapterKey,
                            initial = result.getOrNull(),
                            hasOverride = false,
                            onSaved = { refresh(resetRecords = false, forceMetadata = false) },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        report(e)
                    } finally {
                        lease?.close()
                    }
                }
            }
        }

        binding.btnChapterDelete.setOnClickListener {
            chapterActionJob?.cancel()
            chapterActionJob = lifecycleScope.launch {
                try {
                    val inspection = MangaChapterManager.inspectChapter(this@BookDataActivity, ref, chapter)
                    if (isFinishing || isDestroyed) return@launch
                    ChapterDeletionDialogs.confirmDeleteChapter(
                        activity = this@BookDataActivity,
                        scope = lifecycleScope,
                        ref = ref,
                        inspection = inspection,
                    ) { deletedBook ->
                        if (deletedBook) finish()
                        else {
                            initialPage = -1
                            refresh(resetRecords = true, forceMetadata = true)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    report(e)
                }
            }
        }

        binding.btnChapterCleanMissing.setOnClickListener {
            chapterActionJob?.cancel()
            chapterActionJob = lifecycleScope.launch {
                try {
                    val inspection = MangaChapterManager.inspectChapter(this@BookDataActivity, ref, chapter)
                    if (isFinishing || isDestroyed) return@launch
                    ChapterDeletionDialogs.confirmCleanMissingPages(
                        activity = this@BookDataActivity,
                        scope = lifecycleScope,
                        ref = ref,
                        inspection = inspection,
                    ) {
                        initialPage = -1
                        refresh(resetRecords = true, forceMetadata = true)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    report(e)
                }
            }
        }

        binding.btnChapterOpenFolder.setOnClickListener { openFolderLocation(chapter) }
    }

    private fun hasVisibleFields(meta: ComicMetadata): Boolean =
        !meta.title.isNullOrBlank() || !meta.episode.isNullOrBlank() || !meta.series.isNullOrBlank() ||
            !meta.writer.isNullOrBlank() || !meta.translator.isNullOrBlank() || !meta.format.isNullOrBlank() ||
            !meta.languageIso.isNullOrBlank() || !meta.publishedAt.isNullOrBlank() ||
            !meta.summary.isNullOrBlank() || meta.tags.isNotEmpty()

    private fun total(key: String): Int = if (key == "source") {
        overview.optJSONObject("sourceSummary")?.optInt("knownPages") ?: 0
    } else {
        overview.optJSONObject("counts")?.optInt(key) ?: 0
    }

    private fun updateSelector() {
        if (categories.size == 1) {
            binding.tvRecordsHeading.text = getString(
                R.string.book_data_category_count,
                getString(categories.first().second),
                total(type),
            )
        }
        updatingSelector = true
        binding.chipGroupCategories.removeAllViews()
        categories.forEach { (key, label) ->
            binding.chipGroupCategories.addView(Chip(this).apply {
                id = View.generateViewId()
                isCheckable = true
                isChecked = key == type
                text = getString(R.string.book_data_category_count, getString(label), total(key))
                setOnClickListener {
                    if (!updatingSelector && type != key) {
                        type = key
                        if (ref.kind == "manga") {
                            chapterRecordsAdapter.setCategory(type)
                        } else {
                            offset = 0
                            loadNovelRecords()
                        }
                    }
                }
            })
        }
        updatingSelector = false
    }

    private fun loadMangaRecords(book: JSONObject) {
        binding.rvChapterRecords.visibility = View.VISIBLE
        binding.layoutNovelRecords.visibility = View.GONE
        recordsJob?.cancel()
        recordsJob = lifecycleScope.launch {
            var lease: java.io.Closeable? = null
            try {
                lease = LibrarySessions.inspectionLease()
                val translations = BookData.recordPage(this@BookDataActivity, ref, "translation", 0, Int.MAX_VALUE)
                val resolutions = BookData.recordPage(this@BookDataActivity, ref, "sr", 0, Int.MAX_VALUE)
                val index = currentIndex ?: withContext(Dispatchers.IO) {
                    val (session, _) = BookData.resolve(this@BookDataActivity, ref)
                    runCatching { MangaSourceIndex.load(session, book.optString("sourceIndexPath")) }.getOrNull()
                }
                ensureActive()

                val transByPage = HashMap<Int, JSONObject>()
                for (i in 0 until translations.length()) {
                    val row = translations.getJSONObject(i)
                    transByPage[row.optInt("pageIndex")] = row
                }
                val srByPage = HashMap<Int, JSONObject>()
                for (i in 0 until resolutions.length()) {
                    val row = resolutions.getJSONObject(i)
                    srByPage[row.optInt("pageIndex")] = row
                }

                val chapters = mangaChapters(book)
                val reading = resolveCurrentChapter(book, chapters)
                val readingKey = reading?.let { ChapterMetadataStore.chapterKey(it, index) }.orEmpty()
                val bookMissing = overview.optString("availability") == "MISSING"

                val groups = chapters.map { ch ->
                    val key = ChapterMetadataStore.chapterKey(ch, index)
                    val range = ch.startPage..ch.endPage
                    val tRows = range.mapNotNull { transByPage[it] }
                    val sRows = range.mapNotNull { srByPage[it] }
                    val sourcePages = if (index != null && ch.startPage in index.pages.indices) {
                        index.pages.subList(ch.startPage, (ch.endPage + 1).coerceAtMost(index.pages.size))
                    } else emptyList()
                    val srcRows = sourcePages.map { refPage ->
                        refPage.json().put("sourceChanged", refPage.path in index?.problems.orEmpty())
                    }
                    val missingCount = if (bookMissing) ch.pageCount else sourcePages.count { it.missing }
                    val allMissing = bookMissing || (sourcePages.isNotEmpty() && sourcePages.all { it.missing })
                    val partialMissing = !allMissing && missingCount > 0
                    BookDataChapterRecordsAdapter.ChapterGroup(
                        chapter = ch,
                        chapterKey = key,
                        isReading = key == readingKey,
                        isMissing = allMissing,
                        isPartialMissing = partialMissing,
                        missingCount = missingCount,
                        translationRows = tRows,
                        srRows = sRows,
                        sourceRows = srcRows,
                    )
                }

                chapterRecordsAdapter.submit(
                    list = groups,
                    category = type,
                    isBookMissing = bookMissing,
                    defaultExpandKey = selectedChapterKey.ifBlank { readingKey.ifBlank { null } },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            } finally {
                lease?.close()
            }
        }
    }

    private fun loadNovelRecords() {
        binding.rvChapterRecords.visibility = View.GONE
        binding.layoutNovelRecords.visibility = View.VISIBLE
        recordsJob?.cancel()
        val start = offset
        binding.layoutNovelRows.removeAllViews()
        binding.tvNovelRange.setText(R.string.loading)
        binding.layoutNovelPager.visibility = View.GONE
        recordsJob = lifecycleScope.launch {
            var lease: java.io.Closeable? = null
            try {
                lease = LibrarySessions.inspectionLease()
                val rows = BookData.recordPage(this@BookDataActivity, ref, "paragraph", start)
                ensureActive()
                if (start != offset) return@launch
                binding.tvNovelRange.text = if (rows.length() == 0) {
                    getString(R.string.book_data_no_records)
                } else {
                    getString(
                        R.string.book_data_range,
                        start + 1,
                        start + rows.length(),
                        maxOf(total("paragraph"), start + rows.length()),
                    )
                }
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONObject(i)
                    val address = getString(
                        R.string.book_data_novel_progress,
                        row.optInt("chapterIndex") + 1,
                        row.optInt("paraIndex") + 1,
                    )
                    val title = "$address · ${value(row, "stateLabel")}"
                    val preview = sequenceOf("failMessage", "translatedText", "sourceText")
                        .map { value(row, it, "").trim() }
                        .firstOrNull { it.isNotBlank() }
                        ?.take(300)
                        ?: getString(R.string.book_data_no_text)

                    val item = column().apply { setPadding(dp(4), dp(10), dp(4), dp(10)) }
                    val heading = LinearLayout(this@BookDataActivity).apply { gravity = Gravity.CENTER_VERTICAL }
                    heading.addView(text(title, 15f), LinearLayout.LayoutParams(0, -2, 1f))
                    heading.addView(smallButton(R.string.reader_translate_row_detail) { showRecord("paragraph", title, row) })
                    item.addView(heading)
                    item.addView(text(preview).apply {
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(color(R.color.text_secondary))
                    })
                    binding.layoutNovelRows.addView(item)
                    binding.layoutNovelRows.addView(
                        View(this@BookDataActivity).apply { setBackgroundColor(color(R.color.divider)) },
                        LinearLayout.LayoutParams(-1, dp(1)),
                    )
                }
                binding.btnNovelPrev.isEnabled = start > 0
                binding.btnNovelNext.isEnabled = start + rows.length() < total("paragraph") && rows.length() == PAGE_SIZE
                binding.layoutNovelPager.visibility =
                    if (binding.btnNovelPrev.isEnabled || binding.btnNovelNext.isEnabled) View.VISIBLE else View.GONE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.tvNovelRange.setText(R.string.book_data_load_failed)
                report(e)
            } finally {
                lease?.close()
            }
        }
    }

    private fun openFolderLocation(chapter: MangaChapter? = null) {
        val source = overview.optString("source")
        if (source.isBlank()) return
        fun launch(uri: Uri): Boolean = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            true
        }.getOrDefault(false)
        val book = overview.optJSONObject("book") ?: return
        lifecycleScope.launch {
            try {
                val uris = withContext(Dispatchers.IO) {
                    LibrarySessions.inspectionLease().use {
                        val session = BookData.resolve(this@BookDataActivity, ref).first
                        val index = currentIndex ?: MangaSourceIndex.load(session, book.optString("sourceIndexPath"))
                        val target = chapter?.let { BookMetadataReader.chapterSource(session.local(source), it, index) }
                            ?: session.local(source)
                        val path = session.relative(target)
                        val parent = path.substringBeforeLast('/', "")
                        val node = session.storage.list(parent).firstOrNull { it.path == path }
                        val directory = if (node?.directory == true) path else parent
                        listOfNotNull(
                            session.storage.uri(directory).takeIf { it.scheme == "content" },
                            externalDocumentsUri(session.local(directory)),
                        )
                    }
                }
                if (uris.none(::launch)) AppNotice.show(this@BookDataActivity, source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            }
        }
    }

    private fun externalDocumentsUri(file: File): Uri? {
        val path = file.absolutePath
        val primary = "/storage/emulated/0/"
        return when {
            path.startsWith(primary) -> DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:" + path.removePrefix(primary),
            )
            path.startsWith("/storage/") -> {
                val volume = path.removePrefix("/storage/").substringBefore('/')
                if (volume.isBlank()) null else DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", volume + ":" + path.substringAfter("/storage/$volume/"),
                )
            }
            else -> null
        }
    }

    private fun storedTags(book: JSONObject): List<String> = book.optJSONArray("tags")?.let { array ->
        (0 until array.length()).map { array.optString(it) }.filter(String::isNotBlank)
    }.orEmpty()

    private fun copyTag(value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("tag", value))
        AppNotice.show(this, getString(R.string.book_tag_copied))
    }

    private fun showRecord(type: String, title: String, row: JSONObject) {
        val traceKey = resolveTraceKey(type, row)
        showText(title, BookRecordDetails(this).format(type, row, overview.optString("availability") == "MISSING"), row.toString(2), traceKey = traceKey)
    }

    private fun resolveTraceKey(type: String, row: JSONObject): String? {
        if (type == "source" || type == "sr") return null
        val mangaKey = row.optString("mangaKey", "")
        if (mangaKey.isNotBlank() && row.has("pageIndex")) {
            return com.moe.starflow.telemetry.PipelineTraceKeys.mangaPage(mangaKey, row.optInt("pageIndex"))
        }
        val novelKey = row.optString("novelKey", "")
        if (novelKey.isNotBlank() && row.has("chapterIndex")) {
            val ch = row.optInt("chapterIndex")
            val hasImg = row.has("imagePayload") && !row.isNull("imagePayload") && row.optString("imagePayload").isNotBlank()
            return if (hasImg && row.has("paraIndex")) {
                com.moe.starflow.telemetry.PipelineTraceKeys.novelImage(novelKey, ch, row.optInt("paraIndex"))
            } else {
                com.moe.starflow.telemetry.PipelineTraceKeys.novelChapter(novelKey, ch)
            }
        }
        return null
    }

    private fun showJson(value: String) = showText(getString(R.string.book_data_raw), value, monospace = true)

    private fun showText(title: String, value: CharSequence, raw: String? = null, monospace: Boolean = false, traceKey: String? = null) {
        detailSheet?.dismiss()
        detailSheet = BookDataSheet.create(this, title, value, raw, monospace, traceKey).also { it.show() }
    }

    private fun field(parent: LinearLayout, label: String, value: String) {
        val existing = (parent.getChildAt(parent.childCount - 1) as? TextView)?.takeIf { it.tag == "book-data-fields" }
        val target = existing ?: text("").apply { tag = "book-data-fields"; parent.addView(this) }
        val content = SpannableStringBuilder(target.text)
        if (content.isNotEmpty()) content.append("\n\n")
        val start = content.length
        content.append(label)
        content.setSpan(ForegroundColorSpan(color(R.color.text_secondary)), start, content.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        content.setSpan(StyleSpan(android.graphics.Typeface.BOLD), start, content.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        content.append('\n').append(value)
        target.text = content
    }

    private fun smallButton(label: Int, action: () -> Unit) = MaterialButton(this).apply {
        backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
        setTextColor(color(R.color.primary))
        strokeWidth = 0
        elevation = 0f
        stateListAnimator = null
        setText(label)
        setOnClickListener { action() }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun text(value: String, size: Float = 14f) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color(R.color.text_primary))
        setPadding(0, dp(4), 0, dp(4))
        setTextIsSelectable(true)
        FontSync.apply(this)
    }

    private fun value(data: JSONObject, key: String, fallback: String = getString(R.string.book_data_unknown)): String =
        if (!data.has(key) || data.isNull(key)) fallback else data.get(key).toString().ifBlank { fallback }

    private fun date(time: Long) = if (time > 0) {
        android.text.format.DateFormat.format("yyyy-MM-dd HH:mm:ss", time).toString()
    } else getString(R.string.book_data_unknown)

    private fun fieldLabel(key: String): String {
        val keys = resources.getStringArray(R.array.book_data_detail_keys)
        val index = keys.indexOf(key)
        return if (index >= 0) resources.getStringArray(R.array.book_data_detail_labels)[index] else key
    }

    private fun availabilityLabel() = getString(
        when (overview.optString("availability")) {
            "AVAILABLE" -> R.string.book_source_available
            "MISSING" -> R.string.book_source_missing
            "PARTIAL" -> R.string.book_source_partial
            "CHANGED" -> R.string.book_source_changed
            else -> R.string.book_source_unreadable
        }
    )

    private fun report(error: Exception) {
        AppNotice.show(this, error.message ?: getString(R.string.book_data_load_failed), AppNotice.Style.ERROR)
    }

    private fun color(id: Int) = ContextCompat.getColor(this, id)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
