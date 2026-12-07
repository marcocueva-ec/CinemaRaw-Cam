package com.cinemarawcam

object CinemaLogShader {
    const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec4 aPosition;
layout(location = 1) in vec4 aTexCoord;
uniform mat4 uTexMatrix;
out highp vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = (uTexMatrix * aTexCoord).xy;
}
"""

    const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;

in highp vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES sTexture;
uniform int uLogProfile;      // 0:Rec709, 1:S-Log3, 2:AppleLog2, 3:MotoLog
uniform int uIsPreview;       // 0:Encoder/Metering (pure Log), 1:Preview (LUT+overlays), 2:Still (LUT clean)
uniform int uLut709;          // 1:Rec.709 Monitor LUT active
uniform int uFalseColor;      // 1:Active
uniform int uZebras;          // 0:Off, 1:70% IRE, 2:95% IRE
uniform int uPeaking;         // 1:Active (manual or MF assist)
uniform float uWbAB;          // -7.0 .. +7.0 (Blue <-> Amber)
uniform float uWbGM;          // -7.0 .. +7.0 (Magenta <-> Green)
uniform highp vec2 uTexelSize;

// GLSL mat3 constructors take COLUMNS (verified row sums == 1.0 so D65 white stays neutral)
const mat3 M_709_TO_SGAMUT3CINE = mat3(
    vec3(0.5990839, 0.0956797, 0.0178960),
    vec3(0.2489255, 0.8926237, 0.0684829),
    vec3(0.1519906, 0.0116966, 0.9136211)
);

const mat3 M_709_TO_REC2020 = mat3(
    vec3(0.6274040, 0.0690970, 0.0163916),
    vec3(0.3292820, 0.9195400, 0.0880132),
    vec3(0.0433140, 0.0113630, 0.8955952)
);

vec3 rec709ToLinear(vec3 c) {
    vec3 v = max(c, vec3(0.0001));
    vec3 lo = v * 0.222222;
    vec3 hi = pow((v + vec3(0.099)) * 0.909918, vec3(2.222222));
    return mix(lo, hi, step(vec3(0.081), v));
}

vec3 linearToSLog3(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    vec3 hi = vec3(0.410557) + log2((v + vec3(0.01)) * 5.263158) * 0.076949;
    vec3 lo = v * 6.62191 + vec3(0.092864);
    return clamp(mix(lo, hi, step(vec3(0.01125), v)), 0.0, 1.0);
}

vec3 linearToAppleLog(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    vec3 d = v + vec3(0.056411);
    vec3 lo = 47.28711 * d * d;
    vec3 hi = 0.085505 * log2(v + vec3(0.009641)) + vec3(0.693369);
    return clamp(mix(lo, hi, step(vec3(0.01), v)), 0.0, 1.0);
}

vec3 linearToMotoLog(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    return clamp(vec3(0.41) + 0.082783 * log2((v + vec3(0.012)) * 5.208333), 0.0, 1.0);
}

vec3 getFalseColor(float luma) {
    if (luma < 0.05) return vec3(0.45, 0.05, 0.65);
    if (luma < 0.12) return vec3(0.05, 0.25, 0.92);
    if (luma > 0.38 && luma < 0.44) return vec3(0.12, 0.82, 0.25);
    if (luma > 0.52 && luma < 0.58) return vec3(0.95, 0.60, 0.72);
    if (luma > 0.94) return vec3(1.0, 0.08, 0.08);
    return vec3(luma);
}

void main() {
    vec3 src = texture(sTexture, vTexCoord).rgb;

    // Fast path for 709 Monitor Preview: skip pow/log2/mat3 completely when FC & Zebras are off
    if (uIsPreview == 1 && uLogProfile > 0 && uLut709 == 1 && uFalseColor == 0 && uZebras == 0) {
        float rT = clamp(1.0 + uWbAB * 0.015 - uWbGM * 0.006, 0.80, 1.22);
        float gT = clamp(1.0 + uWbGM * 0.014, 0.80, 1.22);
        float bT = clamp(1.0 - uWbAB * 0.015 - uWbGM * 0.006, 0.80, 1.22);
        vec3 displayColor = clamp(src * vec3(rT, gT, bT), 0.0, 1.0);
        if (uPeaking == 1) {
            vec3 dx = texture(sTexture, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb -
                      texture(sTexture, vTexCoord - vec2(uTexelSize.x, 0.0)).rgb;
            vec3 dy = texture(sTexture, vTexCoord + vec2(0.0, uTexelSize.y)).rgb -
                      texture(sTexture, vTexCoord - vec2(0.0, uTexelSize.y)).rgb;
            if (length(dx) + length(dy) > 0.34) {
                displayColor = vec3(1.0, 0.15, 0.15);
            }
        }
        fragColor = vec4(displayColor, 1.0);
        return;
    }

    vec3 lin = rec709ToLinear(src);

    // Fine Sony-style A-B / G-M filter in linear light (encoder + stills + full preview)
    float rTint = clamp(1.0 + uWbAB * 0.032 - uWbGM * 0.012, 0.65, 1.45);
    float gTint = clamp(1.0 + uWbGM * 0.030, 0.65, 1.45);
    float bTint = clamp(1.0 - uWbAB * 0.032 - uWbGM * 0.012, 0.65, 1.45);
    lin = max(lin * vec3(rTint, gTint, bTint), vec3(0.0001));

    vec3 outColor = src;
    if (uLogProfile == 0) {
        outColor = clamp(pow(lin, vec3(0.454545)), 0.0, 1.0);
    } else if (uLogProfile == 1) {
        vec3 lifted = lin * 0.985 + vec3(0.004);
        outColor = linearToSLog3(max(M_709_TO_SGAMUT3CINE * lifted, vec3(0.0)));
    } else if (uLogProfile == 2) {
        outColor = linearToAppleLog(max(M_709_TO_REC2020 * lin, vec3(0.0)));
    } else if (uLogProfile == 3) {
        outColor = linearToMotoLog(max(M_709_TO_REC2020 * lin, vec3(0.0)));
    }

    if (uIsPreview == 0) {
        fragColor = vec4(outColor, 1.0);
        return;
    }

    vec3 displayColor = outColor;
    if (uLogProfile > 0 && uLut709 == 1) {
        displayColor = clamp(pow(lin, vec3(0.454545)), 0.0, 1.0);
    }

    if (uIsPreview == 2) {
        fragColor = vec4(displayColor, 1.0);
        return;
    }

    if (uFalseColor == 1 || uZebras > 0) {
        float luma = dot(outColor, vec3(0.2126, 0.7152, 0.0722));
        if (uFalseColor == 1) {
            displayColor = getFalseColor(luma);
        }
        if (uZebras > 0) {
            float thresh = (uZebras == 1) ? 0.70 : 0.95;
            if (luma >= thresh) {
                highp float stripe = mod(gl_FragCoord.x + gl_FragCoord.y, 12.0);
                if (stripe < 6.0) {
                    displayColor = vec3(1.0, 0.85, 0.05);
                }
            }
        }
    }

    if (uPeaking == 1) {
        vec3 dx = texture(sTexture, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb -
                  texture(sTexture, vTexCoord - vec2(uTexelSize.x, 0.0)).rgb;
        vec3 dy = texture(sTexture, vTexCoord + vec2(0.0, uTexelSize.y)).rgb -
                  texture(sTexture, vTexCoord - vec2(0.0, uTexelSize.y)).rgb;
        float edge = length(dx) + length(dy);
        if (edge > 0.34) {
            displayColor = vec3(1.0, 0.15, 0.15);
        }
    }

    fragColor = vec4(displayColor, 1.0);
}
"""
}