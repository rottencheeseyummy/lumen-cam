// Uber colour-grading shader (the heart of the filter pipeline).
//
// Order of operations (all on the GPU, one pass):
//   [HEAVY] unsharp-mask sharpen  ->  exposure (in linear light)  ->  white balance
//   ->  contrast  ->  saturation  ->  RGB tone curve (256x1 LUT)  ->  3D colour LUT
//   ->  vignette  ->  [HEAVY] film grain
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
uniform float uLutMix;       // filter intensity, 0 disables the LUT
uniform float uCurveOn;
uniform float uExposure;     // EV stops
uniform float uContrast;
uniform float uSaturation;
uniform float uWarmth;
uniform float uTint;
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
vec3 lookup(vec3 c) {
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

float curveAt(float v, int ch) {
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
        c = clamp(c + (c - n * 0.25) * uSharpen * 1.5, 0.0, 1.0);
    }
#endif

    if (uExposure != 0.0) {
        vec3 lin = pow(max(c, vec3(0.0)), vec3(2.2));
        lin *= exp2(uExposure);
        c = pow(lin, vec3(1.0 / 2.2));
    }

    c *= vec3(1.0 + 0.12 * uWarmth, 1.0 - 0.08 * uTint, 1.0 - 0.12 * uWarmth);
    c = clamp(c, 0.0, 1.0);

    c = clamp((c - 0.5) * (1.0 + uContrast) + 0.5, 0.0, 1.0);

    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
    c = clamp(mix(vec3(luma), c, 1.0 + uSaturation), 0.0, 1.0);

    if (uCurveOn > 0.5) {
        c = vec3(curveAt(c.r, 0), curveAt(c.g, 1), curveAt(c.b, 2));
    }

    if (uLutMix > 0.0) {
        c = mix(c, lookup(c), uLutMix);
    }

    if (uVignette > 0.0) {
        vec2 d = (vUv - 0.5) * vec2(max(uAspect, 1.0), max(1.0 / uAspect, 1.0));
        float v = smoothstep(0.85, 0.25, length(d));
        c *= mix(1.0, v, uVignette);
    }

#ifdef HEAVY
    if (uGrain > 0.0) {
        float g = hash(vUv * 1024.0 + fract(uTime) * 97.0) - 0.5;
        c += g * uGrain * 0.12 * (1.0 - luma * 0.5);
    }
#endif

    fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
