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
 * Tuning of the software gyro-EIS layer, read by [GyroStabilizer] (offset shaping) and by
 * `CameraGlRenderer` (crop slack + clamping).
 *
 * [cropZoom] is the digital crop the correction may move inside: 12% for SMOOTH+, 26% for ACTION so
 * heavy footstep impacts never pull a black edge into the frame. [springHz] > 0 selects the
 * spring-damper smoothing used by ACTION (a first-order low-pass otherwise), and [horizonLock] is
 * the fraction of the measured roll the frame is levelled by.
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
    val cropZoom: Float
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
            cropZoom = 1.12f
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
            cropZoom = 1.26f
        )

        fun forMode(mode: StabilizationMode): StabilizerTuning =
            if (mode == StabilizationMode.ACTION) ACTION else SMOOTH
    }
}

/** Which preview/record pipeline the controller is currently running. */
enum class PreviewPipeline {
    /** Camera2 → OES SurfaceTexture → GLSL → preview + encoder. */
    GL,

    /** Camera2 writes straight into the TextureView surface, no colour grading. */
    DIRECT
}
