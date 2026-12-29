package com.camonpro.studio.camera

import android.content.Context
import android.hardware.SensorManager
import android.view.OrientationEventListener
import kotlin.math.abs

/**
 * Physical orientation of the phone, expressed as the `Surface.ROTATION_*` value the capture
 * geometry needs.
 *
 * The UI is locked to portrait, so `Display.getRotation()` stays `ROTATION_0` however the phone is
 * held. Photos and videos therefore have to take their orientation from the device itself, which is
 * what [DeviceOrientationListener] reports.
 *
 * The angle comes from `OrientationEventListener`: 0 = natural (portrait) orientation, 90 = turned
 * a quarter counter-clockwise, and so on. The mapping to display rotation and the [HYSTERESIS_DEGREES]
 * dead band around every quadrant boundary keep a hand-held phone from flipping between portrait
 * and landscape while the angle hovers on 45° / 135° / 225° / 315°.
 */
internal object DeviceOrientation {

    /** No orientation event has been seen yet. */
    const val UNKNOWN = -1

    /** How far inside a quadrant the device must be before the quadrant is adopted. */
    const val HYSTERESIS_DEGREES = 12

    /** Quadrant boundaries in `OrientationEventListener` degrees. */
    private val BOUNDARIES = intArrayOf(45, 135, 225, 315)

    /** Display rotation (0 / 90 / 180 / 270) for an `OrientationEventListener` angle. */
    fun quadrantOf(degrees: Int): Int = when {
        degrees < 45 || degrees >= 315 -> 0
        degrees < 135 -> 270
        degrees < 225 -> 180
        else -> 90
    }

    /**
     * Quadrant to adopt for [degrees] given the [current] one. A new quadrant is only adopted once
     * the angle is at least [hysteresis] degrees inside it, so jitter around a boundary is ignored.
     * An unknown angle (or `ORIENTATION_UNKNOWN`, i.e. -1) keeps [current].
     */
    fun rotationFor(
        degrees: Int,
        current: Int,
        hysteresis: Int = HYSTERESIS_DEGREES
    ): Int {
        if (degrees < 0 || degrees >= 360) return current
        val candidate = quadrantOf(degrees)
        if (candidate == current) return current
        if (current != UNKNOWN && distanceToBoundary(degrees) < hysteresis) return current
        return candidate
    }

    private fun distanceToBoundary(degrees: Int): Int =
        BOUNDARIES.minOf { boundary -> abs(degrees - boundary) }
}

/**
 * Lifecycle-bound `OrientationEventListener`: [enable] only registers the sensor while the screen
 * is started and [disable] unregisters it, so the accelerometer is never left running in the
 * background. The callback runs on the thread that called [enable] (the main thread).
 */
class DeviceOrientationListener(
    context: Context,
    private val onRotationChanged: (Int) -> Unit
) {

    private val listener = object : OrientationEventListener(
        context,
        SensorManager.SENSOR_DELAY_NORMAL
    ) {
        override fun onOrientationChanged(orientation: Int) {
            val next = DeviceOrientation.rotationFor(orientation, current)
            if (next == current) return
            current = next
            onRotationChanged(next)
        }
    }

    private var enabled = false

    /** Last reported quadrant, [DeviceOrientation.UNKNOWN] before the first event. */
    var current: Int = DeviceOrientation.UNKNOWN
        private set

    fun enable() {
        if (enabled) return
        if (!listener.canDetectOrientation()) return
        enabled = true
        listener.enable()
    }

    fun disable() {
        if (!enabled) return
        enabled = false
        listener.disable()
    }
}
