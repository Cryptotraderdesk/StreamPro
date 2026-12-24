package com.ogh.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import kotlin.math.roundToInt
import androidx.core.content.ContextCompat
import com.ogh.shared.domain.BothLayout
import com.pedro.encoder.input.gl.render.filters.BaseFilterRender
import com.pedro.encoder.utils.gl.GlUtil
import com.pedro.library.view.GlInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

/**
 * Lightweight GPU filter for Screen-only mode that trims the top Android status bar
 * (clock/network/battery) edge-to-edge without adding any black borders.
 */
internal class ScreenCleanCropFilterRender(
    private val topCropFraction: Float = 0.044f,
) : BaseFilterRender() {

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = aPosition;
                vTextureCoord = aTextureCoord.xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uSampler;
            uniform float uTopCrop;
            varying vec2 vTextureCoord;
            void main() {
                float yFromTop = 1.0 - vTextureCoord.y;
                float mappedYFromTop = clamp(uTopCrop + yFromTop * (1.0 - uTopCrop), 0.0, 1.0);
                gl_FragColor = texture2D(uSampler, vec2(vTextureCoord.x, 1.0 - mappedYFromTop));
            }
        """

        private val QUAD_DATA = floatArrayOf(
            -1f, -1f, 0f, 0f, 0f,
             1f, -1f, 0f, 1f, 0f,
            -1f,  1f, 0f, 0f, 1f,
             1f,  1f, 0f, 1f, 1f,
        )
    }

    private val quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_DATA.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_DATA)
            position(0)
        }

    private var program = -1
    private var aPositionHandle = -1
    private var aTextureHandle = -1
    private var uSamplerHandle = -1
    private var uTopCropHandle = -1

    override fun initGlFilter(context: Context?) {
        program = GlUtil.createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
        uSamplerHandle = GLES20.glGetUniformLocation(program, "uSampler")
        uTopCropHandle = GLES20.glGetUniformLocation(program, "uTopCrop")
    }

    override fun drawFilter() {
        GLES20.glUseProgram(program)

        quadBuffer.position(0)
        GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false, 20, quadBuffer)
        GLES20.glEnableVertexAttribArray(aPositionHandle)

        quadBuffer.position(3)
        GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false, 20, quadBuffer)
        GLES20.glEnableVertexAttribArray(aTextureHandle)

        GLES20.glUniform1i(uSamplerHandle, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previousTexId)

        GLES20.glUniform1f(uTopCropHandle, topCropFraction.coerceIn(0f, 0.12f))
    }

    override fun disableResources() {
        GLES20.glDisableVertexAttribArray(aPositionHandle)
        GLES20.glDisableVertexAttribArray(aTextureHandle)
    }

    override fun release() {
        if (program != -1) {
            GLES20.glDeleteProgram(program)
            program = -1
        }
    }
}

/**
 * Custom OpenGL ES GPU composer that merges Screen capture + Camera2 directly inside
 * RootEncoder's video pipeline, so Single-App capture always includes the camera with
 * zero black borders across Top-Bottom Split, Side-by-Side (SBS), and PiP layouts.
 */
internal class CameraPipFilterRender(
    private val onSurfaceReady: (SurfaceTexture, Surface) -> Unit,
) : BaseFilterRender() {

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = aPosition;
                vTextureCoord = aTextureCoord.xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;

            uniform sampler2D uSampler;
            uniform samplerExternalOES uCamTex;
            uniform mat4 uCamMatrix;
            uniform int uLayoutMode;
            uniform float uSplitRatio;
            uniform float uTopCrop;
            uniform vec4 uPipRect;
            uniform vec2 uPipPixelSize;
            uniform vec2 uCropScale;
            uniform int uCamRotation;
            uniform int uCamReady;

            varying vec2 vTextureCoord;

            vec4 sampleCamera(float u, float vFromTop) {
                vec2 localUv = vec2(u, 1.0 - vFromTop);
                localUv = (localUv - 0.5) * uCropScale + 0.5;

                vec2 rotUv;
                if (uCamRotation == 90) {
                    rotUv = vec2(1.0 - localUv.y, localUv.x);
                } else if (uCamRotation == 180) {
                    rotUv = vec2(1.0 - localUv.x, 1.0 - localUv.y);
                } else if (uCamRotation == 270) {
                    rotUv = vec2(localUv.y, 1.0 - localUv.x);
                } else {
                    rotUv = localUv;
                }

                vec2 camUv = (uCamMatrix * vec4(rotUv, 0.0, 1.0)).xy;
                return texture2D(uCamTex, camUv);
            }

            vec4 sampleScreenCropped(float sx, float syFromTop) {
                float mappedYFromTop = clamp(uTopCrop + syFromTop * (1.0 - uTopCrop), 0.0, 1.0);
                return texture2D(uSampler, vec2(clamp(sx, 0.0, 1.0), 1.0 - mappedYFromTop));
            }

            void main() {
                float x = vTextureCoord.x;
                float yFromTop = 1.0 - vTextureCoord.y;

                if (uLayoutMode == 0) {
                    // Top-Bottom Split (full-width edge-to-edge, zero border, 1:1 unstretched chart)
                    if (yFromTop < uSplitRatio) {
                        float srcYFromTop = clamp(uTopCrop + yFromTop, 0.0, 1.0);
                        gl_FragColor = texture2D(uSampler, vec2(x, 1.0 - srcYFromTop));
                    } else {
                        if (uCamReady == 0) {
                            gl_FragColor = vec4(0.05, 0.05, 0.07, 1.0);
                            return;
                        }
                        float camV = (yFromTop - uSplitRatio) / max(1.0 - uSplitRatio, 0.01);
                        gl_FragColor = sampleCamera(x, camV);
                    }
                    return;
                }

                if (uLayoutMode == 1) {
                    // Side-by-Side (SBS): Left = Screen, Right = Camera (full-height edge-to-edge)
                    if (x < uSplitRatio) {
                        float paneU = x / max(uSplitRatio, 0.01);
                        float srcX = 0.5 + (paneU - 0.5) * uSplitRatio;
                        gl_FragColor = sampleScreenCropped(srcX, yFromTop);
                    } else {
                        if (uCamReady == 0) {
                            gl_FragColor = vec4(0.05, 0.05, 0.07, 1.0);
                            return;
                        }
                        float camU = (x - uSplitRatio) / max(1.0 - uSplitRatio, 0.01);
                        gl_FragColor = sampleCamera(camU, yFromTop);
                    }
                    return;
                }

                // PiP Overlay mode (full-screen screen + rounded corner camera)
                vec4 bg = sampleScreenCropped(x, yFromTop);
                if (uCamReady == 0) {
                    gl_FragColor = bg;
                    return;
                }

                float u = (x - uPipRect.x) / uPipRect.z;
                float vFromTop = (yFromTop - uPipRect.y) / uPipRect.w;

                if (u < 0.0 || u > 1.0 || vFromTop < 0.0 || vFromTop > 1.0) {
                    gl_FragColor = bg;
                    return;
                }

                vec2 p = vec2(u, vFromTop) * uPipPixelSize;
                vec2 halfSize = uPipPixelSize * 0.5;
                float radius = min(halfSize.x, halfSize.y) * 0.14;
                vec2 q = abs(p - halfSize) - (halfSize - vec2(radius));
                float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
                if (dist > 0.0) {
                    gl_FragColor = bg;
                    return;
                }

                vec4 camColor = sampleCamera(u, vFromTop);
                if (dist > -2.5) {
                    gl_FragColor = mix(camColor, vec4(1.0, 1.0, 1.0, 1.0), 0.7);
                } else {
                    gl_FragColor = camColor;
                }
            }
        """

        private val QUAD_DATA = floatArrayOf(
            -1f, -1f, 0f, 0f, 0f,
             1f, -1f, 0f, 1f, 0f,
            -1f,  1f, 0f, 0f, 1f,
             1f,  1f, 0f, 1f, 1f,
        )
    }

    private val quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_DATA.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_DATA)
            position(0)
        }

    private val camTexId = intArrayOf(-1)
    private val camMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    private var program = -1
    private var aPositionHandle = -1
    private var aTextureHandle = -1
    private var uSamplerHandle = -1
    private var uCamTexHandle = -1
    private var uCamMatrixHandle = -1
    private var uLayoutModeHandle = -1
    private var uSplitRatioHandle = -1
    private var uTopCropHandle = -1
    private var uPipRectHandle = -1
    private var uPipPixelSizeHandle = -1
    private var uCropScaleHandle = -1
    private var uCamRotationHandle = -1
    private var uCamReadyHandle = -1

    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null

    @Volatile private var frameReady = false
    @Volatile private var layoutMode = 0 // 0 = SPLIT, 1 = SBS, 2 = PIP
    @Volatile private var splitRatio = 0.56f
    @Volatile private var topCrop = 0.044f
    @Volatile private var pipLeft = 0.69f
    @Volatile private var pipTop = 0.74f
    @Volatile private var pipWidth = 0.28f
    @Volatile private var pipHeight = 0.22f
    @Volatile private var camRotationDegrees = 270
    @Volatile private var camPreviewWidth = 1280
    @Volatile private var camPreviewHeight = 720

    fun updateLayout(layout: BothLayout, ratio: Float) {
        layoutMode = when (layout) {
            BothLayout.SPLIT -> 0
            BothLayout.SBS -> 1
            BothLayout.PIP -> 2
        }
        splitRatio = ratio.coerceIn(0.32f, 0.72f)
    }

    fun updateRect(left: Float, top: Float, width: Float, height: Float) {
        pipWidth = width.coerceIn(0.12f, 0.75f)
        pipHeight = height.coerceIn(0.12f, 0.75f)
        pipLeft = left.coerceIn(0.01f, (0.99f - pipWidth).coerceAtLeast(0.01f))
        pipTop = top.coerceIn(0.01f, (0.99f - pipHeight).coerceAtLeast(0.01f))
    }

    fun updateCameraConfig(rotationDegrees: Int, previewWidth: Int, previewHeight: Int) {
        camRotationDegrees = ((rotationDegrees % 360) + 360) % 360
        camPreviewWidth = previewWidth.coerceAtLeast(1)
        camPreviewHeight = previewHeight.coerceAtLeast(1)
    }

    override fun initGlFilter(context: Context?) {
        program = GlUtil.createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
        uSamplerHandle = GLES20.glGetUniformLocation(program, "uSampler")
        uCamTexHandle = GLES20.glGetUniformLocation(program, "uCamTex")
        uCamMatrixHandle = GLES20.glGetUniformLocation(program, "uCamMatrix")
        uLayoutModeHandle = GLES20.glGetUniformLocation(program, "uLayoutMode")
        uSplitRatioHandle = GLES20.glGetUniformLocation(program, "uSplitRatio")
        uTopCropHandle = GLES20.glGetUniformLocation(program, "uTopCrop")
        uPipRectHandle = GLES20.glGetUniformLocation(program, "uPipRect")
        uPipPixelSizeHandle = GLES20.glGetUniformLocation(program, "uPipPixelSize")
        uCropScaleHandle = GLES20.glGetUniformLocation(program, "uCropScale")
        uCamRotationHandle = GLES20.glGetUniformLocation(program, "uCamRotation")
        uCamReadyHandle = GLES20.glGetUniformLocation(program, "uCamReady")

        GlUtil.createExternalTextures(1, camTexId, 0)
        val st = SurfaceTexture(camTexId[0]).apply {
            setDefaultBufferSize(camPreviewWidth, camPreviewHeight)
            setOnFrameAvailableListener { frameReady = true }
        }
        val surf = Surface(st)
        surfaceTexture = st
        surface = surf

        Handler(Looper.getMainLooper()).post {
            onSurfaceReady(st, surf)
        }
    }

    override fun drawFilter() {
        surfaceTexture?.let { st ->
            runCatching {
                st.updateTexImage()
                st.getTransformMatrix(camMatrix)
            }
        }

        GLES20.glUseProgram(program)

        quadBuffer.position(0)
        GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false, 20, quadBuffer)
        GLES20.glEnableVertexAttribArray(aPositionHandle)

        quadBuffer.position(3)
        GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false, 20, quadBuffer)
        GLES20.glEnableVertexAttribArray(aTextureHandle)

        GLES20.glUniform1i(uSamplerHandle, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previousTexId)

        GLES20.glUniform1i(uCamTexHandle, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTexId[0])

        GLES20.glUniformMatrix4fv(uCamMatrixHandle, 1, false, camMatrix, 0)

        val currentLayout = layoutMode
        val currentSplit = splitRatio
        GLES20.glUniform1i(uLayoutModeHandle, currentLayout)
        GLES20.glUniform1f(uSplitRatioHandle, currentSplit)
        GLES20.glUniform1f(uTopCropHandle, topCrop)
        GLES20.glUniform1i(uCamReadyHandle, if (frameReady) 1 else 0)

        val halAlreadyRotated = abs(camMatrix[1]) > 0.5f || abs(camMatrix[4]) > 0.5f
        val effectiveRotation = if (halAlreadyRotated) 0 else camRotationDegrees

        val canvasW = getWidth().coerceAtLeast(1).toFloat()
        val canvasH = getHeight().coerceAtLeast(1).toFloat()
        val boxW: Float
        val boxH: Float
        when (currentLayout) {
            0 -> {
                boxW = canvasW
                boxH = ((1f - currentSplit) * canvasH).coerceAtLeast(1f)
            }
            1 -> {
                boxW = ((1f - currentSplit) * canvasW).coerceAtLeast(1f)
                boxH = canvasH
            }
            else -> {
                boxW = (pipWidth * canvasW).coerceAtLeast(1f)
                boxH = (pipHeight * canvasH).coerceAtLeast(1f)
            }
        }

        val rotated90 = effectiveRotation == 90 || effectiveRotation == 270
        val camW = (if (rotated90) camPreviewHeight else camPreviewWidth).toFloat()
        val camH = (if (rotated90) camPreviewWidth else camPreviewHeight).toFloat()
        val camAspect = camW / camH
        val boxAspect = boxW / boxH

        val scaleU: Float
        val scaleV: Float
        if (camAspect > boxAspect) {
            scaleU = boxAspect / camAspect
            scaleV = 1f
        } else {
            scaleU = 1f
            scaleV = camAspect / boxAspect
        }

        GLES20.glUniform4f(uPipRectHandle, pipLeft, pipTop, pipWidth, pipHeight)
        GLES20.glUniform2f(uPipPixelSizeHandle, boxW, boxH)
        GLES20.glUniform2f(uCropScaleHandle, scaleU, scaleV)
        GLES20.glUniform1i(uCamRotationHandle, effectiveRotation)
    }

    override fun disableResources() {
        GLES20.glDisableVertexAttribArray(aPositionHandle)
        GLES20.glDisableVertexAttribArray(aTextureHandle)
    }

    override fun release() {
        if (program != -1) {
            GLES20.glDeleteProgram(program)
            program = -1
        }
        if (camTexId[0] != -1) {
            GLES20.glDeleteTextures(1, camTexId, 0)
            camTexId[0] = -1
        }
        runCatching { surface?.release() }
        surface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        frameReady = false
    }
}

/**
 * GPU-composited Camera2 overlay drawn directly onto RootEncoder's OpenGL pipeline
 * via [CameraPipFilterRender], ensuring Screen + Camera render together inside
 * Single-App AND Entire-Screen capture with zero black borders.
 */
internal class CameraPipOverlay(
    private val context: Context,
    private val glInterface: GlInterface,
    private val streamWidth: Int,
    private val streamHeight: Int,
    private val initialLayout: BothLayout = BothLayout.SPLIT,
    private val initialSplitRatio: Float = 0.56f,
) {
    companion object {
        private const val TAG = "CameraPipOverlay"
        private const val TARGET_WIDTH = 1280
        private const val TARGET_HEIGHT = 720
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var handlerThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var pipFilter: CameraPipFilterRender? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var sensorOrientation = 270
    private var isFrontCamera = true
    private var previewSize = Size(TARGET_WIDTH, TARGET_HEIGHT)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var localPreviewContainer: FrameLayout? = null
    private var localPreviewSurface: Surface? = null
    private var activeCameraId: String? = null
    private var activeGlSurface: Surface? = null

    @Volatile
    private var released = false

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Cannot start PiP camera without CAMERA permission")
            return false
        }

        val cameraId = selectCameraId() ?: run {
            Log.w(TAG, "No compatible camera found for PiP overlay")
            return false
        }

        return runCatching {
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            isFrontCamera = characteristics.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT

            previewSize = choosePreviewSize(characteristics)
            val thread = HandlerThread("StreamProPipCam").apply { start() }
            handlerThread = thread
            cameraHandler = Handler(thread.looper)

            activeCameraId = cameraId
            attachLocalFloatingPreview()
            val filter = CameraPipFilterRender { surfaceTexture, targetSurface ->
                if (released) return@CameraPipFilterRender
                surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
                activeGlSurface = targetSurface
                openCamera(cameraId, targetSurface)
            }.apply {
                updateLayout(initialLayout, initialSplitRatio)
                applyLayout(this)
            }

            pipFilter = filter
            glInterface.addFilter(filter)
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to start PiP camera overlay", error)
            stop()
            false
        }
    }

    fun updateLayout(layout: BothLayout, splitRatio: Float) {
        if (released) return
        pipFilter?.updateLayout(layout, splitRatio)
    }

    fun updateRect(left: Float, top: Float, width: Float, height: Float) {
        if (released) return
        pipFilter?.updateRect(left, top, width, height)
    }

    fun updateOrientation() {
        val filter = pipFilter ?: return
        if (released) return
        runCatching { applyRotation(filter) }
    }

    fun stop() {
        if (released) return
        released = true

        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        detachLocalFloatingPreview()
        pipFilter?.let { filter ->
            runCatching { glInterface.removeFilter(filter) }
        }
        pipFilter = null

        handlerThread?.quitSafely()
        handlerThread = null
        cameraHandler = null
    }

    private fun applyLayout(filter: CameraPipFilterRender) {
        val isPortraitStream = streamHeight >= streamWidth
        if (isPortraitStream) {
            filter.updateRect(left = 0.69f, top = 0.74f, width = 0.28f, height = 0.21f)
        } else {
            filter.updateRect(left = 0.77f, top = 0.68f, width = 0.20f, height = 0.27f)
        }
        applyRotation(filter)
    }

    private fun applyRotation(filter: CameraPipFilterRender) {
        val displayDegrees = currentDisplayRotationDegrees()
        val cwRotation = if (isFrontCamera) {
            (sensorOrientation + displayDegrees) % 360
        } else {
            (sensorOrientation - displayDegrees + 360) % 360
        }
        filter.updateCameraConfig(cwRotation, previewSize.width, previewSize.height)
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
            ?.filter { it.width >= 640 && it.height >= 480 }
            .orEmpty()
        if (sizes.isEmpty()) return Size(640, 480)
        return sizes.minByOrNull { size ->
            abs(size.width - TARGET_WIDTH) + abs(size.height - TARGET_HEIGHT)
        } ?: Size(640, 480)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(cameraId: String, targetSurface: Surface) {
        val handler = cameraHandler ?: return
        runCatching {
            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (released) {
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
                        Log.e(TAG, "PiP camera device error: $error")
                        device.close()
                        if (cameraDevice === device) cameraDevice = null
                    }
                },
                handler,
            )
        }.onFailure { error ->
            Log.e(TAG, "Failed to open PiP camera", error)
        }
    }

    @Suppress("DEPRECATION")
    private fun createPreviewSession(
        device: CameraDevice,
        targetSurface: Surface,
        handler: Handler,
    ) {
        if (released || !targetSurface.isValid) return
        runCatching {
            val targets = buildList {
                add(targetSurface)
                localPreviewSurface?.takeIf { it.isValid }?.let { add(it) }
            }
            val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                targets.forEach { addTarget(it) }
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                )
            }
            device.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (released) {
                            session.close()
                            return
                        }
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(requestBuilder.build(), null, handler)
                        }.onFailure { error ->
                            Log.e(TAG, "Failed to start PiP camera repeating request", error)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "PiP camera capture session configuration failed")
                    }
                },
                handler,
            )
        }.onFailure { error ->
            Log.e(TAG, "Failed to create PiP camera session", error)
        }
    }

    private fun currentDisplayRotationDegrees(): Int {
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val rotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
            ?: Surface.ROTATION_0
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun attachLocalFloatingPreview() {
        if (!Settings.canDrawOverlays(context)) return
        mainHandler.post {
            if (released || localPreviewContainer != null) return@post
            runCatching {
                val density = context.resources.displayMetrics.density
                val boxW = (104 * density).roundToInt()
                val boxH = (138 * density).roundToInt()
                val pad = (2 * density).roundToInt()

                val textureView = TextureView(context).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    )
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                            st.setDefaultBufferSize(previewSize.width, previewSize.height)
                            localPreviewSurface?.release()
                            localPreviewSurface = Surface(st)
                            val dev = cameraDevice
                            val glSurf = activeGlSurface
                            val handler = cameraHandler
                            if (!released && dev != null && glSurf != null && glSurf.isValid && handler != null) {
                                handler.post {
                                    runCatching { captureSession?.close() }
                                    captureSession = null
                                    createPreviewSession(dev, glSurf, handler)
                                }
                            }
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            localPreviewSurface?.release()
                            localPreviewSurface = null
                            return true
                        }
                    }
                }

                val container = FrameLayout(context).apply {
                    setPadding(pad, pad, pad, pad)
                    background = GradientDrawable().apply {
                        setColor(Color.BLACK)
                        cornerRadius = 14f * density
                        setStroke(pad, Color.argb(180, 255, 255, 255))
                    }
                    clipToOutline = true
                    addView(textureView)
                }

                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }
                val params = WindowManager.LayoutParams(
                    boxW,
                    boxH,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = (context.resources.displayMetrics.widthPixels - boxW - (12 * density).roundToInt()).coerceAtLeast(0)
                    y = (context.resources.displayMetrics.heightPixels - boxH - (120 * density).roundToInt()).coerceAtLeast(0)
                }

                var startX = 0
                var startY = 0
                var downX = 0f
                var downY = 0f
                container.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            startX = params.x
                            startY = params.y
                            downX = event.rawX
                            downY = event.rawY
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            params.x = (startX + (event.rawX - downX)).roundToInt()
                            params.y = (startY + (event.rawY - downY)).roundToInt()
                            runCatching { windowManager.updateViewLayout(container, params) }
                            true
                        }
                        else -> false
                    }
                }

                windowManager.addView(container, params)
                localPreviewContainer = container
            }.onFailure { err ->
                Log.w(TAG, "Local floating preview skipped: ${err.message}")
            }
        }
    }

    private fun detachLocalFloatingPreview() {
        mainHandler.post {
            localPreviewContainer?.let { view ->
                runCatching { windowManager.removeView(view) }
            }
            localPreviewContainer = null
            runCatching { localPreviewSurface?.release() }
            localPreviewSurface = null
        }
    }
}
