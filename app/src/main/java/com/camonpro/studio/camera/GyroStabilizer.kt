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
import kotlin.math.max

/**
 * RockSteady-inspired gyro-EIS core (layer 2 of [StabilizationMode.SMOOTH] and
 * [StabilizationMode.ACTION]).
 *
 * Unlike the old draw-time read of a filtered angular rate, this class keeps a **3D orientation
 * history**: every gyroscope sample is integrated into a unit quaternion (`QuaternionMath.integrate`)
 * and stored in a ring buffer keyed by `SensorEvent.timestamp`. A frame asks for the orientation at
 * *its own* `SurfaceTexture.timestamp` (`sampleCorrection`) minus a small readout/exposure offset,
 * so the correction is synchronised with the exposure instead of lagging it by 30–50 ms.
 *
 * A target quaternion follows the raw orientation with an adaptive SLERP: a long time constant for
 * the high-frequency footstep/hand shake, a shorter effective one (boosted alpha) while the operator
 * pans deliberately. The correction `q_corr = q_smooth ⊗ q_raw*` is turned into a calibrated
 * perspective homography by [QuaternionMath.homography] and clamped to the digital crop, so it can
 * never pull a black edge into the frame. ACTION additionally levels the horizon with a roll
 * correction from the rotation vector.
 *
 * Sensor callbacks run on their own `CamonPro-Gyro` thread. The sensor callback writes the history,
 * the GL thread reads it; both go through [lock], and the interpolation itself copies two samples
 * before doing any math so the critical section stays tiny.
 */
class GyroStabilizer(context: Context) {

    private val sensorManager: SensorManager? = context.applicationContext
        .getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    /** Calibrated gyro when the HAL has it; the uncalibrated one loses its reported bias instead. */
    private val gyroscope: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val uncalibratedGyroscope: Sensor? = if (gyroscope == null) {
        sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
    } else {
        null
    }
    private val activeGyroscope: Sensor? = gyroscope ?: uncalibratedGyroscope

    private val rotationVector: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val sensorThread = HandlerThread("CamonPro-Gyro").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)

    private val lock = Any()
    private val history = QuaternionHistory()

    /** Buffer for the ACTION post-processor; only filled while [logging] is true. */
    private val logBuilder = GyroLogBuilder()

    @Volatile
    private var logging = false

    private val qRaw = FloatArray(4).also { QuaternionMath.identity(it) }
    private val qSmooth = FloatArray(4).also { QuaternionMath.identity(it) }
    private val qFrame = FloatArray(4)
    private val qCorrection = FloatArray(4)
    private val qScratch = FloatArray(4)
    private val qHorizon = FloatArray(4)
    private val qAbsolute = FloatArray(4)

    /** Latest angular rate (rad/s); the adaptive SLERP uses its magnitude as a jolt indicator. */
    private val rates = FloatArray(3)

    /** Smoothed |angular rate| per axis; intentional pan speed for the pan gate. */
    private val panSpeed = FloatArray(3)

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private var smoothedRollDeg = 0f
    private var horizonRollDeg = 0f

    private var lastTimestampNs = 0L
    private var hasData = false
    private var hasHorizon = false

    @Volatile
    private var enabled = false

    @Volatile
    private var released = false

    @Volatile
    private var activeTuning: StabilizerTuning = StabilizerTuning.SMOOTH

    /** Half-angle tangents of the active preview, pushed in by `CameraGlRenderer`. */
    @Volatile
    private var tanHalfFovX = DEFAULT_TAN_HALF_FOV

    @Volatile
    private var tanHalfFovY = DEFAULT_TAN_HALF_FOV

    /** Active tuning; `CameraGlRenderer` reads it for the crop slack. */
    val tuning: StabilizerTuning
        get() = activeTuning

    /** Switches between the SMOOTH+ and ACTION profiles; re-registers sensors if needed. */
    fun setTuning(value: StabilizerTuning) {
        if (activeTuning == value) return
        activeTuning = value
        if (enabled) registerLocked()
    }

    /**
     * Field of view of the picture the correction is applied to (tangents of the half angles). The
     * homography is FOV-scaled: the same device rotation moves a wide lens' image less in
     * normalised coordinates than a narrow one's, and the crop clamp depends on it.
     */
    fun setFieldOfView(halfFovTangentX: Float, halfFovTangentY: Float) {
        if (halfFovTangentX > 0f) tanHalfFovX = halfFovTangentX
        if (halfFovTangentY > 0f) tanHalfFovY = halfFovTangentY
    }

    val isAvailable: Boolean
        get() = activeGyroscope != null || rotationVector != null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> onGyroscope(event, uncalibrated = false)
                Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> onGyroscope(event, uncalibrated = true)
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
     * Starts the high-rate gyroscope log an `ACTION` recording hands to
     * [VideoStabilizePostProcessor] once it stops.
     *
     * [startTimestampNs] is the `SystemClock.elapsedRealtimeNanos()` reading taken when
     * `MediaRecorder.start()` returned: it anchors the clip's presentation timestamps (which the
     * muxer rebases to 0) onto the `CLOCK_MONOTONIC` time base of `SensorEvent.timestamp`.
     *
     * The sensor is registered even when the live warp is off, because `ACTION` records raw OIS
     * frames and does all the work afterwards.
     */
    fun beginRecordingLog(startTimestampNs: Long) {
        if (released || logging) return
        logging = true
        synchronized(lock) { logBuilder.begin(startTimestampNs) }
        if (!enabled) registerLocked()
    }

    /**
     * Stops logging and returns an immutable snapshot of the samples. Safe to call when no log is
     * running (returns an empty log), so every failure path can call it unconditionally.
     */
    fun endRecordingLog(): GyroLog {
        logging = false
        val log = synchronized(lock) { logBuilder.toLog() }
        // Releasing the sensor matters: ACTION logs at SENSOR_DELAY_FASTEST, which keeps the
        // sensor hub awake, and the live warp is off in that mode.
        if (!enabled) {
            runCatching { sensorManager?.unregisterListener(listener) }
                .onFailure { Log.w(TAG, "unregisterListener after log failed", it) }
        }
        return log
    }

    /**
     * (Re)registers the sensor set the active tuning needs: the gyroscope integrated at the fastest
     * rate the HAL offers, plus the rotation vector when ACTION levels the horizon or when there is
     * no gyroscope at all.
     */
    private fun registerLocked() {
        val manager = sensorManager ?: return
        runCatching { manager.unregisterListener(listener) }
        val sensors = buildList {
            activeGyroscope?.let { add(it) }
            val needHorizon = enabled && activeTuning.horizonLock > 0f
            if (rotationVector != null && (activeGyroscope == null || needHorizon)) {
                add(rotationVector)
            }
        }
        synchronized(lock) { resetLocked() }
        sensors.forEach { sensor ->
            val period = if (sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
                ROTATION_SAMPLING_US
            } else {
                SensorManager.SENSOR_DELAY_FASTEST
            }
            runCatching { manager.registerListener(listener, sensor, period, sensorHandler) }
                .onFailure { Log.w(TAG, "registerListener failed", it) }
        }
    }

    /**
     * Fills [outMatrix] with a row-major 3x3 perspective homography that counteracts the motion of
     * the frame timestamped [frameTimestampNs], and returns false when no usable sample exists yet
     * (the renderer then draws without EIS).
     *
     * [frontFacing] flips the correction into the front camera's view frame, and [mode] selects the
     * ACTION horizon lock. The raw orientation is sampled at `frameTimestampNs - readoutOffsetMs`,
     * the small exposure/readout delay between the sensor event and the pixel that reaches the GPU.
     */
    fun sampleCorrection(
        frameTimestampNs: Long,
        frontFacing: Boolean,
        mode: StabilizationMode,
        outMatrix: FloatArray
    ): Boolean {
        if (!enabled) return false
        val profile = activeTuning
        synchronized(lock) {
            if (!hasData) return false
            val readTimestamp = frameTimestampNs - (profile.readoutOffsetMs * NANOS_PER_MS).toLong()
            if (!history.sample(readTimestamp, qFrame)) return false

            // q_corr = q_smooth ⊗ q_raw*: the rotation that takes the exposed frame onto the
            // smoothed target. Applied through the lens it is the stabilising warp.
            QuaternionMath.conjugate(qFrame, qScratch)
            QuaternionMath.multiply(qSmooth, qScratch, qCorrection)

            if (mode == StabilizationMode.ACTION && profile.horizonLock > 0f && horizonRollDeg != 0f) {
                QuaternionMath.fromAxisAngle(
                    axisX = 0f,
                    axisY = 0f,
                    axisZ = 1f,
                    radians = Math.toRadians((-horizonRollDeg * profile.horizonLock).toDouble())
                        .toFloat(),
                    out = qHorizon
                )
                QuaternionMath.multiply(qHorizon, qCorrection, qCorrection)
            }
            QuaternionMath.toCameraFrame(qCorrection, frontFacing, qCorrection)

            val angle = QuaternionMath.angleRadians(qCorrection)
            if (angle < MIN_CORRECTION_RADIANS) {
                QuaternionMath.identityHomography(outMatrix)
                return true
            }
            val gate = StabilizerShaping.panGate(maxOf(panSpeed[0], panSpeed[1], panSpeed[2]), profile)
            val shaped = StabilizerShaping.deadzone(
                Math.toDegrees(angle.toDouble()).toFloat(),
                profile.deadzoneDeg
            ) * gate * profile.gain
            val limitDeg = Math.toDegrees(
                QuaternionMath.maxCorrectionRadians(
                    cropZoom = profile.cropZoom,
                    tanHalfFovX = tanHalfFovX,
                    tanHalfFovY = tanHalfFovY
                ).toDouble()
            ).toFloat()
            val target = Math.toRadians(minOf(shaped, limitDeg).toDouble()).toFloat()
            QuaternionMath.clampAngle(qCorrection, target, qCorrection)
            QuaternionMath.homography(qCorrection, tanHalfFovX, tanHalfFovY, outMatrix)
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

    private fun onGyroscope(event: SensorEvent, uncalibrated: Boolean) {
        if (released) return
        val recordOnly = !enabled
        if (recordOnly && !logging) return
        val profile = activeTuning
        val dt = sampleInterval(event.timestamp)
        val values = event.values
        val rateX: Float
        val rateY: Float
        val rateZ: Float
        if (uncalibrated) {
            // values[3..5] is the HAL's bias estimate; subtracting it removes the slow zero-rate
            // drift the calibrated sensor would already have compensated.
            rateX = values[0] - values[3]
            rateY = values[1] - values[4]
            rateZ = values[2] - values[5]
        } else {
            rateX = values[0]
            rateY = values[1]
            rateZ = values[2]
        }
        synchronized(lock) {
            if (logging) logBuilder.append(event.timestamp, rateX, rateY, rateZ)
            if (recordOnly) return
            rates[0] = rateX
            rates[1] = rateY
            rates[2] = rateZ
            QuaternionMath.integrate(qRaw, rateX, rateY, rateZ, dt, qRaw)
            history.add(event.timestamp, qRaw)
            updateSmoothing(profile, dt)
            hasData = true
        }
    }

    /**
     * Absolute attitude: the fallback orientation source on devices without a gyroscope, and the
     * horizon lock reference for ACTION. The remapped roll runs opposite to the screen-space
     * rotation, hence the minus in [sampleCorrection].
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
            smoothedRollDeg = if (hasHorizon) {
                smoothedRollDeg + (rollDeg - smoothedRollDeg) * ROTATION_FALLBACK_ALPHA
            } else {
                hasHorizon = true
                rollDeg
            }
            horizonRollDeg = smoothedRollDeg
            if (activeGyroscope == null) {
                QuaternionMath.fromRotationMatrix(rotationMatrix, qAbsolute)
                QuaternionMath.normalize(qAbsolute, qAbsolute)
                history.add(event.timestamp, qAbsolute)
                QuaternionMath.slerp(qSmooth, qAbsolute, ROTATION_FALLBACK_ALPHA, qSmooth)
                hasData = true
            }
        }
    }

    /**
     * Adaptive SLERP: the time constant of [StabilizerTuning.smoothTau] damps the high-frequency
     * residual, the intentional-pan speed opens the alpha up so the target follows a deliberate pan,
     * and a large instantaneous rate (a footstep) closes it down again so the jolt is absorbed
     * instead of copied into the frame.
     */
    private fun updateSmoothing(profile: StabilizerTuning, dt: Float) {
        val rateAlpha = 1f - exp(-dt / profile.rateTau)
        for (axis in 0..2) {
            panSpeed[axis] += (abs(rates[axis]) - panSpeed[axis]) * rateAlpha
        }
        val base = 1f - exp(-dt / profile.smoothTau)
        val panSpeedMax = maxOf(panSpeed[0], panSpeed[1], panSpeed[2])
        val intent = if (profile.panFollowSpeed > 0f) {
            (panSpeedMax / profile.panFollowSpeed).coerceIn(0f, 1f)
        } else {
            0f
        }
        val joltThreshold = profile.panFollowSpeed * JOLT_RATE_SCALE
        val peakRate = max(abs(rates[0]), max(abs(rates[1]), abs(rates[2])))
        val jolt = if (joltThreshold > 0f) {
            (peakRate / joltThreshold).coerceIn(0f, 1f)
        } else {
            0f
        }
        val alpha = (base * (1f + PAN_FOLLOW_BOOST * intent) * (1f - JOLT_DAMPING * jolt))
            .coerceIn(MIN_SLERP_ALPHA, 1f)
        QuaternionMath.slerp(qSmooth, qRaw, alpha, qSmooth)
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
        QuaternionMath.identity(qRaw)
        QuaternionMath.identity(qSmooth)
        rates.fill(0f)
        panSpeed.fill(0f)
        history.clear()
        smoothedRollDeg = 0f
        horizonRollDeg = 0f
        lastTimestampNs = 0L
        hasData = false
        hasHorizon = false
    }

    private companion object {
        const val TAG = "CamonProGyro"

        const val ROTATION_SAMPLING_US = 20_000
        const val ROTATION_FALLBACK_ALPHA = 0.08f

        const val NOMINAL_DT = 0.005f
        const val MAX_DT = 0.1

        /** Half-angle tangent of a ~65° lens; refined per frame by [setFieldOfView]. */
        const val DEFAULT_TAN_HALF_FOV = 0.637f

        const val NANOS_PER_MS = 1_000_000f

        /** A correction below this angle is not worth a warp (float noise in the quaternion). */
        const val MIN_CORRECTION_RADIANS = 1e-4f

        /** Above this multiple of the pan speed a rate counts as a jolt, not a pan. */
        const val JOLT_RATE_SCALE = 3f

        /** How much the SLERP alpha may open up while the operator pans deliberately. */
        const val PAN_FOLLOW_BOOST = 1.5f

        /** How much a jolt closes the SLERP alpha down (0.55 → 45% stronger damping). */
        const val JOLT_DAMPING = 0.55f

        const val MIN_SLERP_ALPHA = 0.01f
    }
}
