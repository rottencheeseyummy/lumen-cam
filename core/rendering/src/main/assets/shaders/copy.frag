// Plain copy + optional fast temporal blend for smooth forced-60fps CFR output.
precision mediump float;

uniform sampler2D uInput;
uniform sampler2D uPrev;
uniform float uBlend;

in vec2 vTex;
out vec4 fragColor;

void main() {
    vec3 curr = texture(uInput, vTex).rgb;
    if (uBlend < 0.999) {
        vec3 prev = texture(uPrev, vTex).rgb;
        fragColor = vec4(mix(prev, curr, uBlend), 1.0);
    } else {
        fragColor = vec4(curr, 1.0);
    }
}
