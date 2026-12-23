# App Inspector

An offline app inspector and file organizer for Android 11+, built with Kotlin and Jetpack Compose. Made for android 11+ phones.

No internet permission, root, Shizuku or analytics.

## Features
- Installed apps: versions, install dates, target SDK, 32/64-bit, split APKs, permissions, signing certificate
- Export APKs (splits as `.apks`) and save the app list as CSV or JSON
- Files grouped by type, with custom groups, pinned and ignored folders
- Duplicate finder and batch delete
- Install APKs and compare signatures first
- AMOLED, dark and light themes

## Install
Download the APK from **Releases** and open it on your phone. Android will ask you to allow installs from that source.

**Deleting files is permanent.** Uninstalling an app normally deletes its data too.

## Permissions
| Permission | Why |
|---|---|
| All files access | List, open and delete files on shared storage |
| Usage Access (optional) | App, data and cache sizes |
| See all apps | Build the installed app list |
| Install / uninstall requests | Android still asks you to confirm each one |

If Usage Access is greyed out: App info > App Inspector > ⋮ > Allow restricted settings.

## Limits
- Export copies APKs only, not app data or OBB files.
- `Android/data`, `Android/obb` and SD cards are not scanned.
- Live per-app RAM is not available to a normal app.
- ## Screenshots

| AMOLED | Dark | Light |
| :---: | :---: | :---: |
| <img src="screenshots/amoled.jpg" width="220" /> | <img src="screenshots/dark.jpg" width="220" /> | <img src="screenshots/light.jpg" width="220" /> |

| All Packages (462) | App Details & SHA-256 | Permissions Inspector |
| :---: | :---: | :---: |
| <img src="screenshots/all-packages.jpg" width="220" /> | <img src="screenshots/app-details.jpg" width="220" /> | <img src="screenshots/app-permissions.jpg" width="220" /> |
