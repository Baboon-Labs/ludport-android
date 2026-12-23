package com.ludport

import okio.ByteString.Companion.toByteString

/** An object: player state, shared state and event data. Keys keep their order. */
public typealias JsonObject = Map<String, JsonValue>

/**
 * The type of everything a room carries: what JSON has, plus raw bytes. Numbers are doubles, as in JavaScript.
 *
 * Build values from plain Kotlin with [JsonValue.of] (`null`, Boolean, numbers, String, List, Map, arrays,
 * ByteArray), or with the room methods that take `Any?` and convert for you. Read them with [int], [double], [string],
 * [boolean], [array], [obj], [bytes] and the `[]` operators, which return null when the value is missing or of another kind.
 */
public sealed class JsonValue {
    public data object Null : JsonValue()

    public data class Bool(val value: Boolean) : JsonValue()

    /** A number. NaN and infinity can't be sent: rooms refuse to send them and report `BAD_MESSAGE`. */
    public data class Number(val value: Double) : JsonValue()

    public data class Str(val value: String) : JsonValue()

    public data class Array(val items: List<JsonValue>) : JsonValue()

    public data class Object(val fields: JsonObject) : JsonValue()

    /**
     * Raw bytes, such as a packed map or a sound. In a room they take their own size plus 2 or 3 bytes; every other
     * Ludport library reads them too. As JSON text they are `{"$bytes": "<base64>"}`.
     */
    public class Bytes internal constructor(internal val raw: ByteArray) : JsonValue() {
        override fun equals(other: Any?): Boolean = other is Bytes && raw.contentEquals(other.raw)

        override fun hashCode(): Int = raw.contentHashCode()
    }

    public val isNull: Boolean get() = this is Null
    public val boolean: Boolean? get() = (this as? Bool)?.value
    public val double: Double? get() = (this as? Number)?.value

    /** The number as a Long when it is a whole number JavaScript can hold exactly (up to 2^53). */
    public val long: Long?
        get() {
            val n = double ?: return null
            if (n.isNaN() || n.isInfinite() || n != Math.rint(n) || n > MAX_SAFE || n < -MAX_SAFE) return null
            return n.toLong()
        }

    /** The number as an Int when it is a whole number that fits. */
    public val int: Int? get() = long?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
    public val string: String? get() = (this as? Str)?.value
    public val array: List<JsonValue>? get() = (this as? Array)?.items
    public val obj: JsonObject? get() = (this as? Object)?.fields

    /** A copy of the raw bytes. */
    public val bytes: ByteArray? get() = (this as? Bytes)?.raw?.copyOf()

    /** A member of an object, or null. */
    public operator fun get(key: String): JsonValue? = obj?.get(key)

    /** An element of an array, or null. */
    public operator fun get(index: Int): JsonValue? = array?.getOrNull(index)

    /** Compact JSON text. Throws [IllegalArgumentException] for NaN or infinity, which JSON cannot hold. */
    public fun toJson(): String = Json.encode(this) ?: throw IllegalArgumentException("NaN and infinity are not JSON")

    final override fun toString(): String = Json.encode(this) ?: "<not JSON>"

    public companion object {
        private const val MAX_SAFE = 9_007_199_254_740_992.0

        /**
         * Converts a plain Kotlin value: null, Boolean, any Number, String, Char, List / Iterable / Array, ByteArray (raw
         * bytes, copied), Map with String keys, or a JsonValue (kept as is). Throws [IllegalArgumentException] for anything else.
         */
        @JvmStatic
        public fun of(value: Any?): JsonValue =
            when (value) {
                null -> Null
                is JsonValue -> value
                is Boolean -> Bool(value)
                is kotlin.Number -> Number(value.toDouble())
                is String -> Str(value)
                is Char -> Str(value.toString())
                is Map<*, *> -> Object(objectOf(value))
                is Iterable<*> -> Array(value.map { of(it) })
                is kotlin.Array<*> -> Array(value.map { of(it) })
                is IntArray -> Array(value.map { Number(it.toDouble()) })
                is LongArray -> Array(value.map { Number(it.toDouble()) })
                is DoubleArray -> Array(value.map { Number(it) })
                is FloatArray -> Array(value.map { Number(it.toDouble()) })
                is ByteArray -> Bytes(value.copyOf())
                is BooleanArray -> Array(value.map { Bool(it) })
                else -> throw IllegalArgumentException(
                    "${value::class.java.name} can't be sent; use maps, lists, strings, numbers, booleans and ByteArray",
                )
            }

        /** Converts a map with String keys into a [JsonObject] (values as in [of]). */
        @JvmStatic
        public fun objectOf(map: Map<*, *>): JsonObject {
            val out = LinkedHashMap<String, JsonValue>(map.size)
            for ((k, v) in map) {
                require(k is String) { "JSON object keys must be strings, not ${k?.let { it::class.java.name }}" }
                out[k] = of(v)
            }
            return out
        }

        /** Parses JSON text. Throws [IllegalArgumentException] when it is not valid JSON. */
        @JvmStatic
        public fun parse(text: String): JsonValue = Json.parse(text)
    }
}

/** A JSON object from pairs: `jsonObjectOf("x" to 10, "ready" to true)`. */
public fun jsonObjectOf(vararg pairs: Pair<String, Any?>): JsonObject {
    val out = LinkedHashMap<String, JsonValue>(pairs.size)
    for ((k, v) in pairs) out[k] = JsonValue.of(v)
    return out
}

/** A small strict JSON reader and writer: no dependencies, keys keep their order, NaN and infinity are refused. */
internal object Json {
    private const val MAX_DEPTH = 256

    /** Compact JSON, or null when the value holds NaN or infinity. */
    fun encode(value: JsonValue): String? {
        val sb = StringBuilder()
        return if (write(value, sb)) sb.toString() else null
    }

    private fun write(value: JsonValue, sb: StringBuilder): Boolean {
        when (value) {
            JsonValue.Null -> sb.append("null")
            is JsonValue.Bool -> sb.append(if (value.value) "true" else "false")
            is JsonValue.Number -> {
                val n = value.value
                if (n.isNaN() || n.isInfinite()) return false
                if (n == Math.rint(n) && kotlin.math.abs(n) <= 9_007_199_254_740_992.0) sb.append(n.toLong()) else sb.append(n.toString())
            }
            is JsonValue.Str -> writeString(value.value, sb)
            is JsonValue.Bytes -> sb.append("{\"\$bytes\":\"").append(value.raw.toByteString().base64()).append("\"}")
            is JsonValue.Array -> {
                sb.append('[')
                value.items.forEachIndexed { i, item ->
                    if (i > 0) sb.append(',')
                    if (!write(item, sb)) return false
                }
                sb.append(']')
            }
            is JsonValue.Object -> {
                sb.append('{')
                var first = true
                for ((k, v) in value.fields) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(k, sb)
                    sb.append(':')
                    if (!write(v, sb)) return false
                }
                sb.append('}')
            }
        }
        return true
    }

    fun writeString(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u").append(String.format("%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }

    fun parse(text: String): JsonValue {
        val p = Parser(text)
        p.skipSpace()
        val v = p.value(0)
        p.skipSpace()
        require(p.pos == text.length) { "unexpected text after JSON at ${p.pos}" }
        return v
    }

    private class Parser(val s: String) {
        var pos = 0

        fun skipSpace() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\n' || s[pos] == '\r' || s[pos] == '\t')) pos++
        }

        fun value(depth: Int): JsonValue {
            require(depth < MAX_DEPTH) { "JSON nested too deeply" }
            require(pos < s.length) { "unexpected end of JSON" }
            return when (s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> JsonValue.Str(str())
                't' -> literal("true", JsonValue.Bool(true))
                'f' -> literal("false", JsonValue.Bool(false))
                'n' -> literal("null", JsonValue.Null)
                else -> num()
            }
        }

        private fun literal(word: String, v: JsonValue): JsonValue {
            require(s.startsWith(word, pos)) { "invalid JSON at $pos" }
            pos += word.length
            return v
        }

        private fun obj(depth: Int): JsonValue {
            pos++
            val out = LinkedHashMap<String, JsonValue>()
            skipSpace()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return JsonValue.Object(out)
            }
            while (true) {
                skipSpace()
                require(pos < s.length && s[pos] == '"') { "expected a key at $pos" }
                val k = str()
                skipSpace()
                require(pos < s.length && s[pos] == ':') { "expected ':' at $pos" }
                pos++
                skipSpace()
                out[k] = value(depth + 1)
                skipSpace()
                require(pos < s.length) { "unexpected end of JSON" }
                when (s[pos++]) {
                    ',' -> continue
                    '}' -> return JsonValue.Object(out)
                    else -> throw IllegalArgumentException("expected ',' or '}' at ${pos - 1}")
                }
            }
        }

        private fun arr(depth: Int): JsonValue {
            pos++
            val out = ArrayList<JsonValue>()
            skipSpace()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return JsonValue.Array(out)
            }
            while (true) {
                skipSpace()
                out.add(value(depth + 1))
                skipSpace()
                require(pos < s.length) { "unexpected end of JSON" }
                when (s[pos++]) {
                    ',' -> continue
                    ']' -> return JsonValue.Array(out)
                    else -> throw IllegalArgumentException("expected ',' or ']' at ${pos - 1}")
                }
            }
        }

        private fun str(): String {
            pos++
            val sb = StringBuilder()
            while (true) {
                require(pos < s.length) { "unterminated string" }
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        require(pos < s.length) { "unterminated string" }
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= s.length) { "bad \\u escape" }
                                sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("bad escape \\$e")
                        }
                    }
                    c < ' ' -> throw IllegalArgumentException("control character in string at ${pos - 1}")
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): JsonValue {
            val start = pos
            if (pos < s.length && s[pos] == '-') pos++
            require(pos < s.length && s[pos].isDigit()) { "invalid JSON at $start" }
            if (s[pos] == '0') pos++ else while (pos < s.length && s[pos].isDigit()) pos++
            if (pos < s.length && s[pos] == '.') {
                pos++
                require(pos < s.length && s[pos].isDigit()) { "invalid number at $start" }
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                require(pos < s.length && s[pos].isDigit()) { "invalid number at $start" }
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            return JsonValue.Number(s.substring(start, pos).toDouble())
        }
    }
}
