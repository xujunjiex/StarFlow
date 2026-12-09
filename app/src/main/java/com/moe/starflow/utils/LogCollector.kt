package com.moe.starflow.utils
import com.moe.starflow.translate.widget.*

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 统一日志收集器（内存缓冲 + 文件持久化，固定 [MAX_ENTRIES] 条滚动）
 *
 * 日志文件 `getExternalFilesDir/logs/starflow.log` 持久化最近 [MAX_ENTRIES]（当前 1500）条日志
 * （所有级别）：异步批追加写入，超过 [MAX_ENTRIES] 自动换出最旧的；**闪退/进程死亡后文件仍保留**，
 * 重开 app 时 init 载入缓冲，日志查看器能看到上次（含多次）崩溃的记录。用户可手动清理。
 *
 * - 内存缓冲：日志查看器实时查看最近 [MAX_ENTRIES] 条（进程死亡即清空）
 * - 文件落盘：后台单线程按批追加写入，超限丢最旧；native 崩溃块由 llamacpp 信号
 *   处理器追加写入同一文件（滚动由 Java 侧维护，处理器内不做读文件解析）
 * - 启动时把文件内容（最近 [MAX_ENTRIES] 行）载入内存缓冲，崩溃后重开 app 查看器也能看到
 *
 * ⚠️ 必须在 Application.onCreate 调用 [init] 后才能落盘（否则只有内存缓冲）。
 */
object LogCollector {

    // 日志 tag 常量
    const val TAG_OCR = "OCR"
    const val TAG_DETECTION = "DetectionBridge"

    /** 开发者「详细调试日志」开关持久化键（默认关闭：屏蔽 V 级逐气泡/Prompt 刷屏） */
    const val KEY_VERBOSE_DEBUG = "LogCollector_Verbose_Debug"

    /** 日志文件名（统一） */
    const val LOG_FILE_NAME = "starflow.log"

    /** 日志条数上限：内存缓冲 + 文件行数，超过自动换出最旧（丢最旧保留最新） */
    private const val MAX_ENTRIES = 1500

    /** 是否开启详细调试日志（V 级入队与落盘）；默认关闭以防 1500 行被逐气泡/Prompt 刷爆 */
    @Volatile
    private var verboseDebugEnabled: Boolean = false

    /** 本次进程内因精简模式而屏蔽的 V 级冗余日志计数（供日志中心展示降噪成效） */
    private val suppressedVerboseCounter = java.util.concurrent.atomic.AtomicLong(0L)

    fun isVerboseDebugEnabled(): Boolean = verboseDebugEnabled

    fun getSuppressedVerboseCount(): Long = suppressedVerboseCounter.get()

    fun setVerboseDebugEnabled(context: Context?, enabled: Boolean) {
        verboseDebugEnabled = enabled
        if (context != null) {
            runCatching {
                CustomPreference.getInstance(context.applicationContext)
                    .setBoolean(KEY_VERBOSE_DEBUG, enabled)
            }
        }
    }

    internal fun setVerboseDebugEnabledForTest(enabled: Boolean) {
        verboseDebugEnabled = enabled
    }

    /** 旧版全量日志残留检测阈值（超了判定为异常残留并清理） */
    private const val MAX_ERROR_REPORT_BYTES = 1024 * 1024L

    /**
     * 文件滚动检查的松弛量：**不要每写一行就扫一遍文件**。
     * [trimFileToTail] 要 readLines + writeText 整个文件，而翻译一页会打几十行日志 ——
     * 每行都裁剪 = 每次都全量读写一遍文件（还在调用线程上），纯粹白烧 I/O。
     * 攒到 MAX_ENTRIES + 这个数再裁，文件行数上限依旧只在 MAX_ENTRIES + SLACK 量级。
     */
    private const val TRIM_SLACK_LINES = 200

    /** 崩溃块头部保留行数（banner / sig= / mem: / diag: / 前若干帧） */
    private const val CRASH_HEAD_LINES = 120

    /** 主日志文件目录（私有 filesDir/logs，归属 App UID，USB 可经 run-as 直接读取） */
    @Volatile
    private var logDir: File? = null

    /** 主日志文件（App 私有目录，保证始终可写） */
    @Volatile
    private var logFile: File? = null

    /** 外部存储镜像日志文件（仅在可写时同步写入，便于文件管理器查看） */
    @Volatile
    private var externalLogFile: File? = null

    private val bufferLock = Any()
    private val buffer = ArrayDeque<LogEntry>(MAX_ENTRIES + 1)

    /** 主文件当前行数（只在 synchronized(file) 内读写；-1 = 未知，裁剪时重新数） */
    @Volatile
    private var fileLineCount = -1

    /** 外部镜像文件当前行数 */
    @Volatile
    private var externalFileLineCount = -1

    private const val ASYNC_QUEUE_CAPACITY = 4096

    private sealed class WriteCommand {
        data class Append(val entry: LogEntry, val primary: File?, val mirror: File?) : WriteCommand()
        data class Flush(val latch: CountDownLatch) : WriteCommand()
        data class Clear(val primary: File?, val mirror: File?, val latch: CountDownLatch) : WriteCommand()
    }

    private val writeQueue = LinkedBlockingQueue<WriteCommand>(ASYNC_QUEUE_CAPACITY)
    private val writerStarted = AtomicBoolean(false)

    private fun ensureWriterStarted() {
        if (!writerStarted.compareAndSet(false, true)) return
        Thread({
            val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            val batch = ArrayList<WriteCommand>(64)
            while (true) {
                try {
                    val first = writeQueue.take()
                    batch.clear()
                    batch.add(first)
                    writeQueue.drainTo(batch, 63)

                    var pendingPrimary: File? = null
                    var pendingMirror: File? = null
                    var pendingText: StringBuilder? = null

                    fun flushPendingText() {
                        val sb = pendingText ?: return
                        if (sb.isNotEmpty()) {
                            val chunk = sb.toString()
                            appendToFile(pendingPrimary, chunk, isPrimary = true)
                            appendToFile(pendingMirror, chunk, isPrimary = false)
                        }
                        pendingPrimary = null
                        pendingMirror = null
                        pendingText = null
                    }

                    for (cmd in batch) {
                        when (cmd) {
                            is WriteCommand.Append -> {
                                if (pendingText != null &&
                                    (pendingPrimary != cmd.primary || pendingMirror != cmd.mirror)
                                ) {
                                    flushPendingText()
                                }
                                if (pendingText == null) {
                                    pendingPrimary = cmd.primary
                                    pendingMirror = cmd.mirror
                                    pendingText = StringBuilder(256)
                                }
                                pendingText!!.append(formatForFile(cmd.entry, df))
                            }
                            is WriteCommand.Flush -> {
                                flushPendingText()
                                cmd.latch.countDown()
                            }
                            is WriteCommand.Clear -> {
                                flushPendingText()
                                try {
                                    cmd.primary?.let { synchronized(it) { it.writeText(""); fileLineCount = 0 } }
                                } catch (_: Exception) {
                                }
                                try {
                                    cmd.mirror?.let { synchronized(it) { it.writeText(""); externalFileLineCount = 0 } }
                                } catch (_: Exception) {
                                }
                                cmd.latch.countDown()
                            }
                        }
                    }
                    flushPendingText()
                } catch (_: InterruptedException) {
                    // 后台日志落盘守护线程忽略外部中断，继续消费队列
                } catch (_: Throwable) {
                }
            }
        }, "LogCollector-Writer").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    private fun formatForFile(entry: LogEntry, df: SimpleDateFormat): String {
        val time = df.format(java.util.Date(entry.timestamp))
        val runSuffix = when {
            entry.runTag.isNullOrBlank() -> ""
            entry.stage.isNullOrBlank() -> " [#${entry.runTag}]"
            else -> " [#${entry.runTag}·${entry.stage}]"
        }
        val sb = StringBuilder("[$time] ${entry.level}/${entry.tag}$runSuffix: ${entry.message}")
        if (entry.throwable != null) {
            sb.append("\n").append(sanitize(Log.getStackTraceString(entry.throwable)))
        }
        sb.append('\n')
        return sb.toString()
    }

    /** 入队优先命令（Flush / Clear / W / E）：队列满时只淘汰最老的普通 Append，不误删同步控制命令。 */
    private fun offerPreservingControl(cmd: WriteCommand): Boolean {
        if (writeQueue.offer(cmd)) return true
        val it = writeQueue.iterator()
        while (it.hasNext()) {
            if (it.next() is WriteCommand.Append) {
                it.remove()
                break
            }
        }
        return writeQueue.offer(cmd)
    }

    /** 阻塞等待当前已入队的异步日志全部落盘（崩溃前与文件读取/单测使用）。 */
    fun flush(timeoutMs: Long = 2_000L): Boolean {
        if (!writerStarted.get()) return true
        val latch = CountDownLatch(1)
        val cmd = WriteCommand.Flush(latch)
        if (!offerPreservingControl(cmd)) return false
        return try {
            latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun ensureWritableFile(file: File): Boolean = try {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        java.io.FileOutputStream(file, true).use { }
        file.canWrite()
    } catch (_: Exception) {
        false
    }

    /** 返回当前主持久化日志文件（供诊断与测试读取）。 */
    fun getActiveLogFile(): File? = logFile

    /**
     * 初始化文件落盘。幂等：重复调用只刷新路径。
     * 优先落盘到 App 私有目录 `filesDir/logs/starflow.log` 避免外部目录权限冲突；
     * 若外部 `getExternalFilesDir/logs/starflow.log` 可写，则同步镜像一份。
     * @param context 应用上下文（取 applicationContext）
     */
    @Synchronized
    fun init(context: Context) {
        try {
            val appCtx = context.applicationContext
            TraceRunTagGenerator.init(appCtx)
            verboseDebugEnabled = runCatching {
                CustomPreference.getInstance(appCtx).getBoolean(KEY_VERBOSE_DEBUG, false)
            }.getOrDefault(false)
            val internalDir = File(appCtx.filesDir, "logs")
            val internalFile = File(internalDir, LOG_FILE_NAME)
            val extFile = appCtx.getExternalFilesDir(null)?.let { File(File(it, "logs"), LOG_FILE_NAME) }

            val primary = when {
                ensureWritableFile(internalFile) -> internalFile
                extFile != null && ensureWritableFile(extFile) -> extFile
                else -> null
            }
            val mirror = if (primary != null && extFile != null && extFile.absolutePath != primary.absolutePath && ensureWritableFile(extFile)) {
                extFile
            } else {
                null
            }

            logDir = primary?.parentFile
            logFile = primary
            externalLogFile = mirror
            fileLineCount = -1
            externalFileLineCount = -1

            // 超限时按保留崩溃头 + 尾部滚动裁剪，避免启动时整文件清空把上次崩溃日志抹掉
            if (primary != null && primary.exists() && primary.length() > MAX_ERROR_REPORT_BYTES) {
                synchronized(primary) { fileLineCount = trimFileToTail(primary) }
            }
            if (mirror != null && mirror.exists() && mirror.length() > MAX_ERROR_REPORT_BYTES) {
                synchronized(mirror) { externalFileLineCount = trimFileToTail(mirror) }
            }
            // 把文件内容（上次会话，含崩溃）载入缓冲，闪退后查看器仍能看到
            loadTailFromFile(primary, extFile)
        } catch (_: Exception) {
        }
    }

    /**
     * 启动时把文件尾部日志载入内存缓冲。
     * 文件最多 [MAX_ENTRIES] 行，上次会话/崩溃的内容都在里面。
     */
    private fun loadTailFromFile(primary: File? = logFile, fallback: File? = null) {
        val file = when {
            primary != null && primary.exists() && primary.length() > 0L -> primary
            fallback != null && fallback.exists() && fallback.length() > 0L -> fallback
            else -> return
        }
        try {
            var lastLevel = "I"
            var lastTag = "History"
            val anchorDateMs = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
            var lastTimestamp = anchorDateMs
            var lastRunTag: String? = null
            var lastStage: String? = null
            val allLines = synchronized(file) { file.readText().split('\n') }
            if (file === logFile) fileLineCount = allLines.size
            val lines = allLines.takeLast(MAX_ENTRIES)
            val parsedEntries = ArrayList<LogEntry>(lines.size)
            for (line in lines) {
                if (line.isBlank()) continue
                val parsed = parseFileLine(line, lastLevel, lastTag, lastTimestamp, lastRunTag, lastStage, anchorDateMs)
                lastLevel = parsed.level
                lastTag = parsed.tag
                lastTimestamp = parsed.timestamp
                lastRunTag = parsed.runTag
                lastStage = parsed.stage
                parsedEntries.add(parsed)
            }
            synchronized(bufferLock) {
                buffer.clear()
                val startIdx = (parsedEntries.size - MAX_ENTRIES).coerceAtLeast(0)
                for (i in startIdx until parsedEntries.size) {
                    buffer.addLast(parsedEntries[i])
                }
            }
        } catch (_: Exception) {
        }
    }

    // 文件行格式（向后兼容旧格式）：
    // 新：[yyyy-MM-dd HH:mm:ss.SSS] L/TAG [#r42·API]: msg  或  [HH:mm:ss.SSS] L/TAG [#r42·API]: msg
    // 旧：[HH:mm:ss.SSS] L/TAG: msg
    private val FILE_LINE_REGEX = Regex(
        """^\[(?:(\d{4}-\d{2}-\d{2}) )?(\d{2}:\d{2}:\d{2}\.\d{3})] ([VDIWE])/([^\s:\[]+)(?: \[#([A-Za-z0-9_-]+)(?:·([^\]\s]+))?])?: (.*)$"""
    )

    private fun parseTimestamp(datePart: String, timePart: String, anchorDateMs: Long): Long {
        return try {
            if (datePart.isNotEmpty()) {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).parse("$datePart $timePart")?.time
                    ?: anchorDateMs
            } else {
                val anchorDay = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date(anchorDateMs))
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).parse("$anchorDay $timePart")?.time
                    ?: anchorDateMs
            }
        } catch (_: Exception) {
            anchorDateMs
        }
    }

    /**
     * 把文件里的日志行解析回 [LogEntry]。带标准前缀的按级别还原（E 级继续红色高亮）；
     * 无前缀的行（多行堆栈的后续行）继承最近一条的级别/tag/时间戳/runTag/stage，避免重启后堆栈被撕裂；
     * 无法识别的崩溃特征行（native 崩溃块）标 E 级醒目并继承时间戳。
     */
    private fun parseFileLine(
        line: String,
        lastLevel: String,
        lastTag: String,
        lastTimestamp: Long = System.currentTimeMillis(),
        lastRunTag: String? = null,
        lastStage: String? = null,
        anchorDateMs: Long = lastTimestamp,
    ): LogEntry {
        val m = FILE_LINE_REGEX.matchEntire(line)
        if (m != null) {
            val datePart = m.groupValues[1]
            val timePart = m.groupValues[2]
            val level = m.groupValues[3]
            val tag = m.groupValues[4]
            val runTag = m.groupValues[5].takeIf { it.isNotBlank() }
            val stage = m.groupValues[6].takeIf { it.isNotBlank() }
            val msg = m.groupValues[7]
            val ts = parseTimestamp(datePart, timePart, anchorDateMs)
            return LogEntry(
                level = level,
                tag = tag,
                message = msg,
                throwable = null,
                timestamp = ts,
                runTag = runTag,
                stage = stage,
                domain = LogDomain.fromTag(tag),
            )
        }
        if (line.contains("NATIVE CRASH") || line.contains("END CRASH") ||
            line.startsWith("sig=") || line.startsWith("#")) {
            return LogEntry("E", "NativeCrash", line, timestamp = lastTimestamp, domain = LogDomain.CRASH)
        }
        // 无前缀行（如 Java 异常堆栈的 \tat ... 后续行）：继承上一条级别、时间戳与关联上下文
        if (lastLevel == "E" || lastLevel == "W") {
            return LogEntry(
                level = lastLevel,
                tag = lastTag,
                message = line,
                timestamp = lastTimestamp,
                runTag = lastRunTag,
                stage = lastStage,
                domain = LogDomain.fromTag(lastTag),
            )
        }
        return LogEntry(
            level = "I",
            tag = "History",
            message = line,
            timestamp = lastTimestamp,
            runTag = lastRunTag,
            stage = lastStage,
            domain = LogDomain.SYSTEM,
        )
    }

    /** 统一日志文件路径（Java + native 共用） */
    val logFilePath: String?
        get() = logFile?.absolutePath

    /** 统一日志文件（给 AboutMe 崩溃日志入口展示用） */
    val crashLogFile: File?
        get() = logFile

    /** 读取文件落盘的全部日志（native 崩溃 backtrace 也在这里） */
    fun readLogFile(): String {
        flush(1_000L)
        val file = logFile ?: return ""
        return try {
            synchronized(file) {
                if (file.exists()) file.readText() else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    data class LogEntry(
        val level: String,  // D, I, W, E, V
        val tag: String,
        val message: String,
        val throwable: Throwable? = null,
        val timestamp: Long = System.currentTimeMillis(),
        val runTag: String? = null,
        val stage: String? = null,
        val domain: LogDomain = LogDomain.fromTag(tag),
    ) {
        fun format(): String {
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(java.util.Date(timestamp))
            val runSuffix = when {
                runTag.isNullOrBlank() -> ""
                stage.isNullOrBlank() -> " [#$runTag]"
                else -> " [#$runTag·$stage]"
            }
            val sb = StringBuilder("[$time] $level/$tag$runSuffix: $message")
            if (throwable != null) {
                sb.append("\n").append(Log.getStackTraceString(throwable))
            }
            return sb.toString()
        }
    }

    fun v(tag: String, msg: String): Int {
        if (verboseDebugEnabled) {
            addEntry("V", tag, msg)
        } else {
            suppressedVerboseCounter.incrementAndGet()
        }
        return runCatching { Log.v(tag, msg) }.getOrDefault(0)
    }

    fun d(tag: String, msg: String): Int {
        addEntry("D", tag, msg)
        return runCatching { Log.d(tag, msg) }.getOrDefault(0)
    }

    fun i(tag: String, msg: String): Int {
        addEntry("I", tag, msg)
        return runCatching { Log.i(tag, msg) }.getOrDefault(0)
    }

    fun w(tag: String, msg: String): Int {
        addEntry("W", tag, msg)
        return runCatching { Log.w(tag, msg) }.getOrDefault(0)
    }

    fun w(tag: String, msg: String, tr: Throwable?): Int {
        addEntry("W", tag, msg, tr)
        return runCatching { Log.w(tag, msg, tr) }.getOrDefault(0)
    }

    fun e(tag: String, msg: String): Int {
        addEntry("E", tag, msg)
        return runCatching { Log.e(tag, msg) }.getOrDefault(0)
    }

    fun e(tag: String, msg: String, tr: Throwable?): Int {
        addEntry("E", tag, msg, tr)
        return runCatching { Log.e(tag, msg, tr) }.getOrDefault(0)
    }

    private fun addEntry(level: String, tag: String, msg: String, tr: Throwable? = null) {
        val scope = TraceLogContext.current()
        val tagDomain = LogDomain.fromTag(tag)
        val resolvedDomain = if (tagDomain == LogDomain.CRASH) {
            LogDomain.CRASH
        } else {
            scope?.domain ?: tagDomain
        }
        val sanitizedMsg = sanitize(msg)
        val entry = LogEntry(
            level = level,
            tag = tag,
            message = sanitizedMsg,
            throwable = tr,
            runTag = scope?.runTag?.takeIf { it.isNotBlank() },
            stage = scope?.stage?.takeIf { it.isNotBlank() },
            domain = resolvedDomain,
        )
        synchronized(bufferLock) {
            buffer.addLast(entry)
            while (buffer.size > MAX_ENTRIES) {
                buffer.removeFirst()
            }
        }
        val primary = logFile
        val mirror = externalLogFile
        if (primary != null || mirror != null) {
            ensureWriterStarted()
            val cmd = WriteCommand.Append(entry, primary, mirror)
            if (level == "E" || level == "W") {
                offerPreservingControl(cmd)
            } else {
                writeQueue.offer(cmd)
            }
        }
    }

    private fun appendToFile(file: File?, line: String, isPrimary: Boolean) {
        if (file == null) return
        val addedLines = line.count { it == '\n' }.coerceAtLeast(1)
        try {
            synchronized(file) {
                file.appendText(line)
                if (isPrimary) {
                    if (fileLineCount < 0) fileLineCount = countLines(file)
                    fileLineCount += addedLines
                    if (fileLineCount > MAX_ENTRIES + TRIM_SLACK_LINES || file.length() > MAX_ERROR_REPORT_BYTES) {
                        fileLineCount = trimFileToTail(file)
                    }
                } else {
                    if (externalFileLineCount < 0) externalFileLineCount = countLines(file)
                    externalFileLineCount += addedLines
                    if (externalFileLineCount > MAX_ENTRIES + TRIM_SLACK_LINES || file.length() > MAX_ERROR_REPORT_BYTES) {
                        externalFileLineCount = trimFileToTail(file)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 文件滚动：行数超 [MAX_ENTRIES] 时丢最旧、保留最新。
     *
     * **崩溃块保护**：文件含 NATIVE CRASH 块时，保留「**崩溃块头部**（banner / sig / mem / diag /
     * 前若干帧，共 [CRASH_HEAD_LINES] 行）+ 最新日志」，中间用一行省略标记连起来。
     * 只保留尾部（takeLast）会从崩溃块头部一行行啃掉 —— 先丢 banner，最后整块消失，
     * 闪退后导出日志再也查不到崩溃原因（本方法存在的意义）。
     *
     * ⚠️ 每次调用都要 readLines + writeText 整个文件，**不要每写一行日志就调**：
     * 由 [addEntry] 按 [TRIM_SLACK_LINES] 攒批触发。
     */
    private fun trimFileToTail(file: File): Int {
        if (file.length() == 0L) {
            return 0
        }
        return try {
            val lines = file.readLines()
            if (lines.size <= MAX_ENTRIES) {
                return lines.size
            }
            val crashStart = lines.indexOfFirst { it.contains("NATIVE CRASH") }
            val kept: List<String> = if (crashStart >= 0) {
                // ⚠️ 崩溃块**头部**必须留住：banner / sig= / mem: / diag: / 前若干帧是唯一诊断入口。
                // 单纯 takeLast(MAX_ENTRIES) 会从头部一行行啃（先啃掉 banner，最后整块消失）——
                // 这正是"崩溃块不会被滚动挤出"那句承诺被打破的方式。
                val headEnd = minOf(lines.size, crashStart + CRASH_HEAD_LINES)
                val head = lines.subList(crashStart, headEnd)
                val tailKeep = (MAX_ENTRIES - head.size).coerceAtLeast(0)
                val tailStart = maxOf(headEnd, lines.size - tailKeep)
                if (tailStart >= lines.size) head
                else head + "… ${tailStart - headEnd} lines omitted (log rolled) …" +
                    lines.subList(tailStart, lines.size)
            } else {
                lines.takeLast(MAX_ENTRIES)
            }
            file.writeText(kept.joinToString("\n") + "\n")
            kept.size
        } catch (_: Exception) {
            -1
        }
    }

    /** 数文件行数（init 已记过；只在计数器未知时兜底调用）。 */
    private fun countLines(file: File): Int = try {
        file.readLines().size
    } catch (_: Exception) {
        -1
    }

    /**
     * 获取所有日志（保持写入先后顺序）
     */
    fun getAllLogs(): List<LogEntry> = synchronized(bufferLock) {
        buffer.toList()
    }

    /**
     * 结构化日志查询（供「诊断与日志中心」、甘特图关联日志面板与诊断包导出器复用）。
     */
    fun queryLogs(
        levels: Set<String>? = null,
        domains: Set<LogDomain>? = null,
        runTag: String? = null,
        stage: String? = null,
        keyword: String? = null,
        includeVerbose: Boolean = true,
    ): List<LogEntry> {
        val trimmedKeyword = keyword?.trim()?.lowercase().orEmpty()
        val normalizedRun = runTag?.trim()?.removePrefix("#")?.takeIf { it.isNotBlank() }
        val normalizedStage = stage?.trim()?.takeIf { it.isNotBlank() }
        return getAllLogs().filter { e ->
            if (!includeVerbose && e.level == "V") return@filter false
            if (levels != null && e.level !in levels) return@filter false
            if (domains != null && domains.isNotEmpty()) {
                val tagDomain = LogDomain.fromTag(e.tag)
                if (e.domain !in domains && tagDomain !in domains) return@filter false
            }
            if (normalizedRun != null && !normalizedRun.equals(e.runTag, ignoreCase = true)) {
                return@filter false
            }
            if (normalizedStage != null && !normalizedStage.equals(e.stage, ignoreCase = true)) {
                return@filter false
            }
            if (trimmedKeyword.isNotEmpty()) {
                val hay = buildString {
                    append(e.tag).append(' ')
                    append(e.message).append(' ')
                    if (e.throwable != null) append(e.throwable.toString()).append(' ')
                    if (!e.runTag.isNullOrBlank()) append('#').append(e.runTag).append(' ')
                    if (!e.stage.isNullOrBlank()) append(e.stage)
                }.lowercase()
                if (!hay.contains(trimmedKeyword)) return@filter false
            }
            true
        }
    }

    /** 按时间窗口兜底截取日志（兼容无 `runTag` 的历史老轨迹）。 */
    fun queryByTimeWindow(startMs: Long, endMs: Long, maxLines: Int = 80): List<LogEntry> {
        return getAllLogs()
            .filter { it.level != "V" && it.timestamp in startMs..endMs }
            .takeLast(maxLines)
    }

    private val REDACT_RULES: List<Pair<Regex, String>> = listOf(
        // Authorization / Proxy-Authorization headers & JSON (supports Bearer, Basic, DeepL-Auth-Key, TC3-HMAC-SHA256, HMAC-SHA256, ApiKey, Token)
        Regex(
            """((?:\\?["'])?(?:proxy-)?authorization(?:\\?["'])?\s*[:=]\s*(?:\\?["'])?(?:(?:Bearer|Basic|DeepL-Auth-Key|ApiKey|Token|HMAC-SHA256|TC3-HMAC-SHA256)\s+)?)[^\r\n"',;{}\\]+""",
            RegexOption.IGNORE_CASE,
        ) to "$1***REDACTED***",
        Regex("""(Bearer\s+)[A-Za-z0-9._~+/=-]{6,}""", RegexOption.IGNORE_CASE) to "$1***REDACTED***",
        // Known provider key prefixes
        Regex("""\bsk-[A-Za-z0-9._-]{6,}\b""") to "sk-***REDACTED***",
        Regex("""\bAIza[0-9A-Za-z_-]{20,}\b""") to "AIza***REDACTED***",
        Regex("""\bgsk_[A-Za-z0-9_-]{10,}\b""") to "gsk_***REDACTED***",
        Regex("""\b(AKIA|AKID)[A-Za-z0-9]{12,}\b""") to "$1***REDACTED***",
        // Embedded URL / proxy credentials: scheme://user:pass@host
        Regex("""((?:https?|socks5h?)://[^:@\s/]+:)[^@\s/]+(@)""", RegexOption.IGNORE_CASE) to "$1***REDACTED***$2",
        // Query parameters carrying keys/tokens/signatures
        Regex("""([?&](?:key|api[_-]?key|token|access[_-]?token|secret|sig|signature|auth|password)=)[^&\s#\\]+""", RegexOption.IGNORE_CASE) to "$1***REDACTED***",
        // Key-value pairs (both plain k=v / k: v and JSON/escaped-JSON "k": "v")
        Regex(
            """((?:\\?["'])?(?:x-api-key|ocp-apim-subscription-key|api[_-]?key|access[_-]?token|refresh[_-]?token|secret[_-]?(?:key|id)?|access[_-]?key|app[_-]?key|subscription[_-]?key|password|passwd|pwd|token|secret|set-cookie|cookie)(?:\\?["'])?\s*[:=]\s*(?:\\?["'])?)[^\s"',&;\r\n}\\]+""",
            RegexOption.IGNORE_CASE,
        ) to "$1***REDACTED***",
    )

    /** 脱敏日志文本，抹除 API Key / Bearer Token / 代理口令 / JSON 凭据等敏感信息。 */
    fun sanitize(text: String): String {
        var out = text
        for ((regex, repl) in REDACT_RULES) {
            out = regex.replace(out, repl)
        }
        return out
    }

    internal fun parseLineForTest(line: String, lastLevel: String = "I", lastTag: String = "History"): LogEntry =
        parseFileLine(line, lastLevel, lastTag)

    /**
     * 获取格式化的脱敏日志文本
     */
    fun getFormattedLogs(): String {
        return sanitize(getAllLogs().joinToString("\n") { it.format() })
    }

    /**
     * 清空日志（内存缓冲 + 文件）。用户手动清理入口。
     */
    fun clear() {
        synchronized(bufferLock) {
            buffer.clear()
        }
        suppressedVerboseCounter.set(0L)
        val primary = logFile
        val mirror = externalLogFile
        if (writerStarted.get()) {
            val latch = CountDownLatch(1)
            val drained = ArrayList<WriteCommand>()
            writeQueue.drainTo(drained)
            for (cmd in drained) {
                when (cmd) {
                    is WriteCommand.Flush -> cmd.latch.countDown()
                    is WriteCommand.Clear -> cmd.latch.countDown()
                    is WriteCommand.Append -> Unit
                }
            }
            offerPreservingControl(WriteCommand.Clear(primary, mirror, latch))
            runCatching { latch.await(1_000L, TimeUnit.MILLISECONDS) }
            return
        }
        try {
            primary?.let { synchronized(it) { it.writeText(""); fileLineCount = 0 } }
        } catch (_: Exception) {
        }
        try {
            mirror?.let { synchronized(it) { it.writeText(""); externalFileLineCount = 0 } }
        } catch (_: Exception) {
        }
    }
}
