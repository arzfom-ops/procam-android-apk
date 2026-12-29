package com.camonpro.studio.camera

/**
 * Stabilisation layers exposed in the UI.
 *
 * [OFF] removes every stabilisation request; [OIS] only asks the lens for optical stabilisation;
 * [SMOOTH] is the HyperSmooth-like mode: hardware OIS (when the lens has it) plus the software
 * gyro-EIS crop applied in `CameraGlRenderer`; [ACTION] is the aggressive variant for running and
 * handheld walking — the same two layers with a wider crop, stronger high-frequency damping,
 * horizon lock and a locked 30 fps range so AE cannot drop to a shutter that blurs motion.
 */
enum class StabilizationMode(val label: String, val chipLabel: String) {
    OFF("Stabilisasi off", "OFF"),
    OIS("OIS hardware", "OIS"),
    SMOOTH("Smooth+ (OIS + Gyro-EIS)", "SMOOTH+"),
    ACTION("Action (OIS + Gyro-EIS ekstrem)", "ACTION");

    /** True when the software gyro-EIS layer runs on top of the hardware stabilisation. */
    val usesGyroEis: Boolean
        get() = this == SMOOTH || this == ACTION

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
 * Tuning of the software gyro-EIS layer, read by [GyroStabilizer] (offset shaping) and by
 * `CameraGlRenderer` (crop slack + clamping).
 *
 * [cropZoom] is the digital crop the correction may move inside: 12% for SMOOTH+, 26% for ACTION so
 * heavy footstep impacts never pull a black edge into the frame. [springHz] > 0 selects the
 * spring-damper smoothing used by ACTION (a first-order low-pass otherwise), and [horizonLock] is
 * the fraction of the measured roll the frame is levelled by.
 *
 * [deadzoneDeg] / [deadzonePan] drop the residual below the threshold instead of correcting it, so
 * sensor noise cannot make the frame breathe. [panFollowSpeed] (rad/s) is the rate at which the
 * correction fades out to [panFollowFloor]: an intentional pan is followed, not fought, which is
 * what stops the picture from lagging behind the hand.
 */
data class StabilizerTuning(
    val rateTau: Float,
    val residualTau: Float,
    val smoothTau: Float,
    val springHz: Float,
    val damping: Float,
    val rollGain: Float,
    val panGain: Float,
    val maxRollDeg: Float,
    val maxPan: Float,
    val horizonLock: Float,
    val cropZoom: Float,
    val deadzoneDeg: Float,
    val deadzonePan: Float,
    val panFollowSpeed: Float,
    val panFollowFloor: Float
) {
    companion object {
        val SMOOTH = StabilizerTuning(
            rateTau = 0.12f,
            residualTau = 0.35f,
            smoothTau = 0.06f,
            springHz = 0f,
            damping = 0f,
            rollGain = 0.6f,
            panGain = 0.35f,
            maxRollDeg = 2.5f,
            maxPan = 0.035f,
            horizonLock = 0f,
            cropZoom = 1.12f,
            deadzoneDeg = 0.08f,
            deadzonePan = 0.0012f,
            panFollowSpeed = 1.6f,
            panFollowFloor = 0.25f
        )

        /**
         * Wider residual band (longer rate tau, shorter residual tau) so footstep jolts land in the
         * shake term, a 2.2 Hz critically damped spring instead of the low-pass, and a 0.8 horizon
         * lock that keeps the frame level while running.
         */
        val ACTION = StabilizerTuning(
            rateTau = 0.22f,
            residualTau = 0.18f,
            smoothTau = 0.12f,
            springHz = 2.2f,
            damping = 1.05f,
            rollGain = 0.85f,
            panGain = 0.6f,
            maxRollDeg = 4.5f,
            maxPan = 0.08f,
            horizonLock = 0.8f,
            cropZoom = 1.26f,
            deadzoneDeg = 0.12f,
            deadzonePan = 0.0018f,
            panFollowSpeed = 2.2f,
            panFollowFloor = 0.35f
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
            val base = if (mode == StabilizationMode.ACTION) ACTION else SMOOTH
            return when (assist) {
                StabilizerAssist.NONE -> base
                StabilizerAssist.OIS -> base.copy(
                    rollGain = base.rollGain * 0.75f,
                    panGain = base.panGain * 0.7f,
                    deadzoneDeg = base.deadzoneDeg * 1.4f,
                    deadzonePan = base.deadzonePan * 1.4f
                )
                StabilizerAssist.HARDWARE_PREVIEW -> base.copy(
                    rollGain = base.rollGain * 0.35f,
                    panGain = base.panGain * 0.25f,
                    deadzoneDeg = base.deadzoneDeg * 1.8f,
                    deadzonePan = base.deadzonePan * 1.8f,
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
