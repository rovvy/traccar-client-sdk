package org.traccar.client

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.traccar.client.db.Database

/**
 * The positions waiting to be sent, in the database. When the phone's storage is full it can neither add nor remove
 * any ([Storage]), so until it can again the queue remembers both in memory: the positions it could not add, and how
 * many it could not remove. One queue per process ([ProcessParts]), so a new tracker does not forget them.
 */
class DatabaseQueue(driver: SqlDriver) : PositionQueue {

    private val queries = Database(driver).positionQueries
    private val mutex = Mutex()

    /** Newer than every position in the database. */
    private val unsaved = ArrayDeque<Position>()

    /** The oldest positions in the database that are gone for the caller, but still to be deleted. */
    private var undeleted = 0

    override suspend fun enqueue(position: Position) {
        locked {
            // the newest one goes when there are too many: the oldest may be on their way to the server
            if (unsaved.size < UNSAVED_MAX) unsaved.addLast(position)
            while (unsaved.isNotEmpty() && save(unsaved.first())) unsaved.removeFirst()
        }
    }

    private suspend fun save(position: Position): Boolean = Storage.save {
        queries.enqueue(
            latitude = position.latitude,
            longitude = position.longitude,
            accuracy = position.accuracy,
            time = position.time,
            altitude = position.altitude,
            speed = position.speed,
            bearing = position.bearing,
            battery = position.battery?.toLong(),
            charging = position.charging?.let { if (it) 1L else 0L },
        )
    }

    override suspend fun peek(): Position? = peek(1).firstOrNull()

    override suspend fun peek(limit: Int): List<Position> = locked {
        val wanted = limit.coerceAtLeast(0) // to the database a negative one is no limit
        val saved = queries.peekMany(wanted.toLong(), undeleted.toLong()) { latitude, longitude, accuracy, time, altitude, speed, bearing, battery, charging ->
            position(latitude, longitude, accuracy, time, altitude, speed, bearing, battery, charging)
        }.executeAsList()
        saved + unsaved.take(wanted - saved.size)
    }

    override suspend fun remove(count: Int) {
        if (count <= 0) return
        locked {
            val fromDatabase = count.coerceAtMost(savedCount())
            undeleted += fromDatabase
            repeat(count - fromDatabase) { unsaved.removeFirstOrNull() }
            val delete = undeleted.toLong()
            if (delete > 0 && Storage.save { queries.removeMany(delete) }) undeleted = 0
        }
    }

    private fun position(
        latitude: Double?, longitude: Double?, accuracy: Double?, time: Long, altitude: Double?, speed: Double?,
        bearing: Double?, battery: Long?, charging: Long?,
    ) = Position(
        latitude = latitude,
        longitude = longitude,
        accuracy = accuracy,
        time = time,
        altitude = altitude,
        speed = speed,
        bearing = bearing,
        battery = battery?.toInt(),
        charging = charging?.let { it != 0L },
    )

    override suspend fun removeFirst() = remove(1)

    override suspend fun count(): Int = locked { savedCount() + unsaved.size }

    private fun savedCount(): Int = queries.count().executeAsOne().toInt() - undeleted

    /**
     * [work] alone and to its end: a tracker rebuilt halfway (its loops are cancelled) must not leave the memory and
     * the database saying different things. The lock is taken and given back on the IO threads, so it never waits for
     * the caller's own thread.
     */
    private suspend fun <T> locked(work: suspend () -> T): T =
        withContext(NonCancellable + Dispatchers.IO) { mutex.withLock { work() } }

    private companion object {
        /** Over 16 hours at one position a minute. */
        const val UNSAVED_MAX = 1000
    }
}
