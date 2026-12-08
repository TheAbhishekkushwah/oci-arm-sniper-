package dev.screenstreamer.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.screenstreamer.R
import dev.screenstreamer.core.PermissionManager
import dev.screenstreamer.core.QualityPreset
import dev.screenstreamer.core.RecordingStatus
import dev.screenstreamer.core.SessionController
import dev.screenstreamer.core.SessionSnapshot

/**
 * Phase 1 dashboard: one button, one status line, one quality selector, one recordings list.
 *
 * No live preview (AGENTS.md §8: the app does almost nothing while a session runs).
 */
class MainActivity : Activity(), SessionController.Listener {

    private lateinit var controller: SessionController
    private lateinit var projectionManager: MediaProjectionManager

    private lateinit var statusText: TextView
    private lateinit var statusTitle: TextView
    private lateinit var subStatus: TextView
    private lateinit var button: Button
    private lateinit var qualityRow: LinearLayout
    private lateinit var recordingsList: LinearLayout
    private lateinit var recordingsHeader: TextView
    private lateinit var shareButton: Button
    private lateinit var errorCard: TextView

    private var projectionResultLauncher: ((Int, Intent?) -> Unit)? = null
    private var permissionResultLauncher: ((Int, Array<out String>, IntArray) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        controller = SessionController.get(application)
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        statusText = findViewById(R.id.status_text)
        statusTitle = findViewById(R.id.status_title)
        subStatus = findViewById(R.id.sub_status)
        button = findViewById(R.id.record_button)
        qualityRow = findViewById(R.id.quality_row)
        recordingsList = findViewById(R.id.recordings_list)
        recordingsHeader = findViewById(R.id.recordings_header)
        shareButton = findViewById(R.id.share_button)
        errorCard = findViewById(R.id.error_card)

        button.setOnClickListener {
            val snap = controller.snapshot()
            when (snap.status) {
                RecordingStatus.IDLE, RecordingStatus.SAVED, RecordingStatus.FAILED -> requestProjection()
                RecordingStatus.RECORDING, RecordingStatus.STARTING -> controller.stop()
                else -> Unit
            }
        }

        findViewById<TextView>(R.id.battery_tip).setOnClickListener {
            PermissionManager.openBatterySettings(this)
        }
        findViewById<Button>(R.id.notification_settings).setOnClickListener {
            PermissionManager.openNotificationSettings(this)
        }

        controller.addListener(this)
        controller.refreshRecordings()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        controller.refreshRecordings()
    }

    override fun onDestroy() {
        controller.removeListener(this)
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1000) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                val started = controller.start(data)
                if (!started) {
                    showError(getString(R.string.error_start_failed, "Session already active"))
                }
                refresh()
            } else {
                showError(getString(R.string.error_projection_permission))
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.isNotEmpty() && grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            showError(getString(R.string.error_notifications_permission))
        }
    }

    private fun requestProjection() {
        // Section 5.1: always ask for fresh consent. The returned token is used once and dropped.
        startActivityForResult(projectionManager.createScreenCaptureIntent(), 1000)
    }

    private fun refresh() {
        controller.refreshRecordings()
    }

    private fun render(s: SessionSnapshot) {
        statusTitle.text = getString(R.string.dashboard_title)
        subStatus.text = when (s.status) {
            RecordingStatus.IDLE -> getString(R.string.dashboard_subtitle)
            RecordingStatus.STARTING -> getString(R.string.status_starting)
            RecordingStatus.RECORDING -> formatElapsed(s.elapsedSeconds)
            RecordingStatus.FINALIZING -> getString(R.string.status_finalizing)
            RecordingStatus.SAVED -> getString(R.string.status_saved)
            RecordingStatus.FAILED -> getString(R.string.status_failed)
        }
        statusText.text = when (s.status) {
            RecordingStatus.IDLE -> getString(R.string.status_idle)
            RecordingStatus.STARTING -> getString(R.string.status_starting)
            RecordingStatus.RECORDING -> getString(R.string.status_recording)
            RecordingStatus.FINALIZING -> getString(R.string.status_finalizing)
            RecordingStatus.SAVED -> getString(R.string.status_saved)
            RecordingStatus.FAILED -> getString(R.string.status_failed)
        }
        statusText.setTextColor(
            resources.getColor(
                when (s.status) {
                    RecordingStatus.RECORDING, RecordingStatus.SAVED -> R.color.accent
                    RecordingStatus.FAILED -> R.color.danger
                    else -> R.color.on_surface_muted
                },
                theme
            )
        )

        val busy = s.status == RecordingStatus.RECORDING || s.status == RecordingStatus.STARTING
        button.text = getString(if (busy) R.string.action_stop else R.string.action_start)
        button.isEnabled = s.status != RecordingStatus.FINALIZING

        qualityRow.visibility = if (busy) View.GONE else View.VISIBLE
        renderQualityRow(s.quality)

        val err = s.errorMessage
        if (err != null) showError(err) else errorCard.visibility = View.GONE

        renderRecordings(s)
    }

    private fun renderQualityRow(current: QualityPreset) {
        qualityRow.removeAllViews()
        QualityPreset.entries.forEach { preset ->
            val b = Button(this).apply {
                text = getString(
                    when (preset) {
                        QualityPreset.SMALL -> R.string.quality_small
                        QualityPreset.LIGHT -> R.string.quality_light
                        QualityPreset.SHARP -> R.string.quality_sharp
                    }
                )
                isEnabled = preset != current
                setOnClickListener {
                    controller.selectQuality(preset)
                    render(controller.snapshot())
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                layoutParams = lp
            }
            qualityRow.addView(b)
        }
    }

    private fun renderRecordings(s: SessionSnapshot) {
        recordingsList.removeAllViews()
        recordingsHeader.text = getString(R.string.section_recordings)
        if (s.recordings.isEmpty()) {
            recordingsList.addView(
                TextView(this).apply {
                    text = getString(R.string.empty_recordings)
                    setTextColor(resources.getColor(R.color.on_surface_muted, theme))
                    textSize = 14f
                }
            )
            shareButton.visibility = View.GONE
            return
        }
        s.recordings.forEach { entry ->
            recordingsList.addView(
                TextView(this).apply {
                    text = getString(
                        R.string.recording_row,
                        entry.displayName,
                        getString(R.string.size_mb, entry.sizeBytes / 1024.0 / 1024.0)
                    )
                    setTextColor(resources.getColor(R.color.on_surface, theme))
                    textSize = 15f
                    setPadding(0, 12, 0, 12)
                }
            )
        }
        shareButton.visibility = if (s.lastRecording != null) View.VISIBLE else View.GONE
        shareButton.setOnClickListener {
            val last = s.lastRecording ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, dev.screenstreamer.recording.MediaStoreManager.uriFor(this@MainActivity, last.id))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.action_share)))
        }
    }

    private fun showError(message: String) {
        errorCard.text = message
        errorCard.visibility = View.VISIBLE
    }

    private fun formatElapsed(seconds: Long): String =
        getString(R.string.duration_min_sec, seconds / 60, seconds % 60)

    override fun onSnapshotChanged(snapshot: SessionSnapshot) {
        runOnUiThread { render(snapshot) }
    }
}
