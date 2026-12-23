package com.ludport

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * One saved value (ADR 0042, docs/SAVED_DATA.md): the stored JSON, its [version] (pass it back when you change the
 * key) and how much room it takes.
 */
public class SavedValue(
    public val key: String,
    public val value: JsonValue,
    /** Pass this back when you change or delete the key. */
    public val version: Int,
    public val bytes: Int,
    public val updatedAt: String,
    /** True when `undo()` would bring back the previous version. */
    public val canUndo: Boolean,
)

/** The answer to a saved change. */
public class SavedWrite(
    public val key: String,
    public val version: Int,
    public val bytes: Int,
    public val updatedAt: String,
    /** false when the save was taken at a storage limit without keeping the old value for undo. */
    public val undoKept: Boolean?,
    /** true when this answers a retry of a save that was already stored. */
    public val replayed: Boolean?,
)

/** One HTTP answer: the status, the parsed `Retry-After` and the JSON body (null when there was none). */
public class SavedResponse(
    public val status: Int,
    public val retryAfter: Double?,
    public val body: JsonValue?,
)

/** What an error from a data call carries, for the game to decide (SAVED_DATA_VERSION_CONFLICT has currentVersion). */
internal class DataErrorInfo(
    public val code: String,
    message: String,
    public val fix: String,
    public val details: JsonObject?,
) : Throwable(message)

/** What saved data calls need from the client. Ludport's client provides OkHttp; tests provide fakes. */
internal interface DataTransport {
    public val baseUrl: String
    public val publicKey: String

    /** This device's player, registering one first if there is none yet (never replacing a saved one). */
    public suspend fun player(): PlayerCredentials

    /** This device's current player without registering or loading from the store (null when there is none). */
    public suspend fun activePlayer(): PlayerCredentials?

    /** This device's player when it has one, loaded from the store if needed; never registers one. */
    public suspend fun knownPlayer(): PlayerCredentials?

    /** Whether the client can durably store new credentials (a player store is configured). */
    public val canPersistCredentials: Boolean

    /**
     * One HTTP exchange. [auth] is the complete Authorization header value, resolved once per logical call so a
     * retry can never be sent as a different player. Throws on network failure, timeout or cancellation; else
     * returns the answer.
     */
    public suspend fun request(method: String, path: String, body: JsonValue?, op: String?, auth: String?, timeoutMs: Long): SavedResponse

    public fun fail(info: DataErrorInfo): MultiplayerError
}

/** How long one data attempt may take before it counts as lost and is retried (the JavaScript SDK's default). */
internal const val DATA_ATTEMPT_TIMEOUT_MS: Long = 10_000

/** How long one identity attempt may take (the identity calls are user actions on a settings screen). */
internal const val IDENTITY_ATTEMPT_TIMEOUT_MS: Long = 30_000

/** Hosts where a plain http:// test stack is allowed. */
internal val LOCAL_HOSTS: Set<String> = setOf("localhost", "127.0.0.1", "[::1]", "::1")

/**
 * Credentials and codes travel only over an encrypted connection; plain http:// is accepted for localhost test
 * stacks only (the same rule for identity, authenticated saved data and player registration).
 */
internal fun isSecureBase(baseUrl: String): Boolean {
    val url = baseUrl.toHttpUrlOrNull() ?: return false
    return url.scheme == "https" || url.host in LOCAL_HOSTS
}

internal fun insecureConnectionError(): MultiplayerError = MultiplayerError(
    "INSECURE_CONNECTION",
    "Player credentials and codes are only sent over an encrypted connection.",
    "Use Ludport's https:// address (the default in production). Plain http:// works only for a local test stack on localhost.",
)

/** The client's saved data access for [PlayerData] and [GameData]: player state and the HTTP exchange. */
internal class ClientDataTransport(private val client: Ludport.Client) : DataTransport {
    override val baseUrl: String get() = client.baseUrl
    override val publicKey: String get() = client.publicKey

    override suspend fun player(): PlayerCredentials = client.dataPlayer()

    override suspend fun activePlayer(): PlayerCredentials? = client.onMain { client.currentPlayer() }

    override suspend fun knownPlayer(): PlayerCredentials? = client.knownPlayer()

    override val canPersistCredentials: Boolean get() = client.hasPlayerStore

    override suspend fun request(method: String, path: String, body: JsonValue?, op: String?, auth: String?, timeoutMs: Long): SavedResponse =
        client.dataRequest(method, path, body, op, auth, timeoutMs)

    override fun fail(info: DataErrorInfo): MultiplayerError =
        MultiplayerError(info.code, info.message ?: "", info.fix, details = info.details)
}

/** One call with retries, operation ids and decoding (the JavaScript SDK's `call` in data.ts). */
internal object SavedDataCall {
    public const val MAX_ATTEMPTS: Int = 5
    public const val MAX_UPDATE_ROUNDS: Int = 5
    public val RETRYABLE: Set<String> =
        setOf("SAVED_DATA_BUSY", "SAVED_DATA_RATE_LIMITED", "LEADERBOARD_BUSY", "LEADERBOARD_RATE_LIMITED")

    private fun unreachable(): DataErrorInfo = DataErrorInfo(
        "SAVED_DATA_UNREACHABLE",
        "Ludport could not be reached, so it is not known whether this was saved.",
        "Keep the data in the game and save again later with update(), which reads what is stored first. Show 'Saved' only after a save resolves.",
        null,
    )

    public fun opId(): String = "op_${UUID.randomUUID()}"

    /** The device's player changed while one logical operation was running: nothing of it was written. */
    public fun playerChangedError(): DataErrorInfo = DataErrorInfo(
        "PLAYER_CHANGED",
        "The player on this device changed while this save was in progress, so nothing was written.",
        "Save again; the change will be saved for the player the device has now.",
        null,
    )

    /** Milliseconds until the next attempt: exponential backoff with jitter, capped at 8 seconds. */
    public fun backoffMs(attempt: Int): Long {
        val step = min(8000.0, 250.0 * 2.0.pow(attempt.toDouble()))
        return (step * (0.5 + Random.nextDouble() / 2)).toLong()
    }

    public fun errorFrom(body: JsonValue?, fallback: DataErrorInfo): DataErrorInfo {
        val e = body?.obj?.get("error")
        val code = e?.get("code")?.string
        if (e == null || code == null) return fallback
        return DataErrorInfo(
            code,
            e["message"]?.string ?: fallback.message ?: "",
            e["fix"]?.string ?: fallback.fix,
            e["details"]?.obj,
        )
    }

    /**
     * One call with retries: network failures, timeouts, SAVED_DATA_BUSY, rate limits and server errors are retried
     * with the same operation id, so a save that was stored but whose answer was lost is answered again instead of
     * stored twice. When every attempt fails without an answer, the outcome is unknown: the call throws
     * SAVED_DATA_UNREACHABLE and the game should keep its data and save again later (update() reads first, so that
     * is always safe). A SAVED_DATA_NOT_FOUND answer becomes null when [notFoundAsNil] is set. A cancelled coroutine
     * is rethrown as CancellationException, never swallowed by the retries.
     */
    public suspend fun <T> call(
        t: DataTransport,
        method: String,
        path: String,
        body: JsonValue? = null,
        op: String? = null,
        auth: Boolean = false,
        identity: PlayerCredentials? = null,
        notFoundAsNil: Boolean = false,
        timeoutMs: Long = DATA_ATTEMPT_TIMEOUT_MS,
        attempts: Int = MAX_ATTEMPTS,
        unreachable: DataErrorInfo = unreachable(),
        decode: (JsonValue) -> T,
    ): T? {
        // The player's credentials are resolved once for the whole call, or supplied with [identity] so one
        // logical operation (see update()) runs as the same player from start to end. Authenticated calls (and
        // registration) need https, apart from localhost.
        val authHeader: String? = if (auth) {
            if (!isSecureBase(t.baseUrl)) {
                val e = insecureConnectionError()
                throw t.fail(DataErrorInfo(e.code, e.message, e.fix, null))
            }
            val p = identity ?: t.player()
            "Player ${p.id}:${p.secret}"
        } else {
            null
        }
        var lastError: DataErrorInfo? = null
        for (attempt in 0 until attempts) {
            val outcome: SavedResponse = try {
                t.request(method, path, body, op, authHeader, timeoutMs)
            } catch (e: TimeoutCancellationException) {
                // A timed-out attempt is a lost answer, not a caller cancellation: retry (writes keep their op id).
                lastError = null
                if (attempt + 1 < attempts) delay(backoffMs(attempt))
                continue
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A network failure: the answer is lost, so retry (writes keep their op id).
                lastError = null
                if (attempt + 1 < attempts) delay(backoffMs(attempt))
                continue
            }
            if (outcome.status in 200..299) {
                val payload = outcome.body
                    ?: throw t.fail(DataErrorInfo("NODE_UNAVAILABLE", "The answer was not JSON.", "Retry shortly.", null))
                return decode(payload)
            }
            val err = errorFrom(outcome.body, DataErrorInfo("NODE_UNAVAILABLE", "Ludport did not answer.", "Retry shortly.", null))
            if (err.code == "SAVED_DATA_NOT_FOUND" && notFoundAsNil) return null
            if (err.code in RETRYABLE || outcome.status >= 500) {
                lastError = err
                if (attempt + 1 < attempts) {
                    val after = outcome.retryAfter ?: (err.details?.get("retryAfterSeconds")?.double ?: 0.0)
                    val wait = maxOf(backoffMs(attempt), (min(after, 30.0) * 1000).toLong())
                    delay(wait)
                }
                continue
            }
            throw t.fail(err)
        }
        val last = lastError
        if (last != null && last.code in RETRYABLE) throw t.fail(last)
        throw t.fail(unreachable)
    }

    // Decoding helpers: the API answers are small and known, read straight from the parsed JSON.
    public fun savedValue(p: JsonValue): SavedValue = SavedValue(
        p["key"]?.string ?: "",
        p["value"] ?: JsonValue.Null,
        p["version"]?.int ?: 0,
        p["bytes"]?.int ?: 0,
        p["updatedAt"]?.string ?: "",
        p["canUndo"]?.boolean ?: false,
    )

    public fun savedWrite(p: JsonValue): SavedWrite = SavedWrite(
        p["key"]?.string ?: "",
        p["version"]?.int ?: 0,
        p["bytes"]?.int ?: 0,
        p["updatedAt"]?.string ?: "",
        p["undoKept"]?.boolean,
        p["replayed"]?.boolean,
    )

    public fun entries(p: JsonValue): List<SavedValue> =
        p["entries"]?.array?.map(::savedValue) ?: emptyList()
}

/** Percent-encodes a path segment the same way the JavaScript SDK does. */
internal fun pathEscape(s: String): String =
    s.map { c ->
        if (c.isLetterOrDigit() || c == '-' || c == '.' || c == '_' || c == '~') c.toString()
        else c.toString().toByteArray(Charsets.UTF_8).joinToString("") { "%%%02X".format(it.toInt() and 0xff) }
    }.joinToString("")

/**
 * One player's own saved data in this game. Private to the player: creators and agents never see it.
 *
 * Save at milestones (a level finished, settings closed), load at the title screen, never per frame. Every change
 * names the version it replaces; [update] does that for you, so a newer save on another device is never silently
 * overwritten.
 */
public class PlayerData internal constructor(private val t: DataTransport) {
    private val base: String get() = "/v1/data/${pathEscape(t.publicKey)}/player"

    /** The saved value under [key], or null when there is none yet (start a new player with defaults). */
    public suspend fun get(key: String): SavedValue? = get(key, identity = null)

    private suspend fun get(key: String, identity: PlayerCredentials?): SavedValue? =
        SavedDataCall.call(t, "GET", "$base/${pathEscape(key)}", auth = true, identity = identity, notFoundAsNil = true, decode = SavedDataCall::savedValue)

    /** All of this player's saved keys and values. */
    public suspend fun list(): List<SavedValue> =
        SavedDataCall.call(t, "GET", base, auth = true, decode = SavedDataCall::entries) ?: emptyList()

    /**
     * Saves [value] under [key] in place of [version] (0 for a key that doesn't exist yet). Throws
     * SAVED_DATA_VERSION_CONFLICT (details.currentVersion) if another save came first; use [update] to handle that.
     */
    public suspend fun set(key: String, value: Any?, version: Int): SavedWrite =
        put(key, JsonValue.of(mapOf("value" to JsonValue.of(value), "version" to version)), identity = null)

    private suspend fun put(key: String, body: JsonValue, identity: PlayerCredentials?): SavedWrite =
        SavedDataCall.call(t, "PUT", "$base/${pathEscape(key)}", body = body, op = SavedDataCall.opId(), auth = true, identity = identity, decode = SavedDataCall::savedWrite)
            ?: throw t.fail(DataErrorInfo("NODE_UNAVAILABLE", "Ludport did not answer.", "Retry shortly.", null))

    /**
     * Reads [key], passes the stored value (null for a new player) to [change], and saves what it returns. If
     * another device saved first, it reads again and calls [change] again, so the newest progress is the base.
     *
     * The whole read-change-save runs as the player this device had when it started: if the device's player
     * changes meanwhile (a redemption or revocation), the save stops with PLAYER_CHANGED before writing.
     * `canUndo` in the answer is true only when central kept the previous version (`undoKept`).
     */
    public suspend fun update(key: String, change: (JsonValue?) -> JsonValue): SavedValue {
        val identity = t.player()
        for (round in 0 until SavedDataCall.MAX_UPDATE_ROUNDS) {
            if (t.activePlayer() != identity) throw t.fail(SavedDataCall.playerChangedError())
            val current = get(key, identity)
            val value = change(current?.value)
            if (t.activePlayer() != identity) throw t.fail(SavedDataCall.playerChangedError())
            try {
                val body = JsonValue.of(mapOf("value" to value, "version" to (current?.version ?: 0)))
                val w = put(key, body, identity)
                return SavedValue(w.key, value, w.version, w.bytes, w.updatedAt, current != null && w.undoKept != false)
            } catch (e: MultiplayerError) {
                if (e.code != "SAVED_DATA_VERSION_CONFLICT" || round + 1 >= SavedDataCall.MAX_UPDATE_ROUNDS) throw e
            }
        }
        throw t.fail(DataErrorInfo("SAVED_DATA_VERSION_CONFLICT", "Too many saves landed in between.", "Reload and try the change again.", null))
    }

    /** Goes back to the previous version of [key] (once; undo again to return). [version] is the current version. */
    public suspend fun undo(key: String, version: Int): SavedWrite {
        val body = JsonValue.of(mapOf("version" to version))
        return SavedDataCall.call(t, "POST", "$base/${pathEscape(key)}/undo", body = body, op = SavedDataCall.opId(), auth = true, decode = SavedDataCall::savedWrite)
            ?: throw t.fail(DataErrorInfo("NODE_UNAVAILABLE", "Ludport did not answer.", "Retry shortly.", null))
    }

    /** Deletes [key] and its previous version. [version] is the current version. False when it was already gone. */
    public suspend fun delete(key: String, version: Int): Boolean {
        val r: JsonValue? = SavedDataCall.call(t, "DELETE", "$base/${pathEscape(key)}?version=$version", auth = true) { it }
        return r?.get("deleted")?.boolean ?: false
    }

    /**
     * Deletes all of this player's saved data in this game (for a "delete my data" button).
     *
     * Not retried automatically: if the answer to a delete is lost, a second delete could erase progress another
     * device saved in between. On SAVED_DATA_UNREACHABLE, load (get/list) to see what is left and call it again
     * if needed.
     */
    public suspend fun deleteAll(): Int {
        val r: JsonValue? = SavedDataCall.call(t, "DELETE", base, auth = true, attempts = 1) { it }
        return r?.get("deleted")?.int ?: 0
    }
}

/** The creator's game configuration: every player can read it; only the creator changes it (dashboard, MCP, API). */
public class GameData internal constructor(private val t: DataTransport) {
    private val base: String get() = "/v1/data/${pathEscape(t.publicKey)}/game"

    /** The configuration value under [key], or null when there is none. */
    public suspend fun get(key: String): SavedValue? =
        SavedDataCall.call(t, "GET", "$base/${pathEscape(key)}", notFoundAsNil = true, decode = SavedDataCall::savedValue)

    /** All configuration keys and values. */
    public suspend fun list(): List<SavedValue> =
        SavedDataCall.call(t, "GET", base, decode = SavedDataCall::entries) ?: emptyList()
}

/** Saved data in this game: [player] is this player's own progress, [game] the creator's configuration. */
public class SavedData internal constructor(t: DataTransport) {
    public val player: PlayerData = PlayerData(t)
    public val game: GameData = GameData(t)
}

/** An unfinished recovery redemption, kept on this device: its request id only, never the code (ADR 0043). */
public class PendingRedeem(
    public val requestId: String,
    /** Set once this device holds the new player and only the completion step is left. */
    public val saved: Boolean? = null,
)

/** Where an unfinished recovery redemption is kept between launches (the request id is not the player's
 * credentials; those stay in the player store). */
public interface PendingStore {
    public fun load(publicKey: String): PendingRedeem?
    public fun save(pending: PendingRedeem?, publicKey: String)
}

/**
 * The default: one small file per game in the app's no-backup directory (like [FilePlayerStore]), so Android's
 * backup and device-to-device transfer never copy an unfinished redemption to another phone. The request id alone
 * cannot be used without the code, so it needs no stronger protection (the JavaScript SDK keeps it in browser
 * storage the same way).
 */
public class FilePendingStore(private val directory: File) : PendingStore {
    public constructor(context: Context) : this(File(context.noBackupFilesDir, "ludport"))

    private fun file(publicKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKey.toByteArray(Charsets.UTF_8))
        val name = digest.take(16).joinToString("") { "%02x".format(it) }
        return File(directory, "redeem-$name.json")
    }

    @Synchronized
    override fun load(publicKey: String): PendingRedeem? {
        val f = file(publicKey)
        if (!f.isFile) return null
        return try {
            val o = JsonValue.parse(f.readText(Charsets.UTF_8))
            val id = o["requestId"]?.string
            if (id.isNullOrEmpty()) null else PendingRedeem(id, o["saved"]?.boolean)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    override fun save(pending: PendingRedeem?, publicKey: String) {
        try {
            val f = file(publicKey)
            if (pending == null) {
                f.delete()
                return
            }
            directory.mkdirs()
            val map = LinkedHashMap<String, Any?>()
            map["requestId"] = pending.requestId
            pending.saved?.let { map["saved"] = it }
            val tmp = File(directory, f.name + ".tmp")
            tmp.writeText(JsonValue.of(map).toJson(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        } catch (_: Exception) {
            // Not saved: the redemption can be restarted with the same code if the app stops halfway.
        }
    }
}

/** Keeps pending redemptions in memory only (tests, or games that manage identity themselves). */
public class MemoryPendingStore : PendingStore {
    private val items = HashMap<String, PendingRedeem>()

    @Synchronized
    override fun load(publicKey: String): PendingRedeem? = items[publicKey]

    @Synchronized
    override fun save(pending: PendingRedeem?, publicKey: String) {
        if (pending == null) items.remove(publicKey) else items[publicKey] = pending
    }
}

/** The OkHttp exchange for the client: one call, cancelled with its coroutine, answered as a [SavedResponse]. */
internal object SavedDataHttp {
    private val JSON_MEDIA: MediaType = "application/json".toMediaType()

    public suspend fun exchange(
        http: OkHttpClient,
        method: String,
        url: String,
        body: JsonValue?,
        op: String?,
        auth: String?,
    ): SavedResponse {
        val builder = Request.Builder().url(url)
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "POST" -> builder.post((body?.toJson() ?: "{}").toRequestBody(JSON_MEDIA))
            "PUT" -> builder.put((body?.toJson() ?: "{}").toRequestBody(JSON_MEDIA))
            else -> throw IllegalArgumentException("method $method")
        }
        if (body != null) builder.header("content-type", "application/json")
        if (op != null) builder.header("idempotency-key", op)
        if (auth != null) builder.header("authorization", auth)
        val response = awaitRaw(http.newCall(builder.build()))
        return SavedResponse(response.status, response.retryAfter, response.body)
    }

    private class RawHttpResponse(public val status: Int, public val retryAfter: Double?, public val body: JsonValue?)

    /** Runs the call without blocking a thread; cancelling the coroutine cancels the call. */
    private suspend fun awaitRaw(call: Call): RawHttpResponse =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            try {
                                val text = it.body.string()
                                val body = text.takeIf { t -> t.isNotEmpty() }?.let { t ->
                                    try {
                                        JsonValue.parse(t)
                                    } catch (_: IllegalArgumentException) {
                                        null
                                    }
                                }
                                cont.resume(RawHttpResponse(it.code, it.header("retry-after")?.toDoubleOrNull(), body))
                            } catch (e: IOException) {
                                cont.resumeWithException(e)
                            }
                        }
                    }
                },
            )
        }
}
