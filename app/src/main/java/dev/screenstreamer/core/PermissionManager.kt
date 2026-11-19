package dev.screenstreamer.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Thin wrappers around the runtime permissions this app needs.
 * The MediaProjection consent itself is requested by [android.media.projection.MediaProjectionManager]
 * and is handled by the activity, not here.
 */
object PermissionManager {

    fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.POST_NOTIFICATIONS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun canDrawOverlays(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    fun openNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            openAppDetails(context)
        }
    }

    fun openBatterySettings(context: Context) {
        // ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS lists every app; the direct
        // ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS would need a Play policy declaration.
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            openAppDetails(context)
        }
    }

    private fun openAppDetails(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        )
    }
}
