package com.camonpro.studio.camera

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Locks the physical-orientation mapping the capture geometry depends on: the activity is locked
 * to portrait, so `JPEG_ORIENTATION`, `setOrientationHint()` and the encoder matrix all follow
 * [DeviceOrientation] instead of `Display.getRotation()`.
 */
class DeviceOrientationTest {

    @Test
    fun `orientation listener degrees map onto display rotation`() {
        assertEquals(0, DeviceOrientation.quadrantOf(0))
        assertEquals(0, DeviceOrientation.quadrantOf(44))
        assertEquals(270, DeviceOrientation.quadrantOf(45))
        assertEquals(270, DeviceOrientation.quadrantOf(90))
        assertEquals(270, DeviceOrientation.quadrantOf(134))
        assertEquals(180, DeviceOrientation.quadrantOf(135))
        assertEquals(180, DeviceOrientation.quadrantOf(180))
        assertEquals(90, DeviceOrientation.quadrantOf(225))
        assertEquals(90, DeviceOrientation.quadrantOf(270))
        assertEquals(90, DeviceOrientation.quadrantOf(314))
        assertEquals(0, DeviceOrientation.quadrantOf(315))
        assertEquals(0, DeviceOrientation.quadrantOf(359))
    }

    @Test
    fun `first event is adopted immediately`() {
        assertEquals(270, DeviceOrientation.rotationFor(90, DeviceOrientation.UNKNOWN))
        assertEquals(180, DeviceOrientation.rotationFor(180, DeviceOrientation.UNKNOWN))
    }

    @Test
    fun `hysteresis keeps the current quadrant near a boundary`() {
        // 46° is one degree inside the landscape quadrant: not enough to switch.
        assertEquals(0, DeviceOrientation.rotationFor(46, current = 0))
        assertEquals(0, DeviceOrientation.rotationFor(38, current = 0))
        // The same angle is accepted once it is clearly inside.
        assertEquals(270, DeviceOrientation.rotationFor(60, current = 0))
        // Coming back from landscape the dead band works in the other direction too.
        assertEquals(270, DeviceOrientation.rotationFor(40, current = 270))
        assertEquals(0, DeviceOrientation.rotationFor(20, current = 270))
        // Upside down only after 135° + hysteresis.
        assertEquals(0, DeviceOrientation.rotationFor(140, current = 0))
        assertEquals(180, DeviceOrientation.rotationFor(160, current = 0))
    }

    @Test
    fun `staying inside a quadrant never changes it`() {
        for (degrees in 60 until 120) {
            assertEquals(270, DeviceOrientation.rotationFor(degrees, current = 270))
        }
    }

    @Test
    fun `unknown angle keeps the last quadrant`() {
        // OrientationEventListener reports ORIENTATION_UNKNOWN (-1) when it cannot measure.
        assertEquals(90, DeviceOrientation.rotationFor(-1, current = 90))
        assertEquals(90, DeviceOrientation.rotationFor(360, current = 90))
    }

    @Test
    fun `jitter around a boundary settles on one quadrant`() {
        var current = DeviceOrientation.UNKNOWN
        listOf(0, 44, 46, 43, 47, 45, 44).forEach { degrees ->
            current = DeviceOrientation.rotationFor(degrees, current)
        }
        assertEquals("a phone held upright must stay portrait", 0, current)
    }
}
