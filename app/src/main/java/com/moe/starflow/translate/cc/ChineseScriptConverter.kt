package com.moe.starflow.translate.cc

import android.content.Context
import com.moe.starflow.utils.LogCollector
import java.io.File

/**
 * 简繁转换门面：按语向选链 → 用 [CcTable] 逐层替换。
 *
 * ## 链路（与 OpenCC 的 config 等价）
 * | 语向 | 步骤 |
 * |---|---|
 * | 简 → 台 | `STPhrases+STCharacters` → `TWPhrases`（用词，可关） → `TWVariants`（字形） |
 * | 简 → 港 | `STPhrases+STCharacters` → `HKVariants`（字形；香港无官方用词包） |
 * | 简 → 通用繁 | `STPhrases+STCharacters` |
 * | 台 → 简 | `TWPhrasesRev`（用词回退） → `TSPhrases+TSCharacters` |
 * | 港/通用繁 → 简 | `TSPhrases+TSCharacters` |
 *
 * ⚠️ **必须分层、不能把台湾/香港用词表塞进第一遍**：`TWPhrases` 的键是**繁体**（`軟件 → 軟體`），
 * 简体输入 `软件` 在第一步只匹配得到 `STPhrases` 的 `软件 → 軟件`；用词层只有在**第一遍产出繁体之后**
 * 再扫一遍才生效 —— 这正是 OpenCC `s2twp` 用多步 conversion_chain 的原因。
 *
 * ## 失败策略
 * 表缺失 / 解析异常 / 目录不可读 → 返回 `null`（调用方回退到翻译模型），只记一条 W 日志。
 * 简繁转换是可选增强，**绝不能把主翻译流程带崩**（与 `TextTransformer` 同一纪律）。
 */
object ChineseScriptConverter {

    private const val TAG = "ChineseConv"

    private val cache = HashMap<String, CcTable>()
    private var cacheRoot: String? = null

    /** 8 张表是否齐全（只做 stat）。 */
    fun isAvailable(context: Context): Boolean =
        runCatching { CcPack.isAvailable(context) }.getOrDefault(false)

    /** 清理已缓存的词典表（删除/重下后释放内存，避免继续读取旧表）。 */
    fun clearCache() = synchronized(cache) {
        cache.clear()
        cacheRoot = ""
    }

    /** 仅供单测：换夹具/删文件后清缓存（生产代码调 [clearCache]）。 */
    internal fun resetCacheForTest() = clearCache()

    /**
     * 预热：把两种语向用到的 8 张表预先解析好（后台线程调用；重复调用幂等）。
     *
     * ⚠️ 首次解析要读 1.2 MB 文本并排序（实测 STPhrases 约 30 ms / STCharacters 13 ms，
     * 全量 ~50 ms 量级，但低端机与冷启动会更慢）。若等到用户第一次翻简繁才加载，
     * 那一次会明显卡一下 —— 所以在「引擎创建时语向就是简繁」与「下载完成」两个时机预热。
     */
    fun warmUp(context: Context) {
        runCatching {
            CcPack.FILES.forEach { table(context, it) }
        }.onFailure {
            LogCollector.w(TAG, "预热失败: ${it.javaClass.simpleName} ${it.message}")
        }
    }

    /** 读取偏好里的「台湾用词」开关（默认开）；坏值按开处理。 */
    fun twWordingEnabled(prefs: android.content.SharedPreferences): Boolean =
        runCatching { prefs.getBoolean(CcPack.KEY_TW_WORDING, true) }.getOrDefault(true)

    /**
     * 按语向转换；不是简繁语向返回 `null`（表示「本路由器不管这次请求」）。
     *
     * @param twWording 台湾用词层（`軟件 → 軟體`）；关掉只做字形转换。
     */
    fun convert(
        context: Context,
        text: String,
        source: String,
        target: String,
        twWording: Boolean = true,
    ): String? {
        val direction = ScriptVariant.directionOf(source, target) ?: return null
        if (text.isEmpty()) return text
        return try {
            val sourceKind = ScriptVariant.kindOf(source)
            val targetKind = ScriptVariant.kindOf(target)
            when (direction) {
                ConversionDirection.S2T -> {
                    var out = step(context, "STPhrases.txt", "STCharacters.txt").apply(text)
                    if (targetKind == ScriptKind.TRADITIONAL_TW && twWording) {
                        out = table(context, "TWPhrases.txt").applyTo(out)
                    }
                    when (targetKind) {
                        ScriptKind.TRADITIONAL_TW -> table(context, "TWVariants.txt").applyTo(out)
                        ScriptKind.TRADITIONAL_HK -> table(context, "HKVariants.txt").applyTo(out)
                        else -> out
                    }
                }

                ConversionDirection.T2S -> {
                    var current = text
                    if (sourceKind == ScriptKind.TRADITIONAL_TW) {
                        current = table(context, "TWPhrasesRev.txt").applyTo(current)
                    }
                    step(context, "TSPhrases.txt", "TSCharacters.txt").apply(current)
                }
            }
        } catch (t: Throwable) {
            LogCollector.w(TAG, "简繁转换失败（回退翻译模型）: ${t.javaClass.simpleName} ${t.message}")
            null
        }
    }

    /**
     * 一个「步骤」= 一遍文本扫描，表按顺序试、**先命中先赢**。
     *
     * `[STPhrases, STCharacters]` 就是 OpenCC 的 group dict：词组优先、单字兜底。
     */
    private class Step(private val tables: List<CcTable>) {
        fun apply(text: String): String {
            if (tables.size == 1) return tables[0].applyTo(text)
            val out = StringBuilder(text.length + (text.length shr 3) + 8)
            var i = 0
            while (i < text.length) {
                var matched = false
                for (table in tables) {
                    val index = table.matchIndexAt(text, i)
                    if (index >= 0) {
                        out.append(table.valueOf(index))
                        i += table.keyLengthOf(index)
                        matched = true
                        break
                    }
                }
                if (!matched) {
                    out.append(text[i])
                    i++
                }
            }
            return out.toString()
        }
    }

    private fun step(context: Context, vararg names: String): Step =
        Step(names.map { table(context, it) })

    private fun table(context: Context, name: String): CcTable = synchronized(cache) {
        val file = CcPack.file(context, name)
        val root = file.parentFile?.absolutePath.orEmpty()
        if (cacheRoot != root) {
            cache.clear()
            cacheRoot = root
        }
        cache[name] ?: load(context, file, name).also { cache[name] = it }
    }

    private fun load(context: Context, file: File, name: String): CcTable {
        val started = System.nanoTime()
        val table = CcTable.load(file)
        val ms = (System.nanoTime() - started) / 1_000_000
        LogCollector.d(TAG, "加载 $name: ${table.entryCount} 条, 最长键 ${table.maxKeyLength}, ${ms}ms")
        return table
    }
}
