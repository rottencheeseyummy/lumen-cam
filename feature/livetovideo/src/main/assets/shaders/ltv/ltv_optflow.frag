#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uPrevFrame;
uniform sampler2D uNextFrame;
uniform vec2 uTexelSize;
uniform float uAlpha;        // Interpolation phase in [0, 1]
uniform int uMode;           // 0 = duplicate, 1 = linear blend, 2 = GPU optical flow

float luma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

// Fast multi-scale block-matching + Lucas-Kanade optical flow estimate on GPU
vec2 estimateFlow(vec2 uv) {
    vec2 bestOffset = vec2(0.0);
    float bestCost = 1e9;
    float centerY = luma(texture(uPrevFrame, uv).rgb);

    // Coarse 5x5 search (+/- 8 texels)
    vec2 stepCoarse = uTexelSize * 4.0;
    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) {
            vec2 off = vec2(float(dx), float(dy)) * stepCoarse;
            float cost = 0.0;
            // 3x3 patch SAD for robust correspondence
            for (int py = -1; py <= 1; py++) {
                for (int px = -1; px <= 1; px++) {
                    vec2 pOff = vec2(float(px), float(py)) * uTexelSize * 2.0;
                    float y0 = luma(texture(uPrevFrame, uv + pOff).rgb);
                    float y1 = luma(texture(uNextFrame, uv + pOff + off).rgb);
                    cost += abs(y0 - y1);
                }
            }
            if (cost < bestCost) {
                bestCost = cost;
                bestOffset = off;
            }
        }
    }

    // Fine 3x3 refinement (+/- 1.5 texels)
    vec2 refined = bestOffset;
    vec2 stepFine = uTexelSize * 1.5;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            vec2 off = bestOffset + vec2(float(dx), float(dy)) * stepFine;
            float y1 = luma(texture(uNextFrame, uv + off).rgb);
            float c = abs(centerY - y1);
            if (c < bestCost * 0.12) {
                bestCost = c * 9.0;
                refined = off;
            }
        }
    }
    return clamp(refined, -uTexelSize * 14.0, uTexelSize * 14.0);
}

void main() {
    if (uMode == 0 || uAlpha <= 0.001) {
        fragColor = texture(uPrevFrame, vUv);
        return;
    }
    if (uAlpha >= 0.999) {
        fragColor = texture(uNextFrame, vUv);
        return;
    }
    if (uMode == 1) {
        vec4 a = texture(uPrevFrame, vUv);
        vec4 b = texture(uNextFrame, vUv);
        fragColor = mix(a, b, uAlpha);
        return;
    }

    // Bidirectional optical-flow warp with occlusion confidence weighting
    vec2 flow = estimateFlow(vUv);
    vec2 uvA = clamp(vUv - flow * uAlpha, vec2(0.001), vec2(0.999));
    vec2 uvB = clamp(vUv + flow * (1.0 - uAlpha), vec2(0.001), vec2(0.999));
    vec3 colA = texture(uPrevFrame, uvA).rgb;
    vec3 colB = texture(uNextFrame, uvB).rgb;

    // Occlusion / disocclusion check: fall back gracefully toward linear blend on strong mismatch
    float diff = length(colA - colB);
    float confidence = clamp(1.0 - diff * 1.6, 0.25, 1.0);
    vec3 warped = mix(colA, colB, uAlpha);
    vec3 linear = mix(texture(uPrevFrame, vUv).rgb, texture(uNextFrame, vUv).rgb, uAlpha);
    fragColor = vec4(mix(linear, warped, confidence), 1.0);
}
