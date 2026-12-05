// Final on-screen composite: viewfinder + ambient backdrop + CRYSTAL LIQUID GLASS + assist overlays.
//
// Thick optical crystal glass model matching the Liquid Glass reference (keyframes + poster):
//   * Crystal-clear interior (ultra-low roughness 0.04 in the flat center, zero muddiness)
//   * Wide curved edge lens bevel with strong Snell's Law magnification warp (IOR = 1.62..1.85)
//   * 3-band RGB spectral chromatic dispersion along the thick curved edge (4 texture fetches -> 60/120fps)
//   * Signature Total-Internal-Reflection (TIR) dark inner rim band right next to a
//     razor-bright pure-white double specular outer rim (top-left & bottom-right diagonal arcs)
//   * Subtle thin-film iridescence along grazing edge angles
//   * Polynomial smooth-minimum (metaball) merging between adjacent glass controls
precision highp float;

uniform sampler2D uScene;     // graded viewfinder (sharp)
uniform sampler2D uBlur;      // downsampled + blurred viewfinder
uniform vec2 uResolution;     // surface size in px
uniform vec4 uPreviewRect;    // left, top, width, height in px (top-left origin)
uniform vec4 uRects[8];       // glass boxes: left, top, width, height (px)
uniform float uRadii[8];      // corner radius per box (px)
uniform int uRectCount;
uniform float uRefraction;    // 0 = flat frosted glass (low tier), 1 = full Crystal Liquid Glass
uniform float uMerge;         // smooth-min radius (px) for metaball merging
uniform vec4 uGlassTint;      // rgb tint + amount
uniform float uReflectivity;  // 0.15..0.85 (default 0.45)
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

vec3 previewUv(vec2 px) {
    vec2 local = (px - uPreviewRect.xy) / uPreviewRect.zw;
    float inside = step(0.0, local.x) * step(0.0, local.y) * step(local.x, 1.0) * step(local.y, 1.0);
    return vec3(local.x, 1.0 - local.y, inside);
}

vec2 ambientUv(vec2 px) {
    float scale = max(uResolution.x / uPreviewRect.z, uResolution.y / uPreviewRect.w);
    vec2 cover = uPreviewRect.zw * scale;
    vec2 local = (px - uResolution * 0.5) / cover + 0.5;
    return vec2(local.x, 1.0 - local.y);
}

vec3 sampleSharp(vec2 px) {
    vec3 p = previewUv(px);
    if (p.z > 0.5) {
        return texture(uScene, clamp(p.xy, 0.0, 1.0)).rgb;
    }
    return texture(uBlur, clamp(ambientUv(px), 0.0, 1.0)).rgb * (uAmbientDim * 1.15);
}

vec3 sampleBlurred(vec2 px) {
    vec3 p = previewUv(px);
    if (p.z > 0.5) {
        return texture(uBlur, clamp(p.xy, 0.0, 1.0)).rgb;
    }
    return texture(uBlur, clamp(ambientUv(px), 0.0, 1.0)).rgb * uAmbientDim;
}

vec3 evalIridescence(float cosTheta, float thicknessNm) {
    float opd = 2.0 * 1.38 * thicknessNm * max(cosTheta, 0.06);
    vec3 phase = 6.2831853 * opd / vec3(650.0, 510.0, 475.0);
    return 0.5 + 0.5 * cos(phase + vec3(0.0, 1.8, 3.6));
}

vec3 sampleStudioEnv(vec3 R) {
    float topArc = smoothstep(0.10, 0.88, -R.y);
    float sidePanel = smoothstep(0.32, 0.90, abs(R.x)) * (1.0 - abs(R.y) * 0.45);
    float horizon = exp(-abs(R.y) * 5.5);
    vec3 sky = mix(vec3(0.14, 0.18, 0.25), vec3(0.98, 0.99, 1.0), topArc);
    return sky * 0.52 + vec3(0.88, 0.93, 1.0) * sidePanel * 0.36 + vec3(1.0, 0.97, 0.94) * horizon * 0.20;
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
        // Clean floating elevation shadow outside the crystal lip
        if (d > -1.0 && d < 14.0 * dens) {
            float shadow = exp(-max(d, 0.0) / (5.0 * dens)) * 0.28;
            col *= (1.0 - shadow);
        }

        if (d < 2.0) {
            float refl = clamp(uReflectivity, 0.15, 0.85);
            // Wide thick-crystal curved edge bevel (matches reference thick water-lens perimeter)
            float bevelPx = (14.0 + 13.0 * refl) * dens;
            float edgeT = clamp(1.0 + d / bevelPx, 0.0, 1.0);
            float bevelCurve = pow(edgeT, 1.95);

            vec3 glass;
            vec2 n2d = vec2(0.0, -1.0);
            vec3 N = vec3(0.0, 0.0, 1.0);

            if (uRefraction > 0.5) {
                float e = 1.3 * dens * 0.5;
                vec2 g = vec2(
                    glassSdf(px + vec2(e, 0.0)) - d,
                    glassSdf(px + vec2(0.0, e)) - d
                );
                n2d = g / max(length(g), 1e-4);

                // Steep convex dome normal along the curved rim for strong background lens bend
                float sinTheta = clamp(bevelCurve * 0.95, 0.0, 0.96);
                float cosTheta = sqrt(max(1.0 - sinTheta * sinTheta, 0.03));
                N = normalize(vec3(n2d * sinTheta, cosTheta));

                vec3 V = vec3(0.0, 0.0, 1.0);
                // Thick optical refraction depth -> pronounced edge lens distortion like reference
                float thicknessPx = (22.0 + 34.0 * refl) * dens;
                // Crystal-clear interior (0.06), subtle optical softness only inside the curved lip
                float rough = mix(0.06, 0.24, bevelCurve);

                // 3-band RGB chromatic dispersion concentrated on the curved glass edge
                float disp = (0.055 + 0.10 * refl) * (0.20 + 0.80 * bevelCurve);
                vec2 offR = refract(-V, N, 1.0 / (1.82 - disp * 1.45)).xy * thicknessPx;
                vec2 offG = refract(-V, N, 1.0 / 1.82).xy * thicknessPx;
                vec2 offB = refract(-V, N, 1.0 / (1.82 + disp * 1.45)).xy * thicknessPx;

                vec3 sharpRgb = vec3(
                    sampleSharp(px + offR).r,
                    sampleSharp(px + offG).g,
                    sampleSharp(px + offB).b
                );
                vec3 soft = sampleBlurred(px + offG);
                glass = mix(sharpRgb, soft, rough);
            } else {
                glass = sampleBlurred(px);
            }

            // Ultra-clean crystal transparency (minimal dark haze so refracted scene stays vivid)
            float tintAmt = uGlassTint.a * mix(0.55, 0.35, refl);
            glass = mix(glass, uGlassTint.rgb, tintAmt);

            // Signature Total-Internal-Reflection (TIR) crisp dark ring just inside the bright lip
            float tirBand = smoothstep(2.6 * dens, 0.0, abs(d + 2.9 * dens));
            glass *= (1.0 - tirBand * (0.28 + 0.16 * refl));

            // Schlick Fresnel + Studio environment reflection + subtle prismatic edge iridescence
            vec3 V = vec3(0.0, 0.0, 1.0);
            float NdotV = clamp(dot(N, V), 0.0, 1.0);
            float fresnel = 0.085 + (1.0 - 0.085) * pow(1.0 - NdotV, 3.2);

            vec3 R = reflect(-V, N);
            vec3 envCol = sampleStudioEnv(R);
            float filmNm = mix(175.0, 355.0, clamp(0.5 + 0.35 * sin(px.x * 0.007 + px.y * 0.006 + uTime * 0.35), 0.0, 1.0));
            vec3 irid = evalIridescence(NdotV, filmNm);

            glass = mix(glass, envCol, fresnel * (0.30 + 0.34 * refl));
            glass += irid * fresnel * bevelCurve * (0.20 + 0.24 * refl);

            // Dual opposing key & counter-rim studio lights (bright crisp specular arcs on bevel)
            float lx = 0.42 + 0.14 * sin(uTime * 0.40);
            float ly = -0.84 + 0.08 * cos(uTime * 0.32);
            vec3 L1 = normalize(vec3(lx, ly, 0.54));
            vec3 L2 = normalize(vec3(-0.56, 0.78, 0.38));
            vec3 H1 = normalize(L1 + V);
            vec3 H2 = normalize(L2 + V);

            float spec1 = pow(max(dot(N, H1), 0.0), 56.0) * 0.88 + pow(max(dot(N, H1), 0.0), 12.0) * 0.16;
            float spec2 = pow(max(dot(N, H2), 0.0), 40.0) * 0.52;

            // Razor-bright pure-white specular outer rim + secondary inner glass highlight ring
            float diagBias = 0.48 + 0.52 * max(dot(n2d, normalize(vec2(-0.65, -0.76))), dot(n2d, normalize(vec2(0.62, 0.78))));
            float outerRim = smoothstep(1.9 * dens * 0.5, 0.0, abs(d + 0.85 * dens * 0.5));
            float innerLip = smoothstep(2.2 * dens * 0.5, 0.0, abs(d + 4.4 * dens * 0.5)) * 0.24;

            glass += vec3(1.0) * (spec1 + spec2) * (0.55 + 0.65 * refl);
            glass += mix(vec3(1.0), irid, 0.22) * outerRim * diagBias * (0.58 + 0.34 * refl);
            glass += vec3(0.95, 0.98, 1.0) * innerLip * diagBias;

            float aa = smoothstep(1.0, -1.0, d);
            col = mix(col, glass, aa);
        }
    }

    col = mix(col, vec3(0.0), uFlash);
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
