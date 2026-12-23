package com.ludport

/** One of the game's global leaderboards (ADR 0049, docs/LEADERBOARDS.md). */
public class Leaderboard(
    public val id: String,
    public val name: String,
    /** "highest" or "lowest": which score ranks first. */
    public val best: String,
    /** "number", or "time" when scores are milliseconds. */
    public val format: String,
    public val minScore: Double?,
    public val maxScore: Double?,
    /** Players on it. */
    public val entries: Int,
    public val createdAt: String,
    public val resetAt: String?,
)

/** One player's place: their best score. Equal scores rank by who got there first. */
public class Standing(
    public val rank: Int,
    /** Written by a player: show it as plain text. */
    public val name: String,
    public val score: Double,
    public val achievedAt: String,
    /** True for this device's player in [LeaderboardPage.top]. */
    public val isYou: Boolean,
)

public class LeaderboardPage(
    public val board: Leaderboard,
    /** Best first. */
    public val top: List<Standing>,
    /** This player's own place, also when it is outside [top]; null without a score. */
    public val you: Standing?,
)

/** The answer to a submitted score. */
public class ScoreResult(
    /** True when this is the player's new best. A score that isn't better changes nothing. */
    public val improved: Boolean,
    /** The player's best and rank now. */
    public val you: Standing,
    /** Players on the leaderboard. */
    public val entries: Int,
    /** true when this answers a retry of a score that was already stored. */
    public val replayed: Boolean?,
)

/**
 * Global leaderboards: one ranking for the whole game, across rooms, servers and regions. No room is needed, so
 * single-player games can use them too. Create a leaderboard first (dashboard, or the MCP tool manage_leaderboards).
 *
 * Send a score when a run or match ends, not while playing. Scores come from the player's device, so they are fine
 * for casual games but not cheat-proof.
 */
public class Leaderboards internal constructor(private val t: DataTransport, private val name: String?) {
    private val base: String get() = "/v1/leaderboards/${pathEscape(t.publicKey)}"

    private suspend fun <T> call(
        method: String,
        path: String,
        body: JsonValue? = null,
        op: String? = null,
        player: PlayerCredentials? = null,
        decode: (JsonValue) -> T,
    ): T = SavedDataCall.call(
        t, method, path, body = body, op = op, auth = player != null, identity = player,
        unreachable = unreachable(), decode = decode,
    ) ?: throw t.fail(unreachable())

    /** This device's player, registered if needed. A game without leaderboards refuses that as saved data being off. */
    private suspend fun player(): PlayerCredentials = try {
        t.player()
    } catch (e: MultiplayerError) {
        if (e.code != "SAVED_DATA_OFF") throw e
        throw t.fail(
            DataErrorInfo(
                "LEADERBOARDS_OFF",
                "Leaderboards are not open for this game.",
                "Create a leaderboard first (dashboard, or manage_leaderboards with action: 'create').",
                null,
            ),
        )
    }

    /** The game's leaderboards. */
    public suspend fun list(): List<Leaderboard> =
        call("GET", base) { r -> r["leaderboards"]?.array?.map(::leaderboard) ?: emptyList() }

    /**
     * Sends a score when a run or match ends. Only a better score than the player's best is stored, so sending one
     * twice is safe. Times are milliseconds. [name] is what everyone sees; without it, the client's name.
     */
    public suspend fun submit(board: String, score: Double, name: String? = null): ScoreResult {
        val body = LinkedHashMap<String, Any?>()
        body["score"] = score
        (name ?: this.name)?.let { body["name"] = it }
        val path = "$base/${pathEscape(board)}/scores"
        return call("POST", path, JsonValue.of(body), SavedDataCall.opId(), player()) { r ->
            ScoreResult(
                r["improved"]?.boolean ?: false,
                standing(r["you"] ?: JsonValue.Null),
                r["entries"]?.int ?: 0,
                r["replayed"]?.boolean,
            )
        }
    }

    /** The best scores ([limit] at most 100) and this player's own place. Registers no player. */
    public suspend fun top(board: String, limit: Int = 10, offset: Int = 0): LeaderboardPage =
        call("GET", "$base/${pathEscape(board)}?limit=$limit&offset=$offset", player = t.knownPlayer()) { r ->
            LeaderboardPage(
                leaderboard(r["board"] ?: JsonValue.Null),
                r["top"]?.array?.map(::standing) ?: emptyList(),
                r["you"]?.takeIf { it.obj != null }?.let(::standing),
            )
        }

    /** This player's rank and personal best, or null without a score. */
    public suspend fun me(board: String): Standing? =
        if (t.knownPlayer() == null) null else top(board, limit = 1).you

    /**
     * Removes this player's scores from every leaderboard of the game (for a "delete my data" button). Returns how
     * many were removed.
     */
    public suspend fun removeMine(): Int {
        val player = t.knownPlayer() ?: return 0
        return call("DELETE", "$base/player", player = player) { r -> r["removed"]?.int ?: 0 }
    }

    private companion object {
        fun unreachable(): DataErrorInfo = DataErrorInfo(
            "LEADERBOARD_UNREACHABLE",
            "Ludport could not be reached, so it is not known whether this score was stored.",
            "Keep the score and send it again later: only a better score changes the leaderboard, so sending it twice is safe.",
            null,
        )

        fun leaderboard(p: JsonValue): Leaderboard = Leaderboard(
            p["id"]?.string ?: "",
            p["name"]?.string ?: "",
            p["best"]?.string ?: "highest",
            p["format"]?.string ?: "number",
            p["minScore"]?.double,
            p["maxScore"]?.double,
            p["entries"]?.int ?: 0,
            p["createdAt"]?.string ?: "",
            p["resetAt"]?.string,
        )

        fun standing(p: JsonValue): Standing = Standing(
            p["rank"]?.int ?: 0,
            p["name"]?.string ?: "",
            p["score"]?.double ?: 0.0,
            p["achievedAt"]?.string ?: "",
            p["you"]?.boolean ?: false,
        )
    }
}
