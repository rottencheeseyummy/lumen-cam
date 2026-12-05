// Plain copy (encoder output, histogram downsample).
precision mediump float;

uniform sampler2D uInput;

in vec2 vTex;
out vec4 fragColor;

void main() {
    fragColor = vec4(texture(uInput, vTex).rgb, 1.0);
}
