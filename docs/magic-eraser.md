# Magic Eraser Architecture (`:feature:eraser`)

## Overview
Magic Eraser is a self-contained MVVM + Clean Architecture feature module integrated into LumenCam using the shared Liquid Glass design system (`CameraGlassTheme`, `Modifier.liquidGlass`, `LiquidPicker`, `GlassChip`, `GlassPanel`, `LabeledSlider`).

## Entry Points
1. **Gallery Viewer (`MediaViewerScreen`)** — *Erase* icon button in the bottom Liquid Glass dock for any non-DNG photo.
2. **Post-Capture Quick Preview (`CameraScreen`)** — Brief *✨ Erase* Liquid Glass chip displayed right after capturing a still photo.
3. **Clean Shot Review (`CleanShotReviewScreen`)** — *Fix Area* button exports the fused clean image directly into Magic Eraser.
4. **Android Share Sheet (`MainActivity` + `AndroidManifest.xml`)** — `ACTION_SEND` and `ACTION_EDIT` (`image/*`) intent filters labelled **"Edit in LumenCam"** launch Magic Eraser directly on external photos.

## Processing Pipeline

### 1. Detection & Mask Generation (`DetectObjectsUseCase`, `SegmentMaskUseCase`, `MaskEngine`)
- **Auto-detect on open (optional setting):** Runs ML Kit Object Detection + Selfie Segmentation + classical thin-line wire & dust-spot detectors on `Dispatchers.Default`.
- **Main-subject protection:** Identifies the largest centred/foreground person as `MAIN_SUBJECT` and excludes them from auto-erase suggestions so tapping *Remove background people* never erases the main subject.
- **Selection tools:**
  - *Tap-to-select* (`LiteRtSegmenter.segmentAtPoint`): runs downloaded MobileSAM INT8 on Mid/High tiers, falling back to a sub-120 ms edge-aware flood-fill segmenter.
  - *Manual brush & mask eraser:* variable radius, hardness, and optional C++ edge snapping (`NativeEraserBridge.edgeSnapMask`) that aligns soft boundaries to luminance gradients.
  - *Shadow expansion:* `MaskEngine.expandShadowRegion` extends below-object ground shadows automatically when removing people or standing objects.

### 2. Overlapping Cosine-Feathered Tiling (`TileEngine`)
Large 12–48 MP photos are never fed whole into ML tensors:
1. `TileEngine.computeTiles` partitions the canvas into `512×512` (Low/Mid) or `1024×1024` (High) tiles with a `64 px` overlap margin and skips tiles with zero mask pixels.
2. Each active tile is processed independently (LiteRT LaMa FP16 when installed, or native C++17 PatchMatch via JNI when offline / on *Try again* seed variations).
3. `TileEngine.mergeTiles` blends overlapping regions using separable raised-cosine feather weights so tile seams are invisible.

### 3. LiteRT Delegate Selection & Thermal Guard (`DelegateSelector`, `ThermalBatteryMonitor`)
- Probes delegates in order: **GPU (`GpuDelegate`) → NNAPI (`NnApiDelegate`, API 29+) → XNNPACK multi-threaded CPU**, caching the verified choice in `SharedPreferences`.
- Checks `PowerManager.currentThermalStatus` (API 29+) and `BatteryManager` (< 15% not charging); automatically steps down tile resolution and warns the user when throttled.

### 4. Specialized Tools
- **Wire / Cable Removal (`thinWireInpaint`):** Detects continuous high-contrast thin dark ridges over sky/uniform regions and fills via directional perpendicular gradient interpolation so smooth sky gradients stay artifact-free.
- **Reflection Reduction (`suppressReflections`):** Separates clipped specular veils and re-balances underlying colour transmission with a live `0..100%` slider.
- **Lens Smudge / Haze Fix (`LiveLensHazeAnalyzer` + `dehazeAndSmudgeFix`):** Live camera monitors the existing 64-bin GPU luminance histogram for persistent lifted blacks + compressed spread (> 2 s) and warns at most once per session. Post-capture applies Dark-Channel Prior dehazing + local contrast recovery.
- **Background Expansion / Outpainting (`OutpaintUseCase`) & Smart Fill:** Expands to 1:1, 4:5, 16:9, or custom edges (up to 1.25× Mid / 1.5× High), generating up to 3 selectable variations (or clearly labelled basic mirror+blur fill on Low tier). Also straightens crooked horizons and fills exposed corner triangles automatically.
- **Move Subject (`MoveSubjectUseCase`):** Extracts the selected subject, inpaints the vacated hole, lets the user drag/scale/rotate with rule-of-thirds magnetic snap, composites with feathered edges and a soft contact shadow.

### 5. Non-Destructive History & Provenance (`EditHistoryStore`, `ExportEraserUseCase`, `XmpEditMetadata`)
- Persists up to 35 undo/redo snapshots to `cacheDir/eraser_history/` and saves a new copy into MediaStore `DCIM/Lumen Cam` with EXIF preserved, optional GPS, XMP `LumenCam` edit provenance (recording AI-filled bounding boxes), and an optional `C2paCredentialsService` hook.
