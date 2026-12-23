package com.ludport

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A player store that can fail on demand, to cover storage failures (storage full, damaged file, store unavailable).
 */
internal class ControllableStore : PlayerStore {
    private val items = HashMap<String, PlayerCredentials>()

    @Volatile
    var readError: PlayerStorageException? = null

    @Volatile
    var writeError: PlayerStorageException? = null

    @Synchronized
    fun seed(credentials: PlayerCredentials, key: String = "pk_test") {
        items[key] = credentials
    }

    @Synchronized
    fun stored(key: String = "pk_test"): PlayerCredentials? = items[key]

    override fun load(publicKey: String): PlayerCredentials? = try {
        read(publicKey)
    } catch (_: PlayerStorageException) {
        null
    }

    override fun save(credentials: PlayerCredentials, publicKey: String) {
        try {
            store(credentials, publicKey)
        } catch (_: PlayerStorageException) {
        }
    }

    @Synchronized
    override fun delete(publicKey: String) {
        items.remove(publicKey)
    }

    @Synchronized
    override fun read(publicKey: String): PlayerCredentials? {
        readError?.let { throw it }
        return items[publicKey]
    }

    @Synchronized
    override fun store(credentials: PlayerCredentials, publicKey: String) {
        writeError?.let { throw it }
        items[publicKey] = credentials
    }
}

/**
 * Client-level regressions for identity and credential handling: a real Client against a scripted local HTTP server
 * (JDK built-in), with a store that can fail on demand. No Ludport stack needed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClientSavedDataTests {
    data class Recorded(val method: String, val path: String, val auth: String?, val op: String?, val body: String?)

    private lateinit var executor: ExecutorService
    private lateinit var main: CoroutineDispatcher
    private lateinit var mainThread: Thread
    // Every hostname resolves to the local test server, so a non-localhost http:// base can be exercised end to end.
    private val http = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
        })
        .build()
    private lateinit var server: HttpServer
    private val recorded = ArrayList<Recorded>()
    private var handler: (Recorded) -> Pair<Int, String>? = { null }

    @Before
    fun setUp() {
        executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main").also { mainThread = it } }
        main = executor.asCoroutineDispatcher()
        Dispatchers.setMain(main)
        Threading.isMain = { Thread.currentThread() === mainThread }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val text = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val rec = Recorded(
                exchange.requestMethod,
                exchange.requestURI.toString(),
                exchange.requestHeaders.getFirst("authorization"),
                exchange.requestHeaders.getFirst("idempotency-key"),
                text,
            )
            synchronized(recorded) { recorded.add(rec) }
            val answer = handler(rec)
            if (answer == null) {
                exchange.close() // no answer: the connection drops and the response is lost
                return@createContext
            }
            val bytes = answer.second.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(answer.first, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        Dispatchers.resetMain()
        executor.shutdownNow()
        Threading.isMain = { true }
    }

    private fun baseUrl(): String = "http://127.0.0.1:${server.address.port}"

    private fun client(
        store: PlayerStore,
        base: String = baseUrl(),
        pending: PendingStore = MemoryPendingStore(),
    ): Ludport.Client = Ludport.Client("pk_test", "test", base, true, null, null, store, http, pending)

    @Test
    fun storageReadFailureNeverCreatesANewPlayer() = runBlocking(main) {
        handler = { rec ->
            when {
                rec.path == "/v1/players" -> 201 to """{"player":{"id":"p_reg","secret":"s_reg"}}"""
                rec.path.endsWith("/player/x") -> 404 to """{"error":{"code":"SAVED_DATA_NOT_FOUND","message":"m","fix":"f"}}"""
                else -> null
            }
        }
        val store = ControllableStore()
        val c = client(store)

        store.readError = PlayerStorageException(PlayerStorageException.Kind.UNAVAILABLE, "storage locked")
        val e1 = assertFailsWith<MultiplayerError> { c.data.player.get("x") }
        assertEquals("PLAYER_STORAGE_UNAVAILABLE", e1.code)
        assertTrue(recorded.isEmpty()) // no registration, no data call
        assertNull(c.player)

        store.readError = PlayerStorageException(PlayerStorageException.Kind.UNREADABLE, "not json")
        val e2 = assertFailsWith<MultiplayerError> { c.data.player.get("x") }
        assertEquals("PLAYER_STORAGE_UNREADABLE", e2.code)
        assertTrue(recorded.isEmpty())

        // A store that works again and has no player (definitely missing) registers one, as a first-time player should.
        store.readError = null
        assertNull(c.data.player.get("x"))
        assertEquals(listOf("/v1/players", "/v1/data/pk_test/player/x"), recorded.map { it.path })
        assertEquals("p_reg", c.player?.id)
        assertEquals("p_reg", store.stored()?.id)
    }

    @Test
    fun recoveryIsNotCompletedUntilCredentialsAreSaved() = runBlocking(main) {
        handler = { rec ->
            when {
                rec.path.endsWith("/identity/redeem/complete") ->
                    200 to """{"completed":true,"recoveryCode":"next-2"}"""
                rec.path.endsWith("/identity/redeem") ->
                    200 to """{"kind":"recovery","player":{"id":"p_new","secret":"s_new"},"recoveryCode":"next-1","completeRequired":true}"""
                else -> null
            }
        }
        val store = ControllableStore()
        val old = PlayerCredentials("p_old", "s_old")
        store.seed(old)
        val pending = MemoryPendingStore()
        val c = client(store, pending = pending)

        store.writeError = PlayerStorageException(PlayerStorageException.Kind.UNAVAILABLE, "storage full")
        val e = assertFailsWith<MultiplayerError> { c.identity.redeem("ABCD-EFGH") }
        assertEquals("PLAYER_CREDENTIALS_NOT_SAVED", e.code)
        // Not completed, old identity kept everywhere, pending redemption kept so the same attempt can resume.
        assertTrue(recorded.none { it.path.endsWith("/identity/redeem/complete") })
        assertEquals(old, c.player)
        assertEquals(old, store.stored())
        assertTrue(c.replacedPlayers.isEmpty())
        val kept = pending.load("pk_test")
        assertNotNull(kept)
        assertTrue(kept.saved != true)

        // Storage recovers: typing the code again resumes the same redemption and completes it.
        store.writeError = null
        val r = c.identity.redeem("ABCD-EFGH")
        assertEquals("recovery", r.kind)
        assertEquals("next-2", r.recoveryCode)
        assertEquals(PlayerCredentials("p_new", "s_new"), c.player)
        assertEquals(PlayerCredentials("p_new", "s_new"), store.stored())
        assertEquals(old, store.stored("pk_test.replaced"))
        assertNull(pending.load("pk_test"))
        assertEquals(1, recorded.count { it.path.endsWith("/identity/redeem/complete") })
        val ids = recorded.filter { it.path.endsWith("/identity/redeem") }.map { JsonValue.parse(it.body ?: "{}")["requestId"]?.string }
        assertEquals(2, ids.size)
        assertEquals(1, ids.toSet().size) // same requestId: the server replays, the code is not used twice
    }

    @Test
    fun interruptedRecoveryResumesAfterRestart() = runBlocking(main) {
        handler = { rec ->
            if (rec.path.endsWith("/identity/redeem/complete")) 200 to """{"completed":true,"recoveryCode":"fresh-code"}""" else null
        }
        val store = ControllableStore()
        store.seed(PlayerCredentials("p_new", "s_new"))
        val pending = MemoryPendingStore()
        pending.save(PendingRedeem("r_abcdef0123456789abcdef01", true), "pk_test")
        val c = client(store, pending = pending)
        assertEquals("fresh-code", c.identity.resume())
        assertNull(pending.load("pk_test"))
        assertEquals(1, recorded.size)
        assertEquals("Player p_new:s_new", recorded[0].auth)
    }

    @Test
    fun authenticatedCallsAndRegistrationNeedHttpsApartFromLocalhost() = runBlocking(main) {
        handler = { rec ->
            when {
                rec.path == "/v1/players" -> 201 to """{"player":{"id":"p_reg","secret":"s_reg"}}"""
                rec.path.endsWith("/game/season") -> 404 to """{"error":{"code":"SAVED_DATA_NOT_FOUND","message":"m","fix":"f"}}"""
                rec.path.endsWith("/player/x") -> 200 to """{"key":"x","value":{"n":1},"version":2,"bytes":3,"updatedAt":"t","canUndo":false}"""
                else -> null
            }
        }
        val remote = client(ControllableStore(), base = "http://api.example.test:${server.address.port}")
        val e = assertFailsWith<MultiplayerError> { remote.data.player.get("x") }
        assertEquals("INSECURE_CONNECTION", e.code)
        assertTrue(recorded.isEmpty()) // neither registration nor the authenticated data call was sent
        // Public game configuration carries no credentials: plain http is allowed for it.
        assertNull(remote.data.game.get("season"))
        assertEquals(listOf("/v1/data/pk_test/game/season"), recorded.map { it.path })
        // Localhost plain http still works for local test stacks.
        val local = client(ControllableStore())
        assertEquals(2, local.data.player.get("x")?.version)
        assertTrue(recorded.any { it.path == "/v1/players" })
    }

    @Test
    fun joinPersistFailureKeepsTheSavedIdentity() = runBlocking(main) {
        var joinCalls = 0
        handler = { rec ->
            if (rec.path == "/v1/join") {
                joinCalls++
                if (joinCalls == 1) {
                    401 to """{"error":{"code":"PLAYER_AUTH_FAILED","message":"m","fix":"f"}}"""
                } else {
                    200 to """{"token":"t1","wsUrl":"wss://node.test/v1/ws","room":"R","player":{"id":"p_new","secret":"s_new"}}"""
                }
            } else {
                null
            }
        }
        val store = ControllableStore()
        val old = PlayerCredentials("p_old", "s_old")
        store.seed(old)
        val c = client(store)
        store.writeError = PlayerStorageException(PlayerStorageException.Kind.UNAVAILABLE, "storage full")
        val e = assertFailsWith<MultiplayerError> { c.fetchTicket(null) }
        assertEquals("PLAYER_CREDENTIALS_NOT_SAVED", e.code)
        assertEquals(old, c.player)
        assertEquals(old, store.stored())
        assertTrue(c.replacedPlayers.isEmpty())
    }

    @Test
    fun joinRefusesPlainHttpApartFromLocalhost() = runBlocking(main) {
        handler = { rec ->
            if (rec.path == "/v1/join") {
                200 to """{"token":"t1","wsUrl":"wss://node.test/v1/ws","room":"R","player":{"id":"p_new","secret":"s_new"}}"""
            } else {
                null
            }
        }
        val remote = client(ControllableStore(), base = "http://api.example.test:${server.address.port}")
        val e = assertFailsWith<MultiplayerError> { remote.fetchTicket(null) }
        assertEquals("INSECURE_CONNECTION", e.code)
        assertTrue(recorded.isEmpty()) // the join never left the device: no credentials transmitted
        // localhost plain http still works for local test stacks.
        val local = client(ControllableStore())
        local.fetchTicket(null)
        assertEquals(1, recorded.size)
    }

    @Test
    fun developerManagedCredentialsRefuseRedemption() = runBlocking(main) {
        handler = { rec ->
            if (rec.path.endsWith("/identity/redeem")) {
                200 to """{"kind":"recovery","player":{"id":"p_new","secret":"s_new"},"recoveryCode":"next-1","completeRequired":true}"""
            } else {
                null
            }
        }
        val old = PlayerCredentials("p_old", "s_old")
        // player given and no stores: the SDK keeps nothing, so it must refuse rather than complete an unpersisted recovery.
        val c = Ludport.Client("pk_test", "test", baseUrl(), true, null, old, null, http, null)
        val e = assertFailsWith<MultiplayerError> { c.identity.redeem("ABCD-EFGH") }
        assertEquals("PLAYER_STORAGE_REQUIRED", e.code)
        assertTrue(recorded.isEmpty())
        assertEquals(old, c.player)
    }

    @Test
    fun deleteAllIsNotRetriedAfterALostAnswer() = runBlocking(main) {
        handler = { rec -> if (rec.method == "DELETE") null else null }
        val store = ControllableStore()
        store.seed(PlayerCredentials("p_old", "s_old"))
        val c = client(store)
        val e = assertFailsWith<MultiplayerError> { c.data.player.deleteAll() }
        assertEquals("SAVED_DATA_UNREACHABLE", e.code)
        assertEquals(1, recorded.size)
        assertEquals("DELETE", recorded[0].method)
    }
}
