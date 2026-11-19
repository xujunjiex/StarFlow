package com.moe.starflow.translate.cc

import android.content.Context
import java.io.File

/**
 * 简繁转换「替换表」包的清单常量（唯一来源）。
 *
 * ## 这是什么
 * OpenCC（Apache-2.0）的 8 张纯文本词典，不是神经网络模型：运行时由 [ChineseScriptConverter]
 * 解析成只读查表结构。表**不打进 APK**，由用户在「设置 → 翻译模型配置 → 简繁转换表（离线）」
 * 里按需下载（复用 `download/` 管线，`ModelKey.ZH_SCRIPT_CC_GROUP`）。
 *
 * ## 为什么不用 assets
 * 8 张表原始 UTF-8 共 ~1.2 MB（`STPhrases` 独占 1.0 MB），打进 APK 等于给不用简繁的用户
 * 白背 0.5 MB 压缩体积；而更新词表只需要改 `downloadinfo.json` 的 `version`，不必发版。
 *
 * ⚠️ 文件必须**逐字保留上游内容**（含文件头的 `# License: Apache-2.0` 注释）：升级时整文件替换，
 * 不要在本地做任何格式转换 —— 条目数、MD5 由 `CcPackCatalogTest` 钉住。
 */
object CcPack {

    /** 落盘子目录：`getExternalFilesDir("cc")`（与 ppocrv5 / rt_detr 等同级）。 */
    const val DIR = "cc"

    /** 上游仓库（`downloadinfo.json` 的 `browser_url` 也指这里）。 */
    const val UPSTREAM = "https://github.com/BYVoid/OpenCC"

    /**
     * 固定的上游提交（**改表必须换这个 SHA 并同步 `downloadinfo.json` 的 URL/MD5/大小**）。
     * 用固定 SHA 而不是 `master`：保证任何时候下载到的都是同一份字节，MD5 才有意义。
     */
    const val COMMIT = "fae2a0a911c30764e669a7d8b0591cd8e852934a"

    /** 下载清单里的模型键名（= `ModelKey.ZH_SCRIPT_CC_GROUP` 的枚举名）。 */
    const val MODEL_KEY = "ZH_SCRIPT_CC_GROUP"

    /** 8 张表的文件名（顺序无关，仅用于「是否齐全」判断与目录内容核对）。 */
    val FILES = listOf(
        "STCharacters.txt",
        "STPhrases.txt",
        "TSCharacters.txt",
        "TSPhrases.txt",
        "TWVariants.txt",
        "TWPhrases.txt",
        "TWPhrasesRev.txt",
        "HKVariants.txt",
    )

    /** 8 个文件字节数之和（UI 上写「约 1.2 MB」的唯一来源，实测值）。 */
    const val TOTAL_BYTES = 1_200_718L

    /** 偏好键：简繁互转使用替换表（默认开）。 */
    const val KEY_ENABLED = "zh_script_table_enabled"

    /** 偏好键：目标是台湾时套用台湾用词（`軟件 → 軟體`，默认开）。 */
    const val KEY_TW_WORDING = "zh_script_table_tw_wording"

    /** 开关是否打开（默认 **开**；坏值按开处理，不要让异常把功能吞掉）。 */
    fun enabled(prefs: android.content.SharedPreferences): Boolean =
        runCatching { prefs.getBoolean(KEY_ENABLED, true) }.getOrDefault(true)

    fun dir(context: Context): File = File(context.getExternalFilesDir(null), DIR)

    fun file(context: Context, name: String): File = File(dir(context), name)

    /** 缺哪些表（空 = 齐全）。只做 stat，不读内容，可以在 UI/工厂里随时调用。 */
    fun missingFiles(context: Context): List<String> {
        val dir = dir(context)
        return FILES.filter { name ->
            val f = File(dir, name)
            !f.isFile || f.length() <= 0L
        }
    }

    fun isAvailable(context: Context): Boolean = missingFiles(context).isEmpty()
}
