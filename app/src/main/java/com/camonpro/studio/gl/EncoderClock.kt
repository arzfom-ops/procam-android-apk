package com.camonpro.studio.gl

/**
 * Presentation clock for the `MediaRecorder` input surface.
 *
 * `StagefrightRecorder` starts the muxer with `kKeyTime = systemTime(SYSTEM_TIME_MONOTONIC)` and
 * `MPEG4Writer` hands that absolute value (plus its 700 ms real-time initial delay) to every track
 * source, so `AudioSource` keeps stamping the audio track from the absolute monotonic clock. Frames
 * drawn into `MediaRecorder`'s input surface must therefore sit on that same clock, and
 * `System.nanoTime()` is exactly it.
 *
 * Two mistakes break the muxer:
 * - forwarding `SurfaceTexture.timestamp`: that is the Camera2 buffer timestamp, whose epoch
 *   follows `SENSOR_INFO_TIMESTAMP_SOURCE` and is often not `CLOCK_MONOTONIC` at all;
 * - rebasing the video track to `0` (the Phase 3.5 behaviour): the muxer then anchors the file at
 *   `0` while the audio track starts at device uptime, writes a multi-day empty edit entry for it
 *   and `MediaRecorder.stop()` ends up throwing `RuntimeException: stop failed.`.
 *
 * `MPEG4Writer` also rejects duplicate/backwards PTS, so this clock never returns a value that
 * does not strictly increase.
 */
internal class EncoderClock(private val nowNs: () -> Long = System::nanoTime) {

    @Volatile
    private var lastNs = -1L

    @Volatile
    private var firstNs = -1L

    @Volatile
    private var frames = 0L

    fun reset() {
        lastNs = -1L
        firstNs = -1L
        frames = 0L
    }

    /**
     * Absolute `CLOCK_MONOTONIC` timestamp for the next encoded frame — the same clock domain as
     * the audio track. Never rebased to `0`, and always strictly increasing.
     */
    fun presentationTime(): Long {
        val now = nowNs()
        val pts = if (now > lastNs) now else lastNs + MIN_STEP_NS
        lastNs = pts
        if (firstNs < 0L) firstNs = pts
        frames += 1L
        return pts
    }

    /** Frames handed to the encoder since [reset]; `0` means nothing was ever muxed. */
    fun frameCount(): Long = frames

    /** Wall-clock length of the recording so far, for diagnostics only — never a PTS. */
    fun elapsedNs(): Long = if (firstNs < 0L) 0L else lastNs - firstNs

    private companion object {
        /** 1 µs: keeps consecutive timestamps distinct after `MPEG4Writer` converts to µs. */
        const val MIN_STEP_NS = 1_000L
    }
}
