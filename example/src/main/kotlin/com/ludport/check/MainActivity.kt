// A device check app on the Ludport Android library: joins a room, moves three times, waves, answers waves with
// "wave-reply", and logs each step as one logcat line with the tag LUDPORT (and on screen).
//
// Your game's public key (pk_…, from the Ludport dashboard; it is not a secret): build with -Pludport.publicKey=pk_…
// or launch with the intent extra publicKey. Players join with `test = true`, so they are left out of the game's
// metrics. Other extras: baseUrl (default: the hosted service), room, name, dropAfter (seconds; simulate one network
// drop), forget (true: forget the saved player first).
// Background and foreground handling is the library's (ProcessLifecycleOwner); nothing here.
package com.ludport.check

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import com.ludport.ConnectionState
import com.ludport.FilePlayerStore
import com.ludport.Ludport
import com.ludport.MultiplayerError
import com.ludport.Room
import com.ludport.RoomEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private lateinit var text: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        text = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(24, 48, 24, 24)
        }
        setContentView(ScrollView(this).apply { addView(text) })
        Check.onLine = { text.text = Check.lines.joinToString("\n") }
        Check.onLine?.invoke()
        Check.start(applicationContext, intent.extras)
    }

    override fun onDestroy() {
        Check.onLine = null
        super.onDestroy()
    }
}

/** The check, once per process (it outlives the activity, like a game's model). */
object Check {
    private const val PLACEHOLDER_KEY = "pk_YOUR_GAME_PUBLIC_KEY"
    private val scope = CoroutineScope(Dispatchers.Main)
    private val t0 = SystemClock.elapsedRealtime()
    val lines = ArrayList<String>()
    var onLine: (() -> Unit)? = null
    private var started = false
    private var room: Room? = null
    private var name = "android-kit"
    private var x = 0
    private val seen = HashMap<String, String>()

    fun log(s: String) {
        val line = String.format(java.util.Locale.US, "[%7.2fs] %s", (SystemClock.elapsedRealtime() - t0) / 1000.0, s)
        Log.i("LUDPORT", line)
        lines.add(line)
        onLine?.invoke()
    }

    fun start(context: Context, extras: Bundle?) {
        if (started) return
        started = true
        val publicKey = extras?.getString("publicKey") ?: BuildConfig.LUDPORT_PUBLIC_KEY
        val baseUrl = extras?.getString("baseUrl") ?: BuildConfig.LUDPORT_BASE_URL
        val code = extras?.getString("room") ?: "NATIVE-ANDROID-DEMO"
        name = extras?.getString("name") ?: "android-kit"
        val dropAfter = extras?.getString("dropAfter")?.toDoubleOrNull()
        if (publicKey == PLACEHOLDER_KEY) {
            log("no public key: build with -Pludport.publicKey=pk_… or pass the intent extra publicKey")
            return
        }
        val store = FilePlayerStore(context)
        if (extras?.getString("forget") == "true") store.delete(publicKey)
        val savedBefore = store.load(publicKey)?.id
        val client = Ludport.Client(context, publicKey, name = name, baseUrl = baseUrl, test = true, playerStore = store)
        scope.launch {
            log("Ludport ${Ludport.VERSION} join room=$code base=$baseUrl saved player=${savedBefore ?: "none"}")
            val t = SystemClock.elapsedRealtime()
            val r = try {
                client.join(room = code)
            } catch (e: MultiplayerError) {
                log("join failed ${e.code}: ${e.message} fix=${e.fix} player sees: ${e.playerMessage} (${e.underlying})")
                return@launch
            }
            room = r
            log(
                "joined in ${SystemClock.elapsedRealtime() - t}ms room=${r.code} me=${r.myId} " +
                    "(${if (r.myId == savedBefore) "saved" else "NEW"}) region=${r.region?.id} players=${r.players.size}",
            )
            r.on { handle(r, it) }
            play(r)
            if (dropAfter != null) {
                delay((dropAfter * 1000).toLong())
                log("simulating a network drop")
                r.simulateNetworkDrop()
            }
        }
    }

    private fun handle(room: Room, event: RoomEvent) {
        when (event) {
            is RoomEvent.Join -> log("joined ${event.player.name} ${event.player.id}")
            is RoomEvent.Leave -> log("left ${event.playerId}")
            is RoomEvent.Host -> log("host ${if (event.playerId == room.myId) "me" else event.playerId}")
            is RoomEvent.Away -> log("away ${event.player.name}")
            is RoomEvent.Back -> log("back ${event.player.name}")
            is RoomEvent.Moved -> log("moved to ${event.code} in ${event.region?.name ?: "-"}")
            is RoomEvent.Message -> {
                val m = event.message
                val from = room.player(m.from)?.name ?: m.from
                log("msg ${m.type} from $from data=${m.data}")
                if (m.type == "wave") {
                    room.send("wave-reply", mapOf("from" to name), to = m.from)
                    log("-> wave-reply to $from")
                }
            }
            is RoomEvent.Error -> log("error ${event.error.code}: ${event.error.message}")
            is RoomEvent.Reconnecting -> log("reconnecting #${event.attempt} (${room.connection.value})")
            is RoomEvent.Reconnected -> {
                log(
                    "reconnected me=${room.myId} players=${room.players.size} seatKept=${event.seatKept} " +
                        "awayMs=${event.awayMs} missed=${event.missedEvents}",
                )
                scope.launch { play(room) }
            }
            RoomEvent.Closed -> log("closed")
            RoomEvent.State -> {
                if (room.connection.value == ConnectionState.Suspended) log("suspended (app in background)")
                for (p in room.others) {
                    val xy = "${p.state["x"] ?: "-"},${p.state["y"] ?: "-"}"
                    if (seen[p.id] != xy) {
                        seen[p.id] = xy
                        log("state ${p.name}: x,y=$xy")
                    }
                }
            }
        }
    }

    private suspend fun play(room: Room) {
        repeat(3) {
            x += 10
            room.setMine("x" to x, "y" to x * 2)
            log("-> set me x=$x y=${x * 2}")
            delay(400)
        }
        room.send("wave", mapOf("from" to name))
        log("-> wave (to room)")
    }
}
