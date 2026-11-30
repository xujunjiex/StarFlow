package com.moe.starflow.library

import android.content.res.ColorStateList
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.moe.starflow.R
import com.moe.starflow.mangaimport.data.MangaChapter
import com.moe.starflow.mangaimport.data.MangaSourceIndex
import com.moe.starflow.mangaimport.data.mangaChapterLabel
import com.moe.starflow.utils.FontSync
import org.json.JSONObject

internal class BookDataChapterRecordsAdapter(
    private val onShowRecord: (type: String, title: String, row: JSONObject) -> Unit,
) : RecyclerView.Adapter<BookDataChapterRecordsAdapter.Holder>() {

    companion object {
        private const val CHUNK_SIZE = 30
    }

    data class ChapterGroup(
        val chapter: MangaChapter,
        val chapterKey: String,
        val isReading: Boolean,
        val isMissing: Boolean,
        val isPartialMissing: Boolean,
        val missingCount: Int,
        val translationRows: List<JSONObject>,
        val srRows: List<JSONObject>,
        val sourceRows: List<JSONObject>,
    )

    private var groups: List<ChapterGroup> = emptyList()
    private var activeType: String = "translation"
    private var bookMissing: Boolean = false
    private val expandedKeys = HashSet<String>()
    private val limits = HashMap<String, Int>()
    private var initializedDefault = false

    fun submit(
        list: List<ChapterGroup>,
        category: String,
        isBookMissing: Boolean,
        defaultExpandKey: String?,
    ) {
        groups = list
        activeType = category
        bookMissing = isBookMissing
        val validKeys = list.mapTo(HashSet()) { it.chapterKey }
        val hadExpanded = expandedKeys.isNotEmpty()
        expandedKeys.retainAll(validKeys)
        limits.keys.retainAll(validKeys)
        if ((!initializedDefault || (hadExpanded && expandedKeys.isEmpty())) &&
            defaultExpandKey != null && defaultExpandKey in validKeys
        ) {
            expandedKeys.add(defaultExpandKey)
            initializedDefault = true
        }
        notifyDataSetChanged()
    }

    fun setCategory(category: String) {
        if (activeType == category) return
        activeType = category
        notifyDataSetChanged()
    }

    fun expandAndFocus(chapterKey: String) {
        expandedKeys.add(chapterKey)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_book_data_chapter_record, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val group = groups[position]
        val context = holder.itemView.context
        val expanded = group.chapterKey in expandedKeys

        holder.title.text = mangaChapterLabel(context, group.chapter)
        FontSync.apply(holder.title)

        when {
            group.isMissing -> {
                holder.badge.visibility = View.VISIBLE
                holder.badge.setText(R.string.book_data_chapter_missing_badge)
                holder.badge.setTextColor(ContextCompat.getColor(context, R.color.red))
            }
            group.isPartialMissing -> {
                holder.badge.visibility = View.VISIBLE
                holder.badge.setText(R.string.book_data_chapter_partial_badge)
                holder.badge.setTextColor(ContextCompat.getColor(context, R.color.red))
            }
            group.isReading -> {
                holder.badge.visibility = View.VISIBLE
                holder.badge.setText(R.string.book_data_current_reading_tag)
                holder.badge.setTextColor(ContextCompat.getColor(context, R.color.primary))
            }
            else -> holder.badge.visibility = View.GONE
        }

        holder.summary.text = if (group.missingCount > 0) {
            context.getString(
                R.string.book_data_chapter_record_summary_missing,
                group.chapter.pageCount,
                group.missingCount,
                group.translationRows.size,
                group.srRows.size,
            )
        } else {
            context.getString(
                R.string.book_data_chapter_record_summary,
                group.chapter.pageCount,
                group.translationRows.size,
                group.srRows.size,
            )
        }
        FontSync.apply(holder.summary)

        holder.chevron.setImageResource(
            if (expanded) R.drawable.baseline_expand_less else R.drawable.baseline_expand_more
        )
        holder.body.visibility = if (expanded) View.VISIBLE else View.GONE

        holder.header.setOnClickListener {
            if (!expandedKeys.add(group.chapterKey)) {
                expandedKeys.remove(group.chapterKey)
            }
            val pos = holder.adapterPosition
            if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos) else notifyDataSetChanged()
        }

        if (!expanded) {
            holder.rowsContainer.removeAllViews()
            holder.loadMore.visibility = View.GONE
            return
        }

        val rows = when (activeType) {
            "sr" -> group.srRows
            "source" -> group.sourceRows
            else -> group.translationRows
        }
        holder.rowsContainer.removeAllViews()
        if (rows.isEmpty()) {
            holder.emptyText.visibility = View.VISIBLE
            holder.loadMore.visibility = View.GONE
            return
        }
        holder.emptyText.visibility = View.GONE

        val limit = limits[group.chapterKey] ?: CHUNK_SIZE
        val shown = rows.take(limit)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        shown.forEachIndexed { idx, row ->
            val pageNumber = if (activeType == "source") {
                group.chapter.startPage + idx + 1
            } else {
                row.optInt("pageIndex") + 1
            }
            val title = recordTitle(context, activeType, row, pageNumber)
            val preview = recordPreview(context, activeType, row)

            val item = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            val heading = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            heading.addView(TextView(context).apply {
                text = title
                textSize = 14f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setTextIsSelectable(true)
                FontSync.apply(this)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            heading.addView(MaterialButton(context).apply {
                backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                setTextColor(ContextCompat.getColor(context, R.color.primary))
                strokeWidth = 0
                elevation = 0f
                stateListAnimator = null
                textSize = 13f
                setText(R.string.reader_translate_row_detail)
                setOnClickListener { onShowRecord(activeType, title, row) }
            })
            item.addView(heading)
            item.addView(TextView(context).apply {
                text = preview
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                setTextIsSelectable(true)
                FontSync.apply(this)
            })
            holder.rowsContainer.addView(item)
            if (idx < shown.lastIndex) {
                holder.rowsContainer.addView(
                    View(context).apply { setBackgroundColor(ContextCompat.getColor(context, R.color.divider)) },
                    LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)),
                )
            }
        }

        val remaining = rows.size - shown.size
        if (remaining > 0) {
            holder.loadMore.visibility = View.VISIBLE
            holder.loadMore.text = context.getString(R.string.book_data_load_more, remaining)
            holder.loadMore.setOnClickListener {
                limits[group.chapterKey] = limit + CHUNK_SIZE
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos) else notifyDataSetChanged()
            }
        } else {
            holder.loadMore.visibility = View.GONE
        }
    }

    override fun getItemCount(): Int = groups.size

    private fun recordTitle(context: android.content.Context, type: String, row: JSONObject, pageNumber: Int): String {
        val address = context.getString(R.string.book_data_page_number, pageNumber)
        val status = if (type == "source") {
            context.getString(
                when {
                    row.optBoolean("missing") || bookMissing -> R.string.book_source_missing
                    row.optBoolean("sourceChanged") -> R.string.book_source_changed
                    else -> R.string.book_source_available
                }
            )
        } else {
            row.optString("stateLabel").ifBlank { context.getString(R.string.book_data_unknown) }
        }
        return "$address · $status"
    }

    private fun recordPreview(context: android.content.Context, type: String, row: JSONObject): String = when (type) {
        "source" -> listOf(row.optString("path"), row.optString("entry"))
            .filter { it.isNotBlank() && it != "null" }
            .distinct()
            .joinToString(" / ")
        "sr" -> listOf(
            row.optString("modelName").takeIf { it.isNotBlank() && it != "null" }.orEmpty(),
            context.getString(
                when {
                    row.isNull("artifactAvailable") -> R.string.book_data_artifact_unknown
                    row.optBoolean("artifactAvailable") -> R.string.book_data_artifact_available
                    else -> R.string.book_data_artifact_missing
                }
            ),
            row.optString("failMessage").takeIf { it.isNotBlank() && it != "null" }.orEmpty(),
        ).filter { it.isNotBlank() }.joinToString(" · ")
        else -> sequenceOf("failMessage", "translatedText", "sourceText")
            .map { if (row.isNull(it)) "" else row.optString(it).trim() }
            .firstOrNull { it.isNotBlank() }
            ?.take(300)
            ?: context.getString(R.string.book_data_no_text)
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val header: View = view.findViewById(R.id.layout_chapter_header)
        val title: TextView = view.findViewById(R.id.tv_record_chapter_title)
        val badge: TextView = view.findViewById(R.id.tv_record_chapter_badge)
        val summary: TextView = view.findViewById(R.id.tv_record_chapter_summary)
        val chevron: ImageView = view.findViewById(R.id.iv_record_expand)
        val body: View = view.findViewById(R.id.layout_chapter_body)
        val emptyText: TextView = view.findViewById(R.id.tv_chapter_empty)
        val rowsContainer: LinearLayout = view.findViewById(R.id.layout_chapter_rows)
        val loadMore: MaterialButton = view.findViewById(R.id.btn_chapter_load_more)
    }
}
