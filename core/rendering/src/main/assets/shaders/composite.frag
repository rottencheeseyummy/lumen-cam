// Final on-screen composite: viewfinder + ambient backdrop + Liquid Glass v3.2 + assist overlays.
//
// Optical model ported verbatim from bilalgursen/liquid-glass v3.2 (engine.ts, MIT):
//   * Design-unit coordinate system (DESIGN_HEIGHT = 120) scaled per control height
//   * Quarter-circle optical bevel height field: t = (-d / bevel)^(1/1.4), h = sqrt(1 - (1 - t)^2)
//   * Smooth edge refraction (bend = -dir * refract * edge^1.6) + subtle optical magnification
//   * Subtle 3-tap RGB spectral dispersion (split = dispersion * 0.35) + vibrancy saturation lift
//   * Gamma-aware dim(k) = k^(1/2.2) top reflection & multi-band inner shading (innerBand/deepBand/ring)
//   * Directional studio rim line + pow(1 - N.z, 6) Fresnel + live-scene MIRROR color bounce
//   * Glisse/iOS 1.22dp diagonal bezel rim shine + warm bottom caustic
//   * Two-layer soft floating drop shadow (near + far with vertical fade)
//   * COHESION polynomial smooth-minimum (melt) between adjacent glass controls
precision highp float;

uniform sampler2D uScene;     // graded viewfinder (sharp)
uniform sampler2D uBlur;      // downsampled + blurred viewfinder
uniform vec2 uResolution;     // surface size in px
uniform vec4 uPreviewRect;    // left, top, width, height in px (top-left origin)
uniform vec4 uRects[10];      // glass boxes: left, top, width, height (px)
uniform float uRadii[10];     // corner radius per box (px)
uniform int uRectCount;
uniform float uRefraction;    // 0 = flat frosted glass (low tier), 1 = full Liquid Glass v3.2
uniform float uMerge;         // COHESION smooth-min radius (px) for nearby controls
uniform vec4 uGlassTint;      // rgb tint + amount
uniform float uReflectivity;  // 0.15..0.85 (default 0.45 = 1.0x reference optics)
uniform float uDensity;       // display density (px per dp) for resolution-independent optics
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

float melt(float a, float b, float k) {
    float h = clamp(0.5 + 0.5 * (a - b) / max(k, 1e-3), 0.0, 1.0);
    return mix(a, b, h) - k * h * (1.0 - h);
}

float glassSdf(vec2 px) {
    float d = 1e5;
    for (int i = 0; i < 10; i++) {
        if (i >= uRectCount) break;
        vec4 r = uRects[i];
        vec2 half_ = r.zw * 0.5;
        float rad = min(uRadii[i], min(half_.x, half_.y));
        float di = sdRoundBox(px - (r.xy + half_), half_, rad);
        d = (i == 0) ? di : melt(di, d, uMerge);
    }
    return d;
}

// Gamma-aware dimming matching bilalgursen/liquid-glass engine.ts (sRGB darkening).
float dimF(float k) { return pow(clamp(k, 0.0001, 1.0), 1.0 / 2.2); }
vec3 dim3(vec3 k) { return pow(clamp(k, vec3(0.0001), vec3(1.0)), vec3(1.0 / 2.2)); }

// Quarter-circle bevel height field from engine.ts (height()).
float bevelHeight(float dUnits, float bevelUnits) {
    float u = clamp(-dUnits / max(bevelUnits, 2.0), 0.0, 1.0);
    float t = pow(max(u, 1e-5), 1.0 / 1.4);
    return sqrt(max(1.0 - (1.0 - t) * (1.0 - t), 0.0));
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
        // Track both the smooth-unioned SDF and the nearest region's local geometry for DESIGN_HEIGHT=120 scaling.
        float d = 1e5;
        float bestD = 1e5;
        vec2 bestCenter = vec2(0.0);
        vec2 bestHalf = vec2(22.0);
        for (int i = 0; i < 10; i++) {
            if (i >= uRectCount) break;
            vec4 r = uRects[i];
            vec2 half_ = r.zw * 0.5;
            vec2 center = r.xy + half_;
            float rad = min(uRadii[i], min(half_.x, half_.y));
            float di = sdRoundBox(px - center, half_, rad);
            if (di < bestD) {
                bestD = di;
                bestCenter = center;
                bestHalf = half_;
            }
            d = (i == 0) ? di : melt(di, d, uMerge);
        }

        float dens = max(uDensity, 1.0);
        // Design-unit scale matching DESIGN_HEIGHT = 120 in bilalgursen/liquid-glass.
        float refHeightPx = clamp(bestHalf.y * 2.0, 28.0 * dens, 72.0 * dens);
        float unitPx = refHeightPx / 120.0;
        float dUnits = d / unitPx;

        // Early-exit outside shadow envelope (~28 dp) so viewfinder pixels outside glass cost almost nothing.
        if (d < 28.0 * dens) {
            float refl = clamp(uReflectivity, 0.15, 0.85);
            // At default 0.45, reflScale ≈ 1.0 (exact bilalgursen/liquid-glass v3.2 baseline).
            float reflScale = mix(0.62, 1.48, (refl - 0.15) / 0.70);

            vec2 localPx = px - bestCenter;
            float nx = clamp(localPx.x / max(bestHalf.x, 1.0), -1.0, 1.0);
            float ny = clamp(localPx.y / max(bestHalf.y, 1.0), -1.0, 1.0);
            float lyUnits = localPx.y / unitPx;

            // Two-layer tight + ambient floating drop shadow (engine.ts lines 1254-1262).
            if (d > -2.0) {
                float shadowSoft = 34.0 * 0.82;
                float shadowOffsetPx = 22.0 * 0.65 * unitPx;
                float dNear = glassSdf(px - vec2(0.0, shadowOffsetPx)) / unitPx;
                float dFar  = glassSdf(px - vec2(0.0, shadowOffsetPx * 1.6)) / unitPx;
                float vFade = smoothstep(-0.1, 0.9, ny) * 0.92 + 0.08;
                float outside = smoothstep(-4.0, 14.0, dUnits);
                float shNear = 1.0 - smoothstep(-6.0, shadowSoft, dNear);
                float shFar  = 1.0 - smoothstep(-10.0, shadowSoft * 1.5, dFar);
                float sh = clamp((shNear + shFar) * 0.13 * vFade * outside, 0.0, 0.55);
                col *= dimF(1.0 - sh);
            }

            if (d < 1.5) {
                // Optical bevel in design units (engine.ts: 50.4 at rest -> 62 pressed).
                float bevelUnits = mix(46.0, 62.0, clamp(reflScale * 0.62, 0.0, 1.0));
                float eUnits = 1.25;
                float ePx = eUnits * unitPx;

                float dX = glassSdf(px + vec2(ePx, 0.0)) / unitPx;
                float dY = glassSdf(px + vec2(0.0, ePx)) / unitPx;
                vec2 rawGrad = vec2(dX - dUnits, dY - dUnits);
                vec2 dir = rawGrad / max(length(rawGrad), 1e-4);

                float h = bevelHeight(dUnits, bevelUnits);
                float hX = bevelHeight(dX, bevelUnits);
                float hY = bevelHeight(dY, bevelUnits);
                vec2 hGrad = vec2(hX - h, hY - h) / eUnits;
                vec3 normal = normalize(vec3(-hGrad * 42.0, 1.0));
                float depth = clamp(1.0 - h, 0.0, 1.0);

                // uEdgeBand = 0.35, uBendCurve = 1.6 (verbatim from engine.ts).
                float edge = 1.0 - smoothstep(0.0, bevelUnits * 0.35, -dUnits);

                vec3 glass;
                if (uRefraction > 0.5) {
                    // Subtle center magnification + smooth inward edge bend (engine.ts lines 1410-1412).
                    float refractPx = (39.0 * reflScale) * unitPx;
                    float mag = 0.065 * reflScale;
                    vec2 magnifiedPx = bestCenter + localPx / (mag * h + 1.0);
                    vec2 bendPx = -dir * refractPx * pow(max(edge, 1e-5), 1.6);

                    // Subtle optical 3-tap RGB dispersion (uDisp = 0.12 -> split = 0.042, scaled cleanly).
                    float split = 0.12 * 0.35 * reflScale;
                    vec3 sharpRgb = vec3(
                        sampleSharp(magnifiedPx + bendPx * (1.0 + split)).r,
                        sampleSharp(magnifiedPx + bendPx).g,
                        sampleSharp(magnifiedPx + bendPx * (1.0 - split)).b
                    );
                    vec3 soft = sampleBlurred(magnifiedPx + bendPx);
                    // Crystal-clear center (0.09 softness) smoothly transitioning to frosted rim (0.28).
                    float blurMix = mix(0.09, 0.28, pow(max(edge, 1e-5), 1.3));
                    glass = mix(sharpRgb, soft, blurMix);

                    // Subtle vibrancy lift (inspired by GlassCard's saturation = 1.5, calibrated for live camera).
                    float luma = luminance(glass);
                    glass = max(mix(vec3(luma), glass, 1.26), 0.0);
                } else {
                    glass = sampleBlurred(px);
                }

                // Top reflection (engine.ts lines 1443-1446): gentle upper-surface depth dimming.
                float top = (1.0 - smoothstep(-0.05, 0.75, ny)) * (1.0 - nx * 0.12) * 0.30 * 0.6 + 0.02;
                glass *= dim3(1.0 - vec3(1.0, 1.0, 0.72) * top);

                // Clean translucent glass tint so icons & labels always stay razor legible over bright scenes.
                float tintAmt = uGlassTint.a * mix(0.92, 0.62, clamp((refl - 0.15) / 0.70, 0.0, 1.0));
                glass = mix(glass, uGlassTint.rgb, tintAmt);

                // Multi-band inner shading (engine.ts lines 1480-1492): subtle optical wall thickness.
                float up = clamp(-dir.y, 0.0, 1.0);
                float right = clamp(dir.x, 0.0, 1.0);
                float left = clamp(-dir.x, 0.0, 1.0);
                float down = clamp(dir.y, 0.0, 1.0);
                float inner = 0.10;
                float innerBand = smoothstep(bevelUnits * -0.19, bevelUnits * -0.024, dUnits);
                glass *= dimF(1.0 - innerBand * (up + left * 0.6 + right * 0.3 + down * 0.15) * inner * 2.2);
                float deepBand = smoothstep(bevelUnits * -0.73, bevelUnits * -0.13, dUnits);
                glass *= dimF(1.0 - deepBand * left * inner * 2.0);
                float hx = (dUnits + bevelUnits * 0.45) / (bevelUnits * 0.26);
                float ring = exp(-hx * hx);
                glass *= dimF(1.0 - ring * (right * 0.9 + up * 0.5 + left * 0.4 + down * 0.3) * inner * 1.5);

                // Directional studio rim line + pow(1 - N.z, 6.0) Fresnel (engine.ts lines 1494-1544).
                float fresnel = pow(clamp(1.0 - normal.z, 0.0, 1.0), 6.0);
                float deviceUnit = 1.0 / max(unitPx, 0.05);
                float rimW = max(deviceUnit * 1.1, 1.0);
                float rimLine = 1.0 - smoothstep(0.0, rimW * 1.6, abs(dUnits + rimW * 1.8));
                float fall = exp(-(lyUnits / 30.0) * (lyUnits / 30.0));
                float studio = right * right * fall * 0.9 + down * down * 0.2 + left * left * 0.55;

                // Live camera MIRROR rim bounce (engine.ts lines 1520-1544, 1 fast blurred sample outside rim).
                vec2 rimAtPx = px - dir * d;
                float mirrorReachPx = clamp(refHeightPx * 0.55, 24.0 * dens, 72.0 * dens);
                vec3 seen = sampleBlurred(rimAtPx + dir * (mirrorReachPx * 0.55));
                float seenMax = max(max(seen.r, seen.g), seen.b);
                vec3 bounce = mix(vec3(1.0), seen / max(seenMax, 1e-3), smoothstep(0.08, 0.5, seenMax));
                vec3 rimCol = mix(vec3(1.0), bounce, down * 0.6);
                rimCol = mix(rimCol, bounce * 0.6, left * 0.85);

                glass += rimCol * (rimLine * studio * (0.55 * reflScale) + fresnel * right * (0.045 * reflScale));

                // Subtle outer rim neighbor color lift (MIRROR band, toned for live video).
                float into = clamp(-dUnits / max(bevelUnits * 0.58, 1.0), 0.0, 1.0);
                float mirrorBand = (1.0 - into) * 0.26 * smoothstep(0.0, rimW * 1.8, -dUnits);
                glass += max(seen - glass, 0.0) * mirrorBand * (0.35 * reflScale);

                // Warm caustic light gathering inside the bottom edge (engine.ts line 1580).
                glass += vec3(1.0, 0.92, 0.86) * smoothstep(0.72, 0.98, depth) * down * (0.08 * reflScale);

                // Glisse / iOS diagonal bezel rim shine (engine.ts lines 1590-1594): crisp 1.22 dp specular lip.
                float toLight = abs(dir.x + dir.y);
                float along = max(-d, 0.0) / (1.22 * dens * sqrt(max(1.0, toLight)));
                if (along < 1.0) {
                    float bezelShine = (0.36 + 0.24 * reflScale) * pow(min(1.0, toLight), 1.5) * (1.0 - pow(max(along, 1e-5), 1.5));
                    glass = mix(glass, vec3(1.0), clamp(bezelShine, 0.0, 0.85));
                }

                float aa = smoothstep(1.0, -1.0, d);
                col = mix(col, glass, aa);
            }
        }
    }

    col = mix(col, vec3(0.0), uFlash);
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
