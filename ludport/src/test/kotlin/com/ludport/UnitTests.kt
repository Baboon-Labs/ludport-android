package com.ludport

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsonTests {
    @Test
    fun parsesAndWritesJson() {
        val text = """{"b":1,"a":[true,false,null,-2.5e3,"x\"\\\n\u00e9\ud83d\ude00"],"c":{}}"""
        val v = JsonValue.parse(text)
        assertEquals(listOf("b", "a", "c"), v.obj!!.keys.toList())
        assertEquals(-2500.0, v["a"]!![3]!!.double)
        assertEquals("x\"\\\né😀", v["a"]!![4]!!.string)
        assertEquals("""{"b":1,"a":[true,false,null,-2500,"x\"\\\né😀"],"c":{}}""", v.toJson())
        assertEquals(v, JsonValue.parse(v.toJson()))
    }

    @Test
    fun refusesInvalidJson() {
        for (bad in listOf("", "{", "[1,]", "{\"a\" 1}", "01", "1.", "tru", "\"\u0001\"", "{} x", "NaN", "[".repeat(300) + "]".repeat(300))) {
            assertFailsWith<IllegalArgumentException>(bad) { JsonValue.parse(bad) }
        }
    }

    @Test
    fun convertsKotlinValues() {
        val v = JsonValue.of(mapOf("i" to 3, "l" to 4L, "f" to 1.5f, "s" to "x", "b" to true, "n" to null, "list" to listOf(1, "a"), "arr" to intArrayOf(1, 2)))
        assertEquals("""{"i":3,"l":4,"f":1.5,"s":"x","b":true,"n":null,"list":[1,"a"],"arr":[1,2]}""", v.toJson())
        assertEquals(3, v["i"]?.int)
        assertNull(v["f"]?.int)
        assertNull(v["missing"])
        assertFailsWith<IllegalArgumentException> { JsonValue.of(Any()) }
        assertFailsWith<IllegalArgumentException> { JsonValue.of(mapOf(1 to 2)) }
        assertEquals(mapOf("x" to JsonValue.Number(10.0), "ready" to JsonValue.Bool(true)), jsonObjectOf("x" to 10, "ready" to true))
    }

    @Test
    fun numbersAreWrittenLikeJavaScript() {
        assertEquals("[10,0,0.1,1.0E20,9007199254740991]", JsonValue.of(listOf(10, -0.0, 0.1, 1e20, 9007199254740991L)).toJson())
        assertNull(Json.encode(JsonValue.Number(Double.NaN)))
        assertNull(Json.encode(JsonValue.of(listOf(1.0, Double.NEGATIVE_INFINITY))))
        assertFailsWith<IllegalArgumentException> { JsonValue.Number(Double.POSITIVE_INFINITY).toJson() }
        assertNull(JsonValue.Number(9.1e15).int)
        assertEquals(9_007_199_254_740_992L, JsonValue.Number(9_007_199_254_740_992.0).long)
        assertNull(JsonValue.Number(1e300).long)
    }
}

class StatePatchTests {
    private fun o(vararg pairs: Pair<String, Any?>) = jsonObjectOf(*pairs)

    @Test
    fun mergeIsShallowAndNullDeletes() {
        assertEquals(o("a" to 1, "c" to mapOf("z" to 1)), StatePatch.merge(o("a" to 0, "b" to 2, "c" to mapOf("y" to 1)), o("a" to 1, "b" to null, "c" to mapOf("z" to 1))))
    }

    @Test
    fun onlyChangesAreSent() {
        val sent = StatePatch.sent(o("x" to 1, "y" to 2))
        assertEquals(o("y" to 3), StatePatch.diffAgainstSent(emptyMap(), o("x" to 1, "y" to 3), sent, false))
        assertEquals(o("y" to null), StatePatch.diffAgainstSent(emptyMap(), o("y" to null, "never" to null), sent, false))
        assertEquals(o("never" to null), StatePatch.diffAgainstSent(emptyMap(), o("never" to null), sent, true))
        // A staged change that is changed back is dropped.
        assertEquals(emptyMap(), StatePatch.diffAgainstSent(o("x" to 5), o("x" to 1), sent, false))
        assertTrue(StatePatch.sameAsSent(o("x" to 1, "gone" to null), sent))
        assertFalse(StatePatch.sameAsSent(o("x" to 2), sent))
        val uncertain = StatePatch.uncertain(sent, o("z" to 1))
        assertEquals(setOf("x", "y", "z"), uncertain.keys)
        assertEquals(o("x" to 1), StatePatch.diffAgainstSent(emptyMap(), o("x" to 1), uncertain, true))
    }
}

class BackoffAndBudgetTests {
    @Test
    fun backoffDoublesToTheCapWithJitter() {
        val b = Backoff()
        assertEquals(listOf(0.5, 1.0, 2.0, 4.0, 8.0, 15.0, 15.0), (1..7).map { b.ceiling(it) })
        assertEquals(0.25, b.delay(1, 0.0))
        assertEquals(0.5, b.delay(1, 1.0))
        assertEquals(15.0, b.delay(100, 2.0))
        assertEquals(7.5, b.delay(100, -1.0))
    }

    @Test
    fun budgetPacesMessagesAndBytes() {
        val limits = Limits(8, 1_000, 2, 1_000, null)
        val b = SendBudget(limits, 1_000, 0.0)
        assertEquals(0.0, b.wait(900, 0.0))
        b.spend(900, 0.0)
        assertEquals(0.0, b.wait(900, 0.0))
        b.spend(900, 0.0)
        // Two messages a second, and 2,000 bytes at once: the third frame waits for both.
        assertEquals(0.7, b.wait(900, 0.0), 1e-9)
        assertEquals(0.0, b.wait(900, 0.7), 1e-9)
    }
}

class ErrorTests {
    @Test
    fun playerMessagesAndKinds() {
        val full = MultiplayerError("GAME_AT_CAPACITY", "m", "f")
        assertEquals("This game is full right now. Try again soon.", full.playerMessage)
        assertTrue(full.isCapacity && full.isRetryable)
        val gone = MultiplayerError("GAME_ARCHIVED", "m", "f")
        assertFalse(gone.isRetryable)
        assertEquals("Couldn't connect to the game. Try again in a moment.", MultiplayerError("SOMETHING_NEW", "m", "f").playerMessage)
        val net = MultiplayerError.network(java.net.UnknownHostException("api.ludport.com"))
        assertEquals("NETWORK_UNAVAILABLE", net.code)
        assertTrue(net.isRetryable)
        assertEquals("No internet connection. Check your connection and try again.", net.playerMessage)
        assertTrue(net.underlying!!.contains("UnknownHostException"))
        assertTrue(MultiplayerError.network(net) === net)
        assertEquals("GAME_ARCHIVED: m Fix: f", gone.toString())
    }
}

class PlayerStoreTests {
    @Test
    fun fileStoreSavesLoadsAndDeletes() {
        val dir = Files.createTempDirectory("ludport-store").toFile()
        try {
            val store = FilePlayerStore(File(dir, "ludport"))
            assertNull(store.load("pk_a"))
            store.save(PlayerCredentials("p_1", "s1"), "pk_a")
            store.save(PlayerCredentials("p_2", "s2"), "pk_b")
            store.save(PlayerCredentials("p_3", "s3"), "pk_a")
            assertEquals(PlayerCredentials("p_3", "s3"), FilePlayerStore(File(dir, "ludport")).load("pk_a"))
            assertEquals(PlayerCredentials("p_2", "s2"), store.load("pk_b"))
            assertEquals(2, File(dir, "ludport").listFiles()!!.size)
            store.delete("pk_a")
            assertNull(store.load("pk_a"))
            File(dir, "ludport").listFiles()!!.single().writeText("not json")
            assertNull(store.load("pk_b"))
            assertEquals("PlayerCredentials(id=p_3)", PlayerCredentials("p_3", "s3").toString())
        } finally {
            dir.deleteRecursively()
        }
    }
}

/** POST /v1/join against a tiny local HTTP server (no Ludport stack). */
@OptIn(ExperimentalCoroutinesApi::class)
class JoinRequestTests {
    private fun <T> withServer(answers: List<Pair<Int, String>>, body: (baseUrl: String, requests: List<JsonValue>) -> T): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = mutableListOf<JsonValue>()
        var n = 0
        server.createContext("/v1/join") { ex ->
            synchronized(requests) { requests.add(JsonValue.parse(ex.requestBody.readBytes().toString(Charsets.UTF_8))) }
            val (status, text) = answers[minOf(n++, answers.size - 1)]
            if (status == 0) { // drop the connection without an answer
                ex.close()
                return@createContext
            }
            val bytes = text.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val main = Executors.newSingleThreadExecutor()
        val mainDispatcher = main.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            return body("http://127.0.0.1:${server.address.port}/", requests)
        } finally {
            Dispatchers.resetMain()
            main.shutdown()
            server.stop(0)
        }
    }

    private fun client(baseUrl: String, store: PlayerStore?, player: PlayerCredentials? = null) =
        Ludport.Client("pk_test", "Ada", baseUrl, true, "eu", player, store, OkHttpClient())

    private val ok = """{"token":"t1","wsUrl":"wss://node.test/v1/ws","room":"ROOM1","region":{"id":"eu","name":"Europe"},"playerId":"p_new","player":{"id":"p_new","secret":"s_new"}}"""

    @Test
    fun sendsTheJoinAndSavesANewPlayer() = withServer(listOf(200 to ok)) { base, requests ->
        val store = MemoryPlayerStore()
        val c = client(base, store).apply { format = 3 }
        val ticket = runBlocking(Dispatchers.Main) { c.fetchTicket("room1") }
        assertEquals("t1", ticket.token)
        assertEquals("wss://node.test/v1/ws", ticket.wsUrl)
        assertEquals(Region("eu", "Europe"), ticket.region)
        assertEquals(PlayerCredentials("p_new", "s_new"), store.load("pk_test"))
        assertEquals(PlayerCredentials("p_new", "s_new"), c.player)
        assertEquals(
            JsonValue.of(mapOf("publicKey" to "pk_test", "name" to "Ada", "room" to "room1", "region" to "eu", "format" to 3, "test" to true)),
            requests.single(),
        )
    }

    @Test
    fun rejectedSavedPlayerJoinsOnceAsNew() = withServer(
        listOf(401 to """{"error":{"code":"PLAYER_AUTH_FAILED","message":"m","fix":"f"}}""", 200 to ok),
    ) { base, requests ->
        val store = MemoryPlayerStore()
        store.save(PlayerCredentials("p_old", "s_old"), "pk_test")
        val c = client(base, store)
        runBlocking(Dispatchers.Main) { c.fetchTicket(null) }
        assertEquals(2, requests.size)
        assertEquals(JsonValue.of(mapOf("id" to "p_old", "secret" to "s_old")), requests[0]["player"])
        assertNull(requests[1]["player"])
        assertEquals(PlayerCredentials("p_new", "s_new"), store.load("pk_test"))
        // The old player is kept, never silently dropped.
        assertEquals(listOf(PlayerCredentials("p_old", "s_old")), c.replacedPlayers)
        assertEquals(PlayerCredentials("p_old", "s_old"), store.load("pk_test.replaced"))
    }

    @Test
    fun replacedPlayerIsReported() = withServer(
        listOf(401 to """{"error":{"code":"PLAYER_AUTH_FAILED","message":"m","fix":"f"}}""", 200 to ok),
    ) { base, _ ->
        val store = MemoryPlayerStore()
        store.save(PlayerCredentials("p_old", "s_old"), "pk_test")
        val c = client(base, store)
        val seen = ArrayList<String>()
        c.onPlayerReplaced = { previous, current -> seen.add("${previous.id}->${current.id}") }
        runBlocking(Dispatchers.Main) { c.fetchTicket(null) }
        assertEquals(listOf("p_old->p_new"), seen)
    }

    @Test
    fun refusingANewPlayerKeepsTheSavedOne() = withServer(
        listOf(401 to """{"error":{"code":"PLAYER_AUTH_FAILED","message":"m","fix":"f"}}""", 200 to ok),
    ) { base, requests ->
        val store = MemoryPlayerStore()
        store.save(PlayerCredentials("p_old", "s_old"), "pk_test")
        val c = client(base, store)
        c.replacePlayer = false
        val e = assertFailsWith<MultiplayerError> { runBlocking(Dispatchers.Main) { c.fetchTicket(null) } }
        assertEquals("PLAYER_AUTH_FAILED", e.code)
        assertEquals(1, requests.size)
        assertEquals(PlayerCredentials("p_old", "s_old"), c.player)
        assertEquals(PlayerCredentials("p_old", "s_old"), store.load("pk_test"))
        assertTrue(c.replacedPlayers.isEmpty())
    }

    @Test
    fun failedSecondJoinKeepsTheSavedPlayer() = withServer(
        listOf(
            401 to """{"error":{"code":"PLAYER_AUTH_FAILED","message":"m","fix":"f"}}""",
            503 to """{"error":{"code":"NODE_UNAVAILABLE","message":"m","fix":"f"}}""",
        ),
    ) { base, _ ->
        val store = MemoryPlayerStore()
        store.save(PlayerCredentials("p_old", "s_old"), "pk_test")
        val c = client(base, store)
        assertFailsWith<MultiplayerError> { runBlocking(Dispatchers.Main) { c.fetchTicket(null) } }
        assertEquals(PlayerCredentials("p_old", "s_old"), c.player)
        assertEquals(PlayerCredentials("p_old", "s_old"), store.load("pk_test"))
        assertTrue(c.replacedPlayers.isEmpty())
        assertNull(store.load("pk_test.replaced"))
    }

    @Test
    fun secondJoinWithoutAnAnswerKeepsTheSavedPlayer() = withServer(
        listOf(401 to """{"error":{"code":"PLAYER_AUTH_FAILED","message":"m","fix":"f"}}""", 0 to ""),
    ) { base, _ ->
        val store = MemoryPlayerStore()
        store.save(PlayerCredentials("p_old", "s_old"), "pk_test")
        val c = client(base, store)
        assertFails { runBlocking(Dispatchers.Main) { c.fetchTicket(null) } }
        // In memory too, so the next attempt sends the saved player again instead of registering a new one.
        assertEquals(PlayerCredentials("p_old", "s_old"), c.player)
        assertEquals(PlayerCredentials("p_old", "s_old"), store.load("pk_test"))
        assertTrue(c.replacedPlayers.isEmpty())
    }

    @Test
    fun cancellingWhileTheNewPlayerIsSavedLosesNeither() = withServer(
        listOf(401 to """{"error":{"code":"PLAYER_AUTH_FAILED","message":"m","fix":"f"}}""", 200 to ok),
    ) { base, _ ->
        val saved = MemoryPlayerStore()
        saved.save(PlayerCredentials("p_old", "s_old"), "pk_test")
        var cancel: () -> Unit = {}
        val store = object : PlayerStore by saved {
            override fun store(credentials: PlayerCredentials, publicKey: String) {
                cancel()
                saved.store(credentials, publicKey)
            }
        }
        val c = client(base, store)
        val seen = ArrayList<String>()
        c.onPlayerReplaced = { previous, current -> seen.add("${previous.id}->${current.id}") }
        runBlocking(Dispatchers.Main) {
            val job = launch(start = CoroutineStart.LAZY) { c.fetchTicket(null) }
            cancel = { job.cancel() }
            job.join()
            assertTrue(job.isCancelled)
        }
        // The server already issued the new player, so the replacement is recorded in full.
        assertEquals(PlayerCredentials("p_new", "s_new"), c.player)
        assertEquals(PlayerCredentials("p_new", "s_new"), saved.load("pk_test"))
        assertEquals(PlayerCredentials("p_old", "s_old"), saved.load("pk_test.replaced"))
        assertEquals(listOf("p_old->p_new"), seen)
    }

    @Test
    fun gameThatKeepsSavedDataNeverReplacesThePlayer() = withServer(
        listOf(401 to """{"error":{"code":"PLAYER_AUTH_FAILED","message":"m","fix":"f","newPlayerAllowed":false}}""", 200 to ok),
    ) { base, requests ->
        val store = MemoryPlayerStore()
        store.save(PlayerCredentials("p_old", "s_old"), "pk_test")
        val c = client(base, store)
        val e = assertFailsWith<MultiplayerError> { runBlocking(Dispatchers.Main) { c.fetchTicket(null) } }
        assertEquals("PLAYER_AUTH_FAILED", e.code)
        assertEquals(1, requests.size)
        assertEquals(PlayerCredentials("p_old", "s_old"), c.player)
        assertTrue(c.replacedPlayers.isEmpty())
    }

    @Test
    fun serverErrorsKeepTheirCode() = withServer(listOf(404 to """{"error":{"code":"GAME_NOT_FOUND","message":"No game","fix":"Check the key"}}""")) { base, _ ->
        val e = assertFailsWith<MultiplayerError> { runBlocking(Dispatchers.Main) { client(base, null).fetchTicket(null) } }
        assertEquals("GAME_NOT_FOUND", e.code)
        assertEquals("Check the key", e.fix)
        assertFalse(e.isRetryable)
    }

    @Test
    fun answerThatIsNotJsonIsNodeUnavailable() = withServer(listOf(502 to "<html>bad gateway</html>")) { base, _ ->
        val e = assertFailsWith<MultiplayerError> { runBlocking(Dispatchers.Main) { client(base, null).fetchTicket(null) } }
        assertEquals("NODE_UNAVAILABLE", e.code)
        assertTrue(e.message.contains("HTTP 502"))
    }

    @Test
    fun unreachableServerIsNetworkUnavailable() {
        val e = assertFailsWith<MultiplayerError> {
            withServer(listOf(200 to ok)) { _, _ ->
                runBlocking(Dispatchers.Main) { client("http://127.0.0.1:1/", null).fetchTicket(null) }
            }
        }
        assertEquals("NETWORK_UNAVAILABLE", e.code)
        assertTrue(e.isRetryable)
    }

    @Test
    fun ownCredentialsAreSentAndNotStored() = withServer(listOf(200 to ok.replace(""","player":{"id":"p_new","secret":"s_new"}""", ""))) { base, requests ->
        val store = MemoryPlayerStore()
        val c = client(base, store, PlayerCredentials("p_mine", "s_mine"))
        runBlocking(Dispatchers.Main) { c.fetchTicket(null) }
        assertEquals(JsonValue.of(mapOf("id" to "p_mine", "secret" to "s_mine")), requests.single()["player"])
        assertNull(store.load("pk_test"))
    }

    @Test
    fun updateHzOutOfRangeIsRefused() {
        val e = assertFailsWith<MultiplayerError> { runBlocking { client("https://api.test/", null).join(updateHz = 61.0) } }
        assertEquals("INVALID_REQUEST", e.code)
    }
}

class ReadmeTests {
    @Test
    fun quickStartIsTheCompiledOne() {
        val readme = File("../README.md").readText()
        val compiled = File("src/test/kotlin/com/ludport/ReadmeQuickStart.kt").readText().substringAfter("package com.ludport.readme\n\n")
        assertTrue(readme.contains("```kotlin\n$compiled```"), "README quick start differs from ReadmeQuickStart.kt")
    }

    @Test
    fun versionIsTheSameEverywhere() {
        val readme = File("../README.md").readText()
        assertTrue(readme.contains("Status: experimental, ${Ludport.VERSION}."))
        assertTrue(readme.contains("com.github.Baboon-Labs:ludport-android:${Ludport.VERSION}\""))
    }
}
