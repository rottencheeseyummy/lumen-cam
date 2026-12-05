// Camera vertex shader.
//
// Texture-coordinate chain (applied right-to-left on the CPU-built matrices):
//   aTexCoord (upright output uv)
//     -> uUvMatrix  : centre-crop "fill" to the output aspect, gyro-EIS correction
//                     (translate/rotate/zoom-margin), front-camera mirror and the
//                     sensor->display rotation reported by the camera backend.
//     -> uTexMatrix : SurfaceTexture.getTransformMatrix() (buffer transform / y-flip).
// The result samples the external OES camera texture.
//
// Rolling-shutter correction: uUvMatrix carries the EIS correction for the FIRST sensor row
// and uUvMatrixB for the LAST row. Each vertex blends the two by its readout position
// (pre-transform buffer v = 1 is buffer row 0, read first), so every row is stabilised at the
// instant it was actually exposed — removing rolling-shutter "jelly" wobble.
in vec4 aPosition;
in vec2 aTexCoord;

uniform mat4 uTexMatrix;
uniform mat4 uUvMatrix;
uniform mat4 uUvMatrixB;
uniform float uRsBlend;

out vec2 vTex;
out vec2 vUv;

void main() {
    gl_Position = aPosition;
    vUv = aTexCoord;
    vec4 uv = vec4(aTexCoord, 0.0, 1.0);
    vec4 bufA = uUvMatrix * uv;
    vec4 buf = bufA;
    if (uRsBlend > 0.0) {
        vec4 bufB = uUvMatrixB * uv;
        float row = clamp(1.0 - bufA.y, 0.0, 1.0);
        buf = mix(bufA, bufB, row * uRsBlend);
    }
    vTex = (uTexMatrix * buf).xy;
}
