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
 * Gyro-EIS source of truth (layer 2 of [StabilizationMode.SMOOTH]).
 *
 * The gyroscope angular rate is split into a slow component (intentional hand movement) and a fast
 * residual (micro shake) with a first-order low-pass. The residual is integrated into a small,
 * leaky angle so the correction always decays back to centre instead of drifting, then smoothed
 * once more before it reaches the GPU. [readOffset] hands the renderer a rotation plus a pan in
 * normalised device coordinates, which `CameraGlRenderer` applies inside the 12% digital crop.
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

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private var smoothedRollDeg = 0f

    private var lastTimestampNs = 0L
    private var hasData = false

    @Volatile
    private var enabled = false

    @Volatile
    private var released = false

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

    /** Registers the sensor while Smooth+ is active; safe to call repeatedly. */
    fun setEnabled(value: Boolean) {
        if (released || enabled == value) return
        enabled = value
        val manager = sensorManager ?: return
        if (value) {
            synchronized(lock) { resetLocked() }
            val sensor = gyroscope ?: rotationVector ?: return
            val period = if (sensor === gyroscope) GYRO_SAMPLING_US else ROTATION_SAMPLING_US
            runCatching { manager.registerListener(listener, sensor, period, sensorHandler) }
                .onFailure { Log.w(TAG, "registerListener failed", it) }
        } else {
            runCatching { manager.unregisterListener(listener) }
                .onFailure { Log.w(TAG, "unregisterListener failed", it) }
            synchronized(lock) { resetLocked() }
        }
    }

    /**
     * Fills [out] with `[rotationDeg, panX, panY]` in device-normalised units and returns false when
     * no usable sample exists yet (the renderer then draws without EIS).
     */
    fun readOffset(out: FloatArray): Boolean {
        if (!enabled) return false
        synchronized(lock) {
            if (!hasData) return false
            val rollDeg = Math.toDegrees(smoothShake[2].toDouble()).toFloat() * ROLL_GAIN
            // Portrait axes: Z is the roll axis, Y yaws (horizontal pan), X pitches (vertical pan).
            val panX = -smoothShake[1] * PAN_GAIN
            val panY = smoothShake[0] * PAN_GAIN
            out[0] = rollDeg.coerceIn(-MAX_ROLL_DEG, MAX_ROLL_DEG)
            out[1] = panX.coerceIn(-MAX_PAN, MAX_PAN)
            out[2] = panY.coerceIn(-MAX_PAN, MAX_PAN)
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
        val dt = sampleInterval(event.timestamp)
        val rateAlpha = 1f - exp(-dt / RATE_TAU)
        val decay = exp(-dt / RESIDUAL_TAU)
        val smoothAlpha = 1f - exp(-dt / SMOOTH_TAU)
        synchronized(lock) {
            updateAxis(0, event.values[0], dt, rateAlpha, decay, smoothAlpha)
            updateAxis(1, event.values[1], dt, rateAlpha, decay, smoothAlpha)
            updateAxis(2, event.values[2], dt, rateAlpha, decay, smoothAlpha)
            hasData = true
        }
    }

    /** Roll-only fallback for devices whose gyroscope is unavailable. */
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
            smoothShake[2] = Math.toRadians((smoothedRollDeg - rollDeg).toDouble()).toFloat()
            hasData = true
        }
    }

    private fun updateAxis(
        axis: Int,
        rate: Float,
        dt: Float,
        rateAlpha: Float,
        decay: Float,
        smoothAlpha: Float
    ) {
        lowPassRate[axis] += (rate - lowPassRate[axis]) * rateAlpha
        val shakeRate = rate - lowPassRate[axis]
        shakeAngle[axis] = (shakeAngle[axis] + shakeRate * dt) * decay
        smoothShake[axis] += (shakeAngle[axis] - smoothShake[axis]) * smoothAlpha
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
        smoothedRollDeg = 0f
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
        const val RATE_TAU = 0.12f
        const val RESIDUAL_TAU = 0.35f
        const val SMOOTH_TAU = 0.06f

        const val ROLL_GAIN = 0.6f
        const val PAN_GAIN = 0.35f
        const val MAX_ROLL_DEG = 2.5f
        const val MAX_PAN = 0.035f
    }
}
