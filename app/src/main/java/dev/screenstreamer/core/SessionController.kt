package dev.screenstreamer.core

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import dev.screenstreamer.recording.MediaStoreManager
import dev.screenstreamer.recording.RecordingEngine
import dev.screenstreamer.service.RecordingForegroundService
import java.util.concurrent.Executors

/**
 * Owns the session state machine and coordinates capture, encoder, service and storage.
 * UI code talks to this class only; it never touches the encoder directly (AGENTS.md §4).
 */
class SessionController private constructor(private val app: Application) {

    companion object {
        private const val TAG = "ScreenStreamerCtl"

        @Volatile
        private var instance: SessionController? = null

        fun get(app: Application): SessionController =
            instance ?: synchronized(this) {
                instance ?: SessionController(app).also { instance = it }
            }
    }

    interface Listener {
        fun onSnapshotChanged(snapshot: SessionSnapshot)
    }

    private val engine = RecordingEngine.get(app)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "screenstreamer-io").apply { isDaemon = true }
    }

    private val listeners = LinkedHashSet<Listener>()

    @Volatile
    private var sessionCounter: Long = 0L

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var lastRecording: RecordingEntry? = null

    @Volatile
    private var recordedEntries: List<RecordingEntry> = emptyList()

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                RecordingForegroundService.ACTION_SESSION_STARTED -> {
                    Log.d(TAG, "session started broadcast id=${intent.getLongExtra(RecordingForegroundService.EXTRA_SESSION_ID, -1)}")
                }
                RecordingForegroundService.ACTION_SESSION_STOPPED -> {
                    // Stop came from the notification action (or a redelivered START).
                    // Finalize the recording on the IO thread: muxer finalization blocks.
                    if (engine.status == RecordingStatus.RECORDING ||
                        engine.status == RecordingStatus.STARTING
                    ) {
                        finalizeSession()
                    }
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(RecordingForegroundService.ACTION_SESSION_STARTED)
            addAction(RecordingForegroundService.ACTION_SESSION_STOPPED)
        }
        ContextCompat.registerReceiver(app, sessionReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        // Restore the list of previously saved recordings for the dashboard.
        io.execute { recordedEntries = MediaStoreManager.queryRecent(app); publish() }
    }

    fun addListener(l: Listener) {
        synchronized(listeners) { listeners += l }
        l.onSnapshotChanged(snapshot())
    }

    fun removeListener(l: Listener) {
        synchronized(listeners) { listeners -= l }
    }

    fun snapshot(): SessionSnapshot = SessionSnapshot(
        status = engine.status,
        quality = engine.quality,
        errorMessage = engine.errorMessage,
        elapsedSeconds = engine.elapsedMs / 1000L,
        lastRecording = lastRecording,
        recordings = recordedEntries
    )

    private fun publish() {
        val snap = snapshot()
        val snapshotListeners = synchronized(listeners) { listeners.toList() }
        snapshotListeners.forEach { runCatching { it.onSnapshotChanged(snap) } }
    }

    fun selectQuality(preset: QualityPreset) {
        engine.prepareQuality(preset)
        publish()
    }

    /**
     * Starts a session with a fresh consent result. The consent token is never cached or reused
     * across sessions (AGENTS.md §5.1).
     */
    fun start(consentData: Intent): Boolean {
        if (engine.status == RecordingStatus.RECORDING) return false
        activeSessionId = ++sessionCounter
        // Order matters on Android 14+: foreground service with the mediaProjection type first,
        // then the projection token is used.
        RecordingForegroundService.start(app, activeSessionId)
        engine.start(
            consentData = consentData,
            onStarted = {
                RecordingForegroundService.broadcastSessionStarted(app, activeSessionId)
                publish()
            },
            onFailed = { message ->
                Log.e(TAG, "engine start failed: $message")
                RecordingForegroundService.broadcastSessionStopped(app)
                publish()
            }
        )
        publish()
        return true
    }

    /** Stops the session: finalize the MP4, publish it to MediaStore, stop the service. */
    @Suppress("UNUSED_PARAMETER")
    fun stop() {
        if (engine.status != RecordingStatus.RECORDING && engine.status != RecordingStatus.STARTING) return
        finalizeSession()
    }

    private fun finalizeSession() {
        if (engine.status == RecordingStatus.FINALIZING) return
        engine.status.let { if (it == RecordingStatus.IDLE) return }
        main.post {
            // Status must read Finalizing immediately, before the blocking muxer close.
            publish()
            io.execute {
                val file = engine.stopAndFinalize()
                if (file == null) {
                    Log.w(TAG, "no usable file produced")
                    engine.errorMessage = engine.errorMessage ?: "No usable file was written."
                } else {
                    val saved = MediaStoreManager.publish(app, file)
                    if (saved != null) {
                        val dur = runCatching {
                            android.media.MediaMetadataRetriever().use { mmr ->
                                mmr.setDataSource(file.absolutePath)
                                mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                                    ?.toLongOrNull()
                            }
                        }.getOrNull()
                        lastRecording = RecordingEntry(
                            id = saved.id,
                            displayName = saved.displayName,
                            sizeBytes = saved.sizeBytes,
                            durationMs = dur ?: 0L,
                            addedSeconds = System.currentTimeMillis() / 1000L
                        )
                    } else {
                        Log.w(TAG, "MediaStore publish failed")
                        engine.errorMessage = "The file was recorded but could not be added to the gallery."
                    }
                }
                recordedEntries = MediaStoreManager.queryRecent(app)
                main.post {
                    engine.errorMessage = engine.errorMessage
                    publish()
                }
                RecordingForegroundService.stop(app, activeSessionId)
                engine.abort()
            }
        }
    }

    /** Called by [RecordingEngine] when the system revokes the projection. */
    fun onProjectionLost() {
        Log.w(TAG, "projection lost; finalizing")
        engine.errorMessage = app.getString(dev.screenstreamer.R.string.status_projection_lost)
        finalizeSession()
    }

    /** One-second tick from the engine's timer. */
    fun onTick() {
        publish()
    }

    fun deleteRecording(entry: RecordingEntry) {
        io.execute {
            MediaStoreManager.delete(app, entry.id)
            recordedEntries = MediaStoreManager.queryRecent(app)
            if (lastRecording?.id == entry.id) lastRecording = null
            publish()
        }
    }

    fun refreshRecordings() {
        io.execute {
            recordedEntries = MediaStoreManager.queryRecent(app)
            publish()
        }
    }
}
