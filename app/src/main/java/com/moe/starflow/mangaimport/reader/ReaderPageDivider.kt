package com.moe.starflow.mangaimport.reader

import android.content.SharedPreferences

/**
 * 连续滚动（Webtoon）里页与页之间的「页面分隔线」。
 *
 * 口径（用户 2026-11 定）：
 * - **只在连续滚动生效**；左右/右开/竖排下开关与颜色行都置灰（与「自动翻页在连续滚动下置灰」对称）。
 * - 线画在**每页图片下方**、通栏满宽，**另占 [THICKNESS_DP]dp 行高**（不压页图、不裁内容）；
 *   关闭时整条线 `GONE`，行高与现在完全一致。
 * - **只在页与页之间**：本章最后一页底部不画（否则书尾会多出一条悬空的线）。
 * - 默认**关闭**，默认色 50% 中灰 —— 白底漫画与黑底网漫页上都能看出分隔；用户可在取色器里改。
 *
 * 键与默认值都收在这里：阅读器（读）与面板（写）各写一份的话，改默认值必有一边漏掉。
 */
object ReaderPageDivider {
    const val KEY_ENABLED = "reader_page_divider"
    const val KEY_COLOR = "reader_page_divider_color"

    /** 50% 中灰：白页上呈浅灰、黑底页上呈深灰，两边都看得见。 */
    const val DEFAULT_COLOR = 0x80808080.toInt()

    /** 线高（dp）。与 `item_webtoon_page.xml` 里 `webtoon_divider` 的 `layout_height` 同一个值。 */
    const val THICKNESS_DP = 2

    /**
     * `notifyItemRangeChanged` 的 payload 标识：只刷新分隔线，**不重取页图、不重解码**。
     *
     * ⚠️ 为什么必须是 payload 而不是直接遍历已附着的子 View：`RecyclerView` 默认把 2 个刚滑出屏幕的
     * holder 留在 `mCachedViews`，小幅回滑时**直接复用、不触发 `onBindViewHolder`** —— 那 1~2 页会留着
     * 旧的分隔线显隐与旧颜色。带 payload 的通知会把已附着页按 payload 重绑，同时把缓存里的 holder 标脏，
     * 滚回来时自然重绑。
     */
    const val PAYLOAD = "reader_page_divider"

    fun isEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun color(prefs: SharedPreferences): Int = prefs.getInt(KEY_COLOR, DEFAULT_COLOR)

    /** 第 [position] 页下方是否画线：只在页与页之间，最后一页不画。 */
    fun visibleAt(position: Int, pageCount: Int): Boolean = position in 0 until (pageCount - 1)
}
