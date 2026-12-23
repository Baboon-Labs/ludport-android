package com.ludport

import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Smooth movement, drawing players where they are now, and the room's clock, without a network. */
class SmoothingTests {
    private fun close(got: Double?, want: Double, off: Double, what: String) =
        assertTrue(got != null && abs(got - want) <= off, "$what: got $got, want $want")

    @Test
    fun movesBetweenUpdates() {
        val track = Track()
        for (i in 0 until 40) track.push(jsonObjectOf("x" to i * 10, "name" to "a"), i * 100.0)
        assertTrue(track.delay > 60 && track.delay < 110, "the delay follows 10 updates a second: ${track.delay}")
        val state = jsonObjectOf("x" to 390, "name" to "a")
        close(track.read(state, 3920.0, SmoothOptions())["x"]?.double, (3920 - track.delay) / 10, 0.001, "between two updates")
        assertEquals("a", track.read(state, 3920.0, SmoothOptions())["name"]?.string)
        close(track.read(state, 9000.0, SmoothOptions())["x"]?.double, 390.0, 0.001, "ends where they stopped")
        close(track.read(state, 3950.0, SmoothOptions(delayMs = 0.0, extrapolateMs = 50.0))["x"]?.double, 395.0, 0.001, "carries on for a moment")
        close(track.read(state, 3920.0, SmoothOptions(snap = 5.0))["x"]?.double, 390.0, 0.001, "a teleport isn't smoothed")
    }

    @Test
    fun drawsWherePlayersAreNow() {
        // 180 km/h, 15 updates a second, each 30 ms under way.
        val ahead = Ahead()
        var state: JsonObject = emptyMap()
        for (i in 0 until 10) {
            state = jsonObjectOf("x" to i * 66 * 0.05, "_rt" to i * 66)
            ahead.push(state, i * 66.0, i * 66.0 + 30)
        }
        val now = 9 * 66.0 + 60
        val drawn = ahead.read(state, now, SmoothOptions(now = true))!!
        close(drawn["x"]?.double, now * 0.05, 0.05, "where they are now")
        assertFalse("_rt" in drawn)
        close(ahead.read(state, now + 5000, SmoothOptions())!!["x"]?.double, (9 * 66 + 250) * 0.05, 0.001, "not further than 250 ms")
        val before = ahead.read(state, now, SmoothOptions())!!["x"]!!.double!!
        ahead.push(state, 660.0, now)
        close(ahead.read(state, now, SmoothOptions())!!["x"]?.double, before, 0.001, "a correction doesn't jump")
        close(ahead.read(state, now + 1000, SmoothOptions())!!["x"]?.double, state["x"]!!.double!!, 0.001, "stands where they stopped")
    }

    @Test
    fun anglesTurnTheShortWayRound() {
        val turning = jsonObjectOf("a" to -3.1)
        val track = Track()
        track.push(jsonObjectOf("a" to 3.1), 0.0)
        track.push(turning, 100.0)
        val a = track.read(turning, 150.0, SmoothOptions(delayMs = 100.0, angles = setOf("a")))["a"]!!.double!!
        assertTrue(abs(a) > 3.1, "$a")
        val ahead = Ahead()
        ahead.push(jsonObjectOf("a" to 3.1), 0.0, 0.0)
        ahead.read(turning, 0.0, SmoothOptions(angles = setOf("a")))
        ahead.push(turning, 100.0, 100.0)
        close(ahead.read(turning, 2000.0, SmoothOptions(angles = setOf("a")))!!["a"]?.double, -3.1 + 2.5 * 0.0832, 0.01, "turning on")
    }

    /** Answers take 20 to 50 ms, more one way than the other, on a device 1,000,000 ms off. Returns the largest error. */
    private fun run(clock: RoomClock, from: Int, to: Int, asked: MutableList<Double>): Double {
        val random = Random(1)
        val underWay = ArrayDeque<Triple<Int, Double, Double>>()
        var worst = 0.0
        var last = Double.NEGATIVE_INFINITY
        for (ms in from until to step 5) {
            val now = ms.toDouble()
            while (underWay.isNotEmpty() && underWay.first().third <= now) {
                val (n, time, _) = underWay.removeFirst()
                clock.pong(n, time, now)
            }
            clock.poll(now) { n ->
                val out = random.nextDouble(10.0, 25.0)
                underWay.addLast(Triple(n, floor(now + out + 1_000_000), now + out + random.nextDouble(10.0, 25.0)))
                asked.add(now)
                true
            }
            val t = clock.at(now) ?: continue
            assertTrue(t >= last, "the time never goes back")
            last = t
            worst = maxOf(worst, abs(t - now - 1_000_000))
        }
        return worst
    }

    @Test
    fun everyDeviceKnowsTheRoomsTime() {
        val clock = RoomClock()
        val asked = mutableListOf<Double>()
        clock.welcome(emptyMap(), 0.0)
        run(clock, 0, 1000, asked)
        assertTrue(asked.isEmpty(), "no ping before the game wants the time")
        clock.want()
        val worst = run(clock, 1000, 31_000, asked)
        assertTrue(clock.ready && worst < 12, "off by $worst ms")
        assertTrue(asked.size in 7..11, "a few pings, then one every ten seconds: ${asked.size}")
        assertEquals(6, clock.trips().size)
        asked.clear()
        clock.wantPing()
        assertTrue(clock.ping in 30..50, "the usual round trip: ${clock.ping}")
        run(clock, 31_000, 61_000, asked)
        assertTrue(asked.size in 9..11, "every three seconds once the ping is shown: ${asked.size}")
        clock.lost()
        close(clock.at(62_000.0), 1_062_000.0, 12.0, "goes on while the connection is away")
        clock.forget()
        assertFalse(clock.known, "another room has its own time")
    }

    @Test
    fun everyoneStartsTogether() {
        val clock = RoomClock()
        assertNull(clock.untilStart(0.0))
        clock.welcome(emptyMap(), 0.0)
        clock.sharedChanged(jsonObjectOf("_go" to jsonObjectOf("at" to 1_003_000, "in" to 3000)), 0.0)
        assertEquals(2000.0, clock.untilStart(1000.0))
        run(clock, 1000, 2000, mutableListOf())
        close(clock.untilStart(2000.0), 1000.0, 12.0, "the room's time")
        close(clock.untilStart(8000.0), -5000.0, 12.0, "on after the start")
        clock.sharedChanged(jsonObjectOf("_go" to null), 8000.0)
        assertNull(clock.untilStart(8000.0))
        clock.sharedChanged(jsonObjectOf("_go" to jsonObjectOf("at" to "x", "in" to -1)), 8000.0)
        assertNull(clock.untilStart(8000.0))
    }
}
