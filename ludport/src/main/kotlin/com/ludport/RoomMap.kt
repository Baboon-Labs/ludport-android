package com.ludport

import androidx.annotation.MainThread
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A part of the map: 16 x 16 cells, 64 high. [x] and [z] are its lowest corner, in cells: multiples of 16. */
public class MapArea internal constructor(
    public val x: Int,
    public val z: Int,
    /**
     * The cell at `x + a`, `y`, `z + b` is `cells[y * 256 + b * 16 + a].toInt() and 255`. Read it to build a mesh; it follows
     * later changes while you have the area. Change it only with [RoomMap.set].
     */
    public val cells: ByteArray,
)

/** A cell that somebody else changed. [from]: their id, or "server" when a change of yours was taken back. */
public data class MapCell(val x: Int, val y: Int, val z: Int, val value: Int, val from: String)

/**
 * A big world that players build together: blocks, tiles, terrain. It is `room.map` in games with the setting `map`. One
 * number from 0 to 255 per cell, 64 cells high and as wide as players build. You have the part around you, in areas of
 * 16 x 16 cells, and Ludport keeps the rest, also between sessions in a kept world. All coordinates are whole cells.
 *
 * ```
 * map.onArea { area -> buildMesh(area) }
 * map.onAreaGone { x, z -> removeMesh(x, z) }
 * map.onCell { cell -> rebuildMesh(cell.x, cell.z) }
 * map.watch(playerX, playerZ)     // as the player moves
 * map.set(3, 10, -7, STONE)       // for everyone; you see it at once, so draw it yourself
 * ```
 *
 * 0 means that nobody changed the cell. Make the ground from a fixed seed on every device and put only what players change
 * in the map, with a number of your own for "dug away". When the map is full or only the host may build, the change is taken
 * back ([onCell]), and `room.onError` says why (MAP_FULL, MAP_NOT_ALLOWED).
 */
public class RoomMap internal constructor(
    private val isHost: () -> Boolean,
    /** There is something to send. */
    private val changed: () -> Unit,
) {
    internal data class Spot(val x: Int, val z: Int)

    internal data class View(val x: Int, val z: Int, val distance: Int) {
        /** One more than asked for is kept, so walking to and fro over a border loads nothing again. */
        fun holds(s: Spot): Boolean = max(abs(s.x - x), abs(s.z - z)) <= distance + 1
    }

    /** What to send next: its size and how many seconds it should wait. */
    internal class Next(val bytes: Int, val wait: Double)

    /** Only the room's host may change the map. */
    public var hostOnly: Boolean = false
        private set

    /** The most areas you can see each way. */
    public var maxDistance: Int = 0
        private set

    /** The parts of the map you have now. */
    public val areas: List<MapArea> get() = loaded.values.toList()

    private val loaded = HashMap<Spot, MapArea>()

    /** Areas that came on this connection: the server takes changes to them and sends those of others. */
    private val current = HashSet<Spot>()

    /** Changes that aren't sent yet: value by cell. */
    private val unsent = LinkedHashMap<Spot, LinkedHashMap<Int, Int>>()
    private var wanted: View? = null

    /** The view the server knows. */
    private var told: View? = null
    private var parts = ByteArray(0)
    private var sentAt = Double.NEGATIVE_INFINITY

    private var nextHandlerId = 0
    private val areaHandlers = LinkedHashMap<Int, (MapArea) -> Unit>()
    private val goneHandlers = LinkedHashMap<Int, (Int, Int) -> Unit>()
    private val cellHandlers = LinkedHashMap<Int, (MapCell) -> Unit>()

    private fun <T> add(handlers: MutableMap<Int, T>, fn: T): Subscription {
        Threading.checkMain("room.map")
        val id = nextHandlerId++
        handlers[id] = fn
        return Subscription { handlers.remove(id) }
    }

    /** Called when a part of the map is here, or here again after a dropout. */
    @MainThread
    public fun onArea(fn: (MapArea) -> Unit): Subscription = add(areaHandlers, fn)

    /** Called with the x and z of an area that you walked away from, or that belongs to the room you left. */
    @MainThread
    public fun onAreaGone(fn: (x: Int, z: Int) -> Unit): Subscription = add(goneHandlers, fn)

    /** Called when somebody else changed a cell, or the server took a change of yours back. */
    @MainThread
    public fun onCell(fn: (MapCell) -> Unit): Subscription = add(cellHandlers, fn)

    /** The number in a cell, 0 to 255; also 0 in a part you don't have, see [has]. */
    @MainThread
    public fun get(x: Int, y: Int, z: Int): Int =
        if (y !in 0 until HEIGHT) 0 else loaded[spot(x, z)]?.let { it.cells[index(x, y, z)].toInt() and 255 } ?: 0

    /** True when you have the part of the map with this cell. */
    @MainThread
    public fun has(x: Int, z: Int): Boolean = spot(x, z) in loaded

    /**
     * Changes a cell to a number from 0 to 255 for everyone. When two players change one cell, the change that reaches the
     * server last counts for both. False: you don't have this part of the map, only the host may build, or [y] or [value] is
     * out of range.
     */
    @MainThread
    public fun set(x: Int, y: Int, z: Int, value: Int): Boolean {
        Threading.checkMain("room.map.set")
        val spot = spot(x, z)
        val area = loaded[spot]
        if (area == null || y !in 0 until HEIGHT || value !in 0..255 || (hostOnly && !isHost())) return false
        val cell = index(x, y, z)
        if (area.cells[cell] == value.toByte()) return true
        area.cells[cell] = value.toByte()
        unsent.getOrPut(spot) { LinkedHashMap() }[cell] = value
        changed()
        return true
    }

    /**
     * Where the player is, and how many areas to see each way. Call it as often as you like: it is sent only when the player
     * comes into another area.
     */
    @MainThread
    public fun watch(x: Int, z: Int, distance: Int = 2) {
        Threading.checkMain("room.map.watch")
        val view = View(x shr 4, z shr 4, max(0, min(distance, maxDistance)))
        wanted = view
        if (view != told) changed()
    }

    // ---- called by the room -----------------------------------------------------------------------------------------

    /** A new connection to the same room, or ([fresh]) to another one. */
    internal fun connected(settings: JsonObject, fresh: Boolean) {
        hostOnly = settings["write"]?.string == "host"
        maxDistance = settings["distance"]?.int ?: 0
        told = null
        parts = ByteArray(0)
        current.clear()
        if (fresh) {
            val before = loaded.keys.toList()
            loaded.clear()
            unsent.clear()
            before.forEach(::gone)
        }
        wanted = wanted?.let { it.copy(distance = min(it.distance, maxDistance)) }
        changed()
    }

    internal fun next(now: Double, limit: Int): Next? {
        val changes = nextChanges()?.let { unsent[it] }
        if (changes != null) {
            val count = min(changes.size, (limit - HEADER_BYTES) / CELL_BYTES)
            return Next(HEADER_BYTES + count * CELL_BYTES, max(0.0, sentAt + TOGETHER - now))
        }
        return if (wanted != null && wanted != told) Next(HEADER_BYTES + 1, 0.0) else null
    }

    /** The next message. Changes go first, because the server lets go of their area with a new view. */
    internal fun take(now: Double, limit: Int): ByteArray? {
        val spot = nextChanges()
        val changes = spot?.let { unsent[it] }
        if (spot == null || changes == null) {
            val view = wanted
            if (view == null || view == told) return null
            told = view
            for (s in loaded.keys.filterNot(view::holds)) {
                loaded.remove(s)
                unsent.remove(s)
                current.remove(s)
                gone(s)
            }
            return Wire.watch(view.x, view.z, view.distance)
        }
        val cells = ByteArray(min(changes.size, (limit - HEADER_BYTES) / CELL_BYTES) * CELL_BYTES)
        val all = changes.entries.iterator()
        for (i in cells.indices step CELL_BYTES) {
            val (cell, value) = all.next()
            cells[i] = (cell shr 8).toByte()
            cells[i + 1] = cell.toByte()
            cells[i + 2] = value.toByte()
            all.remove()
        }
        if (changes.isEmpty()) unsent.remove(spot)
        // What didn't fit goes out right after this.
        if (nextChanges() == null) sentAt = now
        return Wire.cells(spot.x, spot.z, cells)
    }

    /** An area with changes to send. Areas from before a dropout wait until they are here again. */
    private fun nextChanges(): Spot? = unsent.keys.firstOrNull { it in current }

    internal fun receive(m: JsonObject) {
        val spot = Spot(m["x"]?.int ?: return, m["z"]?.int ?: return)
        val data = (m["data"] as? JsonValue.Bytes)?.raw ?: return
        if (m["t"]?.string == "cells") return cellsChanged(spot, data, m["from"]?.string ?: "server")
        if (m["part"]?.int == 0) parts = ByteArray(0)
        parts += data
        if ((m["part"]?.int ?: 0) + 1 < (m["parts"]?.int ?: 1)) return
        val packed = parts
        parts = ByteArray(0)
        // One that you walked away from while it was on its way: the server doesn't send its changes any more.
        if (told?.holds(spot) != true) return
        val cells = unpack(packed) ?: return
        unsent[spot]?.forEach { (cell, value) -> cells[cell] = value.toByte() }
        val area = MapArea(spot.x * 16, spot.z * 16, cells)
        loaded[spot] = area
        current.add(spot)
        if (spot in unsent) changed()
        for (fn in areaHandlers.values.toList()) fn(area)
    }

    private fun cellsChanged(spot: Spot, data: ByteArray, from: String) {
        val area = loaded[spot]
        if (area == null || spot !in current) return
        for (i in 0 until data.size - 2 step CELL_BYTES) {
            val cell = (data[i].toInt() and 255 shl 8) or (data[i + 1].toInt() and 255)
            // A newer change of your own is still on its way there and will count.
            if (cell >= AREA_CELLS || area.cells[cell] == data[i + 2] || unsent[spot]?.containsKey(cell) == true) continue
            area.cells[cell] = data[i + 2]
            val change = MapCell(area.x + (cell and 15), cell shr 8, area.z + (cell shr 4 and 15), data[i + 2].toInt() and 255, from)
            for (fn in cellHandlers.values.toList()) fn(change)
        }
    }

    private fun gone(s: Spot) {
        for (fn in goneHandlers.values.toList()) fn(s.x * 16, s.z * 16)
    }

    public companion object {
        public const val HEIGHT: Int = 64
        internal const val AREA_CELLS = 16 * 16 * HEIGHT

        /** Bytes before the cells in a message, and bytes per cell. */
        private const val HEADER_BYTES = 5
        private const val CELL_BYTES = 3

        /** Changes made within this many seconds go out together. */
        private const val TOGETHER = 0.05

        private fun spot(x: Int, z: Int) = Spot(x shr 4, z shr 4)

        private fun index(x: Int, y: Int, z: Int): Int = y * 256 + (z and 15) * 16 + (x and 15)

        /** The cells of an area from zlib's form, all 0 for no bytes. null when the data is damaged. */
        internal fun unpack(packed: ByteArray): ByteArray? {
            if (packed.isEmpty()) return ByteArray(AREA_CELLS)
            val inflater = Inflater()
            try {
                inflater.setInput(packed)
                // One byte more shows what is too long.
                val cells = ByteArray(AREA_CELLS + 1)
                var n = 0
                while (n < cells.size) {
                    val more = inflater.inflate(cells, n, cells.size - n)
                    if (more == 0) break
                    n += more
                }
                return if (n == AREA_CELLS) cells.copyOf(AREA_CELLS) else null
            } catch (_: DataFormatException) {
                return null
            } finally {
                inflater.end()
            }
        }
    }
}
