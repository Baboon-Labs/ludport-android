package com.ludport

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Saved data against a real local Ludport stack (docs: the setup harness in tests/native-devices/saved-data). Runs
 * only when both variables are set:
 *
 *     LUDPORT_TEST_BASE_URL=http://localhost:<port> LUDPORT_TEST_SAVED_PUBLIC_KEY=pk_... ./gradlew :ludport:testDebugUnitTest
 *
 * The harness opens saved data platform-wide, makes one game with saved data on and seeds its `season`
 * configuration. Every player here registers with `test = true` and stays out of the game's metrics. The JVM has no
 * Android main thread, so these tests run one of their own, like IntegrationTests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedDataIntegrationTests {
    private val baseUrl: String? = System.getenv("LUDPORT_TEST_BASE_URL")
    private val publicKey: String? = System.getenv("LUDPORT_TEST_SAVED_PUBLIC_KEY") ?: System.getenv("LUDPORT_TEST_PUBLIC_KEY")
    private lateinit var executor: ExecutorService
    private lateinit var main: CoroutineDispatcher
    private lateinit var mainThread: Thread
    private val http = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).build()

    @Before
    fun setUp() {
        assumeTrue("set LUDPORT_TEST_BASE_URL and LUDPORT_TEST_SAVED_PUBLIC_KEY to run", baseUrl != null && publicKey != null)
        executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main").also { mainThread = it } }
        main = executor.asCoroutineDispatcher()
        Dispatchers.setMain(main)
        Threading.isMain = { Thread.currentThread() === mainThread }
    }

    @After
    fun tearDown() {
        if (baseUrl == null || publicKey == null) return
        runBlocking(main) { delay(300) }
        Dispatchers.resetMain()
        executor.shutdownNow()
        Threading.isMain = { true }
    }

    private fun client(
        name: String,
        store: PlayerStore = MemoryPlayerStore(),
        pending: PendingStore = MemoryPendingStore(),
        key: String = publicKey!!,
    ) = Ludport.Client(key, name, baseUrl!!, true, null, null, store, http, pending)

    private fun play(body: suspend () -> Unit) = runBlocking(main) { body() }

    @Test
    fun savesLoadAndSurviveARestart() = play {
        val store = MemoryPlayerStore()
        val first = client("kotlin-saves-a", store)
        val wrote = first.data.player.update("progress") { JsonValue.of(mapOf("level" to 2, "coins" to 30)) }
        assertEquals(2, wrote.value["level"]?.int)
        val id = first.player?.id

        // A new client with the same store is the same player with the same progress.
        val again = client("kotlin-saves-b", store)
        val loaded = again.data.player.get("progress")
        assertEquals(id, again.player?.id)
        assertEquals(30, loaded?.value?.get("coins")?.int)
        assertEquals(wrote.version, loaded?.version)
    }

    /** The harness creates `high-scores` (highest wins). Scores from earlier runs may be on it, so only this player's
     * own place is exact. */
    @Test
    fun leaderboardKeepsTheBestAndFollowsAMovedPlayer() = play {
        val c = client("kotlin-board")
        assertTrue(c.leaderboards.list().any { it.id == "high-scores" && it.best == "highest" })
        assertNull(c.leaderboards.me("high-scores"))
        val first = c.leaderboards.submit("high-scores", 500.0, "Kotlin A")
        assertTrue(first.improved)
        assertEquals(500.0, first.you.score)
        assertEquals("Kotlin A", first.you.name)
        val worse = c.leaderboards.submit("high-scores", 20.0)
        assertTrue(!worse.improved)
        assertEquals(500.0, worse.you.score)

        // The same player on a second device has the same place, and a better score there counts for both.
        val code = c.identity.moveCode()
        val phone = client("kotlin-board-2")
        phone.identity.redeem(code.code)
        assertEquals(500.0, phone.leaderboards.me("high-scores")?.score)
        phone.leaderboards.submit("high-scores", 900.0)
        assertEquals(900.0, c.leaderboards.me("high-scores")?.score)

        assertEquals(1, c.leaderboards.removeMine())
        assertNull(phone.leaderboards.me("high-scores"))
        assertEquals("LEADERBOARD_NOT_FOUND", assertFailsWith<MultiplayerError> { c.leaderboards.top("no-such-board") }.code)
    }

    @Test
    fun firstTimePlayerGetsNullThenSaves() = play {
        val c = client("kotlin-first")
        assertNull(c.data.player.get("settings"))
        val w = c.data.player.set("settings", mapOf("music" to false), 0)
        assertTrue(w.version > 0)
        assertEquals(false, c.data.player.get("settings")?.value?.get("music")?.boolean)
    }

    @Test
    fun versionConflictIsDetectedAndUpdateResolves() = play {
        val c = client("kotlin-conflict")
        val first = c.data.player.set("score", mapOf("n" to 1), 0)
        val e = assertFailsWith<MultiplayerError> { c.data.player.set("score", mapOf("n" to 2), 0) }
        assertEquals("SAVED_DATA_VERSION_CONFLICT", e.code)
        assertEquals(first.version, e.details?.get("currentVersion")?.int)
        // update() reads first, so it lands on the newest version.
        val v = c.data.player.update("score") { current ->
            JsonValue.of(mapOf("n" to ((current?.get("n")?.int ?: 0) + 5)))
        }
        assertEquals(6, v.value["n"]?.int)
    }

    @Test
    fun undoDeleteAndDeleteAll() = play {
        val c = client("kotlin-cleanup")
        val first = c.data.player.set("toy", mapOf("n" to 1), 0)
        val second = c.data.player.set("toy", mapOf("n" to 2), first.version)
        val undone = c.data.player.undo("toy", second.version)
        assertTrue(undone.version > second.version)
        assertEquals(1, c.data.player.get("toy")?.value?.get("n")?.int)
        assertTrue(c.data.player.delete("toy", undone.version))
        assertEquals(false, c.data.player.delete("toy", undone.version))

        c.data.player.set("keep", mapOf("a" to 1), 0)
        val all = c.data.player.deleteAll()
        assertTrue(all >= 1)
        assertTrue(c.data.player.list().isEmpty())
    }

    @Test
    fun gameConfigurationIsReadableByEveryPlayer() = play {
        val c = client("kotlin-config")
        val season = c.data.game.get("season")
        assertEquals(3, season?.value?.get("number")?.int)
        assertTrue(c.data.game.list().any { it.key == "season" })
    }

    @Test
    fun wrongCredentialsNeverReplaceThePlayer() = play {
        val store = MemoryPlayerStore()
        val wrong = PlayerCredentials("p_" + "0".repeat(24), "y".repeat(43))
        store.save(wrong, publicKey!!)
        val c = client("kotlin-wrong", store)
        c.replacePlayer = false
        val e = assertFailsWith<MultiplayerError> { c.data.player.get("progress") }
        assertEquals("PLAYER_AUTH_FAILED", e.code)
        assertEquals(wrong, c.player)
        assertTrue(c.replacedPlayers.isEmpty())
    }

    @Test
    fun moveCodeTakesThePlayerToAnotherDevice() = play {
        val a = client("kotlin-move-a")
        a.data.player.update("progress") { JsonValue.of(mapOf("level" to 4)) }
        val code = a.identity.moveCode()
        assertEquals(9, code.code.length) // ABCD-EFGH

        val b = client("kotlin-move-b")
        val redeemed = b.identity.redeem(code.code, label = "Pixel")
        assertEquals("move", redeemed.kind)
        assertEquals(a.player?.id, b.player?.id)
        assertEquals(4, b.data.player.get("progress")?.value?.get("level")?.int)
    }

    @Test
    fun usedMoveCodeIsRefusedOnAnotherDevice() = play {
        val a = client("kotlin-used-a")
        val code = a.identity.moveCode()
        client("kotlin-used-b").identity.redeem(code.code)

        val c = client("kotlin-used-c")
        val e = assertFailsWith<MultiplayerError> { c.identity.redeem(code.code) }
        assertEquals("PLAYER_CODE_INVALID", e.code)
        assertTrue(c.player == null || c.player?.id != a.player?.id)
    }

    @Test
    fun recoveryCodeFlow() = play {
        val a = client("kotlin-recovery-a")
        a.data.player.update("progress") { JsonValue.of(mapOf("level" to 7)) }

        val recovery = a.identity.recoveryCode()
        assertTrue(recovery.length >= 12)
        a.identity.confirmRecoveryCode(recovery)
        assertTrue(a.identity.devices().hasRecoveryCode)

        // A fresh device redeems the recovery code: it becomes the player and gets the next code to keep safe.
        val b = client("kotlin-recovery-b")
        val redeemed = b.identity.redeem(recovery, label = "New phone")
        assertEquals("recovery", redeemed.kind)
        assertNotNull(redeemed.recoveryCode)
        assertTrue(redeemed.recoveryCode != recovery)
        assertEquals(a.player?.id, b.player?.id)
        assertEquals(7, b.data.player.get("progress")?.value?.get("level")?.int)
    }

    @Test
    fun deviceRevocationStopsTheOtherDevice() = play {
        val a = client("kotlin-revoke-a")
        a.data.player.set("progress", mapOf("level" to 1), 0)
        val code = a.identity.moveCode()
        val b = client("kotlin-revoke-b")
        b.identity.redeem(code.code)

        // A removes the other device; that device's next call is refused and its player stays as it was.
        val list = a.identity.devices()
        val other = list.devices.first { !it.current }
        a.identity.revokeDevice(other.id)

        val e = assertFailsWith<MultiplayerError> { b.data.player.get("progress") }
        assertEquals("PLAYER_AUTH_FAILED", e.code)
        // The revoking device keeps working.
        assertEquals(1, a.data.player.get("progress")?.value?.get("level")?.int)
    }

    @Test
    fun resumeAtStartIsSafeWhenNothingIsPending() = play {
        val c = client("kotlin-resume")
        assertNull(c.identity.resume())
    }
}
