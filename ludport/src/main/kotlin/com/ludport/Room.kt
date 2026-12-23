package com.ludport

import androidx.annotation.MainThread
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToLong

/** A player in the room: [id], display [name] and their own [state]. */
public data class Player(
    val id: String,
    val name: String,
    val state: JsonObject,
    /** Their connection dropped and the seat is held for them (the game's setting `holdSeatSeconds`). */
    val away: Boolean = false,
)

/** A one-off event from another player (`room.send`). */
public data class Message(val from: String, val type: String, val data: JsonValue)

/** The room's limits, from the server. */
public data class Limits(
    val maxPlayers: Int,
    val maxFrameBytes: Int,
    val maxMessagesPerSecond: Int,
    val maxBytesPerSecond: Int?,
    val maxStateBytes: Int?,
)

/** The region hosting a room, for example `Region("us", "USA")`. */
public data class Region(val id: String, val name: String)

public enum class ConnectionState {
    Connecting,
    Connected,

    /** Lost the connection and joining again; show players a short "Reconnecting…". */
    Reconnecting,

    /** Closed while the app is in the background; joins again when it comes back. */
    Suspended,

    /** Left, or stopped after an error that joining again cannot fix. */
    Closed,
}

/** Everything a room tells the game. Listen with `room.on { event -> … }` or collect `room.events()`. */
public sealed class RoomEvent {
    /** Anything changed (players, their state, shared state, host). */
    public data object State : RoomEvent()

    public data class Join(val player: Player) : RoomEvent()

    /** A player left (their id). */
    public data class Leave(val playerId: String) : RoomEvent()

    /** The room has a new host (their id), whatever the reason. "" while nobody can be one. */
    public data class Host(val playerId: String) : RoomEvent()

    /** A player's connection dropped and the seat is held for them: [Back] or [Leave] follows. */
    public data class Away(val player: Player) : RoomEvent()

    public data class Back(val player: Player) : RoomEvent()

    public data class Message(val message: com.ludport.Message) : RoomEvent()

    /** A notice (`RATE_LIMITED`…) or a fatal error. Show `playerMessage` to players, `message` and `fix` to developers. */
    public data class Error(val error: MultiplayerError) : RoomEvent()

    /** Connection lost; joining again (attempt number, from 1). */
    public data class Reconnecting(val attempt: Int) : RoomEvent()

    /** Connected again, with what this player missed while the connection was gone. */
    public data class Reconnected(
        /**
         * They kept their seat, so nobody saw them leave. False when the others got [Leave] and [Join]: the game holds no
         * seats (its setting `holdSeatSeconds`), or they were gone for longer.
         */
        val seatKept: Boolean,
        /** How long the others saw them away, in ms; 0 when the server hadn't noticed the dropout yet. */
        val awayMs: Int,
        /**
         * How many events (`send`) went by while they were away. Events are never sent again. `players` and `shared` are
         * up to date, so keep anything a returning player must know there.
         */
        val missedEvents: Int,
    ) : RoomEvent()

    /**
     * The player was alone for the game's `widenAfterSeconds` and is now in another room with somebody in it, maybe in a
     * region farther away. `code`, `region`, `players` and `shared` are the new room's; their own state came along.
     */
    public data class Moved(val code: String, val region: Region?) : RoomEvent()

    /** The room is closed for good (`leave()`, or an error that joining again cannot fix). */
    public data object Closed : RoomEvent()
}

/** Counts of what a room sent and received (no payloads). Two readings make a [TrafficWindow]. */
public data class TrafficCounts(
    /** When this reading was taken (milliseconds, `System.currentTimeMillis()`). */
    val at: Long = System.currentTimeMillis(),
    /** Game messages sent: setMine, setShared, send and leave (the join handshake is not counted). */
    val sentMessages: Int = 0,
    val sentBytes: Long = 0,
    /** setMine patches sent that changed nothing; stays 0 except after the server refused a frame. */
    val unchangedMine: Int = 0,
    val receivedMessages: Int = 0,
    val receivedBytes: Long = 0,
    /** Times the connection was lost and opened again. */
    val reconnects: Int = 0,
)

/** Rates between two `traffic()` readings, in the shape `run_multiplayer_test` mode `efficiency` expects. */
public class TrafficWindow(before: TrafficCounts, after: TrafficCounts) {
    public val windowMs: Long = max(1L, after.at - before.at)
    public val messagesOutPerSec: Double = perSec((after.sentMessages - before.sentMessages).toDouble())
    public val bytesOutPerSec: Double = perSec((after.sentBytes - before.sentBytes).toDouble())
    public val repeatedUnchangedCount: Int = after.unchangedMine - before.unchangedMine
    public val messagesInPerSec: Double = perSec((after.receivedMessages - before.receivedMessages).toDouble())
    public val bytesInPerSec: Double = perSec((after.receivedBytes - before.receivedBytes).toDouble())
    public val reconnects: Int = after.reconnects - before.reconnects

    private fun perSec(n: Double): Double = (n * 1000 * 100 / windowMs).roundToLong() / 100.0

    override fun toString(): String =
        "TrafficWindow(windowMs=$windowMs, messagesOutPerSec=$messagesOutPerSec, bytesOutPerSec=$bytesOutPerSec, " +
            "repeatedUnchangedCount=$repeatedUnchangedCount, messagesInPerSec=$messagesInPerSec, " +
            "bytesInPerSec=$bytesInPerSec, reconnects=$reconnects)"
}

/** Stops a listener added with `room.on`. */
public fun interface Subscription {
    public fun cancel()
}

/**
 * A joined room. Read and change it on the main thread: its state changes and its callbacks happen there, so you can
 * read it from Views, Compose and game code running on the main thread. Calling a method from another thread throws
 * [IllegalStateException].
 */
public class Room internal constructor(
    private val transport: RoomTransport,
    updateHz: Double?,
    private val sendTimes: Boolean = false,
) {
    /** Your player id. */
    public var myId: String = ""
        private set

    /** Room code; share it so friends can join the same room with `join(room = code)`. */
    public var code: String = ""
        private set

    /** Player id of the host (the first player; the next one takes over if the host leaves). */
    public var host: String = ""
        private set

    /** State shared by the whole room (round, timer, seed…). Change it with [setShared]. */
    public var shared: JsonObject = emptyMap()
        private set

    public var limits: Limits? = null
        private set

    /** The big world players build together, in games with the setting `map`; null in others. */
    public var map: RoomMap? = null
        private set

    /** The region hosting this room. */
    public var region: Region? = null
        private set

    private val connectionFlow = MutableStateFlow(ConnectionState.Connecting)

    /** The connection's state; collect it to show "Reconnecting…". */
    public val connection: StateFlow<ConnectionState> = connectionFlow.asStateFlow()

    /** Everyone in the room, including you, in join order. */
    public val players: List<Player> get() = order.mapNotNull { byId[it] }

    /** Everyone except you. */
    public val others: List<Player> get() = players.filter { it.id != myId }

    /** Your own player, or null before joining. */
    public val me: Player? get() = byId[myId]

    /** One player by id. */
    public fun player(id: String): Player? = byId[id]

    /** True when you are the host. */
    public val isHost: Boolean get() = myId.isNotEmpty() && host == myId

    private val interval: Double = updateHz?.let { 1 / it } ?: 0.0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var order: List<String> = emptyList()

    /** Player ids by the number that stands for them in this connection's frames. */
    private val numbers = HashMap<Int, String>()
    private var byId: Map<String, Player> = emptyMap()

    private class Pending(val id: Int, val continuation: CancellableContinuation<Unit>, val timer: Job)

    private class Restore(val mine: JsonObject, val shared: JsonObject)

    private var socket: RoomSocket? = null

    /** The current connection attempt; anything carrying an older id is stale. */
    private var attemptId = 0

    /** The attempt waiting for its welcome, if any. */
    private var pending: Pending? = null
    private var connected = false
    private var closedByUser = false
    private var suspended = false
    private var attempts = 0
    private var reconnectNow = false
    private var reconnectJob: Job? = null
    private var reconnectToken = 0
    private var stableJob: Job? = null
    private var restore: Restore? = null

    /** What the last welcome said this player missed. */
    private var missed = RoomEvent.Reconnected(seatKept = false, awayMs = 0, missedEvents = 0)

    /** How many seconds to be alone before looking for a room farther away; 0 for never. */
    private var widenAfter = 0
    private var aloneJob: Job? = null

    /** On the way to a room farther away. */
    private var moving = false
    private val outbox = ArrayDeque<ByteArray>()
    private var drainJob: Job? = null
    private var mapJob: Job? = null
    private var budget = SendBudget()

    private var staged: JsonObject = emptyMap()
    private var lastSentMine: SentState = emptyMap()
    private var uncertainDeletions = false
    private var flushJob: Job? = null
    private var counts = TrafficCounts()

    /** Recent movement of the other players, for [smoothed]. */
    private val tracks = HashMap<String, Track>()

    /** The same for players who send times, for [SmoothOptions.now]. */
    private val aheads = HashMap<String, Ahead>()
    private val roomClock = RoomClock()
    private var clockJob: Job? = null

    /** With [sendTimes]: when your newest values were set, and when the ones that went out last were (ms of [clock]). */
    private var mineSetAt = 0.0
    private var stampedAt = 0.0

    /** The others know that you stand still: your newest values went out twice, with two times. */
    private var atRest = true
    private var restJob: Job? = null

    /** startIn() before the room's time is known: how long, and when it was asked. */
    private var startAsked: Pair<Double, Double>? = null

    private var nextHandlerId = 0
    private val handlers = LinkedHashMap<Int, (RoomEvent) -> Unit>()
    private var lifecycleObserver: LifecycleEventObserver? = null

    // For tests.
    internal var backoff = Backoff()
    internal var clock: () -> Double = { System.nanoTime() / 1e9 }
    internal var helloTimeout = 15.0

    /** How long a connection must stay up before the reconnect backoff starts again from the first step. */
    internal var stablePeriod = 10.0

    /** Calls to connect() that have not returned (tests check none is left hanging). */
    internal var connectsInFlight = 0
        private set

    init {
        if (sendTimes) roomClock.want()
    }

    // ---- events -----------------------------------------------------------------------------------------------------

    /** Calls [handler] for every event until the subscription is cancelled. */
    @MainThread
    public fun on(handler: (RoomEvent) -> Unit): Subscription {
        Threading.checkMain("room.on")
        val id = nextHandlerId++
        handlers[id] = handler
        return Subscription { handlers.remove(id) }
    }

    /** Called when anything changed. */
    @MainThread
    public fun onState(fn: () -> Unit): Subscription = on { if (it is RoomEvent.State) fn() }

    /** Called when a player joins. */
    @MainThread
    public fun onJoin(fn: (Player) -> Unit): Subscription = on { if (it is RoomEvent.Join) fn(it.player) }

    /** Called with the id of a player who left. */
    @MainThread
    public fun onLeave(fn: (String) -> Unit): Subscription = on { if (it is RoomEvent.Leave) fn(it.playerId) }

    /** Called with the id of the new host. */
    @MainThread
    public fun onHost(fn: (String) -> Unit): Subscription = on { if (it is RoomEvent.Host) fn(it.playerId) }

    /** Called for every event another player sends. */
    @MainThread
    public fun onMessage(fn: (Message) -> Unit): Subscription = on { if (it is RoomEvent.Message) fn(it.message) }

    /** Called for notices and errors. */
    @MainThread
    public fun onError(fn: (MultiplayerError) -> Unit): Subscription = on { if (it is RoomEvent.Error) fn(it.error) }

    /**
     * Every event from when collection starts, delivered on the main thread; the flow completes when the room closes.
     * If the collector falls behind by more than 256 events, the oldest are dropped.
     */
    public fun events(): Flow<RoomEvent> =
        callbackFlow {
            val closedAlready = connectionFlow.value == ConnectionState.Closed
            val sub = if (closedAlready) null else on { e ->
                trySend(e)
                if (e is RoomEvent.Closed) channel.close()
            }
            if (closedAlready) channel.close()
            awaitClose { sub?.cancel() }
        }.buffer(256, BufferOverflow.DROP_OLDEST).flowOn(Dispatchers.Main)

    private fun emit(event: RoomEvent) {
        for (h in handlers.values.toList()) h(event)
    }

    private fun setConnection(state: ConnectionState) {
        connectionFlow.value = state
    }

    // ---- state and events -------------------------------------------------------------------------------------------

    /**
     * Merges a patch into your own state (null removes a key). Only keys whose value changed are sent; with `updateHz`
     * changes are combined and sent at most that often. Call it when your state changes, not every frame. A change too
     * big for one message is split over several; a single value too big for any message, or a number that isn't one (NaN,
     * infinity), is not sent and is reported as an [RoomEvent.Error]. Values: as in [JsonValue.of].
     */
    @MainThread
    public fun setMine(patch: Map<String, Any?>) {
        Threading.checkMain("room.setMine")
        mineSetAt = nowMs()
        val p = JsonValue.objectOf(patch)
        byId[myId]?.let { mine -> byId = byId + (myId to mine.copy(state = StatePatch.merge(mine.state, p))) }
        val combined = StatePatch.diffAgainstSent(staged, p, lastSentMine, uncertainDeletions)
        if (combined.isEmpty() && mineSetAt - stampedAt >= max(REST_AFTER_MS, 1500 * interval)) {
            staged = emptyMap()
            sendRest()
        }
        if (interval == 0.0) {
            if (combined.isNotEmpty()) sendMine(combined)
            return
        }
        if (combined.isEmpty()) {
            staged = emptyMap()
            flushJob?.cancel()
            flushJob = null
            return
        }
        staged = combined
        if (flushJob == null) {
            flushJob = scope.launch {
                delay((interval * 1000).roundToLong())
                flushJob = null
                flushMine()
            }
        }
    }

    /** `setMine("x" to 10, "y" to 20)`. */
    @MainThread
    public fun setMine(vararg changes: Pair<String, Any?>): Unit = setMine(changes.toMap())

    /** Merges a patch into the state shared by the whole room (null removes a key; subject to the game's write rules). */
    @MainThread
    public fun setShared(patch: Map<String, Any?>) {
        Threading.checkMain("room.setShared")
        val p = JsonValue.objectOf(patch)
        flushMine()
        shared = StatePatch.merge(shared, p)
        sendSet("shared", p)
    }

    /**
     * Another player's state for drawing this frame: its numbers move smoothly between updates instead of jumping. Call it
     * every frame. See [SmoothOptions]; for cars, join with `sendTimes` and pass `SmoothOptions(now = true)`.
     */
    @MainThread
    public fun smoothed(player: Player, options: SmoothOptions = SmoothOptions()): JsonObject {
        Threading.checkMain("room.smoothed")
        val state = byId[player.id]?.state ?: return emptyMap()
        val ahead = if (options.now) aheads[player.id] else null
        if (ahead != null) {
            wantClock()
            roomClock.at(nowMs())?.let { now -> ahead.read(state, now, options)?.let { return it } }
        }
        return tracks[player.id]?.read(state, nowMs(), options) ?: state
    }

    /**
     * The room's time: milliseconds since the room opened, the same on every device within a few hundredths of a second.
     * For lap times and anything that happens everywhere at once. 0 until it is measured, a moment after the first use.
     */
    @get:MainThread
    public val time: Double
        get() {
            Threading.checkMain("room.time")
            wantClock()
            return roomClock.at(nowMs()) ?: 0.0
        }

    /**
     * How long a message takes to the game server and back, in milliseconds: the middle one of the last few measurements.
     * null until it is measured, a moment after the first use. Others don't see it; to show everyone's, let each player
     * share their own now and then: `setMine("ping" to room.ping)`.
     */
    @get:MainThread
    public val ping: Int?
        get() {
            Threading.checkMain("room.ping")
            val start = !roomClock.wanted
            roomClock.wantPing()
            if (start) runClock()
            return roomClock.ping
        }

    /**
     * Everyone in the room starts at the same moment, [ms] from now (10 minutes at most); show it with [untilStart]. One
     * player calls it, normally the host. Players who join later see it too. null takes the start away.
     */
    @MainThread
    public fun startIn(ms: Long?) {
        Threading.checkMain("room.startIn")
        if (ms == null) {
            startAsked = null
            setShared(RoomClock.START_KEY to null)
            roomClock.sharedChanged(jsonObjectOf(RoomClock.START_KEY to null), nowMs())
            return
        }
        startAsked = ms.toDouble().coerceIn(0.0, RoomClock.LONGEST_START) to nowMs()
        wantClock()
        setStartWhenKnown()
    }

    /**
     * Milliseconds until the start that [startIn] set: count down while it is above 0, race once it is not (it goes on below
     * 0, so -5000 is five seconds into the race). null when no start is set.
     */
    @get:MainThread
    public val untilStart: Double?
        get() {
            Threading.checkMain("room.untilStart")
            return roomClock.untilStart(nowMs())
        }

    /** `setShared("round" to 2)`. */
    @MainThread
    public fun setShared(vararg changes: Pair<String, Any?>): Unit = setShared(changes.toMap())

    /** Sends a one-off event to everyone else, or to one player with [to]. [data]: as in [JsonValue.of]. */
    @MainThread
    public fun send(type: String, data: Any? = null, to: String? = null) {
        Threading.checkMain("room.send")
        val d = JsonValue.of(data)
        flushMine()
        val number = if (to == "host") Wire.HOST else numbers.entries.firstOrNull { it.value == to }?.key
        raw("send(\"$type\")") {
            if (to == null || number != null) {
                Wire.send(type, d, number)
            } else {
                Wire.request(jsonObjectOf("t" to "send", "to" to to, "type" to type, "data" to d))
            }
        }
    }

    /** Leaves the room: disconnects, cancels any pending reconnect and completes the event flows. */
    @MainThread
    public fun leave() {
        Threading.checkMain("room.leave")
        if (closedByUser) return
        flushMine(send = false)
        outbox.clear()
        raw("leave") { Wire.request(jsonObjectOf("t" to "leave")) }
        close()
    }

    /** Counts of messages and bytes since join; see [TrafficWindow]. */
    public fun traffic(): TrafficCounts = counts.copy(at = System.currentTimeMillis())

    /**
     * Closes the connection without leaving for good (what the app does in the background). [resume] joins the same
     * room again. Called for you when the app goes to the background, unless `handlesAppLifecycle` was false.
     */
    @MainThread
    public fun suspend() {
        Threading.checkMain("room.suspend")
        if (closedByUser || suspended) return
        flushMine()
        suspended = true
        stopReconnecting()
        if (restore == null) restore = Restore(me?.state ?: emptyMap(), shared)
        endAttempt(MultiplayerError.closedByCaller(), CLOSE_GOING_AWAY)
        setConnection(ConnectionState.Suspended)
        emit(RoomEvent.State)
    }

    /** Joins the same room again after [suspend]. */
    @MainThread
    public fun resume() {
        Threading.checkMain("room.resume")
        if (!suspended || closedByUser) return
        suspended = false
        setConnection(ConnectionState.Reconnecting)
        emit(RoomEvent.State)
        startReconnect(0.0)
    }

    /** For tests and the device check app: drops the socket without a close frame, like a lost network. */
    @MainThread
    public fun simulateNetworkDrop() {
        socket?.cancel()
    }

    // ---- connection -------------------------------------------------------------------------------------------------
    //
    // One connection attempt at a time. Each attempt (ticket request, socket, hello, welcome) has an id; starting
    // another attempt, suspend(), leave() and coroutine cancellation end the current one, so answers, socket callbacks
    // and timeouts that belong to an ended attempt are ignored. The caller waiting on an attempt is resumed exactly
    // once. At most one reconnect job exists; a newer one replaces it.

    internal companion object {
        const val CLOSE_NORMAL = 1000
        const val CLOSE_GOING_AWAY = 1001

        /** When asking for a room farther away got no answer, how many seconds until the next try. */
        const val WIDER_RETRY_SECONDS = 30
        /** With sendTimes: values that stay the same this long mean the player stands still. */
        const val REST_AFTER_MS = 60.0

        /**
         * How long to wait before each retry of a join that answered WORLD_UNAVAILABLE (kept worlds, ADR 0044):
         * three more tries after 1, 2 and 3 seconds, then the error is reported to the game. Same as the JS SDK.
         */
        internal val WORLD_UNAVAILABLE_DELAYS_MS: List<Long> = listOf(1000L, 2000L, 3000L)

        /**
         * The first join of a room (Client.join, and tests with a mock transport). Runs on the main thread. A kept
         * world that can't open this moment answers WORLD_UNAVAILABLE: nothing was opened, the stored world is safe
         * and the room opens again shortly, so the whole join is retried after 1, 2 and 3 seconds first.
         */
        suspend fun join(
            transport: RoomTransport,
            room: String?,
            updateHz: Double?,
            worldRetryDelaysMs: List<Long> = WORLD_UNAVAILABLE_DELAYS_MS,
            sendTimes: Boolean = false,
            configure: (Room) -> Unit = {},
        ): Room {
            var attempt = 0
            while (true) {
                val r = Room(transport, updateHz, sendTimes)
                configure(r)
                try {
                    r.connect(room)
                    currentCoroutineContext().ensureActive()
                    return r
                } catch (e: Throwable) {
                    r.discard()
                    if (e is CancellationException) throw e
                    val err = MultiplayerError.network(e)
                    if (err.code == "WORLD_UNAVAILABLE" && attempt < worldRetryDelaysMs.size) {
                        val wait = worldRetryDelaysMs[attempt]
                        attempt++
                        if (wait > 0) delay(wait)
                        currentCoroutineContext().ensureActive()
                        continue
                    }
                    throw err
                }
            }
        }

        fun list(keys: List<String>): String = keys.joinToString(", ") { "\"$it\"" }
    }

    internal suspend fun connect(requested: String?) {
        connectsInFlight++
        try {
            currentCoroutineContext().ensureActive()
            if (closedByUser || suspended) throw MultiplayerError.closedByCaller()
            endAttempt(MultiplayerError.closedByCaller())
            val id = attemptId
            flushMine(send = false)
            val ticket =
                if (moving) transport.requestTicketMovingTo(code) else transport.requestTicket(requested ?: code.ifEmpty { null })
            // The answer may come after suspend(), leave(), cancellation or a newer attempt: then it is not used.
            currentCoroutineContext().ensureActive()
            if (id != attemptId || closedByUser || suspended) throw MultiplayerError.closedByCaller()
            ticket.region?.let { region = it }
            // Only the first join says so: later ones name the room.
            ticket.widenAfterSeconds?.let { widenAfter = it }
            numbers.clear()
            val hello = Wire.request(jsonObjectOf("t" to "hello", "v" to Ludport.PROTOCOL_VERSION, "token" to ticket.token))
            val timeout = helloTimeout
            suspendCancellableCoroutine { cont ->
                val timer = scope.launch {
                    delay((timeout * 1000).roundToLong())
                    attemptFailed(
                        id,
                        MultiplayerError("HELLO_TIMEOUT", "No answer from the room server within ${timeout.toInt()} seconds.", "Retry shortly."),
                    )
                }
                pending = Pending(id, cont, timer)
                cont.invokeOnCancellation { scope.launch { attemptFailed(id, CancellationException("join cancelled")) } }
                val s = transport.openSocket(ticket.wsUrl, listenerFor(id))
                socket = s
                if (!s.send(hello)) attemptFailed(id, MultiplayerError.network(IOException("could not send the hello")))
            }
        } finally {
            connectsInFlight--
        }
    }

    private fun listenerFor(id: Int) = object : SocketListener {
        override fun onMessage(frame: ByteArray) {
            if (id == attemptId) receive(frame)
        }

        override fun onClosed(reason: String) {
            attemptFailed(id, MultiplayerError("NODE_UNAVAILABLE", "The connection to the room server closed ($reason).", "Retry shortly."))
        }
    }

    /**
     * Ends the current attempt: closes its socket, drops queued frames and resumes a caller waiting for its welcome with
     * [error]. Everything that still carries the old attempt id is ignored from now on.
     */
    private fun endAttempt(error: Throwable, closeCode: Int = CLOSE_GOING_AWAY) {
        attemptId++
        connected = false
        stopWidening()
        roomClock.lost()
        clockJob?.cancel()
        restJob?.cancel()
        stableJob?.cancel()
        stableJob = null
        drainJob?.cancel()
        drainJob = null
        mapJob?.cancel()
        mapJob = null
        outbox.clear()
        socket?.close(closeCode)
        socket = null
        pending?.let { p ->
            pending = null
            p.timer.cancel()
            if (p.continuation.isActive) p.continuation.resumeWithException(error)
        }
    }

    /**
     * The attempt [id] failed (no welcome, a send failed, the socket closed). Before the welcome the waiting connect()
     * throws and its caller decides; after it, the room reconnects. Repeated reports count once.
     */
    private fun attemptFailed(id: Int, error: Throwable) {
        if (id != attemptId) return
        if (pending != null) {
            endAttempt(error)
            return
        }
        if (socket == null && !connected) return
        if (connected) lastSentMine = StatePatch.uncertain(lastSentMine, byId[myId]?.state)
        endAttempt(error)
        scheduleReconnect()
    }

    private fun close() {
        closedByUser = true
        stopReconnecting()
        flushJob?.cancel()
        flushJob = null
        endAttempt(MultiplayerError.closedByCaller(), CLOSE_NORMAL)
        stopObservingAppLifecycle()
        setConnection(ConnectionState.Closed)
        emit(RoomEvent.Closed)
        handlers.clear()
        scope.cancel()
    }

    /** A room whose first join failed: no events, nothing left running. */
    internal fun discard() {
        closedByUser = true
        stopReconnecting()
        flushJob?.cancel()
        flushJob = null
        endAttempt(MultiplayerError.closedByCaller())
        setConnection(ConnectionState.Closed)
        scope.cancel()
    }

    private fun stopReconnecting() {
        reconnectToken++
        reconnectJob?.cancel()
        reconnectJob = null
    }

    private fun scheduleReconnect() {
        if (closedByUser || suspended) return
        attempts++
        counts = counts.copy(reconnects = counts.reconnects + 1)
        if (restore == null) restore = Restore(me?.state ?: emptyMap(), shared)
        val delaySeconds = if (reconnectNow) 0.0 else backoff.delay(attempts)
        reconnectNow = false
        setConnection(ConnectionState.Reconnecting)
        emit(RoomEvent.Reconnecting(attempts))
        emit(RoomEvent.State)
        startReconnect(delaySeconds)
    }

    /** Starts the one reconnect job, replacing any earlier one. */
    private fun startReconnect(delaySeconds: Double, moving: Boolean = false) {
        stopReconnecting()
        val token = reconnectToken
        reconnectJob = scope.launch {
            if (delaySeconds > 0) delay((delaySeconds * 1000).roundToLong())
            if (token == reconnectToken) attemptReconnect(token, moving)
        }
    }

    /** [moving]: the first try to reach a room farther away, which is no reconnect to the game. */
    private suspend fun attemptReconnect(token: Int, moving: Boolean) {
        if (closedByUser || suspended) return
        try {
            connect(null)
            if (token != reconnectToken) return
            reconnectJob = null
            if (!moving) emit(missed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Ended by suspend(), leave() or a newer attempt: whoever ended it is in charge now.
            if (token != reconnectToken || closedByUser || suspended) return
            reconnectJob = null
            val err = MultiplayerError.network(e)
            if (!err.isRetryable) {
                emit(RoomEvent.Error(err))
                close()
            } else {
                scheduleReconnect()
            }
        }
    }

    /** Suspends in the background and resumes in the foreground (ProcessLifecycleOwner ON_STOP / ON_START). */
    internal fun observeAppLifecycle() {
        if (closedByUser || lifecycleObserver != null) return
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> suspend()
                Lifecycle.Event.ON_START -> resume()
                else -> Unit
            }
        }
        lifecycleObserver = observer
        ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
    }

    private fun stopObservingAppLifecycle() {
        val observer = lifecycleObserver ?: return
        lifecycleObserver = null
        ProcessLifecycleOwner.get().lifecycle.removeObserver(observer)
    }

    // ---- a player who is alone --------------------------------------------------------------------------------------

    private fun stopWidening() {
        aloneJob?.cancel()
        aloneJob = null
    }

    /** Starts or stops the wait for company, after every change to who is in the room. */
    private fun watchAlone(afterSeconds: Int = widenAfter) {
        if (widenAfter == 0 || !connected || byId.size != 1) return stopWidening()
        if (aloneJob != null) return
        aloneJob = scope.launch {
            delay(afterSeconds * 1000L)
            val answer = transport.findWider(code)
            // Cancelled when somebody came meanwhile, or when this connection is over.
            currentCoroutineContext().ensureActive()
            aloneJob = null
            val room = answer?.room
            if (room != null) {
                moveTo(room)
            } else if (answer == null || answer.askAgainSeconds != null) {
                watchAlone(answer?.askAgainSeconds ?: WIDER_RETRY_SECONDS)
            }
        }
    }

    /** Leaves this room, where nobody else is, for one with somebody in it. */
    private fun moveTo(room: String) {
        flushMine()
        outbox.clear()
        raw("leave") { Wire.request(jsonObjectOf("t" to "leave")) }
        endAttempt(MultiplayerError.closedByCaller(), CLOSE_NORMAL)
        code = room
        moving = true
        roomClock.forget()
        setConnection(ConnectionState.Connecting)
        emit(RoomEvent.State)
        startReconnect(0.0, moving = true)
    }

    // ---- sending ----------------------------------------------------------------------------------------------------
    //
    // Every frame is checked against limits.maxFrameBytes before it goes out, so the server never has to close the
    // connection with FRAME_TOO_LARGE. State patches are split into as many frames as needed. Frames that restore state
    // after a reconnect are paced to the server's message and byte rates; anything sent while they wait queues behind
    // them, so the server sees changes in the order they were made.

    private val frameLimit: Int get() = limits?.maxFrameBytes?.takeIf { it > 0 } ?: 16_384
    private val canSend: Boolean get() = connected && socket != null

    private fun flushMine(send: Boolean = true) {
        flushJob?.cancel()
        flushJob = null
        val patch = staged
        staged = emptyMap()
        if (send && patch.isNotEmpty()) sendMine(patch)
    }

    private fun sendMine(patch: JsonObject, paced: Boolean = false) {
        val unchanged = !uncertainDeletions && StatePatch.sameAsSent(patch, lastSentMine)
        val time = if (sendTimes && roomClock.ready) roomClock.at(mineSetAt) else null
        val sent = sendSet("me", if (time == null) patch else patch + stamp(time), paced) - Ahead.TIME_KEY
        if (sent.isEmpty()) return
        if (time != null) {
            stampedAt = mineSetAt
            atRest = false
            // For a game that calls setMine() only when something changed.
            restIn(max(2 * REST_AFTER_MS, 2500 * interval))
        }
        if (unchanged) counts = counts.copy(unchangedMine = counts.unchangedMine + 1)
        lastSentMine = StatePatch.mergeSent(lastSentMine, sent)
    }

    private fun stamp(time: Double): JsonObject = jsonObjectOf(Ahead.TIME_KEY to time.roundToLong())

    private fun restIn(ms: Double) {
        restJob?.cancel()
        restJob = scope.launch {
            delay(ms.roundToLong())
            while (!atRest && connected) {
                sendRest()
                delay(500) // right after a reconnect the time isn't measured yet
            }
        }
    }

    /** Your values didn't change for a moment: says so once, or the others would carry your last movement on. */
    private fun sendRest() {
        if (atRest || staged.isNotEmpty() || !roomClock.ready) return
        val time = roomClock.at(nowMs()) ?: return
        atRest = true
        sendSet("me", stamp(time))
    }

    // ---- the room's time ----

    private fun nowMs(): Double = clock() * 1000

    private fun wantClock() {
        if (roomClock.wanted) return
        roomClock.want()
        runClock()
    }

    /** Keeps asking for the room's time while this connection lasts. Called again when the next time to ask changes. */
    private fun runClock() {
        clockJob?.cancel()
        if (!roomClock.wanted || !connected) return
        clockJob = scope.launch {
            while (connected) {
                roomClock.poll(nowMs(), ::pingClock)
                delay(max(1L, ceil(roomClock.nextAt - nowMs()).toLong()))
            }
        }
    }

    private fun pingClock(n: Int): Boolean {
        val s = socket ?: return false
        val ping = Wire.request(jsonObjectOf("t" to "ping", "n" to n))
        if (budget.wait(ping.size, clock()) > 0) return false
        budget.spend(ping.size, clock())
        return s.send(ping)
    }

    private fun setStartWhenKnown() {
        val (wait, asked) = startAsked ?: return
        val now = nowMs()
        val time = roomClock.at(now) ?: return
        startAsked = null
        val start = jsonObjectOf(RoomClock.START_KEY to jsonObjectOf("at" to (time + asked + wait - now).roundToLong(), "in" to wait.roundToLong()))
        setShared(start)
        roomClock.sharedChanged(start, now)
    }

    private fun track(id: String, state: JsonObject, patch: JsonObject) {
        if (id == myId) return
        val now = nowMs()
        patch[Ahead.TIME_KEY]?.double?.let { t ->
            wantClock() // somebody sends times, so this game needs the clock
            aheads.getOrPut(id) { Ahead() }.push(state, t, roomClock.at(now) ?: t)
        }
        tracks.getOrPut(id) { Track() }.push(state, now)
    }

    /** Sends a `set` patch in as few frames as fit the frame limit. Returns the part that was sent. */
    private fun sendSet(scope: String, patch: JsonObject, paced: Boolean = false): JsonObject {
        if (!canSend || patch.isEmpty()) return emptyMap()
        val limit = frameLimit
        val base = 4 // the kind of message and how many keys
        val chunks = ArrayList<JsonObject>()
        var current = LinkedHashMap<String, JsonValue>()
        var size = base
        val notFinite = ArrayList<String>()
        val tooBig = ArrayList<String>()
        for ((key, value) in patch) {
            val cost = try {
                Wire.entrySize(key, value)
            } catch (_: Wire.Refused.NotFinite) {
                notFinite.add(key)
                continue
            } catch (_: Wire.Refused) {
                tooBig.add(key)
                continue
            }
            if (base + cost > limit) {
                tooBig.add(key)
                continue
            }
            if (current.isNotEmpty() && size + cost > limit) {
                chunks.add(current)
                current = LinkedHashMap()
                size = base
            }
            size += cost
            current[key] = value
        }
        if (current.isNotEmpty()) chunks.add(current)
        val what = if (scope == "me") "setMine" else "setShared"
        if (notFinite.isNotEmpty()) report(Wire.Refused.NotFinite(), "$what key ${list(notFinite)}")
        if (tooBig.isNotEmpty()) report(Wire.Refused.TooBig(), "$what key ${list(tooBig)}")
        val sent = LinkedHashMap<String, JsonValue>()
        for (chunk in chunks) if (raw(what, paced) { Wire.set(scope, chunk) }) sent.putAll(chunk)
        return sent
    }

    /** Sends one frame, or queues it behind paced frames. False when not connected or the frame can't be sent. */
    private fun raw(what: String, paced: Boolean = false, encode: () -> ByteArray): Boolean {
        if (!canSend) return false
        val frame = try {
            encode()
        } catch (e: Wire.Refused) {
            report(e, what)
            return false
        }
        if (frame.size > frameLimit) {
            report(Wire.Refused.TooBig(), what)
            return false
        }
        if (paced || outbox.isNotEmpty()) {
            outbox.addLast(frame)
            drain()
        } else {
            transmit(frame)
        }
        return true
    }

    private fun transmit(frame: ByteArray) {
        val n = frame.size
        budget.spend(n, clock())
        counts = counts.copy(sentMessages = counts.sentMessages + 1, sentBytes = counts.sentBytes + n)
        val s = socket ?: return
        if (!s.send(frame)) attemptFailed(attemptId, MultiplayerError.network(IOException("the message could not be sent")))
    }

    /** Sends queued frames as fast as the server's rates allow. */
    private fun drain() {
        if (drainJob != null) return
        while (outbox.isNotEmpty()) {
            val head = outbox.first()
            val wait = budget.wait(head.size, clock())
            if (wait > 0) {
                val id = attemptId
                drainJob = scope.launch {
                    delay(max(1L, (wait * 1000).roundToLong()))
                    if (id != attemptId) return@launch
                    drainJob = null
                    drain()
                }
                return
            }
            outbox.removeFirst()
            transmit(head)
            if (!canSend) return
        }
    }

    /** Sends the map's messages soon, so what the game changes at one moment goes out together. */
    private fun sendMap(afterSeconds: Double = 0.0) {
        if (mapJob != null || !canSend) return
        mapJob = scope.launch {
            delay(ceil(afterSeconds * 1000).toLong())
            mapJob = null
            sendMapNow()
        }
    }

    private fun sendMapNow() {
        while (canSend) {
            val next = map?.next(clock(), frameLimit) ?: return
            // What the game sent before goes first.
            val wait = if (outbox.isEmpty()) max(next.wait, budget.wait(next.bytes, clock())) else 0.05
            if (wait > 0) return sendMap(wait)
            transmit(map?.take(clock(), frameLimit) ?: return)
        }
    }

    private fun report(refusal: Wire.Refused, what: String) {
        val error = when (refusal) {
            is Wire.Refused.NotFinite -> MultiplayerError(
                "BAD_MESSAGE",
                "$what was not sent: it holds NaN or infinity.",
                "Send only finite numbers; check for division by zero before calling setMine, setShared or send.",
            )
            is Wire.Refused.TooBig -> MultiplayerError(
                "FRAME_TOO_LARGE",
                "$what was not sent: on its own it is larger than one message may be ($frameLimit bytes).",
                "Keep each value well under limits.maxFrameBytes; send only what changed, and split big data over several keys.",
            )
        }
        emit(RoomEvent.Error(error))
    }

    // ---- receiving --------------------------------------------------------------------------------------------------

    internal fun receive(frame: ByteArray) {
        val msg = try {
            Wire.read(frame, numbers)
        } catch (_: Wire.Damaged) {
            null
        }
        val kind = msg?.get("t")?.string
        if (kind != "pong") {
            counts = counts.copy(receivedMessages = counts.receivedMessages + 1, receivedBytes = counts.receivedBytes + frame.size)
        }
        if (msg == null) return
        when (kind) {
            "pong" -> {
                roomClock.pong(msg["n"]?.int, msg["time"]?.double, nowMs())
                runClock()
                setStartWhenKnown()
            }
            "welcome" -> welcome(msg)
            "joined" -> {
                val p = msg["player"]?.obj ?: return
                val id = p["id"]?.string ?: return
                val view = Player(id, p["name"]?.string ?: id, emptyMap())
                byId = byId + (id to view)
                // With "at" this player was here before you, and only didn't fit in a very full room's welcome.
                if (id !in order) {
                    val at = (msg["at"]?.int ?: order.size).coerceIn(0, order.size)
                    order = order.take(at) + id + order.drop(at)
                }
                watchAlone()
                val newHost = setHost(msg["host"]?.string)
                emit(RoomEvent.Join(view))
                if (newHost) emit(RoomEvent.Host(host))
                emit(RoomEvent.State)
            }
            "left" -> {
                val id = msg["player"]?.string ?: return
                byId = byId - id
                tracks.remove(id)
                aheads.remove(id)
                order = order - id
                watchAlone()
                val newHost = setHost(msg["host"]?.string)
                emit(RoomEvent.Leave(id))
                if (newHost) emit(RoomEvent.Host(host))
                emit(RoomEvent.State)
            }
            // Games that hold seats: a new host without anyone joining or leaving.
            "host" -> {
                if (setHost(msg["host"]?.string)) emit(RoomEvent.Host(host))
                emit(RoomEvent.State)
            }
            "away", "back" -> {
                val p = byId[msg["player"]?.string]?.copy(away = msg["t"]?.string == "away") ?: return
                byId = byId + (p.id to p)
                emit(if (p.away) RoomEvent.Away(p) else RoomEvent.Back(p))
                emit(RoomEvent.State)
            }
            "state" -> {
                msg["players"]?.obj?.let { ps ->
                    val next = LinkedHashMap(byId)
                    for ((id, patch) in ps) {
                        val p = next[id] ?: continue
                        val o = patch.obj ?: continue
                        val state = StatePatch.merge(p.state, o)
                        next[id] = p.copy(state = state)
                        track(id, state, o)
                    }
                    byId = next
                }
                msg["shared"]?.obj?.let {
                    shared = StatePatch.merge(shared, it)
                    roomClock.sharedChanged(it, nowMs())
                    if (roomClock.wanted && clockJob?.isActive != true) runClock()
                }
                emit(RoomEvent.State)
            }
            "area", "cells" -> map?.receive(msg)
            "msg" -> emit(
                RoomEvent.Message(Message(msg["from"]?.string ?: "", msg["type"]?.string ?: "", msg["data"] ?: JsonValue.Null)),
            )
            "error" -> {
                val e = MultiplayerError(msg["code"]?.string ?: "UNKNOWN", msg["message"]?.string ?: "", msg["fix"]?.string ?: "")
                val fatal = msg["fatal"]?.boolean ?: true
                if (e.code in REFUSED_FRAME_CODES) {
                    // The server dropped or refused a frame: send every key again on its next change.
                    lastSentMine = StatePatch.uncertain(lastSentMine, byId[myId]?.state)
                    uncertainDeletions = true
                }
                if (fatal && pending != null) {
                    endAttempt(e)
                    return
                }
                if (e.code == "SERVER_MAINTENANCE") reconnectNow = true
                emit(RoomEvent.Error(e))
            }
            else -> Unit
        }
    }

    /** True when this is another host than before. */
    private fun setHost(id: String?): Boolean {
        if (id == null || id == host) return false
        host = id
        return true
    }

    private fun welcome(msg: JsonObject) {
        val moved = moving
        moving = false
        // The own state goes along to the new room, as it is now. What was shared in the old one doesn't.
        if (moved) restore = Restore(me?.state ?: emptyMap(), emptyMap())
        val gap = msg["missed"]
        missed = RoomEvent.Reconnected(
            seatKept = gap != null,
            awayMs = gap?.get("ms")?.int ?: 0,
            missedEvents = gap?.get("events")?.int ?: 0,
        )
        val again = myId.isNotEmpty()
        myId = msg["you"]?.string ?: ""
        code = msg["room"]?.string ?: code
        // Known from the start, so it is news only after a reconnect.
        val newHost = setHost(msg["host"]?.string ?: "") && again
        shared = msg["shared"]?.obj ?: emptyMap()
        msg["limits"]?.obj?.let { l ->
            limits = Limits(
                maxPlayers = l["maxPlayers"]?.int ?: 0,
                maxFrameBytes = l["maxFrameBytes"]?.int ?: 0,
                maxMessagesPerSecond = l["maxMessagesPerSecond"]?.int ?: 0,
                maxBytesPerSecond = l["maxBytesPerSecond"]?.int,
                maxStateBytes = l["maxStateBytes"]?.int,
            )
        }
        // The server lists players in the room's join order (kept, like the JS SDK); joins are appended.
        val ps = msg["players"]?.obj ?: emptyMap()
        val next = LinkedHashMap<String, Player>()
        for ((id, p) in ps) next[id] = Player(id, p["name"]?.string ?: id, p["state"]?.obj ?: emptyMap())
        byId = next
        order = next.keys.toList()
        lastSentMine = StatePatch.sent(byId[myId]?.state ?: emptyMap())
        uncertainDeletions = false
        connected = true
        setConnection(ConnectionState.Connected)
        budget = SendBudget(limits, frameLimit, clock())
        tracks.clear()
        aheads.clear()
        roomClock.welcome(shared, nowMs())
        runClock()
        val settings = msg["map"]?.obj
        if (settings == null) {
            map = null
        } else {
            (map ?: RoomMap({ isHost }, { sendMap() }).also { map = it }).connected(settings, fresh = moved)
        }
        for (p in next.values) track(p.id, p.state, p.state)
        if (!atRest) restIn(500.0)
        // The backoff starts again from its first step only once this connection has stayed up a while, so a room that
        // drops every connection right after the welcome doesn't cause a reconnect storm.
        val id = attemptId
        val stable = stablePeriod
        stableJob?.cancel()
        stableJob = scope.launch {
            delay((stable * 1000).roundToLong())
            if (id == attemptId && connected) attempts = 0
        }
        restoreAfterMove()
        pending?.let { p ->
            pending = null
            p.timer.cancel()
            if (p.continuation.isActive) p.continuation.resume(Unit)
        }
        watchAlone()
        if (moved) emit(RoomEvent.Moved(code, region))
        if (newHost) emit(RoomEvent.Host(host))
        emit(RoomEvent.State)
    }

    /**
     * After a reconnect: if the room had to be opened again (its server restarted, or the app was in the background), it
     * comes back without this player's state. Send it again, and the shared state too if this player is now the host,
     * split to the frame limit and paced to the server's rates. What is sent is the state from the moment the
     * connection was lost (as in the JS SDK); changes made while disconnected are not sent. Nothing else is migrated.
     */
    private fun restoreAfterMove() {
        val r = restore ?: return
        restore = null
        val mine = byId[myId]
        if (mine != null && mine.state.isEmpty() && r.mine.isNotEmpty()) {
            byId = byId + (myId to mine.copy(state = r.mine))
            sendMine(r.mine, paced = true)
        }
        if (isHost && shared.isEmpty() && r.shared.isNotEmpty()) {
            shared = r.shared
            sendSet("shared", r.shared, paced = true)
        }
    }
}

private val REFUSED_FRAME_CODES = setOf("RATE_LIMITED", "DATA_RATE_LIMITED", "STATE_TOO_LARGE", "MESSAGE_TOO_LARGE", "FRAME_TOO_LARGE")
