# On-Device ML Models — LumenCam Magic Eraser & Clean Shot

All models used by LumenCam are chosen for **commercial-friendly licences**, compact footprint, and clean runtime fallback so every Android API 24+ device works offline without crashing.

## Bundled vs On-Demand Policy

- **APK size budget:** Lightweight detection & person segmentation models run via ML Kit bundled dependencies; large generative inpainting & promptable segmentation weights are **downloaded on demand on first use** with progress UI and SHA-256 verification (`ModelManager.kt`), keeping the base APK increase minimal.
- **Runtime:** Primary ML runtime is **LiteRT (TensorFlow Lite 1.4.0)** with automatic delegate selection (`DelegateSelector.kt`): **GPU delegate → NNAPI (API 29+) → multi-threaded CPU (XNNPACK)**, cached per device.
- **Offline & Low-Tier Fallback:** Every ML task has a fast native C++17 JNI (NEON-friendly) classical fallback (`liblumen_eraser_native.so` / `liblumen_cleanshot_native.so`) so editing works 100% offline even before downloading weights.

## Model Inventory

| Task | Model / Engine | Source | Licence | Size | Input Resolution | Device Tiers | Fallback |
|---|---|---|---|---|---|---|---|
| Object & person detection | Google ML Kit Object Detection (`object-detection:17.0.2`) | Google ML Kit (Maven Central) | Google APIs Terms / Apache-2.0 wrapper (commercial-safe) | ~2.4 MB (bundled) | Dynamic (auto-scaled) | Low, Mid, High | Manual brush only |
| Person / subject segmentation | Google ML Kit Selfie Segmentation (`segmentation-selfie:16.0.0-beta6`) | Google ML Kit (Maven Central) | Google APIs Terms / Apache-2.0 wrapper (commercial-safe) | ~1.8 MB (bundled) | 256×256 | Low, Mid, High | Brush + edge snapping |
| Tap-to-select any object | MediaPipe MagicTouch Interactive Segmenter (`magic_touch.tflite`) | Google MediaPipe CDN (`storage.googleapis.com/mediapipe-models/interactive_segmenter/magic_touch/float32/1/magic_touch.tflite`) | **Apache-2.0** (commercial use allowed) | 5.94 MB (on-demand, SHA-256 verified) | 512×512×4 (RGB + point hint) | Mid, High | Edge-aware colour/gradient region segmenter (`LiteRtSegmenter`) |
| Generative Inpainting & Outpainting | MI-GAN 512 Places2 FP16 (`migan_fp16.tflite`) | Picsart AI Research / LiteRT Community (`huggingface.co/litert-community/MI-GAN-512-Places2-LiteRT`) | **MIT** (commercial use allowed) | 15.56 MB (on-demand, SHA-256 verified) | 512×512 overlapping tiles (`[1,4,512,512]` NCHW) | Low (CPU 512px), Mid (GPU 512px), High (GPU/NPU 1024px window) | Native C++17 PatchMatch inpainting (`eraser_native.cpp`) / basic mirror-blur outpaint on Low tier |
| Power line / wire detection | Classical Hough / thin-structure gradient-ridge detector + thin-structure sky-gradient inpaint | Built-in C++17 JNI (`eraser_native.cpp` + `DetectObjectsUseCase.kt`) | **MIT** (first-party) | < 40 KB (native `.so`) | Full / working proxy | Low, Mid, High | Manual brush stroke along wire |
| Glass reflection reduction | Specular highlight + gradient-domain reflection suppression | Built-in C++17 JNI (`eraser_native.cpp`) | **MIT** (first-party) | < 40 KB (native `.so`) | Full resolution | Low, Mid, High | Manual mask + inpaint |
| Lens smudge / haze detection & fix | Live 64-bin histogram contrast/black-floor hysteresis (`LiveLensHazeAnalyzer`) + Dark-Channel Prior dehaze (`eraser_native.cpp`) | Built-in Kotlin + C++17 JNI | **MIT** (first-party) | < 40 KB | Live 64-bin GPU histogram / full image | Low, Mid, High | Warning banner only when disabled |

## Privacy & Cloud Option

- **100% On-Device by default:** No image leaves the device.
- **Optional Cloud Enhancement (`CloudInpaintService`):** Strictly disabled by default in Settings (`cloudEnhancementEnabled = false`). Enabling requires explicit user consent via a modal dialog explaining that only explicitly erased photos would be transmitted over HTTPS if a user-configured endpoint is set.
