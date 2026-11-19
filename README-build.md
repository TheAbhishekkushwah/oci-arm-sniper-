# ScreenStreamer build notes (Windows PC, Android Studio)

Phase 1 build (debug):

```bat
gradlew.bat assembleDebug
gradlew.bat lintDebug
```

The APK lands in `app\build\outputs\apk\debug\app-debug.apk`.

## Verified version set (2026-11-19)

| Item | Value | Source checked |
| --- | --- | --- |
| RootEncoder | 2.8.2 (latest stable; JitPack `com.github.pedroSG94:RootEncoder:2.8.2`) | github.com/pedroSG94/RootEncoder/releases (2026-11-11), gradle/libs.versions.toml on master |
| RootEncoder build stack | AGP 9.3.2, Kotlin 2.4.20, compileSdk 35, minSdk 16, JDK 17 | RootEncoder `build.gradle.kts`, `library/build.gradle.kts`, `gradle/libs.versions.toml` |
| Android Gradle Plugin (app) | 9.5.1 | dl.google.com/dl/android/maven2/com/android/tools/build/gradle/maven-metadata.xml; AGP 9.5 supports max API 37, min Gradle 9.6.0, min JDK 17 |
| Gradle | 9.9.1 | services.gradle.org/versions/current (9.9.1, final) |
| Kotlin | 2.4.21 (latest stable; 2.5.0 is RC only) | plugins.gradle.org Kotlin plugin metadata |
| compileSdk / targetSdk | 36 / 36 | developer.android.com/build/releases/gradle-plugin (max 37) |
| minSdk | 29 | MediaProjection + MediaStore IS_PENDING + AudioPlaybackCapture need API 29 |
| JDK (build) | 17 toolchain (`jvmToolchain(17)`) | matches RootEncoder's compiled target |
| App dependencies | core-ktx 1.19.1, appcompat 1.7.1, material 1.14.0, constraintlayout 2.2.2 | dl.google.com maven-metadata.xml |

Sources are listed with the URLs above and repeated in `docs/PHASE-1-REPORT.md`.

## Phase 1 implementation map

- `app/MainActivity` — dashboard, quality presets, recordings list, MediaProjection consent.
- `core/SessionController` — session state machine; the only owner of session lifecycle.
- `core/SessionState` — enums/data classes (QualityPreset, RecordingStatus, RecordingEntry).
- `core/PermissionManager` — notification and battery settings helpers.
- `recording/RecordingEngine` — one `RtmpDisplay` (RootEncoder DisplayBase) used for
  recording only; same H.264 encoder will feed RTMP in Phase 2 (single-encoder rule).
- `recording/MediaStoreManager` — temp file in app storage, publish to `Movies/ScreenStreamer`
  on finalize (the §7 fallback: RootEncoder cannot reliably write to a MediaStore pending fd).
- `service/RecordingForegroundService` — mediaProjection foreground service, wake lock,
  notification with a Stop action, 4 h wake-lock cap.

## Known Phase 1 limits

- No audio, no RTMP, no overlay (by design, later phases).
- Gallery insertion happens after `stopRecord()` returns; the temp MP4 is app-private until then.
- Screen-off behaviour and long runs are not yet tested on a physical device.
