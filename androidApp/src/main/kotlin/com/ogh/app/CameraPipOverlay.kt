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
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.core.content.ContextCompat
import com.pedro.encoder.input.gl.render.filters.`object`.SurfaceFilterRender
import com.pedro.encoder.utils.gl.TranslateTo
import com.pedro.library.view.GlInterface
import kotlin.math.abs

/**
 * Lightweight Camera2 Picture-in-Picture overlay drawn onto RootEncoder's OpenGL pipeline
 * via [SurfaceFilterRender], so Screen + Front Camera run inside a single video encoder.
 */
internal class CameraPipOverlay(
    private val context: Context,
    private val glInterface: GlInterface,
    private val streamWidth: Int,
    private val streamHeight: Int,
) {
    companion object {
        private const val TAG = "CameraPipOverlay"
        private const val TARGET_WIDTH = 640
        private const val TARGET_HEIGHT = 480
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var handlerThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var surfaceFilter: SurfaceFilterRender? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var sensorOrientation = 270
    private var isFrontCamera = true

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

            val previewSize = choosePreviewSize(characteristics)
            val thread = HandlerThread("OghPipCamera").apply { start() }
            handlerThread = thread
            cameraHandler = Handler(thread.looper)

            lateinit var filter: SurfaceFilterRender
            filter = SurfaceFilterRender { surfaceTexture ->
                if (released) return@SurfaceFilterRender
                surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
                val targetSurface = filter.surface ?: return@SurfaceFilterRender
                openCamera(cameraId, targetSurface)
            }.apply {
                applyLayout(this)
            }

            surfaceFilter = filter
            glInterface.addFilter(filter)
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to start PiP camera overlay", error)
            stop()
            false
        }
    }

    fun updateOrientation() {
        val filter = surfaceFilter ?: return
        if (released) return
        runCatching { applyLayout(filter) }
    }

    fun stop() {
        if (released) return
        released = true

        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        surfaceFilter?.let { filter ->
            runCatching { glInterface.removeFilter(filter) }
        }
        surfaceFilter = null

        handlerThread?.quitSafely()
        handlerThread = null
        cameraHandler = null
    }

    private fun applyLayout(filter: SurfaceFilterRender) {
        val isPortraitStream = streamHeight >= streamWidth
        if (isPortraitStream) {
            filter.setScale(28f, 21f)
        } else {
            filter.setScale(24f, 32f)
        }
        filter.setPosition(TranslateTo.BOTTOM_RIGHT)
        val displayDegrees = currentDisplayRotationDegrees()
        val rotation = if (isFrontCamera) {
            (sensorOrientation + displayDegrees) % 360
        } else {
            (sensorOrientation - displayDegrees + 360) % 360
        }
        filter.setRotation(rotation)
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
}
