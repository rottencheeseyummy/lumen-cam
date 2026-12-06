# LumenCam LUT Studio (`:feature:lutstudio`)

LUT Studio brings colour-accurate 3D LUT import/export, a full **Look Builder** (Colour, Quality, HDR, Cinematic), a **20-template library with weighted Most Used tracking**, and a **Community GitHub LUT Browser** directly into LumenCam's shared OpenGL ES 3.0 GPU pipeline.

## 1. Architecture

```text
feature/lutstudio/
├── ui/       LutStudioScreen, LookBuilderScreen, LutImportExportCommunityScreens, LutStudioViewModel
├── domain/   LutStudioModels, LutStudioUseCases (ParseLut, ImportLut, ExportLut, BakeLook, ApplyLook, FetchCommunityIndex, DownloadLutPack, TrackUsage)
├── data/     Room DB (LutStudioDatabase + schemas/), LutStorageManager, BuiltInTemplates (20), UsageRanker, GitHubLutClient, LutStudioRepository
├── engine/   LutParsers, LutWriters, MinimalPngCodec, LutEvaluator, ColorSpaceTransforms, LutThumbnailAndScopes
└── worker/   CommunityIndexRefreshWorker, LutPackDownloadWorker
```

Runtime GPU state is published via `ActiveLut3DRegistry` in `:core:domain`, consumed identically by:
- Live camera preview & video recording (`CameraRenderer` + `grade.frag`)
- Photo capture, post-capture editor & Clean Shot (`OffscreenImageProcessor` + `grade.frag`)
- Live to Video export (`GpuVideoCompositor` + `ltv_compose.frag`)

## 2. Supported Formats

| Format | Import | Export | Notes |
|---|---|---|---|
| `.cube` (Adobe / Resolve) | 1D & 3D (sizes 2–129) | 3D (17, 33, 65) & 1D | Streaming parser, NaN/Inf/range validation + repair mode |
| `.3dl` (Lustre / Flame) | 10/12/16-bit + `Mesh` header | 12-bit Lustre `.3dl` | Canonical axis reorder to R-fastest GPU layout |
| HALD `.png` / `.jpg` | Levels 4–16 auto-detected | Level 8 (64³) & Level 12 (144³) | Pure-Kotlin lossless PNG codec + Bitmap fallback |
| Strip `.png` | Horizontal (`N²×N`), Vertical (`N×N²`), 8×8 `512×512` | Horizontal (`1024×32` / `4096×64`) | Orientation auto-detected |
| `.look` (SpeedGrade) | XML hex/base64/float LUT | — | Extracts embedded 3D cube |
| `.csp` (Cinespace) | 1D pre-LUT + 3D cube | — | Evaluates 1D shaper before 3D lookup |
| `.lmlut` (LumenCam Look) | Zip (`lut.cube`, `look.json`, `meta.json`, `thumb.jpg`) | Full package | Preserves all 4 Look Builder tabs |
| `.zip` packs | Recursive folder categories | — | Hardened: max 50 MB/LUT, 300 MB/pack, 2,000 entries, path-traversal & zip-bomb rejection |

## 3. Colour Science & GPU Engine

- **Interpolation**: Exact 6-tetrahedra interpolation in GLSL ES 3.00 (`lookup3DTetrahedral` via `texelFetch` on `sampler3D`) on MID/HIGH tiers; hardware trilinear (`texture(uLut3D, coord)`) + ordered triangular 8-bit dithering on LOW tier.
- **Working Colour Spaces**: Rec.709/sRGB, Linear Rec.709, ARRI LogC3, Sony S-Log3, Panasonic V-Log, Fujifilm F-Log, Nikon N-Log, Cineon, ACEScct, Rec.2100 HLG, ST.2084 PQ. Auto-detected from file name/title/comments with user override.
- **Device Tier Budgets**:
  - **LOW**: 1 LUT, max `33³`, `GL_RGBA8` + dithering, trilinear.
  - **MID**: Up to 2 stacked LUTs pre-combined into 1 `33³` `GL_RGBA16F` 3D texture, tetrahedral.
  - **HIGH**: Up to 3 stacked LUTs pre-combined into 1 `65³` `GL_RGBA16F` 3D texture, tetrahedral.
- **HDR Modes**: *Apply in SDR then expand* (default), *Apply in HLG working space*, or *Off in HDR*.
- **Bake Look**: Evaluates the complete non-spatial colour chain onto an identity 3D lattice (`17³`, `33³`, `65³`) and lists excluded spatial effects (vignette, grain, halation, bloom, sharpening, gate weave, chromatic aberration, edge softness).

## 4. Look Builder, 20 Templates & Most Used

- **4 Tabs**: Colour (stacked LUTs, tone/WB/split-tone, 8-point Hue-vs-Sat, skin-tone protection, reference-image colour match, 6 style starters), Quality (photo/video format, resolution, 24–60 fps, H.264/HEVC, 8/10-bit, EIS, aspect, Live Photo), HDR, and Cinematic (180° shutter-angle lock + ND tip, Flat/Log, `"LUT baked in"` vs `"Preview only"`, 2.39:1/2.35:1/1.85:1 letterbox, film emulation).
- **Live Scopes & Compare**: Split-view wipe, hold-to-compare, A/B template toggle, RGB Histogram, Luma Waveform, Vectorscope (with skin-tone I-line), and IRE False Colour overlay.
- **Usage Ranking**: Local Room `usage_events` table with 14-day exponential half-life decay (`UsageRanker`) powering the top 4–8 **Most Used** shelf, long-press Filters **Quick-Switch Wheel**, and 3 scene-aware **Smart Suggestions**.

## 5. Community LUTs (GitHub) & Privacy

- Ships with 13 verified public GitHub LUT packs bundled offline in `feature/lutstudio/src/main/assets/lutstudio/community-index.json` (see [community-index-README.md](community-index-README.md)).
- Only communicates with `api.github.com`, `raw.githubusercontent.com`, `github.com`, and `codeload.github.com`. No analytics or personal data are sent; Community LUTs can be disabled completely in **Settings → LUT Studio**.
- Optional personal GitHub token is stored locally with Android `EncryptedSharedPreferences` (`AES256_GCM`).
- Every pack displays an SPDX licence badge (`Free to use`, `Share-alike / conditions`, `Non-commercial`, `Unknown`) with mandatory confirmation before downloading Unknown/Non-commercial packs and export redistribution blocking.
