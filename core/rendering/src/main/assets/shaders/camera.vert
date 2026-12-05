// Camera vertex shader.
//
// Texture-coordinate chain (applied right-to-left on the CPU-built matrices):
//   aTexCoord (upright output uv)
//     -> uUvMatrix  : centre-crop "fill" to the output aspect, gyro-EIS correction
//                     (translate/rotate/zoom-margin), front-camera mirror and the
//                     sensor->display rotation reported by the camera backend.
//     -> uTexMatrix : SurfaceTexture.getTransformMatrix() (buffer transform / y-flip).
// The result samples the external OES camera texture.
in vec4 aPosition;
in vec2 aTexCoord;

uniform mat4 uTexMatrix;
uniform mat4 uUvMatrix;

out vec2 vTex;
out vec2 vUv;

void main() {
    gl_Position = aPosition;
    vUv = aTexCoord;
    vTex = (uTexMatrix * uUvMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
