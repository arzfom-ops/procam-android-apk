package com.camonpro.studio.gl

/**
 * GLSL ES 2.0 sources for the colour engine.
 *
 * A single program is compiled once ([CameraGlRenderer]); the look is switched by uniforms so a
 * colour-profile change never triggers a shader recompile. The geometry matrix carries the
 * cover-fit preview scaling, the front-camera mirror and the gyro-EIS crop/rotation, which keeps
 * `onDrawFrame` free of allocations.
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

        const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

        // Slope the HDR curve keeps at black; the shoulder keeps 1 / (1 + HDR_SHOULDER) of it at
        // white, which is what protects the highlights.
        const float HDR_SHOULDER = 1.4;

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

        void main() {
            vec3 color = max(texture2D(uTexture, vTexCoord).rgb, vec3(0.0));
            color *= uWhiteBalance;
            color = toneMap(color, uToneMap);

            float luma = dot(color, LUMA);
            // Approximate skin mask: red-dominant mid tones.
            float skin = clamp((color.r - color.b) * 2.2, 0.0, 1.0)
                       * clamp(1.0 - abs(luma - 0.55) * 1.6, 0.0, 1.0)
                       * uSkinProtect;

            float contrast = mix(uContrast, 1.0, skin * 0.6);
            color = (color - vec3(0.5)) * contrast + vec3(0.5);

            color += vec3(uShadowDepth * (1.0 - smoothstep(0.0, 0.45, luma)));
            color = shoulder(color, uHighlightSoftness);

            float postLuma = dot(max(color, vec3(0.0)), LUMA);
            color = mix(vec3(postLuma), color, uSaturation * (1.0 - 0.25 * skin));
            color = color * uGain + vec3(uLift);

            // Classic edge vignette: 0 leaves the frame alone, 1 darkens the corners by ~35 %.
            // Measured in frame space so a rotated sensor buffer still gets an even falloff.
            float radius = length(vScreen) * 0.70710678;
            color *= 1.0 - uVignette * 0.35 * smoothstep(0.45, 1.0, radius);

            gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
        }
    """
}
