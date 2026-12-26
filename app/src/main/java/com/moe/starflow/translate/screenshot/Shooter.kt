package com.moe.starflow.translate.screenshot
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.*
import com.moe.starflow.manga.*
import com.moe.starflow.manga.engine.*
import com.moe.starflow.manga.types.*
import com.moe.starflow.manga.config.*

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.graphics.Point
import android.graphics.Rect
import android.os.SystemClock
import android.view.WindowManager
import java.nio.ByteBuffer
import com.moe.starflow.utils.LogCollector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * MediaProjection 截图器
 *
 * 关键设计：
 * 1. OnImageAvailableListener 运行在独立后台线程，仅通过 `acquireLatestImage()` 持有最新一帧
 *    `Image` 引用（零堆分配、零像素拷贝），避免 60/120fps 下每帧全屏转换引发内存带宽与 GC 风暴。
 * 2. 上层按需拉取：
 *    - 自动检测走 [captureLatestFrame] / [captureLatestCropped]：0ms 等待，且 `frameSeq` 未变时直接返回
 *      [FramePollResult.Unchanged]，跳过一切转换与拷贝；裁剪模式仅拷贝目标行区间。
 *    - 手动截屏 / 藏球重截走 [captureFreshFrame]：事件唤醒等待下一帧到达，不再固定 `delay(50ms)`。
 */
class Shooter(private val context: Context) {
    sealed class FramePollResult {
        data class Unchanged(val frameSeq: Long) : FramePollResult()
        data class Frame(val screen: CapturedScreen, val frameSeq: Long) : FramePollResult()
        data object Unavailable : FramePollResult()
    }

    sealed class CroppedPollResult {
        data class Unchanged(val frameSeq: Long) : CroppedPollResult()
        data class Cropped(val bitmap: Bitmap, val mapping: ScreenshotMapping, val frameSeq: Long) : CroppedPollResult()
        data object Unavailable : CroppedPollResult()
    }

    companion object {
        private const val TAG = "Shooter"
        // latestImage 占 1 槽，SurfaceFlinger 仍保留 2 槽双缓冲，避免 acquireLatestImage 触碰 maxImages 上限
        private const val IMAGE_BUFFER_COUNT = 3
        private const val FRESH_FRAME_TIMEOUT_MS = 150L
        private const val FRAME_NOTIFY_THROTTLE_MS = 100L
        private const val CAPTURED_SIZE_MISMATCH_GRACE_MS = 500L
    }

    @Volatile private var mediaProjection: MediaProjection? = null
    @Volatile private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var lastBitmap: Bitmap? = null
    @Volatile private var bufferGeometry: DisplayGeometry? = null
    @Volatile private var hasFrameForCurrentGeometry: Boolean = false
    private var lastBitmapGeometry: DisplayGeometry? = null
    private var lastBitmapSeq: Long = 0L
    @Volatile private var listenerThread: HandlerThread? = null
    @Volatile private var listenerHandler: Handler? = null
    private val bitmapLock = Any()  // 保护 lastBitmap 的并发访问

    // 每个 listener 线程持有独立的 Image 状态实例，避免 release() join 超时后旧线程延迟关闭误伤新一代 session 的 latestImage
    private class ListenerImageState {
        var latestImage: Image? = null
        var latestImageGeometry: DisplayGeometry? = null
        var latestImageSeq: Long = 0L

        fun close() {
            try {
                latestImage?.close()
            } catch (_: Exception) {
            }
            latestImage = null
            latestImageGeometry = null
            latestImageSeq = 0L
        }
    }

    @Volatile private var listenerImageState = ListenerImageState()
    private var lastFrameNotifyElapsedMs: Long = 0L

    private val waiterLock = Any()
    private var freshFrameWaiter: CompletableDeferred<Long>? = null
    private var freshFrameMinSeq: Long = 0L

    @Volatile private var onFrameAvailable: ((Long) -> Unit)? = null
    @Volatile private var imageAvailable = false

    private var initRotation = -1  // init 时的屏幕方向，用于检测旋转

    /** API 34+ 由系统告知真正的投影尺寸；与 Service 窗口读数分离。 */
    @Volatile private var capturedSize: Point? = null
    @Volatile private var capturedSizeMismatchSinceMs: Long = 0L

    @Volatile var ready = false
        private set

    private val frameSeqRef = java.util.concurrent.atomic.AtomicLong(0L)
    val frameSeq: Long get() = frameSeqRef.get()

    /** frameSeq 最后一次变化的时间戳，用于检测 VirtualDisplay 是否长时间不产帧 */
    @Volatile var lastFrameSeqChangeTime: Long = 0L
        private set

    fun setOnFrameAvailableListener(listener: ((Long) -> Unit)?) {
        onFrameAvailable = listener
    }

    private fun closeLatestImageOnListenerThread(state: ListenerImageState = listenerImageState) {
        state.close()
    }

    private fun notifyFreshFrameWaiter(seq: Long) {
        val waiter = synchronized(waiterLock) {
            val w = freshFrameWaiter
            if (w != null && seq > freshFrameMinSeq) {
                freshFrameWaiter = null
                w
            } else null
        }
        waiter?.complete(seq)
    }

    private fun completeFreshFrameWaiter(value: Long) {
        val waiter = synchronized(waiterLock) {
            val w = freshFrameWaiter
            freshFrameWaiter = null
            w
        }
        // 使用 complete(-1L) 而非 cancel()，防止非当前协程取消的 CancellationException 穿透 withTimeoutOrNull
        waiter?.complete(value)
    }

    /**
     * ImageReader 回调：仅在后台线程换入最新 Image 引用并递增 frameSeq，不分配堆内存/Bitmap。
     */
    private val imageListener = ImageReader.OnImageAvailableListener { reader ->
        try {
            if (reader !== imageReader) return@OnImageAvailableListener
            val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
            val geometry = bufferGeometry
            if (geometry == null || !ready) {
                image.close()
                return@OnImageAvailableListener
            }

            val state = listenerImageState
            state.close()
            state.latestImage = image
            state.latestImageGeometry = geometry
            val seq = frameSeqRef.incrementAndGet()
            state.latestImageSeq = seq
            hasFrameForCurrentGeometry = true
            imageAvailable = true
            lastFrameSeqChangeTime = System.currentTimeMillis()

            notifyFreshFrameWaiter(seq)

            val listener = onFrameAvailable
            if (listener != null) {
                val nowElapsed = SystemClock.elapsedRealtime()
                if (nowElapsed - lastFrameNotifyElapsedMs >= FRAME_NOTIFY_THROTTLE_MS) {
                    lastFrameNotifyElapsedMs = nowElapsed
                    try {
                        listener.invoke(seq)
                    } catch (e: Exception) {
                        LogCollector.w(TAG, "onFrameAvailable callback failed: ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "Listener acquire failed", e)
        }
    }

    /**
     * 初始化 MediaProjection
     * @param captureIntent 从 ScreenCapturePermissionActivity 获取的 Intent
     * @return true 成功，false 失败
     */
    fun init(captureIntent: Intent): Boolean {
        release()
        try {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mgr.getMediaProjection(-1, captureIntent)

            // 注册回调，监听投影停止（用主线程 Handler 即可，回调很轻）
            val projection = mediaProjection
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (mediaProjection !== projection) return
                    LogCollector.d(TAG, "MediaProjection stopped")
                    ready = false
                    completeFreshFrameWaiter(-1L)
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (mediaProjection !== projection || width <= 0 || height <= 0) return
                    capturedSize = Point(width, height)
                    capturedSizeMismatchSinceMs = 0L
                    LogCollector.d(TAG, "Captured content resize: ${width}x${height}")
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    if (mediaProjection !== projection || isVisible) return
                    LogCollector.d(TAG, "Captured content hidden; invalidating stale frames")
                    hasFrameForCurrentGeometry = false
                    imageAvailable = false
                    val state = listenerImageState
                    listenerHandler?.post { state.close() }
                    synchronized(bitmapLock) {
                        lastBitmap?.recycle()
                        lastBitmap = null
                        lastBitmapGeometry = null
                        lastBitmapSeq = 0L
                    }
                    completeFreshFrameWaiter(-1L)
                }
            }, Handler(Looper.getMainLooper()))

            if (projection == null) {
                LogCollector.e(TAG, "getMediaProjection returned null")
                release()
                return false
            }

            // 获取实际屏幕尺寸，一律走 DisplaySize（见其注释：Display API 在本机会被冻结）
            val geometry = com.moe.starflow.utils.DisplaySize.geometry(context)
            val screenWidth = geometry.width
            val screenHeight = geometry.height
            bufferGeometry = geometry
            val dpi = geometry.densityDpi

            // 创建专用后台线程处理 ImageAvailable 回调
            // 不能用主线程 —— 主线程被 OCR/翻译阻塞时回调无法执行
            listenerImageState = ListenerImageState()
            listenerThread = HandlerThread("Shooter-ImageListener").also { it.start() }
            listenerHandler = Handler(listenerThread!!.looper)

            // 创建 ImageReader
            imageReader = ImageReader.newInstance(
                screenWidth, screenHeight,
                PixelFormat.RGBA_8888, IMAGE_BUFFER_COUNT
            )
            imageReader!!.setOnImageAvailableListener(imageListener, listenerHandler)

            // 创建 VirtualDisplay
            val vd = mediaProjection?.createVirtualDisplay(
                "MoeTranslate",
                screenWidth, screenHeight, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader!!.surface,
                null, null
            )
            if (vd == null) {
                LogCollector.e(TAG, "createVirtualDisplay returned null")
                release()
                return false
            }
            virtualDisplay = vd

            ready = true
            initRotation = geometry.rotation
            lastFrameSeqChangeTime = System.currentTimeMillis()
            LogCollector.d(
                TAG,
                "Initialized: ${screenWidth}x${screenHeight}, rotation=$initRotation, " +
                    "可靠=${com.moe.starflow.utils.DisplaySize.isReliable}"
            )
            // 建的时候可能还没拿到窗口几何（冻结值）：立刻对齐一次，不一致就 resize
            ensureBufferOrientation()
            return true
        } catch (e: SecurityException) {
            // Token 过期或重复使用：清除已失效的 intent，下次请求新授权
            LogCollector.e(TAG, "MediaProjection token expired or reused, clearing stored intent", e)
            MediaProjectionIntentHolder.clear()
            release()
            return false
        } catch (e: Exception) {
            LogCollector.e(TAG, "Init failed", e)
            release()
            return false
        }
    }

    /**
     * 截图
     * @return Bitmap 的副本，调用方负责 recycle；null 表示失败
     */
    suspend fun shot(): Bitmap? = captureFrame()?.bitmap

    /**
     * 捕获最新可用帧（手动截图默认入口）：若当前已有未消费的新帧则立即转换返回，
     * 否则等待下一帧到达（最多 [FRESH_FRAME_TIMEOUT_MS]），超时回退当前缓存帧。
     */
    suspend fun captureFrame(): CapturedScreen? = captureFreshFrame(requireNewFrame = !imageAvailable)

    /**
     * 等待一帧新画面到达并立即返回（用于藏悬浮球后重截干净图或手动截图）。
     * 通过事件唤醒，不再无条件 `delay(50ms)`。
     */
    suspend fun captureFreshFrame(
        timeoutMs: Long = FRESH_FRAME_TIMEOUT_MS,
        requireNewFrame: Boolean = true,
        allowFallback: Boolean = true
    ): CapturedScreen? = withContext(Dispatchers.IO) {
        if (!ready) {
            LogCollector.w(TAG, "Not ready, returning null")
            return@withContext null
        }
        if (!ensureBufferOrientation()) return@withContext null

        if (requireNewFrame) {
            val baseSeq = frameSeq
            val waiter = CompletableDeferred<Long>()
            val displaced = synchronized(waiterLock) {
                if (frameSeq > baseSeq) {
                    waiter.complete(frameSeq)
                    null
                } else {
                    val prev = freshFrameWaiter
                    freshFrameWaiter = waiter
                    freshFrameMinSeq = baseSeq
                    prev
                }
            }
            displaced?.complete(-1L)
            val arrivedSeq = try {
                withTimeoutOrNull(timeoutMs) { waiter.await() }
            } finally {
                synchronized(waiterLock) {
                    if (freshFrameWaiter === waiter) freshFrameWaiter = null
                }
            }
            if (arrivedSeq == null || arrivedSeq < 0L) {
                if (!allowFallback) {
                    LogCollector.d(TAG, "captureFreshFrame timed out without new frame (arrived=$arrivedSeq, timeout=${timeoutMs}ms, frameSeq=$frameSeq)")
                    return@withContext null
                }
                LogCollector.d(TAG, "captureFreshFrame fallback (arrived=$arrivedSeq, timeout=${timeoutMs}ms, frameSeq=$frameSeq)")
            }
            if (!ready) return@withContext null
        }

        imageAvailable = false
        val result = captureLatestFrame(knownFrameSeq = -1L)
        when (result) {
            is FramePollResult.Frame -> {
                LogCollector.d(
                    TAG,
                    "shot OK: frameSeq=${result.frameSeq}, size=${result.screen.bitmap.width}x${result.screen.bitmap.height} rotation=${result.screen.display.rotation}"
                )
                result.screen
            }
            else -> null
        }
    }

    /**
     * 不等待新帧，直接返回最新缓存帧（自动检测全屏用）。
     * 若 [knownFrameSeq] > 0 且与当前 [frameSeq] 相同且几何未变，直接返回 [FramePollResult.Unchanged]，
     * 跳过一切 Image 转换与 Bitmap 拷贝。
     */
    suspend fun captureLatestFrame(knownFrameSeq: Long = -1L): FramePollResult = withContext(Dispatchers.IO) {
        if (!ready) {
            LogCollector.w(TAG, "Not ready, returning Unavailable")
            return@withContext FramePollResult.Unavailable
        }
        if (!ensureBufferOrientation()) return@withContext FramePollResult.Unavailable

        val currentDisplay = com.moe.starflow.utils.DisplaySize.geometry(context)
        val seqSnapshot = frameSeq
        if (knownFrameSeq > 0L && hasFrameForCurrentGeometry && seqSnapshot == knownFrameSeq && bufferGeometry == currentDisplay) {
            return@withContext FramePollResult.Unchanged(seqSnapshot)
        }

        val handler = listenerHandler
        if (handler == null) {
            val (fallback, seq) = copyCurrentFrameWithSeq() ?: return@withContext FramePollResult.Unavailable
            return@withContext FramePollResult.Frame(fallback, seq)
        }

        val (screen, seq) = runOnListenerThread(
            handler = handler,
            onDiscarded = { pair -> pair.first?.bitmap?.takeUnless { it.isRecycled }?.recycle() }
        ) {
            materializeFullFrameOnListener(currentDisplay)
        } ?: return@withContext FramePollResult.Unavailable

        if (screen == null) FramePollResult.Unavailable
        else FramePollResult.Frame(screen, seq)
    }

    /**
     * 不等待新帧，直接按裁剪框从最新 `Image` 局部转换（游戏自动检测专用）。
     * 相比整屏拷贝再裁剪，仅拷贝裁剪区域对应行区间，极大减少内存分配与带宽占用。
     */
    suspend fun captureLatestCropped(
        crop: android.graphics.RectF,
        offset: Point,
        knownFrameSeq: Long = -1L
    ): CroppedPollResult = withContext(Dispatchers.IO) {
        if (!ready) {
            LogCollector.w(TAG, "Not ready, returning Unavailable")
            return@withContext CroppedPollResult.Unavailable
        }
        if (!ensureBufferOrientation()) return@withContext CroppedPollResult.Unavailable

        val currentDisplay = com.moe.starflow.utils.DisplaySize.geometry(context)
        val mapping = ScreenshotMapping.create(currentDisplay, crop, offset)
            ?: return@withContext CroppedPollResult.Unavailable
        val seqSnapshot = frameSeq
        if (knownFrameSeq > 0L && hasFrameForCurrentGeometry && seqSnapshot == knownFrameSeq && bufferGeometry == currentDisplay) {
            return@withContext CroppedPollResult.Unchanged(seqSnapshot)
        }

        val handler = listenerHandler
        if (handler == null) {
            val (fallback, seq) = copyCurrentFrameWithSeq() ?: return@withContext CroppedPollResult.Unavailable
            val cropped = ScreenshotManager.cropBitmap(fallback.bitmap, crop, offset)
            fallback.bitmap.recycle()
            return@withContext if (cropped != null) CroppedPollResult.Cropped(cropped, mapping, seq)
            else CroppedPollResult.Unavailable
        }

        val bounds = mapping.rect()
        val (bitmap, seq) = runOnListenerThread(
            handler = handler,
            onDiscarded = { pair -> pair.first?.takeUnless { it.isRecycled }?.recycle() }
        ) {
            materializeCroppedOnListener(currentDisplay, bounds)
        } ?: return@withContext CroppedPollResult.Unavailable

        if (bitmap == null) CroppedPollResult.Unavailable
        else CroppedPollResult.Cropped(bitmap, mapping, seq)
    }

    /**
     * 不等待新帧，直接返回最新缓存帧。
     * 保留供既有调用方与单测使用。
     */
    suspend fun shotNoWait(): Bitmap? = when (val r = captureLatestFrame()) {
        is FramePollResult.Frame -> r.screen.bitmap
        else -> null
    }

    private suspend fun <T> runOnListenerThread(
        handler: Handler,
        onDiscarded: (T) -> Unit = {},
        block: () -> T
    ): T? =
        suspendCancellableCoroutine { cont ->
            val posted = handler.post {
                if (!cont.isActive) return@post
                val res = try {
                    block()
                } catch (e: Throwable) {
                    // 必须捕获 Throwable（含 OutOfMemoryError），防止杀死 listenerThread 并永久挂起调用协程
                    LogCollector.e(TAG, "Listener task failed: ${e.message}", e)
                    null
                }
                if (cont.isActive) {
                    cont.resume(res)
                } else if (res != null) {
                    onDiscarded(res)
                }
            }
            if (!posted && cont.isActive) {
                cont.resume(null)
            }
        }

    private fun materializeFullFrameOnListener(currentDisplay: DisplayGeometry): Pair<CapturedScreen?, Long> {
        val state = listenerImageState
        val img = state.latestImage
        val imgGeom = state.latestImageGeometry
        val imgSeq = state.latestImageSeq
        if (hasFrameForCurrentGeometry && img != null && imgGeom == currentDisplay && imgGeom == bufferGeometry) {
            // 若该帧已缓存为全屏 lastBitmap，直接复制，避免重复 convert
            val cachedMatches = synchronized(bitmapLock) {
                lastBitmap != null && lastBitmapGeometry == currentDisplay && lastBitmapSeq == imgSeq
            }
            if (!cachedMatches) {
                val converted = convert(img, null)
                if (converted != null) {
                    synchronized(bitmapLock) {
                        if (imgGeom == bufferGeometry) {
                            lastBitmap?.recycle()
                            lastBitmap = converted
                            lastBitmapGeometry = imgGeom
                            lastBitmapSeq = imgSeq
                        } else {
                            converted.recycle()
                        }
                    }
                }
            }
        }
        val copied = copyCurrentFrameWithSeq()
        return if (copied != null) copied.first to copied.second else null to frameSeq
    }

    private fun materializeCroppedOnListener(
        currentDisplay: DisplayGeometry,
        bounds: Rect
    ): Pair<Bitmap?, Long> {
        val state = listenerImageState
        val img = state.latestImage
        val imgGeom = state.latestImageGeometry
        if (hasFrameForCurrentGeometry && img != null && imgGeom == currentDisplay && imgGeom == bufferGeometry) {
            val cropped = convert(img, bounds)
            if (cropped != null) {
                return cropped to state.latestImageSeq
            }
        }
        // 回退到已缓存的全屏 lastBitmap 裁剪，返回该缓存位图对应的真实帧号
        val copied = copyCurrentFrameWithSeq() ?: return null to frameSeq
        val fallback = copied.first
        return try {
            val cropped = Bitmap.createBitmap(
                fallback.bitmap,
                bounds.left,
                bounds.top,
                bounds.width(),
                bounds.height()
            )
            val safe = if (cropped === fallback.bitmap) {
                fallback.bitmap.copy(fallback.bitmap.config ?: Bitmap.Config.ARGB_8888, false)
            } else cropped
            safe to copied.second
        } catch (e: Exception) {
            LogCollector.w(TAG, "Fallback crop failed: ${e.message}")
            null to copied.second
        } finally {
            fallback.bitmap.recycle()
        }
    }

    private fun copyCurrentFrameWithSeq(): Pair<CapturedScreen, Long>? = synchronized(bitmapLock) {
        val geometry = lastBitmapGeometry ?: return@synchronized null
        val bitmap = lastBitmap ?: return@synchronized null
        if (!ready || geometry != com.moe.starflow.utils.DisplaySize.geometry(context) ||
            bitmap.width != geometry.width || bitmap.height != geometry.height) return@synchronized null
        val seq = if (lastBitmapSeq > 0L) lastBitmapSeq else frameSeq
        CapturedScreen(bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false), geometry) to seq
    }

    /**
     * 屏幕旋转/尺寸变化时重建 ImageReader + resize VirtualDisplay。
     * 用 buffer 尺寸 vs 当前真实屏幕尺寸做比较（不用 rotation 守卫 ——
     * Service context 的 getRealSize 在横屏下可能仍返回竖屏尺寸，
     * rotation 匹配但尺寸不匹配的场景无法被 rotation 守卫覆盖）。
     *
     * 不停 MediaProjection（避免 token 重用抛 SecurityException），
     * 只用 setSurface + resize 切换 buffer 方向。
     */
    @Synchronized
    private fun ensureBufferOrientation(): Boolean {
        val reader = imageReader ?: return false
        val vd = virtualDisplay ?: return false
        val handler = listenerHandler ?: return false
        return try {
            // ⚠️ 必须走 DisplaySize：`wm.defaultDisplay.getRealSize()` 在本机会被冻结在
            // 进程初始化方向（用户实测：设备已横屏、config 已是横屏，它仍返回竖屏 1220x2712），
            // 于是 newW==reader.width 直接早退，VirtualDisplay 永远停在竖屏帧 ——
            // 框选按横屏算、截图按竖屏裁，两套坐标系，识别位置必然错。
            val geometry = com.moe.starflow.utils.DisplaySize.geometry(context)
            val newW = geometry.width
            val newH = geometry.height
            val content = capturedSize
            if (content != null && (content.x != newW || content.y != newH)) {
                val nowElapsed = SystemClock.elapsedRealtime()
                val since = capturedSizeMismatchSinceMs
                if (since == 0L) {
                    capturedSizeMismatchSinceMs = nowElapsed
                    LogCollector.d(TAG, "Deferring buffer resize: capturedSize=${content.x}x${content.y} != display=${newW}x${newH}")
                    return false
                }
                if (nowElapsed - since < CAPTURED_SIZE_MISMATCH_GRACE_MS) {
                    return false
                }
                LogCollector.w(
                    TAG,
                    "capturedSize=${content.x}x${content.y} remained mismatched with display=${newW}x${newH} " +
                        "for ${nowElapsed - since}ms; clearing stale capturedSize and proceeding with display geometry"
                )
                capturedSize = null
                capturedSizeMismatchSinceMs = 0L
            } else {
                capturedSizeMismatchSinceMs = 0L
            }
            if (newW <= 0 || newH <= 0) return false
            if (newW == reader.width && newH == reader.height && bufferGeometry == geometry) return true

            val currentRotation = geometry.rotation
            val dpi = geometry.densityDpi
            LogCollector.d(TAG, "!!! ROTATION buffer resize: ${reader.width}x${reader.height} -> ${newW}x${newH}, initRotation=$initRotation, currentRotation=$currentRotation")

            reader.setOnImageAvailableListener(null, null)

            // 等待正在执行中的回调完成并在 listenerThread 关闭 latestImage，
            // 防止 reader.close() 释放 native buffer 时还有未关闭的 Image 或并发读取 → SIGSEGV
            val latch = java.util.concurrent.CountDownLatch(1)
            handler.post {
                closeLatestImageOnListenerThread()
                latch.countDown()
            }
            try {
                if (!latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    // 旧回调仍可能读 native buffer；本轮保留 reader，下轮截图重试。
                    reader.setOnImageAvailableListener(imageListener, handler)
                    LogCollector.w(TAG, "Buffer resize deferred: previous frame is still being read")
                    return false
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                reader.setOnImageAvailableListener(imageListener, handler)
                return false
            }

            val prevGeometry = bufferGeometry
            val prevHasFrame = hasFrameForCurrentGeometry
            val prevAvailable = imageAvailable
            // 先推进全局帧号并清零旧状态，再注册新监听与绑定 surface，
            // 防止新帧在 setSurface 后、frameSeq++ 前到达导致 latestImageSeq < frameSeq，
            // 从而让 Unchanged 快速路径永久失配。
            val newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, IMAGE_BUFFER_COUNT)
            imageReader = newReader
            bufferGeometry = geometry
            hasFrameForCurrentGeometry = false
            imageAvailable = false
            frameSeqRef.incrementAndGet()
            completeFreshFrameWaiter(-1L)
            newReader.setOnImageAvailableListener(imageListener, handler)
            try {
                vd.setSurface(null)
                vd.resize(newW, newH, dpi)
                vd.setSurface(newReader.surface)
            } catch (e: Exception) {
                newReader.setOnImageAvailableListener(null, null)
                imageReader = reader
                bufferGeometry = prevGeometry
                hasFrameForCurrentGeometry = prevHasFrame
                imageAvailable = prevAvailable
                try {
                    vd.resize(reader.width, reader.height, dpi)
                    vd.setSurface(reader.surface)
                } finally {
                    newReader.close()
                    reader.setOnImageAvailableListener(imageListener, handler)
                }
                throw e
            }
            reader.close()
            synchronized(bitmapLock) {
                lastBitmap?.recycle()
                lastBitmap = null
                lastBitmapGeometry = null
                lastBitmapSeq = 0L
            }
            lastFrameSeqChangeTime = System.currentTimeMillis()
            initRotation = currentRotation
            true
        } catch (e: Exception) {
            LogCollector.e(TAG, "ensureBufferOrientation failed", e)
            false
        }
    }

    /**
     * 将 Image 转换为 Bitmap。支持可选 [cropBounds] 局部行拷贝，避免整屏 13MB 分配。
     *
     * ⚠️ Image.planes[0].buffer 是 DirectByteBuffer，使用 `duplicate()` 并拷贝到 Java 堆
     * byte[]，再用 ByteBuffer.wrap 包装后调用 copyPixelsFromBuffer，既避免 DirectByteBuffer
     * native 指针失效导致 memcpy crash，又保持原 Image buffer 位置不变、可重复读取。
     *
     * ⚠️ pixelStride 单位是**字节**（不是像素），RGBA_8888 = 4 bytes/pixel。
     */
    private fun convert(image: Image, cropBounds: Rect?): Bitmap? {
        val width = image.width
        val height = image.height
        val planes = image.planes
        if (planes.isEmpty()) {
            LogCollector.e(TAG, "No planes in image")
            return if (cropBounds == null) lastKnownGoodBitmap() else null
        }

        val plane = planes[0]
        val dup = plane.buffer.duplicate()
        val pixelStride = plane.pixelStride   // 字节/像素，RGBA_8888 = 4
        val rowStride = plane.rowStride        // 字节/行
        if (pixelStride != 4 || rowStride < width * pixelStride) {
            LogCollector.e(TAG, "Unexpected stride: pixelStride=$pixelStride, rowStride=$rowStride, w=$width")
            return if (cropBounds == null) lastKnownGoodBitmap() else null
        }

        // 局部裁剪路径：只拷贝目标行区间 [top, bottom) 的有效像素
        if (cropBounds != null) {
            val left = cropBounds.left
            val top = cropBounds.top
            val right = cropBounds.right
            val bottom = cropBounds.bottom
            if (left < 0 || top < 0 || right > width || bottom > height || right <= left || bottom <= top) {
                LogCollector.w(TAG, "convert cropped out of bounds: crop=$cropBounds, image=${width}x${height}")
                return null
            }
            val cropW = right - left
            val cropH = bottom - top
            val cropRowBytes = cropW * pixelStride
            val requiredLimit = (bottom - 1) * rowStride + right * pixelStride
            if (dup.limit() < requiredLimit) {
                LogCollector.e(TAG, "Buffer too small for crop: limit=${dup.limit()}, required=$requiredLimit")
                return null
            }
            val bytes = ByteArray(cropRowBytes * cropH)
            try {
                for (row in 0 until cropH) {
                    val srcOffset = (top + row) * rowStride + left * pixelStride
                    dup.position(srcOffset)
                    dup.get(bytes, row * cropRowBytes, cropRowBytes)
                }
            } catch (e: Exception) {
                LogCollector.e(TAG, "Failed to read cropped buffer: ${e.message}", e)
                return null
            }
            val bitmap = Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888)
            return try {
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
                bitmap
            } catch (e: Exception) {
                LogCollector.e(TAG, "copyPixelsFromBuffer (cropped) failed: ${e.message}", e)
                bitmap.recycle()
                null
            }
        }

        val rowPadding = (rowStride - pixelStride * width) / pixelStride
        val bitmapWidth = width + rowPadding
        val expectedBytes = bitmapWidth * height * 4

        dup.rewind()
        val remaining = dup.remaining()
        if (remaining < expectedBytes) {
            LogCollector.e(TAG, "Buffer too small: remaining=$remaining, expected=$expectedBytes")
            return lastKnownGoodBitmap()
        }

        // 先拷到 Java 堆 byte[]，避免 DirectByteBuffer native 指针问题
        val bytes = ByteArray(expectedBytes)
        try {
            dup.get(bytes)
        } catch (e: Exception) {
            LogCollector.e(TAG, "Failed to read buffer to byte array: ${e.message}", e)
            return lastKnownGoodBitmap()
        }

        val bitmap = Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        } catch (e: Exception) {
            LogCollector.e(TAG, "copyPixelsFromBuffer failed: ${e.message}", e)
            bitmap.recycle()
            return lastKnownGoodBitmap()
        }

        // 裁剪到实际尺寸
        return if (rowPadding > 0) {
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height)
            bitmap.recycle()
            cropped
        } else {
            bitmap
        }
    }

    /**
     * Fallback：返回缓存的最新有效帧，用于 convert 失败时降级
     */
    private fun lastKnownGoodBitmap(): Bitmap? {
        return synchronized(bitmapLock) {
            lastBitmap?.let { bmp -> bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false) }
        }
    }

    /**
     * 释放资源
     */
    @Synchronized
    fun release() {
        LogCollector.d(TAG, "Releasing")
        onFrameAvailable = null
        completeFreshFrameWaiter(-1L)
        hasFrameForCurrentGeometry = false
        synchronized(bitmapLock) {
            lastBitmap?.recycle()
            lastBitmap = null
            lastBitmapGeometry = null
            lastBitmapSeq = 0L
        }
        lastFrameSeqChangeTime = 0L
        imageAvailable = false
        ready = false
        capturedSize = null
        capturedSizeMismatchSinceMs = 0L
        bufferGeometry = null

        // 1. 先移除 listener，防止新回调入队
        val readerToClose = imageReader
        readerToClose?.setOnImageAvailableListener(null, null)

        // 2. 释放 VirtualDisplay（停止生产新帧）
        virtualDisplay?.release()
        virtualDisplay = null

        // 3. 按当前代次的 ListenerImageState 隔离延迟关闭，确保 join 超时后旧线程
        //    不会误关随后 init() 创建的新一代 ImageReader/latestImage。
        val thread = listenerThread
        val handler = listenerHandler
        val stateToClose = listenerImageState
        val closeQueuedOnListener = handler?.post {
            stateToClose.close()
            try {
                readerToClose?.close()
            } catch (_: Exception) {
            }
        } == true
        thread?.quitSafely()
        var threadExited = true
        try {
            thread?.join(1000)
            if (thread != null && thread.isAlive) threadExited = false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            threadExited = false
        }
        listenerThread = null
        listenerHandler = null

        // 4. 仅在未成功入队 listener 且确认线程不在运行时直接关闭 ImageReader
        if (!closeQueuedOnListener && threadExited) {
            readerToClose?.close()
        } else if (!threadExited) {
            LogCollector.w(TAG, "release: listener thread did not exit in 1s; deferred ImageReader.close() to listener thread")
        }
        imageReader = null

        // 5. 最后停止 MediaProjection
        mediaProjection?.stop()
        mediaProjection = null
    }
}
