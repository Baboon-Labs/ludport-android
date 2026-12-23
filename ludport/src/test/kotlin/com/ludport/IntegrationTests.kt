package com.ludport

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Plays real rooms against a Ludport stack, with OkHttp and real sockets. Runs only when both variables are set:
 *
 *     LUDPORT_TEST_BASE_URL=http://localhost:8787 LUDPORT_TEST_PUBLIC_KEY=pk_... ./gradlew :ludport:testDebugUnitTest
 *
 * Use a game made for testing: every player here joins with `test = true` (left out of the game's metrics), and the
 * rooms are named KOTLIN-IT-…. The JVM has no Android main thread, so these tests run one of their own.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IntegrationTests {
    private val baseUrl: String? = System.getenv("LUDPORT_TEST_BASE_URL")
    private val publicKey: String? = System.getenv("LUDPORT_TEST_PUBLIC_KEY")
    private lateinit var executor: ExecutorService
    private lateinit var main: CoroutineDispatcher
    private lateinit var mainThread: Thread
    private val http = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).build()

    @Before
    fun setUp() {
        assumeTrue("set LUDPORT_TEST_BASE_URL and LUDPORT_TEST_PUBLIC_KEY to run", baseUrl != null && publicKey != null)
        executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main").also { mainThread = it } }
        main = executor.asCoroutineDispatcher()
        Dispatchers.setMain(main)
        Threading.isMain = { Thread.currentThread() === mainThread }
    }

    @After
    fun tearDown() {
        if (baseUrl == null || publicKey == null) return
        // Let the server's last close frames arrive before the test's main thread goes away.
        runBlocking(main) { delay(300) }
        Dispatchers.resetMain()
        executor.shutdownNow()
        Threading.isMain = { true }
    }

    private fun client(name: String, store: PlayerStore = MemoryPlayerStore(), key: String = publicKey!!) =
        Ludport.Client(key, name, baseUrl!!, true, null, null, store, http)

    private fun roomCode() = "KOTLIN-IT-" + UUID.randomUUID().toString().take(6).uppercase()

    private fun play(body: suspend () -> Unit) = runBlocking(main) { body() }

    /** Waits until [condition] is true, checking every [everyMs] on the main thread. */
    private suspend fun waitUntil(what: String, timeoutMs: Long = 10_000, everyMs: Long = 25, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            delay(everyMs)
        }
    }

    @Test
    fun twoPlayersBuildOnOneMap() {
        val key = System.getenv("LUDPORT_TEST_MAP_PUBLIC_KEY")
        assumeTrue("set LUDPORT_TEST_MAP_PUBLIC_KEY to run", key != null)
        play {
            val code = roomCode()
            val a = client("kotlin-a", key = key!!).join(room = code, handlesAppLifecycle = false)
            val b = client("kotlin-b", key = key).join(room = code, handlesAppLifecycle = false)
            val mine = a.map!!
            val theirs = b.map!!
            mine.watch(0, 0)
            waitUntil("25 areas") { mine.areas.size == 25 }
            for (i in 0 until 3000) assertTrue(mine.set(i % 50 - 25, i / 1000, i / 50 % 20 - 10, i % 255 + 1))
            theirs.watch(0, 0)
            waitUntil("b sees every cell") { (0 until 3000).all { i -> theirs.get(i % 50 - 25, i / 1000, i / 50 % 20 - 10) == i % 255 + 1 } }
            val seen = ArrayList<MapCell>()
            mine.onCell { seen += it }
            theirs.set(-1, 63, -1, 200)
            waitUntil("a sees b's change") { seen == listOf(MapCell(-1, 63, -1, 200, b.myId)) }
            // A dropout: what b builds meanwhile is there afterwards, and so is what a builds.
            a.simulateNetworkDrop()
            waitUntil("the drop", everyMs = 1) { a.connection.value == ConnectionState.Reconnecting }
            mine.set(5, 40, 5, 9)
            theirs.set(6, 40, 5, 10)
            waitUntil("the same map again") { mine.get(6, 40, 5) == 10 && theirs.get(5, 40, 5) == 9 }
            mine.watch(2000, -2000)
            waitUntil("far away") { mine.has(2000, -2000) && !mine.has(0, 0) }
            mine.watch(0, 0)
            waitUntil("home again") { mine.get(6, 40, 5) == 10 }
            val plain = client("kotlin-c").join(handlesAppLifecycle = false)
            assertTrue(plain.map == null)
            for (r in listOf(a, b, plain)) r.leave()
        }
    }

    @Test
    fun twoPlayersPlayBothWays() = play {
        val code = roomCode()
        val started = System.currentTimeMillis()
        val a = client("kotlin-a").join(room = code, handlesAppLifecycle = false)
        val joinMs = System.currentTimeMillis() - started
        val b = client("kotlin-b").join(room = code, handlesAppLifecycle = false)
        println("first join ${joinMs} ms")
        assertEquals(code, a.code)
        assertTrue(a.isHost)
        waitUntil("a sees b") { a.others.size == 1 }
        assertEquals(listOf(a.myId, b.myId), b.players.map { it.id })

        val gotByB = mutableListOf<Message>()
        val gotByA = mutableListOf<Message>()
        b.onMessage { gotByB.add(it) }
        a.onMessage { gotByA.add(it) }

        a.setMine("x" to 10, "name" to "Ada", "tags" to listOf("fast", "red"))
        waitUntil("b sees a's state") { b.player(a.myId)?.state?.get("x")?.int == 10 }
        assertEquals(JsonValue.of(listOf("fast", "red")), b.player(a.myId)!!.state["tags"])

        b.setMine("y" to 5)
        waitUntil("a sees b's state") { a.player(b.myId)?.state?.get("y")?.int == 5 }

        a.send("hit", mapOf("damage" to 3))
        waitUntil("b gets the event") { gotByB.isNotEmpty() }
        assertEquals("hit", gotByB[0].type)
        assertEquals(a.myId, gotByB[0].from)
        assertEquals(3, gotByB[0].data["damage"]?.int)

        b.send("wave", "hi", to = a.myId)
        waitUntil("a gets the direct event") { gotByA.any { it.type == "wave" } }

        a.setShared("round" to 2)
        waitUntil("b sees shared state") { b.shared["round"]?.int == 2 }

        a.setMine("x" to null)
        waitUntil("b sees the key deleted") { b.player(a.myId)?.state?.containsKey("x") == false }

        // The first use starts the measuring.
        assertEquals(null, a.ping)
        waitUntil("the ping", 2_000) { a.ping != null }
        assertTrue(a.ping in 0..200, "${a.ping} ms")

        b.leave()
        waitUntil("a sees b leave") { a.others.isEmpty() }
        assertEquals(ConnectionState.Closed, b.connection.value)
        a.leave()
    }

    @Test
    fun samePlayerAcrossClientsWithTheSameStore() = play {
        val store = MemoryPlayerStore()
        val code = roomCode()
        val first = client("kotlin-same", store).join(room = code, handlesAppLifecycle = false)
        val id = first.myId
        first.leave()
        val again = client("kotlin-same", store).join(room = code, handlesAppLifecycle = false)
        assertEquals(id, again.myId)
        assertEquals(id, store.load(publicKey!!)?.id)
        again.leave()
    }

    @Test
    fun rejectedPlayerIsKeptAndReported() = play {
        val store = MemoryPlayerStore()
        val wrong = PlayerCredentials("p_" + "0".repeat(24), "y".repeat(43))
        store.save(wrong, publicKey!!)
        val keep = client("kotlin-keep", store)
        keep.replacePlayer = false
        val e = assertFailsWith<MultiplayerError> { keep.join(room = roomCode(), handlesAppLifecycle = false) }
        assertEquals("PLAYER_AUTH_FAILED", e.code)
        assertEquals(wrong, keep.player)
        assertTrue(keep.replacedPlayers.isEmpty())

        val c = client("kotlin-new", store)
        val seen = mutableListOf<String>()
        c.onPlayerReplaced = { previous, current -> seen.add("${previous.id}->${current.id}") }
        val room = c.join(room = roomCode(), handlesAppLifecycle = false)
        assertTrue(room.myId != wrong.id)
        assertEquals(listOf(wrong), c.replacedPlayers)
        assertEquals(wrong, store.load("$publicKey.replaced"))
        assertEquals(listOf("${wrong.id}->${room.myId}"), seen)
        room.leave()
    }

    @Test
    fun reconnectsAfterADroppedSocket() = play {
        val code = roomCode()
        val a = client("kotlin-drop").join(room = code, handlesAppLifecycle = false)
        val b = client("kotlin-watch").join(room = code, handlesAppLifecycle = false)
        a.setMine("x" to 1)
        waitUntil("b sees x=1") { b.player(a.myId)?.state?.get("x")?.int == 1 }
        val events = mutableListOf<String>()
        a.on { e ->
            when (e) {
                is RoomEvent.Reconnecting -> events.add("reconnecting")
                is RoomEvent.Reconnected -> events.add("reconnected")
                else -> Unit
            }
        }
        val id = a.myId
        val t = System.currentTimeMillis()
        a.simulateNetworkDrop()
        waitUntil("reconnected", 15_000) { "reconnected" in events }
        println("reconnected in ${System.currentTimeMillis() - t} ms")
        assertEquals(id, a.myId)
        assertEquals(ConnectionState.Connected, a.connection.value)
        a.setMine("x" to 2)
        waitUntil("b sees x=2") { b.player(a.myId)?.state?.get("x")?.int == 2 }
        a.leave()
        b.leave()
    }

    @Test
    fun suspendAndResumeKeepThePlayer() = play {
        val code = roomCode()
        val a = client("kotlin-bg").join(room = code, handlesAppLifecycle = false)
        val b = client("kotlin-fg").join(room = code, handlesAppLifecycle = false)
        a.setMine("x" to 7)
        waitUntil("b sees x=7") { b.player(a.myId)?.state?.get("x")?.int == 7 }
        val id = a.myId
        a.suspend()
        assertEquals(ConnectionState.Suspended, a.connection.value)
        a.resume()
        waitUntil("connected again", 15_000) { a.connection.value == ConnectionState.Connected }
        assertEquals(id, a.myId)
        assertEquals(code, a.code)
        waitUntil("state kept or restored") { b.player(a.myId)?.state?.get("x")?.int == 7 }
        a.leave()
        b.leave()
    }

    /** Needs a game with one seat and the setting waitingLine: LUDPORT_TEST_LINE_PUBLIC_KEY. */
    @Test
    fun waitsInLineForAFullGame() = play {
        val key = System.getenv("LUDPORT_TEST_LINE_PUBLIC_KEY")
        assumeTrue("set LUDPORT_TEST_LINE_PUBLIC_KEY to run", key != null)
        val first = client("kotlin-seated", key = key!!).join(handlesAppLifecycle = false)
        assertTrue(assertFailsWith<MultiplayerError> { client("kotlin-no-line", key = key).join(handlesAppLifecycle = false) }.isCapacity)

        coroutineScope {
            // The first in line changes their mind, the second says no, the third gets the seat.
            val places = List(3) { ArrayList<Int>() }
            val quitter = launch {
                client("kotlin-quits", key = key).join(handlesAppLifecycle = false, waitInLine = Ludport.WaitInLine(onPlace = { places[0].add(it) }))
            }
            waitUntil("first place") { places[0] == listOf(1) }
            var asked = 0
            val refused = async {
                assertFailsWith<MultiplayerError> {
                    client("kotlin-says-no", key = key).join(
                        handlesAppLifecycle = false,
                        waitInLine = Ludport.WaitInLine(onPlace = { places[1].add(it) }, onTurn = { asked = it; false }),
                    )
                }
            }
            waitUntil("second place") { places[1] == listOf(2) }
            val winner = async {
                client("kotlin-wins", key = key).join(
                    handlesAppLifecycle = false,
                    waitInLine = Ludport.WaitInLine(onPlace = { places[2].add(it) }, onTurn = { true }),
                )
            }
            waitUntil("third place") { places[2] == listOf(3) }
            // Longer than OkHttp's usual limits for an answer that is held.
            delay(12_000)
            quitter.cancel()
            waitUntil("moving up") { places[1] == listOf(2, 1) && places[2].last() == 2 }
            first.leave()
            assertEquals("TURN_MISSED", refused.await().code)
            assertEquals(15, asked)
            winner.await().leave()
        }
    }

    /** Needs a game with the setting holdSeatSeconds: LUDPORT_TEST_HELD_PUBLIC_KEY. */
    @Test
    fun keepsTheSeatOfADroppedPlayerButNotOfOneWhoLeaves() = play {
        val key = System.getenv("LUDPORT_TEST_HELD_PUBLIC_KEY")
        assumeTrue("set LUDPORT_TEST_HELD_PUBLIC_KEY to run", key != null)
        val code = roomCode()
        suspend fun player(name: String) = client(name, key = key!!).join(room = code, handlesAppLifecycle = false)
        val watchers = listOf(player("kotlin-a"), player("kotlin-b"))
        val dropper = player("kotlin-drops")
        dropper.setMine("hp" to 7)
        val id = dropper.myId
        waitUntil("the others to see the state") { watchers.all { it.player(id)?.state?.get("hp")?.int == 7 } }

        // What each of the others hears about who comes and goes.
        val heard = watchers.map { ArrayList<String>() }
        watchers.forEachIndexed { i, w ->
            w.on { e ->
                when (e) {
                    is RoomEvent.Join -> heard[i].add("join ${e.player.id}")
                    is RoomEvent.Leave -> heard[i].add("leave ${e.playerId}")
                    is RoomEvent.Away -> heard[i].add("away ${e.player.id}")
                    is RoomEvent.Back -> heard[i].add("back ${e.player.id}")
                    else -> Unit
                }
            }
        }
        var reconnected: RoomEvent.Reconnected? = null
        dropper.on { if (it is RoomEvent.Reconnected) reconnected = it }
        dropper.simulateNetworkDrop()
        waitUntil("the dropped player to reconnect") { reconnected != null }
        assertEquals(true, reconnected?.seatKept)
        assertEquals(id, dropper.myId)
        assertEquals(7, dropper.me?.state?.get("hp")?.int)
        delay(500)
        // Nothing at all when the player was back before the server noticed.
        heard.forEach { assertTrue(it == listOf("away $id", "back $id") || it.isEmpty(), "$it") }
        assertTrue(watchers.all { it.player(id)?.state?.get("hp")?.int == 7 && it.player(id)?.away == false })

        // The goodbye reaches the server before the connection closes: no seat is held, not once in 20 times.
        var slowest = 0L
        for (round in 1..20) {
            val leaver = if (round == 1) dropper else player("kotlin-leaves")
            val gone = leaver.myId
            waitUntil("the others to see the player") { watchers.all { it.player(gone) != null } }
            heard.forEach { it.clear() }
            val started = System.currentTimeMillis()
            leaver.leave()
            waitUntil("the others to hear about leave $round") { heard.all { it.isNotEmpty() } }
            slowest = maxOf(slowest, System.currentTimeMillis() - started)
            heard.forEach { assertEquals(listOf("leave $gone"), it, "leave $round") }
        }
        println("slowest of 20 leaves $slowest ms")
        assertTrue(slowest < 2_000, "$slowest ms") // the seat would be held for 5 seconds
        watchers.forEach { it.leave() }
    }

    /** Players with different [Ludport.Client.format] numbers never share a room. */
    @Test
    fun otherFormatsNeverShareARoom() = play {
        val code = roomCode()
        val old = client("kotlin-v1").apply { format = 1 }.join(room = code, handlesAppLifecycle = false)
        val e = assertFailsWith<MultiplayerError> { client("kotlin-v2").apply { format = 2 }.join(room = code, handlesAppLifecycle = false) }
        assertEquals("FORMAT_MISMATCH", e.code)
        val same = client("kotlin-v1b").apply { format = 1 }.join(room = code, handlesAppLifecycle = false)
        waitUntil("the same number to meet") { old.others.size == 1 }
        same.leave()
        old.leave()
    }

    /** Needs tests/native-devices/mixed-room/run.ts: every library in one room reads the same values from every other. */
    @Test
    fun readsEveryOtherLibrary() = play {
        val room = System.getenv("LUDPORT_TEST_MIXED_ROOM")
        assumeTrue("run tests/native-devices/mixed-room/run.ts", room != null)
        val others = System.getenv("LUDPORT_TEST_MIXED_PLAYERS")!!.split(",") - "kotlin"
        val raw = byteArrayOf(0, 1, -2, -1)
        val values = mapOf("n" to 120.1, "text" to "Zoë 🎮", "big" to 1234567890, "list" to listOf(-7, null, mapOf("a" to true)), "raw" to raw)
        val r = client("kotlin").join(room = room, handlesAppLifecycle = false)
        val events = HashSet<String>()
        r.onMessage { m -> if (m.data == JsonValue.of(raw)) r.player(m.from)?.state?.get("who")?.string?.let(events::add) }
        r.setMine(values + ("who" to "kotlin"))
        fun state(who: String) = r.others.firstOrNull { it.state["who"]?.string == who }?.state
        waitUntil("every library's values", 60_000, everyMs = 500) {
            r.send("here", raw)
            others.all { state(it)?.minus(setOf("who", "done"))?.let(JsonValue::Object) == JsonValue.of(values) && it in events }
        }
        r.setMine("done" to true)
        waitUntil("everyone to be done", 60_000) { others.all { state(it)?.get("done")?.boolean == true } }
        delay(1_500) // the others still have to hear "done"
        r.leave()
    }

    @Test
    fun unknownGameIsReported() = play {
        val e = assertFailsWith<MultiplayerError> {
            client("kotlin-nogame", key = "pk_" + "x".repeat(22)).join(room = roomCode(), handlesAppLifecycle = false)
        }
        assertEquals("GAME_NOT_FOUND", e.code)
        assertEquals("This game isn't available right now.", e.playerMessage)
    }
}
