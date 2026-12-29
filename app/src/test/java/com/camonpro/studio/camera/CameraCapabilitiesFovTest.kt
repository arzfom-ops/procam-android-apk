package com.camonpro.studio.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Locks the FOV-based ultrawide label: the `0.6x` chip must come from the two horizontal fields of
 * view, not from the focal lengths, and a second main-ish lens must never produce a `0.9x` chip.
 */
class CameraCapabilitiesFovTest {

    @Test
    fun `horizontal fov uses focal length and sensor width`() {
        // 4.0 mm on a 6.4 mm wide sensor is a ~77° cone.
        val fov = CameraCapabilities.horizontalFovRadians(4.0f, 6.4f)
        assertEquals(Math.toRadians(77.32).toFloat(), fov, 0.01f)
        // Halving the focal length on the same sensor widens the cone but not by 2x.
        val wide = CameraCapabilities.horizontalFovRadians(2.0f, 6.4f)
        assertEquals(Math.toRadians(115.98).toFloat(), wide, 0.01f)
        assertTrue(wide > fov)
    }

    @Test
    fun `missing characteristics yield no fov instead of a division by zero`() {
        assertEquals(0f, CameraCapabilities.horizontalFovRadians(0f, 6.4f), 0f)
        assertEquals(0f, CameraCapabilities.horizontalFovRadians(4.0f, 0f), 0f)
        assertEquals(0f, CameraCapabilities.horizontalFovRadians(-1f, -1f), 0f)
    }

    /**
     * The CM7 case the field report came from: the ultrawide has a much shorter focal length *and* a
     * smaller sensor. `focalMain / focalUltra` is 2.2x there, which the old clamp turned into a
     * `0.9x` chip; the tangent ratio of the two cones is the real magnification, `0.6x`.
     */
    @Test
    fun `focal length ratio alone mislabels the ultrawide`() {
        val mainFov = CameraCapabilities.horizontalFovRadians(4.2f, 6.4f)
        val ultrawideFov = CameraCapabilities.horizontalFovRadians(1.9f, 4.9f)

        // What the old focal-only label did: 4.2 / 1.9 = 2.2, clamped to the top of 0.4..0.9.
        val oldLabel = (4.2f / 1.9f).coerceIn(0.4f, 0.9f)
        assertEquals(0.9f, oldLabel, 1e-6f)

        val label = CameraCapabilities.zoomLabelFromFov(mainFov, ultrawideFov)
        assertEquals(0.6f, label, 1e-6f)
    }

    @Test
    fun `label is the tangent ratio rounded to one decimal`() {
        val mainFov = CameraCapabilities.horizontalFovRadians(4.0f, 6.4f)
        val ultrawideFov = CameraCapabilities.horizontalFovRadians(2.2f, 6.4f)
        val expected = tan(mainFov / 2f) / tan(ultrawideFov / 2f)
        // The raw ratio is ~0.55, which the chip clamps into the 0.5x-0.7x band.
        assertEquals(0.55f, expected, 0.05f)
        assertEquals(0.6f, CameraCapabilities.zoomLabelFromFov(mainFov, ultrawideFov), 1e-6f)
    }

    @Test
    fun `a lens that is not clearly wider is not an ultrawide`() {
        val mainFov = CameraCapabilities.horizontalFovRadians(4.2f, 6.4f)
        // 3.9 mm on the same sensor: only 7% wider, the old code labelled this 0.9x.
        val barelyWider = CameraCapabilities.horizontalFovRadians(3.9f, 6.4f)
        assertEquals(1f, CameraCapabilities.zoomLabelFromFov(mainFov, barelyWider), 0f)
        // Same lens twice is never an ultrawide either.
        assertEquals(1f, CameraCapabilities.zoomLabelFromFov(mainFov, mainFov), 0f)
        // A narrower tele lens must not produce a label at all.
        val tele = CameraCapabilities.horizontalFovRadians(6.0f, 6.4f)
        assertEquals(1f, CameraCapabilities.zoomLabelFromFov(mainFov, tele), 0f)
    }

    @Test
    fun `label stays inside the chip band for any clearly wider lens`() {
        val mainFov = CameraCapabilities.horizontalFovRadians(4.2f, 6.4f)
        listOf(0.8f, 1.2f, 1.8f, 2.4f, 3.2f).forEach { focal ->
            val fov = CameraCapabilities.horizontalFovRadians(focal, 4.0f)
            val label = CameraCapabilities.zoomLabelFromFov(mainFov, fov)
            if (label < 1f) {
                assertTrue("focal=$focal label=$label", label in 0.5f..0.7f)
                // One decimal only: the chip formatter must not have to round again.
                assertEquals(label, (label * 10f).roundToInt() / 10f, 1e-6f)
            }
        }
    }
}
