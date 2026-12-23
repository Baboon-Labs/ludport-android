package com.ludport

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The room's time: milliseconds since the room opened, the same on every device. Measured with a few pings right after
 * joining and one every ten seconds, but only once the game uses it. The same way of measuring as Ludport's other
 * libraries, and the same shared key for a common start. Every `now` is this device's own clock in milliseconds.
 */
internal class RoomClock {
    /** The game uses the time. Without that not a single ping is sent for it. */
    var wanted = false
        private set

    /** The room's time was measured on this connection. */
    var ready = false
        private set

    /** It was measured at all. After a dropout the time goes on from there. */
    var known = false
        private set

    /** When [poll] wants to be called next. */
    var nextAt = 0.0
        private set

    private class Answer(val offset: Double, val trip: Double, val at: Double)

    /** [at]: room time, null from a device that didn't know it. [here]: this device's time, null when set before joining. */
    private class Start(val at: Double?, val wait: Double, val here: Double?)

    private var connected = false
    private var pingShown = false
    private var offset = 0.0
    private var target = 0.0
    private val answers = ArrayDeque<Answer>()
    private var answered = 0
    private var number = 0
    private var askedAt = 0.0
    private var lastRead = 0.0
    private var lastTime = Double.NEGATIVE_INFINITY
    private var start: Start? = null

    fun want() {
        if (wanted) return
        wanted = true
        measure()
    }

    fun welcome(shared: JsonObject, now: Double) {
        connected = true
        if (START_KEY in shared) sharedChanged(shared, now, old = true) else start = null
        measure()
    }

    fun lost() {
        connected = false
        ready = false
    }

    /** The last few round trips on this connection in milliseconds, oldest first. */
    fun trips(): List<Double> = answers.map { it.trip }

    /** The game shows the ping: measure it, and more often. */
    fun wantPing() {
        pingShown = true
        want()
    }

    /** The usual round trip in ms: the middle one of the last few, so a single hiccup doesn't show. Null until measured. */
    val ping: Int?
        get() {
            val sorted = trips().sorted()
            if (sorted.isEmpty()) return null
            return ((sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2).roundToInt()
        }

    /** The player is on the way to another room, which has its own time and start. */
    fun forget() {
        known = false
        start = null
    }

    private fun measure() {
        ready = false
        answers.clear()
        answered = 0
        nextAt = 0.0
    }

    /** Asks when it is time to. [ping] sends one with a number and says whether it could. */
    fun poll(now: Double, ping: (Int) -> Boolean) {
        if (!wanted || !connected || now < nextAt) return
        // The device slept: what was measured before may be off.
        if (nextAt > 0 && now - nextAt > SLEPT) measure()
        number++
        askedAt = now
        nextAt = now + if (ping(number)) NO_ANSWER else NOT_SENT
    }

    fun pong(n: Int?, roomTime: Double?, now: Double) {
        if (n != number || !connected || roomTime == null) return
        number++ // an answer counts once
        val trip = now - askedAt
        answers.addLast(Answer(roomTime + trip / 2 - now, trip, now))
        if (answers.size > SAMPLES) answers.removeFirst()
        answered++
        val even = answers.maxOf { it.trip } - answers.minOf { it.trip } <= UNEVEN
        nextAt = now + when {
            answered < (if (even) FIRST else FIRST_UNEVEN) -> BETWEEN_FIRST
            pingShown -> BETWEEN_SHOWN
            else -> BETWEEN
        }
        if (!ready && answered < (if (even) READY else READY_UNEVEN)) return
        useAll(now)
        if (ready) return
        ready = true
        if (known && target - offset < -OTHER_ROOM) known = false
        if (known) return
        known = true
        offset = target
        lastRead = now
        lastTime = Double.NEGATIVE_INFINITY
    }

    /**
     * The room's time lies between what the server said when the ping left and when the answer came. Every answer is
     * right at once, so what they have in common is much narrower than the quickest one alone.
     */
    private fun useAll(now: Double) {
        var low = Double.NEGATIVE_INFINITY
        var high = Double.POSITIVE_INFINITY
        for (a in answers) {
            // Clocks drift apart by up to 100 ms in 1,000 seconds, and the server's time is in whole milliseconds.
            val around = a.trip / 2 + (now - a.at) / 10_000 + 1
            low = max(low, a.offset - around)
            high = min(high, a.offset + around)
        }
        target = if (low <= high) (low + high) / 2 else answers.minBy { it.trip }.offset
    }

    /** Room time at a moment of this device's clock close to now, null until [known]. It never goes back while the room lives. */
    fun at(now: Double): Double? {
        if (!known) return null
        val passed = max(0.0, now - lastRead)
        if (passed > 0) {
            // Little by little to the measured time, 5% faster or slower, so nothing jumps. Far off: sooner.
            val off = target - offset
            val most = if (off > 250) off else if (off < -250) passed / 2 else passed / 20
            offset += off.coerceIn(-most, most)
            lastRead = now
            lastTime = max(lastTime, now + offset)
        }
        return if (now >= lastRead) max(now + offset, lastTime) else now + offset
    }

    /** Shared state arrived, or this player changed it. [old]: it may have been set a while ago. */
    fun sharedChanged(patch: JsonObject, now: Double, old: Boolean = false) {
        val go = patch[START_KEY] ?: return
        val wait = go["in"]?.double
        if (wait == null || !(wait >= 0 && wait <= LONGEST_START)) {
            start = null
            return
        }
        val at = go["at"]?.double
        // The same one again, after a reconnect or as a correction: no news.
        if (at != null && start?.at == at) return
        want()
        start = Start(at, wait, if (old) null else now + wait)
    }

    /** Milliseconds until the common start, negative after it, null when none is set (or not known yet). */
    fun untilStart(now: Double): Double? {
        val s = start ?: return null
        val time = at(now)
        if (s.at != null && time != null) {
            val left = s.at - time
            if (left <= s.wait + 5000) return left
            // Further away than when it was set: a kept world opened again and its time began anew. That start is over.
            start = null
            return null
        }
        return s.here?.minus(now)
    }

    companion object {
        /** Shared key of the common start: { at: room time, in: ms from when it was set }. */
        const val START_KEY = "_go"
        const val LONGEST_START = 600_000.0

        private const val SAMPLES = 6

        /** Answers to use the clock, and to go over to one ping every ten seconds: fewer when they come evenly. */
        private const val READY = 3
        private const val READY_UNEVEN = 5
        private const val FIRST = 5
        private const val FIRST_UNEVEN = 8

        /** Between the quickest and the slowest answer; above it a connection counts as uneven. */
        private const val UNEVEN = 100.0
        private const val BETWEEN_FIRST = 20.0
        private const val BETWEEN = 10_000.0

        /** The same in a game that shows the ping, so that it follows the connection. */
        private const val BETWEEN_SHOWN = 3000.0
        private const val NO_ANSWER = 3000.0
        private const val NOT_SENT = 100.0
        private const val SLEPT = 5000.0

        /** This much less than expected after a reconnect: the room was opened anew, and its time with it. */
        private const val OTHER_ROOM = 2000.0
    }
}
