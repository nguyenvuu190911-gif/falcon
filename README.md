<div align="center">
  <img src="docs/assets/falcon-icon.png" alt="FALCON Logo" width="128" />
  <h1>FALCON — On-Device Media Downloader for Android</h1>
  <p>
    <strong>4K60 YouTube · Dual-Audio (VI + EN) · Embedded Subtitles · TikTok No-Watermark · Facebook & Instagram Stories</strong>
  </p>
  <p>
    <a href="README.vi.md">Tiếng Việt</a> ·
    <a href="#download">Download v6.5.6</a> ·
    <a href="#features">Features</a> ·
    <a href="#architecture">Architecture</a> ·
    <a href="#build-from-source">Build from Source</a> ·
    <a href="ROADMAP.md">Roadmap</a>
  </p>
  <p>
    <img src="https://img.shields.io/badge/Version-6.5.6-10B981?style=for-the-badge" alt="Version 6.5.6" />
    <img src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android 7+" />
    <img src="https://img.shields.io/badge/License-GPL--3.0-F59E0B?style=for-the-badge" alt="GPL-3.0" />
    <img src="https://img.shields.io/badge/APKPure-Published-24C476?style=for-the-badge" alt="APKPure" />
  </p>
  <img src="docs/assets/falcon-banner.png" alt="FALCON Banner" width="760" />
</div>

---

## Why FALCON?

Most Android downloaders either rely on unstable third-party web servers, flood users with intrusive ads, or save only a single audio track.

**FALCON** runs **yt-dlp, FFmpeg, and Aria2c natively on your Android device** using your own residential network — giving you fast parallel downloads, clean media muxing, and a dedicated **Dual-Audio + Embedded Subtitles** workflow ideal for language learners and mobile video creators.

---

## Features

- **Up to 4K60 & Full HD Video:** Automatic best-stream selection (`Max 4K`, `1080p`, `720p`, `480p`) with persistent preset memory.
- **Dual-Audio (VI + EN) & Soft-Embedded Subtitles:** Download both original English and dubbed Vietnamese audio tracks plus VI/EN subtitles inside a single file for offline language switching in **KMPlayer**, **VLC**, or **MPV**.
- **Audio Extraction:** Export clean **MP3 320k**, **M4A (AAC)**, or **FLAC Lossless** — including selectable dubbing track for multi-audio YouTube channels (e.g., MrBeast, Mark Rober).
- **Social Media & Story Resolver:** Dedicated resolver for **Facebook Reels & Stories** (including `/share/v/` short links and exact target-story scoping), **Instagram Reels & Stories**, **TikTok**, **Douyin**, **X (Twitter)**, **LinkedIn**, and **HLS** streams.
- **On-Device Turbo Engine:** 16-thread Aria2c acceleration for high-bandwidth downloads, Foreground Service wake-lock so downloads continue with the screen off, and optional Cloud fallback.
- **Creator-Ready Output:** Saves straight to Android MediaStore (`Movies/PhongVuDownloader`, `Music/PhongVuDownloader`) with 1-tap handoff to **CapCut**, **KMPlayer**, **VLC**, or system share.
- **Privacy First:** Optional 1-tap Facebook / Instagram session login stores cookies strictly on-device — never transmitted to third-party servers.

---

## Screenshots

<div align="center">
  <img src="docs/assets/screen-download.png" width="210" alt="Download Screen" />
  <img src="docs/assets/screen-audio.png" width="210" alt="Audio & Dubbing Screen" />
  <img src="docs/assets/screen-fb-done.png" width="210" alt="Completed Download" />
  <img src="docs/assets/screen-settings.png" width="210" alt="Settings & Turbo Engine" />
</div>

---

## Download

**Latest Stable Release: `v6.5.6` (`versionCode 32` · `136.5 MB` · `arm64-v8a` + `armeabi-v7a`)**

| Option | Link | Notes |
|---|---|---|
| **Official APKPure (Direct)** | [apkpure.com/p/com.phongvu.videodownloader](https://apkpure.com/p/com.phongvu.videodownloader) | Verified APK directly on APKPure |
| **Support Developer via Link4M → APKPure** | [link4m.net/zKvuLs](https://link4m.net/zKvuLs) | Ad-supported Link4M link to FALCON on APKPure |
| **Backup Mirror via Link4M → Google Drive** | [link4m.net/X4eO9](https://link4m.net/X4eO9) | Direct APK backup on Google Drive |

> **Transparency Note:** The Link4M links above are ad-supported. You may use the direct APKPure link or build from source.
>
> ### Separate Windows download
>
> The Windows executable is a separate download; this repository contains the Android source.
>
> - [Windows EXE via Link4M](https://link4m.net/Krzr6qh) (ad-supported)
> - [Windows EXE on Google Drive](https://drive.google.com/file/d/1nrYET58lEBbkbN7zh5n4jEENXbfDeBkd/view?usp=drive_link)

---

## Quick Start

1. Install **FALCON v6.5.6** on Android 7.0+ (`API 24+`).
2. Copy any supported link from YouTube, TikTok, Facebook, Instagram, X, or LinkedIn — or use Android's **Share → FALCON** menu.
3. Tap **Dán (Paste)**, choose your quality (`Max 4K`, `1080p`, `MP3 320k`, `FLAC`, `Sub`), and for multi-audio videos select **Song ngữ VI + EN** + **Nhúng VI + EN**.
4. Tap **Tải xuống (Download)**. Finished files appear immediately in **Thư viện (Library)** and your phone Gallery.

---

## Architecture

- **Language & Runtime:** Kotlin (JVM 17), AndroidX, Material Components, Kotlin Coroutines.
- **UI Layer:** Hardware-accelerated Android WebView (`assets/index.html`) paired with a typed Kotlin `@JavascriptInterface` bridge.
- **Media Engine:** [`youtubedl-android`](https://github.com/yausername/youtubedl-android) (`yt-dlp` + `FFmpeg` + `Aria2c`), `SocialMediaResolver.kt`, `WebViewApiFetcher.kt`, `FfmpegMediaMuxer.kt`, `SubtitleHelper.kt`.
- **Reliability & Storage:** `DownloadForegroundService.kt` (Android 14 `dataSync`), `MediaStoreHelper.kt` (Scoped Storage), `DownloadHistoryStore.kt`, and 38 JUnit unit tests.

---

## Build from Source

```bash
git clone https://github.com/nguyenvuu190911-gif/falcon.git
cd falcon

# Optional: configure your own release signing key
cp keystore.properties.example keystore.properties

# Run unit tests (38 tests)
./gradlew testDebugUnitTest

# Build debug APK
./gradlew assembleDebug
```

> Release signing credentials are never committed to this repository. Without `keystore.properties`, release builds fall back cleanly to the debug keystore for local testing.

---

## Companion Desktop App

Looking for Windows PC? FALCON also ships a companion Windows desktop app (**VU DOWNLOADER FINAL v6.5.6**) featuring adaptive multi-stream HTTP Range downloading and 1080p+ DASH muxing.

---

## License & Legal Notice

FALCON is free software licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE).

This project is intended strictly for downloading content you own, have permission to save, or is available under open licenses. Users are solely responsible for respecting copyright laws and platform terms of service.

---

## Author

Built by **Phong Vu** (`phongvu-dev` · **FALCON Studio**)  
Contact: `nguyenvuu190911@gmail.com` · APKPure: [FALCON](https://apkpure.com/p/com.phongvu.videodownloader)
