package com.camonpro.studio.gl

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Locks the Phase 3.5 orientation fix: the preview must be upright for both lenses on the TECNO
 * CM7 (sensor 90 back / 270 front) and the encoder output never mirrored. Phase 3.6 adds the
 * encoder geometry: a portrait recording counter-rotates the upright picture inside the landscape
 * recorder surface so it fills it without stretching and `setOrientationHint()` lands it upright,
 * while a landscape recording keeps the sensor frame.
 *
 * Phase 4 adds the guarantee that the gyro-EIS offsets stay inside the digital crop so no black edge
 * can reach the frame. Phase 5 takes the capture hint from the phone's physical rotation, because
 * the UI stays portrait-locked.
 *
 * Phase 6 settles the selfie mirror: the camera stream arrives unmirrored, so the quad only flips
 * when the user turns the mirror toggle on ([PreviewGeometry.previewMirror]) — flipping it by
 * default is what left the CM7 preview inverted. Recorded frames are never mirrored.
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
    fun `a rotating display keeps the sensor frame`() {
        // Only reachable if the activity ever unlocks its rotation; the app is portrait-locked.
        // Display 90 with the back lens: hint 0, so no rotation and no crop.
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

    // ---------------------------------------------------------------- physical orientation

    @Test
    fun `capture hint follows the physical rotation while the UI stays portrait`() {
        // The activity is locked to portrait, so `Display.getRotation()` always says 0 and a
        // landscape photo or clip would be stored sideways. The hint (and `JPEG_ORIENTATION`) comes
        // from the phone's own orientation instead.
        assertEquals(90, PreviewGeometry.rotationDegrees(90, 0, frontFacing = false))
        assertEquals(0, PreviewGeometry.rotationDegrees(90, 90, frontFacing = false))
        assertEquals(180, PreviewGeometry.rotationDegrees(90, 270, frontFacing = false))
        assertEquals(270, PreviewGeometry.rotationDegrees(270, 0, frontFacing = true))
        assertEquals(0, PreviewGeometry.rotationDegrees(270, 90, frontFacing = true))
        assertEquals(180, PreviewGeometry.rotationDegrees(270, 270, frontFacing = true))
    }

    @Test
    fun `landscape capture keeps the frame filled without stretching`() {
        // The encoder geometry only undoes the SurfaceTexture turn, so turning the phone changes
        // the hint but never the quad: a landscape clip is neither rotated twice nor squashed.
        buildEncoder(
            width = 3840, height = 2160,
            sensor = 90, display = 0, front = false,
            encoderWidth = 3840, encoderHeight = 2160
        )
        assertEncodedAspect(16f / 9f, 3840f, 2160f)
        assertNotMirrored()
    }

    // ---------------------------------------------------------------- preview mirror

    @Test
    fun `preview mirror is the user toggle on the front lens only`() {
        assertFalse("default selfie preview is not flipped", PreviewGeometry.previewMirror(true, false))
        assertTrue("toggle flips the selfie preview", PreviewGeometry.previewMirror(true, true))
        assertFalse("back preview never flips", PreviewGeometry.previewMirror(false, true))
        assertFalse(PreviewGeometry.previewMirror(false, false))
    }

    @Test
    fun `default front preview is not flipped for any texture transform`() {
        // Regression for the CM7 selfie preview: turning the head left moved the picture right
        // because the quad was flipped on top of an unmirrored stream.
        val textures = listOf(
            texMatrix(rotationDegrees = 0f),
            texMatrix(rotationDegrees = 90f),
            texMatrix(rotationDegrees = 90f, mirrorX = true),
            texMatrix(rotationDegrees = 90f, flipY = true)
        )
        textures.forEach { tex ->
            buildPreviewQuad(frontFacing = true, mirror = false)
            assertTrue("selfie quad must not flip (tex=$tex)", mvpDeterminant() > 0f)
            buildPreviewQuad(frontFacing = false, mirror = false)
            assertTrue("back quad must not flip (tex=$tex)", mvpDeterminant() > 0f)
        }
    }

    @Test
    fun `mirror toggle flips the front preview exactly once`() {
        val tex = texMatrix(rotationDegrees = 90f)
        buildPreviewQuad(frontFacing = true, mirror = false)
        assertFalse("default selfie preview must stay readable", drawnMirrored(tex))

        buildPreviewQuad(frontFacing = true, mirror = true)
        assertTrue("mirror toggle must flip the preview", drawnMirrored(tex))
        assertTrue(mvpDeterminant() < 0f)
    }

    @Test
    fun `mirror toggle never flips the back preview`() {
        val tex = texMatrix(rotationDegrees = 90f)
        buildPreviewQuad(frontFacing = false, mirror = true)
        assertFalse("back preview must not be mirrored", drawnMirrored(tex))
    }

    @Test
    fun `a vertical flip has a negative determinant too`() {
        // Why the texture determinant cannot decide the mirror: a plain vertical flip is a
        // reflection as well, and a horizontal mirror and a vertical flip differ only by a 180°
        // rotation, so no sign test can tell "already mirrored" from "upside down".
        assertEquals(
            texDeterminant(texMatrix(rotationDegrees = 0f, flipY = true)),
            texDeterminant(texMatrix(rotationDegrees = 0f, mirrorX = true)),
            EPS
        )
    }

    @Test
    fun `recorded video is never mirrored for either lens`() {
        buildEncoderWithTexture(sensor = 270, display = 0, front = true)
        assertNotMirrored()
        assertFalse("front clip must stay readable", drawnMirrored(texMatrix(rotationDegrees = 90f)))

        buildEncoderWithTexture(sensor = 90, display = 0, front = false)
        assertNotMirrored()
    }

    // ---------------------------------------------------------------- stabilisation warp

    @Test
    fun `identity homography matches the plain crop matrix`() {
        PreviewGeometry.buildMvp(mvp, 1f, 1f, 0, 0f, 0f, 0f, 1.12f)
        val reference = mvp.copyOf()
        PreviewGeometry.buildMvp(
            mvp, 1f, 1f, 0, 0f, 0f, 0f, 1.12f,
            eisHomography = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        )
        assertArrayEquals("identity warp must be a no-op", reference, mvp, EPS)
    }

    @Test
    fun `a perspective warp inside the crop still covers the viewport`() {
        // A small 3D rotation expressed as a homography: ~4% horizontal shift plus shear, exactly
        // what the quaternion correction looks like through the lens.
        val warp = floatArrayOf(1f, 0.02f, 0.044f, -0.01f, 1f, -0.025f, 0.05f, 0.01f, 1f)
        PreviewGeometry.buildMvp(mvp, 1f, 1f, 0, 0f, 0f, 0f, 1.26f, eisHomography = warp)
        assertTrue("the 26% crop must hide the warp", coversViewportProjective())
    }

    @Test
    fun `encoder warp turns with the picture`() {
        val warp = floatArrayOf(1f, 0f, 0.1f, 0f, 1f, 0f, 0f, 0f, 1f)
        val turned = FloatArray(9)
        PreviewGeometry.scaleHomography(warp, 1f, 1f, 90f, turned)
        // A quarter turn of the picture sends a horizontal pan to the vertical axis, so a portrait
        // clip is not corrected sideways inside the landscape recorder surface.
        assertEquals(0f, turned[2], EPS)
        assertEquals(-0.1f, turned[5], EPS)

        PreviewGeometry.scaleHomography(warp, 1f, 1f, 0f, turned)
        assertArrayEquals(warp, turned, EPS)
    }

    @Test
    fun `warp follows the anisotropic cover scale`() {
        val warp = floatArrayOf(1f, 0f, 0.1f, 0f, 1f, 0f, 0f, 0f, 1f)
        val scaled = FloatArray(9)
        PreviewGeometry.scaleHomography(warp, 2f, 1f, 0f, scaled)
        // The quad is stretched 2x horizontally, so the same picture-space pan covers twice the
        // surface distance.
        assertEquals(0.2f, scaled[2], EPS)
        assertEquals(0f, scaled[5], EPS)

        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        PreviewGeometry.scaleHomography(identity, 2f, 0.5f, 90f, scaled)
        assertArrayEquals(identity, scaled, EPS)
    }

    @Test
    fun `an unclamped warp outside the crop would expose an edge`() {
        // 20% pan: larger than the 12% crop of SMOOTH+, so the geometry alone cannot cover it.
        // The stabiliser clamps its correction angle before this ever reaches the GPU.
        val warp = floatArrayOf(1f, 0f, 0.20f, 0f, 1f, 0f, 0f, 0f, 1f)
        PreviewGeometry.buildMvp(mvp, 1f, 1f, 0, 0f, 0f, 0f, 1.12f, eisHomography = warp)
        assertFalse("an unclamped 20% pan must leave the viewport", coversViewportProjective())
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Stand-in for `SurfaceTexture.getTransformMatrix()`: an orientation-preserving rotation (the
     * transform already delivers the stream upright on the CM7) with an optional horizontal mirror,
     * which is what the front lens adds on that device.
     */
    private fun texMatrix(
        rotationDegrees: Float,
        mirrorX: Boolean = false,
        flipY: Boolean = false
    ): FloatArray {
        val radians = Math.toRadians(rotationDegrees.toDouble())
        val c = cos(radians).toFloat()
        val s = sin(radians).toFloat()
        val m = FloatArray(16)
        // Column-major 4x4: u' = c·u - s·v + tu, v' = s·u + c·v + tv.
        m[0] = c
        m[1] = s
        m[4] = -s
        m[5] = c
        m[10] = 1f
        m[15] = 1f
        if (mirrorX) {
            // u' = 1 - u: negate the first row and move the origin back into [0, 1].
            m[0] = -m[0]
            m[4] = -m[4]
            m[8] = -m[8]
            m[12] = 1f - m[12]
        }
        if (flipY) {
            // v' = 1 - v: negate the second row. Also a reflection, but not a horizontal mirror.
            m[1] = -m[1]
            m[5] = -m[5]
            m[9] = -m[9]
            m[13] = 1f - m[13]
        }
        return m
    }

    /**
     * Mirrors `CameraGlRenderer.composePreviewMatrix()`: cover-fit into a portrait viewfinder and
     * flip the quad only for the front lens with the mirror toggle on — the texture transform plays
     * no part.
     */
    private fun buildPreviewQuad(frontFacing: Boolean, mirror: Boolean) {
        val scale = PreviewGeometry.coverScale(9f / 16f, 1080f / 1920f)
        val mirrored = PreviewGeometry.previewMirror(frontFacing, mirror)
        PreviewGeometry.buildMvp(
            out = mvp,
            baseX = if (mirrored) -scale[0] else scale[0],
            baseY = scale[1],
            rotationDegrees = 0,
            eisRollDegrees = 0f,
            eisPanX = 0f,
            eisPanY = 0f,
            zoom = 1f
        )
    }

    /**
     * Mirrors `CameraGlRenderer.composeEncoderMatrix()`. [display] is the *physical* rotation here,
     * which is what the encoder matrix and `setOrientationHint()` follow while the UI is
     * portrait-locked.
     */
    private fun buildEncoderWithTexture(sensor: Int, display: Int, front: Boolean) {
        val rotation = PreviewGeometry.rotationDegrees(sensor, display, front)
        val quarterTurn = rotation % 180 == 90
        val rotatedAspect = PreviewGeometry.rotatedAspect(1920, 1080, rotation)
        val scale = PreviewGeometry.encoderScale(rotatedAspect, 16f / 9f, quarterTurn)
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

    private fun mvpDeterminant(): Float = mvp[0] * mvp[5] - mvp[1] * mvp[4]

    private fun texDeterminant(tex: FloatArray): Float = tex[0] * tex[5] - tex[1] * tex[4]

    /**
     * What the shader actually shows: the quad vertex is drawn at `mvp · (x, y)` and samples
     * `texMatrix · ((x+1)/2, (y+1)/2)`, so the picture is mirrored on screen exactly when the
     * composite of the two maps reverses orientation, i.e. when the product of their determinants
     * is negative.
     */
    private fun drawnMirrored(tex: FloatArray): Boolean {
        val texDet = tex[0] * tex[5] - tex[1] * tex[4]
        val mvpDet = mvp[0] * mvp[5] - mvp[1] * mvp[4]
        return texDet * mvpDet < 0f
    }

    /** Asserts that the scaled/rotated/shifted quad still covers NDC [-1, 1] on both axes. */
    private fun assertCoversViewport(roll: Float, panX: Float, panY: Float, zoom: Float) {
        PreviewGeometry.buildMvp(mvp, 1f, 1f, 0, roll, panX, panY, zoom)
        assertTrue(
            "black edge at roll=$roll pan=($panX, $panY) zoom=$zoom",
            coversViewport()
        )
    }

    private fun coversViewport(): Boolean {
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
        return minX <= -1f + COVER_EPS && maxX >= 1f - COVER_EPS &&
            minY <= -1f + COVER_EPS && maxY >= 1f - COVER_EPS
    }

    /** Same coverage check, but through the perspective divide of a homography warp. */
    private fun coversViewportProjective(): Boolean {
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (corner in CORNERS) {
            PreviewGeometry.transformProjective(mvp, corner[0], corner[1], point)
            minX = minOf(minX, point[0])
            maxX = maxOf(maxX, point[0])
            minY = minOf(minY, point[1])
            maxY = maxOf(maxY, point[1])
        }
        return minX <= -1f + COVER_EPS && maxX >= 1f - COVER_EPS &&
            minY <= -1f + COVER_EPS && maxY >= 1f - COVER_EPS
    }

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

        /** Float slack when checking that a corner sits exactly on the viewport edge. */
        const val COVER_EPS = 1e-3f

        /** Quad vertices, in the order `CameraGlRenderer.setupQuad()` builds them. */
        val CORNERS = arrayOf(
            floatArrayOf(-1f, -1f),
            floatArrayOf(1f, -1f),
            floatArrayOf(-1f, 1f),
            floatArrayOf(1f, 1f)
        )
    }
}
