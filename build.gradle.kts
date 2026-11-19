// ScreenStreamer - versions verified 2026-11-19 (see docs/PHASE-1-REPORT.md for sources).
// RootEncoder 2.8.2 is built with AGP 9.3.2 + Kotlin 2.4.20, targets compileSdk 35,
// and its artifacts publish kotlin-stdlib 2.2.21 / coroutines 1.11.0 as transitive deps,
// so an identical-or-newer Kotlin from the 2.4.x line is the compatible choice here.
plugins {
    id("com.android.application") version "9.5.1" apply false
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
}
