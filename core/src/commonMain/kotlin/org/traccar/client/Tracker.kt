package org.traccar.client

import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

    // start and stop act on the tracker in use: a battery profile switch may have rebuilt it since the caller got this one
    suspend fun start() = sharedMutex.withLock {
        Log.log("Tracker start ${config.serverUrl} ${config.deviceId}")
        (sharedTrackerInstance ?: this).stateStore.update { it.copy(enabled = true) }
    }

    suspend fun stop() = sharedMutex.withLock {
        Log.log("Tracker stop")
        (sharedTrackerInstance ?: this).stateStore.update { it.copy(enabled = false, paused = false) }
    }

    /**
     * One position now. With [alarm] (an SOS), [alarmTime] is when it was raised (epoch milliseconds; null: now), and a
     * position the phone took before that carries that time ([alarmPosition]).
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
        Log.log("Position fetched ${fetched.latitude},${fetched.longitude}")
        val raw = if (alarm == null) fetched else alarmPosition(fetched, alarmTime ?: requested, Clock.System.now().toEpochMilliseconds()) ?: run {
            Log.log("Position request: the last known location is too old for an alarm")
            return false
        }
        val processed = batteryProcessor.process(raw)?.copy(alarm = alarm) ?: return false
        // an SOS is taken at any time: the server never answers one with "tracking ended"
        return try {
            uploader.upload(processed)
        } catch (e: TrackingEndedException) {
            false
        }
    }

    suspend fun getLogs(): List<LogEntry> = Log.store?.all() ?: emptyList()

    suspend fun clearLogs() = Log.store?.clear()

    /**
     * Before the phone is used with [deviceId]: when the tracker last ran with another one (another person), what is
     * left of that one goes: the positions not sent yet, the log and the last location. They would otherwise be sent
     * and shown as the new one's. The config stays until the app gives the new one ([updateConfig]), which must come
     * after this: its ID is the one compared. False: nothing cleared, as the ID is the same or tracking is on.
     */
    suspend fun clearOtherDevice(deviceId: String): Boolean = sharedMutex.withLock {
        val current = sharedTrackerInstance ?: this
        if (current.config.deviceId == deviceId || current.state.value.enabled) return@withLock false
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

/** A last known location older than this says nothing of where an alarm was raised. */
internal val ALARM_FIX_LIMIT = 15.minutes

/**
 * The position an alarm goes with. With no fix the phone gives its last known location, with the time it was taken: an
 * alarm raised at [raised] carries that time instead, so a server that tells alarms apart by their time never takes a
 * second one for a repeat of the first. A fix taken after [raised] keeps its own time. Null when [fix] is older than
 * [ALARM_FIX_LIMIT] at [now]: it would show the person in the wrong place.
 */
internal fun alarmPosition(fix: Position, raised: Long, now: Long): Position? = when {
    now - fix.time > ALARM_FIX_LIMIT.inWholeMilliseconds -> null
    fix.time < raised -> fix.copy(time = raised)
    else -> fix
}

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
    val koin = openKoin()
    val persisted = koin.get<ConfigStore>().load() ?: return@withLock null
    install(koin, persisted)
}

suspend fun sharedTracker(config: Config): Tracker = sharedMutex.withLock {
    sharedTrackerInstance?.let { return@withLock it }
    bootstrap(config)
}

private suspend fun bootstrap(config: Config): Tracker {
    val koin = openKoin()
    koin.get<ConfigStore>().save(config)
    return install(koin, config)
}

/** Opened with the first tracker, or the first look for a kept one ([ProcessParts]); under [sharedMutex]. */
private var processParts: ProcessParts? = null

private suspend fun openKoin() = withContext(Dispatchers.IO) {
    val parts = processParts ?: newProcessParts().also { processParts = it }
    val koin = koinApplication { modules(coreModule(parts), platformModule()) }.koin
    Log.store = LogStore(koin.get())
    koin
}

/** Tests: their own parts, as the phone's need a phone. */
internal var newProcessParts: () -> ProcessParts = ::createProcessParts

/** The config as the app gave it (with its battery profiles); the parts of the tracker get [Config.applied]. */
internal class GivenConfig(val config: Config)

private suspend fun install(koin: Koin, config: Config): Tracker {
    val stateStore = StateStore.create(koin.get())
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
    return koin.get<Tracker>().also { sharedTrackerInstance = it }
}
