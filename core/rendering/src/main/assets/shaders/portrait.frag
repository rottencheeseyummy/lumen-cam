// Synthetic depth-of-field ("Portrait" fallback when the device has no Bokeh extension
// or depth sensor). Blends the sharp frame with a blurred copy using an elliptical
// focus mask centred on the subject the user tapped. Bright areas of the blurred
// layer are boosted to mimic the specular "bokeh balls" of a fast lens.
precision mediump float;

uniform sampler2D uSharp;
uniform sampler2D uBlur;
uniform vec2 uFocus;      // focus centre in texture uv
uniform float uRadius;    // in-focus radius (fraction of height)
uniform float uStrength;  // 0..1
uniform float uAspect;    // width / height

in vec2 vTex;
out vec4 fragColor;

void main() {
    vec3 sharp = texture(uSharp, vTex).rgb;
    vec3 blur = texture(uBlur, vTex).rgb;
    blur += max(blur - 0.72, 0.0) * 1.25;

    vec2 d = (vTex - uFocus) * vec2(uAspect, 1.0);
    d.y *= 0.78;                         // taller ellipse ~ head + shoulders
    float dist = length(d);
    float mask = smoothstep(uRadius, uRadius * 1.9, dist) * uStrength;
    fragColor = vec4(mix(sharp, min(blur, vec3(1.0)), mask), 1.0);
}
