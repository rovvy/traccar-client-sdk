package org.traccar.client

import kotlinx.serialization.Serializable

/**
 * The tracking notification's wording for each state, from the app (its language). `{time}` is replaced by a clock
 * time (the last position sent; for no GPS the last fix, or the start). The SDK picks the state from its own status
 * ([noticeFor]), so the notification stays current while the app sleeps or is closed.
 */
@Serializable
data class NoticeTexts(
    /** A position was sent within [limitMinutes]: title with `{time}` (last sent). */
    val okTitle: String,
    val okText: String,
    /** Tracking on, no position sent yet. */
    val waitingTitle: String,
    val waitingText: String,
    /** Positions wait and the phone has no network, or sends got no answer for [noAnswerSeconds]. */
    val noInternetTitle: String,
    /** With `{time}` (last sent). */
    val noInternetText: String,
    /** Nothing sent yet. */
    val noInternetTextNone: String,
    /** Sending works but no location fix for over [limitMinutes]: title with `{time}` (last fix, or the start). */
    val noGpsTitle: String,
    val noGpsText: String,
    /** Nothing sent for over [limitMinutes]: title with `{time}` (last sent). */
    val silentTitle: String,
    val silentText: String,
    /** The server answered, but not 2xx, since the last position it took, which is over [limitMinutes] old. */
    val refusedTitle: String,
    val refusedText: String,
    /** The phone does not let tracking run, or ended the app: a notice of its own, a tap opens the app. Blank: none. */
    val blockedTitle: String = "",
    val blockedText: String = "",
    /** The phone's own Location switch is off, also when that is why the service may not run. Blank: not said. */
    val locationOffTitle: String = "",
    val locationOffText: String = "",
    /** An alarm (an SOS) is not sent yet, with tracking on or off. Blank: not said. */
    val alarmWaitingTitle: String = "",
    val alarmWaitingText: String = "",
    /** It was sent, title with `{time}`: a notice of its own that alerts, when the app is not on the screen. Blank: none. */
    val alarmSentTitle: String = "",
    val alarmSentText: String = "",
    /** It was given up without being sent: a notice as for a sent one. Blank: none. */
    val alarmDroppedTitle: String = "",
    val alarmDroppedText: String = "",
    val limitMinutes: Int = 10,
    val noAnswerSeconds: Int = 30,
)

/** The texts of [NoticeTexts] an app may not leave out: a missing one would show a blank line on the lock screen. */
private val NEEDED_TEXTS = listOf(
    "okTitle", "okText", "waitingTitle", "waitingText", "noInternetTitle", "noInternetText", "noInternetTextNone",
    "noGpsTitle", "noGpsText", "silentTitle", "silentText", "refusedTitle", "refusedText",
)

/** The needed texts that [values] (an app's texts by their name in [NoticeTexts]) lacks; with any, it is no use. */
fun missingNoticeTexts(values: Map<*, *>): List<String> = NEEDED_TEXTS.filter { (values[it] as? String).isNullOrBlank() }

/** [NoticeTexts] from an app's [values] by name, for the Flutter plugin. */
fun noticeTextsOf(values: Map<*, *>): NoticeTexts {
    fun text(key: String) = values[key] as? String ?: ""
    fun number(key: String) = (values[key] as? Number)?.toInt()
    return NoticeTexts(
        okTitle = text("okTitle"), okText = text("okText"),
        waitingTitle = text("waitingTitle"), waitingText = text("waitingText"),
        noInternetTitle = text("noInternetTitle"), noInternetText = text("noInternetText"),
        noInternetTextNone = text("noInternetTextNone"),
        noGpsTitle = text("noGpsTitle"), noGpsText = text("noGpsText"),
        silentTitle = text("silentTitle"), silentText = text("silentText"),
        refusedTitle = text("refusedTitle"), refusedText = text("refusedText"),
        blockedTitle = text("blockedTitle"), blockedText = text("blockedText"),
        locationOffTitle = text("locationOffTitle"), locationOffText = text("locationOffText"),
        alarmWaitingTitle = text("alarmWaitingTitle"), alarmWaitingText = text("alarmWaitingText"),
        alarmSentTitle = text("alarmSentTitle"), alarmSentText = text("alarmSentText"),
        alarmDroppedTitle = text("alarmDroppedTitle"), alarmDroppedText = text("alarmDroppedText"),
        limitMinutes = number("limitMinutes") ?: 10,
        noAnswerSeconds = number("noAnswerSeconds") ?: 30,
    )
}

/** What to say of an alarm that was sent or given up. */
internal fun NoticeTexts.ended(alarm: RaisedAlarm, clock: (Long) -> String): Pair<String, String> =
    alarm.sentAt?.let { alarmSentTitle.withTime(clock(it)) to alarmSentText } ?: (alarmDroppedTitle to alarmDroppedText)

/** What to say when the phone does not let tracking run, [locationOff] or not. */
internal fun NoticeTexts.blocked(locationOff: Boolean): Pair<String, String> =
    if (locationOff && locationOffText.isNotBlank()) locationOffTitle to locationOffText else blockedTitle to blockedText

/**
 * The notification's title and text for [status] at [now], or null when tracking is off and there is no alarm. The order
 * is the order of what the rider should know first: an alarm not sent yet, Location switched off, no internet
 * (positions wait), no GPS, refused, nothing sent, all well.
 */
fun noticeFor(status: TrackerStatus, texts: NoticeTexts, now: Long, clock: (Long) -> String): Pair<String, String>? {
    if (status.alarmWaiting && texts.alarmWaitingText.isNotBlank()) return texts.alarmWaitingTitle to texts.alarmWaitingText
    fun at(template: String, time: Long) = template.withTime(clock(time))
    if (!status.enabled) {
        return status.alarmSentAt?.takeIf { texts.alarmSentText.isNotBlank() }?.let { at(texts.alarmSentTitle, it) to texts.alarmSentText }
    }
    if (status.locationOff && texts.locationOffText.isNotBlank()) return texts.locationOffTitle to texts.locationOffText
    val limit = texts.limitMinutes * 60_000L
    // what happened before the latest start belongs to the run before (the status is one per process)
    val started = status.startedAt ?: 0L
    val sent = status.lastSentTime?.takeIf { it >= started }
    val recent = sent != null && now - sent <= limit

    val noAnswer = status.noAnswerSince?.let { now - it >= texts.noAnswerSeconds * 1_000L } == true
    if ((status.pending ?: 0) > 0 && (status.waitingForNetwork || noAnswer)) {
        return texts.noInternetTitle to (sent?.let { at(texts.noInternetText, it) } ?: texts.noInternetTextNone)
    }
    if (recent) {
        // a heartbeat goes without a place too, so something sent says nothing about GPS
        val fix = status.lastFixTime
        val withFix = fix ?: status.startedAt
        return when {
            withFix != null && now - withFix > limit -> at(texts.noGpsTitle, withFix) to texts.noGpsText
            fix == null -> texts.waitingTitle to texts.waitingText
            else -> at(texts.okTitle, sent!!) to texts.okText
        }
    }
    // nothing taken for over the limit since the last one, or since the start: refused when the server answered
    // otherwise since then, else nothing sent; a fresh start waits for its first one
    val since = sent ?: status.startedAt?.takeIf { now - it > limit } ?: return texts.waitingTitle to texts.waitingText
    val code = status.lastUploadCode
    val refused = code != null && code != 0 && code !in 200..299 && (status.lastUploadTime ?: 0) > since
    return if (refused) texts.refusedTitle to texts.refusedText else at(texts.silentTitle, since) to texts.silentText
}

/** A text of [NoticeTexts] with its `{time}` filled in. */
internal fun String.withTime(time: String): String = replace("{time}", time)
