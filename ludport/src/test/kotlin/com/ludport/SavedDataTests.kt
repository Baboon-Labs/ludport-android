package com.ludport

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Saved data and identity behavior with an in-process stand-in for the HTTP API: tests script each answer, so
 * retries, lost answers and the code flow play out the same way on every run (the JavaScript SDK's tests stub
 * `fetch` the same way). The retries' backoff sleeps run on the test dispatcher's virtual clock.
 */
internal class FakeTransport(
    override val baseUrl: String = "https://api.example.test",
    override val publicKey: String = "pk_test",
) : IdentityTransport {
    var issuedPlayer: PlayerCredentials = PlayerCredentials("p_1", "s".repeat(43))
    var currentPlayer: PlayerCredentials? = issuedPlayer
    var pendingValue: PendingRedeem? = null
    val replaced = ArrayList<PlayerCredentials>()

    data class RecordedRequest(val method: String, val path: String, val op: String?, val auth: String?, val body: JsonValue?)

    val script = ArrayDeque<SavedResponse>()
    var networkFailsRemaining = 0
    /** The next request hangs until its per-attempt timeout fires (as OkHttp would on a stalled connection). */
    var timeoutOnce = false
    /** Called with the request number after each request is recorded (to change state between attempts). */
    var onRequest: ((Int) -> Unit)? = null
    val requests = ArrayList<RecordedRequest>()

    /** Whether this transport pretends to have a player store (for the redemption persistence guard). */
    var canPersist = true

    /** Thrown by player() instead of answering (registration refused). */
    var playerError: MultiplayerError? = null

    override suspend fun player(): PlayerCredentials = playerError?.let { throw it } ?: issuedPlayer
    override suspend fun activePlayer(): PlayerCredentials? = currentPlayer
    override suspend fun knownPlayer(): PlayerCredentials? = currentPlayer
    override val canPersistCredentials: Boolean get() = canPersist
    override suspend fun ready() = Unit
    override suspend fun current(): PlayerCredentials? = currentPlayer

    override suspend fun become(player: PlayerCredentials): PlayerCredentials? {
        val before = currentPlayer
        if (before != null && before.id != player.id) replaced.add(before)
        currentPlayer = player
        issuedPlayer = player
        return before
    }

    override suspend fun forget() {
        currentPlayer = null
    }

    override suspend fun pending(): PendingRedeem? = pendingValue
    override suspend fun setPending(pending: PendingRedeem?) {
        pendingValue = pending
    }

    override fun fail(info: DataErrorInfo): MultiplayerError =
        MultiplayerError(info.code, info.message ?: "", info.fix, details = info.details)

    override suspend fun request(method: String, path: String, body: JsonValue?, op: String?, auth: String?, timeoutMs: Long): SavedResponse {
        requests.add(RecordedRequest(method, path, op, auth, body))
        onRequest?.invoke(requests.size)
        if (timeoutOnce) {
            timeoutOnce = false
            withTimeout(1) { delay(1000) } // throws TimeoutCancellationException, as a stalled attempt does
        }
        if (networkFailsRemaining > 0) {
            networkFailsRemaining--
            throw IOException("network down")
        }
        if (script.isEmpty()) throw IOException("unscripted request $method $path")
        return script.removeFirst()
    }

    companion object {
        fun ok(body: JsonValue): SavedResponse = SavedResponse(200, null, body)
        fun http(status: Int, body: JsonValue, after: Double? = null): SavedResponse = SavedResponse(status, after, body)

        fun saved(key: String, value: JsonValue, version: Int): JsonValue = JsonValue.of(
            mapOf(
                "key" to key, "value" to value, "version" to version, "bytes" to 11,
                "updatedAt" to "2026-12-21T00:00:00Z", "canUndo" to true,
            ),
        )

        fun write(key: String, version: Int, undoKept: Boolean? = null): JsonValue = JsonValue.of(
            buildMap {
                put("key", key)
                put("version", version)
                put("bytes", 11)
                put("updatedAt", "2026-12-21T00:00:00Z")
                if (undoKept != null) put("undoKept", undoKept)
            },
        )

        fun error(code: String, details: Map<String, Any?> = emptyMap()): JsonValue = JsonValue.of(
            mapOf("error" to mapOf("code" to code, "message" to "m", "fix" to "f", "details" to details)),
        )
    }
}

internal class SavedDataTests {
    @Test
    fun retriesALostAnswerWithTheSameOperationId() = runTest {
        val t = FakeTransport()
        t.networkFailsRemaining = 1
        t.script.add(FakeTransport.ok(FakeTransport.write("progress", 5)))
        val w = PlayerData(t).set("progress", mapOf("level" to 1), 0)
        assertEquals(5, w.version)
        assertEquals(2, t.requests.size)
        assertEquals(t.requests[0].op, t.requests[1].op)
        assertTrue(t.requests[0].op!!.startsWith("op_"))
    }

    @Test
    fun retriesAfterATimedOutAttemptWithTheSameOperationId() = runTest {
        val t = FakeTransport()
        t.timeoutOnce = true
        t.script.add(FakeTransport.ok(FakeTransport.write("progress", 5)))
        val w = PlayerData(t).set("progress", mapOf("level" to 1), 0)
        assertEquals(5, w.version)
        assertEquals(2, t.requests.size)
        assertEquals(t.requests[0].op, t.requests[1].op)
    }

    @Test
    fun saysTheOutcomeIsUnknownWhenNoAttemptGetsAnAnswer() = runTest {
        val t = FakeTransport()
        t.networkFailsRemaining = 10
        val e = assertFailsWith<MultiplayerError> { PlayerData(t).set("progress", mapOf("level" to 1), 0) }
        assertEquals("SAVED_DATA_UNREACHABLE", e.code)
        assertEquals(5, t.requests.size)
    }

    @Test
    fun neverRetriesAVersionConflict() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.http(409, FakeTransport.error("SAVED_DATA_VERSION_CONFLICT", mapOf("currentVersion" to 9))))
        val e = assertFailsWith<MultiplayerError> { PlayerData(t).set("progress", mapOf("level" to 1), 3) }
        assertEquals("SAVED_DATA_VERSION_CONFLICT", e.code)
        assertEquals(9, e.details?.get("currentVersion")?.int)
        assertEquals(1, t.requests.size)
    }

    @Test
    fun getReturnsNullWhenThereIsNoSave() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.http(404, FakeTransport.error("SAVED_DATA_NOT_FOUND")))
        assertNull(PlayerData(t).get("progress"))
        assertEquals(1, t.requests.size)
    }

    @Test
    fun retriesBusyThenSucceeds() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.http(503, FakeTransport.error("SAVED_DATA_BUSY"), after = 1.0))
        t.script.add(FakeTransport.ok(FakeTransport.write("progress", 2)))
        val w = PlayerData(t).set("progress", mapOf("level" to 1), 0)
        assertEquals(2, w.version)
        assertEquals(2, t.requests.size)
    }

    @Test
    fun updateReadsAgainAfterAConflictAndReapplies() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.ok(FakeTransport.saved("progress", JsonValue.of(mapOf("level" to 1)), 5)))
        t.script.add(FakeTransport.http(409, FakeTransport.error("SAVED_DATA_VERSION_CONFLICT", mapOf("currentVersion" to 6))))
        t.script.add(FakeTransport.ok(FakeTransport.saved("progress", JsonValue.of(mapOf("level" to 2)), 6)))
        t.script.add(FakeTransport.ok(FakeTransport.write("progress", 7)))
        val seen = ArrayList<Int>()
        val v = PlayerData(t).update("progress") { current ->
            val level = current?.get("level")?.int ?: 0
            seen.add(level)
            JsonValue.of(mapOf("level" to level + 1))
        }
        assertEquals(listOf(1, 2), seen)
        assertEquals(3, v.value["level"]?.int)
        assertEquals(7, v.version)
        assertTrue(v.canUndo)
        assertEquals(4, t.requests.size)
    }

    @Test
    fun updateAbortsWhenThePlayerChangesBeforeTheWrite() = runTest {
        val t = FakeTransport()
        val expected = t.issuedPlayer
        t.script.add(FakeTransport.ok(FakeTransport.saved("progress", JsonValue.of(mapOf("level" to 1)), 5)))
        val other = PlayerCredentials("p_other", "z".repeat(43))
        val e = assertFailsWith<MultiplayerError> {
            PlayerData(t).update("progress") {
                // The device is redeemed (or its player revoked) while change() runs.
                t.issuedPlayer = other
                t.currentPlayer = other
                JsonValue.of(mapOf("level" to 2))
            }
        }
        assertEquals("PLAYER_CHANGED", e.code)
        // Only the read went out, and it ran as the player the operation started with; no write was sent.
        assertEquals(1, t.requests.size)
        assertEquals("GET", t.requests[0].method)
        assertEquals("Player ${expected.id}:${expected.secret}", t.requests[0].auth)
    }

    @Test
    fun updateKeepsTheStartingPlayerAcrossConflictRetries() = runTest {
        val t = FakeTransport()
        val expected = t.issuedPlayer
        val other = PlayerCredentials("p_other", "z".repeat(43))
        t.script.add(FakeTransport.ok(FakeTransport.saved("progress", JsonValue.of(mapOf("level" to 1)), 5)))
        t.script.add(FakeTransport.http(409, FakeTransport.error("SAVED_DATA_VERSION_CONFLICT", mapOf("currentVersion" to 6))))
        t.script.add(FakeTransport.ok(FakeTransport.saved("progress", JsonValue.of(mapOf("level" to 2)), 6)))
        t.script.add(FakeTransport.ok(FakeTransport.write("progress", 7)))
        // After the conflict, player() would resolve a different player; activePlayer stays the same.
        t.onRequest = { n -> if (n == 2) t.issuedPlayer = other }
        val v = PlayerData(t).update("progress") { current ->
            JsonValue.of(mapOf("level" to ((current?.get("level")?.int ?: 0) + 1)))
        }
        assertEquals(3, v.value["level"]?.int)
        assertEquals(4, t.requests.size)
        for (r in t.requests) {
            assertEquals("Player ${expected.id}:${expected.secret}", r.auth)
        }
    }

    @Test
    fun updateReportsNoUndoWhenCentralKeptNoCopy() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.ok(FakeTransport.saved("progress", JsonValue.of(mapOf("level" to 1)), 5)))
        t.script.add(FakeTransport.ok(FakeTransport.write("progress", 6, undoKept = false)))
        val v = PlayerData(t).update("progress") { JsonValue.of(mapOf("level" to 2)) }
        assertEquals(false, v.canUndo) // a previous value existed, but central had no room to keep it for undo

        val t2 = FakeTransport()
        t2.script.add(FakeTransport.ok(FakeTransport.saved("progress", JsonValue.of(mapOf("level" to 1)), 5)))
        t2.script.add(FakeTransport.ok(FakeTransport.write("progress", 6, undoKept = true)))
        assertEquals(true, PlayerData(t2).update("progress") { JsonValue.of(mapOf("level" to 2)) }.canUndo)
    }

    @Test
    fun gameDataReadsWithoutPlayerAuth() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.ok(FakeTransport.saved("config", JsonValue.of(mapOf("season" to 3)), 1)))
        val v = GameData(t).get("config")
        assertEquals(3, v?.value?.get("season")?.int)
        assertEquals(1, t.requests.size)
        assertEquals(null, t.requests[0].auth)
    }

    @Test
    fun authenticatedCallsNeedHttpsApartFromLocalhost() = runTest {
        val remote = FakeTransport(baseUrl = "http://api.example.test")
        val e = assertFailsWith<MultiplayerError> { PlayerData(remote).get("progress") }
        assertEquals("INSECURE_CONNECTION", e.code)
        assertTrue(remote.requests.isEmpty())
        // Public game configuration carries no credentials: plain http stays allowed for it.
        remote.script.add(FakeTransport.ok(FakeTransport.saved("config", JsonValue.of(mapOf("season" to 3)), 1)))
        assertEquals(3, GameData(remote).get("config")?.value?.get("season")?.int)
    }

    @Test
    fun retriesKeepTheSamePlayerEvenIfTheIdentityChanges() = runTest {
        val t = FakeTransport()
        val first = t.issuedPlayer
        val other = PlayerCredentials("p_other", "z".repeat(43))
        t.networkFailsRemaining = 1
        t.script.add(FakeTransport.ok(FakeTransport.write("progress", 5)))
        t.onRequest = { n -> if (n == 1) { t.issuedPlayer = other; t.currentPlayer = other } }
        PlayerData(t).set("progress", mapOf("level" to 1), 0)
        assertEquals(2, t.requests.size)
        assertEquals("Player ${first.id}:${first.secret}", t.requests[0].auth)
        assertEquals("Player ${first.id}:${first.secret}", t.requests[1].auth)
    }

    @Test
    fun deleteAllIsNotRetriedAfterALostAnswer() = runTest {
        val t = FakeTransport()
        t.networkFailsRemaining = 1
        val e = assertFailsWith<MultiplayerError> { PlayerData(t).deleteAll() }
        assertEquals("SAVED_DATA_UNREACHABLE", e.code)
        assertEquals(1, t.requests.size)
    }
}

internal class IdentityTests {
    @Test
    fun redeemKeepsOneRequestIdAndCompletesRecovery() = runTest {
        val t = FakeTransport()
        val next = PlayerCredentials("p_2", "t".repeat(43))
        t.script.add(FakeTransport.ok(JsonValue.of(mapOf("kind" to "recovery", "player" to mapOf("id" to "p_2", "secret" to next.secret), "completeRequired" to true))))
        t.script.add(FakeTransport.ok(JsonValue.of(mapOf("completed" to true, "recoveryCode" to "recovery-next"))))
        val r = Identity(t).redeem("ABCD-EFGH")
        assertEquals("recovery", r.kind)
        assertEquals("recovery-next", r.recoveryCode)
        assertEquals(next, t.currentPlayer)
        assertNull(t.pendingValue)
        assertEquals(2, t.requests.size)
        val first = t.requests[0].body?.get("requestId")?.string
        val second = t.requests[1].body?.get("requestId")?.string
        assertEquals(first, second)
        assertTrue(first!!.startsWith("r_"))
    }

    @Test
    fun redeemRetriesAfterATimedOutAttemptWithTheSameRequestId() = runTest {
        val t = FakeTransport()
        t.timeoutOnce = true
        val next = PlayerCredentials("p_2", "t".repeat(43))
        t.script.add(FakeTransport.ok(JsonValue.of(mapOf("kind" to "move", "player" to mapOf("id" to "p_2", "secret" to next.secret)))))
        val r = Identity(t).redeem("ABCD-EFGH")
        assertEquals("move", r.kind)
        assertEquals(2, t.requests.size)
        assertEquals(t.requests[0].body?.get("requestId")?.string, t.requests[1].body?.get("requestId")?.string)
    }

    @Test
    fun redeemRefusesWithoutAPlayerStore() = runTest {
        val t = FakeTransport()
        t.canPersist = false
        val e = assertFailsWith<MultiplayerError> { Identity(t).redeem("ABCD-EFGH") }
        assertEquals("PLAYER_STORAGE_REQUIRED", e.code)
        assertTrue(t.requests.isEmpty())
    }

    @Test
    fun errorAnswersAreNotRetried() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.http(400, FakeTransport.error("PLAYER_CODE_INVALID")))
        val e = assertFailsWith<MultiplayerError> { Identity(t).redeem("ABCD-EFGH") }
        assertEquals("PLAYER_CODE_INVALID", e.code)
        assertEquals(1, t.requests.size)
    }

    @Test
    fun resumeFinishesARecoveryThatStoppedHalfway() = runTest {
        val t = FakeTransport()
        t.pendingValue = PendingRedeem("r_abcdef0123456789abcdef01", true)
        t.script.add(FakeTransport.ok(JsonValue.of(mapOf("completed" to true, "recoveryCode" to "recovery-fresh"))))
        assertEquals("recovery-fresh", Identity(t).resume())
        assertNull(t.pendingValue)
    }

    @Test
    fun resumeIsNullWhenNothingIsPending() = runTest {
        val t = FakeTransport()
        assertNull(Identity(t).resume())
        assertTrue(t.requests.isEmpty())
    }

    @Test
    fun refusesPlainHttpExceptLocalhost() = runTest {
        val remote = FakeTransport(baseUrl = "http://api.example.test")
        val e = assertFailsWith<MultiplayerError> { Identity(remote).moveCode() }
        assertEquals("INSECURE_CONNECTION", e.code)
        assertTrue(remote.requests.isEmpty())

        val local = FakeTransport(baseUrl = "http://localhost:8787")
        local.script.add(FakeTransport.ok(JsonValue.of(mapOf("code" to "ABCD-EFGH", "expiresAt" to "2026-12-21T00:15:00Z"))))
        assertEquals("ABCD-EFGH", Identity(local).moveCode().code)
    }

    @Test
    fun revokingThisDeviceForgetsThePlayer() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.ok(JsonValue.of(mapOf("removed" to "d1", "current" to true))))
        Identity(t).revokeDevice("d1")
        assertNull(t.currentPlayer)
    }

    @Test
    fun confirmRetriesKeepTheSamePlayerEvenIfTheIdentityChanges() = runTest {
        val t = FakeTransport()
        val first = t.issuedPlayer
        val other = PlayerCredentials("p_other", "z".repeat(43))
        t.networkFailsRemaining = 1
        t.script.add(FakeTransport.ok(JsonValue.of(mapOf("confirmed" to true))))
        t.onRequest = { n -> if (n == 1) { t.issuedPlayer = other; t.currentPlayer = other } }
        Identity(t).confirmRecoveryCode("code-1")
        assertEquals(2, t.requests.size)
        assertEquals("Player ${first.id}:${first.secret}", t.requests[0].auth)
        assertEquals("Player ${first.id}:${first.secret}", t.requests[1].auth)
    }

    @Test
    fun redeemingAMoveCodeKeepsThePreviousPlayer() = runTest {
        val t = FakeTransport()
        val old = t.issuedPlayer
        val next = PlayerCredentials("p_9", "u".repeat(43))
        t.script.add(FakeTransport.ok(JsonValue.of(mapOf("kind" to "move", "player" to mapOf("id" to "p_9", "secret" to next.secret)))))
        val r = Identity(t).redeem("ABCD-EFGH")
        assertEquals(old, r.previous)
        assertEquals(listOf(old), t.replaced)
        assertEquals(next, t.currentPlayer)
    }
}


internal class FilePlayerStoreTests {
    @Test
    fun distinguishesMissingFromUnreadableAndKeepsTheOldFileOnFailure() {
        val dir = Files.createTempDirectory("ludport-store").toFile()
        val store = FilePlayerStore(dir)
        assertNull(store.read("pk_test"))
        store.store(PlayerCredentials("p_1", "s_1"), "pk_test")
        assertEquals(PlayerCredentials("p_1", "s_1"), store.read("pk_test"))

        // A damaged file is reported as unreadable, not as "no player saved yet".
        val f = dir.listFiles()!!.first { it.isFile && it.name.endsWith(".json") }
        f.writeText("{not json")
        val e = assertFailsWith<PlayerStorageException> { store.read("pk_test") }
        assertEquals(PlayerStorageException.Kind.UNREADABLE, e.kind)

        // A rewrite works again and is verified by reading back.
        store.store(PlayerCredentials("p_2", "s_2"), "pk_test")
        assertEquals(PlayerCredentials("p_2", "s_2"), store.read("pk_test"))

        // A store that cannot write throws and leaves the previous file in place.
        val roDir = File(dir, "ro").apply { mkdirs() }
        val roStore = FilePlayerStore(roDir)
        roStore.store(PlayerCredentials("p_3", "s_3"), "pk_test")
        roDir.setWritable(false)
        try {
            val e2 = assertFailsWith<PlayerStorageException> { roStore.store(PlayerCredentials("p_4", "s_4"), "pk_test") }
            assertEquals(PlayerStorageException.Kind.UNAVAILABLE, e2.kind)
            assertEquals(PlayerCredentials("p_3", "s_3"), roStore.read("pk_test"))
        } finally {
            roDir.setWritable(true)
        }
    }
}
