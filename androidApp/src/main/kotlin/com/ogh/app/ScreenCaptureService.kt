package com.ogh.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.annotation.SuppressLint
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.sources.audio.InternalAudioSource
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.audio.MixAudioSource
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.encoder.input.sources.video.NoVideoSource
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.encoder.input.sources.video.VideoSource as EncoderVideoSource
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.encoder.input.gl.render.filters.`object`.ImageObjectFilterRender
import com.pedro.encoder.utils.gl.AspectRatioMode
import com.pedro.encoder.utils.gl.TranslateTo
import com.pedro.library.multiple.MultiStream
import com.pedro.library.multiple.MultiType
import com.ogh.shared.domain.AudioConfig
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.VideoConfig
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.StreamAspect
import com.ogh.shared.domain.VideoSource

/**
 * Foreground service that manages screen capture and RTMP streaming.
 *
 * Android requires MediaProjection to run inside a foreground service
 * (mandatory since Android 10, enforced with foregroundServiceType since Android 14).
 *
 * This service owns the complete MultiStream lifecycle. A bound, non-foreground
 * instance can prepare and render the idle camera preview. The same pipeline is
 * promoted to a foreground session, publishes RTMP, and is released here.
 *
 * Audio source selection (based on settings):
 * - mic ON + system OFF → MicrophoneSource
 * - mic OFF + system ON → InternalAudioSource (requires MediaProjection)
 * - mic ON + system ON → MixAudioSource (requires MediaProjection)
 * - mic OFF + system OFF → NoAudioSource (silent stream)
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "ogh_streaming_channel"
        private const val NOTIFICATION_ID = 10001
        private const val EXTRA_USES_MEDIA_PROJECTION = "uses_media_projection"
        private const val EXTRA_USES_CAMERA = "uses_camera"
        private const val EXTRA_USES_MICROPHONE = "uses_microphone"
        private const val ACTION_TOGGLE_PIP_CAMERA = "com.ogh.app.action.TOGGLE_PIP_CAMERA"
        private const val ACTION_TOGGLE_MINIMIZE_PIP = "com.ogh.app.action.TOGGLE_MINIMIZE_PIP"
        private const val ACTION_TOGGLE_PAUSE_VIDEO = "com.ogh.app.action.TOGGLE_PAUSE_VIDEO"
        private const val REQUEST_CODE_TOGGLE_PIP = 2001
        private const val REQUEST_CODE_TOGGLE_PAUSE = 2002
        private const val REQUEST_CODE_TOGGLE_MINIMIZE = 2003

        /** Singleton reference — allows the Activity/ViewModel to communicate with the service. */
        @Volatile
        var instance: ScreenCaptureService? = null
            private set

        fun startIntent(
            context: Context,
            usesMediaProjection: Boolean,
            usesCamera: Boolean,
            usesMicrophone: Boolean,
        ): Intent = Intent(context, ScreenCaptureService::class.java).apply {
            putExtra(EXTRA_USES_MEDIA_PROJECTION, usesMediaProjection)
            putExtra(EXTRA_USES_CAMERA, usesCamera)
            putExtra(EXTRA_USES_MICROPHONE, usesMicrophone)
        }
    }

    private lateinit var multiStream: MultiStream
    private val binder = LocalBinder()
    private var destinationCount = 1
    private var notificationManager: NotificationManager? = null
    private var mediaProjection: MediaProjection? = null
    private val projectionCallbackHandler = Handler(Looper.getMainLooper())
    private var mediaProjectionCallback: MediaProjection.Callback? = null
    private var screenSource: ReusableScreenSource? = null
    private var cameraPipOverlay: CameraPipOverlay? = null
    private var screenCropFilter: ScreenCleanCropFilterRender? = null
    private var bothLayout: com.ogh.shared.domain.BothLayout = com.ogh.shared.domain.BothLayout.PIP
    private var bothSplitRatio: Float = 0.56f
    private var areaLeft: Float = 0f
    private var areaTop: Float = 0.044f
    private var areaWidth: Float = 1f
    private var areaHeight: Float = 0.956f
    private var areaCustomized: Boolean = false
    private var keepScreenAwake: Boolean = true
    private var screenWakeLock: PowerManager.WakeLock? = null
    @Volatile
    var onExternalBothLayoutChanged: ((layout: com.ogh.shared.domain.BothLayout, splitRatio: Float) -> Unit)? = null
    private var activeEndpoints: List<String> = emptyList()
    private var retryCounts: IntArray = IntArray(0)
    @Volatile
    private var stoppingByUser: Boolean = false
    private val rtmpRetryDelaysMs = longArrayOf(650L, 1200L, 1900L, 2800L)
    private var liveTimerOverlay: LiveTimerOverlay? = null
    private var streamStartEpochMs: Long = 0L
    private val mediaProjectionManager: MediaProjectionManager by lazy {
        applicationContext.getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }
    private lateinit var physicalOrientationTracker: PhysicalOrientationTracker

    /** External callback to forward connection events to the UI layer. */
    @Volatile
    var connectionCallback: ConnectChecker? = null

    /** Notifies ViewModel when notification buttons toggle PiP camera or pause state. */
    @Volatile
    var onExternalStateChanged: ((source: VideoSource, paused: Boolean) -> Unit)? = null

    /** Notifies ViewModel when user drags/resizes/reshapes the floating facecam. */
    @Volatile
    var onExternalPipPrefsChanged: ((left: Float, top: Float, sizeIndex: Int, isCircle: Boolean) -> Unit)? = null

    /** Notifies ViewModel when the user confirms Stop from the floating LIVE pill. */
    @Volatile
    var onExternalStopRequested: (() -> Unit)? = null

    private val statusRouter = DestinationStatusRouter()

    /**
     * Per-output RTMP state for the current pipeline; stale pipelines' callbacks are
     * ignored. When every output of a pipeline has ended, the session that owns that
     * pipeline is released on the main thread (never inside the RTMP callback).
     */
    private val outputs = OutputSessionTracker(
        session = { connectionCallback },
        onAllOutputsEnded = { pipeline ->
            projectionCallbackHandler.post { finishSessionIfCurrent(pipeline) }
        },
        onOutputStatus = statusRouter::report,
        onOutputConnected = { _, index ->
            if (index in retryCounts.indices) retryCounts[index] = 0
            projectionCallbackHandler.post {
                if (::multiStream.isInitialized && multiStream.isStreaming) {
                    runCatching { multiStream.requestKeyframe() }
                    updateNotification("Streaming in progress…")
                }
            }
        },
        onOutputRetry = { pipeline, index ->
            scheduleFastOutputRetry(pipeline, index)
        },
        log = { message, isError -> if (isError) Log.e(TAG, message) else Log.i(TAG, message) },
    )

    /**
     * Receives per-destination connection status, by output index (the order of
     * the endpoints passed to [startStreams]), for the pipeline that is current
     * when it is bound; reports from earlier pipelines are dropped.
     */
    fun bindDestinationStatusListener(listener: (index: Int, status: DestinationConnectionStatus) -> Unit) {
        statusRouter.bind(outputs.currentPipeline(), listener)
    }

    private var videoConfig = VideoConfig()
    private var audioConfig = AudioConfig()
    private var micEnabled = true
    private var systemAudioEnabled = false
    private var selectedVideoSource = VideoSource.SCREEN
    private var selectedAspect = StreamAspect.LANDSCAPE_16_9
    private var pipLeft = 0.68f
    private var pipTop = 0.12f
    private var pipSizeIndex = 1
    private var pipCircle = true
    private var pauseImageUri: String? = null
    private var videoPaused = false
    private var sessionPrepared = false
    private var previewSurface: Surface? = null
    private var preparedPreview: PreviewConfiguration? = null

    inner class LocalBinder : Binder()

    private data class PreviewConfiguration(
        val source: VideoSource,
        val aspect: StreamAspect,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
    )

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service created")

        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()

        initializeStream(destinationCount)
        physicalOrientationTracker = PhysicalOrientationTracker(
            applicationContext,
            displayFallbackOrientation(CameraHelper.getCameraOrientation(applicationContext)),
            ::onPhysicalOrientationChanged,
        )
        physicalOrientationTracker.start()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PIP_CAMERA -> {
                handleNotificationTogglePip()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MINIMIZE_PIP -> {
                handleNotificationToggleMinimize()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE_VIDEO -> {
                handleNotificationTogglePause()
                return START_NOT_STICKY
            }
        }
        Log.i(TAG, "Service started")
        startForegroundNotification(
            usesMediaProjection = intent?.getBooleanExtra(EXTRA_USES_MEDIA_PROJECTION, false) == true,
            usesCamera = intent?.getBooleanExtra(EXTRA_USES_CAMERA, false) == true,
            usesMicrophone = intent?.getBooleanExtra(EXTRA_USES_MICROPHONE, false) == true,
        )
        // A MediaProjection grant cannot be recreated after process death.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        if (!isStreaming()) clearPreview()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "Service destroyed — releasing resources")
        instance = null
        if (::physicalOrientationTracker.isInitialized) physicalOrientationTracker.stop()
        releasePipeline()
    }

    private fun releasePipeline() {
        stopLiveTimerOverlay()
        streamStartEpochMs = 0L
        stopCameraPip()
        stopStream()
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        if (::multiStream.isInitialized) multiStream.release()
        closeScreenSource()
        clearMediaProjection()
        previewSurface = null
        preparedPreview = null
        sessionPrepared = false
        connectionCallback = null
        statusRouter.clear()
        outputs.retire()
    }

    // --- Public API for ViewModel/Activity ---

    /** Rebuilds the publisher for the exact number of enabled RTMP destinations. */
    @Synchronized
    fun configureDestinations(count: Int) {
        require(count > 0) { "At least one destination is required" }
        // A pipeline whose outputs have all ended belongs to the session that just
        // failed; its release is tied to that pipeline, so a new session gets a new one.
        if (outputs.canReuseCurrent(count)) return

        clearPreview()
        stopStream()
        multiStream.release()
        destinationCount = count
        initializeStream(count)
        preparedPreview = null
        sessionPrepared = false
    }

    /**
     * Attaches the selected live source, or prepares an idle camera, on the
     * same pipeline used for publishing. No second capture owner is created.
     */
    @Synchronized
    fun showPreview(
        surface: Surface,
        surfaceWidth: Int,
        surfaceHeight: Int,
        settings: VideoSettings,
        outputCount: Int,
    ): Boolean {
        if (!surface.isValid) return false
        val safeWidth = surfaceWidth.coerceAtLeast(1)
        val safeHeight = surfaceHeight.coerceAtLeast(1)

        if (multiStream.isStreaming) {
            if (selectedVideoSource != settings.source || videoPaused) return false
            attachPreview(surface, safeWidth, safeHeight)
            return true
        }

        if (sessionPrepared) {
            if (selectedVideoSource != settings.source || videoPaused) return false
            attachPreview(surface, safeWidth, safeHeight)
            return true
        }

        if (!settings.source.isCameraOnly) return false

        val requiredCount = outputCount.coerceAtLeast(1)
        val requested = settings.previewConfiguration()
        if (destinationCount != requiredCount || preparedPreview != requested) {
            clearPreview()
            multiStream.release()
            destinationCount = requiredCount
            initializeStream(requiredCount)
            applyVideoSettings(settings)
            multiStream.changeVideoSource(createVideoSource(settings.source, null))
            multiStream.getGlInterface().setAspectRatioMode(AspectRatioMode.Fill)
            if (!prepareVideoEncoder()) return false
            preparedPreview = requested
        }

        attachPreview(surface, safeWidth, safeHeight)
        return true
    }

    @Synchronized
    fun detachPreview(surface: Surface) {
        if (previewSurface != surface) return
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        previewSurface = null
    }

    @Synchronized
    fun clearPreview() {
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        previewSurface = null
    }

    private fun attachPreview(surface: Surface, width: Int, height: Int) {
        multiStream.getGlInterface().apply {
            setAspectRatioMode(
                AspectRatioMode.Fill,
            )
            setPreviewIsPortrait(isPortraitSurface(width, height))
        }
        if (multiStream.isOnPreview && previewSurface != surface) {
            multiStream.stopPreview()
        }
        if (!multiStream.isOnPreview) {
            multiStream.startPreview(surface, width, height)
        } else {
            multiStream.getGlInterface().setPreviewResolution(width, height)
        }
        previewSurface = surface
        applyCameraOrientation()
    }

    private fun VideoSettings.previewConfiguration() = PreviewConfiguration(
        source = source,
        aspect = aspect,
        width = resolution.width,
        height = resolution.height,
        fps = fps,
        bitrate = bitrate,
    )

    private fun applyVideoSettings(videoSettings: VideoSettings) {
        videoConfig = VideoConfig(
            width = videoSettings.resolution.width,
            height = videoSettings.resolution.height,
            fps = videoSettings.fps,
            bitrate = videoSettings.bitrate,
        )
        selectedVideoSource = videoSettings.source
        selectedAspect = videoSettings.aspect
        pipLeft = videoSettings.pipLeft
        pipTop = videoSettings.pipTop
        pipSizeIndex = videoSettings.pipSizeIndex
        pipCircle = videoSettings.pipCircle
        bothLayout = videoSettings.bothLayout
        bothSplitRatio = videoSettings.bothSplitRatio
        areaLeft = videoSettings.areaLeft
        areaTop = videoSettings.areaTop
        areaWidth = videoSettings.areaWidth
        areaHeight = videoSettings.areaHeight
        areaCustomized = videoSettings.areaCustomized
        keepScreenAwake = videoSettings.keepScreenAwake
        cameraPipOverlay?.updateLayout(bothLayout, bothSplitRatio)
        val eff = effectiveAreaRect()
        cameraPipOverlay?.updateArea(eff[0], eff[1], eff[2], eff[3])
        screenCropFilter?.updateArea(eff[0], eff[1], eff[2], eff[3])
        pauseImageUri = videoSettings.pauseImageUri
    }

    private fun applySettings(videoSettings: VideoSettings, audioSettings: AudioSettings) {
        applyVideoSettings(videoSettings)
        this.audioConfig = AudioConfig(
            sampleRate = audioSettings.sampleRate,
            isStereo = audioSettings.stereo,
            bitrate = audioSettings.bitrate,
        )
        this.micEnabled = audioSettings.enableMicrophone
        this.systemAudioEnabled = audioSettings.enableSystemAudio
        Log.i(TAG, "Settings applied: ${videoSettings.resolution.label} ${videoSettings.fps}fps, mic=$micEnabled, sysAudio=$systemAudioEnabled")
    }

    /**
     * Configures the stream with the granted MediaProjection.
     *
     * Sets up the correct audio source based on settings:
     * - mic + system → MixAudioSource (both combined)
     * - mic only → MicrophoneSource
     * - system only → InternalAudioSource
     * - neither → NoAudioSource
     *
     * @param resultCode The result code from the permission activity.
     * @param data The intent data from the permission activity.
     * @return true if the stream was successfully prepared.
     */
    @Synchronized
    fun prepareStream(
        resultCode: Int?,
        data: Intent?,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
    ): Boolean {
        sessionPrepared = false
        val canReusePreview = multiStream.isOnPreview &&
            preparedPreview == videoSettings.previewConfiguration()
        applySettings(videoSettings, audioSettings)
        applyCameraOrientation()
        val needsProjection = selectedVideoSource.usesScreen ||
            (systemAudioEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        if (needsProjection && (resultCode == null || data == null)) {
            Log.e(TAG, "MediaProjection permission is required for the selected sources")
            return false
        }

        startForegroundNotification(
            usesMediaProjection = needsProjection,
            usesCamera = selectedVideoSource.usesCamera,
            usesMicrophone = micEnabled,
        )
        stopCameraPip()
        if (multiStream.isStreaming) stopStream()
        closeScreenSource()
        clearMediaProjection()
        val projection = if (needsProjection) {
            mediaProjectionManager.getMediaProjection(resultCode!!, data!!)
                ?: run {
                    Log.e(TAG, "Failed to obtain MediaProjection")
                    return false
                }
        } else null
        installMediaProjection(projection)

        return try {
            if (!canReusePreview) {
                clearPreview()
                multiStream.changeVideoSource(createVideoSource(selectedVideoSource, projection))
            }
            configureAudioSource(projection)
            videoPaused = false
            val videoPrepared = canReusePreview || prepareVideoEncoder()
            val prepared = videoPrepared && multiStream.prepareAudio(
                audioConfig.sampleRate,
                audioConfig.isStereo,
                audioConfig.bitrate,
            )
            sessionPrepared = prepared
            prepared
        } catch (error: Exception) {
            Log.e(TAG, "Failed to prepare stream", error)
            false
        }
    }

    private fun createVideoSource(
        source: VideoSource,
        projection: MediaProjection?,
    ): EncoderVideoSource =
        when (source) {
            VideoSource.SCREEN, VideoSource.SCREEN_WITH_CAMERA -> reusableScreenSource(
                requireNotNull(projection) { "Screen capture permission is missing" },
            )
            VideoSource.BACK_CAMERA -> Camera2Source(applicationContext)
            VideoSource.FRONT_CAMERA -> Camera2Source(applicationContext).apply { switchCamera() }
        }

    private fun reusableScreenSource(projection: MediaProjection): ReusableScreenSource {
        screenSource?.takeIf { it.belongsTo(projection) }?.let { return it }
        closeScreenSource()
        return ReusableScreenSource(applicationContext, projection) {
            onMediaProjectionStopped(projection)
        }.also { screenSource = it }
    }

    @Synchronized
    private fun onMediaProjectionStopped(projection: MediaProjection) {
        if (mediaProjection !== projection) return

        val sessionRequiresProjection =
            selectedVideoSource.usesScreen ||
                systemAudioEnabled

        mediaProjection = null
        mediaProjectionCallback = null
        screenSource = null

        if (!sessionRequiresProjection) return

        val callback = connectionCallback

        finishSession()

        callback?.onConnectionFailed(
            "Screen capture permission ended",
        )
    }

    private fun installMediaProjection(projection: MediaProjection?) {
        mediaProjection = projection

        if (projection == null) return

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                onMediaProjectionStopped(projection)
            }
        }

        mediaProjectionCallback = callback
        projection.registerCallback(
            callback,
            projectionCallbackHandler,
        )
    }

    private fun clearMediaProjection() {
        val projection = mediaProjection
        val callback = mediaProjectionCallback

        // Clear references before stop() so an asynchronously delivered callback
        // is treated as intentional cleanup.
        mediaProjection = null
        mediaProjectionCallback = null

        if (projection != null && callback != null) {
            runCatching {
                projection.unregisterCallback(callback)
            }
        }

        if (projection != null) {
            runCatching {
                projection.stop()
            }
        }
    }

    private fun closeScreenSource() {
        screenSource?.close()
        screenSource = null
    }

    /**
     * Selects and applies the correct audio source based on mic/system audio settings.
     *
     * This is where the magic happens:
     * - MixAudioSource captures both mic + system audio simultaneously
     * - InternalAudioSource captures only system/app audio
     * - MicrophoneSource captures only mic
     * - NoAudioSource for silent streams
     *
     * Both InternalAudioSource and MixAudioSource require a MediaProjection reference.
     */
    private fun configureAudioSource(projection: MediaProjection?) {
        if (systemAudioEnabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.w(TAG, "System audio capture requires Android 10; continuing without it")
            multiStream.changeAudioSource(
                if (micEnabled) MicrophoneSource() else NoAudioSource(),
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            configureModernAudioSource(projection)
            return
        }

        multiStream.changeAudioSource(if (micEnabled) MicrophoneSource() else NoAudioSource())
    }

    @SuppressLint("NewApi")
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun configureModernAudioSource(projection: MediaProjection?) {
        val audioSource = when {
            micEnabled && systemAudioEnabled -> {
                Log.i(TAG, "Audio source: MixAudioSource (mic + system)")
                MixAudioSource(requireNotNull(projection), null)
            }
            systemAudioEnabled -> {
                Log.i(TAG, "Audio source: InternalAudioSource (system only)")
                InternalAudioSource(requireNotNull(projection), null)
            }
            micEnabled -> {
                Log.i(TAG, "Audio source: MicrophoneSource (mic only)")
                MicrophoneSource()
            }
            else -> {
                Log.i(TAG, "Audio source: NoAudioSource (silent)")
                NoAudioSource()
            }
        }

        multiStream.changeAudioSource(audioSource)
    }

    /** Replaces live video with a local image while audio and RTMP stay connected. */
    @Synchronized
    fun pauseVideo(): Boolean {
        if (!multiStream.isStreaming || videoPaused) return false
        var filterApplied = false
        return runCatching {
            stopCameraPip()
            val (canvasWidth, canvasHeight) = encodedVideoDimensions()
            val bitmap = PauseSlateFactory(applicationContext).create(
                pauseImageUri?.let(Uri::parse),
                canvasWidth,
                canvasHeight,
            )
            val pauseFilter = ImageObjectFilterRender().apply {
                setImage(bitmap)
                setScale(100f, 100f)
                setPosition(TranslateTo.CENTER)
            }
            multiStream.getGlInterface().setFilter(pauseFilter)
            filterApplied = true
            multiStream.requestKeyframe()
            videoPaused = true
            updateNotification("Video hidden — stream remains live")
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to display pause image", error)
            if (filterApplied) multiStream.getGlInterface().clearFilters()
            false
        }
    }

    /** Restores the selected screen or camera source without reconnecting RTMP. */
    @Synchronized
    fun resumeVideo(): Boolean {
        if (!multiStream.isStreaming || !videoPaused) return false
        return runCatching {
            multiStream.getGlInterface().clearFilters()
            applyCameraOrientation()
            if (selectedVideoSource.usesCameraPip) {
                startCameraPip()
            } else if (selectedVideoSource == VideoSource.SCREEN) {
                startScreenCleanCrop()
            }
            multiStream.requestKeyframe()
            videoPaused = false
            updateNotification("Streaming in progress…")
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to restore video source", error)
            false
        }
    }

    /**
     * Begins RTMP streaming to every configured endpoint using one encoder.
     *
     * Endpoint order maps to RootEncoder's indexed RTMP clients.
     */
    @Synchronized
    fun startStreams(endpoints: List<String>): Boolean {
        require(endpoints.size == destinationCount) {
            "Expected $destinationCount destinations, got ${endpoints.size}"
        }
        stoppingByUser = false
        activeEndpoints = endpoints.toList()
        retryCounts = IntArray(endpoints.size)
        val startedIndices = mutableListOf<Int>()
        return runCatching {
            endpoints.forEachIndexed { index, endpoint ->
                Log.i(TAG, "Starting RTMP destination ${index + 1}/$destinationCount (key redacted)")
                multiStream.startStream(MultiType.RTMP, index, endpoint)
                startedIndices.add(index)
            }
            streamStartEpochMs = System.currentTimeMillis()
            acquireScreenWakeLock()
            startLiveTimerOverlay()
            if (selectedVideoSource.usesCameraPip && !videoPaused) {
                startCameraPip()
            } else if (selectedVideoSource == VideoSource.SCREEN && !videoPaused) {
                startScreenCleanCrop()
            }
            runCatching { multiStream.requestKeyframe() }
            updateNotification("Streaming in progress…")
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to start streams, rolling back", error)
            startedIndices.forEach { index ->
                runCatching { multiStream.stopStream(MultiType.RTMP, index) }
            }
            false
        }
    }

    /** Stops the active RTMP stream. */
    @Synchronized
    fun stopStream() {
        stoppingByUser = true
        activeEndpoints = emptyList()
        retryCounts = IntArray(0)
        releaseScreenWakeLock()
        stopLiveTimerOverlay()
        streamStartEpochMs = 0L
        stopCameraPip()
        if (::multiStream.isInitialized && multiStream.isStreaming) {
            Log.i(TAG, "Stopping stream")
            stopAllOutputs(
                outputCount = destinationCount,
                stopOutput = { index -> multiStream.stopStream(MultiType.RTMP, index) },
                isSessionStreaming = { multiStream.isStreaming },
                stopSession = { multiStream.stopStream() },
            )
        }
        videoPaused = false
    }

    /** Reconfigures the audio source during an active stream without reconnecting RTMP. */
    @Synchronized
    fun updateLiveAudio(
        enableMicrophone: Boolean,
        enableSystemAudio: Boolean,
        resultCode: Int? = null,
        data: Intent? = null,
    ): Boolean {
        if (!::multiStream.isInitialized || !multiStream.isStreaming) {
            return false
        }

        val previousMicrophone = micEnabled
        val previousSystemAudio = systemAudioEnabled
        var createdProjection = false

        return runCatching {
            if (
                enableSystemAudio &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                mediaProjection == null
            ) {
                require(resultCode != null && data != null) {
                    "Screen capture permission is required for system audio"
                }

                val projection =
                    mediaProjectionManager.getMediaProjection(resultCode, data)
                        ?: error("Failed to obtain screen capture permission")

                installMediaProjection(projection)
                createdProjection = true
            }

            startForegroundNotification(
                usesMediaProjection = mediaProjection != null,
                usesCamera = selectedVideoSource.usesCamera,
                usesMicrophone = enableMicrophone,
            )

            micEnabled = enableMicrophone
            systemAudioEnabled = enableSystemAudio

            configureAudioSource(mediaProjection)

            updateNotification(
                if (videoPaused) {
                    "Video hidden — stream remains live"
                } else {
                    "Streaming in progress…"
                },
            )

            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to update live audio", error)

            micEnabled = previousMicrophone
            systemAudioEnabled = previousSystemAudio

            if (createdProjection) {
                clearMediaProjection()
            }

            runCatching {
                configureAudioSource(mediaProjection)
            }.onFailure { rollbackError ->
                Log.e(TAG, "Failed to restore previous audio source", rollbackError)
            }

            startForegroundNotification(
                usesMediaProjection = mediaProjection != null,
                usesCamera = selectedVideoSource.usesCamera,
                usesMicrophone = previousMicrophone,
            )

            false
        }
    }

    /** Whether the current session already holds reusable screen-capture consent. */
    @Synchronized
    fun hasMediaProjection(): Boolean = mediaProjection != null

    /**
     * Changes the full-frame source without rebuilding the encoder or RTMP
     * clients. Calls are serialized so rapid taps cannot overlap camera and
     * MediaProjection transitions.
     */
    @Synchronized
    fun switchVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
    ): Boolean {
        if (!multiStream.isStreaming) return false
        if (source == selectedVideoSource) return true

        val previousSource = selectedVideoSource
        val previousProjection = mediaProjection
        var createdProjection: MediaProjection? = null
        return runCatching {
            // Fast path: toggle corner PiP camera on/off without resetting MediaProjection.
            if (previousSource.usesScreen && source.usesScreen && mediaProjection != null) {
                if (source.usesCameraPip) {
                    startForegroundNotification(
                        usesMediaProjection = true,
                        usesCamera = true,
                        usesMicrophone = micEnabled,
                    )
                    selectedVideoSource = source
                    if (!videoPaused) {
                        check(startCameraPip()) { "Failed to start PiP camera" }
                    }
                } else {
                    stopCameraPip()
                    selectedVideoSource = source
                    startForegroundNotification(
                        usesMediaProjection = true,
                        usesCamera = false,
                        usesMicrophone = micEnabled,
                    )
                }
                multiStream.requestKeyframe()
                updateNotification(
                    if (videoPaused) "Video hidden — source selected" else "Streaming in progress…",
                )
            } else {
                if (source.usesScreen && mediaProjection == null) {
                    require(resultCode != null && data != null) {
                        "Screen capture permission is required"
                    }
                    startForegroundNotification(
                        usesMediaProjection = true,
                        usesCamera = previousSource.usesCamera,
                        usesMicrophone = micEnabled,
                    )
                    createdProjection = mediaProjectionManager.getMediaProjection(resultCode, data)
                        ?: error("Failed to obtain screen capture")
                    installMediaProjection(createdProjection)
                }
                if (source.usesCamera) {
                    startForegroundNotification(
                        usesMediaProjection = mediaProjection != null,
                        usesCamera = true,
                        usesMicrophone = micEnabled,
                    )
                }

                stopCameraPip()
                selectedVideoSource = source
                multiStream.changeVideoSource(createVideoSource(source, mediaProjection))
                if (source.usesCameraPip && !videoPaused) {
                    check(startCameraPip()) { "Failed to start PiP camera" }
                }
                multiStream.requestKeyframe()
                applyCameraOrientation()
                multiStream.getGlInterface().setAspectRatioMode(
                    if (source.isCameraOnly) AspectRatioMode.Fill else AspectRatioMode.Adjust,
                )
                startForegroundNotification(
                    usesMediaProjection = mediaProjection != null,
                    usesCamera = source.usesCamera,
                    usesMicrophone = micEnabled,
                )
                updateNotification(
                    if (videoPaused) "Video hidden — source selected" else "Streaming in progress…",
                )
            }
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to switch video source", error)
            selectedVideoSource = previousSource
            if (createdProjection != null && previousProjection == null) {
                closeScreenSource()
                clearMediaProjection()
            }
            runCatching {
                stopCameraPip()
                multiStream.changeVideoSource(
                    createVideoSource(previousSource, previousProjection),
                )
                if (previousSource.usesCameraPip && !videoPaused) startCameraPip()
                multiStream.requestKeyframe()
            }.onFailure { rollbackError ->
                Log.e(TAG, "Failed to restore the previous video source", rollbackError)
            }
            applyCameraOrientation()
            startForegroundNotification(
                usesMediaProjection = previousProjection != null,
                usesCamera = previousSource.usesCamera,
                usesMicrophone = micEnabled,
            )
            false
        }
    }

    /** Ends a session and releases projection/audio data while keeping a bound preview host usable. */
    @Synchronized
    fun finishSession() {
        stopLiveTimerOverlay()
        streamStartEpochMs = 0L
        stopCameraPip()
        stopStream()
        if (multiStream.isOnPreview) runCatching { multiStream.stopPreview() }
        multiStream.release()
        closeScreenSource()
        clearMediaProjection()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        previewSurface = null
        preparedPreview = null
        sessionPrepared = false
        connectionCallback = null
        onExternalStateChanged = null
        onExternalPipPrefsChanged = null
        onExternalBothLayoutChanged = null
        onExternalStopRequested = null
        statusRouter.clear()
        destinationCount = 1
        initializeStream(destinationCount)
        stopSelf()
    }

    /**
     * Releases capture, audio, projection, and foreground state after every output of
     * [pipeline] ended on its own. Tied to that pipeline rather than to the encoder's
     * streaming flag: if Stop, MediaProjection revocation, or a new session already
     * replaced the pipeline, the session that owned it is gone and nothing is done.
     */
    @Synchronized
    private fun scheduleFastOutputRetry(pipeline: OutputSessionTracker.Pipeline, index: Int): Boolean {
        if (stoppingByUser) return false
        if (index !in activeEndpoints.indices || index !in retryCounts.indices) return false
        val attempt = retryCounts[index]
        if (attempt >= rtmpRetryDelaysMs.size) return false
        retryCounts[index] = attempt + 1
        val delayMs = rtmpRetryDelaysMs[attempt]
        val endpoint = activeEndpoints[index]
        val displayAttempt = attempt + 1
        Log.i(TAG, "Fast RTMP auto-retry $displayAttempt/${rtmpRetryDelaysMs.size} for output ${index + 1} in ${delayMs}ms")
        projectionCallbackHandler.post {
            if (!stoppingByUser && outputs.isCurrent(pipeline)) {
                updateNotification("Reconnecting ($displayAttempt/${rtmpRetryDelaysMs.size})…")
            }
        }
        projectionCallbackHandler.postDelayed(
            { performFastOutputRetry(pipeline, index, endpoint) },
            delayMs,
        )
        return true
    }

    @Synchronized
    private fun performFastOutputRetry(
        pipeline: OutputSessionTracker.Pipeline,
        index: Int,
        endpoint: String,
    ) {
        if (stoppingByUser || !outputs.isCurrent(pipeline) || !::multiStream.isInitialized) return
        val restarted = runCatching {
            runCatching { multiStream.stopStream(MultiType.RTMP, index) }
            if (!multiStream.isStreaming) {
                val videoOk = prepareVideoEncoder()
                val audioOk = multiStream.prepareAudio(
                    audioConfig.sampleRate,
                    audioConfig.isStereo,
                    audioConfig.bitrate,
                )
                check(videoOk && audioOk) { "Encoder re-prepare failed during auto-retry" }
            }
            multiStream.startStream(MultiType.RTMP, index, endpoint)
            runCatching { multiStream.requestKeyframe() }
            true
        }.getOrElse { err ->
            Log.e(TAG, "Fast RTMP auto-retry failed to launch", err)
            false
        }
        if (!restarted) {
            finishSessionIfCurrent(pipeline)
        }
    }

    private fun finishSessionIfCurrent(pipeline: OutputSessionTracker.Pipeline) {
        if (outputs.isCurrent(pipeline)) finishSession()
    }

    /** Whether the stream is currently publishing. */
    @Synchronized
    fun isStreaming(): Boolean = multiStream.isStreaming

    /** Releases preparation resources when startup fails before RTMP begins. */
    @Synchronized
    fun abortPreparation() {
        finishSession()
    }

    private fun initializeStream(count: Int) {
        preparedPreview = null
        multiStream = MultiStream(
            baseContext,
            outputs.startGeneration(count),
            null,
            null,
            null,
            NoVideoSource(),
            NoAudioSource(),
        ).apply {
            getGlInterface().setForceRender(true, 15)
        }
    }

    private fun prepareVideoEncoder(): Boolean = try {
        multiStream.getGlInterface().setAspectRatioMode(AspectRatioMode.Fill)
    
        if (selectedVideoSource.usesScreen) {
            multiStream.getGlInterface().setForceRender(true, videoConfig.fps.coerceAtLeast(24))
        } else {
            multiStream.getGlInterface().setForceRender(false, 0)
        }
        val rotation = if (selectedAspect.isPortrait) 90 else 0
        val prepared = multiStream.prepareVideo(
            videoConfig.width,
            videoConfig.height,
            videoConfig.bitrate,
            fps = videoConfig.fps,
            iFrameInterval = 1,
            rotation = rotation,
        )
    
        if (prepared) {
            applyCameraOrientation()
        }
    
        prepared
    } catch (error: IllegalArgumentException) {
        Log.e(TAG, "Failed to prepare video encoder", error)
        false
    }

    @Synchronized
    private fun onPhysicalOrientationChanged(orientation: PhysicalOrientation) {
        liveTimerOverlay?.clampToScreen()
        if (!::multiStream.isInitialized) return
        if (selectedVideoSource.isCameraOnly) {
            applyCameraOrientation(orientation)
        } else {
            screenSource?.refreshOrientation()
            val eff = effectiveAreaRect()
            screenCropFilter?.updateArea(eff[0], eff[1], eff[2], eff[3])
            if (selectedVideoSource.usesCameraPip) {
                cameraPipOverlay?.updateArea(eff[0], eff[1], eff[2], eff[3])
                cameraPipOverlay?.updateOrientation()
            }
        }
    }

    private fun applyCameraOrientation(
        orientation: PhysicalOrientation = physicalOrientationTracker.current,
    ) {
        if (!selectedVideoSource.isCameraOnly || !::multiStream.isInitialized) return

        multiStream.getGlInterface().apply {
            // Keeps the encoded camera image upright.
            setCameraOrientation(orientation.degrees)

            // Keep this preview workaround unchanged.
            setPreviewRotation((360 - orientation.degrees) % 360)

            // Changes only the stream viewport.
            // Do not derive this from encoder rotation or preview dimensions.
            setStreamIsPortrait(selectedAspect.isPortrait)
        }
    }

    private fun encodedVideoDimensions(): Pair<Int, Int> =
        if (selectedAspect.isPortrait) {
            videoConfig.height to videoConfig.width
        } else {
            videoConfig.width to videoConfig.height
        }

    // --- Notification ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "StreamPro Streaming",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active streaming notification"
            }
            notificationManager?.createNotificationChannel(channel)
        }
    }

    @Synchronized
    fun updateBothLayout(layout: com.ogh.shared.domain.BothLayout, splitRatio: Float) {
        bothLayout = layout
        bothSplitRatio = splitRatio.coerceIn(0.32f, 0.72f)
        cameraPipOverlay?.updateLayout(bothLayout, bothSplitRatio)
    }

    @Synchronized
    fun updateCaptureArea(left: Float, top: Float, width: Float, height: Float, customized: Boolean) {
        areaLeft = left
        areaTop = top
        areaWidth = width
        areaHeight = height
        areaCustomized = customized
        val eff = effectiveAreaRect()
        screenCropFilter?.updateArea(eff[0], eff[1], eff[2], eff[3])
        cameraPipOverlay?.updateArea(eff[0], eff[1], eff[2], eff[3])
    }

    private fun effectiveAreaRect(): FloatArray {
        if (areaCustomized) {
            return floatArrayOf(areaLeft, areaTop, areaWidth, areaHeight)
        }
        val cw = (screenSource?.captureWidth ?: resources.displayMetrics.widthPixels).toFloat()
        val ch = (screenSource?.captureHeight ?: resources.displayMetrics.heightPixels).toFloat()
        return AreaSelectorOverlay.defaultAreaForDisplay(cw, ch, selectedAspect)
    }

    @Suppress("DEPRECATION")
    private fun acquireScreenWakeLock() {
        if (!keepScreenAwake) return
        releaseScreenWakeLock()
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
            val lock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                "StreamPro:LiveScreenWakeLock",
            )
            lock.setReferenceCounted(false)
            lock.acquire(6 * 60 * 60 * 1000L)
            screenWakeLock = lock
        }
    }

    private fun releaseScreenWakeLock() {
        runCatching {
            screenWakeLock?.let { if (it.isHeld) it.release() }
        }
        screenWakeLock = null
    }

    private fun startScreenCleanCrop() {
        stopScreenCleanCrop()
        if (!::multiStream.isInitialized) return
        val eff = effectiveAreaRect()
        val filter = ScreenCleanCropFilterRender(eff[0], eff[1], eff[2], eff[3])
        screenCropFilter = filter
        runCatching { multiStream.getGlInterface().addFilter(filter) }
    }

    private fun stopScreenCleanCrop() {
        val filter = screenCropFilter ?: return
        screenCropFilter = null
        if (::multiStream.isInitialized) {
            runCatching { multiStream.getGlInterface().removeFilter(filter) }
        }
    }

    private fun startCameraPip(): Boolean {
        stopCameraPip()
        if (!::multiStream.isInitialized) return false

        val (width, height) = encodedVideoDimensions()
        val eff = effectiveAreaRect()
        val overlay = CameraPipOverlay(
            context = applicationContext,
            glInterface = multiStream.getGlInterface(),
            streamWidth = width,
            streamHeight = height,
            initialLayout = bothLayout,
            initialSplitRatio = bothSplitRatio,
            initialPipLeft = pipLeft,
            initialPipTop = pipTop,
            initialSizeIndex = pipSizeIndex,
            initialCircle = pipCircle,
            initialArea = eff,
            onPrefsChanged = { left, top, sizeIndex, isCircle ->
                pipLeft = left
                pipTop = top
                pipSizeIndex = sizeIndex
                pipCircle = isCircle
                projectionCallbackHandler.post {
                    onExternalPipPrefsChanged?.invoke(left, top, sizeIndex, isCircle)
                }
            },
            onLayoutChanged = { layout, ratio ->
                bothLayout = layout
                bothSplitRatio = ratio
                projectionCallbackHandler.post {
                    onExternalBothLayoutChanged?.invoke(layout, ratio)
                }
            },
        )
        return if (overlay.start()) {
            cameraPipOverlay = overlay
            true
        } else {
            false
        }
    }

    private fun startLiveTimerOverlay() {
        stopLiveTimerOverlay()
        val overlay = LiveTimerOverlay(
            context = applicationContext,
            onTogglePause = { handleNotificationTogglePause() },
            onStopStream = { handleExternalStopStream() },
        )
        if (overlay.start()) {
            liveTimerOverlay = overlay
        }
    }

    private fun stopLiveTimerOverlay() {
        liveTimerOverlay?.stop()
        liveTimerOverlay = null
    }

    private fun handleExternalStopStream() {
        val callback = onExternalStopRequested
        if (callback != null) {
            projectionCallbackHandler.post { callback.invoke() }
        } else {
            finishSession()
        }
    }

    private fun stopCameraPip() {
        stopScreenCleanCrop()
        cameraPipOverlay?.stop()
        cameraPipOverlay = null
    }

    @Synchronized
    private fun handleNotificationToggleMinimize() {
        if (!::multiStream.isInitialized || !multiStream.isStreaming) return
        if (selectedVideoSource != VideoSource.SCREEN_WITH_CAMERA || videoPaused) return
        cameraPipOverlay?.toggleLocalPreviewVisible()
    }

    @Synchronized
    private fun handleNotificationTogglePip() {
        if (!::multiStream.isInitialized || !multiStream.isStreaming) return
        if (!selectedVideoSource.usesScreen) return

        val target = if (selectedVideoSource == VideoSource.SCREEN_WITH_CAMERA) {
            VideoSource.SCREEN
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Log.w(TAG, "Ignoring notification Cam ON: CAMERA permission not granted")
                return
            }
            VideoSource.SCREEN_WITH_CAMERA
        }
        if (switchVideoSource(target)) {
            val currentSource = selectedVideoSource
            val isPausedNow = videoPaused
            projectionCallbackHandler.post {
                onExternalStateChanged?.invoke(currentSource, isPausedNow)
            }
        }
    }

    @Synchronized
    private fun handleNotificationTogglePause() {
        if (!::multiStream.isInitialized || !multiStream.isStreaming) return
        val changed = if (videoPaused) resumeVideo() else pauseVideo()
        if (changed) {
            val currentSource = selectedVideoSource
            val isPausedNow = videoPaused
            projectionCallbackHandler.post {
                onExternalStateChanged?.invoke(currentSource, isPausedNow)
            }
        }
    }

    private fun serviceActionIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, ScreenCaptureService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildNotification(text: String): android.app.Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("StreamPro")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_notification)
            .setSilent(true)
            .setOngoing(true)

        if (::multiStream.isInitialized && multiStream.isStreaming) {
            liveTimerOverlay?.setPaused(videoPaused)
            if (streamStartEpochMs > 0L) {
                builder.setUsesChronometer(true).setWhen(streamStartEpochMs)
            }
            if (selectedVideoSource.usesScreen) {
                val camLabel = if (selectedVideoSource == VideoSource.SCREEN_WITH_CAMERA) {
                    "Cam OFF"
                } else {
                    "Cam ON"
                }
                builder.addAction(
                    0,
                    camLabel,
                    serviceActionIntent(ACTION_TOGGLE_PIP_CAMERA, REQUEST_CODE_TOGGLE_PIP),
                )
                if (selectedVideoSource == VideoSource.SCREEN_WITH_CAMERA && !videoPaused && cameraPipOverlay != null) {
                    val minLabel = if (cameraPipOverlay?.isLocalPreviewHidden == true) "Show Cam" else "Min Cam"
                    builder.addAction(
                        0,
                        minLabel,
                        serviceActionIntent(ACTION_TOGGLE_MINIMIZE_PIP, REQUEST_CODE_TOGGLE_MINIMIZE),
                    )
                }
            }
            val pauseLabel = if (videoPaused) "Show Video" else "Hide Video"
            builder.addAction(
                0,
                pauseLabel,
                serviceActionIntent(ACTION_TOGGLE_PAUSE_VIDEO, REQUEST_CODE_TOGGLE_PAUSE),
            )
        }
        return builder.build()
    }

    @SuppressLint("InlinedApi") // ServiceCompat ignores service-type bits before Android 10.
    private fun startForegroundNotification(
        usesMediaProjection: Boolean,
        usesCamera: Boolean,
        usesMicrophone: Boolean,
    ) {
        val notification = buildNotification("Preparing stream…")

        val foregroundServiceType =
            (if (usesMediaProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0) or
                (if (usesCamera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
                (if (usesMicrophone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            foregroundServiceType,
        )
    }

    private fun updateNotification(text: String) {
        notificationManager?.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
