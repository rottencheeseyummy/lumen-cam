# Super-Resolution Zoom (Handheld Multi-Frame Upscaling)

Lumen Cam implements on-device **Handheld Multi-Frame Super-Resolution (MFSR)** in `:feature:superres` so digital zoom on single-lens or budget phones remains optically sharp instead of blocky/pixelated.

## How It Works

1. **Auto Trigger & Digital Magnification (`SuperResBudget`)**
   - `SuperResZoomMode.AUTO` (default) triggers automatically in `Photo` and `Pro` (JPEG) modes whenever digital magnification above the active physical lens reaches **≥ 1.5×** (`SuperResZoomMode.ALWAYS` forces MFSR at `1×`; `OFF` disables it).
   - Quick zoom presets (`1×`, `2×`, `4×`, `8×`) and a tappable **`SR`** chip are displayed in the camera zoom bar alongside pinch-to-zoom.

2. **Rapid Handheld Burst Capture (`CaptureSuperResZoomUseCase`)**
   - Captures a short `4..10` frame burst (`18 ms` pacing) after AF converges on Frame 0, then locks AE/AF across frames `1..N-1` so brightness, white balance, and focus stay consistent while natural hand-shake creates fractional sub-pixel shifts.
   - If `FlashMode.ON` is active, the LED is held smoothly in torch mode instead of strobing repeatedly.
   - Burst JPEGs are decoded directly with `inSampleSize` near the native sensor crop grid and deleted immediately after reading to keep RAM usage minimal on `LOW`-tier devices.

3. **C++17 Native Fusion Engine (`liblumen_superres_native.so`)**
   - **Sharpest Anchor Selection**: Scores frames on central gradient energy and selects the sharpest frame as reference.
   - **Coarse-to-Fine Sub-Pixel Registration**: 3-level Gaussian pyramid integer search followed by Inverse-Compositional Lucas-Kanade global flow and Tikhonov-regularized `16×16` dense tile flow (`< 0.03 px` precision).
   - **3×3 Patch-Mean Ghost Rejection**: Compares local 3×3 neighborhood means against reference variance $\sigma_0$ so genuine sub-pixel edge shifts are preserved while moving subjects are cleanly suppressed.
   - **Anisotropic Edge-Aligned Kernel Splatting**: Uses the 2×2 structure tensor to splat tighter across edges ($\sigma_\perp \approx 0.36\,\text{px}$) and wider along edges / flat surfaces ($\sigma_\parallel \approx 0.70\,\text{px}$).
   - **Iterative Back-Projection (IBP)**: Runs 2 exact sensor box-PSF back-projection passes grounded in every valid burst observation.
   - **Luma-Only Halo-Clamped Micro-Contrast**: Applies subtle clamped luminance micro-contrast without chroma noise or sharpening halos.

## Tier Budgets

| Device Tier | Frames (Normal / Throttled) | Max Working Edge | Max Output Edge | Upscale |
| --- | --- | --- | --- | --- |
| `LOW` | 6 / 4 | 1280 px / 1024 px | 2560 px / 2048 px | `2×` (or `3×` at `≥ 3.5×` within cap) |
| `MID` | 8 / 6 | 1600 px / 1440 px | 3200 px / 2880 px | `2×` / `3×` |
| `HIGH` | 10 / 7 | 2000 px / 1600 px | 4096 px / 3200 px | `2×` / `3×` |
