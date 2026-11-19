# Phase 1 report — ScreenStreamer (Live Tutorial Streamer)

## 1. What was built

Phase 1 (local screen recorder) source, under `app/`:

- `app/MainActivity` — dashboard: start/stop button, live elapsed timer, quality presets
  (Small / Light / Sharp), recordings list, share action, battery/notification settings links.
- `core/SessionController` — single owner of session lifecycle; coordinates service, engine,
  MediaStore publish; survives the activity being destroyed.
- `core/SessionState` — `QualityPreset`, `RecordingStatus`, `RecordingEntry`, `SessionSnapshot`.
- `core/PermissionManager` — notification permission helper + settings deep links.
- `recording/RecordingEngine` — one `RtmpDisplay` (RootEncoder `DisplayBase`) used for
  recording only. No RTMP socket. Same H.264 encoder will feed RTMP in Phase 2.
- `recording/MediaStoreManager` — records to app-private storage, publishes to
  `Movies/ScreenStreamer` on finalize (the §7 fallback, because RootEncoder cannot reliably
  write to a MediaStore pending fd).
- `service/RecordingForegroundService` — `mediaProjection` foreground service, partial wake
  lock (4 h cap), notification with a Stop action.

## 2. Verified version set

| Item | Value | Source checked |
| --- | --- | --- |
| RootEncoder | 2.8.2 | github.com/pedroSG94/RootEncoder/releases (published 2026-11-11); `gradle/libs.versions.toml` on master (agp 9.3.2, kotlin 2.4.20, compileSdk 35) |
| AGP (app) | 9.5.1 | dl.google.com/.../gradle/maven-metadata.xml; AGP 9.5 supports max API 37, min Gradle 9.6.0, min JDK 17 |
| Gradle | 9.9.1 | services.gradle.org/versions/current (9.9.1, final, released) |
| Kotlin | 2.4.21 | plugins.gradle.org Kotlin plugin metadata (2.5.0 is RC only) |
| compileSdk / targetSdk | 36 / 36 | developer.android.com/build/releases/gradle-plugin |
| minSdk | 29 | MediaProjection + MediaStore IS_PENDING + AudioPlaybackCapture |
| JDK (build) | 17 (`jvmToolchain(17)`) | matches RootEncoder's compiled target |
| core-ktx | 1.19.1 | dl.google.com maven-metadata.xml |
| appcompat | 1.7.1 | dl.google.com maven-metadata.xml |
| material | 1.14.0 | dl.google.com maven-metadata.xml |

## 3. Build and test results

- **Build verified**: NO — Gradle's native-platform (`libnative-platform.so`) is a glibc binary
  and segfaults when loaded into this Android (bionic) JVM. This is an environment limitation
  of building on the phone, not a source defect. Syntax of all non-UI Kotlin modules was
  checked with `kotlinc` against `android.jar 36` + RootEncoder 2.8.2 classes and compiles
  clean after fixing:
  1. `QualityPreset` parameter order (removed unused `labelKeyText`).
  2. `MediaStore.Volume` misuse → `MediaStore.Video.Media.EXTERNAL_CONTENT_URI`.
  3. Self-import + a KDoc `/*` sequence inside a backtick span.
  4. Missing `android.content.ContentUris` import.
  5. `ConnectChecker.onConnectionFailed` return type (`Unit`, not `Int`).
- **Emulator tested**: NO.
- **Physical-device tested**: NO.
- **Not yet tested**: 10-minute recording, app switching, screen off/on.

Build on a Windows PC: `gradlew.bat assembleDebug` (see `README-build.md`).

## 4. Resource measurements

Not measured yet (no build/run). Budgets from AGENTS.md §8 stand as starting points.

## 5. Known limits

- No audio, no RTMP, no overlay (by design, later phases).
- Gallery insertion happens after `stopRecord()` returns; the temp MP4 is app-private until then.
- Screen-off behaviour and long runs are not yet tested on a physical device.
- Build not verified on this device (environment limitation).

## 6. Recommended next step

Run `gradlew.bat assembleDebug` on a Windows PC, install on the OnePlus Nord CE4 Lite, and
execute the Phase 1 acceptance tests (start/stop, app switching, 10-minute run, screen off/on,
MP4 playback in Gallery). Report results before Phase 2.
