package com.ogh.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix as AndroidMatrix
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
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
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.ogh.shared.domain.BothLayout
import com.pedro.encoder.input.gl.render.filters.BaseFilterRender
import com.pedro.encoder.utils.gl.GlUtil
import com.pedro.library.view.GlInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lightweight GPU filter for Screen-only mode that maps the exact user-selected
 * 9:16 or 16:9 capture area (uAreaRect) edge-to-edge onto the stream with zero black borders.
 */
internal class ScreenCleanCropFilterRender(
    initialLeft: Float = 0f,
    initialTop: Float = 0.044f,
    initialWidth: Float = 1f,
    initialHeight: Float = 0.956f,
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
            uniform vec4 uAreaRect;
            varying vec2 vTextureCoord;
            void main() {
                float x = vTextureCoord.x;
                float yFromTop = 1.0 - vTextureCoord.y;
                float sx = clamp(uAreaRect.x + x * uAreaRect.z, 0.0, 1.0);
                float syFromTop = clamp(uAreaRect.y + yFromTop * uAreaRect.w, 0.0, 1.0);
                gl_FragColor = texture2D(uSampler, vec2(sx, 1.0 - syFromTop));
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
    private var uAreaRectHandle = -1

    @Volatile private var areaLeft = initialLeft
    @Volatile private var areaTop = initialTop
    @Volatile private var areaWidth = initialWidth
    @Volatile private var areaHeight = initialHeight

    fun updateArea(left: Float, top: Float, width: Float, height: Float) {
        val w = width.coerceIn(0.15f, 1f)
        val h = height.coerceIn(0.15f, 1f)
        areaWidth = w
        areaHeight = h
        areaLeft = left.coerceIn(0f, (1f - w).coerceAtLeast(0f))
        areaTop = top.coerceIn(0f, (1f - h).coerceAtLeast(0f))
    }

    override fun initGlFilter(context: Context?) {
        program = GlUtil.createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
        uSamplerHandle = GLES20.glGetUniformLocation(program, "uSampler")
        uAreaRectHandle = GLES20.glGetUniformLocation(program, "uAreaRect")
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

        GLES20.glUniform4f(uAreaRectHandle, areaLeft, areaTop, areaWidth, areaHeight)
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
 * Custom OpenGL ES GPU composer that merges Screen capture (with exact 9:16 or 16:9 uAreaRect)
 * + Camera2 directly inside RootEncoder's video pipeline, supporting variable draggable/resizable
 * PiP (circle or rounded rect), Top-Bottom Split, and Side-by-Side (SBS) with zero black borders.
 */
internal class CameraPipFilterRender(
    private val fallbackStreamWidth: Int = 720,
    private val fallbackStreamHeight: Int = 1280,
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
            uniform vec4 uAreaRect;
            uniform vec4 uPipRect;
            uniform vec2 uPipPixelSize;
            uniform vec2 uCropScale;
            uniform int uCamRotation;
            uniform int uCamReady;
            uniform int uPipCircle;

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

            vec4 sampleScreenArea(float ax, float ayFromTop) {
                float sx = clamp(uAreaRect.x + ax * uAreaRect.z, 0.0, 1.0);
                float syFromTop = clamp(uAreaRect.y + ayFromTop * uAreaRect.w, 0.0, 1.0);
                return texture2D(uSampler, vec2(sx, 1.0 - syFromTop));
            }

            void main() {
                float x = vTextureCoord.x;
                float yFromTop = 1.0 - vTextureCoord.y;

                if (uLayoutMode == 0) {
                    // Top-Bottom Split (edge-to-edge, unstretched 1:1 crop of selected area)
                    if (yFromTop < uSplitRatio) {
                        gl_FragColor = sampleScreenArea(x, yFromTop);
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
                    // Side-by-Side (SBS): Left = Screen, Right = Camera (edge-to-edge)
                    if (x < uSplitRatio) {
                        float paneU = x / max(uSplitRatio, 0.01);
                        float ax = 0.5 + (paneU - 0.5) * uSplitRatio;
                        gl_FragColor = sampleScreenArea(ax, yFromTop);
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

                // Variable Draggable/Resizable PiP Overlay mode
                vec4 bg = sampleScreenArea(x, yFromTop);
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
                float dist;
                if (uPipCircle == 1) {
                    float radius = min(halfSize.x, halfSize.y);
                    dist = length(p - halfSize) - radius;
                } else {
                    float radius = min(halfSize.x, halfSize.y) * 0.14;
                    vec2 q = abs(p - halfSize) - (halfSize - vec2(radius));
                    dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
                }
                if (dist > 0.0) {
                    gl_FragColor = bg;
                    return;
                }

                vec4 camColor = sampleCamera(u, vFromTop);
                if (dist > -3.0) {
                    gl_FragColor = mix(camColor, vec4(1.0, 1.0, 1.0, 1.0), 0.8);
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
    private var uAreaRectHandle = -1
    private var uPipRectHandle = -1
    private var uPipPixelSizeHandle = -1
    private var uCropScaleHandle = -1
    private var uCamRotationHandle = -1
    private var uCamReadyHandle = -1
    private var uPipCircleHandle = -1

    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null

    @Volatile private var frameReady = false
    @Volatile private var layoutMode = 2 // 0 = SPLIT, 1 = SBS, 2 = PIP
    @Volatile private var splitRatio = 0.56f
    @Volatile private var areaLeft = 0f
    @Volatile private var areaTop = 0.044f
    @Volatile private var areaWidth = 1f
    @Volatile private var areaHeight = 0.956f
    @Volatile private var pipLeft = 0.66f
    @Volatile private var pipTop = 0.68f
    @Volatile private var pipWidth = 0.30f
    @Volatile private var pipHeight = 0.22f
    @Volatile private var pipCircle = true
    @Volatile private var camRotationDegrees = 270
    @Volatile private var camPreviewWidth = 1280
    @Volatile private var camPreviewHeight = 720

    fun updateArea(left: Float, top: Float, width: Float, height: Float) {
        val w = width.coerceIn(0.15f, 1f)
        val h = height.coerceIn(0.15f, 1f)
        areaWidth = w
        areaHeight = h
        areaLeft = left.coerceIn(0f, (1f - w).coerceAtLeast(0f))
        areaTop = top.coerceIn(0f, (1f - h).coerceAtLeast(0f))
    }

    fun updateLayout(layout: BothLayout, ratio: Float) {
        layoutMode = when (layout) {
            BothLayout.SPLIT -> 0
            BothLayout.SBS -> 1
            BothLayout.PIP -> 2
        }
        splitRatio = ratio.coerceIn(0.32f, 0.72f)
    }

    fun updateRect(left: Float, top: Float, width: Float, height: Float, isCircle: Boolean = pipCircle) {
        pipWidth = width.coerceIn(0.12f, 0.75f)
        pipHeight = height.coerceIn(0.10f, 0.75f)
        pipLeft = left.coerceIn(0.0f, (1.0f - pipWidth).coerceAtLeast(0.0f))
        pipTop = top.coerceIn(0.0f, (1.0f - pipHeight).coerceAtLeast(0.0f))
        pipCircle = isCircle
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
        uAreaRectHandle = GLES20.glGetUniformLocation(program, "uAreaRect")
        uPipRectHandle = GLES20.glGetUniformLocation(program, "uPipRect")
        uPipPixelSizeHandle = GLES20.glGetUniformLocation(program, "uPipPixelSize")
        uCropScaleHandle = GLES20.glGetUniformLocation(program, "uCropScale")
        uCamRotationHandle = GLES20.glGetUniformLocation(program, "uCamRotation")
        uCamReadyHandle = GLES20.glGetUniformLocation(program, "uCamReady")
        uPipCircleHandle = GLES20.glGetUniformLocation(program, "uPipCircle")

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
        GLES20.glUniform4f(uAreaRectHandle, areaLeft, areaTop, areaWidth, areaHeight)
        GLES20.glUniform1i(uCamReadyHandle, if (frameReady) 1 else 0)
        GLES20.glUniform1i(uPipCircleHandle, if (pipCircle) 1 else 0)

        val halAlreadyRotated = abs(camMatrix[1]) > 0.5f || abs(camMatrix[4]) > 0.5f
        val effectiveRotation = if (halAlreadyRotated) 0 else camRotationDegrees

        val canvasW = getWidth().takeIf { it > 0 }?.toFloat()
            ?: fallbackStreamWidth.coerceAtLeast(1).toFloat()
        val canvasH = getHeight().takeIf { it > 0 }?.toFloat()
            ?: fallbackStreamHeight.coerceAtLeast(1).toFloat()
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

        val camW: Float
        val camH: Float
        if (halAlreadyRotated) {
            camW = camPreviewHeight.toFloat() * abs(camMatrix[1]).coerceIn(0.1f, 1f)
            camH = camPreviewWidth.toFloat() * abs(camMatrix[4]).coerceIn(0.1f, 1f)
        } else if (effectiveRotation == 90 || effectiveRotation == 270) {
            camW = camPreviewHeight.toFloat() * abs(camMatrix[5]).coerceIn(0.1f, 1f)
            camH = camPreviewWidth.toFloat() * abs(camMatrix[0]).coerceIn(0.1f, 1f)
        } else {
            camW = camPreviewWidth.toFloat() * abs(camMatrix[0]).coerceIn(0.1f, 1f)
            camH = camPreviewHeight.toFloat() * abs(camMatrix[5]).coerceIn(0.1f, 1f)
        }
        val camAspect = (camW / camH.coerceAtLeast(1f)).coerceAtLeast(0.01f)
        val boxAspect = (boxW / boxH.coerceAtLeast(1f)).coerceAtLeast(0.01f)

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
 * Dual-surface GPU Camera2 composer + variable draggable/resizable floating preview.
 * Dragging/resizing/reshaping the floating camera on screen updates the live stream
 * position in real time with zero double-face across Single-App and Entire-Screen modes.
 */
internal class CameraPipOverlay(
    private val context: Context,
    private val glInterface: GlInterface,
    private val streamWidth: Int,
    private val streamHeight: Int,
    private val initialLayout: BothLayout = BothLayout.PIP,
    private val initialSplitRatio: Float = 0.56f,
    private val initialPipLeft: Float = 0.66f,
    private val initialPipTop: Float = 0.68f,
    private val initialSizeIndex: Int = 1,
    private val initialCircle: Boolean = true,
    private val initialArea: FloatArray = floatArrayOf(0f, 0.044f, 1f, 0.956f),
    private val onPrefsChanged: (left: Float, top: Float, sizeIndex: Int, isCircle: Boolean) -> Unit = { _, _, _, _ -> },
    private val onLayoutChanged: (layout: BothLayout, splitRatio: Float) -> Unit = { _, _ -> },
) {
    companion object {
        private const val TAG = "CameraPipOverlay"
        private const val TARGET_WIDTH = 640
        private const val TARGET_HEIGHT = 480
        private const val CONTROLS_HIDE_MS = 4500L
        private val SIZE_FRACTIONS = floatArrayOf(0.22f, 0.30f, 0.38f, 0.48f)
        private val SPLIT_PRESETS = floatArrayOf(0.56f, 0.50f, 0.65f, 0.42f)
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var handlerThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var pipFilter: CameraPipFilterRender? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var sensorOrientation = 270
    private var useFrontCamera = true
    private var isFrontCamera = true
    private var previewSize = Size(TARGET_WIDTH, TARGET_HEIGHT)

    private var currentLayout: BothLayout = initialLayout
    private var currentSplitRatio: Float = initialSplitRatio.coerceIn(0.32f, 0.72f)
    private var pipLeftNorm: Float = initialPipLeft.coerceIn(0f, 0.85f)
    private var pipTopNorm: Float = initialPipTop.coerceIn(0f, 0.85f)
    private var sizeIndex: Int = initialSizeIndex.coerceIn(0, SIZE_FRACTIONS.lastIndex)
    private var isCircle: Boolean = initialCircle

    private var rootOverlay: LinearLayout? = null
    private var camFrame: FrameLayout? = null
    private var textureViewRef: TextureView? = null
    private var controlsBar: LinearLayout? = null
    private var modeBtn: TextView? = null
    private var sizeBtn: TextView? = null
    private var shapeBtn: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var localPreviewSurface: Surface? = null
    private var activeGlSurface: Surface? = null
    private val localCamMatrix = FloatArray(16)
    @Volatile
    private var localTransformSynced = false
    private var controlsVisible = false

    @Volatile
    var isLocalPreviewHidden: Boolean = false
        private set

    @Volatile
    private var released = false

    fun toggleLocalPreviewVisible() {
        if (released) return
        isLocalPreviewHidden = !isLocalPreviewHidden
        mainHandler.post {
            rootOverlay?.visibility = if (isLocalPreviewHidden) View.GONE else View.VISIBLE
        }
    }

    private val hideControlsRunnable = Runnable {
        if (!released) setControlsVisible(false)
    }

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Cannot start PiP camera without CAMERA permission")
            return false
        }

        val cameraId = selectCameraId(preferFront = useFrontCamera) ?: run {
            Log.w(TAG, "No compatible camera found for PiP overlay")
            return false
        }

        return runCatching {
            configureCameraCharacteristics(cameraId)
            val thread = HandlerThread("StreamProPipCam").apply { start() }
            handlerThread = thread
            cameraHandler = Handler(thread.looper)

            attachLocalFloatingPreview()

            val filter = CameraPipFilterRender(
                fallbackStreamWidth = streamWidth,
                fallbackStreamHeight = streamHeight,
            ) { surfaceTexture, targetSurface ->
                if (released) return@CameraPipFilterRender
                surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
                activeGlSurface = targetSurface
                openCamera(cameraId, targetSurface)
            }.apply {
                updateArea(initialArea[0], initialArea[1], initialArea[2], initialArea[3])
                updateLayout(currentLayout, currentSplitRatio)
                syncFilterPipRect(this)
                applyRotation(this)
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

    fun updateArea(left: Float, top: Float, width: Float, height: Float) {
        if (released) return
        pipFilter?.updateArea(left, top, width, height)
    }

    fun updateLayout(layout: BothLayout, splitRatio: Float) {
        if (released) return
        currentLayout = layout
        currentSplitRatio = splitRatio.coerceIn(0.32f, 0.72f)
        pipFilter?.updateLayout(currentLayout, currentSplitRatio)
        mainHandler.post { updateToolbarLabels() }
    }

    fun updateRect(left: Float, top: Float, width: Float, height: Float) {
        if (released) return
        pipLeftNorm = left.coerceIn(0f, (1f - width).coerceAtLeast(0f))
        pipTopNorm = top.coerceIn(0f, (1f - height).coerceAtLeast(0f))
        pipFilter?.updateRect(pipLeftNorm, pipTopNorm, width, height, isCircle)
    }

    fun updateOrientation() {
        val filter = pipFilter ?: return
        if (released) return
        runCatching { applyRotation(filter) }
        mainHandler.post {
            localTransformSynced = false
            applyLocalPreviewTransform()
            syncFilterPipRect(filter)
        }
    }

    fun flipCamera() {
        if (released) return
        useFrontCamera = !useFrontCamera
        val nextId = selectCameraId(preferFront = useFrontCamera) ?: return
        val glSurf = activeGlSurface ?: return
        val handler = cameraHandler ?: return
        handler.post {
            if (released || !glSurf.isValid) return@post
            runCatching { captureSession?.stopRepeating() }
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null

            configureCameraCharacteristics(nextId)
            localTransformSynced = false
            pipFilter?.let { applyRotation(it) }
            openCamera(nextId, glSurf)
        }
    }

    fun stop() {
        if (released) return
        released = true
        mainHandler.removeCallbacks(hideControlsRunnable)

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

    private fun configureCameraCharacteristics(cameraId: String) {
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
        isFrontCamera = characteristics.get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_FRONT
        previewSize = choosePreviewSize(characteristics)
    }

    private fun computeStreamPipSize(): Pair<Float, Float> {
        val streamAspect = streamWidth.coerceAtLeast(1).toFloat() / streamHeight.coerceAtLeast(1).toFloat()
        val boxAspect = if (isCircle) 1f else 0.78f
        var wFrac = SIZE_FRACTIONS[sizeIndex]
        var hFrac = wFrac * streamAspect / boxAspect
        if (hFrac > 0.72f) {
            hFrac = 0.72f
            wFrac = (hFrac * boxAspect / streamAspect).coerceIn(0.12f, 0.72f)
        }
        return wFrac to hFrac.coerceIn(0.08f, 0.72f)
    }

    private fun syncFilterPipRect(filter: CameraPipFilterRender) {
        val (wFrac, hFrac) = computeStreamPipSize()
        pipLeftNorm = pipLeftNorm.coerceIn(0f, (1f - wFrac).coerceAtLeast(0f))
        pipTopNorm = pipTopNorm.coerceIn(0f, (1f - hFrac).coerceAtLeast(0f))
        filter.updateRect(pipLeftNorm, pipTopNorm, wFrac, hFrac, isCircle)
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

    private fun selectCameraId(preferFront: Boolean): String? = runCatching {
        val ids = cameraManager.cameraIdList
        val targetFacing = if (preferFront) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        ids.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: ids.firstOrNull()
    }.getOrNull()

    private fun choosePreviewSize(characteristics: CameraCharacteristics): Size {
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            ?.filter { it.width >= 320 && it.height >= 240 }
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

    private fun screenDimensions(): Pair<Int, Int> {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val pt = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(pt)
            if (pt.x > 0 && pt.y > 0) return pt.x to pt.y
        }
        val m = context.resources.displayMetrics
        return m.widthPixels.coerceAtLeast(1) to m.heightPixels.coerceAtLeast(1)
    }

    private fun localBoxPixels(): Pair<Int, Int> {
        val (sw, _) = screenDimensions()
        val w = (sw * SIZE_FRACTIONS[sizeIndex]).roundToInt().coerceIn(140, (sw * 0.55f).roundToInt())
        val h = if (isCircle) w else (w * 1.28f).roundToInt()
        return w to h
    }

    private fun applyLocalPreviewTransform(texMatrix: FloatArray? = null) {
        val tv = textureViewRef ?: return
        val viewW = tv.width.toFloat()
        val viewH = tv.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        val bufW: Float
        val bufH: Float
        if (texMatrix != null) {
            val halSwapped = abs(texMatrix[1]) > 0.5f || abs(texMatrix[4]) > 0.5f
            if (halSwapped) {
                bufW = previewSize.height.toFloat() * abs(texMatrix[1]).coerceIn(0.1f, 1f)
                bufH = previewSize.width.toFloat() * abs(texMatrix[4]).coerceIn(0.1f, 1f)
            } else {
                bufW = previewSize.width.toFloat() * abs(texMatrix[0]).coerceIn(0.1f, 1f)
                bufH = previewSize.height.toFloat() * abs(texMatrix[5]).coerceIn(0.1f, 1f)
            }
        } else {
            val displayDegrees = currentDisplayRotationDegrees()
            val cwRot = if (isFrontCamera) {
                (sensorOrientation + displayDegrees) % 360
            } else {
                (sensorOrientation - displayDegrees + 360) % 360
            }
            val swapped = cwRot == 90 || cwRot == 270
            bufW = (if (swapped) previewSize.height else previewSize.width).toFloat()
            bufH = (if (swapped) previewSize.width else previewSize.height).toFloat()
        }

        val viewAspect = viewW / viewH
        val bufAspect = (bufW / bufH.coerceAtLeast(1f)).coerceAtLeast(0.01f)
        val scaleX: Float
        val scaleY: Float
        if (bufAspect > viewAspect) {
            scaleX = bufAspect / viewAspect
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewAspect / bufAspect
        }
        val m = AndroidMatrix()
        m.setScale(scaleX, scaleY, viewW * 0.5f, viewH * 0.5f)
        tv.setTransform(m)
    }

    private fun updateLocalBoxAppearance() {
        val frame = camFrame ?: return
        val density = context.resources.displayMetrics.density
        val pad = (2 * density).roundToInt()
        val (boxW, boxH) = localBoxPixels()
        frame.layoutParams = LinearLayout.LayoutParams(boxW, boxH).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
        frame.background = GradientDrawable().apply {
            setColor(Color.BLACK)
            cornerRadius = if (isCircle) boxW * 0.5f else 14f * density
            setStroke(pad, Color.argb(200, 255, 255, 255))
        }
        frame.clipToOutline = true
        frame.post {
            localTransformSynced = false
            applyLocalPreviewTransform()
        }
        rootOverlay?.let { root ->
            overlayParams?.let { params ->
                runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    private fun updateToolbarLabels() {
        modeBtn?.text = currentLayout.label
        sizeBtn?.text = if (currentLayout == BothLayout.PIP) {
            listOf("S", "M", "L", "XL")[sizeIndex]
        } else {
            "${(currentSplitRatio * 100).roundToInt()}%"
        }
        shapeBtn?.visibility = if (currentLayout == BothLayout.PIP) View.VISIBLE else View.GONE
        shapeBtn?.text = if (isCircle) "○" else "▢"
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        controlsBar?.visibility = if (visible) View.VISIBLE else View.GONE
        mainHandler.removeCallbacks(hideControlsRunnable)
        if (visible) {
            mainHandler.postDelayed(hideControlsRunnable, CONTROLS_HIDE_MS)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachLocalFloatingPreview() {
        if (!Settings.canDrawOverlays(context)) return
        mainHandler.post {
            if (released || rootOverlay != null) return@post
            runCatching {
                val density = context.resources.displayMetrics.density
                fun dp(v: Int) = (v * density).roundToInt()
                val pad = dp(2)
                val (boxW, boxH) = localBoxPixels()
                val (sw, sh) = screenDimensions()

                val root = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                }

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
                            localTransformSynced = false
                            applyLocalPreviewTransform()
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

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                            localTransformSynced = false
                            applyLocalPreviewTransform()
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                            if (!localTransformSynced) {
                                localTransformSynced = true
                                runCatching {
                                    st.getTransformMatrix(localCamMatrix)
                                    applyLocalPreviewTransform(localCamMatrix)
                                }
                            }
                        }

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            localPreviewSurface?.release()
                            localPreviewSurface = null
                            return true
                        }
                    }
                }
                textureViewRef = textureView

                val container = FrameLayout(context).apply {
                    setPadding(pad, pad, pad, pad)
                    layoutParams = LinearLayout.LayoutParams(boxW, boxH)
                    background = GradientDrawable().apply {
                        setColor(Color.BLACK)
                        cornerRadius = if (isCircle) boxW * 0.5f else 14f * density
                        setStroke(pad, Color.argb(200, 255, 255, 255))
                    }
                    clipToOutline = true
                    addView(textureView)
                }
                camFrame = container
                root.addView(container)

                fun makeChip(label: String, onClick: () -> Unit): TextView =
                    TextView(context).apply {
                        text = label
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(7), dp(4), dp(7), dp(4))
                        background = GradientDrawable().apply {
                            setColor(Color.argb(215, 20, 20, 28))
                            cornerRadius = 8f * density
                            setStroke(dp(1), Color.argb(120, 255, 255, 255))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            marginStart = dp(2)
                            marginEnd = dp(2)
                        }
                        setOnClickListener {
                            onClick()
                            setControlsVisible(true)
                        }
                    }

                val bar = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                    visibility = View.GONE
                }
                val mBtn = makeChip(currentLayout.label) {
                    currentLayout = currentLayout.next()
                    pipFilter?.updateLayout(currentLayout, currentSplitRatio)
                    updateToolbarLabels()
                    onLayoutChanged(currentLayout, currentSplitRatio)
                }
                val szBtn = makeChip("M") {
                    if (currentLayout == BothLayout.PIP) {
                        sizeIndex = (sizeIndex + 1) % SIZE_FRACTIONS.size
                        updateLocalBoxAppearance()
                        pipFilter?.let { syncFilterPipRect(it) }
                        onPrefsChanged(pipLeftNorm, pipTopNorm, sizeIndex, isCircle)
                    } else {
                        val idx = SPLIT_PRESETS.indexOfFirst { abs(it - currentSplitRatio) < 0.03f }
                        currentSplitRatio = SPLIT_PRESETS[(idx + 1) % SPLIT_PRESETS.size]
                        pipFilter?.updateLayout(currentLayout, currentSplitRatio)
                        onLayoutChanged(currentLayout, currentSplitRatio)
                    }
                    updateToolbarLabels()
                }
                val shBtn = makeChip(if (isCircle) "○" else "▢") {
                    isCircle = !isCircle
                    updateLocalBoxAppearance()
                    pipFilter?.let { syncFilterPipRect(it) }
                    updateToolbarLabels()
                    onPrefsChanged(pipLeftNorm, pipTopNorm, sizeIndex, isCircle)
                }
                val flipBtn = makeChip("↻") { flipCamera() }

                modeBtn = mBtn
                sizeBtn = szBtn
                shapeBtn = shBtn
                bar.addView(mBtn)
                bar.addView(szBtn)
                bar.addView(shBtn)
                bar.addView(flipBtn)
                controlsBar = bar
                root.addView(bar)
                updateToolbarLabels()

                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    val (wFracInit, hFracInit) = computeStreamPipSize()
                    val maxXInit = (sw - boxW).coerceAtLeast(0)
                    val maxYInit = (sh - boxH).coerceAtLeast(0)
                    val normX = if (wFracInit < 0.99f) (pipLeftNorm / (1f - wFracInit)).coerceIn(0f, 1f) else 0f
                    val normY = if (hFracInit < 0.99f) (pipTopNorm / (1f - hFracInit)).coerceIn(0f, 1f) else 0f
                    x = (normX * maxXInit).roundToInt().coerceIn(0, maxXInit)
                    y = (normY * maxYInit).roundToInt().coerceIn(0, maxYInit)
                }
                overlayParams = params

                var startX = 0
                var startY = 0
                var downX = 0f
                var downY = 0f
                var moved = false
                container.setOnTouchListener { _, event ->
                    val (curW, curH) = screenDimensions()
                    val (curBoxW, curBoxH) = localBoxPixels()
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            startX = params.x
                            startY = params.y
                            downX = event.rawX
                            downY = event.rawY
                            moved = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                                moved = true
                            }
                            if (moved) {
                                val maxX = (curW - curBoxW).coerceAtLeast(0)
                                val maxY = (curH - curBoxH).coerceAtLeast(0)
                                params.x = (startX + dx).roundToInt().coerceIn(0, maxX)
                                params.y = (startY + dy).roundToInt().coerceIn(0, maxY)
                                runCatching { windowManager.updateViewLayout(root, params) }

                                // Sync dragged position directly to live stream GPU PiP!
                                val (wFrac, hFrac) = computeStreamPipSize()
                                val fracX = if (maxX > 0) params.x.toFloat() / maxX.toFloat() else 0f
                                val fracY = if (maxY > 0) params.y.toFloat() / maxY.toFloat() else 0f
                                pipLeftNorm = (fracX * (1f - wFrac)).coerceIn(0f, (1f - wFrac).coerceAtLeast(0f))
                                pipTopNorm = (fracY * (1f - hFrac)).coerceIn(0f, (1f - hFrac).coerceAtLeast(0f))
                                pipFilter?.updateRect(pipLeftNorm, pipTopNorm, wFrac, hFrac, isCircle)
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (moved) {
                                onPrefsChanged(pipLeftNorm, pipTopNorm, sizeIndex, isCircle)
                            } else {
                                setControlsVisible(!controlsVisible)
                            }
                            true
                        }
                        else -> false
                    }
                }

                windowManager.addView(root, params)
                rootOverlay = root
            }.onFailure { err ->
                Log.w(TAG, "Local floating preview skipped: ${err.message}")
            }
        }
    }

    private fun detachLocalFloatingPreview() {
        mainHandler.post {
            rootOverlay?.let { view ->
                runCatching { windowManager.removeView(view) }
            }
            rootOverlay = null
            camFrame = null
            textureViewRef = null
            controlsBar = null
            modeBtn = null
            sizeBtn = null
            shapeBtn = null
            overlayParams = null
            runCatching { localPreviewSurface?.release() }
            localPreviewSurface = null
        }
    }
}
