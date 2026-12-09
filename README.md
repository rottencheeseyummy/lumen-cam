<div align="center">

# ◉ Lumen Cam

**A native Android camera with a GPU viewfinder, real liquid-glass UI, LUT filters, tone curves, Live Photos and gyro-stabilised video.**

Kotlin · Jetpack Compose · CameraX + Camera2 · OpenGL ES 3.0 · Hilt · Clean Architecture · min SDK 24

[![Android CI](https://github.com/rottencheeseyummy/lumen-cam/actions/workflows/android.yml/badge.svg)](https://github.com/rottencheeseyummy/lumen-cam/actions/workflows/android.yml)
![minSdk](https://img.shields.io/badge/minSdk-24-3DDC84)
![targetSdk](https://img.shields.io/badge/targetSdk-36-3DDC84)
![Kotlin](https://img.shields.io/badge/Kotlin-2.3-7F52FF)
![License](https://img.shields.io/badge/license-MIT-FFD34E)

<table>
  <tr>
    <td align="center"><img src="docs/screenshot-camera.png" width="210" alt="Lumen Cam viewfinder with liquid glass controls" /><br /><sub><b>Viewfinder &amp; Liquid Glass</b></sub></td>
    <td align="center"><img src="docs/screenshot-filters.png" width="210" alt="Lumen Cam real-time LUT filters" /><br /><sub><b>Real-time LUT Filters</b></sub></td>
    <td align="center"><img src="docs/screenshot-editor.png" width="210" alt="Lumen Cam tone curve editor" /><br /><sub><b>Post-Capture Editor</b></sub></td>
    <td align="center"><img src="docs/screenshot-settings.png" width="210" alt="Lumen Cam adaptive quality tiers and settings" /><br /><sub><b>Adaptive Tiers &amp; Settings</b></sub></td>
  </tr>
</table>

</div>

---

## Why it's different

Most camera apps put a blurred `View` over a `PreviewView`. Lumen Cam renders **everything behind the controls on the GPU**:

* The camera stream goes into an **external OES texture** owned by a custom OpenGL ES 3.0 renderer – CameraX or Camera2 never draw to the screen directly.
* Every glass control (top bar, mode switcher, lens pills, shutter ring, panels) reports its rounded rect from Compose. The final composite shader evaluates those as **signed distance fields**, merges them with a **smooth-minimum (metaball)**, derives a surface normal from the SDF gradient and **refracts** a pre-blurred copy of the frame with per-channel **chromatic dispersion**, a Fresnel rim and a specular highlight.
* Filters, curves, synthetic bokeh and **gyro EIS** run in the same GPU graph, so the **video and the saved photo look exactly like the viewfinder**.

## Feature checklist

Legend: ✅ implemented & compiled · 🧪 verified on emulator (API 37) · ⚠️ implemented, needs real-device validation · 🧱 stub by design

### 1 · Core foundation
| Feature | Status |
|---|---|
| 100 % Kotlin, coroutines + Flow | ✅ |
| Jetpack Compose UI (Material 3, BOM 2026.01) | ✅ 🧪 |
| MVVM + Clean Architecture (`:core:domain` / `:core:data` / `:core:camera` / `:core:rendering` / `:core:designsystem` / `:app`) | ✅ |
| Hilt DI (single composition root, inner layers annotation-free) | ✅ |
| `CameraController` abstraction – `CameraXController` (default) + `Camera2Controller` (RAW / manual) swapped at runtime | ✅ 🧪 (CameraX) ⚠️ (Camera2) |
| OpenGL ES 3.0 preview pipeline via Compose `AndroidView(SurfaceView)` + own EGL thread | ✅ 🧪 |
| Vulkan path | 🧱 capability detection + integration seam (`VulkanPreviewRenderer`), falls back to GLES |
| GLSL shader graph, no per-pixel CPU loops | ✅ |

### 2 · Universal device compatibility
| Feature | Status |
|---|---|
| CameraManager enumeration: back / front / external, logical multi-camera physical lenses, depth-only sensors | ✅ 🧪 |
| Dynamic lens switcher (only lenses that exist; ultra-wide/tele via `CONTROL_ZOOM_RATIO`) | ✅ 🧪 |
| Runtime detection: HDR/Night/Bokeh extensions, RAW, 60 fps, OIS, video EIS, high-speed, depth, flash, manual sensor/focus/WB | ✅ (shown in *Settings → Device capabilities*) |
| Adaptive tiers LOW / MID / HIGH from RAM, CPU cores × freq, camera HAL level, Media Performance Class (unit-tested) | ✅ 🧪 (emulator → LOW) |
| Tier budgets: preview size, heavy shaders, refraction, blur, portrait, Live Photo, histogram; Auto/Manual override | ✅ |
| Edge-to-edge, cutouts, all aspect ratios (4:3 / 16:9 / 1:1 / Full), landscape layout for tablets & multi-window | ✅ 🧪 (portrait) |
| Permission flow with rationale screens and "Open settings" fallback (camera, mic, storage ≤ API 28, media read, location) | ✅ |

### 3 · Capture modes
| Mode | Implementation |
|---|---|
| Photo | CameraX `ImageCapture`, zero-shutter-lag mode, burst on long-press (20 frames), 3 s / 10 s timer, flash auto/on/torch, HDR extension toggle | ✅ 🧪 |
| Super-Res Zoom | Handheld multi-frame super-resolution (`:feature:superres`) — rapid burst with locked AE/AF, sub-pixel Lucas-Kanade registration, patch-mean ghost rejection, anisotropic splatting & Iterative Back-Projection ([docs/super-res-zoom.md](docs/super-res-zoom.md)) | ✅ |
| Clean Shot | Multi-frame aligned burst that removes moving people, detects tripod/handheld stability, live cleanliness heatmap, ghost repair, AI gap fill & Review screen (Compare, Keep Subject, Fix Area, Save/Save All) | ✅ ⚠️ |
| Night | OEM Night extension when present, else low-fps AE range (longer exposure) + GPU shadow-lift curve on save | ✅ |
| Portrait | OEM Bokeh extension when present, else **synthetic GPU bokeh** with tap-to-place elliptical focus mask + bokeh highlight boost | ✅ 🧪 |
| Pro | ISO (log slider), shutter stops, focus distance, Kelvin WB, EV; peaking, zebra, live histogram; RAW+JPEG through Camera2 + `DngCreator` | ✅ ⚠️ |
| Video | GPU-recorded H.264 + AAC (MediaCodec + MediaMuxer), pause/resume, 30/60 fps | ✅ 🧪 |
| Slow motion | Max AE frame rate, timestamps stretched to 30 fps playback (2×/4×) | ✅ ⚠️ |
| Time-lapse | 15× with frame decimation | ✅ |
| Live Photos | Rolling **encoded** ring buffer (1.5 s pre-roll) + 1.5 s post-roll embedded into a **single Android Motion Photo 1.0 `.jpg`** (XMP `GCamera:MotionPhoto` + appended MP4), hold to play in Lumen Cam & system galleries | ✅ 🧪 |

### 4 · Apple Liquid Glass UI (optical model from [`ektogamat/apple-liquid-glass`](https://github.com/ektogamat/apple-liquid-glass))
* GPU glass over the camera: analytical SDF rounded boxes → metaball smooth-min → 3D hemispherical bevel normal → **Snell's Law refraction (`IOR = 1.8`)** through crystal-clear transmission + **5-band spectral chromatic dispersion** + **thin-film iridescence (`iridescence = 0.9`)** + **clearcoat specular (`clearcoat = 0.4`, `roughness = 0.05`)** + drifting studio key/rim lights (`composite.frag`) + user-tunable **Liquid Glass reflectivity** slider in Settings. ✅ 🧪
* Ambient backdrop: letterbox areas show a dimmed, blurred cover-fit of the frame, so glass always has something to bend. ✅ 🧪
* Compose glass elsewhere: AGSL `RuntimeShader` with 3D pillow bevel, Fresnel iridescence and clearcoat sheen on API 33+, iridescent rim gradient fallback below. ✅
* **Metaball mode switcher** (`LiquidPicker`): elastic spring-physics liquid crystal capsule + lagging droplet merged with an AGSL smooth-min, 3D dome clearcoat and iridescent Fresnel rim. ✅ 🧪
* Spring shutter morph (photo disc → red disc → recording square), press scaling, haptics, shutter sounds. ✅
* Icons counter-rotate with device orientation (UI stays portrait-locked like iOS). ✅

### 5 · Photographic Styles & Pro Color Grading (Photo + Video)
* **19 calibrated 64³ LUTs** generated by `tools/generate_luts.py`: 10 iPhone Pro Photographic Styles & Pro Cine profiles (Amber, Rose Gold, Vibrant, Luminous, Dramatic, Pro Cine, Quiet, Cozy, Ethereal, Stark B&W) + 9 classic Film & Creative looks. ✅ 🧪
* **Interactive 2D Tone × Color Control Pad** (iPhone 16/17 Pro style) with haptic center snap and live Palette intensity — runs on the GPU for both Photo and Video. ✅ 🧪
* **Pro Color Grade controls**: Exposure (linear light), Highlights, Shadows, Contrast, skin-tone-protecting Vibrance, Saturation, Warmth, Tint, Split Toning (Shadow Teal/Amber & Highlight Cool/Gold), Matte Fade, Vignette, Grain\*, Sharpen\* (\*HIGH tier) + 1-tap *iPhone Pro* and *Pro Video* presets. ✅
* RGB + per-channel **tone curve** editor (monotone Fritsch–Carlson spline, baked to a 256×1 GPU table, unit-tested). ✅ 🧪

### 6 · Video & stabilisation
* Gyro EIS: integrate gyroscope → low-pass intended path (τ = 0.35 s) → correction mapped to a texture-space transform on a 1.12× crop, aligned to the frame timestamp via a ring buffer. ✅ ⚠️
* Never double-stabilises: Lumen EIS disables HAL EIS; "Device EIS/OIS" mode uses the HAL instead. ✅

### 7 · Magic Eraser & Clean Shot (`:feature:eraser`, `:feature:cleanshot`)
* **Magic Eraser**: on-device LiteRT (GPU → NNAPI → XNNPACK CPU) + native C++17 JNI PatchMatch fallback, overlapping cosine-feathered tiling (512/1024 px), ML Kit object/person auto-detection with main-subject protection, MobileSAM/region tap-to-select, brush/eraser + edge snapping, power-line/wire removal, glass reflection reduction, live & post-capture lens haze/smudge fix, background expansion (outpainting with up to 3 variations) + straighten Smart Fill, Move Subject with rule-of-thirds snap & contact shadow, 35-step persistent undo/redo, 8× zoom/pan, hold-to-compare & split slider, Try again variations, non-destructive XMP provenance export & optional consent-gated Cloud interface. ✅ (see [docs/magic-eraser.md](docs/magic-eraser.md) and [MODELS.md](MODELS.md))
* **4 Entry Points**: Gallery Viewer *Erase* button, post-capture quick *✨ Erase* chip, Clean Shot Review *Fix Area*, and Android Share Sheet (*Edit in LumenCam*). ✅
* **Clean Shot Mode**: multi-frame burst in mode carousel, AE/AWB/AF lock on frame 1, gyro tripod/shake detector, Smart Duration + live 16×16 cleanliness heatmap, native C++ RANSAC homography alignment + patch-coherent temporal fusion + ghost repair + Magic Eraser gap fill, Review Screen with Compare / Keep Subject / Fix Area / Make Video / Save / Save All. ✅ (see [docs/clean-shot.md](docs/clean-shot.md))

### 8 · Live to Video (`:feature:livetovideo`)
* **Universal Live Photo Parser**: LumenCam native Motion Photo (`_MV.jpg` / `_LIVE.mp4`), Android / Google Pixel Motion Photo 1.0 & MicroVideo v1, Samsung `MotionPhoto_Data`, paired still + video (incl. iPhone `HEIC + MOV`), plain short videos (< 10 s), HDR HLG/PQ & VFR detection, corrupt video & non-Live still fallbacks. ✅ (see [docs/live-to-video.md](docs/live-to-video.md))
* **Exact Duration Control**: presets (5–60 s), custom `1–300 s` slider + numeric input (`0.1 s` steps), platform presets (Reels/TikTok, YouTube Shorts, IG Feed, Story, WhatsApp Status), and deterministic 5-strategy Timeline Planner (Smart, Equal, Natural, Key-frame focus, Manual with locked total `T`, transition overlap accounting, slow-mo/hold/bounce/loop fill toggles & beat snapping). ✅
* **GPU Compositor & Frame Interpolation**: GLES 3.0 optical-flow interpolation (`ltv_optflow.frag`) + optional High-tier LiteRT RIFE + frame blending/duplication fallbacks, Lanczos-like upscale sharpening, HDR→SDR ACES tone-mapping, face-aware crop/fit/blur/solid framing, Ken Burns, stabilization, Colour Match, LumenCam 64³ LUTs & tone curves, 6 transitions incl. subtle **Liquid-glass morph**, watermark & date overlays. ✅
* **Audio, Fast-Start & Verification**: 48 kHz stereo WSOLA pitch-preserving time-stretch (`0.5×–2.0×`), equal-power crossfades, local music + auto-ducking + beat detection, `-16 LUFS` / `-1 dBTP` normalization, AAC 128–320 kbps, hardware H.264/HEVC (with SW fallback warning), Media3 Transformer fast path, `Mp4FastStart` (`moov` at start + LumenCam comment), `OutputVerifier` (duration/codec/res + 1 safer retry), scoped MediaStore export to `Movies/LumenCam`. ✅
* **UX, Background Export & Automation**: Liquid Glass editor with live preview, hold-to-compare, duration-lock pill, proportional timeline with TalkBack labels, foreground WorkManager export with ETA/pause/cancel, saved projects & presets, batch preset export, Auto Recap, 1-tap `3 s / 5 s / 10 s` loop, thermal/battery/storage guards, and dedicated Settings section. ✅
* **4 Entry Points**: Gallery multi-select (*Make Video*), MediaViewer (*Export as Video* + quick loop), Android Share Sheet (*Make video with LumenCam*), and Clean Shot Review (*Make Video* from burst). ✅

### 9 · LUT Studio (`:feature:lutstudio`)
* **Multi-Format LUT Importer & Exporter**: `.cube` (1D & 3D, sizes 2–129), `.3dl` (Lustre/Flame), HALD `.png`/`.jpg` (levels 4–16), Strip `.png` (horizontal/vertical/8×8), `.look` (SpeedGrade), `.csp` (Cinespace 1D+3D), `.lmlut` (LumenCam Look packages) & `.zip` packs (hardened against zip bombs & path traversal). Export to `.cube` (17/33/65), `.3dl`, HALD `.png` (L8/L12), Strip `.png`, and `.lmlut` via SAF, Share sheet or `Pictures/LumenCam/LUTs/Exports/`. ✅ (see [docs/lut-studio.md](docs/lut-studio.md))
* **Unified 3D GPU LUT Engine**: GLES 3.0 `sampler3D` with exact **6-tetrahedra interpolation** (`GL_RGBA16F` on Mid/High, `GL_RGBA8` + ordered dithering + trilinear on Low), up to 3 stacked LUTs pre-combined into 1 GPU 3D texture, Log/Linear/Rec.709/HLG/PQ working-space transforms, and `"LUT baked in"` vs `"Preview only (flat/log)"` video recording — shared across viewfinder, photo, video, Clean Shot & Live to Video. ✅
* **Look Builder & 20 Built-In Templates**: Colour / Quality / HDR / Cinematic tabs, 8-point Hue-vs-Sat, skin-tone protection, reference-image colour match, live scopes (Histogram, Waveform, Vectorscope, False Colour), Split View & A/B compare, Bake Look to 3D LUT, local Room weighted **Most Used** shelf, long-press Filters Quick-Switch Wheel & 3 scene-aware Smart Suggestions. ✅
* **Community LUTs from GitHub**: Bundled curated index of 13 verified public GitHub LUT repositories ([docs/community-index-README.md](docs/community-index-README.md)), GitHub Search + Tree browser + Paste URL, mandatory SPDX licence badges & confirmation gates, 24 h offline cache, encrypted GitHub PAT (`EncryptedSharedPreferences`) and WorkManager daily Wi-Fi refresh. ✅

### 10 · Gallery & output
* MediaStore (scoped storage) in **DCIM/Lumen Cam**; legacy path for API 24–28. ✅ 🧪
* EXIF copied + Software/Make/Model, optional GPS geotag (no Play Services). ✅
* Built-in gallery grid with LIVE / RAW / duration badges, long-press Live motion, multi-select share/delete (Android 11+ delete confirmation). ✅ 🧪
* Viewer: pager, pinch-zoom, video player (Media3), details, share sheet. ✅ 🧪
* Editor: crop (free / 1:1 / 4:3 / 3:4 / 16:9) + rotate, filter + intensity, adjustments, tone curve, export quality presets, full-res GPU export. ✅ 🧪

### 9 · Quality & performance
* Performance HUD with **measured** GL fps, CPU submit time, camera/scene size, UI (Choreographer) fps. ✅ 🧪
* Lifecycle: camera opened only while the screen is STARTED, released on stop, recording finalised on stop; GPU pipeline survives config changes. ✅ 🧪
* Errors become user-readable banners; unsupported features are hidden, never crash. ✅

## Architecture

```mermaid
flowchart LR
    subgraph app[":app (Compose + Hilt)"]
        UI[Camera / Gallery / Editor / Settings screens] --> VM[ViewModels]
    end
    subgraph domain[":core:domain"]
        UC[Use cases] --> IF[CameraController · VideoRecorder · LivePhotoRecorder · Repositories]
    end
    subgraph camera[":core:camera"]
        CX[CameraXController] & C2[Camera2Controller] & CAP[CapabilityDetector + tier]
    end
    subgraph rendering[":core:rendering"]
        GL[CameraRenderer GLES3] --> ENC[MediaCodec video / Live Photo]
        OFF[Offscreen GPU processor]
        EIS[GyroStabilizer]
    end
    subgraph data[":core:data"]
        MS[MediaStore] & DS[DataStore] & GPU[GpuImageProcessor] & LOC[Location]
    end
    VM --> UC
    CX & C2 -- "PreviewTarget (OES SurfaceTexture)" --> GL
    camera -.implements.-> IF
    rendering -.implements.-> IF
    data -.implements.-> IF
    GPU --> OFF
```

### Camera → screen pipeline

```mermaid
flowchart TD
    HAL[Camera HAL] --> ST[SurfaceTexture / OES texture]
    ST --> G["grade.frag: crop · rotate · mirror · EIS → exposure · WB · contrast · sat · curve · LUT · vignette · grain"]
    G --> P{"Portrait?"}
    P -- yes --> PB["blur.frag ×2 → portrait.frag (focus mask)"]
    P -- no --> S[scene FBO]
    PB --> S
    S --> B["blur.frag at 1/4–1/8 res (frosted backdrop)"]
    S --> C["composite.frag: viewfinder + SDF liquid glass + peaking / zebra"]
    B --> C
    C --> SV[SurfaceView]
    S --> E["copy.frag → MediaCodec surfaces (video, Live Photo)"]
    S --> H[64×64 readback → histogram]
```

## Project structure

```
lumen-cam/
├── app/                         Compose UI, navigation, ViewModels, Hilt composition root
│   └── ui/{camera,gallery,editor,settings,permissions,components,navigation}
├── core/
│   ├── domain/                  models, CameraController contract, repositories, use cases (+ unit tests)
│   ├── camera/                  CameraX + Camera2 controllers, capability detection, tiering
│   ├── rendering/               EGL/GLES3 renderer, encoders, gyro EIS, offscreen processor, Vulkan stub
│   │   └── src/main/assets/
│   │       ├── shaders/         camera.vert quad.vert grade.frag blur.frag portrait.frag composite.frag copy.frag
│   │       └── luts/            identity + 9 filter LUTs (512×512 PNG)
│   ├── data/                    MediaStore, EXIF, DataStore settings, location, GPU image processor
│   └── designsystem/            Liquid Glass theme, AGSL sheen, metaball LiquidPicker, spring controls
├── tools/generate_luts.py       regenerates the LUT folder (stdlib only)
└── .github/workflows/android.yml
```

## Build & run

Requirements: **JDK 17+** (Android Studio's bundled JBR works), Android SDK with platform **36**.

```bash
git clone https://github.com/rottencheeseyummy/lumen-cam.git
cd lumen-cam
./gradlew testDebugUnitTest      # domain unit tests (tone curve + tier classifier), < 1 min
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:installDebug      # with a device/emulator attached
```

On Windows use `gradlew.bat`. If Gradle can't find the SDK, create `local.properties` with `sdk.dir=/path/to/Android/Sdk`.

`assembleRelease` produces an R8-minified APK signed with the debug key so it installs out of the box – replace the signing config before publishing.

### Toggle features
Everything major can be switched off in `FeatureFlags` (`core/domain/.../FeatureFlags.kt`), wired in `AppModule.featureFlags()`. Runtime capability checks are applied on top.

## Honest notes

* **Verified on an API 37 emulator**: GPU preview (back + front, upright & mirrored), liquid glass SDF composite, metaball picker, LUT filter preview + baked JPEG save, synthetic Portrait GPU bokeh, video recording (H.264 + AAC A/V aligned), Live Photo clip capture, Gallery + MediaViewer + Post-capture Editor GPU export, adaptive tier detection & Settings.
* **Needs a physical device to validate**: Camera2 RAW/DNG, manual sensor controls, OEM extensions, gyro EIS sign conventions per device, 60 fps / slow-motion frame rates, real 60 fps on mid-range hardware.
* Video resolution is bounded by the preview stream the device grants (CameraX typically 1080p); recording from the GPU pipeline is what makes filters/EIS bake in.
* Slow motion uses the highest regular AE frame rate (usually 60 fps → 2×). True 120/240 fps constrained high-speed sessions are not implemented.
* The Vulkan renderer is a documented stub, by design.

## License

MIT © rottencheeseyummy
