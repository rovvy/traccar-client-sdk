package org.traccar.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The notification's state from the tracker's status alone, so it stays right while the app sleeps. */
class TrackerNoticeTest {

    private val texts = NoticeTexts(
        okTitle = "Tracking on · last sent {time}", okText = "On the map.",
        waitingTitle = "Waiting for the first position", waitingText = "On the map.",
        noInternetTitle = "No internet", noInternetText = "Last one sent at {time}.", noInternetTextNone = "Sent later.",
        noGpsTitle = "No GPS since {time}", noGpsText = "Keep riding.",
        silentTitle = "Nothing sent since {time}", silentText = "Fix settings.",
        refusedTitle = "Not taken", refusedText = "See details.",
    )
    private val min = 60_000L
    private val now = 100 * min
    private fun clock(t: Long) = "m${t / min}"
    private fun on(s: TrackerStatus) = noticeFor(s, texts, now, ::clock)
    private val sending = TrackerStatus(enabled = true, lastSentTime = now - 2 * min, lastFixTime = now - min, pending = 0)

    /** Tracking off: nothing (the config's text). On and sent recently: the time of the last one sent. */
    @Test
    fun offAndOk() {
        assertNull(on(sending.copy(enabled = false)))
        assertEquals("Tracking on · last sent m98" to "On the map.", on(sending))
        assertEquals("Waiting for the first position" to "On the map.", on(TrackerStatus(enabled = true)))
    }

    /** An alarm not sent yet comes first, also with tracking off; without words for it the notification says the rest. */
    @Test
    fun anAlarmWaits() {
        val waiting = sending.copy(alarmWaiting = true, waitingForNetwork = true, pending = 2)
        val withWords = texts.copy(alarmWaitingTitle = "SOS not sent yet", alarmWaitingText = "The phone keeps trying.")
        assertEquals("SOS not sent yet" to "The phone keeps trying.", noticeFor(waiting, withWords, now, ::clock))
        assertEquals("SOS not sent yet", noticeFor(TrackerStatus(alarmWaiting = true), withWords, now, ::clock)!!.first)
        assertEquals("No internet", on(waiting)!!.first)
        assertNull(on(TrackerStatus(alarmWaiting = true)))
    }

    /** Tracking off, an alarm sent, its place still looked for: when it was sent. With tracking on the rest is said. */
    @Test
    fun anAlarmWasSent() {
        val withWords = texts.copy(alarmSentTitle = "SOS sent at {time}", alarmSentText = "Stay where you are.")
        val sent = TrackerStatus(alarmSentAt = now - min)
        assertEquals("SOS sent at m99" to "Stay where you are.", noticeFor(sent, withWords, now, ::clock))
        assertNull(on(sent))
        assertEquals("Tracking on · last sent m98", noticeFor(sending.copy(alarmSentAt = now - min), withWords, now, ::clock)!!.first)
    }

    /** Waiting for the network with positions queued: no internet at once, with the last one sent. */
    @Test
    fun noInternet() {
        assertEquals("No internet" to "Last one sent at m98.", on(sending.copy(waitingForNetwork = true, pending = 2)))
        assertEquals("No internet" to "Sent later.", on(TrackerStatus(enabled = true, waitingForNetwork = true, pending = 1)))
        // nothing waits: nothing is late
        assertEquals("Tracking on · last sent m98", on(sending.copy(waitingForNetwork = true, pending = 0))!!.first)
    }

    /** Sends with no answer count after 30 s, not before (the SDK tries again in 5 s). */
    @Test
    fun noAnswer() {
        assertEquals("No internet", on(sending.copy(noAnswerSince = now - 31_000, pending = 1))!!.first)
        assertEquals("Tracking on · last sent m98", on(sending.copy(noAnswerSince = now - 5_000, pending = 1))!!.first)
    }

    /** Sending works but the last fix is over 10 minutes old: no GPS since that fix. */
    @Test
    fun noGps() {
        assertEquals("No GPS since m85" to "Keep riding.", on(sending.copy(lastFixTime = now - 15 * min)))
        assertEquals("Tracking on · last sent m98", on(sending.copy(lastFixTime = now - 8 * min))!!.first)
    }

    /** No fix since the start, though heartbeats are sent: it waits for the first position, then says no GPS since the start. */
    @Test
    fun noGpsFromTheStart() {
        val noFix = sending.copy(lastFixTime = null, startedAt = now - 9 * min)
        assertEquals("Waiting for the first position", on(noFix)!!.first)
        assertEquals("No GPS since m89" to "Keep riding.", on(noFix.copy(startedAt = now - 11 * min)))
    }

    /** The phone's Location switch is off: said before anything but an alarm, and as the reason why the service may not run. */
    @Test
    fun locationSwitchedOff() {
        val withWords = texts.copy(
            locationOffTitle = "Location is off", locationOffText = "Turn it on.",
            blockedTitle = "Tracking has stopped", blockedText = "Open the app.",
            alarmWaitingTitle = "SOS not sent yet", alarmWaitingText = "The phone keeps trying.",
        )
        val off = sending.copy(locationOff = true, waitingForNetwork = true, pending = 2)
        assertEquals("Location is off" to "Turn it on.", noticeFor(off, withWords, now, ::clock))
        assertEquals("SOS not sent yet", noticeFor(off.copy(alarmWaiting = true), withWords, now, ::clock)!!.first)
        assertEquals("No internet", on(off)!!.first, "no words for it")
        assertNull(noticeFor(off.copy(enabled = false), withWords, now, ::clock))
        assertEquals("Location is off" to "Turn it on.", withWords.blocked(locationOff = true))
        assertEquals("Tracking has stopped" to "Open the app.", withWords.blocked(locationOff = false))
        assertEquals("Tracking has stopped", withWords.copy(locationOffText = "").blocked(locationOff = true).first)
    }

    /** Nothing taken for over 10 minutes: refused when the server answered otherwise since, else nothing sent. */
    @Test
    fun silentAndRefused() {
        val old = sending.copy(lastSentTime = now - 20 * min)
        assertEquals("Nothing sent since m80" to "Fix settings.", on(old))
        assertEquals("Not taken" to "See details.", on(old.copy(lastUploadCode = 403, lastUploadTime = now - min)))
        assertEquals("Nothing sent since m80", on(old.copy(lastUploadCode = 0, lastUploadTime = now - min))!!.first)
    }

    /** A new start does not take the run before's uploads: it waits, then counts nothing sent from the start. */
    @Test
    fun aNewStart() {
        val restarted = TrackerStatus(enabled = true, startedAt = now - 3 * min, lastSentTime = now - 90 * min,
            lastUploadCode = 503, lastUploadTime = now - 90 * min, pending = 0)
        assertEquals("Waiting for the first position", on(restarted)!!.first)
        val long = restarted.copy(startedAt = now - 12 * min)
        assertEquals("Nothing sent since m88", on(long)!!.first, "counted from the start")
        assertEquals("Not taken", on(long.copy(lastUploadCode = 403, lastUploadTime = now - min))!!.first)
        assertEquals("Tracking on · last sent m99", on(long.copy(lastSentTime = now - min, lastFixTime = now - min))!!.first)
    }

    /** The app's texts by name: each lands in its own field, a needed one that lacks or is blank is named, a pair may be left out. */
    @Test
    fun textsByName() {
        val names = listOf(
            "okTitle", "okText", "waitingTitle", "waitingText", "noInternetTitle", "noInternetText", "noInternetTextNone",
            "noGpsTitle", "noGpsText", "silentTitle", "silentText", "refusedTitle", "refusedText",
        )
        val values = names.associateWith { "the $it" }
        assertEquals(emptyList(), missingNoticeTexts(values))
        val lacking = values - "noGpsText" + ("refusedText" to " ")
        assertEquals(listOf("noGpsText", "refusedText"), missingNoticeTexts(lacking))
        assertNull(noticeTextsOf(lacking))
        // an unknown name and a value of the wrong kind count as left out
        val given = noticeTextsOf(values + mapOf("alarmSentTitle" to "SOS sent at {time}", "limitMinutes" to 7L, "noAnswerSeconds" to "soon", "other" to 1))!!
        assertEquals("the noInternetTextNone" to "the silentTitle", given.noInternetTextNone to given.silentTitle)
        assertEquals("" to "SOS sent at {time}", given.blockedText to given.alarmSentTitle)
        assertEquals(7 to 30, given.limitMinutes to given.noAnswerSeconds)
    }

    /** What became of an alarm: sent, with the time, or given up. */
    @Test
    fun howAnAlarmEnded() {
        val withWords = texts.copy(alarmSentTitle = "SOS sent at {time}", alarmSentText = "Stay.", alarmDroppedTitle = "SOS not sent", alarmDroppedText = "Press again.")
        val alarm = RaisedAlarm("sos", time = now, deviceId = "a", done = true)
        assertEquals("SOS sent at m99" to "Stay.", withWords.ended(alarm.copy(sentAt = now - min), ::clock))
        assertEquals("SOS not sent" to "Press again.", withWords.ended(alarm, ::clock))
    }
}
