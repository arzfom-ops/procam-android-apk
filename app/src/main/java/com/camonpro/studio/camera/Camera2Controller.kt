package com.camonpro.studio.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import com.camonpro.studio.audio.AudioRouting
import kotlin.math.log10
import com.camonpro.studio.storage.MediaStoreSaver

/**
 * Owns Camera2 for a single camera at a time: preview, still capture and video recording.
 * All camera calls run on one HandlerThread; results are posted back to the main thread so the
 * UI never touches Camera2 objects directly.
 */
@Suppress("DEPRECATION")
class Camera2Controller(
    private val context: Context,
    private val listener: Listener,
    private val audioRouter: AudioRouting? = null
) {

    interface Listener {
        fun onCameraReady(capabilities: CameraCapabilities)
        fun onPreviewLayout(previewSize: Size, displayAspect: Float)
        fun onPhotoCaptureState(capturing: Boolean)
        fun onPhotoSaved(uri: Uri)
        fun onRecordingStarted()
        fun onRecordingStopped(uri: Uri?, durationMs: Long)

        /** Live level from MediaRecorder.maxAmplitude while recording (level 0..1, dBFS). */
        fun onAudioLevel(level: Float, db: Float) = Unit
        fun onNotice(message: String)
        fun onError(message: String)
    }

    private val cameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraThread = HandlerThread("CamonPro-Camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)

    private var textureView: TextureView? = null
    private var previewSurface: Surface? = null
    private var surfaceReady = false

    private var cameraId: String? = null
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var capabilities: CameraCapabilities? = null

    private var preset: VideoPreset = CameraPresets.DEFAULT_PRESET
    private var mode: CaptureMode = CaptureMode.PHOTO
    private var manual: ManualSettings = ManualSettings()

    private var photoReader: ImageReader? = null
    private var capturingPhoto = false

    private var mediaRecorder: MediaRecorder? = null
    private var pendingVideo: MediaStoreSaver.PendingVideo? = null
    private var recordingStartMs = 0L
    private var recording = false
    private var highSpeedSession = false

    private var released = false

    /** Polls MediaRecorder.maxAmplitude so the audio meter keeps moving during a recording. */
    private val amplitudePoll = object : Runnable {
        override fun run() {
            val recorder = mediaRecorder ?: return
            if (!recording) return
            val amplitude = runCatching { recorder.maxAmplitude }.getOrDefault(0)
            val db = if (amplitude <= 1) {
                MIN_DB
            } else {
                (20.0 * log10(amplitude / 32767.0)).toFloat().coerceAtLeast(MIN_DB)
            }
            val level = ((db - MIN_DB) / -MIN_DB).coerceIn(0f, 1f)
            notifyMain { listener.onAudioLevel(level, db) }
            cameraHandler.postDelayed(this, AMPLITUDE_INTERVAL_MS)
        }
    }

    // ---------------------------------------------------------------- public API

    fun attachPreview(view: TextureView) {
        textureView = view
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surfaceTexture: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                if (textureView !== view) return
                previewSurface?.release()
                previewSurface = Surface(surfaceTexture)
                surfaceReady = true
                cameraHandler.post {
                    if (released) return@post
                    if (cameraDevice != null) createPreviewSession() else openInternal(currentIdOrDefault())
                }
            }

            override fun onSurfaceTextureSizeChanged(
                surfaceTexture: SurfaceTexture,
                width: Int,
                height: Int
            ) = Unit

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                if (textureView !== view) return true
                surfaceReady = false
                previewSurface?.release()
                previewSurface = null
                cameraHandler.post { closeSession() }
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
        }
    }

    fun open() {
        cameraHandler.post {
            if (released) return@post
            if (cameraDevice == null) openInternal(currentIdOrDefault())
        }
    }

    fun pause() {
        cameraHandler.post {
            if (recording) stopRecordingInternal()
            closeSession()
            cameraDevice?.close()
            cameraDevice = null
        }
    }

    fun shutdown() {
        cameraHandler.post {
            released = true
            if (recording) stopRecordingInternal()
            closeSession()
            cameraDevice?.close()
            cameraDevice = null
            photoReader?.close()
            photoReader = null
            previewSurface?.release()
            previewSurface = null
            surfaceReady = false
            textureView = null
        }
        cameraThread.quitSafely()
    }

    fun setPreset(newPreset: VideoPreset) {
        cameraHandler.post {
            if (recording || capturingPhoto || preset.id == newPreset.id) return@post
            preset = newPreset
            val caps = capabilities ?: return@post
            val config = caps.resolveVideo(preset)
            publishPreviewLayout(caps, config.size)
            notifyMain { listener.onCameraReady(caps) }
            if (cameraDevice != null) createPreviewSession()
        }
    }

    fun setMode(newMode: CaptureMode) {
        cameraHandler.post { mode = newMode }
    }

    /** Applies PRO/AUTO exposure settings and refreshes the running preview request. */
    fun setManual(settings: ManualSettings) {
        cameraHandler.post {
            if (manual == settings) return@post
            manual = settings
            refreshRepeatingRequest()
        }
    }

    fun switchCamera() {
        cameraHandler.post {
            if (recording || capturingPhoto) {
                notifyMain { listener.onNotice("Hentikan rekaman sebelum mengganti kamera") }
                return@post
            }
            val next = nextCameraId()
            if (next == null) {
                notifyMain { listener.onNotice("Kamera kedua tidak tersedia di perangkat ini") }
                return@post
            }
            openInternal(next)
        }
    }

    fun takePhoto() {
        cameraHandler.post {
            if (mode != CaptureMode.PHOTO || recording || capturingPhoto) return@post
            val device = cameraDevice ?: return@post
            val preview = previewSurface ?: return@post
            val caps = capabilities ?: return@post
            val size = caps.photoSize()
            try {
                val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
                reader.setOnImageAvailableListener({ handlePhoto(it) }, cameraHandler)
                photoReader = reader
                capturingPhoto = true
                notifyMain { listener.onPhotoCaptureState(true) }
                closeSession()
                device.createCaptureSession(
                    listOf(preview, reader.surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            this@Camera2Controller.session = session
                            try {
                                session.setRepeatingRequest(
                                    device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(preview)
                                        applyPreviewSettings(this, caps)
                                    }.build(),
                                    null,
                                    cameraHandler
                                )
                                val still = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                    addTarget(reader.surface)
                                    applyPreviewSettings(this, caps)
                                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
                                }.build()
                                session.capture(still, null, cameraHandler)
                            } catch (t: Throwable) {
                                Log.e(TAG, "Still capture failed", t)
                                failPhoto("Gagal memotret")
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            failPhoto("Sesi foto tidak didukung")
                        }
                    },
                    cameraHandler
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Unable to start photo session", t)
                failPhoto("Gagal menyiapkan foto")
            }
        }
    }

    fun startRecording() {
        cameraHandler.post {
            if (recording || capturingPhoto) return@post
            val device = cameraDevice ?: return@post
            val preview = previewSurface ?: return@post
            val caps = capabilities ?: return@post
            val config = caps.resolveVideo(preset)
            if (config.degraded) {
                notifyMain {
                    listener.onNotice(
                        "${preset.label} tidak didukung, merekam pada ${config.fps}fps"
                    )
                }
            }
            try {
                // MediaRecorder needs exclusive mic access: drop AudioRecord before prepare().
                audioRouter?.suspendMeter()
                val pending = MediaStoreSaver.createPendingVideo(context)
                pendingVideo = pending
                val recorder = prepareRecorder(config, pending)
                mediaRecorder = recorder
                closeSession()
                val surfaces = listOf(preview, recorder.surface)
                if (config.highSpeed) {
                    device.createConstrainedHighSpeedCaptureSession(
                        surfaces,
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                val constrained = session as? CameraConstrainedHighSpeedCaptureSession
                                if (constrained == null) {
                                    failRecording("High-speed session tidak tersedia")
                                    return
                                }
                                this@Camera2Controller.session = constrained
                                highSpeedSession = true
                                try {
                                    recorder.start()
                                    recordingStartMs = SystemClock.elapsedRealtime()
                                    recording = true
                                    notifyMain { listener.onRecordingStarted() }
                                    cameraHandler.post(amplitudePoll)
                                    val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                        addTarget(preview)
                                        addTarget(recorder.surface)
                                        applyRecordSettings(this, config)
                                    }.build()
                                    constrained.setRepeatingBurst(
                                        constrained.createHighSpeedRequestList(request),
                                        null,
                                        cameraHandler
                                    )
                                } catch (t: Throwable) {
                                    Log.e(TAG, "High-speed recording failed", t)
                                    failRecording("Rekaman high-speed gagal dimulai")
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                failRecording("High-speed session ditolak perangkat")
                            }
                        },
                        cameraHandler
                    )
                } else {
                    device.createCaptureSession(
                        surfaces,
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                this@Camera2Controller.session = session
                                try {
                                    recorder.start()
                                    recordingStartMs = SystemClock.elapsedRealtime()
                                    recording = true
                                    notifyMain { listener.onRecordingStarted() }
                                    cameraHandler.post(amplitudePoll)
                                    val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                        addTarget(preview)
                                        addTarget(recorder.surface)
                                        applyRecordSettings(this, config)
                                    }.build()
                                    session.setRepeatingRequest(request, null, cameraHandler)
                                } catch (t: Throwable) {
                                    Log.e(TAG, "Recording failed", t)
                                    failRecording("Rekaman gagal dimulai")
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                failRecording("Konfigurasi rekaman ditolak perangkat")
                            }
                        },
                        cameraHandler
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Unable to prepare recorder", t)
                failRecording("MediaRecorder gagal disiapkan")
            }
        }
    }

    fun stopRecording() {
        cameraHandler.post { if (recording) stopRecordingInternal() }
    }

    // ---------------------------------------------------------------- camera lifecycle

    private fun openInternal(targetId: String) {
        if (released) return
        closeSession()
        cameraDevice?.close()
        cameraDevice = null
        try {
            val characteristics = cameraManager.getCameraCharacteristics(targetId)
            val caps = CameraCapabilities(targetId, characteristics)
            capabilities = caps
            cameraId = targetId
            val config = caps.resolveVideo(preset)
            publishPreviewLayout(caps, config.size)
            notifyMain { listener.onCameraReady(caps) }
            cameraManager.openCamera(targetId, deviceCallback, cameraHandler)
        } catch (e: CameraAccessException) {
            notifyMain { listener.onError("Kamera $targetId tidak dapat dibuka (${e.reason})") }
        } catch (e: SecurityException) {
            notifyMain { listener.onError("Izin kamera ditolak") }
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to open camera $targetId", t)
            notifyMain { listener.onError("Gagal menyiapkan kamera $targetId") }
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraDevice = camera
            if (surfaceReady) createPreviewSession()
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            notifyMain { listener.onNotice("Kamera terputus") }
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            notifyMain { listener.onError("CameraDevice error: $error") }
        }
    }

    private fun createPreviewSession() {
        val device = cameraDevice ?: return
        val preview = previewSurface ?: return
        val caps = capabilities ?: return
        closeSession()
        try {
            device.createCaptureSession(
                listOf(preview),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        this@Camera2Controller.session = session
                        try {
                            session.setRepeatingRequest(
                                device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(preview)
                                    applyPreviewSettings(this, caps)
                                }.build(),
                                null,
                                cameraHandler
                            )
                        } catch (t: Throwable) {
                            Log.e(TAG, "Preview request failed", t)
                            notifyMain { listener.onError("Preview gagal dimulai") }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        notifyMain { listener.onError("Konfigurasi preview ditolak perangkat") }
                    }
                },
                cameraHandler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to create preview session", t)
            notifyMain { listener.onError("Gagal membuat sesi preview") }
        }
    }

    private fun closeSession() {
        try {
            session?.stopRepeating()
        } catch (t: Throwable) {
            Log.w(TAG, "stopRepeating failed", t)
        }
        try {
            session?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "session.close failed", t)
        }
        session = null
        highSpeedSession = false
    }

    // ---------------------------------------------------------------- capture helpers

    private fun handlePhoto(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            Log.e(TAG, "acquireNextImage failed", t)
            null
        }
        if (image == null) {
            failPhoto("Foto tidak diterima dari sensor")
            return
        }
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val uri = MediaStoreSaver.saveJpeg(context, bytes, image.width, image.height)
            notifyMain { listener.onPhotoSaved(uri) }
        } catch (t: Throwable) {
            Log.e(TAG, "Saving photo failed", t)
            notifyMain { listener.onError("Gagal menyimpan foto") }
        } finally {
            image.close()
            reader.close()
            photoReader = null
            capturingPhoto = false
            notifyMain { listener.onPhotoCaptureState(false) }
            createPreviewSession()
        }
    }

    private fun failPhoto(message: String) {
        photoReader?.close()
        photoReader = null
        capturingPhoto = false
        notifyMain {
            listener.onPhotoCaptureState(false)
            listener.onError(message)
        }
        createPreviewSession()
    }

    private fun prepareRecorder(
        config: ResolvedVideoConfig,
        pending: MediaStoreSaver.PendingVideo
    ): MediaRecorder {
        val descriptor = if (pending.file == null) {
            context.contentResolver.openFileDescriptor(pending.uri, "rw")
        } else {
            null
        }
        try {
            return try {
                buildRecorder(config, pending, descriptor?.fileDescriptor, useHevc = config.preset.hevc)
            } catch (t: Throwable) {
                if (!config.preset.hevc) throw t
                Log.w(TAG, "HEVC encoder unavailable, falling back to H.264", t)
                buildRecorder(config, pending, descriptor?.fileDescriptor, useHevc = false)
            }
        } finally {
            descriptor?.close()
        }
    }

    private fun buildRecorder(
        config: ResolvedVideoConfig,
        pending: MediaStoreSaver.PendingVideo,
        fileDescriptor: java.io.FileDescriptor?,
        useHevc: Boolean
    ): MediaRecorder {
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            MediaRecorder()
        }
        return recorder.apply {
            setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            // Lock audio to the selected external mic (TNW A30) instead of the built-in one.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioRouter?.preferredInputDevice()?.let { device ->
                    runCatching { setPreferredDevice(device) }
                        .onFailure { Log.w(TAG, "setPreferredDevice failed", it) }
                }
            }
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (fileDescriptor != null) {
                setOutputFile(fileDescriptor)
            } else {
                setOutputFile(pending.file!!.absolutePath)
            }
            setVideoEncodingBitRate(config.preset.bitrate)
            setVideoFrameRate(config.fps)
            setVideoSize(config.size.width, config.size.height)
            setVideoEncoder(
                if (useHevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264
            )
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioEncodingBitRate(128_000)
            setAudioSamplingRate(48_000)
            setOrientationHint(jpegOrientation())
            prepare()
        }
    }

    private fun stopRecordingInternal() {
        cameraHandler.removeCallbacks(amplitudePoll)
        val recorder = mediaRecorder
        val pending = pendingVideo
        val duration = if (recording) SystemClock.elapsedRealtime() - recordingStartMs else 0L
        recording = false
        try {
            session?.stopRepeating()
        } catch (t: Throwable) {
            Log.w(TAG, "stopRepeating during record stop failed", t)
        }
        var stoppedCleanly = true
        if (recorder != null) {
            try {
                recorder.stop()
            } catch (t: Throwable) {
                Log.e(TAG, "MediaRecorder.stop failed", t)
                stoppedCleanly = false
            }
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
        }
        mediaRecorder = null
        pendingVideo = null
        var uri: Uri? = null
        if (pending != null) {
            uri = if (stoppedCleanly && duration >= MIN_RECORDING_MS) {
                runCatching { MediaStoreSaver.finalizeVideo(context, pending) }
                    .onFailure { Log.e(TAG, "finalizeVideo failed", it) }
                    .getOrNull()
            } else {
                MediaStoreSaver.discardVideo(context, pending)
                null
            }
        }
        notifyMain { listener.onRecordingStopped(uri, duration) }
        audioRouter?.resumeMeter()
        createPreviewSession()
    }

    private fun failRecording(message: String) {
        cameraHandler.removeCallbacks(amplitudePoll)
        mediaRecorder?.let { recorder ->
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
        }
        mediaRecorder = null
        pendingVideo?.let { MediaStoreSaver.discardVideo(context, it) }
        pendingVideo = null
        recording = false
        audioRouter?.resumeMeter()
        notifyMain { listener.onError(message) }
        createPreviewSession()
    }

    // ---------------------------------------------------------------- request builders

    private fun applyPreviewSettings(builder: CaptureRequest.Builder, caps: CameraCapabilities) {
        val config = caps.resolveVideo(preset)
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(
            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
            if (config.highSpeed) config.fpsRange else caps.fpsRangeFor(config.fps)
        )
        applyManualControls(builder, caps, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        applyProcessing(builder, caps)
    }

    private fun applyRecordSettings(builder: CaptureRequest.Builder, config: ResolvedVideoConfig) {
        val caps = capabilities ?: return
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, config.fpsRange)
        // Constrained high-speed sessions only accept AUTO 3A, so manual sensor values are skipped.
        if (config.highSpeed) {
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        } else {
            applyManualControls(builder, caps, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        applyProcessing(builder, caps)
    }

    /**
     * AUTO keeps Camera2 3A running (with EV / AE-lock / AWB-lock on top); PRO turns AE off and
     * drives SENSOR_SENSITIVITY + SENSOR_EXPOSURE_TIME from the sliders. Every value is clamped
     * through [CameraCapabilities] so the request can never be rejected.
     */
    private fun applyManualControls(
        builder: CaptureRequest.Builder,
        caps: CameraCapabilities,
        afMode: Int
    ) {
        val pro = manual.isPro && caps.supportsManualSensor
        if (pro) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, caps.clampIso(manual.iso))
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, caps.clampShutter(manual.shutterNanos))
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            builder.set(
                CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                caps.evIndexFor(manual.ev)
            )
            builder.set(CaptureRequest.CONTROL_AE_LOCK, manual.aeLock && caps.aeLockAvailable)
        }
        if (caps.awbLockAvailable) {
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, manual.awbLock)
        }
        if (pro && manual.manualFocus && caps.minimumFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, caps.clampFocus(manual.focusDistance))
        } else if (manual.aeLock && !pro) {
            // AF_MODE_AUTO on a repeating request focuses once and then holds the result.
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }
    }

    private fun applyProcessing(builder: CaptureRequest.Builder, caps: CameraCapabilities) {
        if (caps.supportsNoiseReductionOff) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        }
        if (caps.supportsEdgeModeOff) {
            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        }
    }

    /** Rebuilds the running repeating request after a PRO slider change. */
    private fun refreshRepeatingRequest() {
        val device = cameraDevice ?: return
        val preview = previewSurface ?: return
        val caps = capabilities ?: return
        val current = session ?: return
        if (capturingPhoto || highSpeedSession) return
        try {
            val template = if (recording) {
                CameraDevice.TEMPLATE_RECORD
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }
            val builder = device.createCaptureRequest(template).apply {
                addTarget(preview)
                if (recording) {
                    mediaRecorder?.surface?.let { addTarget(it) }
                    applyRecordSettings(this, caps.resolveVideo(preset))
                } else {
                    applyPreviewSettings(this, caps)
                }
            }
            current.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to refresh repeating request", t)
        }
    }

    // ---------------------------------------------------------------- misc helpers

    private fun publishPreviewLayout(caps: CameraCapabilities, videoSize: Size) {
        val previewSize = caps.previewSizeFor(videoSize)
        val aspect = caps.displayAspectFor(previewSize)
        notifyMain { listener.onPreviewLayout(previewSize, aspect) }
    }

    private fun jpegOrientation(): Int {
        val caps = capabilities ?: return 90
        val rotation = displayRotationDegrees()
        return if (caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (caps.sensorOrientation + rotation) % 360
        } else {
            (caps.sensorOrientation - rotation + 360) % 360
        }
    }

    private fun displayRotationDegrees(): Int {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return 0
        return try {
            when (windowManager.defaultDisplay.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (t: Throwable) {
            0
        }
    }

    private fun currentIdOrDefault(): String = cameraId ?: firstCameraId() ?: "0"

    private fun firstCameraId(): String? =
        runCatching { cameraManager.cameraIdList.firstOrNull() }.getOrNull()

    private fun nextCameraId(): String? {
        val ids = runCatching { cameraManager.cameraIdList.toList() }.getOrNull().orEmpty()
        if (ids.isEmpty()) return null
        val primary = ids.filter { it == "0" || it == "1" }.sorted()
        if (primary.size >= 2) {
            return if (cameraId == primary.first()) primary.last() else primary.first()
        }
        val currentFacing = capabilities?.lensFacing
        val opposite = ids.firstOrNull { id ->
            id != cameraId && runCatching {
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) != currentFacing
            }.getOrDefault(false)
        }
        return opposite ?: ids.firstOrNull { it != cameraId }
    }

    private fun notifyMain(block: () -> Unit) {
        mainHandler.post(block)
    }

    private companion object {
        const val TAG = "CamonProCamera"
        const val MIN_RECORDING_MS = 300L
        const val MIN_DB = -60f
        const val AMPLITUDE_INTERVAL_MS = 100L
    }
}
