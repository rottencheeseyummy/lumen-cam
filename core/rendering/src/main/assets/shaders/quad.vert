// Plain full-screen quad for 2D texture passes (blur, portrait, composite, copy).
in vec4 aPosition;
in vec2 aTexCoord;

uniform mat4 uUvMatrix;

out vec2 vTex;
out vec2 vUv;

void main() {
    gl_Position = aPosition;
    vUv = aTexCoord;
    vTex = (uUvMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
