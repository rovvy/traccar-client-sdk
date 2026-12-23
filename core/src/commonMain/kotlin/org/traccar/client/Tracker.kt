package org.traccar.client

import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.Koin
import org.koin.dsl.koinApplication

class Tracker internal constructor(
    val config: Config,
    private val stateStore: StateStore,
    private val locationSource: LocationSource,
    private val batteryProcessor: PositionProcessor,
    private val uploader: Uploader,
    private val queue: PositionQueue,
    private val componentScope: ComponentCoroutineScope,
) {
    val state: StateFlow<State> = stateStore.state

    /** Tracking until it is stopped; a test that runs goes on for good. */
    suspend fun start() = turnOn(test = null)

    /**
     * Tracking to try it out: it stops by itself, also with the app closed, once the server took [positions] positions
     * with a place, and at the first fix or heartbeat after [TEST_TIME]. [State.test] says how it went. Tracking for
     * good that runs goes on.
     */
    suspend fun startTest(positions: Int) =
        turnOn(TestRun(positions, until = Clock.System.now().toEpochMilliseconds() + TEST_TIME.inWholeMilliseconds))

    // start and stop act on the tracker in use: a battery profile switch may have rebuilt it since the caller got this one
    private suspend fun turnOn(test: TestRun?) = sharedMutex.withLock {
        Log.log("Tracker start ${config.serverUrl} ${config.deviceId}" + (test?.let { ", a test of ${it.positions} positions" } ?: ""))
        (sharedTrackerInstance ?: this).stateStore.update { if (it.forGood) it else it.copy(enabled = true, test = test) }
    }

    suspend fun stop() = sharedMutex.withLock {
        Log.log("Tracker stop")
        (sharedTrackerInstance ?: this).stateStore.update { it.copy(enabled = false, paused = false) }
    }

    /**
     * Raises the alarm [name] (an SOS): kept on the phone and sent until the server takes it ([AlarmSender]), with
     * tracking on or off, also after the app was closed. [time] (epoch milliseconds) says when it was raised and which
     * one it is: the same time again raises nothing new. It takes the place of the one before.
     */
    suspend fun raiseAlarm(name: String, time: Long) {
        if (state.value.raised(time) != null) return
        Log.log("Alarm raised: $name")
        stateStore.update { it.copy(alarm = RaisedAlarm(name, time, config.deviceId)) }
    }

    /**
     * How the alarm raised at [time] stands, once it is sent or given up, and after [waitSeconds] at the latest. Null:
     * the phone does not keep it (another one took its place).
     */
    suspend fun raisedAlarm(time: Long, waitSeconds: Int): RaisedAlarm? {
        withTimeoutOrNull(waitSeconds.seconds) { state.first { it.raised(time)?.waiting != true } }
        return state.value.raised(time)
    }

    /**
     * One position now, tried once. With [alarm] (an SOS), [alarmTime] is when it was raised (epoch milliseconds; null:
     * now); without a place that says where that was ([RaisedAlarm.bestPlace]) nothing is sent.
     */
    suspend fun requestPosition(alarm: String? = null, alarmTime: Long? = null): Boolean {
        // a battery profile switch rebuilt the tracker since the caller got this one: the new one's location source
        sharedTrackerInstance?.takeIf { it !== this }?.let { return it.requestPosition(alarm, alarmTime) }
        Log.log("Position requested${alarm?.let { " alarm=$it" } ?: ""}")
        val requested = Clock.System.now().toEpochMilliseconds()
        val fetched = locationSource.fetchOnce() ?: run {
            Log.log("Position request: no fix")
            return false
        }
        Log.log("Position fetched ${describeFix(null, fetched)}")
        val raw = if (alarm == null) fetched else {
            val raised = RaisedAlarm(alarm, alarmTime ?: requested, config.deviceId)
            val place = raised.bestPlace(listOf(fetched), requested) ?: run {
                Log.log("Position request: no location that says where the alarm is")
                return false
            }
            raised.copy(place = place).position()
        }
        val processed = batteryProcessor.process(raw) ?: return false
        // an SOS is taken at any time: the server never answers one with "tracking ended"
        return try {
            uploader.upload(processed)
        } catch (e: TrackingEndedException) {
            false
        }
    }

    suspend fun getLogs(): List<LogEntry> = Log.all()

    suspend fun clearLogs() = Log.clear()

    /**
     * Before the phone is used with [deviceId]: when the tracker last ran with another one (another person), what is
     * left of that one goes: the positions not sent yet, the alarm, the log and the last location. They would otherwise
     * be sent and shown as the new one's. The config stays until the app gives the new one ([updateConfig]), which must
     * come after this: its ID is the one compared. False: nothing cleared, as the ID is the same or tracking is on.
     */
    suspend fun clearOtherDevice(deviceId: String): Boolean = sharedMutex.withLock {
        val current = sharedTrackerInstance ?: this
        if (current.config.deviceId == deviceId || current.state.value.isTracking()) return@withLock false
        current.queue.remove(current.queue.count())
        current.stateStore.update { State() }
        updateStatus { TrackerStatus(pending = 0) }
        current.clearLogs()
        true // the filter's last position goes with the rebuild for the new config
    }

    /**
     * A new config for the tracker in use (this one, or the one a battery profile switch built since). The battery
     * profile in use stays when [newConfig] names none and still has that profile (the SDK chose it, not the app).
     */
    suspend fun updateConfig(newConfig: Config): Tracker = sharedMutex.withLock {
        val current = sharedTrackerInstance ?: this
        val kept = current.config.activeProfile?.takeIf { name -> newConfig.batteryProfiles.any { it.name == name } }
        rebuild(current, if (newConfig.activeProfile == null) newConfig.copy(activeProfile = kept) else newConfig)
    }

    internal suspend fun rebuild(current: Tracker, newConfig: Config): Tracker {
        // the same config: nothing to rebuild (a rebuild stops and restarts the whole pipeline)
        if (newConfig == current.config && sharedTrackerInstance === current) return current
        current.componentScope.coroutineContext.job.cancelAndJoin()
        if (current !== this) componentScope.coroutineContext.job.cancelAndJoin()
        sharedTrackerInstance = null
        return bootstrap(newConfig)
    }
}

private val TEST_TIME = 30.minutes

/** The battery profile engine: [name] (null: none) for the tracker in use; nothing when there is no tracker. */
internal suspend fun switchBatteryProfile(name: String?): Unit = sharedMutex.withLock {
    val current = sharedTrackerInstance ?: return@withLock
    if (current.config.activeProfile == name) return@withLock
    Log.log("Battery profile ${current.config.activeProfile ?: "none"} -> ${name ?: "none"}")
    current.rebuild(current, current.config.copy(activeProfile = name))
}

private val sharedMutex = Mutex()
private var sharedTrackerInstance: Tracker? = null

suspend fun sharedTracker(): Tracker? = sharedMutex.withLock {
    sharedTrackerInstance?.let { return@withLock it }
    val parts = withContext(Dispatchers.IO) { processParts.open() } ?: return@withLock null
    val koin = openKoin(parts)
    val persisted = koin.get<ConfigStore>().load() ?: return@withLock null
    install(koin, persisted)
}

suspend fun sharedTracker(config: Config): Tracker = sharedMutex.withLock {
    sharedTrackerInstance?.let { return@withLock it }
    bootstrap(config)
}

private suspend fun bootstrap(config: Config): Tracker {
    val koin = openKoin(withContext(Dispatchers.IO) { processParts.openOrInMemory() })
    koin.get<ConfigStore>().save(config)
    return install(koin, config)
}

/** Opened with the first tracker, or the first look for a kept one; under [sharedMutex]. */
private val processParts = ProcessPartsKeeper(::createProcessParts)

private fun openKoin(parts: ProcessParts): Koin {
    val koin = koinApplication { modules(coreModule(parts), platformModule()) }.koin
    Log.store = LogStore(koin.get())
    return koin
}

/** The config as the app gave it (with its battery profiles); the parts of the tracker get [Config.applied]. */
internal class GivenConfig(val config: Config)

private suspend fun install(koin: Koin, config: Config): Tracker {
    val stateStore = koin.get<ProcessParts>().states()
    koin.declare(stateStore)
    // the parts run with the active battery profile's interval and heartbeat; the Tracker keeps the config as given
    koin.declare(config.applied())
    koin.declare(GivenConfig(config))
    updateStatus { it.copy(profile = config.activeProfile?.takeIf { name -> config.batteryProfiles.any { p -> p.name == name } }) }
    // the settings in force, each time a tracker is built (init, a new config, a restart after a reboot)
    Log.log(config.applied().describe() + (config.activeProfile?.let { ", battery profile $it" } ?: ""))
    if (!config.location.stopDetection) {
        stateStore.update { it.copy(paused = false) }
    }
    koin.get<TrackerEngine>()
    koin.get<AlarmSender>()
    return koin.get<Tracker>().also { sharedTrackerInstance = it }
}
