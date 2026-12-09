#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace {

constexpr int kTileSize = 16;

inline int clampInt(int v, int lo, int hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline float clampFloat(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline int argbR(int32_t c) { return (c >> 16) & 0xFF; }
inline int argbG(int32_t c) { return (c >> 8) & 0xFF; }
inline int argbB(int32_t c) { return c & 0xFF; }

inline int32_t packArgb(int a, int r, int g, int b) {
    return (clampInt(a, 0, 255) << 24) |
           (clampInt(r, 0, 255) << 16) |
           (clampInt(g, 0, 255) << 8) |
           clampInt(b, 0, 255);
}

inline float lumaOf(int32_t c) {
    return (argbR(c) * 0.2126f + argbG(c) * 0.7152f + argbB(c) * 0.0722f);
}

/** Sharpness metric over the central 60% ROI with gentle exposure balance. */
float computeFrameSharpness(const int32_t *px, int w, int h) {
    if (w < 6 || h < 6) return 0.0f;
    const int x0 = w >= 20 ? w / 5 : 1;
    const int x1 = w >= 20 ? (w * 4) / 5 : w - 1;
    const int y0 = h >= 20 ? h / 5 : 1;
    const int y1 = h >= 20 ? (h * 4) / 5 : h - 1;
    const int step = std::max(1, std::min(w, h) / 180);

    double gradSum = 0.0;
    double lumaSum = 0.0;
    int cnt = 0;

    for (int y = std::max(1, y0); y < std::min(h - 1, y1); y += step) {
        const int32_t *row = px + y * w;
        const int32_t *rowUp = px + (y - 1) * w;
        const int32_t *rowDn = px + (y + 1) * w;
        for (int x = std::max(1, x0); x < std::min(w - 1, x1); x += step) {
            float c = lumaOf(row[x]);
            float gx = lumaOf(row[x + 1]) - lumaOf(row[x - 1]);
            float gy = lumaOf(rowDn[x]) - lumaOf(rowUp[x]);
            float lap = std::abs(4.0f * c - lumaOf(row[x - 1]) - lumaOf(row[x + 1]) - lumaOf(rowUp[x]) - lumaOf(rowDn[x]));
            gradSum += std::sqrt(gx * gx + gy * gy) * 0.65 + lap * 0.35;
            lumaSum += c;
            cnt++;
        }
    }
    if (cnt == 0) return 0.0f;
    double meanLuma = lumaSum / cnt;
    double exposurePenalty = std::abs(meanLuma - 122.0) / 128.0;
    return static_cast<float>((gradSum / cnt) * (1.0 - 0.25 * exposurePenalty));
}

std::vector<float> downsample2x(const std::vector<float> &src, int w, int h, int &outW, int &outH) {
    outW = std::max(1, w / 2);
    outH = std::max(1, h / 2);
    std::vector<float> dst(outW * outH);
    for (int y = 0; y < outH; ++y) {
        int sy0 = std::min(h - 1, y * 2);
        int sy1 = std::min(h - 1, sy0 + 1);
        for (int x = 0; x < outW; ++x) {
            int sx0 = std::min(w - 1, x * 2);
            int sx1 = std::min(w - 1, sx0 + 1);
            dst[y * outW + x] = 0.25f * (
                src[sy0 * w + sx0] + src[sy0 * w + sx1] +
                src[sy1 * w + sx0] + src[sy1 * w + sx1]
            );
        }
    }
    return dst;
}

inline float sampleBilinearGray(const float *img, int w, int h, float x, float y) {
    float cx = clampFloat(x, 0.0f, static_cast<float>(w - 1));
    float cy = clampFloat(y, 0.0f, static_cast<float>(h - 1));
    int x0 = static_cast<int>(std::floor(cx));
    int y0 = static_cast<int>(std::floor(cy));
    int x1 = std::min(w - 1, x0 + 1);
    int y1 = std::min(h - 1, y0 + 1);
    float fx = cx - x0;
    float fy = cy - y0;
    float t = img[y0 * w + x0] + (img[y0 * w + x1] - img[y0 * w + x0]) * fx;
    float b = img[y1 * w + x0] + (img[y1 * w + x1] - img[y1 * w + x0]) * fx;
    return t + (b - t) * fy;
}

void searchIntegerWindow(
    const float *ref, const float *src, int w, int h,
    int cx, int cy, int radius, int &bestDx, int &bestDy) {
    int marginX = std::max(1, w / 8);
    int marginY = std::max(1, h / 8);
    int step = std::max(1, std::min(w, h) / 48);

    double bestSad = 1e30;
    bestDx = cx;
    bestDy = cy;

    for (int dy = cy - radius; dy <= cy + radius; ++dy) {
        for (int dx = cx - radius; dx <= cx + radius; ++dx) {
            double sad = 0.0;
            int cnt = 0;
            for (int y = marginY; y < h - marginY; y += step) {
                int sy = y + dy;
                if (sy < 0 || sy >= h) continue;
                for (int x = marginX; x < w - marginX; x += step) {
                    int sx = x + dx;
                    if (sx < 0 || sx >= w) continue;
                    sad += std::abs(ref[y * w + x] - src[sy * w + sx]);
                    cnt++;
                }
            }
            if (cnt > 8) {
                double meanSad = sad / cnt + 0.02 * (std::abs(dx) + std::abs(dy));
                if (meanSad < bestSad) {
                    bestSad = meanSad;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
    }
}

/**
 * Coarse-to-fine pyramid translation + Inverse-Compositional Lucas-Kanade sub-pixel global flow.
 * Flow convention: src(x + u, y + v) ~= ref(x, y).
 */
float estimateGlobalFlow(
    const float *ref0, const float *ref1, const float *ref2,
    const float *src0, const float *src1, const float *src2,
    int w0, int h0, int w1, int h1, int w2, int h2,
    float &outU, float &outV) {

    int dx2 = 0, dy2 = 0;
    int r2 = clampInt(std::min(w2, h2) / 5, 2, 12);
    searchIntegerWindow(ref2, src2, w2, h2, 0, 0, r2, dx2, dy2);

    int dx1 = 0, dy1 = 0;
    searchIntegerWindow(ref1, src1, w1, h1, dx2 * 2, dy2 * 2, 2, dx1, dy1);

    int dx0 = 0, dy0 = 0;
    searchIntegerWindow(ref0, src0, w0, h0, dx1 * 2, dy1 * 2, 2, dx0, dy0);

    float u = static_cast<float>(dx0);
    float v = static_cast<float>(dy0);

    const int marginX = std::max(2, w0 / 10);
    const int marginY = std::max(2, h0 / 10);
    const int step = std::max(1, std::min(w0, h0) / 120);

    for (int iter = 0; iter < 6; ++iter) {
        double h00 = 0.0, h01 = 0.0, h11 = 0.0;
        double b0 = 0.0, b1 = 0.0;
        int cnt = 0;

        for (int y = marginY; y < h0 - marginY; y += step) {
            float sy = y + v;
            if (sy < 1.0f || sy >= h0 - 2.0f) continue;
            for (int x = marginX; x < w0 - marginX; x += step) {
                float sx = x + u;
                if (sx < 1.0f || sx >= w0 - 2.0f) continue;

                float gx = 0.5f * (ref0[y * w0 + (x + 1)] - ref0[y * w0 + (x - 1)]);
                float gy = 0.5f * (ref0[(y + 1) * w0 + x] - ref0[(y - 1) * w0 + x]);
                float err = ref0[y * w0 + x] - sampleBilinearGray(src0, w0, h0, sx, sy);

                h00 += gx * gx;
                h01 += gx * gy;
                h11 += gy * gy;
                b0 += gx * err;
                b1 += gy * err;
                cnt++;
            }
        }
        if (cnt < 8) break;
        h00 += 1e-2;
        h11 += 1e-2;
        double det = h00 * h11 - h01 * h01;
        if (std::abs(det) < 1e-6) break;
        float du = static_cast<float>((h11 * b0 - h01 * b1) / det);
        float dv = static_cast<float>((h00 * b1 - h01 * b0) / det);
        du = clampFloat(du, -0.75f, 0.75f);
        dv = clampFloat(dv, -0.75f, 0.75f);
        u += du;
        v += dv;
        if (std::abs(du) < 0.005f && std::abs(dv) < 0.005f) break;
    }

    outU = u;
    outV = v;

    double sqErr = 0.0;
    int cnt = 0;
    for (int y = marginY; y < h0 - marginY; y += step) {
        float sy = y + v;
        if (sy < 0.0f || sy > h0 - 1.0f) continue;
        for (int x = marginX; x < w0 - marginX; x += step) {
            float sx = x + u;
            if (sx < 0.0f || sx > w0 - 1.0f) continue;
            float d = ref0[y * w0 + x] - sampleBilinearGray(src0, w0, h0, sx, sy);
            sqErr += d * d;
            cnt++;
        }
    }
    return cnt > 0 ? static_cast<float>(std::sqrt(sqErr / cnt)) : 999.0f;
}

/**
 * Dense 16x16 tile Lucas-Kanade local refinement with Tikhonov prior toward (gU, gV).
 */
void refineTileFlow(
    const float *ref0, const float *src0, int w, int h,
    float gU, float gV,
    std::vector<float> &tileU, std::vector<float> &tileV,
    int tw, int th) {

    for (int ty = 0; ty < th; ++ty) {
        int y0 = ty * kTileSize;
        int y1 = std::min(h, y0 + kTileSize);
        for (int tx = 0; tx < tw; ++tx) {
            int x0 = tx * kTileSize;
            int x1 = std::min(w, x0 + kTileSize);
            int tilePixels = std::max(1, (x1 - x0) * (y1 - y0));

            float u = gU;
            float v = gV;
            const float reg = 45.0f * tilePixels;

            for (int iter = 0; iter < 4; ++iter) {
                double h00 = reg, h01 = 0.0, h11 = reg;
                double b0 = reg * (gU - u), b1 = reg * (gV - v);
                int cnt = 0;

                int ys = std::max(1, y0);
                int ye = std::min(h - 1, y1);
                int xs = std::max(1, x0);
                int xe = std::min(w - 1, x1);

                for (int y = ys; y < ye; ++y) {
                    float sy = y + v;
                    if (sy < 0.0f || sy > h - 1.0f) continue;
                    for (int x = xs; x < xe; ++x) {
                        float sx = x + u;
                        if (sx < 0.0f || sx > w - 1.0f) continue;
                        float gx = 0.5f * (ref0[y * w + (x + 1)] - ref0[y * w + (x - 1)]);
                        float gy = 0.5f * (ref0[(y + 1) * w + x] - ref0[(y - 1) * w + x]);
                        float err = ref0[y * w + x] - sampleBilinearGray(src0, w, h, sx, sy);

                        h00 += gx * gx;
                        h01 += gx * gy;
                        h11 += gy * gy;
                        b0 += gx * err;
                        b1 += gy * err;
                        cnt++;
                    }
                }
                if (cnt < 8) break;
                double det = h00 * h11 - h01 * h01;
                if (std::abs(det) < 1e-6) break;
                float du = static_cast<float>((h11 * b0 - h01 * b1) / det);
                float dv = static_cast<float>((h00 * b1 - h01 * b0) / det);
                du = clampFloat(du, -0.6f, 0.6f);
                dv = clampFloat(dv, -0.6f, 0.6f);
                u = clampFloat(u + du, gU - 2.25f, gU + 2.25f);
                v = clampFloat(v + dv, gV - 2.25f, gV + 2.25f);
                if (std::abs(du) < 0.005f && std::abs(dv) < 0.005f) break;
            }
            tileU[ty * tw + tx] = u;
            tileV[ty * tw + tx] = v;
        }
    }
}

inline void sampleTileFlow(
    const std::vector<float> &tileU, const std::vector<float> &tileV,
    int tw, int th, float rxApprox, float ryApprox, float &u, float &v) {
    float tx = (rxApprox + 0.5f) / kTileSize - 0.5f;
    float ty = (ryApprox + 0.5f) / kTileSize - 0.5f;
    tx = clampFloat(tx, 0.0f, static_cast<float>(std::max(0, tw - 1)));
    ty = clampFloat(ty, 0.0f, static_cast<float>(std::max(0, th - 1)));
    int x0 = static_cast<int>(std::floor(tx));
    int y0 = static_cast<int>(std::floor(ty));
    int x1 = std::min(tw - 1, x0 + 1);
    int y1 = std::min(th - 1, y0 + 1);
    float fx = tx - x0;
    float fy = ty - y0;

    auto lerp2 = [&](const std::vector<float> &arr) -> float {
        float t = arr[y0 * tw + x0] + (arr[y0 * tw + x1] - arr[y0 * tw + x0]) * fx;
        float b = arr[y1 * tw + x0] + (arr[y1 * tw + x1] - arr[y1 * tw + x0]) * fx;
        return t + (b - t) * fy;
    };
    u = lerp2(tileU);
    v = lerp2(tileV);
}

inline float sampleBilinearArr(const std::vector<float> &arr, int w, int h, float x, float y) {
    float cx = clampFloat(x, 0.0f, static_cast<float>(w - 1));
    float cy = clampFloat(y, 0.0f, static_cast<float>(h - 1));
    int x0 = static_cast<int>(std::floor(cx));
    int y0 = static_cast<int>(std::floor(cy));
    int x1 = std::min(w - 1, x0 + 1);
    int y1 = std::min(h - 1, y0 + 1);
    float fx = cx - x0;
    float fy = cy - y0;
    float t = arr[y0 * w + x0] + (arr[y0 * w + x1] - arr[y0 * w + x0]) * fx;
    float b = arr[y1 * w + x0] + (arr[y1 * w + x1] - arr[y1 * w + x0]) * fx;
    return t + (b - t) * fy;
}

inline int32_t sampleBilinearRgb(const int32_t *px, int w, int h, float x, float y) {
    float cx = clampFloat(x, 0.0f, static_cast<float>(w - 1));
    float cy = clampFloat(y, 0.0f, static_cast<float>(h - 1));
    int x0 = static_cast<int>(std::floor(cx));
    int y0 = static_cast<int>(std::floor(cy));
    int x1 = std::min(w - 1, x0 + 1);
    int y1 = std::min(h - 1, y0 + 1);
    float fx = cx - x0;
    float fy = cy - y0;
    int32_t c00 = px[y0 * w + x0], c10 = px[y0 * w + x1];
    int32_t c01 = px[y1 * w + x0], c11 = px[y1 * w + x1];
    auto ch = [&](int shift) -> int {
        float t = ((c00 >> shift) & 0xFF) + (((c10 >> shift) & 0xFF) - ((c00 >> shift) & 0xFF)) * fx;
        float b = ((c01 >> shift) & 0xFF) + (((c11 >> shift) & 0xFF) - ((c01 >> shift) & 0xFF)) * fx;
        return static_cast<int>(std::lround(t + (b - t) * fy));
    };
    return packArgb(255, ch(16), ch(8), ch(0));
}

struct EdgeKernel {
    float nx, ny;
    float invSigPerp2;
    float invSigPar2;
};

int runSuperResolve(
    const std::vector<const int32_t *> &frames,
    int w, int h, int upscale, float digitalZoom,
    int32_t *outPixels, float *outMetrics) {

    const int nFrames = static_cast<int>(frames.size());
    if (nFrames <= 0 || w <= 0 || h <= 0 || upscale < 1) return 0;

    // 1. Score frames and choose sharpest reference
    std::vector<float> sharpScores(nFrames, 0.0f);
    int refIdx = 0;
    float bestSharp = -1.0f;
    for (int i = 0; i < nFrames; ++i) {
        sharpScores[i] = computeFrameSharpness(frames[i], w, h);
        if (sharpScores[i] > bestSharp) {
            bestSharp = sharpScores[i];
            refIdx = i;
        }
    }

    const int nPix = w * h;
    const int32_t *refPx = frames[refIdx];

    // Build reference luminance pyramid + 3x3 patch stats + structure tensor
    std::vector<float> refL0(nPix);
    for (int i = 0; i < nPix; ++i) refL0[i] = lumaOf(refPx[i]);
    int w1 = 0, h1 = 0, w2 = 0, h2 = 0;
    std::vector<float> refL1 = downsample2x(refL0, w, h, w1, h1);
    std::vector<float> refL2 = downsample2x(refL1, w1, h1, w2, h2);

    std::vector<float> refMeanR(nPix), refMeanG(nPix), refMeanB(nPix), refSigma(nPix);
    for (int y = 0; y < h; ++y) {
        int ym = std::max(0, y - 1), yp = std::min(h - 1, y + 1);
        for (int x = 0; x < w; ++x) {
            int xm = std::max(0, x - 1), xp = std::min(w - 1, x + 1);
            float sr = 0.0f, sg = 0.0f, sb = 0.0f, sl = 0.0f, sl2 = 0.0f;
            for (int yy = ym; yy <= yp; ++yy) {
                for (int xx = xm; xx <= xp; ++xx) {
                    int32_t c = refPx[yy * w + xx];
                    sr += argbR(c);
                    sg += argbG(c);
                    sb += argbB(c);
                    float l = refL0[yy * w + xx];
                    sl += l;
                    sl2 += l * l;
                }
            }
            const float invCnt = 1.0f / static_cast<float>((xp - xm + 1) * (yp - ym + 1));
            int idx = y * w + x;
            refMeanR[idx] = sr * invCnt;
            refMeanG[idx] = sg * invCnt;
            refMeanB[idx] = sb * invCnt;
            float meanL = sl * invCnt;
            float varL = std::max(0.0f, sl2 * invCnt - meanL * meanL);
            refSigma[idx] = std::sqrt(varL);
        }
    }

    // Sobel gradients -> smoothed 2x2 structure tensor for anisotropic splatting
    std::vector<float> rawJxx(nPix, 0.0f), rawJxy(nPix, 0.0f), rawJyy(nPix, 0.0f);
    for (int y = 1; y < h - 1; ++y) {
        for (int x = 1; x < w - 1; ++x) {
            float gx = (
                -refL0[(y - 1) * w + (x - 1)] + refL0[(y - 1) * w + (x + 1)]
                - 2.0f * refL0[y * w + (x - 1)] + 2.0f * refL0[y * w + (x + 1)]
                - refL0[(y + 1) * w + (x - 1)] + refL0[(y + 1) * w + (x + 1)]
            ) * 0.125f;
            float gy = (
                -refL0[(y - 1) * w + (x - 1)] - 2.0f * refL0[(y - 1) * w + x] - refL0[(y - 1) * w + (x + 1)]
                + refL0[(y + 1) * w + (x - 1)] + 2.0f * refL0[(y + 1) * w + x] + refL0[(y + 1) * w + (x + 1)]
            ) * 0.125f;
            int idx = y * w + x;
            rawJxx[idx] = gx * gx;
            rawJxy[idx] = gx * gy;
            rawJyy[idx] = gy * gy;
        }
    }

    std::vector<EdgeKernel> kernels(nPix);
    std::vector<float> detailGain(nPix, 0.08f);
    for (int y = 0; y < h; ++y) {
        int ym = std::max(0, y - 1), yp = std::min(h - 1, y + 1);
        for (int x = 0; x < w; ++x) {
            int xm = std::max(0, x - 1), xp = std::min(w - 1, x + 1);
            float jxx = 0.0f, jxy = 0.0f, jyy = 0.0f;
            for (int yy = ym; yy <= yp; ++yy) {
                for (int xx = xm; xx <= xp; ++xx) {
                    int k = yy * w + xx;
                    jxx += rawJxx[k];
                    jxy += rawJxy[k];
                    jyy += rawJyy[k];
                }
            }
            const float invCnt = 1.0f / static_cast<float>((xp - xm + 1) * (yp - ym + 1));
            jxx *= invCnt; jxy *= invCnt; jyy *= invCnt;
            float diff = jxx - jyy;
            float d = std::sqrt(diff * diff + 4.0f * jxy * jxy);
            float l1 = 0.5f * (jxx + jyy + d);
            float l2 = 0.5f * (jxx + jyy - d);
            float coh = (l1 - l2) / (l1 + l2 + 25.0f);

            float nx = 1.0f, ny = 0.0f;
            if (d > 1e-4f) {
                float theta = 0.5f * std::atan2(2.0f * jxy, diff);
                nx = std::cos(theta);
                ny = std::sin(theta);
            }
            float sigPerp = 0.44f - 0.17f * coh; // 0.44 flat -> 0.27 strong edge (LR px)
            float sigPar  = 0.44f + 0.10f * coh; // 0.44 flat -> 0.54 along edge (LR px)
            int idx = y * w + x;
            detailGain[idx] = clampFloat(((jxx + jyy) - 180.0f) / 650.0f, 0.08f, 1.0f);
            kernels[idx] = {
                nx, ny,
                0.5f / (sigPerp * sigPerp),
                0.5f / (sigPar * sigPar)
            };
        }
    }
    rawJxx.clear(); rawJxx.shrink_to_fit();
    rawJxy.clear(); rawJxy.shrink_to_fit();
    rawJyy.clear(); rawJyy.shrink_to_fit();

    const int tw = (w + kTileSize - 1) / kTileSize;
    const int th = (h + kTileSize - 1) / kTileSize;

    // 2. Register all frames & compute per-pixel ghost weights
    struct ValidFrameData {
        int frameIdx;
        float weight;
        float gU;
        float gV;
        std::vector<float> tileU;
        std::vector<float> tileV;
        std::vector<uint8_t> robustness; // quantized 0..255
    };
    std::vector<ValidFrameData> validFrames;
    validFrames.reserve(nFrames);

    // Reference always included first
    {
        ValidFrameData refData;
        refData.frameIdx = refIdx;
        refData.weight = 1.25f;
        refData.gU = 0.0f;
        refData.gV = 0.0f;
        refData.tileU.assign(tw * th, 0.0f);
        refData.tileV.assign(tw * th, 0.0f);
        refData.robustness.assign(nPix, 255);
        validFrames.push_back(std::move(refData));
    }

    double sumSubPixelShift = 0.0;
    double sumRmse = 0.0;
    int altUsedCount = 0;

    std::vector<float> srcL0(nPix);
    for (int f = 0; f < nFrames; ++f) {
        if (f == refIdx) continue;
        const int32_t *srcPx = frames[f];
        for (int i = 0; i < nPix; ++i) srcL0[i] = lumaOf(srcPx[i]);
        int sw1 = 0, sh1 = 0, sw2 = 0, sh2 = 0;
        std::vector<float> srcL1 = downsample2x(srcL0, w, h, sw1, sh1);
        std::vector<float> srcL2 = downsample2x(srcL1, sw1, sh1, sw2, sh2);

        float gU = 0.0f, gV = 0.0f;
        float rmse = estimateGlobalFlow(
            refL0.data(), refL1.data(), refL2.data(),
            srcL0.data(), srcL1.data(), srcL2.data(),
            w, h, w1, h1, w2, h2, gU, gV
        );

        if (rmse > 28.0f || std::abs(gU) > w * 0.14f || std::abs(gV) > h * 0.14f) {
            continue;
        }

        std::vector<float> tileU(tw * th, gU);
        std::vector<float> tileV(tw * th, gV);
        refineTileFlow(refL0.data(), srcL0.data(), w, h, gU, gV, tileU, tileV, tw, th);

        // Compute 3x3 patch-mean ghost rejection robustness R_k in [0..255]
        std::vector<uint8_t> rob(nPix, 0);
        for (int y = 0; y < h; ++y) {
            int ym = std::max(0, y - 1), yp = std::min(h - 1, y + 1);
            for (int x = 0; x < w; ++x) {
                int xm = std::max(0, x - 1), xp = std::min(w - 1, x + 1);
                float u = gU, v = gV;
                sampleTileFlow(tileU, tileV, tw, th, x - gU, y - gV, u, v);
                float rx = x - u;
                float ry = y - v;
                if (rx < -0.5f || rx > w - 0.5f || ry < -0.5f || ry > h - 0.5f) {
                    continue;
                }
                float sr = 0.0f, sg = 0.0f, sb = 0.0f;
                for (int yy = ym; yy <= yp; ++yy) {
                    for (int xx = xm; xx <= xp; ++xx) {
                        int32_t c = srcPx[yy * w + xx];
                        sr += argbR(c);
                        sg += argbG(c);
                        sb += argbB(c);
                    }
                }
                const float invCnt = 1.0f / static_cast<float>((xp - xm + 1) * (yp - ym + 1));
                float mr = sr * invCnt, mg = sg * invCnt, mb = sb * invCnt;
                float rr = sampleBilinearArr(refMeanR, w, h, rx, ry);
                float rg = sampleBilinearArr(refMeanG, w, h, rx, ry);
                float rb = sampleBilinearArr(refMeanB, w, h, rx, ry);
                float sigma0 = sampleBilinearArr(refSigma, w, h, rx, ry);

                float diff = (std::abs(mr - rr) + std::abs(mg - rg) + std::abs(mb - rb)) * (1.0f / 3.0f);
                float tau = std::max(10.0f, 1.8f * sigma0 + 7.0f);
                float rWeight;
                if (diff <= tau) {
                    rWeight = 1.0f;
                } else if (diff >= 2.2f * tau) {
                    rWeight = 0.0f;
                } else {
                    rWeight = 1.0f - (diff - tau) / (1.2f * tau);
                }
                rob[y * w + x] = static_cast<uint8_t>(clampInt(static_cast<int>(std::lround(rWeight * 255.0f)), 0, 255));
            }
        }

        float sharpRatio = bestSharp > 1e-3f ? (sharpScores[f] / bestSharp) : 1.0f;
        float fWeight = 0.45f + 0.55f * clampFloat(sharpRatio, 0.35f, 1.1f);

        float fx = std::abs(gU - std::round(gU));
        float fy = std::abs(gV - std::round(gV));
        sumSubPixelShift += std::sqrt(fx * fx + fy * fy);
        sumRmse += rmse;
        altUsedCount++;

        validFrames.push_back({f, fWeight, gU, gV, std::move(tileU), std::move(tileV), std::move(rob)});
    }

    // Release alignment-only arrays
    refL0.clear(); refL0.shrink_to_fit();
    refL1.clear(); refL1.shrink_to_fit();
    refL2.clear(); refL2.shrink_to_fit();
    refMeanR.clear(); refMeanR.shrink_to_fit();
    refMeanG.clear(); refMeanG.shrink_to_fit();
    refMeanB.clear(); refMeanB.shrink_to_fit();
    refSigma.clear(); refSigma.shrink_to_fit();
    srcL0.clear(); srcL0.shrink_to_fit();

    const int outW = w * upscale;
    const int outH = h * upscale;
    const int outPix = outW * outH;
    const float invS = 1.0f / upscale;
    const int splatRad = static_cast<int>(std::ceil(1.1f * upscale));

    // 3. Anisotropic Edge-Aligned Kernel Splatting
    std::vector<float> accR(outPix, 0.0f);
    std::vector<float> accG(outPix, 0.0f);
    std::vector<float> accB(outPix, 0.0f);
    std::vector<float> accW(outPix, 0.0f);

    for (const auto &vf : validFrames) {
        const int32_t *srcPx = frames[vf.frameIdx];
        const bool isRef = (vf.frameIdx == refIdx);
        for (int sy = 0; sy < h; ++sy) {
            for (int sx = 0; sx < w; ++sx) {
                int sIdx = sy * w + sx;
                float rWeight = isRef ? 1.0f : (vf.robustness[sIdx] * (1.0f / 255.0f));
                if (rWeight < 0.02f) continue;

                float u = 0.0f, v = 0.0f;
                if (!isRef) sampleTileFlow(vf.tileU, vf.tileV, tw, th, sx - vf.gU, sy - vf.gV, u, v);
                float rx = sx - u;
                float ry = sy - v;
                if (rx < -0.5f || rx > w - 0.5f || ry < -0.5f || ry > h - 0.5f) continue;

                float ox = (rx + 0.5f) * upscale - 0.5f;
                float oy = (ry + 0.5f) * upscale - 0.5f;

                int rxi = clampInt(static_cast<int>(std::lround(rx)), 0, w - 1);
                int ryi = clampInt(static_cast<int>(std::lround(ry)), 0, h - 1);
                const EdgeKernel &ek = kernels[ryi * w + rxi];
                float tx = -ek.ny, ty = ek.nx;

                int hx0 = std::max(0, static_cast<int>(std::floor(ox)) - splatRad);
                int hx1 = std::min(outW - 1, static_cast<int>(std::ceil(ox)) + splatRad);
                int hy0 = std::max(0, static_cast<int>(std::floor(oy)) - splatRad);
                int hy1 = std::min(outH - 1, static_cast<int>(std::ceil(oy)) + splatRad);

                int32_t c = srcPx[sIdx];
                float cr = static_cast<float>(argbR(c));
                float cg = static_cast<float>(argbG(c));
                float cb = static_cast<float>(argbB(c));
                float baseW = vf.weight * rWeight;

                for (int hy = hy0; hy <= hy1; ++hy) {
                    float dyLr = (hy - oy) * invS;
                    for (int hx = hx0; hx <= hx1; ++hx) {
                        float dxLr = (hx - ox) * invS;
                        float dPerp = dxLr * ek.nx + dyLr * ek.ny;
                        float dPar  = dxLr * tx    + dyLr * ty;
                        float expo = dPerp * dPerp * ek.invSigPerp2 + dPar * dPar * ek.invSigPar2;
                        if (expo > 6.5f) continue;
                        float kw = baseW * std::exp(-expo);
                        int oIdx = hy * outW + hx;
                        accR[oIdx] += cr * kw;
                        accG[oIdx] += cg * kw;
                        accB[oIdx] += cb * kw;
                        accW[oIdx] += kw;
                    }
                }
            }
        }
    }
    kernels.clear(); kernels.shrink_to_fit();

    // Normalize initial HR estimate into Q4 fixed-point int16_t (16 units = 1 gray level)
    std::vector<int16_t> hrR(outPix), hrG(outPix), hrB(outPix);
    for (int hy = 0; hy < outH; ++hy) {
        float ryFallback = (hy + 0.5f) * invS - 0.5f;
        for (int hx = 0; hx < outW; ++hx) {
            int oIdx = hy * outW + hx;
            float wt = accW[oIdx];
            float fr, fg, fb;
            if (wt > 1e-4f) {
                float invW = 1.0f / wt;
                fr = accR[oIdx] * invW;
                fg = accG[oIdx] * invW;
                fb = accB[oIdx] * invW;
            } else {
                float rxFallback = (hx + 0.5f) * invS - 0.5f;
                int32_t c = sampleBilinearRgb(refPx, w, h, rxFallback, ryFallback);
                fr = static_cast<float>(argbR(c));
                fg = static_cast<float>(argbG(c));
                fb = static_cast<float>(argbB(c));
            }
            hrR[oIdx] = static_cast<int16_t>(clampInt(static_cast<int>(std::lround(fr * 16.0f)), 0, 4080));
            hrG[oIdx] = static_cast<int16_t>(clampInt(static_cast<int>(std::lround(fg * 16.0f)), 0, 4080));
            hrB[oIdx] = static_cast<int16_t>(clampInt(static_cast<int>(std::lround(fb * 16.0f)), 0, 4080));
        }
    }

    // 4. Multi-Frame Iterative Back-Projection (IBP, 3 iterations) with exact sensor box PSF
    const float halfFoot = 0.5f * upscale;
    const float ibpAlpha = 0.75f;
    for (int iter = 0; iter < 3; ++iter) {
        std::fill(accR.begin(), accR.end(), 0.0f);
        std::fill(accG.begin(), accG.end(), 0.0f);
        std::fill(accB.begin(), accB.end(), 0.0f);
        std::fill(accW.begin(), accW.end(), 0.0f);

        for (const auto &vf : validFrames) {
            const int32_t *srcPx = frames[vf.frameIdx];
            const bool isRef = (vf.frameIdx == refIdx);
            for (int sy = 0; sy < h; ++sy) {
                for (int sx = 0; sx < w; ++sx) {
                    int sIdx = sy * w + sx;
                    float rWeight = isRef ? 1.0f : (vf.robustness[sIdx] * (1.0f / 255.0f));
                    if (rWeight < 0.05f) continue;

                    float u = 0.0f, v = 0.0f;
                    if (!isRef) sampleTileFlow(vf.tileU, vf.tileV, tw, th, sx - vf.gU, sy - vf.gV, u, v);
                    float rx = sx - u;
                    float ry = sy - v;
                    if (rx < -0.5f || rx > w - 0.5f || ry < -0.5f || ry > h - 0.5f) continue;

                    float ox = (rx + 0.5f) * upscale - 0.5f;
                    float oy = (ry + 0.5f) * upscale - 0.5f;

                    float fLeft = ox - halfFoot, fRight = ox + halfFoot;
                    float fTop  = oy - halfFoot, fBot   = oy + halfFoot;
                    int hx0 = std::max(0, static_cast<int>(std::floor(fLeft + 0.5f)));
                    int hx1 = std::min(outW - 1, static_cast<int>(std::ceil(fRight - 0.5f)));
                    int hy0 = std::max(0, static_cast<int>(std::floor(fTop + 0.5f)));
                    int hy1 = std::min(outH - 1, static_cast<int>(std::ceil(fBot - 0.5f)));

                    float predR = 0.0f, predG = 0.0f, predB = 0.0f, psfSum = 0.0f;
                    for (int hy = hy0; hy <= hy1; ++hy) {
                        float wy = std::min(hy + 0.5f, fBot) - std::max(hy - 0.5f, fTop);
                        if (wy <= 0.0f) continue;
                        for (int hx = hx0; hx <= hx1; ++hx) {
                            float wx = std::min(hx + 0.5f, fRight) - std::max(hx - 0.5f, fLeft);
                            if (wx <= 0.0f) continue;
                            float pW = wx * wy;
                            int oIdx = hy * outW + hx;
                            predR += hrR[oIdx] * pW;
                            predG += hrG[oIdx] * pW;
                            predB += hrB[oIdx] * pW;
                            psfSum += pW;
                        }
                    }
                    if (psfSum < 1e-4f) continue;
                    float invPsf = (1.0f / 16.0f) / psfSum;
                    predR *= invPsf;
                    predG *= invPsf;
                    predB *= invPsf;

                    int32_t c = srcPx[sIdx];
                    float resR = clampFloat(static_cast<float>(argbR(c)) - predR, -48.0f, 48.0f);
                    float resG = clampFloat(static_cast<float>(argbG(c)) - predG, -48.0f, 48.0f);
                    float resB = clampFloat(static_cast<float>(argbB(c)) - predB, -48.0f, 48.0f);
                    float bpScale = vf.weight * rWeight;

                    for (int hy = hy0; hy <= hy1; ++hy) {
                        float wy = std::min(hy + 0.5f, fBot) - std::max(hy - 0.5f, fTop);
                        if (wy <= 0.0f) continue;
                        for (int hx = hx0; hx <= hx1; ++hx) {
                            float wx = std::min(hx + 0.5f, fRight) - std::max(hx - 0.5f, fLeft);
                            if (wx <= 0.0f) continue;
                            float pW = wx * wy * bpScale;
                            int oIdx = hy * outW + hx;
                            accR[oIdx] += resR * pW;
                            accG[oIdx] += resG * pW;
                            accB[oIdx] += resB * pW;
                            accW[oIdx] += pW;
                        }
                    }
                }
            }
        }

        for (int hy = 0; hy < outH; ++hy) {
            const int lrRow = std::min(h - 1, hy / upscale) * w;
            for (int hx = 0; hx < outW; ++hx) {
                const int oIdx = hy * outW + hx;
                float wt = accW[oIdx];
                if (wt > 1e-4f) {
                    float dg = detailGain[lrRow + std::min(w - 1, hx / upscale)];
                    float scale = (ibpAlpha * dg * 16.0f) / wt;
                    int nR = static_cast<int>(std::lround(hrR[oIdx] + accR[oIdx] * scale));
                    int nG = static_cast<int>(std::lround(hrG[oIdx] + accG[oIdx] * scale));
                    int nB = static_cast<int>(std::lround(hrB[oIdx] + accB[oIdx] * scale));
                    hrR[oIdx] = static_cast<int16_t>(clampInt(nR, 0, 4080));
                    hrG[oIdx] = static_cast<int16_t>(clampInt(nG, 0, 4080));
                    hrB[oIdx] = static_cast<int16_t>(clampInt(nB, 0, 4080));
                }
            }
        }
    }

    accR.clear(); accR.shrink_to_fit();
    accG.clear(); accG.shrink_to_fit();
    accB.clear(); accB.shrink_to_fit();
    accW.clear(); accW.shrink_to_fit();
    validFrames.clear(); validFrames.shrink_to_fit();

    // 5. Luma-Only Halo-Clamped Optical Micro-Contrast
    std::vector<float> hrY(outPix);
    for (int i = 0; i < outPix; ++i) {
        hrY[i] = (hrR[i] * 0.2126f + hrG[i] * 0.7152f + hrB[i] * 0.0722f) * (1.0f / 16.0f);
    }
    const float sharpenAmt = clampFloat(0.14f + 0.03f * std::max(0.0f, digitalZoom - 1.5f), 0.14f, 0.26f);

    for (int y = 0; y < outH; ++y) {
        int ym = std::max(0, y - 1), yp = std::min(outH - 1, y + 1);
        const int lrRow = std::min(h - 1, y / upscale) * w;
        for (int x = 0; x < outW; ++x) {
            int xm = std::max(0, x - 1), xp = std::min(outW - 1, x + 1);
            int idx = y * outW + x;
            float centerY = hrY[idx];
            float blurY = (
                hrY[ym * outW + xm] + 2.0f * hrY[ym * outW + x] + hrY[ym * outW + xp] +
                2.0f * hrY[y * outW + xm] + 4.0f * centerY + 2.0f * hrY[y * outW + xp] +
                hrY[yp * outW + xm] + 2.0f * hrY[yp * outW + x] + hrY[yp * outW + xp]
            ) * (1.0f / 16.0f);

            float minY = centerY, maxY = centerY;
            for (int yy = ym; yy <= yp; ++yy) {
                for (int xx = xm; xx <= xp; ++xx) {
                    float v = hrY[yy * outW + xx];
                    if (v < minY) minY = v;
                    if (v > maxY) maxY = v;
                }
            }
            float dg = detailGain[lrRow + std::min(w - 1, x / upscale)];
            float sharpY = clampFloat(centerY + (sharpenAmt * dg) * (centerY - blurY), minY - 6.0f, maxY + 6.0f);
            float deltaY = sharpY - centerY;

            int r = static_cast<int>(std::lround(hrR[idx] * (1.0f / 16.0f) + deltaY));
            int g = static_cast<int>(std::lround(hrG[idx] * (1.0f / 16.0f) + deltaY));
            int b = static_cast<int>(std::lround(hrB[idx] * (1.0f / 16.0f) + deltaY));
            outPixels[idx] = packArgb(255, r, g, b);
        }
    }
    detailGain.clear(); detailGain.shrink_to_fit();

    const int fusedCount = static_cast<int>(altUsedCount + 1);
    if (outMetrics) {
        outMetrics[0] = static_cast<float>(refIdx);
        outMetrics[1] = static_cast<float>(fusedCount);
        outMetrics[2] = altUsedCount > 0 ? static_cast<float>(sumSubPixelShift / altUsedCount) : 0.0f;
        outMetrics[3] = altUsedCount > 0 ? static_cast<float>(sumRmse / altUsedCount) : 0.0f;
        outMetrics[4] = static_cast<float>(upscale);
    }
    return fusedCount;
}

} // namespace

extern "C" {

JNIEXPORT jfloat JNICALL
Java_com_littlekenzy_lumencam_feature_superres_processing_NativeSuperResBridge_nativeFrameSharpness(
    JNIEnv *env, jobject, jintArray jPixels, jint w, jint h) {
    jint *px = env->GetIntArrayElements(jPixels, nullptr);
    float q = 0.0f;
    if (px) {
        q = computeFrameSharpness(reinterpret_cast<const int32_t *>(px), w, h);
        env->ReleaseIntArrayElements(jPixels, px, JNI_ABORT);
    }
    return q;
}

JNIEXPORT jint JNICALL
Java_com_littlekenzy_lumencam_feature_superres_processing_NativeSuperResBridge_nativeSuperResolve(
    JNIEnv *env, jobject, jobjectArray jFrames, jint w, jint h, jint upscale, jfloat digitalZoom,
    jintArray jOutPixels, jfloatArray jOutMetrics) {
    const int nFrames = env->GetArrayLength(jFrames);
    std::vector<jintArray> fArrs(nFrames);
    std::vector<jint *> fPtrs(nFrames, nullptr);
    std::vector<const int32_t *> frames(nFrames, nullptr);

    for (int i = 0; i < nFrames; ++i) {
        fArrs[i] = static_cast<jintArray>(env->GetObjectArrayElement(jFrames, i));
        if (fArrs[i] != nullptr) {
            fPtrs[i] = env->GetIntArrayElements(fArrs[i], nullptr);
            frames[i] = reinterpret_cast<const int32_t *>(fPtrs[i]);
        }
    }
    jint *outPx = env->GetIntArrayElements(jOutPixels, nullptr);
    jfloat *outMetrics = jOutMetrics ? env->GetFloatArrayElements(jOutMetrics, nullptr) : nullptr;

    int fused = 0;
    if (outPx && nFrames > 0) {
        fused = runSuperResolve(
            frames, w, h, upscale, digitalZoom,
            reinterpret_cast<int32_t *>(outPx), outMetrics
        );
    }

    if (outPx) env->ReleaseIntArrayElements(jOutPixels, outPx, 0);
    if (outMetrics) env->ReleaseFloatArrayElements(jOutMetrics, outMetrics, 0);
    for (int i = 0; i < nFrames; ++i) {
        if (fPtrs[i]) env->ReleaseIntArrayElements(fArrs[i], fPtrs[i], JNI_ABORT);
    }
    return fused;
}

} // extern "C"
