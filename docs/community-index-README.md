# LumenCam Community LUT Index (`community-index.json`)

This file documents the schema and verification rules for LumenCam's curated community LUT index, bundled in `feature/lutstudio/src/main/assets/lutstudio/community-index.json` and optionally refreshed over HTTPS when Community LUTs are enabled.

## Schema (Version 1)

```json
{
  "schemaVersion": 1,
  "updatedAt": "2026-12-06T00:00:00Z",
  "reportIssueUrl": "https://github.com/rottencheeseyummy/lumen-cam/issues/new?labels=community-lut-report",
  "repositories": [
    {
      "id": "owner/repo",
      "name": "Human-readable Pack Name",
      "fullName": "owner/repo",
      "author": "owner",
      "description": "Short description of the LUT pack",
      "htmlUrl": "https://github.com/owner/repo",
      "defaultBranch": "main",
      "licence": "MIT",
      "stars": 1100,
      "lutCount": 51,
      "formats": ["png"],
      "tags": ["film", "hald", "analog"],
      "lutRootPath": "haldcluts",
      "samplePaths": [
        "haldcluts/example.png"
      ]
    }
  ]
}
```

## Verification & Licence Rules

1. **Public GitHub repositories only:** Every entry must be a live, non-archived public repository on `github.com` whose default branch tree contains real supported LUT files (`.cube`, `.3dl`, `.png` HALD/strip, `.csp`, `.look`, `.lmlut`).
2. **Accurate SPDX licence tags:** The `licence` field must match the repository's SPDX identifier (`MIT`, `CC0-1.0`, `CC-BY-4.0`, `CC-BY-SA-4.0`, `Apache-2.0`, `GPL-3.0`, etc.). Whenever the GitHub API reports no licence or `NOASSERTION`, the field **must** be set to `"unknown"`.
3. **In-app licence badges & gates:**
   - `Free to use`: `MIT`, `CC0-1.0`, `Apache-2.0`, `BSD-*`, `CC-BY-*`
   - `Share-alike / conditions`: `CC-BY-SA-*`, `GPL-*`, `MPL-2.0`
   - `Non-commercial`: `*-NC*` (requires explicit confirmation before download; blocked from re-export)
   - `Unknown`: `"unknown"` / unspecified (requires explicit confirmation before download; blocked from re-export)
4. **Security caps:** Downloads are restricted to `api.github.com`, `raw.githubusercontent.com`, `github.com`, and `codeload.github.com`. Single LUTs are capped at 50 MB and zip packs at 300 MB / 2,000 entries with path-traversal (`../`) and zip-bomb rejection.

## Submitting or Reporting a Repository

- To propose a new public LUT pack or update an entry, open a pull request updating `feature/lutstudio/src/main/assets/lutstudio/community-index.json`.
- To report broken links, licence mismatches, or abusive content, use the in-app **Report repository** button or file an issue with label `community-lut-report`.
