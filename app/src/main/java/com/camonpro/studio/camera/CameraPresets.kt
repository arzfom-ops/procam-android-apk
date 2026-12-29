package com.camonpro.studio.camera

import android.util.Range
import android.util.Size

enum class CaptureMode { PHOTO, VIDEO }

/**
 * A user-facing video preset. Width/height/fps are *requests*; the actual values are
 * negotiated against [CameraCapabilities] because firmware may not expose them.
 */
data class VideoPreset(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val experimental: Boolean = false,
    val hevc: Boolean = false
) {
    val chipLabel: String
        get() = if (experimental) "$label*" else label
}

/** Preset after negotiation with the device: real size, real fps, session type. */
data class ResolvedVideoConfig(
    val preset: VideoPreset,
    val size: Size,
    val fps: Int,
    val fpsRange: Range<Int>,
    val highSpeed: Boolean,
    val degraded: Boolean
) {
    val summary: String
        get() {
            val mode = when {
                highSpeed -> "high-speed session"
                degraded -> "fallback ${fps}fps"
                else -> "standard session"
            }
            return "${size.width}×${size.height} · ${fps}fps · $mode"
        }
}

object CameraPresets {

    val VIDEO_PRESETS: List<VideoPreset> = listOf(
        VideoPreset(
            id = "4k30",
            label = "4K 30fps",
            width = 3840,
            height = 2160,
            fps = 30,
            // HEVC holds the same quality at roughly half the bitrate of H.264; 48 Mbps keeps
            // gradients clean and compression grain out of the 4K shadows. The recorder falls back
            // to H.264 automatically when the encoder rejects HEVC.
            bitrate = 48_000_000,
            hevc = true
        ),
        VideoPreset(
            id = "2k30",
            label = "2K 30fps",
            width = 2560,
            height = 1440,
            fps = 30,
            bitrate = 26_000_000,
            hevc = true
        ),
        VideoPreset(
            id = "1080p30",
            label = "1080p 30fps",
            width = 1920,
            height = 1080,
            fps = 30,
            bitrate = 35_000_000
        ),
        VideoPreset(
            id = "1080p24",
            label = "1080p 24fps",
            width = 1920,
            height = 1080,
            fps = 24,
            bitrate = 25_000_000
        ),
        VideoPreset(
            id = "1080p60",
            label = "1080p 60fps",
            width = 1920,
            height = 1080,
            fps = 60,
            bitrate = 35_000_000,
            experimental = true
        ),
        VideoPreset(
            id = "720p60",
            label = "720p 60fps",
            width = 1280,
            height = 720,
            fps = 60,
            bitrate = 20_000_000,
            experimental = true
        )
    )

    val DEFAULT_PRESET: VideoPreset = VIDEO_PRESETS.first { it.id == "1080p30" }

    fun byId(id: String): VideoPreset = VIDEO_PRESETS.firstOrNull { it.id == id } ?: DEFAULT_PRESET
}
