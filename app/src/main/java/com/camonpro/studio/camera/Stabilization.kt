package com.camonpro.studio.camera

/**
 * Stabilisation layers exposed in the UI.
 *
 * [OFF] removes every stabilisation request; [OIS] only asks the lens for optical stabilisation;
 * [SMOOTH] is the HyperSmooth-like mode: hardware OIS (when the lens has it) plus the *live* gyro-EIS
 * warp applied in `CameraGlRenderer`.
 *
 * [ACTION] is the offline variant for running and handheld walking. A live stabiliser has to guess
 * the future from the past, which is exactly what a footstep turns into wobble; so ACTION instead
 * records **raw, OIS-stabilised** frames (hardware stabilisation on, live warp off, locked fps range
 * so AE cannot pick a shutter that blurs) together with a high-rate gyro log, and
 * `VideoStabilizePostProcessor` warps the finished clip with a zero-phase 3D quaternion trajectory.
 * See `GyroPostProcessor` for why a forward-and-backward pass beats any causal filter.
 */
enum class StabilizationMode(val label: String, val chipLabel: String) {
    OFF("Stabilisasi off", "OFF"),
    OIS("OIS hardware", "OIS"),
    SMOOTH("Smooth+ (OIS + Gyro-EIS)", "SMOOTH+"),
    ACTION("Action (OIS + Gyro post-stab)", "ACTION");

    /** Live GPU warp in `CameraGlRenderer`; only SMOOTH still runs it. */
    val usesRealtimeGyroEis: Boolean
        get() = this == SMOOTH

    /** Records raw frames plus a gyro log and stabilises the clip after `MediaRecorder.stop()`. */
    val usesPostProcessStabilization: Boolean
        get() = this == ACTION

    /** Any gyro-based layer, live or offline; gates the fast-shutter hint and the UI hints. */
    val usesGyroEis: Boolean
        get() = usesRealtimeGyroEis || usesPostProcessStabilization

    companion object {
        fun byName(name: String?): StabilizationMode =
            entries.firstOrNull { it.name == name } ?: OIS
    }
}

/**
 * How much of the stabilisation the hardware already does, so the software gyro-EIS layer can back
 * off instead of fighting it. Two competing loops (HAL crop + gyro crop) are what reads as
 * rubber-banding while panning.
 */
enum class StabilizerAssist {
    /** No hardware layer: the software correction carries the whole stabilisation. */
    NONE,

    /** Optical stabilisation is on: it removes the high-frequency shake, the gyro trims the rest. */
    OIS,

    /** API 33 preview stabilization: the HAL already crops and shifts the stream. */
    HARDWARE_PREVIEW
}

/**
 * Tuning of the software gyro-EIS layer, read by [GyroStabilizer] (quaternion shaping) and by
 * `CameraGlRenderer` (crop slack).
 *
 * [cropZoom] is the digital crop the correction may move inside: 12% for SMOOTH+, 26% for ACTION so
 * heavy footstep impacts never pull a black edge into the frame. [smoothTau] is the SLERP time
 * constant of the target quaternion, [gain] the fraction of the measured correction that is applied,
 * and [horizonLock] the fraction of the measured roll the frame is levelled by in ACTION.
 *
 * [readoutOffsetMs] shifts the quaternion sample earlier than the frame timestamp: the sensor event
 * and the pixel read out of the sensor are not simultaneous (rolling-shutter readout plus pipeline
 * latency), so sampling `timestamp - readoutOffsetMs` lines the correction up with the content of
 * the frame instead of the content of the *next* one. 20–30 ms is the useful band.
 *
 * [deadzoneDeg] drops micro jitter below the threshold instead of correcting it, so sensor noise
 * cannot make the frame breathe. [panFollowSpeed] (rad/s) is the rate at which the correction fades
 * out to [panFollowFloor]: an intentional pan is followed, not fought, which is what stops the
 * picture from lagging behind the hand.
 */
data class StabilizerTuning(
    val rateTau: Float,
    val smoothTau: Float,
    val gain: Float,
    val horizonLock: Float,
    val cropZoom: Float,
    val deadzoneDeg: Float,
    val panFollowSpeed: Float,
    val panFollowFloor: Float,
    val readoutOffsetMs: Float
) {
    companion object {
        val SMOOTH = StabilizerTuning(
            rateTau = 0.12f,
            smoothTau = 0.06f,
            gain = 0.9f,
            horizonLock = 0f,
            cropZoom = 1.12f,
            deadzoneDeg = 0.05f,
            panFollowSpeed = 1.6f,
            panFollowFloor = 0.25f,
            readoutOffsetMs = 20f
        )

        /**
         * Wider crop and a longer SLERP time constant so footstep jolts are damped harder, a 0.8
         * horizon lock that keeps the frame level while running, and a later sample so the
         * correction is still aligned at 26% crop. It is the profile the offline pass sizes its
         * adaptive crop against (`GyroPostProcessor.MAX_CROP_ZOOM`).
         */
        val ACTION = StabilizerTuning(
            rateTau = 0.22f,
            smoothTau = 0.12f,
            gain = 1f,
            horizonLock = 0.8f,
            cropZoom = 1.26f,
            deadzoneDeg = 0.08f,
            panFollowSpeed = 2.2f,
            panFollowFloor = 0.35f,
            readoutOffsetMs = 25f
        )

        /**
         * Profile for [mode], softened by the hardware layer that is already running. A device that
         * stabilises the stream itself (preview stabilization) gets a much smaller software trim —
         * the crop stays, so a residual correction can never expose a black edge.
         */
        fun forMode(
            mode: StabilizationMode,
            assist: StabilizerAssist = StabilizerAssist.NONE
        ): StabilizerTuning {
            val base = if (mode.usesPostProcessStabilization) ACTION else SMOOTH
            return when (assist) {
                StabilizerAssist.NONE -> base
                StabilizerAssist.OIS -> base.copy(
                    gain = base.gain * 0.75f,
                    deadzoneDeg = base.deadzoneDeg * 1.4f
                )
                StabilizerAssist.HARDWARE_PREVIEW -> base.copy(
                    gain = base.gain * 0.35f,
                    deadzoneDeg = base.deadzoneDeg * 1.8f,
                    panFollowSpeed = base.panFollowSpeed * 0.7f
                )
            }
        }
    }
}

/**
 * Offset shaping shared by [GyroStabilizer] and the JVM tests, kept free of Android classes.
 *
 * The residual passes through a soft deadzone — micro jitter below the threshold is not a shake and
 * correcting it only makes the frame breathe — and is then scaled by a pan gate that fades the
 * correction out once the operator pans deliberately, so the picture follows the hand instead of
 * being pulled back.
 */
internal object StabilizerShaping {

    /** Values inside ±[threshold] collapse to 0; everything above keeps its full excursion. */
    fun deadzone(value: Float, threshold: Float): Float {
        if (threshold <= 0f) return value
        return when {
            value > threshold -> value - threshold
            value < -threshold -> value + threshold
            else -> 0f
        }
    }

    /**
     * 1 up to half of `panFollowSpeed` — ordinary handheld shake keeps the full correction — then
     * fading linearly to `panFollowFloor` at `panFollowSpeed`, so a deliberate pan is followed.
     */
    fun panGate(speed: Float, tuning: StabilizerTuning): Float {
        val limit = tuning.panFollowSpeed
        if (limit <= 0f) return 1f
        val fadeStart = limit * PAN_FADE_START
        if (speed <= fadeStart) return 1f
        val ratio = ((speed - fadeStart) / (limit - fadeStart)).coerceIn(0f, 1f)
        return 1f + (tuning.panFollowFloor - 1f) * ratio
    }

    /** Fraction of `panFollowSpeed` below which the correction is not reduced at all. */
    private const val PAN_FADE_START = 0.5f
}

/** Which preview/record pipeline the controller is currently running. */
enum class PreviewPipeline {
    /** Camera2 → OES SurfaceTexture → GLSL → preview + encoder. */
    GL,

    /** Camera2 writes straight into the TextureView surface, no colour grading. */
    DIRECT
}
