package com.camonpro.studio.camera

/**
 * Viewfinder / capture aspect ratio.
 *
 * [ratio] is the sensor aspect (width / height, landscape); [portraitRatio] is what the Compose
 * viewfinder container must use while the phone is held upright.
 */
enum class AspectRatio(val label: String, val ratio: Float) {
    RATIO_4_3("4:3", 4f / 3f),
    RATIO_16_9("16:9", 16f / 9f);

    /** Height / width, i.e. the ratio of a portrait viewfinder box. */
    val portraitRatio: Float
        get() = 1f / ratio

    companion object {
        /** Video is shot 16:9 by default; photos keep the 4:3 sensor aspect. */
        fun defaultFor(mode: CaptureMode): AspectRatio =
            if (mode == CaptureMode.VIDEO) RATIO_16_9 else RATIO_4_3
    }
}
