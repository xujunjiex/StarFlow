package com.moe.starflow.novel.reader

import com.moe.starflow.novel.translate.NovelImageVisual
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `NovelSelectionHighlightState` 是阅读器选择/高亮/插图态的唯一所有者。
 *
 * 和 Robolectric 无关：验证意图方法（进入/切换/退出、高亮更新、换章/切模式清理、
 * 插图聚焦与 `retainImageVisuals`）以及不可变快照语义。
 */
class NovelSelectionHighlightStateTest {

    @Test
    fun `选择进入切换退出与空集自动退出`() {
        val state = NovelSelectionHighlightState()
        assertFalse(state.isSelecting)
        assertTrue(state.selectedParas.isEmpty())

        state.beginSelection()
        assertTrue(state.isSelecting)
        assertTrue(state.toggleSelection(4))
        assertTrue(state.toggleSelection(2))
        assertEquals(listOf(4, 2), state.selectedParas.toList())
        assertEquals(2, state.selectedCount)

        // 再点一次取消该段；仍有其他段时保持选择模式
        state.toggleSelection(4)
        assertEquals(setOf(2), state.selectedParas)
        assertTrue(state.isSelecting)

        // 取消到一段不剩 → 自动退出选择模式
        assertFalse(state.toggleSelection(2))
        assertFalse(state.isSelecting)
        assertTrue(state.selectedParas.isEmpty())

        // 清空真正的选择集并返回是否发生变化
        assertTrue(state.toggleSelection(7))
        assertTrue(state.isSelecting)
        assertTrue(state.clearSelection())
        assertFalse(state.isSelecting)
        assertTrue(state.selectedParas.isEmpty())
        assertFalse(state.clearSelection())
    }

    @Test
    fun `高亮集合更新与幂等`() {
        val state = NovelSelectionHighlightState()
        assertTrue(state.setActiveBatch(setOf(1, 2)))
        assertFalse(state.setActiveBatch(setOf(1, 2)))
        assertEquals(setOf(1, 2), state.activeBatch)

        assertTrue(state.setFailedBatch(setOf(3)))
        assertFalse(state.setFailedBatch(setOf(3)))
        assertEquals(setOf(3), state.failedBatch)

        assertTrue(state.setRecentParas(setOf(4, 5)))
        assertFalse(state.setRecentParas(setOf(4, 5)))
        assertEquals(setOf(4, 5), state.recentParas)

        assertTrue(state.removeRecentPara(4))
        assertFalse(state.removeRecentPara(4))
        assertEquals(setOf(5), state.recentParas)

        assertTrue(state.removeRecentParas(setOf(5, 9)))
        assertFalse(state.removeRecentParas(setOf(1)))
        assertTrue(state.recentParas.isEmpty())

        assertTrue(state.setRecentParas(setOf(6)))
        assertTrue(state.clearRecent())
        assertFalse(state.clearRecent())

        assertTrue(state.clearActiveBatch())
        assertFalse(state.clearActiveBatch())
        assertTrue(state.clearFailedBatch())
        assertFalse(state.clearFailedBatch())
    }

    @Test
    fun `切阅读模式只退出选择集而不清高亮或插图态`() {
        val state = NovelSelectionHighlightState()
        state.toggleSelection(1)
        state.setActiveBatch(setOf(2))
        state.setFailedBatch(setOf(3))
        state.setRecentParas(setOf(4))
        state.setFocusedImage(5)
        state.setImageVisual(5, NovelImageVisual.ORIGINAL)

        assertTrue(state.clearSelection())
        assertFalse(state.isSelecting)
        assertTrue(state.selectedParas.isEmpty())
        assertEquals(setOf(2), state.activeBatch)
        assertEquals(setOf(3), state.failedBatch)
        assertEquals(setOf(4), state.recentParas)
        assertEquals(5, state.focusedImagePara)
        assertEquals(NovelImageVisual.ORIGINAL, state.visualOf(5))
    }

    @Test
    fun `换章清理高亮聚焦并按新章图片集合保留显示态`() {
        val state = NovelSelectionHighlightState()
        state.toggleSelection(1)
        state.setActiveBatch(setOf(2))
        state.setFailedBatch(setOf(3))
        state.setRecentParas(setOf(4))
        state.setFocusedImage(5)
        state.setImageVisual(5, NovelImageVisual.ORIGINAL)
        state.setImageVisual(6, NovelImageVisual.PLAIN)

        assertTrue(state.clearSelection())
        assertTrue(state.clearActiveBatch())
        assertTrue(state.clearFailedBatch())
        assertTrue(state.clearRecent())
        assertTrue(state.clearFocusedImage())
        assertNull(state.focusedImagePara)
        assertTrue(state.activeBatch.isEmpty())
        assertTrue(state.failedBatch.isEmpty())
        assertTrue(state.recentParas.isEmpty())

        // 新章只有 6 号图：5 号的显示态丢弃、6 号保留（同章重排使用 retainImageVisuals）
        assertTrue(state.retainImageVisuals(setOf(6)))
        assertEquals(mapOf(6 to NovelImageVisual.PLAIN), state.imageVisuals)
        assertFalse(state.retainImageVisuals(setOf(6)))
        assertTrue(state.retainImageVisuals(emptySet()))
        assertTrue(state.imageVisuals.isEmpty())
    }

    @Test
    fun `clearImageVisuals 在跨章时整表清空防止同段号串章`() {
        val state = NovelSelectionHighlightState()
        state.setImageVisual(2, NovelImageVisual.ORIGINAL)
        state.setImageVisual(6, NovelImageVisual.PLAIN)

        assertTrue(state.clearImageVisuals())
        assertTrue(state.imageVisuals.isEmpty())
        assertEquals(NovelImageVisual.TRANSLATED, state.visualOf(2))
        assertFalse(state.clearImageVisuals())
    }

    @Test
    fun `插图聚焦与三态默认值和移除语义`() {
        val state = NovelSelectionHighlightState()
        assertNull(state.focusedImagePara)
        assertFalse(state.clearFocusedImage())

        state.setFocusedImage(3)
        assertEquals(3, state.focusedImagePara)
        assertTrue(state.clearFocusedImage())
        assertNull(state.focusedImagePara)

        assertEquals(NovelImageVisual.TRANSLATED, state.visualOf(1))
        state.setImageVisual(1, NovelImageVisual.ORIGINAL)
        assertEquals(NovelImageVisual.ORIGINAL, state.visualOf(1))
        assertEquals(mapOf(1 to NovelImageVisual.ORIGINAL), state.imageVisuals)

        assertTrue(state.removeImageVisual(1))
        assertFalse(state.removeImageVisual(1))
        assertEquals(NovelImageVisual.TRANSLATED, state.visualOf(1))
    }

    @Test
    fun `不可变快照不随后续变更漂移`() {
        val state = NovelSelectionHighlightState()
        state.toggleSelection(1)
        state.setActiveBatch(setOf(2))
        state.setFailedBatch(setOf(3))
        state.setRecentParas(setOf(4))
        state.setFocusedImage(5)
        state.setImageVisual(5, NovelImageVisual.ORIGINAL)

        val snapshot = state.snapshot()
        state.toggleSelection(6)
        state.setActiveBatch(emptySet())
        state.setFailedBatch(emptySet())
        state.setRecentParas(emptySet())
        state.clearFocusedImage()
        state.setImageVisual(5, NovelImageVisual.PLAIN)

        assertTrue(snapshot.selecting)
        assertEquals(setOf(1), snapshot.selectedParas)
        assertEquals(setOf(2), snapshot.activeBatch)
        assertEquals(setOf(3), snapshot.failedBatch)
        assertEquals(setOf(4), snapshot.recentParas)
        assertEquals(5, snapshot.focusedImagePara)
        assertEquals(mapOf(5 to NovelImageVisual.ORIGINAL), snapshot.imageVisuals)
    }
}
