import 'package:flutter/services.dart';

/// Location-accuracy preset. Maps to the SDK's `Accuracy` enum.
enum Accuracy { highest, high, medium, low }

/// Tuning parameters for the location pipeline.
class LocationConfig {
  const LocationConfig({
    this.accuracy = Accuracy.medium,
    this.distanceMeters = 75,
    this.intervalSeconds = 300,
    this.angleDegrees = 0,
    this.stopDetection = true,
    this.stopTimeoutSeconds = 60,
    this.stationaryRadiusMeters = 100,
    this.heartbeatIntervalSeconds = 0,
  });

  final Accuracy accuracy;
  final int distanceMeters;
  final int intervalSeconds;
  final int angleDegrees;
  final bool stopDetection;
  final int stopTimeoutSeconds;
  final int stationaryRadiusMeters;
  final int heartbeatIntervalSeconds;

  Map<String, Object?> _toMap() => {
        'accuracy': accuracy.name.toUpperCase(),
        'distanceMeters': distanceMeters,
        'intervalSeconds': intervalSeconds,
        'angleDegrees': angleDegrees,
        'stopDetection': stopDetection,
        'stopTimeoutSeconds': stopTimeoutSeconds,
        'stationaryRadiusMeters': stationaryRadiusMeters,
        'heartbeatIntervalSeconds': heartbeatIntervalSeconds,
      };
}

/// Foreground-service notification settings (Android only).
class NotificationConfig {
  const NotificationConfig({this.text = 'Location tracking'});

  final String text;

  Map<String, Object?> _toMap() => {'text': text};
}

/// A battery profile: fewer location fixes while the battery is low.
/// The SDK picks one by itself from the battery level, charging and battery
/// saver, and runs with its interval and heartbeat. The lowest [enterPercent]
/// that applies wins; charging means none at once; at least 10 minutes pass
/// between two switches.
class BatteryProfile {
  const BatteryProfile({
    required this.name,
    required this.enterPercent,
    required this.leavePercent,
    required this.intervalSeconds,
    required this.heartbeatIntervalSeconds,
    this.withBatterySaver = false,
  });

  /// Shown in [TrackerStatus.profile].
  final String name;

  /// On at this battery level or lower, when not charging.
  final int enterPercent;

  /// Off again once the level is this or higher.
  final int leavePercent;
  final int intervalSeconds;
  final int heartbeatIntervalSeconds;

  /// On as well while battery saver is on (and not charging), at any level.
  final bool withBatterySaver;

  Map<String, Object?> _toMap() => {
        'name': name,
        'enterPercent': enterPercent,
        'leavePercent': leavePercent,
        'intervalSeconds': intervalSeconds,
        'heartbeatIntervalSeconds': heartbeatIntervalSeconds,
        'withBatterySaver': withBatterySaver,
      };
}

/// Tracker configuration. Pass to [TraccarClientSdk.setConfig] to install or
/// update.
class Config {
  const Config({
    required this.serverUrl,
    this.headers = const {},
    required this.deviceId,
    this.location = const LocationConfig(),
    this.wakeLock = false,
    this.buffer = true,
    this.preferPlatformProviders = false,
    this.notification = const NotificationConfig(),
    this.batchSize = 1,
    this.promptBatteryOptimization = true,
    this.batteryProfiles = const [],
  });

  final String serverUrl;

  /// Additional HTTP headers, including Authorization. Persisted with the config.
  final Map<String, String> headers;

  final String deviceId;
  final LocationConfig location;

  /// Hold a wakelock while tracking (Android only).
  final bool wakeLock;

  /// When true, persist positions to a local queue and retry on network
  /// failure. When false, attempt a direct upload for each position and
  /// drop it on failure (real-time only).
  final bool buffer;

  /// When true, the Android SDK uses the platform `LocationManager` directly
  /// even when Google Play Services is available. Default `false` picks the
  /// Fused Location Provider when Play Services is present. Ignored on iOS.
  final bool preferPlatformProviders;

  final NotificationConfig notification;

  /// Positions sent in one request when several wait in the buffer.
  /// 1 sends each as form fields (OsmAnd); more sends a JSON request with
  /// up to this many (Traccar Client JSON format), which the server must take.
  final int batchSize;

  /// Android: on the first start, open the battery optimization list when the
  /// app is not exempt. False when the app asks for it itself.
  final bool promptBatteryOptimization;

  /// Fewer fixes while the battery is low; empty: off.
  final List<BatteryProfile> batteryProfiles;

  Map<String, Object?> _toMap() => {
        'serverUrl': serverUrl,
        'headers': headers,
        'deviceId': deviceId,
        'location': location._toMap(),
        'wakeLock': wakeLock,
        'buffer': buffer,
        'preferPlatformProviders': preferPlatformProviders,
        'notification': notification._toMap(),
        'batchSize': batchSize,
        'promptBatteryOptimization': promptBatteryOptimization,
        'batteryProfiles': [for (final p in batteryProfiles) p._toMap()],
      };
}

/// A single diagnostic log entry.
class LogEntry {
  const LogEntry({required this.time, required this.message});

  /// Epoch milliseconds at which the entry was recorded.
  final int time;
  final String message;
}

/// How an alarm stands ([TraccarClientSdk.raisedAlarm]).
class RaisedAlarm {
  const RaisedAlarm({this.sentAt, this.hasPlace = false, this.dropped = false});

  factory RaisedAlarm._fromMap(Map<Object?, Object?> m) => RaisedAlarm(
        sentAt: switch (m['sentAt']) {
          final num at => DateTime.fromMillisecondsSinceEpoch(at.toInt()),
          _ => null,
        },
        hasPlace: m['hasPlace'] as bool? ?? false,
        dropped: m['dropped'] as bool? ?? false,
      );

  /// When the server took it; null: not yet, or never ([dropped]).
  final DateTime? sentAt;

  /// A place goes, or went, with it. One found after it went counts once the server has that too.
  final bool hasPlace;

  /// Given up: not sent within a day, or refused by the server for 2 hours.
  final bool dropped;
}

/// What the tracker is doing. Times are epoch milliseconds.
class TrackerStatus {
  const TrackerStatus({
    required this.enabled,
    this.startedAt,
    required this.paused,
    this.lastPositionTime,
    this.lastLatitude,
    this.lastLongitude,
    this.lastFixTime,
    this.lastUploadTime,
    this.lastUploadCode,
    this.lastSentTime,
    this.waitingForNetwork,
    this.noAnswerSince,
    this.pending,
    this.profile,
    this.testTaken,
  });

  factory TrackerStatus.fromMap(Map<Object?, Object?> m) => TrackerStatus(
        enabled: m['enabled'] as bool? ?? false,
        startedAt: (m['startedAt'] as num?)?.toInt(),
        paused: m['paused'] as bool? ?? false,
        lastPositionTime: (m['lastPositionTime'] as num?)?.toInt(),
        lastLatitude: (m['lastLatitude'] as num?)?.toDouble(),
        lastLongitude: (m['lastLongitude'] as num?)?.toDouble(),
        lastFixTime: (m['lastFixTime'] as num?)?.toInt(),
        lastUploadTime: (m['lastUploadTime'] as num?)?.toInt(),
        lastUploadCode: (m['lastUploadCode'] as num?)?.toInt(),
        lastSentTime: (m['lastSentTime'] as num?)?.toInt(),
        waitingForNetwork: m['waitingForNetwork'] as bool?,
        noAnswerSince: (m['noAnswerSince'] as num?)?.toInt(),
        pending: (m['pending'] as num?)?.toInt(),
        profile: m['profile'] as String?,
        testTaken: (m['testTaken'] as num?)?.toInt(),
      );

  /// Tracking is on.
  final bool enabled;

  /// When tracking was last switched on, or when this process of the app began
  /// with it on. null when the SDK does not say (an older build).
  final int? startedAt;

  /// Stop detection paused the location updates (the phone stands still).
  final bool paused;

  /// The newest position the tracker kept (a fix that passed the filter, or a heartbeat).
  final int? lastPositionTime;
  final double? lastLatitude;
  final double? lastLongitude;

  /// The time of the newest location fix (the fix's own time): any fix, kept
  /// or dropped by the filter, or a heartbeat that carried one. A heartbeat
  /// without a fix, or with an older cached location, does not move it, so an
  /// old time here means no GPS. Moves in steps of at least 30 s; null until
  /// the first fix after a start.
  final int? lastFixTime;

  /// The newest upload attempt and its HTTP status; 0 when there was no answer.
  final int? lastUploadTime;
  final int? lastUploadCode;

  /// The newest upload the server took (2xx).
  final int? lastSentTime;

  /// Positions wait to be sent and the phone has no network. null when the
  /// SDK does not say (an older build).
  final bool? waitingForNetwork;

  /// The first of the uploads that got no answer (no network, timeout) since
  /// the last answer of any code; null once a server answered.
  final int? noAnswerSince;

  /// Positions kept on the phone that the server has not taken yet; null
  /// until the SDK counted its queue.
  final int? pending;

  /// The battery profile in use ([BatteryProfile.name]); null: none, the
  /// config's own interval.
  final String? profile;

  /// The newest start was a test ([TraccarClientSdk.start]): how many
  /// positions with a place the server took in it. It stays once the test is
  /// over, also after the app was closed. null: that start was for good.
  final int? testTaken;
}

/// Entry point for the Traccar Client SDK Flutter plugin.
class TraccarClientSdk {
  static const MethodChannel _channel = MethodChannel('traccar_client_sdk');
  static const EventChannel _statusChannel = EventChannel('traccar_client_sdk/status');

  /// The tracker's status as it changes, the current one first.
  Stream<TrackerStatus> get status => _statusChannel
      .receiveBroadcastStream()
      .map((e) => TrackerStatus.fromMap(e as Map<Object?, Object?>));

  /// Initializes the SDK with [config] if it isn't already initialized.
  /// Idempotent — subsequent calls return the existing tracker without
  /// touching its config. Call once at app startup to seed defaults; use
  /// [setConfig] to change settings on a running tracker.
  Future<void> init(Config config) =>
      _channel.invokeMethod<void>('init', config._toMap());

  /// Replaces the running tracker's configuration with [config]. Requires
  /// that [init] (or a prior session) has installed a tracker. Throws a
  /// [PlatformException] otherwise.
  Future<void> setConfig(Config config) =>
      _channel.invokeMethod<void>('setConfig', config._toMap());

  /// Starts background location tracking. Requires that the SDK has been
  /// initialized (via [init] in this session, or via persisted config from
  /// a previous one). Throws a [PlatformException] if required permissions
  /// were denied or no config has ever been provided.
  ///
  /// With [testPositions] (our fork) it is a test, which stops by
  /// itself, also with the app closed: once the server took that many positions
  /// with a place, and at the first fix or heartbeat after 30 minutes.
  /// [TrackerStatus.testTaken] tells how it went. Tracking for good that runs
  /// goes on; a start without [testPositions] turns a test that runs into it.
  ///
  /// iOS asks for location "While using the app", which is enough to start.
  /// With "Always", which the app asks for itself afterwards, iOS also starts
  /// an app again that it ended.
  Future<void> start({int? testPositions}) =>
      _channel.invokeMethod<void>('start', {'testPositions': testPositions});

  /// Stops tracking.
  Future<void> stop() => _channel.invokeMethod<void>('stop');

  /// Requests a single position fix and uploads it to the server. Returns
  /// whether the upload succeeded. Works independently of [start] / [stop].
  /// Requires that [setConfig] has been called.
  ///
  /// Never asks for a permission. On Android it throws a [PlatformException]
  /// when no location is allowed; on iOS that is a missing fix, `false`.
  ///
  /// Pass [alarm] (e.g. `"sos"`) to tag the upload with the Traccar `alarm`
  /// protocol field. The one-off path does not buffer: a failed upload is
  /// not retried and the alarm is lost ([raiseAlarm] keeps it).
  ///
  /// [alarmTime] is when the alarm was raised (now when left out). With no
  /// fresh fix the phone's last known location goes with that time, so two
  /// alarms never share one; when that location is over 15 minutes old nothing
  /// is sent and the result is `false`.
  Future<bool> requestPosition({String? alarm, DateTime? alarmTime}) async {
    final result = await _channel.invokeMethod<bool>(
      'requestPosition',
      {'alarm': alarm, 'alarmTime': alarmTime?.millisecondsSinceEpoch},
    );
    return result ?? false;
  }

  /// Our fork: raises the alarm [name] (e.g. `"sos"`). The phone
  /// keeps it and sends it until the server takes it, also with the app closed,
  /// tracking off or location not allowed (it then goes without a place, which
  /// follows if one is found within 15 minutes). [time] says when it was raised
  /// and which alarm it is: the same time again raises nothing new. A new one
  /// takes the place of the one before. [raisedAlarm] tells how it stands.
  ///
  /// iOS: while it waits, the location updates keep the app running, also with
  /// the screen off and tracking off, if location is allowed. An app that was
  /// closed goes on with it once it is opened again; one that iOS ended also
  /// once the phone moves, with location "Always".
  ///
  /// False: nothing was raised, as there is no tracker ([init]).
  Future<bool> raiseAlarm(String name, {required DateTime time}) async {
    try {
      return await _channel.invokeMethod<bool>('raiseAlarm', {'name': name, 'time': time.millisecondsSinceEpoch}) ?? false;
    } on MissingPluginException {
      return false;
    }
  }

  /// How the alarm raised at [time] ([raiseAlarm]) stands. Answers once it is
  /// sent or given up, and after [wait] at the latest. Null: the phone does not
  /// keep it, as it was never raised here or another one took its place.
  Future<RaisedAlarm?> raisedAlarm({required DateTime time, required Duration wait}) async {
    try {
      final alarm = await _channel.invokeMethod<Map<Object?, Object?>>('raisedAlarm', {
        'time': time.millisecondsSinceEpoch,
        'waitSeconds': wait.inSeconds,
      });
      return alarm == null ? null : RaisedAlarm._fromMap(alarm);
    } on MissingPluginException {
      return null;
    }
  }

  /// Android: shows [title] and [text] in the tracking notification while
  /// tracking runs (the whole text, also on the lock screen; a tap opens the
  /// app). After a stop the config's notification text is used again. Returns
  /// false when tracking is not running or notifications are not allowed, and
  /// always on iOS, which has no tracking notification.
  Future<bool> updateNotification({String? title, required String text}) async {
    final result = await _channel.invokeMethod<bool>(
      'updateNotification',
      {'title': title, 'text': text},
    );
    return result ?? false;
  }

  /// The tracking notification's wording per state (our fork). From
  /// then on the SDK keeps the notification current by itself from its own
  /// status, also while the app sleeps or is closed: no internet (positions
  /// wait), no GPS, refused, nothing sent, last sent, waiting for the first.
  /// `{time}` in a text becomes a clock time; every text is needed (a missing
  /// or empty one throws), except these pairs, where one left out is not shown:
  ///
  /// - `blockedTitle`, `blockedText`: a notice when Android does not let the
  ///   tracking service run, or iOS ended the app about 20 minutes ago; a tap
  ///   opens the app and so starts tracking again.
  /// - `locationOffTitle`, `locationOffText`: the phone's own Location switch
  ///   is off, also when that is why the service may not run.
  /// - `alarmWaitingTitle`, `alarmWaitingText`: an alarm ([raiseAlarm]) is not
  ///   sent yet. It comes before everything else.
  /// - `alarmSentTitle` (with `{time}`), `alarmSentText`: a notice when an
  ///   alarm was sent while the app is not on the screen.
  /// - `alarmDroppedTitle`, `alarmDroppedText`: the same when it was given up
  ///   ([RaisedAlarm.dropped]).
  ///
  /// `limitMinutes` (default 10) and `noAnswerSeconds` (default 30) are
  /// numbers. A text set with [updateNotification] wins until
  /// [clearNotification], except over a waiting alarm. Kept on the phone.
  ///
  /// iOS has no tracking notification: of these texts it shows the pairs above,
  /// each as a notice of its own while the app is not on the screen, if
  /// notifications are allowed (the app asks for that). Returns whether they
  /// were kept, there.
  Future<bool> setNoticeTexts(Map<String, Object> texts) async {
    final result = await _channel.invokeMethod<bool>('setNoticeTexts', texts);
    return result ?? false;
  }

  /// Drops the text set with [updateNotification]: the SDK's wording per
  /// state shows again. Returns false on iOS.
  Future<bool> clearNotification() async {
    final result = await _channel.invokeMethod<bool>('clearNotification');
    return result ?? false;
  }

  /// Android (our fork): starts tracking at [start] and stops it at [stop] by
  /// itself (null for none), also while the app is closed, after an app update
  /// and after a reboot. A start happens once: a rider who then stops by hand
  /// is not started again. Needs a tracker set up before ([init]). When the
  /// phone does not let the app start tracking from the background
  /// ([canStartInBackground] false), the start time shows a notice with
  /// [noticeTitle] and [noticeText]; a tap opens the app. [remind], for a rider
  /// who stopped by hand: when tracking is still off then, a notice with
  /// [remindTitle] and [remindText]. A new call replaces the schedule; without
  /// any time it clears it. Returns false on iOS, which never starts tracking
  /// by itself.
  Future<bool> setSchedule({
    DateTime? start,
    DateTime? stop,
    DateTime? remind,
    String noticeTitle = '',
    String noticeText = '',
    String remindTitle = '',
    String remindText = '',
  }) async {
    final result = await _channel.invokeMethod<bool>('setSchedule', {
      'startAt': start?.millisecondsSinceEpoch,
      'stopAt': stop?.millisecondsSinceEpoch,
      'remindAt': remind?.millisecondsSinceEpoch,
      'noticeTitle': noticeTitle,
      'noticeText': noticeText,
      'remindTitle': remindTitle,
      'remindText': remindText,
    });
    return result ?? false;
  }

  /// Android: whether a scheduled start can happen with the app closed
  /// ("Alarms and reminders" allowed on Android 12 and up, and location allowed
  /// all the time). False on iOS.
  Future<bool> canStartInBackground() async =>
      await _channel.invokeMethod<bool>('canStartInBackground') ?? false;

  /// Android 12 and up: opens the phone's "Alarms and reminders" page for the
  /// app. False when there is none (older Android, iOS).
  Future<bool> openExactAlarmSettings() async =>
      await _channel.invokeMethod<bool>('openExactAlarmSettings') ?? false;

  /// Returns whether tracking is currently active. A test whose time ran out while the app was closed no longer is.
  Future<bool> isTracking() async {
    final result = await _channel.invokeMethod<bool>('isTracking');
    return result ?? false;
  }

  /// Returns recent diagnostic entries, oldest first.
  Future<List<LogEntry>> getLogs() async {
    final raw =
        await _channel.invokeListMethod<Map<dynamic, dynamic>>('getLogs');
    if (raw == null) return const [];
    return raw
        .map((m) => LogEntry(
              time: m['time'] as int,
              message: m['message'] as String,
            ))
        .toList(growable: false);
  }

  /// Clears all stored diagnostic entries.
  Future<void> clearLogs() => _channel.invokeMethod<void>('clearLogs');

  /// Before the phone is used with [deviceId] (our fork): when the tracker
  /// last ran with another one (another person), what is left of that one
  /// goes: the positions not sent yet, the alarm, the log and the last location. Returns
  /// false when nothing was cleared: the same ID, tracking on, or no tracker.
  Future<bool> clearOtherDevice(String deviceId) async =>
      await _channel.invokeMethod<bool>('clearOtherDevice', {'deviceId': deviceId}) ?? false;
}
