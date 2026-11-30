package com.moe.starflow.mangaimport.reader

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.ImageView
import android.widget.Switch
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jaredrummler.android.colorpicker.ColorPickerView
import com.moe.starflow.R
import com.moe.starflow.utils.ReaderColorSwatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowDialog

/**
 * 连续滚动「页面分隔线」守卫（2026-11 用户需求）。
 *
 * 需求口径：**每张页图之间**加一条线，开关放在「更多」面板、自动翻页下面，线色单独可选。
 * 这里钉住四件事，缺一条都会变成"设了没效果"或"多出一条不该有的线"：
 *
 * 1. **只在页与页之间**：最后一页底部不画（否则书尾多一条悬空的线）。
 * 2. **是真实行高**：2dp 另占空间，不压在页图上（压上去会裁掉每页最下面 2dp 画面）。
 * 3. **默认关闭**：不动老用户的观感；关闭时整条线 GONE（高度 0，行高与没有这功能时一致）。
 * 4. **仅连续滚动可用**：分页/竖排下开关与颜色行一起置灰。
 */
@RunWith(RobolectricTestRunner::class)
class ReaderPageDividerTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    // ===== 纯规则：只在页与页之间 =====

    @Test
    fun `最后一页不画线`() {
        assertTrue("第 1 页下方要画", ReaderPageDivider.visibleAt(0, 3))
        assertTrue("第 2 页下方要画", ReaderPageDivider.visibleAt(1, 3))
        assertFalse("最后一页底部不画", ReaderPageDivider.visibleAt(2, 3))
    }

    @Test
    fun `单页章节与空章节都不画线`() {
        assertFalse("只有一页时没有任何页间", ReaderPageDivider.visibleAt(0, 1))
        assertFalse("空章节（页数 0）不能算出可见", ReaderPageDivider.visibleAt(0, 0))
        assertFalse("负数页号不画", ReaderPageDivider.visibleAt(-1, 3))
    }

    // ===== 持久化：默认关 + 默认 50% 中灰 =====

    @Test
    fun `默认关闭且默认色是半透明中灰`() {
        val prefs = ctx.getSharedPreferences("manga_reader_test_divider", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        assertFalse("默认必须是关", ReaderPageDivider.isEnabled(prefs))
        assertEquals(0x80808080.toInt(), ReaderPageDivider.color(prefs))

        prefs.edit()
            .putBoolean(ReaderPageDivider.KEY_ENABLED, true)
            .putInt(ReaderPageDivider.KEY_COLOR, 0xFF112233.toInt())
            .commit()
        assertTrue(ReaderPageDivider.isEnabled(prefs))
        assertEquals(0xFF112233.toInt(), ReaderPageDivider.color(prefs))
    }

    // ===== 条目布局：2dp 真实行高，默认不占位 =====

    @Test
    fun `分隔线是 2dp 真实行高且默认隐藏`() {
        val rv = RecyclerView(ctx).apply { layoutManager = LinearLayoutManager(ctx) }
        val item = android.view.LayoutInflater.from(ctx).inflate(R.layout.item_webtoon_page, rv, false)
        val divider = item.findViewById<View>(R.id.webtoon_divider)
        assertNotNull("条目布局里必须有分隔线", divider)

        val expected = (ReaderPageDivider.THICKNESS_DP * ctx.resources.displayMetrics.density).toInt()
        assertEquals("线高必须与 ReaderPageDivider.THICKNESS_DP 一致（改一处要改另一处）", expected, divider.layoutParams.height)
        assertEquals("默认不显示（GONE = 不占行高）", View.GONE, divider.visibility)
    }

    // ===== 适配器：开关 + 颜色 + 最后一页 =====

    private fun adapter(pageCount: Int = 3): WebtoonAdapter = WebtoonAdapter(
        source = ReaderPageSource(isArchive = false, localRoot = ""),
        startPage = 0,
        pageCount = pageCount,
        filter = { null },
    )

    private fun bind(adapter: WebtoonAdapter, position: Int): View {
        val rv = RecyclerView(ctx).apply { layoutManager = LinearLayoutManager(ctx) }
        rv.adapter = adapter
        val holder = adapter.createViewHolder(rv, 0)
        adapter.bindViewHolder(holder, position)
        return holder.itemView
    }

    @Test
    fun `关闭时不画线`() {
        val item = bind(adapter(), 0)
        assertEquals(View.GONE, item.findViewById<View>(R.id.webtoon_divider).visibility)
    }

    @Test
    fun `开启后除最后一页外都画线并上颜色`() {
        val a = adapter(pageCount = 3)
        a.setPageDivider(true, 0xFF112233.toInt())

        val first = bind(a, 0).findViewById<View>(R.id.webtoon_divider)
        val second = bind(a, 1).findViewById<View>(R.id.webtoon_divider)
        val last = bind(a, 2).findViewById<View>(R.id.webtoon_divider)

        assertEquals("第 1 页下方要画", View.VISIBLE, first.visibility)
        assertEquals("第 2 页下方要画", View.VISIBLE, second.visibility)
        assertEquals("最后一页底部不画", View.GONE, last.visibility)
        assertEquals(0xFF112233.toInt(), (first.background as ColorDrawable).color)
        assertEquals(0xFF112233.toInt(), (second.background as ColorDrawable).color)
    }

    /** 换色后重绑别的页也必须用新色：holder 会被复用，颜色不能只在上屏那一刻设一次。 */
    @Test
    fun `换色后新绑定的页用新颜色`() {
        val a = adapter(pageCount = 3)
        a.setPageDivider(true, 0xFF112233.toInt())
        a.setPageDivider(true, 0xFF445566.toInt())

        val divider = bind(a, 0).findViewById<View>(R.id.webtoon_divider)

        assertEquals(0xFF445566.toInt(), (divider.background as ColorDrawable).color)
    }

    /**
     * 切开关必须发**整列**的带 payload 更新。
     *
     * 只遍历已附着的子 View 会漏掉 `RecyclerView.mCachedViews` 里那 2 个刚滑出屏幕的 holder
     * —— 它们被复用时**不触发 `onBindViewHolder`**，于是紧邻视口上下的页会留着旧的分隔线状态。
     */
    @Test
    fun `切开关发带 payload 的整列更新以覆盖离屏缓存`() {
        val a = adapter(pageCount = 3)
        val seen = mutableListOf<Triple<Int, Int, Any?>>()
        a.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                seen += Triple(positionStart, itemCount, payload)
            }
        })

        a.setPageDivider(true, 0xFF112233.toInt())

        assertEquals("必须发一次整列更新", 1, seen.size)
        assertEquals(0, seen[0].first)
        assertEquals(3, seen[0].second)
        assertEquals(ReaderPageDivider.PAYLOAD, seen[0].third)
    }

    /** payload 重绑只刷分隔线：清了页图就要重新解码，切一个 2dp 开关不该付这个代价。 */
    @Test
    fun `payload 重绑只刷分隔线不动页图`() {
        val a = adapter(pageCount = 3)
        a.setPageDivider(true, 0xFF112233.toInt())
        val rv = RecyclerView(ctx).apply { layoutManager = LinearLayoutManager(ctx) }
        rv.adapter = a
        val holder = a.createViewHolder(rv, 0)
        a.bindViewHolder(holder, 0)
        val img = holder.itemView.findViewById<ImageView>(R.id.webtoon_image)
        val marker = ColorDrawable(0xFF00FF00.toInt())
        img.setImageDrawable(marker)

        a.setPageDivider(false, 0xFF112233.toInt())
        a.onBindViewHolder(holder, 0, mutableListOf<Any>(ReaderPageDivider.PAYLOAD))

        assertSame("payload 重绑不能清页图", marker, img.drawable)
        assertEquals(
            "payload 重绑必须把分隔线同步成新状态",
            View.GONE,
            holder.itemView.findViewById<View>(R.id.webtoon_divider).visibility,
        )
    }

    // ===== 面板：仅连续滚动可用 + 接线 =====

    private var dividerCalls = mutableListOf<Boolean>()
    private var colorCalls = mutableListOf<Int>()

    private fun sheet(mode: Int, pageDivider: Boolean = false, color: Int = ReaderPageDivider.DEFAULT_COLOR) =
        ReaderMenuSheet(
            ReaderMenuState(mode = mode, pageDivider = pageDivider, pageDividerColor = color),
            ReaderMenuCallbacks(
                onMode = {}, onAnimation = {}, onBackground = {}, onAutoTurn = { _, _ -> },
                onColorFilterChanged = {}, onResetColor = {}, onRotate = {}, onDownload = {}, onSettings = {},
                onPageDivider = { dividerCalls += it },
                onPageDividerColor = { colorCalls += it },
            ),
        ).apply {
            // 语言下拉要读真实 prefs，与本测试无关（同 ReaderMenuSheetTranslateTest 的处理）
            languagesList = { _, _ -> emptyList() }
        }

    private fun buildPanel(s: ReaderMenuSheet): View {
        // 必须真正 attached：onCreateView 里会读 resources（applyPanelTheme 算圆角）
        Robolectric.buildActivity(FragmentActivity::class.java).create().start().resume()
            .get().supportFragmentManager
            .beginTransaction().add(s, "under-test").commitNow()
        return s.view!!
    }

    @Test
    fun `分页模式下开关与颜色行一起置灰`() {
        val v = buildPanel(sheet(mode = 0))

        assertFalse("非连续滚动时开关不可点", v.findViewById<Switch>(R.id.sw_page_divider).isEnabled)
        assertEquals("开关行置灰", 0.4f, v.findViewById<View>(R.id.row_page_divider).alpha, 0.001f)
        assertEquals("颜色行置灰", 0.4f, v.findViewById<View>(R.id.btn_page_divider_color).alpha, 0.001f)
    }

    @Test
    fun `连续滚动模式下开关与颜色行可用`() {
        val v = buildPanel(sheet(mode = 3))

        assertTrue(v.findViewById<Switch>(R.id.sw_page_divider).isEnabled)
        assertEquals(1f, v.findViewById<View>(R.id.row_page_divider).alpha, 0.001f)
        assertEquals(1f, v.findViewById<View>(R.id.btn_page_divider_color).alpha, 0.001f)
    }

    @Test
    fun `开关初值来自宿主且点击回调一次`() {
        val v = buildPanel(sheet(mode = 3, pageDivider = false))
        val sw = v.findViewById<Switch>(R.id.sw_page_divider)
        assertFalse("初值必须回显宿主状态", sw.isChecked)
        assertTrue("打开面板不该自己回调一次", dividerCalls.isEmpty())

        sw.performClick()

        assertEquals(listOf(true), dividerCalls)
    }

    @Test
    fun `颜色行显示当前色值`() {
        val v = buildPanel(sheet(mode = 3, color = 0xFF112233.toInt()))
        assertEquals(
            "#FF112233",
            v.findViewById<TextView>(R.id.tv_page_divider_color_value).text.toString(),
        )
    }

    /** 点颜色行要真的弹出取色器（复用 utils 里那一份，不是另写一个）。 */
    @Test
    fun `点颜色行弹出取色器`() {
        val v = buildPanel(sheet(mode = 3))
        v.findViewById<View>(R.id.btn_page_divider_color).performClick()

        val dialog = ShadowDialog.getLatestDialog() as? androidx.appcompat.app.AlertDialog
        assertNotNull("点颜色行必须弹出取色器", dialog)
        val found = descendants(dialog!!.window!!.decorView).any { it is ColorPickerView }
        assertTrue("取色器里必须有 HSV 取色盘", found)
        dialog.dismiss()
    }

    /** 分页/竖排下这一行是置灰的：`performClick()` 不检查 `isEnabled`，必须自己挡一道。 */
    @Test
    fun `置灰时点颜色行不弹取色器`() {
        val v = buildPanel(sheet(mode = 0))
        // ⚠️ 面板自己就是一个 BottomSheetDialog，`getLatestDialog()` 恒非 null ——
        // 判据必须是「点完没有新弹窗」，不是「没有弹窗」
        val before = ShadowDialog.getLatestDialog()

        v.findViewById<View>(R.id.btn_page_divider_color).performClick()

        assertSame("分页模式下不该弹出取色器", before, ShadowDialog.getLatestDialog())
    }

    /** 色样必须是带棋盘格的 `ReaderColorSwatch`：默认色是半透明的，普通 View 刷纯色看不出浓淡。 */
    @Test
    fun `色样用 ReaderColorSwatch 且颜色跟随`() {
        val v = buildPanel(sheet(mode = 3, color = 0xFF112233.toInt()))

        val swatch = v.findViewById<ReaderColorSwatch>(R.id.iv_page_divider_swatch)
        assertNotNull("色样必须是 ReaderColorSwatch", swatch)
        assertEquals(0xFF112233.toInt(), swatch!!.color)
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is android.view.ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        else emptyList()
}
