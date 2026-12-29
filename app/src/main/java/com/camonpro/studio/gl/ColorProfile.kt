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
 * @param toneMap `0..1` blend towards the real-time HDR tone-map curve (see `ColorShaders`), which
 *   lifts the toe and compresses the shoulder before the contrast stage. 0 leaves the frame alone.
 * @param vignette `0..1` radial falloff applied in screen space; 0 leaves the corners untouched.
 * @param denoise `0..1` shadow-only edge-preserving denoise strength (see `ColorShaders`); 0
 *   disables the extra taps entirely.
 */
data class ColorGrade(
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val lift: Float = 0f,
    val gain: Float = 1f,
    val warmth: Float = 0f,
    val skinProtect: Float = 0f,
    val highlightSoftness: Float = 0f,
    val shadowDepth: Float = 0f,
    val toneMap: Float = 0f,
    val vignette: Float = 0f,
    val denoise: Float = 0f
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
            shadowDepth = -0.012f,
            denoise = 0.30f
        )
    ),
    IPHONE_RICH(
        label = "iPhone Rich",
        chipLabel = "RICH",
        description = "Kontras kaya, warna pop, putih bersih — highlight tetap aman",
        grade = ColorGrade(
            contrast = 1.12f,
            saturation = 1.08f,
            lift = 0.003f,
            gain = 1.04f,
            warmth = 0.22f,
            skinProtect = 1.0f,
            highlightSoftness = 0.4f,
            shadowDepth = -0.008f,
            denoise = 0.50f
        )
    ),
    CINEMATIC(
        label = "Cinematic",
        chipLabel = "CINEMA",
        description = "Look filmis: kontras dalam, saturasi terkendali, hangat halus",
        grade = ColorGrade(
            contrast = 1.22f,
            saturation = 0.94f,
            lift = 0.004f,
            gain = 0.99f,
            warmth = 0.18f,
            skinProtect = 0.8f,
            highlightSoftness = 0.3f,
            shadowDepth = -0.022f,
            denoise = 0.35f
        )
    ),
    HDR(
        label = "HDR",
        chipLabel = "HDR",
        description = "Tone-mapping real-time: shadow terangkat, highlight aman, warna hidup",
        grade = ColorGrade(
            contrast = 1.08f,
            saturation = 1.08f,
            lift = 0f,
            gain = 1f,
            warmth = 0.06f,
            skinProtect = 0.5f,
            highlightSoftness = 0.2f,
            shadowDepth = 0f,
            // Full-strength tone mapping doubles the shadow slope, so hold it just under 1 and let
            // the denoise handle the 8-bit grain instead of amplifying it.
            toneMap = 0.88f,
            denoise = 0.60f
        )
    ),
    PURA_80(
        label = "Pura 80",
        chipLabel = "PURA 80",
        description = "XMAGE: warna kaya dan bersih, shadow terangkat, highlight aman, kulit hangat natural",
        grade = ColorGrade(
            contrast = 1.09f,
            saturation = 1.07f,
            lift = 0.008f,
            gain = 1.01f,
            warmth = 0.09f,
            skinProtect = 0.9f,
            highlightSoftness = 0.5f,
            shadowDepth = 0.010f,
            toneMap = 0.34f,
            vignette = 0f,
            denoise = 0.55f
        )
    ),
    LEICA_AUTH(
        label = "Leica Authentic",
        chipLabel = "LEICA AUTH",
        description = "Leica Authentic: kontras dalam, shadow pekat, saturasi terkendali, hangat klasik",
        grade = ColorGrade(
            contrast = 1.19f,
            saturation = 0.96f,
            lift = 0.004f,
            gain = 0.98f,
            warmth = 0.15f,
            skinProtect = 0.7f,
            highlightSoftness = 0.28f,
            shadowDepth = -0.026f,
            toneMap = 0f,
            vignette = 0.18f,
            denoise = 0.40f
        )
    ),
    LEICA_VIB(
        label = "Leica Vibrant",
        chipLabel = "LEICA VIB",
        description = "Leica Vibrant: lebih terang dan hidup, kontras halus, highlight lembut",
        grade = ColorGrade(
            contrast = 1.14f,
            saturation = 1.16f,
            lift = 0.006f,
            gain = 1.03f,
            warmth = 0.10f,
            skinProtect = 0.8f,
            highlightSoftness = 0.35f,
            shadowDepth = -0.010f,
            toneMap = 0.15f,
            vignette = 0.08f,
            denoise = 0.45f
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
            shadowDepth = 0.008f,
            denoise = 0.35f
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
            shadowDepth = 0.012f,
            denoise = 0.30f
        )
    );

    companion object {
        fun byName(name: String?): ColorProfile =
            entries.firstOrNull { it.name == name } ?: NATURAL
    }
}
