package com.camonpro.studio.camera

/**
 * Stabilisation layers exposed in the UI.
 *
 * [OFF] removes every stabilisation request; [OIS] only asks the lens for optical stabilisation;
 * [SMOOTH] is the HyperSmooth-like mode: hardware OIS (when the lens has it) plus the software
 * gyro-EIS crop applied in `CameraGlRenderer`.
 */
enum class StabilizationMode(val label: String, val chipLabel: String) {
    OFF("Stabilisasi off", "OFF"),
    OIS("OIS hardware", "OIS"),
    SMOOTH("Smooth+ (OIS + Gyro-EIS)", "SMOOTH+");

    companion object {
        fun byName(name: String?): StabilizationMode =
            entries.firstOrNull { it.name == name } ?: OIS
    }
}

/** Which preview/record pipeline the controller is currently running. */
enum class PreviewPipeline {
    /** Camera2 → OES SurfaceTexture → GLSL → preview + encoder. */
    GL,

    /** Camera2 writes straight into the TextureView surface, no colour grading. */
    DIRECT
}
