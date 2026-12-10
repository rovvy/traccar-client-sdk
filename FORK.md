# Transylvania Trail fork of the Traccar Client SDK

This is a fork of [traccar/traccar-client-sdk](https://github.com/traccar/traccar-client-sdk) (Apache 2.0)
for the Trailticker rider app ([rovvy/trailticker-app](https://github.com/rovvy/trailticker-app)).
Android builds its code from this repository; the iPhone takes the framework this fork's workflow `iOS framework`
builds (the Flutter plugin's `ios/traccar_client_sdk/Package.swift` points at its tag, "The iPhone" below).

## How the app uses it

- `pubspec.yaml` in the app takes `traccar_client_sdk` from this repository (`path: flutter`, a fixed `ref`).
- The app's `android/settings.gradle.kts` sees the `core/` folder next to the plugin and builds
  `org.traccar:traccar-client-sdk` from `:core` here (Gradle `includeBuild`), instead of downloading it from Maven Central.
- Going back to the official SDK is one change in the app's `pubspec.yaml` (the pub.dev version). But a config saved with `batchSize` or `promptBatteryOptimization` (the app sets both) can't be read by the official SDK: after that update, tracking does not restart by itself (boot, app update) until the rider opens the app, whose `init` saves a config it can read. Plan that update for when no one is tracking.

## The iPhone

- The iPhone takes the SDK as a ready-made framework (XCFramework), which only a Mac builds. The workflow
  `iOS framework` makes ours: on a pull request that changes `core/` it only builds (proof the shared and iPhone code
  compile for the iPhone); run by hand from `main` with a version `<official>-tt.<n>` (e.g. `1.1.4-tt.1`) it also
  tags `v<version>` on a commit whose root `Package.swift` points at the zip in the GitHub release of that tag, as the
  official Release workflow does. That commit lives only on the tag.
- The plugin's iPhone side takes one of these tags with `exact:` in `flutter/ios/traccar_client_sdk/Package.swift`.
  A new tag is needed when `core/` changes in a way the iPhone should get; raise `<n>`, and `<official>` after
  merging an official release.
- Swift cannot collect a Kotlin flow: `watchTrackerStatus` (iosMain) hands each new `TrackerStatus` to a closure,
  which the plugin sends to `TraccarClientSdk.status`. Swift builds `Config` with every argument, so a new `Config`
  field needs its line in `TraccarClientSdkPlugin.swift`.
- What the iPhone gets from our changes: batching, the fix-timing tolerance, the status stream, the log lines, the stop on "tracking ended". The
  rest (heartbeat alarm, notification, battery profile switching, schedule, permissions) is Android code.

## Rules

- `main` is the official code plus our changes. Each change is one pull request here, small, with Kotlin tests
  where it has rules, and is offered upstream as its own pull request from a branch off the official release tag.
- A change upstream accepts is dropped from our list below at the next merge.
- An official release: merge its tag into `main`, run the tests, bump the app's `ref`, check on a phone.

## Our changes (against the official 1.1.4)

| Change | Why | Upstream |
|---|---|---|
| `settings.gradle.kts`: the sample app only when built on its own | the app's build needs only `:core` | not offered (ours only) |
| Kotlin unit tests on the build PC (`withHostTest`, `core/src/androidHostTest`), workflow `Tests` | rules we change get tests | can be offered (upstream has no tests yet) |
| `LocationFilter`: a fix up to a tenth of the interval (at most 5 s) early passes the time rule | Android delivers fixes at the interval with jitter; an early one was dropped and the gap doubled (60 s became 120 s) | to offer |
| `TrackerEngine` + `AlarmHeartbeatTrigger`: active heartbeat. The heartbeat alarm now ticks while tracking, not only while paused; moving, a tick sends a position only when nothing went out for 90% of `heartbeatIntervalSeconds` (the newest fix the filter dropped, else one new fix, at most 35 s wait). Only with stop detection. Android only (iOS still ticks only while paused). A standing phone is silent at most about twice the interval | upstream issue #26: a false "moving" left a standing phone silent (distance rule kept fixes back, stationary heartbeat off); an alarm, not a timer, because a timer stops while the phone sleeps | to offer (answers #26) |
| `TrackerStatus` + `trackerStatus` (core), `TraccarClientSdk.status` (Flutter, Android): on/paused, newest kept position, time of the newest location fix (the fix's own time, so an old one means no GPS; a heartbeat without a fix or with a cached old one does not move it; steps of 30 s, cleared at start), newest upload and its HTTP code, waiting for the network, the first of the uploads with no answer since the last answer, newest accepted upload, positions waiting on the phone | the app read its health from SDK log lines; a stream says the same without parsing text | to offer (state listener) |
| `updateTrackerNotification` (core, Android), `TraccarClientSdk.updateNotification` (Flutter): the app sets the tracking notification's title and text while tracking runs (whole text, lock screen too, a tap opens the app); iOS answers false | the app wrote over the SDK's notification by its private id and channel, and lost the race when the service rebuilt it; the plugin exposes the core as `api`, so an app's Activity can call it too | to offer (notification API) |
| `NoticeTexts` + `noticeFor` (core), `setTrackerNoticeTexts` / `clearTrackerNotification` (Android), `TraccarClientSdk.setNoticeTexts` / `clearNotification` (Flutter): the app gives the wording per state once; the service keeps the notification current from the status (no internet, no GPS, refused, nothing sent, last sent, waiting) every status change and every 30 s; an app text set with `updateNotification` wins until cleared; the wording is kept in the SDK's preferences for a restart after a reboot | the app's Flutter side wrote the text, and it can sleep or be closed while the service tracks: the text went stale | to offer (with the notification API) |
| `FusedLocationSource`, `AndroidLocationSource`: each one-off fix has its own cancel token; a new request no longer cancels the one running | the cancelled caller was never resumed: a heartbeat tick during an SOS fix, or during the last fix before a stop, left it waiting forever (and GPS on) | to offer (bug) |
| `foregroundPermissions` + manifest: approximate location (`ACCESS_COARSE_LOCATION`) declared and asked with precise location | Android 12 and up ignores or narrows a request for precise location alone; picking Approximate still counts as refused, since tracking needs precise | to offer (bug) |
| `requestPosition(context, alarm)` (Android): needs any location permission, approximate too (`canRequestPosition`), and never opens a permission screen | an SOS went through the whole tracking permission check (all the time, notifications, physical activity): a rider with location "While using the app" was refused, and on a locked phone the screen could not open and the call never returned | to offer (bug) |
| Tracking service always in the foreground from Android 8 on (`startsInForeground`), also without the notification permission; `canStartTrackingInBackground` no longer needs it | without the permission (Android 13 and up) the service started as a plain service, which Android stops soon after the screen goes off; a foreground service may run without it, only its notification is hidden; allowed later, the notification shows at the next update (the service gives itself the notification again) | to offer (bug) |
| `Tracker.updateConfig`: the same config does not rebuild | a rebuild stops and restarts the whole pipeline for nothing | to offer |
| `Config.batchSize` (default 1), `HttpUploader.upload(list)`, `PositionQueue.peek(limit)`/`remove(n)`: positions that waited in the buffer go up to `batchSize` to one JSON request (`{"device_id", "location": [...]}`, Traccar Client JSON format), removed only once taken | after a time without signal the phone sent its queue one request per position, slowly on a weak connection | to offer (opt-in, default unchanged) |
| `Config.promptBatteryOptimization` (default true) | the app has its own battery step and wrote the SDK's private preference to stop the SDK's screen | to offer |
| `Config.batteryProfiles` + `activeProfile`, `BatteryProfile`, `chooseBatteryProfile`, `Config.applied` (core), `BatteryProfileEngine` (Android), `TrackerStatus.profile`; Flutter `BatteryProfile`, `Config.batteryProfiles`, `TrackerStatus.profile`: the app gives profiles (enter and leave levels, interval, heartbeat, battery saver); the SDK picks one by itself from the battery level, charging and battery saver (charging: none at once; at least 10 minutes between two switches) and rebuilds the tracker with that interval and heartbeat. The engine lives outside the tracker's scope and the service. A new config while tracking (a switch, or the app's `setConfig`) keeps the tracking service running: before, the rebuild stopped it and started it again, which Android 12+ refuses from the background unless the app is exempt from battery optimization. `Tracker.updateConfig` keeps the profile in use and acts on the tracker in use, as do `start`, `stop` and `requestPosition` (a switch may have rebuilt it since the caller got its tracker) | the app's Flutter side can sleep or be closed while the service tracks, so the profile must switch in the SDK; a fixed interval spends the same at 10% as at 90% | to offer (opt-in, default off) |
| More in the SDK log (support): `Config: ...` with the settings in force each time a tracker is built, as the SDK uses them (`Config.describe`); `Upload response NNN in N ms` and `Upload error after N ms: ...` (monotonic clock); `Backlog: sent N, M waiting` and `Backlog sent: N positions` when a backlog starts and ends; lines logged before the log store opens (the service's first lines after a restart) are kept and written with their time; `Notification: title \| text` when the notification's state changes (not each new clock time); Android, while the service runs: `Location on/off`, `Battery saver on/off`, `Doze on/off` | a test ride's problems could not be read back from the log: the settings, how long sends took, what the rider saw and what the phone switched off were missing | to offer (log lines) |
| `TrackingSchedule` (core), `setTrackingSchedule` / `trackingSchedule` / `canStartTrackingInBackground` + `ScheduleReceiver` (Android), `TraccarClientSdk.setSchedule` / `canStartInBackground` / `openExactAlarmSettings` (Flutter; iOS answers false): tracking starts at a set time and stops at another by itself, with the app closed too, kept on the phone and set again after a reboot, an app update or a change of "Alarms and reminders" (`BootReceiver`); one schedule change at a time (a lock), and a schedule set before the tracker exists keeps its alarm and tries again. An exact alarm (`SCHEDULE_EXACT_ALARM`, "Alarms and reminders" on Android 12+) wakes the phone and lets the app start its location service from the background; without it, or without location all the time, the start time shows a notice the rider taps instead. A start happens once (a rider who stops by hand is not started again); a start whose stop time passed never happens | an event's riders forget to start tracking; the app's Flutter side is not running at the start time | to offer (opt-in) |
| `TrackingEndedException` (core): `HttpUploader` turns a 410 answer into it; the engine then stops tracking (as a stop by hand) and drops the positions still waiting; `requestPosition` answers false | the event is over: an iPhone has no stop alarm and an Android phone's can be blocked, so a run started by hand went on with the app closed, every position refused, until the rider opened the app | to offer (opt-in by the server's answer) |

Note: the Flutter plugin's Android code uses calls that exist only in this fork's `:core` (`trackerStatus`, `updateTrackerNotification`), so it builds only with the app's `includeBuild` substitution (the app's `android/settings.gradle.kts`). The Tests workflow does not compile the plugin; the app's CI APK build does.
