// Uber colour-grading shader (the heart of the photo + video + LUT Studio colour pipeline).
//
// Order of operations (all on the GPU, one pass — shared by viewfinder, video, Live Photo,
// stills, Clean Shot, editor & Look Builder):
//   [Optional CA / Gate Weave] -> [HEAVY] unsharp-mask sharpen -> exposure (linear light)
//   -> white balance (warmth/tint) -> highlights / shadows recovery -> Photographic Style Tone
//   -> contrast -> skin-protecting Vibrance + Style Color + Saturation + 8-pt Hue-vs-Sat
//   -> split toning -> RGB tone curve (256x1 LUT) -> Built-in 2D LUT -> Custom 3D sampler3D LUT
//      (exact 6-tetrahedra interpolation or trilinear fallback + Log/Linear/HLG working space)
//   -> matte fade -> [Optional Halation / Bloom] -> vignette -> [HEAVY] grain
//   -> [Optional 8-bit ordered dither] -> [Optional Letterbox / Split-View / False Colour]
precision highp float;

// INPUT_SAMPLER is substituted by ShaderLibrary (samplerExternalOES or sampler2D).
uniform INPUT_SAMPLER uInput;

uniform sampler2D uLut;           // 512x512 built-in 64^3 cube as 8x8 tiles
uniform sampler2D uCurve;         // 256x1 RGBA tone curve table
uniform highp sampler3D uLut3D;   // LUT Studio custom / stacked 3D texture (unit 3)

uniform float uLutMix;            // built-in filter intensity, 0 disables
uniform float uCurveOn;
uniform float uExposure;          // EV stops
uniform float uHighlights;        // -1..1
uniform float uShadows;           // -1..1
uniform float uContrast;
uniform float uVibrance;
uniform float uSaturation;
uniform float uWarmth;
uniform float uTint;
uniform float uStyleTone;
uniform float uStyleColor;
uniform float uShadowTint;
uniform float uHighlightTint;
uniform float uFade;
uniform float uVignette;
uniform float uGrain;
uniform float uSharpen;
uniform float uTime;
uniform vec2 uInputTexel;
uniform float uAspect;

// LUT Studio 3D LUT + Look Builder uniforms (0 / inactive = zero extra GPU work)
uniform float uLut3DMix;          // 0 disables custom 3D LUT
uniform float uLut3DSize;         // e.g. 17.0, 33.0, 65.0
uniform int uLut3DTetra;          // 1 = tetrahedral, 0 = hardware trilinear
uniform int uLut3DInputSpace;     // ColorSpaceProfile.shaderCode
uniform int uLut3DHdrMode;        // 0 = SDR then expand, 1 = HLG working space, 2 = Off in HDR
uniform int uHdrActive;           // 1 when HDR capture/preview is active
uniform float uDither8Bit;        // 1.0 on low-tier 8-bit 3D LUTs to eliminate sky banding
uniform vec3 uLut3DDomainMin;
uniform vec3 uLut3DDomainMax;

uniform float uSkinProtect;       // 0..1 extra skin-tone protection
uniform float uHueSat[8];         // 8-point Hue-vs-Sat offsets (-1..1)
uniform float uHueSatActive;      // 1.0 when any Hue-vs-Sat weight != 0
uniform float uHalation;          // 0..1 warm red highlight bloom
uniform float uBloom;             // 0..1 soft highlight mist glow
uniform float uChromaticAberration;// 0..1 radial R/B lens fringe
uniform float uEdgeSoftness;      // 0..1 vintage lens corner softness
uniform float uLetterboxAspect;   // 0 = off, 2.39, 2.35, 1.85
uniform float uSplitViewRatio;    // < 0 = off, 0..1 = split wipe position
uniform int uFalseColor;          // 1 = IRE exposure false colour overlay

in vec2 vTex;
in vec2 vUv;
out vec4 fragColor;

vec3 sampleInput(vec2 uv) {
    return texture(uInput, clamp(uv, 0.0, 1.0)).rgb;
}

// Built-in 64^3 2D tiled lookup (strictly clamped to prevent bright tile bleed)
vec3 lookup2D(vec3 cIn) {
    vec3 c = clamp(cIn, 0.0, 1.0);
    float blue = c.b * 63.0;
    vec2 q1;
    q1.y = floor(floor(blue) / 8.0);
    q1.x = floor(blue) - q1.y * 8.0;
    vec2 q2;
    q2.y = floor(ceil(blue) / 8.0);
    q2.x = ceil(blue) - q2.y * 8.0;
    vec2 rg = 0.5 / 512.0 + (0.125 - 1.0 / 512.0) * c.rg;
    vec2 t1 = q1 * 0.125 + rg;
    vec2 t2 = q2 * 0.125 + rg;
    return mix(texture(uLut, t1).rgb, texture(uLut, t2).rgb, fract(blue));
}

// Transfer functions matching ColorSpaceTransforms.kt
vec3 srgbToLinear3(vec3 c) {
    vec3 lo = c / 12.92;
    vec3 hi = pow((c + 0.055) / 1.055, vec3(2.4));
    return mix(lo, hi, step(vec3(0.04045), c));
}

vec3 linearToSrgb3(vec3 c) {
    vec3 m = max(c, vec3(0.0));
    vec3 lo = m * 12.92;
    vec3 hi = 1.055 * pow(m, vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), m));
}

vec3 linearToLog(vec3 x, int space) {
    vec3 c = max(x, vec3(0.0));
    if (space == 1) return clamp(c, 0.0, 1.0); // Linear
    if (space == 2) { // ARRI LogC3
        vec3 hi = 0.247190 * log(5.555556 * c + 0.052272) / 2.3025851 + 0.385537;
        vec3 lo = 5.367655 * c + 0.092809;
        return clamp(mix(lo, hi, step(vec3(0.010591), c)), 0.0, 1.0);
    }
    if (space == 3) { // Sony S-Log3
        vec3 hi = (420.0 + (log((c + 0.01) / 0.19) / 2.3025851) * 261.5) / 1023.0;
        vec3 lo = (c * 76.2102947 / 0.01125 + 95.0) / 1023.0;
        return clamp(mix(lo, hi, step(vec3(0.01125), c)), 0.0, 1.0);
    }
    if (space == 4) { // Panasonic V-Log
        vec3 hi = 0.241514 * log(c + 0.00873) / 2.3025851 + 0.598206;
        vec3 lo = 5.6 * c + 0.125;
        return clamp(mix(lo, hi, step(vec3(0.01), c)), 0.0, 1.0);
    }
    if (space == 5) { // Fujifilm F-Log
        vec3 hi = 0.344676 * log(0.555556 * c + 0.009468) / 2.3025851 + 0.790453;
        vec3 lo = 8.735631 * c + 0.092864;
        return clamp(mix(lo, hi, step(vec3(0.00089), c)), 0.0, 1.0);
    }
    if (space == 6) { // Nikon N-Log
        vec3 lo = (650.0 * pow(c + 0.0075, vec3(1.0 / 3.0))) / 1023.0;
        vec3 hi = (150.0 * log(max(c, vec3(1e-5))) + 619.0) / 1023.0;
        return clamp(mix(lo, hi, step(vec3(0.328), c)), 0.0, 1.0);
    }
    if (space == 7) { // Cineon
        return clamp((685.0 + 300.0 * log(max(c, vec3(1e-6))) / 2.3025851) / 1023.0, 0.0, 1.0);
    }
    if (space == 8) { // ACEScct
        vec3 lo = 10.5402377 * c + 0.0729055;
        vec3 hi = (log2(max(c, vec3(1e-6))) + 9.72) / 17.52;
        return clamp(mix(lo, hi, step(vec3(0.0078125), c)), 0.0, 1.0);
    }
    if (space == 9) { // HLG
        vec3 lo = sqrt(3.0 * c);
        vec3 hi = 0.17883277 * log(max(12.0 * c - 0.28466892, vec3(1e-6))) + 0.55991073;
        return clamp(mix(lo, hi, step(vec3(1.0 / 12.0), c)), 0.0, 1.0);
    }
    if (space == 10) { // PQ
        vec3 y = pow(c, vec3(0.15930176));
        return clamp(pow((0.8359375 + 18.851562 * y) / (1.0 + 18.6875 * y), vec3(78.84375)), 0.0, 1.0);
    }
    return linearToSrgb3(c);
}

// Exact 6-tetrahedra 3D LUT interpolation on GLES 3.0 sampler3D
vec3 lookup3DTetrahedral(vec3 cIn) {
    vec3 denom = max(uLut3DDomainMax - uLut3DDomainMin, vec3(1e-5));
    vec3 c = clamp((cIn - uLut3DDomainMin) / denom, 0.0, 1.0);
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

vec3 lookup3DTrilinear(vec3 cIn) {
    vec3 denom = max(uLut3DDomainMax - uLut3DDomainMin, vec3(1e-5));
    vec3 c = clamp((cIn - uLut3DDomainMin) / denom, 0.0, 1.0);
    vec3 tc = (c * (uLut3DSize - 1.0) + 0.5) / max(uLut3DSize, 2.0);
    return texture(uLut3D, tc).rgb;
}

vec3 applyCustomLut3D(vec3 cIn) {
    if (uHdrActive == 1 && uLut3DHdrMode == 2) return cIn; // Off in HDR
    vec3 work = cIn;
    if (uHdrActive == 1 && uLut3DHdrMode == 1) {
        // Apply directly in HLG working space
        work = linearToLog(srgbToLinear3(cIn), 9);
    } else if (uLut3DInputSpace != 0) {
        // Auto-convert Rec.709 camera signal into LUT's expected working / Log space
        work = linearToLog(srgbToLinear3(cIn), uLut3DInputSpace);
    }
    vec3 graded = (uLut3DTetra == 1) ? lookup3DTetrahedral(work) : lookup3DTrilinear(work);
    if (uHdrActive == 1 && uLut3DHdrMode == 0) {
        // Smooth highlight headroom expansion for SDR-LUT-in-HDR mode
        vec3 lin = srgbToLinear3(graded);
        lin = lin * (1.0 + 0.14 * smoothstep(0.65, 1.0, lin));
        graded = linearToSrgb3(clamp(lin, 0.0, 1.0));
    }
    return clamp(graded, 0.0, 1.0);
}

float curveAt(float vIn, int ch) {
    float v = clamp(vIn, 0.0, 1.0);
    vec4 s = texture(uCurve, vec2((v * 255.0 + 0.5) / 256.0, 0.5));
    return ch == 0 ? s.r : (ch == 1 ? s.g : s.b);
}

float hash(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

vec3 falseColorIre(float luma) {
    if (luma < 0.04) return vec3(0.32, 0.05, 0.55); // crushed black (purple)
    if (luma < 0.12) return vec3(0.08, 0.25, 0.85); // deep shadow (blue)
    if (luma < 0.25) return vec3(0.08, 0.65, 0.82); // shadow (cyan)
    if (luma < 0.44) return vec3(0.45, 0.45, 0.45); // neutral mid-low
    if (luma < 0.56) return vec3(0.15, 0.72, 0.22); // 18% middle grey (green)
    if (luma < 0.72) return vec3(0.95, 0.58, 0.68); // skin-tone IRE (pink)
    if (luma < 0.88) return vec3(0.96, 0.84, 0.16); // bright highlight (yellow)
    return vec3(0.94, 0.14, 0.12);                  // clipping (red)
}

void main() {
    // Letterbox cinema mask (2.39:1 / 2.35:1 / 1.85:1)
    if (uLetterboxAspect > 0.1 && uAspect > 0.01) {
        float targetRatio = uLetterboxAspect;
        float frameAspect = max(uAspect, 1.0 / uAspect);
        float visibleFrac = clamp(frameAspect / targetRatio, 0.25, 1.0);
        float bar = (1.0 - visibleFrac) * 0.5;
        if (vUv.y < bar || vUv.y > 1.0 - bar) {
            fragColor = vec4(0.0, 0.0, 0.0, 1.0);
            return;
        }
    }

    vec3 raw = sampleInput(vTex);
    vec3 c = raw;

    // Split-view comparison: left of split line stays ungraded raw scene
    if (uSplitViewRatio >= 0.0 && vUv.x < uSplitViewRatio) {
        if (abs(vUv.x - uSplitViewRatio) < 0.0025) {
            fragColor = vec4(1.0, 1.0, 1.0, 1.0);
        } else {
            fragColor = vec4(raw, 1.0);
        }
        return;
    }

    // Optional lens chromatic aberration
    if (uChromaticAberration > 0.001) {
        vec2 offset = (vUv - 0.5) * uChromaticAberration * 0.007;
        c.r = sampleInput(vTex + offset).r;
        c.b = sampleInput(vTex - offset).b;
    }

    // Optional vintage edge softness
    if (uEdgeSoftness > 0.001) {
        float edgeW = smoothstep(0.28, 0.78, length(vUv - 0.5)) * uEdgeSoftness;
        if (edgeW > 0.001) {
            vec2 off = uInputTexel * 2.2;
            vec3 soft = (sampleInput(vTex + vec2(off.x, 0.0)) + sampleInput(vTex - vec2(off.x, 0.0))
                       + sampleInput(vTex + vec2(0.0, off.y)) + sampleInput(vTex - vec2(0.0, off.y))) * 0.25;
            c = mix(c, soft, edgeW * 0.65);
        }
    }

    // Unsharp-mask sharpening (runs on all tiers whenever uSharpen > 0; zero cost at 0.0)
    if (uSharpen > 0.0) {
        vec3 n = sampleInput(vTex + vec2(uInputTexel.x, 0.0))
               + sampleInput(vTex - vec2(uInputTexel.x, 0.0))
               + sampleInput(vTex + vec2(0.0, uInputTexel.y))
               + sampleInput(vTex - vec2(0.0, uInputTexel.y));
        vec3 detail = clamp(c - n * 0.25, vec3(-0.14), vec3(0.24));
        c = clamp(c + detail * uSharpen * 1.5, 0.0, 1.0);
    }

    // Linear-light exposure with C1-continuous photographic highlight shoulder
    if (uExposure != 0.0) {
        vec3 lin = pow(max(c, vec3(0.0)), vec3(2.2));
        lin *= exp2(uExposure);
        if (uExposure > 0.0) {
            float knee = 0.78;
            float headroom = 1.0 - knee;
            vec3 over = max(lin - vec3(knee), vec3(0.0));
            lin = min(lin, vec3(knee)) + (over * headroom) / (over + vec3(headroom));
        }
        c = pow(clamp(lin, 0.0, 1.0), vec3(1.0 / 2.2));
    }

    // White balance (warmth / tint)
    if (uWarmth != 0.0 || uTint != 0.0) {
        c *= vec3(1.0 + 0.12 * uWarmth, 1.0 - 0.08 * uTint, 1.0 - 0.12 * uWarmth);
        c = clamp(c, 0.0, 1.0);
    }

    // Filmic shadows & highlights recovery
    if (uShadows != 0.0 || uHighlights != 0.0) {
        float l0 = clamp(dot(c, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
        if (uShadows != 0.0) {
            float shMask = pow(max(1.0 - l0, 0.0), 2.2);
            c = clamp(c + c * (uShadows * 0.75 * shMask) + vec3(max(uShadows, 0.0) * 0.08 * shMask), 0.0, 1.0);
        }
        if (uHighlights != 0.0) {
            float hiMask = pow(max(l0, 0.0), 2.0);
            float hDelta = uHighlights * 0.45 * hiMask;
            c = clamp(c + vec3(hDelta) * (0.35 + 0.65 * c), 0.0, 1.0);
        }
    }

    // Photographic Style Tone
    if (uStyleTone != 0.0) {
        float gamma = exp2(-uStyleTone * 0.52);
        c = clamp(pow(clamp(c, vec3(0.0001), vec3(1.0)), vec3(gamma)), 0.0, 1.0);
        if (uStyleTone < 0.0) {
            float sAmt = clamp(-uStyleTone * 0.16, 0.0, 0.18);
            c = clamp(c - sAmt * sin(6.2831853 * c) / 6.2831853, 0.0, 1.0);
        }
    }

    // Contrast
    if (uContrast != 0.0) {
        c = clamp((c - 0.5) * (1.0 + uContrast) + 0.5, 0.0, 1.0);
    }

    // Skin-tone-protecting Vibrance + Style Color + Saturation + 8-point Hue-vs-Sat
    float vibTotal = uVibrance + uStyleColor * 0.42;
    float satTotal = uSaturation + uStyleColor * 0.35;
    float maxC = max(c.r, max(c.g, c.b));
    float minC = min(c.r, min(c.g, c.b));
    float chroma = maxC - minC;
    float skin = smoothstep(0.0, 0.24, c.r - c.g)
               * smoothstep(0.0, 0.18, c.g - c.b)
               * smoothstep(0.90, 0.18, chroma);
    if (vibTotal != 0.0) {
        float l1 = dot(c, vec3(0.2126, 0.7152, 0.0722));
        float skinDamp = 0.65 + 0.30 * clamp(uSkinProtect, 0.0, 1.0);
        float vibScale = 1.0 + vibTotal * (1.0 - chroma) * (1.0 - skinDamp * skin) * 0.90;
        c = clamp(mix(vec3(l1), c, max(vibScale, 0.0)), 0.0, 1.0);
    }
    if (satTotal != 0.0) {
        float l2 = dot(c, vec3(0.2126, 0.7152, 0.0722));
        float satScale = 1.0 + satTotal * (1.0 - 0.55 * clamp(uSkinProtect, 0.0, 1.0) * skin);
        c = clamp(mix(vec3(l2), c, max(satScale, 0.0)), 0.0, 1.0);
    }
    if (uHueSatActive > 0.5 && chroma > 0.001) {
        float h = (maxC == c.r) ? mod((c.g - c.b) / chroma, 6.0)
                : ((maxC == c.g) ? ((c.b - c.r) / chroma + 2.0) : ((c.r - c.g) / chroma + 4.0));
        float hue01 = fract(h / 6.0);
        float pos = hue01 * 8.0;
        int i0 = int(floor(pos)) % 8;
        int i1 = (i0 + 1) % 8;
        float delta = mix(uHueSat[i0], uHueSat[i1], fract(pos));
        float lH = dot(c, vec3(0.2126, 0.7152, 0.0722));
        float mult = max(1.0 + delta * (1.0 - 0.5 * clamp(uSkinProtect, 0.0, 1.0) * skin), 0.0);
        c = clamp(mix(vec3(lH), c, mult), 0.0, 1.0);
    }

    // Split toning
    if (uShadowTint != 0.0 || uHighlightTint != 0.0) {
        float l3 = dot(c, vec3(0.2126, 0.7152, 0.0722));
        float sW = 1.0 - smoothstep(0.0, 0.65, l3);
        float hW = smoothstep(0.35, 1.0, l3);
        vec3 shCol = vec3(uShadowTint * 0.10, uShadowTint * 0.015, -uShadowTint * 0.11);
        vec3 hiCol = vec3(uHighlightTint * 0.10, uHighlightTint * 0.04, -uHighlightTint * 0.10);
        c = clamp(c + shCol * sW + hiCol * hW, 0.0, 1.0);
    }

    if (uCurveOn > 0.5) {
        c = vec3(curveAt(c.r, 0), curveAt(c.g, 1), curveAt(c.b, 2));
    }

    // Built-in 64^3 2D LUT (existing Photographic Styles & Film filters)
    if (uLutMix > 0.0 && uLut3DMix <= 0.001) {
        c = mix(c, lookup2D(c), uLutMix);
    }

    // LUT Studio 3D texture LUT (tetrahedral / trilinear + colour-space aware)
    if (uLut3DMix > 0.001) {
        vec3 graded3D = applyCustomLut3D(c);
        c = mix(c, graded3D, clamp(uLut3DMix, 0.0, 1.0));
    }

    // Filmic matte fade
    if (uFade > 0.0) {
        c = mix(c, vec3(0.075) + c * 0.89, uFade);
    }

    // Optional film Halation (warm red-orange highlight scatter) & Bloom / Mist
    if (uHalation > 0.001 || uBloom > 0.001) {
        vec2 stepUv = uInputTexel * 4.0;
        vec3 avg = (sampleInput(vTex + vec2(stepUv.x, 0.0)) + sampleInput(vTex - vec2(stepUv.x, 0.0))
                  + sampleInput(vTex + vec2(0.0, stepUv.y)) + sampleInput(vTex - vec2(0.0, stepUv.y))) * 0.25;
        float hi = smoothstep(0.72, 1.0, dot(avg, vec3(0.2126, 0.7152, 0.0722)));
        if (uHalation > 0.001) {
            c = clamp(c + vec3(0.95, 0.26, 0.08) * hi * uHalation * 0.35, 0.0, 1.0);
        }
        if (uBloom > 0.001) {
            c = clamp(c + avg * hi * uBloom * 0.32, 0.0, 1.0);
        }
    }

    if (uVignette > 0.0) {
        vec2 d = (vUv - 0.5) * vec2(max(uAspect, 1.0), max(1.0 / uAspect, 1.0));
        float v = smoothstep(0.85, 0.25, length(d));
        c *= mix(1.0, v, uVignette);
    }

#ifdef HEAVY
    if (uGrain > 0.0) {
        float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
        float g = hash(vUv * 1024.0 + fract(uTime) * 97.0) - 0.5;
        c += g * uGrain * 0.12 * (1.0 - luma * 0.5);
    }
#endif

    // Ordered triangular dithering when running 8-bit 3D LUTs on Low tier
    if (uDither8Bit > 0.5) {
        float n1 = hash(gl_FragCoord.xy + vec2(17.0, 31.0));
        float n2 = hash(gl_FragCoord.xy + vec2(73.0, 11.0));
        c += (n1 - n2) / 255.0;
    }

    c = clamp(c, 0.0, 1.0);

    // Optional IRE False Colour scope overlay
    if (uFalseColor == 1) {
        float ire = dot(c, vec3(0.2126, 0.7152, 0.0722));
        c = falseColorIre(ire);
    }

    fragColor = vec4(c, 1.0);
}
