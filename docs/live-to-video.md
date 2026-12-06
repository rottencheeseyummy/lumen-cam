# LumenCam · Live to Video (`:feature:livetovideo`)

Convert one or more Live Photos, Android/Pixel/Samsung Motion Photos, paired iPhone HEIC+MOV files, or short clips into a single **exact-duration MP4 video** with full control over duration, framing, interpolation, filters/LUTs, audio loudness and encoder quality.

---

## 1. Supported Input Formats (`LivePhotoParser` / `LivePhotoBinaryParser`)

| Format | Detection signature | Key-frame timestamp | Notes |
|---|---|---|---|
| **LumenCam Native Motion Photo** | JPEG APP1 XMP `x:xmptk="Lumen Cam"` + `GCamera:MotionPhoto="1"` + `Container:Directory` (or legacy `_LIVE.mp4` pair) | `GCamera:MotionPhotoPresentationTimestampUs` | Extracts appended MP4 directly into cache; reads EXIF orientation, capture date & optional GPS. |
| **Android / Google Pixel Motion Photo** | JPEG/HEIC `Container:Directory` (`Item:Semantic="MotionPhoto"`) or legacy `GCamera:MicroVideoOffset` (`PXL_*`, `MVIMG_*`) | `MotionPhotoPresentationTimestampUs` / `MicroVideoPresentationTimestampUs` | Full backward compatibility with MicroVideo v1 & Motion Photo 1.0. |
| **Samsung Motion Photo** | Trailing ASCII marker `MotionPhoto_Data` + optional XMP | XMP timestamp or clip midpoint | Streams file in 64 KB chunks so large photos never spike memory. |
| **Paired Still + Video (incl. iPhone HEIC + MOV)** | Base-name match (`IMG_0001.HEIC` + `IMG_0001.MOV`, `LUMEN_x.jpg` + `LUMEN_x_LIVE.mp4`) or capture-timestamp match within `±3 s` | Clip midpoint (editable per clip) | Preserves user selection order while pairing sibling files automatically. |
| **Plain Short Video** | ISO BMFF (`ftyp` `isom`/`mp42`/`qt  `) under 10 s (or user-selected) | `-1` (no forced key frame) | Resamples VFR streams to strict CFR; detects HDR HLG/PQ transfer function. |
| **Still / Corrupt Fallback** | Non-Live still or unreadable embedded video track | `0 µs` | Offers *"Add as still clip instead?"* for non-Live images; corrupt tracks automatically degrade to still + Ken Burns with a banner warning. |

---

## 2. Deterministic Timeline Planner (`TimelinePlanner`)

Given $N$ clips, target duration $T \in [1.0, 300.0]\text{ s}$ (0.1 s steps), output FPS $F \in \{24, 25, 30, 50, 60\}$, start/end holds $H_s, H_e$, and cut transitions $d_0 \dots d_{N-2}$:

$$\text{totalFrames} = \max(1, \operatorname{round}(T \cdot F)), \qquad T_{\text{exact}} = \frac{\text{totalFrames} \cdot 10^6}{F}\ \mu\text{s}$$

$$\sum_{i=0}^{N-1} \text{segFrames}_i = (\text{totalFrames} - H_s - H_e) + \sum_{i=0}^{N-2} \text{transFrames}_i$$

Because transitions overlap adjacent segments, subtracting transition overlaps reproduces **exact $T_{\text{exact}}$ (within 1 frame)** deterministically for every strategy.

### Strategies
- **Smart (default):** Weights each clip by `0.45 × motion + 0.35 × quality + 0.20 × durationAffinity` using cached 100 ms motion & Laplacian sharpness scores. Trims around key frame (or speeds up high-motion clips `≤ 2×`) when raw > target; slows down (`≤ 4×` with interpolation, `≤ 2×` without), holds key frame, bounces, or loops when raw < target.
- **Equal:** Every clip receives `grossBudget / N` frames (exact `T / N` when transitions/holds = 0).
- **Natural:** Preserves `1.0×` speed on every clip; trims edges or adds still holds/bounce/loop only when locked to $T$ (unlocking the glass pill switches to unconstrained natural sum).
- **Key-frame focus:** Centres each clip on its key frame with an adjustable `0.3–2.0 s` still hold and gentle speed ramp.
- **Manual:** Respects user-trimmed segment durations while proportionally redistributing unlocked segments to keep the total strictly locked to $T$.

### Worked Examples (30 fps, `0.4 s` Crossfade, Smart Strategy)

1. **6 clips (3.0 s each = 18.0 s raw) → Target `T = 20.0 s` (600 frames)**
   - 5 crossfade cuts × `0.4 s` (`12 frames`) = `60 overlap frames` → `grossClipFrames = 600 + 60 = 660 frames` (`22.0 s`).
   - Average clip share = `3.67 s` (weighted ~`3.2 s` for calmer clips up to `4.2 s` for high-motion clips).
   - Each clip needs `1.07×–1.40×` stretch → satisfied cleanly by **slow motion (`0.7×–0.9× slow`)** with GPU optical flow interpolation.
   - Final duration = `660 − 60 = 600 frames = 20.000 s` (exact!).

2. **2 clips (3.0 s each = 6.0 s raw) → Target `T = 30.0 s` (900 frames)**
   - 1 crossfade cut (`0.4 s` = `12 frames`) → `grossClipFrames = 912 frames` (`30.4 s`), ~`15.2 s` per clip (`5.07×` raw length).
   - Exceeds max `4×` slow motion and `2×` bounce cap → planner cleanly selects **loop (`loop`)** (or bounce + slow when bounce is preferred and within range) for each clip.
   - Final duration = `456 + 456 − 12 = 900 frames = 30.000 s` (exact!).

3. **15 clips (3.0 s each = 45.0 s raw) → Target `T = 10.0 s` (300 frames)**
   - 14 crossfade cuts capped safely at `35%` of avg net clip (`~0.23 s` = `7 frames` each, `98 overlap frames`) → `grossClipFrames = 398 frames` (`13.27 s`).
   - Each clip receives `~0.88 s` (`≥ 0.5 s` minimum floor) → high-motion clips speed up (`≤ 2.0×`) or trim symmetrically around each clip's key frame (`trimmed`).
   - Final duration = `398 − 98 = 300 frames = 10.000 s` (exact!).

---

## 3. Rendering & Export Pipeline

```text
[Live Photos / HEIC+MOV / MP4]
          │
          ▼
  LivePhotoParser  ──►  ClipAnalyzer (cached 100ms motion, sharpness, face XY, RGB stats)
          │
          ▼
  TimelinePlanner  ──►  Deterministic Segment[] (exact totalFrames == round(T * fps))
          │
          ├─── Fast Path (1 unmodified clip, muted) ──► Media3 Transformer
          │
          └─── Full GPU Pipeline (multi-clip / interpolation / transitions / LUTs):
                 │
                 ├──► Bounded Sequential Decoder (<= 2 clips open, peak RAM < 400 MB)
                 │        │
                 │        ▼
                 │    FrameInterpolator (High: RIFE TFLite -> GPU OptFlow; Mid: OptFlow; Low: Blend)
                 │        │
                 │        ▼
                 │    GpuVideoCompositor (GLES 3.0):
                 │      • HDR HLG/PQ -> SDR ACES tone-mapping
                 │      • Crop / Fit-Blur / Fit-Solid + Face-aware pan + Ken Burns + Stabilization
                 │      • Colour Match + 64^3 LUT + ToneCurve + LookAdjustments
                 │      • 6 Transitions (Crossfade, Dip B/W, Slide, Zoom, Liquid-Glass Morph)
                 │      • Watermark & Date/Time overlay
                 │        │
                 │        ▼
                 │    Hardware MediaCodec Surface Encoder (H.264 / HEVC, fallback to SW w/ warning)
                 │
                 ├──► AudioPipeline (48 kHz Stereo):
                 │      • Decode clip audio + local music
                 │      • WSOLA pitch-preserving time-stretch (0.5x–2.0x)
                 │      • Equal-power crossfade + auto-ducking + beat detection
                 │      • Loudness normalization (-16 LUFS, -1 dBTP limiter) -> AAC-LC 128–320 kbps
                 │
                 ▼
            MediaMuxer ──► Mp4FastStart (moov before mdat + "Created with LumenCam Live to Video")
                 │
                 ▼
          OutputVerifier (duration ±1 frame, resolution, codec, fast-start; 1 auto-retry on failure)
                 │
                 ▼
       MediaStore Movies/LumenCam (scoped storage, earliest capture timestamp, optional GPS)
```

---

## 4. Device Tier Limits

| Tier | Max Output | Frame Interpolation | Realtime Preview |
|---|---|---|---|
| **Low** (`≤ 3 GB` RAM / weak SoC) | `1080p30`, H.264 | Frame blending (`Off` -> duplication) | `540p` realtime |
| **Mid** | `1080p60` / `4K30` (encoder-gated) | GPU Optical Flow (`ltv_optflow.frag`) | `720p` realtime |
| **High** (`≥ 8 GB` RAM / flagship SoC) | `4K60`, HEVC, HDR (HLG when all sources HDR) | Optional LiteRT RIFE model + GPU Optical Flow | `1080p` realtime |

---

## 5. Known Limitations & Honest Notes

- **Physical-device benchmarks:** All 76 JVM unit tests (parsers, planner, fast-start MP4 relocator, audio LUFS/WSOLA/beat detector, stabilization/colour match) and release APK builds (`:app:assembleRelease` + `:benchmark:assembleBenchmark`) are verified on this workstation; on-device export timing and MediaCodec hardware encoder profiles should be run on physical Low/Mid/High devices via `./gradlew :app:connectedDebugAndroidTest` and `./gradlew :benchmark:connectedBenchmarkAndroidTest`.
- **Optional RIFE TFLite model:** High-tier devices automatically use `filesDir/models/rife_int8.tflite` if provisioned and fall back seamlessly to GPU Optical Flow (`ltv_optflow.frag`) without any APK bloat.
- **Audio pitch preservation outside `0.5×–2.0×`:** For extreme speeds (`< 0.5×` or `> 2.0×`), WSOLA pitch preservation is bypassed cleanly and noted in the export summary.
- **HDR HLG output:** Enabled only when the device HEVC Main10 encoder supports HDR **and** every input clip in the project is HDR; mixed HDR+SDR projects automatically tone-map HDR clips to SDR BT.709 via ACES filmic rolloff.
