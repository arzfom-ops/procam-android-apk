package com.camonpro.studio.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlin.math.abs
import kotlin.math.exp

/**
 * Gyro-EIS source of truth (layer 2 of [StabilizationMode.SMOOTH] and
 * [StabilizationMode.ACTION]).
 *
 * The gyroscope angular rate is split into a slow component (intentional hand movement) and a fast
 * residual (micro shake) with a first-order low-pass. The residual is integrated into a small,
 * leaky angle so the correction always decays back to centre instead of drifting, then smoothed
 * once more before it reaches the GPU: a first-order low-pass for SMOOTH+, a critically damped
 * spring for ACTION so footstep jolts are absorbed without the overshoot a plain low-pass leaves
 * behind while slow pans are still followed. ACTION additionally registers the rotation vector and
 * feeds a fraction of the measured roll back as horizon lock. [readOffset] hands the renderer a
 * rotation plus a pan in normalised device coordinates, which `CameraGlRenderer` applies inside the
 * digital crop of [tuning].
 *
 * Sensor callbacks run on their own `CamonPro-Gyro` thread so neither the UI nor the `CamonPro-Camera`
 * thread ever blocks on sensor delivery, and everything is unregistered in [release]. The horizon
 * overlay owns its own rotation-vector registration, so both can run at the same time.
 */
class GyroStabilizer(context: Context) {

    private val sensorManager: SensorManager? = context.applicationContext
        .getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val gyroscope: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val rotationVector: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val sensorThread = HandlerThread("CamonPro-Gyro").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)

    private val lock = Any()
    private val lowPassRate = FloatArray(3)
    private val shakeAngle = FloatArray(3)
    private val smoothShake = FloatArray(3)
    private val shakeVelocity = FloatArray(3)

    /** Smoothed |angular rate| per axis; drives the pan gate that fades the correction out. */
    private val panSpeed = FloatArray(3)

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private var smoothedRollDeg = 0f
    private var horizonRollDeg = 0f

    private var lastTimestampNs = 0L
    private var hasData = false

    @Volatile
    private var enabled = false

    @Volatile
    private var released = false

    @Volatile
    private var activeTuning: StabilizerTuning = StabilizerTuning.SMOOTH

    /** Active tuning; `CameraGlRenderer` reads it for the crop slack and the offset clamps. */
    val tuning: StabilizerTuning
        get() = activeTuning

    /** Switches between the SMOOTH+ and ACTION profiles; re-registers sensors if needed. */
    fun setTuning(value: StabilizerTuning) {
        if (activeTuning == value) return
        activeTuning = value
        if (enabled) registerLocked()
    }

    val isAvailable: Boolean
        get() = sensorManager != null && (gyroscope != null || rotationVector != null)

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> onGyroscope(event)
                Sensor.TYPE_ROTATION_VECTOR -> onRotationVector(event)
                else -> Unit
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Registers the sensors while a gyro-EIS mode is active; safe to call repeatedly. */
    fun setEnabled(value: Boolean) {
        if (released || enabled == value) return
        enabled = value
        if (value) {
            registerLocked()
        } else {
            runCatching { sensorManager?.unregisterListener(listener) }
                .onFailure { Log.w(TAG, "unregisterListener failed", it) }
            synchronized(lock) { resetLocked() }
        }
    }

    /**
     * (Re)registers the sensor set the active tuning needs: the gyroscope for the shake term, plus
     * the rotation vector when the profile levels the horizon (ACTION) or when no gyroscope exists.
     */
    private fun registerLocked() {
        val manager = sensorManager ?: return
        runCatching { manager.unregisterListener(listener) }
        val sensors = buildList {
            gyroscope?.let { add(it) }
            if (rotationVector != null && (gyroscope == null || activeTuning.horizonLock > 0f)) {
                add(rotationVector)
            }
        }
        synchronized(lock) { resetLocked() }
        sensors.forEach { sensor ->
            val period = if (sensor.type == Sensor.TYPE_GYROSCOPE) {
                GYRO_SAMPLING_US
            } else {
                ROTATION_SAMPLING_US
            }
            runCatching { manager.registerListener(listener, sensor, period, sensorHandler) }
                .onFailure { Log.w(TAG, "registerListener failed", it) }
        }
    }

    /**
     * Fills [out] with `[rotationDeg, panX, panY]` in device-normalised units and returns false when
     * no usable sample exists yet (the renderer then draws without EIS).
     *
     * The residual is passed through a deadzone first (micro jitter below it is not a shake at all)
     * and scaled by a pan gate: once the operator pans faster than [StabilizerTuning.panFollowSpeed]
     * the correction fades to [StabilizerTuning.panFollowFloor] instead of pulling the frame back,
     * so the picture follows the hand instead of lagging behind it.
     */
    fun readOffset(out: FloatArray): Boolean {
        if (!enabled) return false
        val profile = activeTuning
        synchronized(lock) {
            if (!hasData) return false
            val rollGate = StabilizerShaping.panGate(panSpeed[2], profile)
            val yawGate = StabilizerShaping.panGate(panSpeed[1], profile)
            val pitchGate = StabilizerShaping.panGate(panSpeed[0], profile)
            val rollDeg = StabilizerShaping.deadzone(
                Math.toDegrees(smoothShake[2].toDouble()).toFloat() * profile.rollGain,
                profile.deadzoneDeg
            ) * rollGate
            // Horizon lock counter-rotates by the measured roll; it runs opposite to the screen
            // rotation (see onRotationVector), hence the minus sign.
            val level = -horizonRollDeg * profile.horizonLock
            // Portrait axes: Z is the roll axis, Y yaws (horizontal pan), X pitches (vertical pan).
            val panX = -StabilizerShaping.deadzone(
                smoothShake[1] * profile.panGain,
                profile.deadzonePan
            ) * yawGate
            val panY = StabilizerShaping.deadzone(
                smoothShake[0] * profile.panGain,
                profile.deadzonePan
            ) * pitchGate
            out[0] = (rollDeg + level).coerceIn(-profile.maxRollDeg, profile.maxRollDeg)
            out[1] = panX.coerceIn(-profile.maxPan, profile.maxPan)
            out[2] = panY.coerceIn(-profile.maxPan, profile.maxPan)
        }
        return true
    }

    fun release() {
        if (released) return
        released = true
        enabled = false
        runCatching { sensorManager?.unregisterListener(listener) }
        sensorThread.quitSafely()
    }

    // ------------------------------------------------------------ sensor math

    private fun onGyroscope(event: SensorEvent) {
        if (released || !enabled) return
        val profile = activeTuning
        val dt = sampleInterval(event.timestamp)
        val rateAlpha = 1f - exp(-dt / profile.rateTau)
        val decay = exp(-dt / profile.residualTau)
        val smoothAlpha = 1f - exp(-dt / profile.smoothTau)
        synchronized(lock) {
            updateAxis(0, event.values[0], dt, rateAlpha, decay, smoothAlpha, profile)
            updateAxis(1, event.values[1], dt, rateAlpha, decay, smoothAlpha, profile)
            updateAxis(2, event.values[2], dt, rateAlpha, decay, smoothAlpha, profile)
            hasData = true
        }
    }

    /**
     * Absolute attitude: the fallback roll source on devices without a gyroscope, and the horizon
     * lock reference for ACTION. The remapped roll runs opposite to the screen-space rotation, which
     * is why the shake residual is `smoothed - roll` and [readOffset] subtracts the lock term.
     */
    private fun onRotationVector(event: SensorEvent) {
        if (released || !enabled) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.remapCoordinateSystem(
            rotationMatrix,
            SensorManager.AXIS_X,
            SensorManager.AXIS_Z,
            remappedMatrix
        )
        SensorManager.getOrientation(remappedMatrix, orientation)
        val rollDeg = Math.toDegrees(orientation[2].toDouble()).toFloat()
        synchronized(lock) {
            smoothedRollDeg += (rollDeg - smoothedRollDeg) * ROTATION_FALLBACK_ALPHA
            horizonRollDeg = smoothedRollDeg
            if (gyroscope == null) {
                smoothShake[2] = Math.toRadians((smoothedRollDeg - rollDeg).toDouble()).toFloat()
            }
            hasData = true
        }
    }

    private fun updateAxis(
        axis: Int,
        rate: Float,
        dt: Float,
        rateAlpha: Float,
        decay: Float,
        smoothAlpha: Float,
        profile: StabilizerTuning
    ) {
        lowPassRate[axis] += (rate - lowPassRate[axis]) * rateAlpha
        val shakeRate = rate - lowPassRate[axis]
        shakeAngle[axis] = (shakeAngle[axis] + shakeRate * dt) * decay
        // Intentional-motion speed, low-passed on the same time constant as the rate split.
        panSpeed[axis] += (abs(rate) - panSpeed[axis]) * rateAlpha
        if (profile.springHz > 0f) {
            updateSpring(axis, dt, profile)
        } else {
            smoothShake[axis] += (shakeAngle[axis] - smoothShake[axis]) * smoothAlpha
        }
    }

    /**
     * Semi-implicit spring-damper (`ω = 2π·springHz`, `c = 2ζω`): the correction is pulled towards
     * the current shake angle instead of chasing it exponentially, so a footstep jolt is absorbed
     * in one overshoot-free swing and a slow pan still tracks. `ω·dt` stays far below 2 at 100 Hz,
     * which keeps the explicit step stable.
     */
    private fun updateSpring(axis: Int, dt: Float, profile: StabilizerTuning) {
        val omega = 2f * Math.PI.toFloat() * profile.springHz
        val stiffness = omega * omega
        val damping = 2f * profile.damping * omega
        val acceleration =
            stiffness * (shakeAngle[axis] - smoothShake[axis]) - damping * shakeVelocity[axis]
        shakeVelocity[axis] += acceleration * dt
        smoothShake[axis] += shakeVelocity[axis] * dt
    }

    private fun sampleInterval(timestampNs: Long): Float {
        val previous = lastTimestampNs
        lastTimestampNs = timestampNs
        if (previous == 0L) return NOMINAL_DT
        val dt = (timestampNs - previous) / 1_000_000_000.0
        if (abs(dt) > MAX_DT || dt <= 0.0) return NOMINAL_DT
        return dt.toFloat()
    }

    private fun resetLocked() {
        lowPassRate.fill(0f)
        shakeAngle.fill(0f)
        smoothShake.fill(0f)
        shakeVelocity.fill(0f)
        panSpeed.fill(0f)
        smoothedRollDeg = 0f
        horizonRollDeg = 0f
        lastTimestampNs = 0L
        hasData = false
    }

    private companion object {
        const val TAG = "CamonProGyro"

        const val GYRO_SAMPLING_US = 10_000
        const val ROTATION_SAMPLING_US = 20_000
        const val ROTATION_FALLBACK_ALPHA = 0.05f

        const val NOMINAL_DT = 0.01f
        const val MAX_DT = 0.1
    }
}
