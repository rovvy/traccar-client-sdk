package org.traccar.client

import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.plus
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterNoStyle
import platform.Foundation.NSDateFormatterShortStyle
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSUserDefaults
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNTimeIntervalNotificationTrigger
import platform.UserNotifications.UNUserNotificationCenter
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

private const val TEXTS_KEY = "org.traccar.client.notice-texts"

/** Kept on the phone: iOS may start the app again without its screens. */
private val noticeTexts = MutableStateFlow<NoticeTexts?>(readKept(NSUserDefaults.standardUserDefaults.stringForKey(TEXTS_KEY)))

/**
 * The words of the notices, by their name in [NoticeTexts]. An iPhone has no tracking notification: of the texts it
 * shows those for an alarm, and those for tracking that has stopped. False: a needed one is missing, nothing kept.
 */
fun setTrackerNoticeTexts(values: Map<String, Any>): Boolean {
    val texts = noticeTextsOf(values) ?: run {
        Log.log("Notice texts missing: ${missingNoticeTexts(values).joinToString()}")
        return false
    }
    NSUserDefaults.standardUserDefaults.setObject(keptJson.encodeToString(texts), TEXTS_KEY)
    noticeTexts.value = texts
    return true
}

/**
 * The notices of an iPhone, shown only when the app is not on the screen and the person allowed notifications (the app
 * asks for that):
 * - an alarm waits to be sent, was sent, or was given up; gone once the app is on the screen, which says it itself;
 * - tracking has stopped ([keepAhead]); gone once it runs again.
 */
internal class IosNotices(
    scope: ComponentCoroutineScope,
    state: StateFlow<State>,
    locationSource: IosLocationSource,
) : AlarmListener {

    private val center = UNUserNotificationCenter.currentNotificationCenter()

    init {
        val mainScope = scope + Dispatchers.Main
        mainScope.observeLatest(combine(state, trackerStatus, noticeTexts, ::stoppedNotice), inactive = null) { words ->
            if (words == null) clear(STOPPED_ID) else keepAhead(signs = locationSource.updates) {
                center.removeDeliveredNotificationsWithIdentifiers(listOf(STOPPED_ID))
                show(STOPPED_ID, words, after = STOPPED_NOTICE_AFTER)
            }
        }
        val alarm = combine(appInFront(), state, noticeTexts) { front, current, texts ->
            front to texts?.takeIf { current.alarmWaiting }?.let { it.alarmWaitingTitle to it.alarmWaitingText }
        }
        // the tracker ends: the notice stays for the next one
        mainScope.observeLatest(alarm, inactive = false to null) { (front, waiting) ->
            // ended with the app away: its notice has taken this one's place
            if (front) clear(ALARM_ID) else waiting?.let { show(ALARM_ID, it, sound = false) }
        }
    }

    // not in the tracker's scope: a new config may end that one now, and the person hears of the alarm all the same
    override fun ended(alarm: RaisedAlarm) = dispatch_async(dispatch_get_main_queue()) {
        if (!isInFront()) noticeTexts.value?.let { show(ALARM_ID, it.ended(alarm, ::clockTime)) }
    }

    /** Shows [words] in place of what [id] showed or was to show, at once or [after] that time. No text: only clears that. */
    private fun show(id: String, words: Pair<String, String>, after: Duration? = null, sound: Boolean = true) {
        val (title, text) = words
        if (text.isBlank()) return clear(id)
        val content = UNMutableNotificationContent().apply {
            setTitle(title)
            setBody(text)
            if (sound) setSound(UNNotificationSound.defaultSound)
        }
        val trigger = after?.let { UNTimeIntervalNotificationTrigger.triggerWithTimeInterval(it.toDouble(DurationUnit.SECONDS), repeats = false) }
        center.addNotificationRequest(UNNotificationRequest.requestWithIdentifier(id, content, trigger)) { error ->
            // refused notifications are no error: iOS keeps quiet
            if (error != null) Log.log("Notice not shown: ${error.localizedDescription}")
        }
    }

    private fun clear(id: String) {
        center.removePendingNotificationRequestsWithIdentifiers(listOf(id))
        center.removeDeliveredNotificationsWithIdentifiers(listOf(id))
    }

    private companion object {
        const val STOPPED_ID = "org.traccar.client.stopped"
        const val ALARM_ID = "org.traccar.client.alarm"
    }
}

/** On the main thread. */
private fun isInFront(): Boolean =
    UIApplication.sharedApplication.applicationState != UIApplicationState.UIApplicationStateBackground

/** Whether the app is on the screen, now and at each change; collected on the main thread. */
private fun appInFront(): Flow<Boolean> = callbackFlow {
    val center = NSNotificationCenter.defaultCenter
    val observers = listOf(UIApplicationWillEnterForegroundNotification to true, UIApplicationDidEnterBackgroundNotification to false)
        .map { (name, front) -> center.addObserverForName(name, `object` = null, queue = NSOperationQueue.mainQueue) { trySend(front) } }
    trySend(isInFront())
    awaitClose { observers.forEach(center::removeObserver) }
}

private fun clockTime(time: Long): String = NSDateFormatter().apply {
    dateStyle = NSDateFormatterNoStyle
    timeStyle = NSDateFormatterShortStyle
}.stringFromDate(NSDate.dateWithTimeIntervalSince1970(time / 1000.0))
