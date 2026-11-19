package dev.screenstreamer.recording

import android.app.Application
import android.content.Intent
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import com.pedro.library.rtmp.RtmpDisplay
import dev.screenstreamer.core.QualityPreset
import dev.screenstreamer.core.RecordingStatus
import dev.screenstreamer.core.SessionController
import java.io.File

/**
 * RootEncoder-backed screen recorder.
 *
 * Single-encoder rule (AGENTS.md §3): this is the only video encoder in the app.
 * The engine is a [RtmpDisplay] (a [DisplayBase], itself a [StreamBase]) used **without** any
 * RTMP connection. RootEncoder's `getVideoData()` callback already fans every encoded packet to
 * `recordController.recordVideo(...)` and only *additionally* forwards it to the stream client
 * when `streaming == true`. With no `startStream()` call there is no second encoder and no
 * protocol socket, and the MP4 is written from the same H.264 packets a future RTMP output
 * would receive. Phase 2 therefore only has to add `startStream(url)`.
 *
 * Verified against RootEncoder 2.8.2 sources:
 * - `library/src/main/java/com/pedro/library/base/DisplayBase.java` — getVideoData fan-out,
 *   `startRecord(String|FileDescriptor)`, `stopRecord()` (tears the pipeline down only while
 *   no record controller is running).
 * - `library/src/main/java/com/pedro/library/util/AndroidMuxerRecordController.kt` —
 *   `MediaMuxer(fd|path, MUXER_OUTPUT_MPEG_4)`.
 */
class RecordingEngine private constructor(private val app: Application) {

    companion object {
        private const val TAG = "ScreenStreamerRec"

        @Volatile
        private var instance: RecordingEngine? = null

        fun get(app: Application): RecordingEngine =
            instance ?: synchronized(this) {
                instance ?: RecordingEngine(app).also { instance = it }
            }
    }

    @Volatile
    var status: RecordingStatus = RecordingStatus.IDLE

    @Volatile
    var errorMessage: String? = null

    @Volatile
    var quality: QualityPreset = QualityPreset.LIGHT
        private set

    @Volatile
    var currentFile: File? = null
        private set

    @Volatile
    var elapsedMs: Long = 0L
        private set

    @Volatile
    private var rtmpLike: RtmpDisplay? = null

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var sessionStartedAtElapsed: Long = 0L

    @Volatile
    private var lastTimerTickAtElapsed: Long = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.w(TAG, "MediaProjection stopped by system")
            main.post { SessionController.get(app).onProjectionLost() }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            Log.i(TAG, "captured content resized to ${width}x${height}")
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            Log.i(TAG, "captured content visibility=$isVisible")
        }
    }

    /**
     * Starts the encoder and the MP4 recording.
     *
     * RootEncoder dictates the order: set the projection callback, hand over the consent result,
     * then `prepareVideo`, then `startRecord`. Nothing touches the encoder before the consent
     * result exists.
     */
    fun start(consentData: Intent, onStarted: () -> Unit, onFailed: (String) -> Unit) {
        if (status == RecordingStatus.RECORDING || status == RecordingStatus.STARTING) {
            onFailed("Already recording")
            return
        }
        status = RecordingStatus.STARTING
        errorMessage = null
        elapsedMs = 0L
        sessionStartedAtElapsed = android.os.SystemClock.elapsedRealtime()
        lastTimerTickAtElapsed = sessionStartedAtElapsed

        try {
            val engine = RtmpDisplay(app, false, ConnectCheckerImpl()).apply {
                setMediaProjectionCallback(projectionCallback)
                setIntentResult(android.app.Activity.RESULT_OK, consentData)
            }
            rtmpLike = engine

            val preset = quality
            val ok = engine.prepareVideo(
                preset.width,
                preset.height,
                preset.fps,
                preset.bitrateBps,
                0,
                app.resources.displayMetrics.densityDpi,
                -1,
                -1,
                2
            )
            if (!ok) {
                fail(
                    "The device refused ${preset.width}x${preset.height}@${preset.fps} H.264. " +
                        "Try a smaller preset.",
                    onFailed
                )
                return
            }

            // Phase 1 has no audio encoder: RootEncoder derives the muxer track set from
            // `audioInitialized`, which stays false, so the MP4 is video-only.
            val file = MediaStoreManager.newTempFile(app)
            currentFile = file
            engine.startRecord(file.absolutePath)

            status = RecordingStatus.RECORDING
            startTimer()
            onStarted()
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            releaseAll()
            status = RecordingStatus.FAILED
            errorMessage = t.message ?: t.javaClass.simpleName
            onFailed(errorMessage!!)
        }
    }

    /** Stops the MP4 and returns the finished file, or null if nothing usable was written. */
    fun stopAndFinalize(): File? {
        if (status != RecordingStatus.RECORDING && status != RecordingStatus.STARTING) return currentFile
        status = RecordingStatus.FINALIZING
        stopTimer()
        return try {
            rtmpLike?.stopRecord()
            val f = currentFile
            currentFile = null
            rtmpLike = null
            if (f != null && f.exists() && f.length() > 0) f else null
        } catch (t: Throwable) {
            Log.e(TAG, "finalize failed", t)
            errorMessage = t.message ?: t.javaClass.simpleName
            status = RecordingStatus.FAILED
            null
        }
    }

    /** Teardown without publishing. Used when the session must simply end. */
    fun abort() {
        stopTimer()
        try {
            rtmpLike?.stopRecord()
        } catch (t: Throwable) {
            Log.w(TAG, "abort: stopRecord threw", t)
        }
        releaseAll()
        status = RecordingStatus.IDLE
    }

    fun prepareQuality(preset: QualityPreset) {
        if (status == RecordingStatus.IDLE || status == RecordingStatus.FAILED) quality = preset
    }

    private fun releaseAll() {
        try {
            rtmpLike?.stopStream()
        } catch (t: Throwable) {
            Log.w(TAG, "releaseAll: stopStream threw", t)
        }
        rtmpLike = null
        currentFile = null
    }

    private fun startTimer() {
        main.removeCallbacks(timerTick)
        main.post(timerTick)
    }

    private fun stopTimer() {
        main.removeCallbacks(timerTick)
    }

    /** UI/notification tick: at most once per second (AGENTS.md §8). */
    private val timerTick = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastTimerTickAtElapsed >= 1000L) {
                elapsedMs = now - sessionStartedAtElapsed
                lastTimerTickAtElapsed = now
                SessionController.get(app).onTick()
            }
            main.postDelayed(this, 500L)
        }
    }

    private fun fail(message: String, onFailed: (String) -> Unit) {
        releaseAll()
        status = RecordingStatus.FAILED
        errorMessage = message
        onFailed(message)
    }
}

/**
 * Minimal [com.pedro.common.ConnectChecker]. Phase 1 never opens a socket; the RTMP wiring
 * lands in Phase 2 on the same instance.
 */
private class ConnectCheckerImpl : com.pedro.common.ConnectChecker {
    override fun onConnectionStarted(url: String) = Unit
    override fun onConnectionSuccess() = Unit
    override fun onConnectionFailed(reason: String) {
        Log.w("ScreenStreamerRec", "connection failed (unused in Phase 1): $reason")
    }
    override fun onDisconnect() = Unit
    override fun onAuthError() = Unit
    override fun onAuthSuccess() = Unit
}
