package com.ogh.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * YouTube Mobile Live-style floating front-camera preview that floats over charts/apps.
 * Supports free dragging, 1-tap size & circle/box switching, auto-hiding controls,
 * and 1-tap full minimize to a compact side-edge icon.
 */
internal class FloatingFacecamOverlay(
    private val context: Context,
    initialLeft: Float,
    initialTop: Float,
    initialSizeIndex: Int,
    initialCircle: Boolean,
    private val onPrefsChanged: (left: Float, top: Float, sizeIndex: Int, isCircle: Boolean) -> Unit,
    private val onTogglePause: () -> Unit,
    private val onMinimizedChanged: (minimized: Boolean) -> Unit,
) {
    companion object {
        private const val TAG = "FloatingFacecamOverlay"
        private const val TARGET_WIDTH = 640
        private const val TARGET_HEIGHT = 480
        private const val CONTROLS_HIDE_DELAY_MS = 3500L
        private val SIZE_OPTIONS_DP = intArrayOf(96, 128, 168)
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var handlerThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraSurface: Surface? = null

    private var rootContainer: LinearLayout? = null
    private var camFrame: FrameLayout? = null
    private var textureView: TextureView? = null
    private var controlsBar: LinearLayout? = null
    private var shapeBtn: TextView? = null
    private var miniTab: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var sensorOrientation = 270
    private var previewSize = Size(TARGET_WIDTH, TARGET_HEIGHT)
    private var selectedCameraId: String? = null

    private var savedLeft = initialLeft.coerceIn(0.02f, 0.90f)
    private var savedTop = initialTop.coerceIn(0.04f, 0.85f)
    private var sizeIndex = initialSizeIndex.coerceIn(0, SIZE_OPTIONS_DP.lastIndex)
    private var isCircle = initialCircle
    private var controlsVisible = true
    private var snappedRight = savedLeft >= 0.45f

    @Volatile
    var isMinimized: Boolean = false
        private set

    @Volatile
    private var released = false

    private val hideControlsRunnable = Runnable {
        if (!released && !isMinimized) {
            setControlsVisible(false)
        }
    }

    fun start(): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "Overlay permission missing")
            return false
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Camera permission missing")
            return false
        }

        val cameraId = selectCameraId() ?: run {
            Log.w(TAG, "No compatible camera found")
            return false
        }
        selectedCameraId = cameraId

        return runCatching {
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            previewSize = choosePreviewSize(characteristics)

            val thread = HandlerThread("StreamProFloatCam").apply { start() }
            handlerThread = thread
            cameraHandler = Handler(thread.looper)

            runOnMain {
                if (!released) attachOverlayWindow()
            }
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to start floating facecam", error)
            stop()
            false
        }
    }

    fun setMinimized(minimized: Boolean) {
        if (released) return
        runOnMain {
            if (!released && isMinimized != minimized) {
                applyMinimizedState(minimized)
            }
        }
    }

    fun toggleMinimized() {
        setMinimized(!isMinimized)
    }

    fun updateOrientation() {
        if (released || isMinimized) return
        runOnMain {
            val tv = textureView ?: return@runOnMain
            if (tv.width > 0 && tv.height > 0) {
                configureTransform(tv, tv.width, tv.height)
            }
            clampPositionToScreen()
        }
    }

    fun stop() {
        if (released) return
        released = true
        mainHandler.removeCallbacks(hideControlsRunnable)
        closeCamera()

        runOnMain {
            rootContainer?.let { view ->
                runCatching { windowManager.removeView(view) }
            }
            rootContainer = null
            camFrame = null
            textureView = null
            controlsBar = null
            shapeBtn = null
            miniTab = null
            layoutParams = null
        }

        handlerThread?.quitSafely()
        handlerThread = null
        cameraHandler = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlayWindow() {
        val (sw, sh) = screenSize()
        val camPx = dp(SIZE_OPTIONS_DP[sizeIndex])
        val initX = (savedLeft * sw).roundToInt().coerceIn(dp(6), (sw - camPx - dp(6)).coerceAtLeast(dp(6)))
        val initY = (savedTop * sh).roundToInt().coerceIn(dp(28), (sh - camPx - dp(40)).coerceAtLeast(dp(28)))

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // Expanded live camera container
        val frame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(camPx, camPx)
            clipToOutline = true
            elevation = dp(6).toFloat()
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    if (isCircle) {
                        outline.setOval(0, 0, view.width, view.height)
                    } else {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                    }
                }
            }
            foreground = buildCamBorder()
        }

        val tv = TextureView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    if (released || isMinimized) return
                    surface.setDefaultBufferSize(previewSize.width, previewSize.height)
                    configureTransform(this@apply, width, height)
                    openCameraForTexture(surface)
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    if (released || isMinimized) return
                    configureTransform(this@apply, width, height)
                }

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    closeCamera()
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
        frame.addView(tv)

        // Compact auto-hiding controls bar underneath facecam
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.argb(210, 18, 18, 24))
                setStroke(dp(1), Color.argb(140, 255, 255, 255))
                cornerRadius = dp(18).toFloat()
            }
            setPadding(dp(4), dp(3), dp(4), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
            }
        }

        val minBtn = createControlButton("−", "#D84315") {
            applyMinimizedState(true)
        }
        val sizeBtn = createControlButton("⤡", "#6200EA") {
            cycleSize()
        }
        val shpBtn = createControlButton(if (isCircle) "▢" else "◯", "#37474F") {
            toggleShape()
        }
        val pauseBtn = createControlButton("👁", "#455A64") {
            scheduleControlsHide()
            onTogglePause()
        }
        shapeBtn = shpBtn
        bar.addView(minBtn)
        bar.addView(sizeBtn)
        bar.addView(shpBtn)
        bar.addView(pauseBtn)

        // Minimized side-edge tab (YouTube Live style compact icon)
        val tab = TextView(context).apply {
            text = "🎥"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            elevation = dp(6).toFloat()
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(48))
        }

        // Drag & Tap on expanded camera frame
        var downX = 0
        var downY = 0
        var rawDownX = 0f
        var rawDownY = 0f
        var moved = false
        frame.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = params.x
                    downY = params.y
                    rawDownX = event.rawX
                    rawDownY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - rawDownX
                    val dy = event.rawY - rawDownY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        val (curW, curH) = screenSize()
                        val viewW = root.width.coerceAtLeast(dp(SIZE_OPTIONS_DP[sizeIndex]))
                        val viewH = root.height.coerceAtLeast(dp(SIZE_OPTIONS_DP[sizeIndex]))
                        params.x = (downX + dx.roundToInt()).coerceIn(0, (curW - viewW).coerceAtLeast(0))
                        params.y = (downY + dy.roundToInt()).coerceIn(dp(20), (curH - viewH).coerceAtLeast(dp(20)))
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        persistCurrentPosition(params)
                    } else {
                        setControlsVisible(!controlsVisible)
                    }
                    true
                }
                else -> false
            }
        }

        // Drag along edge or 1-tap expand on minimized side tab
        var tabDownX = 0
        var tabDownY = 0
        var tabRawDownX = 0f
        var tabRawDownY = 0f
        var tabMoved = false
        tab.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tabDownX = params.x
                    tabDownY = params.y
                    tabRawDownX = event.rawX
                    tabRawDownY = event.rawY
                    tabMoved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - tabRawDownX
                    val dy = event.rawY - tabRawDownY
                    if (!tabMoved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        tabMoved = true
                    }
                    if (tabMoved) {
                        val (curW, curH) = screenSize()
                        params.x = (tabDownX + dx.roundToInt()).coerceIn(0, (curW - dp(42)).coerceAtLeast(0))
                        params.y = (tabDownY + dy.roundToInt()).coerceIn(dp(36), (curH - dp(84)).coerceAtLeast(dp(36)))
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (tabMoved) {
                        val (curW, curH) = screenSize()
                        snappedRight = (params.x + dp(21)) >= curW / 2
                        params.x = if (snappedRight) (curW - dp(42)).coerceAtLeast(0) else 0
                        savedTop = (params.y.toFloat() / curH).coerceIn(0.04f, 0.85f)
                        updateMiniTabBackground(tab)
                        runCatching { windowManager.updateViewLayout(root, params) }
                        onPrefsChanged(savedLeft, savedTop, sizeIndex, isCircle)
                    } else {
                        applyMinimizedState(false)
                    }
                    true
                }
                else -> false
            }
        }

        root.addView(frame)
        root.addView(bar)
        root.addView(tab)

        runCatching {
            windowManager.addView(root, params)
            rootContainer = root
            camFrame = frame
            textureView = tv
            controlsBar = bar
            miniTab = tab
            layoutParams = params
            scheduleControlsHide()
        }.onFailure { error ->
            Log.e(TAG, "Failed to attach floating facecam window", error)
        }
    }

    private fun createControlButton(symbol: String, hexColor: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = symbol
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(hexColor))
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun buildCamBorder(): GradientDrawable = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setStroke(dp(2), Color.argb(220, 255, 255, 255))
        if (isCircle) {
            shape = GradientDrawable.OVAL
        } else {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
        }
    }

    private fun updateMiniTabBackground(tab: TextView) {
        val r = dp(24).toFloat()
        val radii = if (snappedRight) {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        } else {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }
        tab.background = GradientDrawable().apply {
            setColor(Color.argb(215, 98, 0, 234))
            setStroke(dp(2), Color.WHITE)
            cornerRadii = radii
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        controlsBar?.visibility = if (visible && !isMinimized) View.VISIBLE else View.GONE
        mainHandler.removeCallbacks(hideControlsRunnable)
        if (visible && !isMinimized) {
            scheduleControlsHide()
        }
        val root = rootContainer ?: return
        val params = layoutParams ?: return
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun scheduleControlsHide() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.postDelayed(hideControlsRunnable, CONTROLS_HIDE_DELAY_MS)
    }

    private fun cycleSize() {
        sizeIndex = (sizeIndex + 1) % SIZE_OPTIONS_DP.size
        val camPx = dp(SIZE_OPTIONS_DP[sizeIndex])
        camFrame?.let { frame ->
            frame.layoutParams = LinearLayout.LayoutParams(camPx, camPx)
            frame.requestLayout()
            frame.invalidateOutline()
        }
        clampPositionToScreen()
        scheduleControlsHide()
        onPrefsChanged(savedLeft, savedTop, sizeIndex, isCircle)
    }

    private fun toggleShape() {
        isCircle = !isCircle
        shapeBtn?.text = if (isCircle) "▢" else "◯"
        camFrame?.let { frame ->
            frame.foreground = buildCamBorder()
            frame.invalidateOutline()
        }
        scheduleControlsHide()
        onPrefsChanged(savedLeft, savedTop, sizeIndex, isCircle)
    }

    private fun applyMinimizedState(minimized: Boolean) {
        val root = rootContainer ?: return
        val params = layoutParams ?: return
        val frame = camFrame ?: return
        val bar = controlsBar ?: return
        val tab = miniTab ?: return
        val (sw, sh) = screenSize()

        isMinimized = minimized
        mainHandler.removeCallbacks(hideControlsRunnable)

        if (minimized) {
            persistCurrentPosition(params)
            closeCamera()
            frame.visibility = View.GONE
            bar.visibility = View.GONE
            tab.visibility = View.VISIBLE

            snappedRight = savedLeft >= 0.45f
            updateMiniTabBackground(tab)
            params.x = if (snappedRight) (sw - dp(42)).coerceAtLeast(0) else 0
            params.y = (savedTop * sh).roundToInt().coerceIn(dp(36), (sh - dp(84)).coerceAtLeast(dp(36)))
            runCatching { windowManager.updateViewLayout(root, params) }
        } else {
            val camPx = dp(SIZE_OPTIONS_DP[sizeIndex])
            tab.visibility = View.GONE
            frame.visibility = View.VISIBLE
            controlsVisible = true
            bar.visibility = View.VISIBLE

            params.x = (savedLeft * sw).roundToInt().coerceIn(dp(6), (sw - camPx - dp(6)).coerceAtLeast(dp(6)))
            params.y = (savedTop * sh).roundToInt().coerceIn(dp(24), (sh - camPx - dp(40)).coerceAtLeast(dp(24)))
            runCatching { windowManager.updateViewLayout(root, params) }

            val tv = textureView
            if (tv != null && tv.isAvailable) {
                val st = tv.surfaceTexture
                if (st != null) {
                    st.setDefaultBufferSize(previewSize.width, previewSize.height)
                    if (tv.width > 0 && tv.height > 0) configureTransform(tv, tv.width, tv.height)
                    openCameraForTexture(st)
                }
            }
            scheduleControlsHide()
        }
        onMinimizedChanged(minimized)
    }

    private fun persistCurrentPosition(params: WindowManager.LayoutParams) {
        val (sw, sh) = screenSize()
        savedLeft = (params.x.toFloat() / sw).coerceIn(0.01f, 0.90f)
        savedTop = (params.y.toFloat() / sh).coerceIn(0.02f, 0.88f)
        onPrefsChanged(savedLeft, savedTop, sizeIndex, isCircle)
    }

    private fun clampPositionToScreen() {
        val root = rootContainer ?: return
        val params = layoutParams ?: return
        val (sw, sh) = screenSize()
        if (isMinimized) {
            params.x = if (snappedRight) (sw - dp(42)).coerceAtLeast(0) else 0
            params.y = params.y.coerceIn(dp(36), (sh - dp(84)).coerceAtLeast(dp(36)))
        } else {
            val camPx = dp(SIZE_OPTIONS_DP[sizeIndex])
            params.x = params.x.coerceIn(0, (sw - camPx).coerceAtLeast(0))
            params.y = params.y.coerceIn(dp(20), (sh - camPx).coerceAtLeast(dp(20)))
        }
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun configureTransform(tv: TextureView, viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rotation = currentDisplayRotation()
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = max(
                viewHeight.toFloat() / previewSize.height,
                viewWidth.toFloat() / previewSize.width,
            )
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
        } else {
            val swap = sensorOrientation == 90 || sensorOrientation == 270
            val uprightW = (if (swap) previewSize.height else previewSize.width).toFloat()
            val uprightH = (if (swap) previewSize.width else previewSize.height).toFloat()
            val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
            val camRatio = uprightW / uprightH
            val sx = if (camRatio > viewRatio) camRatio / viewRatio else 1f
            val sy = if (viewRatio > camRatio) viewRatio / camRatio else 1f
            matrix.setScale(sx, sy, centerX, centerY)
            if (rotation == Surface.ROTATION_180) {
                matrix.postRotate(180f, centerX, centerY)
            }
        }
        tv.setTransform(matrix)
    }

    @SuppressLint("MissingPermission")
    private fun openCameraForTexture(surfaceTexture: SurfaceTexture) {
        val cameraId = selectedCameraId ?: return
        val handler = cameraHandler ?: return
        if (released || isMinimized) return
        closeCamera()

        val targetSurface = Surface(surfaceTexture)
        cameraSurface = targetSurface

        runCatching {
            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (released || isMinimized) {
                            device.close()
                            return
                        }
                        cameraDevice = device
                        createPreviewSession(device, targetSurface, handler)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (cameraDevice === device) cameraDevice = null
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        Log.e(TAG, "Floating camera error: $error")
                        device.close()
                        if (cameraDevice === device) cameraDevice = null
                    }
                },
                handler,
            )
        }.onFailure { error ->
            Log.e(TAG, "Failed to open floating camera", error)
        }
    }

    @Suppress("DEPRECATION")
    private fun createPreviewSession(
        device: CameraDevice,
        targetSurface: Surface,
        handler: Handler,
    ) {
        if (released || isMinimized || !targetSurface.isValid) return
        runCatching {
            val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(targetSurface)
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                )
            }
            device.createCaptureSession(
                listOf(targetSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (released || isMinimized) {
                            session.close()
                            return
                        }
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(requestBuilder.build(), null, handler)
                        }.onFailure { error ->
                            Log.e(TAG, "Failed to start floating camera repeating request", error)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Floating camera session config failed")
                    }
                },
                handler,
            )
        }.onFailure { error ->
            Log.e(TAG, "Failed to create floating camera session", error)
        }
    }

    private fun closeCamera() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { cameraSurface?.release() }
        cameraSurface = null
    }

    private fun selectCameraId(): String? = runCatching {
        val ids = cameraManager.cameraIdList
        ids.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: ids.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
    }.getOrNull()

    private fun choosePreviewSize(characteristics: CameraCharacteristics): Size {
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            ?.filter { it.width >= 320 && it.height >= 240 }
            .orEmpty()
        if (sizes.isEmpty()) return Size(TARGET_WIDTH, TARGET_HEIGHT)
        return sizes.minByOrNull { size ->
            abs(size.width - TARGET_WIDTH) + abs(size.height - TARGET_HEIGHT)
        } ?: Size(TARGET_WIDTH, TARGET_HEIGHT)
    }

    private fun currentDisplayRotation(): Int {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val metrics = DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).roundToInt()
}
