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

        void main() {
            gl_Position = uMvp * vec4(aPosition, 0.0, 1.0);
            vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """

    const val FRAGMENT = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;

        varying vec2 vTexCoord;

        uniform samplerExternalOES uTexture;
        uniform float uContrast;
        uniform float uSaturation;
        uniform float uLift;
        uniform float uGain;
        uniform vec3 uWhiteBalance;
        uniform float uSkinProtect;
        uniform float uHighlightSoftness;
        uniform float uShadowDepth;

        const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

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
            gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
        }
    """
}
