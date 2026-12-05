// Final on-screen composite: viewfinder + ambient backdrop + APPLE LIQUID GLASS + assist overlays.
//
// Optical model ported directly from ektogamat/apple-liquid-glass (Anderson Mancini, MIT)
// into a single-draw-call analytical SDF + GLSL shader for 60 fps mobile performance:
//   * IOR = 1.80 (Snell's Law refraction through a 3D hemispherical pillow bevel)
//   * Low-roughness optical transmission (crystal-clear interior, strong curved edge lens)
//   * 5-band spectral chromatic aberration / dispersion (R / Y / G / C / B across IOR 1.72..1.88)
//   * Physical thin-film iridescence (iridescence = 0.9, optical path interference 140..380 nm)
//   * Clearcoat specular (clearcoat = 0.4, roughness = 0.05) + gentle drifting studio key/rim lights
//   * Polynomial smooth-minimum (metaball) merging between adjacent glass controls
//   * User-tunable glass reflectivity / thickness (default 0.45, matching store.js)
precision highp float;

uniform sampler2D uScene;     // graded viewfinder (sharp)
uniform sampler2D uBlur;      // downsampled + blurred viewfinder
uniform vec2 uResolution;     // surface size in px
uniform vec4 uPreviewRect;    // left, top, width, height in px (top-left origin)
uniform vec4 uRects[8];       // glass boxes: left, top, width, height (px)
uniform float uRadii[8];      // corner radius per box (px)
uniform int uRectCount;
uniform float uRefraction;    // 0 = flat frosted glass (low tier), 1 = full Apple Liquid Glass
uniform float uMerge;         // smooth-min radius (px) for metaball merging
uniform vec4 uGlassTint;      // rgb tint + amount
uniform float uReflectivity;  // 0.15..0.85 (default 0.45 from ektogamat/apple-liquid-glass)
uniform float uDensity;       // display density (px per dp) for resolution-independent bevels
uniform float uAmbientDim;    // brightness of the letterbox backdrop
uniform float uPeaking;       // focus peaking on/off
uniform float uZebra;         // zebra (over-exposure) on/off
uniform vec2 uSceneTexel;
uniform float uFlash;         // shutter blink 0..1
uniform float uTime;

in vec2 vUv;
out vec4 fragColor;

float sdRoundBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

float smin(float a, float b, float k) {
    float h = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0);
    return mix(b, a, h) - k * h * (1.0 - h);
}

float glassSdf(vec2 px) {
    float d = 1e5;
    for (int i = 0; i < 8; i++) {
        if (i >= uRectCount) break;
        vec4 r = uRects[i];
        vec2 half_ = r.zw * 0.5;
        float rad = min(uRadii[i], min(half_.x, half_.y));
        float di = sdRoundBox(px - (r.xy + half_), half_, rad);
        d = (i == 0) ? di : smin(d, di, uMerge);
    }
    return d;
}

// uv of the viewfinder texture for a screen pixel; .z = 1 when inside the viewfinder.
vec3 previewUv(vec2 px) {
    vec2 local = (px - uPreviewRect.xy) / uPreviewRect.zw;
    float inside = step(0.0, local.x) * step(0.0, local.y) * step(local.x, 1.0) * step(local.y, 1.0);
    return vec3(local.x, 1.0 - local.y, inside);
}

// Blurred, cover-fitted copy of the frame for the letterbox areas.
vec2 ambientUv(vec2 px) {
    float scale = max(uResolution.x / uPreviewRect.z, uResolution.y / uPreviewRect.w);
    vec2 cover = uPreviewRect.zw * scale;
    vec2 local = (px - uResolution * 0.5) / cover + 0.5;
    return vec2(local.x, 1.0 - local.y);
}

// Sharp + low-roughness transmission sample (ektogamat MeshTransmissionMaterial roughness ~0.05..0.15).
vec3 sampleTransmitted(vec2 px, float roughness) {
    vec3 p = previewUv(px);
    vec2 uvIn = clamp(p.xy, 0.0, 1.0);
    vec2 uvOut = clamp(ambientUv(px), 0.0, 1.0);
    vec3 sharpIn = texture(uScene, uvIn).rgb;
    vec3 blurIn = texture(uBlur, uvIn).rgb;
    vec3 inside = mix(sharpIn, blurIn, roughness);
    vec3 outside = texture(uBlur, uvOut).rgb * (uAmbientDim * 1.15);
    return mix(outside, inside, p.z);
}

vec3 sampleBlurred(vec2 px) {
    vec3 p = previewUv(px);
    vec3 inside = texture(uBlur, clamp(p.xy, 0.0, 1.0)).rgb;
    vec3 outside = texture(uBlur, clamp(ambientUv(px), 0.0, 1.0)).rgb * uAmbientDim;
    return mix(outside, inside, p.z);
}

// Thin-film interference colour (iridescence = 0.9, thickness 140..380 nm from ektogamat/apple-liquid-glass).
vec3 evalIridescence(float cosTheta, float thicknessNm) {
    // Optical path difference in nm (n_film ~= 1.38)
    float opd = 2.0 * 1.38 * thicknessNm * max(cosTheta, 0.05);
    // Spectral phase across R=650nm, G=510nm, B=475nm
    vec3 phase = 6.2831853 * opd / vec3(650.0, 510.0, 475.0);
    return 0.5 + 0.5 * cos(phase + vec3(0.0, 1.8, 3.6));
}

// Procedural studio/warehouse reflection cue (matches <Environment preset="warehouse" intensity=0.25>).
vec3 sampleStudioEnv(vec3 R) {
    float topBand = smoothstep(0.15, 0.85, -R.y);
    float sidePanel = smoothstep(0.35, 0.92, abs(R.x)) * (1.0 - abs(R.y) * 0.5);
    float horizon = exp(-abs(R.y) * 6.0);
    vec3 sky = mix(vec3(0.16, 0.19, 0.24), vec3(0.95, 0.97, 1.0), topBand);
    return sky * 0.45 + vec3(0.85, 0.90, 1.0) * sidePanel * 0.35 + vec3(1.0, 0.96, 0.90) * horizon * 0.18;
}

float luminance(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

void main() {
    vec2 px = vec2(vUv.x, 1.0 - vUv.y) * uResolution;
    vec3 p = previewUv(px);

    vec3 col;
    if (p.z > 0.5) {
        col = texture(uScene, p.xy).rgb;

        if (uPeaking > 0.5) {
            float tl = luminance(texture(uScene, p.xy + uSceneTexel * vec2(-1.0, 1.0)).rgb);
            float t  = luminance(texture(uScene, p.xy + uSceneTexel * vec2(0.0, 1.0)).rgb);
            float tr = luminance(texture(uScene, p.xy + uSceneTexel * vec2(1.0, 1.0)).rgb);
            float l  = luminance(texture(uScene, p.xy + uSceneTexel * vec2(-1.0, 0.0)).rgb);
            float r  = luminance(texture(uScene, p.xy + uSceneTexel * vec2(1.0, 0.0)).rgb);
            float bl = luminance(texture(uScene, p.xy + uSceneTexel * vec2(-1.0, -1.0)).rgb);
            float b  = luminance(texture(uScene, p.xy + uSceneTexel * vec2(0.0, -1.0)).rgb);
            float br = luminance(texture(uScene, p.xy + uSceneTexel * vec2(1.0, -1.0)).rgb);
            float gx = -tl - 2.0 * l - bl + tr + 2.0 * r + br;
            float gy = -bl - 2.0 * b - br + tl + 2.0 * t + tr;
            float edge = smoothstep(0.35, 0.6, length(vec2(gx, gy)));
            col = mix(col, vec3(1.0, 0.18, 0.55), edge * 0.85);
        }

        if (uZebra > 0.5) {
            float stripe = step(0.5, fract((px.x + px.y + uTime * 40.0) / 14.0));
            float over = step(0.97, luminance(col));
            col = mix(col, col * 0.35, over * stripe);
        }
    } else {
        col = texture(uBlur, clamp(ambientUv(px), 0.0, 1.0)).rgb * uAmbientDim;
    }

    if (uRectCount > 0) {
        float d = glassSdf(px);
        float dens = max(uDensity, 1.0);
        // Soft drop-shadow just outside the glass rim for floating 3D depth
        if (d > -1.0 && d < 12.0 * dens) {
            float shadow = exp(-max(d, 0.0) / (4.5 * dens)) * 0.22;
            col *= (1.0 - shadow);
        }

        if (d < 2.0) {
            float refl = clamp(uReflectivity, 0.15, 0.85);
            float bevelPx = (11.0 + 10.0 * refl) * dens;
            // edgeT: 0 in the flat crystal centre, 1 right at the curved rim
            float edgeT = clamp(1.0 + d / bevelPx, 0.0, 1.0);
            float bevelCurve = pow(edgeT, 1.65);

            vec3 glass;
            vec2 n2d = vec2(0.0, -1.0);
            float cosTheta = 1.0;
            vec3 N = vec3(0.0, 0.0, 1.0);

            if (uRefraction > 0.5) {
                float e = 1.4 * dens * 0.5;
                vec2 g = vec2(
                    glassSdf(px + vec2(e, 0.0)) - glassSdf(px - vec2(e, 0.0)),
                    glassSdf(px + vec2(0.0, e)) - glassSdf(px - vec2(0.0, e))
                );
                n2d = g / max(length(g), 1e-4);

                // 3D hemispherical bevel normal
                float sinTheta = clamp(bevelCurve * 0.92, 0.0, 0.94);
                cosTheta = sqrt(max(1.0 - sinTheta * sinTheta, 0.04));
                N = normalize(vec3(n2d * sinTheta, cosTheta));

                // Snell's Law refraction (IOR = 1.8 from ektogamat/apple-liquid-glass)
                vec3 V = vec3(0.0, 0.0, 1.0);
                float thicknessPx = (14.0 + 26.0 * refl) * dens;
                // Crystal-clear centre (roughness ~0.12) softening slightly into thick glass at the bevel
                float rough = mix(0.14, 0.34, bevelCurve);

                // 5-band spectral chromatic aberration / dispersion (chromaticAberration=0.1, dispersion=12)
                float disp = (0.045 + 0.085 * refl) * (0.25 + 0.75 * bevelCurve);
                vec2 offR = refract(-V, N, 1.0 / (1.80 - disp * 1.4)).xy * thicknessPx;
                vec2 offY = refract(-V, N, 1.0 / (1.80 - disp * 0.7)).xy * thicknessPx;
                vec2 offG = refract(-V, N, 1.0 / 1.80).xy * thicknessPx;
                vec2 offC = refract(-V, N, 1.0 / (1.80 + disp * 0.7)).xy * thicknessPx;
                vec2 offB = refract(-V, N, 1.0 / (1.80 + disp * 1.4)).xy * thicknessPx;

                vec3 sR = sampleTransmitted(px + offR, rough);
                vec3 sY = sampleTransmitted(px + offY, rough);
                vec3 sG = sampleTransmitted(px + offG, rough);
                vec3 sC = sampleTransmitted(px + offC, rough);
                vec3 sB = sampleTransmitted(px + offB, rough);

                // Spectral recombination weights (sum to 1.0 per channel -> neutral white in flat zones)
                glass.r = sR.r * 0.55 + sY.r * 0.45;
                glass.g = sY.g * 0.25 + sG.g * 0.50 + sC.g * 0.25;
                glass.b = sC.b * 0.45 + sB.b * 0.55;
            } else {
                glass = sampleBlurred(px);
            }

            // Subtle readability tint (keeps crystal transparency while anchoring white icons/text)
            float tintAmt = uGlassTint.a * mix(0.88, 0.62, refl);
            glass = mix(glass, uGlassTint.rgb, tintAmt);

            // Schlick Fresnel (IOR 1.8 -> F0 = 0.0816) + Thin-film Iridescence (0.9) + Studio env
            vec3 V = vec3(0.0, 0.0, 1.0);
            float NdotV = clamp(dot(N, V), 0.0, 1.0);
            float fresnel = 0.0816 + (1.0 - 0.0816) * pow(1.0 - NdotV, 3.6);

            vec3 R = reflect(-V, N);
            vec3 envCol = sampleStudioEnv(R);
            // Thin-film thickness shifts 160..360 nm along screen position + bevel angle
            float filmNm = mix(160.0, 360.0, clamp(0.5 + 0.35 * sin(px.x * 0.008 + px.y * 0.006 + uTime * 0.4), 0.0, 1.0));
            vec3 irid = evalIridescence(NdotV, filmNm);

            // Environment + iridescent Fresnel reflection along curved rim
            glass = mix(glass, envCol, fresnel * (0.28 + 0.32 * refl));
            glass += irid * fresnel * bevelCurve * (0.22 + 0.25 * refl);

            // DynamicLights.jsx directional key light (drifts gently) + opposing rim clearcoat
            float lx = 0.38 + 0.18 * sin(uTime * 0.45);
            float ly = -0.82 + 0.10 * cos(uTime * 0.35);
            vec3 L1 = normalize(vec3(lx, ly, 0.58));
            vec3 L2 = normalize(vec3(-0.55, 0.74, 0.42));
            vec3 H1 = normalize(L1 + V);
            vec3 H2 = normalize(L2 + V);

            // Clearcoat (clearcoat = 0.4, clearcoatRoughness = 0.05) -> crisp glossy specular
            float spec1 = pow(max(dot(N, H1), 0.0), 48.0) * 0.65 + pow(max(dot(N, H1), 0.0), 10.0) * 0.14;
            float spec2 = pow(max(dot(N, H2), 0.0), 32.0) * 0.32;
            float rimLine = smoothstep(2.2 * dens * 0.5, 0.0, abs(d + 0.9 * dens * 0.5));

            glass += vec3(1.0) * (spec1 + spec2) * (0.45 + 0.65 * refl);
            glass += mix(vec3(1.0), irid, 0.35) * rimLine * (0.28 + 0.22 * refl);

            float aa = smoothstep(1.0, -1.0, d);
            col = mix(col, glass, aa);
        }
    }

    col = mix(col, vec3(0.0), uFlash);
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
