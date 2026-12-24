package com.ogh.app

import android.content.Context
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.Surface
import com.pedro.encoder.input.sources.OrientationConfig
import com.pedro.encoder.input.sources.OrientationForced
import com.pedro.encoder.input.sources.video.VideoSource

/**
 * A session-scoped screen source that keeps one VirtualDisplay for the lifetime
 * of a MediaProjection grant. Captures at the device's real physical aspect ratio
 * so Android never bakes left/right or top/bottom black bars into the stream;
 * exact 9:16 or 16:9 area framing is handled cleanly by our GPU shader.
 */
internal class ReusableScreenSource(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onProjectionStopped: () -> Unit,
) : VideoSource() {
    private val densityDpi = context.resources.displayMetrics.densityDpi
    private val handlerThread = HandlerThread("OghScreenSource").apply { start() }
    private val handler = Handler(handlerThread.looper)
    private var virtualDisplay: VirtualDisplay? = null
    private var outputSurface: Surface? = null
    private var closed = false

    @Volatile
    var captureWidth: Int = 720
        private set

    @Volatile
    var captureHeight: Int = 1280
        private set

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            closeInternal(unregisterCallback = false)
            onProjectionStopped()
        }
    }

    init {
        mediaProjection.registerCallback(projectionCallback, handler)
    }

    fun belongsTo(projection: MediaProjection): Boolean =
        !closed && mediaProjection === projection

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
        require(width % 2 == 0 && height % 2 == 0) {
            "Screen width and height must be divisible by 2"
        }
        return !closed
    }

    override fun start(surfaceTexture: SurfaceTexture): Unit = synchronized(this) {
        check(!closed) { "Screen capture is no longer available" }
        this.surfaceTexture = surfaceTexture
        val rotated = rotation == 90 || rotation == 270
        val outputWidth = if (rotated) height else width
        val outputHeight = if (rotated) width else height

        val (vdWidth, vdHeight, scaledDpi) = computePhysicalVirtualDisplaySpec(outputWidth, outputHeight)
        captureWidth = vdWidth
        captureHeight = vdHeight
        surfaceTexture.setDefaultBufferSize(vdWidth, vdHeight)

        outputSurface?.release()
        val surface = Surface(surfaceTexture)
        val display = virtualDisplay
        if (display == null) {
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "OghScreenSource",
                vdWidth,
                vdHeight,
                scaledDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                surface,
                null,
                handler,
            ) ?: error("Failed to create screen capture display")
        } else {
            display.resize(vdWidth, vdHeight, scaledDpi)
            display.surface = surface
        }
        outputSurface = surface
    }

    fun refreshOrientation(): Unit = synchronized(this) {
        if (closed) return@synchronized
        val st = surfaceTexture ?: return@synchronized
        val display = virtualDisplay ?: return@synchronized
        val rotated = rotation == 90 || rotation == 270
        val outputWidth = if (rotated) height else width
        val outputHeight = if (rotated) width else height
        val (vdWidth, vdHeight, scaledDpi) = computePhysicalVirtualDisplaySpec(outputWidth, outputHeight)
        if (vdWidth == captureWidth && vdHeight == captureHeight) return@synchronized
        captureWidth = vdWidth
        captureHeight = vdHeight
        st.setDefaultBufferSize(vdWidth, vdHeight)
        display.resize(vdWidth, vdHeight, scaledDpi)
    }

    private fun computePhysicalVirtualDisplaySpec(outputWidth: Int, outputHeight: Int): Triple<Int, Int, Int> {
        val (realW, realH) = currentPhysicalDisplaySize()
        val targetLongEdge = maxOf(outputWidth, outputHeight).coerceAtLeast(1280)
        val realLongEdge = maxOf(realW, realH).coerceAtLeast(1)
        val scale = (targetLongEdge.toFloat() / realLongEdge.toFloat()).coerceAtMost(1f)
        val vdWidth = ((realW * scale).toInt() and 1.inv()).coerceAtLeast(2)
        val vdHeight = ((realH * scale).toInt() and 1.inv()).coerceAtLeast(2)
        val scaledDpi = ((densityDpi * vdWidth) / realW.coerceAtLeast(1)).coerceIn(120, densityDpi)
        return Triple(vdWidth, vdHeight, scaledDpi)
    }

    private fun currentPhysicalDisplaySize(): Pair<Int, Int> {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val size = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            if (size.x > 0 && size.y > 0) {
                return size.x to size.y
            }
        }
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels.coerceAtLeast(2) to metrics.heightPixels.coerceAtLeast(2)
    }

    /** Detaches capture while preserving the grant's sole VirtualDisplay. */
    override fun stop(): Unit = synchronized(this) {
        virtualDisplay?.surface = null
        outputSurface?.release()
        outputSurface = null
    }

    /** RootEncoder calls release during source changes; session cleanup owns final release. */
    override fun release() = Unit

    override fun isRunning(): Boolean = synchronized(this) { outputSurface != null }

    override fun getOrientationConfig(): OrientationConfig {
        val rotated = rotation == 90 || rotation == 270
        val portrait = height > width
        return OrientationConfig(0, rotated != portrait, OrientationForced.NONE)
    }

    fun close(): Unit = closeInternal(unregisterCallback = true)

    private fun closeInternal(unregisterCallback: Boolean): Unit = synchronized(this) {
        if (closed) return@synchronized
        closed = true
        outputSurface?.release()
        outputSurface = null
        virtualDisplay?.release()
        virtualDisplay = null
        if (unregisterCallback) {
            runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        }
        handlerThread.quitSafely()
    }
}
