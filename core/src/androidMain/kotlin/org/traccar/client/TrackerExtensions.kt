package org.traccar.client

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.edit
import androidx.core.content.getSystemService

internal const val PREFERENCES_NAME = "traccar-client-sdk"
private const val BATTERY_PROMPTED_KEY = "battery-prompted"

/** Starts tracking, or with [testPositions] a test ([Tracker.startTest]), and asks for what it needs first. */
suspend fun Tracker.startTracking(context: Context, testPositions: Int? = null) {
    TrackerService.ensureNotificationChannel(context)
    if (!ensurePermissions(context)) {
        Log.log("Permissions denied")
        throw IllegalStateException("Location permission denied")
    }
    if (config.promptBatteryOptimization) promptBatteryOptimization(context)
    if (testPositions == null) start() else startTest(testPositions)
}

/**
 * One position now, with [alarm] (an SOS) raised at [alarmTime] (epoch milliseconds; null: now). Needs any location
 * permission ([canRequestPosition]), and never opens a permission screen: an SOS must not wait on a question the rider
 * may not answer, and a screen cannot open from a locked phone. Throws when no location is allowed.
 */
suspend fun Tracker.requestPosition(context: Context, alarm: String? = null, alarmTime: Long? = null): Boolean {
    if (!canRequestPosition { hasPermission(context, it) }) {
        Log.log("Permissions denied")
        throw IllegalStateException("Location permission denied")
    }
    return requestPosition(alarm, alarmTime)
}

/**
 * Sets the tracking notification's [title] and [text] while tracking runs (a status the app keeps current, say the
 * time of the last position sent). The config's notification text is used again after a stop. True when shown.
 */
fun updateTrackerNotification(context: Context, title: String?, text: String): Boolean =
    TrackerService.update(context, title, text)

/**
 * The tracking notification's wording per state. From then on the SDK keeps the notification current by itself from
 * its status (no internet, no GPS, refused, nothing sent, last sent), also while the app sleeps or is closed, unless
 * the app set its own text ([updateTrackerNotification]; [clearTrackerNotification] gives the notification back).
 * Kept on the phone. True when shown now.
 */
fun setTrackerNoticeTexts(context: Context, texts: NoticeTexts): Boolean = TrackerService.setTexts(context, texts)

/** Drops the app's own text ([updateTrackerNotification]): the state's wording shows again. */
fun clearTrackerNotification(context: Context): Boolean = TrackerService.clearAppText(context)

private fun promptBatteryOptimization(context: Context) {
    val powerManager = context.getSystemService<PowerManager>() ?: return
    if (powerManager.isIgnoringBatteryOptimizations(context.packageName)) return
    val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    if (preferences.getBoolean(BATTERY_PROMPTED_KEY, false)) return
    context.startActivity(
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    preferences.edit { putBoolean(BATTERY_PROMPTED_KEY, true) }
}
