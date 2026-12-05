package com.cinemarawcam

object CinemaLogShader {
    const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec4 aPosition;
layout(location = 1) in vec4 aTexCoord;
uniform mat4 uTexMatrix;
out vec2 vTexCoord;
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
uniform int uLogProfile;      // 0:Rec709, 1:S-Log3, 2:LogC3, 3:C-Log2, 4:MotoLog, 5:AppleLog2
uniform int uIsPreview;       // 1: Screen (monitor assist + overlays), 0: Encoder / Histogram (pure Log)
uniform int uMonitorAssist;   // 0:None, 1:Rec.709 LUT, 2:Gamma Display Assist (Sony style)
uniform int uFalseColor;      // 1: Active
uniform int uZebras;          // 0: Off, 1: 70% IRE, 2: 95% IRE
uniform int uPeaking;         // 1: Active
uniform vec2 uTexelSize;

const mat3 M_709_TO_SGAMUT3CINE = mat3(
    0.5990839, 0.2489255, 0.1519906,
    0.0956797, 0.8926237, 0.0116966,
    0.0178960, 0.0684829, 0.9136211
);

const mat3 M_709_TO_APPLE_WIDE = mat3(
    0.6319200, 0.2788500, 0.0892300,
    0.0924500, 0.8542100, 0.0533400,
    0.0156400, 0.0721900, 0.9121700
);

vec3 linearToSLog3(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    vec3 hi = (420.0 + log2((v + vec3(0.01)) * 5.2631579) * 78.719344) * 0.0009775171;
    vec3 lo = (v * 6774.2484 + vec3(95.0)) * 0.0009775171;
    return clamp(mix(lo, hi, step(vec3(0.01125), v)), 0.0, 1.0);
}

vec3 linearToLogC3(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    return clamp(0.0744116 * log2(5.555556 * v + vec3(0.052272)) + vec3(0.385537), 0.0, 1.0);
}

vec3 linearToCLog2(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    return clamp(0.0726568 * log2(87.099375 * v + vec3(1.0)) + vec3(0.0928641), 0.0, 1.0);
}

vec3 linearToMotoLog(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    return clamp(vec3(0.41) + 0.0767626 * log2((v + vec3(0.015)) * 5.1282051), 0.0, 1.0);
}

vec3 linearToAppleLog2(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    vec3 d = v + vec3(0.05641088);
    vec3 lo = 47.287112 * d * d;
    vec3 hi = 0.08550479 * log2(v + vec3(0.00964052)) + vec3(0.69336945);
    return clamp(mix(lo, hi, step(vec3(0.01), v)), 0.0, 1.0);
}

vec3 applySat(vec3 rgb, float sat) {
    float l = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    return clamp(mix(vec3(l), rgb, sat), 0.0, 1.0);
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
    vec3 outColor = src;
    vec3 lin = vec3(0.0);

    if (uLogProfile > 0) {
        lin = pow(max(src, vec3(0.0001)), vec3(2.2));
        if (uLogProfile == 1) {
            outColor = applySat(linearToSLog3(M_709_TO_SGAMUT3CINE * lin), 0.68);
        } else if (uLogProfile == 2) {
            outColor = applySat(linearToLogC3(lin), 0.66);
        } else if (uLogProfile == 3) {
            outColor = applySat(linearToCLog2(lin), 0.66);
        } else if (uLogProfile == 4) {
            outColor = applySat(linearToMotoLog(lin), 0.74);
        } else if (uLogProfile == 5) {
            outColor = applySat(linearToAppleLog2(M_709_TO_APPLE_WIDE * lin), 0.62);
        }
    }

    if (uIsPreview == 0) {
        fragColor = vec4(outColor, 1.0);
        return;
    }

    vec3 displayColor = outColor;

    if (uLogProfile > 0 && uMonitorAssist > 0) {
        if (uMonitorAssist == 1) {
            vec3 mapped = (lin + 0.004) / (vec3(1.0) + 0.15 * lin);
            displayColor = pow(clamp(mapped, 0.0001, 1.0), vec3(0.454545));
        } else if (uMonitorAssist == 2) {
            vec3 mapped = (lin + 0.012) / (vec3(1.0) + 0.25 * lin);
            vec3 gast = pow(clamp(mapped, 0.0001, 1.0), vec3(0.444444));
            displayColor = applySat(gast, 0.90);
        }
    }

    if (uFalseColor == 1 || uZebras > 0) {
        float luma = dot(outColor, vec3(0.2126, 0.7152, 0.0722));
        if (uFalseColor == 1) {
            displayColor = getFalseColor(luma);
        }
        if (uZebras > 0) {
            float thresh = (uZebras == 1) ? 0.70 : 0.95;
            if (luma >= thresh) {
                float stripe = mod(gl_FragCoord.x + gl_FragCoord.y, 12.0);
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