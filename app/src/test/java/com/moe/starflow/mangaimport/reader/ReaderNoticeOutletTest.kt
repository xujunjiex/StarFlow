package com.moe.starflow.mangaimport.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **阅读器 / 书架提示出口守卫**（源码级）。
 *
 * 用户口径（2026-10）：「阅读器、书架所有的提示报错信息全部使用顶部系统弹窗系统，
 * 用截屏翻译那个同款（支持调节显示位置、时间的那个）」。
 *
 * 也就是说：这两处的用户提示都必须经过 `com.moe.starflow.utils.AppNotice` —— 它优先走
 * `TranslationStatusOverlay`（`TYPE_APPLICATION_OVERLAY` 系统窗口，位置/时长读
 * `Status_Position` / `Status_Duration`），只在**两条兜底**成立时才退回系统 Toast：
 * ① `status_overlay_enabled` 开关被关掉；② 没有「显示在其他应用上层」权限（浮层静默失败）。
 * 2026-10 起兜底判据从阅读器收敛进 [AppNotice]，它也是全应用**唯一**允许调
 * `UiUtils.showToast` 的地方。
 *
 * ⚠️ 为什么用源码断言：这两个类的构造需要完整的 Activity/WindowManager 环境，
 * 而"某处直接 `UiUtils.showToast`"正是历史上反复出现的回归（用户报「点了没反应、什么提示都没有」），
 * 它不崩不报错、单测也照过 —— 只能盯源码钉死（与 `PanelThemeGuardTest` 同一手法）。
 */
class ReaderNoticeOutletTest {

    private fun src(rel: String): String {
        val f = java.io.File(rel)
        assertTrue("找不到源码：${f.absolutePath}", f.exists())
        return f.readText().replace("\r\n", "\n")
    }

    private fun readerSource() =
        src("src/main/java/com/moe/starflow/mangaimport/reader/MangaReaderActivity.kt")

    /** 「书架」= 导入书架这一页（用户口径里的书架提示就是这 4 处）。 */
    private fun bookshelfSource() =
        src("src/main/java/com/moe/starflow/mangaimport/ImportMangaFragment.kt")

    private fun appNoticeSource() =
        src("src/main/java/com/moe/starflow/utils/AppNotice.kt")

    /** `notifyUser` 的函数体（到下一个同缩进的成员定义为止，不用魔法窗口长度）。 */
    private fun notifyUserBody(text: String): String {
        val start = text.indexOf("private fun notifyUser(")
        assertTrue("找不到 notifyUser —— 阅读器提示必须收敛到这一个出口", start >= 0)
        val end = text.indexOf("\n    private fun ", start + 1).let { if (it > start) it else text.length }
        return text.substring(start, end)
    }

    /** 阅读器里**不许**再出现"直接弹 Toast"的出口 —— 全部经 notifyUser → AppNotice。 */
    @Test
    fun readerHasNoDirectToastOutlet() {
        val text = readerSource()
        assertEquals(
            "阅读器里不允许直接 `UiUtils.showToast`（发提示请走 notifyUser → AppNotice）",
            0,
            Regex("UiUtils\\.showToast\\(").findAll(text).count(),
        )
        assertFalse(
            "阅读器不该再 import UiUtils（兜底只剩 AppNotice 一处）",
            text.contains("import com.moe.starflow.utils.UiUtils"),
        )
        assertTrue(
            "notifyUser 必须整体委托 AppNotice.show（两条兜底判据都在那边）",
            notifyUserBody(text).contains("AppNotice.show(this, text, style, autoDismiss = autoDismiss)"),
        )
    }

    /** **书架**（导入页）的 4 处提示同样必须走 AppNotice —— 不许留直接 Toast。 */
    @Test
    fun bookshelfNoticesGoThroughAppNotice() {
        val text = bookshelfSource()
        assertEquals(
            "书架里不允许直接 `UiUtils.showToast`（全部走 AppNotice）",
            0,
            Regex("UiUtils\\.showToast\\(").findAll(text).count(),
        )
        assertFalse(
            "书架不该再 import UiUtils",
            text.contains("import com.moe.starflow.utils.UiUtils"),
        )
        for (key in listOf(
            "import_rename_empty",        // 名称不能为空
            "import_cancel_too_late",     // 取消得太晚，已经导入完成
        )) {
            assertTrue(
                "`$key` 必须走 AppNotice.show(requireContext(), getString(R.string.$key)…)",
                text.contains("AppNotice.show(requireContext(), getString(R.string.$key)"),
            )
        }
        assertTrue("文件丢失必须提供恢复入口", text.contains("BookRecoveryDialog.show("))
    }

    /** **唯一**允许 `UiUtils.showToast` 的 AppNotice：两条兜底判据必须都在。 */
    @Test
    fun appNoticeIsTheSingleToastFallback() {
        val text = appNoticeSource()
        assertEquals(
            "兜底 Toast 只允许出现在 AppNotice 里，且只有一处",
            1,
            Regex("UiUtils\\.showToast\\(").findAll(text).count(),
        )
        assertTrue(
            "必须判总开关 `status_overlay_enabled`（关掉后 overlay 的 show* 第一句就 return）",
            text.contains("KEY_OVERLAY_ENABLED") && text.contains("status_overlay_enabled"),
        )
        assertTrue(
            "必须判 `TranslationStatusOverlay.canDraw`（没给悬浮窗权限时浮层静默失败，" +
                "用户看到的是「点了毫无反馈」）",
            text.contains("TranslationStatusOverlay.canDraw("),
        )
        assertTrue(
            "两条判据收在一个 canUseOverlay() 里，阅读器/书架共用",
            text.contains("fun canUseOverlay(context: Context): Boolean"),
        )
        assertTrue(
            "画不出来时必须退回 Toast，不能静默",
            // ⚠️ 兜底出口收敛成一个私有 toast()：有两处要退（普通提示 / 用户主动点的进行中提示），
            //    每处各写一遍 `UiUtils.showToast` 会把上面那条"只有一处"的断言撞红。
            text.contains("private fun toast(context: Context, text: String)") &&
                text.contains("toast(app, text)"),
        )
    }

    /** 成员函数 [name] 的函数体（到下一个同缩进的 `private fun` 为止）。 */
    private fun bodyOf(text: String, name: String): String {
        val start = text.indexOf("private fun $name(")
        assertTrue("找不到 $name", start >= 0)
        val end = text.indexOf("\n    private fun ", start + 1).let { if (it > start) it else text.length }
        return text.substring(start, end)
    }

    /**
     * 超分提示同样必须走统一出口（用户口径：超分也要用 app 的「系统提示」）。
     *
     * ⚠️ 两类提示**刻意走不同出口**，别合并：
     * - **结果 / 报错**（`showSrNotice`）→ `notifyUser`：追加一条、带 Toast 兜底；
     * - **进行中**（`showSrProgress` → `showSrRunning`）→ `AppNotice.showRunning` ——
     *   它必须与并排的「翻译中…」**共存**，而 `notifyUser(..., PROGRESS)` 走的是
     *   `showImmediate` = **替换**顶部那一条，一发就把「翻译中…」顶掉（2026-10 用户口径：
     *   「超分执行的时候也要有提示信息，而且要和翻译中一起出现」）。
     */
    @Test
    fun srNoticesGoThroughTheAppNoticeOutlets() {
        val text = readerSource()
        assertTrue("showSrNotice 必须委托 notifyUser", notifyUserBody(text).isNotEmpty())
        assertTrue(
            "超分结果/报错必须走 notifyUser",
            bodyOf(text, "showSrNotice").contains("notifyUser("),
        )
        val running = bodyOf(text, "showSrRunning")
        assertTrue(
            "进行中必须走 AppNotice.showRunning（与「翻译中…」并存），不能走 notifyUser 的 PROGRESS",
            running.contains("AppNotice.showRunning("),
        )
        assertFalse(
            "进行中不许改回 PROGRESS —— 那是替换顶部一条，会把「翻译中…」顶掉",
            running.contains("AppNotice.Style.PROGRESS"),
        )
        assertTrue(
            "进行中要用句柄精确收尾（只摘自己那条）",
            text.contains("AppNotice.clearRunning("),
        )
    }
}