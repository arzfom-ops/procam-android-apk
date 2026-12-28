package com.camonpro.studio.camera

/** AUTO lets Camera2 run 3A; PRO drives sensor sensitivity/exposure time manually. */
enum class ExposureMode { AUTO, PRO }

/**
 * Everything the user can drive from the PRO panel. Values are clamped against
 * [ManualProfile] before they reach Camera2, so an out-of-range slider can never cause
 * IllegalArgumentException.
 */
data class ManualSettings(
    val exposureMode: ExposureMode = ExposureMode.AUTO,
    val ev: Float = 0f,
    val iso: Int = 400,
    val shutterNanos: Long = 16_666_667L,
    val focusDistance: Float = 0f,
    val manualFocus: Boolean = false,
    val aeLock: Boolean = false,
    val awbLock: Boolean = false
) {
    val isPro: Boolean
        get() = exposureMode == ExposureMode.PRO
}

/** Ranges read from [android.hardware.camera2.CameraCharacteristics] for the current camera. */
data class ManualProfile(
    val evMin: Float = -2f,
    val evMax: Float = 2f,
    val evStep: Float = 0.1f,
    val isoRange: IntRange = 100..3200,
    val shutterRange: LongRange = 8_000_000L..100_000_000L,
    val minFocusDistance: Float = 0f,
    val manualSensor: Boolean = false,
    val aeLockAvailable: Boolean = false,
    val awbLockAvailable: Boolean = false
) {
    val supportsFocus: Boolean
        get() = minFocusDistance > 0f
}

fun ManualSettings.clampTo(profile: ManualProfile): ManualSettings = copy(
    ev = ev.coerceIn(profile.evMin, profile.evMax),
    iso = iso.coerceIn(profile.isoRange),
    shutterNanos = shutterNanos.coerceIn(profile.shutterRange),
    focusDistance = focusDistance.coerceIn(0f, profile.minFocusDistance)
)
