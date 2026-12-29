package com.camonpro.studio.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the gyro-EIS tuning: SMOOTH runs the live warp, ACTION records raw OIS frames for the
 * offline pass, the software gain has to back off when hardware stabilisation is already running,
 * and a deliberate pan has to fade the correction out instead of being pulled back.
 */
class StabilizerTuningTest {

    @Test
    fun `mode selects the profile`() {
        assertEquals(StabilizerTuning.SMOOTH, StabilizerTuning.forMode(StabilizationMode.SMOOTH))
        assertEquals(StabilizerTuning.ACTION, StabilizerTuning.forMode(StabilizationMode.ACTION))
        // OFF / OIS never enable the software layer, but must still resolve to a usable profile.
        assertEquals(StabilizerTuning.SMOOTH, StabilizerTuning.forMode(StabilizationMode.OIS))
        assertEquals(StabilizerTuning.SMOOTH, StabilizerTuning.forMode(StabilizationMode.OFF))
    }

    @Test
    fun `smooth is live and action is post processed`() {
        assertTrue(StabilizationMode.SMOOTH.usesRealtimeGyroEis)
        assertFalse(StabilizationMode.ACTION.usesRealtimeGyroEis)
        assertTrue(StabilizationMode.ACTION.usesPostProcessStabilization)
        assertFalse(StabilizationMode.SMOOTH.usesPostProcessStabilization)
        // Both are gyro layers, which is what keeps the fast-shutter hint alive for either.
        assertTrue(StabilizationMode.ACTION.usesGyroEis)
        assertTrue(StabilizationMode.SMOOTH.usesGyroEis)
        assertFalse(StabilizationMode.OIS.usesGyroEis)
        assertFalse(StabilizationMode.OFF.usesGyroEis)
    }

    @Test
    fun `hardware assist reduces the software correction`() {
        listOf(StabilizationMode.SMOOTH, StabilizationMode.ACTION).forEach { mode ->
            val base = StabilizerTuning.forMode(mode)
            val ois = StabilizerTuning.forMode(mode, StabilizerAssist.OIS)
            val preview = StabilizerTuning.forMode(mode, StabilizerAssist.HARDWARE_PREVIEW)

            assertTrue("$mode: OIS must soften the gain", ois.gain < base.gain)
            assertTrue("$mode: preview stab must soften more than OIS", preview.gain < ois.gain)
            assertTrue("$mode: hardware assist widens the deadzone", preview.deadzoneDeg > base.deadzoneDeg)
        }
    }

    @Test
    fun `assist never changes the crop the stabilizer clamps against`() {
        StabilizerAssist.entries.forEach { assist ->
            assertEquals(
                StabilizerTuning.SMOOTH.cropZoom,
                StabilizerTuning.forMode(StabilizationMode.SMOOTH, assist).cropZoom,
                1e-6f
            )
            assertEquals(
                StabilizerTuning.ACTION.cropZoom,
                StabilizerTuning.forMode(StabilizationMode.ACTION, assist).cropZoom,
                1e-6f
            )
        }
    }

    @Test
    fun `action crops harder and follows pans faster than smooth`() {
        assertTrue(StabilizerTuning.ACTION.cropZoom > StabilizerTuning.SMOOTH.cropZoom)
        assertTrue(StabilizerTuning.ACTION.panFollowSpeed > StabilizerTuning.SMOOTH.panFollowSpeed)
        assertTrue("ACTION levels the horizon", StabilizerTuning.ACTION.horizonLock > 0f)
        assertEquals(0f, StabilizerTuning.SMOOTH.horizonLock, 1e-6f)
    }

    @Test
    fun `readout offset stays in the exposure-sync band`() {
        listOf(StabilizerTuning.SMOOTH, StabilizerTuning.ACTION).forEach { tuning ->
            assertTrue(
                "readout offset ${tuning.readoutOffsetMs}ms",
                tuning.readoutOffsetMs in 20f..30f
            )
        }
    }

    @Test
    fun `deadzone stays small enough to be invisible`() {
        listOf(StabilizerTuning.SMOOTH, StabilizerTuning.ACTION).forEach { tuning ->
            assertTrue("deadzone ${tuning.deadzoneDeg}", tuning.deadzoneDeg < 0.2f)
            assertTrue(tuning.panFollowFloor > 0f && tuning.panFollowFloor <= 1f)
            assertTrue(tuning.gain > 0.3f && tuning.gain <= 1f)
        }
    }

    @Test
    fun `deadzone drops micro jitter and keeps the real excursion`() {
        assertEquals(0f, StabilizerShaping.deadzone(0.05f, 0.08f), EPS)
        assertEquals(0f, StabilizerShaping.deadzone(-0.079f, 0.08f), EPS)
        assertEquals(0.02f, StabilizerShaping.deadzone(0.1f, 0.08f), EPS)
        assertEquals(-0.02f, StabilizerShaping.deadzone(-0.1f, 0.08f), EPS)
        assertEquals(0.5f, StabilizerShaping.deadzone(0.5f, 0f), EPS)
    }

    @Test
    fun `pan gate fades to the floor on a deliberate pan`() {
        val tuning = StabilizerTuning.SMOOTH
        assertEquals(1f, StabilizerShaping.panGate(0f, tuning), EPS)
        // Ordinary handheld shake sits below the fade-in point and keeps the full correction.
        assertEquals(1f, StabilizerShaping.panGate(tuning.panFollowSpeed / 4f, tuning), EPS)
        assertEquals(
            tuning.panFollowFloor,
            StabilizerShaping.panGate(tuning.panFollowSpeed * 2f, tuning),
            EPS
        )
        val mid = StabilizerShaping.panGate(tuning.panFollowSpeed * 0.75f, tuning)
        assertTrue("three-quarter-speed gate $mid", mid > tuning.panFollowFloor && mid < 1f)
    }

    private companion object {
        const val EPS = 1e-6f
    }
}
