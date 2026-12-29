package com.camonpro.studio.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the smooth-video tuning: the software gyro-EIS layer has to back off when the hardware
 * already stabilises the stream (lens OIS, or API 33 preview stabilization), and a deliberate pan
 * has to fade the correction out instead of being pulled back.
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
    fun `hardware assist reduces the software correction`() {
        listOf(StabilizationMode.SMOOTH, StabilizationMode.ACTION).forEach { mode ->
            val base = StabilizerTuning.forMode(mode)
            val ois = StabilizerTuning.forMode(mode, StabilizerAssist.OIS)
            val preview = StabilizerTuning.forMode(mode, StabilizerAssist.HARDWARE_PREVIEW)

            assertTrue("$mode: OIS must soften the roll", ois.rollGain < base.rollGain)
            assertTrue("$mode: OIS must soften the pan", ois.panGain < base.panGain)
            assertTrue("$mode: preview stab must soften more than OIS", preview.rollGain < ois.rollGain)
            assertTrue("$mode: preview stab must soften the pan most", preview.panGain < ois.panGain)
            assertTrue("$mode: hardware assist widens the roll deadzone", preview.deadzoneDeg > base.deadzoneDeg)
            assertTrue("$mode: hardware assist widens the pan deadzone", preview.deadzonePan > base.deadzonePan)
        }
    }

    @Test
    fun `assist never changes the crop the renderer clamps against`() {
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
    }

    @Test
    fun `deadzones stay below the correction limits`() {
        listOf(StabilizerTuning.SMOOTH, StabilizerTuning.ACTION).forEach { tuning ->
            assertTrue("roll deadzone ${tuning.deadzoneDeg}", tuning.deadzoneDeg < tuning.maxRollDeg)
            assertTrue("pan deadzone ${tuning.deadzonePan}", tuning.deadzonePan < tuning.maxPan)
            assertTrue(tuning.panFollowFloor > 0f && tuning.panFollowFloor <= 1f)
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
