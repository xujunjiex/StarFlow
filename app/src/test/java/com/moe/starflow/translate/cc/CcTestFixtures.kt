package com.moe.starflow.translate.cc

import android.content.Context
import java.io.File

/**
 * 单测夹具安装：把 `app/src/test/resources/cc/` 的迷你词表拷进
 * `getExternalFilesDir("cc")`，模拟「用户已下载替换表」。
 *
 * ⚠️ 夹具**不是**上游数据，只包含能验证链路的最小条目（见 `tools/cc-make-fixtures.js`）。
 */
object CcTestFixtures {

    fun install(context: Context) {
        val dir = CcPack.dir(context)
        dir.mkdirs()
        CcPack.FILES.forEach { name ->
            val bytes = CcTestFixtures::class.java.classLoader!!
                .getResourceAsStream("cc/$name")
                ?.use { it.readBytes() }
                ?: error("缺少测试夹具 cc/$name")
            File(dir, name).writeBytes(bytes)
        }
        ChineseScriptConverter.resetCacheForTest()
    }

    fun remove(context: Context) {
        val dir = CcPack.dir(context)
        CcPack.FILES.forEach { name -> File(dir, name).delete() }
        ChineseScriptConverter.resetCacheForTest()
    }
}
