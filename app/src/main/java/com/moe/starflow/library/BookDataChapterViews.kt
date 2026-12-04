package com.moe.starflow.library

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.RecyclerView
import com.moe.starflow.R
import com.moe.starflow.mangaimport.data.ComicMetadata
import com.moe.starflow.mangaimport.data.MangaChapter
import com.moe.starflow.mangaimport.data.MangaSourceIndex
import com.moe.starflow.mangaimport.data.mangaChapterLabel
import com.moe.starflow.utils.AppNotice
import com.moe.starflow.utils.FontSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class BookChapterUiItem(
    val chapter: MangaChapter,
    val chapterKey: String,
    val isReading: Boolean,
    val isMissing: Boolean,
    val isPartialMissing: Boolean,
)

internal class ChapterSelectorAdapter(
    private val onSelect: (BookChapterUiItem) -> Unit,
) : RecyclerView.Adapter<ChapterSelectorAdapter.Holder>() {

    private var items: List<BookChapterUiItem> = emptyList()
    private var selectedKey: String = ""

    fun submit(list: List<BookChapterUiItem>, selectedChapterKey: String) {
        items = list
        selectedKey = selectedChapterKey
        notifyDataSetChanged()
    }

    fun setSelected(chapterKey: String) {
        if (selectedKey == chapterKey) return
        selectedKey = chapterKey
        notifyDataSetChanged()
    }

    fun indexOfKey(chapterKey: String): Int = items.indexOfFirst { it.chapterKey == chapterKey }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_book_data_chapter_chip, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val context = holder.itemView.context
        val selected = item.chapterKey == selectedKey
        holder.root.setBackgroundResource(
            if (selected) R.drawable.bg_library_location_selected else R.drawable.bg_library_location_card
        )
        holder.title.text = mangaChapterLabel(context, item.chapter)
        FontSync.apply(holder.title)
        holder.reading.visibility = if (item.isReading) View.VISIBLE else View.GONE
        holder.missing.visibility = if (item.isMissing || item.isPartialMissing) View.VISIBLE else View.GONE
        holder.missing.setText(
            if (item.isMissing) R.string.book_data_chapter_missing_badge
            else R.string.book_data_chapter_partial_badge
        )
        holder.root.setOnClickListener { onSelect(item) }
    }

    override fun getItemCount(): Int = items.size

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val root: View = view.findViewById(R.id.chapter_chip_root)
        val reading: TextView = view.findViewById(R.id.tv_chip_reading)
        val title: TextView = view.findViewById(R.id.tv_chip_title)
        val missing: TextView = view.findViewById(R.id.tv_chip_missing)
    }
}

internal object ChapterMetadataEditor {

    fun show(
        activity: BookDataActivity,
        scope: LifecycleCoroutineScope,
        ref: BookRef,
        chapter: MangaChapter,
        chapterKey: String,
        initial: ComicMetadata?,
        hasOverride: Boolean,
        onSaved: () -> Unit,
    ) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_edit_chapter_metadata, null)
        val etTitle = view.findViewById<EditText>(R.id.et_meta_title)
        val etEpisode = view.findViewById<EditText>(R.id.et_meta_episode)
        val etSeries = view.findViewById<EditText>(R.id.et_meta_series)
        val etWriter = view.findViewById<EditText>(R.id.et_meta_writer)
        val etTranslator = view.findViewById<EditText>(R.id.et_meta_translator)
        val etFormat = view.findViewById<EditText>(R.id.et_meta_format)
        val etLanguage = view.findViewById<EditText>(R.id.et_meta_language)
        val etDate = view.findViewById<EditText>(R.id.et_meta_date)
        val etTags = view.findViewById<EditText>(R.id.et_meta_tags)
        val etSummary = view.findViewById<EditText>(R.id.et_meta_summary)

        val current = initial ?: ComicMetadata()
        etTitle.setText(current.title.orEmpty())
        etEpisode.setText(current.episode.orEmpty())
        etSeries.setText(current.series.orEmpty())
        etWriter.setText(current.writer.orEmpty())
        etTranslator.setText(current.translator.orEmpty())
        etFormat.setText(current.format.orEmpty())
        etLanguage.setText(current.languageIso.orEmpty())
        etDate.setText(current.publishedAt.orEmpty())
        etTags.setText(current.tags.joinToString(", "))
        etSummary.setText(current.summary.orEmpty())

        val hadSourceFields = initial?.let {
            !it.title.isNullOrBlank() || !it.episode.isNullOrBlank() || !it.series.isNullOrBlank() ||
                !it.writer.isNullOrBlank() || !it.translator.isNullOrBlank() || !it.format.isNullOrBlank() ||
                !it.languageIso.isNullOrBlank() || !it.publishedAt.isNullOrBlank() ||
                !it.summary.isNullOrBlank() || it.tags.isNotEmpty()
        } == true

        val builder = AlertDialog.Builder(activity)
            .setTitle("${activity.getString(R.string.book_chapter_edit_title)} · ${mangaChapterLabel(activity, chapter)}")
            .setView(view)
            .setPositiveButton(R.string.confirm, null)
            .setNegativeButton(R.string.cancel, null)
        if (hasOverride) {
            builder.setNeutralButton(R.string.book_chapter_edit_restore, null)
        }
        val dialog = builder.create()
        dialog.setOnShowListener {
            fun setButtonsEnabled(enabled: Boolean) {
                listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)
                    .forEach { dialog.getButton(it)?.isEnabled = enabled }
                dialog.setCancelable(enabled)
            }

            fun save(metadata: ComicMetadata?, messageRes: Int) {
                setButtonsEnabled(false)
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            ChapterMetadataStore.editChapterMetadata(activity, ref, chapterKey, metadata)
                        }
                        if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                            dialog.dismiss()
                            AppNotice.show(activity, activity.getString(messageRes))
                            onSaved()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            setButtonsEnabled(true)
                            AppNotice.show(activity, e.message ?: activity.getString(R.string.book_data_load_failed), AppNotice.Style.ERROR)
                        }
                    }
                }
            }

            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsedTags = etTags.text.toString()
                    .split(',', '，', '\n')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                val published = etDate.text.toString().trim().takeIf { it.isNotEmpty() }
                val updated = ComicMetadata(
                    title = etTitle.text.toString().trim().takeIf { it.isNotEmpty() },
                    episode = etEpisode.text.toString().trim().takeIf { it.isNotEmpty() },
                    series = etSeries.text.toString().trim().takeIf { it.isNotEmpty() },
                    writer = etWriter.text.toString().trim().takeIf { it.isNotEmpty() },
                    translator = etTranslator.text.toString().trim().takeIf { it.isNotEmpty() },
                    format = etFormat.text.toString().trim().takeIf { it.isNotEmpty() },
                    languageIso = etLanguage.text.toString().trim().takeIf { it.isNotEmpty() },
                    publishedAt = published,
                    year = published?.take(4)?.toIntOrNull(),
                    tags = parsedTags,
                    summary = etSummary.text.toString().trim().takeIf { it.isNotEmpty() },
                )
                val updatedHasFields = !updated.title.isNullOrBlank() || !updated.episode.isNullOrBlank() ||
                    !updated.series.isNullOrBlank() || !updated.writer.isNullOrBlank() ||
                    !updated.translator.isNullOrBlank() || !updated.format.isNullOrBlank() ||
                    !updated.languageIso.isNullOrBlank() || !updated.publishedAt.isNullOrBlank() ||
                    !updated.summary.isNullOrBlank() || updated.tags.isNotEmpty()
                if (!updatedHasFields && !hasOverride && !hadSourceFields) {
                    dialog.dismiss()
                    return@setOnClickListener
                }
                save(updated, R.string.book_chapter_edit_saved)
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                save(null, R.string.book_chapter_edit_restored)
            }
        }
        if (activity.isFinishing || activity.isDestroyed) return
        activity.trackDialog(dialog)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
    }
}

internal object ChapterDeletionDialogs {

    fun confirmDeleteChapter(
        activity: BookDataActivity,
        scope: LifecycleCoroutineScope,
        ref: BookRef,
        inspection: ChapterInspection,
        onMutated: (deletedBook: Boolean) -> Unit,
    ) {
        val label = mangaChapterLabel(activity, inspection.chapter)
        val hasRecords = inspection.translationCount > 0 || inspection.srCount > 0

        if (inspection.isLastChapter && inspection.mode != ChapterDeleteMode.CLEAR_RECORDS_ONLY) {
            val builder = AlertDialog.Builder(activity)
                .setTitle(R.string.book_chapter_delete_last_title)
                .setMessage(activity.getString(R.string.book_chapter_delete_last_dir, label))
                .setPositiveButton(R.string.book_chapter_delete_whole_book) { _, _ ->
                    deleteWholeBook(activity, scope, ref) { onMutated(true) }
                }
                .setNegativeButton(R.string.cancel, null)
            if (hasRecords) {
                builder.setNeutralButton(R.string.book_chapter_export_first) { _, _ ->
                    BookRecordExport.start(activity, ref)
                }
            }
            if (activity.isFinishing || activity.isDestroyed) return
            builder.create().also {
                activity.trackDialog(it)
                it.show()
                it.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
            }
            return
        }

        if (inspection.isLastChapter && inspection.mode == ChapterDeleteMode.CLEAR_RECORDS_ONLY) {
            val builder = AlertDialog.Builder(activity)
                .setTitle(R.string.book_chapter_delete_last_title)
                .setMessage(activity.getString(R.string.book_chapter_delete_last_archive, label))
                .setPositiveButton(R.string.book_data_chapter_clear_records) { _, _ ->
                    performChapterMutation(activity, scope, ref, inspection.chapter, clearOnly = true, successRes = R.string.book_chapter_records_cleared) {
                        onMutated(false)
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.book_chapter_delete_whole_book) { _, _ ->
                    deleteWholeBook(activity, scope, ref) { onMutated(true) }
                }
            if (activity.isFinishing || activity.isDestroyed) return
            builder.create().also {
                activity.trackDialog(it)
                it.show()
                it.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
            }
            return
        }

        val (titleRes, messageText, positiveRes, successRes) = when (inspection.mode) {
            ChapterDeleteMode.DELETE_DIRECTORY_CHAPTER -> Quad(
                R.string.book_data_chapter_delete,
                activity.getString(R.string.book_chapter_delete_confirm_dir, label, inspection.translationCount, inspection.srCount),
                R.string.book_data_chapter_delete,
                R.string.book_chapter_deleted,
            )
            ChapterDeleteMode.REMOVE_MISSING_PLACEHOLDER -> Quad(
                R.string.book_data_chapter_remove_placeholder,
                activity.getString(R.string.book_chapter_delete_confirm_placeholder, label, inspection.translationCount, inspection.srCount),
                R.string.book_data_chapter_remove_placeholder,
                R.string.book_chapter_placeholder_removed,
            )
            ChapterDeleteMode.CLEAR_RECORDS_ONLY -> Quad(
                R.string.book_data_chapter_clear_records,
                activity.getString(R.string.book_chapter_delete_confirm_archive, label, inspection.translationCount, inspection.srCount),
                R.string.book_data_chapter_clear_records,
                R.string.book_chapter_records_cleared,
            )
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle(titleRes)
            .setMessage(messageText)
            .setPositiveButton(positiveRes) { _, _ ->
                performChapterMutation(
                    activity,
                    scope,
                    ref,
                    inspection.chapter,
                    clearOnly = inspection.mode == ChapterDeleteMode.CLEAR_RECORDS_ONLY,
                    successRes = successRes,
                ) { onMutated(false) }
            }
            .setNegativeButton(R.string.cancel, null)
        if (hasRecords) {
            builder.setNeutralButton(R.string.book_chapter_export_first) { _, _ ->
                BookRecordExport.start(activity, ref)
            }
        }
        if (activity.isFinishing || activity.isDestroyed) return
        builder.create().also {
            activity.trackDialog(it)
            it.show()
            it.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
        }
    }

    fun confirmCleanMissingPages(
        activity: BookDataActivity,
        scope: LifecycleCoroutineScope,
        ref: BookRef,
        inspection: ChapterInspection,
        onMutated: () -> Unit,
    ) {
        val builder = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.book_data_chapter_clean_missing_pages, inspection.missingPageCount))
            .setMessage(activity.getString(R.string.book_chapter_clean_missing_pages_confirm, inspection.missingPageCount))
            .setPositiveButton(R.string.confirm) { _, _ ->
                scope.launch {
                    try {
                        MangaChapterManager.cleanMissingPagesInChapter(activity.applicationContext, ref, inspection.chapter)
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            AppNotice.show(activity, activity.getString(R.string.book_chapter_missing_pages_cleaned))
                            onMutated()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            AppNotice.show(activity, e.message ?: activity.getString(R.string.book_data_load_failed), AppNotice.Style.ERROR)
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
        if (activity.isFinishing || activity.isDestroyed) return
        builder.create().also {
            activity.trackDialog(it)
            it.show()
            it.window?.setBackgroundDrawableResource(R.drawable.dialog_background)
        }
    }

    private fun performChapterMutation(
        activity: BookDataActivity,
        scope: LifecycleCoroutineScope,
        ref: BookRef,
        chapter: MangaChapter,
        clearOnly: Boolean,
        successRes: Int,
        onDone: () -> Unit,
    ) {
        scope.launch {
            try {
                MangaChapterManager.deleteOrCleanChapter(activity.applicationContext, ref, chapter, clearOnly)
                if (!activity.isFinishing && !activity.isDestroyed) {
                    AppNotice.show(activity, activity.getString(successRes))
                    onDone()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    AppNotice.show(activity, e.message ?: activity.getString(R.string.book_data_load_failed), AppNotice.Style.ERROR)
                }
            }
        }
    }

    private fun deleteWholeBook(
        activity: BookDataActivity,
        scope: LifecycleCoroutineScope,
        ref: BookRef,
        onStarted: () -> Unit,
    ) {
        scope.launch {
            try {
                val (session, book) = withContext(Dispatchers.IO) { BookData.resolve(activity, ref) }
                LibraryDeletion.start(session.context(activity), book.kind, listOf(book.id), mapOf(book.id to book.uuid))
                onStarted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppNotice.show(activity, e.message ?: activity.getString(R.string.book_data_load_failed), AppNotice.Style.ERROR)
            }
        }
    }

    private data class Quad(val title: Int, val message: String, val positive: Int, val success: Int)
}
