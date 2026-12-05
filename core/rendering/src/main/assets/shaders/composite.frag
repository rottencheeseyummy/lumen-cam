// Final on-screen composite: viewfinder + ambient backdrop + LIQUID GLASS + assist overlays.
//
// The SurfaceView covers the whole screen. Compose tells the renderer two things:
//   * uPreviewRect – where the sharp, graded viewfinder sits (the selected aspect ratio);
//   * uRects/uRadii – the rounded rectangles of every glass control (top bar, mode
//     switcher, zoom pills, shutter ring, panels...).
//
// Liquid glass is computed analytically with signed distance fields (SDF):
//   1. Each control is a rounded box SDF. All boxes are merged with a polynomial
//      smooth-minimum, so when two controls come close (a panel sliding into the
//      bottom bar, the zoom pill touching the mode bar) they melt together like
//      metaballs instead of overlapping as hard rectangles.
//   2. The SDF gradient gives a surface normal. Near the rim the "glass" bends light:
//      we offset the backdrop lookup along the normal (refraction), with a slightly
//      different offset per colour channel (chromatic dispersion).
//   3. The backdrop is a pre-blurred copy of the frame (frosted glass), tinted for
//      light/dark theme, plus a Fresnel rim light and a soft specular highlight.
// Everything outside the viewfinder shows a dimmed, blurred "ambient" extension of the
// frame so glass over letterbox areas still has something to refract.
precision highp float;

uniform sampler2D uScene;     // graded viewfinder (sharp)
uniform sampler2D uBlur;      // downsampled + blurred viewfinder
uniform vec2 uResolution;     // surface size in px
uniform vec4 uPreviewRect;    // left, top, width, height in px (top-left origin)
uniform vec4 uRects[8];       // glass boxes: left, top, width, height (px)
uniform float uRadii[8];      // corner radius per box (px)
uniform int uRectCount;
uniform float uRefraction;    // 0 = flat frosted glass (low tier), 1 = full refraction
uniform float uMerge;         // smooth-min radius (px) for metaball merging
uniform vec4 uGlassTint;      // rgb tint + amount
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

vec3 backdrop(vec2 px) {
    vec3 p = previewUv(px);
    vec3 inside = texture(uBlur, clamp(p.xy, 0.0, 1.0)).rgb;
    vec3 outside = texture(uBlur, clamp(ambientUv(px), 0.0, 1.0)).rgb * uAmbientDim;
    return mix(outside, inside, p.z);
}

float luminance(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

void main() {
    vec2 px = vec2(vUv.x, 1.0 - vUv.y) * uResolution;
    vec3 p = previewUv(px);

    vec3 col;
    if (p.z > 0.5) {
        col = texture(uScene, p.xy).rgb;

        if (uPeaking > 0.5) {
            // Sobel on luminance -> highlight in-focus edges in a hot magenta.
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
        if (d < 2.0) {
            vec3 glass;
            float depth = clamp(-d / 22.0, 0.0, 1.0);    // 0 at the rim, 1 deep inside
            float bend = (1.0 - depth);
            bend = bend * bend;
            vec2 n = vec2(0.0, -1.0);
            if (uRefraction > 0.5) {
                float e = 1.5;
                vec2 g = vec2(glassSdf(px + vec2(e, 0.0)) - glassSdf(px - vec2(e, 0.0)),
                              glassSdf(px + vec2(0.0, e)) - glassSdf(px - vec2(0.0, e)));
                n = g / max(length(g), 1e-4);
                vec2 off = -n * bend * 26.0;
                vec2 disp = n * bend * 3.0;
                glass.r = backdrop(px + off + disp).r;
                glass.g = backdrop(px + off).g;
                glass.b = backdrop(px + off - disp).b;
            } else {
                glass = backdrop(px);
            }

            glass = mix(glass, uGlassTint.rgb, uGlassTint.a);
            float rim = smoothstep(2.5, 0.0, abs(d + 1.2));
            float spec = pow(max(dot(n, normalize(vec2(-0.55, -0.83))), 0.0), 3.0) * bend;
            glass += vec3(rim * 0.30 + spec * 0.22);

            float aa = smoothstep(1.0, -1.0, d);
            col = mix(col, glass, aa);
        }
    }

    col = mix(col, vec3(0.0), uFlash);
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
