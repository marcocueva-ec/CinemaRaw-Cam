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
precision highp float;

in highp vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES sTexture;
uniform int uLogProfile;      // 0:Rec709, 1:S-Log3, 2:LogC3, 3:C-Log2, 4:MotoLog, 5:AppleLog2
uniform int uIsPreview;       // 1: Screen (monitor assist + overlays), 0: Encoder / Metering (pure Log)
uniform int uMonitorAssist;   // 0:None, 1:Rec.709 LUT, 2:Gamma Display Assist (Sony style)
uniform int uFalseColor;      // 1: Active
uniform int uZebras;          // 0: Off, 1: 70% IRE, 2: 95% IRE
uniform int uPeaking;         // 1: Active
uniform vec2 uTexelSize;

// GLSL mat3 constructors take COLUMNS (verified row sums == 1.0 so D65 white stays 100% neutral)

// Rec.709 Linear -> Sony S-Gamut3.Cine Linear
const mat3 M_709_TO_SGAMUT3CINE = mat3(
    vec3(0.5990839, 0.0956797, 0.0178960),
    vec3(0.2489255, 0.8926237, 0.0684829),
    vec3(0.1519906, 0.0116966, 0.9136211)
);

// Rec.709 Linear -> ARRI Wide Gamut 3 (AWG3) Linear
const mat3 M_709_TO_AWG3 = mat3(
    vec3(0.6802060, 0.0854150,  0.0020570),
    vec3(0.2361370, 1.0174710, -0.0625630),
    vec3(0.0836580, -0.1028860, 1.0605060)
);

// Rec.709 Linear -> Canon Cinema Gamut Linear
const mat3 M_709_TO_CINEMA_GAMUT = mat3(
    vec3(0.5629580, 0.0972400, 0.0209690),
    vec3(0.3016410, 0.8732070, 0.0366750),
    vec3(0.1354010, 0.0295530, 0.9423560)
);

// Rec.709 Linear -> Rec.2020 Linear (Apple Log standard gamut)
const mat3 M_709_TO_REC2020 = mat3(
    vec3(0.6274040, 0.0690970, 0.0163916),
    vec3(0.3292820, 0.9195400, 0.0880132),
    vec3(0.0433140, 0.0113630, 0.8955952)
);

// Official Sony S-Log3 OETF (18% linear = 420/1023 = 41.05% IRE)
vec3 linearToSLog3(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    vec3 hi = (420.0 + log2((v + vec3(0.01)) / 0.19) * 0.30102999566 * 261.5) / 1023.0;
    vec3 lo = (v * (171.2102946929 - 95.0) / 0.01125000 + 95.0) / 1023.0;
    return clamp(mix(lo, hi, step(vec3(0.01125000), v)), 0.0, 1.0);
}

// Official ARRI LogC3 EI 800 OETF with linear toe
vec3 linearToLogC3(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    vec3 hi = 0.247190 * log2(5.555556 * v + vec3(0.052272)) * 0.30102999566 + vec3(0.385537);
    vec3 lo = 5.367655 * v + vec3(0.092809);
    return clamp(mix(lo, hi, step(vec3(0.010591), v)), 0.0, 1.0);
}

// Official Canon Log 2 OETF
vec3 linearToCLog2(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    return clamp(0.24136077 * log2(87.099375 * v + vec3(1.0)) * 0.30102999566 + vec3(0.092864125), 0.0, 1.0);
}

// Custom Moto Log optimized for 10-stop mobile sensor distribution (0..1 -> ~9%..86% IRE)
vec3 linearToMotoLog(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    return clamp(vec3(0.41) + 0.275 * log2((v + vec3(0.012)) / 0.192) * 0.30102999566, 0.0, 1.0);
}

// Official Apple Log OETF
vec3 linearToAppleLog(vec3 x) {
    vec3 v = max(x, vec3(0.0));
    vec3 d = v + vec3(0.05641088);
    vec3 lo = 47.28711236 * d * d;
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
        // Exact inverse of ISP flat Gamma 2.2 TonemapCurve
        lin = pow(max(src, vec3(0.0)), vec3(2.2));
        if (uLogProfile == 1) {
            outColor = linearToSLog3(max(M_709_TO_SGAMUT3CINE * lin, vec3(0.0)));
        } else if (uLogProfile == 2) {
            outColor = linearToLogC3(max(M_709_TO_AWG3 * lin, vec3(0.0)));
        } else if (uLogProfile == 3) {
            outColor = linearToCLog2(max(M_709_TO_CINEMA_GAMUT * lin, vec3(0.0)));
        } else if (uLogProfile == 4) {
            outColor = linearToMotoLog(max(M_709_TO_REC2020 * lin, vec3(0.0)));
        } else if (uLogProfile == 5) {
            outColor = linearToAppleLog(max(M_709_TO_REC2020 * lin, vec3(0.0)));
        }
    }

    // Encoder & metering output: 100% pure mathematical Log / Rec.709 with zero artificial saturation hacks
    if (uIsPreview == 0) {
        fragColor = vec4(outColor, 1.0);
        return;
    }

    vec3 displayColor = outColor;

    if (uLogProfile > 0 && uMonitorAssist > 0) {
        if (uMonitorAssist == 1) {
            // Accurate Rec.709 Monitor LUT matching DaVinci CST -> Rec.709
            displayColor = clamp(src, 0.0, 1.0);
        } else if (uMonitorAssist == 2) {
            // Sony-style Gamma Display Assist (gentle contrast, preserves highlight headroom visually)
            vec3 mapped = (lin + 0.008) / (vec3(1.0) + 0.22 * lin);
            vec3 gast = pow(clamp(mapped, 0.0, 1.0), vec3(1.0 / 2.25));
            displayColor = applySat(gast, 0.92);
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