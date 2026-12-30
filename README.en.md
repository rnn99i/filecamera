# FileCamera (Patrol Camera)

> **About this repository (derivative notice)**
>
> - **Relationship to upstream**: This repository is a modified derivative of [zjywchenhui/filecamera](https://gitee.com/zjywchenhui/filecamera) (Gitee), based on the original open-source Patrol Camera by zjywchenhui (MIT License). Original copyright belongs to the upstream author (see [LICENSE](./LICENSE)); official releases and history live on the upstream Gitee repository.
> - **Code authorship**: Code added or modified in this derivative (zoom slider + telephoto lens detection, configurable time watermark format, date/time validation when editing watermarks, etc.) was written/modified by the AI coding assistant (Qoder). See the version notes in this file and HANDOVER.md.
> - **Removal notice**: This is an unofficial derivative, not affiliated with the upstream author. If the upstream author objects to this repository, please email **ranningning99i@gmail.com** and this repository and its contents will be deleted immediately.
> - Maintainer contact: ranningning99i@gmail.com

An open-source watermark camera for highway patrols, bridge inspections, pipeline surveys, and similar fieldwork.

No ads, no fees, no hidden terms. Photos and videos stay in the app's private folder tree instead of the personal gallery.

## Downloads

| Version | Best for | Download |
| --- | --- | --- |
| **v20261231 (this repo's modified build, current)** | Upstream v20261202-01 + AI modifications: camera zoom slider & telephoto lens detection, configurable time watermark format, date/time validation for watermark editing | [FileCamera-release-20261231.apk](https://github.com/rnn99i/filecamera/releases/download/v20261231/FileCamera-release-20261231.apk) |
| v20261202-01 (upstream original, reference) | Capture recovery hardened with write-ahead photo registration and photo/video loss prevention; long video watermarks wrap automatically | [FileCamera-v20261202-01.apk](https://gitee.com/zjywchenhui/filecamera/releases/download/v20261202-01/FileCamera-v20261202-01.apk) |
| v20260825-02 (upstream stable legacy, reference) | Photo capture + photo watermarks only; field-proven | [FileCamera v20260825-02 APK](https://gitee.com/zjywchenhui/filecamera/releases/download/v20260825-02/%E5%B7%A1%E6%9F%A5%E7%9B%B8%E6%9C%BAv20260825-02.apk) |

- The current branch is this repo's modified build (based on the upstream rewrite); the first entry, v20261231, is the formally signed release package. Prefer the upstream stable legacy build if you do not need video watermarks.
- This derivative changes a lot; validate on a small scale before broad rollout.
- The APK reports version **1.0** (versionCode `1`). If a higher versionCode is already installed, use `adb install -r -d`.
- [Releases of this repo](https://github.com/rnn99i/filecamera/releases) · [Upstream repository (Gitee)](https://gitee.com/zjywchenhui/filecamera)

## Features

- **Watermark**: independent header/body/footer sections with adjustable text, colors, font sizes, and icon; dynamic route name, pile number, coordinates, time, weather, and address; ZIP export/import for batch deployment.
- **File management**: folder-tree management for photos and videos, including create, rename, move, copy, delete, sort, import/export, thumbnails, and viewers; switch between list and grid thumbnail views (gallery style) with one tap, and long-press then drag to select multiple items.
- **Routes and pile numbers**: import GeoJSON from [Road Manager](https://gitee.com/zjywchenhui/road_manage); photos are matched to the nearest route and pile numbers are calculated automatically.
- **Field data**: optional Amap Web Service key for weather and reverse geocoding; one-tap adcode lookup.
- **QR navigation**: Amap navigation QR code with coordinates, ready to scan after sharing.
- **Camera**: 16:9 / 4:3 / 1:1, touch focus, flash, front/rear camera, zoom presets with a draggable zoom slider (1x/2x/3x/5x/10x presets + continuous zoom, automatic detection of a dedicated telephoto lens), shutter sound, watermark-free original with EXIF/GPS, gallery copy; video as standard MP4 + audio + watermark; 3/5/10-second self-timer, plus a latest-shot thumbnail in the corner with a full-screen swipeable photo viewer. Photos can also have their **watermark text edited after capture** in the photo viewer (the image is re-composited automatically, with date/time validity checks); the time watermark format is configurable in Settings (separators and weekday, with custom patterns).

## Rewrite highlights

- Camera pipeline migrated to **Camera2**; video uses **MediaCodec + Media3 Muxer** to produce standard MP4 with audio, rotation metadata, and interrupted-session recovery.
- **Video watermarks are burned into the recorded frames**; new video browser with playback, paging, delete, share, and export.
- Continuous photo sessions; exit the camera to deliver all new photos at once. Photo watermark scaling uses the screen's longer side.
- **File import rewrite**: streaming writes, parallel workers, and a pre-built folder tree; directories with tens of thousands of files (17 GB / 37k files verified) import in one pass, with a native progress overlay and startup self-healing after an interruption.
- Redesigned camera UI, separate photo/video viewers, and haptic feedback for controls, rows, menus, dialogs, and camera widgets.
- Camera adds a latest-shot thumbnail with a full-screen swipeable viewer, a 3/5/10-second self-timer, and lower shutter-to-exposure latency; the file list adds a gallery-style grid thumbnail view and long-press drag multi-select.
- **Post-capture watermark editing**: the original watermark-free image and a watermark snapshot are saved at capture time; later you can edit the watermark text in the photo viewer and re-composite in one tap (layout, QR code, and EXIF match the camera output).

## Getting started

### Install

1. Download the current or stable legacy APK above.
2. Install on Android 10 (API 29) or later.

### Build from source

```bash
git clone https://github.com/rnn99i/filecamera.git
cd filecamera/source/filecamera
./gradlew assembleDebug
```

Windows:

```powershell
.\gradlew.bat assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

Requirements: Android Studio with AGP 9.x support | SDK 34 | JDK 17+

## Usage

### Weather and address

1. Apply for an Amap **Web Service** API key at [Amap Open Platform](https://lbs.amap.com/).
2. In the app, open **Settings → Key Management** and enter the **Amap Web Service key**.
3. Tap **Fetch** next to the weather adcode field to resolve the city code via GPS.

### Routes and pile numbers

1. Export GeoJSON routes from [Road Manager](https://gitee.com/zjywchenhui/road_manage).
2. In the app, open **Route Management** and import the GeoJSON file.
3. Photos are matched to the nearest route and pile numbers are calculated automatically.

### Automatic route-data updates

The **Route Data Service Address** and **Route Data Service Key** in Key Management are used to update route data from a route data service. Leaving them blank does not affect local route import or use.

### Batch-deploy watermark settings

1. Configure the watermark on one device.
2. Open **Settings → Export Settings Package** and save the ZIP.
3. On target devices, use **Settings → Import Settings Package** and select the ZIP.

### Edit a watermark after capture

1. Open a photo taken by this app (with a watermark) from the file list.
2. Tap the second button **Edit Watermark** in the bottom action bar; the dialog lists the editable watermark texts (title, route name, pile number, coordinates, time, unit, etc.).
3. Change the text and tap **OK**; the app re-composites the watermark over the saved original image and refreshes the photo and its thumbnail. The time field is validated for real calendar dates and clock times (e.g. `12月33日` or `25:00` triggers an alert; full-width punctuation from Chinese keyboards is handled too).

> Note: only photos taken by this app with watermarks enabled are editable; imported old photos have no base image/snapshot. The original base image and snapshot are kept, so a photo can be edited repeatedly.

### Customize the time watermark format

In **Settings → Watermark → Time Format**, pick a preset (e.g. `yyyy:MM:dd E HH:mm:ss`, `yyyy年MM月dd日 E HH:mm:ss`) or choose **Custom…** to type your own pattern (`y` year, `M` month, `d` day, `H` hour, `m` minute, `s` second, `E` weekday). After saving, the new format applies to preview, photos, and videos.

## Tech stack and architecture

Hybrid WebView + Java architecture: H5 handles file lists, settings, route management, and photo/video viewers; Java handles camera, recording, watermark compositing, file indexing, location, weather, and route calculations. Both sides communicate through a unified JS bridge (`task_id + JSON`).

| Category | Technology |
| --- | --- |
| Minimum | Android 10 (API 29) |
| Compile/target SDK | 34 |
| Camera | Camera2 |
| Video encoding | MediaCodec + Media3 Muxer |
| QR code | ZXing 3.5.3 |
| Frontend | WebView (HTML5 / CSS3 / JavaScript) |
| Native | Java 17 |
| Build | AGP 9.x / Gradle 9.x |
| Main dependencies | AppCompat 1.6.1, Material 1.11.0, ExifInterface 1.3.7, WebKit 1.11.0 |

## Version notes

- **Local development build (2026-12-31 early morning, unreleased)**: restored the camera zoom button and added a draggable zoom slider (1x/2x/3x/5x/10x presets + continuous zoom, with automatic detection of a dedicated telephoto lens); added a configurable **time watermark format** in Settings (`watermark.time_format`: 6 presets + custom, applied to preview, photos, and videos); added date/time validity checks when editing a watermark (e.g. `12月33日`, `25:00` trigger an alert; full-width punctuation from Chinese IMEs is normalized; JS + native double validation); verified on a real Xiaomi 11 Ultra (Android 14); delivered `FileCamera-release-20261231.apk`.
- **Local development build (2026-12-30 evening, unreleased)**: added **post-capture watermark editing** (the photo viewer's "Edit Watermark": re-composite with new text, base image + snapshot retained, artifacts cleaned up on delete/copy/overwrite); delivered **release signing** (`signing/` keystore + password notes, `keystore.properties` preconfigured so `assembleRelease` just works); added the run-flow document [RUN_FLOW.md](./RUN_FLOW.md) (full call order starting from the app entry point).
- **Local development build (2026-12-30, unreleased)**: fixed the bottom action bar disappearing after canceling a share while items were still selected (selection UI is now re-synced after every action); added a gallery-style grid thumbnail view and long-press drag multi-select to the file list; added a latest-shot thumbnail with a full-screen swipeable viewer, a 3/5/10-second self-timer, and lower shutter latency to the camera.
- **v20261202-01**: capture recovery hardened — photo tasks (main and optional original) are registered when the shutter is pressed; JPEG processing now stages in the same directory and uses `fsync` plus atomic replacement; startup recovery recognizes both temporary files and photos/videos already moved into `app_data`; failed imports retain their tasks and files, while temporary-file cleanup respects pending references; playable videos are saved even when encoder finalization reports an error. Video watermark line width now matches preview/photos at `260dp × scale`, with automatic wrapping for long text.
- **v20261114-01**: flash behavior aligned with CameraX across all modes — in auto flash the preview stays in `AUTO_FLASH`, so the shot reads the preview frame's `FLASH_REQUIRED` state directly instead of running a separate metering pass just to decide; when flash is needed only one power-metering precapture runs before the shot, with no extra delay in bright or borderline scenes; the shutter sound now plays when the sensor starts exposing, in sync with the flash, instead of waiting for the JPEG to hit disk.
- **v20261113-01**: fixed flash white-out/overexposure in very dark scenes — removed the forced full-power `AE_MODE_ON + FLASH_MODE_SINGLE` path and now meters with AE precapture so the flash power is AE-controlled; auto flash now runs in two stages: `AUTO_FLASH` decides whether light is needed, then `ALWAYS_FLASH` meters and fires the actual shot, so it really flashes in the dark without overexposing; the shutter sound now plays when the camera JPEG starts writing to disk; the flash mode (off/on/auto) is persisted and no longer resets when switching cameras.
- **v20261106-01**: file-operation reliability — per-item progress for deleting/copying/exporting folders; 64 KB streaming for multi-GB video copy and zip export (no whole-file buffers); `pending_file` is now a unified pending-task table (database v8, `op = import/copy/delete`) with write-ahead registration and startup self-healing; the progress overlay shows only `n/N` and a bar, no percentage.

## License

[MIT License](./LICENSE) © 2025 zjywchenhui

## Related projects

- [Road Manager](https://gitee.com/zjywchenhui/road_manage) — route data management and GeoJSON generation
