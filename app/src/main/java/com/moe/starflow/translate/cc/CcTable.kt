package com.moe.starflow.translate.cc

import com.moe.starflow.utils.LogCollector
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 一份 OpenCC 词典的紧凑只读表示（`键 \t 值1 值2 …`，取**第一个**候选值）。
 *
 * ## 为什么不用 `HashMap<String, String>`
 * 简→繁词组表 5 万条，`HashMap` 的 `String` 开销约 6 MB；这里把键/值拼成两块 `CharArray`
 * 加偏移索引，实测总内存 ~1.2 MB。中间会临时排序一次（一次性，加载期）。
 *
 * ## 匹配语义
 * 与 OpenCC 一致：**最长前缀匹配**，命中即取第一个候选值。表里刻意保留的「identity 条目」
 * （如 `一克 → 一克`）是**阻断项**：命中后原样输出并跳过对应长度，从而挡住单字层把
 * `克` 转成 `剋`。所以不能把「键值相同」的条目当冗余删掉。
 *
 * ## 线程安全
 * 构造完成后只读；[matchIndexAt] / [valueOf] 不持有可变状态，可多线程并发调用。
 */
class CcTable private constructor(
    private val keys: CharArray,
    private val keyOffset: IntArray,
    private val keyLength: IntArray,
    private val values: CharArray,
    private val valueOffset: IntArray,
    private val valueLength: IntArray,
    private val buckets: HashMap<Char, Bucket>,
) {

    private class Bucket(val start: Int, val end: Int, val lengthMask: Int) {
        /** 该首字下最长的键长度（掩码最高位）。 */
        val maxLength: Int get() = 31 - Integer.numberOfLeadingZeros(lengthMask)
    }

    val entryCount: Int get() = keyOffset.size

    /** 最长键（UTF-16 单位数）；调用方可按它跳过不可能命中的位置。 */
    val maxKeyLength: Int = buckets.values.maxOfOrNull { it.maxLength } ?: 0

    /** 在 `text[from]` 处找最长匹配，返回条目下标；未命中返回 -1。 */
    fun matchIndexAt(text: CharSequence, from: Int): Int {
        if (from < 0 || from >= text.length) return -1
        val bucket = buckets[text[from]] ?: return -1
        val room = text.length - from
        var len = if (room < bucket.maxLength) room else bucket.maxLength
        while (len >= 1) {
            if (bucket.lengthMask and (1 shl len) != 0) {
                val index = binarySearch(text, from, len, bucket.start, bucket.end)
                if (index >= 0) return index
            }
            len--
        }
        return -1
    }

    fun keyLengthOf(index: Int): Int = keyLength[index]

    fun valueOf(index: Int): String = String(values, valueOffset[index], valueLength[index])

    /** 单表一次遍扫：命中的片段换成值，未命中的字符原样保留。 */
    fun applyTo(text: CharSequence): String {
        val out = StringBuilder(text.length + (text.length shr 3) + 8)
        var i = 0
        while (i < text.length) {
            val index = matchIndexAt(text, i)
            if (index >= 0) {
                out.append(valueOf(index))
                i += keyLength[index]
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    private fun binarySearch(probe: CharSequence, from: Int, len: Int, from0: Int, to0: Int): Int {
        var lo = from0
        var hi = to0 - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = compareProbe(probe, from, len, mid)
            when {
                cmp == 0 -> return mid
                cmp < 0 -> hi = mid - 1
                else -> lo = mid + 1
            }
        }
        return -1
    }

    private fun compareProbe(probe: CharSequence, from: Int, len: Int, index: Int): Int {
        val kLen = keyLength[index]
        val kOff = keyOffset[index]
        val n = if (len < kLen) len else kLen
        var i = 0
        while (i < n) {
            val diff = probe[from + i] - keys[kOff + i]
            if (diff != 0) return diff
            i++
        }
        return len - kLen
    }

    companion object {
        private const val TAG = "CcTable"

        /**
         * 解析一份词典；坏行（无 tab / 空键 / 空值）跳过并计数，不抛异常。
         *
         * ⚠️ **不要改回 `BufferedReader.readLine()` + `substring`**：那是每行一个 String，
         * 5 万行表在真机上要多花几百毫秒（首次翻译会明显卡一下）。这里整文件解码成
         * `CharArray` 后手工按 `\n` / `\t` 扫描，只在最终结构里保留字符数组。
         */
        fun load(file: File): CcTable {
            val keyChars = StringBuilder(1 shl 18)
            val valueChars = StringBuilder(1 shl 18)
            var capacity = 1 shl 12
            var keyOff = IntArray(capacity)
            var keyLen = IntArray(capacity)
            var valOff = IntArray(capacity)
            var valLen = IntArray(capacity)
            var count = 0
            var skipped = 0

            val chars = String(file.readBytes(), StandardCharsets.UTF_8).toCharArray()
            val total = chars.size
            var cursor = if (total > 0 && chars[0] == '\uFEFF') 1 else 0
            var lineStart = cursor
            while (cursor <= total) {
                val lineBreak = cursor == total || chars[cursor] == '\n'
                if (lineBreak) {
                    var lineEnd = cursor
                    if (lineEnd > lineStart && chars[lineEnd - 1] == '\r') lineEnd--
                    if (lineEnd > lineStart) {
                        val first = chars[lineStart]
                        if (first != '#' && first != '\t' && first != ' ') {
                            var tab = lineStart
                            while (tab < lineEnd && chars[tab] != '\t') tab++
                            val keyLength = tab - lineStart
                            if (keyLength <= 0 || tab >= lineEnd) {
                                skipped++
                            } else {
                                var valueStart = tab + 1
                                while (valueStart < lineEnd && chars[valueStart] == ' ') valueStart++
                                var valueEnd = valueStart
                                while (valueEnd < lineEnd && chars[valueEnd] != ' ' && chars[valueEnd] != '\t') valueEnd++
                                if (valueEnd <= valueStart) {
                                    skipped++
                                } else {
                                    if (count == capacity) {
                                        capacity *= 2
                                        keyOff = keyOff.copyOf(capacity)
                                        keyLen = keyLen.copyOf(capacity)
                                        valOff = valOff.copyOf(capacity)
                                        valLen = valLen.copyOf(capacity)
                                    }
                                    keyOff[count] = keyChars.length
                                    keyLen[count] = keyLength
                                    keyChars.append(chars, lineStart, keyLength)
                                    valOff[count] = valueChars.length
                                    valLen[count] = valueEnd - valueStart
                                    valueChars.append(chars, valueStart, valueEnd - valueStart)
                                    count++
                                }
                            }
                        }
                    }
                    lineStart = cursor + 1
                }
                cursor++
            }

            if (skipped > 0) LogCollector.w(TAG, "${file.name}: 跳过 $skipped 行（无 tab / 空键 / 空值）")

            // 按 (字符, 长度) 排序：字典序排序后同首字的键连续，二分检索才成立
            val order = Array(count) { it }
            order.sortWith { a, b ->
                val aLen = keyLen[a]
                val bLen = keyLen[b]
                val aOff = keyOff[a]
                val bOff = keyOff[b]
                val n = if (aLen < bLen) aLen else bLen
                var i = 0
                while (i < n) {
                    val diff = keyChars[aOff + i] - keyChars[bOff + i]
                    if (diff != 0) return@sortWith diff
                    i++
                }
                aLen - bLen
            }

            val sortedKeys = CharArray(keyChars.length)
            val sortedValues = CharArray(valueChars.length)
            val sortedKeyOff = IntArray(count)
            val sortedKeyLen = IntArray(count)
            val sortedValOff = IntArray(count)
            val sortedValLen = IntArray(count)
            var keyCursor = 0
            var valueCursor = 0
            for (newIndex in 0 until count) {
                val old = order[newIndex]
                sortedKeyOff[newIndex] = keyCursor
                sortedKeyLen[newIndex] = keyLen[old]
                keyChars.getChars(keyOff[old], keyOff[old] + keyLen[old], sortedKeys, keyCursor)
                keyCursor += keyLen[old]
                sortedValOff[newIndex] = valueCursor
                sortedValLen[newIndex] = valLen[old]
                valueChars.getChars(valOff[old], valOff[old] + valLen[old], sortedValues, valueCursor)
                valueCursor += valLen[old]
            }

            // 首字分桶：桶内按长度掩码限定要试的键长（12 次二分 → 通常 1~3 次）
            val buckets = HashMap<Char, Bucket>(256)
            var start = 0
            while (start < count) {
                val first = sortedKeys[sortedKeyOff[start]]
                var end = start
                var mask = 0
                while (end < count && sortedKeys[sortedKeyOff[end]] == first) {
                    mask = mask or (1 shl sortedKeyLen[end])
                    end++
                }
                buckets[first] = Bucket(start, end, mask)
                start = end
            }

            return CcTable(
                keys = sortedKeys,
                keyOffset = sortedKeyOff,
                keyLength = sortedKeyLen,
                values = sortedValues,
                valueOffset = sortedValOff,
                valueLength = sortedValLen,
                buckets = buckets,
            )
        }
    }
}
