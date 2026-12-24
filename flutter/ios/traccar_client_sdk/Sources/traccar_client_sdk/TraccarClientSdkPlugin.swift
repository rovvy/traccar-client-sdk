import Flutter
import UIKit
import TraccarClientSDK

public class TraccarClientSdkPlugin: NSObject, FlutterPlugin, FlutterStreamHandler {
  private var statusWatch: StatusWatch?

  public static func register(with registrar: FlutterPluginRegistrar) {
    let channel = FlutterMethodChannel(name: "traccar_client_sdk", binaryMessenger: registrar.messenger())
    let instance = TraccarClientSdkPlugin()
    registrar.addMethodCallDelegate(instance, channel: channel)
    // the tracker's status as it changes (TrackerStatus); the first event is the current status
    FlutterEventChannel(name: "traccar_client_sdk/status", binaryMessenger: registrar.messenger())
      .setStreamHandler(instance)
  }

  public func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
    statusWatch?.close()
    // the status fills once the app's first call (init, isTracking) has made the tracker. Not made here as Android
    // does: Swift's try? only catches a CancellationException from a Kotlin suspend call; any other error ends the app
    statusWatch = StatusWatchKt.watchTrackerStatus { s in
      events([
        "enabled": s.enabled,
        "startedAt": s.startedAt as Any,
        "paused": s.paused,
        "lastPositionTime": s.lastPositionTime as Any,
        "lastLatitude": s.lastLatitude as Any,
        "lastLongitude": s.lastLongitude as Any,
        "lastFixTime": s.lastFixTime as Any,
        "lastUploadTime": s.lastUploadTime as Any,
        "lastUploadCode": s.lastUploadCode as Any,
        "lastSentTime": s.lastSentTime as Any,
        "waitingForNetwork": s.waitingForNetwork,
        "noAnswerSince": s.noAnswerSince as Any,
        "pending": s.pending as Any,
        "profile": s.profile as Any,
        "testTaken": s.testTaken as Any,
      ])
    }
    return nil
  }

  public func onCancel(withArguments arguments: Any?) -> FlutterError? {
    statusWatch?.close()
    statusWatch = nil
    return nil
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    switch call.method {
    case "init":
      let args = call.arguments as! [String: Any]
      let config = parseConfig(args)
      runHandler(result) {
        _ = try await TrackerKt.sharedTracker(config: config)
        return nil
      }
    case "setConfig":
      let args = call.arguments as! [String: Any]
      let config = parseConfig(args)
      runHandler(result) {
        guard let tracker = try await TrackerKt.sharedTracker() else {
          return FlutterError(code: "notInitialized", message: "Tracker not initialized", details: nil)
        }
        _ = try await tracker.updateConfig(newConfig: config)
        return nil
      }
    case "start":
      let args = call.arguments as? [String: Any]
      let testPositions = (args?["testPositions"] as? NSNumber).map { KotlinInt(value: $0.int32Value) }
      runHandler(result) {
        guard let tracker = try await TrackerKt.sharedTracker() else {
          return FlutterError(code: "notInitialized", message: "Tracker not initialized", details: nil)
        }
        // asks for location when it was never asked; refused: an error, as on Android, so the app says so
        guard try await IosTrackingKt.startTracking(tracker: tracker, testPositions: testPositions).boolValue else {
          return FlutterError(code: "permissionDenied", message: "Location permission denied", details: nil)
        }
        return nil
      }
    case "stop":
      runHandler(result) {
        try await TrackerKt.sharedTracker()?.stop()
        return nil
      }
    case "requestPosition":
      let args = call.arguments as? [String: Any]
      let alarm = args?["alarm"] as? String
      let alarmTime = (args?["alarmTime"] as? NSNumber).map { KotlinLong(value: $0.int64Value) }
      runHandler(result) {
        let uploaded = try await TrackerKt.sharedTracker()?.requestPosition(alarm: alarm, alarmTime: alarmTime)
        return uploaded?.boolValue ?? false
      }
    case "raiseAlarm":
      let args = call.arguments as! [String: Any]
      let name = args["name"] as! String
      let time = (args["time"] as! NSNumber).int64Value
      runHandler(result) {
        guard let tracker = try await TrackerKt.sharedTracker() else { return false }
        try await tracker.raiseAlarm(name: name, time: time)
        return true
      }
    case "raisedAlarm":
      let args = call.arguments as! [String: Any]
      let time = (args["time"] as! NSNumber).int64Value
      let waitSeconds = (args["waitSeconds"] as! NSNumber).int32Value
      runHandler(result) {
        guard let alarm = try await TrackerKt.sharedTracker()?.raisedAlarm(time: time, waitSeconds: waitSeconds) else { return nil }
        return ["sentAt": alarm.sentAt as Any, "hasPlace": alarm.withPlace, "dropped": alarm.dropped] as [String: Any]
      }
    case "isTracking":
      runHandler(result) {
        guard let tracker = try await TrackerKt.sharedTracker() else { return false }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        return (tracker.state.value as? State)?.isTracking(now: now) ?? false
      }
    case "getLogs":
      runHandler(result) {
        guard let tracker = try await TrackerKt.sharedTracker() else { return [] as [[String: Any]] }
        return try await tracker.getLogs().map { ["time": $0.time, "message": $0.message] as [String: Any] }
      }
    case "clearLogs":
      runHandler(result) {
        try await TrackerKt.sharedTracker()?.clearLogs()
        return nil
      }
    case "clearOtherDevice":
      let args = call.arguments as! [String: Any]
      let deviceId = args["deviceId"] as! String
      runHandler(result) {
        let cleared = try await TrackerKt.sharedTracker()?.clearOtherDevice(deviceId: deviceId)
        return cleared?.boolValue ?? false
      }
    case "setNoticeTexts":
      result(IosNoticesKt.setTrackerNoticeTexts(values: call.arguments as? [String: Any] ?? [:]))
    case "updateNotification", "clearNotification":
      // iOS shows no tracking notification
      result(false)
    case "setSchedule", "canStartInBackground", "openExactAlarmSettings":
      // iOS never lets an app start location tracking by itself: the app reminds the rider instead
      result(false)
    default:
      result(FlutterMethodNotImplemented)
    }
  }

  private func runHandler(_ result: @escaping FlutterResult, block: @escaping () async throws -> Any?) {
    Task {
      do {
        let value = try await block()
        result(value)
      } catch {
        result(FlutterError(code: String(describing: type(of: error)), message: error.localizedDescription, details: nil))
      }
    }
  }

  private func parseConfig(_ args: [String: Any]) -> Config {
    let location = args["location"] as! [String: Any]
    let notification = args["notification"] as! [String: Any]
    return Config(
      serverUrl: args["serverUrl"] as! String,
      deviceId: args["deviceId"] as! String,
      location: LocationConfig(
        accuracy: parseAccuracy(location["accuracy"] as! String),
        distanceMeters: Int32(location["distanceMeters"] as! Int),
        intervalSeconds: Int32(location["intervalSeconds"] as! Int),
        angleDegrees: Int32(location["angleDegrees"] as! Int),
        stopDetection: location["stopDetection"] as! Bool,
        stopTimeoutSeconds: Int32(location["stopTimeoutSeconds"] as! Int),
        stationaryRadiusMeters: Int32(location["stationaryRadiusMeters"] as! Int),
        heartbeatIntervalSeconds: Int32(location["heartbeatIntervalSeconds"] as! Int)
      ),
      wakeLock: args["wakeLock"] as! Bool,
      buffer: args["buffer"] as! Bool,
      preferPlatformProviders: args["preferPlatformProviders"] as! Bool,
      notification: NotificationConfig(text: notification["text"] as! String),
      headers: args["headers"] as? [String: String] ?? [:],
      // fork options; missing (an older Dart side) means the SDK's defaults.
      batchSize: Int32(args["batchSize"] as? Int ?? 1),
      promptBatteryOptimization: args["promptBatteryOptimization"] as? Bool ?? true,
      batteryProfiles: (args["batteryProfiles"] as? [[String: Any]] ?? []).map {
        BatteryProfile(
          name: $0["name"] as! String,
          enterPercent: Int32($0["enterPercent"] as! Int),
          leavePercent: Int32($0["leavePercent"] as! Int),
          intervalSeconds: Int32($0["intervalSeconds"] as! Int),
          heartbeatIntervalSeconds: Int32($0["heartbeatIntervalSeconds"] as! Int),
          withBatterySaver: $0["withBatterySaver"] as? Bool ?? false
        )
      },
      activeProfile: nil
    )
  }

  private func parseAccuracy(_ name: String) -> Accuracy {
    switch name {
    case "HIGHEST": return Accuracy.highest
    case "HIGH": return Accuracy.high
    case "LOW": return Accuracy.low
    default: return Accuracy.medium
    }
  }
}
