package com.camonpro.studio.camera

import kotlin.math.exp
import kotlin.math.min
import kotlin.math.tan

/**
 * Gyroscope samples captured during one `ACTION` recording.
 *
 * The time base is `CLOCK_MONOTONIC` nanoseconds, exactly what `SensorEvent.timestamp` and
 * `SurfaceTexture.timestamp` use, and [startTimestampNs] is the clock reading taken when
 * `MediaRecorder.start()` was called — the anchor that maps the clip's presentation timestamps onto
 * the gyro samples.
 *
 * Instances are immutable snapshots: [GyroStabilizer] copies its live buffer into one when the
 * recording stops, so the post-processor can run on a background thread while the camera records
 * the next clip.
 */
class GyroLog(
    val startTimestampNs: Long,
    val timestampsNs: LongArray,
    val rates: FloatArray,
    val size: Int
) {

    init {
        require(size >= 0) { "size must not be negative" }
        require(timestampsNs.size >= size) { "timestamp buffer is too small for $size samples" }
        require(rates.size >= size * AXES) { "rate buffer is too small for $size samples" }
    }

    val isEmpty: Boolean
        get() = size == 0

    fun timestampAt(index: Int): Long = timestampsNs[index]

    /** Angular rate (rad/s) of [index] around [axis] (0 = x, 1 = y, 2 = z). */
    fun rateAt(index: Int, axis: Int): Float = rates[index * AXES + axis]

    companion object {
        const val AXES = 3

        val EMPTY = GyroLog(0L, LongArray(0), FloatArray(0), 0)
    }
}

/**
 * Growable gyro buffer the sensor thread appends to. Never grows past [MAX_SAMPLES] (~16 minutes at
 * the 200 Hz the CM7 delivers), so a forgotten recording cannot exhaust the 2 GB of RAM.
 */
internal class GyroLogBuilder {

    private var timestamps = LongArray(INITIAL_CAPACITY)
    private var rates = FloatArray(INITIAL_CAPACITY * GyroLog.AXES)
    private var size = 0
    private var startTimestampNs = 0L

    val sampleCount: Int
        get() = size

    fun begin(startNs: Long) {
        startTimestampNs = startNs
        size = 0
    }

    fun append(timestampNs: Long, rateX: Float, rateY: Float, rateZ: Float) {
        if (size >= MAX_SAMPLES) return
        if (size > 0 && timestampNs <= timestamps[size - 1]) return
        ensureCapacity(size + 1)
        timestamps[size] = timestampNs
        val base = size * GyroLog.AXES
        rates[base] = rateX
        rates[base + 1] = rateY
        rates[base + 2] = rateZ
        size++
    }

    /** Immutable copy of what was captured so far; the builder can keep going for the next clip. */
    fun toLog(): GyroLog = GyroLog(
        startTimestampNs = startTimestampNs,
        timestampsNs = timestamps.copyOf(size),
        rates = rates.copyOf(size * GyroLog.AXES),
        size = size
    )

    private fun ensureCapacity(required: Int) {
        if (required <= timestamps.size) return
        var capacity = timestamps.size
        while (capacity < required) capacity *= 2
        timestamps = timestamps.copyOf(capacity)
        rates = rates.copyOf(capacity * GyroLog.AXES)
    }

    private companion object {
        const val INITIAL_CAPACITY = 1024
        const val MAX_SAMPLES = 200_000
    }
}

/**
 * Turns the gyro log of a finished `ACTION` recording into a per-frame perspective warp, with the
 * whole clip available at once instead of one frame at a time.
 *
 * The pipeline is the offline counterpart of [GyroStabilizer]:
 *
 * 1. every sample is integrated into a unit quaternion ([integrateTrajectory]), so the clip becomes
 *    a 3D orientation trajectory rather than a stream of angular rates;
 * 2. that trajectory is smoothed **forward and backward** ([smoothZeroPhase]) — the same trick a
 *    video editor calls a zero-phase filter. A single causal pass always lags the motion (that lag
 *    *is* the rubber-banding of a live stabiliser); running the same low-pass again in reverse
 *    cancels the phase shift, so a footstep is absorbed without the picture being dragged behind the
 *    operator's hand and an intentional pan is followed with no lag at all;
 * 3. the per-frame correction `q_smooth ⊗ q_raw*` is clamped to a crop that is sized from the
 *    clip's own worst jolt ([adaptiveCropZoom]), so no black edge can ever appear while the crop
 *    stays as small as that clip allows.
 *
 * Deliberately free of Android classes so the whole thing is unit tested on the JVM
 * (`GyroPostProcessorTest`).
 */
class GyroPostProcessor(
    log: GyroLog,
    private val tanHalfFovX: Float,
    private val tanHalfFovY: Float,
    private val frontFacing: Boolean = false,
    smoothingSigmaNs: Long = DEFAULT_SMOOTHING_SIGMA_NS
) {

    private val size = log.size
    private val timestamps = log.timestampsNs

    /** Raw integrated orientation per sample, `(w, x, y, z)` at `index * 4`. */
    private val raw = FloatArray(size * QUATERNION_SIZE)

    /** Zero-phase smoothed orientation per sample, same layout. */
    private val smoothed = FloatArray(size * QUATERNION_SIZE)

    private val qRaw = FloatArray(QUATERNION_SIZE)
    private val qSmooth = FloatArray(QUATERNION_SIZE)
    private val qCorrection = FloatArray(QUATERNION_SIZE)
    private val qScratch = FloatArray(QUATERNION_SIZE)
    private val qLower = FloatArray(QUATERNION_SIZE)
    private val qUpper = FloatArray(QUATERNION_SIZE)

    /** Worst correction this clip needs, in radians (before the crop clamp). */
    val peakCorrectionRadians: Float

    /** Digital crop sized to [peakCorrectionRadians], inside `[MIN_CROP_ZOOM, MAX_CROP_ZOOM]`. */
    val cropZoom: Float

    /** Largest rotation [cropZoom] can hide; every per-frame correction is clamped to it. */
    val maxCorrectionRadians: Float

    init {
        if (size > 0) {
            integrateTrajectory(log, raw)
            smoothZeroPhase(timestamps, raw, size, smoothingSigmaNs, smoothed)
            peakCorrectionRadians = peakCorrection()
        } else {
            peakCorrectionRadians = 0f
        }
        cropZoom = adaptiveCropZoom(peakCorrectionRadians, tanHalfFovX, tanHalfFovY)
        maxCorrectionRadians =
            QuaternionMath.maxCorrectionRadians(cropZoom, tanHalfFovX, tanHalfFovY)
    }

    val sampleCount: Int
        get() = size

    /**
     * Writes the row-major 3x3 warp for the frame exposed at [timestampNs] into [outMatrix].
     *
     * Returns false (and leaves an identity warp) when the clip has no usable gyro data, which lets
     * the renderer keep encoding the raw frames instead of failing the whole clip.
     */
    fun warpAt(timestampNs: Long, outMatrix: FloatArray): Boolean {
        if (size == 0) {
            QuaternionMath.identityHomography(outMatrix)
            return false
        }
        if (!sampleQuaternion(raw, timestampNs, qRaw) ||
            !sampleQuaternion(smoothed, timestampNs, qSmooth)
        ) {
            QuaternionMath.identityHomography(outMatrix)
            return false
        }
        // q_corr = q_smooth ⊗ q_raw*: the rotation that takes the exposed frame onto the smoothed
        // trajectory. Same definition the live stabiliser uses, only with a target that already
        // knows the future.
        QuaternionMath.conjugate(qRaw, qScratch)
        QuaternionMath.multiply(qSmooth, qScratch, qCorrection)
        QuaternionMath.toCameraFrame(qCorrection, frontFacing, qCorrection)
        QuaternionMath.clampAngle(qCorrection, maxCorrectionRadians, qCorrection)
        QuaternionMath.homography(qCorrection, tanHalfFovX, tanHalfFovY, outMatrix)
        return true
    }

    /**
     * Correction quaternion [warpAt] applies at [timestampNs], crop clamp included. Used by the
     * tests to assert the black-border invariant without going through a homography.
     */
    fun correctionAt(timestampNs: Long, out: FloatArray): Boolean {
        if (size == 0) return false
        if (!sampleQuaternion(raw, timestampNs, qRaw) ||
            !sampleQuaternion(smoothed, timestampNs, qSmooth)
        ) {
            return false
        }
        QuaternionMath.conjugate(qRaw, qScratch)
        QuaternionMath.multiply(qSmooth, qScratch, out)
        QuaternionMath.toCameraFrame(out, frontFacing, out)
        QuaternionMath.clampAngle(out, maxCorrectionRadians, out)
        return true
    }

    private fun peakCorrection(): Float {
        var peak = 0f
        val correction = FloatArray(QUATERNION_SIZE)
        for (index in 0 until size) {
            readQuaternion(smoothed, index, qSmooth)
            readQuaternion(raw, index, qRaw)
            QuaternionMath.conjugate(qRaw, qScratch)
            QuaternionMath.multiply(qSmooth, qScratch, correction)
            QuaternionMath.toCameraFrame(correction, frontFacing, correction)
            val angle = QuaternionMath.angleRadians(correction)
            if (angle > peak) peak = angle
        }
        return peak
    }

    /**
     * Interpolates the trajectory at [timestampNs]. Samples outside the log clamp to the first/last
     * one, so a clip whose first frame precedes the first gyro sample is still stabilised.
     */
    private fun sampleQuaternion(source: FloatArray, timestampNs: Long, out: FloatArray): Boolean {
        if (size == 0) return false
        if (timestampNs <= timestamps[0]) {
            readQuaternion(source, 0, out)
            return true
        }
        if (timestampNs >= timestamps[size - 1]) {
            readQuaternion(source, size - 1, out)
            return true
        }
        var low = 0
        var high = size - 1
        while (high - low > 1) {
            val mid = (low + high) ushr 1
            if (timestamps[mid] <= timestampNs) low = mid else high = mid
        }
        val span = (timestamps[high] - timestamps[low]).toFloat()
        val fraction = if (span <= 0f) 1f else (timestampNs - timestamps[low]) / span
        readQuaternion(source, low, qLower)
        readQuaternion(source, high, qUpper)
        QuaternionMath.slerp(qLower, qUpper, fraction, out)
        return true
    }

    companion object {
        private const val QUATERNION_SIZE = 4

        /** 180 ms is long enough to swallow a footstep, short enough to keep a pan responsive. */
        const val DEFAULT_SMOOTHING_SIGMA_NS = 180_000_000L

        /** Smallest crop the offline pass uses: 15 % is invisible in practice. */
        const val MIN_CROP_ZOOM = 1.15f

        /** Hard cap on the crop, i.e. 26 % — the same slack the live ACTION profile allows. */
        const val MAX_CROP_ZOOM = 1.26f

        /** Longest gap two samples may be integrated across; a stalled sensor must not integrate. */
        private const val MAX_DT_SECONDS = 0.1f

        /**
         * Integrates the angular rates of [log] into a quaternion trajectory.
         *
         * The rate of sample `i - 1` is held over the interval `i - 1 → i` (zero-order hold), which
         * is what the sensor actually measured; integrating with the *next* rate would pre-rotate
         * the frame by one sample interval and shift the whole correction by ~5 ms.
         */
        fun integrateTrajectory(log: GyroLog, out: FloatArray) {
            if (log.size == 0) return
            val q = FloatArray(QUATERNION_SIZE).also { QuaternionMath.identity(it) }
            var previous = 0L
            for (index in 0 until log.size) {
                val timestamp = log.timestampAt(index)
                if (index > 0) {
                    val dt = ((timestamp - previous) / NANOS_PER_SECOND).toFloat()
                        .coerceIn(0f, MAX_DT_SECONDS)
                    QuaternionMath.integrate(
                        q,
                        log.rateAt(index - 1, 0),
                        log.rateAt(index - 1, 1),
                        log.rateAt(index - 1, 2),
                        dt,
                        q
                    )
                }
                previous = timestamp
                writeQuaternion(out, index, q)
            }
        }

        /**
         * Zero-phase (forward-and-backward) SLERP smoothing of a quaternion trajectory.
         *
         * The forward pass is a first-order SLERP low-pass with time constant [sigmaNs]; the
         * backward pass runs the same filter over the forward result. Cascading a filter with its
         * own time reversal cancels the phase shift completely (the offline equivalent of
         * `filtfilt`), which is exactly what removes the lag a live stabiliser cannot avoid: the
         * smoothed trajectory passes through the middle of a shake instead of trailing behind it,
         * so a deliberate pan is followed with no rubber-banding.
         *
         * Both ends of the trajectory are padded with their own endpoint for `3·sigma`, because a
         * zero-phase filter has no data beyond the clip: without the padding it pulls the first and
         * last half second towards the average orientation of the whole clip, which on a slow pan is
         * a ~9° drift exactly where the operator starts moving.
         */
        fun smoothZeroPhase(
            timestamps: LongArray,
            quaternions: FloatArray,
            size: Int,
            sigmaNs: Long,
            out: FloatArray
        ) {
            if (size <= 0) return
            val sigma = sigmaNs.coerceAtLeast(1L) / NANOS_PER_SECOND
            val nominalDt = if (size > 1) {
                ((timestamps[size - 1] - timestamps[0]) / (size - 1)) / NANOS_PER_SECOND
            } else {
                0.0
            }
            val padCount = if (nominalDt > 0.0) {
                min(size, (EDGE_PADDING_SIGMAS * sigma / nominalDt).toInt())
            } else {
                0
            }
            val total = size + 2 * padCount
            val padded = FloatArray(total * QUATERNION_SIZE)
            val scratch = FloatArray(QUATERNION_SIZE)
            for (index in 0 until total) {
                val source = when {
                    index < padCount -> 0
                    index >= padCount + size -> size - 1
                    else -> index - padCount
                }
                readQuaternion(quaternions, source, scratch)
                writeQuaternion(padded, index, scratch)
            }

            val forward = FloatArray(total * QUATERNION_SIZE)
            val current = FloatArray(QUATERNION_SIZE)
            val target = FloatArray(QUATERNION_SIZE)
            val step = FloatArray(QUATERNION_SIZE)

            readQuaternion(padded, 0, current)
            writeQuaternion(forward, 0, current)
            for (index in 1 until total) {
                val alpha = alphaFor(sampleInterval(timestamps, padCount, size, index), sigma)
                readQuaternion(padded, index, target)
                QuaternionMath.slerp(current, target, alpha, step)
                copyQuaternion(step, current)
                writeQuaternion(forward, index, current)
            }

            val backward = FloatArray(total * QUATERNION_SIZE)
            readQuaternion(forward, total - 1, current)
            writeQuaternion(backward, total - 1, current)
            for (index in total - 2 downTo 0) {
                val alpha = alphaFor(sampleInterval(timestamps, padCount, size, index), sigma)
                readQuaternion(forward, index, target)
                QuaternionMath.slerp(current, target, alpha, step)
                copyQuaternion(step, current)
                writeQuaternion(backward, index, current)
            }
            for (index in 0 until size) {
                readQuaternion(backward, index + padCount, scratch)
                writeQuaternion(out, index, scratch)
            }
        }

        /** Sample interval of [index] in the padded timeline, clamped to the documented maximum. */
        private fun sampleInterval(
            timestamps: LongArray,
            padCount: Int,
            size: Int,
            index: Int
        ): Float {
            val current = paddedTimestamp(timestamps, padCount, size, index)
            val previous = paddedTimestamp(timestamps, padCount, size, index - 1)
            return ((current - previous) / NANOS_PER_SECOND).toFloat()
                .coerceIn(0f, MAX_DT_SECONDS)
        }

        /** Endpoint timestamps are extrapolated with the clip's own first/last interval. */
        private fun paddedTimestamp(
            timestamps: LongArray,
            padCount: Int,
            size: Int,
            index: Int
        ): Long {
            val last = size - 1
            val step = if (size > 1) timestamps[last] - timestamps[last - 1] else 0L
            return when {
                index < padCount -> timestamps[0] - (padCount - index) * step
                index >= padCount + size -> timestamps[last] + (index - padCount - last) * step
                else -> timestamps[index - padCount]
            }
        }

        private fun copyQuaternion(source: FloatArray, target: FloatArray) {
            target[0] = source[0]
            target[1] = source[1]
            target[2] = source[2]
            target[3] = source[3]
        }

        /**
         * Crop the clip needs to hide a [peakCorrectionRadians] jolt: the exact inverse of
         * [QuaternionMath.maxCorrectionRadians], clamped to `[MIN_CROP_ZOOM, MAX_CROP_ZOOM]`.
         *
         * Sizing the crop per clip instead of per frame is deliberate: a crop that changes frame by
         * frame pumps the picture, which reads as breathing. The clip's own peak decides once.
         */
        fun adaptiveCropZoom(
            peakCorrectionRadians: Float,
            tanHalfFovX: Float,
            tanHalfFovY: Float
        ): Float {
            val tightest = min(tanHalfFovX, tanHalfFovY)
            if (peakCorrectionRadians <= 0f || tightest <= 0f) return MIN_CROP_ZOOM
            val a = tan(min(peakCorrectionRadians, MAX_ANGLE_RADIANS))
            if (a * tightest >= 1f) return MAX_CROP_ZOOM
            // tan θ = (z - 1) / (1 / tan + z · tan) solved for z.
            val required = (a / tightest + 1f) / (1f - a * tightest)
            return required.coerceIn(MIN_CROP_ZOOM, MAX_CROP_ZOOM)
        }

        private const val NANOS_PER_SECOND = 1_000_000_000.0

        /** A correction this large cannot be hidden by any sane crop; cap before the tangent. */
        private const val MAX_ANGLE_RADIANS = 0.35f

        /** Endpoint replication length, in smoothing time constants, on each side of the clip. */
        private const val EDGE_PADDING_SIGMAS = 3.0

        private fun alphaFor(dtSeconds: Float, sigmaSeconds: Double): Float {
            if (dtSeconds <= 0f) return 0f
            return (1.0 - exp(-dtSeconds / sigmaSeconds)).toFloat().coerceIn(0f, 1f)
        }

        private fun readQuaternion(source: FloatArray, index: Int, out: FloatArray) {
            val base = index * QUATERNION_SIZE
            out[0] = source[base]
            out[1] = source[base + 1]
            out[2] = source[base + 2]
            out[3] = source[base + 3]
        }

        private fun writeQuaternion(target: FloatArray, index: Int, q: FloatArray) {
            val base = index * QUATERNION_SIZE
            target[base] = q[0]
            target[base + 1] = q[1]
            target[base + 2] = q[2]
            target[base + 3] = q[3]
        }
    }
}
