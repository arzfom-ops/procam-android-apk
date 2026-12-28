package com.camonpro.studio.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the Phase 3.5 orientation fix: the preview must be upright for both lenses on the TECNO
 * CM7 (sensor 90 back / 270 front), the front preview mirrored, and the encoder output neither
 * mirrored nor rotated.
 *
 * Quad convention (see `CameraGlRenderer.setupQuad`): vertex (-1, 1) carries the buffer's top-left
 * texel, (-1, -1) its bottom-left texel, and NDC +Y points up.
 */
class PreviewGeometryTest {

    private val mvp = FloatArray(16)
    private val point = FloatArray(2)

    // ---------------------------------------------------------------- rotation

    @Test
    fun `back camera rotation is sensor minus display`() {
        assertEquals(90, PreviewGeometry.rotationDegrees(90, 0, frontFacing = false))
        assertEquals(0, PreviewGeometry.rotationDegrees(90, 90, frontFacing = false))
        assertEquals(270, PreviewGeometry.rotationDegrees(90, 180, frontFacing = false))
        assertEquals(180, PreviewGeometry.rotationDegrees(90, 270, frontFacing = false))
        assertEquals(270, PreviewGeometry.rotationDegrees(270, 0, frontFacing = false))
    }

    @Test
    fun `front camera rotation is sensor plus display`() {
        assertEquals(270, PreviewGeometry.rotationDegrees(270, 0, frontFacing = true))
        assertEquals(0, PreviewGeometry.rotationDegrees(270, 90, frontFacing = true))
        assertEquals(90, PreviewGeometry.rotationDegrees(270, 180, frontFacing = true))
        assertEquals(180, PreviewGeometry.rotationDegrees(270, 270, frontFacing = true))
    }

    @Test
    fun `rotated aspect only swaps on quarter turns`() {
        assertEquals(16f / 9f, PreviewGeometry.rotatedAspect(3840, 2160, 0), EPS)
        assertEquals(16f / 9f, PreviewGeometry.rotatedAspect(3840, 2160, 180), EPS)
        assertEquals(9f / 16f, PreviewGeometry.rotatedAspect(3840, 2160, 90), EPS)
        assertEquals(9f / 16f, PreviewGeometry.rotatedAspect(3840, 2160, 270), EPS)
        assertEquals(3f / 4f, PreviewGeometry.rotatedAspect(4000, 3000, 90), EPS)
        assertEquals(4f / 3f, PreviewGeometry.rotatedAspect(4000, 3000, 0), EPS)
    }

    @Test
    fun `cover scale keeps the rotated aspect on a tall phone`() {
        // 20:9 phone (1080 x 2400) with a 16:9 sensor buffer held portrait
        val scale = PreviewGeometry.coverScale(9f / 16f, 1080f / 2400f)
        assertEquals(1.25f, scale[0], EPS)
        assertEquals(1f, scale[1], EPS)
        assertEquals(9f / 16f, (1080f * scale[0]) / (2400f * scale[1]), EPS)
    }

    @Test
    fun `cover scale keeps the rotated aspect on a wide viewfinder`() {
        // 4:3 screen (1080 x 1440) with the same portrait 16:9 buffer
        val scale = PreviewGeometry.coverScale(9f / 16f, 3f / 4f)
        assertEquals(1f, scale[0], EPS)
        assertEquals(4f / 3f, scale[1], EPS)
        assertEquals(9f / 16f, (1080f * scale[0]) / (1440f * scale[1]), EPS)
    }

    // ---------------------------------------------------------------- preview corners

    @Test
    fun `back camera portrait preview is upright`() {
        buildPreview(
            width = 3840, height = 2160,
            sensor = 90, display = 0, front = false, mirror = false,
            viewWidth = 1080f, viewHeight = 1920f
        )
        // A clockwise quarter turn maps the buffer's left edge onto the screen's top edge, so the
        // buffer top-left ends up top-right and its bottom-left ends up top-left. An upside-down
        // preview (the Phase 3 bug) would put them at the bottom.
        assertPoint(-1f, 1f, 1f, 1f)
        assertPoint(-1f, -1f, -1f, 1f)
        assertPoint(1f, -1f, -1f, -1f)
        assertPoint(1f, 1f, 1f, -1f)
    }

    @Test
    fun `back camera landscape preview is not rotated`() {
        buildPreview(
            width = 3840, height = 2160,
            sensor = 90, display = 90, front = false, mirror = false,
            viewWidth = 1920f, viewHeight = 1080f
        )
        assertPoint(-1f, 1f, -1f, 1f)
        assertPoint(-1f, -1f, -1f, -1f)
    }

    @Test
    fun `front camera portrait preview is upright and mirrored`() {
        buildPreview(
            width = 3840, height = 2160,
            sensor = 270, display = 0, front = true, mirror = true,
            viewWidth = 1080f, viewHeight = 1920f
        )
        // Mirrored about the vertical axis: the buffer's top-left texel lands bottom-right.
        assertPoint(-1f, 1f, 1f, -1f)
        assertPoint(-1f, -1f, -1f, -1f)
        assertPoint(1f, 1f, 1f, 1f)
        assertPoint(1f, -1f, -1f, 1f)
    }

    @Test
    fun `front camera preview without mirror faces the other way`() {
        buildPreview(
            width = 3840, height = 2160,
            sensor = 270, display = 0, front = true, mirror = false,
            viewWidth = 1080f, viewHeight = 1920f
        )
        assertPoint(-1f, 1f, -1f, -1f)
        assertPoint(-1f, -1f, 1f, -1f)
    }

    @Test
    fun `encoder frames stay in sensor orientation and unmirrored`() {
        // composeEncoderMatrix(): identity, no rotation and no mirror for either lens.
        PreviewGeometry.buildMvp(
            out = mvp,
            baseX = 1f,
            baseY = 1f,
            rotationDegrees = 0,
            eisRollDegrees = 0f,
            eisPanX = 0f,
            eisPanY = 0f,
            zoom = 1f
        )
        assertPoint(-1f, 1f, -1f, 1f)
        assertPoint(1f, -1f, 1f, -1f)
    }

    @Test
    fun `gyro eis zoom crops instead of flipping`() {
        PreviewGeometry.buildMvp(
            out = mvp,
            baseX = 1f,
            baseY = 1f,
            rotationDegrees = 90,
            eisRollDegrees = 0f,
            eisPanX = 0f,
            eisPanY = 0f,
            zoom = 1.12f
        )
        // Same corners as the plain rotation, just 12% outside the viewport on both axes.
        assertPoint(-1f, 1f, 1.12f, 1.12f)
        assertPoint(-1f, -1f, -1.12f, 1.12f)
    }

    // ---------------------------------------------------------------- helpers

    private fun buildPreview(
        width: Int,
        height: Int,
        sensor: Int,
        display: Int,
        front: Boolean,
        mirror: Boolean,
        viewWidth: Float,
        viewHeight: Float
    ) {
        val rotation = PreviewGeometry.rotationDegrees(sensor, display, front)
        val videoAspect = PreviewGeometry.rotatedAspect(width, height, rotation)
        val scale = PreviewGeometry.coverScale(videoAspect, viewWidth / viewHeight)
        PreviewGeometry.buildMvp(
            out = mvp,
            baseX = if (mirror) -scale[0] else scale[0],
            baseY = scale[1],
            rotationDegrees = rotation,
            eisRollDegrees = 0f,
            eisPanX = 0f,
            eisPanY = 0f,
            zoom = 1f
        )
    }

    /** Asserts that quad vertex ([x], [y]) lands on ([expectedX], [expectedY]) in NDC. */
    private fun assertPoint(x: Float, y: Float, expectedX: Float, expectedY: Float) {
        PreviewGeometry.transform(mvp, x, y, point)
        assertEquals("x of ($x, $y)", expectedX, point[0], EPS)
        assertEquals("y of ($x, $y)", expectedY, point[1], EPS)
        assertTrue("finite coordinates", point[0].isFinite() && point[1].isFinite())
    }

    private companion object {
        const val EPS = 1e-4f
    }
}
