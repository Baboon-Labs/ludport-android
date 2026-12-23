package com.ludport

import android.content.Context
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Ludport multiplayer for Android apps and games. See README.md.
 *
 * ```kotlin
 * val client = Ludport.Client(context, publicKey = "pk_...", name = "Ada")
 * val room = client.join(room = "FRIENDS", updateHz = 10.0)
 * room.onMessage { msg -> Log.d("game", "${msg.type} ${msg.data}") }
 * room.setMine("x" to 10, "y" to 20)
 * ```
 */
public object Ludport {
    /** This library's version, sent nowhere; for your logs. */
    public const val VERSION: String = "0.7.0"

    /** The protocol version this library speaks (hello `v`). */
    public const val PROTOCOL_VERSION: Int = 2

    /** The hosted service. Server hosts, ports and regions always come from the join answer. */
    public const val DEFAULT_BASE_URL: String = "https://api.ludport.com"

    /** How many replaced players a client remembers (see [Client.replacePlayer]). */
    internal const val MAX_REPLACED: Int = 5

    private val sharedHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            // A dead connection (Wi-Fi to mobile data, a sleeping router) is noticed within about 30 seconds.
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    /** A player in line keeps trying this long when Ludport can't be reached. */
    private const val LINE_RETRY_FOR_MS = 60_000L

    /** Answers that pass by themselves: the player keeps their place and asks again. */
    private val TRY_AGAIN_IN_LINE = setOf("NODE_UNAVAILABLE", "SERVER_AT_CAPACITY", "SERVER_MAINTENANCE", "RATE_LIMITED")

    /**
     * How a game shows the waiting line of a full game (see [Client.join]).
     *
     * @param onPlace the player's place in line, 1 is next. Called on the main thread when it changes.
     * @param onTurn it is their turn: a seat is held for this many seconds. Leave it out to take the seat right away. To
     *   ask "still there?", return true to take the seat or false to give it up; with false, or too late, [Client.join]
     *   throws `TURN_MISSED`. Not called when a room comes back after a lost connection.
     */
    public class WaitInLine @JvmOverloads constructor(
        public val onPlace: ((place: Int) -> Unit)? = null,
        public val onTurn: (suspend (seconds: Int) -> Boolean)? = null,
    )

    /**
     * Joins rooms of one game. Create one per game and keep it; it remembers the player.
     *
     * @param context any context; only used to find the app's no-backup directory for the default [playerStore].
     * @param publicKey the game's public key (`pk_…`). It is not a secret and ships inside the app. Never put the game's
     *   secret key or an account key in an app.
     * @param name display name shown to other players (sent with every join).
     * @param baseUrl the Ludport API, `https://api.ludport.com` unless you run your own stack.
     * @param test marks this client's players as simulated test players (left out of metrics). For automated tests and
     *   development builds only: a shipped app must not set it.
     * @param region preferred region for new rooms (one of the game's regions). Usually leave it out.
     * @param player credentials you manage yourself. When given, [playerStore] is not used.
     * @param playerStore where credentials are kept between launches; a file in the app's no-backup directory by default.
     * @param httpClient the OkHttp client for the join request and the WebSocket.
     */
    public class Client internal constructor(
        public val publicKey: String,
        /** Display name shown to other players (sent with every join). */
        public var name: String?,
        public val baseUrl: String,
        public val test: Boolean,
        /** Preferred region for new rooms (one of the game's regions). Usually leave it out. */
        public var region: String?,
        player: PlayerCredentials?,
        playerStore: PlayerStore?,
        private val http: OkHttpClient,
        pendingStore: PendingStore? = null,
    ) {
        @JvmOverloads
        public constructor(
            context: Context,
            publicKey: String,
            name: String? = null,
            baseUrl: String = DEFAULT_BASE_URL,
            test: Boolean = false,
            region: String? = null,
            player: PlayerCredentials? = null,
            playerStore: PlayerStore? = FilePlayerStore(context.applicationContext ?: context),
            httpClient: OkHttpClient = sharedHttp,
            pendingStore: PendingStore? = FilePendingStore(context.applicationContext ?: context),
        ) : this(publicKey, name, baseUrl, test, region, player, playerStore, httpClient, pendingStore)

        /**
         * The version of your game's own messages, 1 to 65535. Raise it when a new version of the game sends something an
         * old one can't read: players with different numbers then never share a room, and joining one by its code throws
         * FORMAT_MISMATCH. Give every platform of the game the same number.
         */
        public var format: Int? = null

        /** This device's player credentials once known. Keep them private. */
        public var player: PlayerCredentials? = player
            private set

        /**
         * Saved data in this game (switch it on in the game's settings first): [data]'s `player` is this player's
         * own progress (get, list, set, update, undo, delete, deleteAll), its `game` the creator's configuration
         * (get, list). Kept across rooms, servers and regions; see docs/SAVED_DATA.md.
         */
        public val data: SavedData = SavedData(ClientDataTransport(this))

        /**
         * Global leaderboards, across rooms, servers and regions; no room needed: submit(board, score) when a run or
         * match ends, top(board) for the best scores and this player's place, me(board), list() and removeMine().
         * Not cheat-proof: scores come from the player's device. See docs/LEADERBOARDS.md.
         */
        public val leaderboards: Leaderboards = Leaderboards(ClientDataTransport(this), name)

        /**
         * Moving this player to another device (games with saved data or a leaderboard): moveCode() on the old device, redeem(code)
         * on the new one; recoveryCode() and confirmRecoveryCode() for a lost device; devices() and
         * revokeDevice(id). See docs/SAVED_DATA.md "Another device".
         */
        public val identity: Identity = Identity(ClientIdentityTransport(this))

        /**
         * What to do when Ludport no longer accepts the saved credentials (PLAYER_AUTH_FAILED). True (default): join
         * once as a new player so the game keeps working; the old credentials are kept in [replacedPlayers] (the newest
         * also in the store under "<publicKey>.replaced") and [onPlayerReplaced] is called. False: keep the saved
         * player and make [join] throw PLAYER_AUTH_FAILED, for example when the player has progress to keep.
         */
        public var replacePlayer: Boolean = true

        /** Called on the main thread after the saved player was replaced by a new one (see [replacePlayer]). */
        public var onPlayerReplaced: ((previous: PlayerCredentials, current: PlayerCredentials) -> Unit)? = null

        /** Earlier players of this client that Ludport stopped accepting, oldest first. */
        public val replacedPlayers: List<PlayerCredentials>
            get() = replaced.toList()

        private val replaced = ArrayList<PlayerCredentials>()

        private val store: PlayerStore? = if (player == null) playerStore else null
        private val pendingStore: PendingStore? = if (player == null) pendingStore else null
        private var pendingInMemory: PendingRedeem? = null
        private var loaded = player != null

        /** True when [player] is known to be durably saved in the store (or there is nothing to save to). */
        private var playerPersisted = player != null || store == null
        private val joinUrl = (baseUrl.trimEnd('/') + "/v1/join").toHttpUrl()

        /** The API root without a trailing slash, for building data paths. */
        internal val apiBase: String get() = baseUrl.trimEnd('/')

        /** A join in progress: data calls wait for it so a join and a save at the same moment never make two players. */
        private var joinInFlight = false
        private val joinWaiters = ArrayList<CancellableContinuation<Unit>>()

        /** A player registration in progress (POST /v1/players), shared by concurrent data calls. */
        private var registerTask: Deferred<PlayerCredentials>? = null

        internal val transport: RoomTransport = object : RoomTransport {
            override suspend fun requestTicket(room: String?): Ticket = fetchTicket(room)

            override suspend fun requestTicketMovingTo(room: String): Ticket = fetchTicket(room, orAnother = true)

            override suspend fun findWider(room: String): WiderRoom? = askWider(room)

            override fun openSocket(url: String, listener: SocketListener): RoomSocket = OkHttpRoomSocket(http, url, listener)
        }

        /** The same for one room whose player waits in line. Only the first join asks whether they are still there. */
        private fun lineTransport(line: WaitInLine): RoomTransport = object : RoomTransport by transport {
            private var joined = false

            override suspend fun requestTicket(room: String?): Ticket =
                fetchTicket(room, if (joined) WaitInLine(line.onPlace) else line).also { joined = true }
        }

        /**
         * Joins a room and returns once the room's snapshot has arrived. Call it from any coroutine; the room itself
         * lives on the main thread.
         *
         * @param room a room code to join or create (`[A-Z0-9_-]`, 1–32, upper-cased by the server). Leave it out to be
         *   matched into an open room.
         * @param updateHz coalesce your own state changes to at most this many updates a second (1–60). Use it for
         *   continuous movement. Above 30 only helps games with fast updates; the server's limit still caps what is
         *   sent. Leave it out to send every change at once. Events (`send`) are never delayed.
         * @param handlesAppLifecycle close the connection when the app goes to the background and join the same room
         *   again when it comes back (ProcessLifecycleOwner ON_STOP and ON_START). Android may freeze or kill a
         *   background app's network at any time, so this is on by default.
         * @param waitInLine wait in line when the game is full, instead of throwing; only for games with the setting
         *   `waitingLine`. [join] then returns once the player is in; show their place with [WaitInLine.onPlace].
         *   Cancelling the coroutine leaves the line. A room that loses its connection also waits in line to come back.
         * @param sendTimes adds the room's time to your updates (about 10 bytes each), so others can draw you where you are
         *   now with `room.smoothed(player, SmoothOptions(now = true))`. For racing; `updateHz` 15 to 20 is then enough.
         * @throws MultiplayerError show `error.playerMessage` to players. A cancelled coroutine throws
         *   CancellationException instead: the connection attempt is closed and nothing keeps running.
         */
        public suspend fun join(
            room: String? = null,
            updateHz: Double? = null,
            handlesAppLifecycle: Boolean = true,
            waitInLine: WaitInLine? = null,
            sendTimes: Boolean = false,
        ): Room {
            if (updateHz != null && !(updateHz >= 1 && updateHz <= 60)) {
                throw MultiplayerError("INVALID_REQUEST", "updateHz must be between 1 and 60.", "Pass a value from 1 to 60, or leave it out.")
            }
            return withContext(Dispatchers.Main.immediate) {
                joinInFlight = true
                try {
                    val r = Room.join(if (waitInLine == null) transport else lineTransport(waitInLine), room, updateHz, sendTimes = sendTimes)
                    if (handlesAppLifecycle) r.observeAppLifecycle()
                    r
                } finally {
                    joinInFlight = false
                    val waiters = ArrayList(joinWaiters)
                    joinWaiters.clear()
                    for (w in waiters) w.resume(Unit)
                }
            }
        }

        // ---- POST /v1/join --------------------------------------------------------------------------------------------

        /** Asks for a single-use ticket. Called on the main thread, for the first join and again for every reconnect. */
        internal suspend fun fetchTicket(room: String?, line: WaitInLine? = null, orAnother: Boolean = false): Ticket {
            // Joining sends and issues player credentials: https only, apart from a local test stack on localhost.
            if (!isSecureBase(baseUrl)) throw insecureConnectionError()
            ensureLoaded()
            var (status, answer) = joinOrWait(room, line, orAnother)
            // Saved credentials are no longer accepted. Only this exact answer counts: a network or server error never
            // replaces the player. Unless the game or the server said not to (a game that keeps saved data answers
            // newPlayerAllowed: false), join once as a new player and keep the old credentials.
            var previous: PlayerCredentials? = null
            val rejected = player
            val error = answer["error"]
            if (error?.get("code")?.string == "PLAYER_AUTH_FAILED" && rejected != null && replacePlayer &&
                error?.get("newPlayerAllowed")?.boolean != false
            ) {
                previous = rejected
                player = null
                try {
                    val retry = joinOrWait(room, line, orAnother)
                    status = retry.first
                    answer = retry.second
                } catch (e: Throwable) {
                    player = rejected // the new join never answered (or was cancelled): still the saved player
                    throw e
                }
            }
            val token = answer["token"]?.string
            val wsUrl = answer["wsUrl"]?.string
            if (status !in 200..299 || token.isNullOrEmpty() || wsUrl.isNullOrEmpty()) {
                // The new join failed too: keep the saved player so nothing is lost.
                if (previous != null) player = previous
                val e = answer["error"]
                throw MultiplayerError(
                    e?.get("code")?.string ?: "NODE_UNAVAILABLE",
                    e?.get("message")?.string ?: "Could not join (HTTP $status).",
                    e?.get("fix")?.string ?: "Retry shortly.",
                )
            }
            val issued = answer["player"]?.let { p ->
                val id = p["id"]?.string
                val secret = p["secret"]?.string
                if (!id.isNullOrEmpty() && !secret.isNullOrEmpty()) PlayerCredentials(id, secret) else null
            }
            if (issued != null) {
                val old = previous?.takeIf { it.id != issued.id }
                val current = player
                val unchanged = current != null && current.id == issued.id && current.secret == issued.secret && playerPersisted
                if (!unchanged) {
                    // The server issued a new (or replaced) player: it is only this device's player once the store
                    // has verified it. On a store failure the saved identity is kept and the join fails cleanly.
                    store?.let { s ->
                        try {
                            withContext(NonCancellable) {
                                withContext(Dispatchers.IO) {
                                    // Keep the old credentials before the new ones overwrite them in the store.
                                    if (old != null) s.store(old, "$publicKey.replaced")
                                    s.store(issued, publicKey)
                                }
                            }
                        } catch (e: PlayerStorageException) {
                            if (previous != null) {
                                player = previous // the saved identity stays; nothing was replaced
                                playerPersisted = true
                            } else {
                                // Keep the issued player in memory so the next attempt resumes the same identity,
                                // but do not pretend it is saved.
                                player = issued
                                playerPersisted = false
                            }
                            throw credentialsNotSavedError(e)
                        }
                    }
                    if (old != null) {
                        replaced.removeAll { it.id == old.id }
                        replaced.add(old)
                        while (replaced.size > MAX_REPLACED) replaced.removeAt(0)
                    }
                    player = issued
                    playerPersisted = true
                }
            } else if (previous != null) {
                player = previous // no new player was issued: nothing replaced
                previous = null
            }
            val current = player
            if (previous != null && current != null && current.id != previous.id) onPlayerReplaced?.invoke(previous, current)
            val region = answer["region"]?.let { r ->
                val id = r["id"]?.string
                if (id == null) null else Region(id, r["name"]?.string ?: id)
            }
            return Ticket(token, wsUrl, answer["room"]?.string, region, answer["widenAfterSeconds"]?.int)
        }

        private suspend fun askWider(room: String): WiderRoom? {
            val me = player ?: return null
            if (!isSecureBase(baseUrl)) return null
            val body = mutableMapOf<String, Any?>(
                "publicKey" to publicKey,
                "player" to mapOf("id" to me.id, "secret" to me.secret),
                "room" to room,
            )
            format?.let { body["format"] = it }
            val request = Request.Builder()
                .url((apiBase + "/v1/join/wider").toHttpUrl())
                .post(JsonValue.of(body).toJson().toRequestBody(JSON))
                .build()
            return try {
                val (status, text) = http.newCall(request).await()
                if (status != 200) return null
                val answer = JsonValue.parse(text)
                WiderRoom(answer["room"]?.string, answer["askAgainSeconds"]?.int)
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null // not JSON
            }
        }

        /** One join, or with [line] as many questions as it takes until the player is in (ADR 0061). */
        private suspend fun joinOrWait(room: String?, line: WaitInLine?, orAnother: Boolean): Pair<Int, JsonValue> {
            if (line == null) return post(room, orAnother = orAnother)
            var answer = post(room, wait = JsonValue.Bool(true))
            var ticket: String? = null
            var place = 0
            try {
                while (true) {
                    val waiting = answer.second["waiting"] ?: break
                    val current = waiting["ticket"]?.string ?: break
                    ticket = current
                    val now = waiting["place"]?.int ?: 1
                    if (now != place) {
                        place = now
                        line.onPlace?.invoke(place)
                    }
                    answer = askInLine(room, current, place)
                }
                val seconds = answer.second["turn"]?.get("seconds")?.int
                val onTurn = line.onTurn
                if (seconds != null && ticket != null && onTurn != null && withTimeoutOrNull(seconds * 1000L) { onTurn(seconds) } != true) {
                    throw MultiplayerError(
                        "TURN_MISSED",
                        "It was this player's turn, but the seat wasn't taken in time, so it went to the next in line.",
                        "Call join() again to wait in line from the back.",
                    )
                }
                return answer
            } catch (e: Throwable) {
                // Cancelled, or given up: the place goes to the others now instead of when it runs out.
                ticket?.let { leaveLine(it) }
                throw e
            }
        }

        /** Asks how the line is going. Ludport not answering for a moment costs nothing: the place is kept for 30 seconds. */
        private suspend fun askInLine(room: String?, ticket: String, place: Int): Pair<Int, JsonValue> {
            val giveUpAt = System.nanoTime() + LINE_RETRY_FOR_MS * 1_000_000
            var pause = 500L
            while (true) {
                var failure: MultiplayerError? = null
                var answer: Pair<Int, JsonValue>? = null
                try {
                    answer = post(room, JsonValue.Str(ticket), place)
                    if (answer.second["error"]?.get("code")?.string !in TRY_AGAIN_IN_LINE) return answer
                } catch (e: MultiplayerError) {
                    failure = e
                }
                if (System.nanoTime() > giveUpAt) return answer ?: throw failure!!
                delay((pause * (0.5 + Math.random() / 2)).toLong())
                pause = minOf(pause * 2, 5000)
            }
        }

        private fun leaveLine(ticket: String) {
            val request = Request.Builder()
                .url((apiBase + "/v1/join/leave").toHttpUrl())
                .post(JsonValue.of(mapOf("ticket" to ticket)).toJson().toRequestBody(JSON))
                .build()
            http.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit

                override fun onResponse(call: Call, response: Response) = response.close()
            })
        }

        /** In line the answer waits for news, at most 20 seconds, so it may take longer than others. */
        private val lineHttp by lazy {
            http.newBuilder().callTimeout(35, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS).build()
        }

        private suspend fun post(
            room: String?,
            wait: JsonValue? = null,
            place: Int? = null,
            orAnother: Boolean = false,
        ): Pair<Int, JsonValue> {
            val body = LinkedHashMap<String, Any?>()
            body["publicKey"] = publicKey
            name?.let { body["name"] = it }
            room?.let { body["room"] = it }
            player?.let { body["player"] = mapOf("id" to it.id, "secret" to it.secret) }
            region?.let { body["region"] = it }
            format?.let { body["format"] = it }
            if (test) body["test"] = true
            wait?.let { body["wait"] = it }
            place?.let { body["place"] = it }
            if (orAnother) body["ifFull"] = "another"
            val request = Request.Builder()
                .url(joinUrl)
                .post(JsonValue.of(body).toJson().toRequestBody(JSON))
                .build()
            val (status, text) = try {
                (if (place == null) http else lineHttp).newCall(request).await()
            } catch (e: IOException) {
                throw MultiplayerError.network(e)
            }
            val answer = try {
                JsonValue.parse(text).takeIf { it is JsonValue.Object }
            } catch (_: IllegalArgumentException) {
                null
            } ?: throw MultiplayerError("NODE_UNAVAILABLE", "The join answer was not JSON (HTTP $status).", "Retry shortly.")
            return status to answer
        }

        // ---- Saved data and identity: the state the transport impls need --------------------------------------------

        /**
         * Loads the saved player once (the store's file I/O stays on the IO dispatcher). A failed read is never
         * treated as "no player saved": that would silently register a new player on top of the saved one. The read
         * error is not cached, so a store that is unavailable now can recover on the next call.
         */
        internal suspend fun ensureLoaded() {
            if (loaded) return
            val s = store
            if (s == null) {
                loaded = true
                playerPersisted = true
                return
            }
            val found = try {
                withContext(Dispatchers.IO) { s.read(publicKey) }
            } catch (e: PlayerStorageException) {
                throw storageError(e)
            }
            loaded = true
            player = found
            playerPersisted = true
        }

        /** Status and storage errors: never contain credentials, only the system detail. */
        internal fun storageError(e: PlayerStorageException): MultiplayerError = when (e.kind) {
            PlayerStorageException.Kind.UNREADABLE -> MultiplayerError(
                "PLAYER_STORAGE_UNREADABLE",
                "This device's saved player could not be read: the stored credentials are damaged.",
                "Don't delete the app's data or start over. Move the player to this device with a recovery code from another device, or restore the app's protected storage.",
                e.message,
            )
            PlayerStorageException.Kind.UNAVAILABLE -> MultiplayerError(
                "PLAYER_STORAGE_UNAVAILABLE",
                "This device's saved player could not be read right now (protected storage is unavailable).",
                "Try again in a moment; the device may be locked. The saved player is kept and no new player is created.",
                e.message,
            )
        }

        /** The player was issued by Ludport but the credentials could not be (verified) saved on this device. */
        internal fun credentialsNotSavedError(e: PlayerStorageException): MultiplayerError = MultiplayerError(
            "PLAYER_CREDENTIALS_NOT_SAVED",
            "The player's credentials could not be saved on this device, so the change was not completed.",
            "Check that the device can store data (storage space, protected storage access) and try again; the same attempt resumes without using the code again.",
            e.message,
        )

        /** Writes this device's in-memory player to the store if it is not durably saved there yet. */
        internal suspend fun persistCurrentPlayerIfNeeded() {
            val s = store ?: return
            val p = onMain { if (playerPersisted) null else player } ?: return
            try {
                withContext(NonCancellable) { withContext(Dispatchers.IO) { s.store(p, publicKey) } }
            } catch (e: PlayerStorageException) {
                throw credentialsNotSavedError(e)
            }
            onMain { playerPersisted = true }
        }

        /** Runs [block] on the main thread (the client's state lives there, like the room's). */
        internal suspend fun <T> onMain(block: suspend () -> T): T = withContext(Dispatchers.Main.immediate) { block() }

        /** This device's player, read from the store if needed; null when there is none or it can't be read now. */
        internal suspend fun knownPlayer(): PlayerCredentials? {
            try {
                ensureLoaded()
            } catch (_: MultiplayerError) {
                // Looking at a leaderboard works without a player; the calls that need one report the storage error.
            }
            return onMain { player }
        }

        /**
         * This device's player for a data call; registers one only when there is none (never replaces a saved one).
         * A join and a registration at the same moment never make two players: each waits for the other.
         */
        internal suspend fun dataPlayer(): PlayerCredentials {
            ensureLoaded()
            onMain { player }?.let {
                persistCurrentPlayerIfNeeded()
                return it
            }
            if (onMain { joinInFlight }) {
                suspendCancellableCoroutine { cont ->
                    val main = Dispatchers.Main.immediate
                    main.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable { joinWaiters.add(cont) })
                    cont.invokeOnCancellation {
                        main.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable { joinWaiters.remove(cont) })
                    }
                }
                onMain { player }?.let {
                    persistCurrentPlayerIfNeeded()
                    return it
                }
            }
            onMain { registerTask }?.let { return it.await() }
            val task = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob()).async { registerPlayer() }
            onMain { registerTask = task }
            return try {
                task.await()
            } finally {
                onMain { if (registerTask === task) registerTask = null }
            }
        }

        /** POST /v1/players: a new player without joining a room, for loading at the title screen (ADR 0042). */
        private suspend fun registerPlayer(): PlayerCredentials {
            if (!isSecureBase(baseUrl)) throw insecureConnectionError()
            val body = LinkedHashMap<String, Any?>()
            body["publicKey"] = publicKey
            name?.let { body["name"] = it }
            if (test) body["test"] = true
            val request = Request.Builder()
                .url((apiBase + "/v1/players").toHttpUrl())
                .post(JsonValue.of(body).toJson().toRequestBody(JSON))
                .build()
            val (status, text) = try {
                http.newCall(request).await()
            } catch (e: IOException) {
                throw MultiplayerError.network(e)
            }
            val answer = try {
                JsonValue.parse(text).takeIf { it is JsonValue.Object }
            } catch (_: IllegalArgumentException) {
                null
            } ?: throw MultiplayerError("NODE_UNAVAILABLE", "Could not register (HTTP $status).", "Retry shortly.")
            val p = answer["player"]?.obj
            val id = p?.get("id")?.string
            val secret = p?.get("secret")?.string
            if (status !in 200..299 || id.isNullOrEmpty() || secret.isNullOrEmpty()) {
                val e = answer["error"]
                throw MultiplayerError(
                    e?.get("code")?.string ?: "NODE_UNAVAILABLE",
                    e?.get("message")?.string ?: "Could not register (HTTP $status).",
                    e?.get("fix")?.string ?: "Retry shortly.",
                )
            }
            val creds = PlayerCredentials(id, secret)
            onMain {
                // The server already issued this player: keep it in memory even if the calling task is cancelled
                // now, and only hand it out once the store has verified it is saved.
                if (player == null) {
                    player = creds
                    playerPersisted = false
                }
            }
            persistCurrentPlayerIfNeeded()
            return creds
        }

        /** One saved data or identity HTTP exchange (retries live in SavedDataCall and Identity). */
        internal suspend fun dataRequest(method: String, path: String, body: JsonValue?, op: String?, auth: String?, timeoutMs: Long): SavedResponse {
            return try {
                withTimeout(timeoutMs) {
                    SavedDataHttp.exchange(http, method, apiBase + path, body, op, auth)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw e // a timed-out attempt is a lost answer; the call retries it
            }
        }

        /**
         * Makes these the device's player credentials, stored and verified like a first join, keeping the old ones if
         * different. On a storage failure nothing changes: the old identity stays in memory and in the store, the
         * replaced copy is not written and the caller keeps its pending redemption. Main thread for state, IO for files.
         */
        internal suspend fun becomeVerified(next: PlayerCredentials): PlayerCredentials? {
            val before = onMain { player }
            store?.let { s ->
                try {
                    withContext(NonCancellable) {
                        withContext(Dispatchers.IO) {
                            if (before != null && before.id != next.id) {
                                // Keep the old credentials before the new ones overwrite them in the store.
                                s.store(before, "$publicKey.replaced")
                            }
                            s.store(next, publicKey)
                        }
                    }
                } catch (e: PlayerStorageException) {
                    throw credentialsNotSavedError(e)
                }
            }
            onMain {
                if (before != null && before.id != next.id) {
                    replaced.removeAll { it.id == before.id }
                    replaced.add(before)
                    while (replaced.size > MAX_REPLACED) replaced.removeAt(0)
                }
                player = next
                playerPersisted = true
            }
            return before
        }

        /** This device's credentials stopped working on purpose (the device removed itself). */
        internal suspend fun forgetPlayer() {
            onMain { player = null }
            store?.let { s -> withContext(Dispatchers.IO) { s.delete(publicKey) } }
            setPendingRedeem(null)
        }

        internal fun currentPlayer(): PlayerCredentials? = player

        /** True when the client has a store for new credentials. */
        internal val hasPlayerStore: Boolean get() = store != null

        internal suspend fun pendingRedeem(): PendingRedeem? {
            val fromMemory = onMain { pendingInMemory }
            val s = pendingStore ?: return fromMemory
            return withContext(Dispatchers.IO) { s.load(publicKey) } ?: fromMemory
        }

        internal suspend fun setPendingRedeem(pending: PendingRedeem?) {
            onMain { pendingInMemory = pending }
            pendingStore?.let { s -> withContext(Dispatchers.IO) { s.save(pending, publicKey) } }
        }
    }

    private val JSON = "application/json".toMediaType()

    /** Runs the call without blocking a thread; cancelling the coroutine cancels the call. */
    private suspend fun Call.await(): Pair<Int, String> =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { cancel() }
            enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            try {
                                cont.resume(it.code to it.body.string())
                            } catch (e: IOException) {
                                cont.resumeWithException(e)
                            }
                        }
                    }
                },
            )
        }
}
