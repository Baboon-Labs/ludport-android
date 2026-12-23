package com.ludport

import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Room messages in bytes: protocol version 2 (https://docs.ludport.com/sdk/message-format/). Every frame is one
 * message. Its first byte says which kind, and the values follow in a compact form. Numbers are stored as decimal
 * digits, so 120.1 stays 120.1 for every player in the room.
 */
internal object Wire {
    // First byte of each frame. From the server:
    const val NUMBERS = 0x01
    const val STATE = 0x02
    const val SHARED = 0x03
    const val EVENT = 0x04
    const val STATES = 0x05
    const val MESSAGE = 0x06
    const val WELCOME = 0x07
    const val AREA = 0x08
    const val CHANGED = 0x09

    // From this library:
    const val REQUEST = 0x10
    const val SET_ME = 0x11
    const val SET_SHARED = 0x12
    const val SEND = 0x13
    const val SEND_TO = 0x14
    const val WATCH = 0x15
    const val CELLS = 0x16

    /** Stands for the room's host in [send]. */
    const val HOST = 0

    /** State may nest 24 levels, and a welcome puts it a few levels down. */
    private const val MAX_DEPTH = 32

    /** A value that can't be sent. */
    sealed class Refused(message: String) : Exception(message) {
        class NotFinite : Refused("NaN or infinity")

        /** A text of more than 65,535 bytes, more than 65,535 items in one list, or lists nested too deep. */
        class TooBig : Refused("too big for a message")
    }

    /** A frame that isn't one of these messages. The room ignores it. */
    class Damaged : Exception()

    // ---- this library's messages -------------------------------------------------------------------------------------

    /** A message as a whole: hello, leave, and an event to a player without a number. */
    fun request(message: JsonObject): ByteArray = frame(REQUEST) { obj(message) }

    fun set(scope: String, patch: JsonObject): ByteArray = frame(if (scope == "me") SET_ME else SET_SHARED) { obj(patch) }

    /** [to]: the number of the player who gets it, [HOST], or null for everyone else. */
    fun send(type: String, data: JsonValue, to: Int? = null): ByteArray =
        frame(if (to == null) SEND else SEND_TO) {
            if (to != null) out.write(to)
            string(type)
            value(data)
        }

    /** The part of the room's map around you: area x, area z and how many areas to see each way. */
    fun watch(x: Int, z: Int, distance: Int): ByteArray = area(WATCH, x, z) + distance.toByte()

    /** Changes to one area of the map, three bytes for each cell: its number in the area (two) and its value. */
    fun cells(x: Int, z: Int, changes: ByteArray): ByteArray = area(CELLS, x, z) + changes

    private fun area(op: Int, x: Int, z: Int) =
        byteArrayOf(op.toByte(), (x shr 8).toByte(), x.toByte(), (z shr 8).toByte(), z.toByte())

    /** Bytes one key of a patch takes. */
    fun entrySize(key: String, value: JsonValue): Int = Writer().apply { pair(key, value, 0) }.out.size()

    private inline fun frame(op: Int, write: Writer.() -> Unit): ByteArray {
        val w = Writer()
        w.out.write(op)
        w.write()
        return w.out.toByteArray()
    }

    // ---- the server's messages ---------------------------------------------------------------------------------------

    /**
     * Reads a server's frame into the message as an object, with its type as "t" and ids in place of numbers. [ids] (id by
     * player number) is kept up to date from the server's list; null for that list. Throws [Damaged].
     */
    fun read(frame: ByteArray, ids: MutableMap<Int, String>): JsonObject? {
        val r = Reader(frame)
        val op = r.byte()
        if (op == NUMBERS) {
            while (r.left > 0) {
                val number = r.byte()
                ids[number] = r.id()
            }
            return null
        }
        val message: JsonObject
        when (op) {
            MESSAGE -> message = r.obj()
            WELCOME -> {
                message = LinkedHashMap(r.obj())
                val players = LinkedHashMap<String, JsonValue>()
                while (r.left > 0) {
                    val id = r.player(ids)
                    players[id] = JsonValue.Object(mapOf("name" to JsonValue.Str(r.string()), "state" to JsonValue.Object(r.obj())))
                }
                message["t"] = JsonValue.Str("welcome")
                message["players"] = JsonValue.Object(players)
            }
            STATE, SHARED, EVENT, STATES -> {
                val from = r.player(ids)
                message = LinkedHashMap()
                message["t"] = JsonValue.Str(if (op == EVENT) "msg" else "state")
                message["from"] = JsonValue.Str(from)
                when (op) {
                    STATE -> message["players"] = JsonValue.Object(mapOf(from to JsonValue.Object(r.obj())))
                    SHARED -> message["shared"] = JsonValue.Object(r.obj())
                    EVENT -> {
                        message["type"] = JsonValue.Str(r.string())
                        message["data"] = r.value(0)
                    }
                    else -> {
                        val players = LinkedHashMap<String, JsonValue>()
                        while (r.left > 0) players[r.player(ids)] = JsonValue.Object(r.obj())
                        message["players"] = JsonValue.Object(players)
                    }
                }
            }
            // About the room's map; x and z count areas, not cells.
            AREA, CHANGED -> {
                message = LinkedHashMap()
                message["t"] = JsonValue.Str(if (op == AREA) "area" else "cells")
                if (op == CHANGED) message["from"] = JsonValue.Str(r.player(ids))
                message["x"] = JsonValue.of(r.i16())
                message["z"] = JsonValue.of(r.i16())
                if (op == AREA) {
                    message["part"] = JsonValue.of(r.byte())
                    message["parts"] = JsonValue.of(r.byte())
                }
                message["data"] = JsonValue.of(r.rest())
            }
            else -> throw Damaged()
        }
        if (r.left != 0) throw Damaged()
        return message
    }

    // ---- writing ----------------------------------------------------------------------------------------------------

    class Writer {
        val out = ByteArrayOutputStream(64)

        private fun u16(n: Int) {
            out.write(n shr 8)
            out.write(n)
        }

        private fun lengthAndBytes(b: ByteArray, short: Int, long: Int) {
            if (b.size < 256) {
                out.write(short)
                out.write(b.size)
            } else {
                if (b.size > 65_535) throw Refused.TooBig()
                out.write(long)
                u16(b.size)
            }
            out.write(b, 0, b.size)
        }

        fun string(s: String) {
            val b = s.encodeToByteArray()
            if (b.size >= 32) return lengthAndBytes(b, 0xD5, 0xD6)
            out.write(0x80 or b.size)
            out.write(b, 0, b.size)
        }

        private fun number(n: Double) {
            if (n.isNaN() || n.isInfinite()) throw Refused.NotFinite()
            val negative = n < 0
            val abs = kotlin.math.abs(n)
            if (!negative && abs < 128 && abs == Math.floor(abs)) return out.write(abs.toInt())
            // Up to three decimals and a value that fits 32 bits without the point: 2 to 5 bytes.
            for (scale in 0..3) {
                val digits = Math.floor(abs * POWERS[scale] + 0.5)
                if (digits > 4_294_967_295.0) break
                if (digits / POWERS[scale] == abs)
                    return digits(digits.toLong(), 0xA0 or (if (negative) 0x10 else 0) or (scale shl 2))
            }
            // Every digit that tells this number apart from its neighbours, as one whole number and the place of the point.
            val exact = BigDecimal(abs.toString()).stripTrailingZeros()
            if (exact.scale() !in -128..127) {
                out.write(0xD9)
                val bits = n.toRawBits()
                for (shift in 56 downTo 0 step 8) out.write((bits ushr shift).toInt())
                return
            }
            digits(exact.unscaledValue().toLong(), 0xC0 or (if (negative) 0x08 else 0), exact.scale())
        }

        private fun digits(n: Long, tag: Int, scale: Int? = null) {
            val size = maxOf(1, (64 - java.lang.Long.numberOfLeadingZeros(n) + 7) / 8)
            out.write(tag or (size - 1))
            if (scale != null) out.write(scale)
            for (i in size - 1 downTo 0) out.write((n ushr (8 * i)).toInt())
        }

        private fun count(n: Int, small: Int, large: Int) {
            if (n < 16) return out.write(small or n)
            if (n > 65_535) throw Refused.TooBig()
            out.write(large)
            u16(n)
        }

        fun obj(o: JsonObject, depth: Int = 0) {
            count(o.size, 0xE0, 0xD3)
            for ((key, value) in o) pair(key, value, depth)
        }

        fun pair(key: String, value: JsonValue, depth: Int) {
            string(key)
            value(value, depth + 1)
        }

        fun value(v: JsonValue, depth: Int = 0) {
            if (depth > MAX_DEPTH) throw Refused.TooBig()
            when (v) {
                JsonValue.Null -> out.write(0xD0)
                is JsonValue.Bool -> out.write(if (v.value) 0xD2 else 0xD1)
                is JsonValue.Number -> number(v.value)
                is JsonValue.Str -> string(v.value)
                is JsonValue.Bytes -> lengthAndBytes(v.raw, 0xD7, 0xD8)
                is JsonValue.Array -> {
                    count(v.items.size, 0xF0, 0xD4)
                    for (item in v.items) value(item, depth + 1)
                }
                is JsonValue.Object -> obj(v.fields, depth)
            }
        }
    }

    // ---- reading ----------------------------------------------------------------------------------------------------

    /** Every length is checked against what is left before anything is made of it. */
    class Reader(private val b: ByteArray) {
        private var at = 0
        val left: Int get() = b.size - at

        fun byte(): Int {
            if (at >= b.size) throw Damaged()
            return b[at++].toInt() and 0xFF
        }

        private fun u16(): Int = (byte() shl 8) or byte()

        fun i16(): Int = u16().toShort().toInt()

        fun rest(): ByteArray {
            val n = left
            return b.copyOfRange(take(n), b.size)
        }

        /** Moves past [n] bytes and returns where they start. */
        private fun take(n: Int): Int {
            if (n > left) throw Damaged()
            at += n
            return at - n
        }

        fun id(): String {
            val from = take(12)
            val sb = StringBuilder("p_")
            for (i in from until from + 12) {
                sb.append(HEX[(b[i].toInt() shr 4) and 15])
                sb.append(HEX[b[i].toInt() and 15])
            }
            return sb.toString()
        }

        /** The player behind the next number; 0 is the server. */
        fun player(ids: Map<Int, String>): String {
            val number = byte()
            return if (number == 0) "server" else ids[number] ?: throw Damaged()
        }

        private fun text(tag: Int): String? {
            val n = when (tag) {
                in 0x80..0x9F -> tag and 0x1F
                0xD5 -> byte()
                0xD6 -> u16()
                else -> return null
            }
            return String(b, take(n), n, Charsets.UTF_8)
        }

        fun string(): String = text(byte()) ?: throw Damaged()

        private fun raw(n: Int): JsonValue {
            val from = take(n)
            return JsonValue.Bytes(b.copyOfRange(from, from + n))
        }

        private fun long(size: Int): Long {
            val from = take(size)
            var n = 0L
            for (i in from until from + size) n = (n shl 8) or (b[i].toLong() and 0xFF)
            return n
        }

        private fun number(size: Int, scale: Int, negative: Boolean): JsonValue {
            val digits = long(size)
            val n = if (digits in 0..9_007_199_254_740_991L && scale in 0..22) {
                // Both sides are exact, so one division gives the closest double, the same as reading the decimal text.
                digits.toDouble() / POWERS[scale]
            } else {
                val whole = BigInteger.valueOf(digits ushr 1).shiftLeft(1).add(BigInteger.valueOf(digits and 1)) // unsigned
                BigDecimal(whole, scale).toDouble()
            }
            return finite(if (negative && n != 0.0) -n else n)
        }

        private fun finite(n: Double): JsonValue = if (n.isInfinite() || n.isNaN()) JsonValue.Null else JsonValue.Number(n)

        fun obj(): JsonObject = obj(byte(), 0)

        private fun obj(tag: Int, depth: Int): JsonObject {
            val n = when (tag) {
                in 0xE0..0xEF -> tag and 0x0F
                0xD3 -> u16()
                else -> throw Damaged()
            }
            if (n * 2 > left) throw Damaged()
            val out = LinkedHashMap<String, JsonValue>()
            repeat(n) {
                val key = string()
                out[key] = value(depth + 1)
            }
            return out
        }

        fun value(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) throw Damaged()
            val tag = byte()
            if (tag < 0x80) return JsonValue.Number(tag.toDouble())
            text(tag)?.let { return JsonValue.Str(it) }
            return when (tag) {
                in 0xA0..0xBF -> number((tag and 3) + 1, (tag shr 2) and 3, tag and 0x10 != 0)
                in 0xC0..0xCF -> {
                    val scale = byte().toByte().toInt()
                    number((tag and 7) + 1, scale, tag and 8 != 0)
                }
                0xD0 -> JsonValue.Null
                0xD1 -> JsonValue.Bool(false)
                0xD2 -> JsonValue.Bool(true)
                0xD7 -> raw(byte())
                0xD8 -> raw(u16())
                0xD9 -> finite(Double.fromBits(long(8)))
                0xD3, in 0xE0..0xEF -> JsonValue.Object(obj(tag, depth))
                0xD4, in 0xF0..0xFF -> {
                    val n = if (tag == 0xD4) u16() else tag and 0x0F
                    if (n > left) throw Damaged()
                    val items = ArrayList<JsonValue>(n)
                    repeat(n) { items.add(value(depth + 1)) }
                    JsonValue.Array(items)
                }
                else -> throw Damaged()
            }
        }
    }

    private const val HEX = "0123456789abcdef"

    /** 1 to 10^22: the powers of ten a double holds exactly. */
    private val POWERS = DoubleArray(23) { "1e$it".toDouble() }
}
