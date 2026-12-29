package com.camonpro.studio.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Locks the "Gagal menyimpan video (stop failed.)" fix: PTS must stay on the audio clock. */
class EncoderClockTest {

    private class FakeClock(var nowNs: Long) : () -> Long {
        override fun invoke(): Long = nowNs
    }

    @Test
    fun `timestamps stay on the monotonic clock shared with the audio track`() {
        // Uptime clock: the device has been running for ~2.5 days.
        val uptimeOrigin = 214_000_000_000_000L
        val fake = FakeClock(uptimeOrigin)
        val clock = EncoderClock(fake)
        val frameNs = 1_000_000_000L / 30L

        // MediaRecorder anchors the muxer (and its audio track) at systemTime(SYSTEM_TIME_MONOTONIC),
        // so the first video frame must carry that same absolute time — never 0.
        assertEquals(uptimeOrigin, clock.presentationTime())

        var last = uptimeOrigin
        for (frame in 1..300) {
            fake.nowNs = uptimeOrigin + frame * frameNs
            val stamp = clock.presentationTime()
            assertTrue("monotonic at frame $frame", stamp > last)
            last = stamp
        }
        assertEquals(uptimeOrigin + 300 * frameNs, last)
        assertEquals(301L, clock.frameCount())
        // 300 frames at 30 fps == 10 s of recording, measured from the first frame.
        assertTrue("within 100 ms of 10 s", clock.elapsedNs() in 9_900_000_000L..10_100_000_000L)
    }

    @Test
    fun `a stalled clock still produces strictly increasing timestamps`() {
        val fake = FakeClock(5_000L)
        val clock = EncoderClock(fake)
        assertEquals(5_000L, clock.presentationTime())
        assertEquals(6_000L, clock.presentationTime())
        fake.nowNs = 5_500L
        assertEquals(7_000L, clock.presentationTime())
        fake.nowNs = 33_338_333L
        assertEquals(33_338_333L, clock.presentationTime())
    }

    @Test
    fun `reset starts the next recording on the clock, not at zero`() {
        val fake = FakeClock(1_000_000_000L)
        val clock = EncoderClock(fake)
        clock.presentationTime()
        fake.nowNs = 1_033_333_333L
        clock.presentationTime()
        clock.reset()
        assertEquals(0L, clock.frameCount())
        assertEquals(0L, clock.elapsedNs())
        fake.nowNs = 9_000_000_000L
        assertEquals(9_000_000_000L, clock.presentationTime())
    }
}
