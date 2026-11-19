# Keep RootEncoder (used reflectively by MediaCodec paths and protocol modules).
-keep class com.pedro.** { *; }
-dontwarn com.pedro.**

# Kotlin metadata / coroutines
-dontwarn kotlinx.coroutines.**
-keepclassmembers class kotlin.Metadata { public <methods>; }
