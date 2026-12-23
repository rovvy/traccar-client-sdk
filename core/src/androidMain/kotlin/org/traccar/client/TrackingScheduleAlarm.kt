package org.traccar.client

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.AlarmManagerCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.core.content.getSystemService
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

private const val SCHEDULE_KEY = "tracking-schedule"
private const val CHANNEL_ID = "tracker-notices"
private const val NOTICE_ID = 0x7AC1

/**
 * The schedule as kept on the phone, with its two notices. A tap on one opens the app, which can start tracking in the
 * foreground. The first is shown when tracking cannot start by itself at the start time: the phone does not let the app
 * start location tracking from the background (no "Alarms and reminders" permission, or location not allowed all the
 * time). The second is the reminder's.
 */
@Serializable
private data class KeptSchedule(
    val schedule: TrackingSchedule,
    val noticeTitle: String = "",
    val noticeText: String = "",
    val remindTitle: String = "",
    val remindText: String = "",
)

/**
 * Starts and stops tracking at the times of [schedule] by itself, and shows its reminder, also while the app is closed,
 * after an app update and after a reboot. The tracker must have been set up before (`sharedTracker(config)`, as for a
 * start). [noticeTitle] and [noticeText]: the notice shown at the start time when the phone does not let the app start
 * tracking from the background ([canStartTrackingInBackground]); [remindTitle] and [remindText]: the reminder's. A new
 * call replaces the schedule; an empty one clears it. Something due now (a start time already passed) happens at once.
 */
fun setTrackingSchedule(
    context: Context,
    schedule: TrackingSchedule,
    noticeTitle: String = "",
    noticeText: String = "",
    remindTitle: String = "",
    remindText: String = "",
) {
    val app = context.applicationContext
    // a notice still up is old news once the app hands over its schedule (it does so when it opens)
    app.getSystemService<NotificationManager>()?.cancel(NOTICE_ID)
    // saved at once, in call order; the work runs after, under the lock, and reads the schedule as it is then, so the
    // last call's schedule is the one that ends up armed whatever order the work runs in
    if (schedule.isEmpty) clear(app) else save(app, KeptSchedule(schedule, noticeTitle, noticeText, remindTitle, remindText))
    Log.log("Schedule set: start ${schedule.startAt ?: "none"}, stop ${schedule.stopAt ?: "none"}, reminder ${schedule.remindAt ?: "none"}")
    processScope.launch { handleDue(app) }
}

/** The schedule kept on the phone (empty when none). */
fun trackingSchedule(context: Context): TrackingSchedule = load(context.applicationContext)?.schedule ?: TrackingSchedule()

/**
 * Whether tracking can start from the background at the start time: the alarm can wake the phone on time and lets the
 * app start its tracking service (Android 12 and up: "Alarms and reminders"), and location is allowed all the time.
 * The notification permission is not needed: the service runs in the foreground without it.
 */
fun canStartTrackingInBackground(context: Context): Boolean =
    canScheduleExact(context) && hasBackgroundLocation(context)

/** Android 12 and up: whether "Alarms and reminders" is allowed for the app (always true before). */
fun canScheduleExact(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
    return alarmManager(context.applicationContext)?.canScheduleExactAlarms() ?: false
}

private fun hasBackgroundLocation(context: Context): Boolean =
    hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) &&
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || hasPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION))

/**
 * After a reboot, an app update, or a change of the "Alarms and reminders" permission: what was due meanwhile happens
 * now, and the next alarm is set again (exact once the permission allows it).
 */
internal suspend fun handleScheduleAfterRestart(app: Context) {
    if (load(app) != null) handleDue(app)
}

/** One at a time: an alarm, a boot and a new schedule from the app never overwrite each other's schedule. */
private val scheduleLock = Mutex()

internal suspend fun handleDue(app: Context) = scheduleLock.withLock { handleDueLocked(app) }

private suspend fun handleDueLocked(app: Context) {
    val tracker = sharedTracker()
    // read after the tracker, which can take a moment: the schedule as it is now (none: no alarm)
    val now = System.currentTimeMillis()
    val kept = load(app) ?: return arm(app, null)
    if (tracker == null) {
        // nothing can start without a tracker yet: the alarm stays set, so the next one tries again
        Log.log("Schedule: no tracker set up, nothing done")
        arm(app, kept.schedule.nextAt(now))
        return
    }
    // a test is no tracking for good: it stops by itself, and a start makes it that
    when (kept.schedule.stepAt(now, tracker.state.value.let { it.enabled && it.test == null })) {
        TrackingSchedule.Step.START -> if (canStartTrackingInBackground(app)) {
            Log.log("Schedule: tracking starts")
            tracker.start()
        } else {
            Log.log("Schedule: start time, tracking can't start from the background, notice shown")
            showTapNotice(app, NOTICE_ID, kept.noticeTitle, kept.noticeText)
        }
        TrackingSchedule.Step.STOP -> {
            Log.log("Schedule: tracking stops")
            tracker.stop()
        }
        TrackingSchedule.Step.REMIND -> {
            Log.log("Schedule: tracking is still off, notice shown")
            showTapNotice(app, NOTICE_ID, kept.remindTitle, kept.remindText)
        }
        TrackingSchedule.Step.NONE -> Unit
    }
    val left = kept.schedule.after(now)
    if (left.isEmpty) clear(app) else if (left != kept.schedule) save(app, kept.copy(schedule = left))
    arm(app, left.nextAt(now))
}

/** One alarm for the next time: exact when allowed (an exact alarm also lets the app start its service then). */
private fun arm(app: Context, at: Long?) {
    val manager = alarmManager(app) ?: return
    val intent = alarmIntent(app)
    if (at == null) {
        manager.cancel(intent)
        return
    }
    if (canScheduleExact(app)) {
        AlarmManagerCompat.setExactAndAllowWhileIdle(manager, AlarmManager.RTC_WAKEUP, at, intent)
    } else {
        AlarmManagerCompat.setAndAllowWhileIdle(manager, AlarmManager.RTC_WAKEUP, at, intent)
    }
}

/**
 * A notice that alerts and opens the app when tapped, for what the rider must do for tracking to run. True when shown
 * (false without a [text], or without the notification permission).
 */
internal fun showTapNotice(app: Context, id: Int, title: String, text: String): Boolean {
    if (text.isBlank() || !TrackerService.hasNotificationPermission(app)) return false
    val manager = app.getSystemService<NotificationManager>() ?: return false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        // named as the app in the phone's notification settings, as it carries every notice that alerts
        val name = app.applicationInfo.loadLabel(app.packageManager)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) },
        )
    }
    val open = app.packageManager.getLaunchIntentForPackage(app.packageName)?.let {
        PendingIntent.getActivity(app, 1, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
    manager.notify(
        id,
        NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tracker_notification)
            .setContentTitle(title.ifBlank { null })
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build(),
    )
    return true
}

private fun alarmManager(app: Context): AlarmManager? = app.getSystemService()

private fun alarmIntent(app: Context): PendingIntent = PendingIntent.getBroadcast(
    app,
    1,
    Intent(app, ScheduleReceiver::class.java),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
)

private fun preferences(app: Context) = app.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

private fun load(app: Context): KeptSchedule? = readKept(preferences(app).getString(SCHEDULE_KEY, null))

private fun save(app: Context, kept: KeptSchedule) = preferences(app).edit { putString(SCHEDULE_KEY, keptJson.encodeToString(kept)) }

private fun clear(app: Context) = preferences(app).edit { remove(SCHEDULE_KEY) }

/** The schedule's alarm: what is due now happens, and the next alarm is set. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.log("Schedule alarm fired")
        launchWork { handleDue(context.applicationContext) }
    }
}
