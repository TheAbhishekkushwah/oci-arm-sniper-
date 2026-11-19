package dev.screenstreamer.core

/** Quality presets. Recording quality always equals stream quality: one shared encoder. */
enum class QualityPreset(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int
) {
    SMALL(1280, 720, 30, 1_200_000),
    LIGHT(1280, 720, 30, 2_800_000),
    SHARP(1920, 1080, 30, 4_500_000)
}

/** Recording output states. Stream states are added in Phase 2. */
enum class RecordingStatus {
    IDLE,
    STARTING,
    RECORDING,
    FINALIZING,
    SAVED,
    FAILED
}

/** A finished recording as reported by MediaStore. */
data class RecordingEntry(
    val id: Long,
    val displayName: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val addedSeconds: Long
)

/** Immutable snapshot the UI renders. */
data class SessionSnapshot(
    val status: RecordingStatus = RecordingStatus.IDLE,
    val quality: QualityPreset = QualityPreset.LIGHT,
    val errorMessage: String? = null,
    val elapsedSeconds: Long = 0L,
    val lastRecording: RecordingEntry? = null,
    val recordings: List<RecordingEntry> = emptyList()
)
