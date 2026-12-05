// Uber colour-grading shader (the heart of the photo + video colour pipeline).
//
// Order of operations (all on the GPU, one pass — shared by viewfinder, video, Live Photo, stills & editor):
//   [HEAVY] unsharp-mask sharpen  ->  exposure (linear light)  ->  white balance (warmth/tint)
//   ->  highlights / shadows recovery  ->  Photographic Style Tone (2D pad Y)
//   ->  contrast  ->  skin-protecting Vibrance + Style Color (2D pad X) + Saturation
//   ->  split toning (shadow / highlight tint)  ->  RGB tone curve (256x1 LUT)
//   ->  3D colour LUT (Photographic Style / Film)  ->  matte fade  ->  vignette  ->  [HEAVY] grain
//
// Compiled twice: with OES_INPUT for the live camera texture and without it for the
// offscreen photo/editor processor (sampler2D input). HEAVY is only defined on the
// high quality tier, so low/mid devices never pay for the extra texture fetches.
precision highp float;

// INPUT_SAMPLER is substituted by ShaderLibrary (samplerExternalOES or sampler2D).
// Not an #ifdef: some GLSL compilers (e.g. SwiftShader) mis-handle samplerExternalOES
// inside an inactive #ifdef branch and return black for the sampler2D variant.
uniform INPUT_SAMPLER uInput;

uniform sampler2D uLut;      // 512x512, 64^3 cube as an 8x8 grid of 64x64 tiles
uniform sampler2D uCurve;    // 256x1 RGBA tone curve table
uniform float uLutMix;       // filter/style intensity, 0 disables the LUT
uniform float uCurveOn;
uniform float uExposure;     // EV stops
uniform float uHighlights;   // -1..1 highlight recovery / boost
uniform float uShadows;      // -1..1 shadow lift / deepen
uniform float uContrast;
uniform float uVibrance;     // -1..1 skin-preserving chroma boost
uniform float uSaturation;
uniform float uWarmth;
uniform float uTint;
uniform float uStyleTone;    // -1..1 Photographic Style 2D pad Y (deep moody <-> luminous lift)
uniform float uStyleColor;   // -1..1 Photographic Style 2D pad X (muted <-> rich vibrant)
uniform float uShadowTint;   // -1..1 split-tone shadows (cool teal <-> warm amber)
uniform float uHighlightTint;// -1..1 split-tone highlights (cool silver <-> warm gold)
uniform float uFade;         // 0..1 filmic matte black lift
uniform float uVignette;
uniform float uGrain;
uniform float uSharpen;
uniform float uTime;
uniform vec2 uInputTexel;
uniform float uAspect;

in vec2 vTex;
in vec2 vUv;
out vec4 fragColor;

vec3 sampleInput(vec2 uv) {
    return texture(uInput, uv).rgb;
}

// Classic 64^3 lookup with blue-slice interpolation.
// Strictly clamps input to [0, 1] so over-exposed pixels never spill across LUT tile edges
// into adjacent dark tiles (which causes black rings around bright light sources).
vec3 lookup(vec3 cIn) {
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

void main() {
    vec3 c = sampleInput(vTex);

#ifdef HEAVY
    if (uSharpen > 0.0) {
        vec3 n = sampleInput(vTex + vec2(uInputTexel.x, 0.0))
               + sampleInput(vTex - vec2(uInputTexel.x, 0.0))
               + sampleInput(vTex + vec2(0.0, uInputTexel.y))
               + sampleInput(vTex - vec2(0.0, uInputTexel.y));
        // Clamp negative overshoot to prevent dark halo rings around bright lamps/highlights
        vec3 detail = clamp(c - n * 0.25, vec3(-0.14), vec3(0.24));
        c = clamp(c + detail * uSharpen * 1.5, 0.0, 1.0);
    }
#endif

    // Linear-light exposure with C1-continuous photographic highlight shoulder roll-off
    // (eliminates >1.0 overflow that previously caused NaN black rings in shadows/LUT stages)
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

    // Filmic shadows & highlights recovery (strictly clamped l0 prevents pow(negative) -> NaN)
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

    // iPhone Photographic Style Tone (2D pad Y: -1 = sculptural dark mood, +1 = airy bright lift)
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

    // Skin-tone-protecting Vibrance + Photographic Style Color (2D pad X) + Saturation
    float vibTotal = uVibrance + uStyleColor * 0.42;
    float satTotal = uSaturation + uStyleColor * 0.35;
    if (vibTotal != 0.0) {
        float l1 = dot(c, vec3(0.2126, 0.7152, 0.0722));
        float maxC = max(c.r, max(c.g, c.b));
        float minC = min(c.r, min(c.g, c.b));
        float chroma = maxC - minC;
        float skin = smoothstep(0.0, 0.24, c.r - c.g)
                   * smoothstep(0.0, 0.18, c.g - c.b)
                   * smoothstep(0.90, 0.18, chroma);
        float vibScale = 1.0 + vibTotal * (1.0 - chroma) * (1.0 - 0.65 * skin) * 0.90;
        c = clamp(mix(vec3(l1), c, max(vibScale, 0.0)), 0.0, 1.0);
    }
    if (satTotal != 0.0) {
        float l2 = dot(c, vec3(0.2126, 0.7152, 0.0722));
        c = clamp(mix(vec3(l2), c, max(1.0 + satTotal, 0.0)), 0.0, 1.0);
    }

    // Split toning (Shadow Tint: cool teal <-> warm amber; Highlight Tint: cool silver <-> warm gold)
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

    if (uLutMix > 0.0) {
        c = mix(c, lookup(c), uLutMix);
    }

    // Filmic matte fade (lifted black floor)
    if (uFade > 0.0) {
        c = mix(c, vec3(0.075) + c * 0.89, uFade);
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

    fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
