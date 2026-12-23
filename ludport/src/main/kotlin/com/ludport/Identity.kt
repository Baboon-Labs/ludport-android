package com.ludport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID
import kotlin.math.pow

/** A device that can still sign in as this player (ADR 0043, docs/SAVED_DATA.md "Another device"). */
public class DeviceInfo(
    /** "original" for the player's first device (and older copies of the game), else a device id. */
    public val id: String,
    public val label: String,
    public val createdAt: String?,
    public val lastSeenAt: String?,
    /** This device. */
    public val current: Boolean,
)

/** What redeeming a code did on this device. */
public class Redeemed(
    /** "move" or "recovery". */
    public val kind: String,
    /** After a recovery code: the player's new recovery code. Show it once and ask them to keep it safe. */
    public val recoveryCode: String?,
    /** The player this device was before, if it was a different one (kept in client.replacedPlayers). */
    public val previous: PlayerCredentials?,
)

/** What identity calls need from the client, on top of the data transport. State lives on the main thread. */
internal interface IdentityTransport : DataTransport {
    /** Loads this device's saved player before current() and become() are used. */
    public suspend fun ready()

    public suspend fun current(): PlayerCredentials?

    /** Makes these the device's player credentials (stored like a first join), keeping the old ones if different. */
    public suspend fun become(player: PlayerCredentials): PlayerCredentials?

    /** This device's credentials stopped working on purpose (the device removed itself). */
    public suspend fun forget()

    /** An unfinished recovery redemption kept on this device (its request id only, never the code). */
    public suspend fun pending(): PendingRedeem?

    public suspend fun setPending(pending: PendingRedeem?)
}

/** The client's identity state for [Identity]: main-thread state, IO-dispatcher file access. */
internal class ClientIdentityTransport(private val client: Ludport.Client) : IdentityTransport {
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

    override suspend fun ready() {
        client.ensureLoaded()
    }

    override suspend fun current(): PlayerCredentials? = client.onMain { client.currentPlayer() }

    override suspend fun become(player: PlayerCredentials): PlayerCredentials? = client.becomeVerified(player)

    override suspend fun forget() {
        client.forgetPlayer()
    }

    override suspend fun pending(): PendingRedeem? = client.pendingRedeem()

    override suspend fun setPending(pending: PendingRedeem?) {
        client.setPendingRedeem(pending)
    }
}

/**
 * Moving this player to another device (games with saved data). [moveCode] on the old device gives a short code to
 * type on the new one; [redeem] makes this device the same player. For a lost device, [recoveryCode] gives a long
 * code the player keeps somewhere safe outside the device, and [confirmRecoveryCode] makes it the one that counts
 * once the player says they saved it (until then the earlier one keeps working). A redemption that stopped halfway
 * (closed app, lost answer) resumes when the code is typed again on the same device, or with [resume].
 *
 * Codes and credentials only travel over HTTPS; these calls refuse plain `http://` except to localhost.
 */
public class Identity internal constructor(private val t: IdentityTransport) {
    private val base: String get() = "/v1/data/${pathEscape(t.publicKey)}/identity"

    private companion object {
        val PENDING_SHAPE = Regex("^[A-Za-z0-9_-]{16,128}$")
    }

    private fun requireSecure() {
        if (isSecureBase(t.baseUrl)) return
        val e = insecureConnectionError()
        throw t.fail(DataErrorInfo(e.code, e.message, e.fix, null))
    }

    private fun validPending(p: PendingRedeem?): PendingRedeem? =
        p?.takeIf { PENDING_SHAPE.matches(it.requestId) }

    /**
     * One call; repeated (up to 3 times) only where repeating is safe ([retry]). Network failures and timeouts retry
     * with a short backoff; server errors retry only where the request id makes repeating safe. A cancelled
     * coroutine is rethrown as CancellationException.
     */
    private suspend fun <T> call(method: String, path: String, body: JsonValue? = null, auth: Boolean = false, retry: Boolean = false, decode: (JsonValue) -> T): T {
        requireSecure()
        val attempts = if (retry) 3 else 1
        val fallback = DataErrorInfo("NODE_UNAVAILABLE", "Ludport did not answer.", "Retry shortly.", null)
        // The player's credentials are resolved once for the whole call: a retry after a redemption or revocation
        // must never run the same operation as a different player.
        val authHeader: String? = if (auth) {
            val p = t.player()
            "Player ${p.id}:${p.secret}"
        } else {
            null
        }
        var last: Throwable? = null
        for (attempt in 0 until attempts) {
            // Only the transport's own failures are retried; an error answer is thrown as it is.
            val outcome: SavedResponse = try {
                withTimeout(IDENTITY_ATTEMPT_TIMEOUT_MS) {
                    t.request(method, base + path, body, null, authHeader, IDENTITY_ATTEMPT_TIMEOUT_MS)
                }
            } catch (e: TimeoutCancellationException) {
                // A timed-out attempt is a lost answer, not a caller cancellation: retry.
                last = null
                delay((300 * 2.0.pow(attempt.toDouble())).toLong())
                continue
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                last = e
                delay((300 * 2.0.pow(attempt.toDouble())).toLong())
                continue
            }
            if (outcome.status in 200..299) {
                val payload = outcome.body ?: throw t.fail(DataErrorInfo("NODE_UNAVAILABLE", "The answer was not JSON.", "Retry shortly.", null))
                return decode(payload)
            }
            if (outcome.status >= 500 && retry) {
                last = SavedDataCall.errorFrom(outcome.body, fallback)
                delay((300 * 2.0.pow(attempt.toDouble())).toLong())
                continue
            }
            throw t.fail(SavedDataCall.errorFrom(outcome.body, fallback))
        }
        val l = last
        if (l is DataErrorInfo) throw t.fail(l)
        throw t.fail(
            DataErrorInfo(
                "SAVED_DATA_UNREACHABLE",
                "Ludport could not be reached, so it is not known whether this went through.",
                "Try again in a moment. A code that was used anyway can be made again on the other device.",
                null,
            ),
        )
    }

    private fun playerFrom(p: JsonValue?): PlayerCredentials {
        val o = p?.obj
        return PlayerCredentials(o?.get("id")?.string ?: "", o?.get("secret")?.string ?: "")
    }

    /** Recovery, step two: spends the typed code and makes the next one the player's. Safe to repeat. */
    private suspend fun complete(requestId: String): String {
        val r: JsonValue = call("POST", "/redeem/complete", body = JsonValue.of(mapOf("requestId" to requestId)), auth = true, retry = true) { it }
        return r["recoveryCode"]?.string ?: ""
    }

    /** A move code for this player, to type on the new device within 15 minutes. Each new code ends the last one. */
    public suspend fun moveCode(): MoveCode {
        val r: JsonValue = call("POST", "/move-code", auth = true) { it }
        return MoveCode(r["code"]?.string ?: "", r["expiresAt"]?.string ?: "")
    }

    /** A new recovery code, shown once. Ask the player to keep it somewhere safe outside this device (a password
     * manager, or on paper), then call [confirmRecoveryCode]. Until then the earlier code keeps working. */
    public suspend fun recoveryCode(): String {
        val r: JsonValue = call("POST", "/recovery-code", auth = true) { it }
        return r["recoveryCode"]?.string ?: ""
    }

    /** The player saved the new recovery code: it replaces the earlier one. */
    public suspend fun confirmRecoveryCode(code: String) {
        call<JsonValue>("POST", "/recovery-code/confirm", body = JsonValue.of(mapOf("recoveryCode" to code)), auth = true, retry = true) { it }
    }

    /**
     * Makes this device the player a move or recovery code belongs to. The player this device was before (if it was
     * another one) is kept in `client.replacedPlayers`. A lost answer is repeated safely with the same request: the
     * request id is kept on this device before anything is sent, so typing the code again resumes the same
     * redemption instead of starting a second one, and a recovery code is spent only once this device has stored the
     * player and completed (ADR 0043), so it is never lost on the way.
     */
    public suspend fun redeem(code: String, label: String? = null): Redeemed {
        // Completion spends the recovery code and only a stored-and-verified player makes that safe: without a
        // player store (developer-managed credentials) redemption is refused before anything is sent.
        if (!t.canPersistCredentials) {
            throw t.fail(
                DataErrorInfo(
                    "PLAYER_STORAGE_REQUIRED",
                    "This client can't complete a code redemption: it has no player store to keep the new credentials.",
                    "Create the client without developer-managed player credentials so Ludport keeps the player (a file in the app's no-backup directory by default), or redeem codes without this client. The code was not used.",
                    null,
                ),
            )
        }
        t.ready()
        val pending = validPending(t.pending()) ?: PendingRedeem("r_" + UUID.randomUUID().toString().replace("-", ""))
        t.setPending(pending)
        val body = LinkedHashMap<String, Any?>()
        body["code"] = code
        body["requestId"] = pending.requestId
        label?.let { body["label"] = it }
        val r: JsonValue = call("POST", "/redeem", body = JsonValue.of(body), retry = true) { it }
        val player = playerFrom(r["player"])
        val before = t.current()
        t.become(player)
        var recoveryCode = r["recoveryCode"]?.string
        if (r["completeRequired"]?.boolean == true) {
            t.setPending(PendingRedeem(pending.requestId, true))
            recoveryCode = complete(pending.requestId)
        }
        t.setPending(null)
        return Redeemed(r["kind"]?.string ?: "move", recoveryCode, before?.takeIf { it.id != player.id })
    }

    /**
     * Finishes a recovery that stopped after this device stored the player (the app closed, or the answer to the
     * last step was lost). Returns the player's new recovery code to show again, or null when nothing was waiting.
     * Safe to call at every start.
     */
    public suspend fun resume(): String? {
        t.ready()
        val p = validPending(t.pending())
        if (p?.saved != true || t.current() == null) return null
        val recoveryCode = complete(p.requestId)
        t.setPending(null)
        return recoveryCode
    }

    /** The player's devices that can still sign in, and whether a confirmed recovery code exists. */
    public suspend fun devices(): DeviceList {
        val r: JsonValue = call("GET", "/devices", auth = true) { it }
        val devices = r["devices"]?.array?.map { d ->
            DeviceInfo(
                d["id"]?.string ?: "",
                d["label"]?.string ?: "",
                d["createdAt"]?.string,
                d["lastSeenAt"]?.string,
                d["current"]?.boolean ?: false,
            )
        } ?: emptyList()
        return DeviceList(devices, r["hasRecoveryCode"]?.boolean ?: false)
    }

    /**
     * Removes a device: it can no longer load or save this player's data. Refused (PLAYER_LAST_DEVICE) for the
     * player's only device when there is no recovery code. Removing this device forgets the player here.
     */
    public suspend fun revokeDevice(deviceId: String) {
        val r: JsonValue = call("DELETE", "/devices/${pathEscape(deviceId)}", auth = true) { it }
        if (r["current"]?.boolean == true) t.forget()
    }
}

/** A move code: type it on the new device within 15 minutes. It works once. */
public class MoveCode(public val code: String, public val expiresAt: String)

/** The devices that can still sign in as this player, and whether a confirmed recovery code exists. */
public class DeviceList(public val devices: List<DeviceInfo>, public val hasRecoveryCode: Boolean)
