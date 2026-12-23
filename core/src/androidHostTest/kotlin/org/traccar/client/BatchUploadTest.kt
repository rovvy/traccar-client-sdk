package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.TextContent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.traccar.client.db.Database
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Batching (Config.batchSize): positions that waited go out several to a request, and leave the queue only once taken. */
class BatchUploadTest {

    private val drivers = mutableListOf<JdbcSqliteDriver>()

    @AfterTest
    fun close() = drivers.forEach { it.close() }

    // the status is one per process: other tests leave theirs behind
    @BeforeTest
    fun reset() = resetStatus()

    private fun fix(i: Int) = Position(latitude = 45.8 + i / 1000.0, longitude = 24.15, accuracy = 5.0, time = 1_700_000_000_000 + i * 60_000L)

    private class Setup(val positions: MutableSharedFlow<Position>, val online: MutableStateFlow<Boolean>, val queue: DatabaseQueue, val store: StateStore)

    private suspend fun TestScope.engine(batch: Int, uploader: Uploader, buffer: Boolean = true): Setup {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { drivers += it }
        Database.Schema.create(driver)
        val store = StateStore.create(driver)
        store.update { State(enabled = true) }
        val setup = Setup(MutableSharedFlow(extraBufferCapacity = 200), MutableStateFlow(false), DatabaseQueue(driver), store)
        TrackerEngine(
            stateStore = store,
            queue = setup.queue,
            network = object : NetworkMonitor {
                override val isOnline = setup.online
            },
            locationSource = object : LocationSource {
                override val positions = setup.positions
                override suspend fun fetchOnce(): Position? = null
            },
            signalSources = listOf(object : SignalSource {
                override val signals = emptyFlow<Signal>()
            }),
            processors = emptyList(),
            uploader = uploader,
            buffer = buffer,
            scope = backgroundScope,
            batchSize = batch,
        )
        settle()
        return setup
    }

    /** Runs until [condition] holds, waiting real time for the IO threads in between; at most about 10 s. */
    private fun TestScope.waitFor(what: String, condition: () -> Boolean) {
        repeat(2000) {
            runCurrent()
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue(condition(), what)
    }

    /** The queue and state store write on Dispatchers.IO (real threads): run, wait a little real time, run again. */
    private fun TestScope.settle() {
        repeat(15) {
            runCurrent()
            Thread.sleep(20)
        }
        runCurrent()
    }

    /** 120 positions waited offline: back online they go in three requests of 50, 50 and 20, oldest first, and the queue is empty. */
    @Test
    fun waitingPositionsGoInBatches() = runTest {
        val calls = mutableListOf<List<Position>>()
        val s = engine(50, object : Uploader {
            override suspend fun upload(position: Position) = error("single upload not expected")
            override suspend fun upload(positions: List<Position>): Int {
                calls += positions
                return positions.size
            }
        })
        repeat(120) { s.positions.emit(fix(it)) }
        waitFor("offline: all 120 wait") { runBlockingCount(s) == 120 }
        s.online.value = true
        waitFor("sent in batches") { calls.sumOf { it.size } == 120 }
        assertEquals(listOf(50, 50, 20), calls.map { it.size })
        assertEquals(fix(0).time, calls[0][0].time, "oldest first")
        assertEquals(fix(119).time, calls[2].last().time)
        waitFor("queue empty") { runBlockingCount(s) == 0 }
    }

    /** A refused batch stays in the queue, whole, for the next try. */
    @Test
    fun aRefusedBatchStays() = runTest {
        var tries = 0
        val s = engine(50, object : Uploader {
            override suspend fun upload(position: Position) = false
            override suspend fun upload(positions: List<Position>): Int {
                tries++
                return 0
            }
        })
        repeat(7) { s.positions.emit(fix(it)) }
        waitFor("7 wait") { runBlockingCount(s) == 7 }
        s.online.value = true
        waitFor("an upload was tried") { tries >= 1 }
        assertEquals(7, s.queue.count(), "refused: all still there")
    }

    /** An uploader that claims more than it was given removes only what it was given: later positions stay. */
    @Test
    fun neverMoreRemovedThanSent() = runTest {
        var calls = 0
        val s = engine(5, object : Uploader {
            override suspend fun upload(position: Position) = true
            override suspend fun upload(positions: List<Position>): Int {
                calls++
                return if (calls == 1) 99 else 0
            }
        })
        repeat(8) { s.positions.emit(fix(it)) }
        waitFor("8 wait") { runBlockingCount(s) == 8 }
        s.online.value = true
        waitFor("a second try") { calls >= 2 }
        assertEquals(3, s.queue.count(), "5 sent, 3 still waiting")
    }

    /** The status says when positions wait for the network, and stops saying it once the network is back. */
    @Test
    fun waitingForNetworkInTheStatus() = runTest {
        val s = engine(50, object : Uploader {
            override suspend fun upload(position: Position) = true
            override suspend fun upload(positions: List<Position>) = positions.size
        })
        assertFalse(trackerStatus.value.waitingForNetwork, "nothing waits yet")
        s.positions.emit(fix(0))
        waitFor("offline with a position: waiting for the network") { trackerStatus.value.waitingForNetwork }
        s.online.value = true
        waitFor("online: sent and no longer waiting") { !trackerStatus.value.waitingForNetwork && runBlockingCount(s) == 0 }
    }

    /** Uploads with no answer keep the time of the first of them; any server answer, also a refusal, clears it. */
    @Test
    fun noAnswerSinceInTheStatus() = runTest {
        var answer: HttpStatusCode? = null
        val client = HttpClient(MockEngine { _ -> respond("{}", answer ?: error("no network")) })
        val uploader = HttpUploader(Config(serverUrl = "https://example.org", deviceId = "x", batchSize = 50), client)
        assertEquals(0, uploader.upload(listOf(fix(0))))
        val first = assertNotNull(trackerStatus.value.noAnswerSince)
        Thread.sleep(5)
        uploader.upload(listOf(fix(0)))
        assertEquals(first, trackerStatus.value.noAnswerSince, "the first of the run")
        answer = HttpStatusCode.ServiceUnavailable
        uploader.upload(listOf(fix(0)))
        assertNull(trackerStatus.value.noAnswerSince, "the server answered")
    }

    /**
     * The server answers "tracking ended" (410, an event that is over): tracking stops, the positions still waiting go,
     * and the uploader is not called again. An ordinary refusal (503) keeps tracking on with the positions.
     */
    @Test
    fun trackingEndedByTheServerStops() = runTest {
        var calls = 0
        val s = engine(50, object : Uploader {
            override suspend fun upload(position: Position) = error("single upload not expected")
            override suspend fun upload(positions: List<Position>): Int {
                calls++
                throw TrackingEndedException()
            }
        })
        repeat(7) { s.positions.emit(fix(it)) }
        waitFor("7 wait") { runBlockingCount(s) == 7 }
        s.online.value = true
        waitFor("stopped, nothing waiting") { !s.store.state.value.enabled && runBlockingCount(s) == 0 }
        s.positions.emit(fix(8))
        settle()
        assertEquals(1, calls, "no upload after the stop")
        assertEquals(0, runBlockingCount(s), "a fix after the stop is not kept")
    }

    /** Without the buffer (each position sent as it comes), a 410 stops tracking too. */
    @Test
    fun trackingEndedWithoutTheBuffer() = runTest {
        var calls = 0
        val s = engine(1, object : Uploader {
            override suspend fun upload(position: Position): Boolean {
                calls++
                throw TrackingEndedException()
            }
        }, buffer = false)
        s.positions.emit(fix(0))
        waitFor("stopped") { !s.store.state.value.enabled }
        s.positions.emit(fix(1))
        settle()
        assertEquals(1, calls, "no upload after the stop")
    }

    /**
     * HttpUploader says it stops on 410 (X-Tracking-Stop: 410) on form and JSON requests, turns a 410 into
     * [TrackingEndedException] and keeps the code in the status; a 503 is a plain refusal.
     */
    @Test
    fun goneIsTrackingEnded() = runTest {
        var answer = HttpStatusCode.Gone
        val stops = mutableListOf<String?>()
        val client = HttpClient(MockEngine { request ->
            stops += request.headers["X-Tracking-Stop"]
            respond("{}", answer)
        })
        val uploader = HttpUploader(Config(serverUrl = "https://example.org", deviceId = "x", batchSize = 50), client)
        assertFailsWith<TrackingEndedException> { uploader.upload(listOf(fix(0), fix(1))) }
        assertFailsWith<TrackingEndedException> { uploader.upload(fix(0)) }
        assertEquals(410, trackerStatus.value.lastUploadCode)
        answer = HttpStatusCode.ServiceUnavailable
        assertEquals(0, uploader.upload(listOf(fix(0), fix(1))))
        assertEquals(listOf<String?>("410", "410", "410"), stops)
    }

    private fun runBlockingCount(s: Setup): Int = kotlinx.coroutines.runBlocking { s.queue.count() }

    /** The JSON request: device_id, and each position with ISO time, coords, speed in m/s, battery level 0-1. */
    @Test
    fun theJsonRequest() = runTest {
        var body = ""
        var type = ""
        val client = HttpClient(MockEngine { request ->
            val content = request.body as TextContent
            body = content.text
            type = content.contentType.toString()
            respond("{\"saved\":2}", HttpStatusCode.OK)
        })
        val uploader = HttpUploader(Config(serverUrl = "https://example.org", deviceId = "tt27-1-2", batchSize = 50), client)
        val sent = uploader.upload(listOf(fix(0).copy(speed = 5.0, battery = 80, charging = true), fix(1)))
        assertEquals(2, sent)
        assertTrue(type.startsWith("application/json"), type)
        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals("tt27-1-2", json["device_id"]!!.jsonPrimitive.content)
        val first = json["location"]!!.jsonArray[0].jsonObject
        assertEquals("2023-11-14T22:13:20Z", first["timestamp"]!!.jsonPrimitive.content)
        assertEquals(45.8, first["coords"]!!.jsonObject["latitude"]!!.jsonPrimitive.content.toDouble())
        assertEquals(5.0, first["coords"]!!.jsonObject["speed"]!!.jsonPrimitive.content.toDouble())
        assertEquals(0.8, first["battery"]!!.jsonObject["level"]!!.jsonPrimitive.content.toDouble())
        assertEquals(2, json["location"]!!.jsonArray.size)
    }

    /** Batch size 1 (the default): one form request per position, as before. */
    @Test
    fun batchOneSendsForms() = runTest {
        val bodies = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            bodies += request.body.contentType.toString()
            respond("{}", HttpStatusCode.OK)
        })
        val uploader = HttpUploader(Config(serverUrl = "https://example.org", deviceId = "x"), client)
        assertEquals(1, uploader.upload(listOf(fix(0))))
        assertTrue(bodies.single().startsWith("application/x-www-form-urlencoded"), bodies.single())
    }

    /** An alarm's request says whose it is, when it was raised (timestamp) and when its place was taken (fix_timestamp); without a place only the first two. */
    @Test
    fun anAlarmsTwoTimes() = runTest {
        val forms = mutableListOf<Parameters>()
        val client = HttpClient(MockEngine { request ->
            forms += (request.body as FormDataContent).formData
            respond("{}", HttpStatusCode.OK)
        })
        val uploader = HttpUploader(Config(serverUrl = "https://example.org", deviceId = "x"), client)
        val alarm = RaisedAlarm("sos-lost", 1_700_000_300_000, "rider-1", place = fix(0))
        assertEquals(UploadAnswer.TAKEN, uploader.send(alarm.position(), alarm.deviceId))
        uploader.send(alarm.copy(place = null).position(), alarm.deviceId)
        fun sent(form: Parameters) = listOf("id", "alarm", "timestamp", "fix_timestamp", "lat", "lon").map { form[it] }
        assertEquals(listOf("rider-1", "sos-lost", "1700000300", "1700000000", "45.8", "24.15"), sent(forms[0]))
        assertEquals(listOf("rider-1", "sos-lost", "1700000300", null, null, null), sent(forms[1]))
    }

    /** A value that is not a number (NaN) is left out, so the rest of the batch still reads as JSON. */
    @Test
    fun notANumberIsLeftOut() = runTest {
        var body = ""
        val client = HttpClient(MockEngine { request ->
            body = (request.body as TextContent).text
            respond("{}", HttpStatusCode.OK)
        })
        val uploader = HttpUploader(Config(serverUrl = "https://example.org", deviceId = "x", batchSize = 50), client)
        uploader.upload(listOf(fix(0).copy(bearing = Double.NaN, speed = Double.POSITIVE_INFINITY), fix(1)))
        val coords = Json.parseToJsonElement(body).jsonObject["location"]!!.jsonArray[0].jsonObject["coords"]!!.jsonObject
        assertTrue("heading" !in coords && "speed" !in coords && "latitude" in coords, coords.toString())
    }

    /** A config saved by a newer SDK, with a key this one does not know, still loads (no tracker lost after a downgrade). */
    @Test
    fun aConfigWithAnUnknownKeyLoads() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { drivers += it }
        Database.Schema.create(driver)
        Database(driver).configQueries.saveConfig("""{"serverUrl":"https://example.org","deviceId":"x","someNewKey":3}""")
        assertEquals("x", ConfigStore(driver).load()?.deviceId)
        // an unknown value (a newer accuracy) reads as no config, not a crash
        Database(driver).configQueries.saveConfig("""{"serverUrl":"https://example.org","deviceId":"x","location":{"accuracy":"BALANCED"}}""")
        assertEquals(null, ConfigStore(driver).load())
    }
}
