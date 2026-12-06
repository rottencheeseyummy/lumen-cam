#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

namespace {

inline int clampInt(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }
inline float clampF(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

inline int argbR(int32_t c) { return (c >> 16) & 0xFF; }
inline int argbG(int32_t c) { return (c >> 8) & 0xFF; }
inline int argbB(int32_t c) { return c & 0xFF; }
inline int32_t packArgb(int a, int r, int g, int b) {
    return ((a & 0xFF) << 24) | ((clampInt(r, 0, 255) & 0xFF) << 16) |
           ((clampInt(g, 0, 255) & 0xFF) << 8) | (clampInt(b, 0, 255) & 0xFF);
}

inline uint32_t xorshift32(uint32_t &state) {
    uint32_t x = state;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    state = x;
    return x;
}

/**
 * Diffusion initialization for hole pixels so PatchMatch starts with smooth boundary colours
 * instead of black/garbage.
 */
void diffuseInitialize(std::vector<int32_t> &img, const uint8_t *mask, int w, int h, int iterations) {
    std::vector<uint8_t> filled(w * h);
    for (int i = 0; i < w * h; ++i) filled[i] = (mask[i] < 128) ? 1 : 0;

    std::vector<int32_t> next = img;
    std::vector<uint8_t> nextFilled = filled;
    const int dx[8] = {-1, 0, 1, -1, 1, -1, 0, 1};
    const int dy[8] = {-1, -1, -1, 0, 0, 1, 1, 1};

    for (int it = 0; it < iterations; ++it) {
        bool anyRemaining = false;
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                int idx = y * w + x;
                if (filled[idx]) continue;
                int sr = 0, sg = 0, sb = 0, cnt = 0;
                for (int k = 0; k < 8; ++k) {
                    int nx = x + dx[k], ny = y + dy[k];
                    if (nx >= 0 && nx < w && ny >= 0 && ny < h) {
                        int nIdx = ny * w + nx;
                        if (filled[nIdx]) {
                            sr += argbR(img[nIdx]);
                            sg += argbG(img[nIdx]);
                            sb += argbB(img[nIdx]);
                            cnt++;
                        }
                    }
                }
                if (cnt > 0) {
                    next[idx] = packArgb(255, sr / cnt, sg / cnt, sb / cnt);
                    nextFilled[idx] = 1;
                } else {
                    anyRemaining = true;
                }
            }
        }
        img.swap(next);
        filled.swap(nextFilled);
        next = img;
        nextFilled = filled;
        if (!anyRemaining) break;
    }
    // Smooth harmonic relaxation inside the mask for 8 passes
    for (int it = 0; it < 8; ++it) {
        for (int y = 1; y < h - 1; ++y) {
            for (int x = 1; x < w - 1; ++x) {
                int idx = y * w + x;
                if (mask[idx] < 128) continue;
                int32_t c0 = img[idx - 1], c1 = img[idx + 1], c2 = img[idx - w], c3 = img[idx + w];
                int r = (argbR(c0) + argbR(c1) + argbR(c2) + argbR(c3)) >> 2;
                int g = (argbG(c0) + argbG(c1) + argbG(c2) + argbG(c3)) >> 2;
                int b = (argbB(c0) + argbB(c1) + argbB(c2) + argbB(c3)) >> 2;
                next[idx] = packArgb(255, r, g, b);
            }
        }
        img.swap(next);
    }
}

void patchMatchLevel(int32_t *pixels, const uint8_t *mask, int w, int h, int seed, int patchRadius, bool alreadyInit) {
    const int n = w * h;
    std::vector<int32_t> work(pixels, pixels + n);
    if (!alreadyInit) {
        diffuseInitialize(work, mask, w, h, std::max(w, h));
    }

    // Build list of valid source centres (patches completely outside the mask)
    std::vector<uint8_t> validSrc(n, 0);
    std::vector<int> validIndices;
    validIndices.reserve(n / 2);
    for (int y = patchRadius; y < h - patchRadius; ++y) {
        for (int x = patchRadius; x < w - patchRadius; ++x) {
            bool ok = true;
            for (int dy = -patchRadius; dy <= patchRadius && ok; ++dy) {
                const uint8_t *mRow = mask + (y + dy) * w;
                for (int dx = -patchRadius; dx <= patchRadius; ++dx) {
                    if (mRow[x + dx] >= 128) { ok = false; break; }
                }
            }
            if (ok) {
                validSrc[y * w + x] = 1;
                validIndices.push_back(y * w + x);
            }
        }
    }
    if (validIndices.empty()) {
        std::copy(work.begin(), work.end(), pixels);
        return;
    }

    int minX = w, minY = h, maxX = -1, maxY = -1;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            if (mask[y * w + x] >= 128) {
                if (x < minX) minX = x;
                if (y < minY) minY = y;
                if (x > maxX) maxX = x;
                if (y > maxY) maxY = y;
            }
        }
    }
    if (maxX < minX) return;
    minX = clampInt(minX - patchRadius * 2, patchRadius, w - patchRadius - 1);
    minY = clampInt(minY - patchRadius * 2, patchRadius, h - patchRadius - 1);
    maxX = clampInt(maxX + patchRadius * 2, patchRadius, w - patchRadius - 1);
    maxY = clampInt(maxY + patchRadius * 2, patchRadius, h - patchRadius - 1);

    std::vector<int> nnfX(n, 0);
    std::vector<int> nnfY(n, 0);
    std::vector<int> nnfD(n, 0x3FFFFFFF);
    uint32_t rng = static_cast<uint32_t>(seed == 0 ? 0x9E3779B9u : seed * 2654435761u);

    auto patchDist = [&](int ax, int ay, int bx, int by) -> int {
        int sum = 0;
        for (int dy = -patchRadius; dy <= patchRadius; ++dy) {
            const int32_t *rowA = work.data() + (ay + dy) * w;
            const int32_t *rowB = work.data() + (by + dy) * w;
            for (int dx = -patchRadius; dx <= patchRadius; ++dx) {
                int32_t ca = rowA[ax + dx];
                int32_t cb = rowB[bx + dx];
                int dr = argbR(ca) - argbR(cb);
                int dg = argbG(ca) - argbG(cb);
                int db = argbB(ca) - argbB(cb);
                sum += dr * dr + dg * dg + db * db;
            }
        }
        return sum;
    };

    const int numValid = static_cast<int>(validIndices.size());
    for (int y = minY; y <= maxY; ++y) {
        for (int x = minX; x <= maxX; ++x) {
            int idx = y * w + x;
            int pick = validIndices[xorshift32(rng) % numValid];
            int sx = pick % w, sy = pick / w;
            nnfX[idx] = sx;
            nnfY[idx] = sy;
            nnfD[idx] = patchDist(x, y, sx, sy);
        }
    }

    const int emIters = 5;
    const int pmIters = 4;
    std::vector<float> accR(n), accG(n), accB(n), accW(n);

    for (int em = 0; em < emIters; ++em) {
        for (int it = 0; it < pmIters; ++it) {
            bool rev = (it & 1) != 0;
            int yStart = rev ? maxY : minY;
            int yEnd = rev ? minY - 1 : maxY + 1;
            int yStep = rev ? -1 : 1;
            int xStart = rev ? maxX : minX;
            int xEnd = rev ? minX - 1 : maxX + 1;
            int xStep = rev ? -1 : 1;

            for (int y = yStart; y != yEnd; y += yStep) {
                for (int x = xStart; x != xEnd; x += xStep) {
                    int idx = y * w + x;
                    int bestX = nnfX[idx], bestY = nnfY[idx], bestD = nnfD[idx];

                    int nx = x - xStep;
                    if (nx >= minX && nx <= maxX) {
                        int cx = nnfX[y * w + nx] + xStep;
                        int cy = nnfY[y * w + nx];
                        if (cx >= patchRadius && cx < w - patchRadius && validSrc[cy * w + cx]) {
                            int d = patchDist(x, y, cx, cy);
                            if (d < bestD) { bestD = d; bestX = cx; bestY = cy; }
                        }
                    }
                    int ny = y - yStep;
                    if (ny >= minY && ny <= maxY) {
                        int cx = nnfX[ny * w + x];
                        int cy = nnfY[ny * w + x] + yStep;
                        if (cy >= patchRadius && cy < h - patchRadius && validSrc[cy * w + cx]) {
                            int d = patchDist(x, y, cx, cy);
                            if (d < bestD) { bestD = d; bestX = cx; bestY = cy; }
                        }
                    }

                    int radius = std::max(w, h) / 2;
                    while (radius >= 2) {
                        int rx = clampInt(bestX + static_cast<int>(xorshift32(rng) % (radius * 2 + 1)) - radius, patchRadius, w - patchRadius - 1);
                        int ry = clampInt(bestY + static_cast<int>(xorshift32(rng) % (radius * 2 + 1)) - radius, patchRadius, h - patchRadius - 1);
                        if (validSrc[ry * w + rx]) {
                            int d = patchDist(x, y, rx, ry);
                            if (d < bestD) { bestD = d; bestX = rx; bestY = ry; }
                        }
                        radius >>= 1;
                    }
                    nnfX[idx] = bestX;
                    nnfY[idx] = bestY;
                    nnfD[idx] = bestD;
                }
            }
        }

        // Sharp coherent voting (exponential penalty on bad patches prevents muddy blurring)
        std::fill(accR.begin(), accR.end(), 0.0f);
        std::fill(accG.begin(), accG.end(), 0.0f);
        std::fill(accB.begin(), accB.end(), 0.0f);
        std::fill(accW.begin(), accW.end(), 0.0f);

        for (int y = minY; y <= maxY; ++y) {
            for (int x = minX; x <= maxX; ++x) {
                int idx = y * w + x;
                int sx = nnfX[idx], sy = nnfY[idx];
                float normD = nnfD[idx] / static_cast<float>((2 * patchRadius + 1) * (2 * patchRadius + 1) * 3);
                float weight = std::exp(-normD / 450.0f) + 1e-4f;
                for (int dy = -patchRadius; dy <= patchRadius; ++dy) {
                    int ty = y + dy;
                    const int32_t *srcRow = pixels + (sy + dy) * w;
                    for (int dx = -patchRadius; dx <= patchRadius; ++dx) {
                        int tx = x + dx;
                        int tIdx = ty * w + tx;
                        if (mask[tIdx] < 128) continue;
                        int32_t sc = srcRow[sx + dx];
                        accR[tIdx] += argbR(sc) * weight;
                        accG[tIdx] += argbG(sc) * weight;
                        accB[tIdx] += argbB(sc) * weight;
                        accW[tIdx] += weight;
                    }
                }
            }
        }

        for (int y = minY; y <= maxY; ++y) {
            for (int x = minX; x <= maxX; ++x) {
                int idx = y * w + x;
                if (mask[idx] >= 128 && accW[idx] > 1e-5f) {
                    float inv = 1.0f / accW[idx];
                    work[idx] = packArgb(255, static_cast<int>(accR[idx] * inv), static_cast<int>(accG[idx] * inv), static_cast<int>(accB[idx] * inv));
                }
            }
        }
    }

    for (int i = 0; i < n; ++i) {
        if (mask[i] >= 128) pixels[i] = work[i];
    }
}

/**
 * Multi-scale coarse-to-fine PatchMatch inpainting pyramid: solves global structure at 1/2 scale
 * first, upsamples into full-resolution holes, then refines fine textures at full resolution.
 */
void patchMatchInpaint(int32_t *pixels, const uint8_t *mask, int w, int h, int seed, int patchRadius) {
    bool didCoarse = false;
    if (w >= 160 && h >= 160) {
        int cw = w / 2, ch = h / 2;
        std::vector<int32_t> cPx(cw * ch);
        std::vector<uint8_t> cMask(cw * ch);
        for (int y = 0; y < ch; ++y) {
            for (int x = 0; x < cw; ++x) {
                int sx = x * 2, sy = y * 2;
                int32_t p0 = pixels[sy * w + sx];
                int32_t p1 = pixels[sy * w + sx + 1];
                int32_t p2 = pixels[(sy + 1) * w + sx];
                int32_t p3 = pixels[(sy + 1) * w + sx + 1];
                cPx[y * cw + x] = packArgb(
                    255,
                    (argbR(p0) + argbR(p1) + argbR(p2) + argbR(p3)) >> 2,
                    (argbG(p0) + argbG(p1) + argbG(p2) + argbG(p3)) >> 2,
                    (argbB(p0) + argbB(p1) + argbB(p2) + argbB(p3)) >> 2
                );
                uint8_t m = std::max(std::max(mask[sy * w + sx], mask[sy * w + sx + 1]),
                                     std::max(mask[(sy + 1) * w + sx], mask[(sy + 1) * w + sx + 1]));
                cMask[y * cw + x] = m;
            }
        }
        patchMatchLevel(cPx.data(), cMask.data(), cw, ch, seed, std::max(3, patchRadius), false);
        // Upsample coarse fill into full-res hole pixels as warm structure prior
        for (int y = 0; y < h; ++y) {
            int cy = std::min(ch - 1, y / 2);
            for (int x = 0; x < w; ++x) {
                int idx = y * w + x;
                if (mask[idx] >= 128) {
                    pixels[idx] = cPx[cy * cw + std::min(cw - 1, x / 2)];
                }
            }
        }
        didCoarse = true;
    }
    patchMatchLevel(pixels, mask, w, h, seed + 17, patchRadius, didCoarse);
}

/**
 * Thin-structure sky-gradient directional inpainting (ideal for power lines and wires against sky):
 * interpolates smoothly perpendicular to the wire direction so sky gradients & clouds stay spotless.
 */
void thinWireInpaint(int32_t *pixels, const uint8_t *mask, int w, int h) {
    std::vector<int32_t> out(pixels, pixels + w * h);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            int idx = y * w + x;
            int m = mask[idx];
            if (m < 32) continue;

            // Sample clean pixels along 4 directions (vertical, horizontal, two diagonals) and pick
            // the narrowest clean bracket (which is perpendicular to the thin wire).
            const int dirs[4][2] = {{0, 1}, {1, 0}, {1, 1}, {1, -1}};
            int bestSpan = 9999;
            float bestR = 0, bestG = 0, bestB = 0;

            for (int d = 0; d < 4; ++d) {
                int dx = dirs[d][0], dy = dirs[d][1];
                int stepNeg = 1, stepPos = 1;
                while (stepNeg <= 18) {
                    int nx = x - dx * stepNeg, ny = y - dy * stepNeg;
                    if (nx < 0 || nx >= w || ny < 0 || ny >= h) { stepNeg = 999; break; }
                    if (mask[ny * w + nx] < 32) break;
                    stepNeg++;
                }
                while (stepPos <= 18) {
                    int nx = x + dx * stepPos, ny = y + dy * stepPos;
                    if (nx < 0 || nx >= w || ny < 0 || ny >= h) { stepPos = 999; break; }
                    if (mask[ny * w + nx] < 32) break;
                    stepPos++;
                }
                int span = stepNeg + stepPos;
                if (span < bestSpan && stepNeg <= 18 && stepPos <= 18) {
                    bestSpan = span;
                    int32_t cNeg = pixels[(y - dy * stepNeg) * w + (x - dx * stepNeg)];
                    int32_t cPos = pixels[(y + dy * stepPos) * w + (x + dx * stepPos)];
                    float frac = static_cast<float>(stepNeg) / static_cast<float>(span);
                    bestR = argbR(cNeg) * (1.0f - frac) + argbR(cPos) * frac;
                    bestG = argbG(cNeg) * (1.0f - frac) + argbG(cPos) * frac;
                    bestB = argbB(cNeg) * (1.0f - frac) + argbB(cPos) * frac;
                }
            }
            if (bestSpan < 9999) {
                float alpha = m / 255.0f;
                int32_t o = pixels[idx];
                int r = static_cast<int>(argbR(o) * (1.0f - alpha) + bestR * alpha);
                int g = static_cast<int>(argbG(o) * (1.0f - alpha) + bestG * alpha);
                int b = static_cast<int>(argbB(o) * (1.0f - alpha) + bestB * alpha);
                out[idx] = packArgb(255, r, g, b);
            }
        }
    }
    std::copy(out.begin(), out.end(), pixels);
}

/**
 * Dark-Channel Prior dehaze + local contrast recovery + highlight bloom/glow suppression
 * for cleaning lens smudges, oil haze, fingerprints and fog.
 */
void dehazeAndCleanLens(int32_t *pixels, int w, int h, float strength) {
    if (strength <= 0.01f) return;
    const int n = w * h;
    std::vector<float> minCh(n);
    for (int i = 0; i < n; ++i) {
        int r = argbR(pixels[i]), g = argbG(pixels[i]), b = argbB(pixels[i]);
        minCh[i] = std::min(r, std::min(g, b)) / 255.0f;
    }

    // Separable box minimum (radius 7) approximates Dark Channel Prior in O(N)
    const int rad = 7;
    std::vector<float> tmp(n), dark(n);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            float m = 1.0f;
            int x0 = std::max(0, x - rad), x1 = std::min(w - 1, x + rad);
            for (int k = x0; k <= x1; ++k) m = std::min(m, minCh[y * w + k]);
            tmp[y * w + x] = m;
        }
    }
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            float m = 1.0f;
            int y0 = std::max(0, y - rad), y1 = std::min(h - 1, y + rad);
            for (int k = y0; k <= y1; ++k) m = std::min(m, tmp[k * w + x]);
            dark[y * w + x] = m;
        }
    }

    // Estimate atmospheric veil A from top 0.5% brightest dark-channel pixels
    float sumR = 0, sumG = 0, sumB = 0;
    int cnt = 0;
    for (int i = 0; i < n; i += 4) {
        if (dark[i] > 0.65f) {
            sumR += argbR(pixels[i]);
            sumG += argbG(pixels[i]);
            sumB += argbB(pixels[i]);
            cnt++;
        }
    }
    float airR = cnt > 8 ? clampF((sumR / cnt) / 255.0f, 0.72f, 0.96f) : 0.88f;
    float airG = cnt > 8 ? clampF((sumG / cnt) / 255.0f, 0.72f, 0.96f) : 0.88f;
    float airB = cnt > 8 ? clampF((sumB / cnt) / 255.0f, 0.72f, 0.96f) : 0.88f;

    // Smooth dark channel to prevent halo artefacts around edges
    std::vector<float> smoothDark(n);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            float acc = 0.0f;
            int c = 0;
            for (int dy = -2; dy <= 2; ++dy) {
                int ny = clampInt(y + dy, 0, h - 1);
                for (int dx = -2; dx <= 2; ++dx) {
                    acc += dark[ny * w + clampInt(x + dx, 0, w - 1)];
                    c++;
                }
            }
            smoothDark[y * w + x] = acc / c;
        }
    }

    const float omega = 0.78f * clampF(strength, 0.0f, 1.0f);
    for (int i = 0; i < n; ++i) {
        float t = std::max(0.28f, 1.0f - omega * smoothDark[i]);
        float r = argbR(pixels[i]) / 255.0f;
        float g = argbG(pixels[i]) / 255.0f;
        float b = argbB(pixels[i]) / 255.0f;

        float nr = clampF((r - airR) / t + airR, 0.0f, 1.0f);
        float ng = clampF((g - airG) / t + airG, 0.0f, 1.0f);
        float nb = clampF((b - airB) / t + airB, 0.0f, 1.0f);

        // Gentle local contrast S-curve + glow suppression
        float luma = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb;
        float contrastGain = 1.0f + 0.14f * strength;
        nr = clampF((nr - 0.5f) * contrastGain + 0.5f, 0.0f, 1.0f);
        ng = clampF((ng - 0.5f) * contrastGain + 0.5f, 0.0f, 1.0f);
        nb = clampF((nb - 0.5f) * contrastGain + 0.5f, 0.0f, 1.0f);
        if (luma > 0.75f) {
            float glowDamp = 1.0f - 0.08f * strength * ((luma - 0.75f) / 0.25f);
            nr *= glowDamp; ng *= glowDamp; nb *= glowDamp;
        }
        pixels[i] = packArgb(255, static_cast<int>(nr * 255.0f), static_cast<int>(ng * 255.0f), static_cast<int>(nb * 255.0f));
    }
}

/**
 * Gradient-layer glass reflection suppression: separates low-frequency specular reflection veil
 * and restores transmitted scene saturation/contrast. Returns confidence [0..1].
 */
float suppressGlassReflection(int32_t *pixels, int w, int h, float strength) {
    const int n = w * h;
    std::vector<float> rCh(n), gCh(n), bCh(n);
    std::vector<float> blurR(n), blurG(n), blurB(n);
    for (int i = 0; i < n; ++i) {
        rCh[i] = argbR(pixels[i]) / 255.0f;
        gCh[i] = argbG(pixels[i]) / 255.0f;
        bCh[i] = argbB(pixels[i]) / 255.0f;
    }

    // Wide separable box filter estimates diffuse specular reflection veil
    const int rad = std::max(4, std::min(w, h) / 48);
    std::vector<float> tr(n), tg(n), tb(n);
    for (int y = 0; y < h; ++y) {
        float sr = 0, sg = 0, sb = 0;
        int win = 0;
        for (int x = 0; x <= std::min(rad, w - 1); ++x) {
            sr += rCh[y * w + x]; sg += gCh[y * w + x]; sb += bCh[y * w + x]; win++;
        }
        for (int x = 0; x < w; ++x) {
            tr[y * w + x] = sr / win; tg[y * w + x] = sg / win; tb[y * w + x] = sb / win;
            int addX = x + rad + 1;
            int remX = x - rad;
            if (addX < w) { sr += rCh[y * w + addX]; sg += gCh[y * w + addX]; sb += bCh[y * w + addX]; win++; }
            if (remX >= 0) { sr -= rCh[y * w + remX]; sg -= gCh[y * w + remX]; sb -= bCh[y * w + remX]; win--; }
        }
    }
    for (int x = 0; x < w; ++x) {
        float sr = 0, sg = 0, sb = 0;
        int win = 0;
        for (int y = 0; y <= std::min(rad, h - 1); ++y) {
            sr += tr[y * w + x]; sg += tg[y * w + x]; sb += tb[y * w + x]; win++;
        }
        for (int y = 0; y < h; ++y) {
            blurR[y * w + x] = sr / win; blurG[y * w + x] = sg / win; blurB[y * w + x] = sb / win;
            int addY = y + rad + 1;
            int remY = y - rad;
            if (addY < h) { sr += tr[addY * w + x]; sg += tg[addY * w + x]; sb += tb[addY * w + x]; win++; }
            if (remY >= 0) { sr -= tr[remY * w + x]; sg -= tg[remY * w + x]; sb -= tb[remY * w + x]; win--; }
        }
    }

    int specularCount = 0;
    const float k = clampF(strength, 0.0f, 1.0f);
    for (int i = 0; i < n; ++i) {
        float minRgb = std::min(rCh[i], std::min(gCh[i], bCh[i]));
        float maxRgb = std::max(rCh[i], std::max(gCh[i], bCh[i]));
        float sat = maxRgb > 1e-4f ? (maxRgb - minRgb) / maxRgb : 0.0f;
        float veilLuma = 0.2126f * blurR[i] + 0.7152f * blurG[i] + 0.0722f * blurB[i];
        // Specular window reflections have high luminance + low local saturation
        float reflWeight = clampF((veilLuma - 0.32f) * 1.4f, 0.0f, 1.0f) * (1.0f - sat * 0.72f);
        if (reflWeight > 0.28f) specularCount++;

        float sub = reflWeight * k * 0.42f;
        float nr = clampF((rCh[i] - blurR[i] * sub) / std::max(0.55f, 1.0f - sub), 0.0f, 1.0f);
        float ng = clampF((gCh[i] - blurG[i] * sub) / std::max(0.55f, 1.0f - sub), 0.0f, 1.0f);
        float nb = clampF((bCh[i] - blurB[i] * sub) / std::max(0.55f, 1.0f - sub), 0.0f, 1.0f);
        pixels[i] = packArgb(255, static_cast<int>(nr * 255.0f), static_cast<int>(ng * 255.0f), static_cast<int>(nb * 255.0f));
    }
    float coverage = static_cast<float>(specularCount) / static_cast<float>(std::max(1, n));
    return clampF(coverage * 3.5f, 0.0f, 1.0f);
}

/**
 * Computes fast lens smudge / haze score in [0..1] from an ARGB frame:
 * combines dark-channel veil elevation + low local contrast + bright bloom halos.
 */
float computeHazeScore(const int32_t *pixels, int w, int h) {
    if (w < 8 || h < 8) return 0.0f;
    double darkSum = 0.0;
    double gradSum = 0.0;
    double glowCount = 0.0;
    int samples = 0;

    for (int y = 1; y < h - 1; y += 2) {
        for (int x = 1; x < w - 1; x += 2) {
            int32_t c = pixels[y * w + x];
            int r = argbR(c), g = argbG(c), b = argbB(c);
            int minC = std::min(r, std::min(g, b));
            int luma = (r * 54 + g * 183 + b * 19) >> 8;

            int32_t cr = pixels[y * w + x + 1];
            int32_t cb = pixels[(y + 1) * w + x];
            int lr = (argbR(cr) * 54 + argbG(cr) * 183 + argbB(cr) * 19) >> 8;
            int lb = (argbR(cb) * 54 + argbG(cb) * 183 + argbB(cb) * 19) >> 8;

            darkSum += minC / 255.0;
            gradSum += (std::abs(luma - lr) + std::abs(luma - lb)) / 255.0;
            if (luma > 205 && std::abs(luma - lr) < 8) glowCount += 1.0;
            samples++;
        }
    }
    if (samples == 0) return 0.0f;
    double meanDark = darkSum / samples;
    double meanGrad = gradSum / samples;
    double glowFrac = glowCount / samples;
    // Dirty lens signature: elevated dark floor (>0.32), suppressed local edges (<0.055), and/or foggy glow halos
    float darkFactor = clampF(static_cast<float>((meanDark - 0.24) / 0.35), 0.0f, 1.0f);
    float lowContrast = clampF(static_cast<float>((0.075 - meanGrad) / 0.055), 0.0f, 1.0f);
    float glowFactor = clampF(static_cast<float>(glowFrac * 3.0), 0.0f, 1.0f);
    return clampF(darkFactor * 0.45f + lowContrast * 0.40f + glowFactor * 0.15f, 0.0f, 1.0f);
}

/**
 * Edge-snapping mask refinement: expands or contracts a coarse brush/tap mask toward strong
 * colour boundaries in the underlying image.
 */
void edgeSnapMask(const int32_t *pixels, uint8_t *mask, int w, int h, int radius) {
    const int n = w * h;
    // Compute mean colour inside seed mask
    double sr = 0, sg = 0, sb = 0;
    int cnt = 0;
    for (int i = 0; i < n; ++i) {
        if (mask[i] >= 160) {
            sr += argbR(pixels[i]); sg += argbG(pixels[i]); sb += argbB(pixels[i]); cnt++;
        }
    }
    if (cnt == 0) return;
    float mr = static_cast<float>(sr / cnt), mg = static_cast<float>(sg / cnt), mb = static_cast<float>(sb / cnt);

    std::vector<uint8_t> out(mask, mask + n);
    for (int it = 0; it < std::max(1, radius); ++it) {
        for (int y = 1; y < h - 1; ++y) {
            for (int x = 1; x < w - 1; ++x) {
                int idx = y * w + x;
                if (mask[idx] >= 128) continue;
                bool touchesMask = (mask[idx - 1] >= 160) || (mask[idx + 1] >= 160) ||
                                   (mask[idx - w] >= 160) || (mask[idx + w] >= 160);
                if (!touchesMask) continue;
                int32_t c = pixels[idx];
                float dr = argbR(c) - mr, dg = argbG(c) - mg, db = argbB(c) - mb;
                float dist = std::sqrt(dr * dr + dg * dg + db * db);
                if (dist < 42.0f) {
                    out[idx] = 220;
                }
            }
        }
        std::copy(out.begin(), out.end(), mask);
    }
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_littlekenzy_lumencam_feature_eraser_data_NativeEraserBridge_nativePatchMatchInpaint(
    JNIEnv *env, jobject, jintArray jPixels, jbyteArray jMask, jint w, jint h, jint seed, jint patchRadius) {
    jint *pixels = env->GetIntArrayElements(jPixels, nullptr);
    jbyte *mask = env->GetByteArrayElements(jMask, nullptr);
    if (pixels && mask && w > 4 && h > 4) {
        patchMatchInpaint(reinterpret_cast<int32_t *>(pixels), reinterpret_cast<const uint8_t *>(mask), w, h, seed, clampInt(patchRadius, 2, 5));
    }
    if (pixels) env->ReleaseIntArrayElements(jPixels, pixels, 0);
    if (mask) env->ReleaseByteArrayElements(jMask, mask, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_littlekenzy_lumencam_feature_eraser_data_NativeEraserBridge_nativeThinWireInpaint(
    JNIEnv *env, jobject, jintArray jPixels, jbyteArray jMask, jint w, jint h) {
    jint *pixels = env->GetIntArrayElements(jPixels, nullptr);
    jbyte *mask = env->GetByteArrayElements(jMask, nullptr);
    if (pixels && mask && w > 4 && h > 4) {
        thinWireInpaint(reinterpret_cast<int32_t *>(pixels), reinterpret_cast<const uint8_t *>(mask), w, h);
    }
    if (pixels) env->ReleaseIntArrayElements(jPixels, pixels, 0);
    if (mask) env->ReleaseByteArrayElements(jMask, mask, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_littlekenzy_lumencam_feature_eraser_data_NativeEraserBridge_nativeDehazeLens(
    JNIEnv *env, jobject, jintArray jPixels, jint w, jint h, jfloat strength) {
    jint *pixels = env->GetIntArrayElements(jPixels, nullptr);
    if (pixels && w > 8 && h > 8) {
        dehazeAndCleanLens(reinterpret_cast<int32_t *>(pixels), w, h, strength);
    }
    if (pixels) env->ReleaseIntArrayElements(jPixels, pixels, 0);
}

JNIEXPORT jfloat JNICALL
Java_com_littlekenzy_lumencam_feature_eraser_data_NativeEraserBridge_nativeSuppressReflection(
    JNIEnv *env, jobject, jintArray jPixels, jint w, jint h, jfloat strength) {
    jint *pixels = env->GetIntArrayElements(jPixels, nullptr);
    float conf = 0.0f;
    if (pixels && w > 8 && h > 8) {
        conf = suppressGlassReflection(reinterpret_cast<int32_t *>(pixels), w, h, strength);
    }
    if (pixels) env->ReleaseIntArrayElements(jPixels, pixels, 0);
    return conf;
}

JNIEXPORT jfloat JNICALL
Java_com_littlekenzy_lumencam_feature_eraser_data_NativeEraserBridge_nativeComputeHazeScore(
    JNIEnv *env, jobject, jintArray jPixels, jint w, jint h) {
    jint *pixels = env->GetIntArrayElements(jPixels, nullptr);
    float score = 0.0f;
    if (pixels && w > 8 && h > 8) {
        score = computeHazeScore(reinterpret_cast<const int32_t *>(pixels), w, h);
    }
    if (pixels) env->ReleaseIntArrayElements(jPixels, pixels, JNI_ABORT);
    return score;
}

JNIEXPORT void JNICALL
Java_com_littlekenzy_lumencam_feature_eraser_data_NativeEraserBridge_nativeEdgeSnapMask(
    JNIEnv *env, jobject, jintArray jPixels, jbyteArray jMask, jint w, jint h, jint radius) {
    jint *pixels = env->GetIntArrayElements(jPixels, nullptr);
    jbyte *mask = env->GetByteArrayElements(jMask, nullptr);
    if (pixels && mask && w > 4 && h > 4) {
        edgeSnapMask(reinterpret_cast<const int32_t *>(pixels), reinterpret_cast<uint8_t *>(mask), w, h, radius);
    }
    if (pixels) env->ReleaseIntArrayElements(jPixels, pixels, JNI_ABORT);
    if (mask) env->ReleaseByteArrayElements(jMask, mask, 0);
}

} // extern "C"
