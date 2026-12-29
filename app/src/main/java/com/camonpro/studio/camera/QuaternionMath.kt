package com.camonpro.studio.camera

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Quaternion and timestamped-history math for the RockSteady-style gyro-EIS layer.
 *
 * Deliberately free of Android classes so the whole stabilisation core is unit tested on the JVM
 * ([QuaternionMathTest]). Conventions: `q = (w, x, y, z)` with the Hamilton product and column
 * vectors, so `q` rotates device coordinates by `q · v · q*`. The device frame is the Android sensor
 * frame (X right, Y up, Z out of the screen).
 *
 * Every function writes into caller-supplied `FloatArray`s and tolerates `out` aliasing an input,
 * so the frame path never allocates.
 */
internal object QuaternionMath {

    /** `out = (1, 0, 0, 0)`. */
    fun identity(out: FloatArray) {
        out[0] = 1f
        out[1] = 0f
        out[2] = 0f
        out[3] = 0f
    }

    fun copy(src: FloatArray, out: FloatArray) {
        out[0] = src[0]
        out[1] = src[1]
        out[2] = src[2]
        out[3] = src[3]
    }

    /** Unit length; a zero quaternion falls back to the identity instead of NaNs. */
    fun normalize(q: FloatArray, out: FloatArray) {
        val norm = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (norm < EPSILON) {
            identity(out)
            return
        }
        val inverse = 1f / norm
        out[0] = q[0] * inverse
        out[1] = q[1] * inverse
        out[2] = q[2] * inverse
        out[3] = q[3] * inverse
    }

    /** Hamilton product `out = a ⊗ b`; safe when [out] is [a] or [b]. */
    fun multiply(a: FloatArray, b: FloatArray, out: FloatArray) {
        val aw = a[0]
        val ax = a[1]
        val ay = a[2]
        val az = a[3]
        val bw = b[0]
        val bx = b[1]
        val by = b[2]
        val bz = b[3]
        out[0] = aw * bw - ax * bx - ay * by - az * bz
        out[1] = aw * bx + ax * bw + ay * bz - az * by
        out[2] = aw * by - ax * bz + ay * bw + az * bx
        out[3] = aw * bz + ax * by - ay * bx + az * bw
    }

    /** `out = q*`, the inverse of a unit quaternion. */
    fun conjugate(q: FloatArray, out: FloatArray) {
        out[0] = q[0]
        out[1] = -q[1]
        out[2] = -q[2]
        out[3] = -q[3]
    }

    /**
     * Exact integration of an angular rate: `out = q ⊗ exp(½·ω·dt)`.
     *
     * The rotation vector is `ω·dt`; integrating the axis-angle exactly instead of the first-order
     * `(1, ½ωdt)` keeps the orientation drift-free at 200 Hz even during a fast pan, which is what
     * lets the correction stay aligned with the frame instead of wandering off after a few seconds.
     */
    fun integrate(q: FloatArray, rateX: Float, rateY: Float, rateZ: Float, dtSeconds: Float, out: FloatArray) {
        val rx = rateX * dtSeconds
        val ry = rateY * dtSeconds
        val rz = rateZ * dtSeconds
        val angle = sqrt(rx * rx + ry * ry + rz * rz)
        if (angle < EPSILON) {
            copy(q, out)
            return
        }
        val half = angle * 0.5f
        // sin(θ/2)/θ, so the vector part stays normalised without a second divide by |ω|.
        val scale = sin(half) / angle
        val cw = cos(half)
        val cx = rx * scale
        val cy = ry * scale
        val cz = rz * scale

        val qw = q[0]
        val qx = q[1]
        val qy = q[2]
        val qz = q[3]
        out[0] = qw * cw - qx * cx - qy * cy - qz * cz
        out[1] = qw * cx + qx * cw + qy * cz - qz * cy
        out[2] = qw * cy - qx * cz + qy * cw + qz * cx
        out[3] = qw * cz + qx * cy - qy * cx + qz * cw
        normalize(out, out)
    }

    /** Spherical interpolation along the shortest arc, `out = a` at `t = 0`, `= b` at `t = 1`. */
    fun slerp(a: FloatArray, b: FloatArray, t: Float, out: FloatArray) {
        val fraction = t.coerceIn(0f, 1f)
        val aw = a[0]
        val ax = a[1]
        val ay = a[2]
        val az = a[3]
        var bw = b[0]
        var bx = b[1]
        var by = b[2]
        var bz = b[3]
        var dot = aw * bw + ax * bx + ay * by + az * bz
        // q and -q describe the same rotation; pick the hemisphere that takes the short way round.
        if (dot < 0f) {
            bw = -bw
            bx = -bx
            by = -by
            bz = -bz
            dot = -dot
        }
        if (dot > SLERP_LINEAR_THRESHOLD) {
            val wa = 1f - fraction
            val wb = fraction
            out[0] = aw * wa + bw * wb
            out[1] = ax * wa + bx * wb
            out[2] = ay * wa + by * wb
            out[3] = az * wa + bz * wb
            normalize(out, out)
            return
        }
        val theta = acos(dot.coerceIn(-1f, 1f))
        val sinTheta = sin(theta)
        if (abs(sinTheta) < EPSILON) {
            copy(a, out)
            return
        }
        val wa = sin((1f - fraction) * theta) / sinTheta
        val wb = sin(fraction * theta) / sinTheta
        out[0] = aw * wa + bw * wb
        out[1] = ax * wa + bx * wb
        out[2] = ay * wa + by * wb
        out[3] = az * wa + bz * wb
        normalize(out, out)
    }

    /** Rotation angle of `q` in `[0, π]`. */
    fun angleRadians(q: FloatArray): Float =
        2f * acos(abs(q[0]).coerceIn(0f, 1f))

    fun fromAxisAngle(axisX: Float, axisY: Float, axisZ: Float, radians: Float, out: FloatArray) {
        val length = sqrt(axisX * axisX + axisY * axisY + axisZ * axisZ)
        val half = radians * 0.5f
        if (length < EPSILON || abs(radians) < EPSILON) {
            identity(out)
            return
        }
        val scale = sin(half) / length
        out[0] = cos(half)
        out[1] = axisX * scale
        out[2] = axisY * scale
        out[3] = axisZ * scale
    }

    /**
     * Caps the rotation **angle** at [maxRadians] while keeping its axis.
     *
     * This is the single place the crop margin is enforced: whatever the gyro integration, SLERP
     * target or horizon lock produced, the correction that reaches the GPU can never rotate or pan
     * the frame further than the digital crop of `StabilizerTuning.cropZoom` can absorb.
     */
    fun clampAngle(q: FloatArray, maxRadians: Float, out: FloatArray) {
        val angle = angleRadians(q)
        if (angle <= maxRadians || angle < EPSILON) {
            copy(q, out)
            return
        }
        val half = angle * 0.5f
        val sinHalf = sin(half)
        if (sinHalf < EPSILON) {
            identity(out)
            return
        }
        val axisX = q[1] / sinHalf
        val axisY = q[2] / sinHalf
        val axisZ = q[3] / sinHalf
        fromAxisAngle(axisX, axisY, axisZ, maxRadians, out)
        normalize(out, out)
    }

    /**
     * Expresses a device-frame rotation in the active camera's image frame.
     *
     * The front module is mounted 180° turned about its optical axis relative to the back camera,
     * so its image-plane X (pitch) and Y (yaw) axes point the opposite way while the optical axis
     * (roll, Z) is unchanged: `q_front = (w, -x, -y, z)`. This is a proper rotation (det = +1), not
     * a mirror. Without it the front preview corrects in the opposite direction and amplifies the
     * shake instead of cancelling it.
     */
    fun toCameraFrame(q: FloatArray, frontFacing: Boolean, out: FloatArray) {
        if (!frontFacing) {
            copy(q, out)
            return
        }
        out[0] = q[0]
        out[1] = -q[1]
        out[2] = -q[2]
        out[3] = q[3]
    }

    /**
     * Unit quaternion of a row-major 3x3 rotation matrix (the `SensorManager` rotation matrix).
     * Used by the no-gyroscope fallback, which integrates the absolute rotation vector instead.
     */
    fun fromRotationMatrix(m: FloatArray, out: FloatArray) {
        val trace = m[0] + m[4] + m[8]
        if (trace > 0f) {
            val s = sqrt(trace + 1f) * 2f
            out[0] = 0.25f * s
            out[1] = (m[7] - m[5]) / s
            out[2] = (m[2] - m[6]) / s
            out[3] = (m[3] - m[1]) / s
        } else if (m[0] > m[4] && m[0] > m[8]) {
            val s = sqrt(1f + m[0] - m[4] - m[8]) * 2f
            out[0] = (m[7] - m[5]) / s
            out[1] = 0.25f * s
            out[2] = (m[1] + m[3]) / s
            out[3] = (m[2] + m[6]) / s
        } else if (m[4] > m[8]) {
            val s = sqrt(1f + m[4] - m[0] - m[8]) * 2f
            out[0] = (m[2] - m[6]) / s
            out[1] = (m[1] + m[3]) / s
            out[2] = 0.25f * s
            out[3] = (m[5] + m[7]) / s
        } else {
            val s = sqrt(1f + m[8] - m[0] - m[4]) * 2f
            out[0] = (m[3] - m[1]) / s
            out[1] = (m[2] + m[6]) / s
            out[2] = (m[5] + m[7]) / s
            out[3] = 0.25f * s
        }
        normalize(out, out)
    }

    /**
     * Turns a correction quaternion into the calibrated perspective warp the renderer applies to
     * the quad: `H = K · R(q) · K⁻¹` with `K = diag(1/tanHalfFovX, 1/tanHalfFovY, 1)`.
     *
     * That is the exact homography a camera rotation induces between two views (a 3D rotation seen
     * through the lens), unlike a 2D shift + roll: yaw and pitch translate *and* shear the frame by
     * the right amount for its field of view, which is what removes the perspective wobble of the
     * old pan approximation. Written row-major into `out[0..8]`, normalised so identity stays
     * identity.
     */
    fun homography(
        q: FloatArray,
        tanHalfFovX: Float,
        tanHalfFovY: Float,
        out: FloatArray
    ) {
        if (tanHalfFovX <= 0f || tanHalfFovY <= 0f) {
            identityHomography(out)
            return
        }
        val w = q[0]
        val x = q[1]
        val y = q[2]
        val z = q[3]
        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val wx = w * x
        val wy = w * y
        val wz = w * z

        val r00 = 1f - 2f * (yy + zz)
        val r01 = 2f * (xy - wz)
        val r02 = 2f * (xz + wy)
        val r10 = 2f * (xy + wz)
        val r11 = 1f - 2f * (xx + zz)
        val r12 = 2f * (yz - wx)
        val r20 = 2f * (xz - wy)
        val r21 = 2f * (yz + wx)
        val r22 = 1f - 2f * (xx + yy)

        val inverse = if (abs(r22) < EPSILON) 1f else 1f / r22
        out[0] = r00 * inverse
        out[1] = r01 * inverse
        // K = diag(1/tanX, 1/tanY, 1): a yaw moves a narrow lens' image further in NDC than a wide
        // lens' one, so the translation divides by the half-angle tangent and the third row
        // multiplies by it.
        out[2] = r02 / tanHalfFovX * inverse
        out[3] = r10 * inverse
        out[4] = r11 * inverse
        out[5] = r12 / tanHalfFovY * inverse
        out[6] = r20 * tanHalfFovX * inverse
        out[7] = r21 * tanHalfFovY * inverse
        out[8] = 1f
    }

    fun identityHomography(out: FloatArray) {
        out[0] = 1f
        out[1] = 0f
        out[2] = 0f
        out[3] = 0f
        out[4] = 1f
        out[5] = 0f
        out[6] = 0f
        out[7] = 0f
        out[8] = 1f
    }

    /**
     * Largest correction angle the digital crop can hide.
     *
     * The crop scales the quad by [cropZoom], so the frame may move by `cropZoom - 1` in NDC before
     * an edge shows. A yaw of θ translates by `tan θ / tan(halfFov)` and tilts the opposite edge by
     * the perspective term `tan θ · tan(halfFov)`, so the exact bound is
     * `tan θ ≤ (cropZoom - 1) / (1/tan + cropZoom · tan)`. The tighter axis wins. 12% crop →
     * ~2.1° in portrait, 26% → ~4.6°: strict, but the invariant is a mathematically black-edge-free
     * frame rather than an empirical margin.
     */
    fun maxCorrectionRadians(cropZoom: Float, tanHalfFovX: Float, tanHalfFovY: Float): Float {
        val tightest = minOf(tanHalfFovX, tanHalfFovY)
        if (cropZoom <= 1f || tightest <= 0f) return 0f
        return atan((cropZoom - 1f) / (1f / tightest + cropZoom * tightest))
    }

    private const val EPSILON = 1e-7f
    private const val SLERP_LINEAR_THRESHOLD = 0.9995f
}

/**
 * Fixed-capacity history of orientation quaternions indexed by the sensor clock.
 *
 * `SensorEvent.timestamp` and `SurfaceTexture.timestamp` share the `CLOCK_MONOTONIC` domain, so a
 * frame can be stabilised against the *orientation the sensor had when that frame was exposed*
 * instead of whatever the ring buffer holds at draw time. That is what closes the 30–50 ms phase
 * lag of the draw-time read.
 *
 * Not thread-safe by itself: [GyroStabilizer] guards every call with its own lock (the sensor
 * callback writes, the GL thread reads).
 */
internal class QuaternionHistory(private val capacity: Int = DEFAULT_CAPACITY) {

    init {
        require(capacity >= 2) { "QuaternionHistory needs at least two slots" }
    }

    private val timestamps = LongArray(capacity)
    private val quaternions = FloatArray(capacity * QUATERNION_SIZE)
    private val scratchA = FloatArray(QUATERNION_SIZE)
    private val scratchB = FloatArray(QUATERNION_SIZE)

    /** Index the next sample is written to; the newest sample is one slot before it. */
    private var head = 0
    private var count = 0
    private var lastTimestampNs = Long.MIN_VALUE

    val size: Int
        get() = count

    fun clear() {
        head = 0
        count = 0
        lastTimestampNs = Long.MIN_VALUE
    }

    /**
     * Appends [q] at [timestampNs]. Samples that are not strictly newer are dropped: the sensor
     * clock is monotonic and an out-of-order sample would make the interpolation bracket invalid.
     */
    fun add(timestampNs: Long, q: FloatArray) {
        if (timestampNs <= lastTimestampNs) return
        lastTimestampNs = timestampNs
        timestamps[head] = timestampNs
        val base = head * QUATERNION_SIZE
        quaternions[base] = q[0]
        quaternions[base + 1] = q[1]
        quaternions[base + 2] = q[2]
        quaternions[base + 3] = q[3]
        head = (head + 1) % capacity
        if (count < capacity) count++
    }

    fun latest(out: FloatArray): Boolean {
        if (count == 0) return false
        read((head - 1 + capacity) % capacity, out)
        return true
    }

    /**
     * Interpolates the orientation at [timestampNs] (SLERP between the two bracketing samples) and
     * writes it to [out]. Clamps to the oldest/newest sample when the stamp lies outside the
     * history, so a frame is never left un-stabilised by a clock hiccup.
     */
    fun sample(timestampNs: Long, out: FloatArray): Boolean {
        if (count == 0) return false
        val newest = (head - 1 + capacity) % capacity
        if (timestampNs >= timestamps[newest]) {
            read(newest, out)
            return true
        }
        val oldest = (head - count + capacity) % capacity
        if (timestampNs <= timestamps[oldest]) {
            read(oldest, out)
            return true
        }
        var newer = newest
        var remaining = count - 1
        while (remaining > 0) {
            val older = (newer - 1 + capacity) % capacity
            if (timestamps[older] <= timestampNs) {
                val t0 = timestamps[older]
                val t1 = timestamps[newer]
                val span = (t1 - t0).toFloat()
                val fraction = if (span <= 0f) 1f else (timestampNs - t0) / span
                read(older, scratchA)
                read(newer, scratchB)
                QuaternionMath.slerp(scratchA, scratchB, fraction, out)
                return true
            }
            newer = older
            remaining--
        }
        read(oldest, out)
        return true
    }

    private fun read(index: Int, out: FloatArray) {
        val base = index * QUATERNION_SIZE
        out[0] = quaternions[base]
        out[1] = quaternions[base + 1]
        out[2] = quaternions[base + 2]
        out[3] = quaternions[base + 3]
    }

    companion object {
        /** 1.28 s of 200 Hz samples: enough to bracket a frame even with a long sensor backlog. */
        const val DEFAULT_CAPACITY = 256
        private const val QUATERNION_SIZE = 4
    }
}

