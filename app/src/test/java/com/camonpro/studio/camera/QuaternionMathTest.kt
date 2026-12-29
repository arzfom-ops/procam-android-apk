package com.camonpro.studio.camera

import com.camonpro.studio.gl.PreviewGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Locks the RockSteady core: quaternion integration, SLERP smoothing, timestamp interpolation of
 * the orientation history, the front/back axis mapping and the crop-margin clamp that keeps black
 * edges out of the frame.
 */
class QuaternionMathTest {

    @Test
    fun `integration accumulates the exact rotation angle`() {
        val q = floatArrayOf(1f, 0f, 0f, 0f)
        val step = floatArrayOf(0f, 0f, PI.toFloat() / 2f, 0f) // 90°/s about Z
        repeat(200) {
            QuaternionMath.integrate(q, step[0], step[1], step[2], 0.005f, q)
        }
        assertEquals("unit length", 1f, norm(q), 1e-4f)
        assertEquals("90 degrees", PI.toFloat() / 2f, QuaternionMath.angleRadians(q), 1e-4f)
        // Rotation about Z only, so the axis stays on Z.
        assertTrue(abs(q[1]) < 1e-4f && abs(q[2]) < 1e-4f)
        assertTrue(abs(q[3]) > 0.7f)
    }

    @Test
    fun `integration of opposing rates cancels out`() {
        val q = floatArrayOf(1f, 0f, 0f, 0f)
        val forward = floatArrayOf(0.8f, -0.4f, 0.2f)
        val backward = floatArrayOf(-0.8f, 0.4f, -0.2f)
        repeat(100) {
            QuaternionMath.integrate(q, forward[0], forward[1], forward[2], 0.005f, q)
            QuaternionMath.integrate(q, backward[0], backward[1], backward[2], 0.005f, q)
        }
        assertEquals(0f, QuaternionMath.angleRadians(q), 1e-3f)
    }

    @Test
    fun `q times its conjugate is the identity`() {
        val q = quaternion(0.3f, -0.5f, 0.8f, 1.1f)
        val conjugate = FloatArray(4)
        val product = FloatArray(4)
        QuaternionMath.conjugate(q, conjugate)
        QuaternionMath.multiply(q, conjugate, product)
        assertEquals(1f, product[0], 1e-5f)
        assertEquals(0f, QuaternionMath.angleRadians(product), 1e-4f)
    }

    @Test
    fun `slerp follows the short arc and hits the midpoint`() {
        val a = floatArrayOf(1f, 0f, 0f, 0f)
        val b = quaternion(0f, 0f, 1f, PI.toFloat() / 2f)
        val mid = FloatArray(4)
        QuaternionMath.slerp(a, b, 0.5f, mid)
        assertEquals(PI.toFloat() / 4f, QuaternionMath.angleRadians(mid), 1e-4f)

        // -q describes the same rotation: SLERP must still take the 45° shortcut, not the 315° one.
        val negated = floatArrayOf(-b[0], -b[1], -b[2], -b[3])
        QuaternionMath.slerp(a, negated, 0.5f, mid)
        assertEquals(PI.toFloat() / 4f, QuaternionMath.angleRadians(mid), 1e-4f)

        QuaternionMath.slerp(a, b, 0f, mid)
        assertEquals(0f, QuaternionMath.angleRadians(mid), 1e-5f)
        QuaternionMath.slerp(a, b, 1f, mid)
        assertEquals(PI.toFloat() / 2f, QuaternionMath.angleRadians(mid), 1e-4f)
    }

    @Test
    fun `history interpolates between the bracketing samples`() {
        val history = QuaternionHistory(capacity = 4)
        val start = floatArrayOf(1f, 0f, 0f, 0f)
        val quarter =
            quaternion(0f, 0f, 1f, PI.toFloat() / 2f)
        history.add(1_000_000_000L, start)
        history.add(1_010_000_000L, quarter)
        assertEquals(2, history.size)

        val out = FloatArray(4)
        assertTrue(history.sample(1_005_000_000L, out))
        assertEquals("half-way", PI.toFloat() / 4f, QuaternionMath.angleRadians(out), 1e-4f)

        // Outside the history the sample clamps to the oldest/newest orientation.
        assertTrue(history.sample(999_000_000L, out))
        assertEquals(0f, QuaternionMath.angleRadians(out), 1e-5f)
        assertTrue(history.sample(2_000_000_000L, out))
        assertEquals(PI.toFloat() / 2f, QuaternionMath.angleRadians(out), 1e-4f)
    }

    @Test
    fun `history drops out-of-order samples and keeps the newest`() {
        val history = QuaternionHistory(capacity = 3)
        val identity = floatArrayOf(1f, 0f, 0f, 0f)
        val rotated =
            quaternion(0f, 0f, 1f, 0.5f)
        history.add(10L, identity)
        history.add(20L, rotated)
        history.add(15L, identity) // stale stamp: the sensor clock is monotonic
        assertEquals(2, history.size)

        val out = FloatArray(4)
        assertTrue(history.latest(out))
        assertEquals(0.5f, QuaternionMath.angleRadians(out), 1e-4f)
    }

    @Test
    fun `clampAngle keeps the axis and caps the angle`() {
        val q = quaternion(1f, 1f, 1f, PI.toFloat() / 6f)
        val clamped = FloatArray(4)
        val limit = Math.toRadians(2.5).toFloat()
        QuaternionMath.clampAngle(q, limit, clamped)
        assertEquals(limit, QuaternionMath.angleRadians(clamped), 1e-5f)
        assertEquals(
            "axis direction preserved",
            q[1] / q[2],
            clamped[1] / clamped[2],
            1e-3f
        )

        // A correction already inside the limit is passed through untouched.
        val small = quaternion(0f, 1f, 0f, 0.01f)
        QuaternionMath.clampAngle(small, limit, clamped)
        assertEquals(0.01f, QuaternionMath.angleRadians(clamped), 1e-5f)
    }

    @Test
    fun `crop margin grows with the crop and never exceeds it`() {
        // Portrait framing: the short side is the tightest axis.
        val tanX = 0.637f * 9f / 16f
        val tanY = 0.637f
        val smooth = QuaternionMath.maxCorrectionRadians(1.12f, tanX, tanY)
        val action = QuaternionMath.maxCorrectionRadians(1.26f, tanX, tanY)
        assertTrue(action > smooth)
        assertTrue(smooth > 0f)
        assertEquals(0f, QuaternionMath.maxCorrectionRadians(1f, tanX, tanY), 1e-6f)

        // tan(theta) must stay inside the slack on the tightest axis, including the perspective
        // term of the homography, i.e. no black edge.
        assertTrue(tan(smooth) <= (1.12f - 1f) / (1f / tanX + 1.12f * tanX) + 1e-5f)
        assertTrue(tan(action) <= (1.26f - 1f) / (1f / tanX + 1.26f * tanX) + 1e-5f)
    }

    @Test
    fun `a clamped correction still covers the cropped frame`() {
        // 10° of yaw is far more than the 12% crop can hide; the clamp must bring it back.
        val yaw = quaternion(1f, 1f, 1f,
            Math.toRadians(10.0).toFloat())
        val tanX = 0.637f * 9f / 16f
        val tanY = 0.637f
        val limit = QuaternionMath.maxCorrectionRadians(1.12f, tanX, tanY)
        val clamped = FloatArray(4)
        QuaternionMath.clampAngle(yaw, limit, clamped)

        val warp = FloatArray(9)
        QuaternionMath.homography(clamped, tanX, tanY, warp)
        val mvp = FloatArray(16)
        PreviewGeometry.buildMvp(mvp, 1f, 1f, 0, 0f, 0f, 0f, 1.12f, eisHomography = warp)
        assertTrue("clamped warp must cover the viewport", coversViewport(mvp))

        // Unclamped, the same warp would leave a black edge on the 12% crop.
        QuaternionMath.homography(yaw, tanX, tanY, warp)
        PreviewGeometry.buildMvp(mvp, 1f, 1f, 0, 0f, 0f, 0f, 1.12f, eisHomography = warp)
        assertFalse("unclamped 10° yaw must leave the frame", coversViewport(mvp))
    }

    @Test
    fun `front camera flips the correction into its own view frame`() {
        val q = quaternion(0.2f, 0.4f, -0.8f, 0.7f)
        val back = FloatArray(4)
        val front = FloatArray(4)
        QuaternionMath.toCameraFrame(q, frontFacing = false, out = back)
        QuaternionMath.toCameraFrame(q, frontFacing = true, out = front)

        assertEquals(q[0], back[0], 1e-6f)
        assertEquals(q[1], back[1], 1e-6f)
        assertEquals(-q[1], front[1], 1e-6f)
        assertEquals(-q[2], front[2], 1e-6f)
        assertEquals(q[3], front[3], 1e-6f)

        // The same physical motion now pans the front image the other way.
        val warpBack = FloatArray(9)
        val warpFront = FloatArray(9)
        QuaternionMath.homography(back, 0.637f, 0.358f, warpBack)
        QuaternionMath.homography(front, 0.637f, 0.358f, warpFront)
        assertNotEquals(warpBack[2], warpFront[2], 1e-5f)
    }

    @Test
    fun `homography maps the identity to the identity`() {
        val warp = FloatArray(9)
        QuaternionMath.homography(floatArrayOf(1f, 0f, 0f, 0f), 0.637f, 0.358f, warp)
        assertEquals(1f, warp[0], 1e-6f)
        assertEquals(0f, warp[2], 1e-6f)
        assertEquals(1f, warp[4], 1e-6f)
        assertEquals(0f, warp[5], 1e-6f)
        assertEquals(0f, warp[6], 1e-6f)
        assertEquals(1f, warp[8], 1e-6f)
    }

    @Test
    fun `homography turns a yaw into a field-of-view scaled pan`() {
        val small = quaternion(0f, 1f, 0f, 0.02f)
        val wide = FloatArray(9)
        val narrow = FloatArray(9)
        QuaternionMath.homography(small, 0.9f, 0.5f, wide)
        QuaternionMath.homography(small, 0.4f, 0.5f, narrow)

        assertNotEquals(0f, wide[2], 1e-6f)
        // A narrower lens moves the image further in normalised coordinates for the same angle.
        assertTrue(abs(narrow[2]) > abs(wide[2]))
        // Pure yaw has no vertical translation.
        assertEquals(0f, wide[5], 1e-6f)
    }

    @Test
    fun `rotation matrix converts back to the same quaternion`() {
        // 90° about Z, row-major.
        val matrix = floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        val q = FloatArray(4)
        QuaternionMath.fromRotationMatrix(matrix, q)
        assertEquals(1f, norm(q), 1e-5f)
        assertEquals(PI.toFloat() / 2f, QuaternionMath.angleRadians(q), 1e-4f)
        assertEquals(sqrt(0.5f), abs(q[3]), 1e-4f)
        assertTrue(abs(q[1]) < 1e-4f && abs(q[2]) < 1e-4f)
    }

    private fun quaternion(axisX: Float, axisY: Float, axisZ: Float, radians: Float): FloatArray {
        val out = FloatArray(4)
        QuaternionMath.fromAxisAngle(axisX, axisY, axisZ, radians, out)
        return out
    }

    private fun norm(q: FloatArray): Float =
        sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])

    /** Every corner of the cropped quad must still land outside NDC [-1, 1]. */
    private fun coversViewport(mvp: FloatArray): Boolean {
        val point = FloatArray(2)
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (x in floatArrayOf(-1f, 1f)) {
            for (y in floatArrayOf(-1f, 1f)) {
                PreviewGeometry.transformProjective(mvp, x, y, point)
                minX = minOf(minX, point[0])
                maxX = maxOf(maxX, point[0])
                minY = minOf(minY, point[1])
                maxY = maxOf(maxY, point[1])
            }
        }
        return minX <= -1f + COVER_EPS && maxX >= 1f - COVER_EPS &&
            minY <= -1f + COVER_EPS && maxY >= 1f - COVER_EPS
    }

    private companion object {
        const val COVER_EPS = 1e-3f
    }
}
