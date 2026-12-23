package com.ludport

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

// The network a room uses: a ticket from POST /v1/join, then a WebSocket. Production uses OkHttp; the tests use
// in-process fakes to drive exact timings (late answers, failed sends, cancellation) without a server.

/** A single-use ticket from POST /v1/join. */
internal class Ticket(
    val token: String,
    val wsUrl: String,
    val room: String?,
    val region: Region?,
    /** Alone for this many seconds, the player looks for a room farther away (the game's `widenAfterSeconds`). */
    val widenAfterSeconds: Int? = null,
)

/** The answer to a lone player who asks for a room farther away. */
internal class WiderRoom(val room: String?, val askAgainSeconds: Int?)

internal interface RoomTransport {
    /** Asks for a new single-use ticket. Called for the first join and again for every reconnect. */
    suspend fun requestTicket(room: String?): Ticket

    /** The same for a player on the way to a room farther away: if it is full by now, another open room will do. */
    suspend fun requestTicketMovingTo(room: String): Ticket = requestTicket(room)

    /** Is there a room with somebody in it for a player who is alone in this one? Null: no answer. */
    suspend fun findWider(room: String): WiderRoom? = null

    /** Opens a WebSocket to a ticket's `wsUrl`. [listener] is called on the main thread. */
    fun openSocket(url: String, listener: SocketListener): RoomSocket
}

/** Socket events, always delivered on the main thread, in order. */
internal interface SocketListener {
    fun onMessage(frame: ByteArray)

    /** The connection ended (closed by the server, failed, or cancelled). May be called more than once. */
    fun onClosed(reason: String)
}

internal interface RoomSocket {
    /** Queues a frame; false when the socket can no longer send (closed, failed, or its queue is full). */
    fun send(frame: ByteArray): Boolean

    /** Closes with a close frame. */
    fun close(code: Int)

    /** Drops the connection without a close frame, like a lost network. */
    fun cancel()
}

/** RoomSocket over an OkHttp WebSocket. Frames queued before the connection opens are sent once it does. */
internal class OkHttpRoomSocket(http: OkHttpClient, url: String, private val listener: SocketListener) : RoomSocket {
    private val main = CoroutineScope(Dispatchers.Main)

    /** Set once the room has closed or dropped this socket: nothing more is posted to it. */
    @Volatile
    private var finished = false

    private fun post(block: SocketListener.() -> Unit) {
        if (!finished) main.launch { if (!finished) listener.block() }
    }

    private val ws: WebSocket = http.newWebSocket(
        Request.Builder().url(url).build(),
        object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val frame = bytes.toByteArray()
                post { onMessage(frame) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                post { onClosed("closed by the server ($code${if (reason.isEmpty()) "" else " $reason"})") }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                post { onClosed("closed ($code)") }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = "${t::class.java.simpleName}: ${t.message}" + (response?.let { " (HTTP ${it.code})" } ?: "")
                post { onClosed(detail) }
            }
        },
    )

    override fun send(frame: ByteArray): Boolean = ws.send(frame.toByteString())

    override fun close(code: Int) {
        finished = true
        if (!ws.close(code, null)) ws.cancel()
    }

    /** Drops the connection like a lost network; the room hears about it as a closed socket. */
    override fun cancel() {
        ws.cancel()
    }
}

/** Ludport's main-thread contract: rooms are read and changed on the main thread only. */
internal object Threading {
    /** Replaced by tests, which run their own "main" thread on the JVM. */
    @Volatile
    var isMain: () -> Boolean = { Looper.getMainLooper()?.thread === Thread.currentThread() }

    fun checkMain(what: String) {
        check(isMain()) {
            "Ludport: call $what on the main thread. From another thread use " +
                "Handler(Looper.getMainLooper()).post { … } or withContext(Dispatchers.Main) { … }."
        }
    }
}
