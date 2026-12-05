# Clean Shot Mode Architecture (`:feature:cleanshot`)

## Overview
Clean Shot Mode is a dedicated multi-frame computational photography mode in LumenCam's camera mode carousel (`Night · Clean · Portrait · Photo · Video · …`). It captures a short aligned burst while moving people walk through the frame, fuses the cleanest static background pixels across time, and lets the user review, compare, keep chosen subjects, or touch up any remaining area in Magic Eraser.

## Pipeline Diagram

```
  [Camera Shutter in Clean Shot Mode]
                  │
                  ▼
  ┌───────────────────────────────────────────────┐
  │ 1. Burst Capture (CaptureBurstUseCase)        │
  │  • Frame 1 locks AE / AWB / AF                │
  │  • Gyro TripodDetector (handheld vs tripod)   │
  │  • Memory-limited ring buffer + disk spill    │
  │  • Live 16×16 cleanliness heatmap overlay     │
  │  • Smart Duration (stops ~95% clean / 8–30 s) │
  └───────────────┬───────────────────────────────┘
                  │
                  ▼
  ┌───────────────────────────────────────────────┐
  │ 2. Alignment & Quality Filter (JNI C++17)     │
  │  • Sharpness + exposure quality score         │
  │  • Pick sharpest frame as reference           │
  │  • RANSAC homography + bilinear warp          │
  │  • Discard shaken/blurred frames (RMSE > 42)  │
  └───────────────┬───────────────────────────────┘
                  │
                  ▼
  ┌───────────────────────────────────────────────┐
  │ 3. Motion & Person Detection                  │
  │  • Temporal median deviation (fast movers)    │
  │  • ML Kit person segmentation (slow/standing) │
  │  • Static gap mask (occluded in ALL frames)   │
  └───────────────┬───────────────────────────────┘
                  │
                  ▼
  ┌───────────────────────────────────────────────┐
  │ 4. Temporal Background Fusion & Seam Blend    │
  │  • Patch-coherent native C++ tile selection   │
  │  • Multi-band feathered seam blending         │
  │  • Automated ghost check & donor repair       │
  │  • Magic Eraser AI inpaint for static gaps    │
  │  • Active GPU LookState grading               │
  └───────────────┬───────────────────────────────┘
                  │
                  ▼
  ┌───────────────────────────────────────────────┐
  │ 5. Clean Shot Review Screen                   │
  │  • Before / After Compare slider              │
  │  • Keep Subject (tap person to restore)       │
  │  • Fix Area → hands off to Magic Eraser       │
  │  • Save Clean / Save All (+ XMP provenance)   │
  │  • Temp burst cache always cleaned up         │
  └───────────────────────────────────────────────┘
```

## Device Tier Scaling (`CleanShotBudget`)
| Tier | Target Frames | Max Resolution | Smart Duration (Handheld / Tripod) |
|---|---|---|---|
| **Low** | 5 frames | 8 MP (~3264 px) | 8 s / 15 s (up to 30 s manual) |
| **Mid** | 8 frames | 12 MP (~4032 px) | 8 s / 15 s (up to 30 s manual) |
| **High** | 12 frames | Full sensor (~4608 px) | 8 s / 15 s (up to 30 s manual) |

## Failure Handling & Memory Safety
- **Excessive motion:** `TripodDetector` warns `"Keep the phone still"` during capture; if alignment discards too many frames, capture aborts gracefully with `"Too much movement. Try again and hold the phone steady."`
- **Static occlusion gaps:** Pixels covered by a stationary person in every burst frame are flagged in `sourceMap = 2`, automatically inpainted by `:feature:eraser`'s `InpaintUseCase`, recorded in XMP provenance, and surfaced on the Review Screen with `"Some areas were filled with AI"` + toggleable AI/donor attribution overlay.
- **Zero leaked temp files:** `FrameBufferStore` spills frames beyond 22% of heap cap into `cacheDir/cleanshot_tmp/` and deletes every file in a `finally` block on completion, cancellation, or screen stop.
