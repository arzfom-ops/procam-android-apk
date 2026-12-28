package com.camonpro.studio.gl

/**
 * Presentation clock for the `MediaRecorder` input surface.
 *
 * `SurfaceTexture.timestamp` is CLOCK_MONOTONIC nanoseconds since boot. Handing that value to
 * `EGLExt.eglPresentationTimeANDROID` makes MediaRecorder mux the device uptime into the MP4
 * duration, so a 10 s clip reads back as 59:39:08. Frames are timestamped relative to the first
 * frame of the recording instead, and forced to increase so the muxer never receives duplicate or
 * backwards timestamps.
 */
internal class EncoderClock {

    @Volatile
    private var originNs = -1L

    @Volatile
    private var lastNs = -1L

    fun reset() {
        originNs = -1L
        lastNs = -1L
    }

    /** Nanoseconds since the first frame of the current recording, always increasing. */
    fun presentationTime(frameTimestampNs: Long): Long {
        if (originNs < 0L) originNs = frameTimestampNs
        val relative = (frameTimestampNs - originNs).coerceAtLeast(0L)
        val monotonic = if (relative > lastNs) relative else lastNs + 1L
        lastNs = monotonic
        return monotonic
    }
}
