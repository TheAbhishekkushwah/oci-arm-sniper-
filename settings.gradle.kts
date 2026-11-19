pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        // RootEncoder is published on JitPack only.
        maven("https://jitpack.io")
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

rootProject.name = "ScreenStreamer"
include(":app")
