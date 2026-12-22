package com.moe.starflow.novel.reader

import com.moe.starflow.novel.translate.NovelImageVisual

/**
 * 文本选择 / 翻译高亮 / 插图聚焦与三态的唯一状态所有者。
 *
 * 以前这些 D 组字段散落在 `NovelReaderActivity` 里各改各的，换章、切模式、切三态
 * 容易漏清或漏同步；现在收口成一组带意图的方法，宿主只读写这里，再统一把
 * [Snapshot] 推给 `pageAdapter` / `scrollAdapter`。
 *
 * ⚠️ 不依赖 Android：纯 JVM 可单测。`onUnitSettled` 可能在 IO/后台线程写入
 * recent 高亮，所有读写都按锁保护；界面同步仍由调用方切主线程完成。
 */
class NovelSelectionHighlightState {

    /** 某一刻的不可变视图；集合字段都是拷贝，之后的状态变更不会改变已取出的快照。 */
    data class Snapshot(
        val selecting: Boolean,
        val selectedParas: Set<Int>,
        val activeBatch: Set<Int>,
        val failedBatch: Set<Int>,
        val recentParas: Set<Int>,
        val focusedImagePara: Int?,
        val imageVisuals: Map<Int, NovelImageVisual>,
    )

    /** 选中的段号（按选中顺序，LinkedHashSet 语义）。 */
    private val selected = linkedSetOf<Int>()
    private var selecting = false
    private var active: Set<Int> = emptySet()
    private var failed: Set<Int> = emptySet()
    private var recent: Set<Int> = emptySet()
    private var focused: Int? = null
    private val visuals = HashMap<Int, NovelImageVisual>()

    @get:Synchronized
    val isSelecting: Boolean
        get() = selecting

    @get:Synchronized
    val selectedParas: Set<Int>
        get() = selected.toSet()

    @get:Synchronized
    val selectedCount: Int
        get() = selected.size

    @get:Synchronized
    val activeBatch: Set<Int>
        get() = active

    @get:Synchronized
    val failedBatch: Set<Int>
        get() = failed

    @get:Synchronized
    val recentParas: Set<Int>
        get() = recent

    @get:Synchronized
    val focusedImagePara: Int?
        get() = focused

    @get:Synchronized
    val imageVisuals: Map<Int, NovelImageVisual>
        get() = visuals.toMap()

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(
        selecting = selecting,
        selectedParas = selected.toSet(),
        activeBatch = active,
        failedBatch = failed,
        recentParas = recent,
        focusedImagePara = focused,
        imageVisuals = visuals.toMap(),
    )

    // ===== 选择模式（长按多选）=====

    /** 长按进入选择模式：先清掉旧选择集；限时提示由调用方负责。 */
    @Synchronized
    fun beginSelection() {
        selecting = true
        selected.clear()
    }

    /**
     * 切换某一段的选中态；未在选择模式时自动进入（清旧集合并置 selecting）。
     * 取消到一段不剩时自动退出选择模式。返回切换后是否仍处于选择模式。
     */
    @Synchronized
    fun toggleSelection(paraIndex: Int): Boolean {
        if (!selecting) {
            selecting = true
            selected.clear()
        }
        if (!selected.add(paraIndex)) selected.remove(paraIndex)
        if (selected.isEmpty()) selecting = false
        return selecting
    }

    /** 退出选择模式并清空选择集；返回是否真的发生了变化（幂等）。 */
    @Synchronized
    fun clearSelection(): Boolean {
        if (!selecting && selected.isEmpty()) return false
        selecting = false
        selected.clear()
        return true
    }

    // ===== 正文高亮（在飞 / 失败 / 刚翻完）=====

    /** 正在翻译 / 刚翻完的段（琥珀高亮）；返回集合是否变化。 */
    @Synchronized
    fun setActiveBatch(paras: Set<Int>): Boolean {
        val next = paras.toSet()
        if (next == active) return false
        active = next
        return true
    }

    @Synchronized
    fun clearActiveBatch(): Boolean = setActiveBatch(emptySet())

    /** 翻失败的段（淡红高亮）；返回集合是否变化。 */
    @Synchronized
    fun setFailedBatch(paras: Set<Int>): Boolean {
        val next = paras.toSet()
        if (next == failed) return false
        failed = next
        return true
    }

    @Synchronized
    fun clearFailedBatch(): Boolean = setFailedBatch(emptySet())

    /** 上一次刚翻完的段（淡绿高亮）；只保留最后一次，返回集合是否变化。 */
    @Synchronized
    fun setRecentParas(paras: Set<Int>): Boolean {
        val next = paras.toSet()
        if (next == recent) return false
        recent = next
        return true
    }

    @Synchronized
    fun removeRecentPara(paraIndex: Int): Boolean {
        if (paraIndex !in recent) return false
        recent = recent - paraIndex
        return true
    }

    @Synchronized
    fun removeRecentParas(paras: Set<Int>): Boolean {
        if (paras.isEmpty()) return false
        val next = recent - paras
        if (next == recent) return false
        recent = next
        return true
    }

    @Synchronized
    fun clearRecent(): Boolean {
        if (recent.isEmpty()) return false
        recent = emptySet()
        return true
    }

    // ===== 插图聚焦 / 三态显示 =====

    @Synchronized
    fun setFocusedImage(paraIndex: Int) {
        focused = paraIndex
    }

    /** 退出插图编辑模式；返回是否存在过聚焦焦点。 */
    @Synchronized
    fun clearFocusedImage(): Boolean {
        if (focused == null) return false
        focused = null
        return true
    }

    /** 设置某张图的显示态（三态）；表里没有的段按 [NovelImageVisual.TRANSLATED] 渲染。 */
    @Synchronized
    fun setImageVisual(paraIndex: Int, visual: NovelImageVisual) {
        visuals[paraIndex] = visual
    }

    @Synchronized
    fun removeImageVisual(paraIndex: Int): Boolean =
        visuals.remove(paraIndex) != null

    @Synchronized
    fun visualOf(paraIndex: Int): NovelImageVisual =
        visuals[paraIndex] ?: NovelImageVisual.TRANSLATED

    /**
     * 换章/重读编者译文后只保留仍存在的图片段显示态（保持会话级内存态语义）；
     * 返回是否有条目被移除。
     */
    @Synchronized
    fun retainImageVisuals(keys: Set<Int>): Boolean =
        visuals.keys.retainAll(keys)

    /** 跨章切换时整表清空插图显示态，避免同段号把上一章的三态带到新章；返回是否清掉了内容。 */
    @Synchronized
    fun clearImageVisuals(): Boolean {
        if (visuals.isEmpty()) return false
        visuals.clear()
        return true
    }
}
