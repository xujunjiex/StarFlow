package com.moe.starflow.mangaimport.reader

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * 追踪当前打开的漫画阅读器实例，使「作品数据与记录」执行章节删除或整本删除时
 * 能提前通知后台阅读器释放 `ReaderPageSource` 租约并等待进度落盘结束，避免锁等待与写竞态。
 */
internal object ReaderActivityRegistry {
    private val active = ConcurrentHashMap<String, WeakReference<MangaReaderActivity>>()
    internal val progressFlushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun register(bookKey: String, activity: MangaReaderActivity) {
        if (bookKey.isNotBlank()) active[bookKey] = WeakReference(activity)
    }

    fun unregister(bookKey: String, activity: MangaReaderActivity) {
        val current = active[bookKey]?.get()
        if (current == null || current === activity) active.remove(bookKey)
    }

    suspend fun prepareForChapterMutation(bookKey: String) {
        val flushJob = active[bookKey]?.get()?.prepareForExternalSourceMutation()
        if (flushJob != null && flushJob.isActive) {
            withTimeoutOrNull(3000) { flushJob.join() }
        }
    }

    fun closeForDeletedBook(bookKey: String) {
        active.remove(bookKey)?.get()?.let { reader ->
            reader.runOnUiThread {
                if (!reader.isFinishing && !reader.isDestroyed) reader.finish()
            }
        }
    }
}
