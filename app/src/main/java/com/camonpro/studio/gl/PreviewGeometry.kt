package com.camonpro.studio.gl

import kotlin.math.cos
import kotlin.math.sin

/**
 * Orientation and cover-fit math for the Camera2 → GL preview, kept free of Android classes so it
 * can be unit tested on the JVM.
 *
 * Conventions: matrices are 4x4 column-major (the `android.opengl.Matrix` layout), the vertex quad
 * spans NDC [-1, 1] and NDC +Y points up, so a positive Z rotation is counter-clockwise on screen.
 * The image itself is sampled through `SurfaceTexture.getTransformMatrix()`, which already maps the
 * Android top-down texture coordinates onto GL, so nothing here flips Y.
 */
internal object PreviewGeometry {

    /**
     * Clockwise rotation (degrees) the sensor buffer needs to be upright on the current display.
     *
     * The back camera is `sensorOrientation - displayRotation`; the front camera adds the display
     * rotation instead, because the mirror is applied afterwards in screen space (the same
     * convention as `Camera.setDisplayOrientation()`).
     */
    fun rotationDegrees(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        frontFacing: Boolean
    ): Int {
        val sensor = ((sensorOrientation % 360) + 360) % 360
        val display = ((displayRotationDegrees % 360) + 360) % 360
        return if (frontFacing) (sensor + display) % 360 else (sensor - display + 360) % 360
    }

    /** Aspect ratio (width / height) of the buffer once [rotationDegrees] has been applied. */
    fun rotatedAspect(inputWidth: Int, inputHeight: Int, rotationDegrees: Int): Float {
        val sensorAspect = if (inputHeight > 0) {
            inputWidth.toFloat() / inputHeight
        } else {
            DEFAULT_ASPECT
        }
        return if (rotationDegrees % 180 == 0) sensorAspect else 1f / sensorAspect
    }

    /**
     * Half-angle tangents of the upright picture: the long side keeps [tanHalfLongSide] (the ~65°
     * lens of the CM7) and the short side follows from the aspect.
     *
     * The gyro homography is FOV-scaled, so the renderer and the offline stabiliser must describe
     * the same lens; keeping the conversion here is what stops the live and the post-processed
     * correction from disagreeing.
     */
    fun tanHalfFov(
        rotatedAspect: Float,
        tanHalfLongSide: Float = DEFAULT_TAN_HALF_LONG_SIDE
    ): FloatArray = if (rotatedAspect >= 1f) {
        floatArrayOf(tanHalfLongSide, tanHalfLongSide / rotatedAspect)
    } else {
        floatArrayOf(tanHalfLongSide * rotatedAspect, tanHalfLongSide)
    }

    /**
     * Cover-fit scale for a rotated buffer inside a viewport: the shorter axis is filled and the
     * longer one overflows (and is cropped), never stretched or letterboxed.
     */
    fun coverScale(rotatedAspect: Float, viewAspect: Float): FloatArray {
        if (rotatedAspect <= 0f || viewAspect <= 0f) return floatArrayOf(1f, 1f)
        return if (viewAspect > rotatedAspect) {
            floatArrayOf(1f, viewAspect / rotatedAspect)
        } else {
            floatArrayOf(rotatedAspect / viewAspect, 1f)
        }
    }

    /**
     * Vertex rotation (clockwise degrees, the same convention as [buildMvp]) that counter-rotates
     * the upright texture inside the landscape `MediaRecorder` surface.
     *
     * Encoder frames are stored so `MediaRecorder.setOrientationHint(hint)` can turn them upright
     * at playback. A portrait hint (90/270) makes the player apply a clockwise quarter turn, so the
     * stored frame must already hold the picture a quarter turn counter-clockwise; a landscape hint
     * (0/180) keeps the frame as it is.
     */
    fun encoderQuadRotation(hintDegrees: Int): Int {
        val hint = ((hintDegrees % 360) + 360) % 360
        return if (hint % 180 == 90) (360 - hint) % 360 else 0
    }

    /**
     * Cover-fit scale for the encoder quad. [buildMvp] applies it in screen space, after the
     * counter-rotation, so a quarter turn means the picture's true aspect is the reciprocal of
     * [rotatedAspect]. Fitting that aspect is what keeps a portrait picture from being stretched
     * across the landscape recorder surface while still filling it edge to edge.
     */
    fun encoderScale(rotatedAspect: Float, encoderAspect: Float, quarterTurn: Boolean): FloatArray {
        if (rotatedAspect <= 0f || encoderAspect <= 0f) return floatArrayOf(1f, 1f)
        return coverScale(if (quarterTurn) 1f / rotatedAspect else rotatedAspect, encoderAspect)
    }

    /**
     * Whether the preview quad has to be flipped in X.
     *
     * The mirror is a user choice and only ever applies to the front lens: the Camera2 stream that
     * reaches the OES texture is *not* mirrored by the HAL on the CM7, and the stock camera shows
     * that selfie preview unmirrored (head left stays left). Flipping it unconditionally is what
     * left the selfie preview inverted, so [mirrorFront] — the UI toggle — decides.
     *
     * The `SurfaceTexture` transform matrix cannot tell us that the stream is "already mirrored":
     * its upper-left 2x2 determinant is negative for a plain vertical flip as well, and a horizontal
     * mirror and a vertical flip are the same linear map up to a 180° rotation, so the sign cannot
     * distinguish them. Reading the determinant as "the texture mirrors" is what left the CM7
     * selfie preview unmirrored in Phase 4.
     */
    fun previewMirror(frontFacing: Boolean, mirrorFront: Boolean): Boolean =
        frontFacing && mirrorFront

    /**
     * `m = H · m`, where [h] is the row-major 3x3 perspective warp produced by
     * `QuaternionMath.homography`.
     *
     * The quad has `z = 0`, so only the x, y and w rows of [m] take part: the warp's third row
     * becomes the clip-space `w`, which is exactly what turns a flat quad into a homography warp
     * of the image (the fragment's texture coordinates are interpolated with perspective
     * correction). Collapsing the correction to a 2D shift + roll instead is what left the old
     * pan/roll approximation with perspective wobble at wide angles.
     */
    fun preMultiplyHomography(m: FloatArray, h: FloatArray) {
        for (column in 0 until 4) {
            val base = column * 4
            val x = m[base]
            val y = m[base + 1]
            val z = m[base + 2]
            val w = m[base + 3]
            m[base] = h[0] * x + h[1] * y + h[2] * w
            m[base + 1] = h[3] * x + h[4] * y + h[5] * w
            m[base + 2] = z
            m[base + 3] = h[6] * x + h[7] * y + h[8] * w
        }
    }

    /**
     * MVP = H · Rz(eisRoll) · T(eisPan) · S(zoom · cover · mirror) · Rz(-rotation).
     *
     * The sensor rotation is the right-most term, so it happens in the buffer's own frame, while
     * the cover scale, the front-camera mirror (`baseX` < 0) and the gyro-EIS warp stay in screen
     * space. [eisHomography] is pre-multiplied last, so the perspective correction is applied to
     * the frame as the viewer sees it.
     *
     * Pass `rotationDegrees = 0` when `SurfaceTexture.getTransformMatrix()` already delivers the
     * stream in display orientation (as on the TECNO CM7).
     */
    fun buildMvp(
        out: FloatArray,
        baseX: Float,
        baseY: Float,
        rotationDegrees: Int,
        eisRollDegrees: Float,
        eisPanX: Float,
        eisPanY: Float,
        zoom: Float,
        eisHomography: FloatArray? = null
    ) {
        setIdentity(out)
        if (eisRollDegrees != 0f) postRotateZ(out, eisRollDegrees)
        if (eisPanX != 0f || eisPanY != 0f) postTranslate(out, eisPanX, eisPanY)
        postScale(out, zoom * baseX, zoom * baseY)
        if (rotationDegrees != 0) postRotateZ(out, -rotationDegrees.toFloat())
        if (eisHomography != null) preMultiplyHomography(out, eisHomography)
    }

    /**
     * Expresses a content-space warp in the quad's surface frame: `out = L · h · L⁻¹` with
     * `L = S(baseX, baseY) · Rz(-rotationDegrees)`.
     *
     * The gyro homography is calibrated in the picture's own normalised coordinates (it depends on
     * the lens field of view), but the quad is then cover-scaled — anisotropically — and, for the
     * encoder, turned inside the landscape recorder surface ([encoderQuadRotation]). Conjugating by
     * `L` applies the same warp in surface space: the translation follows the mirror/rotation and
     * a portrait clip is not corrected sideways. The uniform crop zoom cancels out of the
     * conjugation, so it stays a plain `buildMvp` zoom.
     */
    fun scaleHomography(
        h: FloatArray,
        baseX: Float,
        baseY: Float,
        rotationDegrees: Float,
        out: FloatArray
    ) {
        val angle = Math.toRadians(rotationDegrees.toDouble())
        val c = cos(angle).toFloat()
        val s = sin(angle).toFloat()
        // L = S · Rz(-angle).
        val l00 = baseX * c
        val l01 = baseX * s
        val l10 = -baseY * s
        val l11 = baseY * c
        val det = l00 * l11 - l01 * l10
        val epsilon = 1e-6f
        if (kotlin.math.abs(det) < epsilon) {
            for (index in 0 until 9) out[index] = h[index]
            return
        }
        // M = h · adj(L); adj(L) = [[l11, -l01], [-l10, l00]].
        val m00 = h[0] * l11 - h[1] * l10
        val m01 = -h[0] * l01 + h[1] * l00
        val m02 = h[2] * det
        val m10 = h[3] * l11 - h[4] * l10
        val m11 = -h[3] * l01 + h[4] * l00
        val m12 = h[5] * det
        val m20 = h[6] * l11 - h[7] * l10
        val m21 = -h[6] * l01 + h[7] * l00
        val m22 = h[8] * det
        // out = L · M, then re-normalise so the warp matrix is well scaled again.
        val o0 = l00 * m00 + l01 * m10
        val o1 = l00 * m01 + l01 * m11
        val o2 = l00 * m02 + l01 * m12
        val o3 = l10 * m00 + l11 * m10
        val o4 = l10 * m01 + l11 * m11
        val o5 = l10 * m02 + l11 * m12
        val inverse = 1f / m22
        out[0] = o0 * inverse
        out[1] = o1 * inverse
        out[2] = o2 * inverse
        out[3] = o3 * inverse
        out[4] = o4 * inverse
        out[5] = o5 * inverse
        out[6] = m20 * inverse
        out[7] = m21 * inverse
        out[8] = 1f
    }

    /** Maps a quad vertex (NDC, z = 0) through [matrix]; used by the unit tests. */
    fun transform(matrix: FloatArray, x: Float, y: Float, out: FloatArray) {
        out[0] = matrix[0] * x + matrix[4] * y + matrix[12]
        out[1] = matrix[1] * x + matrix[5] * y + matrix[13]
    }

    /**
     * Like [transform] but with the perspective divide, i.e. what the rasteriser does with an
     * `eisHomography` in the matrix. A non-positive or near-zero `w` collapses to the origin.
     */
    fun transformProjective(matrix: FloatArray, x: Float, y: Float, out: FloatArray) {
        val w = matrix[3] * x + matrix[7] * y + matrix[15]
        val inverse = if (kotlin.math.abs(w) < 1e-6f) 0f else 1f / w
        out[0] = (matrix[0] * x + matrix[4] * y + matrix[12]) * inverse
        out[1] = (matrix[1] * x + matrix[5] * y + matrix[13]) * inverse
    }

    private fun setIdentity(m: FloatArray) {
        for (index in m.indices) m[index] = 0f
        m[0] = 1f
        m[5] = 1f
        m[10] = 1f
        m[15] = 1f
    }

    /** m = m · Rz(degrees). */
    private fun postRotateZ(m: FloatArray, degrees: Float) {
        val radians = Math.toRadians(degrees.toDouble())
        val c = cos(radians).toFloat()
        val s = sin(radians).toFloat()
        for (row in 0 until 4) {
            val x = m[row]
            val y = m[4 + row]
            m[row] = c * x + s * y
            m[4 + row] = -s * x + c * y
        }
    }

    /** m = m · T(x, y). */
    private fun postTranslate(m: FloatArray, x: Float, y: Float) {
        for (row in 0 until 4) {
            m[12 + row] += m[row] * x + m[4 + row] * y
        }
    }

    /** m = m · S(x, y). */
    private fun postScale(m: FloatArray, x: Float, y: Float) {
        for (row in 0 until 4) {
            m[row] *= x
            m[4 + row] *= y
        }
    }

    private const val DEFAULT_ASPECT = 16f / 9f

    /** Tangent of half of the ~65° long-side field of view of the CM7 lens. */
    const val DEFAULT_TAN_HALF_LONG_SIDE = 0.637f
}
