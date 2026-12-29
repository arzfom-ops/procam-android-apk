package com.camonpro.studio.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Locks the offline `ACTION` stabiliser: the gyro log has to integrate into a trajectory, the
 * forward-and-backward pass has to remove the jitter *without* the phase lag a causal filter leaves
 * behind, and the adaptive crop has to stay inside the 15–26 % band while clamping every frame.
 */
class GyroPostProcessorTest {

    @Test
    fun `trajectory integrates the angular rate`() {
        // 1 rad/s about Z for one second: the integrated angle is 0.995 rad (the last sample's rate
        // is not integrated because there is no interval after it).
        val log = gyroLog(samples = 200) { 1f }
        val trajectory = FloatArray(log.size * 4)
        GyroPostProcessor.integrateTrajectory(log, trajectory)

        val first = quaternionAt(trajectory, 0)
        val last = quaternionAt(trajectory, log.size - 1)
        assertEquals(0f, QuaternionMath.angleRadians(first), 1e-5f)
        assertEquals(0.995f, QuaternionMath.angleRadians(last), 0.01f)
    }

    @Test
    fun `a stalled sensor does not integrate a huge step`() {
        // A 5 s gap (the sensor was starved) must be clamped to the 100 ms maximum, not integrated
        // as a 5 s rotation.
        val log = GyroLog(
            startTimestampNs = 0L,
            timestampsNs = longArrayOf(0L, 5_000_000_000L),
            rates = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
            size = 2
        )
        val trajectory = FloatArray(2 * 4)
        GyroPostProcessor.integrateTrajectory(log, trajectory)
        assertEquals(0.1f, QuaternionMath.angleRadians(quaternionAt(trajectory, 1)), 0.01f)
    }

    /**
     * The whole point of the offline pass: a single causal low-pass with a 180 ms time constant
     * trails a 0.5 rad/s pan by `tau · rate ≈ 0.09 rad`. Running the same filter backwards cancels
     * that lag, so the smoothed trajectory sits on the raw one mid-clip.
     */
    @Test
    fun `bidirectional smoothing has no phase lag`() {
        val log = gyroLog(samples = 400) { PAN_RATE }
        val raw = FloatArray(log.size * 4)
        val smoothed = FloatArray(log.size * 4)
        GyroPostProcessor.integrateTrajectory(log, raw)
        GyroPostProcessor.smoothZeroPhase(
            log.timestampsNs,
            raw,
            log.size,
            GyroPostProcessor.DEFAULT_SMOOTHING_SIGMA_NS,
            smoothed
        )

        val mid = log.size / 2
        val rawAngle = QuaternionMath.angleRadians(quaternionAt(raw, mid))
        val smoothAngle = QuaternionMath.angleRadians(quaternionAt(smoothed, mid))
        // A causal filter would be ~0.09 rad behind here; the zero-phase one is not.
        assertEquals(rawAngle, smoothAngle, 0.01f)
    }

    /**
     * A shake is what the correction *is*: the smoothed trajectory keeps the pan and drops the
     * ripple, so the per-frame correction equals the ripple and nothing else. Sizing the crop from
     * that ripple is what keeps a calm clip at the 15 % floor instead of a fixed 26 %.
     */
    @Test
    fun `bidirectional smoothing keeps the pan and only corrects the jitter`() {
        // 0.5 rad/s pan with a 5 Hz, 0.4 rad/s shake on top: ~0.7° of ripple.
        val log = gyroLog(samples = 400) { index ->
            PAN_RATE + 0.4f * sin(2f * PI.toFloat() * 5f * index * DT_S)
        }
        val plan = GyroPostProcessor(
            log = log,
            tanHalfFovX = TAN_HALF_FOV,
            tanHalfFovY = TAN_HALF_FOV,
            smoothingSigmaNs = GyroPostProcessor.DEFAULT_SMOOTHING_SIGMA_NS
        )

        val ripple = (0.4 / (2.0 * PI * 5.0)).toFloat()
        assertTrue(
            "peak correction ${Math.toDegrees(plan.peakCorrectionRadians.toDouble())}°",
            plan.peakCorrectionRadians < ripple * 6f
        )
        // A shake this small must not cost more than the 15 % floor.
        assertEquals(GyroPostProcessor.MIN_CROP_ZOOM, plan.cropZoom, 1e-6f)
    }

    @Test
    fun `a violent shake sizes the crop to its ceiling`() {
        // 8 rad/s at 5 Hz is ~15° of ripple: far past what any small crop could hide.
        val log = gyroLog(samples = 400) { index ->
            PAN_RATE + 8f * sin(2f * PI.toFloat() * 5f * index * DT_S)
        }
        val plan = GyroPostProcessor(log, TAN_HALF_FOV, TAN_HALF_FOV)
        assertTrue(
            "peak correction ${Math.toDegrees(plan.peakCorrectionRadians.toDouble())}°",
            plan.peakCorrectionRadians > Math.toRadians(10.0).toFloat()
        )
        assertEquals(GyroPostProcessor.MAX_CROP_ZOOM, plan.cropZoom, 1e-6f)
    }

    @Test
    fun `adaptive crop is the exact inverse of the crop bound`() {
        val angle = Math.toRadians(5.0).toFloat()
        val crop = GyroPostProcessor.adaptiveCropZoom(angle, TAN_HALF_FOV, TAN_HALF_FOV)
        assertTrue("crop $crop", crop > GyroPostProcessor.MIN_CROP_ZOOM)
        assertTrue("crop $crop", crop < GyroPostProcessor.MAX_CROP_ZOOM)
        // Feeding the crop back into the bound returns the angle it was sized for.
        val bound = QuaternionMath.maxCorrectionRadians(crop, TAN_HALF_FOV, TAN_HALF_FOV)
        assertEquals(angle, bound, 1e-4f)
    }

    @Test
    fun `adaptive crop stays inside the 15 to 26 percent band`() {
        assertEquals(
            GyroPostProcessor.MIN_CROP_ZOOM,
            GyroPostProcessor.adaptiveCropZoom(0f, TAN_HALF_FOV, TAN_HALF_FOV),
            1e-6f
        )
        assertEquals(
            GyroPostProcessor.MIN_CROP_ZOOM,
            GyroPostProcessor.adaptiveCropZoom(Math.toRadians(1.0).toFloat(), TAN_HALF_FOV, TAN_HALF_FOV),
            1e-6f
        )
        assertEquals(
            GyroPostProcessor.MAX_CROP_ZOOM,
            GyroPostProcessor.adaptiveCropZoom(Math.toRadians(30.0).toFloat(), TAN_HALF_FOV, TAN_HALF_FOV),
            1e-6f
        )
        // 1.15 is 15 % and 1.26 is 26 %, the documented band.
        assertEquals(1.15f, GyroPostProcessor.MIN_CROP_ZOOM, 1e-6f)
        assertEquals(1.26f, GyroPostProcessor.MAX_CROP_ZOOM, 1e-6f)
    }

    /**
     * A hard footstep pulls a correction far past what the crop can hide; every frame handed to the
     * GPU must be clamped to the bound, or a black edge shows up in the finished clip.
     */
    @Test
    fun `every frame is clamped to the crop so no black edge can appear`() {
        val log = gyroLog(samples = 200) { index -> if (index in 60..80) 40f else 0.2f }
        val plan = GyroPostProcessor(
            log = log,
            tanHalfFovX = TAN_HALF_FOV,
            tanHalfFovY = TAN_HALF_FOV
        )
        assertEquals(GyroPostProcessor.MAX_CROP_ZOOM, plan.cropZoom, 1e-6f)

        val correction = FloatArray(4)
        var checked = 0
        for (index in 0 until log.size) {
            if (!plan.correctionAt(log.timestampAt(index), correction)) continue
            val angle = QuaternionMath.angleRadians(correction)
            assertTrue(
                "frame $index correction $angle > ${plan.maxCorrectionRadians}",
                angle <= plan.maxCorrectionRadians + 1e-4f
            )
            checked++
        }
        assertEquals(log.size, checked)
    }

    @Test
    fun `an empty log yields an identity warp`() {
        val plan = GyroPostProcessor(
            log = GyroLog.EMPTY,
            tanHalfFovX = TAN_HALF_FOV,
            tanHalfFovY = TAN_HALF_FOV
        )
        assertEquals(GyroPostProcessor.MIN_CROP_ZOOM, plan.cropZoom, 1e-6f)
        assertEquals(0f, plan.peakCorrectionRadians, 0f)

        val homography = FloatArray(9)
        assertFalse(plan.warpAt(1_000_000_000L, homography))
        assertEquals(1f, homography[0], 1e-6f)
        assertEquals(1f, homography[4], 1e-6f)
        assertEquals(0f, homography[1], 1e-6f)
    }

    @Test
    fun `the warp is a homography that stays near identity for a still clip`() {
        val log = gyroLog(samples = 200) { 0f }
        val plan = GyroPostProcessor(log, TAN_HALF_FOV, TAN_HALF_FOV)
        val homography = FloatArray(9)
        assertTrue(plan.warpAt(log.timestampAt(100), homography))
        assertTrue(abs(homography[0] - 1f) < 1e-3f)
        assertTrue(abs(homography[4] - 1f) < 1e-3f)
        assertTrue(abs(homography[2]) < 1e-3f)
        assertTrue(abs(homography[5]) < 1e-3f)
        assertTrue(abs(homography[8] - 1f) < 1e-3f)
    }

    private fun gyroLog(samples: Int, rateZ: (Int) -> Float): GyroLog {
        val timestamps = LongArray(samples) { START_NS + it * DT_NS }
        val rates = FloatArray(samples * GyroLog.AXES)
        for (index in 0 until samples) {
            rates[index * GyroLog.AXES + 2] = rateZ(index)
        }
        return GyroLog(START_NS, timestamps, rates, samples)
    }

    private fun quaternionAt(trajectory: FloatArray, index: Int): FloatArray {
        val base = index * 4
        return floatArrayOf(
            trajectory[base],
            trajectory[base + 1],
            trajectory[base + 2],
            trajectory[base + 3]
        )
    }

    private companion object {
        const val START_NS = 1_000_000_000L
        const val DT_NS = 5_000_000L
        const val DT_S = 0.005f
        const val PAN_RATE = 0.5f

        /** Tangent of half of the ~65° long-side field of view the renderer uses. */
        const val TAN_HALF_FOV = 0.637f
    }
}
