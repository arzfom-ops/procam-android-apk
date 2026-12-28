package com.camonpro.studio.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Locks the Phase 3.5 "10 s clip reads 59:39:08" fix. */
class EncoderClockTest {

    @Test
    fun `timestamps are relative to the first frame of the recording`() {
        val clock = EncoderClock()
        // Uptime clock: the device has been running for ~2.5 days.
        val uptimeOrigin = 214_000_000_000_000L
        val frameNs = 1_000_000_000L / 30L

        assertEquals(0L, clock.presentationTime(uptimeOrigin))
        assertEquals(frameNs, clock.presentationTime(uptimeOrigin + frameNs))

        var last = 0L
        for (frame in 1..300) {
            val stamp = clock.presentationTime(uptimeOrigin + frame * frameNs)
            assertTrue("monotonic at frame $frame", stamp > last)
            last = stamp
        }
        // 300 frames at 30 fps == 10 s, i.e. "00:10" in the gallery instead of 59:39:08.
        assertEquals(300L * frameNs, last)
        assertTrue("within 100 ms of 10 s", last in 9_900_000_000L..10_100_000_000L)
    }

    @Test
    fun `duplicate and backwards frames still increase`() {
        val clock = EncoderClock()
        assertEquals(0L, clock.presentationTime(5_000L))
        assertEquals(1L, clock.presentationTime(5_000L))
        assertEquals(2L, clock.presentationTime(4_000L))
        assertEquals(33_333_333L, clock.presentationTime(33_338_333L))
    }

    @Test
    fun `reset starts a new recording at zero`() {
        val clock = EncoderClock()
        clock.presentationTime(1_000_000_000L)
        clock.presentationTime(1_033_333_333L)
        clock.reset()
        assertEquals(0L, clock.presentationTime(9_000_000_000L))
        assertEquals(33_333_333L, clock.presentationTime(9_033_333_333L))
    }
}
