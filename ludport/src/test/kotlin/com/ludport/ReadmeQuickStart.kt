// The README's quick start, compiled with the tests. ReadmeTests keeps the two identical.
package com.ludport.readme

import android.content.Context
import android.util.Log
import com.ludport.Ludport
import com.ludport.MultiplayerError
import com.ludport.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Your game's model. In a ViewModel pass viewModelScope; in an Activity, lifecycleScope. */
class Game(context: Context, private val scope: CoroutineScope) {
    private val client = Ludport.Client(context, publicKey = "pk_...", name = "Ada") // public keys are not secrets
    var room: Room? = null
        private set

    fun start() {
        scope.launch {
            try {
                val r = client.join(room = "FRIENDS", updateHz = 10.0)
                r.onMessage { msg ->
                    if (msg.type == "hit") Log.d("game", "hit by ${msg.from}: ${msg.data["damage"]?.int}")
                }
                r.onJoin { player -> Log.d("game", "${player.name} joined") }
                room = r
            } catch (e: MultiplayerError) {
                showMessage(e.playerMessage) // show this to players
                Log.w("game", "${e.message} ${e.fix}") // this is for you
            }
        }
    }

    fun moved(x: Float, y: Float) {
        room?.setMine("x" to x, "y" to y) // only changed keys are sent
    }

    fun hit(id: String) {
        room?.send("hit", mapOf("damage" to 3), to = id)
    }

    fun quit() {
        room?.leave()
    }

    private fun showMessage(text: String) = Log.i("game", text)
}
