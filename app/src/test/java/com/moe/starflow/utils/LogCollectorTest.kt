package com.moe.starflow.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class LogCollectorTest {

    @Test
    fun init_usesInternalFilesDirAndPersistsMoreThanOld300LineLimit() {
        val app = RuntimeEnvironment.getApplication()
        LogCollector.clear()
        LogCollector.init(app)
        LogCollector.clear()

        val active = LogCollector.getActiveLogFile()
        assertNotNull("LogCollector 初始化后应持有有效主日志文件", active)
        assertTrue(
            "主日志文件应落在 App 私有 filesDir/logs 下以避免外部目录权限阻塞: ${active?.absolutePath}",
            active!!.absolutePath.startsWith(File(app.filesDir, "logs").absolutePath)
        )

        for (i in 1..450) {
            LogCollector.d("LogCollectorTest", "line-$i")
        }
        assertTrue("异步落盘队列应在超时内完成刷盘", LogCollector.flush(3_000L))
        val persisted = active.readLines().filter { it.contains("LogCollectorTest") }
        assertEquals("应保留超过旧 300 行窗口的全部 450 条日志", 450, persisted.size)
        assertTrue(persisted.first().contains("line-1"))
        assertTrue(persisted.last().contains("line-450"))
        assertTrue("readLogFile 应能读到全部已落盘日志", LogCollector.readLogFile().contains("line-450"))

        LogCollector.clear()
        assertEquals("clear 后主日志文件应被清空", "", active.readText())
        assertTrue("clear 后内存缓冲应为空", LogCollector.getAllLogs().isEmpty())
    }
}
