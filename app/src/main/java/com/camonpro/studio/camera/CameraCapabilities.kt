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
import kotlin.math.roundToInt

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

    val supportsManualSensor: Boolean =
        characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true

    val aeLockAvailable: Boolean =
        characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true

    val awbLockAvailable: Boolean =
        characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true

    /** Non-null when the lens reports optical stabilisation at all. */
    private val oisModes: IntArray? =
        characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)

    private val videoStabilizationModes: IntArray? =
        characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)

    val hasOpticalStabilizationKey: Boolean
        get() = oisModes != null

    val supportsOpticalStabilization: Boolean =
        oisModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

    val hasVideoStabilizationKey: Boolean
        get() = videoStabilizationModes != null

    val supportsVideoStabilization: Boolean =
        videoStabilizationModes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true

    private val aeCompensationRange: Range<Int>? =
        characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)

    private val aeCompensationStep: Float =
        characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            ?.toFloat()?.takeIf { it > 0f } ?: 0.1f

    private val sensitivityRange: Range<Int>? =
        characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)

    private val exposureTimeRange: Range<Long>? =
        characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

    val minimumFocusDistance: Float =
        characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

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

    /**
     * Ranges the PRO panel may expose for this camera. Falls back to conservative defaults when
     * the device does not advertise a key.
     */
    fun manualProfile(): ManualProfile {
        val evMin = (aeCompensationRange?.lower ?: -20) * aeCompensationStep
        val evMax = (aeCompensationRange?.upper ?: 20) * aeCompensationStep
        return ManualProfile(
            evMin = minOf(evMin, 0f),
            evMax = maxOf(evMax, 0f),
            evStep = aeCompensationStep,
            isoRange = sensitivityRange?.let { it.lower..it.upper } ?: (100..3200),
            shutterRange = exposureTimeRange?.let { it.lower..it.upper }
                ?: (8_000_000L..100_000_000L),
            minFocusDistance = minimumFocusDistance,
            manualSensor = supportsManualSensor,
            aeLockAvailable = aeLockAvailable,
            awbLockAvailable = awbLockAvailable
        )
    }

    fun clampManual(settings: ManualSettings): ManualSettings = settings.clampTo(manualProfile())

    /** Full ISO range advertised by the sensor, used by the fast-shutter hint for its headroom check. */
    val isoRange: IntRange
        get() = sensitivityRange?.let { it.lower..it.upper } ?: (100..3200)

    /**
     * Shutter time the fast-shutter hint aims for when [StabilizationMode.SMOOTH] is active in AUTO:
     * half a frame interval (1/60 s at 30 fps) keeps gyro-EIS free of motion blur. Clamped to the
     * sensor range so the request can never be rejected.
     */
    fun fastShutterTarget(fps: Int): Long {
        val rate = fps.coerceIn(24, 240)
        return clampShutter(1_000_000_000L / (rate.toLong() * 2L))
    }

    /** EV compensation is expressed in steps of CONTROL_AE_COMPENSATION_STEP. */
    fun evIndexFor(ev: Float): Int {
        val range = aeCompensationRange ?: return 0
        return (ev / aeCompensationStep).roundToInt().coerceIn(range.lower, range.upper)
    }

    fun clampIso(iso: Int): Int = sensitivityRange?.let { iso.coerceIn(it.lower, it.upper) } ?: iso

    fun clampShutter(nanos: Long): Long =
        exposureTimeRange?.let { nanos.coerceIn(it.lower, it.upper) } ?: nanos

    fun clampFocus(distance: Float): Float =
        distance.coerceIn(0f, minimumFocusDistance)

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
