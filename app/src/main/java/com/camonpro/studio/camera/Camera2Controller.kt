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
import java.io.File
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

        /**
         * The clip is finished. [stabilizationQueued] means an `ACTION` recording went to
         * [onStabilizePending] instead of the album, so [uri] is null by design and not a failure.
         */
        fun onRecordingStopped(
            uri: Uri?,
            durationMs: Long,
            failureReason: String? = null,
            stabilizationQueued: Boolean = false
        )

        /**
         * An `ACTION` clip is ready to be stabilised off the camera thread; the receiver owns the
         * raw file and must delete it once it is done with it.
         */
        fun onStabilizePending(job: StabilizeJob) = Unit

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

        /** Front-preview mirror actually applied by the GL matrix (or the TextureView fallback). */
        fun onMirrorPreviewChanged(enabled: Boolean) = Unit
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

    /** Orientation hint the running clip was prepared with; reused by the offline pass. */
    private var recordingOrientationHint = 90

    /** True while the running clip is a raw `ACTION` recording waiting for post-processing. */
    private var postProcessRecording = false

    /** Scratch file that raw `ACTION` clip is recorded into; null for every other mode. */
    private var rawVideoFile: File? = null

    /** Config of the running clip, needed for the FOV the offline warp is calibrated against. */
    private var recordingConfig: ResolvedVideoConfig? = null

    /** Name the running clip (stabilised, or its raw fallback) is saved under. */
    private var pendingDisplayName: String = ""

    /** Last `MediaRecorder.OnErrorListener` payload; explains a failing `stop()`. */
    @Volatile
    private var recorderError: String? = null

    private var released = false

    /** Set by the fast-shutter hint when AE picked a shutter slow enough to blur gyro-EIS. */
    private val fastShutter = FastShutterState()

    /**
     * Front-preview mirror requested by the UI. The camera stream is *not* mirrored by the HAL, so
     * this is the only place the selfie preview can be flipped; recorded frames stay unmirrored.
     */
    private var mirrorPreview = false

    /**
     * Set when the device rejected a constrained high-speed session: the next attempt negotiates a
     * standard 30 fps session instead of failing the recording.
     */
    private var forceStandardSession = false

    /** Action queued behind the `onClosed` of the session currently being torn down. */
    private var pendingSessionAction: (() -> Unit)? = null
    private var closingSession: CameraCaptureSession? = null
    private var previewRetried = false

    private val sessionCloseTimeout = Runnable {
        if (pendingSessionAction != null) {
            Log.w(TAG, "onClosed did not arrive, continuing without it")
            runPendingSessionAction()
        }
    }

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
        renderer.setMirrorPreview(mirrorPreview)
        applyGlOrientation(renderer)
        applyLensEnhancement(renderer)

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
            // A new preset deserves a fresh high-speed attempt.
            forceStandardSession = false
            val caps = capabilities ?: return@post
            val config = configFor(caps)
            publishPreviewLayout(caps, config)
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
            forceStandardSession = false
            val caps = capabilities ?: return@post
            val config = configFor(caps)
            publishPreviewLayout(caps, config)
            notifyMain { listener.onCameraReady(caps) }
            if (cameraDevice != null) createPreviewSession()
        }
    }

    /**
     * Front-camera preview mirror toggle. The GL matrix reads it on the next frame, so switching it
     * never restarts the session; the TextureView fallback reads the same flag from the UI state.
     * Recorded frames are never mirrored, so saved clips stay readable either way.
     */
    fun setMirrorPreview(enabled: Boolean) {
        cameraHandler.post {
            if (mirrorPreview == enabled) return@post
            mirrorPreview = enabled
            glRenderer?.setMirrorPreview(enabled)
            notifyMain { listener.onMirrorPreviewChanged(enabled) }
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

    /** OFF / OIS / SMOOTH+ / ACTION. Also drives the gyroscope registration. */
    fun setStabilization(newMode: StabilizationMode) {
        cameraHandler.post {
            if (stabilization == newMode) return@post
            if (recording) {
                // ACTION owns the gyroscope for its log while a clip runs; switching mid-clip would
                // leave the clip with a gap in the trajectory it is about to be stabilised with.
                notifyMain { listener.onNotice("Hentikan rekaman sebelum mengganti stabilisasi") }
                return@post
            }
            stabilization = newMode
            fastShutter.reset()
            updateGyroState()
            refreshRepeatingRequest()
            if (newMode.usesRealtimeGyroEis && !useGlPipeline) {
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
            // The fast-shutter hint drives AE off with its own exposure; a still taken under that
            // lock comes out wrong, so drop it before the capture sequence starts.
            fastShutter.reset()
            // Wait for the preview session to be released before the still session is created.
            closeSessionThen { beginPhotoCapture() }
        }
    }

    private fun beginPhotoCapture() {
        if (released || capturingPhoto) return
        val device = cameraDevice ?: return
        val caps = capabilities ?: return
        val preview = previewTargetSurface() ?: return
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
                sessionCallback(
                    onConfigured = { session ->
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
                    },
                    onConfigureFailed = { failPhoto("Sesi foto tidak didukung") }
                ),
                cameraHandler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to start photo session", t)
            failPhoto("Gagal menyiapkan foto")
        }
    }

    fun startRecording() {
        cameraHandler.post {
            if (recording || capturingPhoto) return@post
            // Orientation hint and preview matrix must match the phone as it is held right now.
            glRenderer?.let { applyGlOrientation(it) }
            // The preview session has to be gone before the record session is configured.
            closeSessionThen { beginRecording() }
        }
    }

    private fun beginRecording() {
        if (released || recording || capturingPhoto) return
        val device = cameraDevice ?: return
        val preview = previewTargetSurface() ?: return
        val caps = capabilities ?: return
        val config = configFor(caps)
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
            // ACTION records raw OIS frames into a scratch file and stabilises them afterwards;
            // every other mode writes straight into its MediaStore entry as before.
            val postProcess = stabilization.usesPostProcessStabilization &&
                gyroStabilizer.isAvailable &&
                !config.highSpeed
            if (stabilization.usesPostProcessStabilization && !postProcess) {
                notifyMain {
                    listener.onNotice(
                        if (config.highSpeed) {
                            "ACTION tidak tersedia pada sesi high-speed; merekam tanpa post-stab"
                        } else {
                            "Giroskop tidak tersedia — merekam tanpa stabilisasi ACTION"
                        }
                    )
                }
            }
            val pending = if (postProcess) null else MediaStoreSaver.createPendingVideo(context)
            val rawFile = if (postProcess) MediaStoreSaver.createTempVideoFile(context) else null
            pendingDisplayName = pending?.displayName ?: MediaStoreSaver.newDisplayName("ProCamVideo")
            pendingVideo = pending
            rawVideoFile = rawFile
            postProcessRecording = postProcess
            recordingConfig = config
            recordingOrientationHint = jpegOrientation()
            val recorder = prepareRecorder(config, pending, rawFile, recordingOrientationHint)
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
                    sessionCallback(
                        onConfigured = { session ->
                            val constrained = session as? CameraConstrainedHighSpeedCaptureSession
                            if (constrained == null) {
                                failRecording("High-speed session tidak tersedia")
                            } else {
                                this@Camera2Controller.session = constrained
                                highSpeedSession = true
                                try {
                                    recorder.start()
                                    recordingStartMs = SystemClock.elapsedRealtime()
                                    recording = true
                                    postProcessRecording = false
                                    notifyMain { listener.onRecordingStarted() }
                                    cameraHandler.post(amplitudePoll)
                                    val request = device
                                        .createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                        .apply {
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
                        },
                        onConfigureFailed = {
                            // Safe fallback: this device advertises 60 fps but refuses the
                            // constrained session, so record 30 fps on a standard session.
                            forceStandardSession = true
                            failRecording(
                                "High-speed ditolak perangkat, merekam 30fps",
                                fallbackToStandard = true
                            )
                        }
                    ),
                    cameraHandler
                )
            } else {
                device.createCaptureSession(
                    surfaces,
                    sessionCallback(
                        onConfigured = { session ->
                            this@Camera2Controller.session = session
                            try {
                                recorder.start()
                                recordingStartMs = SystemClock.elapsedRealtime()
                                recording = true
                                startGyroLogIfNeeded()
                                if (encoderUsesGl) glRenderer?.setEncoderEnabled(true)
                                notifyMain { listener.onRecordingStarted() }
                                cameraHandler.post(amplitudePoll)
                                val request = device
                                    .createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                    .apply {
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
                        },
                        onConfigureFailed = {
                            failRecording("Konfigurasi rekaman ditolak perangkat")
                        }
                    ),
                    cameraHandler
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to prepare recorder", t)
            failRecording("MediaRecorder gagal disiapkan")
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
        forceStandardSession = false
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
            val config = configFor(caps)
            publishPreviewLayout(caps, config)
            glRenderer?.let { renderer ->
                renderer.setMirrorPreview(mirrorPreview)
                applyGlOrientation(renderer)
                applyLensEnhancement(renderer)
            }
            notifyMain {
                listener.onCameraReady(caps)
                listener.onEngineState(currentPipeline(), stabilization)
                listener.onZoomChanged(effectiveZoom())
            }
            updateGyroState()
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
        ultrawideLens?.let {
            Log.i(
                TAG,
                "Hidden ultrawide lens id=${it.cameraId} label=${it.zoomLabel} " +
                    "fov=${it.horizontalFovDegrees}°"
            )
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

    /**
     * Rebuilds the preview session. The running session is closed *first* and the new one is only
     * created once the device has released it (`onClosed`): creating a session while the previous
     * one is still being torn down is what made 4K/2K switches flash "Konfigurasi preview ditolak
     * perangkat". Waiting also guarantees the OES `SurfaceTexture` is only released after the
     * camera stopped writing into it.
     */
    private fun createPreviewSession() {
        if (released || !surfaceReady) return
        closeSessionThen { configurePreviewSession() }
    }

    private fun configurePreviewSession() {
        if (released || !surfaceReady) return
        val device = cameraDevice ?: return
        val caps = capabilities ?: return
        val preview = previewTargetSurface() ?: return
        try {
            device.createCaptureSession(
                listOf(preview),
                previewSessionCallback(device, caps, preview),
                cameraHandler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to create preview session", t)
            notifyMain { listener.onError("Gagal membuat sesi preview") }
        }
    }

    private fun previewSessionCallback(
        device: CameraDevice,
        caps: CameraCapabilities,
        preview: Surface
    ): CameraCaptureSession.StateCallback = sessionCallback(
        onConfigured = { session ->
            this@Camera2Controller.session = session
            previewRetried = false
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
        },
        onConfigureFailed = {
            // One retry on a brand-new session: a HAL that is still tearing down the previous
            // configuration refuses the first attempt but accepts the second.
            if (!previewRetried) {
                previewRetried = true
                Log.w(TAG, "Preview session rejected, retrying once")
                closeSessionThen { configurePreviewSession() }
            } else {
                previewRetried = false
                notifyMain { listener.onError("Konfigurasi preview ditolak perangkat") }
            }
        }
    )

    /**
     * Session callback factory. Preview, still and record sessions all go through it so the close
     * handshake in [closeSessionThen] works for every one of them: only the callback that owns the
     * session being torn down may resume the queued action.
     */
    private fun sessionCallback(
        onConfigured: (CameraCaptureSession) -> Unit,
        onConfigureFailed: () -> Unit
    ): CameraCaptureSession.StateCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) = onConfigured(session)

        override fun onConfigureFailed(session: CameraCaptureSession) = onConfigureFailed()

        override fun onClosed(session: CameraCaptureSession) {
            if (closingSession === session) runPendingSessionAction()
        }
    }

    /**
     * Closes the running session and runs [action] from its `onClosed` callback, with a timeout so a
     * HAL that never reports the close cannot wedge the camera. Every session switch goes through
     * here; [closeSession] stays for the paths that close the camera device right afterwards.
     */
    private fun closeSessionThen(action: () -> Unit) {
        if (released) return
        cancelPrecaptureDeadline()
        // A close is already in flight: replace the queued action instead of configuring a new
        // session while the HAL is still tearing the previous one down. Last request wins — it
        // carries the newest user intent (shutter, record, preset switch).
        if (pendingSessionAction != null) {
            pendingSessionAction = action
            return
        }
        val current = session
        if (current == null) {
            highSpeedSession = false
            action()
            return
        }
        pendingSessionAction = action
        closingSession = current
        session = null
        highSpeedSession = false
        try {
            current.stopRepeating()
        } catch (t: Throwable) {
            Log.w(TAG, "stopRepeating failed", t)
        }
        try {
            current.close()
        } catch (t: Throwable) {
            Log.w(TAG, "session.close failed", t)
            runPendingSessionAction()
            return
        }
        cameraHandler.postDelayed(sessionCloseTimeout, SESSION_CLOSE_TIMEOUT_MS)
    }

    private fun runPendingSessionAction() {
        cameraHandler.removeCallbacks(sessionCloseTimeout)
        closingSession = null
        val action = pendingSessionAction ?: return
        pendingSessionAction = null
        cameraHandler.post(action)
    }

    private fun closeSession() {
        cancelPrecaptureDeadline()
        cameraHandler.removeCallbacks(sessionCloseTimeout)
        pendingSessionAction = null
        closingSession = null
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
        // High-speed sessions only accept their own advertised sizes, so the negotiated config —
        // not the 1080p-capped preview size — decides the OES buffer.
        val inputSize = caps.previewSurfaceSizeFor(configFor(caps))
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
        applyLensEnhancement(renderer)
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

    /**
     * Gyro-EIS only runs inside the OpenGL pipeline; OIS is pure Camera2 metadata.
     *
     * The tuning is softened by whatever the hardware already does ([StabilizerAssist]): lens OIS
     * removes the high-frequency shake, and API 33 preview stabilization crops and shifts the whole
     * stream itself — running the full software correction on top of either is exactly the
     * rubber-banding the two competing loops produce while panning.
     */
    private fun updateGyroState() {
        val caps = capabilities
        val assist = when {
            caps == null -> StabilizerAssist.NONE
            // ACTION does not run the live warp at all: it records raw OIS frames and the offline
            // pass sizes its own crop from the clip's own trajectory.
            stabilization.usesPostProcessStabilization -> StabilizerAssist.OIS
            stabilization.usesRealtimeGyroEis && caps.supportsPreviewStabilization ->
                StabilizerAssist.HARDWARE_PREVIEW
            stabilization != StabilizationMode.OFF && caps.supportsOpticalStabilization ->
                StabilizerAssist.OIS
            else -> StabilizerAssist.NONE
        }
        val eis = stabilization.usesRealtimeGyroEis &&
            useGlPipeline &&
            gyroStabilizer.isAvailable
        gyroStabilizer.setTuning(StabilizerTuning.forMode(stabilization, assist))
        gyroStabilizer.setEnabled(eis)
        glRenderer?.setStabilizer(if (eis) gyroStabilizer else null, eis, stabilization)
    }

    /**
     * Tells the shader whether the hidden ultrawide sensor is the active lens. The enhancement is a
     * uniform switch, so a lens change never recompiles the program.
     */
    private fun applyLensEnhancement(renderer: CameraGlRenderer) {
        val ultrawide = ultrawideLens
        renderer.setUltrawideEnhance(ultrawide != null && cameraId == ultrawide.cameraId)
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

    private fun currentFps(): Int = capabilities?.let { configFor(it).fps } ?: 30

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
        pending: MediaStoreSaver.PendingVideo?,
        rawFile: File?,
        orientationHint: Int
    ): MediaRecorder {
        closeRecordingPfd()
        recorderError = null
        val descriptor = if (pending != null && pending.file == null) {
            context.contentResolver.openFileDescriptor(pending.uri, "rw")
        } else {
            null
        }
        recordingPfd = descriptor
        return try {
            try {
                buildRecorder(
                    config,
                    pending,
                    rawFile,
                    descriptor?.fileDescriptor,
                    orientationHint,
                    useHevc = config.preset.hevc
                )
            } catch (t: Throwable) {
                if (!config.preset.hevc) throw t
                Log.w(TAG, "HEVC encoder unavailable, falling back to H.264", t)
                buildRecorder(
                    config,
                    pending,
                    rawFile,
                    descriptor?.fileDescriptor,
                    orientationHint,
                    useHevc = false
                )
            }
        } catch (t: Throwable) {
            closeRecordingPfd()
            throw t
        }
    }

    private fun buildRecorder(
        config: ResolvedVideoConfig,
        pending: MediaStoreSaver.PendingVideo?,
        rawFile: File?,
        fileDescriptor: java.io.FileDescriptor?,
        orientationHint: Int,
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
                when {
                    fileDescriptor != null -> setOutputFile(fileDescriptor)
                    rawFile != null -> setOutputFile(rawFile.absolutePath)
                    else -> setOutputFile(pending!!.file!!.absolutePath)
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
                setOrientationHint(orientationHint)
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
        val rawFile = rawVideoFile
        val postProcess = postProcessRecording
        rawVideoFile = null
        postProcessRecording = false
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
        // Always close the log: leaving it open would keep the gyroscope registered at
        // SENSOR_DELAY_FASTEST for the rest of the session.
        val gyroLog = if (postProcess) gyroStabilizer.endRecordingLog() else null
        val stabilizeJob = if (stoppedCleanly && rawFile != null && gyroLog != null) {
            buildStabilizeJob(rawFile, duration, gyroLog)
        } else {
            null
        }
        if (rawFile != null) {
            if (stabilizeJob == null) {
                // No post-processing: keep the footage. Either the gyro log was empty or the clip
                // was never stopped cleanly, and a raw clip in the album beats a lost one.
                uri = if (stoppedCleanly) {
                    runCatching {
                        MediaStoreSaver.saveVideoFile(context, rawFile, pendingDisplayName)
                    }.onFailure {
                        Log.e(TAG, "Saving the raw ACTION clip failed", it)
                        failureReason = "Gagal menyimpan video"
                    }.getOrNull()
                } else {
                    failureReason = failureReason ?: "Rekaman terlalu singkat / dibatalkan"
                    null
                }
                runCatching { rawFile.delete() }
            }
        }
        notifyMain {
            listener.onRecordingStopped(
                uri = uri,
                durationMs = duration,
                failureReason = failureReason,
                stabilizationQueued = stabilizeJob != null
            )
        }
        stabilizeJob?.let { job -> notifyMain { listener.onStabilizePending(job) } }
        audioRouter?.resumeMeter()
        createPreviewSession()
    }

    /**
     * Packages everything the offline stabiliser needs. Returns null when the gyro log is empty,
     * in which case the caller keeps the raw clip instead of running a pass that cannot do anything.
     */
    private fun buildStabilizeJob(
        rawFile: File,
        durationMs: Long,
        log: GyroLog
    ): StabilizeJob? {
        val caps = capabilities
        val config = recordingConfig
        if (caps == null || config == null || log.isEmpty) {
            Log.w(TAG, "No gyro samples for the ACTION clip (samples=${log.size}); keeping raw")
            return null
        }
        val frontFacing = caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
        // Same rotation the live encoder used, so the warp lands on the same picture.
        val rotation = PreviewGeometry.rotationDegrees(
            sensorOrientation = caps.sensorOrientation,
            displayRotationDegrees = displayRotationDegrees(),
            frontFacing = frontFacing
        )
        val uprightAspect = PreviewGeometry.rotatedAspect(
            inputWidth = config.size.width,
            inputHeight = config.size.height,
            rotationDegrees = rotation
        )
        val fov = PreviewGeometry.tanHalfFov(uprightAspect)
        return StabilizeJob(
            rawFile = rawFile,
            gyroLog = log,
            orientationHint = recordingOrientationHint,
            quadRotationDegrees = PreviewGeometry.encoderQuadRotation(rotation),
            tanHalfFovX = fov[0],
            tanHalfFovY = fov[1],
            frontFacing = frontFacing,
            displayName = pendingDisplayName.ifEmpty {
                MediaStoreSaver.newDisplayName("ProCamVideo")
            },
            durationMs = durationMs
        )
    }

    /**
     * Anchors the gyro log to the clock reading the muxer will rebase the clip's timestamps onto.
     * Called right after `MediaRecorder.start()` so the first frame's presentation time maps to the
     * first logged sample.
     */
    private fun startGyroLogIfNeeded() {
        if (!postProcessRecording) return
        gyroStabilizer.beginRecordingLog(SystemClock.elapsedRealtimeNanos())
    }

    private fun failRecording(message: String, fallbackToStandard: Boolean = false) {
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
        rawVideoFile?.let { runCatching { it.delete() } }
        rawVideoFile = null
        if (postProcessRecording) gyroStabilizer.endRecordingLog()
        postProcessRecording = false
        recording = false
        audioRouter?.resumeMeter()
        if (fallbackToStandard) {
            // Keep the user informed but do not treat it as an error: the retry records at 30 fps.
            notifyMain { listener.onNotice(message) }
            cameraHandler.post { beginRecording() }
            return
        }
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
        val config = configFor(caps)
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
     * a footstep is exactly the motion blur gyro-EIS cannot remove. Every other mode accepts the
     * flexible range the sensor advertises (`[15, 30]` / `[5, 30]`) so an indoor scene can lengthen
     * the exposure instead of spiking ISO into visible grain.
     */
    private fun targetFpsRange(caps: CameraCapabilities, config: ResolvedVideoConfig): Range<Int> {
        if (config.highSpeed) return config.fpsRange
        if (stabilization == StabilizationMode.ACTION) return caps.steadyFpsRange(config.fps)
        return caps.flexibleFpsRange(config.fps)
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
     * Layer 1 of [StabilizationMode.SMOOTH]: hardware stabilisation.
     *
     * `CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION` (API 33+) is preferred when the HAL
     * advertises it: it stabilises the preview *and* the recorded stream with the device's own crop,
     * which is what the stock camera uses. It is mutually exclusive with lens OIS, exactly like
     * `CONTROL_VIDEO_STABILIZATION_MODE_ON`, so OIS is only requested when preview stabilization is
     * not. Either way the software gyro-EIS warp in `CameraGlRenderer` stays the second layer, but
     * softened by `StabilizerAssist` so the two do not fight.
     *
     * [StabilizationMode.ACTION] takes the opposite route: the frames it records must stay *raw*, so
     * lens OIS is kept **on** (it removes the high-frequency shake and the motion blur of an indoor
     * shutter, and the offline pass only has to correct what is left) while the HAL video
     * stabiliser stays **off** — its crop-and-shift would move the very pixels the post-processor
     * is about to warp, and the gyro log could not predict it. High-speed constrained sessions
     * reject these keys entirely.
     */
    private fun applyStabilization(
        builder: CaptureRequest.Builder,
        caps: CameraCapabilities,
        highSpeed: Boolean
    ) {
        if (highSpeed) return
        val previewStab = stabilization.usesRealtimeGyroEis && caps.supportsPreviewStabilization
        val oisOn = stabilization != StabilizationMode.OFF &&
            caps.supportsOpticalStabilization &&
            !previewStab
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
            val mode = when {
                stabilization.usesPostProcessStabilization ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                previewStab -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                stabilization.usesRealtimeGyroEis &&
                    caps.supportsVideoStabilization && !oisOn ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, mode)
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

    /**
     * Live preview / video ISP processing.
     *
     * The old flat pipeline deliberately ran NR MINIMAL + EDGE OFF, which left fine sensor grain in
     * shadows and indoor walls even with stabilisation off. FAST is the low-latency pair: it keeps
     * up with 30/60 fps and 4K, removes the chroma/grain noise, and stays far away from the waxy,
     * 200 ms look of HIGH_QUALITY (which stills ask for in [applyStillQuality]). Every mode is
     * availability-checked, because sending an unadvertised mode rejects the whole request.
     */
    private fun applyProcessing(builder: CaptureRequest.Builder, caps: CameraCapabilities) {
        when {
            caps.supportsNoiseReductionFast -> builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CameraMetadata.NOISE_REDUCTION_MODE_FAST
            )
            caps.supportsNoiseReductionHighQuality -> builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY
            )
            caps.supportsNoiseReductionMinimal -> builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
            )
            caps.supportsNoiseReductionOff -> builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CameraMetadata.NOISE_REDUCTION_MODE_OFF
            )
        }
        when {
            caps.supportsEdgeFast -> builder.set(
                CaptureRequest.EDGE_MODE,
                CameraMetadata.EDGE_MODE_FAST
            )
            caps.supportsEdgeHighQuality -> builder.set(
                CaptureRequest.EDGE_MODE,
                CameraMetadata.EDGE_MODE_HIGH_QUALITY
            )
            caps.supportsEdgeModeOff -> builder.set(
                CaptureRequest.EDGE_MODE,
                CameraMetadata.EDGE_MODE_OFF
            )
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
                    applyRecordSettings(this, configFor(caps))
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

    /**
     * Negotiated video config for the running preset. [forceStandardSession] downgrades a 60 fps
     * preset to the 30 fps standard session after the device rejected the high-speed one.
     */
    private fun configFor(caps: CameraCapabilities): ResolvedVideoConfig =
        caps.resolveVideo(preset, aspectRatio, allowHighSpeed = !forceStandardSession)

    private fun publishPreviewLayout(caps: CameraCapabilities, config: ResolvedVideoConfig) {
        val previewSize = caps.previewSurfaceSizeFor(config)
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

        /**
         * Grace period for `CameraCaptureSession.onClosed` before the next session is configured
         * anyway. A HAL that never reports the close must not wedge the camera.
         */
        const val SESSION_CLOSE_TIMEOUT_MS = 400L

        /** Highest JPEG quality; the encoder still caps the file at the advertised size. */
        const val JPEG_QUALITY = 98.toByte()
    }
}
