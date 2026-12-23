package com.ludport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Connection handling against a mock transport: reconnects, suspension, cancellation, restore and send failures. Each
 * test drives the exact order of events on virtual time, so none depends on a server or on timing luck.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionTests {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        Threading.isMain = { true }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(dispatcher) { body() }

    /** A transport whose sockets answer the hello with a welcome ([welcome] decides which; null: no answer). */
    private fun transport(welcome: (Int) -> String? = { Frames.welcome() }): MockTransport {
        val t = MockTransport()
        t.onOpen = { s ->
            val n = t.sockets.size
            s.onSend = { m -> if (m["t"]?.string == "hello") welcome(n)?.let { s.deliver(it) } }
        }
        return t
    }

    /** Hooks every room in these tests uses: fast retries and the virtual clock. */
    private fun TestScope.configure(room: Room) {
        room.backoff = Backoff(0.001, 0.001)
        room.clock = { testScheduler.currentTime / 1000.0 }
    }

    private suspend fun TestScope.join(t: MockTransport, room: String? = "R", updateHz: Double? = null): Room =
        Room.join(t, room, updateHz) { configure(it) }

    private fun events(room: Room): () -> List<String> {
        val seen = mutableListOf<String>()
        room.on { e ->
            when (e) {
                is RoomEvent.Reconnecting -> seen.add("reconnecting ${e.attempt}")
                is RoomEvent.Reconnected -> seen.add("reconnected")
                RoomEvent.Closed -> seen.add("closed")
                is RoomEvent.Error -> seen.add("error ${e.error.code}")
                else -> Unit
            }
        }
        return { seen.toList() }
    }

    private fun patches(s: MockSocket): List<JsonValue?> = s.sentJSON.drop(1).map { it["patch"] }

    private fun obj(vararg pairs: Pair<String, Any?>): JsonValue = JsonValue.of(mapOf(*pairs))

    // ---- one connection attempt at a time ---------------------------------------------------------------------------

    @Test
    fun suspendWhileWaitingForWelcome() = test {
        var answer = true
        val t = transport { if (answer) Frames.welcome() else null }
        val room = join(t)
        answer = false
        t.sockets[0].end()
        eventually("reconnect socket opened") { t.sockets.size == 2 && t.sockets[1].helloSent }
        assertEquals(1, room.connectsInFlight)

        room.suspend()
        eventually("pending join resolved by suspend") { room.connectsInFlight == 0 }
        assertEquals(ConnectionState.Suspended, room.connection.value)
        assertTrue(t.openSockets.isEmpty())

        answer = true
        room.resume()
        eventually("connected again") { room.connection.value == ConnectionState.Connected }
        assertEquals(1, t.openSockets.size)
        assertEquals(0, room.connectsInFlight)
    }

    @Test
    fun suspendDuringTicketRequest() = test {
        val t = transport()
        val room = join(t)
        t.autoTicket = false
        t.sockets[0].end()
        eventually("reconnect asks for a ticket") { t.pendingTickets == 1 }
        room.suspend()
        room.resume()
        eventually("second ticket request") { t.pendingTickets == 2 }
        // The answer to the request made before suspend() arrives late: it must not open a socket.
        t.answerTicket()
        settle()
        assertEquals(1, t.sockets.size)
        t.answerTicket()
        eventually("connected again") { room.connection.value == ConnectionState.Connected }
        assertEquals(2, t.sockets.size)
        assertEquals(1, t.openSockets.size)
        assertEquals(0, room.connectsInFlight)
    }

    @Test
    fun rapidBackgroundAndForeground() = test {
        val t = transport()
        val room = join(t)
        repeat(6) {
            room.suspend()
            room.resume()
        }
        eventually("connected again") { room.connection.value == ConnectionState.Connected && room.connectsInFlight == 0 }
        settle()
        assertEquals(1, t.openSockets.size)
        assertEquals(ConnectionState.Connected, room.connection.value)
        assertEquals(0, room.connectsInFlight)
    }

    @Test
    fun lateAnswersFromAnOldAttemptAreIgnored() = test {
        var answer = true
        val t = transport { if (answer) Frames.welcome() else null }
        val room = join(t)
        room.helloTimeout = 0.2
        answer = false
        t.sockets[0].end()
        eventually("reconnect socket opened") { t.sockets.size == 2 }
        val old = t.sockets[1]
        room.suspend()
        answer = true
        room.resume()
        eventually("connected again") { room.connection.value == ConnectionState.Connected }
        // The old attempt's socket now answers, fails and times out: nothing may change.
        old.deliver(Frames.welcome(you = "p_stale"))
        old.end()
        advanceTimeBy(300)
        settle()
        assertEquals("p_me", room.myId)
        assertEquals(ConnectionState.Connected, room.connection.value)
        assertEquals(1, t.openSockets.size)
        assertEquals(3, t.sockets.size)
    }

    @Test
    fun failedHelloThenSuccessfulReconnect() = test {
        val t = transport()
        val room = join(t)
        val seen = events(room)
        var failNext = true
        t.onOpen = { s ->
            if (failNext) {
                failNext = false
                s.failSends = true
            } else {
                s.onSend = { m -> if (m["t"]?.string == "hello") s.deliver(Frames.welcome()) }
            }
        }
        t.sockets[0].end()
        eventually("connected again") { room.connection.value == ConnectionState.Connected && t.sockets.size == 3 }
        settle()
        assertEquals(listOf("reconnecting 1", "reconnecting 2", "reconnected"), seen())
        assertEquals(1, t.openSockets.size)
    }

    @Test
    fun helloTimeoutRetries() = test {
        var answer = false
        val t = transport { if (answer) Frames.welcome() else null }
        t.onOpen = { s ->
            s.onSend = { m -> if (answer && m["t"]?.string == "hello") s.deliver(Frames.welcome()) }
        }
        answer = true
        val room = join(t)
        room.helloTimeout = 1.0
        val seen = events(room)
        answer = false
        t.sockets[0].end()
        eventually("hello sent on the reconnect") { t.sockets.size == 2 && t.sockets[1].helloSent }
        answer = true
        eventually("timed out and reconnected", timeoutMs = 5_000) { room.connection.value == ConnectionState.Connected }
        assertEquals(listOf("reconnecting 1", "reconnecting 2", "reconnected"), seen())
        assertTrue(t.sockets[1].isClosed)
    }

    // ---- cancelling a join ------------------------------------------------------------------------------------------

    @Test
    fun cancelDuringTicketRequest() = test {
        val t = transport()
        t.autoTicket = false
        val join = async { join(t) }
        eventually("ticket requested") { t.pendingTickets == 1 }
        join.cancel()
        t.answerTicket()
        assertFailsWith<CancellationException> { join.await() }
        settle()
        assertTrue(t.sockets.isEmpty())
    }

    @Test
    fun cancelDuringHandshake() = test {
        val t = transport { null }
        val join = async { join(t) }
        eventually("hello sent") { t.sockets.firstOrNull()?.helloSent == true }
        join.cancel()
        assertFailsWith<CancellationException> { join.await() }
        settle()
        assertTrue(t.openSockets.isEmpty())
        // A welcome arriving now changes nothing and starts nothing.
        t.sockets[0].deliver(Frames.welcome())
        settle()
        advanceTimeBy(60_000)
        settle()
        assertEquals(1, t.sockets.size)
        assertEquals(1, t.requestedRooms.size)
    }

    @Test
    fun firstJoinFailureThrowsAndLeavesNothingRunning() = test {
        val t = transport()
        t.ticketErrors.add(MultiplayerError("ROOM_FULL", "m", "f"))
        val e = assertFailsWith<MultiplayerError> { join(t) }
        assertEquals("ROOM_FULL", e.code)
        assertTrue(e.isCapacity)
        settle()
        advanceTimeBy(60_000)
        settle()
        assertEquals(1, t.requestedRooms.size)
        assertTrue(t.sockets.isEmpty())
    }

    @Test
    fun fatalErrorBeforeWelcomeFailsTheJoin() = test {
        val t = MockTransport()
        t.onOpen = { s -> s.onSend = { s.deliver(Frames.error("TOKEN_INVALID", fatal = true)) } }
        val e = assertFailsWith<MultiplayerError> { join(t) }
        assertEquals("TOKEN_INVALID", e.code)
        settle()
        assertTrue(t.openSockets.isEmpty())
    }

    // ---- restore within the frame limit, no reconnect storm ---------------------------------------------------------

    @Test
    fun restoreSplitsStateThatFillsAFrame() = test {
        val t = transport()
        val room = join(t)
        // Two values that are each fine on their own; together they don't fit one frame.
        val a = "a".repeat(8_200)
        val b = "b".repeat(8_200)
        room.setMine("a" to a)
        room.setMine("b" to b)
        val first = t.sockets[0]
        assertTrue(first.sent.drop(1).all { it.size <= 16_384 })
        first.end()
        eventually("connected again") { room.connection.value == ConnectionState.Connected && t.sockets.size == 2 }
        eventually("state restored") { t.sockets[1].sent.size >= 3 }
        val frames = t.sockets[1].sent.drop(1)
        assertTrue(frames.all { it.size <= 16_384 }, "frame sizes ${frames.map { it.size }}")
        val restored = LinkedHashMap<String, JsonValue>()
        for (f in t.sockets[1].sentJSON.drop(1)) restored.putAll(f["patch"]?.obj.orEmpty())
        assertEquals<Map<String, JsonValue>?>(mapOf("a" to JsonValue.Str(a), "b" to JsonValue.Str(b)), restored)
        assertEquals<Map<String, JsonValue>?>(mapOf("a" to JsonValue.Str(a), "b" to JsonValue.Str(b)), room.me?.state)
    }

    @Test
    fun restoresSharedStateWhenHost() = test {
        var roomKeptState = true
        val t = transport { if (roomKeptState) Frames.welcome(shared = mapOf("round" to 1)) else Frames.welcome() }
        val room = join(t)
        assertTrue(room.isHost)
        roomKeptState = false
        t.sockets[0].end()
        eventually("connected again") { room.connection.value == ConnectionState.Connected && t.sockets.size == 2 }
        settle()
        val sets = t.sockets[1].sentJSON.drop(1)
        assertEquals(listOf(JsonValue.Str("shared")), sets.map { it["scope"] })
        assertEquals(obj("round" to 1), sets[0]["patch"])
        assertEquals(1, room.shared["round"]?.int)
    }

    @Test
    fun oversizedValueIsReportedNotSent() = test {
        val t = transport()
        val room = join(t)
        val seen = events(room)
        room.setMine("big" to "x".repeat(17_000), "small" to 1)
        room.send("huge", "y".repeat(17_000))
        settle()
        assertEquals(listOf<JsonValue?>(obj("small" to 1)), patches(t.sockets[0]))
        assertEquals(listOf("error FRAME_TOO_LARGE", "error FRAME_TOO_LARGE"), seen())
        assertEquals(ConnectionState.Connected, room.connection.value)
    }

    @Test
    fun backoffGrowsWhenEveryConnectionDropsAtOnce() = test {
        val t = transport()
        val room = join(t)
        room.stablePeriod = 5.0
        val seen = events(room)
        for (n in 1..3) {
            t.sockets[n - 1].end()
            eventually("reconnect $n") { t.sockets.size == n + 1 && room.connection.value == ConnectionState.Connected }
        }
        assertEquals(listOf("reconnecting 1", "reconnecting 2", "reconnecting 3"), seen().filter { it.startsWith("reconnecting") })
    }

    @Test
    fun backoffResetsOnceTheConnectionHasStayedUp() = test {
        val t = transport()
        val room = join(t)
        room.stablePeriod = 0.05
        val seen = events(room)
        t.sockets[0].end()
        eventually("reconnect 1") { t.sockets.size == 2 && room.connection.value == ConnectionState.Connected }
        advanceTimeBy(150)
        settle()
        t.sockets[1].end()
        eventually("reconnect 2") { t.sockets.size == 3 && room.connection.value == ConnectionState.Connected }
        assertEquals(listOf("reconnecting 1", "reconnecting 1"), seen().filter { it.startsWith("reconnecting") })
    }

    @Test
    fun realBackoffWaitsLongerEachTime() = test {
        val t = transport()
        val room = join(t)
        room.backoff = Backoff()
        t.autoTicket = false
        t.ticketErrors.addAll(List(3) { MultiplayerError.network(java.io.IOException("offline")) })
        t.sockets[0].end()
        val times = mutableListOf<Long>()
        val start = testScheduler.currentTime
        var asked = t.requestedRooms.size
        while (times.size < 4) {
            eventually("ticket request ${times.size + 1}", timeoutMs = 30_000) { t.requestedRooms.size > asked }
            asked = t.requestedRooms.size
            times.add(testScheduler.currentTime - start)
        }
        val gaps = times.zipWithNext { x, y -> y - x }
        // Attempt n waits between half and all of min(15 s, 0.5 s * 2^(n-1)).
        // (The test advances time in 2 ms steps, hence the small margins.)
        assertTrue(times[0] in 250..505, "first wait ${times[0]} ms")
        assertTrue(gaps[0] in 495..1_005 && gaps[1] in 995..2_005 && gaps[2] in 1_995..4_005, "waits $times")
        assertEquals(ConnectionState.Reconnecting, room.connection.value)
    }

    @Test
    fun restoreRespectsTheByteRate() = test {
        val limits = mapOf("maxPlayers" to 8, "maxFrameBytes" to 1_000, "maxMessagesPerSecond" to 30, "maxBytesPerSecond" to 2_000)
        val t = transport { Frames.welcome(limits = limits) }
        val room = join(t)
        for (i in 0 until 8) room.setMine("k$i" to "v".repeat(900))
        t.sockets[0].end()
        eventually("connected again") { room.connection.value == ConnectionState.Connected && t.sockets.size == 2 }
        settle(20)
        val s = t.sockets[1]
        val early = s.sent.drop(1).sumOf { it.size }
        assertTrue(early <= 4_000, "sent $early bytes at once; the client allows 2 s of 2,000 B/s")
        // Something the game sends now goes after the restore, not in the middle of it.
        room.send("after")
        eventually("restore finished", timeoutMs = 10_000) { s.sentJSON.lastOrNull()?.get("type") == JsonValue.Str("after") }
        val sets = s.sentJSON.drop(1).filter { it["t"] == JsonValue.Str("set") }
        assertEquals(8, sets.sumOf { it["patch"]?.obj?.size ?: 0 })
        // The whole restore took about (8 × ~940 B − 4,000 B) / 2,000 B/s ≈ 1.8 s of virtual time.
        assertTrue(testScheduler.currentTime > 1_000)
    }

    @Test
    fun restorePacesToTheMessageRate() = test {
        val limits = mapOf("maxPlayers" to 8, "maxFrameBytes" to 200, "maxMessagesPerSecond" to 5)
        val t = transport { Frames.welcome(limits = limits) }
        val room = join(t)
        for (i in 0 until 12) room.setMine("k$i" to "v".repeat(150))
        t.sockets[0].end()
        eventually("connected again") { room.connection.value == ConnectionState.Connected && t.sockets.size == 2 }
        settle(20)
        assertTrue(t.sockets[1].sent.size - 1 <= 5, "sent ${t.sockets[1].sent.size - 1} frames at once at 5 per second")
        val before = testScheduler.currentTime
        eventually("all restored", timeoutMs = 10_000) { t.sockets[1].sent.size - 1 == 12 }
        assertTrue(testScheduler.currentTime - before >= 1_000)
    }

    // ---- failed sends and values JSON cannot hold -------------------------------------------------------------------

    @Test
    fun valueThatIsNotJSONIsReported() = test {
        val t = transport()
        val room = join(t)
        val seen = events(room)
        room.setMine("x" to Double.NaN, "y" to 1)
        room.send("bad", Double.POSITIVE_INFINITY)
        settle()
        assertEquals(listOf<JsonValue?>(obj("y" to 1)), patches(t.sockets[0]))
        assertEquals(listOf("error BAD_MESSAGE", "error BAD_MESSAGE"), seen())
    }

    @Test
    fun failedSendReconnectsOnceAndResendsState() = test {
        val t = transport { Frames.welcome(mine = mapOf("x" to 1)) }
        val room = join(t)
        val seen = events(room)
        t.sockets[0].failSends = true
        room.setMine("x" to 2)
        room.setMine("y" to 3)
        room.send("hit")
        eventually("connected again") { room.connection.value == ConnectionState.Connected && t.sockets.size == 2 }
        settle()
        assertEquals(listOf("reconnecting 1"), seen().filter { it.startsWith("reconnecting") })
        // The server still has x=1 (its welcome says so); a new x=2 must go out again.
        room.setMine("x" to 2)
        assertEquals(obj("x" to 2), t.sockets.last().sentJSON.last()["patch"])
    }

    @Test
    fun rateLimitMakesUnchangedValuesGoAgain() = test {
        val t = transport()
        val room = join(t)
        room.setMine("x" to 1)
        room.setMine("x" to 1)
        assertEquals(1, patches(t.sockets[0]).size)
        t.sockets[0].deliver(Frames.error("RATE_LIMITED", fatal = false))
        settle()
        room.setMine("x" to 1)
        assertEquals(2, patches(t.sockets[0]).size)
    }

    // ---- reconnect rules --------------------------------------------------------------------------------------------

    @Test
    fun reconnectAsksForTheSameRoom() = test {
        val t = transport { Frames.welcome(room = "ROOM1") }
        val room = join(t, room = null)
        t.sockets[0].end()
        eventually("connected again") { t.sockets.size == 2 && room.connection.value == ConnectionState.Connected }
        assertEquals(listOf(null, "ROOM1"), t.requestedRooms)
    }

    @Test
    fun serverMaintenanceRejoinsAtOnce() = test {
        val t = transport()
        val room = join(t)
        room.backoff = Backoff(60.0, 60.0)
        val seen = events(room)
        t.sockets[0].deliver(Frames.error("SERVER_MAINTENANCE", fatal = true))
        t.sockets[0].end()
        eventually("rejoined without waiting", timeoutMs = 1_000) { seen().lastOrNull() == "reconnected" }
        assertEquals(2, t.sockets.size)
        assertEquals(listOf("error SERVER_MAINTENANCE", "reconnecting 1", "reconnected"), seen())
    }

    @Test
    fun permanentErrorStopsReconnecting() = test {
        val t = transport()
        val room = join(t)
        val seen = events(room)
        t.ticketErrors.add(MultiplayerError("GAME_ARCHIVED", "m", "f"))
        t.sockets[0].end()
        eventually("closed") { room.connection.value == ConnectionState.Closed }
        settle()
        advanceTimeBy(60_000)
        settle()
        assertEquals(listOf("reconnecting 1", "error GAME_ARCHIVED", "closed"), seen())
        assertEquals(2, t.requestedRooms.size)
    }

    @Test
    fun networkErrorsKeepRetrying() = test {
        val t = transport()
        val room = join(t)
        val seen = events(room)
        t.ticketErrors.addAll(List(4) { MultiplayerError.network(java.net.UnknownHostException("no network")) })
        t.sockets[0].end()
        eventually("connected again") { t.sockets.size == 2 && room.connection.value == ConnectionState.Connected }
        assertEquals((1..5).map { "reconnecting $it" } + "reconnected", seen())
    }

    @Test
    fun leaveDuringReconnectStopsEverything() = test {
        val t = transport()
        val room = join(t)
        t.autoTicket = false
        t.sockets[0].end()
        eventually("reconnect asks for a ticket") { t.pendingTickets == 1 }
        room.leave()
        t.answerTicket()
        settle()
        advanceTimeBy(60_000)
        settle()
        assertEquals(1, t.sockets.size)
        assertEquals(ConnectionState.Closed, room.connection.value)
        assertEquals(0, room.connectsInFlight)
        assertEquals(2, t.requestedRooms.size)
    }

    @Test
    fun leaveWhileWaitingToRetry() = test {
        val t = transport()
        val room = join(t)
        room.backoff = Backoff(0.1, 0.1)
        t.sockets[0].end()
        eventually("reconnecting") { room.connection.value == ConnectionState.Reconnecting }
        room.leave()
        advanceTimeBy(200)
        settle()
        assertEquals(1, t.requestedRooms.size)
        assertEquals(1, t.sockets.size)
    }

    @Test
    fun leaveSendsLeaveAndClosesNormally() = test {
        val t = transport()
        val room = join(t)
        val seen = events(room)
        room.leave()
        settle()
        assertEquals(JsonValue.Str("leave"), t.sockets[0].sentJSON.last()["t"])
        assertEquals(Room.CLOSE_NORMAL, t.sockets[0].closeCode)
        assertEquals(listOf("closed"), seen())
        room.leave()
        room.setMine("x" to 1)
        assertEquals(2, t.sockets[0].sent.size)
    }

    // ---- changes while disconnected ---------------------------------------------------------------------------------

    /**
     * Same as the JavaScript SDK: the state from the moment the connection was lost is sent again if the room came back
     * without it; changes made while disconnected are not sent.
     */
    @Test
    fun changesWhileSuspendedAreNotSent() = test {
        var roomKeptState = true
        val t = transport { if (roomKeptState) Frames.welcome(mine = mapOf("x" to 1)) else Frames.welcome() }
        val room = join(t)
        room.setMine("x" to 1)
        room.suspend()
        room.setMine("x" to 2)
        assertEquals(1, t.sockets[0].sent.size) // just the hello
        room.resume()
        eventually("connected again") { room.connection.value == ConnectionState.Connected && t.sockets.size == 2 }
        settle()
        assertEquals<Map<String, JsonValue>?>(mapOf("x" to JsonValue.Number(1.0)), room.me?.state)
        assertEquals(1, t.sockets[1].sent.size)

        // Room reopened empty (its server restarted): the snapshot from the moment of suspension comes back.
        roomKeptState = false
        room.setMine("x" to 3)
        room.suspend()
        room.setMine("x" to 4)
        room.resume()
        eventually("connected again") { room.connection.value == ConnectionState.Connected && t.sockets.size == 3 }
        settle()
        assertEquals<Map<String, JsonValue>?>(mapOf("x" to JsonValue.Number(3.0)), room.me?.state)
        assertEquals(listOf<JsonValue?>(obj("x" to 3)), patches(t.sockets[2]))
    }

    // ---- room state and events --------------------------------------------------------------------------------------

    @Test
    fun playersKeepTheServersOrder() = test {
        val t = transport { Frames.welcome(you = "p_me", host = "p_z", others = listOf("p_z" to emptyMap(), "p_a" to mapOf("x" to 1))) }
        val room = join(t)
        assertEquals(listOf("p_z", "p_a", "p_me"), room.players.map { it.id })
        assertEquals(listOf("p_z", "p_a"), room.others.map { it.id })
        assertEquals("p_z", room.host)
        t.sockets[0].deliver("""{"t":"joined","player":{"id":"p_b","name":"Bea"}}""")
        t.sockets[0].deliver("""{"t":"left","player":"p_z","host":"p_a"}""")
        t.sockets[0].deliver("""{"t":"state","players":{"p_a":{"x":null,"y":2}},"shared":{"round":3}}""")
        t.sockets[0].deliver("""{"t":"msg","from":"p_a","type":"hit","data":{"damage":3}}""")
        val seen = mutableListOf<RoomEvent>()
        room.on { seen.add(it) }
        settle()
        assertEquals(listOf("p_a", "p_me", "p_b"), room.players.map { it.id })
        assertEquals("p_a", room.host)
        assertEquals<Map<String, JsonValue>?>(mapOf("y" to JsonValue.Number(2.0)), room.player("p_a")?.state)
        assertEquals(3, room.shared["round"]?.int)
        assertEquals(RoomEvent.Join(Player("p_b", "Bea", emptyMap())), seen[0])
        assertEquals(RoomEvent.Leave("p_z"), seen[2])
        val msg = (seen.last() as RoomEvent.Message).message
        assertEquals("hit", msg.type)
        assertEquals(3, msg.data["damage"]?.int)
        // Games with plaintextFullPlayers tell a new host on its own; the other new messages are ignored.
        t.sockets[0].deliver("""{"t":"host","host":"p_me"}""")
        t.sockets[0].deliver("""{"t":"away","player":"p_b"}""")
        settle()
        assertEquals(true, room.isHost)
    }

    /** A very full room: players who didn't fit in the welcome follow it, with their place in the room's order. */
    @Test
    fun playersAfterTheWelcomeGetTheirPlace() = test {
        val t = transport { Frames.welcome(you = "p_me", others = listOf("p_z" to emptyMap())) }
        val room = join(t)
        t.sockets[0].deliver("""{"t":"joined","player":{"id":"p_b","name":"Bo"},"at":1}""")
        t.sockets[0].deliver("""{"t":"joined","player":{"id":"p_c","name":"Cy"},"at":99}""")
        settle()
        assertEquals(listOf("p_z", "p_b", "p_me", "p_c"), room.players.map { it.id })
    }

    /** Players with a number are named by it, in both directions. */
    @Test
    fun usesPlayerNumbers() = test {
        val ann = "p_0123456789ab" + "cdef01234567"
        val t = transport { Frames.welcome(you = "p_me", others = listOf(ann to emptyMap())) }
        val room = join(t)
        val id = ann.drop(2).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        t.sockets[0].deliver(byteArrayOf(Wire.NUMBERS.toByte(), 7) + id)
        t.sockets[0].deliver(byteArrayOf(Wire.STATE.toByte(), 7, 0xE1.toByte(), 0x81.toByte(), 0x78, 5))
        settle()
        assertEquals(5, room.player(ann)?.state?.get("x")?.int)
        room.send("hi", to = ann)
        room.send("hi", to = "host")
        room.send("hi", to = "p_gone")
        room.send("map", byteArrayOf(1, 2))
        val sent = t.sockets[0].sentJSON.drop(1)
        assertEquals(listOf<JsonValue?>(JsonValue.of(7), JsonValue.of(0), JsonValue.of("p_gone"), null), sent.map { it["to"] })
        assertEquals(JsonValue.of(byteArrayOf(1, 2)), sent.last()["data"])
    }

    @Test
    fun updateHzCombinesChanges() = test {
        val t = transport()
        val room = join(t, updateHz = 10.0)
        room.setMine("x" to 1)
        room.setMine("x" to 2, "y" to 1)
        room.setMine("y" to null)
        assertEquals(1, t.sockets[0].sent.size)
        advanceTimeBy(101)
        settle()
        assertEquals(listOf<JsonValue?>(obj("x" to 2)), patches(t.sockets[0]))
        // send() flushes pending changes first, so order is kept.
        room.setMine("x" to 3)
        room.send("hit")
        assertEquals(listOf("set", "send"), t.sockets[0].sentJSON.drop(2).map { it["t"]?.string })
    }

    @Test
    fun sendTimesSaysWhenAndThatYouStandStill() = test {
        val t = MockTransport()
        t.onOpen = { s ->
            s.onSend = { m ->
                when (m["t"]?.string) {
                    "hello" -> s.deliver(Frames.welcome(others = listOf("p_a" to jsonObjectOf("x" to 1, "_rt" to 400))))
                    "ping" -> s.deliver("""{"t":"pong","n":${m["n"]?.int},"time":${testScheduler.currentTime + 500}}""")
                }
            }
        }
        val room = Room.join(t, "R", null, sendTimes = true) { configure(it) }
        // Always leave: a failed check would otherwise keep the pings going on virtual time until the test times out.
        try {
            advanceTimeBy(300)
            settle()
            assertTrue(abs(room.time - (testScheduler.currentTime + 500)) < 3, "the room's time: ${room.time}")
            room.setMine("x" to 1)
            val sent = patches(t.sockets[0]).filterNotNull().last()
            assertEquals(1, sent["x"]?.int)
            assertTrue(abs(sent["_rt"]!!.double!! - room.time) < 3)
            // Nothing changes any more: said once, and then never again.
            advanceTimeBy(5000)
            settle()
            val all = patches(t.sockets[0]).filterNotNull() // without the pings
            assertEquals(2, all.size)
            assertEquals(setOf("_rt"), all.last().obj!!.keys)
            val drawn = room.smoothed(room.others[0], SmoothOptions(now = true))
            assertEquals(setOf("x"), drawn.keys)
            room.startIn(3000)
            assertTrue(abs(room.untilStart!! - 3000) < 3)
            assertEquals(3000, room.shared["_go"]?.get("in")?.int)
            room.startIn(null)
            assertNull(room.untilStart)
        } finally {
            room.leave()
        }
    }

    @Test
    fun unchangedPatchesSendNothing() = test {
        val t = transport()
        val room = join(t)
        room.setMine("x" to 1)
        room.setMine("x" to 1)
        room.setMine("gone" to null)
        assertEquals(listOf<JsonValue?>(obj("x" to 1)), patches(t.sockets[0]))
        val c = room.traffic()
        assertEquals(1, c.sentMessages)
        assertEquals(0, c.unchangedMine)
    }

    @Test
    fun eventsFlowCompletesWhenTheRoomCloses() = test {
        val t = transport()
        val room = join(t)
        val collected = async {
            val out = mutableListOf<RoomEvent>()
            room.events().collect { out.add(it) }
            out
        }
        settle()
        t.sockets[0].deliver("""{"t":"msg","from":"p_a","type":"hi","data":null}""")
        settle()
        room.leave()
        val events = collected.await()
        assertEquals(listOf("hi"), events.filterIsInstance<RoomEvent.Message>().map { it.message.type })
        assertEquals(RoomEvent.Closed, events.last())
        // A flow from a closed room ends at once.
        val after = mutableListOf<RoomEvent>()
        room.events().collect { after.add(it) }
        assertTrue(after.isEmpty())
    }

    @Test
    fun cancelledSubscriptionStopsCalling() = test {
        val t = transport()
        val room = join(t)
        var calls = 0
        val sub = room.onMessage { calls++ }
        t.sockets[0].deliver("""{"t":"msg","from":"p_a","type":"a"}""")
        settle()
        sub.cancel()
        t.sockets[0].deliver("""{"t":"msg","from":"p_a","type":"b"}""")
        settle()
        assertEquals(1, calls)
    }

    @Test
    fun offMainThreadCallsThrow() = test {
        val t = transport()
        val room = join(t)
        Threading.isMain = { false }
        try {
            val e = assertFailsWith<IllegalStateException> { room.setMine("x" to 1) }
            assertTrue(e.message!!.contains("main thread"))
        } finally {
            Threading.isMain = { true }
        }
    }

    // ---- kept worlds (ADR 0044) ------------------------------------------------------------------------------------

    @Test
    fun worldUnavailableIsRetriedThenJoins() = test {
        val t = transport()
        repeat(3) { t.ticketErrors.add(MultiplayerError("WORLD_UNAVAILABLE", "m", "f")) }
        val room = Room.join(t, "CASTLE", null, worldRetryDelaysMs = listOf(0L, 0L, 0L)) { configure(it) }
        assertEquals(4, t.requestedRooms.size)
        assertTrue(t.requestedRooms.all { it == "CASTLE" })
        assertEquals("R", room.code)
        assertEquals(1, t.openSockets.size)
        room.leave()
    }

    @Test
    fun worldUnavailableWaitsOneThenTwoThenThreeSecondsThenReportsTheError() = test {
        val t = transport()
        repeat(4) { t.ticketErrors.add(MultiplayerError("WORLD_UNAVAILABLE", "Message", "Try later.")) }
        var failure: Throwable? = null
        val job = launch {
            try {
                Room.join(t, "CASTLE", null)
            } catch (e: Throwable) {
                failure = e
            }
        }
        runCurrent()
        assertEquals(1, t.requestedRooms.size)
        advanceTimeBy(999); runCurrent(); assertEquals(1, t.requestedRooms.size)
        advanceTimeBy(1); runCurrent(); assertEquals(2, t.requestedRooms.size)
        advanceTimeBy(1999); runCurrent(); assertEquals(2, t.requestedRooms.size)
        advanceTimeBy(1); runCurrent(); assertEquals(3, t.requestedRooms.size)
        advanceTimeBy(2999); runCurrent(); assertEquals(3, t.requestedRooms.size)
        advanceTimeBy(1); runCurrent(); assertEquals(4, t.requestedRooms.size)
        job.join()
        val e = failure as MultiplayerError
        assertEquals("WORLD_UNAVAILABLE", e.code)
        assertEquals("Message", e.message)
        assertEquals("Try later.", e.fix)
        assertEquals(MultiplayerError("NODE_UNAVAILABLE", "", "").playerMessage, e.playerMessage)
        assertEquals(4, t.requestedRooms.size)
    }

    @Test
    fun worldLimitReachedIsNotRetriedAndHasAPlayerMessage() = test {
        val t = transport()
        t.ticketErrors.add(MultiplayerError("WORLD_LIMIT_REACHED", "m", "f"))
        val e = assertFailsWith<MultiplayerError> { Room.join(t, "NEWWORLD", null, worldRetryDelaysMs = listOf(0L, 0L, 0L)) }
        assertEquals("WORLD_LIMIT_REACHED", e.code)
        assertEquals(1, t.requestedRooms.size)
        assertTrue(e.playerMessage.contains("saved rooms"))
        assertFalse(e.isRetryable)
    }

    @Test
    fun ownershipLossErrorReconnectsAndRejoins() = test {
        val t = transport()
        val room = join(t)
        val seen = events(room)
        t.sockets[0].deliver(Frames.error("NODE_UNAVAILABLE", fatal = true))
        t.sockets[0].end()
        eventually("reconnected after NODE_UNAVAILABLE") { t.sockets.size == 2 && room.connection.value == ConnectionState.Connected }
        settle()
        assertTrue(seen().contains("error NODE_UNAVAILABLE"))
        assertTrue(seen().contains("reconnected"))
        assertEquals(2, t.requestedRooms.size)
        assertEquals(1, t.openSockets.size)
        room.leave()
    }

    // ---- host changes, held seats and a room farther away (ADR 0069) --------------------------------------------------

    /** Everything but state and messages, in a short form. */
    private fun roster(room: Room): () -> List<String> {
        val seen = mutableListOf<String>()
        room.on { e ->
            when (e) {
                is RoomEvent.Join -> seen.add("join ${e.player.id}")
                is RoomEvent.Leave -> seen.add("leave ${e.playerId}")
                is RoomEvent.Host -> seen.add("host ${e.playerId}")
                is RoomEvent.Away -> seen.add("away ${e.player.id} ${e.player.away}")
                is RoomEvent.Back -> seen.add("back ${e.player.id} ${e.player.away}")
                is RoomEvent.Reconnecting -> seen.add("reconnecting")
                is RoomEvent.Reconnected -> seen.add("reconnected ${e.seatKept} ${e.awayMs} ${e.missedEvents}")
                is RoomEvent.Moved -> seen.add("moved ${e.code}")
                else -> Unit
            }
        }
        return { seen.toList() }
    }

    @Test
    fun hostChangesAreEventsHoweverTheyHappen() = test {
        val t = transport { Frames.welcome(host = "p_a", others = listOf("p_a" to emptyMap(), "p_b" to emptyMap())) }
        val room = join(t)
        val seen = roster(room)
        val s = t.sockets[0]
        s.deliver("""{"t":"left","player":"p_a","host":"p_b"}""")
        s.deliver("""{"t":"host","host":"p_b"}""") // told twice: no second event
        s.deliver("""{"t":"host","host":"p_me"}""")
        s.deliver("""{"t":"joined","player":{"id":"p_c","name":"C"},"host":"p_me"}""")
        settle()
        assertEquals(listOf("leave p_a", "host p_b", "host p_me", "join p_c"), seen())
        assertTrue(room.isHost)
        room.leave()
    }

    @Test
    fun awayAndBack() = test {
        val t = transport { Frames.welcome(others = listOf("p_a" to mapOf("hp" to 3))) }
        val room = join(t)
        val seen = roster(room)
        t.sockets[0].deliver("""{"t":"away","player":"p_a"}""")
        settle()
        assertEquals(true, room.player("p_a")?.away)
        assertEquals(3, room.player("p_a")?.state?.get("hp")?.int)
        t.sockets[0].deliver("""{"t":"back","player":"p_a"}""")
        settle()
        assertEquals(listOf("away p_a true", "back p_a false"), seen())
        room.leave()
    }

    @Test
    fun reconnectedSaysWhatWasMissed() = test {
        val a = listOf("p_a" to emptyMap<String, Any?>())
        val t = transport { n ->
            when (n) {
                1 -> Frames.welcome(others = a)
                2 -> Frames.welcome(host = "p_a", others = a, missed = mapOf("ms" to 1200, "events" to 4))
                else -> Frames.welcome(host = "p_a", others = a)
            }
        }
        val room = join(t)
        val seen = roster(room)
        t.sockets[0].end()
        eventually("back in the seat") { seen().size == 3 }
        assertEquals(listOf("reconnecting", "host p_a", "reconnected true 1200 4"), seen())
        t.sockets[1].end()
        eventually("in a new seat") { seen().last() == "reconnected false 0 0" }
        room.leave()
    }

    @Test
    fun aLonePlayerMovesToARoomWithSomebodyInIt() = test {
        val t = transport { n ->
            if (n == 1) {
                Frames.welcome(room = "HERE", shared = mapOf("round" to 1))
            } else {
                Frames.welcome(room = "THERE", host = "p_a", others = listOf("p_a" to emptyMap()))
            }
        }
        t.widenAfterSeconds = 10
        t.wider += listOf(WiderRoom(null, 10), WiderRoom("THERE", null))
        val room = join(t, room = null)
        val seen = roster(room)
        room.setMine("name" to "Ada")
        settle(19_000)
        assertEquals("HERE", room.code)
        eventually("moved") { room.connection.value == ConnectionState.Connected && room.code == "THERE" }
        assertEquals(listOf("HERE", "HERE"), t.askedWider)
        assertEquals(listOf("THERE"), t.movedTo)
        assertEquals("leave", t.sockets[0].sentJSON.last()["t"]?.string)
        assertEquals(Room.CLOSE_NORMAL, t.sockets[0].closeCode)
        assertEquals(listOf("moved THERE", "host p_a"), seen())
        // Their own state goes along, what was shared in the old room doesn't.
        assertEquals("Ada", room.me?.state?.get("name")?.string)
        assertTrue(room.shared.isEmpty())
        assertEquals(obj("name" to "Ada"), patches(t.sockets[1]).last())
        assertEquals(1, t.openSockets.size)
        settle(60_000)
        assertEquals(2, t.askedWider.size)
        room.leave()
    }

    @Test
    fun aFailedMoveKeepsTrying() = test {
        val t = transport { n ->
            if (n == 1) Frames.welcome(room = "HERE") else Frames.welcome(room = "THERE", host = "p_a", others = listOf("p_a" to emptyMap()))
        }
        t.widenAfterSeconds = 10
        t.wider += listOf(null, WiderRoom("THERE", null)) // the first question gets no answer
        val room = join(t, room = null)
        val seen = roster(room)
        t.ticketErrors.add(MultiplayerError("NODE_UNAVAILABLE", "m", "f"))
        eventually("moved") { seen().size == 4 }
        assertEquals(listOf("reconnecting", "moved THERE", "host p_a", "reconnected false 0 0"), seen())
        assertEquals(listOf("THERE", "THERE"), t.movedTo)
        room.leave()
    }

    @Test
    fun companyOrLeavingEndsTheSearch() = test {
        val t = transport()
        t.widenAfterSeconds = 10
        val room = join(t, room = null)
        t.sockets[0].deliver("""{"t":"joined","player":{"id":"p_c","name":"C"},"host":"p_me"}""")
        settle(30_000)
        assertTrue(t.askedWider.isEmpty())
        t.sockets[0].deliver("""{"t":"left","player":"p_c","host":"p_me"}""")
        settle(9_000)
        room.leave()
        settle(30_000)
        assertTrue(t.askedWider.isEmpty())
    }
}
