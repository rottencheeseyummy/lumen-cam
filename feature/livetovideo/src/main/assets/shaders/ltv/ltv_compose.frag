#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uClipA;
uniform sampler2D uClipB;
uniform sampler2D uLut;
uniform sampler2D uCurve;
uniform sampler2D uOverlay;
uniform highp sampler3D uLut3D;

uniform vec4 uUvRectA;        // (scaleX, scaleY, offsetX, offsetY) for clip A crop/fit/KenBurns/stab
uniform vec4 uUvRectB;        // (scaleX, scaleY, offsetX, offsetY) for clip B
uniform vec2 uSrcTexelA;
uniform int uFillMode;        // 0 = crop, 1 = fit blur, 2 = fit solid
uniform vec3 uSolidColor;
uniform int uUpscaleSharpen;  // 1 = bicubic-style crisp upscale sharpening
uniform int uToneMapMode;     // 0 = SDR passthrough, 1 = HLG->SDR, 2 = PQ->SDR

// Transitions: 0=none, 1=crossfade, 2=dip black, 3=dip white, 4=slide, 5=zoom, 6=liquid glass morph
uniform int uTransitionType;
uniform float uTransitionT;   // 0 = pure A, 1 = pure B

// Colour Match (gain & offset per channel)
uniform vec3 uColorMatchGain;
uniform vec3 uColorMatchOffset;

// LumenCam Look uniforms (compatible with core:rendering LUTs & ToneCurve)
uniform int uBypassLook;      // 1 = Hold to compare (raw)
uniform float uLutMix;
uniform float uCurveOn;
uniform float uExposure;
uniform float uContrast;
uniform float uSaturation;
uniform float uWarmth;
uniform float uTint;
uniform float uVignette;

// Shared LUT Studio 3D LUT uniforms (same tetrahedral path as grade.frag)
uniform float uLut3DMix;
uniform float uLut3DSize;
uniform int uLut3DTetra;
uniform float uDither8Bit;

uniform int uHasOverlay;
uniform float uOverlayAlpha;

vec3 sampleSharp(sampler2D tex, vec2 uv, vec2 texel) {
    vec3 c = texture(tex, uv).rgb;
    if (uUpscaleSharpen == 0) return c;
    // Lanczos-like crisp unsharp mask for upscale-to-fill
    vec3 n = texture(tex, uv + vec2(0.0, -texel.y)).rgb;
    vec3 s = texture(tex, uv + vec2(0.0,  texel.y)).rgb;
    vec3 e = texture(tex, uv + vec2( texel.x, 0.0)).rgb;
    vec3 w = texture(tex, uv + vec2(-texel.x, 0.0)).rgb;
    vec3 blur = (n + s + e + w) * 0.25;
    return clamp(c + (c - blur) * 0.45, 0.0, 1.0);
}

vec3 sampleClip(sampler2D tex, vec2 uv, vec4 rect, vec2 texel) {
    vec2 mapped = (uv - 0.5) * rect.xy + 0.5 + rect.zw;
    bool inside = mapped.x >= 0.0 && mapped.x <= 1.0 && mapped.y >= 0.0 && mapped.y <= 1.0;
    if (inside || uFillMode == 0) {
        return sampleSharp(tex, clamp(mapped, 0.0, 1.0), texel);
    }
    if (uFillMode == 2) {
        return uSolidColor;
    }
    // Fit with blurred ambient backdrop
    vec2 bgUv = clamp((uv - 0.5) * min(rect.x, rect.y) + 0.5, 0.02, 0.98);
    vec3 acc = vec3(0.0);
    float rad = 0.018;
    acc += texture(tex, clamp(bgUv + vec2(-rad, -rad), 0.0, 1.0)).rgb;
    acc += texture(tex, clamp(bgUv + vec2( rad, -rad), 0.0, 1.0)).rgb;
    acc += texture(tex, clamp(bgUv + vec2(-rad,  rad), 0.0, 1.0)).rgb;
    acc += texture(tex, clamp(bgUv + vec2( rad,  rad), 0.0, 1.0)).rgb;
    acc += texture(tex, clamp(bgUv + vec2( 0.0, -rad * 1.4), 0.0, 1.0)).rgb;
    acc += texture(tex, clamp(bgUv + vec2( 0.0,  rad * 1.4), 0.0, 1.0)).rgb;
    acc += texture(tex, clamp(bgUv + vec2(-rad * 1.4, 0.0), 0.0, 1.0)).rgb;
    acc += texture(tex, clamp(bgUv + vec2( rad * 1.4, 0.0), 0.0, 1.0)).rgb;
    return (acc * 0.125) * 0.58;
}

vec3 toneMapHdrToSdr(vec3 c) {
    if (uToneMapMode == 0) return c;
    // ACES filmic rolloff for HLG / PQ -> SDR BT.709
    vec3 lin = pow(max(c, vec3(0.0)), vec3(uToneMapMode == 2 ? 2.4 : 2.0));
    vec3 mapped = (lin * (2.51 * lin + 0.03)) / (lin * (2.43 * lin + 0.59) + 0.14);
    return pow(clamp(mapped, 0.0, 1.0), vec3(1.0 / 2.2));
}

// 512x512 64^3 3D LUT lookup matching core:rendering LutTextureCache layout (8x8 tiles of 64x64)
vec3 applyLut(vec3 rgb) {
    vec3 c = clamp(rgb, 0.0, 1.0);
    float blue = c.b * 63.0;
    float z0 = floor(blue);
    float z1 = min(63.0, z0 + 1.0);
    float fz = blue - z0;

    float tx0 = mod(z0, 8.0);
    float ty0 = floor(z0 / 8.0);
    float tx1 = mod(z1, 8.0);
    float ty1 = floor(z1 / 8.0);

    vec2 uv0 = vec2((tx0 * 64.0 + c.r * 63.0 + 0.5) / 512.0, (ty0 * 64.0 + c.g * 63.0 + 0.5) / 512.0);
    vec2 uv1 = vec2((tx1 * 64.0 + c.r * 63.0 + 0.5) / 512.0, (ty1 * 64.0 + c.g * 63.0 + 0.5) / 512.0);

    vec3 s0 = texture(uLut, uv0).rgb;
    vec3 s1 = texture(uLut, uv1).rgb;
    return mix(s0, s1, fz);
}

vec3 applyLut3D(vec3 rgb) {
    vec3 c = clamp(rgb, 0.0, 1.0);
    if (uLut3DTetra == 0) {
        vec3 tc = (c * (uLut3DSize - 1.0) + 0.5) / max(uLut3DSize, 2.0);
        return texture(uLut3D, tc).rgb;
    }
    float maxIdx = max(uLut3DSize - 1.0, 1.0);
    vec3 scaled = c * maxIdx;
    ivec3 p0 = ivec3(floor(scaled));
    ivec3 p1 = min(p0 + ivec3(1), ivec3(int(maxIdx)));
    vec3 f = scaled - vec3(p0);
    vec3 c000 = texelFetch(uLut3D, p0, 0).rgb;
    vec3 c111 = texelFetch(uLut3D, p1, 0).rgb;
    if (f.r >= f.g) {
        if (f.g >= f.b) {
            vec3 c100 = texelFetch(uLut3D, ivec3(p1.r, p0.g, p0.b), 0).rgb;
            vec3 c110 = texelFetch(uLut3D, ivec3(p1.r, p1.g, p0.b), 0).rgb;
            return c000 + (c100 - c000) * f.r + (c110 - c100) * f.g + (c111 - c110) * f.b;
        } else if (f.r >= f.b) {
            vec3 c100 = texelFetch(uLut3D, ivec3(p1.r, p0.g, p0.b), 0).rgb;
            vec3 c101 = texelFetch(uLut3D, ivec3(p1.r, p0.g, p1.b), 0).rgb;
            return c000 + (c100 - c000) * f.r + (c111 - c101) * f.g + (c101 - c100) * f.b;
        } else {
            vec3 c001 = texelFetch(uLut3D, ivec3(p0.r, p0.g, p1.b), 0).rgb;
            vec3 c101 = texelFetch(uLut3D, ivec3(p1.r, p0.g, p1.b), 0).rgb;
            return c000 + (c101 - c001) * f.r + (c111 - c101) * f.g + (c001 - c000) * f.b;
        }
    } else {
        if (f.b >= f.g) {
            vec3 c001 = texelFetch(uLut3D, ivec3(p0.r, p0.g, p1.b), 0).rgb;
            vec3 c011 = texelFetch(uLut3D, ivec3(p0.r, p1.g, p1.b), 0).rgb;
            return c000 + (c111 - c011) * f.r + (c011 - c001) * f.g + (c001 - c000) * f.b;
        } else if (f.b >= f.r) {
            vec3 c010 = texelFetch(uLut3D, ivec3(p0.r, p1.g, p0.b), 0).rgb;
            vec3 c011 = texelFetch(uLut3D, ivec3(p0.r, p1.g, p1.b), 0).rgb;
            return c000 + (c111 - c011) * f.r + (c010 - c000) * f.g + (c011 - c010) * f.b;
        } else {
            vec3 c010 = texelFetch(uLut3D, ivec3(p0.r, p1.g, p0.b), 0).rgb;
            vec3 c110 = texelFetch(uLut3D, ivec3(p1.r, p1.g, p0.b), 0).rgb;
            return c000 + (c110 - c010) * f.r + (c010 - c000) * f.g + (c111 - c110) * f.b;
        }
    }
}

vec3 applyLook(vec3 col) {
    vec3 c = toneMapHdrToSdr(col);
    c = clamp(c * uColorMatchGain + uColorMatchOffset, 0.0, 1.0);
    if (uBypassLook == 1) return c;

    // Exposure & white balance
    c *= exp2(uExposure);
    c.r *= 1.0 + uWarmth * 0.16;
    c.b *= 1.0 - uWarmth * 0.16;
    c.g *= 1.0 - uTint * 0.10;
    c = clamp(c, 0.0, 1.0);

    // Contrast & saturation
    c = clamp((c - 0.5) * (1.0 + uContrast * 0.6) + 0.5, 0.0, 1.0);
    float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
    c = clamp(mix(vec3(y), c, 1.0 + uSaturation), 0.0, 1.0);

    // Tone curve (256x1 RGBA baked as curve_c(master(x)))
    if (uCurveOn > 0.5) {
        c.r = texture(uCurve, vec2(c.r, 0.5)).r;
        c.g = texture(uCurve, vec2(c.g, 0.5)).g;
        c.b = texture(uCurve, vec2(c.b, 0.5)).b;
    }

    // Built-in 64^3 2D LUT or LUT Studio 3D sampler3D LUT
    if (uLut3DMix > 0.001) {
        c = mix(c, clamp(applyLut3D(c), 0.0, 1.0), clamp(uLut3DMix, 0.0, 1.0));
    } else if (uLutMix > 0.001) {
        c = mix(c, applyLut(c), uLutMix);
    }

    // Subtle vignette
    if (uVignette > 0.001) {
        float d = length((vUv - 0.5) * vec2(1.15, 1.0));
        float vig = smoothstep(0.35, 0.95, d);
        c *= 1.0 - vig * uVignette * 0.65;
    }
    return clamp(c, 0.0, 1.0);
}

void main() {
    float t = clamp(uTransitionT, 0.0, 1.0);
    vec3 col;

    if (uTransitionType == 0 || t <= 0.001) {
        col = sampleClip(uClipA, vUv, uUvRectA, uSrcTexelA);
    } else if (t >= 0.999) {
        col = sampleClip(uClipB, vUv, uUvRectB, uSrcTexelA);
    } else if (uTransitionType == 1) {
        // Crossfade
        vec3 a = sampleClip(uClipA, vUv, uUvRectA, uSrcTexelA);
        vec3 b = sampleClip(uClipB, vUv, uUvRectB, uSrcTexelA);
        col = mix(a, b, smoothstep(0.0, 1.0, t));
    } else if (uTransitionType == 2 || uTransitionType == 3) {
        // Dip to black (2) or white (3)
        vec3 dip = (uTransitionType == 2) ? vec3(0.0) : vec3(1.0);
        if (t < 0.5) {
            col = mix(sampleClip(uClipA, vUv, uUvRectA, uSrcTexelA), dip, smoothstep(0.0, 0.5, t));
        } else {
            col = mix(dip, sampleClip(uClipB, vUv, uUvRectB, uSrcTexelA), smoothstep(0.5, 1.0, t));
        }
    } else if (uTransitionType == 4) {
        // Smooth horizontal slide
        float s = smoothstep(0.0, 1.0, t);
        if (vUv.x < 1.0 - s) {
            col = sampleClip(uClipA, vec2(vUv.x + s, vUv.y), uUvRectA, uSrcTexelA);
        } else {
            col = sampleClip(uClipB, vec2(vUv.x - (1.0 - s), vUv.y), uUvRectB, uSrcTexelA);
        }
    } else if (uTransitionType == 5) {
        // Optical zoom cut
        float s = smoothstep(0.0, 1.0, t);
        vec2 uvA = (vUv - 0.5) * mix(1.0, 0.78, s) + 0.5;
        vec2 uvB = (vUv - 0.5) * mix(1.25, 1.0, s) + 0.5;
        col = mix(sampleClip(uClipA, uvA, uUvRectA, uSrcTexelA), sampleClip(uClipB, uvB, uUvRectB, uSrcTexelA), s);
    } else {
        // Liquid-glass morph (subtle optical refraction + dispersion + Fresnel rim, zero neon)
        float s = smoothstep(0.0, 1.0, t);
        float bell = sin(s * 3.14159265);
        vec2 centered = vUv - 0.5;
        float r = length(centered);
        float wave = sin(r * 10.0 - s * 5.0) * 0.018 * bell;
        vec2 dir = normalize(centered + vec2(1e-4));
        vec2 refractOff = dir * wave;
        // Subtle IOR 1.8 chromatic dispersion on R/B channels
        vec3 a;
        a.r = sampleClip(uClipA, vUv + refractOff * 1.12, uUvRectA, uSrcTexelA).r;
        a.g = sampleClip(uClipA, vUv + refractOff,        uUvRectA, uSrcTexelA).g;
        a.b = sampleClip(uClipA, vUv + refractOff * 0.88, uUvRectA, uSrcTexelA).b;
        vec3 b;
        b.r = sampleClip(uClipB, vUv - refractOff * 1.12, uUvRectB, uSrcTexelA).r;
        b.g = sampleClip(uClipB, vUv - refractOff,        uUvRectB, uSrcTexelA).g;
        b.b = sampleClip(uClipB, vUv - refractOff * 0.88, uUvRectB, uSrcTexelA).b;
        float rim = pow(clamp(r * 1.6, 0.0, 1.0), 3.0) * 0.09 * bell;
        col = mix(a, b, s) + vec3(rim);
    }

    vec3 graded = applyLook(col);

    if (uHasOverlay == 1 && uOverlayAlpha > 0.001) {
        vec4 ov = texture(uOverlay, vUv);
        graded = mix(graded, ov.rgb, ov.a * uOverlayAlpha);
    }

    fragColor = vec4(graded, 1.0);
}
