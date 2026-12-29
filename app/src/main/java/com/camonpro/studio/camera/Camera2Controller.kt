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
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.WindowManager
import com.camonpro.studio.audio.AudioRouting
import com.camonpro.studio.gl.CameraGlRenderer
import com.camonpro.studio.gl.ColorProfile
import com.camonpro.studio.gl.PreviewGeometry
import com.camonpro.studio.storage.MediaStoreSaver
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * Owns Camera2 for a single camera at a time: preview, still capture and video recording.
 * All camera calls run on one HandlerThread; results are posted back to the main thread so the
 * UI never touches Camera2 objects directly.
 *
 * Two preview pipelines exist:
 * - **OpenGL** ([attachGlPreview]): Camera2 renders into `CameraGlRenderer`, which applies the
 *   colour shader and the gyro-EIS matrix before drawing to the `SurfaceView` *and* to the
 *   `MediaRecorder` input surface.
 * - **Direct** ([attachPreview]): Camera2 writes straight into a `TextureView`. Used as the safe
 *   fallback when EGL, the shader or the encoder surface cannot be created (low memory devices).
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
        fun onRecordingStopped(uri: Uri?, durationMs: Long, failureReason: String? = null)

        /** Live level from MediaRecorder.maxAmplitude while recording (level 0..1, dBFS). */
        fun onAudioLevel(level: Float, db: Float) = Unit
        fun onNotice(message: String)
        fun onError(message: String)

        /** Pipeline/stabilisation actually running; also fired after a GL fallback. */
        fun onEngineState(pipeline: PreviewPipeline, stabilization: StabilizationMode) = Unit

        /**
         * Effective zoom after a lens switch or a clamp. The ultrawide lens reports its own ratio,
         * so the chips must show what the controller actually applied instead of what was tapped.
         */
        fun onZoomChanged(ratio: Float) = Unit

        /** OpenGL is unavailable — the UI must swap back to the TextureView preview. */
        fun onGlFallback(message: String) = Unit
    }

    private val cameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraThread = HandlerThread("CamonPro-Camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)

    private val gyroStabilizer = GyroStabilizer(context)

    private var textureView: TextureView? = null
    private var previewSurface: Surface? = null
    private var surfaceReady = false

    private var glView: SurfaceView? = null
    private var glHolderCallback: SurfaceHolder.Callback? = null
    private var glRenderer: CameraGlRenderer? = null
    private var glOutputAttached = false
    private var glOutputWidth = 0
    private var glOutputHeight = 0
    private var useGlPipeline = false

    private var cameraId: String? = null
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var capabilities: CameraCapabilities? = null

    private var preset: VideoPreset = CameraPresets.DEFAULT_PRESET
    private var aspectRatio: AspectRatio = AspectRatio.RATIO_16_9
    private var mode: CaptureMode = CaptureMode.PHOTO
    private var manual: ManualSettings = ManualSettings()
    private var colorProfile: ColorProfile = ColorProfile.NATURAL
    private var stabilization: StabilizationMode = StabilizationMode.OIS

    /** Zoom ratio requested by the UI; always clamped through [CameraCapabilities.clampZoom]. */
    private var zoomRatio = 1f

    /** Ratio to apply once the camera being opened is ready (used when returning to the main lens). */
    private var pendingZoomRatio: Float? = null

    /**
     * Hidden ultrawide sensor, probed once on the camera thread. Read from the main thread by the
     * view model, hence volatile; null when the OEM exposes no extra camera id.
     */
    @Volatile
    var ultrawideLens: UltrawideLens? = null
        private set

    private var ultrawideProbed = false

    /**
     * Physical device rotation for capture (`Surface.ROTATION_*` degrees). The UI is locked to
     * portrait, so this is the only source of truth for photo/video orientation;
     * [DeviceOrientation.UNKNOWN] falls back to the display rotation.
     */
    @Volatile
    private var deviceRotationDegrees = DeviceOrientation.UNKNOWN

    private var photoReader: ImageReader? = null
    private var capturingPhoto = false
    private var photoCaptureIssued = false
    private var precaptureDeadline: Runnable? = null

    private var mediaRecorder: MediaRecorder? = null

    /** MediaStore descriptor handed to the recorder; closed only after `release()`. */
    private var recordingPfd: ParcelFileDescriptor? = null
    private var pendingVideo: MediaStoreSaver.PendingVideo? = null
    private var recordingStartMs = 0L
    private var recording = false
    private var highSpeedSession = false
    private var encoderUsesGl = false

    /** Last `MediaRecorder.OnErrorListener` payload; explains a failing `stop()`. */
    @Volatile
    private var recorderError: String? = null

    private var released = false

    /** Set by the fast-shutter hint when AE picked a shutter slow enough to blur gyro-EIS. */
    private val fastShutter = FastShutterState()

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

    /** Direct TextureView path — no GPU colour grading, used as the OpenGL fallback. */
    fun attachPreview(view: TextureView) {
        useGlPipeline = false
        releaseGlEngine()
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
                    updateGyroState()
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

    /** OpenGL path: colour grading and gyro-EIS happen on the GPU for preview *and* encoder. */
    fun attachGlPreview(view: SurfaceView) {
        useGlPipeline = true
        textureView = null
        previewSurface?.release()
        previewSurface = null
        glView = view
        val renderer = ensureGlRenderer()
        renderer.setColorProfile(colorProfile)
        applyGlOrientation(renderer)

        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                cameraHandler.post { onGlOutputAvailable(holder) }
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int
            ) {
                cameraHandler.post {
                    glOutputWidth = width
                    glOutputHeight = height
                    glRenderer?.updateOutputSize(width, height)
                    onGlOutputAvailable(holder)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                cameraHandler.post {
                    glOutputAttached = false
                    surfaceReady = false
                    glRenderer?.detachOutput()
                    closeSession()
                }
            }
        }
        glHolderCallback = callback
        view.holder.addCallback(callback)

        cameraHandler.post {
            if (released) return@post
            updateGyroState()
            if (view.holder.surface?.isValid == true) {
                onGlOutputAvailable(view.holder)
            } else if (cameraDevice == null) {
                openInternal(currentIdOrDefault())
            }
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
            gyroStabilizer.setEnabled(false)
            glRenderer?.setEncoderEnabled(false)
            glRenderer?.releaseEncoder()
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
            releaseGlEngine()
            gyroStabilizer.release()
        }
        cameraThread.quitSafely()
    }

    fun setPreset(newPreset: VideoPreset) {
        cameraHandler.post {
            if (recording || capturingPhoto || preset.id == newPreset.id) return@post
            preset = newPreset
            val caps = capabilities ?: return@post
            val config = caps.resolveVideo(preset, aspectRatio)
            publishPreviewLayout(caps, config.size)
            notifyMain { listener.onCameraReady(caps) }
            if (cameraDevice != null) createPreviewSession()
        }
    }

    /**
     * Switches the viewfinder geometry. Preview, still and video sizes are renegotiated together so
     * the 4:3 / 16:9 toggle never leaves the recorder and the preview on different ratios.
     */
    fun setAspectRatio(newAspect: AspectRatio) {
        cameraHandler.post {
            if (recording || capturingPhoto || aspectRatio == newAspect) return@post
            aspectRatio = newAspect
            val caps = capabilities ?: return@post
            val config = caps.resolveVideo(preset, aspectRatio)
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
            fastShutter.reset()
            refreshRepeatingRequest()
        }
    }

    /** Switches the GPU colour grade; uniforms only, no session restart. */
    fun setColorProfile(profile: ColorProfile) {
        cameraHandler.post {
            if (colorProfile == profile) return@post
            colorProfile = profile
            glRenderer?.setColorProfile(profile)
            if (!useGlPipeline && profile != ColorProfile.NATURAL) {
                notifyMain { listener.onNotice("Profil warna ${profile.chipLabel} butuh mesin OpenGL") }
            }
        }
    }

    /** OFF / OIS / OIS + gyro-EIS. Also drives the gyroscope registration. */
    fun setStabilization(newMode: StabilizationMode) {
        cameraHandler.post {
            if (stabilization == newMode) return@post
            stabilization = newMode
            fastShutter.reset()
            updateGyroState()
            refreshRepeatingRequest()
            if (newMode.usesGyroEis && !useGlPipeline) {
                notifyMain {
                    listener.onNotice("Gyro-EIS butuh pipeline OpenGL; hanya stabilisasi hardware")
                }
            }
            notifyMain { listener.onEngineState(currentPipeline(), stabilization) }
        }
    }

    /**
     * Applies a zoom ratio to the running preview/record request. The value is clamped to the
     * sensor's `CONTROL_ZOOM_RATIO_RANGE`, so a pinch past the advertised limits cannot make
     * Camera2 reject the request. Switching lenses restarts at 1x (see [openInternal]); a switch
     * that carries a ratio back to the main lens goes through [useMainLens].
     */
    fun setZoom(ratio: Float) {
        cameraHandler.post { applyZoomRatio(ratio) }
    }

    private fun applyZoomRatio(ratio: Float) {
        val caps = capabilities ?: return
        val clamped = caps.clampZoom(ratio)
        if (clamped == zoomRatio) return
        zoomRatio = clamped
        refreshRepeatingRequest()
        notifyMain { listener.onZoomChanged(effectiveZoom()) }
    }

    /**
     * Ratio the chips should show. The ultrawide sensor is opened at its own 1x, so its label is
     * what the user sees (`0.6x`), scaled by any pinch applied on top of it.
     */
    private fun effectiveZoom(): Float {
        val ultrawide = ultrawideLens
        return if (ultrawide != null && cameraId == ultrawide.cameraId) {
            ultrawide.zoomLabel * zoomRatio
        } else {
            zoomRatio
        }
    }

    /**
     * Physical orientation of the phone, reported by the activity's `OrientationEventListener`.
     *
     * Only the *capture* geometry follows it (`JPEG_ORIENTATION`, `MediaRecorder.setOrientationHint()`);
     * the preview keeps the display rotation, because the UI itself stays portrait-locked. A clip
     * already being recorded keeps the hint it was prepared with.
     */
    fun setDeviceOrientation(rotationDegrees: Int) {
        cameraHandler.post {
            if (deviceRotationDegrees == rotationDegrees) return@post
            deviceRotationDegrees = rotationDegrees
            Log.i(TAG, "Physical orientation for capture: $rotationDegrees")
        }
    }

    /**
     * Switches the back lens to the hidden ultrawide sensor behind
     * [CameraCapabilities.HIDDEN_CAMERA_IDS]; [CameraCapabilities.MAIN_BACK_ID] is the fallback, so
     * an OEM that refuses the hidden id only costs one reopen.
     */
    fun useUltrawideLens() {
        cameraHandler.post {
            val ultrawide = ultrawideLens ?: return@post
            if (recording || capturingPhoto) {
                notifyMain { listener.onNotice("Hentikan rekaman sebelum berganti lensa") }
                return@post
            }
            if (cameraId == ultrawide.cameraId) return@post
            openInternal(ultrawide.cameraId, fallbackId = CameraCapabilities.MAIN_BACK_ID)
        }
    }

    /** Back to the main back lens, applying [ratio] as soon as it is open. */
    fun useMainLens(ratio: Float) {
        cameraHandler.post {
            if (recording || capturingPhoto) {
                notifyMain { listener.onNotice("Hentikan rekaman sebelum berganti lensa") }
                return@post
            }
            if (cameraId == CameraCapabilities.MAIN_BACK_ID) {
                applyZoomRatio(ratio)
                return@post
            }
            pendingZoomRatio = ratio
            openInternal(CameraCapabilities.MAIN_BACK_ID)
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
            val caps = capabilities ?: return@post
            // The fast-shutter hint drives AE off with its own exposure; a still taken under that
            // lock comes out wrong, so drop it before the capture sequence starts.
            fastShutter.reset()
            closeSession()
            val preview = previewTargetSurface() ?: return@post
            val size = caps.photoSize(aspectRatio)
            try {
                val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
                reader.setOnImageAvailableListener({ handlePhoto(it) }, cameraHandler)
                photoReader = reader
                capturingPhoto = true
                photoCaptureIssued = false
                notifyMain { listener.onPhotoCaptureState(true) }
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
                                startPrecapture(device, session, preview, caps)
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
            // Orientation hint and preview matrix must match the phone as it is held right now.
            glRenderer?.let { applyGlOrientation(it) }
            closeSession()
            val preview = previewTargetSurface() ?: return@post
            val caps = capabilities ?: return@post
            val config = caps.resolveVideo(preset, aspectRatio)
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

                // GPU encode path: the encoder surface is fed by the shader. High-speed constrained
                // sessions only accept one preview + one record surface, so they stay direct.
                val renderer = if (useGlPipeline) glRenderer else null
                encoderUsesGl = renderer != null && !config.highSpeed &&
                    renderer.prepareEncoder(
                        recorder.surface,
                        config.size.width,
                        config.size.height
                    )
                if (useGlPipeline && !encoderUsesGl) {
                    notifyMain {
                        listener.onNotice(
                            if (config.highSpeed) {
                                "High-speed: rekaman langsung tanpa color/EIS shader"
                            } else {
                                "Encoder OpenGL tidak tersedia — rekaman memakai surface langsung"
                            }
                        )
                    }
                }

                val surfaces = if (encoderUsesGl) {
                    listOf(preview)
                } else {
                    listOf(preview, recorder.surface)
                }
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
                                        if (!encoderUsesGl) addTarget(recorder.surface)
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
                                    if (encoderUsesGl) glRenderer?.setEncoderEnabled(true)
                                    notifyMain { listener.onRecordingStarted() }
                                    cameraHandler.post(amplitudePoll)
                                    val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                        addTarget(preview)
                                        if (!encoderUsesGl) addTarget(recorder.surface)
                                        applyRecordSettings(this, config)
                                    }.build()
                                    session.setRepeatingRequest(
                                        request,
                                        fastShutterCallback,
                                        cameraHandler
                                    )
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

    private fun openInternal(targetId: String, fallbackId: String? = null) {
        if (released) return
        closeSession()
        cameraDevice?.close()
        cameraDevice = null
        probeUltrawideOnce()
        try {
            val characteristics = cameraManager.getCameraCharacteristics(targetId)
            val caps = CameraCapabilities(targetId, characteristics)
            capabilities = caps
            cameraId = targetId
            // Zoom ranges differ per lens (and a front sensor usually has none): start at 1x,
            // unless the caller is returning from another lens with a ratio to restore.
            zoomRatio = caps.clampZoom(pendingZoomRatio ?: 1f)
            pendingZoomRatio = null
            val config = caps.resolveVideo(preset, aspectRatio)
            publishPreviewLayout(caps, config.size)
            glRenderer?.let { applyGlOrientation(it) }
            notifyMain {
                listener.onCameraReady(caps)
                listener.onEngineState(currentPipeline(), stabilization)
                listener.onZoomChanged(effectiveZoom())
            }
            cameraManager.openCamera(targetId, deviceCallback, cameraHandler)
        } catch (e: CameraAccessException) {
            fallbackOrReport(targetId, fallbackId, e)
        } catch (e: SecurityException) {
            notifyMain { listener.onError("Izin kamera ditolak") }
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to open camera $targetId", t)
            fallbackOrReport(targetId, fallbackId, t)
        }
    }

    /** Hidden camera ids may be refused by the OEM; reopen [fallbackId] instead of failing. */
    private fun fallbackOrReport(targetId: String, fallbackId: String?, cause: Throwable) {
        if (fallbackId != null && fallbackId != targetId) {
            Log.w(TAG, "Camera $targetId unavailable, falling back to $fallbackId", cause)
            notifyMain { listener.onNotice("Lensa ultrawide tidak tersedia, memakai kamera utama") }
            openInternal(fallbackId)
            return
        }
        notifyMain { listener.onError("Kamera $targetId tidak dapat dibuka") }
    }

    /** One-time probe for an ultrawide sensor hidden behind an unadvertised camera id. */
    private fun probeUltrawideOnce() {
        if (ultrawideProbed) return
        ultrawideProbed = true
        ultrawideLens = CameraCapabilities.probeUltrawideLens(cameraManager)
        ultrawideLens?.let { Log.i(TAG, "Hidden ultrawide lens id=${it.cameraId} label=${it.zoomLabel}") }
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
            val ultrawide = ultrawideLens
            if (ultrawide != null && cameraId == ultrawide.cameraId) {
                // The OEM answered getCameraCharacteristics() but refuses openCamera().
                Log.w(TAG, "Ultrawide camera ${ultrawide.cameraId} failed ($error), using main lens")
                ultrawideLens = null
                notifyMain { listener.onNotice("Lensa ultrawide tidak bisa dibuka, memakai kamera utama") }
                openInternal(CameraCapabilities.MAIN_BACK_ID)
                return
            }
            notifyMain { listener.onError("CameraDevice error: $error") }
        }
    }

    private fun createPreviewSession() {
        if (released || !surfaceReady) return
        val device = cameraDevice ?: return
        val caps = capabilities ?: return
        // Close first: a preset change recreates the OES SurfaceTexture, and the camera must not
        // still be writing into the old buffer queue while it is released.
        closeSession()
        val preview = previewTargetSurface() ?: return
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
                                fastShutterCallback,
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
        cancelPrecaptureDeadline()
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

    // ---------------------------------------------------------------- OpenGL pipeline

    private fun currentPipeline(): PreviewPipeline =
        if (useGlPipeline && glRenderer != null) PreviewPipeline.GL else PreviewPipeline.DIRECT

    private fun ensureGlRenderer(): CameraGlRenderer {
        glRenderer?.let { return it }
        val renderer = CameraGlRenderer(object : CameraGlRenderer.Listener {
            override fun onGlFailure(message: String) {
                cameraHandler.post { fallbackToDirect(message) }
            }
        })
        renderer.start()
        glRenderer = renderer
        return renderer
    }

    /** Surface Camera2 must render into for the active pipeline. */
    private fun previewTargetSurface(): Surface? {
        if (!useGlPipeline) return previewSurface
        val caps = capabilities ?: return null
        val renderer = glRenderer
        if (renderer == null) {
            scheduleGlFallback("Mesin OpenGL tidak tersedia")
            return null
        }
        val config = caps.resolveVideo(preset, aspectRatio)
        val inputSize = caps.glInputSizeFor(config.size)
        val surface = renderer.requestInputSurface(inputSize.width, inputSize.height)
        if (surface == null) {
            scheduleGlFallback("Surface OpenGL tidak dapat dibuat (memori GPU penuh?)")
            return null
        }
        return surface
    }

    private fun onGlOutputAvailable(holder: SurfaceHolder) {
        if (released || !useGlPipeline) return
        val surface = holder.surface ?: return
        if (!surface.isValid) return
        val renderer = glRenderer ?: return
        // Rotation changes recreate/resize the SurfaceView, so the matrix is refreshed here.
        applyGlOrientation(renderer)
        if (!glOutputAttached) {
            glOutputAttached = true
            val width = glOutputWidth.takeIf { it > 0 } ?: holder.surfaceFrame.width()
            val height = glOutputHeight.takeIf { it > 0 } ?: holder.surfaceFrame.height()
            glOutputWidth = width
            glOutputHeight = height
            renderer.attachOutput(surface, width, height)
        }
        surfaceReady = true
        when {
            cameraDevice == null -> openInternal(currentIdOrDefault())
            session == null -> createPreviewSession()
        }
    }

    private fun scheduleGlFallback(message: String) {
        notifyMain { listener.onNotice(message) }
        cameraHandler.post { fallbackToDirect(message) }
    }

    private fun fallbackToDirect(message: String) {
        if (!useGlPipeline || released) return
        useGlPipeline = false
        surfaceReady = false
        closeSession()
        cameraDevice?.close()
        cameraDevice = null
        releaseGlEngine()
        notifyMain {
            listener.onGlFallback(message)
            listener.onEngineState(PreviewPipeline.DIRECT, stabilization)
        }
    }

    private fun releaseGlEngine() {
        glHolderCallback?.let { callback -> glView?.holder?.removeCallback(callback) }
        glHolderCallback = null
        glView = null
        glOutputAttached = false
        glOutputWidth = 0
        glOutputHeight = 0
        glRenderer?.shutdown()
        glRenderer = null
    }

    /** Gyro-EIS only runs inside the OpenGL pipeline; OIS is pure Camera2 metadata. */
    private fun updateGyroState() {
        val eis = stabilization.usesGyroEis &&
            useGlPipeline &&
            gyroStabilizer.isAvailable
        gyroStabilizer.setTuning(StabilizerTuning.forMode(stabilization))
        gyroStabilizer.setEnabled(eis)
        glRenderer?.setStabilizer(if (eis) gyroStabilizer else null, eis)
    }

    /**
     * Feeds the sensor orientation, the current display rotation and the lens facing to the GL
     * renderer. Preview frames are rotated upright and mirrored for the front lens there; encoder
     * frames counter-rotate that upright picture so `setOrientationHint()` lands it upright.
     *
     * The *display* rotation is deliberate: the preview follows the portrait-locked UI, while the
     * capture side takes the phone's physical rotation from [jpegOrientation].
     */
    private fun applyGlOrientation(renderer: CameraGlRenderer) {
        val caps = capabilities ?: return
        renderer.setOrientation(
            caps.sensorOrientation,
            displayRotationDegrees(),
            caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
        )
    }

    // ---------------------------------------------------------------- fast shutter hint

    /** AE observation used to bias the shutter towards 1/(2·fps) while Smooth+ is active. */
    private fun evaluateFastShutter(result: TotalCaptureResult) {
        if (!fastShutterEnabled()) return
        val caps = capabilities ?: return
        val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        val now = SystemClock.elapsedRealtime()
        val target = caps.fastShutterTarget(currentFps())
        if (target <= 0L) return

        if (!fastShutter.locked) {
            if (now - fastShutter.lastCheckMs < FAST_SHUTTER_INTERVAL_MS) return
            fastShutter.lastCheckMs = now
            if (exposure < (target * 3L) / 2L) return
            val boostedIso = (iso.toDouble() * exposure / target).roundToInt()
            if (boostedIso > caps.isoRange.last / 2) return
            fastShutter.lock(caps.clampIso(boostedIso), target)
            refreshRepeatingRequest()
        } else if (now - fastShutter.lastCheckMs > FAST_SHUTTER_HOLD_MS) {
            fastShutter.reset()
            fastShutter.lastCheckMs = now
            refreshRepeatingRequest()
        }
    }

    private fun fastShutterEnabled(): Boolean {
        if (!stabilization.usesGyroEis) return false
        if (manual.isPro) return false
        if (highSpeedSession || capturingPhoto) return false
        val caps = capabilities ?: return false
        if (!caps.supportsManualSensor) return false
        return session != null
    }

    private fun currentFps(): Int = capabilities?.resolveVideo(preset, aspectRatio)?.fps ?: 30

    private val fastShutterCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            evaluateFastShutter(result)
        }
    }

    // ---------------------------------------------------------------- capture helpers

    /**
     * Locks focus (and starts an AE precapture) before the still is taken. A
     * `TEMPLATE_STILL_CAPTURE` fired while AF is still hunting is the usual reason a 12 MP photo
     * comes out soft, so the capture waits for `FOCUSED_LOCKED`/`NOT_FOCUSED_LOCKED` or for
     * [PRECAPTURE_TIMEOUT_MS], whichever comes first.
     */
    private fun startPrecapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        preview: Surface,
        caps: CameraCapabilities
    ) {
        val manualFocus = manual.isPro && manual.manualFocus
        if (!caps.supportsAutoFocus || manualFocus) {
            captureStill(device, session, caps)
            return
        }
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                applyPreviewSettings(this, caps)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                set(
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START
                )
            }
            session.capture(builder.build(), precaptureCallback, cameraHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "AF precapture rejected, capturing immediately", t)
            captureStill(device, session, caps)
            return
        }
        val deadline = Runnable { captureStill(device, session, caps) }
        precaptureDeadline = deadline
        cameraHandler.postDelayed(deadline, PRECAPTURE_TIMEOUT_MS)
    }

    private val precaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            if (!capturingPhoto || photoCaptureIssued) return
            val afState = result.get(CaptureResult.CONTROL_AF_STATE)
            val settled = afState == null ||
                afState == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                afState == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            if (!settled) return
            val caps = capabilities ?: return
            val device = cameraDevice ?: return
            captureStill(device, session, caps)
        }
    }

    private fun captureStill(
        device: CameraDevice,
        session: CameraCaptureSession,
        caps: CameraCapabilities
    ) {
        if (photoCaptureIssued) return
        photoCaptureIssued = true
        cancelPrecaptureDeadline()
        val reader = photoReader
        if (reader == null) {
            failPhoto("Sesi foto tidak tersedia")
            return
        }
        try {
            session.capture(
                buildStillRequest(device, reader.surface, caps, highQuality = true),
                null,
                cameraHandler
            )
        } catch (t: Throwable) {
            Log.w(TAG, "High-quality still request rejected, retrying plain", t)
            try {
                session.capture(
                    buildStillRequest(device, reader.surface, caps, highQuality = false),
                    null,
                    cameraHandler
                )
            } catch (t2: Throwable) {
                Log.e(TAG, "Still capture failed", t2)
                failPhoto("Gagal memotret")
            }
        }
    }

    private fun buildStillRequest(
        device: CameraDevice,
        target: Surface,
        caps: CameraCapabilities,
        highQuality: Boolean
    ): CaptureRequest =
        device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(target)
            applyBaseSettings(this, caps, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            if (highQuality) applyStillQuality(this, caps)
            // AF/AE stay locked from the precapture trigger; IDLE keeps the lock on this frame.
            set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
            set(CaptureRequest.JPEG_QUALITY, JPEG_QUALITY)
        }.build()

    /**
     * Swaps the preview's "flat" OFF processing for the slowest still pipeline the sensor
     * advertises. EDGE/NR HIGH_QUALITY are what remove the soft, blotchy look of indoor shots;
     * COLOR_CORRECTION and TONEMAP HIGH_QUALITY have no availability list (mandatory modes), so the
     * caller retries without them if the device still rejects the request.
     */
    private fun applyStillQuality(builder: CaptureRequest.Builder, caps: CameraCapabilities) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (caps.supportsEdgeHighQuality) {
            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
        }
        if (caps.supportsNoiseReductionHighQuality) {
            builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY
            )
        }
        builder.set(
            CaptureRequest.COLOR_CORRECTION_MODE,
            CameraMetadata.COLOR_CORRECTION_MODE_HIGH_QUALITY
        )
        builder.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_HIGH_QUALITY)
    }

    private fun cancelPrecaptureDeadline() {
        precaptureDeadline?.let { cameraHandler.removeCallbacks(it) }
        precaptureDeadline = null
    }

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
            photoCaptureIssued = false
            cancelPrecaptureDeadline()
            notifyMain { listener.onPhotoCaptureState(false) }
            createPreviewSession()
        }
    }

    private fun failPhoto(message: String) {
        cancelPrecaptureDeadline()
        photoReader?.close()
        photoReader = null
        capturingPhoto = false
        photoCaptureIssued = false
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
        closeRecordingPfd()
        recorderError = null
        val descriptor = if (pending.file == null) {
            context.contentResolver.openFileDescriptor(pending.uri, "rw")
        } else {
            null
        }
        recordingPfd = descriptor
        return try {
            try {
                buildRecorder(config, pending, descriptor?.fileDescriptor, useHevc = config.preset.hevc)
            } catch (t: Throwable) {
                if (!config.preset.hevc) throw t
                Log.w(TAG, "HEVC encoder unavailable, falling back to H.264", t)
                buildRecorder(config, pending, descriptor?.fileDescriptor, useHevc = false)
            }
        } catch (t: Throwable) {
            closeRecordingPfd()
            throw t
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
        try {
            recorder.apply {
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
                setOnErrorListener { _, what, extra ->
                    recorderError = "what=$what extra=$extra"
                    Log.e(TAG, "MediaRecorder error what=$what extra=$extra")
                    // A dead recorder makes stop() throw; end the clip from the camera thread.
                    cameraHandler.post { if (recording) stopRecordingInternal() }
                }
                setOnInfoListener { _, what, extra ->
                    Log.i(TAG, "MediaRecorder info what=$what extra=$extra")
                }
                prepare()
            }
            Log.i(
                TAG,
                "Recording ${config.size.width}x${config.size.height}@${config.fps}fps " +
                    "${if (useHevc) "HEVC" else "H.264"} " +
                    "${config.preset.bitrate / 1_000_000}Mbps"
            )
            return recorder
        } catch (t: Throwable) {
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
            throw t
        }
    }

    private fun stopRecordingInternal() {
        cameraHandler.removeCallbacks(amplitudePoll)
        val recorder = mediaRecorder
        val pending = pendingVideo
        val usedGl = encoderUsesGl
        val duration = if (recording) SystemClock.elapsedRealtime() - recordingStartMs else 0L
        recording = false
        try {
            session?.stopRepeating()
        } catch (t: Throwable) {
            Log.w(TAG, "stopRepeating during record stop failed", t)
        }
        // Drain any in-flight GL swapBuffers() before MediaRecorder touches the surface.
        if (usedGl) {
            glRenderer?.pauseEncoderAndWait()
        } else {
            glRenderer?.setEncoderEnabled(false)
        }
        val glFrames = if (usedGl) glRenderer?.encoderFrameCount() ?: 0L else -1L
        val glSpanMs = if (usedGl) glRenderer?.encoderElapsedMs() ?: 0L else 0L
        var stoppedCleanly = true
        var failureReason: String? = null
        if (recorder != null) {
            // stop() throws "stop failed." when the muxer never saw a frame or when the clip is
            // shorter than one frame. Neither can produce a playable file, so the recorder is
            // reset instead and the pending MediaStore entry is discarded below.
            if (usedGl && glFrames == 0L) {
                stoppedCleanly = false
                failureReason = "Gagal menyimpan: encoder OpenGL tidak menerima frame"
                Log.e(TAG, "MediaRecorder.stop skipped: no frame reached the GL encoder " +
                    "(duration=${duration}ms)")
            } else if (duration < MIN_RECORDING_MS) {
                stoppedCleanly = false
                failureReason = "Rekaman terlalu singkat / dibatalkan"
                Log.w(
                    TAG,
                    "MediaRecorder.stop skipped: duration=${duration}ms glFrames=$glFrames"
                )
            } else {
                try {
                    recorder.stop()
                } catch (t: Throwable) {
                    Log.e(
                        TAG,
                        "MediaRecorder.stop failed (duration=${duration}ms glFrames=$glFrames " +
                            "glSpan=${glSpanMs}ms recorderError=$recorderError)",
                        t
                    )
                    stoppedCleanly = false
                    failureReason = "Gagal menyimpan video (${t.message ?: t.javaClass.simpleName})"
                }
            }
        }
        // Destroy the EGL surface while MediaRecorder still owns its input surface.
        releaseGlEncoder()
        if (recorder != null) {
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
        }
        recorderError = null
        mediaRecorder = null
        closeRecordingPfd()
        pendingVideo = null
        var uri: Uri? = null
        if (pending != null) {
            uri = if (stoppedCleanly) {
                runCatching { MediaStoreSaver.finalizeVideo(context, pending) }
                    .onFailure {
                        Log.e(TAG, "finalizeVideo failed", it)
                        failureReason = "Gagal memfinalisasi video di MediaStore"
                    }
                    .getOrNull()
            } else {
                MediaStoreSaver.discardVideo(context, pending)
                null
            }
        }
        notifyMain { listener.onRecordingStopped(uri, duration, failureReason) }
        audioRouter?.resumeMeter()
        createPreviewSession()
    }

    private fun failRecording(message: String) {
        cameraHandler.removeCallbacks(amplitudePoll)
        if (encoderUsesGl) {
            glRenderer?.pauseEncoderAndWait()
        } else {
            glRenderer?.setEncoderEnabled(false)
        }
        Log.e(TAG, "failRecording: $message (recorderError=$recorderError)")
        releaseGlEncoder()
        mediaRecorder?.let { recorder ->
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
        }
        mediaRecorder = null
        recorderError = null
        closeRecordingPfd()
        pendingVideo?.let { MediaStoreSaver.discardVideo(context, it) }
        pendingVideo = null
        recording = false
        audioRouter?.resumeMeter()
        notifyMain { listener.onError(message) }
        createPreviewSession()
    }

    private fun closeRecordingPfd() {
        runCatching { recordingPfd?.close() }
        recordingPfd = null
    }

    private fun releaseGlEncoder() {
        if (!encoderUsesGl) return
        encoderUsesGl = false
        glRenderer?.releaseEncoder()
    }

    // ---------------------------------------------------------------- request builders

    private fun applyPreviewSettings(builder: CaptureRequest.Builder, caps: CameraCapabilities) {
        applyBaseSettings(builder, caps, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        // The live preview deliberately runs the flat ISP profile; stills opt into HIGH_QUALITY.
        applyProcessing(builder, caps)
    }

    /** 3A, fps range, zoom and stabilisation shared by the preview, record and still requests. */
    private fun applyBaseSettings(
        builder: CaptureRequest.Builder,
        caps: CameraCapabilities,
        afMode: Int
    ) {
        val config = caps.resolveVideo(preset, aspectRatio)
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange(caps, config))
        applyZoom(builder, caps, config.highSpeed)
        applyManualControls(builder, caps, afMode)
        applyStabilization(builder, caps, config.highSpeed)
    }

    private fun applyRecordSettings(builder: CaptureRequest.Builder, config: ResolvedVideoConfig) {
        val caps = capabilities ?: return
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange(caps, config))
        applyZoom(builder, caps, config.highSpeed)
        // Constrained high-speed sessions only accept AUTO 3A, so manual sensor values are skipped.
        if (config.highSpeed) {
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        } else {
            applyManualControls(builder, caps, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        applyStabilization(builder, caps, config.highSpeed)
        applyProcessing(builder, caps)
    }

    /**
     * FPS range for the request. ACTION pins the highest fixed rate (30 fps on the CM7) so AE has
     * no room to trade shutter speed for gain while the operator is moving — a slow shutter during
     * a footstep is exactly the motion blur gyro-EIS cannot remove.
     */
    private fun targetFpsRange(caps: CameraCapabilities, config: ResolvedVideoConfig): Range<Int> {
        if (config.highSpeed) return config.fpsRange
        if (stabilization == StabilizationMode.ACTION) return caps.steadyFpsRange(config.fps)
        return caps.fpsRangeFor(config.fps)
    }

    /**
     * Applies the pinch/quick-zoom ratio. High-speed constrained sessions only accept a narrow set
     * of keys, so they keep the sensor's own framing.
     */
    private fun applyZoom(
        builder: CaptureRequest.Builder,
        caps: CameraCapabilities,
        highSpeed: Boolean
    ) {
        if (highSpeed || !caps.supportsZoom) return
        builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, caps.clampZoom(zoomRatio))
    }

    /**
     * Layer 1 of [StabilizationMode.SMOOTH] / [StabilizationMode.ACTION]: hardware stabilisation.
     *
     * OIS is preferred when the lens reports it — ACTION keeps it on for the back camera too, it is
     * the only layer that removes the shake before it reaches the sensor.
     * `CONTROL_VIDEO_STABILIZATION_MODE_ON` is only requested when OIS is not active — Camera2
     * rejects both at once on most devices — so the software gyro-EIS crop in `CameraGlRenderer`
     * stays the second layer. High-speed constrained sessions reject these keys entirely.
     */
    private fun applyStabilization(
        builder: CaptureRequest.Builder,
        caps: CameraCapabilities,
        highSpeed: Boolean
    ) {
        if (highSpeed) return
        val software = stabilization.usesGyroEis
        val oisOn = stabilization != StabilizationMode.OFF && caps.supportsOpticalStabilization
        if (caps.hasOpticalStabilizationKey) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (oisOn) {
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                } else {
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                }
            )
        }
        if (caps.hasVideoStabilizationKey) {
            val videoStabOn = software && caps.supportsVideoStabilization && !oisOn
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (videoStabOn) {
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                } else {
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                }
            )
        }
    }

    /**
     * AUTO keeps Camera2 3A running (with EV / AE-lock / AWB-lock on top); PRO turns AE off and
     * drives SENSOR_SENSITIVITY + SENSOR_EXPOSURE_TIME from the sliders. The fast-shutter hint uses
     * the same manual keys for a moment, with an ISO that preserves the AE exposure, so Smooth+
     * recordings do not blur. Every value is clamped through [CameraCapabilities].
     */
    private fun applyManualControls(
        builder: CaptureRequest.Builder,
        caps: CameraCapabilities,
        afMode: Int
    ) {
        val pro = manual.isPro && caps.supportsManualSensor
        val fastShutterLock = !pro && fastShutter.locked && caps.supportsManualSensor
        if (pro) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, caps.clampIso(manual.iso))
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, caps.clampShutter(manual.shutterNanos))
        } else if (fastShutterLock) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, caps.clampIso(fastShutter.iso))
            builder.set(
                CaptureRequest.SENSOR_EXPOSURE_TIME,
                caps.clampShutter(fastShutter.shutterNanos)
            )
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
        when {
            caps.supportsNoiseReductionMinimal -> builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
            )
            caps.supportsNoiseReductionFast -> builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CameraMetadata.NOISE_REDUCTION_MODE_FAST
            )
            caps.supportsNoiseReductionOff -> builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CameraMetadata.NOISE_REDUCTION_MODE_OFF
            )
        }
        if (caps.supportsEdgeModeOff) {
            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        }
    }

    /** Rebuilds the running repeating request after a PRO slider, stabilisation or AE change. */
    private fun refreshRepeatingRequest() {
        val device = cameraDevice ?: return
        val caps = capabilities ?: return
        val current = session ?: return
        if (capturingPhoto || highSpeedSession) return
        val preview = previewTargetSurface() ?: return
        try {
            val template = if (recording) {
                CameraDevice.TEMPLATE_RECORD
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }
            val builder = device.createCaptureRequest(template).apply {
                addTarget(preview)
                if (recording && !encoderUsesGl) {
                    mediaRecorder?.surface?.let { addTarget(it) }
                }
                if (recording) {
                    applyRecordSettings(this, caps.resolveVideo(preset, aspectRatio))
                } else {
                    applyPreviewSettings(this, caps)
                }
            }
            current.setRepeatingRequest(builder.build(), fastShutterCallback, cameraHandler)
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

    /**
     * Rotation handed to `MediaRecorder.setOrientationHint()` and to
     * `CaptureRequest.JPEG_ORIENTATION`. Same `PreviewGeometry` helper the GL renderer uses, but fed
     * with the phone's *physical* rotation: the activity is portrait-locked, so the display
     * rotation would always say "portrait" and a landscape photo or clip would be stored sideways.
     *
     * The encoder quad keeps undoing the `SurfaceTexture` turn (see
     * `CameraGlRenderer.composeEncoderMatrix`), so the stored frames are the sensor buffer and this
     * hint describes them exactly, whichever way the phone is held.
     */
    private fun jpegOrientation(): Int {
        val caps = capabilities ?: return 90
        return PreviewGeometry.rotationDegrees(
            sensorOrientation = caps.sensorOrientation,
            displayRotationDegrees = captureRotationDegrees(),
            frontFacing = caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
        )
    }

    /**
     * Rotation the capture geometry follows: the phone's physical orientation, because the
     * activity is locked to portrait and [displayRotationDegrees] therefore stays 0.
     */
    private fun captureRotationDegrees(): Int =
        if (deviceRotationDegrees == DeviceOrientation.UNKNOWN) {
            displayRotationDegrees()
        } else {
            deviceRotationDegrees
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
        val primary = ids.filter { it == CameraCapabilities.MAIN_BACK_ID || it == FRONT_ID }.sorted()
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

    /** Shutter/ISO pair the fast-shutter hint holds while AE is temporarily switched off. */
    private class FastShutterState {
        var locked = false
            private set
        var iso = 0
            private set
        var shutterNanos = 0L
            private set
        var lastCheckMs = 0L

        fun lock(iso: Int, shutterNanos: Long) {
            this.iso = iso
            this.shutterNanos = shutterNanos
            locked = true
        }

        fun reset() {
            locked = false
            iso = 0
            shutterNanos = 0L
        }
    }

    private companion object {
        const val TAG = "CamonProCamera"

        /** Camera id of the front lens on every device this app targets. */
        const val FRONT_ID = "1"

        const val MIN_RECORDING_MS = 300L
        const val MIN_DB = -60f
        const val AMPLITUDE_INTERVAL_MS = 100L
        const val FAST_SHUTTER_INTERVAL_MS = 1200L
        const val FAST_SHUTTER_HOLD_MS = 4000L

        /** How long the still waits for AF/AE to settle before capturing anyway. */
        const val PRECAPTURE_TIMEOUT_MS = 1500L

        /** Highest JPEG quality; the encoder still caps the file at the advertised size. */
        const val JPEG_QUALITY = 98.toByte()
    }
}
