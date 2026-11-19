package com.moe.starflow.translate.cc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 词典解析/查表内核（纯 JVM）：注释、多候选、最长匹配、identity 阻断项、坏行、增补平面字。
 */
class CcTableTest {

    private fun tableOf(text: String): CcTable {
        val dir = Files.createTempDirectory("cc-table").toFile()
        return CcTable.load(File(dir, "t.txt").apply { writeText(text) })
    }

    private fun matchedValue(table: CcTable, text: String): Pair<Int, String>? {
        val index = table.matchIndexAt(text, 0)
        if (index < 0) return null
        return table.keyLengthOf(index) to table.valueOf(index)
    }

    @Test
    fun skipsCommentsAndTakesFirstCandidate() {
        val table = tableOf(
            """
            # Open Chinese Convert (OpenCC) Dictionary
            # Format: key	value(s) (values separated by spaces)
            甲	乙 丙
            丁	戊
            """.trimIndent()
        )
        assertEquals(2, table.entryCount)
        assertEquals(1 to "乙", matchedValue(table, "甲"))
    }

    @Test
    fun longestPrefixWins() {
        val table = tableOf("干\t幹\n干净\t乾淨\n")
        // 「干净」应按 2 字词组命中，而不是被单字「干」吃掉
        assertEquals(2 to "乾淨", matchedValue(table, "干净"))
        assertEquals(1 to "幹", matchedValue(table, "干"))
    }

    @Test
    fun identityEntryStillMatchesAndBlocksCharLayer() {
        val table = tableOf("一克\t一克\n克\t剋\n")
        assertEquals(2 to "一克", matchedValue(table, "一克"))
        assertEquals(1 to "剋", matchedValue(table, "克"))
    }

    @Test
    fun skipsBadLinesInsteadOfThrowing() {
        val table = tableOf(
            """
            无tab的行
            空值	
            正常	OK
            """.trimIndent()
        )
        assertEquals(1, table.entryCount)
        assertEquals(2 to "OK", matchedValue(table, "正常"))
    }

    @Test
    fun handlesSupplementaryPlaneKeys() {
        // 𠀀(U+20000) → 𠀁(U+20001)：UTF-16 下是两个 code unit
        val table = tableOf("\uD840\uDC00\t\uD840\uDC01\n")
        assertEquals(2, table.maxKeyLength)
        val hit = matchedValue(table, "\uD840\uDC00")
        assertEquals(2, hit?.first)
        assertEquals("\uD840\uDC01", hit?.second)
    }

    @Test
    fun applyToKeepsUnmatchedCharacters() {
        val table = tableOf("发\t發\n")
        assertEquals("Hello, 發! 😀 123", table.applyTo("Hello, 发! 😀 123"))
    }

    @Test
    fun emptyFileIsUsable() {
        val table = tableOf("# only comments\n")
        assertEquals(0, table.entryCount)
        assertEquals(0, table.maxKeyLength)
        assertEquals("abc发", table.applyTo("abc发"))
    }

    @Test
    fun duplicateKeysKeepFirstOccurrenceAfterSort() {
        // OpenCC 上游保证键唯一；万一将来重复，至少不能崩（排序后二分能命中其中之一）
        val table = tableOf("发\t發\n发\t髮\n")
        assertTrue(table.entryCount >= 1)
        assertTrue(matchedValue(table, "发") != null)
    }
}
