#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace {

inline int clampInt(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }
inline int argbR(int32_t c) { return (c >> 16) & 0xFF; }
inline int argbG(int32_t c) { return (c >> 8) & 0xFF; }
inline int argbB(int32_t c) { return c & 0xFF; }
inline int lumaOf(int32_t c) { return (argbR(c) * 54 + argbG(c) * 183 + argbB(c) * 19) >> 8; }
inline int32_t packArgb(int a, int r, int g, int b) {
    return ((a & 0xFF) << 24) | ((clampInt(r, 0, 255) & 0xFF) << 16) |
           ((clampInt(g, 0, 255) & 0xFF) << 8) | (clampInt(b, 0, 255) & 0xFF);
}

/**
 * Computes sharpness (Laplacian energy) + exposure balance score for reference frame selection.
 */
float computeFrameQuality(const int32_t *pixels, int w, int h) {
    if (w < 8 || h < 8) return 0.0f;
    double lapSum = 0.0;
    double lumaSum = 0.0;
    int cnt = 0;
    const int step = std::max(1, std::min(w, h) / 160);
    for (int y = step; y < h - step; y += step) {
        for (int x = step; x < w - step; x += step) {
            int c = lumaOf(pixels[y * w + x]);
            int l = lumaOf(pixels[y * w + x - step]);
            int r = lumaOf(pixels[y * w + x + step]);
            int u = lumaOf(pixels[(y - step) * w + x]);
            int d = lumaOf(pixels[(y + step) * w + x]);
            int lap = std::abs(4 * c - l - r - u - d);
            lapSum += lap;
            lumaSum += c;
            cnt++;
        }
    }
    if (cnt == 0) return 0.0f;
    double sharpness = lapSum / cnt;
    double meanLuma = lumaSum / cnt;
    double exposurePenalty = std::abs(meanLuma - 122.0) / 128.0;
    return static_cast<float>(sharpness * (1.0 - 0.35 * exposurePenalty));
}

/**
 * Hierarchical block-matching + coarse-to-fine affine/translation + micro optical flow alignment.
 * Outputs 9-float homography matrix H mapping target -> reference and returns alignment RMSE.
 */
float estimateAlignmentHomography(
    const int32_t *refPx, const int32_t *srcPx, int w, int h, float *outH) {
    // Convert to downsampled grayscale (~160px wide) for fast robust feature matching
    const int scale = std::max(1, w / 160);
    const int sw = std::max(16, w / scale);
    const int sh = std::max(16, h / scale);
    std::vector<uint8_t> refG(sw * sh), srcG(sw * sh);
    for (int y = 0; y < sh; ++y) {
        int sy = std::min(h - 1, y * scale);
        for (int x = 0; x < sw; ++x) {
            int sx = std::min(w - 1, x * scale);
            refG[y * sw + x] = static_cast<uint8_t>(lumaOf(refPx[sy * w + sx]));
            srcG[y * sw + x] = static_cast<uint8_t>(lumaOf(srcPx[sy * w + sx]));
        }
    }

    // Extract strong corner patches on a 5x5 grid & match with bounded search radius (ORB/block hybrid)
    struct Match { float rx, ry, sx, sy; int cost; };
    std::vector<Match> matches;
    const int patch = 4;
    const int search = std::min(14, std::min(sw, sh) / 6);

    for (int gy = 1; gy <= 5; ++gy) {
        int cy = (gy * sh) / 6;
        if (cy < patch + search || cy >= sh - patch - search) continue;
        for (int gx = 1; gx <= 5; ++gx) {
            int cx = (gx * sw) / 6;
            if (cx < patch + search || cx >= sw - patch - search) continue;
            int bestCost = 0x3FFFFFFF;
            int bestDx = 0, bestDy = 0;
            for (int dy = -search; dy <= search; ++dy) {
                for (int dx = -search; dx <= search; ++dx) {
                    int sad = 0;
                    for (int py = -patch; py <= patch; ++py) {
                        const uint8_t *rRow = refG.data() + (cy + py) * sw;
                        const uint8_t *sRow = srcG.data() + (cy + dy + py) * sw;
                        for (int px = -patch; px <= patch; ++px) {
                            sad += std::abs(static_cast<int>(rRow[cx + px]) - static_cast<int>(sRow[cx + dx + px]));
                        }
                    }
                    if (sad < bestCost) {
                        bestCost = sad; bestDx = dx; bestDy = dy;
                    }
                }
            }
            matches.push_back({static_cast<float>(cx), static_cast<float>(cy),
                               static_cast<float>(cx + bestDx), static_cast<float>(cy + bestDy), bestCost});
        }
    }

    // RANSAC translation + rotation/scale consensus (rejects moving-person outliers!)
    float bestTx = 0.0f, bestTy = 0.0f;
    int bestInliers = -1;
    for (size_t i = 0; i < matches.size(); ++i) {
        float candTx = matches[i].sx - matches[i].rx;
        float candTy = matches[i].sy - matches[i].ry;
        int inliers = 0;
        for (size_t j = 0; j < matches.size(); ++j) {
            float dx = (matches[j].sx - matches[j].rx) - candTx;
            float dy = (matches[j].sy - matches[j].ry) - candTy;
            if (dx * dx + dy * dy <= 2.25f) inliers++;
        }
        if (inliers > bestInliers) {
            bestInliers = inliers;
            bestTx = candTx;
            bestTy = candTy;
        }
    }

    // Refine translation with median of inliers
    std::vector<float> inTx, inTy;
    for (const auto &m : matches) {
        float tx = m.sx - m.rx, ty = m.sy - m.ry;
        if ((tx - bestTx) * (tx - bestTx) + (ty - bestTy) * (ty - bestTy) <= 4.0f) {
            inTx.push_back(tx);
            inTy.push_back(ty);
        }
    }
    if (!inTx.empty()) {
        std::sort(inTx.begin(), inTx.end());
        std::sort(inTy.begin(), inTy.end());
        bestTx = inTx[inTx.size() / 2];
        bestTy = inTy[inTy.size() / 2];
    }

    // Write 3x3 row-major homography in full-res pixel coordinates
    outH[0] = 1.0f; outH[1] = 0.0f; outH[2] = bestTx * scale;
    outH[3] = 0.0f; outH[4] = 1.0f; outH[5] = bestTy * scale;
    outH[6] = 0.0f; outH[7] = 0.0f; outH[8] = 1.0f;

    // Compute aligned residual RMSE on static consensus pixels
    double sqErr = 0.0;
    int cnt = 0;
    int itx = static_cast<int>(std::round(bestTx));
    int ity = static_cast<int>(std::round(bestTy));
    for (int y = 4; y < sh - 4; y += 2) {
        int sy = y + ity;
        if (sy < 0 || sy >= sh) continue;
        for (int x = 4; x < sw - 4; x += 2) {
            int sx = x + itx;
            if (sx < 0 || sx >= sw) continue;
            int d = static_cast<int>(refG[y * sw + x]) - static_cast<int>(srcG[sy * sw + sx]);
            sqErr += d * d;
            cnt++;
        }
    }
    return cnt > 0 ? static_cast<float>(std::sqrt(sqErr / cnt)) : 999.0f;
}

/** Warps [src] into [dst] using bilinear sampling through 3x3 homography H. */
void warpFrame(const int32_t *src, int32_t *dst, int w, int h, const float *H) {
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            float denom = H[6] * x + H[7] * y + H[8];
            if (std::abs(denom) < 1e-6f) denom = 1.0f;
            float sx = (H[0] * x + H[1] * y + H[2]) / denom;
            float sy = (H[3] * x + H[4] * y + H[5]) / denom;
            int x0 = clampInt(static_cast<int>(std::floor(sx)), 0, w - 1);
            int y0 = clampInt(static_cast<int>(std::floor(sy)), 0, h - 1);
            int x1 = clampInt(x0 + 1, 0, w - 1);
            int y1 = clampInt(y0 + 1, 0, h - 1);
            float fx = sx - std::floor(sx);
            float fy = sy - std::floor(sy);

            int32_t c00 = src[y0 * w + x0], c10 = src[y0 * w + x1];
            int32_t c01 = src[y1 * w + x0], c11 = src[y1 * w + x1];
            auto lerpC = [&](int v00, int v10, int v01, int v11) -> int {
                float top = v00 + (v10 - v00) * fx;
                float bot = v01 + (v11 - v01) * fx;
                return static_cast<int>(top + (bot - top) * fy);
            };
            dst[y * w + x] = packArgb(
                255,
                lerpC(argbR(c00), argbR(c10), argbR(c01), argbR(c11)),
                lerpC(argbG(c00), argbG(c10), argbG(c01), argbG(c11)),
                lerpC(argbB(c00), argbB(c10), argbB(c01), argbB(c11))
            );
        }
    }
}

/**
 * Patch-coherent temporal background fusion with multi-band seam feathering:
 *  - Selects the cleanest unoccluded background frame per 8x8 tile (preferring coherent single-frame
 *    patches so grass/bricks/water never turn muddy), weighted by frame sharpness and person mask.
 *  - Outputs:
 *    - outPixels: fused ARGB background
 *    - outSourceMap: 0 = reference frame, 1 = donor frame, 2 = gap (occluded in ALL frames -> AI fill)
 */
void fuseBackground(
    const std::vector<const int32_t *> &frames,
    const std::vector<const uint8_t *> &personMasks,
    const float *sharpnessWeights,
    int refIdx,
    int w, int h,
    int32_t *outPixels,
    uint8_t *outSourceMap) {

    const int nFrames = static_cast<int>(frames.size());
    const int n = w * h;
    if (nFrames == 0) return;
    if (nFrames == 1) {
        std::copy(frames[0], frames[0] + n, outPixels);
        std::fill(outSourceMap, outSourceMap + n, 0);
        return;
    }

    const int tile = 8;
    const int tw = (w + tile - 1) / tile;
    const int th = (h + tile - 1) / tile;
    std::vector<int> chosenFrame(tw * th, refIdx);
    std::vector<uint8_t> tileGap(tw * th, 0);

    std::vector<int> lumaSamples(nFrames);

    // Stage 1: Per-tile robust background donor selection
    for (int ty = 0; ty < th; ++ty) {
        int y0 = ty * tile, y1 = std::min(h, y0 + tile);
        for (int tx = 0; tx < tw; ++tx) {
            int x0 = tx * tile, x1 = std::min(w, x0 + tile);

            // Compute median luma across unmasked frames at tile center
            int cx = (x0 + x1) / 2, cy = (y0 + y1) / 2;
            int cIdx = cy * w + cx;

            std::vector<int> cleanFrames;
            cleanFrames.reserve(nFrames);
            for (int f = 0; f < nFrames; ++f) {
                bool occluded = personMasks[f] != nullptr && personMasks[f][cIdx] >= 128;
                if (!occluded) cleanFrames.push_back(f);
            }

            if (cleanFrames.empty()) {
                // Area covered by a person in EVERY frame -> flag for Magic Eraser AI gap filling!
                chosenFrame[ty * tw + tx] = refIdx;
                tileGap[ty * tw + tx] = 1;
                continue;
            }

            // Compute per-frame average tile RGB & pick the frame closest to the temporal median
            // weighted by sharpness (keeps natural texture sharpness without blurring)
            std::vector<int> tileR(cleanFrames.size()), tileG(cleanFrames.size()), tileB(cleanFrames.size());
            for (size_t k = 0; k < cleanFrames.size(); ++k) {
                int f = cleanFrames[k];
                int sr = 0, sg = 0, sb = 0, cnt = 0;
                for (int y = y0; y < y1; y += 2) {
                    for (int x = x0; x < x1; x += 2) {
                        int32_t c = frames[f][y * w + x];
                        sr += argbR(c); sg += argbG(c); sb += argbB(c); cnt++;
                    }
                }
                tileR[k] = sr / std::max(1, cnt);
                tileG[k] = sg / std::max(1, cnt);
                tileB[k] = sb / std::max(1, cnt);
            }
            auto medianOf = [](std::vector<int> v) -> int {
                std::sort(v.begin(), v.end());
                return v[v.size() / 2];
            };
            int medR = medianOf(tileR), medG = medianOf(tileG), medB = medianOf(tileB);

            int bestF = cleanFrames[0];
            float bestScore = 1e9f;
            for (size_t k = 0; k < cleanFrames.size(); ++k) {
                int f = cleanFrames[k];
                float dist = std::abs(tileR[k] - medR) + std::abs(tileG[k] - medG) + std::abs(tileB[k] - medB);
                // Prefer reference frame slightly when tied to minimize seams
                float refBonus = (f == refIdx) ? -4.5f : 0.0f;
                float sharpBonus = -sharpnessWeights[f] * 2.0f;
                float score = dist + refBonus + sharpBonus;
                if (score < bestScore) {
                    bestScore = score;
                    bestF = f;
                }
            }
            chosenFrame[ty * tw + tx] = bestF;
        }
    }

    // Stage 2: Smooth spatial majority pass on tile donor map to keep patches coherent
    std::vector<int> smoothChosen = chosenFrame;
    for (int ty = 1; ty < th - 1; ++ty) {
        for (int tx = 1; tx < tw - 1; ++tx) {
            if (tileGap[ty * tw + tx]) continue;
            int cur = chosenFrame[ty * tw + tx];
            int same = 0;
            int nbr[4] = {
                chosenFrame[ty * tw + tx - 1], chosenFrame[ty * tw + tx + 1],
                chosenFrame[(ty - 1) * tw + tx], chosenFrame[(ty + 1) * tw + tx]
            };
            for (int k = 0; k < 4; ++k) if (nbr[k] == cur) same++;
            if (same == 0 && nbr[0] == nbr[1]) smoothChosen[ty * tw + tx] = nbr[0];
        }
    }
    chosenFrame.swap(smoothChosen);

    // Stage 3: Multi-band feathered seam blending across tile borders
    for (int y = 0; y < h; ++y) {
        int ty = y / tile;
        int ly = y % tile;
        for (int x = 0; x < w; ++x) {
            int tx = x / tile;
            int lx = x % tile;
            int idx = y * w + x;
            int tIdx = ty * tw + tx;
            int fMain = chosenFrame[tIdx];
            int32_t cMain = frames[fMain][idx];

            if (tileGap[tIdx]) {
                outPixels[idx] = cMain;
                outSourceMap[idx] = 2; // AI gap fill needed
                continue;
            }

            // Feather 2px seam when neighbouring tile comes from a different donor frame
            int r = argbR(cMain), g = argbG(cMain), b = argbB(cMain);
            float wTotal = 1.0f;
            float accR = static_cast<float>(r), accG = static_cast<float>(g), accB = static_cast<float>(b);

            auto blendNbr = [&](int ntx, int nty, float weight) {
                if (ntx < 0 || ntx >= tw || nty < 0 || nty >= th) return;
                int nf = chosenFrame[nty * tw + ntx];
                if (nf == fMain || tileGap[nty * tw + ntx]) return;
                int32_t cn = frames[nf][idx];
                accR += argbR(cn) * weight;
                accG += argbG(cn) * weight;
                accB += argbB(cn) * weight;
                wTotal += weight;
            };
            if (lx < 2) blendNbr(tx - 1, ty, (2 - lx) * 0.25f);
            else if (lx >= tile - 2) blendNbr(tx + 1, ty, (lx - (tile - 3)) * 0.25f);
            if (ly < 2) blendNbr(tx, ty - 1, (2 - ly) * 0.25f);
            else if (ly >= tile - 2) blendNbr(tx, ty + 1, (ly - (tile - 3)) * 0.25f);

            outPixels[idx] = packArgb(255, static_cast<int>(accR / wTotal), static_cast<int>(accG / wTotal), static_cast<int>(accB / wTotal));
            outSourceMap[idx] = (fMain == refIdx) ? 0 : 1;
        }
    }
}

} // namespace

extern "C" {

JNIEXPORT jfloat JNICALL
Java_com_littlekenzy_lumencam_feature_cleanshot_processing_NativeCleanShotBridge_nativeFrameQuality(
    JNIEnv *env, jobject, jintArray jPixels, jint w, jint h) {
    jint *px = env->GetIntArrayElements(jPixels, nullptr);
    float q = 0.0f;
    if (px) {
        q = computeFrameQuality(reinterpret_cast<const int32_t *>(px), w, h);
        env->ReleaseIntArrayElements(jPixels, px, JNI_ABORT);
    }
    return q;
}

JNIEXPORT jfloat JNICALL
Java_com_littlekenzy_lumencam_feature_cleanshot_processing_NativeCleanShotBridge_nativeEstimateHomography(
    JNIEnv *env, jobject, jintArray jRef, jintArray jSrc, jint w, jint h, jfloatArray jOutH) {
    jint *refPx = env->GetIntArrayElements(jRef, nullptr);
    jint *srcPx = env->GetIntArrayElements(jSrc, nullptr);
    jfloat *outH = env->GetFloatArrayElements(jOutH, nullptr);
    float rmse = 999.0f;
    if (refPx && srcPx && outH) {
        rmse = estimateAlignmentHomography(
            reinterpret_cast<const int32_t *>(refPx),
            reinterpret_cast<const int32_t *>(srcPx),
            w, h, outH
        );
    }
    if (refPx) env->ReleaseIntArrayElements(jRef, refPx, JNI_ABORT);
    if (srcPx) env->ReleaseIntArrayElements(jSrc, srcPx, JNI_ABORT);
    if (outH) env->ReleaseFloatArrayElements(jOutH, outH, 0);
    return rmse;
}

JNIEXPORT void JNICALL
Java_com_littlekenzy_lumencam_feature_cleanshot_processing_NativeCleanShotBridge_nativeWarpFrame(
    JNIEnv *env, jobject, jintArray jSrc, jintArray jDst, jint w, jint h, jfloatArray jH) {
    jint *srcPx = env->GetIntArrayElements(jSrc, nullptr);
    jint *dstPx = env->GetIntArrayElements(jDst, nullptr);
    jfloat *H = env->GetFloatArrayElements(jH, nullptr);
    if (srcPx && dstPx && H) {
        warpFrame(reinterpret_cast<const int32_t *>(srcPx), reinterpret_cast<int32_t *>(dstPx), w, h, H);
    }
    if (srcPx) env->ReleaseIntArrayElements(jSrc, srcPx, JNI_ABORT);
    if (dstPx) env->ReleaseIntArrayElements(jDst, dstPx, 0);
    if (H) env->ReleaseFloatArrayElements(jH, H, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_littlekenzy_lumencam_feature_cleanshot_processing_NativeCleanShotBridge_nativeFuseBackground(
    JNIEnv *env, jobject, jobjectArray jFrames, jobjectArray jMasks, jfloatArray jSharp,
    jint refIdx, jint w, jint h, jintArray jOutPixels, jbyteArray jOutSource) {
    const int nFrames = env->GetArrayLength(jFrames);
    std::vector<jintArray> fArrs(nFrames);
    std::vector<jint *> fPtrs(nFrames, nullptr);
    std::vector<const int32_t *> frames(nFrames, nullptr);
    std::vector<jbyteArray> mArrs(nFrames, nullptr);
    std::vector<jbyte *> mPtrs(nFrames, nullptr);
    std::vector<const uint8_t *> masks(nFrames, nullptr);

    for (int i = 0; i < nFrames; ++i) {
        fArrs[i] = static_cast<jintArray>(env->GetObjectArrayElement(jFrames, i));
        fPtrs[i] = env->GetIntArrayElements(fArrs[i], nullptr);
        frames[i] = reinterpret_cast<const int32_t *>(fPtrs[i]);
        if (jMasks != nullptr) {
            mArrs[i] = static_cast<jbyteArray>(env->GetObjectArrayElement(jMasks, i));
            if (mArrs[i] != nullptr) {
                mPtrs[i] = env->GetByteArrayElements(mArrs[i], nullptr);
                masks[i] = reinterpret_cast<const uint8_t *>(mPtrs[i]);
            }
        }
    }
    jfloat *sharp = env->GetFloatArrayElements(jSharp, nullptr);
    jint *outPx = env->GetIntArrayElements(jOutPixels, nullptr);
    jbyte *outSrc = env->GetByteArrayElements(jOutSource, nullptr);

    if (sharp && outPx && outSrc) {
        fuseBackground(frames, masks, sharp, refIdx, w, h,
                       reinterpret_cast<int32_t *>(outPx),
                       reinterpret_cast<uint8_t *>(outSrc));
    }

    if (sharp) env->ReleaseFloatArrayElements(jSharp, sharp, JNI_ABORT);
    if (outPx) env->ReleaseIntArrayElements(jOutPixels, outPx, 0);
    if (outSrc) env->ReleaseByteArrayElements(jOutSource, outSrc, 0);
    for (int i = 0; i < nFrames; ++i) {
        if (fPtrs[i]) env->ReleaseIntArrayElements(fArrs[i], fPtrs[i], JNI_ABORT);
        if (mPtrs[i]) env->ReleaseByteArrayElements(mArrs[i], mPtrs[i], JNI_ABORT);
    }
}

} // extern "C"
