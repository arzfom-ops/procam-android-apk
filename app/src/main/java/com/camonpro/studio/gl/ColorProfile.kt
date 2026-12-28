package com.camonpro.studio.gl

/**
 * Numbers a single GLSL program receives as uniforms; see [ColorShaders.FRAGMENT].
 *
 * @param contrast pivot-relative S-curve strength around mid grey (1.0 keeps the frame as-is).
 * @param saturation chroma multiplier applied around the luma of the pixel.
 * @param lift black level offset — flat/log profiles lift blacks on purpose.
 * @param gain white point multiplier — flat/log profiles pull highlights down.
 * @param warmth red/blue balance in `[-1, 1]`; positive values push the frame golden.
 * @param skinProtect `0..1` hue-selective guard that keeps faces away from contrast/saturation.
 * @param highlightSoftness `0..1` soft-knee shoulder applied above ~0.72 luma.
 * @param shadowDepth negative values deepen shadows, positive values lift them.
 */
data class ColorGrade(
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val lift: Float = 0f,
    val gain: Float = 1f,
    val warmth: Float = 0f,
    val skinProtect: Float = 0f,
    val highlightSoftness: Float = 0f,
    val shadowDepth: Float = 0f
)

/**
 * Colour science presets graded on the GPU by [CameraGlRenderer]. The same program runs for the
 * on-screen preview and for the frames handed to `MediaRecorder`, so what the user sees is what
 * gets recorded.
 */
enum class ColorProfile(
    val label: String,
    val chipLabel: String,
    val description: String,
    val grade: ColorGrade
) {
    NATURAL(
        label = "Natural",
        chipLabel = "NATURAL",
        description = "Warna bersih, over-sharpening ditekan, highlight roll-off lembut",
        grade = ColorGrade(
            contrast = 1.06f,
            saturation = 1.03f,
            lift = 0f,
            gain = 1.0f,
            warmth = 0f,
            skinProtect = 0.35f,
            highlightSoftness = 0.35f,
            shadowDepth = -0.012f
        )
    ),
    IPHONE_RICH(
        label = "iPhone Rich",
        chipLabel = "RICH",
        description = "Kontras kaya, bayangan sedikit dalam, warna kulit tetap dijaga",
        grade = ColorGrade(
            contrast = 1.14f,
            saturation = 1.07f,
            lift = 0f,
            gain = 1.0f,
            warmth = 0.25f,
            skinProtect = 1.0f,
            highlightSoftness = 0.3f,
            shadowDepth = -0.018f
        )
    ),
    WARM(
        label = "Warm Golden",
        chipLabel = "WARM",
        description = "Nuansa keemasan untuk golden hour dan vlogging",
        grade = ColorGrade(
            contrast = 1.05f,
            saturation = 1.05f,
            lift = 0.008f,
            gain = 1.0f,
            warmth = 0.9f,
            skinProtect = 0.6f,
            highlightSoftness = 0.35f,
            shadowDepth = 0.008f
        )
    ),
    FLAT_LOG(
        label = "Flat Log",
        chipLabel = "LOG",
        description = "Kontras/saturasi rendah, black lift — aman untuk color grading lanjutan",
        grade = ColorGrade(
            contrast = 0.74f,
            saturation = 0.68f,
            lift = 0.075f,
            gain = 0.86f,
            warmth = 0f,
            skinProtect = 0f,
            highlightSoftness = 0.55f,
            shadowDepth = 0.012f
        )
    );

    companion object {
        fun byName(name: String?): ColorProfile =
            entries.firstOrNull { it.name == name } ?: NATURAL
    }
}
