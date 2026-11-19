# AGENTS.md — ScreenStreamer (Live Tutorial Streamer)

## Role and goal

Senior Android engineer. Build ScreenStreamer, a lightweight stable Kotlin app that captures the
phone screen with MediaProjection, live-streams over RTMP to Telegram, saves the same stream as
a local MP4, mixes internal audio + mic into one AAC track, supports on-screen annotation, and
keeps running while the presenter switches apps.

## Working rules

- One phase at a time (see Phases). Stop after each phase and wait for approval.
- Inspect before changing. Verify, do not assume. Label results: Build verified / Emulator tested /
  Physical-device tested / Not yet tested.
- minSdk 29.
- Never log or expose the Stream Key.
- Versions: pick latest stable mutually compatible set from official sources; record versions + sources.

## Single-encoder rule (mandatory)

One video encoder + one audio encoder per session. Both outputs receive the same encoded packets.
RTMP and MP4 share the encoder. No second encoder for recording.

## Phases

1. Local screen recorder — DONE (source written; build not verified on this device, see report).
2. Telegram RTMP + simultaneous MP4.
3. Internal audio + microphone.
4. Controls and quality.
5. Annotation.
6. Multi-device hardening.

## Current status

Phase 1 source is complete under `app/`. Build verification on this device is blocked: Gradle's
native-platform library is a glibc binary and cannot load into this Android (bionic) JVM
(segfault). Syntax of all non-UI Kotlin modules was checked with kotlinc against android.jar 36
+ RootEncoder 2.8.2 classes and compiles clean after fixing (1) QualityPreset parameter order,
(2) MediaStore.Volume misuse -> EXTERNAL_CONTENT_URI, (3) self-import + KDoc `/*` in comment,
(4) missing ContentUris import, (5) ConnectChecker.onConnectionFailed return type.

Build on a Windows PC: `gradlew.bat assembleDebug`. See `README-build.md`.
