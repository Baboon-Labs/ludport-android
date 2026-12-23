package com.ludport

import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The room's map (ADR 0075) with made-up messages: unpacking, changes that cross, walking on and dropouts. The other
 * libraries have the same tests.
 */
class RoomMapTests {
    /** One area as the server packs it, and [pattern] is what is in it. The same as in the C library's test. */
    private val packed = (
            "789ced94410e8420100499f0ff3fef415d983998b8c6de96541d4c44698a96d82322fa74e979202e0ef4b7e5b9f9e8f3dc7ca4796e3efa" +
            "3c371f6d9e9b8f3ccfcd479fe7e623cd73f3d1e7b9f968f3dc7ce4796e3efa3c371f699e9b8f3ecfcd479be7e623cf73f3d1e7b9f948f3" +
            "dc7cf4796e3edabcf63b69fe11f87db60f6cb763c93173bbec2f279f5970cedef3d216caf428d3a34c8fbcfae1f71091fa2d7da7be5af5" +
            "497d4d7bca6f8ffbd47fdd5f9cf7ff3ff2fafd425fedbcaf56f657cf7beecb977c3ee3465fad9cf7d2d74b29fe71a3af2529fb2be7fde9" +
            "ff9f3fab7f7f000000000000000000000000000000000058980f588b1deb"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun pattern(cell: Int): Int {
        val a = cell and 15
        val b = cell shr 4 and 15
        val y = cell shr 8
        return if (y >= 20 + (a * b shr 5)) 0 else if ((a * 7 + b * 3 + y) % 5 == 0) 3 else 1
    }

    private val seen = ArrayList<String>()
    private var host = false
    private lateinit var map: RoomMap

    @Before
    fun setUp() {
        Threading.isMain = { true }
        map = RoomMap({ host }, {})
        map.onArea { seen += "area ${it.x} ${it.z}" }
        map.onAreaGone { x, z -> seen += "gone $x $z" }
        map.onCell { seen += "${it.x} ${it.y} ${it.z} = ${it.value} ${it.from}" }
        map.connected(jsonObjectOf("write" to "anyone", "distance" to 6), fresh = false)
    }

    @After
    fun tearDown() {
        Threading.isMain = { true }
    }

    private fun heard(): List<String> = seen.toList().also { seen.clear() }

    private fun hex(d: ByteArray?) = d?.joinToString("") { "%02x".format(it) }

    private fun area(x: Int, z: Int, data: ByteArray = ByteArray(0), part: Int = 0, parts: Int = 1) =
        map.receive(jsonObjectOf("t" to "area", "x" to x, "z" to z, "part" to part, "parts" to parts, "data" to data))

    private fun cells(from: String, x: Int, z: Int, vararg bytes: Int) =
        map.receive(jsonObjectOf("t" to "cells", "from" to from, "x" to x, "z" to z, "data" to bytes.map { it.toByte() }.toByteArray()))

    @Test
    fun unpacksAreas() {
        assertContentEquals(ByteArray(16384) { pattern(it).toByte() }, RoomMap.unpack(packed))
        assertContentEquals(ByteArray(16384), RoomMap.unpack(ByteArray(0)))
        assertNull(RoomMap.unpack(packed.copyOf(60)))
        assertNull(RoomMap.unpack(byteArrayOf(1, 2, 3)))
        repeat(2000) {
            val bad = packed.copyOf()
            repeat(3) { bad[Random.nextInt(bad.size)] = Random.nextInt().toByte() }
            val out = RoomMap.unpack(bad.copyOf(Random.nextInt(bad.size + 1)))
            assertTrue(out == null || out.size == 16384)
        }
    }

    @Test
    fun watchesReadsAndChanges() {
        assertFalse(map.set(0, 0, 0, 1))
        assertNull(map.next(0.0, 2048))
        map.watch(-1, 40, 9)
        assertEquals(6, map.next(0.0, 2048)?.bytes)
        assertEquals("15ffff000206", hex(map.take(0.0, 2048)))
        assertNull(map.next(0.0, 2048))
        area(-1, 2, packed.copyOf(100), 0, 2)
        assertFalse(map.has(-1, 40))
        area(-1, 2, packed.copyOfRange(100, packed.size), 1, 2)
        area(0, 2)
        assertEquals(listOf("area -16 32", "area 0 32"), heard())
        assertEquals(pattern(3 * 256 + 8 * 16 + 15), map.get(-1, 3, 40))
        assertEquals(2, map.areas.size)
        assertEquals(0, map.get(0, -1, 40) + map.get(0, 64, 40))
        assertTrue(map.set(-1, 3, 40, 9) && map.set(-1, 3, 40, 200))
        assertFalse(map.set(0, 64, 40, 1) || map.set(0, 1, 40, 256) || map.set(0, 1, 100, 1))
        cells("p_b", -1, 2, 3, 0x8F, 5, 3, 0x8E, 6)
        assertEquals(listOf("-2 3 40 = 6 p_b"), heard())
        assertEquals(200, map.get(-1, 3, 40), "your newer change stays")
        assertEquals("16ffff0002038fc8", hex(map.take(1.0, 2048)))
        assertTrue(map.set(0, 63, 47, 11))
        assertTrue(map.next(1.01, 2048)!!.wait > 0, "changes wait for each other")
        assertEquals("16000000023ff00b", hex(map.take(2.0, 2048)))
        cells("server", 0, 2, 0x3F, 0xF0, 0)
        assertEquals(listOf("0 63 47 = 0 server"), heard(), "taken back")
        for (i in 0 until 1000) map.set(i and 15, i shr 8, 32 + (i shr 4 and 15), 7)
        assertEquals(5 + 681 * 3, map.take(3.0, 2048)?.size)
        assertEquals(5 + 319 * 3, map.next(3.0, 2048)?.bytes)
        assertEquals(0.0, map.next(3.0, 2048)?.wait)
    }

    @Test
    fun walksAndComesBackAfterADropout() {
        map.watch(0, 0)
        map.take(0.0, 2048)
        area(0, 0, packed)
        map.connected(jsonObjectOf("write" to "anyone", "distance" to 6), fresh = false)
        assertTrue(map.set(0, 50, 0, 33) && map.has(0, 0), "what you see stays")
        assertEquals("150000000002", hex(map.take(1.0, 2048)))
        assertNull(map.next(1.0, 2048), "the change waits for its area")
        area(0, 0)
        assertEquals(33, map.get(0, 50, 0))
        assertEquals(0, map.get(0, 0, 0))
        assertEquals("1600000000320021", hex(map.take(1.0, 2048)))
        heard()
        map.watch(200, 0, 1)
        map.take(2.0, 2048)
        assertEquals(listOf("gone 0 0"), heard())
        area(0, 0, packed) // on its way when we left
        assertTrue(heard().isEmpty() && !map.has(0, 0))
        area(12, 0)
        map.connected(jsonObjectOf("write" to "host", "distance" to 1), fresh = true)
        assertEquals(listOf("area 192 0", "gone 192 0"), heard())
        map.take(3.0, 2048)
        area(12, 0)
        assertFalse(map.set(200, 1, 0, 1))
        host = true
        assertTrue(map.set(200, 1, 0, 1))
    }
}
