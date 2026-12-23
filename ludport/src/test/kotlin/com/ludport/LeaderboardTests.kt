package com.ludport

import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Global leaderboards (ADR 0049) against scripted answers, like the Swift library's LeaderboardTests. */
internal class LeaderboardTests {
    private val base = "/v1/leaderboards/pk_test"

    private fun boards(t: FakeTransport, name: String? = "Ada") = Leaderboards(t, name)

    private fun standing(rank: Int, name: String, score: Double, you: Boolean = false): Map<String, Any?> = buildMap {
        put("rank", rank)
        put("name", name)
        put("score", score)
        put("achievedAt", "2026-12-22T00:00:00.000Z")
        if (you) put("you", true)
    }

    private fun stored(improved: Boolean = true, replayed: Boolean = false): JsonValue = JsonValue.of(
        buildMap {
            put("improved", improved)
            put("you", standing(2, "Ada", 1200.5))
            put("entries", 9)
            if (replayed) put("replayed", true)
        },
    )

    private val board: Map<String, Any?> = mapOf(
        "id" to "high-scores", "name" to "High scores", "best" to "highest", "format" to "number", "minScore" to 0,
        "maxScore" to null, "entries" to 2, "createdAt" to "2026-12-22T00:00:00.000Z", "resetAt" to null,
    )
    private val page: JsonValue = JsonValue.of(
        mapOf(
            "board" to board,
            "top" to listOf(standing(1, "Bo", 300.0), standing(2, "Ada", 200.0, you = true)),
            "you" to standing(2, "Ada", 200.0),
        ),
    )

    @Test
    fun submitRetriesALostAnswerWithTheSameOperationId() = runTest {
        val t = FakeTransport()
        t.networkFailsRemaining = 1
        t.script.add(FakeTransport.http(503, FakeTransport.error("LEADERBOARD_BUSY")))
        t.script.add(FakeTransport.ok(stored(replayed = true)))
        val r = boards(t).submit("high-scores", 1200.5)
        assertTrue(r.improved)
        assertEquals(true, r.replayed)
        assertEquals(2, r.you.rank)
        assertEquals(1200.5, r.you.score)
        assertEquals(9, r.entries)
        assertEquals(3, t.requests.size)
        assertEquals(1, t.requests.map { it.op }.toSet().size)
        assertTrue(t.requests[0].op!!.startsWith("op_"))
        assertEquals("$base/high-scores/scores", t.requests[0].path)
        assertEquals(1200.5, t.requests[0].body!!["score"]?.double)
        assertEquals("Ada", t.requests[0].body!!["name"]?.string)
        assertTrue(t.requests[0].auth!!.startsWith("Player p_1:"))
    }

    @Test
    fun submitSendsTheGivenNameOrNone() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.ok(stored()))
        t.script.add(FakeTransport.ok(stored(improved = false)))
        boards(t).submit("laps", 61_000.0, name = "Speedy")
        assertEquals("Speedy", t.requests[0].body!!["name"]?.string)
        assertFalse(boards(t, name = null).submit("laps", 70_000.0).improved)
        assertNull(t.requests[1].body!!["name"])
    }

    @Test
    fun anUnknownOutcomeAndARefusalAreDifferentErrors() = runTest {
        val t = FakeTransport()
        t.networkFailsRemaining = 5
        val lost = assertFailsWith<MultiplayerError> { boards(t).submit("high-scores", 1.0) }
        assertEquals("LEADERBOARD_UNREACHABLE", lost.code)
        val blocked = FakeTransport()
        blocked.script.add(FakeTransport.http(403, FakeTransport.error("LEADERBOARD_PLAYER_BLOCKED")))
        val refused = assertFailsWith<MultiplayerError> { boards(blocked).submit("high-scores", 1.0) }
        assertEquals("LEADERBOARD_PLAYER_BLOCKED", refused.code)
        assertEquals(1, blocked.requests.size)
    }

    @Test
    fun aGameWithoutLeaderboardsSaysSo() = runTest {
        val t = FakeTransport()
        t.playerError = MultiplayerError("SAVED_DATA_OFF", "m", "f")
        val e = assertFailsWith<MultiplayerError> { boards(t).submit("high-scores", 1.0) }
        assertEquals("LEADERBOARDS_OFF", e.code)
        assertTrue(t.requests.isEmpty())
    }

    @Test
    fun topMarksThisPlayerAndMeReturnsTheirPlace() = runTest {
        val t = FakeTransport()
        repeat(2) { t.script.add(FakeTransport.ok(page)) }
        val p = boards(t).top("high-scores", limit = 2)
        assertEquals(0.0, p.board.minScore)
        assertNull(p.board.maxScore)
        assertEquals(listOf("Bo", "Ada"), p.top.map { it.name })
        assertEquals(listOf(false, true), p.top.map { it.isYou })
        assertEquals("$base/high-scores?limit=2&offset=0", t.requests[0].path)
        assertNotNull(t.requests[0].auth)
        assertEquals(2, boards(t).me("high-scores")?.rank)
    }

    @Test
    fun lookingNeedsNoPlayer() = runTest {
        val t = FakeTransport()
        t.currentPlayer = null
        t.script.add(FakeTransport.ok(page))
        t.script.add(FakeTransport.ok(JsonValue.of(mapOf("leaderboards" to listOf(board)))))
        boards(t).top("high-scores")
        assertNull(t.requests[0].auth)
        assertEquals(listOf("high-scores"), boards(t).list().map { it.id })
        assertNull(boards(t).me("high-scores"))
        assertEquals(0, boards(t).removeMine())
        assertEquals(2, t.requests.size)
    }

    @Test
    fun removeMineSendsThePlayer() = runTest {
        val t = FakeTransport()
        t.script.add(FakeTransport.ok(JsonValue.of(mapOf("removed" to 3))))
        assertEquals(3, boards(t).removeMine())
        assertEquals("DELETE", t.requests[0].method)
        assertEquals("$base/player", t.requests[0].path)
        assertNotNull(t.requests[0].auth)
    }

    @Test
    fun credentialsNeverTravelOverPlainHttp() = runTest {
        val t = FakeTransport(baseUrl = "http://api.example.test")
        val e = assertFailsWith<MultiplayerError> { boards(t).submit("high-scores", 1.0) }
        assertEquals("INSECURE_CONNECTION", e.code)
        assertTrue(t.requests.isEmpty())
    }
}
