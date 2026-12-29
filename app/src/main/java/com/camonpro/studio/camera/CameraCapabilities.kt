package com.camonpro.studio.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * An ultrawide sensor that is not part of `CameraManager.getCameraIdList()` but still answers
 * `getCameraCharacteristics()`; several MediaTek/TECNO firmwares park it there.
 *
 * @param cameraId id the Camera2 service accepts in `openCamera`.
 * @param zoomLabel ratio against the main back lens, derived from the two horizontal fields of view
 *   (`0.6f` for `0.6x`). A focal-length ratio alone is wrong as soon as the sensors differ in size.
 * @param horizontalFovDegrees horizontal field of view of this lens, for logs and diagnostics.
 */
data class UltrawideLens(
    val cameraId: String,
    val zoomLabel: Float,
    val horizontalFovDegrees: Float = 0f
)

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

    private val edgeModes: IntArray? =
        characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)

    private val noiseReductionModes: IntArray? =
        characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)

    private val afModes: IntArray? =
        characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)

    val supportsNoiseReductionOff: Boolean =
        noiseReductionModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) == true

    val supportsNoiseReductionMinimal: Boolean =
        noiseReductionModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL) == true

    val supportsNoiseReductionFast: Boolean =
        noiseReductionModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST) == true

    val supportsEdgeModeOff: Boolean =
        edgeModes?.contains(CameraMetadata.EDGE_MODE_OFF) == true

    /** Low-latency sharpening the live preview / video pipeline can request. */
    val supportsEdgeFast: Boolean =
        edgeModes?.contains(CameraMetadata.EDGE_MODE_FAST) == true

    /** Still-capture sharpness / denoise modes; a mode that is not advertised must never be sent. */
    val supportsEdgeHighQuality: Boolean =
        edgeModes?.contains(CameraMetadata.EDGE_MODE_HIGH_QUALITY) == true

    val supportsNoiseReductionHighQuality: Boolean =
        noiseReductionModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true

    val supportsAutoFocus: Boolean = afModes?.any {
        it == CameraMetadata.CONTROL_AF_MODE_AUTO ||
            it == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
            it == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO ||
            it == CameraMetadata.CONTROL_AF_MODE_MACRO
    } == true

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

    /**
     * API 33 preview stabilization: the HAL stabilises the preview stream *and* the recorded stream
     * with its own crop, so the software gyro-EIS layer only needs to trim the residual instead of
     * running a second, competing stabiliser (which is what rubber-bands while panning).
     */
    val supportsPreviewStabilization: Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            videoStabilizationModes?.contains(
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            ) == true

    private val aeCompensationRange: Range<Int>? =
        characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)

    /**
     * Zoom range the sensor advertises (`CONTROL_ZOOM_RATIO_RANGE`, API 30+). A logical camera that
     * bundles an ultrawide lens reports `minZoomRatio < 1.0f`, which is what enables the `0.6x`
     * quick-zoom chip; older devices and fixed-focus sensors report nothing and stay at 1x.
     */
    private val zoomRange: Range<Float>? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } else {
            null
        }

    val minZoomRatio: Float = zoomRange?.lower?.takeIf { it > 0f } ?: MIN_ZOOM_FALLBACK

    val maxZoomRatio: Float =
        zoomRange?.upper?.takeIf { it > 0f }?.coerceAtLeast(minZoomRatio) ?: minZoomRatio

    /** True when the sensor can actually move the zoom ratio (i.e. the key is advertised). */
    val supportsZoom: Boolean
        get() = zoomRange != null && maxZoomRatio > minZoomRatio

    /** True when the lens reaches below 1x, i.e. an ultrawide field of view is available. */
    val hasUltraWide: Boolean
        get() = supportsZoom && minZoomRatio < 1f

    /** Shortest focal length of the lens in mm; 0 when the sensor does not advertise it. */
    val minFocalLength: Float =
        characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.filter { it > 0f }?.minOrNull() ?: 0f

    /** Physical width of the sensor in mm; 0 when the firmware does not advertise it. */
    val sensorPhysicalWidth: Float =
        characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 0f

    /**
     * Horizontal field of view of the widest lens, in radians (`2·atan(sensorWidth / 2·focal)`).
     *
     * This — not the focal length — is what tells two lenses apart: a 2.8 mm lens on a 1/3.4"
     * sensor and a 2.8 mm lens on a 1/2" sensor see very different angles, so comparing focal
     * lengths alone mislabelled the CM7 ultrawide as `0.9x`. 0 when the sensor hides either value.
     */
    val horizontalFov: Float = horizontalFovRadians(minFocalLength, sensorPhysicalWidth)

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

    /**
     * Negotiates [preset] for [aspect]: the advertised size is filtered to the requested ratio so
     * the viewfinder, the recorder and the stills all share one geometry.
     *
     * [allowHighSpeed] = false skips the constrained high-speed session and settles on the highest
     * fixed 30 fps range; the controller uses that as the safe fallback when a device advertises
     * 60 fps but rejects the high-speed session.
     */
    fun resolveVideo(
        preset: VideoPreset,
        aspect: AspectRatio = AspectRatio.RATIO_16_9,
        allowHighSpeed: Boolean = true
    ): ResolvedVideoConfig =
        resolvedPresets.getOrPut("${preset.id}#${aspect.name}#$allowHighSpeed") {
            resolve(preset, aspect, allowHighSpeed)
        }

    private fun resolve(
        preset: VideoPreset,
        aspect: AspectRatio,
        allowHighSpeed: Boolean
    ): ResolvedVideoConfig {
        val candidates = videoSizes.ifEmpty { previewSizes }
        val size = bestSizeForAspect(candidates, aspect, preset.width, preset.height)
        if (preset.fps <= 30) {
            val range = fpsRangeFor(preset.fps)
            return ResolvedVideoConfig(preset, size, range.upper, range, highSpeed = false, degraded = false)
        }
        // Tier 1: a constrained high-speed session, the only session type that really delivers
        // 60 fps on the CM7. It needs the recorder surface directly (see `startRecording`).
        if (allowHighSpeed) {
            highSpeedRangeFor(size, preset.fps)?.let { range ->
                return ResolvedVideoConfig(
                    preset = preset,
                    size = size,
                    fps = range.upper,
                    fpsRange = range,
                    highSpeed = true,
                    degraded = false
                )
            }
            // Some firmwares only advertise the 60 fps size through getHighSpeedVideoSizes() and
            // leave it out of getOutputSizes(MediaRecorder): fall back to the high-speed size of the
            // same aspect so the preset still records at its requested rate.
            val highSpeedSize = bestSizeForAspect(
                highSpeedSizes,
                aspect,
                preset.width,
                preset.height
            )
            if (highSpeedSize != size) {
                highSpeedRangeFor(highSpeedSize, preset.fps)?.let { range ->
                    return ResolvedVideoConfig(
                        preset = preset,
                        size = highSpeedSize,
                        fps = range.upper,
                        fpsRange = range,
                        highSpeed = true,
                        degraded = false
                    )
                }
            }
        }
        // Tier 2: a standard session may still advertise the requested rate (e.g. [60,60]).
        // Tier 3: otherwise the highest advertised rate is used and the UI is told it degraded.
        val standardRange = if (allowHighSpeed) fpsRangeFor(preset.fps) else steadyFpsRange(30)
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

    /**
     * Size of the OpenGL OES input surface. The video size is preferred so 4K recordings are fed by
     * true 4K frames, but only when the sensor advertises it as a preview (SurfaceTexture) size —
     * a MediaRecorder-only size would make `createCaptureSession()` reject the session.
     */
    fun glInputSizeFor(videoSize: Size): Size {
        if (previewSizes.isEmpty()) return videoSize
        if (previewSizes.any { it == videoSize }) return videoSize
        return previewSizeFor(videoSize)
    }

    /**
     * Size of the surface Camera2 renders the preview into for [config].
     *
     * A constrained high-speed session only accepts buffers advertised by
     * `getHighSpeedVideoSizes()`, so the usual 1080p preview cap cannot apply there — the
     * negotiated high-speed size is used as-is. Everything else keeps the GL input size.
     */
    fun previewSurfaceSizeFor(config: ResolvedVideoConfig): Size =
        if (config.highSpeed) config.size else glInputSizeFor(config.size)

    fun photoSize(aspect: AspectRatio): Size {
        val matching = photoSizes.filter { aspectMatches(it, aspect) }
        return matching.maxByOrNull { area(it) }
            ?: photoSizes.maxByOrNull { area(it) }
            ?: Size(1920, 1080)
    }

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

    /**
     * Flexible AE range that still ends at [fps], e.g. `[15, 30]` or `[5, 30]`.
     *
     * A fixed `[30, 30]` range forces AE to keep the shutter at 1/30 s and make up for a dark
     * indoor scene with gain, which is exactly where the visible grain comes from. Letting the
     * sensor drop to 15 fps lengthens the exposure and drops ISO by a full stop. The tightest
     * flexible range wins (`[15, 30]` over `[5, 30]`) so the preview stutters as little as
     * possible; `fpsRangeFor` is the fallback when the sensor only advertises fixed ranges.
     */
    fun flexibleFpsRange(fps: Int): Range<Int> {
        val flexible = aeFpsRanges.filter { it.upper == fps && it.lower < fps }
        return flexible.maxByOrNull { it.lower } ?: fpsRangeFor(fps)
    }

    /**
     * High-speed FPS range for [size], or null when a constrained high-speed session cannot serve
     * [fps].
     *
     * Only ranges that *top out* at [fps] qualify: a sensor advertising `[30, 120]` would otherwise
     * be recorded at 120 fps while the preset (and the recorder) say 60, which plays back at half
     * speed. The tightest range wins, so `[60, 60]` beats `[30, 60]`.
     */
    fun highSpeedRangeFor(size: Size, fps: Int): Range<Int>? {
        if (highSpeedSizes.none { it == size }) return null
        return highSpeedFpsRanges(size)
            .filter { it.contains(fps) && it.upper == fps }
            .minByOrNull { it.upper - it.lower }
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

    /**
     * Clamps a zoom ratio to what the sensor advertises. Values outside
     * `CONTROL_ZOOM_RATIO_RANGE` make Camera2 reject the whole request, so every zoom value goes
     * through here before it reaches a `CaptureRequest`.
     */
    fun clampZoom(ratio: Float): Float = ratio.coerceIn(minZoomRatio, maxZoomRatio)

    /**
     * Highest fixed frame-rate range the sensor advertises up to [cap] (`[30, 30]` on the TECNO
     * CM7). ACTION locks this so AE cannot lengthen the exposure to compensate for a jolt, which is
     * what turns running footage into a blur.
     */
    fun steadyFpsRange(cap: Int): Range<Int> {
        val fixed = aeFpsRanges.filter { it.lower == it.upper && it.upper <= cap }
        fixed.maxByOrNull { it.upper }?.let { return it }
        val bounded = aeFpsRanges.filter { it.upper <= cap }
        if (bounded.isNotEmpty()) return bounded.minByOrNull { it.upper - it.lower } ?: bounded.first()
        return fpsRangeFor(cap)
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

    /**
     * Largest advertised size with the requested [aspect] that does not exceed the preset's pixel
     * count; when the device only offers a different ratio, the closest size wins so the request
     * can never fail.
     */
    private fun bestSizeForAspect(
        candidates: List<Size>,
        aspect: AspectRatio,
        targetWidth: Int,
        targetHeight: Int
    ): Size {
        if (candidates.isEmpty()) return Size(targetWidth, targetHeight)
        val matching = candidates.filter { aspectMatches(it, aspect) }
        if (matching.isEmpty()) return bestSize(candidates, targetWidth, targetHeight)
        val targetArea = area(Size(targetWidth, targetHeight))
        return matching.filter { area(it) <= targetArea }.maxByOrNull { area(it) }
            ?: matching.minByOrNull { area(it) }
            ?: matching.first()
    }

    /** Compares the long/short side ratio so portrait and landscape entries both match. */
    private fun aspectMatches(size: Size, aspect: AspectRatio): Boolean {
        val longSide = maxOf(size.width, size.height).toDouble()
        val shortSide = minOf(size.width, size.height).toDouble()
        if (shortSide <= 0.0) return false
        return abs(longSide / shortSide - aspect.ratio) < ASPECT_TOLERANCE
    }

    private fun area(size: Size): Long = size.width.toLong() * size.height.toLong()

    companion object {
        /** 4:3 and 16:9 must not catch 16:10 or 5:4 buffers. */
        private const val ASPECT_TOLERANCE = 0.03

        /** Zoom is fixed at 1x when the sensor advertises no `CONTROL_ZOOM_RATIO_RANGE`. */
        private const val MIN_ZOOM_FALLBACK = 1f

        /** Camera id of the main back lens; the ultrawide is the reference for its focal length. */
        const val MAIN_BACK_ID = "0"

        /** Ids some OEM firmwares use for a lens that `cameraIdList` does not advertise. */
        val HIDDEN_CAMERA_IDS = listOf("2", "3", "4", "5")

        /** Plausible range for the chip label; anything wider/narrower is a bogus characteristic. */
        private val ULTRAWIDE_LABEL_RANGE = 0.5f..0.7f

        /**
         * Field-of-view ratio (main / candidate) below which a hidden back lens counts as an
         * ultrawide. Equal sensor sizes turn this into the old focal-length ratio, but a smaller
         * sensor now widens the cone instead of hiding it.
         */
        private const val ULTRAWIDE_FOV_RATIO = 0.9f

        /**
         * Horizontal field of view of a lens, in radians: `2 · atan(sensorWidth / (2 · focal))`.
         *
         * Both inputs are in mm; the sensor width is the *full* sensor width, which is what
         * `SENSOR_INFO_PHYSICAL_SIZE` reports. Returns 0 for a missing characteristic so callers
         * can fall back instead of dividing by zero.
         */
        fun horizontalFovRadians(focalLengthMm: Float, sensorWidthMm: Float): Float {
            if (focalLengthMm <= 0f || sensorWidthMm <= 0f) return 0f
            return 2f * atan(sensorWidthMm / (2f * focalLengthMm))
        }

        /**
         * Zoom label of an ultrawide lens relative to the main one, from the two horizontal fields
         * of view: `tan(mainFov / 2) / tan(ultrawideFov / 2)`.
         *
         * The tangent ratio is the linear magnification between the two cones, i.e. exactly what a
         * `0.6x` chip means, while `focalMain / focalUltra` only equals it when both sensors are the
         * same size. The result is rounded to one decimal and clamped to
         * [ULTRAWIDE_LABEL_RANGE] (`0.5x`–`0.7x`) because the chip is a marketing-grade label, not
         * a measurement. Returns 1f — "not an ultrawide" — when the candidate is not clearly wider
         * than the main lens, which keeps a second main-ish lens from producing a `0.9x` chip.
         */
        fun zoomLabelFromFov(mainFovRadians: Float, ultrawideFovRadians: Float): Float {
            if (mainFovRadians <= 0f || ultrawideFovRadians <= 0f) return 1f
            val mainTan = tan(mainFovRadians / 2f)
            val ultrawideTan = tan(ultrawideFovRadians / 2f)
            if (mainTan <= 0f || ultrawideTan <= 0f || ultrawideTan <= mainTan) return 1f
            val ratio = mainTan / ultrawideTan
            if (ratio >= ULTRAWIDE_FOV_RATIO) return 1f
            val clamped = ratio.coerceIn(ULTRAWIDE_LABEL_RANGE.start, ULTRAWIDE_LABEL_RANGE.endInclusive)
            return (clamped * 10f).roundToInt() / 10f
        }

        /**
         * Looks for an ultrawide sensor behind [HIDDEN_CAMERA_IDS], i.e. an id that
         * `getCameraIdList()` hides but that still answers `getCameraCharacteristics()`.
         *
         * A candidate has to be back-facing and see a clearly wider horizontal field of view than
         * [mainBackId]; the widest one wins and its label comes from the tangent ratio of the two
         * cones ([zoomLabelFromFov]). Every probe is wrapped: an OEM that throws
         * `IllegalArgumentException`, `CameraAccessException` or `SecurityException` for the hidden
         * ids simply yields `null`, and the UI stays at 1x.
         */
        fun probeUltrawideLens(
            cameraManager: CameraManager,
            mainBackId: String = MAIN_BACK_ID
        ): UltrawideLens? {
            val mainCaps = runCatching {
                CameraCapabilities(mainBackId, cameraManager.getCameraCharacteristics(mainBackId))
            }.getOrNull() ?: return null
            val mainFov = mainCaps.horizontalFov
            val advertised = runCatching { cameraManager.cameraIdList.toSet() }
                .getOrDefault(emptySet())

            var widest: UltrawideLens? = null
            var widestFov = 0f
            HIDDEN_CAMERA_IDS.forEach { id ->
                if (id in advertised) return@forEach
                val caps = runCatching {
                    CameraCapabilities(id, cameraManager.getCameraCharacteristics(id))
                }.getOrNull() ?: return@forEach
                if (caps.lensFacing != CameraCharacteristics.LENS_FACING_BACK) return@forEach
                val fov = caps.horizontalFov
                if (fov <= widestFov) return@forEach
                val label = zoomLabelFromFov(mainFov, fov)
                if (label >= 1f) return@forEach
                widestFov = fov
                widest = UltrawideLens(
                    cameraId = id,
                    zoomLabel = label,
                    horizontalFovDegrees = Math.toDegrees(fov.toDouble()).toFloat()
                )
            }
            return widest
        }
    }
}
