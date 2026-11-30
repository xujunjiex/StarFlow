package com.moe.starflow.mangaimport.reader

import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * 追踪当前打开的漫画阅读器实例，使「作品数据与记录」执行章节删除或整本删除时
 * 能提前通知后台阅读器释放 `ReaderPageSource` 租约，避免锁等待并确保返回阅读器后刷新。
 */
internal object ReaderActivityRegistry {
    private val active = ConcurrentHashMap<String, WeakReference<MangaReaderActivity>>()

    fun register(bookKey: String, activity: MangaReaderActivity) {
        if (bookKey.isNotBlank()) active[bookKey] = WeakReference(activity)
    }

    fun unregister(bookKey: String, activity: MangaReaderActivity) {
        val current = active[bookKey]?.get()
        if (current == null || current === activity) active.remove(bookKey)
    }

    fun prepareForChapterMutation(bookKey: String) {
        active[bookKey]?.get()?.prepareForExternalSourceMutation()
    }

    fun closeForDeletedBook(bookKey: String) {
        active.remove(bookKey)?.get()?.let { reader ->
            reader.runOnUiThread {
                if (!reader.isFinishing && !reader.isDestroyed) reader.finish()
            }
        }
    }
}
