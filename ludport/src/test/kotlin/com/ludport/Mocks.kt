package com.ludport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.fail

/**
 * An in-process stand-in for POST /v1/join and the room server's WebSocket. Tests decide when each ticket and each
 * frame arrives, so races (late answers, failed sends, cancellation) play out the same way on every run. Socket
 * callbacks are posted to the main dispatcher, as OkHttp's are.
 */
internal class MockTransport : RoomTransport {
    /** Answer ticket requests at once. When false, requests wait until [answerTicket] or [failTicket]. */
    var autoTicket = true

    /** Errors for the next ticket requests, in order. */
    val ticketErrors = ArrayDeque<Throwable>()

    /** The game's `widenAfterSeconds`, as the join answer says it. */
    var widenAfterSeconds: Int? = null

    /** Answers for a lone player who asks for a room farther away, in order; then "ask again in a second". */
    val wider = ArrayDeque<WiderRoom?>()
    val askedWider = mutableListOf<String>()
    val movedTo = mutableListOf<String>()

    /** Called for every socket opened (for example to answer the hello). */
    var onOpen: ((MockSocket) -> Unit)? = null

    val requestedRooms = mutableListOf<String?>()
    val sockets = mutableListOf<MockSocket>()
    private val waiting = ArrayDeque<CompletableDeferred<Ticket>>()

    val pendingTickets: Int get() = waiting.size

    /** Sockets nobody has closed. */
    val openSockets: List<MockSocket> get() = sockets.filter { !it.isClosed }

    override suspend fun requestTicket(room: String?): Ticket {
        requestedRooms.add(room)
        ticketErrors.removeFirstOrNull()?.let { throw it }
        if (autoTicket) return ticket(room, widenAfterSeconds.takeIf { room == null })
        val d = CompletableDeferred<Ticket>()
        waiting.addLast(d)
        return d.await()
    }

    override suspend fun requestTicketMovingTo(room: String): Ticket {
        movedTo.add(room)
        return requestTicket(room)
    }

    override suspend fun findWider(room: String): WiderRoom? {
        askedWider.add(room)
        return if (wider.isEmpty()) WiderRoom(null, 1) else wider.removeFirst()
    }

    override fun openSocket(url: String, listener: SocketListener): RoomSocket {
        val s = MockSocket(listener)
        sockets.add(s)
        onOpen?.invoke(s)
        return s
    }

    /** Answers the oldest waiting ticket request. */
    fun answerTicket(room: String? = "R") {
        val d = waiting.removeFirstOrNull() ?: fail("no ticket request is waiting")
        d.complete(ticket(room))
    }

    fun failTicket(error: Throwable) {
        val d = waiting.removeFirstOrNull() ?: fail("no ticket request is waiting")
        d.completeExceptionally(error)
    }

    companion object {
        fun ticket(room: String?, widenAfterSeconds: Int? = null) =
            Ticket("tok", "wss://room.test/v1/ws", room, null, widenAfterSeconds)
    }
}

internal class MockSocket(private val listener: SocketListener) : RoomSocket {
    private val main = CoroutineScope(Dispatchers.Main)
    val sent = mutableListOf<ByteArray>()
    var closeCode: Int? = null
        private set
    var cancelled = false
        private set
    private var ended = false

    /** Sends fail (OkHttp's send returns false). */
    var failSends = false

    /** Called for every frame the room sends. */
    var onSend: ((JsonValue) -> Unit)? = null

    val isClosed: Boolean get() = closeCode != null || cancelled || ended
    val sentJSON: List<JsonValue> get() = sent.map(WireText::client)
    val helloSent: Boolean get() = sentJSON.firstOrNull()?.get("t")?.string == "hello"

    override fun send(frame: ByteArray): Boolean {
        if (isClosed) return false
        sent.add(frame)
        onSend?.invoke(WireText.client(frame))
        return !failSends
    }

    override fun close(code: Int) {
        if (isClosed) return
        closeCode = code
        main.launch { listener.onClosed("closed by the client ($code)") }
    }

    override fun cancel() {
        if (isClosed) return
        cancelled = true
        main.launch { listener.onClosed("cancelled") }
    }

    /** A message from the server, in JSON text (see [WireText]). */
    fun deliver(json: String) = deliver(WireText.server(json))

    fun deliver(frame: ByteArray) {
        main.launch { listener.onMessage(frame) }
    }

    /** The server or the network ends the connection. */
    fun end(reason: String = "connection lost") {
        if (ended) return
        ended = true
        main.launch { listener.onClosed(reason) }
    }
}

internal object Frames {
    val limits: Map<String, Any?> =
        mapOf("maxPlayers" to 8, "maxFrameBytes" to 16384, "maxMessagesPerSecond" to 30, "maxBytesPerSecond" to 8192, "maxStateBytes" to 16384)

    fun welcome(
        you: String = "p_me",
        room: String = "R",
        host: String = "p_me",
        mine: Map<String, Any?> = emptyMap(),
        others: List<Pair<String, Map<String, Any?>>> = emptyList(),
        shared: Map<String, Any?> = emptyMap(),
        limits: Map<String, Any?> = Frames.limits,
        missed: Map<String, Any?>? = null,
    ): String {
        val players = LinkedHashMap<String, Any?>()
        for ((id, state) in others) players[id] = mapOf("name" to id, "state" to state)
        players[you] = mapOf("name" to "Me", "state" to mine)
        return JsonValue.of(
            linkedMapOf(
                "t" to "welcome", "v" to 2, "you" to you, "room" to room, "mode" to "relay", "host" to host,
                "players" to players, "shared" to shared, "limits" to limits,
            ) + (missed?.let { mapOf("missed" to it) } ?: emptyMap()),
        ).toJson()
    }

    fun error(code: String, fatal: Boolean): String =
        """{"t":"error","code":"$code","message":"m","fix":"f","fatal":$fatal}"""
}

/** Runs queued work and lets a little virtual time pass, so anything that should not happen has had the chance. */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.settle(ms: Long = 50) {
    runCurrent()
    advanceTimeBy(ms)
    runCurrent()
}

/** Advances virtual time in small steps until [condition] holds (up to [timeoutMs] of virtual time). */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.eventually(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
    var waited = 0L
    runCurrent()
    while (!condition()) {
        if (waited > timeoutMs) fail("timed out waiting for: $what")
        advanceTimeBy(2)
        runCurrent()
        waited += 2
    }
}
