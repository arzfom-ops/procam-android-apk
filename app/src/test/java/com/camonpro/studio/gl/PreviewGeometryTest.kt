package com.camonpro.studio.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the Phase 3.5 orientation fix: the preview must be upright for both lenses on the TECNO
 * CM7 (sensor 90 back / 270 front), the front preview mirrored, and the encoder output never
 * mirrored. Phase 3.6 adds the encoder geometry: a portrait recording counter-rotates the upright
 * picture inside the landscape recorder surface so it fills it without stretching and
 * `setOrientationHint()` lands it upright, while a landscape recording keeps the sensor frame.
 *
 * Quad convention (see `CameraGlRenderer.setupQuad`): vertex (-1, 1) carries the buffer's top-left
 * texel, (-1, -1) its bottom-left texel, and NDC +Y points up.
 */
class PreviewGeometryTest {

    private val mvp = FloatArray(16)
    private val playback = FloatArray(16)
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
    fun `encoder quad rotation follows the orientation hint`() {
        // Landscape hints keep the frame as recorded; portrait hints counter-rotate a quarter turn
        // so the player's clockwise hint turn lands the picture upright.
        assertEquals(0, PreviewGeometry.encoderQuadRotation(0))
        assertEquals(0, PreviewGeometry.encoderQuadRotation(180))
        assertEquals(270, PreviewGeometry.encoderQuadRotation(90))
        assertEquals(90, PreviewGeometry.encoderQuadRotation(270))
        // Out-of-range hints are normalised like rotationDegrees() does.
        assertEquals(270, PreviewGeometry.encoderQuadRotation(-270))
        assertEquals(270, PreviewGeometry.encoderQuadRotation(450))
    }

    @Test
    fun `encoder scale covers without stretching in both orientations`() {
        // Landscape: the sensor aspect is the frame aspect, so nothing is scaled.
        val landscape = PreviewGeometry.encoderScale(16f / 9f, 16f / 9f, quarterTurn = false)
        assertEquals(1f, landscape[0], EPS)
        assertEquals(1f, landscape[1], EPS)

        // Portrait 16:9 buffer into a 16:9 recorder surface: the quarter turn makes the picture
        // 16:9 wide again, so it fills the frame without any scaling.
        val portrait = PreviewGeometry.encoderScale(9f / 16f, 16f / 9f, quarterTurn = true)
        assertEquals(1f, portrait[0], EPS)
        assertEquals(1f, portrait[1], EPS)

        // Portrait 4:3 buffer into a 16:9 surface: the quarter turn makes the picture 4:3 wide, so
        // the width fills the frame and the height overflows (cropped), never squished.
        val cropped = PreviewGeometry.encoderScale(3f / 4f, 16f / 9f, quarterTurn = true)
        assertEquals(1f, cropped[0], EPS)
        assertEquals(4f / 3f, cropped[1], EPS)
    }

    @Test
    fun `landscape recording keeps the sensor frame`() {
        // Phone on its side (display 90) with the back lens: hint 0, so no rotation and no crop.
        buildEncoder(
            width = 3840, height = 2160,
            sensor = 90, display = 90, front = false,
            encoderWidth = 3840, encoderHeight = 2160
        )
        assertPoint(-1f, 1f, -1f, 1f)
        assertPoint(-1f, -1f, -1f, -1f)
        assertPoint(1f, 1f, 1f, 1f)
        assertPoint(1f, -1f, 1f, -1f)
        assertNotMirrored()
        assertUprightAfterPlayback(hint = 0)
    }

    @Test
    fun `portrait recording counter-rotates and lands upright after playback`() {
        // Phone upright (display 0), back lens: hint 90, recorder surface stays landscape 16:9.
        buildEncoder(
            width = 3840, height = 2160,
            sensor = 90, display = 0, front = false,
            encoderWidth = 3840, encoderHeight = 2160
        )
        // The upright picture is turned a quarter turn counter-clockwise inside the frame, so the
        // buffer's top-left texel moves to the frame's bottom-left corner.
        assertPoint(-1f, 1f, -1f, -1f)
        assertPoint(-1f, -1f, 1f, -1f)
        assertPoint(1f, 1f, -1f, 1f)
        assertPoint(1f, -1f, 1f, 1f)
        assertNotMirrored()
        // The frame fills the surface edge to edge: 16:9 sensor into a 16:9 recorder surface.
        assertEncodedAspect(16f / 9f, 3840f, 2160f)
        assertUprightAfterPlayback(hint = 90)
    }

    @Test
    fun `reverse portrait recording counter-rotates the other way`() {
        // Upside-down portrait (display 180) gives hint 270 and the opposite quarter turn.
        buildEncoder(
            width = 1920, height = 1080,
            sensor = 90, display = 180, front = false,
            encoderWidth = 1920, encoderHeight = 1080
        )
        assertPoint(-1f, 1f, 1f, 1f)
        assertPoint(1f, -1f, -1f, -1f)
        assertNotMirrored()
        assertUprightAfterPlayback(hint = 270)
    }

    @Test
    fun `portrait recording of a 4_3 sensor crops instead of stretching`() {
        buildEncoder(
            width = 1600, height = 1200,
            sensor = 90, display = 0, front = false,
            encoderWidth = 1920, encoderHeight = 1080
        )
        // Width fills the frame exactly, height overflows and is cropped: no squish.
        assertPoint(-1f, 1f, -1f, -4f / 3f)
        assertPoint(1f, -1f, 1f, 4f / 3f)
        assertEncodedAspect(4f / 3f, 1920f, 1080f)
    }

    @Test
    fun `front camera portrait recording is counter-rotated but never mirrored`() {
        buildEncoder(
            width = 1920, height = 1080,
            sensor = 270, display = 0, front = true,
            encoderWidth = 1920, encoderHeight = 1080
        )
        // Hint 270 turns the frame clockwise, so the buffer's top-left texel sits top-right.
        assertPoint(-1f, 1f, 1f, 1f)
        assertPoint(1f, -1f, -1f, -1f)
        assertNotMirrored()
        assertUprightAfterPlayback(hint = 270)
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

    /**
     * Mirrors `CameraGlRenderer.composeEncoderMatrix()`: the same geometry `PreviewGeometry`
     * helpers the renderer calls, assembled the same way.
     */
    private fun buildEncoder(
        width: Int,
        height: Int,
        sensor: Int,
        display: Int,
        front: Boolean,
        encoderWidth: Int,
        encoderHeight: Int
    ) {
        val rotation = PreviewGeometry.rotationDegrees(sensor, display, front)
        val quarterTurn = rotation % 180 == 90
        val rotatedAspect = PreviewGeometry.rotatedAspect(width, height, rotation)
        val encoderAspect = encoderWidth.toFloat() / encoderHeight
        val scale = PreviewGeometry.encoderScale(rotatedAspect, encoderAspect, quarterTurn)
        PreviewGeometry.buildMvp(
            out = mvp,
            baseX = scale[0],
            baseY = scale[1],
            rotationDegrees = PreviewGeometry.encoderQuadRotation(rotation),
            eisRollDegrees = 0f,
            eisPanX = 0f,
            eisPanY = 0f,
            zoom = 1f
        )
    }

    /** A mirrored encoder matrix would flip the saved file; the determinant must stay positive. */
    private fun assertNotMirrored() {
        val determinant = mvp[0] * mvp[5] - mvp[4] * mvp[1]
        assertTrue("encoder matrix mirrored (det=$determinant)", determinant > 0f)
    }

    /** Physical aspect of the drawn picture, i.e. what the viewer sees before any playback turn. */
    private fun assertEncodedAspect(expected: Float, encoderWidth: Float, encoderHeight: Float) {
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (corner in CORNERS) {
            PreviewGeometry.transform(mvp, corner[0], corner[1], point)
            minX = minOf(minX, point[0])
            maxX = maxOf(maxX, point[0])
            minY = minOf(minY, point[1])
            maxY = maxOf(maxY, point[1])
        }
        val drawnWidth = (maxX - minX) / 2f * encoderWidth
        val drawnHeight = (maxY - minY) / 2f * encoderHeight
        assertEquals("encoded aspect", expected, drawnWidth / drawnHeight, EPS)
    }

    /**
     * Applies the gallery player's `setOrientationHint()` turn (clockwise by [hint] degrees) to the
     * encoder frame and checks the buffer's top-left texel ends up top-left on screen.
     */
    private fun assertUprightAfterPlayback(hint: Int) {
        PreviewGeometry.transform(mvp, -1f, 1f, point)
        val frameX = point[0]
        val frameY = point[1]
        PreviewGeometry.buildMvp(
            out = playback,
            baseX = 1f,
            baseY = 1f,
            rotationDegrees = hint,
            eisRollDegrees = 0f,
            eisPanX = 0f,
            eisPanY = 0f,
            zoom = 1f
        )
        PreviewGeometry.transform(playback, frameX, frameY, point)
        assertEquals("x after playback", -1f, point[0], EPS)
        assertEquals("y after playback", 1f, point[1], EPS)
    }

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

        /** Quad vertices, in the order `CameraGlRenderer.setupQuad()` builds them. */
        val CORNERS = arrayOf(
            floatArrayOf(-1f, -1f),
            floatArrayOf(1f, -1f),
            floatArrayOf(-1f, 1f),
            floatArrayOf(1f, 1f)
        )
    }
}
