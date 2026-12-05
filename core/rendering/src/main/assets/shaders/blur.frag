// Separable Gaussian blur: a 9-tap kernel folded into 5 bilinear fetches
// (linear-sampling trick). Run horizontally then vertically, on a downsampled target,
// to get the frosted backdrop used by liquid glass and the synthetic bokeh.
precision mediump float;

uniform sampler2D uInput;
uniform vec2 uStep;   // one source texel (times spread) in the blur direction

in vec2 vTex;
out vec4 fragColor;

void main() {
    vec3 c = texture(uInput, vTex).rgb * 0.2270270270;
    c += texture(uInput, vTex + uStep * 1.3846153846).rgb * 0.3162162162;
    c += texture(uInput, vTex - uStep * 1.3846153846).rgb * 0.3162162162;
    c += texture(uInput, vTex + uStep * 3.2307692308).rgb * 0.0702702703;
    c += texture(uInput, vTex - uStep * 3.2307692308).rgb * 0.0702702703;
    fragColor = vec4(c, 1.0);
}
