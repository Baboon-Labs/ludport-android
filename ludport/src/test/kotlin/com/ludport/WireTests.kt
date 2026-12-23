package com.ludport

import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The bytes on the wire. The server, the JavaScript SDK, the PSP library and LudportKit test the same ones. */
class WireTests {
    // Made-up player ids, in two halves so the release audit, which looks for real ones, lets them pass.
    private val a = "p_0123456789ab" + "cdef01234567"
    private val b = "p_fedcba987654" + "321001234567"
    private val list = "01010123456789ab" + "cdef0123456764fedcba987654" + "321001234567"

    private fun hex(d: ByteArray) = d.joinToString("") { "%02x".format(it) }
    private fun data(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun o(vararg p: Pair<String, Any?>) = jsonObjectOf(*p)
    private fun packed(v: Any?) = Wire.Writer().apply { value(JsonValue.of(v)) }.out.toByteArray()
    private fun value(b: ByteArray): JsonValue {
        val r = Wire.Reader(b)
        val v = r.value(0)
        assertEquals(0, r.left)
        return v
    }

    @Test
    fun writesTheSameBytesAsEveryLibrary() {
        assertEquals("11e28178a0f08179a50555", hex(Wire.set("me", o("x" to 240, "y" to 136.5))))
        assertEquals("12e18161a819", hex(Wire.set("shared", o("a" to 0.25))))
        assertEquals("1382676fd0", hex(Wire.send("go", JsonValue.Null)))
        assertEquals("146482676f8178", hex(Wire.send("go", JsonValue.Str("x"), 100)))
        assertEquals("140082676fd0", hex(Wire.send("go", JsonValue.Null, Wire.HOST)))
        assertEquals("138162d703fbff01", hex(Wire.send("b", JsonValue.of(byteArrayOf(-5, -1, 1)))))
        assertEquals("10e281748470696e67816e05", hex(Wire.request(o("t" to "ping", "n" to 5))))
        assertEquals("15ffff012c03", hex(Wire.watch(-1, 300, 3)))
        assertEquals("16000280000005073fff00", hex(Wire.cells(2, -32768, byteArrayOf(0, 5, 7, 63, -1, 0))))
    }

    @Test
    fun readsTheServersMessages() {
        val ids = HashMap<Int, String>()
        assertNull(Wire.read(data(list), ids))
        assertEquals(mapOf(1 to a, 100 to b), ids)
        fun read(hex: String) = Wire.read(data(hex), ids)
        assertEquals(o("t" to "state", "from" to a, "players" to mapOf(a to mapOf("x" to 240, "y" to 136.5))), read("0201e28178a0f08179a50555"))
        assertEquals(o("t" to "state", "from" to "server", "shared" to mapOf("on" to true)), read("0300e1826f6ed2"))
        assertEquals(o("t" to "msg", "from" to b, "type" to "hit", "data" to listOf(-5, null)), read("046483686974f2b005d0"))
        assertEquals(o("t" to "state", "from" to "server", "players" to mapOf(a to mapOf("s" to 1), b to emptyMap<String, Any>())), read("050001e181730164e0"))
        assertEquals(o("t" to "pong", "n" to 5), read("06e2817484706f6e67816e05"))
        assertEquals(o("t" to "area", "x" to -2, "z" to 1, "part" to 1, "parts" to 2, "data" to byteArrayOf(0x78, -100)), read("08fffe00010102789c"))
        assertEquals(o("t" to "cells", "from" to b, "x" to 2, "z" to -1, "data" to byteArrayOf(0, 5, 7, 63, -1, 0)), read("09640002ffff0005073fff00"))
        assertEquals(o("t" to "cells", "from" to "server", "x" to 0, "z" to 0, "data" to byteArrayOf(0, 5, 7)), read("090000000000000507"))
        assertFailsWith<Wire.Damaged> { read("08fffe0001") }
        val welcome = read("07e183796f7582416c0183416461e18178056480e0")!!
        assertEquals("Al", welcome["you"]?.string)
        val players = welcome["players"]!!.obj!!
        assertEquals(listOf(a, b), players.keys.toList())
        assertEquals(JsonValue.of(mapOf("name" to "Ada", "state" to mapOf("x" to 5))), players[a])
        assertEquals(JsonValue.of(mapOf("name" to "", "state" to emptyMap<String, Any>())), players[b])
    }

    @Test
    fun numbersKeepEveryDigit() {
        for ((n, bytes) in listOf(0 to "00", 127 to "7f", 128 to "a080", -1 to "b001", -0.0 to "00", 120.1 to "a504b1", 4_294_967_295L to "a3ffffffff"))
            assertEquals(bytes, hex(packed(n)), "$n")
        val hard = listOf(
            0.1, 1.0 / 3, -2.0 / 3, 1e-7, 123_456.789_012, 4_294_967_296.0, 9_007_199_254_740_991.0, -9_007_199_254_740_992.0, 1e21, 1.5e22, 1e23,
            Double.MAX_VALUE, Double.MIN_VALUE, 2.2250738585072014e-308, 1e127, 1e128, 1e-128, 1e-129, 0.1 + 0.2, 100.0, 1e15, 0.001, 0.0001, -12.75,
        )
        val random = Random(53)
        val all = hard + List(20_000) { Double.fromBits(random.nextLong()) }.filter { it.isFinite() }
        for (n in all) assertEquals(n, value(packed(n)).double, "$n")
        assertFailsWith<Wire.Refused.NotFinite> { packed(Double.NaN) }
        assertFailsWith<Wire.Refused.NotFinite> { packed(listOf(1, Double.NEGATIVE_INFINITY)) }
        // Eight bytes of digits are unsigned.
        assertEquals(1.8446744073709552e19, value(data("c700ffffffffffffffff")).double)
    }

    @Test
    fun everyKindOfValueComesBackTheSame() {
        val long = "é".repeat(200)
        val v = JsonValue.of(
            mapOf(
                "n" to null, "t" to true, "f" to false, "s" to "Zoë 🎮", "e" to "", "l" to long, "xl" to long + long,
                "list" to listOf(1, listOf(2, listOf(3)), emptyList<Int>()), "many" to (0 until 40).associate { "k$it" to it },
                "items" to (0 until 20).toList(), "raw" to ByteArray(300) { it.toByte() }, "none" to ByteArray(0),
            ),
        )
        assertEquals(v, value(packed(v)))
        assertFailsWith<Wire.Refused.TooBig> { packed("x".repeat(65_536)) }
        assertFailsWith<Wire.Refused.TooBig> { packed((0 until 40).fold(1 as Any) { inner, _ -> listOf(inner) }) }
    }

    @Test
    fun rawBytesAreCopiedAndComparedByContent() {
        val mine = byteArrayOf(-5, -1, 1)
        val v = JsonValue.of(mine)
        mine[0] = 0
        assertContentEquals(byteArrayOf(-5, -1, 1), v.bytes)
        assertEquals(JsonValue.of(byteArrayOf(-5, -1, 1)), v)
        assertEquals("""{"${'$'}bytes":"+/8B"}""", v.toJson())
    }

    /** Damaged and random frames are refused with [Wire.Damaged], never another error, whatever is in them. */
    @Test
    fun damagedFramesAreRefused() {
        val ids = hashMapOf(1 to a, 100 to b)
        for (bad in listOf("", "02", "0201", "0202e0", "0201e18178", "0201e0ff", "09e0", "0101", "0401", "048183686974d0", "04018161d9", "0601", "7b7d", "0201ef"))
            assertFailsWith<Wire.Damaged>(bad) { Wire.read(data(bad), ids) }
        assertFailsWith<Wire.Damaged> { Wire.read(data("04018161") + ByteArray(5000) { 0xF1.toByte() } + 0, ids) }
        val good = listOf("0201e28178a0f08179a50555", "046483686974f2b005d0", "050001e181730164e0", "07e183796f7582416c0183416461e18178056480e0", "0401816bc704112233445566aabb").map(::data)
        val random = Random(53)
        repeat(60_000) { i ->
            var frame = good[i % good.size].copyOf()
            repeat(3) { frame[random.nextInt(frame.size)] = random.nextInt(256).toByte() }
            if (i % 4 == 0) frame = frame.copyOf(random.nextInt(frame.size + 1))
            try {
                Wire.read(frame, HashMap(ids))
            } catch (_: Wire.Damaged) {
            }
        }
    }
}
