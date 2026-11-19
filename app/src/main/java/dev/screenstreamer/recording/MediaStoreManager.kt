package dev.screenstreamer.recording
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * Phase 1 storage strategy.
 *
 * RootEncoder's recording API accepts either a path or a [java.io.FileDescriptor]
 * (`DisplayBase.startRecord(String)` / `startRecord(FileDescriptor)`), and its default
 * [com.pedro.library.util.AndroidMuxerRecordController] wraps both in `MediaMuxer(path|fd, MPEG_4)`.
 *
 * A MediaStore collection item is *not* stable across a whole recording: its `IS_PENDING` flag must
 * be cleared by a second `ContentResolver.update()` after the muxer has written the moov atom, and
 * the item must stay reachable while it is being written. Handing a raw fd straight from
 * `openFileDescriptor("rw")` would work only until the first `update()`, and any failure mid-session
 * would leave an orphaned pending row.
 *
 * Phase 1 therefore records into app-private storage (`filesDir/recordings/<name>.mp4`) and, once
 * `stopRecord()` has returned, inserts the finished file into MediaStore
 * (`Movies/ScreenStreamer`) and deletes the temporary file. This is exactly the fallback
 * Section 7 of AGENTS.md allows. The fd path stays available for Phase 2 if a live gallery entry
 * becomes desirable.
 */
object MediaStoreManager {

    private const val TAG = "ScreenStreamerMedia"
    private const val RELATIVE_DIR = "Movies/ScreenStreamer"

    data class SavedRecording(
        val id: Long,
        val displayName: String,
        val sizeBytes: Long
    )

    /** Directory for in-progress recordings. App-private: no storage permission needed. */
    fun recordingsDir(context: Context): File =
        File(context.filesDir, "recordings").apply { mkdirs() }

    fun newTempFile(context: Context): File {
        val dir = recordingsDir(context)
        // Timestamped so a session that dies before publishing leaves an identifiable file.
        val name = "screenstreamer-${System.currentTimeMillis()}.mp4"
        return File(dir, name)
    }

    /**
     * Publishes a finished MP4 into MediaStore.
     *
     * Uses `IS_PENDING` (API 29+): the row is invisible to other apps until it is cleared, and
     * on a failed insert the row is deleted so the Gallery never shows a broken entry.
     */
    fun publish(context: Context, tempFile: File): SavedRecording? {
        if (!tempFile.exists() || tempFile.length() == 0L) {
            Log.w(TAG, "publish: temp file missing or empty: ${tempFile.name}")
            return null
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, tempFile.name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_DIR)
            put(MediaStore.Video.Media.IS_PENDING, 1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            }
        }
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        var uri: Uri? = null
        var ok = false
        try {
            uri = resolver.insert(collection, values) ?: return null
            resolver.openOutputStream(uri, "w")?.use { out ->
                tempFile.inputStream().use { it.copyTo(out, COPY_BUFFER) }
            } ?: error("openOutputStream returned null")

            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            ok = true
        } catch (t: Throwable) {
            Log.e(TAG, "publish failed", t)
        } finally {
            if (!ok) {
                // Never leave a half-written pending row behind.
                uri?.let { runCatching { resolver.delete(it, null, null) } }
            }
        }
        if (!ok || uri == null) return null

        val id = ContentUris.parseId(uri)
        val size = runCatching {
            resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: tempFile.length()
        }.getOrDefault(tempFile.length())
        // Only now that the gallery copy exists is the temp file safe to remove.
        if (!tempFile.delete()) Log.w(TAG, "could not delete temp file ${tempFile.name}")
        return SavedRecording(id = id, displayName = tempFile.name, sizeBytes = size)
    }

    /** Recent recordings for the dashboard list. */
    fun queryRecent(context: Context, limit: Int = 20): List<dev.screenstreamer.core.RecordingEntry> {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATE_ADDED
        )
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("$RELATIVE_DIR%")
        val out = ArrayList<dev.screenstreamer.core.RecordingEntry>()
        context.contentResolver.query(
            collection,
            projection,
            selection,
            args,
            "${MediaStore.Video.Media.DATE_ADDED} DESC LIMIT $limit"
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            while (c.moveToNext()) {
                out += dev.screenstreamer.core.RecordingEntry(
                    id = c.getLong(idCol),
                    displayName = c.getString(nameCol) ?: "recording.mp4",
                    sizeBytes = c.getLong(sizeCol),
                    durationMs = c.getLong(durCol),
                    addedSeconds = c.getLong(dateCol)
                )
            }
        }
        return out
    }

    fun uriFor(context: Context, id: Long): Uri {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        return ContentUris.withAppendedId(collection, id)
    }

    fun delete(context: Context, id: Long): Boolean =
        runCatching { context.contentResolver.delete(uriFor(context, id), null, null) > 0 }
            .getOrDefault(false)

    private const val COPY_BUFFER = 256 * 1024
}
