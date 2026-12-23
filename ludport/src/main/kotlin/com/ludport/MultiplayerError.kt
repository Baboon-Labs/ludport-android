package com.ludport

import java.io.IOException

/**
 * An error from Ludport: a stable [code], a developer [message], a [fix], and [playerMessage], a sentence that is safe
 * to show players (no codes or jargon). Codes are listed at https://docs.ludport.com/help/errors/.
 */
public class MultiplayerError(
    public val code: String,
    override val message: String,
    public val fix: String,
    /** The system error behind a client-side code (for example the IOException), for logs. */
    public val underlying: String? = null,
    cause: Throwable? = null,
    /** Extra facts from Ludport, such as currentVersion on SAVED_DATA_VERSION_CONFLICT. */
    public val details: JsonObject? = null,
) : Exception(message, cause) {
    /** A sentence to show players. */
    public val playerMessage: String = PLAYER_MESSAGES[code] ?: PLAYER_FALLBACK

    /** True when the room, the server or the game is full; show [playerMessage] and let the player try later. */
    public val isCapacity: Boolean get() = code in CAPACITY_CODES

    /**
     * False for errors that joining again cannot fix (the game is gone, the app is too old). The room stops
     * reconnecting on these. `NETWORK_UNAVAILABLE` is retryable: a joined room keeps trying.
     */
    public val isRetryable: Boolean get() = code !in PERMANENT_CODES

    override fun toString(): String = "$code: $message Fix: $fix" + (underlying?.let { " ($it)" } ?: "")

    public companion object {
        // Same text as the Ludport JavaScript SDK's player messages.
        private const val TRY_AGAIN = "Couldn't connect to the game. Try again in a moment."
        private const val FULL = "This game is full right now. Try again soon."
        internal const val PLAYER_FALLBACK = TRY_AGAIN
        internal val PLAYER_MESSAGES: Map<String, String> = mapOf(
            "HELLO_REQUIRED" to TRY_AGAIN,
            "HELLO_TIMEOUT" to TRY_AGAIN,
            "UNSUPPORTED_VERSION" to "This version of the game is out of date. Please update or reload it.",
            "TOKEN_INVALID" to TRY_AGAIN,
            "TOKEN_REUSED" to TRY_AGAIN,
            "TRANSPORT_NOT_ALLOWED" to TRY_AGAIN,
            "ROOM_FULL" to "This room is full. Try another room.",
            "TURN_MISSED" to "You weren't there when it was your turn. Join again to get back in line.",
            "GAME_AT_CAPACITY" to FULL,
            "PLAYER_AUTH_FAILED" to TRY_AGAIN,
            "TOO_MANY_NEW_PLAYERS" to "Too many players joined from your network. Try again later.",
            "TOO_MANY_CONNECTIONS" to "Too many players are connected from your network. Try again later.",
            "GAME_NOT_FOUND" to "This game isn't available right now.",
            "NODE_UNAVAILABLE" to TRY_AGAIN,
            "ACCOUNT_PLAYER_LIMIT" to FULL,
            "QUOTA_EXCEEDED" to FULL,
            "ACCOUNT_SUSPENDED" to "This game isn't available right now.",
            "SERVER_AT_CAPACITY" to FULL,
            "CONNECTIONS_PAUSED" to "The game is under short maintenance. Try again in a few minutes.",
            "GAME_ARCHIVED" to "This game isn't available right now.",
            "SERVER_MAINTENANCE" to "Reconnecting to the game…",
            "REGION_UNAVAILABLE" to FULL,
            "REGION_NOT_ALLOWED" to TRY_AGAIN,
            "ROOM_ON_OTHER_SERVER" to TRY_AGAIN,
            "NETWORK_UNAVAILABLE" to "No internet connection. Check your connection and try again.",
            "NETWORK_BLOCKED" to TRY_AGAIN,
            "PLAYER_IDLE" to "You were away for a while, so the game disconnected you. Rejoin to keep playing.",
            "PLAYER_STORAGE_UNAVAILABLE" to "Couldn't read your saved player right now. Try again in a moment.",
            "PLAYER_STORAGE_UNREADABLE" to "Your saved player on this device is damaged. Don't start over: move your progress with a recovery code from another device.",
            "PLAYER_CREDENTIALS_NOT_SAVED" to "Couldn't save your player on this device, so nothing changed. Try again in a moment.",
            "PLAYER_STORAGE_REQUIRED" to "This game can't move your progress on this device right now. Your code was not used.",
            "PLAYER_CHANGED" to "The player changed while saving. Try again.",
            "WORLD_UNAVAILABLE" to TRY_AGAIN,
            "WORLD_LIMIT_REACHED" to "This game has reached its limit of saved rooms. Join an existing room instead.",
        )
        private val CAPACITY_CODES = setOf(
            "ROOM_FULL", "GAME_AT_CAPACITY", "ACCOUNT_PLAYER_LIMIT", "SERVER_AT_CAPACITY", "QUOTA_EXCEEDED",
            "CONNECTIONS_PAUSED", "REGION_UNAVAILABLE",
        )
        private val PERMANENT_CODES = setOf(
            "GAME_NOT_FOUND", "GAME_ARCHIVED", "ACCOUNT_SUSPENDED", "UNSUPPORTED_VERSION", "TRANSPORT_NOT_ALLOWED",
            "INVALID_REQUEST", "NETWORK_BLOCKED", "PLAYER_IDLE", "WORLD_LIMIT_REACHED",
        )

        // Message and fix: the same text as the server's list of error codes.
        private const val NETWORK_UNAVAILABLE_MESSAGE = "The device couldn't reach Ludport over the network."
        private const val NETWORK_UNAVAILABLE_FIX =
            "Check the device's internet connection. A room that was already joined keeps trying by itself."

        /** Same code and text as the JS SDK for a join cancelled by the caller. */
        internal fun closedByCaller(): MultiplayerError =
            MultiplayerError("NODE_UNAVAILABLE", "Connection closed by caller.", "Join again.")

        /** Turns a network failure into a MultiplayerError (a MultiplayerError is returned as is). */
        internal fun network(error: Throwable): MultiplayerError {
            if (error is MultiplayerError) return error
            val detail = if (error is IOException) "${error::class.java.simpleName}: ${error.message}" else error.toString()
            return MultiplayerError("NETWORK_UNAVAILABLE", NETWORK_UNAVAILABLE_MESSAGE, NETWORK_UNAVAILABLE_FIX, detail, error)
        }
    }
}
