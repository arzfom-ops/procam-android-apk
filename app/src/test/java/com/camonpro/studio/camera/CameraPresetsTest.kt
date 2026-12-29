package com.camonpro.studio.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the 4K/2K encoder choices: HEVC with a bitrate high enough that colour gradients stay clean
 * and the compression grain does not come back, plus an H.264-compatible default for 1080p.
 */
class CameraPresetsTest {

    @Test
    fun `4k and 2k prefer hevc at a high bitrate`() {
        val fourK = CameraPresets.byId("4k30")
        assertTrue("4K must use HEVC", fourK.hevc)
        assertTrue("4K bitrate ${fourK.bitrate}", fourK.bitrate in 45_000_000..50_000_000)

        val twoK = CameraPresets.byId("2k30")
        assertTrue("2K must use HEVC", twoK.hevc)
        assertTrue("2K bitrate ${twoK.bitrate}", twoK.bitrate in 24_000_000..28_000_000)
    }

    @Test
    fun `1080p keeps the compatible h264 path`() {
        assertTrue(!CameraPresets.DEFAULT_PRESET.hevc)
        assertEquals(1920, CameraPresets.DEFAULT_PRESET.width)
        assertEquals(1080, CameraPresets.DEFAULT_PRESET.height)
    }

    @Test
    fun `preset ids stay unique and resolve`() {
        val ids = CameraPresets.VIDEO_PRESETS.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        CameraPresets.VIDEO_PRESETS.forEach { preset ->
            assertEquals(preset, CameraPresets.byId(preset.id))
        }
    }
}
