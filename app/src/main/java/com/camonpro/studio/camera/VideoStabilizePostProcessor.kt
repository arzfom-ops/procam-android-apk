package com.camonpro.studio.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.camonpro.studio.gl.EglCore
import com.camonpro.studio.gl.PreviewGeometry
import com.camonpro.studio.storage.MediaStoreSaver
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * Everything the offline stabiliser needs: the raw clip recorded in `ACTION` mode, the gyro log of
 * the same take and the geometry the encoder used, so the warp lands on the same picture.
 *
 * @param orientationHint `setOrientationHint()` value the raw clip was recorded with; reused for
 *   the stabilised clip so the player turns both upright identically.
 * @param quadRotationDegrees quarter turn `CameraGlRenderer.composeEncoderMatrix` applied to the
 *   picture inside the landscape recorder surface (see [PreviewGeometry.encoderQuadRotation]).
 * @param tanHalfFovX / [tanHalfFovY] field of view of the *upright* picture, which is what the
 *   homography is calibrated against.
 */
data class StabilizeJob(
    val rawFile: File,
    val gyroLog: GyroLog,
    val orientationHint: Int,
    val quadRotationDegrees: Int,
    val tanHalfFovX: Float,
    val tanHalfFovY: Float,
    val frontFacing: Boolean,
    val displayName: String,
    val durationMs: Long
)

/**
 * Fast, fully hardware post-processing stabiliser for `ACTION` mode.
 *
 * The clip never touches the CPU as pixels:
 *
 * ```
 * MediaExtractor → MediaCodec decoder → OES SurfaceTexture
 *               → GLES warp pass (per-frame 3D correction + adaptive crop)
 *               → MediaCodec encoder input Surface → MediaMuxer
 * ```
 *
 * The decoder writes straight into an external texture, the warp is a single textured quad per
 * frame, and the encoder consumes the EGL surface, so the only bytes that cross the CPU are the
 * compressed ones. The audio track is copied from a second `MediaExtractor` into the muxer without
 * being decoded at all.
 *
 * Both codecs are configured with `KEY_OPERATING_RATE` and `KEY_PRIORITY = 0`: the operating rate
 * tells the MediaTek hardware the work is not real-time, so it may clock up and finish a 30 s clip
 * in a few seconds instead of 30. A codec that rejects the hint is reconfigured without it rather
 * than failing the clip.
 *
 * Blocking by design: [process] runs on a background coroutine and reports progress as a fraction.
 */
class VideoStabilizePostProcessor(private val context: Context) {

    /**
     * Runs the whole pass and returns the MediaStore uri of the stabilised clip. The raw file is
     * deleted only after the stabilised clip is safely in the album; any failure throws so the
     * caller can fall back to saving the raw footage.
     *
     * The work is handed to a dedicated `HandlerThread`: the decoder's `SurfaceTexture` posts its
     * frame-available callback to the Looper of the thread that created it, and a bare coroutine
     * worker has none. Blocking the caller until the thread is done keeps the call site a plain
     * suspend function.
     */
    fun process(job: StabilizeJob, onProgress: (Float) -> Unit): Uri {
        val thread = HandlerThread(THREAD_NAME)
        thread.start()
        val latch = CountDownLatch(1)
        val result = AtomicReference<Uri?>(null)
        val failure = AtomicReference<Throwable?>(null)
        val posted = Handler(thread.looper).post {
            try {
                result.set(processBlocking(job, onProgress))
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                latch.countDown()
            }
        }
        if (!posted) {
            thread.quitSafely()
            throw IllegalStateException("Thread stabilisasi tidak dapat dijalankan")
        }
        try {
            latch.await()
        } finally {
            thread.quitSafely()
        }
        failure.get()?.let { throw it }
        return result.get() ?: throw IllegalStateException("Stabilisasi tidak menghasilkan video")
    }

    private fun processBlocking(job: StabilizeJob, onProgress: (Float) -> Unit): Uri {
        val output = File.createTempFile("procam-stab-", ".mp4", context.cacheDir)
        try {
            val plan = GyroPostProcessor(
                log = job.gyroLog,
                tanHalfFovX = job.tanHalfFovX,
                tanHalfFovY = job.tanHalfFovY,
                frontFacing = job.frontFacing
            )
            Log.i(
                TAG,
                "Stabilising ${job.rawFile.name}: samples=${plan.sampleCount} " +
                    "crop=${plan.cropZoom} peak=${Math.toDegrees(plan.peakCorrectionRadians.toDouble())}°"
            )
            render(job, plan, output, onProgress)
            val uri = MediaStoreSaver.saveVideoFile(context, output, job.displayName)
            runCatching { job.rawFile.delete() }
            Log.i(TAG, "Stabilised clip saved: $uri")
            return uri
        } catch (t: Throwable) {
            runCatching { output.delete() }
            throw t
        }
    }

    private fun render(
        job: StabilizeJob,
        plan: GyroPostProcessor,
        output: File,
        onProgress: (Float) -> Unit
    ) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var warp: WarpRenderer? = null
        try {
            videoExtractor.setDataSource(job.rawFile.absolutePath)
            val videoTrack = findTrack(videoExtractor, "video/")
                ?: throw IllegalStateException("Klip tidak memiliki track video")
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            videoExtractor.selectTrack(videoTrack)
            val width = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val height = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val mime = videoFormat.getString(MediaFormat.KEY_MIME)
                ?: MediaFormat.MIMETYPE_VIDEO_AVC
            val fps = if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 240)
            } else {
                DEFAULT_FPS
            }
            val durationUs = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                videoFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }

            audioExtractor.setDataSource(job.rawFile.absolutePath)
            val audioTrack = findTrack(audioExtractor, "audio/")
            val audioFormat = audioTrack?.let {
                audioExtractor.selectTrack(it)
                audioExtractor.getTrackFormat(it)
            }

            warp = WarpRenderer(job, plan, width, height)

            decoder = MediaCodec.createDecoderByType(mime).also {
                configureDecoder(it, videoFormat, warp.inputSurface)
            }

            val encoderMime = resolveEncoderMime(mime)
            encoder = MediaCodec.createEncoderByType(encoderMime)
            configureEncoder(encoder, encoderMime, width, height, fps)
            warp.attachEncoderSurface(encoder.createInputSurface())
            encoder.start()

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(job.orientationHint)
            val audioMuxTrack = audioFormat?.let { muxer.addTrack(it) } ?: -1
            val muxerState = MuxerState(muxer, audioExtractor, audioMuxTrack, durationUs, onProgress)

            copyStreams(decoder, encoder, warp, videoExtractor, muxerState)
            check(muxerState.started) { "Encoder tidak pernah mengirim format video" }
            onProgress(1f)
            Log.i(
                TAG,
                "Post-processed ${muxerState.videoFrames} frames " +
                    "(${muxerState.audioSamples} audio samples copied)"
            )
        } finally {
            runCatching { warp?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    /**
     * Pumps decoder → GPU → encoder. Each decoded frame is rendered into the OES texture, warped
     * onto the encoder surface with its own correction matrix and its original presentation time,
     * so the video track stays on the same clock as the audio copied next to it.
     */
    private fun copyStreams(
        decoder: MediaCodec,
        encoder: MediaCodec,
        warp: WarpRenderer,
        videoExtractor: MediaExtractor,
        muxer: MuxerState
    ) {
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var encoderDone = false
        while (!encoderDone) {
            if (!inputDone) {
                val inputIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                if (inputIndex >= 0) {
                    val buffer = decoder.getInputBuffer(inputIndex)
                        ?: throw IllegalStateException("Decoder tidak memberikan buffer input")
                    val size = videoExtractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(
                            inputIndex,
                            0,
                            size,
                            videoExtractor.sampleTime,
                            videoExtractor.sampleFlags
                        )
                        videoExtractor.advance()
                    }
                }
            }

            if (!outputDone) {
                when (val outputIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    else -> if (outputIndex >= 0) {
                        val endOfStream =
                            info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size != 0) {
                            // Rendering happens on release; the surface texture then signals the
                            // frame and the warp pass draws it onto the encoder surface.
                            decoder.releaseOutputBuffer(outputIndex, true)
                            warp.draw(info.presentationTimeUs)
                            muxer.writeAudioUpTo(info.presentationTimeUs)
                        } else {
                            decoder.releaseOutputBuffer(outputIndex, false)
                        }
                        if (endOfStream) {
                            outputDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }
            }

            encoderDone = drainEncoder(encoder, muxer)
        }
        // Everything the video track did not already interleave (the tail of the clip) is copied
        // now; the muxer keeps each track sorted by presentation time.
        muxer.flushAudio()
    }

    /** Drains the encoder into the muxer; true once the encoder signalled end of stream. */
    private fun drainEncoder(encoder: MediaCodec, muxer: MuxerState): Boolean {
        val info = MediaCodec.BufferInfo()
        while (true) {
            when (val outputIndex = encoder.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> muxer.start(encoder.outputFormat)
                else -> {
                    if (outputIndex < 0) continue
                    val endOfStream =
                        info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.size != 0 && muxer.started) {
                        muxer.writeAudioUpTo(info.presentationTimeUs)
                        val buffer = encoder.getOutputBuffer(outputIndex)
                        if (buffer != null) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            muxer.writeVideo(buffer, info)
                        }
                    }
                    encoder.releaseOutputBuffer(outputIndex, false)
                    if (endOfStream) return true
                }
            }
        }
    }

    /**
     * Decoder setup. The decoder renders into the warp renderer's OES texture instead of producing
     * YUV buffers, which is what keeps the pixels on the GPU.
     */
    private fun configureDecoder(codec: MediaCodec, format: MediaFormat, surface: Surface) {
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        format.setInteger(MediaFormat.KEY_OPERATING_RATE, FAST_OPERATING_RATE)
        try {
            codec.configure(format, surface, null, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "Decoder rejected the operating-rate hint, retrying without it", t)
            runCatching { format.removeKey(MediaFormat.KEY_OPERATING_RATE) }
            runCatching { codec.reset() }
            codec.configure(format, surface, null, 0)
        }
        codec.start()
    }

    /**
     * Encoder setup with the "run faster than real time" hints. A codec that refuses
     * `KEY_OPERATING_RATE` is reset and reconfigured at a lower rate, then without the hint at all,
     * because a rejected hint must never cost the user the clip.
     */
    private fun configureEncoder(
        codec: MediaCodec,
        mime: String,
        width: Int,
        height: Int,
        fps: Int
    ) {
        val bitRate = bitRateFor(width, height, fps)
        var lastError: Throwable? = null
        for (rate in OPERATING_RATE_ATTEMPTS) {
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SECONDS)
                if (rate > 0) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, rate)
                    // 0 = real time is the default; setting it documents that this pass must not be
                    // throttled against the camera's own recording.
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
            }
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.i(TAG, "Encoder $mime ${width}x$height@$fps operatingRate=$rate")
                return
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "Encoder rejected operating rate $rate, retrying", t)
                runCatching { codec.reset() }
            }
        }
        throw IllegalStateException("Encoder $mime tidak dapat dikonfigurasi", lastError)
    }

    /** HEVC when the device can encode it (the 4K presets record HEVC), H.264 otherwise. */
    private fun resolveEncoderMime(mime: String): String {
        if (mime != MediaFormat.MIMETYPE_VIDEO_HEVC) return mime
        val hevc = runCatching { MediaCodec.createEncoderByType(mime) }.getOrElse { cause ->
            Log.w(TAG, "HEVC encoder unavailable, stabilising to H.264", cause)
            return MediaFormat.MIMETYPE_VIDEO_AVC
        }
        runCatching { hevc.release() }
        return mime
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
            if (mime?.startsWith(prefix) == true) return index
        }
        return null
    }

    private fun bitRateFor(width: Int, height: Int, fps: Int): Int {
        // Same ballpark the recorder used: ~0.1 bit per pixel per frame, clamped to a sane band.
        val pixels = width.toLong() * height.toLong()
        val estimate = pixels * fps * 0.11
        return estimate.coerceIn(4_000_000.0, 48_000_000.0).toInt()
    }

    /**
     * Muxer bookkeeping: starts once the encoder format is known, interleaves the untouched audio
     * samples with the warped video frames and reports progress.
     */
    private class MuxerState(
        private val muxer: MediaMuxer,
        private val audioExtractor: MediaExtractor,
        private val audioTrackIndex: Int,
        private val durationUs: Long,
        private val onProgress: (Float) -> Unit
    ) {
        var started = false
            private set
        var videoFrames = 0
            private set
        var audioSamples = 0
            private set

        private var videoTrackIndex = -1
        private var audioDone = false
        private val audioBuffer =
            ByteBuffer.allocateDirect(AUDIO_BUFFER_BYTES).order(ByteOrder.nativeOrder())
        private val audioInfo = MediaCodec.BufferInfo()
        private var lastProgress = -1

        fun start(format: MediaFormat) {
            if (started) return
            videoTrackIndex = muxer.addTrack(format)
            muxer.start()
            started = true
        }

        fun writeVideo(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (!started || videoTrackIndex < 0) return
            muxer.writeSampleData(videoTrackIndex, buffer, info)
            videoFrames++
            reportProgress(info.presentationTimeUs)
        }

        /**
         * Copies every audio sample that starts at or before [upToUs]. Reading without advancing
         * keeps the sample for the next call, so the two tracks stay interleaved by presentation
         * time without buffering the audio in memory.
         */
        fun writeAudioUpTo(upToUs: Long) {
            if (!started || audioTrackIndex < 0 || audioDone) return
            while (true) {
                val size = audioExtractor.readSampleData(audioBuffer, 0)
                if (size < 0) {
                    audioDone = true
                    return
                }
                if (audioExtractor.sampleTime > upToUs) return
                audioInfo.set(0, size, audioExtractor.sampleTime, audioExtractor.sampleFlags)
                muxer.writeSampleData(audioTrackIndex, audioBuffer, audioInfo)
                audioSamples++
                audioExtractor.advance()
            }
        }

        /** Writes whatever audio is left; the muxer sorts each track by presentation time. */
        fun flushAudio() = writeAudioUpTo(Long.MAX_VALUE)

        /** Progress from the frame's own timestamp, so it tracks the clip and not the frame count. */
        private fun reportProgress(presentationTimeUs: Long) {
            if (durationUs <= 0L) return
            val percent = ((presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f) * 100)
                .toInt()
            if (percent == lastProgress) return
            lastProgress = percent
            onProgress(percent / 100f)
        }
    }

    /**
     * EGL/GLES side of the pass: owns the OES texture the decoder renders into and the EGL window
     * surface the encoder consumes. The warp itself is one textured quad per frame.
     */
    private class WarpRenderer(
        job: StabilizeJob,
        private val plan: GyroPostProcessor,
        private val width: Int,
        private val height: Int
    ) {
        private val startTimestampNs = job.gyroLog.startTimestampNs
        private val quadRotation = job.quadRotationDegrees.toFloat()

        private val egl = EglCore(clientVersion = 3)
        private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
        private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var program = 0
        private var textureId = 0
        private var surfaceTexture: SurfaceTexture? = null
        private var quad: FloatBuffer? = null

        private var aPosition = -1
        private var aTexCoord = -1
        private var uMvp = -1
        private var uTexMatrix = -1
        private var uTexture = -1

        private val texMatrix = FloatArray(16)
        private val mvp = FloatArray(16)
        private val homography = FloatArray(9)
        private val rotated = FloatArray(9)

        private val frameLock = Object()
        private var frameAvailable = false

        /** Surface the decoder renders into. */
        val inputSurface: Surface

        init {
            check(egl.initialize()) { "EGL tidak dapat diinisialisasi" }
            pbuffer = egl.createPbufferSurface(1, 1)
            check(pbuffer != EGL14.EGL_NO_SURFACE && egl.makeCurrent(pbuffer)) {
                "Konteks OpenGL offscreen gagal dibuat"
            }
            program = buildProgram()
            check(program != 0) { "Shader warp gagal dikompilasi" }
            textureId = createExternalTexture()
            check(textureId != 0) { "Tekstur decoder gagal dibuat" }
            quad = ByteBuffer.allocateDirect(QUAD.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(QUAD)
                    position(0)
                }
            val texture = SurfaceTexture(textureId).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener {
                    synchronized(frameLock) {
                        frameAvailable = true
                        frameLock.notifyAll()
                    }
                }
            }
            surfaceTexture = texture
            inputSurface = Surface(texture)
        }

        fun attachEncoderSurface(surface: Surface) {
            encoderSurface = egl.createWindowSurface(surface)
            check(encoderSurface != EGL14.EGL_NO_SURFACE) { "Surface encoder ditolak EGL" }
        }

        /**
         * Draws the frame that was just rendered into the texture, warped by the correction for its
         * own presentation time. The timestamp is mapped back onto the gyro clock through the
         * recording start taken when `MediaRecorder.start()` returned.
         */
        fun draw(presentationTimeUs: Long) {
            val texture = surfaceTexture ?: return
            awaitFrame()
            texture.updateTexImage()
            texture.getTransformMatrix(texMatrix)
            if (!egl.makeCurrent(encoderSurface)) {
                throw IllegalStateException("Konteks encoder tidak dapat diaktifkan")
            }
            val sensorTimestampNs = startTimestampNs + presentationTimeUs * 1_000L
            val warped = plan.warpAt(sensorTimestampNs, homography)
            if (warped) {
                // The stored frame is the picture turned by `quadRotation` inside the landscape
                // surface, so the warp is expressed in that same frame — exactly what the live
                // encoder did (CameraGlRenderer.composeEncoderMatrix).
                PreviewGeometry.scaleHomography(homography, 1f, 1f, quadRotation, rotated)
            }
            PreviewGeometry.buildMvp(
                out = mvp,
                baseX = 1f,
                baseY = 1f,
                rotationDegrees = 0,
                eisRollDegrees = 0f,
                eisPanX = 0f,
                eisPanY = 0f,
                zoom = plan.cropZoom,
                eisHomography = if (warped) rotated else null
            )
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
            GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
            val buffer = quad ?: return
            buffer.position(0)
            GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, buffer)
            GLES20.glEnableVertexAttribArray(aPosition)
            buffer.position(2)
            GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, buffer)
            GLES20.glEnableVertexAttribArray(aTexCoord)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            // The encoder reads the surface on swapBuffers; the timestamp must be the frame's own
            // so the video track keeps the timing of the clip it came from.
            egl.swapBuffers(encoderSurface, presentationTimeUs * 1_000L)
        }

        private fun awaitFrame() {
            synchronized(frameLock) {
                if (!frameAvailable) {
                    val deadline = System.currentTimeMillis() + FRAME_TIMEOUT_MS
                    while (!frameAvailable) {
                        val remaining = deadline - System.currentTimeMillis()
                        if (remaining <= 0L) {
                            throw IllegalStateException("Decoder tidak mengirim frame")
                        }
                        runCatching { frameLock.wait(remaining) }
                    }
                }
                frameAvailable = false
            }
        }

        fun release() {
            surfaceTexture?.setOnFrameAvailableListener(null)
            surfaceTexture?.release()
            surfaceTexture = null
            runCatching { inputSurface.release() }
            if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                egl.makeNothingCurrent()
                egl.releaseSurface(encoderSurface)
                encoderSurface = EGL14.EGL_NO_SURFACE
            }
            if (textureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                textureId = 0
            }
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            if (pbuffer != EGL14.EGL_NO_SURFACE) {
                egl.releaseSurface(pbuffer)
                pbuffer = EGL14.EGL_NO_SURFACE
            }
            egl.release()
            quad = null
        }

        private fun buildProgram(): Int {
            val vertex = compileShader(GLES20.GL_VERTEX_SHADER, WARP_VERTEX)
            if (vertex == 0) return 0
            val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, WARP_FRAGMENT)
            if (fragment == 0) {
                GLES20.glDeleteShader(vertex)
                return 0
            }
            val created = GLES20.glCreateProgram()
            GLES20.glAttachShader(created, vertex)
            GLES20.glAttachShader(created, fragment)
            GLES20.glLinkProgram(created)
            GLES20.glDeleteShader(vertex)
            GLES20.glDeleteShader(fragment)
            val status = IntArray(1)
            GLES20.glGetProgramiv(created, GLES20.GL_LINK_STATUS, status, 0)
            if (status[0] != GLES20.GL_TRUE) {
                Log.e(TAG, "warp program link failed: ${GLES20.glGetProgramInfoLog(created)}")
                GLES20.glDeleteProgram(created)
                return 0
            }
            GLES20.glUseProgram(created)
            aPosition = GLES20.glGetAttribLocation(created, "aPosition")
            aTexCoord = GLES20.glGetAttribLocation(created, "aTexCoord")
            uMvp = GLES20.glGetUniformLocation(created, "uMvp")
            uTexMatrix = GLES20.glGetUniformLocation(created, "uTexMatrix")
            uTexture = GLES20.glGetUniformLocation(created, "uTexture")
            GLES20.glUniform1i(uTexture, 0)
            return created
        }

        private fun compileShader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            if (shader == 0) return 0
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] != GLES20.GL_TRUE) {
                Log.e(TAG, "warp shader failed: ${GLES20.glGetShaderInfoLog(shader)}")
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
    }

    private companion object {
        const val TAG = "CamonProStab"
        const val THREAD_NAME = "CamonPro-Stab"

        const val TIMEOUT_US = 10_000L
        const val FRAME_TIMEOUT_MS = 4_000L
        const val DEFAULT_FPS = 30
        const val I_FRAME_INTERVAL_SECONDS = 1
        const val AUDIO_BUFFER_BYTES = 512 * 1024

        /** "Unlimited" operating rate first, then a sane high value, then no hint at all. */
        val OPERATING_RATE_ATTEMPTS = intArrayOf(Short.MAX_VALUE.toInt(), 240, -1)
        const val FAST_OPERATING_RATE = 240

        const val BYTES_PER_FLOAT = 4
        const val STRIDE_BYTES = 4 * BYTES_PER_FLOAT

        /** Full-screen quad: NDC position then texture coordinate. */
        val QUAD = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )

        /**
         * Same convention as the camera shader: standard GL texture coordinates (`v = 0` is the
         * bottom) plus the `SurfaceTexture` transform, which is what maps the decoder's buffer onto
         * the quad. Pre-flipping V here double-flips the picture.
         */
        const val WARP_VERTEX = """
            uniform mat4 uMvp;
            uniform mat4 uTexMatrix;
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;

            void main() {
                gl_Position = uMvp * vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        const val WARP_FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;

            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;

            void main() {
                gl_FragColor = vec4(texture2D(uTexture, vTexCoord).rgb, 1.0);
            }
        """
    }
}
