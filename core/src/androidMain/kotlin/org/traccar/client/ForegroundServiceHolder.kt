package org.traccar.client

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.util.Date

class ForegroundServiceHolder(
    scope: ComponentCoroutineScope,
    context: Context,
    private val state: StateFlow<State>,
) : SignalSource {

    override val signals: Flow<Signal> = emptyFlow()

    private val appContext = context.applicationContext

    /**
     * When a service Android refused, or ended, is tried again: the app comes to the front, the phone moves (Android
     * lets an app start its service on a geofence or activity event), and at each heartbeat (allowed once the app is
     * exempt from battery optimization).
     */
    private val startAgain: Flow<Any> =
        merge(AppFront.opened, HeartbeatReceiver.events, GeofenceReceiver.events, ActivityRecognitionReceiver.events)

    init {
        scope.observeState(state, { it.busy }, inactive = false) { busy ->
            if (busy) {
                start()
                startAgain.collect { start() }
            } else {
                stop()
            }
        }
        // the battery profiles switch by themselves while tracking is on. Not started by the service: it may already run
        // for an alarm when tracking starts. They outlive this holder: a switch builds a new tracker
        scope.observeState(state, { it.enabled }, inactive = false) { if (it) BatteryProfileEngine.start(appContext) }
        scope.observeState(state, { it.alarmWaiting }, inactive = null) { waiting ->
            when (waiting) {
                true -> runCatching { AlarmJob.schedule(appContext) }.onFailure { Log.log("Alarm job not set: $it") }
                false -> AlarmJob.cancel(appContext)
                null -> Unit // a new config: the job stays for the new tracker
            }
        }
    }

    private fun start() {
        // a new config while tracking (a battery profile switch, the app's setConfig): the service kept running, and
        // starting it again from the background is refused on Android 12+ unless the app is exempt from battery
        // optimization
        if (TrackerService.isRunning()) return
        if (!canRunService(Build.VERSION.SDK_INT, AppFront.visible) { hasPermission(appContext, it) }) {
            refused("location is not allowed${if (AppFront.visible) "" else " all the time"}")
            return
        }
        val intent = Intent(appContext, TrackerService::class.java)
        try {
            if (startsInForeground(Build.VERSION.SDK_INT)) {
                TrackerService.starting = true
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
        } catch (e: IllegalStateException) {
            TrackerService.starting = false
            refused(e.toString())
        }
    }

    private fun refused(why: String) {
        Log.log("Service start blocked: $why")
        // its notice is about tracking; an alarm goes without the service too (AlarmJob)
        if (state.value.enabled) ServiceRefusal.begin(appContext)
    }

    private fun stop() {
        // a new config (the scope ends, tracking stays on): the service, its notification and the app's text stay for
        // the new tracker
        if (state.value.busy) return
        TrackerService.clearText()
        ServiceRefusal.end(appContext, running = false)
        // a service still on its way must reach the foreground first, or Android ends the app: it stops itself then
        if (TrackerService.starting) return
        appContext.stopService(Intent(appContext, TrackerService::class.java))
    }
}

class TrackerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Keeps the notification current; one per service (onStartCommand runs at every start). */
    private var notices: kotlinx.coroutines.Job? = null

    /** Logs the phone's own switches that stop or slow tracking, while the service runs (for support). */
    private val phoneState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                LocationManager.PROVIDERS_CHANGED_ACTION -> logChange("Location", locationOn())
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> logChange("Battery saver", powerSave())
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> logChange("Doze", idle())
            }
        }
    }
    private val lastPhoneState = mutableMapOf<String, Boolean?>()

    private fun locationOn(): Boolean? = getSystemService<LocationManager>()?.let {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.isLocationEnabled
        else it.isProviderEnabled(LocationManager.GPS_PROVIDER) || it.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }
    private fun powerSave(): Boolean? = getSystemService<PowerManager>()?.isPowerSaveMode
    private fun idle(): Boolean? = getSystemService<PowerManager>()?.isDeviceIdleMode

    // PROVIDERS_CHANGED comes once per provider; only a change of the switch itself is logged
    private fun logChange(name: String, on: Boolean?) = synchronized(lastPhoneState) {
        if (lastPhoneState.containsKey(name) && lastPhoneState[name] == on) return@synchronized
        lastPhoneState[name] = on
        Log.log("$name ${when (on) { true -> "on"; false -> "off"; null -> "unknown" }}")
    }

    override fun onCreate() {
        super.onCreate()
        Log.log("Service created")
        logChange("Location", locationOn())
        logChange("Battery saver", powerSave())
        logChange("Doze", idle())
        val filter = IntentFilter().apply {
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        // system broadcasts only: they reach a receiver that is not exported
        ContextCompat.registerReceiver(this, phoneState, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // no intent: Android itself starts the service again after ending the app, also when location is no longer
        // allowed in the background; it would run without giving positions
        val allowed = intent != null || canRunService(Build.VERSION.SDK_INT, AppFront.visible) { hasPermission(this, it) }
        if (!allowed) Log.log("Service start blocked: location is not allowed all the time")
        val inForeground = allowed && startInForeground(NotificationConfig())
        starting = false
        if (!inForeground) {
            if (trackerStatus.value.enabled) ServiceRefusal.begin(this)
            // started by Android after it ended the app: nothing else loads the tracker, which tells the rider and still
            // sends what waits
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { sharedTracker() }
            stopSelf()
            return START_NOT_STICKY
        }
        synchronized(lock) { running = this }
        Log.log("Service running")
        ServiceRefusal.end(this, running = true)

        serviceScope.launch {
            val tracker = sharedTracker()
            if (tracker?.state?.value?.busy == true) {
                startInForeground(tracker.config.notification)
            } else {
                // tracking was stopped, or the alarm sent, while the service was on its way
                clearText()
                stopSelf()
            }
        }
        // the notification follows the tracker's status by itself (noticeFor), also while the app sleeps or is closed;
        // the ticker catches a limit passing with no status change (no GPS after 10 min, no answer after 30 s). It
        // stops in deep sleep, but the heartbeat alarm (at least every 5 min while tracking) changes the status, and
        // failed sends retry and change it, so the notification still moves on with the screen off
        if (notices?.isActive != true) notices = serviceScope.launch {
            val ticker = flow { while (true) { emit(Unit); delay(30_000) } }
            merge(trackerStatus, ticker).collect { refresh(this@TrackerService) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Log.log("Service destroyed")
        runCatching { unregisterReceiver(phoneState) }
        // after this no update can show a notification; one posted just before (Android removes the foreground
        // notification before onDestroy) is removed here, so none is left once the service is gone
        synchronized(lock) {
            if (running === this) running = null
            getSystemService<NotificationManager>()?.cancel(NOTIFICATION_ID)
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // also without the notification permission (Android 13 and up): the service still runs in the foreground, which
    // keeps tracking alive with the screen off; only its notification is hidden (Android lists the app under active apps)
    private fun startInForeground(settings: NotificationConfig): Boolean {
        val shownNow = hasNotificationPermission(this)
        if (!foreground(buildNotification(settings))) return false
        synchronized(lock) { visible = shownNow }
        return true
    }

    /** Puts the service in the foreground with [notification], or gives it a new one while it is there already. */
    private fun foreground(notification: Notification): Boolean =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: IllegalStateException) {
            Log.log("Foreground start not allowed: $e")
            false
        } catch (e: SecurityException) {
            Log.log("Foreground start denied: $e")
            false
        }

    private fun buildNotification(settings: NotificationConfig): Notification =
        synchronized(lock) { shown(this) }?.let { build(this, it.first, it.second) }
            ?: NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tracker_notification)
                .setContentText(settings.text)
                .setOngoing(true)
                .build()

    companion object {
        private const val CHANNEL_ID = "tracker"
        private const val NOTIFICATION_ID = 0x7AC0
        private const val ALARM_NOTICE_ID = 0x7AC3

        private val lock = Any()
        /** The service while it runs in the foreground; an update shows only then. */
        private var running: TrackerService? = null
        /** Asked of Android, not in the foreground yet. */
        @Volatile
        internal var starting = false
        /** The app's title and text (updateTrackerNotification), kept while tracking is on, also across a new config. */
        private var text: Pair<String?, String>? = null
        /** The wording per state (setTrackerNoticeTexts), kept on the phone so a restart after a reboot has it too. */
        private var texts: NoticeTexts? = null
        private var textsLoaded = false
        /**
         * The notification was posted with the permission held. A service started without it runs in the foreground
         * with nothing shown; once the rider allows notifications, the next post shows it ([post]).
         */
        private var visible = false
        /** What the notification shows now, so a status change that changes nothing posts nothing. */
        private var current: Pair<String?, String>? = null

        private const val NOTICE_TEXTS_KEY = "notice-texts"

        /**
         * The app's own text first (a problem only the app knows), except while an alarm waits, else the state's
         * wording, else null (config).
         */
        private fun shown(context: Context): Pair<String?, String>? {
            val status = trackerStatus.value
            if (!status.alarmWaiting) text?.let { return it }
            val t = loadTexts(context) ?: return text
            return noticeFor(status, t, System.currentTimeMillis()) { clockTime(context, it) } ?: text
        }

        /** Told outside the notification, with the app not on the screen to say it: the alarm was sent, or given up. */
        internal fun alarmEnded(context: Context, alarm: RaisedAlarm) {
            val texts = loadTexts(context) ?: return
            if (AppFront.visible) return
            val (title, text) = alarm.sentAt?.let { texts.alarmSentTitle.withTime(clockTime(context, it)) to texts.alarmSentText }
                ?: (texts.alarmDroppedTitle to texts.alarmDroppedText)
            showTapNotice(context, ALARM_NOTICE_ID, title, text)
        }

        /** The app is on the screen again and says itself what became of the alarm. */
        internal fun clearAlarmNotice(context: Context) {
            context.getSystemService<NotificationManager>()?.cancel(ALARM_NOTICE_ID)
        }

        private fun clockTime(context: Context, time: Long): String =
            android.text.format.DateFormat.getTimeFormat(context).format(Date(time))

        internal fun loadTexts(context: Context): NoticeTexts? = synchronized(lock) {
            if (!textsLoaded) {
                textsLoaded = true
                texts = readKept(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE).getString(NOTICE_TEXTS_KEY, null))
            }
            texts
        }

        private val digits = Regex("[0-9]")
        private fun kind(shown: Pair<String?, String>?) = shown?.let { it.first?.replace(digits, "") to it.second.replace(digits, "") }

        /** Posts the notification again when what it should show changed. */
        private fun refresh(context: Context) = synchronized(lock) {
            val service = running ?: return@synchronized
            val now = shown(context) ?: return@synchronized
            if (now == current) return@synchronized
            post(context, service, now)
        }

        private fun postAgain(context: Context): Boolean {
            val service = running ?: return false
            return post(context, service, shown(context) ?: return false)
        }

        private fun post(context: Context, service: TrackerService, shown: Pair<String?, String>): Boolean {
            if (!hasNotificationPermission(context)) return false
            val manager = context.getSystemService<NotificationManager>() ?: return false
            if (!visible) {
                // started without the permission, allowed since: the service shows its notification now
                if (!service.foreground(build(service, shown.first, shown.second))) return false
                visible = true
            } else {
                // swiped away (Android 14 allows it): it stays away, except to say that an alarm waits
                if (!trackerStatus.value.alarmWaiting && manager.activeNotifications.none { it.id == NOTIFICATION_ID }) {
                    current = shown
                    return false
                }
                manager.notify(NOTIFICATION_ID, build(service, shown.first, shown.second))
            }
            // a change of state is logged, not each new clock time in the same state (the title moves every minute)
            if (kind(shown) != kind(current)) Log.log("Notification: ${shown.first?.let { "$it | " } ?: ""}${shown.second}")
            current = shown
            return true
        }

        /**
         * The wording for each state; from then on the SDK keeps the notification current by itself from its status
         * (no internet, no GPS, refused, nothing sent, last sent), unless the app set its own text ([update]). Kept on
         * the phone. True when the notification shows it now.
         */
        fun setTexts(context: Context, value: NoticeTexts): Boolean = synchronized(lock) {
            texts = value
            textsLoaded = true
            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE).edit()
                .putString(NOTICE_TEXTS_KEY, keptJson.encodeToString(value)).apply()
            postAgain(context)
        }

        /** The app's own text goes; the state's wording shows again. */
        fun clearAppText(context: Context): Boolean = synchronized(lock) {
            text = null
            postAgain(context)
        }

        /**
         * Shows [title] and [body] in the tracking notification instead of the config's fixed text, until tracking
         * stops; the service uses them too when it builds its notification again. The whole text is shown, also on
         * the lock screen; a tap opens the app. True when shown; false when the tracking service is not running
         * (nothing is kept, so an update that crosses a stop never shows later), notifications are not allowed, or
         * the rider swiped the notification away (Android 14 allows it; it stays away, the text is kept for later).
         */
        fun update(context: Context, title: String?, body: String): Boolean = synchronized(lock) {
            if (running == null) return@synchronized false
            text = title to body
            postAgain(context)
        }

        /** The service runs in the foreground now. */
        internal fun isRunning(): Boolean = synchronized(lock) { running != null }

        /** Tracking stops: the app's text goes, and no update shows from now on (the service is about to end). */
        internal fun clearText() = synchronized(lock) {
            text = null
            current = null
            running = null
            visible = false
        }

        private fun build(context: Context, title: String?, body: String): Notification {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            val open = launch?.let {
                PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tracker_notification)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()
        }

        internal fun hasNotificationPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)

        internal fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService<NotificationManager>() ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Location tracking", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }
}

/**
 * Whether the tracking service starts as a foreground service: from Android 8 on, always. Not tied to the notification
 * permission: a plain service is stopped by Android soon after the screen goes off.
 */
internal fun startsInForeground(sdkInt: Int): Boolean = sdkInt >= Build.VERSION_CODES.O

/**
 * Whether Android lets the tracking service run: it needs location, and with none of the app's screens [visible] also
 * location all the time (Android 10 and up). Starting it anyway ends in a refusal once the service is up.
 */
internal fun canRunService(sdkInt: Int, visible: Boolean, granted: (String) -> Boolean): Boolean =
    canRequestPosition(granted) &&
        (visible || sdkInt < Build.VERSION_CODES.Q || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
