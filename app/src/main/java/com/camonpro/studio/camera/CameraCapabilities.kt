package com.camonpro.studio.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaRecorder
import android.util.Range
import android.util.Size
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Snapshot of everything the app is allowed to ask from one camera, read straight from
 * [CameraCharacteristics]. Every session/request the app builds is validated against this
 * object so an unsupported combination can never reach Camera2 and throw
 * IllegalArgumentException.
 */
class CameraCapabilities(cameraId: String, characteristics: CameraCharacteristics) {

    val cameraId: String = cameraId

    val lensFacing: Int = characteristics.get(CameraCharacteristics.LENS_FACING)
        ?: CameraCharacteristics.LENS_FACING_BACK

    val hardwareLevel: Int = characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

    val sensorOrientation: Int = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    val supportsRaw: Boolean =
        characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true

    val aeFpsRanges: List<Range<Int>> =
        characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.toList().orEmpty()

    val supportsNoiseReductionOff: Boolean =
        characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            ?.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) == true

    val supportsEdgeModeOff: Boolean =
        characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            ?.contains(CameraMetadata.EDGE_MODE_OFF) == true

    private val map: StreamConfigurationMap? =
        characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

    val videoSizes: List<Size> =
        map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()

    val previewSizes: List<Size> =
        map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()

    val photoSizes: List<Size> =
        map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()

    val highSpeedSizes: List<Size> = map?.highSpeedVideoSizes?.toList().orEmpty()

    val hardwareLevelLabel: String
        get() = when (hardwareLevel) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }

    private val resolvedPresets = ConcurrentHashMap<String, ResolvedVideoConfig>()

    fun resolveVideo(preset: VideoPreset): ResolvedVideoConfig =
        resolvedPresets.getOrPut(preset.id) { resolve(preset) }

    private fun resolve(preset: VideoPreset): ResolvedVideoConfig {
        val candidates = videoSizes.ifEmpty { previewSizes }
        val size = bestSize(candidates, preset.width, preset.height)
        if (preset.fps <= 30) {
            val range = fpsRangeFor(preset.fps)
            return ResolvedVideoConfig(preset, size, range.upper, range, highSpeed = false, degraded = false)
        }
        val highSpeedRange = highSpeedRangeFor(size, preset.fps)
        if (highSpeedRange != null) {
            return ResolvedVideoConfig(
                preset = preset,
                size = size,
                fps = highSpeedRange.upper,
                fpsRange = highSpeedRange,
                highSpeed = true,
                degraded = false
            )
        }
        // Tier 2: a standard session may still advertise the requested rate (e.g. [60,60]).
        // Tier 3: otherwise the highest advertised rate is used and the UI is told it degraded.
        val standardRange = fpsRangeFor(preset.fps)
        return ResolvedVideoConfig(
            preset = preset,
            size = size,
            fps = standardRange.upper,
            fpsRange = standardRange,
            highSpeed = false,
            degraded = standardRange.upper < preset.fps
        )
    }

    /** Preview size that keeps the video aspect ratio, capped at 1080p to save bandwidth. */
    fun previewSizeFor(videoSize: Size): Size {
        val aspect = videoSize.width.toDouble() / videoSize.height.toDouble()
        val matching = previewSizes.filter {
            abs(it.width.toDouble() / it.height.toDouble() - aspect) < 0.02 && it.width <= 1920
        }
        return matching.maxByOrNull { area(it) }
            ?: bestSize(previewSizes.ifEmpty { videoSizes }, 1920, 1080)
    }

    fun photoSize(): Size =
        photoSizes.maxByOrNull { area(it) } ?: Size(1920, 1080)

    /** Aspect ratio (width / height) the preview must be displayed with on a portrait screen. */
    fun displayAspectFor(previewSize: Size): Float =
        if (sensorOrientation % 180 == 90) {
            previewSize.height.toFloat() / previewSize.width.toFloat()
        } else {
            previewSize.width.toFloat() / previewSize.height.toFloat()
        }

    /**
     * Returns a target FPS range that Camera2 will accept. Only ranges advertised in
     * CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES are ever requested, so no request can be rejected
     * with IllegalArgumentException.
     */
    fun fpsRangeFor(fps: Int): Range<Int> {
        if (aeFpsRanges.isEmpty()) return Range(fps, fps)
        aeFpsRanges.firstOrNull { it.lower == fps && it.upper == fps }?.let { return it }
        val containing = aeFpsRanges.filter { it.contains(fps) }
        if (containing.isNotEmpty()) {
            return containing.minByOrNull { it.upper - it.lower } ?: containing.first()
        }
        return aeFpsRanges.minByOrNull { minOf(abs(it.lower - fps), abs(it.upper - fps)) }
            ?: Range(fps, fps)
    }

    /** High-speed FPS range for [size], or null when a constrained high-speed session cannot serve [fps]. */
    fun highSpeedRangeFor(size: Size, fps: Int): Range<Int>? {
        if (highSpeedSizes.none { it == size }) return null
        val ranges = highSpeedFpsRanges(size)
        return ranges.firstOrNull { it.contains(fps) }
            ?: ranges.filter { it.upper >= fps }.minByOrNull { it.upper }
    }

    private fun highSpeedFpsRanges(size: Size): List<Range<Int>> {
        val configMap = map ?: return emptyList()
        return try {
            configMap.getHighSpeedVideoFpsRangesFor(size)?.toList().orEmpty()
        } catch (t: Throwable) {
            emptyList()
        }
    }

    private fun bestSize(candidates: List<Size>, targetWidth: Int, targetHeight: Int): Size {
        if (candidates.isEmpty()) return Size(targetWidth, targetHeight)
        candidates.firstOrNull { it.width == targetWidth && it.height == targetHeight }?.let { return it }
        val targetAspect = targetWidth.toDouble() / targetHeight.toDouble()
        val targetArea = area(Size(targetWidth, targetHeight))
        val sameAspect = candidates.filter {
            abs(it.width.toDouble() / it.height.toDouble() - targetAspect) < 0.02
        }
        return sameAspect.filter { area(it) <= targetArea }.maxByOrNull { area(it) }
            ?: sameAspect.minByOrNull { area(it) }
            ?: candidates.minByOrNull { abs(area(it) - targetArea) }
            ?: candidates.first()
    }

    private fun area(size: Size): Long = size.width.toLong() * size.height.toLong()
}
