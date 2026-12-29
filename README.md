# App Inspector

A root-free Android utility built with **Kotlin**, **Jetpack Compose**, and **Material 3** (AMOLED theme) for inspecting installed apps, analyzing APK/split bundles, extracting packages, and managing device storage safely.

---

## Features

### 3-Tab AMOLED Interface
- **Shared `Device` Header:** Persistent top overview across tabs with quick access to diagnostics export and staging-cache cleanup.
- **Floating 3-Pill Bottom Bar:** Fast switching between **Apps**, **Files**, and **Folders**, with safe-area/insets padding so bottom items are never covered.
- **Middle-Ellipsis List Polish:** Long filenames truncate cleanly without mid-word wrapping or badge collisions.

### Apps & Files Inspection
- **Binary `AndroidManifest.xml` Decoder:** Offline parsing of package metadata, versions, permissions, and components without external tools.
- **Signing Certificate Reader:** Extracts and displays **SHA-256** signing certificate fingerprints.
- **Installed-vs-File Diffing:** Compare an APK/bundle on disk directly against the currently installed version on the device.
- **Incremental Scan Cache:** Keeps repeated scans fast, backed by a package broadcast receiver for live install/update/remove tracking.

### One-Button Extraction Engine
- **Format-Agnostic Magic-Byte Detection:** Identifies archives via `PK\x03\x04` sniffing rather than relying solely on file extensions.
- **Full Package Support:** Handles single `.apk`, split bundles (`.apks`, `.xapk`, `.apkm`, `.apk.1`, nested `.zip`), installed apps, and `.obb` payloads.
- **Resilient Writes:** Direct-write-first with automatic `.partial` staging and fallback to an `Export/` folder, plus canonical-path symlink guards.
- **Progress & Recovery:** Active scan and extraction workers survive configuration changes/rotation without corrupting partial writes.

### Folders Tab (Storage Browser & Editor)
- **Folder-First Tree Navigation:** Clickable breadcrumbs, Up/Back controls, and quick-jump pins.
- **Built-In Text/Config Viewer & Editor:** View and edit `.txt`, `.json`, `.xml`, `.cfg`, `.ini`, `.log`, `.properties`, and other plain-text files directly in-app.
- **File Management:** Rename, Move, Copy, Delete, New Folder, Share, **Inspect**, and **Extract All**—all routed through `StoragePolicy` guardrails and `FileProvider`.
- **External Handoff:** Safe `Intent.ACTION_VIEW` support for non-text files without `FileUriExposedException`.

---

## Storage & Permissions Policy

- Uses `MANAGE_EXTERNAL_STORAGE` on Android 11+ with clear fallback prompts when permission is missing.
- Targets `/storage/emulated/0/`, `Android/obb`, `Android/cache`, and `Android/media`.
- Strictly skips `Android/data` and any inaccessible or invalid subdirectories.
- Enforces canonical-path symlink checks and null-safe `listFiles()` handling across all file operations.

---

## Building

Builds are automated via **GitHub Actions** CI (no local Android Studio required).

1. Push changes to `main` (or trigger the workflow manually from the **Actions** tab).
2. Download the compiled APK artifact from the completed workflow run.

---

## Repository Layout

```text
app/src/main/java/com/dyary/inspector/
├── core/        # StoragePolicy, FolderOps, extraction engine, manifest/cert decoders
└── ui/          # Compose AMOLED screens (Apps, Files, Folders), navigation, inspection sheets
