package com.moe.starflow.library

import android.content.Context
import com.moe.starflow.R
import com.moe.starflow.mangaimport.data.ComicMetadata
import com.moe.starflow.mangaimport.data.ComicMetadataParser
import com.moe.starflow.mangaimport.data.ImportedMangaStore
import com.moe.starflow.mangaimport.data.MangaChapter
import com.moe.starflow.mangaimport.data.MangaSourceIndex
import com.moe.starflow.mangaimport.data.NestedArchiveSupport
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 单章基础信息覆写存储。
 *
 * - 初始信息来自章节自带 XML/JSON（`ComicInfo.xml` / `comet.xml` / `meta.json`），无则留空；
 * - 用户修改只保存在 App 内部数据库与 StarFlow 配套 JSON 中，绝不重写原压缩包或第三方元数据；
 * - 仅在「作品数据与记录」页面按章读写，不影响书架页的整部漫画简介编辑。
 */
object ChapterMetadataStore {

    fun chapterKey(chapter: MangaChapter, index: MangaSourceIndex?): String {
        if (index != null) {
            val page = index.pages.getOrNull(chapter.startPage)
            if (page != null) {
                val hasNested = index.pages.any { NestedArchiveSupport.hasNested(it.entry) }
                return when {
                    !index.standalone -> page.chapter.ifEmpty { "__root__" }
                    hasNested -> page.chapter.ifEmpty { "__root__" }
                    else -> if (chapter.title.isEmpty()) "__root__:${chapter.number}" else "entry:${chapter.title}"
                }
            }
        }
        return if (chapter.title.isEmpty()) "legacy:${chapter.number}" else "legacy:${chapter.title}:${chapter.number}"
    }

    fun parseOverrides(raw: String?): Map<String, ComicMetadata> {
        if (raw.isNullOrBlank()) return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, ComicMetadata>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val item = obj.optJSONObject(k) ?: continue
            out[k] = fromJson(item)
        }
        return out
    }

    fun overrideFor(bookJson: JSONObject, chapterKey: String): ComicMetadata? {
        val raw = bookJson.optString("chapterMetadataOverrides")
        if (raw.isBlank()) return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val entry = obj.optJSONObject(chapterKey) ?: return null
        return fromJson(entry)
    }

    fun hasOverride(bookJson: JSONObject, chapterKey: String): Boolean {
        val raw = bookJson.optString("chapterMetadataOverrides")
        if (raw.isBlank()) return false
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        return obj.has(chapterKey)
    }

    /** 保存或清除（`metadata == null`）指定章节的基础信息覆写。 */
    fun editChapterMetadata(
        context: Context,
        ref: BookRef,
        chapterKey: String,
        metadata: ComicMetadata?,
    ) {
        val session = LibrarySessions.forLocation(context, ref.locationId)
        val revision = UUID.randomUUID().toString()
        synchronized(ImportedMangaStore) {
            session.database.runInTransaction {
                session.assertWritable(ref.key)
                val current = session.database.catalog().byUuid(ref.uuid)
                    ?.takeIf { it.kind == "manga" }
                    ?: throw java.io.IOException(context.getString(R.string.book_reference_expired))
                val body = JSONObject(current.body)
                val overrides = body.optString("chapterMetadataOverrides")
                    .takeIf { it.isNotBlank() }
                    ?.let { runCatching { JSONObject(it) }.getOrNull() }
                    ?: JSONObject()
                if (metadata == null) {
                    overrides.remove(chapterKey)
                } else {
                    overrides.put(chapterKey, toJson(metadata))
                }
                val serialized = if (overrides.length() == 0) "" else overrides.toString()
                require(serialized.toByteArray(Charsets.UTF_8).size < ComicMetadataParser.MAX_METADATA_BYTES - 1024) {
                    context.getString(R.string.import_desc_too_long)
                }
                if (serialized.isEmpty()) body.remove("chapterMetadataOverrides")
                else body.put("chapterMetadataOverrides", serialized)
                body.put("chapterMetadataRevision", revision)
                session.putBook("manga", current.id, body)
                MangaDescriptions.enqueue(session, current.uuid, revision, scope = "chapter")
            }
        }
        LibrarySessions.changes.value += 1
        session.scheduleFlush()
    }

    fun removeChapterKeyInBody(body: JSONObject, chapterKey: String): String? {
        val raw = body.optString("chapterMetadataOverrides")
        if (raw.isBlank()) return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (!obj.has(chapterKey)) return null
        obj.remove(chapterKey)
        if (obj.length() == 0) body.remove("chapterMetadataOverrides")
        else body.put("chapterMetadataOverrides", obj.toString())
        val revision = UUID.randomUUID().toString()
        body.put("chapterMetadataRevision", revision)
        return revision
    }

    internal fun toJson(meta: ComicMetadata): JSONObject = JSONObject().apply {
        meta.title?.trim()?.takeIf { it.isNotEmpty() }?.let { put("title", it) }
        meta.episode?.trim()?.takeIf { it.isNotEmpty() }?.let { put("episode", it) }
        meta.series?.trim()?.takeIf { it.isNotEmpty() }?.let { put("series", it) }
        meta.writer?.trim()?.takeIf { it.isNotEmpty() }?.let { put("writer", it) }
        meta.translator?.trim()?.takeIf { it.isNotEmpty() }?.let { put("translator", it) }
        meta.format?.trim()?.takeIf { it.isNotEmpty() }?.let { put("format", it) }
        meta.languageIso?.trim()?.takeIf { it.isNotEmpty() }?.let { put("languageIso", it) }
        meta.publishedAt?.trim()?.takeIf { it.isNotEmpty() }?.let { put("publishedAt", it) }
        meta.summary?.trim()?.takeIf { it.isNotEmpty() }?.let { put("summary", it) }
        val cleanTags = meta.tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanTags.isNotEmpty()) put("tags", JSONArray(cleanTags))
    }

    internal fun fromJson(obj: JSONObject): ComicMetadata {
        val tagsArr = obj.optJSONArray("tags")
        val tags = if (tagsArr == null) emptyList() else (0 until tagsArr.length()).mapNotNull {
            tagsArr.optString(it).trim().takeIf(String::isNotEmpty)
        }
        val published = obj.optString("publishedAt").trim().takeIf { it.isNotEmpty() }
        val year = published?.take(4)?.toIntOrNull()
        return ComicMetadata(
            title = obj.optString("title").trim().takeIf { it.isNotEmpty() },
            episode = obj.optString("episode").trim().takeIf { it.isNotEmpty() },
            series = obj.optString("series").trim().takeIf { it.isNotEmpty() },
            writer = obj.optString("writer").trim().takeIf { it.isNotEmpty() },
            translator = obj.optString("translator").trim().takeIf { it.isNotEmpty() },
            format = obj.optString("format").trim().takeIf { it.isNotEmpty() },
            tags = tags,
            languageIso = obj.optString("languageIso").trim().takeIf { it.isNotEmpty() },
            year = year,
            summary = obj.optString("summary").trim().takeIf { it.isNotEmpty() },
            publishedAt = published,
        )
    }
}
