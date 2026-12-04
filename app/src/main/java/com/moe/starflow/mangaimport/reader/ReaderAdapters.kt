package com.moe.starflow.mangaimport.reader

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import com.moe.starflow.R
import com.moe.starflow.databinding.ItemMangaReaderPageBinding
import com.moe.starflow.databinding.ItemWebtoonPageBinding
import com.moe.starflow.ui.viewer.ZoomableImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 页适配器公共回调/滤镜来源。 */
private class Shared(val source: ReaderPageSource) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var filter: () -> ReaderColorFilter? = { null }
    var onInteraction: () -> Unit = {}
    var onTap: (Float, Float) -> Unit = { _, _ -> }
    @Volatile
    var visibleImage: com.moe.starflow.ui.viewer.ZoomableImageView? = null
    /** 当前阅读页（由阅读器注入）。只有绑定到这一页时才更新 [visibleImage]，见 loadTo。 */
    var currentPage: () -> Int = { 0 }
    /** 页图提供者：返回该页「应显示」的图（译文/原文渲染图）或 null（显示原图）。由阅读器注入。
     *  ⚠️ 必须在 IO 线程安全、可同步返回（内部是 LruCache.get）。重绑/复用页时优先用它，防止把译图覆盖回原图。 */
    @Volatile
    var pageImage: ((Int) -> Bitmap?)? = null
}

private fun bindImageCommon(img: ZoomableImageView, shared: Shared, page: Int, isCurrent: () -> Boolean) {
    if (img.onInteraction == null) img.onInteraction = shared.onInteraction
    if (img.onSingleTapConfirmed == null) img.onSingleTapConfirmed = shared.onTap
    // ⚠️ 阅读器把屏幕划分成翻页区/显隐区/菜单区，这些操作与图片缩放互不冲突：
    // 放大的页面上点中间必须仍能显隐 UI、点左右仍能翻页。默认的门控（放大即不派发单击）
    // 会让用户放大后"什么都点不动"，必须双击缩回原尺寸才恢复。
    img.dispatchTapWhenZoomed = true
    loadTo(img, shared, page, isCurrent)
}

/**
 * 页面 item 复用/绑定前清除上轮 page transformer 残留的 transform（alpha/缩放/旋转/位移）。
 * ViewPager2 复用池不会自动复位这几项：手动翻页滑走的页带着旧动画状态进池，
 * 换动画方式后重新绑定时会带着残留上屏 → 堆叠/黑屏。必须在每次绑定开始时清零。
 */
private fun resetItemTransform(root: View) {
    root.alpha = 1f
    root.translationX = 0f
    root.translationY = 0f
    root.scaleX = 1f
    root.scaleY = 1f
    root.rotationX = 0f
    root.rotationY = 0f
    root.rotation = 0f
    root.pivotX = root.width / 2f
    root.pivotY = root.height / 2f
    root.translationZ = 0f
    (root as? CurlPageView)?.clearFold()
}

/** 在一个 ZoomableImageView 上：上滤镜、异步载全图。shared.visibleImage 供实时预览。
 *  绑定新页时若复用池残留别页图 → 立即清掉，杜绝滑动翻页时「旧页颜色/内容闪一瞬」；
 *  同页重绑（applyPageVisual 的 notifyItemChanged）保留既有图，避免当前页空一帧（对齐 Webtoon 绑定即清）。 */
private fun loadTo(
    img: ZoomableImageView,
    shared: Shared,
    page: Int,
    isCurrent: () -> Boolean
) {
    img.colorFilter = shared.filter()?.toColorFilter()
    // ⚠️ 只有绑定「当前页」时才能记 visibleImage：offscreenPageLimit=1 会顺手绑定邻页，
    // 无条件赋值会让调色面板的实时预览落到邻页的 ImageView 上 —— 拖亮度/对比度时
    // 用户盯着的那页毫无反应，换个页面回来才生效。
    if (page == shared.currentPage()) shared.visibleImage = img
    val slot = page
    if ((img.tag as? Int) != slot) {
        img.tag = slot
        img.setImageBitmap(null)
    }
    shared.scope.launch {
        val bmp = withContext(Dispatchers.IO) {
            if (!shared.source.pageAvailable(slot)) null else shared.pageImage?.invoke(slot) ?: shared.source.loadFull(slot)
        }
        if (isCurrent()) {
            val error = (img.parent as? View)?.findViewById<android.widget.TextView>(R.id.source_page_error)
            if (bmp != null) { img.setImageBitmap(bmp); error?.visibility = View.GONE }
            else {
                img.setImageBitmap(null)
                error?.apply {
                    visibility = View.VISIBLE
                    val pageNum = com.moe.starflow.mangaimport.data.chapterPageNumber(shared.source.chapters, slot)
                    text = context.getString(R.string.manga_source_page_placeholder, pageNum, shared.source.pageError(slot).orEmpty())
                }
            }
        }
    }
}

/** 分页适配器（单页，横/竖共用）。 */
class ReaderPageAdapter(
    private val source: ReaderPageSource,
    filter: () -> ReaderColorFilter?,
    onInteraction: () -> Unit,
    onTap: (Float, Float) -> Unit,
    /** 当前阅读页提供者：实时滤镜只作用在它对应的 ImageView 上（邻页会被预绑定） */
    currentPage: () -> Int = { 0 }
) : RecyclerView.Adapter<ReaderPageAdapter.VH>() {

    private val shared = Shared(source).apply {
        this.filter = filter
        this.onInteraction = onInteraction
        this.onTap = onTap
        this.currentPage = currentPage
    }

    val visibleImage: ZoomableImageView?
        get() = shared.visibleImage

    /** 注入页图提供者（译文/原文渲染图，null=原图）。 */
    fun setPageImageProvider(provider: (Int) -> Bitmap?) {
        shared.pageImage = provider
    }

    /** 实时预览：直接给当前可见页上滤镜。 */
    fun applyLiveColor(f: ReaderColorFilter?) {
        shared.visibleImage?.colorFilter = f?.toColorFilter()
    }

    class VH(val binding: ItemMangaReaderPageBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemMangaReaderPageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = source.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        resetItemTransform(holder.itemView)
        // 记页面索引：供高级/仿真动画按索引判定（与左右/上下物理方向无关 → RTL/竖排通用）
        holder.itemView.tag = position
        holder.binding.sourcePageError.apply {
            visibility = if (source.pageAvailable(position)) View.GONE else View.VISIBLE
            val pageNum = com.moe.starflow.mangaimport.data.chapterPageNumber(source.chapters, position)
            text = context.getString(R.string.manga_source_page_placeholder, pageNum, source.pageError(position).orEmpty())
        }
        bindImageCommon(holder.binding.zoomableImage, shared, position) {
            holder.adapterPosition == position
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        shared.scope.cancel()
        super.onDetachedFromRecyclerView(recyclerView)
    }
}

/** Webtoon 连续滚动适配器（竖列表，懒加载，图片按宽度铺满；仅承载当前章页范围，切章需显式切换）。 */
class WebtoonAdapter(
    private val source: ReaderPageSource,
    startPage: Int = 0,
    pageCount: Int = source.size,
    filter: () -> ReaderColorFilter?
) : RecyclerView.Adapter<WebtoonAdapter.VH>() {

    var startPage: Int = startPage.coerceAtLeast(0)
        private set

    var pageCount: Int = pageCount.coerceAtLeast(0)
        private set

    private val shared = Shared(source).apply { this.filter = filter }

    /** 页间分隔线（「更多」面板的「页面分隔线」；仅连续滚动有这一项）。 */
    private var dividerEnabled = false
    private var dividerColor = ReaderPageDivider.DEFAULT_COLOR

    class VH(val binding: ItemWebtoonPageBinding) : RecyclerView.ViewHolder(binding.root) {
        /** 本次绑定的取图任务。重绑前必须取消，见 [onBindViewHolder]。 */
        var loadJob: Job? = null

        /** 当前 holder 正在显示哪一页（**全书页号**，-1 = 还没绑过）。切章后 position=0 也不能复用旧章图像。 */
        var boundPage = -1
    }

    /** 切换当前章显示范围（全书起始页号与页数）。仅范围变化时整体重绑。 */
    fun setPageRange(start: Int, count: Int) {
        val nextStart = start.coerceAtLeast(0)
        val nextCount = count.coerceAtLeast(0)
        if (nextStart == startPage && nextCount == pageCount) return
        startPage = nextStart
        pageCount = nextCount
        notifyDataSetChanged()
    }

    /** 适配器局部下标 → 全书页号。 */
    fun globalPage(adapterPosition: Int): Int = startPage + adapterPosition

    /** 全书页号 → 适配器局部下标（不在当前章内返回 [RecyclerView.NO_POSITION]）。 */
    fun localPosition(globalPage: Int): Int =
        (globalPage - startPage).takeIf { it in 0 until pageCount } ?: RecyclerView.NO_POSITION

    /** 全书页号是否落在当前章适配器范围内。 */
    fun containsGlobalPage(globalPage: Int): Boolean = globalPage in startPage until (startPage + pageCount)

    /**
     * 注入「页图提供者」：已翻译页返回**已经渲染好的译图**（无则 null → 回落未缩放原图）。
     *
     * ⚠️ Webtoon 原本直连 `source.loadWebtoon`，绕过了译图层 —— 即使该页已翻译也永远显示原图。
     * 提供者只读缓存、不做渲染；渲染由 `ReaderTranslationController.prewarmWebtoon` 在后台
     * 按当前位置上下几页限范围预热。
     */
    fun setPageImageProvider(provider: (Int) -> Bitmap?) {
        shared.pageImage = provider
    }

    /**
     * 设置页间分隔线（开关 + 颜色）。
     *
     * ⚠️ 走**带 payload 的 range change**，不能只遍历已附着的子 View：`RecyclerView` 默认把 2 个刚滑出
     * 屏幕的 holder 留在 `mCachedViews`，小幅回滑时直接复用、**不触发 `onBindViewHolder`** → 那 1~2 页
     * 会留着旧的分隔线状态/旧颜色。带 payload 的通知把已附着页按 payload 重绑（见 3 参
     * [onBindViewHolder]），同时把缓存 holder 标脏，滚回来时自然重绑 —— 页图不重取、不重解码。
     */
    fun setPageDivider(enabled: Boolean, color: Int) {
        if (dividerEnabled == enabled && dividerColor == color) return
        dividerEnabled = enabled
        dividerColor = color
        if (itemCount == 0) return
        notifyItemRangeChanged(0, itemCount, ReaderPageDivider.PAYLOAD)
    }

    /**
     * 按页号决定这一页底部是否画线：**只在页与页之间**（本章最后一页不画，见 [ReaderPageDivider.visibleAt]）。
     *
     * ⚠️ 颜色必须每页都灌一次：holder 会被复用去显示别页，只在上屏那一刻设一次的话，
     * 改完颜色滚动一下就会出现"一半新色一半旧色"。
     */
    private fun bindDivider(item: View, position: Int) {
        val divider = item.findViewById<View>(R.id.webtoon_divider) ?: return
        val visible = dividerEnabled && ReaderPageDivider.visibleAt(position, pageCount)
        divider.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) divider.setBackgroundColor(dividerColor)
    }

    /**
     * 带 payload 的重绑：只改分隔线，**不清页图、不重取图**。
     *
     * ⚠️ 少了这个短路，`notifyItemRangeChanged` 会让每一页重新 `loadJob`（慢速解码 + 闪一下），
     * 而切换一个 2dp 的开关根本不该付这个代价。
     */
    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(ReaderPageDivider.PAYLOAD)) {
            bindDivider(holder.itemView, position)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemWebtoonPageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = pageCount

    override fun onBindViewHolder(holder: VH, position: Int) {
        val page = globalPage(position)
        val img = holder.binding.webtoonImage
        val loading = holder.binding.webtoonLoading
        holder.binding.sourcePageError.visibility = View.GONE
        // 分隔线在**任何**分支之前定下来：缺页占位行同样要有页间距（否则断页处会贴在一起）
        bindDivider(holder.itemView, position)
        if (!source.pageAvailable(page)) {
            holder.loadJob?.cancel()
            holder.boundPage = page
            img.setImageDrawable(null)
            img.layoutParams = img.layoutParams.apply { height = (240 * img.resources.displayMetrics.density).toInt() }
            loading.visibility = View.GONE
            holder.binding.sourcePageError.apply {
                visibility = View.VISIBLE
                val pageNum = com.moe.starflow.mangaimport.data.chapterPageNumber(source.chapters, page)
                text = context.getString(R.string.manga_source_page_placeholder, pageNum, source.pageError(page).orEmpty())
            }
            return
        }
        // 按实际/列表宽度精确缩放解码（大漫画防卡死）。
        // ⚠️ 优先用**列表宽度**而不是 `img.width`：整列缩放提交后的那次重绑里，item 还是按旧宽度
        //    测量的（新宽度要等这一轮布局才生效），读 `img.width` 会按旧宽度解码 → 又被拉伸变糊。
        // ⚠️ 列表宽度会随「连续滚动整列缩放」变化 —— 这里必须每次绑定重算，不能缓存。
        val targetW = (attachedList?.width?.takeIf { it > 0 }
            ?: img.width.takeIf { it > 0 }
            ?: holder.itemView.context.resources.displayMetrics.widthPixels).coerceAtLeast(1)

        // ⚠️ 必须先把行高按【页图原始宽高比】钉死，再清图/加载。
        // ImageView 是 wrap_content + adjustViewBounds：`setImageDrawable(null)` 会让行高塌成 0，
        // 图片到达后再撑开 → 列表连锁重排，用户看到的就是「页面一直跳、旧图清不掉、新图不进来」。
        // 原图与译图的宽高比一致（译图渲在按屏宽缩放出来的原图上），所以钉一次就够、永久有效。
        val ow = source.originalWidth(page)
        val oh = source.originalHeight(page)
        val pinned = if (ow > 0 && oh > 0) {
            (targetW.toLong() * oh / ow).toInt().coerceIn(1, MAX_WEBTOON_ITEM_HEIGHT)
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        val lp = img.layoutParams
        if (lp.height != pinned) {
            lp.height = pinned
            img.layoutParams = lp
        }

        img.colorFilter = shared.filter()?.toColorFilter()
        // **同一个 holder 重新绑定同一页**（切显示态 / 预热刷新）→ 保留当前图，等新图到了原地替换：
        // 既不闪一帧空白，也不让列表跳动。只有 holder 被复用去显示**别的页**（或切到另一章同序号）时才清图 + 转圈。
        // ⚠️ 别改回无条件 `setImageDrawable(null)`：每次重绑都会闪白。
        if (holder.boundPage != page) {
            holder.boundPage = page
            img.setImageDrawable(null)
            loading.visibility = View.VISIBLE
        }
        // ⚠️ 重绑前先取消上一次取图。切换「原图 ↔ 译文」时本页会被连续重绑两次：
        // 第一次（provider 未命中）去慢速解码原图，第二次（缓存已热）秒回译图；
        // 不取消的话慢的那次最后落地，把译图覆盖回原图 —— 用户看到的就是"点了没反应/
        // 状态自己弹回去"。同理，切到原图时在途的译图取回后也会盖住新绑定的原图。
        holder.loadJob?.cancel()
        holder.loadJob = shared.scope.launch {
            val dimensions = withContext(Dispatchers.IO) { source.originalWidth(page) to source.originalHeight(page) }
            if (!isActive || holder.adapterPosition != position || globalPage(position) != page) return@launch
            if (dimensions.first > 0 && dimensions.second > 0) {
                img.layoutParams = img.layoutParams.apply {
                    height = (targetW.toLong() * dimensions.second / dimensions.first).toInt().coerceIn(1, MAX_WEBTOON_ITEM_HEIGHT)
                }
            }
            // 已翻译页优先用渲染好的译图；否则回落到按宽度降采样的原图
            val bmp = runCatching {
                withContext(Dispatchers.IO) {
                    if (!shared.source.pageAvailable(page)) null else shared.pageImage?.invoke(page) ?: shared.source.loadWebtoon(page, targetW)
                }
            }.getOrNull()
            if (!isActive) return@launch
            // 校验 holder 仍绑定同一局部 position 与全书页号，避免复用/切章后旧协程残留旧页图
            if (holder.adapterPosition == position && globalPage(position) == page) {
                if (bmp != null) img.setImageBitmap(bmp)
                else {
                    img.setImageDrawable(null)
                    img.layoutParams = img.layoutParams.apply { height = (240 * img.resources.displayMetrics.density).toInt() }
                    holder.binding.sourcePageError.apply {
                        visibility = View.VISIBLE
                        val pageNum = com.moe.starflow.mangaimport.data.chapterPageNumber(source.chapters, page)
                        text = context.getString(R.string.manga_source_page_placeholder, pageNum, source.pageError(page).orEmpty())
                    }
                }
                loading.visibility = View.GONE
            }
        }
    }

    /** 本适配器当前附着的列表（给已上屏页上实时滤镜用；Webtoon 同屏可能有好几页）。 */
    private var attachedList: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedList = recyclerView
    }

    /**
     * 整列缩放**预览**用：把当前已上屏页的行高按 [targetWidth] 重算（只改 layoutParams）。
     *
     * ⚠️ 为什么需要：行高是在 `onBindViewHolder` 里按「绑定那一刻的列宽」钉死的；捏合缩放不重绑，
     *    行高就会滞后于列宽 → 图片按旧高度 `fitCenter`，上下露出背景（用户看到的"黑边/黑屏"）。
     *    这里只重算行高，不动 bitmap、也不触发解码；松手后由 `notifyItemRangeChanged` 正式重绑。
     */
    fun repinItemHeights(targetWidth: Int) {
        val list = attachedList ?: return
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i) ?: continue
            val position = list.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION) continue
            val img = child.findViewById<ImageView>(R.id.webtoon_image) ?: continue
            val page = globalPage(position)
            val ow = source.originalWidth(page)
            val oh = source.originalHeight(page)
            if (ow <= 0 || oh <= 0) continue
            val height = (targetWidth.toLong() * oh / ow).toInt().coerceIn(1, MAX_WEBTOON_ITEM_HEIGHT)
            val lp = img.layoutParams
            if (lp.height != height) {
                lp.height = height
                img.layoutParams = lp
            }
        }
    }

    /**
     * 实时预览：给**当前已上屏**的所有页上滤镜。
     *
     * ⚠️ 必须存在：Webtoon 的滤镜只在 `onBindViewHolder` 里上（`img.colorFilter = shared.filter()`），
     * 拖亮度/对比度或点「重置」时不会重绑 → 「连续滑动」模式下整个调色面板看起来毫无反应，
     * 得滚动一下（把页绑一遍）才生效。分页模式靠 `ReaderPageAdapter.applyLiveColor` 解决过同一个问题，
     * Webtoon 一直漏着。
     *
     * ⚠️ 类型必须是 `ImageView`：`item_webtoon_page.xml` 的 `webtoon_image` 就是普通 ImageView
     * （只有**分页**的 `item_manga_reader_page` 才是 ZoomableImageView）。写成 ZoomableImageView 会在
     * 第一次拖滑块时 ClassCastException 崩掉整个阅读器。
     */
    fun applyLiveColor(f: ReaderColorFilter?) {
        val c = f?.toColorFilter()
        val list = attachedList ?: return
        for (i in 0 until list.childCount) {
            list.getChildAt(i)?.findViewById<ImageView>(R.id.webtoon_image)?.colorFilter = c
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        attachedList = null
        shared.scope.cancel()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    private companion object {
        /** 单页最大行高：防宽高比读错（或异常页）时把行高算成天文数字撑爆列表。 */
        const val MAX_WEBTOON_ITEM_HEIGHT = 20_000
    }
}