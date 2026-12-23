package com.ludport

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** How `room.smoothed()` draws a player. */
public data class SmoothOptions(
    /**
     * Draw the player where they are now instead of a little in the past. For cars, ships and other things with momentum,
     * whose game joins with `sendTimes`; other players are drawn as without it. Someone who stops at once, like a player on
     * foot or a car that hits a wall, overshoots for a moment: leave it off for players on foot.
     */
    val now: Boolean = false,
    /** Keys that hold angles in radians: they turn the short way round. */
    val angles: Set<String> = emptySet(),
    /** A jump bigger than this is a teleport and isn't smoothed. */
    val snap: Double? = null,
    /** Without [now]: go on along the last movement for up to this long when the next update is late. 50 suits fast games. */
    val extrapolateMs: Double = 0.0,
    /** Without [now]: how far in the past to draw. Leave it out to learn it from the connection. */
    val delayMs: Double? = null,
)

private fun shortWay(d: Double): Double = Math.IEEEremainder(d, 2 * PI)

private fun numbersIn(state: JsonObject): Map<String, Double> {
    val out = HashMap<String, Double>()
    for ((k, v) in state) v.double?.let { if (it.isFinite() && k != Ahead.TIME_KEY) out[k] = it }
    return out
}

/**
 * Smooth movement for one other player: keeps the last second of their numbers with arrival times, learns how often updates
 * arrive and how much that varies, and reads the state at now minus that much. The same way of smoothing as Ludport's other
 * libraries. Times are this device's, in milliseconds.
 */
internal class Track {
    private class Sample(val at: Double, val values: Map<String, Double>)

    private val samples = ArrayList<Sample>()

    /** For recent updates: arrival time minus the previous update's time, newest last. */
    private val leads = ArrayDeque<Double>()

    /** Recent gaps between arrivals while the player moved, newest last. */
    private val gaps = ArrayDeque<Double>()
    private var lastArrival: Double? = null
    var delay = START_INTERVAL
        private set

    fun push(state: JsonObject, now: Double) {
        val values = numbersIn(state)
        var at = now
        val newest = samples.lastOrNull()
        if (newest != null) {
            if (newest.values == values) return
            val gap = now - newest.at
            if (gap < STILL_GAP) {
                remember(gaps, now - (lastArrival ?: now))
                // Updates leave the other player at a steady pace, but the network delivers some late and the ones behind them
                // in a bunch. Give each the time it would have arrived at without the hold-up, so they don't play back at once.
                at = min(now, max(now - MAX_HOLDUP, newest.at + quantile(gaps, 0.5)))
                remember(leads, now - newest.at)
                // Draw far enough behind that the next update has nearly always arrived, moving there a little at a time.
                val target = min(MAX_DELAY, quantile(leads, DELAY_QUANTILE) + DELAY_MARGIN)
                delay += (target - delay) * LEARN
            } else {
                // The player stood still: start the next movement from where it stopped, one delay ago.
                samples.clear()
                samples.add(Sample(now - min(gap, delay), newest.values))
            }
        }
        lastArrival = now
        samples.add(Sample(at, values))
        while (samples.size > 2 && samples[0].at < now - 1000) samples.removeAt(0)
    }

    fun read(state: JsonObject, now: Double, options: SmoothOptions): JsonObject {
        val out = LinkedHashMap(state)
        out.remove(Ahead.TIME_KEY)
        if (samples.isEmpty()) return out
        val at = now - (options.delayMs ?: delay)
        var i = samples.size - 1
        while (i > 0 && samples[i - 1].at > at) i--
        val a = samples[max(0, i - 1)]
        val b = samples[i]
        val span = b.at - a.at
        var f = if (span > 0) ((at - a.at) / span).coerceIn(0.0, 1.0) else 1.0
        // Past the newest update: carry on along the last movement for up to extrapolateMs, then ease back to the newest values
        // over the same time.
        val ahead = max(0.0, options.extrapolateMs)
        val past = at - b.at
        if (ahead > 0 && span > 0 && i == samples.size - 1 && past > 0) {
            f = 1 + (if (past <= ahead) past else max(0.0, 2 * ahead - past)) / span
        }
        val snap = options.snap ?: Double.POSITIVE_INFINITY
        for ((k, to) in b.values) {
            val from = a.values[k] ?: continue
            if (state[k]?.double == null) continue
            val d = if (k in options.angles) shortWay(to - from) else to - from
            out[k] = JsonValue.Number(if (abs(d) > snap) to else from + d * f)
        }
        return out
    }

    private fun remember(list: ArrayDeque<Double>, value: Double) {
        list.addLast(value)
        if (list.size > GAP_WINDOW) list.removeFirst()
    }

    private fun quantile(values: Collection<Double>, q: Double): Double {
        if (values.isEmpty()) return START_INTERVAL
        val sorted = values.sorted()
        return sorted[min(sorted.size - 1, (sorted.size * q).toInt())]
    }

    private companion object {
        const val START_INTERVAL = 50.0
        const val MAX_DELAY = 250.0

        /** Gaps longer than this mean the player stood still. */
        const val STILL_GAP = 250.0
        const val LEARN = 0.05
        const val GAP_WINDOW = 60
        const val DELAY_MARGIN = 5.0
        const val DELAY_QUANTILE = 0.8
        const val MAX_HOLDUP = 150.0
    }
}

/**
 * Where one other player is now. Their updates say when they were where; this carries the movement on from there to the
 * present at the same speed, and fades every correction in so that nothing jumps. Times are the room's, in milliseconds.
 */
internal class Ahead {
    private class Sample(val t: Double, val values: Map<String, Double>)

    private var last: Sample? = null
    private var before: Sample? = null
    private var off: Map<String, Double> = emptyMap()
    private var offAt = 0.0
    private var options = SmoothOptions()

    /** New values that were true at room time [t], seen at room time [now]. */
    fun push(state: JsonObject, t: Double, now: Double) {
        val newest = last
        if (newest != null && t == newest.t) return
        val shown = if (newest != null && t > newest.t) shown(now) else emptyMap() // else the room was opened anew
        before = if (newest != null && t > newest.t) newest else null
        val next = Sample(t, numbersIn(state))
        last = next
        offAt = now
        val left = HashMap<String, Double>()
        for (k in next.values.keys) {
            val was = shown[k] ?: continue
            var d = was - moved(next, k, now)
            if (k in options.angles) d = shortWay(d)
            if (abs(d) <= (options.snap ?: Double.POSITIVE_INFINITY)) left[k] = d
        }
        off = left
    }

    /** The state to draw at room time [now], or null before the first update with a time. */
    fun read(state: JsonObject, now: Double, options: SmoothOptions): JsonObject? {
        if (last == null) return null
        this.options = options
        val out = LinkedHashMap(state)
        out.remove(TIME_KEY)
        for ((k, v) in shown(now)) if (state[k]?.double != null) out[k] = JsonValue.Number(v)
        return out
    }

    /**
     * At the speed between the last two updates. A steady turn or braking isn't guessed any further: rounded positions and
     * crashes would throw it off by many metres.
     */
    private fun moved(newest: Sample, key: String, now: Double): Double {
        val x = newest.values.getValue(key)
        val b = before ?: return x
        val from = b.values[key] ?: return x
        val gap = newest.t - b.t
        if (gap > STILL_GAP) return x
        val d = if (key in options.angles) shortWay(x - from) else x - from
        if (abs(d) > (options.snap ?: Double.POSITIVE_INFINITY)) return x
        return x + d / gap * (now - newest.t).coerceIn(0.0, MAX_AHEAD)
    }

    private fun shown(now: Double): Map<String, Double> {
        val newest = last ?: return emptyMap()
        val left = exp(-max(0.0, now - offAt) / FADE)
        return newest.values.keys.associateWith { moved(newest, it, now) + (off[it] ?: 0.0) * left }
    }

    companion object {
        /** A player's own state key with the room time at which their values were true. */
        const val TIME_KEY = "_rt"

        /** How long a movement goes on without news before it stands still. */
        private const val MAX_AHEAD = 250.0

        /** How fast a correction fades: after this long, a third of it is left. */
        private const val FADE = 100.0

        /** Updates further apart than this say nothing about the speed now: the player stood still, or came back. */
        private const val STILL_GAP = 400.0
    }
}
