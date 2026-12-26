package com.moe.starflow.manga

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.view.Display
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.widget.ImageView
import com.moe.starflow.manga.config.MangaModeConfig
import com.moe.starflow.translate.screenshot.OverlayWindow
import com.moe.starflow.translate.screenshot.ScreenshotMapping
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.DisplaySize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * 复现并守护「关闭原文擦除后截屏识别闪退」的真实根因，并锁定结果覆盖层的所有权契约。
 *
 * Android `windowManager.addView()` 会同步登记到 `WindowManagerGlobal.mViews`（二次 addView 直接抛
 * `IllegalStateException: has already been added`），但 `View.isAttachedToWindow` 直到下一次
 * Choreographer 遍历才会变 true。
 *
 * 关闭原文擦除后，首帧流式预览与紧随其后的批次渲染间隔仅几十毫秒，第二次 `showResultOverlay`
 * 会在 `isAttachedToWindow == false` 时到达：
 * - 修复前：快路径漏判 → 走 `dismissResultOverlay`（因 `isAttachedToWindow == false` 跳过 `removeView`
 *   却把显示状态置 false）→ 再次 `addView` 直接抛 `IllegalStateException` 崩溃。
 * - 修复后：同一帧/几何命中原地换图，不同几何或关闭时也会真正调用 `removeView`。
 *
 * 4C-2 起这些状态由 [MangaOverlayWindowController] 单点持有，测试直接面向控制器，
 * 不再反射读写 `MangaFloatingService` 的私有字段。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MangaFloatingOverlayLifecycleTest {

    private lateinit var controller: MangaOverlayWindowController
    private lateinit var wm: StrictPreAttachWindowManager
    private lateinit var host: FakeHost

    private class FakeHost(
        private val app: Context,
        private val windowManager: StrictPreAttachWindowManager,
    ) : MangaOverlayWindowController.Host {
        var mapping: ScreenshotMapping? = null
        var geometryInvalidated = false
        var cancelled = false

        override val overlayContext: Context get() = app
        override val overlayWindowManager: WindowManager get() = windowManager
        override val overlayScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        override val overlayPrefs: CustomPreference = CustomPreference.getInstance(app)
        override fun overlayConfig(): MangaModeConfig = MangaModeConfig()
        override fun overlayMapping(): ScreenshotMapping? = mapping
        override fun isTranslationRunning(): Boolean = false
        override fun isTranslationCancelled(): Boolean = cancelled
        override fun isAutoTranslateActive(): Boolean = false
        override fun dp(value: Int): Int = value
        override fun screenSize(): android.util.Size = android.util.Size(1080, 2340)
        override fun hasCropSelection(): Boolean = false
        override fun bringBallToFront() = Unit
        override fun onDisplayGeometryInvalid() {
            geometryInvalidated = true
        }

        override fun dismissDebugBoundary() = Unit
        override fun dismissDebugPanel() = Unit
        override fun onStopTranslationDialog() = Unit
        override fun retranslateCurrentPage() = Unit
        override fun requestForceRefresh() = Unit
        override fun dismissProgress() = Unit
        override fun showImmediateStatus(text: String) = Unit
        override fun onResultClosed() = Unit
        override fun onCacheOverlayClosed() = Unit
    }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        wm = StrictPreAttachWindowManager(displayWidth = 1080, displayHeight = 2340)

        // 让 DisplaySize.geometry(context) 在测试中稳定返回与 fake WindowManager 一致的屏幕尺寸
        val displayCtx = object : android.content.ContextWrapper(app) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.WINDOW_SERVICE) wm else super.getSystemService(name)
        }
        ReflectionHelpers.setStaticField(OverlayWindow::class.java, "displayContext", displayCtx)

        host = FakeHost(displayCtx, wm)
        controller = MangaOverlayWindowController(host)
    }

    @After
    fun tearDown() {
        controller.release()
        ReflectionHelpers.setStaticField(OverlayWindow::class.java, "displayContext", null)
    }

    @Test
    fun rapidShowResultOverlayBeforeAttach_updatesInPlaceWithoutDuplicateAddView() {
        val display = DisplaySize.geometry(host.overlayContext)
        host.mapping = ScreenshotMapping(display, 0, 0, display.width, display.height)

        val bmp1 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)
        val bmp2 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)
        val bmp3 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)

        // 模拟流式首帧：addView 后 View.isAttachedToWindow 仍为 false（未经历首帧 Choreographer 遍历）
        assertTrue(controller.showResultOverlay(bmp1, fromCache = false, showCopyButton = false))
        assertFalse(
            "模拟真实 Android：addView 后首帧遍历前 isAttachedToWindow 仍为 false",
            controller.resultOverlayView.isAttachedToWindow,
        )
        assertTrue("显式登记状态必须在首帧前即为 true", controller.isResultOverlayAdded)
        assertEquals(1, wm.addCountFor(controller.resultOverlayView))
        assertEquals(0, wm.removeCountFor(controller.resultOverlayView))
        assertTrue("流式中间态不显示复制按钮", controller.copyButtonsContainer == null)

        // 模拟关闭原文擦除后约 80ms 到达的批次渲染：必须原地换图，绝不重复 addView 抛 IllegalStateException
        assertTrue(controller.showResultOverlay(bmp2, fromCache = false, showCopyButton = false))
        assertEquals(1, wm.addCountFor(controller.resultOverlayView))
        assertEquals(0, wm.removeCountFor(controller.resultOverlayView))
        assertSame(bmp2, (controller.resultOverlayImage.drawable as BitmapDrawable).bitmap)
        assertTrue("原地换图后旧位图应被回收", bmp1.isRecycled)

        // 模拟终稿渲染（showCopyButton = true）：原地换图同时必须补出复制按钮
        assertTrue(controller.showResultOverlay(bmp3, fromCache = false, showCopyButton = true))
        assertEquals(1, wm.addCountFor(controller.resultOverlayView))
        assertEquals(0, wm.removeCountFor(controller.resultOverlayView))
        assertSame(bmp3, (controller.resultOverlayImage.drawable as BitmapDrawable).bitmap)
        assertTrue(bmp2.isRecycled)
        assertNotNull("终稿原地换图时必须显示复制按钮", controller.copyButtonsContainer)
    }

    @Test
    fun dismissBeforeAttach_actuallyRemovesViewSoNextShowDoesNotCrash() {
        val display = DisplaySize.geometry(host.overlayContext)
        host.mapping = ScreenshotMapping(display, 0, 0, display.width, display.height)

        val bmp1 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)
        val bmp2 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)

        assertTrue(controller.showResultOverlay(bmp1, fromCache = false, showCopyButton = true))
        val copyButtons = controller.copyButtonsContainer
        assertNotNull(copyButtons)
        assertFalse(controller.resultOverlayView.isAttachedToWindow)

        // 首帧 attach 前关闭浮层：必须真正 removeView（含复制按钮窗口）
        controller.dismissResultOverlay()
        assertEquals(1, wm.removeCountFor(controller.resultOverlayView))
        assertFalse(wm.contains(controller.resultOverlayView))
        assertFalse("复制按钮窗口也不能因未 attach 而泄漏", wm.contains(copyButtons!!))
        assertFalse(controller.isResultShowing)

        // 下一次显示必须正常重新 addView，不抛 has already been added
        assertTrue(controller.showResultOverlay(bmp2, fromCache = false, showCopyButton = false))
        assertEquals(2, wm.addCountFor(controller.resultOverlayView))
        assertTrue(wm.contains(controller.resultOverlayView))
    }

    @Test
    fun geometryChangeBeforeAttach_replacesWindowCleanlyWithoutCrash() {
        val display = DisplaySize.geometry(host.overlayContext)
        val cropMapping = ScreenshotMapping(display, 100, 200, 500, 800)
        val fullMapping = ScreenshotMapping(display, 0, 0, display.width, display.height)

        host.mapping = cropMapping
        val cropBmp = Bitmap.createBitmap(cropMapping.width, cropMapping.height, Bitmap.Config.ARGB_8888)
        assertTrue(controller.showResultOverlay(cropBmp, fromCache = false, showCopyButton = false))
        assertFalse(controller.resultOverlayView.isAttachedToWindow)
        assertEquals(1, wm.addCountFor(controller.resultOverlayView))

        // 尚未 attach 就切换到全屏几何：先真正移除旧窗口，再按全屏参数重新添加
        host.mapping = fullMapping
        val fullBmp = Bitmap.createBitmap(fullMapping.width, fullMapping.height, Bitmap.Config.ARGB_8888)
        assertTrue(controller.showResultOverlay(fullBmp, fromCache = false, showCopyButton = true))
        assertEquals(1, wm.removeCountFor(controller.resultOverlayView))
        assertEquals(2, wm.addCountFor(controller.resultOverlayView))
        assertTrue(wm.contains(controller.resultOverlayView))
        assertSame(fullBmp, (controller.resultOverlayImage.drawable as BitmapDrawable).bitmap)
        assertNotNull(controller.copyButtonsContainer)
    }

    @Test
    fun staleRenderEpochIsRejectedAfterDismissOrNewerRender() {
        val first = controller.nextRenderEpoch()
        assertTrue(controller.isRenderEpochCurrent(first))

        // 关闭结果 / 新渲染都会推进代次：迟到的流式/批次回填必须被拒绝
        controller.dismissResultOverlay()
        assertFalse(controller.isRenderEpochCurrent(first))

        val second = controller.nextRenderEpoch()
        assertTrue(controller.isRenderEpochCurrent(second))
        assertFalse(controller.isRenderEpochCurrent(first))
    }

    @Test
    fun mismatchedBitmapSizeIsRejectedBeforeAddView() {
        val display = DisplaySize.geometry(host.overlayContext)
        host.mapping = ScreenshotMapping(display, 0, 0, display.width, display.height)
        val wrong = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)

        assertFalse(controller.showResultOverlay(wrong, fromCache = false, showCopyButton = false))
        assertTrue(wrong.isRecycled)
        assertEquals(0, wm.addCountFor(controller.resultOverlayView))
        assertTrue(host.geometryInvalidated)
    }

    @Test
    fun cancelledTranslationDoesNotInvalidateDisplayGeometry() {
        val display = DisplaySize.geometry(host.overlayContext)
        host.mapping = ScreenshotMapping(display, 0, 0, display.width, display.height)
        host.cancelled = true
        val bmp = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)

        assertFalse(controller.showResultOverlay(bmp, fromCache = false, showCopyButton = false))
        assertTrue(bmp.isRecycled)
        assertEquals(0, wm.addCountFor(controller.resultOverlayView))
        assertFalse(host.geometryInvalidated)
    }

    /**
     * 严格模拟 Android `WindowManagerGlobal` 的核心契约：
     * - `addView` 同步登记到 `addedViews` 并设置 `view.layoutParams`，但不把 `isAttachedToWindow` 变 true；
     *   若重复添加同一 View，直接抛出与真机一致的 `IllegalStateException`。
     * - `updateViewLayout` 仅对已登记且持有 `WindowManager.LayoutParams` 的 View 成功，否则抛 `IllegalArgumentException`。
     * - `removeView` 从 `addedViews` 移除，未登记则抛 `IllegalArgumentException`。
     */
    private class StrictPreAttachWindowManager(
        private val displayWidth: Int,
        private val displayHeight: Int,
    ) : WindowManager {
        private val addedViews = LinkedHashSet<View>()
        private val addCounts = HashMap<View, Int>()
        private val removeCounts = HashMap<View, Int>()
        private val fallbackDisplay: Display = mock(Display::class.java).also {
            `when`(it.rotation).thenReturn(android.view.Surface.ROTATION_0)
        }

        fun addCountFor(view: View): Int = addCounts[view] ?: 0
        fun removeCountFor(view: View): Int = removeCounts[view] ?: 0
        fun contains(view: View): Boolean = addedViews.contains(view)

        override fun addView(view: View, params: ViewGroup.LayoutParams) {
            if (!addedViews.add(view)) {
                throw IllegalStateException("View $view has already been added to the window manager.")
            }
            view.layoutParams = params
            addCounts[view] = (addCounts[view] ?: 0) + 1
        }

        override fun updateViewLayout(view: View, params: ViewGroup.LayoutParams) {
            if (params !is WindowManager.LayoutParams) {
                throw IllegalArgumentException("Params must be WindowManager.LayoutParams")
            }
            if (!addedViews.contains(view)) {
                throw IllegalArgumentException("View=$view not attached to window manager")
            }
            view.layoutParams = params
        }

        override fun removeView(view: View) {
            if (!addedViews.remove(view)) {
                throw IllegalArgumentException("View=$view not attached to window manager")
            }
            removeCounts[view] = (removeCounts[view] ?: 0) + 1
        }

        override fun removeViewImmediate(view: View) = removeView(view)

        @Deprecated("Deprecated in Java")
        override fun getDefaultDisplay(): Display = fallbackDisplay

        override fun getCurrentWindowMetrics(): WindowMetrics =
            WindowMetrics(Rect(0, 0, displayWidth, displayHeight), WindowInsets.Builder().build())

        override fun getMaximumWindowMetrics(): WindowMetrics =
            WindowMetrics(Rect(0, 0, displayWidth, displayHeight), WindowInsets.Builder().build())
    }
}
