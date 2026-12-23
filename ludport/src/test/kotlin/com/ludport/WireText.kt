package com.ludport

/** For the tests: messages written as readable JSON text, and the bytes a room really sends and receives. */
internal object WireText {
    /** The server's frame for a message in JSON text, as a whole. */
    fun server(json: String): ByteArray {
        // Not a message: the room must ignore it.
        val fields = runCatching { JsonValue.parse(json).obj }.getOrNull() ?: return json.encodeToByteArray()
        val w = Wire.Writer()
        w.out.write(Wire.MESSAGE)
        w.obj(fields)
        return w.out.toByteArray()
    }

    /** What a room sent, in the shape of the JSON messages: `{"t":"set","scope":"me","patch":…}`. */
    fun client(frame: ByteArray): JsonValue {
        val r = Wire.Reader(frame)
        fun set(scope: String) = jsonObjectOf("t" to "set", "scope" to scope, "patch" to JsonValue.Object(r.obj()))
        return JsonValue.Object(
            when (r.byte()) {
                Wire.REQUEST -> r.obj()
                Wire.SET_ME -> set("me")
                Wire.SET_SHARED -> set("shared")
                Wire.SEND -> jsonObjectOf("t" to "send", "type" to r.string(), "data" to r.value(0))
                Wire.SEND_TO -> jsonObjectOf("t" to "send", "to" to r.byte(), "type" to r.string(), "data" to r.value(0))
                else -> error("not a client's frame")
            },
        )
    }
}
