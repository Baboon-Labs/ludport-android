# Ludport for Android

Online multiplayer for Android apps and games written in Kotlin or Java: rooms, players, shared state and events, the
same as the [JavaScript SDK](https://docs.ludport.com/sdk/room-api/). Built on OkHttp and kotlinx-coroutines.
Documentation: [docs.ludport.com](https://docs.ludport.com/sdk/native/).

**Status: experimental, 0.8.0.** Tested on the JVM against a mock server and a local Ludport stack. Earlier versions
also ran on an Android 15 emulator, including a build shrunk with R8. Leaderboards (0.4.0) and what is
new in [0.5.0](#new-in-050) and [0.6.0](#new-in-060) have not run on the emulator yet, and no version has run on a physical Android device. See
[Testing](#testing).

| | |
| --- | --- |
| Android | minSdk 24 (Android 7.0); compiled against API 37 |
| Kotlin | 2.2, Java 17 bytecode; callable from Java |
| Dependencies | OkHttp 5.5, kotlinx-coroutines 1.10, androidx.lifecycle (process) 2.11 |
| Permissions | `INTERNET` only (merged into your manifest) |
| R8 / ProGuard | no rules needed |

## New in 0.8.0

`room.map`: [big worlds that players build](#big-worlds-that-players-build-new-in-080), blocks, tiles or terrain, up to 4 MB, together
with players on every other platform. Nothing changes for a game that doesn't use it.

## New in 0.7.0

A new [license](#license). The code is the same as in 0.6.0.

## New in 0.6.0

Nothing changes for a game that doesn't use the new things. If your code has a `when` over every
`RoomEvent` without an `else`, add the new cases: `Host`, `Away`, `Back` and `Moved`. `RoomEvent.Reconnected` now has values: write
`is RoomEvent.Reconnected`.

- **Racing games.** `join(sendTimes = true)` and `room.smoothed(player, SmoothOptions(now = true))` draw other cars where they are now, and
  `room.startIn(4000)` starts everyone at the same moment. Recipes: [Racing games and
  shooters](https://docs.ludport.com/sdk/racing-and-shooting/).
- **`room.ping`:** the round trip to the game server in milliseconds.
- **`RoomEvent.Host`** when the host changes, whatever the reason.
- **Short dropouts.** With the setting `holdSeatSeconds`, a player whose connection drops keeps their place. The others
  get `RoomEvent.Away` and `RoomEvent.Back`, and `RoomEvent.Reconnected` says how long this player was gone and how many events they
  missed.
- **Alone in a room.** With the setting `widenAfterSeconds`, a player who stays alone moves to a room farther away: `RoomEvent.Moved`.

More on [Dropouts, host and ping](https://docs.ludport.com/sdk/connection/).

## New in 0.5.0

- **Compact messages.** Everything a room sends and receives now travels in bytes instead of JSON text, a fraction of the
  size. Your code stays the same. Ludport no longer accepts the old form, so apps built with 0.4.0 or older need
  this version.
- **Raw bytes** as a value: pass a `ByteArray` in state and events, read it with `.bytes`. A browser gets a `Uint8Array`.
- **`format`**, the version of your game's own messages: set `client.format = 2` before you join. Players with different numbers
  never share a room.
- [Waiting in line](#waiting-in-line-for-a-full-game-new-in-050) for a full game.

## Install

From [JitPack](https://jitpack.io/#Baboon-Labs/ludport-android), which builds each version from its tag in
[github.com/Baboon-Labs/ludport-android](https://github.com/Baboon-Labs/ludport-android).

`settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // Only this library comes from JitPack.
        maven("https://jitpack.io") { content { includeGroup("com.github.Baboon-Labs") } }
    }
}
```

`app/build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.Baboon-Labs:ludport-android:0.8.0")
}
```

Versions are plain semver tags (`0.8.0`, no `v`); a published version is never changed.

No other setup: no permission besides `INTERNET` (which the library declares), no backup rules, no network security
config. Connections are https and wss only. To reach a Ludport stack on your computer during development, allow
cleartext to that host in a **debug-only** network security config (the [example app](example) shows how); without it
Android refuses the connection and the join fails with `NETWORK_UNAVAILABLE`, whose `underlying` says
`CLEARTEXT communication … not permitted`.

## Quick start

```kotlin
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
```

Draw other players from `room.others` (each has `id`, `name` and `state`). Redraw in `room.onState { … }`, or in
Compose read the room inside a state that `onState` bumps, and show "Reconnecting…" from
`room.connection.collectAsState()`.

## API

**Main thread.** A room is read and changed on the main thread: its state changes and its callbacks happen there.
`client.join` can be called from any coroutine and returns on the caller's dispatcher. Calling a room method from
another thread (a GL or game-loop thread) throws `IllegalStateException`; post to the main thread instead, and copy
what the render thread needs in `onState`.

| JavaScript | Kotlin |
| --- | --- |
| `createClient({ publicKey, baseUrl, name, test })` | `Ludport.Client(context, publicKey, name, baseUrl, test, region, player, playerStore, httpClient)` |
| `client.join({ room, updateHz })` | `suspend fun join(room, updateHz, handlesAppLifecycle = true): Room`; throws `MultiplayerError`, or `CancellationException` if the coroutine is cancelled (nothing is left connected) |
| `room.players`, `room.others`, `room.me`, `room.myId`, `room.player(id)` | same; `Player(id, name, state, away)` |
| `room.smoothed(p, { now, angles, snap })` | `smoothed(player, SmoothOptions(now = true, angles = setOf("angle"), snap = 600.0))`; `now` needs `join(sendTimes = true)` |
| `room.ping` | `ping: Int?`, the round trip to the game server in ms; null until measured |
| `room.startIn(ms)`, `room.untilStart`, `room.time` | `startIn(ms)`, `untilStart: Double?`, `time: Double`, all in milliseconds: one start and one clock for every device |
| `room.setMine({...})`, `room.shared`, `room.setShared({...})` | `setMine("x" to 1)` or `setMine(map)`, `shared`, `setShared(...)`; `null` deletes a key |
| `room.isHost`, `room.host`, `room.code`, `room.region`, `room.limits` | same |
| `room.send(type, data, to?)` | `send(type, data = null, to = null)` |
| `room.on("state" \| "join" \| "leave" \| "host" \| "away" \| "back" \| "message" \| "error" \| "reconnecting" \| "reconnected" \| "moved", fn)` | `on { event -> … }` with `RoomEvent`, or `onState`, `onJoin`, `onLeave`, `onHost`, `onMessage`, `onError`; each returns a `Subscription` (`cancel()`). Or collect `room.events()`, a `Flow<RoomEvent>` that completes when the room closes. |
| `room.leave()` | `leave()` |
| `room.traffic()`, `trafficWindow(before, after)` | `traffic()`, `TrafficWindow(before, after)` |
| `MultiplayerError { code, message, fix, playerMessage }` | `MultiplayerError` (same fields, plus `isCapacity`, `isRetryable` and `underlying`, the system error behind `NETWORK_UNAVAILABLE`) |
| — | `room.connection: StateFlow<ConnectionState>` (`Connecting`, `Connected`, `Reconnecting`, `Suspended`, `Closed`), `suspend()`, `resume()` |

**What state can hold.** Values you pass are converted with `JsonValue.of`: `null`, booleans, numbers, strings, lists,
arrays, maps with string keys, and `ByteArray` for raw bytes such as a packed map. Anything else throws
`IllegalArgumentException`. What you read is `JsonValue` (`Null`, `Bool`, `Number` (a Double), `Str`, `Array`, `Object`,
`Bytes`), with `int`, `long`, `double`, `string`, `boolean`, `array`, `obj`, `bytes` and the `[key]` / `[index]`
operators, which return null for a missing value or another kind. Messages travel in a compact binary form, not as JSON
text. Patches are shallow: each top-level key replaces the old value; `null` removes the key.

**Drawing the others.** Call `room.smoothed(player)` every frame: it moves their numbers smoothly between two updates. In a
racing game everyone joins with `sendTimes` (15 updates a second are enough) and draws with `now`: where the others are now
instead of a moment ago. A car that hits a wall overshoots for a moment, so leave it off for players on foot.

**Sending less.** `setMine` sends only keys whose value changed since the server last got them, and nothing at all for
an unchanged patch. With `updateHz` (1–60), changes are combined and sent at most that often; `send` and `setShared`
flush pending changes first, so order is kept. Call `setMine` when your state changes, not every frame.

**Size and bad values.** Every message is checked against the room's `limits.maxFrameBytes` (16 KB) before it is sent.
A state patch too big for one message is split over several. A single value that is too big on its own, or a
number that is NaN or infinity, is not sent: the room emits a `RoomEvent.Error` (`FRAME_TOO_LARGE` or `BAD_MESSAGE`)
and stays connected. If a message cannot be sent, the room treats the connection as lost and reconnects.

## Saved data

Progress that survives rooms, servers and devices, kept by Ludport (docs.ludport.com saved data; the same as the
JavaScript SDK's `data` and `identity`). Switch it on in the game's settings first (until then calls answer
`SAVED_DATA_OFF`). Calls go over HTTPS straight to Ludport, never through a room: load at the
title screen and save at milestones, never per frame. Call them from any coroutine; the HTTP runs off the main
thread and the client's state stays on it. Joins, player registration, saved data and identity calls all refuse
plain `http://` except to localhost.

```kotlin
// Loading at the title screen (null for a new player: start with defaults).
val checkpoint = client.data.player.get("campaign")   // SavedValue { value, version, canUndo }

// Saving at a milestone: update() reads, applies your change and saves; if another device saved first it
// reads again and reapplies, so newer progress is never overwritten.
val v = client.data.player.update("campaign") { current ->
    JsonValue.of(
        mapOf(
            "level" to ((current?.get("level")?.int ?: 0) + 1),
            "coins" to (current?.get("coins")?.int ?: 0),
        ),
    )
}
```

- `client.data.player`: `get(key)`, `list()`, `set(key, value, version)`, `update(key) { current -> next }`,
  `undo(key, version)`, `delete(key, version)`, `deleteAll()`. Every change names the version it replaces; a
  mismatch throws `SAVED_DATA_VERSION_CONFLICT` (read `error.details["currentVersion"]`, merge and save again, or
  use `update`). `update()` runs its whole read-change-save as the player the device had when it started (if the
  player changes meanwhile it stops with `PLAYER_CHANGED` before writing), and its `canUndo` is true only when
  central kept the previous version (`undoKept`; at a storage limit it may not). Writes carry an operation id and are retried after network failures, `SAVED_DATA_BUSY` and rate
  limits, so a save whose answer was lost is never applied twice; when no attempt ever answers, the call throws
  `SAVED_DATA_UNREACHABLE` — the outcome is unknown, so keep the data and save again later with `update`. Show
  "Saved" only after the call resolves.
- `client.data.game`: `get(key)`, `list()` — the creator's configuration, readable by every player.
- At a limit new saves are refused (`SAVED_DATA_LIMIT_REACHED`); undo, deletes and saves no bigger than the value
  they replace always work. Nothing a player has now is ever deleted because of a limit.
- `deleteAll()` is not retried automatically: if its answer is lost, a second delete could erase progress another
  device saved in between. On `SAVED_DATA_UNREACHABLE`, load (`get`/`list`) to see what is left and call it again.
- If the device's saved player cannot be read (storage unavailable, damaged file) calls throw
  `PLAYER_STORAGE_UNAVAILABLE` or `PLAYER_STORAGE_UNREADABLE`; a new player is never created in their place. If new
  credentials cannot be saved, `PLAYER_CREDENTIALS_NOT_SAVED` is thrown and the existing player and pending
  redemption stay as they were, so the same step can be retried.
- Never store personal details (names, emails, chat) in saved data; it isn't cheat-proof (the game's own code writes
  it), so not for prizes or rankings.

### Kept worlds

A room's shared state normally resets when everyone leaves. A game with `worlds: "keep"` (needs saved data; ADR 0044,
`docs/WORLDS.md`) keeps each named room's shared state on Ludport: players joining that room name get it in
`room.shared`, also after a server restart or on another game server. No new API: use
`join(room = "CASTLE")` and `room.setShared(...)` as always (the host only when `sharedWrite` is `"host"`).

- `join()` retries a join that answers `WORLD_UNAVAILABLE` three more times after 1, 2 and 3 seconds, then throws it
  with the server's `message` and `fix` (show `error.playerMessage`). Nothing was opened; the stored world is
  unchanged. Reconnects keep trying with the room's backoff.
- When a room loses its world (the room opened again on another server), the server sends `NODE_UNAVAILABLE` and
  closes the connection. The room reconnects by itself and reaches the room that holds the world; the error is
  delivered through the room's events as usual.
- `WORLD_LIMIT_REACHED` (a new room name past the game's world limit) is final: no retry (`error.isRetryable` is
  `false`) and `error.playerMessage` tells the player the game has reached its limit of saved rooms.
- Keep player progress in `client.data.player`, never in the world; deleting or resetting a world never touches
  player saves.

### Big worlds that players build (new in 0.8.0)

For blocks, tiles or terrain, switch the game's setting `map` on (`"anyone"`, or `"host"` when only the host may build). Then
`room.map` holds one number from 0 to 255 per cell, 64 cells high, as wide as players build, up to 4 MB packed. A player has
only the areas around them, 16 x 16 cells each:

```kotlin
val map = room.map ?: return                     // null while the setting is off
map.onArea { area -> buildMesh(area) }           // the cell at area.x + a, y, area.z + b is area.cells[y * 256 + b * 16 + a]
map.onAreaGone { x, z -> removeMesh(x, z) }
map.onCell { cell -> changeMesh(cell) }          // x, y, z, value, from: someone else changed a cell

map.watch(playerX, playerZ, distance = 2)        // whole cells, as the player moves; distance: areas to see each way
map.set(x, y, z, STONE)                          // for everyone; you see it at once, so draw it yourself
```

`map.get(x, y, z)`, `map.has(x, z)` and `map.areas` read. 0 means "nobody changed this": make the ground from a fixed seed on
every device and store only what players change, with a number of your own for "dug away". A change that the server refuses
(`MAP_FULL`, `MAP_NOT_ALLOWED`) is taken back with `onCell`. In a kept world the map is there again next time.

### Moving a player to another device

Games with saved data can move the player between devices and platforms (recovery codes too). Codes and credentials
only travel over HTTPS; these calls refuse plain `http://` except to localhost. Redemption changes this device's
player and needs a place to keep the new credentials: a client created with your own `player` credentials has no
player store, so `redeem()` throws `PLAYER_STORAGE_REQUIRED` before anything is sent — let Ludport keep the player
(omit `player`) to use codes.

```kotlin
// The old device shows a short code (single use, 15 minutes).
val code = client.identity.moveCode()   // MoveCode { code, expiresAt }

// On the new device, this device becomes the same player, with the same data.
val redeemed = client.identity.redeem(code.code, label = "Pixel")
// redeemed.kind == "move". The player this device was before (if another one) is kept in
// client.replacedPlayers.
```

For a lost device, a recovery code shown once and kept outside the device:

```kotlin
val recovery = client.identity.recoveryCode()
// Show it and ask the player to keep it safe (a password manager, or on paper), then:
client.identity.confirmRecoveryCode(recovery)

// On the new device, redeeming a recovery code returns the player's next code to keep safe:
val r = client.identity.redeem(recovery, label = "New phone")
// Show r.recoveryCode once. Call client.identity.resume() at every start: it finishes a recovery
// that stopped halfway (closed app, lost answer) and returns the code to show again.
```

`client.identity.devices()` lists the devices that can still sign in and whether a confirmed recovery code exists;
`revokeDevice(id)` removes one (refused for the last device when there is no recovery code; removing this device
forgets the player here). A code entry screen, in a plain `Activity`:

```kotlin
class MoveCodeActivity : Activity() {
    private lateinit var client: Ludport.Client // the app's client for this game

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val input = EditText(this).apply {
            hint = "ABCD-EFGH"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            gravity = Gravity.CENTER
        }
        val message = TextView(this)
        val button = Button(this).apply {
            text = "Move my progress"
            setOnClickListener {
                lifecycleScope.launch {
                    try {
                        val r = client.identity.redeem(input.text.toString().trim(), label = "This device")
                        message.text = if (r.recoveryCode != null) {
                            "Done. Keep this new recovery code safe: ${r.recoveryCode}"
                        } else {
                            "Done: this device is your player."
                        }
                    } catch (e: MultiplayerError) {
                        message.text = e.playerMessage // wrong, used or expired codes say what to do
                    }
                }
            }
        }
        layout.addView(input); layout.addView(button); layout.addView(message)
        setContentView(layout)
    }
}
```

Never show codes to other players, and never log them. A redemption that stopped halfway resumes when the code is
typed again on the same device — the request id is kept on the device, never the code.

## Leaderboards (new in 0.4.0)

Rankings for the whole game, across every room, server and region (docs.ludport.com leaderboards; the same as the
JavaScript SDK's `client.leaderboards`). They need no room, so they work in single-player games too. Create the
leaderboards first, in the dashboard or through the Ludport MCP server.

```kotlin
val result = client.leaderboards.submit("high-scores", 1200.0, name = "Ada")
Log.d("game", "${result.improved} ${result.you.rank} ${result.you.score}") // only a better score replaces the old one

val page = client.leaderboards.top("high-scores", limit = 10)
for (row in page.top) Log.d("game", "${row.rank} ${row.name} ${row.score} ${row.isYou}")
val myRank = page.you?.rank // null until this player has a score
```

- `list()`, `submit(board, score, name)`, `top(board, limit, offset)`, `me(board)`, `removeMine()`.
- Names are public. Without `name` the client's own name is used; Ludport cleans it and never shows a player id.
- The score belongs to the same player as rooms and saved data, so it follows a move or recovery code.
- Submit at the end of a run, never per frame. A submit whose answer was lost is retried with the same operation id;
  `LEADERBOARD_UNREACHABLE` means the outcome is unknown, and sending the score again is always safe.
- **Not cheat-proof.** The app sends the score, so a determined player can send a false one. Set a lowest and highest
  possible score on the leaderboard, remove bad entries in the dashboard, and don't attach prizes to a ranking.

## Waiting in line for a full game (new in 0.5.0)

With the setting **Let players wait in line when the game is full** (`waitingLine`), `join` can wait instead of throwing:

```kotlin
val room = client.join(
    waitInLine = Ludport.WaitInLine(
        onPlace = { place -> status = "The game is full. You are number $place in line." },
        onTurn = { seconds -> askStillThere(seconds) }, // optional, a suspend function
    ),
)
```

A seat is held for 15 seconds when it is the player's turn. Without `onTurn` they join at once; with it, return `true` to
take the seat. `false`, or no answer in time, throws `TURN_MISSED`. Cancel the coroutine to leave the line. An app in the
background can't keep its place for longer than 30 seconds.

## What it does for you

- **Identity.** The first join creates a player; its credentials are saved in a small file in the app's no-backup
  directory (`Context.getNoBackupFilesDir()`), one file per game, readable only by your app. Android leaves that
  directory out of Auto Backup and device-to-device transfer, so a restored or new phone does not become a second copy
  of the same player, and your app needs no backup rules for it. Later joins send the credentials, so the player keeps
  its id across launches. If the server no longer accepts them (`PLAYER_AUTH_FAILED`), the player joins once as new and
  the old credentials are kept in `replacedPlayers` (and the store under "<publicKey>.replaced"); `onPlayerReplaced`
  tells the game. Set `replacePlayer = false` to get the error instead; a game that keeps saved data is never
  replaced. Pass `playerStore = MemoryPlayerStore()` or your own `PlayerStore` to keep them elsewhere, or
  `player =` to manage them yourself.
- **Reconnects.** Any lost connection asks `/v1/join` for a new single-use ticket with the same room and player, with
  bounded exponential backoff and jitter (0.5 s doubling up to 15 s). The backoff starts again from 0.5 s only after a
  connection has stayed up for 10 seconds, so a room that keeps dropping right after joining is retried more and more
  slowly instead of in a tight loop. `SERVER_MAINTENANCE` rejoins at once. There is only ever one connection attempt:
  a new one, `suspend()`, `leave()` or cancelling the joining coroutine ends the one before, and late answers to an
  ended attempt are ignored. Errors that joining again cannot fix (`GAME_NOT_FOUND`, `GAME_ARCHIVED`,
  `ACCOUNT_SUSPENDED`, `UNSUPPORTED_VERSION`…) close the room with a `RoomEvent.Error` and a `RoomEvent.Closed`. A
  dead connection (Wi-Fi to mobile data) is noticed by WebSocket pings within about 30 seconds.
- **State after a reconnect.** If the room comes back without your state (its server restarted, or it was closed while
  your app was in the background), your own state, and the shared state if you are now host, are sent again: split to
  the frame limit and paced to the room's message and byte rates, with anything you send meanwhile queued after it.
  What is sent again is the state from the moment the connection was lost. If the room kept your state, the server's
  copy is used. Either way, changes you make while `connection` is `Reconnecting` or `Suspended` update `room.me` only
  and are not sent, the same as the JavaScript SDK: call `setMine` again after `RoomEvent.Reconnected` for anything
  that must reach the others.
- **What a returning player missed.** `is RoomEvent.Reconnected` tells: `seatKept` (the others saw them away, not leaving; only in
  games with the setting `holdSeatSeconds`), `awayMs` and `missedEvents`. Events are never sent again, so keep what matters
  in the state. The others get `RoomEvent.Away` and `RoomEvent.Back`. A new host is always a `RoomEvent.Host`.
- **A player who is alone.** In games with the setting `widenAfterSeconds` the room moves a player who stays alone to a room in
  another region, on the same `Room` object, and emits `RoomEvent.Moved`. Their own state goes along.
- **App lifecycle.** Android may freeze a background app or cut its network at any time. The room closes its
  connection when the whole app goes to the background (`ProcessLifecycleOwner` `ON_STOP`, which waits out screen
  rotations) and joins the same room again, with the same player, when it comes back (`ON_START`). Turn it off with
  `join(handlesAppLifecycle = false)` and call `suspend()` / `resume()` yourself, for example in a foreground service.
- **Errors for players.** `error.playerMessage` is a sentence without codes, the same text as the JavaScript SDK.

Server hosts, ports and regions always come from the join answer; only `https://api.ludport.com` is built in. Never
put the game's secret key or an account key in an app.

## Privacy (Google Play Data safety)

The library sends to Ludport, encrypted in transit (https and wss): the player's random id and the display name your
game sets, and the state and events your game sends. It reads no device identifiers, contacts, location or files, and
uses no analytics. In Play Console's Data safety form, declare what your game sends through it: usually **Personal
info → User IDs** (and **Name** if players can enter real names) and **App activity → Other user-generated content**
or **In-app actions** for game state and events, collected for app functionality, plus anything your game itself
sends. If your game shows player names or chat, Play's policies on user-generated content expect a way to report and
block; Ludport only relays.

## Testing

```sh
./gradlew :ludport:testDebugUnitTest      # JVM tests: message bytes, patches, backoff, errors, join request, connection handling

# integration: real rooms against a stack (every player joins with test = true)
LUDPORT_TEST_BASE_URL=http://localhost:8787 LUDPORT_TEST_PUBLIC_KEY=pk_... ./gradlew :ludport:testDebugUnitTest
```

The JVM tests include connection handling against an in-process mock server on virtual time: suspension and
cancellation at each step of a join, late answers from ended attempts, rapid background and foreground, failed sends,
hello timeouts, NaN and infinity, state restore near the frame limit and under the byte and message rates,
backoff growth and reset, `SERVER_MAINTENANCE`, permanent errors and `leave()` during a reconnect. The join request is
tested against a small local HTTP server (new player, `PLAYER_AUTH_FAILED`, server errors, unreachable server).

The integration tests play two clients in one room both ways (state, events, direct events, shared state, deletes),
keep the player id across clients with the same store, reconnect after a dropped socket, suspend and resume into the
same room, and check `GAME_NOT_FOUND`. Use a game made for testing.

For automated runs and development builds, pass `test = true` so these players stay out of the game's metrics. A
shipped app must not set it.

[example](example) is a device check app: it joins a room, moves, waves and answers waves, and logs each step to logcat
with the tag `LUDPORT`. Give it your game's public key with `-Pludport.publicKey=pk_…` when building, or with
`adb shell am start -n com.ludport.check/.MainActivity --es publicKey pk_…` (other extras: `baseUrl`, `room`, `name`,
`dropAfter` seconds, `forget true`). Its `minified` build type is the release build shrunk with R8.

Results on 20 December 2026, on the Android 15 (API 35) emulator against a local Ludport stack, with a JavaScript SDK
player in the same room (42 checks passed on its side, none failed):

| Check | Debug build | R8-shrunk build |
| --- | --- | --- |
| First join, new player | PASS 539 ms | — |
| State and events both ways, reply to a wave | PASS | PASS |
| Relaunch keeps the player id (no-backup file) | PASS 545 ms | PASS 512 ms |
| Dropped socket → reconnected | PASS 0.31 s | PASS 0.44 s |
| Background → suspended, foreground → same room, same player | PASS | PASS 0.54 s |
| Release build to a cleartext host | — | refused by Android, as intended (`NETWORK_UNAVAILABLE`) |

## Differences from the JavaScript SDK

- **Region.** The JS SDK times each of the game's regions before the first join and sends the result; this library
  doesn't yet, so the server picks a region by continent unless you set `client.region`.
- **Notices.** The JS SDK can show a small notice in the page when a game is full; this library never draws UI. Show
  `error.playerMessage` yourself.
- **Identity storage.** A file in the app's no-backup directory, one saved player per game per app install (the JS SDK
  uses `localStorage`, and gives each browser tab its own player). An unfinished code redemption is kept in the same
  directory (its request id only, never the code), like the JS SDK's `localStorage`.
- **Saved data.** `client.data` and `client.identity` match the JS SDK call for call (`get`/`list`/`set`/`update`/
  `undo`/`delete`/`deleteAll`, `moveCode`/`recoveryCode`/`confirmRecoveryCode`/`redeem`/`resume`/`devices`/
  `revokeDevice`), with `suspend` functions instead of promises; errors carry `details` (e.g. `currentVersion` on a
  conflict).
- **Unchanged state.** The JS SDK without `updateHz` sends every `setMine` patch, even one that changes nothing; this
  library drops it.
- **Frame size.** This library splits a state patch that is too big for one message and refuses a single value that is
  too big, instead of sending it and having the server close the connection. It reports NaN and infinity;
  JavaScript would send them as `null`, which deletes the key.
- **Backoff.** 0.5 s doubling to 15 s with jitter, starting again only after a connection has stayed up for 10 s.
- **Player order.** Both keep the order the server lists players in (the room's join order), with later joins appended.
- **Extras.** `room.connection` as a `StateFlow`, `suspend()` / `resume()` and app lifecycle handling, `events()` as a
  `Flow`.
- **Not yet.** Verified TLS TCP transport (`engine: "native-tls"`); WebSocket over 443 is the recommended transport for
  apps.

## Source and releases

This library is developed in Ludport's main repository and published here, one commit per release, tagged with its
version. Issues are welcome on GitHub; pull requests can't be merged here, so describe the change in an issue instead.

## License

Your game can use this library free of charge, whether you sell the game or give it away, as long as the library connects
it to Ludport. You may change the library for your game. Using it with another service, building a competing service from it
or publishing it as your own library is not allowed.

Games released under the GPL can use it too: take it under the GPL (version 2 or later) instead.
The other libraries it needs, such as OkHttp, use the Apache License 2.0. The Free Software Foundation considers that
compatible with version 3 of the GPL but not with version 2, so a game under "GPL version 2 only" can't include them.

[LICENSE](LICENSE) has the full text of the Ludport Library License 1.0, and [LICENSE-GPL](LICENSE-GPL) that of the GPL.
Samples and code examples are yours to copy, without conditions.
