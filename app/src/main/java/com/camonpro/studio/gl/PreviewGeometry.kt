package com.camonpro.studio.gl

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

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
     * True when `SurfaceTexture.getTransformMatrix()` already reflects the stream horizontally.
     *
     * The transform matrix is a 2D affine map of the texture coordinates, so its upper-left 2x2
     * determinant is the signed area scale: a reflection flips the sign. Some devices (the TECNO
     * CM7 front lens) hand the front stream over already mirrored here, which is exactly the
     * mirroring `CameraGlRenderer` used to apply a second time.
     */
    fun texMatrixMirrors(texMatrix: FloatArray): Boolean =
        texMatrix[0] * texMatrix[5] - texMatrix[1] * texMatrix[4] < 0f

    /**
     * Whether the quad still has to be flipped in X to reach the requested mirror state.
     *
     * A reflection in the texture (see [texMatrixMirrors]) and a reflection on the quad cancel out,
     * so the two are compared instead of added: the result is a picture mirrored exactly once when
     * [requestedMirror] is true and never mirrored when it is false.
     */
    fun mirrorInMvp(requestedMirror: Boolean, texMatrixMirrors: Boolean): Boolean =
        requestedMirror != texMatrixMirrors

    /**
     * Clamps `[rollDeg, panX, panY]` (see `GyroStabilizer.readOffset`) to the slack the digital
     * crop leaves. The quad is scaled by [cropZoom], rotated by the roll and then translated, so
     * the picture still covers NDC [-1, 1] only while
     * `cropZoom · (|cos| + |sin|) ≥ 1 + |pan|`; anything larger would expose a black edge.
     */
    fun clampStabilizerOffset(
        out: FloatArray,
        cropZoom: Float,
        maxRollDeg: Float,
        maxPan: Float
    ) {
        if (cropZoom <= 1f) {
            out.fill(0f)
            return
        }
        val rollLimit = minOf(maxRollDeg, maxRollForCrop(cropZoom))
        val roll = out[0].coerceIn(-rollLimit, rollLimit)
        val extent = abs(cos(Math.toRadians(roll.toDouble()))).toFloat() +
            abs(sin(Math.toRadians(roll.toDouble()))).toFloat()
        val panLimit = minOf(maxPan, cropZoom * extent - 1f).coerceAtLeast(0f)
        out[0] = roll
        out[1] = out[1].coerceIn(-panLimit, panLimit)
        out[2] = out[2].coerceIn(-panLimit, panLimit)
    }

    /** Largest |roll| a crop of [cropZoom] can absorb: `cos θ + sin θ = cropZoom` below 45°. */
    fun maxRollForCrop(cropZoom: Float): Float {
        if (cropZoom <= 1f) return 0f
        val ratio = (cropZoom / SQRT_2).coerceIn(0f, 1f)
        return Math.toDegrees(asin(ratio.toDouble())).toFloat() - 45f
    }

    /**
     * MVP = Rz(eisRoll) · T(eisPan) · S(zoom · cover · mirror) · Rz(-rotation).
     *
     * The sensor rotation is the right-most term, so it happens in the buffer's own frame, while
     * the cover scale, the front-camera mirror (`baseX` < 0) and the gyro-EIS offsets stay in
     * screen space.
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
        zoom: Float
    ) {
        setIdentity(out)
        if (eisRollDegrees != 0f) postRotateZ(out, eisRollDegrees)
        if (eisPanX != 0f || eisPanY != 0f) postTranslate(out, eisPanX, eisPanY)
        postScale(out, zoom * baseX, zoom * baseY)
        if (rotationDegrees != 0) postRotateZ(out, -rotationDegrees.toFloat())
    }

    /** Maps a quad vertex (NDC, z = 0) through [matrix]; used by the unit tests. */
    fun transform(matrix: FloatArray, x: Float, y: Float, out: FloatArray) {
        out[0] = matrix[0] * x + matrix[4] * y + matrix[12]
        out[1] = matrix[1] * x + matrix[5] * y + matrix[13]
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

    /** Diagonal of a unit square: `cos 45° = sin 45°`, the largest roll a crop can absorb. */
    private val SQRT_2 = sqrt(2f)
}
