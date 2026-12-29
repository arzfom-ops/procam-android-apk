package com.camonpro.studio.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.camonpro.studio.camera.GyroStabilizer
import com.camonpro.studio.camera.StabilizationMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Zero-copy Camera2 → GPU → {preview, encoder} pipeline.
 *
 * Camera2 writes into an external OES [SurfaceTexture]; every frame is colour graded by the
 * [ColorShaders] program and drawn twice from the same texture:
 *
 * 1. the preview window surface (`SurfaceView`), rotated upright for the current display
 *    (`sensorOrientation - displayRotation`), cover-fitted, mirrored exactly once for the front
 *    camera (see [composePreviewMatrix]) and warped by the timestamp-synced gyro-EIS homography;
 * 2. the `MediaRecorder` input surface while recording, never mirrored. The upright picture is
 *    counter-rotated inside the landscape recorder surface so it fills it without stretching and
 *    `setOrientationHint()` — which follows the phone's *physical* orientation, since the UI is
 *    portrait-locked — brings it upright at playback (see [composeEncoderMatrix]).
 *    Encoder frames are timestamped with `System.nanoTime()`, the absolute monotonic clock the
 *    muxer stamps its audio track (and the real-time 700 ms initial delay) with; a 0-based video
 *    track makes `MediaRecorder.stop()` fail (see [EncoderClock]).
 *
 * Nothing is allocated per frame: matrices, uniform reads and the vertex buffer are pre-allocated
 * fields, and the frame loop only reuses them. This matters on the TECNO CM7 where only ~2 GB of
 * RAM are available.
 *
 * All GL objects live on a private `CamonPro-GL` thread and are destroyed in [shutdown].
 */
@Suppress("DEPRECATION")
class CameraGlRenderer(private val listener: Listener) {

    interface Listener {
        /** Fired once (posted to the main thread) when the GPU pipeline cannot be used. */
        fun onGlFailure(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderThread = HandlerThread("CamonPro-GL")
    private val egl = EglCore()

    @Volatile
    private var renderHandler: Handler? = null

    @Volatile
    private var started = false

    @Volatile
    private var released = false

    @Volatile
    private var failureReported = false

    @Volatile
    private var colorProfile: ColorProfile = ColorProfile.NATURAL

    @Volatile
    private var sensorOrientation = 90

    @Volatile
    private var displayRotationDegrees = 0

    @Volatile
    private var frontFacing = false

    /**
     * Mirrors the front preview in X. Off by default: the camera stream is not mirrored by the HAL
     * and the stock camera on the CM7 shows the selfie preview unmirrored, so flipping it by default
     * made head-left move right. The UI toggle turns this on for users who prefer a mirror view.
     */
    @Volatile
    private var mirrorPreview = false

    @Volatile
    private var eisEnabled = false

    @Volatile
    private var encoderActive = false

    @Volatile
    private var stabilizer: GyroStabilizer? = null

    @Volatile
    private var stabilizationMode: StabilizationMode = StabilizationMode.OIS

    /**
     * True while the hidden ultrawide sensor is the active lens: the shader then runs its
     * contrast-adaptive sharpen, the stronger shadow denoise and the micro-contrast match, so the
     * `0.6x` feed looks like the `1x` one instead of soft and grainy.
     */
    @Volatile
    private var ultrawideEnhance = false

    // ------------------------------------------------------------ GL thread only

    private var program = 0
    private var textureId = 0
    private var quadBuffer: FloatBuffer? = null

    private var aPosition = -1
    private var aTexCoord = -1
    private var uMvp = -1
    private var uTexMatrix = -1
    private var uTexture = -1
    private var uContrast = -1
    private var uSaturation = -1
    private var uLift = -1
    private var uGain = -1
    private var uWhiteBalance = -1
    private var uSkinProtect = -1
    private var uHighlightSoftness = -1
    private var uShadowDepth = -1
    private var uToneMap = -1
    private var uVignette = -1
    private var uDenoise = -1
    private var uIsUltrawide = -1
    private var uTexelX = -1
    private var uTexelY = -1

    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var inputWidth = 0
    private var inputHeight = 0

    private var outputSurface: Surface? = null
    private var outputEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outputWidth = 0
    private var outputHeight = 0

    /** Snapshot of the input surface so reconfiguration callers never block on the GL thread. */
    @Volatile
    private var publishedSurface: Surface? = null

    @Volatile
    private var publishedWidth = 0

    @Volatile
    private var publishedHeight = 0

    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderWidth = 0
    private var encoderHeight = 0

    @Volatile
    private var encoderFrames = 0L

    /**
     * Keeps the `MediaRecorder` video track on the same absolute monotonic clock as its audio
     * track; see [EncoderClock]. Never rebase these timestamps to 0.
     */
    private val encoderClock = EncoderClock()

    private val texMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    /** Row-major 3x3 gyro-EIS perspective warp, one sample per frame for preview + encoder. */
    private val homographyBuffer = FloatArray(9)
    private val rotatedHomography = FloatArray(9)

    /** One texel step in texcoord space for the shadow denoise, rotated by the texture matrix. */
    private val texelX = FloatArray(2)
    private val texelY = FloatArray(2)
    private var frameTimestampNs = 0L
    private var tanHalfFovX = DEFAULT_TAN_HALF_FOV
    private var tanHalfFovY = DEFAULT_TAN_HALF_FOV

    private val frameAvailableListener = SurfaceTexture.OnFrameAvailableListener {
        try {
            drawFrame()
        } catch (t: Throwable) {
            Log.e(TAG, "drawFrame failed", t)
        }
    }

    // ------------------------------------------------------------ lifecycle

    /** Starts the render thread; EGL failures are reported through [Listener.onGlFailure]. */
    fun start() {
        if (started) return
        started = true
        renderThread.start()
        val handler = Handler(renderThread.looper)
        renderHandler = handler
        handler.post {
            if (!initGl()) {
                notifyFailure("Mesin OpenGL tidak tersedia — memakai preview langsung")
            }
        }
    }

    fun shutdown() {
        if (!started) {
            released = true
            return
        }
        if (released) return
        released = true
        val handler = renderHandler
        if (handler != null) {
            val latch = CountDownLatch(1)
            val posted = handler.post {
                releaseGl()
                latch.countDown()
            }
            if (posted) {
                runCatching { latch.await(SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            }
        }
        renderThread.quitSafely()
        renderHandler = null
    }

    // ------------------------------------------------------------ runtime knobs

    fun setColorProfile(profile: ColorProfile) {
        colorProfile = profile
    }

    /**
     * Geometry of the current camera/screen pair, taken from
     * `CameraCharacteristics.SENSOR_ORIENTATION` and the display rotation. The preview is rotated
     * by `sensorOrientation - displayRotation` (front: `sensorOrientation + displayRotation`) and
     * flipped horizontally for the front lens only when [setMirrorPreview] asks for it (see
     * [composePreviewMatrix]).
     */
    fun setOrientation(sensorOrientation: Int, displayRotationDegrees: Int, frontFacing: Boolean) {
        this.sensorOrientation = sensorOrientation
        this.displayRotationDegrees = displayRotationDegrees
        this.frontFacing = frontFacing
    }

    /**
     * Front-preview mirror toggle. Read once per frame on the GL thread, so it takes effect on the
     * next frame without touching the capture session. The encoder path ignores it, so recorded
     * frames stay unmirrored and text stays readable.
     */
    fun setMirrorPreview(enabled: Boolean) {
        mirrorPreview = enabled
    }

    /**
     * Enables the gyro-EIS warp; [stabilizer] may be null to disable. [mode] is forwarded to
     * `sampleCorrection()` because only ACTION applies the horizon lock.
     */
    fun setStabilizer(stabilizer: GyroStabilizer?, enabled: Boolean, mode: StabilizationMode) {
        this.stabilizer = stabilizer
        this.stabilizationMode = mode
        eisEnabled = enabled && stabilizer != null
    }

    /**
     * Turns the ultrawide image enhancement on for the hidden ultrawide lens and off again for the
     * main one. Read once per frame on the GL thread, so switching lenses never recompiles the
     * shader; the extra taps only exist while this is on.
     */
    fun setUltrawideEnhance(enabled: Boolean) {
        ultrawideEnhance = enabled
    }

    // ------------------------------------------------------------ surfaces

    /**
     * Returns the surface Camera2 must render into, sized to the negotiated video size.
     * Blocking (a few milliseconds) — always called from the camera thread, never from GL.
     */
    fun requestInputSurface(width: Int, height: Int): Surface? {
        if (released) return null
        val cached = publishedSurface
        if (cached != null && publishedWidth == width && publishedHeight == height) return cached
        val handler = renderHandler ?: return null
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<Surface>(1)
        val posted = handler.post {
            holder[0] = ensureInputSurface(width, height)
            latch.countDown()
        }
        if (!posted) return null
        val done = runCatching { latch.await(SURFACE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        return if (done) holder[0] else null
    }

    fun attachOutput(surface: Surface, width: Int, height: Int) {
        val handler = renderHandler ?: return
        handler.post { attachOutputLocked(surface, width, height) }
    }

    fun updateOutputSize(width: Int, height: Int) {
        val handler = renderHandler ?: return
        handler.post {
            outputWidth = width
            outputHeight = height
        }
    }

    fun detachOutput() {
        val handler = renderHandler ?: return
        handler.post { releaseOutputLocked() }
    }

    /** Creates the EGL surface used for `MediaRecorder`; false means "use the direct fallback". */
    fun prepareEncoder(surface: Surface, width: Int, height: Int): Boolean {
        if (released) return false
        val handler = renderHandler ?: return false
        val latch = CountDownLatch(1)
        val result = booleanArrayOf(false)
        val posted = handler.post {
            result[0] = createEncoderSurfaceLocked(surface, width, height)
            latch.countDown()
        }
        if (!posted) return false
        val done = runCatching { latch.await(ENCODER_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        val ok = done && result[0]
        if (!ok) releaseEncoder()
        return ok
    }

    fun setEncoderEnabled(enabled: Boolean) {
        val active = enabled && encoderEglSurface != EGL14.EGL_NO_SURFACE
        if (active && !encoderActive) {
            encoderFrames = 0L
            encoderClock.reset()
        }
        encoderActive = active
    }

    /**
     * Stops feeding the encoder and waits for the frame in flight, so `MediaRecorder.stop()` never
     * runs while `eglSwapBuffers` still owns the recorder surface.
     */
    fun pauseEncoderAndWait() {
        encoderActive = false
        val handler = renderHandler ?: return
        val latch = CountDownLatch(1)
        val posted = handler.post { latch.countDown() }
        if (posted) {
            runCatching { latch.await(ENCODER_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        }
    }

    /** Frames written to the encoder during the current recording; 0 means nothing was muxed. */
    fun encoderFrameCount(): Long = encoderFrames

    /** Span covered by those frames, for `stop()` failure diagnostics. */
    fun encoderElapsedMs(): Long = encoderClock.elapsedNs() / 1_000_000L

    /** Destroys the encoder EGL surface; waits briefly so `MediaRecorder` is not left dangling. */
    fun releaseEncoder() {
        encoderActive = false
        val handler = renderHandler ?: return
        val latch = CountDownLatch(1)
        val posted = handler.post {
            releaseEncoderLocked()
            latch.countDown()
        }
        if (posted) {
            runCatching { latch.await(ENCODER_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        }
    }

    // ------------------------------------------------------------ GL init / release

    private fun initGl(): Boolean {
        if (released) return false
        if (!egl.initialize()) {
            notifyFailure("EGL tidak dapat diinisialisasi")
            return false
        }
        pbufferSurface = egl.createPbufferSurface(1, 1)
        if (pbufferSurface == EGL14.EGL_NO_SURFACE) {
            notifyFailure("Surface OpenGL offscreen gagal dibuat")
            return false
        }
        egl.makeCurrent(pbufferSurface)
        program = buildProgram()
        if (program == 0) {
            notifyFailure("Shader warna gagal dikompilasi")
            return false
        }
        textureId = createExternalTexture()
        if (textureId == 0) {
            notifyFailure("Tekstur kamera OpenGL gagal dibuat")
            return false
        }
        setupQuad()
        cacheUniforms()
        return true
    }

    private fun releaseGl() {
        releaseEncoderLocked()
        releaseOutputLocked()
        releaseInputSurfaceLocked()
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        quadBuffer = null
        if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
            egl.releaseSurface(pbufferSurface)
            pbufferSurface = EGL14.EGL_NO_SURFACE
        }
        egl.release()
    }

    private fun buildProgram(): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, ColorShaders.VERTEX)
        if (vertexShader == 0) return 0
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, ColorShaders.FRAGMENT)
        if (fragmentShader == 0) {
            GLES20.glDeleteShader(vertexShader)
            return 0
        }
        val newProgram = GLES20.glCreateProgram()
        GLES20.glAttachShader(newProgram, vertexShader)
        GLES20.glAttachShader(newProgram, fragmentShader)
        GLES20.glLinkProgram(newProgram)
        val status = IntArray(1)
        GLES20.glGetProgramiv(newProgram, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "program link failed: ${GLES20.glGetProgramInfoLog(newProgram)}")
            GLES20.glDeleteProgram(newProgram)
            return 0
        }
        return newProgram
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        if (id == 0) return 0
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        return id
    }

    private fun setupQuad() {
        // Standard OpenGL texture coordinates (v = 0 at the bottom, v = 1 at the top) are passed
        // straight to SurfaceTexture.getTransformMatrix(), which already maps the camera buffer
        // (stored top-down) onto this bottom-up UV space. Pre-flipping V here would double-flip
        // the image.
        val quad = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )
        quadBuffer = ByteBuffer.allocateDirect(quad.size * BYTES_PER_FLOAT)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quad)
                position(0)
            }
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
    }

    private fun cacheUniforms() {
        GLES20.glUseProgram(program)
        uMvp = GLES20.glGetUniformLocation(program, "uMvp")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTexture = GLES20.glGetUniformLocation(program, "uTexture")
        uContrast = GLES20.glGetUniformLocation(program, "uContrast")
        uSaturation = GLES20.glGetUniformLocation(program, "uSaturation")
        uLift = GLES20.glGetUniformLocation(program, "uLift")
        uGain = GLES20.glGetUniformLocation(program, "uGain")
        uWhiteBalance = GLES20.glGetUniformLocation(program, "uWhiteBalance")
        uSkinProtect = GLES20.glGetUniformLocation(program, "uSkinProtect")
        uHighlightSoftness = GLES20.glGetUniformLocation(program, "uHighlightSoftness")
        uShadowDepth = GLES20.glGetUniformLocation(program, "uShadowDepth")
        uToneMap = GLES20.glGetUniformLocation(program, "uToneMap")
        uVignette = GLES20.glGetUniformLocation(program, "uVignette")
        uDenoise = GLES20.glGetUniformLocation(program, "uDenoise")
        uIsUltrawide = GLES20.glGetUniformLocation(program, "uIsUltrawide")
        uTexelX = GLES20.glGetUniformLocation(program, "uTexelX")
        uTexelY = GLES20.glGetUniformLocation(program, "uTexelY")
        GLES20.glUniform1i(uTexture, 0)
    }

    // ------------------------------------------------------------ surface ownership

    private fun ensureInputSurface(width: Int, height: Int): Surface? {
        if (released || !egl.isReady) return null
        val existing = surfaceTexture
        if (existing != null && inputWidth == width && inputHeight == height) return inputSurface
        releaseInputSurfaceLocked()
        egl.makeCurrent(pbufferSurface)
        return try {
            val surfaceTexture = SurfaceTexture(textureId)
            surfaceTexture.setDefaultBufferSize(width, height)
            surfaceTexture.setOnFrameAvailableListener(frameAvailableListener, renderHandler)
            val surface = Surface(surfaceTexture)
            this.surfaceTexture = surfaceTexture
            inputSurface = surface
            inputWidth = width
            inputHeight = height
            publishedSurface = surface
            publishedWidth = width
            publishedHeight = height
            surface
        } catch (t: Throwable) {
            Log.e(TAG, "SurfaceTexture creation failed", t)
            null
        }
    }

    private fun releaseInputSurfaceLocked() {
        publishedSurface = null
        publishedWidth = 0
        publishedHeight = 0
        inputSurface?.release()
        inputSurface = null
        surfaceTexture?.setOnFrameAvailableListener(null)
        surfaceTexture?.release()
        surfaceTexture = null
        inputWidth = 0
        inputHeight = 0
    }

    private fun attachOutputLocked(surface: Surface, width: Int, height: Int) {
        if (released) return
        if (outputEglSurface != EGL14.EGL_NO_SURFACE && outputSurface === surface) {
            outputWidth = width
            outputHeight = height
            return
        }
        releaseOutputLocked()
        if (!egl.makeCurrent(pbufferSurface)) return
        val eglSurface = egl.createWindowSurface(surface)
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            notifyFailure("Preview OpenGL gagal dibuat")
            return
        }
        outputSurface = surface
        outputEglSurface = eglSurface
        outputWidth = width
        outputHeight = height
    }

    private fun releaseOutputLocked() {
        if (outputEglSurface != EGL14.EGL_NO_SURFACE) {
            egl.makeNothingCurrent()
            egl.releaseSurface(outputEglSurface)
        }
        outputEglSurface = EGL14.EGL_NO_SURFACE
        outputSurface = null
        outputWidth = 0
        outputHeight = 0
        if (pbufferSurface != EGL14.EGL_NO_SURFACE) egl.makeCurrent(pbufferSurface)
    }

    private fun createEncoderSurfaceLocked(surface: Surface, width: Int, height: Int): Boolean {
        releaseEncoderLocked()
        if (released || !egl.isReady) return false
        if (!egl.isRecordable) {
            Log.w(TAG, "EGL config lacks EGL_RECORDABLE_ANDROID; MediaRecorder may reject frames")
        }
        egl.makeCurrent(pbufferSurface)
        val eglSurface = egl.createWindowSurface(surface)
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "MediaRecorder surface rejected by EGL")
            return false
        }
        encoderEglSurface = eglSurface
        encoderWidth = width
        encoderHeight = height
        return true
    }

    private fun releaseEncoderLocked() {
        encoderActive = false
        encoderClock.reset()
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            egl.makeNothingCurrent()
            egl.releaseSurface(encoderEglSurface)
        }
        encoderEglSurface = EGL14.EGL_NO_SURFACE
        encoderWidth = 0
        encoderHeight = 0
        if (pbufferSurface != EGL14.EGL_NO_SURFACE) egl.makeCurrent(pbufferSurface)
    }

    // ------------------------------------------------------------ frame loop

    private fun drawFrame() {
        if (released) return
        val surfaceTexture = surfaceTexture ?: return
        val hasPreview = outputEglSurface != EGL14.EGL_NO_SURFACE
        val target = if (hasPreview) outputEglSurface else pbufferSurface
        if (target == EGL14.EGL_NO_SURFACE) return
        if (!egl.makeCurrent(target)) return
        try {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(texMatrix)
            // Camera2's SurfaceTexture timestamp and SensorEvent.timestamp share CLOCK_MONOTONIC,
            // so the EIS sample can be taken at the exposure instant instead of at draw time.
            frameTimestampNs = surfaceTexture.timestamp
            if (eisEnabled) updateFieldOfView()
            updateDenoiseTexel()
        } catch (t: Throwable) {
            Log.w(TAG, "updateTexImage failed", t)
            return
        }

        val grade = colorProfile.grade

        if (hasPreview && outputWidth > 0 && outputHeight > 0) {
            GLES20.glViewport(0, 0, outputWidth, outputHeight)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            composePreviewMatrix(mvpMatrix)
            drawQuad(mvpMatrix, grade)
            egl.swapBuffers(outputEglSurface, -1L)
        }

        if (encoderActive && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            if (egl.makeCurrent(encoderEglSurface)) {
                GLES20.glViewport(0, 0, encoderWidth, encoderHeight)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                composeEncoderMatrix(mvpMatrix)
                drawQuad(mvpMatrix, grade)
                val pts = encoderClock.presentationTime()
                if (egl.swapBuffers(encoderEglSurface, pts)) {
                    if (encoderFrames == 0L) Log.i(TAG, "encoder first frame pts=$pts")
                    encoderFrames += 1L
                } else {
                    Log.w(TAG, "encoder swapBuffers failed at pts=$pts")
                }
            } else {
                Log.w(TAG, "makeCurrent(encoderEglSurface) failed")
            }
            egl.makeCurrent(target)
        }
    }

    /**
     * Cover-fit the camera aspect into the SurfaceView viewport, upright for the current display
     * rotation, with the optional front-camera mirror.
     *
     * `SurfaceTexture.getTransformMatrix()` already delivers the Camera2 stream upright on the
     * TECNO CM7, so only the display aspect (swapped on quarter turns) and the mirror are applied
     * in `uMvp` — rotating again by `sensorOrientation` turns the preview sideways.
     *
     * The mirror is a user choice ([mirrorPreview]) applied to the front lens only, never a
     * consequence of the texture transform (see [PreviewGeometry.previewMirror]): the CM7 front
     * stream arrives unmirrored, so flipping it by default left head-left moving right.
     */
    private fun composePreviewMatrix(out: FloatArray) {
        val rotation = PreviewGeometry.rotationDegrees(
            sensorOrientation = sensorOrientation,
            displayRotationDegrees = displayRotationDegrees,
            frontFacing = frontFacing
        )
        val videoAspect = PreviewGeometry.rotatedAspect(inputWidth, inputHeight, rotation)
        val viewAspect = if (outputHeight > 0) outputWidth.toFloat() / outputHeight else videoAspect
        val scale = PreviewGeometry.coverScale(videoAspect, viewAspect)
        val mirrored = PreviewGeometry.previewMirror(frontFacing, mirrorPreview)
        composeMatrix(
            out = out,
            baseX = if (mirrored) -scale[0] else scale[0],
            baseY = scale[1],
            rotationDegrees = 0
        )
    }

    /**
     * Encoder frames must survive the gallery player's `MediaRecorder.setOrientationHint()` turn,
     * and they must not be stretched across the landscape recorder surface. The OES texture is
     * already upright (see [composePreviewMatrix]), so a portrait recording counter-rotates the
     * quad a quarter turn and cover-fits the reciprocal aspect; the upright picture then fills the
     * landscape surface proportionally and the player's turn lands it upright. A landscape
     * recording keeps the frame as it is and only cover-fits it.
     *
     * The output is never mirrored, for either lens, so text in saved videos stays readable.
     */
    private fun composeEncoderMatrix(out: FloatArray) {
        // The SurfaceTexture rotation, i.e. the orientation of the picture inside the OES texture.
        // Deliberately *not* the phone's physical rotation: the quad undoes this turn, so the stored
        // frame is the sensor buffer again and `setOrientationHint()` (which follows the physical
        // rotation) describes it exactly. Turning the quad by the physical rotation instead would
        // drop the quarter turn and stretch the portrait picture across the landscape surface.
        val rotation = PreviewGeometry.rotationDegrees(
            sensorOrientation = sensorOrientation,
            displayRotationDegrees = displayRotationDegrees,
            frontFacing = frontFacing
        )
        val quarterTurn = rotation % 180 == 90
        val rotatedAspect = PreviewGeometry.rotatedAspect(inputWidth, inputHeight, rotation)
        val encoderAspect =
            if (encoderHeight > 0) encoderWidth.toFloat() / encoderHeight else rotatedAspect
        val scale = PreviewGeometry.encoderScale(rotatedAspect, encoderAspect, quarterTurn)
        composeMatrix(
            out = out,
            baseX = scale[0],
            baseY = scale[1],
            rotationDegrees = PreviewGeometry.encoderQuadRotation(rotation)
        )
    }

    /** M = [EIS homography] · cover/mirror scale · sensor rotation (see [PreviewGeometry]). */
    private fun composeMatrix(out: FloatArray, baseX: Float, baseY: Float, rotationDegrees: Int) {
        var cropZoom = 1f
        var homography: FloatArray? = null
        if (eisEnabled) {
            val stabilizer = stabilizer
            if (stabilizer != null) {
                // ACTION crops harder (26%) than SMOOTH+ (12%); the stabilizer clamps its warp to
                // that same slack, so no black edge can ever reach the preview or the recording.
                cropZoom = stabilizer.tuning.cropZoom
                if (frameTimestampNs != 0L) {
                    stabilizer.setFieldOfView(tanHalfFovX, tanHalfFovY)
                    if (stabilizer.sampleCorrection(
                            frameTimestampNs = frameTimestampNs,
                            frontFacing = frontFacing,
                            mode = stabilizationMode,
                            outMatrix = homographyBuffer
                        )
                    ) {
                        // The warp is calibrated in picture coordinates; express it in this quad's
                        // surface frame (cover scale, mirror and the encoder quarter turn).
                        PreviewGeometry.scaleHomography(
                            homographyBuffer,
                            baseX,
                            baseY,
                            rotationDegrees.toFloat(),
                            rotatedHomography
                        )
                        homography = rotatedHomography
                    }
                }
            }
        }
        PreviewGeometry.buildMvp(
            out = out,
            baseX = baseX,
            baseY = baseY,
            rotationDegrees = rotationDegrees,
            eisRollDegrees = 0f,
            eisPanX = 0f,
            eisPanY = 0f,
            zoom = cropZoom,
            eisHomography = homography
        )
    }

    /**
     * Field of view of the upright picture, expressed as the tangents of the half angles. The
     * homography is FOV-scaled, so it needs the lens geometry rather than a fixed constant; the
     * 65° figure describes the long side and the short side follows from the aspect
     * ([PreviewGeometry.tanHalfFov] keeps that rule in one place, shared with the offline pass).
     */
    private fun updateFieldOfView() {
        if (inputWidth <= 0 || inputHeight <= 0) return
        val rotation = PreviewGeometry.rotationDegrees(
            sensorOrientation = sensorOrientation,
            displayRotationDegrees = displayRotationDegrees,
            frontFacing = frontFacing
        )
        val aspect = PreviewGeometry.rotatedAspect(inputWidth, inputHeight, rotation)
        val fov = PreviewGeometry.tanHalfFov(aspect)
        tanHalfFovX = fov[0]
        tanHalfFovY = fov[1]
    }

    /**
     * Turns one texel of the camera buffer into a texcoord step. `getTransformMatrix()` may rotate
     * or flip the OES texture, so the denoise neighbourhood has to be moved through the same
     * matrix as the samples themselves, otherwise the 3x3 taps would land on the wrong neighbours.
     */
    private fun updateDenoiseTexel() {
        if (inputWidth <= 0 || inputHeight <= 0) return
        val stepU = 1f / inputWidth
        val stepV = 1f / inputHeight
        texelX[0] = texMatrix[0] * stepU
        texelX[1] = texMatrix[1] * stepU
        texelY[0] = texMatrix[4] * stepV
        texelY[1] = texMatrix[5] * stepV
    }

    private fun drawQuad(mvp: FloatArray, grade: ColorGrade) {
        val buffer = quadBuffer ?: return
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform1f(uContrast, grade.contrast)
        GLES20.glUniform1f(uSaturation, grade.saturation)
        GLES20.glUniform1f(uLift, grade.lift)
        GLES20.glUniform1f(uGain, grade.gain)
        GLES20.glUniform3f(
            uWhiteBalance,
            1f + 0.08f * grade.warmth,
            1f + 0.01f * grade.warmth,
            1f - 0.07f * grade.warmth
        )
        GLES20.glUniform1f(uSkinProtect, grade.skinProtect)
        GLES20.glUniform1f(uHighlightSoftness, grade.highlightSoftness)
        GLES20.glUniform1f(uShadowDepth, grade.shadowDepth)
        GLES20.glUniform1f(uToneMap, grade.toneMap)
        GLES20.glUniform1f(uVignette, grade.vignette)
        GLES20.glUniform1f(uDenoise, grade.denoise)
        GLES20.glUniform1f(uIsUltrawide, if (ultrawideEnhance) 1f else 0f)
        GLES20.glUniform2f(uTexelX, texelX[0], texelX[1])
        GLES20.glUniform2f(uTexelY, texelY[0], texelY[1])

        buffer.position(0)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, buffer)
        GLES20.glEnableVertexAttribArray(aPosition)
        buffer.position(2)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, buffer)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun notifyFailure(message: String) {
        if (failureReported) return
        failureReported = true
        mainHandler.post { listener.onGlFailure(message) }
    }

    private companion object {
        const val TAG = "CamonProGl"

        const val BYTES_PER_FLOAT = 4
        const val STRIDE_BYTES = 4 * BYTES_PER_FLOAT

        const val SURFACE_TIMEOUT_MS = 1500L
        const val ENCODER_TIMEOUT_MS = 1500L
        const val SHUTDOWN_TIMEOUT_MS = 800L

        /** Tangent of half of the ~65° long-side field of view of the CM7 lens. */
        const val DEFAULT_TAN_HALF_FOV = PreviewGeometry.DEFAULT_TAN_HALF_LONG_SIDE
    }
}
