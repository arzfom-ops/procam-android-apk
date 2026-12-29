package com.camonpro.studio.gl

/**
 * GLSL ES 2.0 sources for the colour engine.
 *
 * A single program is compiled once ([CameraGlRenderer]); the look is switched by uniforms so a
 * colour-profile change never triggers a shader recompile. The geometry matrix carries the
 * cover-fit preview scaling, the front-camera mirror and the gyro-EIS perspective warp, which keeps
 * `onDrawFrame` free of allocations. The multi-tap stages are the shadow-only denoise (eight
 * luma-weighted taps that fade out on edges and above ~0.38 luma) and, for the hidden ultrawide
 * lens only, a four-tap contrast-adaptive sharpen — both gated by a uniform, so the main lens never
 * pays for them.
 */
object ColorShaders {

    const val VERTEX = """
        uniform mat4 uMvp;
        uniform mat4 uTexMatrix;
        attribute vec2 aPosition;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        varying vec2 vScreen;

        void main() {
            gl_Position = uMvp * vec4(aPosition, 0.0, 1.0);
            vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            // Quad NDC, i.e. frame space: the vignette must follow the frame, not the (possibly
            // rotated) sensor texture.
            vScreen = aPosition;
        }
    """

    const val FRAGMENT = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;

        varying vec2 vTexCoord;
        varying vec2 vScreen;

        uniform samplerExternalOES uTexture;
        uniform float uContrast;
        uniform float uSaturation;
        uniform float uLift;
        uniform float uGain;
        uniform vec3 uWhiteBalance;
        uniform float uSkinProtect;
        uniform float uHighlightSoftness;
        uniform float uShadowDepth;
        uniform float uToneMap;
        uniform float uVignette;
        uniform float uDenoise;
        // 1.0 while the hidden ultrawide sensor is the active lens (see CameraGlRenderer): it turns
        // on the CAS sharpen, the stronger shadow denoise and the micro-contrast/saturation match.
        uniform float uIsUltrawide;
        // One texel step in texcoord space, already multiplied by the SurfaceTexture transform so
        // the 3x3 neighbourhood follows a rotated/flipped camera buffer.
        uniform vec2 uTexelX;
        uniform vec2 uTexelY;

        const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

        // Slope the HDR curve keeps at black; the shoulder keeps 1 / (1 + HDR_SHOULDER) of it at
        // white, which is what protects the highlights.
        const float HDR_SHOULDER = 1.4;

        // Luma difference (0..1) at which a neighbour stops contributing to the denoise. 8.0 means
        // a ~0.125 luma step: grain inside the noise band is averaged, a real edge is not.
        const float DENOISE_EDGE = 8.0;

        // The ultrawide sensor is smaller, so the same scene arrives softer and noisier: the
        // denoise gets 50% more strength and reaches further up the luma range.
        const float ULTRAWIDE_DENOISE_GAIN = 0.5;
        const float ULTRAWIDE_SHADOW_TOP = 0.50;

        // Sharpen amount for the ultrawide; the CAS-style adaptation below keeps it from ringing.
        const float ULTRAWIDE_SHARPNESS = 0.55;

        // Normalised Reinhard: monotone, f(0) = 0, f(1) = 1, so white stays white while the toe
        // is lifted (slope 1 + HDR_SHOULDER) and the shoulder compressed (1 / (1 + HDR_SHOULDER)).
        // One divide per pixel and no exp/log, so the HDR look runs on the same RGBA8 path as every
        // other profile — 4K30 included — without 10-bit EGL or HEVC.
        vec3 toneMap(vec3 color, float strength) {
            vec3 mapped = color * (1.0 + HDR_SHOULDER) / (vec3(1.0) + color * HDR_SHOULDER);
            return mix(color, mapped, strength);
        }

        // Soft shoulder: compresses everything above 0.72 with a slope that flattens
        // progressively, which is what stops clipped highlights from looking digital.
        vec3 shoulder(vec3 color, float strength) {
            vec3 knee = vec3(0.72);
            vec3 over = max(color - knee, vec3(0.0));
            vec3 rolled = knee + over / (vec3(1.0) + over * (1.6 + 2.4 * strength));
            return mix(color, rolled, strength);
        }

        // One tap of the edge-preserving 3x3: spatial weight of a cross tap is 1, of a diagonal
        // 0.7, scaled down to zero as the neighbour's luma diverges from the centre. A rational
        // falloff instead of exp() keeps the whole pass at eight multiply-adds per pixel.
        vec3 bilateralTap(
            vec2 offset,
            float spatial,
            vec3 center,
            float centerLuma,
            inout float weightSum
        ) {
            vec3 sampled = texture2D(uTexture, vTexCoord + offset).rgb;
            float diff = abs(dot(sampled, LUMA) - centerLuma);
            float weight = spatial * max(0.0, 1.0 - diff * DENOISE_EDGE);
            weightSum += weight;
            return sampled * weight;
        }

        // Shadow-only luma-weighted bilateral: fine sensor grain in flat dark areas is averaged,
        // while edges (large luma steps) keep their weight near zero, so 4K detail stays crisp.
        vec3 denoiseShadows(vec3 center, float centerLuma) {
            float weightSum = 1.0;
            vec3 sum = center;
            sum += bilateralTap(uTexelX, 1.0, center, centerLuma, weightSum);
            sum += bilateralTap(-uTexelX, 1.0, center, centerLuma, weightSum);
            sum += bilateralTap(uTexelY, 1.0, center, centerLuma, weightSum);
            sum += bilateralTap(-uTexelY, 1.0, center, centerLuma, weightSum);
            sum += bilateralTap(uTexelX + uTexelY, 0.7, center, centerLuma, weightSum);
            sum += bilateralTap(uTexelX - uTexelY, 0.7, center, centerLuma, weightSum);
            sum += bilateralTap(-uTexelX + uTexelY, 0.7, center, centerLuma, weightSum);
            sum += bilateralTap(-uTexelX - uTexelY, 0.7, center, centerLuma, weightSum);
            return sum / weightSum;
        }

        // Contrast Adaptive Sharpening, reduced to the four cross taps that matter at 4K: the
        // sharpening amount follows the local contrast range. A flat area gets the full amount, a
        // hard edge almost none, which is what restores edge detail on the small ultrawide sensor
        // without the white halo a fixed unsharp mask leaves behind.
        vec3 contrastAdaptiveSharpen(vec3 center, float sharpness) {
            vec3 north = texture2D(uTexture, vTexCoord + uTexelY).rgb;
            vec3 south = texture2D(uTexture, vTexCoord - uTexelY).rgb;
            vec3 east = texture2D(uTexture, vTexCoord + uTexelX).rgb;
            vec3 west = texture2D(uTexture, vTexCoord - uTexelX).rgb;
            float ln = dot(north, LUMA);
            float ls = dot(south, LUMA);
            float le = dot(east, LUMA);
            float lw = dot(west, LUMA);
            float lowest = min(min(ln, ls), min(le, lw));
            float highest = max(max(ln, ls), max(le, lw));
            float range = max(highest - lowest, 1e-4);
            // Headroom to both black and white limits the amplitude as well, so a nearly clipped
            // area is not pushed over the edge.
            float headroom = min(lowest, 1.0 - highest);
            float adapt = clamp(headroom / range, 0.0, 1.0);
            vec3 blurred = (north + south + east + west) * 0.25;
            return center + (center - blurred) * (sharpness * adapt);
        }

        void main() {
            vec3 raw = max(texture2D(uTexture, vTexCoord).rgb, vec3(0.0));
            vec3 color = raw;
            float rawLuma = dot(raw, LUMA);
            float ultrawide = step(0.5, uIsUltrawide);
            // Denoise before the grade lifts the toe: the shadow lift must not amplify grain that
            // is still in the frame. Full strength below ~0.08 luma, gone by ~0.38 (0.50 on the
            // ultrawide, whose smaller pixels are noisier further up the tonal range).
            float denoise = clamp(uDenoise * (1.0 + ULTRAWIDE_DENOISE_GAIN * ultrawide), 0.0, 1.0);
            if (denoise > 0.0) {
                float shadow = 1.0 - smoothstep(0.08, mix(0.38, ULTRAWIDE_SHADOW_TOP, ultrawide), rawLuma);
                if (shadow > 0.0) {
                    color = mix(raw, denoiseShadows(raw, rawLuma), denoise * shadow);
                }
            }
            if (ultrawide > 0.5) {
                color = contrastAdaptiveSharpen(color, ULTRAWIDE_SHARPNESS);
            }
            color *= uWhiteBalance;
            color = toneMap(color, uToneMap);

            float luma = dot(color, LUMA);
            // Approximate skin mask: red-dominant mid tones.
            float skin = clamp((color.r - color.b) * 2.2, 0.0, 1.0)
                       * clamp(1.0 - abs(luma - 0.55) * 1.6, 0.0, 1.0)
                       * uSkinProtect;

            // Micro-contrast match: +6% mid-tone contrast on the ultrawide so the 0.6x feed has the
            // same bite as the 1x lens instead of looking flat next to it.
            float contrast = mix(uContrast, 1.0, skin * 0.6) * (1.0 + 0.06 * ultrawide);
            color = (color - vec3(0.5)) * contrast + vec3(0.5);

            color += vec3(uShadowDepth * (1.0 - smoothstep(0.0, 0.45, luma)));
            color = shoulder(color, uHighlightSoftness);

            float postLuma = dot(max(color, vec3(0.0)), LUMA);
            // +4% saturation on the ultrawide: the smaller sensor renders the same scene a little
            // flatter, and this is the cheapest way to keep a profile looking identical on both.
            float saturation = uSaturation * (1.0 + 0.04 * ultrawide);
            color = mix(vec3(postLuma), color, saturation * (1.0 - 0.25 * skin));
            color = color * uGain + vec3(uLift);

            // Classic edge vignette: 0 leaves the frame alone, 1 darkens the corners by ~35 %.
            // Measured in frame space so a rotated sensor buffer still gets an even falloff.
            float radius = length(vScreen) * 0.70710678;
            color *= 1.0 - uVignette * 0.35 * smoothstep(0.45, 1.0, radius);

            gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
        }
    """
}
