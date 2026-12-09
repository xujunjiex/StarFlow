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
import android.widget.FrameLayout
import android.widget.ImageView
import com.moe.starflow.manga.debug.MangaDebugPanelController
import com.moe.starflow.manga.state.MangaAutoTranslateEngine
import com.moe.starflow.translate.screenshot.OverlayWindow
import com.moe.starflow.translate.screenshot.ScreenshotMapping
import com.moe.starflow.utils.DisplaySize
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * 复现并守护「关闭原文擦除后截屏识别闪退」的真实根因：
 * Android `windowManager.addView()` 会同步登记到 `WindowManagerGlobal.mViews`（二次 addView 直接抛
 * `IllegalStateException: has already been added`），但 `View.isAttachedToWindow` 直到下一次
 * Choreographer 遍历才会变 true。
 *
 * 关闭原文擦除后，首帧流式预览（`renderStreamingOverlay`）与紧随其后的批次渲染（`renderAndShowMergedOverlay`）
 * 间隔仅几十毫秒，第二次 `showResultOverlay` 会在 `isAttachedToWindow == false` 时到达：
 * - 修复前：快路径漏判 → 走 `dismissResultOverlay`（因 `isAttachedToWindow == false` 跳过 `removeView`
 *   却把 `isResultShowing` 置 false）→ 再次 `addView` 直接抛 `IllegalStateException` 崩溃。
 * - 修复后：同一帧/几何命中原地换图，不同几何或关闭时也会真正调用 `removeView`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MangaFloatingOverlayLifecycleTest {

    private lateinit var service: MangaFloatingService
    private lateinit var wm: StrictPreAttachWindowManager
    private lateinit var resultOverlayView: FrameLayout
    private lateinit var resultOverlayImage: ImageView

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        wm = StrictPreAttachWindowManager(displayWidth = 1080, displayHeight = 2340)

        // 让 DisplaySize.geometry(service) 在测试中稳定返回与 fake WindowManager 一致的屏幕尺寸
        val displayCtx = object : android.content.ContextWrapper(app) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.WINDOW_SERVICE) wm else super.getSystemService(name)
        }
        ReflectionHelpers.setStaticField(OverlayWindow::class.java, "displayContext", displayCtx)

        service = MangaFloatingService()
        ReflectionHelpers.callInstanceMethod<Unit>(
            service,
            "attachBaseContext",
            ReflectionHelpers.ClassParameter.from(Context::class.java, app),
        )

        resultOverlayImage = ImageView(app)
        resultOverlayView = FrameLayout(app).apply {
            addView(
                resultOverlayImage,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        val floatingBallView = View(app)

        ReflectionHelpers.setField(service, "windowManager", wm)
        ReflectionHelpers.setField(service, "resultOverlayView", resultOverlayView)
        ReflectionHelpers.setField(service, "resultOverlayImage", resultOverlayImage)
        ReflectionHelpers.setField(service, "floatingBallView", floatingBallView)
        ReflectionHelpers.setField(
            service,
            "debugPanel",
            MangaDebugPanelController(app, wm, onDismissAll = {}, onBringFront = {}),
        )
        ReflectionHelpers.setField(
            service,
            "autoTranslateEngine",
            MangaAutoTranslateEngine(
                context = app,
                isResultOrMenuShowing = { false },
                isProcessing = { false },
                onShowProgress = {},
                onDismissProgress = {},
                onTriggerTranslation = {},
                onClearRegionCache = {},
                onShowToast = {},
            ),
        )
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setStaticField(OverlayWindow::class.java, "displayContext", null)
    }

    @Test
    fun rapidShowResultOverlayBeforeAttach_updatesInPlaceWithoutDuplicateAddView() {
        val display = DisplaySize.geometry(service)
        val mapping = ScreenshotMapping(display, 0, 0, display.width, display.height)
        ReflectionHelpers.setField(service, "processingMapping", mapping)

        val bmp1 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)
        val bmp2 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)
        val bmp3 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)

        // 模拟流式首帧：addView 后 View.isAttachedToWindow 仍为 false（未经历首帧 Choreographer 遍历）
        assertTrue(invokeShowResultOverlay(bmp1, fromCache = false, showCopyButton = false))
        assertFalse("模拟真实 Android：addView 后首帧遍历前 isAttachedToWindow 仍为 false", resultOverlayView.isAttachedToWindow)
        assertEquals(1, wm.addCountFor(resultOverlayView))
        assertEquals(0, wm.removeCountFor(resultOverlayView))
        assertNull("流式中间态不显示复制按钮", ReflectionHelpers.getField<View?>(service, "copyButtonsContainer"))

        // 模拟关闭原文擦除后约 80ms 到达的批次渲染：必须原地换图，绝不重复 addView 抛 IllegalStateException
        assertTrue(invokeShowResultOverlay(bmp2, fromCache = false, showCopyButton = false))
        assertEquals(1, wm.addCountFor(resultOverlayView))
        assertEquals(0, wm.removeCountFor(resultOverlayView))
        assertSame(bmp2, (resultOverlayImage.drawable as BitmapDrawable).bitmap)
        assertTrue("原地换图后旧位图应被回收", bmp1.isRecycled)

        // 模拟终稿渲染（showCopyButton = true）：原地换图同时必须补出复制按钮
        assertTrue(invokeShowResultOverlay(bmp3, fromCache = false, showCopyButton = true))
        assertEquals(1, wm.addCountFor(resultOverlayView))
        assertEquals(0, wm.removeCountFor(resultOverlayView))
        assertSame(bmp3, (resultOverlayImage.drawable as BitmapDrawable).bitmap)
        assertTrue(bmp2.isRecycled)
        assertNotNull("终稿原地换图时必须显示复制按钮", ReflectionHelpers.getField<View?>(service, "copyButtonsContainer"))
    }

    @Test
    fun dismissBeforeAttach_actuallyRemovesViewSoNextShowDoesNotCrash() {
        val display = DisplaySize.geometry(service)
        val mapping = ScreenshotMapping(display, 0, 0, display.width, display.height)
        ReflectionHelpers.setField(service, "processingMapping", mapping)

        val bmp1 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)
        val bmp2 = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)

        assertTrue(invokeShowResultOverlay(bmp1, fromCache = false, showCopyButton = true))
        val copyButtons = ReflectionHelpers.getField<View?>(service, "copyButtonsContainer")
        assertNotNull(copyButtons)
        assertFalse(resultOverlayView.isAttachedToWindow)

        // 首帧 attach 前关闭浮层：必须真正 removeView（含复制按钮窗口）
        invokeDismissResultOverlay()
        assertEquals(1, wm.removeCountFor(resultOverlayView))
        assertFalse(wm.contains(resultOverlayView))
        assertFalse("复制按钮窗口也不能因未 attach 而泄漏", wm.contains(copyButtons!!))

        // 下一次显示必须正常重新 addView，不抛 has already been added
        assertTrue(invokeShowResultOverlay(bmp2, fromCache = false, showCopyButton = false))
        assertEquals(2, wm.addCountFor(resultOverlayView))
        assertTrue(wm.contains(resultOverlayView))
    }

    @Test
    fun geometryChangeBeforeAttach_replacesWindowCleanlyWithoutCrash() {
        val display = DisplaySize.geometry(service)
        val cropMapping = ScreenshotMapping(display, 100, 200, 500, 800)
        val fullMapping = ScreenshotMapping(display, 0, 0, display.width, display.height)

        ReflectionHelpers.setField(service, "processingMapping", cropMapping)
        val cropBmp = Bitmap.createBitmap(cropMapping.width, cropMapping.height, Bitmap.Config.ARGB_8888)
        assertTrue(invokeShowResultOverlay(cropBmp, fromCache = false, showCopyButton = false))
        assertFalse(resultOverlayView.isAttachedToWindow)
        assertEquals(1, wm.addCountFor(resultOverlayView))

        // 尚未 attach 就切换到全屏几何：先真正移除旧窗口，再按全屏参数重新添加
        ReflectionHelpers.setField(service, "processingMapping", fullMapping)
        val fullBmp = Bitmap.createBitmap(fullMapping.width, fullMapping.height, Bitmap.Config.ARGB_8888)
        assertTrue(invokeShowResultOverlay(fullBmp, fromCache = false, showCopyButton = true))
        assertEquals(1, wm.removeCountFor(resultOverlayView))
        assertEquals(2, wm.addCountFor(resultOverlayView))
        assertTrue(wm.contains(resultOverlayView))
        assertSame(fullBmp, (resultOverlayImage.drawable as BitmapDrawable).bitmap)
    }

    private fun invokeShowResultOverlay(bitmap: Bitmap, fromCache: Boolean, showCopyButton: Boolean): Boolean =
        ReflectionHelpers.callInstanceMethod(
            service,
            "showResultOverlay",
            ReflectionHelpers.ClassParameter.from(Bitmap::class.java, bitmap),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, fromCache),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, showCopyButton),
        )

    private fun invokeDismissResultOverlay() {
        ReflectionHelpers.callInstanceMethod<Unit>(
            service,
            "dismissResultOverlay",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true),
        )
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
