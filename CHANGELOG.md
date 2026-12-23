# Changelog — FALCON

All notable releases of **FALCON (`com.phongvu.videodownloader`)** are documented here.

## [6.5.6] — 2026-12-19 (Build 32)
### Fixed
- Fixed quality preset selection (`1080p`, `720p`, `MP3`) resetting back to `Max 4K` on state reload (`selectPreset` → `savePrefs` → `loadPrefs`).
- Prevented redundant DOM rebuilds in the Library tab using signature caching (`lastHistorySig`).
- Deferred non-critical engine status refreshes (`420ms`) and promoted `.tab-pane` GPU compositing (`translateZ(0)`) for smoother tab switching.

### Verified
- 38/38 JUnit tests passing; clean `lintRelease` and `assembleRelease`; published live on APKPure (`2026-12-21`).

## [6.5.5] — 2026-12-16 (Build 31)
### Changed
- Restored smooth WebView `#falconIntro` animation without layout jump while eliminating first-frame stutter via `requestVideoFrameCallback` reveal and 2.2s deferred background IPC/engine warm-up.

## [6.5.3] — 2026-12-16 (Build 29)
### Fixed
- Fixed Facebook `/share/v/` HTTP 400 redirects using desktop navigation headers (`Sec-Fetch-*`) and anonymous SSR retry.
- Added exact target-Reel ID scoping (`extractFacebookVideoId`, `canonicalizeFacebookUrl`) and Vietnamese HTML entity / `\u00A0` title normalization.
- Fixed error classifier false positive where `"webpage"` matched `"age"`.
- Added reload button (`↻`) inside the 1-tap social login dialog.

## [6.4.6] — 2026-12-13 (Build 22)
### Added
- Official FALCON brand identity, 4K icon, Liquid Glass UI, About modal, X & LinkedIn support, selectable YouTube dubbing language for MP3 extraction, and initial APKPure release.
