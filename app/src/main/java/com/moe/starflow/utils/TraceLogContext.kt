package com.moe.starflow.utils

import android.content.Context
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 统一日志业务域归类（用于日志中心筛选与甘特图双向关联）。
 */
enum class LogDomain(val code: String) {
    MANGA("manga"),
    NOVEL("novel"),
    SCREENSHOT("screenshot"),
    GAME("game"),
    MODEL("model"),
    NETWORK("network"),
    CRASH("crash"),
    SYSTEM("system");

    companion object {
        fun fromCode(code: String?): LogDomain =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: SYSTEM

        fun fromTag(tag: String): LogDomain {
            val t = tag.lowercase()
            return when {
                t.contains("crash") || t.contains("exitreason") || t.contains("anr") -> CRASH
                t.contains("novel") -> NOVEL
                t.contains("floatingball") || t.contains("gameocr") || t.contains("game") -> GAME
                t.contains("mangafloating") || t.contains("screenshot") || t.contains("mediaprojection") -> SCREENSHOT
                t.contains("model") || t.contains("download") || t.contains("llama") ||
                    t.contains("ppocr") || t.contains("detr") || t.contains("onnx") || t.contains("bubblepop") -> MODEL
                t.contains("openai") || t.contains("translateutils") || t.contains("translation") ||
                    t.contains("translator") || t.contains("http") || t.contains("sse") ||
                    t.contains("circuit") || t.contains("updatechecker") -> NETWORK
                t.contains("reader") || t.contains("chapterjob") || t.contains("incrementalbatch") ||
                    t.contains("manga") || t.contains("bubble") || t.contains("statusoverlay") ||
                    t.contains("srprocessor") -> MANGA
                else -> SYSTEM
            }
        }
    }
}

/**
 * 当前翻译流水线的日志关联作用域：
 * 通过 [TraceLogContext] 挂在协程上下文上，切线程时自动随 `ThreadContextElement` 透传，
 * 让深层调用（OCR / 擦除 / API / 降级 / 渲染）无需改任何方法签名即可自动打上 `[#r42·STAGE]`。
 */
data class TraceLogScope(
    val runTag: String,
    val domain: LogDomain,
    val stage: String = "",
)

/**
 * 轻量短号生成器（如 `r1`, `r2`, ...）。
 * 初始化后持久化到 SharedPreferences，重启不撞号；单测环境无 Context 时退化为进程内单调计数。
 */
object TraceRunTagGenerator {
    private const val PREF_NAME = "starflow_trace_seq"
    private const val KEY_SEQ = "next_run_seq"

    private val counter = AtomicLong(0L)
    private val persistLock = Any()
    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        runCatching {
            val sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val saved = sp.getLong(KEY_SEQ, 0L)
            counter.updateAndGet { cur -> maxOf(cur, saved) }
        }
    }

    fun next(): String {
        val id = counter.incrementAndGet()
        appContext?.let { ctx ->
            synchronized(persistLock) {
                val latest = counter.get()
                runCatching {
                    ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putLong(KEY_SEQ, latest)
                        .apply()
                }
            }
        }
        return "r$id"
    }

    /** 仅用于单测重置。 */
    internal fun resetForTest(startAt: Long = 0L) {
        appContext = null
        counter.set(startAt)
    }
}

/**
 * 协程线程上下文元素：跨 `Dispatchers.IO` / `Dispatchers.Default` 调度时自动同步当前线程的 [TraceLogScope]。
 */
class TraceLogContext(
    val scope: TraceLogScope?,
) : ThreadContextElement<TraceLogScope?>, AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<TraceLogContext> {
        private val currentScope = ThreadLocal<TraceLogScope?>()

        fun current(): TraceLogScope? = currentScope.get()

        fun <T> withBlockingScope(scope: TraceLogScope?, block: () -> T): T {
            val prev = currentScope.get()
            currentScope.set(scope)
            return try {
                block()
            } finally {
                if (prev == null) currentScope.remove() else currentScope.set(prev)
            }
        }

        fun <T> withBlockingStage(stage: String, block: () -> T): T {
            val cur = currentScope.get() ?: return block()
            return withBlockingScope(cur.copy(stage = stage), block)
        }
    }

    override fun updateThreadContext(context: CoroutineContext): TraceLogScope? {
        val previous = currentScope.get()
        if (scope == null) currentScope.remove() else currentScope.set(scope)
        return previous
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: TraceLogScope?) {
        if (oldState == null) currentScope.remove() else currentScope.set(oldState)
    }
}

/** 在当前流水线协程内切换阶段标签（保持 `runTag` 与 `domain` 不变）。 */
suspend inline fun <T> withTraceStage(stage: String, crossinline block: suspend () -> T): T {
    val cur = TraceLogContext.current() ?: return block()
    return withContext(TraceLogContext(cur.copy(stage = stage))) {
        block()
    }
}
