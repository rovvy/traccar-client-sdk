package org.traccar.traccar_client_sdk

import android.content.Context
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.traccar.client.Accuracy
import org.traccar.client.Config
import org.traccar.client.LocationConfig
import org.traccar.client.NotificationConfig
import org.traccar.client.requestPosition
import org.traccar.client.BatteryProfile
import org.traccar.client.sharedTracker
import org.traccar.client.startTracking
import org.traccar.client.trackerStatus
import org.traccar.client.updateTrackerNotification

class TraccarClientSdkPlugin :
    FlutterPlugin,
    MethodCallHandler {

    private lateinit var channel: MethodChannel
    private lateinit var statusChannel: EventChannel
    private var statusJob: Job? = null
    private lateinit var context: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "traccar_client_sdk")
        channel.setMethodCallHandler(this)
        // the tracker's status as it changes (TrackerStatus); the first event is the current status
        statusChannel = EventChannel(binding.binaryMessenger, "traccar_client_sdk/status")
        statusChannel.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                statusJob?.cancel()
                statusJob = scope.launch {
                    // a tracker kept from an earlier run starts writing its status; a failure here only means no
                    // tracker yet, and must not end the stream or crash the app
                    try { sharedTracker() } catch (e: CancellationException) { throw e } catch (e: Throwable) { }
                    trackerStatus.collect { s ->
                        events.success(
                            mapOf(
                                "enabled" to s.enabled,
                                "startedAt" to s.startedAt,
                                "paused" to s.paused,
                                "lastPositionTime" to s.lastPositionTime,
                                "lastLatitude" to s.lastLatitude,
                                "lastLongitude" to s.lastLongitude,
                                "lastFixTime" to s.lastFixTime,
                                "lastUploadTime" to s.lastUploadTime,
                                "lastUploadCode" to s.lastUploadCode,
                                "lastSentTime" to s.lastSentTime,
                                "waitingForNetwork" to s.waitingForNetwork,
                                "noAnswerSince" to s.noAnswerSince,
                                "pending" to s.pending,
                                "profile" to s.profile,
                                "testTaken" to s.testTaken,
                            ),
                        )
                    }
                }
            }

            override fun onCancel(arguments: Any?) {
                statusJob?.cancel()
                statusJob = null
            }
        })
    }

    override fun onMethodCall(call: MethodCall, result: Result) {
        when (call.method) {
            "init" -> scope.launchHandler(result) {
                sharedTracker(parseConfig(call.arguments as Map<*, *>))
                null
            }
            "setConfig" -> scope.launchHandler(result) {
                // the battery profile in use stays (Tracker.updateConfig keeps it)
                sharedTracker()!!.updateConfig(parseConfig(call.arguments as Map<*, *>))
                null
            }
            "start" -> scope.launchHandler(result) {
                val args = call.arguments as? Map<*, *>
                sharedTracker()!!.startTracking(context, (args?.get("testPositions") as? Number)?.toInt())
                null
            }
            "stop" -> scope.launchHandler(result) {
                sharedTracker()?.stop()
                null
            }
            "requestPosition" -> scope.launchHandler(result) {
                val args = call.arguments as? Map<*, *>
                sharedTracker()?.requestPosition(context, args?.get("alarm") as? String, (args?.get("alarmTime") as? Number)?.toLong()) ?: false
            }
            "raiseAlarm" -> scope.launchHandler(result) {
                val args = call.arguments as Map<*, *>
                sharedTracker()?.raiseAlarm(args["name"] as String, (args["time"] as Number).toLong()) != null
            }
            "raisedAlarm" -> scope.launchHandler(result) {
                val args = call.arguments as Map<*, *>
                sharedTracker()?.raisedAlarm((args["time"] as Number).toLong(), (args["waitSeconds"] as Number).toInt())?.let {
                    mapOf("sentAt" to it.sentAt, "hasPlace" to (it.place != null), "dropped" to it.dropped)
                }
            }
            "isTracking" -> scope.launchHandler(result) {
                sharedTracker()?.state?.value?.enabled ?: false
            }
            "getLogs" -> scope.launchHandler(result) {
                sharedTracker()?.getLogs()?.map {
                    mapOf("time" to it.time, "message" to it.message)
                } ?: emptyList<Map<String, Any>>()
            }
            "updateNotification" -> {
                val args = call.arguments as? Map<*, *>
                result.success(updateTrackerNotification(context, args?.get("title") as? String, args?.get("text") as? String ?: ""))
            }
            "setNoticeTexts" -> {
                val a = call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()
                val keys = listOf(
                    "okTitle", "okText", "waitingTitle", "waitingText", "noInternetTitle", "noInternetText",
                    "noInternetTextNone", "noGpsTitle", "noGpsText", "silentTitle", "silentText", "refusedTitle", "refusedText",
                )
                // a missing or empty text would show a blank line on the lock screen, and be kept: refuse the whole set
                val missing = keys.filter { (a[it] as? String).isNullOrBlank() }
                if (missing.isNotEmpty()) {
                    result.error("bad_texts", "missing: ${missing.joinToString()}", null)
                    return
                }
                fun s(key: String) = a[key] as String
                fun optional(key: String) = a[key] as? String ?: ""
                val texts = org.traccar.client.NoticeTexts(
                    okTitle = s("okTitle"), okText = s("okText"),
                    waitingTitle = s("waitingTitle"), waitingText = s("waitingText"),
                    noInternetTitle = s("noInternetTitle"), noInternetText = s("noInternetText"),
                    noInternetTextNone = s("noInternetTextNone"),
                    noGpsTitle = s("noGpsTitle"), noGpsText = s("noGpsText"),
                    silentTitle = s("silentTitle"), silentText = s("silentText"),
                    refusedTitle = s("refusedTitle"), refusedText = s("refusedText"),
                    blockedTitle = optional("blockedTitle"), blockedText = optional("blockedText"),
                    locationOffTitle = optional("locationOffTitle"), locationOffText = optional("locationOffText"),
                    alarmWaitingTitle = optional("alarmWaitingTitle"), alarmWaitingText = optional("alarmWaitingText"),
                    alarmSentTitle = optional("alarmSentTitle"), alarmSentText = optional("alarmSentText"),
                    alarmDroppedTitle = optional("alarmDroppedTitle"), alarmDroppedText = optional("alarmDroppedText"),
                    limitMinutes = (a["limitMinutes"] as? Number)?.toInt() ?: 10,
                    noAnswerSeconds = (a["noAnswerSeconds"] as? Number)?.toInt() ?: 30,
                )
                result.success(org.traccar.client.setTrackerNoticeTexts(context, texts))
            }
            "clearNotification" -> result.success(org.traccar.client.clearTrackerNotification(context))
            "setSchedule" -> {
                val a = call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()
                fun time(key: String) = (a[key] as? Number)?.toLong()
                fun words(key: String) = a[key] as? String ?: ""
                org.traccar.client.setTrackingSchedule(
                    context,
                    org.traccar.client.TrackingSchedule(time("startAt"), time("stopAt"), time("remindAt")),
                    noticeTitle = words("noticeTitle"), noticeText = words("noticeText"),
                    remindTitle = words("remindTitle"), remindText = words("remindText"),
                )
                result.success(true)
            }
            "canStartInBackground" -> result.success(org.traccar.client.canStartTrackingInBackground(context))
            "openExactAlarmSettings" -> {
                if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
                    result.success(false)
                    return
                }
                val intent = android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    android.net.Uri.parse("package:" + context.packageName),
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                result.success(runCatching { context.startActivity(intent) }.isSuccess)
            }
            "clearLogs" -> scope.launchHandler(result) {
                sharedTracker()?.clearLogs()
                null
            }
            "clearOtherDevice" -> scope.launchHandler(result) {
                val args = call.arguments as Map<*, *>
                sharedTracker()?.clearOtherDevice(args["deviceId"] as String) ?: false
            }
            else -> result.notImplemented()
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        statusChannel.setStreamHandler(null)
        scope.cancel()
    }

    private fun CoroutineScope.launchHandler(result: Result, block: suspend () -> Any?) {
        launch {
            try {
                result.success(block())
            } catch (e: Throwable) {
                result.error(e::class.simpleName ?: "error", e.message, null)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseConfig(args: Map<*, *>): Config {
        val location = args["location"] as Map<*, *>
        val notification = args["notification"] as Map<*, *>
        return Config(
            serverUrl = args["serverUrl"] as String,
            headers = args["headers"] as? Map<String, String> ?: emptyMap(),
            deviceId = args["deviceId"] as String,
            location = LocationConfig(
                accuracy = Accuracy.valueOf(location["accuracy"] as String),
                distanceMeters = (location["distanceMeters"] as Number).toInt(),
                intervalSeconds = (location["intervalSeconds"] as Number).toInt(),
                angleDegrees = (location["angleDegrees"] as Number).toInt(),
                stopDetection = location["stopDetection"] as Boolean,
                stopTimeoutSeconds = (location["stopTimeoutSeconds"] as Number).toInt(),
                stationaryRadiusMeters = (location["stationaryRadiusMeters"] as Number).toInt(),
                heartbeatIntervalSeconds = (location["heartbeatIntervalSeconds"] as Number).toInt(),
            ),
            wakeLock = args["wakeLock"] as Boolean,
            buffer = args["buffer"] as Boolean,
            preferPlatformProviders = args["preferPlatformProviders"] as Boolean,
            notification = NotificationConfig(text = notification["text"] as String),
            // fork options; missing (an older Dart side) means the SDK's defaults
            batchSize = (args["batchSize"] as? Number)?.toInt() ?: 1,
            promptBatteryOptimization = args["promptBatteryOptimization"] as? Boolean ?: true,
            batteryProfiles = (args["batteryProfiles"] as? List<*>)?.mapNotNull { p ->
                (p as? Map<*, *>)?.let {
                    BatteryProfile(
                        name = it["name"] as String,
                        enterPercent = (it["enterPercent"] as Number).toInt(),
                        leavePercent = (it["leavePercent"] as Number).toInt(),
                        intervalSeconds = (it["intervalSeconds"] as Number).toInt(),
                        heartbeatIntervalSeconds = (it["heartbeatIntervalSeconds"] as Number).toInt(),
                        withBatterySaver = it["withBatterySaver"] as? Boolean ?: false,
                    )
                }
            } ?: emptyList(),
        )
    }
}
