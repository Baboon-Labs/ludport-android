package com.ludport

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

// State patches: the same rules as the Ludport JavaScript SDK. A patch is shallow: each top-level key replaces the old
// value, and a null value deletes the key.

/** What the server last received for one key of this player's state. */
internal sealed class SentValue {
    data class Value(val value: JsonValue) : SentValue()

    /** The server may have refused a frame (rate limit, size): the value must be sent again even if equal. */
    data object Uncertain : SentValue()
}

internal typealias SentState = Map<String, SentValue>

internal object StatePatch {
    /** Applies a shallow patch: each key replaces the old value, null deletes the key. */
    fun merge(target: JsonObject, patch: JsonObject): JsonObject {
        val next = LinkedHashMap(target)
        for ((k, v) in patch) if (v.isNull) next.remove(k) else next[k] = v
        return next
    }

    /** Records a patch as sent. */
    fun mergeSent(target: SentState, patch: JsonObject): SentState {
        val next = LinkedHashMap(target)
        for ((k, v) in patch) if (v.isNull) next.remove(k) else next[k] = SentValue.Value(v)
        return next
    }

    fun sent(state: JsonObject): SentState = state.mapValues { SentValue.Value(it.value) }

    /**
     * The part of `staged` + `patch` that differs from what the server last received. Deleting a key the server never
     * had sends nothing (unless deletions are uncertain); setting a key to the value it already has sends nothing.
     */
    fun diffAgainstSent(staged: JsonObject, patch: JsonObject, lastSent: SentState, uncertainDeletions: Boolean): JsonObject {
        val next = LinkedHashMap(staged)
        for ((k, v) in patch) {
            val prev = lastSent[k]
            if (v.isNull) {
                if (prev != null || uncertainDeletions) next[k] = JsonValue.Null else next.remove(k)
            } else if (prev is SentValue.Value && prev.value == v) {
                next.remove(k)
            } else {
                next[k] = v
            }
        }
        return next
    }

    /** True when applying the patch would not change what the server last received. */
    fun sameAsSent(patch: JsonObject, lastSent: SentState): Boolean {
        for ((k, v) in patch) {
            val prev = lastSent[k]
            if (v.isNull) {
                if (prev != null) return false
                continue
            }
            if (prev !is SentValue.Value || prev.value != v) return false
        }
        return true
    }

    /** Marks every key as uncertain after the server refused a frame. */
    fun uncertain(lastSent: SentState, mine: JsonObject?): SentState {
        val out = LinkedHashMap<String, SentValue>()
        for (k in lastSent.keys) out[k] = SentValue.Uncertain
        for (k in mine?.keys.orEmpty()) out[k] = SentValue.Uncertain
        return out
    }
}

/**
 * Bounded exponential backoff with jitter for reconnects: 0.5 s, 1 s, 2 s … up to 15 s, each delay picked at random
 * between half and all of that step, so many players dropped at once don't all come back in the same instant.
 */
public class Backoff(public val base: Double = 0.5, public val cap: Double = 15.0) {
    /** The upper bound in seconds for an attempt (1-based). */
    public fun ceiling(attempt: Int): Double {
        val exponent = max(0, min(attempt - 1, 30)).toDouble()
        return min(cap, base * 2.0.pow(exponent))
    }

    /** The delay in seconds for an attempt (1-based). [random] is a number in 0..1. */
    public fun delay(attempt: Int, random: Double = Random.nextDouble()): Double {
        val c = ceiling(attempt)
        return c / 2 + c / 2 * min(1.0, max(0.0, random))
    }
}

/**
 * The client's view of the server's message and byte budgets (token buckets), used to pace state restored after a
 * reconnect. It allows 2 seconds' worth of bytes at once (the server allows 4), so frames sent during the handshake
 * never push the connection over.
 */
internal class SendBudget(limits: Limits? = null, frameLimit: Int = 16_384, now: Double = 0.0) {
    private val messagesPerSecond: Double = max(1, limits?.maxMessagesPerSecond ?: 30).toDouble()
    private val messageCapacity = messagesPerSecond
    private var messages = messagesPerSecond
    private val bytesPerSecond: Double? = limits?.maxBytesPerSecond?.takeIf { it > 0 }?.toDouble()
    private val byteCapacity: Double = bytesPerSecond?.let { max(it * 2, frameLimit.toDouble()) } ?: 0.0
    private var bytes = byteCapacity
    private var at = now

    private fun refill(now: Double) {
        val dt = max(0.0, now - at)
        at = max(at, now)
        messages = min(messageCapacity, messages + dt * messagesPerSecond)
        bytesPerSecond?.let { bytes = min(byteCapacity, bytes + dt * it) }
    }

    /** Seconds until a frame of [n] bytes fits the budget (0: now). */
    fun wait(n: Int, now: Double): Double {
        refill(now)
        var w = if (messages >= 1) 0.0 else (1 - messages) / messagesPerSecond
        val r = bytesPerSecond
        if (r != null && bytes < n) w = max(w, (n - bytes) / r)
        return w
    }

    fun spend(n: Int, now: Double) {
        refill(now)
        messages -= 1
        if (bytesPerSecond != null) bytes -= n
    }
}
